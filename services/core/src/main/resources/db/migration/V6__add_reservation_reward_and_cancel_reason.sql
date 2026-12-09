-- 예약과 면접권 (docs/design/reservation.md 「예약과 면접권」, ADR-0037)

-- 면접관이 평가표 제출 조건을 마쳐 면접권 1장을 받은 시각. 면접관 예약 행에만 값이 들어간다.
-- 면접권 잔액은 저장하지 않고 예약 행에서 계산한다. 지급 코드는 평가표 PR에서 만든다
ALTER TABLE reservation ADD COLUMN rewarded_at TIMESTAMPTZ;
ALTER TABLE reservation
    ADD CONSTRAINT ck_reservation_rewarded CHECK (rewarded_at IS NULL OR role = 'INTERVIEWER');

-- 취소 사유는 두 값뿐이다. MEMBER는 본인 취소, ROOM_CANCELED는 운영자·인원 미달로 방이 취소된 것이다.
-- V4의 ck_reservation_cancel_reason은 「CANCELED ⇔ 사유 있음」만 본다. 사유가 NULL이면 이 제약은 통과한다
ALTER TABLE reservation
    ADD CONSTRAINT ck_reservation_cancel_reason_value CHECK (cancel_reason IN ('MEMBER', 'ROOM_CANCELED'));
