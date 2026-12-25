package com.fabianlewis.islandview;

import android.app.AlertDialog;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.Base64;
import android.util.JsonReader;
import android.util.JsonToken;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.bumptech.glide.Glide;
import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginHandle;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.zip.GZIPInputStream;

/**
 * Native Live TV screen for Android TVs: rail, categories, channels and a preview with what's on.
 * Drawn with Android's own views (no web page), so it moves as quickly as other TV apps.
 * The picture plays through NativePlayerPlugin in the preview area.
 */
@CapacitorPlugin(name = "TvUi")
public class TvUiPlugin extends Plugin implements NativePlayerPlugin.Host {

    // ---------- colours (solid, readable) ----------
    int BG = 0xFF2B3340, PANEL = 0xFF3A4352, PANEL2 = 0xFF4A5466, LINE = 0xFF5D687C, ROW_SEL = 0xFF4A5466, FOCUS = 0xFFFFFFFF,
            FOCUS_TEXT = 0xFF111A2B, TEXT = 0xFFFFFFFF, MUTED = 0xFFD3DAE6, PLAYING = 0xFF2ECC71, ACCENT = 0xFFFF5A1F, ACCENT2 = 0xFFFFB347;

    static class Cat { String id, name; int count; }
    static class Ch { String id, name, icon, cat; String num; }

    // ---------- account and data ----------
    private String server = "", user = "", pass = "", format = "ts", catsName = "", streamsName = "";
    private final LinkedHashSet<String> fav = new LinkedHashSet<>();
    private final ArrayList<String> recent = new ArrayList<>();
    private final HashSet<String> hidden = new HashSet<>();
    private final ArrayList<Cat> cats = new ArrayList<>();
    private final ArrayList<Ch> all = new ArrayList<>();
    private final HashMap<String, Ch> byId = new HashMap<>();
    private final ExecutorService io = Executors.newFixedThreadPool(2);
    private final Handler ui = new Handler(Looper.getMainLooper());

    // ---------- screen ----------
    private FrameLayout root;
    private LinearLayout rail;
    private RecyclerView catList, chList;
    private CatAdapter catAdapter;
    private ChAdapter chAdapter;
    private FrameLayout preview;
    private TextView previewHint, infoName, infoNow, infoNext, status;
    private boolean showing = false;

    private String curCat = null;           // category shown in the channel list
    private List<Ch> curList = new ArrayList<>();
    private String playingCat = null;       // category whose list the player was given
    private List<Ch> playingList = new ArrayList<>();
    private int playingIdx = -1;

    // ======================= plugin methods =======================

    @PluginMethod
    public void show(PluginCall call) {
        JSObject cfg = call.getObject("cfg", new JSObject());
        server = cfg.optString("server", "").replaceAll("/+$", "");
        user = cfg.optString("user", "");
        pass = cfg.optString("pass", "");
        format = call.getString("format", "ts");
        catsName = call.getString("catsName", "");
        streamsName = call.getString("streamsName", "");
        fav.clear(); recent.clear(); hidden.clear();
        addAll(fav, call.getArray("fav"));
        addAll(recent, call.getArray("recent"));
        addAll(hidden, call.getArray("hidden"));
        final JSObject prefs = call.getObject("prefs", new JSObject());
        final JSObject theme = call.getObject("theme", null);
        // if the app stopped while this screen was starting last time, fall back to the classic screen
        final android.content.SharedPreferences sp = getContext().getSharedPreferences("iv", 0);
        if (sp.getBoolean("tvuiStarting", false)) {
            sp.edit().putBoolean("tvuiStarting", false).apply();
            call.reject("The fast TV screen stopped last time, so the classic screen is used");
            return;
        }
        sp.edit().putBoolean("tvuiStarting", true).commit();
        ui.postDelayed(() -> sp.edit().putBoolean("tvuiStarting", false).apply(), 15000);
        getActivity().runOnUiThread(() -> {
            if (theme != null && !theme.toString().equals(lastTheme)) { lastTheme = theme.toString(); applyTheme(theme); }
            try { build(); }
            catch (Exception e) { sp.edit().putBoolean("tvuiStarting", false).apply(); call.reject("Could not build the TV screen: " + e.getMessage()); return; }
            NativePlayerPlugin p = player();
            if (p != null) { p.host = this; p.hostApplyPrefs(prefs); }
            root.setVisibility(View.VISIBLE);
            root.bringToFront();
            showing = true;
            View wv = getBridge().getWebView();
            wv.clearFocus();
            wv.setFocusable(false);
            wv.setFocusableInTouchMode(false);
            wv.setVisibility(View.INVISIBLE);   // nothing drawn behind = quicker
            if (all.isEmpty()) loadData(false); else { refreshCats(); focusStart(); }
            call.resolve();
        });
    }

    @PluginMethod
    public void hide(PluginCall call) {
        getActivity().runOnUiThread(() -> { leave(); call.resolve(); });
    }

    /** Is this a TV? Asked of Android itself (a TV's web engine may claim to have touch). */
    public static boolean isTvDevice(android.content.Context c) {
        try {
            android.app.UiModeManager m = (android.app.UiModeManager) c.getSystemService(android.content.Context.UI_MODE_SERVICE);
            if (m != null && m.getCurrentModeType() == android.content.res.Configuration.UI_MODE_TYPE_TELEVISION) return true;
            android.content.pm.PackageManager pm = c.getPackageManager();
            if (pm.hasSystemFeature(android.content.pm.PackageManager.FEATURE_LEANBACK)) return true;
            if (pm.hasSystemFeature("android.hardware.type.television")) return true;
            return !pm.hasSystemFeature(android.content.pm.PackageManager.FEATURE_TOUCHSCREEN) && !pm.hasSystemFeature("android.hardware.telephony");
        } catch (Exception e) { return false; }
    }

    @PluginMethod
    public void device(PluginCall call) {
        JSObject r = new JSObject(); r.put("tv", isTvDevice(getContext())); call.resolve(r);
    }

    /** A new version is ready: ask on this screen (the page with the usual offer is hidden behind it). */
    @PluginMethod
    public void askUpdate(PluginCall call) {
        final int b = call.getInt("build", 0);
        getActivity().runOnUiThread(() -> {
            if (!showing) { JSObject r = new JSObject(); r.put("install", false); call.resolve(r); return; }
            new AlertDialog.Builder(getActivity())
                    .setTitle("Update ready")
                    .setMessage("A new version of IslandView is ready (build " + b + "). Install it now?")
                    .setPositiveButton("Install", (d, w) -> { JSObject r = new JSObject(); r.put("install", true); call.resolve(r); })
                    .setNegativeButton("Later", (d, w) -> { JSObject r = new JSObject(); r.put("install", false); call.resolve(r); })
                    .setOnCancelListener(d -> { JSObject r = new JSObject(); r.put("install", false); call.resolve(r); })
                    .show();
        });
    }

    @PluginMethod
    public void isShowing(PluginCall call) {
        JSObject r = new JSObject(); r.put("showing", showing); call.resolve(r);
    }

