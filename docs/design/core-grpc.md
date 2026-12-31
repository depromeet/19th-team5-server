# core gRPC 서버 설계

담당: 노을 | 최종 갱신: 2026-12-31

## 개요

realtime이 방에 처음 입장이 들어올 때와 자유방의 대기실에서 부르는 `InterviewService/GetInterview`를 core가 제공한다. 응답은 대기실 오픈 시각, 면접 시작 시각, 길이, 예약된 참가자(회원 ID, 닉네임, 역할, 아바타, 경력 구분, 참여 횟수)다. 계약(`proto/depromeet/interview/v1/interview.proto`)과 상태 코드 대응은 [ADR-0030](../adr/0030-room-get-interview-over-grpc.md)과 [RFC-0001](../rfc/0001-room-interview-grpc.md)이 정했고, 이 문서는 core 쪽 구현만 다룬다. 계약은 #95에서 `duration` 하나로 정리됐고, 이 문서는 그 계약을 core에 구현한 내용이다.

## 목표와 비목표

**목표**

- `GetInterview`를 core에 구현한다. realtime 코드는 바꾸지 않는다.
- 호출자 인증은 공유 토큰으로 한다 ([ADR-0009](../adr/0009-auth-grpc-shared-token.md)). 토큰 교체 중에는 두 개를 함께 받는다.
- 계약의 응답 유효성 규칙(`waiting_room_open_time`, `start_time`, `duration`, `member_id`, `role`, `avatar_id`, `career_level`, `interviewee_count`, `interviewer_count`)을 core가 항상 지킨다. 어기면 realtime은 방 전체를 `1013`으로 닫는다.
- 로컬 compose와 테스트에서 realtime ↔ core가 실제 예약 데이터로 붙는다.

**비목표**

- TLS와 mTLS. v1은 평문이고 서버를 나누기 전에 새 ADR로 바꾼다 (ADR-0009).
- 대기실 오픈 전·예정 종료 시각 뒤 판단. realtime이 `waiting_room_open_time`과 `start_time`, `duration`으로 한다 ([면접 진행 설계](interview.md)).

## 서버별 역할

- core (Kotlin): gRPC 서버(포트 9090), 토큰 인터셉터, 예약 조회와 `Interview` 변환.
- realtime (Go): 호출자. 이미 구현되어 있다 (`services/realtime/internal/core/core.go`).

## 흐름

```mermaid
sequenceDiagram
    participant R as realtime
    participant I as 토큰 인터셉터
    participant S as InterviewGrpcService
    participant D as DB
    R->>I: GetInterview(name = "interviews/31") + authorization: Bearer 토큰
    I-->>R: UNAUTHENTICATED (토큰 없음·불일치)
    I->>S: 통과
    S->>S: name 형식 검사 → 아니면 INVALID_ARGUMENT
    S->>D: 방 조회, 참가자 조회 (읽기 전용 트랜잭션 하나)
    S-->>R: NOT_FOUND / FAILED_PRECONDITION / Interview
```

### 처리 순서

1. 인터셉터가 `authorization` 메타데이터를 확인한다. 없거나 일치하는 토큰이 없으면 `UNAUTHENTICATED`.
2. `name`이 `^interviews/[1-9][0-9]{0,18}$`가 아니면 `INVALID_ARGUMENT`. 형식은 맞지만 `Long`에 들어가지 않는 값(19자리 중 `9223372036854775807` 초과)은 방이 없는 것이므로 `NOT_FOUND`.
3. 방을 읽는다. 없거나 아직 공개 전(`opens_at > now`)이면 `NOT_FOUND`. 공개 전 방은 회원에게도 없는 방이다 ([예약 설계](reservation.md)).
4. 취소됐거나(`canceled_at`) realtime이 종료를 보고한(`finished_at`) 방이면 `FAILED_PRECONDITION`. 조기 종료한 방은 예정 종료 시각 전이라 realtime의 시각 검사로는 막히지 않는다.
5. 참가자를 읽어 `Interview`로 만든다.

