# 면접방 API

[← API 명세 목차](README.md)

면접방 조회와 면접방 개설 요청입니다. 예약은 [reservation.md](reservation.md), 운영자 API는 [admin.md](admin.md)를 봅니다. 설계는 [reservation.md](../design/reservation.md)를 봅니다.

## 방 시간표와 상태

방의 `startsAt`은 **예약 시각이자 대기실이 열리는 시각**입니다(`RSV-05`). 방은 시작 시각부터 **50분**(대기실 20분 + 면접 30분)을 씁니다.

```
            startsAt-1h      startsAt            startsAt+20분        startsAt+50분
   ──────────────┤                 │                    │                     │
      OPEN       │  LOCKED (잠김)   │  WAITING (대기실)   │  IN_PROGRESS (면접)  │  FINISHED
   ──────────────┴─────────────────┴────────────────────┴─────────────────────┴──────→
```

| `status` | 구간 | 설명 |
| --- | --- | --- |
| `OPEN` | 시작 1시간 전까지 | 예약·취소 가능 |
| `LOCKED` | 시작 1시간 전 ~ 시작 | 예약·취소 불가 |
| `WAITING` | 시작 ~ +20분 | 대기실 |
| `IN_PROGRESS` | +20분 ~ +50분 | 면접 진행 |
| `FINISHED` | +50분 이후 | 조기 종료돼도 이 응답의 값은 `startsAt` + 50분 뒤에야 바뀐다 |
| `CANCELED` | | 운영자 취소 또는 인원 미달 자동 취소 |

