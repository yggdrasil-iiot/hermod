CREATE TABLE IF NOT EXISTS block_index (
  id            text        NOT NULL,
  version       text        NOT NULL,
  manifest_json text        NOT NULL,
  jar_path      text        NOT NULL,
  sha256        text        NOT NULL,
  published_at  timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (id, version)
);

ALTER TABLE block_index ADD COLUMN IF NOT EXISTS deprecated boolean NOT NULL DEFAULT false;

CREATE TABLE IF NOT EXISTS workflow_def (
  name        text        NOT NULL,
  version     text        NOT NULL,
  def_json    text        NOT NULL,
  deployed    boolean     NOT NULL DEFAULT true,
  created_at  timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (name, version)
);

CREATE TABLE IF NOT EXISTS run_index (
  run_id            text        NOT NULL,
  workflow_name     text        NOT NULL,
  workflow_version  text        NOT NULL,
  params_json       text        NOT NULL DEFAULT '{}',
  started_at        timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (run_id)
);

ALTER TABLE run_index ADD COLUMN IF NOT EXISTS engine text NOT NULL DEFAULT 'temporal';

-- v0.7 run-state durable archive --------------------------------------------------
-- run-level terminal record (write-once). final_status non-null == "archived".
-- final_status holds the RAW engine status (Temporal "WORKFLOW_EXECUTION_STATUS_COMPLETED"
-- | Conductor "COMPLETED"); normalization happens only in the terminal check (RunStatus.kt).
ALTER TABLE run_index ADD COLUMN IF NOT EXISTS final_status text;
ALTER TABLE run_index ADD COLUMN IF NOT EXISTS completed_at timestamptz;
ALTER TABLE run_index ADD COLUMN IF NOT EXISTS comp_outcome text;   -- NONE | COMPENSATED | COMP_FAILED

-- final per-node lighting snapshot (canvas re-render for aged runs)
CREATE TABLE IF NOT EXISTS run_node_state (
  run_id  text NOT NULL,
  node_id text NOT NULL,
  state   text NOT NULL,
  PRIMARY KEY (run_id, node_id)
);

-- compensation-timeline snapshot, uniform across engines (mirrors CompensationEvent)
CREATE TABLE IF NOT EXISTS run_comp_event (
  run_id    text   NOT NULL,
  idx       int    NOT NULL,
  node_id   text   NOT NULL,
  block_id  text   NOT NULL,
  version   text   NOT NULL,
  outcome   text   NOT NULL,    -- COMPENSATED | FAILED
  at_millis bigint NOT NULL,
  PRIMARY KEY (run_id, idx)
);

-- Outbound governance-event dedup (spec 2026-07-01). Write-once (run_id,event_type). Superseded by governance_event
-- (R01, below): nothing writes or sends these rows any more; they are kept as history.
CREATE TABLE IF NOT EXISTS emitted_event (
  run_id     TEXT   NOT NULL,
  event_type TEXT   NOT NULL,   -- RECONCILING | CONFIRMED | RECON_FAILED
  emitted_at BIGINT NOT NULL,
  PRIMARY KEY (run_id, event_type)
);
-- Redelivery: the event as claimed, and when it was handed to a connected MQTT client. A row with
-- event_json and no published_at is retried by the sweep. Rows written before these columns have no
-- event_json and are never retried.
ALTER TABLE emitted_event ADD COLUMN IF NOT EXISTS event_json TEXT;
ALTER TABLE emitted_event ADD COLUMN IF NOT EXISTS published_at BIGINT;

