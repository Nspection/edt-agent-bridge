// SPDX-License-Identifier: AGPL-3.0-only
package com.codepilot1c.core.edt.development;

import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import com.google.gson.*;
import com.codepilot1c.core.mcp.host.McpRuntimeRouting;
import com.codepilot1c.core.tools.workspace.BackgroundJobRegistry;

/** Durable preparation. A claimed start is never replayed, including after an EDT restart. */
public final class RuntimePreparationService {
    public interface Backend {
        Map<String,Object> binding(String project)throws Exception;
        default boolean runtimeCleaned(String kind,String id)throws Exception{return false;}
        default Map<String,Object> refreshBinding(String project)throws Exception{return binding(project);}
        Map<String,Object> route(Map<String,Object> args)throws Exception;
        Map<String,Object> environment()throws Exception;
        Map<String,Object> prepareEnvironment(Consumer<String> reserved)throws Exception;
        Map<String,Object> startClient(Map<String,Object> request,String environment,Consumer<String> reserved)throws Exception;
        default Map<String,Object> resumeClient(String id)throws Exception{throw new IllegalStateException("Client resume unsupported");}
        default Map<String,Object> nativePackage()throws Exception{return Map.of("ready",false,"reason","provide_verified_native_ZIP_and_sha256");}
        Map<String,Object> prepareHost(Map<String,Object> args,Consumer<String> reserved)throws Exception;
        void startHost(String id)throws Exception;
        Map<String,Object> ready(String engine,Map<String,Object> request,List<Map<String,Object>> resources)throws Exception;
        Map<String,Object> cleanup(String kind,String id)throws Exception;
    }
    private static final Gson JSON=new GsonBuilder().serializeNulls().setObjectToNumberStrategy(ToNumberPolicy.BIG_DECIMAL).create();
    private static final Object CLAIMS=new Object();
    private static final ThreadLocal<Consumer<Map<String,Object>>> PROGRESS=new ThreadLocal<>();
    private static final Map<String,Object> LOCKS=new ConcurrentHashMap<>();
    private static final ActiveOperationLeases ACTIVE=new ActiveOperationLeases();
    private final Path root;private final Backend backend;private final BackgroundJobRegistry jobs;
    public RuntimePreparationService(Path root,Backend backend)throws Exception{this(root,backend,BackgroundJobRegistry.getInstance());}
    RuntimePreparationService(Path root,Backend backend,BackgroundJobRegistry jobs)throws Exception{this.root=root.toAbsolutePath().normalize();this.backend=backend;this.jobs=jobs;Files.createDirectories(this.root);checkRoot();}
    public static RuntimePreparationService workspace()throws Exception{return new RuntimePreparationService(org.eclipse.core.resources.ResourcesPlugin.getWorkspace().getRoot().getLocation().toFile().toPath().resolve(".metadata/.plugins/com.codepilot1c.core/runtime-preparations"),new RuntimePreparationBackend());}
    private void checkRoot()throws Exception{if(!root.toRealPath().equals(root)||Files.isSymbolicLink(root))throw new IllegalStateException("Preparation storage moved");}
    private String key(String id){return root+":"+id;}
    private Object lock(String id){return LOCKS.computeIfAbsent(key(id),k->new Object());}
    private Path file(String id)throws Exception{checkRoot();if(id==null||!id.matches("prep-[a-f0-9]{64}"))throw new IllegalArgumentException("Invalid preparation_id");return root.resolve(id+".json");}
    @SuppressWarnings("unchecked") private Map<String,Object> read(String id)throws Exception{Path p=file(id);if(!Files.isRegularFile(p,LinkOption.NOFOLLOW_LINKS)||Files.size(p)>256*1024)throw new IllegalStateException("Preparation journal unavailable");var d=JSON.fromJson(Files.readString(p),LinkedHashMap.class);if(!id.equals(d.get("preparation_id")))throw new IllegalStateException("Preparation identity changed");return d;}
    private void write(Map<String,Object>d)throws Exception{String id=(String)d.get("preparation_id");synchronized(lock(id)){Path dest=file(id);if(Files.isSymbolicLink(dest))throw new IllegalStateException("Linked preparation journal");String data=JSON.toJson(d);if(data.length()>128*1024)throw new IllegalStateException("Preparation journal capacity");Path tmp=Files.createTempFile(root,"prep-",".tmp");try{Files.writeString(tmp,data,StandardCharsets.UTF_8);Files.move(tmp,dest,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);}finally{Files.deleteIfExists(tmp);}var progress=PROGRESS.get();if(progress!=null)progress.accept(Map.of("preparation_id",id,"stage",d.getOrDefault("stage","reserved"),"state",d.get("state"),"engine",d.getOrDefault("engine","pending")));}}
    @SuppressWarnings("unchecked") private static Map<String,Object> object(Object o){return o instanceof Map<?,?>?(Map<String,Object>)o:Map.of();}
    @SuppressWarnings("unchecked") private static List<Map<String,Object>> resources(Map<String,Object>d){return (List<Map<String,Object>>)d.get("resources");}
    private static String required(Map<String,Object>a,String k){Object v=a.get(k);if(!(v instanceof String s)||s.isBlank()||s.length()>256)throw new IllegalArgumentException(k+" required (max256)");return s;}
    private static Map<String,Object> request(Map<String,Object>a){
        RuntimePreparationContract.validateFields("prepare",a);
        String project=required(a,"project"),uuid=required(a,"base_uuid");if(!UUID.fromString(uuid).toString().equals(uuid))throw new IllegalArgumentException("Canonical base_uuid required");required(a,"idempotency_key");DirectClientStartup.timeout(a);DirectClientStartup.kind(a);
        McpRuntimeRouting.choose(a,false);if(a.containsKey("profile_id")&&!required(a,"profile_id").matches("[A-Za-z0-9_-]{1,64}"))throw new IllegalArgumentException("Invalid profile_id");
        if(a.containsKey("native_path")!=a.containsKey("expected_native_sha256"))throw new IllegalArgumentException("Provide both Native path and SHA256 or omit both");
        if(a.containsKey("native_path"))required(a,"native_path");if(a.containsKey("expected_native_sha256")&&!required(a,"expected_native_sha256").matches("[a-f0-9]{64}"))throw new IllegalArgumentException("Native SHA256 required");
        return new LinkedHashMap<>(a);
    }
    private void current(Map<String,Object>d)throws Exception{var a=object(d.get("request"));var live=backend.binding((String)a.get("project"));if(!Boolean.TRUE.equals(live.get("configuration_synchronized")))throw new IllegalStateException("NEEDS_UPDATE");if(!TaskSessionService.fingerprint(live).equals(d.get("binding_sha256")))throw new IllegalStateException("BINDING_CHANGED");}
    private void timing(Map<String,Object>d){long now=System.currentTimeMillis();var timings=new LinkedHashMap<>(object(d.get("phase_timings_ms")));String previous=Objects.toString(d.get("stage"),"queued");long delta=Math.max(0,now-((Number)d.getOrDefault("phase_started_ms",now)).longValue());timings.put(previous,((Number)timings.getOrDefault(previous,0)).longValue()+delta);d.put("phase_timings_ms",timings);d.put("phase_started_ms",now);d.put("elapsed_ms",Math.max(0,now-((Number)d.getOrDefault("created_at_ms",now)).longValue()));}
    private void stage(Map<String,Object>d,String stage)throws Exception{timing(d);d.put("stage",stage);write(d);}
    private void resource(Map<String,Object>d,String kind,String id,boolean created){try{if(resources(d).stream().noneMatch(r->kind.equals(r.get("kind"))&&id.equals(r.get("id")))){resources(d).add(new LinkedHashMap<>(Map.of("kind",kind,"id",id,"created",created,"cleanup_state",created?"pending":"borrowed")));write(d);}}catch(Exception e){throw new IllegalStateException("Cannot journal reserved resource",e);}}
    private static String family(Map<String,Object>a){String engine=Objects.toString(a.get("engine"),"auto");if(engine.equals("vanessa")||"scenario".equals(a.get("intent")))return "borrowed";return engine.equals("native")||Set.of("code","query","data").contains(Objects.toString(a.get("intent"),""))?"native":"testclient";}
    private void guardOtherPreparations(String id,Map<String,Object>a)throws Exception{
        try(var paths=Files.list(root)){var files=paths.filter(p->p.getFileName().toString().matches("prep-[a-f0-9]{64}[.]json")).limit(513).toList();if(files.size()>512)throw new IllegalStateException("Preparation journal limit; archive reviewed cleaned receipts");
            for(Path p:files){String other=p.getFileName().toString().replace(".json","");if(other.equals(id))continue;var d=read(other);if(!Objects.equals(object(d.get("request")).get("project"),a.get("project"))||"cleaned".equals(d.get("state")))continue;
                boolean unresolved=ACTIVE.contains(key(other))||Set.of("reserved","preparing","outcome_unknown","awaiting_runtime","awaiting_consent","cleanup_incomplete").contains(d.get("state"));
                if(!unresolved && Boolean.FALSE.equals(object(d.get("failure")).get("client_started"))
                        && resources(d).stream().allMatch(r->"python_environment".equals(r.get("kind"))
                                && Boolean.FALSE.equals(r.get("created"))))continue;
                if(!unresolved&&"ready".equals(d.get("state"))&&externallyCleanedRuntime(d))continue;
                if(unresolved||!resources(d).isEmpty()&&!"borrowed".equals(family(a))&&(!"ready".equals(d.get("state"))||family(a).equals(d.get("engine"))))throw new IllegalStateException("Inspect/cleanup original preparation before a new key: "+other);
                if(!resources(d).isEmpty()&&"ready".equals(d.get("state"))){
                    // A saved ready receipt cannot authorize a switch after channel loss.
                    current(d);var live=backend.ready((String)d.get("engine"),object(d.get("request")),resources(d));
                    if(!Boolean.TRUE.equals(live.get("ready")))throw new IllegalStateException("Inspect/cleanup original preparation before a new key: "+other);
                }
            }
        }
    }
    private boolean externallyCleanedRuntime(Map<String,Object> receipt)throws Exception {
        var owned=resources(receipt).stream().filter(r->Boolean.TRUE.equals(r.get("created"))).toList();
        if(owned.isEmpty())return false;
        for(var resource:owned){
            if("cleaned".equals(resource.get("cleanup_state")))continue;
            String kind=(String)resource.get("kind");
            if(!Set.of("host","testclient").contains(kind)
                    || !backend.runtimeCleaned(kind,(String)resource.get("id")))return false;
        }
        // The resource itself already completed normal cleanup. Reconcile only the old receipt.
        for(var resource:owned)resource.put("cleanup_state","cleaned");
        receipt.put("state","cleaned");write(receipt);
        return true;
    }
    private String enqueue(Map<String,Object> request,String kind,BackgroundJobRegistry.ProgressWork work){
        if("native".equals(McpRuntimeRouting.choose(request,false).get("engine")))
            return jobs.startNativePreparationJob(kind,work);
        return jobs.startJob(kind,work);
    }
    public Map<String,Object> prepare(Map<String,Object> arguments)throws Exception{
        var a=request(arguments);String id="prep-"+TaskSessionService.fingerprint(List.of(a.get("project"),a.get("idempotency_key")));
        synchronized(CLAIMS){synchronized(lock(id)){
            if(Files.exists(file(id))){var old=read(id);if(!TaskSessionService.fingerprint(a).equals(old.get("request_sha256")))throw new IllegalStateException("Idempotency key arguments changed");return status(id);}
            guardOtherPreparations(id,a);
            var d=new LinkedHashMap<String,Object>();d.put("preparation_id",id);d.put("request",a);d.put("request_sha256",TaskSessionService.fingerprint(a));d.put("resources",new ArrayList<>());d.put("state","reserved");d.put("created_at_ms",System.currentTimeMillis());d.put("phase_started_ms",System.currentTimeMillis());write(d);
            CountDownLatch gate=new CountDownLatch(1);var armed=new java.util.concurrent.atomic.AtomicBoolean();var lease=ACTIVE.claim(key(id));
            try{String job=enqueue(a,"runtime-preparation",progress->{try{PROGRESS.set(progress);gate.await();if(!armed.get())return JSON.toJson(enqueueFailure(id));run(id);lease.close();return JSON.toJson(status(id));}finally{PROGRESS.remove();lease.close();}});d.put("job_id",job);write(d);armed.set(true);}
            catch(Exception notDispatched){d.put("state","blocked");d.put("reason","preparation_not_dispatched");
                d.put("failure",enqueueFailure(id));write(d);}
            finally{gate.countDown();if(!armed.get())lease.close();}
            return brief(d);
        }}
    }
    public Map<String,Object> resume(String id)throws Exception {
        synchronized(CLAIMS){synchronized(lock(id)){
            if(ACTIVE.contains(key(id)))return status(id);var d=read(id);
            boolean undispatched=provenNotDispatched(d);
            if(!undispatched && !Set.of("awaiting_consent","awaiting_runtime").contains(d.get("state")))
                throw new IllegalStateException("Only a known pending or undispatched preparation may resume");
            if(undispatched) guardOtherPreparations(id,object(d.get("request"))); else current(d);
            var previous=new LinkedHashMap<>(d);var lease=ACTIVE.claim(key(id));var gate=new CountDownLatch(1);var armed=new java.util.concurrent.atomic.AtomicBoolean();
            try{
                String job=enqueue(object(d.get("request")),"runtime-preparation-resume",progress->{try{PROGRESS.set(progress);gate.await();if(!armed.get())return JSON.toJson(enqueueFailure(id));run(id);lease.close();return JSON.toJson(status(id));}finally{PROGRESS.remove();lease.close();}});
                d.put("state","preparing");d.remove("decision");d.remove("reason");d.remove("failure");d.put("job_id",job);write(d);armed.set(true);
            }catch(Exception notDispatched){
                write(previous);
                lease.close();
                var response=brief(previous);
                response.put("attempt_failure",enqueueFailure(id));
                return response;
            }finally{gate.countDown();if(!armed.get())lease.close();}
            return brief(d);
        }}
    }
    private static boolean provenNotDispatched(Map<String,Object> receipt) {
        if(!resources(receipt).isEmpty())return false;
        return ("reserved".equals(receipt.get("state")) && !receipt.containsKey("job_id"))
                || ("blocked".equals(receipt.get("state")) && "preparation_not_dispatched".equals(receipt.get("reason"))
                    && Boolean.FALSE.equals(object(receipt.get("failure")).get("action_dispatched")));
    }

