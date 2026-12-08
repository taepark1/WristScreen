package io.github.wristscreen.watch;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.SystemClock;
import android.text.TextUtils;
import android.view.HapticFeedbackConstants;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import io.github.wristscreen.shared.StudyKeys;

import io.github.wristscreen.shared.Wire;

/** Native, reflowable study text. All visible strings stay within the inscribed reading area. */
final class StudyTextScreen extends FrameLayout {
    private final LinearLayout panel;
    private final TextView stage;
    ScrollView scroll;
    TextView body;
    private final TextView hint;
    private final TextView lastGrade;
    private final Button recap;
    private Runnable openFonts;
    private java.util.function.IntConsumer openList;
    private float fontSp;
    private boolean pinch;
    private float pinchSpan;
    private float pinchStartSize;
    private final Runnable onDrawn;
    private final OnLongClickListener pin;
    private Wire.TextFrame frame;
    private boolean pinned;
    private int readingOffsetAfterResize = -1;
    interface ActionListener {
        void onAction(long token, int action);
    }
    private ActionListener onAction;
    private boolean touchEnabled = true;
    private boolean actionsEnabled;
    private FrameLayout actionMenu;
    private ScrollView menuScroll;
    private Wire.TextFrame reopenMenuAfterDraw;
    private int menuOffsetToRestore;
    private boolean trackingTouch;
    private boolean cancelContact;
    private int feedbackEvent;
    private boolean legacySavePressed;
    private long feedbackToken = -1;
    private int seenEvents;
    private boolean toolsOnly;

    StudyTextScreen(Context context, Runnable onDrawn, OnLongClickListener pin) {
        super(context);
        this.onDrawn = onDrawn;
        this.pin = pin;
        fontSp = CardFont.read(context);
        setBackgroundColor(Color.BLACK);
        panel = new LinearLayout(context);
        panel.setOrientation(LinearLayout.VERTICAL);
        addView(panel, new LayoutParams(-1, -1, Gravity.CENTER));

        stage = label(13);
        stage.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        stage.setAccessibilityHeading(true);
        stage.setSingleLine(true);
        stage.setEllipsize(TextUtils.TruncateAt.END);
        panel.addView(stage, new LinearLayout.LayoutParams(-1, -2));

        hint = label(11);
        hint.setTextColor(0xffb2c9c1);
        panel.addView(hint, new LinearLayout.LayoutParams(-1, -2));
        lastGrade = label(11);
        lastGrade.setTextColor(0xffd7e3df);
        lastGrade.setVisibility(GONE);
        panel.addView(lastGrade, new LinearLayout.LayoutParams(-1, -2));
        recap = new Button(context);
        recap.setText("어려운 카드 보기");
        recap.setTextSize(13);
        recap.setAllCaps(false);
        recap.setVisibility(GONE);
        recap.setOnClickListener(v -> {
            if (!pinned && frame != null && frame.session && frame.tag.mask == 0 && openList != null) {
                openList.accept(Wire.LIST_DIFFICULT);
            }
        });
        installTouch(lastGrade);
        installTouch(this);
        installTouch(stage);
        installTouch(hint);
    }

