# SPDX-License-Identifier: AGPL-3.0-only
"""Deterministic table semantics and failure boundaries; no 1C or desktop input."""
import importlib.util
from pathlib import Path
import sys,types,unittest
sys.dont_write_bytecode=True
base=Path(__file__).parents[2]/"bundles/com.codepilot1c.core/resources/test-client"
sys.path.insert(0,str(base))
from tables import TableEngine
spec=importlib.util.spec_from_file_location("table_worker",base/"worker.py");worker=importlib.util.module_from_spec(spec);spec.loader.exec_module(worker)
NAMES="CHOOSE_ROW SET_CHECK CURRENT_VISIBLE CURRENT_ENABLE CURRENT_READONLY CURRENT_MODE_IS_EDIT GET_CHILD_OBJECTS GET_CURRENT_ROW GET_SELECTED_ROWS GET_CELL_TEXT GET_CURRENT_ITEM GOTO_FIRST_ROW GOTO_LAST_ROW GOTO_NEXT_ROW GOTO_PREVIOUS_ROW GOTO_ROW DESELECT_ALL_ROWS SELECT_ALL_ROWS ACTIVATE ADD_ROW CHANGE_ROW INPUT_TEXT CLEAR END_EDIT_ROW".split()
class Fake(worker.Worker):
 def __init__(self,rows=()):
  super().__init__()
  self.rows=[dict(r,N=str(i+1)) for i,r in enumerate(rows)];self.index=0;self.selection=[];self.editing=False;self.readonly=False;self.single=False;self.dispatched=False;self.writes=0;self.broken=False;self.lose=False;self.alter=False;self.redirect=False;self.active=None;self.client=types.SimpleNamespace(close=lambda:None,platform_version="8.5.1.1522");self.rpcs=[]
  self.guids=types.SimpleNamespace(**{n:n for n in NAMES})
  self.wire=types.SimpleNamespace(decode_rows=lambda r:r,no_current_row=lambda r,guid:r==[],decode_goto_row=lambda r:r,decode_bool=lambda r:r,decode_cell_text=lambda r:(True,r),mk_cell=lambda n:n,mk_input_text=lambda t:t,mk_gotorow=lambda fields=None,direction="down":dict(fields=fields or [],direction=direction),GOTOROW_PAD=7)
  self.table={"name":"Lines","key":"table","handle":"table-h","class":"Table"}
  self.cols=[{"name":n,"title":n,"key":n,"handle":n+"-h","class":"EditField","type":"InputField"} for n in ["Key","Text","Private"]]
 def form(self):return {"key":"window"},{"key":"form","handle":"form-h"},{"title":"Card"}
 def elements(self,form):return [self.table]
 table_items = elements
 def one(self,items,name,expected=None):
  found=[i for i in items if i['name']==name]
  if len(found)!=1 or expected and found[0]['class'] not in expected:raise worker.Rejected('ambiguous element')
  return found[0]
 def collection(self,guid,key,middle=None):return self.cols if guid=='GET_CHILD_OBJECTS' else [c for c in self.cols if c['key']==self.active]
 def send(self,guid,key=None,kind='read',middle=None,handle=None,pad=None,ui_effect=False):
  self.rpcs.append(guid)
  if ui_effect:self.dispatched=True
  if guid=='CURRENT_VISIBLE' or guid=='CURRENT_ENABLE':return True
  if guid=='CURRENT_READONLY':return self.readonly
  if guid=='CURRENT_MODE_IS_EDIT':return self.editing
  if guid=='GET_CURRENT_ROW':return [dict(self.rows[self.index])] if self.rows else []
  if guid=='GET_SELECTED_ROWS':return [dict(self.rows[i]) for i in self.selection]
  if guid=='GET_CELL_TEXT':return self.rows[self.index].get(middle)
  relative={'GOTO_NEXT_ROW':self.index+1,'GOTO_PREVIOUS_ROW':self.index-1}
  boundaries={'GOTO_FIRST_ROW':0,'GOTO_LAST_ROW':len(self.rows)-1}
  if guid in relative or guid in boundaries:
   self.index=max(0,min(relative.get(guid,boundaries.get(guid)),len(self.rows)-1))
   if self.single and self.rows:self.selection=[self.index]
   return True
  if guid=='GOTO_ROW':
   fields=middle['fields'];direction=middle['direction']
   if not fields:self.selection=[self.index] if self.rows else [];return True
   indexes=range(self.index,len(self.rows)) if direction=='down' else range(self.index,-1,-1)
   for i in indexes:
    if all(self.rows[i].get(n)==v for n,v in fields):self.index=i;self.selection=[i];return True
   self.index=max(0,len(self.rows)-1) if direction=='down' else 0
   return False
  raise AssertionError(guid)
 def mutate(self,guid,key,middle=b'',handle=None):
  self.dispatched=True;self.rpcs.append(guid)
  if guid=='DESELECT_ALL_ROWS':self.selection=[]
  elif guid=='SELECT_ALL_ROWS':
   if not self.single:self.selection=list(range(len(self.rows)))
  elif guid=='ACTIVATE':
   self.active=key
   if self.redirect and key=='Text':self.index=0
  elif guid=='ADD_ROW':self.rows.append({'N':str(len(self.rows)+1),'Key':'','Text':'','Private':''});self.index=len(self.rows)-1;self.writes+=1;self.editing=True
  elif guid=='CHOOSE_ROW':pass
  elif guid=='CHANGE_ROW':self.editing=True
  elif guid in ['INPUT_TEXT','CLEAR']:
   self.rows[self.index][key]=middle if guid=='INPUT_TEXT' else '';self.writes+=1
   if self.lose:raise OSError('reply lost after data effect')
  elif guid=='SET_CHECK':
   self.rows[self.index][key]='No' if self.rows[self.index][key]=='Yes' else 'Yes';self.writes+=1
   if self.lose:raise OSError('reply lost after toggle')
  elif guid=='END_EDIT_ROW':
   self.editing=False
   if self.alter and self.active=='Text':self.rows[self.index]['Key']='handler changed'
  else:raise AssertionError(guid)
 def dispatch(self,request):
  if self.broken:raise worker.Rejected('channel broken')
  return TableEngine(self,worker.Rejected).run(request)
