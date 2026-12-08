// SPDX-License-Identifier: AGPL-3.0-only
package com.codepilot1c.core.edt.development.dynamic;

import static org.junit.Assert.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * Equinox resolves relative bundle locations against the installation directory. Installations
 * created by the 1C installer use only relative locations, so the class path must not be based on the
 * configuration directory (issue #143 review finding 1).
 */
public class DynamicClasspathTest {
    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    private Path install;
    private Path configuration;

    private void layout(String... lines) throws Exception {
        locations();
        Path descriptor = configuration.resolve("org.eclipse.equinox.simpleconfigurator/bundles.info");
        Files.createDirectories(descriptor.getParent());
        Files.writeString(descriptor, String.join("\n", lines) + "\n", StandardCharsets.UTF_8);
    }

    private void locations() throws Exception {
        if (install == null) {
            install = folder.getRoot().toPath().resolve("install/1cedt");
            configuration = install.resolve("configuration");
        }
    }

    private Path jar(String relativeToInstall) throws Exception {
        locations();
        Path path = install.resolve(relativeToInstall).normalize();
        Files.createDirectories(path.getParent());
        Files.write(path, new byte[]{1});
        return path;
    }

    @Test
    public void resolvesRelativeLocationsAgainstTheInstallationDirectory() throws Exception {
        Path pool = jar("../../../.p2/pool/plugins/bcpg_1.77.0.jar");
        Path local = jar("plugins/com.example_1.0.0.jar");
        layout("bcpg,1.77.0,../../../.p2/pool/plugins/bcpg_1.77.0.jar,4,false",
                "com.example,1.0.0,plugins/com.example_1.0.0.jar,4,false",
                "#comment",
                "missing,1.0.0,plugins/absent.jar,4,false");
        var entries = DynamicClasspath.entries(install, configuration);
        assertEquals(List.of(pool.toAbsolutePath().toString(), local.toAbsolutePath().toString()), entries);
        assertNotNull("a missing descriptor entry must be visible", DynamicClasspath.problem());
        assertTrue(DynamicClasspath.problem(), DynamicClasspath.problem().contains("1 bundle descriptor entries"));
        assertEquals(1, DynamicClasspath.unresolved());
    }

    @Test
    public void resolvesReferenceAndFileLocations() throws Exception {
        Path referenced = jar("plugins/referenced_1.0.0.jar");
        Path relativeFile = jar("plugins/file-relative_1.0.0.jar");
        Path absolute = jar("plugins/file-absolute_1.0.0.jar");
        layout("referenced,1.0.0,reference:file:plugins/referenced_1.0.0.jar,4,false",
                "relativefile,1.0.0,file:plugins/file-relative_1.0.0.jar,4,false",
                "absolute,1.0.0," + absolute.toUri() + ",4,false",
                "unsupported,1.0.0,platform:/base/plugins/x.jar,4,false");
        var entries = DynamicClasspath.entries(install, configuration);
        assertEquals(List.of(referenced.toAbsolutePath().toString(), relativeFile.toAbsolutePath().toString(),
                absolute.toAbsolutePath().toString()), entries);
    }

    @Test
    public void keepsAbsoluteLocationsWorking() throws Exception {
        Path absoluteFirst = folder.newFile("absolute-one.jar").toPath();
        Path absoluteSecond = jar("plugins/plain_1.0.0.jar");
        layout("one,1.0.0," + absoluteFirst.toAbsolutePath() + ",4,false",
                "two,1.0.0," + absoluteSecond.toAbsolutePath() + ",4,false");
        assertEquals(List.of(absoluteFirst.toAbsolutePath().toString(), absoluteSecond.toAbsolutePath().toString()),
                DynamicClasspath.entries(install, configuration));
        assertNull(DynamicClasspath.problem());
    }

    @Test
    public void derivesTheInstallationFromTheLauncherJar() {
        Path install = folder.getRoot().toPath().resolve("install/1cedt");
        Path launcher = install.resolve("plugins/org.eclipse.equinox.launcher_1.6.600.jar");
        try {
            Files.createDirectories(launcher.getParent());
            Files.write(launcher, new byte[]{1});
        } catch (Exception error) {
            throw new AssertionError(error);
        }
        assertEquals(install.toAbsolutePath().normalize(),
                DynamicClasspath.fromLauncher(launcher.toString()));
        assertEquals(install.toAbsolutePath().normalize(),
                DynamicClasspath.fromLauncher("C:/other/plugins/whatever.jar" + java.io.File.pathSeparator
                        + launcher.toUri()));
        assertNull(DynamicClasspath.fromLauncher("C:/other/plugins/whatever.jar"));
    }

    @Test
    public void mixedDescriptorReportsTheWinningBaseAndUnresolvedEntries() throws Exception {
        Path absolute = jar("plugins/absolute_1.0.0.jar");
        layout("absolute,1.0.0," + absolute.toUri() + ",4,false",
                "missing,1.0.0,plugins/absent.jar,4,false",
                "unsupported,1.0.0,platform:/base/plugins/x.jar,4,false");
        var resolution = DynamicClasspath.resolve(install, configuration);
        assertEquals(1, resolution.entries().size());
        assertEquals(1, resolution.unresolved());
        assertEquals(List.of(absolute.toAbsolutePath().toString()), resolution.entries());
        assertEquals(1, DynamicClasspath.entries(install, configuration).size());
        assertEquals(install.toAbsolutePath().normalize(), DynamicClasspath.install());
        assertEquals(1, DynamicClasspath.unresolved());
        assertTrue(DynamicClasspath.problem(), DynamicClasspath.problem().contains("not resolved"));
    }

    @Test
    public void explainsMissingDescriptorAndEmptyResult() throws Exception {
        install = folder.getRoot().toPath().resolve("install/1cedt");
        configuration = install.resolve("configuration");
        Files.createDirectories(configuration);
        assertTrue(DynamicClasspath.entries(install, configuration).isEmpty());
        assertTrue(DynamicClasspath.problem(), DynamicClasspath.problem().contains("descriptor is missing"));
        assertTrue(DynamicClasspath.entries(null, null).isEmpty());
    }

    @Test
    public void explainsDescriptorWithoutExistingFiles() throws Exception {
        layout("missing,1.0.0,plugins/absent.jar,4,false");
        assertTrue(DynamicClasspath.entries(install, configuration).isEmpty());
        assertTrue(DynamicClasspath.problem(), DynamicClasspath.problem().contains("No bundle files"));
    }

    @Test
    public void relativeLocationsAreNotResolvedFromTheConfigurationDirectory() throws Exception {
        jar("../../../.p2/pool/plugins/bcpg_1.77.0.jar");
        layout("bcpg,1.77.0,../../../.p2/pool/plugins/bcpg_1.77.0.jar,4,false");
        var entries = DynamicClasspath.entries(install, configuration);
        assertEquals(1, entries.size());
        assertFalse("must not resolve from the configuration directory", entries.get(0).contains("install/1cedt/../../../"));
        assertTrue(entries.get(0).replace('\\', '/').contains(".p2/pool/plugins/bcpg_1.77.0.jar"));
    }
}
