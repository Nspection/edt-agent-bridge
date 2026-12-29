# SPDX-License-Identifier: AGPL-3.0-only
"""Private stdio worker, no server/manager and no arbitrary BSL or wire commands."""
import ctypes
from datetime import datetime, timezone
from ctypes import wintypes
import hashlib
import json
import os
from pathlib import Path
import re
import sys
import time
import uuid

sys.dont_write_bytecode = True
sys.path.insert(0, str(Path(__file__).parent / "vendor"))
sys.path.insert(0, str(Path(__file__).parent))
from window_ui import WindowEngine, ACTIONS as WINDOW_ACTIONS, TABLE_VIEWPORT_ACTIONS
from dialogs import DialogEngine
from tables import TableEngine
from controls import ControlEngine, ACTIONS as CONTROL_ACTIONS, potential_actions
MAX_LINE = 128 * 1024
MAX_WIRE = 4 * 1024 * 1024
DEFAULT_OPERATION_SECONDS = 60
CHILD = b"\xe1" + b"\x81" * 7
COLLECTION = b"\xe0\x4b\x55"

class ConditionPending(ValueError):
    pass


class ReadNotReady(Exception):
    """A complete negative reply to an observational command; no transport loss."""
    pass


class Rejected(ValueError):
    pass


class ElementSnapshotRequired(Rejected):
    pass


class FormTraversalLimit(Rejected):
    pass


def port_owner(port):
    """TCP_TABLE_OWNER_PID_LISTENER, IPv4 loopback only; never accept another PID."""
    size = wintypes.ULONG(0)
    api = ctypes.WinDLL("iphlpapi").GetExtendedTcpTable
    api(None, ctypes.byref(size), False, 2, 3, 0)
    if size.value > 8 * 1024 * 1024:
        raise Rejected("TCP ownership table exceeds limit")
    buffer = ctypes.create_string_buffer(size.value)
    if api(buffer, ctypes.byref(size), False, 2, 3, 0):
        raise Rejected("TCP ownership unavailable")
    data = buffer.raw
    import struct
    count = struct.unpack_from("<I", data)[0]
    matches = set()
    for i in range(count):
        state, address, local_port, remote, remote_port, pid = struct.unpack_from("<6I", data, 4 + i * 24)
        actual_port = int.from_bytes(local_port.to_bytes(4, "little")[:2], "big")
        if state == 2 and actual_port == port:
            if address not in (0, int.from_bytes(b"\x7f\x00\x00\x01", "little")):
                raise Rejected("TestClient listener is unavailable on loopback")
            matches.add(pid)
    if len(matches) != 1:
        raise Rejected("TestClient listener ownership is unavailable or ambiguous")
    return next(iter(matches))


def windows_extended_path(path):
    prefix = "\\\\?\\"
    if path.startswith(prefix):
        return path
    if path.startswith("\\\\"):
        return prefix + "UNC\\" + path[2:]
    return prefix + path


class BoundedSocket:
    def __init__(self, socket):
        self.socket = socket
        self.received = 0
        self.completed_sends = 0
    def sendall(self, *args, **kwargs):
        self.socket.sendall(*args, **kwargs)
        self.completed_sends += 1
    def recv(self, size):
        data = self.socket.recv(min(size, 65536))
        self.received += len(data)
        if self.received > MAX_WIRE:
            self.socket.close()
            raise OSError("TestClient response exceeds limit")
        return data
    def __getattr__(self, name):
        return getattr(self.socket, name)


