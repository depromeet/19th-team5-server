# 인증/인가 설계

담당: 노을 | 최종 갱신: 2026-12-25

## 개요

core만 토큰을 만들고(개인키 서명), realtime은 공개키로 혼자 검증한다. 브라우저는 core에서 30초짜리 일회용 티켓을 받아 realtime WebSocket에 연결한다. 방 안의 역할(면접관/면접자)은 토큰이 아니라 예약 데이터에서 gRPC로 받는다.

## 목표와 비목표

**목표**

- 발급은 core 한 곳에서만 하고, realtime은 core에 묻지 않고 혼자 검증한다. 연결이 붙은 뒤에는 core가 잠깐 멈춰도 진행 중인 면접은 영향을 받지 않는다
- 검증하는 서버(realtime)는 토큰을 위조할 수 없다. 서명 키는 core만 가진다
- 인증되지 않은 WebSocket 연결은 열지 않는다
- 같은 사람이 방마다 면접관도, 면접자도 될 수 있게 방 단위로 권한을 판단한다. 시간 조건이 붙은 권한(예: 시작 1시간 전부터 면접관만 자소서 열람)도 판단한다
- 상대 참가자에게는 닉네임만 보이고 회원 ID, 이메일, IP는 노출하지 않는다
- 토큰이 탈취돼도 피해 범위를 줄인다. 액세스 토큰은 30분, WebSocket 티켓은 30초 동안 한 번만 쓸 수 있고(검증 때 시계 여유 60초를 더 준다), 리프레시 토큰은 재사용을 감지하면 바로 막는다
- 회원가입과 비밀번호 찾기는 이메일 소유를 6자리 숫자 인증코드로 확인한 뒤에만 한다(`AUTH-02`, `AUTH-04`, `AUTH-07`). 비밀번호를 재설정하면 기존 리프레시 토큰을 모두 폐기하고 새 토큰을 발급하지 않는다
- 로그인이 처리 한계의 2배로 몰려도 다른 API는 실패 없이 p99 1초 안에 응답한다
  - 처리 한계 = 코어 수 ÷ 배포 서버에서 잰 해싱 1회 시간
  - 1초는 사용자의 생각 흐름이 끊기지 않는 응답 시간 한계다 (Jakob Nielsen, Response Times: The 3 Important Limits)
  - k6로 먼저 제한 없이 재고, 깨지면 해싱 동시 처리 제한을 넣어 전후를 비교한다 ([ADR-0013](../adr/0013-auth-limit-hashing-concurrency.md))
- Redis 없이 서버 한 대와 PostgreSQL만으로 시작한다

**비목표**

- 소셜 로그인
- 로그인 실패 시 계정 잠금 (대신 요청 제한)
- 로그아웃·정지 시 액세스 토큰 즉시 차단 (블랙리스트)
- 비회원(게스트) 토큰. 로비는 인증 없이 조회한다
- 리프레시 토큰을 기기에 묶기 (DPoP)
- 별도 인증 서버 분리, API 게이트웨이
- realtime 여러 대 운영 (티켓 재사용 방지를 메모리로 하기 때문)
- 음성 연결 인증의 세부 구현. realtime → 음성 경계는 음성 설계 문서가 맡는다

## 서버별 역할

- core (Kotlin)
  - `member`: 회원가입, 내 정보, 비밀번호 변경, 탈퇴, 계정 상태
  - `auth`: 회원가입·로그인, 이메일 인증코드, 비밀번호 재설정, 액세스 토큰 발급·재발급·로그아웃, WebSocket 티켓 발급, JWKS 공개, 요청마다 액세스 토큰 검증, 로그인 요청 제한
  - `reservation`: 예약, 방 역할 저장, realtime에 참가자 목록 제공 (gRPC)
- realtime (Go)
  - WebSocket 업그레이드 전에 티켓 검증
  - 방 안 권한 판단 (첫 `room.join`에서 받은 방 역할로)
  - v1은 음성(미디어)과 한 프로세스라 음성 시그널링도 이 인증을 그대로 쓴다
- admin (Go): 운영자 대신 두 토큰을 메모리에 들고 core를 부른다. 브라우저에는 세션 ID만 준다 ([관리자 설계](admin.md) 「세션과 토큰」)
- PostgreSQL: 회원, 리프레시 토큰(해시), 예약(방 역할)

core 안의 모듈끼리 주고받는 것:

| 보내는 쪽 → 받는 쪽 | 내용 |
| --- | --- |
| `auth` → `member` | 이메일·비밀번호 확인 → 회원 ID, 역할, 상태 |
| `member` → `auth` | 비밀번호 변경 시 리프레시 토큰 전부 폐기, 탈퇴 시 토큰 행 삭제 ([회원 설계](member.md)) |
| `reservation` → `member` | 예약 시 이용 제한 여부, 면접권 확인 |
| realtime → `reservation` | gRPC `GetInterview` |

## 흐름

### 따르는 표준

