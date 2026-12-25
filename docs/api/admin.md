# 운영자 API

[← API 명세 목차](README.md)

면접방·회원·개설 요청·공지·월드 채팅 관리와 감사 로그입니다. 일반 회원 화면에서는 쓰지 않습니다. 설계는 [admin.md](../design/admin.md)를 봅니다.

## 운영자 API

액세스 토큰의 `roles`에 `ADMIN`이 있어야 합니다. 아니면 403 `FORBIDDEN`입니다.

### 공통 규칙

- **회원 표시**: 회원은 `{ "memberId": 7, "nickname": "모잉" }`으로 줍니다. 탈퇴했으면 `nickname`이 `"탈퇴한 사용자"`, 온보딩 전이면 `null`입니다.
- **사유**: `reason`은 보이는 글자 1~200자이고 줄바꿈을 쓸 수 있습니다. 공백만 있으면 400입니다. 회원에게 공개되지 않습니다(`OPS-07`).
- **작업이 거절되면**: 지금 상태에서 할 수 없는 작업은 409 `ADMIN_ACTION_CONFLICT`이고 이유는 `detail`에 있습니다.
- **`requestId`**: 두 번 실행하면 두 번 반영되는 작업이 받습니다. 입력 화면을 열 때 UUID를 만들고, 다시 보낼 때 같은 값을 씁니다. 이미 처리한 요청이면 바꾸지 않고 204를 줍니다. 같은 `requestId`로 대상이나 내용이 다르면 409 `ADMIN_ACTION_CONFLICT`입니다.
- **검색어**: 대소문자를 구분하지 않는 부분 일치입니다. 접속 기록에 남지 않도록 본문으로 받습니다.

#### 목록 나눠 받기

회원 검색, 회원의 예약 이력과 면접권 내역, 월드 채팅 검색, 감사 로그는 50건씩 줍니다.

```json
{ "items": [], "nextPageToken": "MjAyNi0xMi0yNFQxMTowMDowMFogMTI" }
```

`nextPageToken`을 다음 요청의 `pageToken`으로 보냅니다. `null`이면 마지막입니다. 다른 조건은 처음과 똑같이 보냅니다. 값의 형식은 해석하지 않습니다. 잘못된 `pageToken`은 400 `INVALID_REQUEST`입니다.

#### 값 목록

| 이름 | 값 |
| --- | --- |
| `AdminReservationStatus` | `RESERVED`, `ATTENDED`, `NO_SHOW`(노쇼), `DROPPED_OUT`(중도 이탈), `CANCELED` |
| `CompensationStatus` | `NOT_ELIGIBLE`(보상할 수 없음), `AVAILABLE`(전원 노쇼), `COMPENSATED`(보상함) |
| `TicketTransactionType` | `CARRYOVER`(이월), `SIGNUP`(가입), `RESERVE`(예약), `REFUND`(환불), `REFUND_REVERSAL`(환불 취소), `REWARD`(평가 보상), `ADMIN_GRANT`(운영자 지급), `ADMIN_REVOKE`(운영자 회수) |
| `AuditAction` | `ROOM_CREATE`, `ROOM_CANCEL`, `ROOM_START`, `OUTAGE_COMPENSATE`, `TICKET_GRANT`, `TICKET_REVOKE`, `WARNING_CANCEL`, `RESTRICTION_LIFT`, `NOTICE_CREATE`, `NOTICE_UPDATE`, `NOTICE_DELETE`, `CHAT_DELETE` |

### GET /admin/interview-rooms — 면접방 목록

| 항목 | 내용 |
| --- | --- |
| 권한 | ADMIN |
| 응답 | 200 `{ "items": [...] }` |

| 쿼리 | 타입 | 필수 | 설명 |
| --- | --- | --- | --- |
| `date` | string | | 한국 날짜 `YYYY-MM-DD`. 없으면 오늘 |
| `status` | string | | `RoomStatus`. 없으면 모두 |

