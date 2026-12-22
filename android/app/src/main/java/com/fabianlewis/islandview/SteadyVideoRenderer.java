package com.fabianlewis.islandview;

import androidx.annotation.OptIn;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer;

/**
 * Smoother picture on TVs whose video chip reports timing unevenly.
 * The standard player throws away any frame more than 30 ms behind the sound, so on those TVs
 * most frames get thrown away and the picture judders. Here a frame is still shown unless it is
 * well behind (more than 150 ms), which is what other IPTV players do.
 */
@OptIn(markerClass = UnstableApi.class)
public class SteadyVideoRenderer extends MediaCodecVideoRenderer {
    static final long DROP_LATE_US = 150_000L;       // show frames up to 0.15 s late
    static final long SKIP_TO_KEYFRAME_US = 1_500_000L;   // only jump ahead when 1.5 s behind
    static volatile long lateShown = 0, lateSumUs = 0;

    public SteadyVideoRenderer(Builder b) { super(b); }

    static long avgLateMs() { return lateShown == 0 ? 0 : lateSumUs / lateShown / 1000; }

    @Override
    protected boolean shouldDropOutputBuffer(long earlyUs, long elapsedRealtimeUs, boolean isLastBuffer) {
        if (isLastBuffer) return false;
        if (earlyUs < -DROP_LATE_US) return true;
        if (earlyUs < -30_000L) { lateShown++; lateSumUs += -earlyUs; }
        return false;
    }

    @Override
    protected boolean shouldDropBuffersToKeyframe(long earlyUs, long elapsedRealtimeUs, boolean isLastBuffer) {
        return earlyUs < -SKIP_TO_KEYFRAME_US && !isLastBuffer;
    }

    @Override
    protected boolean shouldForceRenderOutputBuffer(long earlyUs, long elapsedSinceLastRenderUs) {
        return earlyUs < 0 && elapsedSinceLastRenderUs > 100_000L;
    }
}