시각 검사는 core가 하지 않는다. 대기실 오픈 전과 예정 종료 시각 뒤는 realtime이 `waiting_room_open_time`, `start_time`, `duration`으로 판단하는 것이 계약이다.

### 응답 매핑

| `Interview` 필드 | 값 |
| --- | --- |
| `name` | 요청받은 `interviews/{id}` 그대로 |
| `waiting_room_open_time` | 예약 시각 `interview_room.starts_at` (대기실 오픈). 자유방은 `opens_at`이다. realtime은 없으면 응답을 거절한다 |
| `schedule_type` | `interview_room.schedule_type`(`REGULAR`, `ON_DEMAND`) |
| `start_time` | 면접 시작 시각 = `interview_room.starts_at + 20분`(대기실 준비 `RoomStatus.PREPARATION_LENGTH`). 예약 시각 `starts_at`은 대기실 오픈이다. 자유방은 `started_at`이고 시작 전에는 생략한다 |
| `duration` | `RoomStatus.INTERVIEW_LENGTH`(30분). 조기 종료(INT-08)가 생기면 이 한 곳만 바꾼다 |
| `participants[].member_id` | `reservation.member_id` 문자열 (WebSocket 티켓 `sub`와 같다) |
| `participants[].nickname` | `member.nickname` |
| `participants[].role` | `INTERVIEWER` / `INTERVIEWEE` |
| `participants[].avatar_id` | 면접자는 `member.avatar_id`, 면접관은 `Avatar.IDS` 중 예약 ID로 결정(`MEM-05`). `member.avatar_id`는 바꾸지 않는다 |
| `participants[].career_level` | `member.career_level`(`UNDER_1Y`, `Y1_TO_3`, `OVER_3Y`). 미입력 시 `CAREER_LEVEL_UNSPECIFIED` |
| `participants[].interviewee_count` | 끝난 출석 면접의 면접자 참여 횟수(`ParticipationService.ofAll`, `MEM-08`) |
| `participants[].interviewer_count` | 끝난 출석 면접의 면접관 참여 횟수(`ParticipationService.ofAll`, `MEM-08`) |

### 참가자 범위

- `reservation.status <> 'CANCELED'`이고 회원이 `WITHDRAWN`이 아닌 예약 ([ADR-0038](../adr/0038-reservation-skip-withdrawn-members-instead-of-canceling.md)가 정한 조건 그대로).
- 한 회원이 같은 방에 취소 예약과 새 예약을 모두 가질 수 있으므로, 취소가 아닌 예약만 센다.
- 정렬은 예약 ID 순으로 고정한다. 응답 순서가 호출마다 달라지지 않게 한다.
- 닉네임이나 아바타가 비어 있는 활성 회원은 있어서는 안 된다(예약은 온보딩이 끝나야 가능). 그래도 나오면 그 한 명 때문에 방 전체가 `1013`으로 닫히지 않도록 그 참가자를 응답에서 빼고 `error` 로그를 남긴다.

### 쓰기 RPC

`RecordAttendance`, `ReportDropout`, `FinishInterview`, `CancelInterview`는 [예약 설계](reservation.md) 「면접 수명 주기」를 따른다. 공통으로 `name`은 위 형식 검사를 하고, `member_id`가 양의 정수가 아니거나 시각이 없거나 `Timestamp` 범위를 벗어나거나 취소 이유가 `REASON_UNSPECIFIED`면 `INVALID_ARGUMENT`다.

`CreateInterviewQuestion`은 realtime이 면접 중 출제한 질문을 `asked_question`(V20)에 저장하고 `question_id`를 돌려준다 ([ADR-0054](../adr/0054-interview-save-question-before-share.md)).

