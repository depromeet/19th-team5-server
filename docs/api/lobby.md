# 로비 API

3D 로비 전체 통합 월드 채팅 이력 조회 API입니다. 실시간 로비 입장·아바타 동기화·월드 채팅 전송/수신은 [realtime-api.md](../realtime-api.md#4-3d-로비-websocket-wslobby)를 봅니다.

---

## GET /lobby/chat-messages — 월드 채팅 최근 이력 조회

| 항목 | 내용 |
| --- | --- |
| 권한 | 로그인 (온보딩 전·이용 제한 회원 포함, `LOB-04`) |
| 응답 | 200 `LobbyChatMessagesResponse` |

로비 진입 시 최근 30일 이내 월드 채팅 메시지 중 최신 최대 50건을 시간 오름차순(오래된 것 → 최신 순)으로 내려줍니다(`LOB-06`). 운영자가 삭제한 메시지는 빠집니다(`OPS-06`). 이력이 없으면 `items: []`입니다.

- `messageId`는 WebSocket `chat.message.messageId`와 같은 문자열(`string`)입니다.
- `mine`은 조회한 회원이 보낸 메시지면 `true`입니다. 본인 메시지는 닉네임이 아니라 이 값으로 판별하세요. WebSocket `chat.message.mine`과 같은 뜻입니다.
- 발신자가 탈퇴한 경우 `senderNickname`과 `replyTarget.senderNickname`은 `"탈퇴한 사용자"`로 내려옵니다(`MEM-13`, `LOB-07`).
- `senderAvatarId`는 발신자의 지금 아바타 번호(`number`)입니다. 발신자가 탈퇴한 경우 `null`이니 기본 이미지를 보여 주세요. WebSocket `chat.message`에서는 `senderAvatar`(`string`)로 내려갑니다.
- 운영자가 답장 원본을 삭제했으면 `replyTarget.text`가 `"삭제된 메시지"`로 내려옵니다(`LOB-07`).
- 답장이 아니거나 답장 원본이 30일 보관 만료로 삭제·만료된 경우 `replyTarget`은 `null`입니다.

```json
{
  "items": [
    {
      "messageId": "101",
      "senderNickname": "모잉",
      "senderAvatarId": 1,
      "text": "안녕하세요!",
      "sentAt": "2026-12-20T12:34:56.789Z",
      "replyTarget": null,
      "mine": true
    },
    {
      "messageId": "102",
      "senderNickname": "면접러",
      "senderAvatarId": 2,
      "text": "반갑습니다",
      "sentAt": "2026-12-20T12:35:01.000Z",
      "replyTarget": {
        "messageId": "101",
        "senderNickname": "탈퇴한 사용자",
        "text": "안녕하세요!"
      },
      "mine": false
    }
  ]
}
```
