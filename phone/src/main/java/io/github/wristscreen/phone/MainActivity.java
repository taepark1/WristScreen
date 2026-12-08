package io.github.wristscreen.phone;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ProviderInfo;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import io.github.wristscreen.controls.KeyMappingActivity;
import io.github.wristscreen.shared.StudyKeys;

import java.util.ArrayList;
import java.util.List;

public final class MainActivity extends Activity {
    private static final int PERMISSIONS = 41;
    private static final int CAPTURE = 42;
    private enum Flow { SHARE, STUDY, FAVORITE, FAVORITES, RESUME, RECAP }
    private Flow flow = Flow.STUDY;
    private long requestedDeck, requestedSession;
    private int deckRequest;
    private FavoriteDecks favorites;
    private LinearLayout favoriteButtons;
    private PhoneSessions sessions;
    private Button redoButton, pauseButton;
    private String selectedAddress;
    private boolean waiting;
    private boolean hasStarted;
    private boolean studySelected;
    private Button shareButton;
    private Button studyButton;
    private LinearLayout gradeActions;
    private Button saveButton;
    private Button undoButton;
    private long gradeActionToken;
    private long submittedGradeToken;
    private TextView saveResult;
    private Button openReviewedCard;
    private Button openVerifiedCard;
    private Button recoverGrade;
    private Button discardGrade;
    private Button pocketButton;
    private CheckBox useProximity;
    private TextView pocketHelp;
    private TextView state;
    private TextView lastInput;
    private PhoneStudyController controller;
    private final Runnable statusChanged = () -> {
        waiting = false;
        showStatus();
        if (sessions != null) sessions.refresh();
    };

