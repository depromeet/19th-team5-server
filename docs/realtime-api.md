# WebSocket 및 WebRTC API 명세

면접방과 3D 로비의 실시간 통신 규격입니다.

> REST API는 [REST API 명세](api/README.md), 비즈니스 규칙은 [서비스 정책](policy.md)을 참고합니다.

## 목차

- [1. 연결 개요 (엔드포인트 · 티켓 · 핸드셰이크)](#1-연결-개요-엔드포인트--티켓--핸드셰이크)
- [2. 공통 WebSocket 규칙](#2-공통-websocket-규칙)
  - [2.1 메시지 봉투와 공통 에러 (`*.error`)](#21-메시지-봉투와-공통-에러-error)
  - [2.2 Ping/Pong과 Close Code](#22-pingpong과-close-code)
  - [2.3 공용 도메인: `space.*` (아바타 공간 동기화)](#23-공용-도메인-space-아바타-공간-동기화)
- [3. 면접방 WebSocket (`/ws`)](#3-면접방-websocket-ws)
  - [3.1 연결 및 진행 흐름](#31-연결-및-진행-흐름)
  - [3.2 `room.*` (면접방)](#32-room-면접방)
  - [3.3 `interview.*` (면접 진행)](#33-interview-면접-진행)
  - [3.4 `voice.*` (음성 시그널링)](#34-voice-음성-시그널링)
  - [3.5 재연결 · 복구 · 도메인 연동 규칙](#35-재연결--복구--도메인-연동-규칙)
- [4. 3D 로비 WebSocket (`/ws/lobby`)](#4-3d-로비-websocket-wslobby)
  - [4.1 연결과 세션 규칙](#41-연결과-세션-규칙)
  - [4.2 `lobby.*` (로비 채널)](#42-lobby-로비-채널)
  - [4.3 `chat.*` (월드 채팅)](#43-chat-월드-채팅)
- [5. 음성 통화 WebRTC](#5-음성-통화-webrtc)
  - [5.1 단방향 시그널링 · 재협상 · 단절 복구](#51-단방향-시그널링--재협상--단절-복구)
  - [5.2 연동 예시 (TypeScript)](#52-연동-예시-typescript)
  - [5.3 구독 그룹 · 화자 식별 · 발화 감지 · 음소거](#53-구독-그룹--화자-식별--발화-감지--음소거)
  - [5.4 후속 도입 예정 (미구현)](#54-후속-도입-예정-미구현)

---

## 1. 연결 개요 (엔드포인트 · 티켓 · 핸드셰이크)

### 채널 및 엔드포인트

| 채널 | 프로토콜 | 엔드포인트 | 도메인 | 입장 방식 |
| --- | --- | --- | --- | --- |
| 면접방 | WebSocket | `GET /ws?ticket={ticket}` | `room.*`, `space.*`, `interview.*`, `voice.*` | 연결 후 `room.join` 전송 ([3절](#3-면접방-websocket-ws)) |
| 3D 로비 | WebSocket | `GET /ws/lobby?ticket={ticket}` | `lobby.*`, `space.*`, `chat.*` | 업그레이드 직후 자동 입장 ([4절](#4-3d-로비-websocket-wslobby)) |
| 음성 통화 | WebRTC | SDP 협상 (UDP, ICE-TCP) | 시그널링 `voice.*` → SRTP 오디오 | `voice.join` 후 서버 offer 응답 ([5절](#5-음성-통화-webrtc)) |

- **Base URL**: 로컬 `ws://localhost:8081` / 개발·운영 `wss://{host}`
- **티켓 발급 (REST)**: [`POST /api/v1/auth/ws-ticket`](api/auth.md#post-authws-ticket--websocket-티켓-발급) (`Authorization: Bearer {accessToken}`, 본문 없음)
  ```json
  {
    "ticket": "eyJhbGciOiJSUzI1NiIsInR5cCI6IndzLXRpY2tldCtqd3QifQ...",
    "expiresIn": 30
  }
  ```
- **티켓 규칙**: RS256 JWT(`typ: ws-ticket+jwt`), 30초 유효, **일회용(`jti` 재사용 불가)**. 재연결마다 새로 발급해야 합니다. 연결이 성립된 뒤에는 티켓·액세스 토큰이 만료돼도 연결을 끊지 않습니다.

### 핸드셰이크 실패 응답

| HTTP 상태 | 원인 | 비고 |
| --- | --- | --- |
| `401 Unauthorized` | `ticket` 누락, 만료, 재사용, 서명 오류 | 브라우저 `CloseEvent.code`에는 `1006`으로 보임 |
| `403 Forbidden` | 허용되지 않은 `Origin` | 허용 목록은 서버 환경 설정을 따름 |
| `405 Method Not Allowed` | `GET` 외 HTTP 메서드 | 티켓 소모 전에 거절 |

---

## 2. 공통 WebSocket 규칙

면접방(`/ws`)과 3D 로비(`/ws/lobby`) 모두에 적용됩니다.

### 2.1 메시지 봉투와 공통 에러 (`*.error`)

모든 메시지는 UTF-8 JSON 텍스트 프레임이며 최대 크기는 **32,768바이트**입니다(초과 시 Close Code `1009`).

#### 메시지 봉투

| 필드 | 타입 | 필수 | 설명 |
| --- | --- | --- | --- |
| `type` | `string` | O | `"<도메인>.<camelCase>"` |
| `payload` | `object` | X | 클라이언트 전송 시 생략 또는 `null`이면 `{}`로 처리 |

- 필드명은 대소문자를 구분하며, 모르는 필드는 무시합니다. 중복 키와 잘못된 UTF-8은 거절합니다.
- payload가 없는 메시지는 `{ "type": "room.leave" }`처럼 `payload`를 생략해 보낼 수 있습니다.

#### 공통 에러 형식 (`*.error`)

처리할 수 없는 클라이언트 메시지는 연결을 닫지 않고, 보낸 클라이언트에만 도메인별 `*.error`를 반환합니다.

| 필드 | 타입 | 생략 | 설명 |
| --- | --- | --- | --- |
| `reason` | `string` | 불가 | `UPPER_SNAKE_CASE` 분기 기준 (모르는 값 대비 필요) |
| `message` | `string` | 불가 | 개발자용 영문 메시지 (파싱·화면 노출 금지) |
| `metadata` | `object` | 불가 | 세부 정보 맵 (`string → string`) |
| `metadata.cause` | `string` | 불가 | 세부 원인 (`kebab-case`) |
| `metadata.field` | `string` | 가능 | `INVALID_MESSAGE`일 때 JSON Pointer (없으면 `""` 또는 생략) |

```json
{
  "type": "voice.error",
  "payload": {
    "reason": "INVALID_MESSAGE",
    "message": "a field has the wrong type; fix the message and send it again",
    "metadata": {
      "cause": "wrong-field-type",
      "field": "/payload/offerId"
    }
  }
}
```

- **에러 라우팅**: 최상위 봉투 오류나 알 수 없는 도메인 접두사는 `room.error`(`/ws`) 또는 `lobby.error`(`/ws/lobby`)로, 알려진 도메인 접두사(`space.`, `interview.`, `voice.`, `chat.`)는 해당 도메인의 `*.error`로 응답합니다.
- **공통 `INVALID_MESSAGE` 원인**: `invalid-json`, `duplicate-field`, `payload-not-object`, `unknown-type`, `wrong-field-type`, `missing-field`, `invalid-field-value`. 각 도메인 절에서는 런타임에 프론트가 분기해야 할 에러를 중심으로 표기합니다.

### 2.2 Ping/Pong과 Close Code

서버는 **10초마다** Ping을 보내며 **10초 내 Pong이 없으면 즉시 종료**합니다(무응답 시 최대 약 20초 뒤 종료, 브라우저는 `1006`으로 수신).

| 코드 | Reason | 대상 | 발생 원인 | 프론트 처리 |
| --- | --- | --- | --- | --- |
| `1000` | - | 공용 | `room.leave` / `lobby.leave` 정상 퇴장 | 리소스 정리 후 종료 (재연결 안 함) |
| `1001` | `server shutting down` | 공용 | 서버 종료·재시작 | 티켓 재발급 후 백오프 재연결 (`/ws`는 음성도 재생성) |
| `1006` | 브라우저 생성 | 공용 | 업그레이드 `401`, 네트워크 단절, Ping 무응답, 송신 버퍼(64건) 초과 | 티켓 재발급 후 백오프 재연결 (발급 `401`이면 토큰 갱신 후 재시도) |
| `1009` | `read limited at 32768 bytes` | 공용 | 프레임 32,768바이트 초과 | 전송 크기 축소 후 재연결 |
| `1013` | `Try Again Later` | 공용 | REST API 서버 일시 장애·응답 오류 | 티켓 재발급 후 백오프 재시도 |
| `4003` | `FORBIDDEN` | 공용 | `/ws`: 예약자 아님·없는 면접<br>`/ws/lobby`: 온보딩 전·탈퇴·없는 회원(채팅 중 탈퇴 포함) | 재연결 금지, 안내 후 이전 화면 이동 |
| `4009` | `REPLACED` | 공용 | 같은 계정의 새 탭/연결이 기존 연결을 대체 | 재연결 금지, 중복 접속 안내 (`/ws`는 `RTCPeerConnection` 종료) |
| `4010` | `NO_SHOW` | `/ws` | 노쇼 또는 중도 이탈 확정 ([3.5절](#35-재연결--복구--도메인-연동-규칙)) | 재연결 금지, 노쇼/중도 이탈 안내 후 이동 |
| `4012` | `ROOM_NOT_OPEN` | `/ws` | 대기실 오픈 전, 면접 종료·취소 (`4010`보다 우선) | 재연결 금지, 입장 불가 안내 후 이동 |

> 재연결 시 지수 백오프(예: 1s → 2s → 4s + jitter, 최대 횟수 제한)를 적용하고, 티켓 발급이 HTTP `401`이면 액세스 토큰 재발급 후 재시도합니다(실패 시 로그인 이동).

### 2.3 공용 도메인: `space.*` (아바타 공간 동기화)

면접방(`/ws`)에서는 같은 방, 3D 로비(`/ws/lobby`)에서는 같은 10명 채널 참가자끼리만 전달됩니다.

| 타입 | 방향 | 수신 대상 | 요약 |
| --- | --- | --- | --- |
| `space.move` | C → S | - | 내 아바타 위치·방향·자세 보고 |
| `space.moved` | S → C | 본인 제외 전체 | 다른 참가자 아바타 변경 전달 (`AvatarState`) |
| `space.state` | S → C | 본인 단건 | 입장·재접속 시 마지막 아바타 스냅샷 (`{ avatars: AvatarState[] }`) |
| `space.error` | S → C | 본인 단건 | 형식·범위 오류 |

#### `AvatarState`

`space.moved`의 `payload`이자 `space.state.avatars[]` 원소입니다. `space.move`는 여기서 `participantId`를 뺀 4개 필드를 모두 필수로 보냅니다.

| 필드 | 타입 | 필수/생략 | 설명 |
| --- | --- | --- | --- |
| `participantId` | `string` | 생략 불가 (수신 전용) | 아바타 소유자의 `participantId` |
| `x` | `number` | 필수 / 생략 불가 | 평면 X 좌표. 허용 범위 `[-100, 100]` |
| `z` | `number` | 필수 / 생략 불가 | 평면 Z 좌표. 허용 범위 `[-100, 100]` |
| `yawRad` | `number` | 필수 / 생략 불가 | 바라보는 방향(라디안). 허용 범위 `[-2π, 2π]` (`[-π, π]`나 `[0, 2π)` 정규화 권장) |
| `pose` | `string` | 필수 / 생략 불가 | `"STAND"` 또는 `"SIT"` (추후 확장 대비, 모르는 값은 기본 자세로 처리) |

`space.move` (C → S):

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

`space.moved` (S → C):

```json
{
  "type": "space.moved",
  "payload": {
    "participantId": "p1",
    "x": 2.5,
    "z": -1.2,
    "yawRad": 1.57,
    "pose": "STAND"
  }
}
```

`space.state` (S → C — 위치를 한 번 이상 보고한 참가자 전체를 `participantId` 오름차순으로 포함, 재접속한 본인 포함, 없으면 `[]`):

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

#### 규칙 및 에러

- **전송 제한**: 참가자당 **초당 20회(순간 버스트 5회)**. 초과분은 `space.error` 없이 무시됩니다.
- **아바타 제거**: 별도 퇴장 이벤트가 없으므로 `room.participants` / `lobby.participants`에서 사라진 `participantId`를 기준으로 제거합니다.
- **주의**: JS `NaN`/`Infinity`는 `JSON.stringify` 시 `null`이 되어 `missing-field` 에러가 납니다. 서버는 좌표 범위만 검증하며 3D 좌표축(`yawRad = 0` 방향)은 강제하지 않습니다.
- **`space.error`**: `INVALID_MESSAGE` (`unknown-type`, `wrong-field-type`, `missing-field`, `invalid-field-value`).

---

## 3. 면접방 WebSocket (`/ws`)

`room.*`, `space.*`([2.3절](#23-공용-도메인-space-아바타-공간-동기화)), `interview.*`, `voice.*` 도메인을 사용합니다.

- 참가자 식별자는 회원 ID가 아닌 방 내부 `participantId`(예: `"p1"`)입니다.
- `room.joined` 수신 전에 보낸 메시지는 `room.error`(`not-joined`)로 거절됩니다.

### 3.1 연결 및 진행 흐름

```mermaid
sequenceDiagram
    participant FE as 클라이언트 (브라우저)
    participant API as REST API 서버
    participant RT as 실시간 서버

    FE->>API: 1. POST /api/v1/auth/ws-ticket (Bearer 토큰)
    API-->>FE: 30초 일회용 JWT 티켓

    FE->>RT: 2. GET /ws?ticket=<티켓>
    RT-->>FE: 101 Switching Protocols

    FE->>RT: 3. room.join { interviewId }
    RT-->>FE: room.joined { participantId } (단건)
    RT-->>FE: room.participants { participants } (방 전체)
    RT-->>FE: space.state { avatars } (단건)
    RT-->>FE: interview.state { stage, serverTime, ... } (단건)

    Note over FE,RT: 최초 입장·재시작 시 음성 시작 (5분 유예 재접속 때는 생략)
    FE->>RT: 4. voice.join (마이크 권한 획득 후)
    RT-->>FE: voice.offer { sdp, offerId }
    FE->>RT: voice.answer / voice.candidate (상세: 5.1절)
    Note over FE,RT: ICE + DTLS 완료 → SRTP 오디오 송수신

    Note over FE,RT: 마이크 테스트 통과
    FE->>RT: room.completeMicCheck

    Note over FE,RT: 5. 진행 중 교환
    FE->>RT: space.move / voice.setMuted / interview.*
    RT-->>FE: space.moved / voice.muted / interview.state / voice.offer

    alt 클라이언트가 room.leave 전송
        FE->>RT: 6a. room.leave
        RT-->>FE: WebSocket Close 1000
    else FINISHED / CANCELED 전환
        RT-->>FE: 6b. interview.state { stage: "FINISHED" | "CANCELED" } (방 전체)
        Note over FE,RT: 음성 연결 즉시 종료 (WebSocket 유지)
    end
```

### 3.2 `room.*` (면접방)

| 타입 | 방향 | 수신 대상 | payload | 요약 |
| --- | --- | --- | --- | --- |
| `room.join` | C → S | - | `{ interviewId: string }` (필수) | 면접방 입장·재접속 (연결당 1회) |
| `room.leave` | C → S | - | 없음 | 정상 퇴장 (서버가 `1000` 종료) |
| `room.completeMicCheck` | C → S | - | 없음 | 마이크 테스트 통과 = 출석. 응답 없음 |
| `room.joined` | S → C | 본인 단건 | `{ participantId: string }` | 입장 완료 및 본인 `participantId` |
| `room.participants` | S → C | 방 전체 | `{ participants: RoomParticipant[] }` | 현재 방 참가자 전체 목록 (입장 순, 변경 시 전송) |
| `room.error` | S → C | 본인 단건 | 공통 에러 ([2.1절](#21-메시지-봉투와-공통-에러-error)) | 봉투 오류 및 `room.*` 오류 |

#### 마이크 테스트와 출석

- 대기실 오픈 후 **10분 전까지** `room.completeMicCheck`를 보내야 출석입니다 ([`INT-01`, `INT-02`](policy.md)). 입장만 하면 10분에 `4010 NO_SHOW`로 닫힙니다.
- 테스트를 통과한 상태면 **`room.joined`를 받을 때마다 다시 보냅니다.** 응답이 없고, 끊긴 동안의 실패는 알 수 없기 때문입니다. 중복 전송은 무시됩니다.
- 기록에 실패하면 `4012`, `4003`, `1013`으로 닫힙니다. `1013`은 다시 연결해 재전송합니다. 노쇼 판정 시각이 지났으면 재입장이 `4010`으로 닫힙니다.
- 시연방에서는 무시됩니다.
- 자유방(`scheduleType: "ON_DEMAND"`, [`RSV-12`](policy.md))에는 10분 제한이 없고, 면접이 끝날 때까지 보낼 수 있습니다.

#### `RoomParticipant`

| 필드 | 타입 | 생략 | 설명 |
| --- | --- | --- | --- |
| `participantId` | `string` | 불가 | 방 내부 참가자 ID. 서버 재시작 전까지 재입장해도 동일 (시연방과 시작 전 자유방은 방이 완전히 비면 초기화 가능) |
| `nickname` | `string` | 불가 | 표시용 닉네임 |
| `role` | `string` | 불가 | `"INTERVIEWER"` 또는 `"INTERVIEWEE"` |
| `avatar` | `string` | 불가 | 아바타 번호 10진 문자열 (`"1"`, `"2"` 등). 면접관은 예약 ID 기준 고정 ([`MEM-05`](policy.md)) |
| `careerLevel` | `string` | 가능 | `"UNDER_1Y"`, `"Y1_TO_3"`, `"OVER_3Y"`. 미입력 시 키 생략 ([`MEM-06`, `MEM-07`](policy.md)) |
| `intervieweeCount` | `integer` | 불가 | 끝난 출석 면접의 면접자 참여 횟수 (0 이상, [`MEM-08`](policy.md)) |
| `interviewerCount` | `integer` | 불가 | 끝난 출석 면접의 면접관 참여 횟수 (0 이상, [`MEM-08`](policy.md)) |
| `state` | `string` | 불가 | `"CONNECTED"` 또는 `"RECONNECTING"` (5분 유예 중) |

`room.join` (C → S) / `room.joined` (S → C):

```json
{ "type": "room.join", "payload": { "interviewId": "31" } }
```

```json
{ "type": "room.joined", "payload": { "participantId": "p1" } }
```

`room.participants` (S → C):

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

#### 에러 (`room.error`)

| `reason` | `metadata.cause` | 언제 |
| --- | --- | --- |
| `INVALID_MESSAGE` | `not-joined`, `already-joined`, 및 공통 파싱 오류 | `room.joined` 전 메시지 전송, 한 연결에서 `room.join` 중복 전송, 봉투 파싱 오류 |

### 3.3 `interview.*` (면접 진행)

**단계 전이**: `WAITING` → `SEATING` (60초) → `INTERVIEWING` → `FINISHED` (노쇼 인원 미달 또는 진행 중 한쪽 역할 0명 시 `CANCELED`)

| 타입 | 방향 | 권한 | 수신 대상 | payload | 요약 |
| --- | --- | --- | --- | --- | --- |
| `interview.sit` | C → S | `INTERVIEWEE` | - | 없음 | `SEATING` 단계 착석 보고 (중복 무시) |
| `interview.advanceStage` | C → S | `INTERVIEWER` | - | `{ expectedStage: string }` (필수) | 조기 종료(`INTERVIEWING` → `FINISHED`, 면접 시작 15분부터), 시연방 시작(`WAITING` → `SEATING`). 자유방은 운영자가 시작한다 |
| `interview.askQuestion` | C → S | `INTERVIEWER` | - | `{ targetParticipantId, text }` (필수) | `INTERVIEWING` 단계 질문 출제 |
| `interview.state` | S → C | - | 입장 시 단건<br>변경 시 방 전체 | 아래 스키마 | 현재 진행 상태 스냅샷 |
| `interview.error` | S → C | - | 본인 단건 | 공통 에러 | 검증·권한·단계·저장 오류 |

#### `interview.advanceStage` / `interview.askQuestion` (C → S)

| 메시지 | 필드 | 타입 | 필수 | 설명 |
| --- | --- | --- | --- | --- |
| `advanceStage` | `expectedStage` | `string` | O | 현재 `stage`와 동일 값 (`"WAITING"`, `"SEATING"`, `"INTERVIEWING"`, `"FINISHED"`, `"CANCELED"`). 일반 방과 자유방은 `INTERVIEWING → FINISHED`만, 시연방은 `WAITING → SEATING`도 허용. 일반 방과 자유방의 `INTERVIEWING → FINISHED`는 면접 시작(`SEATING` 시작) 15분 정각부터 허용 |
| `askQuestion` | `targetParticipantId` | `string` | O | 방에 남아 있는(`RECONNECTING` 포함) `INTERVIEWEE`의 `participantId` |
| `askQuestion` | `text` | `string` | O | 빈 값·공백만 불가. 일반 방은 REST API 서버가 제어문자 불가·보이는 글자 200자 이하(글자당 최대 10 코드 포인트) 검증. 시연방은 빈 값/공백만 검사하고 저장 생략 |

```json
{ "type": "interview.advanceStage", "payload": { "expectedStage": "INTERVIEWING" } }
```

```json
{
  "type": "interview.askQuestion",
  "payload": {
    "targetParticipantId": "p2",
    "text": "가장 기억에 남는 트러블슈팅 경험을 말씀해 주세요."
  }
}
```

#### `interview.state` (S → C)

| 필드 | 타입 | 생략 | 설명 |
| --- | --- | --- | --- |
| `stage` | `string` | 불가 | `"WAITING"`, `"SEATING"`, `"INTERVIEWING"`, `"FINISHED"`, `"CANCELED"` |
| `serverTime` | `string` | 불가 | 현재 서버 시각 (RFC 3339 UTC 밀리초 3자리 고정, 예: `"2026-12-05T13:01:00.000Z"`) |
| `stageStartTime` | `string` | 불가 | 현재 단계 시작 시각 (동일 형식) |
| `stageEndTime` | `string` | 가능 | 현재 단계 종료 시각 (동일 형식). `FINISHED`, `CANCELED`, 시연방·자유방 `WAITING`에서는 생략. `SEATING`은 60초 |
| `seatedParticipantIds` | `string[]` | 불가 | 착석한 참가자 `participantId` 오름차순 목록 (`INTERVIEWING`부터는 전원 착석 표시) |
| `autoSeated` | `boolean` | 불가 | 60초 만료로 `INTERVIEWING` 진입 시 `true` (`FINISHED`, `CANCELED`까지 유지) |
| `currentQuestion` | `CurrentQuestion` | 가능 | 현재 질문이 있을 때만 포함 (`FINISHED`, `CANCELED` 진입 시 생략) |
| `cancelReason` | `string` | 가능 | `CANCELED`에서만 포함: `"INSUFFICIENT_PARTICIPANTS"`(노쇼 인원 미달) 또는 `"ROLE_EMPTY"`(진행 중 한쪽 역할 0명) |

**`CurrentQuestion`**

| 필드 | 타입 | 생략 | 설명 |
| --- | --- | --- | --- |
| `questionId` | `string` | 가능 | REST API 서버에 저장된 질문 ID (시연방은 생략) |
| `targetParticipantId` | `string` | 불가 | 질문 대상 면접자 `participantId` (퇴장해도 유지) |
| `interviewerParticipantId` | `string` | 불가 | 출제 면접관 `participantId` (퇴장해도 유지) |
| `text` | `string` | 불가 | 질문 문구 |
| `askTime` | `string` | 불가 | 출제 시각 (RFC 3339 UTC 밀리초 3자리 고정) |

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

#### 프론트 구현 주의사항

- **남은 시간 계산**: `offset = Date.parse(serverTime) - Date.now()`, `remainingMs = Math.max(0, Date.parse(stageEndTime) - (Date.now() + offset))`
- **착석과 아바타 분리**: `interview.sit`은 `space.move(pose: "SIT")`와 연동되지 않습니다. 3D 아바타도 앉히려면 `space.move`를 별도로 보내야 합니다(`SEATING` 진입 시 자동 착석되는 면접관도 `seatedParticipantIds`에만 반영).
- **시연방 구분**: 별도 `isDemo` 플래그는 없으며 `WAITING`에서 `stageEndTime`이 생략됩니다. 시연방은 면접관이 `interview.advanceStage`로 `WAITING → SEATING`을 수동 시작합니다.
- **자유방**: 운영자가 관리자 페이지에서 시작하면 2초 남짓 뒤에 `SEATING`의 `interview.state`가 옵니다. 그때까지 `WAITING`에 머물고 `stageEndTime`이 없습니다. 방 종류는 REST API의 `scheduleType`으로 구분합니다. 대기실에서 예약이 취소되면 `4003`, 방이 취소되면 `4012`로 닫힙니다.
- **질문 저장 동시성**: 일반 방에서 이전 질문 저장이 끝나기 전에 새 `askQuestion`을 보내면 `question-pending`이 반환되며, 저장 실패 시 `interview.state`는 바뀌지 않습니다.

#### 에러 (`interview.error`)

| `reason` | `metadata.cause` | 언제 | 프론트 처리 |
| --- | --- | --- | --- |
| `INVALID_MESSAGE` | `invalid-field-value` 등 | 공백만 있는 질문, 저장 시 텍스트 규칙 위반(`field: "/payload/text"`) 등 | 입력 검증 안내 |
| `PERMISSION_DENIED` | `role-not-allowed` | 권한 없는 역할이 요청 | 버튼 비활성 확인 |
| `FAILED_PRECONDITION` | `stage-mismatch` | `expectedStage`와 서버 현재 단계 불일치 | 최신 `interview.state` 확인 후 필요 시 재요청 |
| `FAILED_PRECONDITION` | `invalid-stage` | 현재 단계에서 허용되지 않은 요청 | `SEATING` 만료 직후 `interview.sit`이면 무시 |
| `FAILED_PRECONDITION` | `too-early-to-finish` | 면접 시작 15분 전의 조기 종료 요청(시연방 제외) | 15분 이후에 종료할 수 있다고 안내. 면접은 계속 진행 |
| `FAILED_PRECONDITION` | `invalid-target` | 방에 없거나 `INTERVIEWEE`가 아닌 대상 | 대상 선택 목록 갱신 |
| `FAILED_PRECONDITION` | `question-pending` | 이전 질문 저장 진행 중 | 저장 완료(`interview.state`)까지 전송 버튼 잠금 |
| `UNAVAILABLE` | `core-unavailable` | REST API 서버 질문 저장 실패 | 재시도 안내 |

### 3.4 `voice.*` (음성 시그널링)

| 타입 | 방향 | 수신 대상 | payload | 요약 |
| --- | --- | --- | --- | --- |
| `voice.join` | C → S | - | 없음 | 음성 참여 (마이크 권한 획득 후 전송) |
| `voice.leave` | C → S | - | 없음 | 음성 연결 종료 |
| `voice.restartIce` | C → S | - | 없음 | 클라이언트 단절 감지 시 ICE 재시작 offer 요청 |
| `voice.offer` | S → C | 본인 단건 | `{ sdp, offerId }` | 서버 SDP offer (서버 ICE 후보 포함) |
| `voice.answer` | C → S | - | `{ sdp, offerId }` | 받은 `offerId`와 동일한 값으로 SDP answer 응답 |
| `voice.candidate` | C → S | - | 아래 스키마 | 클라이언트 ICE 후보 (수집 끝: `candidate: ""`) |
| `voice.setMuted` | C → S | - | `{ muted: boolean }` (필수) | 본인 음소거 설정 |
| `voice.muted` | S → C | 구독 그룹 (본인 제외) | `{ participantId, muted }` | 같은 구독 그룹 참가자 음소거 상태 알림 |
| `voice.error` | S → C | 본인 단건 | 공통 에러 | 시그널링·연결 오류 |

#### 메시지별 필드

| 메시지 | 필드 | 타입 | 필수/생략 | 설명 |
| --- | --- | --- | --- | --- |
| `voice.offer` | `sdp` | `string` | 생략 불가 | 서버 SDP offer 텍스트 (서버 UDP/ICE-TCP 후보 포함) |
| `voice.offer` | `offerId` | `integer` | 생략 불가 | `voice.join`마다 `1`부터 시작해 offer마다 1씩 증가 |
| `voice.answer` | `sdp` | `string` | 필수 | 클라이언트 SDP answer 텍스트 (빈 문자열이면 `missing-field`) |
| `voice.answer` | `offerId` | `integer` | 필수 | 응답하는 `voice.offer`의 `offerId` (`1` 미만·누락 시 `invalid-field-value`) |
| `voice.candidate` | `candidate` | `string` | 필수 | W3C `RTCIceCandidate.candidate`. 수집 종료 시 `""`이며 생략 금지 |
| `voice.candidate` | `sdpMid` | `string \| null` | 조건부 | `candidate`가 빈 문자열이 아닐 때 `sdpMid`와 `sdpMLineIndex` 중 하나 이상 필수 |
| `voice.candidate` | `sdpMLineIndex` | `integer \| null` | 조건부 | `0` 이상 16비트 정수(`0..65535`). 둘 다 `null`/생략이면 `missing-field` (`field: "/payload/sdpMid"`) |
| `voice.candidate` | `usernameFragment` | `string \| null` | 선택 | W3C `RTCIceCandidate.usernameFragment` |
| `voice.setMuted` | `muted` | `boolean` | 필수 | `true`면 음소거, `false`면 해제 |
| `voice.muted` | `participantId` | `string` | 생략 불가 | 상태가 바뀐 참가자의 `participantId` |
| `voice.muted` | `muted` | `boolean` | 생략 불가 | `true`면 음소거 |

`voice.offer` (S → C) / `voice.answer` (C → S):

```json
{ "type": "voice.offer", "payload": { "sdp": "v=0\r\n...", "offerId": 1 } }
```

```json
{ "type": "voice.answer", "payload": { "sdp": "v=0\r\n...", "offerId": 1 } }
```

`voice.candidate` (C → S — 수집 중 / 수집 종료):

```json
{
  "type": "voice.candidate",
  "payload": {
    "candidate": "candidate:1 1 UDP 2122252543 192.0.2.1 54321 typ host",
    "sdpMid": "0",
    "sdpMLineIndex": 0,
    "usernameFragment": "ufrag1"
  }
}
```

```json
{
  "type": "voice.candidate",
  "payload": {
    "candidate": "",
    "sdpMid": null,
    "sdpMLineIndex": null,
    "usernameFragment": null
  }
}
```

`voice.setMuted` (C → S) / `voice.muted` (S → C):

```json
{ "type": "voice.setMuted", "payload": { "muted": true } }
```

```json
{ "type": "voice.muted", "payload": { "participantId": "p2", "muted": true } }
```

#### 규칙 및 에러 (`voice.error`)

- `voice.join` 전 또는 `FINISHED`/`CANCELED` 이후 들어오는 `voice.*` 메시지는 무시됩니다.
- 이미 음성 연결이 있을 때 `voice.join`을 다시 보내면 기존 서버 연결을 닫고 새로 엽니다(`offerId` 1부터 재시작, 음소거 `false` 초기화).
- `WAITING` 단계의 면접자도 `room.joined` 직후 `voice.join`을 미리 보낼 수 있습니다(트랙 없는 첫 offer 수신 → `SEATING` 진입 시 재협상 offer 수신).
- `voice.muted`는 본인에게 오지 않습니다. 최초 입장 시 음소거 중인 기존 참가자(`muted: true`)만 수신하고, 5분 유예 재접속 시 같은 구독 그룹 다른 참가자 전원의 상태(`true`/`false`)를 수신합니다.

| `reason` | `metadata.cause` | 언제 | 프론트 처리 |
| --- | --- | --- | --- |
| `INVALID_MESSAGE` | 공통 오류 | `offerId < 1`, `sdpMid`/`sdpMLineIndex` 동시 누락 등 | 전송 페이로드 수정 |
| `CONNECTION_FAILED` | `open-connection`, `create-offer`, `apply-answer`, `answer-timeout` | 서버가 음성 연결을 닫은 협상 실패 | 기존 `pc.close()` 후 새 `RTCPeerConnection` 생성 → `voice.join` 재전송 |

### 3.5 재연결 · 복구 · 도메인 연동 규칙

#### 상황별 재연결 및 음성 복구 매트릭스

| 상황 | WS 재연결 | `room.join` | `RTCPeerConnection` & `voice.join` | 비고 |
| --- | --- | --- | --- | --- |
| 같은 탭 단절 (`1006`, 5분 유예 이내) | 새 티켓으로 재연결 | 재전송 | **기존 `pc` 유지 (`voice.join` 금지)** | `room.participants`, `space.state`, `interview.state`, 대기 중 `voice.offer`, 전원 `voice.muted` 재동기화 |
| 페이지 새로고침(F5) / 새 탭 접속 | 새 티켓으로 연결 | 전송 | **새 `pc` 생성 + `voice.join` 전송** | 서버 기존 음성 연결 교체, 본인 음소거 `false` 초기화 |
| 서버 재시작 (`1001`) | 백오프 재연결 | 재전송 | **새 `pc` 생성 + `voice.join` 전송** | 출석 이력 초기화로 노쇼 시각 경과자는 `4010` 가능 |
| `voice.error` (`CONNECTION_FAILED`) | 유지 | 안 함 | **기존 `pc.close()` → 새 `pc` + `voice.join`** | 백오프·최대 횟수 제한 권장 |
| 중복 탭 대체 (`4009 REPLACED`) | **재연결 금지** | 안 함 | **기존 `pc.close()`** | 다른 탭 접속 안내 |
| `4003` / `4010` / `4012` | **재연결 금지** | 안 함 | **기존 `pc.close()`** | 사유 안내 후 화면 이탈 |

#### 5분 유예와 노쇼 · 중도 이탈 규칙

- **유예 중**: WebSocket이 끊기면 `state`가 `"RECONNECTING"`으로 바뀌며 5분간 `participantId`, 음성 연결, 아바타 위치가 유지됩니다.
- **중도 이탈 (`4010 NO_SHOW`)**: 일반 방(시연방, 자유방 제외)의 `SEATING`/`INTERVIEWING` 중 5분 유예가 끝나면 중도 이탈이 확정되어 재입장이 차단됩니다. `room.leave`로 정상 퇴장해도 `room.participants`에서는 즉시 빠지지만 동일한 5분 이탈 타이머가 돕니다.
- **미출석 노쇼 (`4010 NO_SHOW`)**: 대기실 오픈 후 10분까지 마이크 테스트를 마치지 않은 예약자는 접속 중이어도 닫히고, 이후 입장도 차단됩니다.
- **자유방**: `4010`으로 닫지 않습니다. 5분 유예가 끝나 목록에서 빠져도 면접이 끝날 때까지 다시 들어올 수 있습니다.
- **종료 후**: `FINISHED`/`CANCELED`에서는 유예가 없어 끊기면 즉시 퇴장합니다.

#### 도메인 간 연동 체크리스트

| 이벤트 | 함께 처리할 동작 |
| --- | --- |
| `room.participants`에서 참가자 제거 | `space.*` 아바타 및 원격 `<audio>` 엘리먼트 정리 |
| `interview.state`가 `SEATING` 진입 | 재협상 `voice.offer` 수신 시 기존 `pc`로 응답 |
| `interview.state`가 `FINISHED` / `CANCELED` 진입 | 서버가 모든 음성 즉시 종료(WS 유지) → 클라이언트 `pc.close()` |
| 같은 탭 재연결 후 `room.joined` 수신 | `space.state.avatars`에 본인 위치가 있으면 복원, 대기 중 `voice.offer`는 기존 `pc`로 응답 |

---

## 4. 3D 로비 WebSocket (`/ws/lobby`)

`lobby.*`, `space.*`([2.3절](#23-공용-도메인-space-아바타-공간-동기화)), `chat.*` 도메인을 사용하며 음성(WebRTC)은 없습니다.

### 4.1 연결과 세션 규칙

- **대상**: 로그인 회원만 `POST /api/v1/auth/ws-ticket` 발급 후 `GET /ws/lobby?ticket={ticket}` 연결 (비회원은 로컬 단독 모드).
- **자동 입장**: 별도 `lobby.join` 없이 업그레이드 직후 서버가 최대 10명 채널에 배정하고 아래 4개를 순서대로 전송합니다.
  1. `lobby.joined` (`{ "participantId": "p1" }`)
  2. `lobby.participants` (같은 채널 참가자 전체, 입장 순)
  3. `space.state` (같은 채널 현재 아바타 스냅샷)
  4. `lobby.presence` (`{ "onlineCount": 12 }`, 전체 로비 접속자 수)
- **중복 접속**: 같은 계정이 재접속하면 기존 연결을 `4009 REPLACED`로 닫고, 같은 채널 안에서 같은 `participantId`로 교체합니다(이전 소켓이 이미 정리된 뒤라면 새 채널 배정).
- **유예 없음**: 5분 유예가 없으며 `lobby.leave` 또는 연결 종료 시 즉시 퇴장합니다.

### 4.2 `lobby.*` (로비 채널)

| 타입 | 방향 | 수신 대상 | payload | 요약 |
| --- | --- | --- | --- | --- |
| `lobby.leave` | C → S | - | 없음 | 로비 퇴장 (`1000` 종료) |
| `lobby.joined` | S → C | 본인 단건 | `{ participantId: string }` | 입장 완료 및 본인 `participantId` |
| `lobby.participants` | S → C | 채널 전체 | `{ participants: LobbyParticipant[] }` | 같은 채널 참가자 전체 목록 (입장 순, 변동 시 전송) |
| `lobby.presence` | S → C | 입장 시 단건<br>변동 시 전체 로비 | `{ onlineCount: integer }` | 전체 로비 로그인 접속자 수 (1초 디바운스) |
| `lobby.error` | S → C | 본인 단건 | 공통 에러 | 봉투 파싱 오류 및 알 수 없는 메시지 |

#### `LobbyParticipant`

| 필드 | 타입 | 생략 | 설명 |
| --- | --- | --- | --- |
| `participantId` | `string` | 불가 | 로비 내부 참가자 ID |
| `nickname` | `string` | 불가 | 표시용 닉네임 |
| `avatar` | `string` | 불가 | 아바타 번호 10진 문자열 |
| `careerLevel` | `string` | 가능 | `"UNDER_1Y"`, `"Y1_TO_3"`, `"OVER_3Y"`. 미입력 시 키 생략 |
| `intervieweeCount` | `integer` | 불가 | 끝난 출석 면접의 면접자 참여 횟수 (0 이상) |
| `interviewerCount` | `integer` | 불가 | 끝난 출석 면접의 면접관 참여 횟수 (0 이상) |

`lobby.participants` (S → C):

```json
{
  "type": "lobby.participants",
  "payload": {
    "participants": [
      {
        "participantId": "p1",
        "nickname": "모잉",
        "avatar": "1",
        "careerLevel": "Y1_TO_3",
        "intervieweeCount": 2,
        "interviewerCount": 1
      }
    ]
  }
}
```

`lobby.presence` (S → C):

```json
{ "type": "lobby.presence", "payload": { "onlineCount": 12 } }
```

- **`lobby.error`**: `INVALID_MESSAGE` (`invalid-json`, `duplicate-field`, `payload-not-object`, `wrong-field-type`, `unknown-type`).

### 4.3 `chat.*` (월드 채팅)

10명 채널과 무관하게 전체 로비 로그인 회원이 공유합니다. 최근 50건 초기 이력은 [`GET /api/v1/lobby/chat-messages`](api/lobby.md)로 조회합니다.

| 타입 | 방향 | 수신 대상 | 요약 |
| --- | --- | --- | --- |
| `chat.send` | C → S | - | 월드 채팅 전송 (초당 1회 제한) |
| `chat.message` | S → C | 전체 로비 | 저장된 월드 채팅 브로드캐스트 |
| `chat.error` | S → C | 본인 단건 | 채팅 전송 실패 단건 에러 |

#### `chat.send` (C → S)

| 필드 | 타입 | 필수 | 설명 |
| --- | --- | --- | --- |
| `text` | `string` | O | 빈 값·공백·제어문자(`unicode.IsControl`) 불가. 실시간 서버 2,000 코드 포인트 선검증 후 REST API 서버가 보이는 글자 200자 이하 최종 검증 |
| `replyTargetMessageId` | `string` | X | 답장 대상 메시지 ID. 생략 또는 `""` 시 일반 메시지, 값이 있으면 `^[1-9][0-9]{0,18}$` |

```json
{
  "type": "chat.send",
  "payload": {
    "text": "안녕하세요!",
    "replyTargetMessageId": "42"
  }
}
```

#### `chat.message` (S → C)

| 필드 | 타입 | 생략 | 설명 |
| --- | --- | --- | --- |
| `messageId` | `string` | 불가 | 저장된 메시지 ID (`GET /api/v1/lobby/chat-messages`와 동일) |
| `senderNickname` | `string` | 불가 | 발신자 닉네임 (별도 발신자 ID 필드는 없음) |
| `mine` | `boolean` | 불가 | 받는 회원이 보낸 메시지면 `true`. 본인 메시지는 닉네임이 아니라 이 값으로 판별 |
| `senderAvatar` | `string` | 불가 | 발신자 아바타 번호 (`"1"`, `"2"`). `lobby.participants`의 `avatar`와 같은 형식 |
| `text` | `string` | 불가 | 메시지 본문 |
| `createTime` | `string` | 불가 | RFC 3339 UTC 밀리초 3자리 고정 형식 |
| `replyTarget` | `ChatReplyTarget` | 가능 | 답장일 때만 포함 (`{ messageId, senderNickname, text }`, 모두 `string` 생략 불가). 일반 메시지는 키 생략 |

```json
{
  "type": "chat.message",
  "payload": {
    "messageId": "43",
    "senderNickname": "모잉",
    "senderAvatar": "1",
    "text": "안녕하세요!",
    "createTime": "2026-12-20T12:34:56.789Z",
    "mine": false,
    "replyTarget": {
      "messageId": "42",
      "senderNickname": "면접러",
      "text": "반갑습니다"
    }
  }
}
```

#### REST 이력과 병합 시 차이점

| 항목 | REST (`GET /api/v1/lobby/chat-messages`) | WebSocket (`chat.message`) |
| --- | --- | --- |
| 메시지 ID | `messageId` (`string`) | `messageId` (`string`, 동일) |
| 본인 여부 | `mine` (`boolean`) | `mine` (`boolean`, 동일) |
| 전송 시각 필드명 | `sentAt` | `createTime` |
| 발신자 아바타 | `senderAvatarId` (`number`, 탈퇴한 회원은 `null`) | `senderAvatar` (`string`) |
| 일반 메시지의 `replyTarget` | `null` | 키 생략 (`undefined`) |

#### 에러 (`chat.error`)

| `reason` | `metadata.cause` | `metadata.field` | 언제 | 프론트 처리 |
| --- | --- | --- | --- | --- |
| `INVALID_MESSAGE` | 공통 오류 | `/type`, `/payload/text`, `/payload/replyTargetMessageId` 등 | 본문 규칙 위반, 잘못된 답장 ID 등 | 입력 검증 안내 |
| `RESOURCE_EXHAUSTED` | `rate-limited` | (없음) | 초당 1회 전송 초과 | 잠시 후 재전송 안내 |
| `FAILED_PRECONDITION` | `reply-target-not-found` | (없음) | 답장 원본 없음 또는 30일 만료 | 답장 해제 안내 |
| `UNAVAILABLE` | `core-unavailable` | (없음) | REST API 저장 실패·타임아웃 | 재전송 가능 안내 |

---

## 5. 음성 통화 WebRTC

[3.4절](#34-voice-음성-시그널링)의 `voice.*` 시그널링과 브라우저 `RTCPeerConnection`을 연동합니다.

| 항목 | 규격 |
| --- | --- |
| `RTCPeerConnection` 설정 | v1 기본값 `new RTCPeerConnection()` (공인 IP SFU, STUN/TURN 없음) |
| 협상 방향 | 서버만 `offer` 생성 (`voice.offer`), 클라이언트는 `answer`만 전송 (`voice.answer`) |
| 전송 경로 | UDP mux + ICE-TCP mux (UDP 차단 시 자동 폴백, 서버 후보는 offer SDP에 포함) |
| 오디오 코덱 | Opus (`audio/opus`, 48kHz, 2ch, PT `111`, `useinbandfec=1;usedtx=1`) |
| RTP 헤더 확장 | RFC 6464 Audio Level (`urn:ietf:params:rtp-hdrext:ssrc-audio-level`) |
| 화자 식별 키 | `event.streams[0].id` === 화자의 `participantId` |
| 발화 감지 API | `RTCRtpReceiver.getSynchronizationSources()` (`audioLevel`, `timestamp`) |
| answer 타임아웃 | `10초` (초과 시 연결 종료 및 `voice.error` `CONNECTION_FAILED`) |

### 5.1 단방향 시그널링 · 재협상 · 단절 복구

1. **`voice.join` 전**: `getUserMedia({ audio: true })`로 마이크 권한을 획득합니다.
2. **첫 `voice.offer` 처리**: `setRemoteDescription` → **`addTrack` (최초 1회만)** → `createAnswer` → `setLocalDescription` → `voice.answer` (10초 이내).
3. **재협상 `voice.offer` 처리** (참가자 입퇴장, `WAITING → SEATING` 구독 확장, ICE 재시작): **`addTrack`을 다시 호출하지 않고** `setRemoteDescription` → `createAnswer` → `setLocalDescription` → `voice.answer`만 수행합니다.
4. **후보와 순서**: 서버 ICE 후보는 `voice.offer` SDP에 포함되므로 서버 `voice.candidate`는 오지 않습니다. `voice.answer`보다 먼저 도착한 클라이언트 `voice.candidate`는 서버가 보관 후 answer 적용 직후 반영하며, 마지막 `offerId`와 다른 `voice.answer`는 버려집니다.
5. **미디어 단절 복구**: 서버가 30초 무응답으로 `failed`를 감지하면 자동으로 ICE 재시작 offer를 보냅니다. 브라우저가 `iceConnectionState === "failed"`를 먼저 감지하면 `voice.restartIce`를 보내 ICE 재시작 offer를 요청합니다.

**첫 연결 및 재협상**

```mermaid
sequenceDiagram
    participant App as 클라이언트 (앱)
    participant PC as RTCPeerConnection
    participant RT as 실시간 서버

    Note over App: getUserMedia({ audio: true }) → new RTCPeerConnection()
    App->>RT: voice.join (WS)
    RT-->>App: voice.offer { sdp, offerId: 1 } (서버 UDP/ICE-TCP 후보 포함)
    App->>PC: setRemoteDescription → addTrack(최초 1회) → createAnswer → setLocalDescription
    App->>RT: voice.answer { sdp, offerId: 1 } (10초 이내)
    PC-->>App: onicecandidate (끝: null)
    App->>RT: voice.candidate (끝: candidate="", sdpMid/sdpMLineIndex: null)
    Note over PC,RT: ICE + DTLS 완료 → SRTP 오디오 송수신

    Note over RT: 참가자 입퇴장 또는 WAITING → SEATING 구독 확장
    RT-->>App: voice.offer { sdp, offerId: N }
    App->>PC: setRemoteDescription (addTrack 생략) → createAnswer → setLocalDescription
    App->>RT: voice.answer { sdp, offerId: N }
```

**네트워크 단절 복구 분기**

```mermaid
sequenceDiagram
    participant App as 클라이언트 (앱)
    participant PC as RTCPeerConnection
    participant RT as 실시간 서버

    alt 미디어 경로 단절 (ICE 재시작)
        alt 브라우저 선감지
            PC-->>App: iceConnectionState === "failed"
            App->>RT: voice.restartIce
        else 서버 30초 무응답 감지
            Note over RT: 연결 상태 failed 감지
        end
        RT-->>App: voice.offer { sdp, offerId: N } (ICE 재시작)
        App->>PC: setRemoteDescription → createAnswer → setLocalDescription
        App->>RT: voice.answer { sdp, offerId: N } + 새 voice.candidate
    else WebSocket만 단절 (5분 유예 이내 같은 탭 재접속)
        Note over App,RT: 기존 RTCPeerConnection 유지 (voice.join 금지)
        App->>RT: 새 티켓으로 /ws 재연결 → room.join { interviewId }
        RT-->>App: room.participants, space.state, interview.state, voice.muted 재동기화
        opt 대기 중이던 offer 존재
            RT-->>App: voice.offer { sdp, offerId: N+1 }
            App->>PC: setRemoteDescription → createAnswer → setLocalDescription
            App->>RT: voice.answer { sdp, offerId: N+1 }
        end
    else CONNECTION_FAILED / 서버 재시작(1001) / F5 새로고침
        App->>PC: close() → new RTCPeerConnection() 재생성
        App->>RT: voice.join (첫 연결 절차부터 재시작)
    end
```

### 5.2 연동 예시 (TypeScript)

재연결(`1006`) 시 WebSocket이 교체돼도 기존 `RTCPeerConnection`이 **현재 활성 소켓**으로 시그널링을 보내도록 `socketRef`를 쓰고, `voice.offer`는 비동기 경합을 막기 위해 직렬 큐(`offerQueue`)로 처리합니다.

```ts
type VoiceServerMessage =
  | { type: "voice.offer"; payload: { sdp: string; offerId: number } }
  | { type: "voice.muted"; payload: { participantId: string; muted: boolean } }
  | {
      type: "voice.error";
      payload: { reason: string; message: string; metadata: Record<string, string> };
    };

// room.joined 수신 후 실행. 재연결 시 socketRef.current를 새 WebSocket으로 교체
const socketRef = { current: ws };
const localStream = await navigator.mediaDevices.getUserMedia({ audio: true });
const remoteAudios = new Map<string, HTMLAudioElement>();
let pc = createPeerConnection();
let hasAddedTrack = false;
let offerQueue = Promise.resolve();

socketRef.current.send(JSON.stringify({ type: "voice.join" }));

function createPeerConnection() {
  const conn = new RTCPeerConnection();

  // 원격 오디오 수신: streams[0].id === 화자 participantId
  conn.ontrack = (event) => {
    if (conn !== pc) return;
    const stream = event.streams[0];
    if (!stream) return;
    let audio = remoteAudios.get(stream.id);
    if (!audio) {
      audio = new Audio();
      remoteAudios.set(stream.id, audio);
    }
    audio.srcObject = stream;
    audio.play().catch(() => {
      // 자동재생 정책(NotAllowedError) 시 사용자 제스처 후 재시도
    });
  };

  // 클라이언트 ICE 후보 전송 (수집 종료 시 candidate: "")
  conn.onicecandidate = ({ candidate }) => {
    if (conn !== pc || socketRef.current.readyState !== WebSocket.OPEN) return;
    socketRef.current.send(
      JSON.stringify({
        type: "voice.candidate",
        payload: candidate
          ? {
              candidate: candidate.candidate,
              sdpMid: candidate.sdpMid,
              sdpMLineIndex: candidate.sdpMLineIndex,
              usernameFragment: candidate.usernameFragment,
            }
          : { candidate: "", sdpMid: null, sdpMLineIndex: null, usernameFragment: null },
      }),
    );
  };

  // 브라우저 미디어 단절 선감지 시 ICE 재시작 요청
  conn.oniceconnectionstatechange = () => {
    if (
      conn !== pc ||
      conn.iceConnectionState !== "failed" ||
      socketRef.current.readyState !== WebSocket.OPEN
    ) {
      return;
    }
    socketRef.current.send(JSON.stringify({ type: "voice.restartIce" }));
  };

  return conn;
}

// room.participants에서 참가자 제거 시 호출
function cleanupParticipantAudio(participantId: string) {
  const audio = remoteAudios.get(participantId);
  if (!audio) return;
  audio.srcObject = null;
  remoteAudios.delete(participantId);
}

// WebSocket 수신 voice.* 메시지 처리
function handleVoiceMessage(msg: VoiceServerMessage) {
  if (msg.type === "voice.offer") {
    const { sdp, offerId } = msg.payload;
    const targetPc = pc;
    offerQueue = offerQueue
      .then(async () => {
        if (targetPc !== pc) return;
        await targetPc.setRemoteDescription({ type: "offer", sdp });

        if (!hasAddedTrack) {
          localStream.getAudioTracks().forEach((track) => targetPc.addTrack(track, localStream));
          hasAddedTrack = true;
        }

        const answer = await targetPc.createAnswer();
        if (!answer.sdp || targetPc !== pc) return;
        await targetPc.setLocalDescription(answer);
        if (targetPc !== pc || socketRef.current.readyState !== WebSocket.OPEN) return;
        socketRef.current.send(
          JSON.stringify({ type: "voice.answer", payload: { sdp: answer.sdp, offerId } }),
        );
      })
      .catch((err) => {
        console.error("failed to handle voice.offer", err);
      });
  } else if (msg.type === "voice.muted") {
    // participantId별 UI 음소거 상태 반영
  } else if (msg.type === "voice.error" && msg.payload.reason === "CONNECTION_FAILED") {
    pc.close();
    pc = createPeerConnection();
    hasAddedTrack = false;
    // 실제 서비스에서는 백오프와 최대 재시도 횟수 제한 권장
    if (socketRef.current.readyState === WebSocket.OPEN) {
      socketRef.current.send(JSON.stringify({ type: "voice.join" }));
    }
  }
}
```

### 5.3 구독 그룹 · 화자 식별 · 발화 감지 · 음소거

| 단계 | 구독 그룹 | 비고 |
| --- | --- | --- |
| `WAITING` | 면접관(`INTERVIEWER`)끼리만 연결 | 면접자(`INTERVIEWEE`)는 누구와도 미연결 |
| `SEATING` · `INTERVIEWING` | 방 전체 | `SEATING` 진입 시 자동 재협상 offer 전송 |
| `FINISHED` · `CANCELED` | 없음 | 서버가 모든 음성 연결 즉시 종료 (WS 유지) |

- **화자 식별**: 원격 트랙의 `event.streams[0].id`가 화자의 `participantId`입니다.
- **발화 감지 (클라이언트 판정)**: 서버가 RFC 6464 `audioLevel` 헤더를 그대로 전달합니다. 각 화자의 `RTCRtpReceiver.getSynchronizationSources()`를 주기적으로 읽어 **기준 음량 이상 100ms → 발화 시작**, **기준 미만 또는 무패킷(DTX/음소거로 `timestamp` 미갱신) 500ms → 발화 종료**로 판정합니다(임계값·폴링 주기는 실측 결정).
- **음소거**: `voice.setMuted`는 재협상 없이 서버의 SRTP 패킷 전달만 중단합니다. 로컬 마이크 트랙 `audioTrack.enabled = false`를 함께 설정해 무음 송신을 권장합니다(브라우저 마이크 표시등 해제는 `track.stop()` 필요).

### 5.4 후속 도입 예정 (미구현)

아직 서버가 보내거나 받지 않는 설계 예정 항목입니다.

- `voice.probe`: 면접 전 네트워크·마이크 점검용 연결 요청
- `voice.offer`의 `iceServers`: TURN over TLS(443) 도입 시 첫 offer·ICE 재시작 offer에 W3C `RTCIceServer[]`(`urls`, `username`, `credential`) 포함 (생략된 재협상 offer는 이전 설정 유지)
- `voice.error`(`NETWORK_BLOCKED`): UDP와 TCP 모두 차단된 네트워크 감지 알림
