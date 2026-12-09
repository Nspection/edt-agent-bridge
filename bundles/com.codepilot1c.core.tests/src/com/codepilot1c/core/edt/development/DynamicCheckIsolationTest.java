// SPDX-License-Identifier: AGPL-3.0-only
package com.codepilot1c.core.edt.development;

import static org.junit.Assert.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.Test;
import com.codepilot1c.core.edt.development.dynamic.DynamicChecks;
import com.codepilot1c.core.edt.development.dynamic.DynamicRule;
import com.codepilot1c.core.edt.development.dynamic.JavaSourceCheck;
import com.e1c.g5.v8.dt.check.settings.CheckUid;

/**
 * Issue #143 requirement 6: one incompatible or broken definition must not disable the mechanism,
 * the other rules or the management actions.
 */
public class DynamicCheckIsolationTest {
    private static DynamicRule legacyCall(String code) {
        return new DynamicRule(code, "Example", "Message", DynamicRule.KIND_BSL_METHOD_CALL, null, "Сообщить");
    }

    private static final String SOURCE = """
            package bridge.dynamic.checks;

            import com.codepilot1c.core.edt.development.dynamic.spi.CheckContext;
            import com.codepilot1c.core.edt.development.dynamic.spi.CheckLogic;
            import com.codepilot1c.core.edt.development.dynamic.spi.ResultSink;

            public final class Logic implements CheckLogic {
                public void evaluate(CheckContext context, ResultSink sink) {
                    sink.addIssue("checked");
                }
            }
            """;

    @Test public void oneBrokenRuleDoesNotStopTheRest() {
        var rules = List.of(legacyCall("a.rule"), legacyCall("b.rule"), legacyCall("c.rule"));
        var visited = new ArrayList<String>();
        var failures = BridgeCheckRules.installIsolated(rules, rule -> {
            visited.add(rule.code());
            if (rule.code().equals("b.rule")) throw new IllegalStateException("boom");
        });
        assertEquals("Every definition must be attempted", List.of("a.rule", "b.rule", "c.rule"), visited);
        assertEquals(Set.of("b.rule"), failures.keySet());
        assertTrue(failures.get("b.rule").contains("boom"));
    }

    @Test public void recreatingDeletedCheckAllowsOnlyItsRetainedBridgeRegistration() {
        String code = "custom.rule";
        var owned = new CheckUid(code, BridgeCheckRules.OWNER);
        var foreign = new CheckUid(code, "another.contributor");
        var other = new CheckUid("custom.other", BridgeCheckRules.OWNER);

        assertFalse(BridgeCheckRules.hasCreateCollision(Set.of(other), code, false));
        assertTrue(BridgeCheckRules.hasCreateCollision(Set.of(owned), code, false));
        assertFalse(BridgeCheckRules.hasCreateCollision(Set.of(owned, other), code, true));
        assertTrue(BridgeCheckRules.hasCreateCollision(Set.of(foreign), code, true));
        assertTrue(BridgeCheckRules.hasCreateCollision(Set.of(owned, foreign), code, true));
    }

    @Test public void restoreIsolationCoversLinkageErrorsOfANewerApi() {
        var rules = List.of(legacyCall("a.rule"), legacyCall("b.rule"));
        var failures = BridgeCheckRules.installIsolated(rules, rule -> {
            if (rule.code().equals("b.rule")) throw new NoClassDefFoundError("com/_1c/g5/v8/dt/bsl/model/Removed");
        });
        assertEquals(Set.of("b.rule"), failures.keySet());
        assertTrue(failures.get("b.rule").contains("Removed"));
    }

    @Test public void builtInKindsStillBuildWithoutCompilation() throws Exception {
        assertEquals("legacy.call", BridgeCheckRules.build(legacyCall("legacy.call")).getCheckId());
        var prefix = new DynamicRule("legacy.prefix", "Example", "Message", DynamicRule.KIND_METADATA_PREFIX,
                "Catalog", "Тест");
        assertEquals("legacy.prefix", BridgeCheckRules.build(prefix).getCheckId());
    }

    @Test public void compiledRuleBuildsIntoTheJavaSourceAdapter() throws Exception {
        var rule = new DynamicRule("custom.labels", "Метки", "Метка не объявлена", DynamicRule.KIND_JAVA_SOURCE, null,
                null, "MAJOR", "WARNING", "bsl:Module", SOURCE);
        var check = BridgeCheckRules.build(rule);
        assertTrue(check instanceof JavaSourceCheck);
        assertEquals("custom.labels", check.getCheckId());
    }

    @Test public void metadataTargetBuildsIntoTheJavaSourceAdapter() throws Exception {
        var rule = new DynamicRule("custom.metadata", "Имена", "Имя не по шаблону", DynamicRule.KIND_JAVA_SOURCE, null,
                null, null, null, "metadata:Catalog", SOURCE);
        assertTrue(BridgeCheckRules.build(rule) instanceof JavaSourceCheck);
    }

    @Test public void unknownTargetClassIsReportedPerRule() {
        var rule = new DynamicRule("custom.unknown", "Метки", "Message", DynamicRule.KIND_JAVA_SOURCE, null, null, null,
                null, "bsl:NoSuchNode", SOURCE);
        var failure = assertThrows(IllegalArgumentException.class, () -> BridgeCheckRules.build(rule));
        assertTrue(failure.getMessage().contains("Unknown EDT EClass"));
    }

    @Test public void sourceThatDoesNotCompileIsReportedWithDiagnostics() {
        var rule = new DynamicRule("custom.broken", "Метки", "Message", DynamicRule.KIND_JAVA_SOURCE, null, null, null,
                null, "bsl:Module", SOURCE.replace("sink.addIssue(\"checked\");", "int broken = ;"));
        var failure = assertThrows(DynamicChecks.RuleException.class, () -> BridgeCheckRules.build(rule));
        assertTrue(failure.describe(), failure.describe().contains("does not compile"));
        assertFalse(failure.diagnostics().isEmpty());
    }
}
