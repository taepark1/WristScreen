package io.github.wristscreen.phone;

import android.graphics.Bitmap;

import java.io.OutputStream;
import java.util.Arrays;

import io.github.wristscreen.shared.Wire;

/** Worker-owned image encoder. The transport retains the returned bytes until they are sent. */
final class FrameEncoder {
    private static final int MIRROR_TARGET = 112 * 1024;
    private static final int MIRROR_LARGE = 256 * 1024;
    private int[] sampleRow;
    private int lastDetail = -1;
    private int lastQuality;
    private long lastJpegSize;
    private int webpMissDetail = -1;
    private final FlatFrameEncoder flat = new FlatFrameEncoder();
    private LimitedOutput output;

    /** Keep the capture's exact dimensions, even for photographic content near the wire limit. */
    byte[] encodeMirror(Bitmap image) {
        if (image == null || image.isRecycled()) return null;
        int detail = edgePercent(image);
        if (detail <= 20) {
            byte[] png = flat.encode(image, MIRROR_TARGET);
            if (png != null) {
                lastDetail = -1;
                webpMissDetail = -1;
                return png;
            }
            // Colored text and diagrams can exceed the PNG palette but still compress much
            // smaller losslessly. Skip expensive trials on photos and on similar failed UI scenes.
            if (detail >= 3 && (webpMissDetail < 0 || Math.abs(detail - webpMissDetail) > 3)) {
                if (compress(image, Bitmap.CompressFormat.WEBP_LOSSLESS, 90, MIRROR_TARGET)
                        && output.count <= MIRROR_TARGET) {
                    lastDetail = -1;
                    return output.result();
                }
                webpMissDetail = detail;
            }
        } else {
            webpMissDetail = -1;
        }
        int preferred = detail <= 20 ? 90 : 76;
        boolean similar = lastDetail >= 0 && Math.abs(detail - lastDetail) <= 8
                && (detail <= 2) == (lastDetail <= 2) && (detail <= 20) == (lastDetail <= 20);
        int quality = similar ? Math.min(lastQuality, preferred) : preferred;
        boolean first = true;
        while (true) {
            if (!compress(image, Bitmap.CompressFormat.JPEG, quality, Wire.MAX_FRAME_BYTES)) return null;
            long size = output.count;
            if (first && quality < preferred && size < MIRROR_TARGET / 2 && size * 4 < lastJpegSize * 3) {
                // Another scene with a similar edge count can be much easier to compress.
                quality = preferred;
            } else if (size > MIRROR_TARGET && quality > 32) {
                quality = lowerQuality(quality, size, MIRROR_TARGET, 32);
            } else if (size > MIRROR_LARGE && quality > 15) {
                quality = lowerQuality(quality, size, MIRROR_LARGE, 15);
            } else if (size > Wire.MAX_FRAME_BYTES) {
                if (quality == 0) {
                    // A pathological JPEG can still overflow. Keep every pixel and try the
                    // platform's alternative lossy codec before reporting a capture error.
                    if (compress(image, Bitmap.CompressFormat.WEBP_LOSSY, 0, Wire.MAX_FRAME_BYTES)
                            && output.count <= Wire.MAX_FRAME_BYTES) return output.result();
                    return null;
                }
                quality = lowerQuality(quality, size, Wire.MAX_FRAME_BYTES, 0);
            } else {
                lastDetail = detail;
                lastQuality = quality;
                lastJpegSize = size;
                return output.result();
            }
            first = false;
        }
    }

    private static int lowerQuality(int quality, long size, int target, int floor) {
        int estimate = (int) (quality * (double) target / size);
        return Math.max(floor, Math.min(quality - 8, estimate));
    }

    // Sample across the frame. This only chooses compression settings: even a one-pixel change
    // is detected from the complete capture in ProjectionFrames, and every encoded image is full size.
    private int edgePercent(Bitmap image) {
        int width = image.getWidth();
        int height = image.getHeight();
        if (width < 2) return 0;
        if (sampleRow == null || sampleRow.length < width) sampleRow = new int[width];
        int rows = Math.min(24, height);
        int edges = 0;
        int samples = 0;
        for (int row = 0; row < rows; row++) {
            int y = (2 * row + 1) * height / (2 * rows);
            image.getPixels(sampleRow, 0, width, 0, y, width, 1);
            for (int x = 1; x < width; x += 4) {
                if (sampleRow[x] != sampleRow[x - 1]) edges++;
                samples++;
            }
        }
        return edges * 100 / samples;
    }

    private boolean compress(Bitmap image, Bitmap.CompressFormat format, int quality, int budget) {
        if (output == null || output.bytes.length < budget) output = new LimitedOutput(budget);
        output.count = 0;
        return image.compress(format, quality, output) && output.count > 0;
    }

    void close() {
        flat.close();
        webpMissDetail = -1;
        sampleRow = null;
        lastDetail = -1;
        output = null;
    }

    /** Count overflow without ever allocating a full oversize image. */
    private static final class LimitedOutput extends OutputStream {
        final byte[] bytes;
        long count;

        LimitedOutput(int capacity) {
            bytes = new byte[capacity];
        }

        byte[] result() {
            return Arrays.copyOf(bytes, (int) count);
        }

        @Override public void write(int value) {
            if (count < bytes.length) bytes[(int) count] = (byte) value;
            count++;
        }

        @Override public void write(byte[] data, int offset, int length) {
            if (count + length <= bytes.length) {
                System.arraycopy(data, offset, bytes, (int) count, length);
            }
            count += length;
        }
    }
}
