-- 회원 기본 프로필 (docs/design/member.md 「데이터」)

-- 탈퇴하면 이메일과 비밀번호 해시를 지운다 (ADR-0024). 탈퇴가 아니면 둘 다 있어야 한다
ALTER TABLE member ALTER COLUMN email DROP NOT NULL;
ALTER TABLE member ALTER COLUMN password_hash DROP NOT NULL;
ALTER TABLE member ADD CONSTRAINT ck_member_credentials
    CHECK (status = 'WITHDRAWN' OR (email IS NOT NULL AND password_hash IS NOT NULL));

-- 6자는 서버가 보이는 글자로 센다. 컬럼은 코드 포인트 상한이다: 6자 × 글자당 10 (ADR-0025)
ALTER TABLE member ADD COLUMN nickname VARCHAR(60);
-- 아바타는 2종. 이미지는 프론트가 ID로 그린다
ALTER TABLE member ADD COLUMN avatar_id SMALLINT;
-- 사용자가 고른 칸. 기준이 바뀌면 값을 고치지 않고 새 값을 더한다 (ADR-0023)
ALTER TABLE member ADD COLUMN career_level VARCHAR(20);
-- 노쇼 경고 횟수. 쌓는 규칙은 예약 설계에서 정한다
ALTER TABLE member ADD COLUMN warning_count INT NOT NULL DEFAULT 0;

-- 프로필은 온보딩에서 한 번에 정한다. 세 값이 모두 있거나 모두 없다 (ADR-0022)
ALTER TABLE member ADD CONSTRAINT ck_member_profile
    CHECK ((nickname IS NULL) = (avatar_id IS NULL) AND (nickname IS NULL) = (career_level IS NULL));
ALTER TABLE member ADD CONSTRAINT ck_member_career_level CHECK (career_level IN ('UNDER_1Y', 'Y1_TO_3', 'OVER_3Y'));
ALTER TABLE member ADD CONSTRAINT ck_member_avatar_id CHECK (avatar_id IN (1, 2));
ALTER TABLE member ADD CONSTRAINT ck_member_warning_count CHECK (warning_count >= 0);
-- 닉네임은 유일하지 않아도 된다. 유니크 제약을 두지 않는다
