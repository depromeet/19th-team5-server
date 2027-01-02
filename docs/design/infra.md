# 인프라 설계

담당: younghun | 최종 갱신: 2026-12-25

## 개요

로컬 통합 실행 환경(`compose.yaml`)과 팀이 함께 쓰는 공용 개발 서버의 컨테이너 구성, 네트워크·포트 분리, TLS 종단, 환경 변수, 백엔드 전체 스택 E2E 실행 구조를 정의한다. 서버를 세우고 배포하는 절차는 루트 [`DEPLOY.md`](../../DEPLOY.md)에 둔다.

## 목표와 비목표

**목표**

- 팀원 누구나 JDK나 Go를 설치하지 않고 `docker compose up` 한 번으로 `postgres`, `seaweedfs`(로컬 S3), `core`, `realtime`, `admin` 전체 백엔드 스택을 같은 환경에서 띄운다.
- 단일 머신 로컬 개발(`127.0.0.1`)과 같은 와이파이 LAN·임시 VM 다중 노트북 시연(`0.0.0.0` + 외부 IP)을 같은 `compose.yaml`과 환경 변수만으로 전환한다.
- 같은 `compose.yaml`을 클라우드 VM 한 대에 띄워, FE 배포본(HTTPS)과 팀원이 함께 쓰는 공용 개발 서버를 둔다.
- 실행 중인 전체 스택을 블랙박스로 검증하는 E2E 테스트 구조를 제공한다.

**비목표**

- 운영 서버, 비밀키 저장소(Secrets Manager) 구성, 공용 개발 서버의 자동 배포·백업·재부팅 복구.
- CI 환경에서의 Docker Compose 자동 실행.
- `services/core/compose.yaml` 대체(Spring Boot `./gradlew bootRun` 자동 PostgreSQL·SeaweedFS 기동 용도로 유지한다).

## 컨테이너 구성

```mermaid
flowchart LR
    client["클라이언트 / 브라우저"]
    subgraph compose["Docker Compose 네트워크"]
        core["core (:8080, gRPC :9090)"]
        rt["realtime (:8081, UDP/TCP :50000)"]
        pg["postgres (:5432)"]
        s3["seaweedfs (:8333, S3)"]
        admin["admin (:8082)"]
    end
    operator["운영자 브라우저"]

    client -- "HTTP :8080" --> core
    client -- "WebSocket :8081" --> rt
    client -- "WebRTC UDP/TCP :50000" --> rt
    core -- "JDBC postgres:5432" --> pg
    core -- "S3 seaweedfs:8333 (HeadObject, 삭제)" --> s3
    client -- "HTTP :8333 (포트폴리오 PDF 직접 업로드·열람)" --> s3
    rt -- "JWKS http://core:8080" --> core
    rt -- "gRPC core:9090" --> core
    operator -- "HTTP :8082" --> admin
    admin -- "REST http://core:8080" --> core
```

| 서비스 | 이미지·빌드 | 역할 | 준비 확인 |
| --- | --- | --- | --- |
| `postgres` | `postgres:17-alpine` | `core` 데이터베이스 (`postgres-data` 볼륨 유지) | `pg_isready -U core -d core` |
| `seaweedfs` | `chrislusf/seaweedfs:4.57` | 포트폴리오 PDF를 두는 로컬 S3. 서명 검증이 켜져 있다 (`seaweedfs-data` 볼륨 유지, [ADR-0045](../adr/0045-infra-use-seaweedfs-for-local-s3.md)) | `GET http://127.0.0.1:9333/cluster/status` (컨테이너 안) |
| `core` | `services/core/Dockerfile` (`eclipse-temurin:21-jdk` → `21-jre-alpine`, 비루트 `app`) | 핵심 REST API, JWKS, gRPC 서버(`:9090`, `GetInterview`). Docker 빌드 컨텍스트는 저장소 루트다(`proto/`를 읽는다) | `GET http://localhost:8080/actuator/health` |
| `realtime` | `services/realtime/Dockerfile` (`golang:1.27` → `gcr.io/distroless/static-debian12:nonroot`) | 면접방 WebSocket, 공간·진행, Pion WebRTC SFU | `core` healthy 후 기동, 외부에서는 `GET /ws`의 HTTP `401` 응답으로 준비 확인 |
| `admin` | `services/admin/Dockerfile` (`golang:1.27` → `gcr.io/distroless/static-debian12:nonroot`) | 관리자 페이지 | `core` healthy 후 기동, `GET /login`의 `200` 응답으로 확인 |

