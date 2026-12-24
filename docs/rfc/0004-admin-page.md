# 관리자 페이지 도입

상태: 승인 | 작성: happyhun | 2026-12-24 | 대상: [design/admin.md](../design/admin.md), [design/reservation.md](../design/reservation.md), [design/lobby.md](../design/lobby.md), [design/member.md](../design/member.md), [design/authz.md](../design/authz.md), [design/auth.md](../design/auth.md), [design/infra.md](../design/infra.md)

## 문제

방 생성, 노쇼 확정, 이용 제한은 자동으로 돌아간다. 자동으로 풀 수 없는 일이 생기면 지금은 개발자가 DB를 직접 고친다.

1. **문의에 답할 수 없다.** 회원의 예약, 면접권, 경고를 보는 API는 본인용뿐이다. 면접권은 예약 행에서 계산하고 내역을 남기지 않아([ADR-0037](../adr/0037-reservation-derive-ticket-balance-from-reservations.md)) "왜 줄었나"에 답하기 어렵다.
2. **장애 피해를 되돌릴 수 없다.** 실시간 서버 장애로 아무도 입장하지 못해도 core는 예약자 전원을 노쇼로 확정한다. 면접권은 돌아오지 않고 경고가 쌓인다. 예약 시각이 지난 방은 취소할 수도 없다(`RSV-11`).
3. **채팅을 지울 수 없다.** 문제가 된 메시지도 30일 동안 남는다(`LOB-06`).
4. **누가 왜 바꿨는지 남지 않는다.** 운영자용 방 취소와 공지 API는 있지만, 작업한 운영자와 사유를 저장하지 않는다.

## 제안

운영자가 문의 대응, 장애 대응, 공지, 채팅 정리를 DB를 고치지 않고 처리하는 관리자 페이지를 만든다. 데이터를 바꾼 작업은 모두 감사 로그에 남긴다.

화면은 이 레포에 Go 서버 `services/admin`을 새로 만들어 그린다. 데이터와 규칙은 core에 두고, 관리자 서버는 core의 REST API만 부른다.

### 1. 범위

메뉴는 5개, 기능은 17개다.

| 메뉴 | 기능 |
| --- | --- |
| (로그인) | `ADM-AUTH-01` 로그인·로그아웃 |
| 면접방 관리 | `ADM-ROOM-01` 목록, `02` 상세, `03` 취소, `04` 장애 보상 |
| 회원 관리 | `ADM-MEM-01` 목록, `02` 상세, `03` 예약 이력·면접권 내역·운영자 작업, `04` 면접권 지급·회수, `05` 노쇼 경고 취소, `07` 이용 제한 해제 |
| 공지사항 관리 | `ADM-NOTI-01` 목록, `02` 등록·수정, `03` 삭제 |
| 월드 채팅 관리 | `ADM-CHAT-01` 조회, `02` 삭제 |
| 감사 로그 | `ADM-LOG-01` 조회 |

`ADM-MEM-06`(수동 이용 제한)은 v1에서 빼고 번호만 비워 둔다.

**v1에 넣지 않는 것**

| 항목 | 이유 |
| --- | --- |
| 대리 예약, 개별 예약 취소 | 정책에 없다. 운영자 취소는 방 단위뿐이다(`RSV-11`) |
| 서류, 답변 녹음, 평가 내용, 사전 질문, 메모 열람 | 정책의 열람 대상에 운영자가 없다(`DOC-05`, `INT-10`, `INT-14`, `QST-01`, `EVL-03`) |
| 프로필 대신 수정, 비밀번호 변경 | 본인 기능이 있다. 닉네임은 본인도 못 바꾸므로(`MEM-03`) 부적절한 닉네임은 v1에서 대응하지 못한다 |
| 신고, 개설 요청 처리 | 정책에서 폐기했거나 제공하지 않는다(`LOB-08`, 2026-12-15 변경 이력) |
| 취소한 방 복구 | 자동 생성이 다시 만들지 않는다([ADR-0050](../adr/0050-reservation-generate-daily-rooms-with-day-record.md)). 개발자가 방 등록 API로 같은 시각에 새로 만든다. 예약은 시작 1시간 전에 닫히므로 그 전에만 의미가 있고, 취소된 예약은 돌아오지 않는다 |
| 지급·회수, 경고 취소, 제한 해제의 회원 알림 | `NTF-02`에 유형이 없다. 문의 답변으로 안내한다 |
| 수동 이용 제한, 채팅 금지 | 쓸 상황이 생기면 넣는다 |
| 특정 날짜 운영 중지, 지표, 추천 질문·FAQ 편집, 서비스 평가(`EVL-04`) 조회 | 나중에 한다 |

운영자 계정은 지금처럼 DB에서 `member.role`을 바꿔 부여한다.

### 2. 정책

승인되면 `policy.md`에 반영한다. 관리자 페이지에 꼭 필요한 규칙만 제안한다.

#### 2-1. 고쳐야 하는 기존 규칙

아래 규칙은 그대로 두면 관리자 페이지와 충돌한다.

