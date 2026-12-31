/*
 * Copyright (c) 2024 Example
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published by
 * the Free Software Foundation, version 3.
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package com.codepilot1c.core.internal;

import java.util.concurrent.CompletableFuture;

import org.eclipse.core.runtime.ILog;
import org.eclipse.core.runtime.IStatus;
import org.eclipse.core.runtime.Platform;
import org.eclipse.core.runtime.Plugin;
import org.eclipse.core.runtime.Status;
import org.osgi.framework.BundleContext;
import org.osgi.util.tracker.ServiceTracker;

import com._1c.g5.v8.dt.bm.xtext.BmAwareResourceSetProvider;
import com._1c.g5.v8.dt.core.naming.ITopObjectFqnGenerator;
import com._1c.g5.v8.dt.core.platform.IBmModelManager;
import com._1c.g5.v8.dt.core.platform.IConfigurationProvider;
import com._1c.g5.v8.dt.core.platform.IDerivedDataManagerProvider;
import com._1c.g5.v8.dt.core.platform.IDtProjectManager;
import com._1c.g5.v8.dt.core.platform.IExternalObjectProjectManager;
import com._1c.g5.v8.dt.core.platform.IExtensionProjectManager;
import com._1c.g5.v8.dt.core.platform.IV8ProjectManager;
import com._1c.g5.v8.dt.md.extension.IMdAdoptedPropertyAccess;
import com._1c.g5.v8.dt.md.extension.adopt.IModelObjectAdopter;
import com._1c.g5.v8.dt.cli.api.workspace.IImportConfigurationFilesApi;
import com._1c.g5.v8.dt.platform.services.core.infobases.IInfobaseAccessManager;
import com._1c.g5.v8.dt.platform.services.core.infobases.IInfobaseAssociationManager;
import com._1c.g5.v8.dt.platform.services.core.infobases.IInfobaseManager;
import com._1c.g5.v8.dt.platform.services.core.runtimes.environments.IResolvableRuntimeInstallationManager;
import com._1c.g5.v8.dt.platform.services.core.runtimes.execution.IRuntimeComponentManager;
import com._1c.g5.v8.dt.validation.marker.IMarkerManager;
import com.e1c.g5.dt.applications.IApplicationManager;
import com.e1c.g5.v8.dt.check.settings.ICheckRepository;
import com._1c.g5.v8.dt.lifecycle.IServiceContextLifecycleListener;
import com._1c.g5.v8.dt.lifecycle.IServicesOrchestrator;
import com._1c.g5.v8.dt.lifecycle.ServiceState;
import com.codepilot1c.core.edt.development.BridgeCheckRules;
import com.e1c.g5.v8.dt.platform.standaloneserver.wst.core.IStandaloneServerService;
import com.codepilot1c.core.http.DefaultHttpClientFactory;
import com.codepilot1c.core.http.HttpClientFactory;
import com.codepilot1c.core.edt.runtime.EdtLaunchProcessRegistry;
import com.codepilot1c.core.logging.VibeLogger;
import com.codepilot1c.core.mcp.host.McpHostManager;
import com.codepilot1c.core.tools.workspace.BackgroundJobRegistry;

/**
 * The activator class controls the plug-in life cycle.
 */
public class VibeCorePlugin extends Plugin {

    public static final String PLUGIN_ID = "com.codepilot1c.core"; //$NON-NLS-1$