def request(action,**kw):return dict(action=action,table='Lines',**kw)
class Tables(unittest.TestCase):
 def wide(self, rows, count):
  w=Fake(rows)
  w.cols.extend({"name": f"Filler{i}", "title": f"Filler {i}", "key": f"filler-{i}",
                 "handle": f"h-{i}", "class": "EditField", "type": "InputField"} for i in range(count - len(w.cols)))
  return w
 def test_cursor_read_never_requests_selection(self):
  for single in (False, True):
   w=Fake([{"Key":"A"},{"Key":"B"},{"Key":"C"}])
   w.single=single
   w.index=1
   out=self.engine(w).run(request("table_read",columns=["Key"],read_mode="cursor",
                                   expect_count=3,_selection_mode="SINGLE_ROW" if single else "MULTI_ROW"))
   self.assertTrue(out["postcondition_verified"])
   self.assertEqual(out["rows"],[{"Key":key} for key in "ABC"])
   self.assertEqual(w.index,1)
   self.assertFalse(set(w.rpcs) & {"GET_SELECTED_ROWS","SELECT_ALL_ROWS","DESELECT_ALL_ROWS"})
   self.assertIsNone(out["selection_restored"])

 def test_cursor_slice_stops_without_claiming_a_total(self):
  w=Fake([{"Key":str(i)} for i in range(100)])
  out=self.engine(w).run(request("table_read",columns=["Key"],read_mode="cursor",offset=1,max_rows=2))
  self.assertTrue(out["success"])
  self.assertEqual(out["rows"],[{"Key":"1"},{"Key":"2"}])
  self.assertFalse(out["complete"])
  self.assertIsNone(out["row_count"])
  self.assertTrue(out["truncated"])
  self.assertLess(w.rpcs.count("GOTO_NEXT_ROW"),6)
  self.assertEqual(w.index,0)
  self.assertNotIn("GET_SELECTED_ROWS",w.rpcs)

 def test_cursor_empty_uses_no_selection_rpc_and_verifies_absent_cursor(self):
  w=Fake()
  out=self.engine(w).run(request("table_read",columns=["Key"],read_mode="cursor",expect_count=0))
  self.assertTrue(out["postcondition_verified"],out)
  self.assertTrue(out["complete"])
  self.assertEqual(out["row_count"],0)
  self.assertTrue(out["current_row_restored"])
  self.assertIsNone(out["selection_restored"])
  self.assertNotIn("GET_SELECTED_ROWS",w.rpcs)

 def test_cursor_read_does_not_fall_back_to_selection_when_ordinal_unproven(self):
  w=Fake([{"Key":key} for key in "AABC"])
  for row in w.rows:row.pop("N")
  w.index=2
  out=self.engine(w).run(request("table_read",columns=["Key"],read_mode="cursor",max_rows=1))
  self.assertFalse(out["success"],out)
  self.assertFalse(out["current_row_restored"])
  self.assertIsNone(out["selection_restored"])
  self.assertNotIn("GOTO_ROW",w.rpcs)

 def test_exact_path_table_read_on_deep_form_rechecks_identity(self):
  w=Fake([{"Key":"A"},{"Key":"B"}])
  w.table.update(key="form.Lines")
  w.form=lambda: ({"key":"window"},{"key":"form","handle":"form-h"},{"title":"Card","form_name":"Document.Card"})
  w.collection=lambda guid,key,middle=None: [w.table] if key=="form" else w.cols
  w.table_items=lambda form: self.fail("must not scan unrelated branches")
  w.postcondition=lambda request: {"success":True,"values":{}}
  obs=w.capture({"view":"table","element_paths":[["Lines"]],"table":"Lines","columns":["Key"]})
  self.assertEqual(obs["table"]["current_row"],{"Key":"A"})
  action=request("table_read",columns=["Key"],read_mode="cursor",max_rows=1,
                 snapshot_id=obs["snapshot_id"],expected_window="Card",expected_form="Document.Card")
  self.assertEqual(w.act(action)["table"]["rows"],[{"Key":"A"}])
  w.table["handle"]="replaced"
  w.rpcs.clear()
  with self.assertRaises(worker.Rejected):w.act(action)
  self.assertNotIn("GOTO_FIRST_ROW",w.rpcs)

 def scoped_table_page_change(self, trigger, **params):
  w=Fake([{"Key":key} for key in "ABC"])
  w.identity=lambda:None
  w.table.update(key="form.Pages.Active.Lines")
  pages={"name":"Pages","key":"form.Pages","class":"Group","type":"Pages","handle":"pages-h"}
  page={"name":"Active","key":"form.Pages.Active","class":"Group","type":"Page","handle":"page-h"}
  other=dict(page, name="Other", key="form.Pages.Other", handle="other-h")
  active=page
  w.guids.GET_CURRENT_PAGE="GET_CURRENT_PAGE"
  w.wire.decode_collection=lambda raw,key:raw
  w.form=lambda: ({"key":"window"},{"key":"form","handle":"form-h"},{"title":"Card","form_name":"Document.Card"})
  w.collection=lambda guid,key: {"form":[pages],pages["key"]:[page,other],page["key"]:[w.table],w.table["key"]:w.cols}[key]
  send=w.send
  collection=w.collection
  after_switch=[]
  def collect(guid,key):
   if active is other and key==w.table["key"]:after_switch.append(guid)
   return collection(guid,key)
  w.collection=collect
  def change_page(guid,*args,**kwargs):
   nonlocal active
   if guid=="GET_CURRENT_PAGE":return [active]
   result=send(guid,*args,**kwargs)
   if guid==trigger:active=other
   return result
  w.send=change_page
  observed={"view":"table","element_paths":[["Pages","Active","Lines"]],"table":"Lines","columns":["Key"]}
  obs=w.capture(observed)
  w.rpcs.clear()
  req=request("table_read",columns=["Key"],expect_count=3,
              snapshot_id=obs["snapshot_id"],expected_window="Card",expected_form="Document.Card",**params)
  with self.assertRaisesRegex(worker.Rejected,"inactive page"):w.act(req)
  self.assertIn(trigger,w.rpcs)
  self.assertEqual(w.rpcs[w.rpcs.index(trigger)+1:],[])
  with self.assertRaisesRegex(worker.Rejected,"inactive page"):w.capture(observed)
  self.assertEqual(after_switch,[])
  self.assertEqual(w.rpcs[w.rpcs.index(trigger)+1:],[])

 def test_scoped_table_rejects_page_change_during_cursor_traversal(self):
  self.scoped_table_page_change("GOTO_FIRST_ROW",read_mode="cursor")

 def test_scoped_table_rejects_page_change_during_bulk_selection(self):
  self.scoped_table_page_change("GET_SELECTED_ROWS",_selection_mode="MULTI_ROW")

 def test_cursor_starts_on_unfocused_table_without_claiming_restore(self):
  w=Fake([{"Key":"A"},{"Key":"B"}])
  send=w.send
  def unfocused(guid,*args,**kwargs):
   if guid=="GET_CURRENT_ROW" and "GOTO_FIRST_ROW" not in w.rpcs:return []
   return send(guid,*args,**kwargs)
  w.send=unfocused
  out=w.dispatch(request("table_read",columns=["Key"],read_mode="cursor",max_rows=2))
  self.assertTrue(out["success"],out)
  self.assertFalse(out["had_current_row"])
  self.assertFalse(out["current_row_restored"])
  self.assertEqual(out["rows"],[{"Key":"A"},{"Key":"B"}])
  self.assertNotIn("GET_SELECTED_ROWS",w.rpcs)
  self.assertNotIn("DESELECT_ALL_ROWS",w.rpcs)

 def test_single_row_read_preserves_cursor_and_selection(self):
  w=self.wide([{"Key":"A"},{"Key":"B"},{"Key":"C"}],130)
  w.single=True
  w.index=1
  w.selection=[1]
  out=self.engine(w).run(request("table_read",columns=["Key"],_selection_mode="SINGLE_ROW",
                                  max_rows=20,expect_count=3,expect_rows=[{"Key":n} for n in "ABC"]))
  self.assertTrue(out["postcondition_verified"])
  self.assertTrue(out["complete"])
  self.assertTrue(out["selection_restored"])
  self.assertTrue(out["current_row_restored"])
  self.assertEqual((w.index,w.selection),(1,[1]))
  self.assertNotIn("SELECT_ALL_ROWS",w.rpcs)
  self.assertNotIn("CHOOSE_ROW",w.rpcs)

 def test_equal_neighbours_cannot_pass_full_count_assertion(self):
  w=Fake([{"Key":"A"},{"Key":"B"},{"Key":"B"},{"Key":"C"}])
  w.single=True
  w.rows[1].pop("N")
  w.rows[2].pop("N")
  out=self.engine(w).run(request("table_read",columns=["Key"],_selection_mode="SINGLE_ROW",
                                  expect_count=2))
  self.assertEqual(out["reason"],"table_row_boundary_unverified")
  self.assertFalse(out["complete"])
  self.assertFalse(out["postcondition_verified"])
  self.assertIsNone(out["row_count"])
  self.assertEqual(out["rows"],[{"Key":"A"},{"Key":"B"}])

 def test_repeated_nonadjacent_descriptors_restore_exact_cursor_ordinal(self):
  w=Fake([{"Key":n} for n in "ABAB"])
  w.single=True
  for row in w.rows:row.pop("N")
  w.index=3
  w.selection=[3]
  result=self.engine(w).run(request("table_read",columns=["Key"],_selection_mode="SINGLE_ROW",expect_count=4))
  self.assertTrue(result["postcondition_verified"])
  self.assertEqual((w.index,w.selection),(3,[3]))

 def test_adjacent_duplicates_return_partial_and_restore_original_cursor(self):
  w=Fake([{"Key":n} for n in "ABBAB"])
  w.single=True
  for row in w.rows:row.pop("N")
  w.index=1
  w.selection=[1]
  result=self.engine(w).run(request("table_read",columns=["Key"],_selection_mode="SINGLE_ROW",expect_count=5))
  self.assertFalse(result["complete"])
  self.assertFalse(result["postcondition_verified"])
  self.assertTrue(result["current_row_restored"])
  self.assertEqual((w.index,w.selection),(1,[1]))

 def test_only_recognized_no_current_after_navigation_can_prove_empty(self):
  w=Fake()
  out=self.engine(w).run(request("table_read",columns=["Key"],_selection_mode="MULTI_ROW",
                                  expect_count=0,expect_rows=[]))
  self.assertTrue(out["postcondition_verified"])
  self.assertEqual(out["row_count"],0)
  w.wire.no_current_row=lambda raw,guid:False
  failed=self.engine(w).run(request("table_read",columns=["Key"],_selection_mode="MULTI_ROW",
                                     expect_count=0))
  self.assertFalse(failed["complete"])
  self.assertIsNone(failed["row_count"])

 def test_empty_baseline_allows_one_proven_add(self):
  w=Fake()
  out=self.engine(w).run(request("table_add",cells={"Key":"First"},_selection_mode="MULTI_ROW"))
  self.assertTrue(out["postcondition_verified"])
  self.assertEqual(out["before_row_count"],0)
  self.assertEqual(out["row_count"],1)
  self.assertEqual(w.rpcs.count("ADD_ROW"),1)

 def test_empty_add_refuses_single_or_unknown_mode_before_add_row(self):
  for mode in ("SINGLE_ROW",None):
   with self.subTest(mode=mode):
    w=Fake()
    w.single=mode=="SINGLE_ROW"
    out=self.engine(w).run(request("table_add",cells={"Key":"First"},_selection_mode=mode))
    self.assertEqual(out["reason"],"table_add_empty_requires_multi_row")
    self.assertFalse(out["add_dispatched"])
    self.assertNotIn("ADD_ROW",w.rpcs)
    self.assertEqual(w.writes,0)

 def test_partial_ab_b_c_restores_original_c_with_proven_unique_search(self):
  w=Fake([{"Key":n} for n in "ABBC"])
  w.single=True
  for row in w.rows:row.pop("N")
  w.index=3
  w.selection=[3]
  result=self.engine(w).run(request("table_read",columns=["Key"],_selection_mode="SINGLE_ROW",expect_count=4))
  self.assertEqual(result["rows"],[{"Key":"A"},{"Key":"B"}])
  self.assertIsNone(result["row_count"])
  self.assertFalse(result["complete"])
  self.assertFalse(result["postcondition_verified"])
  self.assertTrue(result["current_row_restored"])
  self.assertTrue(result["selection_restored"])
  self.assertEqual((w.index,w.selection),(3,[3]))

 def test_missing_after_read_blocks_alternate_key_or_batch_retry(self):
  class Unobservable(Fake):
   def send(self,guid,*args,**kwargs):
    result=super().send(guid,*args,**kwargs)
    if self.writes and guid=="GET_SELECTED_ROWS":
     raise worker.ReadNotReady("Add follow-up unavailable")
    return result

  w=Unobservable([{"Key":"existing"}])
  add=request("table_add",operation="action",cells={"Key":"new"})
  out=w.handle(add)
  self.assertTrue(out["outcome_unknown"])
  self.assertEqual(out["reason"],"table_add_outcome_unverified")
  self.assertIsNone(out["table"]["data_changed"])
  self.assertFalse(w.handle(add)["success"])
  self.assertEqual(w.rpcs.count("ADD_ROW"),1)

 def test_wide_table_inventory_read_and_exact_open(self):
  w=self.wide([{"Key":"A"}, {"Key":"B"}, {"Key":"C"}], 130)
  engine=self.engine(w)
  self.assertEqual(len(engine.describe({"table":"Lines"})["columns"]),130)
  self.assertEqual(engine.describe({"table":"Lines","columns":["Key"]})["current_row"],{"Key":"A"})
  read=engine.run(request('table_read',columns=['Key']))
  self.assertEqual(read["rows"], [{"Key":"A"}, {"Key":"B"}, {"Key":"C"}])
  opened=engine.run(request('table_open',row_match={'Key':'B'},expected_form='List',target_form='Card'))
  self.assertTrue(opened["row_activation_acknowledged"])
  self.assertEqual(opened["row"],{"Key":"B"})
  self.assertEqual(w.rpcs.count("CHOOSE_ROW"),1)
 def test_flat_column_limit_is_checked_before_dispatch(self):
  w=self.wide([{"Key":"A"}],TableEngine.MAX_COLUMNS+1)
  out=w.handle(request('table_open',row_match={'Key':'A'},expected_form='List',target_form='Card'))
  self.assertFalse(out["action_dispatched"])
  self.assertFalse(out["mutation_blocked"])
  self.assertIn(f"{TableEngine.MAX_COLUMNS} columns",out["message"])
  self.assertIn("narrower table",out["message"])
 def test_duplicate_title_beyond_old_limit_does_not_open_row(self):
  w=self.wide([{"Key":"A"}, {"Key":"B"}], 130)
  w.cols[-1]["title"]="Key"
  with self.assertRaisesRegex(worker.Rejected,"title is absent or ambiguous"):
   self.engine(w).run(request('table_open',row_match={'Key':'B'},expected_form='List',target_form='Card'))
  self.assertNotIn("CHOOSE_ROW", w.rpcs)
 def test_complete_value_not_found_search_reply_is_a_known_miss(self):
  class OperationError(RuntimeError):
   def __init__(self,status):self.status=status
  for action,match in [('table_open','B'),('table_select','B'),('table_open','missing')]:
   w=Fake([{'Key':'A'},{'Key':'B'},{'Key':'C'}]);w.wire.OperationError=OperationError;original=w.send
   def send(guid,*args,**kw):
    result=original(guid,*args,**kw)
    if guid=='GOTO_ROW' and kw.get('middle',{}).get('fields') and result is False:raise OperationError(12)
    return result
   w.send=send;r=self.engine(w).run(request(action,row_match={'Key':match},expected_form='List',target_form='Card') if action=='table_open' else request(action,row_match={'Key':match}));self.assertEqual(r['success'],match=='B');self.assertEqual(w.rpcs.count('CHOOSE_ROW'),int(action=='table_open' and match=='B'))
 def test_other_search_status_or_incomplete_timeout_is_never_normalized(self):
  class OperationError(RuntimeError):
   def __init__(self,status):self.status=status
  for error in [OperationError(13),TimeoutError('incomplete reply')]:
   w=Fake([{'Key':'A'},{'Key':'B'}]);w.wire.OperationError=OperationError;original=w.send
   def send(guid,*args,**kw):
    if guid=='GOTO_ROW':raise error
    return original(guid,*args,**kw)
   w.send=send
   with self.assertRaises(type(error)):self.engine(w).run(request('table_open',row_match={'Key':'B'},expected_form='List',target_form='Card'))
   self.assertNotIn('CHOOSE_ROW',w.rpcs)
 def test_value_not_found_on_choose_is_not_treated_as_search_miss(self):
  class OperationError(RuntimeError):
   def __init__(self):self.status=12
  w=Fake([{'Key':'A'},{'Key':'B'}]);w.wire.OperationError=OperationError;original=w.mutate
  def mutate(guid,*args,**kw):
   if guid=='CHOOSE_ROW':raise OperationError()
   return original(guid,*args,**kw)
  w.mutate=mutate
  with self.assertRaises(OperationError):self.engine(w).run(request('table_open',row_match={'Key':'B'},expected_form='List',target_form='Card'))
 def test_open_unique_existing_row_activates_once_without_cell_write(self):
  for version in ['8.3.27.2325','8.5.1.1522']:
   w=Fake([{'Key':'A','Text':'one'},{'Key':'B','Text':'two'}]);w.client.platform_version=version
   r=self.engine(w).run(request('table_open',row_match={'Key':'B'},expected_form='Catalog.Items.List',target_form='Catalog.Items.Card'))
   self.assertTrue(r['success']);self.assertTrue(r['row_activation_acknowledged']);self.assertFalse(r['postcondition_verified']);self.assertIsNone(r['data_changed']);self.assertEqual(w.rpcs.count('CHOOSE_ROW'),1);self.assertEqual(w.writes,0);self.assertEqual(w.rows[w.index]['Key'],'B')
 def test_open_ambiguous_missing_or_unproven_row_never_activates(self):
  for rows,match,version in [([{'Key':'A'},{'Key':'A'}],'A','8.5.1.1522'),([{'Key':'A'},{'Key':'B'}],'missing','8.5.1.1522'),([{'Key':'A'}],'A','8.3.27.2325')]:
   w=Fake(rows);w.client.platform_version=version;r=self.engine(w).run(request('table_open',row_match={'Key':match},expected_form='List',target_form='Card'));self.assertFalse(r['success']);self.assertNotIn('CHOOSE_ROW',w.rpcs);self.assertEqual(w.writes,0)
 def test_open_singleton_modern_fallback_is_proved_before_activation(self):
  w=Fake([{'Key':'A'}]);r=self.engine(w).run(request('table_open',row_match={'Key':'A'},expected_form='List',target_form='Card'));self.assertTrue(r['row_activation_acknowledged']);self.assertEqual(w.rpcs.count('CHOOSE_ROW'),1)
 def test_modern_open_uses_current_row_even_when_selection_is_empty_or_multiple(self):
  for selection in ([], [{'Key':'A'}, {'Key':'C'}]):
   w = Fake([{'Key':'A'}, {'Key':'B'}, {'Key':'C'}])
   send = w.send
   def read(guid, *args, **kwargs):
    if guid == 'GET_SELECTED_ROWS':
     return selection
    return send(guid, *args, **kwargs)
   w.send = read
   result = w.handle(request('table_open', operation='action', row_match={'Key':'B'},
                             expected_form='List', target_form='Card'))
   self.assertTrue(result['success'])
   self.assertEqual(w.rpcs.count('CHOOSE_ROW'), 1)
   self.assertEqual(w.rows[w.index]['Key'], 'B')

 def test_open_refuses_unproven_current_row_without_breaking_transport(self):
  for size, version in [(3, '8.5.1.1522'), (1, '8.5.1.1522'), (3, '8.3.27.2325')]:
   w = Fake([{'Key':str(i)} for i in range(size)])
   w.client.platform_version = version
   engine = self.engine(w)
   original = engine.activate_row
   def activate(*args):
    send = w.send
    missing = 'GET_CURRENT_ROW' if size == 1 or version.startswith('8.5.') else 'GET_SELECTED_ROWS'
    def read(guid, *args, **kwargs):
     return [] if guid == missing else send(guid, *args, **kwargs)
    w.send = read
    return original(*args)
   engine.activate_row = activate
   w.dispatch = engine.run
   result = w.handle(request('table_open', operation='action', row_match={'Key':'0'},
                             expected_form='List', target_form='Card'))
   self.assertEqual(result['reason'], 'current_row_unproven')
   self.assertEqual(result['transport_state'], 'usable')
   self.assertFalse(w.mutations_blocked)
   self.assertNotIn('CHOOSE_ROW', w.rpcs)

 def test_open_rejects_missing_or_identical_target_before_row_navigation(self):
  for args in [{},{'expected_form':'List'},{'target_form':'Card'},{'expected_form':'List','target_form':'List'}]:
   w=Fake([{'Key':'A'}])
   with self.assertRaises(worker.Rejected):self.engine(w).run(request('table_open',row_match={'Key':'A'},**args))
   self.assertEqual(w.rpcs,[])
 def test_row_drift_before_choose_is_not_activated(self):
  w=Fake([{'Key':'A'},{'Key':'B'}]);engine=self.engine(w);native=engine.native_select
  def selected(*args, **kwargs):
   row,reason=native(*args, **kwargs);w.index=0;return row,reason
  engine.native_select=selected
  with self.assertRaisesRegex(worker.Rejected,'Target row changed'):engine.run(request('table_open',row_match={'Key':'B'},expected_form='List',target_form='Card'))
  self.assertNotIn('CHOOSE_ROW',w.rpcs)
 def test_disabled_or_editing_table_does_not_activate(self):
  w=Fake([{'Key':'A'},{'Key':'B'}]);original=w.send
  def send(guid,*args,**kw):return False if guid=='CURRENT_ENABLE' else original(guid,*args,**kw)
  w.send=send
  with self.assertRaises(worker.Rejected):self.engine(w).run(request('table_open',row_match={'Key':'B'},expected_form='List',target_form='Card'))
  self.assertNotIn('CHOOSE_ROW',w.rpcs)
 def engine(self,w):return TableEngine(w,worker.Rejected)
 def test_checkbox_cell_delta_and_readback(self):
  w=Fake([{'Key':'A','Text':'No','Private':''}]);w.cols[1]['type']='CheckBoxField'
  r=self.engine(w).run(request('table_set',row_match={'Key':'A'},cells={'Text':True}));self.assertTrue(r['success']);self.assertEqual(r['cells'],{'Text':True});self.assertEqual(w.writes,1)
  r=self.engine(w).run(request('table_set',row_match={'Key':'A'},cells={'Text':True}));self.assertTrue(r['success']);self.assertEqual(w.writes,1)
 def test_checkbox_row_drift_after_value_read_never_toggles(self):
  w=Fake([{'Key':'A','Text':'No','Private':''},{'Key':'B','Text':'No','Private':''}]);w.cols[1]['type']='CheckBoxField';base=w.send
  def send(g,*args,**kw):
   value=base(g,*args,**kw)
   if g=='GET_CELL_TEXT':w.index=0
   return value
  w.send=send
  with self.assertRaises(worker.Rejected):self.engine(w).run(request('table_set',row_match={'Key':'B'},cells={'Text':True}))
  self.assertEqual(w.writes,0);self.assertEqual([r['Text'] for r in w.rows],['No','No'])
 def test_checkbox_text_write_is_rejected_before_row_change(self):
  w=Fake([{'Key':'A','Text':'No','Private':''}]);w.cols[1]['type']='CheckBoxField'
  with self.assertRaises(worker.Rejected):self.engine(w).run(request('table_set',row_match={'Key':'A'},cells={'Text':'Yes'}))
  self.assertEqual(w.writes,0)
 def test_read_projection_filter_paging_and_duplicate_counts(self):
  w=Fake([{'Key':'A','Text':'x','Private':'secret'},{'Key':'A','Text':'x','Private':'secret'},{'Key':'B','Text':'y','Private':'secret'}])
  r=self.engine(w).run(request('table_read',columns=['Text'],row_match={'Key':'A'},offset=1,max_rows=1,expect_count=2,expect_rows=[{'Text':'x'}]))
  self.assertEqual(r['rows'],[{'Text':'x'}]);self.assertEqual(r['row_count'],2);self.assertTrue(r['postcondition_verified']);self.assertNotIn('secret',str(r));self.assertEqual(w.writes,0)
 def test_duplicate_and_absent_match_never_edit(self):
  for match in ['A','missing']:
   w=Fake([{'Key':'A','Text':'old'},{'Key':'A','Text':'old'}]);r=self.engine(w).run(request('table_set',row_match={'Key':match},cells={'Text':'new'}))
   self.assertFalse(r['success']);self.assertFalse(r['data_changed']);self.assertEqual(w.writes,0)
 def test_unique_selection_and_set_verify_target(self):
  w=Fake([{'Key':'A','Text':'old'},{'Key':'B','Text':'old'}]);r=self.engine(w).run(request('table_set',row_match={'Key':'B'},cells={'Text':'new'}))
  self.assertTrue(r['postcondition_verified']);self.assertEqual(w.rows[0]['Text'],'old');self.assertEqual(w.rows[1]['Text'],'new')
 def test_focus_redirect_cannot_write_another_row(self):
  w=Fake([{'Key':'A','Text':'old'},{'Key':'B','Text':'old'}]);w.redirect=True
  with self.assertRaises(worker.Rejected):self.engine(w).run(request('table_set',row_match={'Key':'B'},cells={'Text':'new'}))
  self.assertEqual(w.writes,0);self.assertEqual(w.rows[0]['Text'],'old')
 def test_add_fills_and_finishes_row(self):
  w=Fake([{'Key':'Seed','Text':'seed'}]);r=self.engine(w).run(request('table_add',cells={'Key':'A','Text':'value'}))
  self.assertTrue(r['success']);self.assertTrue(r['selection_changed']);self.assertEqual(w.rows[-1]['Text'],'value');self.assertFalse(w.editing)
 def test_readonly_and_unknown_column_refuse_before_effect(self):
  for readonly,col in [(True,'Key'),(False,'unknown')]:
   w=Fake();w.readonly=readonly
   with self.assertRaises(worker.Rejected):self.engine(w).run(request('table_add',cells={col:'A'}))
   self.assertFalse(w.dispatched);self.assertEqual(w.writes,0)
 def test_empty_write_refused_before_any_effect(self):
  w=Fake()
  with self.assertRaises(worker.Rejected):self.engine(w).run(request('table_add',cells={'Key':''}))
  self.assertFalse(w.dispatched);self.assertEqual(w.writes,0)
 def test_single_selection_cannot_claim_complete_one_row(self):
  w=Fake([{'Key':'A'}]);w.single=True
  r=self.engine(w).run(request('table_read',columns=['Key']));self.assertFalse(r['success']);self.assertEqual(r['reason'],'table_rows_unavailable')
 def test_final_readback_detects_handler_change_to_earlier_cell(self):
  w=Fake([{'Key':'Seed','Text':'seed'}]);w.alter=True
  with self.assertRaises(worker.Rejected):self.engine(w).run(request('table_add',cells={'Key':'A','Text':'value'}))
 def test_lost_write_breaks_channel_without_replay(self):
  w=Fake([{'Key':'A','Text':'old'}]);w.lose=True;a=request('table_set',row_match={'Key':'A'},cells={'Text':'new'})
  r=worker.Worker.handle(w,a);self.assertTrue(r['outcome_unknown']);self.assertTrue(w.broken);effects=w.writes
  r=worker.Worker.handle(w,a);self.assertFalse(r['success']);self.assertEqual(w.writes,effects)
 def test_unavailable_cell_never_passes_empty_text_assertion(self):
  w=Fake([{'Key':'A','Text':None}]);r=self.engine(w).run(request('table_read',columns=['Text'],expect_rows=[{'Text':''}]))
  self.assertFalse(r['success']);self.assertIsNone(r['rows'][0]['Text'])
