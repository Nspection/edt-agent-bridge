"""Regression tests for bounded startup and shutdown of Windows headless Bridge."""
import argparse
from contextlib import redirect_stdout
import io
import json
import os
from pathlib import Path
import runpy
import subprocess
import tempfile
import threading
import time
import unittest
from unittest.mock import patch

launcher = runpy.run_path(str(Path(__file__).resolve().parents[1] / "bridge-headless.py"))
globals_ = launcher["run"].__globals__
TOKEN = "fixture-token"


class Child:
    pid = 12345

    def __init__(self, hangs):
        self.hangs = hangs
        self.returncode = None
        self.waits = []
        self.killed = False

    def poll(self):
        return self.returncode

    def wait(self, timeout=None):
        self.waits.append(timeout)
        if self.hangs and not self.killed:
            raise subprocess.TimeoutExpired(["fake JVM", TOKEN], timeout)
        self.returncode = 1 if self.killed else 0
        return self.returncode

    def kill(self):
        self.killed = True


class Response:
    headers = {"Mcp-Session-Id": "test-session"}

    def __init__(self, body):
        self.body = body

    def __enter__(self):
        return self

    def __exit__(self, *args):
        pass

    def read(self, size):
        return self.body()


class HeadlessLauncherTest(unittest.TestCase):
    def setUp(self):
        token = patch.dict(os.environ, CODEPILOT_MCP_BEARER_TOKEN=TOKEN)
        token.start()
        self.addCleanup(token.stop)

    def test_external_stop_escalates_once_when_child_hangs(self):
        child, pauses, failure = self.run_child(ready=True, hangs=True)
        self.assertEqual(str(failure), "shutdown_timeout")
        self.assertEqual(pauses, 1)
        self.assertEqual(child.waits[0], 30)
        self.assertTrue(child.killed)

    def test_external_stop_allows_a_graceful_exit(self):
        child, pauses, failure = self.run_child(ready=True, hangs=False)
        self.assertIsNone(failure)
        self.assertEqual(pauses, 1)
        self.assertEqual(child.waits, [30])
        self.assertFalse(child.killed)

    def test_startup_timeout_is_preserved_when_shutdown_also_times_out(self):
        child, pauses, failure = self.run_child(ready=False, hangs=True)
        self.assertEqual(str(failure), "startup_timeout (shutdown_timeout)")
        self.assertNotIn(TOKEN, str(failure))
        self.assertEqual(pauses, 0)
        self.assertTrue(child.killed)

    def test_shutdown_error_does_not_print_untrusted_probe_exception_text(self):
        child, pauses, failure = self.run_child(ready=True, hangs=True, probe_error=OSError(TOKEN))
        self.assertEqual(str(failure), "OSError (shutdown_timeout)")
        self.assertNotIn(TOKEN, str(failure))
        self.assertEqual(pauses, 0)
        self.assertTrue(child.killed)

    def run_child(self, *, ready, hangs, probe_error=None):
        child = Child(hangs)
        pauses = 0
        stop = None

        def spawn(command, **options):
            nonlocal stop
            control, workspace = command
            stop = control / "stop"
            if ready:
                receipt = dict(pid=child.pid, port=48122, workbench=False, workspace=str(workspace))
                (control / "ready").write_text(json.dumps(receipt), encoding="utf-8")
            return child

        def sleep(seconds):
            nonlocal pauses
            pauses += 1
            if pauses > 3:
                raise RuntimeError("external stop was ignored")
            stop.touch()

        def probe(*args):
            if probe_error is not None:
                raise probe_error
            return "fixture"

        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder).resolve()
            args = argparse.Namespace(edt_home=root / "edt", workspace=root / "workspace",
                                      state_root=root / "state", port=48122, timeout=1)
            stdout = io.StringIO()
            with patch.dict(globals_, preflight=lambda *args: None,
                            command=lambda home, workspace, state, port: (state / "control", workspace),
                            probe=probe), patch.object(subprocess, "Popen", spawn), \
                    patch.object(time, "sleep", sleep), \
                    patch.object(time, "monotonic", side_effect=[0, 2] if not ready else None,
                                 return_value=0), redirect_stdout(stdout):
                try:
                    self.assertEqual(launcher["run"](args), 0)
                    failure = None
                except RuntimeError as exc:
                    failure = exc
            if ready and probe_error is None:
                self.assertEqual(json.loads(stdout.getvalue())["version"], "fixture")
        return child, pauses, failure

    def test_readiness_deadline_covers_slow_sse_and_sends_no_late_rpc(self):
        calls = []
        workers = []
        release_response = threading.Event()
        read_started = threading.Event()

        def new_worker(**kwargs):
            thread = threading.Thread(**kwargs)
            workers.append(thread)
            return thread

        def read():
            read_started.set()
            release_response.wait(1.5)
            return b'data: {"jsonrpc":"2.0","id":1,"result":{}}\n\n'

        def open_request(request, **options):
            method = json.loads(request.data)["method"]
            calls.append(method)
            return Response(read if method == "initialize" else lambda: b'{"id":2,"result":{}}')

        http = type("HTTP", (), {"open": staticmethod(open_request)})()
        try:
            with patch.object(launcher["urllib"].request, "build_opener", return_value=http), \
                    patch.dict(globals_, Thread=new_worker):
                started = time.monotonic()
                with self.assertRaisesRegex(RuntimeError, "^startup_timeout$"):
                    launcher["probe"](48122, 12345, started + 0.2)
                self.assertLess(time.monotonic() - started, 1.0)
                self.assertTrue(read_started.is_set())
        finally:
            release_response.set()
            for worker in workers:
                worker.join(timeout=2)
                self.assertFalse(worker.is_alive())
        self.assertEqual(calls, ["initialize"])

    def test_expired_readiness_probe_does_not_open_a_connection(self):
        with patch.object(launcher["urllib"].request, "build_opener") as opener:
            with self.assertRaisesRegex(RuntimeError, "^startup_timeout$"):
                launcher["probe"](48122, 12345, time.monotonic() - 1)
        opener.assert_not_called()

    def test_ready_probe_keeps_the_standard_mcp_sequence_and_session(self):
        calls = []

        def open_request(request, **options):
            payload = json.loads(request.data)
            calls.append((payload["method"], request.get_header("Mcp-session-id")))
            if payload["method"] == "tools/call":
                status = dict(product="EDT Agent Bridge", pid=12345, workbench=False,
                              headless=True, mcp_running=True, version="fixture")
                result = dict(content=[dict(text=json.dumps(status))])
            else:
                result = {}
            return Response(lambda: json.dumps(dict(id=payload.get("id"), result=result)).encode())

        http = type("HTTP", (), {"open": staticmethod(open_request)})()
        with patch.object(launcher["urllib"].request, "build_opener", return_value=http):
            self.assertEqual(launcher["probe"](48122, 12345, time.monotonic() + 2), "fixture")
        self.assertEqual(calls, [("initialize", None), ("notifications/initialized", "test-session"),
                                 ("tools/call", "test-session")])


if __name__ == "__main__":
    unittest.main()
