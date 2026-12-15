// SPDX-License-Identifier: AGPL-3.0-only
package com.codepilot1c.core.edt.development;
import org.junit.*;import org.junit.rules.TemporaryFolder;import static org.junit.Assert.*;
import java.nio.file.*;import java.util.*;import java.util.concurrent.*;import java.util.function.Consumer;
import com.codepilot1c.core.mcp.host.McpRuntimeRouting;
public class RuntimePreparationServiceTest {
 @org.junit.Test public void licenseFormDoesNotMeanApplicationIsReady() {
  var request=Map.<String,Object>of("base_uuid","test-base");
  var client=new java.util.LinkedHashMap<String,Object>(Map.of("base_uuid","test-base","client_id","test-client",
    "connected",true,"live_client_binding_verified",true,"ui_ready",true,"state","running","consent_valid",true));
  client.put("startup_diagnostics",Map.of("window",Map.of("form_name",
    "Обработка.ЛегальностьПолученияОбновлений.Форма.ПроверкаЛегальностиПолученияОбновления")));
  var blocked=RuntimePreparationBackend.testClientReadiness(request,client);
  assertEquals(true,blocked.get("connected"));
  assertEquals(false,blocked.get("ready"));
  assertEquals("awaiting_application_startup",blocked.get("state"));
  client.put("startup_diagnostics",Map.of("window",Map.of("form_name","Catalog.Items.Form.List")));
  assertEquals(true,RuntimePreparationBackend.testClientReadiness(request,client).get("ready"));
  client.put("base_uuid","other-base");
  assertEquals(false,RuntimePreparationBackend.testClientReadiness(request,client).get("ready"));
 }

 @Rule public TemporaryFolder tmp=new TemporaryFolder();
 static final String UUID="11111111-1111-4111-8111-111111111111";
 class Fake implements RuntimePreparationService.Backend {
  int starts,envs,hosts,hostStarts;boolean refreshReady;int refreshes;boolean sync=true,connected=true,failAfterReserve,borrowed,changeDuringPython,nativeConnected;String branch="one",base=UUID;CountDownLatch entered=new CountDownLatch(1),gate=new CountDownLatch(0);List<String> cleaned=new ArrayList<>();boolean failCleanup;
  public Map<String,Object> binding(String p){return Map.of("project",p,"base_uuid",base,"target_identity_sha256","1".repeat(64),"configuration_synchronized",sync,"context",branch);}
  public Map<String,Object> refreshBinding(String p){refreshes++;if(refreshReady)sync=true;return binding(p);}
  public Map<String,Object> route(Map<String,Object>a){return McpRuntimeRouting.choose(a,true);}
  public Map<String,Object> environment(){return borrowed?Map.of("ready",true,"environment_id","env"):Map.of("ready",false,"state","needs_setup");}
  public Map<String,Object> prepareEnvironment(Consumer<String> r){envs++;r.accept("env");if(changeDuringPython)branch="two";return Map.of("ready",true,"environment_id","env","created",true);}
  public Map<String,Object> startClient(Map<String,Object> p,String e,Consumer<String> r)throws Exception{starts++;r.accept("client");entered.countDown();gate.await(10,TimeUnit.SECONDS);if(failAfterReserve)throw new IllegalStateException("partial start");return Map.of("client_id","client");}
  public Map<String,Object> prepareHost(Map<String,Object>a,Consumer<String> r){assertEquals("external",a.get("mode"));hosts++;r.accept("host");return Map.of("host_id","host");}
  public void startHost(String h){hostStarts++;}
  public Map<String,Object> ready(String engine,Map<String,Object>a,List<Map<String,Object>>r){return engine.equals("native")?Map.of("ready",nativeConnected,"host_id","host","state","starting"):engine.equals("vanessa")?Map.of("ready",false,"reason","runner_profile_missing"):Map.of("ready",connected,"client_id","client");}
  public Map<String,Object> cleanup(String k,String id){if(failCleanup)throw new IllegalStateException("changed resource");cleaned.add(k);return Map.of("cleaned",true);}
 }
 Fake backend;RuntimePreparationService service;Path root;
 @Before public void init()throws Exception{backend=new Fake();root=tmp.newFolder().toPath();service=new RuntimePreparationService(root,backend);}
 Map<String,Object> args(){return new LinkedHashMap<>(Map.of("project","P","base_uuid",UUID,"idempotency_key","one","intent","ui"));}
 Map<String,Object> await(String id)throws Exception{for(int i=0;i<300;i++){var s=service.status(id);if(Boolean.TRUE.equals(s.get("terminal")))return s;Thread.sleep(10);}throw new AssertionError("Preparation did not finish");}
 Map<String,Object> prepare(Map<String,Object>a)throws Exception{return await((String)service.prepare(a).get("preparation_id"));}
 @Test public void rejectedQueueDoesNotRecordAnUnknownDispatch()throws Exception {
  var jobs=com.codepilot1c.core.tools.workspace.BackgroundJobRegistry.createForTest();
  jobs.shutdown();
  service=new RuntimePreparationService(root,backend,jobs);
  var result=service.prepare(args());
  assertEquals("blocked",result.get("state"));
  assertEquals("preparation_not_dispatched",result.get("reason"));
  assertEquals(false,TaskSessionService.object(result.get("failure")).get("outcome_unknown"));
  assertTrue(result.containsKey("cleanup_call"));
  var compact=WorkflowReplies.preparation(result);
  assertEquals(RuntimeConsentPolicy.call("prepare",Map.of("action","resume","preparation_id",result.get("preparation_id"))),
      compact.get("next_call"));
  assertEquals(result.get("cleanup_call"),compact.get("cleanup_call"));
  assertEquals(false,TaskSessionService.object(compact.get("failure")).get("action_dispatched"));
  assertEquals(0,backend.starts);
  String id=(String)result.get("preparation_id");
  var preview=service.cleanupPreview(id);
  assertEquals("cleaned",service.cleanup(id,(String)preview.get("plan_sha256")).get("state"));
  assertTrue(backend.cleaned.isEmpty());
 }

