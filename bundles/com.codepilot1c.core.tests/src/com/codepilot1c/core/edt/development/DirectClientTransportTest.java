// SPDX-License-Identifier: AGPL-3.0-only
package com.codepilot1c.core.edt.development;
import org.junit.Test;import static org.junit.Assert.*;import java.util.*;
public class DirectClientTransportTest {
 @Test public void unknownOperationDoesNotImplyBrokenTransport(){assertFalse(DirectClientTransport.shouldClose(Map.of("state","outcome_unknown","transport_state","usable")));assertTrue(DirectClientTransport.shouldClose(Map.of("state","outcome_unknown","transport_state","broken")));}
 @Test public void legacyFailuresRemainFailClosed(){assertTrue(DirectClientTransport.shouldClose(Map.of("state","transport_failed")));assertTrue(DirectClientTransport.shouldClose(Map.of("state","outcome_unknown")));assertFalse(DirectClientTransport.shouldClose(Map.of("success",true)));}
 @Test public void provenUnsentWorkerRequestCannotBecomeUnknownMutation(){var f=new DirectClientTransport.WorkerFailure(false,Map.of("failure_kind","worker_unavailable_before_request"),null);var r=DirectClientTransport.failure(f,true);assertEquals(false,r.get("outcome_unknown"));assertEquals(false,r.get("action_dispatched"));assertEquals("not_dispatched",r.get("execution_state"));}
 @Test public void sentRequestLostReplyNeverClaimsNoDispatch(){var r=DirectClientTransport.failure(new DirectClientTransport.WorkerFailure(true,Map.of("failure_kind","worker_reply_timeout"),null),true);assertEquals(true,r.get("outcome_unknown"));assertFalse(r.containsKey("action_dispatched"));assertEquals("not_proven",r.get("action_dispatch_state"));assertEquals(false,r.get("retry_safe"));}
 @Test public void observationFailureCannotClaimAnUnknownMutation(){var r=DirectClientTransport.failure(new DirectClientTransport.WorkerFailure(true,Map.of("failure_kind","worker_reply_timeout"),null),false);assertEquals(false,r.get("outcome_unknown"));assertEquals(false,r.get("action_dispatched"));}
 @Test public void genericFailureAfterRequestRemainsConservative(){assertEquals(true,DirectClientTransport.failure(new java.io.IOException("private value"),true).get("outcome_unknown"));assertFalse(AgentResponses.JSON.toJson(DirectClientTransport.failure(new java.io.IOException("private value"),true)).contains("private value"));}
 @Test public void unicodePayloadBoundCheckedBeforeAnyClaim(){assertThrows(IllegalArgumentException.class,()->DirectClientTransport.validatePayload(Map.of("value","я".repeat(70000))));DirectClientTransport.validatePayload(Map.of("value","normal"));}
 @Test public void summaryPreservesSafeFailureEvidence(){var diagnostics=Map.of("failure_kind","wire_timeout","worker_pid",123);var full=Map.<String,Object>of("success",false,"state","transport_failed","transport_state","broken","execution_state","not_dispatched","diagnostics",diagnostics,"reason","TimeoutError");var r=DirectTestClientService.present(full,Map.of("action","close","response_mode","summary"),"op");assertEquals(diagnostics,r.get("diagnostics"));assertEquals("broken",r.get("transport_state"));assertEquals("not_dispatched",r.get("execution_state"));}
 @Test public void exactUtf8PayloadLimitReservesNewlineOnWorkerSide(){int overhead=AgentResponses.JSON.toJson(Map.of("value","")).getBytes(java.nio.charset.StandardCharsets.UTF_8).length;String value="x".repeat(128*1024-overhead);DirectClientTransport.validatePayload(Map.of("value",value));assertThrows(IllegalArgumentException.class,()->DirectClientTransport.validatePayload(Map.of("value",value+"x")));}
 @Test public void oversizedBatchSummaryRetainsProvenStepCounts(){var full=Map.<String,Object>of("success",false,"state","result_too_large","payload_truncated",true,"execution_success",true,"finished_steps",3,"passed_steps",3,"verified_steps",2);var summary=DirectTestClientService.present(full,Map.of("action","batch","response_mode","summary","steps",List.of(Map.of(),Map.of(),Map.of())),"op");assertEquals(3,summary.get("finished_steps"));assertEquals(3,summary.get("passed_steps"));assertEquals(2,summary.get("verified_steps"));assertEquals(true,summary.get("payload_truncated"));assertEquals(true,summary.get("execution_success"));}
 @org.junit.Test public void correlationMetadataMustFitBeforeClaim(){var payload=Map.<String,Object>of("code","x".repeat(128*1024-30));DirectClientTransport.validatePayload(payload);org.junit.Assert.assertThrows(IllegalArgumentException.class,()->DirectClientTransport.wirePayload(payload,"a".repeat(64)));}
 @Test public void brokenTransportRecoveryRequiresProofThatActionWasNotDispatched(){
  var known=new java.util.LinkedHashMap<String,Object>(Map.of("transport_state","broken","execution_state","not_dispatched","action_dispatched",false,"outcome_unknown",false));
  DirectClientTransport.describeRecovery(known,"client");
  assertEquals("restart_owned_client_then_observe_and_retry",known.get("recovery"));
  assertNotNull(known.get("next_call"));
  known.put("outcome_unknown",true);
  known.remove("recovery");
  DirectClientTransport.describeRecovery(known,"client");
  assertFalse(known.containsKey("recovery"));
 }
 @Test public void distinguishesZeroByteActiveWindowTimeoutFromOtherFailures(){
  var data=new java.util.LinkedHashMap<String,Object>(Map.of("failure_kind","wire_timeout",
      "last_rpc_method","GET_ACTIVE_WINDOW","last_rpc_phase","incomplete_exchange","last_rpc_bytes_received",0,"last_rpc_socket_send_completed",true));
  var outcome=Map.<String,Object>of("transport_state","broken","diagnostics",data);
  assertTrue(DirectClientTransport.activeWindowWithoutReply(outcome));
  data.put("last_rpc_bytes_received",5);
  assertFalse(DirectClientTransport.activeWindowWithoutReply(outcome));
  data.remove("last_rpc_bytes_received");
  assertFalse(DirectClientTransport.activeWindowWithoutReply(outcome));
  data.put("last_rpc_bytes_received",0);
  data.put("failure_kind","worker_reply_timeout");
  assertFalse(DirectClientTransport.activeWindowWithoutReply(outcome));
 }
 @Test public void snapshotsOnlyPriorEventsAndPreservesNewerEvidenceAcrossSaves(){
  var earlier=Map.of("completed_at","2026-12-02T00:00:01Z","duration_ms",25,"hidden","omit");
  var later=Map.of("completed_at","2026-12-02T00:00:03Z","duration_ms",50);
  var state=new java.util.LinkedHashMap<String,Object>(Map.of("last_form_read",earlier,"last_screenshot",later));
  var evidence=DirectTestClientService.priorEvidence(state,java.time.Instant.parse("2026-12-02T00:00:02Z"));
  assertFalse(evidence.containsKey("last_screenshot"));
  assertEquals(1000L,((Map<?,?>)evidence.get("last_form_read")).get("gap_to_failed_read_ms"));
  assertFalse(((Map<?,?>)evidence.get("last_form_read")).containsKey("hidden"));
  var stale=new java.util.LinkedHashMap<String,Object>(Map.of("last_screenshot",earlier));
  DirectTestClientService.preserveEvidence(state,stale);
  assertEquals(later,stale.get("last_screenshot"));
 }
 @Test public void largeLifecycleSaveEvictsEvidenceBeforeWritingUnreadableState(){
  var state=Map.<String,Object>of("lifecycle","f".repeat(32630),"last_screenshot",
      Map.of("completed_at","2026-12-02T00:00:03Z","duration_ms",50,"extra","e".repeat(512)));
  var data=DirectTestClientService.serializeClientState(state);
  var json=new String(data,java.nio.charset.StandardCharsets.UTF_8);
  assertTrue(data.length<=32768);
  assertTrue(json.contains("lifecycle"));
  assertFalse(json.contains("last_screenshot"));
 }

