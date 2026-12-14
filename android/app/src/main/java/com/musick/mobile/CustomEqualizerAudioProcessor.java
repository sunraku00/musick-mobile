package com.musick.mobile;

import androidx.annotation.OptIn;
import androidx.media3.common.C;
import androidx.media3.common.audio.AudioProcessor;
import androidx.media3.common.audio.BaseAudioProcessor;
import androidx.media3.common.util.UnstableApi;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Media3 AudioProcessor applying parametric EQ bands + preamp gain in real time.
 */
@OptIn(markerClass = UnstableApi.class)
public final class CustomEqualizerAudioProcessor extends BaseAudioProcessor {
    public static final class Band {
        public final double frequency;
        public final double gain;
        public final double q;

        public Band(double frequency, double gain, double q) {
            this.frequency = frequency;
            this.gain = gain;
            this.q = q;
        }
    }

    private volatile boolean equalizerEnabled = false;
    private volatile double preampDb = 0.0;
    private volatile List<Band> bands = Collections.emptyList();
    private volatile List<BiquadFilter> filters = Collections.emptyList();
    private int sampleRate = 44100;
    private int channelCount = 2;

    public synchronized void setProfile(boolean enabled, double preampDb, List<Band> newBands) {
        this.equalizerEnabled = enabled;
        this.preampDb = preampDb;
        this.bands = newBands != null ? new ArrayList<>(newBands) : Collections.emptyList();
        rebuildFilters();
    }

    public synchronized void disable() {
        this.equalizerEnabled = false;
        this.preampDb = 0.0;
        this.bands = Collections.emptyList();
        this.filters = Collections.emptyList();
    }

    private void rebuildFilters() {
        if (!equalizerEnabled || bands.isEmpty() || sampleRate <= 0) {
            this.filters = Collections.emptyList();
            return;
        }
        List<BiquadFilter> next = new ArrayList<>(bands.size());
        for (Band b : bands) {
            if (b.frequency > 0 && b.frequency < (sampleRate / 2.0)) {
                next.add(new BiquadFilter(sampleRate, b.frequency, b.gain, b.q));
            }
        }
        this.filters = next;
    }

    @Override
    protected AudioFormat onConfigure(AudioFormat inputAudioFormat) throws UnhandledAudioFormatException {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) {
            throw new UnhandledAudioFormatException(inputAudioFormat);
        }
        this.sampleRate = inputAudioFormat.sampleRate;
        this.channelCount = inputAudioFormat.channelCount;
        rebuildFilters();
        return inputAudioFormat;
    }

    @Override
    public void queueInput(ByteBuffer inputBuffer) {
        int remaining = inputBuffer.remaining();
        if (remaining == 0) return;

        ByteBuffer out = replaceOutputBuffer(remaining);
        List<BiquadFilter> activeFilters = this.filters;
        if (!equalizerEnabled || activeFilters.isEmpty()) {
            out.put(inputBuffer);
            out.flip();
            return;
        }

        double preampLinear = Math.pow(10.0, preampDb / 20.0);
        int channels = Math.max(1, channelCount);

        while (inputBuffer.remaining() >= 2 * channels) {
            if (channels == 1) {
                double sample = (inputBuffer.getShort() / 32768.0) * preampLinear;
                for (BiquadFilter f : activeFilters) {
                    sample = f.processLeft(sample);
                }
                out.putShort(clampToShort(sample));
            } else {
                double left = (inputBuffer.getShort() / 32768.0) * preampLinear;
                double right = (inputBuffer.getShort() / 32768.0) * preampLinear;
                for (int c = 2; c < channels; c++) {
                    inputBuffer.getShort();
                }
                for (BiquadFilter f : activeFilters) {
                    left = f.processLeft(left);
                    right = f.processRight(right);
                }
                out.putShort(clampToShort(left));
                out.putShort(clampToShort(right));
                for (int c = 2; c < channels; c++) {
                    out.putShort((short) 0);
                }
            }
        }
        if (inputBuffer.hasRemaining()) {
            out.put(inputBuffer);
        }
        out.flip();
    }

    private static short clampToShort(double v) {
        double scaled = v * 32768.0;
        if (scaled > 32767.0) return Short.MAX_VALUE;
        if (scaled < -32768.0) return Short.MIN_VALUE;
        return (short) scaled;
    }

    @Override
    protected void onFlush() {
        for (BiquadFilter f : filters) {
            f.reset();
        }
    }

    @Override
    protected void onReset() {
        filters = Collections.emptyList();
    }
}
