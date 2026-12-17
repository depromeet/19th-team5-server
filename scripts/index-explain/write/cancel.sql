\set k random(0, 599999)
\set id ((:k / 60) * 100 + (:k % 60) + 1)
UPDATE reservation
SET status = 'CANCELED', cancel_reason = 'MEMBER', updated_at = now()
WHERE id = :id AND status = 'RESERVED';
