# 인증 API

[← API 명세 목차](README.md)

가입, 로그인, 토큰, 비밀번호 재설정, 가입 화면의 처리방침 본문을 다룹니다. 설계는 [auth.md](../design/auth.md)를 봅니다.

## 토큰 규칙

| 토큰 | 전달 방식 | 설명 |
| --- | --- | --- |
| 액세스 토큰 | 응답 본문 `accessToken`. 요청에 `Authorization: Bearer <토큰>` | 만료되면 401 `TOKEN_EXPIRED` |
| 리프레시 토큰 | `Set-Cookie: refresh_token=...; Path=/api/v1/auth; Secure; HttpOnly; SameSite=Strict` | JS로 읽을 수 없고 `/api/v1/auth` 아래 요청에만 자동으로 실린다. 로그인부터 14일이고 재발급해도 늘어나지 않는다 |

`TokenResponse` (로그인·가입·재발급·비밀번호 변경이 공통으로 쓴다)

| 필드 | 타입 | 설명 |
| --- | --- | --- |
| `accessToken` | string | 액세스 토큰 |
| `tokenType` | string | 항상 `Bearer` |
| `expiresIn` | number | 액세스 토큰 유효 시간(초) |

API가 401 `TOKEN_EXPIRED`를 주면 `POST /auth/reissue`로 재발급받고 원래 요청을 다시 보냅니다. 재발급이 `REFRESH_TOKEN_INVALID`면 로그인 화면으로 보냅니다. 재발급 요청이 동시에 두 번 가면 하나는 409 `REFRESH_IN_PROGRESS`이므로 한 번에 하나만 보내는 것을 권장합니다.

---

## 회원가입 흐름

```
1) POST /auth/email-verifications            { email, purpose: "SIGNUP" }        → 204
2) POST /auth/email-verifications/confirm    { email, purpose: "SIGNUP", code }  → 200 { verificationToken, expiresIn }
3) GET  /terms/privacy                                                           → 200 { version, content }
4) POST /auth/signup                         { email, password, verificationToken,
                                               privacyConsent: { agreed: true, version } }   → 201 TokenResponse
5) POST /members/me/onboarding               (4에서 받은 액세스 토큰으로)
```

비밀번호 찾기는 1, 2를 `purpose: "PASSWORD_RESET"`으로 하고 `POST /auth/password-reset`을 부릅니다.

---

## POST /auth/email-verifications — 이메일 인증코드 발송

| 항목 | 내용 |
| --- | --- |
| 권한 | 없음 |
| 응답 | 204 (본문 없음) |

6자리 숫자 코드를 이메일로 보냅니다. 유효 5분, 재발송 쿨타임 60초, 이메일·용도별 하루 5회입니다(`AUTH-04`).

**요청**

| 필드 | 타입 | 필수 | 설명 |
| --- | --- | --- | --- |
| `email` | string | O | 최대 254자. 영문·숫자·기호(ASCII)만. 대소문자 구분 없음 |
| `purpose` | string | O | `SIGNUP` 또는 `PASSWORD_RESET` |

```json
{ "email": "user@example.com", "purpose": "SIGNUP" }
```

`SIGNUP`은 이미 가입된 이메일이면 `409 DUPLICATE_EMAIL`입니다. 로그인으로 안내하세요. `PASSWORD_RESET`은 가입 여부와 관계없이 같은 204를 주고(계정 존재 여부를 숨긴다), 가입되지 않은 이메일에는 메일만 가지 않습니다. 204를 받아도 메일이 오지 않을 수 있으니 "메일이 오지 않으면 다시 받기"를 화면에 두세요.

**에러**: `INVALID_REQUEST`, `DUPLICATE_EMAIL`(409, `SIGNUP`만), `EMAIL_CODE_COOLDOWN`(429, `Retry-After`), `EMAIL_CODE_DAILY_LIMIT`(429), `TOO_MANY_REQUESTS`(429, `Retry-After`)

주소와 무관하게 같은 곳에서 10분 20회·하루 60회, 서버 전체에서 1시간 100회·하루 500회를 넘으면 `TOO_MANY_REQUESTS`입니다.

---

## POST /auth/email-verifications/confirm — 이메일 인증코드 확인

| 항목 | 내용 |
| --- | --- |
| 권한 | 없음 |
| 응답 | 200 |

**요청**

| 필드 | 타입 | 필수 | 설명 |
| --- | --- | --- | --- |
| `email` | string | O | 발송 때와 같은 값 |
| `purpose` | string | O | 발송 때와 같은 값 |
| `code` | string | O | 숫자 6자리 |

**응답**

| 필드 | 타입 | 설명 |
| --- | --- | --- |
| `verificationToken` | string | 일회용 토큰. 이메일·용도에 묶여 있다 |
| `expiresIn` | number | 토큰 유효 시간(초). 10분 |

```json
{ "verificationToken": "eyJ...", "expiresIn": 600 }
```

코드는 5번까지 틀릴 수 있고 그 뒤에는 맞는 코드도 무효라 다시 받아야 합니다.

**에러**: `INVALID_REQUEST`, `EMAIL_CODE_MISMATCH`, `EMAIL_CODE_EXPIRED`

---

## GET /terms/privacy — 개인정보 처리방침 본문

| 항목 | 내용 |
| --- | --- |
| 권한 | 없음 |
| 응답 | 200 |

가입 화면의 `보기`에서 보여 줄 본문입니다. 받은 `version`을 가입 요청의 `privacyConsent.version`에 그대로 보냅니다.