| 표준 | 무엇을 따르나 | 어디에 |
| --- | --- | --- |
| RFC 7519 (JWT) | 토큰 형식과 기본 클레임(`iss`, `sub`, `aud`, `exp`, `iat`, `jti`) | 액세스 토큰, 티켓 |
| RFC 7515 (JWS), RFC 7518 (JWA) | 서명 방식. `RS256`, RSA 키 2048비트 이상 | 액세스 토큰, 티켓 |
| RFC 7517 (JWK) | 공개키 목록 형식 | `/.well-known/jwks.json` |
| RFC 9068 | 액세스 토큰 모양(`typ: at+jwt`, `client_id`)과 검증 순서 | 액세스 토큰 |
| RFC 8725 (JWT 보안 권고) | `alg` 서버 고정, `typ`으로 토큰 종류 구분, `jku`·`x5u` 무시 | 액세스 토큰, 티켓 |
| RFC 9700 (OAuth 보안 권고) | 리프레시 토큰을 쓸 때마다 교체하고 재사용을 감지 | 리프레시 토큰 |
| RFC 6750 (Bearer) | `Authorization: Bearer`, 실패 시 `WWW-Authenticate` | 액세스 토큰 |

- OAuth 흐름(인가 코드 등)은 쓰지 않고 형식과 보안 규칙만 빌린다
- WebSocket 티켓의 `typ: ws-ticket+jwt`는 표준에 없는 우리 타입이다. RFC 8725가 권하는 대로 `typ`을 따로 둬서 액세스 토큰과 섞이지 않게 했다
- 리프레시 토큰은 JWT가 아니다. 10초 유예는 표준에 없는 우리 규칙이다 ([ADR-0004](../adr/0004-auth-opaque-refresh-token.md))

### 토큰 세 가지

| | 액세스 토큰 | WebSocket 티켓 | 리프레시 토큰 |
| --- | --- | --- | --- |
| 형식 | JWT (RS256) | JWT (RS256) | 랜덤 32바이트 |
| `typ` | `at+jwt` | `ws-ticket+jwt` | - |
| 받는 곳 (`aud`) | core | realtime | core (`/api/v1/auth`) |
| 수명 | 30분 (시계 여유 포함 최대 31분) | 30초, 한 번만 (시계 여유 포함 최대 90초) | 14일 |
| 브라우저 보관 | JS 메모리 | 받자마자 연결에 사용 | HttpOnly 쿠키 |
| 서버 보관 | 없음 | realtime이 쓴 `jti`를 만료 + 시계 여유까지 기억 | DB에 SHA-256 해시 |

```json
// 액세스 토큰
헤더  { "alg": "RS256", "typ": "at+jwt", "kid": "2026-11-key1" }
내용  {
  "iss": "https://api.도메인",
  "aud": ["https://api.도메인"],
  "sub": "123",
  "client_id": "web",
  "roles": ["MEMBER"],
  "iat": 1763450000,
  "exp": 1763451800,
  "jti": "uuid"
}

// WebSocket 티켓
헤더  { "alg": "RS256", "typ": "ws-ticket+jwt", "kid": "2026-11-key1" }
내용  {
  "iss": "https://api.도메인",
  "aud": ["wss://rt.도메인"],
  "sub": "123",
  "iat": 1763450000,
  "exp": 1763450030,
  "jti": "uuid"
}
```

- 이메일·이름 같은 개인정보는 넣지 않는다 (JWT는 서명만 하고 암호화하지 않는다)
- `typ`와 `aud`가 달라서 티켓을 액세스 토큰으로 쓸 수 없고, 반대도 안 된다
- `scope`는 쓰지 않는다

### 로그인

```
브라우저 → core: POST /api/v1/auth/login (이메일, 비밀번호)
core: 요청 제한 확인 (계정별 엄격, IP별 느슨) → 넘으면 429
core: 비밀번호 비교 (없는 이메일도 더미 해시와 비교해 응답 시간을 맞춘다)
core: 리프레시 토큰 생성 (새 family_id) → DB에 해시 저장
core → 브라우저: 액세스 토큰(본문) + 리프레시 토큰(쿠키)
```

- 액세스 토큰은 JS 메모리에만 둔다. localStorage·sessionStorage에 저장하지 않는다
- 리프레시 쿠키: `HttpOnly`, `Secure`, `SameSite=Strict`, `Path=/api/v1/auth`

### 토큰 검증 (core, realtime 공통)

1. 공개키는 정해진 곳에서만 가져온다. core는 메모리에 있는 자기 공개키를, realtime은 `GET /.well-known/jwks.json`에서 받은 키를 쓴다. 토큰 헤더의 `jku`, `x5u`는 무시한다
2. 헤더 `kid`로 그 키 목록에서 공개키를 고른다. 목록에 없으면 거절한다
3. 아래 순서로 확인한다 (RFC 9068 4장 순서)

| 순서 | 항목 | 규칙 |
| --- | --- | --- |
| 1 | `typ` | core는 `at+jwt`, realtime은 `ws-ticket+jwt`만 받는다 |
| 2 | `iss` | core 주소와 정확히 같아야 함 |
| 3 | `aud` | 자기 서버 값이 들어 있어야 함 |
| 4 | 서명 | `alg`는 서버에서 RS256으로 고정. `none`, HS256 거절 |
| 5 | `exp` | 시계 차이 여유 최대 60초 (RFC 7519 4.1.4. Spring 기본값 60초, golang-jwt는 `WithLeeway`로 설정) |

