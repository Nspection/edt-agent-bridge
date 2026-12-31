// SPDX-License-Identifier: AGPL-3.0-only
package com.codepilot1c.core.edt.development;

import static org.junit.Assert.*;

import java.io.StringReader;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.xml.parsers.DocumentBuilderFactory;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.w3c.dom.Element;
import org.xml.sax.InputSource;
import com._1c.g5.v8.dt.core.platform.IBmModelManager;
import com._1c.g5.v8.dt.core.platform.IDtProjectManager;
import com.codepilot1c.core.edt.development.dynamic.DynamicChecks;
import com.codepilot1c.core.edt.development.dynamic.DynamicRule;
import com.codepilot1c.core.edt.development.dynamic.DynamicRuleStore;
import com.codepilot1c.core.edt.development.dynamic.JavaSourceCheck;
import com.e1c.g5.v8.dt.check.ICheckScheduler;
import com.e1c.g5.v8.dt.check.settings.CheckUid;
import com.e1c.g5.v8.dt.check.settings.ICheckDescription;
import com.e1c.g5.v8.dt.check.settings.ICheckProvider;
import com.e1c.g5.v8.dt.check.settings.ICheckRepository;
import com.e1c.g5.v8.dt.internal.check.repository.CheckRepository;

/**
 * Issue #143 requirement 6: one incompatible or broken definition must not disable the mechanism,
 * the other rules or the management actions.
 */
public class DynamicCheckIsolationTest {
    @Rule public final TemporaryFolder workspace = new TemporaryFolder();

    @Test public void restoresOnceOnlyAfterEdtFinishesInitializing() throws Exception {
        var repository = new RecordingRepository();
        var stateFile = workspace.getRoot().toPath().resolve("dynamic-checks.json");
        DynamicRuleStore.save(stateFile, List.of(legacyCall("startup.rule")), null);
        BridgeCheckRules.track(repository);
        try {
            BridgeCheckRules.restoreReadyRepositories();
            assertEquals(0, repository.registrations);
            assertThrows(IllegalStateException.class, () -> BridgeCheckRules.restore(repository, () -> {
                throw new AssertionError("An early restore must not open the workspace state file");
            }));

            repository.finishEdtInitialization();
            var workers = Executors.newFixedThreadPool(2);
            var start = new CountDownLatch(1);
            try {
                var first = workers.submit(() -> {
                    start.await();
                    BridgeCheckRules.restore(repository, () -> stateFile);
                    return null;
                });
                var second = workers.submit(() -> {
                    start.await();
                    BridgeCheckRules.restore(repository, () -> stateFile);
                    return null;
                });
                start.countDown();
                first.get(5, TimeUnit.SECONDS);
                second.get(5, TimeUnit.SECONDS);
            } finally {
                workers.shutdownNow();
            }

            BridgeCheckRules.restoreReadyRepositories();
            assertEquals(1, repository.registrations);
            assertTrue(repository.getChecksWithDescriptions()
                    .containsKey(new CheckUid("startup.rule", BridgeCheckRules.OWNER)));
        } finally {
            BridgeCheckRules.release(repository);
        }
        assertEquals(1, repository.removals);
        BridgeCheckRules.restoreReadyRepositories();
        assertThrows(IllegalStateException.class, () -> BridgeCheckRules.restore(repository, () -> stateFile));
        assertEquals(1, repository.registrations);
    }

    @Test public void ruleCreatedAfterLinkingRemainsDeferredWhenListedByEdt() throws Exception {
        var repository = new RecordingRepository();
        var rule = legacyCall("runtime.created");
        var uid = new CheckUid(rule.code(), BridgeCheckRules.OWNER);
        var stateFile = workspace.getRoot().toPath().resolve("dynamic-checks.json");
        BridgeCheckRules.track(repository);
        try {
            repository.finishEdtInitialization();
            BridgeCheckRules.restore(repository, () -> stateFile);
            BridgeCheckRules.registerSavedRuleInRunningRepository(repository, rule, BridgeCheckRules.build(rule));

            assertTrue(repository.getChecksWithDescriptions().containsKey(uid));
            assertTrue(BridgeCheckRules.isDeferredUntilRestart(rule.code()));
            var error = org.junit.Assert.assertThrows(IllegalStateException.class,
                    () -> BridgeCheckRules.validationRules(repository));
            assertTrue(error.getMessage().contains("diagnostics_unconfirmed"));
            assertTrue(error.getMessage().contains("restart EDT"));
            assertEquals(1, repository.registrations);
        } finally {
            BridgeCheckRules.release(repository);
        }
        assertEquals(1, repository.removals);
    }

    @Test public void startupContributionContainsOnlyValidatedRuleIds() throws Exception {
        var definition = new DynamicRule("startup.rule-1", "Title <&>", "Message <&>",
                DynamicRule.KIND_BSL_METHOD_CALL, null, "Сообщить");
        var xml = BridgeCheckRules.startupContributionXml(List.of(definition));
        var doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(new InputSource(new StringReader(xml)));
        var entries = doc.getElementsByTagName("check");
        assertEquals(1, entries.getLength());
        var entry = (Element) entries.item(0);
        assertEquals("startup.rule-1", entry.getAttribute("id"));
        assertEquals("bridge.dynamic", entry.getAttribute("category"));
        assertEquals(BridgeCheckRules.SavedCheckFactory.class.getName() + ":startup.rule-1", entry.getAttribute("class"));
        assertFalse(xml.contains("Title"));
        assertFalse(xml.contains("Message"));
        assertThrows(IllegalArgumentException.class, () ->
                BridgeCheckRules.startupContributionXml(List.of(legacyCall("bad<&>"))));
    }

    @Test public void unknownRepositoryCannotProveInitialization() {
        assertFalse(BridgeCheckRules.isInitialized(unusedService(ICheckRepository.class)));
    }

    private static final class RecordingRepository extends CheckRepository {
        private final Map<CheckUid, ICheckDescription> descriptions = new HashMap<>();
        private int registrations;
        private int removals;

        RecordingRepository() {
            super(unusedService(ICheckProvider.class), unusedService(ICheckScheduler.class),
                    unusedService(IBmModelManager.class), unusedService(IDtProjectManager.class));
        }

        void finishEdtInitialization() throws ReflectiveOperationException {
            // Model EDT's completion write without starting an Eclipse workspace in this JVM.
            var initialized = CheckRepository.class.getDeclaredField("initialized");
            initialized.setAccessible(true);
            initialized.setBoolean(this, true);
        }

        @Override public Map<CheckUid, ICheckDescription> getChecksWithDescriptions() {
            return descriptions;
        }

        @Override public void registerChecks(ICheckProvider provider) {
            assertTrue(BridgeCheckRules.isInitialized(this));
            registrations++;
            provider.getChecks().forEach(info -> descriptions.put(
                    new CheckUid(info.getCheck().getCheckId(), info.getContributorName()), null));
        }

        @Override public void unregisterChecks(ICheckProvider provider) {
            removals++;
            provider.getChecks().forEach(info -> descriptions.remove(
                    new CheckUid(info.getCheck().getCheckId(), info.getContributorName())));
        }
    }

    private static <T> T unusedService(Class<T> type) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] { type },
                (proxy, method, args) -> { throw new AssertionError("Unexpected call: " + method); }));
    }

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
