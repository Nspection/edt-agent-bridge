// SPDX-License-Identifier: AGPL-3.0-only
package com.codepilot1c.core.edt.development;

import java.io.*;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Instant;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import com.google.gson.*;
import org.eclipse.core.resources.ResourcesPlugin;
import com.codepilot1c.core.edt.infobase.InfobasePaths;
import com.codepilot1c.core.edt.runtime.EdtRuntimeService;
import com._1c.g5.v8.dt.platform.services.core.runtimes.execution.impl.RuntimeExecutionCommandBuilder;
import com._1c.g5.v8.dt.platform.services.core.runtimes.execution.impl.RuntimeExecutionCommandBuilder.ThickClientMode;
import com.codepilot1c.core.tools.workspace.BackgroundJobRegistry;

/** Stage1 owns its local client and private pipe. Never attaches to an arbitrary listening port. */
public final class DirectTestClientService {
    private static final Gson JSON=new GsonBuilder().serializeNulls().setObjectToNumberStrategy(ToNumberPolicy.BIG_DECIMAL).create();
    private static final Map<String,Pipe> PIPES=new ConcurrentHashMap<>();
    private static final Map<String,DirectClientJournal> JOURNALS=new ConcurrentHashMap<>();
    private static final List<String> RESOURCES=List.of("worker.py","tables.py","controls.py","dialogs.py","window_ui.py","window-ui.ps1","vendor/tc1c.py","vendor/protocol_diagnostics.py","vendor/_collection.py","vendor/guids.py","vendor/LICENSE","vendor/SOURCE.json");
    private final long lifecycle=RuntimeProcessLifecycle.global().epoch();
    private final Path root;
    private final EdtRuntimeService runtime=new EdtRuntimeService();
    public DirectTestClientService()throws Exception{
        root=ResourcesPlugin.getWorkspace().getRoot().getLocation().toFile().toPath().resolve(".metadata/.plugins/com.codepilot1c.core/direct-test-client");Files.createDirectories(root);
    }
    private Path dir(String id)throws Exception{return DirectClientStorage.resolve(root,id);}
    private Object lock(String id){return DirectClientLifecycle.lock(DirectClientStorage.key(root,id));}
    private Map<String,Object> load(String id)throws Exception {return loadState(dir(id));}
    @SuppressWarnings("unchecked") private static Map<String,Object> loadState(Path folder)throws Exception {
        Path file=folder.resolve("client.json");if(Files.isSymbolicLink(file)||Files.isSymbolicLink(folder)||Files.size(file)>32768)throw new IllegalStateException("Client storage changed");return JSON.fromJson(Files.readString(file,StandardCharsets.UTF_8),LinkedHashMap.class);
    }
    static String reserveDirectory(Path root)throws Exception {return DirectClientStartReservation.reserve(root).id();}
    private void save(String id,Map<String,Object> state)throws Exception{
        synchronized(lock(id)){
            Path file=dir(id).resolve("client.json"),tmp=dir(id).resolve("client.tmp");
            if(Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS)){
                var current=loadState(dir(id));
                DirectClientLifecycle.beforeSave(current,state);
                if(!Boolean.TRUE.equals(state.get("cleaned")))preserveEvidence(current,state);
            }
            if(Files.isSymbolicLink(file)||Files.isSymbolicLink(tmp))throw new IllegalStateException("Client storage changed");
            Files.write(tmp,serializeClientState(state));
            Files.move(tmp,file,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
        }
    }
    private static final List<String> OBSERVATION_EVIDENCE=List.of("last_form_read","last_screenshot");
    static void preserveEvidence(Map<String,Object> current,Map<String,Object> incoming) {
        for(String key:List.of("last_failure","last_form_read","last_screenshot")){
            if(current.get(key) instanceof Map<?,?> old
                    && (!(incoming.get(key) instanceof Map<?,?> next)
                        || evidenceTime(old).isAfter(evidenceTime(next))))incoming.put(key,old);
        }
    }
    static byte[] serializeClientState(Map<String,Object> state) {
        byte[] data=JSON.toJson(state).getBytes(StandardCharsets.UTF_8);
        if(data.length<=32768)return data;
        var compact=new LinkedHashMap<>(state);
        OBSERVATION_EVIDENCE.forEach(compact::remove);
        data=JSON.toJson(compact).getBytes(StandardCharsets.UTF_8);
        if(data.length<=32768)return data;
        compact.remove("last_failure");
        data=JSON.toJson(compact).getBytes(StandardCharsets.UTF_8);
        if(data.length>32768)throw new IllegalStateException("Client storage exceeds its size limit");
        return data;
    }
    private static Instant evidenceTime(Map<?,?> evidence) {
        Object value=evidence.containsKey("recorded_at")?evidence.get("recorded_at"):evidence.get("completed_at");
        try{return value instanceof String timestamp?Instant.parse(timestamp):Instant.MIN;}
        catch(java.time.format.DateTimeParseException invalid){return Instant.MIN;}
    }
    static Map<String,Object> priorEvidence(Map<String,Object> state,Instant began) {
        var evidence=new LinkedHashMap<String,Object>();
        evidence.put("form_read_started_at",began.toString());
        for(String key:OBSERVATION_EVIDENCE){
            if(state.get(key) instanceof Map<?,?> event){
                Instant completed=evidenceTime(event);
                if(!completed.equals(Instant.MIN)&&!completed.isAfter(began)){
                    var row=new LinkedHashMap<String,Object>();
                    row.put("completed_at",completed.toString());
                    row.put("duration_ms",event.get("duration_ms"));
                    row.put("gap_to_failed_read_ms",Duration.between(completed,began).toMillis());
                    evidence.put(key,row);
                }
            }
        }
        return evidence;
    }
    private void noteObservation(String id,String key,long started,Instant ended) {
        long duration=TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-started);
        try{
            synchronized(lock(id)){
                var fresh=load(id);
                if(Boolean.TRUE.equals(fresh.get("cleaned")))return;
                fresh.put(key,Map.of("completed_at",ended.toString(),"duration_ms",duration));
                saveDiagnostic(id,fresh);
            }
        }catch(Exception unavailable){/* Diagnostics must not change the observed outcome. */}
    }
    private void saveDiagnostic(String id,Map<String,Object> state)throws Exception {
        if(JSON.toJson(state).getBytes(StandardCharsets.UTF_8).length<=32768)save(id,state);
    }
    private static String required(Map<String,Object> a,String key){return RuntimeExecutionPlan.required(a,key);}
    private static String baseHash(String connection){return ClientBindingVerifier.targetHash(connection);}
    private DirectClientJournal journal(String id)throws Exception{
        DirectClientJournal existing=JOURNALS.get(id);if(existing!=null)return existing;
        synchronized(lock(id)){if(Boolean.TRUE.equals(load(id).get("cleaned")))throw new IllegalStateException("Cleanup removed operation details");existing=JOURNALS.get(id);if(existing==null){existing=new DirectClientJournal(dir(id).resolve("operations"));JOURNALS.put(id,existing);}return existing;}
    }
    private void verifyTarget(Map<String,Object> state)throws Exception{
        verifyTarget(state,5000);
    }
    private VerifiedProcess verifyTarget(Map<String,Object> state,int timeoutMillis)throws Exception{
        String project=String.valueOf(state.get("project"));var base=runtime.resolveDefaultInfobase(project);
        if(base==null||!base.getUuid().toString().equals(state.get("base_uuid"))||!baseHash(base.getConnectionString().asConnectionString()).equals(state.get("base_identity_sha256")))throw new IllegalStateException("Project binding changed; no TestClient action dispatched");
        return verifyProcess(state,timeoutMillis);
    }
    private record VerifiedProcess(ProcessHandle handle, Instant started, String executable) {}
    private static ProcessHandle verifyProcess(Map<String,Object> state)throws Exception{
        return verifyProcess(state,5000).handle();
    }
    private static VerifiedProcess verifyProcess(Map<String,Object> state,int timeoutMillis)throws Exception{
        long pid=((Number)state.get("pid")).longValue();var process=ProcessHandle.of(pid).orElseThrow(()->new IllegalStateException("Owned TestClient exited"));
        if(!process.isAlive())throw new IllegalStateException("Owned TestClient exited");
        var info=process.info();
        var started=info.startInstant().orElseThrow(()->new ClientBindingVerifier.ProcessEvidenceUnavailable("process_start_time_unavailable"));
        if(!started.toString().equals(state.get("process_started_at")))throw new IllegalStateException("Owned process identity changed");
        String executable=info.command().orElseThrow(()->new ClientBindingVerifier.ProcessEvidenceUnavailable("process_executable_unavailable"));
        if(!Set.of("1cv8.exe","1cv8c.exe").contains(Path.of(executable).getFileName().toString().toLowerCase(Locale.ROOT)))throw new IllegalStateException("Unsupported owned client executable");
        // One correlated process snapshot supplies both target and port. On Windows the
        // existing WMI helper also checks executable/start time before returning arguments.
        var arguments=info.arguments().map(List::of).orElse(null);
        if(arguments==null)arguments=ClientBindingVerifier.windowsArguments(pid,executable,started,timeoutMillis);
        if(!ClientBindingVerifier.processTarget(arguments).equals(state.get("base_identity_sha256")))throw new IllegalStateException("Live TestClient targets another base");
        if(!process.isAlive()||!process.info().startInstant().map(Instant::toString).orElse("").equals(state.get("process_started_at")))throw new IllegalStateException("Owned process changed during verification");
        String port=state.get("port").toString();boolean matched=false;
        for(int i=0;i+1<arguments.size();i++)if(arguments.get(i).equalsIgnoreCase("-TPort")&&arguments.get(i+1).equals(port))matched=true;
        if(!matched)throw new IllegalStateException("Owned TestClient port changed");return new VerifiedProcess(process,started,executable);
    }
    /** Only the standalone MCP start job exposes its id and owns this progress stream. */
    public Map<String,Object> startJob(Map<String,Object> args)throws Exception {
        String jobId=BackgroundJobRegistry.currentJobId();
        var sink=BackgroundJobRegistry.currentProgressSink();
        sink.accept(Map.of("stage","reserving_slot","phase_started_at_ms",System.currentTimeMillis(),"process_started",false));
        try {
            var result=start(args,ignored->{},null,args.containsKey("base_uuid")?required(args,"base_uuid"):null,null,null,jobId,sink);
            String state=String.valueOf(result.get("state"));
            if(Set.of("stopped","cleaned").contains(state))
                sink.accept(terminalProgress(BackgroundJobRegistry.getInstance().getProgress(jobId),state));
            return result;
        } catch(Exception error) {
            String stage=error instanceof PreflightBlocked || error instanceof DirectClientStartReservation.CapacityBlocked
                    || error instanceof RuntimeConsentPolicy.Required ? "blocked" : "failed";
            sink.accept(terminalProgress(BackgroundJobRegistry.getInstance().getProgress(jobId),stage));
            throw error;
        }
    }
    static Map<String,Object> terminalProgress(Map<String,Object> previous,String stage) {
        var terminal=new LinkedHashMap<String,Object>(previous);
        terminal.put("last_startup_phase",previous.getOrDefault("stage","reserving_slot"));
        terminal.put("stage",stage);
        terminal.put("startup_phase",stage);
        terminal.put("phase_started_at_ms",System.currentTimeMillis());
        return terminal;
    }
    public Map<String,Object> start(Map<String,Object> args)throws Exception {return start(args,id->{});}
    public Map<String,Object> start(Map<String,Object> args,java.util.function.Consumer<String> reserved)throws Exception {
        return start(args, reserved, null, args.containsKey("base_uuid")?required(args,"base_uuid"):null,null,null);
    }
    public Map<String,Object> startApprovedDtScenario(Map<String,Object> args,String runId,String authorizedScope,
            java.util.function.Consumer<String> reserved)throws Exception {
        if(authorizedScope==null||!authorizedScope.matches("[a-f0-9]{64}"))throw new IllegalArgumentException("Scenario scope required");
        return start(args,reserved,null,required(args,"base_uuid"),authorizedScope,UUID.fromString(runId).toString());
    }
    public boolean scenarioClientCleared(String runId,String clientId,String project,String baseUuid) {
        return DirectClientStorage.scenarioClientCleared(root,runId,clientId,project,baseUuid);
    }

    Map<String,Object> startRecorder(String project, String baseUuid, String sessionId,
            java.util.function.Consumer<String> reserved) throws Exception {
        return start(Map.of("project",project), reserved, sessionId, baseUuid,null,null);
    }
    void requireRecorderConsent(String project, String baseUuid) throws Exception {
        var selector = Map.<String,Object>of("project", project, "client_kind", "thin");
        var scope = consentScope(selector);
        if (!baseUuid.equals(scope.get("base_uuid"))) throw new IllegalStateException("Recording base changed");
        RuntimeConsentPolicy.assertToolAllowed("edt_test_client");
    }
    public static final class PreflightBlocked extends IllegalStateException {
        private final Map<String,Object> result;
        PreflightBlocked(Map<String,Object> result) {
            super("TestClient preflight blocked: "+result.get("reason"));
            this.result=result;
        }
        public Map<String,Object> result(){return result;}
    }
    static Map<String,Object> startBlock(String project,String uuid,Map<String,Object> state) {
        boolean matches=uuid.equals(state.get("uuid"));
        if(matches&&Boolean.TRUE.equals(state.get("configuration_synchronized")))return Map.of();
        return Map.of("state",matches?"needs_update":"blocked",
                "reason",matches?"native_EQUAL_required":"base_uuid_changed_during_equality_check",
                "project",project,"base_uuid",uuid,"client_started",false,"configuration_updated",false,
                "equality",Objects.toString(state.get("equality"),"unknown"),
                "next_call",Map.of("tool","edt.status","arguments",Map.of("op","edt_infobase_state","args",Map.of("project",project,"expected_base_uuid",uuid))));
    }
    private Map<String,Object> start(Map<String,Object> args,java.util.function.Consumer<String> reserved,
            String recorderSession,String expectedBase,String scenarioScope,String scenarioRunId) throws Exception {
        return start(args,reserved,recorderSession,expectedBase,scenarioScope,scenarioRunId,null,ignored->{});
    }
    private Map<String,Object> start(Map<String,Object> args,java.util.function.Consumer<String> reserved,
            String recorderSession,String expectedBase,String scenarioScope,String scenarioRunId,String startJobId,
            java.util.function.Consumer<Map<String,Object>> progress) throws Exception {
        RuntimeProcessLifecycle.global().require(lifecycle);
        if(!System.getProperty("os.name","").toLowerCase(Locale.ROOT).contains("windows"))throw new IllegalStateException("Direct TestClient stage1 supports Windows only");
        var timeline=new StartupTimeline();int readinessSeconds=DirectClientStartup.timeout(args);String clientKind=DirectClientStartup.kind(args);
        String project=required(args,"project");
        try(var startReservation=RuntimeProcessLifecycle.global().launch(lifecycle,()->DirectClientStartReservation.reserve(root,startJobId,progress))){
        var base=runtime.resolveDefaultInfobase(project);if(base==null)throw new IllegalStateException("Bind a permitted test base first");
        String resolvedUuid=base.getUuid().toString();
        if(expectedBase!=null&&!expectedBase.equals(resolvedUuid))throw new IllegalStateException("TestClient base UUID changed before launch");
        if(recorderSession==null){
            startReservation.phase("checking_synchronization");
            var state=runtime.synchronizationState(project);
            var blocked=startBlock(project,resolvedUuid,state);
            if(!blocked.isEmpty())throw new PreflightBlocked(blocked);
        }
        startReservation.phase("resolving_consent_scope");
        var consentScope=consentScope(args);
        String targetIdentity = InfobasePaths.hash(InfobasePaths.connectionIdentity(base.getConnectionString().asConnectionString()));
        if (!base.getUuid().toString().equals(consentScope.get("base_uuid"))
                || !targetIdentity.equals(consentScope.get("target_identity_sha256"))) {
            throw new IllegalStateException("Project binding changed before TestClient consent");
        }
        RuntimeConsentPolicy.assertToolAllowed("edt_test_client");
        if (scenarioScope!=null && !scenarioScope.equals(TaskSessionService.fingerprint(consentScope)))
            throw new IllegalStateException("Approved TestClient scope changed");
        DirectClientStorage.active(root);
        startReservation.phase("selecting_python");
        timeline.next("selecting_python");try(var selection=selectEnvironment(args)){
        Path python=selection.python();
        RuntimeProcessLifecycle.global().require(lifecycle);
        startReservation.phase("claiming_consent");
        var leaseScope=scenarioConsentScope(consentScope,scenarioRunId);
        Map<String,Object> consentLease;
        try {
            consentLease=RuntimeConsentPolicy.workspace().claimForMcp("edt_test_client",leaseScope);
        } catch (RuntimeConsentPolicy.OneTimeUsed used) {
            var result=new LinkedHashMap<String,Object>(Map.of("state","blocked","reason","one_time_consent_used",
                    "project",project,"base_uuid",resolvedUuid,"client_started",false,
                    "action_dispatched",false,"configuration_updated",false,"outcome_unknown",false));
            if(scenarioRunId==null) result.put("next_call",
                    RuntimeConsentPolicy.call("edt_test_client",Map.of("action","consent_status",
                            "project",project,"base_uuid",resolvedUuid,"client_kind",clientKind)));
            else result.put("consent_scope",Map.of("dt_scenario_run_id",scenarioRunId));
            throw new PreflightBlocked(result);
        }
        String id=startReservation.id();
        var state=new LinkedHashMap<String,Object>();state.put("consent_lease",consentLease);if(scenarioRunId!=null)state.put("dt_scenario_run_id",scenarioRunId);state.put("client_id",id);if(recorderSession!=null)state.put("recorder_session_id",recorderSession);state.put("project",project);state.put("base_uuid",base.getUuid().toString());state.put("base_identity_sha256",baseHash(base.getConnectionString().asConnectionString()));state.put("state","starting");if(startJobId!=null)state.put("start_job_id",startJobId);state.put("readiness_timeout_s",readinessSeconds);state.put("client_kind",clientKind);state.put("startup_phase","preparing_worker");state.put("protocol_connected",false);if(selection.environmentId()!=null)state.put("environment_id",selection.environmentId());timeline.next("preparing_worker");state.put("startup_timeline",timeline.snapshot());save(id,state);startReservation.commit();startReservation.launchPhase("preparing_worker",false);reserved.accept(id);
        try{
            Pipe pipe=DirectClientLifecycle.active(root.resolve(id),()->load(id),()->RuntimeProcessLifecycle.global().launch(lifecycle,()->{
            Path worker=dir(id).resolve("worker");Files.createDirectory(worker);
            var ownedFiles=new LinkedHashMap<String,String>();state.put("worker_files_sha256",ownedFiles);save(id,state);
            for(String name:RESOURCES){Path file=worker.resolve(name);Files.createDirectories(file.getParent());try(var input=DirectTestClientService.class.getResourceAsStream("/resources/test-client/"+name)){if(input==null)throw new IllegalStateException("Packaged TestClient worker missing");Files.copy(input,file);}ownedFiles.put(name,HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file))));save(id,state);}
            Pipe ownedPipe=new Pipe(python,worker.resolve("worker.py"),dir(id),selection.environmentId()==null?null:python.getParent().getParent().getParent().resolve("temp"));try{RuntimeProcessLifecycle.global().own(lifecycle,dir(id)+"/worker",ownedPipe);}catch(RuntimeException failed){ownedPipe.close();throw failed;}PIPES.put(id,ownedPipe);state.put("worker_pid",ownedPipe.process.pid());state.put("worker_started_at",ownedPipe.process.info().startInstant().orElseThrow().toString());try{save(id,state);}catch(Exception failed){PIPES.remove(id,ownedPipe);ownedPipe.close();RuntimeProcessLifecycle.global().forget(dir(id)+"/worker");throw failed;}return ownedPipe;}));
            var probe=pipe.call(Map.of("action","probe"));if(!Boolean.TRUE.equals(probe.get("success")))throw new IllegalStateException("Python runtime requires pywin32 and cryptography; prepare the explicit isolated runtime first");
            int port;try(var reservation=new ServerSocket(0,1,java.net.InetAddress.getByName("127.0.0.1"))){port=reservation.getLocalPort();}
            var info=runtime.resolveThickClientInfo(base);var access=runtime.resolveAccessSettings(base);
            Path executable=clientKind.equals("thick")?info.component().getFile().toPath():info.component().getFile().toPath().resolveSibling("1cv8c.exe");if(!Files.isRegularFile(executable))throw new IllegalStateException("Selected platform client executable unavailable");
            var version=com.sun.jna.platform.win32.VersionUtil.getFileVersionInfo(executable.toString());int ms=version.dwFileVersionMS.intValue(),ls=version.dwFileVersionLS.intValue();String platform=(ms>>>16)+"."+(ms&65535)+"."+(ls>>>16)+"."+(ls&65535);state.put("platform_version",platform);
            var builder=new RuntimeExecutionCommandBuilder(executable.toFile(),ThickClientMode.ENTERPRISE);builder.forInfobase(base.getConnectionString(),false);builder.clientType(clientKind.equals("thick")?com._1c.g5.v8.dt.platform.services.model.ClientType.THICK_CLIENT:com._1c.g5.v8.dt.platform.services.model.ClientType.THIN_CLIENT);
            if(access.isInfobaseAuthentication()){if(access.getUserName()!=null)builder.userName(access.getUserName());if(access.getPassword()!=null)builder.userPassword(access.getPassword());}else builder.osAuthentication(true);
            builder.disableStartupDialogs().disableStartupMessages().logTo(dir(id).resolve("client.log").toFile(),true);
            startReservation.launchPhase("launching_process",null);timeline.next("launching_process");state.put("startup_phase","launching_process");state.put("startup_timeline",timeline.snapshot());save(id,state);var command=builder.toProcessBuilder();command.command().addAll(List.of("/TESTCLIENT","-TPort",Integer.toString(port)));if(recorderSession!=null)command.command().addAll(List.of("/UILogRecorder","-TPort",Integer.toString(port)));if((ms>>>16)==8&&(ms&65535)>=5)command.command().add("/i85");command.directory(dir(id).toFile());command.environment().clear();command.environment().putAll(RunnerEnvironment.isolated(System.getenv()));command.redirectErrorStream(true);command.redirectOutput(dir(id).resolve("process.log").toFile());DirectClientLifecycle.active(root.resolve(id),()->load(id),()->RuntimeProcessLifecycle.global().launch(lifecycle,()->{requireConsent(state);Process child=command.start();RuntimeProcessLifecycle.global().ownProcess(lifecycle,dir(id)+"/client",child);
            startReservation.launchPhase("connecting_protocol",true);timeline.next("connecting_protocol");state.put("startup_timeline",timeline.snapshot());state.put("startup_phase","connecting_protocol");state.put("pid",child.pid());state.put("process_started_at",child.info().startInstant().orElseThrow().toString());state.put("port",Integer.toString(port));try{save(id,state);}catch(Exception failed){try{RuntimeProcessLifecycle.global().closeOwned(dir(id)+"/client");}catch(Exception preserved){failed.addSuppressed(preserved);}throw failed;}return child;}));
            var result=finishStartup(id,state,pipe,readinessSeconds,timeline,stage->startReservation.launchPhase(stage,true));
            if(result.get("startup_phase") instanceof String phase && !Set.of("stopped","cleaned").contains(result.get("state")))
                startReservation.launchPhase(phase,true);
            return result;
        }catch(Exception error){synchronized(lock(id)){if(Set.of("stopped","cleaned").contains(load(id).get("state")))return status(id);}timeline.finish("failed");state.put("startup_timeline",timeline.snapshot());state.put("startup_error_type",error.getClass().getSimpleName());
            if(error instanceof ClientBindingVerifier.ProcessEvidenceUnavailable unavailable) {
                state.put("startup_failure",Map.of("reason",unavailable.reason,"phase",state.get("startup_phase"),
                        "process_identity_proven",false,"readiness_timeout_s",readinessSeconds));
            } else state.put("startup_observation",startupObservation(state));
            var license=developerLicenseDiagnostic(dir(id).resolve("client.log"));
            if(!license.isEmpty()){
                state.put("startup_failure",license);
                com.codepilot1c.core.tools.workspace.BackgroundJobRegistry.currentProgressSink().accept(Map.of("startup_failure",license,"client_id",id));
            }
            state.put("state","start_failed");
            try {save(id,state);}catch(Exception persistenceFailure){error.addSuppressed(persistenceFailure);}
            reportFailedStartupStop(id,state,error);
            if(!license.isEmpty())throw new IllegalStateException("client_id="+id+" start failed: "+license.get("message"));
            throw new IllegalStateException("client_id="+id+" start failed: "+error.getMessage(),error);
        }
        }
        }
    }

    private void reportFailedStartupStop(String id,Map<String,Object> state,Exception error) {
        var proof=new LinkedHashMap<String,Object>();
        proof.put("client_id",id);
        if(state.containsKey("startup_identity"))proof.put("startup_identity",state.get("startup_identity"));
        if(state.containsKey("startup_failure"))proof.put("startup_failure",state.get("startup_failure"));
        try {
            var stopped=stop(id);
            proof.put("owned_process_stop_confirmed",Set.of("stopped","cleaned").contains(stopped.get("state")));
        } catch (Exception failure) {
            proof.put("owned_process_stop_confirmed",false);
            proof.put("stop_error_type",failure.getClass().getSimpleName());
            error.addSuppressed(failure);
        }
        BackgroundJobRegistry.currentProgressSink().accept(proof);
        try {
            synchronized(lock(id)) {
                var persisted=load(id);
                if(!Boolean.TRUE.equals(persisted.get("cleaned"))) {
                    persisted.put("startup_cleanup",proof);
                    save(id,persisted);
                }
            }
        } catch (Exception persistenceFailure) {
            error.addSuppressed(persistenceFailure);
        }
    }

    private static PythonEnvironmentService.Selection selectEnvironment(Map<String,Object> args)throws Exception {
        try {
            return PythonEnvironmentService.workspace().select(args);
        } catch (PythonEnvironmentService.SetupRequired setup) {
            throw new PreflightBlocked(Map.of("state","needs_setup","reason","testclient_environment_required",
                    "client_started",false,"configuration_updated",false,
                    "next_call",RuntimeConsentPolicy.call("edt_test_client",Map.of("action","prepare_environment"))));
        }
    }
    public Map<String,Object> consentScope(Map<String,Object> args)throws Exception {
        String project=required(args,"project"),kind=DirectClientStartup.kind(args);var base=runtime.resolveDefaultInfobase(project);if(base==null)throw new IllegalStateException("Bound base required");var info=runtime.resolveThickClientInfo(base);
        Path executable=kind.equals("thick")?info.component().getFile().toPath():info.component().getFile().toPath().resolveSibling("1cv8c.exe");
        return RuntimeConsentPolicy.scope(project,"testclient",Map.of("client_kind",kind,"executable",executable.toRealPath().toString(),"executable_sha256",HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(executable)))));
    }
    public Map<String,Object> consent(Map<String,Object> args)throws Exception {
        String action=required(args,"action");if(action.startsWith("consent_revoke"))return RuntimeConsentPolicy.operation("edt_test_client",Map.of(),Map.of(),args);
        var selector=new LinkedHashMap<String,Object>();selector.put("project",required(args,"project"));selector.put("client_kind",DirectClientStartup.kind(args));return RuntimeConsentPolicy.operation("edt_test_client",selector,consentScope(selector),args);
    }
    private static Map<String,Object> scenarioConsentScope(Map<String,Object> scope,String runId) {
        if(runId==null)return scope;
        var scoped=new LinkedHashMap<>(scope);
        scoped.put("dt_scenario_run_id",runId);
        return scoped;
    }
    private Map<String,Object> clientConsentScope(Map<String,Object> state)throws Exception {
        var args=Map.<String,Object>of("project",state.get("project"),"client_kind",state.getOrDefault("client_kind","thin"));
        return scenarioConsentScope(consentScope(args),(String)state.get("dt_scenario_run_id"));
    }
    private void requireConsent(Map<String,Object> state)throws Exception {
        RuntimeConsentPolicy.assertToolAllowed("edt_test_client");
        RuntimeConsentPolicy.workspace().requireUse(clientConsentScope(state),TaskSessionService.object(state.get("consent_lease")));
    }
    private final class StartupBinding {
        private final DirectClientStartup.Budget budget;
        private final DirectClientStartup.ProcessVerification identity=new DirectClientStartup.ProcessVerification();
        private final Map<String,Object> diagnosticsState;

        StartupBinding(Map<String,Object> state,int readinessSeconds) {
            diagnosticsState=state;
            budget=new DirectClientStartup.Budget(readinessSeconds,System::nanoTime);
        }

        VerifiedProcess verify(Map<String,Object> state)throws Exception {
            try {
                return identity.await(budget,remaining->verifyTarget(state,remaining),Thread::sleep);
            } finally {
                diagnosticsState.put("startup_identity",identity.diagnostics(budget));
            }
        }
    }

    private Map<String,Object> startupContext(String id,StartupBinding binding)throws Exception {
        var state=load(id);
        if(!"starting".equals(state.get("state"))||journal(id).blockingOperation().isPresent())
            throw new IllegalStateException("Bootstrap is startup-only; business barriers cannot be bypassed");
        requireConsent(state);
        var current=binding==null?new StartupBinding(state,DirectClientStartup.timeout(state)):binding;
        var process=current.verify(state);
        return new LinkedHashMap<>(Map.of("pid",process.handle().pid(),"started",process.started().toString(),
                "executable",process.executable(),"capability","testclient","consent_scope",clientConsentScope(state),
                "consent_lease",state.get("consent_lease")));
    }
    public Map<String,Object> startupInspect(String id)throws Exception{return startupInspect(id,null);}
    private Map<String,Object> startupInspect(String id,StartupBinding binding)throws Exception {
        return StartupConsentService.inspect(dir(id),()->startupContext(id,binding),"edt_test_client",Map.of("client_id",id));
    }
    public Map<String,Object> startupAnswer(Map<String,Object> args)throws Exception {String id=required(args,"client_id");return StartupConsentService.answer(dir(id),()->startupContext(id,null),args);}
    public Map<String,Object> resume(String id)throws Exception {
        var state=load(id);DirectClientLifecycle.requireActive(state);requireConsent(state);StartupConsentService.requireNoUnknown(dir(id));if("running".equals(state.get("state")))return status(id);if(Boolean.TRUE.equals(state.get("startup_handshake_attempted"))&&!Boolean.TRUE.equals(state.get("protocol_connected")))throw new IllegalStateException("Original handshake outcome unknown; no reconnect, inspect/stop/cleanup only");
        try {
            return finishStartup(id,state,pipe(id),DirectClientStartup.timeout(state),new StartupTimeline(),ignored->{});
        } catch (ClientBindingVerifier.ProcessEvidenceUnavailable unavailable) {
            state.put("startup_failure",Map.of("reason",unavailable.reason,"phase",state.get("startup_phase"),
                    "process_identity_proven",false,"readiness_timeout_s",DirectClientStartup.timeout(state)));
            save(id,state);
            reportFailedStartupStop(id,state,unavailable);
            throw unavailable;
        }
    }
    private Map<String,Object> finishStartup(String id,Map<String,Object> state,Pipe pipe,int readinessSeconds,StartupTimeline timeline,java.util.function.Consumer<String> progress)throws Exception {
        var binding=new StartupBinding(state,readinessSeconds);
        var budget=binding.budget;
        requireConsent(state);
        DirectClientStartup.Verify verify=()->binding.verify(state);
        state.remove("startup_helper_diagnostics");
        if(!Boolean.TRUE.equals(state.get("protocol_connected"))){
            var cadence=new DirectClientStartup.InspectionCadence(System::nanoTime);
            while(budget.remainingMillis()>0){
                verify.check();
                boolean inspected=cadence.due(false)&&!state.containsKey("startup_helper_diagnostics");
                if(inspected&&inspectStartupDecision(id,state,cadence,binding))return status(id);
                var listener=pipe.call(Map.of("action","listener","port",Integer.parseInt(state.get("port").toString()),"pid",state.get("pid")));
                if(Boolean.TRUE.equals(listener.get("listening"))){
                    if(!inspected&&!state.containsKey("startup_helper_diagnostics")&&inspectStartupDecision(id,state,cadence,binding))return status(id);int handshakeBudget;synchronized(lock(id)){handshakeBudget=budget.remainingMillis();if(handshakeBudget==0)break;var current=load(id);DirectClientLifecycle.requireActive(current);if(Boolean.TRUE.equals(current.get("startup_handshake_attempted")))throw new IllegalStateException("Original handshake already claimed; inspect original startup, no reconnect");state.put("startup_handshake_attempted",true);save(id,state);}var connected=pipe.call(Map.of("action","connect","port",Integer.parseInt(state.get("port").toString()),"pid",state.get("pid"),"platform_version",state.get("platform_version"),"process_started_at",state.get("process_started_at"),"startup_timeout_ms",handshakeBudget));
                    if(!Boolean.TRUE.equals(connected.get("success"))){state.put("startup_phase","handshake_outcome_unknown");state.put("startup_diagnostics",connected);save(id,state);return status(id);}
                    state.put("protocol_connected",true);save(id,state);break;
                }
                Thread.sleep(200);
            }
        }
        if(!Boolean.TRUE.equals(state.get("protocol_connected"))){state.put("startup_phase",waitingStartupPhase(state));save(id,state);return status(id);}
        state.put("startup_phase","waiting_for_ui");save(id,state);progress.accept("waiting_for_ui");var startup=DirectClientStartup.await(ms->pipe.call(Map.of("operation","ready","startup_timeout_ms",ms)),()->{verify.check();requireConsent(state);},budget);
        var ready=TaskSessionService.object(startup.getOrDefault("observation",startup));
        state.put("startup_diagnostics",ready);
        if(!Boolean.TRUE.equals(ready.get("success"))){var question=budget.remainingMillis()>0?inspectStartupWhileWaiting(id,state,binding):Map.of();if(Boolean.TRUE.equals(question.get("success"))||Boolean.TRUE.equals(question.get("platform_question_present"))){state.put("startup_phase","awaiting_platform_consent");state.put("startup_decision",question);}else state.put("startup_phase",waitingStartupPhase(state));save(id,state);return status(id);}
        state.remove("startup_decision");timeline.finish("ready");state.put("startup_timeline",timeline.snapshot());state.put("ui_ready",true);state.put("startup_phase","ready");state.put("state","running");save(id,state);return status(id);
    }
    private boolean inspectStartupDecision(String id,Map<String,Object> state,DirectClientStartup.InspectionCadence cadence,
            StartupBinding binding)throws Exception{
        long started=System.nanoTime();
        var question=inspectStartupWhileWaiting(id,state,binding);
        cadence.inspected(started);
        state.put("startup_inspections",cadence.timing());
        if(!Boolean.TRUE.equals(question.get("success"))&&!Boolean.TRUE.equals(question.get("platform_question_present")))return false;
        state.put("startup_phase","awaiting_platform_consent");
        state.put("startup_decision",question);
        save(id,state);
        return true;
    }

    private Map<String,Object> inspectStartupWhileWaiting(String id,Map<String,Object> state,StartupBinding binding)throws Exception {
        if (state.containsKey("startup_helper_diagnostics")) return Map.of();
        var inspection=startupInspect(id,binding);
        if (Boolean.TRUE.equals(inspection.get("restore_required"))) {
            throw new IllegalStateException("Owned startup visibility still needs restoration");
        }
        if ("startup_helper_unavailable".equals(inspection.get("reason"))) {
            // A failed read-only helper does not prove or dismiss a platform question.
            // Keep waiting for the owned port and an actual 1C UI readiness receipt.
            state.put("startup_helper_diagnostics",inspection.get("startup_helper_diagnostics"));
        }
        return inspection;
    }

    private static String waitingStartupPhase(Map<String,Object> state) {
        return state.containsKey("startup_helper_diagnostics") ? "awaiting_manual_startup" : "awaiting_runtime";
    }

    private static Map<String,Object> unavailableStatus(String id) {
        return Map.of("client_id",id,"state","unavailable","reason","client_receipt_unavailable","can_observe",false);
    }
    public Map<String,Object> status(String id)throws Exception {
        var active=DirectClientStorage.key(root,id);
        var pending=DirectClientStartReservation.preflight(active);
        if(pending!=null)return pending;
        Map<String,Object> state;
        try {
            if(Files.notExists(active,LinkOption.NOFOLLOW_LINKS)
                    && Files.notExists(root.resolve("history").resolve(id),LinkOption.NOFOLLOW_LINKS))
                return unavailableStatus(id);
            state=load(id);
        } catch(java.nio.file.NoSuchFileException unavailable) {
            return unavailableStatus(id);
        }
        var out=new LinkedHashMap<String,Object>();for(String key:List.of("client_id","start_job_id","project","base_uuid","base_identity_sha256","state","platform_version","pid","process_started_at","cleaned","environment_id","ui_ready","client_kind","startup_phase","protocol_connected","startup_diagnostics","last_failure","startup_timeline","startup_error_type","startup_observation","startup_failure","startup_helper_diagnostics","startup_inspections","startup_identity","startup_cleanup","consent_lease","startup_decision","startup_handshake_attempted"))if(state.containsKey(key))out.put(key,state.get(key));out.put("transport","testclient");
        if(state.get("startup_timeline") instanceof Map<?,?>)out.put("startup_timeline",StartupTimeline.live(TaskSessionService.object(state.get("startup_timeline")),System.currentTimeMillis()));boolean verified=false;if(PIPES.containsKey(id))try{verifyTarget(state);verified=true;}catch(Exception unavailable){}out.put("live_client_binding_verified",verified);Pipe current=PIPES.get(id);boolean connected=verified&&current!=null&&current.available()&&"running".equals(state.get("state"));out.put("connected",connected);effectiveReadiness(out,state,connected);boolean blocked=false;if(!Boolean.TRUE.equals(state.get("cleaned"))){var barrier=journal(id).blockingOperation();blocked=barrier.isPresent();barrier.ifPresent(value->out.put("blocking_operation_id",value));if(blocked){var blockedRecord=journal(id).read(barrier.orElseThrow());if("outcome_unknown".equals(blockedRecord.get("state")))out.put("ui_ready",false);out.put("mutation_barrier_reason","active_or_unknown_operation");}}out.put("mutation_blocked",blocked);boolean consentValid=false;if(!Set.of("stopped","cleaned").contains(state.get("state")))try{requireConsent(state);StartupConsentService.requireNoUnknown(dir(id));consentValid=true;}catch(Exception invalid){}out.put("consent_valid",consentValid);out.put("can_observe",connected);out.put("can_mutate",connected&&!blocked&&consentValid);
        if("starting".equals(out.get("state"))&&"awaiting_manual_startup".equals(out.get("startup_phase"))){
            out.put("user_action","Inspect the existing owned 1C client for a startup prompt. Resolve it manually before resuming this client.");
            out.put("next_call",RuntimeConsentPolicy.call("edt_test_client",Map.of("action","resume","client_id",id)));
        }
        if(!blocked && verified && current!=null && current.available() && current.needsObservation){
            out.put("connected",false);
            out.put("transport_state","broken");
            out.put("ui_ready",false);
            out.put("protocol_connected",false);
            out.put("can_mutate",false);
            out.put("next_call",RuntimeConsentPolicy.call("edt_form_state",Map.of("transport","testclient","view","elements","client_id",id)));
        }
        if(!blocked && verified && "running".equals(state.get("state"))
                && "broken".equals(out.get("transport_state")) && !out.containsKey("next_call")){
            out.put("next_call",RuntimeConsentPolicy.call("edt_test_client",Map.of("action","cleanup","client_id",id)));
        }
        return out;
    }
    static void effectiveReadiness(Map<String,Object> out,Map<String,Object> startup,boolean connected){
        out.put("startup_ui_ready",Boolean.TRUE.equals(startup.get("ui_ready")));out.put("startup_transport_state",startup.getOrDefault("transport_state","unknown"));out.put("ui_ready",connected&&Boolean.TRUE.equals(startup.get("ui_ready")));out.put("protocol_connected",connected);
        if(connected)out.put("transport_state","usable");
        else if(startup.get("last_failure") instanceof Map<?,?> failure&&"broken".equals(failure.get("transport_state")))out.put("transport_state","broken");
        else out.put("transport_state","disconnected");
    }
    static Map<String,Object> developerLicenseDiagnostic(Path log){
        if(!Files.isRegularFile(log,java.nio.file.LinkOption.NOFOLLOW_LINKS))return Map.of();
        try(var input=Files.newInputStream(log,java.nio.file.LinkOption.NOFOLLOW_LINKS)){
            byte[] bytes=input.readNBytes(65536);
            for(var encoding:List.of(java.nio.charset.StandardCharsets.UTF_8,java.nio.charset.StandardCharsets.UTF_16LE,
                    java.nio.charset.StandardCharsets.UTF_16BE,java.nio.charset.Charset.forName("windows-1251"))){
                String message=new String(bytes,encoding).toLowerCase(java.util.Locale.ROOT);
                boolean russian=message.contains("превышено ограничение лицензии для разработчиков")
                        && message.contains("на количество клиентов информационной базы");
                boolean english=message.contains("developer license") && message.contains("number of")
                        && message.contains("infobase clients") && message.contains("exceeded");
                if(russian || english)return Map.of(
                        "reason","developer_license_client_limit",
                        "source","owned_client_log",
                        "message","1C refused startup because the developer license client limit for this infobase was reached. Check existing 1C sessions for this base, including the EDT Configurator agent, and release an idle session through its owner before retrying.",
                        "other_processes_stopped",false);
            }
        }catch(java.io.IOException ignored){/* Missing diagnostics cannot replace the original startup error. */}
        return Map.of();
    }

    private Map<String,Object> startupObservation(Map<String,Object> state){
        var out=new LinkedHashMap<String,Object>();out.put("observed_before_owned_process_stop",true);
        try{var process=verifyProcess(state);out.put("process_alive",process.isAlive());var listed=ProcessWindowCapture.execute("list",process.pid(),null,null);var rows=(List<?>)listed.get("processes");var row=TaskSessionService.object(rows.get(0));var windows=(List<?>)row.get("windows");out.put("window_count",windows.size());out.put("visible_window_count",windows.stream().map(TaskSessionService::object).filter(w->Boolean.TRUE.equals(w.get("visible"))).count());out.put("observation_available",true);}
        catch(Exception unavailable){out.put("observation_available",false);out.put("observation_error_type",unavailable.getClass().getSimpleName());}
        return out;
    }
    public Map<String,Object> observe(Map<String,Object> args)throws Exception {
        String id=required(args,"client_id");var state=load(id);if(!"running".equals(state.get("state")))throw new IllegalStateException("Direct client is not running");verifyTarget(state);
        var payload=new LinkedHashMap<>(args);payload.remove("transport");payload.remove("client_id");if(!Set.of("view","fields","element_paths","snapshot_id","table","columns","wait_timeout_ms","operation_timeout_s","first_rpc_timeout_s").containsAll(payload.keySet()))throw new IllegalArgumentException("Direct observation accepts only view/fields/element_paths/snapshot_id/table/columns/wait_timeout_ms/operation_timeout_s; max_depth/group/only_visible/endpoint/delta/pagination are Vanessa options");if("table".equals(payload.get("view"))){required(payload,"table");if(payload.containsKey("columns"))validateColumns(payload.get("columns"));}else if(payload.containsKey("table")||payload.containsKey("columns"))throw new IllegalArgumentException("table/columns require view=table");if(payload.containsKey("element_paths"))validateObservationPaths(payload);DirectClientTiming.validate(payload);if(payload.containsKey("wait_timeout_ms")||payload.containsKey("first_rpc_timeout_s")){if(payload.containsKey("snapshot_id"))throw new IllegalArgumentException("Saved details do not wait");}payload.put("operation",payload.containsKey("snapshot_id")?"details":"observe");DirectClientTransport.validatePayload(payload);
        boolean live="observe".equals(payload.get("operation"));
        Map<String,Object> evidence;
        var began=Instant.now();
        try{synchronized(lock(id)){evidence=priorEvidence(load(id),began);}}
        catch(Exception unavailable){evidence=priorEvidence(Map.of(),began);}
        long started=System.nanoTime();
        Map<String,Object> result;
        try{result=pipe(id).call(payload);}catch(Exception unavailable){result=DirectClientTransport.failure(unavailable,false);}
        if(live && Boolean.TRUE.equals(result.get("success")))noteObservation(id,"last_form_read",started,Instant.now());
        if(live && DirectClientTransport.activeWindowWithoutReply(result)){
            evidence.put("failure","active_window_wire_timeout_no_reply_bytes");
            evidence.put("application_cause","unknown");
            evidence.put("scope","prior_events_from_direct_testclient_calls_on_this_client");
            result.put("observation_evidence",evidence);
            DirectClientTransport.describeRecovery(result,id);
            result.put("message","No response bytes arrived for the GET_ACTIVE_WINDOW read before its deadline. Application-side cause is not established. Check the recovery field before deciding whether to restart the client.");
        }
        describeElementObservation(result,id,payload);
        try{noteFailure(id,result,null);}catch(Exception diagnosticUnavailable){/* The actual observation remains authoritative. */}
        result.put("client_id",id);result.put("live_client_binding_verified",true);return result;
    }
    static void describeElementObservation(Map<String,Object> result,String clientId,Map<String,Object> request) {
        if (result.containsKey("next_call") || !"usable".equals(result.get("transport_state"))) return;
        boolean windowOnly = Boolean.TRUE.equals(result.get("success")) && "active_window".equals(result.get("scope"));
        boolean missingTarget = "element_snapshot_required".equals(result.get("reason"))
                && Boolean.FALSE.equals(result.get("action_dispatched"));
        if (!windowOnly && !missingTarget) return;
        var args = new LinkedHashMap<String,Object>(Map.of("transport","testclient","client_id",clientId,"view","elements"));
        if (missingTarget && request.get("table") instanceof String table) {
            args.put("view","table");
            args.put("table",table);
        }
        result.put("next_call",Map.of("tool","edt.status","arguments",Map.of("op","edt_form_state","args",args)));
        result.put("scope_note","An active_window snapshot proves window and form identity. Read controls before acting. For large ordinary forms pass the exact root-relative element_paths you need to the elements read.");
    }

    private void noteFailure(String id,Map<String,Object> result,String operation)throws Exception {
        if(Boolean.TRUE.equals(result.get("success"))||!result.containsKey("diagnostics"))return;
        synchronized(lock(id)){var fresh=load(id);if(Boolean.TRUE.equals(fresh.get("cleaned")))return;var failure=new LinkedHashMap<String,Object>();for(String key:List.of("state","reason","stage","failed_step_index","transport_state","execution_state","action_dispatched","outcome_unknown","diagnostics","observation_evidence","next_call"))if(result.containsKey(key))failure.put(key,result.get(key));failure.put("recorded_at",Instant.now().toString());failure.put("historical",true);if(operation!=null)failure.put("operation_id",operation);fresh.put("last_failure",failure);saveDiagnostic(id,fresh);}
    }
    private Pipe pipe(String id){var pipe=PIPES.get(id);if(pipe==null||!pipe.available())throw new DirectClientTransport.WorkerFailure(false,Map.of("failure_kind","worker_unavailable_before_request","pipe_request_state","not_sent","worker_alive",pipe!=null&&pipe.process.isAlive()),null);return pipe;}
    Map<String,Object> recorderIdentity(String id, String sessionId, String baseUuid) throws Exception {
        var state = load(id);
        if (!sessionId.equals(state.get("recorder_session_id")) || !baseUuid.equals(state.get("base_uuid"))) {
            throw new IllegalStateException("TestClient belongs to another recording session or base");
        }
        if (!"running".equals(state.get("state"))) {
            throw new IllegalStateException("The dedicated recording client is unavailable");
        }
        verifyTarget(state);
        requireConsent(state);
        StartupConsentService.requireNoUnknown(dir(id));
        return state;
    }

    void transferRecorder(String id, String previousSession, String newSession, String baseUuid,
            java.util.function.Consumer<Map<String,Object>> reserve) throws Exception {
        synchronized (lock(id)) {
            var state = recorderIdentity(id, previousSession, baseUuid);
            pipe(id);
            var journal = journal(id);
            if (journal.blockingOperation().isPresent()) {
                throw new IllegalStateException("The previous TestClient has an active or unresolved operation");
            }
            var stopped = journal.result(DirectClientJournal.hash("recording_finish-" + previousSession));
            if (!Boolean.TRUE.equals(stopped.get("recording_acknowledged"))
                    || !Boolean.TRUE.equals(stopped.get("success"))) {
                throw new IllegalStateException("Previous recording stop is unconfirmed");
            }
            reserve.accept(state);
            state.put("recorder_session_id", newSession);
            save(id, state);
        }
    }

    Map<String,Object> record(String id, String sessionId, String baseUuid, boolean finish) throws Exception {
        var journal = journal(id);
        String operation = finish ? "recording_finish" : "recording_begin";
        String key = operation + "-" + sessionId;
        var payload = Map.<String,Object>of("operation", operation, "operation_timeout_s", 15);
        var original = journal.existing(key, payload);
        if (original.isPresent()) {
            return journal.result(DirectClientJournal.hash(key));
        }
        recorderIdentity(id, sessionId, baseUuid);
        var claim = journal.claim(key, payload);
        String operationId = DirectClientJournal.hash(key);
        if (!claim.created()) {
            return journal.result(operationId);
        }
        Map<String,Object> result;
        try {
            result = pipe(id).call(DirectClientTransport.wirePayload(payload, operationId));
        } catch (Exception unavailable) {
            result = DirectClientTransport.failure(unavailable, true);
        }
        if (Boolean.TRUE.equals(result.get("success"))) {
            result = new LinkedHashMap<>(result);
            result.put("acknowledged_at", Instant.now().toString());
        }
        DirectActionCompletion.finish(journal, operationId, result, null);
        return journal.result(operationId);
    }

    byte[] recordingJournal(String id, Map<String,Object> receipt) throws Exception {
        String operationId = String.valueOf(receipt.get("operation_id"));
        if (!operationId.matches("[a-f0-9]{64}") || !Boolean.TRUE.equals(receipt.get("success"))) {
            throw new IllegalArgumentException("Verified recording stop receipt is required");
        }
        Path folder = dir(id).resolve("operations");
        if (Files.isSymbolicLink(folder)) {
            throw new IllegalStateException("Recording storage changed");
        }
        Path journal = folder.resolve(operationId + ".uilog.xml");
        try (var input = Files.newInputStream(journal, LinkOption.NOFOLLOW_LINKS)) {
            byte[] data = input.readNBytes(4 * 1024 * 1024 + 1);
            String hash = HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(data));
            if (data.length > 4 * 1024 * 1024 || !hash.equals(receipt.get("journal_sha256"))) {
                throw new IllegalStateException("Native journal hash differs from the recorded result");
            }
            return data;
        }
    }

    public Map<String,Object> act(Map<String,Object> args)throws Exception {
        return act(args,null);
    }

    public Map<String,Object> actApprovedDtScenario(String runId,Map<String,Object> args)throws Exception {
        return act(args,Objects.requireNonNull(runId));
    }

    private Map<String,Object> act(Map<String,Object> args,String scenarioRunId)throws Exception {
        String id=required(args,"client_id"),key=required(args,"idempotency_key");var state=load(id);if(Boolean.TRUE.equals(state.get("cleaned")))throw new IllegalStateException("Cleanup removed operation details");
        if (scenarioRunId!=null && !Objects.equals(state.get("dt_scenario_run_id"),scenarioRunId))
            throw new IllegalStateException("This TestClient lease covers only approved DT scenario actions");
        var payload=new LinkedHashMap<>(args);payload.keySet().removeAll(Set.of("transport","client_id","idempotency_key"));boolean dialog="dialog_answer".equals(payload.get("action"));if(dialog)validateDialog(payload,state);else validateAction(payload);payload.put("operation",dialog?"dialog_answer":"batch".equals(payload.get("action"))?"batch":"action");
        synchronized(lock(id)){
            var wirePayload=DirectClientTransport.wirePayload(payload,DirectClientJournal.hash(key));var journal=journal(id);var previous=journal.existing(key,payload);if(previous.isPresent())return existingReply(journal,previous.orElseThrow(),payload,id);if(!"running".equals(state.get("state")))throw new IllegalStateException("Direct client is not running");verifyTarget(state);requireConsent(state);StartupConsentService.requireNoUnknown(dir(id));
            var claim=dialog?journal.claimDialog(key,payload):journal.claim(key,payload);var record=claim.record();String operation=String.valueOf(record.get("operation_id"));
            if(!claim.created())return existingReply(journal,record,payload,id);
            String job=queueAction(BackgroundJobRegistry.getInstance(),journal,record,()->{
                Map<String,Object> result;
                try{var currentState=load(id);verifyTarget(currentState);requireConsent(currentState);}catch(Exception unavailable){var rejected=new LinkedHashMap<String,Object>(Map.of("success",false,"outcome_unknown",false,"action_dispatched",false,"state","rejected","message","Live client binding changed before dispatch"));var completed=journal.read(operation);completed.put("result",rejected);completed.put("state","failed");journal.write(operation,completed);return JSON.toJson(correlatedResult(rejected,payload,operation));}
                DirectClientTransport.attachTableModes(wirePayload,(form,table)->{
                    String project=String.valueOf(state.get("project"));
                    if(!"EQUAL".equals(runtime.synchronizationState(project).get("equality")))return "unknown";
                    return new com.codepilot1c.core.edt.metadata.EdtMetadataService().tableSelectionMode(project,form,table);
                });
                attachChoiceFormHint(wirePayload, String.valueOf(state.get("project")));
                try{result=pipe(id).call(wirePayload);}catch(Exception unavailable){result=DirectClientTransport.failure(unavailable,true);}
                if (Boolean.TRUE.equals(result.get("choice_reconcile_available"))) {
                    result.put("next_call", RuntimeConsentPolicy.call("edt_test_client",
                            Map.of("action", "reconcile_choice", "client_id", id, "operation_id", operation)));
                } else if ("choice_form_required".equals(result.get("reason"))
                        && result.get("target_form") instanceof String targetForm) {
                    result.put("next_call", choiceFormNextCall(payload, targetForm, id, operation));
                }
                if(!dialog&&Boolean.TRUE.equals(result.get("dialog_available")))result.put("next_call",Map.of("tool","edt.run","arguments",Map.of("op","edt_test_client","args",Map.of("action","dialog_inspect","client_id",id,"blocking_operation_id",operation))));
                DirectClientTransport.describeRecovery(result,id);
                if (Boolean.TRUE.equals(result.get("outcome_unknown")) && result.get("table") instanceof Map<?,?> table
                        && table.containsKey("before_row_count")) {
                    result.putIfAbsent("next_call", RuntimeConsentPolicy.call("edt_test_client",
                            Map.of("action", "result", "client_id", id, "operation_id", operation)));
                }
                describeElementObservation(result,id,payload);
                var primary=result;
                java.util.concurrent.Callable<Map<String,Object>> optionalCapture="menu_open".equals(payload.get("action"))&&!Boolean.FALSE.equals(payload.get("capture"))&&Boolean.TRUE.equals(primary.get("success"))
                    ?()->NativeUiCapture.observe(state,primary,()->{verifyTarget(load(id));return pipe(id).call(Map.of("operation","observe","view","menu","operation_timeout_s",30));}):null;
                result=DirectActionCompletion.finish(journal,operation,primary,optionalCapture);try{noteFailure(id,result,operation);}catch(Exception diagnosticUnavailable){/* Durable operation result already contains diagnostics. */}return JSON.toJson(correlatedResult(result,payload,operation));
            });
            if (job==null) return existingReply(journal,journal.read(operation),payload,id);
            return Map.of("job_id",job,"client_id",id,"operation_id",operation,"next_tool","edt_operation_status");
        }
    }

    private static final Set<String> OPEN_CHOICE_FORM_FIELDS = Set.of(
            "action", "expected_window", "expected_form", "target_form", "snapshot_id", "element",
            "wait_timeout_ms", "operation_timeout_s", "first_rpc_timeout_s", "response_mode");

    static Map<String, Object> choiceFormNextCall(Map<String, Object> request, String targetForm,
            String clientId, String operationId) {
        var action = new LinkedHashMap<>(request);
        action.keySet().retainAll(OPEN_CHOICE_FORM_FIELDS);
        action.put("action", "open_choice_form");
        action.put("target_form", targetForm);
        action.put("transport", "testclient");
        action.put("client_id", clientId);
        action.put("idempotency_key", "choice-form:" + operationId);
        return RuntimeConsentPolicy.call("edt_form_action", action);
    }

    private void attachChoiceFormHint(Map<String, Object> request, String project) {
        if (!"open_choices".equals(request.get("action"))
                || !(request.get("expected_form") instanceof String form)
                || !(request.get("element") instanceof String field)) return;
        try {
            if (!"EQUAL".equals(runtime.synchronizationState(project).get("equality"))) return;
            String target = new com.codepilot1c.core.edt.metadata.EdtMetadataService()
                    .choiceFormWithoutDropDown(project, form, field);
            if (target != null && !target.equals(form)) request.put("_choice_form_only", target);
        } catch (Exception unavailable) {
            // Metadata absence is not evidence that a live field cannot offer a drop-down.
        }
    }

    public Map<String, Object> reconcileChoice(Map<String, Object> args) throws Exception {
        if (!Set.of("action", "client_id", "operation_id", "operation_timeout_s").containsAll(args.keySet()))
            throw new IllegalArgumentException("Unsupported choice reconciliation field");
        String id = required(args, "client_id"), operation = required(args, "operation_id");
        synchronized (lock(id)) {
            var journal = journal(id);
            var record = journal.read(operation);
            if (!(record.get("result") instanceof Map<?, ?> original))
                throw new IllegalStateException("Original choice operation has no recorded result");
            if ("completed".equals(record.get("state")) && Boolean.TRUE.equals(original.get("reconciled")))
                return journal.result(operation);
            if (!"outcome_unknown".equals(record.get("state"))
                    || !Boolean.TRUE.equals(original.get("choice_reconcile_available"))
                    || !journal.blockingOperation().filter(operation::equals).isPresent())
                throw new IllegalStateException("Original choice operation does not support reconciliation");
            var state = load(id);
            verifyTarget(state);
            var payload = new LinkedHashMap<String, Object>();
            payload.put("operation", "choice_reconcile");
            payload.put("blocking_operation_id", operation);
            if (args.containsKey("operation_timeout_s")) payload.put("operation_timeout_s", args.get("operation_timeout_s"));
            DirectClientTiming.validate(payload);
            var observed = pipe(id).call(payload);
            observed.put("operation_id", operation);
            if (!Boolean.TRUE.equals(observed.get("success"))) {
                observed.put("mutation_blocked", true);
                observed.put("original_outcome_unknown", true);
                return observed;
            }
            if (!Boolean.TRUE.equals(observed.get("reconciled"))
                    || !operation.equals(observed.get("original_operation_id")))
                throw new IllegalStateException("Worker receipt does not match the original choice operation");
            observed.put("action", "open_choice_form");
            observed.put("action_dispatched", true);
            observed.put("reconciliation_action_dispatched", false);
            observed.put("outcome_unknown", false);
            observed.put("mutation_blocked", false);
            DirectActionCompletion.finish(journal, operation, observed, null);
            return journal.result(operation);
        }
    }

    static String queueAction(BackgroundJobRegistry registry,DirectClientJournal journal,
            Map<String,Object> record,java.util.concurrent.Callable<String> work)throws Exception {
        var submitted=new CountDownLatch(1);
        var armed=new java.util.concurrent.atomic.AtomicBoolean();
        try {
            String job;
            try {
                job=registry.startJob("test-client-action",()->{
                    submitted.await();
                    if (!armed.get()) return JSON.toJson(Map.of("success",false,"action_dispatched",false,
                            "outcome_unknown",false,"state","rejected","message","Operation reservation was not persisted"));
                    return work.call();
                });
            } catch (java.util.concurrent.RejectedExecutionException rejected) {
                journal.queueRejected(record);
                return null;
            }
            record.put("job_id",job);
            try {
                journal.write((String)record.get("operation_id"),record);
            } catch (Exception unableToPersist) {
                try {journal.queueRejected(record);}catch(Exception unableToResolve){unableToPersist.addSuppressed(unableToResolve);throw unableToPersist;}
                return null;
            }
            armed.set(true);
            return job;
        } finally {
            submitted.countDown();
        }
    }

    public Map<String,Object> inspectDialog(Map<String,Object> args)throws Exception {
        if(!Set.of("action","client_id","blocking_operation_id","operation_timeout_s").containsAll(args.keySet()))throw new IllegalArgumentException("Unsupported dialog inspection field");
        String id=required(args,"client_id"),original=required(args,"blocking_operation_id");var state=load(id);verifyTarget(state);
        var parent=journal(id).read(original);
        if(!"outcome_unknown".equals(parent.get("state"))||!(parent.get("result") instanceof Map<?,?> result)||!Boolean.TRUE.equals(result.get("dialog_available"))||!"usable".equals(result.get("transport_state")))throw new IllegalStateException("Original operation has no captured usable confirmation");
        var payload=new LinkedHashMap<String,Object>();payload.put("operation","dialog_inspect");payload.put("blocking_operation_id",original);if(args.containsKey("operation_timeout_s"))payload.put("operation_timeout_s",args.get("operation_timeout_s"));DirectClientTiming.validate(payload);
        var observed=pipe(id).call(payload);observed.put("client_id",id);observed.put("base_uuid",state.get("base_uuid"));
        if(Boolean.TRUE.equals(observed.get("success"))){
            var options=new ArrayList<Map<String,Object>>();
            if(Boolean.TRUE.equals(observed.get("answer_available")))for(Object value:(List<?>)observed.get("buttons")){
                var button=TaskSessionService.object(value);var grant=Map.of("application_confirmation",true,"base_uuid",state.get("base_uuid"),"blocking_operation_id",original,"dialog_hash",observed.get("dialog_hash"),"button",button.get("name"));
                var answer=new LinkedHashMap<String,Object>(grant);answer.remove("application_confirmation");answer.put("action","dialog_answer");answer.put("client_id",id);answer.put("idempotency_key","dialog-answer:"+observed.get("dialog_hash"));answer.put("authorization",grant);
                options.add(Map.of("label",button.get("title"),"next_call",Map.of("tool","edt.run","arguments",Map.of("op","edt_test_client","args",answer))));
            }
            observed.put("decision",Map.of("kind","application_confirmation","message","Handle only the inspected application confirmation within the current task. Security, trust and password prompts have separate native routes. Original outcome remains unknown.","options",options));
        }
        return observed;
    }
    static void validateDialog(Map<String,Object> payload,Map<String,Object> state){
        if(!Set.of("action","blocking_operation_id","dialog_hash","button","authorization","base_uuid","operation_timeout_s").containsAll(payload.keySet()))throw new IllegalArgumentException("Unsupported dialog answer field");
        for(String field:List.of("blocking_operation_id","dialog_hash"))if(!required(payload,field).matches("[a-f0-9]{64}"))throw new IllegalArgumentException("Invalid "+field);
        String button=required(payload,"button");if(!button.matches("Button[0-9]"))throw new IllegalArgumentException("Use an exact inspected button name");
        String base=required(payload,"base_uuid");if(!base.equals(state.get("base_uuid")))throw new IllegalArgumentException("Authorization base differs from owned client");
        var expected=Map.of("application_confirmation",true,"base_uuid",base,"blocking_operation_id",payload.get("blocking_operation_id"),"dialog_hash",payload.get("dialog_hash"),"button",button);
        if(payload.containsKey("authorization") && !expected.equals(payload.get("authorization")))throw new IllegalArgumentException("Explicit exact one-shot application confirmation authorization required; no security/trust/license/password prompts");
        DirectClientTiming.validate(payload);
    }
    private static Map<String,Object> existingReply(DirectClientJournal journal,Map<String,Object> record,Map<String,Object> payload,String client)throws Exception {
        String operation=String.valueOf(record.get("operation_id"));if(record.get("result") instanceof Map<?,?>)return present(journal.result(operation),payload,operation);if(record.get("job_id") instanceof String job)return Map.of("job_id",job,"client_id",client,"operation_id",operation,"next_tool","edt_operation_status","reused",true);return journal.result(operation);
    }
    private static final Set<String> VIEWPORT_ACTIONS = Set.of("table_scroll_horizontal", "table_reveal_column");
    private static final Set<String> VIEWPORT_FIELDS = Set.of("direction", "horizontal_percent", "column");

    private static void validateViewport(Map<String,Object> args, String action) {
        var fields = new HashSet<>(VIEWPORT_FIELDS);
        fields.addAll(Set.of("action", "expected_window", "expected_form", "snapshot_id", "table",
            "response_mode", "operation_timeout_s", "first_rpc_timeout_s"));
        if (!fields.containsAll(args.keySet())) throw new IllegalArgumentException("Field does not apply to viewport action");
        if (required(args, "expected_form").length() > 1024 || required(args, "table").length() > 128)
            throw new IllegalArgumentException("Viewport action requires an exact source form and table");
        if (action.equals("table_reveal_column")) {
            if (required(args, "column").length() > 128 || args.containsKey("direction") || args.containsKey("horizontal_percent"))
                throw new IllegalArgumentException("Reveal requires only the exact column name");
        } else {
            if (args.containsKey("column") || args.containsKey("direction") == args.containsKey("horizontal_percent"))
                throw new IllegalArgumentException("Scroll requires exactly one direction or horizontal_percent");
            if (args.containsKey("direction") && !Set.of("left", "right").contains(required(args, "direction")))
                throw new IllegalArgumentException("direction must be left or right");
            if (args.containsKey("horizontal_percent") && (!(args.get("horizontal_percent") instanceof Number n)
                    || !Double.isFinite(n.doubleValue()) || n.doubleValue() < 0 || n.doubleValue() > 100))
                throw new IllegalArgumentException("horizontal_percent must be a value from 0 to 100");
        }
    }

    private static final Set<String> TABLE_ACTIONS=Set.of("table_read","table_select","table_add","table_set","table_open");
    private static final Set<String> TABLE_FIELDS=Set.of("table","read_mode","columns","row_match","cells","max_rows","offset","expect_count","expect_rows","target_form");
    private static void textMap(Object value,String name){
        if(!(value instanceof Map<?,?> map)||map.isEmpty()||map.size()>8||map.entrySet().stream().anyMatch(e->!(e.getKey() instanceof String key)||key.isBlank()||key.length()>128||!(e.getValue() instanceof String text)||text.length()>4096))throw new IllegalArgumentException(name+" requires 1..8 named text values");
    }
    private static int boundedInt(Object value,String name,int min,int max){
        if(!(value instanceof Number n))throw new IllegalArgumentException(name+" must be an integer");
        try{int result=new java.math.BigDecimal(n.toString()).intValueExact();if(result<min||result>max)throw new ArithmeticException();return result;}catch(ArithmeticException e){throw new IllegalArgumentException(name+" is outside bounds");}
    }
    private static void validateColumns(Object value){
        if(!(value instanceof List<?> cols)||cols.isEmpty()||cols.size()>8||new HashSet<>(cols).size()!=cols.size()||cols.stream().anyMatch(v->!(v instanceof String name)||name.isBlank()||name.length()>128))throw new IllegalArgumentException("columns requires 1..8 unique element names");
    }
    private static void validateTable(Map<String,Object> args,String action){
        if(args.containsKey("read_mode") && (!"table_read".equals(action) || !"cursor".equals(args.get("read_mode"))))
            throw new IllegalArgumentException("read_mode=cursor requires table_read");
        String table=required(args,"table");if(table.length()>128)throw new IllegalArgumentException("Table name exceeds limit");
        if(action.equals("table_open")){
            String source=required(args,"expected_form"),target=required(args,"target_form");
            if(source.length()>1024||target.length()>1024||source.equals(target))throw new IllegalArgumentException("table_open requires distinct exact source and target forms (up to1024 characters)");
        }else if(args.containsKey("target_form"))throw new IllegalArgumentException("target_form requires table_open");
        if(action.equals("table_read")){
            validateColumns(args.get("columns"));
            if(args.containsKey("cells"))throw new IllegalArgumentException("table_read does not write cells");
            if(args.containsKey("row_match"))textMap(args.get("row_match"),"row_match");
            if(args.containsKey("max_rows"))boundedInt(args.get("max_rows"),"max_rows",1,50);
            if(args.containsKey("offset"))boundedInt(args.get("offset"),"offset",0,1000);
            if(args.containsKey("expect_count"))boundedInt(args.get("expect_count"),"expect_count",0,1000);
            if(args.containsKey("expect_rows")){
                if(!(args.get("expect_rows") instanceof List<?> rows)||rows.size()>50)throw new IllegalArgumentException("expect_rows requires up to50 rows");
                for(Object row:rows){textMap(row,"expect_rows");if(!((Map<?,?>)row).keySet().equals(new HashSet<>((List<?>)args.get("columns"))))throw new IllegalArgumentException("Expected row keys must match columns exactly");}
            }
        }else{
            if(args.keySet().stream().anyMatch(k->Set.of("columns","max_rows","offset","expect_count","expect_rows").contains(k)))throw new IllegalArgumentException("Read options require table_read");
            if(action.equals("table_add")){if(args.containsKey("row_match"))throw new IllegalArgumentException("table_add does not select an existing row");}
            else textMap(args.get("row_match"),"row_match");
            if(Set.of("table_select","table_open").contains(action)){if(args.containsKey("cells"))throw new IllegalArgumentException("Row selection/activation does not take cells");}
            else {if(!(args.get("cells") instanceof Map<?,?> cells)||cells.isEmpty()||cells.size()>8||cells.entrySet().stream().anyMatch(e->!(e.getKey() instanceof String key)||key.isBlank()||key.length()>128||!(e.getValue() instanceof Boolean)&&(!(e.getValue() instanceof String text)||text.isEmpty()||text.length()>4096)))throw new IllegalArgumentException("cells requires 1..8 exact nonempty text or boolean values");}
        }
        if(args.keySet().stream().anyMatch(k->Set.of("element","value","navigation_link","steps","position","date").contains(k)))throw new IllegalArgumentException("Field does not apply to table action");
    }
    static void validateObservationPaths(Map<String,Object> args) {
        Object view = args.getOrDefault("view", "elements");
        if (!("elements".equals(view) || "values".equals(view) || "table".equals(view)) || args.containsKey("snapshot_id"))
            throw new IllegalArgumentException("element_paths requires a live view=elements, values or table");
        if (!(args.get("element_paths") instanceof List<?> paths) || paths.isEmpty() || paths.size() > 16)
            throw new IllegalArgumentException("element_paths requires 1..16 exact paths");
        var terminals = new HashSet<>();
        for (Object value : paths) {
            if (!(value instanceof List<?> path) || path.isEmpty() || path.size() > 10
                    || path.stream().anyMatch(part -> !(part instanceof String name) || name.isBlank() || name.length() > 128))
                throw new IllegalArgumentException("Each element path requires 1..10 exact names");
            if (!terminals.add(path.get(path.size() - 1)))
                throw new IllegalArgumentException("element_paths requires distinct terminal names");
        }
        if ("table".equals(view) && (paths.size() != 1 || !terminals.contains(args.get("table"))))
            throw new IllegalArgumentException("Table observation requires one exact path to the requested table");
        if (args.containsKey("fields") && (!(args.get("fields") instanceof List<?> fields) || !terminals.containsAll(fields)))
            throw new IllegalArgumentException("Each requested field requires an exact element path");
    }

    public static void validateAction(Map<String,Object> args){
        if(JSON.toJson(args).getBytes(StandardCharsets.UTF_8).length>128*1024)throw new IllegalArgumentException("Action exceeds 128 KiB");
        var allowed=new HashSet<>(Set.of("action","expected_window","expected_form","snapshot_id","element","value","navigation_link","expect","steps","wait_timeout_ms","operation_timeout_s","first_rpc_timeout_s","response_mode","position","date","ui_backend","return_form","capture"));allowed.addAll(TABLE_FIELDS);allowed.addAll(VIEWPORT_FIELDS);
        if(!allowed.containsAll(args.keySet()))throw new IllegalArgumentException("Unsupported direct action field");
        if(!(args.get("expected_window") instanceof String window)||window.length()>1024)throw new IllegalArgumentException("Exact expected_window is required");required(args,"snapshot_id");String action=required(args,"action");
        DirectClientTiming.validate(args);
        if(args.containsKey("response_mode")&&!Set.of("full","summary").contains(args.get("response_mode")))throw new IllegalArgumentException("response_mode must be full or summary");
        if(args.containsKey("expected_form")&&!(args.get("expected_form") instanceof String))throw new IllegalArgumentException("expected_form must be text");
        if (VIEWPORT_ACTIONS.contains(action)) {
            validateViewport(args, action);
            return;
        }
        if (args.keySet().stream().anyMatch(VIEWPORT_FIELDS::contains))
            throw new IllegalArgumentException("Viewport fields require a viewport action");
        if(action.equals("batch")){
            if(!Set.of("action","expected_window","expected_form","snapshot_id","steps","response_mode","operation_timeout_s","first_rpc_timeout_s").containsAll(args.keySet()))throw new IllegalArgumentException("Batch-level fields do not execute actions; use explicit steps");
            if(!(args.get("steps") instanceof List<?> steps)||steps.isEmpty()||steps.size()>16)throw new IllegalArgumentException("Batch requires 1..16 steps");
            for(Object item:steps){if(!(item instanceof Map<?,?> map))throw new IllegalArgumentException("Invalid batch step");var step=new LinkedHashMap<String,Object>();map.forEach((k,v)->step.put(String.valueOf(k),v));if(step.containsKey("operation_timeout_s")||step.containsKey("first_rpc_timeout_s")||step.containsKey("snapshot_id")||step.containsKey("response_mode")||step.containsKey("steps")||"batch".equals(step.get("action")))throw new IllegalArgumentException("Unsupported direct batch step");if(VIEWPORT_ACTIONS.contains(String.valueOf(step.get("action")))||Set.of("menu_open","menu_close","system_dialog_close","field_help_open","open_choice_form").contains(String.valueOf(step.get("action"))))throw new IllegalArgumentException("Native UI actions require standalone snapshots");step.put("snapshot_id",args.get("snapshot_id"));step.put("operation_timeout_s",DirectClientTiming.seconds(args));validateAction(step);}return;
        }
        if(action.equals("open_choice_form")){
            if(!OPEN_CHOICE_FORM_FIELDS.containsAll(args.keySet()))
                throw new IllegalArgumentException("Unexpected choice form argument");
            String source=required(args,"expected_form"),target=required(args,"target_form");
            if(source.equals(target)||source.length()>1024||target.length()>1024)
                throw new IllegalArgumentException("Distinct exact source and choice form names are required");
            required(args,"element");
            return;
        }
        if(action.equals("field_help_open")){
            if(!Set.of("action","expected_window","expected_form","snapshot_id","element","operation_timeout_s",
                    "first_rpc_timeout_s","response_mode").containsAll(args.keySet()))
                throw new IllegalArgumentException("Unexpected inline field help argument");
            required(args,"expected_form");required(args,"element");
            return;
        }
        boolean nativeUi=Set.of("menu_open","menu_close","system_dialog_close").contains(action);
        if(!nativeUi&&(args.containsKey("ui_backend")||args.containsKey("return_form")||args.containsKey("capture")))throw new IllegalArgumentException("Native UI fields require a native UI action");
        if(nativeUi){
            String backend=action.equals("menu_open")?"window_message_click":"window_message_close";
            if(!backend.equals(args.get("ui_backend")))throw new IllegalArgumentException("Explicit ui_backend="+backend+" required; no provider fallback");
            if(!Set.of("action","expected_window","expected_form","snapshot_id","ui_backend","return_form","capture","wait_timeout_ms","operation_timeout_s","response_mode").containsAll(args.keySet()))throw new IllegalArgumentException("Field does not apply to native UI action");
            if(args.containsKey("capture")&&(!action.equals("menu_open")||!(args.get("capture") instanceof Boolean)))throw new IllegalArgumentException("capture is a menu_open boolean");
            if(action.equals("system_dialog_close")){required(args,"return_form");if(args.containsKey("expected_form"))throw new IllegalArgumentException("System dialogs have no ManagedForm; use exact native dialog snapshot");}
            else{required(args,"expected_form");if(args.containsKey("return_form"))throw new IllegalArgumentException("return_form requires system_dialog_close");}
        }else if(TABLE_ACTIONS.contains(action))validateTable(args,action);
        else{
            if(!Set.of("open","close","input","command","wait","check","uncheck","tab","activate","choose_value","expand","collapse","increase","decrease","set_position","set_date","open_choices").contains(action))throw new IllegalArgumentException("Unsupported direct action");
            if(args.keySet().stream().anyMatch(TABLE_FIELDS::contains)||args.containsKey("steps")||args.containsKey("navigation_link")&&!action.equals("open")||args.containsKey("value")&&!Set.of("input","choose_value","set_position").contains(action)||args.containsKey("element")&&!Set.of("input","command","check","uncheck","tab","activate","choose_value","expand","collapse","increase","decrease","set_position","set_date","open_choices").contains(action))throw new IllegalArgumentException("Field does not apply to this direct action");
            if(action.equals("open")){String link=required(args,"navigation_link");if(!link.matches("e1cib/(list|app|data)/[^\\s\\x00-\\x1f]+")||link.length()>2048)throw new IllegalArgumentException("Use an in-base navigation link");}
            if(Set.of("input","command","check","uncheck","tab","activate","choose_value","expand","collapse","increase","decrease","set_position","set_date","open_choices").contains(action))required(args,"element");
            if(args.containsKey("position")&&!action.equals("set_position")||args.containsKey("date")&&!action.equals("set_date"))throw new IllegalArgumentException("Control parameter does not apply to this action");
            if(action.equals("choose_value")&&(!(args.get("value") instanceof String choice)||choice.isBlank()||choice.length()>4096))throw new IllegalArgumentException("Exact choice text is required");
            if(args.containsKey("value")&&(!(args.get("value") instanceof String text)||text.length()>4096))throw new IllegalArgumentException("Control value must be text up to 4096 characters");
            if(action.equals("set_position")&&(!(args.get("position") instanceof Number n)||n.doubleValue()!=n.intValue()||n.intValue()<0||n.intValue()>100))throw new IllegalArgumentException("position must be an integer percentage 0..100");
            if(action.equals("set_date")&&args.get("expect") instanceof Map<?,?> e&&e.get("fields") instanceof Map<?,?> fields&&fields.containsKey(args.get("element")))throw new IllegalArgumentException("Calendar verification needs a different bound scalar field");
            if(action.equals("set_date")){try{if(!(args.get("date") instanceof String date)||!date.matches("\\d{4}-\\d{2}-\\d{2}"))throw new IllegalArgumentException();java.time.LocalDate.parse(date);}catch(Exception invalid){throw new IllegalArgumentException("date must be a valid ISO date");}}
            if(action.equals("input")&&(!(args.get("value") instanceof String text)||text.length()>4096))throw new IllegalArgumentException("Input requires text up to 4096 characters");
        }
        if("wait".equals(action)&&args.get("expect") instanceof Map<?,?> e&&e.containsKey("window")&&!window.equals(e.get("window")))throw new IllegalArgumentException("Wait window conditions conflict");
        if(args.get("expect") instanceof Map<?,?> e&&e.containsKey("elements")){
            if(!(e.get("elements") instanceof Map<?,?> elements)||elements.isEmpty()||elements.size()>16)throw new IllegalArgumentException("expect.elements requires 1..16 exact names");
            for(var entry:elements.entrySet())if(!(entry.getKey() instanceof String name)||name.isBlank()||name.length()>128||!(entry.getValue() instanceof Map<?,?> states)||states.isEmpty()||!Set.of("visible","enabled","readonly").containsAll(states.keySet())||states.values().stream().anyMatch(v->!(v instanceof Boolean)))throw new IllegalArgumentException("Element conditions require exact boolean visible/enabled/readonly states");
        }
        if(args.containsKey("expect")){if(!(args.get("expect") instanceof Map<?,?> expected)||!Set.of("window","form","fields","elements").containsAll(expected.keySet())||expected.isEmpty())throw new IllegalArgumentException("Invalid expect");if(expected.containsKey("window")&&!(expected.get("window") instanceof String))throw new IllegalArgumentException("Expected window must be text");if(expected.containsKey("form")){if(!(expected.get("form") instanceof String target)||target.isBlank()||target.length()>1024)throw new IllegalArgumentException("Expected result form requires an exact name");if("wait".equals(action)&&args.containsKey("expected_form")&&!target.equals(args.get("expected_form")))throw new IllegalArgumentException("Wait form conditions conflict");if("table_open".equals(action)&&!target.equals(args.get("target_form")))throw new IllegalArgumentException("Table open form conditions conflict");}if(expected.containsKey("fields")){if(!(expected.get("fields") instanceof Map<?,?> fields)||fields.isEmpty()||fields.size()>16||fields.entrySet().stream().anyMatch(e->!(e.getKey() instanceof String)||!(e.getValue() instanceof String)))throw new IllegalArgumentException("Expected fields must be 1..16 exact text values");}}
    }
    static Map<String,Object> correlatedResult(Map<String,Object> full,Map<String,Object> request,String operation){var out=new LinkedHashMap<>(present(full,request,operation));out.put("operation_id",operation);return out;}
    static Map<String,Object> present(Map<String,Object> full,Map<String,Object> request,String operation){
        if(!"summary".equals(request.get("response_mode")))return full;
        var out=new LinkedHashMap<String,Object>();
        for(String key:List.of("success","state","outcome_unknown","action_dispatched","postcondition_verified","message","reason","recovery","help_text","element","stage","failed_step_index","wait","transport_state","execution_state","action_dispatch_state","retry_safe","diagnostics","mutation_blocked","payload_truncated","execution_success","original_state","dialog_available","next_call","scope","scope_note","ui_backend","native_capture","native_dialog_close","viewport","choice_reconcile_available","target_form","window_verified"))if(full.containsKey(key))out.put(key,full.get(key));
        out.put("operation_id",operation);out.put("details_tool","edt_test_client");out.put("details_action","result");
        Object results=full.get("results");var steps=new ArrayList<Map<String,Object>>();
        List<?> entries="batch".equals(request.get("action"))?(results instanceof List<?> list?list:List.of()):List.of(full);
        for(Object entry:entries)if(entry instanceof Map<?,?> step){var summary=new LinkedHashMap<String,Object>();for(String key:List.of("step_index","action","success","state","reason","action_dispatched","postcondition_verified","snapshot_id","wait"))if(step.containsKey(key))summary.put(key,step.get(key));if(!"batch".equals(request.get("action"))){summary.putIfAbsent("step_index",0);summary.putIfAbsent("action",request.get("action"));}steps.add(summary);}
        out.put("steps",steps);out.put("finished_steps",steps.size());out.put("passed_steps",steps.stream().filter(s->Boolean.TRUE.equals(s.get("success"))).count());out.put("verified_steps",steps.stream().filter(s->Boolean.TRUE.equals(s.get("postcondition_verified"))).count());if(request.get("steps") instanceof List<?> requested)out.put("total_steps",requested.size());else out.put("total_steps",1);
        if(out.get("failed_step_index")==null)for(var step:steps)if(!Boolean.TRUE.equals(step.get("success"))){out.put("failed_step_index",step.get("step_index"));break;}
        if(Boolean.TRUE.equals(full.get("payload_truncated")))for(String count:List.of("finished_steps","passed_steps","verified_steps"))if(full.containsKey(count))out.put(count,full.get(count));
        if(full.get("native_ui") instanceof Map<?,?> nativeUi){var brief=new LinkedHashMap<String,Object>();for(String key:List.of("view","backend","header_menu_open","header_menu_proven","provider_scope_complete","scope","reference_sha256","potential_actions","opening_operation_id","dialog_kind","return_form"))if(nativeUi.containsKey(key))brief.put(key,nativeUi.get(key));out.put("native_ui",brief);}
        if(full.containsKey("window"))out.put("window",full.get("window"));
        if(full.containsKey("snapshot_id"))out.put("snapshot_id",full.get("snapshot_id"));return out;
    }
    public Optional<Map<String,Object>> scenarioResultByKey(String id,String runId,String key)throws Exception {
        synchronized(lock(id)){
            var state=load(id);
            if(Boolean.TRUE.equals(state.get("cleaned")) || !Objects.equals(state.get("dt_scenario_run_id"),runId))
                throw new IllegalStateException("Scenario client history is unavailable");
            var journal=journal(id);
            var operation=DirectClientJournal.hash(key);
            if(journal.resultByKey(key).isEmpty())return Optional.empty();
            return Optional.of(currentResult(journal,operation));
        }
    }
    public Map<String,Object> result(String id,String operation)throws Exception {
        synchronized(lock(id)){
            if(Boolean.TRUE.equals(load(id).get("cleaned")))throw new IllegalStateException("Cleanup removed operation details");
            return currentResult(journal(id),operation);
        }
    }
    private static Map<String,Object> currentResult(DirectClientJournal journal,String operation)throws Exception {
        var record=journal.read(operation);
        var job=activeJob(record);
        if(job!=null)return Map.of("operation_id",operation,"job_id",job,"state","pending","terminal",false,"next_tool","edt_operation_status");
        return journal.result(operation);
    }
    private static String activeJob(Map<String,Object> record){
        if(record.get("result") instanceof Map<?,?> || !(record.get("job_id") instanceof String job))return null;
        var status=BackgroundJobRegistry.getInstance().getStatus(job);
        return status.isPresent() && Set.of(BackgroundJobRegistry.JobState.PENDING,
                BackgroundJobRegistry.JobState.RUNNING).contains(status.get().getState())?job:null;
    }
    public Map<String,Object> stop(String id)throws Exception {
        return StartupConsentService.exclusiveWindow(dir(id),()->{synchronized(lock(id)){
        var state=load(id);if(Boolean.TRUE.equals(state.get("cleaned")))return status(id);
        var context=StartupConsentService.processContext(state.get("pid"),state.get("process_started_at"));
        StartupConsentService.stopOwnedHelper(dir(id));if(!"stopped".equals(state.get("state")))state.put("state","stopping");save(id,state);
        try{
            var pipe=PIPES.remove(id);if(pipe!=null)pipe.close();RuntimeProcessLifecycle.global().forget(dir(id)+"/worker");
            // An in-memory child is the exact Process returned by launch. Recovered records still
            // require fresh PID, start time, executable, arguments, target and port evidence.
            if(!RuntimeProcessLifecycle.global().closeOwned(dir(id)+"/client") && state.containsKey("pid")){
                var handle=ProcessHandle.of(((Number)state.get("pid")).longValue());
                if(handle.isPresent()&&OwnedProcessIdentity.original(handle.get(),java.time.Instant.parse(state.get("process_started_at").toString()))){
                    var owned=verifyProcess(state);owned.destroy();try{owned.onExit().get(4,TimeUnit.SECONDS);}catch(TimeoutException timeout){if(OwnedProcessIdentity.original(owned,java.time.Instant.parse(state.get("process_started_at").toString())))owned.destroyForcibly();owned.onExit().get(4,TimeUnit.SECONDS);}
                }
            }
        }finally{StartupConsentService.restoreOwnedVisibility(dir(id),context);}
        state.remove("pid");state.remove("process_started_at");state.put("state","stopped");save(id,state);return status(id);
        }});
    }
    public Map<String,Object> screenshot(String id,String windowId,String fingerprint)throws Exception {
        var state=load(id);
        if (!"running".equals(state.get("state"))) {
            return Map.of("success",false,"reason","testclient_not_running","client_id",id);
        }
        verifyTarget(state);
        var process=verifyProcess(state);
        String started=String.valueOf(state.get("process_started_at"));
        ProcessWindowCapture.BeforePublication verifyClient=()->{
            var live=load(id);
            verifyTarget(live);
            if (!"running".equals(live.get("state")) || verifyProcess(live).pid()!=process.pid()
                    || !started.equals(live.get("process_started_at"))) {
                throw new IllegalStateException("TestClient changed during window observation");
            }
        };
        long captureStarted=System.nanoTime();
        var result=ProcessWindowCapture.testClient(windowId==null?"list":"snapshot",
                process.pid(),started,windowId,false,fingerprint,verifyClient);
        if(windowId==null) verifyClient.verify();
        else if(Boolean.TRUE.equals(result.get("success")))noteObservation(id,"last_screenshot",captureStarted,Instant.now());
        var response=new LinkedHashMap<>(result);
        response.put("client_id",id);
        response.put("observation_only",true);
        return response;
    }

    public Map<String,Object> cleanup(String id)throws Exception {
        return StartupConsentService.exclusiveWindow(dir(id),()->{synchronized(lock(id)){
        var state=load(id);if(Boolean.TRUE.equals(state.get("cleaned")))return status(id);
        var journal=journal(id);
        var barrier=journal.blockingOperation();
        if(journal.anyOperation(record->activeJob(record)!=null))
            throw new IllegalStateException("Wait for active TestClient operations before cleanup");
        if(barrier.isPresent() && !"stopped".equals(state.get("state")))
            throw new IllegalStateException("Inspect the original TestClient operation before cleanup: "+barrier.get());
        stop(id);state=load(id);Path folder=dir(id);List<Path> paths;try(var files=Files.walk(folder)){paths=files.limit(300).toList();}if(paths.size()>=300)throw new IllegalStateException("Unexpected client storage; preserve for review");
        for(Path file:paths){
            if(Files.isSymbolicLink(file)||!file.toRealPath().startsWith(folder.toRealPath()))throw new IllegalStateException("Client storage changed; preserve for review");
            if(!Files.isRegularFile(file))continue;String relative=folder.relativize(file).toString().replace('\\','/');
            if(relative.startsWith("worker/")){
                String name=relative.substring(7);if(Files.size(file)>1024*1024)throw new IllegalStateException("Owned worker size changed");if(!(state.get("worker_files_sha256") instanceof Map<?,?> hashes)||!Objects.equals(hashes.get(name),HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)))))throw new IllegalStateException("Owned worker changed; preserve for review: "+name);
            }else if(!Set.of("client.json","client.tmp","worker.log","client.log","process.log","startup-question.json","startup-question.json.tmp").contains(relative)&&!relative.matches("startup-answers/[a-f0-9]{64}\\.(json|json\\.tmp)")&&!relative.matches("operations/[a-f0-9]{64}\\.(json|tmp|uilog\\.xml)"))throw new IllegalStateException("Unknown owned-client file; preserve for review");
        }
        // On Windows the inherited log handle can outlive the parent process.
        // Wait before removing any of the operation journal or worker evidence.
        Path log=folder.resolve("process.log");
        if(paths.contains(log))deleteOwned(log);
        for(Path file:paths.stream().filter(path->!path.equals(log)).sorted(Comparator.reverseOrder()).toList())if(!file.equals(folder)&&!file.equals(folder.resolve("client.json")))deleteOwned(file);
        if(state.containsKey("consent_lease"))RuntimeConsentPolicy.workspace().releaseMcpLease(TaskSessionService.object(state.get("consent_lease")));
        var tombstone=new LinkedHashMap<String,Object>();for(String key:List.of("client_id","project","base_uuid"))tombstone.put(key,state.get(key));if(state.containsKey("dt_scenario_run_id"))tombstone.put("dt_scenario_run_id",state.get("dt_scenario_run_id"));tombstone.put("state","cleaned");tombstone.put("cleaned",true);save(id,tombstone);JOURNALS.remove(id);DirectClientStorage.archive(root,folder);return status(id);}});
    }
    static void deleteOwned(Path file)throws Exception{
        int retries="process.log".equals(file.getFileName().toString())?100:20;
        for(int attempt=0;;attempt++)try{Files.deleteIfExists(file);return;}catch(java.nio.file.FileSystemException locked){if(attempt>=retries)throw locked;Thread.sleep(100);}
    }
    static boolean pythonEnvironmentInUse(String environmentId){
        try{var service=new DirectTestClientService();{
            for(Path path:DirectClientStorage.pending(service.root)){
                var state=loadState(path);if(!environmentId.equals(state.get("environment_id")))continue;
                if(!Set.of("stopped","cleaned").contains(state.get("state")))return true;
                if(state.get("worker_pid") instanceof Number pid){var process=ProcessHandle.of(pid.longValue());if(process.isPresent()&&process.get().isAlive()&&process.get().info().startInstant().map(Instant::toString).orElse("").equals(state.get("worker_started_at")))return true;}
            }
        }return false;}catch(Exception unavailable){return true;}
    }
    public static void shutdown(){
        for(var pipe:PIPES.values())pipe.close();PIPES.clear();
        try{var service=new DirectTestClientService();{for(Path path:DirectClientStorage.active(service.root))try{service.stop(path.getFileName().toString());}catch(Exception preserved){/* Keep ownership evidence; never terminate a different process. */}}}catch(Exception preserved){}
    }
    private static final class Pipe implements AutoCloseable {
        final Process process;final ExecutorService reader;final InputStream input;volatile boolean closed,needsObservation;
        Pipe(Path python,Path script,Path directory,Path runtimeTemp)throws Exception {
            var builder=new ProcessBuilder(python.toString(),"-I","-B","-u",script.toString());builder.directory(directory.toFile());builder.environment().clear();builder.environment().putAll(RunnerEnvironment.isolated(System.getenv()));if(runtimeTemp!=null){builder.environment().put("TEMP",runtimeTemp.toString());builder.environment().put("TMP",runtimeTemp.toString());}builder.redirectError(directory.resolve("worker.log").toFile());process=builder.start();input=process.getInputStream();reader=Executors.newSingleThreadExecutor(r->{Thread t=new Thread(r,"bridge-test-client-pipe");t.setDaemon(true);return t;});
        }
        synchronized Map<String,Object> call(Map<String,Object> request)throws Exception {
            long started=System.nanoTime();boolean attempted=false;
            if(closed||!process.isAlive())throw new DirectClientTransport.WorkerFailure(false,Map.of("failure_kind","worker_unavailable_before_request","pipe_request_state","not_sent","worker_pid",process.pid(),"worker_alive",process.isAlive()),null);
            if(needsObservation&&!"observe".equals(request.get("operation")))
                throw new DirectClientTransport.WorkerFailure(false,Map.of("failure_kind","observe_original_client_first","pipe_request_state","not_sent"),null);
            byte[] bytes=JSON.toJson(request).getBytes(StandardCharsets.UTF_8);if(bytes.length>128*1024)throw new IllegalArgumentException("Direct request exceeds limit");
            try{
                attempted=true;process.getOutputStream().write(bytes);process.getOutputStream().write('\n');process.getOutputStream().flush();
                Future<String> reply=reader.submit(()->{var out=new ByteArrayOutputStream();for(int n;(n=input.read())!=-1;){if(n=='\n')return out.toString(StandardCharsets.UTF_8);if(out.size()>=256*1024)throw new IOException("Direct reply exceeds limit");out.write(n);}throw new EOFException("Direct worker closed");});
                @SuppressWarnings("unchecked") Map<String,Object> value=JSON.fromJson(reply.get(DirectClientTiming.replySeconds(request),TimeUnit.SECONDS),LinkedHashMap.class);if(value==null)throw new IOException("Invalid worker result");needsObservation=DirectClientTransport.canReconnect(value);if(DirectClientTransport.shouldClose(value))close();return value;
            }catch(Exception unavailable){var diagnostics=Map.<String,Object>of("failure_kind",unavailable instanceof TimeoutException?"worker_reply_timeout":"worker_io_failure","error_type",unavailable.getClass().getSimpleName(),"pipe_request_state",attempted?"delivery_not_proven":"not_sent","worker_pid",process.pid(),"worker_alive",process.isAlive(),"elapsed_ms",TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-started),"reply_timeout_s",DirectClientTiming.replySeconds(request));close();throw new DirectClientTransport.WorkerFailure(attempted,diagnostics,unavailable);}
        }

        boolean available(){return !closed&&process.isAlive();}
        public void close(){closed=true;process.destroy();try{input.close();process.getOutputStream().close();if(!process.waitFor(3,TimeUnit.SECONDS)){process.destroyForcibly();process.waitFor(3,TimeUnit.SECONDS);}}catch(InterruptedException interrupted){Thread.currentThread().interrupt();}catch(IOException ignored){}reader.shutdownNow();}
    }
}
