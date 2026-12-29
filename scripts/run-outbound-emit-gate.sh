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
# E07 and E08 (implementation plan section 10; H2, H3, T2, T3) run after H3 on Conductor runs of the comp-timeline
# fixture and one Temporal run, with the same twin. Every case prints one "[CASE] <id> PASS|FAIL|BLOCKED" line and
# goes into build/outbound-emit-gate/reports/<run-id>/summary.json (versions.json names the commits and images).
# Fault injection: broker stop/start, Hermod API restarts, a trigger that refuses the first store of a terminal
# event, the 'comp-query' and 'rerun-id' fault_inject hooks of ConductorEnginePort, a held lock on the stream's
# event counter, and two legacy conflicting terminal rows written into the ledger. rerunWorkflow requests and
# getWorkflow reads are counted by scripts/lib/conductor_count_proxy.py between the API and Conductor.
#
# Run from the hermod repo root with the main stack up (postgres + temporal + conductor ALREADY RUNNING) + a twin
# checkout:
#   docker compose up -d postgres temporal conductor   # reused, NOT restarted here
#   TWIN_DIR="/path/to/resequence-twin-lab" bash scripts/run-outbound-emit-gate.sh
#   # expect: [GATE] PASS run-outbound-emit-gate.sh ... exit 0
# HERMOD_EMIT_BROKER_PORT moves the broker's host port (default 1883) when 1883 is taken; a port that stays taken is
# BLOCKED, not FAIL.
#
# PROFILES (HERMOD_EMIT_GATE_PROFILE; any other value is BLOCKED, exit 2). The profile is recorded in summary.json and
# versions.json and printed in the final PASS line.
#   unsigned-direct (default): the worker writes OPC UA directly (HERMOD_APPLY_MODE=direct, bypassing Heimdall) and the
#       API and the twin read an unsigned canonical (HERMOD_REQUIRE_ATTESTATION=0). A PASS in this profile is a PASS
#       with the unsigned exception on.
#   signed: the same 31 cases with the signing bars on.
#     - Canonical: model/recipe-setpoints.yaml is published SIGNED as recipe line1@1.0.0 into a throwaway registry
#       under build/ with Bifrost's gates CLI (`provenance publish --by alice`, this checkout as the source repo; alice
#       gets a key from Bifrost's own `identity keygen`, the registry's trust anchor and a `publish` rule). The API
#       runs with HERMOD_REQUIRE_ATTESTATION=1 and the twin loads the same publication and reports it SIGNED by alice.
#     - Commands: HERMOD_APPLY_MODE=ncmd and HERMOD_REQUIRE_SIGNED_COMMANDS=true; the worker signs every write and
#       call as recipe-writer with a key file. Heimdall (bifrost `heimdall/`, built from BIFROST_DIR) bridges NCMD to
#       the OPC UA sim with REQUIRE_SIGNED_COMMAND=on, ENFORCEMENT_LOG_ONLY=off, REQUIRE_MATCHING_RULE=on, bifrost's
#       command-only example policy (heimdall/registry/policy.command.json) and a copy of heimdall/registry whose trust
#       anchor registers recipe-writer. REQUIRE_SIGNED_ACTIVATION stays off, as in the r2 NCMD gate's main run: the
#       saga's activate step is an NCMD method call authorized by the signed command policy, and no recipe activation
#       record is bound at the edge (that bar is proven by run-r2-ncmd-gate.sh B1-05).
#     - NCMD travels over a second broker (hivemq-cmd in scripts/compose/broker.yml, HERMOD_EMIT_CMD_BROKER_PORT,
#       default 1884). T4 and E07 stop the emit broker only, so the command path stays up as it does in the direct
#       profile and those cases keep their meaning (emit fail-open, not command-path loss).
#     - Profile check: before T1 and again before PASS the gate reads each launched process's own evidence (the
#       Heimdall start line and ready state, the worker's ncmd line, the API's "canonical attestation:" boot line and
#       "attested by alice" per reconciliation, the twin's /api/drift attestation, Heimdall's command ledger subjects)
#       and refuses to report PASS (FAIL, exit 1) when any setting above is off. T1, T2 and T4 also assert that their
#       writes were applied by Heimdall ([BRIDGE] APPLY lines).
#     - Keys and registries are made per run under build/outbound-emit-gate/signed/; private keys are deleted at exit.
#       Nothing signed is committed. BIFROST_DIR must point at a bifrost checkout (Maven builds the heimdall and gates
#       jars); BIFROST_SHA, when set, must equal its HEAD.
#   Negative controls (signed only, HERMOD_EMIT_GATE_CONTROL): attestation-off (HERMOD_REQUIRE_ATTESTATION=0),
#     apply-direct (HERMOD_APPLY_MODE=direct), worker-signing-optional (HERMOD_REQUIRE_SIGNED_COMMANDS unset) and
#     heimdall-unsigned (REQUIRE_SIGNED_COMMAND=off) turn one setting off; the profile check must refuse the run for
#     that setting (summary.json profileCheck), so a control run never passes.
#   Signed example:
#     HERMOD_EMIT_GATE_PROFILE=signed BIFROST_DIR=/path/to/bifrost TWIN_DIR=... bash scripts/run-outbound-emit-gate.sh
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
# ---- Profile (see PROFILES in the header). An invalid value is reported BLOCKED once the report helpers exist.
PROFILE="${HERMOD_EMIT_GATE_PROFILE:-unsigned-direct}"
CONTROL="${HERMOD_EMIT_GATE_CONTROL:-}"
PROFILE_ERROR=""
PROFILE_CHECK="not applicable ($PROFILE)"
HEIMDALL_SIGNED=on
case "$PROFILE" in
  unsigned-direct)
    [ -z "$CONTROL" ] || PROFILE_ERROR="HERMOD_EMIT_GATE_CONTROL='$CONTROL' applies to the signed profile only"
    export HERMOD_APPLY_MODE=direct   # this profile proves the direct OPC UA write path, which bypasses Heimdall; it must be named explicitly (default is ncmd)
    export HERMOD_REQUIRE_ATTESTATION=0   # this profile feeds an unsigned canonical; it names the mode so it does not depend on the default
    ;;
  signed)
    PROFILE_CHECK="pending"
    export HERMOD_APPLY_MODE=ncmd
    export HERMOD_REQUIRE_ATTESTATION=1
    export HERMOD_REQUIRE_SIGNED_COMMANDS=true
    export HERMOD_COMMAND_PRINCIPAL=recipe-writer   # HERMOD_COMMAND_KEY_FILE is set once the key exists (step S)
    export HERMOD_SPB_GROUP="${HERMOD_SPB_GROUP:-Bifrost:Line1}"
    export HERMOD_SPB_EDGE="${HERMOD_SPB_EDGE:-recipe-edge-cmd}"
    export HERMOD_EMIT_CMD_BROKER_PORT="${HERMOD_EMIT_CMD_BROKER_PORT:-1884}"
    CMD_BROKER_PORT="$HERMOD_EMIT_CMD_BROKER_PORT"
    export HERMOD_MQTT_URL="tcp://localhost:$CMD_BROKER_PORT"   # the worker's NCMD transport (Heimdall listens there)
    # A negative control turns exactly one setting off; the profile check must then refuse the run for it.
    case "$CONTROL" in
      "") ;;
      attestation-off) export HERMOD_REQUIRE_ATTESTATION=0 ;;
      apply-direct) export HERMOD_APPLY_MODE=direct ;;
      worker-signing-optional) unset HERMOD_REQUIRE_SIGNED_COMMANDS ;;
      heimdall-unsigned) HEIMDALL_SIGNED=off ;;
      *) PROFILE_ERROR="HERMOD_EMIT_GATE_CONTROL='$CONTROL' is not a control; use attestation-off, apply-direct, worker-signing-optional or heimdall-unsigned" ;;
    esac
    [ -z "${HERMOD_RECIPE_SETPOINTS:-}" ] || PROFILE_ERROR="HERMOD_RECIPE_SETPOINTS is set; the signed profile publishes its own signed canonical, unset it"
    ;;
  *) PROFILE_ERROR="HERMOD_EMIT_GATE_PROFILE='$PROFILE' is not a profile; use unsigned-direct (the default) or signed" ;;
esac
# ---- Outbound-emit wire config. Read by EmitConfig via System.getenv INSIDE the :authoring-api JVM.
# NOTE (env forwarding, grounded): the emitter lives in :authoring-api, NOT the worker. `:app`'s
# forwardHermodEnv also forwards HERMOD_EMIT_* to the worker, which ignores them (it does not emit). The
# :authoring-api `run` task forwards every HERMOD_* var from the live shell (authoring-api/build.gradle.kts),
# so EmitConfig.on()/System.getenv see HERMOD_EMIT_* in the control-plane JVM.
export HERMOD_EMIT_BROKER_PORT="${HERMOD_EMIT_BROKER_PORT:-1883}"   # host port of the broker (scripts/compose/broker.yml)
BROKER_PORT="$HERMOD_EMIT_BROKER_PORT"
export HERMOD_EMIT_MODE="${HERMOD_EMIT_MODE:-1}"
export HERMOD_EMIT_MQTT_URL="${HERMOD_EMIT_MQTT_URL:-tcp://localhost:$BROKER_PORT}"
export HERMOD_EMIT_GROUP="${HERMOD_EMIT_GROUP:-Hermod}"
export HERMOD_EMIT_EDGE="${HERMOD_EMIT_EDGE:-Governance}"
MQTT_TCP="tcp://localhost:$BROKER_PORT"
SFX="$(date +%s)"   # unique per invocation — reconcile workflowIds never collide with a stuck run's leftovers
# Conductor (E07/E08). The API reaches Conductor through the counting proxy; the Conductor workers go direct.
CSERVER="${CONDUCTOR_BASE:-http://localhost:18088}"
PROXY_PORT="${HERMOD_GATE_PROXY_PORT:-18089}"
export HERMOD_CONDUCTOR_URL="http://localhost:$PROXY_PORT/api"
export CONDUCTOR_SERVER_URL="${CONDUCTOR_SERVER_URL:-$CSERVER/api}"
PY="${PYTHON:-python}"; command -v "$PY" >/dev/null 2>&1 || PY=python3

FIX="scripts/fixtures/compose"
API="http://localhost:18090"
DRIFT="http://localhost:8081/api/drift"
WORK="build/outbound-emit-gate"
mkdir -p "$WORK"
CHECK="scripts/lib/emit_recovery_check.py"

# ---- Per-case results (summary.json + versions.json under $WORK/reports/<run-id>/) -------------------------------
# Every case below prints one "[CASE] <id> PASS|FAIL|BLOCKED" line. A case not reached because an earlier one failed
# or was blocked is BLOCKED in the summary; nothing is skipped silently. fail() ends the run as FAIL of the current
# case, blocked() as BLOCKED (a missing prerequisite); both exit non-zero.
RUN_ID="${GATE_RUN_ID:-$(date -u +%Y%m%dT%H%M%SZ)-$$}"
REPORT="$WORK/reports/$RUN_ID"; mkdir -p "$REPORT"; : > "$REPORT/cases.jsonl"
ALL_CASES="gate-T1 gate-T2 gate-T3 gate-T4 gate-T5 gate-H3 \
E07-H2-01-resend E07-H2-01-claim-fail E07-H2-03-pending-not-none E07-H2-03-rerun-once E07-H2-03-instance-id \
E07-H2-01-ledger-vs-engine E07-T3-keeps-B E07-H2-04-delayed-commit E07-H2-04-delayed-rollback E07-H3-01-paging \
E07-H3-04-read-only E08-resume-keeps-id E08-rerun-new-id E08-missing-id E08-stale-id E08-rerun-count-control \
E08-old-generation-ignored E07-consistency E07-negative-controls E07-T3-replay E07-T3-03-reconnect \
E08-conflict-confirmed-first E08-conflict-failed-first E08-conflict-consistent E08-H2-06-legacy"
CUR_CASE=""; CUR_EXPECT=""; CUR_INPUT=""; CUR_T0=0; FIRST_STOP=""
now_ms() { "$PY" -c 'import time; print(int(time.time() * 1000))'; }
case_begin() {  # $1=caseId $2=expected result $3..=input descriptors (hashed)
  CUR_CASE="$1"; CUR_EXPECT="$2"; shift 2; CUR_INPUT="$(printf '%s\n' "$CUR_CASE" "$@" | sha256sum | cut -c1-64)"
  CUR_T0=$(now_ms); echo "[GATE] ----- case $CUR_CASE: expect $CUR_EXPECT"
}
case_record() {  # $1=result $2=actual $3=skip/stop reason
  local dur=$(( $(now_ms) - CUR_T0 ))
  "$PY" - "$REPORT/cases.jsonl" "$CUR_CASE" "$1" "$CUR_EXPECT" "$2" "$3" "$CUR_INPUT" "$dur" <<'PY'
import json, sys
f, case, result, expected, actual, reason, h, dur = sys.argv[1:9]
with open(f, "a", encoding="utf-8") as out:
    out.write(json.dumps({"caseId": case, "result": result, "expected": expected, "actual": actual,
                          "skipReason": reason or None, "inputSha256": h, "durationMs": int(dur)}) + "\n")
PY
  echo "[CASE] $CUR_CASE $1 — $2${3:+ ($3)}"
}
case_pass() { case_record PASS "$1" ""; CUR_CASE=""; }
# Writes summary.json: the recorded cases plus every planned case not reached, as BLOCKED.
write_summary() {
  local overall="$1"
  GATE_PROFILE="$PROFILE" GATE_CONTROL="$CONTROL" GATE_PROFILE_CHECK="$PROFILE_CHECK" \
  "$PY" - "$REPORT" "$overall" "$FIRST_STOP" $ALL_CASES <<'PY' || true
import json, sys, os
rep, overall, stop, planned = sys.argv[1], sys.argv[2], sys.argv[3], sys.argv[4:]
profile, control, pcheck = (os.environ.get(k) for k in ("GATE_PROFILE", "GATE_CONTROL", "GATE_PROFILE_CHECK"))
cases = [json.loads(l) for l in open(os.path.join(rep, "cases.jsonl"), encoding="utf-8") if l.strip()]
seen = {c["caseId"] for c in cases}
for p in planned:
    if p not in seen:
        cases.append({"caseId": p, "result": "BLOCKED", "expected": None, "actual": None,
                      "skipReason": "not reached: " + (stop or "the run stopped early"), "inputSha256": None,
                      "durationMs": 0})
counts = {r: sum(1 for c in cases if c["result"] == r) for r in ("PASS", "FAIL", "BLOCKED")}
json.dump({"gate": "run-outbound-emit-gate.sh", "profile": profile, "control": control or None,
           "profileCheck": pcheck, "result": overall, "counts": counts, "cases": cases},
          open(os.path.join(rep, "summary.json"), "w", encoding="utf-8"), indent=2)
print("[GATE] summary: %s profile=%s (PASS %d, FAIL %d, BLOCKED %d) -> %s" % (overall, profile, counts["PASS"],
      counts["FAIL"], counts["BLOCKED"], os.path.join(rep, "summary.json")))
PY
}
write_versions() {
  { printf '{"profile":"%s","control":%s,' "$PROFILE" "$([ -n "$CONTROL" ] && printf '"%s"' "$CONTROL" || echo null)"
    printf '"hermod":"%s","hermodDirty":%s,' "$(git rev-parse HEAD)" "$([ -z "$(git status --porcelain)" ] && echo false || echo true)"
    if [ "$PROFILE" = signed ] && [ -n "${BIFROST_DIR:-}" ]; then
      printf '"bifrost":"%s","bifrostDirty":%s,' "$(git -C "$BIFROST_DIR" rev-parse HEAD 2>/dev/null || echo unknown)" \
        "$([ -z "$(git -C "$BIFROST_DIR" status --porcelain --untracked-files=no 2>/dev/null)" ] && echo false || echo true)"
    else printf '"bifrost":null,'; fi
    printf '"twin":"%s",' "$(git -C "$TWIN_DIR" rev-parse HEAD 2>/dev/null || echo unknown)"
    printf '"images":['
    docker images --digests --format '{{json .}}' 2>/dev/null \
      | "$PY" -c 'import json,sys; print(",".join(json.dumps(r["Repository"]+":"+r["Tag"]+"@"+r["Digest"]) for r in map(json.loads, sys.stdin) if any(k in r["Repository"] for k in ("hivemq","postgres","temporal","conductor"))))'
    printf ']}\n'
  } > "$REPORT/versions.json" 2>/dev/null || true
}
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
# The signed profile publishes a signed canonical instead (step S below).
if [ "$PROFILE" = unsigned-direct ] && [ -z "${HERMOD_RECIPE_SETPOINTS:-}" ]; then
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
# Signed profile (step S): throwaway registries, keys and Heimdall's command ledger. HEIMDALL_JAR is set in step S.
SIGNED_DIR="$WORK/signed"
BRIDGE_LOG="$WORK/bridge.log"
HEIMDALL_JAR=""
# Kills only the Heimdall JVMs started from this run's jar (jps -lm shows the jar path of a -jar launch).
kill_heimdall() {
  [ -n "$HEIMDALL_JAR" ] || return 0
  { jps -lm 2>/dev/null | grep -iF "$HEIMDALL_JAR" || true; } | awk '{print $1}' | while read -r p; do kill_pid_tree "$p"; done
}
PROXY_PID=""
CWORKER_LOG="$WORK/conductor-worker.log"
PROXY_LOG="$WORK/conductor-proxy.jsonl"
: > "$PROXY_LOG"

