-- 운영자 작업 (docs/design/admin.md, ADR-0064)

-- 방 취소 사유. 이미 취소된 방은 시각으로 구분한다. 운영자는 예약 시각 전에만 취소하고,
-- 마감 검사의 취소는 canceled_at과 capacity_checked_at에 같은 시각을 쓴다
ALTER TABLE interview_room ADD COLUMN cancel_reason VARCHAR(20);
UPDATE interview_room
SET cancel_reason = CASE
    WHEN canceled_at < starts_at AND canceled_at IS DISTINCT FROM capacity_checked_at THEN 'OPERATOR'
    ELSE 'UNDERSTAFFED'
END
WHERE canceled_at IS NOT NULL;
ALTER TABLE interview_room
    ADD CONSTRAINT ck_interview_room_cancel_reason CHECK (
        (canceled_at IS NULL) = (cancel_reason IS NULL) AND cancel_reason IN ('OPERATOR', 'UNDERSTAFFED'));
-- 알림은 방의 사유를 읽는다. 이 컬럼을 쓰는 ck_notification_cancel_reason도 함께 지워진다
ALTER TABLE notification DROP COLUMN cancel_reason;

-- 운영자 지급·회수. 장애 보상 지급은 예약을 함께 적는다
ALTER TABLE ticket_transaction DROP CONSTRAINT ck_ticket_transaction_amount;
ALTER TABLE ticket_transaction
    ADD CONSTRAINT ck_ticket_transaction_amount CHECK (
        CASE type
            WHEN 'CARRYOVER'       THEN reservation_id IS NULL
            WHEN 'SIGNUP'          THEN amount > 0 AND reservation_id IS NULL
            WHEN 'RESERVE'         THEN amount = -1 AND reservation_id IS NOT NULL
            WHEN 'REFUND'          THEN amount = 1 AND reservation_id IS NOT NULL
            WHEN 'REFUND_REVERSAL' THEN amount = -1 AND reservation_id IS NOT NULL
            WHEN 'REWARD'          THEN amount = 1 AND reservation_id IS NOT NULL
            WHEN 'ADMIN_GRANT'     THEN amount > 0
            WHEN 'ADMIN_REVOKE'    THEN amount < 0 AND reservation_id IS NULL
            ELSE FALSE
        END);

-- 운영자가 지운 메시지. 행은 30일 만료 때 지운다 (OPS-06)
ALTER TABLE lobby_chat_message ADD COLUMN deleted_at TIMESTAMPTZ;

CREATE TABLE audit_log (
    id              BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    admin_id        BIGINT      NOT NULL REFERENCES member (id),
    action          VARCHAR(30) NOT NULL,
    -- 대상 회원. 메시지 삭제는 작성자
    member_id       BIGINT      REFERENCES member (id),
    room_id         BIGINT      REFERENCES interview_room (id),
    -- 공지와 메시지는 행이 지워지므로 외래 키를 걸지 않고, 알아볼 값을 함께 적는다
    notice_id       BIGINT,
    notice_title    VARCHAR(500),
    chat_message_id BIGINT,
    chat_sent_at    TIMESTAMPTZ,
    -- 보이는 글자 1~200, 글자당 코드 포인트 10개까지 (VisibleText). 대상 회원이 탈퇴하면 NULL
    reason          VARCHAR(2000),
    -- [{ "field": "ticketBalance", "before": 2, "after": 3 }]
    changes         JSONB       NOT NULL,
    request_id      UUID,
    created_at      TIMESTAMPTZ NOT NULL,
    CONSTRAINT uk_audit_log_request_id UNIQUE (request_id)
);
CREATE INDEX idx_audit_log_created_at ON audit_log (created_at DESC, id DESC);
CREATE INDEX idx_audit_log_member ON audit_log (member_id, created_at DESC, id DESC) WHERE member_id IS NOT NULL;
-- 장애 보상은 방마다 한 번이다 (OPS-02)
CREATE UNIQUE INDEX uk_audit_log_compensation ON audit_log (room_id, member_id) WHERE action = 'OUTAGE_COMPENSATE';