### 기동 순서와 `core` 재시작 제약

- 기동 순서: `postgres`, `seaweedfs` (`service_healthy`) → `core` (`service_healthy`) → `realtime` (기동 직후 `http://core:8080/.well-known/jwks.json` 조회), `admin`.
- `core`의 `local`·`dev` 프로필은 기동할 때마다 고정 `kid`(`local-key1`)로 새 임시 RSA 서명 키를 생성한다. `core`만 재시작되면 `realtime`의 JWKS 캐시(최대 5분)와 서명 키가 어긋나 티켓 검증이 `401`로 거절된다.
- 이를 막기 위해 `compose.yaml`의 `realtime.depends_on.core`에 `restart: true`를 설정해 `core`가 재시작되면 `realtime`도 함께 재시작한다.
- `admin`은 함께 재시작하지 않는다. 옛 키로 서명한 액세스 토큰이 `401`을 받으면 DB에 남아 있는 리프레시 토큰으로 재발급하므로 운영자 세션이 유지된다.

## 네트워크와 포트

### 호스트 노출 포트

| 서비스 | 호스트 바인딩 | 컨테이너 포트 | 용도 |
| --- | --- | --- | --- |
| `postgres` | `127.0.0.1:5432` | `5432/tcp` | 로컬 DB 접속 전용(외부 노출 금지) |
| `seaweedfs` | `${BIND_HOST:-127.0.0.1}:8333` | `8333/tcp` | 로컬 S3. 브라우저가 presigned URL로 PDF를 직접 올리고 연다 |
| `core` | `${BIND_HOST:-127.0.0.1}:8080` | `8080/tcp` | 핵심 REST API 및 JWKS |
| `realtime` | `${BIND_HOST:-127.0.0.1}:8081` | `8081/tcp` | WebSocket 시그널링 (`/ws`) |
| `realtime` | `${BIND_HOST:-127.0.0.1}:50000` | `50000/udp`, `50000/tcp` | WebRTC 음성 미디어 (UDP mux, ICE-TCP mux) |
| `admin` | `127.0.0.1:8082` | `8082/tcp` | 관리자 페이지. `BIND_HOST`를 따르지 않는다. 공용 개발 서버에서는 Caddy로만 들어온다 |

### 컨테이너 내부 주소와 외부 주소 분리

- `realtime`이 `core`를 호출하는 주소(`-jwks_url http://core:8080/.well-known/jwks.json`, `-core_grpc_addr core:9090`)는 Compose 내부 DNS를 쓴다.
- 포트폴리오 업로드·열람 URL은 브라우저가 연다. 그래서 `core`가 URL을 서명하는 공개 주소(`PORTFOLIO_STORAGE_PUBLIC_ENDPOINT`, 기본 `http://localhost:8333`)와 `core`가 S3를 직접 부르는 내부 주소(`PORTFOLIO_STORAGE_ENDPOINT`, `http://seaweedfs:8333`)를 나눈다. 서명에 호스트가 들어가므로 둘을 섞으면 403이다 ([ADR-0044](../adr/0044-resume-upload-portfolio-with-presigned-put.md)).
- JWT의 `iss`(`AUTH_JWT_ISSUER`, `-ticket_issuer`)와 `aud`(`AUTH_JWT_WS_TICKET_AUDIENCE`, `-ticket_audience`)는 클라이언트가 인식하는 외부 주소로 맞춘다.
- 컨테이너 내부의 `realtime`은 자신의 사설 브리지 IP(예: `172.18.x.x`)만 보므로, `-voice_public_ip`로 외부 도달 가능 IPv4를 주입한다. `internal/voice/media/pion`은 Pion의 `SetICEAddressRewriteRules`(`ICECandidateTypeHost`, `ICEAddressRewriteReplace`)로 UDP·TCP host 후보 IP를 지정한 IPv4로 치환해 사설 IP가 SDP에 남지 않게 한다.

## 환경 변수

