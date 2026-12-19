# 로비 아바타 동기화·월드 채팅 도입 및 실시간 알림 경계 분리

상태: 검토중 | 작성: happyhun | 2026-12-20 | 대상: [design/lobby.md](../design/lobby.md) (신설), [design/space.md](../design/space.md), [design/core-grpc.md](../design/core-grpc.md), [realtime-api.md](../realtime-api.md)

## 문제

[MOING 서비스 정책](../policy.md)(2026-12-19 갱신)에 아래 세 가지 실시간 기능이 확정되었으나, 현재 실시간 서버(`services/realtime`)는 면접방(`/ws` + `room.join`) 전용으로만 동작한다.

1. **3D 로비 공간 배정과 아바타 동기화 (`LOB-01` ~ `LOB-03`)**: 로그인 회원이 로비에 입장하면 최대 10명 단위 채널에 자동 배정하고, 같은 채널 접속자끼리 아바타 위치·방향·자세를 실시간 동기화해야 한다. 같은 계정 중복 접속 시 기존 로비 연결을 닫고 1자리만 점유한다.
2. **전체 통합 월드 채팅과 실시간 접속자 수 (`LOB-04` ~ `LOB-07`, `MEM-13`)**: 로비 채널과 무관하게 전체 로비 접속자가 통합 월드 채팅을 주고받으며, 전체 로비 실시간 접속자 수를 표시해야 한다. 글자 수(1~200자, `COM-02`)·한 줄·금칙어 차단·초당 1회 빈도 제한·원본 인용 답장·최근 50건 이력(30일 보관)·탈퇴 시 익명화(`"탈퇴한 사용자"`)를 지원해야 한다.
3. **실시간 인앱 알림 전달 (`NTF-01`, `NTF-02`)**: 예약 잠금, 대기실 안내, 서류 도착, 결과 도착, 방 취소 알림을 접속 중인 회원에게 실시간으로 전달해야 한다. 단, 회원은 로비·면접방뿐 아니라 예약 목록·내 서류·마이페이지·결과 화면 등에서도 로그인 상태로 머물므로, 로비 10명 채널(`LOB-02`)과 실시간 알림 전달을 결합하면 로비 밖 화면에서 알림을 받지 못하거나 로비 접속자 수(`LOB-04`)가 왜곡된다.

## 제안

- **로비 아바타 동기화와 월드 채팅**은 기존 실시간 서버(`services/realtime`)에 전용 엔드포인트(`/ws/lobby`)를 추가해 제공한다. 영속 데이터(채팅 이력, 공용 금칙어 사전, `COM-02` 글자 수 검증)의 단일 진실 원천은 core에 두고, realtime은 연결 관리와 브로드캐스트를 맡는다.
- **실시간 인앱 알림 전달 (`NTF-01`, `NTF-02`)**은 로비 WebSocket에 결합하지 않고 **core의 SSE 엔드포인트로 분리**한다. 이로써 모든 로그인 페이지에서 로비 접속 여부와 무관하게 실시간 알림을 수신하고, 기존 `realtime → core` 단방향 gRPC 원칙([인증/인가 설계](../design/auth.md), [ADR-0009](../adr/0009-auth-grpc-shared-token.md))을 유지한다. (공용 개발 서버에서 Vercel `/api` rewrite가 SSE 스트리밍을 끊는 경우 Caddy 직접 경로를 연다.)

```mermaid
sequenceDiagram
    participant C as 브라우저 (로그인 회원)
    participant R as realtime (Go)
    participant S as core (Kotlin)

    C->>S: POST /api/v1/auth/ws-ticket
    S-->>C: 일회용 티켓
    C->>R: GET /ws/lobby?ticket=티켓
    R->>S: GetMember("members/{member}")
    S-->>R: 닉네임, 아바타, 경력 구분, 참여 횟수
    R-->>C: lobby.joined, lobby.participants, space.state, lobby.presence

    C->>R: space.move (x, z, yawRad, pose)
    R-->>C: space.moved (같은 채널 접속자에게)

    C->>R: chat.send (text, replyTargetMessageId?)
    R->>S: CreateChatMessage (request_id, 글자 수·금칙어 검증 + DB 저장)
    S-->>R: ChatMessage (message_id, create_time, reply_target)
    R-->>C: chat.message (전체 로비 접속자에게)

    Note over C,S: 실시간 인앱 알림은 로비 WS와 분리해 core SSE로 모든 페이지에서 수신
```

