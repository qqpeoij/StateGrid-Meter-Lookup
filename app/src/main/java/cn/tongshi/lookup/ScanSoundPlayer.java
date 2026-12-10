package cn.tongshi.lookup;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.os.Build;
import android.os.VibrationEffect;
import android.os.Vibrator;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Generates bright, high-penetration outdoor scanner tones using pure PCM AudioTrack (no asset bloat)
 * plus crisp haptic pulses so field workers clearly notice successful scans under street noise.
 */
public final class ScanSoundPlayer {
    private static final int SAMPLE_RATE = 44100;
    private static final ExecutorService AUDIO_WORKER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "ScanAudio");
        t.setDaemon(true);
        return t;
    });

    private static short[] successLoudPcm;
    private static short[] successStdPcm;
    private static short[] dupLoudPcm;
    private static short[] dupStdPcm;

    private ScanSoundPlayer() {}

    public static boolean isMediaMuted(Context context) {
        if (context == null) return false;
        try {
            AudioManager am = (AudioManager) context.getApplicationContext().getSystemService(Context.AUDIO_SERVICE);
            return am != null && am.getStreamVolume(AudioManager.STREAM_MUSIC) <= 0;
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    public static void playSuccess(boolean loud) {
        final short[] samples = getSuccessSamples(loud);
        playPcm(samples);
    }

    public static void playDuplicate(boolean loud) {
        final short[] samples = getDuplicateSamples(loud);
        playPcm(samples);
    }

    public static void vibrateSuccess(Context context) {
        if (context == null) return;
        try {
            Vibrator v = (Vibrator) context.getApplicationContext().getSystemService(Context.VIBRATOR_SERVICE);
            if (v == null || !v.hasVibrator()) return;
            int amp = v.hasAmplitudeControl() ? 255 : VibrationEffect.DEFAULT_AMPLITUDE;
            v.vibrate(VibrationEffect.createOneShot(70L, amp));
        } catch (RuntimeException ignored) { }
    }

    public static void vibrateDuplicate(Context context) {
        if (context == null) return;
        try {
            Vibrator v = (Vibrator) context.getApplicationContext().getSystemService(Context.VIBRATOR_SERVICE);
            if (v == null || !v.hasVibrator()) return;
            if (Build.VERSION.SDK_INT >= 26) {
                v.vibrate(VibrationEffect.createWaveform(new long[]{0, 35, 55, 35}, -1));
            }
        } catch (RuntimeException ignored) { }
    }

    private static synchronized short[] getSuccessSamples(boolean loud) {
        if (loud) {
            if (successLoudPcm == null) successLoudPcm = buildDualChime(2650.0, 62, 18, 3520.0, 95, 0.96);
            return successLoudPcm;
        }
        if (successStdPcm == null) successStdPcm = buildDualChime(2650.0, 62, 18, 3520.0, 95, 0.46);
        return successStdPcm;
    }

    private static synchronized short[] getDuplicateSamples(boolean loud) {
        if (loud) {
            if (dupLoudPcm == null) dupLoudPcm = buildDescendingTone(1120.0, 820.0, 105, 0.62);
            return dupLoudPcm;
        }
        if (dupStdPcm == null) dupStdPcm = buildDescendingTone(1120.0, 820.0, 105, 0.34);
        return dupStdPcm;
    }

    private static short[] buildDualChime(double freq1, int ms1, int gapMs, double freq2, int ms2, double gain) {
        int n1 = SAMPLE_RATE * ms1 / 1000;
        int nGap = SAMPLE_RATE * gapMs / 1000;
        int n2 = SAMPLE_RATE * ms2 / 1000;
        short[] out = new short[n1 + nGap + n2];
        fillTone(out, 0, n1, freq1, freq1, gain);
        fillTone(out, n1 + nGap, n2, freq2, freq2, gain);
        return out;
    }

    private static short[] buildDescendingTone(double startFreq, double endFreq, int ms, double gain) {
        int n = SAMPLE_RATE * ms / 1000;
        short[] out = new short[n];
        fillTone(out, 0, n, startFreq, endFreq, gain);
        return out;
    }

    private static void fillTone(short[] target, int offset, int count, double startFreq, double endFreq, double gain) {
        int ramp = Math.min(count / 4, SAMPLE_RATE * 5 / 1000);
        double phase = 0;
        for (int i = 0; i < count; i++) {
            double progress = (double) i / Math.max(1, count - 1);
            double freq = startFreq + (endFreq - startFreq) * progress;
            phase += 2.0 * Math.PI * freq / SAMPLE_RATE;
            double env = 1.0;
            if (i < ramp) env = 0.5 - 0.5 * Math.cos(Math.PI * i / ramp);
            else if (i >= count - ramp) env = 0.5 - 0.5 * Math.cos(Math.PI * (count - 1 - i) / ramp);
            // Add mild 3rd harmonic so small smartphone speakers project cleanly outdoors without clipping.
            double wave = Math.sin(phase) + 0.16 * Math.sin(3.0 * phase);
            double scaled = Math.max(-1.0, Math.min(1.0, wave / 1.16)) * gain * env;
            target[offset + i] = (short) Math.round(scaled * 32000.0);
        }
    }

    private static void playPcm(final short[] samples) {
        AUDIO_WORKER.execute(() -> {
            AudioTrack track = null;
            try {
                int byteLen = samples.length * 2;
                AudioAttributes attrs = new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build();
                AudioFormat format = new AudioFormat.Builder()
                        .setSampleRate(SAMPLE_RATE)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build();
                track = new AudioTrack.Builder()
                        .setAudioAttributes(attrs)
                        .setAudioFormat(format)
                        .setBufferSizeInBytes(byteLen)
                        .setTransferMode(AudioTrack.MODE_STATIC)
                        .build();
                if (track.getState() != AudioTrack.STATE_INITIALIZED) return;
                track.write(samples, 0, samples.length);
                track.play();
                long waitMs = Math.max(120L, samples.length * 1000L / SAMPLE_RATE + 35L);
                Thread.sleep(waitMs);
            } catch (Throwable ignored) {
            } finally {
                if (track != null) {
                    try { track.stop(); } catch (Throwable ignored) { }
                    try { track.release(); } catch (Throwable ignored) { }
                }
            }
        });
    }
}
