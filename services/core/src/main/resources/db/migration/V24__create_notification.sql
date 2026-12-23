-- 인앱 알림 (docs/design/notification.md 「데이터」, 정책 NTF-01·02)
-- 문구와 방 제목·시각은 저장하지 않는다. 조회할 때 interview_room에서 읽는다
CREATE TABLE notification (
    id              BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    member_id       BIGINT      NOT NULL REFERENCES member (id),
    type            VARCHAR(30) NOT NULL,
    room_id         BIGINT      NOT NULL REFERENCES interview_room (id),
    -- 받는 사람의 예약
    reservation_id  BIGINT      NOT NULL REFERENCES reservation (id),
    -- 방 취소 알림만. 취소 사유는 방 행에 없어 만들 때 저장한다
    cancel_reason   VARCHAR(30),
    read_at         TIMESTAMPTZ,
    created_at      TIMESTAMPTZ NOT NULL,
    -- 한 사람은 방마다 유형별로 한 번만 받는다
    CONSTRAINT uk_notification_member_type_room UNIQUE (member_id, type, room_id),
    CONSTRAINT ck_notification_type CHECK (
        type IN ('RESERVATION_LOCKED', 'WAITING_ROOM_SOON', 'DOCUMENTS_ARRIVED', 'RESULT_ARRIVED', 'ROOM_CANCELED')),
    CONSTRAINT ck_notification_cancel_reason CHECK (
        (type = 'ROOM_CANCELED') = (cancel_reason IS NOT NULL) AND cancel_reason IN ('OPERATOR', 'UNDERSTAFFED'))
);

CREATE INDEX idx_notification_member ON notification (member_id, created_at DESC, id DESC);
-- 30일 지난 행 삭제
CREATE INDEX idx_notification_created_at ON notification (created_at);
