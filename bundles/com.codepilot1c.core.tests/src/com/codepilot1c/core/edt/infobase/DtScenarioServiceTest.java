// SPDX-License-Identifier: AGPL-3.0-only
package com.codepilot1c.core.edt.infobase;

import static org.junit.Assert.*;
import java.util.Map;
import com.codepilot1c.core.tools.workspace.BackgroundJobRegistry;
import org.junit.Test;

public class DtScenarioServiceTest {
    @Test public void archiveKeepsImportEvidenceAndPreventsRetry() {
        var waiting=Map.<String,Object>of("run_id","run","restore_journal","journal",
                "state","testclient_requires_inspection","expires_at_ms",Long.MAX_VALUE);
        var archived=DtScenarioService.archiveReceipt(waiting,123L);
        assertEquals("journal",archived.get("restore_journal"));
        assertEquals("testclient_requires_inspection",archived.get("state"));
        assertEquals(123L,archived.get("archived_at_ms"));
        assertFalse(waiting.containsKey("archived_at_ms"));
        assertThrows(IllegalStateException.class,()->DtScenarioService.recoveredClientReceipt(archived));
        assertThrows(IllegalStateException.class,()->DtScenarioService.archiveReceipt(
                Map.of("state","starting_testclient"),123L));
        assertThrows(IllegalStateException.class,()->DtScenarioService.archiveReceipt(
                Map.of("state","restoring"),123L));
    }

    @Test public void recoveryKeepsImportEvidenceAndRejectsAnExpiredTransition() {
        var receipt=new java.util.LinkedHashMap<String,Object>(Map.of(
                "run_id","run","job_id","old-job","restore_journal","journal",
                "state","testclient_requires_inspection","client_id","old-client",
                "expires_at_ms",Long.MAX_VALUE));
        var recovered=DtScenarioService.recoveredClientReceipt(receipt);
        assertEquals("restored",recovered.get("state"));
        assertEquals("journal",recovered.get("restore_journal"));
        assertEquals("old-job",recovered.get("job_id"));
        assertEquals("run",recovered.get("run_id"));
        assertFalse(recovered.containsKey("client_id"));
        assertEquals("testclient_requires_inspection",receipt.get("state"));
        receipt.put("expires_at_ms",0L);
        assertThrows(IllegalStateException.class,()->DtScenarioService.recoveredClientReceipt(receipt));
        assertEquals("old-client",receipt.get("client_id"));
    }

    @Test public void recoveryRequiresNativeEqualOnTheSameBase() {
        assertTrue(DtScenarioService.recoveryTargetReady("base",Map.of(
                "uuid","base","equality","EQUAL","configuration_synchronized",true)));
        assertFalse(DtScenarioService.recoveryTargetReady("base",Map.of(
                "uuid","other","equality","EQUAL","configuration_synchronized",true)));
        assertFalse(DtScenarioService.recoveryTargetReady("base",Map.of(
                "uuid","base","equality","NOT_EQUAL","configuration_synchronized",false)));
        assertFalse(DtScenarioService.recoveryTargetReady("base",Map.of("uuid","base","equality","EQUAL")));
    }

    @Test public void legacyRetryRequiresTheExactTerminalCapacityFailure() throws Exception {
        var registry=BackgroundJobRegistry.createForTest();
        try {
            String error=com.codepilot1c.core.edt.development.DirectClientStartReservation.CAPACITY_BLOCKED_MESSAGE;
            String capacity=registry.startJob("dt-scenario-testclient",()->{throw new IllegalStateException(error);});
            String unknown=registry.startJob("dt-scenario-testclient",()->{throw new IllegalStateException("unknown");});
            String foreign=registry.startJob("unrelated",()->{throw new IllegalStateException(error);});
            assertTrue(DtScenarioService.legacyCapacityBlocked(registry.awaitStatus(capacity,5000).orElseThrow()));
            assertFalse(DtScenarioService.legacyCapacityBlocked(registry.awaitStatus(unknown,5000).orElseThrow()));
            assertFalse(DtScenarioService.legacyCapacityBlocked(registry.awaitStatus(foreign,5000).orElseThrow()));
        } finally {
            registry.shutdown();
        }
    }

    @Test public void scenarioJobStatusOmitsNativeLaunchArguments() throws Exception {
        var registry=BackgroundJobRegistry.createForTest();
        try {
            String secret="synthetic password with spaces";
            String message="EDT did not confirm the operation";
            String job=registry.startJob("dt-scenario-restore",()->{
                try {
                    throw new IllegalStateException("1cv8 DESIGNER /N fixture /P "+secret);
                } catch (IllegalStateException failure) {
                    throw DtScenarioService.scenarioJobFailure(failure,message);
                }
            });
            var status=registry.awaitStatus(job,5000).orElseThrow();
            assertEquals(BackgroundJobRegistry.JobState.FAILED,status.getState());
            assertEquals(message,status.getError());
            assertFalse(status.getError().contains(secret));
        } finally {
            registry.shutdown();
        }
    }

    @Test public void unplannedLicenseStepWarnsAndOffersContinuationOnSameRun() {
        var result=DtScenarioService.unplannedLicenseWarning("run-1","client-1");
        assertEquals("awaiting_license_decision",result.get("state"));
        assertEquals(false,result.get("action_dispatched"));
        assertEquals("client-1",result.get("client_id"));
        assertTrue(result.get("warning").toString().contains("turns off statistics sharing"));
        assertEquals(Map.of("tool","edt.edit","arguments",Map.of("op","edt_infobase_provision",
                "args",Map.of("action","scenario_confirm_updates","run_id","run-1","accept_legal_updates",true))),
                result.get("next_call_after_user_confirmation"));
    }

