-- 서비스 평가 (정책 EVL-04, docs/design/service-review.md). 제출한 평가만 저장한다
CREATE TABLE service_review (
    id         BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    member_id  BIGINT      NOT NULL REFERENCES member (id),
    milestone  INT         NOT NULL,
    rating     SMALLINT    NOT NULL,
    comment    VARCHAR(1000),
    created_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT uk_service_review_member_milestone UNIQUE (member_id, milestone),
    CONSTRAINT ck_service_review_milestone CHECK (milestone >= 1),
    CONSTRAINT ck_service_review_rating CHECK (rating BETWEEN 1 AND 5)
);
