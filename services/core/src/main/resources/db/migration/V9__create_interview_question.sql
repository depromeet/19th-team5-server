-- 면접관이 면접자 한 명을 위해 준비한 질문 (docs/design/question.md)
-- 회원이 아니라 예약 쌍에 건다. 면접관마다 같은 면접자에게 각자 질문 목록을 가진다
-- 저장은 목록 전체를 지우고 다시 넣는 방식이라 행을 고치지 않는다
CREATE TABLE interview_question (
    id                         BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    interviewer_reservation_id BIGINT       NOT NULL REFERENCES reservation (id),
    interviewee_reservation_id BIGINT       NOT NULL REFERENCES reservation (id),
    -- 화면에 보이는 순서. 0부터 빈틈없이 이어진다
    position                   INT          NOT NULL,
    -- 질문 200글자, 질문 의도 200글자, 모범 답변 방향 500글자. 글자당 코드 포인트 10개까지 (ADR-0025와 같은 계산)
    question                   VARCHAR(2000) NOT NULL,
    intent                     VARCHAR(2000) NOT NULL,
    answer_guide               VARCHAR(5000),
    created_at                 TIMESTAMPTZ  NOT NULL,
    CONSTRAINT uk_interview_question_position UNIQUE (interviewer_reservation_id, interviewee_reservation_id, position),
    CONSTRAINT ck_interview_question_distinct CHECK (interviewer_reservation_id <> interviewee_reservation_id),
    CONSTRAINT ck_interview_question_position CHECK (position >= 0)
);

-- 결과 봉투와 내 질문 보관함이 면접관 예약 기준으로 모을 때 쓴다 (unique 인덱스가 앞 두 열을 덮는다)
CREATE INDEX idx_interview_question_interviewee ON interview_question (interviewee_reservation_id);
