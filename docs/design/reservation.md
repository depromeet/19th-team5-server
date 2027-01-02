# 예약 설계

담당: 노을 | 최종 갱신: 2026-12-25

## 개요

core의 `reservation` 모듈이 면접방, 예약, 면접권, 개설 요청을 관리한다. 운영자가 면접방을 등록하고, 회원은 날짜별 방을 보고 면접자·면접관으로 예약한다. 방 안의 실시간 입장과 진행은 realtime이 맡는다([면접방 설계](room.md), [면접 진행 설계](interview.md)). 「참가 중인 예약」과 방 시각은 이 모듈이 [권한 설계](authz.md)에 넘겨 주는 사실이다.

입력으로 삼은 정책 (최신 원본은 노션 「MOING 정책 문서」와 「면접방·예약·운영자 API 명세」): COM-01·02, RSV-01~16, TKT-01~07, RST-01~05. 정책이 정하지 않아 개발에서 정한 값은 정책 문서에 「개발 임시값」으로 표시하고, 이 문서에는 컬럼, 계산 방법, 검사 위치만 적는다.

#43은 크기가 커서 네 번에 나눠 만든다. 이 문서도 그 순서로 절을 더한다.

| 순서 | 범위 | 상태 |
| --- | --- | --- |
| 1 | 면접방 테이블, 운영자 방 등록·취소, 방 목록·상세 | 이 문서 |
| 2 | 예약·취소, 내 예약, 면접권 (가입 때 2장 포함), 방 취소의 예약 취소·환불 | 「예약과 면접권」 (승인 전) |
| 3 | 개설 요청과 이번 주 남은 횟수, 운영자 요청 목록·검토 | 「개설 요청」 |
| 4 | 면접자 서류 열람, 면접자별 준비 질문 | 예약·서류 API가 생긴 뒤 |

## 목표와 비목표

**목표**

- 방 상태(`OPEN`, `LOCKED`, `WAITING`, `IN_PROGRESS`, `FINISHED`)는 저장하지 않고 요청 시각으로 계산한다. 시각이 지나도 상태를 바꾸는 배치가 필요 없다
- 저장하는 상태는 운영자가 정하는 취소 하나뿐이다
- 날짜는 한국 시각으로 자르고(COM-02), API는 UTC로 주고받는다
- 남은 자리는 예약 행을 세어 계산한다. 따로 저장한 숫자가 예약 행과 어긋나는 일이 없다

**비목표 (이번 순서)**

- 예약, 면접권, 동시에 마지막 자리를 누르는 경합. 순서 2에서 잠금 방식과 함께 정하고 ADR로 남긴다
- 운영자 방 수정. 명세대로 취소하고 새로 등록한다
- 운영자 화면과 운영자용 조회. [관리자 설계](admin.md)에 있다
- 방끼리 시간이 겹치는지 검사. 같은 시각에 방이 여러 개 있을 수 있다. 회원이 겹치는 방을 예약하지 못하게 하는 것은 예약 쪽(RSV-07)이다
- 개설 요청과 방 연결(`roomRequestId`). 순서 3에서 등록 API에 더했다. 「개설 요청」을 본다
- 알림 (방 취소 알림 등)

## 서버별 역할

- core (Kotlin)
  - `reservation`: 면접방 등록·취소·조회, (순서 2부터) 예약과 면접권
  - `global.security`: `room:*` 권한 판단. 운영자 API는 `ADMIN` 역할로 거른다
- realtime (Go): 이번 순서에서는 관여하지 않는다. 면접 시간표와 참가자 목록을 받는 gRPC(`GetInterview`)는 참가자가 예약에서 나오므로 순서 2에서 연결한다

## 데이터

### `interview_room` (Flyway V4)

```sql
CREATE TABLE interview_room (
    id                BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    title             VARCHAR(300) NOT NULL,            -- 30글자, 글자당 코드 포인트 10개까지
    room_type         VARCHAR(20)  NOT NULL,
    starts_at         TIMESTAMPTZ  NOT NULL,
    opens_at          TIMESTAMPTZ  NOT NULL,
    interviewee_seats SMALLINT     NOT NULL,
    interviewer_seats SMALLINT     NOT NULL,
    canceled_at       TIMESTAMPTZ,
    created_at        TIMESTAMPTZ  NOT NULL,
    updated_at        TIMESTAMPTZ  NOT NULL,
    CONSTRAINT ck_interview_room_type CHECK (room_type IN ('PERSONALITY')),
    CONSTRAINT ck_interview_room_seats CHECK (interviewee_seats BETWEEN 1 AND 2 AND interviewer_seats BETWEEN 1 AND 2),
    CONSTRAINT ck_interview_room_opens CHECK (opens_at < starts_at)
);
CREATE INDEX idx_interview_room_starts_at ON interview_room (starts_at);
```

- 아래는 정규방 기준이다. V27부터 `starts_at`은 `NULL`일 수 있다(「시연용 자유방」)
- 방 응답의 `endsAt`은 저장하지 않고 `starts_at + 50분`(대기실 20분 + 면접 30분, RSV-05)으로 계산한다. 조기 종료(INT-08)는 realtime이 알리는 `interview_room.finished_at`에 따로 남고(「면접 수명 주기」), 방 `status`와 결과 봉투의 `room.endedAt`·`room.durationMinutes`가 이를 반영한다
- 취소는 `canceled_at`에 시각을 넣는다. 행은 지우지 않는다. 취소된 방의 예약도 내 예약에서 `CANCELED`로 보여야 한다
- 목록은 하루치 `starts_at` 범위로 찾으므로 `starts_at` 인덱스 하나를 둔다

### `reservation` (Flyway V4, 테이블만)

남은 자리를 계산하려면 예약 행이 있어야 해서 테이블은 이번에 만든다. 예약을 만드는 API, 면접권, 잠금은 순서 2에서 정한다.

```sql
CREATE TABLE reservation (
    id            BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    room_id       BIGINT      NOT NULL REFERENCES interview_room (id),
    member_id     BIGINT      NOT NULL REFERENCES member (id),
    role          VARCHAR(20) NOT NULL,
    status        VARCHAR(20) NOT NULL,
    cancel_reason VARCHAR(20),
    created_at    TIMESTAMPTZ NOT NULL,
    updated_at    TIMESTAMPTZ NOT NULL,
    CONSTRAINT ck_reservation_role CHECK (role IN ('INTERVIEWEE', 'INTERVIEWER')),
    CONSTRAINT ck_reservation_status CHECK (status IN ('RESERVED', 'CANCELED', 'ATTENDED', 'NO_SHOW')),
    CONSTRAINT ck_reservation_cancel_reason CHECK ((status = 'CANCELED') = (cancel_reason IS NOT NULL))
);
-- 한 방에서 한 회원은 취소되지 않은 예약이 하나 (authz.md 「참가 중인 예약」)
CREATE UNIQUE INDEX uk_reservation_room_member ON reservation (room_id, member_id) WHERE status <> 'CANCELED';
CREATE INDEX idx_reservation_member ON reservation (member_id);
```

- 자리를 차지하는 예약은 `CANCELED`가 아닌 것(`RESERVED`, `ATTENDED`, `NO_SHOW`)이다. 노쇼도 자리를 비워 주지 않는다

### 입력 규칙 (방 등록)

| 필드 | 규칙 | 근거 |
| --- | --- | --- |
| `title` | 1~30글자(화면에 보이는 글자). 공백만, 제어 문자 불가 | 운영자 명세 |
| `roomType` | `PERSONALITY` | RSV-04 |
| `startsAt` | 지금보다 뒤. 한국 시각 고정 슬롯 정각(09·10·11·14·15·16·19·20·21시)만 | RSV-04 |
| `intervieweeSeats`, `interviewerSeats` | 1~2 | RSV-03 |
| `opensAt` | 선택. `startsAt`보다 앞. 지난 시각이면 등록하자마자 공개된다 | RSV-02 |

