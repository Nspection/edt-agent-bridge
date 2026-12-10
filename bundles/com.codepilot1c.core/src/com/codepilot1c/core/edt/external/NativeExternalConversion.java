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
import com._1c.g5.v8.dt.platform.services.core.runtimes.execution.RuntimeExecutionArguments;
import com.codepilot1c.core.edt.runtime.EdtRuntimeGateway;
import com.codepilot1c.core.edt.runtime.EdtRuntimeService;

/** Same SDK export and Designer conversion as the dumper, with an explicitly verified target. */
final class NativeExternalConversion {
    private NativeExternalConversion() {}

    static final long LOCK_WAIT_SECONDS = 15;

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
        boolean conversionDispatched = false;
        boolean conversionReturned = false;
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
                conversionDispatched = true;
                try {
                    runtime.launcher().convertXmlExternalToBinary(runtime.component(), target, access, source, artifact);
                    conversionReturned = true;
                } catch (Exception failure) {
                    if(failure instanceof InterruptedException)Thread.currentThread().interrupt();
                    throw new IllegalStateException("EDT converter did not prove the external build outcome",failure);
                }
                progress.accept("verifying_epf");
                requireSameTarget(target, verifiedBase.get());
                requireSameTarget(target, manager.findInfobaseByUuid(registration.getUuid()).orElse(null));
                completed = true;
            } finally {
                lock.unlock();
            }
        } finally {
            // On an unproven SDK exit Designer may still own these paths.
            if(!conversionDispatched||conversionReturned){
                try {
                    if (!completed) Files.deleteIfExists(artifact);
                } finally {
                    try (var files = Files.walk(xmlRoot)) {
                        for (Path path : files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
                    }
                }
            }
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