# psql_q, kill_jvms_by, native_path, wait_* come from scripts/lib/gate-common.sh (sourced above).
cleanup() {
  local rc=$?
  # An unexpected exit (a command failing under set -e outside fail/blocked) still leaves a summary, as FAIL.
  if [ ! -f "$REPORT/summary.json" ]; then
    if [ "$rc" = "0" ]; then CUR_CASE=""; FIRST_STOP="exit 0 without a summary"; fi
    stop_with FAIL "the gate exited with status $rc outside a check (see the log above)" || true
  fi
  kill_jvms_by "yggdrasil.hermod.authoring.AuthoringApplicationKt" || true
  kill_jvms_by "yggdrasil.hermod.app.WorkerKt" || true
  kill_jvms_by "yggdrasil.hermod.conductor.ConductorWorkerMainKt" || true
  kill_jvms_by "yggdrasil.hermod.opcua.SimMainKt" || true
  kill_jvms_by "yggdrasil.hermod.opcua.emit.EmitProbeMain" || true
  kill_jvms_by "ResequenceTwinControlApplication" || true
  kill_heimdall || true
  [ -n "$PROBE_PID" ] && { taskkill //F //T //PID "$PROBE_PID" >/dev/null 2>&1 || kill "$PROBE_PID" >/dev/null 2>&1 || true; }
  [ -n "$PROXY_PID" ] && { kill_pid_tree "$PROXY_PID" || true; }
  [ -s "$WORK/proxy.pid" ] && { kill_pid_tree "$(cat "$WORK/proxy.pid")" || true; rm -f "$WORK/proxy.pid"; }
  # The trigger and fault rows below are this gate's own test fixtures; leave the shared database without them.
  psql_q "DROP TRIGGER IF EXISTS gate_event_claim_fault ON governance_event; DROP FUNCTION IF EXISTS gate_event_claim_fault()" >/dev/null 2>&1 || true
  if [ "$PROFILE" = signed ]; then docker compose -f "$BROKER_COMPOSE" --profile signed down >/dev/null 2>&1 || true
  else docker compose -f "$BROKER_COMPOSE" down >/dev/null 2>&1 || true; fi
  rm -f "$RECOVERY_DIR/twin.token"   # the run's bearer token; only its SHA-256 stays in tokens.jsonl
  rm -rf "$SIGNED_DIR/keys" 2>/dev/null || true   # signed profile: the run's private keys are never kept
  write_versions
}
trap cleanup EXIT

stop_with() {  # $1=FAIL|BLOCKED $2=reason
  [ -z "$FIRST_STOP" ] && FIRST_STOP="${CUR_CASE:-setup} $1: $2"
  if [ -n "$CUR_CASE" ]; then case_record "$1" "$2" "$( [ "$1" = BLOCKED ] && echo "$2" )"
  else echo "[CASE] setup $1 — $2"; fi
  write_summary "$1"
}
fail() {
  echo "[GATE] FAIL: $*"
  stop_with FAIL "$*"
  echo "--- worker log tail ---"; tail -40 "$WORKER_LOG" 2>/dev/null || true
  echo "--- api log tail ---";    tail -40 "$API_LOG"    2>/dev/null || true
  echo "--- conductor worker log tail ---"; tail -20 "$CWORKER_LOG" 2>/dev/null || true
  echo "--- sim log tail ---";    tail -20 "$SIM_LOG"    2>/dev/null || true
  echo "--- twin log tail ---";   tail -40 "$TWIN_LOG"   2>/dev/null || true
  echo "--- probe log tail ---";  tail -10 "$PROBE_LOG"  2>/dev/null || true
  echo "--- capture tail ---";    tail -10 "$CAP"        2>/dev/null || true
  exit 1
}
blocked() {  # a missing prerequisite: never PASS, never FAIL
  echo "[GATE] BLOCKED: $*"
  stop_with BLOCKED "$*"
  exit 2
}

[ -z "$PROFILE_ERROR" ] || blocked "$PROFILE_ERROR"
echo "[GATE] profile=$PROFILE${CONTROL:+ control=$CONTROL} ; HERMOD_APPLY_MODE=$HERMOD_APPLY_MODE ; HERMOD_REQUIRE_ATTESTATION=$HERMOD_REQUIRE_ATTESTATION"
# Cross-repo dependency: the twin checkout (the dir containing control/pom.xml). Fail-closed if unset/missing.
TWIN_DIR="${TWIN_DIR:-/path/to/resequence-twin-lab}"
[ -f "$TWIN_DIR/control/pom.xml" ] || blocked "no control/pom.xml under TWIN_DIR='$TWIN_DIR' — point TWIN_DIR at the resequence-twin-lab checkout"
# Windows-mixed canonical path so the twin JVM resolves it (an MSYS /c/... path breaks a native JVM -D).
CANON="$(native_path "$(pwd)/model/recipe-setpoints.yaml")"
[ -f "$CANON" ] || blocked "missing canonical $CANON"
command -v mvn >/dev/null 2>&1 || blocked "mvn is not on PATH (the twin runs with mvn spring-boot:run)"
docker compose exec -T postgres pg_isready -U hermod >/dev/null 2>&1 || blocked "the compose postgres service is not running"
curl -sf "$CSERVER/health" 2>/dev/null | grep -q '"healthy":true' \
  || blocked "Conductor is not healthy at $CSERVER (docker compose up -d conductor)"

if [ "$PROFILE" = signed ]; then
  # Cross-repo dependency of the signed profile: a bifrost checkout (heimdall/ and gates/, the example command policy).
  BIFROST_DIR="${BIFROST_DIR:-}"
  [ -n "$BIFROST_DIR" ] || blocked "the signed profile needs BIFROST_DIR (a bifrost checkout with heimdall/ and gates/)"
  [ -f "$BIFROST_DIR/pom.xml" ] || blocked "no pom.xml under BIFROST_DIR='$BIFROST_DIR'"
  [ -f "$BIFROST_DIR/heimdall/registry/policy.command.json" ] || blocked "no heimdall/registry/policy.command.json under BIFROST_DIR"
  [ -f "$BIFROST_DIR/heimdall/registry/conformance/Line1-Mixer/1.0.0.json" ] || blocked "no heimdall/registry/conformance/Line1-Mixer/1.0.0.json under BIFROST_DIR"
  if [ -n "${BIFROST_SHA:-}" ]; then
    [ "$(git -C "$BIFROST_DIR" rev-parse HEAD 2>/dev/null)" = "$BIFROST_SHA" ] \
      || blocked "BIFROST_DIR is at $(git -C "$BIFROST_DIR" rev-parse HEAD 2>/dev/null || echo unknown), not BIFROST_SHA=$BIFROST_SHA"
  fi
  bash -c "echo > /dev/tcp/localhost/$CMD_BROKER_PORT" >/dev/null 2>&1 \
    && blocked "host port $CMD_BROKER_PORT (command broker) is already in use (set HERMOD_EMIT_CMD_BROKER_PORT)"

  echo "[GATE] step S: build Heimdall + gates (bifrost $(git -C "$BIFROST_DIR" rev-parse --short HEAD 2>/dev/null)), keys, signed canonical, edge registry"
  rm -rf "$SIGNED_DIR"; mkdir -p "$SIGNED_DIR"
  ( cd "$BIFROST_DIR" && mvn -q -pl heimdall,gates -am -DskipTests package ) >"$SIGNED_DIR/bifrost-build.log" 2>&1 \
    || { tail -40 "$SIGNED_DIR/bifrost-build.log"; fail "Heimdall/gates build failed (see $SIGNED_DIR/bifrost-build.log)"; }
  HEIMDALL_JAR="$(native_path "$BIFROST_DIR/heimdall/target/bifrost-heimdall.jar")"
  GATES_JAR="$(native_path "$BIFROST_DIR/gates/target/bifrost-gates.jar")"
  [ -f "$HEIMDALL_JAR" ] && [ -f "$GATES_JAR" ] || fail "heimdall or gates jar missing after the bifrost build"
  kill_heimdall   # an orphan of an aborted earlier run would hold Heimdall's MQTT client id
  SKEYS="$SIGNED_DIR/keys"; CREG="$SIGNED_DIR/canonical-registry"; HREG="$SIGNED_DIR/heimdall-registry"
  LEDGER="$SIGNED_DIR/command-ledger"
  mkdir -p "$SKEYS" "$CREG/identity"
  SKEYS_N="$(native_path "$(pwd)/$SKEYS")"
  # Publisher: alice, registered in the publication registry's trust anchor, holding `publish` on recipe line1.
  java -jar "$GATES_JAR" identity keygen alice --out "$SKEYS_N" 2>>"$SIGNED_DIR/publish.log" | head -1 > "$CREG/identity/authorized-keys.jsonl"
  grep -q '"alice"' "$CREG/identity/authorized-keys.jsonl" || fail "alice was not registered in the publication registry"
  cat > "$CREG/identity/activation-policy.json" <<'JSON'
{"version":"1","default":"deny","rules":[
 {"id":"publish-line1","principal":"alice","action":"publish","target":"recipe-publication","kind":"recipe-setpoints","ref":"line1"}]}
JSON
  # This checkout is the source repo: RecipePublish refuses a dirty model/recipe-setpoints.yaml and mints defRef from git.
  java -jar "$GATES_JAR" provenance publish "$(native_path "$(pwd)/$CREG")" "$(native_path "$(pwd)")" \
    model/recipe-setpoints.yaml line1 1.0.0 --by alice --by-key "$SKEYS_N/alice.key" >>"$SIGNED_DIR/publish.log" 2>&1 \
    || { cat "$SIGNED_DIR/publish.log"; fail "signed publish of model/recipe-setpoints.yaml failed"; }
  PUB_DIR="$CREG/recipe/line1/1.0.0"
  [ -f "$PUB_DIR/recipe-setpoints.yaml" ] && [ -f "$PUB_DIR/manifest.json" ] || fail "no published canonical under $PUB_DIR"
  [ -f "$PUB_DIR/manifest.dsse.json" ] || fail "no manifest.dsse.json after the signed publish (see $SIGNED_DIR/publish.log)"
  grep -q "signedBy=alice" "$SIGNED_DIR/publish.log" || fail "the publish did not report signedBy=alice"
  CANON="$(native_path "$(pwd)/$PUB_DIR/recipe-setpoints.yaml")"   # the twin loads the signed publication
  export HERMOD_RECIPE_SETPOINTS="$CANON"                            # and so does the API
  # Command signer: recipe-writer, registered in a copy of bifrost's heimdall/registry (never written in place).
  cp -r "$BIFROST_DIR/heimdall/registry" "$HREG"; mkdir -p "$HREG/identity"
  java -jar "$GATES_JAR" identity keygen recipe-writer --out "$SKEYS_N" 2>>"$SIGNED_DIR/publish.log" | head -1 \
    > "$HREG/identity/authorized-keys.jsonl"
  grep -q '"recipe-writer"' "$HREG/identity/authorized-keys.jsonl" || fail "recipe-writer was not registered in the edge's trust anchor"
  [ -f "$SKEYS/recipe-writer.key" ] || fail "keygen wrote no recipe-writer.key"
  export HERMOD_COMMAND_KEY_FILE="$SKEYS_N/recipe-writer.key"
  echo "[GATE] signed canonical $(grep -o 'sha256=[0-9a-f]*' "$SIGNED_DIR/publish.log" | head -1) signedBy=alice -> $CANON"
fi

echo "[GATE] db=$HERMOD_DB_URL ; opcua=$HERMOD_OPCUA_URL ; mqtt=$MQTT_TCP ; group/edge=$HERMOD_EMIT_GROUP/$HERMOD_EMIT_EDGE ; twin=$TWIN_DIR"

# ---------------------------------------------------------------------------
echo "[GATE] step 0: schemas (registry incl. governance_event + app command_audit/source_rows/target_rows) + fault_inject + reset"
docker compose exec -T postgres psql -U hermod -d hermod < registry/src/main/resources/registry-schema.sql >/dev/null
docker compose exec -T postgres psql -U hermod -d hermod < app/src/main/resources/schema.sql >/dev/null
psql_q "DROP TABLE IF EXISTS fault_inject; CREATE TABLE fault_inject (block_id text NOT NULL, phase text NOT NULL DEFAULT 'forward', PRIMARY KEY (block_id, phase))" >/dev/null
psql_q "TRUNCATE target_rows, source_rows, workflow_def, run_index, fault_inject, command_audit, governance_event, event_counter, event_pending, execution_instance, execution_request, stream_counter, comp_ledger" >/dev/null
echo "[GATE] schemas ensured; state reset (postgres+temporal reused from the main compose — not restarted)"

# ---------------------------------------------------------------------------
echo "[GATE] step 1: start the MQTT broker (broker.yml, hivemq-ce:latest) + wait for :$BROKER_PORT"
# Another process holding the port is a missing prerequisite, not a failure of this gate.
if bash -c "echo > /dev/tcp/localhost/$BROKER_PORT" >/dev/null 2>&1; then
  blocked "host port $BROKER_PORT is already in use (set HERMOD_EMIT_BROKER_PORT to a free port)"
fi
for p in "$PROXY_PORT" 18090 8081; do
  bash -c "echo > /dev/tcp/localhost/$p" >/dev/null 2>&1 && blocked "host port $p is already in use"
done
docker compose -f "$BROKER_COMPOSE" up -d hivemq-ce >/dev/null 2>&1 || fail "failed to start the broker (broker.yml)"
wait_tcp localhost "$BROKER_PORT" 60 || { docker compose -f "$BROKER_COMPOSE" logs --tail 40 2>/dev/null || true; fail "broker did not open :$BROKER_PORT"; }
echo "[GATE] broker up on :$BROKER_PORT"
if [ "$PROFILE" = signed ]; then
  docker compose -f "$BROKER_COMPOSE" --profile signed up -d hivemq-cmd >/dev/null 2>&1 || fail "failed to start the command broker (broker.yml hivemq-cmd)"
  wait_tcp localhost "$CMD_BROKER_PORT" 60 || fail "command broker did not open :$CMD_BROKER_PORT"
  echo "[GATE] command broker up on :$CMD_BROKER_PORT (signed profile: NCMD to Heimdall)"
fi

# ---------------------------------------------------------------------------
echo "[GATE] step 2: start the embedded Milo OPC-UA sim (shared by hermod write + twin read)"
: > "$SIM_LOG"
./gradlew -q --no-daemon :opcua:runSim >"$SIM_LOG" 2>&1 &
wait_for_log "$SIM_LOG" "OPC-UA sim listening" 90 || { cat "$SIM_LOG" 2>/dev/null || true; fail "OPC-UA sim did not start"; }
echo "[GATE] OPC-UA sim listening on $HERMOD_OPCUA_URL"

if [ "$PROFILE" = signed ]; then
  echo "[GATE] step 2b: start Heimdall (REQUIRE_SIGNED_COMMAND=$HEIMDALL_SIGNED, command policy, NCMD -> the sim)"
  rm -rf "$LEDGER"; : > "$BRIDGE_LOG"
  MQTT_URL="tcp://localhost:$CMD_BROKER_PORT" OPCUA_URL="$HERMOD_OPCUA_URL" SPB_GROUP="$HERMOD_SPB_GROUP" SPB_EDGE="$HERMOD_SPB_EDGE" \
    POLICY_PATH="$(native_path "$(pwd)/$HREG/policy.command.json")" REQUIRE_MATCHING_RULE=on \
    REGISTRY_PATH="$(native_path "$(pwd)/$HREG")" \
    CONFORMANCE_PATH="$(native_path "$(pwd)/$HREG/conformance/Line1-Mixer/1.0.0.json")" \
    COMMAND_LEDGER_PATH="$(native_path "$(pwd)/$LEDGER")" \
    REQUIRE_SIGNED_COMMAND="$HEIMDALL_SIGNED" REQUIRE_SIGNED_ACTIVATION=off ENFORCEMENT_LOG_ONLY=off HEALTH_PORT=0 \
    java -jar "$HEIMDALL_JAR" >"$BRIDGE_LOG" 2>&1 &
  wait_for_log "$BRIDGE_LOG" "\[BRIDGE\] ready" 90 || { tail -40 "$BRIDGE_LOG" 2>/dev/null || true; fail "Heimdall did not reach '[BRIDGE] ready'"; }
  echo "[GATE] Heimdall ready: $(grep -m1 -oE 'requireSignedCommand=[a-z]+ requireSignedActivation=[a-z]+ logOnly=[a-z]+ requireMatchingRule=[a-z]+' "$BRIDGE_LOG")"
fi

perturb() {  # $1=nodeId $2=value — out-of-band raw write to the sim (ungoverned drift injection)
  ./gradlew -q --no-daemon :opcua:perturb -Pnode="$1" -Pvalue="$2" >>"$PERTURB_LOG" 2>&1 || fail "perturb $1=$2 failed (see $PERTURB_LOG)"
}
RPM_NODE="ns=2;s=Recipe/Rpm"
TEMP_NODE="ns=2;s=Recipe/Temp"
seed_canonical() { perturb "$RPM_NODE" 1500; perturb "$TEMP_NODE" 200; }   # canonical baseline -> no drift

# ---------------------------------------------------------------------------
echo "[GATE] step 3: build worker + API + probe (compile :opcua test classes so the background probe starts fast)"
./gradlew -q --no-daemon :app:build -x test :authoring-api:build -x test :conductor-runtime:build -x test :opcua:testClasses >/dev/null

# Start the Paho+Tahu capture probe BEFORE the twin/API so it catches the (non-retained) startup NBIRTH.
# CONTROLLER: the probe must be CONNECTED before the API births. It is started well ahead of the twin+worker+API
# bring-up (tens of seconds), which is ample; if the startup-NBIRTH assertion below ever flakes, start the
# probe earlier or force a rebirth right after the API is up. (T2 succeeding independently proves the HOST saw
# an NBIRTH before applying an NDATA, since HermodGovernanceSubscriber ignores NDATA until birthSeen.)
CAP_OUT="$(native_path "$(pwd)/$CAP")"
echo "[GATE] step 4: start the Sparkplug capture probe (:opcua:emitProbe capture) -> $CAP"
./gradlew -q --no-daemon :opcua:emitProbe -Pmode=capture -PmqttUrl="$MQTT_TCP" -Pgrp="$HERMOD_EMIT_GROUP" -Pedg="$HERMOD_EMIT_EDGE" -Pout="$CAP_OUT" -Psecs=5400 >"$PROBE_LOG" 2>&1 &
PROBE_PID=$!

# Twin BEFORE the hermod API (Sparkplug host rule + non-retained NBIRTH): the twin subscriber ignores NDATA
# until it has seen an NBIRTH. Bringing the twin fully up (MQTT-subscribed) before the API births guarantees
# the host catches the startup NBIRTH and can annotate findings.
echo "[GATE] step 5: start twin control (drift + hermod governance subscribe enabled)"
: > "$TWIN_LOG"
start_twin() {  # starts the twin on $TWIN_STATE, appending to $TWIN_LOG (E07 restarts it on a fresh state file)
  ( cd "$TWIN_DIR" && mvn -q -f control/pom.xml spring-boot:run \
      -Dspring-boot.run.jvmArguments="-Dpbs.drift.recipe.enabled=true -Dpbs.drift.recipe.canonical-path='$CANON' -Dpbs.drift.recipe.opcua.endpoint=opc.tcp://localhost:48400 -Dhermod.subscribe.enabled=true -Dhermod.subscribe.mqtt-url=$MQTT_TCP -Dhermod.subscribe.group=$HERMOD_EMIT_GROUP -Dhermod.subscribe.edge=$HERMOD_EMIT_EDGE -Dhermod.subscribe.stream=line-1 -Dhermod.subscribe.equipment-ref=gate-line-1 -Dhermod.subscribe.state-file='$TWIN_STATE' -Dhermod.subscribe.recovery.url=$API -Dhermod.subscribe.recovery.token-file='$TWIN_TOKEN_FILE' -Dhermod.subscribe.recovery.interval-ms=5000" \
    ) >>"$TWIN_LOG" 2>&1 &
  wait_http_ok "$DRIFT" 120 || { tail -40 "$TWIN_LOG" 2>/dev/null || true; fail "twin /api/drift not up"; }
}
start_twin
echo "[GATE] twin up on 8081 (drift + hermod subscribe)"

echo "[GATE] step 6: start worker (HERMOD_APPLY_MODE=$HERMOD_APPLY_MODE, profile $PROFILE) then API (emits NBIRTH)"
: > "$WORKER_LOG"
HERMOD_WORKER_NAME=emit-w ./gradlew -q --no-daemon :app:run >"$WORKER_LOG" 2>&1 &
wait_for_log "$WORKER_LOG" "starting; polling" 60 || fail "worker did not reach 'starting; polling'"
echo "[GATE] worker up"

# Conductor workers (E07/E08 Conductor runs) and the counting proxy the API talks to Conductor through.
: > "$CWORKER_LOG"
HERMOD_WORKER_NAME=emit-cw ./gradlew -q --no-daemon :conductor-runtime:run >"$CWORKER_LOG" 2>&1 &
wait_for_log "$CWORKER_LOG" "conductor workers polling" 60 || fail "conductor workers did not reach 'conductor workers polling'"
rm -f "$WORK/proxy.pid"
"$PY" scripts/lib/conductor_count_proxy.py "$PROXY_PORT" "$CSERVER" "$(native_path "$(pwd)/$PROXY_LOG")" "$(native_path "$(pwd)/$WORK/proxy.pid")" >"$WORK/proxy.out" 2>&1 &
PROXY_PID=$!
wait_http_ok "http://localhost:$PROXY_PORT/health" 20 1 || fail "the Conductor counting proxy did not answer on :$PROXY_PORT"
echo "[GATE] conductor workers polling; counting proxy :$PROXY_PORT -> $CSERVER"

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
# E07/E08 runs comp-timeline (db.read -> db.upsert -> notify.email -> transform.map) on Conductor and Temporal.
SAVE_CODE=$(curl -s -o "$WORK/save_ct.json" -w '%{http_code}' -X POST "$API/api/workflows?version=1.0.0" -H 'Content-Type: application/json' --data-binary "@$FIX/comp-timeline.json")
[ "$SAVE_CODE" = "200" ] || fail "save comp-timeline@1.0.0 expected 200, got $SAVE_CODE ($(cat "$WORK/save_ct.json"))"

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

# ---- Signed profile: profile check and Heimdall apply counts -------------------------------------------------------
ACT_NODE="ns=2;s=Recipe/ApplyRecipe"
heimdall_applies() { local n; n=$(grep -cF "[BRIDGE] APPLY cmd=$1 ok=true" "$BRIDGE_LOG" 2>/dev/null || true); echo "${n:-0}"; }
signed_mark() { [ "$PROFILE" = signed ] || return 0; MARK_RPM=$(heimdall_applies "$RPM_NODE"); MARK_ACT=$(heimdall_applies "$ACT_NODE"); }
signed_applied() {  # $1=label $2=min Rpm writes $3=exact ApplyRecipe calls, applied by Heimdall since signed_mark
  [ "$PROFILE" = signed ] || return 0
  local rpm act; rpm=$(( $(heimdall_applies "$RPM_NODE") - MARK_RPM )); act=$(( $(heimdall_applies "$ACT_NODE") - MARK_ACT ))
  [ "$rpm" -ge "$2" ] || fail "$1 Heimdall applied $rpm Rpm write(s) for this case, expected >= $2 (the saga's writes must go through Heimdall)"
  [ "$act" = "$3" ] || fail "$1 Heimdall applied $act ApplyRecipe call(s) for this case, expected $3"
  echo "[GATE] $1 signed: Heimdall applied $rpm Rpm write(s) and $act ApplyRecipe call(s) ([BRIDGE] APPLY ok=true)"
}
# Each launched process's own evidence that it runs in the signed profile. Prints one "<setting>: <why>" line per
# setting that is off (and "[GATE] ..." info lines); prints no setting line when every setting holds. $1=start|end.
profile_violations() {
  local phase="$1" n starts req
  # Heimdall: one launch, still running, ready, enforcing, signed commands required, a matching rule required.
  [ "$(grep -c '\[BRIDGE\] start group=' "$BRIDGE_LOG" 2>/dev/null || true)" = "1" ] || echo "Heimdall: expected exactly one Heimdall start in $BRIDGE_LOG"
  { jps -lm 2>/dev/null | grep -qiF "$HEIMDALL_JAR"; } || echo "Heimdall: the Heimdall process is not running"
  grep -q "\[BRIDGE\] ready" "$BRIDGE_LOG" || echo "Heimdall: never reached ready"
  { grep -qE "\[BRIDGE\] start group=$HERMOD_SPB_GROUP edge=$HERMOD_SPB_EDGE .*requireSignedCommand=true" "$BRIDGE_LOG" \
      && grep -q "\[BRIDGE\] REQUIRE_SIGNED_COMMAND on" "$BRIDGE_LOG"; } \
    || echo "REQUIRE_SIGNED_COMMAND: Heimdall's start line does not show requireSignedCommand=true for $HERMOD_SPB_GROUP/$HERMOD_SPB_EDGE"
  { grep -qE "\[BRIDGE\] start .*logOnly=false" "$BRIDGE_LOG" && grep -q "\[BRIDGE\] enforcement = enforcing" "$BRIDGE_LOG"; } \
    || echo "ENFORCEMENT_LOG_ONLY: Heimdall is not enforcing"
  grep -qE "\[BRIDGE\] start .*requireMatchingRule=true" "$BRIDGE_LOG" || echo "REQUIRE_MATCHING_RULE: Heimdall's start line does not show requireMatchingRule=true"
  # Worker (the only process with an apply port): ncmd, signing as recipe-writer, signing required.
  if grep -q "HERMOD_APPLY_MODE=direct" "$WORKER_LOG" || ! grep -q "apply mode: ncmd" "$WORKER_LOG"; then
    echo "HERMOD_APPLY_MODE: the worker did not start in ncmd mode"
  fi
  grep -q "ncmd target spBv1.0/$HERMOD_SPB_GROUP/NCMD/$HERMOD_SPB_EDGE, commands signed as recipe-writer" "$WORKER_LOG" \
    || echo "HERMOD_COMMAND_PRINCIPAL: the worker does not sign its commands as recipe-writer"
  grep -qF "ncmd target spBv1.0/$HERMOD_SPB_GROUP/NCMD/$HERMOD_SPB_EDGE, commands signed as recipe-writer (required)" "$WORKER_LOG" \
    || echo "HERMOD_REQUIRE_SIGNED_COMMANDS: the worker does not require signed commands"
  # API: every start logged the attestation as required; every reconciliation it accepted was attested by alice.
  starts=$(( 1 + $(grep -c -- "----- gate: API start" "$API_LOG" 2>/dev/null || true) ))
  req=$(grep -c "canonical attestation: required" "$API_LOG" 2>/dev/null || true)
  if [ "${req:-0}" != "$starts" ] || grep -q "canonical attestation: not required" "$API_LOG"; then
    echo "HERMOD_REQUIRE_ATTESTATION: ${req:-0} of $starts API start(s) logged 'canonical attestation: required'"
  fi
  if grep "reconciliation canonical " "$API_LOG" | grep -qv "attested by alice"; then
    echo "HERMOD_REQUIRE_ATTESTATION: the API accepted a reconciliation canonical not attested by alice"
  fi
  if [ "$phase" = end ]; then
    n=$(grep -c "reconciliation canonical .* attested by alice" "$API_LOG" 2>/dev/null || true)
    [ "${n:-0}" -ge 4 ] || echo "HERMOD_REQUIRE_ATTESTATION: expected >= 4 reconciliations attested by alice (T1, T2, T4), saw ${n:-0}"
    # Heimdall's command ledger: something was applied, and every command it received was signed by recipe-writer.
    "$PY" - "$LEDGER" <<'PY' || echo "REQUIRE_SIGNED_COMMAND: Heimdall's command ledger does not show only recipe-writer-signed commands applied"
import json, os, sys
ev = []
for root, _, files in os.walk(sys.argv[1]):
    for name in sorted(files):
        if name.endswith(".jsonl"):
            for line in open(os.path.join(root, name), encoding="utf-8"):
                if line.strip():
                    o = json.loads(line); ev.append(o.get("event", o))
intents = [e for e in ev if e.get("phase") == "intent"]
applied = [e for e in ev if e.get("phase") == "outcome" and e.get("outcome") == "applied"]
subjects = sorted({str(e.get("subject")) for e in intents})
print("[GATE] Heimdall ledger: %d received, %d applied, subjects %s" % (len(intents), len(applied), subjects))
sys.exit(0 if applied and subjects == ["recipe-writer"] else 1)
PY
  fi
  # Twin: the canonical it loaded is the signed publication, verified, SIGNED by alice.
  curl -fsS "$DRIFT" 2>/dev/null | "$PY" -c 'import json, sys
s = json.load(sys.stdin).get("setpointStatus") or {}
a = s.get("attestation") or {}
sys.exit(0 if s.get("provenance") == "VERIFIED" and a.get("state") == "SIGNED" and a.get("publisher") == "alice" else 1)' \
    || echo "twin attestation: the twin does not report its canonical VERIFIED and SIGNED by alice"
  # What the gate exported to every process it launched.
  [ "$HERMOD_APPLY_MODE" = ncmd ] || echo "HERMOD_APPLY_MODE: the gate exported '$HERMOD_APPLY_MODE'"
  [ "$HERMOD_REQUIRE_ATTESTATION" = 1 ] || echo "HERMOD_REQUIRE_ATTESTATION: the gate exported '$HERMOD_REQUIRE_ATTESTATION'"
  [ "${HERMOD_REQUIRE_SIGNED_COMMANDS:-}" = true ] || echo "HERMOD_REQUIRE_SIGNED_COMMANDS: the gate exported '${HERMOD_REQUIRE_SIGNED_COMMANDS:-}'"
  [ "$HEIMDALL_SIGNED" = on ] || echo "REQUIRE_SIGNED_COMMAND: the gate launched Heimdall with '$HEIMDALL_SIGNED'"
  [ -f "$PUB_DIR/manifest.dsse.json" ] || echo "canonical: the publication has no manifest.dsse.json"
}
profile_check() {  # $1=start|end: refuses to go on (FAIL) when any signed setting is off
  [ "$PROFILE" = signed ] || return 0
  local out v settings
  out="$(profile_violations "$1")"
  printf '%s\n' "$out" | grep '^\[GATE\]' || true
  v="$(printf '%s\n' "$out" | grep -v '^\[GATE\]' | grep . || true)"
  if [ -n "$v" ]; then
    settings="$(printf '%s\n' "$v" | cut -d: -f1 | sort -u | paste -sd, -)"
    PROFILE_CHECK="REFUSED at $1: $settings"
    printf '%s\n' "$v" | sed 's/^/[GATE] profile check: /'
    CUR_CASE=""
    fail "profile check refused the signed profile at $1 for: $settings"
  fi
  if [ "$1" = start ]; then PROFILE_CHECK="PASS at start"; else PROFILE_CHECK="PASS at start and end"; fi
  echo "[GATE] profile check ($1): PASS - Heimdall REQUIRE_SIGNED_COMMAND on and enforcing, worker ncmd signing as recipe-writer (required), API attestation required, twin SIGNED by alice"
}
if [ "$PROFILE" = signed ]; then
  for _ in $(seq 1 20); do curl -fsS "$DRIFT" 2>/dev/null | grep -q '"attestation"' && break; sleep 2; done
  profile_check start
fi

# ---------------------------------------------------------------------------
echo "[GATE] ===== T1: happy — drift -> reconcile -> approve -> CONFIRMED emitted + twin drift CLEARED ====="
# CONTROLLER (#4, VERIFIED): the reconcile saga runs interactive=false and its human gate sets node-state
# "AWAITING_APPROVAL" (SagaWorkflowImpl.kt:75, B1), NOT "PARKED" ("PARKED" only for an interactive FAILED node, line 145).
# GovernanceEventEmitter.parked() matches =="PARKED", so RECONCILING is NEVER emitted for this flow. T1 does
# NOT assert RECONCILING (on the wire or the ledger). Loop proof = command_audit CONFIRMED + governance_event
# CONFIRMED + drift cleared. If a RECONCILING event is wanted, the emitter (or the human-gate node-state
# signal) must change — reporting per your #4 request.
case_begin gate-T1 "audit CONFIRMED, CONFIRMED emitted, twin drift cleared" "$(sha256sum "$FIX/ot-recipe-stage-activate.json")" approve
psql_q "TRUNCATE fault_inject, target_rows, command_audit, source_rows" >/dev/null
seed_canonical
signed_mark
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
signed_applied T1 1 1
echo "[GATE] T1 OK: audit CONFIRMED, CONFIRMED emitted, twin drift CLEARED (loop closed)"
case_pass "run $RID1 CONFIRMED, twin drift cleared"

# ---------------------------------------------------------------------------
echo "[GATE] ===== T2: veto — reject -> opcua.write RESTORED + RECON_FAILED emitted + twin HOST annotates RECONCILING_FAILED ====="
case_begin gate-T2 "RESTORED, RECON_FAILED emitted, twin RECONCILING_FAILED" "$(sha256sum "$FIX/ot-recipe-stage-activate.json")" reject
psql_q "TRUNCATE fault_inject, target_rows, command_audit, source_rows" >/dev/null
seed_canonical
signed_mark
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
signed_applied T2 2 0
echo "[GATE] T2 OK: veto restored the field; RECON_FAILED emitted AND applied by the twin host (RECONCILING_FAILED, runId=$RID2); drift persists"
case_pass "run $RID2 RECON_FAILED, twin RECONCILING_FAILED"

# ---------------------------------------------------------------------------
echo "[GATE] ===== T3: Sparkplug host-compliance — NBIRTH before any NDATA + rebirth NCMD re-births ====="
case_begin gate-T3 "NBIRTH before NDATA; rebirth NCMD re-births" capture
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
case_pass "NBIRTH line $NB_LINE < NDATA line $ND_LINE; NBIRTH $NB_BEFORE -> $NB_AFTER after rebirth"

# ---------------------------------------------------------------------------
echo "[GATE] ===== T4: fail-open — broker DOWN mid-run -> saga still terminal; broker UP -> emit resumes ====="
case_begin gate-T4 "saga terminal with the broker down; emit and twin annotation resume" broker-stop approve reject
psql_q "TRUNCATE fault_inject, target_rows, command_audit, source_rows" >/dev/null
seed_canonical
signed_mark
echo "[GATE] T4 stopping the broker (emit must fail-open, saga unaffected)"
docker compose -f "$BROKER_COMPOSE" stop hivemq-ce >/dev/null 2>&1 || fail "T4 could not stop the broker"
sleep 3
RID4="emit-failopen-$SFX"
reconcile "$RID4" "t4" >/dev/null || fail "T4 reconcile failed to start (broker down must not block the API)"
wait_node "$RID4" activateRecipe AWAITING_APPROVAL 45 || fail "T4 never reached the activate gate with the broker down"
curl -fsS -X POST "$API/api/runs/$RID4/approve" >/dev/null || fail "T4 approve failed"
curl -fsS "$API/api/runs/$RID4?wait=true" | grep -q '"completed":true' || fail "T4 saga did NOT complete with the broker down — not fail-open"
[ "$(aud opcua.call CONFIRMED)" = "1" ] || fail "T4 expected opcua.call CONFIRMED=1 (saga unaffected), got $(aud opcua.call CONFIRMED)"
echo "[GATE] T4 saga reached terminal (CONFIRMED) with the broker DOWN — emit dropped, no saga impact"

echo "[GATE] T4 restarting the broker; expect a fresh veto run's twin annotation to resume"
docker compose -f "$BROKER_COMPOSE" start hivemq-ce >/dev/null 2>&1 || fail "T4 could not restart the broker"
wait_tcp localhost "$BROKER_PORT" 60 || fail "T4 broker did not reopen :$BROKER_PORT"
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
signed_applied T4 3 1
echo "[GATE] T4 OK: fail-open under broker outage; emit + twin annotation resume after restart"
case_pass "runs $RID4 (broker down) and $RID4B (after restart) as expected"

# ---------------------------------------------------------------------------
echo "[GATE] ===== T5: idempotency (+ retry path) ====="
case_begin gate-T5 "one terminal event per execution; backlog 0" "$RID4B"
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
case_pass "one RECON_FAILED for $RID4B; 0 pending creation, 0 pending publish"

# ---------------------------------------------------------------------------
echo "[GATE] ===== H3: recovery API — the ledger of stream line-1 over HTTP, with auth ====="
case_begin gate-H3 "401/403/400; gapless positions; snapshot at the last position; twin cursor at the last position" line-1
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
[ "$TR" = "none" ] && fail "H3 the twin at TWIN_DIR reports no governanceRecovery; E07/E08 need the T3 twin"
case_pass "$API_N events served; snapshot at $DB_MAX; twin cursor $DB_MAX"

# ===================================================================================================================
# E07 / E08 (implementation plan section 10): Hermod and the twin across faults, on Conductor runs of comp-timeline
# (src db.read -> m db.upsert -> n notify.email -> sink transform.map) and one Temporal run of the same definition.
# These blocks write no command_audit rows, so every event carries the canonical recipe keys: every event touches the
# same twin keys as the OT saga above.
# ===================================================================================================================
psql_raw() { timeout 60 docker compose exec -T postgres psql -U hermod -d hermod -v ON_ERROR_STOP=1 -tAc "$1" 2>&1 | tr -d '\r'; }
# A Python expression over one JSON file (d = the document); prints scalars plain and lists/dicts as JSON.
tq() { "$PY" -c 'import json, sys
d = json.load(open(sys.argv[1], encoding="utf-8"))
try:
    r = eval(sys.argv[2])
except (KeyError, IndexError, TypeError):
    r = None
print(json.dumps(r, sort_keys=True) if isinstance(r, (dict, list)) else ("" if r is None else r))' "$1" "$2"; }
gkey() { echo "gate-$1-$SFX-$RANDOM"; }
ledger_max() { psql_q "SELECT coalesce(max(position),0) FROM governance_event WHERE scope='line-1'"; }
terminal_of() { psql_q "SELECT count(*) FROM governance_event WHERE execution_instance_id='$1' AND terminal"; }
terminal_id() { psql_q "SELECT event_id FROM governance_event WHERE execution_instance_id='$1' AND terminal"; }
pub_of() { psql_q "SELECT coalesce(published_at::text,'null') FROM governance_event WHERE event_id='$1'"; }
body_sha() { psql_raw "SELECT event_json FROM governance_event WHERE event_id='$1'" | sha256sum | cut -c1-64; }
proxy_lines() { wc -l < "$PROXY_LOG" | tr -d ' '; }
crun() {  # $1=Idempotency-Key $2=run body $3=out file -> HTTP code
  curl -s -o "$3" -w '%{http_code}' -X POST "$API/api/workflows/comp-timeline/1.0.0/run" -H "Idempotency-Key: $1" \
    -H 'Content-Type: application/json' --data-binary "$2"; }
cretry() {  # $1=runId $2=Idempotency-Key $3=out file $4=nodeId -> HTTP code
  curl -s -o "$3" -w '%{http_code}' -X POST "$API/api/runs/$1/retry" -H "Idempotency-Key: $2" \
    -H 'Content-Type: application/json' --data-binary "{\"nodeId\":\"${4:-}\"}"; }
# Conductor status read straight from the server (not through the counting proxy).
cstatus() { curl -fsS "$CSERVER/api/workflow/$1?includeTasks=false" 2>/dev/null | "$PY" -c 'import json, sys; print(json.load(sys.stdin).get("status", ""))'; }
wait_cstatus() {  # $1=workflowId $2=regex $3=tries
  local i st=""; for i in $(seq 1 "${3:-60}"); do st=$(cstatus "$1" || true); echo "$st" | grep -Eq "$2" && return 0; sleep 2; done
  echo "[GATE] Conductor $1 last status: $st"; return 1; }
wait_terminal() {  # $1=executionInstanceId $2=runId $3=tries (drives the read path too)
  local i; for i in $(seq 1 "${3:-45}"); do [ "$(terminal_of "$1")" = "1" ] && return 0
    curl -fsS "$API/api/runs/$2" >/dev/null 2>&1 || true; sleep 2; done; return 1; }
backlog_zero() {
  local i; for i in $(seq 1 "${1:-45}"); do
    [ "$(psql_q "SELECT count(*) FROM event_pending")" = "0" ] \
      && [ "$(psql_q "SELECT count(*) FROM governance_event WHERE terminal AND published_at IS NULL")" = "0" ] && return 0
    sleep 2; done; return 1; }
twin_json() { "$PY" "$CHECK" twin-state "$TWIN_STATE" line-1 > "$1"; }
twin_has() {  # $1=eventId $2=tries: the twin recorded the event
  local i; for i in $(seq 1 "${2:-30}"); do twin_json "$WORK/twin_now.json" \
    && [ "$(tq "$WORK/twin_now.json" "'$1' in d['events']")" = "True" ] && return 0; sleep 2; done; return 1; }
twin_at_end() {  # $1=tries: the twin's cursor reached the ledger's last position
  local i m; for i in $(seq 1 "${1:-30}"); do m=$(ledger_max); twin_json "$WORK/twin_now.json" \
    && [ "$(tq "$WORK/twin_now.json" "d['cursor']")" = "$m" ] && return 0; sleep 2; done; return 1; }
h3_dump() { "$PY" "$CHECK" h3-all "$API" "$(native_path "$(pwd)/$RECOVERY_DIR/twin.token")" line-1 "$1" "$2" > "$3"; }
stop_api() { kill_jvms_by "yggdrasil.hermod.authoring.AuthoringApplicationKt" || true; sleep 2; }
start_api() {
  echo "----- gate: API start $(date -u +%H:%M:%S) -----" >> "$API_LOG"
  ./gradlew -q --no-daemon :authoring-api:run >>"$API_LOG" 2>&1 &
  wait_http_ok "$API/api/workflows" 90 || fail "the API did not come back after a restart"
}
restart_api() { stop_api; start_api; }
cstart() {  # $1=label $2=run body; sets RUN_WF, RUN_EI, RUN_GEN (fails unless 200)
  local k out code; k=$(gkey "$1"); out="$WORK/run_$1.json"
  code=$(crun "$k" "$2" "$out"); [ "$code" = "200" ] || fail "$1: start expected 200, got $code: $(cat "$out")"
  RUN_WF=$(tq "$out" 'd["runId"]'); RUN_EI=$(tq "$out" 'd["executionInstanceId"]'); RUN_GEN=$(tq "$out" 'd.get("runGeneration")')
  [ -n "$RUN_WF" ] && [ -n "$RUN_EI" ] && [ -n "$RUN_GEN" ] || fail "$1: start answer lacks runId/executionInstanceId/runGeneration: $(cat "$out")"
}
psql_q "INSERT INTO source_rows(id,val) VALUES ('a','x'),('b','y') ON CONFLICT(id) DO UPDATE SET val=EXCLUDED.val" >/dev/null
psql_q "TRUNCATE fault_inject" >/dev/null

# ---------------------------------------------------------------------------------------------------------------
echo "[GATE] ===== E07: H2-01 redelivery, H2-02 hand-off before published_at, first-store failure ====="
case_begin E07-H2-01-resend "terminal event stored with the broker down keeps its eventId and body over 2 API restarts and 2 resends; the twin applies it once" conductor broker-stop
RS_MARK=$(( $(wc -l < "$TWIN_LOG") + 1 ))   # twin log lines from here on belong to this case
docker compose -f "$BROKER_COMPOSE" stop hivemq-ce >/dev/null 2>&1 || fail "could not stop the broker"
cstart resend '{"engine":"conductor"}'; WF_S=$RUN_WF; IS=$RUN_EI
wait_cstatus "$WF_S" '^COMPLETED$' 60 || fail "run $WF_S did not complete"
wait_terminal "$IS" "$WF_S" || fail "no terminal event stored for $IS while the broker was down"
EV_S=$(terminal_id "$IS"); SHA_S=$(body_sha "$EV_S")
[ "$(pub_of "$EV_S")" = "null" ] || fail "event $EV_S was marked published while the broker was down"
restart_api; sleep 12   # restart 1 with the broker still down; one sweep tries to send and cannot
[ "$(pub_of "$EV_S")" = "null" ] || fail "event $EV_S marked published with the broker still down"
docker compose -f "$BROKER_COMPOSE" start hivemq-ce >/dev/null 2>&1 || fail "could not start the broker"
wait_tcp localhost "$BROKER_PORT" 60 || fail "broker did not reopen :$BROKER_PORT"
for _ in $(seq 1 45); do [ "$(pub_of "$EV_S")" != "null" ] && break; sleep 2; done
[ "$(pub_of "$EV_S")" != "null" ] || fail "event $EV_S was not resent after the broker came back"
twin_has "$EV_S" 30 || fail "the twin never recorded $EV_S"
# The twin may have recorded EV_S through H3 recovery while its subscriber was still away: Sparkplug NDATA is QoS 0,
# so a resend published before the twin resubscribes never reaches it. Resend 2 must find the twin subscribed again.
for _ in $(seq 1 75); do
  tail -n +"$RS_MARK" "$TWIN_LOG" | grep -aq "hermod governance subscriber reconnected" && break; sleep 2; done
tail -n +"$RS_MARK" "$TWIN_LOG" | grep -aq "hermod governance subscriber reconnected" \
  || fail "the twin did not resubscribe within 150 s after the broker came back"
twin_json "$WORK/twin_now.json" || fail "could not read the twin state before resend 2"
DUP0=$(tq "$WORK/twin_now.json" 'd["eventsDuplicate"]')
# Resend 2 (H2-02): the hand-off happened but published_at was never written (the process died in between).
psql_q "UPDATE governance_event SET published_at=NULL WHERE event_id='$EV_S'" >/dev/null
restart_api
for _ in $(seq 1 45); do [ "$(pub_of "$EV_S")" != "null" ] && break; sleep 2; done
[ "$(pub_of "$EV_S")" != "null" ] || fail "event $EV_S was not resent after the second restart"
[ "$(body_sha "$EV_S")" = "$SHA_S" ] || fail "event $EV_S body changed across the resends"
[ "$(terminal_of "$IS")" = "1" ] && [ "$(terminal_id "$IS")" = "$EV_S" ] || fail "execution $IS no longer has exactly the terminal event $EV_S"
DUP1=$DUP0
for _ in $(seq 1 30); do twin_json "$WORK/twin_now.json"; DUP1=$(tq "$WORK/twin_now.json" 'd["eventsDuplicate"]'); [ "$DUP1" -gt "$DUP0" ] && break; sleep 2; done
[ "$DUP1" -gt "$DUP0" ] || fail "the twin did not see the second delivery of $EV_S as a duplicate (duplicates $DUP0 -> $DUP1)"
case_pass "event $EV_S: same id and body sha256 ${SHA_S:0:12} after 2 restarts and 2 resends; twin recorded it once, duplicates $DUP0 -> $DUP1"

case_begin E07-H2-01-claim-fail "first store of the terminal event refused past the 30 s freeze grace; after a restart exactly 1 terminal event, 0 pending" trigger:event-claim
OUT=$(psql_raw "CREATE OR REPLACE FUNCTION gate_event_claim_fault() RETURNS trigger LANGUAGE plpgsql AS \$f\$ BEGIN IF EXISTS (SELECT 1 FROM fault_inject WHERE phase='event-claim' AND block_id IN (NEW.execution_instance_id, '*')) THEN RAISE EXCEPTION 'injected fault: terminal event store refused for %', NEW.execution_instance_id; END IF; RETURN NEW; END \$f\$; DROP TRIGGER IF EXISTS gate_event_claim_fault ON governance_event; CREATE TRIGGER gate_event_claim_fault BEFORE INSERT ON governance_event FOR EACH ROW EXECUTE FUNCTION gate_event_claim_fault()") \
  || fail "could not install the event-claim fault trigger: $OUT"
psql_q "INSERT INTO fault_inject(block_id,phase) VALUES ('*','event-claim')" >/dev/null
cstart claimfail '{"engine":"conductor"}'; WF_R=$RUN_WF; IR=$RUN_EI
wait_cstatus "$WF_R" '^COMPLETED$' 60 || fail "run $WF_R did not complete"
A0=""; for _ in $(seq 1 45); do A0=$(psql_q "SELECT attempts FROM event_pending WHERE execution_instance_id='$IR'"); [ -n "$A0" ] && [ "$A0" -ge 1 ] && break; curl -fsS "$API/api/runs/$WF_R" >/dev/null 2>&1 || true; sleep 2; done
[ -n "$A0" ] && [ "$A0" -ge 1 ] || fail "execution $IR was not left pending creation with a failed attempt (attempts='$A0')"
psql_q "SELECT last_error FROM event_pending WHERE execution_instance_id='$IR'" | grep -q "injectedfault" || fail "pending row of $IR does not carry the injected failure"
sleep 40   # past the reconciler's 30 s freeze grace
A1=$(psql_q "SELECT attempts FROM event_pending WHERE execution_instance_id='$IR'")
FROZEN=$(psql_q "SELECT (now() - completed_at) > interval '30 seconds' FROM run_index WHERE run_id='$WF_R'")
[ "$FROZEN" = "t" ] || fail "run $WF_R is not past the freeze grace (completed_at check: '$FROZEN')"
[ "$A1" -gt "$A0" ] || fail "the sweep stopped retrying $IR once the run froze (attempts $A0 -> $A1)"
[ "$(terminal_of "$IR")" = "0" ] || fail "a terminal event for $IR was stored while the store was refused"
psql_q "DELETE FROM fault_inject WHERE phase='event-claim'" >/dev/null
restart_api
wait_terminal "$IR" "$WF_R" 45 || fail "no terminal event for $IR after the fault was cleared and the API restarted"
backlog_zero 45 || fail "creation or publish backlog not empty after the restart"
[ "$(terminal_of "$IR")" = "1" ] || fail "execution $IR has $(terminal_of "$IR") terminal events, expected 1"
EV_R=$(terminal_id "$IR"); twin_has "$EV_R" 30 || fail "the twin never recorded $EV_R"
psql_q "DROP TRIGGER IF EXISTS gate_event_claim_fault ON governance_event" >/dev/null
case_pass "store refused on $A1 attempts across the freeze grace; after restart 1 terminal event $EV_R, 0 pending creation/publish, twin recorded it"

# ---------------------------------------------------------------------------------------------------------------
echo "[GATE] ===== E07: H2-01/H2-03 compound fault — A compensated + history query down, B re-run under duplicate requests ====="
case_begin E07-H2-03-pending-not-none "A fails and compensates; its history query fails from the first read; A's terminal event stays pending (not NONE)" comp-query:A '{"engine":"conductor","failAtBlockId":"transform.map"}'
CURSOR0=$(ledger_max)
psql_q "INSERT INTO fault_inject(block_id,phase) VALUES ('*','comp-query')" >/dev/null   # before A starts: A's first read fails too
cstart A '{"engine":"conductor","failAtBlockId":"transform.map"}'; WF=$RUN_WF; IA=$RUN_EI; GA=$RUN_GEN
wait_cstatus "$WF" '^(FAILED|TERMINATED)$' 60 || fail "A ($WF) did not fail"
"$PY" "$CHECK" conductor-run "$CSERVER/api" "$WF" > "$WORK/e07_a_conductor.json" || fail "could not read A from Conductor"
COMP_OK=""
for _ in $(seq 1 45); do
  "$PY" "$CHECK" conductor-comp "$CSERVER/api" "$WF" comp-timeline-compensation > "$WORK/e07_a_comp.json" 2>/dev/null || true
  COMP_OK=$(tq "$WORK/e07_a_comp.json" 'len(d["compensations"]) == 1 and d["compensations"][0]["status"] == "COMPLETED" and len(d["compensations"][0]["tasks"]) >= 1 and all(t["status"] == "COMPLETED" for t in d["compensations"][0]["tasks"])')
  [ "$COMP_OK" = "True" ] && break; sleep 2
done
[ "$COMP_OK" = "True" ] || fail "Conductor did not record one completed compensation of A: $(cat "$WORK/e07_a_comp.json" 2>/dev/null)"
# Only A's query fails from here on (B's reads must work).
psql_q "BEGIN; DELETE FROM fault_inject WHERE phase='comp-query'; INSERT INTO fault_inject(block_id,phase) VALUES ('$IA','comp-query'); COMMIT" >/dev/null
A_ROWS=$(psql_q "SELECT count(*) FROM comp_ledger WHERE execution_instance_id='$IA' AND compensated AND outcome='COMPENSATED'")
A_ALL=$(psql_q "SELECT count(*) FROM comp_ledger WHERE execution_instance_id='$IA'")
[ "$A_ROWS" -ge 1 ] || fail "comp_ledger holds no COMPENSATED row of A ($IA)"
PA=""; for _ in $(seq 1 45); do PA=$(psql_q "SELECT attempts FROM event_pending WHERE execution_instance_id='$IA'"); [ -n "$PA" ] && [ "$PA" -ge 1 ] && break; sleep 2; done
[ -n "$PA" ] && [ "$PA" -ge 1 ] || fail "A ($IA) is not pending creation with a failed attempt"
psql_q "SELECT last_error FROM event_pending WHERE execution_instance_id='$IA'" | grep -q "compensationhistoryqueryfailed" || fail "A's pending row does not carry the injected query failure"
[ "$(terminal_of "$IA")" = "0" ] || fail "A got a terminal event while its history query fails (NONE must not be decided)"
case_pass "A=$IA generation $GA: Conductor FAILED, 1 compensation COMPLETED ($A_ROWS comp_ledger rows COMPENSATED); 1 pending creation, 0 terminal events"

case_begin E07-H2-03-rerun-once "5 retry requests with one key (3 concurrent): one B issued, rerunWorkflow sent once; getWorkflow counted apart" "$WF" duplicate-key
L0=$(( $(proxy_lines) + 1 ))
KB=$(gkey B); PIDS=""
for n in 1 2 3; do ( cretry "$WF" "$KB" "$WORK/e07_b_$n.json" > "$WORK/e07_b_$n.code" ) & PIDS="$PIDS $!"; done
for p in $PIDS; do wait "$p" || true; done
cretry "$WF" "$KB" "$WORK/e07_b_4.json" > "$WORK/e07_b_4.code"
wait_cstatus "$WF" '^COMPLETED$' 90 || fail "B (re-run of $WF) did not complete"
cretry "$WF" "$KB" "$WORK/e07_b_5.json" > "$WORK/e07_b_5.code"
IB=$("$PY" - "$WORK" <<'PY'
import json, os, sys
ids, bad = set(), []
for n in range(1, 6):
    code = open(os.path.join(sys.argv[1], f"e07_b_{n}.code")).read().strip()
    try:
        body = json.load(open(os.path.join(sys.argv[1], f"e07_b_{n}.json"), encoding="utf-8"))
    except ValueError:
        body = {}
    if code == "200" or (code == "409" and body.get("error") == "request-in-progress"):
        ids.add(body.get("executionInstanceId"))
    else:
        bad.append(f"request {n}: {code} {body}")
print(ids.pop() if len(ids) == 1 and not bad else "BAD " + repr(sorted(map(str, ids))) + " " + "; ".join(bad))
PY
)
case "$IB" in BAD*) fail "duplicate requests did not all answer with one execution instance: $IB";; esac
[ "$IB" != "$IA" ] || fail "B reuses A's execution instance id"
"$PY" "$CHECK" proxy-count "$PROXY_LOG" "$WF" "$L0" > "$WORK/e07_proxy.json"
RERUNS=$(tq "$WORK/e07_proxy.json" 'd["rerunWorkflow"]'); GETS=$(tq "$WORK/e07_proxy.json" 'd["getWorkflow"]')
[ "$RERUNS" = "1" ] || fail "rerunWorkflow requests for $WF: $RERUNS, expected exactly 1"
ISSUED=$(psql_q "SELECT count(*) FROM execution_instance WHERE origin='RERUN' AND previous_instance_id='$IA'")
REQS=$(psql_q "SELECT count(*) FROM execution_request WHERE idempotency_key='$KB'")
GB=$(psql_q "SELECT run_generation FROM execution_instance WHERE execution_instance_id='$IB'")
[ "$ISSUED" = "1" ] && [ "$REQS" = "1" ] || fail "B issued $ISSUED time(s), request rows $REQS (expected 1 and 1)"
[ -n "$GB" ] && [ "$GB" -gt "$GA" ] || fail "B's generation '$GB' is not above A's $GA"
case_pass "rerunWorkflow 1, getWorkflow $GETS (separate count); one instance B=$IB generation $GB; answers $(cat "$WORK"/e07_b_[1-5].code | tr '\n' ' ')"

case_begin E07-H2-03-instance-id "B's id equal in the stored request, the sent rerunWorkflow input, B's tasks and B's comp_ledger rows; differs from A; A keeps its own rows; business input unchanged" "$WF"
STORED=$(psql_q "SELECT execution_instance_id FROM execution_request WHERE idempotency_key='$KB'")
SENT=$(tq "$WORK/e07_proxy.json" 'd["rerunBodies"][0]["body"]["workflowInput"]["executionInstanceId"]')
"$PY" "$CHECK" conductor-run "$CSERVER/api" "$WF" > "$WORK/e07_b_conductor.json" || fail "could not read B from Conductor"
RECEIVED=$(tq "$WORK/e07_b_conductor.json" 'd["firstTask"]["input"]["_executionInstanceId"]')
B_TASK_IDS=$(tq "$WORK/e07_b_conductor.json" 'sorted({t["executionInstanceId"] for t in d["tasks"] if t["executionInstanceId"]})')
A_RECEIVED=$(tq "$WORK/e07_a_conductor.json" 'd["firstTask"]["input"]["_executionInstanceId"]')
B_LEDGER=$(psql_q "SELECT coalesce(string_agg(DISTINCT execution_instance_id, ','),'') FROM comp_ledger WHERE workflow_id='$WF' AND execution_instance_id <> '$IA'")
A_COMP_IDS=$(tq "$WORK/e07_a_comp.json" 'sorted({t["executionInstanceId"] for t in d["compensations"][0]["tasks"] if t["executionInstanceId"]})')
[ "$STORED" = "$IB" ] || fail "stored request id $STORED != B $IB"
[ "$SENT" = "$IB" ] || fail "rerunWorkflow carried executionInstanceId '$SENT', B is $IB"
[ "$RECEIVED" = "$IB" ] || fail "B's first task received '$RECEIVED', B is $IB"
[ "$B_TASK_IDS" = "[\"$IB\"]" ] || fail "B's tasks received ids $B_TASK_IDS"
[ "$B_LEDGER" = "$IB" ] || fail "comp_ledger rows of $WF outside A carry '$B_LEDGER', expected B $IB"
[ "$A_RECEIVED" = "$IA" ] || fail "A's first task received '$A_RECEIVED', A is $IA"
[ "$A_COMP_IDS" = "[\"$IA\"]" ] || fail "A's compensation tasks carried ids $A_COMP_IDS"
[ "$(psql_q "SELECT count(*) FROM comp_ledger WHERE execution_instance_id='$IA'")" = "$A_ALL" ] || fail "A's comp_ledger rows changed during B"
[ "$(psql_q "SELECT count(*) FROM comp_ledger WHERE execution_instance_id='$IB' AND compensated")" = "0" ] || fail "B compensated something"
[ "$(psql_q "SELECT execution_instance_id || ':' || run_generation FROM event_pending WHERE execution_instance_id='$IA'")" = "$IA:$GA" ] \
  || fail "A's pending row no longer names A and its generation"
INPUT_CHECK=$("$PY" - "$WORK/e07_a_conductor.json" "$WORK/e07_proxy.json" <<'PY'
import json, sys
a = json.load(open(sys.argv[1], encoding="utf-8"))["input"]
sent = json.load(open(sys.argv[2], encoding="utf-8"))["rerunBodies"][0]["body"]["workflowInput"]
business = lambda d: {k: v for k, v in d.items() if not k.startswith("_") and k != "executionInstanceId"}
hooks = sorted(k for k in sent if k.startswith("_"))
changed = sorted(k for k in set(business(a)) | set(business(sent)) if business(a).get(k) != business(sent).get(k))
print("ok" if not hooks and not changed and any(k.startswith("_") for k in a) else f"hooks={hooks} changed={changed} a_hooks={sorted(k for k in a if k.startswith('_'))}")
PY
)
[ "$INPUT_CHECK" = "ok" ] || fail "re-run input check: $INPUT_CHECK"
case_pass "stored=sent=B tasks=B comp_ledger rows=$IB; A=$IA in A's tasks, compensation and pending row; business input unchanged, 0 test hooks left"

case_begin E07-H2-01-ledger-vs-engine "restart the emitter and clear A's fault; from the cursor before A: A RECON_FAILED/COMPENSATED and B CONFIRMED/NONE, one each; engine terminal set = ledger; 0 pending" "$CURSOR0"
twin_json "$WORK/twin_before_late_a.json"
stop_api
psql_q "DELETE FROM fault_inject WHERE phase='comp-query'" >/dev/null
start_api
backlog_zero 45 || fail "creation/publish backlog not empty after the restart: $(psql_q "SELECT string_agg(execution_instance_id || ':' || coalesce(last_error,'-'), ',') FROM event_pending")"
h3_dump "$CURSOR0" 100 "$WORK/e07_h3_from_cursor0.json" || fail "H3 read from $CURSOR0 broke the paging rules: $(tq "$WORK/e07_h3_from_cursor0.json" 'd["problems"]')"
"$PY" "$CHECK" conductor-comp "$CSERVER/api" "$WF" comp-timeline-compensation > "$WORK/e07_comp_final.json"
LEDGER_CHECK=$("$PY" - "$WORK/e07_h3_from_cursor0.json" "$IA" "$IB" "$GA" "$GB" "$(tq "$WORK/e07_a_conductor.json" 'd["status"]')" "$(cstatus "$WF")" "$WORK/e07_comp_final.json" <<'PY'
import json, sys
h3, ia, ib, ga, gb, eng_a, eng_b, compf = sys.argv[1:9]
evs = json.load(open(h3, encoding="utf-8"))["events"]
comp = json.load(open(compf, encoding="utf-8"))["compensations"]
term = [e for e in evs if e.get("type") in ("CONFIRMED", "RECON_FAILED")]
other = [e for e in evs if e not in term]
problems = []
got = {(e.get("executionInstanceId"), e.get("type"), e.get("compOutcome"), e.get("runGeneration")) for e in term}
want = {(ia, "RECON_FAILED", "COMPENSATED", int(ga)), (ib, "CONFIRMED", "NONE", int(gb))}
if len(term) != 2 or got != want:
    problems.append(f"terminal events after the cursor {sorted(map(str, got))} (n={len(term)}), expected {sorted(map(str, want))}")
for e in other:
    if e.get("type") != "RECONCILING" or e.get("executionInstanceId") not in (ia, ib):
        problems.append(f"unexpected event {e.get('type')} of {e.get('executionInstanceId')}")
engine = {ia: {"FAILED": "RECON_FAILED", "TERMINATED": "RECON_FAILED"}.get(eng_a), ib: {"COMPLETED": "CONFIRMED"}.get(eng_b)}
ledger = {e["executionInstanceId"]: e["type"] for e in term}
if engine != ledger:
    problems.append(f"engine terminal set {engine} != ledger {ledger}")
if len(comp) != 1:
    problems.append(f"{len(comp)} compensation workflows for the run, expected 1 (A only)")
pa = [e["position"] for e in term if e["executionInstanceId"] == ia]
pb = [e["position"] for e in term if e["executionInstanceId"] == ib]
late = bool(pa and pb and pa[0] > pb[0])
print("ok late=%s" % late if not problems else "; ".join(problems))
PY
)
case "$LEDGER_CHECK" in ok*) ;; *) fail "ledger vs engine: $LEDGER_CHECK";; esac
[ "$LEDGER_CHECK" = "ok late=True" ] || fail "A's terminal event was not created after B's (the late-A condition was not produced): $LEDGER_CHECK"
[ "$(psql_q "SELECT count(*) FROM comp_ledger WHERE execution_instance_id='$IA' AND compensated")" = "$A_ROWS" ] || fail "A's compensation rows changed"
EV_A=$(terminal_id "$IA"); EV_B=$(terminal_id "$IB")
case_pass "A $EV_A RECON_FAILED/COMPENSATED gen $GA stored after B $EV_B CONFIRMED/NONE gen $GB; engine {A:FAILED,B:COMPLETED} = ledger; 1 compensation workflow; 0 pending creation/publish"