- `startsAt`은 예약 시각이자 대기실 오픈 시각이다. 면접 시작은 그 20분 뒤, 종료는 50분 뒤다 (RSV-05)
- `opensAt`을 보내지 않으면 `startsAt`의 한국 날짜 00:00으로 정한다(RSV-04). 예: 12/3 20:00 시작 → 12/3 00:00 공개. 운영자가 다른 값을 보내면 그대로 쓴다(개발·점검용, 정책 값은 00:00)
- 하루 9개 방은 서버가 매일 자동으로 만든다(아래 「하루 방 자동 생성」). 운영자는 슬롯 시각으로 추가 등록할 수 있다
- 글자 수는 [서류 설계](resume.md)「입력 규칙」과 같은 방식으로 센다. 방 제목은 운영자만 쓰므로 이모지 규칙은 두지 않는다

## 흐름

### 방 상태 계산

예: 방 31, 한국 시각 12/3 20:00 시작. 경계 시각은 뒤 상태에 넣는다.

| 상태 | 조건 (`now` 기준) | 방 31 |
| --- | --- | --- |
| (안 보임, 404) | `now < opens_at` | 공개 전 |
| `CANCELED` | `canceled_at`이 있음. 아래보다 먼저 본다 | |
| `OPEN` | `now < starts_at - 1시간` | ~ 19:00 |
| `LOCKED` | `now < starts_at` | 19:00 ~ 20:00 |
| `WAITING` (대기실, 준비 20분) | `now < starts_at + 20분` | 20:00 ~ 20:20 |
| `IN_PROGRESS` (면접 30분) | `now < starts_at + 50분` | 20:20 ~ 20:50 |
| `FINISHED` | 그 뒤, 또는 `finished_at`이 지남(조기 종료) | 20:50 ~ |

- `now`는 주입한 `Clock`으로 읽는다. 테스트에서 시각을 고정한다
- 계산은 한 함수에 둔다. 예약(순서 2)과 권한 검사가 같은 경계를 쓴다

### 방 목록

```
GET /api/v1/interview-rooms?role=INTERVIEWEE&date=2026-12-03
```

1. `date`를 한국 날짜로 읽는다. 없으면 오늘(한국 시각)
2. `starts_at`이 그날 한국 시각 00:00 이상, 다음 날 00:00 미만인 방을 찾는다
3. 공개됐고(`opens_at <= now`), 취소되지 않은 방만 남긴다. 예약 마감(시작 1시간 전)이 지난 방과 정원이 찬 방도 남기고(`RSV-06`), 상태는 `status`로, 남은 자리는 `remaining`(0 이상)으로 준다. `role`은 받기만 하고 거르는 데 쓰지 않는다
4. 시작 시각 순, 같으면 `id` 순으로 준다

```sql
SELECT r.*,
       count(*) FILTER (WHERE v.role = 'INTERVIEWEE') AS interviewees,
       count(*) FILTER (WHERE v.role = 'INTERVIEWER') AS interviewers
FROM interview_room r
LEFT JOIN reservation v ON v.room_id = r.id AND v.status <> 'CANCELED'
  AND EXISTS (SELECT 1 FROM member m WHERE m.id = v.member_id AND m.status <> 'WITHDRAWN')
WHERE r.starts_at >= :dayStart AND r.starts_at < :dayEnd
  AND r.opens_at <= :now AND r.canceled_at IS NULL
GROUP BY r.id
ORDER BY r.starts_at, r.id;
```

- 남은 자리 = 정원 − 자리를 차지하는 예약 수. 0보다 작게 내려 주지 않는다
- 탈퇴한 회원의 예약은 자리를 차지하지 않는다 (ACC-13). 탈퇴해도 예약 행과 회원 행이 남으므로 세기 쿼리가 `member.status <> 'WITHDRAWN'`을 함께 본다. 탈퇴 때 예약은 취소하지 않는다 ([ADR-0038](../adr/0038-reservation-skip-withdrawn-members-instead-of-canceling.md))
- 구현은 쿼리를 둘로 나눈다. 방을 찾는 쿼리와, 찾은 방들의 예약 수를 방·역할별로 세는 쿼리다. 위 SQL은 의미를 보이는 한 쿼리 형태다
- `myReservationId`는 요청한 회원의 취소되지 않은 예약 ID다. 예약 API가 생기기 전까지는 항상 `null`이다
- 하루치 방은 많아야 수십 개라 페이지를 나누지 않는다

### 방 상세

- 공개 전이거나 없는 방은 404 `NOT_FOUND`. 둘을 구분하지 않는다
- 취소된 방은 200, `status: CANCELED`. 목록에는 안 나오지만 예약한 사람이 출입증에서 본다
- 시작 1시간 전이 지났거나 자리가 없는 방도 200이다. 상태와 남은 자리로 보여 준다

### 운영자 방 취소

1. 방 행을 `FOR UPDATE`로 잠근다. 없으면 404
2. 이미 취소됐으면 409 `ADMIN_ACTION_CONFLICT`. 두 번째 운영자의 사유가 조용히 버려지지 않게 한다
3. `now >= starts_at`이면 409 `RESERVATION_LOCKED`
4. `canceled_at = now`, `cancel_reason = OPERATOR`
5. (순서 2) 같은 트랜잭션에서 그 방의 예약을 `CANCELED`(`ROOM_CANCELED`)로 바꾼다. 면접자는 환불 내역도 함께 남는다 (「예약과 면접권」)
6. 같은 트랜잭션에서 감사 로그를 남긴다 ([관리자 설계](admin.md) 「감사 로그」)

- 1의 잠금은 순서 2의 예약과 같은 방 행에서 만나게 하려는 것이다. 예약은 회원 행 다음에 이 방 행을 잠그고(ADR-0036), 방 취소는 방 행을 잠근다. 회원 행은 환불 내역을 넣을 때 외래 키 확인으로만 잡는다 (ADR-0063)

## API

요청·응답 형식은 노션 「면접방 API 명세」와 「운영자 API 명세」를 따른다.

| Method | URL | 권한 | 성공 |
| --- | --- | --- | --- |
| GET | `/api/v1/interview-rooms` | `room:list` | 200 |
| GET | `/api/v1/interview-rooms/{roomId}` | `room:read` | 200 |
| POST | `/api/v1/admin/interview-rooms` | `room:create` | 201 |
| POST | `/api/v1/admin/interview-rooms/{roomId}/cancel` | `room:cancel` | 204 |

- 방 목록·상세는 로그인한 회원 누구나 본다. 온보딩 전 회원과 이용 제한 회원도 본다(예약 API 명세 「조회는 된다」). 탈퇴한 회원의 토큰은 401 `INVALID_TOKEN`
- 운영자 API는 `ADMIN` 역할이 아니면 403 `FORBIDDEN`
- 에러: 400 `INVALID_REQUEST`, 403 `FORBIDDEN`, 404 `NOT_FOUND`, 409 `RESERVATION_LOCKED`(시작한 방 취소), 409 `ADMIN_ACTION_CONFLICT`(이미 취소된 방)
- `POST` 응답에 `Location` 헤더는 넣지 않는다

### 정할 것

- **gRPC 면접 ID**: realtime의 `GetInterview("interviews/{interviewId}")`에서 `interviewId`를 방 ID로 쓸지. 참가자 목록이 예약에서 나오므로 순서 2에서 정한다
- **운영자 계정 만들기**: `member.role = 'ADMIN'`을 정하는 API가 없다. 지금은 DB에서 직접 바꾼다

## 테스트

| 종류 | 무엇을 | 파일 |
| --- | --- | --- |
| 단위 | 방 상태 경계, 기본 공개 시각 계산, 입력 규칙 | `reservation/domain/*Test.kt` |
| 스키마 | V4 제약 | `reservation/ReservationSchemaTest.kt` |
| API | 4개 API의 상태 코드, 응답, 날짜 경계 | `reservation/InterviewRoomApiTest.kt` |

### 단위

