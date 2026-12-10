// SPDX-License-Identifier: AGPL-3.0-only
package com.codepilot1c.core.edt.external;

import static org.junit.Assert.assertThrows;

import java.util.UUID;

import org.junit.Test;

import com._1c.g5.v8.dt.platform.services.core.infobases.InfobaseReferences;

public class NativeExternalConversionTest {
    @Test public void lockWaitIsBoundedWhileAnotherThreadOwnsTheInfobase() throws Exception {
        var lock=new java.util.concurrent.locks.ReentrantLock();
        var worker=java.util.concurrent.Executors.newSingleThreadExecutor();
        lock.lock();
        try {
            var result=worker.submit(()->NativeExternalConversion.acquire(lock,10,java.util.concurrent.TimeUnit.MILLISECONDS));
            org.junit.Assert.assertFalse(result.get(1,java.util.concurrent.TimeUnit.SECONDS));
        } finally {
            lock.unlock();worker.shutdownNow();
        }
    }
    @Test
    public void requiresBothRegistrationIdAndAddress() {
        var expected = InfobaseReferences.newServerInfobaseReference("localhost:1541", "owned");
        var actual = InfobaseReferences.newServerInfobaseReference("localhost:1541", "owned");
        expected.setUuid(UUID.randomUUID());
        actual.setUuid(expected.getUuid());
        NativeExternalConversion.requireSameTarget(expected, actual);

        actual.setUuid(UUID.randomUUID());
        assertThrows(IllegalStateException.class, () -> NativeExternalConversion.requireSameTarget(expected, actual));

        var otherTarget = InfobaseReferences.newServerInfobaseReference("localhost:1541", "other");
        otherTarget.setUuid(expected.getUuid());
        assertThrows(IllegalStateException.class, () -> NativeExternalConversion.requireSameTarget(expected, otherTarget));
    }
}
