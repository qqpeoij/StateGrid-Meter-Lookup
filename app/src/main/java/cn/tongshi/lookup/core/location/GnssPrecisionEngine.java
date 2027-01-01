package cn.tongshi.lookup.core.location;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.location.GnssStatus;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import cn.tongshi.lookup.CoordTransform;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Dual-stage "Fast First, Precision Silently Later" GNSS engine:
 * - Stage 1 (0.2-1.8s, zero foreground waiting): Returns fresh GPS_PROVIDER if warm,
 *   otherwise accepts fresh Wi-Fi/Cell hybrid (NETWORK_PROVIDER / FUSED_PROVIDER) just like AMap.
 * - Stage 2 (silent background, up to 35s): Keeps GPS_PROVIDER running quietly to upgrade
 *   accuracy down to 2-5m, protected by walk-away drift guard (<= max(60m, initAcc * 1.8))
 *   and single-target cancellation so battery stays cool and manual pins are never overwritten.
 */
public final class GnssPrecisionEngine {
    public static final class FixSample {
        public final double lat;
        public final double lng;
        public final double accuracy;
        public final long elapsedMs;

        public FixSample(double lat, double lng, double accuracy, long elapsedMs) {
            this.lat = lat;
            this.lng = lng;
            this.accuracy = accuracy;
            this.elapsedMs = elapsedMs;
        }
    }

    public static final class ConvergedFix {
        public final double lat;
        public final double lng;
        public final double accuracy;
        public final int sampleCount;
        public final int usedSats;
        public final int beidouSats;

        public ConvergedFix(double lat, double lng, double accuracy, int sampleCount, int usedSats, int beidouSats) {
            this.lat = lat;
            this.lng = lng;
            this.accuracy = accuracy;
            this.sampleCount = sampleCount;
            this.usedSats = usedSats;
            this.beidouSats = beidouSats;
        }
    }

    public interface FixCallback {
        void onFix(ConvergedFix fix);
        void onFail(String reason);
    }

    public interface AutoScanCallback {
        void onFix(double lat, double lng, double accuracy, String source, long elapsedMs, boolean isUpgrade);
        void onFail(String code, String reason, long elapsedMs);
    }

    public interface FastHybridCallback {
        void onFastFix(double lat, double lng, double accuracy, String source, boolean alreadyPrecise);
        void onSilentUpgrade(double lat, double lng, double accuracy, int sampleCount, int usedSats, int beidouSats);
        void onUpgradeEnded(boolean upgraded);
        void onFail(String reason);
    }

    public interface ConvergenceCallback {
        void onProgress(int sampleCount, int targetSamples, double lat, double lng, double estAcc, int usedSats, int beidouSats, int totalSats);
        void onComplete(ConvergedFix fix);
        void onFail(String reason);
    }

    private static volatile GnssPrecisionEngine instance;
    private final Context appContext;
    private final LocationManager lm;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final List<FixSample> warmSamples = new ArrayList<>();
    private final List<FixSample> sessionSamples = new ArrayList<>();
    private final List<FixSample> upgradeSamples = new ArrayList<>();

    private boolean warming;
    private int warmRefs;
    private volatile int usedSats;
    private volatile int totalSats;
    private volatile int beidouUsedSats;

    private LocationListener warmListener;
    private GnssStatus.Callback gnssCallback;

    private boolean sessionActive;
    private LocationListener sessionListener;
    private ConvergenceCallback sessionCb;
    private Runnable sessionTimeoutTask;
    private Runnable sessionTickTask;

    // Silent background Stage-2 upgrade state (strictly single active target)
    private boolean upgradeActive;
    private int upgradeToken;
    private FastHybridCallback upgradeCb;
    private LocationListener upgradeNetListener;
    private LocationListener upgradeGpsListener;
    private Runnable upgradeFastDeadlineTask;
    private Runnable upgradeHardTimeoutTask;
    private Runnable upgradeEndTask;
    private boolean fastDelivered;
    private boolean anyUpgraded;
    private double anchorLat, anchorLng, anchorAcc, currentBestAcc;
    private Location pendingNetCandidate;

    private static final int TARGET_SAMPLES = 5;
    private static final long MAX_STALE_LAST_KNOWN_MS = 5_000L;
    private static final long MAX_HYBRID_CACHE_MS = 25_000L;
    private static final float MAX_LAST_KNOWN_ACC = 8.0f;
    private static final float MAX_HYBRID_ACC = 200.0f;
    private static final long SESSION_TIMEOUT_MS = 25_000L;
    private static final long FAST_WAIT_GRACE_MS = 1_500L;
    private static final long FAST_HARD_TIMEOUT_MS = 8_000L;
    private static final long SILENT_UPGRADE_MS = 35_000L;

    private GnssPrecisionEngine(Context ctx) {
        this.appContext = ctx.getApplicationContext();
        this.lm = (LocationManager) this.appContext.getSystemService(Context.LOCATION_SERVICE);
    }

    public static GnssPrecisionEngine getInstance(Context ctx) {
        if (instance == null) {
            synchronized (GnssPrecisionEngine.class) {
                if (instance == null) instance = new GnssPrecisionEngine(ctx);
            }
        }
        return instance;
    }

