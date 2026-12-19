# 면접방·면접 진행 정책 반영 및 core gRPC 계약 확장

상태: 승인 | 작성: happyhun | 2026-12-19 | 대상: [design/room.md](../design/room.md), [design/interview.md](../design/interview.md), [design/voice.md](../design/voice.md), [design/core-grpc.md](../design/core-grpc.md)

## 문제

[MOING 서비스 정책](../policy.md)(2026-12-17 확정)에 면접방 타임라인, 노쇼·중도 이탈 페널티, 대기실 음성 분리, 종료 시 음성 즉시 종료, 질문별 답변 녹음이 확정되었다. 현재 실시간 서버(`services/realtime`)와 gRPC 계약([`proto/depromeet/interview/v1/interview.proto`](../../proto/depromeet/interview/v1/interview.proto))에는 아래 여섯 가지 간극이 있다.

1. **대기실 타임라인과 입장 차단이 없다 (`RSV-05`, `INT-01`, `INT-04`)**: `GetInterview` 응답에는 면접 시작 시각(`start_time`)과 길이(`duration`)만 있고 대기실 오픈 시각(`10:00`)이 없다. `room.join`도 취소된 방(`4012 ROOM_NOT_OPEN`)만 막고, 대기실 오픈 전·노쇼 판정 시각(`10:10:00`) 이후 미입장자·면접 종료 후 입장을 거절하지 않는다.
2. **대기실 음성 분리와 종료 시 음성 즉시 종료가 반영되지 않았다 (`INT-03`, `INT-08`)**: 현재 음성 서버는 방의 모든 참가자를 서로 구독시키므로 대기실에서도 면접관과 면접자의 음성이 섞인다. 또한 `FINISHED` 단계에 들어가도 음성 연결을 닫지 않고 유지한다.
3. **5분 유예와 중도 이탈 방 취소가 반영되지 않았다 (`INT-11`)**: 현재 재접속 유예는 30초이고 `room.leave`는 유예 없이 즉시 퇴장 처리한다. 정책은 연결 끊김과 방 나가기 모두 5분 안에 재접속하면 이어서 진행하고, 5분 이상 끊겨 한쪽 역할이 0명이 되면 방을 취소한다.
4. **realtime → core 이벤트 통지 계약이 없다 (`INT-01`, `INT-04`, `INT-08`, `INT-11`, `TKT-02`, `MEM-08`, `MEM-11`, `EVL-01`)**: `InterviewService`에는 `GetInterview` 하나뿐이다. 출석(대기실 최초 입장), 5분 중도 이탈, 정상·조기 종료 시각(평가표 제출 개시 시점), 인원 미달·전원 이탈로 인한 방 취소를 core에 전달할 수 없다.
5. **질문 식별자와 저장 경로가 없다 (`INT-09`, `INT-14`, `EVL-03`)**: 현재 `interview.askQuestion`은 메모리에 `currentQuestion`만 두고 core에 저장하지 않는다. 결과 화면의 "내가 받은 질문"과 질문별 답변 녹음을 매핑하려면 질문 ID와 영속 저장 계약이 필요하다.
6. **정책에 없는 `room.setReady`가 남아 있다 (`INT-02`)**: 정책에는 입장 시 마이크 체크와 `SEATING` 단계 착석만 있으며, 대기실 준비 완료 토글(`ready`) 규칙은 없다.

## 제안

기존 면접방 WebSocket 프로토콜과 `InterviewService` gRPC 계약을 확정된 서비스 정책에 맞춰 확장한다.

```mermaid
sequenceDiagram
    participant C as 브라우저
    participant R as realtime (Go)
    participant S as core (Kotlin)

    C->>R: room.join (interviewId)
    R->>S: GetInterview (방이 없을 때)
    S-->>R: Interview (대기실 오픈 시각, 시작 시각, 길이, 참가자)
    Note over R: 오픈 전 / 노쇼 마감 후 / 종료 후 입장 검증
    R->>S: RecordAttendance (최초 입장 시)
    R-->>C: room.joined, room.participants, space.state, interview.state

    Note over R: 노쇼 판정(오픈+10분) 또는 면접 중 5분 유예 만료 시
    R->>S: ReportDropout / CancelInterview
    R-->>C: interview.state (stage: CANCELED) + 음성 즉시 종료

    Note over C,R: INTERVIEWING 중 질문 출제
    C->>R: interview.askQuestion (targetParticipantId, text)
    R->>S: CreateInterviewQuestion (request_id 포함)
    S-->>R: InterviewQuestion (question_id)
    R-->>C: interview.state (currentQuestion.questionId 포함)

    Note over C,R: 정상 종료 또는 조기 종료
    R->>S: FinishInterview
    R-->>C: interview.state (stage: FINISHED) + 음성 즉시 종료
```