    private static Map<String,Object> enqueueFailure(String id) {
        return Map.of("preparation_id",id,"state","blocked","reason","preparation_not_dispatched",
                "action_dispatched",false,"outcome_unknown",false,
                "next_call",RuntimeConsentPolicy.call("prepare",Map.of("action","resume","preparation_id",id)));
    }

    private void run(String id)throws Exception{
        var d=read(id);var a=object(d.get("request"));
        try{
            if(Set.of("running","outcome_unknown").contains(Objects.toString(a.get("previous_state"),""))){d.put("state","blocked");d.put("reason","inspect_original_operation");write(d);return;}
            stage(d,"checking_binding");var binding=backend.binding((String)a.get("project"));
            if(!a.get("base_uuid").equals(binding.get("base_uuid"))){d.put("state","blocked");d.put("reason","base_uuid_mismatch_or_unbound");write(d);return;}
            if(!Boolean.TRUE.equals(binding.get("configuration_synchronized"))){
                stage(d,"refreshing_equality");var before=new LinkedHashMap<>(binding);before.remove("configuration_synchronized");binding=backend.refreshBinding((String)a.get("project"));var after=new LinkedHashMap<>(binding);after.remove("configuration_synchronized");if(!TaskSessionService.fingerprint(before).equals(TaskSessionService.fingerprint(after))) {
                    var changed=new TreeSet<>(before.keySet());changed.addAll(after.keySet());
                    changed.removeIf(key->Objects.equals(before.get(key),after.get(key)));
                    throw new IllegalStateException("BINDING_CHANGED: "+String.join(", ",changed));
                }
            }
            if(!Boolean.TRUE.equals(binding.get("configuration_synchronized"))){d.put("state","needs_update");d.put("reason","native_EQUAL_required_no_update_dispatched");write(d);return;}
            d.put("binding_sha256",TaskSessionService.fingerprint(binding));
            stage(d,"selecting_engine");var routeArgs=new LinkedHashMap<String,Object>();for(String k:List.of("project","intent","engine","required_actions","previous_state"))if(a.containsKey(k))routeArgs.put(k,a.get(k));var plan=backend.route(routeArgs);
            if(!"planned".equals(plan.get("state"))){d.put("state","blocked");d.put("reason",plan.getOrDefault("reason","route_unavailable"));write(d);return;}
            String engine=(String)plan.get("engine");d.put("engine",engine);write(d);current(d);
            if(engine.equals("testclient")){
                stage(d,"preparing_python");var env=backend.environment();
                if(!Boolean.TRUE.equals(env.get("ready"))&&!"candidate".equals(env.get("state"))){if(!"needs_setup".equals(env.get("state")))throw new IllegalStateException("Inspect original Python preparation");env=backend.prepareEnvironment(e->resource(d,"python_environment",e,true));}
                if(!Boolean.TRUE.equals(env.get("ready"))&&!"candidate".equals(env.get("state")))throw new IllegalStateException("Managed Python unavailable");String envId=required(env,"environment_id");resource(d,"python_environment",envId,Boolean.TRUE.equals(env.get("created")));
                stage(d,"starting_testclient");current(d);var existing=resources(d).stream().filter(r->"testclient".equals(r.get("kind"))).findFirst();var client=existing.isPresent()?backend.resumeClient((String)existing.orElseThrow().get("id")):backend.startClient(a,envId,c->resource(d,"testclient",c,true));
                if(!resources(d).stream().anyMatch(r->"testclient".equals(r.get("kind"))&&Objects.equals(r.get("id"),client.get("client_id"))))throw new IllegalStateException("Client identity not reserved");
            }else if(engine.equals("native")){
                var hostArgs=new LinkedHashMap<String,Object>(Map.of("project",a.get("project"),"mode","external",
                        "expected_base_uuid",required(binding,"base_uuid"),
                        "expected_base_identity_sha256",required(binding,"target_identity_sha256")));
                if(a.containsKey("native_path")){hostArgs.put("native_path",a.get("native_path"));hostArgs.put("expected_native_sha256",a.get("expected_native_sha256"));}
                else {stage(d,"preparing_native_package");var artifact=backend.nativePackage();if(!Boolean.TRUE.equals(artifact.get("ready"))){d.put("state","needs_native_package");d.put("reason",artifact.getOrDefault("reason","native_package_unavailable"));write(d);return;}hostArgs.put("native_path",artifact.get("native_path"));hostArgs.put("expected_native_sha256",artifact.get("expected_native_sha256"));hostArgs.put("managed_refresh",true);}
                stage(d,"preparing_native");
                try{current(d);}catch(IllegalStateException changed){
                    if("BINDING_CHANGED".equals(changed.getMessage()))throw new NativeHostService.PreparationTargetChanged();
                    throw changed;
                }
                var existing=resources(d).stream().filter(r->"host".equals(r.get("kind"))).findFirst();var host=existing.isPresent()?Map.<String,Object>of("host_id",existing.orElseThrow().get("id")):backend.prepareHost(hostArgs,h->resource(d,"host",h,true));
                if(host.containsKey("preparation"))d.put("native_preparation",host.get("preparation"));
                String hostId=required(host,"host_id");current(d);
                stage(d,"starting_native");backend.startHost(hostId);
            }
            stage(d,"checking_runtime");current(d);var ready=backend.ready(engine,a,resources(d));d.put("runtime",ready);d.put("state",Boolean.TRUE.equals(ready.get("ready"))?"ready":engine.equals("native")||engine.equals("testclient")&&Set.of("starting","awaiting_application_startup").contains(Objects.toString(ready.get("state"),""))?"awaiting_runtime":"needs_runner_setup");write(d);
        }catch(RuntimeConsentPolicy.Required required){var response=required.result();var decision=new LinkedHashMap<>(object(response.get("decision")));var options=new ArrayList<Map<String,Object>>();for(Object raw:(List<?>)decision.get("options")){var option=new LinkedHashMap<>(object(raw));var call=new LinkedHashMap<>(object(option.get("next_call")));var arguments=new LinkedHashMap<>(object(call.get("arguments")));var args=new LinkedHashMap<>(object(arguments.get("args")));args.put("preparation_id",id);arguments.put("args",args);call.put("arguments",arguments);option.put("next_call",call);options.add(option);}decision.put("options",options);d.put("decision",decision);d.put("state","awaiting_consent");d.put("reason","explicit_runtime_consent_required_no_launch");write(d);
        }catch(DirectClientStartReservation.CapacityBlocked blocked){d.put("state","blocked");d.put("reason","direct_client_cleanup_required");d.put("failure",blocked.result());write(d);
        }catch(DirectTestClientService.PreflightBlocked blocked){
            var result=blocked.result();
            d.put("state",result.get("state"));d.put("reason",result.get("reason"));d.put("failure",result);write(d);
        }catch(NativeHostService.PreparationOutcomeUnknown unknown){
            d.put("state","outcome_unknown");d.put("reason","native_conversion_outcome_unknown");d.put("failure",unknown.result());
            Object job=d.get("job_id");
            if(job instanceof String idValue){Object timing=jobs.getProgress(idValue).get("native_preparation");if(timing!=null)d.put("native_preparation",timing);}
            write(d);
        }catch(NativeHostService.PreparationTargetChanged changed){
            d.put("state","blocked");d.put("reason","native_target_changed_before_reservation");d.put("failure",changed.result());write(d);
        }catch(NativeHostService.PreparationNotStarted notStarted){d.put("state",resources(d).isEmpty()?"blocked":"outcome_unknown");d.put("reason","project_not_ready_before_host_reservation");d.put("failure",notStarted.result());write(d);
        }catch(Exception failure){
            boolean beforeClientReservation="starting_testclient".equals(d.get("stage"))
                    &&resources(d).stream().noneMatch(r->"testclient".equals(r.get("kind")));
            d.put("state",beforeClientReservation||resources(d).isEmpty()?"blocked":"outcome_unknown");
            d.put("reason",beforeClientReservation?"testclient_launch_not_dispatched":"preparation_failed_inspect_original_stage_and_resources");
            if(beforeClientReservation)d.put("failure",Map.of("client_started",false,"outcome_unknown",false));
            write(d);
            if(failure instanceof InterruptedException)Thread.currentThread().interrupt();
        }
        finally{timing(d);d.put("timing_finalized",true);write(d);}
    }
    public static Set<String> prepareOperations(Map<String,Object>a){
        var result=new HashSet<String>();result.add("edt_infobase_state");result.add("edt_infobase_refresh");String engine=Objects.toString(a.get("engine"),"auto"),intent=Objects.toString(a.get("intent"),"");
        if(engine.equals("testclient")||engine.equals("auto")&&intent.equals("ui"))result.add("edt_test_client");
        if(engine.equals("vanessa")||engine.equals("auto")&&Set.of("ui","scenario").contains(intent)){result.add("edt_runner_profile");result.add("edt_runtime_catalog");}
        if(engine.equals("native")||engine.equals("auto")&&Set.of("code","query","data").contains(intent))result.add("edt_runtime_host");return result;
    }
    public Set<String> operations(Map<String,Object>a)throws Exception{
        if("prepare".equals(a.get("action")))return prepareOperations(a);
        var d=read(required(a,"preparation_id"));var result=new HashSet<String>();
        if(Set.of("status","wait","details").contains(a.get("action"))
                || ("resume".equals(a.get("action")) && provenNotDispatched(d)))
            result.addAll(prepareOperations(object(d.get("request"))));
        for(var r:resources(d))result.add("host".equals(r.get("kind"))?"edt_runtime_host":"edt_test_client");return result;
    }
    private static void describeTiming(Map<String,Object> out){var phases=object(out.get("phase_timings_ms"));if(out.get("elapsed_ms") instanceof Number elapsed){out.put("slow_preparation",elapsed.longValue()>=10000);out.put("slow_threshold_ms",10000);out.put("slowest_stage",phases.entrySet().stream().max(Comparator.comparingLong(e->((Number)e.getValue()).longValue())).map(Map.Entry::getKey).orElse("not_observed"));}}
    private void addNativeJobProgress(Map<String,Object> receipt,Map<String,Object> result){
        if(!(receipt.get("job_id") instanceof String job))return;
        var progress=jobs.getProgress(job);
        for(String field:List.of("queue_wait_ms","native_preparation","converter_wait_ms","converter_wait_state"))if(progress.containsKey(field))
            result.put(field,progress.get(field));
    }

