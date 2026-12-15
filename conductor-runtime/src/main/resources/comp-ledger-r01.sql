-- R01 (docs/contracts/r01-execution-instance.md, D9 and D10): comp_ledger keyed by (execution_instance_id, node_id).
-- Keeps every existing row. Rows written before R01 get execution_instance_id 'legacy:' || workflow_id, which no
-- new execution uses. Safe to run more than once.
CREATE TABLE IF NOT EXISTS comp_ledger (
  execution_instance_id text    NOT NULL,
  workflow_id           text    NOT NULL,
  node_id               text    NOT NULL,
  block_id              text    NOT NULL,
  version               text    NOT NULL,
  bound_state           jsonb   NOT NULL,
  compensated           boolean NOT NULL DEFAULT false,
  outcome               text,
  at_millis             bigint,
  idx                   int,
  PRIMARY KEY (execution_instance_id, node_id)
);
DO $$
BEGIN
  IF NOT EXISTS (SELECT 1 FROM information_schema.columns
                 WHERE table_schema = current_schema() AND table_name = 'comp_ledger'
                   AND column_name = 'execution_instance_id') THEN
    ALTER TABLE comp_ledger ADD COLUMN execution_instance_id text;
    UPDATE comp_ledger SET execution_instance_id = 'legacy:' || workflow_id;
    ALTER TABLE comp_ledger ALTER COLUMN execution_instance_id SET NOT NULL;
    ALTER TABLE comp_ledger DROP CONSTRAINT comp_ledger_pkey;
    ALTER TABLE comp_ledger ADD PRIMARY KEY (execution_instance_id, node_id);
  END IF;
END $$;
CREATE INDEX IF NOT EXISTS comp_ledger_workflow_idx ON comp_ledger(workflow_id);
