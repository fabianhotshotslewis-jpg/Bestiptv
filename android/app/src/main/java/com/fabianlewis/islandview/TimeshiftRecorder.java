package com.fabianlewis.islandview;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayDeque;
import java.util.Locale;

/**
 * Rewind buffer for live TV.
 * Owns the single connection to the provider, reads the channel's MPEG-TS stream and cuts it
 * into short segment files on the phone, listed in a local HLS playlist. The player plays that
 * playlist, so it can pause, rewind and jump back to live within the kept window, without a
 * second connection to the provider.
 */
class TimeshiftRecorder {
    interface Listener {
        void onReady(String playlistUri);   // first segment written: start playing
        void onFailed(String why);           // could not record this channel
    }

    private static final int TARGET = 4;            // EXT-X-TARGETDURATION, seconds
    private static final double MIN_CUT = 1.8;      // cut at the first keyframe after this
    private static final double MAX_CUT = 3.9;      // always cut by this (must stay under TARGET)
    private static final long KEEP_FREE = 400L * 1024 * 1024;   // leave this much free space on the phone

    private final String url;
    private final File dir;
    private final double windowSec;
    private final Listener listener;
    private final String userAgent;
    private volatile boolean stopped = false;
    private Thread thread;

    private static class Seg { long seq; double dur; boolean disc; File file; }
    private final ArrayDeque<Seg> segs = new ArrayDeque<>();
    private long nextSeq = 0, discSeq = 0;
    private boolean pendingDisc = false, readySent = false;

    // MPEG-TS state
    private int pmtPid = -1, videoPid = -1, audioPid = -1, videoType = 0;
    private byte[] patPkt, pmtPkt;
    private OutputStream out;
    private File curFile;
    private long curStartPts = -1, lastPts = -1, curStartWall = 0;
    private boolean curHasData = false;

    TimeshiftRecorder(String url, File dir, int minutes, String userAgent, Listener l) {
        this.url = url;
        this.dir = dir;
        this.windowSec = Math.max(5, minutes) * 60.0;
        this.userAgent = userAgent;
        this.listener = l;
    }

    String playlistUri() { return android.net.Uri.fromFile(new File(dir, "live.m3u8")).toString(); }

    void start() {
        wipe();
        dir.mkdirs();
        thread = new Thread(this::run, "IslandView-rewind");
        thread.setDaemon(true);
        thread.start();
    }

    void stop() {
        stopped = true;
        if (thread != null) thread.interrupt();
        new Thread(() -> { try { Thread.sleep(800); } catch (InterruptedException ignored) { } wipe(); }).start();
    }

    private void wipe() {
        File[] fs = dir.listFiles();
        if (fs != null) for (File f : fs) f.delete();
    }

    // ---------------- download loop ----------------

    private void run() {
        int fails = 0;
        byte[] buf = new byte[188 * 512];
        byte[] pkt = new byte[188];
        while (!stopped) {
            HttpURLConnection c = null;
            try {
                c = open(url);
                InputStream in = c.getInputStream();
                int have = 0;   // bytes of a partial packet held in pkt
                boolean synced = false;
                int n;
                while (!stopped && (n = in.read(buf)) > 0) {
                    fails = 0;
                    int i = 0;
                    while (i < n) {
                        if (!synced) {   // find the 0x47 sync byte at the start of a packet
                            if (buf[i] != 0x47) { i++; continue; }
                            synced = true;
                            have = 0;
                        }
                        int take = Math.min(188 - have, n - i);
                        System.arraycopy(buf, i, pkt, have, take);
                        have += take;
                        i += take;
                        if (have == 188) {
                            have = 0;
                            if (pkt[0] != 0x47) { synced = false; continue; }
                            packet(pkt);
                        }
                    }
                }
                if (stopped) break;
                throw new IOException("Stream ended");
            } catch (Exception e) {
                if (stopped) break;
                fails++;
                if (!readySent && fails >= 3) { stopped = true; closeSeg(false); listener.onFailed(e.getMessage() == null ? "error" : e.getMessage()); break; }
                // connection dropped: finish the current piece and mark a break in the stream
                closeSeg(true);
                pendingDisc = readySent;
                pmtPid = -1; videoPid = -1; audioPid = -1; patPkt = null; pmtPkt = null;
                // provider closed a working connection (normal): reconnect at once; real failures back off
                if (fails > 1) try { Thread.sleep(Math.min(5000, 1000L * (fails - 1))); } catch (InterruptedException ie) { break; }
            } finally {
                if (c != null) try { c.disconnect(); } catch (Exception ignored) { }
            }
        }
        closeSeg(false);
    }

