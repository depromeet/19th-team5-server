# REST API 명세

프론트엔드가 core 서버의 REST API를 연동할 때 보는 문서입니다. 실시간(WebSocket·WebRTC)은 [realtime-api.md](../realtime-api.md)를 봅니다.

| 항목 | 내용 |
| --- | --- |
| 기준 코드 | `develop` `0180dac` (2026-12-20) |
| 계약 | 이 문서가 프론트엔드 연동 규약이다. 실시간 계약([realtime-api.md](../realtime-api.md))과 같은 방식으로 배포 전에 명시한다. API를 바꿀 때는 이 문서도 같은 PR에서 고친다. 서버 Swagger와 어긋나면 어느 쪽이 맞는지 확인해 한쪽을 고친다 |
| 비즈니스 규칙 | [서비스 정책](../policy.md). 이 문서는 정책 ID(`EVL-03` 등)로만 인용한다 |

## 문서 구성

| 문서 | 다루는 API |
| --- | --- |
| [auth.md](auth.md) | 이메일 인증, 회원가입, 로그인, 토큰 재발급, 비밀번호 재설정, 처리방침, WebSocket 티켓 |
| [member.md](member.md) | 내 정보, 온보딩, 프로필·비밀번호 변경, 탈퇴, 내 면접 기록 목록 |
| [resume.md](resume.md) | 자기소개서, 경험·경력, 포트폴리오 |
| [room.md](room.md) | 면접방 목록·상세, 방 시간표와 상태, 면접방 개설 요청 |
| [reservation.md](reservation.md) | 예약, 내 예약 조회, 예약 취소 |
| [interview-prep.md](interview-prep.md) | 면접자 서류, 준비 질문, 내 질문 보관함 |
| [recording.md](recording.md) | 답변 녹음 업로드 |
| [feedback.md](feedback.md) | 평가표, 결과, 면접관 좋아요, 서비스 평가 |
| [lobby.md](lobby.md) | 3D 로비 월드 채팅 최근 이력 조회 |
| [notice.md](notice.md) | 로비 공지 배너, 공지 목록 |
| [notification.md](notification.md) | 내 알림 목록, 읽음 처리, 새 알림 신호(SSE) |
| [admin.md](admin.md) | 운영자 API (면접방, 회원, 개설 요청, 공지, 월드 채팅, 감사 로그) |

---

## 공통 규칙

### 요청

