-- Keys stay unique with a hash index a third smaller than the primary key's B-tree (ADR 0026).
ALTER TABLE transfer_keys
    DROP CONSTRAINT transfer_keys_pkey,
    ADD CONSTRAINT transfer_keys_transfer_id_excl EXCLUDE USING hash (transfer_id WITH =);
