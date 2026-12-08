package io.github.wristscreen.phone;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;

/** Synchronous calls to AnkiDroid's FlashCardsContract. Call from the study worker. */
final class AnkiReviewApi {
    static final String AUTHORITY = "com.ichi2.anki.flashcards";
    static final String PERMISSION = "com.ichi2.anki.permission.READ_WRITE_DATABASE";
    static final int MAX_PENDING = 32;
    private static final long MAX_BATCH_HTML_CHARS = 4L * 1024 * 1024;
    private static final Uri ROOT = Uri.parse("content://" + AUTHORITY);
    private static final Uri DECKS = Uri.withAppendedPath(ROOT, "decks");
    private static final Uri SELECTED = Uri.withAppendedPath(ROOT, "selected_deck");
    private static final Uri SCHEDULE = Uri.withAppendedPath(ROOT, "schedule");
    private static final Uri CARDS = Uri.withAppendedPath(ROOT, "cards");
    private static final String[] BASIC_CARD = {"_id", "note_id", "ord", "reps", "question_simple", "answer_pure"};
    private static final String[] FULL_CARD = {"_id", "note_id", "ord", "reps", "question_simple", "answer_pure",
            "deck_id", "original_deck_id", "queue", "due", "original_due"};
    private static final String[] FILTERED_PROGRESS = {"_id", "reps", "deck_id", "original_deck_id", "queue", "due", "original_due"};
    private static final String UNCERTAIN = "평가가 저장됐는지 확인할 수 없습니다. AnkiDroid에서 기록을 확인하세요.";
    static final String FILTERED_UNCERTAIN = "필터 덱은 미리보기 평가 후에도 복습 횟수가 그대로일 수 있습니다. "
            + "이번 평가의 반영 여부는 확인할 수 없습니다. AnkiDroid에서 카드 정보를 확인하세요.";
    private static final String STALE = "AnkiDroid의 카드 상태가 바뀌었습니다. 복습을 다시 시작하세요.";

    /** The provider update was never invoked. */
    static final class GradeRejectedException extends IllegalStateException {
        private GradeRejectedException(String message, RuntimeException cause) { super(message, cause); }
    }

    static final class GradeResult {
        final long repetitions;
        final boolean filteredPreview;

        private GradeResult(long repetitions, boolean filteredPreview) {
            this.repetitions = repetitions;
            this.filteredPreview = filteredPreview;
        }
    }

    static final class Deck {
        final long id;
        final String name;

        Deck(long id, String name) {
            this.id = id;
            this.name = name;
        }

        @Override public String toString() { return name; }
    }

    static final class Card {
        final long noteId;
        final int ordinal;
        final int buttonCount;
        final String questionHtml;
        final String answerHtml;
        final long deckId;
        final long cardId;
        final long repetitions;
        private final ScheduleState state;

        private Card(long deckId, Scheduled scheduled, long cardId, long repetitions,
                     String questionHtml, String answerHtml, ScheduleState state) {
            this.deckId = deckId;
            this.noteId = scheduled.noteId;
            this.ordinal = scheduled.ordinal;
            this.buttonCount = scheduled.buttons;
            this.cardId = cardId;
            this.repetitions = repetitions;
            this.questionHtml = questionHtml;
            this.answerHtml = answerHtml;
            this.state = state;
        }

        String recoveryRevision() { return state == null ? "" : state.revision(); }

        private long htmlChars() {
            return (questionHtml == null ? 0L : (long) questionHtml.length())
                    + (answerHtml == null ? 0 : answerHtml.length());
        }

        boolean sameRevision(Card other) {
            return other != null && deckId == other.deckId && cardId == other.cardId
                    && noteId == other.noteId && ordinal == other.ordinal
                    && repetitions == other.repetitions && buttonCount == other.buttonCount
                    && recoveryRevision().equals(other.recoveryRevision())
                    && Objects.equals(questionHtml, other.questionHtml)
                    && Objects.equals(answerHtml, other.answerHtml);
        }
    }

    private static final class ScheduleState {
        final long deck, home, queue, due, originalDue;

        ScheduleState(Cursor cursor) {
            deck = number(cursor, "deck_id");
            home = number(cursor, "original_deck_id");
            queue = number(cursor, "queue");
            due = number(cursor, "due");
            originalDue = number(cursor, "original_due");
        }

        String revision() { return deck + "/" + home + "/" + queue + "/" + due + "/" + originalDue; }

        static ScheduleState readIfAvailable(Cursor cursor) {
            for (int i = 2; i < FILTERED_PROGRESS.length; i++) {
                int column = cursor.getColumnIndex(FILTERED_PROGRESS[i]);
                if (column < 0 || cursor.isNull(column)) return null;
            }
            return new ScheduleState(cursor);
        }

