package com.fabianlewis.islandview;

import android.app.Activity;
import android.app.ActivityManager;
import androidx.media3.common.audio.AudioProcessor;
import androidx.media3.exoplayer.audio.AudioCapabilities;
import androidx.media3.exoplayer.audio.AudioSink;
import androidx.media3.exoplayer.audio.DefaultAudioSink;
import android.view.Display;
import android.view.WindowManager;
import androidx.media3.exoplayer.analytics.AnalyticsListener;
import androidx.media3.exoplayer.video.VideoFrameMetadataListener;
import java.io.File;
import android.app.AlertDialog;
import android.media.audiofx.BassBoost;
import android.media.audiofx.Equalizer;
import android.media.audiofx.LoudnessEnhancer;
import android.media.audiofx.Virtualizer;
import android.widget.LinearLayout;
import android.app.PictureInPictureParams;
import android.app.UiModeManager;
import android.content.Context;
import android.content.Intent;
import android.Manifest;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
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
import androidx.media3.common.Format;
import androidx.media3.common.TrackSelectionOverride;
import androidx.media3.common.Tracks;
import androidx.media3.common.VideoSize;
import androidx.media3.ui.AspectRatioFrameLayout;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.datasource.DefaultDataSource;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector;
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
    static NativePlayerPlugin instance;
    private boolean background = true, serviceOn;
    // smooth picture on TVs: match the TV's refresh rate to the channel, and an optional info overlay
    private boolean matchRate = true, showStats = false, fpsPosted = false;
    private boolean playedOnce = false;   // this channel has played at least once
    private int reconnects = 0;
    // lip sync: manual sound offset, and decode surround here instead of passing it to a soundbar
    private final SyncOffsetProcessor syncProc = new SyncOffsetProcessor();
    private int audioSync = 0;
    private boolean passthrough = false;
    private volatile long fpsLastUs = -1;
    private volatile int fpsCount = 0;
    private final long[] fpsDeltas = new long[60];
    private float measuredFps = 0;
    private int dropped = 0;
    private String decoderName = "";
    private TextView stats;
    private final Runnable statsTick = new Runnable() {
        @Override public void run() { updateStats(); if (showStats) handler.postDelayed(this, 1000); }
    };
    private long pipExitAt = 0;
    private String nowTitle = "IslandView";

    @Override
    public void load() { instance = this; }

    private FrameLayout box;
    private PlayerView view;
    private ExoPlayer player;
    private TextView banner;
    private JSONArray items = new JSONArray();
    private int index, retries;
    private boolean live, full, inPip, triedAlt, side;
    private HlsMediaSource.Factory hlsFactory;
    private String aspect = "fit", sound = "normal";
    private LinearLayout bar;
    private Equalizer eq;
    private BassBoost bass;
    private Virtualizer virt;
    private LoudnessEnhancer loud;
    private int fxSession = 0;
    private static final String[][] ASPECTS = {{"fit", "Fit"}, {"fill", "Fill / Zoom"}, {"stretch", "Stretch"}, {"169", "16:9"}, {"43", "4:3"}};
    // name, label, low/mid/high (millibels), bass, virtualizer, loudness (millibels)
    private static final Object[][] SOUNDS = {
            {"normal", "Normal", 0, 0, 0, 0, 0, 0},
            {"bass", "Bass boost", 700, 0, 100, 800, 0, 0},
            {"cinema", "Cinema", 500, -100, 400, 400, 800, 400},
            {"surround", "Surround (virtual)", 200, 0, 200, 0, 1000, 0},
            {"voice", "Voice", -300, 500, 100, 0, 0, 300},
            {"music", "Music", 400, -100, 300, 300, 300, 0},
            {"night", "Night", -200, 200, 0, 0, 0, 800}};
    private ProgressiveMediaSource.Factory fileFactory;
    private HlsMediaSource.Factory localFactory;   // plays the rewind buffer kept on the phone
    private TimeshiftRecorder rec;
    private int rewindMin = 0;
    private boolean shifting = false;   // current channel plays from the rewind buffer
    private String liveSrc;             // provider address of the current channel
    private final java.util.HashSet<String> noRewind = new java.util.HashSet<>();   // channels the buffer couldn't record
    // live stream stuck buffering for 20s: reconnect
    private final Runnable stuck = () -> { String u = currentUrl(); if (player != null && live && u != null && !shifting) { showBanner("Reconnecting…", 2500); prepare(u, 0); } };
    private float rx, ry, rw, rh; // half-screen area, in web (CSS) pixels
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable hideBanner = () -> { if (banner != null) banner.setVisibility(View.GONE); };
    private final Runnable tick = new Runnable() {
        @Override public void run() { sendProgress(); checkJerky(); handler.postDelayed(this, 5000); }
    };

    // ---------------- calls from the web app ----------------

    /** Change channel in the open player without rebuilding it (keeps the picture area steady). */
    @PluginMethod
    public void playIndex(PluginCall call) {
        final int i = call.getInt("index", -1);
        getActivity().runOnUiThread(() -> {
            if (box == null || items == null || !live || shifting || i < 0 || i >= items.length()) { call.reject("not open"); return; }
            index = i;
            sysRetries = 0;
            load(i, 0);
            call.resolve();
        });
    }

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
        final String ar = call.getString("aspect", aspect);
        final boolean wantSide = call.getBoolean("side", false);
        final boolean bg = call.getBoolean("background", true);
        final String snd = call.getString("sound", sound);
        final int rw = call.getInt("rewind", 0);
        final boolean mr = call.getBoolean("matchRate", true);
        final boolean st2 = call.getBoolean("stats", false);
        final int sync = call.getInt("audioSync", 0);
        final boolean pt = call.getBoolean("passthrough", false);
        getActivity().runOnUiThread(() -> {
            try {
                ensureView();
                items = new JSONArray(itemsJson);
                index = idx;
                live = isLive;
                hostRect = null;
                readRect(rect);
                aspect = ar;
                sound = snd;
                background = bg;
                rewindMin = rw;
                matchRate = mr;
                setStats(st2);
                audioSync = sync;
                syncProc.setOffsetMs(sync);
                askNotificationPermission();
                applyAspect();
                applySound();
                load(index, start);
                if (wantSide && side) applyLayout(); else { side = false; setFull(wantFull); }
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

    /** Channel list beside the picture: stay sideways and full-screen, video sits in the area the page gives it. */
    @PluginMethod
    public void setSide(PluginCall call) {
        final boolean on = call.getBoolean("on", true);
        getActivity().runOnUiThread(() -> {
            if (box == null) { call.resolve(); return; }
            side = on;
            if (on) {
                full = false;
                getBridge().getWebView().setVisibility(View.VISIBLE);
                view.setFullscreenButtonState(false);
                updateBar(false);
                getBridge().getWebView().requestFocus();
                applyLayout();
                JSObject d = new JSObject(); d.put("full", false); notifyListeners("fullscreen", d);
            }
            call.resolve();
        });
    }

    @PluginMethod
    public void setAspect(PluginCall call) {
        final String m = call.getString("mode", "fit");
        getActivity().runOnUiThread(() -> { aspect = m; applyAspect(); call.resolve(); });
    }

    @PluginMethod
    public void setSound(PluginCall call) {
        final String m = call.getString("preset", "normal");
        getActivity().runOnUiThread(() -> { sound = m; applySound(); call.resolve(); });
    }

    @PluginMethod
    public void getQualities(PluginCall call) {
        getActivity().runOnUiThread(() -> {
            JSObject r = new JSObject();
            JSArray arr = new JSArray();
            int cur = 0;
            if (player != null) {
                Format vf = player.getVideoFormat();
                if (vf != null) cur = vf.height;
                java.util.HashSet<Integer> seen = new java.util.HashSet<>();
                java.util.List<Tracks.Group> groups = player.getCurrentTracks().getGroups();
                for (int g = 0; g < groups.size(); g++) {
                    Tracks.Group grp = groups.get(g);
                    if (grp.getType() != C.TRACK_TYPE_VIDEO) continue;
                    for (int i = 0; i < grp.length; i++) {
                        Format f = grp.getTrackFormat(i);
                        if (!grp.isTrackSupported(i) || f.height <= 0 || !seen.add(f.height)) continue;
                        JSObject o = new JSObject();
                        o.put("id", g + ":" + i);
                        o.put("height", f.height);
                        o.put("label", f.height + "p");
                        if (f.bitrate > 0) o.put("note", Math.round(f.bitrate / 1e5) / 10.0 + " Mbps");
                        o.put("on", grp.isTrackSelected(i) && grp.isSelected() && hasVideoOverride());
                        arr.put(o);
                    }
                }
            }
            r.put("options", arr);
            r.put("current", cur);
            call.resolve(r);
        });
    }

    @PluginMethod
    public void setQuality(PluginCall call) {
        final String id = call.getString("id", "-1");
        getActivity().runOnUiThread(() -> { pickQuality(id); call.resolve(); });
    }

    @PluginMethod
    public void popOut(PluginCall call) {
        getActivity().runOnUiThread(() -> {
            if (enterPip(true)) call.resolve(); else call.reject("Picture-in-picture not available");
        });
    }

    @PluginMethod
    public void close(PluginCall call) {
        getActivity().runOnUiThread(() -> { JSObject r = state(); release(); call.resolve(r); });
    }


    // ---------------- native TV screens (TvUiPlugin) ----------------
    /** A native screen that shows the picture in its own preview area and wants the player's events. */
    public interface Host {
        boolean active();
        void onZap(int index);
        void onFullscreen(boolean full);
        void onChannelsKey();
        void onClosed();
        void onProgress(long posMs, long durMs);
        void onEnded(int index);
    }
    Host host;
    private android.graphics.Rect hostRect;

    public void hostOpen(JSONArray its, int idx, android.graphics.Rect r) {
        ensureView();
        items = its;
        index = idx;
        live = true;
        hostRect = r;
        rx = 1; ry = 1; rw = 1; rh = 1;
        askNotificationPermission();
        applyAspect();
        applySound();
        load(index, 0);
        side = false;
        setFull(false);
        handler.removeCallbacks(tick);
        handler.postDelayed(tick, 5000);
    }

    /** Films and episodes from the native screens: full screen straight away. */
    public void hostOpenVod(JSONArray its, int idx, long startMs) {
        ensureView();
        items = its;
        index = idx;
        live = false;
        hostRect = new android.graphics.Rect(0, 0, 1, 1);
        rx = 1; ry = 1; rw = 1; rh = 1;
        askNotificationPermission();
        applyAspect();
        applySound();
        load(index, startMs);
        side = false;
        setFull(true);
        handler.removeCallbacks(tick);
        handler.postDelayed(tick, 5000);
    }

    public boolean hostIsLive() { return live; }

    public void hostPlay(int i) {
        if (box == null || items == null || i < 0 || i >= items.length()) return;
        if (shifting) goLive();
        index = i;
        sysRetries = 0;
        load(i, 0);
    }

    public boolean hostIsOpen() { return box != null && hostRect != null; }
    public int hostIndex() { return index; }
    public boolean hostIsFull() { return full; }
    public void hostSetFull(boolean f) { if (box != null) setFull(f); }
    public void hostSetRect(android.graphics.Rect r) { hostRect = r; applyLayout(); }
    public void hostOptions() { if (box != null) showOptions(); }
    public void hostClose() {
        if (box == null) return;
        JSObject r = state();
        release();
        notifyListeners("closed", r);
    }
    public void hostApplyPrefs(org.json.JSONObject p) {
        if (p == null) return;
        aspect = p.optString("aspect", aspect);
        sound = p.optString("sound", sound);
        background = p.optBoolean("bgPlay", background);
        rewindMin = p.optInt("rewind", rewindMin);
        matchRate = p.optBoolean("matchRate", matchRate);
        audioSync = p.optInt("audioSync", audioSync);
        syncProc.setOffsetMs(audioSync);
        if (p.has("stats")) showStats = p.optBoolean("stats", showStats);
    }
    private boolean hostShowing() { return host != null && host.active() && hostRect != null; }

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
        if (sysUrl != null && !inPip) {   // TV's built-in player: the buttons come up on OK and go away by themselves
            boolean barUp = bar != null && bar.getVisibility() == View.VISIBLE;
            if (k == KeyEvent.KEYCODE_BACK || k == KeyEvent.KEYCODE_ESCAPE) {
                if (down) { if (barUp) hideSysBar(); else setFull(false); }
                return true;
            }
            if (!down) return barUp && bar.dispatchKeyEvent(e);
            if (k == KeyEvent.KEYCODE_MENU) { showOptions(); return true; }
            if (barUp) { showSysBar(); return false; }   // moving between / pressing the buttons
            if (live && full) {
                if (k == KeyEvent.KEYCODE_DPAD_LEFT) { channelsKey(); return true; }
                if (k == KeyEvent.KEYCODE_DPAD_RIGHT) { showOptions(); return true; }
                if (k == KeyEvent.KEYCODE_DPAD_UP || k == KeyEvent.KEYCODE_CHANNEL_UP) { zap(-1); return true; }
                if (k == KeyEvent.KEYCODE_DPAD_DOWN || k == KeyEvent.KEYCODE_CHANNEL_DOWN) { zap(1); return true; }
            }
            if (k == KeyEvent.KEYCODE_DPAD_CENTER || k == KeyEvent.KEYCODE_ENTER) { if (full) showSysBar(); return true; }
            return true;
        }
        if (!down) return view.dispatchKeyEvent(e);
        if (k == KeyEvent.KEYCODE_MENU) { showOptions(); return true; }
        if (live && !view.isControllerFullyVisible()) {
            if (k == KeyEvent.KEYCODE_DPAD_LEFT && full) { channelsKey(); return true; }
            if (k == KeyEvent.KEYCODE_DPAD_RIGHT && full) { showOptions(); return true; }
            if (k == KeyEvent.KEYCODE_DPAD_UP || k == KeyEvent.KEYCODE_CHANNEL_UP) { zap(-1); return true; }
            if (k == KeyEvent.KEYCODE_DPAD_DOWN || k == KeyEvent.KEYCODE_CHANNEL_DOWN) { zap(1); return true; }
        }
        if (!view.isControllerFullyVisible() && (k == KeyEvent.KEYCODE_DPAD_CENTER || k == KeyEvent.KEYCODE_ENTER)) {
            if (isTv() && live && !shifting) { if (full) showOptions(); return true; }
            view.showController();
            return true;
        }
        return view.dispatchKeyEvent(e);
    }

    /** Home button while watching: keep playing in a small floating window. */
    public void enterPipIfPlaying() {
        if (Build.VERSION.SDK_INT >= 31) return;   // Android 12+ pops out by itself (auto-enter)
        enterPip(false);
    }

    private boolean enterPip(boolean force) {
        Activity a = getActivity();
        if (player == null || (!force && !playingNow()) || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false;
        if (!a.getPackageManager().hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) return false;
        try {
            inPip = true;
            applyLayout();
            return a.enterPictureInPictureMode(pipParams(true));
        } catch (Exception ex) {
            inPip = false;
            applyLayout();
            return false;
        }
    }

    private PictureInPictureParams pipParams(boolean autoEnter) {
        PictureInPictureParams.Builder b = new PictureInPictureParams.Builder().setAspectRatio(new Rational(16, 9));
        if (Build.VERSION.SDK_INT >= 31) b.setAutoEnterEnabled(autoEnter).setSeamlessResizeEnabled(true);
        return b.build();
    }

    private void updateAutoPip() {
        if (Build.VERSION.SDK_INT < 31) return;
        try { getActivity().setPictureInPictureParams(pipParams(playingNow())); } catch (Exception ignored) { }
    }

    public void onPipChanged(boolean pip) {
        if (inPip && !pip) pipExitAt = System.currentTimeMillis();
        inPip = pip;
        if (box != null) applyLayout();
    }

    @Override
    protected void handleOnPause() {
        super.handleOnPause();
        boolean pip = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && getActivity().isInPictureInPictureMode();
        if (player != null && !pip && !inPip && !background) player.pause();
        if (mp != null && !pip && !inPip && !background) { try { mp.pause(); } catch (Exception ignored) { } }
    }

    @Override
    protected void handleOnStop() {
        super.handleOnStop();
        if (player == null) return;
        if (System.currentTimeMillis() - pipExitAt < 2000) {   // the floating window was closed: stop watching
            stopFromNotification();
            return;
        }
        if (!background) {   // otherwise keep playing with the screen off
            player.pause();
            if (sysUrl != null) releaseMp();   // live TV: reconnect fresh when you come back
        }
    }

    @Override
    protected void handleOnResume() {
        super.handleOnResume();
        if (sysUrl != null && sysView != null) {
            if (mp == null) startSystem();
            else { try { if (!mp.isPlaying()) mp.start(); } catch (Exception ignored) { } }
        }
    }

    @Override
    protected void handleOnDestroy() {
        release();
        super.handleOnDestroy();
    }

    // ---------------- internals ----------------

    // ---------------- network drops ----------------
    // When the device itself loses its connection, live TV waits for it instead of using up its retries,
    // then restarts the channel by itself with the same player.
    private android.net.ConnectivityManager.NetworkCallback netCb;
    private boolean netLost = false;
    private long netBackAt = 0;
    private android.net.wifi.WifiManager.WifiLock wifiLock;

    private boolean offline() {
        try {
            android.net.ConnectivityManager cm = (android.net.ConnectivityManager) getContext().getSystemService(android.content.Context.CONNECTIVITY_SERVICE);
            return netLost || (cm != null && cm.getActiveNetwork() == null);
        } catch (Exception e) { return netLost; }
    }

    // the provider can take a while to free the connection that was cut off: be patient just after a drop
    private boolean justDropped() { return netBackAt > 0 && System.currentTimeMillis() - netBackAt < 90000; }

    private void waitForNetwork() {
        netLost = true;
        showBanner("Internet connection lost. Waiting for it to come back…", 0);
    }

    private final Runnable netRestart = () -> {
        if (box == null || !live || shifting || netLost) return;
        if (!background && !((androidx.lifecycle.LifecycleOwner) getActivity()).getLifecycle().getCurrentState().isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) return;
        showBanner("Connection is back. Restarting the channel…", 3000);
        restartCurrent();
    };

    private void watchNetwork() {
        if (netCb != null) return;
        netLost = false;
        netBackAt = 0;
        try {
            android.net.ConnectivityManager cm = (android.net.ConnectivityManager) getContext().getSystemService(android.content.Context.CONNECTIVITY_SERVICE);
            android.net.ConnectivityManager.NetworkCallback cb = new android.net.ConnectivityManager.NetworkCallback() {
                @Override public void onLost(android.net.Network n) {
                    handler.post(() -> {
                        if (box == null || netCb != this) return;
                        netLost = true;
                        handler.removeCallbacks(netRestart);
                        if (live) waitForNetwork();
                    });
                }
                @Override public void onAvailable(android.net.Network n) {
                    handler.post(() -> {
                        if (box == null || netCb != this || !netLost) return;
                        netLost = false;
                        netBackAt = System.currentTimeMillis();
                        sysFailed.clear();   // those failures were the network, not the channels
                        sysTsOnly.clear();
                        handler.removeCallbacks(netRestart);
                        handler.postDelayed(netRestart, 4000);
                    });
                }
            };
            cm.registerDefaultNetworkCallback(cb);
            netCb = cb;
        } catch (Exception ignored) { }
        try {   // keep Wi-Fi from dozing while the TV's built-in player is in use (the IslandView player does this itself)
            android.net.wifi.WifiManager wm = (android.net.wifi.WifiManager) getContext().getApplicationContext().getSystemService(android.content.Context.WIFI_SERVICE);
            wifiLock = wm.createWifiLock(android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF, "IslandView:live");
            wifiLock.setReferenceCounted(false);
        } catch (Exception ignored) { }
    }

    private void holdWifi(boolean on) {
        try { if (wifiLock != null) { if (on) wifiLock.acquire(); else if (wifiLock.isHeld()) wifiLock.release(); } } catch (Exception ignored) { }
    }

    private void unwatchNetwork() {
        holdWifi(false);
        wifiLock = null;
        if (netCb == null) return;
        try { ((android.net.ConnectivityManager) getContext().getSystemService(android.content.Context.CONNECTIVITY_SERVICE)).unregisterNetworkCallback(netCb); } catch (Exception ignored) { }
        netCb = null;
    }

    private void ensureView() {
        if (box != null) return;
        watchNetwork();
        passthroughFromCall();
        Activity a = getActivity();
        box = new FrameLayout(a);
        box.setBackgroundColor(Color.BLACK);
        view = new PlayerView(a);
        view.setKeepContentOnPlayerReset(true);
        view.setShowNextButton(false);
        view.setShowPreviousButton(false);
        view.setFullscreenButtonClickListener(isFull -> setFull(isFull));
        box.addView(view, new FrameLayout.LayoutParams(-1, -1));

        // extra buttons along the top in full screen: Channels, Aspect, Quality, Sound, Pop out
        bar = new LinearLayout(a);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setVisibility(View.GONE);
        addBarButton("☰ Channels", v -> channelsKey());
        addBarButton("▣ Aspect", v -> aspectDialog());
        addBarButton("HD Quality", v -> qualityDialog());
        addBarButton("♫ Sound", v -> soundDialog());
        addBarButton("⧉ Pop out", v -> enterPip(true));
        addBarButton("● Live", v -> goLive());
        FrameLayout.LayoutParams barLp = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.END);
        barLp.setMargins(dp(8), dp(8), dp(8), dp(8));
        box.addView(bar, barLp);
        stats = new TextView(a);
        stats.setTextColor(Color.WHITE);
        stats.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        stats.setBackgroundColor(0xCC000000);
        stats.setPadding(dp(10), dp(6), dp(10), dp(6));
        stats.setVisibility(View.GONE);
        FrameLayout.LayoutParams slp = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.START);
        slp.setMargins(dp(12), dp(12), dp(12), dp(90));
        box.addView(stats, slp);
        view.setControllerVisibilityListener((PlayerView.ControllerVisibilityListener) vis -> updateBar(vis == View.VISIBLE));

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
        ActivityManager am = (ActivityManager) a.getSystemService(Context.ACTIVITY_SERVICE);
        ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
        if (am != null) am.getMemoryInfo(mi);
        boolean light = (am != null && am.isLowRamDevice()) || (mi.totalMem > 0 && mi.totalMem < 2_600_000_000L);
        DefaultLoadControl load = new DefaultLoadControl.Builder()   // TV sticks have little memory: smaller buffer there
                .setBufferDurationsMs(light ? 20000 : 30000, light ? 40000 : 90000, 5000, 10000)
                .setTargetBufferBytes((light ? 32 : 96) * 1024 * 1024)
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
        localFactory = new HlsMediaSource.Factory(new DefaultDataSource.Factory(a, http))
                .setExtractorFactory(new DefaultHlsExtractorFactory(tsFlags, true))
                .setAllowChunklessPreparation(true);
        final boolean pt = passthrough;
        DefaultRenderersFactory renderers = new DefaultRenderersFactory(a) {
            @Override
            protected AudioSink buildAudioSink(Context c, boolean floatOut, boolean playbackParams) {
                DefaultAudioSink.Builder b = pt ? new DefaultAudioSink.Builder(c) : new DefaultAudioSink.Builder()
                        .setAudioCapabilities(AudioCapabilities.DEFAULT_AUDIO_CAPABILITIES);   // decode surround here: steadier lip sync
                return b.setAudioProcessors(new AudioProcessor[]{syncProc})
                        .setEnableFloatOutput(false)
                        .setEnableAudioTrackPlaybackParams(playbackParams)
                        .build();
            }
            @Override
            protected void buildVideoRenderers(Context c, int mode, androidx.media3.exoplayer.mediacodec.MediaCodecSelector sel, boolean fallback,
                    android.os.Handler h, androidx.media3.exoplayer.video.VideoRendererEventListener l, long joinMs, java.util.ArrayList<androidx.media3.exoplayer.Renderer> out) {
                super.buildVideoRenderers(c, mode, sel, fallback, h, l, joinMs, out);
                for (int i = 0; i < out.size(); i++) if (out.get(i) instanceof androidx.media3.exoplayer.video.MediaCodecVideoRenderer) {
                    out.set(i, new SteadyVideoRenderer(new androidx.media3.exoplayer.video.MediaCodecVideoRenderer.Builder(c)
                            .setCodecAdapterFactory(getCodecAdapterFactory()).setMediaCodecSelector(sel).setAllowedJoiningTimeMs(joinMs)
                            .setEnableDecoderFallback(fallback).setEventHandler(h).setEventListener(l).setMaxDroppedFramesToNotify(50)));
                    break;
                }
            }
        }.setEnableDecoderFallback(true);
        player = new ExoPlayer.Builder(a, renderers)
                .setLoadControl(load)
                .setSeekBackIncrementMs(10000)
                .setSeekForwardIncrementMs(10000)
                .build();
        player.setTrackSelectionParameters(player.getTrackSelectionParameters().buildUpon().setMinVideoSize(0, 700).build());
        applyTunnel();
        player.setWakeMode(C.WAKE_MODE_NETWORK);   // keep the connection alive when the screen is off
        player.setVideoFrameMetadataListener(frameWatcher);
        player.addAnalyticsListener(new AnalyticsListener() {
            @Override public void onDroppedVideoFrames(EventTime t, int n, long ms) { dropped += n; }
            @Override public void onVideoDecoderInitialized(EventTime t, String name, long a1, long a2) { decoderName = name; }
            @Override public void onTracksChanged(EventTime t, androidx.media3.common.Tracks tr) {
                try {
                    androidx.media3.exoplayer.trackselection.MappingTrackSelector.MappedTrackInfo mi = ((DefaultTrackSelector) player.getTrackSelector()).getCurrentMappedTrackInfo();
                    boolean any = false;
                    if (mi != null) for (int r = 0; r < mi.getRendererCount(); r++) if (mi.getRendererType(r) == C.TRACK_TYPE_VIDEO) {
                        androidx.media3.exoplayer.source.TrackGroupArray g = mi.getTrackGroups(r);
                        for (int i = 0; i < g.length && !any; i++) for (int k = 0; k < g.get(i).length; k++)
                            if (androidx.media3.exoplayer.RendererCapabilities.getTunnelingSupport(mi.getCapabilities(r, i, k)) == androidx.media3.exoplayer.RendererCapabilities.TUNNELING_SUPPORTED) { any = true; break; }
                    }
                    tunnelSupported = any;
                } catch (Exception ignored) { }
            }
        });
        view.setPlayer(player);
        player.addListener(new Player.Listener() {
            @Override public void onPlayerError(PlaybackException e) {
                final String url = currentUrl();
                if (e.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
                    if (shifting) {   // paused past the start of the rewind buffer: carry on from the oldest part kept
                        player.seekTo(0);
                        showBanner("Rewind keeps the last " + rewindMin + " minutes", 3000);
                    } else player.seekToDefaultPosition();   // fell behind the live stream: jump back to live
                    player.prepare();
                    return;
                }
                if (shifting) {   // the buffer is local; reload it, the recorder handles the provider connection
                    if (retries < 5) { retries++; handler.postDelayed(() -> { if (player != null && shifting) { player.prepare(); player.setPlayWhenReady(true); } }, 1500); return; }
                    String src = liveSrc;
                    stopRec();
                    if (src != null) { noRewind.add(src); prepareDirect(src, 0); }
                    return;
                }
                boolean network = e.errorCode >= 2000 && e.errorCode < 3000;
                // live TV: a channel that was playing keeps reconnecting (like other IPTV apps), with short pauses
                // so the provider has time to free the old connection
                if (live && offline()) { player.stop(); waitForNetwork(); return; }
                if (url != null && ((live && (playedOnce || justDropped()) && retries < 30) || (network && retries < 3))) {
                    retries++;
                    reconnects++;
                    if (retries >= 2) showBanner("Reconnecting…", 2500);
                    player.stop();
                    handler.postDelayed(() -> { if (player != null && url.equals(currentUrl())) prepareDirect(url, 0); }, Math.min(5000, 1000L * retries));
                    return;
                }
                if (!triedAlt && url != null && (url.endsWith(".m3u8") || url.endsWith(".ts"))) {   // try the other stream type once
                    triedAlt = true;
                    prepare(url.endsWith(".m3u8") ? url.substring(0, url.length() - 5) + ".ts" : url.substring(0, url.length() - 3) + ".m3u8", 0);
                    return;
                }
                JSONObject cur = items != null ? items.optJSONObject(index) : null;
                if (cur != null) { sysFailed.remove(cur.optString("url")); sysTsOnly.remove(cur.optString("url")); }   // neither player could open it: start fresh next time
                showBanner("This stream won't play right now.", 0);
                JSObject d = new JSObject();
                d.put("message", e.getErrorCodeName());
                notifyListeners("error", d);
            }
            @Override public void onVideoSizeChanged(VideoSize vs) { handler.post(() -> applyAspect()); }
            @Override public void onAudioSessionIdChanged(int id) { applySound(); }
            @Override public void onIsPlayingChanged(boolean playing) {
                updateAutoPip();
                if (box != null) box.setKeepScreenOn(playing);   // screen stays on while watching
                if (playing) startService();
            }
            @Override public void onPlaybackStateChanged(int s) {
                if (s == Player.STATE_READY) { retries = 0; playedOnce = true; }
                if (s == Player.STATE_ENDED && live && !shifting) {   // provider closed the live connection: carry straight on
                    String u = currentUrl();
                    if (u != null) { reconnects++; prepareDirect(u, 0); }
                    return;
                }
                handler.removeCallbacks(stuck);
                if (s == Player.STATE_BUFFERING && live) handler.postDelayed(stuck, 20000);
                if (s == Player.STATE_ENDED && !live) {
                    sendProgress();
                    JSObject d = new JSObject();
                    d.put("index", index);
                    if (hostShowing()) host.onEnded(index); else notifyListeners("ended", d);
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
        } else if (hostRect != null) {
            ViewGroup content = getActivity().findViewById(android.R.id.content);
            int[] c = new int[2];
            content.getLocationOnScreen(c);
            lp = new FrameLayout.LayoutParams(hostRect.width(), hostRect.height(), Gravity.TOP | Gravity.START);
            lp.leftMargin = hostRect.left - c[0];
            lp.topMargin = hostRect.top - c[1];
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
        refitPicture();
        applyControllerUse();
        if (inPip) banner.setVisibility(View.GONE);
    }

    /** After the picture area changes size (full screen, preview, pop-out), fit the picture to it straight away. */
    private void refitPicture() {
        if (box == null) return;
        box.post(this::applyAspect);
        handler.postDelayed(this::applyAspect, 200);
        handler.postDelayed(this::applyAspect, 600);
    }

    private void setFull(boolean f) {
        full = f;
        side = false;
        Activity a = getActivity();
        Window win = a.getWindow();
        WindowInsetsControllerCompat ic = WindowCompat.getInsetsController(win, win.getDecorView());
        if (f) {
            ic.hide(WindowInsetsCompat.Type.systemBars());
            ic.setSystemBarsBehavior(WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            if (!isTv()) a.setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
            getBridge().getWebView().setVisibility(View.INVISIBLE);   // nothing drawn behind the picture = smoother on TV boxes
            view.requestFocus();
        } else {
            ic.show(WindowInsetsCompat.Type.systemBars());
            if (!isTv()) a.setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
            if (!hostShowing()) {
                getBridge().getWebView().setVisibility(View.VISIBLE);
                getBridge().getWebView().requestFocus();
            }
        }
        if (hostShowing()) host.onFullscreen(f);
        view.setFullscreenButtonState(f);
        updateBar(view.isControllerFullyVisible());
        applyLayout();
        JSObject d = new JSObject();
        d.put("full", f);
        notifyListeners("fullscreen", d);
    }

    private boolean isTv() { return TvUiPlugin.isTvDevice(getContext()); }

    private String currentUrl() {
        if (player == null) return null;
        MediaItem m = player.getCurrentMediaItem();
        return m != null && m.localConfiguration != null ? m.localConfiguration.uri.toString() : null;
    }

    private void load(int i, long startMs) {
        JSONObject it = items.optJSONObject(i);
        if (it == null) return;
        if (player != null) player.setTrackSelectionParameters(player.getTrackSelectionParameters().buildUpon().clearOverridesOfType(C.TRACK_TYPE_VIDEO).build());
        triedAlt = false;
        retries = 0;
        sysRetries = 0;
        fpsCount = 0; fpsLastUs = -1; fpsPosted = false; measuredFps = 0; dropped = 0; jerkySince = 0; SteadyVideoRenderer.lateShown = 0; SteadyVideoRenderer.lateSumUs = 0; playedOnce = false; reconnects = 0;
        prepare(it.optString("url"), startMs);
        applyControllerUse();
        String sub = it.optString("sub", "");
        nowTitle = it.optString("title", "IslandView");
        if (serviceOn) startService();
        showBanner(it.optString("title") + (sub.isEmpty() ? "" : "\n" + sub), 3500);
    }

    private void prepare(String url, long startMs) {
        stopRec();
        stopSystem();
        if (live && rewindMin > 0 && !noRewind.contains(url) && url.contains("/live/") && (url.endsWith(".ts") || url.endsWith(".m3u8"))) {
            startRec(url);
            return;
        }
        prepareDirect(url, startMs);
    }

    /** Live channel with rewind: record it on the phone and play the recording just behind live. */
    private void startRec(String url) {
        liveSrc = url;
        String ts = url.endsWith(".m3u8") ? url.substring(0, url.length() - 5) + ".ts" : url;
        File dir = new File(getContext().getCacheDir(), "rewind");
        final TimeshiftRecorder[] me = new TimeshiftRecorder[1];
        me[0] = new TimeshiftRecorder(ts, dir, rewindMin, "IslandView/1.0 (Linux; Android)", new TimeshiftRecorder.Listener() {
            @Override public void onReady(String uri) {
                handler.post(() -> {
                    if (player == null || rec != me[0]) return;
                    shifting = true; applyControllerUse();
                    setSeekButtons();
                    handler.removeCallbacks(recTimeout);
                    MediaItem item = new MediaItem.Builder().setUri(uri)
                            .setLiveConfiguration(new MediaItem.LiveConfiguration.Builder()
                                    .setTargetOffsetMs(6000).setMinPlaybackSpeed(1f).setMaxPlaybackSpeed(1f).build())
                            .build();
                    player.setMediaSource(localFactory.createMediaSource(item));
                    player.prepare();
                    player.setPlayWhenReady(true);
                });
            }
            @Override public void onFailed(String why) {
                handler.post(() -> {
                    if (player == null || rec != me[0]) return;
                    fallBack();
                });
            }
        });
        rec = me[0];
        shifting = false; applyControllerUse();
        setSeekButtons();
        rec.start();
        handler.removeCallbacks(recTimeout);
        handler.postDelayed(recTimeout, 15000);
    }

    /** The buffer didn't get going for this channel: play it straight from the provider like before. */
    private final Runnable recTimeout = () -> { if (rec != null && !shifting) fallBack(); };

    private void fallBack() {
        String src = liveSrc;
        stopRec();
        if (src == null || player == null) return;
        noRewind.add(src);
        showBanner("Rewind isn't available on this channel", 3000);
        prepareDirect(src, 0);
    }

    private void stopRec() {
        handler.removeCallbacks(recTimeout);
        if (rec != null) { rec.stop(); rec = null; }
        shifting = false; applyControllerUse();
        setSeekButtons();
    }

    private void setSeekButtons() {
        if (view == null) return;
        boolean seek = !live || shifting;
        view.setShowFastForwardButton(seek);
        view.setShowRewindButton(seek);
        if (bar != null && bar.getChildCount() > 5) bar.getChildAt(5).setVisibility(shifting && full ? View.VISIBLE : View.GONE);
    }

    private void goLive() {
        if (player == null || !shifting) return;
        player.seekToDefaultPosition();
        player.setPlayWhenReady(true);
        showBanner("● Live", 1500);
    }

    private void prepareDirect(String url, long startMs) {
        if (live && useSystem() && !sysFailed.contains(url) && !url.startsWith("file:")) { playSystem(url); return; }
        stopSystem();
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
        if (hostShowing()) host.onZap(index); else notifyListeners("zap", o);
    }

    private void channelsKey() {
        if (hostShowing()) host.onChannelsKey(); else notifyListeners("channels", new JSObject());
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
        if (player == null || live) return;
        if (hostShowing()) { long d = player.getDuration(); if (d > 0) host.onProgress(player.getCurrentPosition(), d); }
        else notifyListeners("progress", state());
    }

    private void startService() {
        if (!background) return;
        try {
            Intent i = new Intent(getContext(), PlaybackService.class).putExtra("title", nowTitle);
            ContextCompat.startForegroundService(getContext(), i);
            serviceOn = true;
        } catch (Exception ignored) { }   // e.g. not allowed right now; playback still works in the app
    }

    private void stopService() {
        if (!serviceOn) return;
        serviceOn = false;
        try { getContext().stopService(new Intent(getContext(), PlaybackService.class)); } catch (Exception ignored) { }
    }

    private void askNotificationPermission() {
        if (Build.VERSION.SDK_INT < 33 || !background) return;
        if (ContextCompat.checkSelfPermission(getContext(), Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return;
        if (getContext().getSharedPreferences("iv", 0).getBoolean("askedNotif", false)) return;
        getContext().getSharedPreferences("iv", 0).edit().putBoolean("askedNotif", true).apply();
        ActivityCompat.requestPermissions(getActivity(), new String[]{Manifest.permission.POST_NOTIFICATIONS}, 4711);
    }

    /** Stop button in the notification, or the floating window was closed. */
    void stopFromNotification() {
        getActivity().runOnUiThread(() -> {
            if (box == null) { stopService(); return; }
            JSObject r = state();
            release();
            notifyListeners("closed", r);
        });
    }

    private void release() {
        handler.removeCallbacksAndMessages(null);
        stopService();
        stopRec();
        unwatchNetwork();
        if (box == null) return;
        if (full || side) setFull(false);
        if (!hostShowing()) getBridge().getWebView().setVisibility(View.VISIBLE);
        boolean wasHost = hostShowing();
        hostRect = null;
        resetDisplayMode();
        stopSystem();
        sysView = null;
        releaseFx();
        if (player != null) { player.release(); player = null; }
        updateAutoPip();
        ViewGroup parent = (ViewGroup) box.getParent();
        if (parent != null) parent.removeView(box);
        box = null;
        view = null;
        banner = null;
        bar = null;
        stats = null;
        if (wasHost) host.onClosed();
    }


    // ---------------- TV's built-in player (live TV) ----------------
    // Some TV chips (e.g. HiSilicon) play live IPTV badly through the app's own player but smoothly
    // through the TV maker's built-in player, which is what the TV's own apps use. When chosen,
    // live channels play through it; movies, series and rewind keep the IslandView player.
    private android.media.MediaPlayer mp;
    private android.view.SurfaceView sysView;
    private String sysUrl;
    private boolean pendingSys = false;
    private int sysW = 0, sysH = 0, sysRetries = 0;
    private final java.util.HashSet<String> sysFailed = new java.util.HashSet<>();

    // On a TV, if the IslandView player keeps dropping frames on live TV (the TV's chip doesn't suit it),
    // switch to the TV's built-in player once, unless a player was picked by hand.
    private long jerkySince = 0;
    private void checkJerky() {
        if (player == null || !live || shifting || sysUrl != null || !isTv() || !player.isPlaying()) { jerkySince = 0; return; }
        if (getContext().getSharedPreferences("iv", 0).contains("engine")) return;
        if (jerkySince == 0) { jerkySince = System.currentTimeMillis(); jerkyBase = dropped; return; }
        long secs = (System.currentTimeMillis() - jerkySince) / 1000;
        if (secs >= 15 && (dropped - jerkyBase) > secs * 5) {   // more than 5 frames a second thrown away
            getContext().getSharedPreferences("iv", 0).edit().putString("engine", "tv").apply();
            sysFailed.clear();
            restartCurrent();
            showBanner("Picture was jerky, so live TV now uses the TV's built-in player (change in Settings)", 5000);
            JSObject p = new JSObject(); p.put("engine", "tv"); notifyListeners("prefs", p);
        }
    }
    private int jerkyBase = 0;

    private boolean useSystem() { return "tv".equals(getContext().getSharedPreferences("iv", 0).getString("engine", "exo")); }

    @PluginMethod
    public void setEngine(PluginCall call) {
        final String e = "tv".equals(call.getString("engine")) ? "tv" : "exo";
        getContext().getSharedPreferences("iv", 0).edit().putString("engine", e).apply();
        getActivity().runOnUiThread(() -> { sysFailed.clear(); restartCurrent(); call.resolve(); });
    }

    @PluginMethod
    public void getEngine(PluginCall call) {
        JSObject r = new JSObject(); r.put("engine", useSystem() ? "tv" : "exo"); call.resolve(r);
    }

    private void restartCurrent() {
        if (box == null || items == null || !live || shifting) return;
        JSONObject it = items.optJSONObject(index);
        if (it != null) { retries = 0; sysRetries = 0; prepareDirect(it.optString("url"), 0); }
    }

    private boolean playingNow() {
        return (mp != null && sysUrl != null) || (player != null && player.isPlaying());
    }

    // The TV's player treats an MPEG-TS live stream like a file and asks for parts of it again, so the
    // provider resends the same seconds (sound repeating, jumping back and forth). It handles HLS live
    // streams properly, so Xtream live channels go to it as HLS. If HLS won't open, MPEG-TS is tried.
    private final java.util.HashSet<String> sysTsOnly = new java.util.HashSet<>();
    private String sysOrig;

    private static String asHls(String url) {
        if (url.matches("(?i)^https?://.+/live/[^/]+/[^/]+/[^/?]+\\.ts(\\?.*)?$")) return url.replaceFirst("(?i)\\.ts(\\?|$)", ".m3u8$1");
        return url;
    }

    private void playSystem(String url) {
        if (player != null) player.stop();
        stopSystem();
        sysOrig = url;
        if (!sysTsOnly.contains(url)) url = asHls(url);
        sysUrl = url;   // keep the last picture size until the new channel reports its own
        if (sysView == null) {
            sysView = new android.view.SurfaceView(getActivity());
            sysBoxW = 0; sysBoxH = 0;
            box.addView(sysView, 1, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
            sysView.getHolder().addCallback(new android.view.SurfaceHolder.Callback() {
                @Override public void surfaceCreated(android.view.SurfaceHolder h) {
                    if (mp != null) { try { mp.setDisplay(h); } catch (Exception ignored) { } }
                    else if (pendingSys) startSystem();
                }
                @Override public void surfaceChanged(android.view.SurfaceHolder h, int f, int w, int hh) {
                    if (mp != null && reattachPending) { handler.removeCallbacks(sysReattach); handler.post(sysReattach); }
                }
                @Override public void surfaceDestroyed(android.view.SurfaceHolder h) {
                    if (mp != null) { try { mp.setDisplay(null); } catch (Exception ignored) { } }
                }
            });
            box.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> { if (mp != null && (r - l != or - ol || b - t != ob - ot)) handler.post(this::applyAspect); });
        }
        View vs = view.getVideoSurfaceView();
        if (vs != null) vs.setVisibility(View.GONE);
        view.setControllerAutoShow(false);
        view.hideController();
        hideSysBar();
        sysView.setVisibility(View.VISIBLE);
        android.view.Surface sf = sysView.getHolder().getSurface();
        if (sf != null && sf.isValid()) startSystem(); else pendingSys = true;
    }

    private void startSystem() {
        pendingSys = false;
        final String url = sysUrl;
        if (url == null || sysView == null) return;
        try {
            mp = new android.media.MediaPlayer();
            mp.setAudioAttributes(new android.media.AudioAttributes.Builder()
                    .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MOVIE).build());
            java.util.HashMap<String, String> hdr = new java.util.HashMap<>();
            hdr.put("User-Agent", "IslandView/1.0 (Linux; Android)");
            mp.setDataSource(getContext(), android.net.Uri.parse(url), hdr);
            mp.setDisplay(sysView.getHolder());
            mp.setScreenOnWhilePlaying(true);
            holdWifi(true);
            final android.media.MediaPlayer me = mp;
            mp.setOnPreparedListener(m -> handler.post(() -> {
                if (mp != me) return;
                playedOnce = true;
                sysRetries = 0;
                m.start();
                fxSession = 0;
                applySound();
                updateAutoPip();
            }));
            mp.setOnVideoSizeChangedListener((m, w, h) -> handler.post(() -> { if (mp != me || w <= 0 || h <= 0) return; sysW = w; sysH = h; applyAspect(); }));
            mp.setOnErrorListener((m, what, extra) -> { handler.post(() -> { if (mp == me) sysReconnect(url); }); return true; });
            mp.setOnCompletionListener(m -> handler.post(() -> { if (mp == me) sysReconnect(url); }));
            mp.setOnInfoListener((m, what, extra) -> {
                if (what == android.media.MediaPlayer.MEDIA_INFO_BUFFERING_START) handler.post(() -> { showBanner("Buffering…", 5000); watchBuffering(me); });
                else if (what == android.media.MediaPlayer.MEDIA_INFO_BUFFERING_END || what == android.media.MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) handler.post(() -> { if (banner != null && "Buffering…".contentEquals(banner.getText())) banner.setVisibility(View.GONE); });
                return false;
            });
            mp.prepareAsync();
        } catch (Exception e) {
            handler.post(() -> sysReconnect(url));
        }
    }

    // Some TVs never say when buffering has finished: hide the "Buffering…" note as soon as the picture is moving again
    private void watchBuffering(final android.media.MediaPlayer me) {
        final long[] last = { -1 };
        final Runnable[] r = new Runnable[1];
        r[0] = () -> {
            if (mp != me || banner == null || banner.getVisibility() != View.VISIBLE || !"Buffering…".contentEquals(banner.getText())) return;
            long pos = -1;
            try { pos = me.getCurrentPosition(); } catch (Exception ignored) { }
            if (last[0] >= 0 && pos > last[0]) { banner.setVisibility(View.GONE); return; }
            last[0] = pos;
            handler.postDelayed(r[0], 700);
        };
        handler.postDelayed(r[0], 700);
    }

    private void releaseMp() {
        if (mp == null) return;
        android.media.MediaPlayer m = mp;
        mp = null;
        holdWifi(false);
        releaseFx();
        try { m.reset(); } catch (Exception ignored) { }
        try { m.release(); } catch (Exception ignored) { }
    }

    private void sysReconnect(String url) {
        if (sysUrl == null || !url.equals(sysUrl)) return;
        releaseMp();
        if (offline()) { waitForNetwork(); return; }
        boolean patient = playedOnce || justDropped();
        if (!patient && sysRetries >= 1 && sysOrig != null && !url.equals(sysOrig) && !sysTsOnly.contains(sysOrig)) {   // HLS wouldn't open: try MPEG-TS
            sysTsOnly.add(sysOrig);
            sysRetries = 0;
            String o = sysOrig;
            handler.post(() -> playSystem(o));
            return;
        }
        if (!patient && sysRetries >= 2) {   // the TV's player can't open this channel: use the IslandView player for it
            String o = sysOrig != null ? sysOrig : url;
            sysFailed.add(o);
            showBanner("Using the IslandView player for this channel", 3000);
            prepareDirect(o, 0);
            return;
        }
        if (sysRetries >= 30) {
            showBanner("This stream won't play right now.", 0);
            JSObject d = new JSObject(); d.put("message", "TV player error"); notifyListeners("error", d);
            return;
        }
        sysRetries++;
        reconnects++;
        if (sysRetries >= 2) showBanner("Reconnecting…", 2500);
        handler.postDelayed(() -> { if (url.equals(sysUrl) && mp == null && sysView != null) startSystem(); }, Math.max(3000, Math.min(5000, 1000L * sysRetries)));
    }

    private void stopSystem() {
        sysUrl = null;
        pendingSys = false;
        releaseMp();
        if (sysView != null) sysView.setVisibility(View.GONE);
        if (view != null) { View vs = view.getVideoSurfaceView(); if (vs != null) vs.setVisibility(View.VISIBLE); view.setControllerAutoShow(true); }
    }

    private void layoutSystemVideo() {
        if (sysView == null || box == null) return;
        int bw = box.getWidth(), bh = box.getHeight();
        if (bw <= 0 || bh <= 0) return;
        float r = "169".equals(aspect) ? 16f / 9f : "43".equals(aspect) ? 4f / 3f : (sysW > 0 && sysH > 0 ? (float) sysW / sysH : 16f / 9f);
        if (Math.abs(r - 16f / 9f) < 0.08f) r = 16f / 9f;   // 1920×1088, 720×576 wide etc.: treat as 16:9 so the picture doesn't jump
        int w = -1, h = -1;
        if (!"stretch".equals(aspect)) {
            boolean wider = (float) bw / bh > r;
            boolean fill = "fill".equals(aspect);
            if (wider != fill) { h = bh; w = Math.round(bh * r); } else { w = bw; h = Math.round(bw / r); }
        }
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(w, h, Gravity.CENTER);
        sysView.setLayoutParams(lp);
        // Some TVs leave the built-in player's picture layer at its old size until the screen is redrawn:
        // when the area really changed (full screen <-> preview), give the layer a fresh start at the new size.
        if (bw != sysBoxW || bh != sysBoxH) {
            boolean first = sysBoxW == 0;
            sysBoxW = bw; sysBoxH = bh;
            if (!first && mp != null) {
                // Going full screen or back: don't reconnect (IPTV servers can refuse the new connection while the
                // old one still counts). Instead tell the TV the new picture size and re-attach the picture to it.
                int fw = w > 0 ? w : bw, fh = h > 0 ? h : bh;
                try { sysView.getHolder().setFixedSize(fw, fh); } catch (Exception ignored) { }
                reattachPending = true;
                handler.removeCallbacks(sysReattach);
                handler.postDelayed(sysReattach, 250);
            }
        }
    }
    private int sysBoxW = 0, sysBoxH = 0;
    private boolean reattachPending = false;
    private final Runnable sysReattach = () -> {
        if (!reattachPending) return;
        reattachPending = false;
        final android.media.MediaPlayer m = mp;
        if (m == null || sysView == null) return;
        try { m.setDisplay(null); } catch (Exception ignored) { }
        handler.postDelayed(() -> {
            if (mp != m || sysView == null) return;
            android.view.Surface sf = sysView.getHolder().getSurface();
            if (sf != null && sf.isValid()) { try { m.setDisplay(sysView.getHolder()); } catch (Exception ignored) { } }
        }, 60);
    };

    // ---------------- lip sync ----------------

    private void passthroughFromCall() {
        passthrough = getContext().getSharedPreferences("iv", 0).getBoolean("passthrough", false);
    }

    private static String syncLabel(int ms) {
        if (ms == 0) return "in sync";
        return Math.abs(ms) + " ms " + (ms > 0 ? "later" : "earlier");
    }

    @PluginMethod
    public void setAudioSync(PluginCall call) {
        final int ms = call.getInt("ms", 0);
        getActivity().runOnUiThread(() -> { audioSync = ms; syncProc.setOffsetMs(ms); call.resolve(); });
    }

    // ---------------- TV hardware sync (tunneled playback) ----------------
    // The TV's own video hardware keeps picture and sound in step and shows each frame itself,
    // instead of the app timing every frame. Much smoother on many Android TVs. Only used when
    // the TV supports it; otherwise playback carries on as normal.
    private boolean tunnelOn() {
        android.content.SharedPreferences p = getContext().getSharedPreferences("iv", 0);
        return p.contains("tunnel") ? p.getBoolean("tunnel", false) : isTv();
    }

    private void applyTunnel() {
        if (player == null || Build.VERSION.SDK_INT < 21) return;
        try {
            DefaultTrackSelector ts = (DefaultTrackSelector) player.getTrackSelector();
            if (ts != null) ts.setParameters(ts.buildUponParameters().setTunnelingEnabled(tunnelOn()));
        } catch (Exception ignored) { }
    }

    private boolean tunnelActive() {
        try { return player != null && player.getVideoFormat() != null && ((DefaultTrackSelector) player.getTrackSelector()).getParameters().tunnelingEnabled && !decoderName.isEmpty() && tunnelSupported; }
        catch (Exception e) { return false; }
    }
    private boolean tunnelSupported = false;

    @PluginMethod
    public void setTunnel(PluginCall call) {
        final boolean on = call.getBoolean("on", false);
        getContext().getSharedPreferences("iv", 0).edit().putBoolean("tunnel", on).apply();
        getActivity().runOnUiThread(() -> { applyTunnel(); call.resolve(); });
    }

    @PluginMethod
    public void getTunnel(PluginCall call) {
        JSObject r = new JSObject(); r.put("on", tunnelOn()); r.put("tv", isTv()); call.resolve(r);
    }

    @PluginMethod
    public void setPassthrough(PluginCall call) {
        boolean on = call.getBoolean("on", false);
        getContext().getSharedPreferences("iv", 0).edit().putBoolean("passthrough", on).apply();
        call.resolve();
    }

    /** Pick how much earlier or later the sound should be, in 50 ms steps. */
    private void syncDialog() {
        final int[] steps = new int[41];
        String[] labels = new String[41];
        int cur = 20;
        for (int i = 0; i < 41; i++) {
            steps[i] = (i - 20) * 50;
            labels[i] = steps[i] == 0 ? "In sync (0)" : (steps[i] < 0 ? "Sound " + (-steps[i]) + " ms earlier" : "Sound " + steps[i] + " ms later");
            if (steps[i] == audioSync) cur = i;
        }
        new AlertDialog.Builder(getActivity()).setTitle("Audio sync — if lips move before you hear the words, pick 'later'")
                .setSingleChoiceItems(labels, cur, (d, w) -> {
                    audioSync = steps[w];
                    syncProc.setOffsetMs(audioSync);
                    showBanner("Audio sync: " + syncLabel(audioSync), 2000);
                    JSObject o = new JSObject(); o.put("audioSync", audioSync); notifyListeners("prefs", o);
                    d.dismiss();
                }).show();
    }

    // ---------------- smooth picture: frame rate matching + playback info ----------------

    /** Works out the channel's frame rate from the first frames, then (on a TV) switches the TV to a matching refresh rate. */
    private final VideoFrameMetadataListener frameWatcher = (presentationTimeUs, releaseTimeNs, format, mediaFormat) -> {
        if (fpsPosted) return;
        if (format != null && format.frameRate > 0) { postFps(format.frameRate); return; }
        if (fpsLastUs >= 0) {
            long d = presentationTimeUs - fpsLastUs;
            if (d > 0 && d < 200000 && fpsCount < fpsDeltas.length) fpsDeltas[fpsCount++] = d;
        }
        fpsLastUs = presentationTimeUs;
        if (fpsCount >= fpsDeltas.length) {
            long[] c = fpsDeltas.clone();
            java.util.Arrays.sort(c);
            postFps(1e6f / c[c.length / 2]);
        }
    };

    private void postFps(float raw) {
        fpsPosted = true;
        float[] common = {23.976f, 24f, 25f, 29.97f, 30f, 50f, 59.94f, 60f};
        float best = raw;
        for (float c : common) if (Math.abs(c - raw) / c < 0.03f && Math.abs(c - raw) < Math.abs(best - raw) + 0.0001f) best = c;
        final float fps = best;
        handler.post(() -> {
            measuredFps = fps;
            if (matchRate && isTv()) matchDisplay(fps);
        });
    }

    private void matchDisplay(float fps) {
        if (Build.VERSION.SDK_INT < 23 || fps <= 0 || getActivity() == null) return;
        try {
            Display d = getActivity().getWindowManager().getDefaultDisplay();
            Display.Mode cur = d.getMode(), pick = null;
            float pickErr = 1f;
            for (Display.Mode m : d.getSupportedModes()) {
                if (m.getPhysicalWidth() != cur.getPhysicalWidth() || m.getPhysicalHeight() != cur.getPhysicalHeight()) continue;
                float r = m.getRefreshRate();
                if (r > 61f) continue;
                float ratio = r / fps;
                int k = Math.round(ratio);
                if (k < 1) continue;
                float err = Math.abs(ratio - k) / k;
                if (err < 0.004f && (pick == null || err < pickErr - 0.0005f || (Math.abs(err - pickErr) <= 0.0005f && r > pick.getRefreshRate()))) { pick = m; pickErr = err; }
            }
            if (pick == null || pick.getModeId() == cur.getModeId()) return;
            WindowManager.LayoutParams lp = getActivity().getWindow().getAttributes();
            lp.preferredDisplayModeId = pick.getModeId();
            getActivity().getWindow().setAttributes(lp);
            showBanner("TV set to " + Math.round(pick.getRefreshRate()) + " Hz to match this channel", 2500);
        } catch (Exception ignored) { }
    }

    private void resetDisplayMode() {
        try {
            WindowManager.LayoutParams lp = getActivity().getWindow().getAttributes();
            if (lp.preferredDisplayModeId != 0) { lp.preferredDisplayModeId = 0; getActivity().getWindow().setAttributes(lp); }
        } catch (Exception ignored) { }
    }

    private void setStats(boolean on) {
        showStats = on;
        handler.removeCallbacks(statsTick);
        if (stats != null) stats.setVisibility(on ? View.VISIBLE : View.GONE);
        if (on) handler.post(statsTick);
    }

    private void updateStats() {
        if (stats == null || player == null || !showStats) return;
        StringBuilder b = new StringBuilder();
        if (sysUrl != null) {
            b.append("Player: TV's built-in player (").append(sysUrl.contains(".m3u8") ? "HLS" : "MPEG-TS").append(")");
            if (sysW > 0) b.append("\n").append(sysW).append("×").append(sysH);
            b.append("\nReconnects: ").append(reconnects);
            try { if (Build.VERSION.SDK_INT >= 23) b.append("\nScreen: ").append(Math.round(getActivity().getWindowManager().getDefaultDisplay().getMode().getRefreshRate() * 100) / 100.0).append(" Hz"); } catch (Exception ignored) { }
            stats.setText(b.toString());
            return;
        }
        b.append("Player: IslandView\n");
        Format vf = player.getVideoFormat();
        if (vf != null) b.append(vf.width).append("×").append(vf.height);
        if (measuredFps > 0) b.append("  ").append(Math.round(measuredFps * 100) / 100.0).append(" fps");
        if (vf != null && vf.bitrate > 0) b.append("  ").append(Math.round(vf.bitrate / 1e5) / 10.0).append(" Mbps");
        b.append("\nDropped frames: ").append(dropped);
        b.append("\nBuffer: ").append(player.getTotalBufferedDuration() / 1000).append(" s").append("   Reconnects: ").append(reconnects);
        b.append("\nSource: ").append(shifting ? "rewind recording on this device" : "direct from provider");
        try {
            if (Build.VERSION.SDK_INT >= 23) b.append("\nScreen: ").append(Math.round(getActivity().getWindowManager().getDefaultDisplay().getMode().getRefreshRate() * 100) / 100.0).append(" Hz");
        } catch (Exception ignored) { }
        if (!decoderName.isEmpty()) b.append("\nDecoder: ").append(decoderName);
        b.append("\nLate frames shown: ").append(SteadyVideoRenderer.lateShown).append(" (avg ").append(SteadyVideoRenderer.avgLateMs()).append(" ms late)");
        b.append("\nTV hardware sync: ").append(!tunnelOn() ? "off" : (tunnelActive() ? "on" : "not supported by this TV/channel"));
        Format af = player.getAudioFormat();
        if (af != null) b.append("\nAudio: ").append(af.sampleMimeType == null ? "?" : af.sampleMimeType.replace("audio/", "")).append(passthrough ? " (to soundbar)" : " (decoded here)").append(", sync ").append(syncLabel(audioSync));
        stats.setText(b.toString());
    }

    // ---------------- aspect, quality, sound ----------------

    private void applyAspect() {
        if (view == null) return;
        if (mp != null || sysUrl != null) layoutSystemVideo();
        AspectRatioFrameLayout frame = view.findViewById(androidx.media3.ui.R.id.exo_content_frame);
        switch (aspect) {
            case "fill": view.setResizeMode(AspectRatioFrameLayout.RESIZE_MODE_ZOOM); break;
            case "stretch": view.setResizeMode(AspectRatioFrameLayout.RESIZE_MODE_FILL); break;
            default: view.setResizeMode(AspectRatioFrameLayout.RESIZE_MODE_FIT);
        }
        if (frame != null && ("169".equals(aspect) || "43".equals(aspect))) frame.setAspectRatio("169".equals(aspect) ? 16f / 9f : 4f / 3f);
        else if (frame != null && player != null) {
            VideoSize vs = player.getVideoSize();
            if (vs.width > 0 && vs.height > 0) frame.setAspectRatio(vs.width * vs.pixelWidthHeightRatio / vs.height);
        }
    }

    private boolean hasVideoOverride() {
        if (player == null) return false;
        for (TrackSelectionOverride o : player.getTrackSelectionParameters().overrides.values())
            if (o.getType() == C.TRACK_TYPE_VIDEO) return true;
        return false;
    }

    private void pickQuality(String id) {
        if (player == null) return;
        androidx.media3.common.TrackSelectionParameters.Builder b = player.getTrackSelectionParameters().buildUpon().clearOverridesOfType(C.TRACK_TYPE_VIDEO);
        if (id != null && id.contains(":")) {
            try {
                String[] p = id.split(":");
                Tracks.Group g = player.getCurrentTracks().getGroups().get(Integer.parseInt(p[0]));
                b.setOverrideForType(new TrackSelectionOverride(g.getMediaTrackGroup(), Integer.parseInt(p[1])));
            } catch (Exception ignored) { }
        }
        player.setTrackSelectionParameters(b.build());
    }

    private void releaseFx() {
        try { if (eq != null) eq.release(); } catch (Exception ignored) { }
        try { if (bass != null) bass.release(); } catch (Exception ignored) { }
        try { if (virt != null) virt.release(); } catch (Exception ignored) { }
        try { if (loud != null) loud.release(); } catch (Exception ignored) { }
        eq = null; bass = null; virt = null; loud = null; fxSession = 0;
    }

    private void applySound() {
        if (player == null) return;
        int sid = player.getAudioSessionId();
        if (mp != null) { try { sid = mp.getAudioSessionId(); } catch (Exception e) { return; } }
        if (sid == C.AUDIO_SESSION_ID_UNSET || sid == 0) return;
        Object[] p = SOUNDS[0];
        for (Object[] x : SOUNDS) if (x[0].equals(sound)) p = x;
        boolean on = !"normal".equals(p[0]);
        if (!on && fxSession == 0) return;
        if (sid != fxSession) {
            releaseFx();
            fxSession = sid;
            try { eq = new Equalizer(0, sid); } catch (Exception e) { eq = null; }
            try { bass = new BassBoost(0, sid); } catch (Exception e) { bass = null; }
            try { virt = new Virtualizer(0, sid); } catch (Exception e) { virt = null; }
            try { loud = new LoudnessEnhancer(sid); } catch (Exception e) { loud = null; }
        }
        int lo = (int) p[2], mi = (int) p[3], hi = (int) p[4], bs = (int) p[5], vs = (int) p[6], ld = (int) p[7];
        try {
            if (eq != null) {
                short[] range = eq.getBandLevelRange();
                for (short b = 0; b < eq.getNumberOfBands(); b++) {
                    int hz = eq.getCenterFreq(b) / 1000;
                    int lvl = hz < 250 ? lo : hz < 4000 ? mi : hi;
                    eq.setBandLevel(b, (short) Math.max(range[0], Math.min(range[1], lvl)));
                }
                eq.setEnabled(on);
            }
        } catch (Exception ignored) { }
        try { if (bass != null && bass.getStrengthSupported()) { bass.setStrength((short) bs); } if (bass != null) bass.setEnabled(bs > 0); } catch (Exception ignored) { }
        try { if (virt != null && virt.getStrengthSupported()) { virt.setStrength((short) vs); } if (virt != null) virt.setEnabled(vs > 0); } catch (Exception ignored) { }
        try { if (loud != null) { loud.setTargetGain(ld); loud.setEnabled(ld > 0); } } catch (Exception ignored) { }
    }

    // ---------------- full-screen buttons and dialogs ----------------

    private void addBarButton(String text, View.OnClickListener click) {
        TextView b = new TextView(getActivity());
        b.setText(text);
        b.setTextColor(Color.WHITE);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        b.setBackgroundColor(0xDD1E2737);
        b.setPadding(dp(12), dp(8), dp(12), dp(8));
        b.setFocusable(true);
        b.setClickable(true);
        b.setOnClickListener(click);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
        lp.setMarginStart(dp(6));
        bar.addView(b, lp);
    }

    private void applyControllerUse() {
        if (view == null) return;
        boolean use = !inPip && !(isTv() && live && !shifting);
        view.setUseController(use);
        if (!use && bar != null) bar.setVisibility(View.GONE);
    }

    private final Runnable hideSysBarR = this::hideSysBar;
    private void showSysBar() {
        if (isTv()) { showOptions(); return; }   // TVs: one Options list instead of a button bar
        if (bar == null || !full || inPip) return;
        updateBarButtons();
        boolean was = bar.getVisibility() == View.VISIBLE;
        bar.setVisibility(View.VISIBLE);
        if (!was) for (int i = 0; i < bar.getChildCount(); i++) { View c = bar.getChildAt(i); if (c.getVisibility() == View.VISIBLE) { c.requestFocus(); break; } }
        handler.removeCallbacks(hideSysBarR);
        handler.postDelayed(hideSysBarR, 6000);
    }
    private void hideSysBar() {
        handler.removeCallbacks(hideSysBarR);
        if (bar != null) bar.setVisibility(View.GONE);
    }
    private void updateBarButtons() {
        bar.getChildAt(0).setVisibility(live ? View.VISIBLE : View.GONE);
        bar.getChildAt(4).setVisibility(isTv() ? View.GONE : View.VISIBLE);   // no pop-out window on a TV
        if (bar.getChildCount() > 5) bar.getChildAt(5).setVisibility(shifting ? View.VISIBLE : View.GONE);
    }

    private void updateBar(boolean controllerVisible) {
        if (bar == null) return;
        if (sysUrl != null) return;   // the TV's player has its own show/hide
        bar.setVisibility(full && controllerVisible && !inPip && !isTv() ? View.VISIBLE : View.GONE);
        updateBarButtons();
    }

    private void showOptions() {
        String info = showStats ? "Hide playback info" : "Show playback info";
        String eng = useSystem() ? "Switch to IslandView player" : "Switch to TV's built-in player";
        String syncOpt = "Audio sync (" + syncLabel(audioSync) + ")";
        String[] opts = live ? (shifting ? new String[]{"Back to live", "Channels", syncOpt, "Aspect ratio", "Picture quality", "Sound", "Pop out", info} : new String[]{"Channels", eng, syncOpt, "Aspect ratio", "Picture quality", "Sound", "Pop out", info})
                : new String[]{syncOpt, "Aspect ratio", "Picture quality", "Sound", "Pop out", info};
        if (isTv()) {
            java.util.ArrayList<String> l = new java.util.ArrayList<>(java.util.Arrays.asList(opts));
            l.remove("Pop out");
            opts = l.toArray(new String[0]);
        }
        final String[] optsF = opts;
        new AlertDialog.Builder(getActivity()).setTitle("Options").setItems(optsF, (d, w) -> {
            String o = optsF[w];
            if (o.equals("Back to live")) goLive();
            else if (o.equals("Channels")) channelsKey();
            else if (o.startsWith("Aspect")) aspectDialog();
            else if (o.startsWith("Picture")) qualityDialog();
            else if (o.equals("Sound")) soundDialog();
            else if (o.startsWith("Audio sync")) syncDialog();
            else if (o.startsWith("Switch to")) {
                boolean tv = !useSystem();
                getContext().getSharedPreferences("iv", 0).edit().putString("engine", tv ? "tv" : "exo").apply();
                sysFailed.clear();
                restartCurrent();
                showBanner(tv ? "Playing with the TV's built-in player" : "Playing with the IslandView player", 2500);
                JSObject p = new JSObject(); p.put("engine", tv ? "tv" : "exo"); notifyListeners("prefs", p);
            }
            else if (o.endsWith("playback info")) { setStats(!showStats); JSObject p = new JSObject(); p.put("stats", showStats); notifyListeners("prefs", p); }
            else enterPip(true);
        }).show();
    }

    private void aspectDialog() {
        String[] labels = new String[ASPECTS.length];
        int cur = 0;
        for (int i = 0; i < ASPECTS.length; i++) { labels[i] = ASPECTS[i][1]; if (ASPECTS[i][0].equals(aspect)) cur = i; }
        new AlertDialog.Builder(getActivity()).setTitle("Aspect ratio").setSingleChoiceItems(labels, cur, (d, w) -> {
            aspect = ASPECTS[w][0];
            applyAspect();
            JSObject o = new JSObject(); o.put("aspect", aspect); notifyListeners("prefs", o);
            d.dismiss();
        }).show();
    }

    private void soundDialog() {
        String[] labels = new String[SOUNDS.length];
        int cur = 0;
        for (int i = 0; i < SOUNDS.length; i++) { labels[i] = (String) SOUNDS[i][1]; if (SOUNDS[i][0].equals(sound)) cur = i; }
        new AlertDialog.Builder(getActivity()).setTitle("Sound").setSingleChoiceItems(labels, cur, (d, w) -> {
            sound = (String) SOUNDS[w][0];
            applySound();
            JSObject o = new JSObject(); o.put("sound", sound); notifyListeners("prefs", o);
            d.dismiss();
        }).show();
    }

    private void qualityDialog() {
        if (player == null) return;
        java.util.List<String> labels = new java.util.ArrayList<>(), ids = new java.util.ArrayList<>();
        java.util.HashSet<Integer> seen = new java.util.HashSet<>();
        int lower = 0;
        java.util.List<Tracks.Group> groups = player.getCurrentTracks().getGroups();
        for (int g = 0; g < groups.size(); g++) {
            Tracks.Group grp = groups.get(g);
            if (grp.getType() != C.TRACK_TYPE_VIDEO) continue;
            for (int i = 0; i < grp.length; i++) {
                Format f = grp.getTrackFormat(i);
                if (!grp.isTrackSupported(i) || f.height <= 0 || !seen.add(f.height)) continue;
                if (f.height < 700) { lower++; continue; }
                labels.add(f.height + "p");
                ids.add(g + ":" + i);
            }
        }
        Format vf = player.getVideoFormat();
        int curH = vf == null ? 0 : vf.height;
        if (labels.size() <= 1) {
            String msg = labels.size() == 1 && lower > 0 ? "Locked to " + labels.get(0) + ", the best this stream offers."
                    : "Your provider sends this stream in one quality only" + (curH > 0 ? " (" + curH + "p)." : ".");
            showBanner(msg, 4000);
            return;
        }
        labels.add(0, "Auto (never below 720p)");
        ids.add(0, "-1");
        new AlertDialog.Builder(getActivity()).setTitle("Picture quality").setItems(labels.toArray(new String[0]), (d, w) -> {
            pickQuality(ids.get(w));
            showBanner("Quality: " + labels.get(w), 2500);
        }).show();
    }

    private int dp(int v) {
        return Math.round(v * getActivity().getResources().getDisplayMetrics().density);
    }
}
