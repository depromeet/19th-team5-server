# 면접 진행 설계

담당: happyhun | 최종 갱신: 2026-12-03

## 개요

면접방 하나의 진행 단계(`WAITING` → `SEATING` → `COMMON` → `CUSTOM` → `FREE` → `FINISHED`)와 서버 타이머, 면접자 착석, 면접관 단계 넘기기와 질문 출제를 실시간 서버의 기존 WebSocket 연결 위에서 `interview.*` 메시지로 관리한다. 진행 상태는 메모리에만 두고 방이 지워지면 함께 사라진다.

## 목표와 비목표

**목표**

- 면접방 진행 단계 상태 머신과 서버 타이머를 관리하고, 단계, 착석 상태, 지금 질문이 바뀔 때 방의 모든 연결된 참가자에게 `interview.state`를 브로드캐스트한다.
- 새로 입장하거나 끊긴 뒤 재접속한 참가자(30초 유예 재접속, `4009 REPLACED` 교체 포함)에게 현재 진행 상태 스냅샷(`interview.state`)을 단건 전송한다.
- 면접자 착석(`interview.sit`)과 60초 자동 착석, 면접관의 단계 넘기기(`interview.advanceStage`)를 역할 권한과 `expectedStage`로 검증한다.
- 면접관이 면접자 한 명에게 낸 질문(`interview.askQuestion`)을 지금 질문으로 두고, 방의 모든 참가자와 나중에 들어온 참가자가 같은 질문을 보게 한다.

**비목표**

