# 면접방 설계

담당: happyhun | 최종 갱신: 2026-12-25

## 개요

실시간 서버가 브라우저의 WebSocket 연결을 받아 면접방에 들이고, 방마다 누가 들어와 있는지 관리한다. 음성 같은 방 안 기능은 이 연결과 참가자 정보를 그대로 쓴다. core는 접속 티켓과 참가자 목록만 준다.

## 목표와 비목표

**목표**

- 예약된 참가자만 방에 들어온다. 접속 인증은 [인증/인가 설계](auth.md)의 티켓으로, 참가 여부는 core의 참가자 목록으로 확인한다.
- 참가자는 방에 누가 있는지(닉네임, 역할, 아바타, 경력 구분, 참여 횟수)와 각자 지금 연결돼 있는지 안다(`MEM-05`, `MEM-07`, `MEM-08`).
- WebSocket이 잠깐 끊겨도 5분 안에 다시 붙으면 다시 입장하지 않고 이어진다(`INT-11`). 음성 연결도 그동안 유지된다.
- 방 안 기능은 WebSocket 하나 위에서 같은 메시지 형식으로 오간다.
- 상대 참가자에게 회원 ID를 보내지 않는다.

**비목표**

- 면접 진행(질문 넘기기, 피드백), 채팅, 아바타 움직임. 각 기능의 설계에서 정하고, 방 안 권한은 이 문서가 주는 역할로 판단한다. 진행 단계와 질문 출제는 [면접 진행 설계](interview.md), 아바타 움직임은 [공간 동기화 설계](space.md)에서 정했다
- 방 안 권한 표. [권한(인가) 모델 설계(#11)](https://github.com/depromeet/19th-team5-server/issues/11)에서 정한다
- 면접 종료 시각에 방을 강제로 닫는 일. [면접 진행 설계](interview.md)에서 닫지 않기로 정했다
- 강퇴. 인증/인가 설계와 같다
- 실시간 서버 여러 대와 방 상태 저장. 서버가 재시작하면 방이 모두 사라지고 클라이언트는 다시 입장한다. 출석 이력도 함께 사라지므로, 노쇼 판정 시각이 지난 뒤 재시작하면 이미 출석한 참가자도 `4010`으로 닫힌다

## 서버별 역할

- core (Kotlin): WebSocket 티켓 발급, 면접 시간표와 참가자 목록 제공(gRPC `GetInterview`)
- realtime (Go): WebSocket 연결과 티켓 검증, 면접방 상태(참가자, 연결 상태), 방 안 기능으로 메시지 전달

## 흐름

### 입장

```mermaid
sequenceDiagram
    participant B as 브라우저
    participant R as 실시간 서버
    participant C as core
    B->>C: ① POST /api/v1/auth/ws-ticket
    C-->>B: 티켓
    B->>R: ② GET /ws?ticket=티켓
    R-->>B: 101 업그레이드
    B->>R: ③ room.join (interviewId)
    R->>C: ④ GetInterview("interviews/{interviewId}") (방이 없을 때만)
    C-->>R: 시간표와 참가자 목록
    R-->>B: ⑤ room.joined (participantId)
    R-->>B: ⑥ room.participants (방의 모든 연결에)
```

1. 브라우저는 티켓을 받아 WebSocket을 연다(①②). 티켓 검증은 업그레이드 전에 끝난다(인증/인가 설계 "WebSocket 연결 (티켓)").
2. 연결이 열리면 `room.join`으로 들어갈 방을 고른다(③). 연결 하나는 방 하나에만 들어가고, `room.join`은 연결마다 한 번만 보낸다.
3. 메모리에 그 방이 없으면 core에서 시간표와 참가자 목록을 받아 방을 만든다(④). 음성·공간·면접 진행 방은 예약을 받은 뒤 만들고, 받지 못하면 만들지 않는다. 면접 진행 방에는 받은 시간표와 면접방 ID를 넘긴다(면접방 ID는 시연방인지 가리는 데 쓴다, [면접 진행 설계](interview.md) "시연방"). 방을 만드는 동안 들어온 다른 `room.join`은 기다렸다가 같은 목록으로 처리한다. 방이 이미 있으면 core에 다시 묻지 않는다. 자유방의 대기실만 예외다(「자유방의 대기실 조회」).
4. 예약자·방 상태·시각 검증을 아래 순서로 수행한다(시연방 `-demo_interview_ids`는 시각 차단과 `RecordAttendance` 호출 예외, [ADR-0052](../adr/0052-room-waiting-timeline-attendance-and-noshow-cancel.md)).
   - 목록에 없는 계정이거나 그런 면접이 없으면(`NOT_FOUND`, 형식이 틀린 ID의 `INVALID_ARGUMENT`) `4003 FORBIDDEN`으로 닫는다.
   - 취소·종료된 방(core의 `FAILED_PRECONDITION`, 메모리의 방이 이미 `FINISHED` 또는 `CANCELED`, 또는 `now >= start_time + duration`)이거나 대기실 오픈 전(`now < waiting_room_open_time`, `RSV-05`)이면 `4012 ROOM_NOT_OPEN`으로 닫는다. `RSV-05`("취소된 방은 취소 상태 최우선")에 따라 `4012`를 `4010`보다 먼저 검사한다.
   - 노쇼 판정 시각(`waiting_room_open_time + 10분`, `INT-01`) 이후에 출석 이력이 없거나 `SEATING`·`INTERVIEWING` 중 5분 유예 만료로 중도 이탈이 확정된 참가자(`INT-11`)면 `4010 NO_SHOW`로 닫는다. 판정 전에 마이크 체크를 마쳐 출석한 참가자는 중도 이탈이 확정되지 않은 한 이후에도 재입장할 수 있다. 출석 기록 중인 참가자도 입장시킨다.
   - 자유방(`RSV-12`)에는 노쇼 판정 시각이 없어 `4010`으로 닫지 않는다. 대기실에서 목록에 없는 계정이 들어오면 바로 닫지 않고 core를 다시 조회한다(「자유방의 대기실 조회」).
   - core가 응답하지 않거나 응답이 계약의 유효성 규칙을 어기면 `1013 Try Again Later`로 닫는다. 상태 코드 대응은 [RFC-0001](../rfc/0001-room-interview-grpc.md) 3절과 [ADR-0052](../adr/0052-room-waiting-timeline-attendance-and-noshow-cancel.md)를 따른다.
5. `room.joined`는 출석 기록을 기다리지 않는다. 비시연방에서 `room.completeMicCheck`를 받으면 core의 `RecordAttendance`를 비블로킹으로 호출한다(`INT-02`, [ADR-0061](../adr/0061-room-record-attendance-on-mic-check.md)). 출석 기록기가 없는 개발 서버(`realtime-dev`)는 호출 없이 바로 출석으로 둔다. 실패하면 지금 연결을 닫고(`FAILED_PRECONDITION` → `4012`, `NOT_FOUND`·`INVALID_ARGUMENT` → `4003`, 그 외 → `1013`) 참가자를 방에서 뺀다. 이미 출석했거나 기록 중이면 무시하고, 판정 시각 이후의 메시지와 종료·취소된 방의 메시지도 무시한다. 자유방은 판정 시각이 없고, 이미 출석했어도 다시 기록한다. 클라이언트는 응답을 받지 않으므로 테스트를 통과한 상태면 `room.joined`를 받을 때마다 다시 보낸다.
   - 판정 시각(`waiting_room_open_time + 10분`)에 출석하지 않은 참가자를 유예 중인 참가자까지 `4010 NO_SHOW`로 닫고 뺀다. 기록 중인 참가자는 남긴다(`INT-01`).
6. 들어온 참가자에게 방 참가자 ID를 알리고(⑤), 참가자 목록이 바뀌었으므로 방의 모든 연결에 새 목록을 보낸다(⑥).

`room.joined`를 받은 뒤에야 다른 기능의 메시지(`voice.join` 등)를 보낼 수 있다. 그 전에 보낸 메시지에는 `room.error`로 답한다.

### 참가자 ID와 참가자 목록

- 방 참가자 ID는 계정이 그 방에 처음 들어올 때 정하고, 방이 메모리에 있는 동안 바뀌지 않는다. 퇴장했다가 다시 들어와도 같은 ID를 받는다. 형식은 `p1`, `p2`처럼 방 안에서 들어온 순서대로 붙인다.
- 참가자 목록에는 지금 방에 있는 참가자만 넣는다. 연결된 참가자와 끊긴 뒤 유예 중인 참가자가 해당하고, 아직 들어오지 않았거나 나간 참가자는 넣지 않는다.
- 아바타는 core가 `GetInterview`로 돌려준 아바타 번호(`avatar_id`)를 10진 문자열로 바꿔 전달하고, 그 밖에는 해석하지 않는다. 면접관 아바타는 core가 `Avatar.IDS` 중 예약 ID로 골라 내려준다(`MEM-05`).
- 목록이 바뀔 때마다 바뀐 부분이 아니라 목록 전체를 방의 모든 연결에 보낸다.

| 상태 | 뜻 |
| --- | --- |
| `CONNECTED` | WebSocket이 연결돼 있다 |
| `RECONNECTING` | WebSocket이 끊겼고 유예 중이다. 음성 연결은 그대로 있다 |

### 끊김과 재접속

```mermaid
stateDiagram-v2
    state "연결됨 (CONNECTED)" as Connected
    state "유예 (RECONNECTING)" as Reconnecting

    [*] --> Connected : room.join
    Connected --> Reconnecting : WebSocket 끊김
    Reconnecting --> Connected : 5분 안에 room.join
    Connected --> [*] : room.leave
    Reconnecting --> [*] : 5분 지남
    Connected --> [*] : 노쇼 판정·출석 기록 실패
    Reconnecting --> [*] : 노쇼 판정·출석 기록 실패
```

- 실시간 서버는 10초마다 WebSocket ping을 보내고, 다음 ping을 보낼 때까지 pong이 없으면 연결이 끊긴 것으로 본다. 브라우저는 ping에 자동으로 pong을 보낸다. 10초는 초기값이다.
- 연결이 끊기면 참가자를 `RECONNECTING`으로 바꾸고 나머지 참가자에게 목록을 보낸다. 유예 중에 그 참가자에게 보낼 메시지는 버린다.
- 같은 계정이 5분 안에 같은 방으로 `room.join`을 보내면 `CONNECTED`로 돌아가고 같은 참가자 ID를 유지한다. 음성 서버에 다시 붙었다고 알리고, 음성 서버는 끊긴 동안 보내지 못한 offer와 다른 참가자의 현재 음소거 상태(`voice.muted`)를 다시 보낸다([음성 통화 설계](voice.md) "장애와 복구").
- 5분이 지나면 음성·공간·목록에서 정리한다. 시연방과 자유방은 어느 단계든 여기서 끝나고, 다시 들어올 수 있다.
- 정규방의 `WAITING`에서는 5분이 지나도 중도 이탈을 확정하지 않고 출석 이력을 유지하며(`INT-01`), `SEATING` 진입 시점에 아직 연결되지 않은 출석 참가자에 대해 그 시점부터 5분 중도 이탈 유예 타이머를 시작한다([ADR-0053](../adr/0053-room-five-minute-grace-dropout-and-finish.md)).
- 정규방의 `SEATING`·`INTERVIEWING` 중 5분 유예가 만료되면 중도 이탈을 확정해 이후 재입장을 `4010 NO_SHOW`로 차단하고 core에 `ReportDropout`을 비동기로 보고하며 면접 진행 방에 중도 이탈을 알린다(`INT-11`).
- 방이 `FINISHED` 또는 `CANCELED`로 전이하면 진행 중인 유예 타이머를 모두 정지·무효화하고 `RECONNECTING` 상태 참가자를 즉시 정리한다. 종료·취소 상태에서 연결이 끊기면 재접속이 불가능하므로 5분 유예를 걸지 않고 즉시 퇴장 처리한다.
- 연결이 끊기면 브라우저는 티켓을 새로 받아 다시 연결하고 `room.join`을 보낸다. 간격과 횟수는 인증/인가 설계의 재연결 규칙을 따른다.

### 자유방의 대기실 조회

자유방(`RSV-12`)이 `WAITING`이고 참가자가 있는 동안 `GetInterview`를 다시 부른다. 앞 응답을 처리하고 2초 뒤에 보내므로 한 방의 요청은 겹치지 않는다([ADR-0067](../adr/0067-room-poll-on-demand-room-while-waiting.md)).

| 응답 | 처리 |
| --- | --- |
| `start_time` 없음 | 예약자 목록을 새 목록으로 바꾼다 |
| `start_time` 있음 | 목록을 바꾼 뒤 면접을 시작하고(`SEATING`) 조회를 멈춘다 |
| `FAILED_PRECONDITION` (방 취소) | 연결을 모두 `4012`로 닫고 방을 지운다. `CancelInterview`는 보내지 않는다 |
| 그 밖의 오류 | 방을 유지하고 다음 주기에 다시 부른다 |

- 새 목록에서 빠졌거나 역할이 바뀐 참가자는 `4003`으로 닫고 방에서 뺀다. 프로필만 바뀐 참가자는 새 값으로 바꾸고 `room.participants`를 다시 보낸다.
- 목록에 없는 계정의 `room.join`은 보류하고 바로 조회한다. 진행 중인 조회가 있으면 끝난 직후 다시 조회한다. 그 응답에 `start_time`이 있으면 목록이 더 바뀌지 않으므로 다시 조회하지 않고 그 응답으로 처리한다. `room.join` 뒤에 시작한 조회에도 없으면 `4003`, 그 조회가 오류면 `1013`으로 닫는다.

### 같은 계정의 새 연결

같은 계정이 같은 방에 새 연결로 `room.join`을 보내면 새 연결이 이전 연결을 대신한다.

- 이전 연결이 아직 열려 있으면 `4009 REPLACED`로 닫는다. 새 탭을 연 경우와, 끊긴 연결을 서버가 아직 알아채지 못했는데 브라우저가 다시 붙은 경우가 해당한다.
- 참가자 ID와 음성 연결은 그대로 둔다. 기존 연결을 대신할 때도 음성 서버에 다시 붙음을 알려, 서버가 ping으로 끊김을 알아채기 전에 브라우저가 재접속해 유실된 offer가 있으면 다시 보낸다. 새 탭은 `voice.join`으로 음성 연결을 새로 만들고, 다시 붙은 같은 탭은 기존 음성 연결을 계속 쓴다. 교체되어 닫히는 이전 연결의 종료는 무시한다.
- `4009`를 받은 브라우저는 다시 연결하지 않고 자기 `RTCPeerConnection`을 닫는다. 다시 연결하면 두 탭이 서로를 계속 밀어낸다.

### 퇴장

- `room.leave`를 받으면 WebSocket을 `1000`으로 닫고 음성 서버·공간 동기화·참가자 목록에서 즉시 제거해 나머지 참가자에게 보낸다. 화면에서 나가기를 누른 경우다.
- 정규방의 `SEATING`·`INTERVIEWING` 중 `room.leave`를 받으면 참가자 목록에서는 빼되 내부 5분 유예 타이머를 시작한다(`INT-11`, [ADR-0053](../adr/0053-room-five-minute-grace-dropout-and-finish.md)). 5분 안에 다시 `room.join`하면 기존 참가자 ID로 복귀하고, 5분이 지나면 중도 이탈을 확정한다(`ReportDropout`, `4010 NO_SHOW` 차단, 면접 진행 중도 이탈 통지).

### 방의 수명

- 첫 `room.join`에서 방을 만들고, 목록에 남은 참가자와 출석 기록 중인 참가자가 없으면 방을 지운다. 참가자 목록은 방을 만들 때 한 번 받아 방이 지워질 때까지 쓴다. 자유방은 시작 전까지 목록을 다시 받는다.
- 예외로 정규방에서 출석자가 1명 이상이면 `FINISHED`·`CANCELED`에 들어가기 전까지 전원이 일시 이탈하거나 유예 상태여도 방을 지우지 않는다([ADR-0053](../adr/0053-room-five-minute-grace-dropout-and-finish.md)). 종료·취소 후 참가자가 모두 나가면 즉시 지운다. 출석 기록 중에 나간 참가자도 기록에 성공하면 출석자다. 아무도 출석하지 않은 방은 판정 시각에 참가자가 모두 빠져 `CANCELED` 보고 없이 지워질 수 있고, core의 노쇼 확정이 방을 취소한다([ADR-0055](../adr/0055-reservation-core-confirms-no-show-by-time.md)). 시연방은 기존대로 빈 방 즉시 삭제를 유지한다.
- 자유방은 `WAITING`에서 모두 나가면 출석자가 있어도 지우고, `SEATING`부터 종료까지는 비어도 지우지 않는다([ADR-0067](../adr/0067-room-poll-on-demand-room-while-waiting.md)).
- 방이 지워진 뒤 다시 들어오면 core에 목록을 다시 묻는다. 대기실 오픈 전과 면접 종료 뒤 차단은 realtime이 `waiting_room_open_time`·`start_time + duration`으로 판단한다([면접 진행 설계](interview.md)).

### 방 안 기능과의 경계

방 안 기능은 실시간 서버가 확인한 참가자 ID와 역할로만 참가자를 구분한다. 메시지를 보낸 사람은 payload가 아니라 메시지가 들어온 연결로 정한다.

| 보내는 쪽 → 받는 쪽 | 내용 |
| --- | --- |
| 실시간 서버 → 음성 서버 | 참가자 구독 그룹 설정(단계·역할 기준, `WAITING` 면접관 분리·`SEATING` 전원 확장), 퇴장(`room.leave`, 유예 만료, 노쇼 내보내기, 기록 실패), 끊김, 다시 붙음, 방 음성 종료(`FINISHED`·`CANCELED` 진입·서버 종료), 들어온 `voice.*` 메시지(종료·취소 뒤에는 무시) |
| 음성 서버 → 실시간 서버 | 참가자 한 명에게 보낼 `voice.*` 메시지 |
| 실시간 서버 → 공간 동기화 | 입장·재접속(`room.join`), 퇴장(`room.leave`, 유예 만료, 노쇼 내보내기, 기록 실패), 들어온 `space.*` 메시지 |
| 공간 동기화 → 실시간 서버 | 참가자 한 명에게 보낼 `space.*` 메시지 |
| 실시간 서버 → 면접 진행 | 그 방의 면접방 ID와 예약(시간표와 참가자 목록. core에서 받은 뒤 면접 진행 방을 만들며 넘기고, 예약 면접자 수는 목록에서 센다. 면접방 ID로 시연방인지 가린다), 입장·재접속(`room.join`, 참가자 ID·회원 ID·역할), 퇴장(`room.leave`, `WAITING`·시연방·자유방 유예 만료, 자유방의 예약 취소·역할 변경), 중도 이탈 확정(정규방의 `SEATING`·`INTERVIEWING` 5분 유예 만료), 자유방의 시작(시작 시각), 출석(마이크 체크 기록 성공), 출석 기록의 시작과 끝(노쇼 판정 보류·해제), 노쇼 내보내기와 기록 실패의 퇴장, 방 제거·서버 종료, 들어온 `interview.*` 메시지 |
| 면접 진행 → 실시간 서버 | 참가자 한 명에게 보낼 `interview.*` 메시지, 단계 전이 알림 |

음성 입장은 방 입장과 따로다. 브라우저는 `room.joined`를 받은 뒤 마이크 권한을 받고 `voice.join`을 보낸다.

## API

**WebSocket** (브라우저 ↔ realtime)

- 연결: `GET /ws?ticket=티켓`(인증/인가 설계). 다른 메서드는 티켓을 검증하기 전에 `405 Method Not Allowed`로 거절한다. 티켓은 검증에 성공하면 소모되기 때문이다.
- 메시지는 `type`과 `payload`로 이루어진 JSON이다. 타입 이름은 `<기능>.` 접두사 뒤에 camelCase로 쓴다(`room.join`, `voice.offer`). 실시간 서버는 접두사로 메시지를 그 기능에 넘긴다.
- 필드 이름, `payload` 생략과 `null`, 모르는 필드, 같은 이름이 두 번 나오는 객체를 다루는 규칙과 에러 형식은 음성 시그널링과 같다([ADR-0018](../adr/0018-voice-signaling.md)).

| 타입 | 방향 | payload | 용도 |
| --- | --- | --- | --- |
| `room.join` | 클라이언트 → 서버 | `interviewId` | 면접방에 들어가거나, 끊긴 뒤 다시 붙는다 |
| `room.leave` | 클라이언트 → 서버 | 없음 | 면접방에서 나간다 |
| `room.completeMicCheck` | 클라이언트 → 서버 | 없음 | 마이크 체크를 통과했다. 비시연방에서 출석을 기록한다 |
| `room.joined` | 서버 → 클라이언트 | `participantId` | 입장했고 내 참가자 ID가 무엇인지 |
| `room.participants` | 서버 → 클라이언트 | `participants` | 지금 방에 있는 참가자 전체 |
| `room.error` | 서버 → 클라이언트 | `reason`, `message`, `metadata` | 처리하지 못한 메시지. `reason`은 `INVALID_MESSAGE` |

| 필드 | 타입 | 설명 |
| --- | --- | --- |
| `interviewId` | string | 면접 ID. 필수이며 빈 문자열을 허용하지 않는다. core의 예약 데이터에서 정한 값이다 |
| `participantId` | string | 방 참가자 ID |
| `participants` | array | 참가자마다 `participantId`, `nickname`, `role`(`INTERVIEWER`, `INTERVIEWEE`), `avatar`(string), `careerLevel`(선택, `UNDER_1Y`·`Y1_TO_3`·`OVER_3Y`, 미입력 시 생략), `intervieweeCount`(int, 0 이상), `interviewerCount`(int, 0 이상), `state`(`CONNECTED`, `RECONNECTING`). 목록에 들어온 순서로 정렬한다. 퇴장했다가 다시 들어오면 참가자 ID는 그대로지만 맨 뒤에 온다 |

`room.error`의 `INVALID_MESSAGE`는 아래 경우에 보낸다. `metadata`에는 `cause`와 `field`가 있다.

| 경우 | `cause` | `field` |
| --- | --- | --- |
| JSON 형식 오류, 잘못된 UTF-8. 어느 기능의 메시지든 면접방이 봉투를 먼저 파싱하므로 여기서 걸린다 | `invalid-json` | 빈 문자열 |
| 같은 필드 이름이 두 번 나오는 객체(`payload` 안 포함) | `duplicate-field` | 빈 문자열 |
| 객체가 아닌 `payload` | `payload-not-object` | `/payload` |
| `room.*` 메시지의 필드 타입 오류 | `wrong-field-type` | 그 필드 |
| `room.*` 메시지의 필수 필드 누락(`interviewId` 누락·빈 문자열). 필드 이름의 대소문자가 다르면 누락으로 본다 | `missing-field` | `/payload/interviewId` |
| 접두사를 아는 기능이 없거나, `room.` 뒤의 타입을 모름 | `unknown-type` | `/type` |
| `room.joined`를 받기 전에 다른 메시지를 보냄 | `not-joined` | 빈 문자열 |
| 같은 연결에서 `room.join`을 또 보냄 | `already-joined` | 빈 문자열 |

**종료 코드**

RFC 6455 7.4.2절은 4000~4999를 애플리케이션끼리 미리 정해 쓰는 범위로 둔다. 4000번대는 뜻이 가까운 HTTP 상태 코드에 4000을 더해 붙인다.

| 코드 | 언제 | 브라우저가 할 일 |
| --- | --- | --- |
| `1000` | `room.leave` 뒤 | 없음 |
| `1001 Going Away` | 서버 종료 또는 재시작 | 재연결 규칙대로 다시 연결 |
| `1013 Try Again Later` | core가 면접 조회나 출석 기록에 응답하지 않거나, 면접 조회 응답이 유효성 규칙을 어김 | 재연결 규칙대로 다시 연결 |
| `4003 FORBIDDEN` | 참가자 목록에 없는 계정, 없는 면접, 출석 기록 때 예약이 없음 | 다시 연결하지 않음 |
| `4009 REPLACED` | 같은 계정의 새 연결이 대신함 | 다시 연결하지 않고 `RTCPeerConnection`을 닫음 |
| `4010 NO_SHOW` | 노쇼 판정 시각(`waiting_room_open_time + 10분`) 이후 미출석자의 입장, 판정 시각에 미출석인 접속자(`INT-01`), 또는 `SEATING`·`INTERVIEWING` 중 5분 유예 만료로 중도 이탈이 확정된 참가자의 재입장(`INT-11`) | 다시 연결하지 않음 |
| `4012 ROOM_NOT_OPEN` | 대기실 오픈 전, 면접 종료·취소됨(`RSV-05`, `4010`보다 우선), core가 출석 기록을 `FAILED_PRECONDITION`으로 거절 | 다시 연결하지 않음 |

`1013`은 RFC 6455가 아니라 IANA WebSocket Close Code Number Registry에 등록된 코드다. 그 밖의 이유로 끊기면(`1006` 등) 재연결 규칙대로 다시 연결한다.

**gRPC** (realtime → core)

- `GetInterview(name)`: 방 종류(`schedule_type`), 대기실 오픈 시각(`waiting_room_open_time`), 면접 시작 시각(`start_time`, 자유방은 시작 전 생략), 면접 전체 길이(`duration`), 참가자마다 회원 ID, 닉네임, 방 역할, 아바타 번호, 경력 구분, 면접자·면접관 참여 횟수를 돌려준다. 계약은 [`proto/`](../../proto/)에 두고, 결정은 [RFC-0001](../rfc/0001-room-interview-grpc.md)과 [ADR-0052](../adr/0052-room-waiting-timeline-attendance-and-noshow-cancel.md)에 있다. 인증은 인증/인가 설계 "방 역할 받아오기 (gRPC)"를 따른다.
- `RecordAttendance(name, member_id, attend_time)`: 비시연방에서 마이크 체크 완료를 받으면 호출해 출석을 기록한다(멱등, fail-closed). `attend_time`은 완료를 받은 시각이다.
  - 자유방은 이미 출석한 참가자가 다시 보내도 부른다. 취소하고 다시 예약한 사람의 새 예약에도 출석을 남긴다.
- `ReportDropout(name, member_id, dropout_time)`: 정규방의 `SEATING`·`INTERVIEWING` 중 5분 유예가 만료되어 중도 이탈이 확정되면 비동기로 core에 보고한다.
- `FinishInterview(name, finish_time)`: 비시연방이 정상 종료 또는 면접관 조기 종료로 `FINISHED`에 들어가면 실제 종료 시각을 비동기로 core에 보고한다.
- `CancelInterview(name, reason, cancel_time)`: 정규방에서 노쇼 판정 인원 미달(`INSUFFICIENT_PARTICIPANTS`)이나 진행 중 한쪽 역할 0명(`ROLE_EMPTY`)으로 방이 취소되면 비동기로 core에 보고한다.
- `FinishInterview`와 `CancelInterview`는 실패하면 5초 뒤에 다시 보낸다. 모두 5번까지 보내고, 서버가 종료 중이면 다시 보내지 않는다. core는 같은 보고를 여러 번 받아도 한 번만 반영한다.

## 관련 결정

- [ADR-0006: 방 역할은 토큰에 넣지 않고 예약 데이터에서 받는다](../adr/0006-auth-room-role-from-reservation.md)
- [ADR-0007: WebSocket은 일회용 티켓으로 인증한다](../adr/0007-auth-websocket-ticket.md)
- [ADR-0018: 음성 시그널링은 서버만 offer를 만들고 W3C 이름과 AIP-193 에러 형식을 쓴다](../adr/0018-voice-signaling.md)
- [ADR-0020: 면접방 입장은 연결 뒤 메시지로 하고, 참가자 목록은 바뀔 때마다 전체를 보낸다](../adr/0020-room-join-by-message-and-send-whole-list.md)
- [ADR-0021: 실시간 서버 WebSocket은 coder/websocket을 쓴다](../adr/0021-realtime-use-coder-websocket.md)
- [ADR-0030: 실시간 서버는 core의 `GetInterview` 하나로 면접 시간표와 참가자 목록을 받는다](../adr/0030-room-get-interview-over-grpc.md)
- [ADR-0031: 실시간 서버는 JWKS 캐시를 직접 짜고, 면접 진행 방은 core 예약을 받은 뒤 만든다](../adr/0031-realtime-own-jwks-cache-and-start-interview-after-reservation.md)
- [ADR-0051: 음성 시그널링은 도메인 중립 구독 그룹으로 대기실 음성을 분리하고, 면접 종료 시 음성 연결을 즉시 닫는다](../adr/0051-voice-group-subscription-and-close-on-finish.md)
- [ADR-0052: 대기실 타임라인·노쇼 차단·출석 기록과 확장 gRPC 계약을 realtime에 도입한다](../adr/0052-room-waiting-timeline-attendance-and-noshow-cancel.md)
- [ADR-0061: 마이크 체크 완료를 받아 출석을 기록한다](../adr/0061-room-record-attendance-on-mic-check.md)
- [ADR-0053: 5분 재접속 유예·중도 이탈 방 취소와 면접 종료 통지를 realtime에 도입한다](../adr/0053-room-five-minute-grace-dropout-and-finish.md)
