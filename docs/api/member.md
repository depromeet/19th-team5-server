# 회원 API

[← API 명세 목차](README.md)

모든 회원 API는 **「내 것」만** 다룹니다. URL에 회원 ID를 받지 않고 액세스 토큰의 주인만 봅니다. 설계는 [member.md](../design/member.md)를 봅니다.

## MemberResponse

「내 정보」, 온보딩, 프로필 변경이 모두 같은 응답을 줍니다. 본인에게만 주는 응답이며, 다른 참가자에게는 이메일·역할·상태·경고·면접권이 보이지 않습니다(`MEM-07`).

| 필드 | 타입 | 설명 |
| --- | --- | --- |
| `email` | string | |
| `nickname` | string \| null | 온보딩 전이면 `null`. **`null`이면 온보딩 화면을 띄운다** |
| `avatarId` | number \| null | 1 또는 2. 온보딩 전이면 `null` |
| `careerLevel` | string \| null | `UNDER_1Y` `Y1_TO_3` `OVER_3Y`. **선택 입력이라 온보딩 뒤에도 `null`일 수 있다**(`MEM-01`) |
| `role` | string | `MEMBER` `ADMIN` |
| `status` | string | `ACTIVE` `RESTRICTED` `WITHDRAWN`. 현재 시각 기준으로 계산한다 |
| `warningCount` | number | 노쇼·5분 이상 중도 이탈 경고 횟수. 이용 제한이 풀린 뒤에는 0부터 다시 센다 |
| `intervieweeCount` | number | 면접자로 참여한 횟수(`MEM-08`). 끝난 방 중 취소·노쇼가 아닌 예약 수 |
| `interviewerCount` | number | 면접관으로 참여한 횟수(`MEM-08`) |
| `ticketBalance` | number | 지금 가진 면접권 |
| `topKeywords` | array | 면접자로 가장 많이 받은 키워드. 받은 횟수(`count`) 많은 순서로 **최대 5개**, 없으면 빈 배열. 횟수가 같으면 좋았던 점(`GOOD`)이 먼저. 취소된 예약과 `NONE`은 세지 않는다. 면접관으로 받는 키워드는 없다. 원소: `code`(string), `label`(string, 화면 표시 이름), `type`(`GOOD` `IMPROVEMENT`), `count`(number, 받은 횟수) |
| `createdAt` | string | 가입 시각 |

```json
{
  "email": "user@example.com",
  "nickname": "단단한 곰",
  "avatarId": 1,
  "careerLevel": null,
  "role": "MEMBER",
  "status": "ACTIVE",
  "warningCount": 0,
  "intervieweeCount": 3,
  "interviewerCount": 1,
  "ticketBalance": 2,
  "topKeywords": [
    { "code": "SPECIFIC_EXAMPLE", "label": "구체적인 사례", "type": "GOOD", "count": 5 },
    { "code": "LACKS_EVIDENCE", "label": "근거가 부족해요", "type": "IMPROVEMENT", "count": 2 }
  ],
  "createdAt": "2026-12-01T12:00:00Z"
}
```

이용 제한(`MEM-11`): 노쇼와 5분 이상 중도 이탈마다 경고 1회, 2회가 되면 7일 동안 `RESTRICTED`입니다. 7일이 지나면 응답이 자동으로 `ACTIVE`로 바뀌고 해제용 호출은 없습니다. 제한 중에는 예약과 개설 요청이 403 `MEMBER_RESTRICTED`입니다.

---

## GET /members/me — 내 정보

| 항목 | 내용 |
| --- | --- |
| 권한 | 본인 |
| 응답 | 200 `MemberResponse` |

---

## POST /members/me/onboarding — 온보딩

| 항목 | 내용 |
| --- | --- |
| 권한 | 본인 |
| 응답 | 200 `MemberResponse` |

가입 뒤 한 번만 부릅니다. **닉네임은 나중에 바꿀 수 없습니다.**

| 필드 | 타입 | 필수 | 설명 |
| --- | --- | --- | --- |
| `nickname` | string | O | 1~6글자(화면에 보이는 글자 기준). 한글 완성형·자모, 영문·숫자·특수문자, 이모지. 공백은 글자 사이 1칸만. 다른 회원이 쓰는 닉네임은 불가 |
| `avatarId` | number | O | 1 또는 2 |
| `careerLevel` | string | | `UNDER_1Y` `Y1_TO_3` `OVER_3Y`. 빼거나 `null`이면 경력 구분 없이 마친다 |

```json
{ "nickname": "단단한 곰", "avatarId": 1 }
```

**에러**: `INVALID_REQUEST`(닉네임 규칙 위반, 아바타 범위 밖, 모르는 `careerLevel`), `ALREADY_ONBOARDED`, `DUPLICATE_NICKNAME`

---

## PATCH /members/me — 프로필 변경 (아바타·경력)

| 항목 | 내용 |
| --- | --- |
| 권한 | 본인 |
| Content-Type | `application/merge-patch+json` 또는 `application/json` |
| 응답 | 200 `MemberResponse` |

보낸 필드만 바뀝니다. `avatarId`, `careerLevel` 중 하나 이상을 보냅니다.