case_begin E07-T3-keeps-B "the twin keeps B's state when A's terminal event arrives late; A's event is recorded and ignored" "$EV_A" "$EV_B"
twin_has "$EV_A" 30 || fail "the twin never recorded A's late event $EV_A"
twin_at_end 30 || fail "the twin's cursor did not reach the ledger's last position"
KEEP=$("$PY" - "$WORK/twin_now.json" "$WORK/twin_before_late_a.json" "$WORK/e07_h3_from_cursor0.json" "$IB" "$GB" "$EV_B" <<'PY'
import json, sys
now, before, h3, ib, gb, evb = sys.argv[1:7]
now = json.load(open(now, encoding="utf-8")); before = json.load(open(before, encoding="utf-8"))
keys = sorted({n["logicalKey"] for e in json.load(open(h3, encoding="utf-8"))["events"] if e["eventId"] == evb for n in e["nodes"]})
out = []
for k in keys:
    a = now["keys"][k]["annotation"]
    if (a.get("executionInstanceId"), a.get("state"), a.get("runGeneration")) != (ib, "CLEARED", int(gb)):
        out.append(f"{k}: {a.get('state')}/{a.get('executionInstanceId')}/{a.get('runGeneration')}")
    ign0 = before["keys"].get(k, {}).get("ignored", 0); ign1 = now["keys"][k]["ignored"]
    if ign1 <= ign0:
        out.append(f"{k}: ignored count {ign0} -> {ign1} (A's event was not judged older)")
print("ok " + ",".join(keys) if keys and not out else "; ".join(out) or "no keys")
PY
)
case "$KEEP" in ok*) ;; *) fail "twin after late A: $KEEP";; esac
case_pass "keys ${KEEP#ok } show B CLEARED gen $GB; A's late event $EV_A recorded and ignored"

