# realtime

실시간 서버입니다.

## core에서 받아오는 것

- `GetParticipants` (gRPC): 참여자 목록

## 패키지

```
services/realtime/
├── cmd/realtime-dev/      # 로컬 개발·브라우저 시험 서버. 프로덕션 cmd/realtime은 core 연동 시 추가한다
├── internal/
│   ├── interview/         # 면접 진행 단계와 서버 타이머. 설계는 docs/design/interview.md
│   ├── room/              # WebSocket 연결, 티켓 검증, 면접방 상태, 메시지 라우팅
│   ├── space/             # 방 안 아바타 위치·자세 동기화. 설계는 docs/design/space.md
│   └── voice/             # 음성 서버. 설계는 docs/design/voice.md
│       ├── protocol/      # voice.* 메시지 타입과 JSON 변환
│       ├── signaling/     # 방 작업 큐, 방 상태, 구독 정책, 협상 상태 머신
│       ├── media/         # 시그널링과 미디어 사이의 계약. 인터페이스와 값 타입만 둔다
│       │   └── pion/      # Pion으로 만든 media 구현. 연결 관리, 패킷 전달, TURN
│       └── relay/         # TURN 서버, 임시 자격 증명 생성과 검증
└── test/
    └── e2e/               # Playwright 기반 Chrome 브라우저 E2E 테스트
```

`relay`는 `turn`이라고 하면 import하는 `pion/turn`과 이름이 겹쳐서 붙인 이름이다.

```mermaid
flowchart TD
    main["cmd/realtime-dev"]
    rt["room"]
    sp["space"]
    iv["interview"]
    sig["voice/signaling"]
    pion["voice/media/pion"]
    media["voice/media"]
    proto["voice/protocol"]
    relay["voice/relay"]

    main --> rt
    main --> sp
    main --> iv
    main --> sig
    main --> pion
    sig --> proto
    sig --> media
    pion --> media
    pion --> relay
```

화살표는 import 방향이다.

### 음성 패키지 규칙

1. 위 그림의 화살표를 거스르는 import는 하지 않는다. 지금은 리뷰로 확인하고, 자동 검사 방법은 아직 정하지 않았다.
2. `protocol`, `media`, `relay`는 다른 음성 패키지를 import하지 않는다.
3. Pion은 `media/pion`과 `relay`에서만 import한다. `media` 계약에는 Pion 타입이 나오지 않는다.
4. `room`, `space`, `interview`, `voice` 패키지는 서로 import하지 않는다. `room`은 음성·공간·면접 진행 방을 자신의 인터페이스로 받고, `cmd/` 진입점 패키지가 `voice/signaling`, `space`, `interview`를 조립해 넘긴다.
5. 구현체를 만들어 연결하는 코드는 `cmd/` 진입점 패키지에만 둔다. 다른 패키지는 생성자로 받은 인터페이스만 쓴다. 예외로 `signaling`의 외부 통합 테스트(`signaling_test`)는 `media/pion`과 가짜 클라이언트용 Pion 패키지로, `room`의 외부 통합 테스트(`room_test`)는 `space`, `interview`, `signaling`, `voice/protocol`, `media/pion`과 가짜 클라이언트용 Pion 패키지로 실제 연결을 만든다.
6. 디렉터리 중첩은 '부모는 계약, 자식은 구현'일 때만 쓴다. `media`와 `media/pion`만 해당한다. `voice/`에는 Go 코드를 두지 않는다.
7. 인터페이스는 쓰는 쪽 패키지에 둔다. 예외는 `media` 계약 하나다. 구현이 이름을 써야 하는 타입(`Open`이 돌려주는 `Conn`, `AddCandidate`가 받는 `Candidate`)이 있어, 쓰는 쪽인 `signaling`에 두면 `media/pion`이 `signaling`을 import하게 된다.
8. 단위 테스트는 `<파일명>_test.go`에 두고, 실제 구현체·전송 계층을 연결하는 통합 테스트는 패키지당 `integration_test.go` 하나에 외부 테스트 패키지(`package <패키지>_test`)로 둔다.

### 상태와 동시성

