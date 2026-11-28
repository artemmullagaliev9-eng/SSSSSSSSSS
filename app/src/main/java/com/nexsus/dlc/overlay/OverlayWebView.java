package com.nexsus.dlc.overlay;

import android.content.Context;
import android.view.KeyEvent;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.webkit.WebView;

/** WebView для оверлея: клавіатура без повноекранного режиму + кнопка "назад" закриває поле вводу. */
public class OverlayWebView extends WebView {
    public interface BackListener { void onBack(); }

    private BackListener backListener;

    public OverlayWebView(Context context) { super(context); }

    public void setBackListener(BackListener l) { backListener = l; }

    @Override
    public InputConnection onCreateInputConnection(EditorInfo outAttrs) {
        InputConnection ic = super.onCreateInputConnection(outAttrs);
        outAttrs.imeOptions |= EditorInfo.IME_FLAG_NO_EXTRACT_UI | EditorInfo.IME_FLAG_NO_FULLSCREEN;
        return ic;
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        if (e.getKeyCode() == KeyEvent.KEYCODE_BACK) {
            if (e.getAction() == KeyEvent.ACTION_UP && backListener != null) backListener.onBack();
            return true;
        }
        return super.dispatchKeyEvent(e);
    }
}
