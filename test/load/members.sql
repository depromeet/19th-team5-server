-- 온보딩을 마친 부하 테스트 회원을 넣는다. 다시 실행하면 이미 있는 회원은 그대로 둔다.
-- 비밀번호 해시는 시험 계정 user1의 것을 복사하므로 비밀번호도 시험 계정과 같다 (docs/design/dev-seed.md).
-- psql -v count=<회원 수>로 실행한다. 면접권과 약관 동의 기록은 시나리오에서 쓰지 않아 넣지 않는다.
INSERT INTO member (email, password_hash, role, status, nickname, avatar_id, career_level, created_at, updated_at)
SELECT 'load-' || n || '@load.test', u.password_hash, 'MEMBER', 'ACTIVE', '부하' || n, 1 + n % 2, 'Y1_TO_3', now(), now()
FROM generate_series(1, :count) AS n, member AS u
WHERE u.email = 'user1@moing.test'
ON CONFLICT (email) DO NOTHING;
