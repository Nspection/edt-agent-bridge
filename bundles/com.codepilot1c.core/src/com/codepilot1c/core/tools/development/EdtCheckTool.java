// SPDX-License-Identifier: AGPL-3.0-only
package com.codepilot1c.core.tools.development;

import java.util.*;
import java.util.concurrent.CompletableFuture;
import com.google.gson.Gson;
import com.google.gson.JsonNull;
import com.codepilot1c.core.tools.*;
import com.codepilot1c.core.edt.development.*;

@ToolMeta(name="edt_check",category="qa",mutating=true,tags={"workspace","edt"})
public final class EdtCheckTool extends AbstractTool {
    private static final Gson CHECK_JSON = new Gson();
    private static final List<String> NULLABLE_DIAGNOSTIC_FIELDS =
            List.of("edt_category", "edt_check_code", "source_diagnostic_id", "marker_severity");
    public String getDescription(){return "Dynamic checks are data, not Bridge code: rule_create kind=java_source stores target (bsl:<EClass> such as bsl:Module, or metadata:<EClass> such as metadata:Catalog) and Java source (package bridge.dynamic.checks, class Logic implementing com.codepilot1c.core.edt.development.dynamic.spi.CheckLogic); Bridge compiles it against the EDT model, so new check logic never needs a Bridge rebuild or release. The built-in kinds stay: metadata_name_prefix needs object_type, bsl_method_call matches the invoked name. rule_update validates and saves the new logic, source, message, severity or description, then reports restart_required; rule_delete removes the definition and its source and reports restart_required, because running check executors keep using the removed check until EDT restarts. rule_status reports the saved definition state (applied, restart_required, absent, or error), runtime registration separately, and the source hash; include_source=true returns the stored source for editing. A definition that does not compile is rejected before it is saved; a definition that stops compiling later (for example after an EDT update) is kept and reported as error without disabling other rules. rule_settings applies project enabled, severity and parameters. For existing rules pass code and contributor_id from catalog. action=catalog lists registered EDT checks, including plugin contributions, with effective project settings and parameters. Pages use offset and limit; no checks run and no settings change. Inspect changes without database writes: baseline captures current markers; changes returns changed Git files (or explicit files), objects, current errors and diagnostic delta if baseline_id supplied, optionally a correlated existing run_id. For changes, wait_for_validation=true waits for project synchronization and EDT validation before capture (timeout_ms 1..3600000, default 600000). Only completed snapshots confirm freshness. details pages a saved check_id. diagnostics contains the project configuration problems from EDT, with localized edt_category, edt_check_code, source_diagnostic_id and marker_severity in addition to the existing fields. Missing Git/baseline and running builders remain explicit unknowns. These snapshots do not run tests. Individual tools remain available. Short entry to the existing update/debug/Vanessa cycle. start needs project, idempotency_key and explicit update_db; uses a saved runner profile. No base provisioning or automatic data deletion. status needs run_id, returns compact report/checkpoint and <=20 new events; reuse event_cursor. cancel stops owned run only. Full details: edt_development_run_status. Continue visual review via edt_development_run_continue using fresh checkpoint/hash. Interrupted runs are never replayed. Diagnostic pages include optional cached/background v8std standards; missing/unknown rules never mean no violation. action=standards resolves 1..100 exact namespaced bslls:/acc:/v8cs: codes with bounded read-only network/cache; no project code, paths or diagnostic messages are sent.";}
    public String getParameterSchema(){return """
        {"type":"object","additionalProperties":false,"properties":{
          "action":{"type":"string","enum":["start","status","cancel","baseline","changes","details","receipt","standards","catalog","rule_create","rule_update","rule_settings","rule_status","rule_delete"]},
          "code":{"type":"string"},"contributor_id":{"type":"string"},"kind":{"type":"string","enum":["metadata_name_prefix","bsl_method_call","java_source"]},
          "object_type":{"type":"string"},"value":{"type":"string"},"message":{"type":"string"},"description":{"type":"string"},
          "target":{"type":"string","pattern":"^(bsl|metadata):[A-Z][A-Za-z0-9]{0,63}$","description":"java_source only: bsl:<EClass> visits AST nodes, metadata:<EClass> visits top-level metadata objects"},
          "source":{"type":"string","maxLength":200000,"description":"java_source only: Java source; package bridge.dynamic.checks, public class Logic implementing CheckLogic"},
          "issue_type":{"type":"string","enum":["ERROR","WARNING","SECURITY","PERFORMANCE","PORTABILITY","LIBRARY_DEVELOPMENT_AND_USAGE","CODE_STYLE","UI_STYLE","SPELLING","CRITICAL_DATA_INTEGRITY"]},
          "include_source":{"type":"boolean","description":"rule_status only: include the stored Java source"},
          "enabled":{"type":"boolean"},"severity":{"type":"string","enum":["BLOCKER","CRITICAL","MAJOR","MINOR","TRIVIAL"]},
          "parameters":{"type":"object","additionalProperties":{"type":"string"}},
          "codes":{"type":"array","minItems":1,"maxItems":100,"items":{"type":"string","maxLength":140},"description":"standards only: exact bslls:, acc: or v8cs: diagnostic identifiers"},
          "wait_for_validation":{"type":"boolean"},"timeout_ms":{"type":"integer","minimum":1,"maximum":3600000},
          "files":{"type":"array","maxItems":2000,"items":{"type":"string"}},"baseline_id":{"type":"string"},"check_id":{"type":"string"},"section":{"type":"string","enum":["files","diagnostics","diagnostics_added","diagnostics_removed"]},"offset":{"type":"integer","minimum":0},"limit":{"type":"integer","minimum":1,"maximum":100},
          "project":{"type":"string"},"profile_id":{"type":"string"},
          "idempotency_key":{"type":"string"},"update_db":{"type":"boolean"},
          "manager_mcp_port":{"type":"integer","minimum":1,"maximum":65535,"description":"Opt-in startup of installed client_mcp in the dedicated Vanessa manager"},
          "feature_paths":{"type":"array","items":{"type":"string"},"minItems":1,"maxItems":100},
          "visual_checkpoint":{"type":"boolean","default":true},
          "timeout_s":{"type":"integer","minimum":30,"maximum":7200},
          "run_id":{"type":"string"},"after_cursor":{"type":"integer","minimum":0}},
          "required":["action"]}
        """;}
    public static String serializeSnapshotResult(Map<String,Object> result) {
        var json = CHECK_JSON.toJsonTree(result).getAsJsonObject();
        String field = result.containsKey("diagnostics_sample") ? "diagnostics_sample"
                : result.get("section") instanceof String section && section.startsWith("diagnostics") ? "items"
                : null;
        if (field != null && result.get(field) instanceof List<?> rows) {
            var outputRows = json.getAsJsonArray(field);
            for (int index = 0; index < rows.size(); index++) {
                var row = (Map<?,?>) rows.get(index);
                var output = outputRows.get(index).getAsJsonObject();
                for (String key : NULLABLE_DIAGNOSTIC_FIELDS) {
                    if (row.containsKey(key) && row.get(key) == null) output.add(key, JsonNull.INSTANCE);
                }
            }
        }
        return json.toString();
    }

