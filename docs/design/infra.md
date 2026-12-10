# 인프라 설계

담당: younghun | 최종 갱신: 2026-12-04

## 개요

로컬 통합 실행 환경(`compose.yaml`)의 컨테이너 구성, 네트워크·포트 분리, 환경 변수, 백엔드 전체 스택 E2E 실행 구조를 정의한다. 클라우드 개발·운영 서버 구성의 기준 문서로 확장한다.

## 목표와 비목표

**목표**

- 팀원 누구나 JDK나 Go를 설치하지 않고 `docker compose up` 한 번으로 `postgres`, `core`, `realtime` 전체 백엔드 스택을 같은 환경에서 띄운다.
- 단일 머신 로컬 개발(`127.0.0.1`)과 같은 와이파이 LAN·임시 VM 다중 노트북 시연(`0.0.0.0` + 외부 IP)을 같은 `compose.yaml`과 환경 변수만으로 전환한다.
- 실행 중인 전체 스택을 블랙박스로 검증하는 Go E2E 테스트 구조를 제공한다.

**비목표**

- 클라우드 개발·운영 서버의 프로비저닝, 도메인, TLS 종단, 비밀키 저장소(Secrets Manager) 구성.
- CI 환경에서의 Docker Compose 자동 실행.
- `services/core/compose.yaml` 대체(Spring Boot `./gradlew bootRun` 자동 PostgreSQL 기동 용도로 유지한다).

## 컨테이너 구성

```mermaid
flowchart LR
    client["클라이언트 / 브라우저"]
    subgraph compose["Docker Compose 네트워크"]
        core["core (:8080, gRPC :9090)"]
        rt["realtime (:8081, UDP/TCP :50000)"]
        pg["postgres (:5432)"]
    end

    client -- "HTTP :8080" --> core
    client -- "WebSocket :8081" --> rt
    client -- "WebRTC UDP/TCP :50000" --> rt
    core -- "JDBC postgres:5432" --> pg
    rt -- "JWKS http://core:8080" --> core
    rt -- "gRPC core:9090" --> core
```

| 서비스 | 이미지·빌드 | 역할 | 준비 확인 |
| --- | --- | --- | --- |
| `postgres` | `postgres:17-alpine` | `core` 데이터베이스 (`postgres-data` 볼륨 유지) | `pg_isready -U core -d core` |
| `core` | `services/core/Dockerfile` (`eclipse-temurin:21-jdk` → `21-jre-alpine`, 비루트 `app`) | 핵심 REST API, JWKS, gRPC 서버(`:9090`, `GetInterview`). Docker 빌드 컨텍스트는 저장소 루트다(`proto/`를 읽는다) | `GET http://localhost:8080/actuator/health` |
| `realtime` | `services/realtime/Dockerfile` (`golang:1.27` → `gcr.io/distroless/static-debian12:nonroot`) | 면접방 WebSocket, 공간·진행, Pion WebRTC SFU | `core` healthy 후 기동, 외부에서는 `GET /ws`의 HTTP `401` 응답으로 준비 확인 |

### 기동 순서와 `core` 재시작 제약

- 기동 순서: `postgres` (`service_healthy`) → `core` (`service_healthy`) → `realtime` (기동 직후 `http://core:8080/.well-known/jwks.json` 조회).
- `core`의 `local` 프로필은 기동할 때마다 고정 `kid`(`local-key1`)로 새 임시 RSA 서명 키를 생성한다. `core`만 재시작되면 `realtime`의 JWKS 캐시(최대 5분)와 서명 키가 어긋나 티켓 검증이 `401`로 거절된다.
- 이를 막기 위해 `compose.yaml`의 `realtime.depends_on.core`에 `restart: true`를 설정해 `core`가 재시작되면 `realtime`도 함께 재시작한다.

## 네트워크와 포트

### 호스트 노출 포트

| 서비스 | 호스트 바인딩 | 컨테이너 포트 | 용도 |
| --- | --- | --- | --- |
| `postgres` | `127.0.0.1:5432` | `5432/tcp` | 로컬 DB 접속 전용(외부 노출 금지) |
| `core` | `${BIND_HOST:-127.0.0.1}:8080` | `8080/tcp` | 핵심 REST API 및 JWKS |
| `realtime` | `${BIND_HOST:-127.0.0.1}:8081` | `8081/tcp` | WebSocket 시그널링 (`/ws`) |
| `realtime` | `${BIND_HOST:-127.0.0.1}:50000` | `50000/udp`, `50000/tcp` | WebRTC 음성 미디어 (UDP mux, ICE-TCP mux) |

### 컨테이너 내부 주소와 외부 주소 분리

- `realtime`이 `core`를 호출하는 주소(`-jwks_url http://core:8080/.well-known/jwks.json`, `-core_grpc_addr core:9090`)는 Compose 내부 DNS를 쓴다.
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
| `REALTIME_CORE_TOKEN` | `local-dev-token` | `realtime`, `core`(`AUTH_GRPC_TOKENS`로 전달) | `realtime` → `core` gRPC 공유 Bearer 토큰. 두 서비스가 같은 값을 쓴다 |