# ---------------------------------------------------------------------------------------------------------------
echo "[GATE] ===== E07: H2-04 delayed transaction on the stream's event counter (commit and rollback) ====="
for MODE in commit rollback; do
  case_begin "E07-H2-04-delayed-$MODE" "an event is held behind a 30 s counter lock ($MODE); no event appears at or below a position already read" "$MODE"
  M0=$(ledger_max); END=$( [ "$MODE" = commit ] && echo COMMIT || echo ROLLBACK )
  ( docker compose exec -T postgres psql -U hermod -d hermod -v ON_ERROR_STOP=1 \
      -c "BEGIN; SELECT last_position FROM event_counter WHERE scope='line-1' FOR UPDATE; SELECT pg_sleep(30); $END;" ) \
      >"$WORK/e07_hold_$MODE.log" 2>&1 &
  HOLD=$!
  sleep 3
  cstart "hold-$MODE" '{"engine":"conductor"}'; WF_H=$RUN_WF; IH=$RUN_EI
  wait_cstatus "$WF_H" '^COMPLETED$' 30 || fail "run $WF_H did not complete during the hold"
  : > "$WORK/e07_polls_$MODE.jsonl"; HELD=0
  for i in $(seq 1 40); do
    kill -0 "$HOLD" 2>/dev/null && ALIVE=1 || ALIVE=0
    [ "$ALIVE" = 1 ] && [ "$(terminal_of "$IH")" = "0" ] && HELD=1
    curl -fsS -H "Authorization: Bearer $RECOVERY_TOKEN" "$API/api/governance/events?stream=line-1&after=$M0&limit=100" >> "$WORK/e07_polls_$MODE.jsonl" 2>/dev/null || true
    echo >> "$WORK/e07_polls_$MODE.jsonl"
    [ "$ALIVE" = 0 ] && [ "$(terminal_of "$IH")" = "1" ] && break
    sleep 1
  done
  wait "$HOLD" || fail "the holding transaction failed: $(cat "$WORK/e07_hold_$MODE.log")"
  [ "$HELD" = "1" ] || fail "the run's terminal event was never held behind the lock (the hold ended first)"
  wait_terminal "$IH" "$WF_H" 30 || fail "no terminal event for $IH after the hold ended"
  POLLS=$("$PY" - "$WORK/e07_polls_$MODE.jsonl" "$M0" <<'PY'
import json, sys
seen_max, seen, bad, n = int(sys.argv[2]), set(), [], 0
for line in open(sys.argv[1], encoding="utf-8"):
    if not line.strip():
        continue
    n += 1
    pos = [e["position"] for e in json.loads(line)["events"]]
    for p in pos:
        if p not in seen and p <= seen_max:
            bad.append(f"position {p} appeared after {seen_max} had been read")
    seen |= set(pos); seen_max = max([seen_max] + pos)
print("ok %d polls" % n if n and not bad else ("; ".join(bad) or "no polls"))
PY
)
  case "$POLLS" in ok*) ;; *) fail "H2-04 $MODE: $POLLS";; esac
  P_H=$(psql_q "SELECT position FROM governance_event WHERE execution_instance_id='$IH' AND terminal")
  [ "$P_H" -gt "$M0" ] || fail "terminal event of $IH at position $P_H, not after $M0"
  [ "$(psql_q "SELECT count(*) FROM governance_event WHERE scope='line-1'")" = "$(ledger_max)" ] || fail "positions of line-1 are no longer gapless"
  backlog_zero 30 || fail "backlog not empty after the hold"
  case_pass "event of $IH held while the lock was taken, stored at position $P_H after the $MODE; ${POLLS#ok } with no event behind a read position; positions gapless"
