# 5분 재접속 유예·중도 이탈 방 취소와 면접 종료 통지를 realtime에 도입한다

승인 | 2026-12-19 | 관련 RFC: [rfc/0002-interview-policy-alignment.md](../rfc/0002-interview-policy-alignment.md)

## 상황

[MOING 서비스 정책](../policy.md)은 면접 중 연결이 끊기거나 방을 나가도 5분 안에 재접속하면 이어서 진행하고, 5분이 지나면 중도 이탈을 확정해 노쇼와 동일하게 처리하며 한쪽 역할이 0명이 되면 방을 취소하도록 정한다(`INT-01`, `INT-11`). 또한 정상·조기 종료 시 실제 종료 시각을 기준으로 평가표 제출을 개시한다(`INT-08`). 기존 realtime 서버는 재접속 유예가 30초이고 `room.leave`가 즉시 영구 퇴장이었으며, `WAITING` 유예 분기·중도 이탈 보고(`ReportDropout`)·`ROLE_EMPTY` 취소·종료 통지(`FinishInterview`)·출석 방 수명 유지가 없었다.

## 결정

1. **5분 재접속 유예와 `room.leave` 내부 유예 타이머(`awayTimers` + 세대 번호 `awayGen`)**:
   - 기본 재접속 유예(`defaultGracePeriod`)를 30초에서 5분으로 늘리고, WebSocket이 끊긴 참가자의 음성(WebRTC) 연결은 기존 `voice.Disconnect`/`Reconnect` 경로 그대로 5분 동안 유지한 뒤 만료 시 `voice.Leave`로 닫는다.
   - 비시연방의 `SEATING`·`INTERVIEWING` 중 `room.leave`를 받으면 WebSocket(`1000`), 음성 연결, 공간 아바타, `room.participants` 목록은 즉시 정리하되 내부 `awayTimers`로 5분 유예를 추적한다. 5분 안에 재입장하면 `awayTimer`를 정지하고 기존 `participantId`로 복귀한다.
   - `time.Timer.Stop()`은 이미 발화한 콜백의 완료를 기다리지 않으므로, `awayGen` 세대 번호를 둔다. 재입장하면 그 참가자의 `awayGen`을, `FINISHED`/`CANCELED` 전이와 서버 종료에서는 모든 참가자의 `disconnectGen`과 진행 중인 `awayTimer`의 `awayGen`을 증가시키고, 만료 핸들러 앞부분에 `r.closed || r.isTerminalStage()`와 세대 일치 가드를 둔다.
2. **`WAITING` 자원 정리 유예와 `SEATING` 진입 시 유예 일괄 시작**:
   - `WAITING` 단계에서 연결이 끊긴 참가자도 5분 유예 만료 시 음성·공간·목록·면접 방 연결 목록만 정리하고, 출석 이력(`r.attended`)은 유지하며 중도 이탈(`ReportDropout`, `4010 NO_SHOW`, `interview.Dropout`)은 확정하지 않는다(`INT-01`).
   - 비시연방이 `SEATING`에 진입할 때 현재 `CONNECTED`가 아닌 모든 출석 참가자에 대해 그 시점부터 5분 중도 이탈 유예 타이머를 시작한다(`RECONNECTING` 참가자는 `graceTimer`를 `SEATING` 시작 기준 5분으로 재설정, 이미 정리된 이탈자는 `awayTimers` 시작).
3. **비시연방 출석자 1명 이상 방 수명 예외 및 `FINISHED`/`CANCELED` 즉시 정리**:
   - 비시연방(`r.interview != nil`)에 출석자가 1명 이상(`len(r.attended) > 0`)이면 `FINISHED`·`CANCELED` 전까지 전원이 일시 이탈하거나 유예 상태여도 방을 메모리에서 제거하지 않는다. 시연방은 기존대로 빈 방 즉시 삭제를 유지한다.
   - 출석 기록(`RecordAttendance`)을 기다리는 동안 연결이 모두 끊긴 참가자도 출석자다. 기록이 끝나면 면접 진행 방에 `Join`과 `Leave`를 차례로 불러 출석을 세고 면접 타이머를 시작한다.
   - `FINISHED`·`CANCELED`로 전이하면 진행 중인 모든 `graceTimer`·`awayTimer`를 정지·무효화하고, 이미 연결이 끊긴 `RECONNECTING` 참가자를 즉시 정리한다. 종료·취소 상태에서 발생하는 `handleDisconnect`도 재접속이 `4012`로 불가능하므로 5분 유예 없이 즉시 퇴장 처리해 방 메모리를 바로 해제한다.
