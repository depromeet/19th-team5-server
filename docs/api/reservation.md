# 예약 API

[← API 명세 목차](README.md)

면접방 예약, 내 예약 조회, 예약 취소입니다. 면접방 조회는 [room.md](room.md)를 봅니다. 설계는 [reservation.md](../design/reservation.md)를 봅니다.

## ReservationResponse

예약 응답, 내 예약 목록의 한 항목, 내 예약 상세(면접 출입증)가 모두 같습니다.

| 필드 | 타입 | 설명 |
| --- | --- | --- |
| `id` | number | 예약 ID. 평가·결과·좋아요 API가 이 값을 쓴다 |
| `status` | string | `RESERVED` `ATTENDED` `CANCELED` `NO_SHOW` |
| `cancelReason` | string \| null | 취소된 예약만. `MEMBER`(본인 취소), `ROOM_CANCELED`(방 취소) |
| `role` | string | `INTERVIEWEE` `INTERVIEWER` |
| `room` | object | `id`, `title`, `scheduleType`, `status`(방 상태, 읽은 시각 기준), `startsAt`, `endsAt`(자유방에서 `null`인 경우는 [room.md](room.md#interviewroomresponse)), `intervieweeSeats`·`interviewerSeats`(각 `{total, remaining}`. 역할별 정원과 남은 자리, 채워진 수는 `total - remaining`) |
| `waitingRoomOpensAt` | string | 대기실이 열리는 시각. **`startsAt`과 같다**. 자유방은 만든 시각이라 이미 열려 있다 |
| `cancelableUntil` | string \| null | 이 시각 전까지 취소할 수 있다(시작 1시간 전). 그 정각부터는 취소할 수 없다. 자유방은 `null`이고 `room.status`가 `OPEN`인 동안 취소할 수 있다 |
| `ticketReward` | number | 받을 예정인 면접권. 면접관 1, 면접자와 자유방 0. 평가표 제출 조건을 마쳐야 실제로 지급한다 |
| `createdAt` | string | |

```json
{
  "id": 501,
  "status": "RESERVED",
  "cancelReason": null,
  "role": "INTERVIEWEE",
  "room": {
    "id": 31,
    "title": "인성면접 A룸",
    "scheduleType": "REGULAR",
    "status": "OPEN",
    "startsAt": "2026-12-03T11:00:00Z",
    "endsAt": "2026-12-03T11:50:00Z",
    "intervieweeSeats": { "total": 2, "remaining": 2 },
    "interviewerSeats": { "total": 2, "remaining": 1 }
  },
  "waitingRoomOpensAt": "2026-12-03T11:00:00Z",
  "cancelableUntil": "2026-12-03T10:00:00Z",
  "ticketReward": 0,
  "createdAt": "2026-12-01T12:00:00Z"
}
```

---

## POST /reservations — 예약

| 항목 | 내용 |
| --- | --- |
| 권한 | 로그인 (`MEMBER`) |
| 응답 | 201 `ReservationResponse`. `Location: /api/v1/reservations/{id}` |

| 필드 | 타입 | 필수 | 설명 |
| --- | --- | --- | --- |
| `roomId` | number | O | |
| `role` | string | O | `INTERVIEWEE` 또는 `INTERVIEWER` |

```json
{ "roomId": 31, "role": "INTERVIEWEE" }
```

면접자는 면접권 1장을 바로 쓰고, 면접관은 쓰지 않습니다. 시작 1시간 전 정각부터는 예약할 수 없습니다.

[자유방](room.md#자유방)은 운영자가 시작하기 전까지 예약할 수 있고, 면접권과 서류를 확인하지 않습니다. 끝나지 않은 다른 자유방을 예약했으면 `ALREADY_RESERVED`입니다.

여러 조건이 겹치면 **먼저 나온 오류 하나만** 줍니다.
`400` → `NOT_ONBOARDED` → `MEMBER_RESTRICTED` → `404` → `RESERVATION_LOCKED` → `ALREADY_RESERVED` → `ROOM_FULL` → `PROFILE_INCOMPLETE`(면접자만) → `NOT_ENOUGH_TICKETS`(면접자만)

`PROFILE_INCOMPLETE` 응답에는 `requiredOneOf`(등록할 수 있는 서류 종류 배열, 현재 `["EXPERIENCE","COVER_LETTER","PORTFOLIO"]`)가 붙습니다.

**에러**: `INVALID_REQUEST`, `FORBIDDEN`, `NOT_ONBOARDED`, `MEMBER_RESTRICTED`, `NOT_FOUND`, `RESERVATION_LOCKED`, `ALREADY_RESERVED`, `ROOM_FULL`, `PROFILE_INCOMPLETE`, `NOT_ENOUGH_TICKETS`

---

## GET /reservations — 내 예약 목록

| 항목 | 내용 |
| --- | --- |
| 권한 | 본인 |
| 응답 | 200 `{ "items": [ReservationResponse] }` |

| 쿼리 | 타입 | 필수 | 설명 |
| --- | --- | --- | --- |
| `status` | string | | `RESERVED` `CANCELED` `ATTENDED` `NO_SHOW` 중 하나로 거른다. 없으면 모든 상태 |

방 시작 시각(자유방은 만든 시각) 순, 같으면 예약 `id` 순입니다. 응답에 다른 회원 정보는 없습니다.

**에러**: `INVALID_REQUEST`, `FORBIDDEN`

---

## GET /reservations/{reservationId} — 내 예약 상세 (면접 출입증)

| 항목 | 내용 |
| --- | --- |
| 권한 | 본인 |
| 응답 | 200 `ReservationResponse` |

남의 예약과 없는 예약은 같은 404입니다.

**에러**: `FORBIDDEN`, `NOT_FOUND`

---

## DELETE /reservations/{reservationId} — 예약 취소

| 항목 | 내용 |
| --- | --- |
| 권한 | 본인 |
| 응답 | 204 |

- 면접자 예약을 취소하면 면접권 1장이 돌아옵니다.
- 이미 취소된 예약도 204입니다(운영자가 방을 먼저 취소한 경우 포함, 환불은 한 번뿐).
- 시작 1시간 전 정각부터는 409 `RESERVATION_LOCKED`입니다.
- 자유방은 운영자가 시작하기 전까지 취소할 수 있고(출석한 예약 포함) 돌려줄 면접권이 없습니다. 시작한 뒤에는 409 `RESERVATION_LOCKED`입니다.
- 같은 방을 다시 예약하면 새 예약 ID가 생깁니다.

**에러**: `FORBIDDEN`, `NOT_FOUND`, `RESERVATION_LOCKED`
