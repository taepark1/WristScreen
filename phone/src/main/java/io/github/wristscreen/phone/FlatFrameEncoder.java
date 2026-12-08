package io.github.wristscreen.phone;

import android.graphics.Bitmap;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.zip.CRC32;
import java.util.zip.Deflater;

import io.github.wristscreen.shared.Wire;

/** Single-threaded lossless PNG encoder for opaque screens with at most 256 distinct colors. */
final class FlatFrameEncoder {
    private static final int STRIP_HEIGHT = 24;
    private static final int IHDR = 0x49484452;
    private static final int PLTE = 0x504c5445;
    private static final int IDAT = 0x49444154;
    private static final int IEND = 0x49454e44;
    private final int[] colors = new int[256];
    private final int[] slots = new int[512];
    private final CRC32 checksum = new CRC32();
    private int colorCount;
    private Deflater deflater;
    private int[] pixels;
    private byte[] indices;
    private byte[] compressed;

    /**
     * Call only for images sampled as mostly flat. Returns null if the screen needs too many
     * colors, has transparency, or cannot be encoded within its palette and byte budgets.
     */
    byte[] encode(Bitmap bitmap, int maxBytes) {
        if (bitmap == null || bitmap.isRecycled() || maxBytes < 72) return null;
        int width = bitmap.getWidth();
        int height = bitmap.getHeight();
        if ((long) width * height > 4_000_000) return null;
        int capacity = Math.min(maxBytes, Wire.MAX_FRAME_BYTES);
        int rows = Math.min(STRIP_HEIGHT, height);
        if (pixels == null || pixels.length < width * rows) pixels = new int[width * rows];
        if (indices == null || indices.length < (width + 1) * rows) indices = new byte[(width + 1) * rows];
        if (compressed == null || compressed.length < capacity) compressed = new byte[capacity];
        if (deflater == null) deflater = new Deflater(5);
        deflater.reset();
        Arrays.fill(slots, 0);
        colorCount = 0;
        int size = 0;
        int previousColor = 0;
        int previousIndex = -1;
        for (int top = 0; top < height; top += rows) {
            int stripRows = Math.min(rows, height - top);
            bitmap.getPixels(pixels, 0, width, 0, top, width, stripRows);
            int pixel = 0;
            int dest = 0;
            for (int y = 0; y < stripRows; y++) {
                indices[dest++] = 0; // PNG scanline filter None.
                for (int x = 0; x < width; x++) {
                    int color = pixels[pixel++];
                    if (color != previousColor || previousIndex < 0) {
                        previousColor = color;
                        previousIndex = indexOf(color);
                        if (previousIndex < 0) return null;
                    }
                    indices[dest++] = (byte) previousIndex;
                }
            }
            deflater.setInput(indices, 0, dest);
            while (!deflater.needsInput()) {
                if (size == capacity) return null;
                size += deflater.deflate(compressed, size, capacity - size);
            }
        }
        deflater.finish();
        while (!deflater.finished()) {
            if (size == capacity) return null;
            size += deflater.deflate(compressed, size, capacity - size);
        }
        // Signature and four PNG chunk headers/CRCs plus the 13-byte IHDR total 69 bytes.
        int packetSize = 69 + colorCount * 3 + size;
        if (packetSize > capacity) return null;
        ByteBuffer packet = ByteBuffer.allocate(packetSize);
        packet.putLong(0x89504e470d0a1a0aL);
        packet.putInt(13).putInt(IHDR).putInt(width).putInt(height)
                .put((byte) 8).put((byte) 3).put((byte) 0).put((byte) 0).put((byte) 0);
        finishChunk(packet, 13);
        packet.putInt(colorCount * 3).putInt(PLTE);
        for (int i = 0; i < colorCount; i++) {
            int color = colors[i];
            packet.put((byte) (color >> 16)).put((byte) (color >> 8)).put((byte) color);
        }
        finishChunk(packet, colorCount * 3);
        packet.putInt(size).putInt(IDAT).put(compressed, 0, size);
        finishChunk(packet, size);
        packet.putInt(0).putInt(IEND);
        finishChunk(packet, 0);
        return packet.array();
    }

    private int indexOf(int argb) {
        int slot = (argb * 0x9e3779b9) >>> 23;
        for (int probes = 0; probes < 16; probes++) {
            int index = slots[slot] - 1;
            if (index < 0) {
                if (colorCount == colors.length || (argb >>> 24) != 255) return -1;
                colors[colorCount] = argb;
                slots[slot] = colorCount + 1;
                return colorCount++;
            }
            if (colors[index] == argb) return index;
            slot = (slot + 1) & (slots.length - 1);
        }
        // Prefer the regular encoder to an expensive chain of colliding colors.
        return -1;
    }

    private void finishChunk(ByteBuffer packet, int length) {
        checksum.reset();
        checksum.update(packet.array(), packet.position() - length - 4, length + 4);
        packet.putInt((int) checksum.getValue());
    }

    void close() {
        if (deflater != null) deflater.end();
        deflater = null;
        pixels = null;
        indices = null;
        compressed = null;
    }
}
