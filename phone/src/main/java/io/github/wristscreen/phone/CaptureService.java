package io.github.wristscreen.phone;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

public final class CaptureService extends Service {
    // Activity lifecycle and publish() both run on this process's main thread.
    static final Set<Runnable> statusListeners = new LinkedHashSet<>();
    static final String STOP = "io.github.wristscreen.phone.STOP";
    static final String ENABLE_GUARD = "io.github.wristscreen.phone.ENABLE_GUARD";
    static final String DISABLE_GUARD = "io.github.wristscreen.phone.DISABLE_GUARD";
    private static final String GUARD_PEER = "guardPeer";
    private static final String TOGGLE_PROXIMITY = "io.github.wristscreen.phone.TOGGLE_PROXIMITY";
    private static final String CHANNEL = "sharing";
    private static final int NOTIFICATION_ID = 1;
    private static final String HISTORY = "screen_share_history";
    private static final long RECONNECT_TIMEOUT_MS = 120_000L;
    static String status = "공유할 워치를 선택하세요.";
    static boolean active;
    private static CaptureService running;
    private static long nextConnection = SystemClock.elapsedRealtimeNanos();

    private final Handler main = new Handler(Looper.getMainLooper());
    private ProximityScreen proximity;
    private MirrorTouchGuard guard;
    private long guardPeer;
    private FrameServer server;
    private ProjectionFrames frames;
    private MediaProjection projection;
    private boolean stopping;
    private Consumer<byte[]> currentPeer;
    private long reconnectUntil;
    private final Runnable reconnectExpired = () -> {
        if (!stopping && server != null && !server.isConnected()) {
            expireReconnect();
        }
    };

    static boolean guardReady() {
        CaptureService service = running;
        return active && service != null && !service.stopping && service.guardPeer != 0
                && service.server != null && service.server.isConnected();
    }

    static boolean guardEnabled() {
        return running != null && running.guard != null && running.guard.isShowing();
    }

    static Intent guardIntent(Context context, boolean enable) {
        long peer = guardGeneration();
        return new Intent(context, CaptureService.class).setAction(enable ? ENABLE_GUARD : DISABLE_GUARD)
                .setData(Uri.parse("wristscreen://touch-guard/" + peer)).putExtra(GUARD_PEER, peer);
    }

    static long guardGeneration() {
        return guardReady() ? running.guardPeer : 0L;
    }

    // If Android terminated the process, no onDestroy callback was available to record a reason.
    static void restoreStatus(Context context) {
        if (active) return;
        SharedPreferences history = context.getSharedPreferences(HISTORY, MODE_PRIVATE);
        if (history.getBoolean("running", false)) {
            String reason = previousExit(context, history.getInt("pid", 0), history.getLong("since", 0));
            status = reason + " 워치를 선택하고 화면 공유를 다시 승인하세요.";
            history.edit().putBoolean("running", false).putString("result", status).apply();
        } else {
            status = history.getString("result", "공유할 워치를 선택하세요.");
        }
    }

    private static String previousExit(Context context, int pid, long since) {
        ActivityManager manager = context.getSystemService(ActivityManager.class);
        if (manager != null && pid > 0) {
            try {
                List<ApplicationExitInfo> exits =
                        manager.getHistoricalProcessExitReasons(context.getPackageName(), pid, 1);
                if (!exits.isEmpty() && exits.get(0).getTimestamp() >= since) {
                    switch (exits.get(0).getReason()) {
                        case ApplicationExitInfo.REASON_LOW_MEMORY:
                            return "휴대폰 메모리가 부족해 Android가 이전 공유를 종료했습니다.";
                        case ApplicationExitInfo.REASON_CRASH:
                        case ApplicationExitInfo.REASON_CRASH_NATIVE:
                        case ApplicationExitInfo.REASON_ANR:
                            return "이전 공유 중 앱 오류로 손목 화면이 종료됐습니다.";
                        default:
                            break;
                    }
                }
            } catch (RuntimeException unavailable) {
                Log.w("WristScreen", "Previous process exit information unavailable", unavailable);
            }
        }
        return "이전 공유가 진행되는 동안 손목 화면 앱이 종료됐습니다.";
    }

