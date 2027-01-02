-- 질문별 답변 녹음 메타데이터 (docs/design/answer-recording.md, ADR-0071). 파일은 S3에 있다
-- 탈퇴하면 탈퇴 트랜잭션이 직접 지운다
CREATE TABLE answer_recording (
    asked_question_id BIGINT       PRIMARY KEY REFERENCES asked_question (id),
    object_key        VARCHAR(200) NOT NULL,
    content_type      VARCHAR(32)  NOT NULL,
    -- 시작 때 선언한 크기. 완료 때 S3 객체의 실제 크기와 같은지 확인한다
    size_bytes        BIGINT       NOT NULL,
    duration_seconds  INTEGER      NOT NULL,
    status            VARCHAR(16)  NOT NULL,
    expires_at        TIMESTAMPTZ  NOT NULL,
    created_at        TIMESTAMPTZ  NOT NULL,
    completed_at      TIMESTAMPTZ,
    CONSTRAINT uk_answer_recording_object_key UNIQUE (object_key),
    CONSTRAINT ck_answer_recording_status CHECK (status IN ('PENDING', 'COMPLETE')),
    CONSTRAINT ck_answer_recording_completed_at CHECK ((status = 'COMPLETE') = (completed_at IS NOT NULL))
);
