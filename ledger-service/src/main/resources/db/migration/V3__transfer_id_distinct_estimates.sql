-- Autovacuum never analyzes a partitioned table, so the planner guessed 200 transfer_ids for a whole period when it
-- grouped by them. A transfer has two journal entries and one row in transfers. ANALYZE applies the numbers.
ALTER TABLE journal_entries ALTER COLUMN transfer_id SET (n_distinct_inherited = -0.5);
ALTER TABLE transfers ALTER COLUMN transfer_id SET (n_distinct_inherited = -1);
ANALYZE journal_entries;
ANALYZE transfers;
