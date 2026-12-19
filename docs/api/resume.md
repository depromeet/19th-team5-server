# 서류 API (자기소개서 · 경험·경력 · 포트폴리오)

[← API 명세 목차](README.md)

면접자가 예약 전에 등록하는 서류입니다. 모두 **내 것만** 다루고 권한은 「본인」입니다. 면접자 예약은 셋 중 하나 이상이 있어야 합니다(없으면 409 `PROFILE_INCOMPLETE`). 설계는 [resume.md](../design/resume.md)를 봅니다.

## 입력 공통 규칙

- 글자 수는 화면에 보이는 글자 기준입니다.
- 그림 이모지(😀, ❤️)는 400입니다. 글자 모양 기호(★, ▶)는 됩니다. **포트폴리오 파일 이름은 예외**로 이모지가 됩니다(제어 문자만 막습니다).
- 앞뒤 공백은 그대로 저장합니다.
- 목록은 **등록한 순서대로**(오래된 것 먼저) 줍니다. 없으면 `items: []`.
- 남의 것과 없는 것은 구분하지 않고 404 `NOT_FOUND`입니다.

---

## 자기소개서

### CoverLetterResponse

| 필드 | 타입 | 설명 |
| --- | --- | --- |
| `id` | number | |
| `content` | string | 본문 |
| `createdAt` | string | |
| `updatedAt` | string | |

### GET /members/me/cover-letters — 목록

응답 200 `{ "items": [CoverLetterResponse] }`

```json
{
  "items": [
    { "id": 12, "content": "자유롭게 작성한 자기소개서 내용", "createdAt": "2026-12-01T12:00:00Z", "updatedAt": "2026-12-01T12:00:00Z" }
  ]
}
```

### POST /members/me/cover-letters — 등록

| 필드 | 타입 | 필수 | 설명 |
| --- | --- | --- | --- |
| `content` | string | O | 1~2,000글자, 줄바꿈 허용. 공백만 있으면 400 |

한 회원이 여러 개를 등록할 수 있고 개수 제한은 없습니다. 응답 201 `CoverLetterResponse`

**에러**: `INVALID_REQUEST`

### PATCH /members/me/cover-letters/{coverLetterId} — 수정

Content-Type `application/merge-patch+json` 또는 `application/json`. `content`만 보냅니다. `null`, 모르는 필드, 빈 본문은 400입니다. 응답 200 `CoverLetterResponse`

**에러**: `INVALID_REQUEST`, `NOT_FOUND`

### DELETE /members/me/cover-letters/{coverLetterId} — 삭제

되돌릴 수 없습니다. 응답 204

**에러**: `NOT_FOUND`

---

## 경험·경력

### ExperienceResponse

| 필드 | 타입 | 설명 |
| --- | --- | --- |
| `id` | number | |
| `title` | string | |
| `startMonth` | string | `YYYY-MM` |
| `endMonth` | string \| null | `YYYY-MM`. `null`이면 재직 중 |
| `role` | string | |
| `description` | string | |
| `createdAt` | string | |
| `updatedAt` | string | |

### GET /members/me/experiences — 목록

등록한 순서대로 줍니다(시작 월과 무관). 응답 200 `{ "items": [ExperienceResponse] }`

```json
{
  "items": [
    {
      "id": 7,
      "title": "서비스 개선 프로젝트",
      "startMonth": "2024-03",
      "endMonth": null,
      "role": "기획·개발",
      "description": "사용자 피드백을 분석해 온보딩을 개선했다",
      "createdAt": "2026-12-01T12:00:00Z",
      "updatedAt": "2026-12-01T12:00:00Z"
    }
  ]
}
```

### POST /members/me/experiences — 등록

| 필드 | 타입 | 필수 | 설명 |
| --- | --- | --- | --- |
| `title` | string | O | 1~50글자 |
| `role` | string | O | 1~30글자 |
| `description` | string | O | 1~700글자, 줄바꿈 허용 |
| `startMonth` | string | O | `YYYY-MM`. 이번 달(한국 시간) 이하 |
| `endMonth` | string \| null | | `YYYY-MM`. `null`(또는 생략)이면 재직 중. `startMonth` 이상, 이번 달 이하 |

```json
{
  "title": "서비스 개선 프로젝트",
  "role": "기획·개발",
  "description": "사용자 피드백을 분석해 온보딩을 개선했다",
  "startMonth": "2024-03",
  "endMonth": "2024-12"
}
```

응답 201 `ExperienceResponse`

**에러**: `INVALID_REQUEST`

### PATCH /members/me/experiences/{experienceId} — 수정

Content-Type `application/merge-patch+json` 또는 `application/json`. 바꿀 필드만 보냅니다. **`endMonth`만 `null`을 보낼 수 있고** 재직 중으로 바뀝니다. 다른 필드의 `null`, 모르는 필드, 빈 본문은 400입니다. 기간 규칙은 바뀐 뒤의 값으로 다시 검사합니다. 응답 200 `ExperienceResponse`

