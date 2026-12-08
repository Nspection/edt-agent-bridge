// SPDX-License-Identifier: AGPL-3.0-only
package com.codepilot1c.core.edt.external;

import org.osgi.framework.FrameworkUtil;

import com._1c.g5.v8.dt.export.IExportOperationFactory;

/** Access to the exporter through the SDK exporter plugin's injector. */
public final class EdtSdkExport {
    private EdtSdkExport() {}

    public static <T> T service(Class<T> api) throws ReflectiveOperationException {
        var bundle = FrameworkUtil.getBundle(IExportOperationFactory.class);
        var plugin = bundle.loadClass("com._1c.g5.v8.dt.internal.export.ExportPlugin");
        var injector = plugin.getMethod("getInjector").invoke(plugin.getMethod("getDefault").invoke(null));
        var injectorType = bundle.loadClass("com.google.inject.Injector");
        return api.cast(injectorType.getMethod("getInstance", Class.class).invoke(injector, api));
    }
}