    @Override public void onCreate() {
        super.onCreate();
        proximity = new ProximityScreen(this);
        guard = new MirrorTouchGuard(this, this::disableGuard);
        running = this;
        NotificationChannel channel = new NotificationChannel(CHANNEL,
                "화면 공유", NotificationManager.IMPORTANCE_LOW);
        getSystemService(NotificationManager.class).createNotificationChannel(channel);
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || STOP.equals(intent.getAction())) {
            finish("화면 공유를 중지했습니다.");
            return START_NOT_STICKY;
        }
        if (TOGGLE_PROXIMITY.equals(intent.getAction())) {
            if (active && !stopping && currentPeer != null && server != null && server.isConnected()) {
                if (proximity.isEnabled()) {
                    proximity.disable();
                    announce("주머니 센서를 껐습니다. 워치 화면 공유는 계속합니다.");
                } else if (proximity.enable()) {
                    announce("주머니 센서를 켰습니다. 휴대폰의 근접 센서를 가리면 화면이 꺼집니다.");
                } else {
                    announce("이 휴대폰에서 주머니 센서를 켤 수 없습니다. 워치 화면 공유는 계속합니다.");
                }
            } else if (!active && !stopping) {
                stopping = true;
                stopSelf(startId);
            }
            return START_NOT_STICKY;
        }
        if (ENABLE_GUARD.equals(intent.getAction()) || DISABLE_GUARD.equals(intent.getAction())) {
            if (DISABLE_GUARD.equals(intent.getAction())) {
                disableGuard();
            } else if (guardReady() && intent.getLongExtra(GUARD_PEER, 0) == guardPeer
                    && !guard.isShowing()) {
                if (guard.show()) {
                    announce("터치 잠금 중 · 해제하려면 휴대폰 화면을 2초간 누르세요.");
                } else {
                    announce("터치 잠금을 켜지 못했습니다. 휴대폰 잠금을 풀고 다른 앱 위에 표시 권한을 확인하세요.");
                }
            }
            if (!active && !stopping) {
                stopping = true;
                stopSelf(startId);
            }
            return START_NOT_STICKY;
        }
        if (active || stopping) return START_NOT_STICKY;
        String phase = "화면 공유 서비스 시작";
        try {
            Intent consent = intent.getParcelableExtra("consent");
            String address = intent.getStringExtra("address");
            String message = "워치에서 ‘손목 화면’을 열고 이 휴대폰을 선택하세요.";
            startForeground(NOTIFICATION_ID, notification(message),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
            if (AnkiStudyService.active) {
                finish("Anki 복습을 종료한 뒤 화면 공유를 시작하세요.");
                return START_NOT_STICKY;
            }
            if (consent == null || !BluetoothAdapter.checkBluetoothAddress(address)) {
                finish("화면 공유를 다시 시작해 주세요.");
                return START_NOT_STICKY;
            }
            phase = "워치 페어링 확인";
            BluetoothAdapter adapter = getSystemService(BluetoothManager.class).getAdapter();
            if (adapter == null || !adapter.isEnabled()
                    || adapter.getRemoteDevice(address).getBondState() != BluetoothDevice.BOND_BONDED) {
                finish("워치 페어링과 블루투스 연결을 확인하세요.");
                return START_NOT_STICKY;
            }
            phase = "휴대폰 화면 캡처 승인";
            MediaProjectionManager manager = getSystemService(MediaProjectionManager.class);
            projection = manager.getMediaProjection(Activity.RESULT_OK, consent);
            if (projection == null) {
                finish("화면 공유 승인이 만료되었습니다. 다시 시작하세요.");
                return START_NOT_STICKY;
            }
            phase = "블루투스 화면 공유 준비";
            server = new FrameServer(adapter, address, new FrameServer.Listener() {
                @Override public void onConnected(String name, Consumer<byte[]> sink) {
                    main.post(() -> connected(name, sink));
                }
                @Override public void onDisconnected() {
                    main.post(CaptureService.this::disconnected);
                }
                @Override public void onClosed(String reason) {
                    main.post(() -> finish(reason));
                }
            });
            frames = new ProjectionFrames(this, projection, reason -> main.post(() -> finish(reason)));
            publish(message, true);
            server.start();
        } catch (SecurityException denied) {
            Log.w("WristScreen", "Permission to connect or share was revoked", denied);
            finish(phase + " 단계에서 권한이 거부됐습니다. 근처 기기 권한과 화면 공유 승인을 확인하세요.");
        } catch (RuntimeException error) {
            Log.w("WristScreen", "Could not start screen sharing", error);
            finish(phase + " 실패 (" + error.getClass().getSimpleName() + "). 공유를 다시 시작하세요.");
        }
        return START_NOT_STICKY;
    }

    private void connected(String name, Consumer<byte[]> sink) {
        if (stopping) return;
        // The Handler timer does not run during deep sleep. Expire late connections before
        // restarting capture even when the phone has only just woken.
        if (reconnectUntil != 0 && SystemClock.elapsedRealtime() >= reconnectUntil) {
            expireReconnect();
            return;
        }
        main.removeCallbacks(reconnectExpired);
        reconnectUntil = 0;
        guard.hide();
        guardPeer = ++nextConnection;
        currentPeer = sink;
        AtomicBoolean firstFrame = new AtomicBoolean(true);
        try {
            announce(name + " 연결됨 · 첫 화면을 준비하고 있습니다. 공유할 앱을 열어 주세요.");
            frames.start(frame -> {
                sink.accept(frame);
                if (firstFrame.getAndSet(false)) {
                    main.post(() -> {
                        if (!stopping && currentPeer == sink && !guard.isShowing()) {
                            announce(name + "에 화면을 전송하고 있습니다.");
                        }
                    });
                }
            });
        } catch (RuntimeException failure) {
            Log.w("WristScreen", "Could not start sending to connected watch", failure);
            finish("워치 연결 후 화면 캡처를 시작할 수 없습니다 (" +
                    failure.getClass().getSimpleName() + "). 공유를 다시 시작하세요.");
        }
    }

