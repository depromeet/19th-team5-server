# 면접 준비 API

[← API 명세 목차](README.md)

면접관이 면접 전에 같은 방 면접자의 서류를 보고 질문을 준비하는 API입니다. 평가와 결과는 [feedback.md](feedback.md)를 봅니다. 설계는 [evaluation.md](../design/evaluation.md), [question.md](../design/question.md)를 봅니다.

## GET /interview-rooms/{roomId}/interviewees — 면접자 서류 목록

| 항목 | 내용 |
| --- | --- |
| 권한 | 방 면접관 |
| 열람 구간 | **방 시작(대기실 오픈) ~ 평가 마감(면접이 끝난 날 23:59:59 KST) 정각**. 그 밖은 409 `DOCUMENTS_NOT_OPEN` |
| 응답 | 200 `{ "items": [...] }` |

맡은 면접자(취소·노쇼·탈퇴하지 않은 면접자 예약. 5분 이상 중도 이탈하면 노쇼로 처리돼 빠진다)를 **예약 ID 순**으로 줍니다. 회원 ID와 이메일은 내려주지 않습니다.

| 필드 | 타입 | 설명 |
| --- | --- | --- |
| `intervieweeId` | number | 면접자 **예약** ID. 평가표 제출의 `intervieweeId`, 준비 질문 URL의 `{intervieweeId}`와 같다 |
| `nickname` | string | |
| `avatarId` | number | 아바타 번호 |
| `careerLevel` | string \| null | `UNDER_1Y` `Y1_TO_3` `OVER_3Y`. 선택 입력이라 `null`일 수 있다 |
| `intervieweeCount` | number | 면접자로 참여한 횟수 |
| `interviewerCount` | number | 면접관으로 참여한 횟수 |
| `coverLetters[]` | `{ content }` | 자기소개서. 등록한 순서대로 |
| `experiences[]` | `{ title, startMonth, endMonth, role, description }` | 경험·경력. `endMonth`가 `null`이면 재직 중 |
| `portfolios[]` | `{ fileName, sizeBytes, url, expiresAt }` | 면접자가 올린 **완료된** 포트폴리오(PDF). 나중에 올린 것 먼저, 없으면 빈 배열이다. 업로드 중인 것은 나오지 않는다. `url`은 파일을 열 수 있는 링크로 `expiresAt`까지(평가 마감까지 최대 5분) 유효하며 로그에 남기지 않는다. 마감까지 1초 미만이면 링크를 발급할 수 없어 해당 파일을 생략한다. 포트폴리오 `id`는 내려주지 않는다 |

```json
{
  "items": [
    {
      "intervieweeId": 501,
      "nickname": "차분한 수달",
      "avatarId": 1,
      "careerLevel": "UNDER_1Y",
      "intervieweeCount": 3,
      "interviewerCount": 1,
      "coverLetters": [{ "content": "자유롭게 작성한 자기소개서 내용" }],
      "experiences": [
        { "title": "서비스 개선 프로젝트", "startMonth": "2025-03", "endMonth": "2025-08", "role": "기획·개발", "description": "온보딩을 개선했다" }
      ],
      "portfolios": [
        { "fileName": "내 포트폴리오.pdf", "sizeBytes": 1048576, "url": "https://…(서명된 읽기 링크)", "expiresAt": "2026-12-20T10:05:00Z" }
      ]
    }
  ]
}
```

**에러**: `FORBIDDEN`, `NOT_FOUND`, `DOCUMENTS_NOT_OPEN`

## QuestionItem

| 필드 | 타입 | 필수 | 설명 |
| --- | --- | --- | --- |
| `question` | string | O | 1~200글자, **한 줄**(줄바꿈·제어 문자가 있으면 400) |
| `intent` | string | O | 질문 의도. 1~200글자, **한 줄**(줄바꿈·제어 문자가 있으면 400) |
| `answerGuide` | string \| null | | 모범 답변 방향. 최대 500글자, 줄바꿈 허용. 비우거나 `null`이면 없는 것으로 본다 |

## GET /interview-rooms/{roomId}/interviewees/{intervieweeId}/questions — 면접자별 준비 질문 조회

| 항목 | 내용 |
| --- | --- |
| 권한 | 방 면접관 |
| 응답 | 200 `{ "items": [QuestionItem] }` |

