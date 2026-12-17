-- psql -v n=1000000 -v rooms=50000 -v members=200000 -v t3=10000
INSERT INTO member (email, password_hash, role, status, created_at, updated_at)
SELECT 'm' || g || '@x.com', 'x', 'MEMBER', 'ACTIVE', now(), now()
FROM generate_series(1, :members) g;

INSERT INTO interview_room (title, room_type, starts_at, opens_at, interviewee_seats, interviewer_seats, created_at, updated_at)
SELECT 'room ' || g, 'PERSONALITY',
       timestamptz '2026-01-01' + g * interval '20 minutes',
       timestamptz '2026-01-01' + g * interval '20 minutes' - interval '1 day',
       2, 2, now(), now()
FROM generate_series(1, :rooms) g;

INSERT INTO reservation (room_id, member_id, role, status, cancel_reason, rewarded_at, created_at, updated_at)
SELECT r, m, role, st,
       CASE WHEN st = 'CANCELED' THEN 'MEMBER' END,
       CASE WHEN role = 'INTERVIEWER' AND st IN ('RESERVED', 'ATTENDED') AND i % 10 < 3 THEN now() END,
       now(), now()
FROM (
    SELECT i,
           (i % :rooms) + 1 AS r,
           ((((i % :rooms) + 1) * 31 + (i / :rooms) * 9973) % (:members - 3)) + 4 AS m,
           CASE WHEN i % 2 = 0 THEN 'INTERVIEWEE' ELSE 'INTERVIEWER' END AS role,
           CASE WHEN i % 100 < 60 THEN 'RESERVED'
                WHEN i % 100 < 80 THEN 'ATTENDED'
                WHEN i % 100 < 83 THEN 'NO_SHOW'
                ELSE 'CANCELED' END AS st
    FROM generate_series(0, :n - 1) i
) s;

-- 지정 회원: 1번 10건, 2번 100건, 3번 t3건 (20%는 취소)
INSERT INTO reservation (room_id, member_id, role, status, cancel_reason, rewarded_at, created_at, updated_at)
SELECT g, mem, 'INTERVIEWEE',
       CASE WHEN g % 5 = 0 THEN 'CANCELED' ELSE 'RESERVED' END,
       CASE WHEN g % 5 = 0 THEN 'MEMBER' END,
       NULL, now(), now()
FROM (VALUES (1, 10), (2, 100), (3, :t3)) AS t(mem, cnt), generate_series(1, 100000) g
WHERE g <= LEAST(t.cnt, :rooms);

ANALYZE;
