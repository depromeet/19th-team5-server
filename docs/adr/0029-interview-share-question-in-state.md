# 출제한 질문은 `interview.state`의 지금 질문으로 공유하고, 실시간 서버는 질문 문구를 검증하지 않는다

승인, 일부 대체됨 → [ADR-0041](0041-interview-merge-parts-into-one-stage.md) (출제할 수 있는 단계), [ADR-0054](0054-interview-save-question-before-share.md) (`questionId`, 질문 문구 검증) | 2026-12-03 | 관련 RFC: 없음

## 상황

면접관 두 명은 1·2부에 질문지에서 고른 질문을, 3부에 직접 쓴 질문을 면접자 한 명에게 낸다. 방의 네 명 모두 지금 어떤 질문이 누구에게 나갔는지 봐야 하고, 끊긴 뒤 다시 들어온 참가자도 같은 질문을 봐야 한다.

- 질문지(1·2부 질문 목록)와 커스텀 질문은 `core`가 갖고, 실시간 서버는 모른다.
- 기능 명세 초안은 출제 요청 `interview.askQuestion`과 별도 브로드캐스트 이벤트 `interview.questionAsked`를 두고, 스냅샷에도 지금 질문을 담았다.
- 출제한 질문을 어떤 메시지로 알릴지, 실시간 서버가 질문 내용을 얼마나 검증할지 정해야 한다.

## 결정

- 출제한 질문은 별도 이벤트 없이 `interview.state`의 `currentQuestion`(`targetParticipantId`, `interviewerParticipantId`, `text`, `askTime`)으로 방 전체에 브로드캐스트한다. 입장·재접속 스냅샷도 같은 메시지다.
- 지금 질문은 방에 하나만 메모리에 둔다. 새 질문이 이전 질문을 대신하고, 단계가 바뀌면 지운다. 지난 질문 목록은 두지 않는다.
- 실시간 서버는 질문 문구(`text`)가 질문지에 있는지, 길이가 얼마인지 검증하지 않는다. 비어 있지 않은지만 본다. `questionId`는 받지 않는다.
- 출제는 `COMMON`, `CUSTOM`, `FREE`에서 면접관만 할 수 있고, 대상은 지금 방 멤버인 면접자여야 한다. 대상이 아니면 `FAILED_PRECONDITION`(`invalid-target`)으로 거절한다. 대상 검사는 [ADR-0028](0028-interview-manage-stage-in-memory.md)이 고정한 검증 순서에서 단계 검사 뒤에 더한다.

## 이유

- **`interview.state`로 공유:**
  - 같은 정보를 이벤트와 스냅샷 두 메시지로 보내면 서버 → 클라이언트 타입과 처리 경로가 둘이 되고, 두 메시지의 순서를 따로 정해야 한다. 스냅샷 하나로 보내면 새로 받은 참가자와 재접속한 참가자가 같은 경로로 상태를 맞춘다.
  - 착석(`interview.sit`)도 별도 이벤트 없이 `interview.state`로 알리고, [ADR-0020](0020-room-join-by-message-and-send-whole-list.md)은 참가자 목록을 바뀔 때마다 전체로 보낸다. 같은 방식을 따른다.
  - 클라이언트는 `currentQuestion`이 바뀐 것으로 새 질문을 안다. 같은 면접자에게 같은 문구를 다시 내면 `askTime`이 다르다.
- **지금 질문 하나, 단계가 바뀌면 지움:**
  - 화면은 지금 답할 질문 하나를 띄운다. 면접자마다 따로 둘 요구가 없다.
  - 결과 화면에 쓰는 질문 이력은 방이 사라진 뒤에도 남아야 하므로 `core`가 저장한다([ADR-0028](0028-interview-manage-stage-in-memory.md)). 실시간 서버가 목록을 들고 있을 이유가 없다.
  - 파트가 바뀌면 이전 파트 질문은 답할 대상이 아니다.
- **질문 문구를 검증하지 않음:**
  - 실시간 서버는 질문지를 모른다. 검증하려면 방을 만들 때 `core`에서 질문지를 받아야 하는데, 3부 질문은 질문지에 없고 질문을 내는 사람은 권한을 확인한 면접관이라 검증으로 막을 위험이 작다.
  - 길이는 WebSocket 한 메시지 읽기 제한(`coder/websocket` 기본 32768바이트)이 위를 막는다. 커스텀 질문 길이는 `core`가 작성할 때 정하고, 이력 저장 한도는 `core` 연동에서 함께 정한다. 실시간 서버가 따로 한도를 두면 두 한도를 맞춰야 한다.
  - `questionId`는 `core` 이력 저장에만 쓰인다. 클라이언트는 모르는 필드를 무시하므로 `core` 연동에서 선택 필드로 더해도 호환된다.
- **대상 에러 `FAILED_PRECONDITION`:**
  - `google.rpc.Code`의 `INVALID_ARGUMENT`는 "arguments that are problematic regardless of the state of the system"이다. 실시간 서버는 지금 방에 있는 참가자의 역할만 알아서, 면접관을 대상으로 지정한 것과 나간 참가자를 지정한 것을 방 상태 없이 가를 수 없다.
  - `FAILED_PRECONDITION`은 "Use `FAILED_PRECONDITION` if the client should not retry until the system state has been explicitly fixed"다. 대상이 다시 들어오기 전에는 재시도해도 같다.
  - 같은 파일은 "prefer `NOT_FOUND` or `ALREADY_EXISTS` over `FAILED_PRECONDITION`"이라 하지만, `NOT_FOUND`는 요청한 리소스("Some requested entity")가 없을 때다. 여기서 대상은 요청이 가리키는 참가자다. ADR-0028의 `reason` 3종도 늘지 않는다.
- **`expectedStage`를 받지 않음:**
  - 단계 경계 직후 도착한 질문은 새 단계의 첫 질문이 된다. 받으면 면접관 화면이 단계를 함께 보내야 하고 경계마다 거절이 나는데, 막는 피해는 화면에 질문 하나가 다른 파트에 붙는 정도다.

## 결과

- 얻는 것: 서버 → 클라이언트 메시지 타입이 늘지 않고, 재접속 복구 경로가 하나로 유지된다. 실시간 서버가 질문지 데이터에 의존하지 않는다.
- 감수하는 것: 클라이언트가 새 질문 연출을 하려면 `currentQuestion` 변화를 비교해야 한다. 질문을 낼 때마다 스냅샷 전체를 보낸다. 실시간 서버는 질문지에 없는 문구나 아주 긴 문구도 그대로 중계한다. 메시지 전체가 32768바이트를 넘으면 `interview.error` 없이 연결이 `1009`로 닫히고 질문은 적용되지 않는다. 면접관은 유예를 거쳐 다시 붙는다. 단계 경계에서 앞 파트에서 낸 질문이 새 파트의 지금 질문이 될 수 있다.
