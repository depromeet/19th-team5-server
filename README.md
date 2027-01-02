# 19th-team5-server

디프만 19기 5팀 서버 레포지토리입니다.

## 폴더 구조

```
.
├── compose.yaml        # 로컬 통합 백엔드 스택 (postgres + core + realtime + admin)
├── proto/              # 서비스 간 공용 gRPC 계약
└── services/
    ├── admin/          # 관리자 페이지 서버
    ├── core/           # 핵심 API 서버
    └── realtime/       # 실시간 서버
```

## 통신 구조

- 클라이언트 → `core`: 핵심 API
- 클라이언트 → `realtime`: 실시간 통신
- `realtime` → `core`: gRPC (계약은 `proto/`에서 관리)
- 운영자 브라우저 → `admin` → `core`: 관리자 페이지(HTML)와 관리자 REST API

## 로컬 통합 실행 (Docker Compose)

JDK나 Go를 설치하지 않고 `postgres`, `core`, `realtime`, `admin` 전체 백엔드 스택을 한 번에 띄울 수 있습니다.

```bash
docker compose up -d --build --wait
```

기본 바인딩 주소(`127.0.0.1`):
- `core`: `http://localhost:8080` (`GET /actuator/health`)
- `realtime`: `ws://localhost:8081/ws`, WebRTC `50000/udp`, `50000/tcp`
- `admin`: `http://localhost:8082` (로컬 접속 전용)
- `postgres`: `127.0.0.1:5432` (로컬 접속 전용)

### 백엔드 전체 스택 E2E 테스트

Compose 스택이 떠 있는 상태에서 실행합니다.

```bash
cd test
go test -v -tags=e2e ./e2e/protocol             # Go 클라이언트
(cd e2e/browser && npm install && npm test)     # Chrome
```

자유방과 수명 주기 시나리오는 면접을 바로 끝내므로 `REALTIME_EARLY_FINISH_AFTER=0 docker compose up -d --build --wait`로 띄운 스택에서 `E2E_IMMEDIATE_FINISH=1`을 줘야 돈다. 음성 시나리오는 시연방 ID(`E2E_DEMO_INTERVIEW_ID`)가 있어야 돈다. 대상 주소와 변수는 [인프라 설계](docs/design/infra.md) "백엔드 전체 스택 E2E 구조"를 본다.

### 하이브리드 개발 (일부 서비스만 Compose 실행)

- `realtime`만 호스트에서 개발할 때: `docker compose up -d --wait postgres core` 후 `services/realtime`에서 `go run ./cmd/realtime` 실행
- `core`만 호스트에서 개발할 때: 기존 `services/core`의 `./gradlew bootRun`(`services/core/compose.yaml`)을 그대로 사용

### 시험 데이터

`local` 프로필로 core가 뜨면 시험 계정(운영자 2, 회원 3)과 방·예약·평가 예시 데이터가 자동으로 들어갑니다. 계정과 방 목록은 [docs/design/dev-seed.md](docs/design/dev-seed.md)를 보세요. 끄려면 `dev.seed.enabled=false`입니다.

### 다중 노트북 시연 (LAN 또는 임시 VM)

외부 기기에서 붙을 때는 바인딩 주소와 외부 IP를 환경 변수로 넘깁니다. 프론트엔드는 각 테스트 노트북에서 `http://localhost:3000`으로 실행하고 `/api`를 `http://<백엔드IP>:8080`으로 프록시합니다(자세한 전제와 방화벽 조건은 [docs/design/infra.md](docs/design/infra.md)).

```bash
BIND_HOST=0.0.0.0 \
REALTIME_PUBLIC_IP=<백엔드IP> \
CORE_ISSUER=http://<백엔드IP>:8080 \
REALTIME_AUDIENCE=ws://<백엔드IP>:8081 \
docker compose up -d --build --wait
```

종료할 때는 `docker compose down`(DB 볼륨까지 초기화하려면 `docker compose down -v`)을 실행합니다.

## 공용 개발 서버

팀과 FE가 함께 쓰는 개발 서버를 세우고 배포하는 절차, 시연방 운영은 [DEPLOY.md](DEPLOY.md)를 보세요. 서버 주소와 접속 키는 팀 비공개 공간에 있습니다.

## 프론트엔드 공유 문서

- [docs/policy.md](docs/policy.md): 서비스 정책 (입·퇴장, 노쇼, 환불 등 비즈니스 규칙)
- [docs/realtime-api.md](docs/realtime-api.md): 실시간 서버(WebSocket · WebRTC) 연동 계약

## 설계 문서

- [docs/](docs/README.md): 현재 설계(`design/`) · 변경 제안(`rfc/`) · 결정 근거(`adr/`)
- [docs/design/infra.md](docs/design/infra.md): 로컬 통합·공용 개발 서버 구조, 환경 변수, E2E 실행 구조
- [CONTRIBUTING.md](CONTRIBUTING.md): 브랜치 · 커밋 · PR 규칙
