package io.github.wristscreen.phone;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.widget.Toast;

/** Short-lived entry for a user-initiated shortcut or first-time overlay permission request. */
public final class GuardShortcutActivity extends Activity {
    private static final int OVERLAY_SETTINGS = 53;
    private static final String REQUEST_ENABLE = "enable";
    private static final String REQUEST_PEER = "peer";

    static Intent launchIntent(Context context, boolean enable) {
        long peer = CaptureService.guardGeneration();
        return new Intent(context, GuardShortcutActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION)
                .setData(Uri.parse("wristscreen://touch-guard/" + peer))
                .putExtra(REQUEST_ENABLE, enable).putExtra(REQUEST_PEER, peer);
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (state != null) return; // The settings activity will deliver its result after recreation.
        boolean enable = getIntent().getBooleanExtra(REQUEST_ENABLE, true);
        if (enable && !sameConnection()) {
            finish();
            return;
        }
        if (!enable || Settings.canDrawOverlays(this)) {
            if (CaptureService.active) startService(CaptureService.guardIntent(this, enable));
            finish();
            return;
        }
        try {
            startActivityForResult(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:" + getPackageName())), OVERLAY_SETTINGS);
        } catch (ActivityNotFoundException unavailable) {
            Toast.makeText(this, "휴대폰 설정에서 손목 화면의 ‘다른 앱 위에 표시’를 허용하세요.",
                    Toast.LENGTH_LONG).show();
            finish();
        }
    }

    private boolean sameConnection() {
        long requested = getIntent().getLongExtra(REQUEST_PEER, 0);
        return requested != 0 && requested == CaptureService.guardGeneration();
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request != OVERLAY_SETTINGS) return;
        if (sameConnection() && Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "AnkiDroid로 돌아가 빠른 설정의 ‘공유 터치 잠금’이나 공유 알림의 잠금 버튼을 누르세요.",
                    Toast.LENGTH_LONG).show();
        }
        // Returning from Settings is not an instruction to cover the currently visible app.
        finish();
    }
}
