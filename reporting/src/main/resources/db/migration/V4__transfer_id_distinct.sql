-- Autovacuum never analyzes a partitioned parent: without statistics the planner took 200 distinct transfer_ids for
-- the whole table. Each one is unique; the number takes effect at ANALYZE.
ALTER TABLE transfer_stats ALTER COLUMN transfer_id SET (n_distinct_inherited = -1);
ANALYZE transfer_stats;
