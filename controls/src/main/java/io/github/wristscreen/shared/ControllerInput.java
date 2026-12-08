package io.github.wristscreen.shared;

import android.view.InputDevice;
import android.view.InputEvent;
import android.view.KeyEvent;
import android.view.MotionEvent;

import java.util.HashMap;
import java.util.Map;
import java.util.function.IntConsumer;

/** Converts a physical controller press into one learnable Android key, in a focused activity. */
public final class ControllerInput {
    private final IntConsumer pressed;
    private final Map<Long, Long> downTimes = new HashMap<>();
    private final Map<Integer, Integer> axisDirections = new HashMap<>();
    // Focus can move immediately from the assignment Activity back to the live reviewer.
    // Discard the remainder of a held stick gesture there until the pad reports neutral.
    private static final Map<Integer, Integer> transferredAxes = new HashMap<>();
    private static final Map<Long, Long> transferredKeys = new HashMap<>();
    private long lastDirection;
    private long lastDirectionAt;
    private boolean lastWasAxis;

    public ControllerInput(IntConsumer pressed) { this.pressed = pressed; }

    public static boolean acceptsKey(KeyEvent event) {
        return StudyKeys.canAssign(event.getKeyCode()) && !event.isAltPressed()
                && !event.isCtrlPressed() && !event.isMetaPressed() && physical(event, event.getDevice());
    }

    public static boolean acceptsMotion(MotionEvent event) {
        InputDevice device = event.getDevice();
        return event.getActionMasked() == MotionEvent.ACTION_MOVE && physical(event, device)
                && (event.isFromSource(InputDevice.SOURCE_JOYSTICK)
                || event.isFromSource(InputDevice.SOURCE_GAMEPAD)
                || device.supportsSource(InputDevice.SOURCE_JOYSTICK));
    }

    private static boolean physical(InputEvent event, InputDevice device) {
        if (device == null || device.isVirtual()) return false;
        // Some Bluetooth HID firmware is flagged as internal or reports an unspecified event
        // source. A real gamepad/joystick descriptor and 8BitDo's vendor ID also identify it.
        boolean gamepad = device.supportsSource(InputDevice.SOURCE_GAMEPAD)
                || device.supportsSource(InputDevice.SOURCE_JOYSTICK);
        if (!device.isExternal() && !gamepad && device.getVendorId() != 0x2dc8) return false;
        return gamepad || device.supportsSource(InputDevice.SOURCE_KEYBOARD)
                || device.supportsSource(InputDevice.SOURCE_DPAD)
                || event.isFromSource(InputDevice.SOURCE_GAMEPAD) || event.isFromSource(InputDevice.SOURCE_KEYBOARD)
                || event.isFromSource(InputDevice.SOURCE_DPAD) || event.isFromSource(InputDevice.SOURCE_JOYSTICK);
    }

    public boolean key(KeyEvent event) {
        if (!acceptsKey(event)) return false;
        int code = event.getKeyCode();
        long button = id(event.getDeviceId(), code);
        if (event.getAction() == KeyEvent.ACTION_UP) {
            transferredKeys.remove(button);
            downTimes.remove(button);
        } else if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0 && !event.isCanceled()) {
            Long transferred = transferredKeys.get(button);
            if (transferred != null && transferred == event.getDownTime()) return true;
            transferredKeys.remove(button);
            if (downTimes.putIfAbsent(button, event.getDownTime()) != null) return true;
            Integer axis = axisDirections.get(event.getDeviceId());
            if (axis == null) axis = transferredAxes.get(event.getDeviceId());
            if (axis == null || axis != code) deliver(event.getDeviceId(), code, false, event.getEventTime());
        }
        return true;
    }

    public boolean motion(MotionEvent event) {
        if (!acceptsMotion(event)) return false;
        int device = event.getDeviceId();
        // Consult historical samples as a quick tap and neutral can be delivered in one batch.
        for (int i = 0; i <= event.getHistorySize(); i++) {
            int code = direction(event, i);
            if (code < 0) continue;
            if (code == 0) {
                transferredAxes.remove(device);
                axisDirections.remove(device);
                continue;
            }
            if (transferredAxes.containsKey(device)) continue;
            if (axisDirections.containsKey(device)) continue;
            axisDirections.put(device, code);
            if (!downTimes.containsKey(id(device, code))) {
                long when = i == event.getHistorySize() ? event.getEventTime() : event.getHistoricalEventTime(i);
                deliver(device, code, true, when);
            }
        }
        return true;
    }

    private static int direction(MotionEvent e, int sample) {
        boolean centered = true;
        for (int[] axes : AXIS_PAIRS) {
            int code = pair(e, sample, axes[0], axes[1]);
            if (code > 0) return code;
            if (code < 0) centered = false;
        }
        return centered ? 0 : -1;
    }

    private static final int[][] AXIS_PAIRS = {
            {MotionEvent.AXIS_HAT_X, MotionEvent.AXIS_HAT_Y}, {MotionEvent.AXIS_X, MotionEvent.AXIS_Y},
            {MotionEvent.AXIS_Z, MotionEvent.AXIS_RZ}, {MotionEvent.AXIS_RX, MotionEvent.AXIS_RY}
    };

    private static int pair(MotionEvent e, int i, int x, int y) {
        float a = i == e.getHistorySize() ? e.getAxisValue(x) : e.getHistoricalAxisValue(x, i);
        float b = i == e.getHistorySize() ? e.getAxisValue(y) : e.getHistoricalAxisValue(y, i);
        int direction = StudyKeys.direction(a, b);
        // A held analog stick jittering near the press threshold hasn't been released.
        return direction == 0 && Math.max(Math.abs(a), Math.abs(b)) > 0.30f ? -1 : direction;
    }

    private void deliver(int device, int code, boolean axis, long when) {
        // Some pads expose one D-pad press through both HID key and hat streams.
        if (code >= KeyEvent.KEYCODE_DPAD_UP && code <= KeyEvent.KEYCODE_DPAD_RIGHT) {
            long control = id(device, code);
            if (control == lastDirection && axis != lastWasAxis && Math.abs(when - lastDirectionAt) < 140) return;
            lastDirection = control;
            lastDirectionAt = when;
            lastWasAxis = axis;
        }
        pressed.accept(code);
    }

    public void reset() {
        transferredKeys.putAll(downTimes);
        downTimes.clear();
        transferredAxes.putAll(axisDirections);
        axisDirections.clear();
    }

    private static long id(int device, int code) { return ((long) device << 32) | (code & 0xffffffffL); }
}
