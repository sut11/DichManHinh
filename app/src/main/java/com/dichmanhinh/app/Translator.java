package com.dichmanhinh.app;

import android.os.Build;
import android.text.Html;

import org.json.JSONArray;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Dịch chữ bất kỳ sang tiếng Việt, tự nhận ra ngôn ngữ gốc (Google Dịch công khai, không cần khóa).
 *
 * Dịch nhiều câu trong MỘT lần gọi để Google không chặn vì gọi quá nhiều (lỗi 429).
 */
final class Translator {

    /** Google đang tạm chặn vì gọi quá nhiều. */
    static final class RateLimited extends Exception {}

    // Các chữ cái chỉ có trong tiếng Việt.
    private static final Pattern VIETNAMESE = Pattern.compile(
            "[ăâđêôơưĂÂĐÊÔƠƯ"
                    + "ạảấầẩẫậắằẳẵặẹẻẽếềểễệỉịọỏốồổỗộớờởỡợụủứừửữựỳỵỷỹ"
                    + "ẠẢẤẦẨẪẬẮẰẲẴẶẸẺẼẾỀỂỄỆỈỊỌỎỐỒỔỖỘỚỜỞỠỢỤỦỨỪỬỮỰỲỴỶỸ]");
    private static final Pattern NON_LATIN = Pattern.compile("[\\p{L}&&[^\\p{IsLatin}]]");
    private static final Pattern HAS_LETTER = Pattern.compile("\\p{L}.*\\p{L}|\\p{IsIdeographic}");
    private static final Pattern URL_LIKE = Pattern.compile("^(https?://|www\\.)\\S+$|^\\S+\\.(com|net|org|vn)(/\\S*)?$");

    private static final int MAX_ITEMS_PER_CALL = 25;
    private static final int MAX_CHARS_PER_CALL = 4000;

    private Translator() {}

    /** Lọc nhanh tại máy: chữ nào khỏi cần dịch. */
    static boolean worthTranslating(String s) {
        if (s == null) return false;
        String t = s.trim();
        if (t.length() < 2) return false;
        if (!HAS_LETTER.matcher(t).find()) return false;     // chỉ có số, ký hiệu
        if (URL_LIKE.matcher(t).matches()) return false;      // đường link
        if (mostlyVietnamese(t)) return false;                // đã là tiếng Việt
        return true;
    }

    /** Chỉ coi là tiếng Việt khi phần lớn các chữ có dấu tiếng Việt. */
    static boolean mostlyVietnamese(String t) {
        if (NON_LATIN.matcher(t).find()) return false;
        String[] words = t.split("[\\s\\p{Punct}]+");
        int letterWords = 0, viWords = 0;
        for (String w : words) {
            if (w.isEmpty() || !w.matches(".*\\p{L}.*")) continue;
            letterWords++;
            if (VIETNAMESE.matcher(w).find()) viWords++;
        }
        if (letterWords == 0) return false;
        return viWords * 100 >= letterWords * 35;
    }

    /** Chia danh sách thành từng nhóm vừa một lần gọi. */
    static List<List<String>> chunk(List<String> texts) {
        List<List<String>> out = new ArrayList<>();
        List<String> cur = new ArrayList<>();
        int chars = 0;
        for (String t : texts) {
            String s = t.length() > 1500 ? t.substring(0, 1500) : t;
            if (!cur.isEmpty() && (cur.size() >= MAX_ITEMS_PER_CALL || chars + s.length() > MAX_CHARS_PER_CALL)) {
                out.add(cur);
                cur = new ArrayList<>();
                chars = 0;
            }
            cur.add(t);
            chars += s.length();
        }
        if (!cur.isEmpty()) out.add(cur);
        return out;
    }

    /**
     * Dịch một nhóm câu (chạy ở luồng nền).
     * @return chữ gốc -> bản dịch; "" nghĩa là không cần hiện (đã là tiếng Việt / dịch ra y hệt).
     */
    static Map<String, String> translateBatch(List<String> texts) throws RateLimited {
        Map<String, String> out = new HashMap<>();
        if (texts.isEmpty()) return out;
        try {
            StringBuilder body = new StringBuilder();
            for (String t : texts) {
                String s = t.length() > 1500 ? t.substring(0, 1500) : t;
                if (body.length() > 0) body.append('&');
                body.append("q=").append(URLEncoder.encode(s, "UTF-8"));
            }
            String json = post("https://clients5.google.com/translate_a/t?client=dict-chrome-ex&sl=auto&tl=vi",
                    body.toString());
            JSONArray arr = new JSONArray(json);
            for (int i = 0; i < texts.size() && i < arr.length(); i++) {
                String translated;
                String lang = "";
                Object o = arr.get(i);
                if (o instanceof JSONArray) {
                    JSONArray a = (JSONArray) o;
                    translated = a.optString(0, "");
                    lang = a.optString(1, "");
                } else {
                    translated = String.valueOf(o);
                }
                out.put(texts.get(i), clean(texts.get(i), translated, lang));
            }
            return out;
        } catch (RateLimited r) {
            throw r;
        } catch (Exception e) {
            // Dự phòng: cách gọi cũ, từng câu một.
            for (String t : texts) {
                String r = translateSingle(t);
                if (r != null) out.put(t, r);
            }
            return out;
        }
    }

    /** Cách gọi dự phòng (từng câu). */
    private static String translateSingle(String text) throws RateLimited {
        try {
            String q = text.length() > 1500 ? text.substring(0, 1500) : text;
            String json = post("https://translate.googleapis.com/translate_a/single?client=gtx&sl=auto&tl=vi&dt=t",
                    "q=" + URLEncoder.encode(q, "UTF-8"));
            JSONArray root = new JSONArray(json);
            String lang = root.optString(2, "");
            JSONArray parts = root.optJSONArray(0);
            if (parts == null) return null;
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < parts.length(); i++) {
                JSONArray p = parts.optJSONArray(i);
                if (p != null && !p.isNull(0)) sb.append(p.optString(0, ""));
            }
            return clean(text, sb.toString(), lang);
        } catch (RateLimited r) {
            throw r;
        } catch (Exception e) {
            return null;
        }
    }

    private static String clean(String original, String translated, String lang) {
        if ("vi".equals(lang)) return "";
        String t = translated == null ? "" : translated.trim();
        if (t.contains("&") && t.contains(";")) {
            t = (Build.VERSION.SDK_INT >= 24
                    ? Html.fromHtml(t, Html.FROM_HTML_MODE_LEGACY)
                    : Html.fromHtml(t)).toString().trim();
        }
        if (t.isEmpty() || t.equalsIgnoreCase(original.trim())) return "";
        return t;
    }

    private static String post(String url, String body) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        try {
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(10000);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded;charset=UTF-8");
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android) DichManHinh/1.4");
            try (OutputStream os = conn.getOutputStream()) {
                os.write(body.getBytes(StandardCharsets.UTF_8));
            }
            int code = conn.getResponseCode();
            if (code == 429 || code == 503) throw new RateLimited();
            if (code != 200) throw new Exception("HTTP " + code);
            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) sb.append(line);
            }
            return sb.toString();
        } finally {
            conn.disconnect();
        }
    }
}