시작 시각 오름차순입니다. 공개 전인 방과 취소된 방도 나옵니다. [자유방](room.md#자유방)은 만든 날의 목록에 나오고, 끝나거나 취소되지 않았으면 오늘 목록에도 나옵니다.

```json
{
  "items": [
    {
      "id": 31,
      "title": "인성면접 A룸",
      "scheduleType": "REGULAR",
      "startsAt": "2026-12-24T10:00:00Z",
      "opensAt": "2026-12-23T15:00:00Z",
      "startedAt": null,
      "status": "FINISHED",
      "cancelReason": null,
      "seats": {
        "INTERVIEWEE": { "total": 2, "reserved": 2 },
        "INTERVIEWER": { "total": 2, "reserved": 1 }
      },
      "noShowCount": 3,
      "compensationStatus": "AVAILABLE"
    }
  ]
}
```

- `status`: 일찍 끝낸 방은 실제 종료 시각부터 `FINISHED`입니다. 회원용 API는 예정 시각으로 계산해 다를 수 있습니다.
- `startsAt`, `startedAt`: 자유방은 `startsAt`이 `null`이고, 운영자가 시작한 뒤 `startedAt`에 값이 생깁니다. 정규방의 `startedAt`은 항상 `null`입니다.
- `cancelReason`: `RoomCancelReason`. 취소되지 않았으면 `null`입니다.
- `reserved`: 본인이 취소한 예약과 탈퇴 회원은 빼고, 방 취소로 취소된 예약은 셉니다.
- `noShowCount`: 중도 이탈은 세지 않습니다.

**에러**: `INVALID_REQUEST`, `FORBIDDEN`

### GET /admin/interview-rooms/{roomId} — 면접방 상세

| 항목 | 내용 |
| --- | --- |
| 권한 | ADMIN |
| 응답 | 200 |

목록의 항목에 아래 필드가 더해집니다.

```json
{
  "canceledAt": null,
  "compensation": { "at": "2026-12-24T12:00:00Z", "admin": { "memberId": 1, "nickname": "운영자" } },
  "participants": [
    {
      "member": { "memberId": 7, "nickname": "모잉" },
      "email": "moing@example.com",
      "role": "INTERVIEWER",
      "status": "ATTENDED",
      "cancelReason": null,
      "attendedAt": "2026-12-24T10:03:00Z",
      "evaluation": { "submitted": 1, "total": 2 }
    }
  ]
}
```

- `compensation`: 장애 보상을 하지 않았으면 `null`입니다.
- `participants`: 본인이 취소한 예약도 한 줄씩 나옵니다. 탈퇴 회원은 빠집니다.
- `evaluation`: 낸 평가표 수와 맡은 면접자 수입니다. 평가표를 낼 수 없는 참가자(면접자, 노쇼, 중도 이탈, 취소)는 `null`입니다.

**에러**: `FORBIDDEN`, `NOT_FOUND`

### POST /admin/interview-rooms — 면접방 등록

| 항목 | 내용 |
| --- | --- |
| 권한 | ADMIN |
| 응답 | 201 `InterviewRoomResponse`. `Location` 헤더 없음 |

| 필드 | 타입 | 필수 | 설명 |
| --- | --- | --- | --- |
| `title` | string | O | 보이는 글자 1~30자 |
| `roomType` | string | O | `PERSONALITY` |
| `scheduleType` | string | | `REGULAR`(기본값) 또는 `ON_DEMAND`(자유방). `ON_DEMAND`면 `startsAt`, `opensAt`, `roomRequestId`를 보낼 수 없고(400) 만들자마자 공개된다 |
| `startsAt` | string | 정규방 O | 지금보다 뒤이고 **한국 시각 09·10·11·14·15·16·19·20·21시 정각**(고정 편성 9개)만 가능. 그 밖의 시각은 미래여도 400 `INVALID_REQUEST` |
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

### POST /admin/interview-rooms/{roomId}/cancel — 면접방 취소

| 항목 | 내용 |
| --- | --- |
| 권한 | ADMIN |
| 응답 | 204 |

```json
{ "reason": "음성 서버 점검" }
```

방은 지우지 않고 `CANCELED`로 바꿉니다. 이미 취소된 방은 409 `ADMIN_ACTION_CONFLICT`, 시작 시각 이후(자유방은 운영자가 시작한 뒤)면 409 `RESERVATION_LOCKED`입니다. 그 방의 `RESERVED` 예약은 `CANCELED`(`ROOM_CANCELED`)가 되고 면접자의 면접권은 돌아옵니다. 이미 본인이 취소한 예약은 그대로(`MEMBER`)입니다. 자유방은 `ATTENDED` 예약도 취소하고 돌려줄 면접권이 없습니다.

**에러**: `INVALID_REQUEST`, `FORBIDDEN`, `NOT_FOUND`, `RESERVATION_LOCKED`, `ADMIN_ACTION_CONFLICT`

### POST /admin/interview-rooms/{roomId}/start — 자유방 시작

| 항목 | 내용 |
| --- | --- |
| 권한 | ADMIN |
| 요청 본문 | 없음 |
| 응답 | 204 |

자유방의 면접을 시작합니다. 취소되지 않은 예약에 면접자와 면접관이 각 1명 이상 있어야 합니다. 대기실에는 2초 남짓 뒤에 반영됩니다. 정규방, 취소했거나 이미 시작한 방, 예약자가 모자란 방은 409 `ADMIN_ACTION_CONFLICT`입니다.

**에러**: `FORBIDDEN`, `NOT_FOUND`, `ADMIN_ACTION_CONFLICT`

### POST /admin/interview-rooms/{roomId}/compensate — 장애 보상

| 항목 | 내용 |
| --- | --- |
| 권한 | ADMIN |
| 응답 | 204 |

```json
{ "reason": "음성 서버 장애로 아무도 입장하지 못함" }
```

`compensationStatus`가 `AVAILABLE`인 방에 한 번만 할 수 있습니다(`OPS-02`). 자유방은 대상이 아닙니다. 면접자에게 면접권 1장을 지급하고 참가자 모두의 노쇼 경고를 1회 취소합니다. 노쇼 기록은 그대로입니다.

**에러**: `INVALID_REQUEST`, `FORBIDDEN`, `NOT_FOUND`, `ADMIN_ACTION_CONFLICT`

### POST /admin/members/search — 회원 검색

| 항목 | 내용 |
| --- | --- |
| 권한 | ADMIN |
| 응답 | 200 [50건씩](#목록-나눠-받기) |

| 필드 | 타입 | 필수 | 설명 |
| --- | --- | --- | --- |
| `query` | string | | 닉네임이나 이메일의 일부 |
| `status` | string | | `ACTIVE`, `RESTRICTED` |
| `pageToken` | string | | |

가입 최신순입니다. 탈퇴한 회원은 나오지 않습니다. 조건이 없으면 `{}`를 보냅니다.

항목: `memberId`, `nickname`(온보딩 전이면 `null`), `email`, `role`, `status`, `createdAt`

**에러**: `INVALID_REQUEST`, `FORBIDDEN`

### GET /admin/members/{memberId} — 회원 상세

| 항목 | 내용 |
| --- | --- |
| 권한 | ADMIN |
| 응답 | 200 |

```json
{
  "memberId": 7,
  "nickname": "모잉",
  "email": "moing@example.com",
  "role": "MEMBER",
  "status": "RESTRICTED",
  "createdAt": "2026-12-01T03:00:00Z",
  "warningCount": 2,
  "restrictedUntil": "2026-12-31T10:10:00Z",
  "ticketBalance": 1,
  "auditLogCount": 3
}
```

`restrictedUntil`은 지금 제한 중일 때만 있고 아니면 `null`입니다. `auditLogCount`는 이 회원이 대상인 운영자 작업 수입니다. 탈퇴한 회원은 404입니다.

**에러**: `FORBIDDEN`, `NOT_FOUND`

### GET /admin/members/{memberId}/reservations — 회원의 예약 이력

| 항목 | 내용 |
| --- | --- |
| 권한 | ADMIN |
| 쿼리 | `pageToken` |
| 응답 | 200 [50건씩](#목록-나눠-받기) |

면접 시각 최신순입니다. 항목: `reservationId`, `roomId`, `roomTitle`, `startsAt`, `role`, `status`(`AdminReservationStatus`), `cancelReason`

**에러**: `INVALID_REQUEST`, `FORBIDDEN`, `NOT_FOUND`

### GET /admin/members/{memberId}/ticket-transactions — 회원의 면접권 내역

| 항목 | 내용 |
| --- | --- |
| 권한 | ADMIN |
| 쿼리 | `pageToken` |
| 응답 | 200 [50건씩](#목록-나눠-받기) |

최신순입니다. `balance`는 그 줄까지 더한 잔액이고, `room`은 관련 방이 없으면 `null`입니다.

```json
{
  "items": [
    {
      "id": 904,
      "createdAt": "2026-12-24T12:00:00Z",
      "type": "RESERVE",
      "amount": -1,
      "balance": 1,
      "room": { "id": 31, "title": "인성면접 A룸", "startsAt": "2026-12-24T10:00:00Z" }
    }
  ],
  "nextPageToken": null
}
```

**에러**: `INVALID_REQUEST`, `FORBIDDEN`, `NOT_FOUND`

### POST /admin/members/{memberId}/adjust-tickets — 면접권 지급·회수

| 항목 | 내용 |
| --- | --- |
| 권한 | ADMIN |
| 응답 | 204 |

| 필드 | 타입 | 필수 | 설명 |
| --- | --- | --- | --- |
| `requestId` | string | O | UUID |
| `type` | string | O | `GRANT`(지급), `REVOKE`(회수) |
| `count` | number | O | 1~10 |
| `reason` | string | O | |

회수하면 잔액이 0보다 작아지는 요청은 409 `ADMIN_ACTION_CONFLICT`입니다(`OPS-03`).

**에러**: `INVALID_REQUEST`, `FORBIDDEN`, `NOT_FOUND`, `ADMIN_ACTION_CONFLICT`

### POST /admin/members/{memberId}/cancel-warning — 노쇼 경고 1회 취소

| 항목 | 내용 |
| --- | --- |
| 권한 | ADMIN |
| 본문 | `requestId`, `reason` |
| 응답 | 204 |

경고가 1회 이하가 되면 이용 제한도 풀립니다(`OPS-04`). 경고가 0회면 409 `ADMIN_ACTION_CONFLICT`입니다.

**에러**: `INVALID_REQUEST`, `FORBIDDEN`, `NOT_FOUND`, `ADMIN_ACTION_CONFLICT`

### POST /admin/members/{memberId}/lift-restriction — 이용 제한 해제

| 항목 | 내용 |
| --- | --- |
| 권한 | ADMIN |
| 본문 | `reason` |
| 응답 | 204 |

경고도 0회가 됩니다(`OPS-05`). 이용 제한 중이 아니면 409 `ADMIN_ACTION_CONFLICT`입니다.

**에러**: `INVALID_REQUEST`, `FORBIDDEN`, `NOT_FOUND`, `ADMIN_ACTION_CONFLICT`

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

### POST /admin/notices/{noticeId}/delete — 공지 삭제

| 항목 | 내용 |
| --- | --- |
| 권한 | ADMIN |
| 본문 | `reason` |
| 응답 | 204 |

행을 지우며 되돌릴 수 없습니다. 이미 지운 공지를 다시 지우면 404입니다.

**에러**: `INVALID_REQUEST`, `FORBIDDEN`, `NOT_FOUND`

### POST /admin/chat-messages/search — 월드 채팅 검색

| 항목 | 내용 |
| --- | --- |
| 권한 | ADMIN |
| 응답 | 200 [50건씩](#목록-나눠-받기) |

| 필드 | 타입 | 필수 | 설명 |
| --- | --- | --- | --- |
| `from`, `to` | string | O | 한국 날짜 `YYYY-MM-DD`. 두 날짜를 모두 포함한다. `from`이 뒤면 400 |
| `author` | string | | 작성자 닉네임이나 이메일의 일부. 탈퇴한 작성자는 찾을 수 없다 |
| `text` | string | | 본문의 일부 |
| `deleted` | boolean | | `true`면 삭제한 메시지만, `false`면 삭제하지 않은 메시지만 |
| `pageToken` | string | | |

최신순입니다. 보관 중인 30일(`LOB-06`) 안의 메시지만 나오고, 삭제한 메시지도 본문까지 줍니다.

```json
{
  "items": [
    {
      "messageId": 102,
      "sentAt": "2026-12-20T12:35:01Z",
      "sender": { "memberId": 7, "nickname": "모잉" },
      "senderEmail": "moing@example.com",
      "text": "반갑습니다",
      "deleted": false,
      "replyTarget": {
        "messageId": 101,
        "sender": { "memberId": 5, "nickname": "탈퇴한 사용자" },
        "text": "안녕하세요!",
        "deleted": true
      }
    }
  ],
  "nextPageToken": null
}
```

`messageId`는 숫자입니다(회원용 API와 WebSocket은 문자열). `senderEmail`은 작성자가 탈퇴했으면 `null`입니다.

**에러**: `INVALID_REQUEST`, `FORBIDDEN`

### POST /admin/chat-messages/{messageId}/delete — 월드 채팅 삭제

| 항목 | 내용 |
| --- | --- |
| 권한 | ADMIN |
| 본문 | `reason`. 작성자가 탈퇴했으면 `{}`를 보낸다. 보내도 저장하지 않는다 |
| 응답 | 204 |

되돌릴 수 없습니다. 접속 중인 회원에게는 다음 조회부터 보이지 않습니다(`OPS-06`). 이미 삭제한 메시지는 409 `ADMIN_ACTION_CONFLICT`, 없거나 보관 기간이 지난 메시지는 404입니다.

**에러**: `INVALID_REQUEST`, `FORBIDDEN`, `NOT_FOUND`, `ADMIN_ACTION_CONFLICT`

### GET /admin/audit-logs — 감사 로그

| 항목 | 내용 |
| --- | --- |
| 권한 | ADMIN |
| 응답 | 200 [50건씩](#목록-나눠-받기) |

| 쿼리 | 타입 | 필수 | 설명 |
| --- | --- | --- | --- |
| `from`, `to` | string | | 한국 날짜 `YYYY-MM-DD`. 두 날짜를 모두 포함한다 |
| `adminId` | number | | 운영자의 회원 ID |
| `action` | string | | `AuditAction` |
| `memberId` | number | | 대상 회원 ID. 채팅 삭제는 작성자 |
| `pageToken` | string | | |

최신순입니다.

```json
{
  "items": [
    {
      "id": 88,
      "createdAt": "2026-12-24T12:00:00Z",
      "admin": { "memberId": 1, "nickname": "운영자" },
      "action": "OUTAGE_COMPENSATE",
      "member": { "memberId": 7, "nickname": "모잉" },
      "room": { "id": 31, "title": "인성면접 A룸", "startsAt": "2026-12-24T10:00:00Z" },
      "notice": null,
      "chatMessage": null,
      "reason": "음성 서버 장애로 아무도 입장하지 못함",
      "changes": [
        { "field": "warningCount", "before": 1, "after": 0 },
        { "field": "ticketBalance", "before": 1, "after": 2 }
      ]
    }
  ],
  "nextPageToken": null
}
```

- `member`, `room`, `notice`(`{ id, title }`), `chatMessage`(`{ id, sentAt }`)는 그 작업의 대상이 아니면 `null`입니다.
- `reason`은 사유를 받지 않는 작업이거나 대상 회원이 탈퇴했으면 `null`입니다.
- `changes`는 바뀐 항목만 담습니다. 바뀐 값이 없으면 `[]`입니다.

| 작업 | `field` | 값 |
| --- | --- | --- |
| `ROOM_CREATE` | `title`, `roomType`, `scheduleType`, `startsAt`(정규방만), `opensAt`, `intervieweeSeats`, `interviewerSeats`, `roomRequestId`(있을 때만) | `before`는 `null` |
| `ROOM_CANCEL`, `ROOM_START` | `status` | 방 상태 |
| `OUTAGE_COMPENSATE` | `ticketBalance`, `warningCount`, `restrictedUntil` | 숫자, 시각 또는 `null` |
| `TICKET_GRANT`, `TICKET_REVOKE` | `ticketBalance` | 숫자 |
| `WARNING_CANCEL`, `RESTRICTION_LIFT` | `warningCount`, `restrictedUntil` | 숫자, 시각 또는 `null` |
| `NOTICE_CREATE`, `NOTICE_UPDATE` | `title`, `content`, `pinned` | 등록은 `before`가 `null` |
| `NOTICE_DELETE` | `title`, `content` | `after`는 `null` |
| `CHAT_DELETE` | `deleted` | `false` → `true` |

**에러**: `INVALID_REQUEST`, `FORBIDDEN`
