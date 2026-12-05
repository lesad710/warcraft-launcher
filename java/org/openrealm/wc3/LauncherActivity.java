package org.openrealm.wc3;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.Settings;
import android.content.pm.PackageManager;
import android.provider.OpenableColumns;
import android.util.Log;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.ScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.IOException;
import java.util.ArrayList;

/** Platform launcher: imports local archives before creating the SDL/game process. */
public class LauncherActivity extends Activity {
    static { System.loadLibrary("mpqcheck"); }
    static native boolean checkArchive(String path);
    private TextView status;
    private Button choose, roc, tft, importMaps, manageMaps, storage;
    private boolean busy;

    /* With "All files access" the game data lives in a user-visible folder,
     * /sdcard/Warcraft, where archives and maps can be dropped by any file
     * manager or over USB. Without it the app-private files/data is used. */
    private boolean sharedStorageGranted() {
        if (Build.VERSION.SDK_INT >= 30) return Environment.isExternalStorageManager();
        return checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED;
    }

    /** For the hub: 0 no game files, 1 Reign of Chaos, 2 both editions. */
    public static int editions(android.content.Context c) {
        boolean shared = Build.VERSION.SDK_INT >= 30 ? Environment.isExternalStorageManager()
            : c.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED;
        File dir = new File(Environment.getExternalStorageDirectory(), "Warcraft");
        if (!shared || !dir.isDirectory()) dir = new File(c.getFilesDir(), "data");
        if (!hasArchive(dir, "war3.mpq")) return 0;
        return hasArchive(dir, "war3x.mpq") && hasArchive(dir, "war3xlocal.mpq") ? 2 : 1;
    }

    private File privateDataDirectory() { return new File(getFilesDir(), "data"); }

    private File sharedDataDirectory() { return new File(Environment.getExternalStorageDirectory(), "Warcraft"); }

    private File dataDirectory() {
        if (sharedStorageGranted()) {
            File shared = sharedDataDirectory();
            if (shared.isDirectory() || shared.mkdirs()) return shared;
        }
        return privateDataDirectory();
    }

    /* Users copy archives by hand into the shared folder, so accept any case (War3.mpq, WAR3.MPQ). */
    private static boolean hasArchive(File directory, String lowerName) {
        String[] names = directory.list();
        if (names != null) for (String name : names)
            if (name.equalsIgnoreCase(lowerName) && new File(directory, name).isFile()) return true;
        return false;
    }

