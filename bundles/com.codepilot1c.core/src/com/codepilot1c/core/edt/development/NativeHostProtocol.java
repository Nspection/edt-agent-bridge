// SPDX-License-Identifier: AGPL-3.0-only
package com.codepilot1c.core.edt.development;

import java.math.BigDecimal;
import com.google.gson.JsonElement;

/** Compatibility of the Native wire contract, independent of release tags. */
final class NativeHostProtocol {
    static final int VERSION = 2;

    private NativeHostProtocol() {
    }

    static boolean supports(JsonElement value) {
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) {
            return false;
        }
        try {
            return value.getAsBigDecimal().compareTo(BigDecimal.valueOf(VERSION)) == 0;
        } catch (NumberFormatException invalid) {
            return false;
        }
    }
}