    @Override public void onCreate(Bundle bundle) {
        super.onCreate(bundle);
        CaptureService.restoreStatus(this);
        favorites = new FavoriteDecks(this);
        if (bundle != null) {
            selectedAddress = bundle.getString("address");
            studySelected = bundle.getBoolean("study");
            String request = bundle.getString("flow");
            if (request != null) flow = Flow.valueOf(request);
            requestedDeck = bundle.getLong("requestedDeck");
            requestedSession = bundle.getLong("requestedSession");
        }
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setGravity(Gravity.CENTER_VERTICAL);
        scroll.addView(page);
        page.setPadding(dp(28), dp(50), dp(28), dp(40));
        TextView title = text("손목 화면", 36, "#142E2A");
        title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        page.addView(title);
        add(page, text("휴대폰에서 평소처럼 카드를 넘기고 워치에서 읽으세요.", 18, "#34544D"), 12);
        state = text("", 16, "#12594F");
        state.setPadding(dp(16), dp(16), dp(16), dp(16));
        state.setBackground(surface("#E2F0EB", 15));
        state.setAccessibilityLiveRegion(TextView.ACCESSIBILITY_LIVE_REGION_POLITE);
        add(page, state, 32);
        favoriteButtons = new LinearLayout(this);
        favoriteButtons.setOrientation(LinearLayout.VERTICAL);
        add(page, favoriteButtons, 4);
        renderFavorites();
        shareButton = actionButton();
        shareButton.setOnClickListener(view -> {
            if (CaptureService.active) {
                startService(new Intent(this, CaptureService.class).setAction(CaptureService.STOP));
            } else {
                begin(Flow.SHARE);
            }
        });
        add(page, shareButton, 14);
        add(page, text("일반 화면 공유는 고해상도로 초당 최대 3장을 보냅니다. 공유 중에 휴대폰을 어둡게 하고 터치를 막으려면 손목 화면 알림에서 ‘어둡게·터치 잠금’을 누르세요.", 15, "#34544D"), 10);
        Button guardSettings = new Button(this);
        guardSettings.setAllCaps(false);
        guardSettings.setText("공유 터치 잠금 설정");
        guardSettings.setOnClickListener(view -> openGuardSettings());
        add(page, guardSettings, 8);
        studyButton = actionButton();
        studyButton.setOnClickListener(view -> {
            if (AnkiStudyService.active) {
                startService(new Intent(this, AnkiStudyService.class).setAction(AnkiStudyService.STOP));
            } else {
                begin(Flow.STUDY);
            }
        });
        add(page, studyButton, 14);
        Button manageFavorites = new Button(this);
        manageFavorites.setText("즐겨찾는 덱 관리");
        manageFavorites.setOnClickListener(v -> manageFavorites());
        add(page, manageFavorites, 4);
        Button options = new Button(this);
        options.setText("복습 설정");
        options.setOnClickListener(v -> StudyOptions.show(this));
        add(page, options, 4);
        sessions = new PhoneSessions(this, page);
        gradeActions = new LinearLayout(this);
        saveButton = new Button(this);
        saveButton.setText("저장");
        gradeActions.addView(saveButton, new LinearLayout.LayoutParams(0, -2, 1));
        undoButton = new Button(this);
        undoButton.setText("실행 취소");
        gradeActions.addView(undoButton, new LinearLayout.LayoutParams(0, -2, 1));
        redoButton = new Button(this);
        redoButton.setText("다시 적용");
        gradeActions.addView(redoButton, new LinearLayout.LayoutParams(0, -2, 1));
        add(page, gradeActions, 8);
        pauseButton = new Button(this);
        pauseButton.setText("일시정지");
        add(page, pauseButton, 4);
        saveResult = text("", 16, "#12594F");
        saveResult.setAccessibilityLiveRegion(TextView.ACCESSIBILITY_LIVE_REGION_POLITE);
        add(page, saveResult, 8);
        openReviewedCard = new Button(this);
        openReviewedCard.setAllCaps(false);
        openReviewedCard.setText("AnkiDroid에서 카드 확인");
        add(page, openReviewedCard, 4);
        openVerifiedCard = new Button(this);
        openVerifiedCard.setAllCaps(false);
        openVerifiedCard.setText("최근 저장이 확인된 카드 열기");
        add(page, openVerifiedCard, 4);
        recoverGrade = new Button(this);
        recoverGrade.setText("대기 중인 평가 저장");
        add(page, recoverGrade, 4);
        discardGrade = new Button(this);
        discardGrade.setText("대기 중인 평가 취소");
        add(page, discardGrade, 4);
        add(page, text("Anki 덱으로 복습하면 워치에 질문과 정답이 글자로 표시됩니다. Zero 2를 연결한 기기에서 버튼을 설정하세요.", 15, "#34544D"), 10);
        Button keySettings = new Button(this);
        keySettings.setText("Zero 2 버튼 설정");
        keySettings.setAllCaps(false);
        keySettings.setOnClickListener(view -> startActivity(new Intent(this, KeyMappingActivity.class)));
        add(page, keySettings, 8);
        lastInput = text("", 15, "#12594F");
        lastInput.setAccessibilityLiveRegion(TextView.ACCESSIBILITY_LIVE_REGION_POLITE);
        add(page, lastInput, 8);
        controller = new PhoneStudyController(this, message -> lastInput.setText(message));
        useProximity = new CheckBox(this);
        useProximity.setText("근접 센서로 휴대폰 패널 끄기");
        useProximity.setChecked(getPreferences(MODE_PRIVATE).getBoolean("pocketUseProximity", true));
        useProximity.setOnCheckedChangeListener((button, checked) ->
                getPreferences(MODE_PRIVATE).edit().putBoolean("pocketUseProximity", checked).apply());
        add(page, useProximity, 8);
        pocketButton = actionButton();
        pocketButton.setText("Zero 2 주머니 모드");
        pocketButton.setOnClickListener(view -> startActivity(new Intent(this, AnkiPocketActivity.class)
                .putExtra("useProximity", useProximity.isChecked())));
        add(page, pocketButton, 8);
        pocketHelp = text("주머니 모드를 켜고 전원 버튼을 누르지 않은 채 휴대폰을 넣으세요. 센서를 가리면 리모컨이 멈추는 기종은 위 체크를 풀면 검은 화면으로 복습할 수 있어요. 꺼내서 화면을 2초간 누르면 모드가 해제됩니다.", 15, "#34544D");
        add(page, pocketHelp, 8);
        setContentView(scroll);
        showStatus();
    }

