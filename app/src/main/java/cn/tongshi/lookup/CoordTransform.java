package cn.tongshi.lookup;

/**
 * Pure-offline coordinate transform for Mainland China maps (WGS-84 <-> GCJ-02 <-> BD-09)
 * plus Haversine ground distance calculation. Zero external dependencies.
 */
public final class CoordTransform {
    private static final double PI = Math.PI;
    private static final double X_PI = Math.PI * 3000.0 / 180.0;
    private static final double A = 6378245.0;
    private static final double EE = 0.00669342162296594323;
    private static final double EARTH_RADIUS_M = 6371000.0;

    private CoordTransform() {}

    public static boolean isOutOfChina(double lat, double lng) {
        return lng < 72.004 || lng > 137.8347 || lat < 0.8293 || lat > 55.8271;
    }

    /** Converts GPS WGS-84 (lat, lng) to China Mars GCJ-02 (lat, lng) used by AMap & Tencent. */
    public static double[] wgs84ToGcj02(double wgsLat, double wgsLng) {
        if (isOutOfChina(wgsLat, wgsLng)) return new double[]{wgsLat, wgsLng};
        double dLat = transformLat(wgsLng - 105.0, wgsLat - 35.0);
        double dLng = transformLng(wgsLng - 105.0, wgsLat - 35.0);
        double radLat = wgsLat / 180.0 * PI;
        double magic = Math.sin(radLat);
        magic = 1 - EE * magic * magic;
        double sqrtMagic = Math.sqrt(magic);
        dLat = (dLat * 180.0) / ((A * (1 - EE)) / (magic * sqrtMagic) * PI);
        dLng = (dLng * 180.0) / (A / sqrtMagic * Math.cos(radLat) * PI);
        return new double[]{wgsLat + dLat, wgsLng + dLng};
    }

    /** Exact iterative inverse: converts China Mars GCJ-02 (lat, lng) back to WGS-84 (<0.001 m error). */
    public static double[] gcj02ToWgs84(double gcjLat, double gcjLng) {
        if (isOutOfChina(gcjLat, gcjLng)) return new double[]{gcjLat, gcjLng};
        double wLat = gcjLat;
        double wLng = gcjLng;
        for (int i = 0; i < 6; i++) {
            double[] g = wgs84ToGcj02(wLat, wLng);
            double dLat = g[0] - gcjLat;
            double dLng = g[1] - gcjLng;
            wLat -= dLat;
            wLng -= dLng;
            if (Math.abs(dLat) < 1e-9 && Math.abs(dLng) < 1e-9) break;
        }
        return new double[]{wLat, wLng};
    }

    /** Converts GCJ-02 (lat, lng) to Baidu BD-09 (lat, lng). */
    public static double[] gcj02ToBd09(double gcjLat, double gcjLng) {
        double z = Math.hypot(gcjLng, gcjLat) + 0.00002 * Math.sin(gcjLat * X_PI);
        double theta = Math.atan2(gcjLat, gcjLng) + 0.000003 * Math.cos(gcjLng * X_PI);
        return new double[]{z * Math.sin(theta) + 0.006, z * Math.cos(theta) + 0.0065};
    }

    /** Great-circle distance in meters between two (lat, lng) coordinates. */
    public static double haversineMeters(double lat1, double lng1, double lat2, double lng2) {
        double dLat = Math.toRadians(lat2 - lat1);
        double dLng = Math.toRadians(lng2 - lng1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLng / 2) * Math.sin(dLng / 2);
        return 2 * EARTH_RADIUS_M * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
    }

    private static double transformLat(double x, double y) {
        double ret = -100.0 + 2.0 * x + 3.0 * y + 0.2 * y * y + 0.1 * x * y + 0.2 * Math.sqrt(Math.abs(x));
        ret += (20.0 * Math.sin(6.0 * x * PI) + 20.0 * Math.sin(2.0 * x * PI)) * 2.0 / 3.0;
        ret += (20.0 * Math.sin(y * PI) + 40.0 * Math.sin(y / 3.0 * PI)) * 2.0 / 3.0;
        ret += (160.0 * Math.sin(y / 12.0 * PI) + 320.0 * Math.sin(y * PI / 30.0)) * 2.0 / 3.0;
        return ret;
    }

    private static double transformLng(double x, double y) {
        double ret = 300.0 + x + 2.0 * y + 0.1 * x * x + 0.1 * x * y + 0.1 * Math.sqrt(Math.abs(x));
        ret += (20.0 * Math.sin(6.0 * x * PI) + 20.0 * Math.sin(2.0 * x * PI)) * 2.0 / 3.0;
        ret += (20.0 * Math.sin(x * PI) + 40.0 * Math.sin(x / 3.0 * PI)) * 2.0 / 3.0;
        ret += (150.0 * Math.sin(x / 12.0 * PI) + 300.0 * Math.sin(x / 30.0 * PI)) * 2.0 / 3.0;
        return ret;
    }
}