### 1. 연결 모델과 인증 (`LOB-01`, `LOB-02`)

- **비회원 둘러보기 (`LOB-01`)**: 비회원은 WebSocket에 연결하지 않고 클라이언트 로컬 단독 모드로 3D 로비를 둘러본다.
- **전용 엔드포인트 분리 (`/ws/lobby`) 및 업그레이드 직후 자동 입장**: 로비는 기존 면접방(`/ws`)과 분리된 `GET /ws/lobby?ticket=...`로 접속한다. 일회용 티켓(`ws-ticket+jwt`) 검증은 기존 `internal/ticket`을 그대로 사용하며, `GET` 외 메서드는 티켓 소모 전에 `405 Method Not Allowed`로 거절하고 WebSocket 공통 규칙(10초 ping/pong, 최대 프레임 32,768바이트 `1009`)도 [면접방 설계](../design/room.md)와 [실시간 API 명세](../realtime-api.md)를 그대로 따른다. [인프라 설계](../design/infra.md)의 Caddy가 이미 `/ws*`를 realtime으로 전달하므로 인프라 라우팅 변경이 없다.
  - 엔드포인트를 분리함으로써 봉투 파싱 오류(`invalid-json`, `duplicate-field`, `payload-not-object`)와 알 수 없는 메시지(`unknown-type`)를 면접방은 `room.error`, 로비는 `lobby.error`로 명확히 구분한다.
  - `/ws/lobby`는 면접방(`room.join`의 `interviewId`)과 달리 고를 대상이 없으므로 별도 `lobby.join` 메시지 없이 업그레이드 직후 서버가 자동으로 `GetMember` 조회와 채널 배정을 수행해 `lobby.joined`·`lobby.participants`·`space.state`·`lobby.presence`를 보낸다. 실패 시 업그레이드 뒤 종료 코드(`4003`/`1013`)로 닫아 [ADR-0020](../adr/0020-room-join-by-message-and-send-whole-list.md)의 종료 코드 전달 목적을 유지하면서 1 RTT와 `not-joined`·`already-joined` 분기를 없앤다.
- **중복 접속 (`LOB-02`)**: 같은 계정이 `/ws/lobby`에 새로 접속하면 기존 로비 연결을 `4009 REPLACED`로 닫고 기존 채널 안에서 `participantId`를 유지한 채 새 연결로 제자리 교체해 1자리만 점유한다. (면접방 연결과는 독립적으로 관리한다.)

### 2. 로비 채널 자동 배정과 아바타 동기화 (`LOB-02`, `LOB-03`)

- **채널 배정**: 로비 채널당 정원은 **10명**이다. `/ws/lobby` 연결이 수립되고 `GetMember` 검증을 통과하면 10명 미만인 채널 중 하나에 자동 배정하고, 빈 채널이 없으면 새 채널을 만든다. 마지막 접속자가 나가면 채널을 제거한다. 수동 채널 이동은 지원하지 않는다.
- **아바타 동기화**: 같은 채널 접속자끼리 기존 [공간 동기화 설계](../design/space.md)의 `space.move`, `space.moved`, `space.state`, `space.error` 계약을 그대로 재사용한다(감정 표현·제스처 제외).
  - 패키지 경계: [services/realtime/README.md](../../services/realtime/README.md)의 패키지 규칙(4·5번)에 따라 `internal/lobby`는 `internal/space`, `internal/ticket`, `internal/lobbypb`를 직접 import하지 않고, `internal/room`과 동일하게 자신의 인터페이스로 주입받아 `cmd/` 진입점에서 조립한다. 월드 채팅은 로비 전용이며 전체 브로드캐스트·참가자 수명 주기·탈퇴 시 `4003` 연결 종료와 강하게 결합되므로 별도 `internal/chat` 패키지로 쪼개지 않고 `internal/lobby` 안의 파일(`chat.go`)로 통합한다.
