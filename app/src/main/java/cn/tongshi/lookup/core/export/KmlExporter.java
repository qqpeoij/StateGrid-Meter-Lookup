package cn.tongshi.lookup.core.export;

import cn.tongshi.lookup.CoordTransform;
import cn.tongshi.lookup.core.repo.BoxAssetSanitizer;
import cn.tongshi.lookup.core.repo.MeterCategoryRules;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Pure-Java standard KML 2.2 / KMZ exporter tuned for Ovital Map (奥维互动地图) & Google Earth.
 * Supports WGS-84 (default for Tianditu/satellite) and GCJ-02 (AMap/Tencent basemap),
 * folder grouping by category or district, colored placemarks, and phone masking.
 */
public final class KmlExporter {
    public static final class PointItem {
        public String name = "";
        public String area = "";
        public String boxAsset = "";
        public String description = "";
        public double wgsLat;
        public double wgsLng;
        public String category = "normal"; // "pv", "ev", "issue", "replace", "normal"
        public String allTagsCsv = "";
        public int meterCount = 1;
        public String accountsCsv = "";
        public String assetsCsv = "";
        public String source = "";
        /** Optional embedded media attachments keyed by relative KMZ path (e.g. "files/p1_box.jpg"). */
        public Map<String, byte[]> attachments = new LinkedHashMap<>();
        public String boxPhotoRef = "";
        public String streetPhotoRef = "";
    }

    public static final class Options {
        public String docName = "电能表速查定位";
        public boolean useGcj02 = false;          // false = WGS-84 (recommended for Ovital Tianditu)
        public boolean groupByDistrict = false;   // false = group by category folder
        public boolean maskPhone = true;
    }

    private KmlExporter() {}

    public static String categoryFolderName(String cat) {
        if ("pv".equals(cat)) return "☀ 光伏表";
        if ("ev".equals(cat)) return "🔌 充电桩";
        if ("issue".equals(cat)) return "⚠ 异常/待消缺";
        if ("replace".equals(cat)) return "🔄 待换表";
        if ("three".equals(cat)) return "⚡ 三相动力";
        return "🟢 普通表箱";
    }

    private static String styleId(String cat) {
        if ("pv".equals(cat)) return "st_pv";
        if ("ev".equals(cat)) return "st_ev";
        if ("issue".equals(cat)) return "st_issue";
        if ("replace".equals(cat)) return "st_replace";
        if ("three".equals(cat)) return "st_three";
        return "st_normal";
    }

    /** Chooses highest-priority visual pin category for a box/record. */
    public static String primaryCategory(String tagsCsv, String status) {
        String st = status == null ? "" : status.trim().toLowerCase(Locale.ROOT);
        if ("fault".equals(st) || "issue".equals(st) || "unreachable".equals(st)) return "issue";
        if ("replace".equals(st)) return "replace";
        if (MeterCategoryRules.hasTag(tagsCsv, MeterCategoryRules.TAG_PV)) return "pv";
        if (MeterCategoryRules.hasTag(tagsCsv, MeterCategoryRules.TAG_EV)) return "ev";
        return "normal";
    }

