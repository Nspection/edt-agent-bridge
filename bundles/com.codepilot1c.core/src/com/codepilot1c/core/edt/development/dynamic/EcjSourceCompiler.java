// SPDX-License-Identifier: AGPL-3.0-only
package com.codepilot1c.core.edt.development.dynamic;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.InvocationTargetException;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.eclipse.core.runtime.Platform;

/**
 * Best-effort fallback compiler for ED environments without {@code jdk.compiler}.
 *
 * <p>Uses the Eclipse ECJ batch compiler shipped with EDT ({@code org.eclipse.jdt.core.compiler.batch})
 * through reflection, so Bridge has no compile-time dependency on it and starts normally when the
 * bundle is absent. The ECJ class path is derived from the running installation
 * ({@code bundles.info}), because OSGi classes are not visible on {@code java.class.path}.</p>
 *
 * <p>This path is a fallback: the target environment ships a full JDK, so normal installations use
 * {@link DynamicCheckCompiler#compile(String, List)}. {@code -Dcodepilot.dynamic.checks.compiler=ecj}
 * forces it for diagnostics.</p>
 */
final class EcjSourceCompiler {
    private static final String BUNDLE = "org.eclipse.jdt.core.compiler.batch";
    private static final String MAIN = "org.eclipse.jdt.internal.compiler.batch.Main";

    private EcjSourceCompiler() {}

    static boolean available() {
        try {
            mainClass();
            return true;
        } catch (ClassNotFoundException | LinkageError | RuntimeException unavailable) {
            return false;
        }
    }

    /**
     * ECJ batch compiler class: the test/development class path first, then the installed bundle, so
     * the fallback is exercised by tests without an OSGi runtime.
     */
    private static Class<?> mainClass() throws ClassNotFoundException {
        try {
            return Class.forName(MAIN, false, EcjSourceCompiler.class.getClassLoader());
        } catch (ClassNotFoundException | LinkageError missing) {
            var bundle = Platform.getBundle(BUNDLE);
            if (bundle == null) throw new ClassNotFoundException(MAIN);
            return bundle.loadClass(MAIN);
        }
    }

    static DynamicCheckCompiler.Compiled compile(String source, List<String> classpath, Path workRoot)
            throws DynamicCheckCompiler.CompileException {
        Path work = null;
        try {
            work = Files.createTempDirectory(workRoot, "ecj-");
            Path sources = work.resolve("src");
            Path output = work.resolve("out");
            Path file = sources.resolve(DynamicRule.SOURCE_PACKAGE.replace('.', '/'))
                    .resolve(DynamicRule.SOURCE_CLASS + ".java");
            Files.createDirectories(file.getParent());
            Files.createDirectories(output);
            Files.writeString(file, source, StandardCharsets.UTF_8);
            Class<?> main = mainClass();
            var compile = main.getMethod("compile", String.class, PrintWriter.class, PrintWriter.class);
            var out = new StringWriter();
            var err = new StringWriter();
            String commandLine = "-source 17 -target 17 -encoding " + StandardCharsets.UTF_8.name()
                    + " -proc:none -nowarn -g -d \"" + output + "\" -classpath \""
                    + String.join(java.io.File.pathSeparator, classpath) + "\" \"" + file + "\"";
            Object ok = compile.invoke(null, commandLine, new PrintWriter(out), new PrintWriter(err));
            if (!Boolean.TRUE.equals(ok)) {
                String message = (err + "\n" + out).trim();
                throw new DynamicCheckCompiler.CompileException("ECJ compilation failed",
                        List.of(message.isEmpty() ? "ECJ returned no diagnostics" : trim(message)));
            }
            var classes = new LinkedHashMap<String, byte[]>();
            try (var stream = Files.walk(output)) {
                for (Path compiled : stream.filter(path -> path.toString().endsWith(".class")).toList()) {
                    String name = output.relativize(compiled).toString().replace('\\', '/');
                    name = name.substring(0, name.length() - ".class".length()).replace('/', '.');
                    classes.put(name, Files.readAllBytes(compiled));
                }
            }
            if (!classes.containsKey(DynamicRule.SOURCE_CLASS_NAME))
                throw new DynamicCheckCompiler.CompileException("ECJ produced no class " + DynamicRule.SOURCE_CLASS_NAME,
                        List.of());
            return new DynamicCheckCompiler.Compiled(classes);
        } catch (DynamicCheckCompiler.CompileException failure) {
            throw failure;
        } catch (InvocationTargetException failure) {
            Throwable cause = failure.getCause() == null ? failure : failure.getCause();
            throw new DynamicCheckCompiler.CompileException("ECJ compilation failed: " + cause, List.of());
        } catch (ReflectiveOperationException | LinkageError | RuntimeException | java.io.IOException failure) {
            throw new DynamicCheckCompiler.CompileException("ECJ compilation failed: " + failure, List.of());
        } finally {
            delete(work);
        }
    }

    private static void delete(Path root) {
        if (root == null) return;
        try (var stream = Files.walk(root)) {
            for (Path path : stream.sorted(java.util.Comparator.reverseOrder()).toList()) {
                try {
                    Files.deleteIfExists(path);
                } catch (java.io.IOException ignored) {
                    // Temporary directory; a leftover file must not fail rule registration.
                }
            }
        } catch (java.io.IOException ignored) {
            // Same as above.
        }
    }

    private static String trim(String message) {
        return message.length() > 4000 ? message.substring(0, 4000) : message;
    }
}
