/* SPDX-License-Identifier: AGPL-3.0-only */
package com.codepilot1c.core.internal;

import java.util.LinkedHashSet;
import java.util.List;

import org.eclipse.core.runtime.Platform;
import org.osgi.framework.Bundle;
import org.osgi.framework.BundleException;
import org.osgi.framework.FrameworkUtil;

import com._1c.g5.v8.dt.core.platform.IBmModelManager;
import com._1c.g5.v8.dt.core.platform.IConfigurationProvider;
import com._1c.g5.v8.dt.core.platform.IDerivedDataManagerProvider;
import com._1c.g5.v8.dt.core.platform.IDtProjectManager;
import com._1c.g5.v8.dt.core.platform.IV8ProjectManager;
import com._1c.g5.wiring.ServiceInitialization;

/** Activates the runtime services that graphical EDT normally loads through workbench extensions. */
final class EdtRuntimeBootstrap {
    private EdtRuntimeBootstrap() {
    }

    static void activate() {
        var bundles = new LinkedHashSet<Bundle>();
        bundles.add(Platform.getBundle("com._1c.g5.v8.dt.core"));
        for (Class<?> service : List.of(IConfigurationProvider.class, IDtProjectManager.class,
                IDerivedDataManagerProvider.class, IBmModelManager.class, IV8ProjectManager.class)) {
            bundles.add(FrameworkUtil.getBundle(service));
        }
        for (Bundle bundle : bundles) {
            if (bundle == null) {
                throw new IllegalStateException("EDT runtime bundle is unavailable");
            }
            try {
                bundle.start(Bundle.START_TRANSIENT);
            } catch (BundleException e) {
                throw new IllegalStateException("EDT runtime bundle could not start", e);
            }
        }
        // EDT's desktop launcher enables managed wiring. Open its SDK initialization queue
        // here, after owning the workspace, because no workbench startup will do so.
        if (Boolean.getBoolean("e1c.wiring.managedInitialization")) {
            ServiceInitialization.startInitialization();
            // Wait before exposing MCP so an immediate stop cannot unload providers during startup.
            ServiceInitialization.join();
        }
    }
}
