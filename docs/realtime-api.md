# 실시간 서버 API 명세 (WebSocket · WebRTC)

프론트엔드가 실시간 서버(`realtime`)와 연동할 때 참고하는 WebSocket·WebRTC 명세입니다.

- 입·퇴장 가능 시각, 노쇼 판정, 5분 유예, 환불 같은 비즈니스 규칙은 [서비스 정책](policy.md)을 따릅니다.
- WebSocket 티켓 발급 등 core REST API 상세는 core API 문서를 참고하세요.
- 로컬 실행·환경 변수·배포 절차는 [services/realtime/README.md](../services/realtime/README.md)와 [DEPLOY.md](../DEPLOY.md)에 있습니다.

## 1. 연결 시퀀스

클라이언트는 core에서 일회용 티켓을 발급받아 WebSocket을 열고, `room.join`으로 면접방에 입장합니다. 입장하면 방·공간·면접 진행 스냅샷을 순서대로 받습니다. 음성 통화(`voice.join`)는 `room.joined`를 받은 뒤 마이크 권한을 얻어 따로 시작합니다.

```mermaid
sequenceDiagram
    participant FE as 프론트엔드 (브라우저)
    participant Core as core 서버
    participant RT as realtime 서버

    FE->>Core: 1. POST /api/v1/auth/ws-ticket (Bearer 액세스 토큰)
    Core-->>FE: 30초 일회용 JWT 티켓

    FE->>RT: 2. GET /ws?ticket=<티켓> (WebSocket 업그레이드)
    RT-->>FE: 101 Switching Protocols

    FE->>RT: 3. room.join { interviewId }
    RT-->>FE: room.joined { participantId }
    RT-->>FE: room.participants { participants } (방 전체 브로드캐스트)
    RT-->>FE: space.state { avatars }
    RT-->>FE: interview.state { stage, serverTime, ... }

    Note over FE: 마이크 권한을 받은 뒤 음성 참여
    FE->>RT: 4. voice.join
    RT-->>FE: voice.offer { sdp, offerId } (서버 ICE 후보 포함)
    FE->>RT: voice.answer { sdp, offerId }
    FE-->>RT: voice.candidate { candidate, ... } (수집 끝: candidate="")
    Note over FE,RT: ICE 연결(UDP / ICE-TCP) · DTLS 완료 → 음성 통화 시작

    Note over FE,RT: 5. 면접 진행 중 실시간 교환
    FE-->>RT: space.move / voice.setMuted / interview.sit / interview.askQuestion / interview.advanceStage
    RT-->>FE: space.moved / voice.muted / interview.state / voice.offer (재협상)

    FE->>RT: 6. room.leave (또는 면접 FINISHED / CANCELED)
    RT-->>FE: WebSocket Close 1000 (room.leave 시)
```

## 2. 인증 · 세션 정책

### 티켓 발급과 연결

| 항목 | 내용 |
| --- | --- |
| 발급 API | `POST /api/v1/auth/ws-ticket` (`Authorization: Bearer <액세스 토큰>`, 요청 본문 없음) |
| 응답 형식 | `{ "ticket": "<JWT>", "expiresIn": 30 }` |
| 티켓 규격 | RS256 서명 JWT (`typ: ws-ticket+jwt`), 유효 시간 30초, 일회용(`jti` 재사용 불가) |
| 접속 주소 | 로컬 `ws://localhost:8081/ws?ticket=<티켓>`, 개발·운영 `wss://<호스트>/ws?ticket=<티켓>` (`GET` 외 메서드는 `405 Method Not Allowed`) |
| 검증 실패 | 업그레이드 전 HTTP `401 Unauthorized`로 거절 (브라우저 `onclose`에는 `1006`으로 보임) |

WebSocket이 한 번 연결되면 티켓이나 액세스 토큰이 만료돼도 연결을 끊지 않습니다. 다만 티켓은 일회용이므로 재연결할 때마다 새로 발급받아야 합니다. 입·퇴장 가능 시각, 노쇼 판정(대기실 오픈 + 10분), 중도 이탈, 환불 기준은 [서비스 정책](policy.md)을 참고하세요.

### 연결 유지와 재연결

서버는 10초마다 WebSocket Ping을 보냅니다. 브라우저는 자동으로 Pong을 응답하며, 다음 Ping까지 Pong이 오지 않으면 서버가 연결을 끊습니다.

WebSocket이 끊기면 참가자 상태가 `RECONNECTING`으로 바뀌고, 5분 동안 참가자 ID와 음성 연결(`RTCPeerConnection`), 아바타 위치가 유지됩니다.

- 5분 안에 티켓을 새로 받아 다시 연결하고 같은 방으로 `room.join`을 보내면 `CONNECTED`로 복귀합니다. 복귀하면 서버가 방·공간·면접 진행 스냅샷과 대기 중이던 `voice.offer`, 같은 구독 그룹 전원의 `voice.muted`를 다시 보내 줍니다.
- 같은 탭에서 네트워크 끊김(`1006` 등) 후 5분 유예 안에 재접속할 때는 `room.join`만 보내세요. 서버가 기존 음성 연결을 유지하므로 **`voice.join`은 다시 보내지 않고 기존 `RTCPeerConnection`을 그대로 씁니다.**
- 반대로 서버 재시작(`1001`), `voice.error`(`CONNECTION_FAILED`), 또는 새 탭 접속에서는 새 `RTCPeerConnection`을 만들고 `voice.join`을 다시 보내야 합니다.
- 일반 방(시연방 제외)의 `SEATING`·`INTERVIEWING` 중에 5분 유예가 끝나면 중도 이탈이 확정되어 이후 재입장이 `4010 NO_SHOW`로 차단됩니다.
- `FINISHED`·`CANCELED` 상태에서는 5분 유예가 없으며, 연결이 끊기면 즉시 퇴장 처리됩니다.

