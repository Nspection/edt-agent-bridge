// SPDX-License-Identifier: AGPL-3.0-only
package com.codepilot1c.core.edt.development.dynamic;

import java.util.Locale;
import java.util.Set;

/**
 * Persisted definition of one dynamic EDT check.
 *
 * <p>The record is the storage contract of {@code dynamic-checks.json} in the Bridge workspace state.
 * It is deliberately independent of the Eclipse runtime so that migration, validation and isolation
 * behaviour can be unit tested. Fields added for issue #143 are optional: a definition written by an
 * earlier Bridge build ({@code code}, {@code description}, {@code message}, {@code kind},
 * {@code objectType}, {@code value}) deserializes with {@code null} in the new fields and keeps the
 * former behaviour.</p>
 *
 * @param kind {@code metadata_name_prefix}, {@code bsl_method_call} (built-in, no compilation) or
 *        {@code java_source} (compiled check logic from {@link #source()})
 * @param objectType top-level metadata type of {@code metadata_name_prefix}
 * @param value comparison value of the two built-in kinds
 * @param severity declared default severity, {@code null} means {@code MINOR}
 * @param issueType declared EDT issue type, {@code null} means {@code CODE_STYLE}
 * @param target object selection of a compiled check: {@code bsl:<EClass name>} visits BSL nodes of a
 *        module, {@code metadata:<MdClass EClass name>} visits top-level metadata objects
 * @param source Java source of a compiled check, package {@code bridge.dynamic.checks}, class
 *        {@code Logic}
 */
public record DynamicRule(String code, String description, String message, String kind, String objectType,
        String value, String severity, String issueType, String target, String source) {
    public static final String KIND_METADATA_PREFIX = "metadata_name_prefix";
    public static final String KIND_BSL_METHOD_CALL = "bsl_method_call";
    public static final String KIND_JAVA_SOURCE = "java_source";
    public static final Set<String> KINDS = Set.of(KIND_METADATA_PREFIX, KIND_BSL_METHOD_CALL, KIND_JAVA_SOURCE);
    public static final Set<String> SEVERITIES = Set.of("BLOCKER", "CRITICAL", "MAJOR", "MINOR", "TRIVIAL");
    public static final Set<String> ISSUE_TYPES = Set.of("ERROR", "WARNING", "SECURITY", "PERFORMANCE", "PORTABILITY",
            "LIBRARY_DEVELOPMENT_AND_USAGE", "CODE_STYLE", "UI_STYLE", "SPELLING", "CRITICAL_DATA_INTEGRITY");
    public static final String SOURCE_PACKAGE = "bridge.dynamic.checks";
    public static final String SOURCE_CLASS = "Logic";
    public static final String SOURCE_CLASS_NAME = SOURCE_PACKAGE + "." + SOURCE_CLASS;
    public static final int MAX_SOURCE_LENGTH = 200_000;

    /** Storage-compatible constructor of the two built-in kinds. */
    public DynamicRule(String code, String description, String message, String kind, String objectType, String value) {
        this(code, description, message, kind, objectType, value, null, null, null, null);
    }

    public boolean isSourceKind() {
        return KIND_JAVA_SOURCE.equals(kind);
    }

    /** Copy without the stored source, for {@code rule_status} responses that must not leak logic. */
    public DynamicRule redacted() {
        if (source == null) return this;
        return new DynamicRule(code, description, message, kind, objectType, value, severity, issueType, target, null);
    }

    /** Declared default severity name; {@code MINOR} when the definition does not declare one. */
    public String severityName() {
        return severity == null ? "MINOR" : severity;
    }

    /** Declared EDT issue type name; {@code CODE_STYLE} when the definition does not declare one. */
    public String issueTypeName() {
        return issueType == null ? "CODE_STYLE" : issueType;
    }

    /**
     * Structural validation shared by {@code rule_create}, {@code rule_update} and startup restore.
     * Behaviour that needs EDT classes (metadata EClass resolution, target EClass resolution) is
     * validated where the model is available; this method only checks the storage contract.
     */
    public void validate() {
        if (code == null || !code.matches("[A-Za-z][A-Za-z0-9_.-]{0,79}"))
            throw new IllegalArgumentException("Invalid rule code");
        for (String text : new String[]{description, message})
            requireText(text);
        if (kind == null || !KINDS.contains(kind))
            throw new IllegalArgumentException("Unsupported rule kind: " + kind);
        if (severity != null && !SEVERITIES.contains(severity))
            throw new IllegalArgumentException("Unsupported severity: " + severity);
        if (issueType != null && !ISSUE_TYPES.contains(issueType))
            throw new IllegalArgumentException("Unsupported issue type: " + issueType);
        if (KIND_JAVA_SOURCE.equals(kind)) {
            if (objectType != null || value != null)
                throw new IllegalArgumentException("A java_source rule declares target and source, not object_type or value");
            requireTarget(target);
            requireSource(source);
        } else {
            requireText(value);
            if (target != null || source != null)
                throw new IllegalArgumentException("The built-in kinds do not accept target or source");
            if (KIND_BSL_METHOD_CALL.equals(kind)) {
                if (objectType != null)
                    throw new IllegalArgumentException("bsl_method_call does not accept object_type");
            } else if (objectType == null || !objectType.matches("[A-Z][A-Za-z0-9]{0,63}")) {
                throw new IllegalArgumentException("metadata_name_prefix requires a top-level metadata object_type");
            }
        }
    }

    private static void requireText(String value) {
        if (value == null || value.isBlank() || value.length() > 2000)
            throw new IllegalArgumentException("Rule text and comparison value must contain 1..2000 characters");
    }

    private static void requireTarget(String target) {
        if (target == null || !target.matches("(bsl|metadata):[A-Z][A-Za-z0-9]{0,63}"))
            throw new IllegalArgumentException("A java_source rule target must be bsl:<EClass> or metadata:<EClass>");
    }

    private static void requireSource(String source) {
        if (source == null || source.isBlank() || source.length() > MAX_SOURCE_LENGTH)
            throw new IllegalArgumentException("Rule source must contain 1.." + MAX_SOURCE_LENGTH + " characters");
        String normalized = source.replace("\r\n", "\n");
        if (!normalized.contains("package " + SOURCE_PACKAGE + ";"))
            throw new IllegalArgumentException("Rule source must declare package " + SOURCE_PACKAGE);
        if (!normalized.contains("class " + SOURCE_CLASS))
            throw new IllegalArgumentException("Rule source must declare class " + SOURCE_CLASS);
    }

    /** Target part before the colon: {@code bsl} or {@code metadata}. */
    public String targetScope() {
        return target == null ? null : target.substring(0, target.indexOf(':'));
    }

    /** Target part after the colon: the EDT EClass name to select. */
    public String targetClass() {
        return target == null ? null : target.substring(target.indexOf(':') + 1);
    }

    public String normalizedSeverity() {
        return severityName().toUpperCase(Locale.ROOT);
    }
}