- core는 자기 JWKS를 HTTP로 다시 읽지 않고 메모리의 공개키로 검증한다
- Spring Security 7.2는 `JwtValidators.createAtJwtValidator()`로 RFC 9068 검증(`typ: at+jwt`, `iss`, `aud`, `client_id`, `exp`)을 한 번에 건다. Spring 6.x(ADR-0003 실험 당시)처럼 `DefaultJOSEObjectTypeVerifier`를 따로 설정하지 않아도 된다
- golang-jwt는 `typ` 검사 옵션이 없어서 `token.Header["typ"]`를 직접 확인한다

**JWKS 캐시 (realtime)**

| 규칙 | 값 |
| --- | --- |
| 주기 갱신 | 5분마다 다시 받는다 (JWKS에서 빠진 키를 메모리에서도 지우려고) |
| 모르는 `kid` | 한 번 다시 받고, 그래도 없으면 거절 |
| 다시 받기 제한 | 1분에 한 번까지 |

- core는 JWKS 응답에 `Cache-Control: max-age=300`을 붙인다

### 재발급

```
브라우저 → core: POST /api/v1/auth/reissue (리프레시 쿠키)
[트랜잭션]
core: 쿠키 값 → SHA-256 → DB 조회 (SELECT ... FOR UPDATE)
  ├ 없음                                       → 401 REFRESH_TOKEN_INVALID
  ├ 폐기됨, 사유 ROTATED, 폐기 10초 이내        → 409 REFRESH_IN_PROGRESS (새 토큰은 주지 않는다)
  ├ 폐기됨, 그 밖 (만료됐어도)                  → 같은 family_id 전부 폐기(REUSE_DETECTED) → 401
  ├ 만료 (폐기 안 된 것)                        → 401 REFRESH_TOKEN_INVALID
  └ 정상 → 옛 토큰 폐기(ROTATED), 같은 family_id로 새 토큰 저장 → 새 액세스 토큰 + 새 쿠키
```

- 폐기 여부를 만료보다 먼저 본다. 폐기된 옛 토큰이 오면 만료됐더라도 탈취 신호이므로 재사용 감지로 보낸다
- 폐기된 토큰은 같은 `family_id`의 마지막 토큰이 만료될 때까지 지우지 않는다. 지우면 "없음"으로 빠져 재사용을 감지하지 못한다. 마지막 토큰까지 만료되면 막을 토큰이 없으므로 묶음째 지운다
- `revoke_reason`: `ROTATED`, `LOGOUT`, `REUSE_DETECTED`, `PASSWORD_CHANGED`. 10초 유예는 `ROTATED`에만 준다. `WITHDRAWN`은 V1 제약에 남아 있지만 쓰지 않는다. 탈퇴는 토큰 행을 지운다 ([ADR-0024](../adr/0024-member-erase-personal-data-on-withdrawal.md))
- 재사용 감지 때 family 폐기는 같은 트랜잭션에서 하고, 예외 대신 "재사용 감지됨" 결과를 돌려줘 커밋한다. 401은 커밋이 끝난 뒤 던진다. 트랜잭션 안에서 예외를 던지면 폐기도 롤백되고, 별도 트랜잭션(`REQUIRES_NEW`)은 요청마다 DB 연결을 2개 잡아 풀을 바닥낸다 ([ADR-0004](../adr/0004-auth-opaque-refresh-token.md)). 폐기 쿼리는 살아 있는 토큰(`revoked_at IS NULL`)만 고친다
- 브라우저는 `navigator.locks`로 한 번에 한 탭만 재발급한다. 409를 받은 탭은 잠깐 뒤 1회 재시도한다. 먼저 재발급한 탭의 응답이 도착해 새 쿠키가 실려 있으면 성공하고, 그래도 실패하면 로그인 화면으로 보낸다
- 재발급 응답이 네트워크에서 사라지면 브라우저는 옛 토큰만 가지고 있어 결국 로그아웃된다. 같은 요청에 새 토큰을 다시 주면 탈취자도 받을 수 있으므로 감수한다. 409 재시도 실패나 이런 로그아웃이 실제로 자주 보이면 재시도 규칙을 고친다
- 관리자 서버([관리자 설계](admin.md))는 core가 액세스 토큰을 401로 거절하면 재발급하고 한 번 다시 부른다
  - 세션마다 한 번에 하나만 재발급하고, 기다리던 요청은 바뀐 토큰을 쓴다. 브라우저가 연결을 끊어도 재발급은 끝까지 한다
  - 409도 401처럼 세션을 끝낸다. 토큰을 관리자 서버만 쓰므로 409는 새 토큰을 잃었다는 뜻이다. 5xx이거나 연결되지 않으면 세션을 유지한다