done

# ---------------------------------------------------------------------------------------------------------------
echo "[GATE] ===== E07: H3-01 paging and H3-04 read-only ====="
case_begin E07-H3-01-paging "pages of 2 and one page of 500 give the same events; no duplicate or gap; an empty page keeps the cursor" line-1
h3_dump 0 2 "$WORK/h3_p2.json" || fail "limit=2 paging broke the rules: $(tq "$WORK/h3_p2.json" 'd["problems"]')"
h3_dump 0 500 "$WORK/h3_p500.json" || fail "limit=500 read broke the rules: $(tq "$WORK/h3_p500.json" 'd["problems"]')"
SAME=$(tq "$WORK/h3_p2.json" '[e["eventId"] for e in d["events"]]'); SAME5=$(tq "$WORK/h3_p500.json" '[e["eventId"] for e in d["events"]]')
N_EV=$(tq "$WORK/h3_p500.json" 'len(d["events"])'); PAGES=$(tq "$WORK/h3_p2.json" 'd["pages"]')
[ "$SAME" = "$SAME5" ] || fail "limit=2 pages and one limit=500 page returned different events"
[ "$N_EV" -ge 3 ] && [ "$PAGES" -ge 2 ] || fail "too few events ($N_EV) or pages ($PAGES) to show paging"
MAXP=$(ledger_max)
EMPTY=$(curl -fsS -H "Authorization: Bearer $RECOVERY_TOKEN" "$API/api/governance/events?stream=line-1&after=$MAXP&limit=5")
printf %s "$EMPTY" | grep -q '"events":\[\]' && printf %s "$EMPTY" | grep -q "\"nextPosition\":$MAXP," || fail "empty page did not keep the cursor at $MAXP: $EMPTY"
case_pass "$N_EV events in $PAGES pages of 2 = one page of 500; empty page after $MAXP keeps nextPosition $MAXP"