 @Test public void strandedReservationWithoutJobOrResourcesCanResumeAfterInspection()throws Exception {
  String id="prep-"+"b".repeat(64);
  var doc=Map.of("preparation_id",id,"state","reserved","request",args(),"resources",List.of());
  Files.writeString(root.resolve(id+".json"),new com.google.gson.Gson().toJson(doc));
  var report=service.status(id);
  assertEquals("preparation_not_dispatched",report.get("reason"));
  assertEquals(RuntimePreparationService.prepareOperations(args()),
      service.operations(Map.of("action","resume","preparation_id",id)));
  assertEquals(0,backend.starts);
  service.resume(id);
  assertEquals("ready",await(id).get("state"));
  assertEquals(1,backend.starts);
 }

 @Test public void borrowedPythonDoesNotMakeRejectedClientStartUnknown()throws Exception {
  backend=new Fake(){public Map<String,Object> startClient(Map<String,Object>a,String e,Consumer<String> reserved)throws Exception {
   if("one".equals(a.get("idempotency_key")))throw new IllegalStateException("Before reservation");
   return super.startClient(a,e,reserved);
  }};
  backend.borrowed=true;
  service=new RuntimePreparationService(root,backend);
  var r=prepare(args());
  assertEquals("blocked",r.get("state"));
  assertEquals("testclient_launch_not_dispatched",r.get("reason"));
  assertEquals(false,TaskSessionService.object(r.get("failure")).get("client_started"));
  assertEquals(1,((List<?>)r.get("resources")).size());
  var retry=args();retry.put("idempotency_key","two");
  assertEquals("ready",prepare(retry).get("state"));
  assertEquals(1,backend.starts);
  assertEquals(0,backend.envs);
 }
 @Test public void typedClientPreflightFailureSurvivesUnifiedPreparation()throws Exception {
  var failure=DirectTestClientService.startBlock("P",UUID,Map.of("uuid",UUID,"equality","NOT_EQUAL"));
  backend=new Fake(){public Map<String,Object> startClient(Map<String,Object>a,String e,Consumer<String> reserved){
   throw new DirectTestClientService.PreflightBlocked(failure);
  }};
  backend.borrowed=true;
  service=new RuntimePreparationService(root,backend);
  var r=prepare(args());
  assertEquals("needs_update",r.get("state"));
  assertEquals(false,TaskSessionService.object(r.get("failure")).get("client_started"));
  assertEquals(failure.get("next_call"),r.get("next_call"));
 }
 @Test public void clientCapacityRefusalKeepsStructuredRecoveryAndIsNotUnknown()throws Exception {
  Path occupied=tmp.newFolder().toPath();for(int i=0;i<4;i++)Files.createDirectory(occupied.resolve(String.format("%032x",i)));
  backend=new Fake(){public Map<String,Object> startClient(Map<String,Object>a,String e,Consumer<String> reserved)throws Exception {try(var slot=DirectClientStartReservation.reserve(occupied)){throw new AssertionError("Capacity must reject");}}};service=new RuntimePreparationService(root,backend);
  var r=prepare(args());assertEquals("blocked",r.get("state"));assertEquals("direct_client_cleanup_required",r.get("reason"));var failure=(Map<?,?>)r.get("failure");assertEquals(false,failure.get("outcome_unknown"));assertEquals(false,failure.get("consent_consumed"));assertEquals(4,((List<?>)failure.get("blocking_clients")).size());assertTrue(((List<?>)r.get("resources")).stream().noneMatch(o->"testclient".equals(((Map<?,?>)o).get("kind"))));
 }
 @Test public void rejectedFieldDoesNotClaimKeyOrLaunchAndSameKeyCanBeCorrected()throws Exception{var a=args();a.put("timeout_ms",1000);var error=assertThrows(RuntimePreparationContract.RejectedField.class,()->service.prepare(a));assertEquals("timeout_ms",error.diagnostic().get("rejected_field").getAsString());assertEquals(0,backend.starts);assertEquals(0,backend.envs);try(var paths=Files.list(root)){assertEquals(0,paths.count());}a.remove("timeout_ms");assertEquals(true,prepare(a).get("ready"));assertEquals(1,backend.starts);}
 @Test public void rejectedResumeQueueRetainsPauseWithoutLeakingActivityOrLaunching()throws Exception{
  var allowed=new java.util.concurrent.atomic.AtomicBoolean();backend=new Fake(){public Map<String,Object> startClient(Map<String,Object> p,String e,Consumer<String> r)throws Exception{if(!allowed.get())throw new RuntimeConsentPolicy.Required(Map.of("decision",Map.of("options",List.of())));return super.startClient(p,e,r);}};
  var jobs=com.codepilot1c.core.tools.workspace.BackgroundJobRegistry.createForTest();try{service=new RuntimePreparationService(root,backend,jobs);var paused=prepare(args());String id=(String)paused.get("preparation_id");jobs.shutdown();allowed.set(true);var rejected=service.resume(id);assertEquals("preparation_not_dispatched",TaskSessionService.object(rejected.get("attempt_failure")).get("reason"));assertEquals("awaiting_consent",service.status(id).get("state"));assertEquals(0,backend.starts);service=new RuntimePreparationService(root,backend);service.resume(id);assertEquals(true,service.waitFor(id,2000).get("ready"));assertEquals(1,backend.starts);}finally{jobs.shutdown();}
 }
 @Test public void oneCallPreparesPythonAndOwnClient()throws Exception{var r=prepare(args());assertEquals("ready",r.get("state"));assertEquals(true,r.get("ready"));assertEquals(1,backend.envs);assertEquals(1,backend.starts);assertEquals(false,r.get("configuration_updated"));assertEquals(2,((List<?>)r.get("resources")).size());}
 @Test public void confirmedCleanedNativeReceiptDoesNotBlockTheNewBinding()throws Exception{
  var priorHostCleaned=new java.util.concurrent.atomic.AtomicBoolean();
  backend=new Fake(){public boolean runtimeCleaned(String kind,String id){return "host".equals(kind)&&priorHostCleaned.get();}};
  backend.nativeConnected=true;
  service=new RuntimePreparationService(root,backend);
  var priorArgs=args();priorArgs.put("intent","query");priorArgs.put("idempotency_key","old-host");priorArgs.put("native_path","C:/native.zip");priorArgs.put("expected_native_sha256","a".repeat(64));
  var prior=prepare(priorArgs);
  assertEquals(true,prior.get("ready"));
  backend.base="22222222-2222-4222-8222-222222222222";
  var next=args();next.put("base_uuid",backend.base);
  assertThrows(IllegalStateException.class,()->service.prepare(next));
  assertEquals(0,backend.starts);
  priorHostCleaned.set(true);
  assertEquals(true,prepare(next).get("ready"));
  assertEquals(1,backend.starts);
  assertEquals("cleaned",service.status((String)prior.get("preparation_id")).get("state"));
 }
 @Test public void repeatSameKeyDoesNotReinstallOrLaunch()throws Exception{var first=prepare(args());var second=new RuntimePreparationService(root,backend).prepare(args());assertEquals(first.get("preparation_id"),second.get("preparation_id"));assertEquals(true,second.get("ready"));assertEquals(1,backend.starts);assertEquals(1,backend.envs);}
 @Test public void changedArgumentsCannotReuseKey()throws Exception{prepare(args());var a=args();a.put("intent","query");try{service.prepare(a);fail();}catch(IllegalStateException expected){}assertEquals(1,backend.starts);}
 @Test public void explicitUuidAndEqualAreCheckedBeforeAnySetup()throws Exception{backend.base="another";assertEquals("blocked",prepare(args()).get("state"));assertEquals(0,backend.envs);var a=args();a.put("idempotency_key","two");backend.base=UUID;backend.sync=false;assertEquals("needs_update",prepare(a).get("state"));assertEquals(0,backend.starts);}
 @Test public void changedContextBetweenSetupAndLaunchBlocksLaunch()throws Exception{backend.changeDuringPython=true;var r=prepare(args());assertEquals("blocked",r.get("state"));assertEquals("testclient_launch_not_dispatched",r.get("reason"));assertEquals(0,backend.starts);assertEquals(1,((List<?>)r.get("resources")).size());}
 @Test public void unknownPreviousOperationDoesNotEvenProbeBinding()throws Exception{var a=args();a.put("previous_state","outcome_unknown");assertEquals("blocked",prepare(a).get("state"));assertEquals(0,backend.envs);assertEquals(0,backend.starts);}
 @Test public void statusRecoversTheExistingReadyClientWithoutLaunchingAnother()throws Exception {
  backend.connected=false;
  backend.failAfterReserve=true;
  var failed=prepare(args());
  assertEquals("outcome_unknown",failed.get("state"));
  backend.connected=true;
  var recovered=service.status((String)failed.get("preparation_id"));
  assertEquals("ready",recovered.get("state"));
  assertEquals(true,recovered.get("reconciled"));
  assertEquals("client",TaskSessionService.object(recovered.get("runtime")).get("client_id"));
  assertEquals(1,backend.starts);
 }

