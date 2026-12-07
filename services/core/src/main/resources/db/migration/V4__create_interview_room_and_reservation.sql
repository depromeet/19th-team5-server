-- 면접방과 예약 (docs/design/reservation.md 「데이터」)

-- 운영자가 등록한다 (RSV-01). 방 상태(OPEN·LOCKED·WAITING·IN_PROGRESS·FINISHED)는 저장하지 않고
-- starts_at과 요청 시각으로 계산한다. 저장하는 상태는 운영자 취소(canceled_at) 하나다
-- 종료 시각은 저장하지 않는다. starts_at + 30분으로 계산한다 (RUN-10·RUN-11이 정해지면 바뀔 수 있다)
CREATE TABLE interview_room (
    id                BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    -- 30글자는 서버가 보이는 글자로 센다. 컬럼은 코드 포인트 상한이다: 글자 수 × 글자당 10 (ADR-0025와 같은 계산)
    title             VARCHAR(300) NOT NULL,
    -- 지금은 인성면접만 있다 (RSV-04)
    room_type         VARCHAR(20)  NOT NULL,
    starts_at         TIMESTAMPTZ  NOT NULL,
    -- 목록에 보이기 시작하는 시각. 운영자가 정하지 않으면 시작 날 한국 시각 08:00 (RSV-02)
    opens_at          TIMESTAMPTZ  NOT NULL,
    -- 역할별 정원. 각 최대 2명 (RSV-03)
    interviewee_seats SMALLINT     NOT NULL,
    interviewer_seats SMALLINT     NOT NULL,
    -- NULL이 아니면 취소된 방. 행은 지우지 않는다. 예약한 사람이 내 예약에서 취소된 방을 본다
    canceled_at       TIMESTAMPTZ,
    created_at        TIMESTAMPTZ  NOT NULL,
    updated_at        TIMESTAMPTZ  NOT NULL,
    CONSTRAINT ck_interview_room_type CHECK (room_type IN ('PERSONALITY')),
    CONSTRAINT ck_interview_room_seats
        CHECK (interviewee_seats BETWEEN 1 AND 2 AND interviewer_seats BETWEEN 1 AND 2),
    CONSTRAINT ck_interview_room_opens CHECK (opens_at < starts_at)
);

-- 날짜별 목록은 하루치 starts_at 범위로 찾는다
CREATE INDEX idx_interview_room_starts_at ON interview_room (starts_at);

-- 회원 한 명이 방 하나에 한 역할로 자리를 잡은 것. 이번에는 남은 자리 계산에 쓸 테이블만 만든다
-- 예약 API, 면접권, 잠금은 #43의 다음 PR에서 정한다
CREATE TABLE reservation (
    id            BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    room_id       BIGINT      NOT NULL REFERENCES interview_room (id),
    member_id     BIGINT      NOT NULL REFERENCES member (id),
    role          VARCHAR(20) NOT NULL,
    -- CANCELED가 아닌 예약(RESERVED, ATTENDED, NO_SHOW)이 자리를 차지한다. 노쇼도 자리를 비워 주지 않는다
    status        VARCHAR(20) NOT NULL,
    -- 취소된 예약만 사유가 있다. 사유 값(본인 취소, 방 취소 ROOM_CANCELED 등)은 예약 PR에서 정한다
    cancel_reason VARCHAR(20),
    created_at    TIMESTAMPTZ NOT NULL,
    updated_at    TIMESTAMPTZ NOT NULL,
    CONSTRAINT ck_reservation_role CHECK (role IN ('INTERVIEWEE', 'INTERVIEWER')),
    CONSTRAINT ck_reservation_status CHECK (status IN ('RESERVED', 'CANCELED', 'ATTENDED', 'NO_SHOW')),
    CONSTRAINT ck_reservation_cancel_reason CHECK ((status = 'CANCELED') = (cancel_reason IS NOT NULL))
);

-- 한 방에서 한 회원은 취소되지 않은 예약이 하나다. 취소한 뒤 다시 예약하면 새 행이 생긴다 (authz.md 「참가 중인 예약」)
CREATE UNIQUE INDEX uk_reservation_room_member ON reservation (room_id, member_id) WHERE status <> 'CANCELED';
-- 내 예약 목록
CREATE INDEX idx_reservation_member ON reservation (member_id);
