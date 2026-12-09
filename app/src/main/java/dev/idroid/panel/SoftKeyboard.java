package dev.idroid.panel;

import android.app.Activity;
import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputConnectionWrapper;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.TextView;
import android.widget.Toast;

/**
 * A soft keyboard for iOS: Android's IME commits text, and this maps each character to the
 * HID usage a hardware keyboard would send on page 0x07 (US layout). The guest sees a real
 * keyboard, not a synthetic touch keyboard, so text fields and Return/Delete work.
 *
 * Non-ASCII (Chinese/emoji) has no HID usage in this path; it is refused explicitly rather
 * than dropped silently.
 */
final class SoftKeyboard {
    private static final int PAGE_KEYBOARD = 0x07;
    private static final int KEY_LEFT_SHIFT = 0xE1, KEY_LEFT_CTRL = 0xE0, KEY_LEFT_ALT = 0xE2;
    private static final int KEY_ENTER = 0x28, KEY_ESC = 0x29, KEY_BACKSPACE = 0x2A,
            KEY_TAB = 0x2B, KEY_SPACE = 0x2C;

    private final Activity activity;
    private final PanelView panel;
    private final EditText input;
    private final TextView toggle;
    private final InputMethodManager imm;
    private boolean visible;
    private String composing = "";
    private boolean warnedUnicode;

