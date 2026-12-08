package io.github.wristscreen.shared;

import android.content.Context;
import android.content.SharedPreferences;
import android.view.KeyEvent;

import java.util.ArrayList;
import java.util.List;

/** Device-local review mappings. The settings screen and live reader always read the same values. */
public final class ControllerBindings {
    private final SharedPreferences preferences;

    public ControllerBindings(Context context) {
        preferences = context.getSharedPreferences("study_controller_bindings", Context.MODE_PRIVATE);
    }

    public int override(int keyCode) {
        return preferences.getInt(key(keyCode), StudyKeys.DEFAULT);
    }

    public int binding(int keyCode) {
        int role = override(keyCode);
        return role == StudyKeys.DEFAULT ? StudyKeys.defaultBinding(keyCode) : role;
    }

    public int action(int keyCode, int mask) {
        return StudyKeys.action(keyCode, override(keyCode), mask);
    }

    public void assign(int keyCode, int role) {
        if (!StudyKeys.canAssign(keyCode) || role < StudyKeys.DISABLED || role > StudyKeys.PAUSE) {
            throw new IllegalArgumentException("Unsupported study control");
        }
        SharedPreferences.Editor editor = preferences.edit();
        if (role == StudyKeys.DEFAULT) editor.remove(key(keyCode));
        else editor.putInt(key(keyCode), role);
        editor.apply();
    }

    public List<Integer> keysForRole(int role) {
        List<Integer> customized = new ArrayList<>();
        List<Integer> defaults = new ArrayList<>();
        for (int code = 0; code <= KeyEvent.getMaxKeyCode(); code++) {
            if (!StudyKeys.canAssign(code)) continue;
            int override = override(code);
            if (override == role) customized.add(code);
            else if (override == StudyKeys.DEFAULT && StudyKeys.defaultBinding(code) == role) defaults.add(code);
        }
        customized.addAll(defaults);
        return customized;
    }

    public boolean hasOverrides() { return !preferences.getAll().isEmpty(); }
    public void reset() { preferences.edit().clear().apply(); }

    private static String key(int code) { return "key." + code; }
}