| ID | 지금 규칙 | 바꿀 내용 | 왜 |
| --- | --- | --- | --- |
| `MEM-07` | 다른 회원에게는 닉네임, 아바타, 경력 구분, 참여 횟수만 공개 | "운영자는 `OPS-01`에 따라 열람" 예외 추가 | 운영자도 회원 역할의 하나다(`MEM-09`). 예외가 없으면 이메일과 이용 상태를 볼 수 없다 |
| `MEM-11` | 경고 횟수는 본인만 확인 | "본인과 운영자만 확인" | 경고 문의에 답하려면 횟수를 봐야 한다 |
| `MEM-11` | 제한은 7일이 지나야 풀리고, 그때 경고가 0회가 된다 | "운영자가 경고를 취소하거나(`OPS-04`) 제한을 해제할 수 있음(`OPS-05`)" 추가 | 장애나 오판으로 쌓인 경고를 되돌릴 방법이 없다 |
| `MEM-13` | 탈퇴하면 개인정보, 서류, 답변 녹음을 즉시 삭제 | 삭제 대상에 "그 회원을 대상으로 한 운영자 작업 사유" 추가 | 사유는 자유 입력이라 개인정보가 들어갈 수 있다. [ADR-0024](../adr/0024-member-erase-personal-data-on-withdrawal.md)가 개설 요청 사유를 지우는 것과 같은 이유다 |
| `RSV-04` | 공개 시각 전에는 조회와 예약 불가 | "회원은"으로 주어를 한정하고, 운영자는 공개 전에도 조회 가능 | 내일 방을 미리 확인하고 취소해야 한다 |
| `RSV-10` | 본인 예약만 조회 가능 | "운영자는 `OPS-01`에 따라 열람" 예외 추가 | 방 참가자와 회원의 예약 이력을 봐야 한다 |
| `LOB-06` | 최근 메시지 최대 50건 조회, 30일 보관 뒤 삭제 | 조회에서 운영자가 삭제한 메시지를 뺀다. 보관 기간은 그대로 | 지운 메시지가 회원에게 계속 보이면 안 된다 |
| `LOB-07` | 원본을 인용해 답장, 탈퇴한 발신자만 따로 표시 | 삭제된 원본은 "삭제된 메시지"로 표시하고, 삭제된 메시지에는 답장 불가 | 인용문으로 지운 본문이 다시 보인다 |

#### 2-2. 새 규칙

`운영 (OPS)` 절을 새로 만든다. 기능 ID(`ADM-…`)와 헷갈리지 않게 다른 접두어를 쓴다.

| ID | 규칙 | 내용 |
| --- | --- | --- |
| `OPS-01` | 운영자 열람 범위 | 운영자는 공개 전 면접방, 예약과 출석·노쇼·중도 이탈, 평가표 제출 수와 대상 수, 면접권 잔액과 내역, 예약 이력, 경고 횟수, 제한 만료 시각, 회원 상태, 역할, 가입일, 이메일, 보관 중인 월드 채팅(삭제한 메시지 포함)을 볼 수 있다. 서류, 답변 녹음, 평가 내용, 사전 질문, 메모는 볼 수 없다 |
| `OPS-02` | 장애 보상 | 본인이 취소한 예약과 탈퇴 회원을 빼고 참가자 전원이 노쇼인 방에 방마다 한 번 할 수 있다. 면접자에게 면접권 1장을 지급하고, 참가자 모두의 경고를 1회 취소한다(0회면 그대로). 노쇼 기록과 참여 횟수는 바꾸지 않는다 |
| `OPS-03` | 면접권 지급·회수 | 운영자는 회원의 면접권을 지급하거나 회수할 수 있다. 회수로 잔액이 0보다 작아질 수 없다 |
| `OPS-04` | 노쇼 경고 취소 | 운영자는 경고를 1회 줄일 수 있다. 1회 이하가 되면 이용 제한도 풀린다. 예약 기록, 참여 횟수, 면접권은 바꾸지 않는다 |
| `OPS-05` | 이용 제한 해제 | 운영자는 이용 제한을 풀 수 있다. 경고도 0회가 된다 |
| `OPS-06` | 월드 채팅 삭제 | 운영자는 메시지를 삭제할 수 있고 되돌릴 수 없다. 접속 중인 회원에게는 다음 조회부터 보이지 않는다 |
| `OPS-07` | 운영자 작업 기록 | 데이터를 바꾼 운영자 작업은 운영자, 대상, 전후 값과 함께 영구 보관하고 수정·삭제하지 않는다(`MEM-13`의 사유 삭제만 예외). 공지 등록·수정과 방 등록을 뺀 작업은 사유가 필수다. 단, 이미 탈퇴한 회원의 메시지를 삭제할 때는 사유를 받지 않는다. 사유는 회원에게 공개하지 않는다 |

`TKT-02`의 "노쇼 시 환불 없음"은 바꾸지 않는다. 장애 보상은 환불이 아니라 운영자 지급이다.

정책에 넣지 않고 개발 임시값으로 두는 것: 작업 사유 1~200자(공백만 불가, `COM-02`로 셈), 한 번에 지급·회수 1~10장, 목록 50건, 기본 조회 기간(채팅 7일, 감사 로그 30일).

#### 2-3. 일부만 피해를 본 방

장애 보상 조건에 맞지 않으므로 회원 상세에서 한 명씩 보상한다.

| 예약 상태 | 면접자 | 면접관 |
| --- | --- | --- |
| 노쇼, 중도 이탈 | 면접권 1장 지급, 경고 1회 취소 | 경고 1회 취소 |
| 출석 | 면접권 1장 지급 | 없음 |
| 방 취소 | 없음(이미 환불됨) | 없음 |

이용 제한 해제는 장애 전에 받은 경고까지 지우므로 보상에 쓰지 않는다.

### 3. 관리자 API

경로는 모두 `/api/v1` 아래이고, `/admin/` 아래는 `ADMIN`만 부른다. 시각과 에러 형식은 [공통 규칙](../api/README.md)을 따른다.

- **전용 API로 나누는 기준**: 권한, 응답, 규칙 중 하나라도 회원용과 다르면 비슷해 보여도 `/admin/` 아래에 따로 만든다. 회원용 API에 운영자 분기를 넣으면 실수했을 때 회원에게 개인정보가 나간다. 완전히 같으면 기존 API를 부른다(로그인·재발급·로그아웃, `GET /members/me`, 공지 목록).
- **로직은 나누지 않는다.** 방 취소의 환불과 알림처럼 데이터를 바꾸는 규칙은 관리자 API도 같은 서비스 코드를 쓴다.

#### 3-1. 조회

