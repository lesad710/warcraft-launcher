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
import java.util.ArrayDeque;
import java.util.Date;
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
                clear(dir);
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
            entry(zip, "report.txt", report(a).getBytes(StandardCharsets.UTF_8));
            entry(zip, "logcat.txt", run("logcat", "-d", "-v", "threadtime").getBytes(StandardCharsets.UTF_8));

            File files = a.getFilesDir();
            collect(zip, files, "files", budget);
            File external = a.getExternalFilesDir(null);
            if (external != null && !external.getAbsolutePath().equals(files.getAbsolutePath()))
                collect(zip, external, "external", budget);
        }
        return uri;
    }

    /** Walk a tree and add log-looking files first, then everything else small enough. */
    private static void collect(java.util.zip.ZipOutputStream zip, File root, String prefix, long[] budget) {
        ArrayDeque<File> queue = new ArrayDeque<>();
        queue.add(root);
        while (!queue.isEmpty()) {
            File dir = queue.poll();
            File[] list = dir.listFiles();
            if (list == null) continue;
            for (File f : list) {
                if (f.isDirectory()) {
                    String n = f.getName().toLowerCase(Locale.US);
                    if (n.equals("logs") || n.equals("crash") || n.equals("gldebug") || n.equals("log"))
                        queue.add(f);
                    continue;
                }
                if (!interesting(f.getName())) continue;
                String rel = prefix + ":" + f.getAbsolutePath().substring(root.getAbsolutePath().length());
                if (add(zip, rel, f, budget)) continue;
                if (budget[0] <= 0) return;
            }
        }
    }

    private static boolean interesting(String name) {
        String n = name.toLowerCase(Locale.US);
        return n.endsWith(".log") || n.endsWith(".txt") || n.endsWith(".csv")
            || n.contains("crash") || n.contains("logcat");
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

    private static String report(Activity a) {
        StringBuilder h = new StringBuilder();
        h.append("=== device\n")
            .append("model: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append('\n')
            .append("soc: ").append(Build.SOC_MANUFACTURER).append(' ').append(Build.SOC_MODEL).append('\n')
            .append("hardware: ").append(Build.HARDWARE).append(" board: ").append(Build.BOARD).append('\n')
            .append("android: ").append(Build.VERSION.RELEASE).append(" (sdk ").append(Build.VERSION.SDK_INT).append(")\n")
            .append("build: ").append(Build.FINGERPRINT).append('\n')
            .append("abis: ").append(String.join(",", Build.SUPPORTED_ABIS)).append('\n')
            .append("launcher: ").append(Updater.installedCode(a)).append('\n');
        android.util.DisplayMetrics dm = new android.util.DisplayMetrics();
        a.getWindowManager().getDefaultDisplay().getRealMetrics(dm);
        h.append("display: ").append(dm.widthPixels).append('x').append(dm.heightPixels)
            .append(" dpi ").append(dm.densityDpi)
            .append(" refresh ").append(a.getWindowManager().getDefaultDisplay().getRefreshRate()).append('\n');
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