위 시간표는 정규방(`scheduleType: "REGULAR"`) 기준입니다. 시연용 방은 아래 [자유방](#자유방)을 봅니다.

`status`는 저장하지 않고 **요청 시각으로 계산**합니다. 경계 시각은 뒤 상태에 속합니다(시작 1시간 전 정각부터 `LOCKED`).

> 조기 종료(`INT-08`: 면접 중 면접관 한 명이 종료하면 전원 종료)는 서버에 저장되지만 **방 응답에는 반영되지 않습니다.** 조기 종료돼도 `endsAt`은 그대로고 `status`는 예정 종료 시각 전까지 `IN_PROGRESS`입니다. 화면 전환은 실시간 API의 종료 통지로 하고, 평가표 제출이 열리는 시점에만 서버가 실제 종료 시각을 씁니다([feedback.md](feedback.md)).

### 자유방

자유방(`scheduleType: "ON_DEMAND"`, `RSV-12`)은 운영자가 관리자 페이지에서 만들고 시작하는 시연용 방입니다. 예약과 입장은 정규방과 같은 API를 쓰고, 아래만 다릅니다.

| 항목 | 자유방 |
| --- | --- |
| 시각 표시 | `startsAt`이 `null`이다. 화면에는 `99:99`로 표시한다 |
| 목록 | 끝나지 않은 자유방은 오늘 목록의 맨 앞에 온다. 모든 시간대 탭의 맨 위에 보여 준다 |
| `status` | `OPEN`(시작 전) → `IN_PROGRESS`(운영자가 시작) → `FINISHED`(30분 뒤 또는 조기 종료). `LOCKED`와 `WAITING`은 없다. 조기 종료하면 바로 `FINISHED`가 된다 |
| 대기실 입장 | 예약했으면 `OPEN`과 `IN_PROGRESS`에서 바로 들어갈 수 있다 |
| 예약·취소 | `OPEN`일 때만. 면접자도 서류와 면접권이 필요 없다. 끝나지 않은 자유방은 한 사람이 하나만 예약할 수 있다 |
| 시작 | 운영자가 관리자 페이지에서 한다. 면접관 화면에는 시작 버튼이 없다 |

---

## InterviewRoomResponse

목록의 한 항목이자 상세·운영자 등록 응답입니다.

| 필드 | 타입 | 설명 |
| --- | --- | --- |
| `id` | number | |
| `title` | string | |
| `roomType` | string | `PERSONALITY` |
| `scheduleType` | string | `REGULAR`(정규방) 또는 `ON_DEMAND`([자유방](#자유방)) |
| `startsAt` | string \| null | 시작(대기실 오픈) 시각. 자유방은 `null` |
| `endsAt` | string \| null | 예정 종료 시각(`startsAt` + 50분). 면접관이 조기 종료(`INT-08`)해도 이 응답에서는 바뀌지 않는다. 자유방은 시작 전 `null`, 시작한 뒤에는 시작한 시각 + 30분 |
| `status` | string | 위 표 |
| `seats.INTERVIEWEE` | `{ total, remaining }` | 면접자 자리. `remaining`은 정원에서 취소되지 않은 예약을 뺀 값(0 이상) |
| `seats.INTERVIEWER` | `{ total, remaining }` | 면접관 자리 |
| `myReservationId` | number \| null | 이 방에 있는 내 예약(취소되지 않은 것)의 ID. 없으면 `null` |

```json
{
  "id": 31,
  "title": "인성면접 A룸",
  "roomType": "PERSONALITY",
  "scheduleType": "REGULAR",
  "startsAt": "2026-12-03T11:00:00Z",
  "endsAt": "2026-12-03T11:50:00Z",
  "status": "OPEN",
  "seats": {
    "INTERVIEWEE": { "total": 2, "remaining": 1 },
    "INTERVIEWER": { "total": 2, "remaining": 2 }
  },
  "myReservationId": null
}
```

---

## GET /interview-rooms — 역할·날짜별 면접방 목록

| 항목 | 내용 |
| --- | --- |
| 권한 | 로그인 (온보딩 전·이용 제한 회원 포함) |
| 응답 | 200 `{ "items": [InterviewRoomResponse] }` |

| 쿼리 | 타입 | 필수 | 설명 |
| --- | --- | --- | --- |
| `role` | string | O | `INTERVIEWEE` 또는 `INTERVIEWER` |
| `date` | string | | 한국 날짜 `2026-12-03`. 없으면 오늘(한국 시각) |

**정원이 찬 방과 예약이 마감된 방도** 줍니다(`RSV-06`). 두 역할의 자리를 모두 내려주므로 `role`로 목록을 거르지 않습니다. 공개 전·취소된 방은 나오지 않습니다. 시작 시각 순, 같으면 `id` 순입니다. 오늘을 조회하면 끝나거나 취소되지 않은 [자유방](#자유방)이 맨 앞에 옵니다. 방은 시작 날 한국 시각 00:00(또는 운영자가 정한 시각)에 공개됩니다(`RSV-04`).

화면에서는 다음 세 조건을 모두 만족할 때만 **예약하기** 버튼을 활성화합니다.

- `status`가 `OPEN`입니다. 시작 1시간 전부터는 예약이 마감됩니다(`LOCKED`, `WAITING`, `IN_PROGRESS`, `FINISHED`).
- 고른 역할의 `seats.<역할>.remaining`이 0보다 큽니다. 0이면 해당 역할은 만석입니다.
- `myReservationId`가 `null`입니다. 값이 있으면 이미 이 방을 예약한 상태입니다.

예약 요청 시 서버는 마감(`409 RESERVATION_LOCKED`), 같은 방 또는 시간이 겹치는 다른 방의 기존 예약(`409 ALREADY_RESERVED`, 자유방은 끝나지 않은 다른 자유방의 예약), 고른 역할의 만석(`409 ROOM_FULL`) 순으로 확인합니다. 마감과 만석이 겹치면 `RESERVATION_LOCKED`를 반환합니다.

**에러**: `INVALID_REQUEST`

---

## GET /interview-rooms/{roomId} — 면접방 상세

| 항목 | 내용 |
| --- | --- |
| 권한 | 로그인 |
| 응답 | 200 `InterviewRoomResponse` |

취소된 방은 200이고 `status: CANCELED`입니다. 시작 1시간 전이 지났거나 자리가 없는 방도 200입니다. 없는 방과 공개 전 방은 같은 404입니다.

**에러**: `NOT_FOUND`

---

## 면접방 개설 요청

> **정책과 서버가 다릅니다.** 정책(2026-12-15 확정)은 면접방 개설 요청을 제공하지 않지만, 서버에는 API가 구현돼 있습니다. 화면 기획에 이 기능이 없으면 연동하지 않습니다.

회원이 방 개설을 요청하면 운영자가 검토한 뒤 방을 등록합니다. 요청 즉시 예약 가능한 방이 만들어지지는 않습니다.

### POST /room-requests — 개설 요청

| 항목 | 내용 |
| --- | --- |
| 권한 | 로그인 (`MEMBER`) |
| 응답 | 201 |

| 필드 | 타입 | 필수 | 설명 |
| --- | --- | --- | --- |
| `title` | string | O | 방 제목. 보이는 글자 1~30자 |
| `startsAt` | string | O | 원하는 시작 시각. 지금보다 뒤 14일 이내의 **정각**(분·초 0) |
| `reason` | string | O | 요청 사유. 보이는 글자 1~100자 |

```json
{ "title": "디자인 직무 면접", "startsAt": "2026-12-05T11:00:00Z", "reason": "디자인 직무 면접 연습이 필요해요" }
```

직군은 받지 않습니다(보내도 무시합니다).

응답

| 필드 | 타입 | 설명 |
| --- | --- | --- |
| `id` | number | 요청 ID |
| `status` | string | 접수 직후는 항상 `RECEIVED` |
| `quota` | object | 접수 뒤의 한도. 아래 `RoomRequestQuota` |

응답 예시

```json
{
  "id": 12,
  "status": "RECEIVED",
  "quota": { "used": 1, "limit": 2, "remaining": 1, "resetsAt": "2026-12-06T15:00:00Z" }
}
```

주 2회, 한국 시각 월요일 0시에 초기화하며 성공적으로 접수된 요청만 한도에 포함합니다. 검사 순서는 400 → `NOT_ONBOARDED` → `MEMBER_RESTRICTED` → `ROOM_REQUEST_LIMIT_EXCEEDED`입니다.

**에러**: `INVALID_REQUEST`, `NOT_ONBOARDED`, `MEMBER_RESTRICTED`, `ROOM_REQUEST_LIMIT_EXCEEDED`, `FORBIDDEN`

### GET /room-requests/quota — 이번 주 남은 개설 요청 횟수

| 항목 | 내용 |
| --- | --- |
| 권한 | 로그인 (온보딩 전·이용 제한 회원도 볼 수 있다) |
| 응답 | 200 `RoomRequestQuota` |

| 필드 | 타입 | 설명 |
| --- | --- | --- |
| `used` | number | 이번 주 접수한 횟수 |
| `limit` | number | 주간 한도 |
| `remaining` | number | `limit - used` |
| `resetsAt` | string | 다음 초기화 시각(다음 월요일 0시 한국 시각) |

```json
{ "used": 1, "limit": 2, "remaining": 1, "resetsAt": "2026-12-06T15:00:00Z" }
```

**에러**: `FORBIDDEN`
