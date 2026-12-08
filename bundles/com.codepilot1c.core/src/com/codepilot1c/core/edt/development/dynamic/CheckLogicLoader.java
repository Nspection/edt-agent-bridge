// SPDX-License-Identifier: AGPL-3.0-only
package com.codepilot1c.core.edt.development.dynamic;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import com.codepilot1c.core.edt.development.dynamic.spi.CheckLogic;
import com.codepilot1c.core.edt.development.dynamic.spi.CheckParameter;

/**
 * Loads one compiled rule in its own class loader so that rules never share static state.
 *
 * <p>The parent loader provides the Bridge SPI and every EDT type the check references; only classes
 * compiled from the rule source ({@code bridge.dynamic.checks.*}) are defined here. A type that the
 * parent cannot provide fails with a readable diagnostic for this rule alone.</p>
 */
public final class CheckLogicLoader extends ClassLoader {
    static {
        registerAsParallelCapable();
    }

    private static final java.util.concurrent.atomic.AtomicLong CREATED =
            new java.util.concurrent.atomic.AtomicLong();

    private final Map<String, byte[]> classes;

    public CheckLogicLoader(Map<String, byte[]> classes, ClassLoader parent) {
        super("dynamic-check", parent);
        this.classes = Map.copyOf(classes);
        CREATED.incrementAndGet();
    }

    @Override
    protected Class<?> findClass(String name) throws ClassNotFoundException {
        byte[] bytes = classes.get(name);
        if (bytes == null) throw new ClassNotFoundException(name);
        return defineClass(name, bytes, 0, bytes.length);
    }

    @Override
    protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
        synchronized (getClassLoadingLock(name)) {
            Class<?> loaded = findLoadedClass(name);
            if (loaded == null) {
                if (classes.containsKey(name)) loaded = findClass(name);
                else loaded = super.loadClass(name, false);
            }
            if (resolve) resolveClass(loaded);
            return loaded;
        }
    }

    /**
     * Class loaders created since EDT started. Every rule update loads a new class into a new loader,
     * and EDT keeps the previous check instances until restart (review defect D7): the counter makes the
     * cost observable instead of hidden.
     */
    public static long created() {
        return CREATED.get();
    }

    /** Verification failure of a compiled rule; the message is shown by {@code rule_status}. */
    public static final class InvalidLogicException extends Exception {
        public InvalidLogicException(String message) {
            super(message);
        }
    }

    /**
     * Instantiates and verifies the SPI implementation of a compiled rule.
     *
     * @param parent Bridge plugin class loader; the check must see the same SPI classes
     */
    public static CheckLogic instantiate(DynamicCheckCompiler.Compiled compiled, ClassLoader parent)
            throws InvalidLogicException {
        Class<?> type;
        try {
            var loader = new CheckLogicLoader(compiled.classes(), parent);
            type = loader.loadClass(DynamicRule.SOURCE_CLASS_NAME);
        } catch (ClassNotFoundException failure) {
            throw new InvalidLogicException("Compiled class is missing: " + failure.getMessage());
        } catch (NoClassDefFoundError failure) {
            throw new InvalidLogicException("A type referenced by the rule is unavailable in EDT: " + message(failure));
        }
        verify(type);
        Object instance;
        try {
            instance = type.getDeclaredConstructor().newInstance();
        } catch (NoSuchMethodException missing) {
            throw new InvalidLogicException(DynamicRule.SOURCE_CLASS_NAME + " needs a public no-argument constructor");
        } catch (ReflectiveOperationException | LinkageError failure) {
            throw new InvalidLogicException("Cannot construct " + DynamicRule.SOURCE_CLASS_NAME + ": " + message(failure));
        }
        if (!(instance instanceof CheckLogic logic))
            throw new InvalidLogicException(DynamicRule.SOURCE_CLASS_NAME + " does not implement " + CheckLogic.class.getName());
        String version = logic.spiVersion();
        if (!CheckLogic.SPI_VERSION.equals(version))
            throw new InvalidLogicException("Rule implements check SPI " + version + " but Bridge supports "
                    + CheckLogic.SPI_VERSION + "; recompile the rule source");
        verifyParameters(logic.parameters());
        return logic;
    }

    private static void verify(Class<?> type) throws InvalidLogicException {
        if (!CheckLogic.class.isAssignableFrom(type))
            throw new InvalidLogicException(DynamicRule.SOURCE_CLASS_NAME + " does not implement " + CheckLogic.class.getName());
        if (java.lang.reflect.Modifier.isAbstract(type.getModifiers()))
            throw new InvalidLogicException(DynamicRule.SOURCE_CLASS_NAME + " must be a concrete class");
        try {
            if (!java.lang.reflect.Modifier.isPublic(type.getDeclaredConstructor().getModifiers()))
                throw new InvalidLogicException(DynamicRule.SOURCE_CLASS_NAME + " needs a public no-argument constructor");
        } catch (NoSuchMethodException missing) {
            throw new InvalidLogicException(DynamicRule.SOURCE_CLASS_NAME + " needs a public no-argument constructor");
        }
    }

    private static void verifyParameters(List<CheckParameter> parameters) throws InvalidLogicException {
        if (parameters == null) throw new InvalidLogicException("parameters() must not return null");
        var seen = new LinkedHashSet<String>();
        for (CheckParameter parameter : parameters) {
            if (parameter == null) throw new InvalidLogicException("parameters() contains a null entry");
            if (!seen.add(parameter.name()))
                throw new InvalidLogicException("Duplicate check parameter: " + parameter.name());
        }
    }

    private static String message(Throwable error) {
        String message = error.getMessage();
        return message == null || message.isBlank() ? error.getClass().getSimpleName() : message;
    }
}
