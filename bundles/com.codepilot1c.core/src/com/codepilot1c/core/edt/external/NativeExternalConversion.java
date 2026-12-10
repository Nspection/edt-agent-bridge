// SPDX-License-Identifier: AGPL-3.0-only
package com.codepilot1c.core.edt.external;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Objects;
import java.util.function.Supplier;
import java.util.function.Consumer;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Lock;

import org.eclipse.core.resources.IProject;
import org.eclipse.core.runtime.IStatus;
import org.eclipse.core.runtime.NullProgressMonitor;
import org.eclipse.emf.ecore.EObject;

import com._1c.g5.v8.dt.export.IExportOperationFactory;
import com._1c.g5.v8.dt.export.IExportServiceRegistry;
import com._1c.g5.v8.dt.platform.services.model.InfobaseReference;
import com._1c.g5.v8.dt.platform.version.Version;
import com.codepilot1c.core.edt.infobase.InfobasePaths;
import com._1c.g5.v8.dt.platform.services.core.runtimes.execution.InfobaseUserAuthenticationException;
import com._1c.g5.v8.dt.platform.services.core.runtimes.execution.InfobaseUserNoAccessRightException;
import com._1c.g5.v8.dt.platform.services.core.runtimes.execution.RuntimeExecutionArguments;
import com._1c.g5.v8.dt.platform.services.core.runtimes.execution.RuntimeExecutionException;
import com.codepilot1c.core.edt.runtime.EdtRuntimeGateway;
import com.codepilot1c.core.edt.runtime.EdtRuntimeService;

/** Same SDK export and Designer conversion as the dumper, with an explicitly verified target. */
final class NativeExternalConversion {
    private NativeExternalConversion() {}

    static final long LOCK_WAIT_SECONDS = 15;
    private static final String EDT_EXECUTOR =
            "com._1c.g5.v8.dt.platform.services.core.runtimes.execution.impl.AbstractRuntimeComponentExecutor";

    @FunctionalInterface
    interface ConverterCommand {
        void run() throws Exception;
    }

    /** The stock EDT executor reports these errors only after waitFor returned. */
    static boolean completedProcessFailure(Throwable failure) {
        Class<?> type = failure.getClass();
        if (failure.getCause() != null || (type != RuntimeExecutionException.class
                && type != InfobaseUserAuthenticationException.class
                && type != InfobaseUserNoAccessRightException.class))
            return false;
        StackTraceElement[] origin = failure.getStackTrace();
        return origin.length != 0 && EDT_EXECUTOR.equals(origin[0].getClassName())
                && "executeRuntimeProcessCommand".equals(origin[0].getMethodName());
    }

    private static boolean interrupted(Throwable failure) {
        for (int i=0; i<16 && failure!=null; ++i, failure=failure.getCause()) {
            if (failure instanceof InterruptedException) return true;
        }
        return false;
    }

    static final class Attempt {
        private boolean dispatched;
        private boolean exitProved;

        void dispatch(ConverterCommand converter, Consumer<String> progress) throws Exception {
            dispatched = true;
            try {
                converter.run();
                exitProved = true;
            } catch (Exception failure) {
                if (interrupted(failure)) Thread.currentThread().interrupt();
                if (!completedProcessFailure(failure))
                    throw new IllegalStateException("EDT converter did not prove the external build outcome",failure);
                exitProved = true;
                progress.accept("converter_failed");
                throw new IllegalStateException("EDT converter exited with a build error ("+
                        failure.getClass().getSimpleName()+")",failure);
            }
        }

        void discardOwnedOutputs(Path artifact, Path xmlRoot, boolean completed) throws Exception {
            // Designer may still own these paths after an unproven SDK exit.
            if (dispatched && !exitProved) return;
            try {
                if (!completed) Files.deleteIfExists(artifact);
            } finally {
                try (var files = Files.walk(xmlRoot)) {
                    for (Path path : files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
                }
            }
        }
    }

    static boolean acquire(Lock lock,long timeout,TimeUnit unit) throws InterruptedException {
        return lock.tryLock(timeout,unit);
    }

