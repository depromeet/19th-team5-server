-- 이메일 인증코드와 검증 토큰 (docs/design/auth.md 「이메일 인증」, ADR-0055, 정책 AUTH-04)
-- 이메일·용도마다 한 행이다. 새 코드를 보내면 같은 행을 덮어쓴다.
-- 코드는 서버 비밀값을 쓴 HMAC-SHA256, 검증 토큰은 SHA-256 해시(16진수 64자)로만 저장한다.
CREATE TABLE email_verification (
    id               BIGSERIAL PRIMARY KEY,
    email            VARCHAR(254) NOT NULL,
    purpose          VARCHAR(20)  NOT NULL,
    code_hash        VARCHAR(64)  NOT NULL,
    code_expires_at  TIMESTAMPTZ  NOT NULL,
    -- 현재 코드에서 틀린 횟수. 코드를 다시 보내면 0이 된다
    failed_attempts  INTEGER      NOT NULL DEFAULT 0,
    last_sent_at     TIMESTAMPTZ  NOT NULL,
    -- 일일 발송 한도를 세는 KST 날짜와 그날의 발송 횟수
    send_day         DATE         NOT NULL,
    send_count_today INTEGER      NOT NULL,
    -- 코드 확인에 성공하면 채우고, 가입·재설정이 쓰면 비운다 (일회용)
    token_hash       VARCHAR(64),
    token_expires_at TIMESTAMPTZ,
    CONSTRAINT uq_email_verification_email_purpose UNIQUE (email, purpose),
    CONSTRAINT ck_email_verification_purpose CHECK (purpose IN ('SIGNUP', 'PASSWORD_RESET'))
);

CREATE UNIQUE INDEX uq_email_verification_token_hash ON email_verification (token_hash) WHERE token_hash IS NOT NULL;
CREATE INDEX idx_email_verification_last_sent_at ON email_verification (last_sent_at);
