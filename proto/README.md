# proto

서비스 간 gRPC 계약(`.proto`)을 관리합니다.

## 규칙

- 파일은 `depromeet/<도메인>/v<버전>/<도메인>.proto`에 두고, proto 패키지는 경로와 같게(`depromeet.interview.v1`) 쓴다.
- 메시지와 RPC 모양은 AIP를 따른다. `buf lint`는 `STANDARD` 규칙에서 AIP와 부딪히는 두 가지(Get이 리소스 자체를 돌려주는 것, 메시지 안 enum 값에 enum 이름을 붙이지 않는 것)만 뺀다(`buf.yaml`).
- 계약을 바꾸면 이 디렉터리에서 `buf lint`와 `buf generate`를 돌리고, 생성된 Go 코드(`services/realtime/internal/interviewpb`, `services/realtime/internal/lobbypb`)를 함께 커밋한다. Go 생성 플러그인은 `services/realtime/go.mod`의 `tool`로 버전을 고정하고 `go tool`로 부른다.
- core(Kotlin)는 Gradle 빌드에서 이 디렉터리를 읽어 생성한다.

```bash
cd proto
buf lint
buf generate
api-linter --config api-linter.yaml --proto-path . depromeet/interview/v1/interview.proto depromeet/lobby/v1/lobby.proto
```

`api-linter`는 구글의 AIP 검사 도구다(`go install github.com/googleapis/api-linter/cmd/api-linter@latest`). `google.api` annotation 규칙들과 `java-package` 규칙은 `api-linter.yaml`에서 일부러 껐다. annotation은 쓰는 곳이 없고, Java 패키지는 core 서비스 패키지 아래에 두기로 했다([ADR-0030](../docs/adr/0030-room-get-interview-over-grpc.md), [ADR-0052](../docs/adr/0052-room-waiting-timeline-attendance-and-noshow-cancel.md)).

## 계약 목록

| RPC | 제공 | 사용 | 설명 |
| --- | --- | --- | --- |
| `depromeet.interview.v1.InterviewService/GetInterview` | core (`services/core`, `interview/grpc/InterviewGrpcService`) | realtime | 면접 시간표(`waiting_room_open_time`, `start_time`, `duration`)와 참가자 목록 조회. 결정은 [RFC-0001](../docs/rfc/0001-room-interview-grpc.md), [ADR-0052](../docs/adr/0052-room-waiting-timeline-attendance-and-noshow-cancel.md) |
| `depromeet.interview.v1.InterviewService/RecordAttendance` | core | realtime | 대기실 마이크 체크 출석 기록(멱등, fail-closed) |
| `depromeet.interview.v1.InterviewService/ReportDropout` | core | realtime | 면접 시작 후 5분 유예 만료 중도 이탈 보고 |
| `depromeet.interview.v1.InterviewService/FinishInterview` | core | realtime | 면접 정상·조기 종료 시각 보고 |
| `depromeet.interview.v1.InterviewService/CancelInterview` | core | realtime | 노쇼 인원 미달·진행 중 한쪽 역할 0명 방 취소 보고 |
| `depromeet.interview.v1.InterviewService/CreateInterviewQuestion` | core | realtime | 실시간 출제 질문 저장 및 `question_id` 발급 |
| `depromeet.lobby.v1.LobbyService/GetMember` | core (`services/core`, `lobby/grpc/LobbyGrpcService`) | realtime | 로비 입장 시 회원 공개 프로필(`MEM-07`·`MEM-08`) 조회. 결정은 [RFC-0003](../docs/rfc/0003-lobby-realtime-chat-and-notifications.md), [ADR-0058](../docs/adr/0058-lobby-endpoint-and-channel-sync.md) |
| `depromeet.lobby.v1.LobbyService/CreateChatMessage` | core (`services/core`, `lobby/grpc/LobbyGrpcService`) | realtime | 월드 채팅 검증·멱등 저장 및 답장 원본 조회 ([ADR-0059](../docs/adr/0059-lobby-world-chat-validation-and-broadcast.md), [ADR-0060](../docs/adr/0060-lobby-profanity-filter-on-frontend.md)) |