| 경우 | 기대 |
| --- | --- |
| 시작 1시간 전 정각 / 1ms 전 | `LOCKED` / `OPEN` |
| 시작 정각, 시작 20분 뒤 정각, 시작 50분 뒤 정각 | `WAITING`, `IN_PROGRESS`, `FINISHED` |
| 취소된 방, 시각과 무관 | `CANCELED` |
| `opensAt` 없음, 한국 시각 20:00 시작 / 09:00 시작 | 같은 날 00:00 / 같은 날 00:00 |
| 슬롯이 아닌 시작 시각(20:01, 12:00, 초가 0이 아님) | 400 `INVALID_REQUEST` |

### 스키마

| 넣는 행 | 결과 |
| --- | --- |
| 자리 0 또는 3 | `ck_interview_room_seats` 위반 |
| `opens_at = starts_at` | `ck_interview_room_opens` 위반 |
| `room_type = 'TECH'` | `ck_interview_room_type` 위반 |
| 같은 방·회원의 `RESERVED` 둘 / `CANCELED` 하나와 `RESERVED` 하나 | 유니크 위반 / 통과 |
| `CANCELED`인데 `cancel_reason` 없음 | `ck_reservation_cancel_reason` 위반 |

### API

| API | 경우 | 기대 |
| --- | --- | --- |
| 4개 API | 토큰 없음 | 401 |
| 운영자 API | `MEMBER` 토큰 | 403 `FORBIDDEN` |
| 등록 | 정상, `opensAt` 없음 | 201, 공개 시각이 기본값 |
| 등록 | 지난 `startsAt`, 자리 0·3, `opensAt >= startsAt`, 제목 31글자·공백만, 없는 `roomType` | 400 |
| 목록 | 한국 날짜 경계: 12/3 00:00 KST 시작 방과 12/3 23:59 시작 방은 12/3, 12/4 00:00 시작 방은 12/4 | 날짜별로 나뉜다 |
| 목록 | 공개 전, 취소됨 | 안 나온다 |
| 목록 | 정원이 찬 방 | 나온다. `remaining: 0` |
| 목록 | 시작 1시간 전이 지난 방 | 나온다. `status`는 `LOCKED` 이후 |
| 목록 | `role` 없음, 없는 `role`, `date` 형식 틀림 | 400 |
| 상세 | 공개 전 / 없는 ID | 둘 다 404, 본문 같음 |
| 상세 | 취소된 방 | 200, `CANCELED` |
| 취소 | 정상 / 다시 취소 | 204 / 409 `ADMIN_ACTION_CONFLICT` |
| 취소 | 시작 시각 이후 | 409 `RESERVATION_LOCKED` |

## 개설 요청 (순서 3)

회원이 면접방 개설을 요청하면 운영자가 검토한 뒤 방을 등록한다. 요청 즉시 예약 가능한 방이 만들어지지는 않는다. 요청·응답 형식은 노션 「면접방 API 명세」(개설 요청)와 「운영자 API 명세」(요청 목록·검토)를 따른다.

### 데이터 (Flyway V5)

```sql
CREATE TABLE room_request (
    id         BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    member_id  BIGINT        NOT NULL REFERENCES member (id),
    title      VARCHAR(300)  NOT NULL,
    starts_at  TIMESTAMPTZ   NOT NULL,
    reason     VARCHAR(1000) NOT NULL,
    status     VARCHAR(20)   NOT NULL,   -- RECEIVED / IN_REVIEW / OPENED
    room_id    BIGINT REFERENCES interview_room (id),
    created_at TIMESTAMPTZ   NOT NULL,
    updated_at TIMESTAMPTZ   NOT NULL,
    CONSTRAINT ck_room_request_room CHECK ((status = 'OPENED') = (room_id IS NOT NULL))
);
CREATE UNIQUE INDEX uk_room_request_room ON room_request (room_id) WHERE room_id IS NOT NULL;
CREATE INDEX idx_room_request_member_created ON room_request (member_id, created_at);
CREATE INDEX idx_room_request_created ON room_request (created_at, id);
```

- 상태는 `RECEIVED` → `IN_REVIEW` → `OPENED` 한 방향이다. 되돌리는 경로는 없다
- 방을 만들 때만 `room_id`가 생기고, 이때 상태가 `OPENED`가 된다. 둘이 어긋난 행은 `ck_room_request_room`이 막는다
- 한 방은 요청 하나에서만 만들어진다(`uk_room_request_room`). 요청을 지우거나 방과 떼는 API는 없다
- 글자 수 상한은 방 제목과 같은 방식이다. 제목 30자는 300, 사유 100자는 1000 코드 포인트 (ADR-0025)

### 입력 규칙

| 필드 | 규칙 |
| --- | --- |
| `title` | 방 제목과 같다. 1~30글자(화면에 보이는 글자), 공백만·제어 문자 불가 |
| `reason` | 1~100글자. 자유 형식이라 줄바꿈은 허용하고 다른 제어 문자는 막는다 |
| `startsAt` | 지금보다 뒤, 지금부터 14일 이내, 정각(분·초·나노초 0). 한국은 UTC와 정각이 같아서 UTC 기준으로 검사한다 |
| `jobCategory` 등 모르는 필드 | 무시한다 |

### 주간 한도

- 한도는 회원당 주 2회다. 주는 한국 시각 월요일 0시에 시작한다
- 이번 주 접수 수는 `이번 주 월요일 0시 <= created_at < 다음 월요일 0시`인 행 수다. 위쪽 경계가 없으면 조회 도중 다음 주 요청이 섞여 `used`가 한도를 넘어 보일 수 있다. 따로 저장한 카운터가 없어서 행과 어긋나는 일이 없다. 접수에 성공한 요청만 행이 되므로 입력이 틀려 거절된 요청은 세지 않는다
- 요청의 상태나 처리 결과(`OPENED`)와 상관없이 접수된 행은 모두 센다
- `resetsAt`은 다음 월요일 0시(한국 시각)다. 연말·월말에도 날짜 계산이 그대로 맞는다
- 한도 검사는 회원 행을 `FOR UPDATE`로 잠근 뒤 센다. 같은 회원이 동시에 보내도 세 번째 요청이 끼어들지 못한다. 회원 행 잠금은 탈퇴(`lockForWithdrawal`)와도 순서를 맞춘다

### 탈퇴

- 탈퇴 트랜잭션이 그 회원의 요청 행을 모두 지운다 (`DELETE FROM room_request WHERE member_id = ?`). 사유가 100자 자유 입력이라 실명 같은 개인정보가 들어갈 수 있고, 운영자 목록이 원문을 주기 때문이다 ([ADR-0024](../adr/0024-member-erase-personal-data-on-withdrawal.md))
- 방이 열린 요청도 지운다. 면접방은 요청을 참조하지 않아 방은 그대로 남는다
- 지우는 순서는 회원 행 `FOR UPDATE`가 먼저다. 접수도 같은 잠금을 먼저 잡으므로 탈퇴가 커밋된 뒤에 들어오는 요청은 없다. 운영자가 방을 등록하는 순간과 겹치면 요청 행 잠금에서 순서가 갈려, 삭제가 먼저면 404 `NOT_FOUND`, 등록이 먼저면 방이 열린 뒤 요청이 지워진다
- 탈퇴 뒤에도 남기는 요청 이력이나 상태 변경 타임라인은 두지 않는다. 필요해지면 알림 도메인과 함께 정한다

### 접수 흐름

1. 회원 행을 `FOR UPDATE`로 잠근다. 탈퇴한 회원이면 401 `INVALID_TOKEN`
2. 입력 규칙을 검사한다. 틀리면 400 `INVALID_REQUEST`
3. 온보딩 전(`nickname IS NULL`)이면 409 `NOT_ONBOARDED`
4. `RESTRICTED`이면 403 `MEMBER_RESTRICTED`
5. 이번 주 접수 수가 2 이상이면 409 `ROOM_REQUEST_LIMIT_EXCEEDED`
6. `RECEIVED`로 저장하고 접수 뒤의 한도를 돌려준다

- 오류 순서는 400 → 온보딩 → 이용 제한 → 한도다. 여러 조건이 겹치면 먼저 나온 오류 하나만 준다
- 남은 횟수 조회는 온보딩 전·이용 제한 회원도 볼 수 있다. 막는 것은 접수뿐이다

