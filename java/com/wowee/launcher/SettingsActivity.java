package com.wowee.launcher;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.TextView;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import org.json.JSONObject;

/**
 * The launcher's settings, one screen per subject (extra "mode"):
 *   wowee      the full version's graphics (config/settings.cfg, read and rewritten by the game)
 *   psp        the light version: server, graphics, on-screen controls (psp/wowee.cfg + prefs)
 *   pad_psp    gamepad buttons of the light version (prefs -> WOWEE_PADMAP)
 *   pad_wowee  gamepad bindings of the full version (config/bindings.cfg, [Controller])
 *   pad_wc3    gamepad buttons of Warcraft III (its own prefs "touch_controls", "pad_map")
 *   addons     the full version's addons (Interface/AddOns + config/addons.cfg)
 *   bots       mod-playerbots on the offline server (hub prefs -> playerbots.conf)
 * The games read their files when they start: nothing here is written while one runs.
 */
public class SettingsActivity extends Activity {

    private static final int GOLD = 0xFFE0BC66, PAPER = 0xFFEDE6D6, DIM = 0xFF9A958A, BG = 0xFF101216;
    private static final int PICK_ADDON_ZIP = 41;

    private LinearLayout body;
    private String mode;
    private final List<Runnable> savers = new ArrayList<>();

    // ------------------------------------------------------------------ helpers

    private int dp(int v) { return (int) (v * getResources().getDisplayMetrics().density + 0.5f); }

