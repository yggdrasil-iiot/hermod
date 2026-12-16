#!/usr/bin/env bash
# OUTBOUND GOVERNANCE-EVENT GATE (objective cross-repo proof): hermod publishes its governance lifecycle
# as a spec-compliant Sparkplug B Edge Node onto the UNS, and the resequence twin consumes it as a genuine
# Sparkplug host, annotating a live drift finding from the received NDATA.
#
#   hermod :authoring-api (RunReconciler emit hook) --NBIRTH/NDATA--> HiveMQ CE (broker.yml)
#       --> resequence-twin-lab control (HermodGovernanceSubscriber) --> drift-finding reconciliation.state
#
# The emitter is ADDITIVE and FAIL-OPEN (spec 2026-07-01): the OPC-UA saga (worker, DIRECT R1 apply) is
# byte-identical to run-opcua-gate.sh; only :authoring-api gains the HERMOD_EMIT_MODE-gated emit surface.
#
# This environment has NO mosquitto CLI, so the gate asserts via OBSERVABLE STATE (twin /api/drift + the
# hermod governance_event ledger + command_audit), and uses an in-repo Paho+Tahu probe (:opcua:emitProbe) for
# the raw Sparkplug wire assertions (NBIRTH order + rebirth) instead of an MQTT sniffer.
#
# Asserts:
#   T1 happy  : inject drift -> twin DETECTED -> reconcile -> approve -> command_audit CONFIRMED +
#               governance_event CONFIRMED (hermod emitted) + wait_no_drift (field reconciled -> finding gone).
#               NOTE: RECONCILING is NOT asserted — the reconcile saga's human gate reports node-state
#               "AWAITING_APPROVAL" (SagaWorkflowImpl.kt:75, B1; the emitter's inFlight counts it), not "PARKED", so the emitter's parked() guard never
#               fires RECONCILING for this flow (see the CONTROLLER note at T1). The faithful twin-CONSUMES
#               proof is T2.
#   T2 veto   : fresh drift -> reconcile -> reject -> opcua.write RESTORED + governance_event RECON_FAILED +
#               twin finding reconciliation.state=="RECONCILING_FAILED" with the hermod runId (the twin
#               HOST received + applied the RECON_FAILED NDATA) + drift PERSISTS.
#   T3 host   : from the :opcua:emitProbe capture, an NBIRTH line precedes any NDATA line (Sparkplug host
#               rule); a Node Control/Rebirth NCMD (emitProbe rebirth) yields a fresh NBIRTH line.
#   T4 failopen: stop the broker mid-run -> the saga STILL reaches terminal (command_audit CONFIRMED, run
#               terminal) with emit dropped; restart broker -> a fresh veto run's twin annotation resumes.
#   T5 idem   : exactly one terminal governance_event row per execution instance; retry path (POST /runs/{id}/retry).
#
# Run from the hermod repo root with the main stack up (postgres+temporal ALREADY RUNNING) + a twin checkout:
#   docker compose up -d          # (postgres 15432 + temporal 7233 — reused, NOT restarted here)
#   TWIN_DIR="/path/to/resequence-twin-lab" bash scripts/run-outbound-emit-gate.sh
#   # expect: [GATE] PASS run-outbound-emit-gate.sh ... exit 0
set -euo pipefail
cd "$(dirname "$0")/.."
# Shared gate helpers (native_path, psql_q, kill_jvms_by, wait_for_log, wait_http_ok, wait_tcp).
source "$(dirname "$0")/lib/gate-common.sh"

# ---- WEDGE GUARD (root cause of a prior single-run hang) --------------------------------------------
# A transient multi-JVM stall (heavy GC/CPU during saga completion) once left a NO-TIMEOUT `curl` blocked
# on a TCP read forever, freezing the whole >10-min single run at T1 with no PASS/FAIL (every endpoint was
# healthy again by the time we looked). Bound EVERY blocking call so a transient can never wedge the run:
# override `curl` (covers all call sites here AND inside gate-common's wait_http_ok) and `psql_q` with hard
# timeouts. Retry-loop callers (wait_node/wait_emit/wait_recon_state/drift_has_rpm) self-heal on a timed-out
# poll; one-shot callers (approve/reject/?wait=true/reconcile) then fail honestly via `|| fail` instead of
# hanging. --max-time 60 sits far above a real run's few-seconds completion, so healthy calls are unaffected.
curl() { command curl --connect-timeout 5 --max-time 60 "$@"; }
psql_q() { timeout 40 docker compose exec -T postgres psql -U hermod -d hermod -tAc "$1" 2>/dev/null | tr -d '[:space:]'; }