class ReviewRegressions(unittest.TestCase):
 def test_no_current_does_not_prove_empty(self):
  class NoCurrent(Fake):
   def send(self,guid,*a,**kw):
    return [] if guid=='GET_CURRENT_ROW' else super().send(guid,*a,**kw)
  for w in [Fake(),NoCurrent([{'Key':'A'}])]:
   w.single=True;r=TableEngine(w,worker.Rejected).run(request('table_read',columns=['Key'],expect_count=0,expect_rows=[]))
   self.assertFalse(r['success']);self.assertFalse(r['postcondition_verified']);self.assertIsNone(r['row_count'])
   self.assertFalse(r["selection_changed"])
   self.assertNotIn("DESELECT_ALL_ROWS",w.rpcs)
   self.assertNotIn("SELECT_ALL_ROWS",w.rpcs)
   self.assertEqual(r["reason"],"table_current_row_unavailable")
 def test_multi_row_model_allows_bulk_when_current_row_is_missing(self):
  class NoCurrent(Fake):
   def send(self,guid,*a,**kw):
    return [] if guid=="GET_CURRENT_ROW" else super().send(guid,*a,**kw)
  w=NoCurrent([{"Key":"A"},{"Key":"B"}])
  engine=TableEngine(w,worker.Rejected)
  multi=engine.run(request("table_read",columns=["Key"],_selection_mode="MULTI_ROW"))
  self.assertEqual(multi["row_count"],2)
 def test_batch_checks_selection_mode_for_each_table_step_before_navigation(self):
  class Batch(Fake):
   def identity(self):pass
   def form(self):return {"key":"window"},{"handle":"form-h"},{"title":"Card","form_name":"Fixture"}
   def postcondition(self,request):return {"success":True,"values":{}}
   def send(self,guid,*a,**kw):
    if guid=="GET_CURRENT_ROW" and not self.single and "GOTO_ROW" not in self.rpcs:return []
    return super().send(guid,*a,**kw)
  for action,params in [("table_read",dict(columns=["Key"])),("table_set",dict(row_match={"Key":"A"},cells={"Text":"New"}))]:
   for single in (False,True):
    w=Batch([{"Key":"A","Text":"Old"},{"Key":"B","Text":"Old"}])
    w.single=single
    w.snapshots["start"]={"signature":("window","form-h","Card"),"elements":[w.table]}
    step=request(action,expected_window="Card",expected_form="Fixture",
                 _selection_mode="SINGLE_ROW" if single else "MULTI_ROW",**params)
    packet=dict(operation="batch",action="batch",snapshot_id="start",expected_window="Card",
                expected_form="Fixture",steps=[step])
    result=worker.Worker.dispatch(w,packet)
    if single:
     self.assertFalse(w.writes)
     self.assertNotIn("SELECT_ALL_ROWS",w.rpcs)
     if action == "table_set":
      self.assertNotIn("DESELECT_ALL_ROWS",w.rpcs)
      self.assertEqual(result["reason"],"table_single_selection")
      self.assertFalse(result["action_dispatched"])
     else:
      self.assertTrue(result["success"])
      self.assertTrue(result["results"][0]["table"]["selection_restored"])
    else:
     self.assertTrue(result["success"])
     self.assertIn("SELECT_ALL_ROWS",w.rpcs)
     self.assertEqual(w.writes,int(action=="table_set"))
 def test_cancelled_add_never_overwrites_current_row(self):
  class Cancel(Fake):
   def mutate(self,guid,*a,**kw):
    if guid=='ADD_ROW':self.dispatched=True;return
    return super().mutate(guid,*a,**kw)
  w=Cancel([{'Key':'Existing','Text':'old'}])
  with self.assertRaises(worker.Rejected):TableEngine(w,worker.Rejected).run(request('table_add',cells={'Key':'new','Text':'new'}))
  self.assertEqual(w.writes,0);self.assertEqual(w.rows[0]['Text'],'old')
 def test_redirect_after_added_row_proof_cannot_rebind_anchor(self):
  class Redirect(Fake):
   moved=False
   def send(self,guid,*a,**kw):
    result=super().send(guid,*a,**kw)
    if guid=='GET_CURRENT_ROW' and len(self.rows)==2 and not self.moved:self.moved=True;self.index=0
    return result
  w=Redirect([{'Key':'Existing','Text':'old'}])
  with self.assertRaises(worker.Rejected):TableEngine(w,worker.Rejected).run(request('table_add',cells={'Key':'new','Text':'value'}))
  self.assertEqual(w.rows[0]['Text'],'old');self.assertEqual(w.writes,1)
 def test_end_edit_redirect_never_rebinds_anchor(self):
  class Redirect(Fake):
   def mutate(self,guid,*a,**kw):
    super().mutate(guid,*a,**kw)
    if guid=='END_EDIT_ROW':self.index=0
  w=Redirect([{'Key':'A','Text':'new','Private':'old-A'},{'Key':'B','Text':'old-B','Private':'old-B'}])
  with self.assertRaises(worker.Rejected):TableEngine(w,worker.Rejected).run(request('table_set',row_match={'Key':'B'},cells={'Text':'new','Private':'secret2'}))
  self.assertEqual(w.rows[0]['Private'],'old-A');self.assertEqual(w.rows[1]['Private'],'old-B');self.assertEqual(w.rows[1]['Text'],'new')
 def test_final_window_and_fields_use_one_capture(self):
  class W(Fake):
   def __init__(self):super().__init__();self.snapshots={'s':{'signature':('window','form-h','Card'),'elements':[self.table]}};self.captures=[]
   def postcondition(self,r):return worker.Worker.postcondition(self,r)
   def wait_capture(self,r,*a,**kw):return worker.Worker.wait_capture(self,r,*a,**kw)
   def identity(self):pass
   def capture(self,r):self.captures.append(r);return {'success':True,'window':{'title':'Other'},'values':{'Status':'Done'}}
  w=W();w.client=type('Client',(),{})();original=worker.TableEngine
  class Engine:
   def __init__(self,*a):pass
   def run(self,*a):return {'success':True,'postcondition_verified':True}
  try:
   worker.TableEngine=Engine;r=worker.Worker.act(w,{'action':'table_read','snapshot_id':'s','expected_window':'Card','wait_timeout_ms':0,'expect':{'window':'Card','fields':{'Status':'Done'}}})
   self.assertFalse(r['success']);self.assertFalse(r['postcondition_verified']);self.assertEqual(len(w.captures),1)
  finally:worker.TableEngine=original
