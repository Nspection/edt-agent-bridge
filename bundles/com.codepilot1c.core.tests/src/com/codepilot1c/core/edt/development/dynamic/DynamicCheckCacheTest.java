// SPDX-License-Identifier: AGPL-3.0-only
package com.codepilot1c.core.edt.development.dynamic;

import static org.junit.Assert.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import com.codepilot1c.core.edt.development.dynamic.spi.CheckLogic;

/** Compiled-class cache used to keep EDT startup independent of the number of rules (defect D6). */
public class DynamicCheckCacheTest {
    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    private static DynamicCheckCompiler.Compiled compiled() {
        return new DynamicCheckCompiler.Compiled(Map.of(DynamicRule.SOURCE_CLASS_NAME, new byte[]{1, 2, 3}));
    }

    @Test public void keyDependsOnSourceSpiAndCompiler() {
        String base = DynamicCheckCache.key("class Logic {}", "javac");
        assertEquals(base, DynamicCheckCache.key("class Logic {}", "javac"));
        assertNotEquals(base, DynamicCheckCache.key("class Logic {}", "ecj"));
        assertNotEquals(base, DynamicCheckCache.key("class Logic { }", "javac"));
        assertNotNull(base);
        assertEquals(64, base.length());
    }

    @Test public void utf8EncodingInvalidatesOnlyLegacyEcjKeys() throws Exception {
        String source = "class Logic {}";
        String legacyPrefix = source + "\n|spi=" + CheckLogic.SPI_VERSION + "|compiler=";
        var digest = MessageDigest.getInstance("SHA-256");
        var hex = HexFormat.of();
        assertNotEquals(hex.formatHex(digest.digest((legacyPrefix + "ecj").getBytes(StandardCharsets.UTF_8))),
                DynamicCheckCache.key(source, "ecj"));
        assertEquals(hex.formatHex(digest.digest((legacyPrefix + "javac").getBytes(StandardCharsets.UTF_8))),
                DynamicCheckCache.key(source, "javac"));
    }

    @Test public void storesAndLoadsCompiledClasses() throws Exception {
        Path root = folder.getRoot().toPath().resolve("cache");
        System.setProperty("codepilot.dynamic.checks.cacheDir", root.toString());
        try {
            String key = DynamicCheckCache.key("class Logic {}", "javac");
            assertNull(DynamicCheckCache.load(key));
            DynamicCheckCache.store(key, compiled());
            var loaded = DynamicCheckCache.load(key);
            assertNotNull(loaded);
            assertArrayEquals(new byte[]{1, 2, 3}, loaded.classes().get(DynamicRule.SOURCE_CLASS_NAME));
        } finally {
            System.clearProperty("codepilot.dynamic.checks.cacheDir");
        }
    }

    @Test public void incompleteEntryIsNotUsed() throws Exception {
        Path root = folder.getRoot().toPath().resolve("cache");
        System.setProperty("codepilot.dynamic.checks.cacheDir", root.toString());
        try {
            String key = DynamicCheckCache.key("class Logic {}", "javac");
            Path classes = root.resolve(key).resolve("classes");
            Files.createDirectories(classes.resolve("other"));
            Files.write(classes.resolve("other").resolve("Type.class"), new byte[]{9});
            assertNull("an entry without the rule class must be recompiled", DynamicCheckCache.load(key));
        } finally {
            System.clearProperty("codepilot.dynamic.checks.cacheDir");
        }
    }

    @Test public void pruneKeepsTheNewestEntries() throws Exception {
        Path root = folder.getRoot().toPath().resolve("cache");
        System.setProperty("codepilot.dynamic.checks.cacheDir", root.toString());
        try {
            for (int index = 0; index < 4; index++) {
                String key = DynamicCheckCache.key("class Logic " + index + " {}", "javac");
                DynamicCheckCache.store(key, compiled());
                Files.setLastModifiedTime(root.resolve(key), java.nio.file.attribute.FileTime.fromMillis(1000L + index));
            }
            assertEquals(2, DynamicCheckCache.prune(2));
        } finally {
            System.clearProperty("codepilot.dynamic.checks.cacheDir");
        }
    }
}