    private int col(JSObject t, String k, int def) {
        try { String v = t.optString(k, ""); return v.startsWith("#") && v.length() == 7 ? Color.parseColor(v) : def; } catch (Exception e) { return def; }
    }

    private static int blend(int a, int b, float t) {   // t of a over b
        return Color.rgb(Math.round(Color.red(a) * t + Color.red(b) * (1 - t)), Math.round(Color.green(a) * t + Color.green(b) * (1 - t)), Math.round(Color.blue(a) * t + Color.blue(b) * (1 - t)));
    }

    /** Where the remote is: a ring in the focus colour over a slightly lighter fill, like the phone app. */
    private GradientDrawable ring(float r) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(blend(0xFFFFFFFF, BG, 0.10f));
        g.setCornerRadius(r);
        g.setStroke(dp(3), FOCUS);
        return g;
    }

    /** The chosen category: tinted strip with a coloured left edge. */
    private android.graphics.drawable.Drawable picked() {
        GradientDrawable fill = round(blend(ACCENT, BG, 0.22f), dp(10));
        GradientDrawable edge = round(ACCENT, dp(2));
        android.graphics.drawable.LayerDrawable l = new android.graphics.drawable.LayerDrawable(new android.graphics.drawable.Drawable[]{fill, edge});
        l.setLayerSize(1, dp(3), -1);
        l.setLayerGravity(1, Gravity.START | Gravity.FILL_VERTICAL);
        return l;
    }

    private static double lum(int c) { return (0.299 * Color.red(c) + 0.587 * Color.green(c) + 0.114 * Color.blue(c)) / 255.0; }

    private String lastTheme = null;

    private void applyTheme(JSObject t) {
        BG = col(t, "bg", BG); PANEL = col(t, "panel", PANEL); PANEL2 = col(t, "panel2", PANEL2); LINE = col(t, "line", LINE);
        TEXT = col(t, "text", TEXT); MUTED = col(t, "muted", MUTED); ACCENT = col(t, "accent", ACCENT); ACCENT2 = col(t, "accent2", ACCENT2);
        FOCUS = col(t, "focus", FOCUS); PLAYING = col(t, "good", PLAYING);
        ROW_SEL = PANEL2;
        FOCUS_TEXT = lum(FOCUS) > 0.6 ? 0xFF111A2B : 0xFFFFFFFF;   // readable text on the highlight
        if (root != null) { ViewGroup pr = (ViewGroup) root.getParent(); if (pr != null) pr.removeView(root); root = null; }   // rebuilt in the new colours
    }

    private static void addAll(java.util.Collection<String> to, JSArray a) {
        if (a == null) return;
        for (int i = 0; i < a.length(); i++) { String v = a.optString(i, null); if (v != null) to.add(v); }
    }

    private NativePlayerPlugin player() {
        try {
            PluginHandle h = getBridge().getPlugin("NativePlayer");
            return h == null ? null : (NativePlayerPlugin) h.getInstance();
        } catch (Exception e) { return null; }
    }

    public boolean active() { return showing; }

    /** Back button on the native screen. */
    public void onBack() {
        NativePlayerPlugin p = player();
        if (p != null && p.hostIsOpen()) { p.hostClose(); return; }   // first Back stops the preview
        new AlertDialog.Builder(getActivity())
                .setTitle("Exit IslandView?")
                .setPositiveButton("Exit", (d, w) -> getActivity().finishAndRemoveTask())
                .setNegativeButton("Cancel", null)
                .setNeutralButton("Use classic screen", (d, w) -> { leave(); notifyListeners("classic", new JSObject()); })
                .show();
    }

    /** Go to one of the other sections (web screens). */
    private void leave() {
        if (!showing) return;
        showing = false;
        NativePlayerPlugin p = player();
        if (p != null && p.hostIsOpen()) p.hostClose();
        if (root != null) root.setVisibility(View.GONE);
        View wv = getBridge().getWebView();
        wv.setFocusable(true);
        wv.setFocusableInTouchMode(true);
        wv.setVisibility(View.VISIBLE);
        wv.requestFocus();
    }

    private void nav(String to) {
        leave();
        JSObject d = new JSObject(); d.put("to", to); notifyListeners("nav", d);
    }

    // ======================= building the screen =======================

    private int dp(float v) { return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getActivity().getResources().getDisplayMetrics())); }

    private static GradientDrawable round(int color, float r) { GradientDrawable g = new GradientDrawable(); g.setColor(color); g.setCornerRadius(r); return g; }

    private StateListDrawable rowBg() {
        StateListDrawable s = new StateListDrawable();
        s.addState(new int[]{android.R.attr.state_focused}, round(FOCUS, dp(8)));
        s.addState(new int[]{android.R.attr.state_selected}, round(ROW_SEL, dp(8)));
        s.addState(new int[]{}, new ColorDrawable(Color.TRANSPARENT));
        return s;
    }

    private ColorStateList textColors(int normal) {
        return new ColorStateList(new int[][]{{android.R.attr.state_focused}, {}}, new int[]{FOCUS_TEXT, normal});
    }

    private TextView text(float sp, int color, boolean bold) {
        TextView t = new TextView(getActivity());
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setSingleLine(true);
        t.setEllipsize(TextUtils.TruncateAt.END);
        return t;
    }

    private void build() {
        if (root != null) return;
        android.app.Activity a = getActivity();
        root = new FrameLayout(a);
        GradientDrawable glow1 = new GradientDrawable(); glow1.setGradientType(GradientDrawable.RADIAL_GRADIENT);
        glow1.setColors(new int[]{blend(ACCENT2, BG, 0.30f), BG & 0x00FFFFFF}); glow1.setGradientRadius(dp(560)); glow1.setGradientCenter(1f, 0f);
        GradientDrawable glow2 = new GradientDrawable(); glow2.setGradientType(GradientDrawable.RADIAL_GRADIENT);
        glow2.setColors(new int[]{blend(ACCENT, BG, 0.22f), BG & 0x00FFFFFF}); glow2.setGradientRadius(dp(420)); glow2.setGradientCenter(0f, 1f);
        root.setBackground(new android.graphics.drawable.LayerDrawable(new android.graphics.drawable.Drawable[]{new ColorDrawable(BG), glow1, glow2}));
        root.setClickable(true);
        LinearLayout row = new LinearLayout(a);
        row.setOrientation(LinearLayout.HORIZONTAL);
        root.addView(row, new FrameLayout.LayoutParams(-1, -1));

        // menu
        rail = new LinearLayout(a);
        rail.setOrientation(LinearLayout.VERTICAL);
        rail.setBackgroundColor(blend(PANEL, BG, 0.55f));
        rail.setPadding(dp(10), dp(16), dp(10), dp(10));
        LinearLayout brand = new LinearLayout(a);
        brand.setOrientation(LinearLayout.HORIZONTAL);
        brand.setGravity(Gravity.CENTER_VERTICAL);
        brand.setPadding(dp(4), 0, 0, dp(18));
        ImageView ic = new ImageView(a);
        ic.setImageResource(R.mipmap.ic_launcher);
        brand.addView(ic, new LinearLayout.LayoutParams(dp(34), dp(34)));
        TextView bn = text(16, TEXT, true);
        bn.setText("IslandView");
        bn.setPadding(dp(8), 0, 0, 0);
        brand.addView(bn);
        rail.addView(brand);
        String[][] items = {{"live", "▶   Live TV"}, {"guide", "▦   TV Guide"}, {"movies", "▣   Movies"}, {"series", "▤   Series"}, {"favs", "★   Favourites"}, {"search", "⌕   Search"}, {"settings", "≡   Settings"}};
        for (String[] it : items) {
            TextView t = text(15, TEXT, true);
            t.setText(it[1]);
            t.setFocusable(false);
            t.setPadding(dp(12), dp(11), dp(12), dp(11));
            final String to = it[0];
            t.setOnClickListener(v -> { if (to.equals("live")) focusChannels(); else nav(to); });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
            lp.bottomMargin = dp(4);
            rail.addView(t, lp);
        }
        row.addView(rail, new LinearLayout.LayoutParams(dp(150), -1));

        // title row + lists
        LinearLayout body = new LinearLayout(a);
        body.setOrientation(LinearLayout.VERTICAL);
        TextView pageTitle = text(28, TEXT, true);
        pageTitle.setText("Live TV");
        pageTitle.setPadding(dp(22), dp(14), 0, 0);
        body.addView(pageTitle);
        LinearLayout lists = new LinearLayout(a);
        lists.setOrientation(LinearLayout.HORIZONTAL);
        body.addView(lists, new LinearLayout.LayoutParams(-1, 0, 1));
        row.addView(body, new LinearLayout.LayoutParams(0, -1, 1));

        // categories
        LinearLayout catCol = panel(a);
        TextView ct = text(13, MUTED, true);
        ct.setText("CATEGORIES");
        ct.setLetterSpacing(0.08f);
        ct.setPadding(dp(8), 0, 0, dp(10));
        catCol.addView(ct);
        catList = new RecyclerView(a);
        catList.setLayoutManager(new LinearLayoutManager(a));
        catList.setItemAnimator(null);
        catAdapter = new CatAdapter();
        catList.setAdapter(catAdapter);
        catCol.addView(catList, new LinearLayout.LayoutParams(-1, 0, 1));
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(dp(220), -1);
        clp.setMargins(dp(10), dp(4), 0, dp(8));
        lists.addView(catCol, clp);

        // channels
        LinearLayout chCol = panel(a);
        chTitle = text(17, TEXT, true);
        chTitle.setPadding(dp(8), 0, 0, 0);
        chCol.addView(chTitle);
        chSub = text(13, MUTED, false);
        chSub.setPadding(dp(8), dp(2), 0, dp(10));
        chCol.addView(chSub);
        status = text(15, MUTED, false);
        status.setSingleLine(false);
        status.setPadding(dp(8), dp(8), dp(8), dp(8));
        chCol.addView(status);
        chList = new RecyclerView(a);
        chList.setLayoutManager(new LinearLayoutManager(a));
        chList.setItemAnimator(null);
        chList.setItemViewCacheSize(20);
        chAdapter = new ChAdapter();
        chList.setAdapter(chAdapter);
        chList.addOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override public void onScrollStateChanged(@NonNull RecyclerView rv, int st) { if (st == RecyclerView.SCROLL_STATE_IDLE) askRowGuide(); }
        });
        chCol.addView(chList, new LinearLayout.LayoutParams(-1, 0, 1));
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(0, -1, 1);
        hlp.setMargins(dp(10), dp(4), 0, dp(8));
        lists.addView(chCol, hlp);

        // preview and what's on
        LinearLayout right = panel(a);
        GradientDrawable rp = round(blend(0xFFFFFFFF, BG, 0.04f), dp(16));
        rp.setStroke(dp(1), blend(LINE, BG, 0.7f));
        right.setBackground(rp);
        right.setPadding(dp(12), dp(12), dp(12), dp(12));
        preview = new FrameLayout(a);
        preview.setBackground(round(0xFF000000, dp(12)));
        preview.setClipToOutline(true);
        previewHint = text(14, 0xFFB8C2D3, false);
        previewHint.setSingleLine(false);
        previewHint.setGravity(Gravity.CENTER);
        previewHint.setText("▶\n\nSelect a channel");
        previewHint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        previewHint.setTypeface(Typeface.DEFAULT_BOLD);
        preview.addView(previewHint, new FrameLayout.LayoutParams(-1, -1));
        right.addView(preview, new LinearLayout.LayoutParams(-1, dp(190)));
        infoName = text(20, TEXT, true);
        infoName.setPadding(dp(2), dp(14), 0, dp(8));
        right.addView(infoName);
        infoNowLbl = chip(a, "ON NOW", ACCENT);
        right.addView(infoNowLbl, wrap());
        infoNow = text(16, TEXT, true);
        infoNow.setPadding(dp(2), dp(6), 0, dp(2));
        right.addView(infoNow);
        infoTime = text(13, MUTED, false);
        infoTime.setPadding(dp(2), 0, 0, dp(6));
        right.addView(infoTime);
        infoBar = bar(a);
        right.addView(infoBar, new LinearLayout.LayoutParams(-1, dp(4)));
        infoDesc = text(13, MUTED, false);
        infoDesc.setSingleLine(false);
        infoDesc.setMaxLines(4);
        infoDesc.setPadding(dp(2), dp(8), 0, dp(10));
        right.addView(infoDesc);
        infoNextLbl = chip(a, "NEXT", LINE);
        right.addView(infoNextLbl, wrap());
        infoNext = text(14, TEXT, false);
        infoNext.setSingleLine(false);
        infoNext.setMaxLines(2);
        infoNext.setPadding(dp(2), dp(6), 0, 0);
        right.addView(infoNext);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(dp(370), -1);
        rlp.setMargins(dp(10), dp(16), dp(16), dp(16));
        row.addView(right, rlp);
        showInfoBlank();

        ViewGroup content = a.findViewById(android.R.id.content);
        content.addView(root, new FrameLayout.LayoutParams(-1, -1));
        preview.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if (l != ol || t != ot || r != or || b != ob) { NativePlayerPlugin p = player(); if (p != null && p.hostIsOpen() && !p.hostIsFull()) p.hostSetRect(previewRect()); }
        });
    }

    private TextView chTitle, chSub, infoNowLbl, infoNextLbl, infoTime, infoDesc;
    private LinearLayout infoBar;

    private LinearLayout panel(android.app.Activity a) {
        LinearLayout c = new LinearLayout(a);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setPadding(dp(10), dp(14), dp(10), dp(10));
        return c;
    }

    private LinearLayout.LayoutParams wrap() { return new LinearLayout.LayoutParams(-2, -2); }

    private TextView chip(android.app.Activity a, String s, int bg) {
        TextView t = text(11, lum(bg) > 0.6 ? 0xFF111A2B : 0xFFFFFFFF, true);
        t.setText(s);
        t.setLetterSpacing(0.08f);
        t.setBackground(round(bg, dp(6)));
        t.setPadding(dp(8), dp(2), dp(8), dp(2));
        return t;
    }

    /** Thin progress bar: two weighted parts. */
    private LinearLayout bar(android.app.Activity a) {
        LinearLayout b = new LinearLayout(a);
        b.setOrientation(LinearLayout.HORIZONTAL);
        b.setBackground(round(LINE, dp(2)));
        View done = new View(a);
        done.setBackground(round(ACCENT, dp(2)));
        b.addView(done, new LinearLayout.LayoutParams(0, -1, 0));
        b.addView(new View(a), new LinearLayout.LayoutParams(0, -1, 100));
        return b;
    }

    private static void setBar(LinearLayout b, int pct, int color) {
        pct = Math.max(0, Math.min(100, pct));
        View done = b.getChildAt(0), rest = b.getChildAt(1);
        ((LinearLayout.LayoutParams) done.getLayoutParams()).weight = pct;
        ((LinearLayout.LayoutParams) rest.getLayoutParams()).weight = 100 - pct;
        if (done.getBackground() instanceof GradientDrawable) ((GradientDrawable) done.getBackground()).setColor(color);
        b.requestLayout();
    }



    private Rect previewRect() {
        int[] p = new int[2];
        preview.getLocationOnScreen(p);
        return new Rect(p[0], p[1], p[0] + preview.getWidth(), p[1] + preview.getHeight());
    }

    // ======================= data =======================

    private String apiUrl(String action) {
        try {
            return server + "/player_api.php?username=" + URLEncoder.encode(user, "UTF-8") + "&password=" + URLEncoder.encode(pass, "UTF-8") + (action == null ? "" : "&action=" + action);
        } catch (Exception e) { return server; }
    }

    private String liveUrl(String id) {
        try {
            return server + "/live/" + URLEncoder.encode(user, "UTF-8") + "/" + URLEncoder.encode(pass, "UTF-8") + "/" + id + "." + format;
        } catch (Exception e) { return ""; }
    }

    private File listFile(String name) {
        File d = new File(getContext().getFilesDir(), "lists");
        if (!d.exists()) d.mkdirs();
        return new File(d, name);
    }

    private void download(String url, File to) throws Exception {
        Exception last = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) new URL(url).openConnection();
                c.setConnectTimeout(15000);
                c.setReadTimeout(60000);
                c.setRequestProperty("User-Agent", "IslandView/1.0 (Linux; Android)");
                c.setRequestProperty("Accept-Encoding", "gzip");
                int code = c.getResponseCode();
                if (code >= 400) throw new Exception("Server replied " + code);
                InputStream in = c.getInputStream();
                if ("gzip".equalsIgnoreCase(c.getContentEncoding())) in = new GZIPInputStream(in);
                File tmp = new File(to.getPath() + ".part");
                try (OutputStream out = new FileOutputStream(tmp)) {
                    byte[] buf = new byte[65536]; int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                }
                in.close();
                if (!tmp.renameTo(to)) { to.delete(); tmp.renameTo(to); }
                return;
            } catch (Exception e) {
                last = e;
                try { Thread.sleep(1200L * (attempt + 1)); } catch (InterruptedException ignored) { }
            } finally { if (c != null) c.disconnect(); }
        }
        throw last;
    }

    private static String str(JsonReader r) throws java.io.IOException {
        JsonToken t = r.peek();
        if (t == JsonToken.NULL) { r.nextNull(); return ""; }
        if (t == JsonToken.BOOLEAN) return String.valueOf(r.nextBoolean());
        if (t == JsonToken.STRING || t == JsonToken.NUMBER) return r.nextString();
        if (t == JsonToken.BEGIN_ARRAY) {   // e.g. category_ids: take the first
            String v = ""; r.beginArray();
            while (r.hasNext()) { String x = str(r); if (v.isEmpty()) v = x; }
            r.endArray(); return v;
        }
        r.skipValue(); return "";
    }

    private void parseCats(File f, List<Cat> out) throws Exception {
        try (JsonReader r = new JsonReader(new InputStreamReader(new FileInputStream(f), "UTF-8"))) {
            if (r.peek() != JsonToken.BEGIN_ARRAY) { r.skipValue(); return; }
            r.beginArray();
            while (r.hasNext()) {
                Cat c = new Cat();
                r.beginObject();
                while (r.hasNext()) {
                    String k = r.nextName();
                    if (k.equals("category_id")) c.id = str(r);
                    else if (k.equals("category_name")) c.name = str(r);
                    else r.skipValue();
                }
                r.endObject();
                if (c.id != null) { if (c.name == null) c.name = c.id; out.add(c); }
            }
            r.endArray();
        }
    }

    private void parseStreams(File f, List<Ch> out) throws Exception {
        try (JsonReader r = new JsonReader(new InputStreamReader(new FileInputStream(f), "UTF-8"))) {
            if (r.peek() != JsonToken.BEGIN_ARRAY) { r.skipValue(); return; }
            r.beginArray();
            while (r.hasNext()) {
                Ch c = new Ch();
                r.beginObject();
                while (r.hasNext()) {
                    String k = r.nextName();
                    switch (k) {
                        case "stream_id": c.id = str(r); break;
                        case "name": c.name = str(r); break;
                        case "stream_icon": c.icon = str(r); break;
                        case "category_id": if (c.cat == null || c.cat.isEmpty()) c.cat = str(r); else r.skipValue(); break;
                        case "category_ids": if (c.cat == null || c.cat.isEmpty()) c.cat = str(r); else r.skipValue(); break;
                        case "num": c.num = str(r); break;
                        default: r.skipValue();
                    }
                }
                r.endObject();
                if (c.id != null && !c.id.isEmpty()) { if (c.name == null) c.name = ""; if (c.cat == null) c.cat = ""; out.add(c); }
            }
            r.endArray();
        }
    }

    private void loadData(boolean force) {
        status.setVisibility(View.VISIBLE);
        status.setText("Loading channels…");
        io.execute(() -> {
            try {
                File cf = listFile(catsName.isEmpty() ? "tv_cats.json" : catsName);
                File sf = listFile(streamsName.isEmpty() ? "tv_streams.json" : streamsName);
                long age = System.currentTimeMillis() - Math.min(cf.exists() ? cf.lastModified() : 0, sf.exists() ? sf.lastModified() : 0);
                boolean have = cf.exists() && sf.exists() && cf.length() > 2 && sf.length() > 2;
                if (force || !have || age > 7L * 24 * 3600e3) {
                    download(apiUrl("get_live_categories"), cf);
                    download(apiUrl("get_live_streams"), sf);
                    have = true; age = 0;
                }
                ArrayList<Cat> c = new ArrayList<>(); ArrayList<Ch> s = new ArrayList<>();
                parseCats(cf, c); parseStreams(sf, s);
                final boolean refresh = age > 4L * 3600e3;
                ui.post(() -> { setData(c, s); if (refresh) refreshQuietly(); });
            } catch (Exception e) {
                ui.post(() -> {
                    status.setVisibility(View.VISIBLE);
                    status.setText("Couldn't load the channels (" + (e.getMessage() == null ? "no connection" : e.getMessage()) + ").\nPress OK on Live TV to try again.");
                    rail.getChildAt(1).setOnClickListener(v -> loadData(true));
                    col = 0; railSel = 1; redrawRail();
                });
            }
        });
    }

    /** Saved lists are older than 4 hours: show them now, fetch fresh ones in the background. */
    private void refreshQuietly() {
        io.execute(() -> {
            try {
                File cf = listFile(catsName), sf = listFile(streamsName);
                File cn = new File(cf.getPath() + ".new"), sn = new File(sf.getPath() + ".new");
                download(apiUrl("get_live_categories"), cn);
                download(apiUrl("get_live_streams"), sn);
                ArrayList<Cat> c = new ArrayList<>(); ArrayList<Ch> s = new ArrayList<>();
                parseCats(cn, c); parseStreams(sn, s);
                if (s.isEmpty()) return;
                cn.renameTo(cf); sn.renameTo(sf);
                ui.post(() -> {   // only swap in when nothing is playing, so nothing jumps under you
                    NativePlayerPlugin p = player();
                    if (p == null || !p.hostIsOpen()) setData(c, s);
                });
            } catch (Exception ignored) { }
        });
    }

    private void setData(List<Cat> c, List<Ch> s) {
        cats.clear(); all.clear(); byId.clear();
        HashMap<String, Integer> counts = new HashMap<>();
        for (Ch ch : s) { all.add(ch); byId.put(ch.id, ch); Integer n = counts.get(ch.cat); counts.put(ch.cat, n == null ? 1 : n + 1); }
        for (Cat x : c) { Integer n = counts.get(x.id); x.count = n == null ? 0 : n; cats.add(x); }
        status.setVisibility(View.GONE);
        rail.getChildAt(1).setOnClickListener(v -> focusChannels());
        refreshCats();
        focusStart();
    }

    private final ArrayList<Cat> catRows = new ArrayList<>();

    private void refreshCats() {
        catRows.clear();
        catRows.add(special("__fav", "★ Favourites", fav.size()));
        catRows.add(special("__rec", "Recently watched", recent.size()));
        catRows.add(special("__all", "All channels", all.size()));
        for (Cat c : cats) if (!hidden.contains(c.id) && c.count > 0) catRows.add(c);
        catAdapter.notifyDataSetChanged();
        if (curCat == null) {
            String last = getContext().getSharedPreferences("iv", 0).getString("tvLastCat", null);
            curCat = last != null && catIndex(last) >= 0 ? last : (catRows.size() > 3 ? catRows.get(3).id : "__all");
        }
        showCat(curCat, true);
    }

    private static Cat special(String id, String name, int n) { Cat c = new Cat(); c.id = id; c.name = name; c.count = n; return c; }

    private int catIndex(String id) { for (int i = 0; i < catRows.size(); i++) if (catRows.get(i).id.equals(id)) return i; return -1; }

    private List<Ch> listFor(String id) {
        ArrayList<Ch> l = new ArrayList<>();
        if (id.equals("__all")) l.addAll(all);
        else if (id.equals("__fav")) { for (String f : fav) { Ch c = byId.get(f); if (c != null) l.add(c); } }
        else if (id.equals("__rec")) { for (String f : recent) { Ch c = byId.get(f); if (c != null) l.add(c); } }
        else for (Ch c : all) if (id.equals(c.cat)) l.add(c);
        return l;
    }

    private void showCat(String id, boolean force) {
        if (!force && id.equals(curCat)) return;
        curCat = id;
        getContext().getSharedPreferences("iv", 0).edit().putString("tvLastCat", id).apply();
        curList = listFor(id);
        int ci = catIndex(id);
        chTitle.setText(ci >= 0 ? catRows.get(ci).name : "Channels");
        chSub.setText(curList.size() + (curList.size() == 1 ? " channel" : " channels"));
        chAdapter.notifyDataSetChanged();
        catAdapter.notifyDataSetChanged();
        status.setVisibility(curList.isEmpty() ? View.VISIBLE : View.GONE);
        if (curList.isEmpty()) status.setText(id.equals("__fav") ? "No favourites yet.\nHold OK on a channel to add it." : id.equals("__rec") ? "Channels you watch show up here." : "No channels in this category.");
        int pi = playingPosInCur();
        chSel = pi >= 0 ? pi : 0;
        chList.scrollToPosition(chSel);
    }

    private int playingPosInCur() {
        if (playingIdx < 0 || playingIdx >= playingList.size()) return -1;
        Ch p = playingList.get(playingIdx);
        if (curCat != null && curCat.equals(playingCat)) return playingIdx;
        for (int i = 0; i < curList.size(); i++) if (curList.get(i) == p) return i;
        return -1;
    }

    // ======================= focus =======================

    private void focusStart() { ui.postDelayed(this::focusChannels, 60); }

    private void focusChannels() {
        if (curList.isEmpty()) { focusCats(); return; }
        int pos = playingPosInCur();
        if (pos >= 0) chSel = pos;
        chSel = Math.max(0, Math.min(chSel, curList.size() - 1));
        col = 2;
        redrawSelection();
    }

    private void focusCats() { col = 1; catSel = Math.max(0, catIndex(curCat)); redrawSelection(); }

    private void focusRow(RecyclerView rv, int pos) {
        RecyclerView.ViewHolder h = rv.findViewHolderForAdapterPosition(pos);
        if (h != null) {
            h.itemView.requestFocus();
            // keep a row of room above/below so you can see where you're going
            LinearLayoutManager lm = (LinearLayoutManager) rv.getLayoutManager();
            int first = lm.findFirstCompletelyVisibleItemPosition(), last = lm.findLastCompletelyVisibleItemPosition();
            if (pos >= last && pos + 1 < rv.getAdapter().getItemCount()) rv.scrollBy(0, h.itemView.getHeight());
            else if (pos <= first && pos > 0) rv.scrollBy(0, -h.itemView.getHeight());
            return;
        }
        rv.scrollToPosition(pos);
        rv.post(() -> { RecyclerView.ViewHolder h2 = rv.findViewHolderForAdapterPosition(pos); if (h2 != null) h2.itemView.requestFocus(); });
    }


    // ======================= remote: handled here, not by Android's focus =======================
    // Some TVs never hand focus to native rows, so this screen keeps its own "where am I" and
    // draws the yellow highlight itself.
    private int col = 2;          // 0 menu, 1 categories, 2 channels
    private int railSel = 1, catSel = 0, chSel = 0;
    private long okDownAt = 0;
    private boolean okLong = false;
    private final Runnable okLongR = () -> { okLong = true; selectLong(); };

    /** Called by MainActivity for every key while this screen is showing. True = used. */
    public boolean handleKey(KeyEvent e) {
        int k = e.getKeyCode();
        boolean down = e.getAction() == KeyEvent.ACTION_DOWN;
        boolean ok = k == KeyEvent.KEYCODE_DPAD_CENTER || k == KeyEvent.KEYCODE_ENTER || k == KeyEvent.KEYCODE_NUMPAD_ENTER || k == KeyEvent.KEYCODE_BUTTON_A;
        if (ok) {
            if (down) {
                if (e.getRepeatCount() == 0) { okLong = false; okDownAt = e.getEventTime(); ui.removeCallbacks(okLongR); ui.postDelayed(okLongR, 600); }
            } else {
                ui.removeCallbacks(okLongR);
                if (!okLong) selectOk();
                okLong = false;
            }
            return true;
        }
        if (!down) return k == KeyEvent.KEYCODE_DPAD_UP || k == KeyEvent.KEYCODE_DPAD_DOWN || k == KeyEvent.KEYCODE_DPAD_LEFT || k == KeyEvent.KEYCODE_DPAD_RIGHT;
        switch (k) {
            case KeyEvent.KEYCODE_DPAD_UP: move(-1); return true;
            case KeyEvent.KEYCODE_DPAD_DOWN: move(1); return true;
            case KeyEvent.KEYCODE_PAGE_UP: case KeyEvent.KEYCODE_CHANNEL_UP: move(-8); return true;
            case KeyEvent.KEYCODE_PAGE_DOWN: case KeyEvent.KEYCODE_CHANNEL_DOWN: move(8); return true;
            case KeyEvent.KEYCODE_DPAD_LEFT: setCol(col - 1); return true;
            case KeyEvent.KEYCODE_DPAD_RIGHT: setCol(col + 1); return true;
            case KeyEvent.KEYCODE_MENU: selectLong(); return true;
        }
        return false;
    }

    private void setCol(int c) {
        c = Math.max(0, Math.min(2, c));
        if (c == 2 && curList.isEmpty()) c = col == 2 ? 2 : 1;
        if (c == col) return;
        if (col == 1 && c == 2) { ui.removeCallbacks(catSwitch); if (catSel < catRows.size()) showCat(catRows.get(catSel).id, false); }
        col = c;
        if (col == 2) { int pp = playingPosInCur(); if (pp >= 0) chSel = pp; chSel = Math.max(0, Math.min(chSel, curList.size() - 1)); }
        if (col == 1) catSel = Math.max(0, catIndex(curCat));
        redrawSelection();
    }

    private void move(int d) {
        if (col == 0) { railSel = Math.max(1, Math.min(rail.getChildCount() - 1, railSel + (d > 0 ? 1 : -1))); redrawRail(); return; }
        if (col == 1) {
            int old = catSel;
            catSel = Math.max(0, Math.min(catRows.size() - 1, catSel + d));
            if (old != catSel) {
                catAdapter.notifyItemChanged(old); catAdapter.notifyItemChanged(catSel); keepVisible(catList, catSel);
                pendingCat = catRows.get(catSel).id; ui.removeCallbacks(catSwitch); ui.postDelayed(catSwitch, 220);
            }
            return;
        }
        if (curList.isEmpty()) return;
        int old = chSel;
        chSel = Math.max(0, Math.min(curList.size() - 1, chSel + d));
        if (old != chSel) { chAdapter.notifyItemChanged(old); chAdapter.notifyItemChanged(chSel); keepVisible(chList, chSel); showInfo(curList.get(chSel)); }
    }

    private void selectOk() {
        if (col == 0) { View v = rail.getChildAt(railSel); if (v != null) v.performClick(); return; }
        if (col == 1) { ui.removeCallbacks(catSwitch); if (catSel < catRows.size()) showCat(catRows.get(catSel).id, false); setCol(2); return; }
        play(chSel);
    }

    private void selectLong() { if (col == 2) longPress(chSel); }

    /** Keep the highlighted row in the middle part of the list. */
    private void keepVisible(RecyclerView rv, int pos) {
        LinearLayoutManager lm = (LinearLayoutManager) rv.getLayoutManager();
        int first = lm.findFirstCompletelyVisibleItemPosition(), last = lm.findLastCompletelyVisibleItemPosition();
        if (first == RecyclerView.NO_POSITION || pos <= first + 1 || pos >= last - 1) {
            View any = lm.getChildCount() > 0 ? lm.getChildAt(0) : null;
            int rowH = any != null ? any.getHeight() : dp(52);
            lm.scrollToPositionWithOffset(pos, Math.max(0, rv.getHeight() / 2 - rowH / 2));
        }
    }

    private void redrawRail() {
        for (int i = 1; i < rail.getChildCount(); i++) {
            TextView t = (TextView) rail.getChildAt(i);
            boolean on = col == 0 && i == railSel, here = i == 1;
            t.setBackground(on ? ring(dp(10)) : here ? round(blend(TEXT, BG, 0.10f), dp(10)) : new ColorDrawable(Color.TRANSPARENT));
            t.setTextColor(here ? ACCENT : TEXT);
        }
    }

    private void redrawSelection() {
        redrawRail();
        catAdapter.notifyDataSetChanged();
        chAdapter.notifyDataSetChanged();
        if (col == 1) keepVisible(catList, catSel);
        if (col == 2 && !curList.isEmpty()) { keepVisible(chList, chSel); showInfo(curList.get(chSel)); }
    }



    // ======================= playing =======================

    private void play(int pos) {
        if (pos < 0 || pos >= curList.size()) return;
        NativePlayerPlugin p = player();
        if (p == null) return;
        Ch c = curList.get(pos);
        boolean sameList = p.hostIsOpen() && curCat.equals(playingCat);
        if (sameList && pos == playingIdx) { p.hostSetFull(true); return; }   // OK again: full screen
        if (sameList) p.hostPlay(pos);
        else {
            JSONArray items = new JSONArray();
            try {
                for (Ch x : curList) items.put(new JSONObject().put("url", liveUrl(x.id)).put("title", x.name).put("id", x.id));
            } catch (Exception ignored) { }
            previewHint.setVisibility(View.GONE);
            p.host = this;
            p.hostOpen(items, pos, previewRect());
            playingCat = curCat;
            playingList = new ArrayList<>(curList);
        }
        setPlaying(pos);
        addRecent(c.id);
    }

    private void setPlaying(int idx) {
        int old = playingPosInCur();
        playingIdx = idx;
        int now = playingPosInCur();
        if (old >= 0) chAdapter.notifyItemChanged(old);
        if (now >= 0) chAdapter.notifyItemChanged(now);
        if (idx >= 0 && idx < playingList.size()) showInfo(playingList.get(idx));
    }

    private void addRecent(String id) {
        recent.remove(id);
        recent.add(0, id);
        while (recent.size() > 40) recent.remove(recent.size() - 1);
        JSObject d = new JSObject(); d.put("list", new JSArray(recent)); notifyListeners("recent", d);
    }

    private void toggleFav(Ch c) {
        if (fav.contains(c.id)) fav.remove(c.id); else fav.add(c.id);
        JSObject d = new JSObject(); d.put("live", new JSArray(new ArrayList<>(fav))); notifyListeners("fav", d);
        int fi = catIndex("__fav");
        if (fi >= 0) { catRows.get(fi).count = fav.size(); catAdapter.notifyItemChanged(fi); }
        if ("__fav".equals(curCat)) showCat("__fav", true); else chAdapter.notifyDataSetChanged();
    }

    private void longPress(int pos) {
        if (pos < 0 || pos >= curList.size()) return;
        Ch c = curList.get(pos);
        NativePlayerPlugin p = player();
        boolean playing = p != null && p.hostIsOpen() && pos == playingPosInCur();
        ArrayList<String> opts = new ArrayList<>();
        opts.add(playing ? "Full screen" : "Play full screen");
        opts.add(fav.contains(c.id) ? "Remove from favourites" : "Add to favourites");
        if (playing) { opts.add("Player options (aspect, quality, sound…)"); opts.add("Stop playing"); }
        new AlertDialog.Builder(getActivity()).setTitle(c.name).setItems(opts.toArray(new String[0]), (d, w) -> {
            String o = opts.get(w);
            if (o.endsWith("ull screen")) { if (!playing) play(pos); NativePlayerPlugin pp = player(); if (pp != null) pp.hostSetFull(true); }
            else if (o.contains("favourites")) toggleFav(c);
            else if (o.startsWith("Player options")) { NativePlayerPlugin pp = player(); if (pp != null) pp.hostOptions(); }
            else if (o.startsWith("Stop")) { NativePlayerPlugin pp = player(); if (pp != null) pp.hostClose(); }
        }).show();
    }

    // ---------- what's on ----------
    static class Epg { String now = "", desc = "", next = ""; long a, b, na, nb; boolean none; }
    private final HashMap<String, Epg> guide = new HashMap<>();
    private final HashSet<String> asking = new HashSet<>();
    private Ch infoFor = null;
    private final Runnable infoLoad = () -> { if (infoFor != null) askGuide(infoFor.id); };

    private void showInfoBlank() {
        infoName.setText("");
        infoNowLbl.setVisibility(View.GONE); infoNextLbl.setVisibility(View.GONE); infoBar.setVisibility(View.GONE);
        infoNow.setText(""); infoTime.setText(""); infoDesc.setText(""); infoNext.setText("");
    }

    private void showInfo(Ch c) {
        infoFor = c;
        infoName.setText(c.name);
        Epg g = guide.get(c.id);
        if (g == null) {
            infoNowLbl.setVisibility(View.GONE); infoNextLbl.setVisibility(View.GONE); infoBar.setVisibility(View.GONE);
            infoNow.setText(""); infoTime.setText(""); infoDesc.setText(""); infoNext.setText("");
            ui.removeCallbacks(infoLoad);
            ui.postDelayed(infoLoad, 300);   // only ask once you stop on a channel
            return;
        }
        if (g.none) {
            infoNowLbl.setVisibility(View.GONE); infoNextLbl.setVisibility(View.GONE); infoBar.setVisibility(View.GONE);
            infoNow.setText(""); infoTime.setText("No guide information for this channel"); infoDesc.setText(""); infoNext.setText("");
            return;
        }
        infoNowLbl.setVisibility(g.now.isEmpty() ? View.GONE : View.VISIBLE);
        infoBar.setVisibility(g.now.isEmpty() ? View.GONE : View.VISIBLE);
        infoNow.setText(g.now);
        infoTime.setText(g.now.isEmpty() ? "" : hm(g.a) + " – " + hm(g.b) + "   ·   " + Math.max(0, (g.b - System.currentTimeMillis() / 1000) / 60) + " min left");
        setBar(infoBar, pct(g), ACCENT);
        infoDesc.setText(g.desc);
        infoNextLbl.setVisibility(g.next.isEmpty() ? View.GONE : View.VISIBLE);
        infoNext.setText(g.next.isEmpty() ? "" : hm(g.na) + "   " + g.next);
    }

    private static int pct(Epg g) {
        long t = System.currentTimeMillis() / 1000;
        return g.b > g.a ? (int) (100 * (t - g.a) / (g.b - g.a)) : 0;
    }

    private static String b64(String s) {
        if (s == null) return "";
        try { return new String(Base64.decode(s, Base64.DEFAULT), "UTF-8"); } catch (Exception e) { return s; }
    }

    private static String hm(long t) {
        java.text.SimpleDateFormat f = new java.text.SimpleDateFormat("h:mm a", java.util.Locale.getDefault());
        return f.format(new java.util.Date(t * 1000));
    }

    /** Ask the provider what's on for one channel (once; answers are kept). */
    private void askGuide(String id) {
        if (guide.containsKey(id) || asking.contains(id)) return;
        asking.add(id);
        io.execute(() -> {
            Epg g = new Epg();
            try {
                HttpURLConnection h = (HttpURLConnection) new URL(apiUrl("get_short_epg") + "&stream_id=" + id + "&limit=3").openConnection();
                h.setConnectTimeout(8000); h.setReadTimeout(10000);
                h.setRequestProperty("User-Agent", "IslandView/1.0 (Linux; Android)");
                StringBuilder sb = new StringBuilder();
                try (InputStreamReader r = new InputStreamReader(h.getInputStream(), "UTF-8")) { char[] b = new char[8192]; int n; while ((n = r.read(b)) > 0) sb.append(b, 0, n); }
                JSONArray l = new JSONObject(sb.toString()).optJSONArray("epg_listings");
                long t = System.currentTimeMillis() / 1000;
                if (l != null) for (int i = 0; i < l.length(); i++) {
                    JSONObject p = l.getJSONObject(i);
                    long a = p.optLong("start_timestamp", 0), b = p.optLong("stop_timestamp", 0);
                    if (b <= t) continue;
                    if (a <= t && g.now.isEmpty()) { g.now = b64(p.optString("title")); g.desc = b64(p.optString("description")); g.a = a; g.b = b; }
                    else if (g.next.isEmpty()) { g.next = b64(p.optString("title")); g.na = a; g.nb = b; }
                }
            } catch (Exception ignored) { }
            g.none = g.now.isEmpty() && g.next.isEmpty();
            ui.post(() -> {
                asking.remove(id);
                guide.put(id, g);
                if (infoFor != null && infoFor.id.equals(id)) showInfo(infoFor);
                LinearLayoutManager lm = (LinearLayoutManager) chList.getLayoutManager();
                int f = lm.findFirstVisibleItemPosition(), la = lm.findLastVisibleItemPosition();
                for (int i = Math.max(0, f); i <= la && i < curList.size(); i++) if (curList.get(i).id.equals(id)) chAdapter.notifyItemChanged(i);
            });
        });
    }

    /** What's on for the channels you can see, asked once the list stops moving. */
    private final Runnable rowGuide = () -> {
        LinearLayoutManager lm = (LinearLayoutManager) chList.getLayoutManager();
        int f = lm.findFirstVisibleItemPosition(), la = lm.findLastVisibleItemPosition();
        if (f < 0) return;
        for (int i = f; i <= la && i < curList.size(); i++) askGuide(curList.get(i).id);
    };
    private void askRowGuide() { ui.removeCallbacks(rowGuide); ui.postDelayed(rowGuide, 450); }

    // ======================= player events =======================

    @Override public void onZap(int index) { setPlaying(index); if (index >= 0 && index < playingList.size()) addRecent(playingList.get(index).id); }

    @Override public void onFullscreen(boolean full) {
        if (root == null) return;
        root.setVisibility(full ? View.INVISIBLE : View.VISIBLE);   // nothing drawn behind the picture in full screen
        if (!full) {
            if (curCat != null && !curCat.equals(playingCat) && playingCat != null) showCat(playingCat, false);
            ui.postDelayed(this::focusChannels, 80);
        }
    }

    @Override public void onChannelsKey() { col = 2;  NativePlayerPlugin p = player(); if (p != null) p.hostSetFull(false); }

    @Override public void onClosed() {
        int old = playingPosInCur();
        playingIdx = -1;
        playingCat = null;
        if (old >= 0) chAdapter.notifyItemChanged(old);
        if (previewHint != null) previewHint.setVisibility(View.VISIBLE);
        if (root != null && showing) { root.setVisibility(View.VISIBLE); ui.postDelayed(this::focusChannels, 80); }
    }

    // ======================= lists =======================

    private String pendingCat = null;
    private final Runnable catSwitch = () -> { if (pendingCat != null) showCat(pendingCat, false); };

    class CatHolder extends RecyclerView.ViewHolder {
        final LinearLayout row; final TextView name, count;
        CatHolder(LinearLayout r, TextView n, TextView c) { super(r); row = r; name = n; count = c; }
    }

    class CatAdapter extends RecyclerView.Adapter<CatHolder> {
        @NonNull @Override public CatHolder onCreateViewHolder(@NonNull ViewGroup parent, int type) {
            LinearLayout row = new LinearLayout(parent.getContext());
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(12), dp(10), dp(10), dp(10));
            TextView name = text(15, TEXT, true);
            TextView count = text(12, MUTED, true);
            count.setPadding(dp(8), dp(1), dp(8), dp(1));
            row.addView(name, new LinearLayout.LayoutParams(0, -2, 1));
            row.addView(count);
            RecyclerView.LayoutParams lp = new RecyclerView.LayoutParams(-1, -2);
            lp.bottomMargin = dp(3);
            row.setLayoutParams(lp);
            return new CatHolder(row, name, count);
        }

        @Override public void onBindViewHolder(@NonNull CatHolder h, int pos) {
            Cat c = catRows.get(pos);
            boolean hl = col == 1 && pos == catSel, here = c.id.equals(curCat);
            h.name.setText(c.name);
            h.count.setText(String.valueOf(c.count));
            h.row.setBackground(hl ? ring(dp(10)) : here ? picked() : new ColorDrawable(Color.TRANSPARENT));
            h.name.setTextColor(TEXT);
            h.count.setTextColor(MUTED);
            h.count.setBackground(null);
            h.row.setOnClickListener(v -> { int p = h.getBindingAdapterPosition(); if (p < 0) return; col = 1; catSel = p; showCat(catRows.get(p).id, false); setCol(2); });
        }

        @Override public int getItemCount() { return catRows.size(); }
    }

    class ChHolder extends RecyclerView.ViewHolder {
        final LinearLayout row, bar; final View mark; final TextView num, name, now, star; final ImageView logo;
        ChHolder(LinearLayout r, View m, TextView nu, ImageView l, TextView na, TextView no, LinearLayout b, TextView st) {
            super(r); row = r; mark = m; num = nu; logo = l; name = na; now = no; bar = b; star = st;
        }
    }

    class ChAdapter extends RecyclerView.Adapter<ChHolder> {
        @NonNull @Override public ChHolder onCreateViewHolder(@NonNull ViewGroup parent, int type) {
            android.app.Activity a = getActivity();
            LinearLayout row = new LinearLayout(a);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(0, dp(7), dp(12), dp(7));
            View mark = new View(a);
            LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(dp(4), dp(40));
            row.addView(mark, mlp);
            TextView num = text(13, MUTED, true);
            num.setGravity(Gravity.END);
            row.addView(num, new LinearLayout.LayoutParams(dp(42), -2));
            ImageView logo = new ImageView(a);
            logo.setScaleType(ImageView.ScaleType.FIT_CENTER);
            logo.setPadding(dp(4), dp(4), dp(4), dp(4));
            LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(dp(76), dp(46));
            llp.setMargins(dp(10), 0, dp(12), 0);
            row.addView(logo, llp);
            LinearLayout mid = new LinearLayout(a);
            mid.setOrientation(LinearLayout.VERTICAL);
            TextView name = text(16, TEXT, true);
            mid.addView(name);
            TextView now = text(13, MUTED, false);
            now.setPadding(0, dp(1), 0, dp(4));
            mid.addView(now);
            LinearLayout bar = bar(a);
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(-1, dp(3));
            blp.rightMargin = dp(120);
            mid.addView(bar, blp);
            row.addView(mid, new LinearLayout.LayoutParams(0, -2, 1));
            TextView star = text(16, ACCENT, false);
            row.addView(star);
            RecyclerView.LayoutParams lp = new RecyclerView.LayoutParams(-1, -2);
            lp.bottomMargin = dp(2);
            row.setLayoutParams(lp);
            return new ChHolder(row, mark, num, logo, name, now, bar, star);
        }

        @Override public void onBindViewHolder(@NonNull ChHolder h, int pos) {
            Ch c = curList.get(pos);
            boolean hl = col == 2 && pos == chSel, playing = pos == playingPosInCur();
            if (hl) h.row.setBackground(ring(dp(10)));
            else {
                GradientDrawable line = new GradientDrawable(); line.setColor(blend(LINE, BG, 0.45f));
                android.graphics.drawable.LayerDrawable d = new android.graphics.drawable.LayerDrawable(new android.graphics.drawable.Drawable[]{line});
                d.setLayerHeight(0, dp(1)); d.setLayerGravity(0, Gravity.BOTTOM | Gravity.FILL_HORIZONTAL);
                h.row.setBackground(d);
            }
            h.mark.setBackground(playing ? round(PLAYING, dp(2)) : null);
            h.num.setText(c.num == null || c.num.isEmpty() ? String.valueOf(pos + 1) : c.num);
            h.num.setTextColor(MUTED);
            h.logo.setBackground(round(blend(0xFF000000, BG, 0.45f), dp(8)));
            if (c.icon != null && c.icon.startsWith("http")) Glide.with(h.logo).load(c.icon).override(dp(76), dp(46)).fitCenter().into(h.logo);
            else { Glide.with(h.logo).clear(h.logo); h.logo.setImageDrawable(null); }
            h.name.setText(playing ? "▶  " + c.name : c.name);
            h.name.setTextColor(playing ? PLAYING : TEXT);
            Epg g = guide.get(c.id);
            if (g != null && !g.now.isEmpty()) {
                h.now.setText(hm(g.a) + "  " + g.now);
                h.bar.setVisibility(View.VISIBLE);
                setBar(h.bar, pct(g), ACCENT);
                h.bar.setBackground(round(blend(LINE, BG, 0.6f), dp(2)));
            } else {
                h.now.setText(g != null && g.none ? "" : " ");
                h.bar.setVisibility(View.INVISIBLE);
                if (g == null) askRowGuide();
            }
            h.now.setTextColor(MUTED);
            h.star.setText(fav.contains(c.id) ? "★" : "");
            h.star.setTextColor(ACCENT);
            h.row.setOnClickListener(v -> { int p = h.getBindingAdapterPosition(); if (p < 0) return; col = 2; chSel = p; redrawSelection(); play(p); });
            h.row.setOnLongClickListener(v -> { longPress(h.getBindingAdapterPosition()); return true; });
        }

        @Override public int getItemCount() { return curList.size(); }
    }
}
