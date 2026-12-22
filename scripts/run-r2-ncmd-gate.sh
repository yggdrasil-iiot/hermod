#!/usr/bin/env bash
# R2 HEIMDALL + SPARKPLUG NCMD GATE, extended with the E05 checks (Bifrost B1-01..05, Hermod H1-01..03).
#
# hermod's physical apply flows hermod -> Sparkplug NCMD -> HiveMQ CE -> Heimdall (Bifrost's command edge, bifrost
# `heimdall/`) -> OPC-UA -> the shared Milo sim, authorized independently at the edge, compensation over the same
# channel. Answers come back on Heimdall's `bifrost/<group>/RESULT/<edge>` topic. HERMOD_APPLY_MODE=ncmd selects
# Approach B behind the ApplyPort seam; R1 (direct) is untouched (run-opcua-gate.sh).
#
# Every case prints one `[CASE] PASS|FAIL|BLOCKED <id>` line and is written to
# build/r2-ncmd-gate/reports/<run-id>/summary.json (caseId, input hashes, expected and actual result, skip reason,
# duration) next to versions.json (the commits and images that ran). A case the gate never reached is BLOCKED, and any
# case that is not PASS makes the gate exit non-zero.
#
# Apply counts come from the applier side, never from Hermod's own claim: Heimdall's command ledger (one intent entry
# per command it received, one `outcome applied` entry per command it applied, keyed by cmdId) and its APPLY log
# lines. What Hermod put on the wire comes from a relay between Hermod's worker and the broker
# (scripts/lib/e05.py proxy), which logs every NCMD and RESULT by cmdId and can hold back one answer.
#
# Cases:
#   B1-01 (one variant)  Heimdall on Hermod's default command edge recipe-edge-cmd with bifrost's original example
#        policy heimdall/registry/policy.json (rules only for recipe-edge), REQUIRE_MATCHING_RULE off: a correctly
#        signed in-range Rpm write is received, refused no-matching-rule, applied 0 times; the policy file's
#        SHA-256 is the same before and after.
#   B1-02/write, B1-02/call  the first reconcile run (R2-T1) through the command-only example policy: each command
#        applied exactly once in the ledger, Hermod's attempt APPLIED, and the RESULT on the wire carried the
#        request's uuid.
#   B1-03/unsigned, /unknown-principal, /target-mismatch, /unregistered-command  one command each on the right topic:
#        the ledger shows exactly one received command, refused at its own stage (command.unsigned,
#        command.principal.unknown, no-matching-rule, no-matching-rule), applied 0 times.
#   B1-03/other-topic  a control command on the right topic is received first (the subscription is live); then a
#        signed write to another edge's NCMD topic is published (QoS 1, acknowledged) and the bridge receives 0.
#   B1-04/ledger-missing, /policy-missing, /policy-unreadable  Heimdall stops at start with the coded reason and never
#        reaches the OPC-UA connect, the MQTT subscribe or ready.
#   B1-05/valid  REQUIRE_SIGNED_COMMAND on, REQUIRE_SIGNED_ACTIVATION on, ENFORCEMENT_LOG_ONLY off, ACTIVATION_TARGET
#        Line1 with a signed publication and signed activation (bifrost's gates CLI and its activation fixtures):
#        Heimdall binds the signed activation and reaches ready.
#   B1-05/unsigned-activation, /unknown-target  the same bars with unsigned activation material, or a target the
#        ledger has no entry for: Heimdall never reaches ready.
#   B1-05/control-*  negative controls for the profile check: log-only on, command signing off, or activation signing
#        off with unsigned material start Heimdall, and the profile check refuses each for the named setting.
#   H1-01/only-principal, /only-key, /neither-required  the worker stops at start before any MQTT connection (the relay
#        sees no connection). H1-01/control-neither-optional: without the signed profile the same worker starts.
#   H1-02/signed-profile  the worker runs with principal, key file and HERMOD_REQUIRE_SIGNED_COMMANDS, and B1-02 and
#        B1-03 pass against it. H1-02/read: the unsigned read on the QUERY topic still answers (prior value captured).
#   H1-03/temporal-write, H1-03/temporal-call  two runs with the same target and value; only the second run's answer is
#        held right after Heimdall applied it. Before and after a worker restart: each command applied once, only that
#        run has one unresolved attempt, no further NCMD and no compensation. Then the held answer is delivered late,
#        the ledger and the device are read, the attempt is resolved APPLIED and only that run goes on.
#        .../control-other-run: resolving the other run's applied attempt is refused 409 not-unconfirmed.
#   H1-03/conductor-write, H1-03/conductor-call (and their control-other-run)  the same checks on the Conductor engine:
#        the runs start through POST /api/workflows/ot-recipe-stage-activate/1.0.0/run with engine conductor
#        (reconciliations start Temporal runs only), the Conductor worker (:conductor-runtime:run, signed, through the
#        relay) is the one restarted, and a held step is seen as its node RUNNING while the worker logs
#        `[conductor] hold <block>` (the task stays IN_PROGRESS, docs/usage.md). Conductor must answer on
#        $CONDUCTOR_BASE (default http://localhost:18088), or these cases are BLOCKED.
#   R2-T1, R2-T1b, R2-T2, R2-T4, R2-T5  the earlier R2 checks (happy path, repeated activate, veto, above-max, bridge
#        down). R2-T3, T6, T7 and T8 are now B1-03/unregistered-command, /unsigned, /unknown-principal, /other-topic.
#   E05/applier-count  for every NCMD Hermod sent: sent once, applied at most once, and Hermod's state (APPLIED, REFUSED,
#        or UNCONFIRMED with its resolution) agrees with the ledger; nothing was applied that Hermod did not send; the
#        bridge's APPLY ok=true lines equal the ledger's applied entries.
#
# Command edge: Heimdall runs as Hermod's default command edge (recipe-edge-cmd) with REQUIRE_MATCHING_RULE on and a
# staged copy of bifrost's command-only example policy heimdall/registry/policy.command.json. The copy adds one rule
# for another edge (recipe-edge) so B1-03/target-mismatch has a command whose only rule names another target; the
# start line must still report the same 3 rules for this edge.
#
# Signing: REQUIRE_SIGNED_COMMAND=on against a copy of bifrost's heimdall/registry whose
# identity/authorized-keys.jsonl registers recipe-writer, keyed with Bifrost's own `identity keygen`. hermod signs
# every write and call as recipe-writer. Keys are generated per run under build/ and deleted at exit.
#
# Not covered here: Heimdall's governed Method path (op=method), which Hermod does not send.
#
# Run from the hermod repo root with the stack up + a bifrost checkout (Maven builds the Heimdall and gates jars):
#   docker compose up -d postgres temporal conductor && bash scripts/init-db.sh
#   bash scripts/run-add-block-gate.sh       # the worker binds demo-with-greet, so io.example.greet must be published
#   BIFROST_DIR="/path/to/bifrost" bash scripts/run-r2-ncmd-gate.sh
#   # expect: [GATE] PASS run-r2-ncmd-gate.sh ... exit 0
# Needs python 3 (standard library only) for scripts/lib/e05.py.
set -euo pipefail
cd "$(dirname "$0")/.."
# Shared gate helpers (native_path, psql_q, kill_jvms_by, kill_pid_tree, wait_for_log, wait_http_ok, wait_tcp).
source "$(dirname "$0")/lib/gate-common.sh"

PLUGIN_DIR_SH="${HERMOD_PLUGIN_DIR:-$(pwd)/registry-store}"
export HERMOD_PLUGIN_DIR="$(cygpath -w "$PLUGIN_DIR_SH" 2>/dev/null || echo "$PLUGIN_DIR_SH")"
export HERMOD_DB_URL="${HERMOD_DB_URL:-jdbc:postgresql://localhost:15432/hermod}"
export HERMOD_DB_USER="${HERMOD_DB_USER:-hermod}"
export HERMOD_DB_PASS="${HERMOD_DB_PASS:-hermod}"
export HERMOD_WF_POLL_MS="${HERMOD_WF_POLL_MS:-3000}"
export HERMOD_FAULT_INJECT=1
export HERMOD_OPCUA_URL="${HERMOD_OPCUA_URL:-opc.tcp://localhost:48400}"
# ---- Approach B (NCMD) wire config, forwarded to the worker JVM via app/build.gradle.kts forwardHermodEnv.
export HERMOD_APPLY_MODE="${HERMOD_APPLY_MODE:-ncmd}"
export HERMOD_REQUIRE_ATTESTATION=0   # this gate feeds an unsigned canonical; it names the mode so it does not depend on the default
BROKER_URL="${HERMOD_MQTT_URL:-tcp://localhost:1883}"   # Heimdall and the direct publishers use the broker itself
BROKER_HOSTPORT="${BROKER_URL#tcp://}"
PROXY_PORT="${E05_PROXY_PORT:-18831}"
export HERMOD_MQTT_URL="tcp://localhost:$PROXY_PORT"   # Hermod's worker goes through the relay
export HERMOD_SPB_GROUP="${HERMOD_SPB_GROUP:-Bifrost:Line1}"
export HERMOD_SPB_EDGE="${HERMOD_SPB_EDGE:-recipe-edge-cmd}"
export HERMOD_REQUIRE_SIGNED_COMMANDS=true
CSERVER="${CONDUCTOR_BASE:-http://localhost:18088}"
export HERMOD_CONDUCTOR_URL="$CSERVER/api"     # the API starts and reads Conductor runs here (H1-03/conductor-*)
export CONDUCTOR_SERVER_URL="$CSERVER/api"     # the Conductor worker polls here
CWORKER_MAIN="yggdrasil.hermod.conductor.ConductorWorkerMainKt"

FIX="scripts/fixtures/compose"
API="http://localhost:18090"
WORK="build/r2-ncmd-gate"
mkdir -p "$WORK"
RUN_ID="${E05_RUN_ID:-${GITHUB_RUN_ID:-local}-$(date -u +%Y%m%dT%H%M%SZ)}"
REPORT="$WORK/reports/$RUN_ID"
rm -rf "$REPORT"; mkdir -p "$REPORT"
CASES="$REPORT/cases.jsonl"
# Canonical DESIRED values for POST /reconciliations. Without one, or without the sibling manifest.json whose
# contentSha256 the API re-computes, it fails closed 409 canonical-unresolvable (since a01e5f9), so no run could
# start. Unless the caller points at a published canonical, stage the bundled model/recipe-setpoints.yaml with a
# local manifest (defRef = this checkout's HEAD).
if [ -z "${HERMOD_RECIPE_SETPOINTS:-}" ]; then
  CANON_DIR="$WORK/canonical"; mkdir -p "$CANON_DIR"
  cp model/recipe-setpoints.yaml "$CANON_DIR/recipe-setpoints.yaml"
  printf '{"kind":"recipe","ref":"recipe-setpoints","version":"gate","defRef":"%s","contentSha256":"%s","sourcePath":"model/recipe-setpoints.yaml","publishedAt":0}\n' \
    "$(git rev-parse HEAD)" "$(sha256sum "$CANON_DIR/recipe-setpoints.yaml" | cut -d' ' -f1)" > "$CANON_DIR/manifest.json"
  export HERMOD_RECIPE_SETPOINTS="$(native_path "$(pwd)/$CANON_DIR/recipe-setpoints.yaml")"
