// SPDX-License-Identifier: AGPL-3.0-only
package com.codepilot1c.core.edt.development.dynamic;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import com.codepilot1c.core.edt.development.dynamic.spi.CheckLogic;

/**
 * Compiles and instantiates dynamic checks. Single entry point for {@code rule_create},
 * {@code rule_update} and startup restore, so validation, compiler selection and loading never
 * diverge.
 *
 * <p>Compiler selection is one decision for both {@link #compilerName()} and compilation: the system
 * Java compiler by default, the ECJ batch compiler shipped with EDT when {@code jdk.compiler} is
 * unavailable. {@code -Dcodepilot.dynamic.checks.compiler=javac|ecj} forces one for diagnostics; a
 * forced compiler that is unavailable falls back to the other one instead of reporting {@code none}
 * while compiling successfully.</p>
 *
 * <p>Compiled classes are cached in the workspace state by source hash, SPI revision and compiler, so
 * restarts do not recompile unchanged rules.</p>
 */
public final class DynamicChecks {
    /** Diagnostic switch for the compiler: {@code javac}, {@code ecj} or empty for auto-detection. */
    public static final String COMPILER_PROPERTY = "codepilot.dynamic.checks.compiler";
    private static final Map<String,String> cacheStates = new LinkedHashMap<>();

    private DynamicChecks() {}

    /** The one compiler decision used by both compilation and reporting. */
    enum Compiler {
        JAVAC, ECJ, NONE
    }

    static Compiler select() {
        return select(DynamicCheckCompiler.available(), EcjSourceCompiler.available(), preference());
    }

    /** Pure decision table used by both compilation and {@link #compilerName()}. */
    static Compiler select(boolean javac, boolean ecj, String preference) {
        String requested = preference == null ? "" : preference;
        if (requested.equals("ecj")) return ecj ? Compiler.ECJ : javac ? Compiler.JAVAC : Compiler.NONE;
        if (requested.equals("javac")) return javac ? Compiler.JAVAC : ecj ? Compiler.ECJ : Compiler.NONE;
        return javac ? Compiler.JAVAC : ecj ? Compiler.ECJ : Compiler.NONE;
    }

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

    /** Compiler that actually runs: reported by {@code rule_status}. */
    public static String compilerName() {
        return switch (select()) {
            case JAVAC -> "javac";
            case ECJ -> "ecj";
            case NONE -> "none";
        };
    }

    /** Last cache outcome of a rule: {@code hit}, {@code miss} or {@code stale}. */
    public static String cacheState(String code) {
        return cacheStates.get(code);
    }

    /** Compiles the rule source and instantiates its SPI implementation. */
    public static CheckLogic compile(DynamicRule rule) throws RuleException {
        rule.validate();
        if (DynamicClasspath.entries().isEmpty() && DynamicClasspath.ownBundle() != null) {
            // Inside EDT an empty installation class path is a deployment problem, not a rule problem.
            throw new RuleException("Cannot compile " + rule.code() + ": the EDT installation class path is empty"
                    + (DynamicClasspath.problem() == null ? "" : " (" + DynamicClasspath.problem() + ")"));
        }
        ClassLoader parent = DynamicChecks.class.getClassLoader();
        String key = DynamicCheckCache.key(rule.source(), compilerName());
        DynamicCheckCompiler.Compiled compiled = DynamicCheckCache.load(key);
        if (compiled != null) {
            try {
                CheckLogic logic = CheckLogicLoader.instantiate(compiled, parent);
                cacheStates.put(rule.code(), "hit");
                return logic;
            } catch (CheckLogicLoader.InvalidLogicException stale) {
                cacheStates.put(rule.code(), "stale");
            }
        } else {
            cacheStates.put(rule.code(), "miss");
        }
        try {
            switch (select()) {
                case JAVAC -> compiled = DynamicCheckCompiler.compile(rule.source());
                case ECJ -> compiled = EcjSourceCompiler.compile(rule.source(), DynamicClasspath.runtime(),
                        Path.of(System.getProperty("java.io.tmpdir")));
                case NONE -> throw new RuleException("No Java compiler is available in the EDT runtime; "
                        + "install a JDK with jdk.compiler or restore the ECJ batch compiler bundle");
            }
        } catch (DynamicCheckCompiler.CompileException failure) {
            throw new RuleException("Rule " + rule.code() + " does not compile", failure.diagnostics());
        }
        DynamicCheckCache.store(key, compiled);
        DynamicCheckCache.prune(64);
        try {
            return CheckLogicLoader.instantiate(compiled, parent);
        } catch (CheckLogicLoader.InvalidLogicException failure) {
            throw new RuleException("Rule " + rule.code() + " failed verification: " + failure.getMessage());
        }
    }
}
