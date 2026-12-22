package cn.tongshi.lookup;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.Collections;

/**
 * In-app dual-mode voice tail input that avoids Xiaomi HyperOS's broken white RecognizerIntent popup
 * ("系统语音引擎需要您的授权 / 似乎出错了呢 (2)").
 * Mode 1: In-app SpeechRecognizer (with partial live digit parsing).
 * Mode 2: Seamless IME voice dictation fallback (supports Sogou/Baidu/iFlytek/Gboard mic keys)
 *         plus one-tap shortcut to authorize the system speech engine.
 */
public final class VoiceInputHelper {
    public interface Callback {
        void onResult(SpokenDigitsParser.Result result);
        void onDismiss();
    }

    private VoiceInputHelper() {}

    public static void showVoiceDialog(Activity activity, String title, boolean digitsOnly, Callback callback) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        final float density = activity.getResources().getDisplayMetrics().density;
        final int pad = Math.round(18 * density);

        LinearLayout container = new LinearLayout(activity);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setPadding(pad, Math.round(10 * density), pad, Math.round(6 * density));

        TextView statusView = new TextView(activity);
        statusView.setTextSize(13f);
        statusView.setTextColor(Color.rgb(22, 116, 99));
        statusView.setLineSpacing(0f, 1.3f);
        statusView.setText("正在准备语音识别…");
        container.addView(statusView, new LinearLayout.LayoutParams(-1, -2));

