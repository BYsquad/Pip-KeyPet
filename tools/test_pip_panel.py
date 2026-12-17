
import json
from pathlib import Path
import tempfile
import threading
import unittest
from urllib.error import HTTPError
from urllib.request import Request, urlopen

from pip_panel import Battery, Board, Handler, Push, ThreadingHTTPServer, subscription, valid_endpoint


class BatteryTest(unittest.TestCase):
    def test_thresholds_only_notify_once_and_rearm(self):
        battery = Battery()
        for level, charging, event in [
            (21, False, None), (15, False, "battery-low"), (14, False, None), (17, False, None),
            (15, False, None), (20, False, None), (15, False, "battery-low"),
            (100, True, "battery-full"), (99, True, None), (100, True, None),
            (95, False, None), (100, True, "battery-full"),
        ]:
            with self.subTest(level=level, charging=charging):
                self.assertEqual(battery.observe(level, charging), event)

    def test_web_push_endpoint_validation(self):
        self.assertTrue(valid_endpoint("https://web.push.apple.com/random"))
        self.assertTrue(valid_endpoint("https://updates.push.services.mozilla.com/wpush/v2/random"))
        for url in ["https://127.0.0.1/x", "http://fcm.googleapis.com/x",
                    "https://fcm.googleapis.com.attacker.invalid/x", "https://web.push.apple.com:8080/x",
                    "https://example.net@web.push.apple.com/x", "https://web.push.apple.com/x#fragment"]:
            self.assertFalse(valid_endpoint(url), url)
        with self.assertRaises(ValueError):
            subscription({"kind": "web", "value": {"endpoint": "https://fcm.googleapis.com/a", "keys": {"auth": "x"}}})


class ApiTest(unittest.TestCase):
    def test_unplug_notifies_once_after_grace_period(self):
        class Notifications:
            sent = []
            def emit(self, event):
                self.sent.append(event)
        push = Notifications()
        board = Board(None, push, enabled=False)
        board.offline_pending = True
        board.reset_session()
        board.check_offline()
        board.check_offline()
        self.assertEqual(push.sent, ["offline"])

    def test_device_change_with_equal_cursor(self):
        board = Board(None, None, enabled=False)
        board.publish('@C {"first":"A"}')
        old = board.events(0)
        board.reset_session()
        board.publish('@C {"first":"B"}')
        new = board.events(old["cursor"], old["session"])
        self.assertEqual(new["lines"], ['@C {"first":"B"}'])
        with self.assertRaisesRegex(RuntimeError, "сменилось"):
            board.send("bright 90", old["session"])

    def test_gate_static_manifest_and_authenticated_usb_api(self):
        with tempfile.TemporaryDirectory() as directory:
            push = Push(Path(directory) / "subscriptions.sqlite3")
            board = Board(None, push, enabled=False)
            board.publish('@C {"links":[],"feat":[]}')
            board.publish('@S {"bat":72,"ch":0}')
            server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
            server.token = "usb-bridge-test-fixture-key"
            server.board, server.push = board, push
            thread = threading.Thread(target=server.serve_forever)
            thread.start()
            base = f"http://127.0.0.1:{server.server_port}"
            auth = {"Authorization": "Bearer " + server.token}
            try:
                with urlopen(base + "/") as response:
                    self.assertIn(b'src="./astryx/index.js"', response.read())
                with urlopen(base + "/astryx/index.js") as response:
                    self.assertIn(b"javascript", response.headers["Content-Type"].encode())
                    response.read()
                with urlopen(base + "/astryx/shell.js") as response:
                    self.assertIn(b"./astryx/index.js", response.read())
                with urlopen(base + "/manifest.webmanifest") as response:
                    self.assertEqual(json.load(response)["display"], "standalone")
                with self.assertRaises(HTTPError) as error:
                    urlopen(base + "/api/events?after=0")
                self.assertEqual(error.exception.code, 401)
                error.exception.close()
                with urlopen(Request(base + "/api/events?after=0", headers=auth)) as response:
                    snapshot = json.load(response)
                    self.assertTrue(snapshot["connected"])
                    self.assertEqual(snapshot["cursor"], 2)
                    self.assertEqual(len(snapshot["lines"]), 2)
                with urlopen(Request(base + "/api/events?after=2", headers=auth)) as response:
                    self.assertEqual(json.load(response)["lines"], [])
                req = Request(base + "/api/command", b'{"command":"config\\nbright 100"}',
                              headers=auth | {"Content-Type": "application/json"})
                with self.assertRaises(HTTPError) as error:
                    urlopen(req)
                self.assertEqual(error.exception.code, 400)
                error.exception.close()
            finally:
                server.shutdown()
                server.server_close()
                thread.join()


if __name__ == "__main__":
    unittest.main()
