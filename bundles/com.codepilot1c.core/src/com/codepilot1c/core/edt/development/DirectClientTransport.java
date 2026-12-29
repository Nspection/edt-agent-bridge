// SPDX-License-Identifier: AGPL-3.0-only
package com.codepilot1c.core.edt.development;
import java.util.*;
/** Transport health and operation outcome are independent; never infer delivery from a timeout. */
public final class DirectClientTransport {
 private DirectClientTransport(){}
 public static final class WorkerFailure extends IllegalStateException {
  final boolean mayHaveReachedWorker;final Map<String,Object> diagnostics;
  WorkerFailure(boolean sent,Map<String,Object> diagnostics,Throwable cause){super("Owned TestClient worker unavailable; inspect original operation",cause);this.mayHaveReachedWorker=sent;this.diagnostics=Map.copyOf(diagnostics);}
 }
 static void validatePayload(Map<String,Object> request){if(AgentResponses.JSON.toJson(request).getBytes(java.nio.charset.StandardCharsets.UTF_8).length>128*1024)throw new IllegalArgumentException("Direct request exceeds limit; no worker request sent");}
 static Map<String,Object> wirePayload(Map<String,Object> payload,String operationId){
  var wire=new LinkedHashMap<>(payload);wire.put("_operation_id",operationId);validatePayload(wire);return wire;
 }
 @FunctionalInterface interface SelectionMode { String resolve(String form,String table) throws Exception; }

 // The journal hashes the original request. Only enrich copies sent to the worker.
 static void attachTableModes(Map<String,Object> wire,SelectionMode resolver){
  if("batch".equals(wire.get("action")) && wire.get("steps") instanceof List<?> steps){
   var copies=new ArrayList<Map<String,Object>>(steps.size());
   for(Object value:steps){
    var step=new LinkedHashMap<String,Object>();
    ((Map<?,?>)value).forEach((key,item)->step.put(String.valueOf(key),item));
    attachTableMode(step,wire.get("expected_form"),resolver);
    copies.add(step);
   }
   wire.put("steps",copies);
  }else attachTableMode(wire,null,resolver);
 }
 private static void attachTableMode(Map<String,Object> step,Object initialForm,SelectionMode resolver){
  if(!"table_read".equals(step.get("action"))&&!"table_set".equals(step.get("action"))&&!"table_add".equals(step.get("action")))return;
  if(!(step.getOrDefault("expected_form",initialForm) instanceof String form)||form.isBlank()
      ||!(step.get("table") instanceof String table))return;
  try{
   String mode=resolver.resolve(form,table);
   if(!"SINGLE_ROW".equals(mode)&&!"MULTI_ROW".equals(mode))return;
   step.put("_selection_mode",mode);
   if(!step.containsKey("expected_form"))step.put("_selection_form",form);
  }catch(Exception unavailable){
   // An unknown design-time capability cannot authorize a scan without a current row.
  }
 }
 static boolean canReconnect(Map<String,Object> result){
  if(!Boolean.FALSE.equals(result.get("outcome_unknown")) || !(result.get("diagnostics") instanceof Map<?,?> data)
    || !Boolean.TRUE.equals(data.get("observation_reconnect_available")))return false;
  boolean noAction=Boolean.FALSE.equals(result.get("action_dispatched")) && "not_dispatched".equals(result.get("execution_state"));
  if(activeWindowWithoutReply(result))return noAction;
  boolean moved=Boolean.TRUE.equals(result.get("action_dispatched")) && "partial_completed".equals(result.get("execution_state"));
  return (noAction || moved) && silentTimeout(result) && Boolean.TRUE.equals(data.get("interrupted_table_read"))
    && "read".equals(data.get("last_rpc_kind")) && ("GET_CURRENT_ROW".equals(data.get("last_rpc_method"))
    || "GET_SELECTED_ROWS".equals(data.get("last_rpc_method")));
 }
 static boolean shouldClose(Map<String,Object> result){if(canReconnect(result))return false;Object health=result.get("transport_state");if(health!=null)return "broken".equals(health);return Set.of("outcome_unknown","transport_failed").contains(result.getOrDefault("state",""));}
 static void describeRecovery(Map<String,Object> result,String clientId){
  if(!"broken".equals(result.get("transport_state")))return;
  boolean notDispatched=Boolean.FALSE.equals(result.get("action_dispatched"))
    &&Boolean.FALSE.equals(result.get("outcome_unknown"))&&"not_dispatched".equals(result.get("execution_state"));
  result.put("next_call",RuntimeConsentPolicy.call("edt_test_client",Map.of("action","status","client_id",clientId)));
  if(canReconnect(result)){
   result.put("next_call",RuntimeConsentPolicy.call("edt_form_state",Map.of("transport","testclient","view","elements","client_id",clientId)));
   result.put("recovery","observe_original_client");
   if(!notDispatched)result.put("message","Table read interrupted. Cursor or selection may have changed. Observe the original client on a fresh connection. No action is replayed.");
   else result.put("message","Original action was not sent. Observe the same owned client on a fresh connection. Old snapshots are invalid. No action is replayed.");
  }else if(notDispatched){
   result.put("recovery","restart_owned_client_then_observe_and_retry");
   result.put("message","The TestClient connection broke before the UI action was sent. Check status, clean up the owned client, start a new client on the same base, and observe the form again before retrying. The original result is terminal.");
  }
 }
 static boolean activeWindowWithoutReply(Map<String,Object> outcome){
  return silentTimeout(outcome) && outcome.get("diagnostics") instanceof Map<?,?> data
    && "GET_ACTIVE_WINDOW".equals(data.get("last_rpc_method"));
 }
 private static boolean silentTimeout(Map<String,Object> outcome){
  if(!"broken".equals(outcome.get("transport_state")) || !(outcome.get("diagnostics") instanceof Map<?,?> data))return false;
  Object bytes=data.get("last_rpc_bytes_received");
  return "wire_timeout".equals(data.get("failure_kind"))
   && "incomplete_exchange".equals(data.get("last_rpc_phase"))
   && Boolean.TRUE.equals(data.get("last_rpc_socket_send_completed"))
   && bytes instanceof Number count && count.doubleValue()==0;
 }
 static Map<String,Object> failure(Exception error,boolean mutation){
  boolean mayHaveReached=!(error instanceof WorkerFailure f)||f.mayHaveReachedWorker;boolean unknown=mutation&&mayHaveReached;var out=new LinkedHashMap<String,Object>();out.put("success",false);out.put("state",unknown?"outcome_unknown":"transport_failed");out.put("outcome_unknown",unknown);if(!unknown)out.put("action_dispatched",false);out.put("execution_state",unknown?"not_proven":"not_dispatched");out.put("action_dispatch_state",unknown?"not_proven":"not_dispatched");out.put("transport_state","broken");out.put("retry_safe",false);out.put("message","Inspect original operation and diagnostics; no action was automatically replayed");out.put("diagnostics",error instanceof WorkerFailure f?f.diagnostics:Map.of("failure_kind","worker_call_failed","error_type",error.getClass().getSimpleName()));return out;
 }
}
