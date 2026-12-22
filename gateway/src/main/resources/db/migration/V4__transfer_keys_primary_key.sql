-- Under load the index is built beforehand with CREATE UNIQUE INDEX CONCURRENTLY, so the lock lasts only for the swap (ADR 0026).
LOCK TABLE transfer_keys IN ACCESS EXCLUSIVE MODE;
CREATE UNIQUE INDEX IF NOT EXISTS transfer_keys_pkey ON transfer_keys (transfer_id);
ALTER TABLE transfer_keys
    DROP CONSTRAINT transfer_keys_transfer_id_excl,
    ADD CONSTRAINT transfer_keys_pkey PRIMARY KEY USING INDEX transfer_keys_pkey;
