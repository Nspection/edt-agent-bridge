// SPDX-License-Identifier: AGPL-3.0-only
package com.codepilot1c.core.tools.development;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.eclipse.core.runtime.NullProgressMonitor;
import com.google.gson.Gson;
import com.codepilot1c.core.tools.*;
import com.codepilot1c.core.tools.workspace.BackgroundJobRegistry;
import com.codepilot1c.core.edt.infobase.NativeInfobaseGateway;

@ToolMeta(name="edt_infobase_full",category="diagnostics",mutating=true,tags={"workspace","edt"})
public final class EdtInfobaseFullTool extends AbstractTool {
    private record Authorization(String project,String base,String key) {}
    private record Submitted(String identity,String jobId) {}
    private static final Map<Authorization,Submitted> jobs=new java.util.HashMap<>();

    private static synchronized String submit(String project,String uuid,String key)throws Exception {
        var registry=BackgroundJobRegistry.getInstance();
        var gateway=new NativeInfobaseGateway();
        String identity=gateway.fullTargetIdentity(project,uuid);
        String base=uuid.toLowerCase(java.util.Locale.ROOT);
        var authorization=new Authorization(project,base,key);
        var previous=jobs.get(authorization);
        if(previous!=null){
            if(!previous.identity().equals(identity))
                throw new IllegalStateException("FULL target changed. Inspect original job_id="+previous.jobId());
            return previous.jobId();
        }
        for(var item:jobs.entrySet()){
            if(!item.getKey().base().equals(base))continue;
            var status=registry.getStatus(item.getValue().jobId());
            if(status.isPresent()&&switch(status.get().getState()){case PENDING,RUNNING->true;default->false;})
                throw new IllegalStateException("FULL already queued. Inspect edt_operation_status job_id="+item.getValue().jobId());
        }
        String id=registry.startJob("infobase-full",()->new Gson().toJson(
                gateway.updateFull(project,uuid,identity,new NullProgressMonitor())));
        jobs.put(authorization,new Submitted(identity,id));
        return id;
    }

    public String getDescription(){
        return "Explicit FULL reload of ALL project changes to the bound base. Requires separate user authorization for FULL on that base. Read edt_infobase_state first. Never an automatic fallback after edt_infobase_refresh. Use one unique idempotency_key per authorization, scoped to the current EDT session. Poll edt_operation_status for EQUAL. On unknown outcome verify the original job and base before any new request. Does not run Enterprise or verify application migrations.";
    }
    public String getParameterSchema(){
        return """
            {"type":"object","additionalProperties":false,"required":["project","expected_base_uuid","confirm_full","idempotency_key"],
             "properties":{"project":{"type":"string"},"expected_base_uuid":{"type":"string","format":"uuid"},
             "idempotency_key":{"type":"string","minLength":1,"maxLength":128},"confirm_full":{"type":"boolean","const":true}}}
            """;
    }
    protected CompletableFuture<ToolResult> doExecute(ToolParameters p){
        try {
            String project=p.requireString("project");
            String uuid=p.requireString("expected_base_uuid");
            if(!Boolean.TRUE.equals(p.getRaw().get("confirm_full"))||!UUID.fromString(uuid).toString().equalsIgnoreCase(uuid))
                throw new IllegalArgumentException("FULL requires confirm_full=true and a canonical expected_base_uuid");
            String key=p.requireString("idempotency_key");
            if(key.isBlank()||key.length()>128)throw new IllegalArgumentException("Invalid idempotency_key");
            String id=submit(project,uuid,key);
            return CompletableFuture.completedFuture(ToolResult.success(new Gson().toJson(
                Map.of("job_id",id,"next_tool","edt_operation_status"))));
        } catch(Exception error) {
            return CompletableFuture.completedFuture(ToolResult.failure(error.getMessage()));
        }
    }
}