 @Test public void acknowledgedCursorMovementRequiresObservationNotReplay(){
  var info=new LinkedHashMap<String,Object>(Map.of("failure_kind","wire_timeout","last_rpc_method","GET_SELECTED_ROWS",
    "last_rpc_phase","incomplete_exchange","last_rpc_socket_send_completed",true,"last_rpc_bytes_received",0,
    "observation_reconnect_available",true,"interrupted_table_read",true,"last_rpc_kind","read"));
  var result=new LinkedHashMap<String,Object>(Map.of("transport_state","broken","action_dispatched",true,
    "outcome_unknown",false,"execution_state","partial_completed","diagnostics",info));
  DirectClientTransport.describeRecovery(result,"owned");
  assertEquals("observe_original_client",result.get("recovery"));
  assertFalse(DirectClientTransport.shouldClose(result));
  info.put("last_rpc_bytes_received",1);
  assertTrue(DirectClientTransport.shouldClose(result));
  info.put("last_rpc_bytes_received",0);
  info.put("last_rpc_method","GOTO_NEXT_ROW");
  assertTrue(DirectClientTransport.shouldClose(result));
 }
 @Test public void cursorModeIsOnlyForTableReadAndAvailableInSteps(){
  var args=new LinkedHashMap<String,Object>(Map.of("action","table_read","snapshot_id","owned","expected_window","List",
    "table","Rows","columns",List.of("Code"),"read_mode","cursor"));
  DirectTestClientService.validateAction(args);
  args.put("read_mode","invalid");
  assertThrows(IllegalArgumentException.class,()->DirectTestClientService.validateAction(args));
  args.put("read_mode","cursor");args.put("action","table_select");args.remove("columns");args.put("row_match",Map.of("Code","A"));
  assertThrows(IllegalArgumentException.class,()->DirectTestClientService.validateAction(args));
  var schema=com.google.gson.JsonParser.parseString(new com.codepilot1c.core.tools.development.EdtFormActionTool()
    .getParameterSchema()).getAsJsonObject().getAsJsonObject("properties");
  for(var props:List.of(schema,schema.getAsJsonObject("steps").getAsJsonObject("items").getAsJsonObject("properties")))
   assertTrue(props.has("read_mode"));
 }
 @Test public void tableObservationRequiresOneMatchingPath(){
  var args=new LinkedHashMap<String,Object>(Map.of("view","table","table","Rows","element_paths",List.of(List.of("Group","Rows"))));
  DirectTestClientService.validateObservationPaths(args);
  args.put("table","Other");
  assertThrows(IllegalArgumentException.class,()->DirectTestClientService.validateObservationPaths(args));
  args.put("element_paths",List.of(List.of("Rows"),List.of("Other")));
  assertThrows(IllegalArgumentException.class,()->DirectTestClientService.validateObservationPaths(args));
 }
 @Test public void reconnectRequiresNoReplyAndNoDispatch(){
  var record=new LinkedHashMap<String,Object>(Map.of("transport_state","broken","action_dispatched",false,
    "outcome_unknown",false,"execution_state","not_dispatched","diagnostics",Map.of(
    "failure_kind","wire_timeout","last_rpc_method","GET_ACTIVE_WINDOW","last_rpc_phase","incomplete_exchange",
    "last_rpc_socket_send_completed",true,"last_rpc_bytes_received",0,"observation_reconnect_available",true)));
  assertFalse(DirectClientTransport.shouldClose(record));
  DirectClientTransport.describeRecovery(record,"owned");
  assertEquals("observe_original_client",record.get("recovery"));
  record.put("outcome_unknown",true);
  assertTrue(DirectClientTransport.shouldClose(record));
 }

