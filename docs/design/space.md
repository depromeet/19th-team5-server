# 아바타 공간 동기화 설계

담당: happyhun | 최종 갱신: 2026-12-20

## 개요

면접방(`/ws`)과 3D 로비 채널(`/ws/lobby`)에 들어온 참가자의 아바타 위치·방향·자세를 실시간 서버의 WebSocket 연결 위에서 `space.*` 메시지로 동기화한다. 위치 상태는 메모리에만 두고 방·채널이 지워지면 함께 사라진다.

## 목표와 비목표

**목표**

- 면접방과 로비 채널 참가자의 아바타 평면 좌표(`x`, `z`), 바라보는 방향(`yawRad`), 자세(`pose`)를 같은 공간의 다른 참가자에게 실시간으로 전달한다.
- 새로 입장하거나 끊긴 뒤 재접속한 참가자(면접방 유예 재접속, `4009 REPLACED` 교체 포함)에게 현재 공간 참가자들의 마지막 아바타 상태를 스냅샷(`space.state`)으로 전달한다.
- 좌표 범위·허용 자세 검증과 참가자별 전송 빈도 제한으로 비정상 값과 과도한 전송을 막는다.

**비목표**

- 3D 충돌(`walkGrid`) 검증과 좌석 배정. 클라이언트가 로컬에서 처리한다.
- 감정 표현·제스처 (`LOB-03`).
- 착석에 따른 면접 진행 단계 전이(`interview.*`). 면접 진행 설계에서 정한다.
- 위치 상태 저장과 서버 간 공유. 서버가 재시작하면 상태가 사라진다.

## 서버별 역할

- core (Kotlin): 관여하지 않는다.
- realtime (Go): `space.*` 메시지 파싱·검증, 참가자별 전송 빈도 제한, 방 안 아바타 마지막 상태 보관, `space.state` 단건 전송과 `space.moved` 브로드캐스트.

## 흐름

### 입장·재접속과 스냅샷

1. 참가자가 `room.join`으로 면접방에 들어가면, 실시간 서버는 `room.joined`와 `room.participants`를 보낸 뒤 `space.state`를 그 참가자에게 단건 전송한다.
2. `space.state`의 `avatars`에는 현재 방에 있고 위치를 한 번 이상 보고한 참가자만 담는다. 보고된 참가자가 없으면 빈 배열(`[]`)을 보낸다.
3. `avatars`는 `participantId` 오름차순으로 정렬한다.
4. 5분 유예 안에 재접속하거나 같은 계정의 새 연결이 이전 연결을 대신(`4009 REPLACED`)해도 같은 방식으로 `space.state`를 보낸다. 유예 중에는 본인의 마지막 위치도 유지되므로 스냅샷에 함께 담긴다.

### 이동과 자세 변경

```mermaid
sequenceDiagram
    participant A as 브라우저 A
    participant R as 실시간 서버
    participant B as 브라우저 B
    A->>R: space.move (x, z, yawRad, pose)
    Note over R: 파싱·유효성 검증 및 토큰 버킷 확인
    R-->>B: space.moved (participantId, x, z, yawRad, pose)
```

1. 클라이언트가 `space.move`를 보내면 형식, 좌표 범위, 허용 `pose`를 검증한다. 잘못된 메시지면 보낸 참가자에게 `space.error`를 단건 전송한다.
2. `room.joined`를 받기 전에 보낸 `space.*` 메시지는 면접방이 `room.error`(`not-joined`)로 거절한다([면접방 설계](room.md) "입장").
3. 참가자마다 초당 20토큰, 최대 burst 5의 토큰 버킷으로 전송 빈도를 제한한다(초기값). 토큰이 부족하면 `pose` 변경을 포함해 `space.error`를 보내지 않고 조용히 버린다.
4. 검증과 빈도 제한을 통과하면 해당 참가자의 마지막 상태를 갱신하고, 보낸 참가자를 제외한 방의 다른 연결된 참가자에게 `space.moved`를 보낸다.

### 끊김과 퇴장

- WebSocket이 끊겨 유예(`RECONNECTING`)에 들어가도 아바타 위치 상태는 유지한다. 유예 중에 그 참가자에게 보낼 `space.moved`는 면접방이 버린다.
- `room.leave`, 5분 유예 만료, 노쇼 내보내기, 출석 기록 실패로 퇴장하거나, `FINISHED`·`CANCELED`에서 연결이 끊겨 바로 퇴장하면 해당 참가자의 위치 상태와 전송 빈도 제한 상태를 제거한다. 별도의 퇴장 메시지는 보내지 않으며, 클라이언트는 `room.participants` 목록 변경으로 퇴장을 판단한다.

### 면접방과의 경계

공간 동기화는 면접방이 확인한 참가자 ID로만 참가자를 구분한다. 메시지를 보낸 사람은 payload가 아니라 메시지가 들어온 연결로 정한다([면접방 설계](room.md) "방 안 기능과의 경계").

