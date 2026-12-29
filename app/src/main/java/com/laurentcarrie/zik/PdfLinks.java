package com.laurentcarrie.zik;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.Inflater;

/**
 * The links of a PDF that go to another of its pages (table of contents). PdfRenderer only draws the page, and
 * reads no link before Android 15: this reads them from the file. Enough of the format for what LaTeX writes
 * (object streams included); a file it cannot read simply has no links.
 */
final class PdfLinks {
    /** A clickable rectangle, in fractions of the page from its top left corner, and the page it goes to (0-based). */
    static final class Link {
        final float left, top, right, bottom;
        final int target;

        Link(float left, float top, float right, float bottom, int target) {
            this.left = left;
            this.top = top;
            this.right = right;
            this.bottom = bottom;
            this.target = target;
        }
    }

    private static final class Ref {
        final int num;

        Ref(int num) {
            this.num = num;
        }
    }

    private static final Pattern OBJ = Pattern.compile("(?<![0-9])(\\d+)\\s+\\d+\\s+obj\\b");

    private final Map<Integer, Object> objects = new HashMap<>();
    private final Map<String, Object> names = new HashMap<>(); // named destinations
    private final List<Integer> pages = new ArrayList<>();     // object number of each page
    private final List<float[]> boxes = new ArrayList<>();     // media box of each page
    private final List<Object> annots = new ArrayList<>();
    private Object catalog;

    private String s; // what is being parsed, one char per byte
    private int at;

    private PdfLinks() {
    }

    /** The links of each page that has some, by page (0-based). */
    static Map<Integer, List<Link>> read(File file) {
        try {
            PdfLinks pdf = new PdfLinks();
            pdf.load(new String(Files.readAllBytes(file.toPath()), StandardCharsets.ISO_8859_1));
            return pdf.links();
        } catch (IOException | RuntimeException | java.util.zip.DataFormatException | StackOverflowError e) {
            return new HashMap<>();
        }
    }

    private void load(String file) throws java.util.zip.DataFormatException {
        List<Map<?, ?>> objectStreams = new ArrayList<>();
        Matcher m = OBJ.matcher(file);
        int from = 0;
        while (m.find(from)) {
            s = file;
            at = m.end();
            Object value = value();
            skipSpace();
            if (value instanceof Map && file.startsWith("stream", at)) {
                @SuppressWarnings("unchecked")
                Map<String, Object> dict = (Map<String, Object>) value;
                int start = at + 6;
                if (file.charAt(start) == '\r') start++;
                if (file.charAt(start) == '\n') start++;
                Object length = dict.get("Length");
                int end = length instanceof Double ? start + ((Double) length).intValue() : file.indexOf("endstream", start);
                if ("ObjStm".equals(dict.get("Type"))) {
                    dict.put("data", inflate(file.substring(start, end)));
                    objectStreams.add(dict);
                }
                if ("XRef".equals(dict.get("Type")) && dict.get("Root") != null) catalog = dict.get("Root");
                at = end;
            }
            objects.put(Integer.parseInt(m.group(1)), value);
            from = Math.max(at, m.end());
        }
        for (Map<?, ?> stream : objectStreams) {
            s = (String) stream.get("data");
            at = 0;
            int n = ((Double) stream.get("N")).intValue(), first = ((Double) stream.get("First")).intValue();
            int[] num = new int[n], offset = new int[n];
            for (int i = 0; i < n; i++) {
                num[i] = ((Double) value()).intValue();
                offset[i] = ((Double) value()).intValue();
            }
            for (int i = 0; i < n; i++) {
                at = first + offset[i];
                objects.put(num[i], value());
            }
        }
        if (catalog == null) { // a file with a classic trailer
            int t = file.lastIndexOf("trailer");
            if (t < 0) return;
            s = file;
            at = t + 7;
            catalog = dict(value()).get("Root");
        }
    }

    private Map<Integer, List<Link>> links() {
        Map<Integer, List<Link>> result = new HashMap<>();
        Map<?, ?> root = dict(catalog);
        walk(root.get("Pages"), null, 0);
        nameTree(dict(root.get("Names")).get("Dests"), 0);
        for (Map.Entry<?, ?> e : dict(root.get("Dests")).entrySet()) names.put((String) e.getKey(), e.getValue());
        for (int page = 0; page < pages.size(); page++) {
            float[] box = boxes.get(page);
            float w = box[2] - box[0], h = box[3] - box[1];
            for (Object o : list(annots.get(page))) {
                Map<?, ?> a = dict(o);
                if (!"Link".equals(a.get("Subtype"))) continue;
                Object dest = a.get("Dest");
                Map<?, ?> action = dict(a.get("A"));
                if ("GoTo".equals(action.get("S"))) dest = action.get("D");
                int target = pageOf(dest);
                List<?> r = list(a.get("Rect"));
                if (target < 0 || r.size() != 4) continue;
                float x0 = number(r.get(0)), y0 = number(r.get(1)), x1 = number(r.get(2)), y1 = number(r.get(3));
                result.computeIfAbsent(page, k -> new ArrayList<>()).add(new Link(
                        (Math.min(x0, x1) - box[0]) / w, (box[3] - Math.max(y0, y1)) / h,
                        (Math.max(x0, x1) - box[0]) / w, (box[3] - Math.min(y0, y1)) / h, target));
            }
        }
        return result;
    }

