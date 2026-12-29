# SPDX-License-Identifier: AGPL-3.0-only
"""Transport boundaries with a fake wire, no 1C and no input on the desktop."""
import importlib.util
from pathlib import Path
import sys
import types
import unittest
from unittest.mock import patch
sys.dont_write_bytecode = True
path = Path(__file__).parents[2] / "bundles/com.codepilot1c.core/resources/test-client/worker.py"
spec = importlib.util.spec_from_file_location("direct_worker", path)
module = importlib.util.module_from_spec(spec)
spec.loader.exec_module(module)

class Fake(module.Worker):
    def __init__(self):
        super().__init__()
        self.title = "Card"
        self.key = "SecondaryFrame[owned]"
        self.effects = 0
        self.lose = False
        self.client = types.SimpleNamespace(close=lambda: None)
        self.guids = types.SimpleNamespace(CLICK="click", CLOSE="close", EXECUTE_COMMAND="open")
        self.wire = types.SimpleNamespace(mk_command=lambda x: x)
        self.snapshots["owned"] = {"signature": (self.key, "form-handle", self.title), "elements": self.elements(None)}
    def identity(self):
        if self.broken: raise module.Rejected("Broken")
    def form(self):
        return ({"key": self.key}, {"handle": "form-handle"}, {"title": self.title, "form_name": "Catalog.Items.Object"})
    def elements(self, form):
        return [{"key": self.key + ".Button[Save]", "handle": "owned-button", "name": "Save", "class": "Button"}]
    def mutate(self, *args, **kwargs):
        self.dispatched = True
        self.effects += 1
        if self.lose: raise OSError("reply lost after effect")
    def capture(self, request):
        return {"success": True, "window": {"title": self.title}, "values": {}}

class LargeFormProbe(module.Worker):
    def __init__(self):
        super().__init__()
        self.client = types.SimpleNamespace()
        self.guids = types.SimpleNamespace(GET_CHILD_OBJECTS="children", EXECUTE_COMMAND="open",
                CLICK="click", CURRENT_VISIBLE="visible", CURRENT_ENABLE="enabled",
                GET_CURRENT_PAGE="current_page", ACTIVATE="activate")
        self.wire = types.SimpleNamespace(mk_command=lambda x: x, decode_bool=lambda x: x,
                decode_collection=lambda value, parent: value)
        self.screen = "Start"
        self.form_key = "window.ManagedForm[card]"
        self.calls, self.effects = [], []
        self.button_handle = "contacts-button"
        self.active_page = True
        self.button_enabled = True
        self.ambiguous = False
        self.wrong_dialog = False

    def form(self):
        if self.screen != "Card":
            return {"key": self.screen}, {"handle": self.screen, "key": self.screen}, {
                "title": self.screen, "form_name": "Fixture." + self.screen}
        return {"key": "window"}, {"handle": "card", "key": self.form_key}, {
            "title": "Card", "form_name": "Fixture.Card"}

    def identity(self):
        pass

    def item(self, name, cls, kind=None, handle=None):
        return {"key": f"{self.form_key}.{cls}[{name}]", "name": name, "handle": handle or name,
                "class": cls, "type": kind}

    def collection(self, guid, parent, middle=None):
        self.calls.append(parent)
        if parent == self.form_key:
            return [self.item("Tabs", "Group", "Pages")] + [
                self.item(f"Filler{n}", "EditField", "InputField") for n in range(230)]
        if parent.endswith("[Tabs]"):
            return [self.item("Main", "Group", "Page"), self.item("Other", "Group", "Page")]
        if parent.endswith("[Main]"):
            items = [self.item("ProbeField", "EditField", "InputField"),
                     self.item("LaunchContacts", "Button", "UsualButton", self.button_handle)]
            if self.ambiguous:
                items.append(self.item("LaunchContacts", "Button", "UsualButton", "duplicate"))
            return items
        return []

    def value(self, item):
        return "owned-value"

    def send(self, guid, key=None, kind="read", middle=b"", handle=None):
        if guid == "current_page":
            return [self.item("Main" if self.active_page else "Other", "Group", "Page")]
        if guid == "enabled":
            return self.button_enabled
        if guid == "visible":
            return True
        raise AssertionError(guid)

    def mutate(self, guid, key, middle=b"", handle=None):
        self.dispatched = True
        self.effects.append((guid, key, handle))
        if guid == "activate":
            self.active_page = handle == "Main"
            return
        self.screen = "Card" if guid == "open" else "Wrong" if self.wrong_dialog else "Contacts"


class ChoiceWindowProbe(module.Worker):
    def __init__(self):
        super().__init__()
        self.client = types.SimpleNamespace(close=lambda: None)
        self.wire = types.SimpleNamespace()
        self.guids = types.SimpleNamespace(GET_CHILD_OBJECTS="children")
        self.active = ("source", "source-h", "Fixture.Source")
        self.windows = ["source"]
        self.window_handles = {}

    def identity(self):
        pass

    def form(self):
        key, handle, name = self.active
        return {"key":key,"handle":self.window_handles.get(key, key+"-window")}, {"key":key+".form","handle":handle}, {"title":name,"form_name":name}

    def collection(self, guid, parent=None):
        assert parent is None
        return [{"class":"SecondaryFrame","key":key,"handle":self.window_handles.get(key, key+"-window")}
                for key in self.windows]


class ChoiceWindowContract(unittest.TestCase):
    def pending(self, w):
        w.current_operation_id = "original"
        w.pending_choice = w.choice_context(("source","source-h"), "Fixture.Choice")
        w.mutations_blocked = True

    def reconcile(self,w,operation="original"):
        return w.handle(dict(operation="choice_reconcile",blocking_operation_id=operation,wait_timeout_ms=0))

    def test_original_ack_can_be_resolved_after_target_appears_without_a_tree_read(self):
        w=ChoiceWindowProbe()
        self.pending(w)
        self.assertFalse(self.reconcile(w)["success"])
        self.assertTrue(w.mutations_blocked)
        w.windows.append("choice")
        w.active=("choice","choice-h","Fixture.Choice")
        bad=self.reconcile(w,"other")
        self.assertFalse(bad["success"])
        self.assertTrue(w.mutations_blocked)
        result=self.reconcile(w)
        self.assertTrue(result["success"])
        self.assertTrue(result["reconciled"])
        self.assertEqual(result["scope"],"active_window")
        self.assertFalse(w.mutations_blocked)
        self.assertFalse(w.dispatched)

    def test_competing_windows_while_source_active_permanently_block_reconciliation(self):
        w=ChoiceWindowProbe()
        self.pending(w)
        w.windows.extend(["other","choice"])
        self.assertTrue(self.reconcile(w)["conflicting_window"])
        w.windows.remove("other")
        w.active=("choice","choice-h","Fixture.Choice")
        self.assertTrue(self.reconcile(w)["conflicting_window"])
        self.assertTrue(w.mutations_blocked)
        self.assertFalse(w.dispatched)

    def test_replacing_a_single_observed_window_does_not_resolve(self):
        for same_key in (False, True):
            with self.subTest(same_key=same_key):
                w=ChoiceWindowProbe()
                self.pending(w)
                w.windows.append("choice")
                self.assertFalse(self.reconcile(w)["success"])
                self.assertEqual(w.pending_choice["candidate"],("choice","choice-window"))
                key = "choice" if same_key else "replacement"
                w.windows[-1]=key
                w.window_handles[key]="new-window"
                w.active=(key,"choice-h","Fixture.Choice")
                self.assertTrue(self.reconcile(w)["conflicting_window"])
                self.assertTrue(w.mutations_blocked)

    def test_preexisting_window_wrong_name_and_two_new_windows_cannot_resolve(self):
        for prior,new,name in ((["old"],[],"Fixture.Choice"),
                               ([],["old"],"Fixture.Unrelated"),
                               ([],["old","another"],"Fixture.Choice")):
            with self.subTest(prior=prior,new=new,name=name):
                w=ChoiceWindowProbe()
                w.windows.extend(prior)
                self.pending(w)
                w.windows.extend(new)
                w.active=("old","choice-h",name)
                result=self.reconcile(w)
                self.assertFalse(result["success"])
                self.assertTrue(result["conflicting_window"])
                self.assertTrue(w.mutations_blocked)