- **로비 메시지**:

| 타입 | 방향 | payload | 용도 |
| --- | --- | --- | --- |
| `lobby.leave` | 클라이언트 → 서버 | 없음 | 로비 퇴장 (`1000` 종료) |
| `lobby.joined` | 서버 → 클라이언트 | `participantId` | 입장 완료 및 내 로비 참가자 ID (`room.joined`와 동일 모양) |
| `lobby.participants` | 서버 → 클라이언트 | `participants` | 같은 채널 참가자 전체 목록(입·퇴장 시 브로드캐스트) |
| `lobby.presence` | 서버 → 클라이언트 | `onlineCount` | 전체 로비에 접속 중인 로그인 회원 수(`LOB-04`) |
| `lobby.error` | 서버 → 클라이언트 | `reason`, `message`, `metadata` | 봉투 오류 및 처리하지 못한 `lobby.*` 메시지 |

- `participants` 항목에는 상대에게 공개 가능한 정보(`MEM-07`: `participantId`, `nickname`, `avatar`, 선택 `careerLevel`, `intervieweeCount`, `interviewerCount`)를 담는다. 필드 이름과 타입·표현(`avatar`는 10진 문자열 `"1"`/`"2"`, `careerLevel`은 `"UNDER_1Y"`·`"Y1_TO_3"`·`"OVER_3Y"`이며 미입력 시 생략, 참여 횟수는 0 이상 정수)은 `room.participants`([면접방 설계](../design/room.md))와 일치시키되 로비에는 역할(`role`)과 5분 유예 상태(`state`)가 없으므로 해당 필드는 두지 않는다. 로비에서는 면접관 외형 랜덤 적용(`MEM-05`)을 하지 않고 `member.avatar_id`를 그대로 사용한다. 회원 ID(`memberId`)는 노출하지 않는다.
- `lobby.presence`는 접속자 수 변동이 잦을 수 있으므로 일정 주기(예: 1초)로 묶어(debounce) 전체 로비에 브로드캐스트한다.
- 로비 연결은 면접방과 달리 5분 재접속 유예를 두지 않고, 연결이 끊기면 즉시 퇴장 처리해 채널 자리를 비운다.

### 3. 전체 통합 월드 채팅 (`LOB-04` ~ `LOB-07`, `MEM-13`)

- **범위와 권한**: 로비에 입장한 모든 로그인 회원(이용 제한 회원 포함)이 채널 구분 없이 하나의 월드 채팅을 공유한다.
- **이력 조회와 보관 (`LOB-06`)**: 로비 진입 시 최근 메시지 최대 50건 조회는 클라이언트가 core REST API로 조회한다. 30일 보관 후 자동 삭제와 탈퇴 회원 익명화(`"탈퇴한 사용자"`, `MEM-13`)도 core DB에서 처리한다.
- **채팅 메시지 API**:

| 타입 | 방향 | payload | 용도 |
| --- | --- | --- | --- |
| `chat.send` | 클라이언트 → 서버 | `text`, `replyTargetMessageId`? | 월드 채팅 메시지 전송 |
| `chat.message` | 서버 → 클라이언트 | `messageId`, `senderNickname`, `text`, `createTime`, `replyTarget`? | 전체 로비 접속자에게 브로드캐스트 (`createTime`은 RFC 3339 UTC 밀리초 3자리 고정 형식; gRPC `create_time` 및 [realtime-api.md](../realtime-api.md) `*Time` 관례, core REST 이력은 `*At` 관례에 따라 `sentAt` 사용) |
| `chat.error` | 서버 → 클라이언트 | `reason`, `message`, `metadata` | 유효성 실패·빈도 제한·금칙어 차단·장애 등 단건 에러 |

