-- 약관 동의 기록 (docs/design/auth.md 「가입 동의」)
-- 동의 1건 = 1행. 처리방침이 개정돼 다시 동의하면 기존 행을 고치지 않고 새 버전의 행을 추가한다
-- 본문은 DB에 두지 않는다. term_version은 repo의 terms/<종류>/<버전>.md 파일명과 같다
CREATE TABLE member_term_agreement (
    id           BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    member_id    BIGINT      NOT NULL REFERENCES member (id),
    term_type    VARCHAR(20) NOT NULL,
    -- 시행일(2026-12-19)
    term_version VARCHAR(10) NOT NULL,
    agreed_at    TIMESTAMPTZ NOT NULL,
    CONSTRAINT uk_member_term_agreement UNIQUE (member_id, term_type, term_version),
    CONSTRAINT ck_member_term_agreement_type CHECK (term_type IN ('PRIVACY'))
);