- 입력 검증(`INVALID_ARGUMENT`): `parent` 형식(`Long` 초과 시 `NOT_FOUND`), `interview_question` 필수, 양의 정수이면서 서로 다른 `interviewer_member_id`·`target_member_id`, `text`(1~200 확장 자소, 공백만·제어 문자 불가, `InterviewQuestionPolicy.isValidQuestion`), 유효한 `ask_time`, 36자 UUID 형식의 `request_id`.
- 멱등성(AIP-155): 방 상태보다 `request_id` 조회를 먼저 한다. 같은 `request_id`가 이미 있으면 방이 종료된 뒤라도 같은 방의 요청이면 최초 저장 응답을 그대로 돌려주고, 다른 방이면 `FAILED_PRECONDITION`이다. 동시 재시도는 `ON CONFLICT (request_id) DO NOTHING RETURNING id`로 한 행만 남기고 기존 행을 다시 읽어 응답한다.
- 상태 검사: 방 없음·공개 전·해당 역할의 유효한 예약 없음(탈퇴 포함)은 `NOT_FOUND`, 취소·종료된 방과 노쇼 참가자는 `FAILED_PRECONDITION`이다.

### 로비 서비스 (`LobbyService`, `proto/depromeet/lobby/v1/lobby.proto`)

로비 입장과 월드 채팅을 위해 `depromeet.lobby.v1.LobbyService`(`java_package = "com.depromeet.core.lobby.grpc.v1"`)를 정의한다([RFC-0003](../rfc/0003-lobby-realtime-chat-and-notifications.md), [ADR-0058](../adr/0058-lobby-endpoint-and-channel-sync.md)). 인증은 동일한 전역 토큰 인터셉터를 사용한다.

- **`GetMember`**: `name` (`^members/[1-9][0-9]{0,18}$`)으로 회원의 로비 공개 프로필(`nickname`, `avatar_id`, `career_level`, `interviewee_count`, `interviewer_count`, `MEM-07`·`MEM-08`)을 조회한다. 온보딩 전은 `FAILED_PRECONDITION`, 탈퇴·미존재·`Long` 범위 초과는 `NOT_FOUND`, 형식 오류는 `INVALID_ARGUMENT`이며 realtime은 이 세 코드를 `4003 FORBIDDEN`으로, 일시 장애나 응답 유효성 위반(`nickname` 빈 문자열, `avatar_id <= 0`, 알 수 없는 `career_level`, 음수 참여 횟수)은 `1013 Try Again Later`로 처리한다.
- **`CreateChatMessage`**: 월드 채팅 메시지(`member_id`, `text`, 선택 `reply_target_message_id`, 멱등성 키 `request_id`)를 검증·멱등 저장하고 서버가 발급한 `message_id`, `sender_nickname`, `sender_avatar_id`(1 이상), `create_time`, 선택 `reply_target`을 돌려준다. 텍스트 규칙 위반·잘못된 형식은 `INVALID_ARGUMENT`, 답장 원본 미존재·30일 만료·`Long` 범위 초과는 `NOT_FOUND`, 접속 중 탈퇴·온보딩 전 발신자는 `PERMISSION_DENIED`, 다른 회원의 `request_id` 재사용은 `FAILED_PRECONDITION`이다. realtime은 필수 필드(`name`, `message_id`, `sender_nickname`, 1 이상인 `sender_avatar_id`, `text`, 유효한 `create_time`, 답장 요청 시 `reply_target`과 그 3개 필드) 누락을 응답 계약 위반(`UNAVAILABLE`)으로 거절한다([ADR-0059](../adr/0059-lobby-world-chat-validation-and-broadcast.md), [ADR-0060](../adr/0060-lobby-profanity-filter-on-frontend.md)). core 구현은 `lobby/grpc/LobbyGrpcService.kt`, `lobby/service/LobbyMemberService.kt`, `lobby/service/LobbyChatService.kt`에 둔다.

## 구현

### 빌드

