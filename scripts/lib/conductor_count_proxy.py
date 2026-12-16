"""Counting HTTP proxy between Hermod's authoring API and the Conductor server (outbound-emit gate, H2-03).

Usage: python conductor_count_proxy.py <listen-port> <upstream-base-url> <log-file> [<pid-file>]

Every request is forwarded unchanged to the upstream server, and one JSON line is appended to the log file per
request: method, path, response status, and for a re-run request (POST .../workflow/{id}/rerun) the request body.
The gate counts rerunWorkflow requests and getWorkflow reads from this log on its own, so the count does not
depend on Hermod's logging, and it reads the executionInstanceId that was actually sent to the engine.
"""
import http.client
import json
import os
import re
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlsplit

RERUN = re.compile(r"/workflow/([^/?]+)/rerun(?:\?|$)")
GET_WORKFLOW = re.compile(r"/workflow/([^/?]+)(?:\?|$)")
HOP_HEADERS = {"connection", "keep-alive", "proxy-connection", "transfer-encoding", "te", "trailer", "upgrade", "host"}


def classify(method, path):
    m = RERUN.search(path)
    if method == "POST" and m:
        return "rerunWorkflow", m.group(1)
    m = GET_WORKFLOW.search(path)
    if method == "GET" and m and m.group(1) not in ("search", "running", "search-v2"):
        return "getWorkflow", m.group(1)
    return "other", None


def main():
    port, upstream, log_path = int(sys.argv[1]), sys.argv[2].rstrip("/"), sys.argv[3]
    up = urlsplit(upstream)
    base_path = up.path.rstrip("/")
    lock = threading.Lock()

    class Handler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, *args):
            pass

        def _body(self):
            if self.headers.get("Transfer-Encoding", "").lower() == "chunked":
                chunks = []
                while True:
                    size = int(self.rfile.readline().split(b";")[0].strip() or b"0", 16)
                    if size == 0:
                        self.rfile.readline()
                        break
                    chunks.append(self.rfile.read(size))
                    self.rfile.readline()
                return b"".join(chunks)
            n = int(self.headers.get("Content-Length") or 0)
            return self.rfile.read(n) if n else b""

        def _forward(self):
            body = self._body()
            # The client is configured with the proxy's base URL; requests arrive under the same base path.
            path = self.path
            headers = {k: v for k, v in self.headers.items() if k.lower() not in HOP_HEADERS}
            if body:
                headers["Content-Length"] = str(len(body))
            conn = http.client.HTTPConnection(up.hostname, up.port or 80, timeout=60)
            try:
                conn.request(self.command, path, body=body or None, headers=headers)
                resp = conn.getresponse()
                data = resp.read()
                status = resp.status
                rheaders = [(k, v) for k, v in resp.getheaders() if k.lower() not in HOP_HEADERS and k.lower() != "content-length"]
            except Exception as e:  # upstream down: answer 502 and record it
                status, data, rheaders = 502, str(e).encode(), [("Content-Type", "text/plain")]
            finally:
                conn.close()
            kind, wf = classify(self.command, path[len(base_path):] if path.startswith(base_path) else path)
            rec = {"at": int(time.time() * 1000), "method": self.command, "path": path, "kind": kind,
                   "workflowId": wf, "status": status}
            if kind == "rerunWorkflow":
                try:
                    rec["body"] = json.loads(body.decode("utf-8")) if body else None
                except ValueError:
                    rec["body"] = None
            with lock, open(log_path, "a", encoding="utf-8") as f:
                f.write(json.dumps(rec, sort_keys=True) + "\n")
            self.send_response(status)
            for k, v in rheaders:
                self.send_header(k, v)
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)

        do_GET = do_POST = do_PUT = do_DELETE = do_PATCH = _forward

    ThreadingHTTPServer.daemon_threads = True
    server = ThreadingHTTPServer(("127.0.0.1", port), Handler)
    if len(sys.argv) > 4:  # the process id as the OS sees it, so the gate can stop it on Windows too
        with open(sys.argv[4], "w", encoding="utf-8") as f:
            f.write(str(os.getpid()))
    print(f"conductor count proxy on :{port} -> {upstream}", flush=True)
    server.serve_forever()


if __name__ == "__main__":
    main()