| 항목 | 규칙 |
| --- | --- |
| 기본 경로 | `/api/v1` |
| 본문 형식 | `Content-Type: application/json` |
| 인증 | `Authorization: Bearer <액세스 토큰>`. 아래 「인증 없이 부르는 API」를 뺀 모든 API |
| ID | 숫자(`Long`). 회원 ID는 [운영자 API](admin.md)를 뺀 어떤 응답에도 나오지 않는다. 예약 ID, 방 ID처럼 화면이 쓰는 ID만 준다 |
| 부분 수정(`PATCH`) | JSON Merge Patch(RFC 7396). `Content-Type: application/merge-patch+json` 또는 `application/json`. 보낸 필드만 바뀐다 |
| 페이지네이션 | [운영자 API](admin.md#목록-나눠-받기) 일부를 빼면 없다. 목록은 한 번에 모두 주고 항목은 `items` 배열에 담긴다. 없으면 `items: []` |

요청 예시 (인증이 필요한 API)

```http
GET /api/v1/members/me HTTP/1.1
Authorization: Bearer eyJhbGciOi...
```

액세스 토큰은 30분 동안 유효합니다. 만료되면 401 `TOKEN_EXPIRED`가 오고 [재발급](auth.md#post-authreissue--액세스-토큰-재발급)으로 새로 받습니다.

#### 인증 없이 부르는 API

액세스 토큰 없이 부른다. 이 경로에는 `Authorization` 헤더를 붙여도 읽지 않는다(만료된 토큰이 붙어 있어도 401이 나지 않는다).

- `POST /auth/email-verifications`, `POST /auth/email-verifications/confirm`
- `POST /auth/signup`, `POST /auth/login`, `POST /auth/password-reset`
- `POST /auth/reissue`, `POST /auth/logout` (리프레시 쿠키만 본다)
- `GET /terms/privacy`
- `GET /notices/banner` (비회원도 로비 배너를 본다)
- `GET /.well-known/jwks.json` (realtime 서버용)

#### 권한 표기

각 API 제목 아래의 「권한」 칸은 다음 뜻입니다.

| 표기 | 뜻 |
| --- | --- |
| 없음 | 인증 없이 부름 |
| 로그인 | 액세스 토큰이 있는 회원이면 누구나. 온보딩 전·이용 제한 회원도 포함 |
| 본인 | 액세스 토큰의 주인 자신의 것만 다룸. URL에 회원 ID를 받지 않는다 |
| 방 면접관 / 방 면접자 | 해당 방에 예약한 회원만. 아니면 403 또는 404 (API마다 적음) |
| ADMIN | 토큰 `roles`에 `ADMIN`이 있어야 한다. 아니면 403 `FORBIDDEN` |

탈퇴한 회원의 액세스 토큰은 모든 API에서 401 `INVALID_TOKEN`입니다.

### 시각과 날짜

- 시각은 RFC 3339 UTC 문자열입니다. 예: `2026-12-03T11:00:00Z`. 화면에서 한국 시각으로 바꿔 보여 줍니다.
- 날짜는 한국 날짜 `YYYY-MM-DD`, 월은 `YYYY-MM`입니다.

### 응답

| HTTP | 언제 |
| --- | --- |
| 200 | 조회·수정 성공 |
| 201 | 생성 성공. 만든 리소스를 본문으로 준다 |
| 204 | 본문 없는 성공(삭제, 좋아요 등). 같은 요청을 다시 보내도 204인 API가 많다(각 API에 적음) |
| 4xx / 5xx | 아래 「에러 형식」 |

### 에러 형식

모든 에러는 Problem JSON(RFC 9457, `application/problem+json`)이고 `code`가 붙습니다. **프론트는 HTTP 상태가 아니라 `code`로 분기합니다.**

```json
{
  "type": "about:blank",
  "title": "Conflict",
  "status": 409,
  "detail": "개인정보 처리방침이 개정되었습니다. 최신 내용을 확인하고 다시 동의해 주세요.",
  "instance": "/api/v1/auth/signup",
  "code": "TERMS_VERSION_MISMATCH"
}
```

| 필드 | 설명 |
| --- | --- |
| `code` | 에러 코드. 아래 표 |
| `detail` | 사람이 읽는 메시지. 화면에 그대로 보여 줄 수 있다 |
| `status` | HTTP 상태 |
| `invalidParams` | 필드 형식 검증(Bean Validation)에 걸린 400 `INVALID_REQUEST`일 때만. `[{ "name": "필드명", "reason": "이유" }]`. **같은 `INVALID_REQUEST`여도 없을 수 있다**(예: 바꿀 값이 하나도 없는 프로필 PATCH, 서버 규칙 검사에 걸린 요청). 배열이 없으면 `detail`만 보여 준다 |
| `requiredOneOf` | 409 `PROFILE_INCOMPLETE`일 때만. 등록할 수 있는 서류 종류 배열 |

필드 형식 검증에 걸린 400은 틀린 칸을 `invalidParams`로 알려 줍니다.

```json
{
  "type": "about:blank",
  "title": "Bad Request",
  "status": 400,
  "detail": "요청 값이 올바르지 않습니다.",
  "instance": "/api/v1/members/me/onboarding",
  "code": "INVALID_REQUEST",
  "invalidParams": [{ "name": "avatarId", "reason": "must not be null" }]
}
```

`Retry-After`(초) 헤더는 429 중 **인증코드 재발송 쿨타임(`EMAIL_CODE_COOLDOWN`)과 요청 제한(`TOO_MANY_REQUESTS`)에** 옵니다. 일일 한도 초과(`EMAIL_CODE_DAILY_LIMIT`)에는 없으니, 헤더가 없으면 "내일 다시 시도"로 안내합니다. `invalidParams[].reason`은 서버 검증 메시지라 화면 문구로 쓰지 말고 칸 표시에만 씁니다.

### 에러 코드 표

이 표는 서버의 `ErrorCode`와 같습니다. 각 API 문서의 「에러」는 그 API가 낼 수 있는 코드만 모은 것입니다.

#### 공통

| 코드 | HTTP | 언제 | 프론트 처리 |
| --- | --- | --- | --- |
| `INVALID_REQUEST` | 400 | 필수 값 누락, 형식·범위 위반, 모르는 enum 값, 잘못된 JSON | `invalidParams`로 틀린 칸 표시 |
| `INVALID_PASSWORD_FORMAT` | 400 | 비밀번호가 8~64자, 영문+숫자 규칙 위반 | 입력 칸 아래에 규칙 안내 |
| `INVALID_TOKEN` | 401 | 액세스 토큰이 없거나 올바르지 않음, 탈퇴한 회원 | 로그인 화면으로 |
| `TOKEN_EXPIRED` | 401 | 액세스 토큰 만료 | `POST /auth/reissue` 후 원래 요청 재시도 |
| `FORBIDDEN` | 403 | 권한 없음(예: 면접관이 아닌 회원, ADMIN이 아님) | 권한 없음 안내 |
| `NOT_FOUND` | 404 | 없거나 접근할 수 없는 리소스. 남의 것과 없는 것은 구분하지 않는다 | 없는 항목 안내 |
| `INTERNAL_ERROR` | 500 | 서버 오류 | 잠시 후 다시 시도 안내 |

#### 인증·가입

| 코드 | HTTP | 언제 | 프론트 처리 |
| --- | --- | --- | --- |
| `INVALID_CREDENTIALS` | 401 | 없는 이메일, 틀린 비밀번호, 탈퇴 회원(구분하지 않음) | "이메일 또는 비밀번호를 확인해 주세요" |
| `DUPLICATE_EMAIL` | 409 | 이미 가입된 이메일 | 로그인 유도 |
| `REFRESH_TOKEN_INVALID` | 401 | 리프레시 쿠키가 없거나 만료·폐기됨 | 로그인 화면으로 |
| `REFRESH_IN_PROGRESS` | 409 | 다른 탭이 방금 재발급함 | 잠시 뒤 재시도(보통 새 토큰이 이미 있음) |
| `TERMS_VERSION_MISMATCH` | 409 | 가입 중 처리방침이 개정됨 | 본문을 다시 받아 보여 주고 재동의 |
| `EMAIL_CODE_MISMATCH` | 400 | 인증코드가 틀림 | 재입력 안내 |
| `EMAIL_CODE_EXPIRED` | 400 | 코드 만료, 또는 5회 오입력으로 무효 | 코드 다시 받기 유도 |
| `VERIFICATION_TOKEN_INVALID` | 400 | 가입·재설정 때 인증 토큰이 만료·불일치 | 이메일 인증 단계로 되돌림 |
| `EMAIL_CODE_COOLDOWN` | 429 | 재발송 쿨타임(60초) 안에 재요청 | `Retry-After`초 동안 재발송 버튼 비활성 |
| `EMAIL_CODE_DAILY_LIMIT` | 429 | 이메일·용도별 하루 5회 소진 | 내일 다시 시도 안내 |
| `TOO_MANY_REQUESTS` | 429 | 인증코드 발송 요청이 호출자별 또는 전체 한도를 넘음 | `Retry-After`초 뒤 다시 시도 안내 |

#### 회원

| 코드 | HTTP | 언제 | 프론트 처리 |
| --- | --- | --- | --- |
| `PASSWORD_MISMATCH` | 400 | 현재 비밀번호가 틀림 | 현재 비밀번호 칸에 오류 표시 |
| `ALREADY_ONBOARDED` | 409 | 이미 온보딩을 마침 | 메인 화면으로 |
| `DUPLICATE_NICKNAME` | 409 | 다른 회원이 쓰는 닉네임으로 온보딩 | 닉네임 칸에 오류를 표시하고 다시 입력 |
| `NOT_ONBOARDED` | 409 | 온보딩 전에 프로필·예약·개설 요청을 시도 | 온보딩 화면으로 |

#### 면접방·예약·평가

| 코드 | HTTP | 언제 | 프론트 처리 |
| --- | --- | --- | --- |
| `MEMBER_RESTRICTED` | 403 | 이용 제한 중인 회원이 예약·개설 요청을 시도 | 제한 안내 |
| `RESERVATION_LOCKED` | 409 | 시작 1시간 전 이후 예약·취소, 시작한 방 취소. 자유방은 운영자가 시작한 뒤 예약·취소 | 잠김 안내 |
| `ROOM_FULL` | 409 | 고른 역할의 자리가 모두 참 | 자리 없음 안내, 목록 새로고침 |
| `ALREADY_RESERVED` | 409 | 같은 방이나 시간이 겹치는 방에 이미 예약함. 자유방은 끝나지 않은 다른 자유방을 이미 예약함 | 겹침 안내 |
| `NOT_ENOUGH_TICKETS` | 409 | 면접자 예약인데 면접권 부족 | 면접권 부족 안내 |
| `PROFILE_INCOMPLETE` | 409 | 면접자 예약 전에 경험·자소서·포트폴리오가 하나도 없음 | `requiredOneOf`의 서류 등록 화면으로 |
| `QUESTION_NOT_OPEN` | 409 | 정규방 대기실이 열리기 전에 사전 질문을 저장함 | 대기실이 열린 뒤에 쓰도록 안내 |
| `QUESTION_CLOSED` | 409 | 면접이 시작된 뒤 사전 질문을 저장함 | 자동 저장을 멈추고 마감 안내 |
| `EVALUATION_CLOSED` | 409 | 평가표를 낼 수 있는 시간이 아님(면접 종료 전, 마감 후) | 마감 안내 |
| `ALREADY_EVALUATED` | 409 | 이미 평가표를 낸 면접자 | 제출 완료로 표시 |
| `RESULT_NOT_READY` | 409 | 결과가 아직 공개되지 않음 | "전원 제출 시 또는 오늘 24시에 공개" 안내 |
| `DOCUMENTS_NOT_OPEN` | 409 | 서류 열람 구간(시작 ~ 평가 마감)이 아님 | 열람 불가 안내 |
| `SERVICE_REVIEW_NOT_DUE` | 409 | 3회 전이거나 이 구간에 이미 낸 서비스 평가 | 평가 창을 닫고 응답한 구간으로 저장 |
| `ROOM_REQUEST_LIMIT_EXCEEDED` | 409 | 이번 주 개설 요청 한도(주 2회) 소진 | 초기화 시각(`resetsAt`) 안내 |
| `ROOM_REQUEST_ALREADY_OPENED` | 409 | (운영자) 이미 방이 열린 개설 요청 | 운영자 화면에서 안내 |

#### 운영자

| 코드 | HTTP | 언제 | 프론트 처리 |
| --- | --- | --- | --- |
| `ADMIN_ACTION_CONFLICT` | 409 | (운영자) 지금 상태에서 할 수 없는 작업. 이미 취소한 방, 예약자가 모자란 자유방 시작, 이미 삭제한 메시지, 부족한 면접권 등 | `detail`을 보여 주고 다시 조회 |

#### 포트폴리오

| 코드 | HTTP | 언제 | 프론트 처리 |
| --- | --- | --- | --- |
| `INVALID_FILE_TYPE` | 400 | PDF가 아님(확장자·내용) | PDF만 가능 안내 |
| `PORTFOLIO_TOO_LARGE` | 413 | 파일이 상한(기본 20MB)보다 큼 | 용량 안내 |
| `PORTFOLIO_LIMIT_REACHED` | 409 | 개수 상한(기본 2개) 도달 | 기존 파일 삭제 유도 |
| `PORTFOLIO_UPLOAD_INCOMPLETE` | 409 | 업로드 완료를 불렀는데 파일이 아직 안 올라옴 | 같은 URL로 다시 올리고 다시 호출 |

---

## 값 목록 (enum)

| 이름 | 값 |
| --- | --- |
| `ReservationRole` | `INTERVIEWEE`(면접자), `INTERVIEWER`(면접관) |
| `ReservationStatus` | `RESERVED`, `ATTENDED`, `CANCELED`, `NO_SHOW` |
| `ReservationCancelReason` | `MEMBER`(본인 취소), `ROOM_CANCELED`(방 취소) |
| `RoomStatus` | `OPEN` → `LOCKED` → `WAITING` → `IN_PROGRESS` → `FINISHED`, 취소는 `CANCELED`. [room.md](room.md#방-시간표와-상태) 참고 |
| `RoomType` | `PERSONALITY` |
| `RoomRequestStatus` | `RECEIVED`, `IN_REVIEW`, `OPENED` |
| `CareerLevel` | `UNDER_1Y`, `Y1_TO_3`, `OVER_3Y` |
| `MemberRole` | `MEMBER`, `ADMIN` |
| `MemberStatus` | `ACTIVE`, `RESTRICTED`, `WITHDRAWN` |
| `EvaluationKeyword` | 좋았던 점(`GOOD`): `SPECIFIC_EXAMPLE` 구체적인 사례, `LOGICAL_ANSWER` 논리적인 답변, `CLEAR_DELIVERY` 명확한 전달, `CONFIDENT_ATTITUDE` 자신감 있는 태도, `JOB_UNDERSTANDING` 직무 이해도<br>아쉬운 점(`IMPROVEMENT`): `TOO_LONG` 답변이 길어요, `LACKS_EVIDENCE` 근거가 부족해요, `TOO_FAST` 말이 빨라요, `LATE_CONCLUSION` 결론이 늦어요, `NONE` 없어요 |
| `EmailVerificationPurpose` | `SIGNUP`, `PASSWORD_RESET` |
| `NotificationType` | `ROOM_CANCELED`(방 취소), `RESERVATION_LOCKED`(예약 잠금), `WAITING_ROOM_SOON`(대기실 안내), `DOCUMENTS_ARRIVED`(서류 도착), `RESULT_ARRIVED`(결과 도착) |
| `RoomCancelReason` | `OPERATOR`(운영자 취소), `UNDERSTAFFED`(인원 미달) |

운영자 API만 쓰는 값은 [admin.md](admin.md#값-목록)에 있습니다.

> 키워드 코드 이름은 개발에서 붙인 값(개발 임시값)입니다. 화면 문구는 `label`이 아니라 코드 기준으로 매핑해 두는 것을 권장합니다.
