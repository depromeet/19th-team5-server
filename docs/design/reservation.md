# 예약 설계

담당: 노을 | 최종 갱신: 2026-12-06

## 개요

core의 `reservation` 모듈이 면접방, 예약, 면접권, 개설 요청을 관리한다. 운영자가 면접방을 등록하고, 회원은 날짜별 방을 보고 면접자·면접관으로 예약한다. 방 안의 실시간 입장과 진행은 realtime이 맡는다([면접방 설계](room.md), [면접 진행 설계](interview.md)). 「참가 중인 예약」과 방 시각은 이 모듈이 [권한 설계](authz.md)에 넘겨 주는 사실이다.

입력으로 삼은 정책 (최신 원본은 노션 「MOING 정책 문서」와 「면접방·예약·운영자 API 명세」): COM-01·02, RSV-01~16, TKT-01~07, RST-01~05. 정책이 정하지 않아 개발에서 정한 값은 정책 문서에 「개발 임시값」으로 표시하고, 이 문서에는 컬럼, 계산 방법, 검사 위치만 적는다.

#43은 크기가 커서 네 번에 나눠 만든다. 이 문서도 그 순서로 절을 더한다.

| 순서 | 범위 | 상태 |
| --- | --- | --- |
| 1 | 면접방 테이블, 운영자 방 등록·취소, 방 목록·상세 | 이 문서 |
| 2 | 예약·취소, 내 예약, 면접권 (가입 때 2장 포함), 방 취소의 예약 취소·환불 | 다음 |
| 3 | 개설 요청과 이번 주 남은 횟수, 운영자 요청 목록·검토 | |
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
- 운영자 화면. API 계약만 둔다
- 방끼리 시간이 겹치는지 검사. 같은 시각에 방이 여러 개 있을 수 있다. 회원이 겹치는 방을 예약하지 못하게 하는 것은 예약 쪽(RSV-07)이다
- 개설 요청과 방 연결(`roomRequestId`). 순서 3에서 등록 API에 더한다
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

- 종료 시각(`endsAt`)은 저장하지 않고 `starts_at + 30분`으로 계산한다. 30분을 어디서부터 셀지(RUN-11)와 조기 종료(RUN-10)가 미정이라, 정해지면 계산 한 곳만 바꾼다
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
| `startsAt` | 지금보다 뒤 | 운영자 명세 |
| `intervieweeSeats`, `interviewerSeats` | 1~2 | RSV-03 |
| `opensAt` | 선택. `startsAt`보다 앞. 지난 시각이면 등록하자마자 공개된다 | RSV-02 |

- `opensAt`을 보내지 않으면 `startsAt`의 한국 날짜 오전 8시로 정한다. 그 시각이 `startsAt`보다 늦거나 같으면(시작이 오전 8시 이전) 전날 오전 8시다. 예: 12/3 07:00 시작 → 12/2 08:00 공개
- 글자 수는 [서류 설계](resume.md)「입력 규칙」과 같은 방식으로 센다. 방 제목은 운영자만 쓰므로 이모지 규칙은 두지 않는다

## 흐름

### 방 상태 계산

예: 방 31, 한국 시각 12/3 20:00 시작. 경계 시각은 뒤 상태에 넣는다.

| 상태 | 조건 (`now` 기준) | 방 31 |
| --- | --- | --- |
| (안 보임, 404) | `now < opens_at` | 공개 전 |
| `CANCELED` | `canceled_at`이 있음. 아래보다 먼저 본다 | |
| `OPEN` | `now < starts_at - 1시간` | ~ 19:00 |
| `LOCKED` | `now < starts_at - 15분` | 19:00 ~ 19:45 |
| `WAITING` | `now < starts_at` | 19:45 ~ 20:00 |
| `IN_PROGRESS` | `now < starts_at + 30분` | 20:00 ~ 20:30 |
| `FINISHED` | 그 뒤 | 20:30 ~ |

- `now`는 주입한 `Clock`으로 읽는다. 테스트에서 시각을 고정한다
- 계산은 한 함수에 둔다. 예약(순서 2)과 권한 검사가 같은 경계를 쓴다

### 방 목록

```
GET /api/v1/interview-rooms?role=INTERVIEWEE&date=2026-12-03
```

1. `date`를 한국 날짜로 읽는다. 없으면 오늘(한국 시각)
2. `starts_at`이 그날 한국 시각 00:00 이상, 다음 날 00:00 미만인 방을 찾는다
3. 공개됐고(`opens_at <= now`), 취소되지 않았고, `now < starts_at - 1시간`이고, 고른 역할에 남은 자리가 있는 방만 남긴다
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
  AND r.starts_at > :now + interval '1 hour'
