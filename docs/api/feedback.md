# 피드백 API (평가 · 결과 · 좋아요 · 서비스 평가)

[← API 명세 목차](README.md)

면접관이 면접 뒤 평가표를 내고, 면접자가 결과를 보고 좋아요를 보내며 회원이 서비스를 평가하는 API입니다. 면접 전 준비는 [interview-prep.md](interview-prep.md)를 봅니다. 설계는 [evaluation.md](../design/evaluation.md), [like.md](../design/like.md), [service-review.md](../design/service-review.md)를 봅니다.

```
면접 후     면접관: GET·POST /interview-rooms/{roomId}/evaluations                (평가표)
            면접자: GET  /reservations/{reservationId}/result                     (결과)
            면접자: PUT·DELETE /reservations/{reservationId}/likes/{interviewerId} (좋아요)
            회원:   POST /service-reviews                                       (서비스 평가)
```

---

## 평가

면접관이 면접이 끝난 날 **23:59:59(KST)** 까지 면접자마다 키워드 평가표를 냅니다. 맡은 평가표를 모두 내면 면접권 1장을 받습니다(`EVL-01`).

### GET /interview-rooms/{roomId}/evaluations — 내 평가 제출 현황과 마감

| 항목 | 내용 |
| --- | --- |
| 권한 | 방 면접관 |
| 응답 | 200 |

| 필드 | 타입 | 설명 |
| --- | --- | --- |
| `deadline` | string | 평가표 마감 시각. 면접이 끝난 날 23:59:59(KST). 이 시각 정각까지 낼 수 있다 |
| `interviewees[].intervieweeId` | number | 면접자 예약 ID |
| `interviewees[].nickname` | string | |
| `interviewees[].avatarId` | number | 아바타 번호 |
| `interviewees[].submitted` | boolean | 이 면접관이 이미 냈는지 |

```json
{
  "deadline": "2026-12-03T14:59:59Z",
  "interviewees": [
    { "intervieweeId": 501, "nickname": "차분한 수달", "avatarId": 1, "submitted": false }
  ]
}
```

맡은 면접자를 예약 ID 순으로 줍니다. 시간 제한 없이 부를 수 있습니다.

**에러**: `FORBIDDEN`, `NOT_FOUND`

### POST /interview-rooms/{roomId}/evaluations — 면접자 평가표 제출

| 항목 | 내용 |
| --- | --- |
| 권한 | 방 면접관 |
| 응답 | 201 |

| 필드 | 타입 | 필수 | 설명 |
| --- | --- | --- | --- |
| `intervieweeId` | number | O | 평가할 면접자의 예약 ID. 이 방의 면접자 예약이어야 한다 |
| `goodKeywords` | string[] | O | 좋았던 점 키워드. **1개 이상(개수 제한 없음)**, 중복 불가 |
| `improvementKeywords` | string[] | O | 아쉬운 점 키워드. **1개 이상(개수 제한 없음)**, 중복 불가. `NONE`(없어요)은 다른 키워드와 함께 보낼 수 없다 |
| `comment` | string \| null | | 한 줄 평. 100글자 이내, 줄바꿈 불가. 비어 있으면 없는 것으로 본다 |

