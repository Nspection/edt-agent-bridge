// SPDX-License-Identifier: AGPL-3.0-only
package com.codepilot1c.core.edt.development.dynamic;

import java.io.*;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import javax.tools.*;
import javax.tools.JavaFileObject.Kind;

/**
 * Compiles dynamic check sources against the 1C:EDT public API with the runtime Java compiler.
 *
 * <p>The EDT bundles are not on {@code java.class.path}: OSGi loads them through bundle class loaders.
 * A class-loader backed {@link JavaFileManager} cannot serve this compilation, because javac resolves
 * packages by listing them and {@link ClassLoader} has no package enumeration API. The compiler
 * therefore receives a regular file class path assembled from the running installation
 * ({@code bundles.info}, see {@link DynamicClasspath}) and only captures the produced classes in
 * memory. Nothing is written to the project.</p>
 *
 * <p>Compilation is in-memory and per rule. A broken rule fails with compiler diagnostics that Bridge
 * reports through {@code rule_status} without dropping the stored definition.</p>
 */
public final class DynamicCheckCompiler {
    private DynamicCheckCompiler() {}

    /** Compiled classes by binary name, including nested classes. */
    public record Compiled(Map<String, byte[]> classes) {
        public int size() {
            return classes.size();
        }
    }

    /** Compilation failed; the message lists compiler diagnostics first. */
    public static final class CompileException extends Exception {
        private final List<String> diagnostics;

        CompileException(String message, List<String> diagnostics) {
            super(message);
            this.diagnostics = List.copyOf(diagnostics);
        }

        public List<String> diagnostics() {
            return diagnostics;
        }
    }

    /** {@code true} when the running JDK provides the system Java compiler (jdk.compiler module). */
    public static boolean available() {
        try {
            return ToolProvider.getSystemJavaCompiler() != null;
        } catch (RuntimeException | LinkageError unavailable) {
            return false;
        }
    }

    /** Compiles one rule with the runtime installation class path. */
    public static Compiled compile(String source) throws CompileException {
        return compile(source, DynamicClasspath.runtime());
    }

    /**
     * Compiles one rule.
     *
     * @param classpath jar and directory entries that answer for every type the source references
     */
    public static Compiled compile(String source, List<String> classpath) throws CompileException {
        if (source == null || source.isBlank()) throw new CompileException("Rule source is empty", List.of());
        JavaCompiler compiler;
        try {
            compiler = ToolProvider.getSystemJavaCompiler();
        } catch (RuntimeException | LinkageError unavailable) {
            compiler = null;
        }
        if (compiler == null)
            throw new CompileException(
                    "No Java compiler in the EDT runtime (jdk.compiler module missing); install a full JDK", List.of());
        var diagnostics = new DiagnosticCollector<JavaFileObject>();
        var output = new LinkedHashMap<String, ByteArrayOutputStream>();
        try (var standard = compiler.getStandardFileManager(diagnostics, null, StandardCharsets.UTF_8);
                var files = new OutputFileManager(standard, output)) {
            var options = new ArrayList<>(List.of("--release", "17", "-proc:none", "-implicit:none", "-nowarn",
                    "-encoding", "UTF-8", "-Xmaxerrs", "50"));
            if (classpath != null && !classpath.isEmpty()) {
                options.add("-classpath");
                options.add(String.join(File.pathSeparator, classpath));
            }
            boolean ok = compiler.getTask(null, files, diagnostics, options, null,
                    List.of(new SourceFile(DynamicRule.SOURCE_CLASS_NAME, source))).call();
            if (!ok) throw new CompileException("Compilation of " + DynamicRule.SOURCE_CLASS_NAME + " failed",
                    messages(diagnostics));
            var classes = new LinkedHashMap<String, byte[]>();
            output.forEach((name, bytes) -> classes.put(name, bytes.toByteArray()));
            if (!classes.containsKey(DynamicRule.SOURCE_CLASS_NAME)) {
                throw new CompileException("Compilation produced no class " + DynamicRule.SOURCE_CLASS_NAME
                        + " (check the package and class name)", messages(diagnostics));
            }
            return new Compiled(classes);
        } catch (CompileException failure) {
            throw failure;
        } catch (IOException | RuntimeException failure) {
            throw new CompileException("Compilation of " + DynamicRule.SOURCE_CLASS_NAME + " failed: " + failure,
                    messages(diagnostics));
        }
    }

    private static List<String> messages(DiagnosticCollector<JavaFileObject> diagnostics) {
        var errors = new ArrayList<String>();
        var others = new ArrayList<String>();
        for (Diagnostic<? extends JavaFileObject> diagnostic : diagnostics.getDiagnostics()) {
            String text = "line " + diagnostic.getLineNumber() + ": " + diagnostic.getMessage(Locale.ROOT);
            if (diagnostic.getKind() == Diagnostic.Kind.ERROR) errors.add(text);
            else if (others.size() < 10) others.add(diagnostic.getKind() + " " + text);
        }
        return errors.isEmpty() ? others : errors;
    }

    private static final class SourceFile extends SimpleJavaFileObject {
        private final String source;

        SourceFile(String className, String source) {
            super(URI.create("string:///" + className.replace('.', '/') + Kind.SOURCE.extension), Kind.SOURCE);
            this.source = source;
        }

        @Override
        public CharSequence getCharContent(boolean ignoreEncodingErrors) {
            return source;
        }
    }

    private static final class ClassFile extends SimpleJavaFileObject {
        private final ByteArrayOutputStream bytes;

        ClassFile(String className, ByteArrayOutputStream bytes) {
            super(URI.create("mem:///" + className.replace('.', '/') + Kind.CLASS.extension), Kind.CLASS);
            this.bytes = bytes;
        }

        @Override
        public OutputStream openOutputStream() {
            return bytes;
        }
    }

    /** Keeps the standard file manager for the class path and captures compiled classes in memory. */
    private static final class OutputFileManager extends ForwardingJavaFileManager<StandardJavaFileManager> {
        private final Map<String, ByteArrayOutputStream> output;

        OutputFileManager(StandardJavaFileManager delegate, Map<String, ByteArrayOutputStream> output) {
            super(delegate);
            this.output = output;
        }

        @Override
        public JavaFileObject getJavaFileForOutput(Location location, String className, Kind kind, FileObject sibling) {
            if (location != StandardLocation.CLASS_OUTPUT)
                throw new IllegalStateException("Unexpected output location: " + location);
            return new ClassFile(className, output.computeIfAbsent(className, name -> new ByteArrayOutputStream()));
        }
    }
}