| API | 기능 | 주는 것 |
| --- | --- | --- |
| `GET /admin/interview-rooms?date=&status=` | `ROOM-01` | 방 ID, 제목, 시작·공개 시각, 상태, 취소 사유, 역할별 예약 인원과 정원, 노쇼 인원, 장애 보상 상태. 시각 오름차순 |
| `GET /admin/interview-rooms/{roomId}` | `ROOM-02` | 위 항목, 취소 시각, 장애 보상 시각과 운영자, 참가자 목록(회원 ID, 닉네임, 이메일, 역할, 예약 상태, 출석 시각, 면접관의 평가표 제출 수와 대상 수) |
| `POST /admin/members/search` | `MEM-01` | 본문 `{ query?, status?, pageToken? }`. 회원 ID, 닉네임, 이메일, 역할, 상태, 가입일. 가입일 최신순 |
| `GET /admin/members/{memberId}` | `MEM-02` | 위 항목, 경고 횟수, 제한 만료 시각, 면접권 잔액, 운영자 작업 수 |
| `GET /admin/members/{memberId}/reservations?pageToken=` | `MEM-03` | 면접 시각, 방 ID와 제목, 역할, 상태, 취소 사유. 면접 시각 최신순 |
| `GET /admin/members/{memberId}/ticket-transactions?pageToken=` | `MEM-03` | 시각, 원인, 관련 방, 증감, 잔액. 최신순 |
| `POST /admin/chat-messages/search` | `CHAT-01` | 본문 `{ from, to, author?, text?, deleted?, pageToken? }`. 메시지 ID, 작성 시각, 작성자(회원 ID, 닉네임, 이메일), 본문, 답장 원본, 삭제 여부. 최신순 |
| `GET /admin/audit-logs?from=&to=&adminId=&action=&memberId=&pageToken=` | `LOG-01`, `MEM-03` | 시각, 운영자, 작업 종류, 대상, 사유, 전후 값. 최신순. 회원 상세의 "운영자 작업" 탭은 `memberId`만 넣어 부른다 |

- **공지 목록**(`NOTI-01`)은 새로 만들지 않는다. 기존 `GET /notices`와 `GET /notices/banner`에 필요한 값이 다 있다.
- **검색어는 본문으로 보낸다.** 이메일, 닉네임, 채팅 검색어를 주소에 넣으면 접속 기록에 남는다. 그래서 검색 두 개만 `POST`다.
- **`from`과 `to`**는 한국 날짜 `YYYY-MM-DD`이고 두 날짜를 모두 포함한다. 감사 로그에서 생략하면 그쪽 기간을 제한하지 않는다.
- **방 상태**는 기존 계산([ADR-0039](../adr/0039-reservation-derive-room-status-from-time.md))에 `finished_at`을 더한다. 조기 종료한 방은 실제 종료 시각부터 `FINISHED`다. 회원용 API의 상태 계산은 바꾸지 않는다.
- **예약 인원**은 본인이 취소한 예약과 탈퇴 회원을 뺀다. 방 취소로 취소된 예약은 센다. 기존 `seatCounts`는 취소된 예약을 모두 빼서 취소된 방이 0명으로 나오므로 쓸 수 없다.
- **예약 상태**는 `RESERVED`, `ATTENDED`, `NO_SHOW`, `DROPPED_OUT`, `CANCELED`다. DB에서는 중도 이탈도 `NO_SHOW`라서 `dropped_out_at`으로 나눈다.
- **장애 보상 상태**는 `NOT_ELIGIBLE`, `AVAILABLE`(전원 노쇼), `COMPENSATED`다. 전원 노쇼와 중도 이탈은 다르다. 한 명이라도 중도 이탈이면 `NOT_ELIGIBLE`이다.
- **탈퇴 회원**은 회원 검색과 방 참가자에서 빠지고, 회원 상세는 404다. 채팅 작성자는 `"탈퇴한 사용자"`로, 감사 로그의 운영자와 대상은 회원 ID와 `"탈퇴한 사용자"`로 준다.

#### 3-2. 변경

성공하면 모두 204다(기존 방·공지 등록과 공지 수정은 지금 응답 그대로). 화면은 성공한 뒤 값을 다시 조회한다.

| API | 기능 | 본문 | 거절하는 경우 |
| --- | --- | --- | --- |
| `POST /admin/interview-rooms/{roomId}/cancel` | `ROOM-03` | `reason` | 예약 시각이 지남, 이미 취소됨 |
| `POST /admin/interview-rooms/{roomId}/compensate` | `ROOM-04` | `reason` | 전원 노쇼가 아님, 이미 보상함 |
| `POST /admin/members/{memberId}/adjust-tickets` | `MEM-04` | `requestId`, `type`(`GRANT` `REVOKE`), `count`, `reason` | 회수하면 잔액이 0보다 작아짐 |
| `POST /admin/members/{memberId}/cancel-warning` | `MEM-05` | `requestId`, `reason` | 지금 경고가 0회(제한이 끝나 초기화된 경우 포함) |
| `POST /admin/members/{memberId}/lift-restriction` | `MEM-07` | `reason` | 이용 제한 중이 아님 |
| `POST /admin/notices/{noticeId}/delete` | `NOTI-03` | `reason` | 이미 삭제됨(404) |
| `POST /admin/chat-messages/{messageId}/delete` | `CHAT-02` | `reason`(작성자가 탈퇴했으면 생략) | 이미 삭제됨 |

- **탈퇴한 작성자의 메시지**: `reason`이 와도 저장하지 않는다. 탈퇴한 뒤에 쓴 사유는 `MEM-13`에 따라 지울 시점이 없다. 삭제한 사실과 운영자는 남는다.
- **거절 코드**: 예약 시각이 지난 방은 기존 `RESERVATION_LOCKED`를 쓴다. 나머지 상태 충돌은 새 코드 `ADMIN_ACTION_CONFLICT`(409) 하나로 하고 이유는 `detail`에 적는다. 화면은 어느 경우든 이유를 보여 주고 다시 조회하게 할 뿐이라 코드로 나눌 필요가 없다.
- **같은 요청이 두 번 오는 경우**: 지급·회수와 경고 취소는 두 번 실행하면 두 번 반영된다. 관리자 서버가 입력 폼을 그릴 때 만든 UUID를 `requestId`로 보내고, 이미 처리한 값이면 바꾸지 않고 204를 준다. 같은 `requestId`로 대상이나 내용이 다르면 409다. 실패해서 폼을 다시 그릴 때는 받은 `requestId`를 그대로 쓴다. 새로 만들면 처리된 뒤 응답만 끊긴 요청이 두 번 반영된다. 위 표의 나머지 작업은 상태 조건 때문에 두 번 반영되지 않는다.

