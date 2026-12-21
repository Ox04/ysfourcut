package com.example.booth;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.admin.DevicePolicyManager;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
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
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.WindowManager;
import android.view.TextureView;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import org.json.JSONObject;

/**
 * 사진 부스 조작부 (iOS 앱처럼 보이고 움직이는 UI).
 *
 * - 메인: 큰 제목 + iOS 위젯 크기의 카드(중간 1개, 작은 4개) + 버튼 2개.
 *   인원·타이머 카드는 카드 안에서 바로 조작(스테퍼, 세그먼트).
 * - 카드를 누르면 iOS 시트가 아래에서 올라오고 뒤 화면은 작아지며 둥글어진다.
 *   손잡이를 아래로 끌거나 [완료]로 닫는다. 촬영은 화면 전체를 덮는 검은 화면.
 * - Device Owner면 잠금 모드(Lock Task)로 알림센터·최근 앱·다른 앱 실행을 막는다.
 * - 관리자: 큰 제목 "포토부스"를 2초 안에 5번 누르면 관리자 시트가 열린다.
 *
 * 촬영은 기기 카메라, 합성은 기기 안(Strip), 출력은 PC 호스트의 POST /api/print-jobs(Host).
 */
public class MainActivity extends Activity {

    // ---------------- 부스 설정값 ----------------

    // 출력은 흑백 감열지라 프레임은 웹과 같은 두 가지(기본 구분선 / 영수증 점선 테두리)다.
    static final String[] FRAMES = {"기본", "영수증"};
    static final int[][] FRAME_COLORS = {{0xFFFFFFFF, 0xFFF2F2F7}, {0xFFFFFDF5, 0xFFF1EBDD}};
    // 필터 = 웹과 같은 밝기·대비(-100~100) 묶음
    static final String[] FILTERS = {"기본", "밝게", "선명하게", "부드럽게"};
    static final int[][] FILTER_TONE = {{0, 0}, {20, 0}, {0, 30}, {12, -20}};
    static final int[][] FILTER_COLORS = {
            {0xFFD9D9D9, 0xFF4A4A4A}, {0xFFF5F5F5, 0xFF8A8A8A},
            {0xFFFFFFFF, 0xFF1C1C1C}, {0xFFE8E8E8, 0xFF7A7A7A}};
    static final int[] TIMERS = {3, 5, 10};

    private int frameIndex = 0;
    private int filterIndex = 0;
    private int timerIndex = 0;
    private int people = 2;
    private final Host host = new Host();

    // ---------------- 화면 ----------------

    private final Handler main = new Handler(Looper.getMainLooper());
    private float density;
    private int screenW, screenH;

    private FrameLayout root;
    private FrameLayout homeWrap;
    private float homeRadius;
    private TextView dateLabel;
    private final List<View> introViews = new ArrayList<>();

