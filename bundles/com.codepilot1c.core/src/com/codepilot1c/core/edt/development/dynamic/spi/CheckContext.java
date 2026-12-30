// SPDX-License-Identifier: AGPL-3.0-only
package com.codepilot1c.core.edt.development.dynamic.spi;

import java.util.Map;
import java.util.List;
import org.eclipse.emf.ecore.EObject;

/**
 * Read-only facade over the EDT model for one dynamic check invocation.
 *
 * <p>Bridge keeps its own internals out of this contract. Only public EDT model types appear here:
 * {@link EObject} nodes of the 1C:EDT object model and plain Java collections. Any EDT API that is
 * reachable from the Bridge plugin class loader (the 1C:EDT public bundles imported by Bridge) may
 * additionally be used directly by the check source.</p>
 */
public interface CheckContext {
    /** Rule code declared in the definition; useful for messages and parameter prefixes. */
    String ruleCode();

    /** Original source of this BSL parse, including whitespace and comments. */
    default String sourceText() { return ""; }

    /** Object selected by the rule target: an AST/EMF node or a top-level metadata object. */
    EObject object();

    /** Effective project parameter values keyed by {@link CheckLogic#parameters()} name. */
    Map<String, String> parameters();

    default String parameter(String name) {
        String value = parameters().get(name);
        return value == null ? "" : value;
    }

    /** Report of the EDT progress monitor; long scans should return early when cancelled. */
    boolean isCancelled();

    /**
     * Computed type names of a BSL expression, for example {@code СправочникСсылка.Товары}.
     *
     * <p>Returns an empty list when EDT cannot compute types for the object (no BSL resource, type
     * computer unavailable). Never throws: a type resolution failure must not break a check.</p>
     */
    List<String> types(EObject expression);
}
