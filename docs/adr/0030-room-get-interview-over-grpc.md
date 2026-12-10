# 실시간 서버는 core의 `GetInterview` 하나로 면접 시간표와 참가자 목록을 받는다

승인 | 2026-12-04 | 관련 RFC: [rfc/0001-room-interview-grpc.md](../rfc/0001-room-interview-grpc.md)

## 상황

실시간 서버가 개발용 가짜 데이터 없이 core와 붙으려면 gRPC 계약이 있어야 했다. 기존 문서에는 `GetParticipants(interview_id)`라는 이름만 있었고, 면접 진행에 필요한 시간표를 받을 방법, 인증 메타데이터 형식, 없는 면접 ID의 처리가 정해지지 않았다. RFC-0001에서 core 담당자와 이를 정했다.

## 결정

- `depromeet.interview.v1.InterviewService/GetInterview` 하나로 시작 시각, 면접 전체 길이(`duration`), 참가자 목록을 함께 받는다(#82: 처음의 1·2·3부 시간 필드는 면접이 단계로 나뉘지 않게 되어 없앴고 번호는 `reserved`로 막았다). 요청은 `name`(`interviews/{interview}`)이고 응답은 `Interview` 리소스 자체다.
- 참가자 역할 enum은 `ROLE_UNSPECIFIED = 0`, `INTERVIEWER`, `INTERVIEWEE`이고, 값에 enum 이름을 붙이지 않는다.
- 공유 토큰은 메타데이터 `authorization: Bearer <토큰>`으로 보낸다. v1은 TLS 없이 보낸다(ADR-0009).
- gRPC 상태와 WebSocket 종료 코드는 이렇게 잇는다.

| gRPC 상태 | 종료 코드 |
| --- | --- |
| `FAILED_PRECONDITION` (취소된 방. 대기실 오픈 전이나 면접이 끝난 것은 realtime이 시작 시각과 `duration`으로 판단한다. #82) | `4012 ROOM_NOT_OPEN` |
| `NOT_FOUND`, `INVALID_ARGUMENT` | `4003 FORBIDDEN` |
| 그 밖의 오류, 응답 유효성 규칙 위반 | `1013 Try Again Later` |

- 착석 시간(60초)은 core가 주지 않고 실시간 서버가 정한다. 예약 면접자 수는 참가자 목록의 `INTERVIEWEE` 수로 센다.
- `google.api` annotation(`http`, `field_behavior`, `resource`, `resource_reference`, `method_signature`)은 쓰지 않는다. 모든 요소에 영어 주석을 단다.
- `.proto`는 레포 루트 `proto/`에 두고, Go 생성 코드는 `services/realtime/internal/interviewpb`에 커밋한다. 생성 플러그인은 realtime `go.mod`의 `tool`로 버전을 고정한다.

## 이유

- 리소스 하나를 Get으로 받는 것은 AIP-131 모양이고, 면접방 설계의 "방을 만들 때 한 번 받는다"와 맞는다. 참가자와 시간표를 RPC 두 개로 나누면 한쪽만 실패하는 경우를 다뤄야 하고, 참가자를 List로 나누면 AIP-132가 네 명짜리 목록에 페이지 필드를 요구한다. `GetParticipants`에 시간표를 더하는 안은 문서 수정이 적지만 이름과 내용이 어긋난다.
- `buf lint`의 `STANDARD` 규칙은 응답 이름을 `GetInterviewResponse`로, enum 값에 `ROLE_` 접두어를 요구한다. AIP-131(Get은 리소스를 돌려준다)과 AIP-126(메시지 안 enum 값에는 이름을 붙이지 않는다)을 따르려고 이 두 규칙만 뺐다.
- `INVALID_ARGUMENT`를 `1013`으로 보내면 클라이언트가 보낸 잘못된 `interviewId`로 브라우저가 재연결을 되풀이한다. 브라우저가 할 일("다시 연결하지 않음")이 `NOT_FOUND`와 같으므로 묶었다. 로비의 면접 목록은 공개 조회라 방 ID가 있는지는 비밀이 아니다.
- `google.api` annotation은 AIP-127·203·123·131이 요구하지만, 이 계약에는 annotation을 읽는 곳이 없다. HTTP 변환(transcoding)을 하지 않는 서버 사이 gRPC이고, annotation을 읽는 클라이언트 생성기(GAPIC 등)도 쓰지 않는다. 넣으려면 buf에 `googleapis` 의존성을, Go 모듈에 `genproto/googleapis/api`를 들여와야 하고, core 빌드도 같은 의존성을 받아야 한다. 필드의 필수 여부와 형식은 주석과 응답 유효성 규칙에 적었다.
- 생성 코드를 커밋하면 `go build`, `go test`가 생성 도구 없이 돈다. 플러그인을 `go tool`로 고정하면 누가 생성해도 생성 파일 머리의 버전이 같다.

## 결과

- 얻는 것: 방을 만들 때 core 호출이 한 번이고, 면접 진행이 core의 시간표로 시작한다. 잘못된 면접 ID로 재연결 루프에 빠지지 않는다.
- 감수하는 것: `.proto`를 고칠 때마다 Go 생성 코드를 함께 커밋해야 한다. `4012`로 닫히는 것으로 목록에 없는 사람도 방이 있다는 것을 안다. TLS 없이 토큰이 오간다(ADR-0009).