| 필드 | 타입 | 설명 |
| --- | --- | --- |
| `version` | string | 시행일 `YYYY-MM-DD` |
| `content` | string | 마크다운 본문 |

```json
{ "version": "2026-12-19", "content": "# 개인정보 처리방침\n..." }
```

---

## POST /auth/signup — 회원가입

| 항목 | 내용 |
| --- | --- |
| 권한 | 없음 |
| 응답 | 201 `TokenResponse` + 리프레시 쿠키. 가입 직후 로그인 상태 |

**요청**

| 필드 | 타입 | 필수 | 설명 |
| --- | --- | --- | --- |
| `email` | string | O | 인증에 쓴 이메일과 같아야 한다 |
| `password` | string | O | 8~64자, 영문과 숫자 각 1자 이상(`AUTH-05`). 한글은 23자까지 |
| `verificationToken` | string | O | 인증코드 확인에서 받은 토큰 |
| `privacyConsent.agreed` | boolean | O | `true`여야 한다. 아니면 400 |
| `privacyConsent.version` | string | O | `GET /terms/privacy`에서 받아 보여 준 `version` |

```json
{
  "email": "user@example.com",
  "password": "abcd1234",
  "verificationToken": "eyJ...",
  "privacyConsent": { "agreed": true, "version": "2026-12-19" }
}
```

필수 동의는 `개인정보 수집·이용` 1종뿐입니다(`AUTH-02`). 이용약관·만 14세 이상 확인은 받지 않습니다.

**에러**: `INVALID_REQUEST`, `INVALID_PASSWORD_FORMAT`, `VERIFICATION_TOKEN_INVALID`, `DUPLICATE_EMAIL`, `TERMS_VERSION_MISMATCH`

---

## POST /auth/login — 로그인

| 항목 | 내용 |
| --- | --- |
| 권한 | 없음 |
| 응답 | 200 `TokenResponse` + 리프레시 쿠키 |

| 필드 | 타입 | 필수 | 설명 |
| --- | --- | --- | --- |
| `email` | string | O | |
| `password` | string | O | |

없는 이메일, 틀린 비밀번호, 탈퇴 회원은 모두 같은 `INVALID_CREDENTIALS`입니다.

```json
{ "email": "user@example.com", "password": "abcd1234" }
```

응답 (가입·재발급·비밀번호 변경도 같은 모양)

```json
{ "accessToken": "eyJ...", "tokenType": "Bearer", "expiresIn": 1800 }
```

**에러**: `INVALID_REQUEST`, `INVALID_CREDENTIALS`

---

## POST /auth/reissue — 액세스 토큰 재발급

| 항목 | 내용 |
| --- | --- |
| 권한 | 없음 (리프레시 쿠키) |
| 요청 | 본문 없음. 쿠키가 자동으로 실린다(`credentials: 'include'`) |
| 응답 | 200 `TokenResponse` + 새 리프레시 쿠키 |

**에러**: `REFRESH_TOKEN_INVALID`, `REFRESH_IN_PROGRESS`

---

## POST /auth/logout — 로그아웃

| 항목 | 내용 |
| --- | --- |
| 권한 | 없음 (리프레시 쿠키) |
| 요청 | 본문 없음 |
| 응답 | 204 + 리프레시 쿠키 삭제 |

이미 로그아웃된 상태(쿠키 없음, 폐기된 토큰)여도 204입니다.

---

## POST /auth/password-reset — 비밀번호 재설정

| 항목 | 내용 |
| --- | --- |
| 권한 | 없음 |
| 응답 | 204 + 리프레시 쿠키 삭제. **새 토큰은 주지 않는다** |

| 필드 | 타입 | 필수 | 설명 |
| --- | --- | --- | --- |
| `verificationToken` | string | O | `purpose: "PASSWORD_RESET"` 인증에서 받은 토큰 |
| `newPassword` | string | O | 8~64자, 영문+숫자 |

```json
{ "verificationToken": "eyJ...", "newPassword": "newpass1234" }
```

서버는 그 회원의 **리프레시 토큰을 모두 폐기**합니다. 다른 기기가 이미 받은 액세스 토큰은 만료(30분)까지 유효하고, 그 뒤 재발급이 막혀 로그아웃됩니다. 성공하면 이 기기는 로그인 화면으로 보내 다시 로그인하게 합니다. 가입하지 않은 이메일의 토큰이어도 같은 204입니다.

**에러**: `INVALID_REQUEST`, `INVALID_PASSWORD_FORMAT`, `VERIFICATION_TOKEN_INVALID`

---

## POST /auth/ws-ticket — WebSocket 티켓 발급

| 항목 | 내용 |
| --- | --- |
| 권한 | 로그인 |
| 요청 | 본문 없음 |
| 응답 | 200 |

실시간 서버에 연결할 때 쓰는 일회용 티켓입니다. 연결 절차는 [realtime-api.md](../realtime-api.md)를 봅니다.

| 필드 | 타입 | 설명 |
| --- | --- | --- |
| `ticket` | string | 일회용 JWT |
| `expiresIn` | number | 유효 시간(초). 30초 |

```json
{ "ticket": "eyJ...", "expiresIn": 30 }
```

**에러**: `INVALID_TOKEN`, `TOKEN_EXPIRED`, `FORBIDDEN`

---

## GET /.well-known/jwks.json — 공개키 목록

realtime 서버가 티켓을 검증하려고 받아 가는 공개키 목록(RFC 7517)입니다. 프론트는 쓰지 않습니다. 인증 없이 부르고 5분간 캐시됩니다.
