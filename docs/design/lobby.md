# 3D 로비 설계

담당: happyhun | 최종 갱신: 2026-12-31

## 개요

로그인 회원이 3D 로비(`/ws/lobby`)에 접속하면 최대 10명 단위 채널에 자동 배정해 같은 채널 접속자 간 아바타 위치·방향·자세(`space.*`)를 동기화하고, 전체 로비 실시간 접속자 수(`lobby.presence`)와 전체 통합 월드 채팅(`chat.*`)을 제공한다. 로비 연결과 채널 상태는 메모리에만 두고 서버가 재시작하면 사라지며, 월드 채팅 이력·회원 프로필의 단일 진실 원천은 core에 둔다(금칙어 차단은 FE/BE 사전 불일치를 막기 위해 FE 단일 담당, [ADR-0060](../adr/0060-lobby-profanity-filter-on-frontend.md)).

## 목표와 비목표

**목표**

- 로그인 회원을 최대 10명 정원 채널에 자동 배정하고(빈 채널이 없으면 생성, 마지막 퇴장 시 제거), 같은 채널 참가자 목록(`lobby.participants`)과 아바타 상태(`space.*`)를 실시간 동기화한다 (`LOB-02`, `LOB-03`).
- 같은 계정이 중복 접속하면 기존 로비 연결을 `4009 REPLACED`로 닫고 기존 채널 안에서 제자리 교체해 1자리만 점유한다 (`LOB-02`).
- 전체 로비에 접속 중인 로그인 회원 수(`lobby.presence`)를 입장 즉시 전달하고, 변동 시 1초 디바운스로 전체 로비에 브로드캐스트한다 (`LOB-04`).
- 전체 통합 월드 채팅(`chat.*`)의 전송 빈도 제한과 빠른 입력 검증을 realtime에서 수행하고, 글자 수(`COM-02`)·답장 원본 조회·DB 저장은 core(`LobbyService.CreateChatMessage`)에 위임한다 (`LOB-04` ~ `LOB-07`).

**비목표**

- 비회원 둘러보기 서버 연동 (`LOB-01`). 비회원은 WebSocket을 열지 않고 클라이언트 로컬 단독 모드로 둘러본다.
- 수동 채널 이동 (`LOB-02`), 5분 재접속 유예(끊기면 즉시 퇴장), 로비 감정 표현·제스처 (`LOB-03`).
- 실시간 인앱 알림 전달 (`NTF-01`, `NTF-02`). 로비 밖 로그인 페이지에서도 수신해야 하므로 core SSE로 분리한다([RFC-0003](../rfc/0003-lobby-realtime-chat-and-notifications.md)).
- 다중 realtime 인스턴스 간 채널·채팅 공유. v1은 단일 인스턴스 전제다.

## 서버별 역할

- **core (Kotlin)**: `LobbyService` gRPC 서버(`GetMember`, `CreateChatMessage`), 월드 채팅 DB 저장(`lobby_chat_message`)·최근 50건 조회 REST API(`GET /api/v1/lobby/chat-messages`)·30일 보관 만료 배치(`LobbyChatCleanupScheduler`)·회원 탈퇴 시 발신자 익명화(`"탈퇴한 사용자"`, `member` 조인, `MEM-13`).
- **realtime (Go)**: `/ws/lobby` WebSocket 연결·티켓 검증, 업그레이드 직후 `GetMember` 자동 입장, 10명 채널 자동 배정, `lobby.*` 메시지 처리 및 `lobby.presence` 1초 디바운스 브로드캐스트, 채널별 `space.*` 연동, 월드 채팅 초당 1회 제한·빠른 검증·전체 로비 브로드캐스트.

## 흐름

### 연결과 자동 입장

```mermaid
sequenceDiagram
    participant C as 브라우저 (로그인 회원)
    participant R as realtime (/ws/lobby)
    participant S as core (LobbyService)

    C->>R: GET /ws/lobby?ticket=티켓
    Note over R: GET 검사 → 일회용 티켓 검증 → WS 업그레이드
    R->>S: GetMember("members/{member}")
    alt 온보딩 전 / 탈퇴 / 미존재 / 잘못된 형식
        S-->>R: FAILED_PRECONDITION / NOT_FOUND / INVALID_ARGUMENT
        R-->>C: WebSocket Close 4003 FORBIDDEN
    else 일시 장애 / 계약 위반
        S-->>R: UNAVAILABLE 등 / 응답 유효성 위반
        R-->>C: WebSocket Close 1013 Try Again Later
    else 성공
        S-->>R: Member (닉네임, 아바타, 경력 구분, 참여 횟수)
        R-->>C: lobby.joined { participantId }
        R-->>C: lobby.participants { participants } (채널 전체)
        R-->>C: space.state { avatars }
        R-->>C: lobby.presence { onlineCount }
    end
```

