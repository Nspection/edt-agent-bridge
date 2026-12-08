// SPDX-License-Identifier: AGPL-3.0-only
package com.codepilot1c.core.edt.development;

import static org.junit.Assert.*;
import org.junit.Test;
import com.codepilot1c.core.edt.development.dynamic.DynamicRule;

public class BridgeDynamicCheckTest {
    @Test public void acceptsCasePreservingBslMethodName() {
        var rule = new DynamicRule("custom.call", "Example", "Message", DynamicRule.KIND_BSL_METHOD_CALL, null, "Сообщить");
        assertEquals("custom.call", new BridgeDynamicCheck(rule).getCheckId());
    }

    @Test public void rejectsMetadataScopeOnBslCondition() {
        var rule = new DynamicRule("custom.call", "Example", "Message", DynamicRule.KIND_BSL_METHOD_CALL, "Catalog", "Test");
        assertThrows(IllegalArgumentException.class, () -> new BridgeDynamicCheck(rule));
    }

    @Test public void rejectsBlankOrOversizeComparisonValue() {
        assertThrows(IllegalArgumentException.class, () -> BridgeDynamicCheck.requireText("  "));
        assertThrows(IllegalArgumentException.class, () -> BridgeDynamicCheck.requireText("a".repeat(2001)));
    }

    @Test public void rejectsCompiledKindInTheBuiltInAdapter() {
        var rule = new DynamicRule("custom.call", "Example", "Message", DynamicRule.KIND_JAVA_SOURCE, null, null, null,
                null, "bsl:Module", """
                        package bridge.dynamic.checks;
                        public final class Logic implements com.codepilot1c.core.edt.development.dynamic.spi.CheckLogic {
                            public void evaluate(com.codepilot1c.core.edt.development.dynamic.spi.CheckContext context,
                                    com.codepilot1c.core.edt.development.dynamic.spi.ResultSink sink) {}
                        }
                        """);
        assertThrows(IllegalArgumentException.class, () -> new BridgeDynamicCheck(rule));
    }
}
