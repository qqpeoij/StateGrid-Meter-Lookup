package cn.tongshi.lookup.core.export;

import android.util.Xml;
import cn.tongshi.lookup.CoordTransform;
import org.xmlpull.v1.XmlPullParser;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Pure streaming KML 2.2 / KMZ parser tailored for Ovital Map & Xinzhi Map exports.
 * Extracts Point coordinates, names, descriptions, folders, and ExtendedData fields,
 * and deduplicates identical (name, coord) points within 0.3 meters.
 */
public final class KmlImporter {
    private static final int MAX_KML_BYTES = 32 * 1024 * 1024;
    private static final int MAX_SINGLE_MEDIA_BYTES = 2 * 1024 * 1024;
    private static final int MAX_TOTAL_MEDIA_BYTES = 32 * 1024 * 1024;
    private static final Pattern TOKEN_PATTERN = Pattern.compile("[A-Za-z0-9]{5,30}");
    private static final Pattern IMG_SRC_PATTERN = Pattern.compile("(?i)<img[^>]+src\\s*=\\s*['\"]([^'\"]+)['\"]");

    public static final class ImportedPoint {
        public String name = "";
        public String description = "";
        public String folder = "";
        public double lat;
        public double lng;
        public Map<String, String> ext = new LinkedHashMap<>();
        public List<String> imageRefs = new ArrayList<>();

        public String extVal(String key) {
            for (Map.Entry<String, String> e : ext.entrySet()) {
                if (e.getKey().equalsIgnoreCase(key)) return e.getValue();
            }
            return "";
        }

        /** Extracts unique alphanumeric ID tokens from ExtendedData, name, and stripped description. */
        public List<String> candidateTokens() {
            Set<String> out = new LinkedHashSet<>();
            addTokens(out, extVal("accounts"));
            addTokens(out, extVal("assets"));
            addTokens(out, extVal("boxAsset"));
            addTokens(out, name);
            addTokens(out, stripHtml(description));
            for (Map.Entry<String, String> e : ext.entrySet()) {
                String k = e.getKey().toLowerCase(Locale.ROOT);
                if (k.contains("account") || k.contains("asset") || k.contains("box") || k.contains("户号") || k.contains("资产")) {
                    addTokens(out, e.getValue());
                }
            }
            return new ArrayList<>(out);
        }

        public List<String> accountTokens() {
            Set<String> out = new LinkedHashSet<>();
            String explicit = extVal("accounts");
            if (!explicit.isEmpty()) addTokens(out, explicit);
            for (Map.Entry<String, String> e : ext.entrySet()) {
                String k = e.getKey().toLowerCase(Locale.ROOT);
                if (k.contains("account") || k.contains("户号") || k.contains("用户编号")) addTokens(out, e.getValue());
            }
            addTokens(out, name);
            addTokens(out, stripHtml(description));
            return new ArrayList<>(out);
        }

        public List<String> assetTokens() {
            Set<String> out = new LinkedHashSet<>();
            String exAssets = extVal("assets");
            String exBox = extVal("boxAsset");
            if (!exAssets.isEmpty()) addTokens(out, exAssets);
            if (!exBox.isEmpty()) addTokens(out, exBox);
            for (Map.Entry<String, String> e : ext.entrySet()) {
                String k = e.getKey().toLowerCase(Locale.ROOT);
                if (k.contains("asset") || k.contains("box") || k.contains("资产")) addTokens(out, e.getValue());
            }
            addTokens(out, name);
            addTokens(out, stripHtml(description));
            return new ArrayList<>(out);
        }

        private static void addTokens(Set<String> out, String text) {
            if (text == null || text.isEmpty()) return;
            Matcher m = TOKEN_PATTERN.matcher(text);
            while (m.find()) out.add(m.group());
        }
    }

    public static final class ParseResult {
        public String docName = "";
        public String detectedCoordSys = "unknown"; // "wgs84", "gcj02", "unknown"
        public int totalRawPoints;
        public int duplicatesRemoved;
        public List<ImportedPoint> points = new ArrayList<>();
        /** Normalized lower-case relative paths (e.g. "files/p1.jpg") -> image bytes extracted from KMZ. */
        public Map<String, byte[]> mediaFiles = new LinkedHashMap<>();
    }

    private KmlImporter() {}

    public static ParseResult parseStream(InputStream rawIn, String fileName) throws Exception {
        Map<String, byte[]> media = new LinkedHashMap<>();
        byte[] kmlBytes = readKmlBytes(rawIn, fileName, media);
        ParseResult res = parseWithPullParser(new ByteArrayInputStream(kmlBytes));
        res.mediaFiles = media;
        return deduplicate(res);
    }