    private void disconnected() {
        if (stopping || currentPeer == null) return;
        guardPeer = 0;
        guard.hide();
        proximity.disable();
        currentPeer = null;
        reconnectUntil = SystemClock.elapsedRealtime() + RECONNECT_TIMEOUT_MS;
        try {
            frames.pause();
            announce("워치 연결이 끊겼습니다. 2분 동안 재연결을 기다립니다. 워치에서 손목 화면을 열어 주세요.");
            main.removeCallbacks(reconnectExpired);
            main.postDelayed(reconnectExpired, RECONNECT_TIMEOUT_MS);
        } catch (RuntimeException failure) {
            Log.w("WristScreen", "Could not pause disconnected capture", failure);
            finish("화면 공유를 일시 중지할 수 없어 종료했습니다. 워치를 연결한 뒤 다시 시작하세요.");
        }
    }

    private void expireReconnect() {
        finish("2분 동안 워치가 다시 연결되지 않아 공유를 마쳤습니다. 다시 시작하려면 워치를 선택하세요.");
    }

    private void disableGuard() {
        if (!guard.isShowing()) return;
        guard.hide();
        if (active && !stopping) announce("휴대폰 터치 잠금을 해제했습니다. 화면 공유는 계속합니다.");
    }

    private void announce(String message) {
        publish(message, true);
        try {
            getSystemService(NotificationManager.class).notify(NOTIFICATION_ID, notification(message));
        } catch (RuntimeException failure) {
            Log.w("WristScreen", "Could not update the sharing notification", failure);
        }
    }

    private Notification notification(String text) {
        PendingIntent open = PendingIntent.getActivity(this, 1,
                new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        PendingIntent end = PendingIntent.getService(this, 2,
                new Intent(this, CaptureService.class).setAction(STOP),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification.Builder builder = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_menu_view)
                .setContentTitle("손목 화면")
                .setContentText(text)
                .setContentIntent(open)
                .setOngoing(true)
                .setShowWhen(false)
                .setOnlyAlertOnce(true)
                .addAction(new Notification.Action.Builder(null, "공유 중지", end).build());
        if (currentPeer != null && proximity.supported()) {
            PendingIntent toggle = PendingIntent.getService(this, 4,
                    new Intent(this, CaptureService.class).setAction(TOGGLE_PROXIMITY),
                    PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            String label = proximity.isEnabled() ? "주머니 센서 끄기" : "주머니 센서 켜기";
            builder.addAction(new Notification.Action.Builder(null, label, toggle).build());
        }
        if (guardReady()) {
            boolean enable = !guard.isShowing();
            int flags = PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT;
            PendingIntent change = enable && !Settings.canDrawOverlays(this)
                    ? PendingIntent.getActivity(this, 5, GuardShortcutActivity.launchIntent(this, true), flags)
                    : PendingIntent.getService(this, enable ? 6 : 7, guardIntent(this, enable), flags);
            String label = enable ? "어둡게·터치 잠금" : "터치 잠금 해제";
            builder.addAction(new Notification.Action.Builder(null, label, change).build());
        }
        return builder.build();
    }

    private void publish(String message, boolean running) {
        SharedPreferences history = getSharedPreferences(HISTORY, MODE_PRIVATE);
        if (running && !active) {
            history.edit().putBoolean("running", true).putInt("pid", Process.myPid())
                    .putLong("since", System.currentTimeMillis()).apply();
        } else if (!running) {
            history.edit().putBoolean("running", false).putString("result", message).apply();
        }
        status = message;
        active = running;
        for (Runnable listener : statusListeners) listener.run();
    }

    private void finish(String message) {
        if (stopping) return;
        stopping = true;
        release();
        publish(message, false);
        stopSelf();
    }

    private void release() {
        guardPeer = 0;
        guard.hide();
        proximity.disable();
        main.removeCallbacks(reconnectExpired);
        currentPeer = null;
        if (server != null) {
            server.close();
            server = null;
        }
        try {
            if (frames != null) frames.close();
            else if (projection != null) projection.stop();
        } catch (RuntimeException failure) {
            Log.w("WristScreen", "Screen capture was already stopped", failure);
        } finally {
            frames = null;
            projection = null;
            stopForeground(STOP_FOREGROUND_REMOVE);
        }
    }

    @Override public void onDestroy() {
        if (!stopping) {
            stopping = true;
            release();
            publish("휴대폰의 화면 공유 서비스가 종료됐습니다. 다시 시작하려면 워치를 선택하세요.", false);
        }
        main.removeCallbacksAndMessages(null);
        if (running == this) running = null;
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
