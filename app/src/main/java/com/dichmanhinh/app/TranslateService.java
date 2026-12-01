package com.dichmanhinh.app;

import android.accessibilityservice.AccessibilityService;
import android.annotation.SuppressLint;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.GradientDrawable;
import android.hardware.HardwareBuffer;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.util.LruCache;
import android.util.TypedValue;
import android.view.Display;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Dịch vụ Trợ năng: mỗi khi màn hình đứng yên sau khi lướt, đọc các đoạn chữ đang hiện,
 * dịch sang tiếng Việt và vẽ bản dịch đè lên đúng chỗ.
 *
 * Chế độ ẢNH (truyện tranh, ảnh, game): chụp màn hình, nhận dạng chữ trong ảnh ngay trên máy,
 * rồi dịch từng khung chữ.
 */
public class TranslateService extends AccessibilityService {

    static final String PREFS = "dich";

    private static final long SCROLL_SETTLE_MS = 350;
    private static final long CHANGE_SETTLE_MS = 600;
    private static final int MAX_ITEMS = 60;

    /** Một đoạn chữ trên màn hình. */
    private static final class Item {
        final String text;
        final Rect bounds;
        final boolean fromImage;

        Item(String text, Rect bounds, boolean fromImage) {
            this.text = text;
            this.bounds = bounds;
            this.fromImage = fromImage;
        }
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService pool = Executors.newFixedThreadPool(4);
    private final ExecutorService shotExec = Executors.newSingleThreadExecutor();
    // Bộ nhớ đệm: chữ gốc -> bản dịch ("" nghĩa là không cần hiện).
    private final LruCache<String, String> cache = new LruCache<>(3000);
    private final Set<String> pending = Collections.synchronizedSet(new HashSet<>());

    private WindowManager wm;
    private FrameLayout overlay;
    private LinearLayout bubbles;
    private TextView btnVi, btnImg;
    private WindowManager.LayoutParams bubbleLp;

    private boolean enabled = true;     // đang dịch hay tạm dừng
    private boolean imageMode = false;  // có dịch chữ trong ảnh không
    private boolean shotBusy = false;
    private boolean capturing = false;  // đang chờ chụp màn hình: chưa được vẽ bản dịch
    private boolean shotErrorShown = false;
    private long shotStartedAt = 0;
    private int scanId = 0;             // tăng mỗi lần màn hình đổi, để bỏ kết quả cũ

    private List<Item> textItems = new ArrayList<>();
    private List<Item> imageItems = new ArrayList<>();
    private OcrHelper ocr;

    private final Runnable refresh = this::scan;
    private final Runnable redraw = this::draw;

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        enabled = true;   // bật app là dịch ngay
        addOverlay();
        addBubbles();
        schedule(CHANGE_SETTLE_MS);
    }

    // ---------------------------------------------------------------- sự kiện

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (!enabled || event == null) return;
        CharSequence pkg = event.getPackageName();
        if (pkg != null && getPackageName().contentEquals(pkg)) return;