    private void openGuardSettings() {
        boolean permissionGranted = Settings.canDrawOverlays(this);
        AlertDialog.Builder dialog = new AlertDialog.Builder(this)
                .setTitle("공유 터치 잠금")
                .setMessage("공유할 앱을 열어 둔 채 휴대폰의 빠른 설정이나 공유 알림에서 잠금을 켜세요. "
                        + "화면을 어둡게 하고 손가락 터치를 막는 동안 블루투스 리모컨은 열린 앱을 계속 조작할 수 있어요. "
                        + "같은 버튼을 다시 누르거나 화면 한 곳을 2초간 길게 누르면 풀립니다."
                        + (permissionGranted ? "" : "\n\n‘다른 앱 위에 표시’ 권한을 요청하면 목록에서 ‘손목 화면’을 선택해 허용하세요."))
                .setPositiveButton("빠른 설정에 추가", (d, which) -> MirrorGuardTile.offerAdd(this))
                .setNegativeButton("닫기", null);
        if (!permissionGranted) {
            dialog.setNeutralButton("권한 설정", (d, which) -> {
                try {
                    startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:" + getPackageName())));
                } catch (android.content.ActivityNotFoundException unavailable) {
                    state.setText("휴대폰 설정에서 ‘다른 앱 위에 표시’를 검색해 손목 화면을 허용하세요.");
                }
            });
        }
        dialog.show();
    }

    @Override public boolean dispatchKeyEvent(KeyEvent event) {
        if (controller != null && AnkiStudyService.active && !AnkiStudyService.readOnly() && controller.key(event)) return true;
        return super.dispatchKeyEvent(event);
    }

