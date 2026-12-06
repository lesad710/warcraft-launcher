package com.wowee.launcher;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Environment;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FileWriter;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * The offline server: AzerothCore (authserver + worldserver) on a MariaDB, all on the phone, so
 * both WoW versions can play without the internet on 127.0.0.1.
 *
 * The executables ship in the APK as lib*.so (the only files an app may execute):
 * libmariadbd.so, libmariadbcli.so, libacauth.so, libacworld.so and the data extractors.
 *
 *   prepare()  once: the server's data from the player's client (DBC, maps, vmaps - AzerothCore's
 *              own extractors), the world database (AzerothCore's SQL, downloaded, imported by the
 *              server's updater), the account.
 *   start()    MariaDB, then authserver, then worldserver; ready when the world says so.
 *   stop()     the other way round, cleanly (the database must not be killed mid-write).
 *
 * One instance per launcher process (HubActivity, OfflineService); the processes it starts
 * live as long as that process - OfflineService keeps it in the foreground meanwhile.
 */
public final class OfflineServer {
    /** AzerothCore's SQL (data/sql/base + updates), a GitHub release asset of the launcher. */
    static final String SQL_URL =
        "https://github.com/" + Updater.REPO + "/releases/download/offline-db-2/acore-sql.zip";
    static final int DB_PORT = 3306;

    public interface Listener { void status(String text, int permille); }

    private static OfflineServer instance;
    public static synchronized OfflineServer get(Context c) {
        if (instance == null) instance = new OfflineServer(c.getApplicationContext());
        return instance;
    }

    private final Context ctx;
    private final SharedPreferences prefs;
    private volatile Listener listener;
    private volatile Process mysqld, auth, world;
    private volatile Writer worldConsole;
    private volatile boolean running, stopRequested;
    private final AtomicBoolean busy = new AtomicBoolean();
    private volatile String lastStatus = "";

    private OfflineServer(Context c) {
        ctx = c;
        prefs = c.getSharedPreferences("hub", Context.MODE_PRIVATE);
    }

    public void setListener(Listener l) { listener = l; }
    public boolean isRunning() {
        return running && world != null && world.isAlive() && worldReady
            && auth != null && auth.isAlive() && portOpen(3724) && portOpen(8085);
    }
    public boolean isBusy() { return busy.get(); }
    public boolean hasLiveProcesses() {
        return (mysqld != null && mysqld.isAlive())
            || (auth != null && auth.isAlive())
            || (world != null && world.isAlive());
    }
    public String lastStatus() { return lastStatus; }

    private void say(String s, int permille) {
        lastStatus = s;
        Listener l = listener;
        if (l != null) l.status(s, permille);
    }

    // ------------------------------------------------------------------ paths

    File home() { return new File(ctx.getFilesDir(), "offline"); }          // internal: the database
    File runtime() { return new File(home(), "runtime"); }
    File dbDir() { return new File(home(), "db"); }
    File etc() { return new File(home(), "etc"); }
    File tmp() { return new File(home(), "tmp"); }
    File ext() {                                                            // shared storage: big data, logs
        File e = ctx.getExternalFilesDir(null);
        return new File(e != null ? e : ctx.getFilesDir(), "offline");
    }
    File data() { return new File(ext(), "data"); }
    File logs() { return new File(ext(), "logs"); }
    File sqlDir() {
        File c = ctx.getExternalCacheDir();
        return new File(c != null ? c : ctx.getCacheDir(), "offline-sql");
    }
    private String lib(String name) { return new File(ctx.getApplicationInfo().nativeLibraryDir, name).getPath(); }

    public boolean installed() {
        // Play needs world+auth+mariadb+cli; preparation additionally needs the extractors.
        // A missing library used to surface as a bare ProcessBuilder exception with no log.
        for (String name : new String[] {"libacworld.so", "libacauth.so", "libmariadbd.so", "libmariadbcli.so",
                                         "libac_mapextract.so", "libac_vmapextract.so", "libac_vmapassemble.so"})
            if (!new File(lib(name)).isFile()) return false;
        return true;
    }
    public boolean dataReady() { return new File(data(), ".extracted").isFile(); }
    public boolean dbReady() { return new File(dbDir(), ".imported").isFile(); }
    public boolean prepared() { return dataReady() && dbReady(); }

    public String user() { return prefs.getString("offline_user", "player"); }
    public String password() { return prefs.getString("offline_pass", "player"); }

    // ------------------------------------------------------------------ LAN and server plugins

    /** LAN mode: bind to all interfaces and advertise this phone's Wi-Fi address to the clients. */
    boolean lan() { return prefs.getBoolean("offline_lan", false); }

    String lanAddress() {
        String saved = prefs.getString("offline_lan_ip", "");
        String ip = saved != null ? saved.trim() : "";
        String active = localIp();
        if (ip.matches("(?:[0-9]{1,3}\\.){3}[0-9]{1,3}")) {
            /* A saved Wi-Fi address stays valid only while that interface is up.
             * On mobile data the phone gets a different address; advertising the
             * old one made the client connect nowhere (and the realm vanished). */
            if (ip.equals(active) || !isLocalAddress(ip)) return ip;
        }
        return active;
    }

    /** True when this IPv4 address is currently assigned to one of the phone's interfaces. */
    private static boolean isLocalAddress(String ip) {
        try {
            java.util.Enumeration<java.net.NetworkInterface> nifs = java.net.NetworkInterface.getNetworkInterfaces();
            while (nifs != null && nifs.hasMoreElements()) {
                java.net.NetworkInterface nif = nifs.nextElement();
                if (!nif.isUp()) continue;
                java.util.Enumeration<java.net.InetAddress> addrs = nif.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    if (ip.equals(addrs.nextElement().getHostAddress())) return true;
                }
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    private static String localIp() {
        try {
            java.util.Enumeration<java.net.NetworkInterface> nifs = java.net.NetworkInterface.getNetworkInterfaces();
            while (nifs != null && nifs.hasMoreElements()) {
                java.net.NetworkInterface nif = nifs.nextElement();
                if (!nif.isUp() || nif.isLoopback() || nif.isVirtual()) continue;
                java.util.Enumeration<java.net.InetAddress> addrs = nif.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    java.net.InetAddress a = addrs.nextElement();
                    if (a instanceof java.net.Inet4Address && !a.isLoopbackAddress() && !a.isLinkLocalAddress())
                        return a.getHostAddress();
                }
            }
        } catch (Exception ignored) {
        }
        return "127.0.0.1";
    }

    /** User's server-side plugins: sql/*.sql is applied on start, conf/*.conf is appended to the configs. */
    File plugins() { return new File(ext(), "plugins"); }
    File pluginSql() { return new File(plugins(), "sql"); }
    File pluginConf() { return new File(plugins(), "conf"); }

    /** mod-playerbots is compiled into worldserver; this only enables it and keeps its database in sync. */
    boolean bots() { return prefs.getBoolean("offline_bots", true); }

    // ------------------------------------------------------------------ helpers

    private void unpackRuntime() throws Exception {
        File stamp = new File(runtime(), ".unpacked");
        long installed = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0).lastUpdateTime;
        if (stamp.isFile() && stamp.lastModified() >= installed) return;
        deleteTree(runtime());
        unzip(ctx.getAssets().open("offline-runtime.zip"), runtime(), null);
        stamp.createNewFile();
    }

    interface Progress { void at(long done, long total); }

    private static void unzip(InputStream in, File dir, Progress p) throws Exception {
        dir.mkdirs();
        String root = dir.getCanonicalPath() + File.separator;
        byte[] buf = new byte[1 << 16];
        long n = 0;
        try (ZipInputStream z = new ZipInputStream(in)) {
            ZipEntry e;
            while ((e = z.getNextEntry()) != null) {
                File f = new File(dir, e.getName());
                if (!f.getCanonicalPath().startsWith(root)) continue;
                if (e.isDirectory()) { f.mkdirs(); continue; }
                f.getParentFile().mkdirs();
                try (OutputStream o = new FileOutputStream(f)) {
                    int k;
                    while ((k = z.read(buf)) > 0) o.write(buf, 0, k);
                }
                if (p != null && (++n & 63) == 0) p.at(n, 0);
            }
        }
    }

    /** Delete a file or folder tree. Symbolic links are removed, never followed, and a dangling one (the APK's
     *  library folder moves on every update, leaving files/kiln/bin's links pointing nowhere) counts as present:
     *  File.exists() follows links and calls it absent, so the old code left it behind (symlink: EEXIST). */
    static void deleteTree(File f) {
        if (f == null) return;
        java.nio.file.Path p = f.toPath();
        java.nio.file.LinkOption nofollow = java.nio.file.LinkOption.NOFOLLOW_LINKS;
        if (!java.nio.file.Files.exists(p, nofollow)) return;
        File[] kids = java.nio.file.Files.isDirectory(p, nofollow) ? f.listFiles() : null;
        if (kids != null) for (File k : kids) deleteTree(k);
        f.delete();
    }

    private static void writeText(File f, String s) throws Exception {
        f.getParentFile().mkdirs();
        try (Writer w = new OutputStreamWriter(new FileOutputStream(f), StandardCharsets.UTF_8)) { w.write(s); }
    }

    /** AzerothCore's .dist with our values (the same rule as offline/tools/mkconf.py). */
    private void writeConf(String dist, File out, Map<String, String> over) throws Exception {
        StringBuilder sb = new StringBuilder();
        java.util.Set<String> seen = new java.util.HashSet<>();
        Pattern key = Pattern.compile("^([A-Za-z][A-Za-z0-9_.]*)\\s*=");
        try (BufferedReader r = new BufferedReader(new InputStreamReader(
                new FileInputStream(new File(runtime(), "conf/" + dist)), StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                Matcher m = key.matcher(line);
                if (m.find() && over.containsKey(m.group(1))) {
                    line = m.group(1) + " = " + over.get(m.group(1));
                    seen.add(m.group(1));
                }
                sb.append(line).append('\n');
            }
        }
        for (Map.Entry<String, String> e : over.entrySet())
            if (!seen.contains(e.getKey())) sb.append(e.getKey()).append(" = ").append(e.getValue()).append('\n');
        writeText(out, sb.toString());
    }

    private static String q(String s) { return "\"" + s + "\""; }

    private void writeConfigs(boolean importing) throws Exception {
        writeConfigs(importing, bots());
    }

    /** `botsOn` is false during the first import: the playerbots schema is installed only after
     *  the worldserver's updater has created acore_characters (its SQL updates `guild`), and the
     *  module must not query its still empty tables while the base databases are being filled. */
    private void writeConfigs(boolean importing, boolean botsOn) throws Exception {
        String db = "127.0.0.1;" + DB_PORT + ";acore;acore;";
        Map<String, String> common = new LinkedHashMap<>();
        common.put("LogsDir", q(logs().getPath()));
        common.put("TempDir", q(tmp().getPath()));
        common.put("SourceDirectory", q(sqlDir().getPath()));
        common.put("MySQLExecutable", q(lib("libmariadbcli.so")));
        // the updater reads the SQL tree: only while importing (it is deleted afterwards)
        common.put("Updates.EnableDatabases", importing ? "7" : "0");
        common.put("Updates.AutoSetup", importing ? "1" : "0");
        common.put("Updates.ExceptionShutdownDelay", "10000");
        common.put("LoginDatabaseInfo", q(db + "acore_auth"));

        String bind = lan() ? "0.0.0.0" : "127.0.0.1";
        Map<String, String> a = new LinkedHashMap<>(common);
        a.put("BindIP", q(bind));
        File authConf = new File(etc(), "authserver.conf");
        writeConf("authserver.conf.dist", authConf, a);
        appendPluginConf(authConf, "authserver.conf");

        Map<String, String> w = new LinkedHashMap<>(common);
        w.put("DataDir", q(data().getPath()));
        w.put("WorldDatabaseInfo", q(db + "acore_world"));
        w.put("CharacterDatabaseInfo", q(db + "acore_characters"));
        w.put("BindIP", q(bind));
        w.put("Console.Enable", "1");
        w.put("Warden.Enabled", "0");          // the phone's clients answer no Warden
        w.put("MoveMaps.Enable", "0");         // no mmaps (hours to generate on a phone)
        w.put("MapUpdate.Threads", "2");
        w.put("ThreadPool", "2");
        w.put("PlayerLimit", "10");
        // AzerothCore tells the client about objects (camps, chests, NPCs) only this far: its default
        // 100 yd made tents pop up close by; 200 still keeps a phone's worldserver light (max 250)
        w.put("Visibility.Distance.Continents", "200");
        w.put("Visibility.Distance.Instances", "200");
        w.put("Motd", q("Офлайн-сервер на телефоне"));
        /* The module config would be read from the build machine's install prefix (_CONF_DIR is
         * compiled in), so put all Playerbots keys into worldserver.conf, which we pass with -c. */
        w.putAll(botSettings(botsOn));
        File worldConf = new File(etc(), "worldserver.conf");
        writeConf("worldserver.conf.dist", worldConf, w);
        appendPluginConf(worldConf, "worldserver.conf");
    }

    /** Bot settings as keys of worldserver.conf (the only config worldserver actually reads here). */
    private Map<String, String> botSettings(boolean on) {
        /* A populated world for solo play: bots level and gear on their own, group with the player,
         * run dungeons/raids through LFG and guilds and spread over the world (not only one zone).
         * 20 is a phone-friendly compromise: enough for 5-mans and a 10/25-man raid, far lighter
         * than the module's default 500. */
        int count = Math.max(1, Math.min(50, prefs.getInt("bots_count", 20)));
        Map<String, String> m = new LinkedHashMap<>();
        m.put("PlayerbotsDatabaseInfo", q("127.0.0.1;" + DB_PORT + ";acore;acore;acore_playerbots"));
        m.put("PlayerbotsDatabase.WorkerThreads", "1");
        m.put("PlayerbotsDatabase.SynchThreads", "2");
        // The module's SQL updater looks for SourceDirectory/modules/mod-playerbots, which the
        // phone does not have: all its SQL is already in bots-setup.sql, so keep the updater off.
        m.put("Playerbots.Updates.EnableDatabases", "0");
        m.put("Playerbots.Updates.AutoSetup", "0");
        m.put("Playerbots.Enabled", on ? "1" : "0");
        m.put("Playerbots.MinRandomBots", on ? Integer.toString(count) : "0");
        m.put("Playerbots.MaxRandomBots", on ? Integer.toString(count) : "0");
        m.put("Playerbots.RandomBotAutologin", on && prefs.getBoolean("bots_autologin", true) ? "1" : "0");
        m.put("Playerbots.RandomBotConcentrateInPlayerZone", prefs.getBoolean("bots_near", false) ? "1" : "0");
        m.put("Playerbots.SyncLevelWithPlayers", prefs.getBoolean("bots_sync_level", false) ? "1" : "0");
        m.put("Playerbots.RandomBotMinLevel", Integer.toString(Math.max(1, Math.min(80, prefs.getInt("bots_min_level", 1)))));
        m.put("Playerbots.RandomBotMaxLevel", Integer.toString(Math.max(1, Math.min(80, prefs.getInt("bots_max_level", 80)))));
        // Progression and group content.
        m.put("Playerbots.EnableNewRpgStrategy", on ? "1" : "0");
        m.put("Playerbots.AutoDoQuests", on ? "1" : "0");
        m.put("Playerbots.SyncQuestWithPlayer", "1");
        m.put("Playerbots.LevelBrackets.Enabled", on ? "1" : "0");
        m.put("Playerbots.RandomBotGroupNearby", on ? "1" : "0");
        m.put("Playerbots.RandomBotInvitePlayer", on ? "1" : "0");
        m.put("Playerbots.RandomBotJoinLfg", on ? "1" : "0");
        m.put("Playerbots.RandomBotJoinLfgOutleveledExpansion", "1");
        m.put("Playerbots.RandomBotJoinBG", on ? "1" : "0");
        m.put("Playerbots.RandomBotAutoJoinBGWSCount", on ? "1" : "0");
        m.put("Playerbots.RandomBotAutoJoinBGABCount", on ? "1" : "0");
        m.put("Playerbots.RandomBotAutoJoinBGEYCount", on ? "1" : "0");
        m.put("Playerbots.AllowGuildBots", on ? "1" : "0");
        m.put("Playerbots.RandomBotGuildCount", on ? "20" : "0");
        m.put("Playerbots.RandomBotArenaTeam2v2Count", on ? "5" : "0");
        m.put("Playerbots.RandomBotArenaTeam3v3Count", on ? "3" : "0");
        m.put("Playerbots.RandomBotArenaTeam5v5Count", on ? "1" : "0");
        // Cheats let bots afford and survive raids; gear upgrades up to epic.
        m.put("Playerbots.BotCheats", q("gold,food,taxi,raid,health,mana,power"));
        m.put("Playerbots.AutoGearCommand", "1");
        m.put("Playerbots.AutoGearBisCommand", "1");
        m.put("Playerbots.AutoGearQualityLimit", "4");
        return m;
    }

    /** Rewrites the configs after the player changes the bot settings. */
    public void writeBotConfig() {
        try {
            writeConfigs(false);
        } catch (Exception e) {
            android.util.Log.w("OfflineServer", "bot config", e);
        }
    }

    /** A plugin config overrides the generated one: it is appended last, so its keys win. */
    private void appendPluginConf(File out, String name) throws Exception {
        File extra = new File(pluginConf(), name);
        if (!extra.isFile()) return;
        String text = new String(java.nio.file.Files.readAllBytes(extra.toPath()), StandardCharsets.UTF_8);
        writeText(out, new String(java.nio.file.Files.readAllBytes(out.toPath()), StandardCharsets.UTF_8)
            + "\n# --- plugins/" + name + " ---\n" + text + "\n");
    }

    /** Runs to the end, each output line to `lines` (and the log). Returns the exit code. */
    private int run(List<String> cmd, File cwd, File log, java.util.function.Consumer<String> lines) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(cwd).redirectErrorStream(true);
        Process p = pb.start();
        // vmap4_extractor asks «<press return to exit>» through scanf when it finds a stale
        // Buildings/dir(_bin). With an open pipe and nobody writing, that blocks forever and the
        // whole preparation hangs on «здания (vmaps)» with no progress. EOF makes it continue.
        p.getOutputStream().close();
        log.getParentFile().mkdirs();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()));
             FileWriter w = new FileWriter(log)) {
            StringBuilder chunk = new StringBuilder();
            int ch;
            while ((ch = r.read()) != -1) {
                if (stopRequested) { p.destroy(); break; }
                if (ch == '\r' || ch == '\n') {
                    String line = chunk.toString();
                    chunk.setLength(0);
                    if (!line.isEmpty()) { w.write(line); w.write('\n'); if (lines != null) lines.accept(line); }
                } else {
                    chunk.append((char) ch);
                }
            }
        }
        return p.waitFor();
    }

    /** A long-running server: output to its log; `watch` sees each line (on a thread). */
    private Process launch(List<String> cmd, File log, java.util.function.Consumer<String> watch) throws Exception {
        log.getParentFile().mkdirs();
        // Open the log before starting the child. If the file cannot be created we still
        // have to drain stdout, otherwise the 64 KB pipe fills and the server looks hung.
        FileWriter opened;
        try {
            opened = new FileWriter(log);
        } catch (Exception e) {
            opened = null;
            android.util.Log.e("OfflineServer", "cannot open " + log, e);
        }
        final FileWriter writer = opened;
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(home()).redirectErrorStream(true);
        final Process p;
        try {
            p = pb.start();
        } catch (Exception e) {
            if (writer != null) try { writer.close(); } catch (Exception ignored) { }
            throw e;
        }
        Thread t = new Thread(() -> {
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                String line;
                while ((line = r.readLine()) != null) {
                    if (writer != null) {
                        try {
                            writer.write(line);
                            writer.write('\n');
                            writer.flush();
                        } catch (Exception e) {
                            android.util.Log.e("OfflineServer", "cannot write " + log, e);
                        }
                    }
                    if (watch != null) watch.accept(line);
                }
            } catch (Exception e) {
                android.util.Log.e("OfflineServer", "log pump " + log, e);
            } finally {
                if (writer != null) {
                    try { writer.close(); } catch (Exception ignored) { }
                }
            }
        }, "offline-log");
        t.setDaemon(true);
        t.start();
        return p;
    }

    private static boolean portOpen(int port) {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress("127.0.0.1", port), 300);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private void waitFor(java.util.function.BooleanSupplier ok, int seconds, String what, Process p) throws Exception {
        for (int i = 0; i < seconds * 4; i++) {
            if (stopRequested) throw new Exception("остановлено");
            // A foreign process may already own the port. Never accept its open
            // socket as proof that the server we just launched is ready.
            if (p != null && !p.isAlive()) throw new Exception(what + " завершился с кодом " + p.exitValue() + " (см. " + logs() + ")");
            if (ok.getAsBoolean()) return;
            Thread.sleep(250);
        }
        throw new Exception(what + " не запустился за " + seconds + " с (см. " + logs() + ")");
    }

    // ------------------------------------------------------------------ the database

    private List<String> mysqldArgs() {
        List<String> c = new ArrayList<>();
        String rt = runtime().getPath();
        c.add(lib("libmariadbd.so"));
        c.add("--no-defaults");
        c.add("--basedir=" + rt + "/db");
        c.add("--datadir=" + dbDir().getPath());
        c.add("--lc-messages-dir=" + rt + "/db/share");
        c.add("--character-sets-dir=" + rt + "/db/share/charsets");
        c.add("--tmpdir=" + tmp().getPath());
        c.add("--max_allowed_packet=64M");
        c.add("--innodb-buffer-pool-size=128M");
        c.add("--performance-schema=OFF");
        c.add("--skip-log-bin");
        return c;
    }

    private void initDatabase() throws Exception {
        if (new File(dbDir(), "mysql").isDirectory()) return;
        say("База данных: создание", -1);
        deleteTree(dbDir());
        dbDir().mkdirs();
        tmp().mkdirs();
        List<String> c = mysqldArgs();
        c.add("--bootstrap");
        c.add("--log-warnings=0");
        c.add("--enforce-storage-engine=");
        ProcessBuilder pb = new ProcessBuilder(c).directory(home()).redirectErrorStream(true)
            .redirectInput(new File(runtime(), "db/bootstrap.sql"))
            .redirectOutput(new File(logs(), "mariadb-bootstrap.log"));
        logs().mkdirs();
        int rc = pb.start().waitFor();
        if (rc != 0) {
            deleteTree(dbDir());
            throw new Exception("не удалось создать базу данных (код " + rc + ", " + logs() + "/mariadb-bootstrap.log)");
        }
    }

    private void startDatabase() throws Exception {
        if (mysqld != null && mysqld.isAlive() && portOpen(DB_PORT)) return;
        if (portOpen(DB_PORT)) throw new Exception("порт " + DB_PORT + " уже занят другим приложением");
        say("База данных: запуск", -1);
        tmp().mkdirs();
        List<String> c = mysqldArgs();
        c.add("--socket=" + new File(home(), "mysqld.sock").getPath());
        c.add("--pid-file=" + new File(home(), "mysqld.pid").getPath());
        c.add("--port=" + DB_PORT);
        c.add("--bind-address=127.0.0.1");
        c.add("--skip-name-resolve");
        mysqld = launch(c, new File(logs(), "mariadb.log"), null);
        final Process p = mysqld;
        waitFor(() -> portOpen(DB_PORT), 180, "MariaDB", p);
    }

    /** SQL through the server's own client (the realm's name, accounts). */
    private int sql(String statement) throws Exception {
        List<String> c = new ArrayList<>();
        c.add(lib("libmariadbcli.so"));
        c.add("--no-defaults");
        c.add("-h127.0.0.1");
        c.add("-P" + DB_PORT);
        c.add("-uacore");
        c.add("-pacore");
        c.add("--default-character-set=utf8mb4");
        c.add("-e");
        c.add(statement);
        return run(c, home(), new File(logs(), "sql.log"), null);
    }

    /** SELECT rows for the launcher's Players/Accounts screens (tab-separated values). */
    public List<String[]> query(String statement) {
        List<String[]> rows = new ArrayList<>();
        List<String> c = new ArrayList<>();
        c.add(lib("libmariadbcli.so"));
        c.add("--no-defaults");
        c.add("-N");
        c.add("-B");
        c.add("-h127.0.0.1");
        c.add("-P" + DB_PORT);
        c.add("-uacore");
        c.add("-pacore");
        c.add("--default-character-set=utf8mb4");
        c.add("-e");
        c.add(statement);
        try {
            logs().mkdirs();
            run(c, home(), new File(logs(), "query.log"), line -> rows.add(line.split("\t", -1)));
        } catch (Exception e) {
            android.util.Log.w("OfflineServer", "query", e);
        }
        return rows;
    }

    /** GM level for an account: 0 player, 2 GM, 3 administrator, on every realm. */
    public boolean setGmLevel(int accountId, int gm) {
        try {
            sql("DELETE FROM acore_auth.account_access WHERE id=" + accountId + " AND RealmID=-1");
            sql("INSERT INTO acore_auth.account_access (id, gmlevel, RealmID, comment) VALUES ("
                + accountId + "," + gm + ",-1,'из лаунчера')");
            return true;
        } catch (Exception e) {
            android.util.Log.w("OfflineServer", "setGmLevel", e);
            return false;
        }
    }

    /** Creates an account through the worldserver console (it hashes the password correctly). */
    public boolean createAccount(String user, String pass) {
        if (user == null || !user.matches("[A-Za-z0-9_]{3,16}") || pass == null || pass.isEmpty()) return false;
        command("account create " + user + " " + pass);
        command("account set password " + user + " " + pass + " " + pass);
        return true;
    }

    // ------------------------------------------------------------------ the servers

    private void startAuth() throws Exception {
        if (auth != null && auth.isAlive()) return;
        say("Сервер входа: запуск", -1);
        List<String> c = new ArrayList<>();
        c.add(lib("libacauth.so"));
        c.add("-c");
        c.add(new File(etc(), "authserver.conf").getPath());
        auth = launch(c, new File(logs(), "authserver.out"), null);
        feedYes(auth);
        final Process p = auth;
        waitFor(() -> portOpen(3724), 300, "authserver", p);
    }

    private volatile boolean worldReady;

    private void startWorld(String phase) throws Exception {
        if (world != null && world.isAlive() && worldReady) return;
        worldReady = false;
        say(phase, -1);
        List<String> c = new ArrayList<>();
        c.add(lib("libacworld.so"));
        c.add("-c");
        c.add(new File(etc(), "worldserver.conf").getPath());
        final Pattern update = Pattern.compile("Applying (update|'|file)");
        final int[] applied = {0};
        world = launch(c, new File(logs(), "worldserver.out"), line -> {
            if (line.contains(") ready...")) worldReady = true;
            else if (update.matcher(line).find() && (++applied[0] % 25) == 0)
                say(phase + "\nПрименено файлов: " + applied[0], -1);
            else if (line.startsWith("Loading ") || line.startsWith(">> Loaded"))
                lastStatus = phase + "\n" + line;
        });
        worldConsole = new OutputStreamWriter(world.getOutputStream(), StandardCharsets.UTF_8);
        // "Database ... does not exist. Do you want to create it?" - the updater asks on stdin
        for (int i = 0; i < 3; i++) worldConsole.write("yes\n");
        worldConsole.flush();
        final Process p = world;
        waitFor(() -> worldReady && portOpen(8085), 3600, "worldserver", p);
    }

    /** authserver also asks before creating its database. */
    private static void feedYes(Process p) {
        try {
            Writer w = new OutputStreamWriter(p.getOutputStream(), StandardCharsets.UTF_8);
            w.write("yes\nyes\n");
            w.flush();
        } catch (Exception ignored) {
        }
    }

    /** A worldserver console command (.account create ...). */
    public synchronized boolean command(String cmd) {
        try {
            Writer w = worldConsole;
            if (w != null) { w.write(cmd + "\n"); w.flush(); return true; }
        } catch (Exception e) {
            android.util.Log.w("OfflineServer", "world command " + cmd, e);
        }
        return false;
    }

    private void ensureAccount() {
        String u = user().trim(), pw = password();
        if (u.isEmpty() || pw.isEmpty()) return;
        if (!command("account create " + u + " " + pw))  // "already exists" is harmless
            android.util.Log.w("OfflineServer", "account create: world console unavailable");
        if (!command("account set password " + u + " " + pw + " " + pw))
            android.util.Log.w("OfflineServer", "account password: world console unavailable");
    }

    // ------------------------------------------------------------------ the public steps

    /** One-time preparation, on a background thread. Returns null or the error. */
    public String prepare(File clientRoot) {
        if (!busy.compareAndSet(false, true)) return "уже идёт";
        stopRequested = false;
        try {
            if (!installed()) return "в этой сборке нет офлайн-сервера";
            unpackRuntime();
            if (!dataReady()) extractData(clientRoot);
            if (!dbReady()) importDatabase();
            say("✔ Офлайн-сервер готов", 1000);
            return null;
        } catch (Exception e) {
            return stopRequested ? "Остановлено. Нажмите «Подготовить», чтобы продолжить." : e.getMessage();
        } finally {
            stopProcesses();
            busy.set(false);
        }
    }

    private void extractData(File clientRoot) throws Exception {
        File dataDirClient = new File(clientRoot, "Data");
        if (!dataDirClient.isDirectory()) throw new Exception("нет папки Data в " + clientRoot);
        File d = data();
        d.mkdirs();
        // 1. DBC and maps (map_extractor), the part with progress: "Extract <map> (n/total)"
        final Pattern step = Pattern.compile("\\((\\d+)/(\\d+)\\)");
        if (!new File(d, ".maps").isFile()) {
            say("Данные сервера: DBC и карты", 0);
            List<String> c = new ArrayList<>();
            c.add(lib("libac_mapextract.so"));
            c.add("-i");
            c.add(clientRoot.getPath());
            c.add("-o");
            c.add(d.getPath());
            int rc = run(c, d, new File(logs(), "map_extractor.log"), line -> {
                Matcher m = step.matcher(line);
                if (m.find()) {
                    long n = Long.parseLong(m.group(1)), t = Long.parseLong(m.group(2));
                    say("Данные сервера: карты " + n + " из " + t, (int) (n * 500 / Math.max(1, t)));
                }
            });
            if (rc != 0 || stopRequested) throw new Exception("извлечение карт не удалось (код " + rc + ")");
            new File(d, ".maps").createNewFile();
        }
        // 2. vmaps: the buildings' geometry (line of sight, indoors)
        if (!new File(d, ".vmaps").isFile()) {
            say("Данные сервера: здания (vmaps)", 550);
            /* A previous interrupted run leaves Buildings/dir and dir_bin behind; the extractor then
             * prints a prompt and blocks on scanf instead of extracting. Clear them before every run. */
            File buildings = new File(d, "Buildings");
            deleteTree(new File(buildings, "dir"));
            deleteTree(new File(buildings, "dir_bin"));
            List<String> c = new ArrayList<>();
            c.add(lib("libac_vmapextract.so"));
            c.add("-d");
            c.add(dataDirClient.getPath());
            /* The extractor has no (n/total) counter - it prints «Extracting <file>» per WMO and a row
             * of '#' per map. Report the real file count and advance the bar so vmap work is visible. */
            final int[] files = { 0 };
            int rc = run(c, d, new File(logs(), "vmap_extractor.log"), line -> {
                if (line.startsWith("Extracting ")) {
                    int n = ++files[0];
                    say("Данные сервера: здания (vmaps), файлов " + n, 550 + Math.min(249, n / 8));
                }
            });
            if (rc != 0 || stopRequested) throw new Exception("извлечение зданий не удалось (код " + rc + ")");
            say("Данные сервера: сборка vmaps", 800);
            File vm = new File(d, "vmaps");
            vm.mkdirs();
            c = new ArrayList<>();
            c.add(lib("libac_vmapassemble.so"));
            c.add("Buildings");
            c.add("vmaps");
            rc = run(c, d, new File(logs(), "vmap_assembler.log"), null);
            if (rc != 0 || stopRequested) throw new Exception("сборка vmaps не удалась (код " + rc + ")");
            deleteTree(new File(d, "Buildings"));
            new File(d, ".vmaps").createNewFile();
        }
        new File(d, ".extracted").createNewFile();
    }

    private void downloadSql() throws Exception {
        File dir = sqlDir();
        if (new File(dir, ".complete").isFile()) return;
        deleteTree(dir);
        dir.mkdirs();
        File zip = new File(dir.getParentFile(), "acore-sql.zip");
        File part = new File(dir.getParentFile(), "acore-sql.zip.part");
        deleteTree(part);
        /* A repack build carries its own world SQL; /sdcard/Wow/offline-sql.zip lets it
         * be installed without republishing the release asset. */
        File local = localSqlArchive();
        if (local != null && local.isFile()) {
            say("База мира: локальный SQL", -1);
            try (InputStream in = new FileInputStream(local); OutputStream o = new FileOutputStream(part)) {
                byte[] b = new byte[1 << 16];
                int k;
                while ((k = in.read(b)) > 0) {
                    if (stopRequested) throw new Exception("остановлено");
                    o.write(b, 0, k);
                }
            }
        } else {
        say("База мира: загрузка SQL", 0);
        HttpURLConnection http = (HttpURLConnection) new URL(SQL_URL).openConnection();
        http.setInstanceFollowRedirects(true);
        http.setConnectTimeout(15000);
        http.setReadTimeout(30000);
        http.setRequestProperty("User-Agent", "warcraft-launcher");
        if (http.getResponseCode() != 200)
            throw new Exception("не удалось скачать базу мира (HTTP " + http.getResponseCode() + "), нужен интернет");
        long total = http.getContentLengthLong(), done = 0, shown = 0;
        try (InputStream in = http.getInputStream(); OutputStream o = new FileOutputStream(part)) {
            byte[] b = new byte[1 << 16];
            int k;
            while ((k = in.read(b)) > 0) {
                if (stopRequested) throw new Exception("остановлено");
                o.write(b, 0, k);
                done += k;
                if (done - shown > (1 << 20)) {
                    shown = done;
                    say("База мира: загрузка " + done / 1048576 + (total > 0 ? " из " + total / 1048576 : "") + " МБ",
                        total > 0 ? (int) (done * 1000 / total) : -1);
                }
            }
        } finally {
            http.disconnect();
        }
        if (total > 0 && done != total) throw new Exception("SQL скачался не полностью: " + done + " из " + total + " байт");
        }
        if (!part.renameTo(zip)) throw new Exception("не удалось завершить загрузку SQL");
        say("База мира: распаковка", -1);
        try (InputStream in = new FileInputStream(zip)) {
            unzip(in, dir, null);
        }
        // The published acore-sql.zip keeps AzerothCore's layout: data/sql/base and
        // data/sql/updates. Older local archives used bare base/updates; accept both, but
        // SourceDirectory stays sqlDir() because updates_include rows use $/data/sql/...
        File sqlRoot = new File(dir, "data/sql");
        if (!sqlRoot.isDirectory()) sqlRoot = dir;
        if (!hasSql(new File(sqlRoot, "base")) || !hasSql(new File(sqlRoot, "updates")))
            throw new Exception("в SQL-архиве нет полного набора base/updates");
        zip.delete();
        new File(dir, ".complete").createNewFile();
    }

    /** A world SQL archive pushed with the build: /sdcard/Wow/offline-sql.zip or app storage. */
    private File localSqlArchive() {
        File shared = new File(Environment.getExternalStorageDirectory(), "Wow/offline-sql.zip");
        if (shared.isFile()) return shared;
        File direct = new File(Environment.getExternalStorageDirectory(), "offline-sql.zip");
        if (direct.isFile()) return direct;
        File ext = ctx.getExternalFilesDir(null);
        return ext != null ? new File(ext, "offline-sql.zip") : null;
    }

    private static boolean hasSql(File dir) {
        File[] files = dir.listFiles();
        if (files == null) return false;
        for (File f : files) {
            if (f.isDirectory() && hasSql(f)) return true;
            if (f.isFile() && f.getName().toLowerCase().endsWith(".sql")) return true;
        }
        return false;
    }

    /** The address the auth server advertises in SMSG_REALM_LIST: the world IP the client connects to.
     *  flag=0 is essential: authserver ORs REALM_FLAG_OFFLINE on every start, and a worldserver that
     *  crashed before announcing readiness leaves VERSION_MISMATCH set. Together they make flag 3,
     *  the realm is filtered out and authserver exits with code 1. */
    private void updateRealm() throws Exception {
        String host = lan() ? lanAddress() : "127.0.0.1";
        // id=1 may be missing on a half-restored auth DB. UPDATE ... WHERE id=1 then
        // affects zero rows and exits 0, while authserver still ORs REALM_FLAG_OFFLINE
        // and exits 1 because the realm query returns nothing.
        int rc = sql("INSERT INTO acore_auth.realmlist "
            + "(id,name,address,localAddress,localSubnetMask,port,icon,flag) VALUES "
            + "(1,'Офлайн','" + host + "','" + host + "','255.255.255.0',8085,0,0) "
            + "ON DUPLICATE KEY UPDATE name=VALUES(name), address=VALUES(address), "
            + "localAddress=VALUES(localAddress), localSubnetMask=VALUES(localSubnetMask), "
            + "port=VALUES(port), icon=VALUES(icon), flag=0");
        if (rc != 0)
            throw new Exception("не удалось сбросить флаг реалма (код " + rc + ", см. " + logs() + "/sql.log)");
        List<String[]> rows = query("SELECT COUNT(*) FROM acore_auth.realmlist WHERE flag <> 3");
        if (rows.isEmpty() || rows.get(0).length == 0 || "0".equals(rows.get(0)[0]))
            throw new Exception("реалм не появился в acore_auth.realmlist (см. " + logs() + "/query.log)");
    }

    /** True when the status is a failure that must survive the next refresh, not a normal phase. */
    static boolean looksLikeFailure(String s) {
        if (s == null || s.isEmpty()) return false;
        return s.startsWith("Мир сервера") || s.contains(" завершился")
            || s.contains("не запустился") || s.startsWith("Остановлено")
            || s.startsWith("Не подготовлен") || s.startsWith("В этой сборке");
    }

    /** Feeds one SQL file to the bundled MariaDB client. */
    private void applySqlFile(File f) throws Exception {
        List<String> c = new ArrayList<>();
        c.add(lib("libmariadbcli.so"));
        c.add("--no-defaults");
        c.add("-h127.0.0.1");
        c.add("-P" + DB_PORT);
        c.add("-uacore");
        c.add("-pacore");
        c.add("--default-character-set=utf8mb4");
        logs().mkdirs();
        ProcessBuilder pb = new ProcessBuilder(c).directory(home()).redirectErrorStream(true)
            .redirectInput(f).redirectOutput(new File(logs(), f.getName() + ".log"));
        int rc = pb.start().waitFor();
        if (rc != 0) throw new Exception("SQL " + f.getName() + " не применился (код " + rc + ", см. logs)");
    }

    /** True when mod-playerbots' own schema really exists. The stamp alone is not enough: older
     * installs created it while bots-setup.sql was missing (or the DB was rebuilt), and worldserver
     * then died with «Unknown database 'acore_playerbots'» on every start. */
    private boolean botsDbExists() {
        List<String[]> rows = query("SELECT SCHEMA_NAME FROM INFORMATION_SCHEMA.SCHEMATA "
            + "WHERE SCHEMA_NAME='acore_playerbots'");
        return !rows.isEmpty() && "acore_playerbots".equals(rows.get(0)[0]);
    }

    /** An empty schema is just as fatal as a missing one: a half-applied SQL bundle leaves
     *  worldserver with no tables. The bundle starts with ai_playerbot_texts and only then
     *  writes to acore_characters/acore_world; an older report died midway with
     *  «Unknown database 'acore_characters'», which still left ai_playerbot_texts behind.
     *  So require its first and its last table, or a broken install would never be repaired. */
    private boolean botsDbReady() {
        List<String[]> rows = query("SELECT TABLE_NAME FROM INFORMATION_SCHEMA.TABLES "
            + "WHERE TABLE_SCHEMA='acore_playerbots' AND TABLE_NAME='ai_playerbot_texts'");
        if (rows.isEmpty() || !"ai_playerbot_texts".equals(rows.get(0)[0])) return false;
        rows = query("SELECT TABLE_NAME FROM INFORMATION_SCHEMA.TABLES "
            + "WHERE TABLE_SCHEMA='acore_world' AND TABLE_NAME='playerbots_rpg_races'");
        return !rows.isEmpty() && "playerbots_rpg_races".equals(rows.get(0)[0]);
    }

    /** Seed only acore_playerbots before the first worldserver start. The module's
     *  DatabaseScript prepares every playerbots statement before the world updater
     *  creates acore_characters/acore_world, so an empty schema kills the import. */
    private void installBotsSchemaOnly() throws Exception {
        File sql = new File(runtime(), "bots-setup.sql");
        if (!sql.isFile()) throw new Exception("нет SQL базы ботов — переустановите APK");
        File only = new File(runtime(), "bots-playerbots-only.sql");
        try (BufferedReader r = new BufferedReader(new InputStreamReader(
                 new FileInputStream(sql), StandardCharsets.UTF_8));
             java.io.BufferedWriter w = new java.io.BufferedWriter(new java.io.OutputStreamWriter(
                 new FileOutputStream(only), StandardCharsets.UTF_8))) {
            boolean inBots = false;
            String line;
            w.write("USE acore_playerbots;\n");
            while ((line = r.readLine()) != null) {
                String t = line.trim();
                if (t.regionMatches(true, 0, "USE ", 0, 4)) {
                    inBots = t.equalsIgnoreCase("USE acore_playerbots;");
                    continue;
                }
                if (inBots) {
                    w.write(line);
                    w.newLine();
                }
            }
        }
        applySqlFile(only);
        only.delete();
    }

    /** Stop only worldserver, leaving MariaDB/auth alive for the bot bundle install. */
    private void stopWorld() {
        Process p = world;
        world = null;
        worldReady = false;
        worldConsole = null;
        if (p == null) return;
        p.destroy();
        try {
            p.waitFor(10, java.util.concurrent.TimeUnit.SECONDS);
        } catch (Exception ignored) {
            p.destroyForcibly();
        }
    }

    /** One-time install (or repair) of the playerbots database. The SQL is shipped in
     *  offline-runtime.zip; CREATE DATABASE has no IF NOT EXISTS, so a broken schema is dropped. */
    private void ensureBotsDb() throws Exception {
        File stamp = new File(dbDir(), ".bots");
        if (botsDbReady()) { stamp.createNewFile(); return; }
        File sql = new File(runtime(), "bots-setup.sql");
        if (!sql.isFile()) throw new Exception("нет SQL базы ботов — переустановите APK");
        // bots-setup.sql also writes to acore_characters (it updates the base `guild` table)
        // and acore_world, so those schemas and their base tables have to exist already.
        createSchemas();
        if (botsDbExists()) {
            say("База ботов: восстановление", -1);
            sql("DROP DATABASE IF EXISTS acore_playerbots");
        } else {
            say("База ботов: установка (один раз)", -1);
        }
        applySqlFile(sql);
        if (!botsDbReady()) throw new Exception("база ботов не создалась (см. logs/bots-setup.sql.log)");
        stamp.createNewFile();
    }

    /** Applies the player's SQL plugins on every start (custom NPCs, items, bot databases, ...). */
    private void applyPlugins() throws Exception {
        File[] files = pluginSql().listFiles((d, n) -> n.toLowerCase().endsWith(".sql"));
        if (files == null || files.length == 0) return;
        java.util.Arrays.sort(files);
        for (File f : files) {
            say("Плагин сервера: " + f.getName(), -1);
            List<String> c = new ArrayList<>();
            c.add(lib("libmariadbcli.so"));
            c.add("--no-defaults");
            c.add("-h127.0.0.1");
            c.add("-P" + DB_PORT);
            c.add("-uacore");
            c.add("-pacore");
            c.add("--default-character-set=utf8mb4");
            logs().mkdirs();
            ProcessBuilder pb = new ProcessBuilder(c).directory(home()).redirectErrorStream(true)
                .redirectInput(f).redirectOutput(new File(logs(), "plugin-" + f.getName() + ".log"));
            int rc = pb.start().waitFor();
            if (rc != 0) throw new Exception("плагин " + f.getName() + " не применился (код " + rc + ", см. logs)");
        }
    }

    /** The four empty schemas. The worldserver's module loader opens the playerbots pool before
     *  its own updater runs, so that database has to exist even while playerbots are off. */
    private void createSchemas() throws Exception {
        int rc = sql("CREATE DATABASE IF NOT EXISTS acore_auth; "
            + "CREATE DATABASE IF NOT EXISTS acore_characters; "
            + "CREATE DATABASE IF NOT EXISTS acore_world; "
            + "CREATE DATABASE IF NOT EXISTS acore_playerbots");
        if (rc != 0)
            throw new Exception("не удалось создать базы сервера (код " + rc + ", см. " + logs() + "/sql.log)");
    }

    private void importDatabase() throws Exception {
        downloadSql();
        initDatabase();
        writeConfigs(true, false);     // bots off: their schema does not exist yet
        startDatabase();
        createSchemas();
        // The module loader prepares playerbots statements before the worldserver's
        // updater runs, so an empty acore_playerbots schema aborts the whole import
        // with «Could not prepare statements of the playerbots database». Seed its
        // tables first (the playerbots-only sections of bots-setup.sql), import the
        // world, then stop worldserver and install the full bundle (which also
        // touches acore_characters/acore_world tables that exist only after import).
        installBotsSchemaOnly();
        startWorld("База мира: заливка (около 20–40 минут, один раз)");
        stopWorld();
        ensureBotsDb();
        startWorld("Мир: загрузка");
        updateRealm();                 // before authserver sets the offline bit again
        startAuth();
        say("Аккаунт и реалм", -1);
        ensureAccount();
        Thread.sleep(2000);
        new File(dbDir(), ".imported").createNewFile();
        deleteTree(sqlDir());
    }

    /** Starts the servers for play (a background thread). Null when ready, else the error. */
    public String start() {
        if (isRunning()) return null;
        if (!prepared()) return "офлайн-сервер не подготовлен";
        if (!busy.compareAndSet(false, true)) return "сервер занят (идёт подготовка)";
        stopRequested = false;
        try {
            ctx.startForegroundService(new Intent(ctx, OfflineService.class));
            unpackRuntime();
            ensureDefaultPlugins();
            writeConfigs(false);
            startDatabase();
            ensureBotsDb();                // one-time install for installs prepared before bots
            applyPlugins();                // custom SQL must be in the DB before the world starts
            updateRealm();                 // on every start: the Wi-Fi IP may have changed
            startAuth();
            startWorld("Мир: загрузка");
            ensureAccount();
            running = true;
            say("✔ Сервер запущен: " + (lan() ? lanAddress() : "127.0.0.1"), 1000);
            // Readiness is a moment in time, not a promise: worldserver can die right after it,
            // and the client then logs in and is disconnected. Watch it and fail loudly instead.
            Thread watchdog = new Thread(() -> {
                while (true) {
                    try { Thread.sleep(5000); } catch (InterruptedException e) { return; }
                    if (!running || stopRequested) return;
                    Process w = world;
                    Process a = auth;
                    Process m = mysqld;
                    String failed = null;
                    if (m == null || !m.isAlive()) failed = "MariaDB";
                    else if (a == null || !a.isAlive() || !portOpen(3724)) failed = "authserver";
                    else if (w == null || !w.isAlive() || !worldReady || !portOpen(8085)) failed = "worldserver";
                    if (failed != null) {
                        running = false;
                        worldReady = false;
                        say(failed + " завершился (см. " + logs() + ")", -1);
                        stopProcesses();
                        ctx.stopService(new Intent(ctx, OfflineService.class));
                        return;
                    }
                }
            }, "offline-watchdog");
            watchdog.setDaemon(true);
            watchdog.start();
            return null;
        } catch (Exception e) {
            stopProcesses();
            ctx.stopService(new Intent(ctx, OfflineService.class));
            return stopRequested ? "остановлено" : e.getMessage();
        } finally {
            busy.set(false);
        }
    }

    /** Installs the bundled solo plugin once, so a fresh install already feels like single-player. */
    private void ensureDefaultPlugins() {
        File dst = new File(pluginConf(), "worldserver.conf");
        if (dst.isFile()) return;
        File src = new File(runtime(), "plugins/solo.conf");
        if (!src.isFile()) return;
        try {
            pluginConf().mkdirs();
            java.nio.file.Files.copy(src.toPath(), dst.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (Exception e) {
            android.util.Log.w("OfflineServer", "default plugin", e);
        }
    }

    /** Starts only MariaDB (used by the Players/Accounts screen, no need to boot the world). */
    public boolean ensureDb() {
        try {
            unpackRuntime();
            startDatabase();
            return true;
        } catch (Exception e) {
            android.util.Log.w("OfflineServer", "ensureDb", e);
            return false;
        }
    }

    public void requestStop() { stopRequested = true; }

    /** Stops everything (a background thread: the database takes seconds to close). */
    public void stop() {
        stopRequested = true;
        stopProcesses();
        running = false;
        ctx.stopService(new Intent(ctx, OfflineService.class));
        say("Сервер остановлен", -1);
    }

    private static void terminate(Process p, long gracefulSeconds) {
        if (p == null || !p.isAlive()) return;
        p.destroy();
        try {
            if (!p.waitFor(gracefulSeconds, java.util.concurrent.TimeUnit.SECONDS)) {
                p.destroyForcibly();
                p.waitFor(5, java.util.concurrent.TimeUnit.SECONDS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            p.destroyForcibly();
        }
    }

    private synchronized void stopProcesses() {
        Process w = world;
        if (w != null && w.isAlive()) {
            command("server shutdown 1");
            try { w.waitFor(20, java.util.concurrent.TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
        terminate(w, 5);
        world = null;
        worldConsole = null;
        worldReady = false;
        Process a = auth;
        terminate(a, 5);
        auth = null;
        Process m = mysqld;
        terminate(m, 60);  // SIGTERM: MariaDB flushes and exits cleanly
        mysqld = null;
    }
}