재연결 대상 코드(`1001`, `1006`, `1013` 등)로 끊겼을 때는 티켓을 새로 받아 지수 백오프(예: 1초 → 2초 → 4초 + 무작위 지연, 최대 재시도 횟수 제한)로 다시 연결하세요. 티켓 발급이 HTTP `401`이면 액세스 토큰을 재발급하고, 그것도 실패하면 로그인 화면으로 보냅니다.

### 중복 탭 접속 (`4009 REPLACED`)

같은 계정이 새 탭에서 같은 방에 `room.join`하면 기존 탭의 연결이 `4009 REPLACED`로 닫힙니다. `4009`를 받은 기존 탭은 **재연결하지 말고 `RTCPeerConnection`을 닫아야 합니다.** 재연결하면 두 탭이 서로를 계속 밀어냅니다.

## 3. Close Code · 에러 표

### WebSocket Close Code

| 코드 | Reason | 발생 원인 | FE 권장 동작 |
| --- | --- | --- | --- |
| `1000` | - | 클라이언트가 `room.leave`를 보내 정상 퇴장 | 정리 후 종료 (재연결 안 함) |
| `1001` | `server shutting down` | 서버 종료 또는 재시작 | 티켓 재발급 후 백오프 재연결 → `room.join` → `voice.join`. 출석 이력도 사라지므로 노쇼 판정 시각이 지났으면 이미 출석한 참가자도 `4010`으로 닫힐 수 있음 |
| `1006` | (브라우저 생성) | 업그레이드 전 `401`(티켓 만료·무효), 네트워크 단절 | 티켓 재발급 후 백오프 재연결 (티켓 발급 `401`이면 토큰 갱신 후 재시도, 실패 시 로그인 이동) |
| `1009` | `Message Too Big` | 메시지 크기가 32,768바이트 초과 | 메시지 길이를 줄여 전송 (예: 질문 200자 이내 제한) 후 재연결 |
| `1013` | `Try Again Later` | core 조회 일시 장애 또는 응답 계약 위반 | 티켓 재발급 후 백오프 재시도 |
| `4003` | `FORBIDDEN` | 예약자 목록에 없는 계정 또는 없는 면접 | 재연결 금지 · 안내 모달 후 이전 화면으로 이동 |
| `4009` | `REPLACED` | 같은 계정의 새 연결(새 탭 등)이 기존 연결을 대신함 | 재연결 금지 · `RTCPeerConnection` 종료 · 다른 탭에서 접속됨 안내 |
| `4010` | `NO_SHOW` | 노쇼 판정 시각(대기실 오픈 + 10분) 이후 미출석 입장, 또는 5분 유예 만료 중도 이탈 후 재입장 | 재연결 금지 · 노쇼/중도 이탈 안내 후 이동 |
| `4012` | `ROOM_NOT_OPEN` | 대기실 오픈 전, 면접 종료·취소됨 (`4010`보다 우선) | 재연결 금지 · 입장 불가 안내 모달 후 이동 |

### 앱 레벨 에러 (`*.error`)

처리할 수 없는 클라이언트 메시지는 WebSocket을 닫지 않고, 보낸 사람에게만 도메인별 에러 메시지(`room.error`, `voice.error`, `space.error`, `interview.error`)로 응답합니다.

```json
{
  "type": "interview.error",
  "payload": {
    "reason": "FAILED_PRECONDITION",
    "message": "the interview stage has changed; check the latest interview.state and send it again if still needed",
    "metadata": {
      "cause": "stage-mismatch"
    }
  }
}
```

- `reason`: `UPPER_SNAKE_CASE` 상수입니다. 프론트엔드 에러 분기는 이 값으로 처리하세요.
- `message`: 개발자용 영어 메시지입니다. 문구가 바뀔 수 있으므로 파싱하지 마세요.
- `metadata`: 문자열 맵입니다. 모든 에러에 `cause`가 들어가며, `INVALID_MESSAGE`에는 잘못된 필드의 JSON Pointer `field`(없으면 `""`)가 함께 들어갑니다.
- 메시지 최상위(`type`·`payload`) 형식 오류(잘못된 JSON·UTF-8, 중복 키, 객체가 아닌 `payload`)와 `room.joined` 전에 보낸 메시지는 도메인과 관계없이 항상 `room.error`로 응답합니다. 로비(`/ws/lobby`)의 형식 오류는 `lobby.error`로 응답합니다.