### 1. 대기실 타임라인과 입장 차단 (`RSV-05`, `INT-01`, `INT-05`, `INT-06`)

- **시각 기준**: `GetInterview`의 `start_time`은 기존대로 면접 시작 시각(`SEATING` 진입, 예: `10:20`)을 유지하고, 대기실 오픈 시각(`waiting_room_open_time`, 예: `10:00`)을 추가한다. 응답 유효성 규칙에 `waiting_room_open_time` 필수 및 `waiting_room_open_time <= start_time` 조건을 추가한다. 노쇼 판정 시각(`waiting_room_open_time + 10분`, 예: `10:10:00`)과 착석 제한 시간(1분)은 진행 규칙으로 realtime이 계산한다.
- **입장 차단**: `room.join` 시 아래 조건을 검사한다(시연방 `-demo_interview_ids`는 시각 차단 예외 유지). `RSV-05`("취소된 방은 취소 상태 최우선")에 따라 **방 상태 검증(`4012`)을 개인 노쇼·중도 이탈 검증(`4010`)보다 먼저 수행**한다. `4010`은 [면접방 설계](../design/room.md)의 HTTP 상태 코드 매핑 규칙(`410 Gone` + 4000)을 따른다.

| 순서 | 조건 | WebSocket 종료 코드 | 비고 |
| --- | --- | --- | --- |
| 1 | `now < waiting_room_open_time` | `4012 ROOM_NOT_OPEN` | 대기실 오픈 전 |
| 2 | 방이 이미 `FINISHED` 또는 `CANCELED` (또는 `now >= start_time + duration`) | `4012 ROOM_NOT_OPEN` | 종료·취소된 방 (취소 상태 최우선) |
| 3 | `now >= waiting_room_open_time + 10m` 이고 출석 이력 없음 | `4010 NO_SHOW` | 노쇼 판정 시각 이후 최초 입장 차단(`INT-01`) |
| 4 | `SEATING`/`INTERVIEWING` 중 5분 유예 만료로 중도 이탈 확정(`ReportDropout`) | `4010 NO_SHOW` | 중도 이탈 확정 참가자 재입장 차단(`INT-11`, 노쇼와 동일 처리) |

- 노쇼 판정 시각 전에 한 번이라도 입장해 출석 처리된 참가자는 중도 이탈이 확정되지 않은 한 `10:10:00` 이후에도 재입장할 수 있다(`INT-01`, `INT-11`).
- **카운트다운 단계 (`INT-05`)**: 서버 `stage`에는 별도 `COUNTDOWN` 상태를 두지 않는다. 클라이언트가 `WAITING`의 `stageEndTime` 직전 구간을 로컬에서 카운트다운으로 표시한다.
- **전원 착석 판정 (`INT-06`)**: `SEATING`에서 즉시 `INTERVIEWING`으로 전이하는 조건을 "예약된 면접자 수"에서 **"노쇼 판정 시각 전까지 출석한 면접자 수"**로 변경한다(시연방은 기존대로 예약 면접자 수 유지).

### 2. 대기실 음성 분리와 종료 시 음성 즉시 종료 (`INT-03`, `INT-08`)

