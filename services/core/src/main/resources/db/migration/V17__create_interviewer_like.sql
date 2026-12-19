-- 면접자가 면접관에게 보내는 좋아요 (docs/design/like.md 「데이터」)
-- 평가표처럼 회원이 아니라 예약 쌍에 건다. 탈퇴해도 행은 남긴다
CREATE TABLE interviewer_like (
    id                         BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    interviewee_reservation_id BIGINT      NOT NULL REFERENCES reservation (id),
    interviewer_reservation_id BIGINT      NOT NULL REFERENCES reservation (id),
    created_at                 TIMESTAMPTZ NOT NULL,
    CONSTRAINT uk_interviewer_like_pair UNIQUE (interviewee_reservation_id, interviewer_reservation_id),
    CONSTRAINT ck_interviewer_like_distinct CHECK (interviewee_reservation_id <> interviewer_reservation_id)
);

-- 면접관이 받은 좋아요 수를 셀 때 쓴다
CREATE INDEX ix_interviewer_like_interviewer ON interviewer_like (interviewer_reservation_id);