| 에러 타입 | `reason` | 주요 `metadata.cause` | FE 권장 동작 |
| --- | --- | --- | --- |
| `room.error` | `INVALID_MESSAGE` | `invalid-json`, `duplicate-field`, `payload-not-object`, `wrong-field-type`, `missing-field`, `unknown-type`, `not-joined`, `already-joined` | 요청 형식과 전송 순서(`room.joined` 이후 전송) 확인 |
| `voice.error` | `INVALID_MESSAGE` | `unknown-type`, `wrong-field-type`, `missing-field`, `invalid-field-value` | 시그널링 메시지 형식 확인 |
| `voice.error` | `CONNECTION_FAILED` | `open-connection`, `create-offer`, `apply-answer`, `answer-timeout` | 기존 `RTCPeerConnection`을 닫고 새로 만들어 `voice.join` 재전송 |
| `space.error` | `INVALID_MESSAGE` | `unknown-type`, `wrong-field-type`, `missing-field`, `invalid-field-value` | 좌표 범위(`x`, `z`, `yawRad`)와 `pose` 값 확인 |
| `interview.error` | `INVALID_MESSAGE` | `unknown-type`, `wrong-field-type`, `missing-field`, `invalid-field-value` | 요청 필드와 질문 문구(공백·200자 제한) 확인 |
| `interview.error` | `PERMISSION_DENIED` | `role-not-allowed` | 역할(`INTERVIEWER`/`INTERVIEWEE`)에 맞는 버튼만 노출 |
| `interview.error` | `FAILED_PRECONDITION` | `stage-mismatch`, `invalid-stage`, `invalid-target`, `question-pending` | 최신 `interview.state` 기준으로 UI 동기화 (`SEATING` 60초 만료 직후 `interview.sit`의 `invalid-stage`는 무시 가능) |
| `interview.error` | `UNAVAILABLE` | `core-unavailable` | 질문 저장 일시 실패 안내 후 재시도 허용 |

## 4. 메시지 명세

### 공통 규칙

- 모든 메시지는 `{ "type": "<도메인>.<camelCase>", "payload": { ... } }` 형태의 JSON 텍스트 프레임입니다.
- 필드 이름은 대소문자를 구분합니다. 같은 키가 중복된 JSON 객체나 잘못된 UTF-8은 `room.error`(`INVALID_MESSAGE`)로 거절합니다.
- `payload`를 생략하거나 `null`로 보내면 빈 객체(`{}`)로 처리합니다. payload가 없는 메시지는 `{ "type": "room.leave" }`처럼 보내도 됩니다.
- 모르는 필드는 무시합니다.
- 서버가 내려주는 참가자 식별자는 회원 ID가 아니라 방 내부에서 부여한 `participantId`(예: `"p1"`, `"p2"`)입니다.
- `room.joined`를 받기 전에 보낸 다른 메시지는 `room.error`(`not-joined`)로 거절합니다.

### 4.1 면접방 (`room.*`)

| 타입 | 방향 | payload | 설명 |
| --- | --- | --- | --- |
| `room.join` | FE → 서버 | `interviewId` | 면접방 입장 또는 끊김 후 재접속 (연결당 1회) |
| `room.leave` | FE → 서버 | 없음 | 면접방 정상 퇴장 (서버가 `1000`으로 연결 종료) |
| `room.joined` | 서버 → FE | `participantId` | 입장 완료 및 본인 참가자 ID (본인에게만 전송) |
| `room.participants` | 서버 → FE | `participants` | 현재 방 참가자 전체 목록 (변경 시 방 전체 브로드캐스트) |
| `room.error` | 서버 → FE | `reason`, `message`, `metadata` | 공통 형식 및 `room.*` 처리 오류 (보낸 사람에게만 전송) |

주요 필드는 다음과 같습니다.

- `interviewId` (`string`, 필수): core 예약 데이터의 면접방 ID 문자열입니다.
- `participantId` (`string`): 방 안에서 부여된 참가자 ID입니다. 방이 메모리에 남아 있는 동안 재입장해도 같은 ID를 받습니다.
- `participants` (`array`): 방에 들어온 순서대로 정렬된 참가자 목록입니다. 각 항목은 `{ participantId, nickname, role, avatar, careerLevel?, intervieweeCount, interviewerCount, state }`로 구성됩니다.
  - `role`: `"INTERVIEWER"` 또는 `"INTERVIEWEE"`
  - `avatar`: 아바타 번호 10진 문자열 (`"1"` 또는 `"2"`). 면접관은 예약 ID 기준으로 고정 선택된 외형이 내려갑니다(`MEM-05`)
  - `careerLevel`? (`string`): 경력 구분(`"UNDER_1Y"`, `"Y1_TO_3"`, `"OVER_3Y"`). 미입력 시 필드가 생략됩니다(`MEM-06`, `MEM-07`)
  - `intervieweeCount` (`number`): 끝난 출석 면접의 면접자 참여 횟수 (0 이상 정수, `MEM-08`)
  - `interviewerCount` (`number`): 끝난 출석 면접의 면접관 참여 횟수 (0 이상 정수, `MEM-08`)
  - `state`: `"CONNECTED"` 또는 `"RECONNECTING"` (5분 유예 중)

방 입장 (`FE → 서버`):

```json
{
  "type": "room.join",
  "payload": {
    "interviewId": "31"
  }
}
```

입장 완료 (`서버 → FE`):

```json
{
  "type": "room.joined",
  "payload": {
    "participantId": "p1"
  }
}
```

참가자 전체 목록 (`서버 → FE`):

```json
{
  "type": "room.participants",
  "payload": {
    "participants": [
      {
        "participantId": "p1",
        "nickname": "면접관A",
        "role": "INTERVIEWER",
        "avatar": "1",
        "careerLevel": "OVER_3Y",
        "intervieweeCount": 1,
        "interviewerCount": 3,
        "state": "CONNECTED"
      },
      {
        "participantId": "p2",
        "nickname": "면접자B",
        "role": "INTERVIEWEE",
        "avatar": "2",
        "intervieweeCount": 0,
        "interviewerCount": 0,
        "state": "RECONNECTING"
      }
    ]
  }
}
```