#### 3-3. 기존 운영자 API 변경

| API | 바꿀 것 |
| --- | --- |
| `DELETE /admin/interview-rooms/{roomId}` | 없애고 `POST …/cancel`로 바꾼다. 이미 취소된 방은 204에서 409로 바뀐다. 두 번째 운영자의 사유가 조용히 버려지지 않게 하려는 것이다 |
| `DELETE /admin/notices/{noticeId}` | 없애고 `POST …/delete`로 바꾼다 |
| `POST /admin/interview-rooms`, `POST /admin/notices`, `PATCH /admin/notices/{noticeId}` | 요청과 응답은 그대로 두고 감사 로그를 남긴다. 바뀐 값이 없는 공지 수정은 남기지 않는다 |

`DELETE`를 그대로 쓰지 않는 이유는 사유를 보낼 곳이 없어서다. HTTP는 `DELETE` 본문의 의미를 정하지 않았고([RFC 9110 9.3.5](https://www.rfc-editor.org/rfc/rfc9110.html#section-9.3.5)), 주소에 넣으면 사유가 접속 기록에 남는다. 옛 API를 남겨 두면 감사 로그 없이 작업할 수 있어 함께 없앤다.

API 문서의 공통 규칙 두 가지도 관리자 API에서는 달라진다.

- "회원 ID는 어떤 응답에도 나오지 않는다" → 관리자 API는 준다. 닉네임은 중복될 수 있고(`MEM-04`), 감사 로그를 회원 ID로 찾는다.
- "페이지네이션 없음" → 회원, 회원의 예약 이력·면접권 내역, 채팅, 감사 로그는 50건씩 준다. 응답의 `nextPageToken`을 다음 요청의 `pageToken`으로 보내고, 없으면 끝이다. `pageToken`은 클라이언트가 해석하지 않는 값이고, 다음 쪽을 부를 때 다른 조건은 처음과 똑같이 보낸다. 번호 방식은 보는 동안 새 행이 쌓이면 같은 줄이 다음 쪽에 또 나온다.

#### 3-4. 로그인과 권한

- 로그인은 회원과 같은 `POST /auth/login`을 쓴다. 관리자 서버가 `GET /members/me`의 `role`을 보고 `ADMIN`이 아니면 `POST /auth/logout`을 부른 뒤 "운영자 계정이 아닙니다"를 보여 준다. 유지 시간도 같다(`AUTH-08`, 14일).
- 실제 차단은 core가 한다. `/api/v1/admin/**`는 지금도 `ADMIN` 역할만 통과한다.
- DB에서 역할을 내려도 이미 발급한 액세스 토큰은 만료까지 최대 31분 유효하다([인증 설계](../design/auth.md)).
- [권한 표](../design/authz.md)에 `admin-room:read`, `room:compensate`, `admin-member:read`, `ticket:adjust`, `warning:cancel`, `restriction:lift`, `admin-chat:read`, `chat:delete`, `audit-log:read`를 더한다. 모두 `ADMIN`만 허용한다.

### 4. DB

구현하는 PR마다 필요한 부분만 마이그레이션에 넣는다. 아래 SQL은 PostgreSQL 17에 기존 V1~V24를 적용한 뒤 예시 데이터로 실행해, 채운 값과 제약이 의도대로인지 확인했다.

#### 4-1. 방 취소 사유

지금은 취소 사유가 방 행에 없다([ADR-0049](../adr/0049-reservation-cancel-understaffed-rooms-with-scheduler.md)). 알림 행에는 있지만 30일 뒤 지워진다. 방에 사유를 저장하고, 같은 값을 담은 `notification.cancel_reason`은 없앤다.

```sql
ALTER TABLE interview_room ADD COLUMN cancel_reason VARCHAR(20);

UPDATE interview_room
SET cancel_reason = CASE
    WHEN canceled_at < starts_at AND canceled_at IS DISTINCT FROM capacity_checked_at THEN 'OPERATOR'
    ELSE 'UNDERSTAFFED'
END
WHERE canceled_at IS NOT NULL;

ALTER TABLE interview_room
    ADD CONSTRAINT ck_interview_room_cancel_reason CHECK (
        (canceled_at IS NULL) = (cancel_reason IS NULL) AND cancel_reason IN ('OPERATOR', 'UNDERSTAFFED'));

-- 이 컬럼을 쓰는 ck_notification_cancel_reason도 함께 지워진다
ALTER TABLE notification DROP COLUMN cancel_reason;
```

이미 취소된 방은 시각으로 구분한다. 운영자는 예약 시각 전에만 취소할 수 있고, 마감 검사의 취소는 `canceled_at`과 `capacity_checked_at`에 같은 시각을 쓴다. 마감 검사 전에 운영자가 취소한 방은 `capacity_checked_at`이 NULL이므로 `<>`가 아니라 `IS DISTINCT FROM`으로 비교해야 한다.

- 이미 취소된 방에 취소가 또 오면 처음 사유를 그대로 둔다. 취소 시각도 지금 그렇게 한다.
- 알림 목록은 방 제목처럼 취소 사유도 조회할 때 방에서 읽는다. 회원용 응답의 `cancelReason`은 그대로다.
- `RoomCancelReason`은 `notification.domain`에서 `reservation.domain`으로 옮긴다.

#### 4-2. 면접권 내역

ADR-0037은 운영자 수동 지급이 생기면 내역 테이블로 옮기라고 적어 두었다. 이 RFC가 그 경우다. 승인되면 ADR-0037을 대체하는 ADR을 쓴다.

```sql
CREATE TABLE ticket_transaction (
    id             BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    member_id      BIGINT      NOT NULL REFERENCES member (id),
    type           VARCHAR(20) NOT NULL,
    amount         INTEGER     NOT NULL,
    -- 예약 때문에 바뀐 경우와 장애 보상만. 관련 방은 이 예약에서 읽는다
    reservation_id BIGINT      REFERENCES reservation (id),
    created_at     TIMESTAMPTZ NOT NULL,
    -- 한 예약에 환불이나 보상이 두 번 들어가지 않는다
    CONSTRAINT uk_ticket_transaction_reservation_type UNIQUE (reservation_id, type),
    CONSTRAINT ck_ticket_transaction_amount CHECK (
        CASE type
            WHEN 'CARRYOVER'       THEN reservation_id IS NULL
            WHEN 'SIGNUP'          THEN amount > 0 AND reservation_id IS NULL
            WHEN 'RESERVE'         THEN amount = -1 AND reservation_id IS NOT NULL
            WHEN 'REFUND'          THEN amount = 1 AND reservation_id IS NOT NULL
            WHEN 'REFUND_REVERSAL' THEN amount = -1 AND reservation_id IS NOT NULL
            WHEN 'REWARD'          THEN amount = 1 AND reservation_id IS NOT NULL
            WHEN 'ADMIN_GRANT'     THEN amount > 0
            WHEN 'ADMIN_REVOKE'    THEN amount < 0 AND reservation_id IS NULL
            ELSE FALSE
        END)
);
CREATE INDEX idx_ticket_transaction_member ON ticket_transaction (member_id, id DESC);

INSERT INTO ticket_transaction (member_id, type, amount, created_at)
SELECT m.id, 'CARRYOVER',
       2 - count(v.id) FILTER (WHERE v.role = 'INTERVIEWEE' AND v.status <> 'CANCELED')
         + count(v.id) FILTER (WHERE v.rewarded_at IS NOT NULL),
       now()
FROM member m LEFT JOIN reservation v ON v.member_id = m.id
WHERE m.status <> 'WITHDRAWN'
GROUP BY m.id;
```

| 원인 | 언제 | 증감 |
| --- | --- | --- |
| `CARRYOVER` 이월 | 도입할 때 기존 회원마다 한 줄 | 그때 잔액 |
| `SIGNUP` 가입 | 가입 | +2 |
| `RESERVE` 예약 | 면접자 예약 | -1 |
| `REFUND` 환불 | 면접자 예약의 본인 취소, 방 취소(운영자, 인원 미달, 진행 중) | +1 |
| `REFUND_REVERSAL` 환불 취소 | 방 취소로 환불한 뒤 중도 이탈 보고가 옴(`INT-11`) | -1 |
| `REWARD` 보상 | 면접관이 평가표를 모두 제출 | +1 |
| `ADMIN_GRANT`, `ADMIN_REVOKE` | 운영자 지급·회수. 장애 보상은 `ADMIN_GRANT`이고 예약을 함께 적는다 | ±n |

- 잔액은 따로 저장하지 않고 `sum(amount)`로 계산한다. 예약할 때의 잔액 확인과 `GET /members/me`의 `ticketBalance`도 이 합으로 바꾼다. 내역 화면의 줄별 잔액은 누적 합이다.
- 예약 상태를 바꾸는 트랜잭션에서 내역도 함께 넣는다. 조건부 `UPDATE`가 실제로 바꾼 행에만 넣는다.
- 도입 전 내역은 만들지 않는다. 지금 취소 상태인 예약은 `updated_at`이 취소 시각이지만, 방 취소로 환불한 뒤 중도 이탈로 바뀐 예약은 환불 시각이 남아 있지 않아 모두 정확히 되살릴 수는 없다.
- 환불 취소 때문에 잔액이 음수가 될 수 있다. 그 사이에 면접권을 쓴 경우이고, 지금 계산식에서도 같다.

#### 4-3. 감사 로그

```sql
CREATE TABLE audit_log (
    id              BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    admin_id        BIGINT      NOT NULL REFERENCES member (id),
    action          VARCHAR(30) NOT NULL,
    -- 대상 회원. 메시지 삭제는 작성자
    member_id       BIGINT      REFERENCES member (id),
    room_id         BIGINT      REFERENCES interview_room (id),
    -- 공지와 메시지는 행이 지워지므로 외래 키를 걸지 않고, 알아볼 값을 함께 적는다
    notice_id       BIGINT,
    notice_title    VARCHAR(500),
    chat_message_id BIGINT,
    chat_sent_at    TIMESTAMPTZ,
    -- 200글자 × 글자당 코드 포인트 10개. 탈퇴하면 NULL
    reason          VARCHAR(2000),
    -- [{ "field": "ticketBalance", "before": 2, "after": 3 }]
    changes         JSONB       NOT NULL,
    request_id      UUID,
    created_at      TIMESTAMPTZ NOT NULL,
    CONSTRAINT uk_audit_log_request_id UNIQUE (request_id)
);
CREATE INDEX idx_audit_log_created_at ON audit_log (created_at DESC, id DESC);
CREATE INDEX idx_audit_log_member ON audit_log (member_id, created_at DESC, id DESC) WHERE member_id IS NOT NULL;
CREATE UNIQUE INDEX uk_audit_log_compensation ON audit_log (room_id, member_id) WHERE action = 'OUTAGE_COMPENSATE';
```

| 작업 종류 | 대상 | 전후 값 |
| --- | --- | --- |
| `ROOM_CANCEL` | 방 | 방 상태 |
| `OUTAGE_COMPENSATE` | 회원과 방. 참가자마다 한 건 | 면접권 잔액, 경고 횟수, 제한 만료 시각 중 바뀐 것 |
| `ROOM_CREATE` | 방 | 등록한 값 |
| `TICKET_GRANT`, `TICKET_REVOKE` | 회원 | 면접권 잔액 |
| `WARNING_CANCEL`, `RESTRICTION_LIFT` | 회원 | 경고 횟수, 제한 만료 시각 |
| `NOTICE_CREATE`, `NOTICE_UPDATE`, `NOTICE_DELETE` | 공지 | 등록한 값 / 바뀐 항목 / 지운 제목과 본문 |
| `CHAT_DELETE` | 메시지와 작성자 | 삭제 여부 |

- 작업과 같은 트랜잭션에서 넣는다. 로그 저장이 실패하면 작업도 되돌아간다.
- 조회는 남기지 않는다. 이메일, 닉네임, 삭제한 채팅 본문도 저장하지 않는다. 닉네임은 조회할 때 붙인다.
- 방의 장애 보상 여부, 시각, 운영자는 이 테이블에서 읽는다. 방에 같은 값을 또 저장하지 않는다.
- 회원이 탈퇴하면 같은 트랜잭션에서 그 회원이 대상인 로그의 `reason`을 NULL로 바꾼다. 탈퇴한 작성자의 메시지를 삭제한 로그도 `reason`이 NULL이다. 사유가 필수인 작업인데 NULL이면 화면은 "탈퇴로 삭제됨"으로 표시한다.

#### 4-4. 채팅 삭제 표시

```sql
ALTER TABLE lobby_chat_message ADD COLUMN deleted_at TIMESTAMPTZ;
```

- 행은 남기고 30일 만료 때 지운다. 바로 지우면 답장의 원본 참조가 NULL이 돼 "삭제된 메시지"로 표시할 수 없다.
- 회원용 최근 이력은 `deleted_at IS NULL`인 메시지만 준다. 삭제된 원본을 인용한 답장은 `replyTarget.text`를 `"삭제된 메시지"`로 바꿔 준다. 응답 모양은 그대로라 회원용 화면은 고치지 않아도 된다.
- 삭제된 메시지에 답장하면 보관 기간이 지난 원본과 똑같이 거절한다.

#### 4-5. 잠금 순서

[ADR-0036](../adr/0036-reservation-lock-member-then-room.md)의 "회원 → 방" 순서를 지킨다.

| 작업 | 잠금 |
| --- | --- |
| 지급·회수, 경고 취소, 제한 해제 | 회원 행 `FOR NO KEY UPDATE`. 잠근 뒤 전후 값을 읽는다 |
| 장애 보상 | 참가자 회원 행을 ID 순으로 잠근 뒤 방 행. 노쇼 확정(`closeRoom`)과 같다. 예약은 시작 1시간 전에 닫혀 참가자가 늘지 않는다. 탈퇴 여부는 잠근 뒤 다시 본다 |
| 방 취소, 본인 취소 | 지금처럼 방 행만. 환불 내역 `INSERT`가 외래 키 확인으로 회원 행에 잡는 `FOR KEY SHARE`는 예약의 `FOR NO KEY UPDATE`와 충돌하지 않는다 |
| 평가 보상 | 지금처럼 면접관의 예약 행만. 보상 내역 `INSERT`도 회원 행에 `FOR KEY SHARE`를 잡는다 |
| 채팅 삭제 | 작성자 회원 행 `FOR KEY SHARE`를 먼저 잡고 탈퇴 여부를 다시 본다. 탈퇴했으면 `reason`을 NULL로 넣는다. 잠그지 않으면 탈퇴가 사유를 지운 직후에 새 사유가 들어가 계속 남는다 |

내역 `INSERT`는 방이나 예약 행을 잠근 채 회원 행을 기다릴 수 있다. 그래서 회원 행을 `FOR UPDATE`로 잠근 트랜잭션(탈퇴, 로그인 등)은 그 뒤에 방이나 예약 행을 기다리면 안 된다. 지금은 그런 코드가 없다.

회원 행을 먼저 잠그지 않는 쓰기(본인 취소, 방 취소, 평가 보상)는 잔액을 늘리기만 한다. 그래서 회수가 잠근 뒤 확인한 잔액보다 실제 잔액이 작아지는 일은 없다.

### 5. 화면 구현

#### 5-1. 관리자 서버

```mermaid
flowchart LR
    B["운영자 브라우저"] -->|"HTML, 폼"| A["services/admin (Go)"]
    A -->|"REST, 운영자의 액세스 토큰"| C["core"]
    C --> D[("PostgreSQL")]
```

- **HTML**: `html/template`으로 요청마다 만든다. 템플릿과 CSS는 `embed`로 실행 파일에 넣는다. 프론트엔드 프레임워크와 Node 도구는 쓰지 않는다.
- **동작**: 필터, 탭, 페이지 이동은 링크와 `<form>`으로, 팝업은 `<dialog>`로 만든다. JS는 팝업을 열고 처리 중에 버튼을 막는 정도만 쓴다.
- **변경 요청**: 브라우저는 폼을 `POST`로 보낸다. 성공하면 303으로 상세나 목록에 보내 새로 고침해도 다시 실행되지 않게 한다. 실패하면 입력값을 채운 팝업을 연 채로 다시 그린다. core의 응답을 받지 못했으면 실패라고 하지 않고 "처리됐는지 확인하지 못했습니다"라고 알린다. 성공 알림은 세션에 한 번 읽고 지우는 메시지로 두고 다음 화면에서 보여 준다.
- **DB에 붙지 않는다.** 직접 고치면 core의 잠금 순서와 감사 로그를 건너뛴다.
- **운영자의 토큰으로 core를 부른다.** 서버 공용 계정을 쓰면 누가 작업했는지 남지 않는다.
- **세션**: 액세스 토큰과 리프레시 토큰은 관리자 서버 메모리의 세션에 두고, 브라우저에는 랜덤 세션 ID(`crypto/rand.Text`)만 준다.
  - 쿠키는 `__Host-` 접두어, `HttpOnly`, `Secure`, `Path=/`, `SameSite=Lax`이고 `Domain`은 넣지 않는다. 접두어는 같은 도메인을 나눠 쓰는 다른 호스트(개발 서버의 `nip.io`)가 쿠키를 심지 못하게 한다. `Lax`는 메신저 같은 외부 링크로 들어와도 로그인을 유지하려는 것이다.
  - 로그인과 `ADMIN` 확인이 끝난 뒤에만 만든다. 로그인할 때마다 ID를 새로 만들고 있던 세션은 지운다.
  - 만료는 core가 준 리프레시 쿠키의 `Max-Age`를 따르고, 지난 세션은 메모리에서 지운다.
  - 로그아웃은 `POST`로 받는다. core의 로그아웃이 실패해도 관리자 서버의 세션과 쿠키는 지운다.
- **토큰 재발급**: 리프레시 토큰은 쓸 때마다 바뀌고, 옛 토큰을 다시 쓰면 묶음이 폐기된다([인증 설계](../design/auth.md)).
  - 세션마다 한 번에 하나만 한다. 기다리던 요청은 토큰이 이미 바뀌었으면 그 토큰을 쓴다.
  - 브라우저가 연결을 끊어도 끝까지 하고, 시간 제한은 따로 둔다. 중간에 멈추면 core는 토큰을 바꿨는데 관리자 서버는 새 토큰을 받지 못해 로그아웃된다.
  - 401이나 409면 세션을 지우고 로그인으로 보낸다. 토큰을 관리자 서버만 쓰므로 409는 새 토큰을 잃었다는 뜻이고, 다시 시도해도 받을 수 없다.
  - core가 5xx이거나 연결되지 않으면 세션을 유지하고 "불러오지 못함"을 보여 준다.
  - 리프레시 토큰은 응답에서 꺼내 요청에 직접 붙인다. Go의 쿠키 jar는 `Secure` 쿠키를 `http://core:8080`에 보내지 않는다.
- **CSRF**: 바꾸는 요청은 모두 `POST`로 받고 `http.CrossOriginProtection`으로 다른 출처의 요청을 막는다. `/login`과 `/logout`도 포함한다.
- **캐시**: 로그인이 필요한 화면에는 `Cache-Control: no-store`를 붙인다. 이메일과 채팅이 브라우저 캐시에 남을 가능성을 줄인다.
- **호스트**: 회원용 서비스와 다른 호스트에 둔다. 회원용 화면에 취약점이 생겨도 관리자 화면으로 번지기 어렵다. 브라우저가 core를 직접 부르지 않으므로 CORS 설정은 필요 없다.
- **로그인 요청 제한**: 인증 설계는 연결의 IP로 요청 수를 세기로 했고 아직 구현하지 않았다. 그대로 구현하면 운영자가 모두 관리자 서버의 IP 하나로 보인다. 구현할 때 관리자 서버를 어떻게 셀지 함께 정한다.

#### 5-2. 화면

화면 8개와 팝업 8개다.

| 화면 | 주소 | 팝업 |
| --- | --- | --- |
| 로그인 | `/login` | |
| 면접방 목록 | `/rooms?date=&status=` | |
| 면접방 상세 | `/rooms/{roomId}` | 면접방 취소, 장애 보상 |
| 회원 목록 | `/members?status=&search=` | |
| 회원 상세 | `/members/{memberId}?tab=` | 면접권 지급·회수, 경고 1회 취소, 이용 제한 해제 |
| 공지사항 목록 | `/notices` | 등록·수정, 삭제 |
| 월드 채팅 | `/chat?from=&to=&deleted=&search=` | 메시지 삭제 |
| 감사 로그 | `/audit-logs?from=&to=&admin=&type=&target=` | |

- 로그인 뒤 첫 화면은 면접방 목록이다. 데스크톱 전용이고 가로 1,280px 이상을 기준으로 한다.
- 시각은 모두 한국 시간(`COM-01`)으로 `YYYY-MM-DD HH:mm`까지 적는다. 채팅만 초까지 적는다.
- 이메일, 닉네임, 채팅 검색어는 화면 주소에도 남기지 않는다. 검색 폼을 `POST`로 받으면 조건을 세션에 저장하고 `search=<랜덤 ID>`가 붙은 목록 주소로 303을 보낸다. 새로 고침, 뒤로 가기, 페이지 이동, 메시지 삭제 뒤 복귀는 모두 이 주소를 쓴다. 세션마다 최근 검색 몇 건만 두고, 없는 ID면 검색어 없이 연다.
- "결과 없음"과 "불러오지 못함"을 구분해서 보여 준다.
- 바꾸는 작업은 팝업에서 결과를 먼저 보여 준다. 처리하는 동안 버튼을 막고, 실패하면 입력값을 남긴 채 이유를 보여 준다.
- core가 401을 주면 관리자 서버가 토큰을 재발급하고 한 번 다시 부른다. 재발급이 거절되면 로그인으로 보냈다가 보던 주소로 돌아온다. 돌아갈 주소는 관리자 서버의 `GET` 화면 경로만 받고, 아니면 면접방 목록으로 보낸다. 작업 중이었으면 그 폼이 있던 화면으로 돌아오고 입력값은 사라진다. core가 403을 주면 권한이 없다고 알리고 로그아웃한다.
- 장애 보상 팝업의 전후 값과 "이 방 이후 보상" 표시는 참가자(최대 4명)마다 회원 상세와 감사 로그 API를 불러 만든다. 미리보기 API는 따로 두지 않는다.
- 탈퇴한 작성자의 메시지를 삭제하는 팝업에는 사유 입력 칸을 두지 않는다.

## 단점

- **공지를 두 번 등록할 수 있다.** 공지 등록에는 `requestId`가 없다. 목록에서 보고 지울 수 있어 감수한다.
- **배포할 서버가 하나 늘어난다.** core가 멈추면 관리자 페이지도 쓸 수 없다.
- **관리자 서버를 다시 켜면 모두 로그아웃된다.** 세션을 메모리에만 두기 때문이다. 운영자가 적어 감수한다.
- **면접권을 두 곳에 적는다.** 예약 상태와 내역이 함께 바뀌어야 한다. 예약 상태를 바꾸는 모든 경로와 시험 데이터(`DevSeedRunner`)에 내역 쓰기를 넣어야 하고, 빠뜨리면 잔액이 틀린다. ADR-0037이 피하려던 비용이다.
- **되돌리기 어렵다.** 내역이 쌓인 뒤에는 예약 행만으로 잔액을 다시 계산할 수 없다.
- **장애 보상이 다른 경고를 지울 수 있다.** 경고는 횟수만 저장해서 어느 방의 경고인지 모른다. 보상을 늦게 하면 장애로 받은 경고는 이미 초기화되고, 그 뒤에 받은 정당한 경고가 취소될 수 있다. 팝업의 전후 값을 보고 운영자가 판단한다.
- **중복 보상을 서버가 다 막지 못한다.** 회원별로 이미 보상한 방에 장애 보상을 또 할 수 있다. 팝업의 표시로 알릴 뿐이다.
- **열람은 기록하지 않는다.** 운영자가 이메일이나 채팅을 본 사실은 남지 않는다.
- **감사 로그를 DB에서 고치는 것은 막지 못한다.** 수정하는 API가 없을 뿐이다.
- **탈퇴해도 남는 사유가 있다.** 방 취소와 공지 삭제 사유에는 대상 회원이 없어 지울 대상을 찾지 못한다. 입력 칸에 이름과 연락처를 적지 말라고 안내한다.
- **채팅은 바로 사라지지 않는다.** 이미 접속한 회원의 화면에는 다음 조회까지 남는다.
- **이메일과 채팅 본문의 부분 일치 검색은 인덱스를 타지 않는다.** 회원과 메시지가 많아지면 느려진다. 얼마나 걸리는지는 재지 않았다.

## 다른 방법들

| 방법 | 고르지 않은 이유 |
| --- | --- |
| 지금처럼 DB를 직접 고침 | 실수를 막는 조건이 없고, 누가 왜 바꿨는지 남지 않는다 |
| 예약 행 계산을 유지하고 운영자 지급·회수만 별도 테이블에 저장 | 예약 경로를 고치지 않아도 되는 더 작은 변경이다. 예약에 취소 시각 컬럼을 더하면 지금 남지 않는 환불 시각도 메울 수 있다. 하지만 내역 화면(`ADM-MEM-03`)이 예약 행과 지급 기록을 합쳐야 해서 줄별 잔액 계산과 페이지 나누기가 복잡해진다 |
| `member`에 잔액 컬럼 추가 | 내역이 없고, 방 취소가 회원 행을 바꾸게 되어 예약과 교착한다(ADR-0037 실험 1) |
| 방에 장애 보상 시각과 운영자 컬럼 추가 | 감사 로그와 같은 사실을 두 번 적는다 |
| 채팅을 바로 화면에서 제거 | core에서 realtime으로 알리는 경로를 새로 만들어야 한다. 지금 서버 간 호출은 realtime → core뿐이다 |
| 채팅 행을 바로 삭제 | 답장에 "삭제된 메시지"를 표시할 수 없고, 운영자가 지운 내용을 다시 확인할 수 없다 |
| 장애를 자동으로 판정해 보상 | 전원이 정말 오지 않은 방과 구분할 근거가 core에 없다 |
| 프론트엔드 레포에 React로 구현 | 관리자 페이지는 서버 파트가 맡는다. 표, 필터, 확인 팝업이 대부분이라 프레임워크가 필요하지 않다 |
| core에 서버 템플릿(Thymeleaf 등) 추가 | 서버가 늘지 않고 조회 API도 줄지만, core에 화면 코드와 화면용 로그인이 들어간다 |
| realtime에 관리자 화면 추가 | 통화 서버와 관리자 화면이 배포와 장애를 함께 겪는다 |
| 관리자 전용 로그인 | 계정, 토큰, 비밀번호 관리를 하나 더 만들어야 한다. 역할 검사는 이미 있다 |

## 영향

- core (Kotlin):
  - 관리자 조회·변경 API, 감사 로그, 면접권 내역을 추가한다
  - 가입, 예약, 취소, 방 취소, 중도 이탈, 평가 보상, 탈퇴 트랜잭션을 고친다
  - 알림의 취소 사유를 방에서 읽는다
  - 기존 `DELETE` 두 개를 없앤다
- admin (Go): `services/admin`을 새로 만든다. 별도 `go.mod`, Dockerfile, `compose.yaml` 서비스, 호스트 설정이 필요하다
- realtime (Go): 바꾸지 않는다. `proto/`도 그대로다
- 클라이언트:
  - 회원용 화면은 고치지 않는다. 최근 채팅에서 삭제된 메시지가 빠지고 인용문이 `"삭제된 메시지"`로 온다
- 승인 뒤 고칠 문서:
  - `policy.md`(2절), `api/admin.md`, `api/README.md`(3-3절), `api/lobby.md`
  - `design/admin.md`를 새로 만들고 `reservation.md`, `lobby.md`, `member.md`, `authz.md`, `auth.md`, `notification.md`, `infra.md`, `dev-seed.md`를 고친다. `authz.md`에는 "관리자 화면은 v1에 없다", "노쇼 경고 횟수는 본인만 본다"가 적혀 있다. `auth.md`에는 관리자 서버가 토큰을 들고 있는 경우와 재발급 규칙을 더한다
  - `DEPLOY.md`의 시연방 취소 안내. 없어지는 `DELETE /api/v1/admin/interview-rooms/{roomId}`를 쓴다. 관리자 서버의 배포와 호스트 설정도 더한다
  - 레포와 `services/admin`의 `README.md`
  - ADR: 면접권 내역(ADR-0037 대체), 감사 로그, 관리자 화면을 별도 Go 서버로 만들기

## 미해결 질문

없다. 후속 작업이 하나 있다.

- 개인정보 처리방침: 지금 임시 처리방침은 이메일의 목적을 "회원 식별, 로그인"으로만 적었다. 문의 대응을 위한 운영자 열람과 감사 로그 영구 보관을 적어야 하는지는 정식 처리방침을 만들 때 확인한다.
