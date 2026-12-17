#!/usr/bin/env python3
"""Helpers for the E05 checks in scripts/run-r2-ncmd-gate.sh. Standard library only.

Subcommands:
  proxy     MQTT 3.1.1 relay between Hermod's worker and the broker. Logs every NCMD Hermod publishes and
            every RESULT it is sent, keyed by the Sparkplug payload uuid (the cmdId). When the file
            <dir>/arm exists, the next NCMD's answer is held back on every connection (one shot arm): the
            RESULT is saved to <dir>/held/<cmdId>.bin, acknowledged to the broker, and not forwarded, until
            <dir>/released/<cmdId> exists; after that a RESULT for it is forwarded as a late answer.
  publish   Publish a file's bytes to a topic (QoS 1) on a broker; used to deliver a held answer late.
  count     Count proxy events of one kind, optionally for one uuid and after a line mark.
  ledger    Count Heimdall command-ledger entries (all, or for one cmdId).
  case      Append one case result to a JSONL file and print its PASS/FAIL/BLOCKED line.
  summary   Write summary.json from the case file; every expected case without a result is BLOCKED.
  crosscheck Compare Hermod's attempts, the proxy's wire log and the Heimdall ledger per cmdId.
"""
import argparse
import hashlib
import json
import os
import re
import socket
import sys
import threading
import time

UUID_RE = re.compile(rb"[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")


def now_ms():
    return int(time.time() * 1000)


# ---------------------------------------------------------------------------------------------- MQTT framing
def read_exact(sock, n):
    buf = b""
    while len(buf) < n:
        chunk = sock.recv(n - len(buf))
        if not chunk:
            raise EOFError
        buf += chunk
    return buf


def read_packet(sock):
    """One MQTT control packet: (raw bytes, packet type, flags, body)."""
    head = read_exact(sock, 1)
    length, mult, lenbytes = 0, 1, b""
    while True:
        b = read_exact(sock, 1)
        lenbytes += b
        length += (b[0] & 0x7F) * mult
        if b[0] & 0x80 == 0:
            break
        mult *= 128
    body = read_exact(sock, length) if length else b""
    return head + lenbytes + body, head[0] >> 4, head[0] & 0x0F, body


def encode_len(n):
    out = b""
    while True:
        d = n % 128
        n //= 128
        out += bytes([d | 0x80 if n else d])
        if not n:
            return out


def parse_publish(flags, body):
    """(topic, qos, packet id or None, payload) of a PUBLISH body."""
    qos = (flags >> 1) & 0x03
    tlen = int.from_bytes(body[0:2], "big")
    topic = body[2:2 + tlen].decode("utf-8", "replace")
    pos = 2 + tlen
    pid = None
    if qos > 0:
        pid = int.from_bytes(body[pos:pos + 2], "big")
        pos += 2
    return topic, qos, pid, body[pos:]


def first_uuid(payload):
    m = UUID_RE.search(payload)
    return m.group(0).decode() if m else None