 @Test public void batchTableModesAreScopedToEachFormAndNeverWrittenToTheJournal(){
  var read=Map.<String,Object>of("action","table_read","table","Lines","expected_form","First");
  var set=Map.<String,Object>of("action","table_set","table","Lines","expected_form","Second");
  var inherited=Map.<String,Object>of("action","table_add","table","Lines");
  var payload=Map.<String,Object>of("action","batch","expected_form","First","steps",List.of(read,set,inherited));
  var wire=DirectClientTransport.wirePayload(payload,"id");
  DirectClientTransport.attachTableModes(wire,(form,table)->form.equals("First")?"MULTI_ROW":"SINGLE_ROW");
  var steps=(List<?>)wire.get("steps");
  assertEquals("MULTI_ROW",((Map<?,?>)steps.get(0)).get("_selection_mode"));
  assertEquals("SINGLE_ROW",((Map<?,?>)steps.get(1)).get("_selection_mode"));
  assertEquals("First",((Map<?,?>)steps.get(2)).get("_selection_form"));
  assertEquals("MULTI_ROW",((Map<?,?>)steps.get(2)).get("_selection_mode"));
  var standalone=DirectClientTransport.wirePayload(
      Map.of("action","table_add","table","Lines","expected_form","Second"),"id");
  DirectClientTransport.attachTableModes(standalone,(form,table)->"SINGLE_ROW");
  assertEquals("SINGLE_ROW",standalone.get("_selection_mode"));
  assertFalse(AgentResponses.JSON.toJson(payload).contains("_selection"));
 }
}