    private void requestSharedStorage() {
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                Intent intent = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    Uri.parse("package:" + getPackageName()));
                startActivity(intent);
            } else {
                requestPermissions(new String[] { android.Manifest.permission.WRITE_EXTERNAL_STORAGE,
                    android.Manifest.permission.READ_EXTERNAL_STORAGE }, 3);
            }
        } catch (Exception error) {
            startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
        }
    }

    private static boolean sameContents(File a, File b) throws IOException {
        if (a.length() != b.length()) return false;
        final java.security.MessageDigest da, db;
        try {
            da = java.security.MessageDigest.getInstance("SHA-256");
            db = java.security.MessageDigest.getInstance("SHA-256");
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IOException(e);
        }
        byte[] buffer = new byte[1 << 20];
        try (InputStream ia = new java.io.FileInputStream(a); InputStream ib = new java.io.FileInputStream(b)) {
            int n;
            while ((n = ia.read(buffer)) != -1) da.update(buffer, 0, n);
            while ((n = ib.read(buffer)) != -1) db.update(buffer, 0, n);
        }
        return java.security.MessageDigest.isEqual(da.digest(), db.digest());
    }

    /** Moves each private file only after the shared copy is complete and verified. */
    private static void moveTree(File source, File target) throws IOException {
        if (source.isDirectory()) {
            if (!target.isDirectory() && !target.mkdirs()) throw new IOException("Cannot create " + target);
            String[] children = source.list();
            if (children != null) for (String child : children) moveTree(new File(source, child), new File(target, child));
            String[] left = source.list();
            if (left != null && left.length == 0) source.delete();
            return;
        }
        if (target.exists()) {
            if (!sameContents(source, target)) {
                throw new IOException("Destination exists and differs: " + target);
            }
            if (!source.delete()) throw new IOException("Cannot remove verified source " + source);
            return;
        }
        File temp = new File(target.getPath() + ".part");
        try (InputStream input = new java.io.FileInputStream(source); FileOutputStream output = new FileOutputStream(temp)) {
            byte[] buffer = new byte[1 << 20];
            int count;
            while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
            output.getFD().sync();
        }
        if (!temp.renameTo(target)) throw new IOException("Cannot install " + target);
        if (!sameContents(source, target)) throw new IOException("Copied file differs: " + target);
        if (!source.delete()) throw new IOException("Cannot remove verified source " + source);
    }

    private static void deleteTree(File file) {
        File[] children = file.listFiles();
        if (children != null) for (File child : children) deleteTree(child);
        file.delete();
    }

    /* Move archives/maps imported before the permission was granted into /sdcard/Warcraft. */
    private void migrateToSharedStorage() {
        final File source = privateDataDirectory();
        String[] existing = source.list();
        if (busy || !sharedStorageGranted() || existing == null || existing.length == 0) return;
        busy = true;
        updateStatus();
        status.setText("Перенос файлов игры в /sdcard/Warcraft…");
        new Thread(() -> {
            try {
                moveTree(source, sharedDataDirectory());
                runOnUiThread(() -> { busy = false; updateStatus(); });
            } catch (Exception error) { runOnUiThread(() -> failed(error)); }
        }, "Data migration").start();
    }

    @Override protected void onResume() {
        super.onResume();
        if (status == null) return;
        updateStatus();
        migrateToSharedStorage();
    }

    @Override public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        updateStatus();
        migrateToSharedStorage();
    }

    private static final int GOLD = 0xFFC8A04B, INK = 0xFF15181E, PAPER = 0xFFF2E6C9, MUTED = 0xFF9AA0AA;

    private int dp(float value) { return Math.round(value * getResources().getDisplayMetrics().density); }

    private GradientDrawable shape(int color, float radius, int strokeColor) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(color);
        drawable.setCornerRadius(dp(radius));
        if (strokeColor != 0) drawable.setStroke(dp(1.5f), strokeColor);
        return drawable;
    }

    private Button actionButton(String label, boolean primary) {
        Button button = new Button(this);
        button.setText(label);
        button.setAllCaps(false);
        button.setTextSize(17);
        button.setTypeface(Typeface.DEFAULT_BOLD);
        button.setTextColor(primary ? INK : PAPER);
        StateListDrawable states = new StateListDrawable();
        states.addState(new int[] { -android.R.attr.state_enabled }, shape(0xFF2A2D33, 12, 0));
        states.addState(new int[] { android.R.attr.state_pressed }, shape(primary ? 0xFFE0BC66 : 0xFF353B46, 12, GOLD));
        states.addState(new int[] {}, shape(primary ? GOLD : 0xFF242932, 12, primary ? 0 : 0xFF4A4F59));
        button.setBackground(states);
        button.setStateListAnimator(null);
        button.setPadding(dp(20), dp(14), dp(20), dp(14));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT);
        params.topMargin = dp(12);
        button.setLayoutParams(params);
        return button;
    }

    private TextView label(String value, float size, int color, boolean bold) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(color);
        if (bold) view.setTypeface(Typeface.DEFAULT_BOLD);
        return view;
    }

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().setStatusBarColor(0xFF0E1013);
        getWindow().setNavigationBarColor(0xFF0E1013);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.HORIZONTAL);
        root.setGravity(Gravity.CENTER_VERTICAL);
        root.setPadding(dp(40), dp(24), dp(40), dp(24));
        GradientDrawable background = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
            new int[] { 0xFF1B1F27, 0xFF0E1013 });
        root.setBackground(background);

        LinearLayout info = new LinearLayout(this);
        info.setOrientation(LinearLayout.VERTICAL);
        info.setPadding(0, 0, dp(32), 0);
        info.addView(label("OpenRealm", 15, GOLD, true));
        TextView title = label("Warcraft III", 38, PAPER, true);
        title.setPadding(0, dp(2), 0, dp(14));
        info.addView(title);
        status = label("", 15, MUTED, false);
        status.setLineSpacing(dp(3), 1f);
        status.setPadding(dp(16), dp(14), dp(16), dp(14));
        status.setBackground(shape(0xCC1A1E25, 12, 0xFF2E333C));
        info.addView(status);
        TextView hint = label("В игре: кнопка с шестерёнкой справа вверху открывает настройку экранных кнопок — "
            + "их можно добавлять, удалять, перетаскивать и назначать любые клавиши.\n"
            + "Тап по своему юниту — выделить, по земле или врагу — приказ, удержание — рамка, свайп — камера, "
            + "щипок — зум. Кнопки 1–3 — отряды (долгое нажатие перезаписывает), «Назад» — Esc.",
            13, MUTED, false);
        hint.setPadding(0, dp(14), 0, 0);
        hint.setLineSpacing(dp(2), 1f);
        info.addView(hint);
        root.addView(info, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.3f));

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.VERTICAL);
        roc = actionButton("Играть: Reign of Chaos", true);
        roc.setOnClickListener(view -> startGame(false));
        actions.addView(roc);
        tft = actionButton("Играть: The Frozen Throne", true);
        tft.setOnClickListener(view -> startGame(true));
        actions.addView(tft);
        choose = actionButton("Импортировать файлы игры (MPQ)", false);
        choose.setOnClickListener(view -> {
            Intent picker = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            picker.setType("*/*");
            picker.addCategory(Intent.CATEGORY_OPENABLE);
            picker.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            startActivityForResult(picker, 1);
        });
        actions.addView(choose);
        storage = actionButton("Хранить файлы в /sdcard/Warcraft", false);
        storage.setOnClickListener(view -> requestSharedStorage());
        actions.addView(storage);
        importMaps = actionButton("Импортировать карты (.w3m / .w3x)", false);
        importMaps.setOnClickListener(view -> {
            Intent picker = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            picker.setType("*/*");
            picker.addCategory(Intent.CATEGORY_OPENABLE);
            picker.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            startActivityForResult(picker, 2);
        });
        actions.addView(importMaps);
        manageMaps = actionButton("Мои карты", false);
        manageMaps.setOnClickListener(view -> showMaps());
        actions.addView(manageMaps);
        root.addView(actions, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackground(background);
        scroll.addView(root);
        setContentView(scroll);
        updateStatus();
        if (getIntent().getBooleanExtra("play", false) && roc.isEnabled()) {
            getIntent().removeExtra("play");
            startGame(getIntent().getBooleanExtra("tft", false));
        }
    }

    private void updateStatus() {
        File data = dataDirectory();
        boolean shared = sharedStorageGranted();
        boolean base = hasArchive(data, "war3.mpq");
        boolean x = hasArchive(data, "war3x.mpq"), xLocal = hasArchive(data, "war3xlocal.mpq");
        /* The Frozen Throne menu, skins and strings live in War3xLocal.mpq; with
         * War3x.mpq alone the game silently falls back to Reign of Chaos. */
        boolean expansion = base && x && xLocal;
        String where = shared ? "Папка игры: /sdcard/Warcraft" : "Файлы хранятся во внутренней памяти приложения.";
        String tftNote;
        if (expansion) tftNote = "Доступны обе кампании.";
        else if (x || xLocal) tftNote = "Для The Frozen Throne не хватает: " + (x ? "" : "War3x.mpq ") + (xLocal ? "" : "War3xLocal.mpq");
        else tftNote = "Для The Frozen Throne нужны War3x.mpq и War3xLocal.mpq.";
        status.setText(base
            ? "Установлено: War3.mpq" + (x ? ", War3x.mpq" : "") + (xLocal ? ", War3xLocal.mpq" : "")
                + (hasArchive(data, "war3patch.mpq") ? ", War3Patch.mpq" : "") + ".\n" + tftNote + "\n" + where
            : "Нужны файлы оригинальной Warcraft III: War3.mpq, а для The Frozen Throne ещё War3x.mpq и War3xLocal.mpq. "
                + (shared ? "Положите их в /sdcard/Warcraft или нажмите «Импортировать файлы игры»."
                          : "Нажмите «Импортировать файлы игры» или разрешите хранить их в /sdcard/Warcraft.")
                + " Игровые данные в приложение не входят.");
        storage.setVisibility(shared ? View.GONE : View.VISIBLE);
        choose.setEnabled(!busy);
        importMaps.setEnabled(!busy);
        manageMaps.setEnabled(!busy);
        int maps = listMaps().size();
        manageMaps.setText(maps > 0 ? "Мои карты (" + maps + ")" : "Мои карты");
        roc.setEnabled(base && !busy);
        tft.setEnabled(base && expansion && !busy);
    }

    private void failed(Exception error) {
        Log.e("OpenRealm", "Import/startup failed", error);
        busy = false;
        updateStatus();
        new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert).setTitle("Не удалось подготовить игру").setMessage(error.getMessage())
            .setPositiveButton("OK", null).show();
    }

    @Override protected void onActivityResult(int request, int result, Intent intent) {
        super.onActivityResult(request, result, intent);
        if (request == 2 && result == RESULT_OK && intent != null) { importMapFiles(intent); return; }
        if (request != 1 || result != RESULT_OK || intent == null) return;
        ArrayList<Uri> uris = new ArrayList<>();
        if (intent.getClipData() != null) {
            for (int i = 0; i < intent.getClipData().getItemCount(); i++) uris.add(intent.getClipData().getItemAt(i).getUri());
        } else if (intent.getData() != null) uris.add(intent.getData());
        busy = true;
        updateStatus();
        new Thread(() -> {
            try {
                for (Uri uri : uris) {
                    String name;
                    long size = -1;
                    try (Cursor cursor = getContentResolver().query(uri,
                            new String[] { OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE }, null, null, null)) {
                        if (cursor == null || !cursor.moveToFirst()) throw new IOException("Cannot read selected file metadata");
                        name = ArchiveStore.archiveName(cursor.getString(0));
                        if (!cursor.isNull(1)) size = cursor.getLong(1);
                    }
                    final String current = name;
                    runOnUiThread(() -> status.setText("Импорт " + current + "…"));
                    ArchiveStore.copy(dataDirectory(), name, getContentResolver().openInputStream(uri), size,
                        LauncherActivity::checkArchive);
                    Log.i("OpenRealm", "Imported " + name);
                }
                runOnUiThread(() -> { busy = false; updateStatus(); });
            } catch (Exception error) { runOnUiThread(() -> failed(error)); }
        }, "MPQ import").start();
    }

    /* Assets stay separate from retail data and are refreshed from this APK before each launch. */
    static void installAssets(Context context, String path) throws IOException {
        String[] children = context.getAssets().list(path);
        File destination = new File(context.getFilesDir(), path);
        if (children != null && children.length > 0) {
            if (!destination.isDirectory() && !destination.mkdirs()) throw new IOException("Cannot create " + path);
            for (String child : children) installAssets(context, path + "/" + child);
        } else {
            try (InputStream input = context.getAssets().open(path); FileOutputStream output = new FileOutputStream(destination)) {
                byte[] buffer = new byte[16384];
                int count;
                while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
            }
        }
    }

    /* Custom maps live as loose files under the data directory's Maps folder,
     * which the engine lists next to the maps inside the MPQ archives. */
    private File mapsDirectory() { return new File(dataDirectory(), "Maps/Download"); }

    private ArrayList<File> listMaps() {
        ArrayList<File> maps = new ArrayList<>();
        File[] files = mapsDirectory().listFiles();
        if (files != null) for (File file : files) {
            String name = file.getName().toLowerCase(java.util.Locale.ROOT);
            if (file.isFile() && (name.endsWith(".w3m") || name.endsWith(".w3x"))) maps.add(file);
        }
        java.util.Collections.sort(maps, (a, b) -> a.getName().compareToIgnoreCase(b.getName()));
        return maps;
    }

    private static String safeMapName(String name) {
        String base = name.replaceAll("[\\\\/:*?\"<>|]", "_").trim();
        return base.isEmpty() ? "map.w3x" : base;
    }

    private void importMapFiles(Intent intent) {
        ArrayList<Uri> uris = new ArrayList<>();
        if (intent.getClipData() != null) {
            for (int i = 0; i < intent.getClipData().getItemCount(); i++) uris.add(intent.getClipData().getItemAt(i).getUri());
        } else if (intent.getData() != null) uris.add(intent.getData());
        busy = true;
        updateStatus();
        new Thread(() -> {
            int imported = 0;
            ArrayList<String> skipped = new ArrayList<>();
            for (Uri uri : uris) {
                String name = null;
                try (Cursor cursor = getContentResolver().query(uri, new String[] { OpenableColumns.DISPLAY_NAME }, null, null, null)) {
                    if (cursor != null && cursor.moveToFirst()) name = cursor.getString(0);
                } catch (Exception ignored) { }
                if (name == null) name = "map.w3x";
                String lower = name.toLowerCase(java.util.Locale.ROOT);
                if (!lower.endsWith(".w3m") && !lower.endsWith(".w3x")) { skipped.add(name); continue; }
                final String current = name;
                runOnUiThread(() -> status.setText("Импорт карты " + current + "…"));
                File directory = mapsDirectory();
                File target = new File(directory, safeMapName(name));
                File temp = new File(directory, target.getName() + ".part");
                try {
                    if (!directory.isDirectory() && !directory.mkdirs()) throw new IOException("Cannot create maps folder");
                    try (InputStream input = getContentResolver().openInputStream(uri);
                         FileOutputStream output = new FileOutputStream(temp)) {
                        if (input == null) throw new IOException("Cannot open " + name);
                        byte[] buffer = new byte[65536];
                        int count;
                        while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
                        output.getFD().sync();
                    }
                    if (target.exists() && !target.delete()) throw new IOException("Cannot replace " + target.getName());
                    if (!temp.renameTo(target)) throw new IOException("Cannot install " + target.getName());
                    imported++;
                } catch (Exception error) {
                    Log.e("OpenRealm", "Map import failed: " + name, error);
                    temp.delete();
                    skipped.add(name);
                }
            }
            final int done = imported;
            runOnUiThread(() -> {
                busy = false;
                updateStatus();
                String message = "Импортировано карт: " + done + ".";
                if (!skipped.isEmpty()) message += "\nПропущено (не .w3m/.w3x или ошибка): " + String.join(", ", skipped);
                message += "\n\nВ игре карты находятся в «Одиночная игра → Своя игра», папка Download.";
                new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                    .setTitle("Карты").setMessage(message).setPositiveButton("OK", null).show();
            });
        }, "Map import").start();
    }

    private void showMaps() {
        final ArrayList<File> maps = listMaps();
        AlertDialog.Builder builder = new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Мои карты");
        if (maps.isEmpty()) {
            builder.setMessage("Пока нет импортированных карт. Нажмите «Импортировать карты» и выберите файлы .w3m или .w3x.")
                .setPositiveButton("OK", null).show();
            return;
        }
        String[] names = new String[maps.size()];
        for (int i = 0; i < names.length; i++)
            names[i] = maps.get(i).getName() + "  (" + Math.max(1, maps.get(i).length() / 1024) + " КБ)";
        builder.setItems(names, (dialog, which) -> {
            final File map = maps.get(which);
            new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle(map.getName())
                .setItems(new String[] {"Играть: The Frozen Throne", "Играть: Reign of Chaos", "Удалить карту"},
                    (d, choice) -> {
                        if (choice == 2) {
                            new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                                .setMessage("Удалить эту карту?")
                                .setPositiveButton("Удалить", (dd, w) -> { map.delete(); updateStatus(); showMaps(); })
                                .setNegativeButton("Отмена", null).show();
                            return;
                        }
                        /* The engine resolves +map relative to the data folder. Maps the
                         * launcher imported live in <data>/Maps/Download. */
                        getIntent().putExtra("map", "Maps/Download/" + map.getName());
                        startGame(choice == 0);
                    })
                .setNegativeButton("Отмена", null).show();
        }).setNegativeButton("Закрыть", null).show();
    }

    /* A previous session's :game process may still be alive (e.g. after the
     * user left via Home). SDL would resume it instead of starting the newly
     * chosen edition, so end it first. Same-UID processes may be killed. */
    private void killStaleGameProcess() {
        android.app.ActivityManager manager = (android.app.ActivityManager) getSystemService(ACTIVITY_SERVICE);
        if (manager == null || manager.getRunningAppProcesses() == null) return;
        boolean killed = false;
        for (android.app.ActivityManager.RunningAppProcessInfo info : manager.getRunningAppProcesses()) {
            if (info.processName != null && info.processName.endsWith(":game")) {
                android.os.Process.killProcess(info.pid);
                killed = true;
            }
        }
        if (killed) {
            try { Thread.sleep(300); } catch (InterruptedException ignored) { }
        }
    }

    private void startGame(boolean expansion) {
        /* A bounded diagnostic run must not affect subsequent Play button launches. */
        final int frames = getIntent().getIntExtra("frames", 0);
        final int profile = getIntent().getIntExtra("profile", 0), particles = getIntent().getIntExtra("particles", -1);
        final String map = getIntent().getStringExtra("map");
        getIntent().removeExtra("frames");
        getIntent().removeExtra("map");
        getIntent().removeExtra("profile");
        getIntent().removeExtra("particles");
        busy = true;
        updateStatus();
        status.setText("Подготовка игры…");
        new Thread(() -> {
            try {
                installAssets(this, "share");
                killStaleGameProcess();
                runOnUiThread(() -> {
                    Intent game = new Intent(this, GameActivity.class);
                    game.putExtra("tft", expansion);
                    game.putExtra("data", dataDirectory().getAbsolutePath());
                    game.putExtra("frames", frames);
                    game.putExtra("profile", profile);
                    game.putExtra("particles", particles);
                    android.content.SharedPreferences hub = getSharedPreferences("hub", MODE_PRIVATE);
                    game.putExtra("gldebug", hub.getBoolean("wc3_gldebug", false));
                    game.putExtra("campaign_ordered", hub.getBoolean("wc3_campaign_ordered", false));
                    /* Only override the engine config when the player used the launcher's
                     * graphics dialog, so an in-game render-scale choice is not reset. */
                    if (hub.contains("wc3_render_scale"))
                        game.putExtra("render_scale", hub.getInt("wc3_render_scale", 100));
                    if (hub.contains("wc3_zoom_max"))
                        game.putExtra("zoom_max", hub.getInt("wc3_zoom_max", 5000));
                    if (map != null) game.putExtra("map", map);
                    startActivity(game);
                    busy = false;
                    updateStatus();
                    if (getIntent().getBooleanExtra("fromHub", false)) finish();  // back lands in the hub
                });
            } catch (Exception error) { runOnUiThread(() -> failed(error)); }
        }, "Game assets").start();
    }
}