- **검증 책임 분담 (`LOB-05`, `COM-02`, `ADR-0025`)**:
  - **realtime (`internal/lobby`)**: gRPC 호출 전 빠른 차단만 맡는다 — 참가자당 **1초당 1회** 토큰 버킷 제한, 빈 문자열·공백만 입력, 제어 문자(개행 `\n`, `\r` 포함), 코드 포인트 상한(2,000, `VisibleText` 상한과 일치), 선택 필드 `replyTargetMessageId` 양의 정수 형식(`^[1-9][0-9]{0,18}$`, 위반 시 `chat.error` `invalid-field-value` `/payload/replyTargetMessageId`).
  - **core (`CreateChatMessage`)**: 기존 `VisibleText`(확장 자소 클러스터 1~200자, `BreakIterator`, 코드 포인트 상한, 제어 문자 검사), 공용 금칙어 사전 비속어 차단, 답장 원본 조회(`Long` 범위 초과 19자리 ID는 `NOT_FOUND`), DB 저장을 단일 지점에서 수행한다. (Go 표준 라이브러리에는 확장 자소 클러스터 분할기가 없어 realtime에 새 유니코드 의존성을 추가하지 않는 점은 `CreateInterviewQuestion`([ADR-0054](../adr/0054-interview-save-question-before-share.md))과 같다.)
- **원본 인용 답장 (`LOB-07`)**: `replyTargetMessageId`가 있으면 core에서 원본 메시지를 조회해 `replyTarget`(`messageId`, `senderNickname`, `text`)를 채워 브로드캐스트한다. 원본 발신자가 탈퇴한 경우 `senderNickname`은 `"탈퇴한 사용자"`로 채운다.
- **`chat.error` 계약 (AIP-193, `ADR-0018`)**:

| `reason` | `metadata` 키 | `cause` 값 | 언제 |
| --- | --- | --- | --- |
| `INVALID_MESSAGE` | `cause`, `field` | `unknown-type`, `wrong-field-type`, `missing-field`, `invalid-field-value` | 형식·필수 필드·개행·공백만·200자 초과·`replyTargetMessageId` 형식 오류 등 입력 규칙 위반 |
| `RESOURCE_EXHAUSTED` | `cause` | `rate-limited` | 1초당 1회 전송 빈도 초과 |
| `PROFANITY_DETECTED` | `cause` | `profanity` | 공용 금칙어 사전 비속어 포함(UI 안내 토스트 분기용) |
| `FAILED_PRECONDITION` | `cause` | `reply-target-not-found` | 답장 원본(`replyTargetMessageId`)이 없거나 30일 보관 만료(`LOB-06`)로 삭제됨 |
| `UNAVAILABLE` | `cause` | `core-unavailable` | core `CreateChatMessage` 일시 장애·타임아웃 |

### 4. core ↔ realtime gRPC 계약 및 장애 처리 (`proto/depromeet/lobby/v1/lobby.proto`)

새 도메인의 gRPC 계약은 `proto/depromeet/lobby/v1/lobby.proto`(`package depromeet.lobby.v1`, `go_package = ".../internal/lobbypb;lobbypb"`, `java_package = "com.depromeet.core.lobby.grpc.v1"`)에 정의하며, 인증은 기존과 동일한 전역 토큰 인터셉터(`authorization: Bearer <토큰>`, [ADR-0009](../adr/0009-auth-grpc-shared-token.md), [core gRPC 설계](../design/core-grpc.md))를 쓴다. 호출 방향은 기존과 동일하게 `realtime → core` 단방향이다. 필드 이름과 리소스 모양은 [api-linter.yaml](../../proto/api-linter.yaml)의 활성 AIP 규칙(AIP-122·AIP-131·AIP-133·AIP-142·AIP-148·AIP-155)을 따르며, `api-linter.yaml`의 `included_paths`가 이미 `depromeet/**/*.proto`이므로 `google.api` 어노테이션 및 `java-package` 제외 설정이 그대로 적용된다.