### 4.2 음성 시그널링 (`voice.*`)

| 타입 | 방향 | payload | 설명 |
| --- | --- | --- | --- |
| `voice.join` | FE → 서버 | 없음 | 현재 면접방 음성 참여 (마이크 권한을 받은 뒤 전송) |
| `voice.leave` | FE → 서버 | 없음 | 음성 연결 종료 |
| `voice.offer` | 서버 → FE | `sdp`, `offerId` | 서버가 만든 SDP offer (서버 ICE 후보 포함) |
| `voice.answer` | FE → 서버 | `sdp`, `offerId` | 받은 `voice.offer`와 같은 `offerId`로 SDP answer 응답 |
| `voice.candidate` | FE → 서버 | `candidate`, `sdpMid`, `sdpMLineIndex`, `usernameFragment` | 클라이언트 ICE 후보 (수집이 끝나면 `candidate: ""` 전송) |
| `voice.restartIce` | FE → 서버 | 없음 | 클라이언트가 네트워크 단절을 먼저 감지했을 때 ICE 재시작 offer 요청 |
| `voice.setMuted` | FE → 서버 | `muted` | 본인 음소거 설정 (`true`: 음소거, `false`: 해제) |
| `voice.muted` | 서버 → FE | `participantId`, `muted` | 같은 구독 그룹 참가자의 음소거 상태 알림 |
| `voice.error` | 서버 → FE | `reason`, `message`, `metadata` | 음성 시그널링·연결 오류 (`INVALID_MESSAGE`, `CONNECTION_FAILED`) |

- `voice.join` 전에 보낸 `voice.answer`, `voice.candidate`, `voice.restartIce`, `voice.setMuted`, `voice.leave`는 무시됩니다.
- `offerId`는 1 이상의 정수여야 하며, 1 미만이거나 빠지면 `voice.error`(`invalid-field-value`)를 받습니다.
- `voice.candidate`에서 `candidate`는 필수이므로 수집이 끝날 때도 `candidate: ""` 필드를 빼면 안 됩니다. `candidate`가 빈 문자열이 아닌데 `sdpMid`와 `sdpMLineIndex`가 둘 다 `null`이면 `voice.error`(`missing-field`)를 받습니다.
- `FINISHED`·`CANCELED` 단계로 넘어가면 방의 모든 음성 연결이 즉시 닫히고, 이후 들어오는 `voice.*` 메시지는 무시됩니다.

서버 Offer (`서버 → FE`):

```json
{
  "type": "voice.offer",
  "payload": {
    "sdp": "v=0\r\n...",
    "offerId": 1
  }
}
```

클라이언트 Answer (`FE → 서버`):

```json
{
  "type": "voice.answer",
  "payload": {
    "sdp": "v=0\r\n...",
    "offerId": 1
  }
}
```

ICE 후보 수집 종료 (`FE → 서버`):

```json
{
  "type": "voice.candidate",
  "payload": {
    "candidate": "",
    "sdpMid": "0",
    "sdpMLineIndex": 0,
    "usernameFragment": null
  }
}
```

음소거 설정 (`FE → 서버`)과 상태 알림 (`서버 → FE`):

```json
{
  "type": "voice.setMuted",
  "payload": {
    "muted": true
  }
}
```

```json
{
  "type": "voice.muted",
  "payload": {
    "participantId": "p2",
    "muted": true
  }
}
```

### 4.3 아바타 공간 동기화 (`space.*`)

| 타입 | 방향 | payload | 설명 |
| --- | --- | --- | --- |
| `space.move` | FE → 서버 | `x`, `z`, `yawRad`, `pose` | 내 아바타의 위치·방향·자세 보고 |
| `space.moved` | 서버 → FE | `participantId`, `x`, `z`, `yawRad`, `pose` | 보낸 참가자를 제외한 다른 참가자에게 변경 전달 |
| `space.state` | 서버 → FE | `avatars` | 입장·재접속 시 방 참가자들의 마지막 아바타 스냅샷 (본인에게만 전송) |
| `space.error` | 서버 → FE | `reason`, `message`, `metadata` | 형식·범위 오류 (`INVALID_MESSAGE`) |

주요 필드와 제약은 다음과 같습니다.

- `x`, `z` (`number`, 필수): 아바타 평면 좌표입니다. 허용 범위는 `[-100, 100]`이며 `NaN`, `Infinity`는 허용하지 않습니다.
- `yawRad` (`number`, 필수): 아바타가 바라보는 방향(라디안)입니다. 허용 범위는 `[-2π, 2π]`이며, `[-π, π]`나 `[0, 2π)`로 정규화해 보내는 것을 권장합니다.
- `pose` (`string`, 필수): `"STAND"` 또는 `"SIT"`입니다. 나중에 값이 추가될 수 있으므로 모르는 값이 와도 오류가 나지 않게 기본 자세로 처리하세요.
- `avatars` (`array`): 위치를 한 번 이상 보고한 참가자만 담기며 `participantId` 오름차순으로 정렬됩니다. 보고된 참가자가 없으면 `[]`입니다.
- 참가자마다 초당 20토큰(최대 burst 5)의 전송 빈도 제한이 걸려 있습니다. 제한을 넘은 메시지는 `space.error` 없이 무시됩니다.
- `space.*`에는 별도 퇴장 메시지가 없으므로, `room.participants` 목록에서 사라진 참가자를 기준으로 아바타를 제거하세요.