        boolean previewAdvancedTo(ScheduleState after) {
            // Preview ratings either schedule a repeat in queue 4 or restore the original deck.
            // In the latter case Anki restores originalDue when nonzero, then clears it.
            if (home <= 0 || (queue != 2 && queue != 4)) return false;
            if (after.deck == home && after.home == 0 && after.originalDue == 0) {
                return after.queue >= 0 && after.queue <= 3 && (originalDue == 0 || after.due == originalDue);
            }
            return after.deck == deck && after.home == home && after.originalDue == originalDue
                    && after.queue == 4 && after.due > 0 && (queue != after.queue || due != after.due);
        }
    }

    private static final class Scheduled {
        final long noteId;
        final int ordinal;
        final int buttons;

        Scheduled(long noteId, int ordinal, int buttons) {
            this.noteId = noteId;
            this.ordinal = ordinal;
            this.buttons = buttons;
        }
    }

    private final ContentResolver resolver;
    private Card pending;
    private boolean extendedState = true;

    AnkiReviewApi(Context context) {
        resolver = context.getContentResolver();
    }

    List<Deck> decks() {
        List<Deck> decks = new ArrayList<>();
        try (Cursor cursor = query(DECKS, new String[]{"deck_id", "deck_name"}, null, null)) {
            int id = cursor.getColumnIndexOrThrow("deck_id");
            int name = cursor.getColumnIndexOrThrow("deck_name");
            while (cursor.moveToNext()) {
                if (cursor.isNull(id) || cursor.isNull(name)) throw new IllegalStateException("AnkiDroid의 덱 정보를 읽을 수 없습니다.");
                decks.add(new Deck(cursor.getLong(id), cursor.getString(name)));
            }
        }
        return decks;
    }

    synchronized void selectDeck(long id) {
        if (id <= 0) throw new IllegalArgumentException("덱 번호가 올바르지 않습니다.");
        pending = null;
        if (selectedDeck() == id) return;
        ContentValues selection = new ContentValues(1);
        selection.put("deck_id", id);
        if (update(SELECTED, selection, "AnkiDroid에서 덱을 선택할 수 없습니다.") != 1
                || selectedDeck() != id) {
            throw new IllegalStateException("선택한 덱이 AnkiDroid에 있는지 확인하세요.");
        }
    }

    synchronized Card next(long deckId) {
        pending = null;
        requireSelected(deckId);
        Scheduled scheduled = scheduled();
        if (scheduled == null) return null;
        pending = readCard(deckId, scheduled);
        return pending;
    }

    /** Re-read an interrupted presentation without selecting a deck or authorizing a grade. */
    synchronized Card restoreCard(long deckId, long noteId, int ordinal) {
        if (noteId <= 0 || ordinal < 0) throw new IllegalArgumentException(STALE);
        requireSelected(deckId);
        return readCard(deckId, new Scheduled(noteId, ordinal, 4));
    }

    /** Peek at a candidate without advancing the scheduler or replacing the gradeable head. */
    synchronized Card previewAfter(Card graded) {
        if (graded == null || graded != pending) return null;
        return previewNext(Collections.singletonList(graded));
    }

    /** Read the next candidate only while the current provider queue still starts with this exact prefix. */
    synchronized Card previewNext(List<Card> staged) {
        return previewNext(staged, false);
    }

    synchronized Card previewNext(List<Card> staged, boolean manual) {
        if (staged.isEmpty() || (!manual && staged.size() >= MAX_PENDING) || pending == null
                || !pending.sameRevision(staged.get(0))) return null;
        long deck = pending.deckId;
        requireSelected(deck);
        // fetchLimit is an upper bound. AnkiDroid can return fewer rows and may reorder after
        // any real answer. These are presentation candidates, never authorization to write.
        HashSet<Long> notes = new HashSet<>();
        long retainedChars = 0;
        try (Cursor cursor = scheduleCursor(staged.size() + 1)) {
            for (Card card : staged) {
                if (card == null || card.deckId != deck || !cursor.moveToNext()) return null;
                Scheduled row = scheduledRow(cursor);
                if (row.noteId != card.noteId || row.ordinal != card.ordinal
                        || row.buttons != card.buttonCount || !notes.add(card.noteId)) return null;
                retainedChars += card.htmlChars();
                if (retainedChars >= MAX_BATCH_HTML_CHARS) return null;
            }
            if (!cursor.moveToNext()) return null;
            Scheduled next = scheduledRow(cursor);
            // Do not skip a sibling to propose the card beyond it. The user may keep siblings
            // enabled, or the previous grade may bury it. Only the next real head resolves this.
            if (notes.contains(next.noteId) || next.buttons != 4) return null;
            Card candidate = readCard(deck, next);
            return candidate.htmlChars() <= MAX_BATCH_HTML_CHARS - retainedChars ? candidate : null;
        }
    }

