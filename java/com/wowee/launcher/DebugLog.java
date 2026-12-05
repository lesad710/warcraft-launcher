package com.wowee.launcher;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentValues;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Warcraft III graphics debug log: a toggle that starts the engine with r_gldebug 1, and a report
 * (device, engine.log, this app's logcat with the GPU driver's lines) saved to Downloads and shared.
 */
public final class DebugLog {
    static final String PREF = "wc3_gldebug";

    private DebugLog() { }

    static void dialog(Activity a, SharedPreferences prefs) {
        boolean on = prefs.getBoolean(PREF, false);
        new AlertDialog.Builder(a, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Журнал графики Warcraft III")
            .setMessage((on ? "Сейчас ВКЛЮЧЁН." : "Сейчас выключен.")
                + "\n\nЕсли в игре артефакты: включи журнал, запусти игру, дойди до места, где видны "
                + "артефакты, поиграй 2-3 минуты (меню, загрузка, сама карта) и выйди. Потом нажми «Отправить лог» "
                + "и пришли zip-файл разработчику. В нём журнал графики, скриншоты, которые игра сделала сама, и "
                + "данные устройства. Журнал замедляет игру, после отправки выключи его.")
            .setPositiveButton(on ? "Выключить" : "Включить", (d, w) -> {
                prefs.edit().putBoolean(PREF, !on).apply();
                Toast.makeText(a, on ? "Журнал графики выключен" : "Журнал графики включён", Toast.LENGTH_SHORT).show();
            })
            .setNeutralButton("Отправить лог", (d, w) -> share(a))
            .setNegativeButton("Закрыть", null)
            .show();
    }

    static void share(Activity a) {
        new Thread(() -> {
            try {
                Uri uri = write(a);
                a.runOnUiThread(() -> {
                    Intent send = new Intent(Intent.ACTION_SEND).setType("application/zip")
                        .putExtra(Intent.EXTRA_STREAM, uri)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    Toast.makeText(a, "Лог сохранён в «Загрузки»", Toast.LENGTH_LONG).show();
                    a.startActivity(Intent.createChooser(send, "Отправить лог"));
                });
            } catch (Exception e) {
                a.runOnUiThread(() -> Toast.makeText(a, "Не удалось сохранить лог: " + e.getMessage(), Toast.LENGTH_LONG).show());
            }
        }, "debug-log").start();
    }

    /** A zip in Downloads: report.txt (device, getprop), engine.log whole, logcat, and gldebug/*.png captures. */
    private static Uri write(Activity a) throws Exception {
        String name = "wc3-gldebug-" + new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date()) + ".zip";
        ContentValues v = new ContentValues();
        v.put(MediaStore.Downloads.DISPLAY_NAME, name);
        v.put(MediaStore.Downloads.MIME_TYPE, "application/zip");
        v.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
        Uri uri = a.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
        if (uri == null) throw new Exception("MediaStore");
        try (OutputStream raw = a.getContentResolver().openOutputStream(uri);
             java.util.zip.ZipOutputStream zip = new java.util.zip.ZipOutputStream(raw)) {
            StringBuilder h = new StringBuilder();
            h.append("=== device\n")
             .append("model: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append('\n');
            if (Build.VERSION.SDK_INT >= 31)
                h.append("soc: ").append(Build.SOC_MANUFACTURER).append(' ').append(Build.SOC_MODEL).append('\n');
            else
                h.append("soc: -\n");
            h.append("hardware: ").append(Build.HARDWARE).append(" board: ").append(Build.BOARD).append('\n')
             .append("android: ").append(Build.VERSION.RELEASE).append(" (sdk ").append(Build.VERSION.SDK_INT).append(")\n")
             .append("build: ").append(Build.FINGERPRINT).append('\n')
             .append("abis: ").append(String.join(",", Build.SUPPORTED_ABIS)).append('\n')
             .append("launcher: ").append(Updater.installedCode(a)).append('\n')
             .append("gldebug: ").append(a.getSharedPreferences("hub", Activity.MODE_PRIVATE).getBoolean(PREF, false)).append('\n');
            android.util.DisplayMetrics dm = new android.util.DisplayMetrics();
            a.getWindowManager().getDefaultDisplay().getRealMetrics(dm);
            h.append("display: ").append(dm.widthPixels).append('x').append(dm.heightPixels).append(" dpi ").append(dm.densityDpi)
             .append(" refresh ").append(a.getWindowManager().getDefaultDisplay().getRefreshRate()).append('\n');
            android.app.ActivityManager am = (android.app.ActivityManager) a.getSystemService(Activity.ACTIVITY_SERVICE);
            h.append("gles (config): 0x").append(Integer.toHexString(am.getDeviceConfigurationInfo().reqGlEsVersion)).append('\n');
            h.append("\n=== getprop\n").append(run("getprop"));
            h.append("\n=== /proc/cpuinfo\n").append(run("cat", "/proc/cpuinfo"));
            entry(zip, "report.txt", h.toString().getBytes(StandardCharsets.UTF_8));

            File engine = new File(a.getFilesDir(), "engine.log");
            if (engine.isFile()) file(zip, "engine.log", engine);
            else entry(zip, "engine.log.missing.txt", "engine.log not found: start the game with the log on first\n".getBytes(StandardCharsets.UTF_8));
            // Our own uid's logcat: the game's :game process, SDL and the GPU driver (Adreno/Mali tags).
            entry(zip, "logcat.txt", run("logcat", "-d", "-v", "threadtime", "-t", "50000").getBytes(StandardCharsets.UTF_8));
            File[] shots = new File(a.getFilesDir(), "gldebug").listFiles();
            if (shots != null) for (File f : shots) file(zip, "gldebug/" + f.getName(), f);
        }
        return uri;
    }

    private static void entry(java.util.zip.ZipOutputStream zip, String name, byte[] data) throws Exception {
        zip.putNextEntry(new java.util.zip.ZipEntry(name));
        zip.write(data);
        zip.closeEntry();
    }

    private static void file(java.util.zip.ZipOutputStream zip, String name, File f) throws Exception {
        zip.putNextEntry(new java.util.zip.ZipEntry(name));
        try (InputStream in = new FileInputStream(f)) {
            byte[] b = new byte[1 << 16];
            int k;
            while ((k = in.read(b)) > 0) zip.write(b, 0, k);
        }
        zip.closeEntry();
    }

    private static String run(String... cmd) {
        StringBuilder out = new StringBuilder();
        try {
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) out.append(line).append('\n');
            }
            p.waitFor();
        } catch (Exception e) {
            out.append("[").append(String.join(" ", cmd)).append(" failed: ").append(e).append("]\n");
        }
        return out.toString();
    }

    /** Before a logged run: the previous run's captures would mix into the next report. */
    public static void clearCaptures(File files) {
        File[] old = new File(files, "gldebug").listFiles();
        if (old != null) for (File f : old) f.delete();
    }
}
