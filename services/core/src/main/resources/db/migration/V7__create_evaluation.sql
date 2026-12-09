-- 면접관이 면접자 한 명에게 내는 평가표 (docs/design/evaluation.md 「데이터」)
-- 회원이 아니라 예약 쌍에 건다. 탈퇴해도 평가표는 남는다 (ACC-13)
CREATE TABLE evaluation (
    id                         BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    interviewer_reservation_id BIGINT       NOT NULL REFERENCES reservation (id),
    interviewee_reservation_id BIGINT       NOT NULL REFERENCES reservation (id),
    -- 한 줄 평. 100글자, 글자당 코드 포인트 10개까지 (ADR-0025와 같은 계산). 없으면 NULL
    comment                    VARCHAR(1000),
    created_at                 TIMESTAMPTZ  NOT NULL,
    CONSTRAINT uk_evaluation_pair UNIQUE (interviewer_reservation_id, interviewee_reservation_id),
    CONSTRAINT ck_evaluation_distinct CHECK (interviewer_reservation_id <> interviewee_reservation_id)
);

-- 결과 봉투가 면접자 예약 하나의 평가표를 모을 때 쓴다
CREATE INDEX idx_evaluation_interviewee ON evaluation (interviewee_reservation_id);

-- 키워드 코드 하나는 좋았던 점·개선점 중 한 그룹에만 속하므로 그룹은 저장하지 않는다.
-- 코드는 CHECK로 막지 않고 코드의 enum이 막는다. 목록이 바뀔 때마다 마이그레이션을 거치지 않으려는 것이다
CREATE TABLE evaluation_keyword (
    evaluation_id BIGINT      NOT NULL REFERENCES evaluation (id) ON DELETE CASCADE,
    code          VARCHAR(40) NOT NULL,
    PRIMARY KEY (evaluation_id, code)
);
