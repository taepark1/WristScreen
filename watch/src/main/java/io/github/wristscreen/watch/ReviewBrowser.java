package io.github.wristscreen.watch;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.view.Gravity;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.function.IntConsumer;

import io.github.wristscreen.shared.Wire;

/** A read-only snapshot of one server page. No study actions or card tokens enter this view. */
final class ReviewBrowser extends FrameLayout {
    final int kind;
    private final IntConsumer request;
    private final Runnable close;
    private final ScrollView scroll;
    private final LinearLayout column;
    private Wire.ReviewPage currentPage;
    private int offset;
    private boolean detail;
    private int listPosition;

    ReviewBrowser(Context context, int kind, IntConsumer request, Runnable close) {
        super(context);
        this.kind = kind;
        this.request = request;
        this.close = close;
        setClickable(true);
        setBackgroundColor(Color.BLACK);
        setAccessibilityPaneTitle(title());
        scroll = new ScrollView(context);
        addView(scroll, new LayoutParams(-1, -1, Gravity.CENTER));
        column = new LinearLayout(context);
        column.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(column);
    }

    @Override protected void onMeasure(int widthSpec, int heightSpec) {
        int w = MeasureSpec.getSize(widthSpec);
        int h = MeasureSpec.getSize(heightSpec);
        int span = Math.round(Math.min(w, h) * .70f);
        LayoutParams limits = (LayoutParams) scroll.getLayoutParams();
        boolean round = getResources().getConfiguration().isScreenRound();
        limits.width = round ? span : w;
        limits.height = round ? span : h;
        super.onMeasure(widthSpec, heightSpec);
    }

    private String title() {
        return kind == Wire.LIST_PENDING ? "저장 대기" : "어려운 카드";
    }

    private void reset() {
        column.removeAllViews();
        scroll.scrollTo(0, 0);
    }

    private void label(String text, float sp, boolean heading) {
        TextView v = new TextView(getContext());
        v.setGravity(Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        v.setTextColor(heading ? 0xff9aebd3 : Color.WHITE);
        v.setTextSize(sp);
        v.setText(text);
        v.setAccessibilityHeading(heading);
        if (heading) v.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        column.addView(v);
    }

    private void action(String text, Runnable click) {
        Button b = new Button(getContext());
        b.setAllCaps(false);
        b.setTextSize(14);
        b.setText(text);
        b.setOnClickListener(v -> { if (b.getParent() == column) click.run(); });
        column.addView(b, new LinearLayout.LayoutParams(-1, -2));
    }

    void loading(int value) {
        offset = value;
        detail = false;
        currentPage = null;
        listPosition = 0;
        reset();
        label(title(), 17, true);
        label("휴대폰에서 불러오는 중…", 14, false);
        action("닫기", close);
    }

    void unavailable() {
        reset();
        label(title(), 17, true);
        label("목록을 불러오지 못했어요.", 14, false);
        action("다시 불러오기", () -> request.accept(offset));
        action("닫기", close);
    }

    void show(Wire.ReviewPage page) {
        if (page.total < 0) {
            unavailable();
            return;
        }
        currentPage = page;
        detail = false;
        reset();
        label(title() + " " + page.total + "장", 17, true);
        if (page.total == 0) label(kind == Wire.LIST_PENDING ? "저장 대기 중인 평가가 없어요."
                : "다시 또는 어려움으로 평가한 카드가 없어요.", 14, false);
        if (page.total > 0 && page.items.isEmpty()) {
            action("첫 페이지", () -> request.accept(0));
        }
        for (Wire.ReviewItem item : page.items) {
            String question = item.question.replaceAll("\\s+", " ").trim();
            if (question.codePointCount(0, question.length()) > 48) {
                question = question.substring(0, question.offsetByCodePoints(0, 48)) + "…";
            }
            action(StudyTextScreen.easeLabel(item.ease) + " · " + question, () -> showDetail(item));
        }
        if (offset > 0) action("이전 페이지", () -> request.accept(Math.max(0, offset - Wire.PAGE_SIZE)));
        if ((long) offset + Wire.PAGE_SIZE < page.total) action("다음 페이지", () -> request.accept(offset + Wire.PAGE_SIZE));
        action("새로 고침", () -> request.accept(offset));
        action("닫기", close);
    }

    private void showDetail(Wire.ReviewItem item) {
        detail = true;
        listPosition = scroll.getScrollY();
        reset();
        label(StudyTextScreen.easeLabel(item.ease) + " · 질문", 15, true);
        label(item.question, CardFont.read(getContext()), false);
        label("정답", 15, true);
        label(item.answer, CardFont.read(getContext()), false);
        action("목록으로", this::back);
    }

    void back() {
        if (!detail || currentPage == null) {
            close.run();
            return;
        }
        int position = listPosition;
        show(currentPage);
        scroll.post(() -> { if (!detail) scroll.scrollTo(0, position); });
    }
}