이동 보고 (`FE → 서버`):

```json
{
  "type": "space.move",
  "payload": {
    "x": 2.5,
    "z": -1.2,
    "yawRad": 1.57,
    "pose": "STAND"
  }
}
```

입장 스냅샷 (`서버 → FE`):

```json
{
  "type": "space.state",
  "payload": {
    "avatars": [
      {
        "participantId": "p1",
        "x": 2.5,
        "z": -1.2,
        "yawRad": 1.57,
        "pose": "STAND"
      }
    ]
  }
}
```

### 4.4 면접 진행 (`interview.*`)

단계(`stage`)와 기준 시각은 서버가 정합니다. 일반 방은 `WAITING` → `SEATING` → `INTERVIEWING` → `FINISHED` 순으로 진행되며, 노쇼 인원 미달(`WAITING`)이나 진행 중 한쪽 역할이 0명이 되면(`SEATING`·`INTERVIEWING`) `CANCELED`로 끝납니다.

시연방(서버 설정으로 지정한 테스트·시연용 방)은 시작 시각과 무관하게 항상 `WAITING`으로 시작하며, 타이머 없이 면접관이 `interview.advanceStage`를 보내면 바로 `SEATING`으로 넘어갑니다.

| 타입 | 방향 | 권한 | payload | 설명 |
| --- | --- | --- | --- | --- |
| `interview.sit` | FE → 서버 | `INTERVIEWEE` | 없음 | `SEATING` 단계에서 착석 보고 (중복 전송은 무시) |
| `interview.advanceStage` | FE → 서버 | `INTERVIEWER` | `expectedStage` | 면접 조기 종료(`INTERVIEWING` → `FINISHED`), 시연방 시작(`WAITING` → `SEATING`) |
| `interview.askQuestion` | FE → 서버 | `INTERVIEWER` | `targetParticipantId`, `text` | `INTERVIEWING` 단계에서 면접자 한 명에게 질문 출제 |
| `interview.state` | 서버 → FE | - | `stage`, `serverTime`, `stageStartTime`, `stageEndTime`?, `seatedParticipantIds`, `autoSeated`, `currentQuestion`?, `cancelReason`? | 입장·재접속 스냅샷(본인에게만 전송) 및 단계·착석·질문 변경 시 방 전체 브로드캐스트 |
| `interview.error` | 서버 → FE | - | `reason`, `message`, `metadata` | 검증·권한·단계·저장 오류 (보낸 사람에게만 전송) |

주요 필드는 다음과 같습니다.

- `stage` / `expectedStage` (`string`): `"WAITING"`, `"SEATING"`, `"INTERVIEWING"`, `"FINISHED"`, `"CANCELED"` 중 하나입니다.
- `serverTime`, `stageStartTime`, `stageEndTime`? (`string`): RFC 3339 UTC 밀리초 3자리 고정 형식입니다(예: `"2026-12-05T13:01:00.000Z"`).
  - 남은 시간은 클라이언트 시계 오차(`Date.parse(serverTime) - Date.now()`)를 보정해 `stageEndTime`까지 계산하세요.
  - `stageEndTime`은 `FINISHED`, `CANCELED`, 시연방의 `WAITING`에서는 생략됩니다.
- `seatedParticipantIds` (`string[]`): 착석한 참가자의 `participantId` 오름차순 목록입니다. `SEATING`에 들어가면 방에 있는 면접관은 자동 착석되며, 출석 면접자 전원이 착석하거나 60초가 지나면 `INTERVIEWING`으로 넘어갑니다. `INTERVIEWING`부터는 이 목록과 무관하게 모든 참가자를 자리에 앉혀 표시하세요.
- `autoSeated` (`boolean`): 60초 만료로 `INTERVIEWING`에 들어갔으면 `true`이며, 이후 `FINISHED`까지 유지됩니다.
- `currentQuestion`? (`object`): 지금 질문이 있을 때만 포함됩니다. `{ questionId?, targetParticipantId, interviewerParticipantId, text, askTime }` 구조입니다.
  - `text`는 공백만 넣을 수 없고 1~200자 제한이 있습니다. 일반 방에서는 core에 저장한 뒤 `questionId`와 함께 브로드캐스트됩니다(시연방에서는 `questionId` 생략).
  - 대상이나 출제한 면접관이 나중에 퇴장해도 지금 질문은 유지되므로 `room.participants`에 없는 ID가 들어 있을 수 있습니다.
- `cancelReason`? (`string`): `CANCELED` 단계에서만 포함됩니다. `"INSUFFICIENT_PARTICIPANTS"`(노쇼 인원 미달) 또는 `"ROLE_EMPTY"`(진행 중 한쪽 역할 0명)입니다.

질문 출제 (`FE → 서버`):

```json
{
  "type": "interview.askQuestion",
  "payload": {
    "targetParticipantId": "p2",
    "text": "가장 기억에 남는 트러블슈팅 경험을 말씀해 주세요."
  }
}
```

면접 진행 상태 (`서버 → FE`):

