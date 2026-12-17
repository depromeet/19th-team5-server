\set r random(1, 50000)
\set m random(4, 199999)
INSERT INTO reservation (room_id, member_id, role, status, created_at, updated_at)
VALUES (:r, :m, 'INTERVIEWEE', 'RESERVED', now(), now())
ON CONFLICT (room_id, member_id) WHERE status <> 'CANCELED' DO NOTHING;
