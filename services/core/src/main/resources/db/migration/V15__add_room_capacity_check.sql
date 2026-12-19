-- 인원 미달 자동 취소 (docs/design/reservation.md 「인원 미달 자동 취소」, 정책 INT-04)
-- 예약 마감(시작 1시간 전) 뒤에 방 인원을 검사한 시각. NULL이면 아직 검사하지 않은 방이다.
-- 스케줄러가 같은 방을 매분 다시 검사하지 않게 하고, 서버가 꺼져 있던 동안 지난 마감도 따라잡게 한다
ALTER TABLE interview_room ADD COLUMN capacity_checked_at TIMESTAMPTZ;

-- 이미 마감이 지난 방은 검사한 것으로 본다. 이 마이그레이션 전에 마감된 방을 거꾸로 취소하지 않는다
UPDATE interview_room SET capacity_checked_at = starts_at - interval '1 hour'
WHERE starts_at - interval '1 hour' <= now();

-- 검사할 방을 시작 시각 순으로 찾는다. 취소되었거나 검사를 마친 방은 색인에서 빠진다
CREATE INDEX idx_interview_room_capacity_unchecked ON interview_room (starts_at)
    WHERE canceled_at IS NULL AND capacity_checked_at IS NULL;
