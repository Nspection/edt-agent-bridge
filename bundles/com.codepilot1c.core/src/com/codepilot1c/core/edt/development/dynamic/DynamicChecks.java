// SPDX-License-Identifier: AGPL-3.0-only
package com.codepilot1c.core.edt.development.dynamic;

import java.nio.file.Path;
import java.util.List;
import com.codepilot1c.core.edt.development.dynamic.spi.CheckLogic;

/**
 * Compiles and instantiates dynamic checks. Single entry point for {@code rule_create},
 * {@code rule_update} and startup restore, so validation, compiler selection and loading never
 * diverge.
 *
 * <p>Compiler selection: the system Java compiler by default, the ECJ batch compiler shipped with EDT
 * when {@code jdk.compiler} is unavailable. {@code -Dcodepilot.dynamic.checks.compiler=javac|ecj}
 * forces one for diagnostics; {@code rule_status.compiler} always reports what actually ran.</p>
 */
public final class DynamicChecks {
    /** Diagnostic switch for the compiler: {@code javac}, {@code ecj} or empty for auto-detection. */
    public static final String COMPILER_PROPERTY = "codepilot.dynamic.checks.compiler";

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

    /** Requested compiler from the diagnostic property; empty means auto-detect. */
    static String preference() {
        try {
            String value = System.getProperty(COMPILER_PROPERTY, "").trim().toLowerCase(java.util.Locale.ROOT);
            return value.equals("javac") || value.equals("ecj") ? value : "";
        } catch (RuntimeException | LinkageError unavailable) {
            return "";
        }
    }

    /** Compiler used by this installation; reported by {@code rule_status} for diagnostics. */
    public static String compilerName() {
        String preference = preference();
        if (preference.equals("ecj")) return EcjSourceCompiler.available() ? "ecj" : "none";
        if (preference.equals("javac")) return DynamicCheckCompiler.available() ? "javac" : "none";
        if (DynamicCheckCompiler.available()) return "javac";
        if (EcjSourceCompiler.available()) return "ecj";
        return "none";
    }

    /** Compiles the rule source and instantiates its SPI implementation. */
    public static CheckLogic compile(DynamicRule rule) throws RuleException {
        rule.validate();
        String preference = preference();
        boolean javac = !preference.equals("ecj") && DynamicCheckCompiler.available();
        if (DynamicClasspath.entries().isEmpty() && DynamicClasspath.ownBundle() != null) {
            // Inside EDT an empty installation class path is a deployment problem, not a rule problem.
            throw new RuleException("Cannot compile " + rule.code() + ": the EDT installation class path is empty"
                    + (DynamicClasspath.problem() == null ? "" : " (" + DynamicClasspath.problem() + ")"));
        }
        DynamicCheckCompiler.Compiled compiled;
        ClassLoader parent = DynamicChecks.class.getClassLoader();
        try {
            if (javac) {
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