| 변수 | 기본값 | 적용 서비스 | 설명 |
| --- | --- | --- | --- |
| `BIND_HOST` | `127.0.0.1` | `core`, `realtime` | 호스트 포트 바인딩 주소. 외부 접속 허용 시 `0.0.0.0` |
| `REALTIME_PUBLIC_IP` | `127.0.0.1` | `realtime` (`-voice_public_ip`) | WebRTC SDP host 후보에 광고할 외부 IPv4 |
| `CORE_ISSUER` | `http://localhost:8080` | `core`, `realtime` | JWT `iss` 및 액세스 토큰 `aud` |
| `REALTIME_AUDIENCE` | `ws://localhost:8081` | `core`, `realtime` | WebSocket 티켓 `aud` |
| `REALTIME_ORIGINS` | `http://localhost:*,http://127.0.0.1:*` | `realtime` (`-origins`) | 허용 WebSocket Origin 패턴 목록 |
| `S3_PUBLIC_ENDPOINT` | `http://localhost:8333` | `core` (`PORTFOLIO_STORAGE_PUBLIC_ENDPOINT`) | 브라우저가 열 포트폴리오 URL의 주소. LAN 시연이면 `http://<백엔드IP>:8333`. 실제 S3면 **빈 값**으로 정의한다(정의하지 않으면 기본값이 쓰인다) |
| `S3_ENDPOINT` | `http://seaweedfs:8333` | `core` (`PORTFOLIO_STORAGE_ENDPOINT`) | `core`가 S3를 직접 부르는 주소. 실제 S3면 **빈 값**으로 정의한다 |
| `S3_BUCKET` | `portfolio` | `core` (`PORTFOLIO_STORAGE_BUCKET`) | 버킷 이름 |
| `S3_REGION` | `us-east-1` | `core` (`PORTFOLIO_STORAGE_REGION`) | 버킷 리전. 서명에 들어가므로 실제 버킷과 같아야 한다 |
| `S3_PATH_STYLE` | `true` | `core` (`PORTFOLIO_STORAGE_PATH_STYLE`) | `host/bucket` 형태 접근. SeaweedFS는 `true`, 실제 S3는 `false` |
| `S3_ACCESS_KEY` | 로컬 더미 키 | `core` (`PORTFOLIO_STORAGE_ACCESS_KEY`) | S3 액세스 키 ID. 실제 키는 서버 `.env`에만 둔다 |
| `S3_SECRET_KEY` | 로컬 더미 키 | `core` (`PORTFOLIO_STORAGE_SECRET_KEY`) | S3 시크릿 키. 레포, 문서, 채팅에 적지 않는다 |
| `S3_INIT_BUCKET` | `true` | `core` (`PORTFOLIO_STORAGE_INIT_BUCKET`) | 시작할 때 버킷과 CORS를 만든다(local 프로필만 해당, dev에서는 만들지 않는다). 실제 S3는 `false` |
| `REALTIME_CORE_TOKEN` | `local-dev-token` | `realtime`, `core`(`AUTH_GRPC_TOKENS`로 전달) | `realtime` → `core` gRPC 공유 Bearer 토큰. 두 서비스가 같은 값을 쓴다. `local`이 아닌 프로필의 core는 기본값이면 기동을 거부한다 |
| `DB_PASSWORD` | `core` | `postgres`(`POSTGRES_PASSWORD`), `core`(`SPRING_DATASOURCE_PASSWORD`) | DB 비밀번호. Postgres는 데이터 볼륨을 처음 만들 때만 적용하므로 기존 DB에서 바꾸려면 먼저 `ALTER ROLE core PASSWORD ...`를 실행한다([DEPLOY.md](../../DEPLOY.md)). 공개 레포의 기본값 `core`는 로컬 전용이라 `local`이 아닌 프로필의 core는 이 값이면 기동을 거부한다 |
| `DEV_SEED_PASSWORD` | `1234` | `core` (`dev.seed.password`) | [시험 계정](dev-seed.md) 비밀번호. `local`이 아닌 프로필의 core는 기본값 `1234`이면 기동을 거부한다 |
| `EMAIL_CODE_SECRET` | `local-dev-email-code-secret` | `core` (`AUTH_EMAIL_CODE_SECRET`) | 이메일 인증코드 HMAC 키([ADR-0056](../adr/0056-auth-pass-email-verification-by-token.md)). `local`이 아닌 프로필의 core는 비어 있거나 기본값이면 기동을 거부한다 |
| `ORIGIN_SECRET` | (비어 있음) | `core` (`AUTH_ORIGIN_SECRET`) | FE 프록시가 `X-Origin-Secret` 헤더로 보내는 값. 맞을 때만 `x-real-ip`를 사용자 IP로 믿는다([ADR-0066](../adr/0066-auth-limit-email-code-sends-by-caller-and-total.md)). 비어 있으면 `x-real-ip`를 믿지 않는다 |
| `EMAIL_FIXED_CODE` | `111111` | `core` (`AUTH_EMAIL_FIXED_CODE`) | 인증코드를 항상 이 값으로 만들고 메일은 보내지 않는다. SMTP를 켜기 전 dev 서버용이다. `SMTP_HOST`와 함께 두면 기동을 거부한다. 빈 값(`EMAIL_FIXED_CODE=`)이면 고정하지 않는다. `dev`가 아닌 프로필의 core는 값이 있으면 기동을 거부한다. 켜 두면 이메일만 알아도 그 계정의 비밀번호를 재설정할 수 있으므로 실사용자 데이터를 넣기 전에 끈다 |
| `SMTP_HOST`, `SMTP_PORT` | (비어 있음), `587` | `core` (`AUTH_EMAIL_SMTP_HOST`, `..._PORT`) | 인증 메일을 보낼 SMTP 서버([ADR-0062](../adr/0062-auth-send-verification-email-with-ses-smtp.md)). 호스트가 비어 있으면 보내지 않는다. `local`이 아닌 프로필의 core는 호스트와 `EMAIL_FIXED_CODE`가 모두 비면 기동을 거부한다 |
| `SMTP_USERNAME`, `SMTP_PASSWORD`, `EMAIL_FROM` | (비어 있음) | `core` (`AUTH_EMAIL_SMTP_USERNAME`, `..._PASSWORD`, `AUTH_EMAIL_FROM`) | SES SMTP 자격 증명과 보내는 주소. 호스트가 있으면 모두 필요하다. 서버 `.env`에만 둔다. 절차는 [DEPLOY.md](../../DEPLOY.md) "인증 메일" |
| `SIGNING_KEY_SOURCE` | `ephemeral` | `core` (`AUTH_JWT_SIGNING_KEY_SOURCE`) | 서명 키 보관소. `ephemeral`은 `local`·`dev` 프로필의 임시 키, `secretsmanager`는 AWS Secrets Manager([ADR-0010](../adr/0010-auth-signing-key-in-secrets-manager.md)). 절차는 [DEPLOY.md](../../DEPLOY.md) "서명 키" |
| `SIGNING_KEY_SECRET_ID` | (비어 있음) | `core` (`AUTH_JWT_SIGNING_KEY_SECRET_ID`) | 읽을 시크릿 이름(`moing/dev/jwt-signing`). `secretsmanager`면 필수 |
| `SIGNING_KEY_REGION` | (비어 있음) | `core` (`AUTH_JWT_SIGNING_KEY_REGION`) | 시크릿이 있는 리전. `secretsmanager`면 필수 |
| `SIGNING_KEY_AWS_ACCESS_KEY`, `SIGNING_KEY_AWS_SECRET_KEY` | (비어 있음) | `core` (`AUTH_JWT_SIGNING_KEY_ACCESS_KEY`, `..._SECRET_KEY`) | 시크릿 하나만 읽는 IAM 사용자의 키. 서명 키가 아니다. 함께 주거나 함께 비운다(비우면 AWS 기본 체인). 서버 `.env`에만 둔다 |
| `REALTIME_DEMO_INTERVIEW_IDS` | (비어 있음) | `realtime` (`-demo_interview_ids`) | 시연방으로 쓸 면접방 ID 목록(쉼표로 구분). 절차는 [`DEPLOY.md`](../../DEPLOY.md) "시연방" |
| `REALTIME_EARLY_FINISH_AFTER` | `15m` | `realtime` (`-early_finish_after`) | 면접 시작 후 이 시간이 지나야 면접관이 조기 종료할 수 있다(`INT-08`). `0`은 E2E용이며 공용 개발 서버에는 적지 않는다 |