```json
{
  "type": "interview.state",
  "payload": {
    "stage": "INTERVIEWING",
    "serverTime": "2026-12-05T13:01:00.000Z",
    "stageStartTime": "2026-12-05T13:00:35.000Z",
    "stageEndTime": "2026-12-05T13:30:00.000Z",
    "seatedParticipantIds": ["p1", "p2"],
    "autoSeated": false,
    "currentQuestion": {
      "questionId": "104",
      "targetParticipantId": "p2",
      "interviewerParticipantId": "p1",
      "text": "가장 기억에 남는 트러블슈팅 경험을 말씀해 주세요.",
      "askTime": "2026-12-05T13:01:00.000Z"
    }
  }
}
```

## 5. WebRTC 연결 규격

### 단방향 시그널링과 재협상

offer는 항상 서버만 만들고, 클라이언트는 `voice.offer`를 받은 뒤 `voice.answer`만 보냅니다.

1. `voice.join`을 보내기 전에 마이크 권한을 먼저 받아 둡니다.
2. 첫 `voice.offer`를 받으면 `setRemoteDescription`으로 적용한 뒤 로컬 오디오 트랙을 `addTrack`으로 붙이고, `createAnswer` → `setLocalDescription` → `voice.answer` 순으로 응답합니다.
3. 이후 참가자 입·퇴장이나 구독 그룹 확장(`WAITING` → `SEATING`)으로 트랙이 바뀌면 서버가 새 `voice.offer`를 보냅니다. 이때는 **`addTrack`을 다시 호출하지 않고** `setRemoteDescription` → `createAnswer` → `setLocalDescription` → `voice.answer`만 수행합니다.

모든 `voice.offer`에는 참가자마다 1부터 1씩 늘어나는 `offerId`가 붙습니다. `voice.answer`에는 반드시 같은 `offerId`를 실어야 하며, 마지막 `offerId`와 다른 answer는 버려집니다. offer를 보낸 뒤 10초 안에 answer가 오지 않거나 적용에 실패하면 서버가 연결을 닫고 `voice.error`(`CONNECTION_FAILED`)를 보냅니다.

**첫 연결 흐름**

```mermaid
sequenceDiagram
    participant App as 프론트엔드 앱
    participant PC as 브라우저 RTCPeerConnection
    participant RT as realtime 서버

    Note over App: 1. 마이크 권한 획득<br/>getUserMedia({ audio: true })
    App->>PC: new RTCPeerConnection()
    App->>RT: voice.join
    RT-->>App: voice.offer { sdp, offerId: 1 }<br/>(서버 UDP·ICE-TCP 후보 포함)

    App->>PC: setRemoteDescription({ type: "offer", sdp })
    PC-->>App: ontrack (stream.id === 화자 participantId)
    Note over App,PC: 2. 첫 offer에서만 로컬 오디오 트랙 부착
    App->>PC: addTrack(audioTrack, localStream)
    App->>PC: createAnswer() → setLocalDescription(answer)
    App->>RT: voice.answer { sdp, offerId: 1 } (10초 이내)

    PC-->>App: onicecandidate (후보 수집 / 끝: null)
    App-->>RT: voice.candidate { candidate, ... }<br/>(수집 끝: candidate="")
    Note over PC,RT: 3. ICE 경로 확인(UDP / ICE-TCP) · DTLS 키 교환 → SRTP 음성 송수신
```

**재협상 흐름 (참가자 입·퇴장 · `WAITING` → `SEATING` 구독 확장)**

```mermaid
sequenceDiagram
    participant App as 프론트엔드 앱
    participant PC as 브라우저 RTCPeerConnection
    participant RT as realtime 서버

    Note over RT: 참가자 입·퇴장 또는<br/>WAITING → SEATING 구독 그룹 확장
    RT-->>App: voice.offer { sdp, offerId: N }
    App->>PC: setRemoteDescription({ type: "offer", sdp })
    Note over App,PC: addTrack()은 다시 호출하지 않음
    PC-->>App: ontrack (추가된 화자의 stream.id === participantId)
    App->>PC: createAnswer() → setLocalDescription(answer)
    App->>RT: voice.answer { sdp, offerId: N }
    Note over RT: answer 대기 중 새 변화가 생기면 적용 직후<br/>offerId: N+1로 모아 재협상 (참가자당 1건씩 직렬 진행)
```

### STUN / TURN(`iceServers`)과 ICE-TCP 폴백

v1 서버는 공인 IP를 가진 SFU로 동작하며 UDP와 ICE-TCP 두 경로를 엽니다. UDP가 막힌 네트워크에서는 ICE가 자동으로 ICE-TCP 경로로 붙습니다.

- 현재 v1 기본 환경에서는 TURN이 꺼져 있어 `voice.offer`에 `iceServers` 필드가 오지 않습니다. 첫 offer에 `iceServers`가 없으면 빈 설정(STUN/TURN 없음)으로 연결하세요.
- 추후 TURN over TLS(443)를 도입하면 첫 offer와 ICE 재시작 offer에 W3C `RTCIceServer` 배열(`urls`, `username`, `credential`)이 실립니다. `iceServers`가 생략된 재협상 offer에서는 이전 설정을 그대로 유지하세요.
- 서버의 ICE 후보(UDP·ICE-TCP)는 `voice.offer`의 SDP에 이미 들어 있으므로 별도 `voice.candidate`는 내려오지 않습니다. 클라이언트는 `onicecandidate`로 수집되는 후보를 `voice.candidate`로 보내고, 수집이 끝나면(`event.candidate === null`) `candidate: ""`로 끝을 알립니다.

### 네트워크가 끊겼을 때 (ICE 재시작 · 재접속 · 연결 실패)

