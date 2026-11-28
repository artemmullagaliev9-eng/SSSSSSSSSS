package com.nexsus.dlc.overlay;

import android.app.Service;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONObject;

/**
 * Оверлей складається з трьох маленьких вікон замість одного на весь екран:
 *  ui     - меню або кружок (вікно рівно за розміром меню/кружка)
 *  fps    - лічильник FPS (маленьке вікно, перетягується)
 *  visual - приціл (на весь екран, але НЕ ловить дотики, вони йдуть у гру)
 * Тому решта екрана працює як звичайно.
 */
public class OverlayService extends Service {
    private static final String URL = "file:///android_asset/index.html";
    private static final String SHAPE_OFF = "\u0412\u0438\u043c\u043a\u043d\u0435\u043d\u043e"; // "Вимкнено"

    private WindowManager wm;
    private final Handler main = new Handler(Looper.getMainLooper());
    private float density;
    private int screenW, screenH;

    private OverlayWebView uiView, fpsView, crossView;
    private WindowManager.LayoutParams uiLp, fpsLp, crossLp;
    private boolean uiAdded, fpsAdded, crossAdded;
    private boolean uiBubble = false, uiFocusable = false;
    private int menuX, menuY, bubX, bubY;
    private int lastW = 0, lastH = 0;
    private boolean lastBubble = false;
    private String lastState = "{}";
    private volatile boolean menuDrag = false;

    // перетягування вікон
    private float dX, dY;
    private int dLx, dLy;
    private boolean dMoved;

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public int onStartCommand(Intent intent, int flags, int startId) { return START_STICKY; }

    @Override
    public void onCreate() {
        super.onCreate();
        wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        density = getResources().getDisplayMetrics().density;
        readScreen();
        bubX = dp(16); bubY = dp(80);
        menuY = dp(40);
        menuX = (screenW - menuWidth()) / 2;
        buildUi();
        buildCross();
        buildFps();
    }

    // ---------- допоміжне ----------
    private int dp(float v) { return Math.round(v * density); }

    private void readScreen() {
        DisplayMetrics dm = new DisplayMetrics();
        wm.getDefaultDisplay().getRealMetrics(dm);
        screenW = dm.widthPixels;
        screenH = dm.heightPixels;
    }

    private int menuWidth() { return Math.min(dp(420), (int) (screenW * 0.94f)); }

    private static int clamp(int v, int lo, int hi) { if (hi < lo) hi = lo; return Math.max(lo, Math.min(hi, v)); }