    private static byte[] readKmlBytes(InputStream rawIn, String fileName, Map<String, byte[]> mediaOut) throws IOException {
        BufferedInputStream bis = new BufferedInputStream(rawIn, 32768);
        bis.mark(16);
        byte[] magic = new byte[4];
        int read = bis.read(magic);
        bis.reset();
        boolean isZip = (read >= 4 && magic[0] == 'P' && magic[1] == 'K' && magic[2] == 3 && magic[3] == 4)
                || (fileName != null && fileName.toLowerCase(Locale.ROOT).endsWith(".kmz"));
        if (isZip) {
            byte[] kmlFound = null;
            int totalMedia = 0;
            try (ZipInputStream zis = new ZipInputStream(bis)) {
                ZipEntry entry;
                while ((entry = zis.getNextEntry()) != null) {
                    if (entry.isDirectory()) continue;
                    String ename = entry.getName().replace('\\', '/');
                    while (ename.startsWith("/")) ename = ename.substring(1);
                    String low = ename.toLowerCase(Locale.ROOT);
                    if (kmlFound == null && low.endsWith(".kml")) {
                        kmlFound = readBounded(zis, MAX_KML_BYTES);
                    } else if (mediaOut != null && totalMedia < MAX_TOTAL_MEDIA_BYTES
                            && (low.endsWith(".jpg") || low.endsWith(".jpeg") || low.endsWith(".png") || low.endsWith(".webp"))) {
                        try {
                            byte[] img = readBounded(zis, Math.min(MAX_SINGLE_MEDIA_BYTES, MAX_TOTAL_MEDIA_BYTES - totalMedia));
                            if (img.length > 64) {
                                mediaOut.put(low, img);
                                totalMedia += img.length;
                            }
                        } catch (IOException ignored) {
                            // Skip oversized single attachment gracefully
                        }
                    }
                }
            }
            if (kmlFound != null) return kmlFound;
            throw new IOException("KMZ 压缩包内未找到 .kml 地图文件");
        }
        return readBounded(bis, MAX_KML_BYTES);
    }

