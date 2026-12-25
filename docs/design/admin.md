# 관리자 설계

담당: happyhun | 최종 갱신: 2026-12-25

## 개요

운영자가 문의 대응, 장애 대응, 공지, 월드 채팅 정리를 DB를 고치지 않고 처리하는 관리자 페이지다. core의 `/api/v1/admin/**`가 데이터와 규칙을 맡고, 데이터를 바꾼 작업은 감사 로그에 남긴다. 화면은 관리자 서버(`services/admin`)가 그린다. 규칙은 정책 `OPS-01`~`OPS-07`이다. 전체 범위와 화면은 [RFC-0004](../rfc/0004-admin-page.md)에 있다.

## 목표와 비목표

**목표**

- 운영자용 조회와 변경은 회원용 API와 경로를 나눈다. 회원용 응답에 운영자 전용 값이 섞이지 않는다
- 작업과 감사 로그는 함께 커밋되거나 함께 되돌아간다
- 방 취소의 환불과 알림처럼 데이터를 바꾸는 규칙은 회원용 기능과 같은 코드를 쓴다

**비목표**

- 대리 예약, 개별 예약 취소, 수동 이용 제한
- 서류, 답변 녹음, 평가 내용, 사전 질문, 메모 열람 (`OPS-01`)
- 열람 기록. 감사 로그는 바꾼 작업만 남긴다

## 서버별 역할

- core (Kotlin): 관리자 조회·변경 API, 권한 확인, 감사 로그
- admin (Go): 화면, 운영자 세션. core의 REST API만 부르고 DB에는 붙지 않는다 ([ADR-0065](../adr/0065-admin-separate-go-server.md))
- realtime (Go): 바뀌는 것이 없다. 채팅을 삭제해도 접속 중인 회원에게 알리지 않는다 (`OPS-06`)

## 데이터 (Flyway V26)

- `audit_log`: 아래 「감사 로그」
- `interview_room.cancel_reason`: `OPERATOR`, `UNDERSTAFFED`. 취소된 방에만 있다(`ck_interview_room_cancel_reason`). 이미 취소된 방은 취소 시각으로 구분해 채웠다. 같은 값을 담던 `notification.cancel_reason`은 없앴다
- `lobby_chat_message.deleted_at`: 운영자가 삭제한 시각. 행은 30일 만료 때 지운다
- `ticket_transaction.type`: `ADMIN_GRANT`, `ADMIN_REVOKE`를 더했다. 장애 보상은 `ADMIN_GRANT`이고 예약을 함께 적는다

## 흐름

### 공통

1. 컨트롤러가 `AdminAccess.check`로 권한과 탈퇴 여부를 본다. 탈퇴한 운영자의 토큰은 401이다. 작업의 트랜잭션보다 먼저 부른다
2. 서비스가 대상 행을 잠그고 지금 상태를 확인한다. 할 수 없으면 409 `ADMIN_ACTION_CONFLICT`이고 이유는 `detail`에만 적는다
3. 값을 바꾸고 같은 트랜잭션에서 감사 로그를 넣는다

### 면접방

- **상태**: [ADR-0039](../adr/0039-reservation-derive-room-status-from-time.md)의 계산에 `finished_at`을 더한다. 일찍 끝낸 방은 실제 종료 시각부터 `FINISHED`다. 회원용 계산은 그대로다
- **자유방**(`RSV-12`): 만든 날의 목록에 나오고, 끝나거나 취소되지 않았으면 오늘 목록에도 나온다. 시작 조건과 처리는 [예약 설계](reservation.md) 「시연용 자유방」에 있다
- **인원**: 본인이 취소한 예약과 탈퇴 회원을 뺀다. 방 취소로 취소된 예약은 센다
- **중도 이탈**: DB에서는 `NO_SHOW`이고 `dropped_out_at`으로 노쇼와 나눈다
- **장애 보상 상태**: 보상 로그가 있으면 `COMPENSATED`, 남은 참가자가 1명 이상이고 모두 노쇼면 `AVAILABLE`, 자유방과 그 밖은 `NOT_ELIGIBLE`이다. 따로 저장하지 않고 감사 로그로 판정하므로, 바뀐 값이 없는 참가자(경고 0회인 면접관)도 로그를 남긴다
- 목록과 상세는 `REPEATABLE READ`로 읽는다. 방과 예약을 따로 읽는 사이 방이 취소되면 서로 다른 시점이 섞이기 때문이다

