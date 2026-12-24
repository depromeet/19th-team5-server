# 알림 설계

담당: 노을 | 최종 갱신: 2026-12-24

## 개요

core의 `notification` 모듈이 인앱 알림을 만들고, 목록·읽음 API와 실시간 전달을 맡는다. 정책은 `NTF-01`, `NTF-02`다. 이슈 [#193](https://github.com/depromeet/19th-team5-server/issues/193). **구현된 것은 테이블, 목록·읽음 API, 방 취소 알림, 탈퇴 삭제(PR 1), 스케줄러 알림과 30일 삭제(PR 2), 실시간 전달 SSE(PR 3)다.**

## 목표와 비목표

**목표**

- `NTF-02`의 알림 여섯 유형을 한 사람에게 방마다 유형별로 한 번만 만든다
- 방 취소가 커밋되면 취소 알림 행도 반드시 함께 커밋된다
- 알림의 원본은 `notification` 테이블이다. 실시간 전달이 실패해도 목록 조회로 모두 볼 수 있다

**비목표**

- 이메일, 웹 푸시, 메시지 브로커
- 개설 요청 알림, 좋아요 알림 (`NTF-02`에 없다)
- core 여러 대 사이의 실시간 전달

## 서버별 역할

- core (Kotlin): 알림 생성, 저장, API, SSE
- realtime (Go): 바뀌는 것이 없다. 지금처럼 방 취소를 core에 알리면 core가 알림을 만든다

## 데이터

| 컬럼 | 타입 | 설명 |
| --- | --- | --- |
| `id` | `BIGINT` identity | |
| `member_id` | `BIGINT` FK `member` | 받는 사람 |
| `type` | `VARCHAR(30)` | 아래 표의 유형. `CHECK`로 제한 |
| `room_id` | `BIGINT` FK `interview_room` | |
| `reservation_id` | `BIGINT` FK `reservation` | 받는 사람의 예약. 결과 화면 이동에 쓴다 |
| `cancel_reason` | `VARCHAR(30)` NULL | `OPERATOR`, `UNDERSTAFFED`. 방 취소 알림만 |
| `read_at` | `TIMESTAMPTZ` NULL | NULL이면 안 읽음 |
| `created_at` | `TIMESTAMPTZ` | |

- `UNIQUE (member_id, type, room_id)`: 모든 생성은 `INSERT ... ON CONFLICT DO NOTHING`이다. 스케줄러가 겹쳐 돌거나 realtime이 취소를 다시 보고해도 한 행이다
- 인덱스: `(member_id, created_at DESC, id DESC)` 목록, `(created_at)` 삭제
- 문구는 저장하지 않는다. 방 제목과 시작 시각은 조회할 때 `interview_room`에서 읽는다 (방은 수정·삭제하지 않는다)
- 취소 사유는 방 행에 없으므로([ADR-0049](../adr/0049-reservation-cancel-understaffed-rooms-with-scheduler.md)) 만들 때 저장한다

## 흐름

### 방 취소: 취소와 같은 트랜잭션

| 취소 지점 | 사유 |
| --- | --- |
| `InterviewRoomService.cancel` (운영자) | `OPERATOR` |
| `RoomCapacityService.check` (예약 마감 인원 미달) | `UNDERSTAFFED` |
| `InterviewLifecycleService.closeRoom` (노쇼 확정 인원 미달) | `UNDERSTAFFED` |
| `InterviewLifecycleService.cancel` (realtime 보고) | `UNDERSTAFFED` |

- 예약 상태를 바꾼 **뒤**(`closeRoom`은 `markNoShows`까지 한 뒤) 알림 서비스의 메서드 하나를 같은 트랜잭션에서 부른다
- 대상: 그 방의 예약 중 본인이 취소한 것(`cancel_reason = 'MEMBER'`)을 뺀 전부. 노쇼, 중도 이탈도 포함하고 탈퇴 회원은 뺀다
- 면접권 환불 여부(`ticketRefunded`)는 저장하지 않고 목록을 읽을 때 예약으로 정한다. 면접자 예약이 `CANCELED`면 true, 아니면(`NO_SHOW`, `RESERVED`) false, 면접관은 null. 방이 취소된 뒤에 이탈 보고가 오면 예약이 `NO_SHOW`로 바뀌어(`INT-11`) 저장한 값은 틀리게 된다
- 탈퇴와 겹치는 경우. 탈퇴의 회원 행 잠금만으로는 알림 `INSERT`가 기다리지 않는다
  - 탈퇴가 이메일(unique)을 지우는 `UPDATE`를 보낸 뒤: `FOR KEY SHARE`가 기다렸다가 `WITHDRAWN`을 보고 뺀다
  - 보내기 전: 알림이 만들어지고, 탈퇴의 알림 삭제가 지운다. 알림 삭제는 회원 행 `UPDATE`가 나간 뒤에 해야 한다

### 시간 알림과 결과 도착: 1분 스케줄러

`NotificationScheduler`가 `notification.interval`(기본 1분)마다 돈다. 「시작」은 `interview_room.starts_at`이다. 모든 유형에서 취소된 방과 탈퇴 회원은 뺀다.

| 유형 | 만드는 구간 | 대상 예약 (`RESERVED`, `ATTENDED`) | 추가 조건 |
| --- | --- | --- | --- |
| `RESERVATION_LOCKED` | 시작 -60분 ~ -10분 | 전원 | `capacity_checked_at IS NOT NULL` |
| `WAITING_ROOM_SOON` | 시작 -10분 ~ 시작 | 전원 | `capacity_checked_at IS NOT NULL` |
| `DOCUMENTS_ARRIVED` | 시작 ~ +20분 | 면접관 | `capacity_checked_at IS NOT NULL` |
| `RESULT_ARRIVED` | 시작 ~ +3일 | 면접자 | 결과가 열렸다 |
| `ROOM_CANCELED` | (위 「방 취소」) | | |

- 시간 알림은 유형마다 `INSERT ... SELECT` 한 문장이고 유형별로 따로 커밋한다
- 알림을 넣을 때 회원 행에 `FOR KEY SHARE`, 방 행에 `FOR SHARE`를 건다. 방 취소는 키가 아닌 `canceled_at`을 바꾸므로 `FOR KEY SHARE`로는 커밋 전인 취소를 기다리지 않는다
- 결과 도착은 판정을 쓰기 트랜잭션 밖에서 하고, 넣을 때 예약 상태·취소·탈퇴를 다시 확인한다. 결과 도착과 서류 도착은 예약 행에도 `FOR SHARE`를 건다(시작 뒤라 이탈 처리와 겹칠 수 있다). 이탈은 방을 바꾸지 않고 예약만 `NO_SHOW`로 바꾸므로, 예약을 잠그지 않으면 방 잠금을 기다린 뒤에도 옛 상태가 보인다. 잠금 순서(회원, 방, 예약)는 이탈 처리와 같다
- 늦어지는 정도: 스케줄러 주기(1분)와 처리 시간만큼 늦다. 예약 잠금은 1분 주기인 인원 검사를 먼저 거쳐 최대 2분쯤 늦다
- 알림 생성·삭제는 전용 스케줄러 스레드(`notificationTaskScheduler`)에서 돈다. 잠금을 기다려도 노쇼 확정과 인원 검사는 밀리지 않는다
- 구간이 지나면 만들지 않는다. 서버가 멈췄다 켜져도 지난 「곧 열려요」는 보내지 않는다
- 시간 알림 세 유형은 인원 검사가 끝난 방만 본다. 검사 전에 보내면 곧 취소될 방에 알림이 간다(서버가 멈췄다 켜져 검사가 밀린 경우)
- 결과가 열렸는지는 `ResultService`의 판정(`EVL-03`)을 그대로 쓴다. 조건을 SQL로 다시 쓰지 않는다
- 제출 트랜잭션에서 만들지 않는 이유는 [ADR-0061](../adr/0061-notification-insert-cancel-in-transaction-others-by-scheduler.md)에 있다
- 평가표가 한 장도 없어도 면접 당일 24시(`EVL-03`)에 결과가 열리면 보낸다
- 유형 하나(결과는 방 하나)가 실패해도 나머지는 계속하고, 다음 주기에 다시 한다

### 실시간 전달 (SSE)

1. 브라우저 → core: `GET /api/v1/notifications/stream` (`Authorization` 헤더)
2. 알림 `INSERT ... RETURNING member_id` → 트랜잭션 커밋 → `@TransactionalEventListener`(커밋 뒤)
3. core → 그 회원의 연결: `event: notification`, `data: {}` (「새 알림이 있음」만. 데이터가 비면 브라우저가 이벤트를 버려 빈 객체를 싣는다)
4. 브라우저는 목록을 다시 조회한다

- 연결 목록은 core 메모리에 둔다. core가 한 대라는 전제다. 늘리면 다른 서버의 알림은 실시간으로 오지 않는다(목록에는 있다)
- 브라우저 `EventSource`는 `Authorization` 헤더를 못 보내므로 프론트는 `fetch` 스트리밍으로 받는다. 토큰을 주소에 싣지 않는다
- 서버는 30초마다 주석 줄(heartbeat)을 보내고, 액세스 토큰이 만료되는 시각에 연결을 닫는다. 프론트는 재발급 후 다시 연결하고 목록을 다시 조회한다
- 탭마다 연결한다. 회원당 5개를 넘으면 가장 오래된 것을 닫는다
- 서버가 종료할 때 연결을 모두 닫고, 종료 중에 다시 붙는 연결도 바로 닫는다. 남기면 웹 서버가 진행 중인 요청으로 보고 기다린다
- 전송 실패는 알림 저장에 영향을 주지 않는다. 느린 연결이 방 취소 요청이나 스케줄러를 붙잡지 않도록 전송은 별도 스레드에서 한다
- 연결마다 보내는 스레드는 하나다. 보내는 동안 온 신호는 하나로 묶어, 읽지 않는 연결에 보낼 것이 쌓이지 않게 한다. 그런 연결은 Tomcat 쓰기 제한(기본 60초)이 지나면 실패해 목록에서 빠진다
- 감수하는 것: 로그아웃·탈퇴·비밀번호 변경 뒤에도 연 연결은 액세스 토큰 만료까지 남는다. 신호에는 내용이 없고, 탈퇴 회원에게는 알림이 생기지 않는다

### 보관과 탈퇴

- 만든 지 30일(`NTF-01`)이 지난 행은 1시간마다 지운다. 목록도 같은 기간만 읽는다
- 탈퇴(`AuthService.withdraw`)는 그 회원의 알림을 같은 트랜잭션에서 지운다. 스케줄러 알림과 겹쳐 남은 행은 읽을 사람이 없고 30일 뒤 지워진다

## API

| 메서드 | 권한 | 응답 |
| --- | --- | --- |
| `GET /api/v1/notifications` | `notification:read` 본인 | 200 |
| `GET /api/v1/notifications/stream` | `notification:read` 본인 | 200 `text/event-stream` |
| `PUT /api/v1/notifications/{notificationId}/read` | `notification:update` 본인 | 204. 이미 읽었어도 204. 남의 것·없는 것은 404 |

```json
{
  "unreadCount": 1,
  "items": [
    {
      "notificationId": 31,
      "type": "ROOM_CANCELED",
      "roomId": 12,
      "reservationId": 88,
      "roomTitle": "저녁 인성 면접",
      "startsAt": "2026-12-24T11:00:00Z",
      "cancelReason": "UNDERSTAFFED",
      "ticketRefunded": true,
      "read": false,
      "createdAt": "2026-12-24T10:00:12Z"
    }
  ]
}
```

- 최신순. 페이지네이션은 없다([REST API 공통 규칙](../api/README.md))
- 화면 문구와 이동할 화면은 프론트가 `type`으로 정한다
- 권한 키는 [권한 설계](authz.md)에 있다

## 구현 순서

| PR | 범위 |
| --- | --- |
| 1 | 마이그레이션, 목록·읽음 API, 방 취소 알림, 탈퇴 삭제, `docs/api/notification.md` |
| 2 | 스케줄러 알림, 30일 삭제 |
| 3 | SSE |

## 확인할 것

- 공용 개발 서버의 Vercel `/api` rewrite가 SSE를 끊는지 ([RFC-0003](../rfc/0003-lobby-realtime-chat-and-notifications.md)). 배포한 뒤에만 확인할 수 있다([`DEPLOY.md`](../../DEPLOY.md) "7. 확인"). 끊으면 Caddy 직접 경로를 연다

## 관련 결정

- [방 취소 알림은 같은 트랜잭션에서, 나머지는 스케줄러로 만든다](../adr/0061-notification-insert-cancel-in-transaction-others-by-scheduler.md)
- [로비 아바타 동기화·월드 채팅 도입 및 실시간 알림 경계 분리](../rfc/0003-lobby-realtime-chat-and-notifications.md) (SSE를 core에 둔다)
