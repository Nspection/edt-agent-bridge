// SPDX-License-Identifier: AGPL-3.0-only
package com.codepilot1c.core.edt.development.dynamic;

import java.io.File;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.ArrayList;
import java.util.List;
import org.eclipse.core.runtime.Platform;

/**
 * Class path of the running 1C:EDT installation for compiling dynamic checks.
 *
 * <p>Bridge does not own a class path of its own: the EDT model bundles are loaded by OSGi. The
 * installation descriptor {@code configuration/org.eclipse.equinox.simpleconfigurator/bundles.info}
 * maps every installed bundle to its jar on disk, which is exactly the code the running EDT loads.
 * Using those files keeps compilation independent of Bridge internals and of the Bridge bundle
 * version, so check logic survives Bridge updates.</p>
 *
 * <p>Returns an empty list when the descriptor cannot be read; the compiler then reports a clear
 * diagnostic for the rule instead of failing Bridge startup.</p>
 */
public final class DynamicClasspath {
    private DynamicClasspath() {}

    /** Jars and directories of the running installation, in installation order. */
    public static List<String> entries() {
        var entries = new ArrayList<String>();
        try {
            var configuration = Platform.getConfigurationLocation();
            if (configuration != null && configuration.getURL() != null) {
                Path directory = Path.of(configuration.getURL().toURI());
                Path info = directory.resolve("org.eclipse.equinox.simpleconfigurator/bundles.info");
                if (Files.isRegularFile(info)) {
                    for (String line : Files.readAllLines(info, StandardCharsets.UTF_8)) {
                        String entry = entry(directory, line);
                        if (entry != null && !entries.contains(entry)) entries.add(entry);
                    }
                }
            }
        } catch (RuntimeException | LinkageError | java.net.URISyntaxException | java.io.IOException unavailable) {
            // An unreadable descriptor is reported through the per-rule compilation diagnostics.
        }
        return entries;
    }

    /** Extends the class path with one file, used by tests and by the ECJ fallback. */
    public static List<String> with(List<String> entries, String extra) {
        if (extra == null || extra.isBlank() || entries.contains(extra)) return entries;
        var extended = new ArrayList<>(entries);
        extended.add(extra);
        return extended;
    }

    private static String entry(Path directory, String line) {
        if (line == null || line.isBlank() || line.startsWith("#")) return null;
        String[] parts = line.split(",");
        if (parts.length < 3) return null;
        String location = parts[2].trim();
        try {
            Path path = location.startsWith("file:") ? Path.of(URI.create(location)) : directory.resolve(location);
            if (!Files.exists(path)) return null;
            return path.toAbsolutePath().toString();
        } catch (IllegalArgumentException malformed) {
            return null;
        }
    }

    /** Own bundle location, so the Bridge SPI is always resolvable even with an incomplete descriptor. */
    public static String ownBundle() {
        try {
            var bundle = Platform.getBundle("com.codepilot1c.core");
            if (bundle == null) return null;
            var entry = bundle.getEntry("/");
            if (entry == null) return null;
            String text = entry.toExternalForm();
            if (text.startsWith("jar:")) text = text.substring("jar:".length());
            int separator = text.indexOf("!/");
            if (separator > 0) text = text.substring(0, separator);
            Path path = Path.of(URI.create(text));
            return Files.exists(path) ? path.toAbsolutePath().toString() : null;
        } catch (RuntimeException | LinkageError unavailable) {
            return null;
        }
    }

    /**
     * Class path used by Bridge: installation bundles, the Bridge bundle itself and, when the
     * installation descriptor is unreadable (plain JUnit), the process class path.
     */
    public static List<String> runtime() {
        var entries = entries();
        String own = ownBundle();
        if (own != null) entries = with(entries, own);
        if (entries.isEmpty()) {
            String process = System.getProperty("java.class.path");
            if (process != null && !process.isBlank()) entries = List.of(process);
        }
        return entries;
    }
}