    protected CompletableFuture<ToolResult> doExecute(ToolParameters p){return CompletableFuture.supplyAsync(()->{
        try {
            var a=new LinkedHashMap<>(p.getRaw());String action=p.requireString("action");
            Map<String,Object> result;
            if(Set.of("rule_create","rule_update","rule_settings","rule_status","rule_delete").contains(action)) {
                try {
                    return ToolResult.success(new Gson().toJson(BridgeCheckRules.execute(action,a)));
                } catch(Exception error) {
                    String reason = error instanceof com.codepilot1c.core.edt.development.dynamic.DynamicChecks.RuleException rule
                            ? rule.describe() : String.valueOf(error.getMessage());
                    return ToolResult.failure(action+" "+a.get("code")+": "+reason);
                }
            }
            if(action.equals("catalog")) {
                if(!Set.of("action","project","offset","limit").containsAll(a.keySet()))
                    throw new IllegalArgumentException("catalog accepts only project, offset and limit");
                int offset=a.containsKey("offset")?Math.toIntExact(p.requireLong("offset")):0;
                int limit=a.containsKey("limit")?Math.toIntExact(p.requireLong("limit")):40;
                return ToolResult.success(new Gson().toJson(EdtCheckCatalog.read(p.requireString("project"),offset,limit)));
            }
            if(action.equals("standards")) {
                for(String key:a.keySet())if(!Set.of("action","codes").contains(key))throw new IllegalArgumentException("standards accepts only codes");
                if(!(a.get("codes") instanceof List<?> values)||values.stream().anyMatch(v->!(v instanceof String)))throw new IllegalArgumentException("codes must be an array of strings");
                List<String> codes=values.stream().map(String.class::cast).toList();
                return ToolResult.success(new Gson().toJson(com.codepilot1c.core.diagnostics.DiagnosticStandards.workspace().lookup(codes,true)));
            }
            if(action.equals("receipt")) {
                for(String k:a.keySet())if(!Set.of("action","project").contains(k))throw new IllegalArgumentException("receipt accepts only project");
                return ToolResult.success(new Gson().toJson(SourceReceipt.workspace(p.requireString("project"))));
            }
            if(Set.of("baseline","changes","details").contains(action)) {
                Set<String> allowed=new HashSet<>(Set.of("action","project"));allowed.addAll(action.equals("baseline")?Set.of("files"):action.equals("changes")?Set.of("files","baseline_id","run_id","wait_for_validation","timeout_ms"):Set.of("check_id","section","offset","limit"));for(String k:a.keySet())if(!allowed.contains(k))throw new IllegalArgumentException(action+" does not accept "+k);
                var service=ChangeCheckService.workspace();String project=p.requireString("project");List<String> files=null;if(a.containsKey("files")){if(!(a.get("files") instanceof List<?> list))throw new IllegalArgumentException("files must be an array");files=new ArrayList<>();for(Object x:list){if(!(x instanceof String text))throw new IllegalArgumentException("file paths must be strings");files.add(text);}}
                boolean wait=Boolean.TRUE.equals(a.get("wait_for_validation"));
                if(a.containsKey("wait_for_validation") && !(a.get("wait_for_validation") instanceof Boolean)
                        || a.containsKey("timeout_ms") && !wait)
                    throw new IllegalArgumentException("timeout_ms requires wait_for_validation=true");
                result=switch(action){case "baseline"->service.baseline(project,files);case "changes"-> wait
                    ? com.codepilot1c.core.edt.development.ValidatedSnapshot.changes(service,project,files,
                            (String)a.get("baseline_id"),(String)a.get("run_id"),
                            com.codepilot1c.core.edt.development.ValidatedSnapshot.timeout(a))
                    : service.changes(project,files,(String)a.get("baseline_id"),(String)a.get("run_id"));default->service.details(project,p.requireString("check_id"),(String)a.getOrDefault("section","diagnostics"),a.containsKey("offset")?Math.toIntExact(p.requireLong("offset")):0,a.containsKey("limit")?Math.toIntExact(p.requireLong("limit")):50);};return ToolResult.success(serializeSnapshotResult(result));
            }
            for(String key:a.keySet())if(!Set.of("action","project","profile_id","idempotency_key","update_db","manager_mcp_port","feature_paths","visual_checkpoint","timeout_s","run_id","after_cursor").contains(key))throw new IllegalArgumentException(action+" does not accept "+key);
            switch(action) {
                case "start":
                    p.requireString("project");p.requireString("idempotency_key");
                    if(!(a.get("update_db") instanceof Boolean))throw new IllegalArgumentException("start requires explicit update_db");
                    if(a.containsKey("run_id") || a.containsKey("after_cursor"))throw new IllegalArgumentException("start does not accept run_id/after_cursor");
                    a.remove("action");a.putIfAbsent("profile_id","default");
                    result=DevelopmentRunService.getInstance().start(RunnerProfileStore.workspace().resolve(a));break;
                case "status": case "cancel":
                    for(String key:a.keySet())if(!Set.of("action","run_id","after_cursor").contains(key))throw new IllegalArgumentException(action+" does not accept "+key);
                    String id=p.requireString("run_id");
                    long cursor=a.containsKey("after_cursor")?p.requireLong("after_cursor"):0;
                    if(cursor<0)throw new IllegalArgumentException("after_cursor must be nonnegative");
                    if(action.equals("cancel")) {
                        if(a.containsKey("after_cursor"))throw new IllegalArgumentException("cancel does not accept after_cursor");
                        result=DevelopmentRunService.getInstance().cancel(id);
                    } else result=DevelopmentRunService.getInstance().status(id,cursor);
                    return ToolResult.success(new Gson().toJson(AgentBrief.run(result,cursor)));
                default: throw new IllegalArgumentException("Unknown action");
            }
            return ToolResult.success(new Gson().toJson(AgentBrief.run(result,0)));
        } catch(Exception e){return ToolResult.failure("edt_check: "+e.getMessage());}
    });}
}