# ---------------------------------------------------------------------------------------------- proxy
class Proxy:
    def __init__(self, upstream, directory):
        self.upstream = upstream
        self.dir = directory
        self.held_dir = os.path.join(directory, "held")
        os.makedirs(self.held_dir, exist_ok=True)
        os.makedirs(os.path.join(directory, "released"), exist_ok=True)
        self.events = os.path.join(directory, "events.log")
        self.lock = threading.Lock()
        self.hold = set()       # cmdIds whose answer is held once
        self.held = set()       # cmdIds whose answer was held
        self.conns = 0

    def log(self, line):
        with self.lock:
            with open(self.events, "a", encoding="utf-8") as f:
                f.write("%d %s\n" % (now_ms(), line))

    def serve(self, port):
        srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        srv.bind(("127.0.0.1", port))
        srv.listen(16)
        with open(os.path.join(self.dir, "ready"), "w") as f:
            f.write(str(port))
        while True:
            client, _ = srv.accept()
            # The upstream connect runs off the accept loop, so a connect that hangs while the broker is
            # starting cannot hold back the other clients' reconnects.
            threading.Thread(target=self.open, args=(client,), daemon=True).start()

    def open(self, client):
        host, uport = self.upstream.rsplit(":", 1)
        try:
            up = socket.create_connection((host, int(uport)), timeout=10)
            up.settimeout(None)
        except OSError as e:
            self.log("UPSTREAM-FAIL %s" % e)
            client.close()
            return
        with self.lock:
            self.conns += 1
            n = self.conns
        self.log("CONN %d" % n)
        up_lock = threading.Lock()
        threading.Thread(target=self.c2b, args=(client, up, up_lock, n), daemon=True).start()
        threading.Thread(target=self.b2c, args=(client, up, up_lock, n), daemon=True).start()

    @staticmethod
    def reason(e):
        return "error-%s" % (e.errno if getattr(e, "errno", None) is not None else type(e).__name__)

    def c2b(self, client, up, up_lock, n):
        why = "ended"
        try:
            while True:
                raw, ptype, flags, body = read_packet(client)
                if ptype == 3:
                    topic, _, _, payload = parse_publish(flags, body)
                    if "/NCMD/" in topic:
                        cmd = first_uuid(payload)
                        arm = os.path.join(self.dir, "arm")
                        if cmd and os.path.exists(arm):
                            try:
                                os.remove(arm)
                            except OSError:
                                pass
                            with self.lock:
                                self.hold.add(cmd)
                            with open(os.path.join(self.dir, "held-last"), "w") as f:
                                f.write(cmd)
                            self.log("ARMED %s" % cmd)
                        # A DUP redelivery of the same MQTT packet is not a second command.
                        self.log("%s %s %s" % ("NCMD-DUP" if flags & 0x08 else "NCMD", cmd, topic))
                with up_lock:
                    up.sendall(raw)
        except EOFError:
            why = "client-eof"
        except OSError as e:
            why = self.reason(e)
        finally:
            # One CLOSE line per direction: which side ended a connection, and when, shows a link that
            # stayed open on one side after the broker went away.
            self.log("CLOSE %d c2b %s" % (n, why))
            self.end(client, up)

    def b2c(self, client, up, up_lock, n):
        why = "ended"
        try:
            while True:
                raw, ptype, flags, body = read_packet(up)
                if ptype == 3:
                    topic, qos, pid, payload = parse_publish(flags, body)
                    if "/RESULT/" in topic:
                        cmd = first_uuid(payload)
                        released = cmd is not None and os.path.exists(os.path.join(self.dir, "released", cmd))
                        with self.lock:
                            # every copy is held: Hermod subscribes once per apply port, so one answer
                            # reaches several connections
                            hold = cmd in self.hold and not released
                            first = hold and cmd not in self.held
                            if hold:
                                self.held.add(cmd)
                        if first:
                            with open(os.path.join(self.held_dir, cmd + ".bin"), "wb") as f:
                                f.write(payload)
                            with open(os.path.join(self.held_dir, cmd + ".topic"), "w") as f:
                                f.write(topic)
                        if hold:
                            if qos == 1:
                                with up_lock:
                                    up.sendall(bytes([0x40, 0x02]) + pid.to_bytes(2, "big"))
                            self.log("HOLD %s %s" % (cmd, topic))
                            continue
                        self.log("%s %s %s" % ("RESULT-LATE" if released else "RESULT", cmd, topic))
                client.sendall(raw)
        except EOFError:
            why = "upstream-eof"
        except OSError as e:
            why = self.reason(e)
        finally:
            self.log("CLOSE %d b2c %s" % (n, why))
            self.end(client, up)

    @staticmethod
    def end(client, up):
        # shutdown before close: the other direction's thread is still blocked in recv on these sockets,
        # and close() alone neither wakes it nor sends a FIN while that recv holds the socket. Without the
        # shutdown a client kept a connection whose broker was gone until its own keepalive gave up (up to
        # a minute), and a command sent in that window was lost.
        for s in (client, up):
            try:
                s.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass
            try:
                s.close()
            except OSError:
                pass


def cmd_proxy(a):
    os.makedirs(a.dir, exist_ok=True)
    with open(os.path.join(a.dir, "pid"), "w") as f:
        f.write(str(os.getpid()))
    Proxy(a.upstream, a.dir).serve(a.listen)


# ---------------------------------------------------------------------------------------------- publish
def mqtt_str(s):
    b = s.encode("utf-8")
    return len(b).to_bytes(2, "big") + b


def cmd_publish(a):
    host, port = a.broker.rsplit(":", 1)
    with open(a.file, "rb") as f:
        payload = f.read()
    s = socket.create_connection((host, int(port)), timeout=10)
    var = mqtt_str("MQTT") + bytes([4, 0x02]) + (30).to_bytes(2, "big")
    body = var + mqtt_str("e05-late-%d" % now_ms())
    s.sendall(bytes([0x10]) + encode_len(len(body)) + body)
    _, ptype, _, body = read_packet(s)
    if ptype != 2 or body[1] != 0:
        sys.exit("CONNACK refused: %r" % body)
    pub = mqtt_str(a.topic) + (1).to_bytes(2, "big") + payload
    s.sendall(bytes([0x32]) + encode_len(len(pub)) + pub)
    _, ptype, _, body = read_packet(s)
    if ptype != 4:
        sys.exit("no PUBACK (packet type %d)" % ptype)
    s.sendall(bytes([0xE0, 0x00]))
    s.close()
    print("published %d bytes to %s" % (len(payload), a.topic))