- `GET` 외 메서드는 티켓 소모 전에 `Allow: GET` 헤더와 함께 `405 Method Not Allowed`로 거절한다.
- 티켓이 없거나 검증에 실패하면 업그레이드 전 `401 Unauthorized`로 거절한다.
- 업그레이드 직후 `lobby.join` 메시지 없이 서버가 자동으로 `GetMember`를 호출해 입장 처리한다([ADR-0058](../adr/0058-lobby-endpoint-and-channel-sync.md)).
- WebSocket 공통 규칙(10초 ping/pong, 최대 프레임 32,768B 초과 시 `1009`)은 [면접방 설계](room.md)와 같다.

### 채널 배정 · 중복 접속 · 퇴장

- **채널 자동 배정**: 정원은 채널당 10명(`LOB-02`). 10명 미만인 채널 중 현재 인원이 가장 많은 채널에 배정하고(동률 시 채널 ID 오름차순), 모든 채널이 가득 찼으면 새 채널을 만든다. 마지막 접속자가 나가면 채널을 제거한다.
- **중복 접속 (`4009 REPLACED`)**: 같은 계정이 `/ws/lobby`에 새로 접속하면 기존 연결을 `4009 REPLACED`로 닫고, 기존 채널 안에서 같은 `participantId`와 입장 순번을 유지한 채 최신 `GetMember` 프로필과 새 연결로 제자리 교체한다. 새 연결에는 `lobby.joined`·`lobby.participants`·`space.state`·`lobby.presence`를 보내고, 같은 채널에는 갱신된 `lobby.participants`를 1회 브로드캐스트한다. 교체된 이전 연결의 뒤늦은 종료 이벤트는 무시한다.
- **즉시 퇴장**: 면접방과 달리 5분 재접속 유예를 두지 않는다. `lobby.leave`를 받으면 즉시 채널·공간 동기화에서 제거하고 남은 참가자에게 `lobby.participants`를 브로드캐스트한 뒤 `1000`으로 연결을 닫는다. 네트워크 끊김 시에도 즉시 퇴장 처리한다.
- **접속자 수 (`lobby.presence`)**: 입장한 본인에게는 즉시 현재 `onlineCount`를 단건 전송한다. 전체 인원 수가 변하면 1초 디바운스 타이머로 묶어 전체 로비에 브로드캐스트한다. 혼자 입장했을 때는 단건으로 이미 받았으므로 브로드캐스트하지 않는다. 그사이 수가 원래대로 돌아와도 보낸다. 중간에 입장한 사람은 다른 수를 받았기 때문이다.
- **서버 종료 (`Shutdown`)**: 진행 중인 `GetMember`·`CreateChatMessage` 호출을 즉시 취소하고 모든 활성 연결에 `1001 Going Away`를 보낸 뒤 종료를 기다리며 `presence` 타이머를 정지한다.

### 전체 통합 월드 채팅 (`LOB-04` ~ `LOB-07`, `COM-02`, `MEM-13`)

```mermaid
sequenceDiagram
    participant C as 브라우저 (발신자)
    participant R as realtime (/ws/lobby)
    participant S as core (LobbyService)
    participant A as 전체 로비 접속자

    C->>R: chat.send { text, replyTargetMessageId? }
    Note over R: 빠른 검증(공백만·제어 문자·2,000 코드 포인트·ID 형식) → 초당 1회 제한
    R->>S: CreateChatMessage (request_id UUID)
    alt 입력 오류 / 답장 원본 없음 / 일시 장애
        S-->>R: INVALID_ARGUMENT / NOT_FOUND / UNAVAILABLE
        R-->>C: chat.error (단건)
    else 접속 중 탈퇴
        S-->>R: PERMISSION_DENIED
        R-->>C: 즉시 퇴장 + WebSocket Close 4003 FORBIDDEN
    else 성공
        S-->>R: ChatMessage (message_id, sender_nickname, sender_avatar_id, text, create_time, reply_target?)
        R-->>A: chat.message (전체 로비 브로드캐스트)
    end
```

