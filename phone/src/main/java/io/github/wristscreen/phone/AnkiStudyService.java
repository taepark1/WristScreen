package io.github.wristscreen.phone;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import io.github.wristscreen.shared.StudyKeys;
import io.github.wristscreen.shared.Wire;

/** Reviews cards through AnkiDroid while leaving the phone display and keyguard alone. */
public final class AnkiStudyService extends Service {
    static final String STOP = "io.github.wristscreen.phone.STOP_ANKI";
    static final Set<Runnable> statusListeners = new LinkedHashSet<>();
    static boolean active;
    static String status = "";
    private static final String CHANNEL = "anki_study";
    private static final int NOTIFICATION_ID = 2;
    private static final long RECONNECT_MS = 120_000;
    private static final long WORK_AWAKE_MS = 15_000;
    private static final long MAX_CONTINUOUS_WAKE_MS = 120_000;
    private static final long FIRST_ACK_HINT_MS = 8000;
    private static final long UNDO_MS = 8000;
    private static final int REVEAL = 0;
    private static final int RATING_MASK = 0b11110;
    static final String[] RATING_NAMES = {"", "다시", "어려움", "알맞음", "쉬움"};

    static final class SaveInfo {
        final String text;
        final long cardId, verifiedCardId, recoveryId, recoveryCardId, recoveryDeckId;
        final boolean uncertain, busy;
        final int recoveryCount;

        SaveInfo(String text, long cardId, long verifiedCardId, long recoveryId, long recoveryCardId,
                 long recoveryDeckId, boolean uncertain, boolean busy) {
            this(text, cardId, verifiedCardId, recoveryId, recoveryCardId, recoveryDeckId, uncertain, busy,
                    recoveryId == 0 ? 0 : 1);
        }

        SaveInfo(String text, long cardId, long verifiedCardId, long recoveryId, long recoveryCardId,
                 long recoveryDeckId, boolean uncertain, boolean busy, int recoveryCount) {
            this.recoveryCount = recoveryCount;
            this.text = text;
            this.cardId = cardId;
            this.verifiedCardId = verifiedCardId;
            this.recoveryId = recoveryId;
            this.recoveryCardId = recoveryCardId;
            this.recoveryDeckId = recoveryDeckId;
            this.uncertain = uncertain;
            this.busy = busy;
        }

        SaveInfo duringSession(boolean recovering) {
            return new SaveInfo(text, cardId, verifiedCardId, 0, recoveryCardId, recoveryDeckId, uncertain, recovering);
        }
    }

    private static final Handler UI = new Handler(Looper.getMainLooper());
    private static final ExecutorService RECOVERY = Executors.newSingleThreadExecutor();
    private static final AtomicBoolean recoveryBusy = new AtomicBoolean();
    private static volatile SaveInfo cached;
    private static GradeJournal journal;

    static synchronized GradeJournal journal(Context context) {
        if (journal == null) {
            journal = new GradeJournal(context.getApplicationContext());
            GradeJournal first = journal;
            RECOVERY.execute(() -> refreshJournal(first));
        }
        return journal;
    }

    private static void refreshJournal(GradeJournal store) {
        // Serialize read+publish so an older asynchronous first load can't replace a newer receipt.
        synchronized (store) {
            try {
                cached = store.snapshot();
            } catch (RuntimeException failure) {
                Log.w("WristScreen", "Could not read grade journal", failure);
                cached = new SaveInfo(GradeJournal.STORE_FAILURE, 0, 0, 0, 0, 0, false, false);
            }
        }
        UI.post(AnkiStudyService::notifyStatus);
    }

    private static void notifyStatus() {
        for (Runnable changed : new ArrayList<>(statusListeners)) changed.run();
    }

    static SaveInfo saveInfo(Context context) {
        journal(context);
        SaveInfo current = cached;
        if (current == null) return new SaveInfo("", 0, 0, 0, 0, 0, false, true);
        return running != null || recoveryBusy.get() ? current.duringSession(recoveryBusy.get()) : current;
    }

    static void requestRecoverySave(Context context, long expectedId) {
        recover(context, expectedId, true);
    }

    static void discardRecovery(Context context, long expectedId) {
        recover(context, expectedId, false);
    }

    static boolean readOnly() {
        return running != null && running.readOnlySessionId > 0;
    }

    static void discardSession(Context context, long expectedId) {
        if (expectedId <= 0 || running != null || !recoveryBusy.compareAndSet(false, true)) return;
        GradeJournal store = journal(context.getApplicationContext());
        UI.post(AnkiStudyService::notifyStatus);
        RECOVERY.execute(() -> {
            try {
                store.discardSession(expectedId);
            } catch (RuntimeException failure) {
                Log.w("WristScreen", "Could not close interrupted study", failure);
            } finally {
                refreshJournal(store);
                recoveryBusy.set(false);
                UI.post(AnkiStudyService::notifyStatus);
            }
        });
    }

    private static void recover(Context context, long expectedId, boolean save) {
        // The service lifecycle and these two user actions enter here on the Android main thread.
        if (expectedId <= 0 || running != null || !recoveryBusy.compareAndSet(false, true)) return;
        Context app = context.getApplicationContext();
        GradeJournal store = journal(app);
        UI.post(AnkiStudyService::notifyStatus);
        RECOVERY.execute(() -> {
            try {
                GradeJournal.Row row = store.staged(expectedId);
                if (row == null) return;
                GradeJournal.Session session = store.sessionSummary();
                if (session != null && session.active && row.session == session.id) return;
                if (!save) {
                    store.transition(expectedId, GradeJournal.STAGED, GradeJournal.CANCELED,
                            "저장 대기 취소 · AnkiDroid에 요청하지 않았습니다.", -1);
                    return;
                }
                AnkiReviewApi reviewer = new AnkiReviewApi(app);
                AnkiReviewApi.Card head;
                try {
                    // Do not switch the active deck or answer a different sibling/scheduling revision.
                    head = reviewer.next(row.deck);
                    if (!row.matches(head)) {
                        store.transition(expectedId, GradeJournal.STAGED, GradeJournal.STAGED,
                                "저장 요청 전 중단 · 카드 상태가 바뀌었습니다. AnkiDroid에서 확인하거나 저장 대기를 취소하세요.", -1);
                        return;
                    }
                } catch (RuntimeException failure) {
                    String hint = failure instanceof SecurityException ? "AnkiDroid 접근 권한을 허용하세요."
                            : "AnkiDroid에서 원래 덱을 선택하고 카드를 확인하세요.";
                    store.transition(expectedId, GradeJournal.STAGED, GradeJournal.STAGED, "저장 요청 전 중단 · " + hint, -1);
                    return;
                }
                submitGrade(store, reviewer, row.id, head, row.ease, row.elapsed);
            } catch (RuntimeException | OutOfMemoryError failure) {
                Log.w("WristScreen", "Grade recovery unavailable", failure);
            } finally {
                refreshJournal(store);
                recoveryBusy.set(false);
                UI.post(AnkiStudyService::notifyStatus);
            }
        });
    }

    static final class InputState {
        final long token;
        final int mask, lastEase, pendingCount;
        InputState(long token, int mask) { this(token, mask, 0, 0); }
        InputState(long token, int mask, int lastEase, int pendingCount) {
            this.token = token;
            this.mask = mask;
            this.lastEase = lastEase;
            this.pendingCount = pendingCount;
        }
    }

    private static final InputState NO_INPUT = new InputState(0, 0);
    private static volatile AnkiStudyService running;
    private volatile InputState visible = NO_INPUT;