    private Card readCard(long deckId, Scheduled scheduled) {
        // Current AnkiDroid schedulers expose four grades in this order. Older two-/three-button
        // schedules have different label mappings. Never submit a guessed ease value.
        if (scheduled.buttons != 4) {
            throw new IllegalStateException("현재 AnkiDroid 일정의 평가 버튼을 지원하지 않습니다. AnkiDroid를 업데이트하세요.");
        }
        try (Cursor cursor = openScheduledCard(cardUri(scheduled.noteId, scheduled.ordinal))) {
            if (!cursor.moveToFirst()) throw new IllegalStateException(STALE);
            long cardId = number(cursor, "_id");
            long reps = number(cursor, "reps");
            if (cardId <= 0 || reps < 0 || number(cursor, "note_id") != scheduled.noteId
                    || number(cursor, "ord") != scheduled.ordinal) {
                throw new IllegalStateException(STALE);
            }
            return new Card(deckId, scheduled, cardId, reps,
                    cursor.getString(cursor.getColumnIndexOrThrow("question_simple")),
                    cursor.getString(cursor.getColumnIndexOrThrow("answer_pure")),
                    ScheduleState.readIfAvailable(cursor));
        }
    }

    private Cursor openScheduledCard(Uri uri) {
        if (extendedState) {
            try {
                return query(uri, FULL_CARD, null, null);
            } catch (IllegalStateException error) {
                if (!unknownProjection(error)) throw error;
                // Some providers support the basic reps counter but lack raw scheduler fields.
                extendedState = false;
            }
        }
        return queryCard(uri, BASIC_CARD);
    }

    synchronized GradeResult answer(Card card, int ease, long elapsedMs) {
        boolean filtered;
        Boolean ratedBefore;
        try {
            if (card == null || card != pending) throw new IllegalStateException(STALE);
            if (ease < 1 || ease > card.buttonCount || elapsedMs < 0) {
                throw new IllegalArgumentException("카드 평가 값이 올바르지 않습니다.");
            }
            // Once submitted, a Binder failure can leave the write outcome unknown.
            pending = null;
            requireSelected(card.deckId);
            Scheduled head = scheduled();
            if (head == null || head.noteId != card.noteId || head.ordinal != card.ordinal
                    || head.buttons != card.buttonCount || !card.sameRevision(readCard(card.deckId, head))) {
                throw new IllegalStateException(STALE);
            }
            filtered = card.state != null && card.state.home > 0;
            ratedBefore = filtered ? ratedToday(card.cardId, ease) : null;
        } catch (SecurityException denied) {
            throw new GradeRejectedException("AnkiDroid 데이터 접근 권한을 확인하세요.", denied);
        } catch (RuntimeException rejected) {
            throw new GradeRejectedException(rejected.getMessage(), rejected);
        }
        ContentValues values = new ContentValues(4);
        values.put("note_id", card.noteId);
        values.put("ord", card.ordinal);
        values.put("answer_ease", ease);
        values.put("time_taken", elapsedMs);
        final String uncertain = filtered ? FILTERED_UNCERTAIN : UNCERTAIN;
        // The provider can swallow a scheduler exception and still return 1. Inspect the target
        // card, since the scheduler can legitimately return the same card after a successful grade.
        try {
            if (update(SCHEDULE, values, uncertain) == 1) {
                if (!filtered) {
                    long after = latestRepetitions(card.noteId, card.ordinal, card.cardId);
                    if (after == card.repetitions + 1) return new GradeResult(after, false);
                } else {
                    GradeResult result = verifyFiltered(card, ease, ratedBefore);
                    if (result != null) return result;
                }
            }
        } catch (RuntimeException error) {
            throw new IllegalStateException(uncertain, error);
        }
        throw new IllegalStateException(uncertain);
    }

    private GradeResult verifyFiltered(Card card, int ease, Boolean ratedBefore) {
        boolean advanced;
        try (Cursor cursor = queryCard(cardUri(card.noteId, card.ordinal), FILTERED_PROGRESS)) {
            if (!cursor.moveToFirst() || number(cursor, "_id") != card.cardId) return null;
            long after = number(cursor, "reps");
            if (after == card.repetitions + 1) return new GradeResult(after, false);
            if (after != card.repetitions) return null;
            ScheduleState state = ScheduleState.readIfAvailable(cursor);
            advanced = state != null && card.state.previewAdvancedTo(state);
        }
        Boolean ratedAfter = ratedToday(card.cardId, ease);
        if (Boolean.FALSE.equals(ratedAfter)) return null;
        // e.g. a quick repeated preview rating can produce the same due second. An existing
        // matching review earlier today cannot establish that this particular grade was recorded.
        if (advanced || (Boolean.FALSE.equals(ratedBefore) && Boolean.TRUE.equals(ratedAfter))) {
            return new GradeResult(card.repetitions, true);
        }
        return null;
    }

