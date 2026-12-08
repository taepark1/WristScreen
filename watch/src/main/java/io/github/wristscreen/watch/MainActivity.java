package io.github.wristscreen.watch;

import android.Manifest;
import android.app.Activity;
import android.app.Dialog;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothClass;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothSocket;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

import io.github.wristscreen.shared.Wire;
import io.github.wristscreen.shared.StudyKeys;
import io.github.wristscreen.shared.ControllerBindings;
import io.github.wristscreen.shared.ControllerInput;
import io.github.wristscreen.controls.KeyMappingActivity;

public final class MainActivity extends Activity {
    private static final int REQUEST_NEARBY = 101;
    private static final long RECONNECT_WINDOW_MS = 120_000;
    private static final long CONNECT_TIMEOUT_MS = 22_000;
    private static final long FIRST_PICTURE_TIMEOUT_MS = 25_000;
    // A closed socket may take a moment to unwind on Wear OS. Serialize attempts even across
    // Activity recreation so two workers never open RFCOMM sockets to the same phone at once.
    private static final Executor RECEIVER = Executors.newSingleThreadExecutor(
            task -> new Thread(task, "WristScreen receiver"));
    private static final Executor RESPONSES = Executors.newSingleThreadExecutor(
            task -> new Thread(task, "WristScreen study input"));
    private final Handler main = new Handler(Looper.getMainLooper());
    private BluetoothAdapter adapter;
    private final Runnable retry = this::trySelected;
    private BluetoothDevice selectedDevice;
    private String selectedName;
    private long retryUntil;
    private long nextDelay = 1000;
    private boolean foreground;
    private Session current;
    private PhoneScreen screen;
    private PhoneScreen pausedScreen;
    private StudyTextScreen textScreen;
    private Received latestWhilePinned;
    private Wire.StudyTag pictureTag = Wire.PLAIN;
    private long drawnToken, usedToken;
    private ControllerBindings bindings;
    private ControllerInput remote;
    private boolean watchScreenOn = true;
    private boolean resumeAfterPin;
    private boolean resumed;
    private boolean permissionDenied;
    private SharedPreferences controls;
    private boolean choosingInput;
    private String inputMode;
    private Dialog fonts;
    private View gamepadSelection;
    private ReviewBrowser review;
    private int sequence;
    private int requestedPage;
    private int requestedOffset;
    private final Runnable reviewTimeout = () -> {
        if (review != null && requestedPage != 0) {
            requestedPage = 0;
            review.unavailable();
        }
    };

