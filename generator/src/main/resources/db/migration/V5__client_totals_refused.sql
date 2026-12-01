-- Transfers the gateway refused as busy at least once, since the bank started. Defaults, so that a generator of the
-- previous version, still writing during a deploy, goes on inserting without the columns.
ALTER TABLE client_totals ADD COLUMN refused bigint NOT NULL DEFAULT 0;
ALTER TABLE client_totals_delta ADD COLUMN refused bigint NOT NULL DEFAULT 0;