- **검증 책임 분담 ([ADR-0059](../adr/0059-lobby-world-chat-validation-and-broadcast.md), [ADR-0060](../adr/0060-lobby-profanity-filter-on-frontend.md))**:
  - realtime은 gRPC 호출 전 빠른 차단만 수행한다 — 빈 문자열(`missing-field`), 공백만·제어 문자(`unicode.IsControl`, `\n`·`\r`·`\t` 포함)·2,000 코드 포인트 초과(core `VisibleText` 상한 `200 × 10`과 일치), 선택 필드 `replyTargetMessageId` 양의 정수 1~19자리 형식(`^[1-9][0-9]{0,18}$`), 참가자당 1초당 1회 토큰 버킷 제한(중복 접속 `4009` 제자리 교체 시에도 기존 제한기 인계).
  - core(`LobbyService.CreateChatMessage`)는 확장 자소 클러스터 1~200자(`COM-02`, `VisibleText`), 답장 원본 조회(미존재·30일 만료·운영자 삭제 시 `NOT_FOUND`), 탈퇴·온보딩 전 발신자 차단(`PERMISSION_DENIED`), `request_id` 멱등 DB 저장을 수행한다.
  - 금칙어 차단은 FE/BE 사전 불일치를 막기 위해 FE에서 단일 처리한다([ADR-0060](../adr/0060-lobby-profanity-filter-on-frontend.md)).
- **저장·익명화·만료 (`lobby_chat_message`, `V22`)**:
  - `sender_nickname`을 중복 저장하지 않고 `sender_member_id` FK로 `member`를 조인한다. 탈퇴 회원(`status = WITHDRAWN` 또는 `nickname IS NULL`)은 별도 갱신 없이 모든 채팅 이력과 답장 원본에서 즉시 `"탈퇴한 사용자"`로 반환된다(`MEM-13`, `LOB-07`).
  - 발신자 아바타(`LOB-05`)도 저장하지 않고 같은 조인으로 `member.avatar_id`를 읽는다. 이력에서는 지금 아바타가 나오고, 탈퇴 회원은 `null`이다([ADR-0069](../adr/0069-lobby-embed-sender-avatar-in-chat-message.md)).
  - `reply_target_message_id`는 `ON DELETE SET NULL`로 두며, 최근 50건 조회(`GET /api/v1/lobby/chat-messages`)에서는 주 메시지와 답장 원본 `LEFT JOIN` 모두에 `created_at >= now - 30일` 조건을 걸어 1시간 주기 삭제 배치(`LobbyChatCleanupScheduler`) 실행 전에도 만료된 원본이 노출되지 않게 한다(`LOB-06`).
  - 운영자가 삭제한 메시지(`OPS-06`)는 행을 남기고 `deleted_at`을 채운다. 최근 50건 조회에서 빼고, 삭제된 원본을 인용한 답장은 본문을 `"삭제된 메시지"`로 바꿔 준다(`LOB-07`). 행을 바로 지우면 원본 참조가 `NULL`이 돼 이렇게 표시할 수 없다. 접속 중인 회원에게는 알리지 않는다([관리자 설계](admin.md)).
- **비동기 호출과 전체 브로드캐스트**: `CreateChatMessage`는 read loop를 막지 않도록 고루틴에서 연결 취소를 끊은 5초 타임아웃 컨텍스트로 호출한다. 저장에 성공하면 발신자가 그사이 퇴장·교체되었더라도 현재 접속 중인 전체 로비에 `chat.message`를 브로드캐스트한다. `mine`은 발신자와 회원 ID가 같은 연결에만 `true`다([ADR-0071](../adr/0071-lobby-mark-own-chat-message-with-mine.md)). 실패(`chat.error` 또는 `4003` 탈퇴 종료)는 발신 세션이 아직 활성일 때만 적용한다.

### 공간 동기화와의 경계

같은 채널 접속자 간 아바타 위치·방향·자세 동기화는 [아바타 공간 동기화 설계](space.md)의 `space.move`, `space.moved`, `space.state`, `space.error` 계약을 그대로 재사용한다.

| 보내는 쪽 → 받는 쪽 | 내용 |
| --- | --- |
| 로비 → 공간 동기화 | 입장·제자리 교체(`Join`), 퇴장(`Leave`), 들어온 `space.*` 메시지(`Receive`) |
| 공간 동기화 → 로비 | 채널 안 참가자 한 명에게 보낼 `space.*` 메시지 |

## API

### WebSocket (`GET /ws/lobby?ticket=티켓`)

- 공통 봉투(`type`, `payload`), 대소문자 구분, 중복 필드 거부, 잘못된 UTF-8 거부, `payload` 생략·`null` 허용, 객체가 아닌 `payload` 거부, 모르는 필드 무시, AIP-193 에러 형식은 [면접방 설계](room.md) 및 [ADR-0018](../adr/0018-voice-signaling.md)을 따른다.

