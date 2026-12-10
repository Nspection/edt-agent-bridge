// SPDX-License-Identifier: AGPL-3.0-only
package com.codepilot1c.core.edt.development;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

import com.google.gson.JsonObject;

/** Durable reservations for SDK conversions whose exit has not been proved. */
final class NativeConversionPending {
    private final Path journal;

    NativeConversionPending(Path root) {
        journal = root.resolve("pending-conversions.json");
    }

    String conflictingHost(String baseUuid, String baseIdentity) throws Exception {
        return find(read(), baseUuid, baseIdentity);
    }

    boolean contains(String hostId) throws Exception {
        return read().has(hostId);
    }

    void claim(String hostId, String baseUuid, String baseIdentity) throws Exception {
        // Eclipse owns this workspace exclusively; synchronize the short read/modify/write across services.
        synchronized (NativeConversionPending.class) {
            JsonObject pending = read();
            String owner = find(pending, baseUuid, baseIdentity);
            if (owner != null) throw new NativeHostService.PreparationOutcomeUnknown(owner, null);
            if (!hostId.matches("[a-f0-9]{32}") || pending.has(hostId))
                throw new IllegalStateException("Invalid Native conversion reservation");
            JsonObject target = new JsonObject();
            target.addProperty("base_uuid", baseUuid);
            target.addProperty("base_identity_sha256", baseIdentity);
            validateTarget(target);
            pending.add(hostId, target);
            NativeHostState.write(journal, pending);
        }
    }

    void complete(String hostId) throws Exception {
        synchronized (NativeConversionPending.class) {
            JsonObject pending = read();
            if (pending.remove(hostId) == null)
                throw new IllegalStateException("Native conversion reservation is missing");
            NativeHostState.write(journal, pending);
        }
    }

    private JsonObject read() throws Exception {
        if (!journal.getParent().toRealPath().equals(journal.getParent().toAbsolutePath().normalize()))
            throw new IllegalStateException("Native conversion journal path changed");
        if (Files.notExists(journal, LinkOption.NOFOLLOW_LINKS)) return new JsonObject();
        if (!Files.isRegularFile(journal, LinkOption.NOFOLLOW_LINKS)
                || !journal.toRealPath().equals(journal.toAbsolutePath().normalize()))
            throw new IllegalStateException("Native conversion journal path changed");
        JsonObject pending;
        try {
            pending = NativeHostState.read(journal);
        } catch (RuntimeException corrupt) {
            throw new IllegalStateException("Invalid Native conversion journal");
        }
        for (var entry : pending.entrySet()) {
            if (!entry.getKey().matches("[a-f0-9]{32}") || !entry.getValue().isJsonObject())
                throw new IllegalStateException("Invalid Native conversion journal entry");
            validateTarget(entry.getValue().getAsJsonObject());
        }
        return pending;
    }

    private static void validateTarget(JsonObject target) {
        if (target.size() != 2
                || !matches(target, "base_uuid", "[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")
                || !matches(target, "base_identity_sha256", "[a-f0-9]{64}"))
            throw new IllegalStateException("Invalid Native conversion target record");
    }

    private static boolean matches(JsonObject target, String key, String pattern) {
        var value = target.get(key);
        return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()
                && value.getAsString().matches(pattern);
    }

    private static String find(JsonObject pending, String baseUuid, String baseIdentity) {
        for (var entry : pending.entrySet()) {
            JsonObject target = entry.getValue().getAsJsonObject();
            if (baseUuid.equals(target.get("base_uuid").getAsString())
                    || baseIdentity.equals(target.get("base_identity_sha256").getAsString()))
                return entry.getKey();
        }
        return null;
    }
}
