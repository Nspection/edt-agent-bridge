// SPDX-License-Identifier: AGPL-3.0-only
package com.codepilot1c.core.edt.development;

import java.awt.Rectangle;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import javax.imageio.ImageIO;
import org.eclipse.core.resources.ResourcesPlugin;
import com.google.gson.reflect.TypeToken;

public final class FormVisualComparison {
    private static final String MANIFEST = "comparison.json";
    private static final Set<Path> ACTIVE = ConcurrentHashMap.newKeySet();
    private static final String PNG_NAME = "[0-9a-f-]{36}-(baseline|candidate|diff)\\.png";
    private static final int SCHEMA = 1;
    private final Path storage;
    private final Capture capture;

    record Context(String clientId, String theme, int scalePercent) {}
    record Scenario(String id, Map<String, Object> source, Rectangle region, String element,
            Integer foreground, int foregroundTolerance, int pixelTolerance, Map<String, Object> expect) {}
    record Frame(Path png, Map<String, Object> identity, Map<String, Object> conditions) {}
    interface NavigationReceipt { void record(Map<String, Object> values) throws Exception; }
    interface Capture { Frame run(String mode, Scenario scenario, Context context, NavigationReceipt receipt) throws Exception; }
    static final class Skipped extends Exception {
        private final String reason;
        private final boolean retrySafe;
        Skipped(String reason) { this(reason, true); }
        Skipped(String reason, boolean retrySafe) {
            super(reason);
            this.reason = reason;
            this.retrySafe = retrySafe;
        }
    }

    FormVisualComparison(Path storage, Capture capture) {
        this.storage = storage.toAbsolutePath().normalize();
        this.capture = capture;
    }

    public static FormVisualComparison workspace() {
        var root = ResourcesPlugin.getWorkspace().getRoot().getLocation().toFile().toPath();
        return new FormVisualComparison(root.resolve(".metadata/.plugins/com.codepilot1c.core/visual-comparisons"),
                new FormVisualCapture()::capture);
    }

    public record Work(String baselineId, String phase, boolean skippedOnly, Context context, Path folder) {}

    /** Validate the whole batch and claim its local directory before queuing any UI work. */
    public Work prepare(Map<String, Object> args) throws Exception {
        String action = required(args, "action", 32);
        String phase = action.equals("baseline") ? "baseline" : "comparison";
        boolean retry = action.equals("retry_skipped");
        String mode;
        String id;
        Path folder;
        Map<String, Object> data;
        if (action.equals("baseline")) {
            fields(args, "action", "mode", "scenarios", "client_id", "theme", "scale_percent");
            mode = required(args, "mode", 16);
            if (!Set.of("testclient", "preview").contains(mode)) throw new IllegalArgumentException("Unknown capture mode");
            var definitions = definitions(args.get("scenarios"), mode);
            context(args, mode);
            id = UUID.randomUUID().toString();
            folder = folder(id);
            directory(storage, true);
            Files.createDirectory(folder);
            data = new LinkedHashMap<>();
            data.put("schema", SCHEMA);
            data.put("mode", mode);
            data.put("scenarios", definitions);
            data.put("baseline", new LinkedHashMap<>());
            data.put("comparison", new LinkedHashMap<>());
        } else {
            fields(args, "action", "baseline_id", "phase", "client_id", "theme", "scale_percent");
            id = required(args, "baseline_id", 36);
            folder = folder(id);
            data = load(folder);
            mode = (String) data.get("mode");
            if (retry) {
                phase = required(args, "phase", 16);
                if (!Set.of("baseline", "comparison").contains(phase)) throw new IllegalArgumentException("Unknown retry phase");
            } else if (!action.equals("compare") || args.containsKey("phase")) {
                throw new IllegalArgumentException("Expected compare or retry_skipped");
            }
        }
        var context = context(args, mode);
        if (!ACTIVE.add(folder)) throw new IllegalStateException("A visual comparison already owns this baseline");
        try {
            if (action.equals("baseline")) save(folder, data);
            else load(folder);
            return new Work(id, phase, retry, context, folder);
        } catch (Exception failure) {
            ACTIVE.remove(folder);
            throw failure;
        }
    }

