// SPDX-License-Identifier: AGPL-3.0-only
package com.codepilot1c.core.edt.development;

import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import javax.imageio.ImageIO;

final class FormVisualMetrics {
    record Sample(Rectangle bounds, int rgb, long pixels) {}
    record Difference(long pixels, BufferedImage image) {}

    private FormVisualMetrics() {}

    static BufferedImage readPng(Path path) throws IOException {
        try (var input = ImageIO.createImageInputStream(path.toFile())) {
            if (input == null) throw new IOException("PNG is unavailable");
            var readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) throw new IOException("PNG is unreadable");
            var reader = readers.next();
            try {
                if (!"png".equalsIgnoreCase(reader.getFormatName())) throw new IOException("Expected PNG");
                reader.setInput(input, true, true);
                long pixels = (long) reader.getWidth(0) * reader.getHeight(0);
                if (pixels < 1 || pixels > 16_000_000) throw new IOException("PNG exceeds pixel budget");
                return reader.read(0);
            } finally {
                reader.dispose();
            }
        }
    }

    static void requireRegion(BufferedImage image, Rectangle region) {
        if (!new Rectangle(0, 0, image.getWidth(), image.getHeight()).contains(region))
            throw new IllegalArgumentException("Target region is outside the captured raster");
    }

    static Sample sample(BufferedImage image, Rectangle region, int reference, int tolerance) {
        requireRegion(image, region);
        var histogram = new HashMap<Integer, Long>();
        int left = region.x + region.width, top = region.y + region.height, right = -1, bottom = -1;
        long count = 0;
        for (int y = region.y; y < region.y + region.height; y++) {
            for (int x = region.x; x < region.x + region.width; x++) {
                int argb = image.getRGB(x, y);
                int rgb = argb & 0xFFFFFF;
                if ((argb >>> 24) == 0 || rgbDistance(rgb, reference) > tolerance) continue;
                histogram.merge(rgb, 1L, Long::sum);
                left = Math.min(left, x);
                right = Math.max(right, x);
                top = Math.min(top, y);
                bottom = Math.max(bottom, y);
                count++;
            }
        }
        if (count == 0) return null;
        int dominant = histogram.entrySet().stream().max(Map.Entry.<Integer, Long>comparingByValue()
                .thenComparing(entry -> -entry.getKey())).orElseThrow().getKey();
        return new Sample(new Rectangle(left, top, right - left + 1, bottom - top + 1), dominant, count);
    }

    static Difference difference(BufferedImage before, BufferedImage after, Rectangle region, int tolerance) {
        requireRegion(before, region);
        requireRegion(after, region);
        long changed = 0;
        var diff = new BufferedImage(region.width, region.height, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < region.height; y++) {
            for (int x = 0; x < region.width; x++) {
                int a = before.getRGB(region.x + x, region.y + y);
                int b = after.getRGB(region.x + x, region.y + y);
                if ((a >>> 24) == 0) a = 0;
                if ((b >>> 24) == 0) b = 0;
                boolean different = rgbDistance(a, b) > tolerance || Math.abs((a >>> 24) - (b >>> 24)) > tolerance;
                if (different) changed++;
                diff.setRGB(x, y, different ? 0xFFFF3864 : (b & 0x00FFFFFF) | 0x55000000);
            }
        }
        return new Difference(changed, diff);
    }

    static int rgbDistance(int a, int b) {
        return Math.max(Math.abs(((a >>> 16) & 255) - ((b >>> 16) & 255)),
                Math.max(Math.abs(((a >>> 8) & 255) - ((b >>> 8) & 255)), Math.abs((a & 255) - (b & 255))));
    }

    static Map<String, Object> report(Rectangle bounds) {
        return Map.of("x", bounds.x, "y", bounds.y, "width", bounds.width, "height", bounds.height);
    }

    static Map<String, Object> report(Sample sample) {
        var result = new LinkedHashMap<String, Object>();
        result.put("bounds", report(sample.bounds()));
        result.put("rgb", "#%06X".formatted(sample.rgb()));
        result.put("matched_pixels", sample.pixels());
        return result;
    }
}