- 새 리프레시 토큰은 옛 토큰의 만료 시각을 그대로 받는다. 묶음 전체가 로그인 + 14일에 끝나고, 그 뒤에는 다시 로그인한다 (NIST AAL1 재인증 상한, [ADR-0004](../adr/0004-auth-opaque-refresh-token.md))
- 비밀번호 변경 시 그 회원의 리프레시 토큰을 전부 폐기(`PASSWORD_CHANGED`)하고, 탈퇴 시 토큰과 묶음 행을 지운다
- 알려진 한계: 비밀번호 변경과 다른 기기의 재발급이 몇 밀리초 안에 겹치면 재발급이 막 저장한 토큰이 폐기에서 빠져 살아남을 수 있다. 막지 않기로 했다 ([회원 설계](member.md) 「알려진 한계: 재발급과 동시에 올 때」)
- 알려진 위험: 재사용 감지와 같은 묶음의 재발급이 동시에 일어나면 그 순간 새로 저장된 토큰이 묶음 폐기에서 빠질 수 있다. 실험으로 확인한 뒤 묶음 단위 잠금으로 바꾼다 ([ADR-0004](../adr/0004-auth-opaque-refresh-token.md))

### 로그아웃

- 리프레시 토큰만 폐기(`LOGOUT`)하고 쿠키를 지운다. 액세스 토큰은 만료(30분, 시계 여유 포함 최대 31분)까지 유효하다
- 이미 로그아웃된 상태여도 204

### WebSocket 연결 (티켓)

```
1. 브라우저 → core: POST /api/v1/auth/ws-ticket (Authorization: Bearer 액세스 토큰)
2. core → 브라우저: 30초짜리 일회용 티켓
3. 브라우저 → realtime: /ws?ticket=티켓
4. realtime: 업그레이드 전에 "토큰 검증" 규칙으로 티켓 확인 + jti가 처음 쓰이는지 확인 (exp + 60초까지 메모리에 기억) + realtime이 켜진 뒤 발급된 티켓인지 확인 (iat ≥ 켜진 시각. 재시작으로 jti 기록이 사라져도 옛 티켓을 못 쓰게)
   ├ 성공 → 101 업그레이드, 연결 시작
   └ 실패 → HTTP 401로 거절 (브라우저 onclose에는 1006만 보인다)
```

- 연결이 붙은 뒤에는 티켓이나 액세스 토큰이 만료돼도 연결을 유지한다
- 브라우저 재연결 규칙
  - 열리기 전에 1006으로 끊기면 티켓을 새로 받아 다시 연결한다. 간격은 1초, 2초, 4초처럼 늘리고 무작위 지연(jitter)을 더하며 최대 횟수를 둔다
  - 티켓 발급이 401이면 액세스 토큰을 재발급하고, 그것도 실패하면 로그인 화면으로 보낸다
- 연결 후 오류는 종료 코드로 알린다 (realtime과 최종 확인)

| 코드 | 언제 |
| --- | --- |
| `4003 FORBIDDEN` | 참가자 목록에 없는 사람이 방에 들어오려 할 때 |

인증과 관계없는 종료 코드는 [면접방 설계](room.md) "API"에 있다.

- 강퇴 기능은 없다. 면접 중 탈퇴하면 이미 붙은 연결은 면접이 끝날 때까지 두고 감수한다. 리프레시 토큰이 전부 폐기돼 새 티켓을 받을 수 없으므로, 끊기면 다시 들어오지 못한다
- 토큰 관련 종료 코드는 두지 않는다. 티켓 검증 실패는 업그레이드 전 HTTP 401로 끝나고, 연결 후에는 토큰이 만료돼도 끊지 않는다
- 티켓이 URL에 실리므로 realtime 접근 로그에는 쿼리 문자열을 남기지 않는다
- 인증된 연결에만 음성 시그널링(`voice.*`)과 TURN 임시 자격 증명을 허용한다

### 방 역할 받아오기 (gRPC)

```
1. 예약할 때 역할(면접관/면접자)이 reservation에 저장된다
2. 메모리에 없는 방에 첫 `room.join` → realtime → core: GetInterview("interviews/{interview_id}") + 서비스 토큰(메타데이터)
3. core: 서비스 토큰 확인 → 방이 지금 조회할 수 있는 시간인지 확인 → 참가자 목록
4. realtime: 메모리에 보관하고 방이 지워질 때까지 방 안 권한 판단에 쓴다
```

| 상황 | gRPC 상태 |
| --- | --- |
| 서비스 토큰 없음·틀림 | `UNAUTHENTICATED` |
| 취소된 방 | `FAILED_PRECONDITION` |

- 서비스 토큰은 32바이트 랜덤 값. core는 일정 시간 비교(`MessageDigest.isEqual`)로 확인하고, 교체 중에는 새 토큰과 옛 토큰 두 개를 받는다
- 화면·채팅·음성 메시지에는 회원 ID 대신 realtime이 입장 시 부여하는 방 참가자 ID(예: `p7`)를 쓴다
- 호출 방향은 realtime → core 한쪽만이다

### 서명 키

| 단계 | 방법 |
| --- | --- |
| 생성 | 담당자가 `openssl`로 RSA 2048비트 생성. 개발 키와 운영 키는 따로 |
| 보관 | Secrets Manager. 레포·이미지·환경 변수 값·Notion·Discord에는 두지 않는다 |
| 사용 | core가 켜질 때 IAM 권한으로 받아 메모리에만 둔다. 디스크에 파일을 만들지 않는다 |
| 교체 | 6개월마다 수동. 올리기(새 공개키를 JWKS에 추가, 서명은 옛 키) → 10분 이상 기다리기 → 바꾸기(새 키로 서명) → 31분 뒤 치우기(옛 키 삭제). 단계마다 core 재시작 |
| 유출 | 기다리지 않는다. 새 키 하나로 바꿔 core 재시작 → realtime 재시작 (메모리의 옛 키를 버리려고) |

