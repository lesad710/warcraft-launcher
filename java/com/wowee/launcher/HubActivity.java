package com.wowee.launcher;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.DocumentsContract;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * One launcher for both games.
 *
 * World of Warcraft (WoWee, Vulkan): the game data is unpacked on the phone from
 * the player's own client (the MPQ archives in /sdcard/wow/Data) by WoWee's
 * asset extractor, shipped in the APK as libwowee_extract.so and run as a child
 * process. Warcraft III (OpenRealm) keeps its own launcher screen.
 *
 * Each game runs in its own process (":wow", ":game"): one uses SDL3 and the
 * other SDL2, and neither shares native state with the launcher.
 */
public class HubActivity extends Activity {

    private static final int GOLD = 0xFFE0BC66, PAPER = 0xFFEDE6D6, DIM = 0xFF9A958A, BG = 0xFF101216;
    private static final int TAB_FULL = 0, TAB_LIGHT = 1, TAB_WC3 = 2, TAB_D1 = 3, TAB_D2 = 4, TAB_SC2 = 5, NTABS = 6;
    private static final Pattern PROGRESS = Pattern.compile("Extracted (\\d+) / (\\d+) files");
    private static final Pattern EXTRACT_SUMMARY =
        Pattern.compile("Extracted (\\d+) / (\\d+) files \\((\\d+) ok, (\\d+) skipped, (\\d+) failed");

    private final Handler ui = new Handler(Looper.getMainLooper());
    private android.content.SharedPreferences prefs;

    /** One game's page: its play button and status, and (WoW) its own preparation block. */
    private final class Page {
        ScrollView scroll;
        TextView status, prepStatus, prepLog;
        EditText path;
        ProgressBar progress;
        Button play, play2, prepButton;
        TextView tab;
        CheckBox offMode;          // the offline server (WoW pages)
        CheckBox offLan;           // LAN mode: other phones on the same Wi-Fi can join
        CheckBox offBots;          // mod-playerbots: a few random bots around the player
        EditText offIp;
        TextView offStatus;
        ProgressBar offProgress;   // one-time server preparation (vmaps used to look frozen)
        Button offPrep, offStop;
        String pathKey;            // a game with its own folder (Diablo, Diablo II); null: the shared WoW client folder
    }
    private final Page[] pages = new Page[NTABS];
    private int currentTab;
    /** The page whose preparation is running (one at a time: both read the same client). */
    private volatile Page active;
    private volatile boolean stopRequested;
    private volatile Thread prepThread;
    private static final int REQ_PICK_FOLDER = 0x5701;
    private Page pickPage;
    private String pickKey;

    private boolean pspDataReady() {
        File root = com.wowee.psp.PspActivity.root(this);
        File data = new File(root, "data");
        // ui.pak alone is not a playable install: without creatures.pak there is no NPC
        // renderer at all, and without characters/items the player is invisible. The old
        // "ui.pak and no work/" fallback let an interrupted Kiln run look ready.
        for (String pak : new String[] {"ui.pak", "creatures.pak", "characters.pak", "items.pak"})
            if (!new File(data, pak).isFile()) return false;
        /* A phone bake from an older Kiln (or one killed by low RAM/storage) leaves
         * creatures.pak without the sorted "~fence" TOC. The engine can open it, but
         * NPC model/skin records pair wrongly and the world shows no NPC models;
         * only environments and players remain. Make the player bake it again. */
        if (!Boolean.TRUE.equals(pakHasFence(new File(data, "creatures.pak")))) return false;
        return new File(data, ".prepared").isFile() || !new File(root, "work").exists();
    }

    /** true/false for a WPAK's sorted fence; null when the file is not a WPAK. */
    private static Boolean pakHasFence(File f) {
        try (java.io.RandomAccessFile r = new java.io.RandomAccessFile(f, "r")) {
            if (r.length() < 16) return Boolean.FALSE;
            byte[] h = new byte[16];
            r.readFully(h);
            if (h[0] != 'W' || h[1] != 'P' || h[2] != 'A' || h[3] != 'K') return null;
            long records = (h[8] & 255L) | (h[9] & 255L) << 8 | (h[10] & 255L) << 16 | (h[11] & 255L) << 24;
            long at = 16 + 64 * (records - 1);
            if (records < 1 || records > 20000000L || at + 48 > r.length()) return Boolean.FALSE;
            r.seek(at);
            byte[] n = new byte[48];
            r.readFully(n);
            int end = 0;
            while (end < n.length && n[end] != 0) end++;
            return "~fence".equals(new String(n, 0, end, java.nio.charset.StandardCharsets.US_ASCII));
        } catch (Exception e) {
            return Boolean.FALSE;
        }
    }
    private volatile Process extractor;

    // ------------------------------------------------------------------ paths

    private File wowRoot() {
        File root = getExternalFilesDir(null);
        return root != null ? root : getFilesDir();
    }

    private File wowData() { return new File(wowRoot(), "Data"); }

    private boolean wowDataReady() {
        File exp = new File(wowData(), "expansions");
        File[] list = exp.listFiles();
        if (list == null) return false;
        for (File e : list) {
            if (new File(e, "manifest.json").isFile() && new File(e, ".extract_complete").isFile()) return true;
        }
        return false;
    }

    private String defaultMpqDir() {
        File sd = Environment.getExternalStorageDirectory();
        for (String p : new String[] {"wow/Data", "World of Warcraft/Data", "WoW/Data", "Wow/Data"}) {
            File f = new File(sd, p);
            if (new File(f, "common.MPQ").isFile() || new File(f, "common-2.MPQ").isFile()
                || new File(f, "patch.MPQ").isFile()) return f.getAbsolutePath();
        }
        return new File(sd, "wow/Data").getAbsolutePath();
    }

    private boolean hasAllFilesAccess() {
        return Build.VERSION.SDK_INT < 30 || Environment.isExternalStorageManager();
    }

    // ------------------------------------------------------------------ UI helpers