## 개발·시연 워크플로

### 하이브리드 개발

한 서비스만 IDE나 호스트에서 직접 실행하고 나머지를 Compose로 띄울 수 있다.

- **`core` 개발 (`./gradlew bootRun`)**: 기존 `services/core/compose.yaml`을 그대로 쓰거나(`postgres`와 `seaweedfs`를 함께 띄운다. 포트는 `127.0.0.1:8333`으로 고정이라 루트 compose의 `seaweedfs`와 동시에 띄우면 충돌한다), 루트 `compose.yaml`에서 `postgres`와 `seaweedfs`만 띄워 연결한다.
- **`realtime` 개발 (`go run ./cmd/realtime`)**: 루트 `compose.yaml`에서 `postgres`와 `core`만 띄우고, 호스트에서 `cmd/realtime`을 실행한다.

### 다중 노트북 시연 (같은 와이파이 LAN 또는 임시 VM)

1. 각 테스트 노트북에서 프론트엔드를 자기 `http://localhost:3000`으로 실행한다(브라우저 마이크 권한의 Secure Context를 확보하고, `https://` 배포본의 Mixed Content 차단을 피한다).
2. 프론트엔드 dev 서버에서 `/api` 경로를 `http://<백엔드IP>:8080`으로 프록시한다. `core`의 리프레시 쿠키(`HttpOnly; Secure; SameSite=Strict`)는 `localhost`가 아닌 평문 HTTP나 교차 출처 요청에서 저장·전송되지 않으므로, 동일 출처 프록시를 거쳐야 재발급과 로그아웃이 동작한다.
3. 백엔드 호스트(맥북 또는 임시 VM)에서 `BIND_HOST=0.0.0.0`, `REALTIME_PUBLIC_IP=<백엔드IP>`, `CORE_ISSUER=http://<백엔드IP>:8080`, `REALTIME_AUDIENCE=ws://<백엔드IP>:8081`, `S3_PUBLIC_ENDPOINT=http://<백엔드IP>:8333`을 지정해 `docker compose up -d --build --wait`로 띄운다.
4. 호스트 방화벽·보안 그룹에서 `8080/tcp`, `8081/tcp`, `8333/tcp`, `50000/udp`, `50000/tcp` 인바운드를 허용한다(`5432`는 `127.0.0.1` 고정). 와이파이 AP 격리(Client Isolation)로 기기 간 통신이 막히면 임시 VM으로 전환한다.