- Secrets Manager에는 키 목록과 서명에 쓸 `signing_kid`를 둔다. core는 목록의 공개키를 모두 JWKS와 자기 메모리에 올리고 `signing_kid` 키로만 서명한다
- 왜 6개월인지, 왜 먼저 올리고 기다리는지는 [ADR-0010](../adr/0010-auth-signing-key-in-secrets-manager.md)

- 키가 바뀌어도 리프레시 토큰은 서명 키와 무관해서, 사용자는 재로그인 없이 재발급만 받으면 된다
- JWKS 응답에는 `n`, `e`만 있고 개인키 값(`d`, `p`, `q`)은 없어야 한다 (테스트로 확인)

### 이메일 인증

회원가입(`AUTH-02`)과 비밀번호 찾기(`AUTH-07`)가 같은 인증코드(`AUTH-04`)를 쓴다. 코드 확인이 끝나면 일회용 **검증 토큰**을 주고, `signup`과 `password-reset`이 그 토큰을 받는다. 인증 상태는 DB 한 곳에만 있다.

```
브라우저 → core: POST /api/v1/auth/email-verifications (email, purpose)
core: 쿨타임·일일 한도 확인 → 6자리 코드 생성, 해시 저장, 메일 발송 → 204
브라우저 → core: POST /api/v1/auth/email-verifications/confirm (email, purpose, code)
core: 만료·오입력 횟수 확인 → 일치하면 검증 토큰 발급 (이메일·용도에 묶인 일회용)
브라우저 → core: POST /api/v1/auth/signup (email, password, verificationToken)
          또는 POST /api/v1/auth/password-reset (verificationToken, newPassword)
core: 토큰 확인 → 가입 또는 재설정과 같은 트랜잭션에서 토큰 소비
```

**API** (모두 인증 없음, `PUBLIC`)

| Method | URL | 요청 | 성공 |
| --- | --- | --- | --- |
| POST | `/api/v1/auth/email-verifications` | `{ "email", "purpose" }` | 204 |
| POST | `/api/v1/auth/email-verifications/confirm` | `{ "email", "purpose", "code" }` | 200 `{ "verificationToken", "expiresIn" }` |
| POST | `/api/v1/auth/signup` | `{ "email", "password", "verificationToken", "privacyConsent": { "agreed", "version" } }` | 201 + 리프레시 쿠키 + 토큰 응답 |
| POST | `/api/v1/auth/password-reset` | `{ "verificationToken", "newPassword" }` | 204 + 리프레시 쿠키 삭제 |

- `purpose`: `SIGNUP` 또는 `PASSWORD_RESET`. 같은 이메일이라도 용도가 다르면 코드, 쿨타임, 일일 한도를 따로 센다
- `email`: 가입(`AUTH-03`)과 같은 규칙(최대 254자, ASCII, 소문자로 저장). `code`는 숫자 6자리
- `signup`의 `email`은 검증 토큰에 묶인 이메일과 같아야 한다. 개인정보 수집·이용 동의(`privacyConsent`)는 아래 「가입 동의」를 따른다
- `password-reset`은 이메일을 요청에 받지 않고 토큰에서 읽는다. 새 비밀번호는 `AUTH-05` 규칙이다. 성공하면 그 회원의 리프레시 토큰을 모두 폐기하고(`RevokeReason.PASSWORD_CHANGED`) 새 토큰은 발급하지 않으며, 현재 브라우저의 리프레시 쿠키를 지운다. 이미 발급된 액세스 토큰은 만료(최대 30분)까지 유효하다

**규칙** (`AUTH-04`)

| 항목 | 값 |
| --- | --- |
| 코드 | 6자리 숫자 (`SecureRandom`). DB에는 서버 비밀값을 쓴 HMAC-SHA256 해시만 저장한다 (6자리는 단순 해시로는 바로 역산된다) |
| 유효 시간 | 5분 |
| 재발송 쿨타임 | 60초. 쿨타임 안에 다시 요청하면 `429 EMAIL_CODE_COOLDOWN` + `Retry-After` |
| 일일 발송 한도 | 이메일·용도별 하루 5회(KST 날짜 기준). 넘으면 `429 EMAIL_CODE_DAILY_LIMIT` |
| 오입력 | 코드마다 5회까지. 5회를 넘으면 그 코드는 무효가 되고 다시 발송해야 한다 |
| 재발송 | 새 코드를 만들고 이전 코드는 무효로 한다. 오입력 횟수는 0으로 돌아가고 일일 한도에는 포함된다 |
| 검증 토큰 | 이메일·용도에 묶인 일회용 랜덤 문자열. DB에는 해시만 저장한다. 유효 10분 (개발 임시값, 정책에 없음) |

- 위 쿨타임과 일일 한도는 이메일 기준이다. 주소를 바꿔 가며 부르는 것은 아래 발송 요청 제한이 막는다([ADR-0066](../adr/0066-auth-limit-email-code-sends-by-caller-and-total.md)). 넘으면 `429 TOO_MANY_REQUESTS` + `Retry-After`다