- 질문 이력 저장과 면접 종료 통지. `core` 연동에서 정한다.
- 질문지(1·2부 질문 목록) 조회와 출제한 질문이 질문지에 있는지 검증. 실시간 서버는 질문지를 모르고, 면접관이 보낸 질문 문구를 그대로 공유한다([ADR-0029](../adr/0029-interview-share-question-in-state.md)).
- 진행 상태와 타이머의 영속 저장(DB 큐, 조정 루프, 외부 상태 저장소) 및 서버 간 공유. 서버가 재시작하거나 방이 비어 지워지면 상태가 사라진다.
- 3D 좌석 배정과 착석 위치 검증. 클라이언트가 로컬에서 처리한다.
- 참가자 인증, 역할 결정, 연결 수명 주기. [면접방 설계](room.md)가 담당한다.
- 방 전체의 권한 모델. [권한(인가) 모델 설계(#11)](https://github.com/depromeet/19th-team5-server/issues/11)에서 정한다. 이 문서는 `interview.*` 메시지마다 보낼 수 있는 역할만 정한다.

## 서버별 역할

- core (Kotlin): 면접 시간표(시작 시각, 전체 길이)와 참가자 역할의 원본 데이터를 제공한다. 취소된 방이면 `GetInterview`를 `FAILED_PRECONDITION`으로 거절하고, 대기실 오픈 전이나 면접이 끝난 시점은 realtime이 시작 시각과 `duration`으로 판단한다. `GetInterview`는 시작 시각과 `duration`, 참가자 목록을 함께 돌려준다([RFC-0001](../rfc/0001-room-interview-grpc.md)). 착석 시간(60초)은 예약 데이터가 아니라 진행 규칙이라 실시간 서버가 정한다.
- realtime (Go): 면접 진행 상태 머신과 서버 타이머 관리, 지금 질문 보관, `interview.*` 메시지 파싱·권한·단계 검증, `interview.state` 단건 전송과 브로드캐스트.

## 흐름

### 상태 머신

```mermaid
stateDiagram-v2
    [*] --> WAITING : 첫 참가자 입장 (대기실 오픈 뒤, 시작 시각 전)
    [*] --> SEATING : 첫 참가자 입장 (시작 시각 경과)
    WAITING --> SEATING : 시작 시각 도달
    SEATING --> COMMON : 예약 면접자 전원 착석 또는 60초 만료
    COMMON --> CUSTOM : 1부 시간 만료 또는 interview.advanceStage
    CUSTOM --> FREE : 2부 시간 만료 또는 interview.advanceStage
    FREE --> FINISHED : 3부 시간 만료 또는 interview.advanceStage
    FINISHED --> [*] : 방 제거 또는 서버 종료
```

- 다이어그램은 `FINISHED`에서만 끝나는 것으로 그렸지만, 어느 단계에서든 방이 지워지거나 서버가 종료되면 진행 상태가 사라진다("끊김, 퇴장, 방 종료").
- 서버가 현재 단계(`stage`)와 기준 시각의 단일 진실 원천이다. 클라이언트는 `serverTime`과 로컬 시각의 차이를 보정해 `stageEndTime`까지 남은 시간을 표시한다.
- 첫 참가자가 입장할 때 시작 시각이 아직 지나지 않았으면 `WAITING`으로 시작하고 시작 시각까지 타이머를 건다. 이미 시작 시각이 지났으면 즉시 `SEATING`으로 진입한다. core는 대기실 오픈 전 입장을 거절하므로, `WAITING`은 대기실 오픈과 시작 시각 사이에 첫 입장했을 때만 생긴다.
- `WAITING`, `SEATING`, `COMMON`, `CUSTOM`, `FREE`는 각각 종료 시각(`stageEndTime`)에 도달하면 다음 단계로 자동 전이한다.
- `SEATING`부터는 각 단계의 시간을 그 단계에 실제로 들어간 시각부터 센다. 첫 입장이 시작 시각보다 늦거나 방이 다시 만들어지면 `FINISHED`도 그만큼 늦어진다.
- `FINISHED`는 종료 상태이며 타이머를 걸지 않고 `stageEndTime`을 생략한다. 방, 연결, 음성은 강제로 닫지 않고 그대로 둔다([ADR-0028](../adr/0028-interview-manage-stage-in-memory.md)). 참가자가 모두 나가면 면접방 규칙대로 방이 지워진다.
- 입장, 퇴장, 메시지, 타이머 만료는 방마다 들어온 순서대로 하나씩 처리한다. 타이머 만료는 그 타이머를 건 단계가 아직 현재 단계일 때만 전이시키고, 그 사이 다른 전이가 있었으면 무시한다.

### 입장·재접속과 스냅샷

1. 참가자가 `room.join`으로 면접방에 들어가면, 실시간 서버는 `room.joined`, `room.participants`, `space.state`를 보낸 뒤 `interview.state`를 전송한다.
2. 30초 유예 안에 재접속하거나 같은 계정의 새 연결이 이전 연결을 대신(`4009 REPLACED`)해도 같은 순서로 `interview.state`를 단건 전송한다.
3. `SEATING` 단계에서 면접관(`INTERVIEWER`)이 새로 입장해 착석 집합에 추가되면, 착석 집합이 바뀌었으므로 입장한 참가자를 포함한 방의 모든 연결된 참가자에게 `interview.state`를 브로드캐스트한다. 재접속 등 착석 집합에 변화가 없으면 입장한 참가자에게만 단건 전송한다.

### 착석 (`SEATING`)

1. `SEATING`에 진입하면 그때 방에 있는 면접관(`INTERVIEWER`)을 모두 자동 착석 처리한다. 유예(`RECONNECTING`) 중인 면접관과, 시작 시각이 지난 뒤 첫 입장으로 `SEATING`을 연 면접관 자신도 포함한다.
2. 면접자(`INTERVIEWEE`)는 착석 준비가 끝나면 `interview.sit`을 보낸다.
   - 아직 착석하지 않은 면접자가 보내면 착석 집합에 추가한다.
   - 이미 착석한 면접자가 다시 보내면 에러 없이 무시한다.
3. 예약된 면접자 수(core가 준 참가자 목록의 `INTERVIEWEE` 수) 전원이 착석하면 즉시 `COMMON`으로 전이하고 `autoSeated: false`로 방 전체에 `interview.state`를 브로드캐스트한다. 아직 전원이 아니면 갱신된 착석 집합을 담아 `SEATING` 상태의 `interview.state`를 방 전체에 브로드캐스트한다.
4. `SEATING` 타이머(초기값 60초)가 만료되면 미입장·미착석 면접자가 있더라도 `COMMON`으로 자동 전이하고 `autoSeated: true`로 방 전체에 `interview.state`를 브로드캐스트한다. 착석 집합(`seatedParticipantIds`)은 바꾸지 않는다.
5. 마지막 `interview.sit`과 60초 만료가 겹치면 먼저 처리된 쪽이 전이와 `autoSeated` 값을 정하고, 나중 것은 `SEATING`이 아니므로 전이하지 않는다. 나중에 처리된 `interview.sit`에는 `interview.error`(`invalid-stage`)를 보낸다. 클라이언트는 이미 `COMMON`의 `interview.state`를 받았으면 이 에러를 사용자에게 띄우지 않아도 된다.
6. `seatedParticipantIds`는 `participantId` 오름차순으로 정렬해 보낸다.

### 단계 넘기기

```mermaid
sequenceDiagram
    participant I as 면접관 브라우저
    participant R as 실시간 서버
    participant A as 방 전체 브라우저
    I->>R: interview.advanceStage (expectedStage: COMMON)
    Note over R: 타입 → 권한 → payload → expectedStage → 단계 검증
    R-->>A: interview.state (stage: CUSTOM, ...)
```

1. 면접관(`INTERVIEWER`)은 `COMMON`, `CUSTOM`, `FREE` 단계에서 `interview.advanceStage`로 바로 다음 단계(`COMMON → CUSTOM`, `CUSTOM → FREE`, `FREE → FINISHED`)로 넘길 수 있다.
2. 2부를 건너뛰려면 `CUSTOM`에서, 면접을 일찍 마치려면 `FREE`에서 `interview.advanceStage`를 보낸다. 1·2부에서 바로 `FINISHED`로 가는 메시지는 두지 않는다.
3. `interview.advanceStage`는 `expectedStage`를 필수로 받는다. `expectedStage`가 현재 서버 단계와 다르면 동시 클릭 경합이나 오래된 상태 기반 요청으로 보고 전이하지 않으며, 보낸 참가자에게 `interview.error`(`FAILED_PRECONDITION`)를 단건 전송한다.
4. 전이에 성공하면 이전 단계의 서버 타이머를 취소하고, 다음 단계가 `FINISHED`가 아니면 새 타이머를 예약한 뒤 방 전체에 `interview.state`를 브로드캐스트한다.

### 질문 출제

```mermaid
sequenceDiagram
    participant I as 면접관 브라우저
    participant R as 실시간 서버
    participant A as 방 전체 브라우저
    I->>R: interview.askQuestion (targetParticipantId, text)
    Note over R: 타입 → 권한 → payload → 단계 → 대상 검증
    R-->>A: interview.state (currentQuestion: {...})
```

1. 면접관(`INTERVIEWER`)은 `COMMON`, `CUSTOM`, `FREE` 단계에서 `interview.askQuestion`으로 방에 있는 면접자(`INTERVIEWEE`) 한 명에게 질문을 낸다. 1·2부 질문은 면접관 화면이 질문지에서 고른 문구를, 3부 질문은 면접관이 쓴 문구를 `text`에 담는다. 실시간 서버는 두 경우를 구분하지 않는다.
2. 실시간 서버는 출제한 면접관과 출제 시각을 붙여 지금 질문(`currentQuestion`)으로 두고, 방 전체에 `interview.state`를 브로드캐스트한다. 새로 입장하거나 재접속한 참가자는 입장 스냅샷으로 지금 질문을 받는다.
3. 지금 질문은 방에 하나다. 새 질문이 이전 질문을 대신한다. 같은 면접자에게 같은 문구를 다시 내도 `askTime`이 달라 새 질문으로 구분된다.
4. 단계가 바뀌면(타이머 만료, `interview.advanceStage`) 지금 질문을 지운다. 새 파트에 이전 파트 질문이 남지 않고, `FINISHED`에도 남지 않는다.
5. 대상은 지금 방 멤버인 면접자여야 한다. 유예(`RECONNECTING`) 중인 면접자도 방 멤버라 대상이 될 수 있다. 대상이 나중에 퇴장해도 지금 질문은 그대로 둔다.
6. 단계 경계 직후에 도착한 질문은 새 단계의 첫 질문이 된다. 요청에 `expectedStage`를 받지 않는다.

### 끊김, 퇴장, 방 종료

- WebSocket이 끊겨 유예(`RECONNECTING`)에 들어가도 참가자의 면접 진행·착석 상태는 유지한다. 유예 중에 그 참가자에게 보낼 `interview.state`는 면접방이 버린다.
- `room.leave`나 30초 유예 만료로 퇴장하면 연결된 멤버 목록에서 제거한다. `SEATING` 단계에서 착석 집합에 있던 참가자가 퇴장한 경우 착석 집합에서도 제거하고, 집합이 바뀌었으므로 방 전체에 `interview.state`를 브로드캐스트한다. `COMMON` 이후에는 착석 판정이 끝났으므로 착석 집합을 건드리지 않는다. 그래서 `COMMON`부터 `seatedParticipantIds`에는 나간 참가자가 남을 수 있고, 그 뒤에 처음 들어온 참가자는 들어가지 않는다.
- 방에 남은 참가자가 없어 방이 실제로 제거되거나 서버가 종료되면 진행 중인 서버 타이머를 즉시 정지한다.
- 방이 지워지면 어느 단계였든 진행 상태가 사라진다. 다시 들어오면 방을 새로 만들고, 시작 시각을 기준으로 `WAITING`이나 `SEATING`부터 다시 시작한다. `FINISHED` 뒤에 방이 지워진 경우도 같다. core가 면접 종료를 알고 재입장을 막기 전까지는 이 경로를 막지 않는다.

### 면접방과의 경계

면접 진행은 면접방이 확인한 참가자 ID와 역할로만 참가자를 구분한다. 메시지를 보낸 사람은 payload가 아니라 메시지가 들어온 연결로 정한다([면접방 설계](room.md) "방 안 기능과의 경계").

| 보내는 쪽 → 받는 쪽 | 내용 |
| --- | --- |
| 면접방 → 면접 진행 | 그 방의 예약(시작 시각, 단계별 시간, 참가자 목록). core에서 받은 뒤 면접 진행 방을 만들며 넘기고, 예약 면접자 수는 목록에서 센다. 입장·재접속(`room.join`, 참가자 ID·역할), 퇴장(`room.leave`, 유예 만료), 방 제거·서버 종료, 들어온 `interview.*` 메시지 |
| 면접 진행 → 면접방 | 참가자 한 명에게 보낼 `interview.*` 메시지 |

## API

**WebSocket** (브라우저 ↔ realtime)

- 공통 메시지 봉투(`type`, `payload`), 대소문자 구분, 같은 필드 이름 중복 거부, 잘못된 UTF-8 거부, `payload` 생략·`null` 처리, 객체가 아닌 `payload` 거부, 모르는 필드 무시, 에러 형식은 [면접방 설계](room.md) "API"와 [ADR-0018](../adr/0018-voice-signaling.md)을 따른다.
- `room.joined`를 받기 전에 보낸 `interview.*` 메시지는 면접방이 `room.error`(`not-joined`)로 거절한다([면접방 설계](room.md) "입장").

| 타입 | 방향 | 권한 | payload | 용도 |
| --- | --- | --- | --- | --- |
| `interview.sit` | 클라이언트 → 서버 | `INTERVIEWEE` | 없음 | `SEATING` 단계에서 면접자 착석 보고 |
| `interview.advanceStage` | 클라이언트 → 서버 | `INTERVIEWER` | `expectedStage` | 바로 다음 단계로 전이(`COMMON→CUSTOM`, `CUSTOM→FREE`, `FREE→FINISHED`) |
| `interview.askQuestion` | 클라이언트 → 서버 | `INTERVIEWER` | `targetParticipantId`, `text` | `COMMON`, `CUSTOM`, `FREE` 단계에서 면접자 한 명에게 질문 출제 |
| `interview.state` | 서버 → 클라이언트 | - | `stage`, `serverTime`, `stageStartTime`, `stageEndTime`?, `stageDurations`, `seatedParticipantIds`, `autoSeated`, `currentQuestion`? | 입장·재접속 단건 스냅샷 및 단계·착석·지금 질문 변경 시 방 전체 브로드캐스트 |
| `interview.error` | 서버 → 클라이언트 | - | `reason`, `message`, `metadata` | 처리하지 못한 메시지 단건 에러 |

| 필드 | 타입 | 설명 |
| --- | --- | --- |
| `expectedStage` | string | 클라이언트가 알고 있는 현재 단계. 필수다. 허용 값은 `WAITING`, `SEATING`, `COMMON`, `CUSTOM`, `FREE`, `FINISHED` |
| `stage` | string | 현재 서버 단계. `WAITING`, `SEATING`, `COMMON`, `CUSTOM`, `FREE`, `FINISHED` 중 하나. 나중에 값이 늘 수 있으므로 클라이언트는 모르는 값을 받아도 멈추지 않게 처리한다 |
| `serverTime` | string | 이 스냅샷을 만든 서버 시각. RFC 3339 UTC 문자열이고 소수 초는 밀리초 3자리로 고정한다(예: `2026-12-05T13:01:00.000Z`). ECMAScript `Date.parse`가 표준으로 해석하는 형식이다 |
| `stageStartTime` | string | 현재 단계가 시작된 시각. `serverTime`과 같은 형식 |
| `stageEndTime` | string (선택) | 현재 단계가 자동으로 끝나는 시각. `serverTime`과 같은 형식. `FINISHED` 단계에서는 생략한다 |
| `stageDurations` | object | 단계별 제한 시간(단위: 초, 정수). `seatingDurationSeconds`, `commonDurationSeconds`, `customDurationSeconds`, `freeDurationSeconds`를 담는다 |
| `seatedParticipantIds` | array | 착석한 참가자의 `participantId` 목록. 오름차순 정렬. 착석한 참가자가 없으면 빈 배열(`[]`). `SEATING`까지는 지금 상태이고, `COMMON`부터는 착석 판정이 끝난 시점의 기록이다. `COMMON`부터 클라이언트는 이 목록과 관계없이 방의 모든 참가자를 자리에 앉힌다 |
| `targetParticipantId` | string | `interview.askQuestion`: 질문을 받을 면접자의 `participantId`. 필수이며 빈 문자열을 허용하지 않는다 |
| `text` | string | `interview.askQuestion`: 질문 문구. 필수이며 빈 문자열을 허용하지 않는다. 길이는 WebSocket 메시지 크기 제한만 받는다. 메시지 전체가 32768바이트를 넘으면 `interview.error` 없이 연결이 `1009`로 닫히고 질문은 적용되지 않으므로, 면접관 화면이 이보다 짧게 보낸다 |
| `currentQuestion` | object (선택) | 지금 질문. `targetParticipantId`(질문을 받는 면접자), `interviewerParticipantId`(출제한 면접관), `text`, `askTime`(출제 시각, `serverTime`과 같은 형식)을 담는다. 지금 질문이 없으면 생략한다. 대상이나 출제한 면접관이 나가도 지금 질문은 남으므로, 두 ID가 `room.participants`에 없을 수 있다. 이때 클라이언트는 이름 없이 표시한다 |
| `autoSeated` | boolean | 60초 타이머 만료로 `COMMON`에 들어갔으면 `true`이고, 이후 `CUSTOM`, `FREE`, `FINISHED`의 스냅샷에서도 `true`를 유지한다. `WAITING`, `SEATING`과 전원 착석으로 `COMMON`에 들어간 경우는 `false` |

### 에러 (`interview.error`)

클라이언트 메시지는 **메시지 타입 확인(`INVALID_MESSAGE`, `unknown-type`) → 권한 검사(`PERMISSION_DENIED`) → payload 검사(`INVALID_MESSAGE`) → `expectedStage` 비교 → 현재 단계에서 허용되는 동작인지 검사 → 대상 검사(셋 다 `FAILED_PRECONDITION`)** 순서로 검증한다. `expectedStage`는 `interview.advanceStage`에만, 대상은 `interview.askQuestion`에만 있다. 메시지 타입은 면접방이 봉투에서 이미 읽어 두므로, 권한을 payload보다 먼저 검사한다. 모르는 타입은 권한을 따질 동작이 없으므로 권한보다 먼저 거절한다. `expectedStage`를 먼저 비교하므로 면접관 두 명이 동시에 누르면 두 번째 요청은 다음 단계가 무엇이든 `stage-mismatch`를 받는다. 같은 `reason`은 항상 같은 `metadata` 키 집합을 가진다.

봉투 단계의 오류(JSON 형식 오류, 잘못된 UTF-8, 같은 필드 이름 중복, 객체가 아닌 `payload`)는 면접방이 봉투를 파싱하며 먼저 걸러 `room.error`로 답하므로 `interview.error`로는 나가지 않는다.

| `reason` | `metadata` 키 | `cause` 값 | 언제 |
| --- | --- | --- | --- |
| `INVALID_MESSAGE` | `cause`, `field` | `unknown-type` | `interview.` 뒤의 타입을 모르거나 서버 → 클라이언트 전용 타입(`interview.state`, `interview.error`)을 보냄 (`field`: `/type`) |
| `INVALID_MESSAGE` | `cause`, `field` | `wrong-field-type` | 필드 타입 오류 (`field`: 그 필드) |
| `INVALID_MESSAGE` | `cause`, `field` | `missing-field` | 필수 필드(`expectedStage`, `targetParticipantId`, `text`) 누락 또는 빈 문자열 (`field`: `/payload/expectedStage`, `/payload/targetParticipantId`, `/payload/text`) |
| `INVALID_MESSAGE` | `cause`, `field` | `invalid-field-value` | `expectedStage`가 허용 단계 값이 아님 (`field`: `/payload/expectedStage`) |
| `PERMISSION_DENIED` | `cause` | `role-not-allowed` | 허용되지 않은 역할이 메시지를 보냄(`INTERVIEWER`가 `interview.sit`, `INTERVIEWEE`가 `interview.advanceStage`·`interview.askQuestion`) |
| `FAILED_PRECONDITION` | `cause` | `stage-mismatch` | `expectedStage`가 현재 서버 단계와 다름(동시 클릭 경합 등) |
| `FAILED_PRECONDITION` | `cause` | `invalid-stage` | 현재 단계에서 허용되지 않는 동작(`SEATING` 외에서 `interview.sit`, `WAITING`/`SEATING`/`FINISHED`에서 `interview.advanceStage`·`interview.askQuestion`) |
| `FAILED_PRECONDITION` | `cause` | `invalid-target` | `targetParticipantId`가 지금 방 멤버인 면접자가 아님(나갔거나, 없는 ID이거나, 면접관) |

`PERMISSION_DENIED`와 `FAILED_PRECONDITION`에는 호출자 역할이나 현재 단계를 담지 않는다. 클라이언트는 역할을 `room.participants`로, 현재 단계를 먼저 도착하는 `interview.state`로 이미 안다.

`message`는 `cause`마다 고정된 문제 설명 문구에 해결 방법을 붙인다.

## 관련 결정

- [ADR-0018: 음성 시그널링은 서버만 offer를 만들고 W3C 이름과 AIP-193 에러 형식을 쓴다](../adr/0018-voice-signaling.md)
- [ADR-0020: 면접방 입장은 연결 뒤 메시지로 하고, 참가자 목록은 바뀔 때마다 전체를 보낸다](../adr/0020-room-join-by-message-and-send-whole-list.md)
- [ADR-0028: 면접 진행 단계와 타이머는 실시간 서버 메모리에서 관리하고, 단계 전이는 `expectedStage`를 받는 전이 메시지로 한다](../adr/0028-interview-manage-stage-in-memory.md)
- [ADR-0029: 출제한 질문은 `interview.state`의 지금 질문으로 공유하고, 실시간 서버는 질문 문구를 검증하지 않는다](../adr/0029-interview-share-question-in-state.md)
- [ADR-0030: 실시간 서버는 core의 `GetInterview` 하나로 면접 시간표와 참가자 목록을 받는다](../adr/0030-room-get-interview-over-grpc.md)
- [ADR-0031: 실시간 서버는 JWKS 캐시를 직접 짜고, 면접 진행 방은 core 예약을 받은 뒤 만든다](../adr/0031-realtime-own-jwks-cache-and-start-interview-after-reservation.md)