    private void walk(Object node, Object inheritedBox, int depth) {
        if (depth > 50) return;
        Map<?, ?> d = dict(node);
        Object box = d.get("MediaBox") != null ? d.get("MediaBox") : inheritedBox;
        if ("Page".equals(d.get("Type"))) {
            List<?> b = list(box);
            pages.add(node instanceof Ref ? ((Ref) node).num : -1);
            boxes.add(new float[]{number(b.get(0)), number(b.get(1)), number(b.get(2)), number(b.get(3))});
            annots.add(d.get("Annots"));
            return;
        }
        for (Object kid : list(d.get("Kids"))) walk(kid, box, depth + 1);
    }

    private void nameTree(Object node, int depth) {
        if (depth > 50) return;
        Map<?, ?> d = dict(node);
        List<?> pairs = list(d.get("Names"));
        for (int i = 0; i + 1 < pairs.size(); i += 2) names.put((String) pairs.get(i), pairs.get(i + 1));
        for (Object kid : list(d.get("Kids"))) nameTree(kid, depth + 1);
    }

    /** The page (0-based) of a destination: named or explicit; -1 for none. */
    private int pageOf(Object dest) {
        if (dest instanceof String) dest = names.get(dest);
        Object d = resolve(dest);
        if (d instanceof Map) d = resolve(((Map<?, ?>) d).get("D"));
        List<?> l = list(d);
        return !l.isEmpty() && l.get(0) instanceof Ref ? pages.indexOf(((Ref) l.get(0)).num) : -1;
    }

    private Object resolve(Object o) {
        return o instanceof Ref ? objects.get(((Ref) o).num) : o;
    }

    private Map<?, ?> dict(Object o) {
        Object r = resolve(o);
        return r instanceof Map ? (Map<?, ?>) r : new HashMap<>();
    }

    private List<?> list(Object o) {
        Object r = resolve(o);
        return r instanceof List ? (List<?>) r : new ArrayList<>();
    }

    private float number(Object o) {
        return ((Double) resolve(o)).floatValue();
    }

    private static String inflate(String data) throws java.util.zip.DataFormatException {
        Inflater inflater = new Inflater();
        inflater.setInput(data.getBytes(StandardCharsets.ISO_8859_1));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        while (!inflater.finished()) {
            int n = inflater.inflate(buffer);
            if (n == 0) break;
            out.write(buffer, 0, n);
        }
        inflater.end();
        return new String(out.toByteArray(), StandardCharsets.ISO_8859_1);
    }

    private void skipSpace() {
        while (at < s.length()) {
            char c = s.charAt(at);
            if (c == '%') {
                while (at < s.length() && s.charAt(at) != '\n' && s.charAt(at) != '\r') at++;
            } else if (c <= ' ') {
                at++;
            } else {
                return;
            }
        }
    }

    private String word() {
        int start = at;
        while (at < s.length() && s.charAt(at) > ' ' && "()<>[]{}/%".indexOf(s.charAt(at)) < 0) at++;
        return s.substring(start, at);
    }

    /** The next object: Map, List, String (names and strings), Double, Ref, or null for the rest. */
    private Object value() {
        skipSpace();
        char c = s.charAt(at);
        if (s.startsWith("<<", at)) {
            at += 2;
            Map<String, Object> map = new LinkedHashMap<>();
            for (skipSpace(); !s.startsWith(">>", at); skipSpace()) {
                String key = (String) value();
                map.put(key, value());
            }
            at += 2;
            return map;
        }
        if (c == '[') {
            at++;
            List<Object> list = new ArrayList<>();
            for (skipSpace(); s.charAt(at) != ']'; skipSpace()) list.add(value());
            at++;
            return list;
        }
        if (c == '/') {
            at++;
            return word();
        }
        if (c == '(') {
            StringBuilder b = new StringBuilder();
            int open = 0;
            for (at++; ; at++) {
                char x = s.charAt(at);
                if (x == '\\') {
                    b.append(s.charAt(++at)); // enough for the names of destinations: \( \) \\
                    continue;
                }
                if (x == '(') open++;
                if (x == ')' && open-- == 0) break;
                b.append(x);
            }
            at++;
            return b.toString();
        }
        if (c == '<') {
            int end = s.indexOf('>', at);
            String hex = s.substring(at + 1, end).replaceAll("\\s", "");
            at = end + 1;
            StringBuilder b = new StringBuilder();
            for (int i = 0; i + 1 < hex.length(); i += 2) b.append((char) Integer.parseInt(hex.substring(i, i + 2), 16));
            return b.toString();
        }
        String w = word();
        if (w.isEmpty()) throw new IllegalStateException("unexpected " + c);
        if (!w.matches("[-+]?[0-9]*\\.?[0-9]+\\.?")) return null; // true, false, null
        double n = Double.parseDouble(w);
        int back = at; // "12 0 R" is a reference
        skipSpace();
        if (at < s.length() && Character.isDigit(s.charAt(at))) {
            word();
            skipSpace();
            if (word().equals("R")) return new Ref((int) n);
        }
        at = back;
        return n;
    }
}