## 백엔드 전체 스택 E2E 구조

실행 중인 `postgres + core + realtime`(로컬 Compose 또는 공용 개발 서버)을 블랙박스로 검증한다. 같은 시나리오를 클라이언트 두 가지로 돌린다.

| 위치 | 클라이언트 | 실행 |
| --- | --- | --- |
| `test/e2e/protocol/` | Go 클라이언트(HTTP, `coder/websocket`, Pion)가 프로토콜을 직접 주고받는다 | `test`에서 `go test -tags=e2e ./e2e/protocol` |
| `test/e2e/browser/` | Chrome(Playwright)이 가짜 마이크로 FE처럼 주고받는다 | `test/e2e/browser`에서 `npm test` |
| `services/core/src/test/kotlin/com/depromeet/core/e2e/` | JDK `HttpClient`가 core와 S3를 직접 부른다(포트폴리오 업로드) | `services/core`에서 `E2E_CORE_URL=... ./gradlew cleanTest test --tests '*PortfolioE2eTest'`. 변수가 없으면 건너뛴다 |
| `services/admin/test/e2e/` | Go HTTP 클라이언트가 관리자 화면을 연다. 감사 로그가 남으므로 로컬 Compose 전용이다 | `services/admin`에서 `go test -count=1 -tags=e2e ./test/e2e` |

여러 서버를 함께 검증하는 테스트는 루트 `test/`에 두고, 서비스 하나를 검증하는 테스트는 그 서비스 안에 둔다. `services/realtime/test/e2e/browser/`는 `cmd/realtime-dev`(가짜 core)를 상대로 음성 세부 동작을 검증하므로 realtime에 있다.

**환경 변수**

