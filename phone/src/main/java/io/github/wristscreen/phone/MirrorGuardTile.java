package io.github.wristscreen.phone;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.PendingIntent;
import android.app.StatusBarManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.provider.Settings;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;
import android.widget.Toast;

/** A system-panel switch for an already running mirror session. */
public final class MirrorGuardTile extends TileService {
    private static final String MANUAL_ADD = "빠른 설정을 펼친 뒤 편집(연필)에서 ‘공유 터치 잠금’을 찾아 추가하세요.";
    private static boolean addPending;
    private final Runnable refresh = this::refreshTile;

    /** Called by the setup Activity only in response to the user's add-tile button. */
    static void offerAdd(Activity activity) {
        if (Build.VERSION.SDK_INT < 33) {
            new AlertDialog.Builder(activity).setTitle("빠른 설정에 타일 추가")
                    .setMessage(MANUAL_ADD).setPositiveButton("확인", null).show();
            return;
        }
        Context app = activity.getApplicationContext();
        if (addPending) {
            Toast.makeText(app, "열려 있는 타일 추가 창에서 선택하세요.", Toast.LENGTH_SHORT).show();
            return;
        }
        addPending = true;
        try {
            activity.getSystemService(StatusBarManager.class).requestAddTileService(
                    new ComponentName(activity, MirrorGuardTile.class), activity.getText(R.string.mirror_guard_tile),
                    Icon.createWithResource(activity, R.drawable.ic_mirror_guard_tile),
                    activity.getMainExecutor(), result -> {
                        addPending = false;
                        String message;
                        switch (result) {
                            case StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED:
                                message = "빠른 설정에 ‘공유 터치 잠금’을 추가했습니다.";
                                break;
                            case StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED:
                                message = "‘공유 터치 잠금’이 이미 빠른 설정에 있습니다.";
                                break;
                            case StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_NOT_ADDED:
                                message = "타일을 추가하지 않았습니다. 빠른 설정 편집에서 나중에 추가할 수 있어요.";
                                break;
                            default:
                                message = MANUAL_ADD;
                        }
                        Toast.makeText(app, message, Toast.LENGTH_LONG).show();
                    });
        } catch (RuntimeException unavailable) {
            addPending = false;
            Toast.makeText(app, MANUAL_ADD, Toast.LENGTH_LONG).show();
        }
    }

    @Override public void onStartListening() {
        super.onStartListening();
        CaptureService.statusListeners.add(refresh);
        refreshTile();
    }

    @Override public void onStopListening() {
        CaptureService.statusListeners.remove(refresh);
        super.onStopListening();
    }

    @Override public void onDestroy() {
        CaptureService.statusListeners.remove(refresh);
        super.onDestroy();
    }

    private void refreshTile() {
        Tile tile = getQsTile();
        if (tile == null) return;
        boolean ready = CaptureService.guardReady();
        boolean enabled = ready && CaptureService.guardEnabled();
        String detail;
        if (!ready) {
            detail = CaptureService.active ? "워치 연결 대기 중" : "휴대폰 화면 공유 중에 사용";
        } else if (!enabled && !Settings.canDrawOverlays(this)) {
            detail = "눌러서 표시 권한 설정";
        } else {
            detail = enabled ? "터치 잠금 켜짐" : "터치 잠금 꺼짐";
        }
        CharSequence label = getText(R.string.mirror_guard_tile);
        tile.setState(!ready ? Tile.STATE_UNAVAILABLE : enabled ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
        tile.setLabel(label);
        tile.setSubtitle(detail);
        tile.setContentDescription(label);
        tile.setStateDescription(detail);
        tile.updateTile();
    }

    @Override public void onClick() {
        super.onClick();
        long peer = CaptureService.guardGeneration();
        if (peer == 0) {
            refreshTile();
            return;
        }
        boolean enable = !CaptureService.guardEnabled();
        if (isLocked()) {
            unlockAndRun(() -> setGuard(peer, enable));
        } else {
            setGuard(peer, enable);
        }
    }

    private void setGuard(long peer, boolean enable) {
        if (CaptureService.guardGeneration() != peer || CaptureService.guardEnabled() == enable) {
            refreshTile();
            return;
        }
        if (enable && !Settings.canDrawOverlays(this)) {
            openShortcut(enable);
            return;
        }
        try {
            // No Activity switch: after the user closes the panel, Anki still owns key focus.
            // guardReady() limits this to the process already running a connected mirror FGS.
            startService(CaptureService.guardIntent(this, enable));
        } catch (IllegalStateException | SecurityException restricted) {
            // Some systems restrict a direct service call made while System UI has focus.
            if (CaptureService.guardGeneration() == peer) openShortcut(enable);
        }
    }

    private void openShortcut(boolean enable) {
        Intent setup = GuardShortcutActivity.launchIntent(this, enable);
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                PendingIntent open = PendingIntent.getActivity(this, enable ? 71 : 72, setup,
                        PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
                startActivityAndCollapse(open);
            } else {
                openLegacyShortcut(setup);
            }
        } catch (RuntimeException unavailable) {
            Toast.makeText(this, "손목 화면 앱에서 ‘공유 터치 잠금 설정’을 열어 주세요.",
                    Toast.LENGTH_LONG).show();
            refreshTile();
        }
    }

    // API 30–33 provide only the Intent overload.
    @SuppressLint("StartActivityAndCollapseDeprecated")
    private void openLegacyShortcut(Intent setup) {
        startActivityAndCollapse(setup);
    }
}
