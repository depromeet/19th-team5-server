-- 면접 중 실시간으로 출제한 질문 (docs/design/core-grpc.md, docs/design/evaluation.md, 정책 INT-09, INT-14, EVL-03)
-- V9 interview_question(면접 전 준비 질문)과 분리한다. 평가표·준비 질문·좋아요처럼 예약 쌍에 건다
CREATE TABLE asked_question (
    id                         BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    interviewer_reservation_id BIGINT        NOT NULL REFERENCES reservation (id),
    interviewee_reservation_id BIGINT        NOT NULL REFERENCES reservation (id),
    -- 1~200 확장 자소 클러스터, 글자당 코드 포인트 10개까지 (ADR-0025, VisibleText)
    text                       VARCHAR(2000) NOT NULL,
    asked_at                   TIMESTAMPTZ   NOT NULL,
    -- AIP-155 멱등성 키
    request_id                 UUID          NOT NULL,
    created_at                 TIMESTAMPTZ   NOT NULL,
    CONSTRAINT uk_asked_question_request_id UNIQUE (request_id),
    CONSTRAINT ck_asked_question_distinct CHECK (interviewer_reservation_id <> interviewee_reservation_id)
);

-- 결과 봉투가 면접자 예약 기준으로 출제 시각 순으로 읽는다
CREATE INDEX idx_asked_question_interviewee ON asked_question (interviewee_reservation_id, asked_at, id);