fi
EXPECTED_IDS="$REPORT/expected-ids.txt"
cat > "$EXPECTED_IDS" <<'IDS'
B1-04/ledger-missing
B1-04/policy-missing
B1-04/policy-unreadable
B1-01
B1-05/valid
B1-05/unsigned-activation
B1-05/unknown-target
B1-05/control-log-only
B1-05/control-command-signing-off
B1-05/control-activation-signing-off
H1-01/only-principal
H1-01/only-key
H1-01/neither-required
H1-01/control-neither-optional
R2-T1
B1-02/write
B1-02/call
H1-02/read
R2-T1b
R2-T2
B1-03/unregistered-command
B1-03/target-mismatch
B1-03/unsigned
B1-03/unknown-principal
B1-03/other-topic
R2-T4
H1-02/signed-profile
H1-03/temporal-write
H1-03/temporal-write/control-other-run
H1-03/temporal-call
H1-03/temporal-call/control-other-run
H1-03/conductor-write
H1-03/conductor-write/control-other-run
H1-03/conductor-call
H1-03/conductor-call/control-other-run
R2-T5
E05/applier-count
IDS

# python 3 for scripts/lib/e05.py. `python3` on Windows can be a store stub that prints nothing, so it is probed.
PY=""
for c in python3 python; do
  if [ "$("$c" -c 'import sys; print(sys.version_info[0])' 2>/dev/null | tr -d '\r')" = "3" ]; then PY="$c"; break; fi
done
E05PY="scripts/lib/e05.py"
e05() { "$PY" "$E05PY" "$@"; }
now_ms() { date +%s%3N; }
newid() { "$PY" -c 'import uuid; print(uuid.uuid4())'; }
sha() { sha256sum "$1" | cut -d' ' -f1; }
jq_py() { "$PY" -c 'import json,sys; d=json.load(sys.stdin); print(eval(sys.argv[1]))' "$1"; }   # evaluates an expression on stdin's JSON as d

WORKER_LOG="$WORK/worker.log"
API_LOG="$WORK/api.log"
SIM_LOG="$WORK/sim.log"
BRIDGE_LOG="$WORK/bridge.log"
PERTURB_LOG="$WORK/perturb.log"
ROGUE_LOG="$WORK/rogue.log"
PXDIR="$WORK/proxy"
LEDGER="$WORK/command-ledger"
: > "$PERTURB_LOG"
: > "$ROGUE_LOG"

BRIDGE_PID=""
HPID=""
BLOCK_REASON="the gate stopped before this case (see the log above)"

# Heimdall runs as `java -jar bifrost-heimdall.jar`; `jps -lm` reports the JAR path for a -jar launch, so match on
# the jar filename. `$!` of an MSYS-backgrounded native java does not reliably equal the Win32 PID, so the
# recorded-PID kill is best-effort only.
# kill_bg <pid>: a `$!` pid. Under MSYS it is not the Windows pid, and taskkill on it could hit an unrelated
# process, so it is mapped through /proc/<pid>/winpid when that exists.
kill_bg() {
  local p="$1"
  [ -n "$p" ] || return 0
  if [ -r "/proc/$p/winpid" ]; then p="$(cat "/proc/$p/winpid")"; elif command -v taskkill >/dev/null 2>&1; then kill "$p" 2>/dev/null; return 0; fi
  kill_pid_tree "$p"
}
kill_bridge() {
  if [ -n "$BRIDGE_PID" ]; then kill_bg "$BRIDGE_PID"; fi
  { jps -lm 2>/dev/null | grep -i "bifrost-heimdall.jar" || true; } | awk '{print $1}' | while read -r p; do kill_pid_tree "$p"; done
}
kill_proxy() { [ -f "$PXDIR/pid" ] && kill_pid_tree "$(cat "$PXDIR/pid")"; rm -f "$PXDIR/pid"; }
cleanup() {
  kill_jvms_by "yggdrasil.hermod.authoring.AuthoringApplicationKt" || true; kill_jvms_by "yggdrasil.hermod.app.WorkerKt" || true; kill_jvms_by "$CWORKER_MAIN" || true; kill_jvms_by "yggdrasil.hermod.opcua.SimMainKt" || true; kill_bridge || true
  kill_proxy || true
  [ -n "${BIFROST_COMPOSE_STARTED:-}" ] && docker compose -f "$BIFROST_COMPOSE" stop hivemq-ce >/dev/null 2>&1 || true
  # temporary private keys are per run and never kept
  chmod -R u+rw "$WORK/b1-04" 2>/dev/null || true
  rm -rf "$WORK/heimdall-keys" "$WORK/b1-05/keys" 2>/dev/null || true
}
finalize() {
  local rc=$?
  set +e
  cleanup
  write_versions
  if [ -n "$PY" ]; then
    e05 summary --cases "$CASES" --expected-ids "$EXPECTED_IDS" --out "$REPORT" --run-id "$RUN_ID" --blocked-reason "$BLOCK_REASON"
    rc=$?
  else
    echo "[CASE] BLOCKED all - python 3 not found, no summary written"; rc=1
  fi
  echo "[GATE] report: $REPORT/summary.json"
  if [ "$rc" = "0" ]; then echo ""; echo "[GATE] PASS run-r2-ncmd-gate.sh"; else echo "[GATE] FAIL run-r2-ncmd-gate.sh"; fi
  exit "$rc"
}
trap finalize EXIT

write_versions() {
  local hermod bifrost dirty images
  hermod="$(git rev-parse HEAD 2>/dev/null || echo unknown)"
  bifrost="$( [ -n "${BIFROST_DIR:-}" ] && git -C "$BIFROST_DIR" rev-parse HEAD 2>/dev/null || echo unknown)"
  dirty="$( [ -n "${BIFROST_DIR:-}" ] && [ -n "$(git -C "$BIFROST_DIR" status --porcelain --untracked-files=no 2>/dev/null)" ] && echo true || echo false)"
  images="$(docker images --digests --format '{{.Repository}}:{{.Tag}}@{{.Digest}}' 2>/dev/null | grep -E 'hivemq|postgres|temporal|conductor' | sed 's/.*/"&"/' | paste -sd, - || true)"
  printf '{"runId":"%s","hermod":"%s","hermodDirty":%s,"bifrost":"%s","bifrostDirty":%s,"images":[%s]}\n' \
    "$RUN_ID" "$hermod" "$( [ -n "$(git status --porcelain --untracked-files=no 2>/dev/null)" ] && echo true || echo false)" \
    "$bifrost" "$dirty" "$images" > "$REPORT/versions.json"
}

fail() {   # a setup step failed: every case not yet recorded is BLOCKED with this reason
  BLOCK_REASON="setup failed: $*"
  echo "[GATE] SETUP FAIL: $*"
  echo "--- worker log tail ---"; tail -40 "$WORKER_LOG" 2>/dev/null || true
  echo "--- api log tail ---";    tail -40 "$API_LOG"    2>/dev/null || true
  echo "--- sim log tail ---";    tail -20 "$SIM_LOG"    2>/dev/null || true
  echo "--- bridge log tail ---"; tail -40 "$BRIDGE_LOG" 2>/dev/null || true
  exit 1
}

# ---- case recording. A case function sets ACTUAL (what it saw) and, on failure, WHY, and returns non-zero.
INPUTS=()
record() {   # id status expected actual reason started-ms [--input name=path ...]
  local id="$1" st="$2" exp="$3" act="$4" why="$5" t0="$6"; shift 6
  e05 case --file "$CASES" --id "$id" --status "$st" --expected "$exp" --actual "$act" --reason "$why" --started-ms "$t0" "$@"
}
run_case() {   # id expected fn [args...]
  local id="$1" exp="$2" fn="$3" t0; shift 3
  t0="$(now_ms)"; ACTUAL=""; WHY=""; INPUTS=()
  if "$fn" "$@"; then record "$id" PASS "$exp" "$ACTUAL" "" "$t0" "${INPUTS[@]}"
  else record "$id" FAIL "$exp" "${ACTUAL:-n/a}" "${WHY:-check failed}" "$t0" "${INPUTS[@]}"; fi
}
block_case() { record "$1" BLOCKED "$2" "not run" "$3" "$(now_ms)"; }
case_passed() { grep -qF "\"caseId\": \"$1\", \"result\": \"PASS\"" "$CASES" 2>/dev/null; }
no() { WHY="$*"; return 1; }

[ -n "$PY" ] || fail "python 3 not found (needed for scripts/lib/e05.py)"

# Cross-repo dependency: the bifrost checkout (heimdall/ and gates/ modules, the example policies, the activation
# fixtures and the hivemq-ce compose service). Fail-closed if unset: no silent skip of the cross-repo checks.
BIFROST_DIR="${BIFROST_DIR:-}"
[ -n "$BIFROST_DIR" ] || fail "BIFROST_DIR not set - point it at the bifrost checkout (the dir containing pom.xml + heimdall/)."
[ -f "$BIFROST_DIR/pom.xml" ] || fail "no pom.xml under BIFROST_DIR='$BIFROST_DIR'"
[ -f "$BIFROST_DIR/heimdall/registry/policy.command.json" ] || fail "no heimdall/registry/policy.command.json under BIFROST_DIR (bifrost with yggdrasil-iiot/bifrost#73 needed)"
[ -f "$BIFROST_DIR/heimdall/registry/policy.json" ] || fail "no heimdall/registry/policy.json under BIFROST_DIR"
[ -d "$BIFROST_DIR/scripts/fixtures/activation" ] || fail "no scripts/fixtures/activation under BIFROST_DIR"
[ -f "$BIFROST_DIR/scripts/_publish-recipe.sh" ] || fail "no scripts/_publish-recipe.sh under BIFROST_DIR"
[ -f "$BIFROST_DIR/docker-compose.yml" ] || fail "no docker-compose.yml under BIFROST_DIR='$BIFROST_DIR' (needs the hivemq-ce service)"
# docker compose and the JVMs are native binaries on Windows: hand them cygpath -m paths.
BIFROST_COMPOSE="$(native_path "$BIFROST_DIR/docker-compose.yml")"
HEIMDALL_JAR="$(native_path "$BIFROST_DIR/heimdall/target/bifrost-heimdall.jar")"
GATES_JAR="$(native_path "$BIFROST_DIR/gates/target/bifrost-gates.jar")"
write_versions

echo "[GATE] run=$RUN_ID ; db=$HERMOD_DB_URL ; opcua=$HERMOD_OPCUA_URL ; broker=$BROKER_URL ; worker mqtt=$HERMOD_MQTT_URL ; mode=$HERMOD_APPLY_MODE ; bifrost=$BIFROST_DIR"

