-- 시연용 자유방 (docs/design/reservation.md). 운영자가 직접 시작하므로 예약 시각이 없고 시작한 시각을 저장한다
ALTER TABLE interview_room
    ADD COLUMN schedule_type VARCHAR(20) NOT NULL DEFAULT 'REGULAR',
    ADD COLUMN started_at    TIMESTAMPTZ,
    ALTER COLUMN starts_at   DROP NOT NULL;

ALTER TABLE interview_room
    DROP CONSTRAINT ck_interview_room_opens,
    ADD CONSTRAINT ck_interview_room_schedule_type
        CHECK (schedule_type IN ('REGULAR', 'ON_DEMAND')),
    ADD CONSTRAINT ck_interview_room_schedule_times CHECK (
        (schedule_type = 'REGULAR' AND starts_at IS NOT NULL AND opens_at < starts_at AND started_at IS NULL)
        OR
        (schedule_type = 'ON_DEMAND' AND starts_at IS NULL AND (started_at IS NULL OR opens_at <= started_at))
    );

-- 자유방은 몇 개뿐이라 목록, 1인 1개 검사, 노쇼 확정이 이 색인으로 자유방만 읽는다
CREATE INDEX idx_interview_room_on_demand ON interview_room (id) WHERE starts_at IS NULL;
