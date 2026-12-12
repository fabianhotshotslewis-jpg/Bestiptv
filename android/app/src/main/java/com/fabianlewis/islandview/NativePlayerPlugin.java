package com.fabianlewis.islandview;

import android.app.Activity;
import android.app.PictureInPictureParams;
import android.app.UiModeManager;
import android.content.Context;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Color;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Rational;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.webkit.WebView;
import android.widget.FrameLayout;
import android.widget.TextView;

import androidx.annotation.OptIn;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.hls.DefaultHlsExtractorFactory;
import androidx.media3.exoplayer.hls.HlsMediaSource;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.exoplayer.source.ProgressiveMediaSource;
import androidx.media3.extractor.DefaultExtractorsFactory;
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory;
import androidx.media3.ui.PlayerView;

import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * ExoPlayer that sits inside the app: in a half-screen area the web page reserves,
 * or full screen. Up/Down changes channel in full screen; Back returns to half screen.
 */
@CapacitorPlugin(name = "NativePlayer")
@OptIn(markerClass = UnstableApi.class)
public class NativePlayerPlugin extends Plugin {
    private FrameLayout box;
    private PlayerView view;
    private ExoPlayer player;
    private TextView banner;
    private JSONArray items = new JSONArray();
    private int index, retries;
    private boolean live, full, inPip, triedAlt;
    private HlsMediaSource.Factory hlsFactory;
    private ProgressiveMediaSource.Factory fileFactory;
    // live stream stuck buffering for 20s: reconnect
    private final Runnable stuck = () -> { String u = currentUrl(); if (player != null && live && u != null) { showBanner("Reconnecting…", 2500); prepare(u, 0); } };
    private float rx, ry, rw, rh; // half-screen area, in web (CSS) pixels
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable hideBanner = () -> { if (banner != null) banner.setVisibility(View.GONE); };
    private final Runnable tick = new Runnable() {
        @Override public void run() { sendProgress(); handler.postDelayed(this, 5000); }
    };

    // ---------------- calls from the web app ----------------

    @PluginMethod
    public void open(PluginCall call) {
        JSArray arr = call.getArray("items");
        if (arr == null || arr.length() == 0) { call.reject("Nothing to play"); return; }
        final String itemsJson = arr.toString();
        final int idx = call.getInt("index", 0);
        final boolean isLive = call.getBoolean("live", false);
        Double st = call.getDouble("startPosition", 0.0);
        final long start = st == null ? 0L : st.longValue();
        final JSObject rect = call.getObject("rect", new JSObject());
        final boolean wantFull = call.getBoolean("full", false);
        getActivity().runOnUiThread(() -> {
            try {
                ensureView();
                items = new JSONArray(itemsJson);
                index = idx;
                live = isLive;
                readRect(rect);
                view.setShowFastForwardButton(!live);
                view.setShowRewindButton(!live);
                load(index, start);
                setFull(wantFull);
                handler.removeCallbacks(tick);
                handler.postDelayed(tick, 5000);
                call.resolve();
            } catch (Exception e) {
                call.reject(e.getMessage() == null ? "Could not start player" : e.getMessage());
            }
        });
    }

    @PluginMethod
    public void setRect(PluginCall call) {
        final JSObject rect = call.getObject("rect", new JSObject());
        getActivity().runOnUiThread(() -> { readRect(rect); applyLayout(); call.resolve(); });
    }

    @PluginMethod
    public void setFullscreen(PluginCall call) {
        final boolean f = call.getBoolean("full", false);
        getActivity().runOnUiThread(() -> { if (box != null) setFull(f); call.resolve(); });
    }

    @PluginMethod
    public void close(PluginCall call) {
        getActivity().runOnUiThread(() -> { JSObject r = state(); release(); call.resolve(r); });
    }

    // ---------------- hooks from MainActivity ----------------

    /** Returns true when the key was used by the player. */
    public boolean handleKey(KeyEvent e) {
        if (box == null || !(full || inPip)) return false;
        int k = e.getKeyCode();
        boolean down = e.getAction() == KeyEvent.ACTION_DOWN;
        if (k == KeyEvent.KEYCODE_BACK || k == KeyEvent.KEYCODE_ESCAPE) {
            if (down) {
                if (view.isControllerFullyVisible()) view.hideController();
                else setFull(false);
            }
            return true;
        }
        if (!down) return view.dispatchKeyEvent(e);
        if (live && !view.isControllerFullyVisible()) {
            if (k == KeyEvent.KEYCODE_DPAD_UP || k == KeyEvent.KEYCODE_CHANNEL_UP) { zap(-1); return true; }
            if (k == KeyEvent.KEYCODE_DPAD_DOWN || k == KeyEvent.KEYCODE_CHANNEL_DOWN) { zap(1); return true; }
        }
        if (!view.isControllerFullyVisible() && (k == KeyEvent.KEYCODE_DPAD_CENTER || k == KeyEvent.KEYCODE_ENTER)) {
            view.showController();
            return true;
        }
        return view.dispatchKeyEvent(e);
    }

