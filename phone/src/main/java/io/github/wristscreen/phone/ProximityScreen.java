package io.github.wristscreen.phone;

import android.content.Context;
import android.os.PowerManager;
import android.util.Log;

/** User-enabled proximity blanking. Each owner releases its lock when leaving the active session. */
final class ProximityScreen {
    private final PowerManager power;
    private PowerManager.WakeLock proximity;

    ProximityScreen(Context context) {
        power = context.getSystemService(PowerManager.class);
    }

    boolean supported() {
        return power != null && power.isWakeLockLevelSupported(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK);
    }

    boolean enable() {
        if (isEnabled()) return true;
        try {
            if (!supported()) return false;
            proximity = power.newWakeLock(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK, "WristScreen:Pocket");
            proximity.setReferenceCounted(false);
            // The owner ends this opt-in mode on disable, disconnect, capture stop or exit.
            // Binder releases it if the app process dies.
            proximity.acquire();
            return isEnabled();
        } catch (RuntimeException unavailable) {
            Log.w("WristScreen", "Proximity screen blanking unavailable", unavailable);
            disable();
            return false;
        }
    }

    boolean isEnabled() {
        return proximity != null && proximity.isHeld();
    }

    void disable() {
        try {
            if (isEnabled()) proximity.release();
        } catch (RuntimeException failure) {
            Log.w("WristScreen", "Could not release proximity screen blanking", failure);
        } finally {
            proximity = null;
        }
    }
}
