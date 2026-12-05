package com.wowee.launcher;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Self-update from GitHub releases. A release is tagged v<versionCode> and carries the APK as an
 * asset; the launcher offers it when that code is above its own. The APK is signed with the same
 * key as every build, so Android installs it over the current one and keeps all data.
 */
final class Updater {
    /** The releases' repository (owner/name). */
    static final String REPO = "lesad710/warcraft-launcher";
    static final String ACTION_STATUS = "com.wowee.launcher.UPDATE_STATUS";

    static final class Release {
        int code;
        String name, apkUrl, pageUrl, sha256;
        long size;
    }

    interface Progress { void at(long done, long total); }

    private Updater() { }

    static int installedCode(Context c) {
        // testing: `adb shell setprop debug.wowee.fakever 1` makes this build look older
        try {
            String fake = (String) Class.forName("android.os.SystemProperties")
                .getMethod("get", String.class).invoke(null, "debug.wowee.fakever");
            if (fake != null && !fake.trim().isEmpty()) return Integer.parseInt(fake.trim());
        } catch (Exception ignored) { }
        try {
            return (int) c.getPackageManager().getPackageInfo(c.getPackageName(), 0).getLongVersionCode();
        } catch (Exception e) {
            return 0;
        }
    }

    private static HttpURLConnection open(String url) throws Exception {
        HttpURLConnection http = (HttpURLConnection) new URL(url).openConnection();
        http.setConnectTimeout(10000);
        http.setReadTimeout(20000);
        http.setInstanceFollowRedirects(true);
        http.setRequestProperty("User-Agent", "warcraft-launcher");
        return http;
    }

    /** The latest release when it is newer than this build, else null. Network: call off the UI thread. */
    static Release newer(Context c) throws Exception {
        HttpURLConnection http = open("https://api.github.com/repos/" + REPO + "/releases/latest");
        http.setRequestProperty("Accept", "application/vnd.github+json");
        if (http.getResponseCode() != 200) return null;
        StringBuilder sb = new StringBuilder();
        try (InputStream in = http.getInputStream()) {
            byte[] b = new byte[8192];
            int k;
            while ((k = in.read(b)) > 0) sb.append(new String(b, 0, k, "UTF-8"));
        }
        JSONObject o = new JSONObject(sb.toString());
        Matcher m = Pattern.compile("(\\d+)").matcher(o.optString("tag_name"));
        if (!m.find()) return null;
        Release r = new Release();
        r.code = Integer.parseInt(m.group(1));
        if (r.code <= installedCode(c)) return null;
        r.name = o.optString("name", o.optString("tag_name"));
        r.pageUrl = o.optString("html_url");
        JSONArray assets = o.optJSONArray("assets");
        if (assets != null) for (int i = 0; i < assets.length(); i++) {
            JSONObject a = assets.getJSONObject(i);
            if (a.optString("name").toLowerCase().endsWith(".apk")) {
                r.apkUrl = a.optString("browser_download_url");
                r.size = a.optLong("size");
                String digest = a.optString("digest", "");
                if (digest.startsWith("sha256:")) r.sha256 = digest.substring(7).toLowerCase();
                break;
            }
        }
        return r.apkUrl == null ? null : r;
    }

    static File download(Context c, Release r, Progress progress) throws Exception {
        File dir = c.getExternalCacheDir() != null ? c.getExternalCacheDir() : c.getCacheDir();
        File apk = new File(dir, "update-" + r.code + ".apk");
        if (apk.isFile() && r.size > 0 && apk.length() == r.size) {
            // A cached file with the right length can still be corrupt. Verify
            // GitHub's digest when the API supplies one; otherwise re-download.
            if (r.sha256 == null || r.sha256.isEmpty() || r.sha256.equals(sha256(apk))) return apk;
            apk.delete();
        }
        File part = new File(dir, "update-" + r.code + ".part");
        HttpURLConnection http = open(r.apkUrl);
        if (http.getResponseCode() != 200) throw new Exception("HTTP " + http.getResponseCode());
        long total = http.getContentLengthLong() > 0 ? http.getContentLengthLong() : r.size, done = 0;
        try (InputStream in = http.getInputStream(); OutputStream out = new FileOutputStream(part)) {
            byte[] b = new byte[1 << 16];
            int k;
            long shown = 0;
            while ((k = in.read(b)) > 0) {
                out.write(b, 0, k);
                done += k;
                if (done - shown > (1 << 20)) { shown = done; progress.at(done, total); }
            }
        }
        if (total > 0 && done != total) throw new Exception("загрузка оборвалась");
        if (!part.renameTo(apk)) throw new Exception("не удалось сохранить файл");
        if (r.sha256 != null && !r.sha256.isEmpty() && !r.sha256.equals(sha256(apk))) {
            apk.delete();
            throw new Exception("APK повреждён: не совпал SHA-256");
        }
        return apk;
    }

    private static String sha256(File f) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (InputStream in = new FileInputStream(f)) {
            byte[] b = new byte[1 << 16];
            int n;
            while ((n = in.read(b)) > 0) md.update(b, 0, n);
        }
        StringBuilder h = new StringBuilder();
        for (byte x : md.digest()) h.append(String.format("%02x", x & 0xff));
        return h.toString();
    }

    /** Hands the APK to the system installer; ACTION_STATUS reports back (with the confirm screen to show). */
    static void install(Context c, File apk) throws Exception {
        PackageInstaller pi = c.getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        params.setAppPackageName(c.getPackageName());
        params.setSize(apk.length());
        int id = pi.createSession(params);
        try (PackageInstaller.Session s = pi.openSession(id)) {
            try (InputStream in = new FileInputStream(apk); OutputStream out = s.openWrite("base.apk", 0, apk.length())) {
                byte[] b = new byte[1 << 16];
                int k;
                while ((k = in.read(b)) > 0) out.write(b, 0, k);
                s.fsync(out);
            }
            Intent status = new Intent(ACTION_STATUS).setPackage(c.getPackageName());
            PendingIntent pending = PendingIntent.getBroadcast(c, id, status,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_MUTABLE);
            s.commit(pending.getIntentSender());
        }
    }
}
