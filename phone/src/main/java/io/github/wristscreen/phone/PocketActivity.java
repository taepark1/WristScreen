package io.github.wristscreen.phone;

import android.app.Activity;
import android.os.Build;
import android.os.Bundle;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.window.OnBackInvokedDispatcher;

import java.util.Set;

/** Foreground touch and brightness guard for the dedicated Anki study screen. */
public abstract class PocketActivity extends Activity {
    private TouchGuardView guard;
    private float previousBrightness;
    private final Runnable checkSession = () -> {
        if (!sessionActive()) finish();
    };

    protected abstract boolean sessionActive();
    protected abstract Set<Runnable> sessionListeners();

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (!sessionActive()) {
            finish();
            return;
        }
        Window window = getWindow();
        previousBrightness = window.getAttributes().screenBrightness;
        window.setDecorFitsSystemWindows(false);
        guard = new TouchGuardView(this, this::finish);
        guard.setFocusable(true);
        setContentView(guard);
        WindowInsetsController bars = window.getInsetsController();
        if (bars != null) {
            bars.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            bars.hide(WindowInsets.Type.systemBars());
        }
        if (Build.VERSION.SDK_INT >= 33) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT, this::finish);
        }
    }

    @Override protected void onStart() {
        super.onStart();
        sessionListeners().add(checkSession);
        checkSession.run();
    }

    @Override protected void onResume() {
        super.onResume();
        if (guard == null || isFinishing()) return;
        Window window = getWindow();
        WindowManager.LayoutParams attrs = window.getAttributes();
        // This setting affects the phone panel, while the study service renders the watch card.
        attrs.screenBrightness = 0.01f;
        attrs.flags |= WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON;
        window.setAttributes(attrs);
    }

    @Override public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (!hasFocus && guard != null) guard.cancelHold();
    }

    @Override protected void onPause() {
        if (guard != null) {
            guard.cancelHold();
            Window window = getWindow();
            WindowManager.LayoutParams attrs = window.getAttributes();
            attrs.screenBrightness = previousBrightness;
            attrs.flags &= ~WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON;
            window.setAttributes(attrs);
        }
        if (!isFinishing()) finish();
        super.onPause();
    }

    @Override protected void onStop() {
        sessionListeners().remove(checkSession);
        super.onStop();
    }

    @Override public void onBackPressed() {
        finish();
    }
}