    static void convert(IProject project, Version version, EObject object, Path artifact,
            Supplier<InfobaseReference> verifiedBase, Consumer<String> progress)
            throws Exception {
        Objects.requireNonNull(version, "Missing external project platform version");
        var monitor = new NullProgressMonitor();
        progress.accept("exporting_xml");
        Path xmlRoot = Files.createTempDirectory(artifact.getParent(), "xml-");
        boolean completed = false;
        var attempt = new Attempt();
        try {
            var factory = EdtSdkExport.service(IExportOperationFactory.class);
            var support = EdtSdkExport.service(IExportServiceRegistry.class).getExportFileSupport(version);
            Path source = xmlRoot.resolve(support.getOutputPath(object, version)).normalize();
            if (!source.startsWith(xmlRoot) || source.equals(xmlRoot)) {
                throw new IllegalStateException("EDT returned an invalid external object export path");
            }
            IStatus status = factory.createExportOperation(xmlRoot, version, object).run(monitor);
            if (status == null || status.matches(IStatus.ERROR | IStatus.CANCEL)
                    || !Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)) {
                throw new IllegalStateException("EDT did not export the external object XML");
            }

            progress.accept("checking_target");
            var gateway = new EdtRuntimeGateway();
            var manager = gateway.getInfobaseManager();
            var expected = verifiedBase.get();
            var registration = manager.findInfobaseByUuid(expected.getUuid())
                    .orElseThrow(() -> new IllegalStateException("External Native infobase registration missing"));
            requireSameTarget(expected, registration);
            var target = org.eclipse.emf.ecore.util.EcoreUtil.copy(registration);
            var lock = manager.getLock(registration);
            progress.accept("waiting_infobase_lock");
            if(!acquire(lock,LOCK_WAIT_SECONDS,TimeUnit.SECONDS))
                throw new IllegalStateException("External Native infobase lock wait timed out before conversion");
            try {
                progress.accept("resolving_converter");
                requireSameTarget(target, verifiedBase.get());
                requireSameTarget(target, manager.findInfobaseByUuid(registration.getUuid()).orElse(null));
                var runtime = new EdtRuntimeService().resolveThickClientInfo(project, target, null);
                if (runtime == null) {
                    throw new IllegalStateException("EDT could not resolve the selected infobase platform");
                }
                var registered = manager.findInfobaseByUuid(target.getUuid()).orElse(null);
                requireSameTarget(target, registered);
                var saved = gateway.getInfobaseAccessManager().resolveSettings(registered);
                if (saved == null) {
                    throw new IllegalStateException("EDT could not resolve access to the selected infobase");
                }
                var access = new RuntimeExecutionArguments();
                access.setAccess(saved.access());
                if (saved.userName() != null && !saved.userName().isEmpty()) access.setUsername(saved.userName());
                if (saved.password() != null && !saved.password().isEmpty()) access.setPassword(saved.password());
                requireSameTarget(target, verifiedBase.get());
                requireSameTarget(target, manager.findInfobaseByUuid(target.getUuid()).orElse(null));
                progress.accept("converting_epf");
                // Revalidate after publishing progress and before entering the SDK.
                try {
                    requireSameTarget(target, verifiedBase.get());
                    requireSameTarget(target, manager.findInfobaseByUuid(target.getUuid()).orElse(null));
                } catch (RuntimeException|LinkageError changed) {
                    progress.accept("conversion_not_dispatched");
                    throw changed;
                }
                attempt.dispatch(() -> runtime.launcher().convertXmlExternalToBinary(
                        runtime.component(), target, access, source, artifact), progress);
                progress.accept("verifying_epf");
                requireSameTarget(target, verifiedBase.get());
                requireSameTarget(target, manager.findInfobaseByUuid(registration.getUuid()).orElse(null));
                completed = true;
            } finally {
                lock.unlock();
            }
        } finally {
            attempt.discardOwnedOutputs(artifact, xmlRoot, completed);
        }
    }

    static void requireSameTarget(InfobaseReference expected, InfobaseReference actual) {
        if (actual == null || expected.getUuid() == null || !expected.getUuid().equals(actual.getUuid())
                || expected.getConnectionString() == null || actual.getConnectionString() == null
                || !identity(expected).equals(identity(actual))) {
            throw new IllegalStateException("External Native infobase UUID or address changed");
        }
    }

    private static String identity(InfobaseReference base) {
        return InfobasePaths.connectionIdentity(base.getConnectionString().asConnectionString());
    }
}
