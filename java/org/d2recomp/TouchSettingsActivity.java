package org.d2recomp;

import android.app.Activity;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.Bundle;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.widget.Button;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Visual editor for Diablo II's on-screen controls. Layout is stored in "hub" prefs. */
public class TouchSettingsActivity extends Activity {
    static final String KEY = "d2_touch_layout";
    static final String[] LABELS = {"ATK", "1", "2", "3", "4", "I", "C", "T", "S", "TAB", "W", "Q", "RUN", "ALT", "ESC", "KB", "RMB"};
    static final float[] BASE = {0.25f, 0.10f, 0.10f, 0.10f, 0.10f,
        0.088f, 0.088f, 0.088f, 0.088f, 0.088f, 0.088f,
        0.088f, 0.088f, 0.088f, 0.088f, 0.088f, 0.088f};

    float sx, sy, sr, zw, zh, alpha;
    float[] bx, by, bs;
    boolean[] hidden;
    int selected = -2;  // -2 = stick, -1 = none, >=0 = button index
    boolean snap = true;
    float gridStep = 0.04f; // normalized screen step (4%)

    Preview preview;
    TextView selectionText, coordsText;
    Button hideButton, snapButton;
    final List<TextView> chips = new ArrayList<TextView>();
    final List<Button> gridButtons = new ArrayList<Button>();
    SeekBar sizeBar, radiusBar, zoneWBar, zoneHBar, alphaBar;
    boolean setting;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        bx = new float[LABELS.length]; by = new float[LABELS.length];
        bs = new float[LABELS.length]; hidden = new boolean[LABELS.length];
        load();
        buildUi();
    }

    // Phone-friendly preset: left floating-stick zone, right combat cluster, compact top utility grid.
    void defaults() {
        sx = 0.18f; sy = 0.64f; sr = 0.14f;
        zw = 0.20f; zh = 0.32f; alpha = 0.92f;
        // ATK + potions 1-4 near right thumb
        bx[0] = 0.88f; by[0] = 0.76f; // ATK
        bx[1] = 0.76f; by[1] = 0.82f; // 1
        bx[2] = 0.76f; by[2] = 0.68f; // 2
        bx[3] = 0.76f; by[3] = 0.54f; // 3
        bx[4] = 0.84f; by[4] = 0.46f; // 4
        // Utility buttons: two rows at top-right, aligned to grid
        bx[5] = 0.56f; by[5] = 0.08f; // I
        bx[6] = 0.64f; by[6] = 0.08f; // C
        bx[7] = 0.72f; by[7] = 0.08f; // T
        bx[8] = 0.80f; by[8] = 0.08f; // S
        bx[9] = 0.88f; by[9] = 0.08f; // TAB
        bx[10] = 0.96f; by[10] = 0.08f; // W
        bx[11] = 0.56f; by[11] = 0.18f; // Q
        bx[12] = 0.64f; by[12] = 0.18f; // RUN
        bx[13] = 0.72f; by[13] = 0.18f; // ALT
        bx[14] = 0.80f; by[14] = 0.18f; // ESC
        bx[15] = 0.88f; by[15] = 0.18f; // KB
        bx[16] = 0.94f; by[16] = 0.58f; // RMB
        for (int i = 0; i < LABELS.length; ++i) { bs[i] = 1f; hidden[i] = false; }
        bs[16] = 0.95f;
    }

    void load() {
        defaults();
        String s = getSharedPreferences("hub", MODE_PRIVATE).getString(KEY, "");
        if (s == null || s.trim().isEmpty()) return;
        String[] p = s.trim().split("\\s+");
        if (p.length < 6 + LABELS.length * 3) return;
        try {
            sx = f(p[0], sx); sy = f(p[1], sy); sr = f(p[2], sr);
            zw = f(p[3], zw); zh = f(p[4], zh); alpha = f(p[5], alpha);
            for (int i = 0; i < LABELS.length; ++i) {
                int n = 6 + i * 3;
                bx[i] = f(p[n], bx[i]); by[i] = f(p[n + 1], by[i]);
                float v = f(p[n + 2], 1f);
                hidden[i] = v <= 0.001f;
                bs[i] = hidden[i] ? 1f : v;
            }
        } catch (NumberFormatException ignored) { defaults(); }
    }

    static float f(String s, float fallback) {
        float v = Float.parseFloat(s);
        return Float.isNaN(v) || Float.isInfinite(v) ? fallback : v;
    }

    static String num(float v) { return String.format(Locale.ROOT, "%.4f", v); }

    String serialize() {
        StringBuilder b = new StringBuilder();
        b.append(num(sx)).append(' ').append(num(sy)).append(' ').append(num(sr)).append(' ')
         .append(num(zw)).append(' ').append(num(zh)).append(' ')
         .append(String.format(Locale.ROOT, "%.3f", alpha));
        for (int i = 0; i < LABELS.length; ++i)
            b.append(' ').append(num(bx[i])).append(' ').append(num(by[i])).append(' ')
             .append(hidden[i] ? "0" : num(bs[i]));
        return b.toString();
    }

    android.widget.FrameLayout panelHost;
    Button panelToggle;

    void buildUi() {
        android.widget.FrameLayout root = new android.widget.FrameLayout(this);
        root.setBackgroundColor(0xFF080A0E);

        preview = new Preview(this);
        root.addView(preview, new android.widget.FrameLayout.LayoutParams(
            android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
            android.widget.FrameLayout.LayoutParams.MATCH_PARENT));

        panelHost = new android.widget.FrameLayout(this);
        panelHost.setBackgroundColor(0xF0101318);
        int panelPad = dp(10);
        panelHost.setPadding(panelPad, panelPad, panelPad, panelPad);
        ScrollView sv = new ScrollView(this);
        sv.addView(controls());
        panelHost.addView(sv, new android.widget.FrameLayout.LayoutParams(
            android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
            android.widget.FrameLayout.LayoutParams.MATCH_PARENT));
        android.widget.FrameLayout.LayoutParams panelLp = new android.widget.FrameLayout.LayoutParams(
            dp(320), android.widget.FrameLayout.LayoutParams.MATCH_PARENT, Gravity.END);
        root.addView(panelHost, panelLp);

        panelToggle = new Button(this);
        panelToggle.setAllCaps(false);
        panelToggle.setText("⚙");
        panelToggle.setTextSize(16);
        panelToggle.setMinWidth(0);
        panelToggle.setMinimumWidth(0);
        panelToggle.setPadding(dp(10), dp(4), dp(10), dp(4));
        panelToggle.setBackgroundColor(0xCC2A2F38);
        panelToggle.setTextColor(0xFFF2C14E);
        panelToggle.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                boolean show = panelHost.getVisibility() != View.VISIBLE;
                panelHost.setVisibility(show ? View.VISIBLE : View.GONE);
                panelToggle.setText(show ? "✕" : "⚙");
            }
        });
        android.widget.FrameLayout.LayoutParams togLp = new android.widget.FrameLayout.LayoutParams(
            android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
            android.widget.FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.START);
        togLp.topMargin = dp(8);
        togLp.leftMargin = dp(8);
        root.addView(panelToggle, togLp);

        panelHost.setVisibility(View.GONE);
        setContentView(root);
        refresh();
    }

    int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    LinearLayout controls() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.addView(header("Сенсорное управление", 20, 0xFFF2C14E, true));

        TextView hint = header("Нажмите элемент для выбора, затем перетащите по экрану. "
            + "Включите привязку, чтобы ставить кнопки и зону стика по сетке.",
            13, 0xFF9AA3AF, false);
        hint.setPadding(0, dp(4), 0, dp(8));
        c.addView(hint);

        selectionText = header("", 15, 0xFFF2C14E, true);
        c.addView(selectionText);
        coordsText = header("", 12, 0xFF8FA3B8, false);
        coordsText.setPadding(0, 0, 0, dp(6));
        c.addView(coordsText);

        HorizontalScrollView chipsScroll = new HorizontalScrollView(this);
        chipsScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout chipsRow = new LinearLayout(this);
        chipsRow.setOrientation(LinearLayout.HORIZONTAL);
        chipsRow.addView(chip("ЗОНА", -2));
        for (int i = 0; i < LABELS.length; ++i) chipsRow.addView(chip(LABELS[i], i));
        chipsScroll.addView(chipsRow);
        c.addView(chipsScroll, spaced(dp(4)));

        hideButton = new Button(this);
        hideButton.setAllCaps(false);
        hideButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { toggleHidden(); }
        });
        c.addView(hideButton, spaced(dp(6)));

        c.addView(header("Сетка", 14, 0xFFC8D0DA, true), spaced(dp(10)));
        snapButton = new Button(this);
        snapButton.setAllCaps(false);
        snapButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { snap = !snap; refresh(); }
        });
        c.addView(snapButton, spaced(dp(4)));

        LinearLayout gridRow = new LinearLayout(this);
        gridRow.setOrientation(LinearLayout.HORIZONTAL);
        gridButtons.clear();
        gridRow.addView(gridStepButton("2%", 0.02f), weight(1f));
        gridRow.addView(gridStepButton("4%", 0.04f), weight(1f));
        gridRow.addView(gridStepButton("5%", 0.05f), weight(1f));
        c.addView(gridRow, spaced(dp(4)));

        sizeBar = slider(c, "Размер выбранной кнопки", 0, 30, 0);
        bind(sizeBar, 0);
        radiusBar = slider(c, "Радиус стика", 0, 24, 1);
        bind(radiusBar, 1);
        zoneWBar = slider(c, "Зона стика: ширина", 0, 42, 2);
        bind(zoneWBar, 2);
        zoneHBar = slider(c, "Зона стика: высота", 0, 40, 3);
        bind(zoneHBar, 3);
        alphaBar = slider(c, "Прозрачность кнопок", 0, 70, 4);
        bind(alphaBar, 4);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        Button reset = new Button(this);
        reset.setAllCaps(false);
        reset.setText("Сброс");
        reset.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { defaults(); selected = -2; refresh(); }
        });
        Button cancel = new Button(this);
        cancel.setAllCaps(false);
        cancel.setText("Отмена");
        cancel.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { finish(); }
        });
        Button save = new Button(this);
        save.setAllCaps(false);
        save.setText("Сохранить");
        save.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                getSharedPreferences("hub", MODE_PRIVATE).edit().putString(KEY, serialize()).apply();
                finish();
            }
        });
        row.addView(reset, weight(1f)); row.addView(cancel, weight(1f)); row.addView(save, weight(1.3f));
        c.addView(row, spaced(dp(14)));
        return c;
    }

    TextView header(String s, int size, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s); t.setTextSize(size); t.setTextColor(color);
        t.getPaint().setFakeBoldText(bold);
        return t;
    }

    TextView chip(String label, final int index) {
        TextView t = new TextView(this);
        t.setText(label);
        t.setTextSize(13);
        t.setTextColor(0xFFE9EDF3);
        t.setGravity(Gravity.CENTER);
        t.setPadding(dp(10), dp(6), dp(10), dp(6));
        t.setBackgroundColor(0xFF2A2F38);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.rightMargin = dp(4);
        t.setLayoutParams(lp);
        t.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { selected = index; refresh(); }
        });
        chips.add(t);
        return t;
    }

    Button gridStepButton(String label, final float step) {
        Button b = new Button(this);
        b.setAllCaps(false);
        b.setText(label);
        b.setTag(Float.valueOf(step));
        b.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { gridStep = step; snap = true; refresh(); }
        });
        gridButtons.add(b);
        return b;
    }

    LinearLayout.LayoutParams spaced(int top) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        p.topMargin = top;
        return p;
    }

    LinearLayout.LayoutParams weight(float w) {
        return new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, w);
    }

    SeekBar slider(LinearLayout c, String title, int minProgress, int maxProgress, final int what) {
        TextView t = header(title, 13, 0xFFC8D0DA, false);
        c.addView(t, spaced(dp(8)));
        SeekBar b = new SeekBar(this);
        b.setMax(maxProgress - minProgress);
        c.addView(b, spaced(dp(2)));
        return b;
    }

    void bind(final SeekBar b, final int what) {
        b.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar bar, int p, boolean user) {
                if (setting || !user) return;
                apply(what, p);
            }
            @Override public void onStartTrackingTouch(SeekBar bar) {}
            @Override public void onStopTrackingTouch(SeekBar bar) {}
        });
    }

    void apply(int what, int p) {
        switch (what) {
            case 0:
                if (selected >= 0) bs[selected] = 0.5f + p * 0.05f;
                break;
            case 1: sr = 0.06f + p * 0.01f; break;
            case 2: zw = 0.08f + p * 0.01f; break;
            case 3: zh = 0.10f + p * 0.01f; break;
            case 4: alpha = 0.30f + p * 0.01f; break;
        }
        refresh();
    }

    void toggleHidden() {
        if (selected < 0) return;
        hidden[selected] = !hidden[selected];
        refresh();
    }

    float snapCoord(float v) {
        if (!snap || gridStep <= 0f) return v;
        float s = Math.round(v / gridStep) * gridStep;
        return clamp(s, 0.01f, 0.99f);
    }

    void refresh() {
        setting = true;
        boolean isStick = selected == -2;
        boolean isBtn = selected >= 0;
        selectionText.setText(isStick ? "Выбрано: зона стика" : isBtn ? "Выбрано: " + LABELS[selected] : "Выберите элемент");
        if (isStick) coordsText.setText(String.format(Locale.ROOT, "X %.0f%%  Y %.0f%%", sx * 100f, sy * 100f));
        else if (isBtn) coordsText.setText(String.format(Locale.ROOT, "X %.0f%%  Y %.0f%%  %s", bx[selected] * 100f, by[selected] * 100f, hidden[selected] ? "(скрыта)" : ""));
        else coordsText.setText("Перетащите элемент на превью или выберите сверху");

        hideButton.setEnabled(isBtn);
        hideButton.setText(!isBtn ? "Скрыть/показать (выберите кнопку)" : hidden[selected] ? "Показать кнопку" : "Скрыть кнопку");
        sizeBar.setEnabled(isBtn);
        if (isBtn) sizeBar.setProgress(Math.round((bs[selected] - 0.5f) / 0.05f));
        radiusBar.setProgress(Math.round((sr - 0.06f) / 0.01f));
        zoneWBar.setProgress(Math.round((zw - 0.08f) / 0.01f));
        zoneHBar.setProgress(Math.round((zh - 0.10f) / 0.01f));
        alphaBar.setProgress(Math.round((alpha - 0.30f) / 0.01f));

        snapButton.setText(snap ? "Привязка к сетке: ВКЛ" : "Привязка к сетке: ВЫКЛ");
        for (int i = 0; i < gridButtons.size(); ++i) {
            Button b = gridButtons.get(i);
            Object tag = b.getTag();
            float step = tag instanceof Float ? ((Float) tag).floatValue() : 0f;
            boolean active = snap && Math.abs(step - gridStep) < 0.001f;
            b.setEnabled(snap);
            b.setAlpha(snap ? 1f : 0.45f);
            b.setBackgroundColor(active ? 0xFFF2C14E : 0xFF2A2F38);
            b.setTextColor(active ? 0xFF1A1408 : 0xFFE9EDF3);
        }

        for (int i = 0; i < chips.size(); ++i) {
            int index = i == 0 ? -2 : i - 1;
            chips.get(i).setBackgroundColor(index == selected ? 0xFFF2C14E : 0xFF2A2F38);
            chips.get(i).setTextColor(index == selected ? 0xFF1A1408 : 0xFFE9EDF3);
        }
        setting = false;
        if (preview != null) preview.invalidate();
    }

    float clamp(float v, float lo, float hi) { return v < lo ? lo : v > hi ? hi : v; }

    class Preview extends View {
        final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);

        Preview(Activity a) {
            super(a);
            setBackgroundColor(0xFF080A0E);
        }

        @Override protected void onDraw(Canvas c) {
            super.onDraw(c);
            float w = getWidth(), h = getHeight();
            if (w < 2 || h < 2) return;
            drawGrid(c, w, h);

            RectF zone = new RectF((sx - zw) * w, (sy - zh) * h, (sx + zw) * w, (sy + zh) * h);
            p.setStyle(Paint.Style.FILL);
            p.setColor(0x22F2C14E);
            c.drawRoundRect(zone, dp(4), dp(4), p);
            p.setStyle(Paint.Style.STROKE);
            p.setColor(selected == -2 ? 0xFFFFFFFF : 0x88F2C14E);
            p.setStrokeWidth(selected == -2 ? dp(2) : dp(1));
            c.drawRoundRect(zone, dp(4), dp(4), p);

            float r = sr * h;
            p.setStyle(Paint.Style.FILL);
            p.setColor(0x66818A96);
            c.drawCircle(sx * w, sy * h, r, p);
            p.setStyle(Paint.Style.STROKE);
            p.setColor(selected == -2 ? 0xFFFFFFFF : 0xFFF2C14E);
            p.setStrokeWidth(dp(2));
            c.drawCircle(sx * w, sy * h, r, p);
            p.setStyle(Paint.Style.FILL);
            p.setColor(0xAAE9EDF3);
            c.drawCircle(sx * w, sy * h, r * 0.42f, p);

            for (int i = 0; i < LABELS.length; ++i) {
                if (hidden[i]) continue;
                float d = BASE[i] * bs[i] * h;
                float cx = bx[i] * w, cy = by[i] * h;
                RectF rct = new RectF(cx - d / 2, cy - d / 2, cx + d / 2, cy + d / 2);
                p.setStyle(Paint.Style.FILL);
                p.setColor(i == 0 ? 0xCC8C5A22 : 0xCC2A3038);
                c.drawRoundRect(rct, d * 0.28f, d * 0.28f, p);
                p.setStyle(Paint.Style.STROKE);
                p.setColor(i == selected ? 0xFFFFFFFF : 0x66818A96);
                p.setStrokeWidth(i == selected ? dp(2) : dp(1));
                c.drawRoundRect(rct, d * 0.28f, d * 0.28f, p);
                p.setStyle(Paint.Style.FILL);
                p.setColor(0xFFFFFFFF);
                p.setTextAlign(Paint.Align.CENTER);
                p.setTextSize(Math.max(10f, d * 0.32f));
                c.drawText(LABELS[i], cx, cy + d * 0.12f, p);
            }

            drawSelectionMarker(c, w, h);
        }

        void drawGrid(Canvas c, float w, float h) {
            float step = gridStep > 0f ? gridStep : 0.04f;
            p.setStyle(Paint.Style.STROKE);
            for (float x = 0f; x <= 1.0001f; x += step) {
                int ix = Math.round(x * 100f);
                boolean major = ix % 20 == 0;
                p.setColor(major ? 0x33FFFFFF : 0x18FFFFFF);
                p.setStrokeWidth(major ? Math.max(1f, dp(1) * 0.6f) : 1f);
                float px = x * w;
                c.drawLine(px, 0, px, h, p);
            }
            for (float y = 0f; y <= 1.0001f; y += step) {
                int iy = Math.round(y * 100f);
                boolean major = iy % 20 == 0;
                p.setColor(major ? 0x33FFFFFF : 0x18FFFFFF);
                p.setStrokeWidth(major ? Math.max(1f, dp(1) * 0.6f) : 1f);
                float py = y * h;
                c.drawLine(0, py, w, py, p);
            }
        }

        void drawSelectionMarker(Canvas c, float w, float h) {
            float cx = -1f, cy = -1f;
            if (selected == -2) { cx = sx * w; cy = sy * h; }
            else if (selected >= 0 && !hidden[selected]) { cx = bx[selected] * w; cy = by[selected] * h; }
            else return;
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(dp(1));
            p.setColor(0xCCF2C14E);
            float arm = dp(10);
            c.drawLine(cx - arm, cy, cx + arm, cy, p);
            c.drawLine(cx, cy - arm, cx, cy + arm, p);
            p.setStyle(Paint.Style.FILL);
            p.setColor(0xFFF2C14E);
            c.drawCircle(cx, cy, dp(2), p);
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            float x = e.getX(), y = e.getY(), w = getWidth(), h = getHeight();
            if (w < 2 || h < 2) return true;
            int action = e.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                selected = pick(x / w, y / h, w, h);
                refresh();
                return true;
            }
            if (action == MotionEvent.ACTION_MOVE && selected != -1) {
                float nx = snapCoord(clamp(x / w, 0.01f, 0.99f));
                float ny = snapCoord(clamp(y / h, 0.01f, 0.99f));
                if (selected == -2) { sx = nx; sy = ny; }
                else { bx[selected] = nx; by[selected] = ny; }
                refresh();
                return true;
            }
            return true;
        }

        int pick(float nx, float ny, float w, float h) {
            int best = -1;
            float bd = 1e9f;
            for (int i = 0; i < LABELS.length; ++i) {
                if (hidden[i]) continue;
                float d = BASE[i] * bs[i] * h;
                float rx = Math.abs(nx - bx[i]) * w;
                float ry = Math.abs(ny - by[i]) * h;
                if (rx <= d * 0.6f + dp(10) && ry <= d * 0.6f + dp(10)) {
                    float dist = (float) Math.hypot(nx - bx[i], ny - by[i]);
                    if (dist < bd) { bd = dist; best = i; }
                }
            }
            if (best >= 0) return best;
            float dz = (float) Math.hypot(nx - sx, ny - sy) * h;
            return dz < Math.max(sr * h * 0.9f, dp(28)) ? -2 : -1;
        }
    }
}
