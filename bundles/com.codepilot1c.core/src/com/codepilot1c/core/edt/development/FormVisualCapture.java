// SPDX-License-Identifier: AGPL-3.0-only
package com.codepilot1c.core.edt.development;

import static com.codepilot1c.core.edt.development.FormVisualComparison.object;
import static com.codepilot1c.core.edt.development.FormVisualComparison.row;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.eclipse.core.resources.ResourcesPlugin;
import com.codepilot1c.core.edt.development.FormVisualComparison.Context;
import com.codepilot1c.core.edt.development.FormVisualComparison.Frame;
import com.codepilot1c.core.edt.development.FormVisualComparison.NavigationReceipt;
import com.codepilot1c.core.edt.development.FormVisualComparison.Scenario;
import com.codepilot1c.core.edt.development.FormVisualComparison.Skipped;
import com.codepilot1c.core.edt.editor.EdtEditorService;

final class FormVisualCapture {
    private static final String FORM_TAB = "editors.form.pages.main";

    Frame capture(String mode, Scenario scenario, Context context, NavigationReceipt receipt) throws Exception {
        return mode.equals("preview") ? preview(scenario) : testClient(scenario, context, receipt);
    }

    private static Frame testClient(Scenario scenario, Context context, NavigationReceipt receipt) throws Exception {
        RuntimeConsentPolicy.assertToolAllowed("edt_form_state");
        RuntimeConsentPolicy.assertToolAllowed("edt_test_client");
        var service = new DirectTestClientService();
        var source = scenario.source();
        String id = context.clientId();
        var status = service.status(id);
        if (!Boolean.TRUE.equals(status.get("can_observe"))) throw new Skipped("managed_testclient_unavailable");
        var initial = service.observe(Map.of("client_id", id, "view", "windows", "operation_timeout_s", 15));
        if (!succeeded(initial)) throw new Skipped("testclient_active_window_unavailable");
        if (!matchesWindow(initial, source)) {
            if (!"navigation_link".equals(source.get("open"))) throw new Skipped("requested_form_or_record_is_not_active");
            if (!Boolean.TRUE.equals(status.get("can_mutate"))) throw new Skipped("testclient_navigation_blocked");
            RuntimeConsentPolicy.assertToolAllowed("edt_form_action");
            navigate(service, id, initial, source, receipt);
        }

        var before = readState(service, id, scenario);
        var nativeWindow = nativeWindow(service.screenshot(id, null, null), source.get("native_title"));
        Map<String,Object> captured;
        try {
            captured = service.screenshot(id, (String) nativeWindow.get("window_id"),
                    (String) nativeWindow.get("window_fingerprint"));
        } catch (java.io.IOException unavailable) {
            throw new Skipped("testclient_window_capture_unavailable");
        }
        Path png = capturePath(captured);
        boolean accepted = false;
        try {
            if (!succeeded(captured) || png == null || !Boolean.TRUE.equals(captured.get("content_informative")))
                throw new Skipped("testclient_window_capture_unavailable");
            if (!Objects.equals(nativeWindow.get("window_fingerprint"), captured.get("window_fingerprint")))
                throw new Skipped("testclient_native_window_changed");
            var after = readState(service, id, scenario);
            var rebound = service.status(id);
            if (!before.equals(after) || !Objects.equals(status.get("process_started_at"), rebound.get("process_started_at"))
                    || !Objects.equals(status.get("base_identity_sha256"), rebound.get("base_identity_sha256"))
                    || !Boolean.TRUE.equals(rebound.get("can_observe")))
                throw new Skipped("testclient_form_record_or_state_changed_during_capture");
            var identity = Map.<String, Object>of("form", source.get("form"), "url", source.get("window_url"),
                    "project", status.get("project"), "base_uuid", status.get("base_uuid"),
                    "base_identity_sha256", status.get("base_identity_sha256"), "state_sha256",
                    DirectClientJournal.hash(AgentResponses.JSON.toJson(before.get("values"))));
            var conditions = new LinkedHashMap<String, Object>();
            conditions.put("theme", context.theme());
            conditions.put("scale_percent", context.scalePercent());
            conditions.put("theme_and_scale_source", "caller_declared_application_settings");
            conditions.put("dpi_x", captured.get("window_dpi"));
            conditions.put("dpi_y", captured.get("window_dpi"));
            conditions.put("window_width", captured.get("width"));
            conditions.put("window_height", captured.get("height"));
            conditions.put("window_class", captured.get("window_class"));
            conditions.put("client_kind", status.get("client_kind"));
            conditions.put("capture_method", captured.get("capture_method"));
            conditions.put("raster_width", captured.get("image_width"));
            conditions.put("raster_height", captured.get("image_height"));
            accepted = true;
            return new Frame(png, identity, conditions);
        } finally {
            if (!accepted && png != null) Files.deleteIfExists(png);
        }
    }