case_begin E07-H3-04-read-only "40 GETs of events and snapshot change no run, execution, command, row, event or engine request count" line-1
counts() { psql_q "SELECT (SELECT count(*) FROM run_index) || ':' || (SELECT count(*) FROM execution_instance) || ':' || (SELECT count(*) FROM command_audit) || ':' || (SELECT count(*) FROM target_rows) || ':' || (SELECT count(*) FROM governance_event)"; }
C0=$(counts); PL0=$(grep -c '"method": "POST"' "$PROXY_LOG" || true)
for i in $(seq 1 20); do
  curl -fsS -o /dev/null -H "Authorization: Bearer $RECOVERY_TOKEN" "$API/api/governance/events?stream=line-1&after=0&limit=50" || fail "H3 events GET failed"
  curl -fsS -o /dev/null -H "Authorization: Bearer $RECOVERY_TOKEN" "$API/api/governance/snapshot?stream=line-1" || fail "H3 snapshot GET failed"
done
C1=$(counts); PL1=$(grep -c '"method": "POST"' "$PROXY_LOG" || true)
[ "$C0" = "$C1" ] && [ "$PL0" = "$PL1" ] || fail "H3 GETs changed counts: $C0 -> $C1, engine POSTs $PL0 -> $PL1"
case_pass "runs:executions:commands:rows:events $C0 unchanged; engine POSTs $PL0 unchanged"

