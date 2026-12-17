"""Self-test of the E05 relay (scripts/lib/e05.py proxy). Standard library only.

Run: python3 scripts/lib/test_e05_relay.py
"""
import os
import socket
import subprocess
import sys
import tempfile
import time
import unittest

E05 = os.path.join(os.path.dirname(os.path.abspath(__file__)), "e05.py")


class RelayCloseTest(unittest.TestCase):
    def test_client_sees_the_upstream_go_away(self):
        # A broker that goes away must end the client's connection at once, as a direct connection would.
        # Before the relay shut both sockets down, close() alone left the client side open on Linux while
        # the other direction's thread was blocked in recv, and the client kept a dead link until its own
        # keepalive gave up.
        up = socket.socket()
        up.bind(("127.0.0.1", 0))
        up.listen(1)
        probe = socket.socket()
        probe.bind(("127.0.0.1", 0))
        port = probe.getsockname()[1]
        probe.close()
        work = tempfile.mkdtemp()
        proxy = subprocess.Popen([sys.executable, E05, "proxy", "--listen", str(port),
                                  "--upstream", "127.0.0.1:%d" % up.getsockname()[1], "--dir", work])
        try:
            client = None
            for _ in range(100):
                try:
                    client = socket.create_connection(("127.0.0.1", port), timeout=1)
                    break
                except OSError:
                    time.sleep(0.1)
            self.assertIsNotNone(client, "relay did not listen")
            broker, _ = up.accept()
            time.sleep(0.5)
            started = time.time()
            broker.close()
            client.settimeout(10)
            try:
                ended = client.recv(1) == b""
            except socket.timeout:
                self.fail("the client connection stayed open 10 s after the upstream closed")
            except OSError:
                ended = True
            self.assertTrue(ended, "the client was sent data instead of an end of stream")
            self.assertLess(time.time() - started, 5.0)
        finally:
            proxy.terminate()
            proxy.wait()


if __name__ == "__main__":
    unittest.main()
