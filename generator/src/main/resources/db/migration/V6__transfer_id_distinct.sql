-- Autovacuum never analyzes a partitioned parent: without statistics the planner takes 200 groups by transfer_id for a
-- whole period. transfer_id is all but unique at any size; ANALYZE stores that for the parents.
ALTER TABLE intents ALTER COLUMN transfer_id SET (n_distinct_inherited = -1);
ALTER TABLE outcomes ALTER COLUMN transfer_id SET (n_distinct_inherited = -1);
ANALYZE intents;
ANALYZE outcomes;
