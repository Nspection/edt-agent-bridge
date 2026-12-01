// SPDX-License-Identifier: AGPL-3.0-only
package com.codepilot1c.core.edt.infobase;

import static org.junit.Assert.*;
import java.util.Map;
import org.junit.Test;

public class DtScenarioServiceTest {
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

    @Test public void postRestoreTraceNeedsAnExplicitlyApprovedWarning() {
        var old = Map.<String,Object>of("request",Map.of(),"risk_policy","full_cycle");
        var approved = Map.<String,Object>of("request",Map.of(),"post_restore_trace_credential_warning",true);
        var active = NativeInfobaseGateway.PlatformTrace.ACTIVE;
        assertFalse(DtScenarioService.withinFullCycle(old,approved));
        assertTrue(DtScenarioService.withinFullCycle(approved,approved));
        assertFalse(DtScenarioService.postRestoreTraceAllowed(active,old));
        assertTrue(DtScenarioService.postRestoreTraceAllowed(active,approved));
        assertTrue(DtScenarioService.postRestoreTraceAllowed(NativeInfobaseGateway.PlatformTrace.INACTIVE,old));
        assertFalse(DtScenarioService.postRestoreTraceAllowed(NativeInfobaseGateway.PlatformTrace.UNVERIFIED,approved));
    }

    @Test public void legacyPlanWithInactiveTracingDoesNotApproveLaterTracing() {
        var legacy = Map.<String,Object>of("request",Map.of(),"trace","INACTIVE",
                "update_trace_credential_warning",true);
        var activePlan = Map.<String,Object>of("request",Map.of(),"trace","ACTIVE",
                "update_trace_credential_warning",true);
        assertFalse(DtScenarioService.withinFullCycle(legacy,activePlan));
        for (var trace : NativeInfobaseGateway.PlatformTrace.values()) {
            boolean inactive = trace == NativeInfobaseGateway.PlatformTrace.INACTIVE;
            assertEquals(inactive,DtScenarioService.updateTraceAllowed(trace,legacy));
            assertEquals(inactive,DtScenarioService.postRestoreTraceAllowed(trace,legacy));
        }
    }

    @Test public void taskWideTraceConsentCoversUpdatesAndPostRestoreWithoutDependingOnTraceDetection() {
        var previous = Map.<String,Object>of("request",Map.of(),"post_restore_trace_credential_warning",true);
        var approved = Map.<String,Object>of("request",Map.of(),"update_trace_credential_warning",true);
        assertFalse(DtScenarioService.withinFullCycle(previous,approved));
        assertTrue(DtScenarioService.withinFullCycle(approved,approved));
        var active = NativeInfobaseGateway.PlatformTrace.ACTIVE;
        assertFalse(DtScenarioService.updateTraceAllowed(active,previous));
        for (var trace : NativeInfobaseGateway.PlatformTrace.values()) {
            assertTrue(DtScenarioService.updateTraceAllowed(trace,approved));
            assertTrue(DtScenarioService.postRestoreTraceAllowed(trace,approved));
        }
    }
}
