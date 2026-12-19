# 월드 채팅은 realtime에서 빠른 차단과 초당 1회 제한만 맡고 core 저장 뒤 전체 로비에 브로드캐스트한다

승인 | 2026-12-20 | 관련 RFC: [rfc/0003-lobby-realtime-chat-and-notifications.md](../rfc/0003-lobby-realtime-chat-and-notifications.md)

## 상황

3D 로비의 전체 통합 월드 채팅(`LOB-04` ~ `LOB-07`, `COM-02`, `MEM-13`)을 `services/realtime/internal/lobby`에 추가하면서 네 가지를 정해야 했다.

1. 글자 수(확장 자소 200자)·금칙어·빈도 제한(1초당 1회) 검증을 realtime과 core 사이에 어떻게 나눌지.
2. `CreateChatMessage` gRPC 호출을 WebSocket read loop에서 동기로 부를지 비동기로 부를지, 그리고 발신자가 응답 전에 퇴장·교체되거나 서버가 종료될 때 어떻게 다룰지.
3. `INVALID_ARGUMENT` 안에서 일반 텍스트 오류와 금칙어 차단을 어떻게 구분할지.
4. WebSocket 답장 필드명을 `lobby.proto`·에러 코드와 어떻게 맞출지.

## 결정

1. **검증 책임 분담과 `VisibleText` 상한 정합**: realtime은 빈 문자열·공백만·제어 문자(`unicode.IsControl`)·코드 포인트 2,000 초과(core `VisibleText` 상한 `200 × 10`과 일치)·`replyTargetMessageId` 양의 정수 형식(`^[1-9][0-9]{0,18}$`)과 참가자당 1초당 1회 토큰 버킷 제한(중복 접속 `4009` 제자리 교체 시 기존 제한기 인계)만 맡는다. 확장 자소 클러스터 1~200자(`COM-02`), 공용 금칙어 사전 차단, 답장 원본 조회, DB 저장은 core(`LobbyService.CreateChatMessage`)가 단일 지점에서 수행한다.
2. **비동기 저장 후 전체 브로드캐스트와 컨텍스트 분리**: `CreateChatMessage`는 read loop를 막지 않도록 고루틴에서 연결 취소를 끊은 `context.WithTimeout(context.WithoutCancel(ctx), 5s)`로 호출하고, `hub`에는 `context.Context` 필드 대신 취소 함수 목록과 `WaitGroup`을 두어 `Server.Shutdown` 시작 시 `h.closed` 설정과 함께 즉시 취소한다. 저장에 성공하면 발신자가 그사이 퇴장·교체되었더라도 현재 로비 전체에 `chat.message`를 브로드캐스트하고, 실패(`chat.error` 또는 탈퇴 시 `4003 FORBIDDEN`)는 발신 세션이 아직 활성일 때만 적용한다.
3. **`google.rpc.ErrorInfo`로 금칙어 차단 구분**: `CreateChatMessage`가 `INVALID_ARGUMENT`를 반환할 때 `google.rpc.ErrorInfo(reason = "PROFANITY_DETECTED", domain = "depromeet.lobby.v1")`가 첨부되어 있으면 `chat.error`의 `PROFANITY_DETECTED`(`profanity`)로, 그 외 `INVALID_ARGUMENT`는 `INVALID_MESSAGE`(`invalid-field-value`, `/payload/text`)로 변환한다.
4. **전 계층 답장 필드명 통일**: WebSocket 페이로드(`replyTargetMessageId`, `replyTarget`)와 Go 타입(`ChatMessage.ReplyTarget`)도 `lobby.proto`(`reply_target_message_id`, `reply_target`)와 에러 코드(`reply-target-not-found`)에 맞춰 전치사 없는 이름으로 통일한다.

## 이유

- Go 표준 라이브러리에는 확장 자소 클러스터 분할기가 없고, 금칙어 사전을 core와 realtime 양쪽에 복제하면 동기화 비용이 생긴다([ADR-0054](0054-interview-save-question-before-share.md)와 같은 기준). `VisibleText`와 동일한 코드 포인트 상한(2,000)과 제어 문자 범위(`Cc`)를 쓰면 결합 이모지 200자 같은 유효 입력을 오탐하지 않으면서 과대·잘못된 요청의 gRPC 호출을 막을 수 있다.
- `coder/websocket`은 `ws.Read`가 멈추면 close·pong 제어 프레임을 처리하지 못하므로 gRPC 호출을 read loop 밖으로 빼야 한다. 또한 `connCtx`에서 직접 파생하면 발신자가 막 끊어진 시점에 이미 출발한 저장 호출이 취소되어 DB 이력과 실시간 화면이 어긋나므로 `WithoutCancel`로 분리하고, Google Go 스타일 가이드에 맞춰 구조체에 `context.Context` 필드를 두지 않는다.
- `InterviewService`는 상태 코드만으로 오류를 구분하지만([ADR-0030](0030-room-get-interview-over-grpc.md)), 월드 채팅은 클라이언트가 일반 입력 오류와 금칙어 토스트를 분기해야 하므로 AIP-193 `ErrorInfo`를 `(reason, domain)` 쌍으로 확인한다.
- AIP-140의 전치사 배제·이름 통일 권장 규칙에 맞춰 gRPC·Go·WebSocket·에러 코드의 답장 식별자 이름을 하나로 맞춘다.

## 결과

- 얻는 것: `space.move`와 WebSocket 제어 프레임이 채팅 저장 지연에 막히지 않고, DB 이력과 실시간 브로드캐스트 일관성이 유지되며, 금칙어·자소 수 정책의 단일 진실 원천이 core에 유지된다.
- 감수하는 것: 채팅 전송 지연과 가용성이 core `CreateChatMessage` 응답에 의존하며, 발신자가 연결을 끊은 직후에도 이미 출발한 저장 호출은 최대 5초(또는 서버 종료 시점)까지 유지된다.
