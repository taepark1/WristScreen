package io.github.wristscreen.phone;

import android.app.AlertDialog;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Shows the durable session independently of a live watch connection. All data reads are off the UI thread. */
final class PhoneSessions {
    private static final int PAGE_SIZE = 10;
    private final MainActivity activity;
    private final ExecutorService reader = Executors.newSingleThreadExecutor();
    private final Button resume, end, pending, difficult;
    private GradeJournal.Session recent;
    private boolean refreshing, refreshAgain, started, loaded;
    private int browseRequest;

    PhoneSessions(MainActivity activity, LinearLayout page) {
        this.activity = activity;
        resume = button(page, "중단한 복습 이어하기");
        end = button(page, "중단한 복습 끝내기");
        pending = button(page, "대기 중인 평가 보기");
        difficult = button(page, "어려웠던 카드 다시 보기");
    }

    private Button button(LinearLayout parent, String text) {
        Button b = new Button(activity);
        b.setText(text);
        b.setVisibility(View.GONE);
        parent.addView(b);
        return b;
    }

    void start() { started = true; loaded = false; refresh(); }
    void stop() { started = false; browseRequest++; }
    void destroy() { reader.shutdownNow(); }
    boolean unfinished() { return recent != null && recent.active; }
    boolean canRecoverLegacy() { return loaded && !unfinished(); }
    boolean retainOnStop() { return unfinished() && (recent.seconds == 0 || recent.paused); }

    void refresh() {
        if (!started) return;
        if (refreshing) { refreshAgain = true; return; }
        refreshing = true;
        reader.execute(() -> {
            GradeJournal.Session session = null;
            int count = 0, hard = 0;
            boolean read = false;
            try {
                GradeJournal store = AnkiStudyService.journal(activity);
                session = store.sessionSummary();
                if (session != null) {
                    count = store.count(session.id, false);
                    hard = store.count(session.id, true);
                }
                read = true;
            } catch (RuntimeException unavailable) {
                android.util.Log.w("WristScreen", "Could not read study session", unavailable);
            }
            GradeJournal.Session found = session;
            boolean success = read;
            int pendingCount = count, hardCount = hard;
            activity.runOnUiThread(() -> {
                refreshing = false;
                if (!started) return;
                loaded = success;
                recent = found;
                render(found, pendingCount, hardCount);
                activity.updateControls(false);
                if (refreshAgain) { refreshAgain = false; refresh(); }
            });
        });
    }

    private void render(GradeJournal.Session s, int count, int hard) {
        boolean canResume = s != null && s.active && !AnkiStudyService.active;
        resume.setVisibility(canResume ? View.VISIBLE : View.GONE);
        end.setVisibility(canResume ? View.VISIBLE : View.GONE);
        pending.setVisibility(count > 0 ? View.VISIBLE : View.GONE);
        difficult.setVisibility(hard > 0 ? View.VISIBLE : View.GONE);
        if (s == null) return;
        resume.setText("중단한 복습 이어하기 · 대기 " + count + "개");
        resume.setEnabled(!CaptureService.active);
        resume.setOnClickListener(v -> activity.beginJournal(s, false));
        end.setOnClickListener(v -> new AlertDialog.Builder(activity).setTitle("중단한 복습을 끝낼까요?")
                .setMessage(count > 0 ? "대기 중인 평가 " + count + "개와 이어하기 위치를 지웁니다. 이미 저장한 평가는 유지됩니다."
                        : "이어하기 위치를 지웁니다. 이미 저장한 평가는 유지됩니다.")
                .setPositiveButton("복습 끝내기", (d,w) -> AnkiStudyService.discardSession(activity, s.id))
                .setNegativeButton("돌아가기", null).show());
        pending.setText("대기 중인 평가 보기 · " + count + "개");
        difficult.setText("어려웠던 카드 다시 보기 · " + hard + "개");
        pending.setOnClickListener(v -> browse(s, false, 0));
        difficult.setOnClickListener(v -> browse(s, true, 0));
    }

    private void browse(GradeJournal.Session session, boolean hard, int offset) {
        int request = ++browseRequest;
        reader.execute(() -> {
            try {
                GradeJournal store = AnkiStudyService.journal(activity);
                int total = store.count(session.id, hard);
                int start = Math.min(offset, total == 0 ? 0 : (total - 1) / PAGE_SIZE * PAGE_SIZE);
                List<GradeJournal.Row> rows = store.page(session.id, hard, start, PAGE_SIZE);
                activity.runOnUiThread(() -> {
                    if (started && browseRequest == request) list(session, hard, start, total, rows);
                });
            } catch (RuntimeException failed) {
                activity.runOnUiThread(() -> {
                    if (started && request == browseRequest) activity.sessionMessage("복습 기록을 불러올 수 없습니다. 다시 시도하세요.");
                });
            }
        });
    }

