# realtime

실시간 서버입니다.

## core에서 받아오는 것

- `GetInterview` (gRPC): 면접 시간표와 참가자 목록. 계약은 [`proto/`](../../proto/)
- `CreateInterviewQuestion` (gRPC): 실시간 질문 저장과 `question_id` 발급
- `GetMember` (gRPC): 로비 입장 시 회원 공개 프로필 조회
- `CreateChatMessage` (gRPC): 로비 월드 채팅 검증·저장 및 답장 원본 조회
- JWKS (`GET /.well-known/jwks.json`): WebSocket 티켓을 검증할 공개키

## 패키지

```
services/realtime/
├── cmd/realtime/          # 프로덕션 서버. core JWKS로 티켓을 검증하고 core gRPC로 예약·로비 프로필을 받는다
├── cmd/realtime-dev/      # 로컬 개발·브라우저 시험 서버
├── internal/
│   ├── core/              # core gRPC 클라이언트. 응답을 검증하고 room·lobby·interview 값으로 바꾼다
│   ├── interview/         # 면접 진행 단계와 서버 타이머. 설계는 docs/design/interview.md
│   ├── interviewpb/       # proto/depromeet/interview/v1에서 생성한 코드. 직접 고치지 않는다
│   ├── lobby/             # 3D 로비 WebSocket 연결(/ws/lobby), 10명 채널 배정, 접속자 수, 월드 채팅. 설계는 docs/design/lobby.md
│   ├── lobbypb/           # proto/depromeet/lobby/v1에서 생성한 코드. 직접 고치지 않는다
│   ├── room/              # WebSocket 연결(/ws), 면접방 상태, 메시지 라우팅
│   ├── space/             # 면접방·로비 아바타 위치·자세 동기화. 설계는 docs/design/space.md
│   ├── ticket/            # WebSocket 티켓 검증, JWKS 캐시, jti 기억
│   └── voice/             # 음성 서버. 설계는 docs/design/voice.md
│       ├── protocol/      # voice.* 메시지 타입과 JSON 변환
│       ├── signaling/     # 방 작업 큐, 방 상태, 구독 정책, 협상 상태 머신
│       ├── media/         # 시그널링과 미디어 사이의 계약. 인터페이스와 값 타입만 둔다
│       │   └── pion/      # Pion으로 만든 media 구현. 연결 관리, 패킷 전달
└── test/
    └── e2e/
        └── browser/       # realtime-dev를 대상으로 하는 Playwright Chrome E2E. 전체 스택 E2E는 루트 test/e2e/에 있다
```

TURN을 도입하면 `voice/relay`(TURN 서버, 임시 자격 증명 생성과 검증)를 더하고 `media/pion`이 이를 import한다. `turn`이라고 하면 import하는 `pion/turn`과 이름이 겹쳐서 `relay`로 한다.

```mermaid
flowchart TD
    main["cmd/realtime, cmd/realtime-dev"]
    core["core"]
    rt["room"]
    lb["lobby"]
    tk["ticket"]
    pb["interviewpb"]
    lpb["lobbypb"]
    sp["space"]
    iv["interview"]
    sig["voice/signaling"]
    pion["voice/media/pion"]
    media["voice/media"]
    proto["voice/protocol"]

    main --> core
    main --> rt
    main --> lb
    main --> tk
    main --> pb
    main --> lpb
    main --> sp
    main --> iv
    main --> sig
    main --> pion
    core --> rt
    core --> lb
    core --> iv
    core --> pb
    core --> lpb
    sig --> proto
    sig --> media
    pion --> media
```

화살표는 import 방향이다.

### 패키지 규칙

