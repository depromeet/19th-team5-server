-- 면접방 개설 요청 (docs/design/reservation.md 「개설 요청」)
-- 회원이 요청하면 운영자가 검토한 뒤 방을 등록한다. 요청 즉시 예약 가능한 방이 만들어지지는 않는다
CREATE TABLE room_request (
    id         BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    member_id  BIGINT        NOT NULL REFERENCES member (id),
    -- 글자 수는 서버가 보이는 글자로 센다. 컬럼은 코드 포인트 상한이다: 글자 수 × 글자당 10 (ADR-0025와 같은 계산)
    title      VARCHAR(300)  NOT NULL,
    starts_at  TIMESTAMPTZ   NOT NULL,
    reason     VARCHAR(1000) NOT NULL,
    status     VARCHAR(20)   NOT NULL,
    -- 요청으로 방을 만들면 그 방. status가 OPENED일 때만 있다
    room_id    BIGINT REFERENCES interview_room (id),
    created_at TIMESTAMPTZ   NOT NULL,
    updated_at TIMESTAMPTZ   NOT NULL,
    CONSTRAINT ck_room_request_status CHECK (status IN ('RECEIVED', 'IN_REVIEW', 'OPENED')),
    CONSTRAINT ck_room_request_room CHECK ((status = 'OPENED') = (room_id IS NOT NULL))
);

-- 한 방은 요청 하나에서만 만들어진다
CREATE UNIQUE INDEX uk_room_request_room ON room_request (room_id) WHERE room_id IS NOT NULL;

-- 이번 주 접수 수는 회원별로 주 시작 이후 행을 센다
CREATE INDEX idx_room_request_member_created ON room_request (member_id, created_at);

-- 운영자 목록은 오래된 순이다
CREATE INDEX idx_room_request_created ON room_request (created_at, id);
