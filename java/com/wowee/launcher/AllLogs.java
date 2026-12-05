package com.wowee.launcher;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentValues;
import android.content.Intent;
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
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Collects the logs of every game into one zip and shares it.
 *
 * Contents: every session/crash/engine log the app wrote, a full logcat dump of
 * this app's processes (the games run in their own processes, same uid), and a
 * device report.  The launcher's "Отправить логи" button calls {@link #dialog}.
 */
public final class AllLogs {
    private static final long MAX_FILE = 24L * 1024 * 1024;
    private static final long MAX_TOTAL = 96L * 1024 * 1024;

    private AllLogs() { }

    static void dialog(Activity a) {
        File dir = new File(a.getFilesDir(), "logs");
        new AlertDialog.Builder(a, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Логи всех игр")
            .setMessage("Пишутся автоматически для каждой игры: запуск, устройство, весь вывод процесса "
                + "(движок, SDL, драйвер GPU), падения со стеком.\n\n"
                + "Сейчас на телефоне: " + count(dir) + " файл(ов), "
                + size(dir) + ".\n\n"
                + "«Отправить» соберёт zip (логи, logcat и отчёт об устройстве) в «Загрузки» и откроет "
                + "меню «Поделиться». Перед отправкой лучше воспроизвести проблему ещё раз.")
            .setPositiveButton("Отправить", (d, w) -> share(a))
            .setNeutralButton("Очистить", (d, w) -> {
                clearAll(a);
                Toast.makeText(a, "Логи очищены", Toast.LENGTH_SHORT).show();
            })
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
                    Toast.makeText(a, "Логи сохранены в «Загрузки»", Toast.LENGTH_LONG).show();
                    a.startActivity(Intent.createChooser(send, "Отправить логи"));
                });
            } catch (Exception e) {
                a.runOnUiThread(() -> Toast.makeText(a,
                    "Не удалось собрать логи: " + e.getMessage(), Toast.LENGTH_LONG).show());
            }
        }, "all-logs").start();
    }

    private static Uri write(Activity a) throws Exception {
        String name = "blizz4a-logs-"
            + new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date()) + ".zip";
        ContentValues v = new ContentValues();
        v.put(MediaStore.Downloads.DISPLAY_NAME, name);
        v.put(MediaStore.Downloads.MIME_TYPE, "application/zip");
        v.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
        Uri uri = a.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
        if (uri == null) throw new Exception("MediaStore");

        long[] budget = { MAX_TOTAL };
        try (OutputStream raw = a.getContentResolver().openOutputStream(uri);
             java.util.zip.ZipOutputStream zip = new java.util.zip.ZipOutputStream(raw)) {
            entry(zip, "MANIFEST.txt", manifest(a).getBytes(StandardCharsets.UTF_8));
            entry(zip, "report.txt", report(a).getBytes(StandardCharsets.UTF_8));
            entry(zip, "logcat.txt", run("logcat", "-d", "-v", "threadtime", "-t", "20000")
                .getBytes(StandardCharsets.UTF_8));

            File files = a.getFilesDir();
            File external = a.getExternalFilesDir(null);
            List<File> found = new ArrayList<>();
            addTree(found, new File(files, "logs"), 3);
            if (external != null) {
                // These are the directories the old name-based filter never entered.
                addTree(found, new File(external, "offline/logs"), 2);
                addTree(found, new File(external, "psp"), 2);
                addTree(found, new File(external, "d2"), 2);
                addTree(found, external, 1);       // movie-debug.log and similar top-level files
            }
            // Newest first, so a huge old engine.log cannot eat the budget before today's crash.
            Collections.sort(found, (x, y) -> Long.compare(y.lastModified(), x.lastModified()));
            for (File f : found) {
                String abs = f.getAbsolutePath();
                boolean inFiles = abs.startsWith(files.getAbsolutePath());
                String rootPath = inFiles ? files.getAbsolutePath()
                    : (external != null ? external.getAbsolutePath() : "");
                if (rootPath.isEmpty() || !abs.startsWith(rootPath)) continue;
                String rel = abs.substring(rootPath.length()).replace('\\', '/');
                while (rel.startsWith("/")) rel = rel.substring(1);
                String entryName = (inFiles ? "files/" : "external/") + rel;
                if (!add(zip, entryName, f, budget) && budget[0] <= 0) return uri;
            }
        }
        return uri;
    }

    /** Add all log-looking files under dir, up to depth levels of subdirectories. */
    private static void addTree(List<File> out, File dir, int depth) {
        if (dir == null || depth < 0 || !dir.isDirectory()) return;
        File[] list = dir.listFiles();
        if (list == null) return;
        for (File f : list) {
            if (f.isDirectory()) {
                if (depth > 0) addTree(out, f, depth - 1);
            } else if (interesting(f.getName()) && !out.contains(f)) {
                out.add(f);
            }
        }
    }

    private static boolean interesting(String name) {
        String n = name.toLowerCase(Locale.US);
        return n.endsWith(".log") || n.endsWith(".txt") || n.endsWith(".csv") || n.endsWith(".out")
            || n.contains("crash") || n.contains("logcat") || n.equals("stderr") || n.equals("stdout");
    }

    private static boolean add(java.util.zip.ZipOutputStream zip, String name, File f, long[] budget) {
        long size = Math.min(f.length(), MAX_FILE);
        if (size <= 0 || size > budget[0]) return false;
        try {
            zip.putNextEntry(new java.util.zip.ZipEntry(name));
            try (InputStream in = new FileInputStream(f)) {
                byte[] b = new byte[1 << 16];
                long left = size;
                int k;
                while (left > 0 && (k = in.read(b, 0, (int) Math.min(b.length, left))) > 0) {
                    zip.write(b, 0, k);
                    left -= k;
                }
            }
            zip.closeEntry();
            budget[0] -= size;
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static String manifest(Activity a) {
        StringBuilder h = new StringBuilder();
        h.append("=== blizz4a logs\n")
            .append("generated: ").append(new Date()).append('\n')
            .append("package: ").append(a.getPackageName()).append('\n')
            .append("versionCode: ").append(Updater.installedCode(a)).append('\n');
        try {
            h.append("versionName: ")
                .append(a.getPackageManager().getPackageInfo(a.getPackageName(), 0).versionName).append('\n');
        } catch (Exception ignored) { }
        h.append("files: ").append(a.getFilesDir()).append('\n');
        File external = a.getExternalFilesDir(null);
        if (external != null) h.append("external: ").append(external).append('\n');
        h.append('\n');
        return h.toString();
    }

    private static String report(Activity a) {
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
            .append("launcher: ").append(Updater.installedCode(a)).append('\n');
        android.util.DisplayMetrics dm = new android.util.DisplayMetrics();
        a.getWindowManager().getDefaultDisplay().getRealMetrics(dm);
        h.append("display: ").append(dm.widthPixels).append('x').append(dm.heightPixels)
            .append(" dpi ").append(dm.densityDpi)
            .append(" refresh ").append(a.getWindowManager().getDefaultDisplay().getRefreshRate()).append('\n');
        android.content.res.Configuration cfg = a.getResources().getConfiguration();
        h.append("fontScale: ").append(cfg.fontScale)
            .append(" smallestWidthDp: ").append(cfg.smallestScreenWidthDp)
            .append(" screenWidthDp: ").append(cfg.screenWidthDp).append('\n');
        if (Build.VERSION.SDK_INT >= 30)
            h.append("allFilesAccess: ").append(Environment.isExternalStorageManager()).append('\n');
        android.app.ActivityManager am = (android.app.ActivityManager) a.getSystemService(Activity.ACTIVITY_SERVICE);
        h.append("gles: 0x").append(Integer.toHexString(am.getDeviceConfigurationInfo().reqGlEsVersion)).append('\n');
        android.app.ActivityManager.MemoryInfo mi = new android.app.ActivityManager.MemoryInfo();
        am.getMemoryInfo(mi);
        h.append("mem: ").append(mi.totalMem / (1024 * 1024)).append(" MB\n");
        h.append("\n=== log files\n");
        File files = a.getFilesDir();
        h.append("files: ").append(files).append('\n');
        File external = a.getExternalFilesDir(null);
        if (external != null) h.append("external: ").append(external).append('\n');
        h.append("\n=== getprop\n").append(run("getprop"));
        return h.toString();
    }

    private static int count(File dir) {
        int n = 0;
        File[] list = dir.listFiles();
        if (list != null) for (File f : list) n += f.isDirectory() ? count(f) : 1;
        return n;
    }

    private static String size(File dir) {
        long total = bytes(dir);
        if (total < 1024) return total + " Б";
        if (total < 1024 * 1024) return (total / 1024) + " КБ";
        return (total / (1024 * 1024)) + " МБ";
    }

    private static long bytes(File dir) {
        long total = 0;
        File[] list = dir.listFiles();
        if (list != null) for (File f : list) total += f.isDirectory() ? bytes(f) : f.length();
        return total;
    }

    /** Clear every log root we collect; do not touch game data (psp paks, offline db). */
    private static void clearAll(Activity a) {
        clear(new File(a.getFilesDir(), "logs"));
        File external = a.getExternalFilesDir(null);
        if (external == null) return;
        clear(new File(external, "offline/logs"));
        clear(new File(external, "psp/logs"));
        clearLogFiles(new File(external, "psp"));   // session.log / stderr.log at the psp root
        // d2/ also holds the player's saves; delete only crash/log files there.
        clearLogFiles(new File(external, "d2"));
        File[] top = external.listFiles();
        if (top != null) for (File f : top)
            if (f.isFile() && interesting(f.getName())) f.delete();
    }

    private static void clearLogFiles(File dir) {
        File[] list = dir.listFiles();
        if (list == null) return;
        for (File f : list) {
            if (f.isDirectory()) clearLogFiles(f);
            else if (interesting(f.getName())) f.delete();
        }
    }

    private static void clear(File dir) {
        File[] list = dir.listFiles();
        if (list == null) return;
        for (File f : list) {
            if (f.isDirectory()) clear(f);
            f.delete();
        }
    }

    private static void entry(java.util.zip.ZipOutputStream zip, String name, byte[] data) throws Exception {
        zip.putNextEntry(new java.util.zip.ZipEntry(name));
        zip.write(data);
        zip.closeEntry();
    }

    private static String run(String... cmd) {
        StringBuilder out = new StringBuilder();
        try {
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) out.append(line).append('\n');
            }
            p.waitFor();
        } catch (Exception e) {
            out.append("[").append(String.join(" ", cmd)).append(" failed: ").append(e).append("]\n");
        }
        return out.toString();
    }
}