 @Test public void partialStartKeepsIdAndNeverRepeats()throws Exception{backend.connected=false;backend.failAfterReserve=true;var r=prepare(args());assertEquals("outcome_unknown",r.get("state"));assertEquals(2,((List<?>)r.get("resources")).size());backend.failAfterReserve=false;assertEquals("outcome_unknown",service.prepare(args()).get("state"));assertEquals(1,backend.starts);}
 @Test public void nativeNeedsPackageWithoutCreatingHost()throws Exception{var a=args();a.put("intent","query");assertEquals("needs_native_package",prepare(a).get("state"));assertEquals(0,backend.hosts);assertEquals(0,backend.envs);}
 @Test public void nativeStartOnceAndStatusOnlyObservesPendingTrust()throws Exception{var a=args();a.put("intent","query");a.put("native_path","C:/native.zip");a.put("expected_native_sha256","a".repeat(64));String id=(String)service.prepare(a).get("preparation_id");for(int i=0;i<200&&backend.hostStarts==0;i++)Thread.sleep(10);Map<String,Object> r=null;for(int i=0;i<200;i++){r=service.status(id);if("awaiting_runtime".equals(r.get("state")))break;Thread.sleep(10);}assertEquals("awaiting_runtime",r.get("state"));assertEquals(false,r.get("ready"));backend.nativeConnected=true;assertEquals(true,service.status(id).get("ready"));service.prepare(a);assertEquals(1,backend.hostStarts);}
 @Test public void readinessIsNotHistoricalReceipt()throws Exception{var r=prepare(args());backend.connected=false;assertEquals(false,service.status((String)r.get("preparation_id")).get("ready"));backend.branch="new";assertEquals("blocked",service.status((String)r.get("preparation_id")).get("state"));assertEquals(1,backend.starts);}
 @Test public void cleanupResponseDoesNotReuseRunningRuntimeSnapshot()throws Exception{
  backend=new Fake(){public Map<String,Object> ready(String engine,Map<String,Object>a,List<Map<String,Object>>r){return Map.of("ready",true,"state","running","connected",true,"channel",Map.of("connected",true),"client_id","client");}};service=new RuntimePreparationService(root,backend);String id=(String)prepare(args()).get("preparation_id");var plan=service.cleanupPreview(id);var cleaned=service.cleanup(id,(String)plan.get("plan_sha256"));var runtime=TaskSessionService.object(cleaned.get("runtime"));assertEquals("cleaned",runtime.get("state"));assertEquals(false,runtime.get("ready"));assertEquals(false,runtime.get("connected"));assertFalse(runtime.containsKey("channel"));assertEquals(true,cleaned.get("runtime_before_cleanup_historical"));assertEquals(runtime,service.status(id).get("runtime"));
 }
 @Test public void partialCleanupMakesNoClaimThatTheRuntimeDisconnected()throws Exception{String id=(String)prepare(args()).get("preparation_id");backend.failCleanup=true;var plan=service.cleanupPreview(id);var partial=service.cleanup(id,(String)plan.get("plan_sha256"));var runtime=TaskSessionService.object(partial.get("runtime"));assertEquals("cleanup_incomplete",runtime.get("state"));assertEquals(false,runtime.get("ready"));assertFalse(runtime.containsKey("connected"));}
 @Test public void cleanupPreservesBorrowedEnvironmentAndUsesPreview()throws Exception{backend.borrowed=true;var r=prepare(args());String id=(String)r.get("preparation_id");try{service.cleanup(id,"bad");fail();}catch(IllegalStateException expected){}assertTrue(backend.cleaned.isEmpty());var p=service.cleanupPreview(id);assertEquals("cleaned",service.cleanup(id,(String)p.get("plan_sha256")).get("state"));assertEquals(List.of("testclient"),backend.cleaned);}
 @Test public void cleanupOwnedClientBeforePythonAndPreservePartial()throws Exception{var r=prepare(args());String id=(String)r.get("preparation_id");backend.failCleanup=true;var p=service.cleanupPreview(id);assertEquals("cleanup_incomplete",service.cleanup(id,(String)p.get("plan_sha256")).get("state"));backend.failCleanup=false;p=service.cleanupPreview(id);assertEquals("cleaned",service.cleanup(id,(String)p.get("plan_sha256")).get("state"));assertEquals(List.of("testclient","python_environment"),backend.cleaned);}
 @Test public void concurrentRepeatedPrepareCannotDuplicateClient()throws Exception {
  backend.gate=new CountDownLatch(1);
  String id=(String)service.prepare(args()).get("preparation_id");
  try {
   assertTrue("Test client startup did not start",backend.entered.await(15,TimeUnit.SECONDS));
   assertEquals("preparing",service.prepare(args()).get("state"));
   assertThrows(IllegalStateException.class,()->service.cleanupPreview(id));
  } finally {
   backend.gate.countDown();
  }
  await(id);
  assertEquals(1,backend.starts);
 }
 @Test public void restartWithClaimedJournalNeverCallsBackendAgain()throws Exception{String id="prep-"+"a".repeat(64);var doc=Map.of("preparation_id",id,"state","reserved","request",args(),"resources",List.of(Map.of("kind","testclient","id","reserved","created",true,"cleanup_state","pending")));Files.writeString(root.resolve(id+".json"),new com.google.gson.Gson().toJson(doc));var r=service.status(id);assertEquals("outcome_unknown",r.get("state"));assertEquals(0,backend.starts);}
 @Test public void missingVanessaProfileIsExplicitNotFallbackLaunch()throws Exception{var a=args();a.put("intent","scenario");var r=prepare(a);assertEquals("needs_runner_setup",r.get("state"));assertEquals(0,backend.starts);assertEquals(0,backend.envs);}
 @Test public void requestCannotAskForDatabaseUpdateOrMetadataHost()throws Exception{var a=args();a.put("mode","metadata");try{service.prepare(a);fail();}catch(IllegalArgumentException expected){}assertEquals(0,backend.hosts);}
 @Test public void unknownStartCannotBeBypassedWithNewKeyOrEngine()throws Exception{backend.connected=false;backend.failAfterReserve=true;prepare(args());var a=args();a.put("idempotency_key","replacement");a.put("intent","query");try{service.prepare(a);fail();}catch(IllegalStateException expected){assertTrue(expected.getMessage().contains("original preparation"));}assertEquals(1,backend.starts);assertEquals(0,backend.hosts);}
 @Test public void readyClientCannotBeDuplicatedWithAnotherKey()throws Exception{prepare(args());var a=args();a.put("idempotency_key","replacement");try{service.prepare(a);fail();}catch(IllegalStateException expected){}assertEquals(1,backend.starts);}
 @Test public void nativeHelperCanBePlannedAlongsideVerifiedUiClient()throws Exception{prepare(args());var a=args();a.put("idempotency_key","helper");a.put("intent","query");assertEquals("needs_native_package",prepare(a).get("state"));assertEquals(1,backend.starts);}
 @Test public void disconnectedUiCannotAuthorizeAnotherEngine()throws Exception{prepare(args());backend.connected=false;var a=args();a.put("intent","query");a.put("idempotency_key","helper-after-loss");a.put("native_path","C:/native.zip");a.put("expected_native_sha256","a".repeat(64));try{service.prepare(a);fail();}catch(IllegalStateException expected){assertTrue(expected.getMessage().contains("original preparation"));}assertEquals(0,backend.hosts);assertEquals(1,backend.starts);}
 @Test public void nativeFirstBecomesDurablyReadyAndAllowsUiAlongside()throws Exception{var a=args();a.put("intent","query");a.put("native_path","C:/native.zip");a.put("expected_native_sha256","a".repeat(64));String id=(String)service.prepare(a).get("preparation_id");for(int i=0;i<300&&!"awaiting_runtime".equals(service.status(id).get("state"));i++)Thread.sleep(10);assertEquals("awaiting_runtime",service.status(id).get("state"));backend.nativeConnected=true;assertEquals(true,service.status(id).get("ready"));var ui=args();ui.put("idempotency_key","ui-after-native");assertEquals(true,prepare(ui).get("ready"));assertEquals(1,backend.hostStarts);assertEquals(1,backend.starts);}
 @Test public void explicitPreparationDependenciesRemainCanonical(){assertEquals(Set.of("edt_infobase_state","edt_infobase_refresh","edt_test_client"),RuntimePreparationService.prepareOperations(Map.of("intent","ui","engine","testclient")));assertTrue(RuntimePreparationService.prepareOperations(Map.of("intent","query")).contains("edt_runtime_host"));}
 @Test public void staleNativeEqualityRefreshesWithoutDatabaseUpdate()throws Exception{backend.sync=false;backend.refreshReady=true;var r=prepare(args());assertEquals(true,r.get("ready"));assertEquals(1,backend.refreshes);assertEquals(1,backend.starts);assertEquals(false,r.get("configuration_updated"));}
 @Test public void preparationTimingsIncludePythonAndStartupWithoutPayloads()throws Exception{var r=prepare(args());var phases=TaskSessionService.object(r.get("phase_timings_ms"));assertTrue(phases.containsKey("preparing_python"));assertTrue(phases.containsKey("starting_testclient"));assertTrue(((Number)r.get("elapsed_ms")).longValue()>=0);assertFalse(phases.containsKey("native_path"));}
 @Test public void waitForPreparationDoesNotRestartAndReadinessStaysLive()throws Exception{String id=(String)service.prepare(args()).get("preparation_id");var result=service.waitFor(id,3000);assertEquals(true,result.get("ready"));assertEquals(false,result.get("timed_out"));backend.connected=false;assertEquals(false,service.waitFor(id,0).get("ready"));assertEquals(1,backend.starts);}
 @Test public void detailsAndWaitUseSamePermissionDependenciesAsStatus()throws Exception{String id=(String)prepare(args()).get("preparation_id");var expected=service.operations(Map.of("action","status","preparation_id",id));assertEquals(expected,service.operations(Map.of("action","wait","preparation_id",id)));assertEquals(expected,service.operations(Map.of("action","details","preparation_id",id)));}

