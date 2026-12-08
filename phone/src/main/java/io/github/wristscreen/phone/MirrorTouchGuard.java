package io.github.wristscreen.phone;

import android.app.AppOpsManager;
import android.app.KeyguardManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.util.Log;
import android.view.Display;
import android.view.View;
import android.view.WindowManager;

/** Touchable overlay with no drawn pixels and no key focus. All UI access stays on main. */
final class MirrorTouchGuard {
    private final Context context;
    private final Runnable dismissed;
    private final Handler main = new Handler(Looper.getMainLooper());
    private WindowManager windows;
    private TouchGuardView view;
    private boolean watchingPermission;
    private boolean watchingPower;

    MirrorTouchGuard(Context context, Runnable dismissed) {
        this.context = context;
        this.dismissed = dismissed;
    }

    boolean isShowing() { return view != null; }

    private final AppOpsManager.OnOpChangedListener permissionChanged =
            (op, pkg) -> main.post(this::checkPermission);
    private final BroadcastReceiver screenOff = new BroadcastReceiver() {
        @Override public void onReceive(Context ignored, Intent intent) {
            if (Intent.ACTION_SCREEN_OFF.equals(intent.getAction()) && isShowing()) dismissed.run();
        }
    };

    private void checkPermission() {
        if (isShowing() && !Settings.canDrawOverlays(context)) dismissed.run();
    }

    boolean show() {
        if (isShowing()) return true;
        if (!Settings.canDrawOverlays(context)
                || context.getSystemService(KeyguardManager.class).isKeyguardLocked()
                || !context.getSystemService(PowerManager.class).isInteractive()) return false;
        try {
            Display display = context.getSystemService(DisplayManager.class)
                    .getDisplay(Display.DEFAULT_DISPLAY);
            if (display == null) return false;
            int type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY;
            Context windowContext = context.createDisplayContext(display).createWindowContext(type, null);
            windows = windowContext.getSystemService(WindowManager.class);
            TouchGuardView candidate = new TouchGuardView(windowContext, dismissed);
            candidate.setFocusable(false);
            // Transparent surface pixels preserve the captured image. The window itself remains
            // visible and touchable so input is consumed instead of falling through to AnkiDroid.
            WindowManager.LayoutParams layout = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
                    type, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                    | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                    | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN, PixelFormat.TRANSLUCENT);
            layout.screenBrightness = 0.01f;
            layout.setTitle("손목 화면 터치 잠금");
            candidate.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
                @Override public void onViewAttachedToWindow(View v) {}
                @Override public void onViewDetachedFromWindow(View v) {
                    main.post(() -> { if (view == v) dismissed.run(); });
                }
            });
            windows.addView(candidate, layout);
            view = candidate;
            context.getSystemService(AppOpsManager.class).startWatchingMode(
                    AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW, context.getPackageName(), permissionChanged);
            watchingPermission = true;
            IntentFilter filter = new IntentFilter(Intent.ACTION_SCREEN_OFF);
            if (Build.VERSION.SDK_INT >= 33) {
                context.registerReceiver(screenOff, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                context.registerReceiver(screenOff, filter);
            }
            watchingPower = true;
            // The user may have changed permission while WindowManager was adding the overlay.
            if (Settings.canDrawOverlays(context)) return true;
        } catch (RuntimeException failure) {
            Log.w("WristScreen", "Could not attach mirror touch guard", failure);
        }
        hide();
        return false;
    }

    void hide() {
        // Clear identity before removing the view; its detach callback may run synchronously.
        TouchGuardView old = view;
        view = null;
        if (old != null) {
            old.cancelHold();
            try {
                windows.removeViewImmediate(old);
            } catch (IllegalArgumentException alreadyRemoved) {
                Log.i("WristScreen", "Mirror touch guard was already detached");
            }
        }
        windows = null;
        if (watchingPower) {
            watchingPower = false;
            context.unregisterReceiver(screenOff);
        }
        if (watchingPermission) {
            watchingPermission = false;
            context.getSystemService(AppOpsManager.class).stopWatchingMode(permissionChanged);
        }
    }
}