# ---------------------------------------------------------------------------
echo "[GATE] step 0: schemas (registry + app) + fault_inject + reset"
docker compose exec -T postgres psql -U hermod -d hermod < registry/src/main/resources/registry-schema.sql >/dev/null
docker compose exec -T postgres psql -U hermod -d hermod < app/src/main/resources/schema.sql >/dev/null
psql_q "DROP TABLE IF EXISTS fault_inject; CREATE TABLE fault_inject (block_id text NOT NULL, phase text NOT NULL DEFAULT 'forward', PRIMARY KEY (block_id, phase))" >/dev/null
psql_q "TRUNCATE run_index, workflow_def, command_audit, fault_inject, source_rows, target_rows" >/dev/null
# R02 attempt tables are created by the worker on first use; clear them when an earlier run left them.
psql_q "DO \$\$ BEGIN IF to_regclass('command_attempt') IS NOT NULL THEN TRUNCATE command_attempt, command_resolution, command_late_response; END IF; END \$\$" >/dev/null
psql_rows() { docker compose exec -T postgres psql -U hermod -d hermod -tA -F'|' -c "$1" | tr -d '\r'; }
# Fixed workflow ids; one left running by an aborted earlier run would refuse the start. Terminate them.
for wid in ncmd-happy ncmd-happy-2 ncmd-veto ncmd-failclosed e05-h103-write-a e05-h103-write-b e05-h103-call-a e05-h103-call-b; do
  docker compose exec -T temporal temporal workflow terminate --address temporal:7233 --workflow-id "$wid" --reason r2-gate-reset >/dev/null 2>&1 || true
done
echo "[GATE] schemas ensured; state reset"

# ---------------------------------------------------------------------------
echo "[GATE] step 1: start HiveMQ CE (broker) + wait for $BROKER_HOSTPORT"
# E05_BROKER_EXTERNAL=1 uses a broker already running at HERMOD_MQTT_URL (bifrost's compose publishes :1883 only).
if [ "${E05_BROKER_EXTERNAL:-0}" = "1" ]; then BIFROST_COMPOSE_STARTED=""; else
  docker compose -f "$BIFROST_COMPOSE" up -d hivemq-ce >/dev/null 2>&1 || fail "failed to start hivemq-ce"
  BIFROST_COMPOSE_STARTED=1
fi
wait_tcp "${BROKER_HOSTPORT%:*}" "${BROKER_HOSTPORT##*:}" 60 || { docker compose -f "$BIFROST_COMPOSE" logs --tail 40 hivemq-ce 2>/dev/null || true; fail "the broker did not open $BROKER_HOSTPORT"; }
echo "[GATE] broker up on $BROKER_HOSTPORT"

# ---------------------------------------------------------------------------
echo "[GATE] step 2: start the embedded Milo OPC-UA sim (shared by hermod write + the bridge)"
: > "$SIM_LOG"
./gradlew -q --no-daemon :opcua:runSim >"$SIM_LOG" 2>&1 &
wait_for_log "$SIM_LOG" "OPC-UA sim listening" 90 || { cat "$SIM_LOG" 2>/dev/null || true; fail "OPC-UA sim did not start"; }
echo "[GATE] OPC-UA sim listening on $HERMOD_OPCUA_URL"

# Out-of-band raw writes to the sim to establish a clean canonical baseline before each saga.
perturb() {  # $1=nodeId $2=value
  ./gradlew -q --no-daemon :opcua:perturb -Pnode="$1" -Pvalue="$2" >>"$PERTURB_LOG" 2>&1 || fail "perturb $1=$2 failed (see $PERTURB_LOG)"
}
read_node() {  # $1=nodeId -> prints the value the device holds
  ./gradlew -q --no-daemon :opcua:readNode -Pnode="$1" 2>>"$PERTURB_LOG" | tr -d '\r' | sed -n 's/^\[read\] .* value=\([^ ]*\) good=true$/\1/p'
}
RPM_NODE="ns=2;s=Recipe/Rpm"
TEMP_NODE="ns=2;s=Recipe/Temp"
SECRET_NODE="ns=2;s=Recipe/Secret"     # no rule anywhere: the unregistered command
MODE_NODE="ns=2;s=Recipe/Mode"         # a rule only for another edge: the target mismatch
seed_canonical() { perturb "$RPM_NODE" 1500; perturb "$TEMP_NODE" 200; }
echo "[GATE] step 3: seed canonical baseline (Rpm=1500, Temp=200)"
seed_canonical

# ---------------------------------------------------------------------------
echo "[GATE] step 4: build Heimdall + gates (bifrost), keys and staged registries"
# Always (re)package so the gate never runs a stale jar against the checked-out bifrost sources.
( cd "$BIFROST_DIR" && mvn -q -pl heimdall,gates -am -DskipTests package ) >"$WORK/heimdall-build.log" 2>&1 || { tail -40 "$WORK/heimdall-build.log"; fail "Heimdall build failed (see $WORK/heimdall-build.log)"; }
[ -f "$BIFROST_DIR/heimdall/target/bifrost-heimdall.jar" ] || fail "heimdall/target/bifrost-heimdall.jar missing after build"
[ -f "$BIFROST_DIR/gates/target/bifrost-gates.jar" ] || fail "gates/target/bifrost-gates.jar missing after build"
# The edge's trust anchor: a copy of bifrost's registry (never written in the bifrost checkout) plus recipe-writer's
# key from Bifrost's own keygen. The private key stays under $WORK and is deleted at exit.
HREG="$WORK/heimdall-registry"; HKEYS="$WORK/heimdall-keys"
rm -rf "$HREG" "$HKEYS"; cp -r "$BIFROST_DIR/heimdall/registry" "$HREG"; mkdir -p "$HREG/identity" "$HKEYS"
java -jar "$GATES_JAR" identity keygen recipe-writer \
  --out "$(native_path "$(pwd)/$HKEYS")" 2>>"$WORK/heimdall-build.log" | head -1 > "$HREG/identity/authorized-keys.jsonl"
grep -q '"recipe-writer"' "$HREG/identity/authorized-keys.jsonl" || fail "recipe-writer was not registered in the edge's trust anchor"
[ -f "$HKEYS/recipe-writer.key" ] || fail "keygen wrote no recipe-writer.key"
SIGN_KEY="$(native_path "$(pwd)/$HKEYS/recipe-writer.key")"
# The gate's command policy: bifrost's command-only example plus one rule for another edge (B1-03/target-mismatch).
CMD_POLICY_ORIG="$BIFROST_DIR/heimdall/registry/policy.command.json"
CMD_POLICY="$HREG/policy.e05.json"
"$PY" - "$CMD_POLICY_ORIG" "$CMD_POLICY" "$MODE_NODE" <<'PYEOF' || fail "could not stage the gate's command policy"
import json, sys
p = json.load(open(sys.argv[1], encoding="utf-8"))
p["rules"].append({"id": "e05-other-edge", "principal": "recipe-writer",
                   "target": {"group": "Bifrost:Line1", "edge": "recipe-edge"},
                   "command": sys.argv[3], "constraint": {"type": "Double"}})
json.dump(p, open(sys.argv[2], "w", encoding="utf-8"), indent=2)
PYEOF
kill_bridge   # mop up an orphan from a prior aborted run before claiming the same MQTT client id

# Isolated Heimdall launches for B1-01, B1-04 and B1-05 (before the gate's own bridge claims the same client id).
heimdall_run() {   # log, then VAR=value settings that override the defaults below
  local log="$1"; shift
  : > "$log"
  env MQTT_URL="$BROKER_URL" OPCUA_URL="$HERMOD_OPCUA_URL" SPB_GROUP="$HERMOD_SPB_GROUP" SPB_EDGE="$HERMOD_SPB_EDGE" \
    REGISTRY_PATH="$(native_path "$(pwd)/$HREG")" HEALTH_PORT=0 REQUIRE_SIGNED_COMMAND=on REQUIRE_SIGNED_ACTIVATION=off \
    "$@" java -jar "$HEIMDALL_JAR" >"$log" 2>&1 &
  HPID=$!
}
heimdall_wait() {  # log tries -> HSTATE=ready|exited|timeout, HRC=exit code when exited
  local i; HSTATE=timeout; HRC=""
  for i in $(seq 1 "$2"); do
    if grep -q "\[BRIDGE\] ready" "$1" 2>/dev/null; then HSTATE=ready; return 0; fi
    if ! kill -0 "$HPID" 2>/dev/null; then HSTATE=exited; wait "$HPID" 2>/dev/null; HRC=$?; return 0; fi
    sleep 1
  done
}
heimdall_stop() { kill_bg "$HPID"; kill_bridge; HPID=""; sleep 2; }
device_untouched() {  # log -> 0 when Heimdall never reached the OPC-UA connect, the MQTT subscribe or ready
  ! grep -qE "OPC-UA connected|OPC-UA not reachable|\[BRIDGE\] subscribed|\[BRIDGE\] NBIRTH|\[BRIDGE\] ready" "$1"
}
rogue_to() {  # edge nodeId value type [RogueNcmd args]: Heimdall's own single-metric NCMD publisher, bypassing hermod
  local edge="$1"; shift
  MQTT_URL="$BROKER_URL" SPB_GROUP="$HERMOD_SPB_GROUP" SPB_EDGE="$edge" \
    java -cp "$HEIMDALL_JAR" yggdrasil.bifrost.heimdall.RogueNcmd "$@" >>"$ROGUE_LOG" 2>&1
}
ledger_of() { e05 ledger --dir "$1" --cmd-id "$2" --field "$3"; }   # dir cmdId intents|applied|reasons|outcomes|subjects
wait_ledger() {  # dir cmdId tries -> 0 once the ledger holds an intent for cmdId
  local i; for i in $(seq 1 "$3"); do [ "$(ledger_of "$1" "$2" intents)" -ge 1 ] && return 0; sleep 1; done; return 1
}

# ---------------------------------------------------------------------------
echo "[GATE] ===== B1-04: start errors before the device connect ====="
mkdir -p "$WORK/b1-04"
c_b1_04() {  # variant reason-code log VAR=value...
  local variant="$1" code="$2" log="$3"; shift 3
  heimdall_run "$log" POLICY_PATH="$(native_path "$(pwd)/$CMD_POLICY")" REQUIRE_MATCHING_RULE=on "$@"
  heimdall_wait "$log" 60
  heimdall_stop
  ACTUAL="state=$HSTATE rc=${HRC:-none} reason=$(grep -oE "command\.node: COMMAND_LEDGER_PATH is required|policy\.(unreadable|invalid|no-rule-for-edge)" "$log" | head -1)"
  grep -q "\[BRIDGE\] start group=" "$log" || no "no start line (the diagnosis is printed before the error)" || return 1
  [ "$HSTATE" = "exited" ] || no "Heimdall did not stop ($HSTATE)" || return 1
  [ "${HRC:-0}" != "0" ] || no "Heimdall stopped with exit code 0" || return 1
  grep -q "$code" "$log" || no "the log does not name $code" || return 1
  device_untouched "$log" || no "Heimdall reached the OPC-UA connect, the subscribe or ready" || return 1
}
run_case B1-04/ledger-missing "COMMAND_LEDGER_PATH unset: start error command.node, no device connect" \
  c_b1_04 ledger-missing "command.node: COMMAND_LEDGER_PATH is required" "$WORK/b1-04/ledger-missing.log"
run_case B1-04/policy-missing "POLICY_PATH names no file: start error policy.unreadable, no device connect" \
  c_b1_04 policy-missing "policy.unreadable" "$WORK/b1-04/policy-missing.log" \
  POLICY_PATH="$(native_path "$(pwd)/$WORK/b1-04/absent.json")" COMMAND_LEDGER_PATH="$(native_path "$(pwd)/$WORK/b1-04/ledger-b")"
UNREADABLE="$WORK/b1-04/unreadable.json"
cp "$CMD_POLICY" "$UNREADABLE"; chmod 000 "$UNREADABLE" 2>/dev/null || true
if [ -r "$UNREADABLE" ]; then
  block_case B1-04/policy-unreadable "unreadable policy: start error policy.unreadable" \
    "chmod 000 left the policy readable (running as root or on a filesystem without POSIX modes); runs on Linux CI"
