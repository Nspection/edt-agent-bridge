// SPDX-License-Identifier: AGPL-3.0-only
package com.codepilot1c.core.evaluation.trace;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import com.google.gson.JsonParser;
import org.eclipse.core.runtime.preferences.InstanceScope;
import com.codepilot1c.core.internal.VibeCorePlugin;

/** One writer per workspace. Account UTF-8 bytes, including line endings, across sessions. */
public final class TraceStorage {
    public static final String LIMIT = "codepilot1c.agent.trace.maxMiB";
    public static final String CONTENT = "codepilot1c.agent.trace.mcpContent";
    private static final Set<String> FILES = Set.of("mcp.jsonl","tools.jsonl","events.jsonl","llm.jsonl");
    private static final Set<String> FIELDS = Set.of("method","tool_name","duration_ms","permission_decision",
            "success","result_type","transport","request_count","protocol_version");
    private static final Map<Path,Long> sizes = new LinkedHashMap<>();
    private static volatile boolean warming;
    private static Path indexed;
    private static long total;
    private TraceStorage() {}

    private static String setting(String key, String fallback) {
        String override = System.getProperty(key);
        if (override != null) return override;
        try {
            if (VibeCorePlugin.getDefault() != null)
                return InstanceScope.INSTANCE.getNode(VibeCorePlugin.PLUGIN_ID).get(key,fallback);
        } catch (RuntimeException | LinkageError unavailable) { /* standalone or stopping */ }
        return fallback;
    }

    public static int maxMiB() {
        try {
            int n = Integer.parseInt(setting(LIMIT,"64").trim());
            if (n > 0 && n <= 65536) return n;
        } catch (NumberFormatException invalid) { /* use default */ }
        return 64;
    }

    public static boolean content() { return Boolean.parseBoolean(setting(CONTENT,"false")); }

    public static void save(int limit, boolean content) throws Exception {
        var prefs = InstanceScope.INSTANCE.getNode(VibeCorePlugin.PLUGIN_ID);
        if (System.getProperty(LIMIT) == null) prefs.putInt(LIMIT,limit);
        if (System.getProperty(CONTENT) == null) prefs.putBoolean(CONTENT,content);
        prefs.flush();
    }

    static TraceEvent metadata(TraceEvent event) {
        if (event == null || content()) return event;
        Map<String,Object> fields = new LinkedHashMap<>();
        for (String key : FIELDS) {
            Object value = event.data().get(key);
            if (value instanceof Number || value instanceof Boolean || value instanceof String text && text.length() <= 160)
                fields.put(key,value);
        }
        fields.put("content_omitted",true);
        return new TraceEvent(event.eventId(),event.parentEventId(),event.runId(),event.sessionId(),
                event.channel(),event.type(),event.timestamp(),fields);
    }

    private static boolean directory(Path path) throws IOException {
        if (!Files.isDirectory(path,LinkOption.NOFOLLOW_LINKS)) return false;
        var attrs = Files.readAttributes(path,BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
        return !attrs.isOther() && path.toRealPath().equals(path);
    }

    private static boolean owned(Path run) {
        String id = run.getFileName().toString();
        if (!id.matches("run-[0-9a-f]{8}")) return false;
        Path file = run.resolve("run.json");
        try {
            if (!directory(run) || !Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS) || Files.size(file)>65536)
                return false;
            var header = JsonParser.parseString(Files.readString(file)).getAsJsonObject();
            return id.equals(header.get("runId").getAsString()) && header.has("startedAt")
                    && "mcp_host".equals(header.get("traceKind").getAsString());
        } catch (IOException | RuntimeException invalid) { return false; }
    }

    /** A cold workspace may contain thousands of runs. Never hold up the HTTP handshake for them. */
    public static void warmUp() {
        try {
            if (!AgentTraceSession.isTracingEnabled() || VibeCorePlugin.getDefault() == null) return;
            Path root = ArtifactLayout.resolveRootDirectory().resolve("runs").toAbsolutePath().normalize();
            if (!directory(root)) return;
            synchronized (TraceStorage.class) {
                if (warming || root.equals(indexed)) return;
                Thread worker = new Thread(() -> {
                    synchronized (TraceStorage.class) {
                        try {
                            scan(root);
                            reserve(0, maxMiB() * 1024L * 1024);
                        } catch (IOException | RuntimeException ignored) {
                            indexed = null;
                        } finally {
                            warming = false;
                        }
                    }
                }, "Bridge trace inventory");
                worker.setDaemon(true);
                warming = true;
                try { worker.start(); } catch (RuntimeException failed) { warming = false; }
            }
        } catch (IOException | RuntimeException | LinkageError unavailable) {
            // Logging must not affect MCP availability.
        }
    }

    private static void scan(Path root) throws IOException {
        indexed = null;
        total = 0;
        sizes.clear();
        var found = new ArrayList<Path>();
        try (var runs = Files.newDirectoryStream(root,"run-*")) {
            for (var run : runs) if (owned(run)) for (String name : FILES) {
                Path file = run.resolve(name);
                if (Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS)) found.add(file);
            }
        }
        found.sort(Comparator.comparingLong(p -> p.toFile().lastModified()));
        for (Path p : found) {
            long length = Files.size(p);
            total += length;
            sizes.put(p,length);
        }
        indexed = root;
    }

    // Evict full files only. Never cut JSON in the middle, remove a run folder or touch artifacts.
    static void append(Path path, byte[] line) throws IOException {
        if (warming) return;
        appendLocked(path,line);
    }

    private static synchronized void appendLocked(Path path, byte[] line) throws IOException {
        path = path.toAbsolutePath().normalize();
        Path run = path.getParent(), root = run.getParent();
        if (!directory(root) || !directory(run) || !FILES.contains(path.getFileName().toString())) return;
        if (Files.exists(path, LinkOption.NOFOLLOW_LINKS) && !Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS)) return;
        long limit = maxMiB() * 1024L * 1024;
        try {
            if (!root.equals(indexed)) scan(root);
            long next = line.length <= limit ? line.length : 0;
            reserve(next,limit);
            if (next == 0 || total + next > limit) return;
            Files.write(path,line,StandardOpenOption.CREATE,StandardOpenOption.APPEND,LinkOption.NOFOLLOW_LINKS);
            Long previous = sizes.remove(path);
            total -= previous == null ? 0 : previous;
            long actual = Files.size(path);
            if (ownedName(run)) {
                sizes.put(path,actual);
                total += actual;
            }
        } catch (IOException | RuntimeException error) {
            indexed = null;
            throw error;
        }
    }
    private static void reserve(long next,long limit) throws IOException {
        var it = sizes.entrySet().iterator();
        while (total + next > limit && it.hasNext()) {
            var entry = it.next();
            var file = entry.getKey();
            // An unreadable header does not mean the bytes have gone away.
            if (!Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) {
                if (!owned(file.getParent()) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) continue;
                try {
                    Files.delete(file);
                } catch (IOException | SecurityException locked) {
                    continue;
                }
            }
            total -= entry.getValue();
            it.remove();
        }
    }

    private static boolean ownedName(Path run) {
        return run.getFileName().toString().matches("run-[0-9a-f]{8}");
    }
}
