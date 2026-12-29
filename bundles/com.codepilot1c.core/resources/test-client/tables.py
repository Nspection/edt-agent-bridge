# SPDX-License-Identifier: AGPL-3.0-only
"""Bounded flat-table operations. Bulk reads explicitly change owned UI selection."""
import json
import re
import time
from collections import Counter, deque
from controls import checked


class RowsUnproven(ValueError):
    pass


class TableEngine:
    MAX_COLUMN_DEPTH = 16
    MAX_COLUMN_CONTAINERS = 256
    MAX_COLUMN_NODES = 1024
    MAX_COLUMNS = 512

    def __init__(self, worker, rejected, scoped_guard=None):
        self.w, self.Rejected = worker, rejected
        self.scoped_guard = scoped_guard

    def verify_scope(self):
        if self.scoped_guard is not None:
            self.scoped_guard()

    def flag(self, guid, item):
        self.verify_scope()
        return self.w.wire.decode_bool(self.w.send(guid, item["key"], middle=b"\xe1", handle=item["handle"]))

    def guard(self, signature):
        if self.scoped_guard is not None:
            self.verify_scope()
            return
        window, form, _ = self.w.form()
        if (window["key"], (form or {}).get("handle")) != signature:
            raise self.Rejected("Active form changed during table operation")

    def resolve(self, name, snapshot=None, observed=None):
        if observed is None:
            window, form, _ = self.w.form()
            items = self.w.table_items(form)
        else:
            window, form, items = observed
        table = self.w.one(items, name, {"Table"})
        if snapshot is not None:
            prior = self.w.one(snapshot["elements"], name, {"Table"})
            if (prior["key"], prior["handle"]) != (table["key"], table["handle"]):
                raise self.Rejected("Table changed since observation")
        signature = (window["key"], (form or {}).get("handle"))
        if self.flag(self.w.guids.CURRENT_VISIBLE, table) is not True:
            raise self.Rejected("Table is hidden or visibility is unknown")
        columns, pending, visited = [], deque([(table["key"], 0)]), set()
        count = 0
        while pending:
            parent, depth = pending.popleft()
            if parent in visited:
                raise self.Rejected("Repeated group in table column tree")
            if depth > self.MAX_COLUMN_DEPTH:
                self.column_limit(self.MAX_COLUMN_DEPTH, "levels below the table")
            if len(visited) >= self.MAX_COLUMN_CONTAINERS:
                self.column_limit(self.MAX_COLUMN_CONTAINERS, "containers including the table")
            visited.add(parent)
            self.verify_scope()
            for item in self.w.collection(self.w.guids.GET_CHILD_OBJECTS, parent):
                count += 1
                if count > self.MAX_COLUMN_NODES:
                    self.column_limit(self.MAX_COLUMN_NODES, "child objects")
                if item["class"] == "EditField":
                    if len(columns) >= self.MAX_COLUMNS:
                        self.column_limit(self.MAX_COLUMNS, "columns")
                    columns.append(item)
                elif item["class"] == "Group":
                    pending.append((item["key"], depth + 1))
        self.guard(signature)
        return table, columns, signature

    def column_limit(self, limit, unit):
        raise self.Rejected(f"Table column tree exceeds its limit of {limit} {unit}; "
                            "use a narrower table or another list form. Exact column filters cannot skip "
                            "the inventory required to detect duplicate names and titles.")

    def columns(self, columns, names):
        result = {}
        for name in names:
            col = self.w.one(columns, name, {"EditField"})
            title = col.get("title")
            if not title or sum(c.get("title") == title for c in columns) != 1:
                raise self.Rejected("Table column title is absent or ambiguous: " + name)
            result[name] = col
        return result

    def modern_rows(self):
        version = getattr(self.w.client, "platform_version", "")
        if not isinstance(version, str) or not re.fullmatch(r"[0-9]+(?:\.[0-9]+){3}", version):
            raise self.Rejected("Verified four-part client platform version required")
        return tuple(map(int, version.split("."))) >= (8, 5, 1, 0)

    def navigate(self, table, guid, middle=b"\xe1", pad=None):
        self.verify_scope()
        return self.w.send(guid, table["key"], middle=middle, handle=table["handle"], pad=pad, ui_effect=True)

    def selected_current(self, table):
        # Legacy-compatible: select the actual cursor, then verify ONE selected descriptor.
        self.navigate(table,self.w.guids.GOTO_ROW,self.w.wire.mk_gotorow())
        self.verify_scope()
        rows=self.w.wire.decode_rows(self.w.send(self.w.guids.GET_SELECTED_ROWS,table["key"],middle=b"\xe0\x4b\x55",handle=table["handle"]))
        if len(rows)!=1:raise RowsUnproven("Cannot prove exactly one selected current row")
        return rows[0]

    def required_current(self, table):
        row = self.current(table)
        if row is None:
            raise RowsUnproven("No current row was returned")
        return row

    def native_select(self, table, columns, match, signature, *, open_row=False):
        if not match or any("*" in value or "?" in value for value in match.values()):
            raise self.Rejected("Exact native selection requires nonempty literal criteria without wildcard characters")
        if self.flag(self.w.guids.CURRENT_MODE_IS_EDIT,table) is not False:
            raise self.Rejected("Finish existing row editing before selection")
        modern = self.modern_rows()  # validate executable version before navigation
        observe_row = self.required_current if open_row and modern else self.selected_current
        criteria={name:columns[name] for name in match}
        def matches(row):return self.project(row,criteria)==match
        def search(direction):
            self.w.stage="table.search_"+direction
            try:
                found=self.w.wire.decode_goto_row(self.navigate(table,self.w.guids.GOTO_ROW,self.w.wire.mk_gotorow(fields=[(columns[n]["title"],v) for n,v in match.items()],direction=direction),self.w.wire.GOTOROW_PAD))
            except getattr(self.w.wire, "OperationError", ()) as error:
                # A fully decoded GOTO_ROW status12 is a completed native search miss.
                # It can occur while proving there is no second match. Never mask
                # another method/status, an incomplete reply or a lost mutation.
                if getattr(error, "status", None) != 12:
                    raise
                found = False
            if type(found) is not bool:raise self.Rejected("Native row search reply is undecodable")
            self.guard(signature)
            return found
        self.w.stage="table.first_row"
        self.navigate(table,self.w.guids.GOTO_FIRST_ROW)
        if not search("down"):return None,"row_not_found"
        candidate=observe_row(table)
        if not matches(candidate):raise self.Rejected("Native search did not select the exact literal criteria")
        self.w.stage="table.next_row"
        self.navigate(table,self.w.guids.GOTO_NEXT_ROW)
        neighbour=observe_row(table)
        if neighbour!=candidate:
            duplicate=matches(neighbour) or search("down")
        else:
            # A non-moving endpoint and adjacent identical rows look alike. Inspect the
            # opposite boundary; identical descriptors alone never prove singleton/end.
            self.w.stage="table.last_row"
            self.navigate(table,self.w.guids.GOTO_LAST_ROW)
            if not search("up"):raise self.Rejected("Table changed during uniqueness check")
            last=observe_row(table)
            if not matches(last):raise self.Rejected("Reverse search selected different criteria")
            if last!=candidate:duplicate=True
            else:
                self.w.stage="table.previous_row"
                self.navigate(table,self.w.guids.GOTO_PREVIOUS_ROW)
                neighbour=observe_row(table)
                if neighbour==candidate:raise RowsUnproven("Identical rows and table endpoints cannot be distinguished")
                duplicate=matches(neighbour) or search("up")
        if duplicate:return None,"ambiguous_row"
        self.navigate(table,self.w.guids.GOTO_FIRST_ROW)
        if not search("down"):raise self.Rejected("Target disappeared during selection")
        actual=observe_row(table)
        if actual!=candidate or not matches(actual):raise self.Rejected("Target row changed during selection")
        self.guard(signature)
        return actual,None

    def current(self, table, *, strict_empty=False):
        self.verify_scope()
        self.w.stage = "table.current_row"
        guid = self.w.guids.GET_CURRENT_ROW
        raw = self.w.send(guid, table["key"], middle=b"\xe0\x4b\x55", handle=table["handle"])
        rows = self.w.wire.decode_rows(raw)
        if len(rows) > 1:
            raise self.Rejected("Ambiguous current row")
        if rows:
            return rows[0]
        if strict_empty and not self.w.wire.no_current_row(raw, guid):
            raise RowsUnproven("Current row response did not prove a row or an empty current position")
        return None

    def selection(self, table):
        self.verify_scope()
        self.w.stage = "table.selected_rows"
        return self.w.wire.decode_rows(self.w.send(self.w.guids.GET_SELECTED_ROWS, table["key"],
                                                  middle=b"\xe0\x4b\x55", handle=table["handle"]))

    def change_selection(self, table, guid):
        self.verify_scope()
        self.w.mutate(guid, table["key"], handle=table["handle"])

    def cursor_row(self, table, guid, signature):
        if self.scoped_guard is None:
            self.guard(signature)
        self.w.stage = "table.cursor_navigation"
        self.navigate(table, guid)
        return self.current(table, strict_empty=True)

    def verified_empty(self, table, signature, *, cursor_only=False):
        if self.flag(self.w.guids.CURRENT_ENABLE, table) is not True:
            return False
        for guid in (self.w.guids.GOTO_FIRST_ROW, self.w.guids.GOTO_LAST_ROW):
            if self.cursor_row(table, guid, signature) is not None:
                return False
        self.guard(signature)
        return cursor_only or not self.selection(table)

    def prefix_to_current(self, table, signature, original, deadline):
        """Recover the ordinal of the original row, including repeated nonadjacent descriptors."""
        backwards = [original]
        while len(backwards) <= 1000 and time.monotonic() < deadline:
            previous = self.cursor_row(table, self.w.guids.GOTO_PREVIOUS_ROW, signature)
            if previous is None:
                break
            if previous == backwards[-1]:
                neighbour = self.cursor_row(table, self.w.guids.GOTO_NEXT_ROW, signature)
                if neighbour is not None and neighbour != previous:
                    if len(backwards) == 1 or neighbour == backwards[-2]:
                        return list(reversed(backwards))
                break
            backwards.append(previous)
        return None

    def walk_rows(self, table, signature, deadline, *, cursor_only=False, stop_after=None):
        first = self.cursor_row(table, self.w.guids.GOTO_FIRST_ROW, signature)
        if first is None:
            if self.verified_empty(table, signature, cursor_only=cursor_only):
                return [], None
            return [], "table_row_boundary_unverified"
        rows = [first]
        # The acknowledgement is identical when NEXT moves and when it stays at the end.
        # Returning to a distinct predecessor proves the failed advance. Adjacent equal
        # descriptors (including an indistinguishable singleton) do not establish an end.
        while time.monotonic() < deadline:
            if stop_after and len(rows) >= stop_after:
                return rows, "requested_slice"
            try:
                following = self.cursor_row(table, self.w.guids.GOTO_NEXT_ROW, signature)
                if following is None:
                    return rows, "table_row_boundary_unverified"
                if following == rows[-1]:
                    previous = self.cursor_row(table, self.w.guids.GOTO_PREVIOUS_ROW, signature)
                    if len(rows) < 2 or previous != rows[-2]:
                        return rows, "table_row_boundary_unverified"
                    last = self.cursor_row(table, self.w.guids.GOTO_LAST_ROW, signature)
                    previous = self.cursor_row(table, self.w.guids.GOTO_PREVIOUS_ROW, signature)
                    if last == rows[-1] and previous == rows[-2]:
                        return rows, None
                    return rows, "table_row_boundary_unverified"
            except RowsUnproven:
                return rows, "table_row_boundary_unverified"
            if len(rows) == 1000:
                return rows, "table_row_scan_limit"
            rows.append(following)
        return rows, "table_row_scan_budget"

    def restore_single_cursor(self, table, signature, prefix, original, selected):
        if original is None:
            if selected is None:
                self.guard(signature)
                return self.current(table, strict_empty=True) is None, None
            if self.current(table, strict_empty=True) is not None or self.selection(table):
                self.guard(signature)
                self.change_selection(table, self.w.guids.DESELECT_ALL_ROWS)
        else:
            if prefix:
                if self.cursor_row(table, self.w.guids.GOTO_FIRST_ROW, signature) != prefix[0]:
                    return False, False
                for expected in prefix[1:]:
                    if self.cursor_row(table, self.w.guids.GOTO_NEXT_ROW, signature) != expected:
                        return False, False
            elif selected is None:
                # Native exact search can change selection. The cursor mode never uses it.
                return False, None
            else:
                # Adjacent equal rows can hide the ordinal of a different original row.
                # Restore it only if native exact search proves a unique matching descriptor.
                match = dict((title, value) for title, value in original.items()
                             if isinstance(value, str) and value and len(value) <= 4096
                             and "*" not in value and "?" not in value)
                match = dict(list(match.items())[:8])
                if not match:
                    return False, False
                row, reason = self.native_select(table, {title: {"title": title} for title in match},
                                                 match, signature, open_row=True)
                if reason or row != original:
                    return False, False
            if selected is None:
                self.guard(signature)
                return self.current(table, strict_empty=True) == original, None
            active_selection = self.selection(table)
            if active_selection and not selected:
                self.guard(signature)
                self.change_selection(table, self.w.guids.DESELECT_ALL_ROWS)
            elif selected and not active_selection:
                self.guard(signature)
                self.navigate(table, self.w.guids.GOTO_ROW, self.w.wire.mk_gotorow())
        self.guard(signature)
        return self.current(table, strict_empty=True) == original, self.selection(table) == selected

    def single_rows(self, table, signature, *, cursor_only=False, stop_after=None):
        if self.flag(self.w.guids.CURRENT_ENABLE, table) is not True or self.flag(self.w.guids.CURRENT_MODE_IS_EDIT, table) is not False:
            raise RowsUnproven("Single-row traversal requires an enabled table outside row editing")
        self.guard(signature)
        original = self.current(table, strict_empty=True)
        selected = None if cursor_only else self.selection(table)
        if selected is not None and selected not in ([], [original]):
            raise RowsUnproven("The observed selection does not match the single-row model")
        deadline = getattr(self.w, "deadline", float("inf"))
        started = time.monotonic()
        prefix = (self.prefix_to_current(table, signature, original, (started+deadline)/2)
                  if original is not None else None)
        # Leave at least the measured duration of the route to the original row, plus a
        # guard allowance, for restoration. The wire deadline still bounds individual RPCs.
        scan_deadline = deadline - (time.monotonic() - started) - 2
        rows, reason = self.walk_rows(table, signature, scan_deadline, cursor_only=cursor_only, stop_after=stop_after)
        if not prefix and reason is None and rows.count(original) == 1:
            prefix = rows[:rows.index(original)+1]
        if prefix and ((reason is None and rows[:len(prefix)] != prefix)
                       or (reason == "requested_slice" and rows[:len(prefix)] != prefix[:len(rows)])):
            reason = "table_row_boundary_unverified"
        try:
            current_restored, selection_restored = self.restore_single_cursor(
                table, signature, prefix, original, selected)
        except RowsUnproven:
            current_restored, selection_restored = False, False
        self.guard(signature)
        return rows, reason, {
            "selection_changed": None if cursor_only else not selection_restored,
            "selection_restored": None if cursor_only else selection_restored,
            "current_row_restored": current_restored,
            "had_current_row": original is not None,
        }

    def project(self, row, columns):
        result = {}
        for name, col in columns.items():
            if col["title"] not in row:
                raise self.Rejected("Requested cell is unavailable: " + name)
            value = row[col["title"]]
            if value is not None and (not isinstance(value, str) or len(value) > 4096):
                raise self.Rejected("Requested cell is unsupported or exceeds limit: " + name)
            # Null is explicitly unavailable, never invented empty text.
            result[name] = value
        return result

    def describe(self, request, observed=None):
        table, columns, signature = self.resolve(request["table"], observed=observed)
        if "columns" not in request:
            inventory = [{key: col.get(key) for key in ("name", "title", "type")} for col in columns]
            if len(json.dumps(inventory, ensure_ascii=False).encode("utf-8")) > 65536:
                raise self.Rejected("Table column inventory exceeds 64 KiB; request exact columns")
            return {"name": request["table"], "scope": "column_inventory", "selection_changed": False,
                    "columns": inventory}
        if not self.modern_rows():raise self.Rejected("table_describe current-row observation requires platform 8.5.1; use native table_select for legacy selection")
        chosen = self.columns(columns, request["columns"])
        row = self.current(table)
        self.guard(signature)
        return {"name": request["table"], "columns": [{"name": n, "title": c["title"], "type": c.get("type")} for n,c in chosen.items()],
                "current_row": self.project(row, chosen) if row is not None else None,
                "bulk_requirement": "expected_form_and_synchronized_multi_row_model" if row is None else "requires_multi_selection",
                "scope": "current_row_only", "selection_changed": False}

    def bulk(self, table, signature, *, verify_empty=False):
        if not self.modern_rows():raise self.Rejected("Complete table read/add/set requires platform 8.5.1; legacy table_select uses bounded native search")
        if self.flag(self.w.guids.CURRENT_MODE_IS_EDIT, table) is not False:
            raise self.Rejected("Finish the existing row edit before table reading or selection")
        self.guard(signature)
        # Start with known empty selection: a no-op SelectAllRows on a single-selection
        # table must not masquerade as a complete one-row table.
        self.change_selection(table, self.w.guids.DESELECT_ALL_ROWS)
        self.verify_scope()
        before = self.w.wire.decode_rows(self.w.send(self.w.guids.GET_SELECTED_ROWS, table["key"],
                                                    middle=b"\xe0\x4b\x55", handle=table["handle"]))
        if before:
            raise self.Rejected("Could not establish empty table selection")
        self.change_selection(table, self.w.guids.SELECT_ALL_ROWS)
        self.verify_scope()
        rows = self.w.wire.decode_rows(self.w.send(self.w.guids.GET_SELECTED_ROWS, table["key"],
                                                  middle=b"\xe0\x4b\x55", handle=table["handle"]))
        self.change_selection(table, self.w.guids.DESELECT_ALL_ROWS)
        self.guard(signature)
        if not rows and verify_empty and self.verified_empty(table, signature):
            return []
        if not rows:
            raise RowsUnproven("No selected rows: empty and unavailable/single-selection tables cannot be distinguished")
        if len(rows) > 1000:
            raise self.Rejected("Table exceeds 1000-row scan limit")
        return rows

    def read_cell(self, table, col):
        raw = self.w.send(self.w.guids.GET_CELL_TEXT, table["key"], middle=self.w.wire.mk_cell(col["name"]), handle=table["handle"])
        decoded, text = self.w.wire.decode_cell_text(raw)
        if not decoded or text is None or len(text) > 4096:
            raise self.Rejected("Displayed cell text is unavailable; null does not prove empty text")
        return text

    def seek(self, table, columns, match, signature):
        self.w.dispatched = True  # Native read-kind navigation still changes UI state.
        self.w.send(self.w.guids.GOTO_FIRST_ROW, table["key"], middle=b"\xe1", handle=table["handle"])
        raw = self.w.send(self.w.guids.GOTO_ROW, table["key"],
                          middle=self.w.wire.mk_gotorow(fields=[(columns[n]["title"], v) for n,v in match.items()]),
                          handle=table["handle"], pad=self.w.wire.GOTOROW_PAD)
        if self.w.wire.decode_goto_row(raw) is not True:
            raise self.Rejected("Native row search did not confirm a match")
        row = self.current(table)
        if row is None or self.project(row, columns) != match:
            raise self.Rejected("Selected row differs from the exact criteria")
        self.guard(signature)
        return row

    def edit(self, table, columns, cells, signature, anchor):
        for name, value in cells.items():
            if anchor is None or self.current(table) != anchor:
                raise self.Rejected("Current row changed before cell input")
            col = columns[name]
            if col.get("type") not in {"InputField", "CheckBoxField"}:
                raise self.Rejected("Only ordinary InputField table cells support text input")
            for guid in (self.w.guids.CURRENT_VISIBLE, self.w.guids.CURRENT_ENABLE):
                if self.flag(guid, col) is not True:
                    raise self.Rejected("Cell is hidden or disabled")
            if self.flag(self.w.guids.CURRENT_READONLY, col) is not False:
                raise self.Rejected("Cell is read-only or its state is unknown")
            self.guard(signature)
            self.w.stage = "table.focus_cell"
            self.w.mutate(self.w.guids.ACTIVATE, col["key"], handle=col["handle"])
            self.w.stage = "table.current_cell"
            items = self.w.collection(self.w.guids.GET_CURRENT_ITEM, table["key"], middle=b"\xe0\x4b\x55")
            if not any((i["key"], i.get("handle")) == (col["key"], col["handle"]) for i in items):
                raise self.Rejected("Requested cell did not become current")
            mode = self.flag(self.w.guids.CURRENT_MODE_IS_EDIT, table)
            # CheckBoxField toggles directly on 8.5 and may never enter inline row editing.
            checkbox = col.get("type") == "CheckBoxField"
            if mode is False and not checkbox:
                self.w.mutate(self.w.guids.CHANGE_ROW, table["key"], handle=table["handle"])
            if mode is None or not checkbox and self.flag(self.w.guids.CURRENT_MODE_IS_EDIT, table) is not True:
                raise self.Rejected("Row edit was refused")
            self.guard(signature)
            if self.current(table) != anchor:
                raise self.Rejected("Current row changed while focusing or beginning cell edit")
            self.w.stage = "table.input_cell"
            if col.get("type") == "CheckBoxField":
                try: before = checked(self.read_cell(table, col))
                except ValueError as error: raise self.Rejected(str(error))
                self.guard(signature)
                items = self.w.collection(self.w.guids.GET_CURRENT_ITEM, table["key"], middle=b"\xe0\x4b\x55")
                if not any((i["key"], i.get("handle")) == (col["key"], col["handle"]) for i in items) or self.current(table) != anchor:
                    raise self.Rejected("Current row/cell changed while reading checkbox state")
                self.guard(signature)
                if before != value: self.w.mutate(self.w.guids.SET_CHECK, col["key"], handle=col["handle"])
            else:
                self.w.mutate(self.w.guids.INPUT_TEXT if value else self.w.guids.CLEAR, col["key"],
                              self.w.wire.mk_input_text(value) if value else b"", col["handle"])
            self.w.stage = "table.finish_row_edit"
            self.guard(signature)
            if not checkbox or self.flag(self.w.guids.CURRENT_MODE_IS_EDIT, table) is True:
                self.w.mutate(self.w.guids.END_EDIT_ROW, table["key"], b"\xe1", table["handle"])
            self.guard(signature)
            expected = dict(anchor)
            displayed = self.read_cell(table, col)
            if col.get("type") == "CheckBoxField":
                try: verified = checked(displayed) == value
                except ValueError: verified = False
            else: verified = displayed == value
            expected[col["title"]] = displayed
            if not verified or self.flag(self.w.guids.CURRENT_MODE_IS_EDIT, table) is not False or self.current(table) != expected:
                raise self.Rejected("Row/cell changed after EndEdit; inspect partial changes")
            anchor = expected
        return anchor

    def activate_row(self, table, columns, row, match, signature, result):
        # CHOOSE_ROW is native row activation, not a read-only reference lookup.
        # A choice form can select a value/close; application handlers may execute.
        self.guard(signature)
        if self.flag(self.w.guids.CURRENT_ENABLE, table) is not True:
            raise self.Rejected("Table is disabled or its state is unknown")
        if self.flag(self.w.guids.CURRENT_MODE_IS_EDIT, table) is not False:
            raise self.Rejected("Finish row editing before native row activation")
        try:
            current = self.required_current(table) if self.modern_rows() else self.selected_current(table)
        except RowsUnproven:
            self.guard(signature)
            return dict(result, success=False, postcondition_verified=False,
                        reason="current_row_unproven", data_changed=False)
        if current != row or self.project(current, {n:columns[n] for n in match}) != match:
            raise self.Rejected("Target row changed before native row activation")
        self.guard(signature)
        self.w.stage = "table.choose_row"
        self.w.mutate(self.w.guids.CHOOSE_ROW, table["key"], handle=table["handle"])
        return dict(result, success=True, postcondition_verified=False, row=self.project(row, columns),
                    row_activation_acknowledged=True, command_semantics="choose_row", data_changed=None)

    @staticmethod
    def row_inventory(rows):
        return Counter(json.dumps(row, sort_keys=True, ensure_ascii=False) for row in rows)

    def added_descriptor(self, before, after, current):
        added = after - before
        if before - after or sum(added.values()) != 1 or current is None:
            return False
        key = json.dumps(current, sort_keys=True, ensure_ascii=False)
        return added[key] == 1 and after[key] == 1

    def read_rows(self, table, columns, signature, request, result):
        selection = request.get("_selection_mode")
        self.w.stage = "table_read.before_rows"
        if not self.modern_rows():
            raise self.Rejected("Table read requires platform 8.5.1")
        if request.get("read_mode") != "cursor" and selection not in {"SINGLE_ROW", "MULTI_ROW"} and self.current(table) is None:
            self.guard(signature)
            return dict(result, success=False, postcondition_verified=False, data_changed=False,
                        reason="table_current_row_unavailable", stage="table_read.before_rows",
                        complete=False, row_count=None, selection_changed=False,
                        message="No current row. Supply the exact expected_form on a synchronized EQUAL project so the table selection mode can be verified.")
        complete = False
        cursor = {}
        try:
            if request.get("read_mode") == "cursor":
                result["read_mode"] = "cursor"
                stop = None
                if not request.get("row_match") and "expect_count" not in request:
                    stop = int(request.get("offset", 0)) + int(request.get("max_rows", 10))
                native_rows, reason, cursor = self.single_rows(table, signature, cursor_only=True, stop_after=stop)
            elif selection == "SINGLE_ROW":
                native_rows, reason, cursor = self.single_rows(table, signature)
            else:
                native_rows = self.bulk(table, signature, verify_empty=selection == "MULTI_ROW")
                reason = None
            complete = reason is None
        except RowsUnproven as error:
            self.guard(signature)
            return dict(result, success=False, postcondition_verified=False, data_changed=False,
                        reason="table_rows_unavailable", stage="table_read.rows",
                        complete=False, row_count=None,
                        selection_changed=None if request.get("read_mode") == "cursor" else self.w.dispatched,
                        message=str(error) + ". Observe the active table and supply exact expected_form on an EQUAL project.")
        match = request.get("row_match", {})
        projected = (self.project(row, columns) for row in native_rows)
        matches = [row for row in projected if all(row[name] == value for name, value in match.items())]
        offset, limit = int(request.get("offset", 0)), int(request.get("max_rows", 10))
        selected = [{name: row[name] for name in request["columns"]} for row in matches[offset:offset+limit]]
        if len(json.dumps(selected, ensure_ascii=False).encode("utf-8")) > 65536:
            raise self.Rejected("Requested table slice exceeds 64 KiB; request fewer rows/columns")
        result.update(rows=selected, returned_rows=len(selected),
                      row_count=len(matches) if complete else None, complete=complete,
                      truncated=not complete or offset+limit<len(matches), data_changed=False)
        result.update(cursor)
        if not complete and reason != "requested_slice":
            message = {
                "table_row_scan_limit": "The scan stopped at the 1000-row limit.",
                "table_row_scan_budget": "The scan stopped to leave time to restore the original cursor.",
                "table_row_boundary_unverified": "Native navigation could not establish the end of the table.",
            }[reason]
            return dict(result, success=False, postcondition_verified=False, reason=reason, stage="table_read.rows",
                        message=message + " Returned rows are a partial observation. Inspect the table before using the result.")
        verified = "expect_count" in request or "expect_rows" in request
        passed = request.get("expect_count", len(matches)) == len(matches)
        if "expect_rows" in request:
            passed = passed and self.row_inventory(selected) == self.row_inventory(request["expect_rows"])
        restored = not cursor or ((request.get("read_mode") == "cursor" or cursor["selection_restored"])
                                  and (cursor["current_row_restored"] or not cursor["had_current_row"]))
        if not restored:
            result.update(reason="table_read_selection_unrestored", stage="table_read.restore_cursor",
                          message="Rows were read, but the original current row or selection could not be restored. Observe the current form before another action.")
        return dict(result, success=passed and restored, postcondition_verified=verified and passed and restored)

    def add_row(self, table, columns, cells, signature, result, selection_mode):
        self.w.stage = "table_add.before_rows"
        if self.flag(self.w.guids.CURRENT_MODE_IS_EDIT, table) is not False:
            raise self.Rejected("Finish existing row editing before adding a row")
        try:
            before = self.row_inventory(self.bulk(table, signature, verify_empty=True))
        except RowsUnproven:
            return dict(result, success=False, postcondition_verified=False,
                        reason="table_add_baseline_unavailable", stage="table_add.before_rows",
                        message="The initial rows cannot be verified. ADD_ROW and cell input were not sent. Observe the active table and its edit state first.",
                        complete=False, row_count=None, add_dispatched=False, data_changed=False)
        if not before and selection_mode != "MULTI_ROW":
            return dict(result, success=False, postcondition_verified=False,
                        reason="table_add_empty_requires_multi_row", stage="table_add.before_rows",
                        message="Adding to an empty table requires verified MultiRow selection. Supply exact expected_form on a synchronized EQUAL project. ADD_ROW and cell input were not sent.",
                        complete=True, row_count=0, add_dispatched=False, data_changed=False)
        self.w.stage = "table_add.activate"
        self.w.mutate(self.w.guids.ACTIVATE, table["key"], handle=table["handle"])
        self.guard(signature)
        self.w.stage = "table_add.dispatch"
        evidence = self.w.table_add_evidence = dict(result, before_row_count=before.total(),
                                                   phase="dispatch", add_dispatched=None,
                                                   data_changed=None, complete=False)
        self.w.mutate(self.w.guids.ADD_ROW, table["key"], handle=table["handle"])
        evidence.update(add_dispatched=True, add_acknowledged=True, phase="finish_initial_edit")
        self.w.stage = "table_add.finish_initial_edit"
        self.guard(signature)
        if self.flag(self.w.guids.CURRENT_MODE_IS_EDIT, table) is True:
            self.w.mutate(self.w.guids.END_EDIT_ROW, table["key"], b"\xe1", table["handle"])
            self.guard(signature)
            if self.flag(self.w.guids.CURRENT_MODE_IS_EDIT, table) is not False:
                evidence["reason"] = "table_add_edit_still_open"
                raise self.Rejected("The new-row editor is still open. Check for required fields or an application message. No requested cell input was sent.")
        self.w.stage = "table_add.after_insert"
        evidence["phase"] = "after_insert"
        try:
            after = self.row_inventory(self.bulk(table, signature, verify_empty=True))
        except RowsUnproven:
            raise self.Rejected("Rows could not be read after ADD_ROW. Inspect the original operation before any further action.")
        current = self.current(table)
        self.guard(signature)
        evidence["visible_rows_changed"] = after != before
        evidence["data_changed"] = True if after != before else None
        evidence["last_observed_row_count"] = after.total()
        if after == before:
            evidence["reason"] = "table_add_no_visible_change"
            raise self.Rejected("ADD_ROW was acknowledged, but the observed rows stayed the same. Check the original result, active filters and validation messages. No cell input was sent.")
        if not self.added_descriptor(before, after, current):
            evidence["reason"] = "table_add_unexpected_row_change"
            raise self.Rejected("The rows changed, but the change does not prove one distinct new current row. No requested cell input was sent.")
        evidence.update(insertion_observed=True, phase="edit_cells")
        final_row = self.edit(table, columns, cells, signature, current)
        self.w.stage = "table_add.final_rows"
        evidence["phase"] = "final_rows"
        try:
            final = self.row_inventory(self.bulk(table, signature))
        except RowsUnproven:
            raise self.Rejected("The final rows could not be read. One new row was observed before cell input. Inspect the original operation before further action.")
        evidence["last_observed_row_count"] = final.total()
        if not self.added_descriptor(before, final, final_row) or self.current(table) != final_row:
            evidence["reason"] = "table_add_unexpected_final_rows"
            raise self.Rejected("The final rows or current row do not establish that exactly the intended row and values were added.")
        self.guard(signature)
        actual = self.project(final_row, columns)
        for name, col in columns.items():
            if col.get("type") == "CheckBoxField":
                try:
                    actual[name] = checked(actual[name])
                except ValueError:
                    actual[name] = None
        if actual != cells:
            evidence["reason"] = "table_add_values_unverified"
            raise self.Rejected("The final cell values do not match the request. Inspect the change before further action.")
        evidence.update(complete=True, row_count=final.total(), cells=actual, add_dispatched=True, phase="verified")
        return dict(evidence, success=True, postcondition_verified=True)

    def run(self, request, snapshot=None, *, observed=None):
        if request.get("action") == "table_open":
            for name in ("expected_form", "target_form"):
                if not isinstance(request.get(name), str) or not request[name].strip() or len(request[name]) > 1024:
                    raise self.Rejected("table_open requires exact bounded " + name)
            if request["expected_form"] == request["target_form"]:
                raise self.Rejected("table_open requires a different target form")
        table, available, signature = self.resolve(request["table"], snapshot, observed=observed)
        action = request["action"]
        match, cells = request.get("row_match", {}), request.get("cells", {})
        if any(value == "" for value in cells.values()):
            raise self.Rejected("Empty table-cell writes cannot be reliably verified in this stage")
        names = list(dict.fromkeys(request.get("columns", []) + list(match) + list(cells)))
        columns = self.columns(available, names)
        if action in {"table_add", "table_set"}:
            if self.flag(self.w.guids.CURRENT_ENABLE, table) is not True or self.flag(self.w.guids.CURRENT_READONLY, table) is not False:
                raise self.Rejected("Table is disabled or read-only")
            # Validate every target before any row/data change.
            for name in cells:
                col = columns[name]
                if (col.get("type") == "CheckBoxField" and type(cells[name]) is not bool or col.get("type") == "InputField" and not isinstance(cells[name], str) or col.get("type") not in {"InputField", "CheckBoxField"}) or self.flag(self.w.guids.CURRENT_VISIBLE,col) is not True or self.flag(self.w.guids.CURRENT_ENABLE,col) is not True or self.flag(self.w.guids.CURRENT_READONLY,col) is not False:
                    raise self.Rejected("Requested column is unavailable for input: " + name)
        selection = request.get("_selection_mode")
        if action == "table_set" and self.modern_rows() and (
                selection == "SINGLE_ROW" or selection != "MULTI_ROW" and self.current(table) is None):
            self.guard(signature)
            return dict(name=request["table"], success=False, postcondition_verified=False,
                        reason="table_single_selection" if selection == "SINGLE_ROW" else "table_current_row_unavailable", complete=False, row_count=None,
                        scope="current_filters_selectable_rows", selection_changed=False, data_changed=False,
                        message=("Bulk read and edit require multiple selection. EDT specifies single-row selection."
                                 if selection == "SINGLE_ROW" else
                                 "No current row. Supply exact expected_form for an EQUAL project with a flat MultiRow table."))
        result = {"name": request["table"], "selection_changed": True, "scope": "current_filters_selectable_rows"}
        if action == "table_open":
            result.update(row_activation_acknowledged=False, command_semantics="choose_row", data_changed=None)
        if action == "table_read":
            return self.read_rows(table, columns, signature, request, result)
        if action in {"table_select", "table_open"}:
            try:
                row,reason=self.native_select(table,columns,match,signature,open_row=action == "table_open")
                if reason:return dict(result,success=False,postcondition_verified=False,reason=reason,data_changed=False)
            except RowsUnproven:
                if not self.modern_rows():return dict(result,success=False,postcondition_verified=False,reason="row_uniqueness_unproven",complete=False,data_changed=False)
                # Modern clients can prove a singleton with an empty-selection bulk read.
                # This continuation is only after fully decoded replies, never after an RPC error.
            else:
                if action == "table_open":
                    return self.activate_row(table, columns, row, match, signature, result)
                return dict(result,success=True,postcondition_verified=True,row=self.project(row,columns),data_changed=False)
        if action != "table_add":
            try:
                rows = [self.project(row, columns) for row in self.bulk(table, signature)]
            except RowsUnproven:
                return dict(result,success=False,postcondition_verified=False,reason="table_rows_unproven",complete=False,row_count=None,data_changed=False)
            matches = [row for row in rows if all(row[n] == v for n,v in match.items())]
            if len(matches) != 1:
                return dict(result,success=False,postcondition_verified=False,reason="row_not_found" if not matches else "ambiguous_row",match_count=len(matches),data_changed=False)
            current = self.seek(table, {n:columns[n] for n in match}, match, signature)
            if action in {"table_select", "table_open"}:
                try:
                    selected_row = current if action == "table_open" else self.selected_current(table)
                except RowsUnproven:
                    self.guard(signature)
                    return dict(result, success=False, postcondition_verified=False,
                                reason="row_uniqueness_unproven", complete=False, data_changed=False)
                selected=self.project(selected_row,columns)
                self.guard(signature)
                if selected!=matches[0]:raise self.Rejected("Selected row changed after full-table uniqueness check")
                if action == "table_open":
                    return self.activate_row(table, columns, selected_row, match, signature, result)
                return dict(result,success=True,postcondition_verified=True,row=selected,data_changed=False)
        else:
            return self.add_row(table, columns, cells, signature, result, selection)
        anchor = self.current(table)
        if action == "table_set" and (anchor is None or self.project(anchor, {n:columns[n] for n in match}) != match):
            raise self.Rejected("Target row changed before editing")
        self.edit(table, columns, cells, signature, anchor)
        # Read back all cells together after the final edit (handlers can alter earlier cells).
        actual = {n:self.read_cell(table,columns[n]) for n in cells}
        for n in cells:
            if columns[n].get("type") == "CheckBoxField":
                try: actual[n] = checked(actual[n])
                except ValueError: actual[n] = None
        return dict(result,success=actual==cells,postcondition_verified=actual==cells,cells=actual,data_changed=True)
