# 운영자 API

[← API 명세 목차](README.md)

면접방 등록·취소, 개설 요청 검토, 로비 공지 관리입니다. 일반 회원 화면에서는 쓰지 않습니다. 설계는 [reservation.md](../design/reservation.md)를 봅니다.

## 운영자 API

액세스 토큰의 `roles`에 `ADMIN`이 있어야 합니다. 아니면 403 `FORBIDDEN`입니다. 일반 회원 화면에서는 쓰지 않습니다.

### POST /admin/interview-rooms — 면접방 등록

| 항목 | 내용 |
| --- | --- |
| 권한 | ADMIN |
| 응답 | 201 `InterviewRoomResponse`. `Location` 헤더 없음 |

| 필드 | 타입 | 필수 | 설명 |
| --- | --- | --- | --- |
| `title` | string | O | 보이는 글자 1~30자 |
| `roomType` | string | O | `PERSONALITY` |
| `startsAt` | string | O | 지금보다 뒤이고 **한국 시각 09·10·11·14·15·16·19·20·21시 정각**(고정 편성 9개)만 가능. 그 밖의 시각은 미래여도 400 `INVALID_REQUEST` |
| `intervieweeSeats` | number | O | 1~2 |
| `interviewerSeats` | number | O | 1~2 |
| `opensAt` | string | | 목록 공개 시각. `startsAt`보다 앞. 지난 시각이면 바로 공개. 없으면 시작 날 한국 시각 00:00 |
| `roomRequestId` | number | | 개설 요청으로 만드는 방이면 요청 ID. 성공하면 그 요청이 `OPENED`가 된다 |

```json
{
  "title": "인성면접 A룸",
  "roomType": "PERSONALITY",
  "startsAt": "2026-12-03T11:00:00Z",
  "intervieweeSeats": 2,
  "interviewerSeats": 2,
  "opensAt": "2026-12-02T23:00:00Z",
  "roomRequestId": 12
}
```

겹치는 시각의 방도 만들 수 있습니다.

**에러**: `INVALID_REQUEST`, `FORBIDDEN`, `NOT_FOUND`(없는 `roomRequestId`), `ROOM_REQUEST_ALREADY_OPENED`

### DELETE /admin/interview-rooms/{roomId} — 면접방 취소

| 항목 | 내용 |
| --- | --- |
| 권한 | ADMIN |
| 응답 | 204 |

방은 지우지 않고 `CANCELED`로 바꿉니다. 이미 취소된 방을 다시 취소해도 204입니다. 시작 시각 이후면 409 `RESERVATION_LOCKED`입니다. 그 방의 `RESERVED` 예약은 `CANCELED`(`ROOM_CANCELED`)가 되고 면접자의 면접권은 돌아옵니다. 이미 본인이 취소한 예약은 그대로(`MEMBER`)입니다.

**에러**: `FORBIDDEN`, `NOT_FOUND`, `RESERVATION_LOCKED`

### GET /admin/room-requests — 개설 요청 목록

| 항목 | 내용 |
| --- | --- |
| 권한 | ADMIN |
| 응답 | 200 `{ "items": [...] }` |

오래된 요청부터(`createdAt` 오름차순, 같으면 `id` 순) 줍니다. 항목: `id`, `title`, `startsAt`, `reason`, `status`(`RECEIVED` `IN_REVIEW` `OPENED`), `createdAt`.

```json
{
  "items": [
    {
      "id": 12,
      "title": "디자인 직무 면접",
      "startsAt": "2026-12-05T11:00:00Z",
      "reason": "디자인 직무 면접 연습이 필요해요",
      "status": "RECEIVED",
      "createdAt": "2026-12-01T12:00:00Z"
    }
  ]
}
```

**에러**: `FORBIDDEN`

### PATCH /admin/room-requests/{requestId} — 검토 시작

| 항목 | 내용 |
| --- | --- |
| 권한 | ADMIN |
| 응답 | 200 `{ "id", "status" }` |

| 필드 | 타입 | 필수 | 설명 |
| --- | --- | --- | --- |
| `status` | string | O | `IN_REVIEW`만 받는다(다른 값은 400). 개설 완료는 방 등록에 `roomRequestId`를 붙여 정한다 |

```json
{ "status": "IN_REVIEW" }
```

응답 예시: `{ "id": 12, "status": "IN_REVIEW" }`

`RECEIVED`를 `IN_REVIEW`로 바꿉니다. 이미 `IN_REVIEW`나 `OPENED`면 바꾸지 않고 현재 상태를 돌려줍니다.

**에러**: `INVALID_REQUEST`, `FORBIDDEN`, `NOT_FOUND`

### POST /admin/notices — 공지 등록

| 항목 | 내용 |
| --- | --- |
| 권한 | ADMIN |
| 응답 | 201 `NoticeResponse` ([notice.md](notice.md#noticeresponse)) |

| 필드 | 타입 | 필수 | 설명 |
| --- | --- | --- | --- |
| `title` | string | O | 보이는 글자 1~50자, 한 줄. 공백만 있으면 400 |
| `content` | string | O | 보이는 글자 1~2,000자, 줄바꿈 허용. 공백만 있으면 400 |
| `pinned` | boolean | | 고정 여부. 없으면 `false` |

```json
{ "title": "11.21 (토) 02-04시 새벽 점검 안내", "content": "서비스 안정화를 위해 점검을 진행합니다.", "pinned": true }
```

고정은 여러 건 가능합니다. 새 공지를 고정해도 기존 고정은 풀리지 않습니다. 배너에는 고정된 공지 중 최신 1건이 나옵니다(`LOB-09`). 길이 제한은 정책에 없어 개발에서 정한 값입니다.

**에러**: `INVALID_REQUEST`, `FORBIDDEN`

### PATCH /admin/notices/{noticeId} — 공지 수정·고정·고정 해제

| 항목 | 내용 |
| --- | --- |
| 권한 | ADMIN |
| 응답 | 200 `NoticeResponse` |

보낸 필드만 바뀝니다(`title`, `content`, `pinned`). 고정은 `{ "pinned": true }`, 해제는 `{ "pinned": false }`입니다. 값은 등록과 같은 규칙입니다. 작성일(`createdAt`)은 바뀌지 않아 목록 순서도 그대로입니다.

`null`, 모르는 필드, 타입이 틀린 값, 바꿀 값이 하나도 없는 요청(`{}`)은 400 `INVALID_REQUEST`입니다.

**에러**: `INVALID_REQUEST`, `FORBIDDEN`, `NOT_FOUND`

### DELETE /admin/notices/{noticeId} — 공지 삭제

| 항목 | 내용 |
| --- | --- |
| 권한 | ADMIN |
| 응답 | 204 |

행을 지우며 되돌릴 수 없습니다. 이미 지운 공지를 다시 지우면 404입니다.

**에러**: `FORBIDDEN`, `NOT_FOUND`