class LargeFormContract(unittest.TestCase):
    paths = [["Tabs", "Main", "ProbeField"], ["Tabs", "Main", "LaunchContacts"]]

    def run_action(self, worker, observed, action, **args):
        window = observed["window"]
        return worker.handle(dict(operation="action", action=action, snapshot_id=observed["snapshot_id"],
                                  expected_window=window["title"], expected_form=window["form_name"],
                                  wait_timeout_ms=0, **args))

    def test_large_target_read_limit_preserves_proven_open_and_client(self):
        worker = LargeFormProbe()
        start = worker.capture({"view": "windows"})
        opened = self.run_action(worker, start, "open", navigation_link="e1cib/app/Fixture",
                                 expect={"form": "Fixture.Card", "fields": {"ProbeField": "owned-value"}})
        self.assertFalse(opened["success"])
        self.assertTrue(opened["window_verified"])
        self.assertTrue(opened["action_dispatched"])
        self.assertFalse(opened["outcome_unknown"])
        self.assertFalse(worker.mutations_blocked)
        self.assertEqual(opened["state"],"postcondition_read_limited")
        self.assertEqual(worker.capture({"view":"values","element_paths":[self.paths[0]],
                                         "fields":["ProbeField"]})["values"], {"ProbeField":"owned-value"})

    def test_large_target_exact_caption_without_form_preserves_client(self):
        w=LargeFormProbe()
        opened=self.run_action(w,w.capture({"view":"windows"}),"open",
                               navigation_link="e1cib/app/Fixture",
                               expect={"window":"Card","fields":{"ProbeField":"owned-value"}})
        self.assertEqual(opened["state"],"postcondition_read_limited")
        self.assertTrue(opened["window_verified"])
        self.assertFalse(opened["outcome_unknown"])
        self.assertFalse(w.mutations_blocked)
        self.assertEqual(w.capture({"view":"windows"})["window"]["title"],"Card")

    def test_large_target_wrong_or_ambiguous_caption_preserves_barrier(self):
        for ambiguous in (False,True):
            with self.subTest(ambiguous=ambiguous):
                w=LargeFormProbe()
                original=w.form
                def form():
                    if ambiguous and w.screen=="Card":
                        raise module.Rejected("Ambiguous active TestClient window")
                    return original()
                w.form=form
                opened=self.run_action(w,w.capture({"view":"windows"}),"open",
                                       navigation_link="e1cib/app/Fixture",
                                       expect={"window":"Card" if ambiguous else "Wrong",
                                               "fields":{"ProbeField":"owned-value"}})
                self.assertTrue(opened["outcome_unknown"])
                self.assertTrue(w.mutations_blocked)

    def test_opens_large_card_and_verifies_exact_contacts_form_without_full_tree(self):
        worker = LargeFormProbe()
        start = worker.capture({"view": "windows"})
        opened = self.run_action(worker, start, "open", navigation_link="e1cib/app/Fixture",
                                 expect={"form": "Fixture.Card"})
        self.assertTrue(opened["postcondition_verified"])
        self.assertEqual(worker.calls, [])
        self.assertEqual(opened["scope"], "active_window")
        broad = worker.handle({"operation": "observe", "view": "elements", "wait_timeout_ms": 0})
        self.assertFalse(broad["success"])
        self.assertFalse(broad["outcome_unknown"])
        self.assertEqual(broad["transport_state"], "usable")
        self.assertIn("exceeds 200", broad["message"])
        worker.calls.clear()
        selected = worker.capture({"view": "elements", "element_paths": self.paths, "fields": ["ProbeField"]})
        self.assertEqual(selected["values"], {"ProbeField": "owned-value"})
        self.assertEqual(selected["scope"], "exact_element_paths")
        self.assertEqual([item["name"] for item in selected["elements"]], ["ProbeField", "LaunchContacts"])
        self.assertEqual(len(worker.calls), 3)
        worker.calls.clear()
        result = self.run_action(worker, selected, "command", element="LaunchContacts",
                                 expect={"form": "Fixture.Contacts"})
        self.assertTrue(result["postcondition_verified"])
        self.assertEqual(len(worker.calls), 3)
        self.assertEqual([effect[0] for effect in worker.effects], ["open", "click"])

    def test_scope_refuses_changed_ambiguous_inactive_or_disabled_target_before_dispatch(self):
        for attribute, value in (("button_handle", "different"), ("ambiguous", True),
                                 ("active_page", False), ("button_enabled", False)):
            with self.subTest(attribute=attribute):
                worker = LargeFormProbe()
                worker.screen = "Card"
                selected = worker.capture({"view": "elements", "element_paths": self.paths})
                setattr(worker, attribute, value)
                result = self.run_action(worker, selected, "command", element="LaunchContacts")
                self.assertFalse(result["success"])
                self.assertFalse(result["action_dispatched"])
                self.assertFalse(result["outcome_unknown"])
                self.assertEqual(result["transport_state"], "usable")
                self.assertEqual(worker.effects, [])

    def test_scoped_page_switch_during_final_form_read_refuses_before_dispatch(self):
        worker = LargeFormProbe()
        worker.screen = "Card"
        selected = worker.capture({"view": "elements", "element_paths": self.paths})
        original_form = worker.form
        reads = 0
        def switch_page():
            nonlocal reads
            reads += 1
            if reads == 2:
                # Keep the same window and form handles while the final identity read runs.
                worker.active_page = False
            return original_form()
        with patch.object(worker, "form", side_effect=switch_page):
            failed = self.run_action(worker, selected, "command", element="LaunchContacts")
        self.assertFalse(failed["action_dispatched"])
        self.assertFalse(failed["outcome_unknown"])
        self.assertFalse(failed["mutation_blocked"])
        self.assertEqual(failed["transport_state"], "usable")
        self.assertIn("inactive page", failed["message"])
        self.assertEqual(worker.effects, [])

    def test_scoped_tab_switches_and_verifies_without_scanning_large_form(self):
        w = LargeFormProbe()
        w.screen = "Card"
        for changed in (True, False):
            snapshot = w.capture({"view": "elements", "element_paths": [["Tabs", "Other"]]})
            result = self.run_action(w, snapshot, "tab", element="Other")
            self.assertTrue(result["success"], result)
            self.assertTrue(result["postcondition_verified"])
            self.assertEqual(result["control"]["changed"], changed)
        self.assertEqual([effect[2] for effect in w.effects], ["Other"])

    def test_scoped_tab_checks_outer_page_and_rejects_replaced_owner(self):
        w = LargeFormProbe()
        w.screen = "Card"
        original = w.collection
        owner = w.item("Inner", "Group", "Pages")
        target = w.item("Details", "Group", "Page")
        def children(guid, parent, middle=None):
            if parent.endswith("[Main]"):
                return [owner]
            if parent == owner["key"]:
                return [target]
            return original(guid, parent, middle)
        with patch.object(w, "collection", side_effect=children):
            selected = w.capture({"view": "elements", "element_paths": [["Tabs", "Main", "Inner", "Details"]]})
            w.active_page = False
            denied = self.run_action(w, selected, "tab", element="Details")
            self.assertIn("inactive page", denied["message"])
            w.active_page = True
            owner["handle"] = "replacement"
            denied = self.run_action(w, selected, "tab", element="Details")
            self.assertIn("identity changed", denied["message"])
            self.assertEqual(w.effects, [])

    def test_scoped_tab_requires_confirmed_selection(self):
        w = LargeFormProbe()
        w.screen = "Card"
        selected = w.capture({"view": "elements", "element_paths": [["Tabs", "Other"]]})
        with patch.object(w, "mutate") as activate:
            result = self.run_action(w, selected, "tab", element="Other")
        activate.assert_called_once()
        self.assertFalse(result["success"])
        self.assertFalse(result["control"]["state_verified"])

    def test_scope_advertises_only_actions_supported_by_that_snapshot(self):
        worker = LargeFormProbe()
        worker.screen = "Card"
        selected = worker.capture({"view": "elements", "element_paths": self.paths + [["Tabs","Main"]]})
        actions = {item["name"]: item["potential_actions"] for item in selected["elements"]}
        self.assertEqual(actions, {"ProbeField": ["input"], "LaunchContacts": ["command"], "Main": ["tab"]})
        self.assertIn("tab", worker.public_element(worker.item("Main","Group","Page"))["potential_actions"])
        failure = self.run_action(worker, selected, "activate", element="LaunchContacts")
        self.assertFalse(failure["action_dispatched"])
        self.assertEqual(failure["transport_state"], "usable")

    def test_window_only_snapshot_and_scoped_value_assertion_are_rejected_before_effect(self):
        worker = LargeFormProbe()
        worker.screen = "Card"
        window = worker.capture({"view": "windows"})
        failed = self.run_action(worker, window, "command", element="LaunchContacts")
        self.assertEqual(failed["reason"], "element_snapshot_required")
        self.assertFalse(failed["action_dispatched"])
        self.assertEqual(worker.calls, [])
        failed = self.run_action(worker, window, "table_read", table="Lines", columns=["Code"])
        self.assertEqual(failed["reason"], "element_snapshot_required")
        self.assertEqual(worker.calls, [])
        selected = worker.capture({"view": "values", "fields": ["ProbeField"], "element_paths": self.paths})
        failed = self.run_action(worker, selected, "command", element="LaunchContacts",
                                 expect={"fields": {"ProbeField": "old"}})
        self.assertIn("window/form conditions", failed["message"])
        self.assertFalse(failed["action_dispatched"])
        self.assertFalse(failed["outcome_unknown"])
        self.assertFalse(worker.mutations_blocked)
        self.assertEqual(worker.effects, [])

    def test_exact_target_mismatch_after_click_preserves_mutation_barrier(self):
        worker = LargeFormProbe()
        worker.screen = "Card"
        selected = worker.capture({"view": "elements", "element_paths": self.paths})
        worker.wrong_dialog = True
        result = self.run_action(worker, selected, "command", element="LaunchContacts",
                                 expect={"form": "Fixture.Contacts"})
        self.assertFalse(result["success"])
        self.assertTrue(result["action_dispatched"])
        self.assertTrue(result["outcome_unknown"])
        self.assertTrue(result["mutation_blocked"])
        self.assertEqual(result["transport_state"], "usable")
        self.assertEqual(worker.capture({"view": "windows"})["window"]["form_name"], "Fixture.Wrong")
        self.assertFalse(self.run_action(worker, selected, "command", element="LaunchContacts")["action_dispatched"])
        self.assertEqual(len(worker.effects), 1)


