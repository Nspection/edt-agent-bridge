// SPDX-License-Identifier: AGPL-3.0-only
package com.codepilot1c.core.edt.development;

import static org.junit.Assert.*;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.junit.Test;

public class WindowsGraphicsCaptureTest {
    @Test public void readsBgraRowsAndPreservesAlpha() throws Exception {
        var frame = WindowsGraphicsCapture.readFrame(new ByteArrayInputStream(frame(2, 2,
                0xff123456, 0x00112233, 0x80402010, 0xffaabbcc)), 28);
        assertEquals(2, frame.width());
        assertEquals(2, frame.height());
        assertArrayEquals(new int[]{0xff123456, 0x00112233, 0x80402010, 0xffaabbcc}, frame.argb());
    }

    @Test public void rejectsUnexpectedSizeAndDimensions() {
        assertThrows(IOException.class, () -> WindowsGraphicsCapture.readFrame(
                new ByteArrayInputStream(frame(2, 2, 0xff123456)), 16));
        assertThrows(IllegalArgumentException.class, () -> WindowsGraphicsCapture.readFrame(
                new ByteArrayInputStream(frame(6000, 6000)), 12));
    }

    @Test public void rejectsNonCaptureHeaders() {
        byte[] unrecognized = frame(1, 1, 0xff123456);
        unrecognized[0] = 'X';
        assertThrows(IOException.class, () -> WindowsGraphicsCapture.readFrame(
                new ByteArrayInputStream(unrecognized), unrecognized.length));
    }

    private static byte[] frame(int width, int height, int... pixels) {
        ByteBuffer output = ByteBuffer.allocate(12 + 4 * pixels.length).order(ByteOrder.LITTLE_ENDIAN);
        output.putInt(0x31434757).putInt(width).putInt(height);
        for (int pixel : pixels) output.putInt(pixel);
        return output.array();
    }
}
