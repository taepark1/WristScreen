package io.github.wristscreen.phone;

import android.app.KeyguardManager;
import android.graphics.Color;
import android.os.Bundle;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.widget.Toast;

import java.util.Set;

/** Focused gamepad receiver while the user carries the phone in a pocket. */
public final class AnkiPocketActivity extends PocketActivity {
    private ProximityScreen proximity;
    private PhoneStudyController controller;

    @Override protected boolean sessionActive() { return AnkiStudyService.active; }
    @Override protected Set<Runnable> sessionListeners() { return AnkiStudyService.statusListeners; }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (isFinishing()) return;
        findViewById(android.R.id.content).setBackgroundColor(Color.BLACK);
        proximity = new ProximityScreen(this);
        controller = new PhoneStudyController(this, null);
    }

    @Override protected void onResume() {
        super.onResume();
        if (controller == null || isFinishing()) return;
        if (getSystemService(KeyguardManager.class).isDeviceLocked()) {
            finish();
            return;
        }
        controller.resume();
        if (getIntent().getBooleanExtra("useProximity", true) && !proximity.enable()) {
            Toast.makeText(this, "이 휴대폰에서는 근접 센서로 화면을 끌 수 없어 어두운 검은 화면을 사용합니다.",
                    Toast.LENGTH_LONG).show();
        }
    }

    @Override protected void onPause() {
        if (controller != null) controller.pause();
        if (proximity != null) proximity.disable();
        super.onPause();
    }

    @Override public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (!hasFocus && controller != null) controller.reset();
    }

    @Override public boolean dispatchKeyEvent(KeyEvent event) {
        if (controller != null && controller.key(event)) return true;
        return super.dispatchKeyEvent(event);
    }

    @Override public boolean dispatchGenericMotionEvent(MotionEvent event) {
        if (controller != null && controller.motion(event)) return true;
        return super.dispatchGenericMotionEvent(event);
    }
}
