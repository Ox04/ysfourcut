package com.example.booth;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.admin.DevicePolicyManager;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 토스 프론트 = 노트북 부스 리모컨 (iOS 앱처럼 보이고 움직이는 네이티브 UI).
 *
 * 노트북 부스 화면과 같은 단계(시작 → 촬영 → 편집 → 결과)를 위에 보여 주고, 지금 단계에 맞는 화면 하나만
 * 아래에 띄운다. 상태는 PC 호스트의 GET /api/remote/state(부스가 올린 값)를 0.5초마다 물어서 그리고,
 * 버튼은 POST /api/remote/commands로 명령만 보낸다. 실행할지는 부스가 자기 화면을 보고 정한다.
 * 사진·카메라는 노트북에서만 다룬다. 기기 127.0.0.1:4317은 adb reverse로 PC 호스트에 이어진다.
 *
 * - Device Owner면 잠금 모드(Lock Task)로 알림센터·최근 앱·다른 앱 실행을 막는다.
 * - 관리자: 큰 제목 "포토부스"를 2초 안에 5번 누르면 관리자 시트가 열린다.
 */
public class MainActivity extends Activity {

    // 노트북 부스(BoothShell)의 단계와 같은 이름·순서
    static final String[] STEP_IDS = {"start", "capture", "edit", "result"};
    static final String[] STEP_LABELS = {"시작", "촬영", "편집", "결과"};
    static final int ACCENT = 0xFFFF375F;
    static final int POLL_MS = 500;

    private final Host host = new Host();
    private final Handler main = new Handler(Looper.getMainLooper());
    private float density;
    private volatile boolean polling;

    private FrameLayout root;
    private FrameLayout homeWrap;
    private float homeRadius;
    private TextView dateLabel;
    private TextView linkLabel;
    private View linkDot;
    private TextView errorLabel;
    private StepBar stepBar;
    private FrameLayout stage;

    /** 지금 띄운 단계 화면. 같은 화면이면 다시 만들지 않고 값만 바꾼다(애니메이션이 끊기지 않게). */
    private String pageKey;
    private Updater updater;
    private int pageIndex = -1;

    interface Updater {
        void update(JSONObject state);
    }

    private Sheet sheet; // 지금 열린 시트

    private void enableAdbWifi() {
        // 권한(WRITE_SECURE_SETTINGS, build.sh install이 pm grant)이 없으면 아무것도 안 한다.
        try { android.provider.Settings.Global.putInt(getContentResolver(), "adb_wifi_enabled", 1); }
        catch (SecurityException ignored) { }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        Ui.loadFonts(this);
        // 홈 앱이라 부팅마다 열린다. 안드로이드가 재부팅 때 끄는 무선 디버깅을 다시 켜서
        // 페어링된 PC adb가 mDNS로 자동 재접속하게 한다. Wi-Fi가 붙기 전에 켜면 안드로이드가
        // 도로 끄므로 Wi-Fi가 붙을 때마다 다시 켠다.
        enableAdbWifi();
        getSystemService(android.net.ConnectivityManager.class).registerNetworkCallback(
            new android.net.NetworkRequest.Builder().addTransportType(android.net.NetworkCapabilities.TRANSPORT_WIFI).build(),
            new android.net.ConnectivityManager.NetworkCallback() {
                @Override public void onAvailable(android.net.Network n) {
                    enableAdbWifi();
                    new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(MainActivity.this::enableAdbWifi, 5000);
                }
            });
        density = getResources().getDisplayMetrics().density;
        setContentView(buildHome());
        render(null, null);
        tick();
        startPolling();
    }

    private int dp(float v) {
        return Math.round(v * density);
    }

    // =====================================================================
    // 메인 화면: 제목 + 연결 표시 + 단계 막대 + 지금 단계 화면
    // =====================================================================

