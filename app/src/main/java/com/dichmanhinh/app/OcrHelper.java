package com.dichmanhinh.app;

import android.graphics.Bitmap;
import android.graphics.Rect;

import com.google.android.gms.tasks.Task;
import com.google.android.gms.tasks.Tasks;
import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.text.Text;
import com.google.mlkit.vision.text.TextRecognition;
import com.google.mlkit.vision.text.TextRecognizer;
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions;
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions;
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions;

import java.util.ArrayList;
import java.util.List;

/**
 * Nhận dạng chữ trong ảnh chụp màn hình (truyện tranh, ảnh, game) ngay trên máy.
 * Chạy 3 bộ nhận dạng Hàn / Trung / Nhật (cả 3 đều đọc được chữ La-tinh: Anh, Pháp...)
 * rồi chọn kết quả đọc được nhiều chữ nhất.
 */
final class OcrHelper {

    /** Một khung chữ tìm thấy trong ảnh. */
    static final class Block {
        final String text;
        final Rect bounds;

        Block(String text, Rect bounds) {
            this.text = text;
            this.bounds = bounds;
        }
    }

    interface Callback {
        void onResult(List<Block> blocks);
    }

    private final TextRecognizer korean =
            TextRecognition.getClient(new KoreanTextRecognizerOptions.Builder().build());
    private final TextRecognizer chinese =
            TextRecognition.getClient(new ChineseTextRecognizerOptions.Builder().build());
    private final TextRecognizer japanese =
            TextRecognition.getClient(new JapaneseTextRecognizerOptions.Builder().build());

    void recognize(Bitmap bitmap, Callback cb) {
        Task<Text> tk, tc, tj;
        try {
            InputImage img = InputImage.fromBitmap(bitmap, 0);
            tk = korean.process(img);
            tc = chinese.process(img);
            tj = japanese.process(img);
        } catch (Throwable t) {
            bitmap.recycle();
            cb.onResult(new ArrayList<>());
            return;
        }
        Tasks.whenAllComplete(tk, tc, tj).addOnCompleteListener(all -> {
            Text best = null;
            int bestScore = -1;
            for (Task<Text> t : new Task[]{tk, tc, tj}) {
                if (!t.isSuccessful() || t.getResult() == null) continue;
                int s = score(t.getResult().getText());
                if (s > bestScore) {
                    bestScore = s;
                    best = t.getResult();
                }
            }
            List<Block> out = new ArrayList<>();
            if (best != null) {
                for (Text.TextBlock b : best.getTextBlocks()) {
                    Rect r = b.getBoundingBox();
                    if (r == null) continue;
                    String s = joinLines(b);
                    if (!s.isEmpty()) out.add(new Block(s, r));
                }
            }
            bitmap.recycle();
            cb.onResult(out);
        });
    }

    void close() {
        korean.close();
        chinese.close();
        japanese.close();
    }

    /** Điểm = số ký tự đúng chữ của bộ nhận dạng đó (Hàn/Hán/Kana) x3 + số chữ cái La-tinh. */
    private static int score(String s) {
        int cjk = 0, latin = 0;
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            Character.UnicodeScript sc = Character.UnicodeScript.of(cp);
            if (sc == Character.UnicodeScript.HANGUL || sc == Character.UnicodeScript.HAN
                    || sc == Character.UnicodeScript.HIRAGANA || sc == Character.UnicodeScript.KATAKANA) {
                cjk++;
            } else if (Character.isLetter(cp)) {
                latin++;
            }
            i += Character.charCount(cp);
        }
        return cjk * 3 + latin;
    }

    /** Ghép các dòng trong một khung: chữ Hán/Kana thì nối liền, còn lại nối bằng dấu cách. */
    private static String joinLines(Text.TextBlock b) {
        StringBuilder sb = new StringBuilder();
        for (Text.Line line : b.getLines()) {
            String l = line.getText().trim();
            if (l.isEmpty()) continue;
            if (sb.length() > 0) {
                int last = sb.codePointBefore(sb.length());
                Character.UnicodeScript sc = Character.UnicodeScript.of(last);
                boolean noSpace = sc == Character.UnicodeScript.HAN
                        || sc == Character.UnicodeScript.HIRAGANA
                        || sc == Character.UnicodeScript.KATAKANA;
                if (!noSpace) sb.append(' ');
            }
            sb.append(l);
        }
        return sb.toString().trim();
    }
}
