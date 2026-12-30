// SPDX-License-Identifier: AGPL-3.0-only
package com.codepilot1c.core.edt.development.dynamic.spi;

import org.eclipse.emf.ecore.EObject;

/**
 * Sink for issues produced by a dynamic check.
 *
 * <p>Issues are attached to the current rule, so the message text should be specific enough to be
 * actionable without the rule title. Both methods never throw for a valid rule.</p>
 */
public interface ResultSink {
    /** Reports an issue on the object currently being checked. */
    void addIssue(String message);

    /** Absolute UTF-16 offset and positive length in the checked BSL source. */
    default void addIssue(String message, int offset, int length) {
        throw new UnsupportedOperationException("BSL source locations are unavailable");
    }

    /**
     * Reports an issue anchored to another model object, for example a nested AST node.
     *
     * @param anchor object from the same EDT model; EDT shows the marker on it
     */
    void addIssue(String message, EObject anchor);
}
