# 알림 API

[← API 명세 목차](README.md)

내 인앱 알림을 보고 읽음 처리하고, 새 알림 신호를 받는 API입니다(`NTF-01`, `NTF-02`). 설계는 [notification.md](../design/notification.md)를 봅니다.

> 새 알림이 생기면 [스트림](#get-notificationsstream--새-알림-신호-sse)으로 신호가 옵니다. 알림의 원본은 목록이므로 신호를 놓쳐도 목록 조회로 모두 보입니다.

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
| `items[].scheduleType` | string | `REGULAR`(정규방) 또는 `ON_DEMAND`([자유방](room.md#자유방)) |
| `items[].startsAt` | string \| null | 방 시작 시각. 자유방은 `null` |
| `items[].cancelReason` | string \| null | `RoomCancelReason`. 방 취소 알림에만 있다 |
| `items[].ticketRefunded` | boolean \| null | 면접자의 방 취소 알림에만 있다. 면접권을 돌려받았으면 `true`, 노쇼 등으로 돌려받지 못하면 `false`. 조회 시점의 예약 상태라, 취소 뒤에 중도 이탈이 반영되면 `true`가 `false`로 바뀔 수 있다. 면접권을 쓰지 않는 자유방은 `null` |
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
      "scheduleType": "REGULAR",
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

**알림 유형** (`NTF-02`). 서버는 1분마다 확인하므로 아래 시점보다 1분 남짓(`RESERVATION_LOCKED`는 2분 남짓) 늦을 수 있습니다. 한 방에서 유형마다 한 번만 받습니다. 자유방은 `ROOM_CANCELED`와 `RESULT_ARRIVED`만 보냅니다.

| `type` | 만드는 시점 | 받는 사람 |
| --- | --- | --- |
| `RESERVATION_LOCKED` | 시작 1시간 전, 인원 검사를 통과한 뒤 | 그 방 예약자 |
| `WAITING_ROOM_SOON` | 시작 10분 전 | 그 방 예약자 |
| `DOCUMENTS_ARRIVED` | 시작 시각 | 면접관 |
| `RESULT_ARRIVED` | 결과가 열린 뒤(`EVL-03`) | 면접자. 노쇼·중도 이탈한 면접자는 결과를 볼 수 있어도 알림은 받지 않는다 |
| `ROOM_CANCELED` | 방이 취소되는 즉시 | 그 방 예약자. 본인이 직접 취소한 예약에는 가지 않는다 |

### PUT /notifications/{notificationId}/read — 읽음 처리

| 항목 | 내용 |
| --- | --- |
| 권한 | 본인 |
| 응답 | 204 |

이미 읽은 알림에 다시 보내도 204입니다. 전체 읽음 API는 없습니다(`NTF-01`).

**에러**: `NOT_FOUND` (남의 알림, 없는 알림, 30일이 지난 알림)

---

### GET /notifications/stream — 새 알림 신호 (SSE)

| 항목 | 내용 |
| --- | --- |
| 권한 | 본인 |
| 응답 | 200 `text/event-stream` |

```
:connected

event:notification
data:{}

:heartbeat
```

- `event: notification`을 받으면 `GET /notifications`를 다시 조회합니다. 데이터에는 알림 내용이 없습니다.
- `:`로 시작하는 줄은 주석입니다. `:heartbeat`는 30초마다 옵니다.
- **`EventSource`를 쓰지 않습니다.** `Authorization` 헤더를 보낼 수 없습니다. `fetch` 스트리밍으로 받고, 토큰을 주소에 싣지 않습니다.
- **처음 연결할 때도, 다시 연결할 때도 `:connected`를 받은 뒤에 `GET /notifications`를 조회합니다.** 조회를 먼저 하면 조회와 연결 사이에 생긴 알림의 신호를 놓칩니다. 끊긴 동안의 신호는 다시 오지 않습니다.
- 액세스 토큰이 만료되는 시각에 서버가 연결을 닫습니다. 끊겼을 때 토큰 만료 시각이 지났으면 401을 기다리지 말고 **먼저 재발급**합니다. 만료 뒤 60초 안의 토큰은 연결이 200으로 열렸다가 바로 닫힙니다.
- 서버 배포 등 다른 이유로 끊겨도 같은 방식으로 다시 연결합니다. 바로 반복하지 말고 간격을 두세요.
- 회원당 연결은 5개까지입니다. 6번째를 열면 가장 오래된 연결이 닫힙니다. 탭이 6개 이상이거나 짧은 시간에 여러 번 새로고침하면(끊긴 연결은 서버가 전송 실패를 알아챌 때까지 개수에 남을 수 있습니다) 열려 있던 연결이 닫힐 수 있으니, 재연결 간격을 점점 늘리세요.
