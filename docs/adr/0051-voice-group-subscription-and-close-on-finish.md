# 음성 시그널링은 도메인 중립 구독 그룹으로 대기실 음성을 분리하고, 면접 종료 시 음성 연결을 즉시 닫는다

승인 | 2026-12-19 | 관련 RFC: 없음

## 상황

[MOING 서비스 정책](../policy.md)의 `INT-03`(대기실 면접관 간 음성 대화)과 `INT-08`(면접 종료 시 음성 연결 즉시 종료)을 실시간 서버에 반영해야 한다.

- `WAITING` 단계에서는 면접관(`INTERVIEWER`)끼리만 음성과 음소거 상태를 공유하고, 면접자(`INTERVIEWEE`)는 누구와도 음성을 주고받지 않는다. `SEATING`으로 넘어가면 방 전체가 서로 구독한다.
- `FINISHED`로 넘어가면(정상 종료·조기 종료 모두) WebSocket 연결은 종료 화면 표시를 위해 유지하되, 방의 모든 음성 연결은 즉시 닫아야 한다. 기존 [ADR-0028](0028-interview-manage-stage-in-memory.md)은 `FINISHED`에서도 음성을 닫지 않고 두기로 했었다.
- [실시간 서버 패키지 규칙](../../services/realtime/README.md)에 따라 `interview`, `room`, `voice` 패키지는 서로 import하지 않는다. 단계와 역할에 따른 음성 구독 분리와 종료 시 음성 닫기를 어느 경계에 둘지 정해야 했다.

## 결정

- `voice/signaling`은 면접 단계나 역할을 알지 않고, 참가자별 구독 그룹 문자열(`group string`)만 관리한다.
  - 같은 비어 있지 않은 그룹에 속한 참가자끼리만 상호 구독하고 `voice.muted`를 주고받는다. 그룹이 빈 문자열(`""`)인 참가자는 누구와도 구독하지 않는다(기본값 `""`, fail-closed).
  - `signaling.Room.SetGroups(ctx, groups)`는 방 참가자 전체의 그룹 스냅샷으로 그룹 맵을 교체한다. `media.Conn`에 `Unsubscribe`가 없으므로 그룹 변경은 구독 추가(단조 확장)만 지원하며 기존 구독을 해지하지 않는다.
  - `SetGroups`로 새로 같은 비어 있지 않은 그룹이 된 쌍은 상호 구독하고, 음소거 중인 상대의 `voice.muted`(`muted: true`)를 새 구독자에게 동기화한 뒤, 영향받은 참가자당 재협상(`renegotiationNeeded`)을 한 번만 요청한다.
  - `voice.leave`가 발생해도 그 참가자의 그룹 설정은 지우지 않고, 실제로 구독 중이던 상대에게만 재협상과 `voice.muted`(`muted: false`)를 보낸다.
- 면접 단계·역할과 구독 그룹의 대응은 `room`이 맡는다.
  - `WAITING`에서는 `INTERVIEWER`를 `"interviewer"`, `INTERVIEWEE`를 `""`에 배정하고, `SEATING`·`INTERVIEWING`에서는 전원을 `"all"`에 배정한다. 면접 진행 방이 없는 단독 음성 방은 전원 `"all"`로 둔다.
  - `interview.Options.OnStageChange` 콜백으로 단계 전이를 `room`에 알리고, `room`은 자신의 방 고루틴에서 그룹을 갱신한다.
- `FINISHED` 단계에 진입하면 `room`은 즉시 `r.voice` 참조를 비우고 `hub`가 수명을 추적하는 `WaitGroup`으로 `voice.Close(ctx)`를 비동기 실행한다. 이후 들어오는 `voice.*` 메시지는 에러 없이 무시하고, WebSocket 연결은 유지한다. 서버 종료(`hub.shutdown`)는 진행 중인 비동기 `voice.Close`가 모두 끝난 뒤 반환한다.

## 이유

- **도메인 중립 그룹 추상화 (`group string`):**
  - `voice/signaling`에 면접 단계나 역할을 넣으면 `signaling`이 면접 도메인 규칙에 묶이고, `room`과 `interview`의 역할을 중복 정의하게 된다.
  - `group string` 하나로 분리하면 `signaling`은 면접 도메인을 전혀 알지 않은 채 대기실 격리와 전체 확장을 모두 표현할 수 있다. 기본값을 `""`로 두면 단계 정보가 아직 도착하지 않은 짧은 구간에도 의도치 않은 음성 노출을 막는다(fail-closed).
- **단조 확장 계약과 `media.Conn` 무변경:**
  - 면접 흐름은 `WAITING`(면접관 격리) → `SEATING`(전원 확장) → `FINISHED`(전원 종료)로만 흐르며, 이미 연결된 구독을 일부만 해지하는 경우가 없다.
  - `media.Conn`에 `Unsubscribe`를 추가하지 않고 단조 확장으로 두면 미디어 계층과 Pion 트랙 관리를 복잡하게 만들지 않는다.
- **`FINISHED` 시 음성 즉시 비동기 종료 및 `hub` 수명 추적:**
  - `signaling.Room.Close`는 모든 WebRTC 연결이 닫힐 때까지 대기한다. `room` 고루틴에서 동기 호출하면 종료 직후 `room.*`·`interview.*` 처리가 막히므로 비동기로 실행하되, `hub`의 `WaitGroup`으로 추적해 서버 종료 시 `driver.Close()`보다 먼저 끝나도록 보장한다.
  - [ADR-0028](0028-interview-manage-stage-in-memory.md)의 "WebSocket 유지"는 그대로 두어 종료 화면 표시를 깨지 않으면서, `INT-08`의 "면접 종료 시 음성 즉시 종료" 요구를 만족한다.

## 결과

- 얻는 것: `interview`, `room`, `voice` 간 패키지 의존 규칙을 깨지 않으면서 `INT-03`과 `INT-08`을 충족한다. 대기실에서 음소거한 상태가 `SEATING` 진입 시 새로 연결되는 상대에게 정확히 동기화된다.
- 감수하는 것: 추후 같은 방 안에서 이미 구독한 쌍의 음성을 다시 분리해야 하는 요구가 생기면 `media.Conn`에 `Unsubscribe`를 추가해야 한다.
