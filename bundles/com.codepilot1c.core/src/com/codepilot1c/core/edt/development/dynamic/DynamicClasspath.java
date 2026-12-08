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
 * maps every installed bundle to its location, which is exactly the code the running EDT loads.
 * Using those files keeps compilation independent of Bridge internals and of the Bridge bundle
 * version, so check logic survives Bridge updates.</p>
 *
 * <p>Equinox resolves a relative bundle location against the <b>installation</b> directory, not
 * against {@code configuration} (see {@code tools/edt_bundle_locations.py}). Installations created by
 * the 1C installer use only relative locations such as
 * {@code ../../../../../../../.p2/pool/plugins/bcpg_1.77.0.jar}, so the installation directory is the
 * base for plain relative paths, {@code reference:file:...} and relative {@code file:...} URIs.
 * Absolute {@code file:} URIs and absolute paths are accepted as they are.</p>
 *
 * <p>{@link #problem()} explains an empty result: a missing or unreadable descriptor, or a descriptor
 * whose entries do not exist relative to the installation.</p>
 */
public final class DynamicClasspath {
    private static final String DESCRIPTOR = "org.eclipse.equinox.simpleconfigurator/bundles.info";
    private static final String REFERENCE = "reference:";
    private static final java.util.Map<Path,String> candidateLabels = new java.util.LinkedHashMap<>();
    private static volatile String problem = "Class path was not resolved";
    private static volatile String source = "unknown";
    private static volatile Path installBase;
    private static volatile int unresolvedCount;

    private DynamicClasspath() {}

    /** Jars and directories of the running installation, in installation order. */
    public static List<String> entries() {
        Path configuration = configuration();
        for (Path candidate : candidateInstalls(configuration)) {
            Resolution resolution = resolve(candidate, configuration);
            if (!resolution.entries().isEmpty()) {
                installBase = candidate;
                source = label(candidate);
                unresolvedCount = resolution.unresolved();
                problem = unresolvedCount > 0
                        ? unresolvedCount + " bundle descriptor entries were not resolved relative to "
                                + candidate.toAbsolutePath()
                        : null;
                return resolution.entries();
            }
        }
        installBase = null;
        source = "unknown";
        unresolvedCount = 0;
        return List.of();
    }

    /** Outcome of one descriptor resolution: existing class path entries and skipped descriptor lines. */
    public record Resolution(List<String> entries, int unresolved) {}

    /** Testable form: resolves the descriptor of one installation/configuration pair. */
    static List<String> entries(Path install, Path configuration) {
        problem = null;
        Resolution resolution = resolve(install, configuration);
        unresolvedCount = resolution.unresolved();
        if (resolution.entries().isEmpty()) {
            if (problem == null) problem = "No bundle files of the EDT installation exist relative to " + install
                    + " (descriptor " + configuration + ")";
        } else if (resolution.unresolved() > 0) {
            problem = resolution.unresolved() + " bundle descriptor entries were not resolved relative to " + install;
        } else {
            problem = null;
        }
        installBase = resolution.entries().isEmpty() ? null : install;
        return resolution.entries();
    }

    /** Resolves a descriptor without side effects; never throws. */
    public static Resolution resolve(Path install, Path configuration) {
        problem = null;
        var entries = new ArrayList<String>();
        if (install == null || configuration == null) {
            problem = "EDT installation or configuration location is unavailable";
            return new Resolution(entries, 0);
        }
        Path descriptor = configuration.resolve(DESCRIPTOR);
        if (!Files.isRegularFile(descriptor)) {
            problem = "EDT bundles descriptor is missing: " + descriptor;
            return new Resolution(entries, 0);
        }
        int unresolved = 0;
        try {
            for (String line : Files.readAllLines(descriptor, StandardCharsets.UTF_8)) {
                if (line == null || line.isBlank() || line.startsWith("#")) continue;
                String[] parts = line.split(",");
                if (parts.length < 3) continue;
                Resolution2 location = resolveLocation(install, parts[2].trim());
                if (location.status() == Status.MISSING) unresolved++;
                if (location.status() == Status.RESOLVED && !entries.contains(location.path()))
                    entries.add(location.path());
            }
        } catch (java.io.IOException | RuntimeException unreadable) {
            problem = "EDT bundles descriptor cannot be read: " + descriptor + ": " + unreadable;
            return new Resolution(entries, unresolved);
        }
        return new Resolution(entries, unresolved);
    }

    private enum Status {
        RESOLVED, MISSING, IGNORED
    }

    private record Resolution2(Status status, String path) {}

    /**
     * Candidate installation directories, most reliable first. Equinox keeps {@code osgi.install.area}
     * in framework properties, which are not guaranteed to be system properties, and
     * {@code Platform.getInstallLocation()} is unavailable on some launchers; the launcher jar location
     * and the configuration parent are the fallbacks. The first candidate that resolves descriptor
     * entries wins, so a wrong guess cannot silently produce an empty class path.
     */
    static List<Path> candidateInstalls(Path configuration) {
        var candidates = new ArrayList<Path>();
        add(candidates, fileLocation(System.getProperty("osgi.install.area")), "osgi.install.area");
        try {
            var location = Platform.getInstallLocation();
            if (location != null && location.getURL() != null)
                add(candidates, Path.of(location.getURL().toURI()), "install.location");
        } catch (RuntimeException | java.net.URISyntaxException | LinkageError unavailable) {
            // Next candidate.
        }
        add(candidates, fromLauncher(System.getProperty("java.class.path", "")), "launcher.plugins");
        try {
            var launcher = Platform.getBundle("org.eclipse.equinox.launcher");
            if (launcher != null && launcher.getEntry("/") != null) {
                String text = launcher.getEntry("/").toExternalForm();
                if (text.startsWith("jar:")) text = text.substring("jar:".length());
                int separator = text.indexOf("!/");
                if (separator > 0) text = text.substring(0, separator);
                if (!text.regionMatches(true, 0, "file:", 0, "file:".length())) text = "file:" + text;
                add(candidates, fromLauncher(text), "launcher.bundle");
            }
        } catch (RuntimeException | LinkageError unavailable) {
            // Next candidate.
        }
        if (configuration != null) add(candidates, configuration.getParent(), "configuration.parent");
        return candidates;
    }

    private static void add(List<Path> candidates, Path candidate) {
        add(candidates, candidate, "install");
    }

    static void add(List<Path> candidates, Path candidate, String label) {
        if (candidate == null) return;
        Path normalized = candidate.toAbsolutePath().normalize();
        if (Files.isDirectory(normalized) && !candidates.contains(normalized)) {
            candidates.add(normalized);
            candidateLabels.putIfAbsent(normalized, label);
        }
    }

    /** Install directory derived from a launcher jar under {@code <install>/plugins/}. */
    static Path fromLauncher(String classPath) {
        for (String part : String.valueOf(classPath).split(java.util.regex.Pattern.quote(File.pathSeparator))) {
            String value = part.trim();
            if (!value.contains("org.eclipse.equinox.launcher") || !value.endsWith(".jar")) continue;
            try {
                String plain = value.regionMatches(true, 0, "file:", 0, "file:".length())
                        ? Path.of(URI.create(value)).toString() : value;
                Path plugins = Path.of(plain).getParent();
                if (plugins != null && plugins.getFileName() != null
                        && "plugins".equals(plugins.getFileName().toString()) && plugins.getParent() != null)
                    return plugins.getParent();
            } catch (IllegalArgumentException malformed) {
                // Next class path entry.
            }
        }
        return null;
    }

    private static String label(Path install) {
        String name = candidateLabels.get(install);
        return name == null ? install.toString() : name;
    }

    /** Resolves one descriptor line; {@code null} when the entry is malformed or does not exist. */
    static String entry(Path install, String line) {
        if (line == null || line.isBlank() || line.startsWith("#")) return null;
        String[] parts = line.split(",");
        if (parts.length < 3) return null;
        return location(install, parts[2].trim());
    }

    static String location(Path install, String value) {
        Resolution2 resolved = resolveLocation(install, value);
        return resolved.status() == Status.RESOLVED ? resolved.path() : null;
    }

    private static Resolution2 resolveLocation(Path install, String value) {
        if (value == null || value.isBlank()) return new Resolution2(Status.IGNORED, null);
        if (value.startsWith(REFERENCE)) value = value.substring(REFERENCE.length()).trim();
        if (value.isBlank() || value.startsWith("platform:")) return new Resolution2(Status.IGNORED, null);
        try {
            Path candidate;
            if (value.regionMatches(true, 0, "file:", 0, "file:".length())) {
                String rest = value.substring("file:".length());
                if (isAbsolutePath(rest)) {
                    candidate = Path.of(URI.create(value));
                } else {
                    candidate = install.resolve(rest);
                }
            } else {
                Path raw = Path.of(value);
                candidate = raw.isAbsolute() ? raw : install.resolve(raw);
            }
            candidate = candidate.normalize();
            return Files.exists(candidate)
                    ? new Resolution2(Status.RESOLVED, candidate.toAbsolutePath().toString())
                    : new Resolution2(Status.MISSING, null);
        } catch (IllegalArgumentException malformed) {
            return new Resolution2(Status.MISSING, null);
        }
    }

    private static boolean isAbsolutePath(String value) {
        return value.startsWith("/") || value.startsWith("\\\\") || value.matches("^[A-Za-z]:[\\\\/].*");
    }

    /** Installation directory that actually resolved the descriptor, for diagnostics. */
    public static Path install() {
        return installBase;
    }

    /** Descriptor entries that could not be resolved by the winning installation. */
    public static int unresolved() {
        return unresolvedCount;
    }

    /** Which source produced the resolved installation directory. */
    public static String installSource() {
        return source;
    }

    private static Path fileLocation(String value) {
        if (value == null || value.isBlank()) return null;
        try {
            if (value.regionMatches(true, 0, "file:", 0, "file:".length()))
                return Path.of(URI.create(value)).toAbsolutePath().normalize();
            return Path.of(value).toAbsolutePath().normalize();
        } catch (IllegalArgumentException malformed) {
            return null;
        }
    }

    /** Configuration directory of the running EDT (the descriptor lives here). */
    public static Path configuration() {
        try {
            var location = Platform.getConfigurationLocation();
            if (location != null && location.getURL() != null) return Path.of(location.getURL().toURI());
        } catch (RuntimeException | java.net.URISyntaxException | LinkageError unavailable) {
            // The caller reports the missing class path.
        }
        return null;
    }

    /** Explains the last {@link #entries()} result; {@code null} when it was complete. */
    public static String problem() {
        return problem;
    }

    /** Extends the class path with one file, used by the Bridge bundle itself and by tests. */
    public static List<String> with(List<String> entries, String extra) {
        if (extra == null || extra.isBlank() || entries.contains(extra)) return entries;
        var extended = new ArrayList<>(entries);
        extended.add(extra);
        return extended;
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
     * Class path used by Bridge: installation bundles plus the Bridge bundle itself. When the
     * installation descriptor yields nothing (plain JUnit outside OSGi), the process class path is used
     * and {@link #problem()} keeps the installation diagnostic for rule_status.
     */
    public static List<String> runtime() {
        var installed = entries();
        var entries = installed;
        String own = ownBundle();
        if (own != null) entries = with(entries, own);
        if (installed.isEmpty() && own == null) {
            // Plain JUnit outside OSGi: the installation descriptor does not exist there.
            String process = System.getProperty("java.class.path");
            if (process != null && !process.isBlank()) entries = with(entries, process);
        }
        return entries;
    }
}
