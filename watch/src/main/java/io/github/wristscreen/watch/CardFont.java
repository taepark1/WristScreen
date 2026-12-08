package io.github.wristscreen.watch;

import android.content.Context;

/** One reading size in scaled pixels for watch questions, answers, and read-only review. */
final class CardFont {
    static final int SMALL = 16;
    static final int NORMAL = 20;
    static final int LARGE = 24;

    static float read(Context context) {
        return clamp(context.getSharedPreferences("watch_controls", Context.MODE_PRIVATE)
                .getFloat("card_font_sp", NORMAL));
    }

    static void save(Context context, float size) {
        context.getSharedPreferences("watch_controls", Context.MODE_PRIVATE).edit()
                .putFloat("card_font_sp", clamp(size)).apply();
    }

    static float clamp(float size) {
        return Float.isFinite(size) ? Math.max(14, Math.min(34, size)) : NORMAL;
    }

    private CardFont() {}
}
