package com.fabianlewis.islandview;

import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.zip.GZIPInputStream;

/**
 * Downloads the provider's big lists (channels, movies, series) straight to a file on the device.
 * The page then reads the file locally, which is much faster than passing megabytes through the
 * app bridge, and the saved copy lets the app open instantly next time.
 */
@CapacitorPlugin(name = "FastFetch")
public class FastFetchPlugin extends Plugin {

    private File dir() {
        File d = new File(getContext().getFilesDir(), "lists");
        d.mkdirs();
        return d;
    }

    private static String safe(String name) {
        return name == null ? "list.json" : name.replaceAll("[^A-Za-z0-9_.-]", "_");
    }

    /** Saved copy, if any: path and age in milliseconds. */
    @PluginMethod
    public void cached(PluginCall call) {
        File f = new File(dir(), safe(call.getString("name")));
        JSObject r = new JSObject();
        if (f.exists() && f.length() > 2) {
            r.put("path", f.getAbsolutePath());
            r.put("ageMs", System.currentTimeMillis() - f.lastModified());
            r.put("size", f.length());
        }
        call.resolve(r);
    }

    /** Download url to a file (replacing the saved copy only when the download completes). */
    @PluginMethod
    public void toFile(PluginCall call) {
        final String link = call.getString("url");
        final String name = safe(call.getString("name"));
        if (link == null) { call.reject("No address"); return; }
        new Thread(() -> {
            Exception last = null;
            for (int attempt = 0; attempt < 3; attempt++) {   // a couple of retries for flaky connections
                try {
                    File out = new File(dir(), name), tmp = new File(dir(), name + ".part");
                    download(link, tmp);
                    if (tmp.length() < 2) throw new Exception("Empty reply from server");
                    if (out.exists()) out.delete();
                    if (!tmp.renameTo(out)) throw new Exception("Could not save list");
                    JSObject r = new JSObject();
                    r.put("path", out.getAbsolutePath());
                    r.put("size", out.length());
                    r.put("ageMs", 0);
                    call.resolve(r);
                    return;
                } catch (Exception e) {
                    last = e;
                    try { Thread.sleep(1500L * (attempt + 1)); } catch (InterruptedException ie) { break; }
                }
            }
            call.reject(last == null || last.getMessage() == null ? "Download failed" : last.getMessage());
        }).start();
    }

    @PluginMethod
    public void clear(PluginCall call) {
        File[] fs = dir().listFiles();
        if (fs != null) for (File f : fs) f.delete();
        call.resolve();
    }

    private void download(String link, File out) throws Exception {
        String current = link;
        HttpURLConnection c = null;
        for (int hop = 0; hop < 6; hop++) {
            c = (HttpURLConnection) new URL(current).openConnection();
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(20000);
            c.setReadTimeout(120000);   // big catalogues can take a while
            c.setRequestProperty("User-Agent", "IslandView/1.0 (Linux; Android)");
            c.setRequestProperty("Accept-Encoding", "gzip");
            int code = c.getResponseCode();
            if (code >= 300 && code < 400 && c.getHeaderField("Location") != null) {
                current = new URL(new URL(current), c.getHeaderField("Location")).toString();
                c.disconnect();
                continue;
            }
            if (code != 200) { c.disconnect(); throw new Exception("Server replied " + code); }
            break;
        }
        InputStream raw = c.getInputStream();
        InputStream in = "gzip".equalsIgnoreCase(c.getContentEncoding()) ? new GZIPInputStream(raw) : raw;
        try (FileOutputStream fo = new FileOutputStream(out)) {
            byte[] buf = new byte[128 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) fo.write(buf, 0, n);
        } finally {
            try { in.close(); } catch (Exception ignored) { }
            c.disconnect();
        }
    }
}
