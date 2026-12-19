-- 3D 로비 전체 통합 월드 채팅 메시지 (docs/design/lobby.md, 정책 LOB-04 ~ LOB-07, MEM-13)
CREATE TABLE lobby_chat_message (
    id                      BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    sender_member_id        BIGINT        NOT NULL REFERENCES member (id),
    -- 1~200 확장 자소 클러스터, 글자당 코드 포인트 10개까지 (ADR-0025, VisibleText)
    text                    VARCHAR(2000) NOT NULL,
    -- 원본이 30일 만료 삭제되면 NULL로 정리한다 (LOB-06, LOB-07)
    reply_target_message_id BIGINT            NULL REFERENCES lobby_chat_message (id) ON DELETE SET NULL,
    -- AIP-155 멱등성 키
    request_id              UUID          NOT NULL,
    created_at              TIMESTAMPTZ   NOT NULL,
    CONSTRAINT uk_lobby_chat_message_request_id UNIQUE (request_id)
);

-- 최근 50건 조회(created_at DESC, id DESC) 및 30일 만료 삭제(created_at < cutoff)
CREATE INDEX idx_lobby_chat_message_created_at ON lobby_chat_message (created_at DESC, id DESC);
-- 30일 만료 삭제 시 ON DELETE SET NULL 역참조 스캔용 부분 색인
CREATE INDEX idx_lobby_chat_message_reply_target ON lobby_chat_message (reply_target_message_id)
    WHERE reply_target_message_id IS NOT NULL;