    private HttpURLConnection open(String u) throws IOException {
        for (int hop = 0; hop < 6; hop++) {
            HttpURLConnection c = (HttpURLConnection) new URL(u).openConnection();
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(15000);
            c.setReadTimeout(20000);
            c.setRequestProperty("User-Agent", userAgent);
            int code = c.getResponseCode();
            if (code >= 300 && code < 400) {
                String loc = c.getHeaderField("Location");
                c.disconnect();
                if (loc == null) throw new IOException("Redirect without location");
                u = new URL(new URL(u), loc).toString();
                continue;
            }
            if (code != 200) { c.disconnect(); throw new IOException("HTTP " + code); }
            return c;
        }
        throw new IOException("Too many redirects");
    }

    // ---------------- MPEG-TS parsing ----------------

    private void packet(byte[] p) throws IOException {
        int pid = ((p[1] & 0x1f) << 8) | (p[2] & 0xff);
        boolean pusi = (p[1] & 0x40) != 0;
        int afc = (p[3] >> 4) & 3;
        int off = 4;
        boolean rai = false;
        if ((afc & 2) != 0) {
            int al = p[4] & 0xff;
            if (al > 0) rai = (p[5] & 0x40) != 0;
            off = 5 + al;
        }
        boolean hasPayload = (afc & 1) != 0 && off < 188;

        if (pid == 0 && pusi && hasPayload) { patPkt = p.clone(); parsePat(p, off); }
        else if (pid == pmtPid && pusi && hasPayload) { pmtPkt = p.clone(); parsePmt(p, off); }

        int mainPid = videoPid >= 0 ? videoPid : audioPid;
        if (pid == mainPid && pusi && hasPayload) {
            long pts = pesPts(p, off);
            if (pts >= 0) {
                boolean key = videoPid < 0 || rai || isKeyframe(p, off);
                double len = curStartPts < 0 ? 0 : ptsDiff(pts, curStartPts);
                if (out == null) {
                    if (key || videoPid < 0) openSeg(pts);
                } else if ((key && len >= MIN_CUT) || len >= MAX_CUT || len < 0) {
                    if (len > 0) lastPts = pts;   // this piece ends where the next one starts
                    closeSeg(false);
                    openSeg(pts);
                }
                lastPts = pts;
            }
        }
        if (out != null && pid != 0 && pid != pmtPid) { out.write(p); curHasData = true; }
    }

    private void parsePat(byte[] p, int off) {
        int ptr = off + 1 + (p[off] & 0xff);
        if (ptr + 8 >= 188) return;
        int secLen = ((p[ptr + 1] & 0x0f) << 8) | (p[ptr + 2] & 0xff);
        int end = Math.min(188 - 4, ptr + 3 + secLen - 4);
        for (int i = ptr + 8; i + 4 <= end; i += 4) {
            int prog = ((p[i] & 0xff) << 8) | (p[i + 1] & 0xff);
            int pid = ((p[i + 2] & 0x1f) << 8) | (p[i + 3] & 0xff);
            if (prog != 0) { pmtPid = pid; return; }
        }
    }

    private void parsePmt(byte[] p, int off) {
        int ptr = off + 1 + (p[off] & 0xff);
        if (ptr + 12 >= 188) return;
        int secLen = ((p[ptr + 1] & 0x0f) << 8) | (p[ptr + 2] & 0xff);
        int end = Math.min(188 - 4, ptr + 3 + secLen - 4);
        int infoLen = ((p[ptr + 10] & 0x0f) << 8) | (p[ptr + 11] & 0xff);
        int v = -1, a = -1, vt = 0;
        for (int i = ptr + 12 + infoLen; i + 5 <= end; ) {
            int type = p[i] & 0xff;
            int pid = ((p[i + 1] & 0x1f) << 8) | (p[i + 2] & 0xff);
            int esLen = ((p[i + 3] & 0x0f) << 8) | (p[i + 4] & 0xff);
            if (v < 0 && (type == 0x1b || type == 0x24 || type == 0x02 || type == 0x01 || type == 0x10)) { v = pid; vt = type; }
            else if (a < 0 && (type == 0x03 || type == 0x04 || type == 0x0f || type == 0x11 || type == 0x81 || type == 0x87)) a = pid;
            i += 5 + esLen;
        }
        if (v >= 0 || a >= 0) { videoPid = v; audioPid = a; videoType = vt; }
    }