    private WindowManager.LayoutParams baseLp(int w, int h, int extraFlags) {
        int type = Build.VERSION.SDK_INT >= 26
                ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                : WindowManager.LayoutParams.TYPE_PHONE;
        int flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                | extraFlags;
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(w, h, type, flags, PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.START;
        if (Build.VERSION.SDK_INT >= 28) {
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        }
        return lp;
    }

    private OverlayWebView makeWebView(final String mode) {
        final OverlayWebView w = new OverlayWebView(this);
        w.setBackgroundColor(Color.TRANSPARENT);
        WebSettings s = w.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        w.addJavascriptInterface(new Bridge(), "AndroidOverlay");
        w.setWebViewClient(new WebViewClient() {
            @Override public void onPageFinished(WebView v, String url) {
                if (!"ui".equals(mode)) push(w);
            }
        });
        w.loadUrl(URL + "?mode=" + mode);
        return w;
    }

    // ---------- створення вікон ----------
    private void buildUi() {
        uiLp = baseLp(menuWidth(), Math.min(dp(520), (int) (screenH * 0.86f)), 0);
        uiLp.x = menuX; uiLp.y = menuY;
        uiView = makeWebView("ui");
        uiView.setBackListener(new OverlayWebView.BackListener() {
            @Override public void onBack() {
                uiView.evaluateJavascript("document.activeElement&&document.activeElement.blur()", null);
            }
        });
        uiView.setOnTouchListener(new View.OnTouchListener() {
            @Override public boolean onTouch(View v, MotionEvent e) { return onUiTouch(v, e); }
        });
        wm.addView(uiView, uiLp);
        uiAdded = true;
    }

    private void buildFps() {
        fpsLp = baseLp(dp(210), dp(46), 0);
        fpsLp.x = dp(14); fpsLp.y = dp(14);
        fpsView = makeWebView("fps");
        fpsView.setOnTouchListener(new View.OnTouchListener() {
            @Override public boolean onTouch(View v, MotionEvent e) {
                dragWindow(e, fpsLp, v);
                return true;
            }
        });
    }

    private void buildCross() {
        crossLp = baseLp(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE);
        // Android 12+ пропускає дотики крізь оверлей лише якщо він не більш ніж на 80% непрозорий
        if (Build.VERSION.SDK_INT >= 31) crossLp.alpha = 0.8f;
        crossView = makeWebView("visual");
    }

    // ---------- перетягування ----------
    private boolean dragWindow(MotionEvent e, WindowManager.LayoutParams lp, View v) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                dX = e.getRawX(); dY = e.getRawY(); dLx = lp.x; dLy = lp.y; dMoved = false;
                return false;
            case MotionEvent.ACTION_MOVE:
                float dx = e.getRawX() - dX, dy = e.getRawY() - dY;
                if (!dMoved && Math.hypot(dx, dy) > dp(8)) dMoved = true;
                if (dMoved) {
                    lp.x = clamp((int) (dLx + dx), 0, screenW - lp.width);
                    lp.y = clamp((int) (dLy + dy), 0, screenH - lp.height);
                    try { wm.updateViewLayout(v, lp); } catch (Exception ignored) { }
                }
                return dMoved;
            default:
                return false;
        }
    }

    private boolean onUiTouch(View v, MotionEvent e) {
        int a = e.getActionMasked();
        if (uiBubble) { // кружок: тягнемо вікно, короткий дотик = розгорнути меню
            dragWindow(e, uiLp, v);
            if (a == MotionEvent.ACTION_UP) {
                bubX = uiLp.x; bubY = uiLp.y;
                if (!dMoved) uiView.evaluateJavascript("window.__tap&&window.__tap()", null);
            }
            return true;
        }
        // меню: тягнемо тільки коли палець на шапці (JS кличе dragStart)
        if (a == MotionEvent.ACTION_DOWN) { dragWindow(e, uiLp, v); menuDrag = false; }
        else if (a == MotionEvent.ACTION_MOVE) { if (menuDrag) dragWindow(e, uiLp, v); }
        else if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) {
            menuDrag = false;
            if (!uiFocusable) { menuX = uiLp.x; menuY = uiLp.y; }
        }
        return false;
    }

    // ---------- розмір вікна меню / кружка ----------
    private void onReport(int w, int h, boolean bubble) {
        if (!uiAdded) return;
        lastW = w; lastH = h; lastBubble = bubble;
        int nw, nh, nx, ny;
        if (bubble) {
            uiBubble = true;
            nw = dp(w > 0 ? w : 56); nh = dp(h > 0 ? h : 56);
            nx = bubX; ny = bubY;
        } else {
            uiBubble = false;
            nw = menuWidth();
            nh = Math.min(Math.max(dp(h), dp(120)), (int) (screenH * 0.86f));
            nx = menuX; ny = uiFocusable ? 0 : menuY;
        }
        nx = clamp(nx, 0, screenW - nw);
        ny = clamp(ny, 0, screenH - nh);
        if (bubble) { bubX = nx; bubY = ny; }
        else if (!uiFocusable) { menuX = nx; menuY = ny; }
        if (uiLp.width != nw || uiLp.height != nh || uiLp.x != nx || uiLp.y != ny) {
            uiLp.width = nw; uiLp.height = nh; uiLp.x = nx; uiLp.y = ny;
            try { wm.updateViewLayout(uiView, uiLp); } catch (Exception ignored) { }
        }
    }

    // ---------- клавіатура ----------
    private void onFocus(boolean f) {
        if (!uiAdded || f == uiFocusable) return;
        uiFocusable = f;
        InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        if (f) {
            uiLp.flags &= ~WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE;
            uiLp.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN;
            uiLp.y = 0;
            try { wm.updateViewLayout(uiView, uiLp); } catch (Exception ignored) { }
            uiView.requestFocus();
            main.postDelayed(new Runnable() {
                @Override public void run() {
                    InputMethodManager m = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
                    if (uiFocusable && m != null) m.showSoftInput(uiView, 0);
                }
            }, 300);
        } else {
            if (imm != null) imm.hideSoftInputFromWindow(uiView.getWindowToken(), 0);
            uiLp.flags |= WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE;
            uiLp.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING;
            uiLp.y = clamp(menuY, 0, screenH - uiLp.height);
            try { wm.updateViewLayout(uiView, uiLp); } catch (Exception ignored) { }
        }
    }

    // ---------- стан між вікнами ----------
    private void push(WebView v) {
        if (v != null) v.evaluateJavascript("window.applyState&&window.applyState(" + lastState + ")", null);
    }

    private void onState(String json) {
        lastState = json;
        boolean fps = true, cross = true;
        try {
            JSONObject o = new JSONObject(json);
            fps = o.optBoolean("fpsOverlay", true);
            cross = !SHAPE_OFF.equals(o.optString("shape", ""));
        } catch (Exception ignored) { }
        try {
            if (fps && !fpsAdded) { wm.addView(fpsView, fpsLp); fpsAdded = true; }
            else if (!fps && fpsAdded) { wm.removeViewImmediate(fpsView); fpsAdded = false; }
            if (cross && !crossAdded) { wm.addView(crossView, crossLp); crossAdded = true; }
            else if (!cross && crossAdded) { wm.removeViewImmediate(crossView); crossAdded = false; }
        } catch (Exception ignored) { }
        push(fpsView);
        push(crossView);
    }

    // ---------- міст JS <-> Java ----------
    public class Bridge {
        @JavascriptInterface public void report(final int w, final int h, final boolean bubble) {
            main.post(new Runnable() { @Override public void run() { onReport(w, h, bubble); } });
        }
        @JavascriptInterface public void dragStart() { menuDrag = true; }
        @JavascriptInterface public void pushState(final String json) {
            main.post(new Runnable() { @Override public void run() { onState(json); } });
        }
        @JavascriptInterface public void setFocusable(final boolean f) {
            main.post(new Runnable() { @Override public void run() { onFocus(f); } });
        }
    }

    // ---------- поворот екрана (у Standoff 2 екран горизонтальний) ----------
    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        main.postDelayed(new Runnable() {
            @Override public void run() {
                readScreen();
                onReport(lastW, lastH, lastBubble);
                if (fpsAdded) {
                    fpsLp.x = clamp(fpsLp.x, 0, screenW - fpsLp.width);
                    fpsLp.y = clamp(fpsLp.y, 0, screenH - fpsLp.height);
                    try { wm.updateViewLayout(fpsView, fpsLp); } catch (Exception ignored) { }
                }
            }
        }, 300);
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        try { if (uiAdded) wm.removeViewImmediate(uiView); } catch (Exception ignored) { }
        try { if (fpsAdded) wm.removeViewImmediate(fpsView); } catch (Exception ignored) { }
        try { if (crossAdded) wm.removeViewImmediate(crossView); } catch (Exception ignored) { }
        if (uiView != null) uiView.destroy();
        if (fpsView != null) fpsView.destroy();
        if (crossView != null) crossView.destroy();
    }
}