class Worker:
    def __init__(self):
        self.client = None
        self.port = None
        self.pid = None
        self.snapshots = {}
        self.dispatched = False
        self.broken = False
        self.mutations_blocked = False

    def identity(self):
        if self.broken or self.client is None:
            raise Rejected("Client disconnected; do not replay an unknown action")
        if port_owner(self.port) != self.pid:
            self.broken = True
            self.client.close()
            raise Rejected("Listening process changed")
        self.client.s.received = 0

    def connect(self, request):
        if self.client is not None:
            raise Rejected("Worker already connected")
        port, pid = request["port"], request["pid"]
        if type(port) is not int or not 1024 <= port <= 65535 or type(pid) is not int or pid <= 0:
            raise Rejected("Invalid owned client")
        if port_owner(port) != pid:
            raise Rejected("Port belongs to another process")
        import tc1c
        import guids
        self.wire, self.guids = tc1c, guids
        self.port, self.pid = port, pid
        self.process_started_at = request.get("process_started_at")
        client = tc1c.TestClient("127.0.0.1", port)
        client.platform_version = request["platform_version"]
        budget = request.get("startup_timeout_ms", 20000)
        if type(budget) is not int or not 1 <= budget <= 180000:
            raise Rejected("Invalid handshake observation budget")
        client.CONNECT_TIMEOUT = min(5, budget / 1000)
        client.RECV_TIMEOUT = budget / 1000
        client._io_deadline = time.monotonic() + budget / 1000
        original = tc1c.socket.create_connection
        tc1c.socket.create_connection = lambda *a, **kw: BoundedSocket(original(*a, **kw))
        try:
            client.connect(retries=1)
            client.attach()
            client._io_deadline = None
        except Exception:
            client.close()
            raise
        finally:
            tc1c.socket.create_connection = original
        self.client = client
        self.broken = False
        self.identity()
        return {"success": True, "transport": "testclient", "platform_version": client.platform_version}

    def send(self, guid, key=None, kind="read", middle=b"", handle=None, pad=None, ui_effect=False):
        before = self.dispatched
        if ui_effect or kind not in {"read", "read818"}:
            self.dispatched = True  # conservative until the wire proves no frame was sent
        self.rpc_count = getattr(self, "rpc_count", 0) + 1
        started = time.monotonic()
        self.last_rpc = {"kind": kind, "phase": "awaiting_reply", "started": started, "method": next((name for name,value in (vars(self.guids) if getattr(self,"guids",None) is not None else {}).items() if name.isupper() and value==guid), "unknown")}
        previous_deadline = getattr(self.client, "_io_deadline", None)
        probe = getattr(self, "first_rpc_timeout_s", None)
        capped = bool(probe and self.rpc_count == 1 and not self.dispatched and kind in {"read", "read818"}
                      and guid == getattr(self.guids, "GET_ACTIVE_WINDOW", None))
        deadline = previous_deadline
        source = "operation_deadline"
        if capped:
            base_deadline = previous_deadline if previous_deadline is not None else self.deadline
            deadline = min(started + probe, base_deadline)
            if started + probe < base_deadline:
                source = "first_rpc_timeout"
            self.client._io_deadline = deadline
            self.last_rpc["first_reply_timeout_s"] = probe
        if deadline is not None:
            self.last_rpc["budget_ms"] = max(0, int((deadline-started)*1000))
            self.last_rpc["budget_source"] = source
        socket = getattr(self.client, "s", None)
        before_received = getattr(socket, "received", None)
        before_sent = getattr(socket, "completed_sends", None)
        try:
            result = self.client.send_cmd(guid, key, kind=kind, middle=middle, handle=handle, pad=pad)
        except Exception as error:
            if isinstance(error, getattr(self.wire, "CommandNotSentTimeout", ())):
                self.dispatched = before
                self.last_rpc["phase"] = "not_sent"
            elif isinstance(error, getattr(self.wire, "OperationError", ())):
                self.last_rpc["phase"] = "reply_rejected"
            else:
                self.last_rpc["phase"] = "incomplete_exchange"
            raise
        finally:
            after_sent = getattr(socket, "completed_sends", None)
            if type(before_sent) is int and type(after_sent) is int:
                self.last_rpc["socket_send_completed"] = after_sent > before_sent
            after_received = getattr(socket, "received", None)
            if type(before_received) is int and type(after_received) is int and after_received >= before_received:
                self.last_rpc["bytes_received"] = after_received-before_received
            if capped:
                self.client._io_deadline = previous_deadline
        self.last_rpc["phase"] = "reply_complete"
        if not result.get("ok"):
            raise (ReadNotReady("TestClient read is not ready") if kind in {"read", "read818"} else Rejected("TestClient did not confirm operation"))
        return result["raw"]

    def diagnostics(self, started, failure_kind):
        client = self.client
        rpc = getattr(self, "last_rpc", {})
        socket = getattr(client, "s", None)
        # Metadata only: never include frame bytes, GUID payloads, field values or titles.
        return {"failure_kind": failure_kind, "worker_pid": __import__("os").getpid(),
                "owned_client_pid": self.pid, "port": self.port,
                "worker_alive": True, "socket_open": socket is not None,
                "elapsed_ms": max(0, int((time.monotonic()-started)*1000)),
                "operation_timeout_s": self.operation_timeout_s,
                "first_rpc_timeout_s": getattr(self,"first_rpc_timeout_s",None),
                "sampled_before_transport_close": True,
                "receive_timeout_s": getattr(client, "RECV_TIMEOUT", None),
                "rpc_count": getattr(self, "rpc_count", 0),
                "last_rpc_kind": rpc.get("kind"), "last_rpc_phase": rpc.get("phase"), "last_rpc_method": rpc.get("method"),
                "last_rpc_budget_ms": rpc.get("budget_ms"),
                "last_rpc_budget_source": rpc.get("budget_source"),
                "last_rpc_socket_send_completed": rpc.get("socket_send_completed"),
                "last_rpc_bytes_received": rpc.get("bytes_received"),
                "last_rpc_elapsed_ms": max(0, int((time.monotonic()-rpc.get("started",time.monotonic()))*1000)),
                "bytes_received": getattr(socket, "received", None),
                "buffered_bytes": len(client._buf) if socket is not None and hasattr(client, "_buf") else None,
                "pending_replies": getattr(client, "_pending", None) if socket is not None else None}

    def collection(self, guid, parent=None, middle=CHILD):
        return self.wire.decode_collection(self.send(guid, parent, middle=middle), parent)

    def form(self):
        windows = self.collection(self.guids.GET_ACTIVE_WINDOW, middle=COLLECTION)
        if len(windows) > 1:
            raise Rejected("Ambiguous active TestClient window")
        window = windows[0] if windows else {"key": None}
        forms = ([item for item in self.collection(self.guids.GET_CHILD_OBJECTS, window["key"])
                 if item["class"] == "ManagedForm"] if windows else [])
        if len(forms) > 1:
            raise Rejected("Ambiguous active managed form")
        form = forms[0] if forms else None
        public = {"id": hashlib.sha256((window["key"] or "application").encode()).hexdigest()[:20],
                  "title": (form or {}).get("title") or window.get("title") or "",
                  "form_name": (form or {}).get("form_name"), "url": window.get("url")}
        return window, form, public

    def elements(self, form):
        return self.walk_elements(form, 200, 100, tables_only=False)

    def table_items(self, form):
        return self.walk_elements(form, 1024, 256, tables_only=True)

    def walk_elements(self, form, max_items, max_containers, *, tables_only):
        if not form:
            return []
        pending = [(form["key"], 0)]
        found, visited = [], set()
        count = 0
        while pending:
            parent, depth = pending.pop(0)
            if parent in visited:
                raise Rejected("Cyclic UI tree")
            visited.add(parent)
            if len(visited) > max_containers or depth > 10:
                limit = f"{max_containers} containers" if len(visited) > max_containers else "10 levels"
                raise FormTraversalLimit(f"UI tree exceeds {limit}; inspect the window or use exact element_paths")
            for item in self.collection(self.guids.GET_CHILD_OBJECTS, parent):
                count += 1
                if count > max_items:
                    next_step = "use a narrower form" if tables_only else "inspect the window or use exact element_paths"
                    raise FormTraversalLimit(f"UI tree exceeds {max_items} elements; {next_step}")
                if not tables_only or item["class"] == "Table":
                    found.append(dict(item, parent=parent))
                if item["class"] in {"Group", "ManagedForm"}:
                    pending.append((item["key"], depth + 1))
        return found

    def scoped_paths(self, form, paths):
        """Resolve exact child names along the given paths, with no scan of other branches."""
        if not isinstance(paths, list) or not 1 <= len(paths) <= 16 or any(
                not isinstance(path, list) or not 1 <= len(path) <= 10 or any(
                    not isinstance(name, str) or not name.strip() or len(name) > 128
                    for name in path) for path in paths):
            raise Rejected("element_paths must contain 1..16 paths of 1..10 exact element names")
        if len({path[-1] for path in paths}) != len(paths):
            raise Rejected("element_paths require distinct terminal names")
        if not form:
            raise ConditionPending("Managed form is not present yet")
        resolved, children = {}, {}
        inspected = 0
        for path in paths:
            chain, parent, visited = [], form["key"], {form["key"]}
            for index, name in enumerate(path):
                if parent not in children:
                    if len(children) >= 64:
                        raise Rejected("Exact element lookup exceeds 64 parent collections")
                    siblings = self.collection(self.guids.GET_CHILD_OBJECTS, parent)
                    inspected += len(siblings)
                    if inspected > 2048:
                        raise Rejected("Exact element lookup exceeds 2048 sibling descriptors")
                    children[parent] = siblings
                item = dict(self.one(children[parent], name), parent=parent)
                key = item["key"]
                if key in visited or not item.get("handle") or not key.startswith(form["key"] + "."):
                    raise Rejected("Exact element has no unique live identity on the active form")
                if index < len(path) - 1 and item["class"] not in {"Group", "ManagedForm"}:
                    raise Rejected("Exact element path may descend only through form groups")
                chain.append(item)
                visited.add(key)
                parent = key
            resolved[path[-1]] = (path, chain)
        return resolved

    @staticmethod
    def path_identity(chain):
        return [(item["key"], item["handle"], item["class"], item.get("type")) for item in chain]

    @staticmethod
    def scoped_control_actions(item):
        if item["class"] == "Table":
            return ["table_read"]
        if item["class"] == "Group" and item.get("type") == "Page":
            return ["tab"]
        if item["class"] == "Button":
            return ["command"]
        if item["class"] == "EditField" and item.get("type") == "InputField":
            return ["input"]
        return []

    def scoped_action(self, request, snapshot, form, public, signature):
        if (not form or not public.get("form_name") or request.get("expected_form") != public["form_name"]
                or snapshot["window"].get("form_name") != public["form_name"]):
            raise Rejected("An exact source form name is required for a scoped action")
        target = request.get("table") if request["action"] == "table_read" else request.get("element")
        selection = snapshot["scoped_paths"].get(target)
        if not selection:
            raise Rejected("Element was not observed in the exact path scope")
        path, prior = selection
        _, chain = self.scoped_paths(form, [path])[path[-1]]
        item = chain[-1]
        if request["action"] not in self.scoped_control_actions(item) or self.path_identity(chain) != self.path_identity(prior):
            raise Rejected("Exact element path, type or live identity changed since observation")
        engine = ControlEngine(self, Rejected)
        engine.require_available(item, editable=request["action"] == "input")
        window, current, active = self.form()
        if (window["key"], (current or {}).get("handle"), active["title"], active["form_name"]) != (
                *signature, public["form_name"]):
            raise Rejected("Active form changed during exact element resolution")
        # Page changes can leave the same form handle and title. No further read follows this guard.
        if not engine.on_active_page(item, {ancestor["key"]: ancestor for ancestor in chain}):
            raise Rejected("Control belongs to an inactive page; activate its page first")
        # Tab selection needs the Pages owner and any outer pages for verification.
        return chain if request["action"] == "tab" else [item]

    def scoped_table_guard(self, selection, signature):
        path, prior = selection

        def verify():
            window, form, public = self.form()
            if (window["key"], (form or {}).get("handle"), public["title"], public["form_name"]) != signature:
                raise Rejected("Active form changed during table operation")
            _, chain = self.scoped_paths(form, [path])[path[-1]]
            if self.path_identity(chain) != self.path_identity(prior):
                raise Rejected("Exact table path or live identity changed during table operation")
            engine = ControlEngine(self, Rejected)
            if not engine.on_active_page(chain[-1], {item["key"]: item for item in chain}):
                raise Rejected("Table belongs to an inactive page; activate its page first")

        return verify

    def table_commands(self, elements):
        """Table command panels are derived objects, outside the ordinary children."""
        engine = ControlEngine(self, Rejected)
        commands = []
        by_key = {item["key"]: item for item in elements}
        selected_pages = {}
        inspected = 0
        for table in elements:
            if (table["class"] != "Table" or not table.get("handle")
                    or engine.flag(self.guids.CURRENT_VISIBLE, table) is not True):
                continue
            try:
                if not engine.on_active_page(table, by_key, selected_pages):
                    continue
            except Rejected:
                # Without a verified active page its commands cannot be addressed safely.
                continue
            panels = engine.objects(self.guids.GET_COMMAND_BAR, table)
            panel_key = table["key"] + ".CommandPanel"
            if (len(panels) != 1 or panels[0].get("key") != panel_key
                    or panels[0].get("class") != "CommandPanel" or not panels[0].get("handle")):
                continue
            panel = panels[0]
            table_enabled = engine.flag(self.guids.CURRENT_ENABLE, table)
            pending = [(panel_key, (), table_enabled)]
            visited = set()
            while pending:
                parent, ancestors, enabled = pending.pop()
                if parent in visited or len(visited) >= 100 or len(ancestors) > 10:
                    raise FormTraversalLimit("Table command tree is cyclic or exceeds traversal limits")
                visited.add(parent)
                children = self.collection(self.guids.GET_CHILD_OBJECTS, parent)
                inspected += len(children)
                if inspected > 2048:
                    raise FormTraversalLimit("Table panels exceed 2048 child descriptors")
                for item in children:
                    name, kind = item.get("name"), item["class"]
                    if (not name or not item.get("handle") or kind not in {"Group", "Button"}
                            or item["key"] != f"{parent}.{kind}[{name}]"):
                        continue
                    if kind == "Group" and item.get("type") not in {"Popup", "ButtonGroup"}:
                        continue
                    visible = engine.flag(self.guids.CURRENT_VISIBLE, item)
                    own = engine.flag(self.guids.CURRENT_ENABLE, item)
                    available = (False if enabled is False or own is False
                                 else True if enabled is True and own is True else None)
                    if kind == "Group":
                        if visible is True:
                            chain = ancestors + ((item["key"], item["handle"], item["type"], name),)
                            pending.append((item["key"], chain, available))
                        continue
                    if len(commands) >= 200:
                        raise FormTraversalLimit("Table panels exceed 200 commands; no partial command snapshot is available")
                    commands.append(dict(item, table=table.get("name"), popup_scope=ancestors, own_enabled=own,
                        table_command_scope=(table["key"], table["handle"], panel_key, panel["handle"]),
                        visible=visible, enabled=available))
        return commands

    @staticmethod
    def command_identity(item):
        return tuple(item.get(key) for key in ("key", "handle", "table_command_scope", "popup_scope"))

    def command_scope(self, form):
        elements = self.elements(form)
        return elements, elements + self.table_commands(elements)

    def guard_table_command_context(self, signature, elements, commands, error_type):
        self.identity()
        window, form, public = self.form()
        active = (window["key"], (form or {}).get("handle"), public["title"], public.get("form_name"))
        if active != signature:
            raise error_type("Active form changed during table command resolution")
        by_key = {item["key"]: item for item in elements}
        selected_pages = {}
        engine = ControlEngine(self, Rejected)
        for command in commands:
            table_key, table_handle, _, _ = command["table_command_scope"]
            table = by_key.get(table_key)
            if (not table or table.get("handle") != table_handle
                    or not engine.on_active_page(table, by_key, selected_pages)):
                raise error_type("Table command is no longer on the active page")

    def public_element(self, item, scoped=False):
        result = {key: item.get(key) for key in ("name", "title", "class", "type")}
        if scoped:
            result["potential_actions"] = self.scoped_control_actions(item)
        elif "table_command_scope" in item:
            if item.get("popup_scope"):
                result["command_groups"] = [{"type": g[2], "name": g[3]} for g in item["popup_scope"]]
                result["own_enabled"] = item["own_enabled"]
            result.update(table=item["table"], visible=item["visible"], enabled=item["enabled"],
                          potential_actions=["command"] if item["visible"] is True and item["enabled"] is True else [])
        else:
            result["potential_actions"] = potential_actions(item)
        return result

    @staticmethod
    def one(elements, name, expected=None):
        matches = [item for item in elements if item.get("name") == name]
        if not matches:
            raise ConditionPending("Element is not present yet: " + str(name))
        if len(matches) != 1 or (expected and matches[0]["class"] not in expected):
            raise Rejected("Element is absent, ambiguous or unsupported: " + name)
        return matches[0]

    def value(self, item):
        if item.get("type") == "CalendarField":
            raise Rejected("Calendar has no supported scalar getter; verify the date through a bound scalar field in expect")
        displayed = item.get("type") == "CheckBoxField"
        raw = self.send(self.guids.GET_DISPLAYED_TEXT if displayed else self.guids.GET_PROPERTY,
                        item["key"], middle=b"\xe1" if displayed else COLLECTION, handle=item["handle"])
        text = self.wire.decode_field_text(raw, property_value=not displayed)
        # The empty scalar has a known, typed InputField envelope; unknown is never empty.
        if text is None and item.get("type") == "InputField":
            end = self.wire.result_end(raw)
            if end >= 7 and raw[:end].endswith(b"\x81\x81\x81\xe0\x4b\x53\x81\x20"):
                text = ""
        if text is None or len(text) > 4096:
            raise Rejected("Field value unavailable or exceeds limit: " + item.get("name", ""))
        return text

    def capture(self, request):
        window, form, public = self.form()
        expected_signature = request.get("_expected_signature")
        if expected_signature is not None and expected_signature != (
                window["key"], (form or {}).get("handle"), public["title"]):
            raise ConditionPending("Verified destination form instance is no longer active")
        if request.get("_expected_form") is not None and public["form_name"] != request["_expected_form"]:
            raise ConditionPending("Expected managed form is not present yet")
        original_dialog = getattr(self, "window_ui_source", None)
        if original_dialog and public.get("id") != original_dialog.get("dialog_window_id"):
            self.window_ui_source = None
        if request.get("view") in {"menu", "system_dialog"}:
            return WindowEngine(self, Rejected).capture(request, window, form, public)
        names = request.get("fields", [])
        if not isinstance(names, list) or len(names) > 16 or any(not isinstance(n, str) or len(n) > 128 for n in names):
            raise Rejected("fields must contain up to 16 exact element names")
        view = request.get("view", "elements")
        if view not in {"elements", "values", "windows", "table"}:
            raise Rejected("Direct stage1 supports elements, values and windows")
        if view == "values" and not names:
            raise Rejected("Explicit fields are required for values")
        scoped, tree_limit = None, None
        if "element_paths" in request:
            if view not in {"elements", "values", "table"}:
                raise Rejected("element_paths requires view=elements, values or table")
            if view == "table" and (len(request["element_paths"]) != 1 or
                                    request["element_paths"][0][-1:] != [request.get("table")]):
                raise Rejected("Table observation requires one exact path to the requested table")
            scoped = self.scoped_paths(form, request["element_paths"])
            if any(name not in scoped for name in names):
                raise Rejected("Each requested field requires an exact element path")
            elements = [chain[-1] for _, chain in scoped.values()]
        elif view == "table" and not names and not request.get("_observe_table_commands"):
            elements = self.table_items(form)
        elif view in {"elements", "values", "table"} or names or request.get("_observe_table_commands"):
            try:
                elements = self.elements(form)
                if view == "elements" or request.get("_observe_table_commands"):
                    elements += self.table_commands(elements)
            except FormTraversalLimit as error:
                if not request.get("_allow_window_proof_on_tree_limit"):
                    raise
                expected_caption = request.get("_tree_limit_expected_caption")
                if expected_caption is not None and public["title"] != expected_caption:
                    raise
                elements, tree_limit = [], str(error)
        else:
            elements = []
        signature = (window["key"], (form or {}).get("handle"), public["title"])
        table = None
        if view == "table":
            scoped_guard = None
            if scoped is not None:
                scoped_guard = self.scoped_table_guard(scoped[request["table"]], (*signature, public["form_name"]))
            table = TableEngine(self, Rejected, scoped_guard).describe(request, (window, form, elements))
        values = {} if tree_limit else {name: self.value(self.one(elements, name, {"EditField"})) for name in names}
        # Recheck active form after traversal, not just the caption.
        again_window, again_form, again_public = self.form()
        if ((*signature, public["form_name"]) != (again_window["key"], (again_form or {}).get("handle"),
                                                  again_public["title"], again_public["form_name"])):
            if tree_limit and request.get("_tree_limit_expected_caption") and not request.get("_expected_form"):
                raise Rejected("Active form changed before the expected window could be verified")
            raise ConditionPending("Active form changed during observation")
        identifier = "tc-form-" + uuid.uuid4().hex
        self.snapshots[identifier] = {"signature": signature, "elements": elements, "window": public}
        if scoped is not None:
            self.snapshots[identifier]["scoped_paths"] = scoped
        while len(self.snapshots) > 16:
            del self.snapshots[next(iter(self.snapshots))]
        result = {"success": True, "transport": "testclient", "snapshot_id": identifier,
                  "window": public, "values": values, "scope": "ordinary_controls", "complete": True,
                  "captured_at": datetime.now(timezone.utc).isoformat(),
                  "live_state": True}
        if scoped is not None:
            result["scope"] = "exact_element_paths"
        elif view == "windows" and not names and not request.get("_observe_table_commands"):
            result["scope"] = "active_window"
        if table is not None:
            result["table"] = table
            result["scope"] = "table_columns" if table["scope"] == "column_inventory" else "current_table_row"
        if tree_limit is not None:
            result.update(success=False, scope="active_window", complete=False, state="postcondition_read_limited",
                          reason="form_tree_limit", message=tree_limit, window_verified=True, outcome_unknown=False,
                          retry_safe=False, mutation_blocked=False)
        elif view == "elements":
            result["elements"] = [self.public_element(item, scoped is not None) for item in elements]
            if any(item.get("class") == "Group" and item.get("type") == "Popup" for item in elements):
                result["popup_reveal_supported"] = False
                result["popup_note"] = "Group/Popup has no supported reveal action. Do not use expand/collapse or execute a child command as a reveal substitute. Process snapshots can observe already open popup windows as separate PNGs."
        self.snapshots[identifier]["result"] = result
        return result

    def wait_capture(self, request, expect=None, timeout_ms=1500, expected_form=None, *, max_timeout_ms=None):
        """Repeat only observations; an incomplete wire reply always escapes and breaks the pipe."""
        if max_timeout_ms is None:
            max_timeout_ms = int(getattr(self, "operation_timeout_s", DEFAULT_OPERATION_SECONDS) * 1000)
        if type(timeout_ms) not in (int, float) or not 0 <= timeout_ms <= max_timeout_ms or timeout_ms % 1:
            raise Rejected("wait_timeout_ms exceeds the operation budget")
        timeout_ms = int(timeout_ms)
        expect = expect or {}
        expected_result = expect.get("form", expected_form)
        if expected_form is not None and expected_result != expected_form:
            raise Rejected("Expected form conditions conflict")
        expected_form = expected_result
        if expected_form is not None:
            request = dict(request, _expected_form=expected_form)
        if expect.get("elements"):
            request = dict(request, _observe_table_commands=True)
        started = time.monotonic()
        deadline = min(started + timeout_ms / 1000, getattr(self, "deadline", float("inf")))
        last = None
        attempts = 0
        previous_deadline = getattr(self.client, "_io_deadline", None)
        try:
            while True:
                if (attempts and time.monotonic() >= deadline) or time.monotonic() >= getattr(self, "deadline", float("inf")):
                    break
                self.identity()
                # Polling expiry must not cut a reply in half and desynchronise the pipe.
                # Finish one bounded observation under the overall I/O budget; only
                # scheduling another observation is controlled by the condition deadline.
                self.client._io_deadline = getattr(self, "deadline", started + DEFAULT_OPERATION_SECONDS)
                attempts += 1
                try:
                    last = self.capture(request)
                    ready = bool(last["window"]["title"])
                    matched = ready and (expected_form is None or last["window"].get("form_name") == expected_form)
                    matched = matched and ("window" not in expect or last["window"]["title"] == expect["window"])
                    if last.get("state") == "postcondition_read_limited":
                        if matched:
                            last["wait"] = {"satisfied": False, "attempts": attempts,
                                            "elapsed_ms": int((time.monotonic() - started) * 1000)}
                            return last
                        raise ConditionPending("Expected window is not present yet")
                    matched = matched and all(last["values"].get(k) == v for k, v in expect.get("fields", {}).items())
                    if matched and expect.get("elements"):
                        snapshot = self.snapshots.get(last.get("snapshot_id"))
                        if not snapshot:
                            raise Rejected("Condition snapshot expired")
                        window, form, public = self.form()
                        signature = (window["key"], (form or {}).get("handle"), public["title"])
                        if signature != snapshot["signature"]:
                            raise ConditionPending("Active form instance changed before condition read")
                        elements = snapshot["elements"]
                        table_conditions = []
                        engine = ControlEngine(self, Rejected)
                        for name, states in expect["elements"].items():
                            found = [x for x in elements if x.get("name") == name]
                            if len(found) > 1:
                                raise Rejected("Ambiguous condition element: " + name)
                            if not found:
                                matched = False
                                break
                            item = found[0]
                            if "table_command_scope" in item:
                                table_conditions.append((name, item, states))
                                continue
                            for state, value in states.items():
                                guid = getattr(self.guids, {"visible": "CURRENT_VISIBLE", "enabled": "CURRENT_ENABLE",
                                                           "readonly": "CURRENT_READONLY"}[state])
                                matched = matched and engine.flag(guid, item) is value
                        # Do not certify a state that was read across a form transition.
                        window, form, public = self.form()
                        after = (window["key"], (form or {}).get("handle"), public["title"])
                        if after != snapshot["signature"]:
                            raise ConditionPending("Active form instance changed during condition read")
                        if matched and table_conditions:
                            current_elements, scope = self.command_scope(form)
                            confirmed_commands = []
                            for name, prior, states in table_conditions:
                                item = self.one(scope, name, {"Button"})
                                if (self.command_identity(item) != self.command_identity(prior)
                                        or any(item.get(key) is not prior[key] for key in ("visible", "enabled"))):
                                    raise ConditionPending("Table command changed during condition read")
                                for state, value in states.items():
                                    actual = (engine.flag(self.guids.CURRENT_READONLY, item)
                                              if state == "readonly" else item[state])
                                    matched = matched and actual is value
                                confirmed_commands.append(item)
                            if matched:
                                signature = (*after, public.get("form_name"))
                                self.guard_table_command_context(signature, current_elements, confirmed_commands,
                                                                 ConditionPending)
                    if matched:
                        last.update(wait={"satisfied": True, "attempts": attempts, "elapsed_ms": int((time.monotonic()-started)*1000)})
                        return last
                except Exception as error:
                    if isinstance(error, (ReadNotReady, ConditionPending)):
                        last = None
                    elif isinstance(error, getattr(self.wire, "CommandNotSentTimeout", ())):
                        # Vendor guarantees no frame bytes were sent. Earlier replies were complete.
                        # Receive/socket/other protocol timeouts must escape and break the pipe.
                        break
                    else:
                        raise
                # Absent exact fields are a supported not-yet condition, but malformed/ambiguous trees are not.
                if time.monotonic() >= deadline:
                    break
                time.sleep(min(.1, max(0, deadline-time.monotonic())))
            result = last or {"window": None, "values": {}, "complete": False}
            result.update(success=False, state="condition_timeout", outcome_unknown=False,
                          action_dispatched=self.dispatched, postcondition_verified=False,
                          wait={"satisfied": False, "attempts": attempts, "elapsed_ms": int((time.monotonic()-started)*1000)})
            return result
        finally:
            self.client._io_deadline = previous_deadline

    def postcondition(self, request):
        self.stage = "postcondition"
        expect = request.get("expect", {})
        destination = expect.get("form")
        view = "values" if expect.get("fields") else "windows"
        read = {"view": view, "fields": list(expect.get("fields", {}))}
        caption = expect.get("window")
        if ((expect.get("fields") or expect.get("elements")) and request["action"] == "open"
                and (destination is not None or (isinstance(caption, str) and caption.strip()))):
            read["_allow_window_proof_on_tree_limit"] = True
            read["_tree_limit_expected_caption"] = caption
        observed = self.wait_capture(read, expect, request.get("wait_timeout_ms", 10000 if expect else 1500),
                                     destination)
        if (self.dispatched and destination is not None
                and (observed.get("window") or {}).get("form_name") != destination):
            raise Rejected("Action acknowledged but the exact resulting form was not verified; inspect before retrying")
        observed.update(action=request["action"], action_dispatched=self.dispatched,
                        postcondition_verified=observed["success"] and bool(expect))
        return observed

    def choice_windows(self):
        windows = [item for item in self.collection(self.guids.GET_CHILD_OBJECTS)
                   if item["class"] in {"MainFrame", "SecondaryFrame", "HomePage"}]
        if len(windows) > 64 or any(not item.get("key") or not item.get("handle") for item in windows):
            raise Rejected("Choice verification requires at most 64 identifiable application windows")
        identities = {item["key"]: item["handle"] for item in windows}
        if len(identities) != len(windows):
            raise Rejected("Ambiguous application window inventory")
        return identities

    def choice_context(self, source, target_form):
        before = self.choice_windows()
        if source[0] not in before:
            raise Rejected("Source window is missing from the application window inventory")
        return {"source": source, "before": before, "target_form": target_form,
                "operation_id": getattr(self, "current_operation_id", None), "expires": time.monotonic() + 300}

    def choice_candidate(self, choice):
        try:
            current = self.choice_windows()
        except Rejected:
            choice["conflict"] = True
            raise
        before = choice["before"]
        new_keys = current.keys() - before.keys()
        source_key = choice["source"][0]
        if (len(new_keys) > 1 or current.get(source_key) != before[source_key]
                or any(current[key] != before[key] for key in current.keys() & before.keys())):
            choice["conflict"] = True
            return None
        key = next(iter(new_keys), None)
        candidate = (key, current[key]) if key is not None else None
        if "candidate" in choice and choice["candidate"] != candidate:
            choice["conflict"] = True
            return None
        if candidate is not None:
            choice["candidate"] = candidate
        return candidate

    def probe_choice_form(self, choice):
        candidate = self.choice_candidate(choice)
        if choice.get("conflict"):
            return None
        try:
            window, form, public = self.form()
            signature = window["key"], (form or {}).get("handle")
            if signature == choice["source"] or form is None:
                return None
            # A window can become active between the first inventory and the active-form read.
            candidate = self.choice_candidate(choice)
            if choice.get("conflict"):
                return None
            if (not signature[1] or public.get("form_name") != choice["target_form"]
                    or (signature[0], window.get("handle")) != candidate):
                choice["conflict"] = True
                return None
            observed = self.capture({"view": "windows", "_expected_signature": (*signature, public["title"]),
                                     "_expected_form": choice["target_form"]})
            return observed if self.choice_candidate(choice) == candidate else None
        except ConditionPending:
            return None
        except Rejected:
            choice["conflict"] = True
            raise

    def wait_choice_form(self, choice, timeout_ms):
        deadline = min(self.deadline, time.monotonic() + timeout_ms / 1000, choice["expires"])
        first = True
        while (not choice.get("conflict") and time.monotonic() < self.deadline
               and time.monotonic() < choice["expires"]):
            if not first and time.monotonic() >= deadline:
                break
            first = False
            self.identity()
            try:
                observed = self.probe_choice_form(choice)
            except (ConditionPending, ReadNotReady):
                observed = None
            if observed is not None:
                return observed
            if choice.get("conflict") or time.monotonic() >= deadline:
                break
            time.sleep(min(.1, max(0, deadline - time.monotonic())))
        return None

    def reconcile_choice_form(self, request):
        choice = getattr(self, "pending_choice", None)
        if (choice is None or not choice["operation_id"]
                or request.get("blocking_operation_id") != choice["operation_id"]):
            raise Rejected("Original acknowledged choice operation is unavailable on this client")
        if time.monotonic() >= choice["expires"]:
            raise Rejected("Original choice observation expired; no action was replayed")
        self.stage = "control.open_choice_form.reconcile"
        observed = self.wait_choice_form(choice, request.get("wait_timeout_ms", 2000))
        if observed is None:
            return {"success": False, "state": "choice_form_unverified", "action_dispatched": False,
                    "mutation_blocked": self.mutations_blocked, "conflicting_window": bool(choice.get("conflict"))}
        self.mutations_blocked = False
        observed.update(reconciled=True, original_operation_id=choice["operation_id"], postcondition_verified=True)
        return observed

    def mutate(self, guid, key, middle=b"", handle=None):
        for kind in ("action", "commit"):
            self.send(guid, key, kind, middle, handle)

    def act(self, request, batch=False, batch_snapshot=None):
        if request.get("action") == "wait":
            self.stage = "wait"
            if not batch and request.get("snapshot_id") not in self.snapshots:
                raise Rejected("Wait snapshot belongs to another client or expired")
            expect = dict(request.get("expect", {}), window=request["expected_window"])
            observed = self.wait_capture({"view": "values" if expect.get("fields") else "windows",
                                          "fields": list(expect.get("fields", {}))}, expect,
                                         request.get("wait_timeout_ms", 5000), request.get("expected_form"))
            observed.update(action="wait", action_dispatched=False, postcondition_verified=observed["success"])
            return observed
        window, form, public = self.form()
        signature = (window["key"], (form or {}).get("handle"), public["title"])
        if batch:
            snapshot = batch_snapshot if batch_snapshot and batch_snapshot["signature"] == signature else None
        else:
            snapshot = self.snapshots.get(request.get("snapshot_id"))
            if not snapshot or snapshot["signature"] != signature:
                raise Rejected("Snapshot is stale; observe the exact active form again")
        if request.get("expected_window") != public["title"]:
            raise Rejected("Active window differs from expected_window")
        if request.get("expected_form") is not None and request["expected_form"] != public["form_name"]:
            raise Rejected("Active form differs from expected_form")
        action = request.get("action")
        scoped = snapshot is not None and snapshot.get("scoped_paths") is not None
        scoped_elements = None
        if scoped and action in {"command", "input", "tab", "open", "close", "table_read"}:
            if {"fields", "elements"} & request.get("expect", {}).keys():
                raise Rejected("Use only window/form conditions with an exact path snapshot; read the resulting controls separately")
            if action in {"command", "input", "tab", "table_read"}:
                scoped_elements = self.scoped_action(request, snapshot, form, public, signature)
        elif scoped:
            raise Rejected("This action requires a different observation scope")
        if (not batch and snapshot.get("result", {}).get("scope") == "active_window"
                and action not in {"open", "close"} | WINDOW_ACTIONS):
            raise ElementSnapshotRequired("Observe the target using the suggested read call before acting")
        self.stage = "dispatch"
        if action == "open_choice_form":
            target_form = request.get("target_form")
            source_form = public.get("form_name")
            if (batch or not form or not source_form or request.get("expected_form") != source_form
                    or not isinstance(target_form, str) or not target_form.strip()
                    or len(target_form) > 1024 or target_form == source_form):
                raise Rejected("Choice form requires standalone exact source and distinct target form names")
            self.pending_choice = None
            control = ControlEngine(self, Rejected).run(request, form, self.elements(form), snapshot)
            self.stage = "control.open_choice_form.postcondition"
            observed = self.wait_choice_form(self.pending_choice, request.get("wait_timeout_ms", 10000))
            if observed is None:
                raise Rejected("Choice request was acknowledged but its new exact form was not verified. "
                               "Inspect the original operation before any retry.")
            self.pending_choice = None
            control.update(state_verified=True, verification="exact_new_choice_window")
            observed.update(action=action, action_dispatched=self.dispatched,
                            control=control, postcondition_verified=True)
            return observed
        if action == "field_help_open":
            if batch or not form or not public.get("form_name") or request.get("expected_form") != public["form_name"]:
                raise Rejected("Inline help requires a standalone action on the exact managed form")
            target = self.one(snapshot["elements"], request.get("element"))
            elements = self.elements(form)
            current = self.one(elements, request.get("element"))
            title = current.get("title")
            if (current.get("type") != "InputField" or not isinstance(title,str) or not title.strip()
                    or len(title)>256 or any(target.get(k)!=current.get(k) for k in ("key","handle","title","type"))):
                raise Rejected("The observed input field changed or has no accessible title")
            engine = ControlEngine(self, Rejected)
            def label(item):
                return str(item.get("title") or "").rstrip(":").strip()
            expected_label = label(current)
            if (not expected_label or sum(i.get("type") == "InputField" and label(i) == expected_label for i in elements) != 1
                    or sum(i.get("type") == "InputField" and label(i) == expected_label for i in snapshot["elements"]) != 1
                    or engine.flag(self.guids.CURRENT_VISIBLE,current) is not True):
                raise Rejected("A unique visible input field title is required for inline help")
            engine.guard((window["key"], form["handle"]))
            self.identity()
            signature = (window["key"], form["handle"], public["title"], public["form_name"])
            text = WindowEngine(self, Rejected).open_field_help(public, title, signature)
            return dict(success=True, action=action, action_dispatched=self.dispatched,
                        postcondition_verified=True, window=public, element=request["element"], help_text=text)
        if action in WINDOW_ACTIONS:
            if batch:
                raise Rejected("Native UI actions require standalone observed snapshots")
            return WindowEngine(self, Rejected).run(request, snapshot, window, form, public)
        if action in TABLE_VIEWPORT_ACTIONS:
            if batch or not form:
                raise Rejected("Table viewport actions require a standalone observed managed form")
            self.stage = "table_viewport"
            engine = TableEngine(self, Rejected)
            table, columns, signature = engine.resolve(request["table"], snapshot)
            if any(item["key"] != table["key"] and item["class"] == "Table"
                   and engine.flag(self.guids.CURRENT_VISIBLE, item) is not False
                   for item in self.elements(form)):
                raise Rejected("Cannot bind a unique visible table on this form")
            if engine.flag(self.guids.CURRENT_MODE_IS_EDIT, table) is not False:
                raise Rejected("Finish existing row editing before scrolling")
            title_counts = {}
            for col in columns:
                title = col.get("title")
                if title:
                    title_counts[title] = title_counts.get(title, 0) + 1
            titles = [title for title, count in title_counts.items() if count == 1]
            target = request.get("column")
            column_title = engine.columns(columns, [target])[target]["title"] if target else None
            engine.guard(signature)
            return WindowEngine(self, Rejected).scroll_table(
                request, public, (*signature, public["title"]), titles, column_title)
        if action in {"table_read", "table_select", "table_add", "table_set", "table_open"}:
            # A preceding batch step can navigate away from the initial form.
            if "_selection_form" in request and request["_selection_form"] != public.get("form_name"):
                request = dict(request, _selection_mode=None)
            if scoped_elements is not None:
                scoped_guard = self.scoped_table_guard(snapshot["scoped_paths"][request["table"]],
                                                       (*signature, public["form_name"]))
                table_result = TableEngine(self, Rejected, scoped_guard).run(
                    request, snapshot, observed=(window, form, scoped_elements))
            else:
                table_result = TableEngine(self, Rejected).run(request, None if batch else snapshot)
            if not table_result["success"]:
                return dict(success=False, action=action, action_dispatched=self.dispatched,
                            postcondition_verified=False, reason=table_result.get("reason", "table_postcondition_failed"),
                            table=table_result, **{key:table_result[key] for key in ("stage", "message") if key in table_result})
            expect = request.get("expect", {})
            if action == "table_open":
                self.stage = "table_open.postcondition"
                observed = self.wait_capture({"view": "values" if expect.get("fields") else "windows",
                                              "fields": list(expect.get("fields", {}))}, expect,
                                             request.get("wait_timeout_ms", 10000), request["target_form"])
                target = self.snapshots.get(observed.get("snapshot_id"), {})
                changed = target.get("signature", ())[:2] != (window["key"], (form or {}).get("handle"))
                if not observed.get("success") or not target.get("signature") or not changed or observed.get("window", {}).get("form_name") != request["target_form"]:
                    raise Rejected("Native row activation acknowledged but changed target_form was not verified; inspect the original operation, never replay")
                table_result["postcondition_verified"] = True
                table_result["target_form_verified"] = True
            else:
                observed = self.postcondition(request)
            passed = table_result["success"] and observed["success"]
            passed = passed and all(observed["values"].get(n)==v for n,v in expect.get("fields",{}).items())
            observed.update(success=passed,action=action,action_dispatched=self.dispatched,
                            postcondition_verified=passed and (bool(expect) or table_result["postcondition_verified"]),table=table_result)
            return observed
        elements = scoped_elements
        if action == "command" and scoped_elements is None:
            name = request.get("element")
            prior = None
            if snapshot and (not batch or any(item.get("name") == name for item in snapshot["elements"])):
                prior = self.one(snapshot["elements"], name)
            if batch or (prior is not None and "table_command_scope" in prior):
                _, elements = self.command_scope(form)
            else:
                elements = self.elements(form)
            command = self.one(elements, name)
            if prior is not None and self.command_identity(prior) != self.command_identity(command):
                raise Rejected("Element changed since observation")
        if action in CONTROL_ACTIONS or (action == "command" and scoped_elements is None and command.get("class") != "Button"):
            if not form: raise Rejected("Managed form is required for control actions")
            if elements is None: elements = self.elements(form)
            control = ControlEngine(self, Rejected).run(request, form, elements, None if batch else snapshot)
            observed = self.postcondition(request)
            # Only explicitly acknowledged operations lack an intrinsic state predicate.
            intrinsic = control["state_verified"] or "ack_only" in control.get("verification", "")
            passed = observed["success"] and intrinsic
            explicit_proof = bool(request.get("expect", {}).get("fields")) if action == "set_date" else bool(request.get("expect"))
            observed.update(success=passed, action=action,
                            action_dispatched=self.dispatched, control=control,
                            postcondition_verified=passed and (control["state_verified"] or explicit_proof))
            return observed
        if action == "open":
            link = request.get("navigation_link", "")
            if not isinstance(link, str) or len(link) > 2048 or not re.fullmatch(r"e1cib/(?:list|app|data)/[^\s\x00-\x1f]+", link):
                raise Rejected("Use an in-base e1cib list/app/data navigation link")
            self.mutate(self.guids.EXECUTE_COMMAND, window["key"], self.wire.mk_command(link))
        elif action == "close":
            if not form:
                raise Rejected("No managed work form to close; application close is unsupported")
            self.mutate(self.guids.CLOSE, window["key"])
        elif action in {"input", "command"}:
            if elements is None: elements = self.elements(form)
            item = self.one(elements, request.get("element"), {"EditField"} if action == "input" else {"Button"})
            if action == "input" and not batch and scoped_elements is None:
                prior = self.one(snapshot["elements"], request.get("element"))
                if self.command_identity(prior) != self.command_identity(item):
                    raise Rejected("Element changed since observation")
            if action == "command" and "table_command_scope" in item:
                if item["visible"] is not True or item["enabled"] is not True:
                    raise Rejected("Table command is hidden, disabled or its state is unknown")
                signature = (window["key"], form["handle"], public["title"], public.get("form_name"))
                current_window, current_form, current_public = self.form()
                if (current_window["key"], (current_form or {}).get("handle"), current_public["title"],
                        current_public.get("form_name")) != signature:
                    raise Rejected("Active form changed during table command resolution")
                self.identity()
                current_elements, scope = self.command_scope(current_form)
                current = self.one(scope, request.get("element"), {"Button"})
                if (self.command_identity(current) != self.command_identity(item)
                        or current["visible"] is not True or current["enabled"] is not True):
                    raise Rejected("Table command changed or became unavailable before dispatch")
                # A panel can still respond after its window or page lost focus.
                self.guard_table_command_context(signature, current_elements, (current,), Rejected)
                item = current
            if action == "input":
                text = request.get("value")
                if not isinstance(text, str) or len(text) > 4096 or item.get("type") != "InputField":
                    raise Rejected("Only ordinary InputField text up to 4096 characters is supported")
                if scoped_elements is None:
                    for guid in (self.guids.CURRENT_VISIBLE, self.guids.CURRENT_ENABLE):
                        if self.wire.decode_bool(self.send(guid, item["key"], middle=b"\xe1", handle=item["handle"])) is not True:
                            raise Rejected("Input field is not visible/enabled")
                    if self.wire.decode_bool(self.send(self.guids.CURRENT_READONLY, item["key"], middle=b"\xe1", handle=item["handle"])) is not False:
                        raise Rejected("Input field is read-only or unknown")
                self.mutate(self.guids.INPUT_TEXT if text else self.guids.CLEAR, item["key"],
                            self.wire.mk_input_text(text) if text else b"", item["handle"])
                self.mutate(self.guids.FORM_GOTO_NEXT_ITEM, form["key"], handle=form["handle"])
            else:
                if form:
                    self.window_ui_source = None
                    self.window_ui_pending_source = dict(title=public["title"], form_name=public["form_name"],
                        signature=(window["key"], form["handle"], public["title"]), element=request.get("element"),
                        operation_id=getattr(self, "current_operation_id", None))
                self.mutate(self.guids.CLICK, item["key"], handle=item["handle"])
        else:
            raise Rejected("Unsupported direct stage1 action")
        observed = self.postcondition(request)
        if action == "command":
            source = getattr(self, "window_ui_pending_source", None)
            self.window_ui_pending_source = None
            if source:
                try:
                    available = WindowEngine(self, Rejected).bind_dialog(source, observed)
                except Rejected:
                    self.window_ui_source = None
                    available = False
                if source.get("element") in __import__("window_ui").DIALOGS:
                    observed["native_dialog_close"] = dict(available=available,
                        reason="opening_instance_bound" if available else "opening_instance_unproven")
        return observed

    def recording(self, request):
        operation = request["operation"]
        operation_id = request.get("_operation_id", "")
        if not isinstance(operation_id, str) or not re.fullmatch(r"[a-f0-9]{64}", operation_id):
            raise Rejected("Recording requires a reserved operation")
        finish = operation == "recording_finish"
        # Fixed native commands from the pinned TestPilot source. Although framed
        # as read818, both change recorder state and use the mutation barrier.
        raw = self.send(self.guids.UILOG, kind="read818",
                        middle=b"\xe5\x81" if finish else b"\xe1\x81", ui_effect=True)
        if self.wire.decode_operation_status(raw, self.guids.UILOG) != 0:
            raise OSError("Native recorder acknowledgment is unproven")
        if not finish:
            return {"success": True, "action_dispatched": True, "recording_acknowledged": True}
        xml = self.wire.extract_uilog(raw)
        data = xml.encode("utf-8") if xml else b""
        if not data or len(data) > 4 * 1024 * 1024:
            return {"success": False, "action_dispatched": True, "recording_acknowledged": True,
                    "reason": "native_journal_unreadable"}
        folder = Path(__file__).resolve().parent.parent / "operations"
        path = folder / (operation_id + ".uilog.xml")
        # The workspace and per-operation hash can exceed the legacy MAX_PATH.
        if os.name == "nt":
            path = Path(windows_extended_path(str(path)))
        try:
            with path.open("xb") as output:
                output.write(data)
        except OSError:
            return {"success": False, "action_dispatched": True, "recording_acknowledged": True,
                    "reason": "native_journal_write_failed"}
        return {"success": True, "action_dispatched": True, "recording_acknowledged": True,
                "journal_sha256": hashlib.sha256(data).hexdigest(), "journal_bytes": len(data)}

    def dispatch(self, request):
        self.dispatched = False
        if request.get("action") == "probe":
            import tc1c
            import cryptography
            return {"success": True, "python_version": sys.version.split()[0]}
        if request.get("action") == "listener":
            try:
                listening = port_owner(request["port"]) == request["pid"]
            except Rejected:
                listening = False
            return {"success": True, "listening": listening, "action_dispatched": False}
        if request.get("action") == "connect":
            return self.connect(request)
        self.identity()
        if request.get("operation") in {"recording_begin", "recording_finish"}:
            return self.recording(request)
        if request.get("operation") == "choice_reconcile":
            return self.reconcile_choice_form(request)
        if request.get("operation") == "dialog_inspect":
            return DialogEngine(self, Rejected).inspect(request.get("blocking_operation_id"))
        if request.get("operation") == "dialog_answer":
            return DialogEngine(self, Rejected).answer(request)
        if request.get("operation") == "details":
            snapshot = self.snapshots.get(request.get("snapshot_id"))
            if not snapshot:
                raise Rejected("Snapshot expired or belongs to another client")
            return dict(snapshot["result"], live_state=False)
        if request.get("operation") == "observe":
            if request.get("snapshot_id"):
                raise Rejected("Use details for a saved snapshot")
            return self.wait_capture(request, timeout_ms=request.get("wait_timeout_ms", 1500))
        if request.get("operation") == "ready":
            if "startup_timeout_ms" not in request:
                return self.wait_capture({"view": "windows"}, timeout_ms=request.get("wait_timeout_ms", 10000), max_timeout_ms=10000)
            budget = request["startup_timeout_ms"]
            if type(budget) not in (int, float) or not 1 <= budget <= 180000 or budget % 1:
                raise Rejected("Invalid startup observation budget")
            # Keep one complete reply within the startup budget. A ten-second wire
            # timeout during cold startup would otherwise destroy the channel.
            self.deadline = time.monotonic() + budget / 1000
            self.client._io_deadline = self.deadline
            previous_timeout = self.client.RECV_TIMEOUT
            self.client.RECV_TIMEOUT = budget / 1000
            try:
                return self.wait_capture({"view": "windows"}, timeout_ms=budget, max_timeout_ms=180000)
            finally:
                self.client.RECV_TIMEOUT = previous_timeout
        if request.get("operation") == "batch":
            steps = request.get("steps")
            if not isinstance(steps, list) or not 1 <= len(steps) <= 16:
                raise Rejected("Batch requires 1..16 explicit steps")
            window, form, public = self.form()
            snapshot = self.snapshots.get(request.get("snapshot_id"))
            if not snapshot or snapshot["signature"] != (window["key"], (form or {}).get("handle"), public["title"]):
                raise Rejected("Initial batch snapshot is stale")
            if "scoped_paths" in snapshot:
                raise Rejected("Exact element paths require standalone actions")
            if request.get("expected_window") != public["title"]:
                raise Rejected("Initial batch window changed")
            if request.get("expected_form") is not None and request["expected_form"] != public["form_name"]:
                raise Rejected("Initial batch form changed")
            results = self.partial = []
            for index, step in enumerate(steps):
                self.step_index = index
                self.dispatched = False
                self.table_add_evidence = None
                self.identity()
                result = self.act(step, batch=True, batch_snapshot=snapshot)
                result["step_index"] = index
                results.append(result)
                if not result["success"]:
                    return {"success": False, "results": results, "outcome_unknown": False,
                            "action_dispatched": any(r.get("action_dispatched") for r in results),
                            "failed_step_index": index, "postcondition_verified": False, "reason": result.get("reason","step_postcondition_failed")}
            return {"success": True, "results": results, "outcome_unknown": False,
                    "action_dispatched": any(r.get("action_dispatched") for r in results),
                    "postcondition_verified": all(r["postcondition_verified"] for r in results)}
        if request.get("operation") == "action":
            return self.act(request)
        raise Rejected("Unsupported worker request")


    def handle(self, request):
        self.dispatched = False
        self.partial = []
        self.stage = "preflight"
        self.window_ui_failure = None
        self.window_ui_pending_source = None
        self.table_add_evidence = None
        self.current_operation_id = request.get("_operation_id")
        self.step_index = None
        previous_client = self.client
        previous_timeout = getattr(previous_client, "RECV_TIMEOUT", None)
        started = time.monotonic()
        self.rpc_count = 0
        self.last_rpc = {}
        self.operation_timeout_s = DEFAULT_OPERATION_SECONDS
        self.first_rpc_timeout_s = None
        self.deadline = started + DEFAULT_OPERATION_SECONDS
        try:
            budget = request.get("operation_timeout_s", DEFAULT_OPERATION_SECONDS)
            if type(budget) not in (int, float) or not 5 <= budget <= 300 or budget % 1:
                raise Rejected("operation_timeout_s must be an integer in5..300")
            for item in [request] + (request.get("steps", []) if request.get("action") == "batch" else []):
                if "wait_timeout_ms" in item:
                    wait = item["wait_timeout_ms"]
                    if type(wait) not in (int, float) or not 0 <= wait <= budget * 1000 or wait % 1:
                        raise Rejected("wait_timeout_ms exceeds operation_timeout_s or is not an integer")
                if item is not request and "operation_timeout_s" in item:
                    raise Rejected("Set operation_timeout_s on the whole batch")
            probe = request.get("first_rpc_timeout_s")
            if probe is not None:
                if type(probe) not in (int,float) or probe % 1 or not 1 <= probe <= min(30,budget):
                    raise Rejected("first_rpc_timeout_s must be an integer in1..min(30,operation_timeout_s)")
                if request.get("operation") not in {"observe","action","batch"}:
                    raise Rejected("First reply cap requires a live operation")
                self.first_rpc_timeout_s = int(probe)
            self.operation_timeout_s = int(budget)
            self.deadline = time.monotonic() + self.operation_timeout_s
            if self.client:
                self.client._io_deadline = self.deadline
                self.client.RECV_TIMEOUT = self.operation_timeout_s
            if self.mutations_blocked and request.get("operation") in {"action", "batch", "recording_begin", "recording_finish"}:
                raise Rejected("Previous mutation outcome is unknown; only observe/status/result are allowed")
            recovering = getattr(self, "recover_observation", False)
            if recovering:
                if request.get("operation") != "observe":
                    raise Rejected("Observe the original client before any further action")
                self.recover_observation = False
                self.snapshots.clear()
                self.client = None
                self.connect(dict(port=self.port, pid=self.pid, process_started_at=self.process_started_at,
                                  platform_version=previous_client.platform_version,
                                  startup_timeout_ms=max(1,min(20000,int((self.deadline-time.monotonic())*1000)))))
                self.client._io_deadline = self.deadline
            result = self.dispatch(request)
            if recovering:
                result["observation_reconnected"] = True
            result["transport_state"] = "broken" if self.broken else "usable"
            if not result.get("success"):
                result["diagnostics"] = self.diagnostics(started, result.get("state", "operation_failed"))
            return result
        except Exception as error:
            local_expiry = isinstance(error, getattr(getattr(self, "wire", None), "CommandNotSentTimeout", ()))
            protocol_rejection = isinstance(error, getattr(getattr(self, "wire", None), "OperationError", ()))
            logical = isinstance(error, (Rejected, ConditionPending, ReadNotReady))
            popup_verified = logical and getattr(error, "choice_popup_verified", False)
            # A single table_read can already have moved the cursor. Only a
            # silent read after acknowledged calls qualifies, never a navigation
            # timeout, a write, a partial batch or an unconfirmed response.
            silent_read = (isinstance(error, TimeoutError) and not local_expiry
                           and not protocol_rejection and not self.mutations_blocked
                           and self.last_rpc.get("phase") == "incomplete_exchange"
                           and self.last_rpc.get("socket_send_completed") is True
                           and self.last_rpc.get("bytes_received") == 0)
            row_timeout = (silent_read and not self.partial
                           and request.get("operation") == "action" and request.get("action") == "table_read"
                           and self.last_rpc.get("kind") == "read"
                           and self.last_rpc.get("method") in {"GET_SELECTED_ROWS", "GET_CURRENT_ROW"})
            unknown = self.dispatched and not popup_verified and not row_timeout
            broken = (self.broken or (self.client is not None and hasattr(self.client, "s") and self.client.s is None)
                      or not (local_expiry or protocol_rejection or logical))
            failure_kind = ("local_budget_expired" if local_expiry else "protocol_rejected" if protocol_rejection
                            else "validation_rejected" if logical else "wire_timeout" if isinstance(error, TimeoutError)
                            else "connection_or_protocol_failure")
            diagnostics = self.diagnostics(started, failure_kind)
            if getattr(self, "window_ui_failure", None):
                diagnostics["window_ui"] = self.window_ui_failure
                diagnostics["failure_kind"] = "window_ui_unproven" if unknown else "window_ui_rejected"
            if protocol_rejection:
                from protocol_diagnostics import public_operation_error
                public = public_operation_error(getattr(error,"status",None))
                if public:diagnostics["protocol_rejection"]=public
            if broken:
                self.broken = True
                if self.client:
                    self.client.close()
            if unknown:
                self.mutations_blocked = True
                # Capture only a fully rejected mutation with a proven frame boundary.
                # A later unrelated window cannot become the blocked operation's dialog.
                if not broken and diagnostics.get("last_rpc_phase") in {"reply_rejected", "reply_complete"} and diagnostics.get("last_rpc_kind") in {"action", "commit"} and request.get("_operation_id") and request.get("operation") in {"action", "batch"}:
                    try:
                        captured = DialogEngine(self, Rejected).read()
                        captured["operation_id"] = request["_operation_id"]
                        self.blocked_dialog = captured
                    except Exception as capture_error:
                        if not isinstance(capture_error, (Rejected, ConditionPending, ReadNotReady, getattr(self.wire, "OperationError", Rejected), getattr(self.wire, "CommandNotSentTimeout", Rejected))):
                            broken = self.broken = True
                            self.client.close()
            any_action = self.dispatched or any(r.get("action_dispatched") for r in self.partial)
            initial_read = (not any_action and request.get("operation") in {"action","observe","batch"}
                            and self.rpc_count == 1 and self.last_rpc.get("method") == "GET_ACTIVE_WINDOW")
            if broken and failure_kind == "wire_timeout" and silent_read and (initial_read or row_timeout):
                if row_timeout:
                    diagnostics["interrupted_table_read"] = True
                self.recover_observation = True
                diagnostics["observation_reconnect_available"] = True
            state = ("outcome_unknown" if unknown else "operation_timeout" if local_expiry
                     else "operation_rejected" if protocol_rejection else "rejected" if logical else "transport_failed")
            reason = ("form_tree_limit" if isinstance(error, FormTraversalLimit)
                      else "choice_form_required" if getattr(error, "choice_form_required", None)
                      else "choice_list_unavailable" if getattr(error, "choice_list_unavailable", False)
                      else "element_snapshot_required" if isinstance(error, ElementSnapshotRequired)
                      else type(error).__name__)
            evidence = self.table_add_evidence
            table_failure = {}
            if evidence is not None:
                reason = evidence.get("reason", "table_add_outcome_unverified")
                table_failure["table"] = dict(evidence, success=False, postcondition_verified=False,
                                              reason=reason, stage=self.stage)
            return {"success": False, "outcome_unknown": unknown, "action_dispatched": any_action,
                    **table_failure,
                    "execution_state": "not_proven" if unknown else "not_dispatched" if not any_action else "partial_completed",
                    "transport_state": "broken" if broken else "usable", "retry_safe": not any_action and not broken and not self.mutations_blocked,
                    "mutation_blocked": self.mutations_blocked,
                    "dialog_available": bool(getattr(self, "blocked_dialog", None)) and not self.blocked_dialog.get("answer_attempted", False) and not broken,
                    "choice_reconcile_available": (unknown and not broken
                        and self.stage == "control.open_choice_form.postcondition"
                        and self.pending_choice is not None and not self.pending_choice.get("conflict")),
                    "target_form": getattr(error, "choice_form_required", None),
                    "state": state, "reason": reason,
                    "diagnostics": diagnostics,
                    "results": self.partial, "stage": self.stage, "failed_step_index": self.step_index,
                    "message": str(error)[:400] if logical else "Inspect original operation and diagnostics; no action was automatically replayed"}

        finally:
            if self.client:
                self.client._io_deadline = None
                if self.client is previous_client and previous_timeout is not None:
                    self.client.RECV_TIMEOUT = previous_timeout


