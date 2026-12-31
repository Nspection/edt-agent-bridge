// SPDX-License-Identifier: AGPL-3.0-only
package com.codepilot1c.core.edt.development;

import static org.junit.Assert.*;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.*;
import org.junit.Test;

public class ValidatedSnapshotTest {
    private static class Fake implements ValidatedSnapshot.Barrier {
        final List<String> calls = new ArrayList<>();
        boolean stable = true;

        public Object synchronize(ValidatedSnapshot.Deadline deadline) {
            calls.add("sync");
            return this;
        }
        public void validate(ValidatedSnapshot.Deadline deadline) throws Exception {
            calls.add("validate");
        }
        public boolean current(Object stamp, ValidatedSnapshot.Deadline deadline) {
            assertSame(this, stamp);
            calls.add("verify");
            return stable;
        }
        Map<String,Object> read() {
            calls.add("read");
            return Map.of("builders_busy", false, "check_id", "example", "total", 3);
        }
    }

    @Test public void confirmsOnlyAfterRecheckingCapturedState() throws Exception {
        Fake f = new Fake();
        var out = ValidatedSnapshot.request("test",5000,f,f::read);
        assertEquals(List.of("sync","validate","read","verify"),f.calls);
        assertEquals("completed",out.get("status"));
        assertEquals("example",out.get("check_id"));
        assertEquals(3,out.get("total"));
        for (String key : List.of("diagnostics_complete","diagnostics_actual","validation_completed","synchronized"))
            assertEquals(true,out.get(key));
    }

    @Test public void refusesStaleAndIncompleteSnapshots() {
        Fake f = new Fake();
        for (boolean busy : List.of(true,false)) {
            f.stable = busy;
            assertThrows(IllegalStateException.class, () ->
                    ValidatedSnapshot.request("test",5000,f,() -> Map.of("builders_busy",busy)));
        }
        assertThrows(IllegalStateException.class, () -> ValidatedSnapshot.request("test",5000,f,Map::of));
    }

    @Test public void timeoutDoesNotCaptureOrLeakProjectLock() throws Exception {
        Fake f = new Fake() {
            @Override public void validate(ValidatedSnapshot.Deadline deadline) throws Exception {
                new CountDownLatch(1).await();
            }
        };
        assertThrows(TimeoutException.class, () -> ValidatedSnapshot.request("slow",100,f,f::read));
        Fake retry = new Fake();
        ValidatedSnapshot.request("slow",5000,retry,retry::read);
        assertFalse(f.calls.contains("read"));
    }

    @Test public void sameProjectWaitsForCaptureButIndependentProjectCanProceed() throws Exception {
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var first = new Fake();
        var second = new Fake();
        var other = new Fake();
        var request = new FutureTask<>(() -> ValidatedSnapshot.request("shared",10000,first,() -> {
            started.countDown();
            release.await();
            return first.read();
        }));
        new Thread(request).start();
        try {
            assertTrue(started.await(5,TimeUnit.SECONDS));
            assertThrows(TimeoutException.class, () ->
                    ValidatedSnapshot.request("shared",100,second,second::read));
            assertTrue(second.calls.isEmpty());
            ValidatedSnapshot.request("other",5000,other,other::read);
        } finally {
            release.countDown();
        }
        assertEquals("completed", request.get(5,TimeUnit.SECONDS).get("status"));
    }

    @Test public void rejectsResidualMarkersFromDisabledChecks() {
        List<Map<String,Object>> rows = List.of(Map.of("check_id","first"),Map.of("check_id","first"),
                Map.of("message","model diagnostic"),Map.of("check_id","second"));
        var seen = new HashSet<String>();
        ValidatedSnapshot.verifyEnabled(rows,seen::add);
        assertEquals(Set.of("first","second"),seen);
        assertThrows(IllegalStateException.class, () -> ValidatedSnapshot.verifyEnabled(rows,"first"::equals));
    }

    @Test public void detectsDifferentMarkersOnReturnToIdenticalSources() throws Exception {
        var root = Files.createTempDirectory("validation-history").toRealPath();
        var file = root.resolve(".project");
        var deadline = new ValidatedSnapshot.Deadline(10000);
        try {
            Files.writeString(file,"B");
            var first = ValidatedSnapshot.inputDigest(ValidatedSnapshot.sources(root,deadline),"profile",deadline);
            Map<String,Object> a = Map.of("check_id","L","line",1);
            Map<String,Object> b = Map.of("check_id","L","line",2);
            var complete = ValidatedSnapshot.markerDigest(List.of(a,b,a));
            assertEquals("first_observation",ValidatedSnapshot.reconcile(root,first,complete));
            Files.writeString(file,"A");
            var other = ValidatedSnapshot.inputDigest(ValidatedSnapshot.sources(root,deadline),"profile",deadline);
            assertNotEquals(first,other);
            assertEquals("first_observation",ValidatedSnapshot.reconcile(root,other,complete));
            Files.delete(file);
            Files.writeString(file,"B");
            var again = ValidatedSnapshot.inputDigest(ValidatedSnapshot.sources(root,deadline),"profile",deadline);
            assertEquals(first,again);
            assertNotEquals(first,ValidatedSnapshot.inputDigest(ValidatedSnapshot.sources(root,deadline),"other",deadline));
            for (var mismatch : List.of(List.of(a,b),List.of(b,b,a),List.of(b,a,b,a))) {
                var ex = assertThrows(java.io.IOException.class, () ->
                        ValidatedSnapshot.reconcile(root,again,ValidatedSnapshot.markerDigest(mismatch)));
                assertTrue(ex.getMessage().contains("diagnostics_unconfirmed"));
            }
            assertEquals("matched",ValidatedSnapshot.reconcile(root,again,ValidatedSnapshot.markerDigest(List.of(a,a,b))));
        } finally {
            Files.deleteIfExists(file);
            Files.deleteIfExists(root.resolve("validation-consistency-v1.txt"));
            Files.delete(root);
        }
    }

    @Test public void rejectsInvalidTimeouts() {
        assertEquals(600000,ValidatedSnapshot.timeout(Map.of()));
        assertEquals(123,ValidatedSnapshot.timeout(Map.of("timeout_ms",123.0)));
        for (Object value : List.of(0,-1,1.25,"5",3600001,Long.MAX_VALUE))
            assertThrows(IllegalArgumentException.class, () -> ValidatedSnapshot.timeout(Map.of("timeout_ms",value)));
    }

    @Test public void detectsAddedDeletedAndEditedSources() throws Exception {
        var root = Files.createTempDirectory("validation");
        var src = Files.createDirectory(root.resolve("src"));
        var file = src.resolve("Module.bsl");
        try {
            var deadline = new ValidatedSnapshot.Deadline(5000);
            Files.createFile(root.resolve(".project"));
            var before = ValidatedSnapshot.sources(root,deadline);
            Files.writeString(file,"1");
            var added = ValidatedSnapshot.sources(root,deadline);
            assertNotEquals(before,added);
            Files.writeString(file,"12");
            assertNotEquals(added,ValidatedSnapshot.sources(root,deadline));
            Files.delete(file);
            assertEquals(before,ValidatedSnapshot.sources(root,deadline));
        } finally {
            Files.deleteIfExists(file);
            Files.deleteIfExists(root.resolve(".project"));
            Files.delete(src);
            Files.delete(root);
        }
    }
}
