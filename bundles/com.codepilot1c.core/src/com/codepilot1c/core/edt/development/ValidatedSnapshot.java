// SPDX-License-Identifier: AGPL-3.0-only
package com.codepilot1c.core.edt.development;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.locks.ReentrantLock;
import org.eclipse.core.resources.*;
import org.eclipse.core.runtime.NullProgressMonitor;
import org.eclipse.core.runtime.jobs.Job;
import org.osgi.framework.FrameworkUtil;
import com._1c.g5.v8.dt.core.platform.IWorkspaceOrchestrator;
import com._1c.g5.v8.dt.validation.marker.v2.IMarkerManagerV2;
import com.codepilot1c.core.internal.VibeCorePlugin;

/** Opt-in EDT validation barrier. Legacy marker-only reads remain immediate. */
public final class ValidatedSnapshot {
    private ValidatedSnapshot() {}
    private static final ConcurrentMap<String,ReentrantLock> LOCKS = new ConcurrentHashMap<>();
    private static final ExecutorService WORKERS = new ThreadPoolExecutor(0, 4, 30, TimeUnit.SECONDS,
            new SynchronousQueue<>(), task -> {
                Thread t = new Thread(task, "Bridge validated snapshot");
                t.setDaemon(true);
                return t;
            });

    public static int timeout(Map<String,Object> args) {
        Object value = args.getOrDefault("timeout_ms", 600000);
        if (!(value instanceof Number number) || number.doubleValue() != number.intValue()
                || number.intValue() < 1 || number.intValue() > 3600000)
            throw new IllegalArgumentException("timeout_ms must be an integer in 1..3600000");
        return number.intValue();
    }

    interface Barrier {
        Object synchronize(Deadline deadline) throws Exception;
        void validate(Deadline deadline) throws Exception;
        boolean current(Object stamp, Deadline deadline) throws Exception;
    }

    static final class Deadline extends NullProgressMonitor {
        final long start = System.nanoTime();
        final long limit;
        volatile String phase = "queue";
        Deadline(int ms) { limit = start + TimeUnit.MILLISECONDS.toNanos(ms); }
        long remaining() throws TimeoutException {
            long nanos = limit - System.nanoTime();
            if (nanos <= 0 || isCanceled()) throw new TimeoutException("validation_timeout during " + phase);
            return Math.max(1, TimeUnit.NANOSECONDS.toMillis(nanos));
        }
        @Override public boolean isCanceled() {
            return super.isCanceled() || Thread.currentThread().isInterrupted() || limit - System.nanoTime() <= 0;
        }
    }

    public static Map<String,Object> changes(ChangeCheckService service, String project,
            List<String> files, String baseline, String run, int timeout) throws Exception {
        var barrier = new EdtBarrier(project);
        return request(project, timeout, barrier,
                () -> service.changes(project, files, baseline, run, barrier::verifyMarkers));
    }