Wi-Fi ↔ LTE 전환 등으로 미디어 경로를 잃었을 때는 기존 트랙을 유지한 채 경로만 새로 찾습니다.

1. 서버가 30초(초기값) 동안 패킷을 받지 못해 연결이 `failed` 상태가 되면 서버가 자동으로 ICE 재시작 `voice.offer`를 보냅니다.
2. 브라우저가 `iceConnectionState === "failed"` 등 네트워크 단절을 먼저 감지하면 클라이언트가 `voice.restartIce`를 보냅니다(WebSocket도 함께 끊겼다면 재연결 후 `room.join` 뒤에 전송). 그러면 서버가 ICE 재시작 `voice.offer`를 내려줍니다.
3. 클라이언트는 일반 재협상과 마찬가지로 받은 offer에 `voice.answer`로 응답하고 새 `voice.candidate`를 보냅니다.

```mermaid
sequenceDiagram
    participant App as 프론트엔드 앱
    participant PC as 브라우저 RTCPeerConnection
    participant RT as realtime 서버

    alt 미디어 경로 단절 (ICE 재시작)
        alt 브라우저가 먼저 감지
            PC-->>App: iceConnectionState === "failed"
            App->>RT: voice.restartIce
        else 서버가 30초 무응답 감지
            Note over RT: 연결 상태 failed 감지
        end
        RT-->>App: voice.offer { sdp, offerId: N } (ICE 재시작)
        App->>PC: setRemoteDescription → createAnswer → setLocalDescription
        App->>RT: voice.answer { sdp, offerId: N }
        App-->>RT: voice.candidate (새 경로 후보 수집)
    else WebSocket만 끊김 (5분 유예 이내 재접속)
        Note over App,RT: 기존 RTCPeerConnection 유지 (voice.join 재전송 금지)
        App->>RT: 새 티켓으로 /ws 재연결 → room.join { interviewId }
        RT-->>App: room/space/interview 스냅샷 + voice.muted 전체 동기화
        opt 대기 중이던 offer가 있는 경우
            RT-->>App: voice.offer { sdp, offerId: N+1 } (같은 SDP, 새 offerId)
            App->>PC: setRemoteDescription → createAnswer → setLocalDescription
            App->>RT: voice.answer { sdp, offerId: N+1 }
        end
    else 협상 실패 · answer 10초 타임아웃 · 서버 재시작
        RT-->>App: voice.error { reason: "CONNECTION_FAILED" } (또는 WS Close 1001)
        App->>PC: close() 후 new RTCPeerConnection() 재생성
        App->>RT: voice.join (첫 연결 절차부터 다시 시작)
    end
```

### 구독 그룹 · 화자 식별 · 발화 감지 · 음소거

- `WAITING` 단계에서는 면접관(`INTERVIEWER`)끼리만 서로 음성을 주고받고, 면접자(`INTERVIEWEE`)는 누구와도 연결되지 않습니다. `SEATING`에 들어가면 방 전체로 구독이 확장되며, `FINISHED`·`CANCELED`에 들어가면 방의 모든 음성 연결이 즉시 닫힙니다(WebSocket 연결은 유지).
- 서버가 내려주는 원격 오디오 트랙의 미디어 스트림 ID(`event.streams[0].id`)가 그 화자의 `participantId`입니다. 이 값으로 아바타와 오디오를 연결하세요.
- 발화 감지는 클라이언트에서 판정합니다. 서버가 패킷의 RFC 6464 오디오 레벨 헤더를 그대로 넘겨주므로, 각 화자 `RTCRtpReceiver.getSynchronizationSources()`의 `audioLevel`을 읽어 기준 음량 이상이 100ms 이어지면 발화 시작, 기준 미만(또는 DTX·음소거로 `timestamp`가 갱신되지 않는 시간)이 500ms 이어지면 발화 종료로 봅니다.
- `voice.setMuted`는 재협상 없이 서버의 패킷 전달만 멈춥니다. 참가자는 음소거 해제 상태로 입장하며, 입장 직후 같은 구독 그룹에서 음소거 중인 기존 참가자의 `voice.muted`(`muted: true`)만 받습니다.

```mermaid
sequenceDiagram
    participant A as 클라이언트 A (화자)
    participant RT as realtime 서버
    participant B as 클라이언트 B (같은 구독 그룹)

    Note over A,B: 음소거 (재협상 없이 서버가 패킷 전달만 중단)
    A->>RT: voice.setMuted { muted: true }
    RT-->>B: voice.muted { participantId: "p1", muted: true }
    Note over RT,B: A의 SRTP 패킷 전달 중단 (A에게는 voice.muted 미전송)

    Note over A,B: 발화 감지 (RFC 6464 audioLevel 헤더 기반, 클라이언트 판정)
    A-->>RT: SRTP 음성 패킷 (RFC 6464 audioLevel 포함)
    RT-->>B: SRTP 음성 패킷 (audioLevel 그대로 전달)
    Note over B: RTCRtpReceiver.getSynchronizationSources() 주기 폴링<br/>기준 음량 이상 100ms → 발화 시작 / 미만·무패킷 500ms → 발화 종료
```

### 후속 도입 예정 (현재 미구현)

아래 항목은 설계만 되어 있으며 아직 서버가 보내거나 받지 않습니다.

