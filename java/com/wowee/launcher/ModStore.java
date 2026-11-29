package com.wowee.launcher;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Mod catalogue for the offline server. Sources:
 *  - our own GitHub repo (mods/catalog.json): server SQL/config plugins;
 *  - GitHub search: addons for WoW 3.3.5a, downloaded from a release ZIP or codeload;
 *  - CurseForge API v1 (needs the player's own API key, stored in prefs).
 * Nothing is executed: SQL is applied on server start, configs are appended to worldserver.conf,
 * addon ZIPs are unpacked into Interface/AddOns.
 */
public final class ModStore {
    static final String BASE = "https://raw.githubusercontent.com/" + Updater.REPO + "/main/mods/";
    static final String CATALOG = BASE + "catalog.json";
    static final String CF = "https://api.curseforge.com/v1";
    static final String CF_GAME = "73713";  // CurseForge game id: World of Warcraft

    private ModStore() { }

    // ------------------------------------------------------------------ http

    private static String get(String url, String apiKey) throws Exception {
        HttpURLConnection http = (HttpURLConnection) new URL(url).openConnection();
        http.setInstanceFollowRedirects(true);
        http.setConnectTimeout(15000);
        http.setReadTimeout(30000);
        http.setRequestProperty("User-Agent", "warcraft-launcher");
        http.setRequestProperty("Accept", "application/json");
        if (apiKey != null && !apiKey.isEmpty()) http.setRequestProperty("x-api-key", apiKey);
        int code = http.getResponseCode();
        if (code != 200) throw new Exception("HTTP " + code + " — " + url);
        StringBuilder sb = new StringBuilder();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(http.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) sb.append(line).append('\n');
        }
        return sb.toString();
    }

    private static byte[] bytes(String url, String apiKey) throws Exception {
        HttpURLConnection http = (HttpURLConnection) new URL(url).openConnection();
        http.setInstanceFollowRedirects(true);
        http.setConnectTimeout(15000);
        http.setReadTimeout(60000);
        http.setRequestProperty("User-Agent", "warcraft-launcher");
        if (apiKey != null && !apiKey.isEmpty()) http.setRequestProperty("x-api-key", apiKey);
        int code = http.getResponseCode();
        if (code != 200) throw new Exception("HTTP " + code + " — " + url);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (InputStream in = http.getInputStream()) {
            byte[] b = new byte[1 << 16];
            int n;
            while ((n = in.read(b)) > 0) out.write(b, 0, n);
        }
        return out.toByteArray();
    }

    // ------------------------------------------------------------------ catalogues

    static JSONArray fetch() throws Exception {
        return new JSONObject(get(CATALOG, null)).optJSONArray("mods");
    }

    /** Keyless search of 3.3.5a addon repositories on GitHub. */
    static JSONArray github(String query) throws Exception {
        String q = java.net.URLEncoder.encode(
            (query == null || query.trim().isEmpty() ? "wow addon wotlk" : query.trim())
                + " in:name,description", "UTF-8");
        JSONObject answer = new JSONObject(get(
            "https://api.github.com/search/repositories?q=" + q + "&sort=stars&order=desc&per_page=25", null));
        JSONArray items = answer.optJSONArray("items"), out = new JSONArray();
        if (items == null) return out;
        for (int i = 0; i < items.length(); i++) {
            JSONObject repo = items.optJSONObject(i);
            if (repo == null) continue;
            String full = repo.optString("full_name");
            JSONObject m = new JSONObject();
            m.put("id", safe(full.replace('/', '_')));
            m.put("name", repo.optString("name", full));
            m.put("desc", repo.optString("description", ""));
            m.put("type", "addon");
            m.put("source", "github");
            m.put("repo", full);
            out.put(m);
        }
        return out;
    }

    /** CurseForge needs a personal API key (https://console.curseforge.com). */
    static JSONArray curseforge(String key, String query) throws Exception {
        String q = java.net.URLEncoder.encode(
            query == null || query.trim().isEmpty() ? "questie" : query.trim(), "UTF-8");
        JSONObject answer = new JSONObject(get(CF + "/mods/search?gameId=" + CF_GAME + "&search=" + q
            + "&sortField=2&sortOrder=desc&pageSize=25", key));
        JSONArray data = answer.optJSONArray("data"), out = new JSONArray();
        if (data == null) return out;
        for (int i = 0; i < data.length(); i++) {
            JSONObject mod = data.optJSONObject(i);
            if (mod == null) continue;
            JSONObject m = new JSONObject();
            m.put("id", "cf" + mod.optInt("id"));
            m.put("cfid", mod.optInt("id"));
            m.put("name", mod.optString("name", "mod"));
            m.put("desc", mod.optString("summary", ""));
            m.put("type", "addon");
            m.put("source", "curseforge");
            out.put(m);
        }
        return out;
    }

    // ------------------------------------------------------------------ install

    static void install(Context c, JSONObject mod) throws Exception {
        String id = safe(mod.optString("id", "mod"));
        String source = mod.optString("source", "repo");
        String apiKey = c.getSharedPreferences("hub", Context.MODE_PRIVATE).getString("cf_api_key", "");
        if ("github".equals(source)) {
            unzip(downloadGithub(mod.optString("repo"), mod.optString("branch", "")),
                addonsDir(c));
            return;
        }
        if ("curseforge".equals(source)) {
            unzip(downloadCurseforge(mod.optInt("cfid"), apiKey), addonsDir(c));
            return;
        }
        String file = safe(mod.optString("file", id + ".conf"));
        String type = mod.optString("type", "conf");
        byte[] data = bytes(BASE + file, null);
        if ("sql".equals(type)) {
            File dir = OfflineServer.get(c).pluginSql();
            dir.mkdirs();
            try (OutputStream o = new FileOutputStream(new File(dir, id + ".sql"))) { o.write(data); }
        } else if ("addon".equals(type)) {
            unzip(data, addonsDir(c));
        } else {
            File dir = OfflineServer.get(c).pluginConf();
            dir.mkdirs();
            File dst = new File(dir, "worldserver.conf");
            String marker = "# mod:" + id;
            String old = dst.isFile()
                ? new String(java.nio.file.Files.readAllBytes(dst.toPath()), StandardCharsets.UTF_8) : "";
            if (old.contains(marker)) throw new Exception("уже установлено");
            java.nio.file.Files.write(dst.toPath(), (old + "\n" + marker + "\n"
                + new String(data, StandardCharsets.UTF_8) + "\n").getBytes(StandardCharsets.UTF_8));
        }
    }

    private static File addonsDir(Context c) {
        File root = c.getExternalFilesDir(null);
        return new File(root != null ? root : c.getFilesDir(), "Data/expansions/wotlk/interface/AddOns");
    }

    private static byte[] downloadGithub(String repo, String branch) throws Exception {
        try {
            JSONObject rel = new JSONObject(get("https://api.github.com/repos/" + repo + "/releases/latest", null));
            JSONArray assets = rel.optJSONArray("assets");
            if (assets != null) for (int i = 0; i < assets.length(); i++) {
                JSONObject a = assets.optJSONObject(i);
                String url = a == null ? null : a.optString("browser_download_url", "");
                if (url != null && url.toLowerCase().endsWith(".zip")) return bytes(url, null);
            }
        } catch (Exception ignored) {
        }
        String[] branches = branch.isEmpty() ? new String[] { "main", "master" } : new String[] { branch };
        Exception last = null;
        for (String b : branches) {
            try {
                return bytes("https://codeload.github.com/" + repo + "/zip/refs/heads/" + b, null);
            } catch (Exception e) {
                last = e;
            }
        }
        throw last == null ? new Exception("нет архива") : last;
    }

    private static byte[] downloadCurseforge(int modId, String key) throws Exception {
        JSONObject files = new JSONObject(get(CF + "/mods/" + modId + "/files?gameId=" + CF_GAME, key));
        JSONArray data = files.optJSONArray("data");
        if (data == null || data.length() == 0) throw new Exception("нет файлов мода");
        int fileId = data.optJSONObject(0).optInt("id");
        JSONObject link = new JSONObject(get(CF + "/mods/" + modId + "/files/" + fileId + "/download-url", key));
        return bytes(link.optString("downloadUrl"), null);
    }

    private static String safe(String s) {
        return s.replaceAll("[^A-Za-z0-9._-]", "_");
    }

    private static void unzip(byte[] data, File dir) throws Exception {
        dir.mkdirs();
        File tmp = new File(dir.getParentFile(), ".modstore-" + System.nanoTime());
        OfflineServer.deleteTree(tmp);
        tmp.mkdirs();
        try {
            String root = tmp.getCanonicalPath() + File.separator;
            try (ZipInputStream z = new ZipInputStream(new java.io.ByteArrayInputStream(data))) {
                ZipEntry e;
                byte[] b = new byte[1 << 16];
                while ((e = z.getNextEntry()) != null) {
                    File f = new File(tmp, e.getName());
                    if (!f.getCanonicalPath().startsWith(root)) continue;
                    if (e.isDirectory()) { f.mkdirs(); continue; }
                    f.getParentFile().mkdirs();
                    try (OutputStream o = new FileOutputStream(f)) {
                        int n;
                        while ((n = z.read(b)) > 0) o.write(b, 0, n);
                    }
                }
            }
            java.util.List<File> found = new java.util.ArrayList<>();
            findAddonDirs(tmp, found);
            if (found.isEmpty()) throw new Exception("в архиве нет папки аддона с .toc");
            for (File addon : found) {
                File dst = new File(dir, addon.getName());
                OfflineServer.deleteTree(dst);
                if (!addon.renameTo(dst)) throw new Exception("не удалось установить " + addon.getName());
            }
        } finally {
            OfflineServer.deleteTree(tmp);
        }
    }

    private static void findAddonDirs(File d, java.util.List<File> out) {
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
}
