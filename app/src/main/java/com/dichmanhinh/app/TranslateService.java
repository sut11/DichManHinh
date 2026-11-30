package com.dichmanhinh.app;

import android.accessibilityservice.AccessibilityService;
import android.annotation.SuppressLint;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.util.LruCache;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import android.widget.FrameLayout;
import android.widget.TextView;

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
 */
public class TranslateService extends AccessibilityService {

    static final String PREFS = "dich";
    static final String KEY_ENABLED = "enabled";

    private static final long SCROLL_SETTLE_MS = 350;
    private static final long CHANGE_SETTLE_MS = 600;
    private static final int MAX_ITEMS = 60;

    /** Một đoạn chữ trên màn hình. */
    private static final class Item {
        final String text;
        final Rect bounds;

        Item(String text, Rect bounds) {
            this.text = text;
            this.bounds = bounds;
        }
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService pool = Executors.newFixedThreadPool(4);
    // Bộ nhớ đệm: chữ gốc -> bản dịch ("" nghĩa là không cần hiện).
    private final LruCache<String, String> cache = new LruCache<>(3000);
    private final Set<String> pending = Collections.synchronizedSet(new HashSet<>());

    private WindowManager wm;
    private FrameLayout overlay;
    private TextView bubble;
    private WindowManager.LayoutParams bubbleLp;
    private boolean enabled = true;
    private List<Item> current = new ArrayList<>();

    private final Runnable refresh = this::scanAndDraw;

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        // Mỗi lần bật app (bằng phím tắt hoặc trong Trợ năng) là dịch ngay.
        enabled = true;
        addOverlay();
        addBubble();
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
                schedule(SCROLL_SETTLE_MS);
                break;
            case AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED:
            case AccessibilityEvent.TYPE_WINDOWS_CHANGED:
                clearOverlay();
                schedule(CHANGE_SETTLE_MS);
                break;
            case AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED:
                schedule(CHANGE_SETTLE_MS);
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
        try { if (overlay != null) wm.removeView(overlay); } catch (Exception ignored) {}
        try { if (bubble != null) wm.removeView(bubble); } catch (Exception ignored) {}
        super.onDestroy();
    }

    private void schedule(long delay) {
        main.removeCallbacks(refresh);
        main.postDelayed(refresh, delay);
    }

    // ---------------------------------------------------------------- đọc chữ

    private void scanAndDraw() {
        if (!enabled) return;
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
        current = items;

        for (Item it : items) {
            if (cache.get(it.text) == null && pending.add(it.text)) {
                final String text = it.text;
                pool.execute(() -> {
                    Translator.Result r = Translator.translate(text);
                    pending.remove(text);
                    if (r != null) {
                        cache.put(text, r.text == null ? "" : r.text);
                        main.post(() -> {
                            // Có bản dịch mới: vẽ lại (gộp nhiều lần thành một).
                            main.removeCallbacks(redraw);
                            main.postDelayed(redraw, 120);
                        });
                    }
                });
            }
        }
        draw();
    }

    private final Runnable redraw = this::draw;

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
                if (b.width() > 20 && b.height() > 10 && b.intersect(screen)) {
                    out.add(new Item(text, b));
                    mine = text;
                }
            }
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            collect(node.getChild(i), out, screen, depth + 1, mine);
        }
    }

    // ---------------------------------------------------------------- vẽ

    private void draw() {
        if (overlay == null || !enabled) return;
        overlay.removeAllViews();
        int[] origin = new int[2];
        overlay.getLocationOnScreen(origin);
        float density = getResources().getDisplayMetrics().density;

        for (Item it : current) {
            String vi = cache.get(it.text);
            if (vi == null || vi.isEmpty()) continue;

            TextView tv = new TextView(this);
            tv.setText(vi);
            tv.setTextColor(Color.rgb(20, 20, 20));
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            int pad = (int) (2 * density);
            tv.setPadding(pad, 0, pad, 0);
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(Color.argb(242, 255, 250, 205));   // vàng nhạt, hơi trong
            bg.setCornerRadius(4 * density);
            bg.setStroke(1, Color.argb(120, 200, 150, 0));
            tv.setBackground(bg);

            int w = it.bounds.width();
            int h = Math.max(it.bounds.height(), (int) (16 * density));
            if (Build.VERSION.SDK_INT >= 26) {
                tv.setAutoSizeTextTypeUniformWithConfiguration(7, 16, 1, TypedValue.COMPLEX_UNIT_SP);
            }
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(w, h);
            lp.leftMargin = it.bounds.left - origin[0];
            lp.topMargin = it.bounds.top - origin[1];
            overlay.addView(tv, lp);
        }
    }

    private void clearOverlay() {
        main.removeCallbacks(redraw);
        if (overlay != null) overlay.removeAllViews();
    }

    private Rect screenRect() {
        DisplayMetrics dm = new DisplayMetrics();
        wm.getDefaultDisplay().getRealMetrics(dm);
        return new Rect(0, 0, dm.widthPixels, dm.heightPixels);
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

    /** Nút tròn nhỏ "VI": bấm để bật/tắt dịch, kéo để dời chỗ. */
    @SuppressLint("ClickableViewAccessibility")
    private void addBubble() {
        float d = getResources().getDisplayMetrics().density;
        int size = (int) (44 * d);
        bubble = new TextView(this);
        bubble.setGravity(Gravity.CENTER);
        bubble.setTextColor(Color.WHITE);
        bubble.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        bubble.setText("VI");
        updateBubble();

        bubbleLp = new WindowManager.LayoutParams(
                size, size,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        bubbleLp.gravity = Gravity.TOP | Gravity.START;
        SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
        bubbleLp.x = p.getInt("bx", 0);
        bubbleLp.y = p.getInt("by", (int) (200 * d));

        bubble.setOnTouchListener(new View.OnTouchListener() {
            float downX, downY;
            int startX, startY;
            boolean moved, longPressed;

            // Giữ lâu nút VI = tắt hẳn app (dịch vụ Trợ năng tự tắt, không chạy ngầm nữa).
            final Runnable longPress = () -> {
                longPressed = true;
                android.widget.Toast.makeText(TranslateService.this,
                        "Đã tắt Dịch Màn Hình", android.widget.Toast.LENGTH_SHORT).show();
                disableSelf();
            };

            @Override
            public boolean onTouch(View v, MotionEvent e) {
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downX = e.getRawX();
                        downY = e.getRawY();
                        startX = bubbleLp.x;
                        startY = bubbleLp.y;
                        moved = false;
                        longPressed = false;
                        main.postDelayed(longPress, 900);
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
                            wm.updateViewLayout(bubble, bubbleLp);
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
                            toggle();
                        }
                        return true;
                    default:
                        return false;
                }
            }
        });
        wm.addView(bubble, bubbleLp);
    }

    private void toggle() {
        enabled = !enabled;
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(KEY_ENABLED, enabled).apply();
        updateBubble();
        if (enabled) schedule(100); else clearOverlay();
    }

    private void updateBubble() {
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.OVAL);
        bg.setColor(enabled ? Color.argb(220, 30, 111, 232) : Color.argb(160, 120, 120, 120));
        bubble.setBackground(bg);
        bubble.setText(enabled ? "VI" : "tắt");
    }
}