- **대기실 음성 분리 (`INT-03`)**: `WAITING` 단계에서는 `INTERVIEWER` 역할 참가자끼리만 음성 트랙을 구독하고 `voice.muted`도 면접관끼리만 전달한다. 면접자는 대기실에서 혼자 마이크 체크·30초 연습을 수행한다.
- **구독 전환과 음소거 동기화**: `SEATING`으로 전이하면 방 전체 구독으로 전환해 기존 음성 연결과 재협상하며, 새로 서로를 구독하게 된 참가자 간에 현재 음소거 중인 참가자의 `voice.muted`(`muted: true`)를 전송해 UI 상태를 맞춘다([음성 통화 설계](../design/voice.md) "음소거").
- **종료·취소 시 음성 즉시 종료 (`INT-08`)**: `interview`가 `FINISHED` 또는 `CANCELED`로 전이하면 realtime이 해당 방의 모든 음성 연결을 즉시 닫는다(`voice.Close`). WebSocket 연결은 바로 끊지 않고 유지해 클라이언트가 종료·취소 안내 화면과 평가 이동을 처리할 수 있게 한다.

### 3. 5분 유예, 방 나가기 재입장, 노쇼·중도 이탈 방 취소 (`INT-01`, `INT-04`, `INT-11`)

- **유예 시간과 중도 이탈 적용 범위**:
  - 연결 끊김 유예(`defaultGracePeriod`)를 30초에서 **5분**으로 변경한다.
  - `INT-01`("대기실 구간에서는 판정 전에 한 번이라도 입장했다면 노쇼가 아니며, 면접 시작 후 이탈 기준은 `INT-11`을 따름")에 따라, **5분 유예 만료에 따른 중도 이탈 확정(`ReportDropout`)은 면접 시작 이후(`SEATING`, `INTERVIEWING`)에만 적용한다.**
  - `WAITING`에서 출석 후 연결이 끊기거나 `room.leave`로 나간 참가자는 `WAITING` 동안 `ReportDropout`을 호출하지 않는다. `SEATING` 진입 시점에 아직 돌아오지 않았으면 그때부터 5분 유예 타이머를 시작한다.
  - **방 수명 예외 (`room.md` 보완)**: 비시연방에서 출석자가 1명 이상이면 `WAITING`·`SEATING`·`INTERVIEWING` 중 전원이 일시 이탈하거나 유예 상태여도 `FINISHED`/`CANCELED` 전까지 방을 메모리에서 제거하지 않는다. (시연방은 기존대로 빈 방 즉시 삭제를 유지한다.)
- **`room.leave` 동작 조정**: `SEATING`, `INTERVIEWING` 중에 `room.leave`를 보내면 WebSocket(`1000`), 음성 연결, 공간 아바타 상태는 즉시 정리하되 참가자의 5분 유예 타이머를 시작한다. 5분 안에 다시 `room.join`하면 기존 참가자 ID로 이어서 진행할 수 있다.
- **노쇼 확정과 방 취소의 core ↔ realtime 책임 경계**:
  - **realtime**: 열린 방에서 `waiting_room_open_time + 10분`에 출석 인원이 미달(면접자 0명, 면접관 0명, 또는 1:1)이거나, `SEATING`/`INTERVIEWING` 중 5분 유예 만료로 한쪽 역할의 활성·유예 참가자가 0명이 되면 즉시 `CANCELED`로 전이하고 core에 `CancelInterview`를 호출한 뒤 음성 연결을 닫는다.
  - **core**: `RecordAttendance` 기록을 바탕으로 `waiting_room_open_time + 10분`(+여유) 이후 미출석자의 노쇼 확정(3명 진행 방의 부분 노쇼 1명 포함, `MEM-11`)과 전원 미입장(0명 입장) 방의 최종 취소를 맡는다([ADR-0028](../adr/0028-interview-manage-stage-in-memory.md)의 시간 기준 자연 처리 선례와 동일). realtime 장애로 `CancelInterview`가 유실되어도 core가 복구한다.
- **`interview.state` 변경**: `stage` 값에 `CANCELED`를 추가하고, 취소 상태에서만 `cancelReason`을 싣는다.

| 필드 | 타입 | 값 / 설명 |
| --- | --- | --- |
| `stage` | string | `WAITING`, `SEATING`, `INTERVIEWING`, `FINISHED`, `CANCELED` |
| `cancelReason` | string (선택) | `CANCELED`일 때만 포함. `INSUFFICIENT_PARTICIPANTS`(노쇼 인원 미달), `ROLE_EMPTY`(진행 중 한쪽 역할 0명) |

