// SPDX-License-Identifier: AGPL-3.0-only
package com.codepilot1c.core.edt.development;

import static org.junit.Assert.*;
import org.junit.Test;

public class BridgeDynamicCheckTest {
    @Test public void acceptsCasePreservingBslMethodName() {
        var rule = new BridgeDynamicCheck.Definition("custom.call", "Example", "Message", "bsl_method_call", null, "Сообщить");
        assertEquals("custom.call", new BridgeDynamicCheck(rule).getCheckId());
    }

    @Test public void rejectsMetadataScopeOnBslCondition() {
        var rule = new BridgeDynamicCheck.Definition("custom.call", "Example", "Message", "bsl_method_call", "Catalog", "Test");
        assertThrows(IllegalArgumentException.class, () -> new BridgeDynamicCheck(rule));
    }

    @Test public void rejectsBlankOrOversizeComparisonValue() {
        assertThrows(IllegalArgumentException.class, () -> BridgeDynamicCheck.requireText("  "));
        assertThrows(IllegalArgumentException.class, () -> BridgeDynamicCheck.requireText("a".repeat(2001)));
    }
}
