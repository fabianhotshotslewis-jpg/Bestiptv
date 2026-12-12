package com.fabianlewis.islandview;

import android.app.PendingIntent;
import android.content.Context;
import android.content.pm.PackageInstaller;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;


import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

import java.io.File;
import java.io.FileInputStream;
import java.io.OutputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/** Downloads a new IslandView APK and hands it to Android's installer. */
@CapacitorPlugin(name = "AppUpdater")
public class AppUpdaterPlugin extends Plugin {

    @PluginMethod
    public void install(PluginCall call) {
        final String url = call.getString("url");
        if (url == null) { call.reject("No download link"); return; }
        final Context ctx = getContext();
        new Thread(() -> {
            try {
                // Android 8+: the person must allow IslandView to install updates (one time)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !ctx.getPackageManager().canRequestPackageInstalls()) {
                    Intent s = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + ctx.getPackageName()));
                    s.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    ctx.startActivity(s);
                    JSObject r = new JSObject();
                    r.put("needsPermission", true);
                    call.resolve(r);
                    return;
                }
                File dir = new File(ctx.getCacheDir(), "updates");
                dir.mkdirs();
                File apk = new File(dir, "IslandView-update.apk");
                download(url, apk);
                installApk(ctx, apk);
                call.resolve(new JSObject());
            } catch (Exception e) {
                call.reject(e.getMessage() == null ? "Download failed" : e.getMessage());
            }
        }).start();
    }

    @Override
    public void load() {
        InstallResultReceiver.plugin = this;
    }

    /** Hand the APK to Android's installer; it shows the "Update this app?" screen. */
    private void installApk(Context ctx, File apk) throws Exception {
        PackageInstaller pi = ctx.getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        params.setAppPackageName(ctx.getPackageName());
        if (Build.VERSION.SDK_INT >= 31) params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED);
        int id = pi.createSession(params);
        try (PackageInstaller.Session session = pi.openSession(id)) {
            try (OutputStream o = session.openWrite("islandview", 0, apk.length()); FileInputStream in = new FileInputStream(apk)) {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) o.write(buf, 0, n);
                session.fsync(o);
            }
            Intent cb = new Intent(ctx, InstallResultReceiver.class);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
            PendingIntent sender = PendingIntent.getBroadcast(ctx, id, cb, flags);
            session.commit(sender.getIntentSender());
        }
    }

    void report(int status, String message) {
        JSObject d = new JSObject();
        d.put("code", status);
        d.put("ok", status == PackageInstaller.STATUS_SUCCESS);
        d.put("waiting", status == PackageInstaller.STATUS_PENDING_USER_ACTION);
        if (message != null) d.put("message", message);
        notifyListeners("status", d);
    }

    private void download(String link, File out) throws Exception {
        String current = link;
        HttpURLConnection c = null;
        for (int hop = 0; hop < 6; hop++) {   // GitHub sends downloads through a redirect
            c = (HttpURLConnection) new URL(current).openConnection();
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(20000);
            c.setReadTimeout(30000);
            c.setRequestProperty("User-Agent", "IslandView-Updater");
            int code = c.getResponseCode();
            if (code >= 300 && code < 400) {
                current = new URL(new URL(current), c.getHeaderField("Location")).toString();
                c.disconnect();
                continue;
            }
            if (code != 200) throw new Exception("Download failed (" + code + ")");
            break;
        }
        long total = c.getContentLengthLong(), done = 0;
        int lastPct = -1;
        try (InputStream in = c.getInputStream(); FileOutputStream fo = new FileOutputStream(out)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                fo.write(buf, 0, n);
                done += n;
                if (total > 0) {
                    int pct = (int) (done * 100 / total);
                    if (pct != lastPct && pct % 5 == 0) {
                        lastPct = pct;
                        JSObject p = new JSObject();
                        p.put("percent", pct);
                        notifyListeners("progress", p);
                    }
                }
            }
        } finally {
            c.disconnect();
        }
    }
}