 @Test public void nativePackageCanBePreparedAutomaticallyWithoutChangingOriginalRequest()throws Exception{backend=new Fake(){public Map<String,Object> nativePackage(){return Map.of("ready",true,"native_path","verified-cache.zip","expected_native_sha256","b".repeat(64));}public Map<String,Object> prepareHost(Map<String,Object> a,Consumer<String> reserved){assertEquals(true,a.get("managed_refresh"));return super.prepareHost(a,reserved);}};backend.nativeConnected=true;service=new RuntimePreparationService(root,backend);var a=args();a.put("intent","query");assertEquals(true,prepare(a).get("ready"));assertFalse(a.containsKey("native_path"));assertEquals(1,backend.hosts);assertEquals(1,backend.hostStarts);}
 @Test public void nativePassesOriginalIdentityToLastReservationBoundary()throws Exception{
  backend=new Fake(){public Map<String,Object> prepareHost(Map<String,Object> a,Consumer<String> reserved){
   assertEquals(UUID,a.get("expected_base_uuid"));
   assertEquals("1".repeat(64),a.get("expected_base_identity_sha256"));
   NativeHostService.requirePreparationTarget(a,UUID,"2".repeat(64));
   throw new AssertionError("Converter must not be dispatched");
  }};
  service=new RuntimePreparationService(root,backend);
  var a=args();a.put("intent","query");a.put("native_path","C:/native.zip");a.put("expected_native_sha256","a".repeat(64));
  var result=prepare(a);
  assertEquals("blocked",result.get("state"));
  assertEquals("native_target_changed_before_reservation",result.get("reason"));
  assertEquals(false,TaskSessionService.object(result.get("failure")).get("conversion_dispatched"));
  assertEquals(0,backend.hostStarts);
 }
 @Test public void pendingConversionSurvivesRestartAndBlocksAliasesUntilProvedComplete()throws Exception{
  String owner="a".repeat(32),next="b".repeat(32);
  String sameAddress="1".repeat(64),otherAddress="2".repeat(64),otherUuid="22222222-2222-4222-8222-222222222222";
  new NativeConversionPending(root).claim(owner,UUID,sameAddress);

  var reopened=new NativeConversionPending(root);
  assertTrue(reopened.contains(owner));
  assertNull(reopened.conflictingHost(otherUuid,otherAddress));
  for(var target:List.of(List.of(UUID,sameAddress),List.of(otherUuid,sameAddress),List.of(UUID,otherAddress))){
   var pending=assertThrows(NativeHostService.PreparationOutcomeUnknown.class,
     ()->reopened.claim(next,target.get(0),target.get(1)));
   assertEquals(owner,pending.result().get("host_id"));
   assertEquals(false,pending.result().get("cleanup_allowed"));
   assertEquals(false,pending.result().get("automatic_retry"));
  }

  reopened.complete(owner);
  assertFalse(new NativeConversionPending(root).contains(owner));
  reopened.claim(next,otherUuid,sameAddress);
  assertEquals(next,new NativeConversionPending(root).conflictingHost(UUID,sameAddress));
 }