| 변수 | 기본값 | 설명 |
| --- | --- | --- |
| `E2E_CORE_URL` | `http://localhost:8080` | core 주소 |
| `E2E_REALTIME_URL` | `ws://localhost:8081` | realtime 주소 |
| `E2E_ADMIN_URL` | `http://localhost:8082` | 관리자 서버 주소 |
| `E2E_DEMO_INTERVIEW_ID` | (비어 있음) | realtime의 `-demo_interview_ids`에 든 시연방 ID 하나. 비어 있으면 면접 시나리오를 건너뛴다 |
| `E2E_SEED_PASSWORD` | `1234` | 시험 계정 비밀번호. `DEV_SEED_PASSWORD`와 같은 값이어야 한다 |
| `E2E_APP_ORIGIN` | `http://localhost:3000` | 브라우저 테스트의 페이지 출처. realtime의 `REALTIME_ORIGINS`에 들어 있어야 한다. 포트폴리오 E2E에서는 설정했을 때만 S3 응답의 CORS 헤더를 확인한다(기본값 없음) |
| `E2E_LIFECYCLE` | (비어 있음) | 설정하면 시연방이 아닌 방의 수명 주기 시나리오를 돌린다. 로컬 Compose 전용이다 |
| `E2E_IMMEDIATE_FINISH` | (비어 있음) | `1`이면 면접을 시작하자마자 끝내는 시나리오(자유방, 수명 주기의 `protocol`)를 돌린다. 스택을 `REALTIME_EARLY_FINISH_AFTER=0`으로 띄워야 한다 |
| `E2E_EXPECT_UPLOAD_HOST` | (확인 안 함) | 포트폴리오 E2E 전용. 업로드 URL의 호스트가 이 값과 같은지 확인해 서버가 실제 S3를 쓰는지 본다 |

**시나리오**

- 인증(`protocol`만): 회원가입 → `ws-ticket` → WebSocket `101`, 같은 티켓 재사용과 액세스 토큰 전달은 `401`. 시작할 때 `GET /ws`가 `401`을 줄 때까지 기다려 realtime의 JWKS 로딩을 확인한다(Docker 포트 프록시의 선-accept로 인한 `iat < startTime` 경합 방지).
- 면접(둘 다): 시험 계정 `user2`(면접관)와 `user1`(면접자)이 시연방을 예약 → 입장(`WAITING`) → 면접관의 아바타 이동 전달 → 둘 다 `voice.join`하고 대기실에서는 서로 들리지 않음을 확인 → 면접관 `interview.advanceStage`(`SEATING`) → 서로의 오디오 수신 → 면접자 `interview.sit`(`INTERVIEWING`) → 면접관 질문 출제 → 면접자 WebSocket 재접속(같은 참가자 ID, 위치·질문 복원, 음성 유지) → 면접관 조기 종료(`FINISHED`) → 음성 중단 확인 → `room.leave`.
  - realtime은 첫 입장 때 참가자 목록을 한 번만 받으므로 두 계정 모두 예약한 뒤에 입장한다.
  - 미리 있던 예약은 그대로 쓰고, 테스트가 만든 예약만 끝날 때 취소한다. 시험 계정이 필요하므로 core가 `local` 또는 `dev` 프로필이어야 한다.
  - 서로의 음성을 받으면 고른 ICE 경로(UDP 또는 ICE-TCP와 서버 주소)를 로그(Go)와 annotation(Playwright)으로 남긴다. 서버에서 음성이 어느 경로로 붙는지 확인하는 데 쓴다.
  - 브라우저 테스트는 페이지를 `E2E_APP_ORIGIN`에 띄우고 `/api`를 core로 넘긴다(FE 배포의 rewrite와 같은 동일 출처 호출). WebSocket과 WebRTC는 realtime에 직접 붙는다.
- 자유방(`protocol`만): 시험 운영자 `admin1`이 자유방을 만든다 → `user2`(면접관)와 `user1`(면접자)이 예약하고 입장 → 마이크 체크와 출석 → 운영자가 시작(`SEATING`) → 착석 → 조기 종료 → 평가 → 결과. 만든 방은 실패하면 취소한다. 성공하면 끝난 방과 감사 로그가 남는다.
- 수명 주기(둘 다, `E2E_LIFECYCLE`): 실제 시간표를 따르는 방. 블랙박스의 예외로 `docker compose exec postgres psql`로 방을 넣고 시각을 당기므로 로컬 Compose에서만 돈다. `protocol`은 노쇼·인원 미달 취소·중도 이탈·종료 뒤 평가표를 확인하고 약 17분 걸린다(`-timeout 30m`). `browser`는 마이크 체크 뒤 출석 기록만 확인한다. `e2e-*@example.com` 회원과 `[E2E]` 방이 남는다
- 공용 개발 서버에는 시연방을 상시로 두고, 그 ID를 realtime의 `REALTIME_DEMO_INTERVIEW_IDS`에 넣는다. E2E는 그중 한 방(`E2E_DEMO_INTERVIEW_ID`)을 쓰고, FE 시연은 목록의 방을 모두 쓸 수 있다. 서버 주소와 비밀번호는 공개 레포에 적지 않는다.
- 테스트가 취소한 예약 행은 시험 계정 것이라 core가 재시작할 때 지워진다. 인증 시나리오가 가입한 `e2e-*@example.com` 회원은 남으므로 공용 서버에서 돌린 뒤에는 지운다.

