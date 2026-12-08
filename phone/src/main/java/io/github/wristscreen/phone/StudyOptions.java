package io.github.wristscreen.phone;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.text.InputType;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Options are copied into each new session so resuming cannot silently change its rules. */
final class StudyOptions {
    final int undoSeconds;
    final boolean undoToQuestion;
    private final int timedSeconds;

    private StudyOptions(int timedSeconds, boolean manual, boolean undoToQuestion) {
        this.timedSeconds = timedSeconds;
        this.undoSeconds = manual ? 0 : timedSeconds;
        this.undoToQuestion = undoToQuestion;
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences("study_options", Context.MODE_PRIVATE);
    }

    static StudyOptions read(Context context) {
        SharedPreferences p = prefs(context);
        int timeout = p.getInt("undo_seconds", 8);
        return new StudyOptions(timeout > 0 ? timeout : 8, p.getBoolean("manual", false),
                p.getBoolean("undo_to_question", false));
    }

    static void store(Context context, int seconds, boolean manual, boolean toQuestion) {
        if (seconds < 1) throw new IllegalArgumentException("초는 1 이상이어야 합니다.");
        prefs(context).edit().putInt("undo_seconds", seconds).putBoolean("manual", manual)
                .putBoolean("undo_to_question", toQuestion).apply();
    }

    static void show(Activity activity) {
        StudyOptions selected = read(activity);
        LinearLayout panel = new LinearLayout(activity);
        panel.setOrientation(LinearLayout.VERTICAL);
        int inset = (int) (24 * activity.getResources().getDisplayMetrics().density + .5f);
        panel.setPadding(inset, inset / 2, inset, 0);
        TextView timing = new TextView(activity);
        timing.setText("각 평가를 자동 저장하기까지의 시간(초)");
        panel.addView(timing);
        EditText seconds = new EditText(activity);
        seconds.setSingleLine();
        seconds.setId(android.view.View.generateViewId());
        timing.setLabelFor(seconds.getId());
        seconds.setInputType(InputType.TYPE_CLASS_NUMBER);
        seconds.setText(Integer.toString(selected.timedSeconds));
        panel.addView(seconds);
        CheckBox manual = new CheckBox(activity);
        manual.setText("수동 저장 · 저장을 누를 때까지 대기");
        manual.setChecked(selected.undoSeconds == 0);
        seconds.setEnabled(!manual.isChecked());
        manual.setOnCheckedChangeListener((view, checked) -> seconds.setEnabled(!checked));
        panel.addView(manual);
        CheckBox question = new CheckBox(activity);
        question.setText("평가를 취소하면 해당 카드의 질문으로 돌아가기");
        question.setChecked(selected.undoToQuestion);
        panel.addView(question);
        TextView hint = new TextView(activity);
        hint.setText("체크를 풀면 정답으로 돌아갑니다. 변경한 설정은 새로 시작하는 복습에 적용됩니다.");
        panel.addView(hint);
        AlertDialog dialog = new AlertDialog.Builder(activity).setTitle("복습 설정").setView(panel)
                .setNegativeButton("취소", null).setPositiveButton("저장", null).create();
        dialog.setOnShowListener(ignored -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            int timeout = selected.timedSeconds;
            if (!manual.isChecked()) {
                try {
                    timeout = Integer.parseInt(seconds.getText().toString().trim());
                    if (timeout < 1) throw new NumberFormatException();
                } catch (NumberFormatException invalid) {
                    seconds.setError("1 이상의 초를 숫자로 입력하세요.");
                    seconds.requestFocus();
                    return;
                }
            }
            store(activity, timeout, manual.isChecked(), question.isChecked());
            dialog.dismiss();
        }));
        dialog.show();
    }
}
