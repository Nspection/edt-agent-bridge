// SPDX-License-Identifier: AGPL-3.0-only
package com.codepilot1c.core.edt.development.dynamic;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import com.google.gson.*;
import com.google.gson.reflect.TypeToken;

/**
 * Storage of the workspace-wide dynamic check definitions.
 *
 * <p>The file format stays the plain JSON array written by earlier Bridge builds, so definitions,
 * codes and project settings survive a Bridge update. Parsing is element-local: a definition that
 * cannot be deserialized or validated becomes a recorded problem while every other definition keeps
 * working. A completely unreadable file is also a problem, not a failure, so the management actions
 * ({@code rule_*}) stay available and no definition is lost on disk.</p>
 */
public final class DynamicRuleStore {
    private static final Gson JSON = new GsonBuilder().disableHtmlEscaping().create();
    private static final TypeToken<DynamicRule> RULE = new TypeToken<>() {};

    private DynamicRuleStore() {}

    /**
     * @param rules valid definitions by code, in file order
     * @param problems diagnostics by rule code or by the reserved {@code "#file"} key
     * @param duplicates codes that appeared more than once; the first definition wins
     */
    public record Loaded(Map<String, DynamicRule> rules, Map<String, String> problems, Set<String> duplicates) {}

    public static Loaded parse(String json) {
        var rules = new LinkedHashMap<String, DynamicRule>();
        var problems = new LinkedHashMap<String, String>();
        var duplicates = new LinkedHashSet<String>();
        if (json == null || json.isBlank()) return new Loaded(rules, problems, duplicates);
        JsonElement root;
        try {
            root = JsonParser.parseString(json);
        } catch (RuntimeException error) {
            problems.put("#file", "dynamic-checks.json is not valid JSON: " + shortMessage(error));
            return new Loaded(rules, problems, duplicates);
        }
        if (!root.isJsonArray()) {
            problems.put("#file", "dynamic-checks.json must contain a JSON array of rule definitions");
            return new Loaded(rules, problems, duplicates);
        }
        int index = 0;
        for (JsonElement element : root.getAsJsonArray()) {
            String fallbackCode = "#" + index++;
            String code = fallbackCode;
            try {
                if (!element.isJsonObject()) throw new IllegalArgumentException("Rule definition is not a JSON object");
                JsonObject object = element.getAsJsonObject();
                if (object.has("code") && object.get("code").isJsonPrimitive()) code = object.get("code").getAsString();
                DynamicRule rule = JSON.fromJson(object, RULE.getType());
                if (rule == null) throw new IllegalArgumentException("Empty rule definition");
                rule.validate();
                if (rules.containsKey(rule.code())) {
                    duplicates.add(rule.code());
                    problems.put(rule.code(), "Duplicate rule code in dynamic-checks.json; the first definition is used");
                    continue;
                }
                rules.put(rule.code(), rule);
            } catch (RuntimeException error) {
                problems.put(code, "Cannot read rule definition: " + shortMessage(error));
            }
        }
        return new Loaded(rules, problems, duplicates);
    }

    public static String serialize(Collection<DynamicRule> rules) {
        var array = new JsonArray();
        for (DynamicRule rule : rules) array.add(JSON.toJsonTree(rule, RULE.getType()));
        return JSON.toJson(array);
    }

    /** Atomic replacement: a reader never observes a partially written definition file. */
    public static void save(Path target, Collection<DynamicRule> rules) throws IOException {
        save(target, rules, null);
    }

    /**
     * Atomic replacement that keeps unreadable previous content.
     *
     * <p>When the current file could not be fully read ({@code previousProblem} is not empty), the file
     * is copied to {@code dynamic-checks.json.corrupt-<millis>} before the rewrite. Definitions that
     * could not be parsed are therefore never lost silently; the returned path is the backup or
     * {@code null}.</p>
     */
    public static Path save(Path target, Collection<DynamicRule> rules, String previousProblem) throws IOException {
        Path parent = target.toAbsolutePath().getParent();
        if (parent == null) parent = Path.of(".").toAbsolutePath();
        Files.createDirectories(parent);
        Path backup = null;
        if (previousProblem != null && !previousProblem.isBlank() && Files.isRegularFile(target)) {
            backup = target.resolveSibling(target.getFileName() + ".corrupt-" + System.currentTimeMillis());
            Files.copy(target, backup);
        }
        Path tmp = Files.createTempFile(parent, "dynamic-checks-", ".tmp");
        try {
            Files.writeString(tmp, serialize(rules), StandardCharsets.UTF_8);
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(tmp);
        }
        return backup;
    }

    /** Removes corrupt copies of the previous EDT session; returns the deleted paths. */
    public static List<String> cleanupBackups(Path target) {
        var deleted = new ArrayList<String>();
        Path parent = target.toAbsolutePath().getParent();
        if (parent == null || !Files.isDirectory(parent)) return deleted;
        String prefix = target.getFileName().toString() + ".corrupt-";
        try (var files = Files.list(parent)) {
            for (Path candidate : files.toList()) {
                if (!candidate.getFileName().toString().startsWith(prefix)) continue;
                try {
                    Files.deleteIfExists(candidate);
                    deleted.add(candidate.toString());
                } catch (IOException busy) {
                    // A stale copy that cannot be removed must not block EDT startup.
                }
            }
        } catch (IOException unreadable) {
            return deleted;
        }
        return deleted;
    }

    private static String shortMessage(Throwable error) {
        String message = error.getMessage();
        return message == null || message.isBlank() ? error.getClass().getSimpleName() : message;
    }
}
