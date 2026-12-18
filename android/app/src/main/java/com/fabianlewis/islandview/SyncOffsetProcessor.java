package com.fabianlewis.islandview;

import androidx.annotation.OptIn;
import androidx.media3.common.C;
import androidx.media3.common.audio.AudioProcessor;
import androidx.media3.common.audio.BaseAudioProcessor;
import androidx.media3.common.util.UnstableApi;

import java.nio.ByteBuffer;

/**
 * Lip-sync fix. The player times the picture by the sound, so:
 * adding silence in front of the sound makes the sound come LATER than the picture,
 * skipping a little sound makes it come EARLIER.
 */
@OptIn(markerClass = UnstableApi.class)
public class SyncOffsetProcessor extends BaseAudioProcessor {
    private volatile int offsetMs = 0;   // + = sound later, - = sound earlier
    private long pending = 0;            // bytes of silence to add (+) or sound to skip (-)
    private final Object lock = new Object();

    /** Change the offset; takes effect straight away. */
    public void setOffsetMs(int ms) {
        synchronized (lock) {
            int delta = ms - offsetMs;
            offsetMs = ms;
            if (inputAudioFormat != null && inputAudioFormat != AudioFormat.NOT_SET) pending += msToBytes(delta);
        }
    }

    public int getOffsetMs() { return offsetMs; }

    private long msToBytes(int ms) {
        AudioFormat f = inputAudioFormat;
        long frames = (long) f.sampleRate * ms / 1000;
        return frames * f.bytesPerFrame;
    }

    @Override
    protected AudioFormat onConfigure(AudioFormat f) throws UnhandledAudioFormatException {
        if (f.encoding != C.ENCODING_PCM_16BIT && f.encoding != C.ENCODING_PCM_FLOAT) return AudioFormat.NOT_SET;   // not used for this sound
        return f;
    }

    @Override
    protected void onFlush() {   // new channel, seek or restart: apply the whole offset again
        synchronized (lock) { pending = msToBytes(offsetMs); }
    }

    @Override
    protected void onReset() {
        synchronized (lock) { pending = 0; }
    }

    @Override
    public void queueInput(ByteBuffer in) {
        int frame = inputAudioFormat.bytesPerFrame;
        synchronized (lock) {
            if (pending < 0) {   // skip a little sound
                int drop = (int) Math.min(-pending, in.remaining());
                drop -= drop % frame;
                in.position(in.position() + drop);
                pending += drop;
            }
            int rem = in.remaining();
            int sil = 0;
            if (pending > 0) {   // add silence before the sound
                sil = (int) Math.min(pending, 1 << 20);
                sil -= sil % frame;
                pending -= sil;
            }
            if (rem == 0 && sil == 0) return;
            ByteBuffer out = replaceOutputBuffer(sil + rem);
            for (int i = 0; i < sil; i++) out.put((byte) 0);
            out.put(in);
            out.flip();
        }
    }
}