## 부하 테스트

`test/load/`는 로비, 둘러보기, 면접 중인 회원을 섞어 전체 스택에 붙이는 부하 발생기다. E2E의 Go 클라이언트와 같은 Go 모듈(`test/go.mod`)이다. `run.py`가 서버 컨테이너를 CPU 2개로 묶은 Compose 프로젝트를 따로 띄우고 지운다. 시나리오와 실행 방법은 [`test/load/README.md`](../../test/load/README.md)에 있다.

## 공용 개발 서버

로컬 Compose와 같은 `compose.yaml`을 AWS Lightsail VM 한 대에 띄우고, 호스트의 Caddy가 TLS를 종단한다. 고른 이유는 [ADR-0043](../adr/0043-infra-dev-server-compose-behind-caddy.md), 절차는 [`DEPLOY.md`](../../DEPLOY.md)에 있다. 서버 주소, 도메인, 토큰, 비밀번호는 공개 레포에 적지 않는다.

```mermaid
flowchart LR
    b["브라우저"]
    fe["FE (Vercel)"]
    subgraph vm["Lightsail VM"]
        caddy["Caddy (:80, :443)"]
        core["core (:8080)"]
        rt["realtime (:8081, :50000 udp/tcp)"]
        admin["admin (127.0.0.1:8082)"]
        pg["postgres (127.0.0.1:5432)"]
    end
    b -- "https /api" --> fe
    fe -- "rewrite: https /api" --> caddy
    b -- "wss /ws" --> caddy
    b -- "WebRTC udp/tcp :50000" --> rt
    caddy -- "/ws*" --> rt
    caddy -- "그 밖의 경로" --> core
    op["운영자 브라우저"] -- "https admin.도메인" --> caddy
    caddy -- "admin.도메인" --> admin
    admin -- "REST (Compose 내부)" --> core
    core --> pg
    rt -- "JWKS, gRPC :9090 (Compose 내부)" --> core
```

### 로컬 Compose와 다른 점

| 항목 | 공용 개발 서버 | 이유 |
| --- | --- | --- |
| TLS | 호스트의 Caddy가 `https`·`wss`를 종단하고 `/ws*`는 realtime(8081), 나머지는 core(8080)로 넘긴다. `admin.<도메인>`은 관리자 서버(8082)로 넘긴다. 인증서는 Let's Encrypt로 자동 발급·갱신한다 | FE가 `https` 페이지라 `http`·`ws` 요청은 Mixed Content로 막힌다 |
| 도메인 | 도메인을 사지 않고 `<공인IP>.nip.io`처럼 IP를 담은 와일드카드 DNS를 쓴다 | 도메인을 사지 않고 보통 유효 기간의 인증서를 받는다([ADR-0043](../adr/0043-infra-dev-server-compose-behind-caddy.md)) |
| 외부 포트 | Lightsail 방화벽에서 TCP 22·80·443과 UDP·TCP 50000만 연다 | 음성은 HTTP가 아니라 Caddy를 거칠 수 없다. `BIND_HOST=0.0.0.0`이라 8080·8081도 모든 인터페이스에 바인딩된다. Lightsail 방화벽은 공인 IP로 오는 트래픽만 거른다(아래 "알려진 한계") |
| 음성 주소 | `REALTIME_PUBLIC_IP`에 VM 고정 IP를 준다 | 컨테이너는 사설 IP만 보므로 SDP host 후보를 공인 IP로 바꿔야 한다(위 "컨테이너 내부 주소와 외부 주소 분리") |
| JWT `iss`·`aud` | `CORE_ISSUER=https://<도메인>`, `REALTIME_AUDIENCE=wss://<도메인>` | `aud`는 core가 넣고 realtime이 같은 값과 비교하므로 두 쪽이 같기만 하면 된다 |
| WebSocket Origin | `REALTIME_ORIGINS`에 FE 출처(`https://…`)를 넣는다. `://`가 있으면 scheme까지 비교한다 | coder/websocket의 `OriginPatterns` 규칙 |
| gRPC 토큰 | `REALTIME_CORE_TOKEN`을 기본값 대신 임의의 긴 값으로 준다 | 기본값은 레포에 공개돼 있다 |
| FE 연동 | FE는 REST를 같은 출처 `/api`로 부르고 Vercel rewrite가 서버로 넘긴다. WebSocket은 서버에 직접 붙는다 | [ADR-0043](../adr/0043-infra-dev-server-compose-behind-caddy.md) |
| 시연방 | 상시로 두고 FE 시연과 E2E가 같이 쓴다. 클라이언트가 자유방(`RSV-12`)으로 옮기면 없앤다 | 방을 만들 때마다 realtime을 다시 띄워야 한다 |

