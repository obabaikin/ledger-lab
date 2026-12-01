-- The request counts are NULL in an hour added up before this version: such an hour is not counted for availability.
-- The minute counts stay for an older control running beside this one; this version leaves them at their default.
ALTER TABLE availability_hours
    ADD COLUMN requests_judged  bigint,
    ADD COLUMN requests_failed  bigint,
    ADD COLUMN requests_planned bigint,
    ADD COLUMN requests_outside bigint,
    ALTER COLUMN bad_minutes SET DEFAULT 0,
    ALTER COLUMN planned_minutes SET DEFAULT 0;
