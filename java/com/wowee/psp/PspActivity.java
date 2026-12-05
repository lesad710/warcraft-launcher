package com.wowee.psp;

import com.wowee.launcher.GameLog;
import android.os.Bundle;
import android.system.ErrnoException;
import android.system.Os;
import android.util.Log;

import java.io.File;

import org.libsdl2.app.SDLActivity;

/**
 * World of Warcraft, the light version: WoWee's PSP port on a PSP SDK layer over
 * SDL2 / GLES2 (libwowpsp.so). Its own process, as each SDL may run main() once.
 * The game folder is <external files>/psp: data/ (Kiln's PSP data), wowee.cfg.
 * The on-screen controls are drawn and read in native code (shim/src/touch.cpp).
 */
public class PspActivity extends SDLActivity {

    /** A standard pad (A at the bottom): A confirms like the handheld's A. */
    public static final String DEFAULT_PADMAP =
        "a=cross,b=circle,x=square,y=triangle,lb=l,rb=r,lt=lr,rt=select,back=select,start=start,"
        + "ls=,rs=,up=up,down=down,left=left,right=right";

    public static File root(android.content.Context c) {
        File ext = c.getExternalFilesDir(null);
        return new File(ext != null ? ext : c.getFilesDir(), "psp");
    }

    @Override
    protected String[] getLibraries() {
        return new String[] { "SDL2", "wowpsp" };
    }

    @Override
    protected void onCreate(Bundle state) {
        // Before super.onCreate: it loads libwowpsp, and a failure there kills the
        // process before any later line runs. Installed here, the logcat pump and
        // the crash handler capture the abort and the launcher can show/share it.
        GameLog.install(this, "psp");
        File root = root(this);
        root.mkdirs();
        new File(root, "ms0").mkdirs();
        migrateConfig(root);
        setEnv("WOWEE_PSP_ROOT", root.getAbsolutePath());
        setEnv("WOWEE_MS0", new File(root, "ms0").getAbsolutePath());
        // Rendered at 6x and averaged down to the panel (supersampling: smooth edges),
        // every texture mipmapped with anisotropic filtering.
        // The launcher's settings (com.wowee.launcher.SettingsActivity, prefs "launcher").
        android.content.SharedPreferences prefs = getSharedPreferences("launcher", MODE_PRIVATE);
        String scale = systemProperty("debug.wowee.pspscale");
        if (scale == null || scale.isEmpty()) scale = prefs.getString("psp_scale", "5");
        setEnv("WOWEE_SCALE", scale);
        setEnv("WOWEE_TOUCH_SIZE", String.valueOf(prefs.getFloat("psp_touch_size", 1.0f)));
        setEnv("WOWEE_TOUCH_ALPHA", String.valueOf(prefs.getFloat("psp_touch_alpha", 1.0f)));
        setEnv("WOWEE_PADMAP", prefs.getString("psp_padmap", DEFAULT_PADMAP));
        setEnv("WOWEE_TOUCH_LAYOUT", prefs.getString("psp_touch_layout", "mobile"));
        setEnv("WOWEE_MIPS", "1");
        setEnv("WOWEE_STRETCH", "0");
        // The world fills the whole (wider than 16:9) screen; the interface stays the 16:9 middle.
        setEnv("WOWEE_WIDE", "1");
        super.onCreate(state);
        setRequestedOrientation(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
    }

    @Override
    protected void onResume() {
        super.onResume();
        startForegroundService(new android.content.Intent(this, PspSessionService.class));
    }

    @Override
    public void setOrientationBis(int w, int h, boolean resizable, String hint) {
        super.setOrientationBis(w, h, resizable, "LandscapeLeft LandscapeRight");
    }

    /** SDL cannot run main() twice in one process. */
    @Override
    protected void onDestroy() {
        stopService(new android.content.Intent(this, PspSessionService.class));
        super.onDestroy();
        if (isFinishing()) android.os.Process.killProcess(android.os.Process.myPid());
    }

    /**
     * One-time fix for wowee.cfg templates that shipped graphicspreset=5 (Adaptive)
     * with npcview=70. The preset replaced the manual distances on load, so NPCs and
     * mobs disappeared past ~70 yards. Rewrite such a config to Custom with the phone
     * defaults once (cfgver marker), then leave the player's later choices alone.
     */
    private static void migrateConfig(File root) {
        File cfg = new File(root, "wowee.cfg");
        if (!cfg.isFile()) return;
        try {
            java.util.List<String> lines = java.nio.file.Files.readAllLines(cfg.toPath());
            java.util.LinkedHashMap<String, String> kv = new java.util.LinkedHashMap<>();
            for (String line : lines) {
                int eq = line.indexOf('=');
                if (eq > 0 && !line.startsWith("#"))
                    kv.put(line.substring(0, eq).trim(), line.substring(eq + 1).trim());
            }
            if (kv.containsKey("cfgver")) return;
            int npcview = 70;
            try { npcview = Integer.parseInt(kv.getOrDefault("npcview", "70")); } catch (Exception ignored) { }
            boolean legacyAdaptive = "5".equals(kv.getOrDefault("graphicspreset", "5")) && npcview <= 70;
            if (legacyAdaptive) {
                kv.put("graphicspreset", "4");
                kv.put("adaptive30", "0");
                kv.put("npcview", "800");
                kv.put("m2view", "800");
                kv.put("playerview", "800");
                kv.put("sharpdist", "800");
                kv.put("doodadradius", "1200");
                kv.put("npcmax", "64");
                kv.put("terrainsharp", "1");
                kv.put("terraindetail", "1");
                kv.put("classicfog", "0");
            }
            kv.put("cfgver", "1");
            java.util.Set<String> done = new java.util.HashSet<>();
            java.util.ArrayList<String> out = new java.util.ArrayList<>();
            for (String line : lines) {
                int eq = line.indexOf('=');
                String key = eq > 0 && !line.startsWith("#") ? line.substring(0, eq).trim() : null;
                if (key != null && kv.containsKey(key)) {
                    out.add(key + "=" + kv.get(key));
                    done.add(key);
                } else {
                    out.add(line);
                }
            }
            for (java.util.Map.Entry<String, String> e : kv.entrySet())
                if (!done.contains(e.getKey())) out.add(e.getKey() + "=" + e.getValue());
            java.nio.file.Files.write(cfg.toPath(), out);
            Log.i("PspActivity", "wowee.cfg migrated to Custom: npcview=800 adaptive=0");
        } catch (Exception e) {
            Log.w("PspActivity", "wowee.cfg migrate failed", e);
        }
    }

    private static String systemProperty(String name) {
        try {
            return (String) Class.forName("android.os.SystemProperties").getMethod("get", String.class).invoke(null, name);
        } catch (Exception e) {
            return null;
        }
    }

    private static void setEnv(String name, String value) {
        try {
            Os.setenv(name, value, true);
        } catch (ErrnoException e) {
            Log.e("WoweePsp", "could not set " + name, e);
        }
    }
}
