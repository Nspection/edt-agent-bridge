// SPDX-License-Identifier: AGPL-3.0-only
package com.codepilot1c.core.edt.development.dynamic.spi;

import java.util.List;

/**
 * Versioned contract between EDT Agent Bridge and a dynamic check supplied through MCP.
 *
 * <p>A dynamic check is an ordinary Java source file stored by Bridge in the workspace state. Bridge
 * compiles it at startup with the runtime Java compiler, loads it in an isolated class loader whose
 * parent is the Bridge plugin class loader and calls {@link #evaluate(CheckContext, ResultSink)} for
 * every object selected by the rule target. Adding new check logic therefore requires no Bridge
 * rebuild, no Bridge release and no EDT plugin installation.</p>
 *
 * <p>Source conventions enforced by Bridge before compilation:</p>
 * <ul>
 *   <li>exactly one package declaration {@code package bridge.dynamic.checks;}</li>
 *   <li>exactly one public class {@code Logic} implementing {@link CheckLogic}</li>
 *   <li>a public no-argument constructor</li>
 * </ul>
 *
 * <p>Binary compatibility: both Bridge and the check are compiled against this interface, and the
 * check is always loaded by a child of the Bridge class loader, so the interface class is shared.
 * {@link #spiVersion()} lets Bridge refuse a check compiled against an incompatible SPI revision
 * with a readable diagnostic instead of an {@link AbstractMethodError} at run time.</p>
 */
public interface CheckLogic {
    /** SPI revision implemented by this Bridge build. */
    String SPI_VERSION = "1";

    /** Compiled-in SPI revision of the check. Bridge reports a mismatch as a rule error. */
    default String spiVersion() {
        return SPI_VERSION;
    }

    /**
     * Optional user parameters. Bridge registers them in the EDT check settings so that each project
     * may tune the rule with {@code edt_check action=rule_settings parameters}.
     */
    default List<CheckParameter> parameters() {
        return List.of();
    }

    /**
     * Inspects one EDT object selected by the rule target.
     *
     * <p>Exceptions are caught by Bridge per invocation and per rule: they never propagate into EDT
     * check execution and never prevent other dynamic checks from running.</p>
     */
    void evaluate(CheckContext context, ResultSink sink) throws Exception;
}