 @Test public void pendingConversionClaimsAreAtomicAcrossServiceInstances()throws Exception{
  String address="1".repeat(64),first="a".repeat(32),second="b".repeat(32);
  String aliasUuid="22222222-2222-4222-8222-222222222222";
  var workers=Executors.newFixedThreadPool(2);
  var start=new CountDownLatch(1);
  try{
   Future<String> a=workers.submit(()->claimPending(start,first,UUID,address));
   Future<String> b=workers.submit(()->claimPending(start,second,aliasUuid,address));
   start.countDown();
   String owner=a.get(5,TimeUnit.SECONDS);
   assertTrue(Set.of(first,second).contains(owner));
   assertEquals(owner,b.get(5,TimeUnit.SECONDS));
   assertEquals(owner,new NativeConversionPending(root).conflictingHost(UUID,address));
  }finally{workers.shutdownNow();}
 }

 private String claimPending(CountDownLatch start,String host,String uuid,String address)throws Exception{
  assertTrue(start.await(5,TimeUnit.SECONDS));
  try{new NativeConversionPending(root).claim(host,uuid,address);return host;}
  catch(NativeHostService.PreparationOutcomeUnknown pending){return pending.result().get("host_id").toString();}
 }

 @Test public void pendingConversionIgnoresCleanHistoryAndRetainsCorruptJournal()throws Exception{
  for(int i=0;i<4097;i++)Files.createDirectory(root.resolve("%032x".formatted(i)));
  Path oldRecord=root.resolve("00000000000000000000000000000000/host.json");
  Files.writeString(oldRecord,"invalid old receipt");
  var pending=new NativeConversionPending(root);
  String address="1".repeat(64),host="a".repeat(32);
  assertNull(pending.conflictingHost(UUID,address));
  pending.claim(host,UUID,address);
  pending.complete(host);
  assertEquals("invalid old receipt",Files.readString(oldRecord));

  Path journal=root.resolve("pending-conversions.json");
  String corrupt="[]";
  Files.writeString(journal,corrupt);
  assertThrows(IllegalStateException.class,()->pending.claim(host,UUID,address));
  assertEquals(corrupt,Files.readString(journal));
 }
 @Test public void sameHostLifecycleClaimDoesNotWaitBehindRefreshingWorker()throws Exception{
  var mutex=new NativeHostLock();
  var worker=java.util.concurrent.Executors.newSingleThreadExecutor();
  try(var owner=mutex.hold()){
   assertEquals("native_host_lifecycle_busy",worker.submit(()->{
    try(var claim=NativeHostService.claimLifecycle("host",mutex)){throw new AssertionError("Concurrent claim");}
    catch(NativeHostService.LifecycleBusy blocked){return blocked.result().get("reason");}
   }).get(1,java.util.concurrent.TimeUnit.SECONDS));
  } finally {worker.shutdownNow();}
 }
 @Test public void incompleteExplicitNativeOverrideIsRejectedBeforeSetup(){var a=args();a.put("intent","query");a.put("native_path","one.zip");assertThrows(IllegalArgumentException.class,()->service.prepare(a));assertEquals(0,backend.hosts);}

