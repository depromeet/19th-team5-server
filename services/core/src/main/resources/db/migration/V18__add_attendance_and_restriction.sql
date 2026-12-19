-- 출석·노쇼·중도 이탈·종료 (docs/design/reservation.md 「면접 수명 주기」, 정책 INT-01, INT-08, INT-11, MEM-11)
ALTER TABLE reservation ADD COLUMN attended_at TIMESTAMPTZ;
ALTER TABLE reservation ADD COLUMN dropped_out_at TIMESTAMPTZ;

ALTER TABLE interview_room ADD COLUMN attendance_checked_at TIMESTAMPTZ;
ALTER TABLE interview_room ADD COLUMN finished_at TIMESTAMPTZ;

ALTER TABLE member ADD COLUMN restricted_until TIMESTAMPTZ;

-- 이 마이그레이션 전에 대기실이 열린 방은 출석을 기록할 길이 없었다. 벌점을 주지 않고 참여한 것으로 본다
UPDATE reservation v SET status = 'ATTENDED', attended_at = r.starts_at
FROM interview_room r
WHERE r.id = v.room_id AND r.starts_at <= now() AND v.status = 'RESERVED';

UPDATE interview_room SET attendance_checked_at = now() WHERE starts_at <= now();

-- 노쇼를 확정할 방을 시작 시각 순으로 찾는다. 확정한 방은 색인에서 빠진다
CREATE INDEX idx_interview_room_attendance_unchecked ON interview_room (starts_at)
    WHERE attendance_checked_at IS NULL;
