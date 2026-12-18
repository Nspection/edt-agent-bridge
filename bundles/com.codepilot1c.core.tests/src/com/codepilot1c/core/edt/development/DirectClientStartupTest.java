// SPDX-License-Identifier: AGPL-3.0-only
package com.codepilot1c.core.edt.development;
import org.junit.Test;import static org.junit.Assert.*;import java.util.*;import java.util.concurrent.atomic.*;
public class DirectClientStartupTest {
 @Test public void delayedProcessEvidenceUsesTheSameReadinessBudget()throws Exception{
  var time=new AtomicLong();
  var budget=new DirectClientStartup.Budget(1,time::get);
  var attempts=new AtomicInteger();
  var verification=new DirectClientStartup.ProcessVerification();
  verification.await(budget,remaining->{
   assertEquals(1000-attempts.get()*200,remaining);
   if(attempts.incrementAndGet()<3)throw new ClientBindingVerifier.ProcessEvidenceUnavailable("wmi_arguments_unavailable");
   return true;
  },ms->time.addAndGet(ms*1_000_000L));
  assertEquals(600,budget.remainingMillis());
  assertEquals(2,verification.diagnostics(budget).get("transient_failures"));
  assertEquals("wmi_arguments_unavailable",verification.diagnostics(budget).get("last_unavailable_reason"));
 }

 @Test public void missingProcessEvidenceExpiresWithoutAnotherProbe(){
  var time=new AtomicLong();
  var budget=new DirectClientStartup.Budget(1,time::get);
  var verification=new DirectClientStartup.ProcessVerification();
  var unavailable=assertThrows(ClientBindingVerifier.ProcessEvidenceUnavailable.class,
      ()->verification.await(budget,remaining->{throw new ClientBindingVerifier.ProcessEvidenceUnavailable("wmi_query_timeout");},
          ms->time.addAndGet(ms*1_000_000L)));
  assertEquals(0,budget.remainingMillis());
  assertEquals(5,verification.diagnostics(budget).get("attempts"));
  assertEquals("wmi_query_timeout",unavailable.reason);
 }

 @Test public void changedProcessIdentityIsNeverRetried(){
  var budget=new DirectClientStartup.Budget(1,()->0L);
  var verification=new DirectClientStartup.ProcessVerification();
  var changed=new IllegalStateException("Owned process identity changed");
  assertSame(changed,assertThrows(IllegalStateException.class,
      ()->verification.await(budget,remaining->{throw changed;},ms->{fail("must not retry mismatch");})));
  assertEquals(1,verification.diagnostics(budget).get("attempts"));
 }

 @Test public void pendingListenerThrottlesInspectionsButHandshakeAlwaysInspectsFresh(){
  var clock=new java.util.concurrent.atomic.AtomicLong();
  var cadence=new DirectClientStartup.InspectionCadence(clock::get);
  assertTrue(cadence.due(false));cadence.inspected(0);
  clock.set(999_000_000);assertFalse(cadence.due(false));assertTrue(cadence.due(true));
  clock.set(1_000_000_000);assertTrue(cadence.due(false));cadence.inspected(900_000_000);
  assertEquals(2,cadence.timing().get("attempts"));assertEquals(100L,cadence.timing().get("elapsed_ms"));
  assertFalse(cadence.due(false));assertTrue(cadence.due(true));
 }
    @org.junit.Test public void developerLicenseFailureIsRecognizedWithoutExposingTheLog() throws Exception {
        var log=java.nio.file.Files.createTempFile("owned-testclient-", ".log");
        try {
            String error="Превышено ограничение лицензии для разработчиков на количество клиентов информационной базы. Запуск приложения Тонкий клиент запрещен";
            for(var charset:java.util.List.of(java.nio.charset.StandardCharsets.UTF_8,java.nio.charset.StandardCharsets.UTF_16LE,
                    java.nio.charset.Charset.forName("windows-1251"))) {
                java.nio.file.Files.writeString(log,"synthetic-private-data\n"+error,charset);
                var result=DirectTestClientService.developerLicenseDiagnostic(log);
                org.junit.Assert.assertEquals("developer_license_client_limit",result.get("reason"));
                org.junit.Assert.assertEquals(false,result.get("other_processes_stopped"));
                org.junit.Assert.assertFalse(result.toString().contains("synthetic-private-data"));
            }
            java.nio.file.Files.writeString(log,"Unrelated startup failure");
            org.junit.Assert.assertTrue(DirectTestClientService.developerLicenseDiagnostic(log).isEmpty());
        } finally {
            java.nio.file.Files.deleteIfExists(log);
        }
    }