 @Test public void consentPauseBeforeReservationResumesOneClient()throws Exception {
  var allowed=new java.util.concurrent.atomic.AtomicBoolean();backend=new Fake(){public Map<String,Object> startClient(Map<String,Object> p,String e,Consumer<String> r)throws Exception {if(!allowed.get())throw new RuntimeConsentPolicy.Required(Map.of("decision",Map.of("options",List.of())));return super.startClient(p,e,r);}};service=new RuntimePreparationService(root,backend);
  var paused=prepare(args());String id=(String)paused.get("preparation_id");assertEquals("awaiting_consent",paused.get("state"));assertEquals(0,backend.starts);assertEquals(0,backend.cleaned.size());allowed.set(true);service.resume(id);var resumed=service.waitFor(id,2000);assertEquals(true,resumed.get("ready"));assertFalse(resumed.containsKey("reason"));assertFalse(resumed.containsKey("decision"));assertEquals(1,backend.starts);assertThrows(IllegalStateException.class,()->service.resume(id));
 }
 @Test public void consentPauseReusesSamePreparedNativeArtifact()throws Exception {
  var allowed=new java.util.concurrent.atomic.AtomicBoolean();backend=new Fake(){public void startHost(String id){if(!allowed.get())throw new RuntimeConsentPolicy.Required(Map.of("decision",Map.of("options",List.of())));super.startHost(id);}};backend.nativeConnected=true;service=new RuntimePreparationService(root,backend);var a=args();a.put("intent","query");a.put("native_path","C:/native.zip");a.put("expected_native_sha256","a".repeat(64));var paused=prepare(a);String id=(String)paused.get("preparation_id");assertEquals("awaiting_consent",paused.get("state"));assertEquals(1,backend.hosts);allowed.set(true);service.resume(id);var resumed=service.waitFor(id,2000);assertEquals(true,resumed.get("ready"));assertFalse(resumed.containsKey("reason"));assertFalse(resumed.containsKey("decision"));assertEquals(1,backend.hosts);assertEquals(1,backend.hostStarts);
 }
 @Test public void unknownAndCleanedPreparationsCannotResume()throws Exception {backend.connected=false;backend.failAfterReserve=true;String id=(String)prepare(args()).get("preparation_id");assertThrows(IllegalStateException.class,()->service.resume(id));var plan=service.cleanupPreview(id);service.cleanup(id,(String)plan.get("plan_sha256"));assertThrows(IllegalStateException.class,()->service.resume(id));}
 @Test public void pendingClientResumeDoesNotLaunchReplacement()throws Exception {
  var resumes=new java.util.concurrent.atomic.AtomicInteger();backend=new Fake(){public Map<String,Object> ready(String e,Map<String,Object> a,List<Map<String,Object>> r){return Map.of("ready",resumes.get()>0,"state","starting","client_id","client");}public Map<String,Object> resumeClient(String id){assertEquals("client",id);resumes.incrementAndGet();return Map.of("client_id",id);}};service=new RuntimePreparationService(root,backend);String id=(String)service.prepare(args()).get("preparation_id");assertEquals("awaiting_runtime",service.waitFor(id,15000).get("state"));service.resume(id);assertEquals(true,service.waitFor(id,15000).get("ready"));assertEquals(1,backend.starts);assertEquals(1,resumes.get());
 }
 @Test public void existingCandidateIsPassedToFinalStartWithoutAnotherPreparation()throws Exception{backend=new Fake(){public Map<String,Object> environment(){return Map.of("state","candidate","ready",false,"environment_id","env","verification_required",true);}public Map<String,Object> prepareEnvironment(java.util.function.Consumer<String> r){throw new AssertionError("Candidate must be verified by final start, not prepared again");}};service=new RuntimePreparationService(root,backend);assertEquals(true,prepare(args()).get("ready"));assertEquals(1,backend.starts);}

 @Test public void explicitFullRequiresCanonicalUuidConfirmationAndKeyBeforeDispatch(){
  var full=new com.codepilot1c.core.tools.development.EdtInfobaseFullTool();
  var request=new LinkedHashMap<String,Object>(Map.of("project","fixture","expected_base_uuid",java.util.UUID.randomUUID().toString(),"confirm_full",false));
  assertFalse(full.execute(request).join().isSuccess());
  request.put("confirm_full",true);
  assertFalse(full.execute(request).join().isSuccess());
  request.put("idempotency_key","test");
  request.put("expected_base_uuid","0-0-0-0-0");
  assertFalse(full.execute(request).join().isSuccess());
  assertTrue(new com.codepilot1c.core.tools.development.EdtInfobaseRefreshTool().getDescription().contains("edt_infobase_full"));
 }
}
