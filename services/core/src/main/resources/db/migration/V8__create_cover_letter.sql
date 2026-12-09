-- 자기소개서 서류 (docs/design/resume.md 「cover_letter」)

-- 회원 한 명이 여러 개를 가진다. 개수 제한은 없다
-- 탈퇴하면 탈퇴 트랜잭션이 직접 지운다. 회원 행은 남으므로 ON DELETE CASCADE로 지울 수 없다 (ADR-0024, ADR-0035)
CREATE TABLE cover_letter (
    id         BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    member_id  BIGINT         NOT NULL REFERENCES member (id),
    -- 글자 수(50, 1500)는 서버가 보이는 글자로 센다. 컬럼은 코드 포인트 상한이다: 글자 수 × 글자당 10 (ADR-0025와 같은 계산)
    title      VARCHAR(500)   NOT NULL,
    content    VARCHAR(15000) NOT NULL,
    created_at TIMESTAMPTZ    NOT NULL,
    updated_at TIMESTAMPTZ    NOT NULL
);

-- 목록 조회(나중에 등록한 것 먼저)와 탈퇴 삭제가 쓴다
CREATE INDEX idx_cover_letter_member ON cover_letter (member_id, id DESC);
