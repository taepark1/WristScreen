package io.github.wristscreen.phone;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BlendMode;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Display;

import java.io.Closeable;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

final class ProjectionFrames implements Closeable {
    private static final int MAX_SHORT_EDGE = 1080;
    private static final int MAX_LONG_EDGE = 2400;
    private static final int FRAME_INTERVAL_MS = 334;
    private static final int REPLAY_DELAY_MS = 200;
    private static final int FIRST_FRAME_TIMEOUT_MS = 4000;
    private static final int COPY_ROWS = 32;

    private final MediaProjection projection;
    private final DisplayManager displays;
    private final Consumer<String> onEnded;
    private final HandlerThread thread = new HandlerThread("WristScreen-Capture");
    private final Handler worker;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final FrameEncoder encoder = new FrameEncoder();
    private final DisplayMetrics displayMetrics = new DisplayMetrics();
    private final Runnable sample = this::sendLatest;
    private final Runnable replay = this::replayLastFrame;
    private final Runnable firstFrameTimeout = () ->
            recover("휴대폰에서 공유 화면의 첫 프레임을 받지 못했어요. 공유할 화면을 열고 다시 시작하세요.", null);

    // The worker owns the peer's sink, the display and all its capture resources.
    private Consumer<byte[]> emit;
    private ImageReader reader;
    private VirtualDisplay virtualDisplay;
    private boolean createAttempted;
    private boolean rotationRegistered;
    private boolean retriedSurface;
    private Bitmap pixels;
    private Bitmap incoming;
    private boolean hasPixels;
    private byte[] lastFrame;
    private boolean replayed;
    private int lastFrameWidth;
    private int lastFrameHeight;
    private long nextFrameTime;
    private boolean samplePending;
    private int contentWidth;
    private int contentHeight;

    // Row padding is device-dependent. Use bounded strips instead of a third full-size raster.
    private Bitmap strip;
    private ByteBuffer packed;
    private final Canvas copier = new Canvas();
    private final Paint copyPaint = new Paint();
    private final Rect from = new Rect();
    private final Rect to = new Rect();

    private final MediaProjection.Callback projectionEvents = new MediaProjection.Callback() {
        @Override public void onStop() {
            end("휴대폰의 화면 공유가 종료됐어요. 계속 보려면 휴대폰에서 공유를 다시 승인하세요.");
        }

        @Override public void onCapturedContentResize(int width, int height) {
            if (width > 0 && height > 0) {
                contentWidth = width;
                contentHeight = height;
                if (emit != null) configureDisplay();
            }
        }
    };

    private final DisplayManager.DisplayListener rotation = new DisplayManager.DisplayListener() {
        @Override public void onDisplayAdded(int id) {}
        @Override public void onDisplayRemoved(int id) {}
        @Override public void onDisplayChanged(int id) {
            if (id == Display.DEFAULT_DISPLAY && emit != null) configureDisplay();
        }
    };

    ProjectionFrames(Context context, MediaProjection projection, Consumer<String> onEnded) {
        this.projection = projection;
        this.displays = context.getSystemService(DisplayManager.class);
        this.onEnded = onEnded;
        copyPaint.setBlendMode(BlendMode.SRC);
        thread.start();
        worker = new Handler(thread.getLooper());
        try {
            projection.registerCallback(projectionEvents, worker);
        } catch (RuntimeException failure) {
            thread.quitSafely();
            throw failure;
        }
    }

    void start(Consumer<byte[]> sink) {
        worker.post(() -> {
            if (closed.get() || emit == sink) return;
            try {
                if (emit != null) detachSurface();
                emit = sink;
                nextFrameTime = 0;
                if (Build.VERSION.SDK_INT < 34 && !rotationRegistered) {
                    displays.registerDisplayListener(rotation, worker);
                    rotationRegistered = true;
                }
                configureDisplay();
            } catch (RuntimeException failure) {
                Log.w("WristScreen", "Unable to start capture", failure);
                end("휴대폰 화면 캡처를 시작할 수 없어요. 공유를 다시 시작하세요.");
            }
        });
    }

    void pause() {
        worker.post(() -> {
            if (closed.get() || emit == null) return;
            emit = null;
            try {
                detachSurface(); // Retain only the compressed frame and the projection session.
            } catch (RuntimeException failure) {
                Log.w("WristScreen", "Unable to detach capture", failure);
                end("휴대폰의 화면 공유가 종료됐어요. 다시 시작하세요.");
            }
        });
    }