class Contract(unittest.TestCase):
    def table_open(self, **args):
        return dict(operation="action",action="table_open",table="Rows",row_match={"Code":"B"},expected_window="Card",expected_form="Catalog.Items.Object",target_form="Catalog.Items.Target",snapshot_id="owned",wait_timeout_ms=0,**args)
    def opened(self,w,signature=("new-window","new-form","Target"),form_name="Catalog.Items.Target",success=True):
        w.snapshots["destination"]={"signature":signature}
        return dict(success=success,snapshot_id="destination",window={"title":"Target","form_name":form_name},values={})
    def test_inline_help_refuses_duplicate_titles_even_for_hidden_fields(self):
        w=Fake()
        original=dict(name="Code", key="field", handle="one", title="Caption", type="InputField")
        duplicate=dict(original, name="Hidden", key="hidden", handle="two", title="Caption:", visible=False)
        w.snapshots["owned"]["elements"]=[original]
        args=dict(operation="action",action="field_help_open",element="Code",snapshot_id="owned",
                  expected_window="Card",expected_form="Catalog.Items.Object")
        with patch.object(w,"elements",return_value=[original,duplicate]), \
             patch.object(module.WindowEngine,"open_field_help") as help:
            result=w.handle(args)
            self.assertFalse(result["action_dispatched"])
            self.assertIn("unique visible",result["message"])
            help.assert_not_called()

    def test_table_open_requires_changed_target_form_snapshot(self):
        w=Fake()
        with patch.object(module.TableEngine,"run",side_effect=lambda *a,**k:dict(success=True,postcondition_verified=False,row_activation_acknowledged=True)),patch.object(w,"wait_capture",side_effect=lambda *a,**k:self.opened(w)):
            result=w.handle(self.table_open());self.assertTrue(result["success"]);self.assertTrue(result["postcondition_verified"]);self.assertTrue(result["table"]["target_form_verified"])
    def test_table_open_same_identity_wrong_target_or_choice_close_blocks_replay(self):
        for signature,name,passed in [(('SecondaryFrame[owned]','form-handle','Other'),'Catalog.Items.Target',True),(('new','new','Other'),'Catalog.Items.Other',True),(('owner','owner','Owner'),'Owner',False)]:
            w=Fake()
            def choose(*a,**k):w.dispatched=True;return dict(success=True,postcondition_verified=False)
            with patch.object(module.TableEngine,"run",side_effect=choose),patch.object(w,"wait_capture",side_effect=lambda *a,**k:self.opened(w,signature,name,passed)):
                result=w.handle(self.table_open())
            self.assertFalse(result['success']);self.assertTrue(result['outcome_unknown']);self.assertTrue(result['mutation_blocked']);self.assertEqual(result['transport_state'],'usable')
            self.assertFalse(w.handle(self.table_open())['success'])
    def test_choose_wire_action_commit_once_and_commit_timeout_is_not_replayed(self):
        for lose in [False,True]:
            w=Fake();calls=[]
            def send(guid,key=None,kind='read',middle=b'',handle=None):
                calls.append((guid,kind));w.dispatched=True
                if lose and kind=='commit':raise TimeoutError('lost commit reply')
            w.send=send
            def choose(*args):module.Worker.mutate(w,'CHOOSE_ROW','table',handle='owned');return dict(success=True,postcondition_verified=False)
            with patch.object(module.TableEngine,'run',side_effect=choose),patch.object(w,'wait_capture',side_effect=lambda *a,**k:self.opened(w)):
                result=w.handle(self.table_open())
            self.assertEqual(calls,[('CHOOSE_ROW','action'),('CHOOSE_ROW','commit')])
            if lose:
                self.assertTrue(result['outcome_unknown']);self.assertTrue(result['mutation_blocked']);self.assertFalse(w.handle(self.table_open())['success']);self.assertEqual(len(calls),2)
            else:self.assertTrue(result['success'])
    def test_listener_preflight_never_connects_or_dispatches(self):
        worker=module.Worker()
        with patch.object(module,"port_owner",return_value=123):
            result=worker.handle(dict(action="listener",port=4242,pid=123))
        self.assertTrue(result["listening"])
        self.assertFalse(result["action_dispatched"])
        self.assertIsNone(worker.client)
    def test_unready_listener_is_safe_to_observe_without_handshake(self):
        worker=module.Worker()
        with patch.object(module,"port_owner",side_effect=module.Rejected("no owned listener")):
            result=worker.handle(dict(action="listener",port=4242,pid=123))
        self.assertTrue(result["success"])
        self.assertFalse(result["listening"])
        self.assertFalse(result["action_dispatched"])
        self.assertIsNone(worker.client)

    def request(self, **kw):
        return dict(operation="action", action="command", element="Save", expected_window="Card", snapshot_id="owned", **kw)
    def test_button_command_traverses_elements_only_once(self):
        worker = Fake()
        with patch.object(worker, "elements", wraps=worker.elements) as elements:
            result = worker.handle(self.request())
        self.assertTrue(result["success"])
        self.assertEqual(elements.call_count, 1)
        self.assertEqual(worker.effects, 1)
    def test_decoration_command_reuses_resolved_element_tree(self):
        worker = Fake()
        item = {"key":"label", "handle":"label-handle", "name":"Save", "class":"Decoration", "type":"Label"}
        worker.snapshots["owned"]["elements"] = [item]
        with patch.object(worker, "elements", return_value=[item]) as elements, patch.object(module.ControlEngine, "run", return_value={"state_verified":False,"verification":"ack_only_requires_explicit_expect"}) as run:
            result = worker.handle(self.request())
        self.assertTrue(result["success"])
        self.assertEqual(elements.call_count, 1)
        self.assertEqual(run.call_args.args[2], [item])
    def test_complete_negative_action_reply_keeps_transport_but_blocks_unknown_mutation(self):
        worker=Fake();worker.client.send_cmd=lambda *a,**k:{"ok":False};worker.send=module.Worker.send.__get__(worker)
        worker.mutate=lambda *a,**k:worker.send("toggle",kind="action")
        result=worker.handle(self.request())
        self.assertFalse(result["success"]);self.assertTrue(result["outcome_unknown"]);self.assertEqual(result["transport_state"],"usable");self.assertTrue(result["mutation_blocked"])
    def test_calendar_scalar_getter_is_rejected_before_wire(self):
        worker=module.Worker();worker.send=lambda *a,**k: (_ for _ in ()).throw(AssertionError("No unsupported getter probe"))
        with self.assertRaises(module.Rejected):worker.value({"type":"CalendarField","name":"Calendar"})
        self.assertFalse(worker.dispatched)
    def test_calendar_window_only_does_not_verify_date(self):
        worker=Fake();worker.postcondition=lambda request:{"success":True,"values":{}}
        control={"state_verified":False,"verification":"date_command_ack_only_requires_explicit_expect"}
        with patch.object(module.ControlEngine,"run",return_value=control):
            out=worker.handle(dict(operation="action",action="set_date",element="Save",date="2026-02-28",expected_window="Card",snapshot_id="owned",expect={"window":"Card"}))
        self.assertTrue(out["success"]);self.assertFalse(out["postcondition_verified"])
    def test_choice_read_variant_is_observational(self):
        worker = module.Worker();worker.client = types.SimpleNamespace(send_cmd=lambda *a, **k: {"ok":False});worker.wire=types.SimpleNamespace()
        with self.assertRaises(module.ReadNotReady):worker.send("choices",kind="read818")
        self.assertFalse(worker.dispatched)
    def test_failed_intrinsic_control_state_never_marks_postcondition_verified(self):
        worker = Fake()
        result = {"name":"Save","state_verified":False,"verification":"exact_display_value"}
        with patch.object(module.ControlEngine,"run",return_value=result):
            out=worker.handle(dict(operation="action",action="activate",element="Save",expected_window="Card",snapshot_id="owned",expect={"window":"Card"}))
        self.assertFalse(out["success"]);self.assertFalse(out["postcondition_verified"])
    def test_stale_form_never_dispatches(self):
        worker = Fake(); worker.key = "SecondaryFrame[replacement]"
        result = worker.handle(self.request())
        self.assertFalse(result["success"]); self.assertFalse(result["outcome_unknown"]); self.assertEqual(worker.effects, 0)
    def test_wrong_window_never_dispatches(self):
        worker = Fake(); worker.title = "Other card"
        self.assertFalse(worker.handle(self.request())["success"]); self.assertEqual(worker.effects, 0)
    def test_transport_loss_is_unknown_and_broken(self):
        worker = Fake(); worker.lose = True
        result = worker.handle(self.request())
        self.assertTrue(result["outcome_unknown"]); self.assertTrue(worker.broken); self.assertEqual(worker.effects, 1)
        self.assertFalse(worker.handle(self.request())["success"]); self.assertEqual(worker.effects, 1)
    def test_batch_stops_on_postcondition_failure(self):
        worker = Fake(); first = dict(action="command", element="Save", expected_window="Card", expect={"window": "Changed"})
        result = worker.handle(dict(operation="batch", snapshot_id="owned", expected_window="Card", steps=[first, first]))
        self.assertFalse(result["success"]); self.assertEqual(worker.effects, 1); self.assertEqual(len(result["results"]), 1)
    def test_batch_unknown_does_not_replay_or_run_next_step(self):
        worker = Fake(); worker.lose = True; step = dict(action="command", element="Save", expected_window="Card")
        result = worker.handle(dict(operation="batch", snapshot_id="owned", expected_window="Card", steps=[step, step]))
        self.assertTrue(result["outcome_unknown"]); self.assertEqual(worker.effects, 1)
    def test_foreign_snapshot_never_dispatches(self):
        worker = Fake(); request = self.request(); request["snapshot_id"] = "another-client"
        self.assertFalse(worker.handle(request)["success"]); self.assertEqual(worker.effects, 0)
    def test_success_is_not_a_business_postcondition(self):
        worker = Fake(); result = worker.handle(self.request())
        self.assertTrue(result["success"]); self.assertFalse(result["postcondition_verified"])