| RPC | 주요 요청 필드 | 응답 / 용도 |
| --- | --- | --- |
| `LobbyService.GetMember` | `name` (`members/{member}`, `^members/[1-9][0-9]{0,18}$`, AIP-122·AIP-131) | `Member` (`name`, `nickname`, `avatar_id`, `career_level` enum, `interviewee_count`, `interviewer_count`, `MEM-07`·`MEM-08`) |
| `LobbyService.CreateChatMessage` | `chat_message` (입력 전용 `member_id`, `text`, 선택 입력 전용 `reply_target_message_id`), `request_id` (UUID, AIP-155 멱등성 키) | `ChatMessage` (첫 필드 `name`: `chatMessages/{chat_message}`, 출력 전용 `message_id`, `sender_nickname`, `text`, `create_time`, 선택 `reply_target`) |

- `Member`의 `career_level` enum(`CAREER_LEVEL_UNSPECIFIED = 0`, `UNDER_1Y = 1`, `Y1_TO_3 = 2`, `OVER_3Y = 3`)과 `avatar_id`, `interviewee_count`, `interviewer_count`는 [`interview.proto`](../../proto/depromeet/interview/v1/interview.proto)의 `Participant`와 동일한 이름·타입·값을 쓰며, core는 기존 `ParticipationService.ofAll`로 참여 횟수를 조회한다.
- `ChatMessage`의 `member_id`와 `reply_target_message_id`는 `Create` 요청의 입력 전용(`INPUT_ONLY`) 필드이며, 응답에서는 발신자 익명성(`MEM-07`)과 원본 스냅샷(`reply_target`)으로 대체한다.
- `CreateChatMessageRequest`는 `CreateInterviewQuestionRequest`([`interview.proto`](../../proto/depromeet/interview/v1/interview.proto))와 마찬가지로 DB 자동 증가 ID를 쓰는 데이터 플레인 예외(AIP-133)로 `chat_message_id`를 생략하고 `.proto`에 `api-linter: core::0133::request-id-field=disabled`와 `aip.dev/not-precedent` 주석을 둔다.
- `InterviewService`는 상태 코드만으로 오류를 구분하지만([ADR-0030](../adr/0030-room-get-interview-over-grpc.md)), `CreateChatMessage`는 일반 입력 오류(`INVALID_ARGUMENT`)와 금칙어 차단을 구분해야 하므로 금칙어 차단에 한해 `google.rpc.ErrorInfo(reason = "PROFANITY_DETECTED", domain = "depromeet.lobby.v1")`를 첨부하고 realtime은 `(reason, domain)` 쌍으로 확인한다(AIP-193).

#### gRPC 상태 코드와 WebSocket 오류 대응 (`RFC-0001` 3절 준용)