else
  run_case B1-04/policy-unreadable "unreadable policy (mode 000): start error policy.unreadable, no device connect" \
    c_b1_04 policy-unreadable "policy.unreadable" "$WORK/b1-04/policy-unreadable.log" \
    POLICY_PATH="$(native_path "$(pwd)/$UNREADABLE")" COMMAND_LEDGER_PATH="$(native_path "$(pwd)/$WORK/b1-04/ledger-c")"
fi
chmod 600 "$UNREADABLE" 2>/dev/null || true

# ---------------------------------------------------------------------------
echo "[GATE] ===== B1-01: Heimdall on recipe-edge-cmd with the recipe-edge-only example policy ====="
c_b1_01() {
  local log="$WORK/b1-01-bridge.log" led="$WORK/b1-01-ledger" pol="$HREG/policy.json" cmd h0 h1 o0 o1
  rm -rf "$led"; cmd="$(newid)"
  h0="$(sha "$pol")"; o0="$(sha "$BIFROST_DIR/heimdall/registry/policy.json")"
  INPUTS=(--input "policy.json=$pol" --input "cmdId=$cmd")
  heimdall_run "$log" POLICY_PATH="$(native_path "$(pwd)/$pol")" REQUIRE_MATCHING_RULE=off \
    COMMAND_LEDGER_PATH="$(native_path "$(pwd)/$led")"
  heimdall_wait "$log" 90
  [ "$HSTATE" = "ready" ] || { heimdall_stop; no "Heimdall did not reach ready ($HSTATE)"; return 1; }
  grep -qE "\[BRIDGE\] start group=$HERMOD_SPB_GROUP edge=$HERMOD_SPB_EDGE .*requireSignedCommand=true" "$log" \
    || { heimdall_stop; no "start line does not show edge $HERMOD_SPB_EDGE with signed commands"; return 1; }
  grep -q "rules for this edge=0" "$log" || { heimdall_stop; no "the example policy was expected to have no rule for $HERMOD_SPB_EDGE"; return 1; }
  rogue_to "$HERMOD_SPB_EDGE" "$RPM_NODE" 1500 Double --sign recipe-writer "$SIGN_KEY" --cmd-id "$cmd" \
    || { heimdall_stop; no "signed publish failed"; return 1; }
  wait_ledger "$led" "$cmd" 15 || { heimdall_stop; no "Heimdall did not receive the command (no ledger intent)"; return 1; }
  sleep 2
  heimdall_stop
  h1="$(sha "$pol")"; o1="$(sha "$BIFROST_DIR/heimdall/registry/policy.json")"
  local reasons applied applies
  reasons="$(ledger_of "$led" "$cmd" reasons)"; applied="$(ledger_of "$led" "$cmd" applied)"
  applies="$(grep -c "\[BRIDGE\] APPLY" "$log" || true)"
  ACTUAL="received=$(ledger_of "$led" "$cmd" intents) reason=$reasons applied=$applied applyLines=$applies policySha=$([ "$h0" = "$h1" ] && [ "$o0" = "$o1" ] && echo unchanged || echo CHANGED)"
  echo "$reasons" | grep -q "no-matching-rule" || no "refusal reason is not no-matching-rule" || return 1
  grep -qE "\[BRIDGE\] DENY cmd=$RPM_NODE val=1500(\.0)? reason=no-matching-rule" "$log" || no "no DENY no-matching-rule log line" || return 1
  [ "$applied" = "0" ] && [ "$applies" = "0" ] || no "the command was applied" || return 1
  [ "$h0" = "$h1" ] && [ "$o0" = "$o1" ] || no "the policy file changed" || return 1
}
run_case B1-01 "SPB_EDGE=recipe-edge-cmd, policy.json (recipe-edge only), signed Rpm write: no-matching-rule, applied 0, policy unchanged" c_b1_01

# ---------------------------------------------------------------------------
echo "[GATE] ===== B1-05: signing bars, log-only off and a signed activation target ====="
B105="$WORK/b1-05"; rm -rf "$B105"; mkdir -p "$B105/keys"
FIXA="$BIFROST_DIR/scripts/fixtures/activation"
B105_KEYS="$(native_path "$(pwd)/$B105/keys")"
stage_b105() {  # $1=signed|unsigned: a registry with the Line1-Mixer udt, its recipe conformance and mix-recipe@1.1.0 active on Line1
  local mode="$1" reg="$B105/reg-$1" regn
  mkdir -p "$reg/udt/Line1-Mixer" "$reg/conformance/Line1-Mixer"
  cp "$FIXA/udt-Line1-Mixer.json" "$reg/udt/Line1-Mixer/1.0.0.json"
  cp "$FIXA/conformance-recipe.json" "$reg/conformance/Line1-Mixer/recipe.json"
  regn="$(native_path "$(pwd)/$reg")"
  local sign=() act=()
  if [ "$mode" = signed ]; then
    mkdir -p "$reg/identity"
    cat "$B105/authorized-keys.jsonl" "$HREG/identity/authorized-keys.jsonl" > "$reg/identity/authorized-keys.jsonl"
    cat > "$reg/identity/activation-policy.json" <<'JSON'
{"version":"1","default":"deny","rules":[
  {"id":"r-activate","principal":"alice","action":"activate","target":"Line1","kind":"recipe","ref":"mix-recipe"},
  {"id":"r-approve","principal":"bob","action":"approve","target":"Line1","kind":"recipe","ref":"mix-recipe"},
  {"id":"r-publish","principal":"alice","action":"publish","target":"recipe-publication","kind":"recipe-setpoints","ref":"mix-recipe"}
]}
JSON
    sign=(--by alice --by-key "$B105_KEYS/alice.key")
    act=(--by-key "$B105_KEYS/alice.key" --approved-by-key "$B105_KEYS/bob.key")
  fi
  # bifrost's own publish helper, run as a black box: a throwaway source repo, then `gates provenance publish`.
  ( command -v cygpath >/dev/null 2>&1 || cygpath() { printf '%s\n' "${@: -1}"; }
    . "$BIFROST_DIR/scripts/_publish-recipe.sh"
    PUBLISH_SRC_ROOT="$B105/src-$mode" publish_recipe "$GATES_JAR" "$regn" "$FIXA/spec-mix-recipe-1.1.0.json" mix-recipe 1.1.0 "${sign[@]}"
  ) >>"$B105/stage.log" 2>&1 || return 1
  java -jar "$GATES_JAR" activate "$regn" Line1 recipe mix-recipe 1.1.0 --by alice --approved-by bob "${act[@]}" >>"$B105/stage.log" 2>&1 || return 1
  # the unsigned registry still needs the command trust anchor; added after the unsigned publish and activation
  [ "$mode" = signed ] || { mkdir -p "$reg/identity"; cp "$HREG/identity/authorized-keys.jsonl" "$reg/identity/authorized-keys.jsonl"; }
}
: > "$B105/authorized-keys.jsonl"
java -jar "$GATES_JAR" identity keygen alice --out "$B105_KEYS" 2>>"$B105/stage.log" | head -1 >> "$B105/authorized-keys.jsonl"
java -jar "$GATES_JAR" identity keygen bob --out "$B105_KEYS" 2>>"$B105/stage.log" | head -1 >> "$B105/authorized-keys.jsonl"
B105_READY=1
{ grep -q '"alice"' "$B105/authorized-keys.jsonl" && grep -q '"bob"' "$B105/authorized-keys.jsonl" && stage_b105 signed && stage_b105 unsigned; } || B105_READY=0
grep -q "signed=true" "$B105/stage.log" || B105_READY=0
b105_profile_ok() {  # log -> 0 when Heimdall is ready in the required profile with a signed activation bound
  grep -q "\[BRIDGE\] ready" "$1" \
    && grep -qE "\[BRIDGE\] start .*requireSignedCommand=true requireSignedActivation=true logOnly=false" "$1" \
    && grep -q "\[BRIDGE\] activation trust = signed (target Line1)" "$1" \
    && grep -qE "\[BRIDGE\] activation bound mix-recipe@1\.1\.0 .*, signed\)" "$1" \
    && grep -q "\[BRIDGE\] enforcement = enforcing" "$1"
}
b105_launch() {  # variant registry-mode VAR=value... ; leaves the log in $B105/<variant>.log
  local variant="$1" reg="$B105/reg-$2"; shift 2
  INPUTS=(--input "registry-ledger=$(ls "$reg"/activation/*.jsonl 2>/dev/null | head -1)" --input "policy=$CMD_POLICY")
  heimdall_run "$B105/$variant.log" POLICY_PATH="$(native_path "$(pwd)/$CMD_POLICY")" REQUIRE_MATCHING_RULE=on \
    REGISTRY_PATH="$(native_path "$(pwd)/$reg")" ACTIVATION_PATH="$(native_path "$(pwd)/$reg")" \
    CONFORMANCE_PATH="$(native_path "$(pwd)/$reg/conformance/Line1-Mixer/recipe.json")" ACTIVATION_TARGET=Line1 \
    COMMAND_LEDGER_PATH="$(native_path "$(pwd)/$B105/ledger-$variant")" \
    REQUIRE_SIGNED_COMMAND=on REQUIRE_SIGNED_ACTIVATION=on ENFORCEMENT_LOG_ONLY=off "$@"
  heimdall_wait "$B105/$variant.log" 90
  heimdall_stop
}
c_b105_valid() {
  b105_launch valid signed
  ACTUAL="state=$HSTATE $(grep -oE "activation (trust = [a-z]+|bound [^ ]+)" "$B105/valid.log" | paste -sd' ' -)"
  b105_profile_ok "$B105/valid.log" || no "Heimdall did not reach ready in the required profile with the signed activation bound" || return 1
}
c_b105_refused() {  # variant registry-mode VAR=value...
  local variant="$1"; b105_launch "$@"
  local reason; reason="$(grep -oE "activation\.edge\.[a-z.-]+" "$B105/$variant.log" | head -1)"
  ACTUAL="state=$HSTATE rc=${HRC:-none} reason=${reason:-none}"
  [ "$HSTATE" = "exited" ] || no "Heimdall did not stop ($HSTATE)" || return 1
  ! grep -q "\[BRIDGE\] ready" "$B105/$variant.log" || no "Heimdall reached ready" || return 1
  [ -n "$reason" ] || no "no activation.edge.* reason in the log" || return 1
}
c_b105_control() {  # variant registry-mode expected-start-line-fragment VAR=value... : starts, profile check refuses it
  local variant="$1" mode="$2" frag="$3"; shift 3
  b105_launch "$variant" "$mode" "$@"
  ACTUAL="state=$HSTATE $(grep -oE "requireSignedCommand=[a-z]+ requireSignedActivation=[a-z]+ logOnly=[a-z]+" "$B105/$variant.log" | head -1)"
  [ "$HSTATE" = "ready" ] || no "the control did not start ($HSTATE), so it shows nothing about the profile check" || return 1
  grep -qE "\[BRIDGE\] start .*$frag" "$B105/$variant.log" || no "start line does not show $frag" || return 1
  ! b105_profile_ok "$B105/$variant.log" || no "the profile check accepted a combination outside the required profile" || return 1
  ACTUAL="$ACTUAL -> refused by the profile check"
}
if [ "$B105_READY" = "1" ]; then
  run_case B1-05/valid "signed command + signed activation bars, log-only off, target Line1 with signed material: ready, signed activation bound" c_b105_valid
  run_case B1-05/unsigned-activation "the same bars with unsigned publication and activation: never ready, activation.edge.* error" \
    c_b105_refused unsigned-activation unsigned
  run_case B1-05/unknown-target "the same bars, signed material, ACTIVATION_TARGET with no ledger: never ready, activation.edge.* error" \
    c_b105_refused unknown-target signed ACTIVATION_TARGET=Line9
  run_case B1-05/control-log-only "control: ENFORCEMENT_LOG_ONLY on starts, profile check refuses it" \
    c_b105_control control-log-only signed "logOnly=true" ENFORCEMENT_LOG_ONLY=on
  run_case B1-05/control-command-signing-off "control: REQUIRE_SIGNED_COMMAND off starts, profile check refuses it" \
    c_b105_control control-command-signing-off signed "requireSignedCommand=false" REQUIRE_SIGNED_COMMAND=off
  run_case B1-05/control-activation-signing-off "control: REQUIRE_SIGNED_ACTIVATION off binds unsigned material, profile check refuses it" \
    c_b105_control control-activation-signing-off unsigned "requireSignedActivation=false" REQUIRE_SIGNED_ACTIVATION=off