    public void release(Work work) {
        ACTIVE.remove(work.folder());
    }

    public Map<String, Object> run(Work work, java.util.function.Consumer<Map<String, Object>> progress) throws Exception {
        var folder = work.folder();
        var data = load(folder);
        String mode = (String) data.get("mode");
        var beforeRows = object(data.get("baseline"));
        var rows = object(data.get(work.phase()));
        var cases = definitions(data.get("scenarios"), mode);
        if (work.phase().equals("comparison") && !work.skippedOnly()) {
            rows.entrySet().removeIf(entry -> !blocked(row(entry.getValue())));
            save(folder, data);
        }
        for (var definition : cases) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Visual comparison interrupted");
            var scenario = scenario(definition, mode);
            var previous = row(rows.get(scenario.id()));
            if (work.skippedOnly() && !isSkipped(previous)) continue;
            if (blocked(previous)) continue;
            var baseline = row(beforeRows.get(scenario.id()));
            if (work.phase().equals("comparison") && !"captured".equals(baseline.get("state"))) {
                rows.put(scenario.id(), Map.of("state", "skipped", "reason", "baseline_frame_missing", "retry_safe", true));
                save(folder, data);
                continue;
            }
            progress.accept(Map.of("baseline_id", work.baselineId(), "phase", work.phase(), "scenario_id", scenario.id()));
            var result = new LinkedHashMap<String, Object>();
            rows.put(scenario.id(), result);
            try {
                var frame = capture.run(mode, scenario, work.context(), receipt -> {
                    if (receipt.isEmpty()) {
                        result.remove("navigation");
                        result.remove("state");
                        result.remove("retry_safe");
                    } else {
                        result.put("navigation", receipt);
                        result.put("state", "navigation_pending");
                        result.put("retry_safe", false);
                    }
                    save(folder, data);
                });
                result.remove("navigation");
                result.remove("retry_safe");
                evaluate(folder, work.phase(), scenario, frame, baseline, result);
            } catch (InterruptedException interrupted) {
                throw interrupted;
            } catch (Skipped missing) {
                result.put("state", "skipped");
                if (work.phase().equals("comparison") && missing.reason.equals("expected_record_state_changed"))
                    result.put("state", "incomparable");
                result.put("reason", missing.reason);
                result.put("retry_safe", missing.retrySafe);
                if (missing.retrySafe) result.remove("navigation");
            } catch (Exception unavailable) {
                result.put("state", "skipped");
                result.put("reason", "cannot_capture_or_read_frame");
                result.put("error_type", unavailable.getClass().getSimpleName());
                result.put("retry_safe", !result.containsKey("navigation"));
            }
            save(folder, data);
        }
        return report(work.baselineId(), data);
    }

    private static boolean isSkipped(Map<String, Object> row) {
        return row.isEmpty() || "skipped".equals(row.get("state"));
    }

    private static boolean blocked(Map<String, Object> row) {
        return Boolean.FALSE.equals(row.get("retry_safe"));
    }

    private static void evaluate(Path folder, String phase, Scenario scenario, Frame frame,
            Map<String, Object> baseline, Map<String, Object> result) throws Exception {
        try {
            result.put("conditions", frame.conditions());
            result.put("identity", frame.identity());
            var candidate = FormVisualMetrics.readPng(frame.png());
            result.put("image_size", Map.of("width", candidate.getWidth(), "height", candidate.getHeight()));
            boolean recording = phase.equals("baseline");
            if (!completeConditions(frame.conditions())) {
                result.put("state", "incomparable");
                result.put("reason", "capture_conditions_unverified");
                return;
            }
            String incompatibility = recording ? null : incompatibility(frame, baseline);
            if (incompatibility != null) {
                result.put("state", "incomparable");
                result.put("reason", incompatibility);
                result.put("baseline_conditions", baseline.get("conditions"));
                return;
            }

            FormVisualMetrics.requireRegion(candidate, scenario.region());
            var sample = sample(scenario, candidate);
            if (scenario.foreground() != null && sample == null) throw new Skipped("target_color_not_found");
            result.put("region", FormVisualMetrics.report(scenario.region()));
            if (sample != null) result.put("foreground", FormVisualMetrics.report(sample));
            String png = UUID.randomUUID() + (recording ? "-baseline.png" : "-candidate.png");
            Files.copy(frame.png(), folder.resolve(png));
            result.put("png", png);
            if (recording) {
                result.put("state", "captured");
                return;
            }
            var original = FormVisualMetrics.readPng(artifact(folder, baseline.get("png")));
            var difference = FormVisualMetrics.difference(original, candidate, scenario.region(), scenario.pixelTolerance());
            String diffName = UUID.randomUUID() + "-diff.png";
            if (!ImageIO.write(difference.image(), "png", folder.resolve(diffName).toFile()))
                throw new IOException("PNG writer unavailable");
            result.put("diff_png", diffName);
            result.put("different_pixels", difference.pixels());
            result.put("pixel_tolerance", scenario.pixelTolerance());
            var metrics = new LinkedHashMap<String, Long>();
            metrics.put("different_pixels", difference.pixels());
            if (sample != null) {
                var prior = sample(scenario, original);
                if (prior == null) throw new Skipped("baseline_target_color_missing");
                result.put("baseline_foreground", FormVisualMetrics.report(prior));
                var old = prior.bounds();
                var now = sample.bounds();
                metrics.put("dx", (long) now.x - old.x);
                metrics.put("dy", (long) now.y - old.y);
                metrics.put("dw", (long) now.width - old.width);
                metrics.put("dh", (long) now.height - old.height);
                metrics.put("color_distance", (long) FormVisualMetrics.rgbDistance(prior.rgb(), sample.rgb()));
            }
            result.put("metrics", metrics);
            var failures = new ArrayList<String>();
            for (var expectation : scenario.expect().entrySet()) {
                long limit = ((Number) expectation.getValue()).longValue();
                long actual = metrics.get(metricName(expectation.getKey()));
                boolean pass = expectation.getKey().startsWith("min_") ? actual >= limit
                        : expectation.getKey().startsWith("max_abs_") ? Math.abs(actual) <= limit : actual <= limit;
                if (!pass) failures.add(expectation.getKey());
            }
            result.put("failed_expectations", failures);
            result.put("state", failures.isEmpty() ? "passed" : "failed");
        } finally {
            Files.deleteIfExists(frame.png());
        }
    }

    static String incompatibility(Frame current, Map<String, Object> baseline) {
        if (!sameJson(current.identity(), baseline.get("identity"))) return "form_record_or_state_changed";
        if (!sameJson(current.conditions(), baseline.get("conditions"))) return "theme_scale_or_window_conditions_changed";
        return null;
    }

    private static boolean completeConditions(Map<String, Object> conditions) {
        return conditions.get("theme") instanceof String theme && !theme.isBlank()
                && positive(conditions.get("window_width")) && positive(conditions.get("window_height"))
                && positive(conditions.get("dpi_x")) && positive(conditions.get("dpi_y"));
    }

    private static boolean positive(Object value) {
        return value instanceof Number n && n.intValue() > 0;
    }

    private static boolean sameJson(Object first, Object second) {
        return AgentResponses.JSON.toJsonTree(first).equals(AgentResponses.JSON.toJsonTree(second));
    }

    private static FormVisualMetrics.Sample sample(Scenario scenario, java.awt.image.BufferedImage image) {
        return scenario.foreground() == null ? null : FormVisualMetrics.sample(image, scenario.region(),
                scenario.foreground(), scenario.foregroundTolerance());
    }

    public Map<String, Object> report(String id) throws Exception {
        return report(id, load(folder(id)));
    }

    private static Map<String, Object> report(String id, Map<String, Object> data) {
        var items = new ArrayList<Map<String, Object>>();
        var counts = new LinkedHashMap<String, Map<String, Integer>>();
        for (String phase : List.of("baseline", "comparison")) counts.put(phase, new LinkedHashMap<>());
        for (var def : objects(data.get("scenarios"))) {
            var line = new LinkedHashMap<String, Object>();
            line.put("id", def.get("id"));
            var source = object(def.get("source"));
            line.put("form", source.get(data.get("mode").equals("preview") ? "file_path" : "form"));
            for (String phase : counts.keySet()) {
                var result = new LinkedHashMap<>(row(object(data.get(phase)).get(def.get("id"))));
                result.remove("identity");
                if (result.remove("png") != null) result.put("png_available", true);
                if (result.remove("diff_png") != null) result.put("diff_available", true);
                result.putIfAbsent("state", "not_run");
                counts.get(phase).merge((String) result.get("state"), 1, Integer::sum);
                line.put(phase, result);
            }
            items.add(line);
        }
        return Map.of("baseline_id", id, "mode", data.get("mode"), "counts", counts, "results", items,
                "all_passed", counts.get("comparison").getOrDefault("passed", 0) == items.size());
    }

    public Map<String, Object> artifacts(String id, String scenarioId) throws Exception {
        var folder = folder(id);
        var data = load(folder);
        if (objects(data.get("scenarios")).stream().noneMatch(row -> scenarioId.equals(row.get("id"))))
            throw new IllegalArgumentException("Unknown scenario_id");
        var out = new LinkedHashMap<String, Object>();
        out.put("baseline_id", id);
        out.put("scenario_id", scenarioId);
        for (String phase : List.of("baseline", "comparison")) {
            var row = row(object(data.get(phase)).get(scenarioId));
            if (row.containsKey("png")) out.put(phase + "_png", artifact(folder, row.get("png")).toString());
            if (row.containsKey("diff_png")) out.put("diff_png", artifact(folder, row.get("diff_png")).toString());
        }
        return out;
    }

    public Map<String, Object> cleanup(String id) throws Exception {
        var folder = folder(id);
        if (!ACTIVE.add(folder)) throw new IllegalStateException("Visual comparison is running");
        try {
            if (!Files.exists(folder, LinkOption.NOFOLLOW_LINKS)) return Map.of("baseline_id", id, "cleaned", true);
            load(folder);
            List<Path> files;
            try (var entries = Files.list(folder)) { files = entries.toList(); }
            for (Path entry : files) {
                String name = entry.getFileName().toString();
                if (!Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)
                        || !(name.equals(MANIFEST) || name.equals(MANIFEST + ".tmp") || name.matches(PNG_NAME)))
                    throw new IOException("Visual comparison folder contains unowned files");
            }
            for (Path entry : files) if (!entry.getFileName().toString().equals(MANIFEST)) Files.delete(entry);
            Files.delete(folder.resolve(MANIFEST));
            Files.delete(folder);
            return Map.of("baseline_id", id, "cleaned", true);
        } finally {
            ACTIVE.remove(folder);
        }
    }

    private Path folder(String id) {
        if (!id.matches("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}"))
            throw new IllegalArgumentException("Invalid baseline_id");
        return storage.resolve(id);
    }

    private Map<String, Object> load(Path folder) throws IOException {
        directory(storage, false);
        directory(folder, false);
        Path path = folder.resolve(MANIFEST);
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) > 1_048_576)
            throw new IOException("Comparison manifest is missing or invalid");
        var data = AgentResponses.JSON.fromJson(Files.readString(path), new TypeToken<Map<String, Object>>() {});
        if (!Integer.toString(SCHEMA).equals(String.valueOf(data.get("schema"))))
            throw new IOException("Unsupported comparison manifest");
        return data;
    }

    private static void directory(Path path, boolean create) throws IOException {
        if (create && !Files.exists(path, LinkOption.NOFOLLOW_LINKS)) Files.createDirectories(path);
        if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS) || !path.toRealPath().equals(path))
            throw new IOException("Missing or redirected visual comparison directory");
    }

    private static void save(Path folder, Map<String, Object> data) throws IOException {
        Path temp = folder.resolve(MANIFEST + ".tmp");
        Files.deleteIfExists(temp);
        Files.writeString(temp, AgentResponses.JSON.toJson(data), java.nio.file.StandardOpenOption.CREATE_NEW);
        Files.move(temp, folder.resolve(MANIFEST), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    private static Path artifact(Path folder, Object raw) throws IOException {
        if (!(raw instanceof String name) || !name.matches(PNG_NAME)) throw new IOException("Invalid visual artifact");
        Path png = folder.resolve(name);
        if (!Files.isRegularFile(png, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Visual artifact is unavailable");
        return png;
    }

    static Context context(Map<String, Object> args, String mode) {
        if (mode.equals("testclient")) return new Context(required(args, "client_id", 128), required(args, "theme", 128),
                AgentResponses.integer(args, "scale_percent", 0, 25, 500));
        if (args.containsKey("client_id") || args.containsKey("theme") || args.containsKey("scale_percent"))
            throw new IllegalArgumentException("Preview reads its capture conditions from EDT");
        return new Context(null, null, 0);
    }

    private static List<Map<String, Object>> definitions(Object raw, String mode) {
        var items = objects(raw);
        var ids = new java.util.HashSet<String>();
        for (var def : items) if (!ids.add(scenario(def, mode).id())) throw new IllegalArgumentException("Duplicate scenario id");
        return items;
    }

    private static List<Map<String, Object>> objects(Object raw) {
        if (!(raw instanceof List<?> items) || items.isEmpty() || items.size() > 24)
            throw new IllegalArgumentException("Provide 1..24 scenarios");
        return items.stream().map(FormVisualComparison::object).toList();
    }

    static Scenario scenario(Map<String, Object> def, String mode) {
        fields(def, "id", "source", "region", "element", "foreground_rgb", "foreground_tolerance", "pixel_tolerance", "expect");
        String id = required(def, "id", 64);
        if (!id.matches("[A-Za-z0-9_-]+")) throw new IllegalArgumentException("Invalid scenario id");
        var source = object(def.get("source"));
        if (mode.equals("preview")) {
            fields(source, "project", "file_path", "expected_project_path");
            required(source, "project", 128);
            if (!required(source, "file_path", 1024).matches("(?:[^\\\\/]+/)*[^\\\\/]+\\.form"))
                throw new IllegalArgumentException("Use a project-relative .form path with forward slashes");
            if (source.containsKey("expected_project_path")) required(source, "expected_project_path", 1024);
        } else {
            fields(source, "form", "window_url", "open", "native_title", "state_fields", "element_path");
            required(source, "form", 512);
            required(source, "native_title", 512);
            String open = (String) source.getOrDefault("open", "current");
            if (!Set.of("current", "navigation_link").contains(open)) throw new IllegalArgumentException("Unknown opening method");
            String url = required(source, "window_url", 2048);
            if (!url.matches("e1cib/(?:list/[^?\\s\\p{Cntrl}]+|data/[^?\\s\\p{Cntrl}]+\\?ref=[0-9a-fA-F]{32})"))
                throw new IllegalArgumentException("Only exact e1cib/list or existing e1cib/data?ref links are allowed");
            if (source.containsKey("state_fields")) {
                var fields = object(source.get("state_fields"));
                if (fields.size() > 8) throw new IllegalArgumentException("Use at most 8 state fields");
                fields.forEach((name, value) -> {
                    if (name.isBlank() || name.length() > 128 || !(value instanceof String text) || text.length() > 1024)
                        throw new IllegalArgumentException("Invalid state field name or value");
                });
            }
            if (source.containsKey("element_path")) {
                if (!(source.get("element_path") instanceof List<?> names) || names.isEmpty() || names.size() > 10
                        || names.stream().anyMatch(name -> !(name instanceof String part) || part.isBlank() || part.length() > 128))
                    throw new IllegalArgumentException("Invalid exact element path");
                if (!Objects.equals(def.get("element"), names.get(names.size() - 1)))
                    throw new IllegalArgumentException("TestClient element_path must end with element");
            }
        }
        String element = def.containsKey("element") ? required(def, "element", 128) : null;
        var coords = object(def.get("region"));
        fields(coords, "x", "y", "width", "height");
        var region = new Rectangle(integer(coords, "x", 0, 16383), integer(coords, "y", 0, 16383),
                integer(coords, "width", 1, 16384), integer(coords, "height", 1, 16384));
        if ((long) region.width * region.height > 2_000_000) throw new IllegalArgumentException("Region exceeds two million pixels");
        Integer foreground = null;
        if (def.containsKey("foreground_rgb")) {
            String rgb = required(def, "foreground_rgb", 7);
            if (!rgb.matches("#[0-9a-fA-F]{6}")) throw new IllegalArgumentException("foreground_rgb must be #RRGGBB");
            foreground = Integer.parseInt(rgb.substring(1), 16);
        }
        int colorTolerance = AgentResponses.integer(def, "foreground_tolerance", 16, 0, 255);
        int pixelTolerance = AgentResponses.integer(def, "pixel_tolerance", 0, 0, 255);
        var expect = object(def.get("expect"));
        fields(expect, "max_different_pixels", "max_abs_dx", "max_abs_dy", "min_dw", "max_dw",
                "min_dh", "max_dh", "max_abs_dw", "max_abs_dh", "max_color_distance");
        if (expect.isEmpty()) throw new IllegalArgumentException("At least one expectation is required");
        for (String metric : expect.keySet()) {
            if (!metric.equals("max_different_pixels") && foreground == null)
                throw new IllegalArgumentException("Geometry and color expectations require foreground_rgb");
            integer(expect, metric, metric.startsWith("min_") || metric.equals("max_dw") || metric.equals("max_dh") ? -16384 : 0,
                    metric.equals("max_different_pixels") ? 2_000_000 : metric.equals("max_color_distance") ? 255 : 16384);
        }
        return new Scenario(id, source, region, element, foreground, colorTolerance, pixelTolerance, expect);
    }

    private static String metricName(String key) {
        return key.replaceFirst("^(?:max_abs_|max_|min_)", "");
    }

    private static int integer(Map<String, Object> map, String key, int low, int high) {
        if (!map.containsKey(key)) throw new IllegalArgumentException("Missing " + key);
        return AgentResponses.integer(map, key, 0, low, high);
    }

    static String required(Map<String, Object> map, String key, int max) {
        if (!(map.get(key) instanceof String value) || value.isBlank() || value.length() > max)
            throw new IllegalArgumentException("Missing or invalid " + key);
        return value;
    }

    public static void fields(Map<String, Object> map, String... keys) {
        if (!Set.of(keys).containsAll(map.keySet())) throw new IllegalArgumentException("Unexpected visual comparison fields");
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> object(Object raw) {
        if (!(raw instanceof Map<?, ?> map)) throw new IllegalArgumentException("Expected an object");
        return (Map<String, Object>) map;
    }

    static Map<String, Object> row(Object raw) { return raw instanceof Map<?, ?> ? object(raw) : Map.of(); }
}