    private Map<String,Object> brief(Map<String,Object>d){var out=new LinkedHashMap<String,Object>();for(String k:List.of("preparation_id","state","stage","reason","engine","job_id","runtime","decision","failure","phase_timings_ms","elapsed_ms","native_preparation"))if(d.containsKey(k))out.put(k,d.get(k));addNativeJobProgress(d,out);var a=object(d.get("request"));out.put("project",a.get("project"));out.put("base_uuid",a.get("base_uuid"));out.put("resources",resources(d));if(Set.of("cleaned","cleanup_incomplete").contains(d.get("state"))&&d.get("runtime") instanceof Map<?,?>){out.put("runtime",cleanupRuntime(d));out.put("runtime_before_cleanup_historical",true);}describeTiming(out);out.put("ready",false);out.put("terminal",!ACTIVE.contains(key((String)d.get("preparation_id")))&&!"awaiting_runtime".equals(d.get("state")));out.put("configuration_updated",false);out.put("trust_changed",false);if(Set.of("awaiting_consent","awaiting_runtime").contains(d.get("state")))out.put("resume_call",RuntimeConsentPolicy.call("prepare",Map.of("action","resume","preparation_id",d.get("preparation_id"))));var failure=object(d.get("failure"));out.put("next_call",failure.getOrDefault("next_call",RuntimeConsentPolicy.call("prepare",Map.of("action","status","preparation_id",d.get("preparation_id")))));if(!ACTIVE.contains(key((String)d.get("preparation_id")))&&Set.of("blocked","reserved","preparing","outcome_unknown","cleanup_incomplete").contains(d.get("state")))out.put("cleanup_call",RuntimeConsentPolicy.call("prepare",Map.of("action","cleanup_preview","preparation_id",d.get("preparation_id"))));return out;}
    private static Map<String,Object> cleanupRuntime(Map<String,Object> preparation){
        var runtime=new LinkedHashMap<String,Object>();var old=object(preparation.get("runtime"));
        for(String id:List.of("host_id","client_id"))if(old.containsKey(id))runtime.put(id,old.get(id));
        var owned=resources(preparation).stream().filter(resource->Set.of("host","testclient").contains(resource.get("kind"))&&Boolean.TRUE.equals(resource.get("created"))).toList();
        boolean complete="cleaned".equals(preparation.get("state"));boolean stopped=!owned.isEmpty()&&owned.stream().allMatch(resource->"cleaned".equals(resource.get("cleanup_state")));
        runtime.put("state",complete?(owned.isEmpty()?"released":"cleaned"):"cleanup_incomplete");runtime.put("ready",false);runtime.put("observation_source","cleanup_receipts");runtime.put("borrowed_runtime_preserved",owned.isEmpty());
        if(stopped)runtime.put("connected",false);else runtime.put("connection_state_verified",false);return runtime;
    }
    public Map<String,Object> status(String id)throws Exception{
        synchronized(lock(id)){var d=read(id);var out=brief(d);if(ACTIVE.contains(key(id))){if(!Boolean.TRUE.equals(d.get("timing_finalized"))&&d.get("phase_started_ms") instanceof Number since){var times=new LinkedHashMap<>(object(d.get("phase_timings_ms")));String phase=Objects.toString(d.get("stage"),"queued");times.put(phase,((Number)times.getOrDefault(phase,0)).longValue()+Math.max(0,System.currentTimeMillis()-since.longValue()));out.put("phase_timings_ms",times);if(d.get("created_at_ms") instanceof Number began)out.put("elapsed_ms",Math.max(0,System.currentTimeMillis()-began.longValue()));}describeTiming(out);out.put("state","preparing");out.put("terminal",false);return out;}
            if(provenNotDispatched(d)) {
                var proof=enqueueFailure(id);
                out.put("state","blocked");
                out.put("reason","preparation_not_dispatched");
                out.put("failure",proof);
                out.put("next_call",proof.get("next_call"));
                return out;
            }
            if(Set.of("reserved","preparing","outcome_unknown").contains(d.get("state"))) {
                var recovered=observeExistingTestClient(d);
                if(recovered!=null) {
                    d.put("state","ready");
                    d.put("runtime",recovered);
                    d.remove("reason");
                    d.remove("failure");
                    write(d);
                    out=brief(d);
                    out.put("ready",true);
                    out.put("reconciled",true);
                    return out;
                }
                if(!"outcome_unknown".equals(d.get("state"))) {
                    out.put("state","outcome_unknown");
                    out.put("reason","interrupted_by_restart_no_replay");
                }
                return out;
            }
            if(Set.of("ready","awaiting_runtime").contains(d.get("state"))){try{current(d);var r=backend.ready((String)d.get("engine"),object(d.get("request")),resources(d));out.put("runtime",r);boolean ready=Boolean.TRUE.equals(r.get("ready"));out.put("ready",ready);boolean pending=!ready&&"awaiting_runtime".equals(d.get("state"))&&Set.of("native","testclient").contains(d.get("engine"))&&Set.of("starting","running","awaiting_application_startup").contains(Objects.toString(r.get("state"),""));out.put("state",ready?"ready":pending?"awaiting_runtime":"blocked");out.put("terminal",!pending);if(ready&&"awaiting_runtime".equals(d.get("state"))){d.put("state","ready");d.put("runtime",r);write(d);}}catch(Exception changed){out.put("state","blocked");out.put("reason","live_binding_or_runtime_unavailable");out.put("terminal",true);}}return out;
        }
    }
    private Map<String,Object> observeExistingTestClient(Map<String,Object> receipt) {
        if(!"testclient".equals(receipt.get("engine")))return null;
        var clients=resources(receipt).stream().filter(r->"testclient".equals(r.get("kind"))
                && Boolean.TRUE.equals(r.get("created")) && "pending".equals(r.get("cleanup_state"))).toList();
        if(clients.size()!=1)return null;
        try {
            current(receipt);
            var observed=backend.ready("testclient",object(receipt.get("request")),resources(receipt));
            if(Boolean.TRUE.equals(observed.get("ready"))
                    && Objects.equals(clients.get(0).get("id"),observed.get("client_id")))return observed;
        }catch(Exception unavailable){/* Retain the original uncertainty if observation cannot prove readiness. */}
        return null;
    }