    private GradientDrawable shape(int fill, int radius, int stroke) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(radius * getResources().getDisplayMetrics().density);
        if (stroke != 0) d.setStroke(dp(1), stroke);
        return d;
    }

    private TextView label(String text, int sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.SERIF, Typeface.BOLD);
        return t;
    }

    private Button button(String text, boolean primary) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(16);
        b.setTextColor(primary ? 0xFF1A1408 : PAPER);
        b.setBackground(shape(primary ? GOLD : 0xFF2A2F38, 12, primary ? 0 : 0xFF4A4F58));
        b.setPadding(dp(16), dp(10), dp(16), dp(10));
        return b;
    }

    private LinearLayout section(String title) {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setPadding(dp(18), dp(14), dp(18), dp(14));
        c.setBackground(shape(0xFF1A1D23, 16, 0xFF3A3326));
        c.addView(label(title, 20, GOLD, true));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(14);
        body.addView(c, lp);
        return c;
    }

    private void note(LinearLayout parent, String text) {
        TextView t = label(text, 13, DIM, false);
        t.setPadding(0, dp(4), 0, dp(4));
        parent.addView(t);
    }

    /** A slider row: min..max in steps, shown with a unit. */
    private SeekBar slider(LinearLayout parent, String title, int min, int max, int step, int value, String unit) {
        TextView t = label("", 15, PAPER, false);
        t.setPadding(0, dp(8), 0, 0);
        parent.addView(t);
        SeekBar s = new SeekBar(this);
        s.setMax((max - min) / step);
        s.setProgress(Math.max(0, Math.min(s.getMax(), (value - min) / step)));
        Runnable show = () -> t.setText(title + ": " + (min + s.getProgress() * step) + unit);
        show.run();
        s.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar b, int p, boolean u) { show.run(); }
            @Override public void onStartTrackingTouch(SeekBar b) { }
            @Override public void onStopTrackingTouch(SeekBar b) { }
        });
        s.setTag(new int[] {min, step});
        parent.addView(s);
        return s;
    }

    private static int sliderValue(SeekBar s) {
        int[] ms = (int[]) s.getTag();
        return ms[0] + s.getProgress() * ms[1];
    }

    private CheckBox check(LinearLayout parent, String title, boolean value) {
        CheckBox c = new CheckBox(this);
        c.setText(title);
        c.setTextColor(PAPER);
        c.setTextSize(15);
        c.setChecked(value);
        c.setButtonTintList(android.content.res.ColorStateList.valueOf(GOLD));
        parent.addView(c);
        return c;
    }

    private Spinner choice(LinearLayout parent, String title, String[] labels, int selected) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(4), 0, dp(4));
        TextView t = label(title, 15, PAPER, false);
        row.addView(t, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Spinner s = new Spinner(this);
        ArrayAdapter<String> a = new ArrayAdapter<String>(this, android.R.layout.simple_spinner_item, labels) {
            @Override public View getView(int pos, View v, ViewGroup p) {
                TextView tv = (TextView) super.getView(pos, v, p);
                tv.setTextColor(GOLD);
                tv.setTextSize(15);
                return tv;
            }
        };
        a.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        s.setAdapter(a);
        s.setSelection(Math.max(0, Math.min(labels.length - 1, selected)));
        row.addView(s, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.2f));
        parent.addView(row);
        return s;
    }

    private EditText field(LinearLayout parent, String title, String value, boolean number) {
        parent.addView(label(title, 13, DIM, false));
        EditText e = new EditText(this);
        e.setSingleLine(true);
        e.setTextColor(PAPER);
        e.setText(value);
        if (number) e.setInputType(InputType.TYPE_CLASS_NUMBER);
        parent.addView(e);
        return e;
    }

    // ------------------------------------------------------------------ key=value files

    private static LinkedHashMap<String, String> readCfg(File f) {
        LinkedHashMap<String, String> m = new LinkedHashMap<>();
        try (BufferedReader r = new BufferedReader(new FileReader(f))) {
            String line;
            while ((line = r.readLine()) != null) {
                int eq = line.indexOf('=');
                if (eq > 0 && !line.startsWith("#")) m.put(line.substring(0, eq).trim(), line.substring(eq + 1).trim());
            }
        } catch (Exception ignored) { }
        return m;
    }

    /** Rewrites only the given keys, keeping every other line (and comment) of the file. */
    private static void writeCfg(File f, Map<String, String> changes) throws Exception {
        List<String> out = new ArrayList<>();
        java.util.Set<String> done = new java.util.HashSet<>();
        if (f.isFile()) {
            try (BufferedReader r = new BufferedReader(new FileReader(f))) {
                String line;
                while ((line = r.readLine()) != null) {
                    int eq = line.indexOf('=');
                    String k = eq > 0 && !line.startsWith("#") ? line.substring(0, eq).trim() : null;
                    if (k != null && changes.containsKey(k)) {
                        out.add(k + "=" + changes.get(k));
                        done.add(k);
                    } else {
                        out.add(line);
                    }
                }
            }
        }
        for (Map.Entry<String, String> e : changes.entrySet())
            if (!done.contains(e.getKey())) out.add(e.getKey() + "=" + e.getValue());
        f.getParentFile().mkdirs();
        try (FileWriter w = new FileWriter(f)) {
            for (String l : out) w.write(l + "\n");
        }
    }

    private static int intOf(Map<String, String> m, String k, int def) {
        try { return Integer.parseInt(m.get(k).trim()); } catch (Exception e) { return def; }
    }

    private boolean processRunning(String suffix) {
        android.app.ActivityManager am = (android.app.ActivityManager) getSystemService(ACTIVITY_SERVICE);
        if (am == null || am.getRunningAppProcesses() == null) return false;
        for (android.app.ActivityManager.RunningAppProcessInfo pi : am.getRunningAppProcesses())
            if (pi.processName.endsWith(suffix)) return true;
        return false;
    }

    private File wowRoot() {
        File r = getExternalFilesDir(null);
        return r != null ? r : getFilesDir();
    }

    // ------------------------------------------------------------------ screen

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().getDecorView().setBackgroundColor(BG);
        mode = getIntent().getStringExtra("mode");
        if (mode == null) mode = "wowee";

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(24), dp(16), dp(24), dp(24));
        body = root;

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        Button back = button("← Назад", false);
        back.setOnClickListener(v -> finish());
        top.addView(back);
        TextView title = label(titleFor(mode), 26, PAPER, true);
        title.setPadding(dp(16), 0, 0, 0);
        top.addView(title);
        root.addView(top);

        String busy = null;
        if ((mode.equals("wowee") || mode.equals("pad_wowee") || mode.equals("addons")) && processRunning(":wow"))
            busy = "Полная версия запущена: закройте её, иначе при выходе она перезапишет настройки.";
        if ((mode.equals("psp") || mode.equals("pad_psp")) && processRunning(":psp"))
            busy = "Лёгкая версия запущена: изменения вступят в силу после её перезапуска.";
        if (mode.equals("pad_wc3") && processRunning(":game"))
            busy = "Warcraft III запущен: изменения вступят в силу после его перезапуска.";
        if (busy != null) {
            TextView b = label(busy, 14, GOLD, false);
            b.setPadding(0, dp(10), 0, 0);
            root.addView(b);
        }

        switch (mode) {
            case "psp": buildPsp(); break;
            case "wc3": buildWc3(); break;
            case "pad_psp": buildPadPsp(); break;
            case "pad_wowee": buildPadWowee(); break;
            case "pad_wc3": buildPadWc3(); break;
            case "addons": buildAddons(); break;
            case "bots": buildBots(); break;
            default: buildWowee(); break;
        }

        if (!mode.equals("addons")) {
            Button save = button("Сохранить", true);
            save.setOnClickListener(v -> {
                try {
                    for (Runnable r : savers) r.run();
                    android.widget.Toast.makeText(this, "Сохранено", android.widget.Toast.LENGTH_SHORT).show();
                    finish();
                } catch (RuntimeException e) {
                    new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                        .setTitle("Не сохранено").setMessage(String.valueOf(e.getMessage()))
                        .setPositiveButton("OK", null).show();
                }
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = dp(18);
            root.addView(save, lp);
        }

        ScrollView scroll = new ScrollView(this);
        scroll.addView(root);
        setContentView(scroll);
    }

    private static String titleFor(String mode) {
        switch (mode) {
            case "psp": return "Лёгкая версия: настройки";
            case "wc3": return "Warcraft III: графика";
            case "pad_psp": return "Геймпад: лёгкая версия";
            case "pad_wowee": return "Геймпад: полная версия";
            case "pad_wc3": return "Геймпад: Warcraft III";
            case "addons": return "Аддоны";
            case "bots": return "Настройки ботов";
            default: return "Полная версия: графика";
        }
    }

    // ------------------------------------------------------------------ offline server bots

    private void buildBots() {
        final android.content.SharedPreferences p = getSharedPreferences("hub", MODE_PRIVATE);
        LinearLayout q = section("Случайные боты");
        note(q, "Боты живут своей жизнью: качаются, квестят, ходят в подземелья и рейды через LFG и гильдии, "
            + "собирают шмот. Изменения применятся при следующем запуске сервера.");
        final CheckBox on = check(q, "Боты включены", p.getBoolean("offline_bots", true));
        final SeekBar count = slider(q, "Количество ботов", 1, 50, 1, p.getInt("bots_count", 20), "");
        final CheckBox auto = check(q, "Автовход ботов при запуске сервера", p.getBoolean("bots_autologin", true));
        final CheckBox near = check(q, "Только рядом с игроком (иначе боты рассеяны по миру)", p.getBoolean("bots_near", false));
        final CheckBox sync = check(q, "Уровень ботов подстраивается под игрока", p.getBoolean("bots_sync_level", false));

        LinearLayout levels = section("Диапазон уровней");
        final EditText min = field(levels, "Минимальный уровень", Integer.toString(p.getInt("bots_min_level", 1)), true);
        final EditText max = field(levels, "Максимальный уровень", Integer.toString(p.getInt("bots_max_level", 80)), true);
        note(levels, "Если уровень подстраивается под игрока, диапазон ограничивает только случайных ботов.");

        Button solo = button("Пресет: живой мир с рейдами и шмотом", false);
        solo.setOnClickListener(v -> {
            on.setChecked(true);
            count.setProgress(19);  // 20 bots
            auto.setChecked(true);
            near.setChecked(false);
            sync.setChecked(false);
            min.setText("1");
            max.setText("80");
            android.widget.Toast.makeText(this, "Пресет выставлен — нажмите «Сохранить»", android.widget.Toast.LENGTH_SHORT).show();
        });
        levels.addView(solo);

        savers.add(() -> {
            int lo = 1, hi = 80;
            try { lo = Math.max(1, Math.min(80, Integer.parseInt(min.getText().toString().trim()))); } catch (Exception ignored) { }
            try { hi = Math.max(1, Math.min(80, Integer.parseInt(max.getText().toString().trim()))); } catch (Exception ignored) { }
            p.edit().putBoolean("offline_bots", on.isChecked())
                .putInt("bots_count", sliderValue(count))
                .putBoolean("bots_autologin", auto.isChecked())
                .putBoolean("bots_near", near.isChecked())
                .putBoolean("bots_sync_level", sync.isChecked())
                .putInt("bots_min_level", lo).putInt("bots_max_level", hi).apply();
            OfflineServer.get(this).writeBotConfig();
        });
    }

    // ------------------------------------------------------------------ the full version's graphics

    private void buildWowee() {
        final File cfg = new File(wowRoot(), "config/settings.cfg");
        final Map<String, String> v = readCfg(cfg);

        LinearLayout q = section("Качество картинки");
        int up = intOf(v, "upscaling_mode", 0), fq = intOf(v, "fsr_quality", 2);
        int render = up == 1 ? (fq == 0 ? 1 : fq == 1 ? 2 : 3) : 0;
        final Spinner res = choice(q, "Разрешение 3D-мира",
            new String[] {"Полное (тяжело)", "77% (качество)", "67% (баланс)", "59% (быстро)"}, render);
        note(q, "Интерфейс всегда остаётся чётким. Ниже — быстрее, но мягче картинка.");
        final SeekBar view = slider(q, "Дальность прорисовки", 400, 2400, 50, intOf(v, "view_distance", 700), " ярд");
        final SeekBar detail = slider(q, "Детализация объектов", 50, 150, 10, intOf(v, "environment_detail", 100), "%");
        final CheckBox shadows = check(q, "Тени (сильно нагружают видеокарту)", intOf(v, "shadows", 0) != 0);
        final SeekBar shadowDist = slider(q, "Дальность теней", 40, 200, 10, intOf(v, "shadow_distance", 80), " ярд");
        final CheckBox water = check(q, "Отражения в воде", intOf(v, "water_refraction", 0) != 0);
        final CheckBox normals = check(q, "Рельефные текстуры (normal mapping)", intOf(v, "normal_mapping", 0) != 0);

        LinearLayout d = section("Детали");
        final SeekBar particles = slider(d, "Частицы", 10, 100, 10, intOf(v, "particle_density", 50), "%");
        final SeekBar clutter = slider(d, "Трава и мелкие объекты", 0, 100, 5, intOf(v, "ground_clutter_density", 0), "%");
        final CheckBox weather = check(d, "Погода", intOf(v, "weather_detail", 1) != 0);
        final Spinner tex = choice(d, "Фильтрация текстур",
            new String[] {"Билинейная", "Трилинейная", "Анизотропная 4×", "Анизотропная 8×", "Анизотропная 16×"},
            intOf(v, "texture_filtering", 2));
        final CheckBox vsync = check(d, "Вертикальная синхронизация (плавнее, меньше нагрев)", intOf(v, "vsync", 1) != 0);

        Button reset = button("Вернуть мобильные настройки", false);
        reset.setOnClickListener(x -> {
            res.setSelection(3);
            setSlider(view, 700);
            setSlider(detail, 100);
            shadows.setChecked(false);
            water.setChecked(false);
            normals.setChecked(false);
            setSlider(particles, 50);
            setSlider(clutter, 0);
            weather.setChecked(true);
            tex.setSelection(2);
            vsync.setChecked(true);
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(12);
        d.addView(reset, lp);

        savers.add(() -> {
            Map<String, String> c = new LinkedHashMap<>();
            int r = res.getSelectedItemPosition();
            c.put("upscaling_mode", r == 0 ? "0" : "1");
            c.put("fsr", r == 0 ? "0" : "1");
            c.put("fsr_quality", String.valueOf(r == 0 ? 2 : r - 1));
            c.put("view_distance", String.valueOf(sliderValue(view)));
            c.put("environment_detail", String.valueOf(sliderValue(detail)));
            c.put("shadows", shadows.isChecked() ? "1" : "0");
            c.put("shadow_distance", String.valueOf(sliderValue(shadowDist)));
            c.put("water_refraction", water.isChecked() ? "1" : "0");
            c.put("normal_mapping", normals.isChecked() ? "1" : "0");
            c.put("particle_density", String.valueOf(sliderValue(particles)));
            c.put("ground_clutter_density", String.valueOf(sliderValue(clutter)));
            c.put("grass_enabled", sliderValue(clutter) > 0 ? "1" : "0");
            c.put("weather_detail", weather.isChecked() ? "1" : "0");
            c.put("texture_filtering", String.valueOf(tex.getSelectedItemPosition()));
            c.put("vsync", vsync.isChecked() ? "1" : "0");
            try {
                writeCfg(cfg, c);
                // the launcher's one-time phone profile must not overwrite this later
                new File(wowRoot(), "config/.mobile_profile_v1").createNewFile();
                new File(wowRoot(), "config/.mobile_profile_v2").createNewFile();
            } catch (Exception e) {
                throw new RuntimeException(e.toString());
            }
        });
    }

    private static void setSlider(SeekBar s, int value) {
        int[] ms = (int[]) s.getTag();
        s.setProgress(Math.max(0, Math.min(s.getMax(), (value - ms[0]) / ms[1])));
    }

    // ------------------------------------------------------------------ Warcraft III graphics

    /** Render scale above 100% supersamples the 3D view; the UI stays native. */
    private void buildWc3() {
        final android.content.SharedPreferences p = getSharedPreferences("hub", MODE_PRIVATE);
        final int[] values = {100, 125, 150, 75, 67};
        String[] labels = {"100% (обычное)", "125% (чётче)", "150% (макс. чёткость)",
                           "75% (быстрее)", "67% (самое быстрое)"};
        int current = p.getInt("wc3_render_scale", 100), selected = 0;
        for (int i = 0; i < values.length; i++) if (values[i] == current) selected = i;

        LinearLayout g = section("Картинка");
        final Spinner res = choice(g, "Разрешение 3D-мира", labels, selected);
        note(g, "Выше 100% — суперсэмплинг: при отдалении юниты и текст на земле остаются чёткими, "
            + "но GPU нагружается сильнее. Интерфейс и касания всегда нативные.");
        final SeekBar zoom = slider(g, "Максимальный зум", 3000, 7000, 250,
            p.getInt("wc3_zoom_max", 5000), " ед.");
        note(g, "Насколько далеко можно отдалить камеру. Карта может ограничить свой максимум "
            + "(W3I force maximum camera zoom).");

        savers.add(() -> p.edit()
            .putInt("wc3_render_scale", values[res.getSelectedItemPosition()])
            .putInt("wc3_zoom_max", sliderValue(zoom)).apply());
    }

    // ------------------------------------------------------------------ the light version

    private void buildPsp() {
        final File root = com.wowee.psp.PspActivity.root(this);
        final File cfg = new File(root, "wowee.cfg");
        final Map<String, String> v = readCfg(cfg);
        final SharedPreferences prefs = getSharedPreferences("launcher", MODE_PRIVATE);

        LinearLayout net = section("Сервер");
        final EditText server = field(net, "Адрес сервера (realmlist)", v.containsKey("server") ? v.get("server") : "", false);
        final EditText port = field(net, "Порт", v.containsKey("port") ? v.get("port") : "3724", true);
        note(net, "Сервер WoW 3.3.5a, на котором у вас есть аккаунт. Логин и пароль вводятся в игре.");

        LinearLayout g = section("Графика");
        String[] scales = {"3", "4", "5", "6"};
        int si = Arrays.asList(scales).indexOf(prefs.getString("psp_scale", "5"));
        final Spinner scale = choice(g, "Разрешение рендера",
            new String[] {"3× (быстрее)", "4× (как экран)", "5× (сглаживание)", "6× (макс. сглаживание)"}, si < 0 ? 1 : si);
        note(g, "5× и 6× сглаживают края, но FPS может упасть до 30.");
        /* Older installs shipped graphicspreset=5 (Adaptive), whose preset replaced
         * every manual distance on load (NPCs fell to 70 yd). Seed those configs with
         * the new phone defaults instead of the values the preset had ignored. */
        boolean legacyAdaptive = intOf(v, "graphicspreset", 4) == 5;
        int m2v = legacyAdaptive ? 800 : intOf(v, "m2view", 800);
        int doodadv = legacyAdaptive ? 1200 : intOf(v, "doodadradius", 1200);
        int npcv = legacyAdaptive ? 800 : intOf(v, "npcview", 800);
        int playerv = legacyAdaptive ? 800 : intOf(v, "playerview", 800);
        int sharpv = legacyAdaptive ? 800 : intOf(v, "sharpdist", 800);
        final SeekBar m2 = slider(g, "Дальность объектов и деревьев", 100, 800, 25, m2v, " ярд");
        final SeekBar doodads = slider(g, "Радиус подгрузки объектов", 100, 2000, 50, doodadv, " ярд");
        final SeekBar npc = slider(g, "Дальность NPC", 50, 800, 10, npcv, " ярд");
        final SeekBar players = slider(g, "Дальность игроков", 30, 800, 10, playerv, " ярд");
        final SeekBar sharp = slider(g, "Чёткая земля до", 30, 800, 10, sharpv, " ярд");
        final CheckBox classicFog = check(g, "Классический туман (дальность 177 ярдов, быстрее)", intOf(v, "classicfog", 0) != 0);
        final Spinner fps = choice(g, "Ограничение кадров", new String[] {"30 FPS", "60 FPS"}, intOf(v, "framecap", 60) >= 60 ? 1 : 0);
        final CheckBox weather = check(g, "Погода", intOf(v, "weather", 1) != 0);
        final CheckBox particles = check(g, "Частицы и эффекты заклинаний", intOf(v, "particles", 1) != 0);
        final CheckBox glow = check(g, "Свечение", intOf(v, "ffxglow", 1) != 0);
        final SeekBar bright = slider(g, "Яркость", 50, 150, 5, intOf(v, "brightness", 100), "%");
        final CheckBox questPoi = check(g, "Метки заданий на миникарте", intOf(v, "minimappoi", 1) != 0);

        LinearLayout t = section("Экранное управление");
        final Spinner layout = choice(t, "Раскладка", new String[] {"Мобильная (кнопки действий)", "Как геймпад (A/B/X/Y, крестовина)"},
            "pad".equals(prefs.getString("psp_touch_layout", "mobile")) ? 1 : 0);
        note(t, "Мобильная: интерфейс нажимается пальцем (тап — клик, удержание — правый клик, перетаскивание — перенос предмета); тап по существу — цель, второй тап — атака / разговор / обыск; щипок — зум.");
        final SeekBar size = slider(t, "Размер кнопок", 60, 160, 5, Math.round(prefs.getFloat("psp_touch_size", 1f) * 100), "%");
        final SeekBar alpha = slider(t, "Непрозрачность кнопок", 20, 150, 5, Math.round(prefs.getFloat("psp_touch_alpha", 1f) * 100), "%");

        savers.add(() -> {
            String host = server.getText().toString().trim();
            if (host.isEmpty()) throw new RuntimeException("Укажите адрес сервера.");
            Map<String, String> c = new LinkedHashMap<>();
            c.put("server", host);
            c.put("port", port.getText().toString().trim().isEmpty() ? "3724" : port.getText().toString().trim());
            c.put("m2view", String.valueOf(sliderValue(m2)));
            c.put("doodadradius", String.valueOf(sliderValue(doodads)));
            c.put("npcview", String.valueOf(sliderValue(npc)));
            c.put("playerview", String.valueOf(sliderValue(players)));
            c.put("sharpdist", String.valueOf(sliderValue(sharp)));
            /* Custom keeps the distances above; the Adaptive preset used to overwrite
             * npcview/m2view with its own small values, which hid NPCs past ~70 yd. */
            c.put("graphicspreset", "4");
            c.put("adaptive30", "0");
            c.put("npcmax", "64");
            c.put("cfgver", "1");
            c.put("classicfog", classicFog.isChecked() ? "1" : "0");
            c.put("framecap", fps.getSelectedItemPosition() == 1 ? "60" : "30");
            c.put("weather", weather.isChecked() ? "1" : "0");
            c.put("particles", particles.isChecked() ? "1" : "0");
            c.put("spellfx", particles.isChecked() ? "1" : "0");
            c.put("ffxglow", glow.isChecked() ? "1" : "0");
            c.put("brightness", String.valueOf(sliderValue(bright)));
            c.put("minimappoi", questPoi.isChecked() ? "1" : "0");
            try {
                if (!cfg.isFile()) copyAsset("psp-wowee.cfg", cfg);
                writeCfg(cfg, c);
            } catch (Exception e) {
                throw new RuntimeException(e.toString());
            }
            prefs.edit().putString("psp_touch_layout", layout.getSelectedItemPosition() == 1 ? "pad" : "mobile")
                .putString("psp_scale", scales[scale.getSelectedItemPosition()])
                .putFloat("psp_touch_size", sliderValue(size) / 100f)
                .putFloat("psp_touch_alpha", sliderValue(alpha) / 100f).apply();
        });
    }

    private void copyAsset(String name, File dst) throws Exception {
        dst.getParentFile().mkdirs();
        try (InputStream in = getAssets().open(name); OutputStream o = new FileOutputStream(dst)) {
            byte[] b = new byte[8192];
            int k;
            while ((k = in.read(b)) > 0) o.write(b, 0, k);
        }
    }

    // ------------------------------------------------------------------ gamepads

    private static final String[] PAD_KEYS = {"a", "b", "x", "y", "lb", "rb", "lt", "rt", "back", "start", "ls", "rs",
        "up", "down", "left", "right"};
    private static final String[] PAD_NAMES = {"A (нижняя)", "B (правая)", "X (левая)", "Y (верхняя)", "LB", "RB",
        "LT", "RT", "Back / Select", "Start", "Левый стик (нажатие)", "Правый стик (нажатие)",
        "Крестовина ↑", "Крестовина ↓", "Крестовина ←", "Крестовина →"};

    private void buildPadPsp() {
        final SharedPreferences prefs = getSharedPreferences("launcher", MODE_PRIVATE);
        final Map<String, String> map = new LinkedHashMap<>();
        for (String kv : prefs.getString("psp_padmap", com.wowee.psp.PspActivity.DEFAULT_PADMAP).split(",")) {
            int eq = kv.indexOf('=');
            if (eq > 0) map.put(kv.substring(0, eq), kv.substring(eq + 1));
        }
        final String[] actions = {"", "cross", "circle", "square", "triangle", "l", "r", "lr", "start", "select",
            "up", "down", "left", "right"};
        final String[] labels = {"— ничего —", "A (подтвердить)", "B (назад)", "Y", "X", "L", "R", "L+R (автобег)",
            "START (меню)", "SELECT (режим интерфейса)", "↑", "↓", "←", "→"};
        LinearLayout s = section("Кнопки");
        note(s, "Слева — кнопка вашего геймпада, справа — что она делает в игре (подписи как на экранных кнопках). "
            + "Левый стик ходит, правый крутит камеру.");
        final List<Spinner> rows = new ArrayList<>();
        for (int i = 0; i < PAD_KEYS.length; i++) {
            int idx = Arrays.asList(actions).indexOf(map.containsKey(PAD_KEYS[i]) ? map.get(PAD_KEYS[i]) : "");
            rows.add(choice(s, PAD_NAMES[i], labels, Math.max(idx, 0)));
        }
        Button reset = button("Сбросить по умолчанию", false);
        reset.setOnClickListener(x -> {
            prefs.edit().remove("psp_padmap").apply();
            recreate();
        });
        s.addView(reset);
        savers.add(() -> {
            StringBuilder b = new StringBuilder();
            for (int i = 0; i < PAD_KEYS.length; i++) {
                if (b.length() > 0) b.append(',');
                b.append(PAD_KEYS[i]).append('=').append(actions[rows.get(i).getSelectedItemPosition()]);
            }
            prefs.edit().putString("psp_padmap", b.toString()).apply();
        });
    }

    /** The full version: [Controller] of bindings.cfg - command, TAB, key, TAB, second key. */
    private static final String[][] WOWEE_COMMANDS = {
        {"JUMP", "Прыжок"}, {"TOGGLEGAMEMENU", "Меню / закрыть окно"}, {"TARGETNEARESTENEMY", "Ближайший враг"},
        {"TOGGLEAUTORUN", "Автобег"}, {"SITORSTAND", "Сесть / встать"},
        {"ACTIONBUTTON1", "Действие 1"}, {"ACTIONBUTTON2", "Действие 2"}, {"ACTIONBUTTON3", "Действие 3"},
        {"ACTIONBUTTON4", "Действие 4"}, {"ACTIONBUTTON5", "Действие 5"}, {"ACTIONBUTTON6", "Действие 6"},
        {"ACTIONBUTTON7", "Действие 7"}, {"ACTIONBUTTON8", "Действие 8"}, {"ACTIONBUTTON9", "Действие 9"},
        {"ACTIONBUTTON10", "Действие 10"}, {"ACTIONBUTTON11", "Действие 11"}, {"ACTIONBUTTON12", "Действие 12"},
        {"TOGGLEWORLDMAP", "Карта мира"}, {"OPENALLBAGS", "Сумки"}, {"TOGGLECHARACTER0", "Персонаж"},
        {"TOGGLESPELLBOOK", "Книга заклинаний"}, {"TOGGLEQUESTLOG", "Журнал заданий"}, {"OPENCHAT", "Чат"},
    };
    private static final String[] WOWEE_PADS = {"", "PAD1", "PAD2", "PAD3", "PAD4", "PADLSHOULDER", "PADRSHOULDER",
        "PADBACK", "PADFORWARD", "PADLSTICK", "PADRSTICK", "PADDUP", "PADDDOWN",
        "PADDLEFT", "PADDRIGHT", "PADPADDLE1", "PADPADDLE2", "PADPADDLE3", "PADPADDLE4"};
    private static final String[] WOWEE_PAD_LABELS = {"— нет —", "A", "B", "X", "Y", "LB", "RB",
        "Back", "Start", "Левый стик", "Правый стик", "↑", "↓", "←", "→", "Лопатка 1", "Лопатка 2", "Лопатка 3",
        "Лопатка 4"};

    private void buildPadWowee() {
        final File file = new File(wowRoot(), "config/bindings.cfg");
        final List<String> lines = new ArrayList<>();
        try (BufferedReader r = new BufferedReader(new FileReader(file))) {
            String l;
            while ((l = r.readLine()) != null) lines.add(l);
        } catch (Exception ignored) { }
        final Map<String, String> current = new LinkedHashMap<>();
        boolean inPad = false;
        for (String l : lines) {
            if (l.startsWith("[")) { inPad = l.trim().equals("[Controller]"); continue; }
            if (!inPad || l.trim().isEmpty()) continue;
            String[] parts = l.split("\t", -1);
            current.put(parts[0], parts.length > 1 ? parts[1] : "");
        }
        LinearLayout s = section("Действия");
        note(s, file.isFile() ? "Кнопка геймпада для каждого действия. Пустые значения игра заполнит по умолчанию."
            : "Файл привязок появится после первого запуска полной версии. Пока будут использованы значения по умолчанию.");
        final List<Spinner> rows = new ArrayList<>();
        for (String[] c : WOWEE_COMMANDS) {
            String key = current.containsKey(c[0]) ? current.get(c[0]) : "";
            int idx = Arrays.asList(WOWEE_PADS).indexOf(key);
            rows.add(choice(s, c[1], WOWEE_PAD_LABELS, Math.max(idx, 0)));
        }
        savers.add(() -> {
            Map<String, String> chosen = new LinkedHashMap<>();
            for (int i = 0; i < WOWEE_COMMANDS.length; i++)
                chosen.put(WOWEE_COMMANDS[i][0], WOWEE_PADS[rows.get(i).getSelectedItemPosition()]);
            List<String> out = new ArrayList<>();
            boolean seenPad = false, inSection = false;
            java.util.Set<String> written = new java.util.HashSet<>();
            for (String l : lines.isEmpty() ? Arrays.asList("# wowee-bindings-v2") : lines) {
                if (l.startsWith("[")) {
                    if (inSection) appendRest(out, chosen, written);
                    inSection = l.trim().equals("[Controller]");
                    seenPad |= inSection;
                    out.add(l);
                    continue;
                }
                if (inSection && !l.trim().isEmpty()) {
                    String[] parts = l.split("\t", -1);
                    if (chosen.containsKey(parts[0])) {
                        String second = parts.length > 2 ? parts[2] : "";
                        out.add(parts[0] + "\t" + chosen.get(parts[0]) + "\t" + second);
                        written.add(parts[0]);
                        continue;
                    }
                }
                out.add(l);
            }
            if (inSection) appendRest(out, chosen, written);
            if (!seenPad) {
                out.add("[Controller]");
                appendRest(out, chosen, written);
            }
            try {
                file.getParentFile().mkdirs();
                try (FileWriter w = new FileWriter(file)) { for (String l : out) w.write(l + "\n"); }
            } catch (Exception e) {
                throw new RuntimeException(e.toString());
            }
        });
    }

    private static void appendRest(List<String> out, Map<String, String> chosen, java.util.Set<String> written) {
        for (Map.Entry<String, String> e : chosen.entrySet()) {
            if (written.contains(e.getKey()) || e.getValue().isEmpty()) continue;
            out.add(e.getKey() + "\t" + e.getValue() + "\t");
            written.add(e.getKey());
        }
    }

    private static final int[] WC3_BUTTONS = {android.view.KeyEvent.KEYCODE_BUTTON_A, android.view.KeyEvent.KEYCODE_BUTTON_B,
        android.view.KeyEvent.KEYCODE_BUTTON_X, android.view.KeyEvent.KEYCODE_BUTTON_Y,
        android.view.KeyEvent.KEYCODE_BUTTON_START, android.view.KeyEvent.KEYCODE_BUTTON_SELECT,
        android.view.KeyEvent.KEYCODE_BUTTON_THUMBL, android.view.KeyEvent.KEYCODE_BUTTON_THUMBR,
        android.view.KeyEvent.KEYCODE_DPAD_UP, android.view.KeyEvent.KEYCODE_DPAD_DOWN,
        android.view.KeyEvent.KEYCODE_DPAD_LEFT, android.view.KeyEvent.KEYCODE_DPAD_RIGHT};
    private static final String[] WC3_BUTTON_NAMES = {"A", "B", "X", "Y", "Start", "Select / Back",
        "Левый стик (нажатие)", "Правый стик (нажатие)", "Крестовина ↑", "Крестовина ↓", "Крестовина ←", "Крестовина →"};

    private void buildPadWc3() {
        final SharedPreferences prefs = getSharedPreferences("touch_controls", MODE_PRIVATE);
        JSONObject map;
        try { map = new JSONObject(prefs.getString("pad_map", "{}")); } catch (Exception e) { map = new JSONObject(); }
        final List<String> actions = new ArrayList<>(Arrays.asList("none", "lmb", "rmb"));
        final List<String> labels = new ArrayList<>(Arrays.asList("— ничего —", "Левый клик (выбрать)", "Правый клик (приказ)"));
        for (int i = 0; i < org.openrealm.wc3.TouchControls.KEY_NAMES.size(); i++) {
            actions.add(String.valueOf(org.openrealm.wc3.TouchControls.KEY_CODES.get(i)));
            labels.add("Клавиша " + org.openrealm.wc3.TouchControls.KEY_NAMES.get(i));
        }
        LinearLayout s = section("Кнопки");
        note(s, "Левый стик — курсор, правый — камера. LB/RB с кнопками — отряды, LT — медленный курсор, RT — Shift.");
        final List<Spinner> rows = new ArrayList<>();
        String[] labelArr = labels.toArray(new String[0]);
        for (int i = 0; i < WC3_BUTTONS.length; i++) {
            int code = WC3_BUTTONS[i];
            String a = map.optString(String.valueOf(code), null);
            if (a == null) {
                if (code == android.view.KeyEvent.KEYCODE_BUTTON_A) a = "lmb";
                else if (code == android.view.KeyEvent.KEYCODE_BUTTON_B) a = "rmb";
                else {
                    int k = org.openrealm.wc3.TouchControls.defaultButtonKey(code);
                    a = k == 0 ? "none" : String.valueOf(k);
                }
            }
            rows.add(choice(s, WC3_BUTTON_NAMES[i], labelArr, Math.max(0, actions.indexOf(a))));
        }
        Button reset = button("Сбросить по умолчанию", false);
        reset.setOnClickListener(x -> { prefs.edit().remove("pad_map").commit(); recreate(); });
        s.addView(reset);
        savers.add(() -> {
            try {
                JSONObject o = new JSONObject();
                for (int i = 0; i < WC3_BUTTONS.length; i++)
                    o.put(String.valueOf(WC3_BUTTONS[i]), actions.get(rows.get(i).getSelectedItemPosition()));
                prefs.edit().putString("pad_map", o.toString()).commit();
            } catch (Exception e) {
                throw new RuntimeException(e.toString());
            }
        });
    }

    // ------------------------------------------------------------------ addons (the full version)

    private File addonsDir() {
        return new File(wowRoot(), "Data/expansions/wotlk/interface/AddOns");
    }

    private void buildAddons() {
        final File dir = addonsDir();
        final File state = new File(wowRoot(), "config/addons.cfg");
        final Map<String, String> enabled = readCfg(state);

        LinearLayout imp = section("Установить");
        note(imp, "Аддон для WoW 3.3.5a в архиве .zip (как его раздают на сайтах аддонов). "
            + "Работает в полной версии; лёгкая версия аддоны не поддерживает.");
        Button add = button("Выбрать .zip с аддоном", true);
        add.setOnClickListener(v -> {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("*/*");
            i.putExtra(Intent.EXTRA_MIME_TYPES, new String[] {"application/zip", "application/x-zip-compressed",
                "application/octet-stream"});
            startActivityForResult(i, PICK_ADDON_ZIP);
        });
        imp.addView(add);

        LinearLayout list = section("Установленные");
        File[] all = dir.listFiles();
        List<File> user = new ArrayList<>(), blizzard = new ArrayList<>();
        if (all != null) {
            Arrays.sort(all, (a, b) -> a.getName().compareToIgnoreCase(b.getName()));
            for (File f : all) {
                if (!f.isDirectory()) continue;
                (f.getName().toLowerCase().startsWith("blizzard_") ? blizzard : user).add(f);
            }
        }
        if (user.isEmpty()) note(list, all == null ? "Нет данных полной версии. Сначала подготовьте её данные." : "Своих аддонов пока нет.");
        for (File f : user) addonRow(list, f, enabled, state, true);
        if (!blizzard.isEmpty()) {
            LinearLayout bz = section("Встроенные модули интерфейса");
            note(bz, "Части стандартного интерфейса. Отключайте, только если знаете, что делаете.");
            for (File f : blizzard) addonRow(bz, f, enabled, state, false);
        }
    }

    private String tocTitle(File addon) {
        File[] tocs = addon.listFiles((d, n) -> n.toLowerCase().endsWith(".toc"));
        if (tocs == null || tocs.length == 0) return null;
        try (BufferedReader r = new BufferedReader(new FileReader(tocs[0]))) {
            String l;
            while ((l = r.readLine()) != null) {
                if (l.startsWith("## Title:")) return l.substring(9).replaceAll("\\|c[0-9a-fA-F]{8}|\\|r", "").trim();
            }
        } catch (Exception ignored) { }
        return null;
    }

    private void addonRow(LinearLayout parent, File addon, Map<String, String> enabled, File state, boolean removable) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        String name = addon.getName();
        String title = tocTitle(addon);
        CheckBox c = new CheckBox(this);
        c.setText(title != null && !title.isEmpty() ? title + "  (" + name + ")" : name);
        c.setTextColor(title == null ? DIM : PAPER);
        c.setTextSize(15);
        c.setButtonTintList(android.content.res.ColorStateList.valueOf(GOLD));
        c.setChecked(!"0".equals(enabled.get(name)));
        c.setOnCheckedChangeListener((b, on) -> {
            Map<String, String> ch = new LinkedHashMap<>();
            ch.put(name, on ? "1" : "0");
            try { writeCfg(state, ch); } catch (Exception ignored) { }
        });
        row.addView(c, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        if (removable) {
            Button del = button("Удалить", false);
            del.setOnClickListener(v -> new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setMessage("Удалить аддон " + name + "?")
                .setPositiveButton("Удалить", (d, w) -> { OfflineServer.deleteTree(addon); recreate(); })
                .setNegativeButton("Отмена", null).show());
            row.addView(del);
        }
        parent.addView(row);
    }


    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != PICK_ADDON_ZIP || resultCode != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        new Thread(() -> {
            String msg;
            try {
                msg = installZip(uri);
            } catch (Exception e) {
                msg = "Не удалось установить: " + e.getMessage();
            }
            final String m = msg;
            runOnUiThread(() -> new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setMessage(m).setPositiveButton("OK", (d, w) -> recreate()).show());
        }).start();
    }

    /** Unpacks the archive's addon folders (those holding a .toc) into Interface/AddOns. */
    private String installZip(Uri uri) throws Exception {
        File dir = addonsDir();
        dir.mkdirs();
        File tmp = new File(getCacheDir(), "addon-import");
        OfflineServer.deleteTree(tmp);
        tmp.mkdirs();
        byte[] buf = new byte[1 << 16];
        try (ZipInputStream z = new ZipInputStream(getContentResolver().openInputStream(uri))) {
            ZipEntry e;
            while ((e = z.getNextEntry()) != null) {
                File f = new File(tmp, e.getName());
                if (!f.getCanonicalPath().startsWith(tmp.getCanonicalPath() + File.separator)) continue;
                if (e.isDirectory()) { f.mkdirs(); continue; }
                f.getParentFile().mkdirs();
                try (OutputStream o = new FileOutputStream(f)) {
                    int k;
                    while ((k = z.read(buf)) > 0) o.write(buf, 0, k);
                }
            }
        }
        List<File> found = new ArrayList<>();
        findAddonDirs(tmp, found);
        if (found.isEmpty()) {
            OfflineServer.deleteTree(tmp);
            return "В архиве нет аддона (папки с файлом .toc).";
        }
        StringBuilder names = new StringBuilder();
        for (File a : found) {
            File dst = new File(dir, a.getName());
            OfflineServer.deleteTree(dst);
            if (!a.renameTo(dst)) copyTree(a, dst);
            names.append("\n• ").append(a.getName());
        }
        OfflineServer.deleteTree(tmp);
        return "Установлено:" + names + "\n\nАддоны загрузятся при следующем запуске полной версии.";
    }

    private static void findAddonDirs(File d, List<File> out) {
        File[] kids = d.listFiles();
        if (kids == null) return;
        for (File k : kids) {
            if (k.isFile() && k.getName().toLowerCase().endsWith(".toc")
                    && k.getName().substring(0, k.getName().length() - 4).equalsIgnoreCase(d.getName())) {
                out.add(d);
                return;
            }
        }
        for (File k : kids) if (k.isDirectory()) findAddonDirs(k, out);
    }

    private static void copyTree(File src, File dst) throws Exception {
        if (src.isDirectory()) {
            dst.mkdirs();
            File[] kids = src.listFiles();
            if (kids != null) for (File k : kids) copyTree(k, new File(dst, k.getName()));
            return;
        }
        try (InputStream in = new java.io.FileInputStream(src); OutputStream o = new FileOutputStream(dst)) {
            byte[] b = new byte[1 << 16];
            int k;
            while ((k = in.read(b)) > 0) o.write(b, 0, k);
        }
    }
}