        switch (event.getEventType()) {
            case AccessibilityEvent.TYPE_VIEW_SCROLLED:
                // Đang lướt: giấu bản dịch cũ (vị trí đã sai), lướt xong mới vẽ lại.
                clearOverlay();
                schedule(imageMode ? SCROLL_SETTLE_MS + 250 : SCROLL_SETTLE_MS);
                break;
            case AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED:
            case AccessibilityEvent.TYPE_WINDOWS_CHANGED:
                clearOverlay();
                schedule(CHANGE_SETTLE_MS);
                break;
            case AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED:
                // Ở chế độ ảnh không quét lại khi nội dung nhích nhẹ (đỡ tốn pin, đỡ nháy).
                if (!imageMode) schedule(CHANGE_SETTLE_MS);
                break;
            default:
                break;
        }
    }

    @Override
    public void onInterrupt() {}

    @Override
    public void onDestroy() {
        main.removeCallbacksAndMessages(null);
        pool.shutdownNow();
        shotExec.shutdownNow();
        if (ocr != null) ocr.close();
        try { if (overlay != null) wm.removeView(overlay); } catch (Exception ignored) {}
        try { if (bubbles != null) wm.removeView(bubbles); } catch (Exception ignored) {}
        super.onDestroy();
    }

    private void schedule(long delay) {
        main.removeCallbacks(refresh);
        main.postDelayed(refresh, delay);
    }

    // ---------------------------------------------------------------- quét màn hình

    private void scan() {
        if (!enabled) return;
        scanId++;
        textItems = scanText();
        requestTranslations(textItems);
        if (imageMode) {
            // Chụp màn hình khi chưa có bản dịch nào đè lên, nếu không sẽ che mất chữ trong ảnh.
            imageItems = new ArrayList<>();
            capturing = true;
            main.removeCallbacks(redraw);
            if (overlay != null) overlay.removeAllViews();
            scanImage(scanId);
        } else {
            imageItems = new ArrayList<>();
            draw();
        }
    }

    private List<Item> scanText() {
        List<Item> items = new ArrayList<>();
        Rect screen = screenRect();
        List<AccessibilityNodeInfo> roots = new ArrayList<>();
        try {
            for (AccessibilityWindowInfo w : getWindows()) {
                if (w.getType() == AccessibilityWindowInfo.TYPE_APPLICATION) {
                    AccessibilityNodeInfo r = w.getRoot();
                    if (r != null) roots.add(r);
                }
            }
        } catch (Exception ignored) {}
        if (roots.isEmpty()) {
            AccessibilityNodeInfo r = getRootInActiveWindow();
            if (r != null) roots.add(r);
        }
        for (AccessibilityNodeInfo root : roots) {
            CharSequence pkg = root.getPackageName();
            if (pkg != null && getPackageName().contentEquals(pkg)) continue;
            collect(root, items, screen, 0, null);
        }
        return items;
    }

    /**
     * @param taken chữ đã lấy ở node cha (để không dịch trùng phần con nằm bên trong).
     */
    private void collect(AccessibilityNodeInfo node, List<Item> out, Rect screen, int depth, String taken) {
        if (node == null || depth > 60 || out.size() >= MAX_ITEMS) return;
        if (!node.isVisibleToUser()) return;
        if (node.isEditable() || node.isPassword()) return;   // không đụng ô nhập, mật khẩu

        // Nhiều app (Telegram, Messenger...) tự vẽ tin nhắn và chỉ đưa nội dung qua
        // "mô tả" (content description) của khung tin nhắn, nên lấy cả mô tả.
        CharSequence cs = node.getText();
        if (cs == null || cs.length() == 0) cs = node.getContentDescription();

        String mine = taken;
        if (cs != null) {
            String text = cs.toString().trim();
            boolean dup = taken != null && taken.contains(text);
            if (!dup && Translator.worthTranslating(text)) {
                Rect b = new Rect();
                node.getBoundsInScreen(b);
                long screenArea = (long) screen.width() * screen.height();
                if (b.width() > 20 && b.height() > 10 && b.intersect(screen)
                        // Bỏ các khung to (cả trang truyện, cả ảnh, khung web có tiêu đề):
                        // dịch đè lên sẽ che hết màn hình.
                        && (long) b.width() * b.height() * 100 < screenArea * 30) {
                    out.add(new Item(text, b, false));
                    mine = text;
                }
            }
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            collect(node.getChild(i), out, screen, depth + 1, mine);
        }
    }

    /** Chụp màn hình (đã giấu bản dịch) rồi nhận dạng chữ trong ảnh. */
    private void scanImage(int id) {
        if (Build.VERSION.SDK_INT < 30) { shotDone(id); return; }
        if (shotBusy) {
            // Lần chụp/nhận dạng trước bị treo quá lâu: bỏ qua nó, không để app đứng luôn.
            if (System.currentTimeMillis() - shotStartedAt > 6000) {
                shotBusy = false;
            } else {
                schedule(400);
                return;
            }
        }
        shotBusy = true;
        shotStartedAt = System.currentTimeMillis();
        // Chờ vài nhịp cho lớp bản dịch biến mất hẳn khỏi màn hình rồi mới chụp.
        main.postDelayed(() -> {
            try {
                takeScreenshot(Display.DEFAULT_DISPLAY, shotExec, new TakeScreenshotCallback() {
                    @Override
                    public void onSuccess(ScreenshotResult result) {
                        // Đã chụp xong: vẽ lại bản dịch chữ thường ngay, khỏi chờ nhận dạng ảnh.
                        main.post(() -> shotDone(id));
                        Bitmap bmp = null;
                        try (HardwareBuffer hb = result.getHardwareBuffer()) {
                            Bitmap hw = Bitmap.wrapHardwareBuffer(hb, result.getColorSpace());
                            if (hw != null) {
                                bmp = hw.copy(Bitmap.Config.ARGB_8888, false);
                                hw.recycle();
                            }
                        } catch (Exception ignored) {}
                        final Bitmap shot = bmp;
                        main.post(() -> onShot(id, shot));
                    }

                    @Override
                    public void onFailure(int errorCode) {
                        main.post(() -> {
                            shotBusy = false;
                            // Bị giới hạn tần suất chụp: thử lại chút nữa.
                            if (errorCode == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT && id == scanId) {
                                schedule(400);
                            } else {
                                if (!shotErrorShown) {
                                    shotErrorShown = true;
                                    Toast.makeText(TranslateService.this,
                                            "Không chụp được màn hình để đọc chữ trong ảnh (mã " + errorCode
                                                    + "). Thử tắt rồi bật lại app trong Trợ năng.",
                                            Toast.LENGTH_LONG).show();
                                }
                                shotDone(id);
                            }
                        });
                    }
                });
            } catch (Exception e) {
                shotBusy = false;
                shotDone(id);
            }
        }, 150);
    }

    private void shotDone(int id) {
        capturing = false;
        if (id == scanId) draw();
    }

    private void onShot(int id, Bitmap shot) {
        if (shot == null || id != scanId || !enabled || !imageMode) {
            shotBusy = false;
            if (shot != null) shot.recycle();
            return;
        }
        final Rect bubbleRect = bubbleRect();
        final List<Item> texts = textItems;
        try {
            if (ocr == null) ocr = new OcrHelper();
        } catch (Throwable t) {
            shotBusy = false;
            shot.recycle();
            return;
        }
        ocr.recognize(shot, blocks -> {
            shotBusy = false;
            if (id != scanId) return;   // màn hình đã đổi trong lúc nhận dạng
            List<Item> found = new ArrayList<>();
            for (OcrHelper.Block b : blocks) {
                if (b.bounds.width() < 12 || b.bounds.height() < 8) continue;
                if (Rect.intersects(b.bounds, bubbleRect)) continue;       // chữ trên nút của app
                if (coveredByText(b.bounds, texts)) continue;              // chữ thường đã dịch rồi
                if (!Translator.worthTranslating(b.text)) continue;
                found.add(new Item(b.text, b.bounds, true));
            }
            imageItems = found;
            requestTranslations(found);
            draw();
        });
    }

    private static boolean coveredByText(Rect r, List<Item> texts) {
        long area = (long) r.width() * r.height();
        for (Item t : texts) {
            Rect x = new Rect();
            if (x.setIntersect(r, t.bounds) && (long) x.width() * x.height() * 2 > area) return true;
        }
        return false;
    }

    // ---------------------------------------------------------------- dịch

    // Khi Google tạm chặn vì gọi nhiều: nghỉ một lúc rồi mới gọi lại (đỡ bị chặn lâu hơn).
    private volatile long blockedUntil = 0;
    private volatile long backoffMs = 5000;
    private boolean blockToastShown = false;
    // Câu dịch lỗi: chờ một lúc mới thử lại, khỏi gọi liên tục mỗi lần quét.
    private final LruCache<String, Long> failedAt = new LruCache<>(500);

    private void requestTranslations(List<Item> items) {
        long now = System.currentTimeMillis();
        if (now < blockedUntil) {
            schedule(blockedUntil - now + 200);   // hết thời gian nghỉ thì tự quét & dịch lại
            return;
        }
        List<String> todo = new ArrayList<>();
        for (Item it : items) {
            if (cache.get(it.text) != null) continue;
            Long f = failedAt.get(it.text);
            if (f != null && now - f < 10000) continue;
            if (pending.add(it.text)) todo.add(it.text);
        }
        if (todo.isEmpty()) return;

        // Gửi cả nhóm câu trong một lần gọi thay vì mỗi câu một lần.
        for (List<String> group : Translator.chunk(todo)) {
            pool.execute(() -> {
                boolean limited = false;
                java.util.Map<String, String> res = null;
                try {
                    res = Translator.translateBatch(group);
                    backoffMs = 5000;
                } catch (Translator.RateLimited r) {
                    limited = true;
                }
                long t = System.currentTimeMillis();
                for (String s : group) {
                    String v = res == null ? null : res.get(s);
                    if (v != null) cache.put(s, v); else failedAt.put(s, t);
                    pending.remove(s);
                }
                final boolean wasLimited = limited;
                main.post(() -> {
                    if (wasLimited) onRateLimited();
                    // Có bản dịch mới: vẽ lại (gộp nhiều lần thành một).
                    main.removeCallbacks(redraw);
                    main.postDelayed(redraw, 120);
                });
            });
        }
    }

    private void onRateLimited() {
        blockedUntil = System.currentTimeMillis() + backoffMs;
        backoffMs = Math.min(backoffMs * 2, 120000);
        failedAt.evictAll();   // hết giờ nghỉ thì thử lại tất cả
        if (!blockToastShown) {
            blockToastShown = true;
            Toast.makeText(this, "Google Dịch đang tạm giới hạn, app sẽ tự thử lại sau ít giây",
                    Toast.LENGTH_SHORT).show();
        }
        schedule(blockedUntil - System.currentTimeMillis() + 200);
    }

    // ---------------------------------------------------------------- vẽ

    private void draw() {
        if (overlay == null || !enabled || capturing) return;
        overlay.removeAllViews();
        int[] origin = new int[2];
        overlay.getLocationOnScreen(origin);
        float density = getResources().getDisplayMetrics().density;
        for (Item it : textItems) addLabel(it, origin, density);
        for (Item it : imageItems) addLabel(it, origin, density);
    }

    private void addLabel(Item it, int[] origin, float density) {
        String vi = cache.get(it.text);
        if (vi == null || vi.isEmpty()) return;

        TextView tv = new TextView(this);
        tv.setText(vi);
        tv.setTextColor(Color.rgb(20, 20, 20));
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        int pad = (int) (2 * density);
        tv.setPadding(pad, 0, pad, 0);
        GradientDrawable bg = new GradientDrawable();
        if (it.fromImage) {
            // Chữ trong ảnh: nền trắng đặc để che hẳn chữ gốc trong khung thoại.
            bg.setColor(Color.argb(250, 255, 255, 255));
            bg.setStroke(1, Color.argb(140, 30, 111, 232));
            tv.setGravity(Gravity.CENTER);
        } else {
            bg.setColor(Color.argb(242, 255, 250, 205));   // vàng nhạt
            bg.setStroke(1, Color.argb(120, 200, 150, 0));
        }
        bg.setCornerRadius(4 * density);
        tv.setBackground(bg);

        int w = Math.max(it.bounds.width(), (int) (40 * density));
        int h = Math.max(it.bounds.height(), (int) (16 * density));
        if (Build.VERSION.SDK_INT >= 26) {
            tv.setAutoSizeTextTypeUniformWithConfiguration(7, it.fromImage ? 20 : 16, 1,
                    TypedValue.COMPLEX_UNIT_SP);
        }
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(w, h);
        lp.leftMargin = it.bounds.left - origin[0];
        lp.topMargin = it.bounds.top - origin[1];
        overlay.addView(tv, lp);
    }

    private void clearOverlay() {
        scanId++;   // kết quả của lần quét đang chạy (nếu có) không còn đúng chỗ nữa
        main.removeCallbacks(redraw);
        if (overlay != null) overlay.removeAllViews();
    }

    private Rect screenRect() {
        DisplayMetrics dm = new DisplayMetrics();
        wm.getDefaultDisplay().getRealMetrics(dm);
        return new Rect(0, 0, dm.widthPixels, dm.heightPixels);
    }

    private Rect bubbleRect() {
        int[] p = new int[2];
        bubbles.getLocationOnScreen(p);
        int m = (int) (8 * getResources().getDisplayMetrics().density);
        return new Rect(p[0] - m, p[1] - m, p[0] + bubbles.getWidth() + m, p[1] + bubbles.getHeight() + m);
    }

    // ---------------------------------------------------------------- cửa sổ nổi

    private void addOverlay() {
        overlay = new FrameLayout(this);
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.START;
        if (Build.VERSION.SDK_INT >= 28) {
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        }
        wm.addView(overlay, lp);
    }

    /**
     * Hai nút tròn nổi:
     *  - "VI": bấm = tạm dừng/tiếp tục dịch; GIỮ LÂU = tắt hẳn app.
     *  - "ẢNH": bấm = bật/tắt dịch chữ trong ảnh (truyện tranh).
     * Kéo nút nào cũng dời được cả cụm.
     */
    private void addBubbles() {
        float d = getResources().getDisplayMetrics().density;
        int size = (int) (44 * d);

        bubbles = new LinearLayout(this);
        bubbles.setOrientation(LinearLayout.VERTICAL);

        btnVi = makeButton();
        btnImg = makeButton();
        btnImg.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        LinearLayout.LayoutParams l1 = new LinearLayout.LayoutParams(size, size);
        LinearLayout.LayoutParams l2 = new LinearLayout.LayoutParams(size, size);
        l2.topMargin = (int) (8 * d);
        bubbles.addView(btnVi, l1);
        bubbles.addView(btnImg, l2);
        updateButtons();

        bubbleLp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        bubbleLp.gravity = Gravity.TOP | Gravity.START;
        SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
        bubbleLp.x = p.getInt("bx", 0);
        bubbleLp.y = p.getInt("by", (int) (200 * d));

        attachTouch(btnVi, this::togglePause, true);
        attachTouch(btnImg, this::toggleImageMode, false);
        wm.addView(bubbles, bubbleLp);
    }

    private TextView makeButton() {
        TextView b = new TextView(this);
        b.setGravity(Gravity.CENTER);
        b.setTextColor(Color.WHITE);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        return b;
    }

    @SuppressLint("ClickableViewAccessibility")
    private void attachTouch(View v, Runnable onTap, boolean longPressTurnsOff) {
        final float d = getResources().getDisplayMetrics().density;
        v.setOnTouchListener(new View.OnTouchListener() {
            float downX, downY;
            int startX, startY;
            boolean moved, longPressed;

            // Giữ lâu nút VI = tắt hẳn app (dịch vụ Trợ năng tự tắt, không chạy ngầm nữa).
            final Runnable longPress = () -> {
                longPressed = true;
                Toast.makeText(TranslateService.this, "Đã tắt Dịch Màn Hình", Toast.LENGTH_SHORT).show();
                disableSelf();
            };

            @Override
            public boolean onTouch(View view, MotionEvent e) {
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downX = e.getRawX();
                        downY = e.getRawY();
                        startX = bubbleLp.x;
                        startY = bubbleLp.y;
                        moved = false;
                        longPressed = false;
                        if (longPressTurnsOff) main.postDelayed(longPress, 900);
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        float dx = e.getRawX() - downX, dy = e.getRawY() - downY;
                        if (Math.abs(dx) > 10 * d || Math.abs(dy) > 10 * d) {
                            moved = true;
                            main.removeCallbacks(longPress);
                        }
                        if (moved) {
                            bubbleLp.x = startX + (int) dx;
                            bubbleLp.y = startY + (int) dy;
                            wm.updateViewLayout(bubbles, bubbleLp);
                        }
                        return true;
                    case MotionEvent.ACTION_CANCEL:
                        main.removeCallbacks(longPress);
                        return true;
                    case MotionEvent.ACTION_UP:
                        main.removeCallbacks(longPress);
                        if (longPressed) return true;
                        if (moved) {
                            getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                                    .putInt("bx", bubbleLp.x).putInt("by", bubbleLp.y).apply();
                        } else {
                            onTap.run();
                        }
                        return true;
                    default:
                        return false;
                }
            }
        });
    }

    private void togglePause() {
        enabled = !enabled;
        capturing = false;
        updateButtons();
        if (enabled) schedule(100); else clearOverlay();
    }

    private void toggleImageMode() {
        if (Build.VERSION.SDK_INT < 30) {
            Toast.makeText(this, "Dịch chữ trong ảnh cần Android 11 trở lên", Toast.LENGTH_LONG).show();
            return;
        }
        imageMode = !imageMode;
        capturing = false;
        if (imageMode && !enabled) enabled = true;
        updateButtons();
        Toast.makeText(this, imageMode
                ? "Đã bật dịch chữ trong ảnh (truyện tranh)"
                : "Đã tắt dịch chữ trong ảnh", Toast.LENGTH_SHORT).show();
        clearOverlay();
        schedule(150);
    }

    private void updateButtons() {
        btnVi.setBackground(circle(enabled ? Color.argb(220, 30, 111, 232) : Color.argb(160, 120, 120, 120)));
        btnVi.setText(enabled ? "VI" : "dừng");
        btnImg.setBackground(circle(imageMode ? Color.argb(220, 230, 120, 20) : Color.argb(150, 120, 120, 120)));
        btnImg.setText("ẢNH");
    }

    private static GradientDrawable circle(int color) {
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.OVAL);
        g.setColor(color);
        return g;
    }
}
