# 면접 정보 조회 gRPC 계약과 실시간 서버 연동 라이브러리 도입

상태: 승인 | 작성: happyhun | 2026-12-03 | 대상: [design/room.md](../design/room.md), [design/auth.md](../design/auth.md), [design/interview.md](../design/interview.md)

## 문제

현재 실시간 서버(realtime)는 개발용 가짜 데이터로 동작하고 있으며, core와 실제 연동하려면 아래 네 가지를 먼저 합의해야 한다.

1. **`.proto` 계약이 없다**: [면접방 설계](../design/room.md), [인증/인가 설계](../design/auth.md), [ADR-0006](../adr/0006-auth-room-role-from-reservation.md)에는 realtime이 core의 `GetParticipants(interview_id)`를 부른다고만 적혀 있고, [`proto/`](../../proto/README.md)에 실제 정의가 없다.
2. **면접 시간표가 계약에 빠져 있다**: [면접 진행 설계](../design/interview.md)의 단계 상태 머신(`WAITING` → `SEATING` → `COMMON` → `CUSTOM` → `FREE` → `FINISHED`)을 돌리려면 core의 시작 시각과 면접 길이가 필요하다(처음에는 1·2·3부 시간으로 설계했다가 #82에서 `duration` 하나로 바꿨다). 지금은 시간표를 받을 방법이 없어 realtime이 임시 설정값을 쓰고 있다.
3. **인증 형식과 에러 대응이 비어 있다**: [ADR-0009](../adr/0009-auth-grpc-shared-token.md)는 공유 토큰을 gRPC 메타데이터로 보낸다고 정했지만 키 이름과 형식이 없다. 없는 면접 ID나 형식이 틀린 ID가 들어왔을 때의 gRPC 상태 코드와 WebSocket 종료 코드 대응도 정해지지 않았다.
4. **realtime 새 라이브러리 도입이 필요하다**: WebSocket 티켓(JWKS) 검증과 gRPC 호출을 구현하려면 Go 모듈에 JWT·gRPC·protobuf 라이브러리를 추가해야 한다.

## 제안

메모리에 없는 방에 첫 `room.join`이 들어오면 realtime이 core에 `GetInterview`를 한 번 호출해 **참가자 목록과 면접 시간표**를 함께 받는다.

```mermaid
sequenceDiagram
    participant C as 브라우저
    participant R as realtime (Go)
    participant S as core (Kotlin)

    C->>R: room.join (interviewId)
    R->>S: GetInterview("interviews/{id}") + Bearer 토큰
    alt 정상 응답
        S-->>R: Interview (시간표 + 참가자 목록)
        R->>R: 방·면접 진행 초기화 후 참가자 확인
        R-->>C: room.joined, room.participants, ...
    else 오류 응답
        S-->>R: gRPC 상태 코드
        R-->>C: 대응하는 WebSocket 종료 코드로 닫기
    end
```

### 1. gRPC 계약 (`proto/depromeet/interview/v1/interview.proto`)

AIP-131 Get 패턴을 따라 참가자 목록과 시간표를 면접 리소스 하나(`Interview`)로 조회한다.

```protobuf
syntax = "proto3";

package depromeet.interview.v1;

import "google/protobuf/duration.proto";
import "google/protobuf/timestamp.proto";

option go_package = "github.com/depromeet/19th-team5-server/services/realtime/internal/interviewpb;interviewpb";
option java_multiple_files = true;
option java_outer_classname = "InterviewProto";
option java_package = "com.depromeet.core.interview.grpc.v1";

service InterviewService {
  // 면접 시간표와 예약된 참가자 목록을 조회한다.
  rpc GetInterview(GetInterviewRequest) returns (Interview);
}

message Interview {
  // 리소스 이름. 형식: "interviews/{interview}" ({interview}는 1~19자리 양의 정수 문자열, 예: "interviews/31")
  string name = 1;
  google.protobuf.Timestamp start_time = 2;
  // 면접 전체 길이. `start_time`부터 센다.
  google.protobuf.Duration duration = 7;
  repeated Participant participants = 6;
  // 1·2·3부 시간 필드(3~5번)는 면접을 단계로 나누지 않게 되어 `duration`으로 바꿨다. 번호와 이름은 다시 쓰지 않는다.
  reserved 3, 4, 5;
  reserved "common_duration", "custom_duration", "free_duration";
}

message GetInterviewRequest {
  // 리소스 이름. 형식: "interviews/{interview}" ({interview}는 1~19자리 양의 정수 문자열, 예: "interviews/31")
  string name = 1;
}

message Participant {
  // WebSocket 티켓의 sub 클레임과 같은 회원 ID 문자열
  string member_id = 1;
  string nickname = 2;

  enum Role {
    ROLE_UNSPECIFIED = 0;
    INTERVIEWER = 1;
    INTERVIEWEE = 2;
  }

  Role role = 3;
  // 회원의 온보딩 아바타 번호 (1 이상, core Member.avatarId)
  int32 avatar_id = 4;
}
```

#### 필드 규칙

- **리소스 이름 (`name`)**: AIP-122·AIP-131에 따라 `interviews/{interview}` 형식을 쓰고, 응답은 리소스 메시지(`Interview`) 자체를 돌려준다. `{interview}`는 DB 자동 증가 `BIGINT`에 해당하는 양의 정수 문자열(숫자 1~19자리, 예: `interviews/31`)이다.
- **아바타 (`avatar_id`)**: core DB(`SMALLINT`)와 REST 응답에 맞춰 `int32 avatar_id`로 내려준다. realtime은 기존 WebSocket `room.participants`의 `avatar` 문자열 계약에 맞춰 변환해 전달하거나, 프론트엔드와 합의해 숫자로 통일한다.
- **시간표와 착석 규칙**: core는 시작 시각(`start_time`)과 면접 전체 길이(`duration`)만 내려준다. 1·2·3부 시간은 정책이 바뀌어 없앴다(#82). 착석 제한 시간(60초)은 예약 데이터가 아니라 진행 규칙이므로 realtime 설정으로 남긴다.
- **예약 면접자 수**: 별도 필드를 두지 않고, realtime이 `participants`에서 `role == INTERVIEWEE`인 항목을 세어 착석 완료 판정에 쓴다.

#### 응답 유효성 규칙

core는 아래 조건을 만족하는 응답을 내려줘야 한다. 하나라도 어기면 realtime은 비정상 응답으로 보고 일시 장애(`1013 Try Again Later`)와 같이 처리한다.

| 필드 | 필수 조건 |
| --- | --- |
| `start_time` | 누락되지 않고 유효한 시각 |
| `duration` | 누락되지 않고 유효하며 `0`보다 큼 |
| `Participant.member_id` | 비어 있지 않은 문자열 (WebSocket 티켓 `sub`와 동일) |
| `Participant.role` | `INTERVIEWER` 또는 `INTERVIEWEE` (`ROLE_UNSPECIFIED`와 알 수 없는 enum 값은 거절 — AIP-126, proto3 open enum 대응) |
| `Participant.avatar_id` | `0`보다 큰 정수 |

### 2. 인증 메타데이터와 전송

- **메타데이터 형식**: 키는 `authorization`, 값은 `Bearer <공유 토큰>`으로 보낸다(HTTP/2 규칙에 따라 키는 소문자).
- **전송 보안 (v1)**: TLS 없이 전송한다([ADR-0009](../adr/0009-auth-grpc-shared-token.md)).
- **core 검증**: `ServerInterceptor`에서 일정 시간 비교(`MessageDigest.isEqual`)로 토큰을 확인한다. 토큰 교체 중에는 새 토큰과 옛 토큰을 함께 허용한다([ADR-0009](../adr/0009-auth-grpc-shared-token.md)).
- **realtime 전송**: `RequireTransportSecurity()`가 `false`인 `PerRPCCredentials`와 `insecure.NewCredentials()`로 싣는다. 토큰 값은 명령행 플래그가 아니라 환경 변수(`REALTIME_CORE_TOKEN`)로 주입한다.

### 3. gRPC 상태 코드와 WebSocket 종료 코드 대응

| core 상황 | gRPC 상태 | WebSocket 종료 코드 | 브라우저 동작 |
| --- | --- | --- | --- |
| 서비스 토큰 없음·틀림 | `UNAUTHENTICATED` | `1013 Try Again Later` | 재연결 규칙대로 다시 연결 (서버 설정 오류로 로그 기록) |
| 취소된 방 (#82에서 바꿈. 대기실 오픈 전이나 면접이 끝난 것은 시작 시각과 `duration`으로 realtime이 판단한다) | `FAILED_PRECONDITION` | `4012 ROOM_NOT_OPEN` | 다시 연결하지 않음 |
| 없는 면접 ID | `NOT_FOUND` | `4003 FORBIDDEN` | 다시 연결하지 않음 |
| 형식이 틀린 `name` (`interviews/` 누락, `/` 포함, ID 형식 위반 등) | `INVALID_ARGUMENT` | `4003 FORBIDDEN` | 다시 연결하지 않음 |
| 응답 불가·시간 초과·내부 오류 | `UNAVAILABLE`, `DEADLINE_EXCEEDED`, `INTERNAL` 등 | `1013 Try Again Later` | 재연결 규칙대로 다시 연결 |
| 응답 유효성 규칙 위반 (1절 표 참고) | — (정상 응답 본문 오류) | `1013 Try Again Later` | 재연결 규칙대로 다시 연결 |

- `room.join`의 `interviewId`는 클라이언트 입력이므로 잘못된 형식이 들어올 수 있다. `INVALID_ARGUMENT`를 `NOT_FOUND`와 같이 `4003 FORBIDDEN`으로 닫아야 브라우저가 `1013` 재연결 루프에 빠지지 않는다.

### 4. 생성 코드 관리

- `.proto` 원본은 레포 루트 `proto/`에 둔다.
- **realtime (Go)**: 생성 코드를 `services/realtime/internal/interviewpb`에 커밋해, 별도 코드 생성 도구 없이 `go build`와 `go test`가 돌아가게 한다.
- **core (Kotlin)**: Gradle 빌드 과정에서 `proto/`를 읽어 생성한다.

### 5. 실시간 서버 새 라이브러리 도입

| 라이브러리 | 용도 |
| --- | --- |
| `github.com/golang-jwt/jwt/v5` | WebSocket 티켓(`ws-ticket+jwt`, RS256) 파싱과 클레임 검증 |
| `google.golang.org/grpc` | core gRPC 클라이언트 |
| `google.golang.org/protobuf` | protobuf 메시지·`Timestamp`·`Duration` 직렬화 |

- **티켓 검증 옵션과 추가 확인**: `WithValidMethods([]string{"RS256"})`, `WithIssuer`, `WithAudience`, `WithExpirationRequired()`, `WithLeeway(60s)`를 쓴다. `typ`은 키 조회 함수 첫 줄에서 확인하고, `sub`·`jti`·`iat` 누락은 직접 거절한다. 이에 더해 [인증/인가 설계](../design/auth.md) "WebSocket 연결 (티켓)" 4단계에 따라 아래 두 가지를 직접 구현한다.
  - 같은 티켓 재사용 막기 (`jti`를 `exp + 60초`까지 메모리에 기억)
  - realtime 재시작 전에 발급된 티켓 거절 (`iat ≥ 켜진 시각`)
- **JWKS 캐시·갱신**: [인증/인가 설계](../design/auth.md) "JWKS 캐시 (realtime)"의 규칙(기동 시 1회 조회, 5분 주기 갱신, 모르는 `kid`는 1분에 한 번까지 재조회)은 별도 캐시 라이브러리 없이 표준 `net/http`와 이미 사용 중인 `golang.org/x/time/rate`로 직접 구현한다.

## 단점

- **평문 gRPC 전송**: v1에서는 TLS 없이 공유 토큰을 보낸다([ADR-0009](../adr/0009-auth-grpc-shared-token.md)). 서버를 분리하기 전에 mTLS로 전환해야 한다.
- **Go 생성 코드 커밋 비용**: `.proto`를 고칠 때마다 `services/realtime/internal/interviewpb`의 생성 코드를 함께 갱신해 커밋해야 한다.
- **기존 문서의 RPC 이름 갱신 필요**: 승인 시 [면접방 설계](../design/room.md), [인증/인가 설계](../design/auth.md), [면접 진행 설계](../design/interview.md), [`proto/README.md`](../../proto/README.md), [`services/realtime/README.md`](../../services/realtime/README.md)의 `GetParticipants`를 `GetInterview`로 고쳐야 한다(이미 승인된 ADR은 고치지 않는다).
- **질문 이력 저장·종료 통지 분리**: 이 계약은 방 정보 조회만 다룬다. 질문 이력 저장과 면접 종료 통지는 core의 관련 데이터 모델이 정해진 뒤 별도 계약으로 추가한다.

## 다른 방법들

| 대안 | 고르지 않은 이유 |
| --- | --- |
| 기존 이름 `GetParticipants` 유지 + 시간표 추가 | 기존 문서 수정은 적지만 RPC 이름과 응답 내용이 어긋나고, AIP-131 리소스 중심 패턴과 맞지 않는다. |
| 참가자 조회와 시간표 조회를 RPC 두 개로 분리 | 방 생성 시 두 번 호출해야 하고 부분 실패를 다뤄야 한다. 참가자를 AIP-132 List로 나누면 소규모 목록에 불필요한 `page_size`·`page_token`이 강제된다. |
| 없는 면접(`NOT_FOUND`)을 `4012 ROOM_NOT_OPEN`으로 합치기 | 에러 분기가 하나 줄지만 "대기실 오픈 전·종료"라는 코드 의미와 어긋난다. |
| JWKS 캐시에 `MicahParks/keyfunc` v3(`+jwkset`) 사용 | 1분 안 두 번째 모르는 `kid` 요청에서 즉시 거절하지 않고 `Wait(ctx)`로 대기해 업그레이드 요청을 붙잡으며, 의존성이 두 개 늘어난다. (`lestrrat-go/jwx` v4의 `jwk`에는 내장 캐시가 없다.) |
| Go 생성 코드를 커밋하지 않고 `go generate`로 생성 | 모든 개발자 환경과 CI에 코드 생성 도구를 설치하고 버전을 맞춰야 한다. |

## 영향

- **core (Kotlin)**: `proto/depromeet/interview/v1/interview.proto`에 맞춰 `InterviewService.GetInterview` gRPC 서버와 `authorization: Bearer <토큰>` 검증 `ServerInterceptor`를 구현한다. 시간 조건(`FAILED_PRECONDITION`), 면접 존재 여부(`NOT_FOUND`), 리소스 이름 형식(`INVALID_ARGUMENT`)을 검사하고 `Member` 정보를 `Participant`로 변환해 내려준다.
- **realtime (Go)**: `internal/interviewpb` 생성 코드, `internal/corerpc` gRPC 클라이언트, `internal/ticket` JWKS·티켓 검증기를 추가하고 `golang-jwt/jwt/v5`·`grpc`·`protobuf` 의존성을 도입한다. 방 생성 직후가 아니라 `GetInterview` 응답을 받은 뒤 해당 시간표와 면접자 수로 면접 진행 방을 시작하도록 바꾼다.
- **클라이언트**: 변경 없다. 기존 WebSocket 종료 코드(`4003`, `4012`, `1013`) 처리 규칙을 그대로 쓴다.

## 미해결 질문

- [x] `{interview}` ID의 기본 형식과 길이 상한 → DB 자동 증가 `BIGINT`에 맞춰 숫자 1~19자리 양의 정수 문자열(예: `"31"`)로 확정
- [x] `Participant.avatar` 타입 → core DB(`SMALLINT`)와 REST 응답에 맞춰 `int32 avatar_id`로 확정
- [x] core 쪽 `java_package` 경로(`com.depromeet.core.interview.grpc.v1`) → 제안안으로 승인 (Gradle protobuf 플러그인 구성은 core 구현 시 확정)
- [ ] `proto/` 코드 생성 도구 (`buf` vs `protoc`) — realtime 구현 PR에서 확정
- [ ] `GetInterview`에서 대기실 오픈 전/면접 종료를 판단하는 정확한 시간 창 — core 구현 PR에서 확정