    private static VibeCorePlugin plugin;
    private static ILog logger;
    private static final long EDT_SERVICE_WAIT_STEP_MS = 1000L;
    private static final long EDT_SERVICE_WAIT_TOTAL_MS = 30000L;
    private HttpClientFactory httpClientFactory;
    private ServiceTracker<IConfigurationProvider, IConfigurationProvider> configurationProviderTracker;
    private ServiceTracker<IBmModelManager, IBmModelManager> bmModelManagerTracker;
    private ServiceTracker<IDtProjectManager, IDtProjectManager> dtProjectManagerTracker;
    private ServiceTracker<IV8ProjectManager, IV8ProjectManager> v8ProjectManagerTracker;
    private ServiceTracker<IExternalObjectProjectManager, IExternalObjectProjectManager> externalObjectProjectManagerTracker;
    private ServiceTracker<IExtensionProjectManager, IExtensionProjectManager> extensionProjectManagerTracker;
    private ServiceTracker<IModelObjectAdopter, IModelObjectAdopter> modelObjectAdopterTracker;
    private ServiceTracker<IMdAdoptedPropertyAccess, IMdAdoptedPropertyAccess> mdAdoptedPropertyAccessTracker;
    private ServiceTracker<IDerivedDataManagerProvider, IDerivedDataManagerProvider> derivedDataManagerProviderTracker;
    private ServiceTracker<BmAwareResourceSetProvider, BmAwareResourceSetProvider> resourceSetProviderTracker;
    private ServiceTracker<ITopObjectFqnGenerator, ITopObjectFqnGenerator> topObjectFqnGeneratorTracker;
    private ServiceTracker<IMarkerManager, IMarkerManager> markerManagerTracker;
    private ServiceTracker<ICheckRepository, ICheckRepository> checkRepositoryTracker;
    private ServiceTracker<IServicesOrchestrator, IServicesOrchestrator> checkLifecycleTracker;
    private ServiceTracker<IApplicationManager, IApplicationManager> applicationManagerTracker;
    private ServiceTracker<IInfobaseAssociationManager, IInfobaseAssociationManager> infobaseAssociationManagerTracker;
    private ServiceTracker<IInfobaseAccessManager, IInfobaseAccessManager> infobaseAccessManagerTracker;
    private ServiceTracker<IInfobaseManager, IInfobaseManager> infobaseManagerTracker;
    private ServiceTracker<IRuntimeComponentManager, IRuntimeComponentManager> runtimeComponentManagerTracker;
    private ServiceTracker<IResolvableRuntimeInstallationManager, IResolvableRuntimeInstallationManager> resolvableRuntimeInstallationManagerTracker;
    private ServiceTracker<IImportConfigurationFilesApi, IImportConfigurationFilesApi> importConfigurationFilesApiTracker;
    private ServiceTracker<IStandaloneServerService, IStandaloneServerService> standaloneServerServiceTracker;

