\set k random(0, 399999)
\set id ((:k / 40) * 100 + (:k % 40) * 2 + 2)
UPDATE reservation
SET rewarded_at = now(), updated_at = now()
WHERE id = :id AND role = 'INTERVIEWER' AND rewarded_at IS NULL;