    @org.junit.Test public void startRequiresEqualityFromTheExactResolvedBase() {
        var other=DirectTestClientService.startBlock("Project","target",java.util.Map.of(
                "uuid","other","equality","EQUAL","configuration_synchronized",true));
        org.junit.Assert.assertEquals("base_uuid_changed_during_equality_check",other.get("reason"));
        var unequal=DirectTestClientService.startBlock("Project","target",java.util.Map.of(
                "uuid","target","equality","NOT_EQUAL","configuration_synchronized",false));
        org.junit.Assert.assertEquals("needs_update",unequal.get("state"));
        org.junit.Assert.assertEquals(false,unequal.get("client_started"));
        org.junit.Assert.assertTrue(DirectTestClientService.startBlock("Project","target",java.util.Map.of(
                "uuid","target","equality","EQUAL","configuration_synchronized",true)).isEmpty());
    }
 Map<String,Object> waiting(){return Map.of("success",false,"state","condition_timeout","outcome_unknown",false,"action_dispatched",false);}
 @Test public void lateWindowIsObservedAgainWithoutLaunchingAnotherClient()throws Exception{var probes=new AtomicInteger();var verify=new AtomicInteger();var clock=new AtomicLong();var r=DirectClientStartup.await(ms->{assertTrue(ms<=10000);return probes.incrementAndGet()==1?waiting():Map.of("success",true);},verify::incrementAndGet,10,()->clock.getAndAdd(1000000));assertEquals(true,r.get("ready"));assertEquals(2,probes.get());assertEquals(3,verify.get());}
 @Test public void coldStartupReceivesWholeRemainingBudget()throws Exception{var budget=new AtomicInteger();var r=DirectClientStartup.await(ms->{budget.set(ms);return Map.of("success",true);},()->{},90,System::nanoTime);assertTrue(budget.get()>80000);assertTrue(budget.get()<=90000);assertEquals(true,r.get("ready"));}
 @Test public void readinessTimeoutRemainsBoundedAndNeverRetrySafe()throws Exception{var calls=new AtomicInteger();var clock=new AtomicLong();var r=DirectClientStartup.await(ms->{calls.incrementAndGet();return waiting();},()->{},1,()->clock.getAndAdd(100000000));assertEquals("startup_ui_timeout",r.get("state"));assertEquals(false,r.get("ready"));assertEquals(false,r.get("retry_safe"));assertTrue(calls.get()>1);assertTrue(calls.get()<10);}
 @Test public void unknownTransportIsNeverRetried()throws Exception{var calls=new AtomicInteger();var r=DirectClientStartup.await(ms->{calls.incrementAndGet();return Map.of("success",false,"state","transport_failed","outcome_unknown",true);},()->{},10,System::nanoTime);assertEquals("startup_transport_unavailable",r.get("state"));assertEquals(1,calls.get());}
 @Test public void ambiguousReadOnlyOutcomeIsNotRetried()throws Exception{var calls=new AtomicInteger();var r=DirectClientStartup.await(ms->{calls.incrementAndGet();return Map.of("success",false,"state","condition_timeout");},()->{},10,System::nanoTime);assertEquals(false,r.get("ready"));assertEquals(1,calls.get());}
 @Test public void bindingOrProcessChangeAbortsBeforeAnotherRead()throws Exception{var calls=new AtomicInteger();try{DirectClientStartup.await(ms->{calls.incrementAndGet();return Map.of("success",true);},()->{throw new IllegalStateException("changed");},10,System::nanoTime);fail();}catch(IllegalStateException expected){}assertEquals(0,calls.get());}
 @Test public void timeoutAndClientKindAreExplicitAndBounded(){assertEquals(90,DirectClientStartup.timeout(Map.of()));assertEquals("thin",DirectClientStartup.kind(Map.of()));assertEquals("thick",DirectClientStartup.kind(Map.of("client_kind","thick")));for(Object value:List.of(0,9,181,10.5,"bad")){try{DirectClientStartup.timeout(Map.of("readiness_timeout_s",value));fail();}catch(IllegalArgumentException expected){}}try{DirectClientStartup.kind(Map.of("client_kind","auto"));fail();}catch(IllegalArgumentException expected){}}
 @Test public void listenerAndHandshakeConsumeSameBudgetAndExpiredBudgetSendsNoRpc()throws Exception{var time=new AtomicLong();var budget=new DirectClientStartup.Budget(90,time::get);time.set(java.util.concurrent.TimeUnit.SECONDS.toNanos(32));var sent=new AtomicInteger();var result=DirectClientStartup.await(ms->{sent.set(ms);return Map.of("success",true);},()->{},budget);assertEquals(58000,sent.get());assertEquals(true,result.get("ready"));time.set(java.util.concurrent.TimeUnit.SECONDS.toNanos(91));DirectClientStartup.await(ms->{fail("Expired budget sent a request");return Map.of();},()->{},budget);}
}