# ---------------------------------------------------------------------------------------------------------------
echo "[GATE] ===== E08: resume keeps the instance, full re-run issues a new one, missing/stale id stops the re-run ====="
case_begin E08-resume-keeps-id "Temporal retry of a PARKED node keeps the execution id and generation; a repeated key resumes nothing more" temporal interactive
psql_q "INSERT INTO fault_inject(block_id) VALUES ('transform.map') ON CONFLICT DO NOTHING" >/dev/null
RUN_T="e08-resume-$SFX"; KT=$(gkey resume-start)
C=$(crun "$KT" "{\"runId\":\"$RUN_T\",\"interactive\":true}" "$WORK/e08_t.json")
[ "$C" = "200" ] || fail "Temporal start expected 200, got $C: $(cat "$WORK/e08_t.json")"
IT=$(tq "$WORK/e08_t.json" 'd["executionInstanceId"]'); GT=$(tq "$WORK/e08_t.json" 'd["runGeneration"]')
wait_node "$RUN_T" sink PARKED 45 || fail "sink of $RUN_T never PARKED"
psql_q "DELETE FROM fault_inject WHERE block_id='transform.map'" >/dev/null
KR=$(gkey resume)
C1=$(cretry "$RUN_T" "$KR" "$WORK/e08_r1.json" sink); C2=$(cretry "$RUN_T" "$KR" "$WORK/e08_r2.json" sink)
[ "$C1" = "200" ] && [ "$C2" = "200" ] || fail "resume answers $C1/$C2: $(cat "$WORK/e08_r1.json") $(cat "$WORK/e08_r2.json")"
for f in e08_r1 e08_r2; do
  [ "$(tq "$WORK/$f.json" 'd["executionInstanceId"]')" = "$IT" ] && [ "$(tq "$WORK/$f.json" 'd.get("runGeneration")')" = "$GT" ] \
    || fail "resume $f answered $(cat "$WORK/$f.json"), expected instance $IT generation $GT"
done
curl -fsS "$API/api/runs/$RUN_T?wait=true" | grep -q '"completed":true' || fail "$RUN_T did not complete after the resume"
[ "$(psql_q "SELECT count(*) FROM execution_instance WHERE run_id='$RUN_T'")" = "1" ] || fail "the resume issued another execution instance"
[ "$(psql_q "SELECT count(*) FROM execution_request WHERE idempotency_key='$KR'")" = "1" ] || fail "the repeated key was stored twice"
wait_terminal "$IT" "$RUN_T" 30 || fail "no terminal event for $IT"
[ "$(psql_q "SELECT event_type || ':' || run_generation FROM governance_event WHERE execution_instance_id='$IT' AND terminal")" = "CONFIRMED:$GT" ] \
  || fail "the resumed run's terminal event does not carry generation $GT"
case_pass "$RUN_T kept instance $IT generation $GT through PARKED -> retry (key sent twice) -> CONFIRMED"

case_begin E08-rerun-new-id "a full re-run under the same runId gets a new execution id and a larger generation" "$WF"
[ "$IB" != "$IA" ] && [ "$GB" -gt "$GA" ] && [ "$(psql_q "SELECT count(DISTINCT execution_instance_id) FROM execution_instance WHERE run_id='$WF' AND state <> 'REFUSED'")" = "2" ] \
  || fail "run $WF: A $IA/$GA, B $IB/$GB"
case_pass "run $WF: A $IA gen $GA -> B $IB gen $GB"

cstart X '{"engine":"conductor","failAtBlockId":"transform.map"}'; WF_X=$RUN_WF; IX=$RUN_EI
wait_cstatus "$WF_X" '^(FAILED|TERMINATED)$' 60 || fail "X ($WF_X) did not fail"
wait_terminal "$IX" "$WF_X" 45 || fail "no terminal event for X ($IX)"
backlog_zero 45 || fail "backlog not empty before the refused re-runs"
for MODE in missing stale; do
  case "$MODE" in missing) WHY="missing executionInstanceId";; stale) WHY="reuse the earlier execution's id";; esac
  case_begin "E08-$MODE-id" "rerunWorkflow 0 and refusal '$WHY' recorded; no side effects" "$WF_X" "rerun-id:$MODE"
  psql_q "INSERT INTO fault_inject(block_id,phase) VALUES ('$MODE','rerun-id')" >/dev/null
  L=$(( $(proxy_lines) + 1 ))
  S0="$(cstatus "$WF_X"):$(psql_q "SELECT count(*) FROM comp_ledger WHERE workflow_id='$WF_X'"):$(psql_q "SELECT count(*) FROM governance_event"):$(psql_q "SELECT execution_instance_id FROM run_index WHERE run_id='$WF_X'")"
  K=$(gkey "$MODE"); C=$(cretry "$WF_X" "$K" "$WORK/e08_$MODE.json")
  [ "$C" = "409" ] && [ "$(tq "$WORK/e08_$MODE.json" 'd["error"]')" = "rerun-refused" ] || fail "expected 409 rerun-refused, got $C: $(cat "$WORK/e08_$MODE.json")"
  tq "$WORK/e08_$MODE.json" 'd["reason"]' | grep -qF "$WHY" || fail "refusal reason '$(tq "$WORK/e08_$MODE.json" 'd["reason"]')' does not name '$WHY'"
  "$PY" "$CHECK" proxy-count "$PROXY_LOG" "$WF_X" "$L" > "$WORK/e08_${MODE}_proxy.json"
  RR=$(tq "$WORK/e08_${MODE}_proxy.json" 'd["rerunWorkflow"]'); GG=$(tq "$WORK/e08_${MODE}_proxy.json" 'd["getWorkflow"]')
  [ "$RR" = "0" ] || fail "$RR rerunWorkflow request(s) sent although the id was $MODE"
  [ "$GG" -ge 1 ] || fail "no getWorkflow read was counted; the refusal did not happen at the send step"
  REF=$(psql_raw "SELECT state || '|' || coalesce(refusal,'') FROM execution_instance WHERE execution_instance_id=(SELECT execution_instance_id FROM execution_request WHERE idempotency_key='$K')")
  case "$REF" in REFUSED\|*"$WHY"*) ;; *) fail "the refused instance is recorded as '$REF'";; esac
  sleep 3
  S1="$(cstatus "$WF_X"):$(psql_q "SELECT count(*) FROM comp_ledger WHERE workflow_id='$WF_X'"):$(psql_q "SELECT count(*) FROM governance_event"):$(psql_q "SELECT execution_instance_id FROM run_index WHERE run_id='$WF_X'")"
  [ "$S0" = "$S1" ] || fail "side effects of the refused re-run: $S0 -> $S1"
  psql_q "DELETE FROM fault_inject WHERE phase='rerun-id'" >/dev/null
  case_pass "409 rerun-refused '$(tq "$WORK/e08_$MODE.json" 'd["reason"]' | cut -c1-80)'; rerunWorkflow 0, getWorkflow $GG; instance REFUSED; status:comp rows:events:current $S0 unchanged"
done
case_begin E08-rerun-count-control "with the hooks off, the same counter sees exactly 1 rerunWorkflow for one retry" "$WF_X"
L=$(( $(proxy_lines) + 1 )); K=$(gkey control); C=$(cretry "$WF_X" "$K" "$WORK/e08_control.json")
[ "$C" = "200" ] || fail "control retry expected 200, got $C: $(cat "$WORK/e08_control.json")"
IX2=$(tq "$WORK/e08_control.json" 'd["executionInstanceId"]')
wait_cstatus "$WF_X" '^COMPLETED$' 90 || fail "control re-run of $WF_X did not complete"
"$PY" "$CHECK" proxy-count "$PROXY_LOG" "$WF_X" "$L" > "$WORK/e08_control_proxy.json"
[ "$(tq "$WORK/e08_control_proxy.json" 'd["rerunWorkflow"]')" = "1" ] || fail "control: rerunWorkflow count $(tq "$WORK/e08_control_proxy.json" 'd["rerunWorkflow"]'), expected 1"
[ "$(tq "$WORK/e08_control_proxy.json" 'd["rerunBodies"][0]["body"]["workflowInput"]["executionInstanceId"]')" = "$IX2" ] || fail "control re-run carried another id"
wait_terminal "$IX2" "$WF_X" 45 || fail "no terminal event for the control re-run $IX2"
backlog_zero 45 || fail "backlog not empty after the control re-run"
case_pass "rerunWorkflow 1 carrying $IX2 (the counter counts; the 0 above is not an artefact)"