    static Map<String,Object> request(String name, int ms, Barrier barrier,
            Callable<Map<String,Object>> capture) throws Exception {
        Deadline deadline = new Deadline(ms);
        Future<Map<String,Object>> task;
        try {
            task = WORKERS.submit(() -> {
                var lock = LOCKS.computeIfAbsent(name, key -> new ReentrantLock(true));
                if (!lock.tryLock(deadline.remaining(), TimeUnit.MILLISECONDS))
                    throw new TimeoutException("validation_timeout during queue");
                try {
                    deadline.phase = "synchronization";
                    long start = System.nanoTime();
                    Object stamp = barrier.synchronize(deadline);
                    deadline.remaining();
                    long synced = System.nanoTime();
                    deadline.phase = "validation";
                    barrier.validate(deadline);
                    deadline.remaining();
                    long validated = System.nanoTime();
                    deadline.phase = "snapshot";
                    var result = new LinkedHashMap<>(capture.call());
                    if (!Boolean.FALSE.equals(result.get("builders_busy")) || !barrier.current(stamp,deadline))
                        throw new IllegalStateException("diagnostics_unconfirmed: project changed or validation pending");
                    deadline.remaining();
                    long finished = System.nanoTime();
                    result.put("status","completed");
                    result.put("synchronized",true);
                    result.put("validation_completed",true);
                    result.put("diagnostics_actual",true);
                    result.put("diagnostics_complete",true);
                    result.put("synchronization_ms",TimeUnit.NANOSECONDS.toMillis(synced-start));
                    result.put("validation_ms",TimeUnit.NANOSECONDS.toMillis(validated-synced));
                    result.put("snapshot_ms",TimeUnit.NANOSECONDS.toMillis(finished-validated));
                    result.put("duration_ms",TimeUnit.NANOSECONDS.toMillis(finished-deadline.start));
                    return result;
                } finally {
                    lock.unlock();
                }
            });
        } catch (RejectedExecutionException full) {
            throw new IllegalStateException("validation_capacity_busy",full);
        }
        try {
            return task.get(deadline.remaining(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException timeout) {
            throw new TimeoutException("validation_timeout during " + deadline.phase);
        } catch (ExecutionException failed) {
            Throwable cause = failed.getCause();
            if (cause instanceof Exception e) throw e;
            throw new IllegalStateException("EDT validation unavailable",cause);
        } finally {
            deadline.setCanceled(true);
            task.cancel(true);
        }
    }

    record Stamp(long size, FileTime modified, Object key) {}
    static Map<Path,Stamp> sources(Path root, Deadline deadline) throws IOException {
        var result = new HashMap<Path,Stamp>();
        for (String part : List.of("src","DT-INF",".settings",".project")) {
            Path entry = root.resolve(part);
            if (Files.notExists(entry, LinkOption.NOFOLLOW_LINKS)) continue;
            Files.walkFileTree(entry, new SimpleFileVisitor<Path>() {
                @Override public FileVisitResult preVisitDirectory(Path p, BasicFileAttributes a) throws IOException {
                    if (a.isOther() || a.isSymbolicLink()) throw new IOException("Linked project directory");
                    return FileVisitResult.CONTINUE;
                }
                @Override public FileVisitResult visitFile(Path p, BasicFileAttributes a) throws IOException {
                    if (!a.isRegularFile() || a.isSymbolicLink() || a.isOther()) throw new IOException("Linked project file");
                    if (deadline.isCanceled()) throw new IOException("validation_timeout");
                    result.put(p, new Stamp(a.size(), a.lastModifiedTime(), a.fileKey()));
                    return FileVisitResult.CONTINUE;
                }
            });
        }
        if (result.isEmpty()) throw new IOException("No EDT project sources");
        return result;
    }

    static void verifyEnabled(List<Map<String,Object>> markers, java.util.function.Predicate<String> enabled) {
        var checked = new HashSet<String>();
        for (var marker : markers) {
            if (marker.get("check_id") instanceof String id && checked.add(id) && !enabled.test(id))
                throw new IllegalStateException("diagnostics_unconfirmed: markers from a disabled check. "
                        + "Verify the active EDT validation profile and rebuild the project index.");
        }
    }

    private static final class EdtBarrier implements Barrier {
        private final String name;
        private IProject project;
        private VibeCorePlugin plugin;
        private Object profile;
        EdtBarrier(String name) { this.name = name; }

        @Override public Object synchronize(Deadline deadline) throws Exception {
            project = ResourcesPlugin.getWorkspace().getRoot().getProject(name);
            if (!project.isOpen() || project.getLocation() == null) throw new IOException("Open local project required");
            plugin = Objects.requireNonNull(VibeCorePlugin.getDefault(), "EDT runtime unavailable");
            var context = FrameworkUtil.getBundle(ValidatedSnapshot.class).getBundleContext();
            var ref = Objects.requireNonNull(context.getServiceReference(IWorkspaceOrchestrator.class), "EDT orchestrator unavailable");
            try {
                var orchestrator = context.getService(ref);
                if (!orchestrator.isStarted(project))
                    orchestrator.waitUntilStarted(project,Duration.ofMillis(deadline.remaining()));
                if (!orchestrator.isStarted(project)) throw new IOException("EDT project initialization incomplete");
            } finally { context.ungetService(ref); }
            var stamp = sources(project.getLocation().toFile().toPath().toRealPath(),deadline);
            project.refreshLocal(IResource.DEPTH_INFINITE,deadline);
            deadline.remaining();
            plugin.getBmModelManager().waitModelSynchronization(project);
            return stamp;
        }

        private Object activeProfile() throws IOException {
            var repo = plugin.getCheckRepository();
            var model = plugin.getDtProjectManager().getDtProject(project);
            if (model == null || repo.getCheckUids().getOrDefault(model,Set.of()).isEmpty())
                throw new IOException("EDT check settings unavailable");
            return Objects.requireNonNull(repo.getActiveSettingsProfile(project),"EDT validation profile unavailable");
        }

        // A changed profile can leave persisted markers even after EDT reports an idle project.
        // Reject the whole snapshot instead of silently filtering out inconsistent diagnostics.
        private void verifyMarkers(List<Map<String,Object>> markers) {
            var repo = plugin.getCheckRepository();
            verifyEnabled(markers, id -> {
                var uid = repo.getUidForShortUid(id,project);
                if (uid == null) return true; // Model diagnostic without a registered check.
                var settings = repo.getSettings(uid,project);
                return settings != null && settings.isEnabled();
            });
        }

        @Override public void validate(Deadline deadline) throws Exception {
            var jobs = Job.getJobManager();
            jobs.join(ResourcesPlugin.FAMILY_AUTO_BUILD,deadline);
            jobs.join(ResourcesPlugin.FAMILY_MANUAL_BUILD,deadline);
            deadline.remaining();
            profile = activeProfile();
            project.build(IncrementalProjectBuilder.INCREMENTAL_BUILD,deadline);
            plugin.getBmModelManager().waitModelSynchronization(project);
            var derived = plugin.getDerivedDataManagerProvider().get(project);
            if (!derived.waitAllComputations(deadline.remaining()) || !derived.isAllComputed())
                throw new IOException("EDT validation incomplete");
            var context = FrameworkUtil.getBundle(ValidatedSnapshot.class).getBundleContext();
            var ref = Objects.requireNonNull(context.getServiceReference(IMarkerManagerV2.class),"EDT markers unavailable");
            try { context.getService(ref).commit(List.of(project)); }
            finally { context.ungetService(ref); }
        }

        @Override public boolean current(Object stamp, Deadline deadline) throws Exception {
            return project.isAccessible() && profile.equals(activeProfile())
                    && stamp.equals(sources(project.getLocation().toFile().toPath().toRealPath(),deadline))
                    && project.isSynchronized(IResource.DEPTH_INFINITE)
                    && plugin.getDerivedDataManagerProvider().get(project).isAllComputed();
        }
    }
}
