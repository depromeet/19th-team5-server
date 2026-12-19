# 월드 채팅 금칙어 차단은 FE에서 단일 처리한다

승인 | 2026-12-20 | 관련 RFC: [rfc/0003-lobby-realtime-chat-and-notifications.md](../rfc/0003-lobby-realtime-chat-and-notifications.md) | 부분 대체: [ADR-0059](0059-lobby-world-chat-validation-and-broadcast.md) (3번 결정)

## 상황

[ADR-0059](0059-lobby-world-chat-validation-and-broadcast.md)에서는 월드 채팅 금칙어 차단을 core에서 수행하고 `google.rpc.ErrorInfo(PROFANITY_DETECTED, depromeet.lobby.v1)`로 `realtime`과 구분하기로 했다. 그러나 프론트엔드에서 금칙어 라이브러리를 직접 붙여 전송 전 차단을 구현하기로 합의되면서, core에 별도 금칙어 사전을 함께 두면 FE와 BE의 사전이 어긋나는 문제가 생겼다.

## 결정

- 금칙어 차단은 프론트엔드 단일 지점에서 처리한다.
- core(`LobbyService.CreateChatMessage`)에는 별도 금칙어 사전을 두지 않고, `realtime`의 미사용 `PROFANITY_DETECTED`·`ErrProfanity`·`google.rpc.ErrorInfo` 분기를 제거해 상태 코드만으로 오류를 구분한다([ADR-0030](0030-room-get-interview-over-grpc.md)과 통일).

## 이유

- FE가 이미 금칙어 라이브러리를 붙이는 상황에서 BE에 별도 사전을 유지하면 두 사전의 기준이 달라져 FE에서 통과한 문장이 BE에서 막히거나 그 반대가 발생한다.
- core가 반환하지 않는 `PROFANITY_DETECTED` 분기를 `realtime`에 남겨 두면 실행되지 않는 데드 코드와 불필요한 `errdetails` 의존성이 남는다.

## 결과

- 얻는 것: FE/BE 간 금칙어 기준 불일치가 없고, `LobbyService`도 `InterviewService`와 동일하게 상태 코드만으로 오류를 구분해 코드와 의존성이 단순해진다.
- 감수하는 것: 클라이언트를 우회해 WebSocket으로 직접 비속어를 전송하는 요청은 서버에서 차단하지 않는다. 추후 서버 차단이 필요하면 사전 단일화 방식과 함께 다시 도입한다.