else
  tail -20 "$B105/stage.log" 2>/dev/null || true
  for id in valid unsigned-activation unknown-target control-log-only control-command-signing-off control-activation-signing-off; do
    block_case "B1-05/$id" "B1-05 activation profile" "could not stage the activation registries with bifrost's gates CLI (see $B105/stage.log)"
  done
fi

# ---------------------------------------------------------------------------
echo "[GATE] step 5: start the gate's Heimdall (recipe-edge-cmd, command policy) + wait for [BRIDGE] ready"
rm -rf "$LEDGER"   # Heimdall keeps its bdSeq and command ledger here (required)
: > "$BRIDGE_LOG"
MQTT_URL="$BROKER_URL" OPCUA_URL="$HERMOD_OPCUA_URL" SPB_GROUP="$HERMOD_SPB_GROUP" SPB_EDGE="$HERMOD_SPB_EDGE" \
  POLICY_PATH="$(native_path "$(pwd)/$CMD_POLICY")" REQUIRE_MATCHING_RULE=on \
  REGISTRY_PATH="$(native_path "$(pwd)/$HREG")" \
  CONFORMANCE_PATH="$(native_path "$(pwd)/$HREG/conformance/Line1-Mixer/1.0.0.json")" \
  COMMAND_LEDGER_PATH="$(native_path "$(pwd)/$LEDGER")" \
  REQUIRE_SIGNED_COMMAND=on REQUIRE_SIGNED_ACTIVATION=off \
  java -jar "$HEIMDALL_JAR" >"$BRIDGE_LOG" 2>&1 &
BRIDGE_PID=$!
wait_for_log "$BRIDGE_LOG" "\[BRIDGE\] ready" 90 || { cat "$BRIDGE_LOG" 2>/dev/null || true; fail "Heimdall did not reach '[BRIDGE] ready'"; }
grep -q "\[BRIDGE\] enforcement = enforcing" "$BRIDGE_LOG" || fail "Heimdall is not enforcing - the deny checks below would prove nothing"
grep -q "\[BRIDGE\] REQUIRE_SIGNED_COMMAND on" "$BRIDGE_LOG" || fail "Heimdall did not announce REQUIRE_SIGNED_COMMAND on"
grep -q "\[BRIDGE\] start group=$HERMOD_SPB_GROUP edge=$HERMOD_SPB_EDGE .*requireMatchingRule=true" "$BRIDGE_LOG" \
  || fail "Heimdall did not print its start line for $HERMOD_SPB_EDGE with REQUIRE_MATCHING_RULE on"
grep -q "rules for this edge=3)" "$BRIDGE_LOG" || fail "the staged command policy must grant exactly the example's 3 rules on $HERMOD_SPB_EDGE"
echo "[GATE] Heimdall ready, enforcing (pid tree $BRIDGE_PID)"

echo "[GATE] step 6: start the relay between Hermod's worker and the broker (:$PROXY_PORT -> $BROKER_HOSTPORT)"
kill_proxy; rm -rf "$PXDIR"; mkdir -p "$PXDIR"
"$PY" "$E05PY" proxy --listen "$PROXY_PORT" --upstream "$BROKER_HOSTPORT" --dir "$PXDIR" >"$WORK/proxy.log" 2>&1 &
for i in $(seq 1 20); do [ -f "$PXDIR/ready" ] && break; sleep 1; done
[ -f "$PXDIR/ready" ] || { cat "$WORK/proxy.log"; fail "the relay did not start on :$PROXY_PORT"; }
EVENTS="$PXDIR/events.log"; touch "$EVENTS"
pcount() { e05 count --events "$EVENTS" "$@"; }   # --kind CONN|NCMD|RESULT|HOLD|ARMED [--uuid U] [--after LINE]

# ---------------------------------------------------------------------------
echo "[GATE] step 7: build the worker + API"
./gradlew -q --no-daemon :app:build -x test :authoring-api:build -x test :conductor-runtime:build -x test >/dev/null

echo "[GATE] ===== H1-01: half or missing signer settings stop the worker before any MQTT connection ====="
worker_try() {  # name log VAR=value... : a worker with no signer settings except the ones named
  local name="$1" log="$2"; shift 2
  : > "$log"
  env -u HERMOD_COMMAND_PRINCIPAL -u HERMOD_COMMAND_KEY_FILE -u HERMOD_REQUIRE_SIGNED_COMMANDS \
    HERMOD_WORKER_NAME="$name" "$@" ./gradlew -q --no-daemon :app:run >"$log" 2>&1 &
  WPID=$!
}
c_h1_01_refused() {  # variant message VAR=value...
  local log="$WORK/h1-01-$1.log" msg="$2" conns0 i; shift 2
  conns0="$(pcount --kind CONN)"
  worker_try h101 "$log" "$@"
  for i in $(seq 1 120); do kill -0 "$WPID" 2>/dev/null || break; grep -q "starting; polling" "$log" && break; sleep 1; done
  local alive=0; kill -0 "$WPID" 2>/dev/null && alive=1
  [ "$alive" = 0 ] || { kill_jvms_by "yggdrasil.hermod.app.WorkerKt"; kill_bg "$WPID"; }
  local rc=0; [ "$alive" = 1 ] || { wait "$WPID" 2>/dev/null; rc=$?; }
  local conns1; conns1="$(pcount --kind CONN)"
  ACTUAL="stopped=$([ "$alive" = 0 ] && echo yes || echo no) rc=$rc mqttConnections=$((conns1 - conns0)) message=$(grep -oE "HERMOD_[A-Z_]+ (and|is set but) [^)]*" "$log" | head -1)"
  [ "$alive" = 0 ] || no "the worker did not stop" || return 1
  [ "$rc" != 0 ] || no "the worker stopped with exit code 0" || return 1
  grep -qF "$msg" "$log" || no "the log does not say: $msg" || return 1
  ! grep -q "starting; polling" "$log" || no "the worker started polling" || return 1
  [ "$conns1" = "$conns0" ] || no "the worker opened an MQTT connection" || return 1
}
c_h1_01_control() {
  local log="$WORK/h1-01-control.log" conns0 i; conns0="$(pcount --kind CONN)"
  worker_try h101c "$log"
  for i in $(seq 1 120); do grep -q "ncmd target .* commands unsigned" "$log" && break; kill -0 "$WPID" 2>/dev/null || break; sleep 1; done
  local started=0; grep -q "ncmd target spBv1.0/$HERMOD_SPB_GROUP/NCMD/$HERMOD_SPB_EDGE, commands unsigned" "$log" && started=1
  kill_jvms_by "yggdrasil.hermod.app.WorkerKt"; kill_bg "$WPID"; sleep 2
  ACTUAL="passedStartCheck=$([ "$started" = 1 ] && echo yes || echo no) mqttConnections=$(( $(pcount --kind CONN) - conns0 ))"
  [ "$started" = 1 ] || no "the worker did not pass its start check without the signed profile" || return 1
}
run_case H1-01/only-principal "HERMOD_COMMAND_PRINCIPAL only: start failure, no MQTT connection" \
  c_h1_01_refused only-principal "HERMOD_COMMAND_PRINCIPAL and HERMOD_COMMAND_KEY_FILE must be set together (got only HERMOD_COMMAND_PRINCIPAL)" \
  HERMOD_COMMAND_PRINCIPAL=recipe-writer
run_case H1-01/only-key "HERMOD_COMMAND_KEY_FILE only: start failure, no MQTT connection" \
  c_h1_01_refused only-key "HERMOD_COMMAND_PRINCIPAL and HERMOD_COMMAND_KEY_FILE must be set together (got only HERMOD_COMMAND_KEY_FILE)" \
  HERMOD_COMMAND_KEY_FILE="$SIGN_KEY"
run_case H1-01/neither-required "neither set with HERMOD_REQUIRE_SIGNED_COMMANDS=true: start failure, no MQTT connection" \
  c_h1_01_refused neither-required "HERMOD_REQUIRE_SIGNED_COMMANDS is set but HERMOD_COMMAND_PRINCIPAL and HERMOD_COMMAND_KEY_FILE are not" \
  HERMOD_REQUIRE_SIGNED_COMMANDS=true
run_case H1-01/control-neither-optional "control: neither set without the signed profile passes the start check" c_h1_01_control

# ---------------------------------------------------------------------------
echo "[GATE] step 8: start the worker (signed, through the relay) then the API"
WORKER_N=0
start_worker() {
  WORKER_N=$((WORKER_N + 1)); WORKER_LOG="$WORK/worker-$WORKER_N.log"; : > "$WORKER_LOG"
  HERMOD_WORKER_NAME=r2ncmd-w HERMOD_COMMAND_PRINCIPAL=recipe-writer HERMOD_COMMAND_KEY_FILE="$SIGN_KEY" \
    ./gradlew -q --no-daemon :app:run >"$WORKER_LOG" 2>&1 &
  wait_for_log "$WORKER_LOG" "starting; polling" 90
}
start_worker || fail "worker did not reach 'starting; polling'"
FIRST_WORKER_LOG="$WORKER_LOG"
grep -q "ncmd target spBv1.0/$HERMOD_SPB_GROUP/NCMD/$HERMOD_SPB_EDGE, commands signed as recipe-writer (required)" "$WORKER_LOG" \
  || fail "the worker did not report the signed-command profile for $HERMOD_SPB_EDGE"
echo "[GATE] worker up (ncmd apply mode, signed, via the relay)"

: > "$API_LOG"
./gradlew -q --no-daemon :authoring-api:run >"$API_LOG" 2>&1 &
wait_http_ok "$API/api/workflows" 60 || fail "API did not answer GET /api/workflows"
echo "[GATE] API up on 18090"