    @Override
    public void start(BundleContext context) throws Exception {
        super.start(context);
        com.codepilot1c.core.edt.development.RuntimeProcessLifecycle.global().begin();
        plugin = this;
        logger = Platform.getLog(getClass());
        com.codepilot1c.core.edt.development.BslReviewService.startHousekeeping();

        // Initialize HTTP client factory
        httpClientFactory = new DefaultHttpClientFactory();

        // Headless startup initializes workspace-backed logging only after acquiring the lock.
        if (!HeadlessModeSignal.isActive()) {
            BridgeCheckRules.contributeStartupChecks(context.getBundle());
            VibeLogger vibeLogger = initializeWorkspaceLogging();
            WorkspaceProjectBootstrap.importConfiguredProjects();
            CompletableFuture.runAsync(() -> {
                try {
                    McpHostManager.getInstance().startIfEnabled();
                } catch (Exception e) {
                    vibeLogger.error("Core", "Failed to start MCP host", e); //$NON-NLS-1$ //$NON-NLS-2$
                }
            });
        }

        // EDT runtime services for AST/BM integrations.
        configurationProviderTracker = new ServiceTracker<>(context, IConfigurationProvider.class, null);
        configurationProviderTracker.open();
        bmModelManagerTracker = new ServiceTracker<>(context, IBmModelManager.class, null);
        bmModelManagerTracker.open();
        dtProjectManagerTracker = new ServiceTracker<>(context, IDtProjectManager.class, null);
        dtProjectManagerTracker.open();
        v8ProjectManagerTracker = new ServiceTracker<>(context, IV8ProjectManager.class, null);
        v8ProjectManagerTracker.open();
        externalObjectProjectManagerTracker = new ServiceTracker<>(context, IExternalObjectProjectManager.class, null);
        externalObjectProjectManagerTracker.open();
        extensionProjectManagerTracker = new ServiceTracker<>(context, IExtensionProjectManager.class, null);
        extensionProjectManagerTracker.open();
        modelObjectAdopterTracker = new ServiceTracker<>(context, IModelObjectAdopter.class, null);
        modelObjectAdopterTracker.open();
        mdAdoptedPropertyAccessTracker = new ServiceTracker<>(context, IMdAdoptedPropertyAccess.class, null);
        mdAdoptedPropertyAccessTracker.open();
        derivedDataManagerProviderTracker = new ServiceTracker<>(context, IDerivedDataManagerProvider.class, null);
        derivedDataManagerProviderTracker.open();
        resourceSetProviderTracker = new ServiceTracker<>(context, BmAwareResourceSetProvider.class, null);
        resourceSetProviderTracker.open();
        topObjectFqnGeneratorTracker = new ServiceTracker<>(context, ITopObjectFqnGenerator.class, null);
        topObjectFqnGeneratorTracker.open();
        markerManagerTracker = new ServiceTracker<>(context, IMarkerManager.class, null);
        markerManagerTracker.open();
        IServiceContextLifecycleListener checkLifecycleListener = (lifecycleContext, state) -> {
            if (state == ServiceState.LINKED) {
                BridgeCheckRules.restoreReadyRepositories();
            }
        };
        checkLifecycleTracker = new ServiceTracker<>(context, IServicesOrchestrator.class, null) {
            @Override public IServicesOrchestrator addingService(
                    org.osgi.framework.ServiceReference<IServicesOrchestrator> reference) {
                var orchestrator = super.addingService(reference);
                if (orchestrator != null) orchestrator.addListener(checkLifecycleListener);
                return orchestrator;
            }
            @Override public void removedService(org.osgi.framework.ServiceReference<IServicesOrchestrator> reference,
                    IServicesOrchestrator orchestrator) {
                try {
                    orchestrator.removeListener(checkLifecycleListener);
                } finally {
                    super.removedService(reference, orchestrator);
                }
            }
        };
        checkLifecycleTracker.open();
        checkRepositoryTracker = new ServiceTracker<>(context, ICheckRepository.class, null) {
            @Override public ICheckRepository addingService(org.osgi.framework.ServiceReference<ICheckRepository> reference) {
                var repository = super.addingService(reference);
                if (repository != null) BridgeCheckRules.track(repository);
                return repository;
            }
            @Override public void removedService(org.osgi.framework.ServiceReference<ICheckRepository> reference, ICheckRepository repository) {
                try {
                    BridgeCheckRules.release(repository);
                } finally {
                    super.removedService(reference, repository);
                }
            }
        };
        checkRepositoryTracker.open();
        applicationManagerTracker = new ServiceTracker<>(context, IApplicationManager.class, null);
        applicationManagerTracker.open();
        infobaseAssociationManagerTracker = new ServiceTracker<>(context, IInfobaseAssociationManager.class, null);
        infobaseAssociationManagerTracker.open();
        infobaseAccessManagerTracker = new ServiceTracker<>(context, IInfobaseAccessManager.class, null);
        infobaseAccessManagerTracker.open();
        infobaseManagerTracker = new ServiceTracker<>(context, IInfobaseManager.class, null);
        infobaseManagerTracker.open();
        runtimeComponentManagerTracker = new ServiceTracker<>(context, IRuntimeComponentManager.class, null);
        runtimeComponentManagerTracker.open();
        resolvableRuntimeInstallationManagerTracker =
                new ServiceTracker<>(context, IResolvableRuntimeInstallationManager.class, null);
        resolvableRuntimeInstallationManagerTracker.open();
        importConfigurationFilesApiTracker = new ServiceTracker<>(context, IImportConfigurationFilesApi.class, null);
        importConfigurationFilesApiTracker.open();
        standaloneServerServiceTracker = new ServiceTracker<>(context, IStandaloneServerService.class, null);
        standaloneServerServiceTracker.open();
    }

