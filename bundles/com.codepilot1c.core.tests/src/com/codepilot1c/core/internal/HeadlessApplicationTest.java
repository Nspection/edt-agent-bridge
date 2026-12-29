package com.codepilot1c.core.internal;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.net.BindException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.google.gson.JsonParser;

public class HeadlessApplicationTest {
    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    @Test
    public void headlessSignalRestoresPreviousProcessProperties() {
        String previous = System.getProperty(HeadlessModeSignal.HEADLESS_PROPERTY);
        String previousApp = System.getProperty(HeadlessModeSignal.ECLIPSE_APPLICATION_PROPERTY);
        HeadlessModeSignal signal = HeadlessModeSignal.activate();
        try {
            assertTrue(HeadlessModeSignal.isActive());
            assertEquals(HeadlessModeSignal.APPLICATION_ID,
                    System.getProperty(HeadlessModeSignal.ECLIPSE_APPLICATION_PROPERTY));
        } finally {
            signal.restore();
        }
        assertEquals(previous, System.getProperty(HeadlessModeSignal.HEADLESS_PROPERTY));
        assertEquals(previousApp, System.getProperty(HeadlessModeSignal.ECLIPSE_APPLICATION_PROPERTY));
    }

    @Test
    public void requiresAnExactNonzeroPortAndRejectsExtraArguments() {
        assertEquals(52421, HeadlessApplication.parsePort(
                new String[] {"--control-dir", "isolated", "--port", "52421"}));
        for (String port : new String[] {"0", "-1", "65536", "invalid"}) {
            var e = assertThrows(RuntimeException.class, () -> HeadlessApplication.parsePort(
                    new String[] {"--port", port, "--control-dir", "isolated"}));
            assertEquals("invalid_port", e.getMessage());
        }
        HeadlessApplication.validateArguments(new String[] {"--port", "52421", "--control-dir", "isolated",
                "--configuration-dir", "config", "--workspace", "workspace"});
        assertThrows(RuntimeException.class, () -> HeadlessApplication.validateArguments(
                new String[] {"--port", "52421", "--control-dir", "isolated",
                        "--configuration-dir", "config", "--token", "unexpected"}));
    }

    @Test
    public void equinoxLocationKeepsSpacesCyrillicAndLiteralPercentEscapesDistinct() throws Exception {
        Path parent = folder.newFolder().toPath().toRealPath();
        URL rawParent = new URL("file", "", parent.toUri().getPath());
        Path workspace = Files.createDirectory(parent.resolve("Пустая область"));
        Path literalPercent = Files.createDirectory(parent.resolve("Пустая%20область"));
        Path literalUtf8Escapes = Files.createDirectory(parent.resolve("%D0%AF%20x"));
        Files.createDirectory(parent.resolve("Я x"));

        assertEquals(workspace,
                HeadlessApplication.equinoxFilePath(new URL(rawParent, "Пустая область")));
        assertEquals(literalPercent,
                HeadlessApplication.equinoxFilePath(new URL(rawParent, "Пустая%20область")));
        assertEquals(literalUtf8Escapes,
                HeadlessApplication.equinoxFilePath(new URL(rawParent, "%D0%AF%20x")));
    }

    @Test
    public void controlDirectoryCannotBeReusedAndReceiptsAreAtomicAndParseable() throws Exception {
        Path directory = folder.newFolder().toPath().toRealPath();
        String[] args = {"--control-dir", directory.toString(), "--port", "52421"};
        assertEquals(directory, HeadlessApplication.claimControlDirectory(args));
        HeadlessApplication.publish(directory, "ready", Map.of("pid", 42L, "port", 52421,
                "workspace", directory.toString(), "workbench", false));
        var receipt = JsonParser.parseString(Files.readString(directory.resolve("ready"))).getAsJsonObject();
        assertEquals(42L, receipt.get("pid").getAsLong());
        assertEquals(52421, receipt.get("port").getAsInt());
        assertEquals(directory.toString(), receipt.get("workspace").getAsString());
        assertFalse(receipt.get("workbench").getAsBoolean());
        try (var entries = Files.list(directory)) {
            assertEquals(2, entries.count());
        }
        var e = assertThrows(RuntimeException.class, () -> HeadlessApplication.claimControlDirectory(args));
        assertEquals("control_directory_in_use", e.getMessage());
    }

    @Test
    public void onlyTheOwnedStopFileOrEquinoxStopEndsTheWait() throws Exception {
        Path directory = folder.newFolder().toPath();
        Files.createFile(folder.newFolder().toPath().resolve("stop"));
        HeadlessApplication application = new HeadlessApplication();
        var entered = new CountDownLatch(1);
        var finished = new CountDownLatch(1);
        var failure = new AtomicReference<Throwable>();
        Thread thread = new Thread(() -> {
            entered.countDown();
            try {
                application.awaitStop(directory);
            } catch (InterruptedException e) {
                failure.set(e);
            } finally {
                finished.countDown();
            }
        });
        thread.setDaemon(true);
        thread.start();
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            assertFalse(finished.await(250, TimeUnit.MILLISECONDS));
            Files.createFile(directory.resolve("stop"));
            assertTrue(finished.await(2, TimeUnit.SECONDS));
            assertEquals(null, failure.get());
        } finally {
            application.stop();
        }
        Files.delete(directory.resolve("stop"));
        application.awaitStop(directory);
    }

    @Test
    public void busyPortClassificationDoesNotExposeExceptionText() {
        assertEquals("port_unavailable", HeadlessApplication.startupReason(
                new IllegalStateException("startup detail", new BindException("sensitive detail"))));
        assertEquals("headless_startup_failed",
                HeadlessApplication.startupReason(new IllegalStateException("sensitive detail")));
    }
}
