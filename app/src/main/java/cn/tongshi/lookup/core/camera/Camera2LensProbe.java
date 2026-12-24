package cn.tongshi.lookup.core.camera;

import android.content.Context;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.os.Build;
import android.util.Range;
import android.util.SizeF;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Probes Camera2 logical and hidden physical rear lenses (API 28+).
 * On devices like Xiaomi 14 HyperOS, Camera1 hides the 0.6x ultrawide and 3.2x telephoto
 * behind a single logical camera ID; this probe surfaces true focal lengths & zoom range.
 */
public final class Camera2LensProbe {
    public static final class LensInfo {
        public final String logicalId;
        public final String physicalId; // empty when same as logicalId
        public final float focalMm;
        public final float eq35mm;
        public final String label;
        public final float minZoom;
        public final float maxZoom;
        public final boolean supportsZoomRatio;

        public LensInfo(String logicalId, String physicalId, float focalMm, float eq35mm,
                        String label, float minZoom, float maxZoom, boolean supportsZoomRatio) {
            this.logicalId = logicalId;
            this.physicalId = physicalId;
            this.focalMm = focalMm;
            this.eq35mm = eq35mm;
            this.label = label;
            this.minZoom = minZoom;
            this.maxZoom = maxZoom;
            this.supportsZoomRatio = supportsZoomRatio;
        }

        public JSONObject toJson() throws JSONException {
            return new JSONObject()
                    .put("logicalId", logicalId)
                    .put("physicalId", physicalId)
                    .put("focalMm", round1(focalMm))
                    .put("eq35mm", round1(eq35mm))
                    .put("label", label)
                    .put("minZoom", round2(minZoom))
                    .put("maxZoom", round2(maxZoom))
                    .put("supportsZoomRatio", supportsZoomRatio);
        }
    }

    private Camera2LensProbe() {}

    public static List<LensInfo> probeBackLenses(Context ctx) {
        List<LensInfo> out = new ArrayList<>();
        CameraManager cm = (CameraManager) ctx.getSystemService(Context.CAMERA_SERVICE);
        if (cm == null) return out;
        try {
            for (String id : cm.getCameraIdList()) {
                CameraCharacteristics cc = cm.getCameraCharacteristics(id);
                Integer facing = cc.get(CameraCharacteristics.LENS_FACING);
                if (facing == null || facing != CameraCharacteristics.LENS_FACING_BACK) continue;

                float minZ = 1.0f;
                float maxZ = 1.0f;
                boolean hasZoomRatio = false;
                if (Build.VERSION.SDK_INT >= 30) {
                    Range<Float> zr = cc.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE);
                    if (zr != null) {
                        minZ = zr.getLower();
                        maxZ = zr.getUpper();
                        hasZoomRatio = true;
                    }
                }
                if (!hasZoomRatio) {
                    Float maxDigital = cc.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM);
                    if (maxDigital != null && maxDigital > 1f) maxZ = maxDigital;
                }

                // Discover physical sub-cameras behind logical multi-camera (API 28+)
                List<LensInfo> physicals = new ArrayList<>();
                if (Build.VERSION.SDK_INT >= 28) {
                    Set<String> physIds = cc.getPhysicalCameraIds();
                    if (physIds != null && !physIds.isEmpty()) {
                        for (String pid : physIds) {
                            try {
                                CameraCharacteristics pcc = cm.getCameraCharacteristics(pid);
                                float focal = firstFocal(pcc);
                                float eq35 = computeEq35mm(pcc, focal);
                                String label = labelForEq35(eq35);
                                physicals.add(new LensInfo(id, pid, focal, eq35, label, minZ, maxZ, hasZoomRatio));
                            } catch (Throwable ignored) {}
                        }
                    }
                }

                if (!physicals.isEmpty()) {
                    Collections.sort(physicals, Comparator.comparingDouble(l -> l.eq35mm));
                    out.addAll(physicals);
                } else {
                    float focal = firstFocal(cc);
                    float eq35 = computeEq35mm(cc, focal);
                    out.add(new LensInfo(id, "", focal, eq35, labelForEq35(eq35), minZ, maxZ, hasZoomRatio));
                }
            }
        } catch (Throwable ignored) {}
        return out;
    }

    public static JSONObject probeSummaryJson(Context ctx) throws JSONException {
        List<LensInfo> lenses = probeBackLenses(ctx);
        JSONArray arr = new JSONArray();
        String primaryLogical = "0";
        float minZoom = 1.0f, maxZoom = 1.0f;
        boolean hasZoomRatio = false;
        for (int i = 0; i < lenses.size(); i++) {
            LensInfo l = lenses.get(i);
            arr.put(l.toJson());
            if (i == 0) {
                primaryLogical = l.logicalId;
                minZoom = l.minZoom;
                maxZoom = l.maxZoom;
                hasZoomRatio = l.supportsZoomRatio;
            }
        }
        return new JSONObject()
                .put("sdkInt", Build.VERSION.SDK_INT)
                .put("lensCount", lenses.size())
                .put("primaryLogicalId", primaryLogical)
                .put("minZoom", round2(minZoom))
                .put("maxZoom", round2(maxZoom))
                .put("supportsZoomRatio", hasZoomRatio)
                .put("lenses", arr);
    }

    private static float firstFocal(CameraCharacteristics cc) {
        float[] focals = cc.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
        return (focals != null && focals.length > 0) ? focals[0] : 4.0f;
    }

    private static float computeEq35mm(CameraCharacteristics cc, float focalMm) {
        SizeF sensor = cc.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
        if (sensor == null || sensor.getWidth() <= 0 || sensor.getHeight() <= 0) {
            return focalMm * 5.6f;
        }
        double diag = Math.sqrt(sensor.getWidth() * sensor.getWidth() + sensor.getHeight() * sensor.getHeight());
        return (float) (focalMm * (43.27 / diag));
    }

    private static String labelForEq35(float eq35) {
        if (eq35 < 19f) return "超广";
        if (eq35 < 34f) return "主摄";
        if (eq35 < 60f) return "中焦";
        if (eq35 < 105f) return String.format(Locale.ROOT, "长焦(%.0fmm)", eq35);
        return String.format(Locale.ROOT, "潜望(%.0fmm)", eq35);
    }

    private static double round1(float v) { return Math.round(v * 10.0) / 10.0; }
    private static double round2(float v) { return Math.round(v * 100.0) / 100.0; }
}