- `voice.probe`: 면접 전 네트워크·마이크 점검용 연결 요청
- `voice.offer`의 `iceServers`: TURN over TLS 도입 시 임시 자격 증명 전달
- `voice.error`(`NETWORK_BLOCKED`): UDP·TCP가 모두 막힌 네트워크 감지 알림

## 6. 3D 로비 (`/ws/lobby`)

로그인 회원은 `POST /api/v1/auth/ws-ticket`으로 일회용 티켓을 발급받아 `GET /ws/lobby?ticket=<티켓>`으로 연결합니다(비회원은 WebSocket에 연결하지 않고 로컬 단독 모드로 둘러봅니다).

- 별도 `lobby.join` 메시지 없이 업그레이드 직후 서버가 자동으로 회원을 확인해 최대 10명 단위 채널에 배정하고, 아래 4개 초기 메시지를 순서대로 보냅니다.
  1. `lobby.joined` (`{ "participantId": "p1" }`)
  2. `lobby.participants` (같은 채널 참가자 전체 목록, 입장 순 정렬)
  3. `space.state` (같은 채널의 현재 아바타 위치 스냅샷)
  4. `lobby.presence` (`{ "onlineCount": 12 }`, 전체 로비 로그인 접속자 수)
- 같은 계정이 중복 접속하면 기존 연결을 `4009 REPLACED`로 닫고 기존 채널 안에서 같은 `participantId`로 제자리 교체합니다. `4009`를 받은 기존 탭은 재연결하지 마세요.
- 면접방과 달리 5분 재접속 유예가 없습니다. `lobby.leave`를 보내거나 연결이 끊기면 즉시 채널에서 퇴장 처리됩니다.
- 아바타 이동·자세 동기화는 면접방과 동일한 `space.move`, `space.moved`, `space.state`, `space.error` 메시지를 사용합니다(같은 채널 접속자끼리만 전달).
- Close Code: `1000`(`lobby.leave`), `1001`(서버 종료, 재연결 허용), `1009`(32,768B 초과), `1013`(core 일시 장애, 재연결 허용), `4003`(온보딩 전·탈퇴·미존재 또는 채팅 전송 중 탈퇴, 재연결 차단), `4009`(중복 접속 교체, 재연결 차단).

| 타입 | 방향 | payload | 용도 |
| --- | --- | --- | --- |
| `lobby.leave` | 클라이언트 → 서버 | 없음 | 로비 퇴장 (`1000` 종료) |
| `lobby.joined` | 서버 → 클라이언트 | `participantId` | 입장 완료 및 내 로비 참가자 ID |
| `lobby.participants` | 서버 → 클라이언트 | `participants` | 같은 채널 참가자 전체(`participantId`, `nickname`, `avatar`, 선택 `careerLevel`, `intervieweeCount`, `interviewerCount`) |
| `lobby.presence` | 서버 → 클라이언트 | `onlineCount` | 전체 로비 접속 로그인 회원 수(입장 즉시 단건 전송, 변동 시 1초 디바운스 전체 브로드캐스트) |
| `lobby.error` | 서버 → 클라이언트 | `reason`, `message`, `metadata` | 봉투 파싱 오류 및 알 수 없는 메시지 (`INVALID_MESSAGE`) |
| `chat.send` | 클라이언트 → 서버 | `text`, `replyTargetMessageId`? | 전체 통합 월드 채팅 전송(1~200자, 한 줄, 1초당 1회 제한) |
| `chat.message` | 서버 → 클라이언트 | `messageId`, `senderNickname`, `text`, `createTime`, `replyTarget`? | 전체 로비 접속자에게 브로드캐스트(`createTime`은 UTC 밀리초 3자리 RFC 3339) |
| `chat.error` | 서버 → 클라이언트 | `reason`, `message`, `metadata` | 채팅 입력·빈도·답장·장애 단건 에러 |

### 월드 채팅 (`chat.*`)

월드 채팅은 10명 채널과 무관하게 로비에 접속 중인 모든 로그인 회원이 공유합니다(최근 50건 초기 이력은 core REST API로 조회).

```json
// 클라이언트 → 서버 (일반 전송 / 답장 시 replyTargetMessageId 포함)
{"type": "chat.send", "payload": {"text": "안녕하세요!", "replyTargetMessageId": "42"}}

// 서버 → 전체 로비 (일반 메시지는 replyTarget 키 생략)
{
  "type": "chat.message",
  "payload": {
    "messageId": "43",
    "senderNickname": "모잉",
    "text": "안녕하세요!",
    "createTime": "2026-12-20T12:34:56.789Z",
    "replyTarget": {
      "messageId": "42",
      "senderNickname": "면접러",
      "text": "반갑습니다"
    }
  }
}
```

`chat.error` 코드:

| `reason` | `metadata.cause` | `metadata.field` | 언제 |
| --- | --- | --- | --- |
| `INVALID_MESSAGE` | `unknown-type`, `wrong-field-type`, `missing-field`, `invalid-field-value` | `/type`, `/payload/text`, `/payload/replyTargetMessageId` 등 | 빈 값·공백만·개행 등 제어 문자·200자 초과·잘못된 `replyTargetMessageId` |
| `RESOURCE_EXHAUSTED` | `rate-limited` | (없음) | 1초당 1회 전송 빈도 초과 |
| `FAILED_PRECONDITION` | `reply-target-not-found` | (없음) | 답장 원본이 없거나 30일 보관 만료로 삭제됨 |
| `UNAVAILABLE` | `core-unavailable` | (없음) | core 저장 일시 장애·타임아웃 |