| 기준 | 한도 (개발 임시값, 정책에 없음) | 세는 대상 | 설정 (`auth.email.send-limit.*`) |
| --- | --- | --- | --- |
| 호출자 IP별 | 10분 20회, 하루 60회 | 형식 검증을 통과한 모든 발송 요청 | `caller-burst`, `caller-burst-window`, `caller-daily` |
| 전체 | 1시간 100회, 하루 500회 | 쿨타임·일일 한도까지 통과한 요청(메일이 나가지 않는 요청 포함) | `global-hourly`, `global-daily` |

- 만료된 코드와 토큰 행은 주기적으로 지운다 (`global/schedule` 스케줄러)
- 검증 토큰을 쓰는 이유와 코드·토큰을 해시로 저장하는 이유는 [ADR-0056](../adr/0056-auth-pass-email-verification-by-token.md), 계정 존재 여부를 다루는 방식은 [ADR-0068](../adr/0068-auth-tell-duplicate-email-when-sending-signup-code.md)에 있다

**비밀번호 재설정은 계정 존재 여부를 드러내지 않고, 회원가입은 알려 준다.** `SIGNUP` 발송은 이미 가입된 이메일이면 `409 DUPLICATE_EMAIL`이고 코드 기록도 메일도 남기지 않는다. `PASSWORD_RESET` 발송은 그 이메일이 가입돼 있든 아니든 같은 204를 준다. 가입되지 않은 이메일이면 메일만 보내지 않고 코드 기록은 똑같이 남긴다. 메일 발송은 응답과 분리해서 하므로 응답 시간으로도 구분되지 않는다. 그래서 쿨타임, 일일 한도, 오입력 횟수가 모두 같게 보인다.
- `SIGNUP` 검증을 마친 뒤에 같은 이메일이 가입됐다면 `signup`도 `409 DUPLICATE_EMAIL`이다
- `PASSWORD_RESET`은 가입되지 않은 이메일의 토큰이어도 비밀번호를 바꾸지 않고 같은 204를 준다

**에러** (Problem JSON + `code`)

| 상태 | 코드 | 언제 |
| --- | --- | --- |
| 400 | `INVALID_REQUEST` | 이메일 형식·길이, `purpose`, 코드 6자리 위반 |
| 400 | `EMAIL_CODE_MISMATCH` | 코드가 틀림 |
| 400 | `EMAIL_CODE_EXPIRED` | 5분이 지났거나 오입력 5회 초과로 무효가 됨, 또는 발송한 적 없음. 다시 발송해야 한다 |
| 400 | `VERIFICATION_TOKEN_INVALID` | 토큰이 없음·만료·이미 사용됨, 이메일 또는 용도가 다름 |
| 400 | `INVALID_PASSWORD_FORMAT` | 비밀번호 규칙 위반 (`signup`, `password-reset`) |
| 409 | `DUPLICATE_EMAIL` | `SIGNUP` 발송이나 `signup`에서 이미 가입된 이메일 |
| 409 | `TERMS_VERSION_MISMATCH` | `signup`의 `privacyConsent.version`이 지금 시행 중인 처리방침 버전이 아님 |
| 429 | `EMAIL_CODE_COOLDOWN` | 재발송 쿨타임 60초 안 (`Retry-After`) |
| 429 | `EMAIL_CODE_DAILY_LIMIT` | 일일 발송 5회 초과 |
| 429 | `TOO_MANY_REQUESTS` | 호출자별 또는 전체 발송 요청 한도 초과 (`Retry-After`) |

**메일 발송**: SMTP 호스트가 설정돼 있으면 Amazon SES에 SMTP(587, STARTTLS)로 보내고, 없으면 보내지 않는다([ADR-0062](../adr/0062-auth-send-verification-email-with-ses-smtp.md)). 가입용과 재설정용의 일반 텍스트 메일이며, 예약된 시험용 도메인(`.test`, `example.com`)에는 보내지 않는다. 타임아웃은 연결 5초, 읽기·쓰기 10초다. 발송 실패와 대기열(100개) 초과는 주소를 가린 로그만 남기고 재시도하지 않으며, 응답은 204다. 반송과 스팸 신고는 SES 계정 수준 차단 목록이 처리한다.

`local`이 아닌 프로필의 core는 SMTP 호스트와 고정 코드 중 정확히 하나가 있어야 켜진다. SMTP 호스트가 있으면 계정, 비밀번호, 보내는 주소도 있어야 한다.

**개발 서버**: SMTP를 켜기 전에는 `AUTH_EMAIL_FIXED_CODE`(예: `111111`)를 켜서 코드를 항상 그 값으로 만들고 메일은 보내지 않는다. 쿨타임, 만료, 한도, 오입력 규칙은 그대로 적용된다. 이 값이 있으면서 프로필이 `local`, `dev`가 아니면 core가 기동을 거부한다. 개발 서버에서는 이메일만 알면 그 계정의 비밀번호를 재설정할 수 있으므로, 실사용자 데이터를 넣기 전에 끈다.

### 비밀번호와 요청 제한