    static InputState localInputState() {
        AnkiStudyService service = running;
        if (service == null || service.stopping.get()) return NO_INPUT;
        InputState displayed = service.visible;
        return displayed.mask == Wire.UNDO_QUESTION_MASK
                ? new InputState(displayed.token, Wire.SAVE_QUESTION_MASK) : displayed;
    }

    static void submitLocalInput(long token, int action) {
        AnkiStudyService service = running;
        if (service != null && token > 0) service.postWork(() -> service.acceptLocal(token, action));
    }

    private final AtomicBoolean stopping = new AtomicBoolean();
    private final Object queueLock = new Object();
    private final AtomicLong linkChange = new AtomicLong();
    private final Handler main = new Handler(Looper.getMainLooper());
    private HandlerThread thread;
    private Handler worker;
    private FrameServer server;
    private PowerManager.WakeLock workLock;
    private AlarmManager.OnAlarmListener longAlarm;
    private long longAlarmAt;
    private long deckId;

    // Only the study worker reads or changes the current peer, card and displayed side.
    private Consumer<byte[]> peer;
    private long currentLink;
    private long reconnectUntil;
    private AnkiReviewApi api;
    private boolean deckSelected;
    private AnkiReviewApi.Card card;
    private long token = ThreadLocalRandom.current().nextLong(1, Long.MAX_VALUE);
    private int mask;
    private boolean receivedFirstAck;
    private boolean showingAckHint;
    private long questionShownAt = -1;
    private String terminalMessage;
    private boolean undoSupported;
    private boolean saveSupported;
    private boolean historySupported;
    private static final int PAUSE_MASK = 1 << StudyKeys.PAUSE;
    private static final int REDO_MASK = 1 << StudyKeys.REDO;
    private boolean sessionPeer, awaitingSession, sessionFault, sessionFinished, paused, undoToQuestion;
    private long sessionId, resumeSessionId, readOnlySessionId, pausedSince;
    private int undoSeconds = 8, nextEvent, lastEase;
    private boolean explicitSave;
    private String watchAddress;
    private final ArrayList<PendingGrade> redo = new ArrayList<>();
    // All entries are explicit ratings in scheduler order. The currently shown forecast is separate.
    private final ArrayList<PendingGrade> history = new ArrayList<>();
    private boolean historyAnswer;
    private boolean deferHistoryDisplay;
    private boolean notifyVerified;
    private GradeJournal store;
    private boolean checkingPeerForPending;
    private PendingGrade pending;
    private boolean destroyed;
    private boolean workerClosing;

    /** Worker-owned. The provider has not been asked to change this card until commit. */
    private static final class PendingGrade {
        final AnkiReviewApi.Card original;
        final int ease;
        final long elapsedMs;
        final long journalId;
        AnkiReviewApi.Card preview;
        String previewText;
        long remainingMs = UNDO_MS;
        long deadline;
        long hiddenUntil;
        Runnable hiddenTimeout;

        PendingGrade(AnkiReviewApi.Card original, int ease, long elapsedMs, long journalId) {
            this.journalId = journalId;
            this.original = original;
            this.ease = ease;
            this.elapsedMs = elapsedMs;
        }
    }

