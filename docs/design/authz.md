# 권한(인가) 설계

담당: 노을 | 최종 갱신: 2026-12-31

## 개요

누가 어떤 자원에 어떤 조건에서 무엇을 할 수 있는지를 `자원:행동` 단위의 표 하나로 정하고, core와 realtime이 이 표를 따르는 판단 함수 하나씩으로 확인한다 ([ADR-0032](../adr/0032-authz-check-permission-in-one-place.md)). 토큰 발급과 검증은 [인증/인가 설계](auth.md)가 다룬다.

입력으로 삼은 정책 (최신 원본은 [MOING 정책 문서](https://app.notion.com/p/42b01ce28fac80a2a930e3cfd79ad989)다. 이 문서는 확정 정책을 서버 권한 규칙으로 옮기며, 미정 정책은 임의로 확정하지 않는다):

- 면접관은 대기실 오픈(예약 시각, DOC-05)부터 평가표 제출 마감까지 해당 방 면접자의 자소서, 경험·포트폴리오, 경력 구분, 레벨을 본다. 평가표 마감은 면접이 끝난 날 23:59:59(KST)다 (정책 EVL-01)
- 면접관은 면접자별 질문과 질문 의도를 필수로 준비하고, 모범 답변 방향은 선택 입력한다. 자동 저장한다. 면접자당 3개까지다 (정책 QST-01)
- 면접방 목록과 상세는 로그인 없이 볼 수 있다
- 면접은 1·2·3부로 나누지 않는다. 새 진행 순서와 면접관의 진행 제어 방식은 미정이다
- 「내 메모」는 브라우저에만 저장하며 서버 권한 검사 대상이 아니다
- 대기실에서 면접자와 면접관 모두 녹음 동의를 선택한다. 모든 참가자가 동의한 경우에만 녹음하는 방안을 권고하며, 누군가 거부했을 때의 처리는 미정이다
- 면접관은 면접이 끝난 날 23:59:59(KST)까지 평가표를 낸다 (정책 EVL-01). 평가는 받은 면접자만 보고, 한 줄 평은 익명으로 보인다
- 면접자는 면접관에게 좋아요만 준다. 면접관이 받은 좋아요는 공개된다
- 노쇼 경고 횟수는 본인과 운영자만 본다 (정책 MEM-11)
- 시작 시각까지 입장하지 않으면 노쇼로 확정한다. 노쇼 판정 후 늦은 입장을 허용할지는 미정이다
- 면접관 노쇼로 빈자리가 생기면 대기 중인 면접관에게 참여를 제안한다. 수락한 사람을 선착순으로 배정해 면접방으로 이동시킨다
- 면접 시간은 30분이다. 30분을 어디서부터 셀지, 면접관의 조기 종료와 전원 준비 완료 시 조기 시작은 미정이다
- 운영자가 면접방과 공지를 관리하고, 회원·월드 채팅·감사 로그를 본다. 볼 수 있는 범위는 정책 OPS-01이다

## 목표와 비목표

**목표**

- 표에 없는 행동은 거부한다. 새 API에서 권한 확인을 잊으면 열리는 것이 아니라 막힌다
- 같은 권한을 쓰는 API는 몇 개든 같은 답을 낸다. 자소서 텍스트 조회와 첨부파일 다운로드가 서로 다른 조건으로 열리지 않는다
- core와 realtime이 "그 방의 면접관/면접자"를 같은 정의 하나로 판단한다
- 표의 줄마다 허용 1개와 거부 경계를 테스트로 확인한다

**비목표**

- 면접권, 개설 요청 횟수, 정원, 노쇼 경고. 할 수 있는지가 아니라 몇 번·몇 명인지라서 [예약 설계](reservation.md)에서 다룬다
- 신고 처리. 쌓아 두고 DB에서 직접 처리한다
- 권한 엔진이나 관계 저장소. 기존 테이블을 조회한다 ([ADR-0032](../adr/0032-authz-check-permission-in-one-place.md))

## 서버별 역할

- core (Kotlin): REST API의 모든 권한 판단. "참가 중인 예약" 정의를 갖고, realtime에 `GetParticipants`로 같은 결과를 준다
- realtime (Go): 방 안 진행만 판단한다. 방이 없을 때 첫 `room.join`에서 `GetParticipants`를 호출해 받은 참가자 ID와 방 역할을 판단 근거로 삼고, 방이 삭제될 때까지 보관한다 ([방 설계](room.md#방의-수명))

## 판단 근거

| 근거 | 어디서 | 값 |
| --- | --- | --- |
| 계정 역할 | JWT `roles` | `MEMBER`, `ADMIN` |
| 계정 상태 | `member.status` | `ACTIVE`, `RESTRICTED`, `WITHDRAWN` |
| 방 역할 | 참가 중인 예약의 `reservation.role` | `INTERVIEWER`, `INTERVIEWEE` |
| 시각 | `interview_room.starts_at`, 서버 시계, 면접 종료 시각(정하는 방법은 「정할 것」 참고) | |

**참가 중인 예약**은 아래 하나로만 정의하고, 방 역할이 필요한 판단은 모두 이 조회를 거친다. `reservation`을 판단 코드에서 직접 거르지 않는다.

```sql
SELECT r.room_id, r.member_id, r.role
FROM reservation r
JOIN member m ON m.id = r.member_id
WHERE r.status IN ('RESERVED', 'ATTENDED')
  AND m.status <> 'WITHDRAWN'
```

- `CANCELED`는 취소한 예약, `NO_SHOW`는 오지 않은 예약이라 방 역할이 없다
- 한 방에서 한 회원은 참가 중인 예약이 하나, 역할도 하나다 (예약 설계 `uk_reservation_room_member`)
- `GetParticipants`가 돌려주는 목록과 같은 조건이다. 두 서버가 "면접관"을 다르게 판단하지 않는다

## 권한 표

표기: 「같은 방 면접관」 = 그 방에 참가 중인 예약이 `INTERVIEWER`인 회원. 「본인」 = 자원의 주인. 허용 칸에 없는 회원은 거부한다. realtime 표에는 [방 설계](room.md)의 메시지 타입과 [면접 진행 API 표의 권한 열](interview.md#api)에 있는 메시지 타입·허용 역할을 그대로 적는다.

**계정·자소서**

| 권한 | 허용 | 조건 | 검사 |
| --- | --- | --- | --- |
| `member:read` | 본인 | 내 정보와 노쇼 경고 횟수 조회 | core |
| `profile:complete` | 본인 | | core |
| `profile:update` | 본인 | | core |
| `password:change` | 본인 | | core |
| `member:withdraw` | 본인 | | core |
| `session:ws-ticket` | 유효한 액세스 토큰의 주인 | 토큰의 `sub`를 티켓 주체로 사용 | core |
| `resume:write` | 본인 | | core |
| `resume:read` | 본인 | | core |
| `resume:list` | 같은 방 면접관 (중도 이탈 포함) | 이 방 면접자 서류 목록. 시간은 `resume:read`가 본다 | core |
| `resume:read` | 같은 방 면접관 (중도 이탈 포함) | 대상이 그 방 면접자이고, `starts_at <= now`(대기실 오픈)부터 평가표 제출 마감(정책 EVL-01, 면접이 끝난 날 23:59:59 KST)까지. 자유방(`RSV-12`)은 예약 직후부터 | core |

- 회원 API(`/api/v1/members/me/**`)는 URL에 회원 ID를 받지 않고 액세스 토큰의 `sub`로만 회원을 찾는다. 다룰 수 있는 회원이 토큰 주인뿐이라 「본인」 검사는 구조상 항상 통과한다. 그래도 `check`를 부르는 것은 모든 라우트가 같은 방식으로 권한 이름을 갖게 하려는 것이다 ([ADR-0032](../adr/0032-authz-check-permission-in-one-place.md))
- 온보딩은 한 번만, 아바타 변경은 온보딩 뒤에만, 비밀번호 변경은 현재 비밀번호 확인, 탈퇴 회원 거부(401)는 권한이 아니라 회원 규칙이라 `MemberService`·`AuthService`가 검사한다 ([회원 설계](member.md)). 탈퇴 시 비밀번호를 확인하지 않는 것은 정책 ACC-11이다

`resume:read`는 텍스트 조회와 첨부파일 다운로드가 함께 쓴다.

**면접방·예약**

| 권한 | 허용 | 조건 | 검사 |
| --- | --- | --- | --- |
| `room:list`, `room:read` | 로그인한 회원 | 온보딩 전·이용 제한 회원도 본다 (COM-01) | core |
| `room:create`, `room:cancel`, `room:start` | `ADMIN` | | core (`/api/v1/admin/**`) |
| `room-request:create` | `MEMBER` | 개설 요청과 이번 주 남은 횟수 조회. 횟수 규칙은 [예약 설계](reservation.md) 「개설 요청」 | core |
| `room-request:list`, `room-request:review` | `ADMIN` | 요청 목록, 검토 시작 | core (`/api/v1/admin/**`) |
| `reservation:create` | `MEMBER` | 라우트는 역할만 본다. 온보딩·이용 제한·방 상태(`now < starts_at - 1시간`, 자유방은 시작 전)·자리·면접자 서류·면접권은 예약 서비스가 [예약 설계](reservation.md)의 검증 순서대로 판단해 에러 코드를 낸다 | core |
| `reservation:read` | `MEMBER` | 본인 예약만 보인다. 남의 예약은 404 | core |
| `reservation:cancel` | `MEMBER` | 본인 예약만 취소된다. 남의 예약은 404, 시작 1시간 전 정각부터는 409 `RESERVATION_LOCKED` | core |

**운영**

모두 `ADMIN`만 허용하고 core가 `/api/v1/admin/**`에서 검사한다. 작업별 조건은 [관리자 설계](admin.md)에 있다.

| 권한 | 허용 | 조건 | 검사 |
| --- | --- | --- | --- |
| `admin-room:read` | `ADMIN` | 공개 전·취소된 방과 참가자 | core |
| `room:compensate` | `ADMIN` | 장애 보상 (`OPS-02`) | core |
| `admin-member:read` | `ADMIN` | 회원 검색·상세, 예약 이력, 면접권 내역 | core |
| `ticket:adjust` | `ADMIN` | 면접권 지급·회수 (`OPS-03`) | core |
| `warning:cancel` | `ADMIN` | 노쇼 경고 취소 (`OPS-04`) | core |
| `restriction:lift` | `ADMIN` | 이용 제한 해제 (`OPS-05`) | core |
| `admin-chat:read` | `ADMIN` | 월드 채팅 검색. 삭제한 메시지 포함 | core |
| `chat:delete` | `ADMIN` | 월드 채팅 삭제 (`OPS-06`) | core |
| `audit-log:read` | `ADMIN` | 감사 로그 조회 (`OPS-07`) | core |

**질문 준비**

| 권한 | 허용 | 조건 | 검사 |
| --- | --- | --- | --- |
| `question:read` | 같은 방 면접관 | 내가 이 면접자를 위해 저장한 질문만 보인다 | core |
| `question:write` | 같은 방 면접관 | 면접자별 질문·질문 의도는 필수, 모범 답변 방향은 선택. 자동 저장. 면접자당 3개까지, 대기실 오픈부터 면접 시작 전까지 (`QST-01`) | core |
| `question:archive` | `MEMBER` | 내가 면접관으로 쓴 질문만 보인다. 라우트에서 역할만 본다 | core |

**면접 진행 (방 안)**

| 메시지 / 권한 | 허용 | 조건 | 검사 |
| --- | --- | --- | --- |
| `room.join` | 그 방에 예약되었거나 RSV-10에 따라 배정된 참가자 | 대기실 오픈(`starts_at`, 자유방은 만든 직후)부터. core가 모든 `room.join`에서 입장 가능 시간인지 확인한다. 시작 시각까지 한 번도 입장하지 않아 노쇼로 확정된 사용자의 늦은 입장은 RST-03에 따라 미정. 이미 입장한 뒤 자진 퇴장한 참가자는 면접 종료 전 재입장할 수 있고 별도 제한 시간은 없다. 대기자 배정은 수락 후 core 예약에 반영되어야 한다 | core (매 입장 시간·배정) + realtime (참가자 목록) |
| `recording:choose` | 그 방 참가자 본인 | 본인 녹음 동의를 선택한다 | 미정 (녹음 설계에서 결정) |
| `interview.sit` | 그 방 면접자 | 착석 단계에서 본인 착석을 알린다 | realtime |
| `interview.askQuestion` | 그 방 면접관 | 질문 대상은 그 방 면접자다. 질문은 방 참가자 모두에게 3초간 보인다 | realtime |
| `room.leave` | 그 방 참가자 | 즉시 퇴장한다. 대기실에서 나간 참가자는 면접 시작 전까지 제한 없이 다시 들어올 수 있다. 면접이 시작된 뒤(`SEATING`·`INTERVIEWING`)에는 연결이 끊긴 경우와 똑같이 5분 안에 다시 들어와야 하고, 대기실에서 나가 돌아오지 않은 참가자는 `SEATING` 시작부터 5분을 센다. 5분이 지나면 중도 이탈로 확정되어 `4010 NO_SHOW`로 막힌다(`INT-11`). 시연방에는 재입장 제한이 없다 | realtime |

`interview.speak`에 대응하는 서버 메시지는 없다. 발화 여부는 받는 클라이언트가 판정하며, 서버는 이를 판정하거나 다른 참가자에게 알리지 않는다 ([ADR-0019](../adr/0019-voice-detect-speaking-on-client.md)).

면접관의 새 진행 제어 방식과 메시지 타입은 미정이다. 이전 부별 진행 메시지인 `interview.advanceStage`에는 새 흐름의 권한을 부여하지 않는다.

**결과·피드백**

| 권한 | 허용 | 조건 | 검사 |
| --- | --- | --- | --- |
| `evaluation:read` | 같은 방 면접관 | 이 방에서 맡은 평가 제출 현황과 마감. 시간 제한 없음 | core |
| `evaluation:submit` | 같은 방 면접관 | 대상이 그 방 면접자이고, 면접 종료 후 평가 마감(정책 EVL-01, 면접이 끝난 날 23:59:59 KST) 전까지 | core |
| `like:give` | 같은 방 면접자 | 대상이 그 방 면접관 | core |
| `like:read` | 누구나 | 면접관이 받은 좋아요 | core |
| `feedback:read` | 받은 면접자 본인 | 면접관 닉네임·ID는 응답에 넣지 않는다. 예약의 주인을 DB에서 읽은 뒤 서비스가 확인한다 | core |
| `interview-record:read` | 본인 | 내 답변 녹음 포함 | core |
| `recording:upload` | 받은 면접자 본인 | 내 면접자 예약이 받은 질문의 녹음만. 남의 것과 없는 것은 서비스가 404로 가린다 ([답변 녹음 설계](answer-recording.md)) | core |
| `service-review:write` | `MEMBER` | 본인 평가만. 회원 ID를 받지 않는다. 구간 검사는 서비스가 하고 주기는 정책 `EVL-04`를 따른다 ([서비스 평가 설계](service-review.md)) | core |

**로비**

| 권한 | 허용 | 조건 | 검사 |
| --- | --- | --- | --- |
| `lobby-chat:read` | 로그인한 회원 | 로비 월드 채팅 최근 50건 이력 조회. 이용 제한 회원 포함 (`LOB-04`) | core |
| `chat:send` | `MEMBER` | 로비 월드 채팅 전송 (`/ws/lobby`) | realtime + core (`LobbyService`) |
| `chat:report` | `MEMBER` | 신고 저장·전달 경로 미정 | 미정 (core 저장 경로 설계 필요) |
| `notice:list` | 로그인한 회원 | 공지 목록 조회. 온보딩 전·이용 제한 회원 포함. 공지 배너(`GET /api/v1/notices/banner`)는 `PUBLIC`이라 권한 키가 없다 (`LOB-09`) | core |
| `notice:write` | `ADMIN` | 공지 등록·수정·삭제·고정 | core (`/api/v1/admin/**`) |
| `notification:read` | 본인 | 알림 목록 조회, 새 알림 신호 연결 | core |
| `notification:update` | 본인 | 알림 읽음 처리 | core |

## 흐름

### core

1. 컨트롤러나 서비스가 `check(회원 ID, 권한, 자원 ID)`를 부른다. 엔드포인트 안에 역할·예약 조건을 직접 쓰지 않는다
2. `check`는 권한마다 정해진 규칙을 돌린다. 방 역할은 "참가 중인 예약" 조회로, 시각은 주입받은 시계로 계산한다
3. 권한이 없으면 core는 HTTP 403으로, realtime은 `PERMISSION_DENIED`로 거부한다. 응답 문구는 권한이 없거나 자원이 존재하지 않을 수 있다고 안내해 자원 존재 여부를 드러내지 않는다. 권한 검사를 자원 존재 여부 확인보다 먼저 한다. 권한이 있는 사용자가 없는 자원을 요청한 경우에만 404를 반환한다 ([Google AIP-211](https://google.aip.dev/211))

예: 회원 7이 회원 2의 자소서 첨부파일을 받으려 한다.

```
GET /api/v1/members/2/resume/files/1
→ check(7, resume:read, 2)
  - 7 == 2? 아니다
  - 참가 중인 예약에서 7이 INTERVIEWER, 2가 INTERVIEWEE인 같은 방이 있나? 방 31
  - now >= 방 31의 starts_at? 12-10 20:10 >= 20:00 → 허용
```

### realtime

- 모든 `room.join`에서 입장 가능 시간인지 확인한다. 대기실 오픈 전과 면접 종료 뒤는 realtime이 core가 준 `start_time`과 `duration`으로 판단하고, core는 취소된 방만 `FAILED_PRECONDITION`으로 거절한다 ([RFC-0001](../rfc/0001-room-interview-grpc.md) 3절). 이 시간 확인은 참가자 목록 조회와 분리한다
- realtime 방이 없을 때만 첫 `room.join`에서 `GetParticipants`를 호출해 방을 만들고, 받은 목록(참가자 ID, 방 역할)을 방 메모리에 둔다. 방이 이미 있으면 참가자 목록을 다시 요청하지 않고 저장된 목록을 쓴다
- 메시지를 처리하기 전에 메시지 종류에 맞는 권한을 이 목록으로 판단한다. 방 안 진행 메시지 중 허용 역할이 정해지지 않은 것은 거부한다. `voice.*`와 `space.*`는 각각의 설계를 따른다
- 목록은 방이 삭제될 때까지 보관한다. 면접 중 탈퇴한 회원은 방이 삭제될 때까지 realtime에서는 참가자 목록에 남지만, core에서는 즉시 권한이 없다
- RSV-10 대기자 배정이 수락되면 core 예약뿐 아니라 realtime 참가자 목록에도 반영되어야 한다. 반영 경로는 미정이다

### 서비스 호출자 (realtime → core)

- core의 gRPC 서버(`InterviewService`, `LobbyService`)는 사람 회원이 부르는 API가 아니라 서비스 간 호출이다. Spring Security의 HTTP 필터 체인을 거치지 않으므로 `Permission` 표에 넣지 않고, 공유 토큰으로 호출자를 확인한다
- 전역 gRPC 인터셉터(`ServiceTokenInterceptor`)가 `authorization: Bearer <토큰>`을 확인한다. 토큰 설정(`AUTH_GRPC_TOKENS`)이 비어 있으면 모든 호출을 거절한다. 토큰 교체 중에는 두 개를 함께 받는다 ([ADR-0009](../adr/0009-auth-grpc-shared-token.md), [core gRPC 설계](core-grpc.md))
- 이 호출자는 면접방 시간표·참가자 조회·출석/이탈/종료/취소·실시간 질문 저장(`InterviewService`)과 로비 회원 공개 프로필 조회·월드 채팅 저장(`LobbyService`)만 수행한다. 서류, 평가 같은 회원 개인정보는 이 호출로 나가지 않는다

## 현재 구현 라우트 매핑

`PUBLIC`은 액세스 토큰 검사가 필요 없다는 뜻이다. 리프레시 API는 별도로 리프레시 쿠키를 검증한다. 여기에 없는 미래 API는 구현할 때 권한표와 라우트 목록에 먼저 추가한다.

| 메서드·경로 | 권한 |
| --- | --- |
| `POST /api/v1/auth/email-verifications` | `PUBLIC` |
| `POST /api/v1/auth/email-verifications/confirm` | `PUBLIC` |
| `POST /api/v1/auth/signup` | `PUBLIC` (이메일 검증 토큰 필요) |
| `POST /api/v1/auth/password-reset` | `PUBLIC` (이메일 검증 토큰 필요) |
| `GET /api/v1/terms/privacy` | `PUBLIC` |
| `POST /api/v1/auth/login` | `PUBLIC` |
| `POST /api/v1/auth/reissue` | `PUBLIC` (리프레시 쿠키 검증) |
| `POST /api/v1/auth/logout` | `PUBLIC` (리프레시 쿠키가 있으면 폐기) |
| `POST /api/v1/auth/ws-ticket` | `session:ws-ticket` |
| `GET /.well-known/jwks.json` | `PUBLIC` |
| `GET /api/v1/members/me` | `member:read` |
| `POST /api/v1/members/me/onboarding` | `profile:complete` |
| `PATCH /api/v1/members/me` | `profile:update` |
| `PATCH /api/v1/members/me/password` | `password:change` |
| `DELETE /api/v1/members/me` | `member:withdraw` |
| `POST /api/v1/reservations/{reservationId}/questions/{questionId}/recording` | `recording:upload` |
| `POST /api/v1/reservations/{reservationId}/questions/{questionId}/recording/complete` | `recording:upload` |
| `GET /api/v1/members/me/experiences` | `resume:read` |
| `POST /api/v1/members/me/experiences` | `resume:write` |
| `PATCH /api/v1/members/me/experiences/{experienceId}` | `resume:write` |
| `DELETE /api/v1/members/me/experiences/{experienceId}` | `resume:write` |
| `GET /api/v1/members/me/cover-letters` | `resume:read` |
| `POST /api/v1/members/me/cover-letters` | `resume:write` |
| `PATCH /api/v1/members/me/cover-letters/{coverLetterId}` | `resume:write` |
| `DELETE /api/v1/members/me/cover-letters/{coverLetterId}` | `resume:write` |
| `GET /api/v1/interview-rooms` | `room:list` |
| `GET /api/v1/interview-rooms/{roomId}` | `room:read` |
| `POST /api/v1/admin/interview-rooms` | `room:create` |
| `GET /api/v1/admin/interview-rooms` | `admin-room:read` |
| `GET /api/v1/admin/interview-rooms/{roomId}` | `admin-room:read` |
| `POST /api/v1/admin/interview-rooms/{roomId}/cancel` | `room:cancel` |
| `POST /api/v1/admin/interview-rooms/{roomId}/start` | `room:start` |
| `POST /api/v1/admin/interview-rooms/{roomId}/compensate` | `room:compensate` |
| `POST /api/v1/admin/members/search` | `admin-member:read` |
| `GET /api/v1/admin/members/{memberId}` | `admin-member:read` |
| `GET /api/v1/admin/members/{memberId}/reservations` | `admin-member:read` |
| `GET /api/v1/admin/members/{memberId}/ticket-transactions` | `admin-member:read` |
| `POST /api/v1/admin/members/{memberId}/adjust-tickets` | `ticket:adjust` |
| `POST /api/v1/admin/members/{memberId}/cancel-warning` | `warning:cancel` |
| `POST /api/v1/admin/members/{memberId}/lift-restriction` | `restriction:lift` |
| `POST /api/v1/reservations` | `reservation:create` |
| `GET /api/v1/interview-rooms/{roomId}/evaluations` | `evaluation:read` |
| `POST /api/v1/interview-rooms/{roomId}/evaluations` | `evaluation:submit` |
| `GET /api/v1/reservations/{reservationId}/result` | `feedback:read` |
| `POST /api/v1/service-reviews` | `service-review:write` |
| `GET /api/v1/interview-rooms/{roomId}/interviewees` | `resume:list`, 면접자마다 `resume:read` |
| `GET /api/v1/interview-rooms/{roomId}/interviewees/{intervieweeId}/questions` | `question:read` |
| `PUT /api/v1/interview-rooms/{roomId}/interviewees/{intervieweeId}/questions` | `question:write` |
| `GET /api/v1/members/me/questions` | `question:archive` |
| `GET /api/v1/reservations` | `reservation:read` |
| `GET /api/v1/reservations/{reservationId}` | `reservation:read` |
| `DELETE /api/v1/reservations/{reservationId}` | `reservation:cancel` |
| `POST /api/v1/room-requests` | `room-request:create` |
| `GET /api/v1/room-requests/quota` | `room-request:create` |
| `GET /api/v1/admin/room-requests` | `room-request:list` |
| `PATCH /api/v1/admin/room-requests/{requestId}` | `room-request:review` |
| `GET /api/v1/notifications` | `notification:read` |
| `GET /api/v1/notifications/stream` | `notification:read` |
| `PUT /api/v1/notifications/{notificationId}/read` | `notification:update` |
| `GET /api/v1/lobby/chat-messages` | `lobby-chat:read` |
| `GET /api/v1/notices/banner` | `PUBLIC` |
| `GET /api/v1/notices` | `notice:list` |
| `POST /api/v1/admin/notices` | `notice:write` |
| `PATCH /api/v1/admin/notices/{noticeId}` | `notice:write` |
| `POST /api/v1/admin/notices/{noticeId}/delete` | `notice:write` |
| `POST /api/v1/admin/chat-messages/search` | `admin-chat:read` |
| `POST /api/v1/admin/chat-messages/{messageId}/delete` | `chat:delete` |
| `GET /api/v1/admin/audit-logs` | `audit-log:read` |
| `GET /v3/api-docs` | `PUBLIC` (API 문서, local·dev 프로필만) |
| `GET /v3/api-docs.yaml` | `PUBLIC` (API 문서, local·dev 프로필만) |
| `GET /v3/api-docs/swagger-config` | `PUBLIC` (API 문서, local·dev 프로필만) |
| `GET /swagger-ui.html` | `PUBLIC` (API 문서, local·dev 프로필만) |

`GET /actuator/health`는 Spring Actuator 경로로, MVC 컨트롤러 라우트 목록과 별도로 공개 경로 설정에서 관리한다. 자소서·포트폴리오 API는 명세 초안만 있고 현재 컨트롤러가 없어 이 목록에는 넣지 않는다. 이메일 인증과 비밀번호 재설정 API는 로그인 없이 쓰므로 `PUBLIC`이고, 접근 통제는 액세스 토큰이 아니라 이메일 인증코드와 검증 토큰이 한다([인증 설계](auth.md) 「이메일 인증」). 이 경로는 컨트롤러를 만들 때 위 목록, 테스트의 `permissionOf`, `SecurityConfig`의 `permitAll`에 함께 넣는다.

현재 core에서 `AuthorizationService.check` 호출까지 연결된 권한은 `member:read`, `profile:complete`, `profile:update`, `password:change`, `member:withdraw`, `session:ws-ticket`, `resume:read`, `resume:list`, `resume:write`, `room:list`, `room:read`, `room:create`, `room:cancel`, `room:start`, `reservation:create`, `reservation:read`, `reservation:cancel`, `evaluation:read`, `evaluation:submit`, `feedback:read`, `service-review:write`, `recording:upload`, `question:read`, `question:write`, `question:archive`, `room-request:create`, `room-request:list`, `room-request:review`, `notice:list`, `notice:write`와 위 「운영」 표의 권한이다. 모든 정책 판단은 이 함수 한곳에서 한다. core의 `Permission`에는 검사 칸에 core가 있는 행만 둔다. 검사 위치가 realtime이거나 미정인 행(`room.setReady`, `interview.sit`, `interview.askQuestion`, `room.leave`, `recording:choose`, `chat:send`, `chat:report`)는 넣지 않는다. 위치가 정해지면 그때 추가한다. `global.security`는 권한 키와 판단 흐름을 소유하고, 참가 예약과 방 시간 사실은 `reservation` 도메인이 제공한다. 예약 API 세 권한(`reservation:*`)은 라우트에서 `MEMBER` 역할만 보고, 온보딩·이용 제한·마감·자리·면접권·남의 예약 판단은 예약 서비스가 한다([예약 설계](reservation.md) 「정한 것」). `PUBLIC` 경로와 `/actuator/health`는 Spring Security 공개 경로 설정으로 처리한다. 녹음 동의 후 처리 정책은 별도로 미정이다. realtime 구현은 이 범위에 포함하지 않는다.

## 테스트

표의 줄마다 허용 1개와 거부 경계를 둔다. 같은 권한을 쓰는 엔드포인트가 여럿이면 엔드포인트마다 같은 시나리오를 돌린다.

`resume:read`의 예:

| 시나리오 | 기대 |
| --- | --- |
| 본인 | 허용 |
| 같은 방 면접관, 시작 1초 전 | 거부 |
| 같은 방 면접관, 시작 정각 (경계) | 허용 |
| 같은 방 면접관, 시작 1분 뒤 | 허용 |
| 같은 방 면접관, 평가 마감 뒤 | 거부 |
| 예약을 취소한 면접관 (`CANCELED`), 시작 10분 뒤 | 거부 |
| 면접관 예약을 취소하고 같은 방에 면접자로 다시 예약한 회원 | 거부 |
| 다른 방 면접관 | 거부 |
| 노쇼 처리된 면접관 (`NO_SHOW`) | 거부 |

### 라우트 검사

권한을 정하지 않은 API가 생기면 테스트가 실패하게 한다. `SecurityConfig`의 `anyRequest`는 `authenticated`로 둔다 ([ADR-0033](../adr/0033-authz-test-every-route-has-permission.md)).

- 테스트 안에 라우트마다 권한을 적은 목록을 둔다. 키는 `메서드 경로`, 값은 권한 이름이다. 로그인 없이 여는 경로는 `PUBLIC`으로 적는다

  ```kotlin
  val permissionOf = mapOf(
      "POST /api/v1/auth/login" to PUBLIC,
      "GET /.well-known/jwks.json" to PUBLIC,
      "PATCH /api/v1/members/me" to "profile:update",
      // ...
  )
  ```

- 테스트는 앱을 띄우고 `RequestMappingHandlerMapping.handlerMethods`로 등록된 라우트를 모두 꺼내 목록과 비교한다
  - 앱에는 있는데 목록에 없으면 실패한다. 메시지에 그 라우트를 적는다. 예: `권한이 정해지지 않은 라우트: GET /api/v1/interview-rooms/{roomId}/interviewees`
  - 목록에는 있는데 앱에 없으면 실패한다. 지운 API의 줄이 남지 않게 한다
  - 목록의 권한 이름이 이 문서의 권한 표에 없으면 실패한다
- 이 테스트는 라우트마다 권한이 정해졌는지까지만 본다. 정해진 대로 거부하는지는 위의 권한별 시나리오가 본다
- 목록의 `PUBLIC` 경로와 `SecurityConfig`의 `permitAll` 경로가 같은지도 비교한다. 설정 값을 읽지 않고 토큰 없이 실제로 요청해, `PUBLIC`만 Spring Security의 401 `INVALID_TOKEN`을 받지 않는지 본다
- 구현: `RoutePermissionTest`. 권한별 시나리오는 `AuthorizationServiceTest`

## 정할 것

권한 표의 칸이 바뀌는 것만 모았다.

1. **면접 진행 제어.** 새 면접 흐름에서 면접관이 사용할 동작과 메시지 타입을 정한다
2. **면접 종료 시각.** 30분을 예약된 시작 시각(`starts_at`)부터 셀지, 면접방에서 실제 진행을 시작한 시각부터 셀지 정한다. 후자를 택하면 실제 종료 시각은 realtime이 알게 된다.
3. **조기 종료.** 면접관이 30분이 지나기 전에 면접을 끝낼 수 있는지 정한다. 허용 여부와 종료 기준에 따라 realtime이 실제 종료 시각을 core에 전달하는 RPC가 필요한지 정한다. 종료 시각이나 길이를 클라이언트가 정하지 않도록 한다.
4. **노쇼 뒤 입장.** 시작 시각까지 입장하지 않아 노쇼가 확정된 사용자의 늦은 입장을 허용할지 정한다
5. **대기자 배정 반영.** RSV-10 수락 후 core 예약과 realtime 참가자 목록을 동기화하는 경로를 정한다
6. **질문 표시 후 흐름.** 질문은 3초간 표시한다. 다음 질문·면접 진행을 제어하는 동작과 권한을 새 흐름에 맞춰 정한다

## 관련 결정

- [ADR-0006: 방 역할은 토큰에 넣지 않고 예약 데이터에서 받는다](../adr/0006-auth-room-role-from-reservation.md)
- [ADR-0009: realtime → core gRPC는 공유 랜덤 토큰으로 인증한다](../adr/0009-auth-grpc-shared-token.md)
- [ADR-0032: 권한은 표 하나를 따르는 판단 함수 하나로 확인한다](../adr/0032-authz-check-permission-in-one-place.md)
- [ADR-0033: 권한을 정하지 않은 라우트는 테스트로 막는다](../adr/0033-authz-test-every-route-has-permission.md)
