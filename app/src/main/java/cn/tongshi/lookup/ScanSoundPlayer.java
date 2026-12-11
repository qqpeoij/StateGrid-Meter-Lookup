package cn.tongshi.lookup;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.media.SoundPool;
import android.media.ToneGenerator;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.VibrationEffect;
import android.os.Vibrator;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Outdoor-reliable scanner audio + haptic engine.
 * <p>
 * Previous short AudioTrack(MODE_STATIC) tracks were frequently clipped before Android 14 / SmartPA
 * speaker amplifiers finished unmuting. This engine pre-renders harmonic 44.1kHz WAV chimes with
 * lead-in and tail silence padding, plays primarily through pre-warmed SoundPool, and falls back
 * through MODE_STREAM AudioTrack and ToneGenerator so scans never fail silently.
 */
public final class ScanSoundPlayer {
    static final int SAMPLE_RATE = 44100;
    private static final String WAV_OK_FILE = "scan_ok_v212.wav";
    private static final String WAV_DUP_FILE = "scan_dup_v212.wav";
    private static final ExecutorService AUDIO_WORKER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "ScanAudio");
        t.setDaemon(true);
        return t;
    });
    private static volatile Handler mainHandler;
    private static final Object POOL_LOCK = new Object();

    private static Handler mainHandler() {
        Handler h = mainHandler;
        if (h == null) {
            synchronized (POOL_LOCK) {
                h = mainHandler;
                if (h == null) {
                    h = new Handler(Looper.getMainLooper());
                    mainHandler = h;
                }
            }
        }
        return h;
    }

    private static volatile Context cachedAppContext;
    private static PoolState mediaPool;
    private static PoolState alarmPool;
    private static short[] okMasterSamples;
    private static short[] dupMasterSamples;

    public interface DiagnosticCallback {
        void onComplete(JSONObject report);
    }

    private static final class PoolState {
        final SoundPool pool;
        final int okId;
        final int dupId;
        final CountDownLatch okLatch = new CountDownLatch(1);
        final CountDownLatch dupLatch = new CountDownLatch(1);
        volatile boolean okReady;
        volatile boolean dupReady;

        PoolState(SoundPool pool, int okId, int dupId) {
            this.pool = pool;
            this.okId = okId;
            this.dupId = dupId;
        }
    }

    public static final class VolumeStatus {
        public final boolean alarmStream;
        public final int streamVolume;
        public final int streamMax;
        public final int percent;
        public final boolean muted;
        public final boolean mediaMuted;

        VolumeStatus(boolean alarmStream, int streamVolume, int streamMax, int percent, boolean muted, boolean mediaMuted) {
            this.alarmStream = alarmStream;
            this.streamVolume = streamVolume;
            this.streamMax = streamMax;
            this.percent = percent;
            this.muted = muted;
            this.mediaMuted = mediaMuted;
        }
    }

    private ScanSoundPlayer() {}

    public static void warmup(Context context) {
        if (context == null) return;
        final Context app = context.getApplicationContext();
        cachedAppContext = app;
        final boolean alarm = AppSettings.isAlarmAudio(app);
        AUDIO_WORKER.execute(() -> {
            try {
                ensurePool(app, alarm);
            } catch (Throwable ignored) { }
        });
    }

    public static boolean isMediaMuted(Context context) {
        return queryVolume(context, false).muted;
    }

    public static boolean isActiveStreamMuted(Context context) {
        if (context == null) return false;
        return queryVolume(context, AppSettings.isAlarmAudio(context)).muted;
    }

    public static VolumeStatus queryVolume(Context context, boolean alarmStream) {
        if (context == null) return new VolumeStatus(alarmStream, 1, 1, 100, false, false);
        try {
            AudioManager am = (AudioManager) context.getApplicationContext().getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return new VolumeStatus(alarmStream, 1, 1, 100, false, false);
            int mediaVol = am.getStreamVolume(AudioManager.STREAM_MUSIC);
            int streamType = alarmStream ? AudioManager.STREAM_ALARM : AudioManager.STREAM_MUSIC;
            int vol = am.getStreamVolume(streamType);
            int max = Math.max(1, am.getStreamMaxVolume(streamType));
            int pct = Math.max(0, Math.min(100, (int) Math.round(vol * 100.0 / max)));
            return new VolumeStatus(alarmStream, vol, max, pct, vol <= 0, mediaVol <= 0);
        } catch (RuntimeException ignored) {
            return new VolumeStatus(alarmStream, 1, 1, 100, false, false);
        }
    }

    public static void playSuccess(boolean loud) {
        playSuccess(cachedAppContext, loud);
    }

    public static void playDuplicate(boolean loud) {
        playDuplicate(cachedAppContext, loud);
    }

    public static void playSuccess(Context context, boolean loud) {
        triggerPlay(context, loud, false, null);
    }

    public static void playDuplicate(Context context, boolean loud) {
        triggerPlay(context, loud, true, null);
    }

    public static void playAndDiagnose(Context context, boolean loud, boolean duplicate, DiagnosticCallback callback) {
        triggerPlay(context, loud, duplicate, callback);
    }

    public static void vibrateSuccess(Context context) {
        if (context == null) return;
        try {
            Vibrator v = (Vibrator) context.getApplicationContext().getSystemService(Context.VIBRATOR_SERVICE);
            if (v == null || !v.hasVibrator()) return;
            int amp = v.hasAmplitudeControl() ? 255 : VibrationEffect.DEFAULT_AMPLITUDE;
            v.vibrate(VibrationEffect.createOneShot(75L, amp));
        } catch (RuntimeException ignored) { }
    }

    public static void vibrateDuplicate(Context context) {
        if (context == null) return;
        try {
            Vibrator v = (Vibrator) context.getApplicationContext().getSystemService(Context.VIBRATOR_SERVICE);
            if (v == null || !v.hasVibrator()) return;
            if (Build.VERSION.SDK_INT >= 26) {
                v.vibrate(VibrationEffect.createWaveform(new long[]{0, 40, 55, 40}, -1));
            }
        } catch (RuntimeException ignored) { }
    }

    private static void triggerPlay(Context context, boolean loud, boolean duplicate, DiagnosticCallback callback) {
        final Context app = context != null ? context.getApplicationContext() : cachedAppContext;
        if (app != null) cachedAppContext = app;
        final boolean alarm = app != null && AppSettings.isAlarmAudio(app);
        AUDIO_WORKER.execute(() -> {
            String engine = "none";
            String errorMsg = "";
            boolean played = false;
            VolumeStatus vol = queryVolume(app, alarm);
            try {
                float gain = loud ? 1.0f : 0.48f;
                if (app != null && tryPlaySoundPool(app, alarm, duplicate, gain)) {
                    played = true;
                    engine = "soundpool";
                } else if (tryPlayAudioTrackStream(app, alarm, duplicate, gain)) {
                    played = true;
                    engine = "audiotrack";
                } else if (tryPlayToneGenerator(alarm, duplicate, loud)) {
                    played = true;
                    engine = "tonegen";
                } else {
                    engine = "unavailable";
                    errorMsg = "设备音频通道返回不可用";
                }
            } catch (Throwable err) {
                engine = "error";
                errorMsg = err.getMessage() == null ? err.getClass().getSimpleName() : err.getMessage();
                // Last-chance tone generator attempt if unexpected error occurred above
                try {
                    if (tryPlayToneGenerator(alarm, duplicate, loud)) {
                        played = true;
                        engine = "tonegen";
                        errorMsg = "";
                    }
                } catch (Throwable ignored) { }
            }
            if (callback != null) {
                final JSONObject report = new JSONObject();
                try {
                    report.put("played", played)
                            .put("engine", engine)
                            .put("alarmStream", vol.alarmStream)
                            .put("streamVolume", vol.streamVolume)
                            .put("streamMax", vol.streamMax)
                            .put("volumePercent", vol.percent)
                            .put("muted", vol.muted)
                            .put("mediaMuted", vol.mediaMuted)
                            .put("error", errorMsg);
                } catch (JSONException ignored) { }
                mainHandler().post(() -> callback.onComplete(report));
            }
        });
    }

    private static PoolState ensurePool(Context app, boolean alarm) throws IOException {
        synchronized (POOL_LOCK) {
            PoolState existing = alarm ? alarmPool : mediaPool;
            if (existing != null) return existing;

            File dir = app.getCacheDir();
            if (!dir.isDirectory()) dir.mkdirs();
            File okFile = ensureWavFile(new File(dir, WAV_OK_FILE), getOkMasterSamples());
            File dupFile = ensureWavFile(new File(dir, WAV_DUP_FILE), getDupMasterSamples());

            AudioAttributes attrs = buildAttributes(alarm);
            SoundPool pool = new SoundPool.Builder()
                    .setMaxStreams(4)
                    .setAudioAttributes(attrs)
                    .build();
            final PoolState[] holder = new PoolState[1];
            pool.setOnLoadCompleteListener((sp, sampleId, status) -> {
                PoolState st = holder[0];
                if (st == null) return;
                if (sampleId == st.okId) {
                    if (status == 0) st.okReady = true;
                    st.okLatch.countDown();
                } else if (sampleId == st.dupId) {
                    if (status == 0) st.dupReady = true;
                    st.dupLatch.countDown();
                }
            });
            int okId = pool.load(okFile.getAbsolutePath(), 1);
            int dupId = pool.load(dupFile.getAbsolutePath(), 1);
            PoolState created = new PoolState(pool, okId, dupId);
            holder[0] = created;
            if (alarm) alarmPool = created;
            else mediaPool = created;
            return created;
        }
    }

    private static File ensureWavFile(File file, short[] samples) throws IOException {
        byte[] wav = encodePcm16MonoWav(samples, SAMPLE_RATE);
        if (file.isFile() && file.length() == wav.length) return file;
        File tmp = new File(file.getParentFile(), file.getName() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(wav);
            out.getFD().sync();
        }
        if (file.exists()) file.delete();
        if (!tmp.renameTo(file)) {
            try (FileOutputStream out = new FileOutputStream(file)) {
                out.write(wav);
            }
            tmp.delete();
        }
        return file;
    }

    private static boolean tryPlaySoundPool(Context app, boolean alarm, boolean duplicate, float gain) {
        try {
            PoolState state = ensurePool(app, alarm);
            CountDownLatch latch = duplicate ? state.dupLatch : state.okLatch;
            boolean ready = duplicate ? state.dupReady : state.okReady;
            if (!ready) {
                latch.await(320L, TimeUnit.MILLISECONDS);
                ready = duplicate ? state.dupReady : state.okReady;
            }
            if (!ready) return false;
            int id = duplicate ? state.dupId : state.okId;
            if (id <= 0) return false;
            requestBriefFocus(app, alarm);
            int streamId = state.pool.play(id, gain, gain, 1, 0, 1.0f);
            return streamId != 0;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean tryPlayAudioTrackStream(Context app, boolean alarm, boolean duplicate, float gain) {
        short[] master = duplicate ? getDupMasterSamples() : getOkMasterSamples();
        short[] scaled = applyGainWithTail(master, gain, SAMPLE_RATE / 4);
        int byteLen = scaled.length * 2;
        AudioTrack track = null;
        try {
            int minBuf = AudioTrack.getMinBufferSize(
                    SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
            if (minBuf <= 0) minBuf = 8192;
            int bufSize = computeStreamBufferSize(minBuf, byteLen);
            AudioAttributes attrs = buildAttributes(alarm);
            AudioFormat format = new AudioFormat.Builder()
                    .setSampleRate(SAMPLE_RATE)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build();
            track = new AudioTrack.Builder()
                    .setAudioAttributes(attrs)
                    .setAudioFormat(format)
                    .setBufferSizeInBytes(bufSize)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build();
            if (track.getState() != AudioTrack.STATE_INITIALIZED) return false;
            if (app != null) requestBriefFocus(app, alarm);
            track.play();
            int offset = 0;
            while (offset < scaled.length) {
                int written = track.write(scaled, offset, scaled.length - offset);
                if (written <= 0) break;
                offset += written;
            }
            // Allow hardware SmartPA ramp-up + AudioFlinger HAL drain before stopping.
            long totalMs = scaled.length * 1000L / SAMPLE_RATE;
            Thread.sleep(Math.max(450L, totalMs + 220L));
            return offset > 0;
        } catch (Throwable ignored) {
            return false;
        } finally {
            if (track != null) {
                try { track.stop(); } catch (Throwable ignored) { }
                try { track.release(); } catch (Throwable ignored) { }
            }
        }
    }

    private static boolean tryPlayToneGenerator(boolean alarm, boolean duplicate, boolean loud) {
        ToneGenerator tg = null;
        try {
            int streamType = alarm ? AudioManager.STREAM_ALARM : AudioManager.STREAM_MUSIC;
            int volume = loud ? 100 : 65;
            tg = new ToneGenerator(streamType, volume);
            int tone = duplicate ? ToneGenerator.TONE_PROP_NACK : ToneGenerator.TONE_PROP_BEEP2;
            boolean ok = tg.startTone(tone, 320);
            Thread.sleep(420L);
            return ok;
        } catch (Throwable ignored) {
            return false;
        } finally {
            if (tg != null) {
                try { tg.release(); } catch (Throwable ignored) { }
            }
        }
    }

    private static AudioAttributes buildAttributes(boolean alarm) {
        return new AudioAttributes.Builder()
                .setUsage(alarm ? AudioAttributes.USAGE_ALARM : AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build();
    }

    private static void requestBriefFocus(Context app, boolean alarm) {
        if (app == null || Build.VERSION.SDK_INT < 26) return;
        try {
            final AudioManager am = (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return;
            final AudioFocusRequest req = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(buildAttributes(alarm))
                    .setAcceptsDelayedFocusGain(false)
                    .build();
            if (am.requestAudioFocus(req) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                mainHandler().postDelayed(() -> {
                    try { am.abandonAudioFocusRequest(req); } catch (Throwable ignored) { }
                }, 650L);
            }
        } catch (Throwable ignored) { }
    }

    static synchronized short[] getOkMasterSamples() {
        if (okMasterSamples == null) okMasterSamples = buildSuccessToneSamples();
        return okMasterSamples;
    }

    static synchronized short[] getDupMasterSamples() {
        if (dupMasterSamples == null) dupMasterSamples = buildDuplicateToneSamples();
        return dupMasterSamples;
    }

    /** Computes safe MODE_STREAM buffer size in bytes well above the HAL minimum. */
    static int computeStreamBufferSize(int minBufferBytes, int sampleByteLength) {
        int safeMin = Math.max(8192, minBufferBytes);
        int target = Math.max(safeMin * 2, Math.max(32768, sampleByteLength));
        return (target & 1) == 0 ? target : target + 1;
    }

    /**
     * Generates a crisp "beep-beep!" industrial scanner chime:
     * 50ms silence wakeup + 90ms @ 1760Hz + 25ms gap + 150ms @ 2349Hz + 135ms trailing silence.
     */
    static short[] buildSuccessToneSamples() {
        int lead = SAMPLE_RATE * 50 / 1000;
        int n1 = SAMPLE_RATE * 90 / 1000;
        int gap = SAMPLE_RATE * 25 / 1000;
        int n2 = SAMPLE_RATE * 150 / 1000;
        int tail = SAMPLE_RATE * 135 / 1000;
        short[] out = new short[lead + n1 + gap + n2 + tail];
        fillHarmonicTone(out, lead, n1, 1760.0, 1760.0, 0.94);
        fillHarmonicTone(out, lead + n1 + gap, n2, 2349.3, 2349.3, 0.96);
        return out;
    }

    /** Generates a distinct low descending double tone for duplicate scans. */
    static short[] buildDuplicateToneSamples() {
        int lead = SAMPLE_RATE * 50 / 1000;
        int n1 = SAMPLE_RATE * 100 / 1000;
        int gap = SAMPLE_RATE * 35 / 1000;
        int n2 = SAMPLE_RATE * 130 / 1000;
        int tail = SAMPLE_RATE * 135 / 1000;
        short[] out = new short[lead + n1 + gap + n2 + tail];
        fillHarmonicTone(out, lead, n1, 960.0, 720.0, 0.85);
        fillHarmonicTone(out, lead + n1 + gap, n2, 640.0, 460.0, 0.88);
        return out;
    }

    private static void fillHarmonicTone(short[] target, int offset, int count, double startFreq, double endFreq, double gain) {
        int ramp = Math.max(16, Math.min(count / 5, SAMPLE_RATE * 6 / 1000));
        double phase = 0.0;
        for (int i = 0; i < count; i++) {
            double progress = (double) i / Math.max(1, count - 1);
            double freq = startFreq + (endFreq - startFreq) * progress;
            phase += 2.0 * Math.PI * freq / SAMPLE_RATE;
            double env = 1.0;
            if (i < ramp) env = 0.5 - 0.5 * Math.cos(Math.PI * i / ramp);
            else if (i >= count - ramp) env = 0.5 - 0.5 * Math.cos(Math.PI * (count - 1 - i) / ramp);
            // Rich fundamental + 2nd/3rd harmonics so phone micro-speakers project strongly outdoors.
            double wave = 0.62 * Math.sin(phase) + 0.24 * Math.sin(2.0 * phase) + 0.14 * Math.sin(3.0 * phase);
            double scaled = Math.max(-1.0, Math.min(1.0, wave)) * gain * env;
            target[offset + i] = (short) Math.round(scaled * 32000.0);
        }
    }

    private static short[] applyGainWithTail(short[] src, float gain, int extraTailSamples) {
        short[] out = new short[src.length + Math.max(0, extraTailSamples)];
        float clampedGain = Math.max(0f, Math.min(1f, gain));
        for (int i = 0; i < src.length; i++) {
            out[i] = (short) Math.round(src[i] * clampedGain);
        }
        return out;
    }

    /** Encodes signed 16-bit mono PCM samples into a canonical 44-byte RIFF/WAVE file. */
    static byte[] encodePcm16MonoWav(short[] samples, int sampleRate) {
        int dataBytes = samples.length * 2;
        byte[] wav = new byte[44 + dataBytes];
        // RIFF header
        wav[0] = 'R'; wav[1] = 'I'; wav[2] = 'F'; wav[3] = 'F';
        writeIntLE(wav, 4, 36 + dataBytes);
        wav[8] = 'W'; wav[9] = 'A'; wav[10] = 'V'; wav[11] = 'E';
        // fmt subchunk
        wav[12] = 'f'; wav[13] = 'm'; wav[14] = 't'; wav[15] = ' ';
        writeIntLE(wav, 16, 16);
        writeShortLE(wav, 20, 1); // PCM
        writeShortLE(wav, 22, 1); // Mono
        writeIntLE(wav, 24, sampleRate);
        writeIntLE(wav, 28, sampleRate * 2);
        writeShortLE(wav, 32, 2); // Block align
        writeShortLE(wav, 34, 16); // Bits per sample
        // data subchunk
        wav[36] = 'd'; wav[37] = 'a'; wav[38] = 't'; wav[39] = 'a';
        writeIntLE(wav, 40, dataBytes);
        int pos = 44;
        for (short s : samples) {
            wav[pos++] = (byte) (s & 0xff);
            wav[pos++] = (byte) ((s >>> 8) & 0xff);
        }
        return wav;
    }

    private static void writeIntLE(byte[] out, int offset, int v) {
        out[offset] = (byte) (v & 0xff);
        out[offset + 1] = (byte) ((v >>> 8) & 0xff);
        out[offset + 2] = (byte) ((v >>> 16) & 0xff);
        out[offset + 3] = (byte) ((v >>> 24) & 0xff);
    }

    private static void writeShortLE(byte[] out, int offset, int v) {
        out[offset] = (byte) (v & 0xff);
        out[offset + 1] = (byte) ((v >>> 8) & 0xff);
    }
}