GROUP BY r.id
ORDER BY r.starts_at, r.id;
```

- 남은 자리 = 정원 − 자리를 차지하는 예약 수. 0보다 작게 내려 주지 않는다
- 탈퇴한 회원의 예약은 자리를 차지하지 않는다 (ACC-13). 탈퇴해도 예약 행과 회원 행이 남으므로 세기 쿼리가 `member.status <> 'WITHDRAWN'`을 함께 본다. 탈퇴 때 예약을 취소하고 환불할지는 순서 2에서 정한다
- 구현은 쿼리를 둘로 나눈다. 방을 찾는 쿼리와, 찾은 방들의 예약 수를 방·역할별로 세는 쿼리다. 위 SQL은 의미를 보이는 한 쿼리 형태다
- `myReservationId`는 요청한 회원의 취소되지 않은 예약 ID다. 예약 API가 생기기 전까지는 항상 `null`이다
- 하루치 방은 많아야 수십 개라 페이지를 나누지 않는다

### 방 상세

- 공개 전이거나 없는 방은 404 `NOT_FOUND`. 둘을 구분하지 않는다
- 취소된 방은 200, `status: CANCELED`. 목록에는 안 나오지만 예약한 사람이 출입증에서 본다
- 시작 1시간 전이 지났거나 자리가 없는 방도 200이다. 상태와 남은 자리로 보여 준다

### 운영자 방 취소

1. 방 행을 `FOR UPDATE`로 잠근다. 없으면 404
2. 이미 취소됐으면 아무것도 하지 않고 204 (같은 요청을 다시 보내도 된다)
3. `now >= starts_at`이면 409 `RESERVATION_LOCKED`
4. `canceled_at = now`
5. (순서 2) 같은 트랜잭션에서 그 방의 예약을 `CANCELED`(`ROOM_CANCELED`)로 바꾸고 면접자에게 면접권을 돌려준다

- 1의 잠금은 순서 2의 예약과 같은 방 행에서 만나게 하려는 것이다. 예약이 어느 행을 어떤 순서로 잠그는지는 순서 2의 ADR에서 정하고, 취소도 그 순서를 따른다

## API

요청·응답 형식은 노션 「면접방 API 명세」와 「운영자 API 명세」를 따른다.

| Method | URL | 권한 | 성공 |
| --- | --- | --- | --- |
| GET | `/api/v1/interview-rooms` | `room:list` | 200 |
| GET | `/api/v1/interview-rooms/{roomId}` | `room:read` | 200 |
| POST | `/api/v1/admin/interview-rooms` | `room:create` | 201 |
| DELETE | `/api/v1/admin/interview-rooms/{roomId}` | `room:cancel` | 204 |

- 방 목록·상세는 로그인한 회원 누구나 본다. 온보딩 전 회원과 이용 제한 회원도 본다(예약 API 명세 「조회는 된다」). 탈퇴한 회원의 토큰은 401 `INVALID_TOKEN`
- 운영자 API는 `ADMIN` 역할이 아니면 403 `FORBIDDEN`
- 에러: 400 `INVALID_REQUEST`, 403 `FORBIDDEN`, 404 `NOT_FOUND`, 409 `RESERVATION_LOCKED`(시작한 방 취소). 새 에러 코드는 `RESERVATION_LOCKED` 하나다
- `POST` 응답에 `Location` 헤더는 넣지 않는다. 운영자 API에 방 단건 조회가 없다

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
| 시작 15분 전 정각, 시작 정각, 시작 30분 뒤 정각 | `WAITING`, `IN_PROGRESS`, `FINISHED` |
| 취소된 방, 시각과 무관 | `CANCELED` |
| `opensAt` 없음, 한국 시각 20:00 시작 / 07:00 시작 / 08:00 시작 | 같은 날 08:00 / 전날 08:00 / 전날 08:00 |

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
| 목록 | 공개 전, 취소됨, 시작 1시간 전 지남, 고른 역할 자리 없음 | 안 나온다 |
| 목록 | `role` 없음, 없는 `role`, `date` 형식 틀림 | 400 |
| 상세 | 공개 전 / 없는 ID | 둘 다 404, 본문 같음 |
| 상세 | 취소된 방 | 200, `CANCELED` |
| 취소 | 정상 / 다시 취소 | 204 / 204 |
| 취소 | 시작 시각 이후 | 409 `RESERVATION_LOCKED` |

## 관련 결정

- [ADR-0006: 방 역할은 토큰에 넣지 않고 예약 데이터에서 받는다](../adr/0006-auth-room-role-from-reservation.md)
- 예약과 방 취소의 잠금 순서: 순서 2에서 ADR로 남긴다