| 필드 | 타입 | 설명 |
| --- | --- | --- |
| `avatarId` | number | 1 또는 2 |
| `careerLevel` | string | `UNDER_1Y` `Y1_TO_3` `OVER_3Y`. 경력 없이 온보딩한 회원은 여기서 처음 정한다 |

```json
{ "careerLevel": "OVER_3Y" }
```

값을 `null`로 보내거나, `nickname`처럼 모르는 필드를 보내거나, 빈 본문이면 400입니다.

**에러**: `INVALID_REQUEST`, `NOT_ONBOARDED`

---

## PATCH /members/me/password — 비밀번호 변경

| 항목 | 내용 |
| --- | --- |
| 권한 | 본인 |
| 응답 | 200 [`TokenResponse`](auth.md#토큰-규칙) + 새 리프레시 쿠키 |

| 필드 | 타입 | 필수 | 설명 |
| --- | --- | --- | --- |
| `currentPassword` | string | O | |
| `newPassword` | string | O | 8~64자, 영문+숫자 |

```json
{ "currentPassword": "abcd1234", "newPassword": "newpass1234" }
```

응답 본문은 로그인과 같은 `{ "accessToken", "tokenType", "expiresIn" }`입니다.

다른 기기의 리프레시 토큰은 모두 폐기됩니다. 이 기기는 응답의 새 토큰으로 로그인을 이어 갑니다.

**에러**: `INVALID_REQUEST`, `PASSWORD_MISMATCH`, `INVALID_PASSWORD_FORMAT`

---

## DELETE /members/me — 회원 탈퇴

| 항목 | 내용 |
| --- | --- |
| 권한 | 본인 |
| 요청 | 본문 없음. 비밀번호 확인 없음 |
| 응답 | 204 + 리프레시 쿠키 삭제 |

같은 이메일로 다시 가입할 수 있습니다. 500(`INTERNAL_ERROR`)은 다른 기기의 재발급과 겹친 드문 경우로, 다시 시도하면 됩니다.

**에러**: `INTERNAL_ERROR`

---

## GET /members/me/interview-records — 내 면접 기록 목록

마이페이지 「면접 기록」 목록입니다. 상세는 [결과 봉투](reservation.md)(`GET /reservations/{id}/result`)를 씁니다. 설계는 [면접 기록 설계](../design/interview-record.md)를 봅니다.

| 항목 | 내용 |
| --- | --- |
| 권한 | 본인 (`reservation:read`) |
| 응답 | 200 `{ "items": [InterviewRecordResponse] }` |

| 쿼리 | 타입 | 필수 | 설명 |
| --- | --- | --- | --- |
| `months` | number | | 최근 몇 개월. 1~12, 기본 3. 범위 밖이면 400 `INVALID_REQUEST` |

출석한(`ATTENDED`) 예약만, 방 시작 시각(자유방은 만든 시각) 최신순입니다. 날짜별 묶음은 프론트가 `startsAt`(자유방은 `startedAt`)으로 만듭니다.

**InterviewRecordResponse**

| 필드 | 타입 | 설명 |
| --- | --- | --- |
| `reservationId` | number | 내 예약 ID. 결과 봉투를 열 때 씁니다 |
| `role` | string | `INTERVIEWEE` `INTERVIEWER` |
| `roomTitle` | string | 면접방 이름 |
| `scheduleType` | string | `REGULAR`(정규방) 또는 `ON_DEMAND`([자유방](room.md#자유방)) |
| `startsAt` | string \| null | 방 시작 시각. 자유방은 `null` |
| `startedAt` | string \| null | 자유방에서 운영자가 면접을 시작한 시각. 정규방은 `null` |
| `questionCount` | number | 면접 중 받았거나(면접자) 낸(면접관) 실시간 질문 수 |
| `resultOpen` | boolean | 결과가 열렸는가. 면접관 기록은 항상 `true` |
| `keywords` | array | 면접자 기록은 내가 받은 키워드, 면접관 기록은 내가 낸 키워드. 많이 나온 순서로 최대 3개, `NONE` 제외. 원소: `code`, `label`, `type`(`GOOD` `IMPROVEMENT`). 면접자 기록이 `resultOpen=false`면 빈 배열 |

```json
{
  "items": [
    {
      "reservationId": 501,
      "role": "INTERVIEWEE",
      "roomTitle": "인성면접 A룸",
      "scheduleType": "REGULAR",
      "startsAt": "2026-11-16T02:00:00Z",
      "startedAt": null,
      "questionCount": 5,
      "resultOpen": true,
      "keywords": [
        { "code": "SPECIFIC_EXAMPLE", "label": "구체적인 사례", "type": "GOOD" },
        { "code": "LACKS_EVIDENCE", "label": "근거가 부족해요", "type": "IMPROVEMENT" }
      ]
    }
  ]
}
```

답변 녹음 여부와 재생 길이는 서버에 없어 이 응답에 없습니다(프론트 로컬 저장).

**에러**: `INVALID_REQUEST`, `INVALID_TOKEN`, `FORBIDDEN`
