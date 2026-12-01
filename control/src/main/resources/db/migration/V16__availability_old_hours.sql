-- An hour summed up before V15 has no request counts and its minutes are gone, so the whole hour counts one way, as
-- its minute counts say: planned if a minute of it was, else outside if a minute of it was, else judged.
UPDATE availability_hours
SET requests_judged  = CASE WHEN planned_minutes > 0 OR outside_minutes > 0 THEN 0 ELSE total END,
    requests_failed  = CASE WHEN planned_minutes > 0 OR outside_minutes > 0 THEN 0 ELSE errors + busy END,
    requests_planned = CASE WHEN planned_minutes > 0 THEN total ELSE 0 END,
    requests_outside = CASE WHEN planned_minutes = 0 AND outside_minutes > 0 THEN total ELSE 0 END
WHERE requests_judged IS NULL;