| 보내는 쪽 → 받는 쪽 | 내용 |
| --- | --- |
| 면접방 → 공간 동기화 | 입장·재접속(`room.join`), 퇴장(`room.leave`, 유예 만료, 노쇼 내보내기, 기록 실패), 들어온 `space.*` 메시지 |
| 공간 동기화 → 면접방 | 참가자 한 명에게 보낼 `space.*` 메시지 |

## API

**WebSocket** (브라우저 ↔ realtime)

- 공통 메시지 봉투(`type`, `payload`), 대소문자 구분, 같은 필드 이름 중복 거부, 잘못된 UTF-8 거부, `payload` 생략·`null` 처리, 객체가 아닌 `payload` 거부, 모르는 필드 무시, 에러 형식은 [면접방 설계](room.md) "API"와 [ADR-0018](../adr/0018-voice-signaling.md)을 따른다.
- 숫자 필드는 비유한 값(`NaN`, `Infinity`)과 `float64` 범위를 넘는 수(`1e500` 등)를 허용하지 않는다(`encoding/json/v2` 기본 동작).

| 타입 | 방향 | payload | 용도 |
| --- | --- | --- | --- |
| `space.move` | 클라이언트 → 서버 | `x`, `z`, `yawRad`, `pose` | 내 아바타의 위치·방향·자세를 보고한다 |
| `space.moved` | 서버 → 클라이언트 | `participantId`, `x`, `z`, `yawRad`, `pose` | 보낸 참가자를 제외한 방의 다른 참가자에게 변경을 전달한다 |
| `space.state` | 서버 → 클라이언트 | `avatars` | 입장·재접속 시 방 참가자들의 마지막 아바타 상태 스냅샷 |
| `space.error` | 서버 → 클라이언트 | `reason`, `message`, `metadata` | 처리하지 못한 메시지. `reason`은 `INVALID_MESSAGE` |

| 필드 | 타입 | 설명 |
| --- | --- | --- |
| `x`, `z` | number | 아바타 평면 좌표. 필수다. 허용 범위는 `[-100, 100]`(초기값) |
| `yawRad` | number | 아바타가 바라보는 방향(단위: 라디안 `rad`). 필수다. 허용 범위는 `[-2π, 2π]`(초기값). 클라이언트는 `[-π, π]` 또는 `[0, 2π)`로 정규화해 보낸다 |
| `pose` | string | 아바타 자세. 필수다. 허용 값은 `STAND`, `SIT`. 향후 값이 추가될 수 있으므로 클라이언트는 모르는 값을 안전하게 처리한다 |
| `participantId` | string | 방 참가자 ID |
| `avatars` | array | 참가자마다 `participantId`, `x`, `z`, `yawRad`, `pose` |

`space.error`의 `INVALID_MESSAGE`는 아래 경우에 보낸다. `metadata`에는 `cause`와 `field`가 있다. 봉투 단계의 오류(JSON 형식 오류, 잘못된 UTF-8, 같은 필드 이름 중복, 객체가 아닌 `payload`)는 봉투를 먼저 파싱하는 면접방이 `room.error`로, 로비가 `lobby.error`로 답하므로 `space.error`로는 나가지 않는다.

| 경우 | `cause` | `field` |
| --- | --- | --- |
| `space.` 뒤의 타입을 모름. 클라이언트가 서버 → 클라이언트 전용 타입(`space.moved`, `space.state`, `space.error`)을 보낸 경우도 포함한다 | `unknown-type` | `/type` |
| 필드 타입 오류(문자열 `"NaN"`/`"Infinity"`, `float64` 오버플로 포함) | `wrong-field-type` | 그 필드 |
| 필수 필드 누락(`x`, `z`, `yawRad` 누락, `pose` 누락·빈 문자열). 필드 이름의 대소문자가 다르면 누락으로 본다 | `missing-field` | `/payload/x`, `/payload/z`, `/payload/yawRad`, `/payload/pose` |
| 좌표 범위 초과(`x`, `z`, `yawRad`) 또는 허용되지 않은 `pose` | `invalid-field-value` | 그 필드 |

`message`는 `cause`마다 고정된 문구에 `"fix the message and send it again"`을 붙인다.

## 관련 결정

- [ADR-0018: 음성 시그널링은 서버만 offer를 만들고 W3C 이름과 AIP-193 에러 형식을 쓴다](../adr/0018-voice-signaling.md)
- [ADR-0020: 면접방 입장은 연결 뒤 메시지로 하고, 참가자 목록은 바뀔 때마다 전체를 보낸다](../adr/0020-room-join-by-message-and-send-whole-list.md)
- [ADR-0058: 로비는 전용 /ws/lobby 엔드포인트에서 업그레이드 직후 자동 입장하고 10명 채널에 빈자리 최소 우선으로 배정한다](../adr/0058-lobby-endpoint-and-channel-sync.md)
