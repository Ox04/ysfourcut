package com.example.booth;

import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * iOS 모달 시트.
 * - pageSheet: 아래에서 스프링으로 올라오고, 뒤 화면은 살짝 작아지며 모서리가 둥글어진다.
 *   위쪽 손잡이 부분을 아래로 끌면 손가락을 따라 내려가고, 충분히 끌면 닫힌다.
 * - fullScreen: 화면 전체를 덮는다(카메라처럼). 뒤 화면 효과 없음.
 */
final class Sheet extends FrameLayout {

    interface Presenter {
        /** 0(닫힘) ~ 1(열림). 뒤 화면을 작게·둥글게 만드는 데 쓴다. */
        void onSheetProgress(float p);
    }

    private final boolean fullScreen;
    private final View scrim;
    private final FrameLayout card;
    private final Presenter presenter;
    private final Spring spring;
    private final int cardTop;
    private final int cardHeight;
    private Runnable onDismissed;
    private boolean dismissing;

    final TextView doneButton;
    final TextView leftButton;
    final TextView titleView;

    Sheet(Context ctx, boolean fullScreen, boolean dark, String title, String doneLabel, String leftLabel,
          View content, Presenter presenter) {
        super(ctx);
        this.fullScreen = fullScreen;
        this.presenter = presenter;
        int screenH = getResources().getDisplayMetrics().heightPixels;
        cardTop = fullScreen ? 0 : dp(34);
        cardHeight = screenH - cardTop;

        scrim = new View(ctx);
        scrim.setBackgroundColor(Color.BLACK);
        scrim.setAlpha(0f);
        scrim.setOnClickListener(v -> {
            if (!this.fullScreen && !modal) dismiss(null);
        });
        addView(scrim, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        card = new FrameLayout(ctx);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(dark ? Color.BLACK : Ios.GROUPED_BG);
        float r = fullScreen ? 0 : dp(12);
        bg.setCornerRadii(new float[]{r, r, r, r, 0, 0, 0, 0});
        card.setBackground(bg);
        card.setClickable(true);
        LayoutParams cl = new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, cardHeight);
        cl.topMargin = cardTop;
        addView(card, cl);

        // 손잡이 (pageSheet 만)
        if (!fullScreen) {
            View grabber = new View(ctx);
            GradientDrawable gg = new GradientDrawable();
            gg.setColor(0x4D3C3C43);
            gg.setCornerRadius(dp(3));
            grabber.setBackground(gg);
            LayoutParams gl = new LayoutParams(dp(36), dp(5), Gravity.CENTER_HORIZONTAL | Gravity.TOP);
            gl.topMargin = dp(6);
            card.addView(grabber, gl);
        }

        // 내비게이션 바: [왼쪽] 제목 [완료]
        int navH = dp(56);
        FrameLayout nav = new FrameLayout(ctx);
        int fg = dark ? Color.WHITE : Color.BLACK;
        titleView = label(ctx, title, 17, fg, Ui.semibold);
        nav.addView(titleView, new LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
        doneButton = label(ctx, doneLabel == null ? "" : doneLabel, 17, Ios.BLUE, Ui.semibold);
        doneButton.setPadding(dp(20), dp(14), dp(20), dp(14));
        nav.addView(doneButton, new LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER_VERTICAL | Gravity.END));
        leftButton = label(ctx, leftLabel == null ? "" : leftLabel, 17, dark ? Color.WHITE : Ios.BLUE, Ui.regular);
        leftButton.setPadding(dp(20), dp(14), dp(20), dp(14));
        nav.addView(leftButton, new LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER_VERTICAL | Gravity.START));
        if (doneLabel != null) Ui.pressable(doneButton, 0.92f, () -> dismiss(null));
        if (leftLabel != null) Ui.pressable(leftButton, 0.92f, () -> dismiss(null));
        LayoutParams nl = new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, navH);
        nl.topMargin = fullScreen ? dp(8) : dp(10);
        card.addView(nav, nl);

        ScrollView scroll = new ScrollView(ctx);
        scroll.setOverScrollMode(OVER_SCROLL_NEVER);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setFillViewport(true);
        scroll.addView(content, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        LayoutParams sl = new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        sl.topMargin = nl.topMargin + navH;
        card.addView(scroll, sl);

        spring = new Spring(0f, 340f, 0.92f, this::apply);
        apply(0f);
    }

    private static TextView label(Context ctx, String s, float sp, int color, android.graphics.Typeface tf) {
        TextView t = new TextView(ctx);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        t.setTypeface(tf);
        t.setIncludeFontPadding(false);
        return t;
    }

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private boolean modal;
    private long touchGuardUntil;

    /** 밖을 누르거나 아래로 끌어도 닫히지 않음. [완료]로만 닫힌다. */
    void setModal(boolean m) {
        modal = m;
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent e) {
        // 열린 직후 잠깐은 터치를 먹는다: 여는 버튼을 연타한 손가락이 시트 안을 누르지 않게
        if (android.os.SystemClock.uptimeMillis() < touchGuardUntil) return true;
        return super.dispatchTouchEvent(e);
    }

    void show() {
        touchGuardUntil = android.os.SystemClock.uptimeMillis() + 700;
        dismissing = false;
        spring.config(340f, 0.92f).animateTo(1f);
    }

    void dismiss(Runnable after) {
        if (dismissing) return;
        dismissing = true;
        if (after != null) onDismissed = after;
        spring.config(420f, 1f).animateTo(0f, () -> {
            if (getParent() instanceof ViewGroup) ((ViewGroup) getParent()).removeView(this);
            if (onDismissedHook != null) onDismissedHook.run();
            if (onDismissed != null) onDismissed.run();
        });
    }

    private Runnable onDismissedHook;

    void setOnDismissedHook(Runnable r) {
        onDismissedHook = r;
    }

    boolean isDismissing() {
        return dismissing;
    }

    private void apply(float p) {
        card.setTranslationY((1f - p) * cardHeight);
        scrim.setAlpha(fullScreen ? 0f : 0.4f * Ui.clamp(p, 0, 1));
        if (presenter != null && !fullScreen) presenter.onSheetProgress(Ui.clamp(p, 0, 1));
    }

    // ---------------- 아래로 끌어서 닫기 ----------------

    private boolean dragging;
    private float downY;
    private VelocityTracker vt;

    private boolean maybeDrag;

    @Override
    public boolean onInterceptTouchEvent(MotionEvent e) {
        if (fullScreen || dismissing || modal) return false;
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: {
                // 윗부분(손잡이·제목줄)을 누르면 끌기 후보. 버튼 탭은 그대로 아래로 전달된다.
                float y = e.getY() - cardTop - card.getTranslationY();
                maybeDrag = y >= 0 && y < dp(70);
                downY = e.getY();
                return false;
            }
            case MotionEvent.ACTION_MOVE:
                if (maybeDrag && e.getY() - downY > dp(8)) {
                    dragging = true;
                    downY = e.getY();
                    spring.cancel();
                    vt = VelocityTracker.obtain();
                    vt.addMovement(e);
                    return true;
                }
                return false;
            default:
                maybeDrag = false;
                return false;
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        if (!dragging) return super.onTouchEvent(e);
        if (vt != null) vt.addMovement(e);
        float dy = Math.max(0, e.getY() - downY);
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_MOVE:
                spring.snapTo(1f - dy / cardHeight);
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                dragging = false;
                float vy = 0;
                if (vt != null) {
                    vt.computeCurrentVelocity(1000);
                    vy = vt.getYVelocity();
                    vt.recycle();
                    vt = null;
                }
                if (dy > cardHeight * 0.22f || vy > dp(900)) dismiss(null);
                else spring.config(340f, 0.85f).animateTo(1f);
                return true;
            }
            default:
                return true;
        }
    }
}