    private void configureDisplay() {
        if (closed.get() || emit == null) return;
        try {
            Display screen = displays.getDisplay(Display.DEFAULT_DISPLAY);
            if (screen == null) {
                end("휴대폰 화면 크기를 확인할 수 없어요.");
                return;
            }
            screen.getRealMetrics(displayMetrics);
            int rawWidth = contentWidth > 0 ? contentWidth : displayMetrics.widthPixels;
            int rawHeight = contentHeight > 0 ? contentHeight : displayMetrics.heightPixels;
            double scale = Math.min(1.0, Math.min(
                    (double) MAX_LONG_EDGE / Math.max(1, Math.max(rawWidth, rawHeight)),
                    (double) MAX_SHORT_EDGE / Math.max(1, Math.min(rawWidth, rawHeight))));
            int width = Math.max(1, (int) Math.round(rawWidth * scale));
            int height = Math.max(1, (int) Math.round(rawHeight * scale));
            if (reader != null && reader.getWidth() == width && reader.getHeight() == height) return;

            detachSurface();
            if (lastFrameWidth != width || lastFrameHeight != height) lastFrame = null;
            // acquireLatestImage() needs two free slots to discard an older image.
            reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2);
            reader.setOnImageAvailableListener(source -> {
                if (source == reader && !closed.get() && emit != null) scheduleSample();
            }, worker);
            pixels = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            incoming = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            int density = Math.max(1, displayMetrics.densityDpi);
            if (closed.get()) return;
            if (virtualDisplay == null) {
                // Android 14+ treats projection consent as single-use, including an ambiguous
                // failure during this call. Never attempt a second create with this token.
                createAttempted = true;
                virtualDisplay = projection.createVirtualDisplay("WristScreen", width, height, density,
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader.getSurface(), null, worker);
                if (virtualDisplay == null) {
                    end("휴대폰에 공유용 화면을 만들 수 없어요. 공유를 다시 시작하세요.");
                    return;
                }
            } else {
                virtualDisplay.resize(width, height, density);
                virtualDisplay.setSurface(reader.getSurface());
            }
            worker.postDelayed(firstFrameTimeout, FIRST_FRAME_TIMEOUT_MS);
            if (lastFrame != null) worker.postDelayed(replay, REPLAY_DELAY_MS);
            scheduleSample();
        } catch (RuntimeException | OutOfMemoryError failure) {
            recover("휴대폰 화면 캡처를 시작할 수 없어요. 공유를 다시 시작하세요.", failure);
        }
    }

    private void recover(String reason, Throwable failure) {
        if (closed.get() || emit == null) return;
        if (failure instanceof SecurityException) {
            Log.w("WristScreen", "MediaProjection authorization ended", failure);
            end("휴대폰의 화면 공유 승인이 종료됐어요. 다시 승인하세요.");
            return;
        }
        if (retriedSurface || (createAttempted && virtualDisplay == null)) {
            Log.w("WristScreen", "Capture ended: " + reason, failure);
            end(reason);
            return;
        }
        Log.w("WristScreen", "Retrying capture at the same resolution: " + reason, failure);
        retriedSurface = true;
        // A cached image from before this error cannot prove the replacement surface works.
        lastFrame = null;
        try {
            detachSurface();
        } catch (RuntimeException detachFailure) {
            Log.w("WristScreen", "Unable to reset the capture surface", detachFailure);
            end(reason);
            return;
        }
        // Yield so a pending OS stop, explicit close, or peer loss wins before the retry.
        worker.post(this::configureDisplay);
    }

    private void replayLastFrame() {
        if (closed.get() || emit == null || lastFrame == null) return;
        // A fresh buffer can already be queued while its ImageReader callback is still
        // waiting on this Handler. Prefer it over the old card at the reconnect deadline.
        byte[] cached = lastFrame;
        worker.removeCallbacks(sample);
        sendLatest();
        if (closed.get() || emit == null || cached != lastFrame) return;
        replayed = true;
        nextFrameTime = SystemClock.uptimeMillis() + FRAME_INTERVAL_MS;
        emit.accept(lastFrame);
        // A static card may not generate another image. This peer now has a usable frame.
        // Keep listening for changes without tearing down its surface on the cold-start timer.
        worker.removeCallbacks(firstFrameTimeout);
    }

    private void scheduleSample() {
        if (samplePending) return;
        samplePending = true;
        worker.postAtTime(sample, Math.max(SystemClock.uptimeMillis(), nextFrameTime));
    }

    private void sendLatest() {
        samplePending = false;
        if (closed.get() || emit == null || reader == null) return;
        if (SystemClock.uptimeMillis() < nextFrameTime) {
            scheduleSample();
            return;
        }
        try {
            if (!readChangedPixels()) return;
            byte[] frame = encoder.encodeMirror(pixels);
            if (frame == null) {
                recover("원래 크기의 공유 화면을 압축할 수 없어요. 공유를 다시 시작하세요.", null);
                return;
            }
            publish(frame);
        } catch (RuntimeException | OutOfMemoryError failure) {
            recover("휴대폰에서 화면을 읽을 수 없어요. 공유를 다시 시작하세요.", failure);
        }
    }

    private void publish(byte[] frame) {
        if (closed.get() || emit == null) return;
        worker.removeCallbacks(firstFrameTimeout);
        worker.removeCallbacks(replay);
        if (replayed) {
            replayed = false;
            if (Arrays.equals(lastFrame, frame)) return;
        }
        // The first change after an idle interval is sent immediately. Duplicate buffers
        // neither consume a frame slot nor postpone a later change.
        nextFrameTime = SystemClock.uptimeMillis() + FRAME_INTERVAL_MS;
        retriedSurface = false;
        lastFrame = frame;
        lastFrameWidth = pixels.getWidth();
        lastFrameHeight = pixels.getHeight();
        emit.accept(frame);
    }

    private boolean readChangedPixels() {
        try (Image image = reader.acquireLatestImage()) {
            if (image == null) return false;
            copyPlane(image, incoming);
        }
        if (hasPixels && pixels.sameAs(incoming)) return false;
        Bitmap previous = pixels;
        pixels = incoming;
        incoming = previous;
        hasPixels = true;
        return true;
    }

    private void copyPlane(Image image, Bitmap target) {
        Image.Plane plane = image.getPlanes()[0];
        ByteBuffer source = plane.getBuffer().duplicate();
        int pixelStride = plane.getPixelStride();
        int rowStride = plane.getRowStride();
        int width = image.getWidth();
        int height = image.getHeight();
        int rowBytes = width * 4;
        if (pixelStride == 4 && rowStride == rowBytes) {
            target.copyPixelsFromBuffer(source);
            return;
        }
        if (strip == null) {
            int rows = Math.min(COPY_ROWS, height);
            strip = Bitmap.createBitmap(width, rows, Bitmap.Config.ARGB_8888);
            packed = ByteBuffer.allocateDirect(rowBytes * rows);
        }
        int initial = source.position();
        int end = source.limit();
        copier.setBitmap(target);
        try {
            for (int top = 0; top < height; top += strip.getHeight()) {
                int rows = Math.min(strip.getHeight(), height - top);
                packed.clear();
                for (int y = top; y < top + rows; y++) {
                    int row = initial + y * rowStride;
                    source.limit(end);
                    if (pixelStride == 4) {
                        // Some devices omit the padding bytes after the final row.
                        source.position(row);
                        source.limit(row + rowBytes);
                        packed.put(source);
                    } else {
                        for (int x = 0; x < width; x++) {
                            packed.putInt(source.getInt(row + x * pixelStride));
                        }
                    }
                }
                // For a short last strip the unused bytes are neither read from the plane
                // nor drawn. copyPixelsFromBuffer requires capacity for the entire bitmap.
                packed.rewind();
                strip.copyPixelsFromBuffer(packed);
                from.set(0, 0, width, rows);
                to.set(0, top, width, top + rows);
                copier.drawBitmap(strip, from, to, copyPaint);
            }
        } finally {
            copier.setBitmap(null);
        }
    }

    private void detachSurface() {
        try {
            if (virtualDisplay != null && reader != null) virtualDisplay.setSurface(null);
        } finally {
            releaseSurface();
        }
    }

    private void releaseSurface() {
        worker.removeCallbacks(sample);
        worker.removeCallbacks(replay);
        worker.removeCallbacks(firstFrameTimeout);
        samplePending = false;
        replayed = false;
        hasPixels = false;
        if (reader != null) {
            reader.close();
            reader = null;
        }
        if (pixels != null) {
            pixels.recycle();
            pixels = null;
        }
        if (incoming != null) {
            incoming.recycle();
            incoming = null;
        }
        if (strip != null) {
            strip.recycle();
            strip = null;
        }
        packed = null;
        encoder.close();
    }

    private void end(String reason) {
        if (!closed.compareAndSet(false, true)) return;
        try {
            releaseProjection();
        } finally {
            onEnded.accept(reason);
        }
    }

    @Override public void close() {
        if (closed.compareAndSet(false, true)) worker.post(this::releaseProjection);
    }

    private void releaseProjection() {
        emit = null;
        lastFrame = null;
        // Android may already have stopped the projection or removed the display. A failed
        // release must not escape the capture thread or skip the other owned resources.
        try {
            if (rotationRegistered) releaseSafely(() -> displays.unregisterDisplayListener(rotation));
            if (virtualDisplay != null) releaseSafely(virtualDisplay::release);
            virtualDisplay = null;
            releaseSafely(this::releaseSurface);
            releaseSafely(() -> projection.unregisterCallback(projectionEvents));
            releaseSafely(projection::stop);
        } finally {
            thread.quitSafely();
        }
    }

    private void releaseSafely(Runnable release) {
        try {
            release.run();
        } catch (RuntimeException alreadyStopped) {
            Log.w("WristScreen", "Error releasing screen capture resource", alreadyStopped);
        }
    }
}