### 4. 질문 출제 확장, 에러 계약, `room.setReady` 정리 (`INT-09`, `INT-14`, `EVL-03`)

- **질문 저장과 `questionId`**: 면접관이 `interview.askQuestion`을 보내면 realtime이 UUID `request_id`를 붙여 core의 `CreateInterviewQuestion`을 호출하고, 발급받은 `question_id`를 `interview.state.currentQuestion`에 담아 방 전체에 브로드캐스트한다.
  - `currentQuestion` 필드: `questionId`, `targetParticipantId`, `interviewerParticipantId`, `text`, `askTime`
  - 면접자 클라이언트는 `currentQuestion.questionId` 기준으로 질문별 답변 녹음을 시작·종료하고 결과 화면과 매핑한다.
- **질문 본문 검증**: realtime은 빈 문자열·공백만 입력을 즉시 거절하고, `COM-02` 화면 글자 수(확장 자소 클러스터 1~200자, `QST-01`과 동일 기준) 검증은 core `CreateInterviewQuestion`에서 Java `BreakIterator`로 수행한다([ADR-0025](../adr/0025-member-nickname-allowlist-count-graphemes.md)).
- **`interview.error` 추가 계약 (AIP-193)**:
  - 공백만 입력·200자 초과 등 본문 검증 실패: 기존 `INVALID_MESSAGE`(`metadata: { "cause": "invalid-field-value", "field": "/payload/text" }`)
  - `CreateInterviewQuestion` gRPC 일시 장애·타임아웃: 새 `reason` **`UNAVAILABLE`**(`metadata: { "cause": "core-unavailable" }`, 클라이언트가 재시도 가능)
- **`room.setReady` 정리**: 정책 문서에 대기실 준비 토글이 없으므로 `room.setReady`와 `participants[].ready`는 제거 대상이다(프론트엔드 사용 여부 확인 후 제거).

### 5. core ↔ realtime gRPC 계약 확장 (`proto/depromeet/interview/v1/interview.proto`)

기존 `GetInterview`는 하위 호환을 유지한 채 `waiting_room_open_time`을 추가하고, realtime → core 통지 RPC 5개를 추가한다. 필드 이름과 요청 구조는 [api-linter.yaml](../../proto/api-linter.yaml)의 활성 AIP 규칙(AIP-126, AIP-133, AIP-142, AIP-155)을 따른다.

```protobuf
service InterviewService {
  rpc GetInterview(GetInterviewRequest) returns (Interview);
  // 대기실 최초 입장 시 출석을 기록한다. 이미 기록된 경우 성공으로 처리한다.
  rpc RecordAttendance(RecordAttendanceRequest) returns (RecordAttendanceResponse);
  // 면접 시작 후 5분 유예 만료로 중도 이탈이 확정된 참가자를 보고한다.
  rpc ReportDropout(ReportDropoutRequest) returns (ReportDropoutResponse);
  // 면접 종료(정상·조기)와 실제 종료 시각을 보고한다.
  rpc FinishInterview(FinishInterviewRequest) returns (FinishInterviewResponse);
  // 노쇼 인원 미달 또는 중도 이탈로 한쪽 역할이 0명이 되어 방이 취소되었음을 보고한다.
  rpc CancelInterview(CancelInterviewRequest) returns (CancelInterviewResponse);
  // 실시간으로 출제한 질문을 저장하고 question_id를 발급한다.
  rpc CreateInterviewQuestion(CreateInterviewQuestionRequest) returns (InterviewQuestion);
}
```

