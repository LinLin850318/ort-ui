package dev.idroid.panel;

import android.app.Activity;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

/**
 * The typing surface for iOS: a real on-screen keyboard drawn inside the app, so typing never
 * depends on the Android IME window being raised over a full-screen surface — that was why the
 * earlier IME path looked dead. Every press is a HID keyboard report on page 0x07, held for a
 * few milliseconds so the guest's IOHID sees a clean down/up pair instead of a same-tick pair
 * it drops.
 */
final class SoftKeyboard {
    private static final int KEY_LEFTSHIFT = 0xE1;
    private static final int KEY_ENTER = 0x28, KEY_BACKSPACE = 0x2A, KEY_SPACE = 0x2C;

    private final Activity activity;
    private final PanelView panel;
    private final Keypad keypad;
    private final TextView toggle;
    private final HandlerThread worker;
    private final Handler send;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private boolean visible;
    private boolean shift;
    private FrameLayout.LayoutParams toggleLp;
    private FrameLayout.LayoutParams padLp;
    private final int baseToggleTop;
    private final int basePadBottom;

    SoftKeyboard(Activity activity, FrameLayout root, PanelView panel) {
        this.activity = activity;
        this.panel = panel;
        this.keypad = new Keypad(activity);
        this.keypad.setVisibility(View.GONE);

        padLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, dp(236), Gravity.BOTTOM);
        padLp.bottomMargin = dp(20);
        root.addView(keypad, padLp);

        toggle = new TextView(activity);
        toggle.setText("⌨");
        toggle.setTextColor(0xFFEFFFF9);
        toggle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        toggle.setGravity(Gravity.CENTER);
        toggle.setContentDescription("打开 iOS 键盘");
        android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
        bg.setColor(0xCC101419);
        bg.setCornerRadius(dp(19));
        bg.setStroke(dp(1), 0x663DE8B0);
        toggle.setBackground(bg);
        toggle.setAlpha(0.8f);
        toggle.setOnClickListener(v -> toggle());
        baseToggleTop = dp(10);
        basePadBottom = dp(20);
        toggleLp = new FrameLayout.LayoutParams(dp(44), dp(44));
        toggleLp.gravity = Gravity.TOP | Gravity.END;
        toggleLp.topMargin = baseToggleTop;
        toggleLp.rightMargin = dp(12);
        root.addView(toggle, toggleLp);