echo "[GATE] step 9: save ot-recipe-stage-activate@1.0.0 + wait for the LIVE worker to poll-bind it"
SAVE_CODE=$(curl -s -o "$WORK/save_osa.json" -w '%{http_code}' -X POST "$API/api/workflows?version=1.0.0" -H 'Content-Type: application/json' --data-binary "@$FIX/ot-recipe-stage-activate.json")
[ "$SAVE_CODE" = "200" ] || fail "save ot-recipe-stage-activate@1.0.0 expected 200, got $SAVE_CODE ($(cat "$WORK/save_osa.json"))"
SLEEP_S=$(( (HERMOD_WF_POLL_MS / 1000) + 6 ))
echo "[GATE] sleeping ${SLEEP_S}s for poll-bind..."
sleep "$SLEEP_S"
grep -q "\[worker\] bound workflow ot-recipe-stage-activate@1.0.0" "$WORKER_LOG" || fail "worker did not poll-bind the saga"
echo "[GATE] worker poll-bound ot-recipe-stage-activate@1.0.0"

aud() { psql_q "SELECT count(*) FROM command_audit WHERE node='$1' AND outcome='$2'"; }
wait_node() {  # $1=runId $2=node $3=state $4=tries
  local run="$1" node="$2" state="$3" tries="${4:-30}" i
  for i in $(seq 1 "$tries"); do curl -fsS "$API/api/runs/$run/nodes" 2>/dev/null | grep -q "\"$node\":\"$state\"" && return 0; sleep 2; done
  return 1
}
reconcile() {  # $1=reconciliationId $2=proposalRef ; a fresh request id per call (R01)
  curl -fsS -X POST "$API/api/reconciliations" -H "Idempotency-Key: gate-$(date +%s%N)-$RANDOM" -H 'Content-Type: application/json' \
    -d "{\"reconciliationId\":\"$1\",\"nodes\":[\"recipe.rpmSetpoint\"],\"source\":\"r2-ncmd-gate\",\"proposalRef\":\"$2\"}"
}
completed() { curl -s --max-time "${2:-150}" "$API/api/runs/$1?wait=true" 2>/dev/null; }
apply_count() { local n; n="$(grep -c "\[BRIDGE\] APPLY cmd=$1" "$BRIDGE_LOG" 2>/dev/null || true)"; echo "${n:-0}"; }
exec_of() { psql_rows "SELECT execution_instance_id FROM run_index WHERE run_id='$1'"; }
attempts_of() {  # runId op -> "cmdId|state|attemptNo|hasPrior|prior" rows
  psql_rows "SELECT a.cmd_id, a.state, a.attempt_no, a.has_prior, COALESCE(a.prior,'') FROM command_attempt a JOIN run_index r ON r.execution_instance_id = a.execution_instance_id WHERE r.run_id='$1' AND a.op='$2' ORDER BY a.attempt_no"
}

# ---------------------------------------------------------------------------
echo "[GATE] ===== R2-T1 / B1-02: reconcile -> approve -> saga completes over NCMD ====="
RID1="ncmd-happy"
c_r2_t1() {
  psql_q "TRUNCATE command_audit, fault_inject, source_rows, target_rows" >/dev/null
  seed_canonical
  local resp; resp="$(reconcile "$RID1" "t1")" || no "POST /reconciliations failed" || return 1
  echo "$resp" | grep -q "\"runId\":\"$RID1\"" || no "expected runId=$RID1, got $resp" || return 1
  wait_node "$RID1" activateRecipe AWAITING_APPROVAL || no "never reached the activate gate over NCMD" || return 1
  curl -fsS -X POST "$API/api/runs/$RID1/approve" >/dev/null || no "approve failed" || return 1
  completed "$RID1" | grep -q '"completed":true' || no "did not complete after approve" || return 1
  ACTUAL="completed write WRITTEN=$(aud opcua.write WRITTEN) call CONFIRMED=$(aud opcua.call CONFIRMED)"
  [ "$(aud opcua.write WRITTEN)" -ge 1 ] && [ "$(aud opcua.call CONFIRMED)" = "1" ] || no "audit counts off" || return 1
}
run_case R2-T1 "reconcile -> approve completes; write WRITTEN>=1, call CONFIRMED=1" c_r2_t1
c_b1_02() {  # op
  local op="$1" rows cmd state n
  rows="$(attempts_of "$RID1" "$op")"; n="$(printf '%s\n' "$rows" | grep -c . || true)"
  cmd="$(printf '%s\n' "$rows" | head -1 | cut -d'|' -f1)"; state="$(printf '%s\n' "$rows" | head -1 | cut -d'|' -f2)"
  INPUTS=(--input "policy.command.json=$CMD_POLICY_ORIG" --input "staged-policy=$CMD_POLICY" --input "cmdId=$cmd")
  [ "$n" = 1 ] && [ -n "$cmd" ] || no "expected one $op attempt for $RID1, got $n" || return 1
  local intents applied subj sends results
  intents="$(ledger_of "$LEDGER" "$cmd" intents)"; applied="$(ledger_of "$LEDGER" "$cmd" applied)"; subj="$(ledger_of "$LEDGER" "$cmd" subjects)"
  sends="$(pcount --kind NCMD --uuid "$cmd")"; results="$(pcount --kind RESULT --uuid "$cmd")"
  ACTUAL="hermod=$state ledgerReceived=$intents ledgerApplied=$applied subject=$subj ncmdSent=$sends resultWithSameUuid=$results"
  [ "$state" = APPLIED ] || no "Hermod's attempt is $state" || return 1
  [ "$intents" = 1 ] && [ "$applied" = 1 ] || no "applier did not apply exactly once" || return 1
  echo "$subj" | grep -q recipe-writer || no "ledger subject is not recipe-writer" || return 1
  [ "$sends" = 1 ] && [ "$results" -ge 1 ] || no "the request/response uuid pair was not seen on the wire" || return 1
}
if case_passed R2-T1; then
  run_case B1-02/write "dedicated policy + signed write: success, applied once, response uuid = request uuid" c_b1_02 write
  run_case B1-02/call "dedicated policy + signed call: success, applied once, response uuid = request uuid" c_b1_02 call
  c_h1_02_read() {
    local row; row="$(attempts_of "$RID1" write | head -1)"
    ACTUAL="hasPrior=$(echo "$row" | cut -d'|' -f4) prior=$(echo "$row" | cut -d'|' -f5)"
    [ "$(echo "$row" | cut -d'|' -f4)" = t ] && [ -n "$(echo "$row" | cut -d'|' -f5)" ] || no "the unsigned QUERY read did not answer" || return 1
  }
  run_case H1-02/read "the unsigned read on the QUERY topic still answers under the signed profile" c_h1_02_read
else
  for id in B1-02/write B1-02/call H1-02/read; do block_case "$id" "from the R2-T1 run" "R2-T1 did not pass"; done
fi

# ---------------------------------------------------------------------------
echo "[GATE] ===== R2-T1b: repeated activate confirms WITHOUT a manual reset (rearm proof) ====="
c_r2_t1b() {
  psql_q "TRUNCATE command_audit, fault_inject, source_rows, target_rows" >/dev/null
  seed_canonical
  local r="ncmd-happy-2" resp; resp="$(reconcile "$r" "t1b")" || no "reconcile failed" || return 1
  echo "$resp" | grep -q "\"runId\":\"$r\"" || no "expected runId=$r" || return 1
  wait_node "$r" activateRecipe AWAITING_APPROVAL || no "never reached the activate gate" || return 1
  curl -fsS -X POST "$API/api/runs/$r/approve" >/dev/null || no "approve failed" || return 1
  completed "$r" | grep -q '"completed":true' || no "did not complete after approve" || return 1
  ACTUAL="completed call CONFIRMED=$(aud opcua.call CONFIRMED)"
  [ "$(aud opcua.call CONFIRMED)" = "1" ] || no "call CONFIRMED is not 1" || return 1
}
run_case R2-T1b "second reconcile confirms without a manual done-bit reset" c_r2_t1b

echo "[GATE] ===== R2-T2: human veto -> reverse-NCMD RESTORE, no activate ====="
c_r2_t2() {
  psql_q "TRUNCATE command_audit, fault_inject, source_rows, target_rows" >/dev/null
  seed_canonical
  local r="ncmd-veto"
  reconcile "$r" "t2" >/dev/null || no "reconcile failed" || return 1
  wait_node "$r" activateRecipe AWAITING_APPROVAL || no "never reached the activate gate" || return 1
  curl -fsS -X POST "$API/api/runs/$r/reject" >/dev/null || no "reject failed" || return 1
  completed "$r" | grep -q '"completed":false' || no "rejected run should compensate (completed=false)" || return 1
  ACTUAL="completed=false RESTORED=$(aud opcua.write RESTORED) call CONFIRMED=$(aud opcua.call CONFIRMED)"
  [ "$(aud opcua.write RESTORED)" -ge 1 ] && [ "$(aud opcua.call CONFIRMED)" = "0" ] || no "audit counts off" || return 1
}
run_case R2-T2 "reject at the gate: RESTORE over NCMD, activate never fires" c_r2_t2

# ---------------------------------------------------------------------------
echo "[GATE] ===== B1-03: refusals at each verification stage, and another edge's topic ====="
c_b1_03() {  # stage-reason node value [RogueNcmd args] : one command on the right topic, refused at its stage
  local reason="$1" node="$2" value="$3" cmd b0; shift 3
  cmd="$(newid)"; b0="$(apply_count "$node")"
  INPUTS=(--input "staged-policy=$CMD_POLICY" --input "cmdId=$cmd")
  rogue_to "$HERMOD_SPB_EDGE" "$node" "$value" Double --cmd-id "$cmd" "$@" || no "publish failed (see $ROGUE_LOG)" || return 1
  wait_ledger "$LEDGER" "$cmd" 15 || no "the bridge did not receive the command (no ledger intent)" || return 1
  sleep 2
  local intents applied reasons; intents="$(ledger_of "$LEDGER" "$cmd" intents)"; applied="$(ledger_of "$LEDGER" "$cmd" applied)"
  reasons="$(ledger_of "$LEDGER" "$cmd" reasons)"
  ACTUAL="received=$intents reason=$reasons applied=$applied applyLineDelta=$(( $(apply_count "$node") - b0 ))"
  [ "$intents" = 1 ] || no "expected exactly one received command" || return 1
  echo "$reasons" | grep -q "$reason" || no "refused for another reason than $reason" || return 1
  grep -qE "\[BRIDGE\] DENY cmd=$node val=$value(\.0)? reason=$reason" "$BRIDGE_LOG" || no "no DENY $reason log line" || return 1
  [ "$applied" = 0 ] && [ "$(apply_count "$node")" = "$b0" ] || no "the command was applied" || return 1
}
run_case B1-03/unregistered-command "signed write of a command with no rule: received 1, no-matching-rule, applied 0" \
  c_b1_03 "no-matching-rule" "$SECRET_NODE" 1 --sign recipe-writer "$SIGN_KEY"
run_case B1-03/target-mismatch "signed write of a command whose only rule names edge recipe-edge: received 1, no-matching-rule, applied 0" \
  c_b1_03 "no-matching-rule" "$MODE_NODE" 1 --sign recipe-writer "$SIGN_KEY"
run_case B1-03/unsigned "in-range Rpm write without sub/sig: received 1, command.unsigned, applied 0" \
  c_b1_03 "command.unsigned" "$RPM_NODE" 1600
run_case B1-03/unknown-principal "in-range Rpm write signed as an unregistered principal: received 1, command.principal.unknown, applied 0" \
  c_b1_03 "command.principal.unknown" "$RPM_NODE" 1700 --sign intruder "$SIGN_KEY"