case_begin E08-old-generation-ignored "the twin ignores the older execution's late terminal event (T2-05, H2-05 reversed completion order)" "$EV_A"
twin_json "$WORK/twin_now.json"
[ "$(tq "$WORK/twin_now.json" "d['events']['$EV_A']['position'] > d['events']['$EV_B']['position']")" = "True" ] || fail "A's event is not after B's in the twin's record"
case_pass "A (gen $GA) arrived after B (gen $GB) and did not replace B (see E07-T3-keeps-B)"

# ---------------------------------------------------------------------------------------------------------------
echo "[GATE] ===== E07: consistency, negative controls, replay from position 0, reconnect ====="
case_begin E07-consistency "twin vs ledger: 0 partial applies, 0 mixing, 0 unprocessed, every key at the newest execution" line-1
twin_at_end 30 || fail "the twin's cursor did not reach the ledger's last position $(ledger_max)"
h3_dump 0 500 "$WORK/ledger.json" || fail "ledger read broke the paging rules"
cp "$WORK/twin_now.json" "$WORK/twin_live.json"
"$PY" "$CHECK" consistency "$WORK/twin_live.json" "$WORK/ledger.json" > "$REPORT/event-diff.json" \
  || fail "twin vs ledger: $(cat "$REPORT/event-diff.json")"
case_pass "$(tq "$REPORT/event-diff.json" '"%d ledger events, %d twin events: partial %d, mixing %d, unprocessed %d, key mismatch %d" % (d["ledgerEvents"], d["twinEvents"], d["partial"], d["mixing"], d["unprocessed"], d["keyMismatch"])')"

case_begin E07-negative-controls "the checker fails each altered copy for its own reason (partial, mixing, unprocessed)" line-1
"$PY" "$CHECK" negative-controls "$WORK/twin_live.json" "$WORK/ledger.json" > "$REPORT/negative-controls.json" \
  || fail "a negative control did not fail as intended: $(cat "$REPORT/negative-controls.json")"
case_pass "$(tq "$REPORT/negative-controls.json" '"; ".join("%s: %s" % (c["control"], (c["result"].get("details") or ["clean"])[0][:70]) for c in d if isinstance(c["result"], dict))')"

case_begin E07-T3-replay "a new twin started without a broker on an empty state file recovers from position 0 to the live twin's state" line-1
kill_jvms_by "ResequenceTwinControlApplication" || true
docker compose -f "$BROKER_COMPOSE" stop hivemq-ce >/dev/null 2>&1 || fail "could not stop the broker"
TWIN_STATE="$(native_path "$(pwd)/$RECOVERY_DIR/twin-state-replay-$(date +%s).db")"
TWIN_MARK=$(( $(wc -l < "$TWIN_LOG") + 1 ))
echo "----- gate: twin restart without a broker, empty state $(date -u +%H:%M:%S) -----" >> "$TWIN_LOG"
start_twin
twin_at_end 60 || fail "the replayed twin did not reach the ledger's last position $(ledger_max)"
twin_json "$WORK/twin_replay.json"
"$PY" "$CHECK" consistency "$WORK/twin_replay.json" "$WORK/ledger.json" > "$WORK/replay-diff.json" || fail "replayed twin vs ledger: $(cat "$WORK/replay-diff.json")"
SAME_STATE=$("$PY" - "$WORK/twin_live.json" "$WORK/twin_replay.json" <<'PY'
import json, sys
live, rep = (json.load(open(p, encoding="utf-8")) for p in sys.argv[1:3])
f = lambda a: (a.get("state"), a.get("executionInstanceId"), a.get("runGeneration"), a.get("eventId"))
diff = [k for k in sorted(set(live["keys"]) | set(rep["keys"]))
        if f(live["keys"].get(k, {}).get("annotation", {})) != f(rep["keys"].get(k, {}).get("annotation", {}))]
diff += ["cursor"] if live["cursor"] != rep["cursor"] else []
diff += ["events"] if set(live["events"]) != set(rep["events"]) else []
print("ok %d keys" % len(live["keys"]) if live["keys"] and not diff else "differ: " + ",".join(diff))
PY
)
case "$SAME_STATE" in ok*) ;; *) fail "replayed twin differs from the live twin: $SAME_STATE";; esac
case_pass "replayed from 0 without a broker: ${SAME_STATE#ok } and cursor $(tq "$WORK/twin_replay.json" 'd["cursor"]') equal to the live twin; consistency 0/0/0"

# The twin's log after $TWIN_MARK matches a pattern. Through a file: under pipefail, `tail | grep -q` fails when
# grep exits at the first match and tail is still writing (SIGPIPE).
twin_log_since() { tail -n +"$TWIN_MARK" "$TWIN_LOG" > "$WORK/twin_since.log"; grep -aq "$@" "$WORK/twin_since.log"; }
case_begin E07-T3-03-reconnect "the twin retries its first connection, subscribes once the broker is up, and applies a new event from MQTT once" broker-start
twin_log_since -E "hermod governance subscriber (cannot reach|connect to .* failed)" \
  || fail "the twin logged no failed first connection while the broker was down"
docker compose -f "$BROKER_COMPOSE" start hivemq-ce >/dev/null 2>&1 || fail "could not start the broker"
wait_tcp localhost "$BROKER_PORT" 60 || fail "broker did not reopen :$BROKER_PORT"
for _ in $(seq 1 45); do twin_log_since "hermod governance subscriber connected" && break; sleep 2; done
twin_log_since "hermod governance subscriber connected" || fail "the twin did not connect after the broker came up"
# Hermod may be back before the twin and its NBIRTH gone by. The twin then holds Y's event, asks for a rebirth, and
# takes the event after the NBIRTH, so the NBIRTH is checked once the event is there.
cstart Y '{"engine":"conductor"}'; WF_Y=$RUN_WF; IY=$RUN_EI
wait_cstatus "$WF_Y" '^COMPLETED$' 60 || fail "Y ($WF_Y) did not complete"
wait_terminal "$IY" "$WF_Y" 45 || fail "no terminal event for Y"
EV_Y=$(terminal_id "$IY")
for _ in $(seq 1 30); do twin_log_since "hermod NDATA received: type=CONFIRMED .*runId=$WF_Y" && break; sleep 2; done
twin_log_since "hermod NDATA received: type=CONFIRMED .*runId=$WF_Y" || fail "the twin did not receive Y's event over MQTT"
twin_log_since "hermod NBIRTH received" || fail "the twin took Y's event without an NBIRTH"
twin_has "$EV_Y" 30 || fail "the twin did not record Y's event $EV_Y"
twin_at_end 30 || fail "the twin's cursor did not reach the ledger's last position after Y"
case_pass "first connection retried and connected after the broker start; NBIRTH seen; Y's event $EV_Y received over MQTT and recorded once"

# ---------------------------------------------------------------------------------------------------------------
echo "[GATE] ===== E08: conflicting terminal events for one execution, both orders (T2-04, H2-05) ====="
# Hermod never stores two terminal events for one execution (R01 D6, unique constraint), so the second outcome is
# written into the ledger as a legacy row: the same generation and executionInstanceId in the body, a distinct ledger
# instance key, the next position. Hermod sends it like any unsent row and serves it from H3.
inject_conflict() {  # $1=real terminal event id $2=injected type $3=compOutcome -> prints the injected event id
  local nid; nid=$("$PY" -c 'import uuid; print(uuid.uuid4())')
  psql_raw "WITH c AS (UPDATE event_counter SET last_position = last_position + 1 WHERE scope='line-1' RETURNING last_position)
    INSERT INTO governance_event(event_id, scope, position, execution_instance_id, run_id, run_generation, event_type, terminal,
      event_sequence, occurred_at, schema_version, event_json)
    SELECT '$nid', e.scope, c.last_position, 'legacy-conflict:' || e.execution_instance_id, e.run_id, e.run_generation, '$2', true,
      2, e.occurred_at, e.schema_version,
      jsonb_set(jsonb_set(jsonb_set(jsonb_set(e.event_json::jsonb, '{type}', '\"$2\"'), '{eventId}', '\"$nid\"'),
        '{position}', to_jsonb(c.last_position)), '{compOutcome}', '\"$3\"')::text
    FROM governance_event e, c WHERE e.event_id = '$1'" >/dev/null || return 1
  echo "$nid"
}
conflict_case() {  # $1=caseId $2=label $3=run body $4=real type $5=first-observed state $6=injected type $7=its compOutcome
  case_begin "$1" "first observed $5 kept, 1 conflict holding both events, CONFLICT after the ledger check, no resolution" "$3" "$6"
  cstart "$2" "$3"; local wf=$RUN_WF ie=$RUN_EI
  wait_cstatus "$wf" '^(COMPLETED|FAILED|TERMINATED)$' 60 || fail "$2 ($wf) did not end"
  wait_terminal "$ie" "$wf" 45 || fail "no terminal event for $2"
  local ev; ev=$(terminal_id "$ie")
  [ "$(psql_q "SELECT event_type FROM governance_event WHERE event_id='$ev'")" = "$4" ] || fail "$2 ended $(psql_q "SELECT event_type FROM governance_event WHERE event_id='$ev'"), expected $4"
  twin_has "$ev" 30 || fail "the twin did not record $ev"
  local nid; nid=$(inject_conflict "$ev" "$6" "$7") || fail "could not write the conflicting legacy row"
  local r=""
  for _ in $(seq 1 45); do
    twin_json "$WORK/twin_now.json"
    r=$("$PY" - "$WORK/twin_now.json" "$ev" "$nid" "$5" "$ie" <<'PY'
import json, sys
t, ev, nid, first, ie = sys.argv[1:6]
t = json.load(open(t, encoding="utf-8"))
keys = sorted(t["events"].get(ev, {}).get("keys") or [])
bad = []
for k in keys:
    a = t["keys"][k]["annotation"]; c = a.get("conflict") or {}
    ids = sorted(e.get("eventId") for e in c.get("events") or [])
    got = (a.get("state"), a.get("executionInstanceId"), c.get("firstObserved"), c.get("ledgerChecked"), c.get("resolution"), ids)
    want = ("CONFLICT", ie, first, True, None, sorted([ev, nid]))
    if got != want or t["keys"][k]["conflicts"] < 1 or a.get("holdReconciliation") is False:
        bad.append(f"{k}: {got}")
print(("ok " + ",".join(keys)) if keys and not bad and nid in t["events"] else ("; ".join(bad) or "no keys / injected event not recorded"))
PY
)
    case "$r" in ok*) break;; esac; sleep 2
  done
  case "$r" in ok*) ;; *) fail "$1: $r";; esac
  case_pass "execution $ie: real $4 $ev then injected $6 $nid -> keys ${r#ok } CONFLICT (first observed $5, ledger-checked, unresolved, both events kept)"
}
conflict_case E08-conflict-confirmed-first Z1 '{"engine":"conductor"}' CONFIRMED CLEARED RECON_FAILED COMPENSATED
conflict_case E08-conflict-failed-first Z2 '{"engine":"conductor","failAtBlockId":"transform.map"}' RECON_FAILED RECONCILING_FAILED CONFIRMED NONE
case_begin E08-conflict-consistent "both orders end in the same judgement (CONFLICT, held, both events) and the twin offers no proposal for a held key" both
PROPS=$(curl -fsS "$DRIFT" | "$PY" -c 'import json, sys; d = json.load(sys.stdin); print(sum(1 for p in d.get("reconciliationProposals") or [] if "recipe." in json.dumps(p)))')
[ "$PROPS" = "0" ] || fail "the twin offers $PROPS reconciliation proposal(s) for held recipe keys"
case_pass "confirmed-first and failed-first both CONFLICT, ledger-checked and unresolved; 0 proposals for held keys"

case_begin E08-H2-06-legacy "legacy emitted_event rows (without and with a body) are never sent or retried; the legacy Sparkplug consumer parses every NDATA" legacy
G0=$(psql_q "SELECT count(*) FROM governance_event"); P0=$(psql_q "SELECT count(*) FROM event_pending")
psql_raw "INSERT INTO emitted_event(run_id, event_type, emitted_at) VALUES ('legacy-nobody-$SFX', 'CONFIRMED', 1);
  INSERT INTO emitted_event(run_id, event_type, emitted_at, event_json) VALUES ('legacy-body-$SFX', 'RECON_FAILED', 1, '{\"type\":\"RECON_FAILED\",\"runId\":\"legacy-body-$SFX\"}')" >/dev/null \
  || fail "could not write the legacy rows"
sleep 25   # two reconciler sweeps
[ "$(psql_q "SELECT count(*) FROM governance_event")" = "$G0" ] && [ "$(psql_q "SELECT count(*) FROM event_pending")" = "$P0" ] || fail "legacy rows produced ledger or pending rows"
[ "$(psql_q "SELECT count(*) FROM emitted_event WHERE run_id LIKE 'legacy-%-$SFX' AND published_at IS NOT NULL")" = "0" ] || fail "a legacy row was sent"
! grep -q "legacy-[a-z]*-$SFX" "$API_LOG" "$TWIN_LOG" || fail "a legacy row reached the API log or the twin"
ND_ALL=$(grep -c '^NDATA ' "$CAP" || true); ND_OK=$(grep -cE '^NDATA (RECONCILING|CONFIRMED|RECON_FAILED)' "$CAP" || true)
[ "$ND_ALL" -ge 1 ] && [ "$ND_ALL" = "$ND_OK" ] || fail "the legacy Sparkplug consumer parsed $ND_OK of $ND_ALL NDATA messages"
case_pass "0 sends, 0 retries, 0 ledger rows for 2 legacy rows; legacy consumer (Governance/LastEventType) parsed $ND_OK/$ND_ALL NDATA"

echo ""
profile_check end
write_summary PASS
"$PY" -c 'import json, sys; s = json.load(open(sys.argv[1], encoding="utf-8")); sys.exit(0 if s["counts"]["FAIL"] == 0 and s["counts"]["BLOCKED"] == 0 else 1)' "$REPORT/summary.json" \
  || { echo "[GATE] FAIL: the summary has cases that did not pass"; exit 1; }
echo "[GATE] PASS run-outbound-emit-gate.sh profile=$PROFILE${CONTROL:+ control=$CONTROL}"
exit 0