class WaitContracts(unittest.TestCase):
    def worker(self, sequence):
        w = Fake(); w.reads = 0
        def capture(request):
            item = sequence[min(w.reads, len(sequence)-1)]; w.reads += 1
            if isinstance(item, Exception): raise item
            w.title = item
            w.snapshots["snapshot-"+str(w.reads)] = {"signature": (w.key, "form-handle", item), "elements": w.elements(None)}
            return {"success": True, "snapshot_id": "snapshot-"+str(w.reads), "window": {"title": item, "form_name": "Catalog.Items.Object"}, "values": {"Name": item}}
        w.capture = capture
        return w
    def wait(self, **kw):
        return dict(operation="action", action="wait", snapshot_id="owned", expected_window="Ready", wait_timeout_ms=500, **kw)
    def test_complete_reply_can_outlive_poll_budget_without_losing_transport(self):
        w=self.worker(['Ready']);clock=[0.0];capture=w.capture
        def delayed(request):
            self.assertEqual(w.client._io_deadline,60.0)
            clock[0]=2.0
            return capture(request)
        w.capture=delayed
        with patch.object(module.time,'monotonic',side_effect=lambda:clock[0]):
            result=w.handle(dict(operation='observe',view='windows',wait_timeout_ms=1000))
        self.assertTrue(result['success']);self.assertFalse(w.broken);self.assertEqual(w.reads,1)
    def test_late_negative_reply_stops_polls_but_keeps_channel(self):
        w=self.worker(['Loading']);clock=[0.0];capture=w.capture
        def delayed(request):
            self.assertEqual(w.client._io_deadline,60.0)
            clock[0]=2.0
            return capture(request)
        w.capture=delayed
        with patch.object(module.time,'monotonic',side_effect=lambda:clock[0]):
            result=w.handle(dict(self.wait(),wait_timeout_ms=1000))
        self.assertEqual(result['state'],'condition_timeout');self.assertFalse(w.broken);self.assertEqual(w.reads,1);self.assertFalse(result['outcome_unknown'])
    def test_explicit_action_postcondition_defaults_to_ten_seconds(self):
        w=self.worker(['Ready']);budgets=[]
        def wait(request,expect,timeout_ms,*args,**kwargs):
            budgets.append(timeout_ms)
            return {'success':True}
        w.wait_capture=wait
        r=w.handle(dict(operation='action',action='command',element='Save',expected_window='Card',snapshot_id='owned',expect={'window':'Ready'}))
        self.assertTrue(r['success']);self.assertEqual(budgets,[10000]);self.assertEqual(w.effects,1)
    def test_thirty_second_postcondition_uses_explicit_budget_and_restores_defaults(self):
        w=self.worker(['Ready']);w.client.RECV_TIMEOUT=10;clock=[0.0];capture=w.capture
        def delayed(request):
            self.assertEqual(w.client._io_deadline,90.0)
            self.assertEqual(w.client.RECV_TIMEOUT,90)
            clock[0]=31.0
            return capture(request)
        w.capture=delayed
        with patch.object(module.time,'monotonic',side_effect=lambda:clock[0]):
            r=w.handle(dict(operation='action',action='command',element='Save',expected_window='Card',snapshot_id='owned',expect={'window':'Ready'},wait_timeout_ms=60000,operation_timeout_s=90))
        self.assertTrue(r['success']);self.assertTrue(r['postcondition_verified']);self.assertEqual(w.effects,1);self.assertEqual(w.client.RECV_TIMEOUT,10);self.assertFalse(w.broken)
    def test_invalid_operation_or_wait_budget_never_dispatches(self):
        for extra in [{'operation_timeout_s':0},{'operation_timeout_s':301},{'operation_timeout_s':True},{'operation_timeout_s':5.5},{'operation_timeout_s':'90'},{'operation_timeout_s':25,'wait_timeout_ms':60000}]:
            w=self.worker(['Ready']);r=w.handle(dict(operation='action',action='command',element='Save',expected_window='Card',snapshot_id='owned',**extra))
            self.assertEqual(r['state'],'rejected');self.assertEqual(w.effects,0);self.assertFalse(w.broken)
    def test_batch_wait_budget_is_preflighted_before_first_mutation(self):
        w=self.worker(['Ready']);r=w.handle(dict(operation='batch',action='batch',expected_window='Card',snapshot_id='owned',steps=[{'action':'command','element':'Save','expected_window':'Card'},{'action':'wait','expected_window':'Card','wait_timeout_ms':90000}]))
        self.assertEqual(r['state'],'rejected');self.assertEqual(w.effects,0)
    def test_clean_negative_read_is_waited_without_mutation(self):
        w=self.worker([module.ReadNotReady(), "Ready"]);r=w.handle(self.wait())
        self.assertTrue(r["success"]);self.assertTrue(r["postcondition_verified"]);self.assertFalse(r["action_dispatched"]);self.assertEqual(w.effects,0);self.assertEqual(w.reads,2)
    def test_wrong_window_waits_until_exact_target(self):
        w=self.worker(["Loading","Ready"]);self.assertTrue(w.handle(self.wait())["success"]);self.assertEqual(w.reads,2)
    def test_absent_field_is_pending_not_empty(self):
        w=self.worker([module.ConditionPending("Name"),"Ready"]);self.assertTrue(w.handle(self.wait(expect={"fields":{"Name":"Ready"}}))["success"])
    def test_ambiguous_field_is_not_retried(self):
        w=self.worker([module.Rejected("Ambiguous"),"Ready"]);r=w.handle(self.wait());self.assertFalse(r["success"]);self.assertEqual(w.reads,1)
    def test_timeout_preserves_readonly_channel(self):
        w=self.worker(["Loading"]);request=self.wait();request['wait_timeout_ms']=0;r=w.handle(request)
        self.assertEqual(r['state'],'condition_timeout');self.assertFalse(r['outcome_unknown']);self.assertFalse(w.broken);self.assertEqual(w.reads,1)
    def test_wait_checks_form_name(self):
        w=self.worker(["Ready"]);r=w.handle(dict(self.wait(expected_form="Wrong"),wait_timeout_ms=0));self.assertFalse(r['success'])
    def test_transport_loss_during_wait_is_not_retried(self):
        w=self.worker([OSError('lost'),"Ready"]);r=w.handle(self.wait());self.assertEqual(r['state'],'transport_failed');self.assertTrue(w.broken);self.assertEqual(w.reads,1)
    def test_post_action_wait_never_repeats_mutation(self):
        w=self.worker(["Loading","Ready"]);r=w.handle(dict(operation='action',action='command',element='Save',expected_window='Card',snapshot_id='owned',expect={'window':'Ready'}))
        self.assertTrue(r['success']);self.assertEqual(w.effects,1);self.assertEqual(w.reads,2)
    def test_transport_loss_after_action_remains_unknown(self):
        w=self.worker([OSError('lost')]);r=w.handle(dict(operation='action',action='command',element='Save',expected_window='Card',snapshot_id='owned',expect={'window':'Ready'}))
        self.assertTrue(r['outcome_unknown']);self.assertEqual(w.effects,1);self.assertTrue(w.broken)
    def test_known_postcondition_timeout_stops_batch(self):
        w=self.worker(['Loading']);step=dict(action='command',element='Save',expected_window='Card',expect={'window':'Ready'},wait_timeout_ms=0)
        r=w.handle(dict(operation='batch',snapshot_id='owned',expected_window='Card',steps=[step,step]));self.assertFalse(r['success']);self.assertEqual(len(r['results']),1);self.assertEqual(w.effects,1);self.assertFalse(w.broken)
    def test_ready_honors_bounded_window_wait_without_breaking_pipe(self):
        w=self.worker(['']);r=w.handle({'operation':'ready','wait_timeout_ms':0})
        self.assertFalse(r['success']);self.assertEqual(r['state'],'condition_timeout');self.assertFalse(r['outcome_unknown']);self.assertFalse(r['action_dispatched']);self.assertFalse(w.broken)
    def test_ready_does_not_accept_unbounded_wait(self):
        w=self.worker(['']);r=w.handle({'operation':'ready','wait_timeout_ms':10001})
        self.assertFalse(r['success']);self.assertEqual(r['state'],'rejected');self.assertEqual(w.reads,0)
    def test_startup_budget_reaches_wire_and_is_restored(self):
        w=self.worker(['Ready']);w.client.RECV_TIMEOUT=10; original=w.capture
        def capture(request):
            self.assertEqual(w.client.RECV_TIMEOUT,90)
            self.assertGreater(w.client._io_deadline-module.time.monotonic(),80)
            return original(request)
        w.capture=capture
        r=w.handle({'operation':'ready','startup_timeout_ms':90000})
        self.assertTrue(r['success']);self.assertEqual(w.client.RECV_TIMEOUT,10);self.assertEqual(w.reads,1)
    def test_startup_transport_failure_never_replays_read(self):
        w=self.worker([TimeoutError('partial response'),'Ready']);w.client.RECV_TIMEOUT=10
        r=w.handle({'operation':'ready','startup_timeout_ms':90000})
        self.assertEqual(r['state'],'transport_failed');self.assertEqual(w.reads,1);self.assertTrue(w.broken);self.assertEqual(w.client.RECV_TIMEOUT,10)
    def test_startup_budget_is_strict_and_not_an_observe_override(self):
        for value in [-1,0,180001,True,1.5,'90000']:
            w=self.worker(['Ready']);r=w.handle({'operation':'ready','startup_timeout_ms':value})
            self.assertEqual(r['state'],'rejected');self.assertEqual(w.reads,0)
        w=self.worker(['Ready']);r=w.handle({'operation':'observe','wait_timeout_ms':90000,'startup_timeout_ms':90000})
        self.assertEqual(r['state'],'rejected');self.assertEqual(w.reads,0)
    def test_ready_requires_nonempty_readable_window(self):
        w=self.worker(['','Ready']);r=w.handle({'operation':'ready'});self.assertTrue(r['success']);self.assertEqual(w.reads,2)
    def states(self, w):
        w.guids.CURRENT_VISIBLE='visible';w.guids.CURRENT_ENABLE='enabled';w.guids.CURRENT_READONLY='readonly'
        w.wire.decode_bool=lambda x:True;w.send=lambda *a,**kw:b''
    def test_same_title_replaced_form_cannot_mix_values_and_conditions(self):
        w=self.worker(['Ready']);self.states(w)
        w.form=lambda:({'key':w.key},{'handle':'REPLACEMENT'},{'title':'Ready','form_name':'Catalog.Items.Object'})
        r=w.handle(dict(self.wait(expect={'fields':{'Name':'Ready'},'elements':{'Save':{'enabled':True}}}),wait_timeout_ms=0))
        self.assertFalse(r['success']);self.assertFalse(r['postcondition_verified']);self.assertFalse(w.broken)
    def test_form_replacement_during_property_read_is_not_verified(self):
        w=self.worker(['Ready']);self.states(w);w.current_handle='form-handle'
        w.form=lambda:({'key':w.key},{'handle':w.current_handle},{'title':'Ready','form_name':'Catalog.Items.Object'})
        def send(*a,**kw):w.current_handle='REPLACEMENT';return b''
        w.send=send;r=w.handle(dict(self.wait(expect={'elements':{'Save':{'enabled':True}}}),wait_timeout_ms=0))
        self.assertFalse(r['success']);self.assertFalse(w.broken)
    def test_local_read_deadline_preserves_channel(self):
        class NotSent(TimeoutError):pass
        w=self.worker([NotSent('deadline before send')]);w.wire.CommandNotSentTimeout=NotSent
        r=w.handle(self.wait());self.assertEqual(r['state'],'condition_timeout');self.assertFalse(r['outcome_unknown']);self.assertFalse(w.broken)
    def test_local_read_deadline_after_confirmed_mutation_is_known(self):
        class NotSent(TimeoutError):pass
        w=self.worker([NotSent('deadline before read')]);w.wire.CommandNotSentTimeout=NotSent
        r=w.handle(dict(operation='action',action='command',element='Save',expected_window='Card',snapshot_id='owned',expect={'window':'Ready'}))
        self.assertEqual(r['state'],'condition_timeout');self.assertFalse(r['outcome_unknown']);self.assertTrue(r['action_dispatched']);self.assertEqual(w.effects,1);self.assertFalse(w.broken)
    def test_receive_timeout_still_breaks_channel(self):
        class NotSent(TimeoutError):pass
        w=self.worker([TimeoutError('partial response')]);w.wire.CommandNotSentTimeout=NotSent
        r=w.handle(self.wait());self.assertEqual(r['state'],'transport_failed');self.assertTrue(w.broken)
    def test_exhausted_overall_budget_does_not_start_another_observation(self):
        w=self.worker(['Ready']);w.deadline=0;r=w.wait_capture({'view':'windows'},timeout_ms=5000)
        self.assertEqual(r['state'],'condition_timeout');self.assertEqual(w.reads,0)
    def test_ambiguous_condition_element_refuses_without_retry(self):
        w=self.worker(['Ready']);self.states(w);w.elements=lambda f:[{'name':'Save'},{'name':'Save'}]
        r=w.handle(self.wait(expect={'elements':{'Save':{'enabled':True}}}));self.assertEqual(r['state'],'rejected');self.assertEqual(w.reads,1)
    def test_json_integral_number_timeout_is_supported(self):
        w=self.worker(['Ready']);self.assertTrue(w.handle(dict(self.wait(),wait_timeout_ms=500.0))['success'])
    def test_invalid_timeout_does_not_read_or_write(self):
        for value in [-1,300001,61000,True,1.5,'500']:
            w=self.worker(['Ready']);r=w.handle(dict(self.wait(),wait_timeout_ms=value));self.assertFalse(r['success']);self.assertEqual(w.effects,0);self.assertEqual(w.reads,0)
    def test_pending_read_does_not_forge_failed_snapshot(self):
        w=self.worker([module.ReadNotReady()]);r=w.handle(dict(self.wait(),wait_timeout_ms=0));self.assertIsNone(r['window']);self.assertNotIn('snapshot_id',r);self.assertFalse(r['complete'])
    def test_visibility_unknown_never_satisfies_false(self):
        w=self.worker(['Ready']);w.guids.CURRENT_VISIBLE='visible';w.guids.CURRENT_ENABLE='enabled';w.guids.CURRENT_READONLY='readonly';w.wire.decode_bool=lambda x:None;w.send=lambda *a,**kw:b''
        r=w.handle(dict(self.wait(expect={'elements':{'Save':{'enabled':False}}}),wait_timeout_ms=0));self.assertFalse(r['success'])
    def test_element_conditions_exact_true_is_verified(self):
        w=self.worker(['Ready']);w.guids.CURRENT_VISIBLE='visible';w.guids.CURRENT_ENABLE='enabled';w.guids.CURRENT_READONLY='readonly';w.wire.decode_bool=lambda x:True;w.send=lambda *a,**kw:b''
        w.form=lambda:({'key':w.key},{'handle':'form-handle'},{'title':'Ready','form_name':'Catalog.Items.Object'})
        r=w.handle(self.wait(expect={'elements':{'Save':{'enabled':True}}}));self.assertTrue(r['success'])


