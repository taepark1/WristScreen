package io.github.wristscreen.phone;

import android.content.Context;
import android.os.Bundle;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.accessibility.AccessibilityNodeInfo;

final class TouchGuardView extends View {
    private static final int HOLD_MS = 2000;
    private final Runnable dismiss;
    private final int slop;
    private float startX;
    private float startY;
    private boolean holding;
    private final Runnable unlock = () -> {
        if (holding) performClick();
    };

    TouchGuardView(Context context, Runnable dismiss) {
        super(context);
        this.dismiss = dismiss;
        slop = ViewConfiguration.get(context).getScaledTouchSlop();
        setClickable(true);
        setContentDescription("터치 잠금 해제");
        setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
    }

    @Override public boolean onTouchEvent(MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                cancelHold();
                startX = event.getX();
                startY = event.getY();
                holding = true;
                postDelayed(unlock, HOLD_MS);
                break;
            case MotionEvent.ACTION_MOVE:
                if (holding && movedBeyondSlop(event)) cancelHold();
                break;
            default:
                // An up, cancellation, or a second finger aborts this entire gesture.
                cancelHold();
                break;
        }
        return true;
    }

    private boolean movedBeyondSlop(MotionEvent event) {
        for (int i = 0; i < event.getHistorySize(); i++) {
            if (tooFar(event.getHistoricalX(i), event.getHistoricalY(i))) return true;
        }
        return tooFar(event.getX(), event.getY());
    }

    private boolean tooFar(float x, float y) {
        float dx = x - startX;
        float dy = y - startY;
        return dx * dx + dy * dy > slop * slop;
    }

    void cancelHold() {
        holding = false;
        removeCallbacks(unlock);
    }

    @Override protected void onDetachedFromWindow() {
        cancelHold();
        super.onDetachedFromWindow();
    }

    @Override public boolean performClick() {
        super.performClick();
        cancelHold();
        dismiss.run();
        return true;
    }

    @Override public void onInitializeAccessibilityNodeInfo(AccessibilityNodeInfo node) {
        super.onInitializeAccessibilityNodeInfo(node);
        node.setDismissable(true);
        node.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_DISMISS);
    }

    @Override public boolean performAccessibilityAction(int action, Bundle args) {
        if (action == AccessibilityNodeInfo.ACTION_DISMISS) return performClick();
        return super.performAccessibilityAction(action, args);
    }
}