class LegacySelection(unittest.TestCase):
 def run_select(self,rows,match='B',version='8.3.27.2325'):
  w=Fake(rows);w.client.platform_version=version
  result=TableEngine(w,worker.Rejected).run(request('table_select',row_match={'Key':match}))
  self.assertNotIn('DESELECT_ALL_ROWS',w.rpcs);self.assertNotIn('SELECT_ALL_ROWS',w.rpcs);self.assertNotIn('GET_CURRENT_ROW',w.rpcs)
  self.assertLess(len(w.rpcs),50);self.assertEqual(w.writes,0)
  return w,result
 def test_unique_first_middle_and_last_avoid_all_rows(self):
  for target in ['A','B','C']:
   w,r=self.run_select([{'Key':'A'},{'Key':'B'},{'Key':'C'}],target)
   self.assertTrue(r['success']);self.assertEqual(r['row']['Key'],target);self.assertEqual(w.selection,[w.index])
 def test_duplicate_and_missing_never_claim_unique(self):
  for rows,reason in [([{'Key':'B'},{'Key':'A'},{'Key':'B'}],'ambiguous_row'),([{'Key':'A'},{'Key':'C'}],'row_not_found')]:
   _,r=self.run_select(rows);self.assertFalse(r['success']);self.assertEqual(r['reason'],reason)
 def test_singleton_or_identical_legacy_rows_are_unproven(self):
  for count in [1,2,3]:
   w=Fake([{'Key':'B'}]*count);w.rows=[{'Key':'B'}]*count;w.client.platform_version='8.3.27.2325'
   r=TableEngine(w,worker.Rejected).run(request('table_select',row_match={'Key':'B'}));self.assertEqual(r['reason'],'row_uniqueness_unproven');self.assertEqual(w.writes,0)
 def test_modern_singleton_uses_proven_bulk_fallback(self):
  w=Fake([{'Key':'B'}]);r=TableEngine(w,worker.Rejected).run(request('table_select',row_match={'Key':'B'}));self.assertTrue(r['success']);self.assertIn('SELECT_ALL_ROWS',w.rpcs)
 def test_modern_fallback_returns_only_fresh_verified_projection(self):
  w=Fake([{'Key':'B','Text':'old'}]);original=w.send
  def changed(guid,*args,**kwargs):
   if guid=='GOTO_ROW' and 'SELECT_ALL_ROWS' in w.rpcs:w.rows[0]['Text']='changed'
   return original(guid,*args,**kwargs)
  w.send=changed
  with self.assertRaises(worker.Rejected):TableEngine(w,worker.Rejected).run(request('table_select',row_match={'Key':'B'},columns=['Text']))
 def test_legacy_unsupported_bulk_fails_before_action(self):
  for action,args in [('table_read',{'columns':['Key']}),('table_set',{'row_match':{'Key':'B'},'cells':{'Text':'new'}}),('table_add',{'cells':{'Text':'new'}})]:
   w=Fake([{'Key':'B','Text':'old'}]);w.client.platform_version='8.3.27.2325'
   with self.assertRaises(worker.Rejected):TableEngine(w,worker.Rejected).run(request(action,**args))
   self.assertFalse(w.dispatched);self.assertEqual(w.writes,0)
 def test_bad_version_or_wildcard_never_navigates(self):
  for version,match in [('unknown','B'),('8.3.27.2325','B*'),('8.3.27.2325','B?')]:
   w=Fake([{'Key':'B'}]);w.client.platform_version=version
   with self.assertRaises(worker.Rejected):TableEngine(w,worker.Rejected).run(request('table_select',row_match={'Key':match}))
   self.assertFalse(w.dispatched)

if __name__=='__main__':unittest.main()