    private GradientDrawable shape(int fill, int radius, int stroke) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(radius * getResources().getDisplayMetrics().density);
        if (stroke != 0) d.setStroke((int) (2 * getResources().getDisplayMetrics().density), stroke);
        return d;
    }

    private int dp(int v) { return (int) (v * getResources().getDisplayMetrics().density + 0.5f); }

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
        b.setTextSize(17);
        b.setTextColor(primary ? 0xFF1A1408 : PAPER);
        b.setBackground(shape(primary ? GOLD : 0xFF2A2F38, 12, primary ? 0 : 0xFF4A4F58));
        b.setPadding(dp(18), dp(12), dp(18), dp(12));
        return b;
    }

    private LinearLayout card(String title, String subtitle) {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setPadding(dp(20), dp(18), dp(20), dp(18));
        c.setBackground(shape(0xFF1A1D23, 18, 0xFF3A3326));
        c.addView(label(title, 20, GOLD, true));
        if (subtitle != null) {
            TextView s = label(subtitle, 13, DIM, false);
            s.setPadding(0, dp(2), 0, dp(8));
            c.addView(s);
        }
        return c;
    }

    private LinearLayout.LayoutParams spaced(int top) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(top);
        return lp;
    }

    /** A page: title, subtitle and the play card on the left, the other cards on the right
     *  (stacked below in portrait); scrolls on its own. holder[0] = left, holder[1] = right. */
    private Page page(String title, String subtitle, LinearLayout[] holder) {
        Page p = new Page();
        boolean wide = getResources().getDisplayMetrics().widthPixels > getResources().getDisplayMetrics().heightPixels;
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(wide ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
        row.setPadding(dp(20), dp(16), dp(20), dp(20));
        LinearLayout left = new LinearLayout(this), right = new LinearLayout(this);
        left.setOrientation(LinearLayout.VERTICAL);
        right.setOrientation(LinearLayout.VERTICAL);
        left.addView(label(title, 28, PAPER, true));
        TextView sub = label(subtitle, 14, DIM, false);
        sub.setPadding(0, dp(2), 0, 0);
        left.addView(sub);
        if (wide) {
            row.addView(left, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            LinearLayout.LayoutParams rp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            rp.leftMargin = dp(18);
            row.addView(right, rp);
        } else {
            row.addView(left);
            row.addView(right);
        }
        p.scroll = new ScrollView(this);
        p.scroll.addView(row);
        holder[0] = left;
        holder[1] = right;
        holder[2] = wide ? null : right;  // marker: portrait
        return p;
    }

    /** "Play" card: readiness line and the play button(s). */
    private LinearLayout playCard(Page p, String playText, Runnable onPlay) {
        LinearLayout c = card("Игра", null);
        p.status = label("", 15, PAPER, false);
        c.addView(p.status);
        p.play = button(playText, true);
        p.play.setOnClickListener(v -> onPlay.run());
        c.addView(p.play, spaced(10));
        return c;
    }

    /** Preparation card of a WoW page: the client folder (shared by both pages) and its own button. */
    private LinearLayout prepCard(Page p, String what, boolean light) {
        LinearLayout c = card("Данные игры", what);
        c.addView(label("Папка клиента 3.3.5a (где Wow.exe и Data) или сама папка Data:", 13, DIM, false));
        p.path = new EditText(this);
        p.path.setSingleLine(true);
        p.path.setTextColor(PAPER);
        p.path.setTextSize(14);
        p.path.setText(prefs.getString("client_path", defaultMpqDir()));
        p.path.setOnFocusChangeListener((v, focused) -> {
            if (!focused) prefs.edit().putString("client_path", p.path.getText().toString().trim()).apply();
        });
        c.addView(p.path);
        Button browse = button("Обзор…", false);
        browse.setOnClickListener(v -> pickFolder(p, "client_path"));
        c.addView(browse, spaced(6));
        Button find = button("Найти автоматически", false);
        find.setTextSize(14);
        find.setOnClickListener(v -> findClient());
        c.addView(find, spaced(6));
        p.progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        p.progress.setMax(1000);
        p.progress.setVisibility(View.GONE);
        c.addView(p.progress, spaced(6));
        p.prepStatus = label("", 15, PAPER, false);
        c.addView(p.prepStatus);
        p.prepLog = label("", 12, DIM, false);
        p.prepLog.setTypeface(Typeface.MONOSPACE);
        c.addView(p.prepLog);
        p.prepButton = button("Подготовить", false);
        p.prepButton.setOnClickListener(v -> onPrepare(p, light));
        c.addView(p.prepButton, spaced(10));
        return c;
    }

    /** Settings card: buttons opening SettingsActivity (or anything else) in a column. */
    private LinearLayout toolsCard(String[] titles, Runnable[] actions) {
        LinearLayout c = card("Настройки", null);
        for (int i = 0; i < titles.length; i++) {
            Button b = button(titles[i], false);
            b.setTextSize(15);
            final Runnable a = actions[i];
            b.setOnClickListener(v -> a.run());
            c.addView(b, spaced(i == 0 ? 4 : 8));
        }
        return c;
    }

    private Runnable settings(String mode) {
        return () -> startActivity(new Intent(this, SettingsActivity.class).putExtra("mode", mode));
    }

    private Runnable wc3(boolean play, boolean tft) {
        return () -> {
            Intent i = new Intent().setClassName(this, "org.openrealm.wc3.LauncherActivity");
            if (play) i.putExtra("play", true).putExtra("tft", tft).putExtra("fromHub", true);
            startActivity(i);
        };
    }

    /* Campaign chapters were all left open for testing. Players asked for the original
     * "unlock in order" behaviour with a launcher switch, so expose the cvar instead of
     * forcing either mode in the game's default config. */
    private void campaignDialog() {
        CheckBox ordered = new CheckBox(this);
        ordered.setText("Открывать главы по порядку (как в оригинале)");
        ordered.setButtonTintList(android.content.res.ColorStateList.valueOf(GOLD));
        ordered.setChecked(prefs.getBoolean("wc3_campaign_ordered", false));
        new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Кампания Warcraft III")
            .setView(ordered)
            .setPositiveButton("Сохранить", (d, w) ->
                prefs.edit().putBoolean("wc3_campaign_ordered", ordered.isChecked()).apply())
            .setNegativeButton("Отмена", null)
            .show();
    }

    // ------------------------------------------------------------------ finding the client

    /** Looks through the phone's storage (and SD cards) for a WoW client's MPQs. */
    private void findClient() {
        if (!hasAllFilesAccess()) { requestAllFilesAccess(); return; }
        final AlertDialog wait = new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Поиск клиента").setMessage("Ищу файлы MPQ в памяти телефона…").setCancelable(false).show();
        new Thread(() -> {
            List<File> roots = new ArrayList<>();
            roots.add(Environment.getExternalStorageDirectory());
            File[] dirs = getExternalFilesDirs(null);  // .../Android/data/<pkg>/files on each volume
            if (dirs != null) for (File d : dirs) {
                if (d == null) continue;
                String path = d.getAbsolutePath();
                int cut = path.indexOf("/Android/data/");
                if (cut > 0) {
                    File vol = new File(path.substring(0, cut));
                    if (!roots.contains(vol)) roots.add(vol);
                }
            }
            List<File> found = new ArrayList<>();
            for (File r : roots) scanForMpq(r, 0, found);
            ui.post(() -> {
                wait.dismiss();
                if (found.isEmpty()) {
                    alert("Клиент не найден", "Файлы MPQ (common.MPQ) не нашлись. Скопируйте клиент WoW 3.3.5a "
                        + "в память телефона, например в папку wow (с Wow.exe и Data), и нажмите поиск снова.");
                    return;
                }
                if (found.size() == 1) { useClientPath(found.get(0)); return; }
                String[] names = new String[found.size()];
                for (int i = 0; i < names.length; i++) names[i] = found.get(i).getAbsolutePath();
                new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                    .setTitle("Найдено несколько клиентов")
                    .setItems(names, (d, which) -> useClientPath(found.get(which))).show();
            });
        }, "find-client").start();
    }

    /** Folders holding common.MPQ (a 3.3.5a Data folder), up to 5 levels deep, Android/ skipped. */
    private static void scanForMpq(File dir, int depth, List<File> found) {
        if (depth > 5 || found.size() >= 8) return;
        File[] kids = dir.listFiles();
        if (kids == null) return;
        boolean mpq = false;
        for (File k : kids) {
            String n = k.getName();
            if (k.isFile() && (n.equalsIgnoreCase("common.MPQ") || n.equalsIgnoreCase("common-2.MPQ"))) mpq = true;
        }
        if (mpq) { found.add(dir); return; }
        for (File k : kids) {
            String n = k.getName();
            if (!k.isDirectory() || n.startsWith(".") || (depth == 0 && n.equals("Android"))) continue;
            scanForMpq(k, depth + 1, found);
        }
    }

    private void useClientPath(File data) {
        String path = data.getAbsolutePath();
        prefs.edit().putString("client_path", path).apply();
        for (Page q : pages) if (q != null && q.path != null) q.path.setText(path);
        File game = data.getParentFile();
        boolean exe = false;
        File[] list = game == null ? null : game.listFiles();
        if (list != null) for (File f : list) if (f.getName().toLowerCase().endsWith(".exe")) exe = true;
        alert("Клиент найден", path + (exe ? "" : "\n\nWow.exe рядом с Data нет: для лёгкой версии он нужен."));
    }

    // ------------------------------------------------------------------ the offline server

    private boolean offline() { return prefs.getBoolean("offline_mode", false); }

    private LinearLayout offlineCard(Page p, String hint) {
        LinearLayout c = card("Офлайн", "Свой сервер прямо на телефоне — играть без интернета");
        p.offMode = new CheckBox(this);
        p.offMode.setText("Играть офлайн");
        p.offMode.setTextColor(PAPER);
        p.offMode.setTextSize(16);
        p.offMode.setButtonTintList(android.content.res.ColorStateList.valueOf(GOLD));
        p.offMode.setChecked(offline());
        p.offMode.setOnCheckedChangeListener((v, on) -> {
            prefs.edit().putBoolean("offline_mode", on).apply();
            if (on && v.isPressed())  // the player's tap, not the other page following it
                alert("Офлайн включён", "Теперь нажмите «Играть» и подождите пару минут: сначала на телефоне "
                    + "запустится сервер, потом сама откроется игра. Сервер работает в фоне, пока его не остановят "
                    + "кнопкой «Стоп сервер» или из уведомления.");
            for (Page q : pages) if (q != null && q.offMode != null && q.offMode.isChecked() != on) q.offMode.setChecked(on);
            refreshOffline();
        });
        c.addView(p.offMode);
        p.offLan = new CheckBox(this);
        p.offLan.setText("Локальная сеть (другие телефоны в Wi-Fi)");
        p.offLan.setTextColor(PAPER);
        p.offLan.setTextSize(14);
        p.offLan.setButtonTintList(android.content.res.ColorStateList.valueOf(GOLD));
        p.offLan.setChecked(prefs.getBoolean("offline_lan", false));
        p.offLan.setOnCheckedChangeListener((v, on) -> {
            prefs.edit().putBoolean("offline_lan", on).apply();
            p.offIp.setVisibility(on ? View.VISIBLE : View.GONE);
            for (Page q : pages) if (q != null && q.offLan != null && q.offLan.isChecked() != on) q.offLan.setChecked(on);
            refreshOffline();
        });
        c.addView(p.offLan, spaced(2));
        p.offIp = new EditText(this);
        p.offIp.setHint("IP телефона в Wi-Fi (пусто — определить автоматически)");
        p.offIp.setText(prefs.getString("offline_lan_ip", ""));
        p.offIp.setTextSize(14);
        p.offIp.setVisibility(p.offLan.isChecked() ? View.VISIBLE : View.GONE);
        p.offIp.setOnFocusChangeListener((v, has) -> {
            if (!has) prefs.edit().putString("offline_lan_ip", p.offIp.getText().toString().trim()).apply();
        });
        c.addView(p.offIp, spaced(2));
        p.offStatus = label("", 14, DIM, false);
        c.addView(p.offStatus, spaced(4));
        p.offProgress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        p.offProgress.setMax(1000);
        p.offProgress.setVisibility(android.view.View.GONE);
        LinearLayout.LayoutParams offLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(7));
        offLp.topMargin = dp(2);
        c.addView(p.offProgress, offLp);
        TextView h = label(hint, 12, DIM, false);
        c.addView(h, spaced(4));
        p.offPrep = button("Подготовить", false);
        p.offPrep.setTextSize(15);
        p.offPrep.setOnClickListener(v -> onOfflinePrepare(p));
        c.addView(p.offPrep, spaced(8));
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        p.offStop = button("Стоп сервер", false);
        p.offStop.setTextSize(15);
        p.offStop.setOnClickListener(v -> {
            OfflineServer srv = OfflineServer.get(this);
            if (srv.isBusy()) srv.requestStop();
            new Thread(srv::stop, "offline-stop").start();
        });
        Button acc = button("Аккаунт", false);
        acc.setTextSize(15);
        acc.setOnClickListener(v -> editOfflineAccount());
        row.addView(p.offStop, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        lp2.leftMargin = dp(8);
        row.addView(acc, lp2);
        c.addView(row, spaced(8));
        Button plugins = button("Плагины сервера", false);
        plugins.setTextSize(15);
        plugins.setOnClickListener(v -> showPlugins());
        c.addView(plugins, spaced(8));
        LinearLayout botRow = new LinearLayout(this);
        botRow.setOrientation(LinearLayout.HORIZONTAL);
        Button botSet = button("Настройки ботов", false);
        botSet.setTextSize(15);
        botSet.setOnClickListener(v -> settings("bots").run());
        Button players = button("Игроки и права", false);
        players.setTextSize(15);
        players.setOnClickListener(v -> showPlayers());
        botRow.addView(botSet, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams lp3 = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        lp3.leftMargin = dp(8);
        botRow.addView(players, lp3);
        c.addView(botRow, spaced(8));
        Button mods = button("Каталог модов", false);
        mods.setTextSize(15);
        mods.setOnClickListener(v -> showModStore());
        c.addView(mods, spaced(8));
        return c;
    }

    private void offlineStatus(String text) {
        for (Page q : pages) if (q != null && q.offStatus != null) q.offStatus.setText(text);
    }

    private void refreshOffline() {
        OfflineServer srv = OfflineServer.get(this);
        String s;
        if (!srv.installed()) s = "В этой сборке нет офлайн-сервера.";
        else if (srv.isBusy()) s = srv.lastStatus();
        else if (srv.isRunning()) s = "✔ Сервер запущен: " + (srv.lan() ? srv.lanAddress() : "127.0.0.1")
            + ". Аккаунт: " + srv.user() + " / " + srv.password();
        else if (srv.prepared()) {
            String st = srv.lastStatus();
            s = OfflineServer.looksLikeFailure(st) ? st
                : "Готов (" + (srv.lan() ? srv.lanAddress() : "127.0.0.1")
                + "). Сервер запустится при нажатии «Играть». Аккаунт: " + srv.user() + " / " + srv.password();
        }
        else s = "Не подготовлен: нажмите «Подготовить» (один раз, нужен клиент и интернет, ~2 ГБ, 20–60 минут).";
        offlineStatus(s);
        for (Page q : pages) {
            if (q == null || q.offPrep == null) continue;
            q.offPrep.setText(srv.isBusy() && !srv.isRunning() ? "Остановить" : srv.prepared() ? "Подготовить заново" : "Подготовить");
            q.offStop.setEnabled(srv.isRunning() || srv.isBusy());
            q.offStop.setAlpha(srv.isRunning() || srv.isBusy() ? 1f : 0.45f);
        }
    }

    private void editOfflineAccount() {
        OfflineServer srv = OfflineServer.get(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(8), dp(20), 0);
        final EditText u = new EditText(this), pw = new EditText(this);
        u.setText(srv.user());
        u.setHint("Логин");
        pw.setText(srv.password());
        pw.setHint("Пароль");
        box.addView(u);
        box.addView(pw);
        new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Аккаунт офлайн-сервера").setView(box)
            .setMessage("Им вы входите в игру офлайн. Изменения применятся при следующем запуске сервера.")
            .setPositiveButton("Сохранить", (d, w) -> {
                String nu = u.getText().toString().trim().replaceAll("\\s", ""), np = pw.getText().toString().trim().replaceAll("\\s", "");
                if (nu.isEmpty() || np.isEmpty()) return;
                prefs.edit().putString("offline_user", nu).putString("offline_pass", np).apply();
                refreshOffline();
            })
            .setNegativeButton("Отмена", null).show();
    }

    private static final int PICK_SERVER_SQL = 9201, PICK_SERVER_CONF = 9202;

    private boolean processRunning(String suffix) {
        android.app.ActivityManager am = (android.app.ActivityManager) getSystemService(ACTIVITY_SERVICE);
        if (am == null) return false;
        String self = getPackageName();
        for (android.app.ActivityManager.RunningAppProcessInfo p : am.getRunningAppProcesses())
            if (p.processName.equals(self + suffix)) return true;
        return false;
    }

    /** «Очистить данные»: removes the prepared game data of one version, never the player's source MPQs. */
    private void clearData(boolean light) {
        OfflineServer srv = OfflineServer.get(this);
        if (srv.isBusy() || srv.isRunning() || processRunning(light ? ":psp" : ":wow")) {
            alert("Нельзя очистить", "Сначала закройте игру и остановите офлайн-сервер (если он запущен).");
            return;
        }
        String what = light
            ? "Данные лёгкой версии (распакованные MPQ, временные файлы и wowee.cfg) будут удалены."
            : "Распакованные MPQ, настройки и аддоны полной версии будут удалены. Ваш исходный клиент на карте не трогается.";
        new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle(light ? "Очистить данные лёгкой версии?" : "Очистить данные полной версии?")
            .setMessage(what + "\n\nПри следующем запуске лаунчер предложит подготовить их заново.")
            .setPositiveButton("Очистить", (d, w) -> new Thread(() -> {
                if (light) {
                    File root = com.wowee.psp.PspActivity.root(this);
                    OfflineServer.deleteTree(new File(root, "data"));
                    OfflineServer.deleteTree(new File(root, "work"));
                    OfflineServer.deleteTree(new File(root, "ms0"));
                    new File(root, "wowee.cfg").delete();
                } else {
                    OfflineServer.deleteTree(wowData());
                    OfflineServer.deleteTree(new File(wowRoot(), "config"));
                    new File(wowRoot(), ".unpacked").delete();
                }
                ui.post(() -> { refresh(); alert("Готово", "Данные удалены. Нажмите «Подготовить», чтобы создать их заново."); });
            }, "clear-data").start())
            .setNegativeButton("Отмена", null).show();
    }

    /** Mod store: our own catalogue, GitHub addons and CurseForge (optional API key). */
    private void showModStore() {
        String[] sources = { "Каталог лаунчера (плагины сервера)", "GitHub: аддоны для 3.3.5a",
            "CurseForge (нужен API-ключ)" };
        new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Источник модов").setItems(sources, (d, which) -> {
                if (which == 0) loadMods(0, null, null);
                else if (which == 1) askModQuery(1, "wow addon wotlk");
                else askModQuery(2, "questie");
            }).setNegativeButton("Закрыть", null).show();
    }

    private void askModQuery(final int source, final String def) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(8), dp(20), 0);
        final EditText query = new EditText(this);
        query.setText(def);
        query.setHint("Поиск");
        box.addView(query);
        final EditText key = new EditText(this);
        if (source == 2) {
            key.setHint("CurseForge API-ключ");
            key.setText(prefs.getString("cf_api_key", ""));
            key.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
            box.addView(key);
            box.addView(label("Ключ с console.curseforge.com. Хранится только в лаунчере.", 12, DIM, false));
        }
        new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle(source == 1 ? "Поиск на GitHub" : "CurseForge").setView(box)
            .setPositiveButton("Найти", (d, w) -> {
                if (source == 2) prefs.edit().putString("cf_api_key", key.getText().toString().trim()).apply();
                loadMods(source, query.getText().toString().trim(), key.getText().toString().trim());
            })
            .setNegativeButton("Отмена", null).show();
    }

    private void loadMods(final int source, final String query, final String key) {
        new Thread(() -> {
            try {
                final JSONArray list = source == 0 ? ModStore.fetch()
                    : source == 1 ? ModStore.github(query) : ModStore.curseforge(key, query);
                ui.post(() -> showModList(list));
            } catch (Exception e) {
                ui.post(() -> alert("Каталог недоступен", String.valueOf(e.getMessage())));
            }
        }, "mods-load").start();
    }

    private void showModList(final JSONArray list) {
        if (list == null || list.length() == 0) {
            alert("Ничего не найдено", "Попробуй другой запрос.");
            return;
        }
        String[] names = new String[list.length()];
        for (int i = 0; i < list.length(); i++) {
            JSONObject m = list.optJSONObject(i);
            names[i] = m == null ? "мод " + i : m.optString("name", m.optString("id", "мод " + i));
        }
        new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Моды (" + list.length() + ")").setItems(names, (d, which) -> installMod(list.optJSONObject(which)))
            .setNegativeButton("Закрыть", null).show();
    }

    private void installMod(final JSONObject mod) {
        if (mod == null) return;
        new Thread(() -> {
            try {
                ModStore.install(this, mod);
                ui.post(() -> alert("Мод установлен", "Перезапустите сервер, чтобы применить SQL/конфиг. "
                    + "Клиентские аддоны включаются в разделе «Аддоны»."));
            } catch (Exception e) {
                ui.post(() -> alert("Ошибка", String.valueOf(e.getMessage())));
            }
        }, "mod-install").start();
    }

    /** Players/accounts browser: reads the offline DB, lets the player set GM rights. */
    private void showPlayers() {
        final OfflineServer srv = OfflineServer.get(this);
        if (!srv.prepared()) { alert("Офлайн не готов", "Сначала подготовьте офлайн-сервер."); return; }
        new Thread(() -> {
            if (!srv.ensureDb()) {
                ui.post(() -> alert("Ошибка", "Не удалось запустить базу данных сервера. См. offline/logs."));
                return;
            }
            final List<String[]> acc = srv.query("SELECT a.id, a.username, COALESCE(g.gmlevel,0) "
                + "FROM acore_auth.account a LEFT JOIN acore_auth.account_access g "
                + "ON g.id=a.id AND g.RealmID=-1 ORDER BY a.username");
            final List<String[]> chr = srv.query("SELECT c.name, c.level, COALESCE(a.username,'?'), c.online "
                + "FROM acore_characters.characters c LEFT JOIN acore_auth.account a ON a.id=c.account "
                + "ORDER BY c.level DESC LIMIT 100");
            ui.post(() -> playersDialog(srv, acc, chr));
        }, "players-db").start();
    }

    private void playersDialog(final OfflineServer srv, final List<String[]> acc, final List<String[]> chr) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(16), 0, dp(16), 0);
        box.addView(label("Персонажи (100 сильнейших)", 16, GOLD, true), spaced(4));
        for (String[] r : chr) {
            if (r.length < 4) continue;
            box.addView(label(r[0] + " · ур. " + r[1] + " · " + r[2] + (r[3].equals("1") ? " · в сети" : ""),
                14, PAPER, false), spaced(2));
        }
        box.addView(label("Аккаунты и права", 16, GOLD, true), spaced(12));
        String[] lvNames = { "Игрок", "GM", "Админ" };
        int[] lvValues = { 0, 2, 3 };
        for (final String[] r : acc) {
            if (r.length < 3) continue;
            final int id, gm;
            try { id = Integer.parseInt(r[0]); gm = Integer.parseInt(r[2]); } catch (Exception e) { continue; }
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.addView(label(r[1] + " · права " + gm, 13, PAPER, false),
                new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            for (int i = 0; i < lvNames.length; i++) {
                final int lv = lvValues[i];
                Button b = button(lvNames[i], gm == lv);
                b.setTextSize(11);
                b.setOnClickListener(v -> new Thread(() -> {
                    srv.setGmLevel(id, lv);
                    ui.post(this::showPlayers);
                }, "set-gm").start());
                row.addView(b);
            }
            box.addView(row, spaced(4));
        }
        ScrollView sv = new ScrollView(this);
        sv.addView(box);
        new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Игроки и права").setView(sv)
            .setPositiveButton("Создать аккаунт", (d, w) -> createAccountDialog(srv))
            .setNegativeButton("Закрыть", null).show();
    }

    private void createAccountDialog(final OfflineServer srv) {
        if (!srv.isRunning()) {
            alert("Нужен запущенный сервер", "Нажмите «Играть» с включённым офлайном — сервер запустится, и только после этого можно создавать аккаунты.");
            return;
        }
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(8), dp(20), 0);
        final EditText login = new EditText(this), pass = new EditText(this);
        login.setHint("Логин (латиницей)");
        pass.setHint("Пароль");
        pass.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        box.addView(login);
        box.addView(pass);
        new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Новый аккаунт").setView(box)
            .setPositiveButton("Создать", (d, w) -> {
                final String u = login.getText().toString().trim(), p = pass.getText().toString();
                new Thread(() -> {
                    boolean ok = srv.createAccount(u, p);
                    ui.post(() -> {
                        android.widget.Toast.makeText(this, ok ? "Аккаунт создан" : "Неверный логин или пароль",
                            android.widget.Toast.LENGTH_SHORT).show();
                        if (ok) showPlayers();
                    });
                }, "create-account").start();
            })
            .setNegativeButton("Отмена", null).show();
    }

    /** User-supplied server plugins: SQL is applied on every start, .conf is appended to the configs. */
    private void showPlugins() {
        final OfflineServer srv = OfflineServer.get(this);
        srv.pluginSql().mkdirs();
        srv.pluginConf().mkdirs();
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18), 0, dp(18), 0);
        box.addView(label("SQL применяются при каждом запуске сервера, конфиги дописываются в конец настроек.", 13, DIM, false));
        String[] kinds = { "sql", "conf" };
        for (String kind : kinds) {
            File dir = kind.equals("sql") ? srv.pluginSql() : srv.pluginConf();
            File[] files = dir.listFiles();
            if (files == null || files.length == 0) continue;
            java.util.Arrays.sort(files);
            box.addView(label(kind.equals("sql") ? "SQL:" : "Конфиги:", 15, GOLD, true), spaced(10));
            for (final File f : files) {
                LinearLayout row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.addView(label(f.getName(), 14, PAPER, false),
                    new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
                Button del = button("Удалить", false);
                del.setTextSize(12);
                del.setOnClickListener(v -> { OfflineServer.deleteTree(f); showPlugins(); });
                row.addView(del);
                box.addView(row, spaced(4));
            }
        }
        ScrollView sv = new ScrollView(this);
        sv.addView(box);
        new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Плагины офлайн-сервера").setView(sv)
            .setPositiveButton("Добавить SQL", (d, w) -> pick(9201))
            .setNeutralButton("Добавить конфиг", (d, w) -> pick(9202))
            .setNegativeButton("Закрыть", null).show();
    }

    private void pick(int code) {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        startActivityForResult(i, code);
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == REQ_PICK_FOLDER) {
            if (resultCode != RESULT_OK || data == null || data.getData() == null) return;
            try {
                String path = treePath(data.getData());
                if (path != null) {
                    if (pickPage != null && pickPage.path != null) pickPage.path.setText(path);
                    if (pickKey != null) prefs.edit().putString(pickKey, path).apply();
                    refresh();
                }
            } catch (Exception e) {
                alert("Выбор папки", "Не удалось определить путь: " + e.getMessage());
            }
            return;
        }
        if (requestCode != PICK_SERVER_SQL && requestCode != PICK_SERVER_CONF) {
            super.onActivityResult(requestCode, resultCode, data);
            return;
        }
        if (resultCode != Activity.RESULT_OK || data == null || data.getData() == null) return;
        OfflineServer srv = OfflineServer.get(this);
        File dir = requestCode == PICK_SERVER_SQL ? srv.pluginSql() : srv.pluginConf();
        dir.mkdirs();
        String raw = data.getData().getLastPathSegment();
        String name = raw == null ? "plugin" : raw.replaceAll("[^A-Za-z0-9._-]", "_");
        if (!name.endsWith(requestCode == PICK_SERVER_SQL ? ".sql" : ".conf"))
            name += requestCode == PICK_SERVER_SQL ? ".sql" : ".conf";
        try (InputStream in = getContentResolver().openInputStream(data.getData());
             OutputStream out = new FileOutputStream(new File(dir, name))) {
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            alert("Плагин добавлен", name + "\n\nИзменения применятся при следующем запуске сервера.");
        } catch (Exception e) {
            alert("Ошибка", "Не удалось добавить плагин: " + e.getMessage());
        }
    }

    private void onOfflinePrepare(Page p) {
        OfflineServer srv = OfflineServer.get(this);
        if (srv.isBusy()) { srv.requestStop(); return; }
        if (srv.hasLiveProcesses()) {
            alert("Сервер ещё работает", "Остановите офлайн-сервер перед повторной подготовкой.");
            return;
        }
        if (!hasAllFilesAccess()) { requestAllFilesAccess(); return; }
        File game = clientDirs(p)[0];
        if (game == null || !new File(game, "Data").isDirectory()) {
            alert("Нет клиента", "Укажите ниже папку клиента WoW 3.3.5a (с папкой Data).");
            return;
        }
        final boolean again = srv.prepared();
        new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle(again ? "Подготовить заново?" : "Подготовить офлайн-сервер")
            .setMessage((again ? "Данные сервера и база будут созданы заново, персонажи офлайна удалятся.\n\n" : "")
                + "Лаунчер извлечёт данные сервера из вашего клиента и скачает базу мира (~90 МБ), затем зальёт её. "
                + "Займёт 20–60 минут и около 2 ГБ. Не закрывайте лаунчер, лучше на зарядке.")
            .setPositiveButton("Начать", (d, w) -> {
                new Thread(() -> {
                    if (again) {
                        OfflineServer.deleteTree(srv.data());
                        OfflineServer.deleteTree(srv.dbDir());
                    }
                    String err = srv.prepare(game);
                    ui.post(() -> {
                        refreshOffline();
                        if (err != null) offlineStatus("Подготовка не удалась: " + err);
                    });
                }, "offline-prepare").start();
                refreshOffline();
            })
            .setNegativeButton("Отмена", null).show();
    }

    /** Offline mode: the server first (started once, it stays up while the game plays). */
    private void withServer(Runnable launch) {
        if (!offline()) {
            if (pages[TAB_LIGHT] != null) setPspServer(false);
            launch.run();
            return;
        }
        OfflineServer srv = OfflineServer.get(this);
        if (!srv.prepared()) {
            alert("Офлайн не готов", "Сначала нажмите «Подготовить» в карточке «Офлайн» или снимите галочку «Играть офлайн».");
            return;
        }
        if (srv.isRunning()) { launch.run(); return; }
        if (srv.isBusy()) {
            android.widget.Toast.makeText(this, "Офлайн-сервер ещё запускается или готовится, подождите…",
                android.widget.Toast.LENGTH_SHORT).show();
            return;
        }
        offlineStatus("Запуск сервера…");
        android.widget.Toast.makeText(this, "Запускаю офлайн-сервер, подождите пару минут — игра откроется сама",
            android.widget.Toast.LENGTH_LONG).show();
        new Thread(() -> {
            String err = srv.start();
            ui.post(() -> {
                refreshOffline();
                if (err == null) launch.run();
                else offlineStatus("Сервер не запустился: " + err);
            });
        }, "offline-start").start();
    }

    /** Raises a numeric wowee.cfg key of the light version to at least `min` (older templates). */
    private void raisePspCfg(String key, int min) {
        File cfg = new File(com.wowee.psp.PspActivity.root(this), "wowee.cfg");
        if (!cfg.isFile()) return;
        try {
            List<String> lines = java.nio.file.Files.readAllLines(cfg.toPath());
            boolean changed = false, found = false;
            for (int i = 0; i < lines.size(); i++) {
                String l = lines.get(i).trim();
                if (!l.startsWith(key + "=")) continue;
                found = true;
                try {
                    if (Integer.parseInt(l.substring(key.length() + 1).trim()) < min) {
                        lines.set(i, key + "=" + min);
                        changed = true;
                    }
                } catch (NumberFormatException ignored) { }
            }
            if (!found) { lines.add(key + "=" + min); changed = true; }
            if (changed) java.nio.file.Files.write(cfg.toPath(), lines);
        } catch (Exception e) {
            android.util.Log.w("WarcraftHub", "wowee.cfg " + key, e);
        }
    }

    /** The light version's wowee.cfg server: 127.0.0.1 offline, the player's own otherwise. */
    private void setPspServer(boolean off) {
        File cfg = new File(com.wowee.psp.PspActivity.root(this), "wowee.cfg");
        if (!cfg.isFile()) return;
        try {
            List<String> lines = java.nio.file.Files.readAllLines(cfg.toPath());
            String cur = null;
            for (String l : lines) if (l.trim().startsWith("server=")) cur = l.trim().substring(7).trim();
            String offlineHost = prefs.getBoolean("offline_lan", false)
                ? OfflineServer.get(this).lanAddress() : "127.0.0.1";
            String want;
            if (off) {
                if (cur != null && !cur.equals(offlineHost) && !cur.equals("127.0.0.1"))
                    prefs.edit().putString("psp_online_server", cur).apply();
                want = offlineHost;
            } else {
                if (cur == null || (!cur.equals("127.0.0.1") && !cur.equals(offlineHost))) return;  // the player's own server: leave it
                want = prefs.getString("psp_online_server", null);
                if (want == null) return;
            }
            boolean found = false;
            for (int i = 0; i < lines.size(); i++)
                if (lines.get(i).trim().startsWith("server=")) { lines.set(i, "server=" + want); found = true; }
            if (!found) lines.add("server=" + want);
            java.nio.file.Files.write(cfg.toPath(), lines);
        } catch (Exception e) {
            android.util.Log.w("WarcraftHub", "wowee.cfg server", e);
        }
    }

    // ------------------------------------------------------------------ screen

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        java.util.ArrayList<String> needed = new java.util.ArrayList<>();
        if (Build.VERSION.SDK_INT >= 31 && checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT)
                != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            needed.add(android.Manifest.permission.BLUETOOTH_CONNECT);
        }
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            needed.add(android.Manifest.permission.POST_NOTIFICATIONS);
        }
        if (!needed.isEmpty()) requestPermissions(needed.toArray(new String[0]), 9301);
        prefs = getSharedPreferences("hub", MODE_PRIVATE);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().getDecorView().setBackgroundColor(BG);
        getWindow().setNavigationBarColor(0xFF16191F);
        LinearLayout[] col = new LinearLayout[3];

        // ---- World of Warcraft (WoWee)
        Page full = pages[TAB_FULL] = page("World of Warcraft", "3.3.5a · полная версия, интерфейс оригинала", col);
        col[0].addView(playCard(full, "Играть", () -> withServer(this::launchWow)), spaced(18));
        col[0].addView(offlineCard(full, "Выберите на экране входа сервер «Офлайн (на телефоне)»."), spaced(14));
        col[1].addView(toolsCard(new String[] {"Графика", "Геймпад", "Аддоны", "Очистить данные"},
            new Runnable[] {settings("wowee"), settings("pad_wowee"), settings("addons"), () -> clearData(false)}),
            spaced(col[2] == null ? 0 : 14));
        col[1].addView(prepCard(full, "Распаковка вашего клиента на телефоне · около 19 ГБ", false), spaced(14));

        // ---- World of Warcraft, light version (PSP port)
        Page light = pages[TAB_LIGHT] = page("WoW · лёгкая версия", "3.3.5a · плавно даже на слабом телефоне", col);
        col[0].addView(playCard(light, "Играть", () -> withServer(() -> {
            if (!pspDataReady()) return;
            setPspServer(offline());
            raisePspCfg("terraintileslots", 49);  // 30 slots made the edge tiles retry forever (objects flickered)
            startActivity(new Intent().setClassName(this, "com.wowee.psp.PspActivity"));
        })), spaced(18));
        col[0].addView(offlineCard(light, "Адрес сервера лаунчер подставит сам."), spaced(14));
        col[1].addView(toolsCard(new String[] {"Сервер, графика и экранные кнопки", "Геймпад", "Очистить данные"},
            new Runnable[] {settings("psp"), settings("pad_psp"), () -> clearData(true)}), spaced(col[2] == null ? 0 : 14));
        col[1].addView(prepCard(light, "Подготовка на телефоне занимает несколько часов (лучше на зарядке, можно "
            + "прерывать — продолжит с места остановки) · ~19 ГБ, ещё ~17 ГБ временно. Нужен Wow.exe рядом с Data.", true),
            spaced(14));

        // ---- Warcraft III
        Page w3 = pages[TAB_WC3] = page("Warcraft III", "Reign of Chaos и The Frozen Throne", col);
        LinearLayout play = playCard(w3, "Играть: Reign of Chaos", wc3(true, false));
        w3.play2 = button("Играть: The Frozen Throne", true);
        w3.play2.setOnClickListener(v -> wc3(true, true).run());
        play.addView(w3.play2, spaced(8));
        col[0].addView(play, spaced(18));
        col[1].addView(toolsCard(new String[] {"Файлы игры и карты", "Графика", "Геймпад", "Главы кампании", "Журнал графики (отладка)"},
            new Runnable[] {wc3(false, false), settings("wc3"), settings("pad_wc3"), this::campaignDialog,
                () -> DebugLog.dialog(this, prefs)}), spaced(col[2] == null ? 0 : 14));
        TextView hint = label("Управление: тап по своему юниту — выделить, по земле или врагу — приказ, "
            + "удержание — рамка, свайп — камера, щипок — зум. Кнопки 1–3 — отряды, долгое нажатие "
            + "перезаписывает. В роликах двойной тап — пропустить реплику, «Назад» — пропустить сцену. «Назад» — Esc. "
            + "Шестерёнка справа вверху — настройка кнопок.", 13, DIM, false);
        hint.setLineSpacing(dp(2), 1f);
        col[1].addView(hint, spaced(14));

        // ---- Diablo (DevilutionX; the player's DIABDAT.MPQ, or the free spawn.mpq demo)
        Page d1 = pages[TAB_D1] = page("Diablo", "Diablo и Hellfire", col);
        LinearLayout d1play = playCard(d1, "Играть: Diablo", () -> launchD1(false));
        d1.play2 = button("Играть: Hellfire", true);
        d1.play2.setOnClickListener(v -> launchD1(true));
        d1play.addView(d1.play2, spaced(8));
        col[0].addView(d1play, spaced(18));
        col[1].addView(folderCard(d1, "d1_path", defaultGamePath("Diablo"),
            "Папка с DIABDAT.MPQ (с диска или GOG). Для Hellfire рядом нужны hellfire.mpq и hf*.mpq."), spaced(col[2] == null ? 0 : 14));
        col[1].addView(langCard("d1_lang", "Русский скачается сам при первом запуске (ru.mpq, нужен интернет)."), spaced(14));
        TextView d1hint = label("Управление: экранный стик и кнопки DevilutionX, тап по экрану — ходьба и действие. "
            + "«Назад» — меню.", 13, DIM, false);
        col[1].addView(d1hint, spaced(14));

        // ---- Diablo II (statically recompiled 1.13c; the player's own files)
        Page d2 = pages[TAB_D2] = page("Diablo II", "Lord of Destruction 1.13c", col);
        col[0].addView(playCard(d2, "Играть", this::launchD2), spaced(18));
        col[1].addView(folderCard(d2, "d2_path", defaultGamePath("Diablo2"),
            "Папка с установленной игрой 1.13c: MPQ-архивы, Game.exe и D2*.dll"), spaced(col[2] == null ? 0 : 14));
        col[1].addView(langCard("d2_lang", "Английский — из архивов игры. Другие — языковые пакеты в data/local папки игры."),
            spaced(14));
        col[1].addView(padSpeedCard("d2_padspeed"), spaced(14));
        col[1].addView(touchEditorCard(), spaced(14));
        col[1].addView(autoPickCard("d2_autopick"), spaced(14));
        TextView d2hint = label("Управление: коснитесь левой зоны — там появится стик ходьбы, остальное поле — курсор: "
            + "тап — идти, атаковать, говорить, поднять; долгое нажатие — правый навык. ATK — атака ближайшего "
            + "врага, RMB — правый клик. 1–4 — зелья, KB — клавиатура, «Назад» — Esc. "
            + "Синематики играют в самой игре из MPQ-архивов.", 13, DIM, false);
        col[1].addView(d2hint, spaced(14));

        // ---- StarCraft II (support is in development; keep the tab visible)
        Page sc2 = pages[TAB_SC2] = page("StarCraft II", "Поддержка в разработке", col);
        LinearLayout sc2card = card("Скоро", null);
        TextView sc2note = label("Поддержка StarCraft II появится в следующих сборках: движок уже умеет карты SC2, "
            + "но клиенту нужны данные игры и отдельная подготовка. Пока вкладка — только анонс.\n\n"
            + "Для игры понадобится официальный клиент StarCraft II с Battle.net (он бесплатный).", 14, DIM, false);
        sc2note.setLineSpacing(dp(2), 1f);
        sc2card.addView(sc2note);
        col[0].addView(sc2card, spaced(18));

        // ---- the pages above a bottom tab bar
        android.widget.FrameLayout content = new android.widget.FrameLayout(this);
        for (Page p : pages) content.addView(p.scroll);
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setBackgroundColor(0xFF16191F);
        String[] tabs = {"WoW", "WoW Lite", "Warcraft III", "Diablo", "Diablo II", "StarCraft II"};
        for (int i = 0; i < NTABS; i++) {
            TextView t = label(tabs[i], NTABS > 5 ? 13 : 16, DIM, false);
            t.setGravity(Gravity.CENTER);
            t.setPadding(0, dp(12), 0, dp(12));
            final int index = i;
            t.setOnClickListener(v -> showTab(index));
            pages[i].tab = t;
            bar.addView(t, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        }
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.addView(content, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        View line = new View(this);
        line.setBackgroundColor(0xFF3A3326);
        root.addView(line, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1)));
        root.addView(updateBar());
        root.addView(logsBar());
        root.addView(linksBar());
        root.addView(bar);
        setContentView(root);
        showTab(prefs.getInt("tab", TAB_LIGHT));
        refresh();
        OfflineServer.get(this).setListener((text, permille) -> ui.post(() -> {
            offlineStatus(text);
            /* The preparation is one long 20-60 minute job; without a bar users saw the same
             * «здания (vmaps)» line for an hour and assumed the server had hung. */
            for (Page q : pages) if (q != null && q.offProgress != null) {
                q.offProgress.setProgress(permille);
                q.offProgress.setVisibility(permille > 0 && permille < 1000
                    ? android.view.View.VISIBLE : android.view.View.GONE);
            }
            refreshOfflineButtons();
        }));
        refreshOffline();
        /* RECEIVER_NOT_EXPORTED (and the 4-argument registerReceiver) only exists from API 33.
         * On Android 11 the receiver must be registered with the legacy 2-argument call. */
        if (android.os.Build.VERSION.SDK_INT >= 33)
            registerReceiver(installStatus, new android.content.IntentFilter(Updater.ACTION_STATUS), RECEIVER_NOT_EXPORTED);
        else
            registerReceiver(installStatus, new android.content.IntentFilter(Updater.ACTION_STATUS));
        checkForUpdate();
    }

    // ------------------------------------------------------------------ self-update (GitHub releases)

    private LinearLayout updateRow;
    private TextView updateText;
    private Button updateButton;
    private volatile Updater.Release release;
    private volatile boolean updating;

    /** The author's Telegram channel (asked for by the players). */
    private LinearLayout linksBar() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER);
        row.setBackgroundColor(0xFF16191F);
        row.setPadding(dp(12), dp(4), dp(12), dp(2));
        String[][] links = {{"✈ Telegram-канал: @st_mobile_port", "https://t.me/st_mobile_port"}};
        for (int i = 0; i < links.length; i++) {
            TextView t = label(links[i][0], 14, GOLD, false);
            t.setPadding(dp(14), dp(4), dp(14), dp(4));
            final String url = links[i][1];
            t.setOnClickListener(v -> {
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
                } catch (Exception e) {
                    alert("Ссылка", url);
                }
            });
            row.addView(t);
        }
        return row;
    }

    /** One always-visible button: collect every game's logs and share them. */
    private LinearLayout logsBar() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackgroundColor(0xFF16191F);
        row.setPadding(dp(20), dp(4), dp(12), dp(4));
        TextView hint = label("Логи всех игр пишутся автоматически: запуск, устройство, вывод движка, падения", 13, DIM, false);
        row.addView(hint, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        Button send = button("Отправить логи", false);
        send.setTextSize(14);
        send.setPadding(dp(16), dp(6), dp(16), dp(6));
        send.setOnClickListener(v -> AllLogs.dialog(this));
        row.addView(send);
        return row;
    }

    private LinearLayout updateBar() {
        updateRow = new LinearLayout(this);
        updateRow.setOrientation(LinearLayout.HORIZONTAL);
        updateRow.setGravity(Gravity.CENTER_VERTICAL);
        updateRow.setPadding(dp(20), dp(6), dp(12), dp(6));
        updateRow.setBackgroundColor(0xFF2A2414);
        updateText = label("", 14, PAPER, false);
        updateRow.addView(updateText, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        updateButton = button("Обновить", true);
        updateButton.setTextSize(14);
        updateButton.setPadding(dp(16), dp(6), dp(16), dp(6));
        updateButton.setOnClickListener(v -> startUpdate());
        updateRow.addView(updateButton);
        updateRow.setVisibility(View.GONE);
        return updateRow;
    }

    private void checkForUpdate() {
        new Thread(() -> {
            try {
                Updater.Release r = Updater.newer(this);
                if (r == null) return;
                release = r;
                ui.post(() -> {
                    updateText.setText("Доступно обновление: " + r.name);
                    updateRow.setVisibility(View.VISIBLE);
                });
            } catch (Exception e) {
                android.util.Log.i("WarcraftHub", "update check: " + e);  // offline: nothing to offer
            }
        }, "update-check").start();
    }

    private void startUpdate() {
        final Updater.Release r = release;
        if (r == null || updating) return;
        if (prepThread != null) { alert("Идёт подготовка", "Дождитесь конца подготовки данных или остановите её."); return; }
        OfflineServer server = OfflineServer.get(this);
        if (server.hasLiveProcesses()) {
            alert("Сервер ещё работает", "Остановите офлайн-сервер перед обновлением лаунчера.");
            return;
        }
        if (!getPackageManager().canRequestPackageInstalls()) {
            alert("Нужно разрешение", "Разрешите лаунчеру устанавливать приложения: так он сможет ставить свои обновления. "
                + "После этого снова нажмите «Обновить».");
            startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + getPackageName())));
            return;
        }
        updating = true;
        updateButton.setEnabled(false);
        updateButton.setAlpha(0.45f);
        new Thread(() -> {
            try {
                File apk = Updater.download(this, r, (done, total) -> ui.post(() -> updateText.setText(
                    "Загрузка " + r.name + ": " + (total > 0 ? done * 100 / total + "%" : done / 1048576 + " МБ"))));
                ui.post(() -> updateText.setText("Установка " + r.name + "…"));
                Updater.install(this, apk);
            } catch (Exception e) {
                updating = false;
                ui.post(() -> {
                    updateText.setText("Не удалось обновиться: " + e.getMessage());
                    updateButton.setEnabled(true);
                    updateButton.setAlpha(1f);
                });
            }
        }, "update").start();
    }

    private final android.content.BroadcastReceiver installStatus = new android.content.BroadcastReceiver() {
        @Override
        public void onReceive(android.content.Context c, Intent intent) {
            int st = intent.getIntExtra(android.content.pm.PackageInstaller.EXTRA_STATUS, -999);
            if (st == android.content.pm.PackageInstaller.STATUS_PENDING_USER_ACTION) {
                Intent confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent.class);
                if (confirm != null) startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                return;
            }
            updating = false;
            updateButton.setEnabled(true);
            updateButton.setAlpha(1f);
            if (st != android.content.pm.PackageInstaller.STATUS_SUCCESS) {
                String msg = intent.getStringExtra(android.content.pm.PackageInstaller.EXTRA_STATUS_MESSAGE);
                updateText.setText(st == android.content.pm.PackageInstaller.STATUS_FAILURE_ABORTED
                    ? "Установка отменена. Нажмите «Обновить», чтобы повторить."
                    : "Установка не удалась" + (msg != null ? ": " + msg : ""));
            }
        }
    };

    private void showTab(int index) {
        if (index < 0 || index >= NTABS) index = TAB_FULL;
        currentTab = index;
        prefs.edit().putInt("tab", index).apply();
        for (int i = 0; i < NTABS; i++) {
            Page p = pages[i];
            boolean on = i == index;
            p.scroll.setVisibility(on ? View.VISIBLE : View.GONE);
            p.tab.setTextColor(on ? GOLD : DIM);
            p.tab.setTypeface(Typeface.DEFAULT, on ? Typeface.BOLD : Typeface.NORMAL);
            p.tab.setBackgroundColor(on ? 0xFF22262E : 0);
        }
        // the client folder is shared: carry an edit made on the other WoW page over
        String path = prefs.getString("client_path", null);
        for (Page p : pages) if (p.pathKey == null && p.path != null && path != null && !p.path.hasFocus()) p.path.setText(path);
    }

    private void refreshOfflineButtons() {
        OfflineServer srv = OfflineServer.get(this);
        for (Page q : pages) {
            if (q == null || q.offPrep == null) continue;
            q.offPrep.setText(srv.isBusy() && !srv.isRunning() ? "Остановить" : srv.prepared() ? "Подготовить заново" : "Подготовить");
            q.offStop.setEnabled(srv.isRunning() || srv.isBusy());
            q.offStop.setAlpha(srv.isRunning() || srv.isBusy() ? 1f : 0.45f);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
        refreshOffline();
        checkD2Crash();
    }

    @Override
    protected void onPause() {
        Page p = pages[currentTab];
        if (p != null && p.pathKey != null) prefs.edit().putString(p.pathKey, p.path.getText().toString().trim()).apply();
        else if (p != null && p.path != null) prefs.edit().putString("client_path", p.path.getText().toString().trim()).apply();
        super.onPause();
    }

    private void setReady(Page p, boolean ready, String missing) {
        p.status.setText(ready ? "✔ Данные готовы. Можно играть." : missing);
        p.status.setTextColor(ready ? 0xFF8FD18F : GOLD);
        p.play.setEnabled(ready);
        p.play.setAlpha(ready ? 1f : 0.45f);
    }

    /** A game's own folder (Diablo pages): an editable path kept in prefs under key. */
    private LinearLayout folderCard(Page p, String key, String def, String subtitle) {
        LinearLayout c = card("Файлы игры", subtitle);
        p.pathKey = key;
        p.path = new EditText(this);
        p.path.setSingleLine(true);
        p.path.setTextColor(PAPER);
        p.path.setTextSize(14);
        p.path.setText(prefs.getString(key, def));
        p.path.setOnFocusChangeListener((v, focused) -> {
            if (!focused) { prefs.edit().putString(key, p.path.getText().toString().trim()).apply(); refresh(); }
        });
        c.addView(p.path);
        Button browse = button("Обзор…", false);
        browse.setOnClickListener(v -> pickFolder(p, key));
        c.addView(browse, spaced(8));
        return c;
    }

    /** SAF tree picker; converts the common primary/secondary volume ids back to a path. */
    private void pickFolder(Page p, String key) {
        pickPage = p;
        pickKey = key;
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        try {
            startActivityForResult(i, REQ_PICK_FOLDER);
        } catch (Exception e) {
            alert("Выбор папки", "Системный выбор папки недоступен: " + e.getMessage());
        }
    }

    private static String treePath(Uri uri) {
        String id = DocumentsContract.getTreeDocumentId(uri);
        int colon = id.indexOf(':');
        if (colon < 0) return null;
        String volume = id.substring(0, colon), rel = id.substring(colon + 1);
        if ("primary".equals(volume) || "home".equals(volume))
            return new File(Environment.getExternalStorageDirectory(), rel).getAbsolutePath();
        return new File("/storage/" + volume, rel).getAbsolutePath();
    }

    /** English / Russian, kept in prefs under key ("en" / "ru"). */
    private LinearLayout langCard(String key, String subtitle) {
        LinearLayout c = card("Язык", subtitle);
        String[] langs = {"English", "Русский"}, codes = {"en", "ru"};
        android.widget.RadioGroup rg = new android.widget.RadioGroup(this);
        for (int i = 0; i < langs.length; i++) {
            android.widget.RadioButton rb = new android.widget.RadioButton(this);
            rb.setText(langs[i]);
            rb.setTextColor(PAPER);
            rb.setId(View.generateViewId());
            final String code = codes[i];
            rb.setOnClickListener(v -> prefs.edit().putString(key, code).apply());
            rg.addView(rb);
            if (code.equals(prefs.getString(key, "en"))) rb.setChecked(true);
        }
        c.addView(rg);
        return c;
    }

    /** The gamepad cursor's sensitivity (right stick), 0.25..3 x, kept in prefs under key as a float. */
    private LinearLayout padSpeedCard(String key) {
        LinearLayout c = card("Геймпад", "Левый стик — ходьба, правый — курсор. Чувствительность курсора:");
        TextView value = label("", 15, PAPER, false);
        android.widget.SeekBar bar = new android.widget.SeekBar(this);
        bar.setMax(11);  // steps of 0.25: 0.25 .. 3.0
        float now = prefs.getFloat(key, 1f);
        bar.setProgress(Math.round(now / 0.25f) - 1);
        value.setText(String.format(java.util.Locale.ROOT, "× %.2f", now));
        bar.setOnSeekBarChangeListener(new android.widget.SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(android.widget.SeekBar b, int p, boolean user) {
                float v = (p + 1) * 0.25f;
                value.setText(String.format(java.util.Locale.ROOT, "× %.2f", v));
                prefs.edit().putFloat(key, v).apply();
            }
            @Override public void onStartTrackingTouch(android.widget.SeekBar b) {}
            @Override public void onStopTrackingTouch(android.widget.SeekBar b) {}
        });
        c.addView(value);
        c.addView(bar, spaced(6));
        return c;
    }

    /** Opens the visual editor for the D2 stick zone and every on-screen button. */
    private LinearLayout touchEditorCard() {
        LinearLayout c = card("Сенсорное управление", "Зона стика, положение и размер каждой кнопки, прозрачность.");
        Button open = button("Открыть редактор", true);
        open.setOnClickListener(v -> startActivity(new Intent(this, org.d2recomp.TouchSettingsActivity.class)));
        c.addView(open, spaced(10));
        return c;
    }

    /** D2: pick up nearby loot automatically while the hero is idle. */
    private LinearLayout autoPickCard(String key) {
        LinearLayout c = card("Подбор предметов", "Когда герой стоит, лут поднимается сам; во время боя и с открытым меню — нет.");
        CheckBox box = new CheckBox(this);
        box.setText("Подбирать предметы рядом");
        box.setTextColor(PAPER);
        box.setButtonTintList(android.content.res.ColorStateList.valueOf(GOLD));
        box.setChecked(prefs.getBoolean(key, true));
        box.setOnCheckedChangeListener((v, checked) -> prefs.edit().putBoolean(key, checked).apply());
        c.addView(box, spaced(4));
        return c;
    }

    /** Shared-storage path that works for secondary users/profiles, not /storage/emulated/0 hardcoded. */
    private static String defaultGamePath(String name) {
        return new File(Environment.getExternalStorageDirectory(), name).getAbsolutePath();
    }

    private File d1Dir() { return new File(prefs.getString("d1_path", defaultGamePath("Diablo"))); }

    private static boolean hasFile(File dir, String name) {
        return new File(dir, name).isFile() || new File(dir, name.toUpperCase(java.util.Locale.ROOT)).isFile();
    }

    private boolean d1Ready() { return hasFile(d1Dir(), "diabdat.mpq") || hasFile(d1Dir(), "spawn.mpq"); }

    /** DevilutionX's own folder (diablo.ini, saves, the downloaded ru.mpq). */
    private File d1Home() {
        File d = new File(wowRoot(), "d1");
        d.mkdirs();
        return d;
    }

    private void launchD1(boolean hellfire) {
        if (!hasAllFilesAccess()) { requestAllFilesAccess(); return; }
        if (pages[TAB_D1].path != null) prefs.edit().putString("d1_path", pages[TAB_D1].path.getText().toString().trim()).apply();
        boolean ru = "ru".equals(prefs.getString("d1_lang", "en"));
        File ruMpq = new File(d1Home(), "ru.mpq");
        Runnable start = () -> startActivity(new Intent().setClassName(this, "org.devilutionx.D1Activity")
            .putExtra("dir", d1Dir().getAbsolutePath()).putExtra("home", d1Home().getAbsolutePath())
            .putExtra("lang", ru ? "ru_RU" : "en_US").putExtra("hellfire", hellfire));
        if (!ru || ruMpq.isFile()) { start.run(); return; }
        // the Russian text and fonts are DevilutionX's ru.mpq (its Android app downloads the same file)
        AlertDialog wait = new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Русский язык").setMessage("Скачиваю ru.mpq…").setCancelable(false).show();
        new Thread(() -> {
            String err = null;
            File tmp = new File(d1Home(), "ru.mpq.part");
            try {
                java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(
                    "https://github.com/diasurgical/devilutionx-assets/releases/download/v2/ru.mpq").openConnection();
                c.setInstanceFollowRedirects(true);
                c.setConnectTimeout(15000);
                c.setReadTimeout(30000);
                if (c.getResponseCode() != 200) throw new java.io.IOException("HTTP " + c.getResponseCode());
                long total = c.getContentLengthLong(), done = 0;
                try (java.io.InputStream in = c.getInputStream(); java.io.OutputStream out = new java.io.FileOutputStream(tmp)) {
                    byte[] buf = new byte[1 << 16];
                    for (int n; (n = in.read(buf)) > 0; ) {
                        out.write(buf, 0, n);
                        done += n;
                        final long d = done;
                        ui.post(() -> wait.setMessage("Скачиваю ru.mpq… " + (total > 0 ? d * 100 / total + "%" : d / 1048576 + " МБ")));
                    }
                } finally {
                    c.disconnect();
                }
                if (total > 0 && done != total) throw new java.io.IOException("загрузка оборвалась: " + done + " из " + total);
                if (!tmp.renameTo(ruMpq)) err = "не удалось сохранить файл";
            } catch (Exception e) {
                err = e.getMessage();
            }
            tmp.delete();
            final String e = err;
            ui.post(() -> {
                wait.dismiss();
                if (e == null) start.run();
                else alert("Не удалось скачать русский язык", e + "\n\nПроверьте интернет или выберите English.");
            });
        }, "d1-ru").start();
    }

    private File d2Dir() { return new File(prefs.getString("d2_path", defaultGamePath("Diablo2"))); }

    private boolean d2Ready() {
        File d = d2Dir();
        return new File(d, "d2data.mpq").isFile() || new File(d, "D2DATA.MPQ").isFile();
    }

    private void launchD2() {
        if (!hasAllFilesAccess()) { requestAllFilesAccess(); return; }
        if (pages[TAB_D2].path != null) prefs.edit().putString("d2_path", pages[TAB_D2].path.getText().toString().trim()).apply();
        prefs.edit().putBoolean("d2_expect_result", true).apply();
        startActivity(new Intent().setClassName(this, "org.d2recomp.D2Activity")
            .putExtra("dir", d2Dir().getAbsolutePath()).putExtra("lang", prefs.getString("d2_lang", "en"))
            .putExtra("padspeed", prefs.getFloat("d2_padspeed", 1f))
            .putExtra("d2_touch_layout", prefs.getString("d2_touch_layout", ""))
            .putExtra("d2_autopick", prefs.getBoolean("d2_autopick", true)));
    }

    /** The native runtime and D2Activity's Java handler both write the same one-line crash reason. */
    private void checkD2Crash() {
        if (!prefs.getBoolean("d2_expect_result", false)) return;
        prefs.edit().remove("d2_expect_result").apply();
        File f = new File(new File(getExternalFilesDir(null), "d2"), "d2recomp.crash");
        if (!f.isFile()) return;
        StringBuilder reason = new StringBuilder();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(new FileInputStream(f), "UTF-8"))) {
            for (String line; reason.length() < 4000 && (line = r.readLine()) != null; )
                reason.append(line).append('\n');
        } catch (Exception ignored) {
        }
        f.delete();
        if (reason.length() > 0) alert("Diablo II завершился с ошибкой", reason.toString().trim());
    }

    private void refresh() {
        final boolean busy = prepThread != null;
        Page d1 = pages[TAB_D1];
        setReady(d1, d1Ready(), "Нужен DIABDAT.MPQ (с диска или GOG) или демо spawn.mpq: положите его в папку справа.");
        boolean hf = d1Ready() && hasFile(d1Dir(), "hellfire.mpq");
        d1.play2.setEnabled(hf);
        d1.play2.setAlpha(hf ? 1f : 0.45f);
        if (pages[TAB_D2] != null)
            setReady(pages[TAB_D2], d2Ready(), "Нужна установленная Diablo II + LoD 1.13c: скопируйте папку игры на телефон и укажите её справа.");
        boolean full = wowDataReady(), light = pspDataReady();
        setReady(pages[TAB_FULL], !busy && full, "Данные не подготовлены: нажмите «Подготовить» ниже.");
        setReady(pages[TAB_LIGHT], !busy && light, "Данные не подготовлены: нажмите «Подготовить» ниже.");
        int ed = org.openrealm.wc3.LauncherActivity.editions(this);
        Page w3 = pages[TAB_WC3];
        setReady(w3, ed >= 1, "Нужны файлы Warcraft III (War3.mpq, для TFT ещё War3x.mpq и War3xLocal.mpq): "
            + "положите их в /sdcard/Warcraft или импортируйте в «Файлы игры и карты».");
        if (ed == 1) w3.status.setText("✔ Reign of Chaos готова. Для The Frozen Throne нужны War3x.mpq и War3xLocal.mpq.");
        w3.play2.setEnabled(ed == 2);
        w3.play2.setAlpha(ed == 2 ? 1f : 0.45f);
        for (int i = 0; i < 2; i++) {
            Page p = pages[i];
            boolean ready = i == TAB_FULL ? full : light;
            if (busy) {
                boolean mine = p == active;
                p.prepButton.setText(mine ? "Остановить" : "Подготовить");
                p.prepButton.setEnabled(mine);
                p.prepButton.setAlpha(mine ? 1f : 0.45f);
                if (!mine) p.prepStatus.setText("Идёт подготовка другой версии…");
                continue;
            }
            p.prepButton.setText(ready ? "Подготовить заново" : "Подготовить");
            p.prepButton.setEnabled(true);
            p.prepButton.setAlpha(1f);
            p.prepButton.setTextColor(ready ? PAPER : 0xFF1A1408);
            p.prepButton.setBackground(shape(ready ? 0xFF2A2F38 : GOLD, 12, ready ? 0xFF4A4F58 : 0));
            if (!hasAllFilesAccess()) {
                p.prepStatus.setText("Нужен доступ ко всем файлам, чтобы прочитать MPQ из памяти телефона.");
                p.prepStatus.setTextColor(GOLD);
            } else if ("Идёт подготовка другой версии…".contentEquals(p.prepStatus.getText())) {
                p.prepStatus.setText("");
            }
        }
    }

    // ------------------------------------------------------------------ preparation

    private void requestAllFilesAccess() {
        try {
            startActivity(new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                Uri.parse("package:" + getPackageName())));
        } catch (Exception e) {
            startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
        }
    }

    private void alert(String title, String message) {
        new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle(title).setMessage(message).setPositiveButton("OK", null).show();
    }

    /** The folder the player typed: the client folder, or its Data folder. */
    private File[] clientDirs(Page p) {
        String typed = p.path.getText().toString().trim();
        prefs.edit().putString("client_path", typed).apply();
        File f = new File(typed);
        File game = f.getName().equalsIgnoreCase("data") ? f.getParentFile() : f;
        File data = f.getName().equalsIgnoreCase("data") ? f : new File(f, "Data");
        return new File[] {game, data};
    }

    private void onPrepare(Page page, boolean light) {
        if (prepThread != null) {
            if (page != active) return;
            new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setMessage("Остановить подготовку? Готовые части сохранятся, повторный запуск продолжит.")
                .setPositiveButton("Остановить", (d, w) -> stopPreparation())
                .setNegativeButton("Продолжить", null).show();
            return;
        }
        if (!hasAllFilesAccess()) { requestAllFilesAccess(); return; }
        File[] dirs = clientDirs(page);
        final File game = dirs[0], data = dirs[1];
        File[] archives = data.listFiles((dir, name) -> name.toLowerCase().endsWith(".mpq"));
        if (archives == null || archives.length == 0) {
            alert("MPQ не найдены", "В папке " + data + " нет файлов .MPQ. Скопируйте клиент WoW 3.3.5a "
                + "в память телефона (например, /sdcard/wow с Wow.exe и папкой Data) и укажите путь к нему.");
            return;
        }
        if (light) {
            File[] exes = game == null ? null : game.listFiles((dir, name) -> name.toLowerCase().endsWith(".exe"));
            if (exes == null || exes.length == 0) {
                alert("Нет Wow.exe", "Для лёгкой версии нужен Wow.exe рядом с папкой Data (в " + game + "): "
                    + "по нему определяется версия клиента. Скопируйте его из папки игры.");
                return;
            }
        }
        long need = light ? 34L : 20L;
        File out = light ? com.wowee.psp.PspActivity.root(this) : wowRoot();
        String shortVolume = null;
        for (File probe : new File[] { wowRoot(), out }) {
            long free = probe.getUsableSpace() / 1073741824L;
            if (free < need) { shortVolume = probe.getPath() + " (" + free + " ГБ)"; break; }
        }
        ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
        ActivityManager am = (ActivityManager) getSystemService(ACTIVITY_SERVICE);
        if (am != null) am.getMemoryInfo(mi);
        boolean lowRam = mi.lowMemory || mi.availMem < 3L * 1073741824L;
        if (shortVolume != null || (light && lowRam)) {
            StringBuilder msg = new StringBuilder();
            if (shortVolume != null) msg.append("Свободно ").append(shortVolume)
                .append(" — нужно около ").append(need).append(" ГБ.");
            if (light && lowRam) msg.append(msg.length() > 0 ? "\n" : "")
                .append("Мало свободной памяти: подготовка может прерваться, но продолжится с места.");
            new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle("Мало ресурсов")
                .setMessage(msg.toString())
                .setPositiveButton("Всё равно", (d, w) -> startPreparation(page, light, game, data))
                .setNegativeButton("Отмена", null).show();
            return;
        }
        startPreparation(page, light, game, data);
    }

    private void stopPreparation() {
        stopRequested = true;
        Process p = extractor;
        if (p != null) p.destroy();
        // Kiln's converters are its children: they do not end with it.
        try { Runtime.getRuntime().exec(new String[] {"pkill", "-f", "libkiln_"}); } catch (Exception ignored) { }
    }

    private void post(String status, String log, int permille) {
        final Page p = active;
        if (p == null) return;
        ui.post(() -> {
            if (status != null) p.prepStatus.setText(status);
            if (log != null) p.prepLog.setText(log);
            if (permille < 0) p.progress.setIndeterminate(true);
            else { p.progress.setIndeterminate(false); p.progress.setProgress(permille); }
        });
    }

    private void startPreparation(Page page, boolean light, File game, File data) {
        if (prepThread != null && prepThread.isAlive()) {
            alert("Подготовка уже идёт", "Дождитесь окончания или нажмите «Стоп».");
            return;
        }
        stopRequested = false;
        active = page;
        page.progress.setVisibility(View.VISIBLE);
        page.progress.setIndeterminate(true);
        page.prepStatus.setTextColor(PAPER);
        Thread t = new Thread(() -> {
            String error;
            try {
                error = light ? runKiln(game, "Лёгкая версия: подготовка")
                              : runWoweeExtract(data, "Полная версия: распаковка MPQ");
            } catch (Exception e) {
                error = e.toString();
            }
            final String err = stopRequested ? "Остановлено. Нажмите «Подготовить», чтобы продолжить." : error;
            extractor = null;
            prepThread = null;
            ui.post(() -> {
                page.progress.setVisibility(View.GONE);
                page.prepStatus.setText(err == null ? "✔ Готово." : err);
                page.prepStatus.setTextColor(err == null ? 0xFF8FD18F : GOLD);
                active = null;
                refresh();
            });
        }, "prepare");
        prepThread = t;
        refresh();
        t.start();
    }

    /** Runs a child process, feeding each output line to `lines`; returns its exit code. */
    private interface LineSink { void line(String s); }

    private int runProcess(ProcessBuilder pb, LineSink lines) throws Exception {
        pb.redirectErrorStream(true);
        Process p = pb.start();
        extractor = p;
        BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()));
        StringBuilder chunk = new StringBuilder();
        int ch;
        while ((ch = r.read()) != -1) {
            if (ch == '\r' || ch == '\n') {
                String line = chunk.toString().trim();
                chunk.setLength(0);
                if (!line.isEmpty()) lines.line(line);
            } else {
                chunk.append((char) ch);
            }
        }
        int rc = p.waitFor();
        extractor = null;
        return rc;
    }

    // ---- the full version: WoWee's asset extractor (MPQ -> loose files)
    private String runWoweeExtract(File mpq, String title) throws Exception {
        File exe = new File(getApplicationInfo().nativeLibraryDir, "libwowee_extract.so");
        File out = wowData();
        out.mkdirs();
        File[] exps = new File(out, "expansions").listFiles();
        if (exps != null) for (File e : exps) new File(e, ".extract_complete").delete();
        post(title, "", -1);
        final String[] last = {""};
        final int[] failed = {-1}, skipped = {-1};
        ProcessBuilder pb = new ProcessBuilder(exe.getAbsolutePath(), "--mpq-dir", mpq.getAbsolutePath(),
            "--output", out.getAbsolutePath(), "--expansion-subdir");
        pb.directory(wowRoot());
        File log = new File(wowRoot(), "logs/full-extract-" +
            new java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US).format(new java.util.Date()) + ".log");
        log.getParentFile().mkdirs();
        int rc;
        try (java.io.BufferedWriter bw = new java.io.BufferedWriter(new java.io.FileWriter(log))) {
            rc = runProcess(pb, line -> {
                last[0] = line;
                try { bw.write(line); bw.newLine(); } catch (Exception ignored) { }
                Matcher m = PROGRESS.matcher(line);
                if (m.find()) {
                    long done = Long.parseLong(m.group(1)), total = Long.parseLong(m.group(2));
                    post(null, String.format("%,d из %,d файлов", done, total), (int) (total > 0 ? done * 1000 / total : 0));
                }
                Matcher s = EXTRACT_SUMMARY.matcher(line);
                if (s.find()) {
                    skipped[0] = Integer.parseInt(s.group(4));
                    failed[0] = Integer.parseInt(s.group(5));
                }
            });
        }
        if (rc != 0) return "Распаковка не удалась (код " + rc + "): " + last[0];
        if (failed[0] > 0)
            return "Распаковка завершилась с ошибками: пропущено " + skipped[0]
                + ", не удалось " + failed[0] + " (см. " + log + ")";
        File[] done = new File(out, "expansions").listFiles();
        if (done != null) for (File e : done)
            if (new File(e, "manifest.json").isFile()) new File(e, ".extract_complete").createNewFile();
        return null;
    }

    // ---- the light version: Kiln (MPQ -> the PSP port's packs), run on the phone
    private static final String[] KILN_TOOLS = {"psp_audio_conv", "psp_char_conv", "psp_creature_conv",
        "psp_dbc_conv", "psp_emblem_conv", "psp_framexml_conv", "psp_glue_scene_conv", "psp_item_conv",
        "psp_light_conv", "psp_minimap_conv", "psp_model_conv", "psp_mpq_extract", "psp_sound_conv",
        "psp_spellfx_conv", "psp_terrain_conv"};

    /** files/kiln: Kiln and its Python unpacked from the APK (again after an update). */
    private File kilnHome() throws Exception {
        File home = new File(getFilesDir(), "kiln");
        File stamp = new File(home, ".unpacked");
        long installed = getPackageManager().getPackageInfo(getPackageName(), 0).lastUpdateTime;
        if (!stamp.isFile() || stamp.lastModified() < installed) {
            post(null, "Распаковка инструментов…", -1);
            OfflineServer.deleteTree(home);
            home.mkdirs();
            byte[] buf = new byte[1 << 16];
            try (ZipInputStream z = new ZipInputStream(getAssets().open("kiln-runtime.zip"))) {
                ZipEntry e;
                while ((e = z.getNextEntry()) != null) {
                    File f = new File(home, e.getName());
                    if (!f.getCanonicalPath().startsWith(home.getCanonicalPath() + File.separator)) continue;
                    if (e.isDirectory()) { f.mkdirs(); continue; }
                    f.getParentFile().mkdirs();
                    try (OutputStream o = new FileOutputStream(f)) {
                        int k;
                        while ((k = z.read(buf)) > 0) o.write(buf, 0, k);
                    }
                }
            }
            // the converters, by the names Kiln calls them (--tools): links to the APK's executables
            File bin = new File(home, "bin");
            bin.mkdirs();
            String lib = getApplicationInfo().nativeLibraryDir;
            for (String t : KILN_TOOLS) android.system.Os.symlink(lib + "/libkiln_" + t + ".so", new File(bin, t).getPath());
            android.system.Os.symlink(lib + "/libkilnpython.so", new File(bin, "python").getPath());
            stamp.createNewFile();
        }
        return home;
    }

    /** The one locale to bake: the phone's language when that archive is present, else English.
     *  Kiln otherwise converts every locale it finds (11 x ~8 GB of working files). */
    private String kilnPreferredLocale(File game) {
        String language = java.util.Locale.getDefault().getLanguage();
        String wanted = ("ru".equals(language) || "uk".equals(language)) ? "ruRU" : "enUS";
        File[] dirs = new File(game, "Data").listFiles();
        if (dirs == null) return null;
        for (String loc : new String[] {wanted, "enUS", "enGB", "ruRU"}) {
            for (File d : dirs) {
                if (d == null || !d.isDirectory() || !d.getName().equalsIgnoreCase(loc)) continue;
                File[] files = d.listFiles();
                if (files == null) continue;
                for (File f : files)
                    if (f.getName().equalsIgnoreCase("locale-" + loc + ".MPQ")) return loc;
            }
        }
        return null;
    }

    private static void addFailure(String msg, String[] err, String[] last, List<String> failures) {
        if (msg == null || msg.isEmpty()) return;
        err[0] = msg;
        last[0] = msg;
        if (!failures.contains(msg)) failures.add(msg);
    }

    private static void addFailureNames(JSONArray names, List<String> failures) {
        if (names == null) return;
        for (int i = 0; i < names.length(); ++i) {
            String s = names.optString(i);
            if (!s.isEmpty() && !failures.contains(s)) failures.add(s);
        }
    }

    private String runKiln(File game, String title) throws Exception {
        post(title, "", -1);
        File home = kilnHome();
        File out = com.wowee.psp.PspActivity.root(this);
        out.mkdirs();
        new File(out, "data/.prepared").delete();
        /* Delete an unfenced model pak: Kiln's manifest then sees its output
         * missing and re-bakes just that step with the current converter. */
        for (String pak : new String[] {"creatures.pak", "items.pak"}) {
            File f = new File(out, "data/" + pak);
            if (f.isFile() && !Boolean.TRUE.equals(pakHasFence(f))) f.delete();
        }
        // Keep out/work: Kiln's manifest and extracted-prefix cache are what make a retry resume
        // instead of unpacking the client all over again. It is removed only after a successful run.
        String lib = getApplicationInfo().nativeLibraryDir;
        String py = home + "/py";
        ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
        ActivityManager am = (ActivityManager) getSystemService(ACTIVITY_SERVICE);
        if (am != null) am.getMemoryInfo(mi);
        long availMb = mi.availMem / 1048576L;
        int byCpu = Math.max(1, Runtime.getRuntime().availableProcessors() - 2);
        int byRam = Math.max(1, (int) ((availMb - 1024L) / 2048L));  // ~2 GB per worker + 1 GB for the system
        int jobs = Math.max(1, Math.min(6, Math.min(byCpu, byRam)));
        List<String> cmd = new ArrayList<>();
        cmd.add(lib + "/libkilnpython.so");
        cmd.add("kiln.py");
        cmd.add("--game"); cmd.add(game.getAbsolutePath());
        cmd.add("--out"); cmd.add(out.getAbsolutePath());
        cmd.add("--locales"); cmd.add("none");             // one language, not all 11
        String loc = kilnPreferredLocale(game);
        if (loc != null) { cmd.add("--locale"); cmd.add(loc); }
        cmd.add("--fast-models");                          // no multi-day accuracy oracle on the phone
        cmd.add("--tools"); cmd.add(home + "/bin");
        cmd.add("--python"); cmd.add(home + "/bin/python");
        cmd.add("--jobs"); cmd.add(String.valueOf(jobs));
        cmd.add("--json");
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.directory(new File(home, "kiln"));
        java.util.Map<String, String> env = pb.environment();
        env.put("LD_LIBRARY_PATH", py + "/site-packages/chaquopy/lib:" + lib);
        env.put("PYTHONHOME", py);
        env.put("PYTHONPATH", py + "/stdlib.zip:" + py + "/lib-dynload:" + py + "/site-packages");
        env.put("PYTHONDONTWRITEBYTECODE", "1");
        env.put("PYTHONUNBUFFERED", "1");
        env.put("TMPDIR", getCacheDir().getAbsolutePath());
        env.put("HOME", home.getAbsolutePath());
        env.put("KILN_MINIMAP_TILE", availMb < 4096L ? "128" : "256");
        final int[] steps = {0, 0}, phase = {0, 0};
        final String[] last = {""}, current = {""}, err = {""};
        final List<String> failures = new ArrayList<>();
        int rc = runProcess(pb, line -> {
            try {
                // Converters report fine-grained progress as "KILN_PROGRESS {...}" on stderr.
                String text = line.startsWith("KILN_PROGRESS ")
                    ? line.substring("KILN_PROGRESS ".length()) : line;
                JSONObject o = new JSONObject(text);
                String ev = o.optString("event");
                if ("plan".equals(ev) && o.optJSONArray("steps") != null) {
                    steps[1] = Math.max(steps[1], o.getJSONArray("steps").length());
                } else if ("step".equals(ev)) {
                    phase[0] = 0; phase[1] = 0;  // a new step invalidates the previous phase's counter
                    String st = o.optString("state");
                    steps[1] = Math.max(steps[1], o.optInt("total", steps[1]));
                    if ("start".equals(st)) current[0] = o.optString("title", o.optString("name"));
                    else {
                        ++steps[0];
                        if ("failed".equals(st) || "blocked".equals(st))
                            addFailure("не удался шаг " + o.optString("name"), err, last, failures);
                    }
                } else if ("phase".equals(ev)) {
                    String ph = o.optString("phase"), st = o.optString("state");
                    if ("end".equals(st)) { phase[0] = 0; phase[1] = 0; }
                    if ("extract".equals(ph) && "start".equals(st)) current[0] = "распаковка MPQ";
                    else if ("png".equals(ph) && "start".equals(st)) current[0] = "текстуры интерфейса";
                } else if ("done".equals(ev)) {
                    addFailureNames(o.optJSONArray("failed"), failures);
                    addFailureNames(o.optJSONArray("blocked"), failures);
                } else if (o.has("phase") && o.has("completed") && o.has("total")) {
                    // Long phases used to look frozen: show their own counter instead of "step N".
                    phase[0] = o.optInt("completed");
                    phase[1] = o.optInt("total");
                    if (phase[1] > 0) current[0] = "модели".equals(o.optString("phase")) ? "модели" : "текстуры";
                } else if ("log".equals(ev)) {
                    last[0] = o.optString("text", last[0]);
                } else if ("error".equals(ev)) {
                    addFailure(o.optString("message", line), err, last, failures);
                }
                int total = Math.max(steps[1], steps[0] + 1);
                boolean havePhase = phase[1] > 0;
                String progressText = havePhase
                    ? current[0] + ": " + phase[0] + " из " + phase[1]
                    : "Готово шагов: " + steps[0] + " из ~" + total;
                if (!havePhase && !current[0].isEmpty()) progressText += "\nСейчас: " + current[0];
                post(null, progressText,
                    havePhase ? phase[0] * 1000 / phase[1] : steps[1] > 0 ? steps[0] * 1000 / total : -1);
            } catch (Exception notJson) {
                last[0] = line;
            }
        });
        if (rc != 0) {
            String why = err[0].isEmpty() ? last[0] : err[0];
            String low = why.toLowerCase(java.util.Locale.ROOT);
            String tail = failures.isEmpty() ? "" : "\nНе удалось: " + android.text.TextUtils.join(", ", failures);
            String details = "\nПодробности: " + out + "/logs/kiln.log";
            if (rc == 137 || low.contains("bad_alloc") || low.contains("cannot allocate memory")
                || low.contains("out of memory") || low.contains("memoryerror"))
                return "Не хватило памяти (код " + rc + "): " + why
                    + "\nЗакройте другие приложения — подготовка продолжится с места." + tail + details;
            if (low.contains("no space left") || low.contains("enospc"))
                return "Не хватило места (код " + rc + ") на " + out + ": " + why
                    + "\nОсвободите место — подготовка продолжится с места." + tail + details;
            return "Подготовка лёгкой версии не удалась (код " + rc + "): " + why + tail + details;
        }
        // the extracted client files were Kiln's working copy only
        post(null, "Удаление временных файлов…", -1);
        OfflineServer.deleteTree(new File(out, "work"));
        File cfg = new File(out, "wowee.cfg");
        if (!cfg.isFile()) {
            try (InputStream in = getAssets().open("psp-wowee.cfg"); OutputStream o = new FileOutputStream(cfg)) {
                byte[] b = new byte[8192];
                int k;
                while ((k = in.read(b)) > 0) o.write(b, 0, k);
            }
        }
        new File(out, "data/.prepared").createNewFile();
        return null;
    }

    // ------------------------------------------------------------------ launch

    /**
     * Phone settings, written once before the first launch (the player can change them in
     * the game later). WoWee's defaults are a desktop's: native resolution, 1900 yd view,
     * shadows, MSAA, refraction - hundreds of ms per frame on a Mali-G57.
     */
    private static final String[][] MOBILE_PROFILE = {
        {"upscaling_mode", "1"}, {"fsr", "1"}, {"fsr_quality", "2"}, {"fsr_sharpness", "1.2"},
        {"antialiasing", "0"}, {"fxaa", "0"},
        {"view_distance", "700"},
        {"shadows", "0"}, {"shadow_distance", "80"},
        {"light_shafts", "0"}, {"sun_shafts", "0"}, {"lens_flare", "0"}, {"sharp_stars", "0"},
        {"water_refraction", "0"}, {"normal_mapping", "0"}, {"pom", "0"},
        {"ground_clutter_density", "0"}, {"grass_enabled", "0"},
        {"particle_density", "50"}, {"weather_detail", "1"}, {"environment_detail", "100"},
        {"texture_filtering", "2"}, {"ray_traced_lighting", "0"},
        {"frame_cap", "1"}, {"vsync", "1"},
    };
    private static final String PROFILE_MARKER = ".mobile_profile_v1";
    /** Re-applied once over whatever a preset left: the GPU cannot fill 2460x1080. */
    private static final String[][] MOBILE_PROFILE_V2 = {
        {"upscaling_mode", "1"}, {"fsr", "1"}, {"fsr_quality", "2"}, {"fsr_sharpness", "1.2"},
        {"antialiasing", "0"}, {"shadows", "0"},
    };
    private static final String PROFILE_MARKER_V2 = ".mobile_profile_v2";
    /** v3: the old profile hid environment detail at 50%, which made M2/doodads pop in at ~200 yd. */
    private static final String[][] MOBILE_PROFILE_V3 = {
        {"environment_detail", "100"},
    };
    private static final String PROFILE_MARKER_V3 = ".mobile_profile_v3";

    private void applyMobileProfileOnce() {
        File config = new File(wowRoot(), "config");
        File marker = new File(config, PROFILE_MARKER);
        String[][] profile = MOBILE_PROFILE;
        if (marker.exists()) {
            marker = new File(config, PROFILE_MARKER_V2);
            profile = MOBILE_PROFILE_V2;
            if (marker.exists()) {
                marker = new File(config, PROFILE_MARKER_V3);
                profile = MOBILE_PROFILE_V3;
                if (marker.exists()) return;
            }
        }
        // The client rewrites settings.cfg when it exits: never edit it under a live ":wow".
        android.app.ActivityManager am = (android.app.ActivityManager) getSystemService(ACTIVITY_SERVICE);
        if (am != null && am.getRunningAppProcesses() != null) {
            for (android.app.ActivityManager.RunningAppProcessInfo pi : am.getRunningAppProcesses())
                if (pi.processName.endsWith(":wow")) return;
        }
        config.mkdirs();
        File settings = new File(config, "settings.cfg");
        java.util.LinkedHashMap<String, String> values = new java.util.LinkedHashMap<>();
        try (BufferedReader r = new BufferedReader(new java.io.FileReader(settings))) {
            String line;
            while ((line = r.readLine()) != null) {
                int eq = line.indexOf('=');
                if (eq > 0) values.put(line.substring(0, eq), line.substring(eq + 1));
            }
        } catch (Exception ignored) {
            // no settings yet: the client fills in every other key with its defaults
        }
        for (String[] kv : profile) values.put(kv[0], kv[1]);
        if (profile == MOBILE_PROFILE) {
            new File(config, PROFILE_MARKER_V2).delete();
            new File(config, PROFILE_MARKER_V3).delete();
        }
        try (java.io.FileWriter w = new java.io.FileWriter(settings)) {
            for (java.util.Map.Entry<String, String> e : values.entrySet())
                w.write(e.getKey() + "=" + e.getValue() + "\n");
            marker.createNewFile();
        } catch (Exception e) {
            android.util.Log.w("WarcraftHub", "could not write the phone graphics profile", e);
        }
    }

    private void launchWow() {
        if (!wowDataReady()) return;
        applyMobileProfileOnce();
        startActivity(new Intent().setClassName(this, "com.wowee.client.WoweeActivity"));
    }

    @Override
    protected void onDestroy() {
        Process p = extractor;
        if (p != null) p.destroy();
        try { unregisterReceiver(installStatus); } catch (Exception ignored) { }
        super.onDestroy();
    }
}