4. **중도 이탈 확정(`ReportDropout`), `ROLE_EMPTY` 방 취소, `FinishInterview` 직결**:
   - `room.Options`에 선택적 인터페이스 `DropoutReporter`를 추가한다(쓰는 쪽 패키지 `room`에 정의, `AttendanceRecorder`와 동일). 비시연방 `SEATING`·`INTERVIEWING` 유예 만료 시 `r.droppedOut[memberID] = true`를 기록해 이후 재입장을 `4010 NO_SHOW`로 차단하고(`4012` 우선 유지), `hub`의 `coreWG` + `shutdownCh` 취소 감시로 `ReportDropout`을 비동기 호출한다.
   - `interview.Room.Dropout`은 `r.attended`·`r.roles`에서 제거하고 `r.seated` 제거는 `SEATING` 단계로만 한정한다(`INTERVIEWING` 이후 `seatedParticipantIds` 불변식 준수). 비시연방 `SEATING`·`INTERVIEWING`에서 한쪽 역할의 출석 참가자가 0명이 되면 `CANCELED`(`cancelReason: "ROLE_EMPTY"`)로 전이해 음성을 닫고 `CancelInterview(ROLE_EMPTY)`를 보고한다.
   - `interview.Options.OnFinish`를 추가해 `enter(stageFinished)`에서 호출하고, `cmd/realtime`의 `interviewRoomFactory`가 `OnCancel`과 같은 `asyncTracker`로 `coreClient.FinishInterview`에 직결한다(시연방 제외).

## 이유

- **`room.leave`를 `participants`에서 즉시 빼고 `awayTimers`로 분리**: 명시적으로 나간 참가자를 화면에 `RECONNECTING`으로 5분간 남기지 않으면서도 `INT-11`의 5분 재입장 계약을 지킬 수 있다.
- **`WAITING`에서도 5분 자원 정리 유예 유지**: `WAITING`에 유예 타이머를 아예 두지 않으면 대기실 초반에 끊긴 참가자의 WebRTC 연결과 아바타가 최대 25분 방치되고, 19분 전 끊긴 면접관이 `SEATING` 진입 시 자동 착석되는 문제가 생긴다.
- **출석자 1명 이상 방 유지와 `FINISHED`/`CANCELED` 즉시 정리**: 1~2명 출석 후 전원 일시 이탈 시 방을 삭제하면 `r.attended`가 유실되어 노쇼 판정 오취소·`4010` 오차단이 발생한다. 비시연방은 `waiting_room_open_time + 10m`(`CANCELED`) 또는 `start_time + duration`(`FINISHED`)에 종료 상태에 도달하므로 메모리가 누수되지 않는다. 이 타이머는 첫 `interview.Join`에서 시작하므로, 출석자가 있는데 `Join`이 불리지 않는 경로가 없어야 한다. 반대로 종료·취소 후에는 재접속이 `4012`로 불가능하므로 `RECONNECTING` 참가자를 남기거나 5분 유예를 걸면 방 해제가 지연되거나 영구 잔류한다.
- **`OnFinish`의 `interview` ↔ `cmd/realtime` 직결**: [ADR-0052](0052-room-waiting-timeline-attendance-and-noshow-cancel.md)의 `OnCancel`과 같은 이유로 `room`에 중계 인터페이스를 늘리지 않고 `cmd/realtime`이 직접 연결한다.

## 결과

- 얻는 것: 정책(`INT-01`, `INT-08`, `INT-11`)의 5분 재접속 유예, `room.leave` 재입장, 중도 이탈 보고·재입장 차단, 한쪽 역할 0명 방 취소, 정상·조기 종료 통지가 패키지 경계와 타이머·종료 안전성을 유지한 채 동작한다.
- 감수하는 것: 끊긴 참가자의 WebRTC 연결이 최대 5분 동안 유지되며, 서버 재시작 시 메모리의 `droppedOut`·유예 타이머 상태는 사라진다.
