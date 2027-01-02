# 면접 진행 설계

담당: happyhun | 최종 갱신: 2026-12-25

## 개요

면접방 하나의 진행 단계(`WAITING` → `SEATING` → `INTERVIEWING` → `FINISHED`)와 서버 타이머, 면접자 착석, 면접관 단계 넘기기와 질문 출제를 실시간 서버의 기존 WebSocket 연결 위에서 `interview.*` 메시지로 관리한다. 진행 상태는 메모리에만 두고 방이 지워지면 함께 사라진다.

## 목표와 비목표

**목표**

- 면접방 진행 단계 상태 머신과 서버 타이머를 관리하고, 단계, 착석 상태, 지금 질문이 바뀔 때 방의 모든 연결된 참가자에게 `interview.state`를 브로드캐스트한다.
- 새로 입장하거나 끊긴 뒤 재접속한 참가자(5분 유예 재접속, `4009 REPLACED` 교체 포함)에게 현재 진행 상태 스냅샷(`interview.state`)을 단건 전송한다.
- 면접자 착석(`interview.sit`)과 60초 자동 착석, 면접관의 단계 넘기기(`interview.advanceStage`)를 역할 권한과 `expectedStage`로 검증한다.
- 면접관이 면접자 한 명에게 낸 질문(`interview.askQuestion`)을 지금 질문으로 두고, 방의 모든 참가자와 나중에 들어온 참가자가 같은 질문을 보게 한다.

**비목표**