    @Override
    public void stop(BundleContext context) throws Exception {
        logInfo("EDT Agent Bridge Core plugin stopping"); //$NON-NLS-1$

        try {
            McpHostManager.getInstance().stopAll();
        } catch (Exception e) {
            logWarn("Error stopping MCP host", e); //$NON-NLS-1$
        }
        com.codepilot1c.core.edt.development.BslReviewService.stopHousekeeping();
        com.codepilot1c.core.edt.development.NativePackageManager.getInstance().stop();
        com.codepilot1c.core.edt.development.DependencyPackages.stop();
        var runtimeShutdownFailures=com.codepilot1c.core.edt.development.RuntimeProcessLifecycle.global().shutdown();
        if(!runtimeShutdownFailures.isEmpty())logWarn("Some owned runtime handles could not close: "+runtimeShutdownFailures,null);
        com.codepilot1c.core.edt.development.DirectTestClientService.shutdown();
        try {
            EdtLaunchProcessRegistry.getInstance().cleanupAll();
        } catch (Exception e) {
            logWarn("Error cleaning EDT launch processes", e); //$NON-NLS-1$
        }
        try {
            BackgroundJobRegistry.getInstance().shutdown();
        } catch (Exception e) {
            logWarn("Error shutting down background job registry", e); //$NON-NLS-1$
        }

        try {
            com.codepilot1c.core.edt.compare.EdtComparisonService.getInstance().shutdown();
        } catch (Exception e) {
            logWarn("Error removing native comparison listener", e);
        }

        // Dispose HTTP client factory
        if (httpClientFactory != null) {
            try {
                httpClientFactory.dispose();
            } catch (Exception e) {
                logWarn("Error disposing HTTP client factory", e); //$NON-NLS-1$
            }
            httpClientFactory = null;
        }

        closeTracker(configurationProviderTracker);
        configurationProviderTracker = null;
        closeTracker(bmModelManagerTracker);
        bmModelManagerTracker = null;
        closeTracker(dtProjectManagerTracker);
        dtProjectManagerTracker = null;
        closeTracker(v8ProjectManagerTracker);
        v8ProjectManagerTracker = null;
        closeTracker(externalObjectProjectManagerTracker);
        externalObjectProjectManagerTracker = null;
        closeTracker(extensionProjectManagerTracker);
        extensionProjectManagerTracker = null;
        closeTracker(modelObjectAdopterTracker);
        modelObjectAdopterTracker = null;
        closeTracker(mdAdoptedPropertyAccessTracker);
        mdAdoptedPropertyAccessTracker = null;
        closeTracker(derivedDataManagerProviderTracker);
        derivedDataManagerProviderTracker = null;
        closeTracker(resourceSetProviderTracker);
        resourceSetProviderTracker = null;
        closeTracker(topObjectFqnGeneratorTracker);
        topObjectFqnGeneratorTracker = null;
        closeTracker(markerManagerTracker);
        markerManagerTracker = null;
        closeTracker(checkLifecycleTracker);
        checkLifecycleTracker = null;
        closeTracker(checkRepositoryTracker);
        checkRepositoryTracker = null;
        BridgeCheckRules.removeStartupChecks();
        closeTracker(applicationManagerTracker);
        applicationManagerTracker = null;
        closeTracker(infobaseAssociationManagerTracker);
        infobaseAssociationManagerTracker = null;
        closeTracker(infobaseAccessManagerTracker);
        infobaseAccessManagerTracker = null;
        closeTracker(infobaseManagerTracker);
        infobaseManagerTracker = null;
        closeTracker(runtimeComponentManagerTracker);
        runtimeComponentManagerTracker = null;
        closeTracker(resolvableRuntimeInstallationManagerTracker);
        resolvableRuntimeInstallationManagerTracker = null;
        closeTracker(importConfigurationFilesApiTracker);
        importConfigurationFilesApiTracker = null;
        closeTracker(standaloneServerServiceTracker);
        standaloneServerServiceTracker = null;

        plugin = null;
        super.stop(context);
    }

    private void closeTracker(ServiceTracker<?, ?> tracker) {
        if (tracker != null) {
            try {
                tracker.close();
            } catch (Exception e) {
                logWarn("Error closing service tracker", e); //$NON-NLS-1$
            }
        }
    }

    /**
     * Returns the shared instance.
     *
     * @return the shared instance
     */
    public static VibeCorePlugin getDefault() {
        return plugin;
    }

    /** Starts the existing MCP host through the core plug-in lifecycle for the headless app. */
    public static McpHostManager.ApplicationHostLease startHeadlessMcpHost(int port) {
        if (plugin == null) {
            throw new IllegalStateException("Core plug-in is not active"); //$NON-NLS-1$
        }
        initializeWorkspaceLogging();
        WorkspaceProjectBootstrap.importConfiguredProjects();
        return McpHostManager.getInstance().startForApplication(port);
    }

