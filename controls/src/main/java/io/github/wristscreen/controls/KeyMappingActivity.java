package io.github.wristscreen.controls;

import android.app.Activity;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.window.OnBackInvokedDispatcher;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import io.github.wristscreen.shared.ControllerBindings;
import io.github.wristscreen.shared.ControllerInput;
import io.github.wristscreen.shared.StudyKeys;

/** Local, foreground-only configuration for the device to which the controller is paired. */
public final class KeyMappingActivity extends Activity {
    private static final String[] ROLES = {"정답 보기", "다시", "어려움", "알맞음", "쉬움", "이전 부분", "다음 부분", "실행 취소", "저장", "다시 적용", "잠시 멈춤 / 계속"};
    private static final int MENU = -1;
    private static final int TEST = -2;
    private static final int RESET = -3;

    private final Set<Long> intercepted = new HashSet<>();
    private ControllerBindings bindings;
    private ControllerInput input;
    private LinearLayout page;
    private TextView detected;
    private int screen = MENU;
    private int pending = KeyEvent.KEYCODE_UNKNOWN;
    private int last = KeyEvent.KEYCODE_UNKNOWN;
    private String notice = "";
    private boolean compact;
    private boolean resumed;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        bindings = new ControllerBindings(this);
        input = new ControllerInput(this::pressed);
        compact = getPackageManager().hasSystemFeature(PackageManager.FEATURE_WATCH)
                || getResources().getConfiguration().isScreenRound();
        if (state != null) {
            int saved = state.getInt("screen", MENU);
            if (saved >= RESET && saved < ROLES.length) screen = saved;
            int candidate = state.getInt("pending");
            if (screen >= 0 && StudyKeys.canAssign(candidate)) pending = candidate;
            last = state.getInt("last");
            notice = state.getString("notice", "");
        }
        if (Build.VERSION.SDK_INT >= 33) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT, this::back);
        }
        show();
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putInt("screen", screen);
        state.putInt("pending", pending);
        state.putInt("last", last);
        state.putString("notice", notice);
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
    }

    @Override protected void onPause() {
        resumed = false;
        clearPressed();
        super.onPause();
    }

    @Override public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (!hasFocus) clearPressed();
    }

    private void clearPressed() {
        if (input != null) input.reset();
        intercepted.clear();
    }

    @Override public void onBackPressed() { back(); }

    private void back() {
        if (screen == MENU) finish();
        else open(MENU);
    }

    private void open(int target) {
        screen = target;
        pending = KeyEvent.KEYCODE_UNKNOWN;
        if (target != MENU) notice = "";
        show();
    }

    private boolean listening() {
        return screen == TEST || (screen >= 0 && pending == KeyEvent.KEYCODE_UNKNOWN);
    }

    @Override public boolean dispatchKeyEvent(KeyEvent event) {
        if (resumed && hasWindowFocus()) {
            // Swallow the original key's repeats and release even after moving to the Save
            // screen. A held Enter or D-pad button must not activate a newly focused control.
            long key = ((long) event.getDeviceId() << 32) | (event.getKeyCode() & 0xffffffffL);
            boolean previouslyCaptured = intercepted.contains(key);
            if (previouslyCaptured || listening()) {
                boolean handled = input.key(event);
                if (handled || previouslyCaptured) {
                    if (event.getAction() == KeyEvent.ACTION_DOWN) intercepted.add(key);
                    if (event.getAction() == KeyEvent.ACTION_UP) intercepted.remove(key);
                    return true;
                }
            }
        }
        return super.dispatchKeyEvent(event);
    }

    @Override public boolean dispatchGenericMotionEvent(MotionEvent event) {
        // Normalize joystick/hat movement through the same dead zone and edge detector as study.
        if (resumed && hasWindowFocus() && (screen == TEST || screen >= 0) && input.motion(event)) {
            return true;
        }
        return super.dispatchGenericMotionEvent(event);
    }

    private void pressed(int keyCode) {
        if (!listening() || !StudyKeys.canAssign(keyCode)) return;
        last = keyCode;
        if (screen == TEST) {
            detected.setText(testReport(keyCode));
        } else {
            pending = keyCode;
            show();
        }
    }

    private String testReport(int code) {
        String detected = keyName(code) + " · 코드 " + code;
        int role = bindings.binding(code);
        if (role >= StudyKeys.UNDO && role <= StudyKeys.PAUSE) {
            return detected + "\n복습 동작 → " + roleName(role);
        }
        String front = roleName(bindings.action(code, 1 | (1 << 5) | (1 << 6)));
        String answer = roleName(bindings.action(code, 30 | (1 << 5) | (1 << 6)));
        return detected + "\n질문 화면 → " + front + "\n정답 화면 → " + answer;
    }

    private static String roleName(int role) {
        return role >= 0 && role < ROLES.length ? ROLES[role] : "동작 없음";
    }

    private static String keyName(int code) {
        String name = KeyEvent.keyCodeToString(code);
        return name.startsWith("KEYCODE_") ? name.substring(8) : name;
    }

    private void show() {
        ScrollView scroll = new ScrollView(this);
        page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        int side = compact ? Math.max(dp(14), getResources().getDisplayMetrics().widthPixels / 9) : dp(24);
        int ends = compact ? dp(35) : dp(24);
        page.setPadding(side, ends, side, ends);
        page.setGravity(Gravity.CENTER_HORIZONTAL);
        scroll.addView(page);
        setContentView(scroll);
        detected = null;

        if (screen == MENU) showMenu();
        else if (screen == TEST) showTest();
        else if (screen == RESET) showReset();
        else showRole();
    }

    private void showMenu() {
        title("Zero 2 버튼 설정");
        text("동작을 골라 버튼을 배정하세요. 설정은 컨트롤러를 연결한 이 기기에 저장됩니다.");
        if (!notice.isEmpty()) text(notice).setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        button("버튼 테스트", () -> open(TEST));
        for (int i = 0; i < ROLES.length; i++) {
            final int role = i;
            button(ROLES[role], () -> open(role));
        }
        button("기본값 복원", () -> open(RESET)).setEnabled(bindings.hasOverrides());
        button("닫기", this::finish);
    }

    private void showTest() {
        title("버튼 테스트");
        text("Zero 2에서 버튼을 누르면 코드와 복습 중 동작을 확인할 수 있습니다.");
        detected = text(last == KeyEvent.KEYCODE_UNKNOWN ? "입력을 기다리는 중" : testReport(last));
        detected.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        button("완료", () -> open(MENU));
    }

    private void showReset() {
        title("기본값 복원");
        text("이 기기에 저장한 모든 버튼 배정을 지우고 기본 배치를 복원할까요?");
        button("복원", () -> {
            bindings.reset();
            notice = "이 기기의 기본 버튼 배치를 복원했습니다.";
            open(MENU);
        });
        button("취소", () -> open(MENU));
    }

    private void showRole() {
        title(ROLES[screen] + " 버튼 지정");
        if (screen == StudyKeys.UNDO) text("AnkiDroid에 저장하기 전까지 가장 최근 평가부터 취소합니다.");
        if (screen == StudyKeys.SAVE) text("대기 중인 평가를 바로 저장합니다. 다음 카드의 정답은 ‘정답 보기’로 열 수 있습니다.");
        if (screen == StudyKeys.REDO) text("방금 취소한 평가를 저장 대기 목록에 복원합니다.");
        if (screen == StudyKeys.PAUSE) text("복습을 잠시 멈추거나 이어서 진행합니다.");
        if (pending == KeyEvent.KEYCODE_UNKNOWN) {
            text("이 동작에 사용할 Zero 2 버튼을 한 번 누르세요.");
            List<Integer> codes = bindings.keysForRole(screen);
            StringBuilder names = new StringBuilder();
            for (int code : codes) {
                if (names.length() != 0) names.append(", ");
                names.append(keyName(code));
            }
            text("현재 버튼\n" + (names.length() == 0 ? "배정된 버튼 없음" : names.toString()));
        } else {
            text(keyName(pending) + " · 코드 " + pending);
            text("현재 동작 · " + roleName(bindings.binding(pending)) + "\n저장할 동작 · " + ROLES[screen]);
            if (screen >= 1 && screen <= 4) text("질문에서 누르면 정답을 열고, 정답에서 누르면 평가합니다.");
            button("저장", this::save);
            button("다른 버튼 입력", () -> open(screen));
            if (bindings.override(pending) != StudyKeys.DEFAULT) {
                button("이 버튼 기본값 복원", () -> {
                    bindings.assign(pending, StudyKeys.DEFAULT);
                    notice = keyName(pending) + " 버튼을 기본값으로 복원했습니다.";
                    open(MENU);
                });
            }
        }
        button("취소", () -> open(MENU));
    }

    private void save() {
        if (screen < 0 || screen >= ROLES.length || !StudyKeys.canAssign(pending)) return;
        bindings.assign(pending, screen);
        notice = keyName(pending) + " 버튼을 ‘" + ROLES[screen] + "’에 배정했습니다.";
        open(MENU);
    }

    private void title(String value) {
        TextView title = text(value);
        title.setTextSize(compact ? 19 : 25);
        title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        title.setAccessibilityHeading(true);
        setTitle(value);
    }

    private TextView text(String value) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(compact ? 15 : 17);
        view.setPadding(0, dp(4), 0, dp(8));
        page.addView(view, -1, -2);
        return view;
    }

    private Button button(String label, Runnable action) {
        Button button = new Button(this);
        button.setAllCaps(false);
        button.setText(label);
        button.setTextSize(compact ? 15 : 17);
        button.setMinHeight(dp(48));
        button.setOnClickListener(ignored -> action.run());
        page.addView(button, -1, -2);
        return button;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