    SoftKeyboard(Activity activity, FrameLayout root, PanelView panel) {
        this.activity = activity;
        this.panel = panel;
        this.imm = (InputMethodManager) activity.getSystemService(Context.INPUT_METHOD_SERVICE);

        input = new EditText(activity) {
            @Override
            public InputConnection onCreateInputConnection(EditorInfo out) {
                InputConnection base = super.onCreateInputConnection(out);
                if (base == null) return null;
                return new InputConnectionWrapper(base, true) {
                    @Override public boolean commitText(CharSequence text, int newPosition) {
                        commit(text == null ? "" : text.toString());
                        return true;
                    }
                    @Override public boolean setComposingText(CharSequence text, int newPosition) {
                        composingChanged(text == null ? "" : text.toString());
                        return true;
                    }
                    @Override public boolean finishComposingText() {
                        composing = "";
                        return true;
                    }
                    @Override public boolean deleteSurroundingText(int before, int after) {
                        int n = Math.max(0, before) + Math.max(0, after);
                        for (int i = 0; i < n; i++) tap(KEY_BACKSPACE, false);
                        composing = "";
                        return true;
                    }
                    @Override public boolean deleteSurroundingTextInCodePoints(int before, int after) {
                        return deleteSurroundingText(before, after);
                    }
                    @Override public boolean sendKeyEvent(KeyEvent event) {
                        if (event == null) return true;
                        if (event.getAction() == KeyEvent.ACTION_DOWN) sendAndroidKey(event.getKeyCode());
                        return true;
                    }
                    @Override public boolean performEditorAction(int action) {
                        tap(KEY_ENTER, false);
                        return true;
                    }
                };
            }
        };
        input.setTextColor(Color.TRANSPARENT);
        input.setBackgroundColor(Color.TRANSPARENT);
        input.setCursorVisible(false);
        input.setAlpha(0.01f);
        input.setSingleLine(false);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        input.setImeOptions(EditorInfo.IME_FLAG_NO_EXTRACT_UI | EditorInfo.IME_FLAG_NO_FULLSCREEN
                | EditorInfo.IME_ACTION_NONE);
        input.setShowSoftInputOnFocus(true);

        FrameLayout.LayoutParams inputLp = new FrameLayout.LayoutParams(dp(2), dp(2));
        inputLp.gravity = Gravity.BOTTOM | Gravity.START;
        root.addView(input, inputLp);

        toggle = new TextView(activity);
        toggle.setText("⌨");
        toggle.setTextColor(0xFFEFFFF9);
        toggle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        toggle.setGravity(Gravity.CENTER);
        toggle.setContentDescription("iOS 键盘");
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xCC101419);
        bg.setCornerRadius(dp(18));
        bg.setStroke(dp(1), 0x663DE8B0);
        toggle.setBackground(bg);
        toggle.setAlpha(0.82f);
        toggle.setOnClickListener(v -> toggle());
        FrameLayout.LayoutParams toggleLp = new FrameLayout.LayoutParams(dp(42), dp(42));
        toggleLp.gravity = Gravity.TOP | Gravity.END;
        toggleLp.topMargin = dp(10);
        toggleLp.rightMargin = dp(10);
        root.addView(toggle, toggleLp);
    }

    private int dp(int v) { return Math.round(v * activity.getResources().getDisplayMetrics().density); }

    void toggle() {
        if (visible) hide(); else show();
    }

    void show() {
        input.requestFocus();
        imm.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT);
        visible = true;
        toggle.setAlpha(1f);
    }

    void hide() {
        imm.hideSoftInputFromWindow(input.getWindowToken(), 0);
        input.clearFocus();
        visible = false;
        toggle.setAlpha(0.82f);
    }

    private void composingChanged(String now) {
        if (now.equals(composing)) return;
        if (now.startsWith(composing)) text(now.substring(composing.length()));
        composing = now;
    }

    private void commit(String now) {
        if (now.equals(composing)) { composing = ""; return; }
        if (now.startsWith(composing)) text(now.substring(composing.length()));
        else text(now);
        composing = "";
    }

    private void text(String value) {
        for (int i = 0; i < value.length(); ) {
            int cp = value.codePointAt(i);
            i += Character.charCount(cp);
            if (cp == '\n' || cp == '\r') { tap(KEY_ENTER, false); continue; }
            if (cp == '\t') { tap(KEY_TAB, false); continue; }
            if (cp == 0x7F || cp == 0x08) { tap(KEY_BACKSPACE, false); continue; }
            if (cp > 0x7E) {
                if (!warnedUnicode) {
                    warnedUnicode = true;
                    Toast.makeText(activity, "当前键盘只支持英文、数字和符号；中文需在 iOS 内切换键盘",
                            Toast.LENGTH_SHORT).show();
                }
                continue;
            }
            char c = (char) cp;
            int usage = usageOf(c);
            if (usage > 0) tap(usage, Character.isUpperCase(c) || shifted(c));
        }
    }

    /** US layout: whether this symbol is the shifted key of its unshifted sibling. */
    private static boolean shifted(char c) {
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
            case '\t': return KEY_TAB;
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

    /** Android IME key (Backspace/Enter/arrows) to HID. */
    private void sendAndroidKey(int keyCode) {
        int usage;
        switch (keyCode) {
            case KeyEvent.KEYCODE_DEL: usage = KEY_BACKSPACE; break;
            case KeyEvent.KEYCODE_FORWARD_DEL: usage = 0x4C; break;
            case KeyEvent.KEYCODE_ENTER: case KeyEvent.KEYCODE_NUMPAD_ENTER: usage = KEY_ENTER; break;
            case KeyEvent.KEYCODE_SPACE: usage = KEY_SPACE; break;
            case KeyEvent.KEYCODE_TAB: usage = KEY_TAB; break;
            case KeyEvent.KEYCODE_ESCAPE: usage = KEY_ESC; break;
            case KeyEvent.KEYCODE_DPAD_UP: usage = 0x52; break;
            case KeyEvent.KEYCODE_DPAD_DOWN: usage = 0x51; break;
            case KeyEvent.KEYCODE_DPAD_LEFT: usage = 0x50; break;
            case KeyEvent.KEYCODE_DPAD_RIGHT: usage = 0x4F; break;
            case KeyEvent.KEYCODE_MOVE_HOME: usage = 0x4A; break;
            case KeyEvent.KEYCODE_MOVE_END: usage = 0x4D; break;
            case KeyEvent.KEYCODE_PAGE_UP: usage = 0x4B; break;
            case KeyEvent.KEYCODE_PAGE_DOWN: usage = 0x4E; break;
            default: return;
        }
        tap(usage, false);
    }

    private void tap(int usage, boolean shift) {
        if (shift) hold(KEY_LEFT_SHIFT, true);
        panel.keyboard(usage, true);
        panel.keyboard(usage, false);
        if (shift) hold(KEY_LEFT_SHIFT, false);
    }

    private void hold(int usage, boolean down) {
        panel.keyboard(usage, down);
    }
}