class TableCommandProbe(module.Worker):
    def __init__(self):
        super().__init__()
        self.window = "SecondaryFrame[owned]"
        self.form_key = self.window + ".ManagedForm[fixture]"
        self.form_name = "DataProcessor.Fixture.Form.Card"
        self.form_handle = "fixture-handle"
        self.active = "Tools"
        self.disabled = set()
        self.tools_table_enabled = True
        self.form_calls = 0
        self.switch_on_form_read = None
        self.panel_handle = "panel-handle"
        self.foreign_panel = False
        self.lose_commit = False
        self.calls = []
        self.client = types.SimpleNamespace(close=lambda: None)
        methods = "GET_CHILD_OBJECTS GET_COMMAND_BAR GET_CURRENT_PAGE CURRENT_VISIBLE CURRENT_ENABLE CURRENT_READONLY CLICK"
        self.guids = types.SimpleNamespace(**{m:m for m in methods.split()})
        self.wire = types.SimpleNamespace(decode_bool=lambda x:x, decode_collection=lambda raw,parent:raw)
        self.pages = dict(self.object(self.form_key,"Group","Pages"),type="Pages")
        self.page = {name:dict(self.object(self.pages["key"],"Group",name+"Page"),type="Page")
                     for name in ("Tools","Related")}
        self.tables = {name: self.object(page["key"], "Table", name)
                       for name,page in self.page.items()}
        self.extra = []

    @staticmethod
    def object(parent, cls, name):
        key = parent + "." + cls + "[" + name + "]"
        return {"key":key,"handle":key+"-handle","class":cls,"name":name,"title":name}

    def identity(self):
        if self.broken:
            raise module.Rejected("Broken")

    def form(self):
        self.form_calls += 1
        if self.form_calls == self.switch_on_form_read:
            self.active = "Related"
        key = self.window
        return ({"key":key}, {"key":self.form_key, "handle":self.form_handle},
                {"title":"Card","form_name":self.form_name, "id":"owned"})

    def send(self, guid, key=None, kind="read", middle=b"", handle=None, **kw):
        self.calls.append((guid,key,kind,middle,handle))
        if guid == "GET_COMMAND_BAR":
            assert middle == module.COLLECTION
            assert handle == key+"-handle"
            return [{"key": key + (".ForeignPanel" if self.foreign_panel else ".CommandPanel"),
                    "handle":self.panel_handle, "class":"CommandPanel"}]
        if guid == "GET_CURRENT_PAGE":
            assert key == self.pages["key"]
            return [self.page[self.active]]
        if guid == "GET_CHILD_OBJECTS":
            if key == self.form_key:
                return [self.pages]+self.extra
            if key == self.pages["key"]:
                return list(self.page.values())
            for name,page in self.page.items():
                if key == page["key"]:
                    return [self.tables[name]]
            assert key.endswith(".CommandPanel")
            table = next(name for name,t in self.tables.items() if t["key"]+".CommandPanel" == key)
            return [self.object(key, "Button", table+"Fill"), self.object(key,"EditField","NotACommand")]
        if guid == "CURRENT_VISIBLE":
            return True  # platform flag alone does not identify the selected tab
        if guid == "CURRENT_ENABLE":
            if key == self.tables["Tools"]["key"]:
                return self.tools_table_enabled
            return not any(key.endswith("["+name+"]") for name in self.disabled)
        if guid == "CLICK":
            self.dispatched = True
            if self.lose_commit and kind == "commit":
                raise TimeoutError("lost command commit")
            return b""
        raise AssertionError(guid)

    def postcondition(self, request):
        return {"success":True, "action_dispatched":self.dispatched, "postcondition_verified":False}