PLUGIN_DIR_SH="${HERMOD_PLUGIN_DIR:-$(pwd)/registry-store}"
export HERMOD_PLUGIN_DIR="$(cygpath -w "$PLUGIN_DIR_SH" 2>/dev/null || echo "$PLUGIN_DIR_SH")"
export HERMOD_DB_URL="${HERMOD_DB_URL:-jdbc:postgresql://localhost:15432/hermod}"
export HERMOD_DB_USER="${HERMOD_DB_USER:-hermod}"
export HERMOD_DB_PASS="${HERMOD_DB_PASS:-hermod}"
export HERMOD_WF_POLL_MS="${HERMOD_WF_POLL_MS:-3000}"
export HERMOD_FAULT_INJECT=1
export HERMOD_OPCUA_URL="${HERMOD_OPCUA_URL:-opc.tcp://localhost:48400}"
export HERMOD_APPLY_MODE=direct   # this gate proves the direct OPC UA write path, which bypasses Heimdall; it must be named explicitly (default is ncmd)
export HERMOD_REQUIRE_ATTESTATION=0   # this gate feeds an unsigned canonical; it names the mode so it does not depend on the default
# ---- Outbound-emit wire config. Read by EmitConfig via System.getenv INSIDE the :authoring-api JVM.
# NOTE (env forwarding, grounded): the emitter lives in :authoring-api, NOT the worker. `:app`'s
# forwardHermodEnv also forwards HERMOD_EMIT_* to the worker, which ignores them (it does not emit). The
# :authoring-api `run` task forwards every HERMOD_* var from the live shell (authoring-api/build.gradle.kts),
# so EmitConfig.on()/System.getenv see HERMOD_EMIT_* in the control-plane JVM.
export HERMOD_EMIT_MODE="${HERMOD_EMIT_MODE:-1}"
export HERMOD_EMIT_MQTT_URL="${HERMOD_EMIT_MQTT_URL:-tcp://localhost:1883}"
export HERMOD_EMIT_GROUP="${HERMOD_EMIT_GROUP:-Hermod}"
export HERMOD_EMIT_EDGE="${HERMOD_EMIT_EDGE:-Governance}"
MQTT_TCP="tcp://localhost:1883"
SFX="$(date +%s)"   # unique per invocation — reconcile workflowIds never collide with a stuck run's leftovers

FIX="scripts/fixtures/compose"
API="http://localhost:18090"
DRIFT="http://localhost:8081/api/drift"
WORK="build/outbound-emit-gate"
mkdir -p "$WORK"
# H3 recovery API: one registered stream (R01 D2) and two bearer tokens made for this run only, kept as SHA-256 in the
# token file (contract D2). The worker and the API both read HERMOD_STREAM_REGISTRY, so events carry stream line-1.
RECOVERY_DIR="$WORK/recovery"; mkdir -p "$RECOVERY_DIR"
RECOVERY_TOKEN="gate-$(date +%s%N)-$RANDOM"; OTHER_TOKEN="$RECOVERY_TOKEN-other"
printf '{"version":1,"streams":[{"streamId":"line-1","group":"%s","edge":"%s","equipmentRef":"gate-line-1"}]}\n' \
  "${HERMOD_EMIT_GROUP:-Hermod}" "${HERMOD_EMIT_EDGE:-Governance}" > "$RECOVERY_DIR/streams.json"
{ printf '{"consumer":"gate","sha256":"%s","streams":["line-1"]}\n' "$(printf %s "$RECOVERY_TOKEN" | sha256sum | cut -c1-64)"
  printf '{"consumer":"gate-other","sha256":"%s","streams":["line-2"]}\n' "$(printf %s "$OTHER_TOKEN" | sha256sum | cut -c1-64)"
} > "$RECOVERY_DIR/tokens.jsonl"
export HERMOD_STREAM_REGISTRY="$(native_path "$(pwd)/$RECOVERY_DIR/streams.json")"
export HERMOD_RECOVERY_TOKENS="$(native_path "$(pwd)/$RECOVERY_DIR/tokens.jsonl")"
# The twin follows the same stream and recovers missed events through the API with the gate's token (T3). Its state
# file is new for every invocation, because step 0 empties the ledger it holds a cursor into.
printf %s "$RECOVERY_TOKEN" > "$RECOVERY_DIR/twin.token"
rm -f "$RECOVERY_DIR"/twin-state-*.db*
TWIN_STATE="$(native_path "$(pwd)/$RECOVERY_DIR/twin-state-$(date +%s).db")"
TWIN_TOKEN_FILE="$(native_path "$(pwd)/$RECOVERY_DIR/twin.token")"
# Canonical DESIRED values for POST /reconciliations. Without one, or without the sibling manifest.json
# whose contentSha256 the API re-computes, it fails closed 409 canonical-unresolvable (since a01e5f9), so
# no run could start. Unless the caller points at a published canonical, stage the bundled
# model/recipe-setpoints.yaml with a local manifest (defRef = this checkout's HEAD).
if [ -z "${HERMOD_RECIPE_SETPOINTS:-}" ]; then
  CANON_DIR="$WORK/canonical"; mkdir -p "$CANON_DIR"
  cp model/recipe-setpoints.yaml "$CANON_DIR/recipe-setpoints.yaml"
  printf '{"kind":"recipe","ref":"recipe-setpoints","version":"gate","defRef":"%s","contentSha256":"%s","sourcePath":"model/recipe-setpoints.yaml","publishedAt":0}\n' \
    "$(git rev-parse HEAD)" "$(sha256sum "$CANON_DIR/recipe-setpoints.yaml" | cut -d' ' -f1)" > "$CANON_DIR/manifest.json"
  export HERMOD_RECIPE_SETPOINTS="$(native_path "$(pwd)/$CANON_DIR/recipe-setpoints.yaml")"
