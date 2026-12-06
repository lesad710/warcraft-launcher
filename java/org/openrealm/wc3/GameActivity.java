package org.openrealm.wc3;

import com.wowee.launcher.GameLog;
import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import android.content.Intent;
import android.os.Bundle;
import android.view.ViewGroup;
import org.libsdl2.app.SDLActivity;

/** SDL owns the native thread and lifecycle; game logic remains in its own library. */
public class GameActivity extends SDLActivity {
    static String[] libraries() {
        return new String[] { "SDL2", "realm_shared", "realm_sheet", "realm_jass", "realm_renderer",
            "realm_game", "realm_menu", "warcraft3" };
    }
    @Override protected String[] getLibraries() {
        if (!getIntent().getBooleanExtra("smoke", false)) return libraries();
        ArrayList<String> libs = new ArrayList<>(Arrays.asList(libraries()));
        libs.add(libs.size() - 1, "realm_smoke");
        return libs.toArray(new String[0]);
    }

    private TouchControls controls;
    /* Wi-Fi drivers drop broadcast packets to save power unless an app holds this lock: without it a hosting
     * phone never hears the LAN browser's "info" query, and a joining phone never hears the answer. */
    private android.net.wifi.WifiManager.MulticastLock lanLock;

    @Override protected void onCreate(Bundle state) {
        GameLog.install(this, "wc3");
        super.onCreate(state);
        setRequestedOrientation(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
        /* SDLActivity builds mLayout around its surface; the user-editable touch
         * buttons sit above it. Smoke/diagnostic launches stay unmodified. */
        if (mLayout != null && !getIntent().getBooleanExtra("smoke", false)) {
            controls = new TouchControls(this);
            mLayout.addView(controls, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        }
        try {
            android.net.wifi.WifiManager wifi = (android.net.wifi.WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
            lanLock = wifi.createMulticastLock("wc3-lan");
            lanLock.setReferenceCounted(false);
            lanLock.acquire();
        } catch (Exception e) {
            android.util.Log.w("WC3", "LAN multicast lock unavailable: " + e);
        }
    }

    /* SDL picks an orientation from the window size when it creates the window,
     * overriding the manifest; the game UI is landscape-only. */
    @Override public void setOrientationBis(int w, int h, boolean resizable, String hint) {
        super.setOrientationBis(w, h, resizable, "LandscapeLeft LandscapeRight");
    }

    /* Controllers drive the virtual cursor and hotkeys in TouchControls; the
     * engine itself only understands mouse, keyboard and touch. */
    @Override public boolean dispatchKeyEvent(android.view.KeyEvent event) {
        if (controls != null && controls.handleGamepadKey(event)) return true;
        /* The phone's Back is the game's Esc (menus, cancel targeting): no on-screen Esc needed. */
        if (event.getKeyCode() == android.view.KeyEvent.KEYCODE_BACK) {
            if (event.getRepeatCount() > 0) return true;
            if (event.getAction() == android.view.KeyEvent.ACTION_DOWN)
                onNativeKeyDown(android.view.KeyEvent.KEYCODE_ESCAPE);
            else if (event.getAction() == android.view.KeyEvent.ACTION_UP)
                onNativeKeyUp(android.view.KeyEvent.KEYCODE_ESCAPE);
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    @Override public boolean dispatchGenericMotionEvent(android.view.MotionEvent event) {
        if (controls != null && controls.handleGamepadMotion(event)) return true;
        return super.dispatchGenericMotionEvent(event);
    }

    /* SDL cannot run main() twice in one process. The game owns a separate
     * :game process, so end it with the activity; the next launch (possibly a
     * different edition) always starts a fresh engine with its own arguments. */
    @Override protected void onDestroy() {
        if (lanLock != null && lanLock.isHeld()) lanLock.release();
        super.onDestroy();
        if (isFinishing()) android.os.Process.killProcess(android.os.Process.myPid());
    }

    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (!focused && controls != null) controls.releaseAll();
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, android.content.Intent data) {
        if (controls != null && controls.handleActivityResult(requestCode, resultCode, data)) return;
        super.onActivityResult(requestCode, resultCode, data);
    }

    @Override protected String[] getArguments() {
        return arguments(getFilesDir(), getCacheDir(), getIntent());
    }

    /* Normal play waits for fresh loading input; smoke launches use their own fixture data. */
    static String[] arguments(File files, File cache, Intent intent) {
        boolean smoke = intent.getBooleanExtra("smoke", false);
        String data = intent.getStringExtra("data");
        if (data == null || data.isEmpty()) data = new File(files, "data").getAbsolutePath();
        ArrayList<String> args = new ArrayList<>(Arrays.asList("-data", data,
            "+set", "com_maxfps", "60", "+set", "vid_native", "1", "+set", "vid_fullscreen", "1",
            /* Loading must wait for the player's acknowledgement: with 0 the first touch after a chapter
             * change is swallowed by the world instead of confirming loading (black screen / dead touch). */
            "+set", "cl_loading_wait", "1", "+set", "sv_wait_for_begin", "1",
            /* TEMP: log one line per tap decision into logcat so the launcher's log zip
             * shows why a tap became left/right; remove after the phone report is fixed. */
            "+set", "cl_touch_debug", "1",
            /* Phone comfort: a closer default camera (the hero is readable) and the wide
             * canvas instead of a small 4:3 island in the middle of a phone screen. */
            "+set", "wc3_camera_default_distance", "1200",
            "+set", "ui_canvas_policy", "2"));
        if (smoke) {
            args.set(1, new File(cache, "engine-smoke").getAbsolutePath());
            args.addAll(Arrays.asList("+dedicated", "1", "+test", "wc3_smoke.*"));
        }
        if (intent.getBooleanExtra("tft", false)) args.add("-tft");
        if (!smoke) {
            /* Hub toggle «Главы кампании»: the default config keeps every chapter open for
             * testing; the original progressive unlock needs the "unlocked" visibility mode. */
            if (intent.getBooleanExtra("campaign_ordered", false))
                args.addAll(Arrays.asList("+set", "wc3_campaign_visibility", "unlocked"));
            int profile = intent.getIntExtra("profile", 0), particles = intent.getIntExtra("particles", -1);
            if (profile >= 1 && profile <= 2) args.addAll(Arrays.asList("+set", "r_profile", Integer.toString(profile)));
            if (particles == 0 || particles == 1) args.addAll(Arrays.asList("+set", "r_particles", Integer.toString(particles)));
            /* Graphics debug log (launcher toggle): GL errors and driver messages into engine.log. */
            if (intent.getBooleanExtra("gldebug", false)) {
                args.addAll(Arrays.asList("+set", "r_gldebug", "1"));
                com.wowee.launcher.DebugLog.clearCaptures(files);
            }
        }
        /* Launcher graphics dialog: 3D render scale (100/125/150/75/67) and the
         * interactive camera maximum. 0 means "leave the engine config alone". */
        int renderScale = intent.getIntExtra("render_scale", 0);
        if (renderScale >= 50 && renderScale <= 200)
            args.addAll(Arrays.asList("+set", "r_render_scale", Integer.toString(renderScale)));
        int zoomMax = intent.getIntExtra("zoom_max", 0);
        if (zoomMax >= 1000 && zoomMax <= 7000)
            args.addAll(Arrays.asList("+set", "wc3_camera_max_distance", Integer.toString(zoomMax)));
        int frames = intent.getIntExtra("frames", 0);
        String map = intent.getStringExtra("map");
        /* Custom map names routinely contain []()#!' and spaces; the old allowlist
         * silently dropped them and the game fell back to the main menu. The late
         * command parser quotes the argument, so only reject control characters. */
        if (map != null && !map.isEmpty() && map.indexOf('\0') < 0)
            args.addAll(Arrays.asList("+map", map));
        String connect = intent.getStringExtra("connect");
        if (connect != null && connect.matches("[A-Za-z0-9_.:-]+"))
            args.addAll(Arrays.asList("-connect", connect));
        if (frames > 0) args.addAll(Arrays.asList("+com_frame_limit", Integer.toString(frames)));
        return args.toArray(new String[0]);
    }
}