## 개발·시연 워크플로

### 하이브리드 개발

한 서비스만 IDE나 호스트에서 직접 실행하고 나머지를 Compose로 띄울 수 있다.

- **`core` 개발 (`./gradlew bootRun`)**: 기존 `services/core/compose.yaml`을 그대로 쓰거나, 루트 `compose.yaml`에서 `postgres`만 띄워 연결한다.
- **`realtime` 개발 (`go run ./cmd/realtime`)**: 루트 `compose.yaml`에서 `postgres`와 `core`만 띄우고, 호스트에서 `cmd/realtime`을 실행한다.

### 다중 노트북 시연 (같은 와이파이 LAN 또는 임시 VM)

1. 각 테스트 노트북에서 프론트엔드를 자기 `http://localhost:3000`으로 실행한다(브라우저 마이크 권한의 Secure Context를 확보하고, `https://` 배포본의 Mixed Content 차단을 피한다).
2. 프론트엔드 dev 서버에서 `/api` 경로를 `http://<백엔드IP>:8080`으로 프록시한다. `core`의 리프레시 쿠키(`HttpOnly; Secure; SameSite=Strict`)는 `localhost`가 아닌 평문 HTTP나 교차 출처 요청에서 저장·전송되지 않으므로, 동일 출처 프록시를 거쳐야 재발급과 로그아웃이 동작한다.
3. 백엔드 호스트(맥북 또는 임시 VM)에서 `BIND_HOST=0.0.0.0`, `REALTIME_PUBLIC_IP=<백엔드IP>`, `CORE_ISSUER=http://<백엔드IP>:8080`, `REALTIME_AUDIENCE=ws://<백엔드IP>:8081`을 지정해 `docker compose up -d --build --wait`로 띄운다.
4. 호스트 방화벽·보안 그룹에서 `8080/tcp`, `8081/tcp`, `50000/udp`, `50000/tcp` 인바운드를 허용한다(`5432`는 `127.0.0.1` 고정). 와이파이 AP 격리(Client Isolation)로 기기 간 통신이 막히면 임시 VM으로 전환한다.

## 백엔드 전체 스택 E2E 구조

- 위치: `services/realtime/test/stack/` (패키지 `stack_test`, 빌드 태그 `//go:build e2e`).
- 평소 `go test ./...`에는 포함되지 않으며, Compose 스택이 기동된 상태에서 `go test -tags=e2e ./test/stack`으로 실행한다.
- 대상 주소는 `E2E_CORE_URL`(기본 `http://localhost:8080`)과 `E2E_REALTIME_URL`(기본 `ws://localhost:8081`)로 주입한다.
- 테스트 시작 시 `GET /ws`(티켓 없음)가 HTTP `401`을 돌려줄 때까지 폴링해 `realtime`의 JWKS 로딩과 HTTP 서빙 준비를 확인한 뒤 `ws-ticket`을 발급한다(Docker 포트 프록시의 선-accept로 인한 `iat < startTime` 경합 방지).
- 현재 검증 범위: `core` 회원가입 → 액세스 토큰 획득 → `ws-ticket` 발급 → `realtime` WebSocket 업그레이드(`101`) 성공 → 동일 티켓 재사용 거절(`401`) → 액세스 토큰 전달 거절(`401`).
- 확장 지점: `core`에 `GetInterview` gRPC 서버가 구현되면 같은 테스트 패키지에 예약 생성 → 다중 참가자 `room.join` → 면접 진행 → Pion WebRTC 음성 송수신 시나리오를 이어 붙인다.

## 향후 클라우드 개발 서버 확장 지점

- **TLS 종단**: 앞단 리버스 프록시(Caddy/Nginx 등)에서 `https://`·`wss://`를 종단하고 `CORE_ISSUER`, `REALTIME_AUDIENCE`, `REALTIME_ORIGINS`를 공개 도메인으로 바꾼다.
- **서명 키와 시크릿**: `local` 프로필 임시 키 대신 Secrets Manager 기반 서명 키([ADR-0010](../adr/0010-auth-signing-key-in-secrets-manager.md))와 운영용 `REALTIME_CORE_TOKEN`을 주입한다.
- **WebRTC 네트워크**: VM 공인 IP를 `-voice_public_ip`에 설정하고, 대칭 NAT·방화벽 환경 폴백용 TURN 설정을 추가한다.

## 관련 결정

- [realtime → core gRPC 호출은 공유 토큰으로 인증한다](../adr/0009-auth-grpc-shared-token.md)
- [JWT 서명 키는 AWS Secrets Manager에 저장한다](../adr/0010-auth-signing-key-in-secrets-manager.md)
- [별도 API Gateway를 두지 않는다](../adr/0011-auth-no-gateway.md)
- [realtime은 방 입장 시 core의 GetInterview gRPC로 예약 정보를 조회한다](../adr/0030-room-get-interview-over-grpc.md)
- [realtime이 JWKS 캐시를 직접 갖고 예약 조회 후 면접 진행을 시작한다](../adr/0031-realtime-own-jwks-cache-and-start-interview-after-reservation.md)