def bounded_reply(result, request, worker):
    payload = json.dumps(result, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
    if len(payload) <= 256 * 1024:
        return payload
    mutation = request.get("operation") in {"action", "batch"}
    dispatched = result.get("action_dispatched")
    if type(dispatched) is not bool:
        dispatched = None if mutation else False
    unknown = bool(result.get("outcome_unknown")) or (mutation and dispatched is None)
    if unknown:
        worker.mutations_blocked = True
    # Payload delivery is not an execution failure and never proves a lost channel.
    projected = {"success": False, "state": "outcome_unknown" if unknown else "result_too_large",
                 "outcome_unknown": unknown, "transport_state": result.get("transport_state", "broken" if worker.broken else "usable"),
                 "mutation_blocked": worker.mutations_blocked, "retry_safe": False,
                 "payload_truncated": True, "execution_success": result.get("success") is True,
                 "postcondition_verified": result.get("postcondition_verified") is True,
                 "execution_state": "not_proven" if unknown else "not_dispatched" if dispatched is False else "completed_or_failed",
                 "reason": "worker_result_limit", "message": "Read a narrower form scope; never replay a mutation to retrieve its result",
                 "diagnostics": {"failure_kind": "worker_result_limit", "result_bytes": len(payload), "limit_bytes": 256 * 1024}}
    if dispatched is not None:
        projected["action_dispatched"] = dispatched
    for key in ("snapshot_id", "stage", "state"):
        if isinstance(result.get(key), str) and len(result[key]) <= 128:
            projected["original_state" if key == "state" else key] = result[key]
    if type(result.get("failed_step_index")) is int:
        projected["failed_step_index"] = result["failed_step_index"]
    if isinstance(result.get("results"), list):
        projected["finished_steps"] = len(result["results"])
        projected["passed_steps"] = sum(item.get("success") is True for item in result["results"] if isinstance(item, dict))
        projected["verified_steps"] = sum(item.get("postcondition_verified") is True for item in result["results"] if isinstance(item, dict))
    return json.dumps(projected, ensure_ascii=False, separators=(",", ":")).encode("utf-8")


def main():
    worker = Worker()
    for line in iter(lambda: sys.stdin.buffer.readline(MAX_LINE + 2), b""):
        if len(line) > MAX_LINE + 1 or not line.endswith(b"\n"):
            break
        request = {}
        try:
            request = json.loads(line)
            result = worker.handle(request)
        except (ValueError, TypeError):
            result = {"success": False, "state": "rejected", "message": "Invalid worker request"}
        payload = bounded_reply(result, request, worker)
        sys.stdout.buffer.write(payload + b"\n")
        sys.stdout.buffer.flush()
    if worker.client:
        worker.client.close()

if __name__ == "__main__":
    main()
