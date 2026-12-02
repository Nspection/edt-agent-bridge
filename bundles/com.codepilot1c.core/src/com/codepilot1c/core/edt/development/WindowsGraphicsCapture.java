// SPDX-License-Identifier: AGPL-3.0-only
package com.codepilot1c.core.edt.development;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.concurrent.TimeUnit;

/** Bounded, window-only capture via the helper in the Bridge bundle. */
final class WindowsGraphicsCapture {
    private static final String HELPER = "testclient-capture-wgc.exe";
    private static final int MAGIC = 0x31434757; // WGC1 in little endian.
    private static final long WINDOWS_EPOCH_MILLIS = 11_644_473_600_000L;

    record Frame(int width, int height, int[] argb) {}

    static Frame capture(long pid, long window, Instant started, Path folder,
                         ProcessCaptureLease lease) throws IOException, InterruptedException {
        lease.check();
        Path scratch = Files.createTempDirectory(folder, "wgc-");
        Path executable = scratch.resolve(HELPER);
        Path image = scratch.resolve("frame.bgra");
        try {
            try (InputStream binary = WindowsGraphicsCapture.class.getResourceAsStream(
                    "/resources/test-client/" + HELPER)) {
                if (binary == null) throw new IOException("Windows Graphics Capture helper is missing from the Bridge bundle");
                Files.copy(binary, executable);
            }
            lease.check();
            long creationMillis = started.toEpochMilli() + WINDOWS_EPOCH_MILLIS;
            Process child = new ProcessBuilder(executable.toString(), Long.toString(pid),
                    ProcessCaptureScope.hex(window), Long.toString(creationMillis), image.toString())
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
            try {
                while (!child.waitFor(50, TimeUnit.MILLISECONDS)) lease.check();
                lease.check();
                int status = child.exitValue();
                if (status == 2) throw new IOException("Windows Graphics Capture is unavailable");
                if (status != 0) throw new IOException(
                        "Windows Graphics Capture could not capture the selected TestClient window (exit " + status + ")");
                try (InputStream data = Files.newInputStream(image)) {
                    return readFrame(data, Files.size(image));
                }
            } finally {
                if (child.isAlive()) child.destroyForcibly().waitFor();
            }
        } finally {
            remove(image);
            remove(executable);
            remove(scratch);
        }
    }

    static Frame readFrame(InputStream input, long length) throws IOException {
        DataInputStream data = new DataInputStream(new BufferedInputStream(input));
        if (Integer.reverseBytes(data.readInt()) != MAGIC)
            throw new IOException("Invalid Windows Graphics Capture frame header");
        int width = Integer.reverseBytes(data.readInt());
        int height = Integer.reverseBytes(data.readInt());
        ProcessWindowCapture.dimensions(width, height);
        if (length != 12L + 4L * width * height)
            throw new IOException("Windows Graphics Capture frame length does not match its dimensions");

        int[] pixels = new int[width * height];
        byte[] row = new byte[width * 4];
        var packed = ByteBuffer.wrap(row).order(ByteOrder.LITTLE_ENDIAN).asIntBuffer();
        for (int offset = 0; offset < pixels.length; offset += width) {
            data.readFully(row);
            packed.rewind();
            packed.get(pixels, offset, width);
        }
        return new Frame(width, height, pixels);
    }

    private static void remove(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException locked) {
            // The path belongs to this capture only. A locked scratch file is not published.
        }
    }

    private WindowsGraphicsCapture() {}
}
