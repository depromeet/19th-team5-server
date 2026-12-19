-- 경력 구분은 선택 입력이다 (정책 MEM-01, MEM-06, 2026-12-17)
-- 온보딩에서 닉네임과 아바타를 먼저 정하고, 서류·경력 등록을 건너뛰면 경력 구분은 비어 있다. 나중에 프로필 변경으로 정할 수 있다
-- 닉네임과 아바타는 함께 있거나 함께 없다 (ADR-0022). 경력 구분은 이 짝에서 빠진다
ALTER TABLE member DROP CONSTRAINT ck_member_profile;
ALTER TABLE member ADD CONSTRAINT ck_member_profile CHECK ((nickname IS NULL) = (avatar_id IS NULL));
