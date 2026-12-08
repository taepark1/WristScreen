package io.github.wristscreen.shared;

/** Android KeyEvent codes and screen-specific Anki commands, usable without an Android runtime. */
public final class StudyKeys {
    public static final int DEFAULT = -1;
    public static final int DISABLED = -2;
    public static final int REVEAL = 0;
    public static final int AGAIN = 1;
    public static final int HARD = 2;
    public static final int GOOD = 3;
    public static final int EASY = 4;
    public static final int PAGE_UP = 5;
    public static final int PAGE_DOWN = 6;
    public static final int UNDO = 7;
    public static final int SAVE = 8;
    public static final int REDO = 9;
    public static final int PAUSE = 10;

    private StudyKeys() {}

    public static boolean canAssign(int code) {
        // Letters, numbers, D-pad, ordinary punctuation, face/shoulder buttons, extra HID
        // buttons and function/numpad keys. System Back, Home, Power, volume and modifiers
        // retain their normal platform behavior and cannot acquire review actions.
        return (code >= 7 && code <= 16) || (code >= 19 && code <= 23)
                || (code >= 29 && code <= 56) || code == 61 || code == 62 || code == 66
                || (code >= 68 && code <= 77) || code == 79 || code == 85 || code == 87 || code == 88
                || (code >= 92 && code <= 93) || (code >= 96 && code <= 109)
                || (code >= 126 && code <= 127) || (code >= 131 && code <= 142)
                || (code >= 144 && code <= 163) || (code >= 188 && code <= 203);
    }

    public static int defaultBinding(int code) {
        if (code >= 8 && code <= 11) return code - 7;       // KEYCODE_1 .. 4
        if (code >= 145 && code <= 148) return code - 144;  // NUMPAD_1 .. 4
        // In Zero 2 keyboard mode A/X/Y/B emit G/H/I/J and the D-pad emits C/D/E/F.
        switch (code) {
            case 33: case 37: case 100: case 21: return AGAIN; // E, I, BUTTON_Y, DPAD_LEFT
            case 32: case 36: case 99:  case 20: return HARD;  // D, H, BUTTON_X, DPAD_DOWN
            case 31: case 38: case 97:  case 19: return GOOD;  // C, J, BUTTON_B, DPAD_UP
            case 34: case 35: case 96:  case 22: return EASY;  // F, G, BUTTON_A, DPAD_RIGHT
            case 23: case 62: case 66: case 160: return GOOD; // Center, Space, Enter
            case 79: case 85: case 126: case 127: return REVEAL;
            case 87: return GOOD;                             // MEDIA_NEXT
            case 88: return AGAIN;                            // MEDIA_PREVIOUS
            case 102: case 39: case 92: return PAGE_UP;       // BUTTON_L1, K, PAGE_UP
            case 103: case 41: case 93: return PAGE_DOWN;     // BUTTON_R1, M, PAGE_DOWN
            case 109: case 42: return UNDO;                   // BUTTON_SELECT, keyboard-mode N
            case 108: case 43: return SAVE;                   // BUTTON_START, keyboard-mode O
            default: return DISABLED;
        }
    }

    public static boolean recognizes(int keyCode) {
        return defaultBinding(keyCode) != DISABLED;
    }

    public static int action(int keyCode, int mask) {
        return action(keyCode, DEFAULT, mask);
    }

    /** Returns -1 when the binding has no action on the current side. */
    public static int action(int keyCode, int override, int mask) {
        if (mask == 0) return -1;
        int role = override == DEFAULT ? defaultBinding(keyCode) : override;
        if (role >= UNDO && role <= PAUSE) return (mask & (1 << role)) != 0 ? role : -1;
        if (role == PAGE_UP || role == PAGE_DOWN) return mask == (1 << PAUSE) ? -1 : role;
        if (role < REVEAL || role > EASY) return -1;
        if ((mask & 1) != 0) {
            // Historically next/previous track only graded a visible answer. A deliberate
            // custom binding on the same physical key follows the user's new assignment.
            return override == DEFAULT && (keyCode == 87 || keyCode == 88) ? -1 : REVEAL;
        }
        return role != REVEAL && (mask & (1 << role)) != 0 ? role : -1;
    }

    /** Android D-pad key for the dominant stick/hat direction, or zero inside the dead zone. */
    public static int direction(float x, float y) {
        if (Math.max(Math.abs(x), Math.abs(y)) < 0.55f) return 0;
        if (Math.abs(x) > Math.abs(y)) return x < 0 ? 21 : 22;
        return y < 0 ? 19 : 20;
    }
}
