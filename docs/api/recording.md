# 답변 녹음

면접자가 질문별 답변 녹음을 올립니다(`INT-14`). 설계: [답변 녹음 설계](../design/answer-recording.md). 재생 API는 아직 없습니다.

## 순서

1. `interview.state.currentQuestion`의 대상이 나이면 녹음을 시작하고, 다음 질문이나 면접 종료에 끝냅니다. 질문마다 파일 하나입니다
2. 업로드 시작을 부릅니다
3. 응답의 `upload.url`에 `upload.method`로 파일을 보냅니다. `upload.headers`를 그대로 싣습니다
4. 완료를 부릅니다

| 경로 변수 | 설명 |
| --- | --- |
| `reservationId` | 내 면접자 예약 ID |
| `questionId` | 실시간 `currentQuestion.questionId` |

두 API 모두 로그인한 면접자 본인만 부릅니다. 내 예약이 아니거나, 취소했거나, 이 예약이 받은 질문이 아니면 같은 404 `NOT_FOUND`입니다.

## POST /reservations/{reservationId}/questions/{questionId}/recording — 업로드 시작

| 필드 | 타입 | 규칙 |
| --- | --- | --- |
| `contentType` | string | `audio/webm` 또는 `audio/mp4`. `;codecs=…`는 붙여도 됩니다 |
| `sizeBytes` | number | 1 이상 30MB(31457280) 이하 |
| `durationSeconds` | number | 녹음 길이(초, 올림). 1~1800 |

응답 201

```json
{
  "questionId": "104",
  "upload": {
    "url": "https://…",
    "method": "PUT",
    "headers": { "Content-Type": "audio/webm" },
    "expiresAt": "2027-01-02T11:30:00Z"
  }
}
```

- `upload.url`은 5분 동안 유효합니다. 선언한 크기와 `Content-Type`이 다르면 저장소가 403으로 거절합니다
- 완료 전에 다시 부르면 앞의 업로드를 버리고 새 URL을 줍니다
- 면접 종료 24시간 뒤까지 시작할 수 있습니다

**에러**: 400 `INVALID_REQUEST` `INVALID_RECORDING_TYPE`, 404 `NOT_FOUND`, 409 `RECORDING_ALREADY_UPLOADED` `RECORDING_UPLOAD_CLOSED`, 413 `RECORDING_TOO_LARGE`

## POST …/recording/complete — 업로드 완료

응답 200

```json
{ "questionId": "104", "durationSeconds": 95, "uploadedAt": "2027-01-02T11:26:00Z" }
```

- 이미 완료한 것을 다시 불러도 같은 200입니다
- 409 `RECORDING_UPLOAD_INCOMPLETE`: 파일이 아직 없습니다. 올린 뒤 다시 부릅니다
- 400 `INVALID_RECORDING_TYPE`: 크기나 형식이 선언과 다릅니다. 파일과 기록을 지웠으니 시작부터 다시 합니다
- 404 `NOT_FOUND`: 시작하지 않았거나, 시작한 지 15분이 지났습니다