    private static final String BOTH = "both";
    private static final String TOUCH = "touch";
    private static final String BUTTONS = "buttons";
    private final BroadcastReceiver watchPower = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            watchScreenOn = Intent.ACTION_SCREEN_ON.equals(intent.getAction());
            if (!watchScreenOn) {
                hideStudy();
                clearHiddenPin();
            } else {
                resumeFromHiddenPin();
                invalidateReading();
            }
        }
    };

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        controls = getSharedPreferences("watch_controls", MODE_PRIVATE);
        inputMode = controls.getString("input_mode", BOTH);
        choosingInput = !controls.contains("input_mode") || state != null && state.getBoolean("choosingInput");
        bindings = new ControllerBindings(this);
        remote = new ControllerInput(this::studyKey);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
        if (Build.VERSION.SDK_INT >= 33) setRecentsScreenshotEnabled(false);
        BluetoothManager manager = getSystemService(BluetoothManager.class);
        adapter = manager == null ? null : manager.getAdapter();
        if (state != null && adapter != null) {
            String address = state.getString("device");
            long until = state.getLong("retryUntil");
            long remaining = until - SystemClock.elapsedRealtime();
            if (BluetoothAdapter.checkBluetoothAddress(address)
                    && remaining > 0 && remaining <= RECONNECT_WINDOW_MS) {
                selectedDevice = adapter.getRemoteDevice(address);
                selectedName = state.getString("name", "휴대폰");
                retryUntil = until;
            }
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        foreground = true;
        watchScreenOn = getSystemService(PowerManager.class).isInteractive();
        IntentFilter power = new IntentFilter(Intent.ACTION_SCREEN_OFF);
        power.addAction(Intent.ACTION_SCREEN_ON);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(watchPower, power, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(watchPower, power);
        if (choosingInput) showInputModes();
        else if (selectedDevice == null) showDevices(false);
        else if (!resumeAfterPin) trySelected();
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        resumeFromHiddenPin();
        invalidateReading();
    }

    @Override
    protected void onPause() {
        resumed = false;
        hideStudy();
        clearHiddenPin();
        super.onPause();
    }

    @Override
    protected void onStop() {
        foreground = false;
        unregisterReceiver(watchPower);
        if (selectedDevice != null) beginRecoveryWindow();
        endSession();
        super.onStop();
    }

    @Override
    protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putBoolean("choosingInput", choosingInput);
        if (selectedDevice != null) {
            state.putString("device", selectedDevice.getAddress());
            state.putString("name", selectedName);
            state.putLong("retryUntil", retryUntil != 0 ? retryUntil :
                    SystemClock.elapsedRealtime() + RECONNECT_WINDOW_MS);
        }
    }

    private void invalidateReading() {
        if (textScreen != null) textScreen.invalidate();
        if (screen != null) screen.invalidate();
    }

    private boolean hasPermission() {
        return Build.VERSION.SDK_INT < 31
                || checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED;
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(code, permissions, results);
        if (code == REQUEST_NEARBY) {
            permissionDenied = !hasPermission();
            showDevices(false);
        }
    }

    private String modeLabel(String mode) {
        if (TOUCH.equals(mode)) return "터치만";
        if (BUTTONS.equals(mode)) return "버튼만";
        return "터치 + 버튼";
    }

    private void showInputModes() {
        choosingInput = true;
        String selection = controls.contains("input_mode") ? "현재 " + modeLabel(inputMode) : "기본값은 터치 + 버튼입니다";
        LinearLayout box = menu("워치 조작 방식", selection + ". 터치를 켜면 탭으로 정답이나 평가를 열고 길게 눌러 메뉴를 열어요. 버튼만 모드에서는 뒤로 가기로 복습 도구를 열어요.");
        for (String mode : new String[]{BOTH, TOUCH, BUTTONS}) {
            action(box, modeLabel(mode), () -> {
                inputMode = mode;
                controls.edit().putString("input_mode", mode).apply();
                choosingInput = false;
                if (selectedDevice != null) trySelected();
                else showDevices(false);
            });
        }
        action(box, "글자 크기", this::showFonts);
    }

    private void showFonts() {
        if (fonts != null) return;
        hideStudy();
        final Dialog picker = new Dialog(this, android.R.style.Theme_Material_NoActionBar_Fullscreen);
        fonts = picker;
        FrameLayout outer = new FrameLayout(this);
        outer.setBackgroundColor(Color.BLACK);
        ScrollView scroll = new ScrollView(this);
        int side = Math.min(getResources().getDisplayMetrics().widthPixels, getResources().getDisplayMetrics().heightPixels);
        int span = getResources().getConfiguration().isScreenRound() ? Math.round(side * .70f) : side - dp(16);
        outer.addView(scroll, new FrameLayout.LayoutParams(span, span, Gravity.CENTER));
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(box);
        label(box, "글자 크기", 18, Color.WHITE);
        label(box, "현재 " + Math.round(CardFont.read(this)) + "sp · 카드에서 두 손가락으로 조절할 수 있어요.", 13, Color.WHITE);
        for (int size : new int[]{CardFont.SMALL, CardFont.NORMAL, CardFont.LARGE}) {
            String name = size == CardFont.SMALL ? "작게" : size == CardFont.NORMAL ? "보통" : "크게";
            action(box, name, () -> { CardFont.save(this, size); picker.dismiss(); });
        }
        action(box, "닫기", picker::dismiss);
        picker.setContentView(outer);
        picker.setOnDismissListener(dialog -> {
            if (fonts != picker) return;
            fonts = null;
            if (textScreen != null) textScreen.refreshFont();
            invalidateReading();
        });
        picker.show();
    }

    private void inputSettings(LinearLayout box) {
        action(box, "워치 조작 방식", this::showInputModes);
        action(box, "글자 크기", this::showFonts);
    }

    private void showDevices(boolean showAll) {
        if (adapter == null) {
            inputSettings(menu("블루투스 사용 불가", "블루투스가 있는 워치에서 열어 주세요."));
            return;
        }
        if (!hasPermission()) {
            LinearLayout box = menu("휴대폰 연결", "페어링된 휴대폰을 찾으려면 근처 기기 권한이 필요해요.");
            if (permissionDenied && !shouldShowRequestPermissionRationale(Manifest.permission.BLUETOOTH_CONNECT)) {
                action(box, "권한 설정", () -> startActivity(new Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName()))));
            } else {
                action(box, "권한 허용", () -> requestPermissions(
                        new String[] {Manifest.permission.BLUETOOTH_CONNECT}, REQUEST_NEARBY));
            }
            inputSettings(box);
            return;
        }
        try {
            if (!adapter.isEnabled()) {
                LinearLayout box = menu("블루투스 꺼짐", "워치 설정에서 블루투스를 켜 주세요.");
                action(box, "다시 확인", () -> showDevices(false));
                inputSettings(box);
                return;
            }
            List<BluetoothDevice> devices = new ArrayList<>(adapter.getBondedDevices());
            List<BluetoothDevice> phones = new ArrayList<>();
            for (BluetoothDevice device : devices) {
                BluetoothClass category = device.getBluetoothClass();
                if (category != null && category.getMajorDeviceClass() == BluetoothClass.Device.Major.PHONE) {
                    phones.add(device);
                }
            }
            if (devices.isEmpty()) {
                LinearLayout box = menu("연결된 기기 없음", "Galaxy Wearable에서 휴대폰과 워치를 먼저 페어링하세요.");
                action(box, "다시 확인", () -> showDevices(false));
                inputSettings(box);
                return;
            }
            List<BluetoothDevice> visible = showAll || phones.isEmpty() ? devices : phones;
            visible.sort(Comparator.comparing(this::deviceName));
            LinearLayout box = menu("휴대폰 선택", "휴대폰에서 Anki 덱 복습이나 화면 공유를 시작한 뒤 기기를 선택하세요.");
            for (BluetoothDevice device : visible) {
                String name = deviceName(device);
                action(box, name, () -> connect(device, name));
            }
            if (visible.size() < devices.size()) {
                action(box, "모든 기기 보기", () -> showDevices(true));
            }
            inputSettings(box);
            action(box, "Zero 2 버튼 설정", () -> startActivity(new Intent(this, KeyMappingActivity.class)));
            label(box, "화면 공유에서는 두 손가락으로 확대·축소하고 끌어서 이동하세요. 두 번 탭하면 전체가 보여요. 길게 누르면 카드를 고정하거나 해제해요.", 12, 0xffc3c9d0);
        } catch (SecurityException e) {
            LinearLayout box = menu("기기 목록을 열 수 없어요", "워치 설정에서 근처 기기 권한을 확인하세요.");
            action(box, "다시 확인", () -> showDevices(false));
            inputSettings(box);
        }
    }

    private String deviceName(BluetoothDevice device) {
        try {
            String name = device.getName();
            if (name != null && !name.isEmpty()) return name;
        } catch (SecurityException ignored) {
            // The permission can be withdrawn after the bonded-device list was read.
        }
        return device.getAddress();
    }

    private void connect(BluetoothDevice device, String name) {
        forgetSelection();
        selectedDevice = device;
        selectedName = name;
        beginRecoveryWindow();
        trySelected();
    }

    private void beginRecoveryWindow() {
        if (retryUntil == 0) retryUntil = SystemClock.elapsedRealtime() + RECONNECT_WINDOW_MS;
    }

    private void trySelected() {
        if (!foreground || selectedDevice == null || current != null) return;
        if (!hasPermission() || adapter == null) {
            forgetSelection();
            showDevices(false);
            return;
        }
        long remaining = retryUntil - SystemClock.elapsedRealtime();
        if (remaining <= 0) {
            showTimeout();
            return;
        }
        try {
            if (!adapter.isEnabled()) {
                waitForRetry("블루투스 꺼짐", "워치의 블루투스를 켜면 다시 연결해요.");
                return;
            }
            if (selectedDevice.getBondState() != BluetoothDevice.BOND_BONDED) {
                forgetSelection();
                LinearLayout box = menu("페어링이 해제됐어요", "Galaxy Wearable에서 휴대폰과 워치를 다시 연결하세요.");
                action(box, "기기 선택", () -> showDevices(false));
                return;
            }
        } catch (SecurityException denied) {
            permissionFailure();
            return;
        }

        Session session = new Session(selectedDevice);
        current = session;
        connectionMenu("블루투스 연결 중", selectedName + "에 연결하고 있어요.");
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        main.postDelayed(session.connectDeadline, Math.min(CONNECT_TIMEOUT_MS, remaining));
        RECEIVER.execute(session);
    }

    private void connectionMenu(String title, String details) {
        LinearLayout box = menu(title, details);
        action(box, "취소", this::cancelConnection);
    }

    private void cancelConnection() {
        forgetSelection();
        showDevices(false);
    }

    private void forgetSelection() {
        endSession();
        selectedDevice = null;
        selectedName = null;
        pausedScreen = null;
        resumeAfterPin = false;
        retryUntil = 0;
        nextDelay = 1000;
    }

    private void endSession() {
        endTransport();
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (textScreen != null) {
            textScreen.clear();
            textScreen = null;
        }
        if (screen != null) {
            screen.setFrame(null);
            pausedScreen = screen;
            screen = null;
        }
        if (Build.VERSION.SDK_INT < 33) getWindow().clearFlags(WindowManager.LayoutParams.FLAG_SECURE);
    }

    private void endTransport() {
        closeReview();
        if (fonts != null) {
            Dialog old = fonts;
            fonts = null;
            old.dismiss();
        }
        hideStudy();
        pictureTag = Wire.PLAIN;
        usedToken = 0;
        main.removeCallbacks(retry);
        latestWhilePinned = null;
        Session previous = current;
        current = null;
        if (previous != null) {
            main.removeCallbacks(previous.connectDeadline);
            main.removeCallbacks(previous.firstFrameDeadline);
            main.removeCallbacks(previous.darkHint);
            previous.close();
        }
    }

    private void waitForRetry(String title, String details) {
        if (!foreground || selectedDevice == null) return;
        long remaining = retryUntil - SystemClock.elapsedRealtime();
        if (remaining <= 0) {
            showTimeout();
            return;
        }
        connectionMenu(title, details);
        long delay = Math.min(nextDelay, remaining);
        nextDelay = Math.min(8000, nextDelay * 2);
        main.removeCallbacks(retry);
        main.postDelayed(retry, delay);
    }

    private void showTimeout() {
        BluetoothDevice previous = selectedDevice;
        String name = selectedName;
        forgetSelection();
        LinearLayout box = menu("자동 연결 종료", "휴대폰에서 화면 공유를 시작한 뒤 다시 연결하세요.");
        action(box, "다시 연결", () -> connect(previous, name));
        action(box, "기기 선택", () -> showDevices(false));
    }

    private void permissionFailure() {
        if (isPinned()) {
            endTransport();
            beginRecoveryWindow();
            return;
        }
        forgetSelection();
        if (!hasPermission()) {
            showDevices(false);
            return;
        }
        LinearLayout box = menu("블루투스 접근 불가", "워치 설정에서 근처 기기 권한을 확인하세요.");
        action(box, "기기 선택", () -> showDevices(false));
    }

    private void disconnected(Session session, String reason) {
        if (current != session) return;
        if (isPinned()) {
            endTransport();
            beginRecoveryWindow();
            return;
        }
        endSession();
        if (!hasPermission()) {
            permissionFailure();
            return;
        }
        beginRecoveryWindow();
        waitForRetry("재연결 대기", reason);
    }

    private void connected(Session session) {
        if (current != session) return;
        main.removeCallbacks(session.connectDeadline);
        connectionMenu("블루투스 연결됨", "휴대폰의 첫 화면을 기다리고 있어요.");
        long remaining = retryUntil - SystemClock.elapsedRealtime();
        main.postDelayed(session.firstFrameDeadline, Math.max(0, Math.min(FIRST_PICTURE_TIMEOUT_MS, remaining)));
    }

    private static final class Received {
        final Bitmap image;
        final Wire.TextFrame text;
        final Wire.StudyTag tag;

        Received(Bitmap image, Wire.StudyTag tag) {
            this.image = image;
            this.text = null;
            this.tag = tag;
        }

        Received(Wire.TextFrame text) {
            this.image = null;
            this.text = text;
            this.tag = text.tag;
        }
    }

    private void display(Session session, Received frame) {
        if (session != current || frame == null) return;
        if (isPinned()) {
            latestWhilePinned = frame;
            return;
        }
        main.removeCallbacks(session.firstFrameDeadline);
        retryUntil = 0;
        nextDelay = 1000;
        if (frame.text != null) {
            if (textScreen == null) {
                if (screen != null) screen.setFrame(null);
                screen = null;
                textScreen = new StudyTextScreen(this, this::acknowledgeDrawnCard, v -> togglePin());
                textScreen.configureTools(this::showFonts, this::openReview);
                textScreen.configureTouch(!BUTTONS.equals(inputMode), this::studyAction);
                setContentView(textScreen);
            }
            setPictureTag(frame.tag);
            textScreen.show(frame.text);
        } else {
            if (screen == null) {
                closeReview();
                if (textScreen != null) textScreen.clear();
                textScreen = null;
                screen = pausedScreen != null ? pausedScreen : new PhoneScreen(this);
                pausedScreen = null;
                screen.setOnLongClickListener(view -> view == screen && togglePin());
                screen.onFrameDrawn = this::acknowledgeDrawnCard;
                setContentView(screen);
            }
            setPictureTag(frame.tag);
            screen.setFrame(frame.image);
        }
    }

    private void setPictureTag(Wire.StudyTag tag) {
        if (tag.token == pictureTag.token && tag.mask == pictureTag.mask) return;
        drawnToken = 0;
        if (tag.mask == 0) remote.reset();
        pictureTag = tag;
        if (screen != null) screen.setStudyMask(tag.mask);
    }

    private boolean studyVisible() {
        return review == null && fonts == null && resumed && foreground && watchScreenOn && current != null && !isPinned()
                && (screen != null || textScreen != null) && pictureTag.mask != 0;
    }

    // Called after the active text or image view draws, including the first draw after unpin/resume.
    private void acknowledgeDrawnCard() {
        if (review == null && fonts == null && textScreen != null && resumed && foreground && watchScreenOn && current != null && !isPinned()) {
            textScreen.showReceiptIfPending();
        }
        if (!studyVisible() || drawnToken == pictureTag.token) return;
        drawnToken = pictureTag.token;
        if (textScreen != null && !current.undoAdvertised && drawnToken != Wire.UNDO_CAPABILITY_TOKEN) {
            current.undoAdvertised = true;
            current.send(Wire.UNDO_CAPABILITY_TOKEN, Wire.ACK);
        }
        if (textScreen != null && current.undoAdvertised && !current.saveAdvertised
                && drawnToken != Wire.SAVE_CAPABILITY_TOKEN) {
            current.saveAdvertised = true;
            current.send(Wire.SAVE_CAPABILITY_TOKEN, Wire.ACK);
        }
        if (textScreen != null && current.saveAdvertised && !current.historyAdvertised
                && drawnToken != Wire.HISTORY_CAPABILITY_TOKEN) {
            current.historyAdvertised = true;
            current.send(Wire.HISTORY_CAPABILITY_TOKEN, Wire.ACK);
        }
        if (textScreen != null && current.historyAdvertised && !current.sessionAdvertised
                && drawnToken != Wire.SESSION_CAPABILITY_TOKEN) {
            current.sessionAdvertised = true;
            current.send(Wire.SESSION_CAPABILITY_TOKEN, Wire.ACK);
        }
        current.send(drawnToken, Wire.ACK);
        if (textScreen != null) textScreen.setActionsEnabled(usedToken != drawnToken);
    }

    private void hideStudy() {
        if (textScreen != null) textScreen.setActionsEnabled(false);
        if (drawnToken != 0 && current != null) current.send(drawnToken, Wire.HIDDEN);
        drawnToken = 0;
        if (remote != null) remote.reset();
    }

    private void studyKey(int keyCode) {
        if (!TOUCH.equals(inputMode)) studyAction(drawnToken, bindings.action(keyCode, pictureTag.mask));
    }

    private void studyAction(long expectedToken, int action) {
        if (!studyVisible() || expectedToken == 0 || expectedToken != drawnToken
                || drawnToken != pictureTag.token || usedToken == drawnToken) return;
        if (action == StudyKeys.PAGE_UP || action == StudyKeys.PAGE_DOWN) {
            if (textScreen != null) textScreen.page(action == StudyKeys.PAGE_UP ? -1 : 1);
        } else if ((action == Wire.SAVE || action == StudyKeys.UNDO || action == StudyKeys.REDO
                || action == StudyKeys.PAUSE || (action >= 0 && action <= 4))
                && (pictureTag.mask & (1 << action)) != 0) {
            usedToken = drawnToken;
            if (textScreen != null) {
                if (action == Wire.SAVE) textScreen.explicitSaveRequested();
                textScreen.setActionsEnabled(false);
            }
            current.send(drawnToken, action);
        }
    }

    private void openReview(int kind) {
        if (current == null || review != null || textScreen == null || !textScreen.supportsLists()
                || !foreground || !resumed || !watchScreenOn) return;
        hideStudy();
        review = new ReviewBrowser(this, kind, this::requestReview, this::closeReview);
        textScreen.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        addContentView(review, new ViewGroup.LayoutParams(-1, -1));
        requestReview(0);
    }

    private void requestReview(int offset) {
        if (review == null || current == null) return;
        if (sequence == Integer.MAX_VALUE) sequence = 0;
        requestedPage = ++sequence;
        requestedOffset = offset;
        review.loading(offset);
        main.removeCallbacks(reviewTimeout);
        main.postDelayed(reviewTimeout, 8000);
        current.requestPage(requestedPage, review.kind, offset);
    }

    private void receiveReview(Session source, Wire.ReviewPage page) {
        if (source != current || review == null || requestedPage != page.requestId
                || review.kind != page.kind || requestedOffset != page.offset) return;
        main.removeCallbacks(reviewTimeout);
        requestedPage = 0;
        review.show(page);
    }

    private void closeReview() {
        main.removeCallbacks(reviewTimeout);
        requestedPage = 0;
        if (review == null) return;
        if (review.getParent() instanceof ViewGroup) ((ViewGroup) review.getParent()).removeView(review);
        review = null;
        if (textScreen != null) {
            textScreen.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_AUTO);
            textScreen.invalidate();
        }
        if (remote != null) remote.reset();
    }

    private boolean handleStudyInput() {
        return studyVisible() || isPinned() && (textScreen != null || screen.studyMask != 0);
    }

    @Override public boolean dispatchKeyEvent(KeyEvent event) {
        boolean terminal = textScreen != null && textScreen.supportsLists() && pictureTag.mask == 0;
        if (review != null || textScreen != null && textScreen.toolsOpen() || terminal) {
            // A gamepad selects the exact native control held through the key-up. A changed
            // list or card must not receive a selection started on the previous screen.
            if (event.getKeyCode() == KeyEvent.KEYCODE_BUTTON_A && ControllerInput.acceptsKey(event)) {
                if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                    View selected = getCurrentFocus();
                    gamepadSelection = selected instanceof Button ? selected : terminal && review == null ? textScreen : null;
                } else if (event.getAction() == KeyEvent.ACTION_UP) {
                    View selected = gamepadSelection;
                    gamepadSelection = null;
                    if (!event.isCanceled() && selected != null && selected.isAttachedToWindow()) {
                        if (selected == textScreen && terminal && review == null) openReview(Wire.LIST_DIFFICULT);
                        else if (selected == getCurrentFocus()) selected.performClick();
                    }
                }
                return true;
            }
            return super.dispatchKeyEvent(event);
        }
        gamepadSelection = null;
        if (handleStudyInput()) {
            if (TOUCH.equals(inputMode) && ControllerInput.acceptsKey(event)) return true;
            if (remote.key(event)) return true;
        }
        return super.dispatchKeyEvent(event);
    }

    @Override public boolean dispatchGenericMotionEvent(MotionEvent event) {
        if (review == null && (textScreen == null || !textScreen.toolsOpen()) && handleStudyInput()) {
            if (TOUCH.equals(inputMode) && ControllerInput.acceptsMotion(event)) return true;
            if (remote.motion(event)) return true;
        }
        return super.dispatchGenericMotionEvent(event);
    }

    @Override
    public void onBackPressed() {
        if (review != null) { review.back(); return; }
        if (textScreen != null && textScreen.closeMenu()) return;
        if (BUTTONS.equals(inputMode) && textScreen != null && studyVisible()
                && textScreen.openButtonTools(this::cancelConnection)) return;
        if (choosingInput) {
            if (controls.contains("input_mode")) {
                choosingInput = false;
                showDevices(false);
            } else {
                super.onBackPressed();
            }
            return;
        }
        if (isPinned()) togglePin();
        else if (selectedDevice == null) super.onBackPressed();
        else cancelConnection();
    }

    private boolean isPinned() {
        return textScreen != null ? textScreen.isPinned() : screen != null && screen.pinned;
    }

    private boolean togglePin() {
        if (!foreground || !resumed || (textScreen == null && (screen == null || screen.frame == null))) return false;
        boolean pin = !isPinned();
        if (pin) hideStudy();
        if (textScreen != null) textScreen.setPinned(pin);
        else screen.setPinned(pin);
        if (Build.VERSION.SDK_INT < 33) {
            if (pin) getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
            else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_SECURE);
        }
        if (!pin) {
            if (current == null) {
                endSession();
                trySelected();
            } else if (latestWhilePinned != null) {
                Received latest = latestWhilePinned;
                latestWhilePinned = null;
                display(current, latest);
            }
        }
        return true;
    }

    private void clearHiddenPin() {
        if (!isPinned()) return;
        resumeAfterPin = true;
        beginRecoveryWindow();
        endSession();
        connectionMenu("카드 고정 해제됨", "워치를 다시 열면 휴대폰 화면에 연결해요.");
    }

    private void resumeFromHiddenPin() {
        if (!resumeAfterPin || !foreground || !resumed
                || !getSystemService(PowerManager.class).isInteractive()) return;
        resumeAfterPin = false;
        trySelected();
    }

    private interface SocketWrite {
        void send(java.io.OutputStream output) throws IOException;
    }

    private final class Session implements Runnable {
        final BluetoothDevice device;
        final Runnable connectDeadline = () -> disconnected(this, "휴대폰의 블루투스 응답을 기다리다 시간이 지났어요. 다시 연결할게요.");
        final Runnable firstFrameDeadline = () -> disconnected(this, "연결됐지만 화면을 받지 못했어요. 휴대폰의 화면 공유 상태를 확인하세요.");
        final Runnable darkHint = () -> {
            if (current == this && screen != null && !screen.pinned) {
                Toast.makeText(MainActivity.this, "화면은 수신 중이에요. 검게 보이면 휴대폰 잠금을 풀고 다른 앱을 열어 보세요.",
                        Toast.LENGTH_LONG).show();
            }
        };
        private BluetoothSocket socket;
        private boolean closed;
        private Received pending;
        private final ArrayDeque<Wire.StudyScroll> scrollQueue = new ArrayDeque<>();
        private boolean scheduled;
        private boolean undoAdvertised; // Main thread, one of each capability marker per socket.
        private boolean saveAdvertised;
        private boolean historyAdvertised;
        private boolean sessionAdvertised;
        private int pageId, pageKind, pageOffset;

        Session(BluetoothDevice device) {
            this.device = device;
        }

        @Override
        public void run() {
            synchronized (this) {
                if (closed) return;
            }
            try (BluetoothSocket connection = device.createRfcommSocketToServiceRecord(Wire.UUID)) {
                synchronized (this) {
                    if (closed) return;
                    socket = connection;
                }
                connection.connect();
                main.post(() -> connected(this));
                InputStream input = connection.getInputStream();
                boolean checkInitialBlack = true;
                boolean blackHintQueued = false;
                while (true) {
                    byte[] jpeg = Wire.readFrame(input);
                    Wire.ReviewPage page = Wire.readReviewPage(jpeg);
                    if (page != null) {
                        synchronized (this) {
                            if (closed || pageId != page.requestId || pageKind != page.kind || pageOffset != page.offset) continue;
                            pageId = 0;
                        }
                        main.post(() -> receiveReview(this, page));
                        continue;
                    }
                    Wire.TextFrame text = Wire.readTextFrame(jpeg);
                    if (text != null) {
                        checkInitialBlack = false;
                        main.removeCallbacks(darkHint);
                        offer(new Received(text));
                        continue;
                    }
                    Wire.StudyScroll scroll = Wire.readStudyScroll(jpeg);
                    if (scroll != null) {
                        offerScroll(scroll);
                        continue;
                    }
                    BitmapFactory.Options bounds = new BitmapFactory.Options();
                    bounds.inJustDecodeBounds = true;
                    BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, bounds);
                    if (bounds.outWidth <= 0 || bounds.outHeight <= 0 ||
                            (long) bounds.outWidth * bounds.outHeight > 4_000_000) {
                        throw new IOException("Invalid frame dimensions");
                    }
                    Bitmap frame = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length);
                    if (frame == null) throw new IOException("Invalid picture");
                    offer(new Received(frame, Wire.studyTag(jpeg)));
                    if (checkInitialBlack) {
                        checkInitialBlack = isBlankPicture(frame);
                        if (!checkInitialBlack) main.removeCallbacks(darkHint);
                        else if (!blackHintQueued) {
                            blackHintQueued = true;
                            main.postDelayed(darkHint, 3000);
                        }
                    }
                }
            } catch (SecurityException denied) {
                main.post(() -> { if (current == this) permissionFailure(); });
            } catch (IOException e) {
                main.post(() -> disconnected(this, "휴대폰의 화면 공유가 켜져 있으면 자동으로 다시 연결해요."));
            }
        }

        // A slow display keeps only the newest frame. The Bluetooth thread never queues full screens.
        private synchronized void offer(Received frame) {
            if (closed) return;
            pending = frame;
            if (!scheduled) {
                scheduled = true;
                main.post(this::deliver);
            }
        }

        private void deliver() {
            Received frame;
            synchronized (this) {
                frame = pending;
                pending = null;
                scheduled = false;
            }
            display(this, frame);
        }

        private synchronized void offerScroll(Wire.StudyScroll command) {
            if (closed) return;
            if (scrollQueue.isEmpty()) main.post(this::deliverScroll);
            // Preserve direction order near either end of a long card. Bound stale input during
            // UI stalls, retaining the newest ordinary button presses.
            if (scrollQueue.size() == 32) scrollQueue.removeFirst();
            scrollQueue.addLast(command);
        }

        private void deliverScroll() {
            List<Wire.StudyScroll> commands;
            synchronized (this) {
                commands = new ArrayList<>(scrollQueue);
                scrollQueue.clear();
            }
            if (current != this || !studyVisible() || textScreen == null || usedToken == drawnToken) return;
            for (Wire.StudyScroll command : commands) {
                if (drawnToken == command.tag.token && pictureTag.mask == command.tag.mask) {
                    textScreen.page(command.direction);
                }
            }
        }

        void send(long token, int action) {
            write(out -> Wire.writeStudyInput(out, token, action));
        }

        synchronized void requestPage(int id, int kind, int offset) {
            pageId = id;
            pageKind = kind;
            pageOffset = offset;
            write(out -> Wire.writeReviewRequest(out, id, kind, offset));
        }

        private void write(SocketWrite message) {
            RESPONSES.execute(() -> {
                BluetoothSocket peer;
                synchronized (this) {
                    if (closed || socket == null) return;
                    peer = socket;
                }
                try {
                    message.send(peer.getOutputStream());
                } catch (IOException | SecurityException lost) {
                    main.post(() -> disconnected(this, "리모컨 입력을 보내지 못했어요. 다시 연결할게요."));
                }
            });
        }

        synchronized void close() {
            closed = true;
            pending = null;
            scrollQueue.clear();
            if (socket != null) {
                try {
                    socket.close();
                } catch (IOException ignored) {
                    // The peer may already have disconnected.
                }
            }
        }
    }

    // Only used at startup. Confirm every pixel, so a dark-mode card with a small glyph
    // doesn't trigger the black-picture hint. The tile bounds scratch memory even for wide frames.
    private static boolean isBlankPicture(Bitmap image) {
        int w = image.getWidth(), h = image.getHeight();
        if ((image.getPixel(w / 2, h / 2) & 0x00fcfcfc) != 0) return false;
        int tileWidth = Math.min(512, w);
        int tileHeight = Math.min(16, h);
        int[] pixels = new int[tileWidth * tileHeight];
        for (int x = 0; x < w; x += tileWidth) {
            int columns = Math.min(tileWidth, w - x);
            for (int y = 0; y < h; y += tileHeight) {
                int rows = Math.min(tileHeight, h - y);
                image.getPixels(pixels, 0, columns, x, y, columns, rows);
                for (int i = 0; i < columns * rows; i++) {
                    if ((pixels[i] & 0x00fcfcfc) != 0) return false;
                }
            }
        }
        return true;
    }

    private static final class PhoneScreen extends View {
        private Runnable onFrameDrawn;
        private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
        private final RectF destination = new RectF();
        private final Viewport viewport = new Viewport();
        private final GestureDetector gestures;
        private final Paint badge = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float density;
        private boolean pinned;
        private int studyMask;
        private boolean longPressHandled;
        private boolean multiTouch;
        private float lastX, lastY, lastSpan;
        private Bitmap frame;

        PhoneScreen(Context context) {
            super(context);
            density = getResources().getDisplayMetrics().density;
            badge.setTextSize(12 * density);
            badge.setTextAlign(Paint.Align.CENTER);
            setBackgroundColor(Color.BLACK);
            setClickable(true);
            setFocusable(true);
            setContentDescription("휴대폰 화면. 두 손가락으로 확대하거나 축소할 수 있어요.");
            updateScaleDescription();
            gestures = new GestureDetector(context, new GestureDetector.SimpleOnGestureListener() {
                private final int slop = ViewConfiguration.get(context).getScaledTouchSlop();
                private float tapX, tapY;
                private boolean tap;

                @Override
                public boolean onDown(MotionEvent event) {
                    return true;
                }

                @Override
                public void onLongPress(MotionEvent event) {
                    longPressHandled = performLongClick();
                }

                @Override
                public boolean onDoubleTap(MotionEvent event) {
                    return true;
                }

                @Override
                public boolean onDoubleTapEvent(MotionEvent event) {
                    switch (event.getActionMasked()) {
                        case MotionEvent.ACTION_DOWN:
                            tapX = event.getX();
                            tapY = event.getY();
                            tap = true;
                            break;
                        case MotionEvent.ACTION_MOVE:
                            if (Math.hypot(event.getX() - tapX, event.getY() - tapY) > slop) tap = false;
                            break;
                        case MotionEvent.ACTION_UP:
                            if (tap && !longPressHandled) performClick();
                            break;
                        default:
                            tap = false;
                    }
                    return true;
                }

                @Override
                public boolean onScroll(MotionEvent start, MotionEvent event, float dx, float dy) {
                    if (!pinned && !longPressHandled && event.getPointerCount() == 1) {
                        viewport.pan(-dx, -dy);
                        invalidate();
                    }
                    return true;
                }
            });
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                longPressHandled = false;
                multiTouch = false;
                if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
            }
            if (action == MotionEvent.ACTION_POINTER_DOWN && !multiTouch) {
                multiTouch = true;
                MotionEvent cancel = MotionEvent.obtain(event);
                cancel.setAction(MotionEvent.ACTION_CANCEL);
                gestures.onTouchEvent(cancel);
                cancel.recycle();
            }
            if (multiTouch) {
                if (!pinned && !longPressHandled) trackFingers(event);
            } else {
                gestures.onTouchEvent(event);
            }
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                multiTouch = false;
                if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(false);
            }
            return true;
        }

        private void trackFingers(MotionEvent event) {
            int action = event.getActionMasked();
            if (action != MotionEvent.ACTION_MOVE && action != MotionEvent.ACTION_POINTER_DOWN
                    && action != MotionEvent.ACTION_POINTER_UP) return;
            // Pointer-up events still include the departing finger. Rebase the survivors without
            // moving the picture, so dropping back to one finger resumes a drag without a jump.
            int omit = action == MotionEvent.ACTION_POINTER_UP ? event.getActionIndex() : -1;
            int count = event.getPointerCount() - (omit < 0 ? 0 : 1);
            if (count > 2 || count == 0) return;
            int first = omit == 0 ? 1 : 0;
            float x = event.getX(first), y = event.getY(first);
            float span = 0;
            if (count == 2) {
                int second = (omit == 0 || omit == 1) ? 2 : 1;
                float otherX = event.getX(second), otherY = event.getY(second);
                span = (float) Math.hypot(otherX - x, otherY - y);
                x = (x + otherX) / 2;
                y = (y + otherY) / 2;
            }
            if (action == MotionEvent.ACTION_MOVE) {
                viewport.pan(x - lastX, y - lastY);
                if (span > 1 && lastSpan > 1) viewport.zoomViaFactor(span / lastSpan, x, y);
                invalidate();
            } else if (action == MotionEvent.ACTION_POINTER_UP) {
                updateScaleDescription();
            }
            lastSpan = span;
            lastX = x;
            lastY = y;
        }

        private void updateScaleDescription() {
            setStateDescription(pinned ? "카드 고정됨. 길게 눌러 해제하세요." : viewport.isFit() ? "휴대폰 화면 전체 보기" :
                    viewport.isFill() ? "워치에 맞춰 채우기" : "사용자 배율");
        }

        void setStudyMask(int mask) {
            if (studyMask == mask) return;
            studyMask = mask;
            if (mask == 0) setContentDescription("휴대폰 화면. 두 손가락으로 확대하거나 축소할 수 있어요.");
            else if ((mask & 1) != 0) setContentDescription("Anki 질문. 리모컨으로 정답을 확인하세요.");
            else setContentDescription("Anki 정답. 리모컨에서 다시, 어려움, 알맞음, 쉬움 중 하나를 선택하세요.");
            invalidate();
        }

        void setPinned(boolean value) {
            pinned = value;
            updateScaleDescription();
            invalidate();
        }

        @Override
        public boolean performClick() {
            if (pinned) return true;
            super.performClick();
            viewport.toggleMode();
            updateScaleDescription();
            invalidate();
            return true;
        }

        void setFrame(Bitmap image) {
            if (image == null) {
                setStudyMask(0);
                if (pinned) setPinned(false);
            }
            frame = image;
            layoutImage();
            invalidate();
        }

        @Override
        protected void onSizeChanged(int w, int h, int oldWidth, int oldHeight) {
            super.onSizeChanged(w, h, oldWidth, oldHeight);
            layoutImage();
        }

        private void layoutImage() {
            if (frame != null) {
                viewport.layout(getWidth(), getHeight(), frame.getWidth(), frame.getHeight(),
                        getResources().getConfiguration().isScreenRound());
            }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            if (frame == null) return;
            float left = viewport.left();
            float top = viewport.top();
            destination.set(left, top, left + viewport.width(), top + viewport.height());
            canvas.drawBitmap(frame, null, destination, paint);
            if (onFrameDrawn != null) onFrameDrawn.run();
            if (pinned || studyMask != 0) {
                String label = pinned ? "고정" : (studyMask & 1) != 0 ? "질문" : "정답 · 평가";
                float center = getWidth() / 2f;
                float topEdge = 10 * density;
                float halfWidth = badge.measureText(label) / 2 + 7 * density;
                float height = 18 * density;
                badge.setColor(0xe523282d);
                canvas.drawRoundRect(center - halfWidth, topEdge, center + halfWidth, topEdge + height,
                        height / 2, height / 2, badge);
                badge.setColor(Color.WHITE);
                canvas.drawText(label, center, topEdge + (height - badge.ascent() - badge.descent()) / 2, badge);
            }
        }
    }

    private LinearLayout menu(String title, String help) {
        FrameLayout outer = new FrameLayout(this);
        outer.setBackgroundColor(Color.BLACK);
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        int size = Math.min(getResources().getDisplayMetrics().widthPixels,
                getResources().getDisplayMetrics().heightPixels);
        int span = getResources().getConfiguration().isScreenRound() ? (int) (size * .70f) : size - dp(16);
        outer.addView(scroll, new FrameLayout.LayoutParams(span, span, Gravity.CENTER));
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER);
        scroll.addView(box);
        label(box, title, 18, Color.WHITE);
        label(box, help, 13, 0xffc3c9d0);
        setContentView(outer);
        return box;
    }

    private void label(LinearLayout box, String text, int size, int color) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(size);
        view.setTextColor(color);
        view.setGravity(Gravity.CENTER);
        view.setPadding(0, dp(3), 0, dp(4));
        box.addView(view);
    }

    private void action(LinearLayout box, String text, Runnable listener) {
        Button button = new Button(this);
        button.setAllCaps(false);
        button.setText(text);
        button.setTextSize(14);
        button.setOnClickListener(v -> listener.run());
        box.addView(button, new LinearLayout.LayoutParams(-1, -2));
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