class TableCommandContract(unittest.TestCase):
    def click(self, w, observed, target):
        return w.handle(dict(operation="action", action="command", element=target,
                      expected_form=w.form_name, expected_window="Card", snapshot_id=observed["snapshot_id"]))

    def test_table_button_group_in_popup_inherits_availability_and_identity(self):
        w = TableCommandProbe()
        panel = w.tables["Tools"]["key"] + ".CommandPanel"
        popup = dict(w.object(panel, "Group", "Actions"), type="Popup")
        group = dict(w.object(popup["key"], "Group", "Standard"), type="ButtonGroup")
        nested = dict(w.object(group["key"], "Group", "Events"), type="Popup")
        original = w.collection

        def children(guid, key):
            if key == panel:
                return original(guid, key) + [popup]
            if key == popup["key"]:
                return [group, dict(w.object(key, "Group", "Other"), type="UsualGroup")]
            if key == group["key"]:
                return [nested]
            if key == nested["key"]:
                return [w.object(key, "Button", "Event")]
            return original(guid, key)

        w.collection = children
        state = w.capture({"view":"elements"})
        self.assertIn("Event", [item["name"] for item in state["elements"]])
        self.assertTrue(self.click(w, state, "Event")["action_dispatched"])
        w.disabled.add("Standard")
        disabled = w.capture({"view":"elements"})
        button = next(item for item in disabled["elements"] if item["name"] == "Event")
        self.assertTrue(button["own_enabled"])
        self.assertEqual([g["name"] for g in button["command_groups"]], ["Actions", "Standard", "Events"])
        self.assertFalse(button["enabled"])
        self.assertEqual(button["potential_actions"], [])
        self.assertFalse(self.click(w, state, "Event")["action_dispatched"])
        w.disabled.clear()
        group["handle"] = "replacement"
        self.assertFalse(self.click(w, state, "Event")["action_dispatched"])

    def test_table_command_budget_is_independent_and_bounded(self):
        w = TableCommandProbe()
        panel = w.tables["Tools"]["key"] + ".CommandPanel"
        original = w.collection
        buttons = [w.object(panel, "Button", f"Run{i}") for i in range(200)]
        w.collection = lambda guid, key: buttons if key == panel else original(guid, key)
        state = w.capture({"view":"elements"})
        self.assertTrue(self.click(w, state, "Run199")["action_dispatched"])
        buttons.append(w.object(panel, "Button", "Overflow"))
        with self.assertRaises(module.FormTraversalLimit):
            w.capture({"view":"elements"})

    def test_popup_commands_follow_their_table_and_live_parent(self):
        w = TableCommandProbe()
        panel = w.tables["Tools"]["key"] + ".CommandPanel"
        popup = dict(w.object(panel, "Group", "Templates"), type="Popup")
        nested = dict(w.object(popup["key"], "Group", "More"), type="Popup")
        original = w.collection

        def children(guid, key):
            if key == panel:
                return original(guid, key) + [popup]
            if key == popup["key"]:
                return [nested, w.object(key, "Button", "Template1")]
            if key == nested["key"]:
                return [w.object(key, "Button", "Template2"), w.object(panel, "Button", "Foreign")]
            return original(guid, key)

        w.collection = children
        state = w.capture({"view":"elements"})
        found = {item["name"]:item for item in state["elements"]}
        self.assertIn("Template1", found)
        self.assertNotIn("Foreign", found)
        self.assertEqual(found["Template2"]["table"], "Tools")
        self.assertTrue(self.click(w, state, "Template1")["action_dispatched"])
        w.disabled.add("More")
        self.assertFalse(self.click(w, state, "Template2")["action_dispatched"])
        w.disabled.clear()
        popup["handle"] = "replacement"
        self.assertFalse(self.click(w, state, "Template1")["action_dispatched"])

    def test_reads_visible_table_own_panel_not_columns_or_rows(self):
        w = TableCommandProbe()
        window = w.capture({"view":"windows"})
        self.assertFalse(any(call[0] == "GET_COMMAND_BAR" for call in w.calls))
        self.assertFalse(self.click(w,window,"ToolsFill")["action_dispatched"])
        first = w.capture({"view":"elements"})
        found = {item["name"]:item for item in first["elements"]}
        self.assertEqual(set(found), {"Pages","ToolsPage","RelatedPage","Tools","Related","ToolsFill"})
        self.assertEqual(found["ToolsFill"]["table"], "Tools")
        self.assertIs(found["ToolsFill"]["visible"], True)
        self.assertIs(found["ToolsFill"]["enabled"], True)
        self.assertEqual(found["ToolsFill"]["potential_actions"], ["command"])
        self.assertFalse(self.click(w,first,"RelatedFill")["action_dispatched"])
        self.assertTrue(self.click(w,first,"ToolsFill")["action_dispatched"])
        w.active = "Related"
        second=w.capture({"view":"elements"})
        self.assertEqual({item["name"] for item in second["elements"]},
                         {"Pages","ToolsPage","RelatedPage","Tools","Related","RelatedFill"})
        self.assertFalse(self.click(w,first,"ToolsFill")["action_dispatched"])
        self.assertTrue(self.click(w,second,"RelatedFill")["action_dispatched"])
        clicks=[(call[1],call[2]) for call in w.calls if call[0]=="CLICK"]
        self.assertEqual(len(clicks),4)
        self.assertEqual([kind for _,kind in clicks],["action","commit","action","commit"])

    def test_checks_disabled_and_replaced_panel_before_dispatch(self):
        w=TableCommandProbe()
        observed=w.capture({"view":"elements"})
        w.disabled.add("ToolsFill")
        self.assertFalse(self.click(w,observed,"ToolsFill")["action_dispatched"])
        disabled=next(item for item in w.capture({"view":"elements"})["elements"] if item["name"]=="ToolsFill")
        self.assertIs(disabled["enabled"],False)
        self.assertEqual(disabled["potential_actions"],[])
        w.disabled.clear()
        w.panel_handle="replacement"
        self.assertFalse(self.click(w,observed,"ToolsFill")["action_dispatched"])
        w.panel_handle="panel-handle"
        w.extra=[w.object(w.form_key,"Button","ToolsFill")]
        self.assertFalse(self.click(w,observed,"ToolsFill")["action_dispatched"])
        w.foreign_panel=True
        w.extra=[]
        self.assertFalse(self.click(w,observed,"ToolsFill")["action_dispatched"])
        self.assertFalse(any(call[0]=="CLICK" for call in w.calls))

    def batch_command(self, worker, observed):
        return worker.handle({
            "operation": "batch", "action": "batch", "snapshot_id": observed["snapshot_id"],
            "expected_window": "Card", "expected_form": worker.form_name,
            "steps": [{"action": "command", "element": "ToolsFill",
                       "expected_window": "Card", "expected_form": worker.form_name}],
        })

    def test_wait_elements_and_batch_command_use_the_active_panel(self):
        w = TableCommandProbe()
        observed = w.capture({"view": "elements"})
        state = w.wait_capture({"view": "windows"}, expect={"elements": {"ToolsFill": {"enabled": True}}}, timeout_ms=0)
        self.assertTrue(state["wait"]["satisfied"])
        self.assertNotIn("elements", state)
        result = self.batch_command(w, observed)
        self.assertTrue(result["success"])
        self.assertTrue(result["action_dispatched"])
        clicks = [c for c in w.calls if c[0] == "CLICK"]
        self.assertEqual([c[2] for c in clicks], ["action", "commit"])
        self.assertTrue(all(c[1].endswith(".CommandPanel.Button[ToolsFill]") for c in clicks))

    def test_wait_preserves_the_table_view_and_uses_effective_enabled_state(self):
        for parent, button, effective in [(True, True, True), (False, True, False),
                                          (None, True, None), (None, False, False)]:
            with self.subTest(parent=parent, button=button):
                w = TableCommandProbe()
                w.tools_table_enabled = parent
                if not button:
                    w.disabled.add("ToolsFill")
                visible = w.capture({"view": "elements"})
                observed = next(x for x in visible["elements"] if x["name"] == "ToolsFill")
                self.assertIs(observed["enabled"], effective)
                for expected in (True, False):
                    with patch.object(module.TableEngine, "describe", return_value={"scope": "column_inventory"}):
                        result = w.wait_capture({"view": "table", "table": "Tools"},
                            expect={"elements": {"ToolsFill": {"enabled": expected}}}, timeout_ms=0)
                    self.assertIs(result["wait"]["satisfied"], expected is effective)
                    self.assertEqual(result["scope"], "table_columns")

    def test_batch_never_retargets_named_table_command_to_an_ordinary_button(self):
        for active in ("Tools", "Related"):
            with self.subTest(active=active):
                w = TableCommandProbe()
                observed = w.capture({"view": "elements"})
                w.extra = [w.object(w.form_key, "Button", "ToolsFill")]
                w.active = active
                result = self.batch_command(w, observed)
                self.assertFalse(result["success"])
                self.assertFalse(result["action_dispatched"])
                self.assertFalse(any(c[0] == "CLICK" for c in w.calls))

    def test_last_form_check_cannot_dispatch_after_same_form_page_change(self):
        w = TableCommandProbe()
        observed = w.capture({"view": "elements"})
        w.switch_on_form_read = w.form_calls + 2
        result = self.click(w, observed, "ToolsFill")
        self.assertEqual(w.active, "Related")
        self.assertFalse(result["success"])
        self.assertFalse(result["action_dispatched"])
        self.assertFalse(result["outcome_unknown"])
        self.assertFalse(any(c[0] == "CLICK" for c in w.calls))

    def change_context_on_second_panel_read(self, worker, *, page_only):
        original = worker.send
        panel_reads = 0

        def send(guid, *args, **kwargs):
            nonlocal panel_reads
            if guid == "GET_COMMAND_BAR":
                panel_reads += 1
                if panel_reads == 2:
                    if page_only:
                        worker.active = "Related"
                    else:
                        worker.window = "SecondaryFrame[other]"
            # Old handles stay readable even when the active context changes.
            return original(guid, *args, **kwargs)

        worker.send = send

    def test_late_panel_read_cannot_dispatch_after_context_changes(self):
        for page_only in (False, True):
            with self.subTest(page_only=page_only):
                worker = TableCommandProbe()
                observed = worker.capture({"view": "elements"})
                worker.calls.clear()
                self.change_context_on_second_panel_read(worker, page_only=page_only)
                result = self.click(worker, observed, "ToolsFill")
                self.assertFalse(result["success"])
                self.assertFalse(result["action_dispatched"])
                self.assertFalse(result["outcome_unknown"])
                scans = [call for call in worker.calls
                         if call[:2] == ("GET_CHILD_OBJECTS", worker.form_key)]
                self.assertEqual(len(scans), 2)
                self.assertFalse(any(call[0] == "CLICK" for call in worker.calls))

    def test_late_panel_read_cannot_satisfy_wait_after_context_changes(self):
        for page_only in (False, True):
            with self.subTest(page_only=page_only):
                worker = TableCommandProbe()
                self.change_context_on_second_panel_read(worker, page_only=page_only)
                result = worker.wait_capture({"view": "windows"},
                    expect={"elements": {"ToolsFill": {"enabled": True}}}, timeout_ms=0)
                self.assertFalse(result["wait"]["satisfied"])
                self.assertEqual(result["state"], "condition_timeout")
                self.assertFalse(result["action_dispatched"])
                scans = [call for call in worker.calls
                         if call[:2] == ("GET_CHILD_OBJECTS", worker.form_key)]
                self.assertEqual(len(scans), 2)

    def test_table_command_lost_reply_is_not_replayed(self):
        w=TableCommandProbe()
        observed=w.capture({"view":"elements"})
        w.lose_commit=True
        result=self.click(w,observed,"ToolsFill")
        self.assertTrue(result["outcome_unknown"])
        self.assertTrue(result["mutation_blocked"])
        self.assertFalse(self.click(w,observed,"ToolsFill")["action_dispatched"])
        self.assertEqual([call[2] for call in w.calls if call[0]=="CLICK"],["action","commit"])


