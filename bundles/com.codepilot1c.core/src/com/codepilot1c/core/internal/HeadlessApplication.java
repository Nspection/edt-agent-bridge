/* SPDX-License-Identifier: AGPL-3.0-only */
package com.codepilot1c.core.internal;

import java.io.IOException;
import java.net.BindException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.core.runtime.CoreException;
import org.eclipse.core.runtime.IStatus;
import org.eclipse.core.runtime.Platform;
import org.eclipse.core.runtime.URIUtil;
import org.eclipse.equinox.app.IApplication;
import org.eclipse.equinox.app.IApplicationContext;
import org.eclipse.osgi.service.datalocation.Location;
import org.eclipse.ui.PlatformUI;

import com.codepilot1c.core.mcp.host.McpHostConfigStore;
import com.google.gson.Gson;

/** Runs the Bridge MCP host in an Equinox process with no EDT workbench. */
public final class HeadlessApplication implements IApplication {
    private static final int EXIT_FAILURE = 1;
    private static final String CONTROL_DIR = "--control-dir";
    private static final String PORT = "--port";
    private static final String WORKSPACE = "--workspace";
    private static final String CONFIGURATION = "--configuration-dir";
    private static final Gson JSON = new Gson();

    private final CountDownLatch stopRequested = new CountDownLatch(1);

