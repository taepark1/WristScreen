package io.github.wristscreen.watch;

/** Position and scale of the phone image in watch pixels. */
final class Viewport {
    private int viewWidth, viewHeight;
    private double coverWidth, coverHeight;
    private double zoom = 1, minimumZoom = 1;
    private boolean fitting;
    private float cropX = 0.5f, cropY = 0.5f;

    void layout(int viewWidth, int viewHeight, int frameWidth, int frameHeight, boolean round) {
        this.viewWidth = viewWidth;
        this.viewHeight = viewHeight;
        if (viewWidth <= 0 || viewHeight <= 0 || frameWidth <= 0 || frameHeight <= 0) {
            coverWidth = coverHeight = 0;
            return;
        }
        double sx = (double) viewWidth / frameWidth;
        double sy = (double) viewHeight / frameHeight;
        double cover = Math.max(sx, sy);
        // All four corners of the fitted picture must lie inside the circular glass.
        double fit = round ? Math.min(viewWidth, viewHeight) / Math.hypot(frameWidth, frameHeight)
                : Math.min(sx, sy);
        coverWidth = frameWidth * cover;
        coverHeight = frameHeight * cover;
        minimumZoom = fit / cover;
        if (zoom < minimumZoom) fitting = true;
        if (fitting) zoom = minimumZoom;
    }

    void toggleMode() {
        fitting = !fitting;
        zoom = fitting ? minimumZoom : 1;
    }

    void zoomViaFactor(float factor, float focusX, float focusY) {
        if (!Float.isFinite(factor) || factor <= 0 || coverWidth == 0 || coverHeight == 0) return;
        double nextZoom = Math.max(minimumZoom, Math.min(4, zoom * factor));
        if (nextZoom == zoom) return;
        // Keep the point under the fingers fixed, until an image edge reaches the viewport edge.
        double anchorX = (focusX - left()) / width();
        double anchorY = (focusY - top()) / height();
        zoom = nextZoom;
        fitting = zoom == minimumZoom;
        if (width() > viewWidth) cropX = clamp((anchorX * width() - focusX) / (width() - viewWidth));
        if (height() > viewHeight) cropY = clamp((anchorY * height() - focusY) / (height() - viewHeight));
    }

    void pan(float dx, float dy) {
        // Tracking fractions of the overflow keeps a pan stable across frame and view sizes.
        if (width() > viewWidth) cropX = clamp(cropX - dx / (width() - viewWidth));
        if (height() > viewHeight) cropY = clamp(cropY - dy / (height() - viewHeight));
    }

    private static float clamp(double value) {
        return (float) Math.max(0, Math.min(1, value));
    }

    boolean isFit() { return fitting; }
    boolean isFill() { return !fitting && zoom == 1; }
    float width() { return (float) (coverWidth * zoom); }
    float height() { return (float) (coverHeight * zoom); }
    float left() { return (viewWidth - width()) * (width() > viewWidth ? cropX : 0.5f); }
    float top() { return (viewHeight - height()) * (height() > viewHeight ? cropY : 0.5f); }
}
