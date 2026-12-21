package com.example.booth;

import android.app.Activity;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

/**
 * 94번: 노트북 부스 리모컨. PC 호스트의 리모컨 화면(#remote)을 전체 화면으로 띄운다.
 * 사진·카메라는 노트북 쪽에서만 다루고, 이 기기는 버튼과 상태 표시만 한다.
 * 연결이 끊기면(adb reverse 재연결, 호스트 재시작) 3초마다 다시 연다. 출력을 대신 다시 하지는 않는다.
 */
public class RemoteActivity extends Activity {
    private static final String URL = Host.BASE + "/pair?to=remote";
    private final Handler main = new Handler(Looper.getMainLooper());
    private WebView web;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        web.setOverScrollMode(View.OVER_SCROLL_NEVER);
        web.setWebViewClient(new WebViewClient() {
            @Override
            @SuppressWarnings("deprecation")
            public void onReceivedError(WebView view, int errorCode, String description, String failingUrl) {
                view.loadData("<body style='font:20px sans-serif;background:#f2f2f7;color:#6c6c70;"
                        + "display:grid;place-items:center;height:90vh'>노트북 부스에 다시 연결하는 중…</body>",
                        "text/html; charset=utf-8", "UTF-8");
                main.removeCallbacksAndMessages(null);
                main.postDelayed(() -> web.loadUrl(URL), 3000);
            }
        });
        setContentView(web);
        hideSystemBars();
        web.loadUrl(URL);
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
        main.removeCallbacksAndMessages(null);
        web.destroy();
        super.onDestroy();
    }
}
