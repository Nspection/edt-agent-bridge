// SPDX-License-Identifier: AGPL-3.0-only
package com.codepilot1c.core.edt.development;

import static org.junit.Assert.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class ChangeCheckRetentionTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();
    private String previousSetting;
    private Path root;

    @Before public void setUp() throws IOException {
        previousSetting = System.clearProperty(ChangeCheckRetention.PROPERTY);
        root = temporary.getRoot().toPath().toRealPath();
    }

    @After public void restoreSetting() {
        if (previousSetting == null) System.clearProperty(ChangeCheckRetention.PROPERTY);
        else System.setProperty(ChangeCheckRetention.PROPERTY, previousSetting);
    }

    @Test public void baselineAndReportSavesPruneExpiredSnapshotsAndPreserveForeignFiles() throws Exception {
        var backend = new ChangeCheckServiceTest.Backend();
        var service = new ChangeCheckService(root, backend);
        String old = (String) service.baseline("Old", null).get("baseline_id");
        String recent = (String) service.baseline("Recent", null).get("baseline_id");
        age(snapshot(old), 8);
        age(snapshot(recent), 6);

        String legacyJson = ChangeCheckSnapshots.JSON.toJson(backend.capture("Legacy", null));
        String legacy = "check-" + UUID.nameUUIDFromBytes(("baseline:" + legacyJson).getBytes(StandardCharsets.UTF_8));
        Path legacyFile = Files.writeString(root.resolve(legacy + ".json"), legacyJson);
        age(legacyFile, 8);

        Path foreign = Files.writeString(root.resolve("check-" + UUID.nameUUIDFromBytes(new byte[]{1}) + ".snapshot"), "foreign");
        Path foreignJson = Files.writeString(root.resolve("check-" + UUID.nameUUIDFromBytes(new byte[]{2}) + ".json"), legacyJson);
        Path activeWrite = Files.writeString(root.resolve("check-active.tmp"), "in progress");
        Path backup = Files.writeString(root.resolve(old + ".snapshot.bak"), "backup");
        Path foreignDir = Files.createDirectory(root.resolve("check-" + UUID.nameUUIDFromBytes(new byte[]{3}) + ".snapshot"));
        for (Path path : List.of(foreign, foreignJson, activeWrite, backup, foreignDir)) age(path, 9);

        String baseline = (String) service.baseline("Fixture", null).get("baseline_id");
        assertFalse(Files.exists(snapshot(old)));
        assertFalse(Files.exists(legacyFile));
        assertTrue(Files.exists(snapshot(recent)));
        for (Path path : List.of(foreign, foreignJson, activeWrite, backup, foreignDir)) assertTrue(Files.exists(path));
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> service.details("Old", old, "files", 0, 10)).getMessage().contains("expired"));

        age(snapshot(baseline), 8);
        var report = service.changes("Fixture", null, baseline, null);
        assertEquals(true, report.get("new_diagnostics_known"));
        assertTrue(Files.exists(snapshot(baseline)));
        assertTrue(Files.getLastModifiedTime(snapshot(baseline)).toInstant().isAfter(Instant.now().minus(1, ChronoUnit.DAYS)));
        String check = (String) report.get("check_id");
        age(snapshot(check), 8);
        assertEquals(1, service.details("Fixture", check, "files", 0, 10).get("total"));
        service.baseline("Next", null);
        assertTrue(Files.exists(snapshot(check)));
    }

    @Test public void identicalSavesRenewTheSameIdAndRetentionCanBeDisabled() throws Exception {
        assertEquals(7, ChangeCheckRetention.configuredDays(null));
        assertEquals(7, ChangeCheckRetention.configuredDays("-1"));
        assertEquals(7, ChangeCheckRetention.configuredDays("invalid"));
        System.setProperty(ChangeCheckRetention.PROPERTY, "0");
        var service = new ChangeCheckService(root, new ChangeCheckServiceTest.Backend());
        String old = (String) service.baseline("Old", null).get("baseline_id");
        age(snapshot(old), 8);
        FileTime aged = Files.getLastModifiedTime(snapshot(old));
        service.baseline("Fixture", null);
        assertEquals(aged, Files.getLastModifiedTime(snapshot(old)));

        System.setProperty(ChangeCheckRetention.PROPERTY, "1");
        var enabled = new ChangeCheckService(root, new ChangeCheckServiceTest.Backend());
        assertEquals(old, enabled.baseline("Old", null).get("baseline_id"));
        assertTrue(Files.getLastModifiedTime(snapshot(old)).compareTo(aged) > 0);
        String expire = (String) enabled.baseline("Expire", null).get("baseline_id");
        age(snapshot(expire), 2);
        enabled.changes("Fixture", null, null, null);
        assertFalse(Files.exists(snapshot(expire)));
    }

    @Test public void independentServicesCanConcurrentlySaveAndReadTheSameSnapshots() throws Exception {
        var first = new ChangeCheckService(root, new ChangeCheckServiceTest.Backend());
        String baseline = (String) first.baseline("Fixture", null).get("baseline_id");
        String old = (String) first.baseline("Old", null).get("baseline_id");
        age(snapshot(old), 8);
        var second = new ChangeCheckService(root, new ChangeCheckServiceTest.Backend());
        var pool = Executors.newFixedThreadPool(2);
        var start = new CountDownLatch(1);
        try {
            var a = pool.submit(() -> saveAndRead(first, baseline, start));
            var b = pool.submit(() -> saveAndRead(second, baseline, start));
            start.countDown();
            assertEquals(a.get(10, TimeUnit.SECONDS), b.get(10, TimeUnit.SECONDS));
            assertFalse(Files.exists(snapshot(old)));
            assertTrue(Files.exists(snapshot(baseline)));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test public void cleanupPreservesAFileSymlink() throws Exception {
        Path outside = Files.createDirectory(root.resolve("outside"));
        var isolated = new ChangeCheckService(outside, new ChangeCheckServiceTest.Backend());
        String id = (String) isolated.baseline("Outside", null).get("baseline_id");
        Path target = outside.resolve(id + ".snapshot");
        age(target, 8);
        Path link = snapshot(id);
        try {
            Files.createSymbolicLink(link, target);
        } catch (IOException | UnsupportedOperationException unavailable) {
            Assume.assumeNoException(unavailable);
        }
        var service = new ChangeCheckService(root, new ChangeCheckServiceTest.Backend());
        service.baseline("Fixture", null);
        assertTrue(Files.isSymbolicLink(link));
        assertTrue(Files.exists(target));
    }

    @Test public void directoryLinkCannotRedirectRetentionThroughAnAncestor() throws Exception {
        Path target = Files.createDirectories(root.resolve("outside/checks"));
        var backend = new ChangeCheckServiceTest.Backend();
        var outside = new ChangeCheckService(target, backend);
        String old = (String) outside.baseline("Outside", null).get("baseline_id");
        Path snapshot = target.resolve(old + ".snapshot");
        age(snapshot, 8);
        Path link = root.resolve("redirect");
        if (System.getProperty("os.name").startsWith("Windows")) {
            Process mklink = new ProcessBuilder("cmd.exe", "/d", "/c", "mklink", "/J",
                    link.toString(), target.getParent().toString()).redirectErrorStream(true).start();
            Assume.assumeTrue(mklink.waitFor(10, TimeUnit.SECONDS) && mklink.exitValue() == 0);
        } else {
            Files.createSymbolicLink(link, target.getParent());
        }
        try {
            assertThrows(IOException.class, () -> new ChangeCheckService(link.resolve("checks"), backend));
            assertThrows(IOException.class, () -> new ChangeCheckService(link.resolve("missing"), backend));
            assertTrue(Files.exists(snapshot));
            assertFalse(Files.exists(target.getParent().resolve("missing"), LinkOption.NOFOLLOW_LINKS));
        } finally {
            Files.deleteIfExists(link);
        }
    }

    private static String saveAndRead(ChangeCheckService service, String baseline, CountDownLatch start) throws Exception {
        assertTrue(start.await(10, TimeUnit.SECONDS));
        String id = (String) service.changes("Fixture", null, baseline, null).get("check_id");
        assertEquals(1, service.details("Fixture", id, "files", 0, 10).get("total"));
        return id;
    }

    private Path snapshot(String id) {
        return root.resolve(id + ".snapshot");
    }

    private static void age(Path file, int days) throws IOException {
        Files.setLastModifiedTime(file, FileTime.from(Instant.now().minus(days, ChronoUnit.DAYS)));
    }
}