### 검토 시작

1. 요청 행을 `FOR UPDATE`로 잠근다. 없으면 404
2. `RECEIVED`이면 `IN_REVIEW`로 바꾼다. 이미 `IN_REVIEW`나 `OPENED`이면 바꾸지 않고 현재 상태를 돌려준다(200)

- 본문의 `status`는 `IN_REVIEW`만 받는다. 다른 값과 빠진 값은 400이다. 개설 완료는 이 API가 아니라 방 등록이 정한다
- 되돌릴 수 없는 `OPENED`를 이 API가 건드리지 않게 하려고 1의 잠금 안에서 상태를 본다

### 방 등록에 요청 연결

`POST /api/v1/admin/interview-rooms`가 `roomRequestId`를 받는다. 방 입력 검사(400)를 먼저 하고, 한 트랜잭션에서 아래를 한다.

1. 요청 행을 `FOR UPDATE`로 잠근다. 없으면 404 `NOT_FOUND`(방은 만들지 않는다)
2. 이미 `OPENED`이면 409 `ROOM_REQUEST_ALREADY_OPENED`(방은 만들지 않는다)
3. 방을 저장하고, 요청에 `room_id`를 붙이며 `OPENED`로 바꾼다

- 방과 요청의 변경은 한 트랜잭션이라 둘 중 하나만 남는 일이 없다
- 같은 요청에 방 등록이 동시에 들어와도 1의 잠금 때문에 하나만 성공하고 나머지는 2에서 409를 받는다. `uk_room_request_room`은 마지막 방어선이다
- `roomRequestId`가 없으면 기존 흐름 그대로다. 방 `startsAt`과 요청 `startsAt`이 같아야 한다는 검사는 두지 않는다. 운영자가 시각을 조정해서 열 수 있다

### API

| Method | URL | 권한 | 성공 |
| --- | --- | --- | --- |
| POST | `/api/v1/room-requests` | `room-request:create` | 201 |
| GET | `/api/v1/room-requests/quota` | `room-request:create` | 200 |
| GET | `/api/v1/admin/room-requests` | `room-request:list` | 200 |
| PATCH | `/api/v1/admin/room-requests/{requestId}` | `room-request:review` | 200 |

- 운영자 목록은 오래된 요청부터 준다(`created_at` 오름차순, 같으면 `id` 순). 검토할 요청을 오래 기다린 순서로 보려는 것이다. 페이지는 나누지 않는다
- 새 에러 코드: `MEMBER_RESTRICTED`(403), `ROOM_REQUEST_LIMIT_EXCEEDED`(409), `ROOM_REQUEST_ALREADY_OPENED`(409)
- 목록 응답에 요청자 정보(회원 ID, 닉네임)는 없다. 명세가 정한 필드만 준다
- 인앱 알림(접수·검토 시작·개설 완료)은 알림 도메인 계약이 정해지면 붙인다. 이번에는 보내지 않는다

### 테스트

| 종류 | 무엇을 | 파일 |
| --- | --- | --- |
| 단위 | 제목·사유·시작 규칙, 주 시작·초기화 시각(월요일 0시, 연말) | `reservation/domain/RoomRequestPolicyTest.kt` |
| API | 접수·한도·검사 순서·목록 순서·검토·방 연결, 동시 요청 | `reservation/RoomRequestApiTest.kt` |

- 한도: 3번째 409, 회원별 따로, 입력 오류는 안 셈, 지난 주는 안 셈, 다음 주 시작 이후는 안 셈, 주 시작 직후는 셈, 동시 6건이면 정확히 2건 성공
- 오류 순서: 입력 오류가 온보딩보다 먼저, 온보딩이 한도보다 먼저, 이용 제한이 한도보다 먼저
- 탈퇴: 그 회원의 요청만 지워지고 다른 회원 것은 남음, 운영자 목록에서 사라짐, 열린 요청을 지워도 방은 남음, 지워진 요청을 연결하면 404와 방 미생성
- 방 연결: 연결하면 `OPENED`와 `room_id`, 없는 요청 404와 방 미생성, 이미 열린 요청 409와 방 미증가, 방 입력 오류 400이면 요청 그대로, 같은 요청 동시 연결 시 방 하나

## 예약과 면접권 (순서 2)