# ---------------------------------------------------------------------------------------------- counts
def cmd_count(a):
    n = 0
    if os.path.exists(a.events):
        with open(a.events, encoding="utf-8") as f:
            for i, line in enumerate(f, 1):
                if i <= a.after:
                    continue
                parts = line.split()
                if len(parts) >= 2 and parts[1] == a.kind and (a.uuid is None or (len(parts) > 2 and parts[2] == a.uuid)):
                    n += 1
    print(n)


def ledger_events(directory):
    out = []
    for root, _, files in os.walk(directory):
        for name in sorted(files):
            if not name.endswith(".jsonl"):
                continue
            with open(os.path.join(root, name), encoding="utf-8") as f:
                for line in f:
                    line = line.strip()
                    if line:
                        obj = json.loads(line)
                        out.append(obj.get("event", obj))
    return out


def ledger_view(events, cmd_id=None):
    sel = [e for e in events if cmd_id is None or e.get("cmdId") == cmd_id]
    return {
        "intents": sum(1 for e in sel if e.get("phase") == "intent"),
        "applied": sum(1 for e in sel if e.get("phase") == "outcome" and e.get("outcome") == "applied"),
        "outcomes": [e.get("phase") + ":" + str(e.get("outcome")) for e in sel],
        "reasons": [e.get("reason") for e in sel if e.get("reason")],
        "subjects": sorted({e.get("subject") for e in sel if e.get("subject")}),
    }


def cmd_ledger(a):
    v = ledger_view(ledger_events(a.dir) if os.path.isdir(a.dir) else [], a.cmd_id)
    print(v[a.field] if a.field else json.dumps(v))


# ---------------------------------------------------------------------------------------------- cases
def sha256_file(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(65536), b""):
            h.update(chunk)
    return h.hexdigest()


def cmd_case(a):
    inputs = {}
    for item in a.input or []:
        name, _, value = item.partition("=")
        inputs[name] = sha256_file(value) if os.path.isfile(value) else value
    rec = {
        "caseId": a.id, "result": a.status, "expected": a.expected, "actual": a.actual,
        "skipReason": a.reason if a.status != "PASS" else None,
        "durationMs": max(0, now_ms() - a.started_ms) if a.started_ms else None,
        "inputs": inputs,
    }
    with open(a.file, "a", encoding="utf-8") as f:
        f.write(json.dumps(rec) + "\n")
    tail = " (%s)" % a.reason if a.status != "PASS" and a.reason else ""
    print("[CASE] %s %s - expected: %s; actual: %s%s" % (a.status, a.id, a.expected, a.actual, tail))


def cmd_summary(a):
    cases = []
    if os.path.exists(a.cases):
        with open(a.cases, encoding="utf-8") as f:
            cases = [json.loads(line) for line in f if line.strip()]
    seen = {c["caseId"] for c in cases}
    with open(a.expected_ids, encoding="utf-8") as f:
        expected = [line.strip() for line in f if line.strip()]
    for cid in expected:
        if cid not in seen:
            rec = {"caseId": cid, "result": "BLOCKED", "expected": "run", "actual": "not run",
                   "skipReason": a.blocked_reason or "the gate stopped before this case", "durationMs": None,
                   "inputs": {}}
            cases.append(rec)
            print("[CASE] BLOCKED %s - %s" % (cid, rec["skipReason"]))
    counts = {}
    for c in cases:
        counts[c["result"]] = counts.get(c["result"], 0) + 1
    ok = all(c["result"] == "PASS" for c in cases) and len(cases) > 0
    os.makedirs(a.out, exist_ok=True)
    with open(os.path.join(a.out, "summary.json"), "w", encoding="utf-8") as f:
        json.dump({"runId": a.run_id, "gate": "run-r2-ncmd-gate.sh", "result": "PASS" if ok else "FAIL",
                   "counts": counts, "cases": cases}, f, indent=2)
        f.write("\n")
    print("[GATE] cases: " + ", ".join("%s=%d" % kv for kv in sorted(counts.items())))
    sys.exit(0 if ok else 1)