| RPC | 주요 요청 필드 (AIP 정렬) | core 처리 |
| --- | --- | --- |
| `GetInterview` | `name` | 기존 응답에 `waiting_room_open_time`(필드 번호 8) 추가 |
| `RecordAttendance` | `name`, `member_id`, `attend_time` | 예약을 `ATTENDED`로 기록(멱등) |
| `ReportDropout` | `name`, `member_id`, `dropout_time` | 중도 이탈 기록, 노쇼 경고 1회 누적(`MEM-11`), 참여 횟수·환불 제외(`MEM-08`, `TKT-02`) |
| `FinishInterview` | `name`, `finish_time` | 실제 종료 시각 저장, 평가표 제출 가능 상태 전환(`EVL-01`) |
| `CancelInterview` | `name`, `reason`(`CancelInterviewRequest.Reason` 중첩 enum: `REASON_UNSPECIFIED = 0`, `INSUFFICIENT_PARTICIPANTS = 1`, `ROLE_EMPTY = 2`), `cancel_time` | 방 취소 처리, 대상 면접자 면접권 환불(`TKT-02`), 방 취소 알림 발송(`NTF-02`) |
| `CreateInterviewQuestion` | `parent`(`interviews/{interview}`), `interview_question`(`interviewer_member_id`, `target_member_id`, `text`, `ask_time`), `request_id`(UUID, AIP-155 멱등성 키) | `COM-02` 글자 수 검증 및 질문 저장 후 `InterviewQuestion`(`name`: `interviews/{interview}/questions/{question}`, `question_id` 포함) 반환. 동일 `request_id` 재시도 시 기존 응답 반환 |

- **`RecordAttendance` 실패 시 입장 처리 (fail-closed)**: 최초 입장 시 `room.joined` 전송 전에 `RecordAttendance`를 동기 호출하고, 실패하면 입장을 거절한다. gRPC 상태 코드 매핑은 `GetInterview`([RFC-0001](0001-room-interview-grpc.md) 3절)와 맞춘다.
  - `UNAVAILABLE`, `DEADLINE_EXCEEDED`, `INTERNAL`, `UNAUTHENTICATED` → `1013 Try Again Later` (재연결·재시도 유도)
  - `FAILED_PRECONDITION`(이미 취소·종료된 방) → `4012 ROOM_NOT_OPEN`
  - `NOT_FOUND`, `INVALID_ARGUMENT` → `4003 FORBIDDEN`
- **`api-linter` 규칙 정합성**: `CreateInterviewQuestionRequest`의 `interview_question_id`는 DB 자동 증가 ID를 쓰는 데이터 플레인 예외(AIP-133)로 생략하고 `.proto`에 `aip.dev/not-precedent` 주석을 둔다. `google.api` 어노테이션을 요구하는 4개 규칙(`core::0133::request-parent-reference`, `core::0133::request-parent-behavior`, `core::0133::request-resource-behavior`, `core::0155::request-id-format`)은 [ADR-0030](../adr/0030-room-get-interview-over-grpc.md)과 같은 이유로 `proto/api-linter.yaml`의 `disabled_rules`에 추가한다.

## 단점

- **질문 출제 경로의 동기 gRPC 의존**: `interview.askQuestion`마다 core에 `CreateInterviewQuestion`을 동기 호출하면 core 지연이나 일시 장애가 질문 화면 전환 지연 또는 `UNAVAILABLE` 에러로 이어진다.
- **메모리 상태와 core 상태의 불일치 위험**: realtime이 재시작되면 진행 중이던 5분 유예 타이머와 출석 캐시가 사라진다. 이를 보완하려면 `GetInterview`에 참가자별 출석 여부(`attended`)를 포함하거나, 재시작 시 복구 범위를 제한해야 한다.
- **5분 유예 동안의 자원 유지**: 기존 30초에서 5분으로 늘어나므로, 끊긴 참가자의 방 슬롯과 재입장 타이머가 더 오래 유지된다.
- **core 측 노쇼 보정 작업 추가**: 0명 입장 방 취소와 3명 진행 방의 부분 노쇼 확정을 위해 core에 `waiting_room_open_time + 10분` 기준 처리(스케줄러 또는 지연 보정)가 필요하다.

## 다른 방법들