    private static void navigate(DirectTestClientService service, String id, Map<String, Object> initial,
            Map<String, Object> source, NavigationReceipt receipt) throws Exception {
        var current = row(initial.get("window"));
        if (!(current.get("title") instanceof String title) || title.isBlank())
            throw new Skipped("navigation_source_window_unverified");
        String key = "visual-compare:" + UUID.randomUUID();
        String operation = DirectClientJournal.hash(key);
        var args = new LinkedHashMap<String, Object>();
        args.put("action", "open");
        args.put("client_id", id);
        args.put("idempotency_key", key);
        args.put("expected_window", title);
        if (current.get("form_name") instanceof String name && !name.isBlank()) args.put("expected_form", name);
        args.put("snapshot_id", initial.get("snapshot_id"));
        args.put("navigation_link", source.get("window_url"));
        args.put("expect", Map.of("form", source.get("form")));
        args.put("wait_timeout_ms", 3000);
        args.put("operation_timeout_s", 15);
        receipt.record(Map.of("client_id", id, "operation_id", operation));
        var queued = service.act(args);
        if (!operation.equals(queued.get("operation_id"))) throw new Skipped("navigation_receipt_unverified", false);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(35);
        while (System.nanoTime() < deadline) {
            var result = service.result(id, operation);
            if (Boolean.TRUE.equals(result.get("terminal"))) {
                if (Boolean.TRUE.equals(result.get("outcome_unknown")))
                    throw new Skipped("navigation_outcome_unknown", false);
                receipt.record(Map.of());
                if (!succeeded(result) || !matchesWindow(result, source)) throw new Skipped("navigation_target_not_proven");
                return;
            }
            Thread.sleep(150);
        }
        throw new Skipped("navigation_still_pending", false);
    }

    static boolean matchesWindow(Map<String, Object> observed, Map<String, Object> source) {
        var window = row(observed.get("window"));
        return Objects.equals(source.get("form"), window.get("form_name"))
                && Objects.equals(source.get("window_url"), window.get("url"));
    }

    private static Map<String, Object> readState(DirectTestClientService service, String id, Scenario scenario) throws Exception {
        var expectedState = row(scenario.source().get("state_fields"));
        var observation = new LinkedHashMap<String, Object>(Map.of("client_id", id, "operation_timeout_s", 15));
        if (!expectedState.isEmpty()) observation.put("fields", new ArrayList<>(expectedState.keySet()));
        if (scenario.element() != null && !scenario.source().containsKey("element_path")) {
            observation.put("view", "elements");
        } else {
            observation.put("view", expectedState.isEmpty() ? "windows" : "values");
        }
        var observed = service.observe(observation);
        verifySemantic(observed, scenario, expectedState);
        var window = object(observed.get("window"));
        if (scenario.source().get("element_path") instanceof List<?> path) {
            var targeted = service.observe(Map.of("client_id", id, "view", "elements",
                    "element_paths", List.of(path), "operation_timeout_s", 15));
            if (!succeeded(targeted) || !window.equals(targeted.get("window")))
                throw new Skipped("exact_testclient_element_unavailable");
            verifyElement(targeted, scenario.element());
        }
        return Map.of("window", window, "values", object(observed.get("values")));
    }

    static void verifySemantic(Map<String, Object> observed, Scenario scenario, Map<String, Object> expectedState)
            throws Skipped {
        if (!succeeded(observed)) throw new Skipped("testclient_state_unavailable");
        if (!matchesWindow(observed, scenario.source())) throw new Skipped("requested_form_or_record_is_not_active");
        if (!expectedState.equals(observed.get("values")))
            throw new Skipped("expected_record_state_changed");
        if (scenario.element() != null && !scenario.source().containsKey("element_path"))
            verifyElement(observed, scenario.element());
    }

    private static void verifyElement(Map<String, Object> observed, String element) throws Skipped {
        long matches = observed.get("elements") instanceof List<?> list ? list.stream()
                .filter(candidate -> element.equals(row(candidate).get("name"))).count() : 0;
        if (matches != 1) throw new Skipped(matches == 0 ? "testclient_element_not_found" : "testclient_element_ambiguous");
    }

    static Map<String, Object> nativeWindow(Map<String, Object> inventory, Object title) throws Skipped {
        var targets = new ArrayList<Map<String, Object>>();
        if (inventory.get("processes") instanceof List<?> processes && processes.size() == 1
                && row(processes.get(0)).get("windows") instanceof List<?> windows) {
            for (var entry : windows) {
                var window = row(entry);
                if (Objects.equals(title, window.get("title")) && Boolean.TRUE.equals(window.get("visible"))
                        && Boolean.FALSE.equals(window.get("minimized")) && window.get("window_id") instanceof String
                        && window.get("window_fingerprint") instanceof String) targets.add(window);
            }
        }
        if (targets.size() != 1) throw new Skipped("native_window_title_missing_or_ambiguous");
        return targets.get(0);
    }

