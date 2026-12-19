-- 하루 9개 방 자동 생성 (docs/design/reservation.md 「하루 방 자동 생성」, 정책 RSV-04)
-- 방을 만든 날을 기록한다. 같은 날을 두 번 만들지 않게 하고, 운영자가 지운(취소한) 슬롯을 다시 만들지 않게 한다.
-- 운영자가 직접 등록한 방과는 겹쳐도 상관없다 (방 시작 시각에 유니크 제약을 두지 않는다)
CREATE TABLE room_generation_day (
    day          DATE        PRIMARY KEY,
    generated_at TIMESTAMPTZ NOT NULL
);
