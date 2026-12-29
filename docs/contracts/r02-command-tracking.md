# R02: command attempts and unconfirmed results (v1)

## Status

- Version: 1
- Accepted: 2026-12-16
- Owner: `hermod` (the sender of NCMD commands)
- Counterpart: `bifrost` Heimdall (the bridge that receives, authorizes, and applies NCMD commands)
- Companion contract: `r01-execution-instance.md` (the source of `executionInstanceId`)

This contract is about Hermod's own records. It adds no runtime dependency between the `hermod` and `bifrost` repositories, and Hermod never reads Bifrost's files.

## Why

The Yggdrasil implementation plan (work item H1; review item R02) requires that a command whose result is unknown is never sent again automatically and is never compensated automatically, and that every command attempt can be traced and resolved later.

When an NCMD has been published and no response arrives before the deadline, or when the process restarts while waiting, the result on the device is unknown. Because the current code represents an explicit refusal and an unknown result identically and drops late responses after a time-out, Hermod cannot separate a refused command from an unconfirmed one, nor can it preserve the record needed to trace and resolve an attempt later. This contract defines the attempt identity, outcome states, hold rules, evidence order, late-response handling, resolution record, and compatibility rules needed to satisfy H1 and R02.

## Today

The current behaviour in the codebase is as follows:

- `SparkplugNcmdApplyPort` sends an NCMD with a fresh `cmdId` (the request payload `uuid`) and waits for the bridge's response, which echoes that `cmdId`. On time-out, the pending entry is removed and any late response arriving afterward is dropped.
- `ApplyOutcome` is `(ok: Boolean, detail: String)`. Because `ok=false` means "not confirmed", an explicit refusal from the bridge and an unknown result look the same to callers.
- Heimdall's replay refusal for writes is an in-memory window of recently seen command ids. A bridge restart empties that window, and an id that has aged out of the window can be replayed.
- Method calls are reserved in the command ledger when a ledger is configured (`COMMAND_LEDGER_PATH`). `REQUIRE_COMMAND_LEDGER` refuses a command whose `INTENT` cannot be written to the ledger.
- On the direct OPC UA path Hermod confirms a write by reading the node back (confirm-by-read). On the NCMD path the bridge's response decides the outcome, and Hermod can read a node through the same NCMD exchange (a `read` command).

Taken together, these facts mean that Hermod cannot rely on the bridge to prevent a replayed write after a restart, cannot distinguish an explicit refusal from an unknown outcome in `ApplyOutcome`, and loses late responses once a wait times out.

## Decisions

**C1. Attempt identity.** Each command attempt is keyed by `(executionInstanceId, stepId, businessRequestId, attemptNo)` and gets a fresh `cmdId`, with `executionInstanceId` coming from `r01-execution-instance.md`. A `cmdId` is never reused, because the bridge's write replay window is not durable across restarts or aging. Hermod stores the attempt row, including its `cmdId`, before the NCMD is published. If a repeated request arrives with the same `(executionInstanceId, stepId, businessRequestId, attemptNo)` key, Hermod returns the stored attempt instead of sending another NCMD.

**C2. Three outcomes.** Every command attempt produces one of three outcomes, and writes and method calls follow the same rule:

- `APPLIED`: the bridge answered success.
- `REFUSED`: the bridge answered with a refusal, or the command failed before it was published.
- `UNCONFIRMED`: the command was published and no answer arrived before the deadline, or the process restarted while waiting.

When a worker stops while a Temporal command step waits, the step runs again on another worker and goes by the stored attempt: an `APPLIED` or `UNCONFIRMED` one is not sent again. An attempt that is still being sent after its deadline becomes `UNCONFIRMED` and holds the step. A step that runs out of time again holds too. On the direct OPC UA path there is no stored attempt, so the step fails the run.

**C3. Hold on UNCONFIRMED.** When an attempt is `UNCONFIRMED`, the step does not complete, retry, or compensate. Automatic retry and automatic compensation are disabled for that step until a resolution exists. The engine-specific mechanism used to hold the step (Temporal activity result or Conductor task status) is chosen in the H1 implementation, not here.

**C4. Evidence for resolution.** Evidence used to resolve an `UNCONFIRMED` attempt is considered in the following order:

1. The device state read by Hermod (a read of the target node through the NCMD `read` exchange).
2. A late response for the same `cmdId`.
3. The Bifrost command ledger record, read by an operator or a test harness.

Hermod's code does not read the Bifrost command ledger file.

**C5. What the bridge guarantees.** Hermod relies on the bridge refusing an unsigned or unauthorized command. Hermod does not rely on the bridge refusing a replayed write after a restart. That boundary is why C1 never reuses a `cmdId` and C3 forbids automatic resend.

**C6. Late responses.** A response that arrives while the attempt is `UNCONFIRMED` is recorded against its `cmdId` with its arrival time and becomes evidence under C4. A response that arrives after a resolution already exists is recorded as late-after-resolution and changes nothing. Every worker hears every response. A response for an attempt another worker is still waiting for settles that attempt and is not late. The same late response is stored once.

**C7. Resolution record.** An operator resolves an `UNCONFIRMED` attempt by recording:

- `resolvedBy` (principal),
- `resolvedAt`,
- `outcome` (`APPLIED` or `NOT_APPLIED`),
- the evidence used, and
- a note.

Before a resolution exists for that step, the following actions are forbidden: sending another attempt, compensating, and marking the step done.

**C8. ApplyOutcome compatibility.** `ApplyOutcome` gains a `state` field (`APPLIED`, `REFUSED`, `UNCONFIRMED`) and a nullable `cmdId`. Defaults are provided so existing callers continue to compile: `ok=true` maps to `APPLIED` and `ok=false` maps to `REFUSED`. Only the Sparkplug NCMD path produces `UNCONFIRMED`; the direct OPC UA path keeps its current behaviour.

## Tests that hold this contract

The tests from the implementation plan that hold this contract are `H1-01`, `H1-02`, `H1-03`, `B1-02`, `B1-03`, `E05`, and `E12` step 4.

Specifically, the tests must verify the following scenario across all required combinations:

- Run two executions with the same target and value, and block the response after the device has applied one of the two executions.
- Across a restart, each command is applied once, exactly one attempt is `UNCONFIRMED`, and no resend or compensation happens before resolution.
- Delivering the late response and the read-back resolves only the right execution.
- Repeat the scenario for both write and call operations, and for both Temporal and Conductor.

## Not decided here

This contract does not decide the following items:

- The engine-specific hold mechanism for `UNCONFIRMED` attempts (see C3; chosen in the H1 implementation).
- The operator interface for resolving `UNCONFIRMED` attempts.
- Time limits for accepting late responses.
- What happens on Conductor when the worker of a command step stops, which Conductor's own task timeout handles.
- Any durable replay protection inside Bifrost (that would be a Bifrost change).
