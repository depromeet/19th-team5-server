# 면접 진행 단계와 타이머는 실시간 서버 메모리에서 관리하고, 단계 전이는 `expectedStage`를 받는 전이 메시지로 한다

승인, 일부 대체됨 → [ADR-0041](0041-interview-merge-parts-into-one-stage.md) (단계 목록, 수동 전이, 면접 끝 시각, `stageDurations` 삭제), [ADR-0051](0051-voice-group-subscription-and-close-on-finish.md) (`FINISHED` 시 음성 연결 즉시 종료) | 2026-12-02 | 관련 RFC: 없음

## 상황

면접방 참가자 4명(면접관 2명, 면접자 2명)은 대기실(`WAITING`)에서 착석(`SEATING`), 1·2·3부(`COMMON` → `CUSTOM` → `FREE`), 종료(`FINISHED`)까지 같은 진행 단계와 남은 시간을 공유해야 한다.

- 각 단계는 제한 시간이 지나면 서버가 자동으로 다음 단계로 넘긴다.
- 면접관 2명이 동시에 다음 단계 버튼을 누를 수 있다.
- core는 방이 시작 전이거나 끝났으면 참가자 목록 조회를 거절한다([ADR-0009](0009-auth-grpc-shared-token.md)). 이 결정은 그 "시작"을 면접 시작 시각이 아니라 대기실 오픈으로 보고, 대기실 오픈과 면접 시작 사이를 `WAITING`으로 둔다.
- 이 진행 상태와 타이머를 DB 큐·조정 루프 같은 외부 저장소로 관리할지, 실시간 서버 메모리에 둘지와 단계 전이 메시지 형식을 정해야 한다.

## 결정

- 면접 진행 단계와 서버 타이머는 실시간 서버 프로세스 메모리에서만 관리하고, DB 큐·조정 루프·외부 상태 저장소를 두지 않는다. 방이 사라진 뒤에도 남아야 하는 결과(질문 이력, 면접 종료 사실)만 `core`로 전달한다.
- 단계 전이는 목표 단계를 직접 지정하는 갱신 메시지 대신 바로 다음 단계로만 넘기는 전이 메시지 `interview.advanceStage` 하나로 한다. 조기 종료용 메시지는 따로 두지 않는다.
- `interview.advanceStage`는 `expectedStage`를 필수로 받으며, 현재 서버 단계와 다르면 전이하지 않고 `FAILED_PRECONDITION`으로 거절한다.
- `interview.state`의 시각 필드는 AIP-140·AIP-142를 따라 `serverTime`, `stageStartTime`, `stageEndTime`(RFC 3339 UTC, 밀리초 3자리 고정, `FINISHED`에서는 생략)으로, 파트별 시간은 `stageDurations` 객체의 `seatingDurationSeconds`·`commonDurationSeconds`·`customDurationSeconds`·`freeDurationSeconds`로 둔다.
- `interview.error`는 ADR-0018과 AIP-193을 따라 `INVALID_MESSAGE`, `PERMISSION_DENIED`, `FAILED_PRECONDITION` 3개 `reason`으로 묶고 `reason`별 `metadata` 키를 고정한다. `PERMISSION_DENIED`와 `FAILED_PRECONDITION`의 `metadata`는 `cause`만 둔다. 검증 순서는 메시지 타입 확인 → 권한 검사 → payload 검사 → `expectedStage` 비교 → 현재 단계에서 허용되는 동작인지 검사로 고정한다.
- `FINISHED`가 되어도 방, 연결, 음성을 강제로 닫지 않는다. 참가자가 모두 나가면 면접방 규칙대로 방이 지워진다.

## 이유

- **메모리 전용 (DB 큐·조정 루프 미도입):**
  - [면접방 설계](../design/room.md)는 실시간 서버 단일 인스턴스와 비영속 방 상태를 전제로 한다. 음성 통화(SFU `RTCPeerConnection`)와 WebSocket 연결 자체가 프로세스 메모리에 묶여 있어, 프로세스가 죽으면 진행 단계만 DB에 남아 있어도 무중단 복구가 바로 되지 않는다.
  - 면접방 하나는 4명 고정, 수명 약 20분, 단계 전이 5~6회의 단기 세션이다. DB 큐나 조정 루프를 두면 분산 락, 폴링 주기, 시계 동기화, 재시도 멱등성까지 끌고 들어와야 하고 `core`(예약·영속 데이터)와 `realtime`(실시간 세션)의 책임 경계가 흐려진다.
  - 방이 끝난 뒤 평가 화면 오픈과 재입장 차단에 필요한 종료 사실·질문 이력만 `core`에 저장하고, 종료 직전 장애로 통지가 누락되는 경우는 `core`가 예약 시작 시각과 총 면접 시간에 여유를 더한 시각을 기준으로 자연 종료 처리하는 편이 훨씬 단순하다. 실시간 서버는 각 단계 시간을 실제 진입 시각부터 세므로, 첫 입장이 늦거나 방이 다시 만들어지면 `FINISHED`가 예약 시작 시각 + 총 면접 시간보다 늦어진다. 여유는 이 지연을 감안해 `core` 계약에서 정한다.
