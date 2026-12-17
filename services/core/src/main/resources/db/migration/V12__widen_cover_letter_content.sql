-- 자기소개서 본문 상한을 1,500자에서 2,000자로 늘린다 (정책 DOC-03, 2026-12-17)
-- 컬럼은 코드 포인트 상한이다: 글자 수 × 글자당 10 (ADR-0025와 같은 계산)
ALTER TABLE cover_letter ALTER COLUMN content TYPE VARCHAR(20000);
