// SPDX-License-Identifier: AGPL-3.0-only
package com.codepilot1c.core.edt.development.dynamic;

import static org.junit.Assert.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.Test;

public class DynamicRuleStoreTest {
    private static final String LEGACY = """
            [{"code":"legacy.prefix","description":"Имена","message":"Проверьте имя","kind":"metadata_name_prefix","objectType":"Catalog","value":"Тест"},
             {"code":"legacy.call","description":"Вызовы","message":"Проверьте вызов","kind":"bsl_method_call","value":"Сообщить"}]
            """;

    @Test public void readsDefinitionsWrittenByThePreviousBridge() {
        var loaded = DynamicRuleStore.parse(LEGACY);
        assertEquals(2, loaded.rules().size());
        assertTrue(loaded.problems().isEmpty());
        var prefix = loaded.rules().get("legacy.prefix");
        assertEquals(DynamicRule.KIND_METADATA_PREFIX, prefix.kind());
        assertEquals("Catalog", prefix.objectType());
        assertEquals("MINOR", prefix.severityName());
        assertEquals("CODE_STYLE", prefix.issueTypeName());
        assertFalse(prefix.isSourceKind());
        assertEquals(DynamicRule.KIND_BSL_METHOD_CALL, loaded.rules().get("legacy.call").kind());
    }

    @Test public void brokenDefinitionDoesNotHideValidOnes() {
        var json = """
                [{"code":"ok.rule","description":"d","message":"m","kind":"bsl_method_call","value":"Сообщить"},
                 {"code":"bad.kind","description":"d","message":"m","kind":"bsl_ast_expression","value":"x"},
                 42,
                 {"code":"no.message","description":"d","kind":"bsl_method_call","value":"x"}]
                """;
        var loaded = DynamicRuleStore.parse(json);
        assertEquals(List.of("ok.rule"), List.copyOf(loaded.rules().keySet()));
        assertEquals(3, loaded.problems().size());
        assertTrue(loaded.problems().containsKey("bad.kind"));
        assertTrue(loaded.problems().containsKey("no.message"));
        assertTrue(loaded.problems().containsKey("#2"));
    }

    @Test public void unreadableFileIsAProblemAndNotAnException() {
        assertEquals(1, DynamicRuleStore.parse("{not json").problems().size());
        assertTrue(DynamicRuleStore.parse("{not json").problems().containsKey("#file"));
        assertTrue(DynamicRuleStore.parse("{\"rules\":[]}").problems().containsKey("#file"));
        assertTrue(DynamicRuleStore.parse("").rules().isEmpty());
        assertTrue(DynamicRuleStore.parse(null).problems().isEmpty());
    }

    @Test public void duplicateCodeKeepsFirstDefinition() {
        var json = """
                [{"code":"dup.rule","description":"first","message":"m","kind":"bsl_method_call","value":"a"},
                 {"code":"dup.rule","description":"second","message":"m","kind":"bsl_method_call","value":"b"}]
                """;
        var loaded = DynamicRuleStore.parse(json);
        assertEquals(1, loaded.rules().size());
        assertEquals("first", loaded.rules().get("dup.rule").description());
        assertTrue(loaded.duplicates().contains("dup.rule"));
        assertTrue(loaded.problems().containsKey("dup.rule"));
    }

    @Test public void serializesWithoutFieldsTheOldBridgeCannotRead() {
        var legacy = new DynamicRule("legacy.call", "d", "m", DynamicRule.KIND_BSL_METHOD_CALL, null, "Сообщить");
        String json = DynamicRuleStore.serialize(List.of(legacy));
        assertFalse(json.contains("\"source\""));
        assertFalse(json.contains("\"target\""));
        assertEquals(List.of(legacy), List.copyOf(DynamicRuleStore.parse(json).rules().values()));
    }

    @Test public void sourceRuleRoundTripsThroughTheStore() {
        var rule = new DynamicRule("custom.labels", "d", "m", DynamicRule.KIND_JAVA_SOURCE, null, null,
                "MAJOR", "WARNING", "bsl:Module", source());
        String json = DynamicRuleStore.serialize(List.of(rule));
        var loaded = DynamicRuleStore.parse(json);
        assertTrue(loaded.problems().isEmpty());
        assertEquals(rule, loaded.rules().get("custom.labels"));
    }

    @org.junit.Rule public final org.junit.rules.TemporaryFolder folder = new org.junit.rules.TemporaryFolder();

    @Test public void saveWritesAnAtomicReplacement() throws Exception {
        Path target = folder.getRoot().toPath().resolve("state").resolve("dynamic-checks.json");
        var rule = new DynamicRule("legacy.call", "d", "m", DynamicRule.KIND_BSL_METHOD_CALL, null, "Сообщить");
        DynamicRuleStore.save(target, List.of(rule));
        assertEquals(1, DynamicRuleStore.parse(Files.readString(target, StandardCharsets.UTF_8)).rules().size());
        try (var files = Files.list(target.getParent())) {
            assertEquals(List.of(target.getFileName()), files.map(path -> path.getFileName()).toList());
        }
    }

    @Test public void staleCorruptCopiesAreRemovedOnStartup() throws Exception {
        Path target = folder.getRoot().toPath().resolve("state").resolve("dynamic-checks.json");
        Files.createDirectories(target.getParent());
        Files.writeString(target, "[]", StandardCharsets.UTF_8);
        Path first = target.resolveSibling("dynamic-checks.json.corrupt-1");
        Path second = target.resolveSibling("dynamic-checks.json.corrupt-2");
        Path foreign = target.resolveSibling("other.json");
        Files.writeString(first, "old", StandardCharsets.UTF_8);
        Files.writeString(second, "older", StandardCharsets.UTF_8);
        Files.writeString(foreign, "keep", StandardCharsets.UTF_8);
        assertEquals(2, DynamicRuleStore.cleanupBackups(target).size());
        assertFalse(Files.exists(first));
        assertFalse(Files.exists(second));
        assertTrue("unrelated files must survive", Files.exists(foreign));
    }

    @Test public void unreadableContentIsBackedUpBeforeRewrite() throws Exception {
        Path target = folder.getRoot().toPath().resolve("dynamic-checks.json");
        Files.writeString(target, "[{\"code\":\"broken\",\"kind\":\"unknown\"", StandardCharsets.UTF_8);
        var rule = new DynamicRule("legacy.call", "d", "m", DynamicRule.KIND_BSL_METHOD_CALL, null, "Сообщить");
        Path backup = DynamicRuleStore.save(target, List.of(rule), "dynamic-checks.json is not valid JSON");
        assertNotNull(backup);
        assertTrue(Files.exists(backup));
        assertTrue(Files.readString(backup, StandardCharsets.UTF_8).contains("\"broken\""));
        assertEquals(1, DynamicRuleStore.parse(Files.readString(target, StandardCharsets.UTF_8)).rules().size());
        assertNull(DynamicRuleStore.save(target, List.of(rule), null));
    }

    static String source() {
        return """
                package bridge.dynamic.checks;

                import com.codepilot1c.core.edt.development.dynamic.spi.CheckContext;
                import com.codepilot1c.core.edt.development.dynamic.spi.CheckLogic;
                import com.codepilot1c.core.edt.development.dynamic.spi.ResultSink;

                public final class Logic implements CheckLogic {
                    public void evaluate(CheckContext context, ResultSink sink) {
                        sink.addIssue("checked " + context.object());
                    }
                }
                """;
    }
}
