// SPDX-License-Identifier: AGPL-3.0-only
package com.codepilot1c.core.edt.development;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;

/** Atomic, content-addressed check snapshots. New snapshots can serve a page without parsing the full list. */
final class ChangeCheckSnapshots {
    static final int PAGE_SIZE = 100;
    static final List<String> SECTIONS = List.of("files", "diagnostics", "diagnostics_added", "diagnostics_removed");
    static final Gson JSON = new GsonBuilder().serializeNulls().create();

    private static final byte[] MAGIC = "EDTCHK2\n".getBytes(StandardCharsets.US_ASCII);
    private static final long MAX_BYTES = 256L * 1024 * 1024;
    private static final int MAX_BLOCK_BYTES = 8 * 1024 * 1024;
    private static final int MAX_INDEX_BYTES = 8 * 1024 * 1024;
    // The MCP tool creates a store for each call. Keep retention and active snapshot I/O ordered across stores.
    private static final Object STORAGE_LOCK = new Object();
    private static final java.lang.reflect.Type ROWS_TYPE = new TypeToken<List<Map<String,Object>>>() {}.getType();
    private static final java.lang.reflect.Type MAP_TYPE = new TypeToken<LinkedHashMap<String,Object>>() {}.getType();

    record Page(int total, List<Map<String,Object>> items, String diagnosticDeltaStatus) {}
    record Baseline(Map<String,Object> snapshot, boolean completeDiagnostics) {}
    private record Block(long position, int size) {}
    private record Section(int total, List<Block> blocks) {}
    private record Index(Map<String,Object> metadata, Map<String,Section> sections) {}

    private final Path storage;
    private final ChangeCheckRetention retention;

    ChangeCheckSnapshots(Path storage) throws IOException {
        this.storage = storage.toAbsolutePath().normalize();
        this.retention = new ChangeCheckRetention(this.storage);
        synchronized (STORAGE_LOCK) {
            Path existing = this.storage;
            while (existing.getParent() != null && Files.notExists(existing, LinkOption.NOFOLLOW_LINKS)) {
                existing = existing.getParent();
            }
            ChangeCheckRetention.requireDirectory(existing);
            Files.createDirectories(this.storage);
            ChangeCheckRetention.requireDirectory(this.storage);
        }
    }

    String save(String role, Map<String,Object> snapshot) throws Exception {
        synchronized (STORAGE_LOCK) {
            ChangeCheckRetention.requireDirectory(storage);
            String id = write(role, snapshot);
            retention.prune(id, snapshot.get("baseline_id"));
            return id;
        }
    }

    private String write(String role, Map<String,Object> snapshot) throws Exception {
        var metadata = new LinkedHashMap<>(snapshot);
        SECTIONS.forEach(metadata::remove);
        var sections = new LinkedHashMap<String,Section>();
        var digest = MessageDigest.getInstance("SHA-256");
        digest.update((role + ":").getBytes(StandardCharsets.UTF_8));
        Path temporary = Files.createTempFile(storage, "check-", ".tmp");
        try {
            long position = MAGIC.length;
            try (var output = new DigestOutputStream(new BufferedOutputStream(Files.newOutputStream(temporary)), digest)) {
                output.write(MAGIC);
                for (String section : SECTIONS) {
                    var rows = rows(snapshot, section);
                    var blocks = new ArrayList<Block>();
                    for (int offset = 0; offset < rows.size(); offset += PAGE_SIZE) {
                        byte[] block = encode(rows.subList(offset, Math.min(offset + PAGE_SIZE, rows.size())));
                        if (block.length > MAX_BLOCK_BYTES || position + block.length > MAX_BYTES) {
                            throw new IllegalArgumentException("Check snapshot exceeds the storage limit");
                        }
                        blocks.add(new Block(position, block.length));
                        output.write(block);
                        position += block.length;
                    }
                    sections.put(section, new Section(rows.size(), blocks));
                }
                byte[] index = encode(new Index(metadata, sections));
                if (index.length > MAX_INDEX_BYTES || position + index.length + Long.BYTES > MAX_BYTES) {
                    throw new IllegalArgumentException("Check snapshot exceeds the storage limit");
                }
                output.write(index);
                output.write(ByteBuffer.allocate(Long.BYTES).putLong(position).array());
            }
            String id = "check-" + UUID.nameUUIDFromBytes(digest.digest());
            Path target = file(id);
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                verifySameSnapshot(target, temporary);
                retention.used(target);
            } else {
                try {
                    Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE);
                } catch (FileAlreadyExistsException concurrentSave) {
                    verifySameSnapshot(target, temporary);
                    retention.used(target);
                }
            }
            return id;
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static void verifySameSnapshot(Path target, Path temporary) throws IOException {
        if (!ChangeCheckRetention.isRegular(target) || Files.mismatch(target, temporary) != -1) {
            throw new IllegalStateException("Snapshot identity collision or modified content");
        }
    }

