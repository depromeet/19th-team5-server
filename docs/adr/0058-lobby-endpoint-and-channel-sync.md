# 로비는 전용 /ws/lobby 엔드포인트에서 업그레이드 직후 자동 입장하고 10명 채널에 빈자리 최소 우선으로 배정한다

승인 | 2026-12-20 | 관련 RFC: [rfc/0003-lobby-realtime-chat-and-notifications.md](../rfc/0003-lobby-realtime-chat-and-notifications.md)

## 상황

3D 로비 아바타 동기화(`LOB-01` ~ `LOB-04`)를 기존 실시간 서버(`services/realtime`)에 추가하면서 네 가지를 정해야 했다.

1. 기존 면접방 엔드포인트(`/ws`)와 합칠지 전용 엔드포인트(`/ws/lobby`)로 나눌지, 그리고 별도 `lobby.join` 메시지를 둘지.
2. 정원 10명 채널(`LOB-02`)을 어떤 기준으로 자동 배정하고 중복 접속(`4009 REPLACED`)을 어떻게 처리할지.
3. 로비 공간 동기화와 `LobbyService` gRPC 계약을 기존 패키지·AIP 규칙과 어떻게 맞출지.
4. `AUTH-06`·`AUTH-07`·`MEM-13` 자동 로그아웃 시 이미 열려 있는 로비 WebSocket을 어떻게 다룰지.

## 결정

1. **전용 `/ws/lobby` 엔드포인트와 업그레이드 직후 자동 입장**: 로비는 `GET /ws/lobby?ticket=...`로 분리하고, 업그레이드 직후 별도 `lobby.join` 메시지 없이 서버가 즉시 `LobbyService.GetMember`를 호출해 입장시킨다(실패 시 `4003`/`1013` 종료).
2. **빈자리가 가장 적은 채널 우선 채우기 및 중복 접속 제자리 교체**: 10명 미만인 채널 중 현재 인원이 가장 많은 채널에 배정한다(동률 시 채널 ID 오름차순). 같은 계정 중복 접속 시 기존 연결을 `4009 REPLACED`로 닫고 기존 채널 안에서 `participantId`를 유지해 제자리 교체한다.
3. **패키지 경계와 `LobbyService` 계약**: `internal/lobby`는 `internal/room`·`internal/space`·`internal/ticket`·`internal/lobbypb`를 import하지 않고 자신의 인터페이스로 주입받는다. `proto/depromeet/lobby/v1/lobby.proto`의 `ChatMessage` 입력 참조 필드는 `interview.proto`·WebSocket 페이로드와의 일관성을 위해 원시 ID(`member_id`, `reply_target_message_id`)를 쓰고 AIP-140에 맞춰 전치사 없는 필드명을 사용한다.
4. **자동 로그아웃 시 기존 로비 WS 처리**: 기존 [인증/인가 설계](../design/auth.md) 원칙을 유지해 액세스 토큰·티켓 재발급 차단과 채팅 전송 시 탈퇴 차단(`4003`)으로 처리하고, core → realtime 강제 종료 푸시는 두지 않는다.

## 이유

- `/ws`에 합치면 봉투 파싱 오류에서 로비 클라이언트가 `room.error`를 받는 계약 모순이 생기고, 면접방(`room.join`의 `interviewId`)과 달리 로비는 고를 대상이 없으므로 업그레이드 직후 자동 입장이 1 RTT와 `not-joined`·`already-joined` 분기를 없앤다. Caddy가 이미 `/ws*`를 realtime으로 전달하므로 인프라 변경도 없다.
- 균등 분산 대신 빈자리가 가장 적은 채널을 우선 채우면 소수 인원이 한 공간에 모여 3D 로비 활기가 유지되고 빈 채널·`space.Room` 수가 최소화된다. 10명 정원이라 최악에도 `space.moved` fan-out은 9명뿐이다.
- 중복 접속 시 퇴장 후 재배정하면 같은 채널로 다시 배정되는 흔한 경우에 `lobby.participants`가 2회 연속(퇴장→재입장) 깜빡이고 1인 채널이 삭제·재생성된다. 제자리 교체는 `room.md`·`space.md`의 `4009 REPLACED` 의미와도 일치한다.
- `ChatMessage`의 `member_id`·`reply_target_message_id`는 `interview.proto` 및 WebSocket `replyToMessageId`와 같은 원시 ID를 써 양쪽 접두사 파싱을 없애고 `.proto`에 `aip.dev/not-precedent` 근거를 남겼다. 전치사 `"to"`를 뺀 `reply_target_message_id`·`reply_target`은 AIP-140과 에러 코드 `reply-target-not-found`에 모두 맞는다.
- core → realtime 강제 종료 경로를 두면 [ADR-0009](0009-auth-grpc-shared-token.md)의 단방향 gRPC 원칙이 깨진다.

## 결과

- 얻는 것: 로비와 면접방의 오류·수명 주기가 완전히 분리되고, `internal/space`를 수정 없이 재사용하며, 단방향 gRPC 원칙과 기존 `4009 REPLACED`·`lobby.participants` 계약을 일관되게 유지한다.
- 감수하는 것: `internal/lobby/server.go`가 `internal/room/server.go`와 유사한 WebSocket 전송 래퍼를 독립 유지하며, 비밀번호 변경·탈퇴 직후 채팅을 보내지 않고 관전만 하는 로비 연결은 클라이언트가 닫기 전까지 유지된다.
