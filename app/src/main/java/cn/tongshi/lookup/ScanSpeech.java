package cn.tongshi.lookup;

import android.content.Context;
import android.media.AudioAttributes;
import android.speech.tts.TextToSpeech;

import java.util.Locale;

/** Zero-bloat native Android TTS announcer for outdoor hands-free barcode scan verification. */
public final class ScanSpeech {
    private static TextToSpeech tts;
    private static volatile boolean ready;

    private ScanSpeech() {}

    public static synchronized void warmup(Context context) {
        if (tts != null) return;
        final Context app = context.getApplicationContext();
        try {
            tts = new TextToSpeech(app, status -> {
                if (status == TextToSpeech.SUCCESS && tts != null) {
                    int r = tts.setLanguage(Locale.SIMPLIFIED_CHINESE);
                    if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) {
                        tts.setLanguage(Locale.CHINA);
                    }
                    tts.setSpeechRate(1.12f);
                    ready = true;
                }
            });
        } catch (Throwable ignored) {
            ready = false;
        }
    }

    public static void speak(Context context, String text) {
        if (text == null || text.trim().isEmpty()) return;
        if (!AppSettings.isScanTtsEnabled(context)) return;
        if (tts == null) warmup(context);
        if (!ready || tts == null) return;
        try {
            boolean alarm = AppSettings.isAlarmAudio(context);
            tts.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(alarm ? AudioAttributes.USAGE_ALARM : AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build());
            tts.speak(text.trim(), TextToSpeech.QUEUE_FLUSH, null, "scan-" + System.currentTimeMillis());
        } catch (Throwable ignored) {}
    }

    public static synchronized void shutdown() {
        if (tts != null) {
            try { tts.stop(); tts.shutdown(); } catch (Throwable ignored) {}
            tts = null;
            ready = false;
        }
    }
}