- 방 상태(음성 참가자 목록, 음소거 상태)와 구독 정책은 `signaling`만 갖는다. 미디어 모듈은 방을 모르고, `Subscribe`, `SetMuted`로 받은 대로 패킷만 전달한다.
- v1 구독 정책은 '같은 방 전원'을 돌려주는 함수 하나라 패키지로 나누지 않는다.
- 방마다 작업 큐 하나를 두고, 큐에 일이 있을 때만 고루틴 하나가 한 번에 하나씩 처리한다. 큐가 비면 고루틴이 끝난다. 입장, 퇴장, 클라이언트 메시지, 미디어 알림, 협상 타이머가 모두 이 큐로 들어오고, 방 상태와 협상 상태는 이 고루틴만 읽고 쓴다.
- 큐는 크기 제한 없이 쌓이는 구조로 만들고, 넣는 쪽은 막히지 않는다. `Open`에 넘기는 실패 알림 함수는 Pion이 띄운 고루틴에서 호출되므로 이벤트를 큐에 넣고 바로 반환한다.
- 음성 패킷은 큐를 거치지 않는다.

### media 계약

| 방향 | 형태 | 내용 |
| --- | --- | --- |
| 시그널링 → 미디어 | `media.Driver.Open`과 `media.Conn`의 메서드 | 연결 생성(`Open`)과 종료(`Close`. 그 연결이 낀 구독도 끝난다), 구독 추가(`Subscribe`), offer 생성(`CreateOffer`), ICE 재시작 표시(`RestartICE`. 다음 `CreateOffer`가 재시작한다), answer 적용(`ApplyAnswer`), ICE 후보 추가(`AddCandidate`), 음소거(`SetMuted`) |
| 미디어 → 시그널링 | `Open`에 넘기는 함수 | 연결 실패. 실패할 때마다 부르고, `Close` 뒤에도 불릴 수 있다 |

- `Subscribe`는 화자의 음성이 아직 도착하지 않았어도 송신 트랙을 바로 붙인다. 트랙은 입장과 퇴장 때만 바뀌므로, `signaling`이 그때 협상 상태 머신에 변화를 알려 `CreateOffer`를 호출한다.
- `CreateOffer`가 돌려주는 SDP에는 서버의 ICE 후보가 모두 들어 있다.

## 실행 방법

로컬 개발과 브라우저 계약 검증에는 `cmd/realtime-dev`를 띄운다. 티켓을 그대로 회원 ID로 쓰고 고정 참가자 목록(`m1`~`m4`)을 돌려주며, `/`에서 브라우저 시험 페이지를 함께 서빙한다. 면접 진행은 방을 만든 30초 뒤 시작하고, 착석 60초, 1·2·3부 각 5분으로 진행한다. 프로덕션용 `cmd/realtime`은 core 연동 시 추가한다.

```bash
cd services/realtime
go run ./cmd/realtime-dev
```

실행한 뒤 브라우저 탭 여러 개로 `http://localhost:8080/`을 열어 `m1`~`m4`로 면접방 입장·음성 통화·음소거·ICE 재시작·재접속을 시험할 수 있다.

주요 플래그:

- `-http` (기본 `127.0.0.1:8080`): HTTP/WebSocket 리슨 주소 (`/`, `/ws?ticket=<회원 ID>`)
- `-voice_udp` (기본 `127.0.0.1:50000`): 음성 UDP 리슨 주소
- `-voice_tcp` (기본 `127.0.0.1:50000`): 음성 ICE-TCP 리슨 주소
- `-origins` (기본 비어 있음): 쉼표로 구분된 허용 WebSocket Origin 패턴

### 브라우저 E2E 테스트

설치된 Google Chrome을 격리된 컨텍스트(시크릿)와 가짜 오디오 스트림으로 실행해 4인 순차·동시 통화, 음소거, WS 재연결, ICE 재시작, `answer-timeout`, `4009 REPLACED`, 퇴장 후 재입장, UDP 차단 시 ICE-TCP 폴백 시나리오를 자동 검증한다.

```bash
cd services/realtime/test/e2e
npm install
npm test          # 헤드리스 실행 (실패 시 npm run report로 트레이스 확인)
npm run test:headed
```