| 대안 | 고르지 않은 이유 |
| --- | --- |
| `COUNTDOWN`을 서버 `stage`에 정식 추가 | 5~10초짜리 연출을 위해 상태 머신·타이머·브로드캐스트·클라이언트 분기가 모두 늘어난다. `WAITING`의 `stageEndTime`만으로 클라이언트가 정확히 표시할 수 있다. |
| 방 취소 시 `CANCELED` 단계 대신 `4012`로 WebSocket 즉시 종료 | 클라이언트가 "인원 미달로 취소됨"과 "한쪽 역할 0명으로 취소됨"을 구분해 안내 모달을 띄우기 어렵다. |
| 면접관 클라이언트가 core REST로 질문을 먼저 저장하고 `questionId`를 `interview.askQuestion`으로 전달 | 클라이언트 두 번의 왕복이 필요하고, 임의의 `questionId` 조작을 막으려면 realtime이 다시 검증해야 한다. |
| 노쇼 판정과 0명 방 취소를 realtime 단독으로 처리 | 아무도 입장하지 않은 방은 realtime 메모리에 생성되지 않아 취소할 수 없고, 3명 진행 방의 노쇼 1명도 core에 보고할 경로가 없다. |
| `FinishInterview`에 `early_finished` 불리언 필드 포함 | 정책상 정상 종료와 조기 종료를 구분해 처리하는 규칙이 없고, 필요하면 core가 `finish_time`으로 계산할 수 있다. |

## 영향

- **core (Kotlin)**: `InterviewService`에 `waiting_room_open_time` 응답 필드와 5개 쓰기 RPC를 구현한다. `waiting_room_open_time + 10분` 기준 미출석자 노쇼 확정 및 0명 입장 방 취소 보정, 중도 이탈 경고·이용 제한 전환(`MEM-11`), 인원 미달·이탈 취소 환불(`TKT-02`), 방 취소 알림(`NTF-02`), 조기 종료 시각 기반 평가 개시(`EVL-01`), 출제 질문 저장(`EVL-03`)과 `request_id` 멱등성을 구현한다.
- **realtime (Go)**: `internal/interviewpb` 생성 코드 및 `proto/api-linter.yaml` 갱신, `internal/room` 입장 시각·`4010 NO_SHOW`(중도 이탈 확정자 포함)·`RecordAttendance` fail-closed 검증과 5분 유예·`room.leave` 재입장·최소 인원 출석 방 수명 유지 처리, `internal/interview` `CANCELED`(`ROLE_EMPTY` 포함)·출석 면접자 기반 착석·`WAITING` 유예 분기·`questionId`·`UNAVAILABLE` 에러·core 통지 콜백 추가, `internal/voice/signaling` 대기실 면접관 전용 구독·`SEATING` 전환 시 `voice.muted` 동기화·종료 시 즉시 연결 종료 구현.
- **클라이언트**: `4010 NO_SHOW` 종료 코드 처리, `interview.state`의 `CANCELED`·`cancelReason`·`currentQuestion.questionId` 처리, `interview.error`의 `UNAVAILABLE` 처리, `WAITING` 종료 직전 로컬 카운트다운 표시, `FINISHED`/`CANCELED` 시 음성 종료 처리.

## 미해결 질문

- [x] `room.setReady`와 `participants[].ready`를 프론트엔드에서 대기실 UI에 계속 쓰는지, 이번 기회에 제거할지 → 제거([ADR-0054](../adr/0054-interview-save-question-before-share.md))
- [x] `MEM-05`(면접관 외형 랜덤 적용)를 core가 `GetInterview`의 `avatar_id`로 내려줄지, 클라이언트가 `role == INTERVIEWER`일 때 로컬 렌더링할지 → core가 `GetInterview`의 `avatar_id`를 `Avatar.IDS` 중 예약 ID로 골라 내려준다
- [x] `MEM-07`(회원 정보 공개 범위: 경력 구분, 면접 참여 횟수)을 `room.participants`에 포함할지, 별도 REST API로 조회할지 → `GetInterview`와 `room.participants`에 포함해 전달한다
- [x] `INT-09`의 "공통 질문"이 단일 면접자 지정(`targetParticipantId`)으로 충분한지, 면접자 전원 동시 지정이 필요한지 → 지금 계약(단일 지정)을 그대로 둔다
- [x] realtime 재시작 시 출석 이력 복구를 위해 `GetInterview`의 `Participant`에 `attended` 필드를 추가할지 → 추가하지 않는다
- [x] 5분 유예 중 WebSocket이 끊긴 참가자의 음성(WebRTC) 연결을 5분 내내 유지할지, 일정 시간(예: 30초) 뒤 미디어만 먼저 닫고 재접속 시 `voice.join`으로 다시 맺게 할지 → 5분 내내 유지([ADR-0053](../adr/0053-room-five-minute-grace-dropout-and-finish.md))
