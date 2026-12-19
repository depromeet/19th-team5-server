# 대기실 타임라인·노쇼 차단·출석 기록과 확장 gRPC 계약을 realtime에 도입한다

승인 | 2026-12-19 | 관련 RFC: [rfc/0002-interview-policy-alignment.md](../rfc/0002-interview-policy-alignment.md)

## 상황

[MOING 서비스 정책](../policy.md)에 대기실 오픈 시각(`RSV-05`), 노쇼 판정 시각(대기실 오픈 후 10분) 이후 미출석자 입장 차단(`INT-01`), 노쇼 판정 시 인원 미달 방 자동 취소(`INT-04`), 출석 면접자 기준 전원 착석(`INT-06`)이 확정되었다. 기존 `InterviewService` 계약에는 `GetInterview`만 있고 `waiting_room_open_time`이나 출석·취소·이탈·종료·질문 저장 RPC가 없었다. 또한 realtime이 core 배포보다 먼저 머지될 때 기존 공용 개발 서버 시연방과 `docker compose` 전체 스택 E2E가 깨지지 않아야 했고, `room`·`interview`·`cmd/realtime` 사이의 패키지 경계와 고루틴 종료 수명도 정해야 했다.

## 결정

1. **`InterviewService` 계약 일괄 확장 (`proto/depromeet/interview/v1/interview.proto`)**:
   - `Interview`에 `waiting_room_open_time`(필드 번호 8)을 추가하고, `RecordAttendance`, `ReportDropout`, `FinishInterview`, `CancelInterview`, `CreateInterviewQuestion` 5개 RPC를 한 번에 정의한다.
   - `CreateInterviewQuestionRequest`는 DB 자동 증가 ID를 쓰는 데이터 플레인 예외(AIP-133)로 `interview_question_id`를 생략하고 `.proto`에 `api-linter: core::0133::request-id-field=disabled` 주석을 둔다. `google.api` 어노테이션을 요구하는 5개 규칙(`0133` 4건, `0155` 1건)은 [ADR-0030](0030-room-get-interview-over-grpc.md)과 같은 이유로 `proto/api-linter.yaml`에서 비활성화한다.
2. **`waiting_room_open_time` 전환 기간 하위 호환**:
   - `cmd/realtime`의 `reservationFromProto`는 core가 `waiting_room_open_time`을 채워 배포하기 전까지 `nil`을 0값(`time.Time{}`)으로 허용하고, non-nil일 때만 `CheckValid()`와 `waiting_room_open_time <= start_time`을 검사한다. core 배포 완료 후 필수 검사로 전환한다.
3. **입장 차단 순서(`4003` → `4012` → `4010`)와 비블로킹 fail-closed `RecordAttendance`**:
   - 비예약자(`4003 FORBIDDEN`)를 먼저 거른 뒤, `RSV-05`("취소된 방은 취소 상태 최우선")에 따라 방 상태·시각 검증(`4012 ROOM_NOT_OPEN`: `FINISHED`/`CANCELED`, 대기실 오픈 전, 종료 시각 경과)을 개인 노쇼 검증(`4010 NO_SHOW`: 오픈+10분 이후 미출석자)보다 먼저 수행한다.
   - 시연방(`-demo_interview_ids`)은 시각 차단·노쇼 판정·`RecordAttendance` 호출을 모두 생략한다.
   - 비시연방 최초 입장 시 `room` 고루틴을 막지 않도록 `room.AttendanceRecorder`를 비동기 고루틴으로 호출해 fail-closed로 검증한다(`FAILED_PRECONDITION`→`4012`, `NOT_FOUND`/`INVALID_ARGUMENT`→`4003`, 그 외→`1013`). 같은 계정의 동시 입장은 `r.attending`으로 중복 호출을 막고, `hub.shutdown`은 모든 방의 `r.shutdown`(`r.closed = true`, `clear(r.attending)`) 완료 뒤 취소 컨텍스트와 `attendanceWG.Wait()`로 고루틴 종료를 기다린다.
4. **노쇼 판정 타이머·`CANCELED` 단계와 `OnCancel` 직결**:
   - `interview.Room`이 비시연방 `WAITING` 진입 시 `waiting_room_open_time + 10분 < start_time`이면 노쇼 판정 타이머를 걸어 출석 인원 미달(한쪽 역할 0명 또는 1:1) 시 `CANCELED`(`cancelReason: "INSUFFICIENT_PARTICIPANTS"`)로 전이하고, 충족 시 `SEATING` 전원 착석 기준을 출석 면접자 수로 갱신한다. `expectedStage` 허용 값에도 `CANCELED`를 포함해 `FINISHED`와 에러 계약(`invalid-stage`)을 일치시킨다.
   - `CancelInterview` 통지는 `room`에 중계 인터페이스를 두지 않고 `cmd/realtime`이 `interview.Options.OnCancel`에 직접 연결한다. `interview.Room.Close()`가 비블로킹이므로 `cmd/realtime`은 `sync.Mutex` + `closed bool` + `sync.WaitGroup` 가드로 `OnCancel`과 `roomSrv.Shutdown` 뒤 `Wait()`·`coreConn.Close()` 사이의 경합을 차단한다.

## 이유

- **5개 RPC 일괄 확장**: 후속 PR(중도 이탈·종료 통지, 실시간 질문 저장)과 core 구현이 모두 같은 계약에 의존하므로 `.proto`를 한 번에 확정해야 병렬 작업과 `buf breaking` 관리가 단순해진다. `InterviewServiceImplBase`는 미구현 RPC에 기본 `UNIMPLEMENTED`를 제공하므로 기존 core 빌드가 깨지지 않는다.
- **`waiting_room_open_time == nil` 전환 허용**: `timestamppb.Timestamp.CheckValid()`는 `nil`을 에러로 거절하므로, core 배포 전에 필수로 강제하면 공용 개발 서버 시연방과 `docker compose` 전체 스택 E2E가 모두 `1013`으로 깨진다(AIP-180 "Adding components").
- **`OnCancel`의 `interview` ↔ `cmd/realtime` 직결**: `CancelInterview`를 트리거하는 쪽은 `interview`이고 실행하는 쪽은 `cmd/realtime`이다. `room`을 거치면 쓰지 않는 패키지에 인터페이스가 생기고 `InterviewRoomFactory` 인자만 늘어난다(`services/realtime/README.md` 규칙 4·7). `room`은 기존 `onStageChange`로 `CANCELED`만 받아 음성 종료와 `4012` 차단을 처리한다.
- **`hub.shutdown` 순서와 `asyncTracker` 가드**: `r.shutdown`을 먼저 완료한 뒤 `RecordAttendance` 컨텍스트를 취소해야 닫힌 방에서 `interview.Join`이 타이머를 재기동하지 않으며, `sync.WaitGroup.Go` 규칙상 빈 `WaitGroup`의 `Add`와 `Wait` 경합을 락과 `closed` 플래그로 직렬화해야 한다.

## 결과

- 얻는 것: 정책(`RSV-05`, `INT-01`, `INT-04`, `INT-06`)을 실시간 서버에서 즉시 강제하면서도 core 배포 전 하위 호환과 `room`·`interview`·`cmd/realtime` 사이의 단방향 패키지 경계 및 안전한 종료 수명을 확보한다.
- 감수하는 것: core가 `waiting_room_open_time`을 채워 배포한 뒤 `reservationFromProto`의 `nil` 허용을 필수 검사로 조이는 후속 정리가 필요하다.