c_b1_03_other_topic() {
  local ctl cmd b0; ctl="$(newid)"; cmd="$(newid)"; b0="$(apply_count "$RPM_NODE")"
  INPUTS=(--input "controlCmdId=$ctl" --input "cmdId=$cmd")
  # control first: a signed command on the bridge's own topic reaches it, so the subscription is live
  rogue_to "$HERMOD_SPB_EDGE" "$SECRET_NODE" 2 Double --sign recipe-writer "$SIGN_KEY" --cmd-id "$ctl" || no "control publish failed" || return 1
  wait_ledger "$LEDGER" "$ctl" 15 || no "the control command did not reach the bridge, so the subscription is not proven live" || return 1
  # RogueNcmd publishes QoS 1 and returns only after the broker acknowledged it
  rogue_to recipe-edge "$RPM_NODE" 1800 Double --sign recipe-writer "$SIGN_KEY" --cmd-id "$cmd" || no "publish to the other topic was not acknowledged" || return 1
  grep -q "published NCMD topic=spBv1.0/$HERMOD_SPB_GROUP/NCMD/recipe-edge .*uuid=$cmd" "$ROGUE_LOG" || no "no publish confirmation for the other topic" || return 1
  sleep 3
  local got; got="$(ledger_of "$LEDGER" "$cmd" intents)"
  ACTUAL="controlReceived=$(ledger_of "$LEDGER" "$ctl" intents) otherTopicPublished=1 otherTopicReceived=$got applyLineDelta=$(( $(apply_count "$RPM_NODE") - b0 ))"
  [ "$got" = 0 ] || no "the bridge received a command published to another edge's topic" || return 1
  ! grep -qE "cmd=$RPM_NODE val=1800(\.0)?" "$BRIDGE_LOG" || no "the bridge logged the other-topic command" || return 1
  [ "$(apply_count "$RPM_NODE")" = "$b0" ] || no "an APPLY appeared" || return 1
}
run_case B1-03/other-topic "control received first; signed write to spBv1.0/<group>/NCMD/recipe-edge published, bridge receives 0, applied 0" \
  c_b1_03_other_topic

c_r2_t4() {
  local cmd b0; cmd="$(newid)"; b0="$(apply_count "$RPM_NODE")"
  rogue_to "$HERMOD_SPB_EDGE" "$RPM_NODE" 9999 Double --sign recipe-writer "$SIGN_KEY" --cmd-id "$cmd" || no "publish failed" || return 1
  wait_ledger "$LEDGER" "$cmd" 15 || no "not received" || return 1
  sleep 2
  ACTUAL="reason=$(ledger_of "$LEDGER" "$cmd" reasons) applied=$(ledger_of "$LEDGER" "$cmd" applied)"
  grep -qE "\[BRIDGE\] DENY cmd=$RPM_NODE .*above-max" "$BRIDGE_LOG" || no "no DENY above-max" || return 1
  [ "$(ledger_of "$LEDGER" "$cmd" applied)" = 0 ] && [ "$(apply_count "$RPM_NODE")" = "$b0" ] || no "applied" || return 1
}
run_case R2-T4 "signed Rpm=9999 (allowed node, above max): DENY above-max, applied 0" c_r2_t4

c_h1_02() {
  local id missing=""
  for id in B1-02/write B1-02/call B1-03/unregistered-command B1-03/target-mismatch B1-03/unsigned B1-03/unknown-principal B1-03/other-topic; do
    case_passed "$id" || missing="$missing $id"
  done
  ACTUAL="worker profile: $(grep -oE "ncmd target [^ ]+, commands signed as [a-z-]+ \(required\)" "$FIRST_WORKER_LOG" | head -1); not passed:${missing:- none}"
  grep -q "commands signed as recipe-writer (required)" "$FIRST_WORKER_LOG" || no "the worker did not run the signed profile" || return 1
  [ -z "$missing" ] || no "B1-02/B1-03 cases did not pass under the signed worker:$missing" || return 1
}
run_case H1-02/signed-profile "principal + key file + HERMOD_REQUIRE_SIGNED_COMMANDS: B1-02 and B1-03 pass against this worker" c_h1_02

