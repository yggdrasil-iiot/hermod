"""Read-only checks for the E07/E08 part of the outbound-emit gate (scripts/run-outbound-emit-gate.sh).

Each subcommand prints one JSON document to stdout. Nothing here writes to Hermod, the twin or Conductor.

  h3-all <api> <token-file> <stream> <after> <limit>
      Every event of <stream> after <after>, read page by page from the H3 recovery API. Fails (exit 1) when the
      pages break the H3-01 rules: a position at or below the cursor, a gap, a duplicate, or nextPosition not the last
      position of the page; an empty last page must keep the cursor.
  twin-state <sqlite-file> <stream>
      The twin's persisted state for <stream>: cursor, per-key annotation and counts, applied event ids and the keys
      each event was recorded for.
  consistency <twin-state.json> <ledger.json>
      Compares the twin with Hermod's ledger: partial applies, events or keys from outside the ledger (mixing),
      ledger events the twin has not processed, and per-key final state against the ledger's newest execution.
      Exit 1 when any count is not 0.
  negative-controls <twin-state.json> <ledger.json>
      Runs consistency on three altered copies of a clean twin state (one key record dropped, one key moved to a
      foreign execution, the cursor moved back) and exits 0 only if each copy fails for its own reason.
  conductor-run <conductor-api> <workflow-id>
      Status, input and the first task's input of a Conductor workflow, read directly from the server.
  conductor-comp <conductor-api> <workflow-id> <compensation-workflow-name>
      The compensation workflow Conductor started for <workflow-id>, with its status and task statuses.
  proxy-count <proxy-log> <workflow-id> <from-line>
      rerunWorkflow requests and getWorkflow reads for <workflow-id> in the counting proxy log from line <from-line>.
"""
import copy
import json
import sqlite3
import sys
import urllib.request

TERMINAL = {"CONFIRMED": "CLEARED", "RECON_FAILED": "RECONCILING_FAILED"}


def http_json(url, token=None):
    req = urllib.request.Request(url)
    if token:
        req.add_header("Authorization", "Bearer " + token)
    with urllib.request.urlopen(req, timeout=30) as r:
        return json.loads(r.read().decode("utf-8"))


def event_type(e):
    return e.get("type") or e.get("eventType")


def keys_of(e):
    return sorted({n.get("logicalKey") for n in e.get("nodes") or [] if n.get("logicalKey")})


def h3_all(api, token_file, stream, after, limit):
    token = open(token_file, encoding="utf-8").read().strip()
    cursor, events, pages, problems = int(after), [], 0, []
    while True:
        page = http_json(f"{api}/api/governance/events?stream={stream}&after={cursor}&limit={limit}", token)
        pages += 1
        if page.get("stream") != stream:
            problems.append(f"page answered for stream {page.get('stream')!r}")
        evs = page.get("events") or []
        for e in evs:
            p = e.get("position")
            if p != cursor + 1:
                problems.append(f"position {p} after cursor {cursor} (gap, duplicate or order)")
            cursor = p if isinstance(p, int) else cursor
            events.append(e)
        if evs and page.get("nextPosition") != cursor:
            problems.append(f"nextPosition {page.get('nextPosition')} is not the last position {cursor}")
        if not evs and page.get("nextPosition") != cursor:
            problems.append(f"empty page moved the cursor from {cursor} to {page.get('nextPosition')}")
        if not page.get("hasMore"):
            break
        if not evs:
            problems.append("hasMore with an empty page")
            break
    ids = [e.get("eventId") for e in events]
    if len(ids) != len(set(ids)):
        problems.append("duplicate eventId across pages")
    out = {"stream": stream, "after": int(after), "limit": int(limit), "pages": pages, "last": cursor,
           "events": events, "problems": problems}
    print(json.dumps(out, sort_keys=True))
    return 0 if not problems else 1


def twin_state(path, stream):
    con = sqlite3.connect(f"file:{path}?mode=ro", uri=True, timeout=10)
    try:
        row = con.execute("SELECT scope_id, cursor, events_applied, events_duplicate FROM recon_stream WHERE stream_id=?",
                          (stream,)).fetchone()
        if row is None:
            print(json.dumps({"stream": stream, "missing": True}))
            return 1
        scope, cursor, applied, duplicate = row
        keys = {}
        for k, ann, a, d, i, c in con.execute(
                "SELECT logical_key, annotation, applied, duplicate, ignored, conflicts FROM recon_key WHERE scope_id=?", (scope,)):
            keys[k] = {"annotation": json.loads(ann), "applied": a, "duplicate": d, "ignored": i, "conflicts": c}
        events = {}
        for eid, pos, src in con.execute("SELECT event_id, position, source FROM recon_event WHERE scope_id=?", (scope,)):
            events[eid] = {"position": pos, "source": src, "keys": []}
        orphan_key_events = []
        for k, eid in con.execute("SELECT logical_key, event_id FROM recon_key_event WHERE scope_id=?", (scope,)):
            if eid in events:
                events[eid]["keys"].append(k)
            else:
                orphan_key_events.append([k, eid])
        for e in events.values():
            e["keys"].sort()
        other = [r[0] for r in con.execute(
            "SELECT DISTINCT s.stream_id FROM recon_stream s JOIN recon_event e ON e.scope_id = s.scope_id WHERE s.scope_id<>?",
            (scope,))]
    finally:
        con.close()
    print(json.dumps({"stream": stream, "cursor": cursor, "eventsApplied": applied, "eventsDuplicate": duplicate,
                      "keys": keys, "events": events, "orphanKeyEvents": orphan_key_events,
                      "otherStreamsWithEvents": other}, sort_keys=True))
    return 0


