package com.benjaminwan.ocrlibrary;

import android.content.Context;
import android.content.res.AssetManager;
import android.graphics.Bitmap;

/** Zero-Kotlin pure-Java JNI bridge for RapidOcrAndroidOnnx 1.3.0 (PP-OCRv3 ONNX). */
public final class OcrEngine {
    public static final String DET_MODEL = "ch_PP-OCRv3_det_infer.onnx";
    public static final String CLS_MODEL = "ch_ppocr_mobile_v2.0_cls_infer.onnx";
    public static final String REC_MODEL = "ch_PP-OCRv3_rec_infer.onnx";
    public static final String KEYS_FILE = "ppocr_keys_v1.txt";

    public OcrEngine(Context context) {
        if (context == null) throw new IllegalArgumentException("context is null");
        try {
            System.loadLibrary("onnxruntime");
        } catch (UnsatisfiedLinkError ignored) {
            // Some builds resolve libonnxruntime.so transitively when loading RapidOcr.
        }
        System.loadLibrary("RapidOcr");
        int threads = Math.min(4, Math.max(2, Runtime.getRuntime().availableProcessors() / 2));
        boolean ok = init(context.getAssets(), threads, DET_MODEL, CLS_MODEL, REC_MODEL, KEYS_FILE);
        if (!ok) {
            throw new IllegalStateException("RapidOCR native init failed");
        }
    }

    public final native boolean init(
            AssetManager assetManager,
            int numThread,
            String detName,
            String clsName,
            String recName,
            String keysName
    );

    public final native OcrResult detect(
            Bitmap input,
            Bitmap output,
            int padding,
            int maxSideLen,
            float boxScoreThresh,
            float boxThresh,
            float unClipRatio,
            boolean doAngle,
            boolean mostAngle
    );

    public final native double benchmark(Bitmap input, int loop);
}