    private static VibeLogger initializeWorkspaceLogging() {
        VibeLogger vibeLogger = VibeLogger.getInstance();
        vibeLogger.setMinLevel(VibeLogger.Level.DEBUG);
        vibeLogger.setLogToFile(true);
        vibeLogger.setLogToEclipse(true);
        logInfo("EDT Agent Bridge Core plugin started"); //$NON-NLS-1$
        vibeLogger.info("Core", "VibeLogger initialized. Log file: %s", vibeLogger.getLogFilePath()); //$NON-NLS-1$ //$NON-NLS-2$
        return vibeLogger;
    }

    /**
     * Returns the HTTP client factory.
     *
     * @return the HTTP client factory
     */
    public HttpClientFactory getHttpClientFactory() {
        return httpClientFactory;
    }

    public IConfigurationProvider getConfigurationProvider() {
        return getTrackedService(configurationProviderTracker, "IConfigurationProvider"); //$NON-NLS-1$
    }

    public IBmModelManager getBmModelManager() {
        return getTrackedService(bmModelManagerTracker, "IBmModelManager"); //$NON-NLS-1$
    }

    public IDtProjectManager getDtProjectManager() {
        return getTrackedService(dtProjectManagerTracker, "IDtProjectManager"); //$NON-NLS-1$
    }

    public IV8ProjectManager getV8ProjectManager() {
        return getTrackedService(v8ProjectManagerTracker, "IV8ProjectManager"); //$NON-NLS-1$
    }

    public IExternalObjectProjectManager getExternalObjectProjectManager() {
        return getTrackedService(externalObjectProjectManagerTracker, "IExternalObjectProjectManager"); //$NON-NLS-1$
    }

    public IExtensionProjectManager getExtensionProjectManager() {
        return getTrackedService(extensionProjectManagerTracker, "IExtensionProjectManager"); //$NON-NLS-1$
    }

    public IModelObjectAdopter getModelObjectAdopter() {
        return getTrackedService(modelObjectAdopterTracker, "IModelObjectAdopter"); //$NON-NLS-1$
    }

    public IMdAdoptedPropertyAccess getMdAdoptedPropertyAccess() {
        return getTrackedService(mdAdoptedPropertyAccessTracker, "IMdAdoptedPropertyAccess"); //$NON-NLS-1$
    }

    public IDerivedDataManagerProvider getDerivedDataManagerProvider() {
        return getTrackedService(derivedDataManagerProviderTracker, "IDerivedDataManagerProvider"); //$NON-NLS-1$
    }

    /** Looks up the resource-set provider without waiting for an OSGi service. */
    public BmAwareResourceSetProvider peekResourceSetProvider() {
        var tracker = resourceSetProviderTracker;
        return tracker == null ? null : tracker.getService();
    }

    public BmAwareResourceSetProvider getResourceSetProvider() {
        return getTrackedService(resourceSetProviderTracker, "BmAwareResourceSetProvider"); //$NON-NLS-1$
    }

    public ITopObjectFqnGenerator getTopObjectFqnGenerator() {
        return getTrackedService(topObjectFqnGeneratorTracker, "ITopObjectFqnGenerator"); //$NON-NLS-1$
    }

    public IMarkerManager getMarkerManager() {
        return getTrackedService(markerManagerTracker, "IMarkerManager"); //$NON-NLS-1$
    }

    public ICheckRepository getCheckRepository() {
        return getTrackedService(checkRepositoryTracker, "ICheckRepository"); //$NON-NLS-1$
    }

    public IApplicationManager getApplicationManager() {
        return getTrackedService(applicationManagerTracker, "IApplicationManager"); //$NON-NLS-1$
    }

    public IInfobaseAssociationManager getInfobaseAssociationManager() {
        return getTrackedService(infobaseAssociationManagerTracker, "IInfobaseAssociationManager"); //$NON-NLS-1$
    }

    public IInfobaseAccessManager getInfobaseAccessManager() {
        return getTrackedService(infobaseAccessManagerTracker, "IInfobaseAccessManager"); //$NON-NLS-1$
    }

    public IInfobaseManager getInfobaseManager() {
        return getTrackedService(infobaseManagerTracker, "IInfobaseManager"); //$NON-NLS-1$
    }