### 회원

- 상태, 경고 횟수, 제한 만료 시각은 저장된 값이 아니라 지금 시각으로 계산한 값이다 ([회원 설계](member.md) 「노쇼 경고와 이용 제한」)
- 경고 취소는 지금 경고에서 1을 뺀다. 1회 이하가 되면 `restricted_until`을 비운다 (`OPS-04`)
- 면접권 내역은 ID 역순으로 자르고, `balance`도 ID 순으로 더한다. 저장 시각은 `INSERT` 전에 읽은 값이라 ID 순서와 어긋날 수 있다

### 월드 채팅

- 검색은 보관 기간 안의 메시지만 보고, 삭제한 메시지도 본문까지 준다
- 회원용 이력과 답장이 삭제를 다루는 방법은 [로비 설계](lobby.md) 「월드 채팅」에 있다

### 재전송

면접권 지급·회수와 경고 취소는 두 번 실행하면 두 번 반영되므로 `requestId`(UUID)를 받는다.

1. 대상 회원 행을 잠근 뒤 감사 로그에서 `requestId`를 찾는다
2. 있으면 운영자, 작업, 대상, 사유, 증감을 비교한다. 모두 같으면 바꾸지 않고 204, 하나라도 다르면 409다
3. 다른 회원에게 같은 `requestId`가 동시에 오면 1의 잠금으로 막지 못한다. 로그의 `ON CONFLICT (request_id) DO NOTHING`이 0행이면 409로 되돌린다

나머지 작업은 상태 조건 때문에 두 번 반영되지 않는다. 공지 등록만 예외이고, 두 번 등록되면 목록에서 보고 지운다.

## 감사 로그

`audit_log`에 작업 하나를 한 행으로 넣는다. 장애 보상은 참가자마다 한 행이다 ([ADR-0064](../adr/0064-admin-record-audit-log-in-same-transaction.md)).

| 컬럼 | 내용 |
| --- | --- |
| `admin_id`, `action`, `created_at` | 누가, 무엇을, 언제 |
| `member_id`, `room_id` | 대상. 채팅 삭제의 회원은 작성자다 |
| `notice_id`, `notice_title`, `chat_message_id`, `chat_sent_at` | 공지와 메시지는 행이 지워지므로 외래 키 없이 알아볼 값을 함께 적는다 |
| `reason` | 사유. 대상 회원이 탈퇴하면 지운다 (`MEM-13`) |
| `changes` | `[{ "field", "before", "after" }]`. 바뀐 항목만 |
| `request_id` | 재전송 확인용. 유일하다 |

