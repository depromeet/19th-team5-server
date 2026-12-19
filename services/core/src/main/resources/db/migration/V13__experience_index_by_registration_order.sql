-- 경험/경력 목록은 정렬 없이 등록한 순서(id 오름차순)로 보여준다 (정책 DOC-02, 2026-12-17)
-- 목록 조회와 탈퇴 삭제가 이 인덱스를 쓴다
DROP INDEX idx_experience_member;
CREATE INDEX idx_experience_member ON experience (member_id, id);