- `proto/`를 읽어 Gradle 빌드에서 Kotlin/Java 코드를 생성한다(protobuf Gradle 플러그인, 소스 디렉터리 `../../proto`). 생성 코드는 커밋하지 않는다. `java_package`는 계약대로 `com.depromeet.core.interview.grpc.v1`.
- gRPC 서버는 Spring Boot 4.2의 `spring-boot-starter-grpc-server`(Netty)를 쓴다. `BindableService` 빈이 자동 등록되고, `@GlobalServerInterceptor` 빈이 모든 서비스에 적용된다. 포트는 `spring.grpc.server.port`(9090)다. 코루틴 스텁(grpc-kotlin)은 쓰지 않고 Java `ImplBase`를 상속한다.
- 이 starter는 Spring Security의 JWT 리소스 서버 설정이 있으면 gRPC 호출에 JWT 인증을 자동으로 붙인다. realtime은 JWT가 아니라 공유 토큰을 보내므로 `GrpcServerOAuth2ResourceServerAutoConfiguration`을 제외한다(`application.yml`). 리플렉션 서비스도 끈다.
- Docker 빌드 컨텍스트는 저장소 루트다. `proto/`가 `services/core` 밖에 있어서 `compose.yaml`의 `core` 빌드는 `context: .`, `dockerfile: services/core/Dockerfile`이고, Dockerfile이 `proto/`를 복사한다.

### 패키지

| 위치 | 역할 |
| --- | --- |
| `interview/grpc/InterviewGrpcService.kt` | `InterviewServiceGrpcKt` 구현. 이름 검사와 오류 변환만 한다 |
| `interview/grpc/ServiceTokenInterceptor.kt` | `authorization` 검사 |
| `interview/service/InterviewQueryService.kt` | 읽기 전용 트랜잭션에서 방·참가자 조회, 면접관 아바타 선택, `ParticipationService.ofAll` 참여 횟수 배치 조회 및 `Interview` 입력 모델 생성 |
| `reservation/repository/ReservationRepository.kt` | 참가자 조회 쿼리 추가 (회원 조인, 취소·탈퇴 제외, 예약 ID 순) |

서비스는 도메인 예외(`InterviewLookupResult` 같은 봉인 타입)를 돌려주고, gRPC 상태 코드 변환은 `InterviewGrpcService` 한 곳에서만 한다. REST 쪽 `ErrorCode`와 섞지 않는다.

### 토큰 인터셉터

- 설정: `auth.grpc.tokens` (쉼표로 구분한 목록, 환경 변수 `AUTH_GRPC_TOKENS`). 교체할 때 새 토큰과 옛 토큰을 둘 다 넣는다.
- 비교는 `MessageDigest.isEqual`로 하고, 목록 전체를 항상 끝까지 비교한다(어느 토큰에서 일치했는지로 시간이 달라지지 않게).
- 목록이 비어 있으면 모든 호출을 거절한다(기본값을 두지 않는다). `local` 프로필만 `local-dev-token`을 기본값으로 두어(`dev`는 환경 변수 `AUTH_GRPC_TOKENS`로 받는다) compose의 `REALTIME_CORE_TOKEN` 기본값과 맞춘다.
- 토큰 값은 로그에 쓰지 않는다. 거절은 `warn` 로그 한 줄(원인만)로 남긴다.
- 인터셉터는 서버의 모든 서비스에 적용되는 전역 인터셉터다. 나중에 서비스를 더해도 토큰 없이 열리지 않는다.

### 인가

gRPC 서버는 Spring Security의 HTTP 필터 체인을 거치지 않는다. 사람 회원이 부르는 API가 아니라 서비스 간 호출이므로 [ADR-0032](../adr/0032-authz-check-permission-in-one-place.md)의 `Permission` 표에는 넣지 않고, [권한 문서](authz.md)에 「서비스 호출자(realtime)」 절을 더해 `GetInterview` 한 건과 인증 방식을 적는다. HTTP `RoutePermissionTest`는 gRPC를 보지 않으므로 gRPC 쪽은 아래 테스트가 같은 보장을 한다.

### 설정과 배포

- 포트 9090. compose에서는 호스트로 열지 않고 compose 내부 네트워크로만 쓴다(`realtime`이 `core:9090`으로 호출). 운영에서는 realtime 보안 그룹에서만 9090을 허용한다.
- compose의 `core` 서비스에 `AUTH_GRPC_TOKENS: ${REALTIME_CORE_TOKEN:-local-dev-token}`를 넣어 `realtime`과 같은 값을 쓴다.
- `management` 헬스체크는 HTTP(8080) 그대로다. gRPC 서버 기동 실패는 앱 기동 실패로 드러난다.

## 테스트

