package org.openrealm.wc3;

import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.text.InputFilter;
import android.os.Handler;
import android.os.Looper;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;
import org.libsdl2.app.SDLActivity;

/**
 * User-editable on-screen buttons drawn over the SDL surface.
 *
 * The overlay receives every touch. Contacts that start on a button drive that
 * button (keyboard keys through SDL's Android key path, or the right-click
 * mode); every other contact is forwarded unchanged to SDL as a finger, so the
 * engine's own touch handling (tap, two-finger pan/right click, pinch) keeps
 * working. Layout, opacity and visibility persist in SharedPreferences.
 */
public class TouchControls extends View {
    /* ---- model ---------------------------------------------------------- */

    static final String ACTION_KEY = "key", ACTION_RIGHT_CLICK = "rmb", ACTION_SETTINGS = "settings";
    /* A dedicated Select button arms the next tap as a mouse left click (a unit selection instead of an
     * RTS move order). The Keyboard button opens the phone IME and sends Enter to open the chat/command line. */
    static final String ACTION_SELECT = "select", ACTION_KEYBOARD = "keyboard";
    /* Control groups: the first press binds the selection (Ctrl+N), later presses recall it (N,
     * twice centres the camera), a long press binds the current selection again. ACTION_GROUP_CLEAR
     * (a separate clear button) is still honoured in layouts that kept one. */
    static final String ACTION_GROUP = "group", ACTION_GROUP_CLEAR = "groupclear";
    private final java.util.Set<Integer> boundGroups = new java.util.HashSet<>();
    private static final long GROUP_REBIND_MS = 500;

    /** Ctrl+N: the current selection becomes group N. */
    private void bindGroup(Btn b) {
        pressModifier(KeyEvent.KEYCODE_CTRL_LEFT);
        SDLActivity.onNativeKeyDown(b.keycode);
        SDLActivity.onNativeKeyUp(b.keycode);
        releaseModifier(KeyEvent.KEYCODE_CTRL_LEFT);
        boundGroups.add(b.keycode);
    }

    static final class Btn {
        String label = "";
        String action = ACTION_KEY;
        int keycode = KeyEvent.KEYCODE_A;
        boolean ctrl, shift, alt, toggle;
        float x = 0.5f, y = 0.5f; // centre, fraction of the overlay
        float size = 26f;         // radius in dp
        transient boolean down, latched, longFired;
        transient Runnable longPress;

        JSONObject toJson() throws Exception {
            JSONObject o = new JSONObject();
            o.put("label", label); o.put("action", action); o.put("keycode", keycode);
            o.put("ctrl", ctrl); o.put("shift", shift); o.put("alt", alt); o.put("toggle", toggle);
            o.put("x", (double) x); o.put("y", (double) y); o.put("size", (double) size);
            return o;
        }

        static Btn fromJson(JSONObject o) {
            Btn b = new Btn();
            b.label = o.optString("label", "");
            b.action = o.optString("action", ACTION_KEY);
            b.keycode = o.optInt("keycode", KeyEvent.KEYCODE_A);
            b.ctrl = o.optBoolean("ctrl"); b.shift = o.optBoolean("shift"); b.alt = o.optBoolean("alt");
            b.toggle = o.optBoolean("toggle");
            b.x = (float) o.optDouble("x", 0.5); b.y = (float) o.optDouble("y", 0.5);
            b.size = (float) o.optDouble("size", 26);
            return b;
        }
    }

    static Btn key(String label, int code, float x, float y, float size) {
        Btn b = new Btn();
        b.label = label; b.keycode = code; b.x = x; b.y = y; b.size = size;
        return b;
    }

    /* Default layout: only what the game screen does not already offer. With cl_touch_rts the
     * command card covers attack/stop/hold, Back is Esc, and orders need no right-click mode,
     * so the screen keeps the settings gear, the hero button and three control groups
     * (a long press re-binds a group), all in the left column clear of the minimap. */
    static List<Btn> defaults() {
        List<Btn> list = new ArrayList<>();
        Btn settings = key("", 0, 0.955f, 0.08f, 18);  // the empty right margin, clear of the HUD clock
        settings.action = ACTION_SETTINGS;
        list.add(settings);
        list.add(key("Герой", KeyEvent.KEYCODE_F1, 0.055f, 0.25f, 24));
        Btn select = key("Выбрать", 0, 0.955f, 0.92f, 22);
        select.action = ACTION_SELECT;
        list.add(select);
        /* A dedicated right-click button was the most requested control: without it there is no way to
         * use a mana potion on the ground in the first campaign mission (a two-finger tap is unreliable). */
        Btn rmb = key("ПКМ", 0, 0.955f, 0.62f, 22);
        rmb.action = ACTION_RIGHT_CLICK;
        list.add(rmb);
        Btn keyboard = key("Клав", 0, 0.88f, 0.92f, 22);
        keyboard.action = ACTION_KEYBOARD;
        list.add(keyboard);
        list.addAll(groupDefaults());
        return list;
    }