### 알려진 한계

- **core `dev` 프로필**(`SPRING_PROFILES_ACTIVE=dev`): Swagger UI가 열려 있고, 비밀번호가 알려진 시험 계정이 있으며, 서명 키가 기본값(`SIGNING_KEY_SOURCE=ephemeral`)이면 재시작마다 바뀌어 로그인이 모두 풀린다. 실사용자 데이터를 넣기 전에 `SIGNING_KEY_SOURCE=secretsmanager`로 바꾸고([ADR-0010](../adr/0010-auth-signing-key-in-secrets-manager.md), [DEPLOY.md](../../DEPLOY.md) "서명 키") 운영 프로필로 올린다.
- **서버의 IAM 키**: 서명 키는 Secrets Manager에 있지만, core가 그 시크릿을 읽는 IAM 사용자의 키는 서버 `.env`에 평문으로 남는다. 서버가 털리면 이 키로 시크릿을 읽을 수 있다. Lightsail 인스턴스에 IAM 역할을 줄 수 있는지는 확인하지 못했다. 피해 범위를 줄이려고 사용자 권한을 시크릿 하나의 읽기로 제한했다.
- **재부팅**: `compose.yaml`에 `restart` 정책이 없어 VM이 재부팅되면 컨테이너가 다시 뜨지 않는다. Caddy는 systemd로 뜬다.
- **단일 VM, 백업 없음**: VM이나 `postgres-data` 볼륨을 잃으면 데이터가 사라진다.
- **배포 중 끊김**: 새 버전을 띄우면 core와 함께 realtime이 재시작해 진행 중인 방과 음성이 모두 끊긴다. Caddy가 설정을 다시 읽어도(`reload`, 패키지 업그레이드) 열린 WebSocket이 모두 끊긴다(Caddy `reverse_proxy` "Streaming").
- **방화벽 범위**: Lightsail 방화벽은 공인 IP로 오는 트래픽만 거른다. 같은 계정·리전에 다른 Lightsail 리소스나 피어링된 VPC를 두면 그쪽에서 8080·8081에 사설 IP로 닿는다.
- **리버스 프록시 뒤의 remote address**: core가 보는 주소가 모든 요청에서 프록시 주소다. 요청 제한은 `ORIGIN_SECRET`을 서버와 FE 프록시에 함께 넣어야 Vercel을 거친 사용자를 IP별로 나눈다([ADR-0066](../adr/0066-auth-limit-email-code-sends-by-caller-and-total.md)).
- **443만 열린 네트워크**: TURN이 없어 음성이 붙지 않는다([음성 통화 설계](voice.md)). UDP가 막힌 네트워크의 ICE-TCP 경로는 이 서버에서 아직 시험하지 않았다.

## 관련 결정

- [realtime → core gRPC 호출은 공유 토큰으로 인증한다](../adr/0009-auth-grpc-shared-token.md)
- [JWT 서명 키는 AWS Secrets Manager에 저장한다](../adr/0010-auth-signing-key-in-secrets-manager.md)
- [별도 API Gateway를 두지 않는다](../adr/0011-auth-no-gateway.md)
- [realtime은 방 입장 시 core의 GetInterview gRPC로 예약 정보를 조회한다](../adr/0030-room-get-interview-over-grpc.md)
- [realtime이 JWKS 캐시를 직접 갖고 예약 조회 후 면접 진행을 시작한다](../adr/0031-realtime-own-jwks-cache-and-start-interview-after-reservation.md)
- [관리자 화면은 별도 Go 서버가 HTML로 그리고 core의 REST API만 부른다](../adr/0065-admin-separate-go-server.md)
- [공용 개발 서버는 VM 한 대에 Compose를 띄우고 호스트의 Caddy로 TLS를 종단한다](../adr/0043-infra-dev-server-compose-behind-caddy.md)