    /** Generates standard UTF-8 KML 2.2 XML string. */
    public static String buildKml(List<PointItem> items, Options opts) {
        Options o = opts == null ? new Options() : opts;
        StringBuilder sb = new StringBuilder(Math.max(2048, (items == null ? 0 : items.size()) * 420));
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
        sb.append("<kml xmlns=\"http://www.opengis.net/kml/2.2\">\n");
        sb.append("<Document>\n");
        sb.append("  <name>").append(xml(o.docName)).append("</name>\n");
        sb.append("  <description>").append(xml("导出自电能表速查 · 坐标系: " + (o.useGcj02 ? "GCJ-02" : "WGS-84"))).append("</description>\n");

        // Colored KML styles (KML color format is aabbggrr)
        appendStyle(sb, "st_pv", "ff0098ff", 1.15);       // bright orange
        appendStyle(sb, "st_ev", "ffff8a25", 1.15);       // vivid blue
        appendStyle(sb, "st_issue", "ff2626dc", 1.2);     // alert red
        appendStyle(sb, "st_replace", "ff0677d9", 1.15);  // amber
        appendStyle(sb, "st_three", "ffd98a00", 1.05);    // teal-blue
        appendStyle(sb, "st_normal", "ff4a9416", 1.0);    // grid green

        Map<String, List<PointItem>> folders = new LinkedHashMap<>();
        if (items != null) {
            for (PointItem p : items) {
                if (Double.isNaN(p.wgsLat) || Double.isNaN(p.wgsLng)) continue;
                String fName = o.groupByDistrict
                        ? (BoxAssetSanitizer.isPlaceholder(p.area) ? "未填台区" : p.area.trim())
                        : categoryFolderName(p.category);
                folders.computeIfAbsent(fName, k -> new ArrayList<>()).add(p);
            }
        }

        for (Map.Entry<String, List<PointItem>> e : folders.entrySet()) {
            sb.append("  <Folder>\n");
            sb.append("    <name>").append(xml(e.getKey() + " (" + e.getValue().size() + ")")).append("</name>\n");
            for (PointItem p : e.getValue()) {
                double lat = p.wgsLat;
                double lng = p.wgsLng;
                if (o.useGcj02) {
                    double[] gcj = CoordTransform.wgs84ToGcj02(lat, lng);
                    lat = gcj[0];
                    lng = gcj[1];
                }
                sb.append("    <Placemark>\n");
                sb.append("      <name>").append(xml(p.name)).append("</name>\n");
                sb.append("      <styleUrl>#").append(styleId(p.category)).append("</styleUrl>\n");
                StringBuilder descFull = new StringBuilder(p.description == null ? "" : p.description);
                if (p.attachments != null && !p.attachments.isEmpty()) {
                    for (String relPath : p.attachments.keySet()) {
                        if (relPath == null || relPath.trim().isEmpty()) continue;
                        if (descFull.length() > 0) descFull.append("<br/>");
                        descFull.append("<img src=\"").append(xml(relPath.trim())).append("\" style=\"max-width:100%\"/>");
                    }
                }
                sb.append("      <description><![CDATA[").append(safeCdata(descFull.toString())).append("]]></description>\n");
                boolean hasExt = !isEmpty(p.boxAsset) || !isEmpty(p.accountsCsv) || !isEmpty(p.assetsCsv)
                        || !isEmpty(p.source) || !isEmpty(p.boxPhotoRef) || !isEmpty(p.streetPhotoRef);
                if (hasExt) {
                    sb.append("      <ExtendedData>\n");
                    appendData(sb, "coordSys", o.useGcj02 ? "GCJ-02" : "WGS-84");
                    if (!isEmpty(p.boxAsset)) appendData(sb, "boxAsset", p.boxAsset);
                    if (!isEmpty(p.accountsCsv)) appendData(sb, "accounts", p.accountsCsv);
                    if (!isEmpty(p.assetsCsv)) appendData(sb, "assets", p.assetsCsv);
                    if (!isEmpty(p.source)) appendData(sb, "source", p.source);
                    if (!isEmpty(p.boxPhotoRef)) appendData(sb, "boxPhoto", p.boxPhotoRef);
                    if (!isEmpty(p.streetPhotoRef)) appendData(sb, "streetPhoto", p.streetPhotoRef);
                    sb.append("      </ExtendedData>\n");
                }
                sb.append("      <Point><coordinates>")
                        .append(String.format(Locale.ROOT, "%.6f,%.6f,0", lng, lat))
                        .append("</coordinates></Point>\n");
                sb.append("    </Placemark>\n");
            }
            sb.append("  </Folder>\n");
        }

        sb.append("</Document>\n");
        sb.append("</kml>\n");
        return sb.toString();
    }

    /** Collects deduplicated attachment bytes across all points for KMZ bundling. */
    public static Map<String, byte[]> collectAttachments(List<PointItem> items) {
        Map<String, byte[]> all = new LinkedHashMap<>();
        if (items == null) return all;
        for (PointItem p : items) {
            if (p == null || p.attachments == null) continue;
            for (Map.Entry<String, byte[]> e : p.attachments.entrySet()) {
                String k = e.getKey();
                byte[] v = e.getValue();
                if (k != null && !k.trim().isEmpty() && v != null && v.length > 0 && !all.containsKey(k.trim())) {
                    all.put(k.trim(), v);
                }
            }
        }
        return all;
    }

    /** Wraps a KML document into a compressed KMZ archive (`doc.kml`) — shrinks size ~85%. */
    public static byte[] buildKmz(String kmlUtf8) throws IOException {
        return buildKmz(kmlUtf8, null);
    }

