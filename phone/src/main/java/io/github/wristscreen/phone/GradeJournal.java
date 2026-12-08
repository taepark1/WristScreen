package io.github.wristscreen.phone;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.DatabaseUtils;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.DateFormat;
import java.util.Arrays;
import java.util.Date;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** App-private study state and receipts. Plain card text is retained only for the latest session. */
final class GradeJournal extends SQLiteOpenHelper {
    static final int STAGED = 0, WRITING = 1, SAVED = 2, REJECTED = 3, UNKNOWN = 4, CANCELED = 5, REDO = 6;
    static final int QUESTION = 0, ANSWER = 1, CHECKPOINT = 2, FORECAST = 3;
    static final String WAITING = "평가 선택 · AnkiDroid 저장 대기";
    static final String INTERRUPTED = "저장 요청 중 앱 종료 · 결과 미확인 · AnkiDroid의 기록을 확인하세요.";
    static final String STORE_FAILURE = "휴대폰의 평가 기록을 열 수 없습니다. 저장 공간을 확인하세요.";
    private static final String TABLE = "grades";
    private final Context app;

    GradeJournal(Context app) {
        super(app, "study-grades.db", null, 3);
        this.app = app;
    }

    @Override public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE grades (id INTEGER PRIMARY KEY AUTOINCREMENT, deck INTEGER NOT NULL,"
                + "card INTEGER NOT NULL, note INTEGER NOT NULL, ord INTEGER NOT NULL, reps INTEGER NOT NULL,"
                + "ease INTEGER NOT NULL, elapsed INTEGER NOT NULL, fingerprint BLOB, phase INTEGER NOT NULL,"
                + "updated INTEGER NOT NULL, after_reps INTEGER, detail TEXT NOT NULL,"
                + "event INTEGER NOT NULL DEFAULT 0)");
        addSessions(db);
    }

    @Override public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        if (oldVersion < 1 || oldVersion > 2 || newVersion != 3) throw new IllegalStateException(STORE_FAILURE);
        if (oldVersion == 1) {
            db.execSQL("ALTER TABLE grades ADD COLUMN event INTEGER NOT NULL DEFAULT 0");
            db.execSQL("UPDATE grades SET event=id");
        }
        addSessions(db);
    }

    private static void addSessions(SQLiteDatabase db) {
        db.execSQL("ALTER TABLE grades ADD COLUMN session INTEGER NOT NULL DEFAULT 0");
        db.execSQL("ALTER TABLE grades ADD COLUMN question TEXT");
        db.execSQL("ALTER TABLE grades ADD COLUMN answer TEXT");
        db.execSQL("ALTER TABLE grades ADD COLUMN remaining INTEGER NOT NULL DEFAULT 0");
        db.execSQL("CREATE INDEX grades_session_card ON grades(session,card,id)");
        db.execSQL("CREATE INDEX grades_session_order ON grades(session,id)");
        db.execSQL("CREATE INDEX grades_phase ON grades(phase,id)");
        db.execSQL("CREATE INDEX grades_event ON grades(event)");
        db.execSQL("CREATE TABLE study_session(id INTEGER PRIMARY KEY AUTOINCREMENT,deck INTEGER NOT NULL,"
                + "address TEXT NOT NULL,seconds INTEGER NOT NULL,undo_question INTEGER NOT NULL,active INTEGER NOT NULL,"
                + "paused INTEGER NOT NULL DEFAULT 0,face INTEGER NOT NULL DEFAULT 3,elapsed INTEGER NOT NULL DEFAULT 0,"
                + "card INTEGER NOT NULL DEFAULT 0,note INTEGER NOT NULL DEFAULT 0,ord INTEGER NOT NULL DEFAULT 0,"
                + "reps INTEGER NOT NULL DEFAULT 0,fingerprint BLOB,after_save INTEGER NOT NULL DEFAULT 0)");
    }

    @Override public void onOpen(SQLiteDatabase db) {
        // A previous process could have stopped on either side of its Binder write. Never replay it.
        db.beginTransaction();
        try {
            Row writing = find(db, "phase=1", null, "id ASC");
            if (writing != null) {
                String detail = cancelLater(db, writing.id, INTERRUPTED);
                db.update(TABLE, changes(db, UNKNOWN, detail, -1), "phase=1", null);
                invalidateSession(db, writing.session);
                prune(db);
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    static final class Row {
        final long id, deck, card, note, reps, elapsed, updated, after, session, remaining;
        final int ord, ease, phase;
        final byte[] fingerprint;
        final String detail, question, answer;

        Row(Cursor c) {
            id = c.getLong(0); deck = c.getLong(1); card = c.getLong(2); note = c.getLong(3);
            ord = c.getInt(4); reps = c.getLong(5); ease = c.getInt(6); elapsed = c.getLong(7);
            fingerprint = c.getBlob(8); phase = c.getInt(9); updated = c.getLong(10);
            after = c.isNull(11) ? -1 : c.getLong(11); detail = c.getString(12);
            session = c.getLong(14); question = c.getString(15); answer = c.getString(16);
            remaining = c.getLong(17);
        }

        boolean matches(AnkiReviewApi.Card live) {
            return live != null && live.deckId == deck && live.cardId == card && live.noteId == note
                    && live.ordinal == ord && live.repetitions == reps && live.buttonCount == 4
                    && Arrays.equals(fingerprint, digest(live));
        }

        String describe(Context c) {
            java.text.DateFormat day = android.text.format.DateFormat.getMediumDateFormat(c);
            Date time = new Date(updated);
            String count = Long.toString(reps);
            if (after >= 0) count += " → " + after;
            else if (phase == UNKNOWN) count += " → 확인 불가";
            return detail + "\n" + day.format(time) + " " + DateFormat.getTimeInstance().format(time)
                    + " · " + AnkiStudyService.RATING_NAMES[ease] + " · 카드 " + card + " · 덱 " + deck
                    + " · 복습 횟수 " + count;
        }
    }

    static final class Session {
        final long id, deck, card, note, reps, elapsed;
        final int seconds, face, ordinal, lastEase;
        final String address;
        final boolean active, paused, undoToQuestion, afterSave;
        final List<Row> staged, redo;
        private final byte[] fingerprint;

        private Session(Cursor c, int lastEase, List<Row> staged, List<Row> redo) {
            id = c.getLong(0); deck = c.getLong(1); address = c.getString(2); seconds = c.getInt(3);
            undoToQuestion = c.getInt(4) != 0; active = c.getInt(5) != 0; paused = c.getInt(6) != 0;
            face = c.getInt(7); elapsed = c.getLong(8); card = c.getLong(9); note = c.getLong(10);
            ordinal = c.getInt(11); reps = c.getLong(12); fingerprint = c.getBlob(13); afterSave = c.getInt(14) != 0;
            this.lastEase = lastEase; this.staged = staged; this.redo = redo;
        }

        boolean matches(AnkiReviewApi.Card live) {
            return live != null && live.deckId == deck && live.cardId == card && live.noteId == note
                    && live.ordinal == ordinal && live.repetitions == reps && live.buttonCount == 4
                    && Arrays.equals(fingerprint, digest(live));
        }
    }

    private static String[] args(long value) { return new String[]{Long.toString(value)}; }

    private static long latestSessionId(SQLiteDatabase db, boolean activeOnly) {
        String filter = activeOnly ? " WHERE active=1" : "";
        return DatabaseUtils.longForQuery(db, "SELECT coalesce(max(id),0) FROM study_session" + filter, null);
    }

    private static List<Row> list(Cursor cursor) {
        try (Cursor c = cursor) {
            ArrayList<Row> rows = new ArrayList<>();
            while (c.moveToNext()) rows.add(new Row(c));
            return Collections.unmodifiableList(rows);
        }
    }

    private static Session readSession(SQLiteDatabase db, boolean includeRows) {
        try (Cursor c = db.query("study_session", null, null, null, null, null, "id DESC", "1")) {
            if (!c.moveToFirst()) return null;
            String[] id = args(c.getLong(0));
            int lastEase = (int) DatabaseUtils.longForQuery(db,
                    "SELECT coalesce((SELECT ease FROM grades WHERE session=? AND phase IN (0,1,2) ORDER BY id DESC LIMIT 1),0)", id);
            List<Row> staged = Collections.emptyList(), redo = Collections.emptyList();
            if (includeRows) {
                staged = list(db.query(TABLE, null, "session=? AND phase=0", id, null, null, "id ASC"));
                redo = list(db.query(TABLE, null, "session=? AND phase=6", id, null, null, "event DESC,id DESC"));
            }
            return new Session(c, lastEase, staged, redo);
        }
    }

    synchronized Session session() { return readSession(getWritableDatabase(), true); }

    synchronized Session sessionSummary() { return readSession(getWritableDatabase(), false); }

    synchronized Session beginSession(long deck, String address, int seconds, boolean undoToQuestion) {
        if (deck <= 0 || address == null || address.isEmpty() || seconds < 0) {
            throw new IllegalArgumentException("복습 세션 정보가 올바르지 않습니다.");
        }
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            Session old = readSession(db, false);
            if (old != null && old.active && old.seconds == 0) {
                if (old.deck != deck || !old.address.equalsIgnoreCase(address) || seconds != 0) {
                    throw new IllegalStateException("진행 중인 수동 복습을 이어 하거나 휴대폰에서 먼저 종료하세요.");
                }
                db.setTransactionSuccessful();
                return readSession(db, true);
            }
            if (DatabaseUtils.queryNumEntries(db, TABLE, "phase IN (0,1)", null) != 0) {
                throw new IllegalStateException("휴대폰에서 이전 미완료 평가를 먼저 확인하세요.");
            }
            // Keep anonymous legacy receipts across sessions. Release all previous-session card text.
            db.delete(TABLE, "phase=6", null);
            db.execSQL("UPDATE grades SET session=0,question=NULL,answer=NULL,fingerprint=NULL WHERE session!=0");
            db.delete("study_session", null, null);
            ContentValues values = new ContentValues();
            values.put("deck", deck); values.put("address", address); values.put("seconds", seconds);
            values.put("undo_question", undoToQuestion); values.put("active", 1);
            db.insertOrThrow("study_session", null, values);
            prune(db);
            Session result = readSession(db, false);
            db.setTransactionSuccessful();
            return result;
        } finally {
            db.endTransaction();
        }
    }

    private static ContentValues viewValues(int face, long elapsed) {
        ContentValues v = new ContentValues();
        v.put("face", face); v.put("elapsed", Math.max(0, elapsed)); v.put("after_save", 0);
        v.put("card", 0); v.put("note", 0); v.put("ord", 0); v.put("reps", 0); v.putNull("fingerprint");
        return v;
    }

    private static void writeView(SQLiteDatabase db, long id, int face, long elapsed, AnkiReviewApi.Card card) {
        ContentValues values = viewValues(face, elapsed);
        if (card != null) {
            values.put("card", card.cardId); values.put("note", card.noteId); values.put("ord", card.ordinal);
            values.put("reps", card.repetitions); values.put("fingerprint", digest(card));
        }
        db.update("study_session", values, "id=? AND active=1", args(id));
    }

    synchronized void remember(long sessionId, AnkiReviewApi.Card current, int face, long elapsed, boolean paused) {
        if (face < QUESTION || face > FORECAST || (current == null && (face == QUESTION || face == ANSWER))) {
            throw new IllegalArgumentException("복습 화면 위치가 올바르지 않습니다.");
        }
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            if (sessionId > 0 && sessionId == latestSessionId(db, true)) {
                if (current != null && current.deckId != DatabaseUtils.longForQuery(db,
                        "SELECT deck FROM study_session WHERE id=?", args(sessionId))) {
                    throw new IllegalStateException("복습 덱이 바뀌었습니다.");
                }
                writeView(db, sessionId, face, elapsed, current);
                setPaused(sessionId, paused);
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    synchronized void setPaused(long sessionId, boolean paused) {
        ContentValues values = new ContentValues();
        values.put("paused", paused);
        getWritableDatabase().update("study_session", values, "id=? AND active=1", args(sessionId));
    }

    synchronized void remaining(long rowId, long milliseconds) {
        ContentValues v = new ContentValues();
        v.put("remaining", Math.max(0, milliseconds));
        getWritableDatabase().update(TABLE, v, "id=? AND phase=0", args(rowId));
    }

    private static void deleteRedo(SQLiteDatabase db, long sessionId) {
        db.delete(TABLE, "session=? AND phase=6", args(sessionId));
    }

    synchronized void clearRedo(long sessionId) { deleteRedo(getWritableDatabase(), sessionId); }

    synchronized boolean redoTail(long rowId, long expectedPreviousId) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            long session = latestSessionId(db, true);
            if (session == 0 || DatabaseUtils.queryNumEntries(db, TABLE, "phase=1", null) != 0) return false;
            Row undone = find(db, "session=? AND phase=6", args(session), "event DESC,id DESC");
            if (undone == null || undone.id != rowId) return false;
            Row previous = find(db, "phase=0", null, "id DESC");
            if (previous == null ? expectedPreviousId != 0
                    : previous.id != expectedPreviousId || previous.session != session || previous.id >= rowId) return false;
            ContentValues change = changes(db, STAGED, WAITING, -1);
            change.put("remaining", DatabaseUtils.longForQuery(db, "SELECT seconds*1000 FROM study_session WHERE id=?", args(session)));
            if (db.update(TABLE, change, "id=? AND phase=6", args(rowId)) != 1) return false;
            writeView(db, session, FORECAST, 0, null);
            db.setTransactionSuccessful();
            return true;
        } finally {
            db.endTransaction();
        }
    }

    private static void invalidateSession(SQLiteDatabase db, long id) {
        if (id == 0) return;
        deleteRedo(db, id);
        ContentValues values = viewValues(FORECAST, 0);
        values.put("active", 0); values.put("paused", 0);
        db.update("study_session", values, "id=?", args(id));
    }

    synchronized void endSession(long id) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            if (id != 0 && id == latestSessionId(db, true)) {
                if (DatabaseUtils.queryNumEntries(db, TABLE, "session=? AND phase IN (0,1)", args(id)) != 0) {
                    throw new IllegalStateException("미완료 평가를 저장하거나 취소한 뒤 종료하세요.");
                }
                invalidateSession(db, id);
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    synchronized boolean discardSession(long id) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            if (id <= 0 || id != latestSessionId(db, true)
                    || DatabaseUtils.queryNumEntries(db, TABLE, "phase=1", null) != 0) return false;
            Row first = find(db, "session=? AND phase=0", args(id), "id ASC");
            if (first != null) {
                String reason = cancelLater(db, first.id, "수동 복습 종료 · 저장 대기 취소");
                db.update(TABLE, changes(db, CANCELED, reason, -1), "id=?", args(first.id));
            }
            invalidateSession(db, id);
            prune(db);
            db.setTransactionSuccessful();
            return true;
        } finally {
            db.endTransaction();
        }
    }

    private static String pageFilter(boolean difficult) {
        if (!difficult) return "g.session=? AND g.phase IN (0,1)";
        // A subsequent Good/Easy for the very same card replaces its earlier Again/Hard.
        // Undoing the new choice exposes its preceding effective grade again.
        return "g.session=? AND g.phase IN (0,1,2) AND g.ease IN (1,2)"
                + " AND NOT EXISTS (SELECT 1 FROM grades n WHERE n.session=g.session AND n.card=g.card"
                + " AND n.phase IN (0,1,2) AND n.id>g.id)";
    }

    synchronized int count(long sessionId, boolean difficult) {
        if (sessionId <= 0) return 0;
        return (int) DatabaseUtils.longForQuery(getWritableDatabase(),
                "SELECT count(*) FROM grades g WHERE " + pageFilter(difficult), args(sessionId));
    }

    synchronized List<Row> page(long sessionId, boolean difficult, int offset, int limit) {
        if (sessionId <= 0 || limit <= 0 || offset < 0) return Collections.emptyList();
        String sql = "SELECT g.* FROM grades g WHERE " + pageFilter(difficult) + " ORDER BY g.id DESC LIMIT ? OFFSET ?";
        String[] args = {Long.toString(sessionId), Integer.toString(Math.min(limit, 32)), Integer.toString(offset)};
        return list(getWritableDatabase().rawQuery(sql, args));
    }

    private static byte[] digest(AnkiReviewApi.Card c) {
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            // Hash each visible side independently to avoid ambiguous boundaries.
            byte[] question = sha.digest(AnkiCardText.extract(c.questionHtml).getBytes(StandardCharsets.UTF_8));
            byte[] answer = sha.digest(AnkiCardText.extract(c.answerHtml).getBytes(StandardCharsets.UTF_8));
            sha.update(question);
            sha.update(answer);
            return sha.digest(c.recoveryRevision().getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException(STORE_FAILURE, failure);
        }
    }

    private static ContentValues changes(SQLiteDatabase db, int phase, String detail, long after) {
        ContentValues values = new ContentValues();
        values.put("phase", phase);
        values.put("updated", System.currentTimeMillis());
        // Oldest-first commits and newest-first undos can both finish in the same millisecond.
        // Keep receipt order independent of insertion order and changes to the phone's clock.
        values.put("event", DatabaseUtils.longForQuery(db, "SELECT coalesce(max(event),0)+1 FROM grades", null));
        values.put("detail", detail);
        if (after < 0) values.putNull("after_reps"); else values.put("after_reps", after);
        if (phase != STAGED && phase != WRITING && phase != REDO) values.putNull("fingerprint");
        if (phase == CANCELED || phase == REJECTED || phase == UNKNOWN) {
            values.putNull("question"); values.putNull("answer");
        }
        return values;
    }

    private static Row find(SQLiteDatabase db, String where, String[] args, String order) {
        try (Cursor c = db.query(TABLE, null, where, args, null, null, order, "1")) {
            return c.moveToFirst() ? new Row(c) : null;
        }
    }

    synchronized Row staged() {
        Row first = find(getWritableDatabase(), "phase IN (0,1)", null, "id ASC");
        return first != null && first.phase == STAGED ? first : null;
    }

    synchronized Row staged(long id) {
        Row first = staged();
        return first != null && first.id == id ? first : null;
    }

    synchronized long stage(AnkiReviewApi.Card c, int ease, long elapsed) {
        return append(c, ease, elapsed, 0);
    }

    /** previousId=0 starts a new batch. A nonzero id must still be the actual staged tail. */
    synchronized long append(AnkiReviewApi.Card c, int ease, long elapsed, long previousId) {
        if (c == null || c.buttonCount != 4 || ease < 1 || ease > c.buttonCount || elapsed < 0 || previousId < 0) {
            throw new IllegalArgumentException("저장하려는 평가 정보가 올바르지 않습니다.");
        }
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            Row tail = find(db, "phase IN (0,1)", null, "id DESC");
            long session = latestSessionId(db, true);
            boolean manual = session > 0 && DatabaseUtils.longForQuery(db, "SELECT seconds FROM study_session WHERE id=?", args(session)) == 0;
            if (previousId == 0 && tail != null) {
                throw new IllegalStateException("휴대폰에서 이전 미완료 평가를 저장하거나 취소하세요.");
            }
            if (previousId != 0) {
                String[] ids = {Long.toString(c.deckId), Long.toString(c.cardId), Long.toString(c.noteId)};
                if (tail == null || tail.id != previousId || tail.phase != STAGED
                        || (!manual && DatabaseUtils.queryNumEntries(db, TABLE, "phase IN (0,1)", null) >= AnkiReviewApi.MAX_PENDING)
                        || DatabaseUtils.queryNumEntries(db, TABLE,
                        "phase=1 OR (phase=0 AND (deck!=? OR card=? OR note=?))", ids) != 0) {
                    throw new IllegalStateException("저장 대기 순서가 바뀌었습니다. 휴대폰에서 평가를 확인하세요.");
                }
            }
            ContentValues v = changes(db, STAGED, WAITING, -1);
            v.put("deck", c.deckId); v.put("card", c.cardId); v.put("note", c.noteId);
            v.put("ord", c.ordinal); v.put("reps", c.repetitions); v.put("ease", ease);
            v.put("elapsed", elapsed); v.put("fingerprint", digest(c));
            if (session != 0) {
                if (DatabaseUtils.longForQuery(db, "SELECT deck FROM study_session WHERE id=?", args(session)) != c.deckId) {
                    throw new IllegalStateException("현재 복습의 덱이 다릅니다.");
                }
                deleteRedo(db, session);
                v.put("session", session);
                v.put("question", AnkiCardText.extract(c.questionHtml));
                v.put("answer", AnkiCardText.extract(c.answerHtml));
                v.put("remaining", DatabaseUtils.longForQuery(db, "SELECT seconds*1000 FROM study_session WHERE id=?", args(session)));
                writeView(db, session, FORECAST, 0, null);
            }
            long id = db.insertOrThrow(TABLE, null, v);
            prune(db);
            db.setTransactionSuccessful();
            return id;
        } finally {
            db.endTransaction();
        }
    }

    synchronized boolean transition(long id, int from, int to, String detail, long after) {
        boolean allowed = (from == STAGED && (to == STAGED || to == WRITING || to == CANCELED || to == REJECTED))
                || (from == WRITING && (to == SAVED || to == UNKNOWN || to == REJECTED));
        if (!allowed) return false;
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            Row head = find(db, "phase IN (0,1)", null, "id ASC");
            if (head == null || head.id != id || head.phase != from) return false;
            if (to == CANCELED || to == REJECTED || to == UNKNOWN) detail = cancelLater(db, id, detail);
            boolean updated = db.update(TABLE, changes(db, to, detail, after), "id=? AND phase=?",
                    new String[]{Long.toString(id), Integer.toString(from)}) == 1;
            if (updated && to == SAVED && head.session != 0) {
                // A crash before the new face is presented must reopen the actual next head.
                // The old forecast and even a no-next-card checkpoint may now be obsolete.
                db.execSQL("UPDATE study_session SET after_save=1 WHERE active=1 AND id=?", new Object[]{head.session});
            }
            if (updated && (to == REJECTED || to == UNKNOWN || to == CANCELED)) invalidateSession(db, head.session);
            if (updated && to != STAGED && to != WRITING) prune(db);
            db.setTransactionSuccessful();
            return updated;
        } finally {
            db.endTransaction();
        }
    }

    /** Undo just the last unsubmitted choice, without invalidating earlier choices. */
    synchronized boolean undoTail(long id, String detail) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            Row tail = find(db, "phase IN (0,1)", null, "id DESC");
            if (tail == null || tail.id != id || tail.phase != STAGED
                    || DatabaseUtils.queryNumEntries(db, TABLE, "phase=1", null) != 0) return false;
            boolean redoable = tail.session != 0 && tail.session == latestSessionId(db, true);
            boolean updated = db.update(TABLE, changes(db, redoable ? REDO : CANCELED, detail, -1), "id=? AND phase=0",
                    new String[]{Long.toString(id)}) == 1;
            if (updated && redoable) {
                boolean question = DatabaseUtils.longForQuery(db, "SELECT undo_question FROM study_session WHERE id=?", args(tail.session)) != 0;
                ContentValues view = viewValues(question ? QUESTION : ANSWER, tail.elapsed);
                view.put("card", tail.card); view.put("note", tail.note); view.put("ord", tail.ord);
                view.put("reps", tail.reps); view.put("fingerprint", tail.fingerprint);
                db.update("study_session", view, "id=?", args(tail.session));
            }
            if (updated) prune(db);
            db.setTransactionSuccessful();
            return updated;
        } finally {
            db.endTransaction();
        }
    }

    /** A different actual scheduler head cannot receive a grade chosen for a preview. */
    synchronized void abandonFrom(long firstId, String detail) {
        transition(firstId, STAGED, REJECTED, detail, -1);
    }

    private static String cancelLater(SQLiteDatabase db, long id, String reason) {
        int removed = db.delete(TABLE, "phase=0 AND id>?", new String[]{Long.toString(id)});
        return removed == 0 ? reason : reason + " · 뒤의 평가 " + removed + "개도 저장 대기에서 취소했습니다.";
    }

    private static void prune(SQLiteDatabase db) {
        db.execSQL("DELETE FROM grades WHERE phase NOT IN (0,1) "
                + "AND NOT (phase IN (2,6) AND session IN (SELECT id FROM study_session)) "
                + "AND id != (SELECT id FROM grades ORDER BY event DESC, id DESC LIMIT 1) "
                + "AND id != COALESCE((SELECT id FROM grades WHERE phase=2 ORDER BY event DESC,id DESC LIMIT 1),0)");
    }

    synchronized AnkiStudyService.SaveInfo snapshot() {
        SQLiteDatabase db = getWritableDatabase();
        Row latest = find(db, null, null, "event DESC,id DESC");
        Row verified = find(db, "phase=2", null, "event DESC,id DESC");
        Row staged = staged();
        int remaining = staged == null ? 0 : (int) DatabaseUtils.queryNumEntries(db, TABLE, "phase=0", null);
        String text = latest == null ? "" : latest.describe(app);
        if (remaining > 1) text += "\n저장 대기 " + remaining + "개 · 첫 카드 " + staged.card + "부터 처리합니다.";
        if (verified != null && latest.id != verified.id) {
            text += "\n\n최근 저장 확인\n" + verified.describe(app);
        }
        return new AnkiStudyService.SaveInfo(text, latest == null ? 0 : latest.card,
                verified == null ? 0 : verified.card, staged == null ? 0 : staged.id,
                staged == null ? 0 : staged.card, staged == null ? 0 : staged.deck,
                latest != null && latest.phase == UNKNOWN, false, remaining);
    }
}
