// SPDX-License-Identifier: AGPL-3.0-only
package com.codepilot1c.core.edt.editor;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.Map;
import org.eclipse.core.runtime.Platform;

/** Structural checks for the private SDK contract used by the causal preview adapter. */
final class NativeFormSdk {
    static final String COMPLETION = "unsupported_sdk_completion_contract";
    static final String RASTER = "unsupported_sdk_raster_contract";
    static final String FORM = "com._1c.g5.v8.dt.form.model.Form";
    static final String MAPPING = "com._1c.g5.v8.dt.form.mapping.model.CommandInterfaceMapping";
    static final String EVENT = "com._1c.g5.v8.dt.form.model.NativeRenderEvent";
    static final String LAYOUT = "com._1c.g5.v8.dt.form.layout.service.";
    private static final String PRESENTATION_BUNDLE = "com._1c.g5.v8.dt.form.presentation";
    private static final String LAYOUT_BUNDLE = "com._1c.g5.v8.dt.form.layout";

    private NativeFormSdk() {}

    static Class<?> type(ClassLoader loader, String name, String reason) {
        try { return loader.loadClass(name); }
        catch (ClassNotFoundException | LinkageError error) {
            throw new FormProjectionGeneration.Unverified(reason, name);
        }
    }

    static Method method(Class<?> owner, String reason, String name, String returns,
                         boolean staticMethod, String... parameters) {
        String member = owner.getName() + "#" + name + "(" + String.join(", ", parameters) + "): " + returns;
        try {
            for (Class<?> type = owner; type != null; type = type.getSuperclass()) {
                for (Method candidate : type.getDeclaredMethods()) {
                    if (!candidate.getName().equals(name)
                            || !candidate.getReturnType().getName().equals(returns)
                            || Modifier.isStatic(candidate.getModifiers()) != staticMethod
                            || !Arrays.equals(Arrays.stream(candidate.getParameterTypes())
                                    .map(Class::getName).toArray(String[]::new), parameters)) continue;
                    if (candidate.trySetAccessible()) return candidate;
                    throw new FormProjectionGeneration.Unverified(reason, member);
                }
            }
        } catch (SecurityException | LinkageError error) {
            throw new FormProjectionGeneration.Unverified(reason, member);
        }
        throw new FormProjectionGeneration.Unverified(reason, member);
    }

    static Method callback(Class<?> handler, Class<?> payload) {
        String member = handler.getName() + "#handle(" + payload.getName() + ")";
        try {
            if (handler.isInterface()) {
                var abstractMethods = Arrays.stream(handler.getMethods())
                        .filter(method -> Modifier.isAbstract(method.getModifiers())).toList();
                if (abstractMethods.size() == 1) {
                    Method method = abstractMethods.get(0);
                    if (method.getName().equals("handle") && method.getReturnType() == void.class
                            && method.getParameterCount() == 1 && method.getParameterTypes()[0].isAssignableFrom(payload)) {
                        return method;
                    }
                }
            }
        } catch (SecurityException | LinkageError error) {
            throw new FormProjectionGeneration.Unverified(COMPLETION, member);
        }
        throw new FormProjectionGeneration.Unverified(COMPLETION, member);
    }

    static Map<String,String> versions() {
        return Map.of(PRESENTATION_BUNDLE, version(PRESENTATION_BUNDLE), LAYOUT_BUNDLE, version(LAYOUT_BUNDLE));
    }

    private static String version(String name) {
        var bundle = Platform.getBundle(name);
        return bundle == null ? "missing" : bundle.getVersion().toString();
    }
}
