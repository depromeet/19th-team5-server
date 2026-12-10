-- 포트폴리오 PDF 메타데이터 (docs/design/resume.md 「포트폴리오」, ADR-0043)

-- 파일은 S3에 있고 여기에는 메타데이터만 둔다. 시작하면 PENDING 행이 생기고 완료를 확인하면 COMPLETE가 된다
-- 탈퇴하면 탈퇴 트랜잭션이 직접 지운다. 회원 행은 남으므로 ON DELETE CASCADE로 지울 수 없다 (ADR-0024, ADR-0035)
CREATE TABLE portfolio (
    id           BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    member_id    BIGINT       NOT NULL REFERENCES member (id),
    -- 화면에 보이는 이름. 객체 키에는 쓰지 않는다
    file_name    VARCHAR(255) NOT NULL,
    -- 시작 때 선언한 크기. 완료 때 S3 객체의 실제 크기와 같은지 확인한다
    size_bytes   BIGINT       NOT NULL,
    -- portfolios/{memberId}/{uuid}.pdf
    object_key   VARCHAR(200) NOT NULL UNIQUE,
    status       VARCHAR(16)  NOT NULL,
    -- PENDING이 정리 대상이 되는 시각
    expires_at   TIMESTAMPTZ  NOT NULL,
    created_at   TIMESTAMPTZ  NOT NULL,
    -- COMPLETE일 때만 값이 있다. API의 uploadedAt
    completed_at TIMESTAMPTZ,
    CONSTRAINT ck_portfolio_status CHECK (status IN ('PENDING', 'COMPLETE')),
    CONSTRAINT ck_portfolio_completed_at CHECK ((status = 'COMPLETE') = (completed_at IS NOT NULL))
);

-- 개수 세기, 목록, 탈퇴 삭제가 쓴다
CREATE INDEX idx_portfolio_member ON portfolio (member_id, status, id DESC);