# ---------------------------------------------------------------------------
echo "[GATE] ===== H1-03: answer lost right after apply, worker restart, late answer, resolution (Temporal, Conductor) ====="
# The same case on both engines. Temporal: the reconciliation endpoint starts the saga and a held step reports node
# state HELD. Conductor: the run API starts it with engine conductor (reconciliations start Temporal runs only); a held
# task stays IN_PROGRESS, so its node reads RUNNING and the worker logs "[conductor] hold <block>" each time Conductor
# hands the task back.
CWORKER_N=0
start_cworker() {
  CWORKER_N=$((CWORKER_N + 1)); CWORKER_LOG="$WORK/conductor-worker-$CWORKER_N.log"; : > "$CWORKER_LOG"
  HERMOD_WORKER_NAME=r2ncmd-cw HERMOD_COMMAND_PRINCIPAL=recipe-writer HERMOD_COMMAND_KEY_FILE="$SIGN_KEY" \
    ./gradlew -q --no-daemon :conductor-runtime:run >"$CWORKER_LOG" 2>&1 &
  wait_for_log "$CWORKER_LOG" "conductor workers polling" 90
}
h103_start() {  # engine label -> H103_RUN
  H103_RUN=""
  if [ "$1" = temporal ]; then
    reconcile "e05-h103-$2" "h103-$2" >/dev/null || return 1
    H103_RUN="e05-h103-$2"
  else
    local out="$WORK/h103-$2-start.json" code
    code="$(curl -s -o "$out" -w '%{http_code}' -X POST "$API/api/workflows/ot-recipe-stage-activate/1.0.0/run" \
      -H "Idempotency-Key: gate-$(date +%s%N)-$RANDOM" -H 'Content-Type: application/json' -d '{"engine":"conductor"}')"
    [ "$code" = 200 ] || return 1
    H103_RUN="$(jq_py 'd["runId"]' < "$out")"
    [ -n "$H103_RUN" ]
  fi
}
h103_held() {  # engine run step block -> 0 once the step holds
  if [ "$1" = temporal ]; then wait_node "$2" "$3" HELD 150; return; fi
  local i
  for i in $(seq 1 150); do
    curl -fsS "$API/api/runs/$2/nodes" 2>/dev/null | grep -q "\"$3\":\"RUNNING\"" && grep -qF "[conductor] hold $4" "$CWORKER_LOG" && return 0
    sleep 2
  done
  return 1
}
h103_restart() {  # engine: restart the worker that runs this engine's tasks
  if [ "$1" = temporal ]; then kill_jvms_by "yggdrasil.hermod.app.WorkerKt"; sleep 2; start_worker
  else kill_jvms_by "$CWORKER_MAIN"; sleep 2; start_cworker; fi
}
h103_end() {  # engine run: a run left held would keep its execution open; end it so the next variant starts clean
  [ -n "$2" ] || return 0
  if [ "$1" = temporal ]; then
    docker compose exec -T temporal temporal workflow terminate --address temporal:7233 --workflow-id "$2" --reason e05-cleanup >/dev/null 2>&1 || true
  else
    curl -s -o /dev/null -X DELETE "$CSERVER/api/workflow/$2?reason=e05-cleanup" || true
  fi
}
unconfirmed_ids() { curl -fsS "$API/api/commands/unconfirmed" | jq_py '" ".join(sorted(x["cmdId"] + "@" + x["executionInstanceId"] for x in d))'; }
c_h1_03() {  # write|call temporal|conductor
  local v="$1" eng="$2" lp ra rb step block held i
  if [ "$v" = write ]; then step=stageRecipe; block=opcua.write; else step=activateRecipe; block=opcua.call; fi
  if [ "$eng" = temporal ]; then lp="$v"; else lp="conductor-$v"; fi
  # A Conductor run reads the desired value the Temporal reconciliations staged in source_rows (it stages none itself).
  [ "$eng" = temporal ] || [ -n "$(psql_rows "SELECT val FROM source_rows WHERE id='recipe.rpmSetpoint'")" ] \
    || no "no desired value staged for recipe.rpmSetpoint (the Temporal reconciliations stage it)" || return 1
  # run A: same target and value, answered normally
  perturb "$RPM_NODE" 1490
  h103_start "$eng" "$lp-a" || no "run A did not start" || return 1
  ra="$H103_RUN"
  wait_node "$ra" activateRecipe AWAITING_APPROVAL || no "run A never reached the gate" || return 1
  curl -fsS -X POST "$API/api/runs/$ra/approve" >/dev/null || no "run A approve failed" || return 1
  completed "$ra" | grep -q '"completed":true' || no "run A did not complete" || return 1
  local acmd; acmd="$(attempts_of "$ra" "$v" | head -1 | cut -d'|' -f1)"
  [ -n "$acmd" ] && [ "$(attempts_of "$ra" "$v" | head -1 | cut -d'|' -f2)" = APPLIED ] || no "run A's $v attempt is not APPLIED" || return 1
  H103_OTHER_CMD="$acmd"
  # run B: the same target and value; its $v answer is held right after Heimdall applied it
  perturb "$RPM_NODE" 1490
  rm -f "$PXDIR/held-last"
  if [ "$v" = write ]; then
    : > "$PXDIR/arm"
    h103_start "$eng" "$lp-b" || no "run B did not start" || return 1
    rb="$H103_RUN"; H103_RB="$rb"
  else
    h103_start "$eng" "$lp-b" || no "run B did not start" || return 1
    rb="$H103_RUN"; H103_RB="$rb"
    wait_node "$rb" activateRecipe AWAITING_APPROVAL || no "run B never reached the gate" || return 1
    : > "$PXDIR/arm"
    curl -fsS -X POST "$API/api/runs/$rb/approve" >/dev/null || no "run B approve failed" || return 1
  fi
  for i in $(seq 1 60); do [ -s "$PXDIR/held-last" ] && break; sleep 1; done
  held="$(cat "$PXDIR/held-last" 2>/dev/null || true)"
  [ -n "$held" ] || no "the relay saw no $v NCMD from run B" || return 1
  INPUTS=(--input "heldCmdId=$held" --input "otherRunCmdId=$acmd")
  for i in $(seq 1 30); do [ "$(pcount --kind HOLD --uuid "$held")" -ge 1 ] && break; sleep 1; done
  [ "$(pcount --kind HOLD --uuid "$held")" -ge 1 ] || no "the answer for $held was not held" || return 1
  # The step holds once the call deadline (15 s + 30 s) or the write deadline (15 s) passes without an answer.
  h103_held "$eng" "$rb" "$step" "$block" || no "run B's $step did not hold" || return 1
  local execb; execb="$(exec_of "$rb")"
  # before the restart
  [ "$(attempts_of "$rb" "$v" | head -1 | cut -d'|' -f1-2)" = "$held|UNCONFIRMED" ] || no "run B's attempt is not $held UNCONFIRMED" || return 1
  [ "$(ledger_of "$LEDGER" "$held" intents)" = 1 ] && [ "$(ledger_of "$LEDGER" "$held" applied)" = 1 ] || no "Heimdall did not apply the held command exactly once" || return 1
  [ "$(unconfirmed_ids)" = "$held@$execb" ] || no "unresolved attempts before the restart: '$(unconfirmed_ids)' (want only $held@$execb)" || return 1
  local dev=""; if [ "$v" = write ]; then dev="$(read_node "$RPM_NODE")"; [ "$dev" = "1500.0" ] || no "device Rpm=$dev, want 1500.0" || return 1; fi
  # restart the worker; the held step must run again after it (more UNCONFIRMED audit rows) and still send nothing
  local aud0 mark li0 n1 i2
  aud0="$(psql_q "SELECT count(*) FROM command_audit WHERE run_id='$rb' AND outcome='UNCONFIRMED'")"
  mark="$(wc -l < "$EVENTS")"; li0="$(e05 ledger --dir "$LEDGER" --field intents)"
  h103_restart "$eng" || no "the worker did not restart" || return 1
  for i in $(seq 1 60); do
    n1="$(psql_q "SELECT count(*) FROM command_audit WHERE run_id='$rb' AND outcome='UNCONFIRMED'")"
    [ "$n1" -gt "$aud0" ] && break; sleep 2
  done
  [ "$n1" -gt "$aud0" ] || no "the held step did not run again after the restart (UNCONFIRMED audit rows $aud0 -> $n1)" || return 1
  local sends comp restored status
  sends="$(pcount --kind NCMD --after "$mark")"; i2="$(e05 ledger --dir "$LEDGER" --field intents)"
  restored="$(psql_q "SELECT count(*) FROM command_audit WHERE run_id='$rb' AND outcome='RESTORED'")"
  comp="$(curl -fsS "$API/api/runs/$rb/compensation" | jq_py 'len(d)')"
  status="$(curl -fsS "$API/api/runs/$rb")"
  [ "$sends" = 0 ] && [ "$i2" = "$li0" ] || no "after the restart: $sends NCMD sent, ledger intents $li0 -> $i2" || return 1
  [ "$restored" = 0 ] && [ "$comp" = 0 ] || no "compensation ran before reconciliation (RESTORED=$restored, timeline=$comp)" || return 1
  echo "$status" | grep -q RUNNING || no "run B is no longer running: $status" || return 1
  [ "$(unconfirmed_ids)" = "$held@$execb" ] || no "unresolved attempts after the restart: '$(unconfirmed_ids)'" || return 1
  # the late answer, then the ledger and the device, then the resolution
  : > "$PXDIR/released/$held"
  e05 publish --broker "$BROKER_HOSTPORT" --topic "$(cat "$PXDIR/held/$held.topic")" --file "$PXDIR/held/$held.bin" >>"$WORK/late.log" 2>&1 \
    || no "could not deliver the held answer" || return 1
  local late=""
  for i in $(seq 1 30); do
    late="$(curl -fsS "$API/api/commands/$held" | jq_py '",".join(str(x["ok"]) for x in d["lateResponses"])')"
    [ -n "$late" ] && break; sleep 1
  done
  [ -n "$late" ] && ! echo "$late" | grep -q False || no "the late answer was not recorded as ok ($late)" || return 1
  local ledger_says; ledger_says="$(ledger_of "$LEDGER" "$held" outcomes)"
  echo "$ledger_says" | grep -q "outcome:applied" || no "the ledger has no applied outcome for $held" || return 1
  [ "$v" != write ] || dev="$(read_node "$RPM_NODE")"
  local evidence="bifrost-ledger cmdId=$held outcome=applied; late-response ok=$late; device=${dev:-n/a (call: no persistent device value)}"
  H103_OTHER_CODE="$(curl -s -o "$WORK/h103-$v-other.json" -w '%{http_code}' -X POST "$API/api/commands/$acmd/resolution" -H 'Content-Type: application/json' \
    -d "{\"resolvedBy\":\"e05-gate\",\"outcome\":\"APPLIED\",\"evidence\":\"control\",\"note\":\"other run\"}")"
  H103_OTHER_BODY="$(cat "$WORK/h103-$v-other.json")"
  local code; code="$(curl -s -o "$WORK/h103-$v-resolve.json" -w '%{http_code}' -X POST "$API/api/commands/$held/resolution" -H 'Content-Type: application/json' \
    -d "{\"resolvedBy\":\"e05-gate\",\"outcome\":\"APPLIED\",\"evidence\":\"$evidence\",\"note\":\"H1-03 $v\"}")"
  [ "$code" = 200 ] || no "resolution of $held answered $code ($(cat "$WORK/h103-$v-resolve.json"))" || return 1
  # only run B goes on, and without another send
  if [ "$v" = write ]; then
    wait_node "$rb" activateRecipe AWAITING_APPROVAL 60 || no "run B did not go on after the resolution" || return 1
    curl -fsS -X POST "$API/api/runs/$rb/approve" >/dev/null || no "run B approve failed" || return 1
  fi
  completed "$rb" 150 | grep -q '"completed":true' || no "run B did not complete after the resolution" || return 1
  local nb ares; nb="$(attempts_of "$rb" "$v" | grep -c . || true)"
  ares="$(curl -fsS "$API/api/commands/$acmd" | jq_py 'd["resolution"]')"
  ACTUAL="held=$held ledgerApplied=$(ledger_of "$LEDGER" "$held" applied) ncmdSentForHeld=$(pcount --kind NCMD --uuid "$held") unresolvedBefore/AfterRestart=1/1 sendsAfterRestart=$sends compensation=$comp late=$late resolution=200 attemptsForStep=$nb otherRunResolution=$ares unresolvedNow=$(unconfirmed_ids | wc -w) $([ "$v" = write ] && echo "device=$dev")"
  [ "$(pcount --kind NCMD --uuid "$held")" = 1 ] && [ "$nb" = 1 ] || no "run B's $v was sent again" || return 1
  [ "$(ledger_of "$LEDGER" "$held" applied)" = 1 ] || no "the held command was applied again" || return 1
  [ "$ares" = None ] || no "the other run's attempt got a resolution" || return 1
  [ -z "$(unconfirmed_ids)" ] || no "attempts are still unresolved: $(unconfirmed_ids)" || return 1
}
c_h1_03_control() {
  ACTUAL="POST /api/commands/<run A cmdId>/resolution -> $H103_OTHER_CODE $H103_OTHER_BODY"
  [ "$H103_OTHER_CODE" = 409 ] && echo "$H103_OTHER_BODY" | grep -q not-unconfirmed || no "resolving the other run's applied attempt was not refused 409 not-unconfirmed" || return 1
}
h103_cases() {  # engine label
  local eng="$1" name="$2" v
  for v in write call; do
    H103_OTHER_CODE=""; H103_OTHER_BODY=""; H103_RB=""
    run_case "H1-03/$eng-$v" "$name: two runs, same target/value, run B's $v answer held: applied once each, only B unresolved (1), 0 sends and 0 compensation across a worker restart; late answer + ledger + device -> only B resolved and completes" c_h1_03 "$v" "$eng"
    if [ -n "$H103_OTHER_CODE" ]; then
      run_case "H1-03/$eng-$v/control-other-run" "control: resolving run A's applied $v is refused 409 not-unconfirmed" c_h1_03_control
    else
      block_case "H1-03/$eng-$v/control-other-run" "control: 409 not-unconfirmed" "H1-03/$eng-$v stopped before the resolution step"
    fi
    h103_end "$eng" "$H103_RB"
  done
}
h103_cases temporal Temporal
CONDUCTOR_DOWN=""
if ! curl -fs --max-time 10 "$CSERVER/health" 2>/dev/null | grep -q '"healthy":true'; then
  CONDUCTOR_DOWN="Conductor is not healthy at $CSERVER/health (docker compose up -d conductor)"
elif ! start_cworker; then
  CONDUCTOR_DOWN="the Conductor worker did not reach 'conductor workers polling' (see $CWORKER_LOG)"
elif ! grep -q "commands signed as recipe-writer (required)" "$CWORKER_LOG"; then
  CONDUCTOR_DOWN="the Conductor worker did not report the signed-command profile"
fi
if [ -z "$CONDUCTOR_DOWN" ]; then
  echo "[GATE] Conductor worker up (ncmd apply mode, signed, via the relay)"
  h103_cases conductor Conductor
else
  echo "[GATE] H1-03 on Conductor not run: $CONDUCTOR_DOWN"
  for v in write call; do
    block_case "H1-03/conductor-$v" "Conductor: the H1-03 checks" "$CONDUCTOR_DOWN"
    block_case "H1-03/conductor-$v/control-other-run" "control: 409 not-unconfirmed" "$CONDUCTOR_DOWN"
  done
fi
# The later cases count the relay's traffic; no Conductor worker stays on it.
kill_jvms_by "$CWORKER_MAIN" || true

# ---------------------------------------------------------------------------
echo "[GATE] ===== R2-T5: fail-closed - bridge down -> hermod ncmd write unanswered -> no completion ====="
c_r2_t5() {
  psql_q "TRUNCATE command_audit, fault_inject, source_rows, target_rows" >/dev/null
  seed_canonical
  kill_bridge; BRIDGE_PID=""; sleep 3
  local r="ncmd-failclosed" fc=0 i res
  reconcile "$r" "t5" >/dev/null || no "reconcile failed to start" || return 1
  for i in $(seq 1 40); do grep -qE "ncmd write timeout|PermanentBlockFailure" "$WORKER_LOG" 2>/dev/null && { fc=1; break; }; sleep 2; done
  [ "$fc" = 1 ] || no "worker did not log an ncmd write timeout within the bound" || return 1
  res="$(completed "$r" 150 || true)"
  ACTUAL="result=${res:-<no terminal within bound>} call CONFIRMED=$(aud opcua.call CONFIRMED)"
  ! echo "$res" | grep -q '"completed":true' || no "run completed with the bridge down" || return 1
  [ "$(aud opcua.call CONFIRMED)" = "0" ] || no "activate confirmed with the bridge down" || return 1
}
run_case R2-T5 "bridge down: write unanswered, run does not complete, activate never confirmed" c_r2_t5

# ---------------------------------------------------------------------------
echo "[GATE] ===== E05/applier-count: Hermod's outcomes vs the wire vs Heimdall's ledger ====="
c_e05_count() {
  psql_rows "SELECT a.cmd_id, a.state, COALESCE(r.outcome,'') FROM command_attempt a LEFT JOIN command_resolution r ON r.cmd_id = a.cmd_id" > "$REPORT/attempts.txt"
  local out rc lines led
  out="$(e05 crosscheck --ledger "$LEDGER" --events "$EVENTS" --attempts "$REPORT/attempts.txt" --out "$REPORT/applier-count.json")"; rc=$?
  lines="$(grep -c "\[BRIDGE\] APPLY cmd=.* ok=true" "$BRIDGE_LOG" || true)"; led="$(e05 ledger --dir "$LEDGER" --field applied)"
  INPUTS=(--input "attempts=$REPORT/attempts.txt" --input "relay-events=$EVENTS")
  ACTUAL="$(echo "$out" | head -1) bridgeApplyOkLines=$lines"
  [ "$rc" = 0 ] || no "$(echo "$out" | tail -n +2 | paste -sd';' -)" || return 1
  [ "$lines" = "$led" ] && [ "$led" -gt 0 ] || no "bridge APPLY ok=true lines ($lines) differ from the ledger's applied entries ($led)" || return 1
}
run_case E05/applier-count "every Hermod send applied at most once and its state matches the ledger; nothing applied that Hermod did not send" c_e05_count

exit 0