    private static long pesPts(byte[] p, int off) {
        if (off + 14 > 188 || p[off] != 0 || p[off + 1] != 0 || p[off + 2] != 1) return -1;
        if ((p[off + 7] & 0x80) == 0) return -1;
        int b = off + 9;
        return (((long) (p[b] & 0x0e)) << 29) | ((long) (p[b + 1] & 0xff) << 22) | ((long) (p[b + 2] & 0xfe) << 14)
                | ((long) (p[b + 3] & 0xff) << 7) | ((long) (p[b + 4] & 0xfe) >> 1);
    }

    private boolean isKeyframe(byte[] p, int off) {
        int start = off + 9 + (p[off + 8] & 0xff);
        for (int i = start; i + 3 < 188; i++) {
            if (p[i] == 0 && p[i + 1] == 0 && p[i + 2] == 1) {
                int h = p[i + 3] & 0xff;
                if (videoType == 0x24) { int t = (h >> 1) & 0x3f; if ((t >= 16 && t <= 21) || t == 32 || t == 33) return true; }
                else if (videoType == 0x1b) { int t = h & 0x1f; if (t == 5 || t == 7) return true; }
                else if (h == 0xb3) return true;   // MPEG-2 sequence header
            }
        }
        return false;
    }

    private static double ptsDiff(long a, long b) {
        long d = a - b;
        if (d < -(1L << 32)) d += (1L << 33);   // 33-bit clock wrapped
        return d / 90000.0;
    }

    // ---------------- segments and playlist ----------------

    private void openSeg(long pts) throws IOException {
        curFile = new File(dir, "s" + nextSeq + ".ts");
        out = new BufferedOutputStream(new FileOutputStream(curFile), 256 * 1024);
        if (patPkt != null) out.write(patPkt);   // every piece starts with the tables, so it plays on its own
        if (pmtPkt != null) out.write(pmtPkt);
        curStartPts = pts;
        curStartWall = System.currentTimeMillis();
        curHasData = false;
    }

    private void closeSeg(boolean broken) {
        if (out == null) return;
        try { out.close(); } catch (IOException ignored) { }
        out = null;
        double dur = lastPts >= 0 && curStartPts >= 0 ? ptsDiff(lastPts, curStartPts) : 0;
        double wall = (System.currentTimeMillis() - curStartWall) / 1000.0;
        if (dur <= 0.05 || dur > TARGET + 4) dur = Math.min(wall, TARGET);
        if (!curHasData || dur < 0.3) { curFile.delete(); curStartPts = -1; return; }
        Seg s = new Seg();
        s.seq = nextSeq++;
        s.dur = Math.min(dur, TARGET);
        s.disc = pendingDisc;
        s.file = curFile;
        pendingDisc = false;
        synchronized (segs) {
            segs.add(s);
            trim();
            writePlaylist();
        }
        curStartPts = -1;
        if (!readySent && segs.size() >= 2) { readySent = true; listener.onReady(playlistUri()); }
    }

    private void trim() {
        double total = 0;
        for (Seg s : segs) total += s.dur;
        long free = dir.getUsableSpace();
        while (segs.size() > 3 && (total > windowSec || free < KEEP_FREE)) {
            Seg s = segs.pollFirst();
            if (s == null) break;
            total -= s.dur;
            long len = s.file.length();
            s.file.delete();
            free += len;
            if (s.disc) discSeq++;
        }
    }

    private void writePlaylist() {
        if (segs.isEmpty()) return;
        StringBuilder b = new StringBuilder("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:" + TARGET + "\n");
        b.append("#EXT-X-MEDIA-SEQUENCE:").append(segs.peekFirst().seq).append('\n');
        b.append("#EXT-X-DISCONTINUITY-SEQUENCE:").append(discSeq).append('\n');
        for (Seg s : segs) {
            if (s.disc) b.append("#EXT-X-DISCONTINUITY\n");
            b.append(String.format(Locale.US, "#EXTINF:%.3f,\n", s.dur)).append(s.file.getName()).append('\n');
        }
        File tmp = new File(dir, "live.m3u8.tmp");
        try (FileOutputStream f = new FileOutputStream(tmp)) {
            f.write(b.toString().getBytes("UTF-8"));
        } catch (IOException e) { return; }
        tmp.renameTo(new File(dir, "live.m3u8"));
    }
}