| RPC | core 상황 | gRPC 상태 | realtime 대응 |
| --- | --- | --- | --- |
| `GetMember` | 온보딩 전 회원(`nickname`·`avatar_id` NULL) | `FAILED_PRECONDITION` | `4003 FORBIDDEN` (재연결 차단) |
| `GetMember` | 탈퇴(`WITHDRAWN`)·미존재 회원·`Long` 범위 초과 19자리 ID | `NOT_FOUND` | `4003 FORBIDDEN` (재연결 차단) |
| `GetMember` | 잘못된 `name` 형식 | `INVALID_ARGUMENT` | `4003 FORBIDDEN` (재연결 차단) |
| `GetMember` | 응답 불가·타임아웃·내부 오류·인증 실패 | `UNAVAILABLE`, `DEADLINE_EXCEEDED`, `INTERNAL`, `UNAUTHENTICATED` | `1013 Try Again Later` (재연결 허용) |
| `GetMember` | 응답 유효성 규칙 위반 (`nickname` 빈 문자열, `avatar_id <= 0`, 알 수 없는 `career_level`, 음수 참여 횟수) | — (정상 응답 본문 오류) | `1013 Try Again Later` (재연결 허용, 오류 로그 기록) |
| `CreateChatMessage` | 본문 200자 초과·제어 문자·개행·공백만 | `INVALID_ARGUMENT` | `chat.error` (`INVALID_MESSAGE`, `invalid-field-value`, `/payload/text`) |
| `CreateChatMessage` | 금칙어 포함 | `INVALID_ARGUMENT` + `google.rpc.ErrorInfo(reason = "PROFANITY_DETECTED", domain = "depromeet.lobby.v1")` | `chat.error` (`PROFANITY_DETECTED`, `profanity`) |
| `CreateChatMessage` | 답장 원본 미존재·30일 만료·`Long` 범위 초과 19자리 ID | `NOT_FOUND` | `chat.error` (`FAILED_PRECONDITION`, `reply-target-not-found`) |
| `CreateChatMessage` | 접속 중 탈퇴한 회원의 전송 | `PERMISSION_DENIED` | 연결 종료 `4003 FORBIDDEN` |
| `CreateChatMessage` | 응답 불가·타임아웃·내부 오류·인증 실패·그 밖의 오류·응답 유효성 규칙 위반(`name`/`message_id`/`sender_nickname`/`text` 누락, `create_time` 누락·비정상, `reply_target` 필수 필드 누락) | `UNAVAILABLE`, `DEADLINE_EXCEEDED`, `INTERNAL`, `UNAUTHENTICATED` 등 | `chat.error` (`UNAVAILABLE`, `core-unavailable`, 오류 로그 기록) |

## 단점

- **브라우저 연결 수 증가**: 실시간 인앱 알림을 core SSE로 분리하므로 로비 접속 시 브라우저가 WebSocket(`/ws/lobby`) 외에 SSE 연결을 하나 더 유지한다. 공용 개발 서버에서 Vercel `/api` rewrite가 SSE 스트리밍을 끊는지 사전 확인이 필요하다.
- **채팅 전송의 동기 core 의존**: `chat.send`마다 core의 `CreateChatMessage`를 동기 호출하면 DB/core 지연이 채팅 전송 지연이나 `UNAVAILABLE` 에러로 직결된다.
- **전체 로비 fan-out 비용**: 월드 채팅과 `lobby.presence`는 채널이 아니라 전체 로비 접속자에게 브로드캐스트하므로, 동시 접속자가 크게 늘어나면 단일 프로세스 메모리·쓰기 큐 부하를 모니터링해야 한다.
- **단일 인스턴스 전제**: 로비 채널 상태를 메모리에 두므로, 추후 realtime을 여러 대로 늘릴 때는 pub/sub(예: Redis) 도입이 필요하다.

## 다른 방법들

| 대안 | 고르지 않은 이유 |
| --- | --- |
| 인앱 알림을 core → realtime 양방향 gRPC(`:9091`)로 로비·면접방 WS에 푸시 | 로비·면접방 밖 화면(예약 목록·서류·마이페이지·결과)에서는 실시간 알림을 받지 못한다. 이를 피하려고 로비 밖에서도 로비 WS를 열면 10명 정원 채널(`LOB-02`)과 접속자 수(`LOB-04`)가 왜곡되며, `auth.md`·`ADR-0009`의 단방향 gRPC 원칙도 깨진다. |
| 실시간 알림을 realtime → core 단방향 서버 스트리밍 gRPC로 받고 로비와 알림 구독을 분리 | 단방향 원칙은 지키지만 realtime에 스트림 재연결·구독 관리가 추가되고, 어차피 알림의 단일 진실 원천이 core이므로 core SSE가 더 단순하다. |
| 기존 `/ws`에 로비 입장을 통합 | 봉투 오류에서 로비 클라이언트가 `room.error`를 받아야 하는 계약 모순이 생기고, `internal/room`과 수명 주기가 섞인다. Caddy가 이미 `/ws*`를 넘기므로 `/ws/lobby` 분리에 인프라 비용이 없다. |
| 금칙어·자소 클러스터 검증을 realtime 로컬에서 수행 | Go 표준 라이브러리에 확장 자소 클러스터 분할기가 없고, 금칙어 사전을 core(`EVL-01`)와 realtime 양쪽에 동기화해야 한다. |
| 월드 채팅을 REST `POST`로 보내고 core가 realtime에 푸시 | 클라이언트가 전송·수신 채널을 나눠 관리해야 하고, 1초당 1회 전송 제한과 실시간 에러 응답을 WebSocket에서 일관되게 처리하기 어렵다. |