    public static boolean hasFinePermission(Context ctx) {
        return ctx != null && ctx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    public static boolean isCoarseOnly(Context ctx) {
        if (ctx == null) return false;
        return !hasFinePermission(ctx)
                && ctx.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    public int getUsedSats() { return usedSats; }
    public int getTotalSats() { return totalSats; }
    public int getBeidouUsedSats() { return beidouUsedSats; }

    /** Pure-Java weighted centroid with median outlier rejection (unit-testable without Android). */
    public static ConvergedFix computeWeightedFix(List<FixSample> samples, int usedSats, int beidouSats) {
        if (samples == null || samples.isEmpty()) return null;
        List<Double> lats = new ArrayList<>(samples.size());
        List<Double> lngs = new ArrayList<>(samples.size());
        List<Double> accs = new ArrayList<>(samples.size());
        for (FixSample s : samples) {
            if (s == null || Double.isNaN(s.lat) || Double.isNaN(s.lng) || s.accuracy <= 0) continue;
            lats.add(s.lat);
            lngs.add(s.lng);
            accs.add(s.accuracy);
        }
        if (lats.isEmpty()) return null;
        if (lats.size() == 1) {
            FixSample only = samples.get(0);
            return new ConvergedFix(only.lat, only.lng, only.accuracy, 1, usedSats, beidouSats);
        }
        Collections.sort(lats);
        Collections.sort(lngs);
        Collections.sort(accs);
        double medLat = median(lats);
        double medLng = median(lngs);
        double medAcc = median(accs);
        double gateM = Math.max(12.0, 2.2 * medAcc);

        List<FixSample> kept = new ArrayList<>(samples.size());
        for (FixSample s : samples) {
            if (s == null || s.accuracy <= 0) continue;
            if (samples.size() >= 3) {
                double d = CoordTransform.haversineMeters(medLat, medLng, s.lat, s.lng);
                if (d > gateM) continue;
            }
            kept.add(s);
        }
        if (kept.isEmpty()) kept.addAll(samples);

        double sumW = 0.0, wLat = 0.0, wLng = 0.0;
        double keptMinAcc = Double.MAX_VALUE;
        for (FixSample s : kept) {
            double clampedAcc = Math.max(1.5, s.accuracy);
            double w = 1.0 / (clampedAcc * clampedAcc);
            sumW += w;
            wLat += s.lat * w;
            wLng += s.lng * w;
            if (s.accuracy < keptMinAcc) keptMinAcc = s.accuracy;
        }
        if (sumW <= 0) return null;
        double estAcc = 1.0 / Math.sqrt(sumW);
        double floor = Math.max(1.5, keptMinAcc * 0.72);
        if (estAcc < floor) estAcc = floor;
        if (estAcc > keptMinAcc) estAcc = keptMinAcc;
        return new ConvergedFix(wLat / sumW, wLng / sumW, estAcc, kept.size(), usedSats, beidouSats);
    }

    /** Pure-Java eligibility test for silent Stage-2 GPS upgrade (anti walk-away drift + better accuracy). */
    public static boolean shouldAcceptSilentUpgrade(double anchorLat, double anchorLng, double anchorAcc,
                                                    double currentBestAcc, double newLat, double newLng, double newAcc) {
        if (newAcc <= 0 || newAcc > 35.0) return false;
        double maxDriftM = Math.max(60.0, Math.max(0.0, anchorAcc) * 1.8);
        double driftM = CoordTransform.haversineMeters(anchorLat, anchorLng, newLat, newLng);
        if (driftM > maxDriftM) return false;
        return newAcc < currentBestAcc - 1.5 || (newAcc <= 6.0 && newAcc < currentBestAcc);
    }

    private static double median(List<Double> sorted) {
        int n = sorted.size();
        if (n % 2 == 1) return sorted.get(n / 2);
        return (sorted.get(n / 2 - 1) + sorted.get(n / 2)) * 0.5;
    }

    public static long fixAgeMs(Location loc) {
        if (loc == null) return Long.MAX_VALUE;
        try {
            long nanos = loc.getElapsedRealtimeNanos();
            if (nanos > 0) {
                return Math.max(0L, SystemClock.elapsedRealtime() - (nanos / 1_000_000L));
            }
        } catch (Throwable ignored) {}
        return Math.max(0L, System.currentTimeMillis() - loc.getTime());
    }

    private static boolean isValidSatelliteLocation(Location loc) {
        if (loc == null) return false;
        String prov = loc.getProvider();
        if (prov != null && !LocationManager.GPS_PROVIDER.equalsIgnoreCase(prov)
                && !"fused".equalsIgnoreCase(prov)) {
            return false;
        }
        if (LocationManager.NETWORK_PROVIDER.equalsIgnoreCase(prov)
                || LocationManager.PASSIVE_PROVIDER.equalsIgnoreCase(prov)) {
            return false;
        }
        float acc = loc.getAccuracy();
        if (acc <= 0f || acc > 60f) return false;
        double lat = loc.getLatitude(), lng = loc.getLongitude();
        return !Double.isNaN(lat) && !Double.isNaN(lng) && Math.abs(lat) <= 90 && Math.abs(lng) <= 180;
    }

    private static boolean isValidHybridLocation(Location loc) {
        if (loc == null) return false;
        float acc = loc.getAccuracy();
        if (acc <= 0f || acc > MAX_HYBRID_ACC) return false;
        double lat = loc.getLatitude(), lng = loc.getLongitude();
        return !Double.isNaN(lat) && !Double.isNaN(lng) && Math.abs(lat) <= 90 && Math.abs(lng) <= 180;
    }

    private synchronized void pushWarmSample(Location loc) {
        if (!isValidSatelliteLocation(loc)) return;
        long nowEl = SystemClock.elapsedRealtime();
        long age = fixAgeMs(loc);
        long sampleEl = Math.max(0L, nowEl - age);
        warmSamples.add(new FixSample(loc.getLatitude(), loc.getLongitude(), loc.getAccuracy(), sampleEl));
        while (warmSamples.size() > 10) warmSamples.remove(0);
    }

    public synchronized ConvergedFix getBestWarmFix(long maxAgeMs) {
        long nowEl = SystemClock.elapsedRealtime();
        List<FixSample> recent = new ArrayList<>();
        for (FixSample s : warmSamples) {
            if (nowEl - s.elapsedMs <= maxAgeMs) recent.add(s);
        }
        if (!recent.isEmpty()) {
            return computeWeightedFix(recent, usedSats, beidouUsedSats);
        }
        if (lm != null && hasFinePermission(appContext)) {
            try {
                Location last = lm.getLastKnownLocation(LocationManager.GPS_PROVIDER);
                if (isValidSatelliteLocation(last)
                        && fixAgeMs(last) <= Math.min(maxAgeMs, MAX_STALE_LAST_KNOWN_MS)
                        && last.getAccuracy() <= MAX_LAST_KNOWN_ACC) {
                    return new ConvergedFix(last.getLatitude(), last.getLongitude(), last.getAccuracy(),
                            1, usedSats, beidouUsedSats);
                }
            } catch (RuntimeException ignored) {}
        }
        return null;
    }

    @SuppressWarnings("MissingPermission")
    public void startWarmup() {
        main.post(() -> {
            if (lm == null || !hasFinePermission(appContext)) return;
            warmRefs++;
            if (warming) return;
            try {
                if (!lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) return;
                warming = true;
                warmListener = new LocationListener() {
                    @Override public void onLocationChanged(Location loc) { pushWarmSample(loc); }
                    @Override public void onStatusChanged(String p, int s, Bundle e) {}
                    @Override public void onProviderEnabled(String p) {}
                    @Override public void onProviderDisabled(String p) {}
                };
                lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 500L, 0f, warmListener, Looper.getMainLooper());
                registerGnssCallbackIfNeeded();
            } catch (Throwable ignored) {
                warming = false;
            }
        });
    }

    public void stopWarmup() {
        main.post(() -> {
            if (warmRefs > 0) warmRefs--;
            if (warmRefs > 0 || !warming) return;
            warming = false;
            if (lm != null && warmListener != null) {
                try { lm.removeUpdates(warmListener); } catch (Throwable ignored) {}
            }
            warmListener = null;
            unregisterGnssCallbackIfIdle();
        });
    }

    /** Delays stopping GNSS warmup so quick scan-to-main transitions keep hot satellite frames alive. */
    public void stopWarmupDelayed(long delayMs) {
        if (delayMs <= 0L) {
            stopWarmup();
            return;
        }
        main.postDelayed(this::stopWarmup, delayMs);
    }

    @SuppressWarnings("MissingPermission")
    private void registerGnssCallbackIfNeeded() {
        if (lm == null || gnssCallback != null || Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return;
        try {
            gnssCallback = new GnssStatus.Callback() {
                @Override public void onSatelliteStatusChanged(GnssStatus status) {
                    int total = status.getSatelliteCount();
                    int used = 0, bds = 0;
                    for (int i = 0; i < total; i++) {
                        if (status.usedInFix(i)) {
                            used++;
                            if (status.getConstellationType(i) == GnssStatus.CONSTELLATION_BEIDOU) {
                                bds++;
                            }
                        }
                    }
                    totalSats = total;
                    usedSats = used;
                    beidouUsedSats = bds;
                }
            };
            lm.registerGnssStatusCallback(gnssCallback, main);
        } catch (Throwable ignored) {
            gnssCallback = null;
        }
    }

    private void unregisterGnssCallbackIfIdle() {
        if (warming || sessionActive || upgradeActive) return;
        if (lm != null && gnssCallback != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            try { lm.unregisterGnssStatusCallback(gnssCallback); } catch (Throwable ignored) {}
        }
        gnssCallback = null;
    }

    /**
     * Stage-1 instant Wi-Fi/Cell/Fused hybrid fix (< 1.5s, zero UI stall) +
     * Stage-2 silent background GPS_PROVIDER upgrade (up to 35s, walk-away drift guarded).
     */
    @SuppressWarnings("MissingPermission")
    public void startFastHybridThenSilentUpgrade(final FastHybridCallback cb) {
        main.post(() -> {
            cancelSilentUpgradeInternal();
            if (!hasFinePermission(appContext)) {
                cb.onFail(isCoarseOnly(appContext)
                        ? "当前仅授予了模糊位置权限，请在系统设置中开启「确切位置」"
                        : "未授予位置权限，无法记录坐标");
                return;
            }
            if (lm == null) {
                cb.onFail("设备不支持定位");
                return;
            }
            final boolean gpsEnabled = lm.isProviderEnabled(LocationManager.GPS_PROVIDER);
            final boolean netEnabled = lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER);
            if (!gpsEnabled && !netEnabled) {
                cb.onFail("请先开启手机定位服务");
                return;
            }

            final int myToken = ++upgradeToken;
            upgradeActive = true;
            upgradeCb = cb;
            fastDelivered = false;
            anyUpgraded = false;
            pendingNetCandidate = null;
            upgradeSamples.clear();

            // 1. If a fresh warm pure-satellite fix is already available, deliver immediately!
            ConvergedFix warm = getBestWarmFix(8_000L);
            if (warm != null && warm.accuracy <= 10.0) {
                fastDelivered = true;
                anchorLat = warm.lat;
                anchorLng = warm.lng;
                anchorAcc = warm.accuracy;
                currentBestAcc = warm.accuracy;
                boolean doneNow = warm.accuracy <= 3.5;
                cb.onFastFix(warm.lat, warm.lng, warm.accuracy, "gnss", doneNow);
                if (doneNow) {
                    finishSilentUpgrade(myToken, false);
                    return;
                }
                startSilentGpsTail(myToken, 20_000L);
                return;
            }

            // 2. Check fresh cached NETWORK_PROVIDER / FUSED_PROVIDER (<= 25s old) for near-instant indoor response
            Location cachedHybrid = findFreshHybridCache();
            if (cachedHybrid != null) {
                if (gpsEnabled) {
                    startSilentGpsTail(myToken, SILENT_UPGRADE_MS);
                }
                deliverFastHybrid(myToken, cachedHybrid.getLatitude(), cachedHybrid.getLongitude(),
                        cachedHybrid.getAccuracy(), "network", upgradeGpsListener != null);
                return;
            }

            // 3. No fresh cache: register GPS_PROVIDER first so gpsListening is accurately known before NETWORK races
            if (gpsEnabled) {
                registerGnssCallbackIfNeeded();
                upgradeGpsListener = new LocationListener() {
                    @Override public void onLocationChanged(Location loc) {
                        if (!upgradeActive || myToken != upgradeToken || !isValidSatelliteLocation(loc)) return;
                        pushWarmSample(loc);
                        if (!fastDelivered) {
                            upgradeSamples.add(new FixSample(loc.getLatitude(), loc.getLongitude(), loc.getAccuracy(), SystemClock.elapsedRealtime()));
                            boolean wantMore = loc.getAccuracy() > 3.5;
                            deliverFastHybrid(myToken, loc.getLatitude(), loc.getLongitude(),
                                    loc.getAccuracy(), "gnss", wantMore);
                            stopNetListener();
                            return;
                        }
                        handleSilentGpsFrame(myToken, loc);
                    }
                    @Override public void onStatusChanged(String p, int s, Bundle e) {}
                    @Override public void onProviderEnabled(String p) {}
                    @Override public void onProviderDisabled(String p) {}
                };
                try {
                    lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 500L, 0f, upgradeGpsListener, Looper.getMainLooper());
                } catch (Throwable ignored) {
                    upgradeGpsListener = null;
                }
            }
            final boolean gpsListening = (upgradeGpsListener != null);

            if (netEnabled) {
                upgradeNetListener = new LocationListener() {
                    @Override public void onLocationChanged(Location loc) {
                        if (!upgradeActive || myToken != upgradeToken || !isValidHybridLocation(loc)) return;
                        pendingNetCandidate = loc;
                        if (!fastDelivered) {
                            stopNetListener();
                            deliverFastHybrid(myToken, loc.getLatitude(), loc.getLongitude(),
                                    loc.getAccuracy(), "network", gpsListening);
                        }
                    }
                    @Override public void onStatusChanged(String p, int s, Bundle e) {}
                    @Override public void onProviderEnabled(String p) {}
                    @Override public void onProviderDisabled(String p) {}
                };
                try {
                    lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 500L, 0f, upgradeNetListener, Looper.getMainLooper());
                } catch (Throwable ignored) {
                    upgradeNetListener = null;
                }
            }

            upgradeFastDeadlineTask = () -> {
                if (!upgradeActive || myToken != upgradeToken || fastDelivered) return;
                if (pendingNetCandidate != null) {
                    Location cand = pendingNetCandidate;
                    stopNetListener();
                    deliverFastHybrid(myToken, cand.getLatitude(), cand.getLongitude(),
                            cand.getAccuracy(), "network", gpsListening);
                } else {
                    // Fallback to slightly older network cache (<= 5 min) just so UI doesn't stall indoors
                    Location fallbackNet = findFallbackNetworkCache(300_000L);
                    if (fallbackNet != null) {
                        stopNetListener();
                        deliverFastHybrid(myToken, fallbackNet.getLatitude(), fallbackNet.getLongitude(),
                                fallbackNet.getAccuracy(), "network", gpsListening);
                    }
                }
            };
            main.postDelayed(upgradeFastDeadlineTask, FAST_WAIT_GRACE_MS);

            upgradeHardTimeoutTask = () -> {
                if (!upgradeActive || myToken != upgradeToken || fastDelivered) return;
                FastHybridCallback failCb = upgradeCb;
                cancelSilentUpgradeInternal();
                if (failCb != null) failCb.onFail("暂未获取到当前位置，请确认已开启 Wi-Fi/定位或点「微调」手动选点");
            };
            main.postDelayed(upgradeHardTimeoutTask, FAST_HARD_TIMEOUT_MS);
        });
    }

    @SuppressWarnings("MissingPermission")
    private void startSilentGpsTail(final int myToken, long durationMs) {
        if (lm == null || !lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
            finishSilentUpgrade(myToken, false);
            return;
        }
        registerGnssCallbackIfNeeded();
        if (upgradeGpsListener == null) {
            upgradeGpsListener = new LocationListener() {
                @Override public void onLocationChanged(Location loc) {
                    if (!upgradeActive || myToken != upgradeToken) return;
                    if (!isValidSatelliteLocation(loc)) return;
                    pushWarmSample(loc);
                    handleSilentGpsFrame(myToken, loc);
                }
                @Override public void onStatusChanged(String p, int s, Bundle e) {}
                @Override public void onProviderEnabled(String p) {}
                @Override public void onProviderDisabled(String p) {}
            };
            try {
                lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 500L, 0f, upgradeGpsListener, Looper.getMainLooper());
            } catch (Throwable ignored) {
                upgradeGpsListener = null;
                finishSilentUpgrade(myToken, false);
                return;
            }
        }
        scheduleSilentEnd(myToken, durationMs);
    }

    private void scheduleSilentEnd(final int myToken, long durationMs) {
        if (upgradeEndTask != null) main.removeCallbacks(upgradeEndTask);
        upgradeEndTask = () -> {
            if (!upgradeActive || myToken != upgradeToken) return;
            finishSilentUpgrade(myToken, anyUpgraded);
        };
        main.postDelayed(upgradeEndTask, durationMs);
    }

    private void deliverFastHybrid(int myToken, double lat, double lng, double acc, String source, boolean willUpgrade) {
        if (!upgradeActive || myToken != upgradeToken || fastDelivered) return;
        fastDelivered = true;
        anchorLat = lat;
        anchorLng = lng;
        anchorAcc = acc;
        currentBestAcc = acc;
        if (upgradeFastDeadlineTask != null) { main.removeCallbacks(upgradeFastDeadlineTask); upgradeFastDeadlineTask = null; }
        if (upgradeHardTimeoutTask != null) { main.removeCallbacks(upgradeHardTimeoutTask); upgradeHardTimeoutTask = null; }
        boolean canContinue = willUpgrade && upgradeGpsListener != null;
        if (upgradeCb != null) {
            upgradeCb.onFastFix(lat, lng, acc, source, !canContinue);
        }
        if (canContinue) {
            scheduleSilentEnd(myToken, SILENT_UPGRADE_MS);
        } else {
            finishSilentUpgrade(myToken, false);
        }
    }

    private void handleSilentGpsFrame(int myToken, Location loc) {
        upgradeSamples.add(new FixSample(loc.getLatitude(), loc.getLongitude(), loc.getAccuracy(), SystemClock.elapsedRealtime()));
        while (upgradeSamples.size() > 8) upgradeSamples.remove(0);
        ConvergedFix cur = computeWeightedFix(upgradeSamples, usedSats, beidouUsedSats);
        if (cur == null) return;
        // Walk-away drift guard: if user moved far away from initial fix, abort silent upgrade quietly!
        double maxDriftM = Math.max(60.0, Math.max(0.0, anchorAcc) * 1.8);
        double driftM = CoordTransform.haversineMeters(anchorLat, anchorLng, cur.lat, cur.lng);
        if (driftM > maxDriftM) {
            finishSilentUpgrade(myToken, anyUpgraded);
            return;
        }
        if (shouldAcceptSilentUpgrade(anchorLat, anchorLng, anchorAcc, currentBestAcc, cur.lat, cur.lng, cur.accuracy)) {
            currentBestAcc = cur.accuracy;
            anyUpgraded = true;
            if (upgradeCb != null) {
                upgradeCb.onSilentUpgrade(cur.lat, cur.lng, cur.accuracy, cur.sampleCount, cur.usedSats, cur.beidouSats);
            }
            if ((cur.accuracy <= 3.5 && upgradeSamples.size() >= 3) || upgradeSamples.size() >= 6) {
                finishSilentUpgrade(myToken, true);
            }
        }
    }

    @SuppressWarnings("MissingPermission")
    private Location findFreshHybridCache() {
        if (lm == null) return null;
        Location best = null;
        String[] providers = Build.VERSION.SDK_INT >= 31
                ? new String[]{LocationManager.FUSED_PROVIDER, LocationManager.NETWORK_PROVIDER}
                : new String[]{LocationManager.NETWORK_PROVIDER};
        for (String p : providers) {
            try {
                Location l = lm.getLastKnownLocation(p);
                if (isValidHybridLocation(l) && fixAgeMs(l) <= MAX_HYBRID_CACHE_MS) {
                    if (best == null || l.getAccuracy() < best.getAccuracy()) best = l;
                }
            } catch (RuntimeException ignored) {}
        }
        return best;
    }

    @SuppressWarnings("MissingPermission")
    private Location findFallbackNetworkCache(long maxAgeMs) {
        if (lm == null) return null;
        try {
            Location l = lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER);
            if (isValidHybridLocation(l) && fixAgeMs(l) <= maxAgeMs) return l;
        } catch (RuntimeException ignored) {}
        return null;
    }

    private void stopNetListener() {
        if (lm != null && upgradeNetListener != null) {
            try { lm.removeUpdates(upgradeNetListener); } catch (Throwable ignored) {}
        }
        upgradeNetListener = null;
    }

    private void finishSilentUpgrade(int myToken, boolean upgraded) {
        if (myToken != upgradeToken) return;
        FastHybridCallback cb = upgradeCb;
        cancelSilentUpgradeInternal();
        if (cb != null) cb.onUpgradeEnded(upgraded);
    }

    public void cancelSilentUpgrade() {
        main.post(this::cancelSilentUpgradeInternal);
    }

    private void cancelSilentUpgradeInternal() {
        upgradeActive = false;
        upgradeToken++;
        upgradeCb = null;
        pendingNetCandidate = null;
        if (upgradeFastDeadlineTask != null) { main.removeCallbacks(upgradeFastDeadlineTask); upgradeFastDeadlineTask = null; }
        if (upgradeHardTimeoutTask != null) { main.removeCallbacks(upgradeHardTimeoutTask); upgradeHardTimeoutTask = null; }
        if (upgradeEndTask != null) { main.removeCallbacks(upgradeEndTask); upgradeEndTask = null; }
        stopNetListener();
        if (lm != null && upgradeGpsListener != null) {
            try { lm.removeUpdates(upgradeGpsListener); } catch (Throwable ignored) {}
        }
        upgradeGpsListener = null;
        unregisterGnssCallbackIfIdle();
    }

    /**
     * Upgraded auto-GPS acquisition for live scanning:
     * 1. Instant warm GNSS buffer hit (<= 10s old, <= maxGpsAcc)
     * 2. Active GNSS race (up to gpsTimeoutMs, default 8s) with 2.5s satellite head-start
     * 3. Hybrid/Network fallback (<= maxHybridAcc, e.g. 65m) after 2.5s if pure satellite hasn't locked indoors/hallways
     * 4. Short silent GNSS upgrade tail (up to 12s, drift-guarded) so a satellite fix upgrades a network fallback cleanly.
     */
    @SuppressWarnings("MissingPermission")
    public void acquireAutoScanFix(final long gpsTimeoutMs, final float maxGpsAcc, final float maxHybridAcc, final AutoScanCallback cb) {
        final long t0 = SystemClock.elapsedRealtime();
        main.post(() -> {
            if (!hasFinePermission(appContext)) {
                boolean coarse = isCoarseOnly(appContext);
                cb.onFail(coarse ? "coarse_only" : "no_permission",
                        coarse ? "当前仅授予模糊位置权限，请开启确切位置" : "未授予位置权限",
                        SystemClock.elapsedRealtime() - t0);
                return;
            }
            if (lm == null) {
                cb.onFail("gps_disabled", "设备不支持定位服务", SystemClock.elapsedRealtime() - t0);
                return;
            }
            final boolean gpsEnabled = lm.isProviderEnabled(LocationManager.GPS_PROVIDER);
            final boolean netEnabled = lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER);
            if (!gpsEnabled && !netEnabled) {
                cb.onFail("gps_disabled", "请先开启手机定位（GPS）服务", SystemClock.elapsedRealtime() - t0);
                return;
            }

            // 1. Instant warm satellite cache
            ConvergedFix warm = getBestWarmFix(10_000L);
            if (warm != null && warm.accuracy <= maxGpsAcc) {
                cb.onFix(warm.lat, warm.lng, warm.accuracy, "gnss", SystemClock.elapsedRealtime() - t0, false);
                return;
            }

            final boolean[] delivered = {false};
            final boolean[] upgraded = {false};
            final boolean[] finished = {false};
            final double[] anchor = {0.0, 0.0, 999.0}; // lat, lng, bestAcc
            final Location[] bestNet = {null};
            final List<FixSample> gpsSamples = new ArrayList<>();

            // Check fresh Fused/Network cache immediately as a standby candidate (released only after 2.5s GPS head-start)
            Location cachedHybrid = findFreshHybridCache();
            if (cachedHybrid != null && cachedHybrid.getAccuracy() <= maxHybridAcc) {
                bestNet[0] = cachedHybrid;
            }

            final LocationListener[] gpsRef = {null};
            final LocationListener[] netRef = {null};
            final Runnable[] cleanupRef = {null};

            cleanupRef[0] = () -> {
                if (finished[0]) return;
                finished[0] = true;
                if (gpsRef[0] != null) {
                    try { lm.removeUpdates(gpsRef[0]); } catch (Throwable ignored) {}
                    gpsRef[0] = null;
                }
                if (netRef[0] != null) {
                    try { lm.removeUpdates(netRef[0]); } catch (Throwable ignored) {}
                    netRef[0] = null;
                }
            };

            if (gpsEnabled) {
                gpsRef[0] = new LocationListener() {
                    @Override public void onLocationChanged(Location loc) {
                        if (finished[0] || !isValidSatelliteLocation(loc)) return;
                        pushWarmSample(loc);
                        if (loc.getAccuracy() > maxGpsAcc) return;
                        gpsSamples.add(new FixSample(loc.getLatitude(), loc.getLongitude(), loc.getAccuracy(), SystemClock.elapsedRealtime()));
                        ConvergedFix best = computeWeightedFix(gpsSamples, usedSats, beidouUsedSats);
                        if (best == null) return;
                        if (!delivered[0]) {
                            delivered[0] = true;
                            anchor[0] = best.lat; anchor[1] = best.lng; anchor[2] = best.accuracy;
                            if (netRef[0] != null) {
                                try { lm.removeUpdates(netRef[0]); } catch (Throwable ignored) {}
                                netRef[0] = null;
                            }
                            cb.onFix(best.lat, best.lng, best.accuracy, "gnss", SystemClock.elapsedRealtime() - t0, false);
                            if (best.accuracy <= 10.0) {
                                cleanupRef[0].run();
                            }
                        } else if (!upgraded[0]) {
                            // Drift guard + real precision improvement for silent upgrade
                            double maxDrift = Math.max(60.0, anchor[2] * 1.8);
                            double drift = CoordTransform.haversineMeters(anchor[0], anchor[1], best.lat, best.lng);
                            if (drift > maxDrift) {
                                cleanupRef[0].run();
                                return;
                            }
                            if (best.accuracy <= Math.min(35.0, anchor[2] - 2.0)) {
                                upgraded[0] = true;
                                anchor[2] = best.accuracy;
                                cb.onFix(best.lat, best.lng, best.accuracy, "gnss", SystemClock.elapsedRealtime() - t0, true);
                                cleanupRef[0].run();
                            }
                        }
                    }
                    @Override public void onStatusChanged(String p, int s, Bundle e) {}
                    @Override public void onProviderEnabled(String p) {}
                    @Override public void onProviderDisabled(String p) {}
                };
                try {
                    lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 400L, 0f, gpsRef[0], Looper.getMainLooper());
                } catch (Throwable ignored) {
                    gpsRef[0] = null;
                }
            }

            if (netEnabled) {
                netRef[0] = new LocationListener() {
                    @Override public void onLocationChanged(Location loc) {
                        if (finished[0] || delivered[0] || !isValidHybridLocation(loc)) return;
                        if (loc.getAccuracy() > maxHybridAcc) return;
                        if (bestNet[0] == null || loc.getAccuracy() < bestNet[0].getAccuracy()) {
                            bestNet[0] = loc;
                        }
                    }
                    @Override public void onStatusChanged(String p, int s, Bundle e) {}
                    @Override public void onProviderEnabled(String p) {}
                    @Override public void onProviderDisabled(String p) {}
                };
                try {
                    lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 500L, 0f, netRef[0], Looper.getMainLooper());
                } catch (Throwable ignored) {
                    netRef[0] = null;
                }
            }

            // At 2.5s: if pure GPS hasn't locked yet, release hybrid/network fallback (if available) and keep GPS tail running
            final long headStartMs = Math.min(2500L, Math.max(1200L, gpsTimeoutMs / 3));
            main.postDelayed(() -> {
                if (finished[0] || delivered[0]) return;
                Location net = bestNet[0];
                if (net == null) {
                    Location fb = findFallbackNetworkCache(120_000L);
                    if (fb != null && fb.getAccuracy() <= maxHybridAcc) net = fb;
                }
                if (net != null) {
                    delivered[0] = true;
                    anchor[0] = net.getLatitude(); anchor[1] = net.getLongitude(); anchor[2] = net.getAccuracy();
                    if (netRef[0] != null) {
                        try { lm.removeUpdates(netRef[0]); } catch (Throwable ignored) {}
                        netRef[0] = null;
                    }
                    cb.onFix(net.getLatitude(), net.getLongitude(), net.getAccuracy(), "network",
                            SystemClock.elapsedRealtime() - t0, false);
                    if (gpsRef[0] == null) {
                        cleanupRef[0].run();
                    } else {
                        // Keep silent satellite upgrade tail for up to 12s after hybrid delivery
                        main.postDelayed(() -> cleanupRef[0].run(), 12_000L);
                    }
                }
            }, headStartMs);

            // Hard timeout for initial delivery (gpsTimeoutMs, e.g., 8s)
            main.postDelayed(() -> {
                if (finished[0]) return;
                if (!delivered[0]) {
                    ConvergedFix warmLate = gpsSamples.isEmpty() ? getBestWarmFix(12_000L) : computeWeightedFix(gpsSamples, usedSats, beidouUsedSats);
                    if (warmLate != null && warmLate.accuracy <= maxGpsAcc) {
                        delivered[0] = true;
                        cb.onFix(warmLate.lat, warmLate.lng, warmLate.accuracy, "gnss",
                                SystemClock.elapsedRealtime() - t0, false);
                    } else if (bestNet[0] != null && bestNet[0].getAccuracy() <= maxHybridAcc) {
                        delivered[0] = true;
                        cb.onFix(bestNet[0].getLatitude(), bestNet[0].getLongitude(), bestNet[0].getAccuracy(), "network",
                                SystemClock.elapsedRealtime() - t0, false);
                    } else {
                        cleanupRef[0].run();
                        cb.onFail("timeout", "卫星与网络定位超时（信号较弱）", SystemClock.elapsedRealtime() - t0);
                        return;
                    }
                }
                // If already delivered via gnss and still listening for optional upgrade, cap tail cleanly
                main.postDelayed(() -> cleanupRef[0].run(), 6_000L);
            }, gpsTimeoutMs);
        });
    }

    /** Fast auto-GPS fix for live scanning: uses warm converged GPS buffer, otherwise waits briefly for GPS_PROVIDER. */
    @SuppressWarnings("MissingPermission")
    public void getWarmOrSingleGpsFix(final long timeoutMs, final float maxAcc, final FixCallback cb) {
        main.post(() -> {
            if (!hasFinePermission(appContext)) {
                cb.onFail("未授予确切位置权限");
                return;
            }
            ConvergedFix warm = getBestWarmFix(6_000L);
            if (warm != null && warm.accuracy <= maxAcc) {
                cb.onFix(warm);
                return;
            }
            if (lm == null || !lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                cb.onFail("请先开启手机定位（GPS）服务");
                return;
            }
            final boolean[] done = {false};
            final List<FixSample> local = new ArrayList<>();
            final LocationListener listener = new LocationListener() {
                @Override public void onLocationChanged(Location loc) {
                    if (done[0] || !isValidSatelliteLocation(loc)) return;
                    pushWarmSample(loc);
                    if (loc.getAccuracy() > maxAcc) return;
                    local.add(new FixSample(loc.getLatitude(), loc.getLongitude(), loc.getAccuracy(), SystemClock.elapsedRealtime()));
                    if (loc.getAccuracy() <= 10.0f || local.size() >= 2) {
                        done[0] = true;
                        try { lm.removeUpdates(this); } catch (Throwable ignored) {}
                        ConvergedFix best = computeWeightedFix(local, usedSats, beidouUsedSats);
                        if (best != null) cb.onFix(best);
                        else cb.onFail("未获取到有效卫星定位");
                    }
                }
                @Override public void onStatusChanged(String p, int s, Bundle e) {}
                @Override public void onProviderEnabled(String p) {}
                @Override public void onProviderDisabled(String p) {}
            };
            try {
                lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 400L, 0f, listener, Looper.getMainLooper());
                main.postDelayed(() -> {
                    if (done[0]) return;
                    done[0] = true;
                    try { lm.removeUpdates(listener); } catch (Throwable ignored) {}
                    ConvergedFix best = local.isEmpty() ? getBestWarmFix(8_000L) : computeWeightedFix(local, usedSats, beidouUsedSats);
                    if (best != null && best.accuracy <= maxAcc) cb.onFix(best);
                    else cb.onFail("卫星信号较弱，未获得高精度定位");
                }, timeoutMs);
            } catch (Throwable e) {
                if (!done[0]) {
                    done[0] = true;
                    cb.onFail("定位启动失败");
                }
            }
        });
    }

    /** Optional interactive multi-frame convergence session (25s timeout + total visible satellite counter). */
    @SuppressWarnings("MissingPermission")
    public void startConvergenceSession(final ConvergenceCallback cb) {
        main.post(() -> {
            cancelSession();
            if (!hasFinePermission(appContext)) {
                cb.onFail(isCoarseOnly(appContext)
                        ? "当前仅授予了模糊位置权限，请在系统设置中开启「确切位置」"
                        : "未授予位置权限，无法记录坐标");
                return;
            }
            if (lm == null || !lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                cb.onFail("请先开启手机定位（GPS）服务");
                return;
            }
            sessionActive = true;
            sessionCb = cb;
            sessionSamples.clear();
            long nowEl = SystemClock.elapsedRealtime();
            synchronized (this) {
                for (FixSample s : warmSamples) {
                    if (nowEl - s.elapsedMs <= 3_000L && s.accuracy <= 15.0) {
                        sessionSamples.add(s);
                    }
                }
            }
            if (!sessionSamples.isEmpty()) {
                ConvergedFix init = computeWeightedFix(sessionSamples, usedSats, beidouUsedSats);
                if (init != null) {
                    cb.onProgress(init.sampleCount, TARGET_SAMPLES, init.lat, init.lng, init.accuracy, usedSats, beidouUsedSats, totalSats);
                }
            }
            registerGnssCallbackIfNeeded();
            sessionListener = new LocationListener() {
                @Override public void onLocationChanged(Location loc) {
                    if (!sessionActive || !isValidSatelliteLocation(loc)) return;
                    pushWarmSample(loc);
                    sessionSamples.add(new FixSample(loc.getLatitude(), loc.getLongitude(), loc.getAccuracy(), SystemClock.elapsedRealtime()));
                    ConvergedFix cur = computeWeightedFix(sessionSamples, usedSats, beidouUsedSats);
                    if (cur == null) return;
                    if (sessionCb != null) {
                        sessionCb.onProgress(sessionSamples.size(), TARGET_SAMPLES, cur.lat, cur.lng, cur.accuracy, usedSats, beidouUsedSats, totalSats);
                    }
                    if ((sessionSamples.size() >= 3 && cur.accuracy <= 3.5)
                            || (sessionSamples.size() >= TARGET_SAMPLES && cur.accuracy <= 8.0)
                            || sessionSamples.size() >= 8) {
                        finishSessionSuccess(cur);
                    }
                }
                @Override public void onStatusChanged(String p, int s, Bundle e) {}
                @Override public void onProviderEnabled(String p) {}
                @Override public void onProviderDisabled(String p) {}
            };
            try {
                lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 450L, 0f, sessionListener, Looper.getMainLooper());
            } catch (Throwable e) {
                finishSessionFail("无法启动卫星定位：" + (e.getMessage() == null ? "未知错误" : e.getMessage()));
                return;
            }
            sessionTickTask = new Runnable() {
                @Override public void run() {
                    if (!sessionActive || sessionCb == null) return;
                    ConvergedFix cur = computeWeightedFix(sessionSamples, usedSats, beidouUsedSats);
                    if (cur != null) {
                        sessionCb.onProgress(sessionSamples.size(), TARGET_SAMPLES, cur.lat, cur.lng, cur.accuracy, usedSats, beidouUsedSats, totalSats);
                    } else {
                        sessionCb.onProgress(0, TARGET_SAMPLES, 0, 0, 0, usedSats, beidouUsedSats, totalSats);
                    }
                    main.postDelayed(this, 1000L);
                }
            };
            main.postDelayed(sessionTickTask, 1000L);
            sessionTimeoutTask = () -> {
                if (!sessionActive) return;
                ConvergedFix cur = computeWeightedFix(sessionSamples, usedSats, beidouUsedSats);
                if (cur != null) {
                    finishSessionSuccess(cur);
                } else {
                    finishSessionFail("搜星超时，可移至室外开阔处重试或点「卫星图选点」");
                }
            };
            main.postDelayed(sessionTimeoutTask, SESSION_TIMEOUT_MS);
        });
    }

    public void lockCurrentNow() {
        main.post(() -> {
            if (!sessionActive) return;
            ConvergedFix cur = computeWeightedFix(sessionSamples, usedSats, beidouUsedSats);
            if (cur != null) finishSessionSuccess(cur);
            else finishSessionFail("尚未收到卫星坐标，请再等几秒或改用「卫星图选点」");
        });
    }

    public void cancelSession() {
        main.post(() -> {
            sessionActive = false;
            sessionCb = null;
            cleanupSession();
        });
    }

    private void finishSessionSuccess(ConvergedFix fix) {
        ConvergenceCallback cb = sessionCb;
        sessionActive = false;
        sessionCb = null;
        cleanupSession();
        if (cb != null) cb.onComplete(fix);
    }

    private void finishSessionFail(String reason) {
        ConvergenceCallback cb = sessionCb;
        sessionActive = false;
        sessionCb = null;
        cleanupSession();
        if (cb != null) cb.onFail(reason);
    }

    private void cleanupSession() {
        if (sessionTimeoutTask != null) {
            main.removeCallbacks(sessionTimeoutTask);
            sessionTimeoutTask = null;
        }
        if (sessionTickTask != null) {
            main.removeCallbacks(sessionTickTask);
            sessionTickTask = null;
        }
        if (lm != null && sessionListener != null) {
            try { lm.removeUpdates(sessionListener); } catch (Throwable ignored) {}
        }
        sessionListener = null;
        unregisterGnssCallbackIfIdle();
    }
}
