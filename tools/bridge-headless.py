# SPDX-License-Identifier: AGPL-3.0-only
"""Start the installed EDT Agent Bridge without opening a Workbench."""
import argparse
import json
import os
from pathlib import Path
import shutil
import socket
import subprocess
import sys
import tempfile
import time
import urllib.request


def command(home, workspace, state, port):
    ini = (home / "1cedt.ini").read_text(encoding="utf-8-sig").splitlines()
    launcher = home / ini[ini.index("-startup") + 1]
    if not launcher.is_file():
        raise RuntimeError("EDT launcher not found")
    java_home = os.environ.get("JAVA_HOME")
    java = str(Path(java_home) / "bin/java.exe") if java_home else shutil.which("java")
    if not java:
        raise RuntimeError("Set JAVA_HOME to the JDK used by EDT")
    vm = [arg for arg in ini[ini.index("-vmargs") + 1:] if arg.startswith((
        "--add-opens=", "--add-modules=", "--add-exports=", "-Dosgi.requiredJavaVersion=",
        "-Dorg.osgi.framework.bundle.parent=", "-Dosgi.module.lock.timeout=",
        "-De1c.wiring.managedInitialization=", "-Dlog4j", "-Xmx"))]
    config = state / "configuration"
    descriptor = Path("org.eclipse.equinox.simpleconfigurator/bundles.info")
    (config / descriptor.parent).mkdir(parents=True)
    for name in ("config.ini", descriptor):
        shutil.copyfile(home / "configuration" / name, config / name)
    return [java, *vm, "-Doomph.setup.skip=true", "-Djava.awt.headless=true",
            "-Duser.home=" + str(state / "home"), "-Djava.io.tmpdir=" + str(state / "temp"),
            "-Dcodepilot.instance.registryDir=" + str(state / "instances"),
            "-Dosgi.configuration.cascaded=false", "-Declipse.p2.data.area=" + (state / "p2").as_uri(),
            "-jar", str(launcher), "-install", str(home), "-nosplash",
            "-configuration", str(state / "configuration"), "-data", str(workspace),
            "-application", "com.codepilot1c.core.headless",
            "--workspace", str(workspace), "--configuration-dir", str(config),
            "--port", str(port), "--control-dir", str(state / "control")]


def probe(port, pid, deadline):
    headers = {"Authorization": "Bearer " + os.environ["CODEPILOT_MCP_BEARER_TOKEN"].strip(),
               "Content-Type": "application/json", "Accept": "application/json, text/event-stream"}
    # Never forward the bearer to a proxy or follow a redirect.
    http = urllib.request.build_opener(urllib.request.ProxyHandler({}), NoRedirect())

    def rpc(seq, method, params):
        message = dict(jsonrpc="2.0", method=method, params=params)
        if seq is not None:
            message["id"] = seq
        payload = json.dumps(message).encode()
        req = urllib.request.Request(f"http://127.0.0.1:{port}/mcp", payload, headers)
        with http.open(req, timeout=max(0.1, deadline - time.monotonic())) as response:
            if response.headers.get("Mcp-Session-Id"):
                headers["Mcp-Session-Id"] = response.headers["Mcp-Session-Id"]
            if seq is None:
                return
            raw = response.read(1024 * 1024).decode()
            obj = json.loads(raw) if raw.lstrip().startswith("{") else next(
                json.loads(line[5:]) for line in raw.splitlines() if line.startswith("data:"))
            if obj.get("id") != seq or "result" not in obj:
                raise RuntimeError("MCP request failed")
            return obj["result"]

    rpc(1, "initialize", {"protocolVersion": "2025-03-26", "capabilities": {},
                          "clientInfo": {"name": "bridge-headless", "version": "1"}})
    rpc(None, "notifications/initialized", {})
    result = rpc(2, "tools/call", {"name": "edt.status", "arguments": {}})
    status = json.loads(result["content"][0]["text"])
    if (result.get("isError") or status.get("product") != "EDT Agent Bridge"
            or status.get("pid") != pid or status.get("workbench") is not False
            or status.get("headless") is not True or status.get("mcp_running") is not True):
        raise RuntimeError("Unexpected edt.status identity")
    return status["version"]


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *args):
        return None


def failure(control, pid, fallback):
    file = control / "error"
    if file.exists():
        receipt = json.loads(file.read_text(encoding="utf8"))
        reason = receipt.get("reason")
        if receipt.get("pid") == pid and isinstance(reason, str) and reason.replace("_", "").isalnum():
            return reason
    return fallback


