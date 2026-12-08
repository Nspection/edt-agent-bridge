// SPDX-License-Identifier: AGPL-3.0-only
package com.codepilot1c.core.edt.development.dynamic;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import com.codepilot1c.core.internal.VibeCorePlugin;

/**
 * Compiled-class cache of dynamic checks in the Bridge workspace state.
 *
 * <p>Compilation is the expensive part of rule registration (several seconds per rule with the full
 * EDT class path). Compiled classes are stored by {@code source_sha256}, SPI revision and compiler, so
 * a restart or a second project does not pay the cost again. The cache never replaces validation: a
 * stale or unreadable entry falls back to a fresh compilation.</p>
 */
final class DynamicCheckCache {
    private static final String DIRECTORY = "dynamic-checks-classes";
    private static final String ENTRY = "classes";
    private static final String MARKER = "complete";

    private DynamicCheckCache() {}

    /** Cache key: source, SPI revision and compiler all invalidate the entry. */
    static String key(String source, String compiler) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            String material = source + "\n|spi=" + com.codepilot1c.core.edt.development.dynamic.spi.CheckLogic.SPI_VERSION
                    + "|compiler=" + compiler;
            if ("ecj".equals(compiler)) {
                // Discard classes compiled before ECJ explicitly decoded its UTF-8 sources.
                material += "|encoding=UTF-8";
            }
            return HexFormat.of().formatHex(digest.digest(material.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException unavailable) {
            return null;
        }
    }

    static Path directory() {
        String override = System.getProperty("codepilot.dynamic.checks.cacheDir");
        if (override != null && !override.isBlank()) return Path.of(override);
        try {
            var plugin = VibeCorePlugin.getDefault();
            if (plugin == null) return null;
            return plugin.getStateLocation().toFile().toPath().resolve(DIRECTORY);
        } catch (RuntimeException | LinkageError unavailable) {
            return null;
        }
    }

    /** Cached classes for the key; {@code null} when absent, unreadable or incomplete. */
    static DynamicCheckCompiler.Compiled load(String key) {
        if (key == null) return null;
        Path root = directory();
        if (root == null) return null;
        Path entry = root.resolve(key);
        if (!Files.isRegularFile(entry.resolve(MARKER))) return null;
        var classes = new LinkedHashMap<String, byte[]>();
        try (var files = Files.walk(entry.resolve(ENTRY))) {
            for (Path file : files.filter(path -> path.toString().endsWith(".class")).toList()) {
                String name = entry.resolve(ENTRY).relativize(file).toString().replace('\\', '/');
                classes.put(name.substring(0, name.length() - ".class".length()).replace('/', '.'), Files.readAllBytes(file));
            }
        } catch (IOException | RuntimeException unreadable) {
            return null;
        }
        if (!classes.containsKey(DynamicRule.SOURCE_CLASS_NAME)) return null;
        return new DynamicCheckCompiler.Compiled(classes);
    }

    /** Stores compiled classes; a partial entry is never marked complete. */
    static void store(String key, DynamicCheckCompiler.Compiled compiled) {
        if (key == null || compiled == null) return;
        Path root = directory();
        if (root == null) return;
        Path entry = root.resolve(key);
        try {
            Files.createDirectories(entry.resolve(ENTRY));
            for (Map.Entry<String, byte[]> type : compiled.classes().entrySet()) {
                Path file = entry.resolve(ENTRY).resolve(type.getKey().replace('.', '/') + ".class");
                Files.createDirectories(file.getParent());
                Files.write(file, type.getValue());
            }
            Files.writeString(entry.resolve(MARKER), String.valueOf(System.currentTimeMillis()),
                    StandardCharsets.UTF_8);
        } catch (IOException | RuntimeException unwritable) {
            // A cache that cannot be written must not fail rule registration.
        }
    }

    /** Keeps at most {@code keep} entries, newest first; returns how many were removed. */
    static int prune(int keep) {
        Path root = directory();
        if (root == null || !Files.isDirectory(root)) return 0;
        int removed = 0;
        try (var entries = Files.list(root)) {
            var sorted = entries.sorted((left, right) -> Long.compare(lastModified(right), lastModified(left))).toList();
            for (int index = keep; index < sorted.size(); index++) {
                deleteTree(sorted.get(index));
                removed++;
            }
        } catch (IOException | RuntimeException unreadable) {
            return removed;
        }
        return removed;
    }

    private static long lastModified(Path path) {
        try {
            return Files.getLastModifiedTime(path).toMillis();
        } catch (IOException unreadable) {
            return 0L;
        }
    }

    private static void deleteTree(Path root) {
        try (var files = Files.walk(root)) {
            for (Path path : files.sorted(java.util.Comparator.reverseOrder()).toList()) {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException busy) {
                    // Best effort cleanup.
                }
            }
        } catch (IOException unavailable) {
            // Best effort cleanup.
        }
    }
}