    private void list(GradeJournal.Session s, boolean hard, int start, int total, List<GradeJournal.Row> rows) {
        String[] labels = new String[rows.size()];
        for (int i = 0; i < rows.size(); i++) {
            GradeJournal.Row row = rows.get(i);
            String question = row.question == null ? "" : row.question.replace('\n', ' ').trim();
            if (question.length() > 90) question = question.substring(0, question.offsetByCodePoints(0,
                    Math.min(80, question.codePointCount(0, question.length())))) + "…";
            labels[i] = (start + i + 1) + ". " + AnkiStudyService.RATING_NAMES[row.ease] + " · " + question;
        }
        LinearLayout pane = new LinearLayout(activity);
        pane.setOrientation(LinearLayout.VERTICAL);
        int inset = Math.round(18 * activity.getResources().getDisplayMetrics().density);
        pane.setPadding(inset, 0, inset, 0);
        TextView hint = new TextView(activity);
        hint.setText(hard ? "이 복습에서 마지막으로 ‘다시’ 또는 ‘어려움’을 고른 카드입니다. 다시 봐도 평가를 기록하지 않습니다."
                : "아직 저장하지 않은 평가입니다. 카드를 누르면 질문과 답을 확인할 수 있습니다.");
        pane.addView(hint);
        if (rows.isEmpty()) { TextView empty = new TextView(activity); empty.setText("표시할 카드가 없습니다."); pane.addView(empty); }
        ScrollView scroll = new ScrollView(activity);
        scroll.addView(pane);
        AlertDialog.Builder builder = new AlertDialog.Builder(activity)
                .setTitle(hard ? "어려웠던 카드 · " + total + "개" : "대기 중인 평가 · " + total + "개")
                .setView(scroll).setNegativeButton("닫기", null);
        if (start > 0) builder.setNeutralButton("이전 목록", (d,w) -> browse(s, hard, start - PAGE_SIZE));
        if (start + rows.size() < total) builder.setPositiveButton("다음 목록", (d,w) -> browse(s, hard, start + PAGE_SIZE));
        AlertDialog dialog = builder.create();
        if (hard && !AnkiStudyService.active && total > 0) {
            Button watch = new Button(activity);
            watch.setText("워치로 다시 보기");
            watch.setEnabled(!CaptureService.active);
            watch.setOnClickListener(v -> { dialog.dismiss(); activity.beginJournal(s, true); });
            pane.addView(watch);
        }
        for (int i=0; i<rows.size(); i++) {
            int index=i;
            Button card = new Button(activity);
            card.setAllCaps(false);
            card.setText(labels[i]);
            card.setOnClickListener(v -> { dialog.dismiss(); card(s, hard, start, rows.get(index)); });
            pane.addView(card);
        }
        dialog.show();
    }

    private void card(GradeJournal.Session s, boolean hard, int start, GradeJournal.Row row) {
        ScrollView scroll = new ScrollView(activity);
        TextView body = new TextView(activity);
        int inset = Math.round(20 * activity.getResources().getDisplayMetrics().density);
        body.setPadding(inset, inset, inset, inset);
        body.setTextSize(18);
        body.setTextIsSelectable(true);
        body.setText(row.question);
        scroll.addView(body);
        AlertDialog dialog = new AlertDialog.Builder(activity)
                .setTitle("질문 · " + AnkiStudyService.RATING_NAMES[row.ease])
                .setView(scroll).setPositiveButton("정답 보기", null)
                .setNeutralButton("목록", (d,w) -> browse(s, hard, start)).setNegativeButton("닫기", null).create();
        dialog.setOnShowListener(d -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            boolean showAnswer = v.getTag() == null;
            v.setTag(showAnswer ? Boolean.TRUE : null);
            dialog.setTitle(showAnswer ? "정답" : "질문");
            body.setText(showAnswer ? row.answer : row.question);
            scroll.scrollTo(0, 0);
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setText(showAnswer ? "질문 보기" : "정답 보기");
        }));
        dialog.show();
    }
}
