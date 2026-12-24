package cn.tongshi.lookup.metercheck;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.SoundPool;
import android.media.ToneGenerator;
import android.os.Build;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.speech.tts.TextToSpeech;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Offline multi-channel scanner feedback (harmonic WAV SoundPool + ToneGenerator fallback
 * + offline Android TTS + distinct haptic patterns for 5 scan outcomes).
 */
public final class ScanFeedback {
    public static final int KIND_OK = 1;
    public static final int KIND_DUP = 2;
    public static final int KIND_SUSPECT = 3;
    public static final int KIND_CROSS = 4;
    public static final int KIND_EXTRA = 5;

    private static final int SAMPLE_RATE = 44100;
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "ScanFeedback");
        t.setDaemon(true);
        return t;
    });

    private static SoundPool pool;
    private static int idOk, idDup, idSuspect, idAlert;
    private static volatile boolean poolReady;
    private static TextToSpeech tts;
    private static volatile boolean ttsReady;

    private ScanFeedback() {}

    public static void warmup(final Context ctx) {
        final Context app = ctx.getApplicationContext();
        WORKER.execute(() -> initPool(app));
        initTts(app);
    }

    private static synchronized void initPool(Context app) {
        if (pool != null) return;
        try {
            File dir = new File(app.getCacheDir(), "tones");
            if (!dir.exists()) dir.mkdirs();
            File fOk = ensureWav(dir, "ok_v1.wav", new double[]{880, 1320}, new int[]{85, 110}, 0.55);
            File fDup = ensureWav(dir, "dup_v1.wav", new double[]{660, 660}, new int[]{75, 75}, 0.45);
            File fSus = ensureWav(dir, "sus_v1.wav", new double[]{587, 740, 587}, new int[]{90, 90, 120}, 0.55);
            File fAlt = ensureWav(dir, "alt_v1.wav", new double[]{420, 320, 420}, new int[]{110, 130, 140}, 0.65);

            AudioAttributes attrs = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build();
            pool = new SoundPool.Builder().setMaxStreams(4).setAudioAttributes(attrs).build();
            idOk = pool.load(fOk.getAbsolutePath(), 1);
            idDup = pool.load(fDup.getAbsolutePath(), 1);
            idSuspect = pool.load(fSus.getAbsolutePath(), 1);
            idAlert = pool.load(fAlt.getAbsolutePath(), 1);
            poolReady = true;
        } catch (Throwable ignored) {
            poolReady = false;
        }
    }

    private static synchronized void initTts(Context app) {
        if (tts != null) return;
        try {
            tts = new TextToSpeech(app, status -> {
                if (status == TextToSpeech.SUCCESS && tts != null) {
                    int r = tts.setLanguage(Locale.SIMPLIFIED_CHINESE);
                    if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) {
                        tts.setLanguage(Locale.CHINA);
                    }
                    tts.setSpeechRate(1.15f);
                    ttsReady = true;
                }
            });
        } catch (Throwable ignored) {
            ttsReady = false;
        }
    }

    public static void play(Context ctx, int kind, String speakText) {
        final Context app = ctx.getApplicationContext();
        if (MeterCheckSettings.isVibrateEnabled(app)) {
            vibrate(app, kind);
        }
        if (MeterCheckSettings.isSoundEnabled(app)) {
            WORKER.execute(() -> playTone(kind));
        }
        if (MeterCheckSettings.isTtsEnabled(app) && speakText != null && !speakText.trim().isEmpty()) {
            if (tts == null) initTts(app);
            if (ttsReady && tts != null) {
                try {
                    tts.setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build());
                    tts.speak(speakText.trim(), TextToSpeech.QUEUE_FLUSH, null, "mc-" + System.currentTimeMillis());
                } catch (Throwable ignored) {}
            }
        }
    }

    private static void playTone(int kind) {
        int id = 0;
        if (poolReady && pool != null) {
            if (kind == KIND_OK) id = idOk;
            else if (kind == KIND_DUP) id = idDup;
            else if (kind == KIND_SUSPECT) id = idSuspect;
            else id = idAlert;
            if (id != 0 && pool.play(id, 1f, 1f, 1, 0, 1f) != 0) return;
        }
        // Fallback ToneGenerator if SoundPool failed
        ToneGenerator tg = null;
        try {
            tg = new ToneGenerator(AudioManager.STREAM_MUSIC, 85);
            if (kind == KIND_OK) tg.startTone(ToneGenerator.TONE_PROP_BEEP, 120);
            else if (kind == KIND_DUP) tg.startTone(ToneGenerator.TONE_PROP_BEEP2, 160);
            else if (kind == KIND_SUSPECT) tg.startTone(ToneGenerator.TONE_PROP_ACK, 240);
            else tg.startTone(ToneGenerator.TONE_SUP_ERROR, 320);
            Thread.sleep(360);
        } catch (Throwable ignored) {
        } finally {
            if (tg != null) try { tg.release(); } catch (Throwable ignored) {}
        }
    }

    @SuppressWarnings("deprecation")
    private static void vibrate(Context app, int kind) {
        try {
            Vibrator v = (Vibrator) app.getSystemService(Context.VIBRATOR_SERVICE);
            if (v == null || !v.hasVibrator()) return;
            long[] pattern;
            if (kind == KIND_OK) pattern = new long[]{0, 60};
            else if (kind == KIND_DUP) pattern = new long[]{0, 45, 70, 45};
            else if (kind == KIND_SUSPECT) pattern = new long[]{0, 120, 80, 120};
            else pattern = new long[]{0, 260, 80, 180};
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                v.vibrate(VibrationEffect.createWaveform(pattern, -1));
            } else {
                v.vibrate(pattern, -1);
            }
        } catch (Throwable ignored) {}
    }

    private static File ensureWav(File dir, String name, double[] freqs, int[] durationsMs, double amp) throws IOException {
        File f = new File(dir, name);
        if (f.isFile() && f.length() > 100) return f;
        int lead = SAMPLE_RATE / 40;
        int gap = SAMPLE_RATE / 35;
        int tail = SAMPLE_RATE / 25;
        int totalSamples = lead + tail;
        for (int i = 0; i < durationsMs.length; i++) {
            totalSamples += (int) (SAMPLE_RATE * (durationsMs[i] / 1000.0));
            if (i + 1 < durationsMs.length) totalSamples += gap;
        }
        short[] pcm = new short[totalSamples];
        int cursor = lead;
        for (int i = 0; i < freqs.length; i++) {
            int n = (int) (SAMPLE_RATE * (durationsMs[i] / 1000.0));
            int fade = Math.min(n / 6, SAMPLE_RATE / 100);
            double freq = freqs[i];
            for (int j = 0; j < n; j++) {
                double env = 1.0;
                if (j < fade) env = (double) j / Math.max(1, fade);
                else if (j > n - fade) env = (double) (n - j) / Math.max(1, fade);
                double s = Math.sin(2.0 * Math.PI * freq * j / SAMPLE_RATE) * 0.8
                        + Math.sin(4.0 * Math.PI * freq * j / SAMPLE_RATE) * 0.2;
                pcm[cursor + j] = (short) Math.max(-32767, Math.min(32767, s * env * amp * 32767));
            }
            cursor += n + gap;
        }
        writeWav(f, pcm);
        return f;
    }

    private static void writeWav(File f, short[] pcm) throws IOException {
        int dataLen = pcm.length * 2;
        byte[] header = new byte[44];
        header[0] = 'R'; header[1] = 'I'; header[2] = 'F'; header[3] = 'F';
        putIntLE(header, 4, 36 + dataLen);
        header[8] = 'W'; header[9] = 'A'; header[10] = 'V'; header[11] = 'E';
        header[12] = 'f'; header[13] = 'm'; header[14] = 't'; header[15] = ' ';
        putIntLE(header, 16, 16);
        putShortLE(header, 20, (short) 1);
        putShortLE(header, 22, (short) 1);
        putIntLE(header, 24, SAMPLE_RATE);
        putIntLE(header, 28, SAMPLE_RATE * 2);
        putShortLE(header, 32, (short) 2);
        putShortLE(header, 34, (short) 16);
        header[36] = 'd'; header[37] = 'a'; header[38] = 't'; header[39] = 'a';
        putIntLE(header, 40, dataLen);

        try (FileOutputStream fos = new FileOutputStream(f)) {
            fos.write(header);
            byte[] buf = new byte[dataLen];
            for (int i = 0; i < pcm.length; i++) putShortLE(buf, i * 2, pcm[i]);
            fos.write(buf);
        }
    }

    private static void putIntLE(byte[] b, int off, int v) {
        b[off] = (byte) (v & 255);
        b[off + 1] = (byte) ((v >>> 8) & 255);
        b[off + 2] = (byte) ((v >>> 16) & 255);
        b[off + 3] = (byte) ((v >>> 24) & 255);
    }

    private static void putShortLE(byte[] b, int off, short v) {
        b[off] = (byte) (v & 255);
        b[off + 1] = (byte) ((v >>> 8) & 255);
    }

    public static synchronized void shutdown() {
        if (tts != null) {
            try { tts.stop(); tts.shutdown(); } catch (Throwable ignored) {}
            tts = null;
            ttsReady = false;
        }
        if (pool != null) {
            try { pool.release(); } catch (Throwable ignored) {}
            pool = null;
            poolReady = false;
        }
    }
}