def consistency_of(twin, ledger):
    by_id = {e["eventId"]: e for e in ledger["events"]}
    last = max([e["position"] for e in ledger["events"]] or [0])
    partial, mixing, unprocessed, mismatch = [], [], [], []
    tev = twin.get("events") or {}
    # Unprocessed: every ledger event must be recorded by the twin, and its cursor must reach the ledger's end.
    for eid, e in by_id.items():
        if eid not in tev:
            unprocessed.append(f"position {e['position']} ({eid}) not recorded by the twin")
    if twin.get("cursor") != last:
        unprocessed.append(f"twin cursor {twin.get('cursor')} != ledger last position {last}")
    # Mixing: nothing in the twin may come from outside this stream's ledger.
    for eid, t in tev.items():
        if eid not in by_id:
            mixing.append(f"twin event {eid} is not in the ledger of {ledger['stream']}")
        elif t.get("position") is not None and t["position"] != by_id[eid]["position"]:
            mixing.append(f"twin event {eid} at position {t['position']}, ledger {by_id[eid]['position']}")
    for k, eid in twin.get("orphanKeyEvents") or []:
        mixing.append(f"key {k} recorded event {eid} the twin never applied")
    if twin.get("otherStreamsWithEvents"):
        mixing.append(f"events stored under other streams: {twin['otherStreamsWithEvents']}")
    ledger_keys = {k for e in by_id.values() for k in keys_of(e)}
    for k, kv in (twin.get("keys") or {}).items():
        a = kv["annotation"]
        if k not in ledger_keys:
            mixing.append(f"twin key {k} is not carried by any ledger event")
            continue
        src = by_id.get(a.get("eventId"))
        if src is None:
            mixing.append(f"key {k} shows event {a.get('eventId')} not in the ledger")
        elif src.get("executionInstanceId") != a.get("executionInstanceId") or k not in keys_of(src):
            mixing.append(f"key {k} shows execution {a.get('executionInstanceId')} from event {a.get('eventId')} "
                          f"of execution {src.get('executionInstanceId')}")
    # Partial: every recorded event has all its keys recorded in the same transaction.
    for eid, t in tev.items():
        e = by_id.get(eid)
        if e is None or event_type(e) not in ("RECONCILING", "CONFIRMED", "RECON_FAILED"):
            continue
        missing = sorted(set(keys_of(e)) - set(t.get("keys") or []))
        if missing:
            partial.append(f"event {eid} (position {e['position']}) recorded without keys {missing}")
    # Final state per key: the newest generation's terminal outcome (or RECONCILING when it has none).
    for k in sorted(ledger_keys):
        evs = [e for e in by_id.values() if k in keys_of(e) and e.get("runGeneration") is not None]
        if not evs:
            continue
        gen = max(e["runGeneration"] for e in evs)
        newest = [e for e in evs if e["runGeneration"] == gen]
        term = [e for e in newest if event_type(e) in TERMINAL]
        want_state = TERMINAL[event_type(term[0])] if len(term) == 1 else ("CONFLICT" if term else "RECONCILING")
        want_exec = newest[0].get("executionInstanceId")
        got = ((twin.get("keys") or {}).get(k) or {}).get("annotation") or {}
        if got.get("executionInstanceId") != want_exec or got.get("state") != want_state:
            mismatch.append(f"key {k}: twin {got.get('state')}/{got.get('executionInstanceId')} "
                            f"!= ledger {want_state}/{want_exec} (generation {gen})")
    return {"partial": len(partial), "mixing": len(mixing), "unprocessed": len(unprocessed),
            "keyMismatch": len(mismatch), "ledgerEvents": len(by_id), "twinEvents": len(tev), "lastPosition": last,
            "details": partial + mixing + unprocessed + mismatch}


def consistency(twin_file, ledger_file):
    twin = json.load(open(twin_file, encoding="utf-8"))
    ledger = json.load(open(ledger_file, encoding="utf-8"))
    r = consistency_of(twin, ledger)
    print(json.dumps(r, sort_keys=True))
    ok = r["ledgerEvents"] > 0 and not (r["partial"] or r["mixing"] or r["unprocessed"] or r["keyMismatch"])
    return 0 if ok else 1