    Page page(String id, String project, String name, int offset, int limit) throws IOException {
        synchronized (STORAGE_LOCK) {
            ChangeCheckRetention.requireDirectory(storage);
            return readPage(id, project, name, offset, limit);
        }
    }

    private Page readPage(String id, String project, String name, int offset, int limit) throws IOException {
        Path file = file(id);
        if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) {
            List<Map<String,Object>> rows = rows(readLegacy(id, project), name);
            int from = Math.min(offset, rows.size());
            int to = (int) Math.min((long) offset + limit, rows.size());
            return new Page(rows.size(), rows.subList(from, to), null);
        }
        try (var reader = new Reader(file, project)) {
            Section section = reader.section(name);
            int from = Math.min(offset, section.total());
            int to = (int) Math.min((long) offset + limit, section.total());
            var page = new ArrayList<Map<String,Object>>(to - from);
            for (int first = from; first < to;) {
                int index = first / PAGE_SIZE;
                int base = index * PAGE_SIZE;
                var block = reader.block(section, index);
                int end = Math.min(to - base, block.size());
                page.addAll(block.subList(first - base, end));
                first = base + end;
            }
            retention.used(file);
            return new Page(section.total(), page,
                    (String) reader.index.metadata().get("diagnostic_delta_status"));
        }
    }

    Baseline baseline(String id, String project) throws IOException {
        synchronized (STORAGE_LOCK) {
            ChangeCheckRetention.requireDirectory(storage);
            return readBaseline(id, project);
        }
    }

    private Baseline readBaseline(String id, String project) throws IOException {
        Path file = file(id);
        if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) {
            return new Baseline(readLegacy(id, project), false);
        }
        try (var reader = new Reader(file, project)) {
            var snapshot = new LinkedHashMap<>(reader.index.metadata());
            for (String name : List.of("files", "diagnostics")) {
                Section section = reader.section(name);
                var rows = new ArrayList<Map<String,Object>>();
                for (int block = 0; block < section.blocks().size(); block++) {
                    rows.addAll(reader.block(section, block));
                }
                snapshot.put(name, rows);
            }
            retention.used(file);
            return new Baseline(snapshot, true);
        }
    }

    private Path file(String id) {
        if (id == null || !id.matches("check-[0-9a-f-]{36}")) throw new IllegalArgumentException("Invalid check ID");
        return storage.resolve(id + ".snapshot");
    }

    private Map<String,Object> readLegacy(String id, String project) throws IOException {
        Path legacy = storage.resolve(id + ".json");
        try {
            if (!ChangeCheckRetention.isRegular(legacy)) throw invalid();
            try (var channel = FileChannel.open(legacy, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                int limit = (int) ChangeCheckRetention.MAX_LEGACY_BYTES;
                if (channel.size() > limit) throw invalid();
                byte[] data = Channels.newInputStream(channel).readNBytes(limit + 1);
                if (data.length > limit) throw invalid();
                String json = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(data)).toString();
                Map<String,Object> snapshot = JSON.fromJson(json, MAP_TYPE);
                requireProject(snapshot, project);
                retention.used(legacy);
                return snapshot;
            }
        } catch (NoSuchFileException missing) {
            throw new IllegalArgumentException("Check snapshot is missing or expired. Run edt_check baseline or changes to capture it again.", missing);
        }
    }

    static boolean hasSnapshotHeader(FileChannel channel) throws IOException {
        long size = channel.size();
        if (size <= MAGIC.length + Long.BYTES || size > MAX_BYTES) return false;
        if (!Arrays.equals(MAGIC, read(channel, 0, MAGIC.length).array())) return false;
        long indexPosition = read(channel, size - Long.BYTES, Long.BYTES).getLong();
        long indexSize = size - Long.BYTES - indexPosition;
        return indexPosition >= MAGIC.length && indexSize > 0 && indexSize <= MAX_INDEX_BYTES;
    }

    private static void requireProject(Map<String,Object> metadata, String project) {
        if (metadata == null || !project.equals(metadata.get("project"))) {
            throw new IllegalArgumentException("Check belongs to another project");
        }
    }

    @SuppressWarnings("unchecked")
    static List<Map<String,Object>> rows(Map<String,Object> snapshot, String section) {
        return (List<Map<String,Object>>) snapshot.getOrDefault(section, List.of());
    }

    private static byte[] encode(Object value) {
        return JSON.toJson(value).getBytes(StandardCharsets.UTF_8);
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Invalid check snapshot");
    }

    private static ByteBuffer read(FileChannel channel, long position, int length) throws IOException {
        var bytes = ByteBuffer.allocate(length);
        while (bytes.hasRemaining()) {
            if (channel.read(bytes, position + bytes.position()) <= 0) throw invalid();
        }
        return bytes.flip();
    }

    private static final class Reader implements AutoCloseable {
        private final FileChannel channel;
        private final long indexPosition;
        private final Index index;

        Reader(Path file, String project) throws IOException {
            if (!ChangeCheckRetention.isRegular(file)) throw invalid();
            channel = FileChannel.open(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
            try {
                long bytes = channel.size();
                if (bytes <= MAGIC.length + Long.BYTES || bytes > MAX_BYTES) throw invalid();
                if (!Arrays.equals(MAGIC, read(channel, 0, MAGIC.length).array())) throw invalid();
                indexPosition = read(channel, bytes - Long.BYTES, Long.BYTES).getLong();
                long indexBytes = bytes - Long.BYTES - indexPosition;
                if (indexPosition < MAGIC.length || indexBytes <= 0 || indexBytes > MAX_INDEX_BYTES) throw invalid();
                index = JSON.fromJson(text(indexPosition, (int) indexBytes), Index.class);
                if (index == null || index.sections() == null) throw invalid();
                requireProject(index.metadata(), project);
            } catch (Exception failure) {
                try {
                    channel.close();
                } catch (IOException closeFailure) {
                    failure.addSuppressed(closeFailure);
                }
                throw failure;
            }
        }

        Section section(String name) {
            Section section = index.sections().get(name);
            if (section == null || section.total() < 0 || section.blocks() == null
                    || section.blocks().size() != (section.total() + (long) PAGE_SIZE - 1) / PAGE_SIZE) {
                throw invalid();
            }
            return section;
        }

        List<Map<String,Object>> block(Section section, int number) throws IOException {
            Block block = section.blocks().get(number);
            if (block == null || block.position() < MAGIC.length || block.size() <= 0
                    || block.size() > MAX_BLOCK_BYTES || block.position() > indexPosition - block.size()) {
                throw invalid();
            }
            List<Map<String,Object>> rows = JSON.fromJson(text(block.position(), block.size()), ROWS_TYPE);
            if (rows == null || rows.size() != Math.min(PAGE_SIZE, section.total() - number * PAGE_SIZE)) throw invalid();
            return rows;
        }

        private String text(long position, int bytes) throws IOException {
            return StandardCharsets.UTF_8.decode(read(channel, position, bytes)).toString();
        }

        @Override public void close() throws IOException {
            channel.close();
        }
    }
}