class NotSent(TimeoutError): pass
class CompleteNegative(RuntimeError): pass
class WireProbe(module.Worker):
    def __init__(self, replies):
        super().__init__(); self.replies=list(replies); self.calls=[]
        self.wire=types.SimpleNamespace(CommandNotSentTimeout=NotSent, OperationError=CompleteNegative)
        self.client=types.SimpleNamespace(RECV_TIMEOUT=10, _buf=b"", _pending=0,
            s=types.SimpleNamespace(received=0), close=self.close, send_cmd=self.command)
    def close(self): self.client.s=None
    def identity(self):
        if self.broken: raise module.Rejected("Already broken")
    def command(self,guid,key,kind="read",**kwargs):
        self.calls.append(kind); item=self.replies.pop(0)
        if isinstance(item,Exception): raise item
        return {"ok":True,"raw":item}
    def dispatch(self,r):
        self.identity()
        if r.get("action")=="mutate":
            self.stage="dispatch"; self.send("opaque",kind="action"); self.send("opaque",kind="commit")
        elif r.get("action")=="earlier_step":
            self.partial=[{"success":True,"action_dispatched":True}]; self.send("opaque")
        else: self.send("opaque")
        return {"success":True,"action_dispatched":self.dispatched}
class Stability(unittest.TestCase):
    def test_row_read_timeout_after_acknowledged_navigation_only_allows_observe(self):
        for rpc in ("GET_SELECTED_ROWS", "GET_CURRENT_ROW", "GOTO_NEXT_ROW"):
            w=WireProbe([b"ok",TimeoutError(),b"ok"])
            w.guids=types.SimpleNamespace(**{rpc:"row"})
            w.client.platform_version="8.5.1.1529"
            w.process_started_at="original"
            w.client.s.completed_sends=0
            def command(*a,**kw):
                w.client.s.completed_sends+=1
                return w.command(*a,**kw)
            w.client.send_cmd=command
            def read(request):
                w.send("navigation",ui_effect=True)
                w.send("row",ui_effect=rpc.startswith("GOTO"))
            w.dispatch=read
            failed=w.handle({"operation":"action","action":"table_read"})
            self.assertTrue(failed["action_dispatched"])
            if rpc.startswith("GOTO"):
                self.assertTrue(failed["outcome_unknown"])
                self.assertNotIn("observation_reconnect_available",failed["diagnostics"])
                continue
            self.assertFalse(failed["outcome_unknown"])
            self.assertTrue(failed["diagnostics"]["observation_reconnect_available"])
            self.assertFalse(failed["retry_safe"])
            w.snapshots["old"]={}
            def reconnect(request):
                self.assertEqual(request["process_started_at"],"original")
                w.client=WireProbe([]).client
                w.client.send_cmd=w.command
                w.broken=False
            w.connect=reconnect
            w.dispatch=lambda request: WireProbe.dispatch(w,request)
            self.assertTrue(w.handle({"operation":"observe"})["observation_reconnected"])
            self.assertFalse(w.snapshots)
            self.assertEqual(w.calls,["read","read","read"])

    def test_first_window_timeout_reconnects_only_for_observation(self):
        w=WireProbe([TimeoutError(),b"ok"])
        w.guids=types.SimpleNamespace(GET_ACTIVE_WINDOW="opaque")
        w.client.platform_version="8.5.1.1529"
        w.process_started_at="original"
        w.client.s.completed_sends=0
        original=w.client
        def timeout(*a,**kw):
            original.s.completed_sends+=1
            return w.command(*a,**kw)
        original.send_cmd=timeout
        w.snapshots["old"]={}
        failed=w.handle({"operation":"action"})
        self.assertTrue(failed["diagnostics"]["observation_reconnect_available"])
        self.assertFalse(failed["action_dispatched"])
        self.assertFalse(w.handle({"operation":"action","action":"mutate"})["success"])
        def reconnect(request):
            self.assertEqual(request["process_started_at"],"original")
            w.client=WireProbe([]).client
            w.client.send_cmd=w.command
            w.broken=False
        w.connect=reconnect
        self.assertTrue(w.handle({"operation":"observe"})["observation_reconnected"])
        self.assertEqual(w.calls,["read","read"])
        self.assertFalse(w.snapshots)
    def test_failed_reconnect_does_not_claim_usable_or_attempt_a_mutation(self):
        w=WireProbe([])
        w.client.platform_version="8.5.1.1529"
        w.process_started_at="original"
        w.broken=w.recover_observation=True
        w.connect=lambda _: (_ for _ in ()).throw(module.Rejected("ownership changed"))
        self.assertEqual(w.handle({"operation":"observe"})["transport_state"],"broken")
        self.assertFalse(w.recover_observation)
        self.assertFalse(w.calls)
    def test_vendor_target_state_decoder_retains_its_constants_and_error_export(self):
        import importlib,protocol_diagnostics
        with patch.dict(sys.modules,{name:types.SimpleNamespace() for name in ['sspi','sspicon','win32security']}):
            wire=importlib.import_module('tc1c')
        self.assertIs(wire.OperationError,protocol_diagnostics.OperationError)
        for marker,expected in [(0x81,'present'),(0x88,'absent'),(0x89,'unknown')]:
            frame=bytes([marker,0,0,0])+b'\x20\xa1\xa3'+wire.TR
            self.assertEqual(wire.decode_target_state(frame),expected)
    def test_verified_empty_choice_popup_is_a_known_dispatched_ui_action(self):
        w = Fake()
        def reject(_request):
            w.dispatched = True
            error = module.Rejected("No selectable items")
            error.choice_list_unavailable = True
            error.choice_popup_verified = True
            raise error
        w.dispatch = reject
        result = w.handle({"operation": "action", "action": "open_choices"})
        self.assertFalse(result["success"])
        self.assertEqual("choice_list_unavailable", result["reason"])
        self.assertTrue(result["action_dispatched"])
        self.assertFalse(result["outcome_unknown"])
        self.assertFalse(result["retry_safe"])
        self.assertFalse(result["mutation_blocked"])
        self.assertEqual("usable", result["transport_state"])

    def test_real_protocol_rejection_preserves_safe_status_and_keeps_unknown_barrier(self):
        import protocol_diagnostics as tc1c
        for status,code in [(9,'target_not_interactive'),(13,'client_operation_rejected'),(0xffffffff,'client_operation_rejected')]:
            error=tc1c.OperationError(status,'private-target-and-content')
            w=WireProbe([error,b'observation']);w.wire.OperationError=tc1c.OperationError
            r=w.handle({'action':'mutate'})
            self.assertEqual(r['diagnostics']['protocol_rejection']['status_code'],status)
            self.assertEqual(r['diagnostics']['protocol_rejection']['code'],code)
            self.assertNotIn('private-target',str(r));self.assertTrue(r['outcome_unknown']);self.assertTrue(r['mutation_blocked']);self.assertEqual(r['transport_state'],'usable')
            self.assertTrue(w.handle({'operation':'observe'})['success'])
    def test_read_kind_navigation_not_sent_restores_dispatch_history(self):
        class Navigation(WireProbe):
            def dispatch(self,r):
                self.send('opaque',ui_effect=True)
                return {'success':True}
        w=Navigation([NotSent()]);r=w.handle({'operation':'action'})
        self.assertFalse(r['outcome_unknown']);self.assertFalse(r['action_dispatched']);self.assertFalse(w.broken)
        w=Navigation([TimeoutError()]);r=w.handle({'operation':'action'})
        self.assertTrue(r['outcome_unknown']);self.assertTrue(r['mutation_blocked']);self.assertEqual(r['transport_state'],'broken')
    def test_invalid_or_missing_protocol_status_cannot_expose_exception_text(self):
        import protocol_diagnostics as tc1c
        for status in [None,True,-1,2**32,'private-value']:
            self.assertEqual(tc1c.public_operation_error(status),{})

    def test_default_receive_budget_allows_thirty_two_second_complete_reply(self):
        w=WireProbe([b"complete"]);clock=[0.0];original=w.client.send_cmd
        def delayed(*a,**kw):
            self.assertEqual(w.client.RECV_TIMEOUT,60);self.assertEqual(w.client._io_deadline,60);clock[0]=32.0;return original(*a,**kw)
        w.client.send_cmd=delayed
        with patch.object(module.time,"monotonic",side_effect=lambda:clock[0]):r=w.handle({"operation":"observe"})
        self.assertTrue(r["success"]);self.assertFalse(w.broken);self.assertEqual(w.client.RECV_TIMEOUT,10)
    def test_first_mutation_proven_not_sent_keeps_channel_and_no_unknown(self):
        w=WireProbe([NotSent(),b"complete"]);r=w.handle({"action":"mutate"})
        self.assertEqual(r["state"],"operation_timeout");self.assertFalse(r["action_dispatched"]);self.assertFalse(r["outcome_unknown"]);self.assertEqual(r["transport_state"],"usable");self.assertTrue(w.handle({"operation":"observe"})["success"])
    def test_commit_not_sent_preserves_prior_mutation_and_channel(self):
        w=WireProbe([b"action_ack",NotSent(),b"observation"]);r=w.handle({"action":"mutate"})
        self.assertTrue(r["outcome_unknown"]);self.assertTrue(r["action_dispatched"]);self.assertFalse(r["retry_safe"]);self.assertEqual(r["transport_state"],"usable");self.assertTrue(w.handle({"operation":"observe"})["success"]);self.assertEqual(w.calls,["action","commit","read"])
    def test_full_negative_read_keeps_channel_for_diagnostics(self):
        w=WireProbe([CompleteNegative("private-value"),b"read"]);r=w.handle({"operation":"observe"});self.assertEqual(r["state"],"operation_rejected");self.assertEqual(r["diagnostics"]["last_rpc_phase"],"reply_rejected");self.assertFalse(w.broken);self.assertTrue(w.handle({"operation":"observe"})["success"]);self.assertNotIn("private-value",json_for(r))
    def test_full_negative_commit_is_unknown_but_not_a_lost_socket(self):
        w=WireProbe([b"ack",CompleteNegative(),b"read"]);r=w.handle({"action":"mutate"});self.assertTrue(r["outcome_unknown"]);self.assertEqual(r["transport_state"],"usable");self.assertTrue(w.handle({"operation":"observe"})["success"])
    def test_partial_receive_timeout_preserves_diagnostics_before_close(self):
        w=WireProbe([TimeoutError("private-frame")]);w.client._buf=b"abc";w.client._pending=1;w.client.s.received=3;r=w.handle({"operation":"observe"});self.assertEqual(r["state"],"transport_failed");self.assertTrue(w.broken);self.assertEqual(r["diagnostics"]["buffered_bytes"],3);self.assertEqual(r["diagnostics"]["pending_replies"],1);self.assertEqual(r["diagnostics"]["bytes_received"],3);self.assertNotIn("private-frame",json_for(r))
    def test_closed_socket_never_reported_usable_after_typed_rejection(self):
        w=WireProbe([CompleteNegative()]);w.client.s=None;r=w.handle({});self.assertEqual(r["transport_state"],"broken");self.assertIsNone(r["diagnostics"]["bytes_received"])
    def test_prior_completed_batch_step_is_not_erased_by_unsent_read(self):
        w=WireProbe([NotSent()]);r=w.handle({"action":"earlier_step"});self.assertFalse(r["outcome_unknown"]);self.assertTrue(r["action_dispatched"]);self.assertFalse(r["retry_safe"]);self.assertEqual(len(r["results"]),1)
    def test_explicit_short_timeout_is_preserved_and_partial_wire_is_not_replayed(self):
        w=WireProbe([TimeoutError()]);r=w.handle({"operation_timeout_s":5});self.assertEqual(r["diagnostics"]["receive_timeout_s"],5);self.assertTrue(w.broken);self.assertEqual(w.calls,["read"])
    def test_pid_drift_rejection_cannot_restore_channel(self):
        w=WireProbe([])
        def drift(): w.broken=True;w.close();raise module.Rejected("Identity changed")
        w.identity=drift;r=w.handle({});self.assertEqual(r["transport_state"],"broken");self.assertFalse(r["retry_safe"])
    def test_unknown_usable_channel_blocks_new_mutation_but_allows_observation(self):
        w=WireProbe([b"ack",CompleteNegative(),b"read"]);r=w.handle({"operation":"action","action":"mutate"});self.assertTrue(r["outcome_unknown"]);self.assertTrue(r["mutation_blocked"])
        blocked=w.handle({"operation":"action","action":"mutate"});self.assertEqual(blocked["state"],"rejected");self.assertTrue(blocked["mutation_blocked"]);self.assertFalse(blocked["retry_safe"]);self.assertEqual(w.calls,["action","commit"]);self.assertTrue(w.handle({"operation":"observe"})["success"])
    def test_exact_max_payload_with_newline_is_handled_and_next_request_survives(self):
        import json,subprocess
        base=json.dumps({"operation":"unsupported","padding":""},separators=(",",":"));payload=base.replace('"padding":""','"padding":"'+('x'*(module.MAX_LINE-len(base.encode())))+'"').encode();self.assertEqual(len(payload),module.MAX_LINE)
        run=subprocess.run([sys.executable,"-I","-B",str(path)],input=payload+b"\n{}\n",capture_output=True,timeout=10);self.assertEqual(run.returncode,0);lines=run.stdout.splitlines();self.assertEqual(len(lines),2);self.assertEqual(json.loads(lines[0])["state"],"rejected")
    def test_payload_one_byte_over_limit_closes_stdio_without_dispatch(self):
        import json,subprocess
        base=json.dumps({"operation":"unsupported","padding":""},separators=(",",":"));payload=base.replace('"padding":""','"padding":"'+('x'*(module.MAX_LINE+1-len(base.encode())))+'"').encode();run=subprocess.run([sys.executable,"-I","-B",str(path)],input=payload+b"\n",capture_output=True,timeout=10);self.assertEqual(run.returncode,0);self.assertEqual(run.stdout,b"")
    def test_main_oversized_observation_does_not_invent_unknown_or_close_pipe(self):
        import io,json
        worker=types.SimpleNamespace(client=None,broken=False,mutations_blocked=False,handle=lambda r:{"success":True,"transport_state":"usable","action_dispatched":False,"values":{"secret":"x"*300000}})
        output=io.BytesIO()
        with patch.object(module,"Worker",return_value=worker),patch.object(module.sys,"stdin",types.SimpleNamespace(buffer=io.BytesIO(b'{"operation":"observe"}\n{"operation":"observe"}\n'))),patch.object(module.sys,"stdout",types.SimpleNamespace(buffer=output)):module.main()
        lines=output.getvalue().splitlines();self.assertEqual(len(lines),2);r=json.loads(lines[0]);self.assertEqual(r["state"],"result_too_large");self.assertFalse(r["outcome_unknown"]);self.assertEqual(r["transport_state"],"usable");self.assertNotIn("secret",json.dumps(r));self.assertFalse(worker.broken)
    def test_oversized_known_mutation_result_keeps_execution_evidence_without_replay(self):
        import json
        w=WireProbe([]);r=json.loads(module.bounded_reply({"success":True,"action_dispatched":True,"postcondition_verified":True,"transport_state":"usable","snapshot_id":"owned","values":"x"*300000},{"operation":"action"},w));self.assertFalse(r["outcome_unknown"]);self.assertTrue(r["action_dispatched"]);self.assertTrue(r["execution_success"]);self.assertTrue(r["postcondition_verified"]);self.assertFalse(r["retry_safe"]);self.assertEqual(r["snapshot_id"],"owned");self.assertEqual(w.calls,[])
    def test_oversized_unknown_result_preserves_mutation_barrier_and_health(self):
        import json
        w=WireProbe([]);r=json.loads(module.bounded_reply({"success":False,"outcome_unknown":True,"action_dispatched":True,"transport_state":"usable","results":[{"value":"x"*300000}]},{"operation":"batch"},w));self.assertTrue(r["outcome_unknown"]);self.assertTrue(r["mutation_blocked"]);self.assertTrue(w.mutations_blocked);self.assertEqual(r["transport_state"],"usable");self.assertLess(len(json.dumps(r)),4096)
    def test_oversized_broken_result_never_restores_transport(self):
        import json
        w=WireProbe([]);w.broken=True;r=json.loads(module.bounded_reply({"success":False,"outcome_unknown":True,"transport_state":"broken","message":"x"*300000},{"operation":"action"},w));self.assertEqual(r["transport_state"],"broken");self.assertTrue(r["outcome_unknown"])