1. 위 그림의 화살표를 거스르는 import는 하지 않는다. 지금은 리뷰로 확인하고, 자동 검사 방법은 아직 정하지 않았다.
2. `protocol`, `media`는 다른 음성 패키지를 import하지 않는다. TURN을 도입하면 `relay`도 같다.
3. Pion은 `media/pion`에서만 import한다. TURN을 도입하면 `relay`도 import한다. `media` 계약에는 Pion 타입이 나오지 않는다.
4. `room`, `lobby`, `space`, `interview`, `voice`, `ticket` 패키지는 서로 import하지 않는다. `room`과 `lobby`는 음성·공간·면접 진행 방, 티켓 검증, 예약·회원 조회를 자신의 인터페이스로 받고, `cmd/` 진입점 패키지가 나머지 패키지를 조립해 넘긴다. 예외로 core gRPC 클라이언트인 `core`는 `room`, `lobby`, `interview`를 import해 생성 코드(`interviewpb`, `lobbypb`) 응답을 그 패키지들의 값과 에러로 바로 바꾼다. `core`는 `cmd/realtime`만 import한다.
5. 구현체를 만들어 연결하는 코드는 `cmd/` 진입점 패키지에만 둔다. 다른 패키지는 생성자로 받은 인터페이스만 쓴다. 예외로 `signaling`의 외부 통합 테스트(`signaling_test`)는 `media/pion`과 가짜 클라이언트용 Pion 패키지로, `room`의 외부 통합 테스트(`room_test`)는 `space`, `interview`, `signaling`, `voice/protocol`, `media/pion`과 가짜 클라이언트용 Pion 패키지로, `lobby`의 외부 통합 테스트(`lobby_test`)는 `space`로 실제 연결을 만든다.
6. 디렉터리 중첩은 '부모는 계약, 자식은 구현'일 때만 쓴다. `media`와 `media/pion`만 해당한다. `voice/`에는 Go 코드를 두지 않는다.
7. 인터페이스는 쓰는 쪽 패키지에 둔다. 예외는 `media` 계약 하나다. 구현이 이름을 써야 하는 타입(`Open`이 돌려주는 `Conn`, `AddCandidate`가 받는 `Candidate`)이 있어, 쓰는 쪽인 `signaling`에 두면 `media/pion`이 `signaling`을 import하게 된다.
8. 단위 테스트는 `<파일명>_test.go`에 둔다. 다른 패키지의 실제 구현체를 연결하는 통합 테스트는 패키지당 `integration_test.go` 하나에 외부 테스트 패키지(`package <패키지>_test`)로 둔다. 자기 패키지 코드만 시험하는 테스트는 실제 전송 계층(HTTP, WebSocket, Pion)을 써도 단위 테스트다.

### 상태와 동시성

- 방 상태(음성 참가자 목록, 음소거 상태, 참가자별 구독 그룹)와 구독 정책은 `signaling`만 갖는다. 미디어 모듈은 방을 모르고, `Subscribe`, `SetMuted`로 받은 대로 패킷만 전달한다.
- 구독 정책은 `room`이 넘긴 참가자별 구독 그룹(`group string`)이 같은 비어 있지 않은 참가자끼리만 상호 구독하는 규칙이다(`WAITING`에서는 면접관끼리만, `SEATING`부터는 방 전체). 패키지로 나누지 않는다.
- 방마다 작업 큐 하나를 두고, 큐에 일이 있을 때만 고루틴 하나가 한 번에 하나씩 처리한다. 큐가 비면 고루틴이 끝난다. 입장, 퇴장, 클라이언트 메시지, 미디어 알림, 협상 타이머가 모두 이 큐로 들어오고, 방 상태와 협상 상태는 이 고루틴만 읽고 쓴다.
- 큐는 크기 제한 없이 쌓이는 구조로 만들고, 넣는 쪽은 막히지 않는다. `Open`에 넘기는 실패 알림 함수는 Pion이 띄운 고루틴에서 호출되므로 이벤트를 큐에 넣고 바로 반환한다.
- 음성 패킷은 큐를 거치지 않는다.

### media 계약