응답과 저장 요청의 `items`는 같은 모양입니다(아래 저장 API의 예시 참고). **내가 이 면접자를 위해 저장한 질문**만 화면 순서대로 줍니다(다른 면접관의 질문은 섞이지 않음). 저장한 적이 없으면 빈 배열입니다. 시간 제한은 없습니다. 취소된 방, 내가 맡은 면접자가 아닌 ID는 404입니다.

**에러**: `FORBIDDEN`, `NOT_FOUND`

## PUT /interview-rooms/{roomId}/interviewees/{intervieweeId}/questions — 면접자별 준비 질문 저장

| 항목 | 내용 |
| --- | --- |
| 권한 | 방 면접관 |
| 응답 | 200 `{ "items": [QuestionItem] }` (저장된 목록) |

질문 **목록 전체**를 받아 통째로 바꿉니다. 같은 내용을 다시 보내도 결과가 같고, 빈 배열은 목록을 비웁니다. 면접자당 **3개까지**이며 4개 이상이면 400 `INVALID_REQUEST`입니다(`QST-01`). 두 탭이 같은 목록을 고치면 나중에 도착한 저장이 이깁니다.

```json
{
  "items": [
    {
      "question": "예약 완료율을 어떤 지표로 확인했나요?",
      "intent": "성과를 판단한 근거를 확인한다",
      "answerGuide": "지표 정의, 측정 방법, 결과를 설명한다"
    }
  ]
}
```

저장은 대기실이 열린 때부터 면접 시작 전까지 할 수 있습니다(`QST-01`). 정규방은 방 시작 시각 전이면 409 `QUESTION_NOT_OPEN`, 방 시작 20분 뒤부터는 409 `QUESTION_CLOSED`입니다. 자유방은 예약 직후부터 쓸 수 있고 운영자가 시작한 때부터 409 `QUESTION_CLOSED`입니다. 자동 저장이 이 오류를 받으면 저장을 멈추고 마감을 안내합니다. 조회는 계속 됩니다.

**에러**: `INVALID_REQUEST`, `FORBIDDEN`, `NOT_FOUND`, `QUESTION_NOT_OPEN`, `QUESTION_CLOSED`

## GET /members/me/questions — 내 질문 보관함

| 항목 | 내용 |
| --- | --- |
| 권한 | 본인 |
| 응답 | 200 `{ "groups": [...] }` |

| 쿼리 | 타입 | 기본 | 설명 |
| --- | --- | --- | --- |
| `months` | number | 3 | 1~12. 이 개월 수 안에 시작한 방만 보인다. 자유방은 만든 시각으로 본다 |

내가 면접관으로 쓴 질문을 **방별로 묶어 최근 방부터** 줍니다. 같은 방에서 면접자 둘에게 쓴 질문은 한 `questions` 배열에 합쳐지고, 응답에 면접자 식별자가 없어 면접자별로 나눌 수 없습니다. 3개 제한은 면접자별 저장에만 적용되므로 `questions`는 3개를 넘을 수 있습니다. 아직 열리지 않은 방에서 미리 쓴 질문도 포함합니다. 취소된 방, 내가 취소한 예약, 취소하거나 탈퇴한 면접자의 질문은 빠집니다(`QST-03`).

| 필드 | 타입 | 설명 |
| --- | --- | --- |
| `groups[].roomId` | number | |
| `groups[].scheduleType` | string | `REGULAR` 또는 `ON_DEMAND`([자유방](room.md#자유방)) |
| `groups[].startsAt` | string \| null | 자유방은 `null` |
| `groups[].questions[]` | `QuestionItem` | 화면 순서대로. 1개 이상 |

```json
{
  "groups": [
    {
      "roomId": 31,
      "scheduleType": "REGULAR",
      "startsAt": "2026-12-03T11:00:00Z",
      "questions": [
        { "question": "예약 완료율을 어떤 지표로 확인했나요?", "intent": "성과를 판단한 근거를 확인한다", "answerGuide": null }
      ]
    }
  ]
}
```

응답에 **면접자를 가리키는 표시는 없습니다**(이전의 `면접자 A` 라벨은 폐지).

**에러**: `INVALID_REQUEST`