    @Test public void licenseContinueRequiresAProvenDifferentForm() {
        assertFalse(DtScenarioService.verifiedLicenseStep("continue",Map.of("success",true)));
        assertFalse(DtScenarioService.verifiedLicenseStep("continue",Map.of(
                "success",true,"window",Map.of("form_name",
                "Обработка.ЛегальностьПолученияОбновлений.Форма.ПроверкаЛегальностиПолученияОбновления"))));
        assertTrue(DtScenarioService.verifiedLicenseStep("continue",Map.of(
                "success",true,"window",Map.of("form_name","ОбщаяФорма.ПустойРабочийСтол"))));
    }
    @Test public void sendingStatisticsIsNotInferredToBeOff() {
        assertFalse(DtScenarioService.verifiedLicenseStep("privacy",Map.of("success",true)));
        assertFalse(DtScenarioService.verifiedLicenseStep("privacy",Map.of("success",true,
                "control",Map.of("state_verified",true,"value_after",true))));
        assertTrue(DtScenarioService.verifiedLicenseStep("privacy",Map.of("success",true,
                "control",Map.of("state_verified",true,"value_after",false))));
    }
    @Test public void activeTraceRequiresNamedPasswordlessAccess() {
        var args=new com._1c.g5.v8.dt.platform.services.core.runtimes.execution.RuntimeExecutionArguments();
        args.setAccess(com._1c.g5.v8.dt.platform.services.model.InfobaseAccess.INFOBASE);
        assertThrows(IllegalStateException.class,()->NativeInfobaseGateway.requirePasswordlessAccess(args));
        args.setUsername("TestUser");
        args.setPassword("");
        NativeInfobaseGateway.requirePasswordlessAccess(args);
        args.setPassword("synthetic-nonempty");
        assertThrows(IllegalStateException.class,()->NativeInfobaseGateway.requirePasswordlessAccess(args));
    }

    @Test public void fullCycleAllowsRestoreButPreservesRequestedBackupAndExternalUseConsent() {
        var incremental=Map.<String,Object>of("request",Map.of("update_mode","incremental"));
        var replacement=Map.<String,Object>of("request",Map.of("dt_path","first.dt"),
                "dt_sha256","first", "backup_before_restore",false,"restored_base_choice","copy");
        assertTrue(DtScenarioService.withinFullCycle(incremental,replacement));
        var backedUp=Map.<String,Object>of("request",Map.of("dt_path","first.dt"),
                "dt_sha256","first","backup_before_restore",true);
        assertFalse(DtScenarioService.withinFullCycle(backedUp,replacement));
        var otherDump=Map.<String,Object>of("request",Map.of("dt_path","second.dt"),
                "dt_sha256","second","backup_before_restore",true);
        assertFalse(DtScenarioService.withinFullCycle(backedUp,otherDump));
        var moved=Map.<String,Object>of("request",Map.of(),"restored_base_choice","moved");
        assertFalse(DtScenarioService.withinFullCycle(incremental,moved));
        var legal=Map.<String,Object>of("request",Map.of("accept_legal_updates",true));
        assertFalse(DtScenarioService.withinFullCycle(incremental,legal));
    }

    @Test public void traceStateCanChangeButApprovedOperationCannot() {
        var active=Map.<String,Object>of("trace","ACTIVE","trace_passwordless_restore",true,
                "steps",java.util.List.of("restore_dt"),"binding_sha256","base-one","dt_sha256","dump-one");
        var inactive=Map.<String,Object>of("trace","INACTIVE","steps",java.util.List.of("restore_dt","full"),
                "binding_sha256","base-one","dt_sha256","dump-one");
        var wrongBase=Map.<String,Object>of("trace","INACTIVE","binding_sha256","base-two","dt_sha256","dump-one");
        var wrongDump=Map.<String,Object>of("trace","INACTIVE","binding_sha256","base-one","dt_sha256","dump-two");
        String approved=DtScenarioService.operationFingerprint(active);
        assertEquals(approved,DtScenarioService.operationFingerprint(inactive));
        assertNotEquals(approved,DtScenarioService.operationFingerprint(wrongBase));
        assertNotEquals(approved,DtScenarioService.operationFingerprint(wrongDump));
    }

    @Test public void restoreOperationIgnoresVolatileServerPreviewHash() {
        var first = Map.<String,Object>of("restore_operation_sha256","stable","restore_preview_sha256","first");
        var afterRestart = Map.<String,Object>of("restore_operation_sha256","stable","restore_preview_sha256","second");
        var changed = Map.<String,Object>of("restore_operation_sha256","changed","restore_preview_sha256","second");
        assertEquals(DtScenarioService.operationFingerprint(first),DtScenarioService.operationFingerprint(afterRestart));
        assertNotEquals(DtScenarioService.operationFingerprint(first),DtScenarioService.operationFingerprint(changed));
    }

    @Test public void legacyTraceFieldsDoNotChangeScenarioScope() {
        var legacy = Map.<String,Object>of("request",Map.of(),"trace","INACTIVE",
                "update_trace_credential_warning",true);
        var activePlan = Map.<String,Object>of("request",Map.of(),"trace","ACTIVE");
        assertTrue(DtScenarioService.withinFullCycle(legacy,activePlan));
        assertEquals(DtScenarioService.operationFingerprint(legacy),DtScenarioService.operationFingerprint(activePlan));
    }


}
