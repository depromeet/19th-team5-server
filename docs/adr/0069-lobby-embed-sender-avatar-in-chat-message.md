# 월드 채팅 메시지에 발신자 아바타를 넣는다

승인 | 2026-12-31 | 관련 RFC: 없음

<!-- 한 번 쓰면 고치지 않는다. 결정이 바뀌면 새 ADR을 쓰고, 이 문서 상태를 "대체됨 → [새 ADR](...)"로만 바꾼다 -->

## 상황

월드 채팅 시안은 메시지 왼쪽에 발신자 아바타를 표시한다(`LOB-05`). 그런데 채팅 응답에는 발신자 닉네임만 있어 클라이언트가 아바타를 알 수 없다. 채팅은 전체 로비에 가지만 아바타가 담긴 `lobby.participants`는 같은 채널만 알려 주고, 이력에는 접속하지 않은 회원의 메시지도 있다. 발신자 ID가 없고 닉네임은 중복이 허용되어(`MEM-04`) 참가자 목록과 맞출 수도 없다.

## 결정

1. 채팅 메시지에 발신자 아바타 번호를 넣는다. gRPC `ChatMessage.sender_avatar_id`, WebSocket `chat.message`의 `senderAvatar`(string), REST 이력의 `senderAvatarId`(number)다. 이름과 타입은 각 API가 이미 쓰는 아바타 필드(`avatar_id`, `avatar`, `avatarId`)를 따른다.
2. 채팅 행에 저장하지 않고 닉네임처럼 `member`를 조인해 읽는다.
3. 이력에서 탈퇴한 발신자는 `null`이다(`MEM-13`). 실시간 메시지는 활성 회원만 보내므로 항상 값이 있다. realtime은 `sender_avatar_id`가 1보다 작으면 다른 필수 필드가 빠졌을 때처럼 계약 위반으로 처리한다.
4. 답장 인용(`replyTarget`)에는 넣지 않는다. 표시하는 시안이 없다.

## 이유

| 방법 | 판단 |
| --- | --- |
| 메시지에 넣는다 (선택) | 이미 `senderNickname`을 이렇게 준다. Discord도 메시지의 [`author`](https://github.com/discord/discord-api-docs/blob/main/developers/resources/message.mdx)에 이름과 아바타를 담는다 |
| 발신자 ID만 주고 프로필은 따로 조회한다 | Slack이 [메시지](https://docs.slack.dev/reference/events/message)에 사용자 ID만 담고 [`users.info`](https://docs.slack.dev/reference/methods/users.info)로 프로필을 주는 방식이다. 다른 회원의 프로필 조회 API와 클라이언트 캐시를 새로 만들어야 하는데, 필요한 값은 번호 하나다 |
| 보낼 때의 아바타를 채팅 행에 저장한다 | 컬럼이 늘고, 탈퇴할 때 채팅 행의 값도 지워야 한다 |

## 결과

- 얻는 것: 클라이언트가 추가 조회 없이 모든 메시지에 아바타를 표시한다. DB 스키마는 바뀌지 않는다.
- 감수하는 것: 발신자가 아바타를 바꾸면 이미 받은 메시지는 그대로이고, 이력을 다시 조회해야 새 아바타가 나온다.