fi
WORKER_LOG="$WORK/worker.log"
API_LOG="$WORK/api.log"
SIM_LOG="$WORK/sim.log"
TWIN_LOG="$WORK/twin.log"
PERTURB_LOG="$WORK/perturb.log"
PROBE_LOG="$WORK/probe.log"
CAP="$WORK/emit-capture.log"       # :opcua:emitProbe capture output (one line per Sparkplug message)
: > "$PERTURB_LOG"; : > "$CAP"

BROKER_COMPOSE="$(native_path scripts/compose/broker.yml)"
PROBE_PID=""

# psql_q, kill_jvms_by, native_path, wait_* come from scripts/lib/gate-common.sh (sourced above).
cleanup() {
  kill_jvms_by "yggdrasil.hermod.authoring.AuthoringApplicationKt" || true
  kill_jvms_by "yggdrasil.hermod.app.WorkerKt" || true
  kill_jvms_by "yggdrasil.hermod.opcua.SimMainKt" || true
  kill_jvms_by "yggdrasil.hermod.opcua.emit.EmitProbeMain" || true
  kill_jvms_by "ResequenceTwinControlApplication" || true
  [ -n "$PROBE_PID" ] && { taskkill //F //T //PID "$PROBE_PID" >/dev/null 2>&1 || kill "$PROBE_PID" >/dev/null 2>&1 || true; }
  docker compose -f "$BROKER_COMPOSE" down >/dev/null 2>&1 || true
}
trap cleanup EXIT

fail() {
  echo "[GATE] FAIL: $*"
  echo "--- worker log tail ---"; tail -40 "$WORKER_LOG" 2>/dev/null || true
  echo "--- api log tail ---";    tail -40 "$API_LOG"    2>/dev/null || true
  echo "--- sim log tail ---";    tail -20 "$SIM_LOG"    2>/dev/null || true
  echo "--- twin log tail ---";   tail -40 "$TWIN_LOG"   2>/dev/null || true
  echo "--- probe log tail ---";  tail -10 "$PROBE_LOG"  2>/dev/null || true
  echo "--- capture tail ---";    tail -10 "$CAP"        2>/dev/null || true
  exit 1
}

# Cross-repo dependency: the twin checkout (the dir containing control/pom.xml). Fail-closed if unset/missing.
TWIN_DIR="${TWIN_DIR:-/path/to/resequence-twin-lab}"
[ -f "$TWIN_DIR/control/pom.xml" ] || fail "no control/pom.xml under TWIN_DIR='$TWIN_DIR' — point TWIN_DIR at the resequence-twin-lab checkout"
# Windows-mixed canonical path so the twin JVM resolves it (an MSYS /c/... path breaks a native JVM -D).
CANON="$(native_path "$(pwd)/model/recipe-setpoints.yaml")"
[ -f "$CANON" ] || fail "missing canonical $CANON"

echo "[GATE] db=$HERMOD_DB_URL ; opcua=$HERMOD_OPCUA_URL ; mqtt=$MQTT_TCP ; group/edge=$HERMOD_EMIT_GROUP/$HERMOD_EMIT_EDGE ; twin=$TWIN_DIR"

# ---------------------------------------------------------------------------
echo "[GATE] step 0: schemas (registry incl. governance_event + app command_audit/source_rows/target_rows) + fault_inject + reset"
docker compose exec -T postgres psql -U hermod -d hermod < registry/src/main/resources/registry-schema.sql >/dev/null
docker compose exec -T postgres psql -U hermod -d hermod < app/src/main/resources/schema.sql >/dev/null
psql_q "DROP TABLE IF EXISTS fault_inject; CREATE TABLE fault_inject (block_id text NOT NULL, phase text NOT NULL DEFAULT 'forward', PRIMARY KEY (block_id, phase))" >/dev/null
psql_q "TRUNCATE target_rows, source_rows, workflow_def, run_index, fault_inject, command_audit, governance_event, event_counter, event_pending" >/dev/null
echo "[GATE] schemas ensured; state reset (postgres+temporal reused from the main compose — not restarted)"

# ---------------------------------------------------------------------------
echo "[GATE] step 1: start the MQTT broker (broker.yml, hivemq-ce:latest) + wait for :1883"
docker compose -f "$BROKER_COMPOSE" up -d >/dev/null 2>&1 || fail "failed to start the broker (broker.yml)"
wait_tcp localhost 1883 60 || { docker compose -f "$BROKER_COMPOSE" logs --tail 40 2>/dev/null || true; fail "broker did not open :1883"; }
echo "[GATE] broker up on :1883"

# ---------------------------------------------------------------------------
echo "[GATE] step 2: start the embedded Milo OPC-UA sim (shared by hermod write + twin read)"
: > "$SIM_LOG"
./gradlew -q --no-daemon :opcua:runSim >"$SIM_LOG" 2>&1 &
wait_for_log "$SIM_LOG" "OPC-UA sim listening" 90 || { cat "$SIM_LOG" 2>/dev/null || true; fail "OPC-UA sim did not start"; }
echo "[GATE] OPC-UA sim listening on $HERMOD_OPCUA_URL"

perturb() {  # $1=nodeId $2=value — out-of-band raw write to the sim (ungoverned drift injection)
  ./gradlew -q --no-daemon :opcua:perturb -Pnode="$1" -Pvalue="$2" >>"$PERTURB_LOG" 2>&1 || fail "perturb $1=$2 failed (see $PERTURB_LOG)"
}
RPM_NODE="ns=2;s=Recipe/Rpm"
TEMP_NODE="ns=2;s=Recipe/Temp"
seed_canonical() { perturb "$RPM_NODE" 1500; perturb "$TEMP_NODE" 200; }   # canonical baseline -> no drift

# ---------------------------------------------------------------------------
echo "[GATE] step 3: build worker + API + probe (compile :opcua test classes so the background probe starts fast)"
./gradlew -q --no-daemon :app:build -x test :authoring-api:build -x test :opcua:testClasses >/dev/null

# Start the Paho+Tahu capture probe BEFORE the twin/API so it catches the (non-retained) startup NBIRTH.
# CONTROLLER: the probe must be CONNECTED before the API births. It is started well ahead of the twin+worker+API
# bring-up (tens of seconds), which is ample; if the startup-NBIRTH assertion below ever flakes, start the
# probe earlier or force a rebirth right after the API is up. (T2 succeeding independently proves the HOST saw
# an NBIRTH before applying an NDATA, since HermodGovernanceSubscriber ignores NDATA until birthSeen.)
CAP_OUT="$(native_path "$(pwd)/$CAP")"
echo "[GATE] step 4: start the Sparkplug capture probe (:opcua:emitProbe capture) -> $CAP"
./gradlew -q --no-daemon :opcua:emitProbe -Pmode=capture -PmqttUrl="$MQTT_TCP" -Pgrp="$HERMOD_EMIT_GROUP" -Pedg="$HERMOD_EMIT_EDGE" -Pout="$CAP_OUT" -Psecs=1200 >"$PROBE_LOG" 2>&1 &
PROBE_PID=$!

# Twin BEFORE the hermod API (Sparkplug host rule + non-retained NBIRTH): the twin subscriber ignores NDATA
# until it has seen an NBIRTH. Bringing the twin fully up (MQTT-subscribed) before the API births guarantees
# the host catches the startup NBIRTH and can annotate findings.
echo "[GATE] step 5: start twin control (drift + hermod governance subscribe enabled)"
: > "$TWIN_LOG"
( cd "$TWIN_DIR" && mvn -q -f control/pom.xml spring-boot:run \
    -Dspring-boot.run.jvmArguments="-Dpbs.drift.recipe.enabled=true -Dpbs.drift.recipe.canonical-path='$CANON' -Dpbs.drift.recipe.opcua.endpoint=opc.tcp://localhost:48400 -Dhermod.subscribe.enabled=true -Dhermod.subscribe.mqtt-url=$MQTT_TCP -Dhermod.subscribe.group=$HERMOD_EMIT_GROUP -Dhermod.subscribe.edge=$HERMOD_EMIT_EDGE -Dhermod.subscribe.stream=line-1 -Dhermod.subscribe.equipment-ref=gate-line-1 -Dhermod.subscribe.state-file='$TWIN_STATE' -Dhermod.subscribe.recovery.url=$API -Dhermod.subscribe.recovery.token-file='$TWIN_TOKEN_FILE' -Dhermod.subscribe.recovery.interval-ms=5000" \
  ) >"$TWIN_LOG" 2>&1 &
wait_http_ok "$DRIFT" 120 || { tail -40 "$TWIN_LOG" 2>/dev/null || true; fail "twin /api/drift not up"; }
echo "[GATE] twin up on 8081 (drift + hermod subscribe)"

echo "[GATE] step 6: start worker (DIRECT R1 apply — HERMOD_APPLY_MODE=direct) then API (emits NBIRTH)"
: > "$WORKER_LOG"
HERMOD_WORKER_NAME=emit-w ./gradlew -q --no-daemon :app:run >"$WORKER_LOG" 2>&1 &
wait_for_log "$WORKER_LOG" "starting; polling" 60 || fail "worker did not reach 'starting; polling'"
echo "[GATE] worker up"

: > "$API_LOG"
./gradlew -q --no-daemon :authoring-api:run >"$API_LOG" 2>&1 &
wait_http_ok "$API/api/workflows" 60 || fail "API did not answer GET /api/workflows"
echo "[GATE] API up on 18090 (HERMOD_EMIT_MODE=$HERMOD_EMIT_MODE)"

# The API's SparkplugEdgeSession births on connect. Wait for the probe to record it.
wait_for_log "$CAP" "^NBIRTH " 30 || { tail -10 "$CAP" 2>/dev/null || true; tail -10 "$PROBE_LOG" 2>/dev/null || true; fail "no startup NBIRTH captured — check the emit session connected + the probe was up first"; }
echo "[GATE] startup NBIRTH observed by the probe"

# ---------------------------------------------------------------------------
echo "[GATE] step 7: save ot-recipe-stage-activate@1.0.0 + wait for the LIVE worker to poll-bind it"
SAVE_CODE=$(curl -s -o "$WORK/save_osa.json" -w '%{http_code}' -X POST "$API/api/workflows?version=1.0.0" -H 'Content-Type: application/json' --data-binary "@$FIX/ot-recipe-stage-activate.json")
[ "$SAVE_CODE" = "200" ] || fail "save ot-recipe-stage-activate@1.0.0 expected 200, got $SAVE_CODE ($(cat "$WORK/save_osa.json"))"
SLEEP_S=$(( (HERMOD_WF_POLL_MS / 1000) + 6 ))
echo "[GATE] sleeping ${SLEEP_S}s for poll-bind..."
sleep "$SLEEP_S"
grep -q "\[worker\] bound workflow ot-recipe-stage-activate@1.0.0" "$WORKER_LOG" || fail "worker did not poll-bind the saga"
echo "[GATE] worker poll-bound ot-recipe-stage-activate@1.0.0"

# ---------------------------------------------------------------------------
# Helpers
aud() { psql_q "SELECT count(*) FROM command_audit WHERE node='$1' AND outcome='$2'"; }
emit_count() { psql_q "SELECT count(*) FROM governance_event WHERE run_id='$1' AND event_type='$2'"; }
# Only setpointFindings counts: setpointStatus.nodes lists every canonical node, drifted or not.
drift_has_rpm() { curl -fsS "$DRIFT" | python -c 'import json, sys; sys.exit(0 if any(f.get("key") == "recipe.rpmSetpoint" for f in json.load(sys.stdin).get("setpointFindings") or []) else 1)'; }
wait_drift()    { for i in $(seq 1 "${1:-20}"); do drift_has_rpm && return 0; sleep 2; done; return 1; }
wait_no_drift() { for i in $(seq 1 "${1:-20}"); do drift_has_rpm || return 0; sleep 2; done; return 1; }
# Poll /api/drift until a finding shows a given reconciliation state (Jackson serializes the nullable
# SetpointDriftFinding.reconciliation as {"state":..,"runId":..,"atMillis":..}).
wait_recon_state() {  # $1=state $2=tries
  local st="$1" tries="${2:-25}"
  for i in $(seq 1 "$tries"); do curl -fsS "$DRIFT" | grep -q "\"state\":\"$st\"" && return 0; sleep 2; done
  return 1
}
wait_node() {  # $1=runId $2=node $3=state $4=tries  (also drives the read-path reconcile -> emit)
  local run="$1" node="$2" state="$3" tries="${4:-30}"
  for i in $(seq 1 "$tries"); do curl -fsS "$API/api/runs/$run/nodes" | grep -q "\"$node\":\"$state\"" && return 0; sleep 2; done
  return 1
}
wait_emit() {  # $1=runId $2=type $3=tries  (drive read-path reconcile + wait for the ledger row)
  local run="$1" type="$2" tries="${3:-15}"
  for i in $(seq 1 "$tries"); do curl -fsS "$API/api/runs/$run" >/dev/null 2>&1 || true; \
    [ "$(emit_count "$run" "$type")" -ge 1 ] && return 0; sleep 2; done
  return 1
}
reconcile() {  # $1=reconciliationId $2=proposalRef  (runId == reconciliationId)
  curl -fsS -X POST "$API/api/reconciliations" -H 'Content-Type: application/json' \
    -d "{\"reconciliationId\":\"$1\",\"nodes\":[\"recipe.rpmSetpoint\"],\"source\":\"outbound-emit-gate\",\"proposalRef\":\"$2\"}"
}

# ---------------------------------------------------------------------------
echo "[GATE] ===== T1: happy — drift -> reconcile -> approve -> CONFIRMED emitted + twin drift CLEARED ====="
# CONTROLLER (#4, VERIFIED): the reconcile saga runs interactive=false and its human gate sets node-state
# "AWAITING_APPROVAL" (SagaWorkflowImpl.kt:75, B1), NOT "PARKED" ("PARKED" only for an interactive FAILED node, line 145).
# GovernanceEventEmitter.parked() matches =="PARKED", so RECONCILING is NEVER emitted for this flow. T1 does
# NOT assert RECONCILING (on the wire or the ledger). Loop proof = command_audit CONFIRMED + governance_event
# CONFIRMED + drift cleared. If a RECONCILING event is wanted, the emitter (or the human-gate node-state
# signal) must change — reporting per your #4 request.
psql_q "TRUNCATE fault_inject, target_rows, command_audit, source_rows" >/dev/null
seed_canonical
wait_no_drift 10 || { curl -fsS "$DRIFT"; fail "T1 field not clean at baseline"; }
perturb "$RPM_NODE" 1200
wait_drift 20 || { tail -20 "$TWIN_LOG"; curl -fsS "$DRIFT"; fail "T1 twin did not report recipe.rpmSetpoint drift (DETECTED)"; }
echo "[GATE] T1 twin reports drift (DETECTED)"
RID1="emit-happy-$SFX"
RESP=$(reconcile "$RID1" "t1") || fail "T1 POST /reconciliations failed"
echo "[GATE] T1 reconcile => $RESP"
echo "$RESP" | grep -q "\"runId\":\"$RID1\"" || fail "T1 expected runId=$RID1"
wait_node "$RID1" activateRecipe AWAITING_APPROVAL || fail "T1 never reached the activate gate"
curl -fsS -X POST "$API/api/runs/$RID1/approve" >/dev/null || fail "T1 approve failed"
curl -fsS "$API/api/runs/$RID1?wait=true" | grep -q '"completed":true' || fail "T1 did not complete after approve"
[ "$(aud opcua.write WRITTEN)"  -ge 1 ] || fail "T1 expected opcua.write WRITTEN>=1, got $(aud opcua.write WRITTEN)"
[ "$(aud opcua.call CONFIRMED)" = "1" ] || fail "T1 expected opcua.call CONFIRMED=1, got $(aud opcua.call CONFIRMED)"
wait_emit "$RID1" CONFIRMED 15 || fail "T1 hermod did not emit a CONFIRMED governance event (governance_event)"
wait_no_drift 20 || { curl -fsS "$DRIFT"; fail "T1 twin drift not cleared after approve"; }
echo "[GATE] T1 OK: audit CONFIRMED, CONFIRMED emitted, twin drift CLEARED (loop closed)"

# ---------------------------------------------------------------------------
echo "[GATE] ===== T2: veto — reject -> opcua.write RESTORED + RECON_FAILED emitted + twin HOST annotates RECONCILING_FAILED ====="
psql_q "TRUNCATE fault_inject, target_rows, command_audit, source_rows" >/dev/null
seed_canonical
wait_no_drift 10 || { curl -fsS "$DRIFT"; fail "T2 field not clean at baseline"; }
perturb "$RPM_NODE" 1200
wait_drift 20 || fail "T2 twin did not report recipe drift"
RID2="emit-veto-$SFX"
reconcile "$RID2" "t2" >/dev/null || fail "T2 reconcile failed"
wait_node "$RID2" activateRecipe AWAITING_APPROVAL || fail "T2 never reached the activate gate"
[ "$(aud opcua.write WRITTEN)" -ge 1 ] || fail "T2 stageRecipe should have written before the gate, got $(aud opcua.write WRITTEN)"
curl -fsS -X POST "$API/api/runs/$RID2/reject" >/dev/null || fail "T2 reject failed"
curl -fsS "$API/api/runs/$RID2?wait=true" | grep -q '"completed":false' || fail "T2 rejected run should compensate"
[ "$(aud opcua.write RESTORED)" -ge 1 ] || fail "T2 expected opcua.write RESTORED>=1, got $(aud opcua.write RESTORED)"
[ "$(aud opcua.call CONFIRMED)" = "0" ] || fail "T2 activate must NOT have fired"
wait_emit "$RID2" RECON_FAILED 15 || fail "T2 hermod did not emit a RECON_FAILED governance event (governance_event)"
# Drift PERSISTS (compensation restored the field to 1200) -> the finding survives -> its annotation surfaces.
wait_recon_state RECONCILING_FAILED 25 || { curl -fsS "$DRIFT"; fail "T2 twin HOST did not annotate the finding RECONCILING_FAILED (RECON_FAILED NDATA not received/applied?)"; }
curl -fsS "$DRIFT" | grep -q "\"runId\":\"$RID2\"" || fail "T2 twin annotation missing provenance runId=$RID2"
wait_drift 10 || { curl -fsS "$DRIFT"; fail "T2 drift should PERSIST after veto"; }
echo "[GATE] T2 OK: veto restored the field; RECON_FAILED emitted AND applied by the twin host (RECONCILING_FAILED, runId=$RID2); drift persists"

# ---------------------------------------------------------------------------
echo "[GATE] ===== T3: Sparkplug host-compliance — NBIRTH before any NDATA + rebirth NCMD re-births ====="
# Ordering from the probe capture (lines: "<KIND> <LastEventType|->"). T1/T2 have produced NDATA lines.
NB_LINE=$(grep -n '^NBIRTH ' "$CAP" | head -1 | cut -d: -f1)
ND_LINE=$(grep -n '^NDATA '  "$CAP" | head -1 | cut -d: -f1)
[ -n "$NB_LINE" ] || fail "T3 no NBIRTH ever captured by the probe"
[ -n "$ND_LINE" ] || fail "T3 no NDATA captured by the probe (expected from T1/T2) — probe misconfigured?"
[ "$NB_LINE" -lt "$ND_LINE" ] || fail "T3 NBIRTH (line $NB_LINE) did not precede the first NDATA (line $ND_LINE) — host rule violated"
echo "[GATE] T3 NBIRTH (line $NB_LINE) precedes first NDATA (line $ND_LINE)"
# Rebirth round-trip: publish Node Control/Rebirth=true via the in-repo probe; the edge session must re-birth.
NB_BEFORE=$(grep -c '^NBIRTH ' "$CAP")
./gradlew -q --no-daemon :opcua:emitProbe -Pmode=rebirth -PmqttUrl="$MQTT_TCP" -Pgrp="$HERMOD_EMIT_GROUP" -Pedg="$HERMOD_EMIT_EDGE" >>"$PROBE_LOG" 2>&1 || fail "T3 rebirth NCMD publish failed (see $PROBE_LOG)"
NB_AFTER="$NB_BEFORE"
for i in $(seq 1 20); do NB_AFTER=$(grep -c '^NBIRTH ' "$CAP"); [ "$NB_AFTER" -gt "$NB_BEFORE" ] && break; sleep 2; done
[ "$NB_AFTER" -gt "$NB_BEFORE" ] || fail "T3 no fresh NBIRTH after the rebirth NCMD (before=$NB_BEFORE after=$NB_AFTER)"
echo "[GATE] T3 OK: NBIRTH-before-NDATA host rule holds; rebirth NCMD re-issued a fresh NBIRTH"

# ---------------------------------------------------------------------------
echo "[GATE] ===== T4: fail-open — broker DOWN mid-run -> saga still terminal; broker UP -> emit resumes ====="
psql_q "TRUNCATE fault_inject, target_rows, command_audit, source_rows" >/dev/null
seed_canonical
echo "[GATE] T4 stopping the broker (emit must fail-open, saga unaffected)"
docker compose -f "$BROKER_COMPOSE" stop >/dev/null 2>&1 || fail "T4 could not stop the broker"
sleep 3
RID4="emit-failopen-$SFX"
reconcile "$RID4" "t4" >/dev/null || fail "T4 reconcile failed to start (broker down must not block the API)"
wait_node "$RID4" activateRecipe AWAITING_APPROVAL 45 || fail "T4 never reached the activate gate with the broker down"
curl -fsS -X POST "$API/api/runs/$RID4/approve" >/dev/null || fail "T4 approve failed"
curl -fsS "$API/api/runs/$RID4?wait=true" | grep -q '"completed":true' || fail "T4 saga did NOT complete with the broker down — not fail-open"
[ "$(aud opcua.call CONFIRMED)" = "1" ] || fail "T4 expected opcua.call CONFIRMED=1 (saga unaffected), got $(aud opcua.call CONFIRMED)"
echo "[GATE] T4 saga reached terminal (CONFIRMED) with the broker DOWN — emit dropped, no saga impact"

echo "[GATE] T4 restarting the broker; expect a fresh veto run's twin annotation to resume"
docker compose -f "$BROKER_COMPOSE" start >/dev/null 2>&1 || fail "T4 could not restart the broker"
wait_tcp localhost 1883 60 || fail "T4 broker did not reopen :1883"
sleep 8   # allow Paho auto-reconnect on the hermod edge AND the twin subscriber (both isAutomaticReconnect)
# CONTROLLER: T4-resume requires BOTH Paho clients (hermod PahoEdgeNodeTransport + twin HermodSubscribeConfig,
# both isAutomaticReconnect=true, cleanSession=true) to re-subscribe after the broker restart. If the twin
# subscriber does not re-consume post-restart, restart the twin here (or treat this sub-assertion as advisory).
psql_q "TRUNCATE fault_inject, target_rows, command_audit, source_rows" >/dev/null
seed_canonical; perturb "$RPM_NODE" 1200; wait_drift 20 || fail "T4 resume: twin did not report drift"
RID4B="emit-resume-$SFX"
reconcile "$RID4B" "t4b" >/dev/null || fail "T4 resume reconcile failed"
wait_node "$RID4B" activateRecipe AWAITING_APPROVAL || fail "T4 resume never reached the gate"
curl -fsS -X POST "$API/api/runs/$RID4B/reject" >/dev/null || fail "T4 resume reject failed"
curl -fsS "$API/api/runs/$RID4B?wait=true" | grep -q '"completed":false' || fail "T4 resume veto run should compensate"
wait_emit "$RID4B" RECON_FAILED 15 || fail "T4 resume: hermod did not re-emit after broker restart"
wait_recon_state RECONCILING_FAILED 30 || { curl -fsS "$DRIFT"; fail "T4 resume: twin annotation did not resume after broker restart (see the CONTROLLER note)"; }
echo "[GATE] T4 OK: fail-open under broker outage; emit + twin annotation resume after restart"

# ---------------------------------------------------------------------------
echo "[GATE] ===== T5: idempotency (+ retry path) ====="
# Idempotency: T4B's veto run has exactly one RECON_FAILED row even after extra reconcile passes (write-once).
for i in $(seq 1 5); do curl -fsS "$API/api/runs/$RID4B" >/dev/null 2>&1 || true; sleep 1; done
[ "$(emit_count "$RID4B" RECON_FAILED)" = "1" ] || fail "T5 expected exactly one RECON_FAILED governance_event for $RID4B, got $(emit_count "$RID4B" RECON_FAILED)"
DUP=$(psql_q "SELECT COALESCE(MAX(c),0) FROM (SELECT count(*) c FROM governance_event WHERE run_id='$RID4B' AND terminal GROUP BY execution_instance_id) t")
[ "$DUP" = "1" ] || fail "T5 governance_event has more than one terminal event for one execution instance of $RID4B (max=$DUP, expected 1)"
echo "[GATE] T5 idempotency OK: exactly one terminal governance_event per execution instance"

# Retry path: POST /api/runs/{id}/retry (RunController.kt) calls signalRetry THEN clearArchive. Governance events
# belong to an execution instance and are history (R01): clearArchive keeps them, and a full re-run is a new instance
# that stores its own events. CONTROLLER (#5, VERIFIED): for a TERMINAL rejected Temporal run,
# TemporalEnginePort.signalRetry signals a CLOSED workflow stub, which throws BEFORE clearArchive runs — so a live
# retry on a veto run is not cleanly exercisable via this saga (it is non-interactive, so no PARKED node to retry).
# The call below is therefore BEST-EFFORT: whatever it returns, the earlier RECON_FAILED must stay.
RC=$(curl -s -o "$WORK/t5_retry.json" -w '%{http_code}' -X POST "$API/api/runs/$RID4B/retry" -H "Idempotency-Key: gate-$(date +%s%N)-$RANDOM" -H 'Content-Type: application/json' -d '{}')
sleep 3
AFTER=$(emit_count "$RID4B" RECON_FAILED)
[ "$AFTER" -ge 1 ] || fail "T5 retry (HTTP $RC) removed the earlier RECON_FAILED governance_event of $RID4B (history must stay)"
echo "[GATE] T5 retry: POST /runs/$RID4B/retry returned $RC; the earlier RECON_FAILED event is kept ($AFTER row(s))"
echo "[GATE] T5 OK: exactly-once ledger verified (retry path exercised best-effort per the CONTROLLER note)"
# H2 item 7: once the sweeps settle, no execution seen terminal is left without its terminal event (creation
# pending) and no stored terminal event is left unsent (publish pending).
for _ in $(seq 1 30); do
  PEND=$(psql_q "SELECT count(*) FROM event_pending")
  UNSENT=$(psql_q "SELECT count(*) FROM governance_event WHERE terminal AND published_at IS NULL")
  [ "$PEND" = "0" ] && [ "$UNSENT" = "0" ] && break
  sleep 1
done
[ "$PEND" = "0" ] || fail "T5 $PEND execution(s) still pending terminal event creation: $(psql_q "SELECT string_agg(run_id || ':' || coalesce(last_error, '-'), ',') FROM event_pending")"
[ "$UNSENT" = "0" ] || fail "T5 $UNSENT stored terminal event(s) never sent"
echo "[GATE] T5 backlog OK: 0 pending creation, 0 pending publish"

# ---------------------------------------------------------------------------
echo "[GATE] ===== H3: recovery API — the ledger of stream line-1 over HTTP, with auth ====="
code() { curl -s -o /dev/null -w '%{http_code}' "$@"; }
[ "$(code "$API/api/governance/events?stream=line-1")" = "401" ] || fail "H3 events without a token must be 401"
[ "$(code -H "Authorization: Bearer $OTHER_TOKEN" "$API/api/governance/events?stream=line-1")" = "403" ] \
  || fail "H3 a token for line-2 must get 403 on line-1"
[ "$(code -H "Authorization: Bearer $RECOVERY_TOKEN" "$API/api/governance/events?stream=line-1&limit=0")" = "400" ] \
  || fail "H3 limit=0 must be 400"
DB_N=$(psql_q "SELECT count(*) FROM governance_event WHERE scope='line-1'")
DB_MAX=$(psql_q "SELECT coalesce(max(position),0) FROM governance_event WHERE scope='line-1'")
[ "$DB_N" -ge 1 ] || fail "H3 no governance event was stored under stream line-1 (is HERMOD_STREAM_REGISTRY read?)"
[ "$DB_N" = "$DB_MAX" ] || fail "H3 positions of line-1 are not gapless: $DB_N rows, max position $DB_MAX"
PAGE=$(curl -fsS -H "Authorization: Bearer $RECOVERY_TOKEN" "$API/api/governance/events?stream=line-1&after=0&limit=500") \
  || fail "H3 GET /api/governance/events failed"
API_N=$(printf %s "$PAGE" | grep -o '"eventId":"' | wc -l | tr -d ' ')
[ "$API_N" = "$DB_N" ] || fail "H3 the API returned $API_N events of line-1, the ledger holds $DB_N"
printf %s "$PAGE" | grep -q "\"nextPosition\":$DB_MAX," || fail "H3 nextPosition is not the last position $DB_MAX: $PAGE"
SNAP=$(curl -fsS -H "Authorization: Bearer $RECOVERY_TOKEN" "$API/api/governance/snapshot?stream=line-1") \
  || fail "H3 GET /api/governance/snapshot failed"
printf %s "$SNAP" | grep -q "\"position\":$DB_MAX" || fail "H3 snapshot position is not $DB_MAX: $SNAP"
! grep -q -e "$RECOVERY_TOKEN" -e "$OTHER_TOKEN" "$API_LOG" "$WORKER_LOG" "$TWIN_LOG" || fail "H3 a bearer token appears in a log"
echo "[GATE] H3 OK: 401/403/400 enforced; $API_N events of line-1 served (positions 1..$DB_MAX, nextPosition $DB_MAX); snapshot at $DB_MAX; no token in the logs"

# A twin that follows line-1 (T3) has every event up to the ledger's last position, with no recovery left. A twin that
# predates T3 reports no governanceRecovery; that is noted, not failed, so the gate runs with either.
twin_recovery() { curl -fsS "$DRIFT" | python -c 'import json, sys; r = json.load(sys.stdin).get("governanceRecovery"); print("none" if r is None else "%s %s %s %s" % (r.get("streamId"), r.get("recovering"), r.get("cursor"), r.get("lastError")))'; }
TR=""
for i in $(seq 1 15); do TR="$(twin_recovery)"; [ "$TR" = "none" ] || [ "$TR" = "line-1 False $DB_MAX None" ] && break; sleep 2; done
if [ "$TR" = "none" ]; then
  echo "[GATE] H3 twin: no governanceRecovery in /api/drift (twin without T3); recovery cursor not checked"
else
  [ "$TR" = "line-1 False $DB_MAX None" ] || fail "H3 twin recovery is not complete at position $DB_MAX (streamId recovering cursor lastError: $TR)"
  echo "[GATE] H3 twin OK: the twin follows line-1, recovery complete, cursor $DB_MAX = the ledger's last position"
fi

echo ""
echo "[GATE] PASS run-outbound-emit-gate.sh"
exit 0