- **전이 메시지 하나 (`interview.advanceStage`):**
  - AIP-216("Output only", "State transition methods")은 상태 enum을 직접 덮어쓰는 갱신 메서드 대신 상태 전이 전용 메서드를 쓰라고 권한다.
  - `targetStage`를 받는 대안은 `COMMON → FREE` 건너뛰기나 역행 같은 잘못된 목표 단계 조합을 매번 검증해야 한다. 바로 다음 단계로만 넘기면 허용되지 않는 목표 단계 자체가 표현되지 않는다.
  - MVP 기능 흐름이 요구하는 수동 전이는 2부 건너뛰기와 3부에서 면접 마치기다. 둘 다 `CUSTOM → FREE`, `FREE → FINISHED`라 `interview.advanceStage`로 된다. 1·2부에서 바로 끝내는 조기 종료 메시지(`interview.finish`)는 요구가 없어 두지 않았다. 두었다면 `FREE`에서는 `interview.advanceStage`와 같은 전이를 하는 메시지가 둘이 된다.
- **`expectedStage` 기반 경합 방어:**
  - 면접관 2명이 `COMMON`에서 동시에 "다음 단계"를 눌렀을 때 두 번째 요청이 `CUSTOM`에 적용되어 `FREE`까지 연속으로 넘어가는 사고를 막아야 한다.
  - 클라이언트가 자신이 보고 있던 단계(`expectedStage`)를 함께 보내면 두 번째 요청은 서버의 현재 단계(`CUSTOM`)와 달라 `FAILED_PRECONDITION`(`stage-mismatch`)으로 안전하게 거절된다.
- **시각 형식 (밀리초 3자리 고정):**
  - Go `encoding/json/v2`는 `time.Time`을 기본으로 `time.RFC3339Nano`로 쓰고, 이 형식은 소수 초 끝의 0을 지워 0~9자리로 바뀐다.
  - ECMA-262 21.4.1.32 "Date Time String Format"은 소수 초를 "three decimal digits"로 정하고, `Date.parse`는 이 형식이 아니면 "implementation-specific heuristics"로 해석해도 된다. 3자리로 고정하면 브라우저가 표준대로 해석하고, `serverTime`으로 밀리초까지 시계 차이를 보정할 수 있다.
- **기간 형식 (정수 초):**
  - 기간은 `google.protobuf.Duration` 대신 정수 초로 보낸다. 이 메시지는 protobuf를 쓰지 않는 JSON이고, Duration의 JSON 표현은 `"3s"` 같은 문자열이라(`duration.proto` "JSON Mapping") 클라이언트가 다시 해석해야 한다. 단계 시간은 초 단위로 정하므로 정수 초면 타이머 계산에 바로 쓸 수 있다.
  - AIP-142 "Compatibility"의 정수 이름 규칙에 따라 키에 뜻과 단위를 붙인다(`seatingDurationSeconds` 등).
- **`FINISHED`에서 방을 닫지 않음:**
  - 종료 화면을 같은 연결 위에서 보여 준다. 방을 닫으면 종료 화면을 띄우기 전에 연결이 끊긴다.
  - [면접방 설계](../design/room.md)는 면접 종료 시각에 방을 강제로 닫을지를 면접 진행 설계로 넘겼다.
- **에러 `reason` 3종과 검증 순서:**
  - ADR-0018과 AIP-193 `ErrorInfo`는 클라이언트가 취할 복구 동작이 같으면 같은 `reason`을 쓰고 세부 원인은 `metadata.cause`로 구분하라고 한다. 잘못된 단계 호출과 `expectedStage` 불일치는 모두 최신 `interview.state`에 맞추면 되므로 `FAILED_PRECONDITION` 하나로 묶었다. AIP-154는 etag 불일치에 `ABORTED`를 쓰라고 하지만, 여기서는 두 경우의 복구 동작이 같아 AIP-193의 기준을 따랐다.
  - AIP-154는 etag 불일치보다 앞서는 에러의 예로 `PERMISSION_DENIED`를 든다("unless another error takes precedence, such as `PERMISSION_DENIED` if the user is not authorized"). 이에 따라 권한을 단계보다 먼저 검사한다.
  - AIP-211 "Authorization checks"는 "Services **must** check authorization before validating any request"라고 한다. 메시지 타입은 면접방이 봉투에서 이미 읽어 두므로, 권한을 payload 검사보다 먼저 한다. 모르는 타입은 권한을 따질 동작이 없어 먼저 거절한다.
  - 호출자 역할과 현재 단계는 `metadata`에 넣지 않는다. 클라이언트가 `room.participants`와 `interview.state`로 이미 아는 값이고, AIP-193은 "All keys that have been included **must** continue to be included"라 한 번 넣은 키는 뺄 수 없다.
  - `expectedStage`를 현재 단계에서 허용되는 동작인지보다 먼저 비교한다. `FREE`에서 면접관 두 명이 동시에 누르면 두 번째 요청은 `FINISHED`를 만나는데, 단계 검사가 먼저면 `invalid-stage`가 나와 동시 클릭을 구분하지 못한다.

## 결과

- 얻는 것: 외부 저장소 의존 없이 지연 없는 상태 전이와 타이머 제어, 잘못된 목표 단계 조합 제거, 면접관 동시 클릭 경합 방어, `core`와 `realtime`의 명확한 책임 분리.
- 감수하는 것: 면접 도중 실시간 서버가 재시작하면 진행 단계·남은 시간·착석 상태가 초기화된다. 참가자가 모두 나가 방이 지워졌다 다시 만들어져도 같다. `FINISHED` 뒤에 방이 지워지고 다시 들어오면 면접이 처음부터 다시 진행되며, `core`가 종료 통지를 받아 재입장을 막기 전까지는 이를 막지 않는다. 향후 다중 인스턴스나 무중단 배포가 필요해지면 별도 ADR로 Redis 스냅샷 체크포인트 등을 도입한다. 1·2부에서 면접을 끝내려면 `interview.advanceStage`를 여러 번 보내야 한다.
