-- 로비 공지 (docs/design/lobby.md 「공지」, 정책 LOB-09)
CREATE TABLE notice (
    id         BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    -- 보이는 글자 1~50, 글자당 코드 포인트 10개까지 (VisibleText)
    title      VARCHAR(500)   NOT NULL,
    -- 보이는 글자 1~2,000, 줄바꿈 허용
    content    VARCHAR(20000) NOT NULL,
    -- 고정은 여러 건 가능하다. 배너는 고정된 공지 중 최신 1건이다
    pinned     BOOLEAN        NOT NULL DEFAULT FALSE,
    created_at TIMESTAMPTZ    NOT NULL,
    updated_at TIMESTAMPTZ    NOT NULL
);

-- 목록(created_at DESC, id DESC)과 배너(pinned DESC, created_at DESC, id DESC) 조회
CREATE INDEX idx_notice_created_at ON notice (created_at DESC, id DESC);
CREATE INDEX idx_notice_pinned_created_at ON notice (pinned DESC, created_at DESC, id DESC);