def negative_controls(twin_file, ledger_file):
    twin = json.load(open(twin_file, encoding="utf-8"))
    ledger = json.load(open(ledger_file, encoding="utf-8"))
    results = []
    base = consistency_of(twin, ledger)
    clean = base["ledgerEvents"] > 0 and not (base["partial"] or base["mixing"] or base["unprocessed"] or base["keyMismatch"])
    results.append({"control": "baseline", "expected": "clean", "result": base, "ok": clean})
    # 1. Drop one key record of a recorded multi-key event: must be counted as a partial apply.
    t = copy.deepcopy(twin)
    multi = [eid for eid, e in t["events"].items() if len(e["keys"]) >= 2]
    if multi:
        t["events"][multi[0]]["keys"] = t["events"][multi[0]]["keys"][1:]
        r = consistency_of(t, ledger)
        results.append({"control": "drop-key-record", "expected": "partial>=1", "result": r, "ok": r["partial"] >= 1})
    else:
        results.append({"control": "drop-key-record", "expected": "partial>=1", "ok": False,
                        "result": "no recorded event with two keys to alter"})
    # 2. Move one key to an execution its event does not belong to: must be counted as mixing.
    t = copy.deepcopy(twin)
    if t["keys"]:
        k = sorted(t["keys"])[0]
        t["keys"][k]["annotation"]["executionInstanceId"] = "foreign-execution"
        r = consistency_of(t, ledger)
        results.append({"control": "foreign-execution", "expected": "mixing>=1", "result": r, "ok": r["mixing"] >= 1})
    else:
        results.append({"control": "foreign-execution", "expected": "mixing>=1", "ok": False, "result": "no keys"})
    # 3. Move the cursor back and forget the last event: must be counted as unprocessed.
    t = copy.deepcopy(twin)
    last = max(ledger["events"], key=lambda e: e["position"]) if ledger["events"] else None
    if last is not None:
        t["cursor"] = last["position"] - 1
        t["events"].pop(last["eventId"], None)
        r = consistency_of(t, ledger)
        results.append({"control": "cursor-behind", "expected": "unprocessed>=1", "result": r, "ok": r["unprocessed"] >= 1})
    else:
        results.append({"control": "cursor-behind", "expected": "unprocessed>=1", "ok": False, "result": "empty ledger"})
    print(json.dumps(results, sort_keys=True))
    return 0 if all(x["ok"] for x in results) else 1


def conductor_run(base, wf):
    w = http_json(f"{base}/workflow/{wf}?includeTasks=true")
    tasks = sorted(w.get("tasks") or [], key=lambda t: t.get("seq", 0))
    first = next((t for t in tasks if t.get("taskType") not in ("DECISION", "SWITCH", "FORK", "JOIN")), None)
    print(json.dumps({"workflowId": wf, "status": w.get("status"), "input": w.get("input") or {},
                      "firstTask": None if first is None else {"ref": first.get("referenceTaskName"),
                                                               "input": first.get("inputData") or {}},
                      "tasks": [{"ref": t.get("referenceTaskName"), "status": t.get("status"),
                                 "executionInstanceId": (t.get("inputData") or {}).get("_executionInstanceId")}
                                for t in tasks]}, sort_keys=True))
    return 0


def conductor_comp(base, wf, comp_name):
    import urllib.parse
    q = urllib.parse.quote(f'workflowType="{comp_name}"')
    res = http_json(f"{base}/workflow/search-v2?start=0&size=50&sort=startTime:DESC&freeText=*&query={q}")
    found = []
    for r in res.get("results") or []:
        w = http_json(f"{base}/workflow/{r['workflowId']}?includeTasks=true")
        if (w.get("input") or {}).get("workflowId") == wf:
            found.append({"workflowId": r["workflowId"], "status": w.get("status"),
                          "executionInstanceId": (w.get("input") or {}).get("executionInstanceId"),
                          "tasks": [{"ref": t.get("referenceTaskName"), "status": t.get("status"),
                                     "executionInstanceId": (t.get("inputData") or {}).get("_executionInstanceId")}
                                    for t in sorted(w.get("tasks") or [], key=lambda t: t.get("seq", 0))]})
    print(json.dumps({"workflowId": wf, "compensations": found}, sort_keys=True))
    return 0


def proxy_count(log, wf, from_line):
    rerun, get, bodies = 0, 0, []
    with open(log, encoding="utf-8") as f:
        for i, line in enumerate(f, start=1):
            if i < int(from_line) or not line.strip():
                continue
            r = json.loads(line)
            if r.get("workflowId") != wf:
                continue
            if r["kind"] == "rerunWorkflow":
                rerun += 1
                bodies.append({"status": r.get("status"), "body": r.get("body")})
            elif r["kind"] == "getWorkflow":
                get += 1
    print(json.dumps({"workflowId": wf, "rerunWorkflow": rerun, "getWorkflow": get, "rerunBodies": bodies}, sort_keys=True))
    return 0


def main(argv):
    cmd, args = argv[1], argv[2:]
    fn = {"h3-all": h3_all, "twin-state": twin_state, "consistency": consistency,
          "negative-controls": negative_controls, "conductor-run": conductor_run, "conductor-comp": conductor_comp,
          "proxy-count": proxy_count}[cmd]
    return fn(*args)


if __name__ == "__main__":
    sys.exit(main(sys.argv))
