# 인프라 설계

담당: younghun | 최종 갱신: 2026-12-10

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
| `REALTIME_DEMO_INTERVIEW_ID` | (비어 있음) | `realtime` (`-demo_interview_id`) | 시연방으로 쓸 면접방 ID. 아래 "시연방" |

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

### 시연방

예약 시각을 기다리지 않고 면접관이 대기실에서 바로 면접을 시작하고, 같은 방으로 몇 번이든 다시 시연하는 방법이다([#102](https://github.com/depromeet/19th-team5-server/issues/102)). 면접 진행 규칙은 [면접 진행 설계](interview.md) "시연방"에 있다.

**되는 것과 안 되는 것**

- 된다: 대기실 입장 → 면접관의 면접 시작 → 착석 → 면접(30분, 면접관이 일찍 끝낼 수 있음) → 종료, 그리고 다시 처음부터.
- 안 된다: 평가 제출과 결과 확인. core가 방의 시작 시각으로 평가 마감과 결과 공개를 계산하는데, 시연방은 시작 시각을 먼 뒤로 잡으므로 열리지 않는다.

**1. 스택 띄우기**

레포 루트에서 평소처럼 띄운다. 여러 노트북으로 시연하면 위 "다중 노트북 시연"의 환경 변수도 함께 준다. core는 `local` 프로필이라 [시험 계정](dev-seed.md)이 들어 있다.

```bash
docker compose up -d --build --wait
```

**2. 시연방 만들기 (운영자)**

운영자 계정으로 로그인해 방을 만든다. Swagger(`http://localhost:8080/swagger-ui.html`)에서 해도 된다.

- `startsAt`은 시연이 모두 끝난 뒤의 먼 시각(예: 한 달 뒤)으로 잡는다. core는 시작 1시간 전에 예약을 잠그고, 시작 시각이 지나면 방을 끝난 방으로 본다. 시작 시각이 멀면 시연 내내 예약할 수 있는 방으로 남는다.
- `opensAt`은 지금보다 앞으로 둬서 바로 목록에 보이게 한다.
- 제목은 `[시험]`으로 시작하지 않게 한다. core가 켜질 때 `[시험]` 방을 지우고 다시 만든다.

```bash
ADMIN=$(curl -s localhost:8080/api/v1/auth/login -H 'Content-Type: application/json' \
  -d '{"email":"admin1@moing.test","password":"1234"}' | jq -r .accessToken)

curl -s localhost:8080/api/v1/admin/interview-rooms -H "Authorization: Bearer $ADMIN" -H 'Content-Type: application/json' -d '{
  "title": "시연 인성면접",
  "roomType": "PERSONALITY",
  "startsAt": "2027-01-31T10:00:00Z",
  "opensAt": "2026-12-01T00:00:00Z",
  "intervieweeSeats": 1,
  "interviewerSeats": 1
}' | jq .id
```

응답의 `id`가 시연방 ID다.

**3. 예약하기**

면접관과 면접자 계정으로 각각 예약한다. 면접자는 서류(경험이나 자기소개서)가 있고 면접권이 1장 이상이어야 한다. 시험 계정은 둘 다 갖췄다.

```bash
ROOM_ID=<시연방 ID>
reserve() {
  TOKEN=$(curl -s localhost:8080/api/v1/auth/login -H 'Content-Type: application/json' \
    -d "{\"email\":\"$1\",\"password\":\"1234\"}" | jq -r .accessToken)
  curl -s localhost:8080/api/v1/reservations -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
    -d "{\"roomId\":$ROOM_ID,\"role\":\"$2\"}" | jq -c '{id, role, code}'
}
reserve user2@moing.test INTERVIEWER
reserve user1@moing.test INTERVIEWEE
```

`id`와 `role`이 나오면 예약된 것이다. `code`가 나오면 그 오류 코드를 [예약 설계](reservation.md)에서 찾는다.

core를 다시 켜면 시험 계정의 예약이 모두 지워진다. 시연방은 남으므로 이 단계만 다시 한다.

**4. realtime에 시연방 알려 주기**

시연방 ID를 주고 realtime만 다시 만든다. core는 그대로 둔다.

```bash
REALTIME_DEMO_INTERVIEW_ID=$ROOM_ID docker compose up -d --wait realtime
```

`docker compose up`을 다시 할 때마다 이 환경 변수를 함께 준다. 빼면 시연방이 아닌 보통 방으로 돌아간다. FE에도 같은 방 ID를 알려 준다. FE는 이 방에서만 대기실 입장 버튼과 면접관의 `면접 시작하기` 버튼을 보인다.

**5. 시연하기**

1. 면접관과 면접자가 시연방 대기실에 들어간다. 단계는 `WAITING`이고 `stageEndTime`이 없다.
2. 면접관이 `면접 시작하기`를 누르면 FE가 `interview.advanceStage`(`expectedStage: "WAITING"`)를 보내고, 방 전체가 `SEATING`으로 넘어간다.
3. 면접자가 착석하면(또는 60초가 지나면) `INTERVIEWING`이 되고, 그때부터 30분 동안 면접한다. 면접관은 `interview.advanceStage`(`expectedStage: "INTERVIEWING"`)로 일찍 끝낼 수 있다.

**6. 다시 시연하기**

모두 대기실에서 나가면 realtime이 방을 지우고, 다음에 들어올 때 `WAITING`부터 다시 시작한다. 예약은 그대로라 다시 할 필요가 없다.

- 나가기 버튼(`room.leave`)으로 나가면 바로 지워진다.
- 탭을 닫거나 연결이 끊긴 참가자는 재접속 유예 30초가 지나야 빠진다. 그 뒤에 다시 들어온다.
- 한 명이라도 남아 있으면 `FINISHED`가 그대로 남는다.
- realtime을 다시 켜도 방이 모두 지워지므로 같은 효과가 난다.

**7. 시연이 끝나면**

`REALTIME_DEMO_INTERVIEW_ID` 없이 realtime을 다시 만들고, 운영자 계정으로 시연방을 취소한다(`DELETE /api/v1/admin/interview-rooms/{roomId}`).

## 백엔드 전체 스택 E2E 구조

실행 중인 `postgres + core + realtime`(로컬 Compose 또는 공용 개발 서버)을 블랙박스로 검증한다. 같은 시나리오를 클라이언트 두 가지로 돌린다.

| 위치 | 클라이언트 | 실행 |
| --- | --- | --- |
| `services/realtime/test/e2e/protocol/` | Go 클라이언트(HTTP, `coder/websocket`, Pion)가 프로토콜을 직접 주고받는다 | `go test -tags=e2e ./test/e2e/protocol` |
| `services/realtime/test/e2e/browser/stack/` | Chrome(Playwright)이 가짜 마이크로 FE처럼 주고받는다 | `test/e2e/browser`에서 `npm run test:stack` |

`test/e2e/browser/tests/`의 기존 Playwright 시나리오는 이 구조가 아니라 `cmd/realtime-dev`(가짜 core)를 상대로 음성 세부 동작을 검증한다.

**환경 변수**

| 변수 | 기본값 | 설명 |
| --- | --- | --- |
| `E2E_CORE_URL` | `http://localhost:8080` | core 주소 |
| `E2E_REALTIME_URL` | `ws://localhost:8081` | realtime 주소 |
| `E2E_DEMO_INTERVIEW_ID` | (비어 있음) | realtime의 `-demo_interview_id`와 같은 시연방 ID. 비어 있으면 면접 시나리오를 건너뛴다 |
| `E2E_APP_ORIGIN` | `http://localhost:3000` | 브라우저 테스트의 페이지 출처. realtime의 `REALTIME_ORIGINS`에 들어 있어야 한다 |

**시나리오**

- 인증(`protocol`만): 회원가입 → `ws-ticket` → WebSocket `101`, 같은 티켓 재사용과 액세스 토큰 전달은 `401`. 시작할 때 `GET /ws`가 `401`을 줄 때까지 기다려 realtime의 JWKS 로딩을 확인한다(Docker 포트 프록시의 선-accept로 인한 `iat < startTime` 경합 방지).
- 면접(둘 다): 시험 계정 `user2`(면접관)와 `user1`(면접자)이 시연방을 예약 → 입장(`WAITING`) → 면접관 `interview.advanceStage`(`SEATING`) → 면접자 `interview.sit`(`INTERVIEWING`) → 둘 다 `voice.join`하고 서로의 오디오 수신 → 면접관 조기 종료(`FINISHED`) → `room.leave`.
  - realtime은 첫 입장 때 참가자 목록을 한 번만 받으므로 두 계정 모두 예약한 뒤에 입장한다.
  - 미리 있던 예약은 그대로 쓰고, 테스트가 만든 예약만 끝날 때 취소한다. 시험 계정이 필요하므로 core가 `local` 프로필이어야 한다.
  - 서로의 음성을 받으면 고른 ICE 경로(UDP 또는 ICE-TCP와 서버 주소)를 로그(Go)와 annotation(Playwright)으로 남긴다. 서버에서 음성이 어느 경로로 붙는지 확인하는 데 쓴다.
  - 브라우저 테스트는 페이지를 `E2E_APP_ORIGIN`에 띄우고 `/api`를 core로 넘긴다(FE 배포의 rewrite와 같은 동일 출처 호출). WebSocket과 WebRTC는 realtime에 직접 붙는다.
- 공용 개발 서버에는 시연방을 상시로 두고, 그 ID를 realtime의 `REALTIME_DEMO_INTERVIEW_ID`와 `E2E_DEMO_INTERVIEW_ID`에 같이 쓴다. FE 시연도 같은 방을 쓴다. 서버 주소와 방 ID는 공개 레포에 적지 않는다.
- 테스트가 취소한 예약 행은 시험 계정 것이라 core가 재시작할 때 지워진다. 인증 시나리오가 가입한 `e2e-*@example.com` 회원은 남으므로 공용 서버에서 돌린 뒤에는 지운다.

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