    /** Home button while watching: keep playing in a small floating window. */
    public void enterPipIfPlaying() {
        Activity a = getActivity();
        if (player == null || !player.isPlaying() || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        if (!a.getPackageManager().hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) return;
        try {
            inPip = true;
            applyLayout();
            a.enterPictureInPictureMode(new PictureInPictureParams.Builder().setAspectRatio(new Rational(16, 9)).build());
        } catch (Exception ex) {
            inPip = false;
            applyLayout();
        }
    }

    public void onPipChanged(boolean pip) {
        inPip = pip;
        if (box != null) applyLayout();
    }

    @Override
    protected void handleOnPause() {
        super.handleOnPause();
        boolean pip = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && getActivity().isInPictureInPictureMode();
        if (player != null && !pip && !inPip) player.pause();
    }

    @Override
    protected void handleOnStop() {
        super.handleOnStop();
        if (player != null) player.pause();   // floating window was closed, or app left
    }

    @Override
    protected void handleOnDestroy() {
        release();
        super.handleOnDestroy();
    }

    // ---------------- internals ----------------

    private void ensureView() {
        if (box != null) return;
        Activity a = getActivity();
        box = new FrameLayout(a);
        box.setBackgroundColor(Color.BLACK);
        view = new PlayerView(a);
        view.setKeepContentOnPlayerReset(true);
        view.setShowNextButton(false);
        view.setShowPreviousButton(false);
        view.setFullscreenButtonClickListener(isFull -> setFull(isFull));
        box.addView(view, new FrameLayout.LayoutParams(-1, -1));

        banner = new TextView(a);
        banner.setTextColor(Color.WHITE);
        banner.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        banner.setBackgroundColor(0xCC000000);
        int pad = dp(10);
        banner.setPadding(pad, pad / 2, pad, pad / 2);
        FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.START);
        blp.setMargins(pad, pad, pad, pad);
        box.addView(banner, blp);

        DefaultHttpDataSource.Factory http = new DefaultHttpDataSource.Factory()
                .setAllowCrossProtocolRedirects(true)
                .setConnectTimeoutMs(15000)
                .setReadTimeoutMs(20000)
                .setUserAgent("IslandView/1.0 (Linux; Android)");
        // Large buffer measured in time, not size, so high-bitrate channels don't run it dry
        DefaultLoadControl load = new DefaultLoadControl.Builder()
                .setBufferDurationsMs(30000, 90000, 5000, 10000)
                .setTargetBufferBytes(96 * 1024 * 1024)
                .setPrioritizeTimeOverSizeThresholds(true)
                .build();
        // IPTV streams often have imperfect keyframes/timestamps; be forgiving instead of dropping picture or sound
        int tsFlags = DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES | DefaultTsPayloadReaderFactory.FLAG_DETECT_ACCESS_UNITS;
        DefaultExtractorsFactory extractors = new DefaultExtractorsFactory()
                .setTsExtractorFlags(tsFlags)
                .setTsExtractorTimestampSearchBytes(1500 * 188)
                .setConstantBitrateSeekingEnabled(true);
        hlsFactory = new HlsMediaSource.Factory(http)
                .setExtractorFactory(new DefaultHlsExtractorFactory(tsFlags, true))
                .setAllowChunklessPreparation(true);
        fileFactory = new ProgressiveMediaSource.Factory(http, extractors);
        DefaultRenderersFactory renderers = new DefaultRenderersFactory(a).setEnableDecoderFallback(true);
        player = new ExoPlayer.Builder(a, renderers)
                .setLoadControl(load)
                .build();
        view.setPlayer(player);
        player.addListener(new Player.Listener() {
            @Override public void onPlayerError(PlaybackException e) {
                final String url = currentUrl();
                if (e.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {   // fell behind the live stream: jump back to live
                    player.seekToDefaultPosition();
                    player.prepare();
                    return;
                }
                if (retries < 3 && e.errorCode >= 2000 && e.errorCode < 3000) {   // dropped connection: reconnect
                    retries++;
                    handler.postDelayed(() -> { if (player != null && url != null) prepare(url, 0); }, 1500);
                    return;
                }
                if (!triedAlt && url != null && (url.endsWith(".m3u8") || url.endsWith(".ts"))) {   // try the other stream type once
                    triedAlt = true;
                    prepare(url.endsWith(".m3u8") ? url.substring(0, url.length() - 5) + ".ts" : url.substring(0, url.length() - 3) + ".m3u8", 0);
                    return;
                }
                showBanner("This stream won't play right now.", 0);
                JSObject d = new JSObject();
                d.put("message", e.getErrorCodeName());
                notifyListeners("error", d);
            }
            @Override public void onPlaybackStateChanged(int s) {
                if (s == Player.STATE_READY) retries = 0;
                handler.removeCallbacks(stuck);
                if (s == Player.STATE_BUFFERING && live) handler.postDelayed(stuck, 20000);
                if (s == Player.STATE_ENDED && !live) {
                    sendProgress();
                    JSObject d = new JSObject();
                    d.put("index", index);
                    notifyListeners("ended", d);
                }
            }
        });

        ViewGroup content = a.findViewById(android.R.id.content);
        content.addView(box, new FrameLayout.LayoutParams(1, 1, Gravity.TOP | Gravity.START));
    }

    private void readRect(JSObject r) {
        rx = (float) r.optDouble("x", 0);
        ry = (float) r.optDouble("y", 0);
        rw = (float) r.optDouble("w", 0);
        rh = (float) r.optDouble("h", 0);
    }

    private void applyLayout() {
        if (box == null) return;
        FrameLayout.LayoutParams lp;
        if (full || inPip || rw <= 0 || rh <= 0) {
            lp = new FrameLayout.LayoutParams(-1, -1);
        } else {
            WebView wv = getBridge().getWebView();
            ViewGroup content = getActivity().findViewById(android.R.id.content);
            int[] w = new int[2], c = new int[2];
            wv.getLocationInWindow(w);
            content.getLocationInWindow(c);
            float d = getActivity().getResources().getDisplayMetrics().density;
            lp = new FrameLayout.LayoutParams(Math.round(rw * d), Math.round(rh * d), Gravity.TOP | Gravity.START);
            lp.leftMargin = w[0] - c[0] + Math.round(rx * d);
            lp.topMargin = w[1] - c[1] + Math.round(ry * d);
        }
        box.setLayoutParams(lp);
        box.bringToFront();
        view.setUseController(!inPip);
        if (inPip) banner.setVisibility(View.GONE);
    }

    private void setFull(boolean f) {
        full = f;
        Activity a = getActivity();
        Window win = a.getWindow();
        WindowInsetsControllerCompat ic = WindowCompat.getInsetsController(win, win.getDecorView());
        if (f) {
            ic.hide(WindowInsetsCompat.Type.systemBars());
            ic.setSystemBarsBehavior(WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            if (!isTv()) a.setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
            view.requestFocus();
        } else {
            ic.show(WindowInsetsCompat.Type.systemBars());
            if (!isTv()) a.setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
            getBridge().getWebView().requestFocus();
        }
        view.setFullscreenButtonState(f);
        applyLayout();
        JSObject d = new JSObject();
        d.put("full", f);
        notifyListeners("fullscreen", d);
    }

    private boolean isTv() {
        UiModeManager m = (UiModeManager) getContext().getSystemService(Context.UI_MODE_SERVICE);
        return m != null && m.getCurrentModeType() == Configuration.UI_MODE_TYPE_TELEVISION;
    }

    private String currentUrl() {
        if (player == null) return null;
        MediaItem m = player.getCurrentMediaItem();
        return m != null && m.localConfiguration != null ? m.localConfiguration.uri.toString() : null;
    }

    private void load(int i, long startMs) {
        JSONObject it = items.optJSONObject(i);
        if (it == null) return;
        triedAlt = false;
        retries = 0;
        prepare(it.optString("url"), startMs);
        String sub = it.optString("sub", "");
        showBanner(it.optString("title") + (sub.isEmpty() ? "" : "\n" + sub), 3500);
    }

    private void prepare(String url, long startMs) {
        MediaItem.Builder mb = new MediaItem.Builder().setUri(url);
        if (live) {
            // sit further back from the live edge and never speed up/slow down (that causes sound glitches)
            mb.setLiveConfiguration(new MediaItem.LiveConfiguration.Builder()
                    .setTargetOffsetMs(15000)
                    .setMinPlaybackSpeed(1f)
                    .setMaxPlaybackSpeed(1f)
                    .build());
        }
        MediaItem item = mb.build();
        MediaSource src = url.contains(".m3u8") ? hlsFactory.createMediaSource(item) : fileFactory.createMediaSource(item);
        player.setMediaSource(src, startMs > 0 ? startMs : C.TIME_UNSET);
        player.prepare();
        player.setPlayWhenReady(true);
    }

    private void zap(int d) {
        int n = items.length();
        if (n < 2) return;
        index = ((index + d) % n + n) % n;
        load(index, 0);
        JSObject o = new JSObject();
        o.put("index", index);
        notifyListeners("zap", o);
    }

    private void showBanner(String text, long ms) {
        if (banner == null) return;
        banner.setText(text);
        banner.setVisibility(inPip ? View.GONE : View.VISIBLE);
        handler.removeCallbacks(hideBanner);
        if (ms > 0) handler.postDelayed(hideBanner, ms);
    }

    private JSObject state() {
        JSObject r = new JSObject();
        if (player != null) {
            long dur = player.getDuration();
            r.put("position", Math.max(0, player.getCurrentPosition()));
            r.put("duration", dur == C.TIME_UNSET ? 0 : dur);
        }
        r.put("index", index);
        return r;
    }

    private void sendProgress() {
        if (player != null && !live) notifyListeners("progress", state());
    }

    private void release() {
        handler.removeCallbacksAndMessages(null);
        if (box == null) return;
        if (full) setFull(false);
        if (player != null) { player.release(); player = null; }
        ViewGroup parent = (ViewGroup) box.getParent();
        if (parent != null) parent.removeView(box);
        box = null;
        view = null;
        banner = null;
    }

    private int dp(int v) {
        return Math.round(v * getActivity().getResources().getDisplayMetrics().density);
    }
}
