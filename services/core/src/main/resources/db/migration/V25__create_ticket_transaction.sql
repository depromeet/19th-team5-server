-- 면접권 증감 내역 (docs/design/reservation.md 「면접권」, ADR-0063). 잔액은 amount의 합이다
CREATE TABLE ticket_transaction (
    id             BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    member_id      BIGINT      NOT NULL REFERENCES member (id),
    type           VARCHAR(20) NOT NULL,
    amount         INTEGER     NOT NULL,
    -- 예약 때문에 바뀐 경우만. 관련 방은 이 예약에서 읽는다
    reservation_id BIGINT      REFERENCES reservation (id),
    created_at     TIMESTAMPTZ NOT NULL,
    -- 한 예약에 환불이나 보상이 두 번 들어가지 않는다
    CONSTRAINT uk_ticket_transaction_reservation_type UNIQUE (reservation_id, type),
    CONSTRAINT ck_ticket_transaction_amount CHECK (
        CASE type
            WHEN 'CARRYOVER'       THEN reservation_id IS NULL
            WHEN 'SIGNUP'          THEN amount > 0 AND reservation_id IS NULL
            WHEN 'RESERVE'         THEN amount = -1 AND reservation_id IS NOT NULL
            WHEN 'REFUND'          THEN amount = 1 AND reservation_id IS NOT NULL
            WHEN 'REFUND_REVERSAL' THEN amount = -1 AND reservation_id IS NOT NULL
            WHEN 'REWARD'          THEN amount = 1 AND reservation_id IS NOT NULL
            ELSE FALSE
        END)
);
CREATE INDEX idx_ticket_transaction_member ON ticket_transaction (member_id, id DESC);

-- 이미 가입한 회원의 잔액을 한 줄로 옮긴다. 지금까지의 계산식과 같다 (가입 2장 - 취소되지 않은 면접자 예약 + 보상)
INSERT INTO ticket_transaction (member_id, type, amount, created_at)
SELECT m.id, 'CARRYOVER',
       2 - count(v.id) FILTER (WHERE v.role = 'INTERVIEWEE' AND v.status <> 'CANCELED')
         + count(v.id) FILTER (WHERE v.rewarded_at IS NOT NULL),
       now()
FROM member m LEFT JOIN reservation v ON v.member_id = m.id
WHERE m.status <> 'WITHDRAWN'
GROUP BY m.id;
