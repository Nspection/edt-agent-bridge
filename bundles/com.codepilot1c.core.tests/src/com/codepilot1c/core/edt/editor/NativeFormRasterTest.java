// SPDX-License-Identifier: AGPL-3.0-only
package com.codepilot1c.core.edt.editor;

import static org.junit.Assert.*;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Test;

public class NativeFormRasterTest {
    interface KnownRenderer {
        String getFormWindow();
        String getParentWindow();
        List<String> getPopupWindows();
        String[] getActionListContent(String action, String version);
        void setSelectedElements(List<Integer> selected);
        void addPopupWindow();
        String render(String route);
    }

    interface ExtendedRenderer extends KnownRenderer {
        void resetRendererState();
        String getFormWindow(String mode);
    }

    static final class Delegate implements ExtendedRenderer {
        private final List<String> calls = new ArrayList<>();
        private final List<String> popups = new ArrayList<>(List.of("original"));
        private final String[] actions = {"visible"};

        public String getFormWindow() { calls.add("form"); return "form"; }
        public String getParentWindow() { calls.add("parent"); return "parent"; }
        public List<String> getPopupWindows() { calls.add("popups"); return popups; }
        public String[] getActionListContent(String action, String version) { calls.add("actions"); return actions; }
        public void setSelectedElements(List<Integer> selected) { calls.add("selection"); }
        public void addPopupWindow() { calls.add("add"); popups.add("owned"); }
        public String render(String route) { calls.add(route); return "image"; }
        public void resetRendererState() { calls.add("reset"); }
        public String getFormWindow(String mode) { calls.add("overload"); return mode; }
    }

    private static ExtendedRenderer proxy(Delegate delegate, NativeRasterExchange<String> exchange,
                                          AtomicInteger invalidations) throws Exception {
        var type = KnownRenderer.class;
        var callbacks = new NativeFormRaster.RendererCallbacks(type.getMethod("getFormWindow"),
                type.getMethod("getParentWindow"), type.getMethod("getPopupWindows"),
                type.getMethod("getActionListContent", String.class, String.class), type.getMethod("addPopupWindow"),
                type.getMethod("setSelectedElements", List.class), type.getMethod("render", String.class));
        return (ExtendedRenderer) callbacks.proxy(ExtendedRenderer.class, delegate, exchange,
                invalidations::incrementAndGet, () -> {
                    NativeRasterPopupPool.grow(delegate::getPopupWindows, () -> {
                        delegate.addPopupWindow();
                        return null;
                    }, "owned"::equals);
                    return null;
                }, args -> exchange.paint(() -> delegate.render((String) args[0]), image -> image,
                        () -> delegate.render("restore")));
    }

    @Test public void knownCallbacksWorkWhenAnUnusedExtensionExists() throws Exception {
        var delegate = new Delegate();
        var exchange = new NativeRasterExchange<String>();
        var invalidations = new AtomicInteger();
        var renderer = proxy(delegate, exchange, invalidations);

        assertEquals("form", renderer.getFormWindow());
        assertEquals("parent", renderer.getParentWindow());
        List<String> snapshot = renderer.getPopupWindows();
        renderer.getActionListContent("action", "version")[0] = "modified";
        renderer.setSelectedElements(List.of(42));
        renderer.addPopupWindow();
        assertEquals("image", renderer.render("paint"));

        assertEquals(List.of("original"), snapshot);
        assertArrayEquals(new String[]{"visible"}, delegate.actions);
        assertEquals(List.of("form", "parent", "popups", "actions", "popups", "add", "popups", "paint", "restore"),
                delegate.calls);
        assertEquals("image", exchange.require());
        assertEquals(0, invalidations.get());
    }

    @Test public void invokedUnknownCallbacksNeverReachDelegateAndRejectCapturedImage() throws Exception {
        for (boolean overload : new boolean[]{false, true}) {
            var delegate = new Delegate();
            var exchange = new NativeRasterExchange<String>();
            var invalidations = new AtomicInteger();
            var renderer = proxy(delegate, exchange, invalidations);
            renderer.render("paint");

            var rejected = assertThrows(FormProjectionGeneration.Unverified.class, () -> {
                if (overload) renderer.getFormWindow("changes native state");
                else renderer.resetRendererState();
            });
            assertEquals(NativeFormSdk.RASTER, rejected.reason);
            assertTrue(rejected.member.contains(overload ? "getFormWindow(java.lang.String)" : "resetRendererState()"));
            assertFalse(rejected.member.contains("changes native state"));
            assertSame(rejected, assertThrows(FormProjectionGeneration.Unverified.class, exchange::require));
            assertSame(rejected, assertThrows(FormProjectionGeneration.Unverified.class, renderer::addPopupWindow));
            assertEquals(List.of("paint", "restore"), delegate.calls);
            assertEquals(1, invalidations.get());
        }
    }
}
