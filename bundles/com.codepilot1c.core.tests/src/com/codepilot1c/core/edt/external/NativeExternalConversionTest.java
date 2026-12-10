// SPDX-License-Identifier: AGPL-3.0-only
package com.codepilot1c.core.edt.external;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com._1c.g5.v8.dt.platform.services.core.infobases.InfobaseReferences;
import com._1c.g5.v8.dt.platform.services.core.runtimes.execution.InfobaseUserAuthenticationException;
import com._1c.g5.v8.dt.platform.services.core.runtimes.execution.InfobaseUserNoAccessRightException;
import com._1c.g5.v8.dt.platform.services.core.runtimes.execution.RuntimeExecutionException;

public class NativeExternalConversionTest {
    @Rule public TemporaryFolder fixture = new TemporaryFolder();

    private static <T extends Exception> T fromEdtExecutor(T failure) {
        failure.setStackTrace(new StackTraceElement[]{new StackTraceElement(
                "com._1c.g5.v8.dt.platform.services.core.runtimes.execution.impl.AbstractRuntimeComponentExecutor",
                "executeRuntimeProcessCommand", "AbstractRuntimeComponentExecutor.java", 1)});
        return failure;
    }

    @Test
    public void completedNonzeroAllowsOwnedCleanupAndCorrectedRetry() throws Exception {
        var directory = fixture.newFolder().toPath();
        var artifact = directory.resolve("artifact.epf");
        var xml = Files.createDirectory(directory.resolve("failed-xml"));
        Files.writeString(xml.resolve("source.xml"), "fixture");
        var stages = new ArrayList<String>();
        var attempt = new NativeExternalConversion.Attempt();
        assertThrows(IllegalStateException.class, () -> attempt.dispatch(() -> {
            Files.writeString(artifact,"partial");
            throw fromEdtExecutor(new RuntimeExecutionException("localized SDK error", "platform"));
        }, stages::add));
        assertEquals(List.of("converter_failed"), stages);
        attempt.discardOwnedOutputs(artifact, xml, false);
        assertFalse(Files.exists(artifact));
        assertFalse(Files.exists(xml));

        var retry = new NativeExternalConversion.Attempt();
        var retryXml = Files.createDirectory(directory.resolve("retry-xml"));
        retry.dispatch(() -> Files.writeString(artifact,"corrected"), stages::add);
        retry.discardOwnedOutputs(artifact, retryXml, true);
        assertEquals("corrected", Files.readString(artifact));
        assertFalse(Files.exists(retryXml));
    }

    @Test
    public void acceptsTypedFailuresOnlyFromKnownCompletedSdkBoundary() {
        assertTrue(NativeExternalConversion.completedProcessFailure(
                fromEdtExecutor(new InfobaseUserAuthenticationException("localized"))));
        assertTrue(NativeExternalConversion.completedProcessFailure(
                fromEdtExecutor(new InfobaseUserNoAccessRightException("localized"))));
        assertFalse(NativeExternalConversion.completedProcessFailure(new RuntimeExecutionException("foreign failure")));
        assertFalse(NativeExternalConversion.completedProcessFailure(
                fromEdtExecutor(new RuntimeExecutionException("ambiguous", new IOException()))));
    }

    @Test
    public void wrappedInterruptionKeepsOwnedConverterEvidence() throws Exception {
        var directory = fixture.newFolder().toPath();
        var artifact = Files.writeString(directory.resolve("artifact.epf"), "partial");
        var xml = Files.createDirectory(directory.resolve("xml"));
        Files.writeString(xml.resolve("source.xml"), "fixture");
        var stages = new ArrayList<String>();
        var attempt = new NativeExternalConversion.Attempt();
        try {
            assertThrows(IllegalStateException.class, () -> attempt.dispatch(() -> {
                throw fromEdtExecutor(new RuntimeExecutionException(new InterruptedException()));
            }, stages::add));
            assertTrue(Thread.currentThread().isInterrupted());
            attempt.discardOwnedOutputs(artifact, xml, false);
            assertTrue(stages.isEmpty());
            assertTrue(Files.exists(artifact));
            assertTrue(Files.exists(xml.resolve("source.xml")));
        } finally {
            Thread.interrupted();
        }
    }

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