    private static byte[] readBounded(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(65536, maxBytes));
        byte[] buf = new byte[8192];
        int total = 0, n;
        while ((n = in.read(buf)) != -1) {
            total += n;
            if (total > maxBytes) throw new IOException("KML 文件超过 32 MB 限制");
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    private static ParseResult parseWithPullParser(InputStream kmlStream) throws Exception {
        ParseResult res = new ParseResult();
        XmlPullParser p = Xml.newPullParser();
        p.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false);
        p.setInput(kmlStream, StandardCharsets.UTF_8.name());

        int event = p.getEventType();
        List<String> folderStack = new ArrayList<>();
        boolean inDoc = false, inFolder = false, inPlacemark = false, inPoint = false;
        boolean inData = false, inSimpleData = false;
        String currentDataKey = "";
        ImportedPoint cur = null;
        StringBuilder textBuf = new StringBuilder();
        String curTag = "";

        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG) {
                curTag = localName(p.getName());
                textBuf.setLength(0);
                if ("Document".equalsIgnoreCase(curTag)) {
                    inDoc = true;
                } else if ("Folder".equalsIgnoreCase(curTag)) {
                    inFolder = true;
                    folderStack.add("");
                } else if ("Placemark".equalsIgnoreCase(curTag)) {
                    inPlacemark = true;
                    cur = new ImportedPoint();
                    cur.folder = joinFolders(folderStack);
                } else if ("Point".equalsIgnoreCase(curTag) && inPlacemark) {
                    inPoint = true;
                } else if ("Data".equalsIgnoreCase(curTag) && inPlacemark) {
                    inData = true;
                    currentDataKey = nonNull(p.getAttributeValue(null, "name")).trim();
                } else if ("SimpleData".equalsIgnoreCase(curTag) && inPlacemark) {
                    inSimpleData = true;
                    currentDataKey = nonNull(p.getAttributeValue(null, "name")).trim();
                }
            } else if (event == XmlPullParser.TEXT || event == XmlPullParser.CDSECT) {
                String t = p.getText();
                if (t != null) textBuf.append(t);
            } else if (event == XmlPullParser.END_TAG) {
                String endTag = localName(p.getName());
                String txt = textBuf.toString().trim();
                if ("name".equalsIgnoreCase(endTag)) {
                    if (inPlacemark && cur != null) cur.name = txt;
                    else if (inFolder && !folderStack.isEmpty() && folderStack.get(folderStack.size() - 1).isEmpty()) {
                        folderStack.set(folderStack.size() - 1, txt);
                    } else if (inDoc && res.docName.isEmpty()) {
                        res.docName = txt;
                    }
                } else if ("description".equalsIgnoreCase(endTag)) {
                    if (inPlacemark && cur != null) {
                        cur.description = txt;
                        Matcher im = IMG_SRC_PATTERN.matcher(txt);
                        while (im.find()) {
                            String ref = im.group(1);
                            if (ref != null && !ref.trim().isEmpty()) {
                                String norm = ref.trim().replace('\\', '/');
                                while (norm.startsWith("./")) norm = norm.substring(2);
                                while (norm.startsWith("/")) norm = norm.substring(1);
                                if (!cur.imageRefs.contains(norm)) cur.imageRefs.add(norm);
                            }
                        }
                    } else if (inDoc && "unknown".equals(res.detectedCoordSys)) {
                        String low = txt.toLowerCase(Locale.ROOT);
                        if (low.contains("gcj-02") || low.contains("gcj02")) res.detectedCoordSys = "gcj02";
                        else if (low.contains("wgs-84") || low.contains("wgs84")) res.detectedCoordSys = "wgs84";
                    }
                } else if ("value".equalsIgnoreCase(endTag) && inData && cur != null && !currentDataKey.isEmpty()) {
                    cur.ext.put(currentDataKey, txt);
                    if ("coordSys".equalsIgnoreCase(currentDataKey) && "unknown".equals(res.detectedCoordSys)) {
                        String low = txt.toLowerCase(Locale.ROOT);
                        if (low.contains("gcj")) res.detectedCoordSys = "gcj02";
                        else if (low.contains("wgs")) res.detectedCoordSys = "wgs84";
                    }
                } else if ("SimpleData".equalsIgnoreCase(endTag) && inSimpleData && cur != null && !currentDataKey.isEmpty()) {
                    cur.ext.put(currentDataKey, txt);
                    inSimpleData = false;
                    currentDataKey = "";
                } else if ("Data".equalsIgnoreCase(endTag)) {
                    inData = false;
                    currentDataKey = "";
                } else if ("coordinates".equalsIgnoreCase(endTag) && inPoint && cur != null) {
                    double[] ll = parseFirstCoord(txt);
                    if (ll != null) {
                        cur.lng = ll[0];
                        cur.lat = ll[1];
                    }
                } else if ("Point".equalsIgnoreCase(endTag)) {
                    inPoint = false;
                } else if ("Placemark".equalsIgnoreCase(endTag)) {
                    if (cur != null && (Math.abs(cur.lat) > 0.0001 || Math.abs(cur.lng) > 0.0001)
                            && Math.abs(cur.lat) <= 90 && Math.abs(cur.lng) <= 180) {
                        res.totalRawPoints++;
                        res.points.add(cur);
                    }
                    cur = null;
                    inPlacemark = false;
                } else if ("Folder".equalsIgnoreCase(endTag)) {
                    if (!folderStack.isEmpty()) folderStack.remove(folderStack.size() - 1);
                    inFolder = !folderStack.isEmpty();
                } else if ("Document".equalsIgnoreCase(endTag)) {
                    inDoc = false;
                }
                textBuf.setLength(0);
            }
            event = p.next();
        }
        return res;
    }

    private static ParseResult deduplicate(ParseResult res) {
        if (res.points.size() <= 1) return res;
        Map<String, List<ImportedPoint>> byName = new LinkedHashMap<>();
        List<ImportedPoint> unique = new ArrayList<>(res.points.size());
        int dup = 0;
        for (ImportedPoint pt : res.points) {
            String key = pt.name.trim().toLowerCase(Locale.ROOT);
            List<ImportedPoint> same = byName.computeIfAbsent(key, k -> new ArrayList<>());
            boolean isDup = false;
            for (ImportedPoint ex : same) {
                if (CoordTransform.haversineMeters(ex.lat, ex.lng, pt.lat, pt.lng) < 0.35) {
                    if (ex.description.isEmpty() && !pt.description.isEmpty()) ex.description = pt.description;
                    isDup = true;
                    break;
                }
            }
            if (isDup) dup++;
            else {
                same.add(pt);
                unique.add(pt);
            }
        }
        res.points = unique;
        res.duplicatesRemoved = dup;
        return res;
    }

    private static double[] parseFirstCoord(String raw) {
        if (raw == null || raw.isEmpty()) return null;
        String first = raw.trim().split("\\s+")[0];
        String[] parts = first.split(",");
        if (parts.length < 2) return null;
        try {
            double lng = Double.parseDouble(parts[0].trim());
            double lat = Double.parseDouble(parts[1].trim());
            if (Double.isNaN(lat) || Double.isNaN(lng)) return null;
            return new double[]{lng, lat};
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String localName(String qName) {
        if (qName == null) return "";
        int colon = qName.indexOf(':');
        return colon >= 0 ? qName.substring(colon + 1) : qName;
    }

    private static String joinFolders(List<String> stack) {
        StringBuilder sb = new StringBuilder();
        for (String f : stack) {
            if (f == null || f.trim().isEmpty()) continue;
            if (sb.length() > 0) sb.append('/');
            sb.append(f.trim());
        }
        return sb.toString();
    }

    public static String stripHtml(String s) {
        if (s == null || s.isEmpty()) return "";
        return s.replaceAll("<[^>]+>", " ").replace("&nbsp;", " ").trim();
    }

    private static String nonNull(String s) { return s == null ? "" : s; }
}