# ---------------------------------------------------------------------------------------------- crosscheck
def cmd_crosscheck(a):
    """Per cmdId Hermod sent: Hermod's state (and resolution) must agree with what Heimdall applied."""
    ledger = ledger_events(a.ledger)
    sent = {}
    with open(a.events, encoding="utf-8") as f:
        for line in f:
            p = line.split()
            if len(p) >= 3 and p[1] == "NCMD" and p[2] != "None":
                sent[p[2]] = sent.get(p[2], 0) + 1
    attempts = {}
    with open(a.attempts, encoding="utf-8") as f:
        for line in f:
            line = line.strip()
            if line:
                cmd, state, resolution = (line.split("|") + ["", ""])[:3]
                attempts[cmd] = (state, resolution)
    problems, rows = [], []
    for cmd, n in sorted(sent.items()):
        v = ledger_view(ledger, cmd)
        state, resolution = attempts.get(cmd, ("UNTRACKED", ""))
        rows.append({"cmdId": cmd, "sends": n, "hermod": state, "resolution": resolution or None,
                     "ledgerIntents": v["intents"], "ledgerApplied": v["applied"]})
        if n != 1:
            problems.append("%s sent %d times" % (cmd, n))
        if v["applied"] > 1:
            problems.append("%s applied %d times" % (cmd, v["applied"]))
        want = None
        if state == "APPLIED" or (state == "UNCONFIRMED" and resolution == "APPLIED"):
            want = 1
        elif state == "REFUSED" or (state == "UNCONFIRMED" and resolution == "NOT_APPLIED"):
            want = 0
        if want is not None and v["applied"] != want:
            problems.append("%s Hermod %s/%s but ledger applied %d" % (cmd, state, resolution or "-", v["applied"]))
    foreign = sorted({e.get("cmdId") for e in ledger
                      if e.get("phase") == "outcome" and e.get("outcome") == "applied" and e.get("cmdId") not in sent})
    if foreign:
        problems.append("applied without a Hermod send: %s" % ", ".join(foreign))
    tracked = sum(1 for r in rows if r["hermod"] != "UNTRACKED")
    report = {"sent": len(sent), "tracked": tracked,
              "ledgerApplied": sum(1 for e in ledger if e.get("phase") == "outcome" and e.get("outcome") == "applied"),
              "problems": problems, "rows": rows}
    with open(a.out, "w", encoding="utf-8") as f:
        json.dump(report, f, indent=2)
        f.write("\n")
    print("sent=%d tracked=%d ledgerApplied=%d problems=%d" % (len(sent), tracked, report["ledgerApplied"], len(problems)))
    for p in problems:
        print("  " + p)
    sys.exit(0 if not problems and tracked > 0 else 1)


def main():
    p = argparse.ArgumentParser()
    sub = p.add_subparsers(dest="cmd", required=True)
    s = sub.add_parser("proxy"); s.add_argument("--listen", type=int, required=True)
    s.add_argument("--upstream", required=True); s.add_argument("--dir", required=True); s.set_defaults(fn=cmd_proxy)
    s = sub.add_parser("publish"); s.add_argument("--broker", required=True); s.add_argument("--topic", required=True)
    s.add_argument("--file", required=True); s.set_defaults(fn=cmd_publish)
    s = sub.add_parser("count"); s.add_argument("--events", required=True); s.add_argument("--kind", required=True)
    s.add_argument("--uuid"); s.add_argument("--after", type=int, default=0); s.set_defaults(fn=cmd_count)
    s = sub.add_parser("ledger"); s.add_argument("--dir", required=True); s.add_argument("--cmd-id")
    s.add_argument("--field"); s.set_defaults(fn=cmd_ledger)
    s = sub.add_parser("case"); s.add_argument("--file", required=True); s.add_argument("--id", required=True)
    s.add_argument("--status", required=True, choices=["PASS", "FAIL", "BLOCKED"])
    s.add_argument("--expected", required=True); s.add_argument("--actual", required=True)
    s.add_argument("--reason", default=""); s.add_argument("--started-ms", type=int, default=0)
    s.add_argument("--input", action="append"); s.set_defaults(fn=cmd_case)
    s = sub.add_parser("summary"); s.add_argument("--cases", required=True); s.add_argument("--expected-ids", required=True)
    s.add_argument("--out", required=True); s.add_argument("--run-id", required=True)
    s.add_argument("--blocked-reason", default=""); s.set_defaults(fn=cmd_summary)
    s = sub.add_parser("crosscheck"); s.add_argument("--ledger", required=True); s.add_argument("--events", required=True)
    s.add_argument("--attempts", required=True); s.add_argument("--out", required=True); s.set_defaults(fn=cmd_crosscheck)
    a = p.parse_args()
    a.fn(a)


if __name__ == "__main__":
    main()