    private Boolean ratedToday(long cardId, int ease) {
        try (Cursor cursor = query(CARDS, new String[]{"_id"}, "cid:" + cardId + " rated:1:" + ease, null)) {
            return cursor.moveToFirst() && number(cursor, "_id") == cardId;
        } catch (IllegalStateException unavailable) {
            return null;
        }
    }

    long latestRepetitions(long noteId, int ordinal, long expectedCardId) {
        try (Cursor cursor = queryCard(cardUri(noteId, ordinal), new String[]{"_id", "reps"})) {
            if (!cursor.moveToFirst() || number(cursor, "_id") != expectedCardId) return -1;
            return number(cursor, "reps");
        }
    }

    private long selectedDeck() {
        try (Cursor cursor = query(SELECTED, new String[]{"deck_id"}, null, null)) {
            return cursor.moveToFirst() ? number(cursor, "deck_id") : -1;
        }
    }

    private void requireSelected(long id) {
        if (id <= 0 || selectedDeck() != id) {
            throw new IllegalStateException("AnkiDroid에서 선택된 덱이 바뀌었습니다. 덱을 다시 선택하세요.");
        }
    }

    private Scheduled scheduled() {
        try (Cursor cursor = scheduleCursor(1)) {
            return cursor.moveToFirst() ? scheduledRow(cursor) : null;
        }
    }

    private Cursor scheduleCursor(int limit) {
        // Use the explicitly selected deck. Passing a temporary deckID on every query makes the
        // provider switch decks and restore the old deck, which can reset the scheduler's queue.
        return query(SCHEDULE, new String[]{"note_id", "ord", "button_count"},
                "limit=?", new String[]{String.valueOf(limit)});
    }

    private Scheduled scheduledRow(Cursor cursor) {
        long id = number(cursor, "note_id");
        int ordinal = cursor.getInt(cursor.getColumnIndexOrThrow("ord"));
        int buttons = cursor.getInt(cursor.getColumnIndexOrThrow("button_count"));
        if (id <= 0 || ordinal < 0) throw new IllegalStateException(STALE);
        return new Scheduled(id, ordinal, buttons);
    }

    private static long number(Cursor cursor, String name) {
        int column = cursor.getColumnIndexOrThrow(name);
        if (cursor.isNull(column)) throw new IllegalStateException("AnkiDroid 카드 정보를 확인할 수 없습니다.");
        return cursor.getLong(column);
    }

    private static Uri cardUri(long noteId, int ordinal) {
        return ROOT.buildUpon().appendPath("notes").appendPath(Long.toString(noteId))
                .appendPath("cards").appendPath(Integer.toString(ordinal)).build();
    }

    private Cursor queryCard(Uri uri, String[] columns) {
        try {
            return query(uri, columns, null, null);
        } catch (IllegalStateException e) {
            if (unknownProjection(e)) {
                throw new IllegalStateException("카드 정보를 읽을 수 없습니다. AnkiDroid를 최신 버전으로 업데이트한 뒤 덱을 다시 여세요.", e);
            }
            throw e;
        }
    }

    private static boolean unknownProjection(IllegalStateException error) {
        return error.getCause() instanceof UnsupportedOperationException
                || error.getCause() instanceof IllegalArgumentException;
    }

    private Cursor query(Uri uri, String[] columns, String selection, String[] args) {
        Cursor cursor;
        try {
            cursor = resolver.query(uri, columns, selection, args, null);
        } catch (SecurityException denied) {
            throw denied;
        } catch (RuntimeException failure) {
            throw new IllegalStateException("AnkiDroid 데이터를 읽을 수 없습니다. AnkiDroid에서 덱을 먼저 여세요.", failure);
        }
        if (cursor == null) throw new IllegalStateException("AnkiDroid를 설치하고 한 번 실행한 뒤 다시 시도하세요.");
        return cursor;
    }

    private int update(Uri uri, ContentValues values, String failureMessage) {
        try {
            return resolver.update(uri, values, null, null);
        } catch (SecurityException denied) {
            throw denied;
        } catch (RuntimeException failure) {
            throw new IllegalStateException(failureMessage, failure);
        }
    }
}