        // The panel runs edge to edge, so a button placed at "10 dp from the top" sits under
        // the clock and the cutout, where the system bar eats the tap. That is why the
        // keyboard could not be opened at all. The insets are handed in by the activity,
        // which owns the window, and keep the pad clear of the navigation bar too.
        worker = new HandlerThread("ios-keyboard");
        worker.start();
        send = new Handler(worker.getLooper());
    }

    /** Where the system bars are, from the window that owns this panel. */
    void insets(int top, int bottom, int left, int right) {
        toggleLp.topMargin = baseToggleTop + top;
        toggleLp.rightMargin = dp(12) + right;
        toggle.setLayoutParams(toggleLp);
        padLp.bottomMargin = basePadBottom + bottom;
        padLp.leftMargin = left;
        padLp.rightMargin = right;
        keypad.setLayoutParams(padLp);
    }

    private int dp(int v) {
        return Math.round(v * activity.getResources().getDisplayMetrics().density);
    }

    void toggle() {
        if (visible) hide(); else show();
    }

    void show() {
        visible = true;
        keypad.setVisibility(View.VISIBLE);
        toggle.setAlpha(1f);
    }

    void hide() {
        visible = false;
        keypad.setVisibility(View.GONE);
        toggle.setAlpha(0.8f);
    }

    void release() {
        worker.quitSafely();
    }

    /** Types a string as HID reports, one code point at a time. */
    void type(String text) {
        if (text == null || text.isEmpty()) return;
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            if (cp > 0x7E) {
                ui.post(() -> android.widget.Toast.makeText(activity,
                        "英文、数字、符号可直接输入；中文与 emoji 需要在 iOS 内切换键盘",
                        android.widget.Toast.LENGTH_SHORT).show());
                continue;
            }
            char c = (char) cp;
            int usage = usageOf(c);
            if (usage != 0) tap(usage, Character.isUpperCase(c) || isShiftedSymbol(c));
        }
    }

    void tap(int usage, boolean needShift) {
        send.post(() -> {
            if (needShift) hold(KEY_LEFTSHIFT, true);
            hold(usage, true);
            sleep(18);
            hold(usage, false);
            if (needShift) hold(KEY_LEFTSHIFT, false);
        });
    }

    private void hold(int usage, boolean down) {
        panel.keyboard(usage, down);
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static boolean isShiftedSymbol(char c) {
        return "!@#$%^&*()_+{}|:\"~<>?".indexOf(c) >= 0;
    }

    private static int usageOf(char c) {
        if (c >= 'a' && c <= 'z') return 0x04 + (c - 'a');
        if (c >= 'A' && c <= 'Z') return 0x04 + (c - 'A');
        if (c >= '1' && c <= '9') return 0x1E + (c - '1');
        if (c == '0') return 0x27;
        switch (c) {
            case ' ': return KEY_SPACE;
            case '\n': case '\r': return KEY_ENTER;
            case ',': case '<': return 0x36;
            case '.': case '>': return 0x37;
            case '/': case '?': return 0x38;
            case ';': case ':': return 0x33;
            case '\'': case '"': return 0x34;
            case '[': case '{': return 0x2F;
            case ']': case '}': return 0x30;
            case '\\': case '|': return 0x31;
            case '-': case '_': return 0x2D;
            case '=': case '+': return 0x2E;
            case '`': case '~': return 0x35;
            case '!': return 0x1E;
            case '@': return 0x1F;
            case '#': return 0x20;
            case '$': return 0x21;
            case '%': return 0x22;
            case '^': return 0x23;
            case '&': return 0x24;
            case '*': return 0x25;
            case '(': return 0x26;
            case ')': return 0x27;
            default: return 0;
        }
    }

    /** One key: its label, the HID usage it sends, and an action that is not a character. */
    private static final class Key {
        final String label;
        final int usage;
        final int action;  // 0 character, 1 shift, 2 backspace, 3 return, 4 layer, 5 hide
        final float weight;
        final RectF bounds = new RectF();

        Key(String label, int usage, int action, float weight) {
            this.label = label;
            this.usage = usage;
            this.action = action;
            this.weight = weight;
        }
    }

    private final class Keypad extends View {
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final List<Key> keys = new ArrayList<>();
        private int layer;  // 0 letters, 1 digits and punctuation
        private Key pressed;
        private final Runnable repeat = new Runnable() {
            @Override public void run() {
                if (pressed != null && pressed.action == 2) {
                    hold(KEY_BACKSPACE, true);
                    hold(KEY_BACKSPACE, false);
                    postDelayed(this, 55);
                }
            }
        };

        Keypad(Context context) {
            super(context);
            setBackgroundColor(0xF2101418);
            stroke.setColor(0x18FFFFFF);
            stroke.setStyle(Paint.Style.STROKE);
            text.setColor(0xFFF2F5F4);
            text.setTextSize(dp(15));
            text.setTextAlign(Paint.Align.CENTER);
            text.setTypeface(Typeface.DEFAULT);
            setClickable(true);
        }

        private void build() {
            keys.clear();
            if (layer == 0) {
                letters("qwertyuiop");
                letters("asdfghjkl");
                keys.add(new Key(shift ? "⇧" : "⇧", 0, 1, 1.4f));
                letters("zxcvbnm");
                keys.add(new Key("⌫", 0, 2, 1.4f));
                keys.add(new Key("?123", 0, 4, 1.7f));
                keys.add(new Key("空格", KEY_SPACE, 0, 4.4f));
                keys.add(new Key("换行", KEY_ENTER, 3, 1.7f));
                keys.add(new Key("收", 0, 5, 1.1f));
            } else {
                digits("1234567890");
                symbols(new char[]{'-', '/', ':', ';', '(', ')', '$', '&', '@', '%'});
                symbols(new char[]{'.', ',', '?', '!', '\'', '"', '#', '*', '+', '='});
                keys.add(new Key("ABC", 0, 4, 1.7f));
                keys.add(new Key("空格", KEY_SPACE, 0, 4.4f));
                keys.add(new Key("换行", KEY_ENTER, 3, 1.7f));
                keys.add(new Key("⌫", 0, 2, 1.4f));
                keys.add(new Key("收", 0, 5, 1.1f));
            }
            layout();
            invalidate();
        }

        private void letters(String row) {
            for (char c : row.toCharArray()) {
                String label = shift ? String.valueOf((char) (c - 32)) : String.valueOf(c);
                keys.add(new Key(label, 0x04 + (c - 'a'), 0, 1f));
            }
        }

        private void digits(String row) {
            for (char c : row.toCharArray()) {
                int usage = (c == '0') ? 0x27 : 0x1E + (c - '1');
                keys.add(new Key(String.valueOf(c), usage, 0, 1f));
            }
        }

        private void symbols(char[] chars) {
            for (char c : chars) keys.add(new Key(String.valueOf(c), usageOf(c), 0, 1f));
        }

        private void layout() {
            if (keys.isEmpty()) return;
            float pad = dp(3);
            List<List<Key>> lines = new ArrayList<>();
            List<Key> line = new ArrayList<>();
            float lineWeight = 0;
            for (Key k : keys) {
                if (!line.isEmpty() && lineWeight + k.weight > 10f) {
                    lines.add(line);
                    line = new ArrayList<>();
                    lineWeight = 0;
                }
                line.add(k);
                lineWeight += k.weight;
            }
            if (!line.isEmpty()) lines.add(line);

            float height = getHeight() > 0 ? getHeight() : dp(236);
            float rowHeight = (height - pad * (lines.size() + 1)) / lines.size();
            float y = pad;
            for (List<Key> l : lines) {
                float total = 0;
                for (Key k : l) total += k.weight;
                float x = pad;
                float width = getWidth() > 0 ? getWidth() : getResources().getDisplayMetrics().widthPixels;
                for (Key k : l) {
                    float w = (width - pad * 2) * (k.weight / total) - pad;
                    k.bounds.set(x, y, x + w, y + rowHeight);
                    x += w + pad;
                }
                y += rowHeight + pad;
            }
        }

        @Override
        protected void onSizeChanged(int w, int h, int oldw, int oldh) {
            super.onSizeChanged(w, h, oldw, oldh);
            if (keys.isEmpty()) build(); else layout();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            if (keys.isEmpty()) build();
            for (Key k : keys) {
                fill.setColor(k == pressed ? 0x553DE8B0 : 0x2EFFFFFF);
                canvas.drawRoundRect(k.bounds, dp(7), dp(7), fill);
                canvas.drawRoundRect(k.bounds, dp(7), dp(7), stroke);
                float baseline = k.bounds.centerY() - (text.descent() + text.ascent()) / 2f;
                canvas.drawText(k.label, k.bounds.centerX(), baseline, text);
            }
        }

        @Override
        public boolean onTouchEvent(MotionEvent e) {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN: {
                    Key k = hit(e.getX(), e.getY());
                    if (k == null) return true;
                    pressed = k;
                    invalidate();
                    if (k.action == 2) {
                        hold(KEY_BACKSPACE, true);
                        hold(KEY_BACKSPACE, false);
                        postDelayed(repeat, 420);
                    }
                    return true;
                }
                case MotionEvent.ACTION_MOVE: {
                    Key k = hit(e.getX(), e.getY());
                    if (k != pressed) {
                        pressed = k;
                        invalidate();
                    }
                    return true;
                }
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL: {
                    Key k = pressed;
                    boolean up = e.getActionMasked() == MotionEvent.ACTION_UP;
                    pressed = null;
                    invalidate();
                    removeCallbacks(repeat);
                    if (k != null) hold(KEY_BACKSPACE, false);
                    if (up && k != null && hit(e.getX(), e.getY()) == k) fire(k);
                    return true;
                }
                default:
                    return true;
            }
        }

        private void fire(Key k) {
            switch (k.action) {
                case 1:
                    shift = !shift;
                    build();
                    return;
                case 3:
                    tap(KEY_ENTER, false);
                    return;
                case 4:
                    layer = layer == 0 ? 1 : 0;
                    build();
                    return;
                case 5:
                    hide();
                    return;
                default:
                    tap(k.usage, shift && layer == 0);
            }
        }

        private Key hit(float x, float y) {
            for (Key k : keys) if (k.bounds.contains(x, y)) return k;
            return null;
        }
    }
}