    private void replaceReadingPane() {
        // A native ScrollView owns its active drag, focus requests, and OverScroller. fling(0)
        // starts an animation at the previous offset; a later draw can restore it even after
        // scrollTo(0, 0). Keep that state on the previous side when creating the new one.
        if (scroll != null) {
            scroll.setOnScrollChangeListener(null);
            scroll.setOnGenericMotionListener(null);
            body.setOnClickListener(null);
            body.setOnLongClickListener(null);
            panel.removeView(scroll);
        }
        Context context = getContext();
        scroll = new ScrollView(context);
        scroll.setFillViewport(true);
        scroll.setVerticalScrollBarEnabled(true);
        scroll.setSmoothScrollingEnabled(false);
        scroll.setDescendantFocusability(FOCUS_BLOCK_DESCENDANTS);
        panel.addView(scroll, 1, new LinearLayout.LayoutParams(-1, 0, 1));
        body = label(18);
        body.setTextSize(fontSp);
        body.setGravity(Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        body.setTextDirection(View.TEXT_DIRECTION_FIRST_STRONG);
        body.setPadding(dp(3), dp(2), dp(3), dp(2));
        installTouch(body);
        scroll.addView(body, new ScrollView.LayoutParams(-1, -2));
        scroll.setOnScrollChangeListener((v, x, y, oldX, oldY) -> updateHint());
        scroll.setOnGenericMotionListener((v, event) -> {
            if (event.getAction() != MotionEvent.ACTION_SCROLL
                    || !event.isFromSource(InputDevice.SOURCE_ROTARY_ENCODER)) return false;
            if (!pinned) scroll.scrollBy(0, Math.round(-event.getAxisValue(MotionEvent.AXIS_SCROLL)
                    * ViewConfiguration.get(context).getScaledVerticalScrollFactor()));
            return true;
        });
        scroll.setFocusableInTouchMode(true);
        scroll.requestFocus();
    }

    private TextView label(int size) {
        TextView text = new TextView(getContext());
        text.setTextColor(Color.WHITE);
        text.setTextSize(size);
        text.setGravity(Gravity.CENTER);
        text.setIncludeFontPadding(false);
        return text;
    }

    void show(Wire.TextFrame next) {
        if (frame != null && frame.tag.token == next.tag.token && frame.tag.mask == next.tag.mask
                && frame.text.equals(next.text)) {
            collectFeedback(next);
            frame = next;
            updateStage();
            invalidate();
            return;
        }
        boolean partialSave = frame != null && next.tag.mask == frame.tag.mask && frame.text.equals(next.text)
                && (next.session ? next.pendingCount != frame.pendingCount : next.saved)
                && (next.tag.mask & (1 << Wire.SAVE)) != 0;
        boolean keepMenu = partialSave && (actionMenu != null || reopenMenuAfterDraw != null);
        int menuY = menuScroll == null ? menuOffsetToRestore : menuScroll.getScrollY();
        boolean sameReading = partialSave || frame != null && frame.text.equals(next.text)
                && frame.tag.mask != next.tag.mask
                && ((frame.tag.mask & 1) != 0 && (next.tag.mask & 1) != 0
                    || (frame.tag.mask & 511) == Wire.HISTORY_PENDING_ANSWER_MASK
                        && (next.tag.mask & 511) == Wire.HISTORY_ANSWER_MASK);
        actionsEnabled = false;
        if (trackingTouch) cancelContact = true;
        cancelPendingInputEvents();
        closeMenu();
        if (keepMenu) {
            reopenMenuAfterDraw = next;
            menuOffsetToRestore = menuY;
        }
        readingOffsetAfterResize = sameReading ? scroll.getScrollY() : -1;
        frame = next;
        collectFeedback(next);
        legacySavePressed = false;
        if (!sameReading) {
            replaceReadingPane();
            body.setText(next.text);
        }
        // The confirmed next question can already be on screen as a staged preview. Its fresh
        // token still needs a new ACK, but the user can keep reading the same text in place.
        updateStage();
        // Font/layout changes decide whether more content is visible on this device.
        post(this::updateHint);
        invalidate();
    }

    private void collectFeedback(Wire.TextFrame next) {
        if (feedbackToken != next.tag.token) {
            feedbackToken = next.tag.token;
            seenEvents = 0;
            feedbackEvent = Wire.EVENT_NONE;
        }
        int event = next.session ? next.event : next.saved && legacySavePressed ? Wire.EVENT_SAVED : Wire.EVENT_NONE;
        if (event != Wire.EVENT_NONE && (seenEvents & (1 << event)) == 0) {
            seenEvents |= 1 << event;
            feedbackEvent = event;
            legacySavePressed = false;
        }
    }

    boolean supportsLists() {
        return frame != null && frame.session && !pinned;
    }

    boolean toolsOpen() {
        return toolsOnly && actionMenu != null;
    }

    boolean openButtonTools(Runnable disconnect) {
        if (touchEnabled || pinned || !actionsEnabled || !supportsLists() || actionMenu != null) return false;
        toolsOnly = true;
        return buildMenu(disconnect);
    }

    void configureTools(Runnable fonts, java.util.function.IntConsumer lists) {
        openFonts = fonts;
        openList = lists;
    }

    void refreshFont() {
        fontSp = CardFont.read(getContext());
        if (body != null) body.setTextSize(fontSp);
    }

    void explicitSaveRequested() {
        if (frame != null && !frame.session) legacySavePressed = true;
    }

    void configureTouch(boolean enabled, ActionListener listener) {
        touchEnabled = enabled;
        onAction = listener;
        if (!enabled) closeMenu();
        for (View target : new View[]{this, stage, hint, lastGrade}) {
            target.setClickable(enabled);
            target.setLongClickable(enabled);
        }
        if (body != null) {
            body.setClickable(enabled);
            body.setLongClickable(enabled);
        }
        updateHint();
    }

    private void installTouch(View view) {
        // Android otherwise vibrates after a handled long press. Keep feedback reserved for
        // the phone-confirmed undo, emitted by the independent non-clickable reading panel.
        view.setHapticFeedbackEnabled(false);
        view.setOnClickListener(v -> {
            if (frame != null && frame.session && frame.tag.mask == 0 && touchEnabled && !pinned && openList != null) {
                openList.accept(Wire.LIST_DIFFICULT);
                return;
            }
            if (!canAct()) return;
            if ((frame.tag.mask & 1) != 0) onAction.onAction(frame.tag.token, StudyKeys.REVEAL);
            else openMenu();
        });
        view.setOnLongClickListener(v -> {
            if (!touchEnabled) return false;
            if (pinned) return pin.onLongClick(this);
            return openMenu();
        });
        view.setClickable(touchEnabled);
        view.setLongClickable(touchEnabled);
    }

    private boolean canAct() {
        return touchEnabled && !pinned && actionsEnabled && frame != null && onAction != null;
    }

    private boolean openMenu() {
        if (!canAct() || actionMenu != null || frame.tag.mask == 0) return false;
        return buildMenu(null);
    }

    private boolean buildMenu(Runnable disconnect) {
        final Wire.TextFrame owner = frame;
        int mask = owner.tag.mask;
        FrameLayout menu = new FrameLayout(getContext());
        actionMenu = menu;
        menu.setBackgroundColor(Color.BLACK);
        menu.setOnClickListener(v -> closeMenu());
        menuScroll = new ScrollView(getContext());
        menu.addView(menuScroll, new LayoutParams(-1, -1, Gravity.CENTER));
        LinearLayout options = new LinearLayout(getContext());
        options.setOrientation(LinearLayout.VERTICAL);
        menuScroll.addView(options);
        TextView title = label(16);
        title.setText(toolsOnly ? "복습 도구" : (mask & 30) != 0 ? "평가 선택" : "카드 메뉴");
        title.setAccessibilityHeading(true);
        options.addView(title);
        if (!toolsOnly && (mask & 1) != 0) addCommand(row(options), "정답 보기", owner, StudyKeys.REVEAL);
        if (!toolsOnly && (mask & 30) != 0) {
            LinearLayout first = row(options);
            addCommand(first, "다시", owner, StudyKeys.AGAIN);
            addCommand(first, "어려움", owner, StudyKeys.HARD);
            LinearLayout second = row(options);
            addCommand(second, "알맞음", owner, StudyKeys.GOOD);
            addCommand(second, "쉬움", owner, StudyKeys.EASY);
        }
        if (!toolsOnly && ((mask & (1 << StudyKeys.UNDO)) != 0 || (mask & (1 << Wire.SAVE)) != 0)) {
            LinearLayout history = row(options);
            if ((mask & (1 << StudyKeys.UNDO)) != 0) addCommand(history, "실행 취소", owner, StudyKeys.UNDO);
            if ((mask & (1 << Wire.SAVE)) != 0) addCommand(history, "저장", owner, Wire.SAVE);
        }
        if (owner.session) {
            LinearLayout control = row(options);
            if (!toolsOnly && (mask & (1 << StudyKeys.REDO)) != 0) addCommand(control, "다시 적용", owner, StudyKeys.REDO);
            if ((mask & (1 << StudyKeys.PAUSE)) != 0) {
                addCommand(control, mask == (1 << StudyKeys.PAUSE) ? "계속 복습" : "일시정지", owner, StudyKeys.PAUSE);
            }
            if (openList != null) {
                option(row(options), "저장 대기 " + owner.pendingCount + "장", () -> {
                    if (sameMenu(owner)) openList.accept(Wire.LIST_PENDING);
                });
                option(row(options), "어려운 카드", () -> {
                    if (sameMenu(owner)) openList.accept(Wire.LIST_DIFFICULT);
                });
            }
        }
        if (openFonts != null) option(row(options), "글자 크기", () -> {
            if (sameMenu(owner)) openFonts.run();
        });
        LinearLayout navigation = row(options);
        if (disconnect != null) option(row(options), "연결 해제", disconnect);
        if (!toolsOnly) option(navigation, "카드 고정", () -> {
            if (sameMenu(owner)) {
                closeMenu();
                pin.onLongClick(this);
            }
        });
        option(navigation, "닫기", this::closeMenu);
        panel.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        addView(menu, new LayoutParams(-1, -1));
        menu.setAccessibilityPaneTitle(title.getText());
        menuScroll.setFocusableInTouchMode(true);
        menuScroll.requestFocus();
        return true;
    }

    private boolean sameMenu(Wire.TextFrame owner) {
        return actionMenu != null && (canAct() || toolsOnly && !pinned && actionsEnabled) && frame.tag.token == owner.tag.token && frame.tag.mask == owner.tag.mask;
    }

    private LinearLayout row(LinearLayout options) {
        LinearLayout line = new LinearLayout(getContext());
        line.setOrientation(LinearLayout.HORIZONTAL);
        options.addView(line, new LinearLayout.LayoutParams(-1, -2));
        return line;
    }

    private void addCommand(LinearLayout row, String title, Wire.TextFrame owner, int action) {
        option(row, title, () -> {
            if (sameMenu(owner) && (owner.tag.mask & (1 << action)) != 0) {
                closeMenu();
                onAction.onAction(owner.tag.token, action);
            }
        });
    }

    private void option(LinearLayout row, String title, Runnable selected) {
        Button button = new Button(getContext());
        button.setAllCaps(false);
        button.setText(title);
        button.setTextSize(14);
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        button.setMinHeight(dp(48));
        button.setPadding(dp(2), 0, dp(2), 0);
        FrameLayout ownerMenu = actionMenu;
        button.setOnClickListener(v -> {
            if (actionMenu == ownerMenu) selected.run();
        });
        row.addView(button, new LinearLayout.LayoutParams(0, -2, 1));
    }

    boolean closeMenu() {
        boolean deferred = reopenMenuAfterDraw != null;
        reopenMenuAfterDraw = null;
        if (actionMenu == null) return deferred;
        actionMenu.cancelPendingInputEvents();
        removeView(actionMenu);
        actionMenu = null;
        toolsOnly = false;
        menuScroll = null;
        panel.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_AUTO);
        return true;
    }

