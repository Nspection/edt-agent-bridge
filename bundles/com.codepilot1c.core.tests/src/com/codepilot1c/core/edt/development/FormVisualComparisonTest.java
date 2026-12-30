// SPDX-License-Identifier: AGPL-3.0-only
package com.codepilot1c.core.edt.development;

import static org.junit.Assert.*;
import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.imageio.ImageIO;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class FormVisualComparisonTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();

    @Test public void measuresMovementInFullFrameCoordinatesAndIgnoresPixelNoiseWithinTolerance() {
        var original = raster(8, 7);
        var current = raster(9, 7);
        current.setRGB(6, 6, 0xff020202);
        var region = new Rectangle(6, 6, 7, 5);
        var from = FormVisualMetrics.sample(original, region, 0x228844, 2);
        var to = FormVisualMetrics.sample(current, region, 0x228844, 2);
        assertEquals(new Rectangle(8, 7, 2, 2), from.bounds());
        assertEquals(new Rectangle(9, 7, 2, 2), to.bounds());
        assertEquals(0x228844, to.rgb());
        var difference = FormVisualMetrics.difference(original, current, region, 2);
        assertEquals(4L, difference.pixels());
        assertEquals(0xFFFF3864, difference.image().getRGB(2, 1));
        assertNull(FormVisualMetrics.sample(original, region, 0xee0011, 0));
    }

    @Test public void capturesIndependentRowsAndRetriesOnlySkippedRowsThroughDurableManifest() throws Exception {
        var calls = new ArrayList<String>();
        boolean[] baselineRetry = {false};
        boolean[] compare = {false};
        var root = temporary.getRoot().toPath().toRealPath().resolve("visual");
        var service = new FormVisualComparison(root, (mode, scenario, context, receipt) -> {
            calls.add(scenario.id());
            if (scenario.id().equals("missing") && !baselineRetry[0]) throw new FormVisualComparison.Skipped("missing_record");
            var image = raster(compare[0] && scenario.id().equals("moves") ? 9 : 8, 7);
            return frame(image, "registered", 96);
        });

        var baseline = execute(service, Map.of("action", "baseline", "mode", "preview",
                "scenarios", List.of(scenario("moves"), scenario("missing"), scenario("stays"))));
        String id = (String) baseline.get("baseline_id");
        assertEquals(List.of("moves", "missing", "stays"), calls);
        assertEquals("captured", result(baseline, "moves", "baseline").get("state"));
        assertEquals("skipped", result(baseline, "missing", "baseline").get("state"));
        assertEquals("captured", result(baseline, "stays", "baseline").get("state"));

        calls.clear();
        baselineRetry[0] = true;
        execute(service, Map.of("action", "retry_skipped", "baseline_id", id, "phase", "baseline"));
        assertEquals(List.of("missing"), calls);

        compare[0] = true;
        var report = execute(service, Map.of("action", "compare", "baseline_id", id));
        var changed = result(report, "moves", "comparison");
        assertEquals("failed", changed.get("state"));
        assertEquals(1L, ((Number) FormVisualComparison.object(changed.get("metrics")).get("dx")).longValue());
        assertEquals("passed", result(report, "stays", "comparison").get("state"));
        assertEquals(false, report.get("all_passed"));

        var reopened = new FormVisualComparison(root, (mode, scenario, context, receipt) -> failCapture());
        var artifacts = reopened.artifacts(id, "moves");
        for (String key : List.of("baseline_png", "comparison_png", "diff_png"))
            assertTrue(Files.isRegularFile(Path.of((String) artifacts.get(key))));
        assertEquals("failed", result(reopened.report(id), "moves", "comparison").get("state"));
        assertFalse(result(reopened.report(id), "moves", "comparison").containsKey("diff_png"));
        assertEquals(true, reopened.cleanup(id).get("cleaned"));
        assertFalse(Files.exists(root.resolve(id)));
    }

    @Test public void interruptedRepeatInvalidatesOldPassAndRetriesOnlyUnfinishedComparison() throws Exception {
        var root = temporary.getRoot().toPath().toRealPath().resolve("visual");
        var calls = new ArrayList<String>();
        boolean[] interruptB = {false};
        var service = new FormVisualComparison(root, (mode, scenario, context, receipt) -> {
            calls.add(scenario.id());
            if (interruptB[0] && scenario.id().equals("B")) throw new InterruptedException("Interrupted during capture");
            return frame(raster(8, 7), "registered", 96);
        });
        var baseline = execute(service, Map.of("action", "baseline", "mode", "preview",
                "scenarios", List.of(scenario("A"), scenario("B"))));
        String id = (String) baseline.get("baseline_id");
        var compare = Map.<String, Object>of("action", "compare", "baseline_id", id);
        assertEquals(true, execute(service, compare).get("all_passed"));

        calls.clear();
        interruptB[0] = true;
        assertThrows(InterruptedException.class, () -> execute(service, compare));
        assertEquals(List.of("A", "B"), calls);
        var incomplete = service.report(id);
        assertEquals(false, incomplete.get("all_passed"));
        assertEquals("passed", result(incomplete, "A", "comparison").get("state"));
        assertEquals("not_run", result(incomplete, "B", "comparison").get("state"));
        assertFalse(service.artifacts(id, "B").containsKey("comparison_png"));

        calls.clear();
        interruptB[0] = false;
        var retried = execute(service, Map.of("action", "retry_skipped", "baseline_id", id, "phase", "comparison"));
        assertEquals(List.of("B"), calls);
        assertEquals(true, retried.get("all_passed"));
    }

    @Test public void refusesDifferentConditionsAndIdentityAndPreservesUnknownNavigation() throws Exception {
        var root = temporary.getRoot().toPath().toRealPath().resolve("visual");
        boolean[] replay = {false};
        var calls = new ArrayList<String>();
        var service = new FormVisualComparison(root, (mode, scenario, context, receipt) -> {
            calls.add(scenario.id());
            if (scenario.id().equals("unknown")) {
                receipt.record(Map.of("client_id", "owned", "operation_id", "recorded"));
                throw new FormVisualComparison.Skipped("navigation_outcome_unknown", false);
            }
            return frame(raster(8, 7), replay[0] && scenario.id().equals("identity") ? "other" : "registered",
                    replay[0] && scenario.id().equals("dpi") ? 120 : 96);
        });
        var baseline = execute(service, Map.of("action", "baseline", "mode", "preview",
                "scenarios", List.of(scenario("unknown"), scenario("dpi"), scenario("identity"))));
        String id = (String) baseline.get("baseline_id");
        calls.clear();
        execute(service, Map.of("action", "retry_skipped", "baseline_id", id, "phase", "baseline"));
        assertTrue(calls.isEmpty());
        assertEquals(Map.of("client_id", "owned", "operation_id", "recorded"),
                result(service.report(id), "unknown", "baseline").get("navigation"));

        replay[0] = true;
        var report = execute(service, Map.of("action", "compare", "baseline_id", id));
        assertEquals(List.of("dpi", "identity"), calls);
        var dpi = result(report, "dpi", "comparison");
        assertEquals("incomparable", dpi.get("state"));
        assertEquals("theme_scale_or_window_conditions_changed", dpi.get("reason"));
        assertEquals("form_record_or_state_changed", result(report, "identity", "comparison").get("reason"));
        assertEquals("baseline_frame_missing", result(report, "unknown", "comparison").get("reason"));
    }

    @Test public void validatesAllDefinitionsBeforeCaptureAndRequiresExactLiveRecord() throws Exception {
        var root = temporary.getRoot().toPath().toRealPath().resolve("visual");
        var service = new FormVisualComparison(root, (mode, scenario, context, receipt) -> failCapture());
        var bad = new LinkedHashMap<>(scenario("bad"));
        bad.put("source", Map.of("form", "Document.Example.Form", "native_title", "App",
                "open", "navigation_link", "window_url", "e1cib/app/CreateDocument"));
        var args = Map.<String, Object>of("action", "baseline", "mode", "testclient", "client_id", "owned",
                "theme", "Light", "scale_percent", 100, "scenarios", List.of(bad));
        assertThrows(IllegalArgumentException.class, () -> service.prepare(args));
        assertFalse(Files.exists(root));

        var expected = Map.<String, Object>of("form", "Document.Example.Form",
                "window_url", "e1cib/data/Document.Example?ref=0123456789abcdef0123456789abcdef");
        assertTrue(FormVisualCapture.matchesWindow(Map.of("window", Map.of(
                "form_name", expected.get("form"), "url", expected.get("window_url"))), expected));
        assertFalse(FormVisualCapture.matchesWindow(Map.of("window", Map.of(
                "form_name", expected.get("form"), "url", "e1cib/data/Document.Example?ref=ffffffffffffffffffffffffffffffff")), expected));
        var nativeWindow = Map.of("title", "App", "visible", true, "minimized", false,
                "window_id", "0x1", "window_fingerprint", "abc");
        assertThrows(FormVisualComparison.Skipped.class, () -> FormVisualCapture.nativeWindow(
                Map.of("processes", List.of(Map.of("windows", List.of(nativeWindow, nativeWindow)))), "App"));
    }

    private FormVisualComparison.Frame frame(BufferedImage image, String registration, int dpi) throws Exception {
        Path png = temporary.newFile().toPath();
        ImageIO.write(image, "png", png.toFile());
        return new FormVisualComparison.Frame(png, Map.of("project", registration),
                Map.of("theme", "test", "window_width", 100, "window_height", 100, "dpi_x", dpi, "dpi_y", dpi));
    }

    private static BufferedImage raster(int left, int top) {
        var image = new BufferedImage(20, 16, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < image.getHeight(); y++) for (int x = 0; x < image.getWidth(); x++) image.setRGB(x, y, 0xff000000);
        for (int y = top; y < top + 2; y++) for (int x = left; x < left + 2; x++) image.setRGB(x, y, 0xff228844);
        return image;
    }

    private static Map<String, Object> scenario(String id) {
        return Map.of("id", id, "source", Map.of("project", "P", "file_path", "Documents/Order/Forms/Order/Form.form"),
                "region", Map.of("x", 6, "y", 6, "width", 7, "height", 5), "foreground_rgb", "#228844",
                "expect", Map.of("max_abs_dx", 0, "max_different_pixels", 0));
    }

    private static Map<String, Object> execute(FormVisualComparison service, Map<String, Object> args) throws Exception {
        var work = service.prepare(args);
        try {
            return service.run(work, progress -> {});
        } finally {
            service.release(work);
        }
    }

    private static Map<String, Object> result(Map<String, Object> report, String id, String phase) {
        for (Object entry : (List<?>) report.get("results")) {
            var row = FormVisualComparison.object(entry);
            if (id.equals(row.get("id"))) return FormVisualComparison.object(row.get(phase));
        }
        throw new AssertionError("Scenario not found: " + id);
    }

    private static FormVisualComparison.Frame failCapture() { throw new AssertionError("Capture must not run"); }
}