- 질문 이력의 저장 방식과 조회. core가 담당한다.
- 질문지(면접관이 준비한 질문 목록) 조회와 출제한 질문이 질문지에 있는지 검증. 실시간 서버는 질문지를 모르고, 면접관이 보낸 질문 문구를 그대로 공유한다([ADR-0029](../adr/0029-interview-share-question-in-state.md)).
- 진행 상태와 타이머의 영속 저장(DB 큐, 조정 루프, 외부 상태 저장소) 및 서버 간 공유. 서버가 재시작하거나 방이 비어 지워지면 상태가 사라진다.
- 3D 좌석 배정과 착석 위치 검증. 클라이언트가 로컬에서 처리한다.
- 참가자 인증, 역할 결정, 연결 수명 주기. [면접방 설계](room.md)가 담당한다.
- 방 전체의 권한 모델. [권한(인가) 모델 설계(#11)](https://github.com/depromeet/19th-team5-server/issues/11)에서 정한다. 이 문서는 `interview.*` 메시지마다 보낼 수 있는 역할만 정한다.

## 서버별 역할

- core (Kotlin): 면접 시간표(대기실 오픈 시각, 시작 시각, 전체 길이)와 참가자 역할의 원본 데이터를 제공한다. 취소됐거나 종료 보고를 받은 방이면 `GetInterview`를 `FAILED_PRECONDITION`으로 거절한다. 대기실 오픈 전·노쇼 판정 이후 미출석자·면접 종료 뒤 입장은 realtime이 `waiting_room_open_time`, `start_time`, `duration`으로 막는다. 착석 시간(60초)과 노쇼 판정 시간(대기실 오픈+10분)은 진행 규칙이라 실시간 서버가 정한다.
- realtime (Go): 면접 진행 상태 머신과 서버 타이머(단계·노쇼 판정) 관리, 지금 질문 보관, 출제한 질문의 저장 요청(`CreateInterviewQuestion`), `interview.*` 메시지 파싱·권한·단계 검증, `interview.state` 단건 전송과 브로드캐스트, 방 취소(`CancelInterview`)와 종료(`FinishInterview`) 통지(실패하면 5번까지 보낸다).

## 흐름

### 상태 머신

```mermaid
stateDiagram-v2
    [*] --> WAITING : 첫 참가자 입장 (시작 시각 전, 시연방은 항상, 자유방은 시작 전)
    [*] --> SEATING : 첫 참가자 입장 (시작 시각 경과)
    WAITING --> CANCELED : 대기실 오픈+10분 출석 인원 미달 (INT-04)
    WAITING --> SEATING : 시작 시각 도달 (시연방은 interview.advanceStage, 자유방은 운영자 시작)
    SEATING --> CANCELED : 중도 이탈로 한쪽 역할 0명 (INT-11)
    SEATING --> INTERVIEWING : 출석 면접자 전원 착석 또는 60초 만료
    INTERVIEWING --> CANCELED : 중도 이탈로 한쪽 역할 0명 (INT-11)
    INTERVIEWING --> FINISHED : 면접 시간 만료 또는 interview.advanceStage
    FINISHED --> [*] : 방 제거 또는 서버 종료
    CANCELED --> [*] : 방 제거 또는 서버 종료
```

- 다이어그램은 `FINISHED`·`CANCELED`에서만 끝나는 것으로 그렸지만, 어느 단계에서든 방이 지워지거나 서버가 종료되면 진행 상태가 사라진다("끊김, 퇴장, 방 종료").
- 서버가 현재 단계(`stage`)와 기준 시각의 단일 진실 원천이다. 클라이언트는 `serverTime`과 로컬 시각의 차이를 보정해 `stageEndTime`까지 남은 시간을 표시한다.
- 첫 참가자가 입장할 때 시작 시각이 아직 지나지 않았으면 `WAITING`으로 시작하고 시작 시각까지 타이머를 건다. 정규방이고 `waiting_room_open_time + 10분 < start_time`이면 대기실 오픈+10분에 노쇼 판정 타이머를 함께 건다(`RSV-05`, `INT-04`).
- 노쇼 판정 시점에 마이크 체크를 마쳐 출석한 인원(`INT-01`, `Attend`로 받는다. 대기실 중 일시 퇴장자 포함)이 미달(면접관 0명, 면접자 0명, 또는 1:1)이면 `CANCELED`(`cancelReason: "INSUFFICIENT_PARTICIPANTS"`)로 전이하고 방의 음성 연결을 즉시 닫으며 core에 `CancelInterview`를 보고한다([ADR-0052](../adr/0052-room-waiting-timeline-attendance-and-noshow-cancel.md)). 인원이 충족(1:2, 2:1, 2:2)되면 `SEATING`의 전원 착석 기준을 출석 면접자 수로 갱신한다(`INT-06`).
  - 출석 기록(`RecordAttendance`)이 진행 중이면 판정을 미루고 마지막 결과가 온 뒤에 한다. 판정 직전에 마이크 체크를 마친 참가자를 core와 같게 센다 ([ADR-0055](../adr/0055-reservation-core-confirms-no-show-by-time.md))
- `WAITING`, `SEATING`, `INTERVIEWING`은 각각 종료 시각(`stageEndTime`)에 도달하면 다음 단계로 자동 전이한다.
- core는 면접 전체 길이(`duration`)를 시작 시각부터 세어 준다. `INTERVIEWING`은 착석이 언제 끝났든 시작 시각 + `duration`에 끝난다([ADR-0041](../adr/0041-interview-merge-parts-into-one-stage.md)).
- `SEATING`은 실제로 들어간 시각부터 60초를 센다. 그래서 첫 입장이 시작 시각보다 늦으면 `INTERVIEWING`이 그만큼 짧아진다.
- 시연방은 위 규칙과 다르다. 아래 "시연방"을 본다.
- `FINISHED`와 `CANCELED`는 종료 상태이며 타이머를 걸지 않고 `stageEndTime`을 생략한다. 비시연방이 정상 종료 또는 면접관 조기 종료로 `FINISHED`에 들어가면 core에 `FinishInterview`로 실제 종료 시각을 비동기 통지한다(`INT-08`, [ADR-0053](../adr/0053-room-five-minute-grace-dropout-and-finish.md)). WebSocket 연결과 방은 종료·취소 화면 표시를 위해 그대로 두고, 방의 음성 연결은 즉시 닫는다([ADR-0051](../adr/0051-voice-group-subscription-and-close-on-finish.md), [서비스 정책](../policy.md) `INT-08`). 참가자가 모두 나가면 면접방 규칙대로 방이 지워진다.
- 입장, 퇴장, 메시지, 타이머 만료는 방마다 들어온 순서대로 하나씩 처리한다. 타이머 만료는 그 타이머를 건 단계가 아직 현재 단계일 때만 전이시키고, 그 사이 다른 전이가 있었으면 무시한다.

### 시연방

시연에서는 예약 시각을 기다리지 않고 참가자들이 준비되는 대로 면접을 시작하고, 같은 방으로 여러 번 다시 시연한다([#102](https://github.com/depromeet/19th-team5-server/issues/102)). 실시간 서버 설정(`-demo_interview_ids`)에 적은 면접방들만 시연방이고, 나머지 방은 위 규칙 그대로다.

- 시작 시각과 관계없이 첫 참가자가 들어오면 `WAITING`으로 시작한다. `WAITING`에는 타이머를 걸지 않고 `stageEndTime`을 생략한다.
- 면접관이 `interview.advanceStage`(`expectedStage: "WAITING"`)를 보내면 바로 `SEATING`으로 넘어간다. 이후 착석 규칙은 같다.
- `INTERVIEWING`은 시작 시각이 아니라 실제로 `SEATING`에 들어간 시각부터 `duration`을 세어 끝난다.
- 참가자가 모두 나가 방이 지워지면 진행 상태가 사라지므로, 다시 들어오면 `WAITING`부터 다시 시연할 수 있다.
- 자유방(아래)이 이 기능을 대신한다. 클라이언트가 자유방으로 옮긴 뒤 지운다([RFC-0005](../rfc/0005-reservation-demo-room.md) 8절).
- 시연방인지는 core 계약(`GetInterview`)이나 응답 필드로 알리지 않는다. 시연에만 쓰는 임시 규칙이라 계약에 남기지 않고, FE도 같은 방 ID를 설정으로 둔다. 로컬은 시연이 끝나면 설정에서 지우고, 공용 개발 서버는 상시로 둔다([인프라 설계](infra.md) "공용 개발 서버").

### 자유방

자유방(`RSV-12`)은 운영자가 관리자 페이지에서 시작한다. core가 `schedule_type`으로 알리고, 시작했는지는 `start_time`이 있는지로만 판단한다. 시작을 알아내는 방법은 [면접방 설계](room.md) "자유방의 대기실 조회"에 있다.

- `WAITING`에는 타이머를 걸지 않고 `stageEndTime`을 생략한다. 노쇼 판정을 하지 않고, 면접관의 `interview.advanceStage`(`expectedStage: "WAITING"`)는 정규방처럼 거절한다.
- 시작하면 `SEATING`으로 넘어간다. 그때 방에 있는 면접자(재접속 유예 포함) 전원이 앉으면 `INTERVIEWING`이 된다. 면접자가 없으면 1명을 기준으로 한다.
- `INTERVIEWING`은 `start_time + duration`에 끝난다. 시작을 늦게 알아도 core가 계산한 종료 시각과 같다.
- 중도 이탈을 확정하지 않고, 한쪽 역할이 0명이어도 취소하지 않는다.
- 질문 저장과 종료 보고는 정규방과 같다.

### 입장·재접속과 스냅샷

1. 참가자가 `room.join`으로 면접방에 들어가면, 실시간 서버는 `room.joined`, `room.participants`, `space.state`를 보낸 뒤 `interview.state`를 전송한다.
2. 5분 유예 안에 재접속하거나 같은 계정의 새 연결이 이전 연결을 대신(`4009 REPLACED`)해도 같은 순서로 `interview.state`를 단건 전송한다.
3. `SEATING` 단계에서 면접관(`INTERVIEWER`)이 새로 입장해 착석 집합에 추가되면, 착석 집합이 바뀌었으므로 입장한 참가자를 포함한 방의 모든 연결된 참가자에게 `interview.state`를 브로드캐스트한다. 재접속 등 착석 집합에 변화가 없으면 입장한 참가자에게만 단건 전송한다.

### 착석 (`SEATING`)

1. `SEATING`에 진입하면 그때 방에 있는 면접관(`INTERVIEWER`)을 모두 자동 착석 처리한다. 유예(`RECONNECTING`) 중인 면접관과, 시작 시각이 지난 뒤 첫 입장으로 `SEATING`을 연 면접관 자신도 포함한다.
2. 면접자(`INTERVIEWEE`)는 착석 준비가 끝나면 `interview.sit`을 보낸다.
   - 아직 착석하지 않은 면접자가 보내면 착석 집합에 추가한다.
   - 이미 착석한 면접자가 다시 보내면 에러 없이 무시한다.
3. 노쇼 판정 시각 전까지 출석한 면접자 수(`INT-06`, 시연방이나 노쇼 판정을 거치지 않은 경우는 예약 면접자 수) 전원이 착석하면 즉시 `INTERVIEWING`으로 전이하고 `autoSeated: false`로 방 전체에 `interview.state`를 브로드캐스트한다. 아직 전원이 아니면 갱신된 착석 집합을 담아 `SEATING` 상태의 `interview.state`를 방 전체에 브로드캐스트한다.
4. `SEATING` 타이머(초기값 60초)가 만료되면 미입장·미착석 면접자가 있더라도 `INTERVIEWING`으로 자동 전이하고 `autoSeated: true`로 방 전체에 `interview.state`를 브로드캐스트한다. 착석 집합(`seatedParticipantIds`)은 바꾸지 않는다.
5. 마지막 `interview.sit`과 60초 만료가 겹치면 먼저 처리된 쪽이 전이와 `autoSeated` 값을 정하고, 나중 것은 `SEATING`이 아니므로 전이하지 않는다. 나중에 처리된 `interview.sit`에는 `interview.error`(`invalid-stage`)를 보낸다. 클라이언트는 이미 `INTERVIEWING`의 `interview.state`를 받았으면 이 에러를 사용자에게 띄우지 않아도 된다.
6. `seatedParticipantIds`는 `participantId` 오름차순으로 정렬해 보낸다.

### 단계 넘기기

```mermaid
sequenceDiagram
    participant I as 면접관 브라우저
    participant R as 실시간 서버
    participant A as 방 전체 브라우저
    I->>R: interview.advanceStage (expectedStage: INTERVIEWING)
    Note over R: 타입 → 권한 → payload → expectedStage → 단계 검증
    R-->>A: interview.state (stage: FINISHED, ...)
```

1. 면접관(`INTERVIEWER`)은 `INTERVIEWING` 단계에서 `interview.advanceStage`로 면접을 일찍 마칠 수 있다(`INTERVIEWING → FINISHED`, [ADR-0041](../adr/0041-interview-merge-parts-into-one-stage.md)). 시연방에서는 `WAITING`에서도 보내 면접을 시작할 수 있다(`WAITING → SEATING`).
2. `interview.advanceStage`는 `expectedStage`를 필수로 받는다. `expectedStage`가 현재 서버 단계와 다르면 동시 클릭 경합이나 오래된 상태 기반 요청으로 보고 전이하지 않으며, 보낸 참가자에게 `interview.error`(`FAILED_PRECONDITION`)를 단건 전송한다.
3. 면접 시작 시각(`SEATING`이 시작되는 예약 시작 시각, 자유방은 운영자가 시작한 시각)부터 15분이 지나기 전의 조기 종료는 `too-early-to-finish`로 거절하고 면접을 계속 진행한다(`INT-08`). 착석이 일찍 끝나도 기준은 바뀌지 않는다. 최소 시간은 실시간 서버 설정 `-early_finish_after`(기본 `15m`)이고, 0은 E2E에서만 쓴다. 시연방에는 적용하지 않는다.
4. 전이에 성공하면 서버 타이머를 취소하고 방 전체에 `interview.state`를 브로드캐스트한다.

### 질문 출제

```mermaid
sequenceDiagram
    participant I as 면접관 브라우저
    participant R as 실시간 서버
    participant A as 방 전체 브라우저
    participant S as core
    I->>R: interview.askQuestion (targetParticipantId, text)
    Note over R: 타입 → 권한 → payload → 단계 → 대상 → 저장 중 검증
    R->>S: CreateInterviewQuestion
    S-->>R: question_id
    R-->>A: interview.state (currentQuestion: {questionId, ...})
```

1. 면접관(`INTERVIEWER`)은 `INTERVIEWING` 단계에서 `interview.askQuestion`으로 방에 있는 면접자(`INTERVIEWEE`) 한 명에게 질문을 낸다. 면접관 화면이 질문지에서 고른 문구든 면접관이 쓴 문구든 `text`에 담고, 실시간 서버는 둘을 구분하지 않는다.
2. 실시간 서버는 core의 `CreateInterviewQuestion`으로 질문을 저장한 뒤([ADR-0054](../adr/0054-interview-save-question-before-share.md)), 발급받은 `questionId`, 출제한 면접관, 출제 시각을 붙여 지금 질문(`currentQuestion`)으로 두고 방 전체에 `interview.state`를 브로드캐스트한다. 시연방은 저장하지 않고 `questionId` 없이 바로 공유한다. 새로 입장하거나 재접속한 참가자는 입장 스냅샷으로 지금 질문을 받는다.
   - 저장하는 동안(최대 5초) 방에 온 다음 질문은 `question-pending`으로 거절한다.
   - 저장에 실패하면 출제한 면접관에게만 `interview.error`를 보내고 지금 질문을 바꾸지 않는다. 저장하는 사이 `INTERVIEWING`이 끝났으면 `invalid-stage`를 보낸다.
   - `request_id`는 호출마다 새로 만든다. 응답이 늦거나 단계가 끝난 경우 화면에 보이지 않은 질문이 core에 남을 수 있고, 다시 보내면 중복 저장된다.
3. 지금 질문은 방에 하나다. 새 질문이 이전 질문을 대신한다. 같은 면접자에게 같은 문구를 다시 내도 `askTime`이 달라 새 질문으로 구분된다.
4. 단계가 바뀌면(타이머 만료, `interview.advanceStage`) 지금 질문을 지운다. `FINISHED`에는 지금 질문이 남지 않는다.
5. 대상은 지금 방 멤버인 면접자여야 한다. 유예(`RECONNECTING`) 중인 면접자도 방 멤버라 대상이 될 수 있다. 대상이 나중에 퇴장해도 지금 질문은 그대로 둔다.
6. 요청에 `expectedStage`를 받지 않는다. 면접이 끝난 직후에 도착한 질문은 `invalid-stage`로 거절한다.

### 끊김, 퇴장, 방 종료

- WebSocket이 끊겨 유예(`RECONNECTING`)에 들어가도 참가자의 면접 진행·착석 상태는 유지한다. 유예 중에 그 참가자에게 보낼 `interview.state`는 면접방이 버린다.
- `room.leave`, `WAITING` 5분 유예 만료, 시연방과 자유방의 5분 유예 만료, 자유방의 예약 취소·역할 변경, 노쇼 내보내기, 출석 기록 실패로 퇴장하면 연결된 멤버 목록에서 제거한다(출석 집합은 유지). `SEATING` 단계에서 착석 집합에 있던 참가자가 퇴장한 경우 착석 집합에서도 제거하고, 집합이 바뀌었으므로 방 전체에 `interview.state`를 브로드캐스트한다. `INTERVIEWING` 이후에는 착석 판정이 끝났으므로 착석 집합을 건드리지 않는다. 그래서 `INTERVIEWING`부터 `seatedParticipantIds`에는 나간 참가자가 남을 수 있고, 그 뒤에 처음 들어온 참가자는 들어가지 않는다.
- 정규방에서 `SEATING`·`INTERVIEWING` 중 5분 유예가 만료되어 중도 이탈이 확정되면 출석 집합과 연결된 멤버 목록에서 영구 제거한다(`SEATING`일 때만 착석 집합에서도 제거). 남은 출석 참가자 중 면접관 수 또는 면접자 수가 0명이 되면 `CANCELED`(`cancelReason: "ROLE_EMPTY"`)로 전이하고 방의 음성 연결을 즉시 닫으며 core에 `CancelInterview(ROLE_EMPTY)`를 보고한다(`INT-11`, [ADR-0053](../adr/0053-room-five-minute-grace-dropout-and-finish.md)). 한쪽 역할이 1명 이상 남아 있으면 면접을 계속 진행한다.
- 방에 남은 참가자가 없어 방이 실제로 제거되거나 서버가 종료되면 진행 중인 서버 타이머를 즉시 정지한다.
- 방이 지워지면 어느 단계였든 진행 상태가 사라진다. 다시 들어오면 방을 새로 만들고, 시작 시각을 기준으로 `WAITING`이나 `SEATING`부터 다시 시작한다(시연방은 항상 `WAITING`, 자유방은 운영자가 시작했는지에 따른다). 비시연방이 `FINISHED`·`CANCELED` 뒤에 지워졌으면 core가 종료·취소 보고를 받은 상태라 `GetInterview`를 거절하고, 재입장은 `4012`로 닫힌다. 보고가 core에 닿지 못했으면 시각 검사만 남아, 예정 종료 시각 전에 조기 종료한 정규방의 재입장이 `4012` 대신 `4010`으로 닫힐 수 있고, 자유방은 `SEATING`부터 다시 시작한다.

### 면접방과의 경계

면접 진행은 면접방이 확인한 참가자 ID와 역할로만 참가자를 구분한다. 메시지를 보낸 사람은 payload가 아니라 메시지가 들어온 연결로 정한다([면접방 설계](room.md) "방 안 기능과의 경계").

| 보내는 쪽 → 받는 쪽 | 내용 |
| --- | --- |
| 면접방 → 면접 진행 | 그 방의 면접방 ID와 예약(대기실 오픈 시각, 시작 시각, 전체 길이, 참가자 목록). core에서 받은 뒤 면접 진행 방을 만들며 넘기고, 예약 면접자 수는 목록에서 센다. 면접방 ID는 진입점이 시연방인지 가리는 데만 쓴다. 입장·재접속(`room.join`, 참가자 ID·회원 ID·역할), 퇴장(`room.leave`, `WAITING`·시연방·자유방 유예 만료, 자유방의 예약 취소·역할 변경), 중도 이탈 확정(정규방의 `SEATING`·`INTERVIEWING` 5분 유예 만료), 자유방의 시작(시작 시각), 출석(마이크 체크 기록 성공), 출석 기록의 시작과 끝(노쇼 판정 보류·해제), 노쇼 내보내기와 기록 실패의 퇴장, 방 제거·서버 종료, 들어온 `interview.*` 메시지 |
| 면접 진행 → 면접방 | 참가자 한 명에게 보낼 `interview.*` 메시지, 단계 전이 알림(면접방이 음성 구독 그룹 전환과 `FINISHED`·`CANCELED` 음성 종료에 쓴다) |

## API

**WebSocket** (브라우저 ↔ realtime)

- 공통 메시지 봉투(`type`, `payload`), 대소문자 구분, 같은 필드 이름 중복 거부, 잘못된 UTF-8 거부, `payload` 생략·`null` 처리, 객체가 아닌 `payload` 거부, 모르는 필드 무시, 에러 형식은 [면접방 설계](room.md) "API"와 [ADR-0018](../adr/0018-voice-signaling.md)을 따른다.
- `room.joined`를 받기 전에 보낸 `interview.*` 메시지는 면접방이 `room.error`(`not-joined`)로 거절한다([면접방 설계](room.md) "입장").

| 타입 | 방향 | 권한 | payload | 용도 |
| --- | --- | --- | --- | --- |
| `interview.sit` | 클라이언트 → 서버 | `INTERVIEWEE` | 없음 | `SEATING` 단계에서 면접자 착석 보고 |
| `interview.advanceStage` | 클라이언트 → 서버 | `INTERVIEWER` | `expectedStage` | 면접 조기 종료(`INTERVIEWING→FINISHED`), 시연방의 면접 시작(`WAITING→SEATING`) |
| `interview.askQuestion` | 클라이언트 → 서버 | `INTERVIEWER` | `targetParticipantId`, `text` | `INTERVIEWING` 단계에서 면접자 한 명에게 질문 출제 |
| `interview.state` | 서버 → 클라이언트 | - | `stage`, `serverTime`, `stageStartTime`, `stageEndTime`?, `seatedParticipantIds`, `autoSeated`, `currentQuestion`?, `cancelReason`? | 입장·재접속 단건 스냅샷 및 단계·착석·지금 질문 변경 시 방 전체 브로드캐스트 |
| `interview.error` | 서버 → 클라이언트 | - | `reason`, `message`, `metadata` | 처리하지 못한 메시지 단건 에러 |

| 필드 | 타입 | 설명 |
| --- | --- | --- |
| `expectedStage` | string | 클라이언트가 알고 있는 현재 단계. 필수다. 허용 값은 `WAITING`, `SEATING`, `INTERVIEWING`, `FINISHED`, `CANCELED` |
| `stage` | string | 현재 서버 단계. `WAITING`, `SEATING`, `INTERVIEWING`, `FINISHED`, `CANCELED` 중 하나. 나중에 값이 늘 수 있으므로 클라이언트는 모르는 값을 받아도 멈추지 않게 처리한다 |
| `serverTime` | string | 이 스냅샷을 만든 서버 시각. RFC 3339 UTC 문자열이고 소수 초는 밀리초 3자리로 고정한다(예: `2026-12-05T13:01:00.000Z`). ECMAScript `Date.parse`가 표준으로 해석하는 형식이다 |
| `stageStartTime` | string | 현재 단계가 시작된 시각. `serverTime`과 같은 형식 |
| `stageEndTime` | string (선택) | 현재 단계가 자동으로 끝나는 시각. `serverTime`과 같은 형식. `FINISHED`, `CANCELED` 단계와 시연방·자유방의 `WAITING` 단계에서는 생략한다 |
| `seatedParticipantIds` | array | 착석한 참가자의 `participantId` 목록. 오름차순 정렬. 착석한 참가자가 없으면 빈 배열(`[]`). `SEATING`까지는 지금 상태이고, `INTERVIEWING`부터는 착석 판정이 끝난 시점의 기록이다. `INTERVIEWING`부터 클라이언트는 이 목록과 관계없이 방의 모든 참가자를 자리에 앉힌다 |
| `targetParticipantId` | string | `interview.askQuestion`: 질문을 받을 면접자의 `participantId`. 필수이며 빈 문자열을 허용하지 않는다 |
| `text` | string | `interview.askQuestion`: 질문 문구. 필수이며 빈 문자열과 공백만 있는 문자열을 허용하지 않는다. 1~200자(`QST-01`과 같은 기준, 글자 수는 `COM-02`) 검증은 core가 저장할 때 하고, 시연방과 `realtime-dev`는 검증하지 않는다. 메시지 전체가 32768바이트를 넘으면 `interview.error` 없이 연결이 `1009`로 닫히고 질문은 적용되지 않으므로, 면접관 화면이 이보다 짧게 보낸다 |
| `currentQuestion` | object (선택) | 지금 질문. `questionId`(core가 발급한 질문 ID. 시연방과 `realtime-dev`에서는 생략), `targetParticipantId`(질문을 받는 면접자), `interviewerParticipantId`(출제한 면접관), `text`, `askTime`(출제 시각, `serverTime`과 같은 형식)을 담는다. 지금 질문이 없으면 생략한다. 대상이나 출제한 면접관이 나가도 지금 질문은 남으므로, 두 ID가 `room.participants`에 없을 수 있다. 이때 클라이언트는 이름 없이 표시한다 |
| `autoSeated` | boolean | 60초 타이머 만료로 `INTERVIEWING`에 들어갔으면 `true`이고, 이후 `FINISHED`의 스냅샷에서도 `true`를 유지한다. `WAITING`, `SEATING`, `CANCELED`와 전원 착석으로 `INTERVIEWING`에 들어간 경우는 `false` |
| `cancelReason` | string (선택) | 방이 취소된 이유. `CANCELED` 단계에서만 포함하며, `INSUFFICIENT_PARTICIPANTS`(노쇼 인원 미달) 또는 `ROLE_EMPTY`(진행 중 한쪽 역할 0명) 값을 가진다 |

### 에러 (`interview.error`)

클라이언트 메시지는 **메시지 타입 확인(`INVALID_MESSAGE`, `unknown-type`) → 권한 검사(`PERMISSION_DENIED`) → payload 검사(`INVALID_MESSAGE`) → `expectedStage` 비교 → 현재 단계에서 허용되는 동작인지 검사 → 조기 종료 시점 검사 또는 대상 검사(모두 `FAILED_PRECONDITION`) → 저장 중인 질문 검사(`FAILED_PRECONDITION`)** 순서로 검증한다. `expectedStage`는 `interview.advanceStage`에만, 대상은 `interview.askQuestion`에만 있다. 메시지 타입은 면접방이 봉투에서 이미 읽어 두므로, 권한을 payload보다 먼저 검사한다. 모르는 타입은 권한을 따질 동작이 없으므로 권한보다 먼저 거절한다. `expectedStage`를 먼저 비교하므로 면접관 두 명이 동시에 누르면 두 번째 요청은 다음 단계가 무엇이든 `stage-mismatch`를 받는다. 같은 `reason`은 항상 같은 `metadata` 키 집합을 가진다.

봉투 단계의 오류(JSON 형식 오류, 잘못된 UTF-8, 같은 필드 이름 중복, 객체가 아닌 `payload`)는 면접방이 봉투를 파싱하며 먼저 걸러 `room.error`로 답하므로 `interview.error`로는 나가지 않는다.

| `reason` | `metadata` 키 | `cause` 값 | 언제 |
| --- | --- | --- | --- |
| `INVALID_MESSAGE` | `cause`, `field` | `unknown-type` | `interview.` 뒤의 타입을 모르거나 서버 → 클라이언트 전용 타입(`interview.state`, `interview.error`)을 보냄 (`field`: `/type`) |
| `INVALID_MESSAGE` | `cause`, `field` | `wrong-field-type` | 필드 타입 오류 (`field`: 그 필드) |
| `INVALID_MESSAGE` | `cause`, `field` | `missing-field` | 필수 필드(`expectedStage`, `targetParticipantId`, `text`) 누락 또는 빈 문자열 (`field`: `/payload/expectedStage`, `/payload/targetParticipantId`, `/payload/text`) |
| `INVALID_MESSAGE` | `cause`, `field` | `invalid-field-value` | `expectedStage`가 허용 단계 값이 아님(`field`: `/payload/expectedStage`), `text`가 공백뿐이거나 core가 거절함(`field`: `/payload/text`) |
| `PERMISSION_DENIED` | `cause` | `role-not-allowed` | 허용되지 않은 역할이 메시지를 보냄(`INTERVIEWER`가 `interview.sit`, `INTERVIEWEE`가 `interview.advanceStage`·`interview.askQuestion`) |
| `FAILED_PRECONDITION` | `cause` | `stage-mismatch` | `expectedStage`가 현재 서버 단계와 다름(동시 클릭 경합 등) |
| `FAILED_PRECONDITION` | `cause` | `invalid-stage` | 현재 단계에서 허용되지 않는 동작(`SEATING` 외에서 `interview.sit`, `WAITING`(시연방 제외)/`SEATING`/`FINISHED`/`CANCELED`에서 `interview.advanceStage`, `WAITING`/`SEATING`/`FINISHED`/`CANCELED`에서 `interview.askQuestion`) |
| `FAILED_PRECONDITION` | `cause` | `too-early-to-finish` | 면접 시작 15분 전에 면접관이 `INTERVIEWING`의 `interview.advanceStage`를 보냄(시연방 제외) |
| `FAILED_PRECONDITION` | `cause` | `invalid-target` | `targetParticipantId`가 지금 방 멤버인 면접자가 아님(나갔거나, 없는 ID이거나, 면접관) |
| `FAILED_PRECONDITION` | `cause` | `question-pending` | 방에 저장 중인 질문이 있음 |
| `UNAVAILABLE` | `cause` | `core-unavailable` | 질문을 저장하지 못함. 다시 보낼 수 있음 |

`PERMISSION_DENIED`와 `FAILED_PRECONDITION`에는 호출자 역할이나 현재 단계를 담지 않는다. 클라이언트는 역할을 `room.participants`로, 현재 단계를 먼저 도착하는 `interview.state`로 이미 안다.

`message`는 `cause`마다 고정된 문제 설명 문구에 해결 방법을 붙인다.

## 관련 결정

- [ADR-0018: 음성 시그널링은 서버만 offer를 만들고 W3C 이름과 AIP-193 에러 형식을 쓴다](../adr/0018-voice-signaling.md)
- [ADR-0020: 면접방 입장은 연결 뒤 메시지로 하고, 참가자 목록은 바뀔 때마다 전체를 보낸다](../adr/0020-room-join-by-message-and-send-whole-list.md)
- [ADR-0028: 면접 진행 단계와 타이머는 실시간 서버 메모리에서 관리하고, 단계 전이는 `expectedStage`를 받는 전이 메시지로 한다](../adr/0028-interview-manage-stage-in-memory.md)
- [ADR-0029: 출제한 질문은 `interview.state`의 지금 질문으로 공유하고, 실시간 서버는 질문 문구를 검증하지 않는다](../adr/0029-interview-share-question-in-state.md)
- [ADR-0041: 면접 진행의 1·2·3부를 `INTERVIEWING` 단계 하나로 합친다](../adr/0041-interview-merge-parts-into-one-stage.md)
- [ADR-0030: 실시간 서버는 core의 `GetInterview` 하나로 면접 시간표와 참가자 목록을 받는다](../adr/0030-room-get-interview-over-grpc.md)
- [ADR-0031: 실시간 서버는 JWKS 캐시를 직접 짜고, 면접 진행 방은 core 예약을 받은 뒤 만든다](../adr/0031-realtime-own-jwks-cache-and-start-interview-after-reservation.md)
- [ADR-0051: 음성 시그널링은 도메인 중립 구독 그룹으로 대기실 음성을 분리하고, 면접 종료 시 음성 연결을 즉시 닫는다](../adr/0051-voice-group-subscription-and-close-on-finish.md)
- [ADR-0052: 대기실 타임라인·노쇼 차단·출석 기록과 확장 gRPC 계약을 realtime에 도입한다](../adr/0052-room-waiting-timeline-attendance-and-noshow-cancel.md)
- [ADR-0053: 5분 재접속 유예·중도 이탈 방 취소와 면접 종료 통지를 realtime에 도입한다](../adr/0053-room-five-minute-grace-dropout-and-finish.md)
- [ADR-0054: 실시간 질문은 core에 저장한 뒤 공유한다](../adr/0054-interview-save-question-before-share.md)