- 해시 앞에 알고리즘 이름표를 붙인다: `{bcrypt}$2a$10$...` (Spring `DelegatingPasswordEncoder`)
  - 옛 알고리즘 회원은 로그인 성공 때 새 알고리즘으로 다시 저장한다. 검증에 쓴 해시가 그대로일 때만 바꿔서, 그 사이 바뀐 비밀번호를 덮어쓰지 않는다
- 알고리즘(BCrypt cost 10 / Argon2id 19MiB·2회·병렬 1)은 배포 서버에서 측정해 정한다
  - BCrypt를 고르면 비밀번호 최대 길이를 바이트로도 검사한다 (72바이트 제한, 한글은 24자에서 넘는다)
- 해싱 동시 처리 제한은 v1에 넣지 않는다. 로그인이 몰릴 때 다른 API가 느려지는지 먼저 재고, 깨지면 동시 N개 제한(넘치면 `503 SERVICE_BUSY` + `Retry-After: 1`)을 넣는다. 프론트는 503 + `Retry-After`를 처음부터 처리해 둔다
- 로그인·회원가입 요청 제한은 core가 직접 한다. 넘으면 `429 TOO_MANY_REQUESTS`

| 기준 | 목적 | 한도 |
| --- | --- | --- |
| 계정(이메일)별 실패 횟수 | 한 계정 비밀번호 대입 | 엄격. 넘으면 점점 늘어나는 지연 |
| IP별 요청 수 | 한 곳에서 여러 계정 대입 | 느슨하게 (공유 IP 때문) |

- 호출자 IP는 `ClientIpResolver`로 정한다. FE 프록시가 보낸 비밀 헤더가 맞으면 `x-real-ip`, 아니면 Caddy가 넣은 `X-Forwarded-For`(직접 연결한 상대가 사설 주소일 때만), 그 밖에는 remote address다. IPv6는 /64 단위로 센다([ADR-0066](../adr/0066-auth-limit-email-code-sends-by-caller-and-total.md))
- 한도 값은 구현 때 정한다

### 가입 동의 (개인정보 처리방침)

가입에는 개인정보 수집·이용 동의 1종이 필수다. 선택 동의는 없다 ([`AUTH-02`](../policy.md)).

- 처리방침 본문은 DB가 아니라 repo의 `terms/privacy/<버전>.md`에 둔다
  - 버전은 시행일(`2026-12-19`)이다. 내용이 실질적으로 바뀔 때만 새 파일을 추가하고, 옛 파일은 지우지 않는다. 오타 수정은 버전을 올리지 않는다
  - 현재 버전은 설정 `terms.privacy.current` 한 곳에서 정한다
- 가입 화면의 `보기`는 본문을 서버에서 받아 온다. 프론트에 본문을 복사해 두지 않아 프론트와 서버의 버전이 따로 놀지 않는다
  - `GET /api/v1/terms/privacy` (인증 없음) → `{ "version": "2026-12-19", "content": "마크다운 본문" }`
- signup 요청에 `privacyConsent: { "agreed": true, "version": "2026-12-19" }`을 담는다
  - `agreed`가 `true`가 아니거나 `privacyConsent`가 없으면 `400 INVALID_REQUEST`
  - `version`이 현재 버전과 다르면 `409 TERMS_VERSION_MISMATCH`. 가입 화면을 열어 둔 사이 처리방침이 개정된 경우로, 프론트는 본문을 다시 받아 재동의를 받는다. 사용자가 본 글과 기록되는 버전이 어긋나지 않게 하려는 검사다
- 가입 트랜잭션 안에서 동의를 저장한다. 가입이 롤백되면 동의 행도 남지 않는다

`member_term_agreement`

| 컬럼 | 값 | 비고 |
| --- | --- | --- |
| `member_id` | 회원 ID | |
| `term_type` | `PRIVACY` | 약관이 늘어도 컬럼 변경 없이 값만 추가한다 |
| `term_version` | `2026-12-19` | 파일명과 같은 값 |
| `agreed_at` | 동의 시각 | 서버가 가입 처리 시각으로 기록한다 |

- `(member_id, term_type, term_version)`은 유일하다. 더블 클릭이나 재시도로 같은 행이 두 번 생기지 않는다
- 개정 후 재동의는 기존 행을 고치지 않고 새 행을 추가한다. 재동의 대상은 현재 버전 행이 없는 회원이다
- IP와 User-Agent는 저장하지 않는다. 개인정보를 더 받게 되기 때문이다
- 탈퇴 시 동의 기록을 삭제할지 보관할지는 미정이다 (정책 미확정 항목 `AUTH-02`)

## 권한 모델

| 층 | 저장 | 값 | 누가 판단 |
| --- | --- | --- | --- |
| 계정 역할 | `member`, JWT `roles` | `MEMBER`, `ADMIN` | core (액세스 토큰으로) |
| 계정 상태 | `member.status` | `ACTIVE`, `RESTRICTED`(노쇼 2회), `WITHDRAWN` | core (예약할 때) |
| 방 역할 | `reservation.role` | `INTERVIEWER`, `INTERVIEWEE` | realtime (방 안), core (방 밖) |