| 방향 | 형태 | 내용 |
| --- | --- | --- |
| 시그널링 → 미디어 | `media.Driver.Open`과 `media.Conn`의 메서드 | 연결 생성(`Open`)과 종료(`Close`. 그 연결이 낀 구독도 끝난다), 구독 추가(`Subscribe`), offer 생성(`CreateOffer`), ICE 재시작 표시(`RestartICE`. 다음 `CreateOffer`가 재시작한다), answer 적용(`ApplyAnswer`), ICE 후보 추가(`AddCandidate`), 음소거(`SetMuted`) |
| 미디어 → 시그널링 | `Open`에 넘기는 함수 | 연결 실패. 실패할 때마다 부르고, `Close` 뒤에도 불릴 수 있다 |

- `Subscribe`는 화자의 음성이 아직 도착하지 않았어도 송신 트랙을 바로 붙인다. 트랙은 입장, 퇴장, 구독 그룹 확장 때만 바뀌므로, `signaling`이 그때 협상 상태 머신에 변화를 알려 `CreateOffer`를 호출한다.
- `CreateOffer`가 돌려주는 SDP에는 서버의 ICE 후보가 모두 들어 있다.

## 실행 방법

로컬 개발과 브라우저 계약 검증에는 `cmd/realtime-dev`를 띄운다. 티켓을 그대로 회원 ID로 쓰고 고정 참가자 목록(`m1`~`m4`, 아바타 `"1"`, `"2"`)을 돌려주며, `/`에서 브라우저 시험 페이지를 함께 서빙한다. 면접 진행은 방을 만든 30초 뒤 시작하고, 면접 전체 길이는 16분이라 착석 60초 뒤 15분 동안 면접한다.

```bash
cd services/realtime
go run ./cmd/realtime-dev
```

실행한 뒤 브라우저 탭 여러 개로 `http://localhost:8080/`을 열어 `m1`~`m4`로 면접방 입장·음성 통화·음소거·ICE 재시작·재접속을 시험할 수 있다.

주요 플래그:

- `-http_addr` (기본 `127.0.0.1:8080`): HTTP/WebSocket 리슨 주소 (`/`, `/ws?ticket=<회원 ID>`)
- `-voice_udp_addr` (기본 `127.0.0.1:50000`): 음성 UDP 리슨 주소
- `-voice_tcp_addr` (기본 `127.0.0.1:50000`): 음성 ICE-TCP 리슨 주소
- `-origins` (기본 비어 있음): 쉼표로 구분된 허용 WebSocket Origin 패턴
- `-start_delay` (기본 `30s`): 방 생성 뒤 `SEATING` 시작까지 `WAITING`으로 머무는 시간

### 같은 와이파이(LAN) 노트북 2대 음성 시험

같은 와이파이의 다른 노트북과 실제 양방향 WebRTC 음성을 시험할 때는 `0.0.0.0`에 바인딩해 띄운다.

```bash
# 서버 노트북의 와이파이 IP 확인 (macOS)
ipconfig getifaddr en0

cd services/realtime
go run ./cmd/realtime-dev \
  -http_addr 0.0.0.0:8080 \
  -voice_udp_addr 0.0.0.0:50000 \
  -voice_tcp_addr 0.0.0.0:50000
```

- 서버 노트북은 `http://localhost:8080/`으로 접속한다.
- 다른 노트북에서 `http://<서버IP>:8080/`으로 접속할 때는 평문 HTTP라 Chrome이 마이크(`getUserMedia`)를 막는다. Chrome 주소창에 `chrome://flags/#unsafely-treat-insecure-origin-as-secure`를 열어 `http://<서버IP>:8080`(끝에 `/` 없음)을 추가하고 `Enabled`로 바꾼 뒤 Chrome을 완전히 재시작한다.
- 같은 공간에서 시험할 때는 기기 간 스피커-마이크 하울링을 막기 위해 이어폰 착용을 권장한다.
- 접속 자체가 안 되면 와이파이 AP 격리(Client Isolation)나 macOS 방화벽을 확인한다.

### 프로덕션 서버

`cmd/realtime`은 기본값이 없다. 아래 값이 하나라도 빠지면 뜨지 않고, 켜질 때 JWKS를 받지 못해도 뜨지 않는다.

