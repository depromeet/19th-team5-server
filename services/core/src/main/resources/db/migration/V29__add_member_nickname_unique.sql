-- 닉네임은 회원끼리 겹칠 수 없다 (MEM-04, ADR-0070). NULL(온보딩 전, 탈퇴)은 여러 행이어도 된다.
-- 이미 겹치는 닉네임이 있으면 이 마이그레이션은 실패한다. 남의 닉네임을 자동으로 바꾸지 않는다.
ALTER TABLE member ADD CONSTRAINT uk_member_nickname UNIQUE (nickname);
