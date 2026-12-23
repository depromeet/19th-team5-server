# 알림 API

[← API 명세 목차](README.md)

내 인앱 알림을 보고 읽음 처리하는 API입니다(`NTF-01`, `NTF-02`). 설계는 [notification.md](../design/notification.md)를 봅니다.

> 지금 서버가 만드는 알림은 **방 취소(`ROOM_CANCELED`)뿐**입니다. 예약 잠금, 대기실 안내, 서류 도착, 결과 도착 알림과 실시간 전달은 아직 없습니다. 새 알림은 목록을 조회해야 보입니다.

---

### GET /notifications — 내 알림 목록

| 항목 | 내용 |
| --- | --- |
| 권한 | 본인 |
| 응답 | 200 |

만든 지 **30일 이내**의 알림을 최신순으로 모두 줍니다. 페이지네이션은 없습니다.

| 필드 | 타입 | 설명 |
| --- | --- | --- |
| `unreadCount` | number | `items` 중 안 읽은 수 |
| `items[].notificationId` | number | |
| `items[].type` | string | `NotificationType` |
| `items[].roomId` | number | |
| `items[].reservationId` | number | 받는 사람의 예약 ID |
| `items[].roomTitle` | string | |
| `items[].startsAt` | string | 방 시작 시각 |
| `items[].cancelReason` | string \| null | `RoomCancelReason`. 방 취소 알림에만 있다 |
| `items[].ticketRefunded` | boolean \| null | 면접자의 방 취소 알림에만 있다. 면접권을 돌려받았으면 `true`, 노쇼 등으로 돌려받지 못하면 `false`. 조회 시점의 예약 상태라, 취소 뒤에 중도 이탈이 반영되면 `true`가 `false`로 바뀔 수 있다 |
| `items[].read` | boolean | |
| `items[].createdAt` | string | |

```json
{
  "unreadCount": 1,
  "items": [
    {
      "notificationId": 31,
      "type": "ROOM_CANCELED",
      "roomId": 12,
      "reservationId": 88,
      "roomTitle": "저녁 인성 면접",
      "startsAt": "2026-12-24T11:00:00Z",
      "cancelReason": "UNDERSTAFFED",
      "ticketRefunded": true,
      "read": false,
      "createdAt": "2026-12-24T10:00:12Z"
    }
  ]
}
```

알림이 없으면 `{"unreadCount": 0, "items": []}`입니다. 화면 문구와 이동할 화면은 `type`으로 정합니다.

방 취소 알림은 그 방의 예약자에게 갑니다. 본인이 직접 취소한 예약에는 가지 않습니다.

### PUT /notifications/{notificationId}/read — 읽음 처리

| 항목 | 내용 |
| --- | --- |
| 권한 | 본인 |
| 응답 | 204 |

이미 읽은 알림에 다시 보내도 204입니다. 전체 읽음 API는 없습니다(`NTF-01`).

**에러**: `NOT_FOUND` (남의 알림, 없는 알림, 30일이 지난 알림)
