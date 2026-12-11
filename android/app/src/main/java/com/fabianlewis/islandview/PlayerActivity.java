package com.fabianlewis.islandview;

import android.app.Activity;
import android.app.PictureInPictureParams;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.os.Build;
import android.util.Rational;
import android.content.Intent;
import android.graphics.Color;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.TextView;

import androidx.annotation.OptIn;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.ui.PlayerView;

import org.json.JSONArray;
import org.json.JSONObject;

/** Full-screen player. Handles live channel zapping with Up/Down on a remote. */
@OptIn(markerClass = UnstableApi.class)
public class PlayerActivity extends Activity {
    private ExoPlayer player;
    private PlayerView view;
    private TextView banner;
    private JSONArray items;
    private int index;
    private boolean live, triedAlt, ended, pipEnded;
    private int retries;
    private String error;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable hideBanner = () -> banner.setVisibility(View.GONE);

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON | WindowManager.LayoutParams.FLAG_FULLSCREEN);
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);

        Intent in = getIntent();
        try { items = new JSONArray(in.getStringExtra("items")); } catch (Exception e) { items = new JSONArray(); }
        index = in.getIntExtra("index", 0);
        live = in.getBooleanExtra("live", false);
        long start = in.getLongExtra("start", 0);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        view = new PlayerView(this);
        view.setKeepContentOnPlayerReset(true);
        view.setShowNextButton(false);
        view.setShowPreviousButton(false);
        if (live) { view.setShowFastForwardButton(false); view.setShowRewindButton(false); }
        root.addView(view, new FrameLayout.LayoutParams(-1, -1));

        banner = new TextView(this);
        banner.setTextColor(Color.WHITE);
        banner.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        banner.setBackgroundColor(0xCC000000);
        int pad = (int) (16 * getResources().getDisplayMetrics().density);
        banner.setPadding(pad, pad / 2, pad, pad / 2);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.START);
        lp.setMargins(pad, pad, pad, pad);
        root.addView(banner, lp);
        setContentView(root);

        DefaultHttpDataSource.Factory http = new DefaultHttpDataSource.Factory()
                .setAllowCrossProtocolRedirects(true)
                .setConnectTimeoutMs(15000)
                .setReadTimeoutMs(20000)
                .setUserAgent("IslandView/1.0 (Linux; Android)");
        // bigger buffer = fewer stalls on IPTV streams
        DefaultLoadControl load = new DefaultLoadControl.Builder()
                .setBufferDurationsMs(20000, 60000, 2500, 6000)
                .build();
        player = new ExoPlayer.Builder(this)
                .setLoadControl(load)
                .setMediaSourceFactory(new DefaultMediaSourceFactory(this).setDataSourceFactory(http))
                .build();
        view.setPlayer(player);
        player.addListener(new Player.Listener() {
            @Override public void onPlayerError(PlaybackException e) {
                String url = currentUrl();
                // a dropped connection: reconnect a few times before anything else
                if (retries < 3 && e.errorCode >= 2000 && e.errorCode < 3000) {
                    retries++;
                    handler.postDelayed(() -> { if (player != null) prepare(url, 0); }, 1500);
                    return;
                }
                // try the other stream type once (HLS <-> MPEG-TS) before giving up
                if (!triedAlt && url != null && (url.endsWith(".m3u8") || url.endsWith(".ts"))) {
                    triedAlt = true;
                    String alt = url.endsWith(".m3u8") ? url.substring(0, url.length() - 5) + ".ts" : url.substring(0, url.length() - 3) + ".m3u8";
                    prepare(alt, 0);
                    return;
                }
                error = e.getErrorCodeName();
                showBanner("This stream won't play right now. It may be offline, or your provider may be limiting connections.", 0);
            }
            @Override public void onPlaybackStateChanged(int state) {
                if (state == Player.STATE_ENDED && !live) { ended = true; finishWithResult(); }
                if (state == Player.STATE_READY) { error = null; retries = 0; }
            }
        });
        load(index, start);
    }

    private String currentUrl() {
        MediaItem m = player.getCurrentMediaItem();
        return m != null && m.localConfiguration != null ? m.localConfiguration.uri.toString() : null;
    }

    private void load(int i, long startMs) {
        JSONObject it = items.optJSONObject(i);
        if (it == null) return;
        triedAlt = false;
        prepare(it.optString("url"), startMs);
        String sub = it.optString("sub", "");
        showBanner(it.optString("title") + (sub.isEmpty() ? "" : "\n" + sub), 4000);
    }

    private void prepare(String url, long startMs) {
        player.setMediaItem(MediaItem.fromUri(url), startMs > 0 ? startMs : C.TIME_UNSET);
        player.prepare();
        player.setPlayWhenReady(true);
    }

    private void showBanner(String text, long ms) {
        banner.setText(text);
        banner.setVisibility(View.VISIBLE);
        handler.removeCallbacks(hideBanner);
        if (ms > 0) handler.postDelayed(hideBanner, ms);
    }

    private void zap(int d) {
        int n = items.length();
        if (n < 2) return;
        index = ((index + d) % n + n) % n;
        load(index, 0);
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        if (e.getAction() == KeyEvent.ACTION_DOWN) {
            int k = e.getKeyCode();
            if (k == KeyEvent.KEYCODE_BACK || k == KeyEvent.KEYCODE_ESCAPE) {
                if (view.isControllerFullyVisible()) { view.hideController(); return true; }
                finishWithResult();
                return true;
            }
            if (live && !view.isControllerFullyVisible()) {
                if (k == KeyEvent.KEYCODE_DPAD_UP || k == KeyEvent.KEYCODE_CHANNEL_UP) { zap(-1); return true; }
                if (k == KeyEvent.KEYCODE_DPAD_DOWN || k == KeyEvent.KEYCODE_CHANNEL_DOWN) { zap(1); return true; }
            }
            if (!view.isControllerFullyVisible() && (k == KeyEvent.KEYCODE_DPAD_CENTER || k == KeyEvent.KEYCODE_ENTER)) {
                view.showController();
                return true;
            }
        }
        return view.dispatchKeyEvent(e) || super.dispatchKeyEvent(e);
    }

    // Home button while watching: keep playing in a small corner window
    @Override
    protected void onUserLeaveHint() {
        super.onUserLeaveHint();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && player != null && player.isPlaying()
                && getPackageManager().hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) {
            try {
                enterPictureInPictureMode(new PictureInPictureParams.Builder().setAspectRatio(new Rational(16, 9)).build());
            } catch (Exception ignored) { }
        }
    }

    @Override
    public void onPictureInPictureModeChanged(boolean inPip, Configuration cfg) {
        super.onPictureInPictureModeChanged(inPip, cfg);
        view.setUseController(!inPip);
        if (inPip) banner.setVisibility(View.GONE); else pipEnded = true;
    }

    @Override
    protected void onResume() {
        super.onResume();
        pipEnded = false;
    }

    @Override
    public void onBackPressed() { finishWithResult(); }

    private void finishWithResult() {
        Intent out = new Intent();
        if (player != null) {
            long dur = player.getDuration();
            out.putExtra("position", Math.max(0, player.getCurrentPosition()));
            out.putExtra("duration", dur == C.TIME_UNSET ? 0 : dur);
        }
        out.putExtra("ended", ended);
        out.putExtra("index", index);
        if (error != null) out.putExtra("error", error);
        setResult(RESULT_OK, out);
        finish();
    }

    @Override
    protected void onStop() {
        super.onStop();
        // closing the corner window ends playback and returns to the app
        if (pipEnded && !isFinishing()) { finishWithResult(); return; }
        if (player != null && !isFinishing()) player.pause();
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        if (player != null) { player.release(); player = null; }
        super.onDestroy();
    }
}
