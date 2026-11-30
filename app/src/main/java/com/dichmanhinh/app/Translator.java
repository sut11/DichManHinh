package com.dichmanhinh.app;

import org.json.JSONArray;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

/**
 * Dịch một đoạn chữ bất kỳ sang tiếng Việt, tự nhận ra ngôn ngữ gốc.
 * Dùng dịch vụ Google Dịch công khai (không cần khóa API).
 */
final class Translator {

    /** Kết quả dịch: null nghĩa là không cần hiện (đã là tiếng Việt hoặc lỗi). */
    static final class Result {
        final String text;
        final String sourceLang;

        Result(String text, String sourceLang) {
            this.text = text;
            this.sourceLang = sourceLang;
        }
    }

    // Các chữ cái chỉ có trong tiếng Việt: thấy là bỏ qua, khỏi gửi đi dịch.
    private static final Pattern VIETNAMESE = Pattern.compile(
            "[ăâđêôơưĂÂĐÊÔƠƯ"
                    + "ạảấầẩẫậắằẳẵặẹẻẽếềểễệỉịọỏốồổỗộớờởỡợụủứừửữựỳỵỷỹ"
                    + "ẠẢẤẦẨẪẬẮẰẲẴẶẸẺẼẾỀỂỄỆỈỊỌỎỐỒỔỖỘỚỜỞỠỢỤỦỨỪỬỮỰỲỴỶỸ]");

    private static final Pattern NON_LATIN = Pattern.compile("[\\p{L}&&[^\\p{IsLatin}]]");

    private static final Pattern HAS_LETTER = Pattern.compile("\\p{L}.*\\p{L}|\\p{IsIdeographic}");
    private static final Pattern URL_LIKE = Pattern.compile("^(https?://|www\\.)\\S+$|^\\S+\\.(com|net|org|vn)(/\\S*)?$");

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

    /**
     * Chỉ coi là tiếng Việt khi phần lớn các chữ có dấu tiếng Việt.
     * (Tin nhắn Telegram/Messenger thường kèm "Đã xem", tên người Việt... nên không
     * được bỏ qua cả đoạn chỉ vì có vài chữ tiếng Việt.)
     */
    static boolean mostlyVietnamese(String t) {
        // Có chữ không phải La-tinh (Trung, Hàn, Nhật, Nga, Thái, Ả Rập...) thì chắc chắn cần dịch.
        if (NON_LATIN.matcher(t).find()) return false;
        String[] words = t.split("[\\s\\p{Punct}]+");
        int letterWords = 0, viWords = 0;
        for (String w : words) {
            if (w.isEmpty() || !w.matches(".*\\p{L}.*")) continue;
            letterWords++;
            if (VIETNAMESE.matcher(w).find()) viWords++;
        }
        if (letterWords == 0) return false;
        // Câu tiếng Việt thật có khoảng 40-70% chữ mang dấu riêng của tiếng Việt.
        return viWords * 100 >= letterWords * 35;
    }

    /** Gọi mạng, chạy ở luồng nền. */
    static Result translate(String text) {
        HttpURLConnection conn = null;
        try {
            String q = text.length() > 1800 ? text.substring(0, 1800) : text;
            URL url = new URL("https://translate.googleapis.com/translate_a/single?client=gtx&sl=auto&tl=vi&dt=t");
            conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(8000);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded;charset=UTF-8");
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android) DichManHinh/1.0");
            byte[] body = ("q=" + URLEncoder.encode(q, "UTF-8")).getBytes(StandardCharsets.UTF_8);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(body);
            }
            if (conn.getResponseCode() != 200) return null;

            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) sb.append(line);
            }

            JSONArray root = new JSONArray(sb.toString());
            String lang = root.optString(2, "");
            if ("vi".equals(lang)) return new Result(null, lang);

            JSONArray parts = root.optJSONArray(0);
            if (parts == null) return null;
            StringBuilder out = new StringBuilder();
            for (int i = 0; i < parts.length(); i++) {
                JSONArray p = parts.optJSONArray(i);
                if (p != null && !p.isNull(0)) out.append(p.optString(0, ""));
            }
            String translated = out.toString().trim();
            if (translated.isEmpty() || translated.equalsIgnoreCase(text.trim())) {
                return new Result(null, lang);   // tên riêng, số... dịch ra y hệt thì khỏi hiện
            }
            return new Result(translated, lang);
        } catch (Exception e) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }
}