입력: 노션 「예약 API 명세」(2026-12-04), 이 문서 순서 1·3, 면접방·개설 요청 코드(#72, #75). 잠금·잔액·탈퇴·방 상태의 결정과 실험은 ADR에 있고, 이 절은 그 결정을 지금 코드 위에 어떻게 얹는지만 적는다.

### 범위

| 나눔 | 만드는 것 |
| --- | --- |
| 2a 예약 | 예약 `POST`, 내 예약 목록·상세 `GET`, 예약 취소 `DELETE`, 면접권 잔액(`GET /members/me`의 `ticketBalance`), 방 목록·상세의 `myReservationId` |
| 2b 방 취소 연결 | 운영자가 방을 취소하면 같은 트랜잭션에서 그 방의 예약이 `CANCELED`(`ROOM_CANCELED`)가 된다. 면접자 면접권은 환불된다 |

**비목표**

- `ATTENDED`·`NO_SHOW` 확정, 노쇼 경고, 인원 미달 자동 취소. 시작 시각의 실제 입장 정보는 realtime만 알고, core로 전달하는 계약이 아직 없다 (명세 「정책 미정」). 값만 허용해 두고 바꾸는 코드는 만들지 않는다
- 면접관 보상(+1장) 지급. 평가표 제출이 있어야 한다. `rewarded_at` 컬럼만 둔다
- 알림, gRPC `GetParticipants`, 대기자 배정(RSV-10)
- 서류 중 자기소개서·포트폴리오. 서류 API에는 경험만 있다 (#64는 화면 설계를 기다린다)

### 결정

| 정한 것 | 내용 | ADR |
| --- | --- | --- |
| 잠금 순서 | 회원 행(`FOR NO KEY UPDATE`) → 방 행(`FOR UPDATE`). 회원 취소는 회원 행을 잠그지 않고 방 행만 `FOR UPDATE`로 잠근 뒤 조건부 `UPDATE`. 내역 `INSERT`는 외래 키 확인으로 회원 행에 `FOR KEY SHARE`를 잡는다. 회원 행을 `FOR UPDATE`로 잠근 트랜잭션은 그 뒤에 방이나 예약 행을 기다리지 않는다 | [ADR-0036](../adr/0036-reservation-lock-member-then-room.md), [ADR-0049](../adr/0049-reservation-cancel-understaffed-rooms-with-scheduler.md), [ADR-0063](../adr/0063-reservation-record-ticket-transactions.md) |
| 면접권 | 증감을 내역으로 저장하고 잔액은 합으로 계산한다 | [ADR-0063](../adr/0063-reservation-record-ticket-transactions.md) |
| 탈퇴 | 예약을 건드리지 않고, 자리 셈과 참가자 목록에서 탈퇴 회원을 뺀다 (순서 1의 `seatCounts`가 이미 한다) | [ADR-0038](../adr/0038-reservation-skip-withdrawn-members-instead-of-canceling.md) |
| 방 상태 | 저장하지 않고 시각으로 계산한다 (순서 1의 `RoomStatus.of`가 이미 한다) | [ADR-0039](../adr/0039-reservation-derive-room-status-from-time.md) |

### 데이터 (Flyway V6)

`reservation` 테이블은 V4에 있다. V6가 더하는 것:

```sql
-- 면접관이 평가표 제출 조건을 마쳐 면접권 1장을 받은 시각. 면접관 예약 행에만 값이 들어간다
ALTER TABLE reservation ADD COLUMN rewarded_at TIMESTAMPTZ;
ALTER TABLE reservation ADD CONSTRAINT ck_reservation_rewarded CHECK (rewarded_at IS NULL OR role = 'INTERVIEWER');
-- 취소 사유는 두 값뿐이다
ALTER TABLE reservation ADD CONSTRAINT ck_reservation_cancel_reason_value CHECK (cancel_reason IN ('MEMBER', 'ROOM_CANCELED'));
```

- 새 인덱스는 없다. 내 예약은 `idx_reservation_member`, 방의 자리 셈과 방 취소는 `uk_reservation_room_member`(`room_id`가 앞, `status <> 'CANCELED'`)가 탄다

**면접권 (Flyway V25)**

면접권이 바뀔 때마다 `ticket_transaction`에 한 행을 넣고 잔액은 그 합이다 ([ADR-0063](../adr/0063-reservation-record-ticket-transactions.md)).

```sql
SELECT COALESCE(sum(amount), 0) FROM ticket_transaction WHERE member_id = :memberId;
```

| `type` | 언제 | `amount` | `reservation_id` |
| --- | --- | --- | --- |
| `SIGNUP` | 가입 (`TKT-01`) | +2 | 없음 |
| `RESERVE` | 면접자 예약 | -1 | 있음 |
| `REFUND` | 면접자 예약이 `CANCELED`가 됨 (`TKT-02`) | +1 | 있음 |
| `REFUND_REVERSAL` | 환불된 뒤 중도 이탈 보고가 와 `NO_SHOW`로 바뀜 (`INT-11`) | -1 | 있음 |
| `REWARD` | 면접관이 평가표를 모두 냄 (`TKT-03`) | +1 | 있음 |
| `ADMIN_GRANT` | 운영자 지급(`OPS-03`), 장애 보상(`OPS-02`) | +n | 장애 보상만 있음 |
| `ADMIN_REVOKE` | 운영자 회수(`OPS-03`) | -n | 없음 |
| `CARRYOVER` | V25를 적용할 때 이미 가입한 회원의 잔액 | 그때의 잔액 | 없음 |

- 종류별 `amount`와 `reservation_id`는 `CHECK`가, 한 예약에 같은 종류가 하나인 것은 `UNIQUE (reservation_id, type)`이 지킨다
- 환불과 보상은 예약 `UPDATE`와 내역 `INSERT`를 한 문장으로 쓴다. 실제로 바뀐 예약에만 내역이 생긴다
- V25 전에 한 예약은 `CARRYOVER`에 이미 반영돼 있어 `RESERVE` 행이 없다. 나중에 취소되면 `REFUND`만 들어간다
- 노쇼 확정은 내역이 없다. 예약할 때 쓴 1장이 돌아오지 않을 뿐이다

회원 1이 면접자로 방 31(예약 501)을 잡았다가 취소하고 방 32(예약 502)를 잡으면:

| `type` | `reservation_id` | `amount` | 잔액 |
| --- | --- | --- | --- |
| `SIGNUP` | | +2 | 2 |
| `RESERVE` | 501 | -1 | 1 |
| `REFUND` | 501 | +1 | 2 |
| `RESERVE` | 502 | -1 | 1 |

### 예약

```
1. 브라우저 → core: POST /api/v1/reservations { roomId: 31, role: "INTERVIEWEE" }
2. core: 필드·`role` 값 검사 → 틀리면 400 INVALID_REQUEST (잠그기 전에)
3. core: 한 트랜잭션에서
   a. 회원 행 FOR NO KEY UPDATE. 탈퇴했으면 401 INVALID_TOKEN
   b. 온보딩 전 → 409 NOT_ONBOARDED, RESTRICTED → 403 MEMBER_RESTRICTED
   c. 방 행 FOR UPDATE. 없거나 opens_at 전 → 404 NOT_FOUND
   d. 방이 취소됐거나 now >= starts_at - 1시간 → 409 RESERVATION_LOCKED
   e. 이 방에 취소 안 된 예약이 있거나, 시간이 겹치는 방에 취소 안 된 예약이 있으면 → 409 ALREADY_RESERVED
   f. 이 방·이 역할의 취소 안 된 예약 수(탈퇴 회원 제외) >= 정원 → 409 ROOM_FULL
   g. 면접자만: 경험이 하나도 없으면 → 409 PROFILE_INCOMPLETE
   h. 면접자만: 잔액 < 1 → 409 NOT_ENOUGH_TICKETS
   i. INSERT reservation (status RESERVED). 면접자면 `RESERVE` 내역도 넣는다
4. core → 브라우저: 201 + Location + 예약 상세
```

- 오류는 이 순서로 하나만 준다. 자리도 없고 면접권도 없으면 `ROOM_FULL`이다 (명세 「검증 순서」)
- 시간이 겹치는지는 방이 쓰는 구간이 모두 50분(대기실 20분 + 면접 30분)이라 시작 시각 차이로 본다. 차이가 50분 미만이면 겹치고, 끝 시각 정각에 시작하는 방은 예약할 수 있다(RSV-09). 같은 방이면 차이 0이라 같은 쿼리가 잡는다

```sql
SELECT 1 FROM reservation v JOIN interview_room r ON r.id = v.room_id
WHERE v.member_id = :memberId AND v.status <> 'CANCELED'
  AND r.starts_at > :startsAt - interval '50 minutes' AND r.starts_at < :startsAt + interval '50 minutes'
LIMIT 1;
```

- 면접관은 면접권을 쓰지 않고 g, h를 건너뛴다. 응답의 `ticketReward`는 면접관 1, 면접자 0이다 (평가표 제출 때 실제로 받는 것은 비목표)
- g는 서류 쪽 `experienceService.hasAny`를 쓴다. 서류 쓰기는 회원 행을 `FOR SHARE`로 잡고(ADR-0035) 예약은 `FOR NO KEY UPDATE`로 잡아 서로 기다리는데, 둘 다 짧다
- 마지막 자리 두 명, 면접권 1장으로 두 방 동시는 [ADR-0036](../adr/0036-reservation-lock-member-then-room.md)의 시각표와 같다

### 예약 취소

```
1. 브라우저 → core: DELETE /api/v1/reservations/501
2. core: 한 트랜잭션에서
   a. 예약을 읽는다. 없거나 남의 예약 → 404
   b. 이미 CANCELED → 204 (운영자 방 취소 포함, 아무것도 안 바꿈)
   c. now >= 방 starts_at - 1시간, 또는 RESERVED가 아님 → 409 RESERVATION_LOCKED
   d. UPDATE reservation SET status = 'CANCELED', cancel_reason = 'MEMBER', updated_at = :now WHERE id = 501 AND status = 'RESERVED'
      면접자 예약이면 같은 문장으로 `REFUND` 내역을 넣는다
3. 204
```

- d가 바꾼 예약이 없으면 그 사이 운영자가 방을 취소한 것이다. 이미 취소된 것이므로 내역을 넣지 않고 204다
- 회원 행을 먼저 잠그지 않고 방 행만 `FOR UPDATE`로 잠근 뒤 현재 시각으로 마감을 확인한다. 마감 뒤 인원 검사(아래 「인원 미달 자동 취소」)와 같은 잠금이라, 검사가 인원을 센 뒤에 커밋되는 취소가 없다 ([ADR-0049](../adr/0049-reservation-cancel-understaffed-rooms-with-scheduler.md)). 잠금을 기다리다 마감이 지나면 409다
- 같은 방을 다시 예약하면 새 행이다. 옛 행은 `CANCELED`로 남는다

### 방 취소 연결 (2b)

순서 1의 운영자 방 취소 흐름 5번 자리다.

```
1~4. 기존 그대로 (방 행 FOR UPDATE, 이미 취소·시작 후 409, canceled_at = now)
5.   UPDATE reservation SET status = 'CANCELED', cancel_reason = 'ROOM_CANCELED', updated_at = :now
     WHERE room_id = 31 AND status = 'RESERVED'
     같은 문장으로 면접자 예약마다 `REFUND` 내역을 넣는다
```

- 면접자·면접관 모두 `CANCELED`가 되고, 면접자의 면접권은 1장씩 환불된다. 회원 행은 내역을 넣을 때 `FOR KEY SHARE`로만 잡아 예약을 기다리지 않는다 (ADR-0063)
- 탈퇴한 회원의 예약도 같이 바뀐다. 쓸 사람은 없지만 구분해서 건너뛸 이유가 없다

### 응답

예약 상세 (명세와 같다):

```json
{
  "id": 501, "status": "RESERVED", "cancelReason": null, "role": "INTERVIEWEE",
  "room": { "id": 31, "title": "인성면접 A룸", "status": "OPEN", "startsAt": "...", "endsAt": "...", "intervieweeSeats": { "total": 2, "remaining": 2 }, "interviewerSeats": { "total": 2, "remaining": 1 } },
  "waitingRoomOpensAt": "...", "cancelableUntil": "...", "ticketReward": 0, "createdAt": "..."
}
```

- `waitingRoomOpensAt` = 시작 시각(대기실 오픈), `cancelableUntil` = 시작 1시간 전, `endsAt` = 시작 50분 뒤. 모두 `RoomStatus`의 상수에서 계산한다
- 방 `status`는 `RoomStatus.of`다. 취소된 방은 `CANCELED`이고 예약의 `cancelReason`은 `ROOM_CANCELED`다
- 내 예약 목록은 `{ "items": [상세...] }`이고 방 시작 시각 순(같으면 예약 `id` 순)이다. `?status=`로 거른다. 페이지는 나누지 않는다
- 남의 예약, 없는 예약은 모두 404다. 응답에 다른 회원의 정보는 없다
- `GET /api/v1/members/me`에 `ticketBalance`를 붙인다. 방 목록·상세의 `myReservationId`는 그 회원의 취소 안 된 예약 `id`다 (지금은 항상 `null`)

### API

| Method | URL | 권한 | 성공 |
| --- | --- | --- | --- |
| POST | `/api/v1/reservations` | `reservation:create` | 201 |
| GET | `/api/v1/reservations` | `reservation:read` | 200 |
| GET | `/api/v1/reservations/{reservationId}` | `reservation:read` | 200 |
| DELETE | `/api/v1/reservations/{reservationId}` | `reservation:cancel` | 204 |

새 에러 코드 4개 (모두 409): `ROOM_FULL`, `ALREADY_RESERVED`, `NOT_ENOUGH_TICKETS`, `PROFILE_INCOMPLETE`. 나머지는 있는 코드(`INVALID_REQUEST`, `NOT_ONBOARDED`, `MEMBER_RESTRICTED`, `NOT_FOUND`, `RESERVATION_LOCKED`)를 쓴다. `PROFILE_INCOMPLETE`는 Problem Details에 `requiredOneOf` 배열을 더한다.

### 탈퇴

변경 없다. 탈퇴는 예약을 건드리지 않고, 자리를 셀 때와 참가자를 만들 때 탈퇴 회원을 뺀다 (ADR-0038). `GET /api/v1/reservations`는 탈퇴한 회원의 토큰이 401이다. 면접권은 회원 행과 함께 의미가 없어진다.

### 정한 것 (2026-12-08)

1. **새 예약 마감**: 시작 1시간 전 정각부터 새 예약·취소 모두 409다. 마감 판단은 `RoomStatus.OPEN` 하나로 모으고 서비스가 그 값을 본다. [권한 설계](authz.md)의 `reservation:create` 행(`<=`)은 이 값에 맞췄다. 정각 불가는 정책이 정하지 않은 세부라 정책 문서에 「개발 임시값」으로 표시한다
2. **권한 규칙**: `reservation:create`·`reservation:read`·`reservation:cancel`은 라우트에서 `MEMBER` 역할만 본다. 온보딩·이용 제한·방 상태·자리·면접권·남의 예약 여부는 서비스가 명세 순서대로 판단해 각자의 에러 코드를 낸다(개설 요청과 같은 방식). `ReservationCreationFacts`와 `AuthorizationResource.Reservation*`은 쓰지 않으므로 지웠다
3. **`PROFILE_INCOMPLETE`의 `requiredOneOf`**: 지금은 `["EXPERIENCE"]`만 준다. 자기소개서·포트폴리오 API가 생기면 명세대로 넓힌다 (2026-12-10: 구현됨. 지금은 `["EXPERIENCE", "COVER_LETTER", "PORTFOLIO"]`, 포트폴리오는 완료된 것만 센다)
4. **탈퇴 때 예약 취소**: ADR-0038을 그대로 둔다. 바꾸려면 새 ADR이다
5. **가입 2장**: 가입 트랜잭션에서 `SIGNUP` 내역으로 넣는다. 지급량을 바꿔도 이미 가입한 회원의 잔액은 그대로다 (ADR-0063)
6. **재가입**: 탈퇴하고 같은 이메일로 다시 가입하면 새 회원이라 면접권 2장을 다시 받는다. 이용 제한 회피를 감수한 ADR-0024와 같은 선에서 감수한다
7. **회원 행 잠금 모드**: 회원 잠금은 `PESSIMISTIC_WRITE`(`findByIdForUpdate`)다. 구현 때 실제 SQL을 로그로 보고 `FOR NO KEY UPDATE`로 나가는지 확인한다. `FOR UPDATE`로 나가면 ADR-0036 결정에서 어긋나므로, 예약용 잠금 쿼리를 따로 두거나 ADR을 고친다
8. **gRPC 면접 ID**: realtime `GetInterview("interviews/{interviewId}")`의 `interviewId`는 방 ID(`interview_room.id`)다. 연결은 이 절의 예약이 끝난 뒤 따로 한다
9. **동시 부하 목표**: 부하 측정(k6)은 하지 않는다. 정확성(교착·정원 초과·음수 잔액 0건)만 동시성 테스트로 확인한다

### 테스트

모두 Testcontainers의 PostgreSQL에서 돈다. 잠금·부분 유니크·CHECK는 DB가 하는 일이라서다. 시각은 `Clock`을 바꿔 경계를 만든다.

| 종류 | 무엇을 | 파일 |
| --- | --- | --- |
| 스키마 | V6 제약: `rewarded_at`은 면접관 행만, 취소 사유 값. V25 제약: 한 예약에 환불 한 번 | `reservation/ReservationSchemaTest.kt` (확장) |
| API | 4개 API의 상태 코드·응답·DB 행, 검증 순서, 취소, 방 취소 연결 | `reservation/ReservationApiTest.kt` |
| 동시성 | 아래 표 | `reservation/ReservationConcurrencyTest.kt` |

**API에서 볼 경우**

- 검증 순서: 400 → `NOT_ONBOARDED` → `MEMBER_RESTRICTED` → 404 → `RESERVATION_LOCKED` → `ALREADY_RESERVED` → `ROOM_FULL` → `PROFILE_INCOMPLETE` → `NOT_ENOUGH_TICKETS`. 여러 조건이 겹쳐도 앞의 것 하나
- 마감 경계: 시작 1시간 전 직전 예약·취소 201·204, 그 시각 409
- 공개 전·없는 방 404, 취소된 방·시작한 방 `RESERVATION_LOCKED`
- 시간이 겹치는 방(차이 49분 59초는 `ALREADY_RESERVED`, 50분은 통과), 같은 방 중복
- 면접관은 면접권 0장이어도 되고 서류가 없어도 된다. 면접자는 경험 0개면 `PROFILE_INCOMPLETE`(`requiredOneOf` 포함), 면접권 0장이면 `NOT_ENOUGH_TICKETS`
- 면접자 예약 뒤 `ticketBalance`가 1 줄고, 취소하면 돌아온다. 다시 예약하면 새 `id`
- 방 취소: 예약자 모두 `CANCELED`(`ROOM_CANCELED`), 면접자 잔액 복구, 다시 취소하면 409이고 잔액은 그대로
- 취소: 남의 예약·없는 예약 404, 이미 취소 204, 시작 1시간 전부터 409
- 탈퇴 회원의 예약은 남은 자리에 세지 않고 `GET /reservations`는 401
- `myReservationId`가 목록·상세에 채워지고 취소하면 `null`
- `RoutePermissionTest`, `ErrorCodeSpecTest`에 새 라우트·코드

**동시성**

| 경우 | 어떻게 | 기대 |
| --- | --- | --- |
| 마지막 자리 | 서로 다른 회원 8명이 남은 1자리에 동시에 | 201 정확히 1개, 나머지 `ROOM_FULL`, 예약 행 1개 |
| 잔액 1장으로 두 방 | 같은 회원이 시간이 다른 두 방에 면접자로 동시에 | 201 1개, `NOT_ENOUGH_TICKETS` 1개, 잔액 0 |
| 같은 시간 두 방 | 같은 회원이 겹치는 두 방에 동시에 | 201 1개, `ALREADY_RESERVED` 1개 |
| 본인 취소와 방 취소 | 같은 예약에 동시에 | 둘 다 204, 잔액은 한 번만 복구 |
| 예약과 방 취소 | 같은 회원이 같은 방을 다시 누르는 순간 운영자가 방을 취소 | 교착(40P01) 없음, 예약은 409, 잔액 정확 |
| 예약과 탈퇴 | 같은 회원의 예약과 탈퇴가 동시에 | 탈퇴가 먼저면 401, 예약이 먼저면 탈퇴 뒤에도 예약 행이 남고 교착 없음 |

## 인원 미달 자동 취소 (정책 INT-04, TKT-02)

예약 마감(시작 1시간 전) 뒤에 면접자 또는 면접관이 0명이거나 1:1인 방을 자동으로 취소한다. 1:2, 2:1, 2:2는 진행한다 (`RoomCapacityPolicy`). 결정 이유는 [ADR-0049](../adr/0049-reservation-cancel-understaffed-rooms-with-scheduler.md).

### 데이터 (Flyway V15)

- `interview_room.capacity_checked_at TIMESTAMPTZ`: 마감 뒤 인원을 검사한 시각. NULL이면 미검사. 마이그레이션은 이미 마감된 방을 `starts_at - 1시간`으로 채운다
- 부분 색인 `idx_interview_room_capacity_unchecked (starts_at) WHERE canceled_at IS NULL AND capacity_checked_at IS NULL`

### 흐름

1. 스케줄러(`room-capacity.interval`, 기본 1분)가 `starts_at <= now + 1시간`인 미검사·미취소 방을 (시작 시각, ID) 순으로 50개씩 읽는다. 앞 방이 계속 실패해도 뒤 방으로 넘어가도록 마지막으로 읽은 방을 커서로 넘긴다
2. 방마다 새 트랜잭션에서 방 행을 `FOR UPDATE`로 잠그고 취소·검사 여부와 마감 여부를 다시 확인한다. 이미 처리된 방이면 건너뛴다
3. 취소되지 않은 예약을 역할별로 센다. 탈퇴한 회원은 뺀다(`countTaken`, MEM-14). `ATTENDED`·`NO_SHOW`도 센다
4. `capacity_checked_at`을 채우고, 인원이 모자라면 `canceled_at`과 `cancel_reason = UNDERSTAFFED`를 채우고 그 방의 `RESERVED` 예약을 모두 `CANCELED`/`ROOM_CANCELED`로 바꾼다(`cancelAllOfRoom`, 운영자 방 취소와 같다)

- 면접자 예약이 `CANCELED`가 되면 같은 문장으로 `REFUND` 내역이 들어가 1장이 돌아온다 (ADR-0063). 면접관은 보상(`rewarded_at`)을 받기 전이라 바뀌는 것이 없다
- 한 방이 실패해도 나머지는 계속하고, 실패한 방은 검사하지 않은 채 남아 다음 주기에 다시 시도한다
- `room-capacity.enabled=false`면 스케줄러가 켜지지 않는다. 테스트는 `RoomCapacityService`를 직접 부른다
- 취소하면 같은 트랜잭션에서 방 취소 알림(`NTF-02`)을 만든다([알림 설계](notification.md)). 운영자 취소와 노쇼 판정 시점의 인원 미달 취소(아래 「면접 수명 주기」)도 같다

### 테스트

| 경우 | 기대 |
| --- | --- |
| 0:2, 2:0, 0:0, 1:1 | 방 취소, 예약 모두 `ROOM_CANCELED`, 면접자 면접권 복구 |
| 1:2, 2:1, 2:2 | 진행, 예약 그대로, `capacity_checked_at`만 채움 |
| 탈퇴 회원·취소된 예약 포함 | 세지 않는다 |
| `ATTENDED`·`NO_SHOW` 포함 | 센다 |
| 마감 전 | 건드리지 않음 |
| 마감 정각 (고정 시계) | 검사한다. 마감 1초 전이면 `SKIPPED` |
| 앞선 방이 계속 실패 | 뒤쪽 방은 검사한다 |
| 마감 직전 취소가 방 잠금을 기다리는 동안 검사가 먼저 끝남 | 취소는 409, 검사 결과가 유지된다 |
| 이미 검사한 방, 운영자가 취소한 방, 없는 방 | `SKIPPED` |
| 같은 방을 8개 스레드가 동시에 검사 | 한 번만 취소 |
| 마이그레이션 시점에 마감된 방 | 검사한 것으로 표시, 취소하지 않음 |

## 면접 수명 주기 (정책 INT-01, INT-04, INT-08, INT-11, MEM-11, TKT-02)

realtime이 알리는 사건은 `InterviewLifecycleService`가 방 행을 잠그고 반영한다. 노쇼는 core 스케줄러가 확정한다 ([ADR-0055](../adr/0055-reservation-core-confirms-no-show-by-time.md)).

### 데이터 (Flyway V18)

- `reservation.attended_at`, `reservation.dropped_out_at`
- `interview_room.attendance_checked_at`(부분 색인 `WHERE attendance_checked_at IS NULL`), `interview_room.finished_at`
- `member.restricted_until`
- 마이그레이션 시점에 시작한 방은 확정한 것으로 두고 `RESERVED`를 `ATTENDED`로 바꾼다. 벌점을 주지 않는다

### 흐름

| 사건 | 처리 | 거절 |
| --- | --- | --- |
| `RecordAttendance` | `RESERVED` → `ATTENDED`, `attended_at`. 이미 `ATTENDED`면 성공 | 없는·공개 전 방, 예약 없음, 탈퇴 회원 `NOT_FOUND`. 취소·종료·시작 50분 뒤, `NO_SHOW` `FAILED_PRECONDITION` |
| 노쇼 확정 (스케줄러, `attendance-check.*`) | 시작 + 11분이 지나고 마감 인원 검사가 끝난 방. `RESERVED` → `NO_SHOW`, 경고 1회. 취소되지 않은 방에서 출석자가 인원 조건(`INT-04`)에 모자라면 방 취소, `ATTENDED` → `CANCELED`/`ROOM_CANCELED` | |
| `ReportDropout` | `ATTENDED` → `NO_SHOW`, `dropped_out_at`, 경고 1회. 방 취소가 먼저 와 환불된 예약도 되돌리고 면접자면 `REFUND_REVERSAL`을 넣는다. 이미 `NO_SHOW`면 성공 | 예약 없음 `NOT_FOUND` |
| `FinishInterview` | `interview_room.finished_at`. 처음 값을 둔다 | 취소된 방 `FAILED_PRECONDITION` |
| `CancelInterview` | 방 취소, `ATTENDED` → `CANCELED`/`ROOM_CANCELED`. `RESERVED`는 노쇼 확정에 남긴다 | |

- 잠금은 회원 행 → 방 행 순서다 (ADR-0036). 노쇼 확정은 그 방 예약자의 회원 행을 ID 순으로 먼저 잠근다
- `finished_at`은 방 상태의 `FINISHED`와 평가표 제출 시작을 앞당긴다(시작 50분 뒤보다 늦어지지 않는다). 마감, 결과 공개, 예약 겹침은 그대로다
- 참여 횟수는 `ATTENDED`만 센다. `NO_SHOW`인 면접자는 평가 대상과 서류 목록에서 빠지고, `NO_SHOW`인 면접관은 제출·보상 대상이 아니다. 중도 이탈한 면접관의 서류 열람만 평가 마감까지 유지한다 (`DOC-05`)

### 알려진 한계

- realtime은 이탈 통지를 한 번만 보내고, 종료·취소 통지는 실패하면 5초 뒤에 다시 보내 모두 5번까지 보낸다. 끝내 잃으면 종료는 시작 50분 뒤로 보고, 이탈은 `ATTENDED`로 남는다
- 취소와 이탈 통지의 순서는 보장되지 않아, 되돌리기 전 잠깐 면접권이 환불된 것으로 보일 수 있다(방 취소 알림의 환불 표시도 같다)

## 하루 방 자동 생성 (정책 RSV-04)

하루 9개 고정 방(09·10·11·14·15·16·19·20·21시)을 서버가 매일 만든다. 결정 이유는 [ADR-0050](../adr/0050-reservation-generate-daily-rooms-with-day-record.md).

### 데이터 (Flyway V16)

- `room_generation_day(day DATE PK, generated_at TIMESTAMPTZ)`: 방을 만든 날

### 흐름

1. 스케줄러(`room-generation.interval`, 기본 10분)가 한국 날짜로 오늘과 내일에 대해 `ensureRooms`를 부른다
2. 날짜마다 새 트랜잭션에서 `room_generation_day`에 그날을 `ON CONFLICT DO NOTHING`으로 넣는다. 0행이면 다른 서버나 이전 주기에서 만든 날이므로 건너뛴다
3. 1행이면 그날 슬롯 중 `starts_at > now`인 것마다 방을 만든다: 제목 `인성 면접 HH:00`, `PERSONALITY`, 면접자·면접관 정원 2, `opens_at`은 그날 00:00
4. 방 생성이 실패하면 날짜 기록도 취소되어 다음 주기에 다시 시도한다

- 내일 방은 오늘 미리 만들어 두고 내일 00:00에 공개된다(목록과 상세는 `opens_at <= now`일 때만 보인다)
- 서버를 하루 중간에 처음 켜면 오늘은 남은 슬롯만 만든다
- 운영자가 취소한 슬롯은 다시 만들지 않는다. 운영자가 직접 등록한 방과 시작 시각이 겹쳐도 막지 않는다(`starts_at` 유니크 제약 없음)
- `room-generation.enabled=false`면 스케줄러가 켜지지 않는다. 테스트는 `DailyRoomGenerationService`를 직접 부른다

### 테스트

| 경우 | 기대 |
| --- | --- |
| 첫 실행 | 오늘과 내일 9개씩 18개, 정각 슬롯, 정원 2:2, 공개 00:00 |
| 같은 날 다시 실행 | 새로 만들지 않음 |
| 다음 날 실행 | 그다음 날 9개를 더 만듦 |
| 15:30 첫 실행 / 09:00 정각 실행 | 남은 슬롯만 / 09:00은 만들지 않음 |
| 운영자가 취소한 슬롯 | 다시 만들지 않음 |
| 운영자가 먼저 등록한 같은 시각 방 | 막지 않고 둘 다 있음 |
| 8개 스레드 동시 실행 | 18개만 만들어짐 |

## 시연용 자유방 (정책 RSV-12)

운영자가 관리자 페이지에서 만들고 시작하는 방이다. 예약 시각이 없고, 나머지는 이 문서의 정규방 규칙을 따른다. 아래는 다른 점만 적는다.

### 데이터 (Flyway V27)

| 컬럼 | 정규방 | 자유방 |
| --- | --- | --- |
| `schedule_type` | `REGULAR` | `ON_DEMAND` |
| `starts_at` | 예약 시각 | `NULL` |
| `opens_at` | 공개 시각 | 만든 시각. 바로 공개되고 대기실도 열린다 |
| `started_at` | `NULL` | 운영자가 시작한 시각. 시작 전 `NULL` |

`ck_interview_room_schedule_times`가 두 방식의 시각이 섞이지 않게 막는다. 부분 인덱스 `idx_interview_room_on_demand`(`starts_at IS NULL`)로 자유방만 찾는다. 정규방의 예약 마감, 인원 검사, 노쇼, 시각 알림 조회는 `starts_at`을 비교하므로 자유방이 빠진다([ADR-0066](../adr/0066-reservation-on-demand-room-without-start-time.md)).

### 상태와 시각

| 상태 | 조건. 위에서부터 먼저 맞는 것 |
| --- | --- |
| `CANCELED` | `canceled_at`이 있음 |
| `OPEN` | `started_at`이 없음 |
| `FINISHED` | `finished_at`이 있거나 `started_at + 30분`이 지남 |
| `IN_PROGRESS` | 그 밖 |

- 예정 종료는 `started_at + 30분`이다. 평가 마감과 결과 공개는 정규방처럼 예정 종료로 계산한다
- 정렬과 기간 조건은 대기실이 열리는 시각(`starts_at`, 자유방은 `opens_at`)을 쓴다. 바뀌지 않는 값이라 페이지를 넘기는 사이 면접이 시작돼도 순서가 그대로다

### 흐름

- **목록**: 오늘을 조회하면 끝나거나 취소되지 않은 자유방을 만든 날과 관계없이 맨 앞에 준다. 다른 날짜에는 주지 않는다
- **예약**: `OPEN`일 때 받는다. 서류와 면접권을 보지 않고 면접권을 쓰지 않는다. 회원 행을 잠근 뒤 끝나지 않은 다른 자유방의 예약이 있으면 `ALREADY_RESERVED`다
- **본인 취소와 방 취소**: 방 행을 잠그고 `started_at`이 없을 때만 받는다. `ATTENDED`도 함께 취소하고 환불은 없다
- **시작**(`POST /api/v1/admin/interview-rooms/{roomId}/start`): 방 행을 잠그고, 탈퇴 회원을 뺀 면접자와 면접관 예약이 각 1건 이상이면 `started_at`과 감사 로그 `ROOM_START`를 저장한다. realtime은 대기실에서 `GetInterview`를 다시 불러 시작을 안다([ADR-0067](../adr/0067-room-poll-on-demand-room-while-waiting.md))
- **미출석 확정**: `FinishInterview`를 받은 트랜잭션에서 남은 `RESERVED`를 `NO_SHOW`로 바꾸고 `attendance_checked_at`을 남긴다. 보고가 없으면 노쇼 스케줄러가 `started_at + 31분`부터 확정한다. 경고와 방 취소는 없다
- **제외**: 인원 미달 자동 취소, 면접권 보상, 장애 보상, 참여 횟수, 받은 키워드와 좋아요 집계

테스트는 `OnDemandRoomApiTest`에 있다.

## 관련 결정

- [ADR-0006: 방 역할은 토큰에 넣지 않고 예약 데이터에서 받는다](../adr/0006-auth-room-role-from-reservation.md)
- [ADR-0036: 예약은 회원 행과 방 행을 이 순서로 잠그고 확인한다](../adr/0036-reservation-lock-member-then-room.md)
- [ADR-0038: 탈퇴한 회원의 예약은 취소하지 않고 자리 셈에서 뺀다](../adr/0038-reservation-skip-withdrawn-members-instead-of-canceling.md)
- [ADR-0039: 면접방 상태는 저장하지 않고 시각으로 계산한다](../adr/0039-reservation-derive-room-status-from-time.md)
- [ADR-0048: 방의 기준 시각 `starts_at`은 예약 시각(대기실 오픈)이고 방은 50분을 쓴다](../adr/0048-reservation-room-timeline-waiting-20-interview-30.md)
- [ADR-0049: 인원 미달 방은 스케줄러가 마감 뒤에 한 번 검사해 취소한다](../adr/0049-reservation-cancel-understaffed-rooms-with-scheduler.md)
- [ADR-0050: 하루 9개 방은 날짜 기록 테이블로 한 번만 만든다](../adr/0050-reservation-generate-daily-rooms-with-day-record.md)
- [ADR-0066: 자유방은 `starts_at`을 비우고 시작한 시각을 `started_at`에 저장한다](../adr/0066-reservation-on-demand-room-without-start-time.md)
- [ADR-0063: 면접권 증감을 내역으로 저장하고 잔액은 합으로 계산한다](../adr/0063-reservation-record-ticket-transactions.md)
