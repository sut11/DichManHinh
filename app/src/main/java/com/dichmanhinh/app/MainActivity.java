package com.dichmanhinh.app;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/** Màn hình mở app: hướng dẫn bật dịch vụ Trợ năng. */
public class MainActivity extends Activity {

    private TextView status;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        float d = getResources().getDisplayMetrics().density;
        int pad = (int) (20 * d);

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(pad, pad * 2, pad, pad);

        TextView title = text("Dịch Màn Hình", 26, true);
        col.addView(title);

        status = text("", 17, true);
        status.setPadding(0, pad, 0, pad / 2);
        col.addView(status);

        col.addView(text(
                "App tự nhận ra mọi ngôn ngữ trên màn hình và hiện bản dịch tiếng Việt đè lên đúng chỗ. "
                        + "Lướt tới đâu, dịch tới đó, ở app nào cũng được.\n\n"
                        + "Cách bật:\n"
                        + "1. Bấm nút \"Bật dịch\" bên dưới.\n"
                        + "2. Tìm \"Dịch Màn Hình\" trong danh sách (có thể nằm trong mục \"Ứng dụng đã tải xuống\"), bật lên và bấm Đồng ý.\n\n"
                        + "Nếu nút bật bị mờ hoặc báo \"Cài đặt bị hạn chế\": bấm nút \"Thông tin ứng dụng\" → "
                        + "bấm dấu ⋮ ở góc trên → \"Cho phép cài đặt bị hạn chế\", rồi làm lại bước 1.\n\n"
                        + "Khi đang dùng: bấm nút tròn \"VI\" để tạm dừng/tiếp tục dịch, kéo để dời chỗ nút, GIỮ LÂU để tắt hẳn app (không chạy ngầm, không tốn pin). Muốn bật lại nhanh: bật \"Phím tắt dành cho Dịch Màn Hình\" trong Trợ năng.\n\n"
                        + "Đọc truyện tranh: bấm nút \"ẢNH\" (chuyển màu cam) để dịch cả chữ nằm trong hình. "
                        + "Chế độ này tốn pin hơn, đọc xong thì bấm lại để tắt. Cần Android 11 trở lên. "
                        + "Ảnh được nhận dạng chữ ngay trên máy, chỉ có chữ được gửi đi dịch.\n\n"
                        + "Lưu ý: chữ trên màn hình được gửi tới Google Dịch để dịch. App không đọc ô nhập liệu và mật khẩu. "
                        + "Chữ trong hình ảnh: dùng nút \"ẢNH\".",
                15, false));

        Button open = new Button(this);
        open.setText("Bật dịch (mở Trợ năng)");
        open.setOnClickListener(v -> startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        blp.topMargin = pad;
        col.addView(open, blp);

        Button info = new Button(this);
        info.setText("Thông tin ứng dụng");
        info.setOnClickListener(v -> {
            Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
            i.setData(Uri.parse("package:" + getPackageName()));
            startActivity(i);
        });
        col.addView(info, new LinearLayout.LayoutParams(blp));

        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(Color.WHITE);
        sv.addView(col);
        setContentView(sv);
    }

    @Override
    protected void onResume() {
        super.onResume();
        boolean on = isServiceOn();
        status.setText(on ? "✅ Đang bật. Mở app bất kỳ và lướt thử." : "⛔ Chưa bật. Làm theo hướng dẫn bên dưới.");
        status.setTextColor(on ? Color.rgb(20, 140, 60) : Color.rgb(200, 40, 40));
    }

    private boolean isServiceOn() {
        String list = Settings.Secure.getString(getContentResolver(),
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        if (TextUtils.isEmpty(list)) return false;
        String me = getPackageName() + "/" + TranslateService.class.getName();
        String meShort = getPackageName() + "/." + TranslateService.class.getSimpleName();
        for (String s : list.split(":")) {
            if (s.equalsIgnoreCase(me) || s.equalsIgnoreCase(meShort)) return true;
        }
        return false;
    }

    private TextView text(String s, int sp, boolean bold) {
        TextView tv = new TextView(this);
        tv.setText(s);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        tv.setTextColor(Color.rgb(30, 30, 30));
        tv.setGravity(Gravity.START);
        if (bold) tv.setTypeface(tv.getTypeface(), android.graphics.Typeface.BOLD);
        tv.setLineSpacing(0, 1.15f);
        return tv;
    }
}