    @Override public void onCreate() {
        super.onCreate();
        getSystemService(NotificationManager.class).createNotificationChannel(
                new NotificationChannel(CHANNEL, "Anki 복습", NotificationManager.IMPORTANCE_LOW));
        thread = new HandlerThread("WristScreen-Anki");
        thread.start();
        worker = new Handler(thread.getLooper());
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || STOP.equals(intent.getAction())) {
            finish("Anki 복습을 종료했습니다.");
            return START_NOT_STICKY;
        }
        if (running == this || stopping.get()) return START_NOT_STICKY;
        try {
            String waiting = "워치에서 손목 화면을 열고 이 휴대폰을 선택하세요.";
            startForeground(NOTIFICATION_ID, notification(waiting),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
            if (running != null) {
                finish("이전 복습을 마치는 중입니다. 잠시 뒤 다시 시작하세요.");
                return START_NOT_STICKY;
            }
            if (recoveryBusy.get()) {
                finish("미완료 평가 확인 중입니다. 잠시 뒤 복습을 시작하세요.");
                return START_NOT_STICKY;
            }
            if (CaptureService.active) {
                finish("화면 공유를 중지한 뒤 Anki 복습을 시작하세요.");
                return START_NOT_STICKY;
            }
            String address = intent.getStringExtra("address");
            deckId = intent.getLongExtra("deckId", -1);
            watchAddress = address;
            resumeSessionId = intent.getLongExtra("resumeSessionId", 0);
            readOnlySessionId = intent.getLongExtra("readOnlySessionId", 0);
            StudyOptions options = StudyOptions.read(this);
            undoSeconds = options.undoSeconds;
            undoToQuestion = options.undoToQuestion;
            BluetoothAdapter adapter = getSystemService(BluetoothManager.class).getAdapter();
            if (deckId <= 0 || !BluetoothAdapter.checkBluetoothAddress(address) || adapter == null
                    || !adapter.isEnabled() || adapter.getRemoteDevice(address).getBondState()
                        != BluetoothDevice.BOND_BONDED) {
                finish("복습할 덱과 페어링된 워치를 다시 선택하세요.");
                return START_NOT_STICKY;
            }
            workLock = getSystemService(PowerManager.class).newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK, "WristScreen:Anki");
            workLock.setReferenceCounted(false);
            api = new AnkiReviewApi(this);
            store = journal(this);
            server = new FrameServer(adapter, address, new FrameServer.Listener() {
                @Override public void onConnected(String name, Consumer<byte[]> sink) {
                    if (stopping.get()) return;
                    long generation = linkChange.incrementAndGet();
                    postWork(() -> connected(generation, sink));
                }
                @Override public void onDisconnected() {
                    if (stopping.get()) return;
                    linkChange.incrementAndGet();
                    postWork(AnkiStudyService.this::disconnected);
                }
                @Override public void onClosed(String reason) {
                    if (stopping.get()) return;
                    linkChange.incrementAndGet();
                    main.post(() -> finishAfterLinkLoss(reason));
                }
            }, new FrameServer.StudyActionListener() {
                @Override public void onUndoSupported() {
                    long generation = linkChange.get();
                    postWork(() -> {
                        if (!connectedNow() || currentLink != generation) return;
                        undoSupported = true;
                    });
                }
                @Override public void onSaveSupported() {
                    long generation = linkChange.get();
                    postWork(() -> {
                        if (connectedNow() && currentLink == generation) saveSupported = true;
                    });
                }
                @Override public void onHistorySupported() {
                    long generation = linkChange.get();
                    postWork(() -> {
                        if (connectedNow() && currentLink == generation) historySupported = true;
                    });
                }
                @Override public void onSessionSupported() {
                    long generation = linkChange.get();
                    postWork(() -> {
                        if (connectedNow() && currentLink == generation && !sessionPeer) openSession();
                    });
                }
                @Override public void onStudyPage(int requestId, int kind, int offset) {
                    long generation = linkChange.get();
                    postWork(() -> {
                        if (connectedNow() && currentLink == generation && sessionPeer) sendPage(requestId, kind, offset);
                    });
                }
                @Override public void onStudyAck(long displayed) {
                    long generation = linkChange.get();
                    postWork(() -> { if (currentLink == generation) acknowledge(displayed); });
                }
                @Override public void onStudyAction(long expected, int action) {
                    long generation = linkChange.get();
                    postWork(() -> { if (currentLink == generation) accept(expected, action); });
                }
            });
            running = this;
            publish(waiting, true);
            server.start();
        } catch (SecurityException denied) {
            Log.w("WristScreen", "Study permission denied", denied);
            finish("근처 기기와 AnkiDroid 데이터 접근 권한을 확인한 뒤 다시 시작하세요.");
        } catch (RuntimeException failure) {
            Log.w("WristScreen", "Study start failed", failure);
            finish("Anki 복습을 시작할 수 없습니다. 워치 연결을 확인하고 다시 시작하세요.");
        }
        return START_NOT_STICKY;
    }

    private void postWork(Runnable work) {
        synchronized (queueLock) {
            if (stopping.get()) return;
            worker.post(() -> {
                if (workerClosing) return;
                try {
                    work.run();
                } catch (RuntimeException | OutOfMemoryError failure) {
                    Log.w("WristScreen", "Study request failed", failure);
                    blockStudy(failureMessage(failure));
                }
            });
        }
    }

    private String failureMessage(Throwable failure) {
        if (failure instanceof SecurityException) return "AnkiDroid 데이터 접근 권한을 다시 허용하세요.";
        if (failure instanceof OutOfMemoryError) return "메모리가 부족해 카드를 표시할 수 없습니다.";
        String detail = failure.getLocalizedMessage();
        if (failure instanceof IllegalArgumentException || failure instanceof IllegalStateException) {
            if (detail != null && !detail.isEmpty() && detail.length() <= 200) return detail;
        }
        return "AnkiDroid에서 카드를 불러올 수 없습니다. 휴대폰에서 AnkiDroid를 확인하세요.";
    }

    private void connected(long generation, Consumer<byte[]> sink) {
        if (linkChange.get() != generation) return;
        if (reconnectUntil != 0 && SystemClock.elapsedRealtime() >= reconnectUntil) {
            stopAfterDisconnect();
            return;
        }
        currentLink = generation;
        reconnectUntil = 0;
        receivedFirstAck = false;
        showingAckHint = false;
        undoSupported = false;
        saveSupported = false;
        historySupported = false;
        sessionPeer = false;
        nextEvent = Wire.EVENT_NONE;
        notifyVerified = false;
        checkingPeerForPending = pending != null;
        worker.removeCallbacks(expire);
        worker.removeCallbacks(firstAckHint);
        peer = sink;
        resetInput();
        holdForWork();
        GradeJournal.Session previous = store.sessionSummary();
        awaitingSession = sessionId != 0 || resumeSessionId != 0 || readOnlySessionId != 0
                || (previous != null && previous.active);
        if (awaitingSession) {
            sendSide("이전 복습을 확인하고 있습니다.", 1, "워치의 복습 기능을 확인하고 있습니다.");
        } else if (terminalMessage != null) {
            sendMessage(terminalMessage);
            announce(terminalMessage);
        } else if (checkingPeerForPending && hiddenLimitReached()) {
            checkingPeerForPending = false;
            commitPending(false);
        } else if (checkingPeerForPending) {
            // A 1.6 viewer only knows mask 1. A 1.7 viewer announces undo support before its
            // normal draw ACK. Never send a pending-grade mask to an unrecognized viewer.
            sendSide("이전 평가를 확인하고 있습니다.", 1 << REVEAL, "워치의 복습 기능을 확인하고 있습니다.");
        } else {
            // Re-read the due card after reconnect; the watch must reveal its answer again.
            if (!deckSelected) {
                if (store.staged() != null) {
                    blockStudy("미완료 평가가 있습니다. 복습을 종료한 뒤 휴대폰에서 저장하거나 취소하세요.");
                    return;
                }
                api.selectDeck(deckId);
                deckSelected = true;
            }
            card = api.next(deckId);
            questionShownAt = -1;
            if (card == null) {
                // Even an empty deck needs a native first draw so a v2 watch can negotiate recap.
                awaitingSession = true;
                sendSide("복습 상태를 확인하고 있습니다.", 1, "복습할 카드를 확인하고 있습니다.");
            } else {
                showCurrentQuestion();
            }
        }
    }

    private boolean manual() { return sessionId > 0 && undoSeconds == 0; }

    private boolean canRedo() {
        return !redo.isEmpty() && card != null && redo.get(redo.size() - 1).original.sameRevision(card);
    }

    private void sendPage(int requestId, int kind, int offset) {
        boolean difficult = kind == Wire.LIST_DIFFICULT;
        if (sessionId <= 0 || (!difficult && (kind != Wire.LIST_PENDING || readOnlySessionId > 0))) {
            peer.accept(Wire.reviewPageError(requestId, kind, offset));
            return;
        }
        try {
            int count = store.count(sessionId, difficult);
            List<Wire.ReviewItem> items = new ArrayList<>();
            if (offset < count) {
                for (GradeJournal.Row row : store.page(sessionId, difficult, offset, Wire.PAGE_SIZE)) {
                    items.add(new Wire.ReviewItem(row.card, row.ease, row.question, row.answer));
                }
            }
            peer.accept(Wire.reviewPageFrame(requestId, kind, offset, count, items));
        } catch (RuntimeException unavailable) {
            Log.w("WristScreen", "Review list unavailable", unavailable);
            peer.accept(Wire.reviewPageError(requestId, kind, offset));
        }
    }

    private void openSession() {
        GradeJournal.Session saved = readOnlySessionId > 0 ? store.sessionSummary() : store.session();
        // A live grade created by an older watch still belongs to its original protocol.
        if (sessionId == 0 && pending != null && (saved == null || !saved.active)) return;
        sessionPeer = true;
        awaitingSession = false;
        checkingPeerForPending = false;
        if (readOnlySessionId > 0) {
            if (saved == null || saved.id != readOnlySessionId || saved.deck != deckId
                    || !watchAddress.equals(saved.address)) {
                failSession("이전 복습 기록이 바뀌었습니다. 휴대폰에서 다시 선택하세요.");
                return;
            }
            sessionId = saved.id;
            terminalMessage = "복습 기록 · 메뉴에서 어려웠던 카드를 확인하세요.";
            sendMessage(terminalMessage);
            announce(terminalMessage);
            return;
        }
        if (saved != null && sessionId == saved.id && !saved.active && terminalMessage != null) {
            sendMessage(terminalMessage);
            return;
        }
        boolean restoring = saved != null && saved.active;
        if (resumeSessionId != 0 && (!restoring || saved.id != resumeSessionId)
                || restoring && (saved.deck != deckId || !watchAddress.equals(saved.address))) {
            failSession("중단한 복습의 덱이나 워치가 다릅니다. 휴대폰에서 원래 복습을 선택하세요.");
            return;
        }
        try {
            if (!restoring) {
                // Fresh studies may explicitly select a deck. Resuming never changes AnkiDroid's deck.
                if (!deckSelected) api.selectDeck(deckId);
                saved = store.beginSession(deckId, watchAddress, undoSeconds, undoToQuestion);
            }
            sessionId = saved.id;
            undoSeconds = saved.seconds;
            undoToQuestion = saved.undoToQuestion;
            deckSelected = true;
            terminalMessage = null;
            sessionFault = false;
            AnkiReviewApi.Card head = api.next(deckId);
            ArrayList<PendingGrade> staged = restoreChoices(saved.staged);
            ArrayList<PendingGrade> undone = restoreChoices(saved.redo);
            if (!staged.isEmpty() && !staged.get(0).original.sameRevision(head)) {
                throw new IllegalStateException("중단한 첫 카드와 AnkiDroid의 현재 카드가 다릅니다.");
            }
            history.clear();
            history.addAll(staged);
            pending = history.isEmpty() ? null : history.get(0);
            redo.clear();
            // Journal order starts at the next redo. The in-memory stack pops the last element.
            for (int i = undone.size() - 1; i >= 0; --i) redo.add(undone.get(i));
            AnkiReviewApi.Card candidate = history.isEmpty() ? head : forecastNext();
            historyAnswer = restoring && saved.face == GradeJournal.ANSWER;
            long resumedElapsed = restoring ? saved.elapsed : 0;
            if (!restoring || saved.face == GradeJournal.FORECAST) {
                card = candidate;
            } else if (saved.face == GradeJournal.CHECKPOINT) {
                // A process can exit after the final verified write but before its next frame.
                // The journal excludes ambiguous writes from active sessions. Resume that clean
                // head as a question, without replaying anything from the completed checkpoint.
                card = pending == null ? head : null;
            } else {
                if (!saved.matches(candidate)) {
                    if (!saved.afterSave) {
                        throw new IllegalStateException("중단한 카드나 표시 내용이 AnkiDroid에서 바뀌었습니다.");
                    }
                    // The previous update was verified just before the process exited. Keep the
                    // new question on its front, even if the old face was an answer.
                    historyAnswer = false;
                    resumedElapsed = 0;
                }
                card = candidate;
            }
            paused = restoring && saved.paused;
            long now = SystemClock.elapsedRealtime();
            pausedSince = now;
            questionShownAt = resumedElapsed > 0 ? Math.max(0, now - resumedElapsed) : -1;
            lastEase = saved.lastEase;
            renderSessionSide();
            refreshJournal(store);
        } catch (RuntimeException | OutOfMemoryError failure) {
            failSession(failureMessage(failure) + " 기존 복습 기록은 휴대폰에서 확인하세요.");
        }
    }

    private ArrayList<PendingGrade> restoreChoices(List<GradeJournal.Row> rows) {
        ArrayList<PendingGrade> choices = new ArrayList<>(rows.size());
        for (GradeJournal.Row row : rows) {
            AnkiReviewApi.Card exact = api.restoreCard(deckId, row.note, row.ord);
            if (!row.matches(exact)) throw new IllegalStateException("중단한 평가의 카드 내용이나 일정이 바뀌었습니다.");
            PendingGrade choice = new PendingGrade(exact, row.ease, row.elapsed, row.id);
            choice.remainingMs = Math.max(0, row.remaining);
            choices.add(choice);
        }
        return choices;
    }

    private void failSession(String reason) {
        sessionFault = true;
        awaitingSession = false;
        blockStudy(reason);
    }

    private void rememberScreen() {
        if (sessionId == 0 || readOnlySessionId > 0 || sessionFault || terminalMessage != null) return;
        int face = card == null ? GradeJournal.CHECKPOINT : historyAnswer ? GradeJournal.ANSWER : GradeJournal.QUESTION;
        store.remember(sessionId, card, face, currentReadingTime(), paused);
    }

    private void rememberClocks() {
        if (sessionId <= 0 || manual() || readOnlySessionId > 0 || sessionFault) return;
        long now = SystemClock.elapsedRealtime();
        for (PendingGrade choice : history) {
            long left = choice.deadline == 0 ? choice.remainingMs : Math.max(0, choice.deadline - now);
            store.remaining(choice.journalId, left);
        }
    }

    private void renderSessionSide() {
        if (!history.isEmpty()) showHistory();
        else if (card != null && historyAnswer) showSide(card.answerHtml, answerMask());
        else showCurrentQuestion();
    }

    private void togglePause() {
        long now = SystemClock.elapsedRealtime();
        if (paused) {
            paused = false;
            if (questionShownAt >= 0) questionShownAt += now - pausedSince;
        } else {
            paused = true;
            pausedSince = now;
            pauseUndoClock();
            cancelHiddenLimit();
            rememberClocks();
        }
        store.setPaused(sessionId, paused);
        renderSessionSide();
        if (paused) releaseWorkLock();
    }

    private void saveSelection() {
        explicitSave = true;
        try {
            if (sessionPeer && !redo.isEmpty()) {
                store.clearRedo(sessionId);
                redo.clear();
            }
            commitPending(false);
        } finally {
            explicitSave = false;
        }
    }

    private void redoGrade() {
        if (!canRedo()) {
            renderSessionSide();
            return;
        }
        PendingGrade choice = redo.get(redo.size() - 1);
        long previous = history.isEmpty() ? 0 : history.get(history.size() - 1).journalId;
        if (!store.redoTail(choice.journalId, previous)) {
            failSession("다시 실행할 평가가 바뀌었습니다. 휴대폰의 복습 기록을 확인하세요.");
            return;
        }
        redo.remove(redo.size() - 1);
        choice.deadline = 0;
        choice.remainingMs = undoSeconds * 1000L;
        history.add(choice);
        if (pending == null) pending = choice;
        boundHiddenGrade();
        refreshJournal(store);
        showNextForecast();
    }

    private final Runnable expire = () -> {
        if (peer == null && !stopping.get()) stopAfterDisconnect();
    };

    private void stopAfterDisconnect() {
        main.post(() -> finishAfterLinkLoss("2분 동안 워치가 다시 연결되지 않아 Anki 복습을 종료했습니다."));
    }

    private void disconnected() {
        pauseUndoClock();
        rememberClocks();
        if (sessionId > 0 && !sessionFault && readOnlySessionId == 0 && terminalMessage == null) rememberScreen();
        boundHiddenGrade();
        checkingPeerForPending = false;
        undoSupported = false;
        saveSupported = false;
        historySupported = false;
        sessionPeer = false;
        nextEvent = Wire.EVENT_NONE;
        notifyVerified = false;
        worker.removeCallbacks(firstAckHint);
        resetInput();
        peer = null;
        if (pending == null && sessionId == 0) card = null;
        releaseWorkLock();
        reconnectUntil = SystemClock.elapsedRealtime() + RECONNECT_MS;
        worker.removeCallbacks(expire);
        worker.postDelayed(expire, RECONNECT_MS);
        announce(receivedFirstAck ? "워치 연결이 끊겼습니다. 2분 동안 재연결을 기다립니다."
                : "워치 연결이 끊겼습니다. 워치의 손목 화면을 1.6 이상으로 업데이트하세요. 2분 동안 재연결을 기다립니다.");
    }

    private boolean connectedNow() {
        return !workerClosing && peer != null && currentLink == linkChange.get();
    }

    private void holdForWork() {
        // Handler delays use uptime. Keep the CPU available through the earliest visible
        // automatic deadline even when the panel is off. Manual study only needs a short burst.
        long duration = WORK_AWAKE_MS;
        if (pending != null && pending.deadline > 0 && !paused && !manual() && connectedNow()) {
            long remaining = pending.deadline - SystemClock.elapsedRealtime();
            if (remaining <= MAX_CONTINUOUS_WAKE_MS) duration = Math.max(duration, remaining + 2500);
        }
        workLock.acquire(duration);
    }

    private void releaseWorkLock() {
        if (workLock != null && workLock.isHeld()) workLock.release();
    }

    private void showNext() {
        if (!connectedNow()) return;
        card = api.next(deckId);
        questionShownAt = -1;
        showCurrentQuestion();
    }

    private void showCurrentQuestion() {
        historyAnswer = false;
        if (card == null) {
            if (sessionPeer && sessionId > 0 && history.isEmpty() && redo.isEmpty()) {
                store.endSession(sessionId);
                sessionFinished = true;
            }
            blockStudy("이 덱에서 지금 복습할 카드가 없습니다. 휴대폰에서 복습을 마쳐 주세요.");
            return;
        }
        if (card.buttonCount != 4) {
            blockStudy("이 카드의 평가 버튼 구성을 지원하지 않습니다. AnkiDroid에서 복습하세요.");
            return;
        }
        showSide(card.questionHtml, 1 << REVEAL);
    }

    private void showSide(String html, int actions) {
        if (sessionPeer) historyAnswer = (actions & RATING_MASK) != 0;
        sendSide(AnkiCardText.extract(html), actions, actions == (1 << REVEAL)
                ? "워치에 질문이 보이면 Zero 2로 정답을 여세요." : "워치에 정답이 보이면 Zero 2로 평가하세요.");
    }

    private void sendSide(String text, int actions, String message) {
        if (!connectedNow()) return;
        resetInput();
        token = token >= Wire.SESSION_CAPABILITY_TOKEN - 1 ? 1 : token + 1;
        if (sessionPeer && sessionId > 0 && !sessionFault && readOnlySessionId == 0) {
            rememberScreen();
            actions = paused ? PAUSE_MASK : actions | PAUSE_MASK | (canRedo() ? REDO_MASK : 0);
            if (paused) {
                text = "복습을 일시 정지했습니다. 계속하면 보던 카드로 돌아갑니다.";
                message = "복습 일시 정지";
            }
        }
        mask = actions;
        sendText(text, token, mask);
        announce(message);
        worker.removeCallbacks(firstAckHint);
        if (!receivedFirstAck) worker.postDelayed(firstAckHint, FIRST_ACK_HINT_MS);
    }

    private final Runnable firstAckHint = () -> {
        if (receivedFirstAck || !connectedNow() || mask == 0) return;
        showingAckHint = true;
        announce("워치에서 카드 표시를 확인하지 못했습니다. 워치 화면을 켜고 손목 화면 1.6 이상을 열어 주세요.");
    };

    private void acknowledge(long displayed) {
        if (!connectedNow() || mask == 0) return;
        if (displayed == 0) {
            pauseUndoClock();
            rememberClocks();
            setVisible(NO_INPUT);
            boundHiddenGrade();
            releaseWorkLock();
            return;
        }
        if (displayed != token || visible.token == token) return;
        receivedFirstAck = true;
        worker.removeCallbacks(firstAckHint);
        if (awaitingSession) {
            awaitingSession = false;
            GradeJournal.Session saved = store.sessionSummary();
            if (sessionId != 0 || resumeSessionId != 0 || readOnlySessionId != 0 || (saved != null && saved.active)) {
                failSession("이 복습을 이어 보려면 워치의 손목 화면을 2.0 이상으로 업데이트하세요.");
            } else {
                showCurrentQuestion();
            }
            return;
        }
        if (!sessionPeer && undoSeconds == 0) {
            failSession("수동 저장을 사용하려면 워치의 손목 화면을 2.0 이상으로 업데이트하세요.");
            return;
        }
        if (checkingPeerForPending) {
            // Both optional capability announcements precede this draw ACK on the ordered link.
            checkingPeerForPending = false;
            if (hiddenLimitReached() || !undoSupported || (!history.isEmpty() && !historySupported)) {
                commitPending(false);
            } else if (!history.isEmpty()) {
                showHistory();
            } else if (historySupported) {
                // A 1.7/1.8 peer selected this still-unwritten grade. The new viewer can
                // continue it with multi-step undo without committing just to reveal a card.
                history.add(pending);
                showNextForecast();
            } else {
                showPending();
            }
            return;
        }
        if (pending != null && hiddenLimitReached()) {
            commitPending(false);
            return;
        }
        if (showingAckHint) {
            showingAckHint = false;
            announce(isPendingMask(mask) ? "워치에 평가 저장 대기가 표시됐습니다."
                    : "워치에 카드가 표시됐습니다. Zero 2로 복습하세요.");
        }
        int side = baseMask(mask);
        if (!paused && questionShownAt < 0 && (side == (1 << REVEAL)
                || (!history.isEmpty() && side == Wire.SAVE_QUESTION_MASK))) {
            questionShownAt = SystemClock.elapsedRealtime();
        }
        setVisible(new InputState(token, mask, lastEase, history.size()));
        if (pending != null && isPendingMask(mask) && !manual() && !paused) {
            cancelHiddenLimit();
            holdForWork();
            long now = SystemClock.elapsedRealtime();
            if (!history.isEmpty()) {
                for (PendingGrade choice : history) {
                    if (choice.deadline == 0) choice.deadline = now + choice.remainingMs;
                }
                scheduleHistoryTimer();
            } else if (pending.deadline == 0) {
                pending.deadline = now + pending.remainingMs;
                worker.postDelayed(pendingTimeout, pending.remainingMs);
            }
        }
    }

    private void setVisible(InputState state) {
        InputState previous = visible;
        visible = state;
        if (((previous.mask | state.mask) & ((1 << StudyKeys.UNDO) | PAUSE_MASK)) != 0) {
            main.post(() -> {
                if (running == this && !stopping.get()) {
                    for (Runnable changed : new ArrayList<>(statusListeners)) changed.run();
                }
            });
        }
    }

    private void resetInput() {
        setVisible(NO_INPUT);
        mask = 0;
    }

    private final Runnable pendingTimeout = () -> postWork(() -> {
        if (manual() || paused || pending == null || pending.deadline == 0 || !connectedNow()
                || (history.isEmpty() && !isPendingMask(visible.mask))) return;
        long remaining = pending.deadline - SystemClock.elapsedRealtime();
        if (remaining > 0) worker.postDelayed(this.pendingTimeout, remaining);
        else if (!history.isEmpty()) checkpointHistory(maturedHistoryCount());
        else commitPending(false);
    });

    private void scheduleHistoryTimer() {
        worker.removeCallbacks(pendingTimeout);
        if (pending != null && pending.deadline != 0) {
            long remaining = Math.max(0, pending.deadline - SystemClock.elapsedRealtime());
            if (remaining > MAX_CONTINUOUS_WAKE_MS) scheduleLongAlarm(pending.deadline);
            else cancelLongAlarm();
            holdForWork();
            worker.postDelayed(pendingTimeout, remaining);
        } else {
            cancelLongAlarm();
        }
    }

    private void scheduleLongAlarm(long deadline) {
        if (longAlarmAt == deadline) return;
        cancelLongAlarm();
        AlarmManager alarms = getSystemService(AlarmManager.class);
        longAlarmAt = deadline;
        longAlarm = () -> {
            if (longAlarmAt != deadline) return;
            longAlarmAt = 0;
            longAlarm = null;
            if (pending != null && pending.deadline == deadline && connectedNow() && !paused) {
                holdForWork();
                pendingTimeout.run();
            }
        };
        try {
            // A listener alarm exists only for this live foreground service; a process exit cannot
            // wake it to replay a grade. Long user-selected intervals need no continuous CPU lock.
            alarms.setExact(AlarmManager.ELAPSED_REALTIME_WAKEUP, deadline, "Anki review", longAlarm, worker);
        } catch (SecurityException restricted) {
            alarms.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, deadline, "Anki review", longAlarm, worker);
        }
    }

    private void cancelLongAlarm() {
        if (longAlarm == null) return;
        getSystemService(AlarmManager.class).cancel(longAlarm);
        longAlarm = null;
        longAlarmAt = 0;
    }

    private int maturedHistoryCount() {
        long now = SystemClock.elapsedRealtime();
        int count = 0;
        for (PendingGrade choice : history) {
            if (choice.deadline == 0 || choice.deadline > now) break;
            count++;
        }
        return count;
    }

    private static void pauseChoice(PendingGrade choice, long now) {
        if (choice.deadline == 0) return;
        choice.remainingMs = Math.max(0, choice.deadline - now);
        choice.deadline = 0;
    }

    private void pauseUndoClock() {
        worker.removeCallbacks(pendingTimeout);
        cancelLongAlarm();
        long now = SystemClock.elapsedRealtime();
        if (!history.isEmpty()) {
            for (PendingGrade choice : history) pauseChoice(choice, now);
        } else if (pending != null) {
            pauseChoice(pending, now);
        }
    }

    private boolean hiddenLimitReached() {
        return pending.hiddenUntil != 0 && SystemClock.elapsedRealtime() >= pending.hiddenUntil;
    }

    private void boundHiddenGrade() {
        // Session-capable peers persist their remaining timers while the display is hidden.
        // The legacy two-minute checkpoint still applies to older watch protocols.
        if (sessionId > 0 || paused || pending == null || pending.hiddenUntil != 0) return;
        PendingGrade selected = pending;
        long until = SystemClock.elapsedRealtime() + RECONNECT_MS;
        selected.hiddenUntil = until;
        selected.hiddenTimeout = () -> postWork(() -> {
            if (pending != selected || selected.hiddenUntil != until || !connectedNow()
                    || isPendingMask(visible.mask)) return;
            long remaining = until - SystemClock.elapsedRealtime();
            if (remaining > 0) {
                worker.postDelayed(selected.hiddenTimeout, remaining);
            } else {
                checkingPeerForPending = false;
                commitPending(false);
            }
        });
        worker.postDelayed(selected.hiddenTimeout, RECONNECT_MS);
    }

    private void cancelHiddenLimit() {
        if (pending != null && pending.hiddenTimeout != null) {
            worker.removeCallbacks(pending.hiddenTimeout);
            pending.hiddenTimeout = null;
            pending.hiddenUntil = 0;
        }
    }

    private static int baseMask(int mask) { return mask & ~(PAUSE_MASK | REDO_MASK); }

    private static boolean isPendingMask(int mask) {
        mask = baseMask(mask);
        return mask == Wire.UNDO_QUESTION_MASK || mask == Wire.SAVE_QUESTION_MASK
                || mask == Wire.HISTORY_PENDING_ANSWER_MASK || mask == Wire.HISTORY_RECEIPT_MASK;
    }

    private void acceptLocal(long expected, int action) {
        if (action == StudyKeys.SAVE && expected > 0 && visible.token == expected
                && isPendingMask(visible.mask) && pending != null && connectedNow()) {
            saveSelection();
            return;
        }
        if (action == StudyKeys.PAGE_UP || action == StudyKeys.PAGE_DOWN) {
            InputState displayed = visible;
            if (!paused && connectedNow() && expected > 0 && displayed.token == expected) {
                peer.accept(Wire.studyScroll(expected, displayed.mask, action == StudyKeys.PAGE_UP ? -1 : 1));
            }
        } else {
            accept(expected, action);
        }
    }

    private void accept(long expected, int action) {
        InputState displayed = visible;
        if (!connectedNow() || (card == null && pending == null) || displayed.token != expected || expected == 0
                || action < 0 || action > StudyKeys.PAUSE || (displayed.mask & (1 << action)) == 0) return;
        // Invalidate this side before sending a new side or entering the provider. A queued duplicate,
        // old connection or second input source cannot commit another grade for the same side.
        resetInput();
        holdForWork();
        if (sessionPeer && action == StudyKeys.PAUSE) {
            togglePause();
            return;
        }
        if (sessionPeer && action == StudyKeys.REDO) {
            redoGrade();
            return;
        }
        if (action == StudyKeys.SAVE) {
            saveSelection();
            return;
        }
        if (!history.isEmpty()) {
            int matured = maturedHistoryCount();
            if (action == StudyKeys.UNDO && !historyAnswer && matured == history.size()) {
                checkpointHistory(history.size());
                return;
            }
            // An input already received on a current screen may still act on its unexpired
            // tail. Publish only the resulting side after any older, due prefix is confirmed.
            deferHistoryDisplay = matured > 0;
            try {
                if (action == StudyKeys.UNDO) {
                    undoHistory();
                } else if (action == REVEAL) {
                    historyAnswer = true;
                    showHistory();
                } else {
                    selectHistoryGrade(action);
                }
            } finally {
                deferHistoryDisplay = false;
            }
            if (matured > 0 && !history.isEmpty()) checkpointHistory(matured);
            return;
        }
        if (pending != null) {
            if (action == StudyKeys.UNDO && pending.deadline > SystemClock.elapsedRealtime()) undoPending();
            else commitPending(action == REVEAL);
            return;
        }
        if (action == StudyKeys.UNDO) {
            showCurrentQuestion();
            return;
        }
        if (action == REVEAL) {
            showSide(card.answerHtml, answerMask());
            return;
        }
        if (historySupported) {
            selectHistoryGrade(action);
            return;
        }
        long elapsedMs = currentReadingTime();
        long id = store.stage(card, action, elapsedMs);
        refreshJournal(store);
        if (undoSupported) stageGrade(action, elapsedMs, id);
        else if (writeGrade(card, action, elapsedMs, id)) showNext();
    }

    private int answerMask() {
        return historySupported ? Wire.HISTORY_ANSWER_MASK : RATING_MASK;
    }

    private long currentReadingTime() {
        long now = paused ? pausedSince : SystemClock.elapsedRealtime();
        return questionShownAt < 0 ? 0 : Math.max(0, now - questionShownAt);
    }

    private void selectHistoryGrade(int ease) {
        long elapsed = currentReadingTime();
        boolean first = history.isEmpty();
        long id = first ? store.stage(card, ease, elapsed)
                : store.append(card, ease, elapsed, history.get(history.size() - 1).journalId);
        PendingGrade choice = new PendingGrade(card, ease, elapsed, id);
        if (sessionPeer) {
            redo.clear();
            choice.remainingMs = undoSeconds * 1000L;
            lastEase = ease;
        }
        history.add(choice);
        if (first) pending = choice;
        // A new choice begins its own window on the next draw ACK. Earlier clocks keep running.
        boundHiddenGrade();
        refreshJournal(store);
        showNextForecast();
    }

    private AnkiReviewApi.Card forecastNext() {
        try {
            ArrayList<AnkiReviewApi.Card> selected = new ArrayList<>(history.size());
            for (PendingGrade grade : history) selected.add(grade.original);
            AnkiReviewApi.Card forecast = api.previewNext(selected, manual());
            if (forecast != null) {
                // A grade can only be chosen on a forecast with two readable sides.
                AnkiCardText.extract(forecast.questionHtml);
                AnkiCardText.extract(forecast.answerHtml);
            }
            return forecast;
        } catch (RuntimeException | OutOfMemoryError unavailable) {
            Log.w("WristScreen", "Anki review queue preview unavailable", unavailable);
            return null;
        }
    }

    private void showNextForecast() {
        card = forecastNext();
        historyAnswer = false;
        questionShownAt = -1;
        showHistory();
    }

    private void showHistory() {
        if (deferHistoryDisplay) return;
        String waiting = history.size() + "개 평가 저장 대기 · 실행 취소로 이전 단계로 돌아갈 수 있습니다.";
        if (card == null) {
            sendSide("다음 카드를 미리 볼 수 없습니다. 선택한 평가를 저장하거나 실행 취소하세요.",
                    Wire.HISTORY_RECEIPT_MASK, waiting);
        } else {
            String text = AnkiCardText.extract(historyAnswer ? card.answerHtml : card.questionHtml);
            sendSide(text, historyAnswer ? Wire.HISTORY_PENDING_ANSWER_MASK : Wire.SAVE_QUESTION_MASK, waiting);
        }
    }

    private void undoHistory() {
        if (historyAnswer) {
            historyAnswer = false;
            showHistory();
            return;
        }
        int last = history.size() - 1;
        PendingGrade choice = history.get(last);
        if (!store.undoTail(choice.journalId, "실행 취소 · AnkiDroid에 저장하지 않았습니다.")) {
            blockStudy("저장 대기 순서가 바뀌었습니다. 휴대폰에서 최근 결과를 확인하세요.");
            return;
        }
        history.remove(last);
        if (sessionPeer) {
            choice.deadline = 0;
            redo.add(choice);
            nextEvent = Wire.EVENT_UNDO;
        }
        refreshJournal(store);
        card = choice.original;
        questionShownAt = SystemClock.elapsedRealtime() - choice.elapsedMs;
        historyAnswer = !sessionPeer || !undoToQuestion;
        if (history.isEmpty()) {
            pauseUndoClock();
            cancelHiddenLimit();
            pending = null;
            holdForWork();
            renderSessionSide();
        } else {
            showHistory();
        }
    }

    /** Only ratings in the journal are candidates for submission. A forecast alone authorizes no write. */
    private String flushHistory(int count) {
        worker.removeCallbacks(pendingTimeout);
        cancelLongAlarm();
        cancelHiddenLimit();
        notifyVerified = false;
        resetInput();
        String problem = null;
        int saved = 0;
        try {
            while (saved < count) {
                PendingGrade choice = history.get(0);
                holdForWork();
                AnkiReviewApi.Card head = api.next(deckId);
                if (!choice.original.sameRevision(head)) {
                    problem = rejectForecast(choice);
                    break;
                }
                problem = submitGrade(store, api, choice.journalId, head, choice.ease, choice.elapsedMs);
                if (problem != null) break;
                history.remove(0);
                saved++;
            }
            // The remaining head is now a real AnkiDroid card. Rebind the API before peeking at
            // more questions. Do not submit a later grade until its own deadline or explicit Save.
            if (problem == null && !history.isEmpty()) {
                PendingGrade next = history.get(0);
                if (!next.original.sameRevision(api.next(deckId))) problem = rejectForecast(next);
            }
        } catch (RuntimeException | OutOfMemoryError failure) {
            Log.w("WristScreen", "Could not finish ordered Anki reviews", failure);
            problem = "휴대폰에서 최근 저장 결과와 미완료 평가를 확인하세요. " + failureMessage(failure);
        } finally {
            refreshJournal(store);
        }
        if (problem != null) {
            history.clear();
            pending = null;
            return saved + "개 평가 저장 확인. " + problem;
        }
        pending = history.isEmpty() ? null : history.get(0);
        if (pending == null && connectedNow()) holdForWork();
        notifyVerified = saveSupported && connectedNow();
        return null;
    }

    private String rejectForecast(PendingGrade choice) {
        String reason = "AnkiDroid의 실제 복습 순서나 카드 내용이 바뀌어 남은 평가를 적용하지 않았습니다.";
        store.abandonFrom(choice.journalId, reason);
        return reason;
    }

    private void checkpointHistory(int count) {
        if (count <= 0) return;
        AnkiReviewApi.Card forecast = card;
        boolean wasAnswer = historyAnswer;
        String failure = flushHistory(count);
        if (failure != null) {
            blockStudy(failure);
            return;
        }
        if (!history.isEmpty()) {
            // A checkpoint with only Save/Undo keeps those controls even if the prior rating
            // scheduled a new learning repeat. Do not turn a held key into a fresh reveal.
            AnkiReviewApi.Card refreshed = forecast == null ? null : forecastNext();
            if (forecast == null || !forecast.sameRevision(refreshed)) {
                historyAnswer = false;
                questionShownAt = -1;
            }
            card = refreshed;
            boundHiddenGrade();
            scheduleHistoryTimer();
            if (connectedNow()) showHistory();
            return;
        }
        if (!connectedNow()) return;
        try {
            card = api.next(deckId);
        } catch (RuntimeException error) {
            blockStudy("선택한 평가를 저장했습니다. " + failureMessage(error));
            return;
        }
        if (forecast != null && forecast.sameRevision(card)) {
            if (wasAnswer && historySupported) {
                showSide(card.answerHtml, answerMask());
                return;
            }
        } else {
            questionShownAt = -1;
        }
        showCurrentQuestion();
    }

    private static final String UNCERTAIN_GRADE =
            "평가 저장 여부를 확인할 수 없습니다. 휴대폰의 AnkiDroid 복습 기록을 확인하세요.";

    /** A null return is a confirmed provider read-back. A claimed or ambiguous update is never replayed. */
    private static String submitGrade(GradeJournal store, AnkiReviewApi api, long id,
                                      AnkiReviewApi.Card card, int ease, long elapsedMs) {
        if (!store.transition(id, GradeJournal.STAGED, GradeJournal.WRITING,
                "저장 요청 중 · 결과 확인 대기", -1)) {
            return "이미 처리한 평가입니다. 휴대폰에서 최근 저장 결과를 확인하세요.";
        }
        AnkiReviewApi.GradeResult result;
        try {
            result = api.answer(card, ease, elapsedMs);
        } catch (AnkiReviewApi.GradeRejectedException beforeUpdate) {
            String reason = beforeUpdate.getCause() instanceof SecurityException
                    ? "저장 요청 전 중단 · AnkiDroid 데이터 접근 권한을 확인하세요."
                    : "저장 요청 전 중단 · 원래 덱과 카드의 현재 상태를 확인하세요.";
            store.transition(id, GradeJournal.WRITING, GradeJournal.REJECTED, reason, -1);
            return reason;
        } catch (RuntimeException | OutOfMemoryError unknown) {
            Log.w("WristScreen", "AnkiDroid write outcome unavailable", unknown);
            long observed = -1;
            try {
                observed = api.latestRepetitions(card.noteId, card.ordinal, card.cardId);
            } catch (RuntimeException | OutOfMemoryError unavailable) {
                Log.w("WristScreen", "Could not observe repetitions after answer", unavailable);
            }
            String reason = AnkiReviewApi.FILTERED_UNCERTAIN.equals(unknown.getMessage())
                    ? AnkiReviewApi.FILTERED_UNCERTAIN : UNCERTAIN_GRADE;
            store.transition(id, GradeJournal.WRITING, GradeJournal.UNKNOWN, reason, observed);
            return reason;
        }
        String receipt = result.filteredPreview
                ? "저장 확인 · 필터 덱 미리보기 상태 변경 · 원래 일정과 복습 횟수 유지"
                : "저장 확인 · AnkiDroid 복습 횟수 증가";
        if (!store.transition(id, GradeJournal.WRITING, GradeJournal.SAVED, receipt, result.repetitions)) {
            return UNCERTAIN_GRADE;
        }
        return null;
    }

    private boolean writeGrade(AnkiReviewApi.Card graded, int ease, long elapsedMs, long id) {
        String failure;
        try {
            failure = submitGrade(store, api, id, graded, ease, elapsedMs);
        } finally {
            refreshJournal(store);
        }
        if (failure != null) {
            blockStudy(failure);
            return false;
        }
        notifyVerified = saveSupported && connectedNow();
        return true;
    }

    private void stageGrade(int ease, long elapsedMs, long id) {
        pending = new PendingGrade(card, ease, elapsedMs, id);
        boundHiddenGrade();
        try {
            AnkiReviewApi.Card preview = api.previewAfter(card);
            if (preview != null && preview.buttonCount == 4) {
                pending.previewText = AnkiCardText.extract(preview.questionHtml);
                pending.preview = preview;
            }
        } catch (RuntimeException | OutOfMemoryError unavailable) {
            // A preview is optional. Keep the original provider head intact for undo or commit.
            Log.w("WristScreen", "Next Anki question preview unavailable", unavailable);
        }
        showPending();
    }

    private void showPending() {
        String grade = RATING_NAMES[pending.ease];
        String text = pending.previewText;
        if (text == null) {
            text = "‘" + grade + "’을 선택했습니다. 실행 취소하거나 리모컨으로 계속하세요.";
        }
        sendSide(text, saveSupported ? Wire.SAVE_QUESTION_MASK : Wire.UNDO_QUESTION_MASK, grade + " 저장 대기 · 워치에 표시된 뒤 8초 동안 실행 취소할 수 있습니다.");
    }

    private void undoPending() {
        pauseUndoClock();
        cancelHiddenLimit();
        PendingGrade discarded = pending;
        if (!store.transition(discarded.journalId, GradeJournal.STAGED, GradeJournal.CANCELED,
                "실행 취소 · AnkiDroid에 저장하지 않았습니다.", -1)) {
            blockStudy("이 평가의 상태가 바뀌었습니다. 휴대폰에서 최근 결과를 확인하세요.");
            return;
        }
        refreshJournal(store);
        pending = null;
        card = discarded.original;
        // Time spent waiting on an unrelated preview is not study time on the original card.
        questionShownAt = SystemClock.elapsedRealtime() - discarded.elapsedMs;
        showSide(card.answerHtml, RATING_MASK);
    }

    private void commitPending(boolean revealIfSame) {
        if (!history.isEmpty()) {
            checkpointHistory(history.size());
            return;
        }
        PendingGrade selected = pending;
        if (selected == null) return;
        pauseUndoClock();
        cancelHiddenLimit();
        pending = null; // Never retry a possibly committed provider update.
        resetInput();
        holdForWork();
        if (!writeGrade(selected.original, selected.ease, selected.elapsedMs, selected.journalId)) return;
        card = null;
        if (!connectedNow()) return;
        try {
            card = api.next(deckId);
        } catch (RuntimeException failure) {
            blockStudy("평가는 저장했습니다. " + failureMessage(failure));
            return;
        }
        questionShownAt = -1;
        if (card != null && selected.preview != null && selected.preview.sameRevision(card)) {
            long readingMs = UNDO_MS - selected.remainingMs;
            questionShownAt = SystemClock.elapsedRealtime() - readingMs;
            if (revealIfSame) {
                showSide(card.answerHtml, RATING_MASK);
                return;
            }
        }
        showCurrentQuestion();
    }

    private void blockStudy(String reason) {
        history.clear();
        pauseUndoClock();
        cancelHiddenLimit();
        pending = null;
        worker.removeCallbacks(firstAckHint);
        resetInput();
        card = null;
        terminalMessage = reason;
        try {
            if (connectedNow()) sendMessage(reason);
        } catch (RuntimeException | OutOfMemoryError displayFailure) {
            Log.w("WristScreen", "Could not show study status on watch", displayFailure);
        }
        announce(reason);
    }

    private void sendMessage(String reason) {
        sendText(reason, 0, 0);
    }

    private void sendText(String text, long tag, int actions) {
        byte[] frame;
        if (sessionPeer) {
            GradeJournal.Session info = store.sessionSummary();
            lastEase = info != null && info.id == sessionId ? info.lastEase : 0;
            int event = nextEvent;
            if (event == Wire.EVENT_NONE && notifyVerified && explicitSave) event = Wire.EVENT_SAVED;
            int waiting = sessionId > 0 && (sessionFault || readOnlySessionId > 0)
                    ? store.count(sessionId, false) : history.size();
            frame = Wire.sessionTextFrame(text, tag, actions, event, lastEase, waiting);
        } else {
            frame = notifyVerified && explicitSave && saveSupported ? Wire.savedTextFrame(text, tag, actions)
                    : Wire.textFrame(text, tag, actions);
        }
        nextEvent = Wire.EVENT_NONE;
        notifyVerified = false;
        peer.accept(frame);
    }

    private Notification notification(String message) {
        PendingIntent open = PendingIntent.getActivity(this, 4,
                new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        PendingIntent end = PendingIntent.getService(this, 5,
                new Intent(this, AnkiStudyService.class).setAction(STOP),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_menu_view)
                .setContentTitle("손목 화면 · Anki 복습")
                .setContentText(message)
                .setContentIntent(open)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .addAction(new Notification.Action.Builder(null, "복습 종료", end).build())
                .build();
    }

    private void announce(String message) {
        main.post(() -> {
            if (stopping.get()) return;
            publish(message, true);
            try {
                getSystemService(NotificationManager.class).notify(NOTIFICATION_ID, notification(message));
            } catch (RuntimeException failure) {
                Log.w("WristScreen", "Could not update the study notification", failure);
            }
        });
    }

    private void publish(String message, boolean studying) {
        active = studying;
        status = message;
        for (Runnable changed : new ArrayList<>(statusListeners)) changed.run();
    }

    private void finish(String reason) {
        finish(reason, true);
    }

    private void finishAfterLinkLoss(String reason) {
        finish(reason, true, true);
    }

    private void finish(String reason, boolean saveSelection) {
        finish(reason, saveSelection, false);
    }

    private void finish(String reason, boolean saveSelection, boolean linkLoss) {
        synchronized (queueLock) {
            if (!stopping.compareAndSet(false, true)) return;
            // Finish after inputs already queued by the transport or phone UI. In particular
            // an Undo just before Stop must cancel the selection before it can be flushed.
            worker.post(() -> closeOnWorker(reason, saveSelection && (!linkLoss || sessionId == 0)));
        }
        if (active && !destroyed) publish("Anki 복습을 마치고 있습니다.", true);
    }

    private void closeOnWorker(String reason, boolean saveSelection) {
        workerClosing = true;
        if (server != null) server.close();
        worker.removeCallbacksAndMessages(null);
        cancelLongAlarm();
        String outcome = reason;
        try {
            resetInput();
            boolean hadDisplay = peer != null;
            peer = null;
            PendingGrade last = pending;
            boolean retain = sessionId > 0 && !sessionFinished && (manual() || paused || !saveSelection || sessionFault);
            if (hadDisplay && sessionId > 0 && !sessionFault && readOnlySessionId == 0 && terminalMessage == null) {
                pauseUndoClock();
                rememberClocks();
                rememberScreen();
            }
            if (readOnlySessionId > 0 || retain) {
                outcome = reason + (readOnlySessionId != 0 ? "" : " 보던 복습을 이어갈 수 있습니다.");
            } else if (!history.isEmpty() && saveSelection) {
                int count = history.size();
                String problem = flushHistory(history.size());
                outcome = reason + " " + (problem == null ? count + "개 평가를 저장했습니다." : problem);
            } else if (last != null && saveSelection) {
                pending = null;
                // Keep the connected-device foreground service alive until this original,
                // explicitly selected grade is confirmed.
                holdForWork();
                if (writeGrade(last.original, last.ease, last.elapsedMs, last.journalId)) {
                    outcome = reason + " 마지막 평가를 저장했습니다.";
                } else {
                    outcome = reason + " " + terminalMessage;
                }
            } else if (last != null) {
                history.clear();
                pending = null;
                outcome = reason + " 휴대폰에서 미완료 평가를 저장하거나 취소하세요.";
            }
            if (sessionId > 0 && readOnlySessionId == 0 && !retain && store.staged() == null) {
                store.endSession(sessionId);
            }
        } catch (RuntimeException | OutOfMemoryError failure) {
            Log.w("WristScreen", "Could not finish last Anki grade", failure);
            outcome = reason + " " + UNCERTAIN_GRADE;
        } finally {
            releaseWorkLock();
            thread.quitSafely();
        }
        String completed = outcome;
        main.post(() -> {
            if (running == this) running = null;
            if (running == null) publish(completed, false);
            if (!destroyed) {
                stopForeground(STOP_FOREGROUND_REMOVE);
                stopSelf();
            }
        });
    }

    @Override public void onDestroy() {
        destroyed = true;
        // A forced teardown is not a request to submit a still-undoable grade. A process kill
        // leaves the staged choice for explicit recovery. A manual stop keeps its queued commit.
        finish("Anki 복습 서비스가 종료됐습니다.", false);
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