## 영향

- **core (Kotlin)**: `LobbyService` gRPC 서버(`GetMember` — `ParticipationService.ofAll` 재사용, `CreateChatMessage` — `VisibleText` 재사용 및 `request_id` 멱등 처리), 월드 채팅 테이블(Flyway `V22` 이후)·30일 만료 배치·최근 50건 조회 REST API, 공용 금칙어 사전, 탈퇴 시 채팅 발신자 익명화(`MEM-13`), 실시간 인앱 알림용 SSE 엔드포인트(별도 설계)를 구현한다.
- **realtime (Go)**: `internal/lobbypb` 생성 코드, `internal/lobby` 패키지(채널 자동 배정, 참가자 목록, 접속자 수 브로드캐스트, `space` 인터페이스 주입, `chat.go` 월드 채팅·초당 1회 제한·빠른 본문/ID 검증·전체 로비 브로드캐스트), `cmd/realtime`과 `cmd/realtime-dev`의 `/ws/lobby` 라우팅과 조립을 추가한다.
- **문서**: [design/lobby.md](../design/lobby.md) 신설, [design/space.md](../design/space.md)·[design/core-grpc.md](../design/core-grpc.md)·[design/authz.md](../design/authz.md)(서비스 호출자 절)·[realtime-api.md](../realtime-api.md)·[proto/README.md](../../proto/README.md)·[services/realtime/README.md](../../services/realtime/README.md)를 갱신한다.
- **클라이언트**: 비회원 로컬 모드 분기, `/ws/lobby` 접속 및 `lobby.*`·`chat.*` 처리, 로비 진입 시 core REST로 최근 50건 채팅 이력 조회, 로그인 상태 전역 SSE 알림 구독.
- **인프라**: 실시간 서버 쪽 새 포트 추가 없음(`/ws*` 기존 Caddy 라우팅 사용). core SSE 경로가 Vercel rewrite에서 끊길 경우 Caddy 직접 경로만 추가.

## 미해결 질문

- [x] `LOB-02`에서 로비 채널 배정 기준(빈자리가 가장 적은 채널 우선 채우기 vs 균등 분산) → **빈자리가 가장 적은 채널 우선 채우기**(동률 시 채널 ID 오름차순, [ADR-0058](../adr/0058-lobby-endpoint-and-channel-sync.md))
- [ ] 공용 개발 서버(Vercel `/api` rewrite + Caddy)에서 core SSE 스트리밍이 정상 유지되는지 여부
- [x] `AUTH-06`·`AUTH-07`·`MEM-13`(비밀번호 변경·재설정·탈퇴 시 자동 로그아웃)에서 이미 열려 있는 로비 WebSocket을 즉시 끊어야 하는지 → **기존 [인증/인가 설계](../design/auth.md) 원칙 유지**(액세스 토큰·티켓 재발급 차단 + 채팅 전송 시 탈퇴 차단 `4003`, [ADR-0058](../adr/0058-lobby-endpoint-and-channel-sync.md))
- [x] 금칙어 차단 주체(`LOB-05`): FE에서 금칙어 라이브러리를 붙이기로 합의되어 FE/BE 사전 불일치를 막기 위해 **FE 단일 처리**로 조정([ADR-0060](../adr/0060-lobby-profanity-filter-on-frontend.md))