- 고치거나 지우는 API는 없다 (`OPS-07`)
- `field` 이름은 영구 보관하므로 바꾸지 않는다. 작업별 이름은 [API 명세](../api/admin.md#get-adminaudit-logs--감사-로그)에 있다
- 이메일, 닉네임, 채팅 본문은 넣지 않는다. 화면의 닉네임은 조회할 때 회원 행에서 읽어, 탈퇴하면 `"탈퇴한 사용자"`가 된다
- 바뀐 값이 없는 공지 수정은 남기지 않는다
- 방 취소와 공지 삭제의 사유는 대상 회원이 없어 탈퇴해도 남는다. 장애 보상의 사유는 참가자마다 저장하므로 한 명이 탈퇴해도 다른 참가자의 행에 남는다. 세 작업의 입력 화면에서 이름과 연락처를 적지 말라고 안내한다

## 잠금

[ADR-0036](../adr/0036-reservation-lock-member-then-room.md)의 "회원 → 방" 순서를 지킨다.

| 작업 | 잠금 |
| --- | --- |
| 면접권 지급·회수, 경고 취소, 제한 해제 | 대상 회원 행 `FOR NO KEY UPDATE` |
| 장애 보상 | 참가자 회원 행을 ID 순으로 `FOR NO KEY UPDATE`, 그다음 방 행 `FOR UPDATE` |
| 방 취소, 자유방 시작 | 방 행 `FOR UPDATE` |
| 공지 수정·삭제 | 공지 행 `FOR UPDATE` |
| 채팅 삭제 | 작성자 회원 행 `FOR SHARE`, 그다음 메시지 행. 탈퇴([ADR-0035](../adr/0035-resume-lock-member-row-before-writing-documents.md))가 사유를 지운 직후에 새 사유가 들어가지 않게 한다 |

- 감사 로그 `INSERT`는 외래 키 확인으로 운영자, 대상 회원, 방 행에 `FOR KEY SHARE`를 잡는다. 회원 행을 `FOR UPDATE`로 잠근 트랜잭션(탈퇴, 로그인 등)이 그 뒤에 방이나 예약 행을 기다리지 않아야 교착하지 않는다 ([ADR-0063](../adr/0063-reservation-record-ticket-transactions.md))
- 방 등록은 개설 요청 행을 잠근 채 운영자 회원 행을 기다린다. 운영자가 자기가 낸 요청으로 방을 등록하면서 동시에 탈퇴하면 교착할 수 있고, 한쪽이 롤백된다

## API

| 메서드 | 권한 |
| --- | --- |
| `GET /api/v1/admin/interview-rooms`, `GET …/{roomId}` | `admin-room:read` |
| `POST /api/v1/admin/interview-rooms` | `room:create` |
| `POST /api/v1/admin/interview-rooms/{roomId}/cancel` | `room:cancel` |
| `POST /api/v1/admin/interview-rooms/{roomId}/start` | `room:start` |
| `POST /api/v1/admin/interview-rooms/{roomId}/compensate` | `room:compensate` |
| `POST /api/v1/admin/members/search`, `GET /api/v1/admin/members/{memberId}`, `GET …/reservations`, `GET …/ticket-transactions` | `admin-member:read` |
| `POST /api/v1/admin/members/{memberId}/adjust-tickets` | `ticket:adjust` |
| `POST /api/v1/admin/members/{memberId}/cancel-warning` | `warning:cancel` |
| `POST /api/v1/admin/members/{memberId}/lift-restriction` | `restriction:lift` |
| `POST /api/v1/admin/notices`, `PATCH …/{noticeId}`, `POST …/{noticeId}/delete` | `notice:write` |
| `POST /api/v1/admin/chat-messages/search` | `admin-chat:read` |
| `POST /api/v1/admin/chat-messages/{messageId}/delete` | `chat:delete` |
| `GET /api/v1/admin/audit-logs` | `audit-log:read` |

- 요청과 응답은 [API 명세](../api/admin.md)를 따른다. 조회 응답은 서비스의 조회 모델을 그대로 내보낸다. 모델의 필드 이름이 API 계약이므로 이름을 바꾸면 명세와 관리자 화면도 함께 고친다
- 검색 두 개는 이메일, 닉네임, 채팅 검색어가 접속 기록에 남지 않도록 `POST`로 받는다
- 페이지는 마지막 행의 `(시각, ID)`를 감싼 `pageToken`으로 나눈다. 번호로 나누면 보는 동안 새 행이 쌓일 때 같은 줄이 다음 쪽에 또 나온다
- 조건이 선택인 검색과 누적 합은 `JdbcClient`로 SQL을 쓴다. `JpaTransactionManager`의 트랜잭션에 함께 들어간다
- 이메일과 본문의 부분 일치 검색은 인덱스를 타지 않는다. 회원과 메시지가 많을 때 걸리는 시간은 재지 않았다

## 관리자 서버

운영자 브라우저 → admin(HTML, 폼) → core(REST, 운영자의 액세스 토큰). 화면과 주소는 [RFC-0004](../rfc/0004-admin-page.md) 5-2, 패키지는 [README](../../services/admin/README.md)에 있다.

### 세션과 토큰

- 토큰은 관리자 서버 메모리의 세션에 두고, 브라우저에는 `__Host-admin_session` 쿠키(`HttpOnly`, `Secure`, `SameSite=Lax`)로 랜덤 세션 ID만 준다. 만료는 core가 준 리프레시 쿠키의 `Max-Age`를 따른다
- 로그인한 회원이 `ADMIN`이 아니면 받은 토큰을 바로 로그아웃시키고 세션을 만들지 않는다
- 토큰 재발급 규칙은 [인증 설계](auth.md) 「재발급」에 있다
- core가 403을 주면 역할이 바뀐 것으로 보고 로그아웃한다
- 브라우저가 연결을 끊어도 core 로그아웃은 끝까지 보낸다. 세션을 지운 뒤에는 그 토큰을 폐기할 곳이 없다
- core 호출은 요청마다 10초로 제한한다. 부분 일치 검색에 걸리는 시간을 재지 않아 길게 둔다

### 변경 요청

- 폼을 `POST`로 받고 `http.CrossOriginProtection`으로 다른 출처의 요청을 막는다. 성공하면 303으로 폼이 있던 화면에 돌아간다. 폼 주소에 그 화면의 쿼리를 붙여 검색 조건과 탭을 유지한다
- 실패하면 입력값을 채운 팝업을 연 채로 화면을 다시 그린다. 그 사이 할 수 없게 된 작업이라 팝업이 없으면 이유를 화면 위에 보여 준다. 화면을 다시 읽지 못하면 이유만 담은 오류 화면을 보여 준다. 공지와 채팅은 이유를 화면 위에, 읽기 실패를 목록 자리에 보여 준다. 다시 읽은 결과가 404거나 로그인이 끝났으면 그 화면을 보여 준다
- 응답을 받지 못했거나 core가 5xx를 주면 "처리 결과를 확인하지 못했습니다"라고 알린다. 지급·회수와 경고 취소는 `requestId`를 그대로 채워 두어 다시 눌러도 한 번만 반영된다. 새 `requestId`는 화면을 새로 열 때 만든다

### 화면

- 회원과 채팅의 검색어는 `POST`로 받아 세션에 두고 주소에는 `search=<랜덤 ID>`만 남긴다. 세션마다 최근 10건을 기억하고, 없는 ID면 검색어 없이 연다
- 색, 글꼴, 로고는 MOING 클라이언트의 디자인 토큰과 파일을 쓴다. 보라색은 주요 버튼과 현재 위치에, 빨간색은 노쇼·이용 제한·되돌릴 수 없는 작업에만 쓴다
- 할 수 없는 작업은 버튼을 보이지 않는다. 화면 이름과 메뉴는 명사만 쓰고, 화면이 이미 보여 주는 것을 문장으로 설명하지 않는다
- 면접방 목록은 그날의 방을 모두 받아 상태별 개수를 세고 관리자 서버에서 거른다. 하루에 만드는 방이 9개뿐이라(`RSV-04`) core를 한 번만 부른다
- 자유방 만들기는 제목과 정원만 받는다. 제목을 비우면 "시연 면접"으로 만든다
- 정규방 만들기는 고정 편성 시각(`RSV-04`) 중 예약 마감(`RSV-05`) 전인 것만 받는다. 같은 시각에 방이 있으면 표시만 하고 막지 않는다. 자동 생성은 방이 있는지 보지 않으므로([ADR-0050](../adr/0050-reservation-generate-daily-rooms-with-day-record.md)) 모레 이후에 만든 방은 그날 자동으로 생기는 9개에 더해진다
- 자유방은 시각 대신 `99:99`와 `자유방` 배지로 보여 준다. "면접 시작" 버튼은 시작 전에만 보인다. 면접자나 면접관 예약이 없으면 누를 수 없고, 어느 역할을 기다리는지 안내한다
- 채팅과 감사 로그는 날짜별로 묶어 보여 준다
- 어느 화면에서나 `/` 키로 회원을 찾는다
- 글꼴은 1년 동안 캐시하고, 나머지 정적 파일은 `ETag`로 서버를 다시 켤 때까지 재사용한다
- 목록은 "첫 페이지"와 "다음 페이지"로 넘긴다. core의 `pageToken`으로는 앞 쪽을 만들 수 없다. 이전 쪽은 브라우저의 뒤로 가기로 간다
- 글자 수는 브라우저의 `Intl.Segmenter`로 세어 미리 알리고, 막는 것은 core의 검증이다
- 모든 응답에 CSP를 붙여 다른 사이트의 iframe과 인라인 스크립트를 막는다. `nip.io`는 Public Suffix List에 없어([ADR-0043](../adr/0043-infra-dev-server-compose-behind-caddy.md)) `SameSite`만으로는 다른 `nip.io` 호스트를 막지 못한다

## 관련 결정

- [RFC-0004: 관리자 페이지 도입](../rfc/0004-admin-page.md)
- [RFC-0005: 시연용 자유방 도입](../rfc/0005-reservation-demo-room.md)
- [ADR-0065: 관리자 화면은 별도 Go 서버가 HTML로 그리고 core의 REST API만 부른다](../adr/0065-admin-separate-go-server.md)
- [ADR-0064: 운영자 작업을 감사 로그에 같은 트랜잭션으로 저장한다](../adr/0064-admin-record-audit-log-in-same-transaction.md)
- [ADR-0063: 면접권 증감을 내역으로 저장하고 잔액은 합으로 계산한다](../adr/0063-reservation-record-ticket-transactions.md)