    @Override public boolean dispatchTouchEvent(MotionEvent event) {
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            trackingTouch = true;
            cancelContact = false;
        }
        // Small two-finger spans are normal on a watch. The second contact cancels the tap
        // immediately and the gesture is consumed through the final finger-up.
        if (action == MotionEvent.ACTION_DOWN) pinch = false;
        if (!cancelContact && action == MotionEvent.ACTION_POINTER_DOWN && !pinch && !pinned
                && frame != null && body != null) {
            MotionEvent cancelled = MotionEvent.obtain(event);
            cancelled.setAction(MotionEvent.ACTION_CANCEL);
            super.dispatchTouchEvent(cancelled);
            cancelled.recycle();
            cancelPendingInputEvents();
            pinch = true;
            // A slow second finger can land after Android has opened the long-press menu.
            // Cancel its button presses as well; resizing applies only to the reading pane.
            pinchSpan = actionMenu == null ? span(event) : 0;
            pinchStartSize = fontSp;
        }
        if (pinch) {
            if (action == MotionEvent.ACTION_MOVE && event.getPointerCount() == 2 && pinchSpan > 1 && !cancelContact) {
                float next = CardFont.clamp(pinchStartSize * span(event) / pinchSpan);
                if (Math.abs(next - fontSp) >= .10f) {
                    fontSp = next;
                    body.setTextSize(fontSp);
                }
            }
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                if (pinchSpan > 1) CardFont.save(getContext(), fontSp);
                pinch = false;
                trackingTouch = false;
            }
            return true;
        }
        boolean consumed;
        if (cancelContact) {
            MotionEvent cancelled = MotionEvent.obtain(event);
            cancelled.setAction(MotionEvent.ACTION_CANCEL);
            super.dispatchTouchEvent(cancelled);
            cancelled.recycle();
            consumed = true;
        } else {
            consumed = super.dispatchTouchEvent(event);
        }
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) trackingTouch = false;
        return consumed;
    }

    private static float span(MotionEvent event) {
        return (float) Math.hypot(event.getX(0) - event.getX(1), event.getY(0) - event.getY(1));
    }

    void setActionsEnabled(boolean enabled) {
        actionsEnabled = enabled;
        if (!enabled) {
            closeMenu();
        } else if (reopenMenuAfterDraw != null) {
            // A previous grade can save while the user is choosing an action for a later
            // pending card. Rebuild the menu only after this replacement token is drawn.
            Wire.TextFrame expected = reopenMenuAfterDraw;
            post(() -> {
                if (reopenMenuAfterDraw != expected || frame != expected || !canAct()) return;
                reopenMenuAfterDraw = null;
                if (actionMenu == null && openMenu() && menuOffsetToRestore > 0) {
                    ScrollView opened = menuScroll;
                    int offset = menuOffsetToRestore;
                    opened.post(() -> { if (menuScroll == opened) opened.scrollTo(0, offset); });
                }
            });
        }
    }

    void showReceiptIfPending() {
        if (pinned || feedbackEvent == Wire.EVENT_NONE) return;
        int event = feedbackEvent;
        feedbackEvent = Wire.EVENT_NONE;
        if (event == Wire.EVENT_UNDO) {
            panel.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
        } else if (event == Wire.EVENT_SAVED) {
            Toast.makeText(getContext(), "AnkiDroid에서 이전 평가 저장을 확인했어요.",
                    Toast.LENGTH_SHORT).show();
        }
    }

    void setPinned(boolean value) {
        if (value && !pinned) {
            // ScrollView has no public abortAnimation(). Its native touch-down path stops
            // the current OverScroller immediately; cancel the synthetic contact in the
            // same call without ever dispatching an input event to the card or its button.
            long now = SystemClock.uptimeMillis();
            MotionEvent stop = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN,
                    scroll.getWidth() / 2f, scroll.getHeight() / 2f, 0);
            try {
                scroll.onTouchEvent(stop);
                stop.setAction(MotionEvent.ACTION_CANCEL);
                scroll.onTouchEvent(stop);
            } finally {
                stop.recycle();
            }
        }
        pinned = value;
        closeMenu();
        scroll.setEnabled(!value);
        updateStage();
        invalidate();
    }

    void page(int direction) {
        if (scroll != null && !pinned) scroll.scrollBy(0, direction * Math.max(1, scroll.getHeight() - body.getLineHeight()));
    }

    boolean isPinned() {
        return pinned;
    }

    @Override public boolean onInterceptTouchEvent(MotionEvent event) {
        // Preserve the exact reading position while fixed. This View handles its own long press.
        return pinned || super.onInterceptTouchEvent(event);
    }

    @Override protected void onMeasure(int widthSpec, int heightSpec) {
        int w = MeasureSpec.getSize(widthSpec);
        int h = MeasureSpec.getSize(heightSpec);
        LayoutParams limits = (LayoutParams) panel.getLayoutParams();
        boolean round = getResources().getConfiguration().isScreenRound();
        int diameter = Math.min(w, h);
        limits.width = round ? Math.round(diameter * .77f) : Math.max(1, w - dp(16));
        int fullHeight = round ? Math.round(diameter * .62f) : Math.max(1, h - dp(12));
        limits.gravity = Gravity.CENTER_HORIZONTAL | Gravity.TOP;
        limits.topMargin = (h - fullHeight) / 2;
        limits.height = fullHeight;
        if (menuScroll != null) {
            LayoutParams box = (LayoutParams) menuScroll.getLayoutParams();
            box.width = round ? Math.round(diameter * .70f) : Math.max(1, w - dp(12));
            box.height = round ? Math.round(diameter * .70f) : Math.max(1, h - dp(8));
        }
        super.onMeasure(widthSpec, heightSpec);
    }

    @Override protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        super.onLayout(changed, left, top, right, bottom);
        if (readingOffsetAfterResize >= 0 && scroll != null) {
            scroll.scrollTo(0, readingOffsetAfterResize);
            readingOffsetAfterResize = -1;
        }
    }

    @Override protected void dispatchDraw(Canvas canvas) {
        super.dispatchDraw(canvas);
        if (actionMenu == null && frame != null && body.getLayout() != null && frame.text.contentEquals(body.getLayout().getText())
                && body.getWidth() > 0 && scroll.getHeight() > 0 && !pinned) onDrawn.run();
    }

    void clear() {
        frame = null;
        feedbackToken = -1;
        seenEvents = 0;
        feedbackEvent = Wire.EVENT_NONE;
        legacySavePressed = false;
        pinned = false;
        readingOffsetAfterResize = -1;
        setActionsEnabled(false);
        if (scroll != null) {
            body.setText("");
            panel.removeView(scroll);
            scroll = null;
            body = null;
        }
        stage.setText("");
        hint.setText("");
        lastGrade.setText("");
        lastGrade.setVisibility(GONE);
        recap.setVisibility(GONE);
    }

    private void updateStage() {
        if (frame == null) return;
        int mask = frame.tag.mask;
        int base = mask & 511;
        String side = mask == (1 << StudyKeys.PAUSE) ? "일시정지" : mask == 0 ? "복습 안내"
                : (base & 30) != 0 ? "정답 · 평가" : (base & 1) == 0 ? "평가 저장 대기"
                : base == 1 ? "질문" : "다음 질문 · 평가 대기";
        stage.setText(pinned ? side + " · 고정" : side);
        stage.setTextColor((mask & 30) != 0 ? 0xffffdca7 : 0xff9aebd3);
        String latest = frame.session ? easeLabel(frame.lastEase) : "";
        // Keep Korean fallback font metrics even while this line is invisible.
        lastGrade.setText(latest.isEmpty() ? "방금 평가" : "방금 평가 · " + latest);
        lastGrade.setTextColor(easeColor(frame.lastEase));
        lastGrade.setVisibility(latest.isEmpty() ? frame.session ? INVISIBLE : GONE : VISIBLE);
        boolean terminal = frame.session && mask == 0 && !pinned;
        if (terminal && recap.getParent() == null) panel.addView(recap, new LinearLayout.LayoutParams(-1, -2));
        else if (!terminal && recap.getParent() != null) panel.removeView(recap);
        recap.setVisibility(terminal ? VISIBLE : GONE);
        updateHint();
    }

    private void updateHint() {
        if (frame == null) return;
        int mask = frame.tag.mask;
        String next;
        if (pinned) next = "뒤로 가기로 고정 해제";
        else if (scroll.canScrollVertically(1)) next = "아래로 더 보기";
        else if (mask == 0) next = "";
        else if (!touchEnabled && frame.session) next = "뒤로 가기 · 복습 도구";
        else if (mask == (1 << StudyKeys.PAUSE)) next = touchEnabled ? "탭해 복습 메뉴" : "버튼으로 복습 재개";
        else if (touchEnabled && (mask & (1 << StudyKeys.UNDO)) != 0) next = "길게 눌러 카드 메뉴";
        else if ((mask & 1) != 0) next = touchEnabled ? "탭해 정답 보기" : "버튼으로 정답 보기";
        else if ((mask & 30) != 0) next = touchEnabled ? "탭해 평가 선택" : "버튼으로 평가";
        else next = touchEnabled ? "탭해 카드 메뉴" : "버튼으로 저장 · 실행 취소";
        if (!next.contentEquals(hint.getText())) hint.setText(next);
        hint.setVisibility(next.isEmpty() ? GONE : VISIBLE);
    }

    private static int easeColor(int ease) {
        switch (ease) {
            case 1: return 0xffffad9d;
            case 2: return 0xffffd294;
            case 3: return 0xffb1e5bf;
            case 4: return 0xffb3d9ff;
            default: return 0xffd7e3df;
        }
    }

    static String easeLabel(int ease) {
        switch (ease) {
            case 1: return "다시";
            case 2: return "어려움";
            case 3: return "알맞음";
            case 4: return "쉬움";
            default: return "";
        }
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
