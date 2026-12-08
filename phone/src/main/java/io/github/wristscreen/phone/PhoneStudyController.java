package io.github.wristscreen.phone;

import android.app.Activity;
import android.app.KeyguardManager;
import android.os.PowerManager;
import android.view.KeyEvent;
import android.view.MotionEvent;

import java.util.function.Consumer;

import io.github.wristscreen.shared.ControllerBindings;
import io.github.wristscreen.shared.ControllerInput;
import io.github.wristscreen.shared.StudyKeys;

/** Directs focused phone input to the side the watch has acknowledged as visible. */
final class PhoneStudyController {
    private final Activity activity;
    private final Consumer<String> feedback;
    private final ControllerInput input = new ControllerInput(this::pressed);
    private final ControllerBindings bindings;
    private final PowerManager power;
    private final KeyguardManager lock;
    private boolean resumed;

    PhoneStudyController(Activity activity, Consumer<String> feedback) {
        this.activity = activity;
        this.feedback = feedback;
        bindings = new ControllerBindings(activity);
        power = activity.getSystemService(PowerManager.class);
        lock = activity.getSystemService(KeyguardManager.class);
    }

    boolean key(KeyEvent event) { return AnkiStudyService.active && input.key(event); }
    boolean motion(MotionEvent event) { return AnkiStudyService.active && input.motion(event); }
    void resume() { resumed = true; }
    void pause() { resumed = false; reset(); }
    void reset() { input.reset(); }

    private void pressed(int code) {
        if (!resumed || !activity.hasWindowFocus() || activity.isFinishing()
                || activity.isDestroyed() || !power.isInteractive() || lock.isDeviceLocked()
                || !AnkiStudyService.active) return;
        int binding = bindings.binding(code);
        if (binding == StudyKeys.DISABLED) {
            report(code, "동작이 지정되지 않았어요. Zero 2 버튼 설정에서 지정하세요.");
            return;
        }
        AnkiStudyService.InputState visible = AnkiStudyService.localInputState();
        if (visible.token == 0 || visible.mask == 0) {
            report(code, "워치에 카드가 표시되면 다시 누르세요.");
            return;
        }
        int action = bindings.action(code, visible.mask);
        if (action < 0) {
            int role = bindings.binding(code);
            if (role == StudyKeys.UNDO) report(code, "지금 취소할 평가가 없어요.");
            else if (role == StudyKeys.SAVE) report(code, "지금 저장할 평가가 없어요.");
            else report(code, "현재 카드 면에서 사용할 수 없는 버튼이에요.");
            return;
        }
        AnkiStudyService.submitLocalInput(visible.token, action);
        report(code, actionLabel(action));
    }

    private void report(int code, String message) {
        if (feedback != null) feedback.accept("리모컨 입력 " + KeyEvent.keyCodeToString(code)
                .replace("KEYCODE_", "") + " · " + message);
    }

    private static String actionLabel(int action) {
        switch (action) {
            case StudyKeys.REDO: return "다시 적용";
            case StudyKeys.PAUSE: return "잠시 멈춤 / 계속";
            case StudyKeys.REVEAL: return "정답 보기";
            case StudyKeys.AGAIN: return "다시";
            case StudyKeys.HARD: return "어려움";
            case StudyKeys.GOOD: return "알맞음";
            case StudyKeys.EASY: return "쉬움";
            case StudyKeys.PAGE_UP: return "이전 부분";
            case StudyKeys.PAGE_DOWN: return "다음 부분";
            case StudyKeys.UNDO: return "실행 취소 요청";
            case StudyKeys.SAVE: return "평가 저장 요청";
            default: throw new IllegalArgumentException("Unknown study action");
        }
    }
}
