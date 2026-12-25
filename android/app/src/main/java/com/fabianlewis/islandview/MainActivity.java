package com.fabianlewis.islandview;

import android.content.res.Configuration;
import android.os.Bundle;
import android.view.KeyEvent;
import android.webkit.WebView;
import com.getcapacitor.BridgeActivity;
import com.getcapacitor.PluginHandle;

public class MainActivity extends BridgeActivity {
    @Override
    public void onCreate(Bundle savedInstanceState) {
        registerPlugin(NativePlayerPlugin.class);
        registerPlugin(AppUpdaterPlugin.class);
        registerPlugin(FastFetchPlugin.class);
        registerPlugin(TvUiPlugin.class);
        super.onCreate(savedInstanceState);
    }

    private NativePlayerPlugin player() {
        try {
            PluginHandle h = getBridge() == null ? null : getBridge().getPlugin("NativePlayer");
            return h == null ? null : (NativePlayerPlugin) h.getInstance();
        } catch (Exception e) {
            return null;
        }
    }

    private TvUiPlugin tvui() {
        try {
            PluginHandle h = getBridge() == null ? null : getBridge().getPlugin("TvUi");
            return h == null ? null : (TvUiPlugin) h.getInstance();
        } catch (Exception e) {
            return null;
        }
    }

    private boolean jsBusy = false;
    private long jsSentAt = 0;

    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        NativePlayerPlugin p = player();
        if (p != null && p.handleKey(e)) return true;
        // native TV screen showing: Android's own focus handles the remote; Back has its own meaning
        TvUiPlugin t = tvui();
        if (t != null && t.active()) {
            if (e.getKeyCode() == KeyEvent.KEYCODE_BACK || e.getKeyCode() == KeyEvent.KEYCODE_ESCAPE) {
                if (e.getAction() == KeyEvent.ACTION_DOWN && e.getRepeatCount() == 0) t.onBack();
                return true;
            }
            if (t.handleKey(e)) return true;
            return super.dispatchKeyEvent(e);
        }
        // TV remote arrows go straight to the app's own navigation, whatever part of the screen
        // Android thinks has focus and whatever this TV calls the buttons
        String k = null;
        switch (e.getKeyCode()) {
            case KeyEvent.KEYCODE_DPAD_UP: k = "ArrowUp"; break;
            case KeyEvent.KEYCODE_DPAD_DOWN: k = "ArrowDown"; break;
            case KeyEvent.KEYCODE_DPAD_LEFT: k = "ArrowLeft"; break;
            case KeyEvent.KEYCODE_DPAD_RIGHT: k = "ArrowRight"; break;
            case KeyEvent.KEYCODE_CHANNEL_UP: k = "ChannelUp"; break;
            case KeyEvent.KEYCODE_CHANNEL_DOWN: k = "ChannelDown"; break;
        }
        WebView wv = getBridge() == null ? null : getBridge().getWebView();
        if (wv != null) {
            if (!wv.hasFocus() && wv.isShown()) wv.requestFocus();
            if (k != null) {
                if (e.getAction() == KeyEvent.ACTION_DOWN) {
                    // holding a button repeats it very fast; skip repeats while the app is still busy with the
                    // last one, so moves never pile up and keep going after you let go
                    long now = android.os.SystemClock.uptimeMillis();
                    if (e.getRepeatCount() > 0 && jsBusy && now - jsSentAt < 600) return true;
                    jsBusy = true;
                    jsSentAt = now;
                    wv.evaluateJavascript("window.__tvKey&&window.__tvKey('" + k + "')", r -> jsBusy = false);
                }
                return true;
            }
        }
        return super.dispatchKeyEvent(e);
    }

    @Override
    protected void onUserLeaveHint() {
        super.onUserLeaveHint();
        NativePlayerPlugin p = player();
        if (p != null) p.enterPipIfPlaying();
    }

    @Override
    public void onPictureInPictureModeChanged(boolean inPip, Configuration cfg) {
        super.onPictureInPictureModeChanged(inPip, cfg);
        NativePlayerPlugin p = player();
        if (p != null) p.onPipChanged(inPip);
    }
}
