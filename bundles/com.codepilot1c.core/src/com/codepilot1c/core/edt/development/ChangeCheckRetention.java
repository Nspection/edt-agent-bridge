// SPDX-License-Identifier: AGPL-3.0-only
package com.codepilot1c.core.edt.development;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

final class ChangeCheckRetention {
    static final String PROPERTY = "codepilot.checks.retentionDays";
    static final int DEFAULT_DAYS = 7;
    static final long MAX_LEGACY_BYTES = 8L * 1024 * 1024;
    private static final Pattern OWNED_NAME = Pattern.compile(
            "check-[0-9a-f]{8}-[0-9a-f]{4}-3[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}\\.(snapshot|json)");

    private final Path storage;
    private final int days;

    ChangeCheckRetention(Path storage) {
        this.storage = storage;
        this.days = configuredDays(System.getProperty(PROPERTY));
    }

    static int configuredDays(String setting) {
        if (setting == null) return DEFAULT_DAYS;
        try {
            int days = Integer.parseInt(setting.strip());
            return days >= 0 ? days : DEFAULT_DAYS;
        } catch (NumberFormatException invalid) {
            return DEFAULT_DAYS;
        }
    }

    static void requireDirectory(Path path) throws IOException {
        var attrs = attributes(path);
        // A Windows junction is not necessarily reported as a symbolic link.
        if (!attrs.isDirectory() || attrs.isSymbolicLink() || attrs.isOther() || !path.equals(path.toRealPath())) {
            throw new IOException("Linked or replaced check snapshot directory");
        }
    }

    static boolean isRegular(Path path) throws IOException {
        return regular(attributes(path));
    }

    void used(Path file) {
        if (days == 0) return;
        try {
            requireDirectory(storage);
            if (isRegular(file)) {
                Files.getFileAttributeView(file, BasicFileAttributeView.class, LinkOption.NOFOLLOW_LINKS)
                        .setTimes(FileTime.from(Instant.now()), null, null);
            }
        } catch (IOException | SecurityException unavailable) {
            // Availability of a snapshot does not depend on writing its retention timestamp.
        }
    }

    void prune(String savedId, Object baselineId) {
        if (days == 0) return;
        Instant cutoff = Instant.now().minus(days, ChronoUnit.DAYS);
        try {
            requireDirectory(storage);
            try (var files = Files.newDirectoryStream(storage, "check-*")) {
                for (Path file : files) {
                    String name = file.getFileName().toString();
                    if (!OWNED_NAME.matcher(name).matches()) continue;
                    String id = name.substring(0, name.lastIndexOf('.'));
                    if (id.equals(savedId) || id.equals(baselineId)) continue;
                    try {
                        var before = attributes(file);
                        if (!regular(before) || !before.lastModifiedTime().toInstant().isBefore(cutoff)
                                || !ownedFile(file, name, before.size())) continue;
                        requireDirectory(storage);
                        var after = attributes(file);
                        if (regular(after) && after.size() == before.size()
                                && after.lastModifiedTime().equals(before.lastModifiedTime())
                                && after.creationTime().equals(before.creationTime())
                                && Objects.equals(after.fileKey(), before.fileKey())) {
                            Files.delete(file);
                        }
                    } catch (IOException | IllegalArgumentException | SecurityException unavailable) {
                        // Missing, locked and unreadable entries can be retried on a later save.
                    }
                }
            }
        } catch (IOException | DirectoryIteratorException | SecurityException unavailable) {
            // Keep a successful baseline or report even if cleanup could not run.
        }
    }

    private static boolean ownedFile(Path file, String name, long size) throws IOException {
        try (var input = FileChannel.open(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            if (name.endsWith(".snapshot")) return ChangeCheckSnapshots.hasSnapshotHeader(input);
            if (size < 2 || size > MAX_LEGACY_BYTES) return false;
            // The legacy writer derived the file name directly from these JSON bytes.
            for (String role : List.of("baseline", "report")) {
                byte[] prefix = (role + ":").getBytes(StandardCharsets.UTF_8);
                var legacy = ByteBuffer.allocate(prefix.length + (int) size);
                legacy.put(prefix);
                while (legacy.hasRemaining()) {
                    if (input.read(legacy, legacy.position() - prefix.length) <= 0) return false;
                }
                if (name.equals("check-" + UUID.nameUUIDFromBytes(legacy.array()) + ".json")) return true;
            }
            return false;
        }
    }

    private static BasicFileAttributes attributes(Path path) throws IOException {
        return Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
    }

    private static boolean regular(BasicFileAttributes attrs) {
        return attrs.isRegularFile() && !attrs.isSymbolicLink() && !attrs.isOther();
    }
}