    public IRuntimeComponentManager getRuntimeComponentManager() {
        return getTrackedService(runtimeComponentManagerTracker, "IRuntimeComponentManager"); //$NON-NLS-1$
    }

    public IResolvableRuntimeInstallationManager getResolvableRuntimeInstallationManager() {
        return getTrackedService(resolvableRuntimeInstallationManagerTracker, "IResolvableRuntimeInstallationManager"); //$NON-NLS-1$
    }

    public IImportConfigurationFilesApi getImportConfigurationFilesApi() {
        return getTrackedService(importConfigurationFilesApiTracker, "IImportConfigurationFilesApi"); //$NON-NLS-1$
    }

    public IStandaloneServerService getStandaloneServerService() {
        return getTrackedService(standaloneServerServiceTracker, "IStandaloneServerService"); //$NON-NLS-1$
    }

    /**
     * Returns the currently-tracked {@link IStandaloneServerService}, or {@code null} if the
     * service is not registered at the moment of the call. In contrast to
     * {@link #getStandaloneServerService()} this method never blocks waiting for the service to
     * appear, making it safe to call from latency-sensitive code paths (e.g. agent tool
     * dispatch) where a missing standalone binding is an expected, non-fatal condition.
     */
    public IStandaloneServerService peekStandaloneServerService() {
        ServiceTracker<IStandaloneServerService, IStandaloneServerService> tracker = standaloneServerServiceTracker;
        if (tracker == null) {
            return null;
        }
        return tracker.getService();
    }



    private <T> T getTrackedService(ServiceTracker<T, T> tracker, String serviceName) {
        if (tracker == null) {
            return null;
        }
        T service = tracker.getService();
        if (service != null) {
            return service;
        }
        long waitedMs = 0L;
        while (waitedMs < EDT_SERVICE_WAIT_TOTAL_MS) {
            long waitSliceMs = Math.min(EDT_SERVICE_WAIT_STEP_MS, EDT_SERVICE_WAIT_TOTAL_MS - waitedMs);
            try {
                service = tracker.waitForService(waitSliceMs);
                if (service != null) {
                    return service;
                }
                service = tracker.getService();
                if (service != null) {
                    return service;
                }
                waitedMs += waitSliceMs;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                logWarn("Interrupted while waiting for EDT service: " + serviceName, e); //$NON-NLS-1$
                return null;
            }
        }
        logWarn("EDT service not available after wait (" + EDT_SERVICE_WAIT_TOTAL_MS + " ms): " + serviceName); //$NON-NLS-1$ //$NON-NLS-2$
        return tracker.getService();
    }

    /**
     * Logs an info message.
     *
     * @param message the message
     */
    public static void logInfo(String message) {
        if (logger != null) {
            logger.log(new Status(IStatus.INFO, PLUGIN_ID, message));
        }
    }

    /**
     * Logs an error.
     *
     * @param message the message
     * @param e the exception
     */
    public static void logError(String message, Throwable e) {
        if (logger != null) {
            logger.log(new Status(IStatus.ERROR, PLUGIN_ID, message, e));
        }
    }

    /**
     * Logs an error.
     *
     * @param e the exception
     */
    public static void logError(Throwable e) {
        logError(e.getMessage(), e);
    }

    /**
     * Initializes the transient backend LLM provider from a registration/login API key.
     *
     * @param apiKey backend API key
     */


    /**
     * Initializes the transient backend LLM provider from a registration/login API key.
     *
     * @param apiKey backend API key
     * @param activateIfNoConfiguredProvider activate backend provider only when nothing usable is configured
     */


    /**
     * Clears the transient backend LLM provider.
     */


    /**
     * Logs a warning message.
     *
     * @param message the message
     */
    public static void logWarn(String message) {
        if (logger != null) {
            logger.log(new Status(IStatus.WARNING, PLUGIN_ID, message));
        }
    }

    /**
     * Logs a warning message with exception.
     *
     * @param message the message
     * @param e the exception
     */
    public static void logWarn(String message, Throwable e) {
        if (logger != null) {
            logger.log(new Status(IStatus.WARNING, PLUGIN_ID, message, e));
        }
    }
}