**에러**: `INVALID_REQUEST`, `NOT_FOUND`

### DELETE /members/me/experiences/{experienceId} — 삭제

응답 204

**에러**: `NOT_FOUND`

---

## 포트폴리오

PDF를 S3에 올리는 **2단계 업로드**입니다. 완료(`complete`)를 불러야 서류로 셉니다.

```
1) POST /members/me/portfolios                 { fileName, sizeBytes }  → 201 { id, ..., upload: { url, method, headers, expiresAt } }
2) PUT  <upload.url>                           파일 본문. upload.headers를 그대로 싣는다 (브라우저 → S3 직접)
3) POST /members/me/portfolios/{id}/complete                            → 200 PortfolioResponse
```

### PortfolioResponse (완료된 포트폴리오)

| 필드 | 타입 | 설명 |
| --- | --- | --- |
| `id` | number | |
| `fileName` | string | |
| `sizeBytes` | number | |
| `uploadedAt` | string | 업로드 완료를 확인한 시각 |

### GET /members/me/portfolios — 목록

**완료된 것만**, 나중에 올린 것 먼저 줍니다. 응답 200 `{ "items": [PortfolioResponse] }`

### POST /members/me/portfolios — 업로드 시작

| 필드 | 타입 | 필수 | 설명 |
| --- | --- | --- | --- |
| `fileName` | string | O | `.pdf`(대소문자 무시)로 끝나야 한다. 공백만 있거나 제어 문자가 있으면 400 |
| `sizeBytes` | number | O | 1 이상, 상한(기본 20MB) 이하. 업로드 URL이 이 크기로 서명된다 |

응답 201

| 필드 | 타입 | 설명 |
| --- | --- | --- |
| `id` | number | 이후 `complete`·삭제에 쓴다 |
| `fileName` | string | |
| `sizeBytes` | number | |
| `upload.url` | string | 서명된 업로드 URL. 로그에 남기지 않는다 |
| `upload.method` | string | `PUT` |
| `upload.headers` | object | 그대로 실어야 하는 헤더. 예: `{"Content-Type":"application/pdf"}`. `Content-Length`는 브라우저가 채운다 |
| `upload.expiresAt` | string | 이 시각 뒤에는 URL이 거절된다 |

```json
{ "fileName": "내 포트폴리오.pdf", "sizeBytes": 1048576 }
```

응답 예시

```json
{
  "id": 3,
  "fileName": "내 포트폴리오.pdf",
  "sizeBytes": 1048576,
  "upload": {
    "url": "https://s3.example.com/...(서명된 URL)",
    "method": "PUT",
    "headers": { "Content-Type": "application/pdf" },
    "expiresAt": "2026-12-01T12:15:00Z"
  }
}
```

- 개수 상한(기본 2개)은 완료된 것과 업로드 중인 것을 함께 셉니다. 15분 안에 완료하지 않은 업로드는 세지 않습니다.
- 선언한 크기와 `Content-Type`이 다르면 저장소가 403으로 거절합니다.

**에러**: `INVALID_REQUEST`, `INVALID_FILE_TYPE`, `PORTFOLIO_TOO_LARGE`(413), `PORTFOLIO_LIMIT_REACHED`

### POST /members/me/portfolios/{portfolioId}/complete — 업로드 완료

파일을 올린 뒤 부릅니다. 요청 본문은 없습니다. 서버가 파일 크기와 앞 5바이트(`%PDF-`)를 확인합니다. 응답 200 `PortfolioResponse`

```json
{ "id": 3, "fileName": "내 포트폴리오.pdf", "sizeBytes": 1048576, "uploadedAt": "2026-12-01T12:03:00Z" }
```

- 아직 올라오지 않았으면 409 `PORTFOLIO_UPLOAD_INCOMPLETE`: 같은 URL로 다시 올리고 다시 부르면 됩니다.
- 크기가 선언과 다르거나 PDF가 아니면 파일과 기록을 지우고 400 `INVALID_FILE_TYPE`.
- 시작한 지 15분이 지나 만료된 업로드는 404 `NOT_FOUND`: 처음부터 다시 시작합니다.
- 이미 완료한 것을 다시 불러도 같은 200입니다.

**에러**: `INVALID_FILE_TYPE`, `NOT_FOUND`, `PORTFOLIO_UPLOAD_INCOMPLETE`

### GET /members/me/portfolios/{portfolioId}/file — 파일 읽기 링크

완료된 것만 됩니다. 업로드 중인 것과 남의 것은 404입니다. 응답 200

| 필드 | 타입 | 설명 |
| --- | --- | --- |
| `url` | string | 파일을 열 수 있는 URL. 로그에 남기지 않는다 |
| `expiresAt` | string | 5분 유효 |

**에러**: `NOT_FOUND`

### DELETE /members/me/portfolios/{portfolioId} — 삭제

완료된 것과 업로드 중인 것 모두 지울 수 있습니다. 되돌릴 수 없습니다. 응답 204

**에러**: `NOT_FOUND`