    @Override
    public Object start(IApplicationContext context) {
        HeadlessModeSignal signal = HeadlessModeSignal.activate();
        Path control = null;
        try {
            String[] args = (String[]) context.getArguments().get(IApplicationContext.APPLICATION_ARGS);
            control = claimControlDirectory(args);
            validateArguments(args);
            int port = parsePort(args);
            if (McpHostConfigStore.headlessBearerToken().isEmpty()) {
                throw new StartupFailure("missing_bearer_token");
            }
            Path workspace = lockWorkspace(args);
            if (PlatformUI.isWorkbenchRunning()) {
                throw new StartupFailure("workbench_running");
            }
            try {
                com.codepilot1c.core.edt.development.BridgeCheckRules.contributeStartupChecks(
                        org.osgi.framework.FrameworkUtil.getBundle(HeadlessApplication.class));
                EdtRuntimeBootstrap.activate();
            } catch (RuntimeException | LinkageError e) {
                throw new StartupFailure("edt_bootstrap_failed");
            }
            try (var host = VibeCorePlugin.startHeadlessMcpHost(port)) {
                context.applicationRunning();
                publish(control, "ready", Map.of("pid", ProcessHandle.current().pid(), "port", port,
                        "workspace", workspace.toString(), "workbench", PlatformUI.isWorkbenchRunning()));
                awaitStop(control);
            } finally {
                Files.deleteIfExists(control.resolve("ready"));
            }
            try {
                IStatus saved = ResourcesPlugin.getWorkspace().save(true, null);
                if (saved.matches(IStatus.ERROR | IStatus.CANCEL)) {
                    throw new StartupFailure("workspace_save_failed");
                }
            } catch (CoreException e) {
                throw new StartupFailure("workspace_save_failed");
            }
            return EXIT_OK;
        } catch (StartupFailure e) {
            return reportFailure(control, e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return reportFailure(control, "interrupted");
        } catch (IOException | RuntimeException | LinkageError e) {
            return reportFailure(control, startupReason(e));
        } finally {
            signal.restore();
        }
    }

    @Override
    public void stop() {
        stopRequested.countDown();
    }

    void awaitStop(Path control) throws InterruptedException {
        while (!Files.isRegularFile(control.resolve("stop"), LinkOption.NOFOLLOW_LINKS)
                && !stopRequested.await(100, TimeUnit.MILLISECONDS)) {
            // A process supervisor can request a graceful stop through its private control directory.
        }
    }

    static Path claimControlDirectory(String[] args) throws IOException {
        String value = argument(args, CONTROL_DIR);
        Path directory = Path.of(value);
        if (!directory.isAbsolute() || !Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
            throw new StartupFailure("invalid_control_directory");
        }
        directory = directory.toRealPath();
        try (var entries = Files.list(directory)) {
            if (entries.findAny().isPresent()) {
                throw new StartupFailure("control_directory_in_use");
            }
        }
        // CREATE_NEW makes claiming the directory exclusive even for concurrent launches.
        try {
            Files.createFile(directory.resolve(".claimed"));
        } catch (java.nio.file.FileAlreadyExistsException e) {
            throw new StartupFailure("control_directory_in_use");
        }
        return directory;
    }

    static int parsePort(String[] args) {
        try {
            int port = Integer.parseInt(argument(args, PORT));
            if (port >= 1 && port <= 65535) {
                return port;
            }
        } catch (NumberFormatException e) {
            // Do not log argument values.
        }
        throw new StartupFailure("invalid_port");
    }

    static void validateArguments(String[] args) {
        if (args.length != 8) {
            throw new StartupFailure("invalid_arguments");
        }
        for (String name : new String[] {CONTROL_DIR, PORT, WORKSPACE, CONFIGURATION}) {
            argument(args, name);
        }
    }

    private static String argument(String[] args, String name) {
        if (args != null) {
            for (int i = 0; i + 1 < args.length; i += 2) {
                if (name.equals(args[i]) && !args[i + 1].isBlank()) {
                    return args[i + 1];
                }
            }
        }
        throw new StartupFailure("invalid_arguments");
    }

    private static Path lockWorkspace(String[] args) throws IOException {
        Location instance = Platform.getInstanceLocation();
        Path workspace = locationPath(instance);
        Path configuration = locationPath(Platform.getConfigurationLocation());
        if (!workspace.equals(explicitPath(args, WORKSPACE))
                || !configuration.equals(explicitPath(args, CONFIGURATION))) {
            throw new StartupFailure("equinox_location_mismatch");
        }
        Path install = locationPath(Platform.getInstallLocation());
        if (overlaps(workspace, configuration) || overlaps(install, configuration) || overlaps(install, workspace)) {
            throw new StartupFailure("workspace_and_configuration_must_be_separate");
        }
        if (instance.isReadOnly()) {
            throw new StartupFailure("workspace_read_only");
        }
        var bundleContext = org.osgi.framework.FrameworkUtil.getBundle(HeadlessApplication.class).getBundleContext();
        if ("none".equalsIgnoreCase(bundleContext.getProperty("osgi.locking"))) {
            throw new StartupFailure("workspace_locking_required");
        }
        if (!instance.lock()) {
            throw new StartupFailure("workspace_busy");
        }
        // Keep the Equinox instance lock until process shutdown, including workspace teardown.
        return workspace;
    }

    private static Path explicitPath(String[] args, String name) throws IOException {
        Path path = Path.of(argument(args, name));
        if (!path.isAbsolute()) {
            throw new StartupFailure("absolute_equinox_locations_required");
        }
        return path.toFile().getCanonicalFile().toPath();
    }

    private static Path locationPath(Location location) throws IOException {
        if (location == null || !location.isSet()) {
            throw new StartupFailure("invalid_equinox_location");
        }
        return equinoxFilePath(location.getURL());
    }

    static Path equinoxFilePath(URL location) throws IOException {
        if (location == null || !"file".equals(location.getProtocol())) {
            throw new StartupFailure("invalid_equinox_location");
        }
        try {
            // Equinox file locations use literal path text, including spaces and percent signs.
            return Path.of(URIUtil.toURI(location)).toFile().getCanonicalFile().toPath();
        } catch (java.net.URISyntaxException e) {
            throw new StartupFailure("invalid_equinox_location");
        }
    }

    static boolean overlaps(Path first, Path second) {
        return first.startsWith(second) || second.startsWith(first);
    }

    static String startupReason(Throwable e) {
        for (Throwable cause = e; cause != null; cause = cause.getCause()) {
            if (cause instanceof BindException) {
                return "port_unavailable";
            }
        }
        return "headless_startup_failed";
    }

    static void publish(Path directory, String name, Map<String, ?> receipt) throws IOException {
        Path temporary = Files.createTempFile(directory, name, ".tmp");
        try {
            Files.writeString(temporary, JSON.toJson(receipt));
            Files.move(temporary, directory.resolve(name), StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static int reportFailure(Path control, String reason) {
        System.err.println("EDT Agent Bridge headless: " + reason);
        if (control != null) {
            try {
                publish(control, "error", Map.of("pid", ProcessHandle.current().pid(), "reason", reason));
            } catch (IOException e) {
                System.err.println("EDT Agent Bridge headless: could not write the error receipt");
            }
        }
        return EXIT_FAILURE;
    }

    private static final class StartupFailure extends RuntimeException {
        private static final long serialVersionUID = 1L;

        StartupFailure(String reason) {
            super(reason);
        }
    }
}