    @Override public boolean dispatchGenericMotionEvent(MotionEvent event) {
        if (controller != null && AnkiStudyService.active && !AnkiStudyService.readOnly() && controller.motion(event)) return true;
        return super.dispatchGenericMotionEvent(event);
    }

    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (!focused && controller != null) controller.reset();
    }

    @Override protected void onResume() {
        super.onResume();
        if (controller != null) controller.resume();
    }

    @Override protected void onPause() {
        if (controller != null) controller.pause();
        super.onPause();
    }

    private Button actionButton() {
        Button button = new Button(this);
        button.setTextSize(17);
        button.setAllCaps(false);
        button.setTextColor(Color.WHITE);
        button.setBackground(surface("#006E65", 14));
        button.setMinHeight(dp(56));
        return button;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private TextView text(String value, int size, String color) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextColor(Color.parseColor(color));
        view.setTextSize(size);
        return view;
    }

    private GradientDrawable surface(String color, int radius) {
        GradientDrawable background = new GradientDrawable();
        background.setColor(Color.parseColor(color));
        background.setCornerRadius(dp(radius));
        return background;
    }

    private void add(LinearLayout page, android.view.View child, int margin) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = dp(margin);
        page.addView(child, params);
    }

    @Override protected void onStart() {
        super.onStart();
        hasStarted = true;
        sessions.start();
        CaptureService.statusListeners.add(statusChanged);
        AnkiStudyService.statusListeners.add(statusChanged);
        if (CaptureService.active || AnkiStudyService.active) waiting = false;
        showStatus();
    }

    @Override protected void onStop() {
        hasStarted = false;
        sessions.stop();
        CaptureService.statusListeners.remove(statusChanged);
        AnkiStudyService.statusListeners.remove(statusChanged);
        super.onStop();
    }

    @Override protected void onDestroy() {
        sessions.destroy();
        super.onDestroy();
    }

    @Override protected void onSaveInstanceState(Bundle bundle) {
        super.onSaveInstanceState(bundle);
        bundle.putString("address", selectedAddress);
        bundle.putBoolean("study", studySelected);
        bundle.putString("flow", flow.name());
        bundle.putLong("requestedDeck", requestedDeck);
        bundle.putLong("requestedSession", requestedSession);
    }

    private void showStatus() { updateControls(true); }

    void updateControls(boolean updateStatusText) {
        if (AnkiStudyService.active) studySelected = true;
        else if (CaptureService.active) studySelected = false;
        if (updateStatusText) state.setText(studySelected && !AnkiStudyService.status.isEmpty() ? AnkiStudyService.status : CaptureService.status);
        shareButton.setText(CaptureService.active ? "화면 공유 중지" : "워치 선택 및 공유");
        shareButton.setEnabled(!AnkiStudyService.active && (!waiting || CaptureService.active));
        studyButton.setText(!AnkiStudyService.active ? "Anki 덱으로 복습" : AnkiStudyService.readOnly()
                ? "워치 다시 보기 종료" : sessions.retainOnStop() ? "복습 중단 · 나중에 이어하기" : "Anki 복습 종료");
        favoriteButtons.setVisibility(AnkiStudyService.active || CaptureService.active ? View.GONE : View.VISIBLE);
        for (int i=0; i<favoriteButtons.getChildCount(); i++) favoriteButtons.getChildAt(i).setEnabled(!waiting);
        studyButton.setEnabled(!CaptureService.active && (!waiting || AnkiStudyService.active));
        int studyVisibility = AnkiStudyService.active && !AnkiStudyService.readOnly() ? View.VISIBLE : View.GONE;
        gradeActions.setVisibility(studyVisibility);
        AnkiStudyService.InputState shown = AnkiStudyService.localInputState();
        int controlMask = (1 << StudyKeys.UNDO) | (1 << StudyKeys.SAVE) | (1 << StudyKeys.REDO) | (1 << StudyKeys.PAUSE);
        long available = (shown.mask & controlMask) != 0 ? shown.token : 0;
        if (gradeActionToken != available) {
            gradeActionToken = available;
            submittedGradeToken = 0;
            bindGradeAction(undoButton, available, StudyKeys.UNDO);
            bindGradeAction(saveButton, available, StudyKeys.SAVE);
            bindGradeAction(redoButton, available, StudyKeys.REDO);
            bindGradeAction(pauseButton, available, StudyKeys.PAUSE);
        }
        boolean ready = AnkiStudyService.active && available != 0 && available != submittedGradeToken;
        undoButton.setEnabled(ready && (shown.mask & (1 << StudyKeys.UNDO)) != 0);
        redoButton.setVisibility((shown.mask & (1 << StudyKeys.REDO)) != 0 ? View.VISIBLE : View.GONE);
        redoButton.setEnabled(ready && (shown.mask & (1 << StudyKeys.REDO)) != 0);
        pauseButton.setVisibility(studyVisibility == View.VISIBLE && (shown.mask & (1 << StudyKeys.PAUSE)) != 0 ? View.VISIBLE : View.GONE);
        pauseButton.setText(shown.mask == (1 << StudyKeys.PAUSE) ? "복습 재개" : "일시정지");
        pauseButton.setEnabled(ready && (shown.mask & (1 << StudyKeys.PAUSE)) != 0);
        saveButton.setEnabled(ready && (shown.mask & (1 << StudyKeys.SAVE)) != 0);
        showSaveResult();
        useProximity.setVisibility(studyVisibility);
        pocketButton.setVisibility(studyVisibility);
        pocketHelp.setVisibility(studyVisibility);
        lastInput.setVisibility(studyVisibility);
        if (!AnkiStudyService.active) {
            lastInput.setText("");
        } else if (lastInput.length() == 0) {
            lastInput.setText("워치에 질문이 보이면 Zero 2 버튼을 누르세요. 이곳에서 받은 입력을 확인할 수 있습니다.");
        }
    }

    private void bindGradeAction(Button button, long token, int action) {
        button.cancelPendingInputEvents();
        button.setPressed(false);
        button.setOnClickListener(token == 0 ? null : v -> {
            if (token != gradeActionToken || token == submittedGradeToken) return;
            submittedGradeToken = token;
            saveButton.setEnabled(false);
            undoButton.setEnabled(false);
            redoButton.setEnabled(false);
            pauseButton.setEnabled(false);
            AnkiStudyService.submitLocalInput(token, action);
        });
    }

    private void showSaveResult() {
        AnkiStudyService.SaveInfo info = AnkiStudyService.saveInfo(this);
        saveResult.setVisibility(info.text.isEmpty() ? View.GONE : View.VISIBLE);
        if (!info.text.contentEquals(saveResult.getText())) saveResult.setText(info.text);
        openReviewedCard.setVisibility(info.cardId > 0 ? View.VISIBLE : View.GONE);
        boolean separateVerified = info.verifiedCardId > 0 && info.verifiedCardId != info.cardId;
        openReviewedCard.setText(separateVerified ? "최근 평가를 시도한 카드 열기" : "AnkiDroid에서 카드 확인");
        if (info.cardId > 0) openReviewedCard.setOnClickListener(v -> openAnkiCard(info.cardId));
        openVerifiedCard.setVisibility(separateVerified ? View.VISIBLE : View.GONE);
        if (separateVerified) openVerifiedCard.setOnClickListener(v -> openAnkiCard(info.verifiedCardId));
        boolean recoverable = info.recoveryId != 0 && !AnkiStudyService.active && sessions.canRecoverLegacy();
        int visibility = recoverable ? View.VISIBLE : View.GONE;
        recoverGrade.setVisibility(visibility);
        discardGrade.setVisibility(visibility);
        if (recoverable) {
            boolean multiple = info.recoveryCount > 1;
            recoverGrade.setText(multiple ? "대기 중인 첫 평가 저장" : "대기 중인 평가 저장");
            discardGrade.setText(multiple ? "대기 중인 평가 전체 취소" : "대기 중인 평가 취소");
            recoverGrade.setEnabled(!info.busy);
            discardGrade.setEnabled(!info.busy);
            recoverGrade.setOnClickListener(v -> {
                recoverGrade.setEnabled(false);
                discardGrade.setEnabled(false);
                AnkiStudyService.requestRecoverySave(this, info.recoveryId);
            });
            discardGrade.setOnClickListener(v -> new AlertDialog.Builder(this)
                    .setTitle("대기 중인 평가를 취소할까요?")
                    .setMessage(multiple
                            ? "카드 " + info.recoveryCardId + "부터 대기 중인 평가 " + info.recoveryCount + "개를 모두 취소합니다."
                            : "카드 " + info.recoveryCardId + "의 대기 중인 평가를 취소합니다.")
                    .setPositiveButton(multiple ? "전체 취소" : "평가 취소", (d, w) ->
                            AnkiStudyService.discardRecovery(this, info.recoveryId))
                    .setNegativeButton("돌아가기", null).show());
        }
    }

    private void openAnkiCard(long cardId) {
        String search = "cid:" + cardId;
        ProviderInfo provider = getPackageManager().resolveContentProvider(AnkiReviewApi.AUTHORITY, 0);
        if (provider != null) {
            Uri browser = new Uri.Builder().scheme("anki").authority("x-callback-url").path("/browser")
                    .appendQueryParameter("search", search).build();
            try {
                startActivity(new Intent(Intent.ACTION_VIEW, browser).setPackage(provider.packageName));
                return;
            } catch (android.content.ActivityNotFoundException | SecurityException unavailable) {
                // Older AnkiDroid builds also support entering the card ID in the browser.
            }
        }
        new AlertDialog.Builder(this).setTitle("카드 복습 기록 확인")
                .setMessage("AnkiDroid의 카드 탐색기에서 " + search
                        + " 로 검색한 뒤, 해당 카드를 선택하고 카드 정보를 여세요.")
                .setPositiveButton("닫기", null).show();
    }

    void sessionMessage(String message) { state.setText(message); }

    private void renderFavorites() {
        favoriteButtons.removeAllViews();
        for (FavoriteDecks.Entry entry : favorites.entries()) {
            Button button = actionButton();
            button.setText("바로 복습 · " + entry.name);
            button.setOnClickListener(v -> { requestedDeck = entry.id; begin(Flow.FAVORITE); });
            add(favoriteButtons, button, 4);
        }
    }

    private void manageFavorites() {
        List<FavoriteDecks.Entry> entries = favorites.entries();
        String[] names = new String[entries.size()];
        for (int i=0; i<entries.size(); i++) names[i] = entries.get(i).name;
        AlertDialog.Builder dialog = new AlertDialog.Builder(this).setTitle("즐겨찾는 덱 관리")
                .setPositiveButton("덱 추가", (d,w) -> begin(Flow.FAVORITES)).setNegativeButton("닫기", null);
        if (entries.isEmpty()) dialog.setMessage("자주 복습하는 덱을 추가하면 첫 화면에서 바로 시작할 수 있습니다.");
        else dialog.setItems(names, (d,i) -> new AlertDialog.Builder(this).setTitle(names[i])
                .setMessage("즐겨찾기에서 이 덱을 뺄까요?").setNegativeButton("돌아가기", null)
                .setPositiveButton("즐겨찾기에서 빼기", (ignored,w) -> {
                    favorites.remove(entries.get(i).id); renderFavorites(); showStatus();
                }).show());
        dialog.show();
    }

    void beginJournal(GradeJournal.Session session, boolean readOnly) {
        requestedDeck = session.deck;
        requestedSession = session.id;
        selectedAddress = session.address;
        begin(readOnly ? Flow.RECAP : Flow.RESUME);
    }

    private void begin(Flow requested) {
        if (requested != Flow.FAVORITES && (waiting || CaptureService.active || AnkiStudyService.active)) return;
        if ((requested == Flow.STUDY || requested == Flow.FAVORITE) && sessions.unfinished()) {
            state.setText("먼저 ‘중단한 복습 이어하기’로 돌아가거나 ‘중단한 복습 끝내기’를 선택하세요.");
            return;
        }
        deckRequest++;
        flow = requested;
        studySelected = flow != Flow.SHARE;
        if (flow != Flow.RESUME && flow != Flow.RECAP) requestedSession = 0;
        List<String> permissions = new ArrayList<>();
        if (needsAnki()) {
            if (getPackageManager().resolveContentProvider(AnkiReviewApi.AUTHORITY, 0) == null) {
                state.setText("휴대폰에 AnkiDroid를 설치하고 덱을 한 번 연 뒤 다시 시도하세요.");
                return;
            }
            if (checkSelfPermission(AnkiReviewApi.PERMISSION) != PackageManager.PERMISSION_GRANTED)
                permissions.add(AnkiReviewApi.PERMISSION);
        }
        if (needsWatch() && Build.VERSION.SDK_INT >= 31
                && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED)
            permissions.add(Manifest.permission.BLUETOOTH_CONNECT);
        if (needsWatch() && Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                && !getPreferences(MODE_PRIVATE).getBoolean("notificationAsked", false)) {
            permissions.add(Manifest.permission.POST_NOTIFICATIONS);
            getPreferences(MODE_PRIVATE).edit().putBoolean("notificationAsked", true).apply();
        }
        if (!permissions.isEmpty()) requestPermissions(permissions.toArray(new String[0]), PERMISSIONS);
        else proceed();
    }

    private boolean needsAnki() { return flow != Flow.SHARE && flow != Flow.RECAP; }
    private boolean needsWatch() { return flow != Flow.FAVORITES; }

    @Override public void onRequestPermissionsResult(int request, String[] names, int[] results) {
        super.onRequestPermissionsResult(request, names, results);
        if (request != PERMISSIONS || results.length == 0) return;
        if (needsWatch() && Build.VERSION.SDK_INT >= 31
                && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            state.setText("워치를 사용하려면 휴대폰 설정에서 손목 화면의 ‘근처 기기’ 권한을 허용해 주세요.");
            return;
        }
        if (needsAnki() && checkSelfPermission(AnkiReviewApi.PERMISSION) != PackageManager.PERMISSION_GRANTED) {
            state.setText("Anki 복습에는 AnkiDroid 데이터 접근 권한이 필요합니다. 휴대폰 설정 → 앱 → 손목 화면 → 권한에서 허용하세요.");
            return;
        }
        proceed();
    }

    private void proceed() {
        if (flow == Flow.FAVORITES) { chooseDeck(); return; }
        if (CaptureService.active || AnkiStudyService.active) return;
        BluetoothManager manager = getSystemService(BluetoothManager.class);
        BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
        try {
            if (adapter == null || !adapter.isEnabled()) {
                state.setText("휴대폰의 블루투스를 켠 뒤 다시 시도하세요.");
                return;
            }
            List<BluetoothDevice> devices = new ArrayList<>(adapter.getBondedDevices());
            boolean retained = flow == Flow.RESUME || flow == Flow.RECAP;
            String preferred = retained ? selectedAddress : flow == Flow.FAVORITE ? favorites.watch() : "";
            for (BluetoothDevice device : devices) {
                if (device.getAddress().equals(preferred)) {
                    selectedAddress = preferred;
                    watchSelected();
                    return;
                }
            }
            if (retained) {
                state.setText("이 복습에 사용한 워치가 페어링되어 있지 않습니다. 같은 워치를 다시 연결하세요.");
                return;
            }
            if (devices.isEmpty()) {
                state.setText("페어링된 기기가 없습니다. Galaxy Wearable에서 워치를 먼저 연결하세요.");
                return;
            }
            String[] labels = new String[devices.size()];
            for (int i=0;i<labels.length;i++) {
                BluetoothDevice device = devices.get(i);
                String name = device.getName();
                labels[i] = (name == null || name.isEmpty() ? "이름 없는 기기" : name) + "\n" + device.getAddress();
            }
            new AlertDialog.Builder(this).setTitle(studySelected ? "복습할 워치" : "화면을 보낼 워치")
                    .setItems(labels,(d,i) -> { selectedAddress = devices.get(i).getAddress(); watchSelected(); })
                    .setNegativeButton("취소",null).show();
        } catch (SecurityException revoked) {
            state.setText("휴대폰 설정에서 손목 화면의 ‘근처 기기’ 권한을 허용한 뒤 다시 시도하세요.");
        }
    }

    private void watchSelected() {
        if (flow == Flow.SHARE) {
            MediaProjectionManager projection = getSystemService(MediaProjectionManager.class);
            waiting = true;
            showStatus();
            startActivityForResult(projection.createScreenCaptureIntent(), CAPTURE);
        } else if (flow == Flow.RESUME || flow == Flow.RECAP) {
            startStudy(requestedDeck);
        } else {
            chooseDeck();
        }
    }

    private void chooseDeck() {
        int generation = ++deckRequest;
        waiting = true;
        showStatus();
        state.setText("AnkiDroid에서 덱을 불러오는 중입니다.");
        new Thread(() -> {
            try {
                List<AnkiReviewApi.Deck> decks = new AnkiReviewApi(getApplicationContext()).decks();
                runOnUiThread(() -> {
                    if (!canChooseDeck(generation)) return;
                    if (decks.isEmpty()) {
                        state.setText("AnkiDroid에 덱이 없습니다. 휴대폰에서 단어장을 먼저 여세요.");
                        return;
                    }
                    if (flow == Flow.FAVORITE) {
                        for (AnkiReviewApi.Deck deck : decks) if (deck.id == requestedDeck) {
                            favorites.put(deck.id, deck.name); renderFavorites(); startStudy(deck.id); return;
                        }
                        new AlertDialog.Builder(this).setTitle("즐겨찾는 덱을 찾을 수 없습니다")
                                .setMessage("덱이 삭제되었거나 다른 컬렉션이 열려 있습니다. 복습할 덱을 다시 고르세요.")
                                .setNegativeButton("취소", null).setPositiveButton("덱 다시 선택", (d,w) -> {
                                    flow = Flow.STUDY; showDecks(decks);
                                }).show();
                    } else showDecks(decks);
                });
            } catch (RuntimeException failure) {
                runOnUiThread(() -> {
                    if (canChooseDeck(generation)) state.setText("덱을 읽을 수 없습니다. AnkiDroid를 열고 데이터 접근 권한을 확인하세요.");
                });
            }
        }, "WristScreen-DeckList").start();
    }

    private void showDecks(List<AnkiReviewApi.Deck> decks) {
        boolean edit = flow == Flow.FAVORITES;
        String[] names = new String[decks.size()];
        for (int i=0; i<names.length; i++) names[i] = decks.get(i).name;
        if (edit) {
            boolean[] checked = new boolean[names.length];
            for (int i=0;i<names.length;i++) checked[i] = favorites.contains(decks.get(i).id);
            new AlertDialog.Builder(this).setTitle("즐겨찾는 덱 선택").setMultiChoiceItems(names,checked,
                    (d,i,selected) -> checked[i]=selected).setPositiveButton("저장",(d,w) -> {
                for (int i=0;i<names.length;i++) {
                    if (checked[i]) favorites.put(decks.get(i).id, names[i]); else favorites.remove(decks.get(i).id);
                }
                renderFavorites(); showStatus();
            }).setNegativeButton("취소",null).show();
        } else {
            new AlertDialog.Builder(this).setTitle("복습할 Anki 덱").setItems(names,
                    (d,i) -> startStudy(decks.get(i).id)).setNegativeButton("취소",null).show();
        }
    }

    private boolean canChooseDeck(int generation) {
        if (generation != deckRequest || isFinishing() || isDestroyed()) return false;
        waiting = false;
        showStatus();
        return hasStarted && (flow == Flow.FAVORITES || !AnkiStudyService.active && !CaptureService.active);
    }

    private void startStudy(long deckId) {
        try {
            if (CaptureService.active || AnkiStudyService.active) return;
            Intent service = new Intent(this, AnkiStudyService.class)
                    .putExtra("address", selectedAddress).putExtra("deckId", deckId);
            if (flow == Flow.RESUME) service.putExtra("resumeSessionId", requestedSession);
            if (flow == Flow.RECAP) service.putExtra("readOnlySessionId", requestedSession);
            waiting = true;
            showStatus();
            startForegroundService(service);
            if (flow != Flow.RECAP) favorites.rememberWatch(selectedAddress);
        } catch (RuntimeException unavailable) {
            waiting = false;
            showStatus();
            state.setText("Anki 복습 서비스를 시작하지 못했습니다. 앱을 다시 열어 주세요.");
        }
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request != CAPTURE) return;
        waiting = false;
        showStatus();
        if (result != RESULT_OK || data == null || selectedAddress == null) {
            state.setText("화면 공유를 시작하지 않았습니다.");
            return;
        }
        Intent service = new Intent(this, CaptureService.class)
                .putExtra("address", selectedAddress).putExtra("consent", data);
        try {
            startForegroundService(service);
        } catch (RuntimeException error) {
            state.setText("화면 공유를 시작할 수 없습니다. 앱을 다시 열고 시도하세요.");
        }
    }
}