| 타입 | 방향 | payload | 용도 |
| --- | --- | --- | --- |
| `lobby.leave` | 클라이언트 → 서버 | 없음 | 로비 퇴장 (`1000` 종료) |
| `lobby.joined` | 서버 → 클라이언트 | `participantId` | 입장 완료 및 내 로비 참가자 ID |
| `lobby.participants` | 서버 → 클라이언트 | `participants` | 같은 채널 참가자 전체 목록(입장 순 정렬, 입·퇴장·교체 시 브로드캐스트) |
| `lobby.presence` | 서버 → 클라이언트 | `onlineCount` | 전체 로비 접속 로그인 회원 수(`LOB-04`) |
| `lobby.error` | 서버 → 클라이언트 | `reason`, `message`, `metadata` | 봉투 오류 및 처리하지 못한 `lobby.*` 메시지 |
| `chat.send` | 클라이언트 → 서버 | `text`, `replyTargetMessageId`? | 전체 통합 월드 채팅 전송 (`LOB-04` ~ `LOB-07`) |
| `chat.message` | 서버 → 클라이언트 | `messageId`, `senderNickname`, `senderAvatar`, `text`, `createTime`, `replyTarget`?, `mine` | 전체 로비 브로드캐스트 (`createTime`은 RFC 3339 UTC 밀리초 3자리 고정) |
| `chat.error` | 서버 → 클라이언트 | `reason`, `message`, `metadata` | 월드 채팅 입력·빈도·답장·장애 단건 오류 |

`participants` 항목 필드(`MEM-07`):

| 필드 | 타입 | 설명 |
| --- | --- | --- |
| `participantId` | string | 로비 참가자 ID (`p1`, `p2`, ...) |
| `nickname` | string | 회원 닉네임 |
| `avatar` | string | 회원 아바타 번호 10진 문자열(`"1"`, `"2"`). 로비에서는 `member.avatar_id` 그대로 사용 |
| `careerLevel` | string (선택) | `UNDER_1Y`, `Y1_TO_3`, `OVER_3Y`. 미입력 시 키 생략 |
| `intervieweeCount` | int | 끝난 출석 면접의 면접자 참여 횟수(0 이상) |
| `interviewerCount` | int | 끝난 출석 면접의 면접관 참여 횟수(0 이상) |

`lobby.error` (`reason: "INVALID_MESSAGE"`, `metadata: { cause, field }`):

| 경우 | `cause` | `field` |
| --- | --- | --- |
| JSON 형식 오류, 잘못된 UTF-8 | `invalid-json` | 빈 문자열 |
| 중복 필드 이름 | `duplicate-field` | 빈 문자열 |
| 객체가 아닌 `payload` | `payload-not-object` | `/payload` |
| `type` 필드 타입 오류 | `wrong-field-type` | `/type` |
| 알 수 없는 메시지 타입 | `unknown-type` | `/type` |

`chat.error` (AIP-193, `field`는 `INVALID_MESSAGE`일 때만 포함):

| `reason` | `cause` | `field` | 언제 |
| --- | --- | --- | --- |
| `INVALID_MESSAGE` | `unknown-type` | `/type` | 처리하지 않는 `chat.*` 타입 |
| `INVALID_MESSAGE` | `wrong-field-type` | `/payload`, `/payload/...` | 필드 타입 오류 |
| `INVALID_MESSAGE` | `missing-field` | `/payload/text` | `text` 누락 또는 빈 문자열 |
| `INVALID_MESSAGE` | `invalid-field-value` | `/payload/text`, `/payload/replyTargetMessageId` | 공백만·제어 문자·글자 수 초과·잘못된 답장 대상 ID |
| `RESOURCE_EXHAUSTED` | `rate-limited` | (없음) | 1초당 1회 전송 빈도 초과 |
| `FAILED_PRECONDITION` | `reply-target-not-found` | (없음) | 답장 원본 미존재, 운영자 삭제 또는 30일 보관 만료 |
| `UNAVAILABLE` | `core-unavailable` | (없음) | core `CreateChatMessage` 일시 장애·타임아웃·응답 계약 위반 |

### REST API (`GET /api/v1/lobby/chat-messages`)

- 로그인 회원(이용 제한 회원 포함, `Permission.LOBBY_CHAT_READ`, `LOB-04`)이 로비 진입 시 최근 30일 이내 메시지 중 최신 최대 50건을 시간 오름차순으로 조회한다. `mine`은 조회한 회원이 발신자인지다. 상세 계약은 [로비 REST API 명세](../api/lobby.md)를 따른다.

### 공지 (`LOB-09`)

로비 하단 공지 배너와 월드 채팅 패널의 「공지」 탭이 쓰는 REST API다. 실시간 푸시는 없고 화면이 진입·탭 열 때 조회한다. 상세 계약은 [공지 API 명세](../api/notice.md), 운영자 API는 [운영자 API](../api/admin.md)를 따른다.