    /** Wraps `doc.kml` plus optional `files/*.jpg` photo attachments into a standard Ovital-compatible KMZ. */
    public static byte[] buildKmz(String kmlUtf8, Map<String, byte[]> mediaFiles) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(mediaFiles == null || mediaFiles.isEmpty() ? 4096 : 65536);
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            ZipEntry entry = new ZipEntry("doc.kml");
            zip.putNextEntry(entry);
            zip.write(kmlUtf8.getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
            if (mediaFiles != null) {
                for (Map.Entry<String, byte[]> e : mediaFiles.entrySet()) {
                    String path = e.getKey() == null ? "" : e.getKey().trim().replace('\\', '/');
                    while (path.startsWith("/")) path = path.substring(1);
                    byte[] data = e.getValue();
                    if (path.isEmpty() || path.contains("..") || data == null || data.length == 0) continue;
                    zip.putNextEntry(new ZipEntry(path));
                    zip.write(data);
                    zip.closeEntry();
                }
            }
        }
        return out.toByteArray();
    }

    /** Builds a single-point KMZ with optional box near-photo and street far-photo attachments for Ovital Map. */
    public static byte[] buildSinglePointKmz(String title, double wgsLat, double wgsLng,
                                             String category, String description, boolean useGcj02,
                                             String boxAsset, byte[] boxPhoto, byte[] streetPhoto) throws IOException {
        PointItem p = new PointItem();
        p.name = title == null || title.trim().isEmpty() ? "电表位置" : title.trim();
        p.wgsLat = wgsLat;
        p.wgsLng = wgsLng;
        p.category = category == null ? "normal" : category;
        p.boxAsset = boxAsset == null ? "" : boxAsset.trim();
        p.description = description == null ? "" : description;
        if (boxPhoto != null && boxPhoto.length > 0) {
            p.boxPhotoRef = "files/box_near.jpg";
            p.attachments.put(p.boxPhotoRef, boxPhoto);
        }
        if (streetPhoto != null && streetPhoto.length > 0) {
            p.streetPhotoRef = "files/box_street.jpg";
            p.attachments.put(p.streetPhotoRef, streetPhoto);
        }
        Options o = new Options();
        o.docName = p.name;
        o.useGcj02 = useGcj02;
        o.groupByDistrict = false;
        List<PointItem> list = new ArrayList<>();
        list.add(p);
        String kml = buildKml(list, o);
        return buildKmz(kml, collectAttachments(list));
    }

    /** Builds a minimal single-point KML for instant "奥维查看" from User Detail. */
    public static String buildSinglePointKml(String title, double wgsLat, double wgsLng,
                                             String category, String description) {
        return buildSinglePointKml(title, wgsLat, wgsLng, category, description, false);
    }

    public static String buildSinglePointKml(String title, double wgsLat, double wgsLng,
                                             String category, String description, boolean useGcj02) {
        PointItem p = new PointItem();
        p.name = title == null || title.trim().isEmpty() ? "电表位置" : title.trim();
        p.wgsLat = wgsLat;
        p.wgsLng = wgsLng;
        p.category = category == null ? "normal" : category;
        p.description = description == null ? "" : description;
        Options o = new Options();
        o.docName = p.name;
        o.useGcj02 = useGcj02;
        o.groupByDistrict = false;
        List<PointItem> list = new ArrayList<>();
        list.add(p);
        return buildKml(list, o);
    }

    private static boolean isEmpty(String s) { return s == null || s.trim().isEmpty(); }

    private static void appendData(StringBuilder sb, String key, String val) {
        sb.append("        <Data name=\"").append(xml(key)).append("\"><value>")
                .append(xml(val.trim())).append("</value></Data>\n");
    }

    public static String maskPhoneText(String text) {
        if (text == null || text.isEmpty()) return "";
        return text.replaceAll("(1[3-9]\\d)\\d{4}(\\d{4})", "$1****$2");
    }

    private static void appendStyle(StringBuilder sb, String id, String aabbggrr, double scale) {
        sb.append("  <Style id=\"").append(id).append("\">\n");
        sb.append("    <IconStyle>\n");
        sb.append("      <color>").append(aabbggrr).append("</color>\n");
        sb.append("      <scale>").append(scale).append("</scale>\n");
        sb.append("      <Icon><href>http://maps.google.com/mapfiles/kml/paddle/wht-blank.png</href></Icon>\n");
        sb.append("    </IconStyle>\n");
        sb.append("  </Style>\n");
    }

    private static String xml(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&apos;");
    }

    private static String safeCdata(String s) {
        if (s == null) return "";
        return s.replace("]]>", "]]]]><![CDATA[>");
    }
}