-- R4 canary/rollback: per-unit active FSM-spec version pointer (spec 2026-07-02 §5).
-- Spec CONTENT + approval stay Git-canonical (model/fsm/*.yaml); this holds only "which version is
-- live now" + an append-only deploy/rollback audit. deploy/rollback are one tx each (atomic swap).
CREATE TABLE IF NOT EXISTS fsm_deployment (
  unit             text        NOT NULL,
  active_version   text        NOT NULL,
  previous_version text,                         -- immediately-prior active version (instant rollback target)
  deployed_at      timestamptz NOT NULL DEFAULT now(),
  deployed_by      text        NOT NULL DEFAULT '-',
  PRIMARY KEY (unit)
);

-- Soak window + auto-rollback (additive; a pre-existing row defaults to a stable 'promoted' deployment).
ALTER TABLE fsm_deployment ADD COLUMN IF NOT EXISTS status         text        NOT NULL DEFAULT 'promoted';
ALTER TABLE fsm_deployment ADD COLUMN IF NOT EXISTS soak_until     timestamptz;
ALTER TABLE fsm_deployment ADD COLUMN IF NOT EXISTS fail_count     int         NOT NULL DEFAULT 0;
ALTER TABLE fsm_deployment ADD COLUMN IF NOT EXISTS fail_threshold int;

CREATE TABLE IF NOT EXISTS fsm_deployment_audit (
  id           bigserial   PRIMARY KEY,
  unit         text        NOT NULL,
  from_version text,                             -- null on first deploy
  to_version   text        NOT NULL,
  action       text        NOT NULL,             -- DEPLOY | ROLLBACK | AUTO_ROLLBACK | PROMOTE
  at           timestamptz NOT NULL DEFAULT now(),
  actor        text        NOT NULL DEFAULT '-'
);

-- FSM field-transition drift-detect (design 2026-07-03). drift_observation = the last observed state code
-- per unit; drift_audit = the append-only observation/drift log. Detect-only (hermod observes, not drives).
CREATE TABLE IF NOT EXISTS drift_observation (
  unit            text        NOT NULL,
  last_state_code int         NOT NULL,
  observed_at     timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (unit)
);
CREATE TABLE IF NOT EXISTS drift_audit (
  id         bigserial   PRIMARY KEY,
  unit       text        NOT NULL,
  from_code  int,
  to_code    int         NOT NULL,
  verdict    text        NOT NULL,
  detail     text        NOT NULL DEFAULT '-',
  at         timestamptz NOT NULL DEFAULT now()
);

-- R4 auto-correct auto-dispatch (design 2026-07-04): per-unit dedup ledger for auto-dispatched corrective
-- ot-safe-hold runs. PENDING while the run is in flight/parked; RESOLVED on run success, FAILED otherwise.
-- Distinct from drift_audit (immutable observations) — this carries a mutable correction lifecycle.
CREATE TABLE IF NOT EXISTS drift_correction (
  id            bigserial   PRIMARY KEY,
  unit          text        NOT NULL,
  run_id        text        NOT NULL,
  from_code     int         NOT NULL,
  to_code       int         NOT NULL,
  workflow      text        NOT NULL,
  status        text        NOT NULL,       -- PENDING | RESOLVED | FAILED
  dispatched_at timestamptz NOT NULL DEFAULT now(),
  resolved_at   timestamptz
);
CREATE INDEX IF NOT EXISTS drift_correction_unit_idx ON drift_correction(unit);

-- R4 loose-ends: at most one in-flight (PENDING) correction per unit — DB-enforced dedup atomicity
-- so two concurrent sweep drivers can't both dispatch. The losing insert gets SQLState 23505.
CREATE UNIQUE INDEX IF NOT EXISTS drift_correction_one_pending ON drift_correction(unit) WHERE status='PENDING';

-- R01 execution instances (docs/contracts/r01-execution-instance.md). Every start and every full re-run is one
-- execution instance; a resume keeps the instance it resumes. runGeneration is a per-stream counter and is only
-- issued when a stream is configured (HERMOD_STREAM_REGISTRY); without one, run_generation stays null.
CREATE TABLE IF NOT EXISTS stream_counter (
  stream_id       text   NOT NULL PRIMARY KEY,
  last_generation bigint NOT NULL DEFAULT 0
);
CREATE TABLE IF NOT EXISTS execution_instance (
  execution_instance_id text        NOT NULL PRIMARY KEY,
  run_id                text,                     -- engine workflow id; null until a Conductor start answers
  stream_id             text,                     -- null when no stream is configured
  run_generation        bigint,                   -- null when stream_id is null
  origin                text        NOT NULL,     -- START | RERUN
  previous_instance_id  text,                     -- the instance a RERUN replaces
  state                 text        NOT NULL,     -- PENDING_START | ACTIVE | ENDED | REFUSED
  refusal               text,                     -- why a RERUN was not sent
  created_at            timestamptz NOT NULL DEFAULT now(),
  UNIQUE (stream_id, run_generation)
);
CREATE INDEX IF NOT EXISTS execution_instance_run_idx ON execution_instance(run_id);
-- D3: at most one non-terminal execution per stream.
CREATE UNIQUE INDEX IF NOT EXISTS execution_instance_one_active ON execution_instance(stream_id)
  WHERE stream_id IS NOT NULL AND state IN ('PENDING_START', 'ACTIVE');
-- D5: request ids (Idempotency-Key). A repeated key returns the instance linked to it.
CREATE TABLE IF NOT EXISTS execution_request (
  scope                 text        NOT NULL,     -- stream id, or '-' when no stream is configured
  idempotency_key       text        NOT NULL,
  action                text        NOT NULL,     -- RUN | RETRY | RECONCILE | AUTOCORRECT
  target                text        NOT NULL,     -- name@version for a start, the run id for a retry
  execution_instance_id text        NOT NULL,
  created_at            timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (scope, idempotency_key)
);
-- The run's current execution instance (the latest start or full re-run).
ALTER TABLE run_index ADD COLUMN IF NOT EXISTS execution_instance_id text;

-- R01 governance events (D6, D8). Replaces emitted_event for new events; emitted_event rows stay as history and are
-- never sent again (D9). position is gapless per scope (stream id, or '-' without a stream): it is taken from
-- event_counter in the row's own transaction with the counter row locked. Each execution instance has at most one
-- RECONCILING row and one terminal row (CONFIRMED or RECON_FAILED).
CREATE TABLE IF NOT EXISTS event_counter (
  scope         text   NOT NULL PRIMARY KEY,
  last_position bigint NOT NULL DEFAULT 0
);
CREATE TABLE IF NOT EXISTS governance_event (
  event_id              text        NOT NULL PRIMARY KEY,   -- UUID issued at first store, reused for every resend
  scope                 text        NOT NULL,
  position              bigint      NOT NULL,
  execution_instance_id text        NOT NULL,
  run_id                text        NOT NULL,
  run_generation        bigint,                             -- null when no stream is configured
  event_type            text        NOT NULL,               -- RECONCILING | CONFIRMED | RECON_FAILED
  terminal              boolean     NOT NULL,
  event_sequence        int         NOT NULL,               -- 1 RECONCILING, 2 terminal
  occurred_at           bigint      NOT NULL,               -- epoch ms of the decision; never the resend time
  schema_version        int         NOT NULL,
  event_json            text        NOT NULL,
  published_at          bigint,                             -- hand-off to a connected MQTT client
  created_at            timestamptz NOT NULL DEFAULT now(),
  UNIQUE (scope, position),
  UNIQUE (execution_instance_id, terminal)
);
CREATE INDEX IF NOT EXISTS governance_event_unpublished ON governance_event(scope, position) WHERE published_at IS NULL;
-- H2 item 7: an execution instance seen terminal whose terminal event is not stored yet. Written in the transaction
-- that sets run_index.final_status, deleted in the transaction that stores the terminal event. A row survives a failed
-- compensation query or a failed store, and the emitter retries it on every sweep, frozen run or not.
CREATE TABLE IF NOT EXISTS event_pending (
  execution_instance_id text        NOT NULL PRIMARY KEY,
  stream_id             text,
  run_id                text        NOT NULL,
  run_generation        bigint,
  final_status          text        NOT NULL,                -- the engine status the terminal event is decided from
  engine                text        NOT NULL,
  workflow              text        NOT NULL,                -- name:version, as the event carries it
  created_at            timestamptz NOT NULL DEFAULT now(),
  attempts              int         NOT NULL DEFAULT 0,
  last_error            text
);