    private View buildHome() {
        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        homeWrap = new FrameLayout(this);
        homeWrap.setBackgroundColor(Ios.GROUPED_BG);
        homeWrap.setClipToOutline(true);
        homeWrap.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), homeRadius);
            }
        });
        root.addView(homeWrap, match());

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setClipChildren(false);
        col.setPadding(dp(20), dp(22), dp(20), dp(20));
        homeWrap.addView(col, match());

        dateLabel = text("", 13, Ios.LABEL2, Ui.semibold);
        col.addView(dateLabel);

        LinearLayout titleRow = new LinearLayout(this);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);
        titleRow.setPadding(0, dp(2), 0, dp(12));
        TextView title = text("포토부스", 34, Ios.LABEL, Ui.bold);
        title.setLetterSpacing(-0.01f);
        title.setOnClickListener(v -> onAdminTap());
        titleRow.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        // 연결 표시 알약
        LinearLayout pill = new LinearLayout(this);
        pill.setGravity(Gravity.CENTER_VERTICAL);
        pill.setPadding(dp(12), dp(7), dp(14), dp(7));
        pill.setBackground(fill(Ios.CARD, 16));
        linkDot = new View(this);
        pill.addView(linkDot, new LinearLayout.LayoutParams(dp(8), dp(8)));
        linkLabel = text("", 13, Ios.LABEL2, Ui.semibold);
        linkLabel.setPadding(dp(7), 0, 0, 0);
        pill.addView(linkLabel);
        titleRow.addView(pill);
        col.addView(titleRow);

        stepBar = new StepBar(this);
        col.addView(stepBar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(66)));

        stage = new FrameLayout(this);
        stage.setClipChildren(false);
        LinearLayout.LayoutParams sl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        sl.topMargin = dp(12);
        col.addView(stage, sl);

        errorLabel = text("", 14, Ios.RED, Ui.medium);
        errorLabel.setGravity(Gravity.CENTER);
        errorLabel.setPadding(0, dp(10), 0, 0);
        errorLabel.setVisibility(View.GONE);
        col.addView(errorLabel);
        return root;
    }

    // ---------------- 상태 받기 ----------------

    private void startPolling() {
        polling = true;
        Thread t = new Thread(() -> {
            while (polling) {
                JSONObject r = null;
                String err = null;
                try {
                    r = host.remoteState();
                } catch (Host.HostError e) {
                    err = e.getMessage();
                }
                final JSONObject fr = r;
                final String fe = err;
                main.post(() -> render(fr, fe));
                SystemClock.sleep(POLL_MS);
            }
        }, "remote-poll");
        t.setDaemon(true);
        t.start();
    }

    private void render(JSONObject r, String hostError) {
        JSONObject state = r != null && r.optBoolean("boothOnline") ? r.optJSONObject("state") : null;
        if (hostError != null) setLink(Ios.GRAY, "노트북 연결 중");
        else if (r == null) setLink(Ios.GRAY, "연결 확인 중");
        else if (state == null) setLink(Ios.ORANGE, "부스 화면 대기");
        else setLink(Ios.GREEN, "부스와 연결됨");

        String step = state == null ? null : state.optString("step");
        int index = indexOf(step);
        stepBar.setStep(index);

        String key;
        if (state == null) key = hostError != null ? "nohost" : "offline";
        else if ("edit".equals(step)) key = "edit" + styleIds(state);
        else key = step;
        if (!key.equals(pageKey)) {
            int dir = index >= pageIndex ? 1 : -1;
            pageKey = key;
            pageIndex = index;
            View page;
            if (state == null) page = offlinePage(hostError != null);
            else if ("capture".equals(step)) page = capturePage();
            else if ("edit".equals(step)) page = editPage(state);
            else if ("result".equals(step)) page = resultPage();
            else page = startPage();
            swapPage(page, dir);
        }
        if (updater != null && state != null) updater.update(state);
    }

    private void setLink(int color, String label) {
        linkDot.setBackground(oval(color));
        linkLabel.setText(label);
    }

    private static int indexOf(String step) {
        for (int i = 0; i < STEP_IDS.length; i++) if (STEP_IDS[i].equals(step)) return i;
        return -1;
    }

    private static String styleIds(JSONObject state) {
        JSONArray a = state.optJSONArray("styles");
        StringBuilder b = new StringBuilder();
        for (int i = 0; a != null && i < a.length(); i++) b.append('|').append(a.optJSONObject(i).optString("id"));
        return b.toString();
    }

    private static String str(JSONObject o, String k) {
        return o.isNull(k) ? null : o.optString(k);
    }

    /** 새 단계 화면이 옆에서 미끄러져 들어오고, 이전 화면은 반대쪽으로 빠진다. */
    private void swapPage(View next, int dir) {
        while (stage.getChildCount() > 1) stage.removeViewAt(0); // 빠르게 바뀌면 남은 것 정리
        View old = stage.getChildCount() > 0 ? stage.getChildAt(0) : null;
        if (old != null) {
            old.animate().alpha(0f).translationX(-dir * dp(48)).setDuration(170)
                    .withEndAction(() -> stage.removeView(old)).start();
        }
        stage.addView(next, match());
        float off = dp(48) * dir;
        next.setAlpha(0f);
        next.setTranslationX(off);
        new Spring(1f, 230f, 0.84f, p -> {
            next.setTranslationX(p * off);
            next.setAlpha(Ui.clamp(1f - p, 0, 1));
        }).animateTo(0f);
    }

    private void send(String command, String arg) {
        root.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
        new Thread(() -> {
            try {
                host.remoteSend(command, arg);
            } catch (Host.HostError e) {
                main.post(() -> showError(e.getMessage() == null || e.getMessage().isEmpty()
                        ? "명령을 보내지 못했어요" : e.getMessage()));
            }
        }).start();
    }

    private final Runnable hideError = () -> errorLabel.setVisibility(View.GONE);

    private void showError(String message) {
        errorLabel.setText(message);
        errorLabel.setVisibility(View.VISIBLE);
        main.removeCallbacks(hideError);
        main.postDelayed(hideError, 4000);
    }

    // =====================================================================
    // 단계 화면들
    // =====================================================================

    private View offlinePage(boolean noHost) {
        updater = null;
        LinearLayout page = page();
        LinearLayout c = card();
        c.setGravity(Gravity.CENTER);
        FrameLayout icon = new FrameLayout(this);
        icon.setBackground(oval(Ios.FILL));
        icon.setPadding(dp(22), dp(22), dp(22), dp(22));
        icon.addView(new GlyphView(this, noHost ? Ui.G_WIFI : Ui.G_CAMERA, Ios.GRAY), match());
        c.addView(icon, new LinearLayout.LayoutParams(dp(96), dp(96)));
        TextView t = pageTitle(noHost ? "노트북에 연결하는 중" : "노트북 부스를 켜 주세요");
        t.setGravity(Gravity.CENTER);
        t.setPadding(0, dp(24), 0, 0);
        c.addView(t);
        TextView s = pageSub(noHost
                ? "PC 출력 프로그램이 켜져 있고 이 기기와 adb로 이어져 있어야 해요."
                : "노트북 브라우저에서 부스 화면이 열려 있어야 리모컨이 동작해요.");
        s.setGravity(Gravity.CENTER);
        c.addView(s);
        page.addView(c, weight());
        return page;
    }

    private View startPage() {
        LinearLayout page = page();

        // 위에서 아래로 쌓는다: 머리글 → 셔터(남는 공간만큼, 화면 밀도가 달라도 글자와 겹치지 않게) → 제목
        LinearLayout hero = new LinearLayout(this);
        hero.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[]{0xFFFF375F, 0xFFFF6B3D, 0xFFFF9F0A});
        g.setCornerRadius(dp(22));
        hero.setBackground(g);
        hero.setPadding(dp(22), dp(18), dp(22), dp(20));

        LinearLayout head = new LinearLayout(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.addView(new GlyphView(this, Ui.G_CAMERA, 0xE6FFFFFF), new LinearLayout.LayoutParams(dp(18), dp(18)));
        TextView ht = text("노트북 카메라로 찍어요", 15, 0xE6FFFFFF, Ui.semibold);
        ht.setPadding(dp(6), 0, 0, 0);
        head.addView(ht);
        hero.addView(head);

        LinearLayout.LayoutParams shl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        shl.topMargin = dp(10);
        shl.bottomMargin = dp(10);
        hero.addView(new ShutterView(this), shl);

        TextView big = text("네 컷 촬영 시작", 28, Color.WHITE, Ui.bold);
        big.setLetterSpacing(-0.01f);
        hero.addView(big);
        TextView sub = text("", 15, 0xD9FFFFFF, Ui.medium);
        sub.setPadding(0, dp(6), 0, 0);
        hero.addView(sub);
        pressable(hero, () -> send("start", null));
        page.addView(hero, weight());

        // 시작 화면은 버튼 하나. 그림체·출력은 다음 단계에서 고른다.
        copies = 1;
        updater = s -> {
            boolean ready = s.optBoolean("cameraReady");
            String art = styleName(s, MASCOT);
            sub.setText(!ready ? "노트북 카메라를 켜는 중이에요…"
                    : art != null ? "찍고 나면 " + art + josa(art) + " 바꿔 드려요" : "카메라를 보고 눌러 주세요");
            enable(hero, ready);
        };
        return page;
    }

    /** 촬영이 끝나면 부스가 자동으로 고르는 그림체(BoothFlow DEFAULT_ART_STYLE과 같다) */
    static final String MASCOT = "mascot";

    /** 편집 화면에서 고른 출력 장수(1~3). 시작 화면으로 돌아가면 1로. */
    private int copies = 1;

    private static String styleName(JSONObject s, String id) {
        JSONArray a = s.optJSONArray("styles");
        for (int i = 0; a != null && i < a.length(); i++) {
            JSONObject o = a.optJSONObject(i);
            if (o != null && id != null && id.equals(o.optString("id"))) return o.optString("name");
        }
        return null;
    }

    /** 받침이 있으면 '으로', 없거나 ㄹ이면 '로' */
    static String josa(String word) {
        char ch = word.isEmpty() ? 'a' : word.charAt(word.length() - 1);
        if (ch < 0xAC00 || ch > 0xD7A3) return "(으)로";
        int jong = (ch - 0xAC00) % 28;
        return jong == 0 || jong == 8 ? "로" : "으로";
    }

    private View capturePage() {
        LinearLayout page = page();
        LinearLayout c = card();
        c.setGravity(Gravity.CENTER_HORIZONTAL);
        TextView cutText = text("", 22, Ios.LABEL, Ui.bold);
        cutText.setGravity(Gravity.CENTER);
        c.addView(cutText);
        TextView hint = pageSub("노트북 카메라를 봐 주세요");
        hint.setGravity(Gravity.CENTER);
        hint.setPadding(0, dp(6), 0, 0);
        c.addView(hint);
        CountRing ring = new CountRing(this);
        LinearLayout.LayoutParams rl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        rl.topMargin = dp(16);
        rl.bottomMargin = dp(20);
        c.addView(ring, rl);
        CutSlots slots = new CutSlots(this);
        c.addView(slots, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(72)));
        page.addView(c, weight());

        page.addView(button("촬영 그만두기", Ios.RED, Ios.CARD, () -> send("home", null)), buttonLp(dp(14)));

        updater = s -> {
            int cut = s.optInt("cut"), cuts = Math.max(1, s.optInt("cuts", 4));
            cutText.setText(cuts == 1 ? "한 장 찍어요" : cut + "번째 컷 / " + cuts);
            slots.set(cut, cuts);
            ring.set(s.isNull("countdown") ? null : s.optInt("countdown"));
        };
        return page;
    }

    private View editPage(JSONObject first) {
        LinearLayout page = page();

        // 위: 상태 카드. 그림으로 바꾸는 동안은 움직이는 로딩, 끝나면 완료 표시.
        LinearLayout c = card();
        c.setGravity(Gravity.CENTER_HORIZONTAL);
        ArtLoader loader = new ArtLoader(this);
        LinearLayout.LayoutParams ll = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        ll.bottomMargin = dp(18);
        c.addView(loader, ll);
        TextView title = pageTitle("");
        title.setGravity(Gravity.CENTER);
        c.addView(title);
        TextView sub = pageSub("");
        sub.setGravity(Gravity.CENTER);
        c.addView(sub);
        page.addView(c, weight());

        // 아래: 그림체 타일(두 줄로)
        JSONArray styles = first.optJSONArray("styles");
        final int n = styles == null ? 0 : styles.length();
        final String[] ids = new String[n + 1];
        final FrameLayout[] tiles = new FrameLayout[n + 1];
        final GlyphView[] checks = new GlyphView[n + 1];
        if (n > 0) {
            TextView h = sectionHeader("그림체");
            h.setPadding(dp(16), dp(18), dp(16), dp(8));
            page.addView(h);
            LinearLayout grid = new LinearLayout(this);
            grid.setOrientation(LinearLayout.VERTICAL);
            LinearLayout row = null;
            for (int i = 0; i <= n; i++) {
                ids[i] = i == 0 ? "photo" : styles.optJSONObject(i - 1).optString("id");
                String name = i == 0 ? "사진 그대로" : styles.optJSONObject(i - 1).optString("name");
                checks[i] = new GlyphView(this, Ui.G_CHECK, Color.WHITE);
                tiles[i] = styleTile(i == 0 ? Ui.G_CAMERA : Ui.G_SPARKLE, name, checks[i]);
                final String id = ids[i];
                final FrameLayout tile = tiles[i];
                Ui.pressable(tile, 0.96f, () -> { if (tile.isEnabled()) send("style", id); });
                if (i % 2 == 0) {
                    row = new LinearLayout(this);
                    LinearLayout.LayoutParams rp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(64));
                    if (i > 0) rp.topMargin = dp(12);
                    grid.addView(row, rp);
                }
                LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
                if (i % 2 == 1) tp.leftMargin = dp(12);
                row.addView(tile, tp);
            }
            if (n % 2 == 0) { // 홀수 개면 빈칸으로 줄을 맞춘다
                LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(0, 1, 1f);
                tp.leftMargin = dp(12);
                row.addView(new View(this), tp);
            }
            page.addView(grid);
        }

        // 장수: − / + 로 1~3장. 부스가 한 장씩 이어서 뽑는다.
        LinearLayout copiesRow = new LinearLayout(this);
        copiesRow.setGravity(Gravity.CENTER_VERTICAL);
        copiesRow.setBackground(fill(Ios.CARD, 16));
        copiesRow.setPadding(dp(18), 0, dp(8), 0);
        copiesRow.addView(text("장수", 18, Ios.LABEL, Ui.semibold),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView count = text(copies + "장", 20, Ios.LABEL, Ui.bold);
        count.setGravity(Gravity.CENTER);
        TextView minus = button("−", Ios.BLUE, Ios.FILL, null);
        TextView plus = button("+", Ios.BLUE, Ios.FILL, null);
        minus.setTextSize(24);
        plus.setTextSize(24);
        Runnable paint = () -> {
            count.setText(copies + "장");
            enable(minus, copies > 1);
            enable(plus, copies < 3);
        };
        pressable(minus, () -> { if (copies > 1) copies--; paint.run(); });
        pressable(plus, () -> { if (copies < 3) copies++; paint.run(); });
        copiesRow.addView(minus, new LinearLayout.LayoutParams(dp(52), dp(44)));
        copiesRow.addView(count, new LinearLayout.LayoutParams(dp(64), ViewGroup.LayoutParams.WRAP_CONTENT));
        copiesRow.addView(plus, new LinearLayout.LayoutParams(dp(52), dp(44)));
        paint.run();
        page.addView(copiesRow, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(60)) {{ topMargin = dp(14); }});

        TextView print = button("출력하기", Color.WHITE, Ios.BLUE, () -> send("print", String.valueOf(copies)));
        page.addView(print, buttonLp(dp(10)));
        LinearLayout pair = new LinearLayout(this);
        pair.addView(button("다시 찍기", Ios.BLUE, Ios.CARD, () -> send("retake", null)),
                new LinearLayout.LayoutParams(0, dp(60), 1f));
        LinearLayout.LayoutParams hl = new LinearLayout.LayoutParams(0, dp(60), 1f);
        hl.leftMargin = dp(12);
        pair.addView(button("처음으로", Ios.RED, Ios.CARD, () -> send("home", null)), hl);
        page.addView(pair, buttonLp(dp(12)));

        final long[] workingSince = {0};
        updater = s -> {
            boolean ready = s.optBoolean("printReady");
            boolean working = s.optBoolean("artWorking");
            String msg = str(s, "message");
            String art = str(s, "artStyle");
            if (working) {
                if (workingSince[0] == 0) workingSince[0] = SystemClock.elapsedRealtime();
                long sec = (SystemClock.elapsedRealtime() - workingSince[0]) / 1000;
                String name = styleName(s, art);
                title.setText((name != null ? name + josa(name) : "그림으로") + " 바꾸는 중");
                sub.setText("AI가 네 컷을 그리고 있어요 · " + sec + "초");
                loader.setMode(ArtLoader.WORKING);
            } else {
                workingSince[0] = 0;
                boolean trouble = !ready && msg != null;
                title.setText(trouble ? "확인이 필요해요" : ready ? "잘 나왔어요!" : "미리보기를 만드는 중");
                sub.setText(msg != null ? msg : ready ? "노트북 화면에서 미리보기를 확인하세요." : "잠깐만 기다려 주세요");
                loader.setMode(trouble ? ArtLoader.TROUBLE : ready ? ArtLoader.DONE : ArtLoader.WORKING);
            }
            String chosen = art == null ? "photo" : art;
            for (int i = 0; i < tiles.length; i++) {
                if (tiles[i] == null) continue;
                boolean on = ids[i].equals(chosen);
                tiles[i].setBackground(tileBg(on));
                ((View) checks[i].getTag()).setVisibility(on ? View.VISIBLE : View.INVISIBLE);
                tiles[i].setEnabled(!working);
                tiles[i].setAlpha(working && !on ? 0.4f : 1f);
            }
            enable(print, ready);
        };
        return page;
    }

    /** 그림체 타일: 왼쪽 심볼 + 이름, 고르면 파란 테두리와 오른쪽 위 체크 */
    private FrameLayout styleTile(int glyph, String name, GlyphView check) {
        FrameLayout t = new FrameLayout(this);
        t.setBackground(tileBg(false));
        LinearLayout in = new LinearLayout(this);
        in.setGravity(Gravity.CENTER_VERTICAL);
        in.setPadding(dp(16), 0, dp(36), 0);
        in.addView(settingsIcon(glyph, glyph == Ui.G_CAMERA ? Ios.GRAY : Ios.PURPLE));
        TextView label = text(name, 17, Ios.LABEL, Ui.semibold);
        label.setPadding(dp(12), 0, 0, 0);
        label.setMaxLines(2);
        in.addView(label);
        t.addView(in, match());
        FrameLayout badge = new FrameLayout(this);
        badge.setBackground(oval(Ios.BLUE));
        badge.setPadding(dp(4), dp(4), dp(4), dp(4));
        badge.addView(check, match());
        FrameLayout.LayoutParams bl = new FrameLayout.LayoutParams(dp(24), dp(24), Gravity.TOP | Gravity.END);
        bl.setMargins(0, dp(10), dp(10), 0);
        t.addView(badge, bl);
        check.setTag(badge); // 체크 표시 = 배지 전체가 보이고 숨는다
        badge.setVisibility(View.INVISIBLE);
        return t;
    }

    private GradientDrawable tileBg(boolean on) {
        GradientDrawable g = fill(on ? 0xFFEAF2FF : Ios.CARD, 16);
        if (on) g.setStroke(dp(2.5f), Ios.BLUE);
        return g;
    }

    private View resultPage() {
        LinearLayout page = page();
        LinearLayout c = card();
        c.setGravity(Gravity.CENTER_HORIZONTAL);
        ArtLoader badge = new ArtLoader(this);
        badge.receipt = true;
        LinearLayout.LayoutParams bl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        bl.bottomMargin = dp(18);
        c.addView(badge, bl);
        TextView title = text("", 32, Ios.LABEL, Ui.bold);
        title.setGravity(Gravity.CENTER);
        title.setLineSpacing(dp(4), 1f);
        c.addView(title);
        TextView sub = pageSub("");
        sub.setGravity(Gravity.CENTER);
        c.addView(sub);
        page.addView(c, weight());

        TextView home = button("처음으로", Color.WHITE, Ios.BLUE, () -> send("home", null));
        page.addView(home, buttonLp(dp(14)));
        // 사진 저장: 부스 화면에 QR 두 개(흑백 AI 그림·원본 사진)가 뜬다.
        TextView save = button("사진 저장 (QR)", Ios.BLUE, Ios.CARD, () -> send("share", null));
        LinearLayout pair = new LinearLayout(this);
        pair.addView(save, new LinearLayout.LayoutParams(0, dp(60), 1f));
        TextView again = button("", Ios.BLUE, Ios.CARD, () -> send("print", null));
        LinearLayout.LayoutParams al = new LinearLayout.LayoutParams(0, dp(60), 1f);
        al.leftMargin = dp(12);
        pair.addView(again, al);
        page.addView(pair, buttonLp(dp(12)));

        updater = s -> {
            String result = str(s, "result");
            boolean printing = s.optBoolean("printing");
            boolean done = "submitted".equals(result) || "rendered".equals(result);
            boolean failed = result != null && (result.contains("fail") || result.contains("unknown"));
            badge.setMode(done ? ArtLoader.DONE : failed ? ArtLoader.TROUBLE : ArtLoader.WORKING);
            title.setText(resultText(result));
            String msg = str(s, "message");
            int left = s.optInt("copiesLeft", 0);
            if (msg == null && left > 0) msg = "남은 " + left + "장도 이어서 뽑고 있어요";
            sub.setText(msg == null ? "" : msg);
            sub.setVisibility(msg == null ? View.GONE : View.VISIBLE);
            enable(home, !printing);
            again.setText(failed ? "다시 출력" : "한 장 더");
            again.setVisibility(done || failed ? View.VISIBLE : View.INVISIBLE);
            enable(again, !printing);
            String share = s.optString("share", "idle");
            save.setText("working".equals(share) ? "올리는 중…" : "ready".equals(share) ? "부스 화면 QR을 찍어요"
                    : "error".equals(share) ? "사진 저장 다시" : "사진 저장 (QR)");
            save.setVisibility(done ? View.VISIBLE : View.INVISIBLE);
            enable(save, !"working".equals(share) && !"ready".equals(share));
        };
        return page;
    }

    static String resultText(String result) {
        if (result == null) return "출력하는 중이에요";
        switch (result) {
            case "accepted": return "접수했어요";
            case "rendering": return "만드는 중이에요";
            case "submitted": return "프린터로 보냈어요";
            case "rendered": return "다 됐어요";
            case "virtual_failed": return "출력하지 못했어요";
            case "failed_before_submit": return "프린터에 보내지 못했어요";
            case "outcome_unknown": return "출력 결과를 확인할 수 없어요.\n종이를 확인해 주세요";
            default: return "출력하는 중이에요";
        }
    }

    // ---------------- 단계 화면 부품 ----------------

    private LinearLayout page() {
        LinearLayout p = new LinearLayout(this);
        p.setOrientation(LinearLayout.VERTICAL);
        p.setClipChildren(false);
        return p;
    }

    private LinearLayout card() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setBackground(fill(Ios.CARD, 22));
        c.setPadding(dp(24), dp(24), dp(24), dp(24));
        return c;
    }

    private LinearLayout.LayoutParams weight() {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
    }

    private LinearLayout.LayoutParams buttonLp(int top) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(60));
        lp.topMargin = top;
        return lp;
    }

    private TextView pageTitle(String s) {
        TextView t = text(s, 28, Ios.LABEL, Ui.bold);
        t.setLetterSpacing(-0.01f);
        t.setLineSpacing(dp(4), 1f);
        return t;
    }

    private TextView pageSub(String s) {
        TextView t = text(s, 17, Ios.LABEL2, Ui.regular);
        t.setPadding(0, dp(10), 0, 0);
        t.setLineSpacing(dp(4), 1f);
        return t;
    }

    private GradientDrawable fill(int color, int radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(radiusDp));
        return g;
    }

    private static GradientDrawable oval(int color) {
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.OVAL);
        g.setColor(color);
        return g;
    }

    /** iOS 큰 버튼: 둥근 사각형, 누르면 스프링 */
    private TextView button(String label, int textColor, int bg, Runnable onClick) {
        TextView b = text(label, 18, textColor, Ui.semibold);
        b.setGravity(Gravity.CENTER);
        b.setBackground(fill(bg, 16));
        pressable(b, onClick);
        return b;
    }

    private void pressable(View v, Runnable onClick) {
        v.setTag(onClick);
        Ui.pressable(v, 0.97f, onClick);
    }

    /** 꺼진 버튼은 흐려지고 눌리지 않는다(누름 애니메이션도 없다). */
    private void enable(View v, boolean on) {
        if (v.isEnabled() == on) return;
        v.setEnabled(on);
        v.setAlpha(on ? 1f : 0.4f);
        if (on) Ui.pressable(v, 0.97f, (Runnable) v.getTag());
        else v.setOnTouchListener((view, e) -> true);
    }

    private void pop(View v, float from) {
        new Spring(from, 420f, 0.5f, s -> {
            v.setScaleX(s);
            v.setScaleY(s);
        }).animateTo(1f);
    }

    // ---------------- 시계 ----------------

    private final SimpleDateFormat dateFmt = new SimpleDateFormat("M월 d일 EEEE", Locale.KOREA);

    private void tick() {
        dateLabel.setText(dateFmt.format(new Date()));
        main.postDelayed(this::tick, 30_000);
    }

    // =====================================================================
    // 시트
    // =====================================================================

    private void presentSheet(Sheet s) {
        if (sheet != null) return;
        sheet = s;
        s.setOnDismissedHook(() -> {
            if (sheet == s) sheet = null;
        });
        root.addView(s, match());
        s.post(s::show);
    }

    private final Sheet.Presenter presenter = p -> {
        // 뒤 화면이 살짝 작아지고 모서리가 둥글어짐 (iOS 페이지 시트)
        homeWrap.setPivotX(homeWrap.getWidth() / 2f);
        homeWrap.setPivotY(0);
        float s = 1f - 0.075f * p;
        homeWrap.setScaleX(s);
        homeWrap.setScaleY(s);
        homeWrap.setTranslationY(dp(18) * p);
        homeRadius = dp(12) * p;
        homeWrap.invalidateOutline();
        homeWrap.setAlpha(1f - 0.15f * p);
    };

    private void dismissSheet() {
        if (sheet != null) sheet.dismiss(null);
    }

    @Override
    public void onBackPressed() {
        if (sheet != null) dismissSheet();
        // 홈 앱이므로 그 외에는 뒤로 가기로 빠져나가지 않는다
    }

    // ---------------- 시트 안 공통 부품 ----------------

    private LinearLayout sheetBody() {
        LinearLayout b = new LinearLayout(this);
        b.setOrientation(LinearLayout.VERTICAL);
        b.setPadding(dp(20), dp(8), dp(20), dp(32));
        return b;
    }

    private TextView sectionHeader(String s) {
        TextView t = text(s, 13, Ios.LABEL2, Ui.regular);
        t.setPadding(dp(16), dp(22), dp(16), dp(7));
        return t;
    }

    private TextView sectionFooter(String s) {
        TextView t = text(s, 13, Ios.LABEL2, Ui.regular);
        t.setPadding(dp(16), dp(8), dp(16), 0);
        t.setLineSpacing(dp(3), 1f);
        return t;
    }

    private LinearLayout group() {
        LinearLayout g = new LinearLayout(this);
        g.setOrientation(LinearLayout.VERTICAL);
        g.setBackground(fill(Ios.CARD, 12));
        g.setClipToOutline(true);
        return g;
    }

    private View separator(int inset) {
        View d = new View(this);
        d.setBackgroundColor(Ios.SEPARATOR);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                Math.max(1, dp(0.5f)));
        lp.leftMargin = inset;
        d.setLayoutParams(lp);
        return d;
    }

    /** 그룹 목록 한 줄: [앞 그림] 글자 [뒤 그림] */
    private LinearLayout listRow(View leading, String label, View trailing) {
        LinearLayout r = new LinearLayout(this);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setMinimumHeight(dp(52));
        r.setPadding(dp(16), dp(8), dp(16), dp(8));
        if (leading != null) {
            r.addView(leading);
            View g = new View(this);
            r.addView(g, new LinearLayout.LayoutParams(dp(14), 1));
        }
        TextView t = text(label, 17, Ios.LABEL, Ui.regular);
        r.addView(t, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        if (trailing != null) r.addView(trailing);
        return r;
    }

    private View chevron() {
        return text("›", 24, Ios.LABEL3, Ui.medium);
    }

    /** 누르면 회색으로 살짝 칠해지는 iOS 목록 줄 */
    private void rowPressable(View r, Runnable onClick) {
        r.setOnTouchListener((v, e) -> {
            switch (e.getActionMasked()) {
                case android.view.MotionEvent.ACTION_DOWN:
                    v.setBackgroundColor(0xFFE5E5EA);
                    return true;
                case android.view.MotionEvent.ACTION_UP:
                    v.setBackgroundColor(Color.TRANSPARENT);
                    if (e.getX() >= 0 && e.getX() <= v.getWidth() && e.getY() >= 0 && e.getY() <= v.getHeight()) {
                        onClick.run();
                    }
                    return true;
                case android.view.MotionEvent.ACTION_CANCEL:
                    v.setBackgroundColor(Color.TRANSPARENT);
                    return true;
                default:
                    return true;
            }
        });
    }

    /** iOS 설정 앱처럼 색 네모 안의 흰 심볼 */
    private View settingsIcon(int glyph, int color) {
        FrameLayout f = new FrameLayout(this);
        f.setBackground(fill(color, 7));
        f.addView(new GlyphView(this, glyph, Color.WHITE), match());
        f.setLayoutParams(new LinearLayout.LayoutParams(dp(30), dp(30)));
        f.setPadding(dp(3), dp(3), dp(3), dp(3));
        return f;
    }

    // =====================================================================
    // 관리자 (큰 제목 5번 탭)
    // =====================================================================

    private int adminTaps = 0;
    private long firstTapAt = 0;

    private void onAdminTap() {
        long now = SystemClock.elapsedRealtime();
        if (now - firstTapAt > 2000) {
            firstTapAt = now;
            adminTaps = 0;
        }
        if (++adminTaps >= 5) {
            adminTaps = 0;
            openAdmin();
        }
    }

    private void openAdmin() {
        if (sheet != null) return;
        LinearLayout body = sheetBody();

        body.addView(sectionHeader("연결"));
        LinearLayout cg = group();
        TextView pcV = text("확인", 17, Ios.BLUE, Ui.regular);
        LinearLayout pc = listRow(settingsIcon(Ui.G_PRINTER, Ios.GREEN), "PC 출력 프로그램", pcV);
        rowPressable(pc, () -> {
            pcV.setText("확인 중…");
            new Thread(() -> {
                String v;
                try {
                    JSONObject p = host.profile();
                    v = ("physical".equals(p.optString("printerMode")) ? "실물 · " : "가상 · ")
                            + p.getJSONObject("profile").optString("displayName");
                } catch (Exception e) {
                    v = "연결 안 됨";
                }
                String fv = v;
                main.post(() -> pcV.setText(fv));
            }).start();
        });
        cg.addView(pc);
        body.addView(cg);
        body.addView(sectionFooter("PC와는 adb reverse로 연결해요(apps/toss-front/build.sh install)."));

        body.addView(sectionHeader("기기"));
        LinearLayout g = group();
        Object[][] rows = {
                {Ui.G_WIFI, Ios.BLUE, "Wi-Fi", Settings.ACTION_WIFI_SETTINGS},
                {Ui.G_WRENCH, Ios.GRAY, "개발자 옵션 (무선 디버깅)", Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS},
                {Ui.G_SUN, Ios.BLUE, "디스플레이", Settings.ACTION_DISPLAY_SETTINGS},
                {Ui.G_SPEAKER, Ios.PINK, "사운드", Settings.ACTION_SOUND_SETTINGS},
                {Ui.G_TIMER, Ios.GRAY, "날짜 및 시간", Settings.ACTION_DATE_SETTINGS}};
        for (Object[] row : rows) {
            final String action = (String) row[3];
            LinearLayout r = listRow(settingsIcon((Integer) row[0], (Integer) row[1]),
                    (String) row[2], chevron());
            rowPressable(r, () -> openSettings(action));
            g.addView(r);
            g.addView(separator(dp(60)));
        }
        LinearLayout all = listRow(settingsIcon(Ui.G_GEAR, Ios.GRAY), "전체 설정", chevron());
        rowPressable(all, () -> openSettings(Settings.ACTION_SETTINGS));
        g.addView(all);
        body.addView(g);
        body.addView(sectionFooter("설정 화면에서는 왼쪽 위 ← 로 돌아와요.\n"
                + "전체 설정 첫 화면에는 ← 가 없어서, 전원 버튼으로 화면을 껐다 켜면 돌아와요."));

        body.addView(sectionHeader("키오스크"));
        LinearLayout kg = group();
        LinearLayout kr = listRow(settingsIcon(Ui.G_GEAR, Ios.ORANGE),
                kioskPaused ? "키오스크 다시 잠그기" : "키오스크 잠시 풀기", null);
        rowPressable(kr, () -> {
            if (kioskPaused) {
                kioskPaused = false;
                enterKiosk();
            } else {
                kioskPaused = true;
                try {
                    stopLockTask();
                } catch (Exception ignored) {
                }
                if (dpm().isDeviceOwnerApp(getPackageName())) {
                    dpm().setStatusBarDisabled(new ComponentName(this, AdminReceiver.class), false);
                }
            }
            dismissSheet();
        });
        kg.addView(kr);
        body.addView(kg);
        body.addView(sectionFooter("풀면 알림센터·다른 앱을 쓸 수 있어요. 재부팅하면 다시 잠겨요."));
        Sheet admin = new Sheet(this, false, false, "관리자", "완료", null, body, presenter);
        admin.setModal(true);
        presentSheet(admin);
    }

    /**
     * 설정 하위 화면은 왼쪽 위 ← 로 Booth 에 돌아온다.
     * 설정 첫 화면은 ← 가 없어서, 전원 버튼으로 화면을 껐다 켜면 돌아오게 한다(10분 뒤 자동 복귀).
     */
    private void openSettings(String action) {
        try {
            startActivity(new Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_CLEAR_TASK));
        } catch (Exception e) {
            return;
        }
        if (!screenOffRegistered) {
            registerReceiver(screenOffReceiver, new IntentFilter(Intent.ACTION_SCREEN_OFF));
            screenOffRegistered = true;
        }
        main.removeCallbacks(autoReturn);
        main.postDelayed(autoReturn, 10 * 60 * 1000);
    }

    private boolean screenOffRegistered = false;

    private final BroadcastReceiver screenOffReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            backToBooth();
        }
    };

    private final Runnable autoReturn = this::backToBooth;

    private void stopWaitingForReturn() {
        main.removeCallbacks(autoReturn);
        if (screenOffRegistered) {
            try {
                unregisterReceiver(screenOffReceiver);
            } catch (Exception ignored) {
            }
            screenOffRegistered = false;
        }
    }

    private void backToBooth() {
        stopWaitingForReturn();
        // Device Owner라 백그라운드에서도 자기 화면을 앞으로 가져올 수 있다
        startActivity(new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT));
    }

    // =====================================================================
    // 키오스크 잠금 (Device Owner일 때만)
    // =====================================================================

    @Override
    protected void onResume() {
        super.onResume();
        enterKiosk();
        stopWaitingForReturn(); // Booth로 돌아왔으면 복귀 대기 정리
    }

    private DevicePolicyManager dpm() {
        return (DevicePolicyManager) getSystemService(Context.DEVICE_POLICY_SERVICE);
    }

    /** 관리자 시트에서 잠금을 잠시 푼 상태. 다음 재부팅이나 다시 잠그기 전까지 유지. */
    private static boolean kioskPaused = false;

    /** 잠금 모드: 알림센터·상단바·최근 앱·다른 앱 실행이 막힌다 */
    private void enterKiosk() {
        if (kioskPaused) return;
        if (!dpm().isDeviceOwnerApp(getPackageName())) return; // 아니면 몰입 모드만
        ComponentName admin = new ComponentName(this, AdminReceiver.class);
        DevicePolicyManager dpm = dpm();
        // 설정 앱도 허용해 둬야 관리자 시트에서 설정 하위 화면을 열 수 있다
        // 시스템 UI도 허용해야 "무선 디버깅 허용" 같은 시스템 확인 창이 뜬다
        // (알림센터는 아래 setStatusBarDisabled 로 계속 막힌다)
        dpm.setLockTaskPackages(admin, new String[]{getPackageName(), "com.android.settings",
                "com.android.systemui"});
        if (Build.VERSION.SDK_INT >= 28) {
            dpm.setLockTaskFeatures(admin, DevicePolicyManager.LOCK_TASK_FEATURE_NONE);
        }
        dpm.setStatusBarDisabled(admin, true);
        dpm.setKeyguardDisabled(admin, true); // 화면을 켜면 잠금화면 없이 바로 Booth
        ActivityManager am = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
        if (am.getLockTaskModeState() == ActivityManager.LOCK_TASK_MODE_NONE) {
            startLockTask();
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) hideSystemBars();
    }

    private void hideSystemBars() {
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        polling = false;
        stopWaitingForReturn();
        main.removeCallbacksAndMessages(null);
    }

    // =====================================================================
    // 작은 도우미
    // =====================================================================

    private TextView text(String s, float sp, int color, Typeface tf) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        t.setTypeface(tf);
        t.setIncludeFontPadding(false);
        return t;
    }

    private FrameLayout.LayoutParams match() {
        return new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
    }

    // ---------------- 직접 그리는 작은 뷰들 ----------------

    /** 심볼 하나만 그리는 뷰 */
    static final class GlyphView extends View {
        final int glyph;
        final int color;

        GlyphView(Context c, int glyph, int color) {
            super(c);
            this.glyph = glyph;
            this.color = color;
        }

        @Override
        protected void onDraw(Canvas c) {
            float s = Math.min(getWidth(), getHeight());
            Ui.drawGlyph(c, glyph, getWidth() / 2f, getHeight() / 2f, s, color, Color.alpha(color));
        }
    }

    /** 노트북 부스와 같은 4단계 막대. 지난 단계는 체크, 지금 단계는 강조, 막대는 스프링으로 차오른다. */
    final class StepBar extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint tp = new Paint(Paint.ANTI_ALIAS_FLAG);
        private int step = -1;
        private float shown = 0f;
        private final Spring spring = new Spring(0f, 260f, 0.8f, v -> {
            shown = v;
            invalidate();
        });

        StepBar(Context c) {
            super(c);
            tp.setTextAlign(Paint.Align.CENTER);
        }

        void setStep(int s) {
            if (s == step) return;
            step = s;
            spring.animateTo(Math.max(0, s));
            invalidate();
        }

        @Override
        protected void onDraw(Canvas c) {
            int n = STEP_IDS.length;
            float r = dp(16), pad = dp(34), cy = r + dp(4);
            float gap = (getWidth() - 2 * pad) / (n - 1);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(dp(3));
            p.setStrokeCap(Paint.Cap.ROUND);
            p.setColor(0xFFE0E0E5);
            c.drawLine(pad, cy, pad + gap * (n - 1), cy, p);
            if (step >= 0) {
                p.setColor(ACCENT);
                c.drawLine(pad, cy, pad + gap * shown, cy, p);
            }
            p.setStyle(Paint.Style.FILL);
            for (int i = 0; i < n; i++) {
                float cx = pad + gap * i;
                boolean done = step >= 0 && i < step, now = i == step;
                if (now) {
                    p.setColor(0x33FF375F);
                    c.drawCircle(cx, cy, r + dp(5), p);
                }
                p.setColor(done || now ? ACCENT : Ios.CARD);
                c.drawCircle(cx, cy, r, p);
                if (done) {
                    Ui.drawGlyph(c, Ui.G_CHECK, cx, cy, r * 1.4f, Color.WHITE, 255);
                } else {
                    tp.setTypeface(Ui.semibold);
                    tp.setTextSize(dp(15));
                    tp.setColor(now ? Color.WHITE : Ios.GRAY);
                    c.drawText(String.valueOf(i + 1), cx, cy - (tp.descent() + tp.ascent()) / 2, tp);
                }
                tp.setTypeface(now ? Ui.bold : Ui.medium);
                tp.setTextSize(dp(14));
                tp.setColor(now ? Ios.LABEL : done ? Ios.LABEL2 : Ios.LABEL3);
                c.drawText(STEP_LABELS[i], cx, cy + r + dp(22), tp);
            }
        }
    }

    /** 카운트다운 숫자 + 1초 동안 줄어드는 고리. 숫자가 바뀔 때 통 튀고, 찰칵이면 번쩍인다. */
    final class CountRing extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final android.graphics.RectF arc = new android.graphics.RectF();
        private Integer value = -1;
        private long changedAt = SystemClock.uptimeMillis();

        CountRing(Context c) {
            super(c);
            p.setTextAlign(Paint.Align.CENTER);
        }

        void set(Integer v) {
            if (v == null ? value == null : v.equals(value)) return;
            value = v;
            changedAt = SystemClock.uptimeMillis();
        }

        @Override
        protected void onDraw(Canvas c) {
            float t = (SystemClock.uptimeMillis() - changedAt) / 1000f;
            float stroke = dp(16), cx = getWidth() / 2f, cy = getHeight() / 2f;
            float r = Math.min(getWidth(), getHeight()) / 2f - stroke;
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(stroke);
            p.setStrokeCap(Paint.Cap.ROUND);
            p.setColor(0xFFF0F0F3);
            c.drawCircle(cx, cy, r, p);
            float bump = 1f + 0.22f * Math.max(0f, 1f - t / 0.25f);
            p.setStyle(Paint.Style.FILL);
            p.setTypeface(Ui.bold);
            if (value == null) {
                p.setColor(ACCENT);
                p.setAlpha((int) (90 * Math.max(0f, 1f - t / 0.6f)));
                c.drawCircle(cx, cy, r, p);
                p.setAlpha(255);
                p.setTextSize(r * 0.42f * bump);
                c.drawText("찰칵", cx, cy - (p.descent() + p.ascent()) / 2, p);
            } else if (value >= 0) {
                p.setStyle(Paint.Style.STROKE);
                p.setColor(ACCENT);
                arc.set(cx - r, cy - r, cx + r, cy + r);
                c.drawArc(arc, -90, 360f * Math.max(0f, 1f - t), false, p);
                p.setStyle(Paint.Style.FILL);
                p.setColor(Ios.LABEL);
                p.setTextSize(r * 1.05f * bump);
                c.drawText(String.valueOf(value), cx, cy - (p.descent() + p.ascent()) / 2, p);
            }
            postInvalidateOnAnimation();
        }
    }

    /** 네 컷 칸: 찍은 칸은 체크, 지금 칸은 숨 쉬는 테두리, 남은 칸은 번호 */
    final class CutSlots extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final android.graphics.RectF box = new android.graphics.RectF();
        private int cut, cuts = 4;

        CutSlots(Context c) {
            super(c);
            p.setTextAlign(Paint.Align.CENTER);
        }

        void set(int cut, int cuts) {
            this.cut = cut;
            this.cuts = cuts;
        }

        @Override
        protected void onDraw(Canvas c) {
            float gap = dp(10), w = (getWidth() - gap * (cuts - 1)) / cuts, h = getHeight();
            float pulse = 0.5f + 0.5f * (float) Math.sin(SystemClock.uptimeMillis() / 260.0);
            for (int i = 1; i <= cuts; i++) {
                float x = (i - 1) * (w + gap);
                box.set(x, 0, x + w, h);
                float rr = dp(14);
                p.setStyle(Paint.Style.FILL);
                if (i < cut) {
                    p.setColor(ACCENT);
                    c.drawRoundRect(box, rr, rr, p);
                    Ui.drawGlyph(c, Ui.G_CHECK, x + w / 2, h / 2, h * 0.55f, Color.WHITE, 255);
                    continue;
                }
                p.setColor(i == cut ? Ui.lerpColor(0xFFFFF0F3, 0xFFFFD9E1, pulse) : Ios.FILL);
                c.drawRoundRect(box, rr, rr, p);
                if (i == cut) {
                    p.setStyle(Paint.Style.STROKE);
                    p.setStrokeWidth(dp(3));
                    p.setColor(ACCENT);
                    box.inset(dp(1.5f), dp(1.5f));
                    c.drawRoundRect(box, rr, rr, p);
                    p.setStyle(Paint.Style.FILL);
                }
                p.setTypeface(Ui.bold);
                p.setTextSize(dp(22));
                p.setColor(i == cut ? ACCENT : Ios.GRAY);
                c.drawText(String.valueOf(i), x + w / 2, h / 2 - (p.descent() + p.ascent()) / 2, p);
            }
            postInvalidateOnAnimation();
        }
    }

    /**
     * 기다리는 동안 움직이는 그림. WORKING: 그림체 변환이면 네 칸에 빛이 차례로 지나가고 별이 반짝,
     * receipt면 영수증이 프린터에서 계속 나온다. DONE: 초록 체크, TROUBLE: 빨간 느낌표(바뀔 때 통 튄다).
     */
    final class ArtLoader extends View {
        static final int WORKING = 0, DONE = 1, TROUBLE = 2;
        boolean receipt;
        private int mode = -1;
        private long changedAt;
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final android.graphics.RectF box = new android.graphics.RectF();

        ArtLoader(Context c) {
            super(c);
            p.setTextAlign(Paint.Align.CENTER);
        }

        void setMode(int m) {
            if (m == mode) return;
            mode = m;
            changedAt = SystemClock.uptimeMillis();
            invalidate(); // 완료 표시는 그리기를 멈추므로 다시 깨운다
        }

        @Override
        protected void onDraw(Canvas c) {
            float now = SystemClock.uptimeMillis();
            float t = (now - changedAt) / 1000f;
            float cx = getWidth() / 2f, cy = getHeight() / 2f;
            float size = Math.min(Math.min(getWidth(), getHeight()), dp(receipt ? 320 : 240));
            if (mode == DONE || mode == TROUBLE) {
                float s = t < 0.45f ? 0.6f + 0.4f * (float) (1 - Math.cos(Math.min(1f, t / 0.3f) * Math.PI) / 2)
                        + 0.08f * (float) Math.sin(Math.min(1f, t / 0.45f) * Math.PI) : 1f;
                float r = size * 0.36f * s;
                p.setStyle(Paint.Style.FILL);
                p.setColor(mode == DONE ? 0x2234C759 : 0x22FF3B30);
                c.drawCircle(cx, cy, r * 1.25f, p);
                p.setColor(mode == DONE ? Ios.GREEN : Ios.RED);
                c.drawCircle(cx, cy, r, p);
                if (mode == DONE) {
                    Ui.drawGlyph(c, Ui.G_CHECK, cx, cy, r * 1.5f, Color.WHITE, 255);
                } else {
                    p.setColor(Color.WHITE);
                    p.setTypeface(Ui.bold);
                    p.setTextSize(r * 1.2f);
                    c.drawText("!", cx, cy - (p.descent() + p.ascent()) / 2, p);
                }
                if (t < 0.6f) postInvalidateOnAnimation();
                return;
            }
            if (receipt) drawReceipt(c, cx, cy, size, now);
            else drawTiles(c, cx, cy, size, now);
            postInvalidateOnAnimation();
        }

        private void drawTiles(Canvas c, float cx, float cy, float size, float now) {
            float gap = size * 0.06f, tile = (size * 0.86f - gap) / 2, left = cx - tile - gap / 2, top = cy - tile - gap / 2;
            float rr = tile * 0.18f;
            for (int i = 0; i < 4; i++) {
                float x = left + (i % 2) * (tile + gap), y = top + (i / 2) * (tile + gap);
                // 칸마다 0.35초씩 늦게 빛이 지나간다
                float phase = ((now / 1000f - i * 0.35f) % 1.8f + 1.8f) % 1.8f / 1.8f;
                float glow = (float) Math.max(0, Math.sin(phase * Math.PI));
                box.set(x, y, x + tile, y + tile);
                p.setStyle(Paint.Style.FILL);
                p.setColor(Ui.lerpColor(0xFFF0F0F3, 0xFFF3E8FF, glow));
                c.drawRoundRect(box, rr, rr, p);
                // 대각선 빛 줄기
                c.save();
                android.graphics.Path clip = new android.graphics.Path();
                clip.addRoundRect(box, rr, rr, android.graphics.Path.Direction.CW);
                c.clipPath(clip);
                float sweep = x - tile + phase * tile * 3;
                p.setShader(new android.graphics.LinearGradient(sweep, y, sweep + tile * 0.6f, y + tile * 0.3f,
                        new int[]{0x00FFFFFF, 0xCCFFFFFF, 0x00FFFFFF}, null, android.graphics.Shader.TileMode.CLAMP));
                c.drawRect(box, p);
                p.setShader(null);
                c.restore();
                Ui.drawGlyph(c, Ui.G_SPARKLE, x + tile / 2, y + tile / 2, tile * (0.42f + 0.12f * glow),
                        Ios.PURPLE, (int) (70 + 185 * glow));
            }
        }

        private void drawReceipt(Canvas c, float cx, float cy, float size, float now) {
            float w = size * 0.62f, slotH = size * 0.09f, top = cy - size * 0.42f;
            float cycle = (now / 1000f % 2.2f) / 2.2f;
            float len = size * 0.78f * Math.min(1f, cycle / 0.8f);
            float fade = cycle > 0.8f ? 1f - (cycle - 0.8f) / 0.2f : 1f;
            // 종이
            box.set(cx - w / 2 + dp(6), top + slotH / 2, cx + w / 2 - dp(6), top + slotH / 2 + len);
            p.setStyle(Paint.Style.FILL);
            p.setColor(Color.WHITE);
            p.setAlpha((int) (255 * fade));
            c.drawRect(box, p);
            p.setColor(0xFFE0E0E5);
            p.setAlpha((int) (255 * fade));
            for (float y = box.top + dp(18); y < box.bottom - dp(8); y += dp(16)) {
                float lw = (y / dp(16)) % 3 == 0 ? 0.5f : 0.8f;
                c.drawRect(box.left + dp(14), y, box.left + dp(14) + (box.width() - dp(28)) * lw, y + dp(5), p);
            }
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(dp(1.5f));
            p.setColor(0xFFD1D1D6);
            p.setAlpha((int) (255 * fade));
            c.drawRect(box, p);
            p.setAlpha(255);
            // 프린터 입구
            p.setStyle(Paint.Style.FILL);
            p.setColor(Ios.LABEL);
            box.set(cx - w / 2, top, cx + w / 2, top + slotH);
            c.drawRoundRect(box, slotH / 2, slotH / 2, p);
        }
    }

    /** 촬영 카드의 셔터 버튼 (아이폰 카메라 셔터 모양, 천천히 숨 쉬듯) */
    final class ShutterView extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final long start = SystemClock.uptimeMillis();

        ShutterView(Context c) {
            super(c);
        }

        @Override
        protected void onDraw(Canvas c) {
            // 받은 칸 안에서 가장 큰 원(최대 150dp)
            float w = Math.min(Math.min(getWidth(), getHeight()), dp(150)), cx = getWidth() / 2f, cy = getHeight() / 2f;
            float t = (SystemClock.uptimeMillis() - start) / 1000f;
            float breathe = 1f + 0.035f * (float) Math.sin(t * 2.4);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(dp(5));
            p.setColor(Color.WHITE);
            c.drawCircle(cx, cy, w / 2f - dp(4), p);
            p.setStyle(Paint.Style.FILL);
            c.drawCircle(cx, cy, (w / 2f - dp(12)) * breathe, p);
            postInvalidateDelayed(33);
        }
    }
}