    private static Frame preview(Scenario scenario) throws Exception {
        RuntimeConsentPolicy.assertToolAllowed("edt_editor_open");
        RuntimeConsentPolicy.assertToolAllowed("edt_editor_form_preview");
        RuntimeConsentPolicy.assertToolAllowed("edt_editor_select_tab");
        RuntimeConsentPolicy.assertToolAllowed("edt_editor_close");
        var service = EdtEditorService.getInstance();
        var source = scenario.source();
        var opened = service.execute("open", source);
        String id = (String) opened.get("editor_id");
        boolean owned = Boolean.TRUE.equals(opened.get("opened_new"));
        Object previous = opened.getOrDefault("previous_active_tab_index", opened.get("active_tab_index"));
        var selector = Map.<String, Object>of("editor_id", id);
        Path png = null;
        try {
            var ready = opened;
            for (int attempt = 0; attempt < 40 && !Boolean.TRUE.equals(ready.get("ready")); attempt++) {
                Thread.sleep(100);
                ready = service.execute("tabs", selector);
            }
            if (!Boolean.TRUE.equals(ready.get("ready"))) throw new Skipped("editor_form_page_unavailable");
            if (Boolean.TRUE.equals(ready.get("dirty"))) throw new Skipped("preview_editor_has_unsaved_changes");
            if (!activeForm(ready)) service.execute("select_tab", Map.of("editor_id", id, "tab_id", FORM_TAB));
            var captureArgs = new LinkedHashMap<String, Object>(Map.of("editor_id", id, "mode", "refresh",
                    "capture", true, "visual_comparison", true, "auto_restore", false, "limit", 1));
            if (scenario.element() != null) captureArgs.put("verify_element_name", scenario.element());
            var snapshot = service.execute("form_preview", captureArgs);
            png = capturePath(snapshot);
            if (!succeeded(snapshot) || png == null || !activeForm(snapshot)
                    || !"native_form_body_from_same_renderer_cache".equals(snapshot.get("capture_scope"))
                    || !Boolean.TRUE.equals(row(snapshot.get("projection_freshness")).get("verified")))
                throw new Skipped("fresh_native_preview_unavailable");
            String expectedFile = "/" + source.get("project") + "/src/" + source.get("file_path");
            if (!expectedFile.equals(snapshot.get("requested_file")))
                throw new Skipped("preview_form_identity_changed");
            if (scenario.element() != null && !Boolean.TRUE.equals(snapshot.get("visual_element_verified")))
                throw new Skipped("preview_element_missing_or_ambiguous");
            var project = ResourcesPlugin.getWorkspace().getRoot().getProject((String) source.get("project"));
            var identity = Map.<String, Object>of("form", expectedFile, "project_location", project.getLocation().toOSString());
            var conditions = row(snapshot.get("visual_capture_conditions"));
            restoreEditor(service, id, owned, previous);
            return new Frame(png, identity, conditions);
        } catch (Exception failure) {
            if (png != null) Files.deleteIfExists(png);
            try {
                restoreEditor(service, id, owned, previous);
            } catch (Exception cleanup) {
                failure.addSuppressed(cleanup);
                throw new Skipped("preview_editor_cleanup_unverified");
            }
            throw failure;
        }
    }

    private static void restoreEditor(EdtEditorService service, String id, boolean owned, Object previous) throws Exception {
        if (owned) {
            var closed = service.execute("close", Map.of("editor_id", id));
            if (!Boolean.TRUE.equals(closed.get("closed"))) throw new Skipped("preview_owned_editor_retained");
        } else if (previous instanceof Number index && index.intValue() >= 0) {
            var tabs = service.execute("tabs", Map.of("editor_id", id));
            if (!Objects.equals(previous, tabs.get("active_tab_index"))) {
                service.execute("select_tab", Map.of("editor_id", id, "tab_index", index));
            }
        }
    }

    private static boolean activeForm(Map<String, Object> snapshot) {
        return snapshot.get("tabs") instanceof List<?> tabs && tabs.stream().map(entry -> row(entry))
                .anyMatch(tab -> FORM_TAB.equals(tab.get("id")) && Boolean.TRUE.equals(tab.get("active")));
    }

    private static Path capturePath(Map<String, Object> result) {
        return result.get("image_path") instanceof String path ? Path.of(path) : null;
    }

    private static boolean succeeded(Map<String, Object> result) {
        return Boolean.TRUE.equals(result.get("success"));
    }
}