 public Map<String,Object> waitFor(String id,int timeout)throws Exception {
  String job;synchronized(lock(id)){job=(String)read(id).get("job_id");}
  return WorkflowReplies.waitFor(job,timeout,()->ACTIVE.contains(key(id)),()->status(id));
 }
    public Map<String,Object> cleanupPreview(String id)throws Exception{synchronized(lock(id)){if(ACTIVE.contains(key(id)))throw new IllegalStateException("Preparation still running");var d=read(id);var out=new LinkedHashMap<String,Object>();out.put("preparation_id",id);out.put("resources",resources(d));out.put("state",d.get("state"));out.put("plan_sha256",TaskSessionService.fingerprint(out));return out;}}
    public Map<String,Object> cleanup(String id,String expected)throws Exception{synchronized(lock(id)){
        var plan=cleanupPreview(id);if(!Objects.equals(expected,plan.get("plan_sha256")))throw new IllegalStateException("STALE_CLEANUP_PREVIEW");var d=read(id);var rs=resources(d);
        // Client/host before its environment. Borrowed resources are never stopped/deleted.
        var order=new ArrayList<>(rs);Collections.reverse(order);for(var r:order){if(!Boolean.TRUE.equals(r.get("created"))||"cleaned".equals(r.get("cleanup_state")))continue;
            r.put("cleanup_state","claimed");write(d);try{var result=backend.cleanup((String)r.get("kind"),(String)r.get("id"));if(!Boolean.TRUE.equals(result.get("cleaned")))throw new IllegalStateException("Cleanup not verified");r.put("cleanup_state","cleaned");write(d);}catch(Exception preserved){r.put("cleanup_state","preserved");d.put("state","cleanup_incomplete");write(d);return brief(d);}}
        d.put("state","cleaned");write(d);return brief(d);
    }}
}
