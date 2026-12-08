// SPDX-License-Identifier: AGPL-3.0-only
package com.codepilot1c.core.edt.development.dynamic;

import java.nio.file.Path;
import java.util.List;
import com.codepilot1c.core.edt.development.dynamic.spi.CheckLogic;

/**
 * Compiles and instantiates dynamic checks. Single entry point for {@code rule_create},
 * {@code rule_update} and startup restore, so validation, compiler selection and loading never
 * diverge.
 */
public final class DynamicChecks {
    private DynamicChecks() {}

    /** A rule that cannot be compiled, loaded or verified; carries compiler diagnostics. */
    public static final class RuleException extends Exception {
        private final List<String> diagnostics;

        RuleException(String message, List<String> diagnostics) {
            super(message);
            this.diagnostics = List.copyOf(diagnostics);
        }

        RuleException(String message) {
            this(message, List.of());
        }

        public List<String> diagnostics() {
            return diagnostics;
        }

        /** One-line reason with the compiler diagnostics, bounded for the {@code rule_status} payload. */
        public String describe() {
            if (diagnostics.isEmpty()) return getMessage();
            String joined = String.join(" | ", diagnostics);
            return getMessage() + ": " + (joined.length() > 1500 ? joined.substring(0, 1500) : joined);
        }
    }

    /** Compiler used by this installation; reported by {@code rule_status} for diagnostics. */
    public static String compilerName() {
        if (DynamicCheckCompiler.available()) return "javac";
        if (EcjSourceCompiler.available()) return "ecj";
        return "none";
    }

    /** Compiles the rule source and instantiates its SPI implementation. */
    public static CheckLogic compile(DynamicRule rule) throws RuleException {
        rule.validate();
        DynamicCheckCompiler.Compiled compiled;
        ClassLoader parent = DynamicChecks.class.getClassLoader();
        try {
            if (DynamicCheckCompiler.available()) {
                compiled = DynamicCheckCompiler.compile(rule.source());
            } else if (EcjSourceCompiler.available()) {
                compiled = EcjSourceCompiler.compile(rule.source(), DynamicClasspath.runtime(),
                        Path.of(System.getProperty("java.io.tmpdir")));
            } else {
                throw new RuleException("No Java compiler is available in the EDT runtime; "
                        + "install a JDK with jdk.compiler or restore the ECJ batch compiler bundle");
            }
        } catch (DynamicCheckCompiler.CompileException failure) {
            throw new RuleException("Rule " + rule.code() + " does not compile", failure.diagnostics());
        }
        try {
            return CheckLogicLoader.instantiate(compiled, parent);
        } catch (CheckLogicLoader.InvalidLogicException failure) {
            throw new RuleException("Rule " + rule.code() + " failed verification: " + failure.getMessage());
        }
    }
}
