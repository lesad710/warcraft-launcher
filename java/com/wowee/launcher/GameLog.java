package com.wowee.launcher;

import android.app.Activity;
import android.content.Intent;
import android.os.Build;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Per-game session log, installed by every game activity before it starts.
 *
 * The app runs each game in its own process, so one logcat pump per process
 * captures everything that process writes — SDL, the engine, the GPU driver and
 * Java — from launch to death.  Crashes are appended with a full stack trace.
 * Files land in files/logs/ and are shipped by the launcher's "Отправить логи".
 */
public final class GameLog {
    private static final long MAX_BYTES = 32L * 1024 * 1024;
    private static Thread pump;
    private static volatile boolean stop;

    private GameLog() { }

    public static void install(Activity a, String game) {
        File dir = new File(a.getFilesDir(), "logs");
        if (!dir.isDirectory() && !dir.mkdirs()) return;
        String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());
        File out = new File(dir, "session-" + game + "-" + stamp + ".log");

        writeHeader(a, game, out);
        installCrashHandler(a, game, dir);
        start(a, out);
    }

    /** The game leaves the foreground: keep the file, stop the pump on process death anyway. */
    public static void stop() {
        stop = true;
    }

    private static void start(Activity a, File out) {
        if (pump != null) return;
        stop = false;
        pump = new Thread(() -> pump(out), "gamelog");
        pump.setDaemon(true);
        pump.start();
    }

    private static void pump(File out) {
        Process process = null;
        try (FileOutputStream stream = new FileOutputStream(out, true);
             OutputStreamWriter writer = new OutputStreamWriter(stream, StandardCharsets.UTF_8)) {
            process = new ProcessBuilder("logcat", "-v", "threadtime",
                "--pid=" + android.os.Process.myPid()).redirectErrorStream(true).start();
            BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8));
            String line;
            long written = out.length();
            while (!stop && (line = reader.readLine()) != null) {
                writer.write(line);
                writer.write('\n');
                written += line.length() + 1;
                if (written >= MAX_BYTES) {
                    writer.write("=== log limit reached (" + MAX_BYTES + " bytes)\n");
                    break;
                }
                if ((written & 0x3ff) == 0) writer.flush();
            }
            writer.flush();
        } catch (Exception e) {
            append(out, "=== logcat pump failed: " + e + "\n");
        } finally {
            if (process != null) process.destroy();
        }
    }

    private static void writeHeader(Activity a, String game, File out) {
        StringBuilder b = new StringBuilder();
        b.append("=== game: ").append(game).append('\n')
            .append("process: ").append(currentProcess()).append('\n')
            .append("time: ").append(new Date()).append('\n')
            .append("device: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append('\n');
        if (Build.VERSION.SDK_INT >= 31)
            b.append("soc: ").append(Build.SOC_MANUFACTURER).append(' ').append(Build.SOC_MODEL).append('\n');
        else
            b.append("soc: -\n");
        b.append("android: ").append(Build.VERSION.RELEASE).append(" (sdk ").append(Build.VERSION.SDK_INT).append(")\n")
            .append("build: ").append(Build.FINGERPRINT).append('\n')
            .append("abis: ").append(String.join(",", Build.SUPPORTED_ABIS)).append('\n')
            .append("launcher: ").append(Updater.installedCode(a)).append('\n');
        Intent intent = a.getIntent();
        if (intent != null && intent.getExtras() != null) {
            for (String key : intent.getExtras().keySet()) {
                Object value = intent.getExtras().get(key);
                String text = String.valueOf(value);
                if (text.length() > 400) text = text.substring(0, 400) + "…";
                b.append("intent.").append(key).append(": ").append(text).append('\n');
            }
        }
        b.append("===\n");
        append(out, b.toString());
    }

    private static void installCrashHandler(Activity a, String game, File dir) {
        Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
            StringWriter trace = new StringWriter();
            error.printStackTrace(new PrintWriter(trace));
            append(new File(dir, "crash-" + game + ".log"),
                "=== crash " + new Date() + " thread=" + thread.getName() + "\n" + trace + "\n");
            if (previous != null) previous.uncaughtException(thread, error);
        });
    }

    private static String currentProcess() {
        if (Build.VERSION.SDK_INT >= 28) return android.app.Application.getProcessName();
        return "?";
    }

    private static void append(File file, String text) {
        try (FileOutputStream stream = new FileOutputStream(file, true)) {
            stream.write(text.getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {
        }
    }
}
