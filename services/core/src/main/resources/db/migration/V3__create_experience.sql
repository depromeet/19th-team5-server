-- 경험·경력 서류 (docs/design/resume.md 「데이터」)

-- 회원 한 명이 여러 개를 가진다. 개수 제한은 없다 (ONB-07)
-- 탈퇴하면 탈퇴 트랜잭션이 직접 지운다. 회원 행은 남으므로 ON DELETE CASCADE로 지울 수 없다 (ADR-0024, ADR-0035)
CREATE TABLE experience (
    id          BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    member_id   BIGINT        NOT NULL REFERENCES member (id),
    -- 글자 수(50, 30, 700)는 서버가 보이는 글자로 센다. 컬럼은 코드 포인트 상한이다: 글자 수 × 글자당 10 (ADR-0025와 같은 계산)
    title       VARCHAR(500)  NOT NULL,
    role        VARCHAR(300)  NOT NULL,
    description VARCHAR(7000) NOT NULL,
    -- 월 단위 값. 그 달 1일로 저장하고 API에서는 YYYY-MM으로 주고받는다
    start_month DATE          NOT NULL,
    -- NULL이면 재직 중
    end_month   DATE,
    created_at  TIMESTAMPTZ   NOT NULL,
    updated_at  TIMESTAMPTZ   NOT NULL,
    CONSTRAINT ck_experience_start_month CHECK (EXTRACT(DAY FROM start_month) = 1),
    CONSTRAINT ck_experience_end_month
        CHECK (end_month IS NULL OR (EXTRACT(DAY FROM end_month) = 1 AND end_month >= start_month))
);

-- 목록 조회(최근 시작 월 먼저, 같은 달이면 나중에 등록한 것 먼저)와 탈퇴 삭제가 쓴다
CREATE INDEX idx_experience_member ON experience (member_id, start_month DESC, id DESC);