키워드 코드는 [README의 값 목록](README.md#값-목록-enum)을 봅니다. 좋았던 점과 아쉬운 점 그룹을 섞거나(`goodKeywords`에 아쉬운 점 코드) `NONE`을 다른 아쉬운 점과 함께 보내면 400입니다. 

> 정책(`EVL-01`)은 한 줄 평에 비속어가 있으면 제출을 막지만, **서버에는 금칙어 검사가 아직 없습니다.** 지금은 키워드·글자 수·제어 문자만 검사하므로 금칙어가 있어도 저장됩니다. 필요하면 프론트에서 먼저 거릅니다.

```json
{
  "intervieweeId": 501,
  "goodKeywords": ["CONFIDENT_ATTITUDE", "SPECIFIC_EXAMPLE"],
  "improvementKeywords": ["LACKS_EVIDENCE"],
  "comment": "사례를 구체적으로 설명했어요."
}
```

응답

| 필드 | 타입 | 설명 |
| --- | --- | --- |
| `submittedCount` | number | 이 면접관이 지금까지 낸 평가표 수 |
| `totalCount` | number | 이 면접관이 맡은 평가표 수. 취소·노쇼한 예약과 탈퇴한 면접자는 세지 않는다 |
| `ticketGranted` | number | 이 제출로 맡은 평가표를 모두 마쳐 면접권을 받았으면 1, 아니면 0 |

```json
{ "submittedCount": 1, "totalCount": 2, "ticketGranted": 0 }
```

평가표는 **면접이 끝난 시점부터** 낼 수 있습니다. 정상 종료는 방 시작 + 50분(자유방은 운영자가 시작한 시각 + 30분)이고, 면접관이 조기 종료(`INT-08`)하면 그 시각부터 열립니다. 그 전과 마감 뒤에는 `EVALUATION_CLOSED`입니다. 방 응답의 `endsAt`은 조기 종료를 반영하지 않으므로 제출 버튼은 이 응답이 아니라 실시간 종료 통지나 `EVALUATION_CLOSED` 처리로 엽니다.

제출 뒤에는 고칠 수 없습니다. 마감까지 내지 않은 내용은 자동 제출 없이 폐기됩니다.

여러 조건이 겹치면 먼저 나온 오류 하나만 줍니다: `400` → `404`(방) → `403` → `404`(면접자) → `EVALUATION_CLOSED` → `ALREADY_EVALUATED`

**에러**: `INVALID_REQUEST`, `FORBIDDEN`, `NOT_FOUND`, `EVALUATION_CLOSED`, `ALREADY_EVALUATED`

---

## 결과

### GET /reservations/{reservationId}/result — 내 결과 봉투

| 항목 | 내용 |
| --- | --- |
| 권한 | 면접자 본인(그 예약의 주인). 남의 예약, 없는 예약, 면접관 예약, 취소된 예약은 모두 같은 404 |
| 응답 | 200 |

**공개 시점(`EVL-03`)**: 그 방에서 맡은 면접관(노쇼·탈퇴·5분 이상 중도 이탈 제외) **전원이 평가표를 내면 즉시**, 아니면 **면접 당일 24시(다음 날 00:00 KST)** 에 열립니다. 그 전에는 409 `RESULT_NOT_READY`입니다. 24시 공개 시에는 그때까지 낸 평가표만 담기고 이후 변동은 없습니다.

> 결과가 열리면 서버가 `RESULT_ARRIVED` 알림을 만듭니다([notification.md](notification.md)). 확인 주기만큼 늦으므로, 결과 화면은 알림에 기대지 말고 조회로 엽니다.

응답

| 필드 | 타입 | 설명 |
| --- | --- | --- |
| `room.title` | string | |
| `room.scheduleType` | string | `REGULAR`(정규방) 또는 `ON_DEMAND`([자유방](room.md#자유방)) |
| `room.startsAt` | string \| null | 대기실 오픈(예약 시각). 자유방은 `null` |
| `room.startedAt` | string \| null | 자유방에서 운영자가 면접을 시작한 시각. 정규방은 `null` |
| `room.endedAt` | string | **실제** 면접 종료 시각. 면접관 조기 종료(`INT-08`)를 반영하고 `startsAt`+50분을 넘지 않는다. 종료 통지를 받지 못한 방은 `startsAt`+50분으로 본다(항상 값이 있다). 자유방은 `startedAt`+30분을 넘지 않는다 |
| `room.durationMinutes` | number | 실제 면접 진행 길이(분, 내림). 대기실 20분이 끝난 시각(`startsAt`+20분)부터 `endedAt`까지이고 0 이상이다. 자유방은 `startedAt`부터 센다. 정상 종료는 30 |
| `resultOpenedAt` | string | 결과가 열린 시각(피드백 도착). 면접관 전원이 낸 시각(마지막 제출)과 면접 당일 24시 중 먼저 온 쪽. 열린 응답에만 있으므로 항상 값이 있다 |
| `interviewers[]` | object[] | 평가표를 **낸** 면접관만. 면접관 번호 순. 한 명도 없으면 빈 배열 |
| `questions[]` | object[] | 면접 중 실시간으로 받은 질문. 출제 시각 순 |
| `intervieweeCount` | number | 내가 면접자로 참여한 횟수 |
| `interviewerCount` | number | 내가 면접관으로 참여한 횟수 |
| `ticketBalance` | number | 조회 시점의 면접권 잔액 |

`interviewers[]` 항목

| 필드 | 타입 | 설명 |
| --- | --- | --- |
| `interviewerId` | number | **면접관의 예약 ID**(회원 ID 아님). 좋아요 API에 그대로 쓴다 |
| `liked` | boolean | 내가 이 면접관에게 좋아요를 보냈는지 |
| `nickname` | string \| null | 탈퇴한 면접관이면 `null` → 기본 표시 필요 |
| `avatarId` | number \| null | 탈퇴한 면접관이면 `null` |
| `keywords[]` | `{ code, label, type }` | 이 면접관이 고른 키워드. 좋았던 점 먼저, 목록 순서. `type`은 `GOOD` 또는 `IMPROVEMENT`. `label`은 개발 임시값이라 화면 문구는 `code`로 매핑 |
| `comment` | string \| null | 한 줄 평. 쓰지 않았으면 `null` |

`questions[]` 항목

| 필드 | 타입 | 설명 |
| --- | --- | --- |
| `questionId` | string | 실시간 `interview.state.currentQuestion.questionId`와 같은 문자열. 로컬 답변 녹음을 매칭하는 데 쓴다 |
| `text` | string | 질문 문구 |
| `askedAt` | string | 출제 시각 |

```json
{
  "room": { "title": "인성면접 A룸", "scheduleType": "REGULAR", "startsAt": "2026-12-03T11:00:00Z", "startedAt": null, "endedAt": "2026-12-03T11:50:00Z", "durationMinutes": 30 },
  "resultOpenedAt": "2026-12-03T12:10:00Z",
  "interviewers": [
    {
      "interviewerId": 701,
      "liked": true,
      "nickname": "단단한 곰",
      "avatarId": 1,
      "keywords": [
        { "code": "SPECIFIC_EXAMPLE", "label": "구체적인 사례", "type": "GOOD" },
        { "code": "LACKS_EVIDENCE", "label": "근거가 부족해요", "type": "IMPROVEMENT" }
      ],
      "comment": "사례를 구체적으로 설명했어요."
    }
  ],
  "questions": [
    { "questionId": "123", "text": "가장 어려웠던 장애 대응 경험을 설명해 주세요.", "askedAt": "2026-12-03T11:25:00Z" }
  ],
  "intervieweeCount": 3,
  "interviewerCount": 1,
  "ticketBalance": 2
}
```

`resultOpenedAt`은 저장한 값이 아니라 공개 판정과 같은 규칙으로 계산합니다. 열린 뒤 맡은 면접관 집합이 바뀌면(예: 면접관 탈퇴) 값이 달라질 수 있고, 알림이 실제로 나간 시각은 아닙니다. `endedAt`·`durationMinutes`가 정상 종료 가정값인지 실제 통지값인지는 응답으로 구분되지 않습니다.

면접관 구분은 닉네임·아바타로 합니다(`면접관 1/2` 같은 익명 라벨은 없음). 키워드는 합산하지 않고 면접관별로 나뉩니다.

**에러**: `FORBIDDEN`, `NOT_FOUND`, `RESULT_NOT_READY`

---

## 좋아요

면접자가 결과 봉투에 나온 면접관에게 좋아요를 보내고 거둡니다. 같은 요청을 다시 보내도 오류 없이 같은 결과입니다(멱등).

| 경로 변수 | 설명 |
| --- | --- |
| `reservationId` | 내 면접자 예약 ID |
| `interviewerId` | 결과 봉투의 `interviewers[].interviewerId`(면접관 예약 ID) |

### PUT /reservations/{reservationId}/likes/{interviewerId} — 좋아요 보내기

응답 204. 이미 보냈으면 아무것도 바꾸지 않습니다.

### DELETE /reservations/{reservationId}/likes/{interviewerId} — 좋아요 거두기

응답 204. 보내지 않은 좋아요를 거둬도 204입니다. 거두면 받은 수가 바로 줄고 다시 보낼 수 있습니다.

**공통 에러**
- 404 `NOT_FOUND`: 내 예약이 아니거나, 같은 방의 면접관이 아니거나, 취소·노쇼·탈퇴했거나, 이 면접자에게 평가표를 내지 않은 면접관. 이유를 구분하지 않고 같은 404입니다.
- 409 `RESULT_NOT_READY`: 결과 봉투가 아직 열리지 않음
- 403 `FORBIDDEN`

한 줄 평 신고는 런칭 범위에서 제외입니다(`EVL-03`).

---

## 서비스 평가

### POST /service-reviews — 서비스 평가 제출

| 항목 | 내용 |
| --- | --- |
| 권한 | 로그인 |
| 응답 | 201 (본문 없음) |

| 필드 | 타입 | 필수 | 설명 |
| --- | --- | --- | --- |
| `rating` | number | O | 별점. 1~5 정수 |
| `comment` | string \| null | | 한 줄 평. 100글자 이내, 줄바꿈 불가. 비어 있으면 없는 것으로 본다 |

```json
{ "rating": 4, "comment": "매칭이 편했어요" }
```

**평가 창을 띄울 시점은 프론트가 판단합니다**(`EVL-04`). 결과 조회 응답으로 아래처럼 계산합니다.

```js
const milestone = Math.floor((intervieweeCount + interviewerCount) / 3);
const key = `serviceReviewAnswered:${sub}`;                 // sub: 액세스 토큰의 sub(회원별로 저장)
const lastAnswered = Number(localStorage.getItem(key) ?? 0); // 저장한 값이 없으면 0
const shouldShow = milestone >= 1 && milestone > lastAnswered;
```

제출에 성공했을 때, 건너뛰기를 눌렀을 때, 409 `SERVICE_REVIEW_NOT_DUE`를 받았을 때 `milestone`을 저장합니다. 409를 받고 저장하지 않으면 결과를 열 때마다 창이 다시 뜹니다. 건너뛰기는 서버를 호출하지 않습니다.

**에러**: `INVALID_REQUEST`, `FORBIDDEN`, `SERVICE_REVIEW_NOT_DUE`(3회 전이거나 지금 구간 이상의 평가를 이미 냄)
