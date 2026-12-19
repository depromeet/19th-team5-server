# 면접방 상태는 저장하지 않고 시각으로 계산한다

초안 | 2026-12-01 | 관련 RFC: 없음 | 상태 경계는 부분 대체됨 → [ADR-0048](0048-reservation-room-timeline-waiting-20-interview-30.md)

<!-- 한 번 쓰면 고치지 않는다. 결정이 바뀌면 새 ADR을 쓰고, 이 문서 상태를 "대체됨 → [새 ADR](...)"로만 바꾼다 -->

## 상황

노션 명세는 방 `status`를 `OPEN`, `LOCKED`(1시간 전), `WAITING`(15분 전), `IN_PROGRESS`, `FINISHED`, `CANCELED`로 둔다. 이 중 `CANCELED`만 사람(운영자)이 바꾸고, 나머지는 시각이 지나면 바뀐다. 예약 가능 여부, 취소 가능 여부, `GetParticipants`가 답할지 여부가 모두 이 상태로 갈린다.

## 결정

`interview_room`에 상태 컬럼을 두지 않는다. `canceled_at`(운영자 취소)과 `starts_at`, 지금 시각으로 계산한다. 종료 시각은 저장하지 않고 `starts_at + 30분`이다.

```kotlin
fun status(now: Instant): RoomStatus = when {
    canceledAt != null -> CANCELED
    now < startsAt - 1h -> OPEN
    now < startsAt - 15m -> LOCKED
    now < startsAt -> WAITING
    now < startsAt + 30m -> IN_PROGRESS
    else -> FINISHED
}
```

- 경계 시각은 뒤 상태다. 시작 1시간 전 정각에 보낸 취소는 `LOCKED`라서 409다
- 지금 시각은 주입한 `Clock`에서 읽는다 (기존 `ClockConfig`)
- 1시간, 15분은 코드 상수다

## 이유

| 대안 | 버린 이유 |
| --- | --- |
| `status` 컬럼 + 스케줄러가 매분 바꾸기 | 스케줄러가 늦거나 멈추면 19:00이 지났는데 `OPEN`으로 남아 취소가 된다. 서버가 여러 대면 스케줄러 중복 실행도 막아야 한다. 스케줄러가 할 일이 「시각 비교」뿐인데 그 결과를 저장할 이유가 없다 |
| `status` 컬럼 + 요청 때마다 갱신 | 읽기 요청이 쓰기를 하게 된다. 목록 조회가 방 행을 잠그거나 갱신 경합을 다뤄야 한다 |
| 경계 시각(`locked_at`, `waiting_at`)을 방마다 저장 | 방마다 규칙을 바꿀 수 있다. 하지만 지금 그런 요구가 없고, 컬럼 2개와 그 값이 `starts_at`과 어긋나지 않게 할 CHECK가 는다 |

시각으로 계산하면 상태가 틀릴 수 있는 길은 서버 시계뿐이다. 테스트도 `Clock`만 바꿔 경계를 만든다.

## 결과

- 얻는 것:
  - 스케줄러가 없다. 상태가 시각과 어긋나는 순간이 없다
  - 예약과 취소가 「지금 이 방이 어떤 상태인가」를 같은 함수로 판단한다
- 감수하는 것:
  - 1시간, 15분을 바꾸면 이미 등록된 방에도 바로 적용된다. 예약한 사람이 알던 「13:00 전까지 취소」가 바뀔 수 있다. 바꿀 때는 공지하거나 경계 시각 컬럼을 더하는 새 ADR을 쓴다
  - SQL로 「OPEN인 방」을 바로 거를 수 없다. 날짜별 목록은 `starts_at` 범위로 가져와 코드에서 상태를 붙인다
  - 노쇼 판정이 생기면 `FINISHED` 뒤에 「판정 끝남」 같은 저장 상태가 필요할 수 있다. 그때 이 계산과 함께 다시 본다
