package com.fabianlewis.islandview;

import android.content.res.Configuration;
import android.os.Bundle;
import android.view.KeyEvent;
import com.getcapacitor.BridgeActivity;
import com.getcapacitor.PluginHandle;

public class MainActivity extends BridgeActivity {
    @Override
    public void onCreate(Bundle savedInstanceState) {
        registerPlugin(NativePlayerPlugin.class);
        registerPlugin(AppUpdaterPlugin.class);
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

    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        NativePlayerPlugin p = player();
        if (p != null && p.handleKey(e)) return true;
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