def preflight(workspace, port):
    # Eclipse may load workspace plug-ins before IApplication.start(). Avoid opening
    # an already locked workspace in that interval. Equinox still owns the final lock.
    if os.name == "nt":
        import msvcrt

        lock = workspace / ".metadata" / ".lock"
        try:
            with lock.open("r+b") as stream:
                msvcrt.locking(stream.fileno(), msvcrt.LK_NBLCK, 1)
                msvcrt.locking(stream.fileno(), msvcrt.LK_UNLCK, 1)
        except FileNotFoundError:
            pass
        except OSError as exc:
            raise RuntimeError("workspace_busy") from exc
    try:
        with socket.socket() as sock:
            sock.bind(("127.0.0.1", port))
    except OSError as exc:
        raise RuntimeError("port_unavailable") from exc


def run(args):
    home, workspace = args.edt_home.resolve(), args.workspace.resolve()
    token = os.environ.get("CODEPILOT_MCP_BEARER_TOKEN", "").strip()
    if not token or not token.isascii() or not token.isprintable() or " " in token:
        raise RuntimeError("Set CODEPILOT_MCP_BEARER_TOKEN in the environment")
    if not 1 <= args.port <= 65535 or not 1 <= args.timeout <= 3600:
        raise RuntimeError("Invalid port or timeout")
    if home == workspace or workspace in home.parents or home in workspace.parents:
        raise RuntimeError("Workspace and EDT installation must be separate")
    root = args.state_root.resolve()
    if root == workspace or workspace in root.parents or root == home or home in root.parents:
        raise RuntimeError("Choose a state root outside the workspace and EDT installation")
    preflight(workspace, args.port)
    root.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="bridge-", dir=root, ignore_cleanup_errors=True) as tmp:
        state = Path(tmp)
        env = os.environ.copy()
        for key in ("home", "temp", "control", "roaming", "local"):
            (state / key).mkdir()
        for key in ("JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS", "JDK_JAVA_OPTIONS"):
            env.pop(key, None)
        env.update(APPDATA=str(state / "roaming"), LOCALAPPDATA=str(state / "local"),
                   TEMP=str(state / "temp"), TMP=str(state / "temp"))
        control = state / "control"
        deadline = time.monotonic() + args.timeout
        proc = subprocess.Popen(command(home, workspace, state, args.port), cwd=home, env=env,
                                stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL,
                                stderr=subprocess.DEVNULL,
                                creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
        try:
            while not (control / "ready").exists():
                if proc.poll() is not None:
                    raise RuntimeError(failure(control, proc.pid, "application_start_failed"))
                if time.monotonic() >= deadline:
                    raise RuntimeError("startup_timeout")
                time.sleep(0.1)
            ready = json.loads((control / "ready").read_text(encoding="utf8"))
            if (ready["pid"] != proc.pid or ready["port"] != args.port or ready["workbench"] is not False
                    or Path(ready["workspace"]).resolve() != workspace or proc.poll() is not None):
                raise RuntimeError("unexpected_instance")
            version = probe(args.port, proc.pid, deadline)
            if time.monotonic() > deadline or proc.poll() is not None:
                raise RuntimeError("startup_timeout")
            print(json.dumps(dict(ready, version=version, stop=str(control / "stop"))), flush=True)
            while proc.poll() is None:
                time.sleep(0.2)
        except KeyboardInterrupt:
            pass
        finally:
            if proc.poll() is None:
                (control / "stop").touch()
                try:
                    proc.wait(timeout=30)
                except subprocess.TimeoutExpired:
                    proc.kill()
                    proc.wait()
                    raise RuntimeError("shutdown_timeout")
        if proc.returncode:
            raise RuntimeError(failure(control, proc.pid, "application_exit_failed"))
        return proc.returncode


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--edt-home", required=True, type=Path)
    parser.add_argument("--workspace", required=True, type=Path)
    parser.add_argument("--port", required=True, type=int)
    parser.add_argument("--state-root", type=Path, default=Path(tempfile.gettempdir()))
    parser.add_argument("--timeout", type=int, default=120)
    try:
        sys.exit(run(parser.parse_args()))
    except RuntimeError as exc:
        sys.exit("Bridge: " + str(exc))
    except Exception as exc:
        sys.exit("Bridge startup failed (" + type(exc).__name__ + ")")
