package com.lomo.benchmark;

import android.app.UiAutomation;
import android.graphics.Rect;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.inputmethod.InputMethodManager;
import android.view.inputmethod.InputMethodSubtype;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.uiautomator.By;
import androidx.test.uiautomator.UiDevice;
import androidx.test.uiautomator.UiObject2;
import androidx.test.uiautomator.Until;
import java.util.Objects;

/** The opt-in touch journey targets AOSP LatinIME's four-row US English layout. */
final class LatinImeKeyboard {
    static final String PACKAGE = "com.android.inputmethod.latin";
    private static final String[] ROWS = {"qwertyuiop", "asdfghjkl", "zxcvbnm"};
    private final UiAutomation automation = InstrumentationRegistry.getInstrumentation().getUiAutomation();
    private final Rect bounds;

    LatinImeKeyboard(UiDevice device, long timeout) {
        // The suggestions strip and system navigation are outside the keyboard view.
        // LatinIME also exposes a parent with the same id, so match the leaf class.
        UiObject2 keyboard = Objects.requireNonNull(device.wait(Until.findObject(
                By.pkg(PACKAGE).res(PACKAGE, "keyboard_view").clazz("android.view.View")), timeout),
                "editorImeAutosave requires a visible AOSP LatinIME keyboard");
        bounds = keyboard.getVisibleBounds();
        if (bounds.left != 0 || bounds.right != device.getDisplayWidth() || bounds.isEmpty()
                || device.getDisplayHeight() <= bounds.width()) {
            throw new IllegalStateException("Expected a full-width portrait keyboard: " + bounds);
        }
        InputMethodManager manager = InstrumentationRegistry.getInstrumentation().getContext()
                .getSystemService(InputMethodManager.class);
        InputMethodSubtype subtype = Objects.requireNonNull(manager.getCurrentInputMethodSubtype(),
                "No active keyboard subtype");
        // The stock en-US subtype omits KeyboardLayoutSet. Reject other layouts
        // even when their language matches.
        if (!"en-US".equals(subtype.getLanguageTag()) || !"keyboard".equals(subtype.getMode())
                || (subtype.containsExtraValueKey("KeyboardLayoutSet")
                    && !"qwerty".equals(subtype.getExtraValueOf("KeyboardLayoutSet")))) {
            throw new IllegalStateException("Expected the US English AOSP QWERTY layout");
        }
    }

    void tap(char key) {
        if (key == '\n') {
            tapCell(9.25f, 3);
            return;
        }
        for (int row = 0; row < ROWS.length; row++) {
            int index = ROWS[row].indexOf(key);
            if (index >= 0) {
                tapCell(5f + index - (ROWS[row].length() - 1) / 2f, row);
                return;
            }
        }
        throw new IllegalArgumentException("Unsupported LatinIME key");
    }

    private void tapCell(float column, int row) {
        float x = bounds.left + bounds.width() * column / 10f;
        float y = bounds.top + bounds.height() * (row + 0.5f) / 4f;
        long down = SystemClock.uptimeMillis();
        touch(down, MotionEvent.ACTION_DOWN, x, y);
        SystemClock.sleep(16);
        touch(down, MotionEvent.ACTION_UP, x, y);
    }

    private void touch(long down, int action, float x, float y) {
        MotionEvent event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0);
        try {
            event.setSource(InputDevice.SOURCE_TOUCHSCREEN);
            if (!automation.injectInputEvent(event, true)) {
                throw new IllegalStateException("Keyboard touch injection rejected");
            }
        } finally {
            event.recycle();
        }
    }
}