모든 테스트는 실제 gRPC 서버를 임의 포트나 in-process로 띄워 클라이언트 스텁으로 호출한다. DB는 기존 Testcontainers를 쓴다.

| 구분 | 경우 | 기대 |
| --- | --- | --- |
| 인증 | 토큰 없음 / 틀림 / 옛 토큰 + 새 토큰 둘 다 설정 | `UNAUTHENTICATED` / `UNAUTHENTICATED` / 둘 다 통과 |
| 인증 | 토큰 목록이 비어 있음 | 모두 `UNAUTHENTICATED` |
| 이름 | `31`, `interviews/`, `interviews/0`, `interviews/01`, `interviews/3/1`, 20자리 | `INVALID_ARGUMENT` |
| 이름 | `interviews/9223372036854775808` (형식은 맞고 `Long` 초과) | `NOT_FOUND` |
| 방 | 없는 ID / 공개 전 방 | `NOT_FOUND` |
| 방 | 취소된 방, 조기 종료된 방 | `FAILED_PRECONDITION` |
| 응답 | 면접자 2 + 면접관 2 예약된 방 | `start_time`·`duration`(30분)·역할·닉네임·아바타·예약 ID 순서 |
| 응답 | 취소된 예약, 탈퇴한 회원 | 참가자에서 빠짐 |
| 응답 | 같은 회원이 취소 후 다시 예약 | 한 번만 나옴 |
| 응답 | 시작 전·진행 중·예정 종료 시각이 지난 방 | 모두 정상 응답(시각 검사는 realtime 몫) |
| 유효성 | 응답이 계약의 유효성 규칙을 모두 지킴 | `avatar_id > 0`, `member_id` 비어 있지 않음, `role` 둘 중 하나 |
| 부트 | 시드 데이터(`DevSeedRunner`)의 방으로 호출 | 참가자가 시드 계정과 일치 |

통합 확인(수동 1회): `docker compose up`으로 core와 realtime을 띄우고, 시드 방에 ws-ticket으로 `room.join`이 되는지 realtime의 시험 페이지로 확인한다.

## 관련 문서 갱신

- [인프라 설계](infra.md): "향후 gRPC 서버" 문구를 현재형으로, 환경 변수 표에 `AUTH_GRPC_TOKENS` 추가.
- [권한 문서](authz.md): 서비스 호출자 절 추가.
- [proto README](../../proto/README.md): 계약 목록의 core 구현 위치.
- README: 로컬에서 `core:9090`이 열린다는 한 줄.
- gRPC 서버 라이브러리 선택과 JWT 자동 인증 제외는 [ADR-0042](../adr/0042-core-grpc-server-with-spring-boot-starter.md)에 남긴다.

## 열린 질문

- 닉네임·아바타가 비어 있는 활성 회원을 응답에서 빼는 처리(위 「참가자 범위」)는 임시 판단이다. 데이터상 없어야 하는 경우이므로, 실제로 생기면 온보딩 검증을 고치는 쪽이 맞다.

## 관련 결정

- [realtime은 방 입장 시 core의 GetInterview gRPC로 예약 정보를 조회한다](../adr/0030-room-get-interview-over-grpc.md)
- [realtime → core gRPC는 공유 랜덤 토큰으로 인증한다](../adr/0009-auth-grpc-shared-token.md)
- [탈퇴한 회원의 예약은 취소하지 않고 자리 셈에서 뺀다](../adr/0038-reservation-skip-withdrawn-members-instead-of-canceling.md)
- [방 상태는 시간으로 계산한다](../adr/0039-reservation-derive-room-status-from-time.md)
- [core gRPC 서버는 Spring Boot starter로 만들고 JWT 자동 인증을 끈다](../adr/0042-core-grpc-server-with-spring-boot-starter.md)
- [노쇼는 core 스케줄러가 시각으로 확정한다](../adr/0055-reservation-core-confirms-no-show-by-time.md)
- [대기실 타임라인·노쇼 차단·출석 기록과 확장 gRPC 계약을 realtime에 도입한다](../adr/0052-room-waiting-timeline-attendance-and-noshow-cancel.md)
