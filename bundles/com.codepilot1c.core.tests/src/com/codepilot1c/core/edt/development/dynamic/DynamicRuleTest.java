// SPDX-License-Identifier: AGPL-3.0-only
package com.codepilot1c.core.edt.development.dynamic;

import static org.junit.Assert.*;
import org.junit.Test;

public class DynamicRuleTest {
    private static final String SOURCE = DynamicRuleStoreTest.source();

    @Test public void legacyConstructorKeepsBackwardCompatibleFields() {
        var rule = new DynamicRule("legacy.call", "d", "m", DynamicRule.KIND_BSL_METHOD_CALL, null, "Сообщить");
        rule.validate();
        assertNull(rule.severity());
        assertNull(rule.source());
        assertEquals("MINOR", rule.normalizedSeverity());
    }

    @Test public void rejectsSourceRuleMixingBuiltInFields() {
        assertThrows(IllegalArgumentException.class, () -> new DynamicRule("mixed.rule", "d", "m",
                DynamicRule.KIND_JAVA_SOURCE, "Catalog", null, null, null, "bsl:Module", SOURCE).validate());
        assertThrows(IllegalArgumentException.class, () -> new DynamicRule("mixed.rule", "d", "m",
                DynamicRule.KIND_JAVA_SOURCE, null, "value", null, null, "bsl:Module", SOURCE).validate());
        assertThrows(IllegalArgumentException.class, () -> new DynamicRule("legacy.rule", "d", "m",
                DynamicRule.KIND_BSL_METHOD_CALL, null, "x", null, null, "bsl:Module", SOURCE).validate());
    }

    @Test public void rejectsUnsupportedTargetsKindAndSeverity() {
        assertThrows(IllegalArgumentException.class, () -> new DynamicRule("bad.target", "d", "m",
                DynamicRule.KIND_JAVA_SOURCE, null, null, null, null, "module", SOURCE).validate());
        assertThrows(IllegalArgumentException.class, () -> new DynamicRule("bad.kind", "d", "m",
                "bsl_ast_expression", null, "x").validate());
        assertThrows(IllegalArgumentException.class, () -> new DynamicRule("bad.severity", "d", "m",
                DynamicRule.KIND_BSL_METHOD_CALL, null, "x", "SEVERE", null, null, null).validate());
        assertThrows(IllegalArgumentException.class, () -> new DynamicRule("1bad.code", "d", "m",
                DynamicRule.KIND_BSL_METHOD_CALL, null, "x").validate());
        assertThrows(IllegalArgumentException.class, () -> new DynamicRule("bad.prefix", "d", "m",
                DynamicRule.KIND_METADATA_PREFIX, null, "x").validate());
    }

    @Test public void rejectsSourceWithoutConventionalPackageAndClass() {
        var wrongPackage = SOURCE.replace("package bridge.dynamic.checks;", "package other.checks;");
        assertThrows(IllegalArgumentException.class, () -> new DynamicRule("bad.package", "d", "m",
                DynamicRule.KIND_JAVA_SOURCE, null, null, null, null, "bsl:Module", wrongPackage).validate());
        var wrongClass = SOURCE.replace("class Logic", "class Custom");
        assertThrows(IllegalArgumentException.class, () -> new DynamicRule("bad.class", "d", "m",
                DynamicRule.KIND_JAVA_SOURCE, null, null, null, null, "bsl:Module", wrongClass).validate());
    }

    @Test public void redactedDefinitionKeepsMetadataButDropsLogic() {
        var rule = new DynamicRule("custom.source", "d", "m", DynamicRule.KIND_JAVA_SOURCE, null, null, "MAJOR",
                "WARNING", "bsl:Module", SOURCE);
        var redacted = rule.redacted();
        assertNull(redacted.source());
        assertEquals(rule.code(), redacted.code());
        assertEquals(rule.target(), redacted.target());
        assertEquals("MAJOR", redacted.severity());
        var legacy = new DynamicRule("legacy.call", "d", "m", DynamicRule.KIND_BSL_METHOD_CALL, null, "x");
        assertSame(legacy, legacy.redacted());
    }

    @Test public void splitsTargetIntoScopeAndClass() {
        var rule = new DynamicRule("custom.source", "d", "m", DynamicRule.KIND_JAVA_SOURCE, null, null, null, null,
                "metadata:Catalog", SOURCE);
        assertEquals("metadata", rule.targetScope());
        assertEquals("Catalog", rule.targetClass());
    }
}