    static List<Btn> groupDefaults() {
        List<Btn> list = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            Btn g = key(String.valueOf(i + 1), KeyEvent.KEYCODE_1 + i, 0.055f, 0.40f + 0.14f * i, 22);
            g.action = ACTION_GROUP;
            list.add(g);
        }
        return list;
    }

    /* Layout v2's defaults, removed by the v3 migration wherever the player left them untouched. */
    private static final Object[][] OLD_DEFAULTS = {
        {"ПКМ", 0, 0.93f, 0.62f}, {"Атака", KeyEvent.KEYCODE_A, 0.845f, 0.62f},
        {"Стоп", KeyEvent.KEYCODE_S, 0.93f, 0.46f}, {"Стоять", KeyEvent.KEYCODE_H, 0.845f, 0.46f},
        {"Esc", KeyEvent.KEYCODE_ESCAPE, 0.93f, 0.31f}, {"Tab", KeyEvent.KEYCODE_TAB, 0.845f, 0.31f},
        {"Shift", KeyEvent.KEYCODE_SHIFT_LEFT, 0.065f, 0.36f}, {"Ctrl", KeyEvent.KEYCODE_CTRL_LEFT, 0.065f, 0.50f},
        {"Герой", KeyEvent.KEYCODE_F1, 0.15f, 0.36f}, {"Событие", KeyEvent.KEYCODE_SPACE, 0.15f, 0.50f},
        {"Герой", KeyEvent.KEYCODE_F1, 0.055f, 0.26f},  // v3
    };

    private static boolean isOldDefault(Btn b) {
        if (ACTION_GROUP.equals(b.action) || ACTION_GROUP_CLEAR.equals(b.action)) return true;
        for (Object[] d : OLD_DEFAULTS)
            if (d[0].equals(b.label) && (int) d[1] == b.keycode
                && Math.abs((float) d[2] - b.x) < 0.002f && Math.abs((float) d[3] - b.y) < 0.002f) return true;
        return false;
    }

    /* Keys offered in the editor: label shown to the user and the Android keycode SDL translates. */
    public static final List<String> KEY_NAMES = new ArrayList<>();
    public static final List<Integer> KEY_CODES = new ArrayList<>();
    static void addKey(String name, int code) { KEY_NAMES.add(name); KEY_CODES.add(code); }
    static {
        for (int i = 0; i < 26; i++) addKey(String.valueOf((char) ('A' + i)), KeyEvent.KEYCODE_A + i);
        for (int i = 0; i <= 9; i++) addKey(String.valueOf(i), KeyEvent.KEYCODE_0 + i);
        for (int i = 1; i <= 12; i++) addKey("F" + i, KeyEvent.KEYCODE_F1 + i - 1);
        addKey("Esc", KeyEvent.KEYCODE_ESCAPE);
        addKey("Tab", KeyEvent.KEYCODE_TAB);
        addKey("Пробел", KeyEvent.KEYCODE_SPACE);
        addKey("Enter", KeyEvent.KEYCODE_ENTER);
        addKey("Backspace", KeyEvent.KEYCODE_DEL);
        addKey("Delete", KeyEvent.KEYCODE_FORWARD_DEL);
        addKey("Insert", KeyEvent.KEYCODE_INSERT);
        addKey("Home", KeyEvent.KEYCODE_MOVE_HOME);
        addKey("End", KeyEvent.KEYCODE_MOVE_END);
        addKey("Page Up", KeyEvent.KEYCODE_PAGE_UP);
        addKey("Page Down", KeyEvent.KEYCODE_PAGE_DOWN);
        addKey("Стрелка вверх", KeyEvent.KEYCODE_DPAD_UP);
        addKey("Стрелка вниз", KeyEvent.KEYCODE_DPAD_DOWN);
        addKey("Стрелка влево", KeyEvent.KEYCODE_DPAD_LEFT);
        addKey("Стрелка вправо", KeyEvent.KEYCODE_DPAD_RIGHT);
        addKey("Shift", KeyEvent.KEYCODE_SHIFT_LEFT);
        addKey("Ctrl", KeyEvent.KEYCODE_CTRL_LEFT);
        addKey("Alt", KeyEvent.KEYCODE_ALT_LEFT);
        addKey("Минус", KeyEvent.KEYCODE_MINUS);
        addKey("Плюс / Равно", KeyEvent.KEYCODE_EQUALS);
    }

    static String keyName(int code) {
        int i = KEY_CODES.indexOf(code);
        return i >= 0 ? KEY_NAMES.get(i) : "?";
    }

    /* ---- state ---------------------------------------------------------- */

    private static final String PREFS = "touch_controls";
    private final SharedPreferences prefs;
    private final float density;
    private List<Btn> buttons;
    private float opacity;
    private boolean hidden, editing, rightClickArmed, selectArmed;

    private static final int TARGET_FORWARD = -1, TARGET_RIGHT_CLICK = -2, TARGET_TOOLBAR = -3,
        TARGET_SELECT_CLICK = -4, TARGET_PENDING = -5;
    /* How a unit is selected: a dedicated button that arms the next tap, or a short hold on the unit. */
    static final int SELECT_BUTTON = 0, SELECT_HOLD = 1;
    private static final long SELECT_HOLD_MS = 260;  // ms; a still finger this long selects instead of moving
    private int selectMode;
    private final Map<Integer, Runnable> holdRunnables = new HashMap<>();
    private final Map<Integer, float[]> holdStarts = new HashMap<>();
    private final Map<Integer, Integer> pointerTarget = new HashMap<>();
    private final Map<Integer, Integer> modifierCount = new HashMap<>();
    private int dragIndex = -1;
    private float dragDx, dragDy, dragStartX, dragStartY;
    private boolean dragMoved;
    private final RectF addRect = new RectF(), doneRect = new RectF();

    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG), stroke = new Paint(Paint.ANTI_ALIAS_FLAG),
        text = new Paint(Paint.ANTI_ALIAS_FLAG), dashed = new Paint(Paint.ANTI_ALIAS_FLAG);

    public TouchControls(Context context) {
        super(context);
        prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        density = context.getResources().getDisplayMetrics().density;
        setFocusable(false);
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeWidth(2 * density);
        text.setTextAlign(Paint.Align.CENTER);
        text.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        dashed.setStyle(Paint.Style.STROKE);
        dashed.setStrokeWidth(2 * density);
        dashed.setPathEffect(new DashPathEffect(new float[] { 8 * density, 6 * density }, 0));
        load();
    }

    private void load() {
        opacity = prefs.getFloat("opacity", 0.7f);
        hidden = prefs.getBoolean("hidden", false);
        selectMode = prefs.getInt("select_mode", SELECT_BUTTON);
        buttons = new ArrayList<>();
        try {
            String json = prefs.getString("layout", null);
            if (json != null) {
                JSONArray array = new JSONArray(json);
                for (int i = 0; i < array.length(); i++) buttons.add(Btn.fromJson(array.getJSONObject(i)));
            }
        } catch (Exception ignored) {
            buttons.clear();
        }
        if (buttons.isEmpty()) {
            buttons = defaults();
            prefs.edit().putInt("layout_v", 6).apply();
        }
        if (prefs.getInt("layout_v", 1) < 2) {
            // v2: the plain 1/2/3 keys became control-group buttons with clear buttons under them
            List<Btn> kept = new ArrayList<>();
            for (Btn b : buttons) {
                boolean oldGroupKey = ACTION_KEY.equals(b.action) && !b.ctrl
                    && b.keycode >= KeyEvent.KEYCODE_1 && b.keycode <= KeyEvent.KEYCODE_3;
                if (!oldGroupKey && !ACTION_GROUP.equals(b.action) && !ACTION_GROUP_CLEAR.equals(b.action)) kept.add(b);
            }
            kept.addAll(groupDefaults());
            buttons = kept;
            prefs.edit().putInt("layout_v", 2).apply();
            save();
        }
        if (prefs.getInt("layout_v", 1) < 4) {
            // v3: far fewer default buttons; the player's own buttons stay
            List<Btn> kept = new ArrayList<>();
            boolean hero = false;
            for (Btn b : buttons) {
                if (isOldDefault(b)) continue;
                if (ACTION_KEY.equals(b.action) && b.keycode == KeyEvent.KEYCODE_F1) hero = true;
                kept.add(b);
            }
            for (Btn b : defaults()) {
                if (ACTION_SETTINGS.equals(b.action)) continue;
                if (ACTION_KEY.equals(b.action) && hero) continue;
                kept.add(b);
            }
            buttons = kept;
            for (Btn b : kept)  // the gear left at its old place over the HUD clock moves too
                if (ACTION_SETTINGS.equals(b.action) && Math.abs(b.x - 0.5f) < 0.002f && Math.abs(b.y - 0.06f) < 0.002f) {
                    b.x = 0.955f;
                    b.y = 0.08f;
                }
            prefs.edit().putInt("layout_v", 4).apply();
            save();
        }
        if (prefs.getInt("layout_v", 1) < 5) {
            // v5: Select and Keyboard are new; add them to existing layouts, keeping every button and
            // position the player already chose.
            for (Btn b : defaults()) {
                if (!ACTION_SELECT.equals(b.action) && !ACTION_KEYBOARD.equals(b.action)) continue;
                boolean present = false;
                for (Btn old : buttons) if (old.action.equals(b.action)) { present = true; break; }
                if (!present) buttons.add(b);
            }
            prefs.edit().putInt("layout_v", 5).apply();
            save();
        }
        if (prefs.getInt("layout_v", 1) < 6) {
            // v6: the dedicated right-click button. It is missing from every older layout because
            // v3 removed the old ПКМ default; add it back without moving anything the player chose.
            boolean present = false;
            for (Btn b : buttons) if (ACTION_RIGHT_CLICK.equals(b.action)) { present = true; break; }
            if (!present) for (Btn b : defaults())
                if (ACTION_RIGHT_CLICK.equals(b.action)) { buttons.add(b); break; }
            prefs.edit().putInt("layout_v", 6).apply();
            save();
        }
        ensureSettingsButton();
    }

    /* The settings button is the only way back into the editor, so it can be moved but never removed. */
    private void ensureSettingsButton() {
        for (Btn b : buttons) if (ACTION_SETTINGS.equals(b.action)) return;
        buttons.add(0, defaults().get(0));
    }

    private void save() {
        try {
            JSONArray array = new JSONArray();
            for (Btn b : buttons) array.put(b.toJson());
            prefs.edit().putString("layout", array.toString()).putFloat("opacity", opacity)
                .putBoolean("hidden", hidden).putInt("select_mode", selectMode).apply();
        } catch (Exception ignored) {
        }
    }

    /* ---- drawing -------------------------------------------------------- */

    private float radius(Btn b) { return b.size * density; }
    private float cx(Btn b) { return b.x * getWidth(); }
    private float cy(Btn b) { return b.y * getHeight(); }

    @Override protected void onDraw(Canvas canvas) {
        /* Gamepad mode: the engine draws its own cursor and the on-screen
         * buttons get out of the way until the screen is touched again. */
        if (padVisible && !editing) return;
        int alpha = Math.round(255 * Math.max(0.15f, Math.min(1f, opacity)));
        if (editing) {
            canvas.drawColor(0x55000000);
            drawToolbar(canvas);
        }
        for (Btn b : buttons) {
            if (hidden && !editing && !ACTION_SETTINGS.equals(b.action)) continue;
            float x = cx(b), y = cy(b), r = radius(b);
            boolean active = b.down || b.latched || (ACTION_RIGHT_CLICK.equals(b.action) && rightClickArmed);
            boolean bound = ACTION_GROUP.equals(b.action) && boundGroups.contains(b.keycode);
            fill.setColor(active ? 0xFFC8A04B : 0xFF15181E);
            fill.setAlpha(active ? Math.min(255, alpha + 40) : Math.round(alpha * 0.75f));
            canvas.drawCircle(x, y, r, fill);
            stroke.setColor(active ? 0xFFFFE7A8 : bound ? 0xFF7FD67F : 0xFFC8A04B);
            stroke.setAlpha(alpha);
            canvas.drawCircle(x, y, r, stroke);
            if (editing) {
                dashed.setColor(0xFFFFFFFF);
                canvas.drawCircle(x, y, r + 5 * density, dashed);
            }
            if (ACTION_SETTINGS.equals(b.action)) {
                drawGear(canvas, x, y, r * 0.62f, alpha);
                continue;
            }
            String label = b.label.isEmpty() ? keyName(b.keycode) : b.label;
            text.setColor(active ? 0xFF15181E : 0xFFF2E6C9);
            text.setAlpha(Math.min(255, alpha + 60));
            float size = r * 0.62f;
            text.setTextSize(size);
            float max = r * 1.7f;
            while (text.measureText(label) > max && size > 8 * density) {
                size -= density;
                text.setTextSize(size);
            }
            canvas.drawText(label, x, y - (text.descent() + text.ascent()) / 2, text);
        }
    }

    private void drawGear(Canvas canvas, float x, float y, float r, int alpha) {
        Path path = new Path();
        int teeth = 8;
        for (int i = 0; i < teeth * 2; i++) {
            double a = Math.PI * i / teeth;
            float rr = (i % 2 == 0) ? r : r * 0.78f;
            double a0 = a - Math.PI / teeth / 2, a1 = a + Math.PI / teeth / 2;
            if (i == 0) path.moveTo(x + (float) Math.cos(a0) * rr, y + (float) Math.sin(a0) * rr);
            else path.lineTo(x + (float) Math.cos(a0) * rr, y + (float) Math.sin(a0) * rr);
            path.lineTo(x + (float) Math.cos(a1) * rr, y + (float) Math.sin(a1) * rr);
        }
        path.close();
        fill.setColor(0xFFF2E6C9);
        fill.setAlpha(Math.min(255, alpha + 60));
        canvas.drawPath(path, fill);
        fill.setColor(0xFF15181E);
        fill.setAlpha(255);
        canvas.drawCircle(x, y, r * 0.36f, fill);
    }

    private void drawToolbar(Canvas canvas) {
        float w = 140 * density, h = 44 * density, gap = 16 * density, top = 14 * density;
        float left = getWidth() / 2f - w - gap / 2;
        addRect.set(left, top, left + w, top + h);
        doneRect.set(left + w + gap, top, left + 2 * w + gap, top + h);
        drawPill(canvas, addRect, "Добавить", 0xFF2A2F38);
        drawPill(canvas, doneRect, "Готово", 0xFFC8A04B);
        text.setTextSize(13 * density);
        text.setColor(0xFFF2E6C9);
        canvas.drawText("Перетаскивайте кнопки. Нажмите на кнопку, чтобы изменить или удалить её.",
            getWidth() / 2f, top + h + 24 * density, text);
    }

    private void drawPill(Canvas canvas, RectF rect, String label, int color) {
        fill.setColor(color);
        fill.setAlpha(240);
        canvas.drawRoundRect(rect, rect.height() / 2, rect.height() / 2, fill);
        text.setTextSize(16 * density);
        text.setColor(color == 0xFFC8A04B ? 0xFF15181E : 0xFFF2E6C9);
        canvas.drawText(label, rect.centerX(), rect.centerY() - (text.descent() + text.ascent()) / 2, text);
    }

    /* ---- input ---------------------------------------------------------- */

    private int hit(float x, float y) {
        for (int i = buttons.size() - 1; i >= 0; i--) {
            Btn b = buttons.get(i);
            if (hidden && !editing && !ACTION_SETTINGS.equals(b.action)) continue;
            float dx = x - cx(b), dy = y - cy(b), r = radius(b) * 1.15f;
            if (dx * dx + dy * dy <= r * r) return i;
        }
        return -1;
    }

    @Override public boolean onTouchEvent(MotionEvent event) {
        if (padVisible) {
            /* The touch that brings the buttons back goes to the game; it must
             * not press a button the player could not see. */
            padVisible = false;
            revealGesture = true;
            invalidate();
        }
        if (editing) return editTouch(event);
        int action = event.getActionMasked();
        switch (action) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_POINTER_DOWN: {
                int index = event.getActionIndex(), id = event.getPointerId(index);
                float x = event.getX(index), y = event.getY(index);
                int target = revealGesture ? -1 : hit(x, y);
                if (target >= 0) {
                    pointerTarget.put(id, target);
                    pressButton(target);
                } else if (selectMode == SELECT_HOLD && !revealGesture) {
                    /* Hold mode: keep the touch until we know whether it is a tap (move) or a still
                     * hold (select). A drag is handed to SDL at once so panning stays responsive. */
                    pointerTarget.put(id, TARGET_PENDING);
                    final int pid = id;
                    final float sx = x, sy = y, sp = event.getPressure(index);
                    holdStarts.put(id, new float[] { sx, sy, sp });
                    Runnable hold = () -> {
                        Integer t = pointerTarget.get(pid);
                        if (t == null || t.intValue() != TARGET_PENDING) return;
                        pointerTarget.put(pid, TARGET_SELECT_CLICK);
                        SDLActivity.onNativeMouse(MotionEvent.BUTTON_PRIMARY, MotionEvent.ACTION_DOWN, sx, sy, false);
                        performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
                        invalidate();
                    };
                    holdRunnables.put(id, hold);
                    postDelayed(hold, SELECT_HOLD_MS);
                } else if (selectArmed) {
                    /* The dedicated Select button: send a real mouse click so the engine selects the unit
                     * under the finger instead of reading the touch as a move/attack gesture. */
                    pointerTarget.put(id, TARGET_SELECT_CLICK);
                    SDLActivity.onNativeMouse(MotionEvent.BUTTON_PRIMARY, MotionEvent.ACTION_DOWN, x, y, false);
                    selectArmed = false;
                    invalidate();
                } else if (rightClickArmed) {
                    pointerTarget.put(id, TARGET_RIGHT_CLICK);
                    SDLActivity.onNativeMouse(MotionEvent.BUTTON_SECONDARY, MotionEvent.ACTION_DOWN, x, y, false);
                } else {
                    pointerTarget.put(id, TARGET_FORWARD);
                    forward(event, index, action);
                }
                break;
            }
            case MotionEvent.ACTION_MOVE:
                for (int i = 0; i < event.getPointerCount(); i++) {
                    int pid = event.getPointerId(i);
                    Integer target = pointerTarget.get(pid);
                    if (target != null && target == TARGET_FORWARD) forward(event, i, MotionEvent.ACTION_MOVE);
                    else if (target != null && (target == TARGET_SELECT_CLICK || target == TARGET_RIGHT_CLICK)) {
                        /* The engine builds the drag-selection rectangle from mouse motion while a mouse
                         * button is held. Previously only the initial DOWN and final UP were sent, so a
                         * marquee drawn with the «Выбрать» button (or a held selection) had zero size: no
                         * frame was drawn and the gesture was read as a plain click on release. */
                        SDLActivity.onNativeMouse(0, MotionEvent.ACTION_MOVE, event.getX(i), event.getY(i), false);
                    }
                    else if (target != null && target == TARGET_PENDING) {
                        float[] st = holdStarts.get(pid);
                        if (st != null && Math.hypot(event.getX(i) - st[0], event.getY(i) - st[1]) > 10 * density) {
                            Runnable h = holdRunnables.remove(pid);
                            if (h != null) removeCallbacks(h);
                            holdStarts.remove(pid);
                            pointerTarget.put(pid, TARGET_FORWARD);
                            float w = Math.max(1, getWidth()), hh = Math.max(1, getHeight());
                            SDLActivity.onNativeTouch(event.getDeviceId(), pid, MotionEvent.ACTION_DOWN,
                                st[0] / w, st[1] / hh, st[2]);
                            forward(event, i, MotionEvent.ACTION_MOVE);
                        }
                    }
                }
                break;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_POINTER_UP:
            case MotionEvent.ACTION_CANCEL: {
                if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) revealGesture = false;
                if (action == MotionEvent.ACTION_CANCEL) {
                    for (int i = 0; i < event.getPointerCount(); i++) release(event, i, MotionEvent.ACTION_UP);
                } else {
                    release(event, event.getActionIndex(), action);
                }
                break;
            }
            default:
                break;
        }
        return true;
    }

    private void release(MotionEvent event, int index, int action) {
        int id = event.getPointerId(index);
        Integer target = pointerTarget.remove(id);
        if (target == null) return;
        if (target == TARGET_FORWARD) {
            forward(event, index, action);
        } else if (target == TARGET_PENDING) {
            Runnable h = holdRunnables.remove(id);
            if (h != null) removeCallbacks(h);
            float[] st = holdStarts.remove(id);
            if (st != null) {
                // A quick tap: replay it as an ordinary touch so move/attack orders still work.
                float w = Math.max(1, getWidth()), hh = Math.max(1, getHeight());
                SDLActivity.onNativeTouch(0, id, MotionEvent.ACTION_DOWN, st[0] / w, st[1] / hh, st[2]);
                forward(event, index, action);
            }
        } else if (target == TARGET_SELECT_CLICK) {
            SDLActivity.onNativeMouse(0, MotionEvent.ACTION_UP, event.getX(index), event.getY(index), false);
        } else if (target == TARGET_RIGHT_CLICK) {
            SDLActivity.onNativeMouse(0, MotionEvent.ACTION_UP, event.getX(index), event.getY(index), false);
            rightClickArmed = false;
            invalidate();
        } else if (target >= 0 && target < buttons.size()) {
            releaseButton(target);
        }
    }

    private void forward(MotionEvent event, int index, int action) {
        float w = Math.max(1, getWidth()), h = Math.max(1, getHeight());
        float p = Math.min(1f, event.getPressure(index));
        SDLActivity.onNativeTouch(event.getDeviceId(), event.getPointerId(index), action,
            event.getX(index) / w, event.getY(index) / h, p);
    }

    private void pressModifier(int code) {
        Integer count = modifierCount.get(code);
        int next = (count == null ? 0 : count) + 1;
        modifierCount.put(code, next);
        if (next == 1) SDLActivity.onNativeKeyDown(code);
    }

    private void releaseModifier(int code) {
        Integer count = modifierCount.get(code);
        if (count == null || count == 0) return;
        modifierCount.put(code, count - 1);
        if (count == 1) SDLActivity.onNativeKeyUp(code);
    }

    private static boolean isModifier(int code) {
        return code == KeyEvent.KEYCODE_SHIFT_LEFT || code == KeyEvent.KEYCODE_CTRL_LEFT || code == KeyEvent.KEYCODE_ALT_LEFT;
    }

    private void keyDown(Btn b) {
        if (b.ctrl) pressModifier(KeyEvent.KEYCODE_CTRL_LEFT);
        if (b.shift) pressModifier(KeyEvent.KEYCODE_SHIFT_LEFT);
        if (b.alt) pressModifier(KeyEvent.KEYCODE_ALT_LEFT);
        if (isModifier(b.keycode)) pressModifier(b.keycode);
        else SDLActivity.onNativeKeyDown(b.keycode);
    }

    private void keyUp(Btn b) {
        if (isModifier(b.keycode)) releaseModifier(b.keycode);
        else SDLActivity.onNativeKeyUp(b.keycode);
        if (b.alt) releaseModifier(KeyEvent.KEYCODE_ALT_LEFT);
        if (b.shift) releaseModifier(KeyEvent.KEYCODE_SHIFT_LEFT);
        if (b.ctrl) releaseModifier(KeyEvent.KEYCODE_CTRL_LEFT);
    }

    /* Show the phone keyboard and open Warcraft's chat/command line (where cheats are typed). SDL's
     * DummyEdit + SDLInputConnection then forward the typed characters as SDL_TEXTINPUT events. */
    private void showKeyboard() {
        SDLActivity.onNativeKeyDown(KeyEvent.KEYCODE_ENTER);
        SDLActivity.onNativeKeyUp(KeyEvent.KEYCODE_ENTER);
        SDLActivity.showTextInput(Math.round(getWidth() * 0.15f), Math.round(getHeight() * 0.75f),
            Math.round(getWidth() * 0.7f), Math.round(getHeight() * 0.25f));
    }

    private void pressButton(int index) {
        Btn b = buttons.get(index);
        b.down = true;
        if (ACTION_SELECT.equals(b.action)) {
            selectArmed = !selectArmed;
        } else if (ACTION_KEYBOARD.equals(b.action)) {
            showKeyboard();
        } else if (ACTION_GROUP.equals(b.action)) {
            if (!boundGroups.contains(b.keycode)) {
                bindGroup(b);
                b.longFired = true;  // the release must not recall it as well
            } else {
                b.longFired = false;
                final Btn held = b;
                held.longPress = () -> {
                    if (!held.down) return;
                    held.longFired = true;
                    bindGroup(held);
                    performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
                    invalidate();
                };
                postDelayed(held.longPress, GROUP_REBIND_MS);
            }
        } else if (ACTION_GROUP_CLEAR.equals(b.action)) {
            boundGroups.remove(b.keycode);
        } else if (ACTION_KEY.equals(b.action)) {
            if (b.toggle) {
                b.latched = !b.latched;
                if (b.latched) keyDown(b); else keyUp(b);
            } else {
                keyDown(b);
            }
        }
        performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP);
        invalidate();
    }

    private void releaseButton(int index) {
        Btn b = buttons.get(index);
        b.down = false;
        if (ACTION_KEY.equals(b.action) && !b.toggle) keyUp(b);
        else if (ACTION_GROUP.equals(b.action)) {
            if (b.longPress != null) removeCallbacks(b.longPress);
            b.longPress = null;
            if (!b.longFired) {  // a short press recalls the group (twice: centres the camera)
                SDLActivity.onNativeKeyDown(b.keycode);
                SDLActivity.onNativeKeyUp(b.keycode);
            }
        }
        else if (ACTION_RIGHT_CLICK.equals(b.action)) rightClickArmed = !rightClickArmed;
        else if (ACTION_SETTINGS.equals(b.action)) showSettings();
        invalidate();
    }

    /* Leaving gameplay (dialog, editor, focus loss) must not leave keys held inside SDL. */
    void releaseAll() {
        for (Btn b : buttons) {
            if (b.down && ACTION_KEY.equals(b.action) && !b.toggle) keyUp(b);
            if (b.latched) keyUp(b);
            b.down = b.latched = false;
        }
        for (Map.Entry<Integer, Integer> entry : modifierCount.entrySet())
            if (entry.getValue() > 0) SDLActivity.onNativeKeyUp(entry.getKey());
        if (padLeftDown) { SDLActivity.onNativeMouse(0, MotionEvent.ACTION_UP, padX, padY, false); padLeftDown = false; }
        for (int i = 0; i < 4; i++) if ((padArrows & (1 << i)) != 0)
            SDLActivity.onNativeKeyUp(new int[] { KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT }[i]);
        padArrows = 0;
        padShift = padSlow = padGroupSelect = padGroupAssign = false;
        padSlowButton = padSlowAxis = padShiftButton = padShiftAxis = false;
        padLX = padLY = padRX = padRY = 0;
        padZoom = 0;
        modifierCount.clear();
        pointerTarget.clear();
        for (Runnable h : holdRunnables.values()) removeCallbacks(h);
        holdRunnables.clear();
        holdStarts.clear();
        rightClickArmed = false;
        selectArmed = false;
        invalidate();
    }


    /* ---- gamepad -------------------------------------------------------- */
    /*
     * The engine understands mouse, keyboard and touch only, so a controller is
     * translated here, matching the handheld (gptokeyb) layout:
     *   left stick = cursor (L2 held = slow), right stick = camera arrows,
     *   A = left click (hold + stick = box select), B = right click,
     *   X = Attack (A), Y = Stop (S), R3 = Hold (H), L3 held = Alt,
     *   D-Pad: up F1, down Backspace, left Space, right Tab,
     *   R1 held + A/B/X/Y/D-Pad = select group 1-8, L1 held = assign (Ctrl+n),
     *   R1 held + right stick up/down = zoom, R1 + R3 = reset zoom (F5),
     *   R2 held = Shift, Start = F10 menu, Select = Esc.
     */
    private static final float PAD_DEADZONE = 0.22f;
    private final Handler padHandler = new Handler(Looper.getMainLooper());
    private float padX = -1, padY = -1, padLX, padLY, padRX, padRY, padHatX, padHatY;
    private boolean padVisible /* gamepad mode: buttons hidden */, padSlow, padShift, padLeftDown, padRunning;
    private boolean padSlowButton, padSlowAxis, padShiftButton, padShiftAxis, revealGesture;
    private boolean padGroupSelect, padGroupAssign;
    private long padLastTick;
    private int padArrows; // bit0 up, bit1 down, bit2 left, bit3 right
    private int padZoom;   // R1 + right stick: +1 zoom in, -1 zoom out
    private long padZoomLast;

    static boolean isGamepad(InputDevice device, int source) {
        int sources = device != null ? device.getSources() : source;
        return (sources & InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD
            || (sources & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK;
    }

    private void padEnsureCursor() {
        if (padX < 0 || padY < 0) { padX = getWidth() / 2f; padY = getHeight() / 2f; }
        if (!padVisible) { padVisible = true; invalidate(); }
    }

    private void padMouseMove() {
        SDLActivity.onNativeMouse(padLeftDown ? MotionEvent.BUTTON_PRIMARY : 0,
            padLeftDown ? MotionEvent.ACTION_MOVE : MotionEvent.ACTION_HOVER_MOVE, padX, padY, false);
    }

    private void padClick(int button, boolean down) {
        padEnsureCursor();
        if (down) SDLActivity.onNativeMouse(button, MotionEvent.ACTION_DOWN, padX, padY, false);
        else SDLActivity.onNativeMouse(0, MotionEvent.ACTION_UP, padX, padY, false);
        if (button == MotionEvent.BUTTON_PRIMARY) padLeftDown = down;
    }

    private void padKey(int code, boolean down) {
        if (isModifier(code)) { if (down) pressModifier(code); else releaseModifier(code); }
        else if (down) SDLActivity.onNativeKeyDown(code);
        else SDLActivity.onNativeKeyUp(code);
    }

    /* Group layer: digit 1-8 for the face buttons and D-Pad while R1/L1 is held. */
    private static int groupDigit(int keycode) {
        switch (keycode) {
            case KeyEvent.KEYCODE_BUTTON_A: return KeyEvent.KEYCODE_1;
            case KeyEvent.KEYCODE_BUTTON_B: return KeyEvent.KEYCODE_2;
            case KeyEvent.KEYCODE_BUTTON_X: return KeyEvent.KEYCODE_3;
            case KeyEvent.KEYCODE_BUTTON_Y: return KeyEvent.KEYCODE_4;
            case KeyEvent.KEYCODE_DPAD_UP: return KeyEvent.KEYCODE_5;
            case KeyEvent.KEYCODE_DPAD_RIGHT: return KeyEvent.KEYCODE_6;
            case KeyEvent.KEYCODE_DPAD_DOWN: return KeyEvent.KEYCODE_7;
            case KeyEvent.KEYCODE_DPAD_LEFT: return KeyEvent.KEYCODE_8;
            default: return 0;
        }
    }

    /* The launcher's gamepad screen writes "pad_map" (JSON: Android button keycode -> an action:
     * "lmb", "rmb", "none" or a key's keycode as a number) into these same preferences. */
    private Map<Integer, String> padMap;

    private String padAction(int keycode) {
        if (padMap == null) {
            padMap = new HashMap<>();
            try {
                JSONObject o = new JSONObject(prefs.getString("pad_map", "{}"));
                java.util.Iterator<String> it = o.keys();
                while (it.hasNext()) { String k = it.next(); padMap.put(Integer.parseInt(k), o.getString(k)); }
            } catch (Exception ignored) { }
        }
        return padMap.get(keycode);
    }

    public static int defaultButtonKey(int keycode) {
        return buttonKeyBuiltin(keycode);
    }

    private int buttonKey(int keycode) {
        String a = padAction(keycode);
        if (a != null) {
            try { return Integer.parseInt(a); } catch (NumberFormatException e) { return 0; }
        }
        return buttonKeyBuiltin(keycode);
    }

    private static int buttonKeyBuiltin(int keycode) {
        switch (keycode) {
            case KeyEvent.KEYCODE_BUTTON_X: return KeyEvent.KEYCODE_A;
            case KeyEvent.KEYCODE_BUTTON_Y: return KeyEvent.KEYCODE_S;
            case KeyEvent.KEYCODE_BUTTON_THUMBR: return KeyEvent.KEYCODE_H;
            case KeyEvent.KEYCODE_BUTTON_THUMBL: return KeyEvent.KEYCODE_ALT_LEFT;
            case KeyEvent.KEYCODE_DPAD_UP: return KeyEvent.KEYCODE_F1;
            case KeyEvent.KEYCODE_DPAD_DOWN: return KeyEvent.KEYCODE_DEL;
            case KeyEvent.KEYCODE_DPAD_LEFT: return KeyEvent.KEYCODE_SPACE;
            case KeyEvent.KEYCODE_DPAD_RIGHT: return KeyEvent.KEYCODE_TAB;
            case KeyEvent.KEYCODE_BUTTON_START: return KeyEvent.KEYCODE_F10;
            case KeyEvent.KEYCODE_BUTTON_SELECT: return KeyEvent.KEYCODE_ESCAPE;
            default: return 0;
        }
    }

    /** Returns true when the key came from a controller and was consumed. */
    boolean handleGamepadKey(KeyEvent event) {
        if (!isGamepad(event.getDevice(), event.getSource())) return false;
        int code = event.getKeyCode();
        boolean down = event.getAction() == KeyEvent.ACTION_DOWN;
        if (event.getAction() == KeyEvent.ACTION_MULTIPLE) return true;
        if (down && event.getRepeatCount() > 0) return true; // engine handles held keys itself
        padEnsureCursor();
        switch (code) {
            case KeyEvent.KEYCODE_BUTTON_R1: padGroupSelect = down; if (!down) padZoom = 0; return true;
            case KeyEvent.KEYCODE_BUTTON_L1:
                padGroupAssign = down;
                padKey(KeyEvent.KEYCODE_CTRL_LEFT, down);
                return true;
            case KeyEvent.KEYCODE_BUTTON_L2: padSlowButton = down; padUpdateTriggers(); return true;
            case KeyEvent.KEYCODE_BUTTON_R2: padShiftButton = down; padUpdateTriggers(); return true;
            case KeyEvent.KEYCODE_BACK: code = KeyEvent.KEYCODE_BUTTON_B; break; // some pads report B as Back
            default: break;
        }
        if (padGroupSelect && code == KeyEvent.KEYCODE_BUTTON_THUMBR) { padKey(KeyEvent.KEYCODE_F5, down); return true; }
        if (padGroupSelect || padGroupAssign) {
            int digit = groupDigit(code);
            if (digit != 0) { padKey(digit, down); return true; }
        }
        String mapped = padAction(code);
        if ("lmb".equals(mapped) || (mapped == null && code == KeyEvent.KEYCODE_BUTTON_A)) { padClick(MotionEvent.BUTTON_PRIMARY, down); return true; }
        if ("rmb".equals(mapped) || (mapped == null && code == KeyEvent.KEYCODE_BUTTON_B)) { padClick(MotionEvent.BUTTON_SECONDARY, down); return true; }
        if ("none".equals(mapped)) return true;
        int key = buttonKey(code);
        if (key != 0) { padKey(key, down); return true; }
        return true; // swallow other controller buttons so SDL/Android do not act on them
    }

    private static float axis(MotionEvent event, int axis) {
        float value = event.getAxisValue(axis);
        if (Math.abs(value) < PAD_DEADZONE) return 0;
        float sign = Math.signum(value), mag = (Math.abs(value) - PAD_DEADZONE) / (1 - PAD_DEADZONE);
        return sign * mag * mag; // finer control near the centre
    }

    /** Joystick axes: sticks, triggers reported as axes, and D-Pads reported as a hat. */
    boolean handleGamepadMotion(MotionEvent event) {
        if (!isGamepad(event.getDevice(), event.getSource()) || event.getAction() != MotionEvent.ACTION_MOVE) return false;
        padLX = axis(event, MotionEvent.AXIS_X);
        padLY = axis(event, MotionEvent.AXIS_Y);
        padRX = axis(event, MotionEvent.AXIS_Z);
        padRY = axis(event, MotionEvent.AXIS_RZ);
        if (padRX == 0 && padRY == 0) { padRX = axis(event, MotionEvent.AXIS_RX); padRY = axis(event, MotionEvent.AXIS_RY); }
        float lt = Math.max(event.getAxisValue(MotionEvent.AXIS_LTRIGGER), event.getAxisValue(MotionEvent.AXIS_BRAKE));
        float rt = Math.max(event.getAxisValue(MotionEvent.AXIS_RTRIGGER), event.getAxisValue(MotionEvent.AXIS_GAS));
        padSlowAxis = lt > 0.5f;
        padShiftAxis = rt > 0.5f;
        padUpdateTriggers();
        float hatX = event.getAxisValue(MotionEvent.AXIS_HAT_X), hatY = event.getAxisValue(MotionEvent.AXIS_HAT_Y);
        padHat(hatX, hatY);
        /* R1 held turns the right stick into camera zoom (PageUp/PageDown steps). */
        padZoom = padGroupSelect ? (padRY < -0.5f ? 1 : padRY > 0.5f ? -1 : 0) : 0;
        if (padZoom != 0) { padZoomLast = 0; padStart(); }
        int arrows = 0;
        if (padGroupSelect) { padSetArrows(0); if (padLX != 0 || padLY != 0) { padEnsureCursor(); padStart(); } return true; }
        if (padRY < -0.3f) arrows |= 1;
        if (padRY > 0.3f) arrows |= 2;
        if (padRX < -0.3f) arrows |= 4;
        if (padRX > 0.3f) arrows |= 8;
        padSetArrows(arrows);
        if (padLX != 0 || padLY != 0) { padEnsureCursor(); padStart(); }
        return true;
    }

    /* L2/R2 arrive as buttons on some pads and as axes on others. */
    private void padUpdateTriggers() {
        padSlow = padSlowButton || padSlowAxis;
        boolean shift = padShiftButton || padShiftAxis;
        if (shift != padShift) { padShift = shift; padKey(KeyEvent.KEYCODE_SHIFT_LEFT, shift); }
    }

    /* A hat D-Pad becomes the same key events as a button D-Pad. */
    private void padHat(float x, float y) {
        if (Math.round(x) != Math.round(padHatX)) {
            if (Math.round(padHatX) != 0) padHatKey(Math.round(padHatX) < 0 ? KeyEvent.KEYCODE_DPAD_LEFT : KeyEvent.KEYCODE_DPAD_RIGHT, false);
            if (Math.round(x) != 0) padHatKey(Math.round(x) < 0 ? KeyEvent.KEYCODE_DPAD_LEFT : KeyEvent.KEYCODE_DPAD_RIGHT, true);
            padHatX = x;
        }
        if (Math.round(y) != Math.round(padHatY)) {
            if (Math.round(padHatY) != 0) padHatKey(Math.round(padHatY) < 0 ? KeyEvent.KEYCODE_DPAD_UP : KeyEvent.KEYCODE_DPAD_DOWN, false);
            if (Math.round(y) != 0) padHatKey(Math.round(y) < 0 ? KeyEvent.KEYCODE_DPAD_UP : KeyEvent.KEYCODE_DPAD_DOWN, true);
            padHatY = y;
        }
    }

    private void padHatKey(int dpad, boolean down) {
        if (padGroupSelect || padGroupAssign) { padKey(groupDigit(dpad), down); return; }
        int key = buttonKey(dpad);
        if (key != 0) padKey(key, down);
    }

    private void padSetArrows(int arrows) {
        int[] codes = { KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT };
        for (int i = 0; i < 4; i++) {
            boolean was = (padArrows & (1 << i)) != 0, now = (arrows & (1 << i)) != 0;
            if (was != now) padKey(codes[i], now);
        }
        padArrows = arrows;
    }

    private final Runnable padTick = new Runnable() {
        @Override public void run() {
            long now = android.os.SystemClock.uptimeMillis();
            float dt = Math.min(0.05f, (now - padLastTick) / 1000f);
            padLastTick = now;
            if (padZoom != 0 && now - padZoomLast >= 120) {
                int key = padZoom > 0 ? KeyEvent.KEYCODE_PAGE_UP : KeyEvent.KEYCODE_PAGE_DOWN;
                SDLActivity.onNativeKeyDown(key);
                SDLActivity.onNativeKeyUp(key);
                padZoomLast = now;
            }
            if (padLX == 0 && padLY == 0 && padZoom == 0) { padRunning = false; return; }
            float speed = getHeight() * (padSlow ? 0.35f : 1.1f);
            padX = Math.max(0, Math.min(getWidth() - 1, padX + padLX * speed * dt));
            padY = Math.max(0, Math.min(getHeight() - 1, padY + padLY * speed * dt));
            padMouseMove();
            padHandler.postDelayed(this, 16);
        }
    };

    private void padStart() {
        if (padRunning) return;
        padRunning = true;
        padLastTick = android.os.SystemClock.uptimeMillis();
        padHandler.post(padTick);
    }


    /* ---- editor --------------------------------------------------------- */

    private boolean editTouch(MotionEvent event) {
        int action = event.getActionMasked();
        float x = event.getX(), y = event.getY();
        if (action == MotionEvent.ACTION_DOWN) {
            if (addRect.contains(x, y)) { addButton(); dragIndex = -2; return true; }
            if (doneRect.contains(x, y)) { setEditing(false); dragIndex = -2; return true; }
            dragIndex = hit(x, y);
            if (dragIndex >= 0) {
                Btn b = buttons.get(dragIndex);
                dragDx = cx(b) - x; dragDy = cy(b) - y;
                dragStartX = x; dragStartY = y; dragMoved = false;
            }
        } else if (action == MotionEvent.ACTION_MOVE && dragIndex >= 0) {
            if (Math.hypot(x - dragStartX, y - dragStartY) > 8 * density) dragMoved = true;
            if (dragMoved) {
                Btn b = buttons.get(dragIndex);
                b.x = Math.max(0.02f, Math.min(0.98f, (x + dragDx) / getWidth()));
                b.y = Math.max(0.03f, Math.min(0.97f, (y + dragDy) / getHeight()));
                invalidate();
            }
        } else if (action == MotionEvent.ACTION_UP && dragIndex >= 0) {
            if (!dragMoved) editButton(dragIndex); else save();
            dragIndex = -1;
        } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            dragIndex = -1;
        }
        return true;
    }

    void setEditing(boolean value) {
        releaseAll();
        editing = value;
        if (!value) save();
        invalidate();
    }

    private void addButton() {
        Btn b = key("", KeyEvent.KEYCODE_A, 0.5f, 0.45f, 24);
        buttons.add(b);
        invalidate();
        editButton(buttons.size() - 1);
    }

    private AlertDialog.Builder dialog() {
        return new AlertDialog.Builder(getContext(), android.R.style.Theme_Material_Dialog_Alert);
    }

    private TextView caption(String value) {
        TextView view = new TextView(getContext());
        view.setText(value);
        view.setTextSize(13);
        view.setPadding(0, Math.round(12 * density), 0, Math.round(4 * density));
        return view;
    }

    private void editButton(int index) {
        final Btn b = buttons.get(index);
        final boolean settings = ACTION_SETTINGS.equals(b.action);
        LinearLayout panel = new LinearLayout(getContext());
        panel.setOrientation(LinearLayout.VERTICAL);
        int pad = Math.round(20 * density);
        panel.setPadding(pad, Math.round(8 * density), pad, 0);

        final EditText label = new EditText(getContext());
        final Spinner function = new Spinner(getContext());
        final CheckBox ctrl = new CheckBox(getContext()), shift = new CheckBox(getContext()),
            alt = new CheckBox(getContext()), toggle = new CheckBox(getContext());
        if (!settings) {
            panel.addView(caption("Подпись (пусто — имя клавиши)"));
            label.setText(b.label);
            label.setSingleLine(true);
            label.setFilters(new InputFilter[] { new InputFilter.LengthFilter(10) });
            panel.addView(label);

            panel.addView(caption("Действие"));
            List<String> names = new ArrayList<>();
            names.add("Правый клик (следующее касание)");
            for (String name : KEY_NAMES) names.add("Клавиша " + name);
            ArrayAdapter<String> adapter = new ArrayAdapter<>(getContext(), android.R.layout.simple_spinner_item, names);
            adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
            function.setAdapter(adapter);
            int selected = ACTION_RIGHT_CLICK.equals(b.action) ? 0 : KEY_CODES.indexOf(b.keycode) + 1;
            function.setSelection(Math.max(0, selected));
            panel.addView(function);

            panel.addView(caption("Вместе с клавишей"));
            LinearLayout mods = new LinearLayout(getContext());
            ctrl.setText("Ctrl"); ctrl.setChecked(b.ctrl);
            shift.setText("Shift"); shift.setChecked(b.shift);
            alt.setText("Alt"); alt.setChecked(b.alt);
            mods.addView(ctrl); mods.addView(shift); mods.addView(alt);
            panel.addView(mods);
            toggle.setText("Залипает (нажал — включено, ещё раз — выключено)");
            toggle.setChecked(b.toggle);
            panel.addView(toggle);
        }

        panel.addView(caption("Размер"));
        final SeekBar size = new SeekBar(getContext());
        size.setMax(56);
        size.setProgress(Math.round(b.size) - 14);
        size.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar bar, int value, boolean user) { b.size = 14 + value; invalidate(); }
            @Override public void onStartTrackingTouch(SeekBar bar) { }
            @Override public void onStopTrackingTouch(SeekBar bar) { }
        });
        panel.addView(size);

        final float originalSize = b.size;
        AlertDialog.Builder builder = dialog().setTitle(settings ? "Кнопка настроек" : "Кнопка").setView(panel)
            .setPositiveButton("Сохранить", (d, w) -> {
                if (!settings) {
                    b.label = label.getText().toString().trim();
                    int choice = function.getSelectedItemPosition();
                    if (choice == 0) {
                        b.action = ACTION_RIGHT_CLICK;
                    } else {
                        b.action = ACTION_KEY;
                        b.keycode = KEY_CODES.get(choice - 1);
                    }
                    b.ctrl = ctrl.isChecked(); b.shift = shift.isChecked(); b.alt = alt.isChecked();
                    b.toggle = toggle.isChecked();
                }
                save();
                invalidate();
            })
            .setNegativeButton("Отмена", (d, w) -> { b.size = originalSize; invalidate(); });
        if (!settings) builder.setNeutralButton("Удалить", (d, w) -> { buttons.remove(b); save(); invalidate(); });
        builder.show();
    }

    String exportLayoutJson() throws Exception {
        JSONObject root = new JSONObject();
        root.put("version", 1);
        root.put("opacity", (double) opacity);
        root.put("hidden", hidden);
        JSONArray array = new JSONArray();
        for (Btn b : buttons) array.put(b.toJson());
        root.put("layout", array);
        return root.toString(2);
    }

    void importLayoutJson(String json) throws Exception {
        JSONObject root = new JSONObject(json);
        JSONArray array = root.optJSONArray("layout");
        if (array == null) array = new JSONArray(json); // accept legacy array-only format
        List<Btn> loaded = new ArrayList<>();
        for (int i = 0; i < array.length(); i++) loaded.add(Btn.fromJson(array.getJSONObject(i)));
        if (loaded.isEmpty()) throw new Exception("empty layout");
        buttons = loaded;
        ensureSettingsButton();
        if (root.has("opacity")) opacity = (float) Math.max(0.15, Math.min(1.0, root.optDouble("opacity", opacity)));
        if (root.has("hidden")) hidden = root.optBoolean("hidden", hidden);
        releaseAll();
        save();
        invalidate();
    }

    void requestExport() {
        try {
            android.content.Intent intent = new android.content.Intent(android.content.Intent.ACTION_CREATE_DOCUMENT);
            intent.addCategory(android.content.Intent.CATEGORY_OPENABLE);
            intent.setType("application/json");
            intent.putExtra(android.content.Intent.EXTRA_TITLE, "openrealm-touch-controls.json");
            if (getContext() instanceof android.app.Activity)
                ((android.app.Activity) getContext()).startActivityForResult(intent, 9101);
        } catch (Exception e) {
            android.widget.Toast.makeText(getContext(), "Не удалось открыть диалог экспорта", android.widget.Toast.LENGTH_LONG).show();
        }
    }

    void requestImport() {
        try {
            android.content.Intent intent = new android.content.Intent(android.content.Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(android.content.Intent.CATEGORY_OPENABLE);
            intent.setType("*/*");
            if (getContext() instanceof android.app.Activity)
                ((android.app.Activity) getContext()).startActivityForResult(intent, 9102);
        } catch (Exception e) {
            android.widget.Toast.makeText(getContext(), "Не удалось открыть диалог импорта", android.widget.Toast.LENGTH_LONG).show();
        }
    }

    boolean handleActivityResult(int requestCode, int resultCode, android.content.Intent data) {
        if (requestCode != 9101 && requestCode != 9102) return false;
        if (resultCode != android.app.Activity.RESULT_OK || data == null || data.getData() == null) return true;
        android.net.Uri uri = data.getData();
        try {
            if (requestCode == 9101) {
                java.io.OutputStream out = getContext().getContentResolver().openOutputStream(uri, "wt");
                if (out == null) throw new Exception("output unavailable");
                try (java.io.OutputStreamWriter w = new java.io.OutputStreamWriter(out, java.nio.charset.StandardCharsets.UTF_8)) {
                    w.write(exportLayoutJson());
                }
                android.widget.Toast.makeText(getContext(), "Раскладка экспортирована", android.widget.Toast.LENGTH_LONG).show();
            } else {
                java.io.InputStream in = getContext().getContentResolver().openInputStream(uri);
                if (in == null) throw new Exception("input unavailable");
                java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
                try (java.io.InputStream ins = in) {
                    byte[] tmp = new byte[8192];
                    int n;
                    while ((n = ins.read(tmp)) != -1) {
                        buf.write(tmp, 0, n);
                        if (buf.size() > 1 << 20) throw new Exception("file too large");
                    }
                }
                importLayoutJson(new String(buf.toByteArray(), java.nio.charset.StandardCharsets.UTF_8));
                android.widget.Toast.makeText(getContext(), "Раскладка импортирована", android.widget.Toast.LENGTH_LONG).show();
            }
        } catch (Exception e) {
            android.widget.Toast.makeText(getContext(), "Ошибка: " + e.getMessage(), android.widget.Toast.LENGTH_LONG).show();
        }
        return true;
    }

    private void showSettings() {
        releaseAll();
        String[] items = { "Редактировать кнопки", "Прозрачность кнопок", hidden ? "Показать кнопки" : "Скрыть кнопки",
            "Выделение: " + (selectMode == SELECT_HOLD ? "зажатием" : "отдельной кнопкой"),
            "Экспорт раскладки", "Импорт раскладки", "Сбросить раскладку по умолчанию" };
        dialog().setTitle("Экранное управление").setItems(items, (d, which) -> {
            if (which == 0) {
                setEditing(true);
            } else if (which == 1) {
                showOpacity();
            } else if (which == 2) {
                hidden = !hidden;
                save();
                invalidate();
            } else if (which == 3) {
                showSelectMode();
            } else if (which == 4) {
                requestExport();
            } else if (which == 5) {
                requestImport();
            } else {
                dialog().setTitle("Сбросить раскладку?").setMessage("Все ваши кнопки будут заменены стандартными.")
                    .setPositiveButton("Сбросить", (d2, w2) -> { buttons = defaults(); save(); invalidate(); })
                    .setNegativeButton("Отмена", null).show();
            }
        }).setNegativeButton("Закрыть", null).show();
    }

    private void showSelectMode() {
        String[] modes = { "Отдельная кнопка «Выбрать»", "Зажатие пальца на юните" };
        dialog().setTitle("Как выделять юнитов").setSingleChoiceItems(modes, selectMode, (d, which) -> {
            selectMode = which;
            selectArmed = false;
            save();
            d.dismiss();
            android.widget.Toast.makeText(getContext(), which == SELECT_HOLD
                    ? "Держите палец на юните, чтобы выделить его"
                    : "Нажмите «Выбрать», потом коснитесь юнита",
                android.widget.Toast.LENGTH_LONG).show();
        }).setNegativeButton("Отмена", null).show();
    }

    private void showOpacity() {
        final float original = opacity;
        final SeekBar bar = new SeekBar(getContext());
        bar.setMax(85);
        bar.setProgress(Math.round(opacity * 100) - 15);
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int value, boolean user) { opacity = (15 + value) / 100f; invalidate(); }
            @Override public void onStartTrackingTouch(SeekBar s) { }
            @Override public void onStopTrackingTouch(SeekBar s) { }
        });
        LinearLayout panel = new LinearLayout(getContext());
        int pad = Math.round(20 * density);
        panel.setPadding(pad, pad, pad, 0);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.addView(bar);
        dialog().setTitle("Прозрачность кнопок").setView(panel)
            .setPositiveButton("Готово", (d, w) -> save())
            .setNegativeButton("Отмена", (d, w) -> { opacity = original; invalidate(); }).show();
    }
}