        TextView previewView = new TextView(activity);
        previewView.setTextSize(20f);
        previewView.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        previewView.setGravity(Gravity.CENTER);
        previewView.setTextColor(Color.rgb(18, 63, 55));
        previewView.setPadding(Math.round(10 * density), Math.round(10 * density), Math.round(10 * density), Math.round(10 * density));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.rgb(235, 245, 240));
        bg.setCornerRadius(10 * density);
        previewView.setBackground(bg);
        previewView.setText(digitsOnly ? "等待说出后 4–8 位数字" : "等待说出尾号 / 户名 / 台区");
        LinearLayout.LayoutParams pvLp = new LinearLayout.LayoutParams(-1, -2);
        pvLp.setMargins(0, Math.round(10 * density), 0, Math.round(10 * density));
        container.addView(previewView, pvLp);

        EditText dictationInput = new EditText(activity);
        dictationInput.setSingleLine(true);
        dictationInput.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        dictationInput.setHint("也可点输入法麦克风说话（如“幺零三八四”）");
        dictationInput.setTextSize(14f);
        container.addView(dictationInput, new LinearLayout.LayoutParams(-1, -2));

        final SpeechRecognizer[] recHolder = {null};
        final boolean[] engineAuthIssue = {false};
        final boolean[] handled = {false};

        final AlertDialog[] dialogHolder = {null};

        final Runnable destroyRecognizer = () -> {
            if (recHolder[0] != null) {
                try { recHolder[0].cancel(); } catch (Throwable ignored) {}
                try { recHolder[0].destroy(); } catch (Throwable ignored) {}
                recHolder[0] = null;
            }
        };

        final Runnable focusIme = () -> {
            dictationInput.requestFocus();
            dictationInput.post(() -> {
                try {
                    InputMethodManager imm = (InputMethodManager) activity.getSystemService(Context.INPUT_METHOD_SERVICE);
                    if (imm != null) imm.showSoftInput(dictationInput, InputMethodManager.SHOW_IMPLICIT);
                } catch (Throwable ignored) {}
            });
        };

        dictationInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                String raw = s == null ? "" : s.toString().trim();
                if (raw.isEmpty()) {
                    previewView.setText(digitsOnly ? "等待说出后 4–8 位数字" : "等待说出尾号 / 户名 / 台区");
                    return;
                }
                SpokenDigitsParser.Result parsed = SpokenDigitsParser.parseCandidates(Collections.singletonList(raw));
                if (parsed.isDigits) {
                    previewView.setText("提取数字：" + parsed.text);
                } else {
                    previewView.setText(digitsOnly ? ("未识别到数字：" + raw) : ("搜索关键词：" + parsed.text));
                }
            }
        });

        final Runnable submitManual = () -> {
            if (handled[0]) return;
            String raw = dictationInput.getText() == null ? "" : dictationInput.getText().toString().trim();
            if (raw.isEmpty()) return;
            SpokenDigitsParser.Result parsed = SpokenDigitsParser.parseCandidates(Collections.singletonList(raw));
            if (digitsOnly && (!parsed.isDigits || parsed.text.length() < 4)) {
                statusView.setTextColor(Color.rgb(164, 68, 63));
                statusView.setText("请输入或说出至少 4 位电表尾号数字");
                return;
            }
            handled[0] = true;
            destroyRecognizer.run();
            if (dialogHolder[0] != null) try { dialogHolder[0].dismiss(); } catch (Throwable ignored) {}
            if (callback != null) callback.onResult(parsed);
        };

        dictationInput.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                submitManual.run();
                return true;
            }
            return false;
        });

        final boolean hasAudioPerm = activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED;
        final boolean hasService = SpeechRecognizer.isRecognitionAvailable(activity);

        final Runnable[] startListening = new Runnable[1];
        startListening[0] = () -> {
            destroyRecognizer.run();
            if (!hasAudioPerm || !hasService) {
                engineAuthIssue[0] = hasService && !hasAudioPerm;
                statusView.setTextColor(Color.rgb(146, 64, 14));
                statusView.setText(hasService
                        ? "未授予定位/录音权限，可直接点下方输入法麦克风说话（搜狗/百度/讯飞输入法都支持）"
                        : "当前系统未提供语音引擎，请直接点下方输入法麦克风说话");
                focusIme.run();
                return;
            }
            try {
                SpeechRecognizer sr = SpeechRecognizer.createSpeechRecognizer(activity);
                recHolder[0] = sr;
                sr.setRecognitionListener(new RecognitionListener() {
                    @Override public void onReadyForSpeech(Bundle params) {
                        statusView.setTextColor(Color.rgb(22, 116, 99));
                        statusView.setText("🎤 正在聆听，请直接说出电表后 5 位…");
                    }
                    @Override public void onBeginningOfSpeech() {
                        statusView.setText("🎤 正在识别中…");
                    }
                    @Override public void onRmsChanged(float rmsdB) {}
                    @Override public void onBufferReceived(byte[] buffer) {}
                    @Override public void onEndOfSpeech() {
                        statusView.setText("正在转换数字…");
                    }
                    @Override public void onError(int error) {
                        destroyRecognizer.run();
                        boolean authLike = (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS
                                || error == SpeechRecognizer.ERROR_NETWORK
                                || error == SpeechRecognizer.ERROR_NETWORK_TIMEOUT
                                || error == SpeechRecognizer.ERROR_SERVER
                                || error == SpeechRecognizer.ERROR_CLIENT);
                        engineAuthIssue[0] = authLike;
                        statusView.setTextColor(Color.rgb(164, 68, 63));
                        statusView.setText(errorMessage(error));
                        updateNeutralButton(dialogHolder[0], engineAuthIssue[0]);
                        focusIme.run();
                    }
                    @Override public void onResults(Bundle results) {
                        if (handled[0]) return;
                        ArrayList<String> matches = results == null ? null : results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                        SpokenDigitsParser.Result parsed = SpokenDigitsParser.parseCandidates(matches);
                        if (parsed.text.isEmpty() || (digitsOnly && (!parsed.isDigits || parsed.text.length() < 4))) {
                            statusView.setTextColor(Color.rgb(146, 64, 14));
                            statusView.setText("未听清有效数字，可点「重听」或直接用输入法麦克风说话");
                            if (!parsed.rawText.isEmpty()) dictationInput.setText(parsed.rawText);
                            destroyRecognizer.run();
                            updateNeutralButton(dialogHolder[0], false);
                            focusIme.run();
                            return;
                        }
                        handled[0] = true;
                        destroyRecognizer.run();
                        if (dialogHolder[0] != null) try { dialogHolder[0].dismiss(); } catch (Throwable ignored) {}
                        if (callback != null) callback.onResult(parsed);
                    }
                    @Override public void onPartialResults(Bundle partialResults) {
                        ArrayList<String> matches = partialResults == null ? null : partialResults.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                        if (matches == null || matches.isEmpty()) return;
                        SpokenDigitsParser.Result parsed = SpokenDigitsParser.parseCandidates(matches);
                        if (parsed.isDigits) {
                            previewView.setText("识别中：" + parsed.text);
                        } else if (!parsed.rawText.isEmpty()) {
                            previewView.setText("识别中：" + parsed.rawText);
                        }
                    }
                    @Override public void onEvent(int eventType, Bundle params) {}
                });
                Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
                intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
                intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN");
                intent.putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, activity.getPackageName());
                intent.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
                intent.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5);
                sr.startListening(intent);
            } catch (Throwable t) {
                destroyRecognizer.run();
                engineAuthIssue[0] = true;
                statusView.setTextColor(Color.rgb(164, 68, 63));
                statusView.setText("系统语音引擎暂不可用，请直接点下方键盘麦克风说话");
                focusIme.run();
            }
        };

        AlertDialog dialog = new AlertDialog.Builder(activity)
                .setTitle(title)
                .setView(container)
                .setPositiveButton("立即查表", null)
                .setNeutralButton("重听", null)
                .setNegativeButton("取消", null)
                .create();
        dialogHolder[0] = dialog;
        dialog.setOnDismissListener(d -> {
            destroyRecognizer.run();
            if (!handled[0] && callback != null) {
                handled[0] = true;
                callback.onDismiss();
            }
        });
        dialog.setOnShowListener(d -> {
            Button pos = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
            if (pos != null) pos.setOnClickListener(v -> submitManual.run());
            Button neu = dialog.getButton(AlertDialog.BUTTON_NEUTRAL);
            if (neu != null) {
                neu.setOnClickListener(v -> {
                    if (engineAuthIssue[0]) {
                        openSpeechEngineSettings(activity);
                    } else {
                        startListening[0].run();
                    }
                });
            }
            startListening[0].run();
            updateNeutralButton(dialog, engineAuthIssue[0]);
        });
        dialog.show();
    }

    private static void updateNeutralButton(AlertDialog dialog, boolean authIssue) {
        if (dialog == null) return;
        Button neu = dialog.getButton(AlertDialog.BUTTON_NEUTRAL);
        if (neu != null) neu.setText(authIssue ? "授权引擎" : "重听");
    }

    private static void openSpeechEngineSettings(Activity activity) {
        try {
            activity.getPackageManager().getPackageInfo("com.xiaomi.mibrain.speech", 0);
            Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:com.xiaomi.mibrain.speech"));
            activity.startActivity(i);
            return;
        } catch (Throwable ignored) {}
        try {
            activity.startActivity(new Intent(Settings.ACTION_VOICE_INPUT_SETTINGS));
        } catch (ActivityNotFoundException ignored) {
            try {
                activity.startActivity(new Intent(Settings.ACTION_SETTINGS));
            } catch (Throwable ignored2) {}
        }
    }

    private static String errorMessage(int error) {
        switch (error) {
            case SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS:
                return "系统语音引擎未获授权（可点「授权引擎」或直接用下方键盘麦克风说话）";
            case SpeechRecognizer.ERROR_NETWORK:
            case SpeechRecognizer.ERROR_NETWORK_TIMEOUT:
                return "系统语音引擎需要联网，请直接点下方键盘麦克风说话或用「输后5位」";
            case SpeechRecognizer.ERROR_NO_MATCH:
            case SpeechRecognizer.ERROR_SPEECH_TIMEOUT:
                return "暂未听清声音，可点「重听」或直接用下方键盘麦克风说话";
            case SpeechRecognizer.ERROR_AUDIO:
                return "麦克风被占用，请关闭其他录音应用后重试";
            default:
                return "小米系统语音引擎暂不可用（错误码 " + error + "），可直接点下方键盘麦克风说话";
        }
    }
}