    // 카드 안에서 바뀌는 것들
    private TextView heroSummary;
    private StripView frameCardStrip;
    private TextView frameCardValue;
    private SwatchCircle filterCardSwatch;
    private TextView filterCardValue;
    private TextView peopleNumber;
    private TextView timerNumber;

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
        loadDeviceSettings();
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
        if (checkSelfPermission(android.Manifest.permission.CAMERA) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{android.Manifest.permission.CAMERA}, 1);
        }
        density = getResources().getDisplayMetrics().density;
        screenW = getResources().getDisplayMetrics().widthPixels;
        screenH = getResources().getDisplayMetrics().heightPixels;
        setContentView(buildHome());
        root.post(this::playIntro);
        tick();
    }

    private int dp(float v) {
        return Math.round(v * density);
    }

    // =====================================================================
    // 메인 화면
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

        ScrollView scroll = new ScrollView(this);
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        scroll.setVerticalScrollBarEnabled(false);
        homeWrap.addView(scroll, match());

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setClipChildren(false);
        int side = dp(20);
        col.setPadding(side, dp(30), side, dp(24));
        scroll.addView(col);

        // 큰 제목
        dateLabel = text("", 13, Ios.LABEL2, Ui.semibold);
        col.addView(dateLabel);
        introViews.add(dateLabel);
        TextView title = text("포토부스", 34, Ios.LABEL, Ui.bold);
        title.setLetterSpacing(-0.01f);
        title.setPadding(0, dp(4), 0, dp(16));
        title.setOnClickListener(v -> onAdminTap());
        col.addView(title);
        introViews.add(title);

        // 카드 크기: 2열, iOS 위젯 비율
        int gap = dp(14);
        int cardW = (screenW - 2 * side - gap) / 2;
        int heroH = dp(150);
        int fixed = dp(30) + dp(13) + dp(4) + dp(41) + dp(16) + heroH + 3 * gap + dp(56) + dp(24);
        int smallH = Math.min(cardW, (screenH - fixed) / 2);

        col.addView(buildHeroCard(), new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, heroH));
        col.addView(space(gap));
        col.addView(row(buildFrameCard(), buildFilterCard(), smallH, gap));
        col.addView(space(gap));
        col.addView(row(buildPeopleCard(), buildTimerCard(), smallH, gap));
        col.addView(space(gap));
        col.addView(row(
                bigTextButton(Ui.G_QUESTION, "사용 방법", Ios.BLUE, this::openHelp),
                bigTextButton(Ui.G_BELL, "직원 호출", Ios.RED, this::openStaff),
                dp(56), gap));

        refreshCards();
        return root;
    }

    private LinearLayout row(View a, View b, int height, int gap) {
        LinearLayout r = new LinearLayout(this);
        r.setClipChildren(false);
        LinearLayout.LayoutParams la = new LinearLayout.LayoutParams(0, height, 1f);
        LinearLayout.LayoutParams lb = new LinearLayout.LayoutParams(0, height, 1f);
        lb.leftMargin = gap;
        r.addView(a, la);
        r.addView(b, lb);
        return r;
    }

    private View space(int h) {
        View v = new View(this);
        v.setLayoutParams(new LinearLayout.LayoutParams(1, h));
        return v;
    }

    /** iOS 위젯 카드: 흰 바탕, 모서리 22dp */
    private FrameLayout card(int color) {
        FrameLayout c = new FrameLayout(this);
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(22));
        c.setBackground(g);
        c.setPadding(dp(16), dp(15), dp(16), dp(15));
        c.setClipChildren(false);
        introViews.add(c);
        return c;
    }

    /** 카드 왼쪽 위 머리글: 작은 심볼 + 색 글씨 (iOS 위젯 머리글) */
    private LinearLayout cardHeader(int glyph, int color, String label) {
        LinearLayout h = new LinearLayout(this);
        h.setGravity(Gravity.CENTER_VERTICAL);
        GlyphView g = new GlyphView(this, glyph, color);
        h.addView(g, new LinearLayout.LayoutParams(dp(18), dp(18)));
        TextView t = text(label, 15, color, Ui.semibold);
        t.setPadding(dp(5), 0, 0, 0);
        h.addView(t);
        h.setLayoutParams(new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.START));
        return h;
    }

    // ---------------- 촬영 카드 (중간 위젯) ----------------

    private View buildHeroCard() {
        FrameLayout c = card(Color.TRANSPARENT);
        GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[]{0xFFFF375F, 0xFFFF6B3D, 0xFFFF9F0A});
        g.setCornerRadius(dp(22));
        c.setBackground(g);
        c.setPadding(dp(20), dp(18), dp(20), dp(18));

        LinearLayout head = new LinearLayout(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        GlyphView cam = new GlyphView(this, Ui.G_CAMERA, 0xE6FFFFFF);
        head.addView(cam, new LinearLayout.LayoutParams(dp(18), dp(18)));
        TextView ht = text("노트북 부스 리모컨", 15, 0xE6FFFFFF, Ui.semibold);
        ht.setPadding(dp(5), 0, 0, 0);
        head.addView(ht);
        c.addView(head, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.START));

        LinearLayout bottom = new LinearLayout(this);
        bottom.setOrientation(LinearLayout.VERTICAL);
        TextView big = text("촬영 시작", 30, Color.WHITE, Ui.bold);
        big.setLetterSpacing(-0.01f);
        bottom.addView(big);
        heroSummary = text("", 15, 0xD9FFFFFF, Ui.medium);
        heroSummary.setPadding(0, dp(6), 0, 0);
        bottom.addView(heroSummary);
        c.addView(bottom, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM | Gravity.START));

        ShutterView shutter = new ShutterView(this);
        c.addView(shutter, new FrameLayout.LayoutParams(dp(78), dp(78), Gravity.END | Gravity.CENTER_VERTICAL));

        // 94번: 촬영은 노트북 웹캠으로 한다. 이 카드는 리모컨을 연다(기기 카메라 촬영 openShoot는 남겨 둔다).
        Ui.pressable(c, 0.97f, () -> startActivity(new android.content.Intent(this, RemoteActivity.class)));
        return c;
    }

    // ---------------- 작은 카드들 ----------------

    private View buildFrameCard() {
        FrameLayout c = card(Ios.CARD);
        c.addView(cardHeader(Ui.G_FRAME, Ios.PURPLE, "프레임"));
        frameCardStrip = new StripView(this);
        frameCardStrip.setShadowed(true);
        c.addView(frameCardStrip, new FrameLayout.LayoutParams(dp(50), dp(104), Gravity.END | Gravity.TOP));
        LinearLayout bottom = new LinearLayout(this);
        bottom.setOrientation(LinearLayout.VERTICAL);
        frameCardValue = text("", 24, Ios.LABEL, Ui.bold);
        bottom.addView(frameCardValue);
        TextView hint = text("눌러서 바꾸기", 13, Ios.LABEL2, Ui.medium);
        hint.setPadding(0, dp(3), 0, 0);
        bottom.addView(hint);
        c.addView(bottom, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM | Gravity.START));
        Ui.pressable(c, 0.96f, this::openFrames);
        return c;
    }

    private View buildFilterCard() {
        FrameLayout c = card(Ios.CARD);
        c.addView(cardHeader(Ui.G_SPARKLE, Ios.ORANGE, "필터"));
        filterCardSwatch = new SwatchCircle(this);
        c.addView(filterCardSwatch, new FrameLayout.LayoutParams(dp(62), dp(62), Gravity.END | Gravity.TOP));
        LinearLayout bottom = new LinearLayout(this);
        bottom.setOrientation(LinearLayout.VERTICAL);
        filterCardValue = text("", 24, Ios.LABEL, Ui.bold);
        bottom.addView(filterCardValue);
        TextView hint = text("눌러서 바꾸기", 13, Ios.LABEL2, Ui.medium);
        hint.setPadding(0, dp(3), 0, 0);
        bottom.addView(hint);
        c.addView(bottom, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM | Gravity.START));
        Ui.pressable(c, 0.96f, this::openFilters);
        return c;
    }

    private View buildPeopleCard() {
        FrameLayout c = card(Ios.CARD);
        c.addView(cardHeader(Ui.G_PERSON, Ios.GREEN, "인원"));
        LinearLayout mid = new LinearLayout(this);
        mid.setGravity(Gravity.BOTTOM);
        peopleNumber = text("", 52, Ios.LABEL, Ui.heavy);
        mid.addView(peopleNumber);
        TextView unit = text("명", 20, Ios.LABEL2, Ui.semibold);
        unit.setPadding(dp(3), 0, 0, dp(8));
        mid.addView(unit);
        FrameLayout.LayoutParams ml = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.START | Gravity.CENTER_VERTICAL);
        ml.topMargin = dp(4);
        c.addView(mid, ml);
        Ios.Stepper st = new Ios.Stepper(this, people, 1, 6, v -> {
            if (v == Integer.MIN_VALUE) {
                shake(peopleNumber);
                return;
            }
            int dir = v > people ? 1 : -1;
            people = v;
            roll(peopleNumber, String.valueOf(v), dir);
            refreshCards();
        });
        c.addView(st, new FrameLayout.LayoutParams(dp(94), dp(32), Gravity.BOTTOM | Gravity.START));
        peopleNumber.setText(String.valueOf(people));
        return c;
    }

    private View buildTimerCard() {
        FrameLayout c = card(Ios.CARD);
        c.addView(cardHeader(Ui.G_TIMER, Ios.INDIGO, "타이머"));
        LinearLayout mid = new LinearLayout(this);
        mid.setGravity(Gravity.BOTTOM);
        timerNumber = text("", 52, Ios.LABEL, Ui.heavy);
        mid.addView(timerNumber);
        TextView unit = text("초", 20, Ios.LABEL2, Ui.semibold);
        unit.setPadding(dp(3), 0, 0, dp(8));
        mid.addView(unit);
        FrameLayout.LayoutParams ml = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.START | Gravity.CENTER_VERTICAL);
        ml.topMargin = dp(4);
        c.addView(mid, ml);
        String[] items = new String[TIMERS.length];
        for (int i = 0; i < TIMERS.length; i++) items[i] = TIMERS[i] + "초";
        Ios.Segmented seg = new Ios.Segmented(this, items, timerIndex, i -> {
            int dir = i > timerIndex ? 1 : -1;
            timerIndex = i;
            roll(timerNumber, String.valueOf(TIMERS[i]), dir);
            refreshCards();
        });
        c.addView(seg, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(32), Gravity.BOTTOM));
        timerNumber.setText(String.valueOf(TIMERS[timerIndex]));
        return c;
    }

    /** 흰 바탕 큰 글씨 버튼 (iOS 회색 바탕 위 흰 버튼) */
    private View bigTextButton(int glyph, String label, int color, Runnable onClick) {
        LinearLayout b = new LinearLayout(this);
        b.setGravity(Gravity.CENTER);
        GradientDrawable g = new GradientDrawable();
        g.setColor(Ios.CARD);
        g.setCornerRadius(dp(16));
        b.setBackground(g);
        b.addView(new GlyphView(this, glyph, color), new LinearLayout.LayoutParams(dp(20), dp(20)));
        TextView t = text(label, 17, color, Ui.semibold);
        t.setPadding(dp(7), 0, 0, 0);
        b.addView(t);
        Ui.pressable(b, 0.96f, onClick);
        introViews.add(b);
        return b;
    }

    private void refreshCards() {
        heroSummary.setText(FRAMES[frameIndex] + " · " + FILTERS[filterIndex] + " · "
                + people + "명 · " + TIMERS[timerIndex] + "초");
        frameCardStrip.set(frameIndex, filterIndex, 4);
        frameCardValue.setText(FRAMES[frameIndex]);
        filterCardSwatch.set(FILTER_COLORS[filterIndex]);
        filterCardValue.setText(FILTERS[filterIndex]);
    }

    // ---------------- 애니메이션 도우미 ----------------

    private void playIntro() {
        long d = 60;
        for (View v : introViews) {
            v.setAlpha(0f);
            v.setTranslationY(dp(28));
            main.postDelayed(() -> {
                new Spring(0f, 180f, 0.85f, p -> v.setAlpha(Ui.clamp(p, 0, 1))).animateTo(1f);
                new Spring(1f, 220f, 0.78f, y -> v.setTranslationY(y * dp(28))).animateTo(0f);
            }, d);
            d += 45;
        }
    }

    /** iOS 숫자 바뀜 효과: 새 숫자가 위/아래에서 굴러 들어온다 */
    private void roll(TextView tv, String value, int dir) {
        tv.setText(value);
        tv.setTranslationY(dir * dp(18));
        tv.setAlpha(0f);
        new Spring(1f, 380f, 0.72f, p -> {
            tv.setTranslationY(p * dir * dp(18));
            tv.setAlpha(Ui.clamp(1f - p, 0, 1));
        }).animateTo(0f);
    }

    /** 끝에 닿으면 iOS 암호 틀림처럼 좌우 도리도리 */
    private void shake(View v) {
        Spring s = new Spring(0f, 600f, 0.18f, x -> v.setTranslationX(x * dp(1)));
        s.kick(-260f);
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
            refreshCards();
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
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Ios.CARD);
        bg.setCornerRadius(dp(12));
        g.setBackground(bg);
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
        TextView c = text("›", 24, Ios.LABEL3, Ui.medium);
        return c;
    }

    /** 누르면 회색으로 살짝 칠해지는 iOS 목록 줄 */
    private void rowPressable(View r, Runnable onClick) {
        r.setOnTouchListener((v, e) -> {
            switch (e.getActionMasked()) {
                case android.view.MotionEvent.ACTION_DOWN:
                    v.setBackgroundColor(0xFFE5E5EA);
                    return true;
                case android.view.MotionEvent.ACTION_UP:
                    v.animate().setDuration(250).withEndAction(() -> v.setBackgroundColor(Color.TRANSPARENT)).start();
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

    private TextView filledButton(String label, int color, Runnable onClick) {
        TextView b = text(label, 17, Color.WHITE, Ui.semibold);
        b.setGravity(Gravity.CENTER);
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(14));
        b.setBackground(g);
        Ui.pressable(b, 0.97f, onClick);
        return b;
    }

    /** iOS 설정 앱처럼 색 네모 안의 흰 심볼 */
    private View settingsIcon(int glyph, int color) {
        FrameLayout f = new FrameLayout(this);
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(7));
        f.setBackground(g);
        f.addView(new GlyphView(this, glyph, Color.WHITE), match());
        f.setLayoutParams(new LinearLayout.LayoutParams(dp(30), dp(30)));
        f.setPadding(dp(3), dp(3), dp(3), dp(3));
        return f;
    }

    // ---------------- 프레임·필터 고르기 시트 ----------------

    private void openFrames() {
        openChoiceSheet("프레임", true);
    }

    private void openFilters() {
        openChoiceSheet("필터", false);
    }

    private void openChoiceSheet(String title, boolean isFrame) {
        if (sheet != null) return;
        LinearLayout body = sheetBody();

        // 큰 미리보기
        FrameLayout preview = new FrameLayout(this);
        GradientDrawable pg = new GradientDrawable();
        pg.setColor(Ios.CARD);
        pg.setCornerRadius(dp(12));
        preview.setBackground(pg);
        StripView big = new StripView(this);
        big.setShadowed(true);
        big.set(frameIndex, filterIndex, 4);
        preview.addView(big, new FrameLayout.LayoutParams(dp(104), dp(232), Gravity.CENTER));
        body.addView(preview, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(272)));

        body.addView(sectionHeader(isFrame ? "프레임 선택" : "색감 선택"));
        LinearLayout g = group();
        String[] names = isFrame ? FRAMES : FILTERS;
        final List<GlyphView> checks = new ArrayList<>();
        for (int i = 0; i < names.length; i++) {
            View lead;
            if (isFrame) {
                StripView s = new StripView(this);
                s.set(i, filterIndex, 4);
                s.setOutlined(true);
                s.setLayoutParams(new LinearLayout.LayoutParams(dp(22), dp(36)));
                lead = s;
            } else {
                SwatchCircle s = new SwatchCircle(this);
                s.set(FILTER_COLORS[i]);
                s.setLayoutParams(new LinearLayout.LayoutParams(dp(30), dp(30)));
                lead = s;
            }
            GlyphView check = new GlyphView(this, Ui.G_CHECK, Ios.BLUE);
            check.setLayoutParams(new LinearLayout.LayoutParams(dp(20), dp(20)));
            int sel = isFrame ? frameIndex : filterIndex;
            check.setAlpha(i == sel ? 1f : 0f);
            checks.add(check);
            LinearLayout r = listRow(lead, names[i], check);
            final int idx = i;
            rowPressable(r, () -> {
                int cur = isFrame ? frameIndex : filterIndex;
                if (cur == idx) return;
                checks.get(cur).animate().alpha(0f).setDuration(120).start();
                check.setAlpha(1f);
                pop(check, 0.3f);
                if (isFrame) frameIndex = idx;
                else filterIndex = idx;
                big.set(frameIndex, filterIndex, 4);
                pop(big, 0.92f);
                refreshCards();
            });
            g.addView(r);
            if (i < names.length - 1) g.addView(separator(dp(16) + (isFrame ? dp(22) : dp(30)) + dp(14)));
        }
        body.addView(g);
        body.addView(sectionFooter(isFrame
                ? "고른 프레임은 네 컷 사진 테두리와 출력물에 그대로 들어가요."
                : "필터는 네 컷 모두에 똑같이 적용돼요."));

        presentSheet(new Sheet(this, false, false, title, "완료", null, body, presenter));
    }

    // ---------------- 사용 방법 ----------------

    private void openHelp() {
        if (sheet != null) return;
        LinearLayout body = sheetBody();
        TextView big = text("네 단계면 끝나요", 28, Ios.LABEL, Ui.bold);
        big.setPadding(dp(4), dp(8), 0, dp(4));
        body.addView(big);
        body.addView(sectionHeader("순서"));
        LinearLayout g = group();
        String[] steps = {"프레임과 필터를 고르세요", "인원과 타이머를 정하세요",
                "촬영 시작을 누르고 화면을 보세요", "출력된 사진을 가져가세요"};
        int[] colors = {Ios.PURPLE, Ios.GREEN, Ios.RED, Ios.TEAL};
        for (int i = 0; i < steps.length; i++) {
            TextView n = text(String.valueOf(i + 1), 15, Color.WHITE, Ui.bold);
            n.setGravity(Gravity.CENTER);
            GradientDrawable c = new GradientDrawable();
            c.setColor(colors[i]);
            c.setCornerRadius(dp(7));
            n.setBackground(c);
            n.setLayoutParams(new LinearLayout.LayoutParams(dp(30), dp(30)));
            g.addView(listRow(n, steps[i], null));
            if (i < steps.length - 1) g.addView(separator(dp(60)));
        }
        body.addView(g);
        body.addView(sectionFooter("모르는 게 있으면 메인 화면의 [직원 호출]을 눌러 주세요."));
        presentSheet(new Sheet(this, false, false, "사용 방법", "완료", null, body, presenter));
    }

    // ---------------- 직원 호출 ----------------

    private void openStaff() {
        if (sheet != null) return;
        LinearLayout body = sheetBody();
        body.setGravity(Gravity.CENTER_HORIZONTAL);
        body.addView(space(dp(40)));
        GlyphView bell = new GlyphView(this, Ui.G_BELL, Ios.PINK);
        body.addView(bell, new LinearLayout.LayoutParams(dp(140), dp(140)));
        TextView t = text("직원을 불렀어요", 28, Ios.LABEL, Ui.bold);
        t.setPadding(0, dp(20), 0, dp(8));
        body.addView(t);
        TextView d = text("잠시만 기다려 주세요.\n곧 도와드릴게요.", 17, Ios.LABEL2, Ui.regular);
        d.setGravity(Gravity.CENTER);
        d.setLineSpacing(dp(4), 1f);
        body.addView(d);
        body.addView(space(dp(48)));
        body.addView(filledButton("확인", Ios.BLUE, this::dismissSheet),
                new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(54)));

        Sheet s = new Sheet(this, false, false, "", null, null, body, presenter);
        presentSheet(s);
        // 종이 딸랑딸랑
        bell.setPivotY(dp(24));
        Spring ring = new Spring(0f, 300f, 0.15f, 0.05f, bell::setRotation);
        for (int i = 0; i < 3; i++) {
            main.postDelayed(() -> {
                if (sheet == s) ring.kick(420f);
            }, 380 + i * 900L);
        }
        // TODO: 실제로는 PC나 직원 폰으로 알림을 보낸다
    }

    // ---------------- 촬영 (전체 화면) ----------------

    /**
     * 촬영 → 합성 → 출력 한 흐름. 사진은 이 시트가 살아 있는 동안 메모리에만 있고 저장하지 않는다.
     * PC에는 최종 흑백 비트맵만 보낸다(같은 POST /api/print-jobs 계약).
     */
    private void openShoot() {
        if (sheet != null) return;
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(20), 0, dp(20), dp(28));
        body.setMinimumHeight(screenH - dp(64));

        TextView summary = text(FRAMES[frameIndex] + " 프레임 · " + FILTERS[filterIndex] + " · "
                + people + "명 · " + TIMERS[timerIndex] + "초 타이머", 15, Ios.GRAY, Ui.medium);
        summary.setGravity(Gravity.CENTER);
        body.addView(summary, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        // 무대: 카메라(4:3) + 찍은 컷 썸네일, 다 찍으면 결과 영수증으로 바뀐다
        FrameLayout stage = new FrameLayout(this);
        LinearLayout live = new LinearLayout(this);
        live.setOrientation(LinearLayout.VERTICAL);
        live.setGravity(Gravity.CENTER_HORIZONTAL);
        int camW = screenW - dp(40), camH = camW * 3 / 4;
        FrameLayout camBox = new FrameLayout(this);
        camBox.setClipToOutline(true);
        camBox.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), dp(22));
            }
        });
        camBox.setBackgroundColor(0xFF1C1C1E);
        TextureView tv = new TextureView(this);
        camBox.addView(tv, match());
        TextView count = text("", 150, Color.WHITE, Ui.light);
        count.setGravity(Gravity.CENTER);
        count.setShadowLayer(dp(12), 0, 0, 0x66000000);
        camBox.addView(count, match());
        View flash = new View(this);
        flash.setBackgroundColor(Color.WHITE);
        flash.setAlpha(0f);
        camBox.addView(flash, match());
        LinearLayout.LayoutParams cbl = new LinearLayout.LayoutParams(camW, camH);
        cbl.topMargin = dp(20);
        live.addView(camBox, cbl);

        LinearLayout thumbs = new LinearLayout(this);
        thumbs.setGravity(Gravity.CENTER);
        final ImageView[] slots = new ImageView[4];
        int tw = (camW - dp(12) * 3) / 4;
        for (int i = 0; i < 4; i++) {
            ImageView iv = new ImageView(this);
            iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
            GradientDrawable sg = new GradientDrawable();
            sg.setColor(0xFF1C1C1E);
            sg.setCornerRadius(dp(10));
            iv.setBackground(sg);
            iv.setClipToOutline(true);
            LinearLayout.LayoutParams l = new LinearLayout.LayoutParams(tw, tw * 3 / 4);
            if (i > 0) l.leftMargin = dp(12);
            thumbs.addView(iv, l);
            slots[i] = iv;
        }
        LinearLayout.LayoutParams thl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        thl.topMargin = dp(16);
        live.addView(thumbs, thl);
        stage.addView(live, match());

        ImageView result = new ImageView(this);
        result.setScaleType(ImageView.ScaleType.FIT_CENTER);
        result.setAdjustViewBounds(true);
        result.setElevation(dp(16));
        result.setVisibility(View.GONE);
        FrameLayout.LayoutParams rl = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER_HORIZONTAL);
        rl.topMargin = dp(12);
        rl.bottomMargin = dp(12);
        stage.addView(result, rl);
        body.addView(stage, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        TextView hint = text("준비되면 아래 버튼을 눌러 주세요", 17, 0xB3FFFFFF, Ui.medium);
        hint.setGravity(Gravity.CENTER);
        hint.setPadding(0, 0, 0, dp(16));
        body.addView(hint, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        final Sheet[] me = new Sheet[1];
        final Bitmap[] shots = new Bitmap[4];
        final Strip.Result[] composed = new Strip.Result[1];
        final JSONObject[] profile = new JSONObject[1];
        final int[] step = {0}; // 0 촬영 전, 1 촬영 중, 2 만드는 중, 3 완성, 4 출력 중, 5 끝
        final TextView[] btn = new TextView[1];
        final Cam cam = new Cam(this, tv, msg -> {
            hint.setText(msg);
            hint.setTextColor(Ios.RED);
        });

        // 시트를 여는 동안 PC 연결·프린터 폭을 미리 확인한다
        new Thread(() -> {
            try {
                JSONObject p = host.profile().getJSONObject("profile");
                main.post(() -> profile[0] = p);
            } catch (Exception e) {
                main.post(() -> {
                    if (sheet == me[0] && step[0] == 0) hint.setText("PC 출력 프로그램에 아직 연결되지 않았어요");
                });
            }
        }).start();

        TextView again = text("다시 찍기", 17, 0xFF0A84FF, Ui.medium);
        again.setGravity(Gravity.CENTER);
        again.setVisibility(View.INVISIBLE); // 자리는 늘 잡아 두어 결과 화면이 밀리지 않게

        Runnable reset = () -> {
            step[0] = 0;
            for (int i = 0; i < 4; i++) {
                shots[i] = null;
                slots[i].setImageDrawable(null);
            }
            composed[0] = null;
            result.setVisibility(View.GONE);
            live.setVisibility(View.VISIBLE);
            live.setAlpha(1f);
            again.setVisibility(View.INVISIBLE);
            hint.setTextColor(0xB3FFFFFF);
            hint.setText("준비되면 아래 버튼을 눌러 주세요");
            setButton(btn[0], "촬영 시작", Ios.RED, 1f);
        };

        btn[0] = filledButton("촬영 시작", Ios.RED, () -> {
            if (step[0] == 0) {
                step[0] = 1;
                setButton(btn[0], "촬영 중…", Ios.RED, 0.35f);
                hint.setTextColor(0xB3FFFFFF);
                hint.setText("화면을 보세요!");
                shootSequence(me[0], 0, count, flash, cam, shots, slots, () -> {
                    step[0] = 2;
                    hint.setText("사진을 만드는 중…");
                    setButton(btn[0], "만드는 중…", Ios.RED, 0.35f);
                    int width = profile[0] == null ? 576
                            : profile[0].optJSONObject("paper").optInt("contentWidthDots", 576);
                    int[] tone = FILTER_TONE[filterIndex];
                    boolean receipt = frameIndex == 1;
                    String date = new SimpleDateFormat("yyyy-MM-dd", Locale.KOREA).format(new Date());
                    new Thread(() -> {
                        Strip.Result r = Strip.compose(shots, width, receipt, tone[0], tone[1], "", date, Ui.bold);
                        Bitmap paper = r.paperPreview();
                        main.post(() -> {
                            if (sheet != me[0]) return;
                            composed[0] = r;
                            step[0] = 3;
                            showResult(live, result, paper);
                            hint.setText("완성! 마음에 드나요?");
                            setButton(btn[0], "출력하기", Ios.BLUE, 1f);
                            pop(btn[0], 0.9f);
                            again.setVisibility(View.VISIBLE);
                        });
                    }).start();
                });
            } else if (step[0] == 3) {
                step[0] = 4;
                again.setVisibility(View.INVISIBLE);
                setButton(btn[0], "출력 중…", Ios.BLUE, 0.35f);
                hint.setTextColor(0xB3FFFFFF);
                hint.setText("프린터로 보내는 중…");
                printStrip(composed[0], (ok, retry, message) -> {
                    if (sheet != me[0]) return;
                    if (ok) {
                        step[0] = 5;
                        hint.setText(message);
                        setButton(btn[0], "완료! 프린터에서 가져가세요", Ios.GREEN, 1f);
                        pop(btn[0], 1.08f);
                        main.postDelayed(() -> {
                            if (sheet == me[0]) dismissSheet();
                        }, 2500);
                    } else {
                        // 실패해도 자동으로 다시 보내지 않는다. 다시 시도는 사람이 누를 때만.
                        step[0] = 3;
                        hint.setTextColor(0xFFFF6961);
                        hint.setText(message);
                        setButton(btn[0], retry ? "다시 시도" : "그래도 다시 출력", Ios.BLUE, 1f);
                        shake(hint);
                        again.setVisibility(View.VISIBLE);
                    }
                });
            }
        });
        body.addView(btn[0], new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56)));
        Ui.pressable(again, 0.95f, () -> {
            if (step[0] == 3) reset.run();
        });
        body.addView(again, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)));

        me[0] = new Sheet(this, true, true, "촬영", null, "닫기", body, presenter);
        presentSheet(me[0]);
    }

    private void setButton(TextView b, String label, int color, float alpha) {
        b.setText(label);
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(14));
        b.setBackground(g);
        b.animate().alpha(alpha).setDuration(150).start();
    }

    /** 결과 영수증이 프린터에서 나오듯 위에서 내려온다. 카메라 화면은 흐려지며 사라진다. */
    private void showResult(View live, ImageView result, Bitmap paper) {
        // 무대 높이에 맞춘 실제 비율 크기(영수증은 576dot 폭에 길이가 4배 넘게 길다)
        View stage = (View) result.getParent();
        int h = stage.getHeight() - dp(24);
        int w = Math.min(stage.getWidth(), Math.round(h * (float) paper.getWidth() / paper.getHeight()));
        ViewGroup.LayoutParams lp = result.getLayoutParams();
        lp.width = w;
        lp.height = Math.round(w * (float) paper.getHeight() / paper.getWidth());
        result.setLayoutParams(lp);
        result.setImageBitmap(paper);
        result.setVisibility(View.VISIBLE);
        live.animate().alpha(0f).setDuration(220).withEndAction(() -> live.setVisibility(View.GONE)).start();
        result.post(() -> {
            float rh = result.getHeight();
            new Spring(1f, 160f, 0.86f, v -> {
                result.setTranslationY(-v * rh * 0.6f);
                result.setAlpha(Ui.clamp(1f - v * 1.4f, 0, 1));
            }).animateTo(0f);
        });
    }

    private void shootSequence(Sheet s, int shot, TextView count, View flash, Cam cam, Bitmap[] shots,
                               ImageView[] slots, Runnable done) {
        if (sheet != s) return;
        if (shot >= 4) {
            count.setText("");
            cam.stop(); // 카메라를 놓아 합성에 메모리를 쓴다
            done.run();
            return;
        }
        countdown(s, TIMERS[timerIndex], count, () -> {
            count.setText("");
            Bitmap b = cam.grab();
            if (b == null) {
                // 미리보기가 아직 없으면 같은 컷을 다시 센다
                main.postDelayed(() -> shootSequence(s, shot, count, flash, cam, shots, slots, done), 500);
                return;
            }
            shots[shot] = b;
            new Spring(0.95f, 60f, 1f, v -> flash.setAlpha(Ui.clamp(v, 0, 1))).animateTo(0f);
            ImageView iv = slots[shot];
            iv.setImageBitmap(b);
            iv.setScaleX(0f);
            iv.setScaleY(0f);
            new Spring(0f, 320f, 0.55f, v -> {
                iv.setScaleX(v);
                iv.setScaleY(v);
            }).animateTo(1f);
            main.postDelayed(() -> shootSequence(s, shot + 1, count, flash, cam, shots, slots, done), 900);
        });
    }

    private void countdown(Sheet s, int n, TextView count, Runnable done) {
        if (sheet != s) return;
        if (n == 0) {
            done.run();
            return;
        }
        count.setText(String.valueOf(n));
        count.setAlpha(0f);
        new Spring(0f, 300f, 1f, a -> count.setAlpha(Ui.clamp(a, 0, 1))).animateTo(1f);
        pop(count, 1.6f);
        main.postDelayed(() -> countdown(s, n - 1, count, done), 1000);
    }

    // ---------------- 출력 (PC 호스트) ----------------

    interface PrintDone {
        void done(boolean ok, boolean retryable, String message);
    }

    /**
     * 같은 비트맵을 한 번 접수하고 끝 상태까지 지켜본다. 누를 때마다 새 clientJobId라서
     * 한 번 누르면 한 장이다. outcome_unknown은 종이를 확인하라고 알리고 다시 보내지 않는다.
     */
    private void printStrip(Strip.Result r, PrintDone cb) {
        String jobId = UUID.randomUUID().toString();
        new Thread(() -> {
            boolean ok = false, retry = true;
            String msg;
            try {
                JSONObject profile = host.profile().getJSONObject("profile");
                int width = profile.getJSONObject("paper").getInt("contentWidthDots");
                if (width != r.width) throw new Host.HostError("WIDTH_CHANGED", 0, "");
                JSONObject job = host.submit(jobId, profile, r);
                long until = SystemClock.elapsedRealtime() + 60_000;
                String state = job.getString("state");
                while (!isTerminal(state) && SystemClock.elapsedRealtime() < until) {
                    Thread.sleep(600);
                    job = host.job(jobId);
                    state = job.getString("state");
                }
                switch (state) {
                    case "submitted":
                        ok = true;
                        msg = "출력했어요";
                        break;
                    case "rendered":
                        ok = true;
                        msg = "가상 출력으로 처리했어요 (PC 화면에서 확인)";
                        break;
                    case "outcome_unknown":
                        retry = false;
                        msg = "출력 결과를 확인할 수 없어요. 종이가 나왔는지 먼저 확인해 주세요";
                        break;
                    case "failed_before_submit":
                    case "virtual_failed":
                        msg = failureMessage(job.optJSONObject("failure"));
                        break;
                    default:
                        retry = false;
                        msg = "출력 상태를 끝까지 확인하지 못했어요. 종이를 확인해 주세요";
                }
            } catch (Host.HostError e) {
                msg = errorMessage(e);
            } catch (Exception e) {
                msg = "출력하지 못했어요 (" + e.getMessage() + ")";
            }
            final boolean fOk = ok, fRetry = retry;
            final String fMsg = msg;
            main.post(() -> cb.done(fOk, fRetry, fMsg));
        }).start();
    }

    private static boolean isTerminal(String state) {
        return !"accepted".equals(state) && !"rendering".equals(state) && !"submitting".equals(state);
    }

    private static String failureMessage(JSONObject failure) {
        String code = failure == null ? "" : failure.optString("code");
        if ("PRINTER_NOT_FOUND".equals(code)) return "프린터를 찾지 못했어요. 전원과 USB 연결을 확인한 뒤 다시 시도해 주세요";
        String m = failure == null ? "" : failure.optString("message");
        return m.isEmpty() ? "프린터로 보내지 못했어요. 다시 시도해 주세요" : m;
    }

    private static String errorMessage(Host.HostError e) {
        switch (e.code) {
            case "NETWORK":
            case "PAIR_FAILED":
                return "PC 출력 프로그램에 연결하지 못했어요. PC 프로그램과 연결 케이블을 확인해 주세요";
            case "PRINTER_BUSY":
                return "다른 출력이 진행 중이에요. 잠시 후 다시 시도해 주세요";
            case "PROFILE_UNVERIFIED":
                return "프린터 검수가 아직 안 됐어요. 직원을 불러 주세요";
            case "WIDTH_CHANGED":
            case "PROFILE_CHANGED":
                return "프린터 설정이 바뀌었어요. 다시 찍어 주세요";
            default:
                return e.getMessage() == null || e.getMessage().isEmpty()
                        ? "출력하지 못했어요 (" + e.code + ")" : e.getMessage();
        }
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

    // ---------------- 기기별 보정값 (재부팅해도 유지) ----------------

    private android.content.SharedPreferences prefs() {
        return getSharedPreferences("device", MODE_PRIVATE);
    }

    private void loadDeviceSettings() {
        android.content.SharedPreferences p = prefs();
        Cam.cameraId = p.getString("cameraId", null);
        Cam.rotation = p.getInt("rotation", 0);
        Cam.mirror = p.getBoolean("mirror", true);
        Strip.bleedStrength = p.getFloat("bleed", 1f);
    }

    private void saveDeviceSettings() {
        prefs().edit().putString("cameraId", Cam.cameraId).putInt("rotation", Cam.rotation)
                .putBoolean("mirror", Cam.mirror).putFloat("bleed", Strip.bleedStrength).apply();
    }

    /** 관리자 시트의 "카메라·출력" 묶음. 값은 누를 때마다 다음 값으로 돌아간다. */
    private void addDeviceSection(LinearLayout body) {
        body.addView(sectionHeader("카메라·출력"));
        LinearLayout g = group();
        String[] ids;
        try {
            ids = ((android.hardware.camera2.CameraManager) getSystemService(CAMERA_SERVICE)).getCameraIdList();
        } catch (Exception e) {
            ids = new String[0];
        }
        final String[] camIds = ids;
        TextView camV = text(Cam.cameraId != null ? Cam.cameraId : (camIds.length > 0 ? camIds[0] : "없음"),
                17, Ios.GRAY, Ui.regular);
        LinearLayout r1 = listRow(settingsIcon(Ui.G_CAMERA, Ios.GRAY), "카메라", camV);
        rowPressable(r1, () -> {
            if (camIds.length == 0) return;
            String cur = camV.getText().toString();
            int i = 0;
            while (i < camIds.length && !camIds[i].equals(cur)) i++;
            Cam.cameraId = camIds[(i + 1) % camIds.length];
            camV.setText(Cam.cameraId);
            saveDeviceSettings();
        });
        g.addView(r1);
        g.addView(separator(dp(60)));
        TextView rotV = text(Cam.rotation + "°", 17, Ios.GRAY, Ui.regular);
        LinearLayout r2 = listRow(settingsIcon(Ui.G_CAMERA, Ios.ORANGE), "카메라 회전", rotV);
        rowPressable(r2, () -> {
            Cam.rotation = (Cam.rotation + 90) % 360;
            rotV.setText(Cam.rotation + "°");
            saveDeviceSettings();
        });
        g.addView(r2);
        g.addView(separator(dp(60)));
        TextView mirV = text(Cam.mirror ? "켬" : "끔", 17, Ios.GRAY, Ui.regular);
        LinearLayout r3 = listRow(settingsIcon(Ui.G_CAMERA, Ios.INDIGO), "좌우 반전", mirV);
        rowPressable(r3, () -> {
            Cam.mirror = !Cam.mirror;
            mirV.setText(Cam.mirror ? "켬" : "끔");
            saveDeviceSettings();
        });
        g.addView(r3);
        g.addView(separator(dp(60)));
        TextView bleedV = text(String.format(Locale.US, "%.1f", Strip.bleedStrength), 17, Ios.GRAY, Ui.regular);
        LinearLayout r4 = listRow(settingsIcon(Ui.G_PRINTER, Ios.GRAY), "번짐 세기", bleedV);
        rowPressable(r4, () -> {
            float v = Math.round(Strip.bleedStrength * 10) / 10f + 0.1f;
            Strip.bleedStrength = v > 1.5f ? 0.5f : v;
            bleedV.setText(String.format(Locale.US, "%.1f", Strip.bleedStrength));
            saveDeviceSettings();
        });
        g.addView(r4);
        g.addView(separator(dp(60)));
        TextView pcV = text("확인", 17, Ios.BLUE, Ui.regular);
        LinearLayout r5 = listRow(settingsIcon(Ui.G_PRINTER, Ios.GREEN), "PC 출력 프로그램", pcV);
        rowPressable(r5, () -> {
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
        g.addView(r5);
        body.addView(g);
        body.addView(sectionFooter("번짐 세기는 종이가 미리보기보다 어두우면 올리고, 밝으면 내려요.\n"
                + "PC와는 adb reverse로 연결해요(apps/toss-front/build.sh install)."));
    }

    private void openAdmin() {
        if (sheet != null) return;
        LinearLayout body = sheetBody();
        addDeviceSection(body);
        body.addView(sectionHeader("기기"));
        LinearLayout g = group();
        Object[][] rows = {
                {Ui.G_WIFI, Ios.BLUE, "Wi-Fi", Settings.ACTION_WIFI_SETTINGS},
                {Ui.G_WRENCH, Ios.GRAY, "개발자 옵션 (무선 디버깅)", Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS},
                {Ui.G_SUN, Ios.BLUE, "디스플레이", Settings.ACTION_DISPLAY_SETTINGS},
                {Ui.G_SPEAKER, Ios.PINK, "사운드", Settings.ACTION_SOUND_SETTINGS},
                {Ui.G_TIMER, Ios.GRAY, "날짜 및 시간", Settings.ACTION_DATE_SETTINGS}};
        for (int i = 0; i < rows.length; i++) {
            final String action = (String) rows[i][3];
            LinearLayout r = listRow(settingsIcon((Integer) rows[i][0], (Integer) rows[i][1]),
                    (String) rows[i][2], chevron());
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

    /** 잠금 모드: 알림센터·상단바·최근 앱·다른 앱 실행이 막힌다 */
    /** 관리자 시트에서 잠금을 잠시 푼 상태. 다음 재부팅이나 다시 잠그기 전까지 유지. */
    private static boolean kioskPaused = false;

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

    /** 촬영 카드의 셔터 버튼 (아이폰 카메라 셔터 모양, 천천히 숨 쉬듯) */
    final class ShutterView extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final long start = SystemClock.uptimeMillis();

        ShutterView(Context c) {
            super(c);
        }

        @Override
        protected void onDraw(Canvas c) {
            float w = getWidth(), cx = w / 2f, cy = getHeight() / 2f;
            float t = (SystemClock.uptimeMillis() - start) / 1000f;
            float breathe = 1f + 0.035f * (float) Math.sin(t * 2.4);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(dp(4));
            p.setColor(Color.WHITE);
            c.drawCircle(cx, cy, w / 2f - dp(3), p);
            p.setStyle(Paint.Style.FILL);
            c.drawCircle(cx, cy, (w / 2f - dp(9)) * breathe, p);
            postInvalidateDelayed(33);
        }
    }

    /** 네 컷 띠 미리보기. reveal 로 한 컷씩 통 튀어나오게 할 수 있다. */
    final class StripView extends View {
        private int frame, filter;
        private final float[] cellScale = {1, 1, 1, 1};
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint shadow = new Paint(Paint.ANTI_ALIAS_FLAG);
        private boolean shadowed, outlined;

        StripView(Context c) {
            super(c);
        }

        void setShadowed(boolean s) {
            shadowed = s;
            if (s) {
                setLayerType(LAYER_TYPE_SOFTWARE, null);
                shadow.setColor(Color.WHITE);
                shadow.setShadowLayer(dp(6), 0, dp(2), 0x33000000);
            }
        }

        void setOutlined(boolean o) {
            outlined = o;
        }

        void set(int frame, int filter, int shown) {
            this.frame = frame;
            this.filter = filter;
            for (int i = 0; i < 4; i++) cellScale[i] = i < shown ? 1f : 0f;
            invalidate();
        }

        void reveal(int shown) {
            int i = shown - 1;
            if (i < 0 || i > 3) return;
            new Spring(0f, 320f, 0.5f, v -> {
                cellScale[i] = v;
                invalidate();
            }).animateTo(1f);
        }

        @Override
        protected void onDraw(Canvas c) {
            float pad = shadowed ? dp(6) : 0;
            float w = getWidth() - 2 * pad, h = getHeight() - 2 * pad;
            float r = Math.min(w, h) * 0.1f;
            RectF outer = new RectF(pad, pad, pad + w, pad + h);
            if (shadowed) c.drawRoundRect(outer, r, r, shadow);
            p.setShader(new LinearGradient(0, pad, 0, pad + h, FRAME_COLORS[frame][0], FRAME_COLORS[frame][1],
                    Shader.TileMode.CLAMP));
            c.drawRoundRect(outer, r, r, p);
            p.setShader(null);
            if (outlined || frame == 0) {
                Paint o = new Paint(Paint.ANTI_ALIAS_FLAG);
                o.setStyle(Paint.Style.STROKE);
                o.setStrokeWidth(Math.max(1, dp(0.5f)));
                o.setColor(0x33000000);
                c.drawRoundRect(outer, r, r, o);
            }
            float in = w * 0.1f, gap = w * 0.08f;
            float cellH = (h - 2 * in - 3 * gap - h * 0.06f) / 4f;
            for (int i = 0; i < 4; i++) {
                float s = cellScale[i];
                if (s <= 0.001f) continue;
                float t = pad + in + i * (cellH + gap);
                RectF cell = new RectF(pad + in, t, pad + w - in, t + cellH);
                float cx = cell.centerX(), cy = cell.centerY();
                float hw = cell.width() / 2 * s, hh = cell.height() / 2 * s;
                p.setShader(new LinearGradient(cx - hw, cy - hh, cx + hw, cy + hh,
                        FILTER_COLORS[filter][0], FILTER_COLORS[filter][1], Shader.TileMode.CLAMP));
                c.drawRoundRect(new RectF(cx - hw, cy - hh, cx + hw, cy + hh), r * 0.4f, r * 0.4f, p);
                p.setShader(null);
            }
        }
    }

    /** 필터 색 견본 동그라미 */
    final class SwatchCircle extends View {
        private int[] colors = {Color.GRAY, Color.DKGRAY};
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);

        SwatchCircle(Context c) {
            super(c);
        }

        void set(int[] colors) {
            this.colors = colors;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight();
            p.setShader(new LinearGradient(0, 0, w, h, colors[0], colors[1], Shader.TileMode.CLAMP));
            c.drawCircle(w / 2, h / 2, Math.min(w, h) / 2, p);
        }
    }
}