def json_for(value):
    import json
    return json.dumps(value)

class FirstReplyBudget(unittest.TestCase):
    def probe(self, silent):
        clock=[100.0];calls=[]
        class Probe(module.Worker):
            def __init__(self):
                super().__init__();self.pid=123;self.port=4242;self.guids=types.SimpleNamespace(GET_ACTIVE_WINDOW="active",GET_PROPERTY="property");self.wire=types.SimpleNamespace();self.client=types.SimpleNamespace(RECV_TIMEOUT=60,_io_deadline=None,_pending=0,_buf=b"",s=types.SimpleNamespace(received=0));self.client.close=lambda:setattr(self.client,"s",None)
                def send(guid,*args,**kwargs):
                    calls.append((guid,self.client._io_deadline));self.client._pending=1
                    if silent:clock[0]=self.client._io_deadline;raise TimeoutError("no reply")
                    clock[0]+=0.1 if guid=="active" else 20
                    if clock[0]>self.client._io_deadline:raise TimeoutError("wrong deadline")
                    self.client._pending=0;return {"ok":True,"raw":b"complete"}
                self.client.send_cmd=send
            def identity(self):
                if self.broken:raise module.Rejected("broken")
            def capture(self, request):
                self.send(self.guids.GET_ACTIVE_WINDOW);self.send(self.guids.GET_PROPERTY)
                return {"success":True,"window":{"title":"Owned"},"values":{}}
        return Probe(),clock,calls
    def test_silent_first_reply_is_bounded_and_next_request_never_reconnects(self):
        worker,clock,calls=self.probe(True)
        with patch.object(module.time,"monotonic",side_effect=lambda:clock[0]):
            result=worker.handle({"operation":"observe","first_rpc_timeout_s":10,"operation_timeout_s":60})
            again=worker.handle({"operation":"observe","first_rpc_timeout_s":10})
        self.assertEqual(1,len(calls));self.assertEqual(110,calls[0][1]);self.assertFalse(result["outcome_unknown"]);self.assertFalse(result["action_dispatched"]);self.assertEqual("broken",result["transport_state"]);self.assertEqual(1,result["diagnostics"]["pending_replies"]);self.assertTrue(result["diagnostics"]["sampled_before_transport_close"]);self.assertTrue(worker.broken);self.assertFalse(again["success"])
    def test_fast_first_reply_retains_full_budget_for_slow_form_walk(self):
        worker,clock,calls=self.probe(False)
        with patch.object(module.time,"monotonic",side_effect=lambda:clock[0]):result=worker.handle({"operation":"observe","first_rpc_timeout_s":10,"operation_timeout_s":60})
        self.assertTrue(result["success"]);self.assertEqual([110,160],[v[1] for v in calls]);self.assertGreater(clock[0]-100,10);self.assertFalse(worker.broken)

if __name__ == "__main__": unittest.main()