- **저장**: core `notice` 테이블(`V23`). `title`, `content`, `pinned`, `created_at`, `updated_at`. 자동 만료는 없고(`LOB-09`) 삭제는 행을 지운다.
- **배너 선택**: `ORDER BY pinned DESC, created_at DESC, id DESC LIMIT 1`. 고정된 공지가 있으면 그중 최신 1건, 없으면 전체 중 최신 1건, 공지가 하나도 없으면 `notice: null`이다. 고정은 여러 건 허용하므로 "고정된 최신 1건"은 고정 공지 사이의 `created_at`(같으면 `id`) 비교다. 고정한 시각은 순서에 쓰지 않는다.
- **목록 순서**: `ORDER BY created_at DESC, id DESC`. 고정 여부와 무관한 최신순이다. 페이지네이션은 없고 `items` 배열로 모두 준다.
- **권한**: 배너 `GET /api/v1/notices/banner`는 `PUBLIC`(비회원 열람, 토큰이 붙어도 읽지 않음). 목록 `GET /api/v1/notices`는 로그인 회원 `notice:list` — 공지 탭이 로그인 회원 전용인 월드 채팅 패널 안에 있어서다(`LOB-01`, `LOB-04`). 등록·수정·삭제·고정은 `ADMIN` `notice:write`.
- **입력 규칙(개발 임시값, 정책에 없음)**: 제목 보이는 글자 1~50자 한 줄, 본문 1~2,000자(줄바꿈 허용), 공백만 불가. 글자 수는 `VisibleText` 기준이다.
- **고정·해제**: 별도 엔드포인트 없이 `PATCH`의 `pinned`로 한다. `PATCH`는 `created_at`을 바꾸지 않아 목록 순서가 유지된다.

### WebSocket Close Code

| 코드 | 언제 | 재연결 |
| --- | --- | --- |
| `1000` | `lobby.leave` 정상 퇴장 | 안 함 |
| `1001` | 서버 종료 | 허용 |
| `1009` | 메시지 32,768B 초과 | 안 함 |
| `1013` | core `GetMember` 일시 장애·계약 위반 | 허용 |
| `4003` | 온보딩 전·탈퇴·미존재·잘못된 회원 ID (입장 또는 채팅 전송 중 탈퇴) | 차단 |
| `4009` | 같은 계정 중복 접속으로 기존 연결 교체 (`REPLACED`) | 차단 |

### gRPC (`proto/depromeet/lobby/v1/lobby.proto`)

- `LobbyService.GetMember`: `members/{member}`로 회원 공개 프로필 조회. 상세 계약과 응답 유효성 규칙은 [core gRPC 설계](core-grpc.md)를 따른다.
- `LobbyService.CreateChatMessage`: 월드 채팅 검증·멱등 저장·답장 원본 조회. 상세 계약과 응답 유효성 규칙은 [core gRPC 설계](core-grpc.md)를 따른다.

## 관련 결정

- [RFC-0003: 로비 아바타 동기화·월드 채팅 도입 및 실시간 알림 경계 분리](../rfc/0003-lobby-realtime-chat-and-notifications.md)
- [ADR-0018: 음성 시그널링은 서버만 offer를 만들고 W3C 이름과 AIP-193 에러 형식을 쓴다](../adr/0018-voice-signaling.md)
- [ADR-0030: 면접방 예약 조회에 gRPC를 쓰고 core 응답을 계약으로 검증한다](../adr/0030-room-get-interview-over-grpc.md)
- [ADR-0058: 로비는 전용 /ws/lobby 엔드포인트에서 업그레이드 직후 자동 입장하고 10명 채널에 빈자리 최소 우선으로 배정한다](../adr/0058-lobby-endpoint-and-channel-sync.md)
- [ADR-0059: 월드 채팅은 realtime에서 빠른 차단과 초당 1회 제한만 맡고 core 저장 뒤 전체 로비에 브로드캐스트한다](../adr/0059-lobby-world-chat-validation-and-broadcast.md)
- [ADR-0060: 월드 채팅 금칙어 차단은 FE에서 단일 처리한다](../adr/0060-lobby-profanity-filter-on-frontend.md)
- [ADR-0069: 월드 채팅 메시지에 발신자 아바타를 넣는다](../adr/0069-lobby-embed-sender-avatar-in-chat-message.md)
- [ADR-0071: 월드 채팅의 본인 메시지를 `mine`으로 알려 준다](../adr/0071-lobby-mark-own-chat-message-with-mine.md)