- `-http_addr`, `-voice_udp_addr`, `-voice_tcp_addr`: HTTP/WebSocket, 음성 UDP, 음성 ICE-TCP 리슨 주소
- `-voice_public_ip`: WebRTC ICE host 후보에 광고할 외부 IPv4 주소 (선택, 컨테이너·NAT 뒤에서 실행할 때 지정)
- `-origins`: 쉼표로 구분된 허용 WebSocket Origin 패턴 (선택)
- `-jwks_url`: core JWKS 주소
- `-ticket_issuer`, `-ticket_audience`: 티켓의 `iss`와, `aud`에 들어 있어야 할 자기 값
- `-core_grpc_addr`: core gRPC 주소
- `-demo_interview_ids`: 시연방으로 쓸 면접방 ID 목록, 쉼표로 구분 (선택). 이 방들은 시작 시각과 관계없이 면접관이 대기실에서 면접을 시작한다. 시연 절차는 [DEPLOY.md](../../DEPLOY.md) "시연방". 관리자 페이지에서 만드는 자유방과는 다른 기능이고, 자유방에는 설정이 필요 없다
- `-early_finish_after`: 면접 시작 후 이 시간이 지나야 면접관이 면접을 일찍 끝낼 수 있다 (선택, 기본 `15m`, `INT-08`). `0`이면 언제든 끝낼 수 있고 E2E에서만 쓴다. 시연방에는 적용하지 않는다
- 환경 변수 `REALTIME_CORE_TOKEN`: core gRPC 공유 토큰 (`ps`에 보이지 않게 플래그로 받지 않는다)

로컬 core(`./gradlew bootRun`, 8080)와 붙이는 예. core gRPC 서버는 9090 포트를 쓴다. `<토큰>`은 core에 설정한 gRPC 토큰과 같아야 한다:

```bash
cd services/realtime
REALTIME_CORE_TOKEN=<토큰> go run ./cmd/realtime \
  -http_addr 127.0.0.1:8081 -voice_udp_addr 127.0.0.1:50000 -voice_tcp_addr 127.0.0.1:50000 \
  -jwks_url http://localhost:8080/.well-known/jwks.json \
  -ticket_issuer http://localhost:8080 -ticket_audience ws://localhost:8081 \
  -core_grpc_addr 127.0.0.1:9090
```

로컬 core가 발급한 티켓으로 `cmd/realtime`에 입장하는 테스트는 core 주소를 줄 때만 돈다. core에 가입해 티켓을 받고, `GetInterview`는 core에 예약을 만들지 않아도 되게 가짜 서버로 대신한다. 실제 core gRPC는 아래 전체 스택 E2E가 지난다:

```bash
cd services/realtime
REALTIME_TEST_CORE_URL=http://localhost:8080 go test -run TestRunWithLocalCore ./cmd/realtime
```

### 백엔드 전체 스택 E2E 테스트

레포 루트에서 `docker compose up -d --build --wait`로 `postgres + core + realtime` 스택을 띄운 뒤 실행한다.

```bash
cd test
go test -v -tags=e2e ./e2e/protocol         # Go 클라이언트
cd e2e/browser && npm install && npm test   # Chrome
```

음성 시나리오는 `E2E_DEMO_INTERVIEW_ID`(시연방 ID)가 있어야 돈다. 대상 주소와 환경 변수는 [인프라 설계](../../docs/design/infra.md) "백엔드 전체 스택 E2E 구조"를 본다.

### 브라우저 E2E 테스트 (realtime-dev)

`cmd/realtime-dev`(가짜 core)를 띄우고, 설치된 Google Chrome을 격리된 컨텍스트(시크릿)와 가짜 오디오 스트림으로 실행해 4인 순차·동시 통화, 음소거, WS 재연결, ICE 재시작, `answer-timeout`, `4009 REPLACED`, 퇴장 후 재입장, UDP 차단 시 ICE-TCP 폴백 시나리오를 자동 검증한다.

```bash
cd services/realtime/test/e2e/browser
npm install
npm test          # 헤드리스 실행 (실패 시 npm run report로 트레이스 확인)
npm run test:headed
```