- 권한 표, 판단 근거, 검사 위치는 [권한(인가) 설계](authz.md)에 둔다
- 판단은 표 하나를 따르는 판단 함수 하나로 한다 ([ADR-0032](../adr/0032-authz-check-permission-in-one-place.md))

## API

**REST** (core)

이메일 인증코드·비밀번호 재설정·회원가입의 요청·응답과 에러 코드는 위 「이메일 인증」에 적는다. 나머지 API의 요청·응답 형식, 쿠키, 에러 코드는 [인증/인가 API 명세](https://app.notion.com/p/depromeet/API-42145b4338b380529a21fd05b742576b?source=copy_link)에서만 관리한다. 에러는 Problem JSON(RFC 9457) + `code`(UPPER_SNAKE)이고, 액세스 토큰 검증 실패 401에는 `WWW-Authenticate: Bearer error="invalid_token"`을 붙인다.

| Method | URL | 설명 |
| --- | --- | --- |
| POST | `/api/v1/auth/email-verifications` | 이메일 인증코드 발송 |
| POST | `/api/v1/auth/email-verifications/confirm` | 이메일 인증코드 확인 (검증 토큰 발급) |
| POST | `/api/v1/auth/signup` | 회원가입 (검증 토큰과 개인정보 수집·이용 동의 필요, 가입 직후 로그인 상태) |
| POST | `/api/v1/auth/password-reset` | 비밀번호 재설정 (검증 토큰 필요) |
| GET | `/api/v1/terms/privacy` | 개인정보 처리방침 본문과 현재 버전 (인증 없음) |
| POST | `/api/v1/auth/login` | 로그인 |
| POST | `/api/v1/auth/reissue` | 액세스 토큰 재발급 |
| POST | `/api/v1/auth/logout` | 로그아웃 |
| POST | `/api/v1/auth/ws-ticket` | WebSocket 티켓 발급 |
| GET | `/.well-known/jwks.json` | 공개키 목록 (realtime이 호출) |

**gRPC** (realtime → core)

- `GetInterview`: [`proto/`](../../proto/)

**WebSocket** (브라우저 → realtime)

- 연결: `/ws?ticket=티켓`
- 연결 후 오류 종료 코드: `4003 FORBIDDEN`. 나머지는 [면접방 설계](room.md) "API"

## 관련 결정

- [ADR-0001: 인증에 JWT를 쓰고 각 서버가 직접 검증한다](../adr/0001-auth-use-jwt.md)
- [ADR-0002: 토큰은 RS256으로 서명한다](../adr/0002-auth-sign-with-rs256.md)
- [ADR-0003: 토큰 형식과 검증 규칙은 RFC 9068과 RFC 8725를 따른다](../adr/0003-auth-follow-rfc9068.md)
- [ADR-0004: 리프레시 토큰은 DB에 저장하는 랜덤 문자열로 만들고 쓸 때마다 교체한다](../adr/0004-auth-opaque-refresh-token.md)
- [ADR-0005: 로그아웃은 리프레시 토큰만 폐기한다](../adr/0005-auth-logout-without-blacklist.md)
- [ADR-0006: 방 역할은 토큰에 넣지 않고 예약 데이터에서 받는다](../adr/0006-auth-room-role-from-reservation.md)
- [ADR-0007: WebSocket은 일회용 티켓으로 인증한다](../adr/0007-auth-websocket-ticket.md)
- [ADR-0008: 게스트 토큰을 발급하지 않고 로비는 공개 조회로 연다](../adr/0008-auth-remove-guest-token.md)
- [ADR-0009: realtime → core gRPC는 공유 랜덤 토큰으로 인증한다](../adr/0009-auth-grpc-shared-token.md)
- [ADR-0010: 서명 키는 Secrets Manager에 두고 메모리에만 올린다](../adr/0010-auth-signing-key-in-secrets-manager.md)
- [ADR-0011: 게이트웨이 없이 core가 직접 요청 제한을 한다](../adr/0011-auth-no-gateway.md)
- [ADR-0012: 비밀번호 해시 앞에 알고리즘 이름표를 붙인다](../adr/0012-auth-prefix-password-hash.md)
- [ADR-0013: 비밀번호 해싱 동시 처리 제한은 측정한 뒤 넣는다](../adr/0013-auth-limit-hashing-concurrency.md)
- [ADR-0032: 권한은 표 하나를 따르는 판단 함수 하나로 확인한다](../adr/0032-authz-check-permission-in-one-place.md)
- [ADR-0056: 이메일 인증 결과는 일회용 검증 토큰으로 넘기고 코드와 토큰은 해시로 저장한다](../adr/0056-auth-pass-email-verification-by-token.md)
- [ADR-0068: 회원가입 인증코드 발송은 이미 가입된 이메일임을 알려 준다](../adr/0068-auth-tell-duplicate-email-when-sending-signup-code.md)
- [ADR-0062: 인증코드 메일은 Amazon SES에 SMTP로 보낸다](../adr/0062-auth-send-verification-email-with-ses-smtp.md)
- [ADR-0066: 인증코드 발송은 호출자별 한도와 전체 한도로 제한하고, 호출자 IP는 비밀 헤더로 확인한다](../adr/0066-auth-limit-email-code-sends-by-caller-and-total.md)
