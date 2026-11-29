package org.devilutionx;

import com.wowee.launcher.GameLog;
import java.util.ArrayList;
import android.content.pm.ActivityInfo;
import android.os.Bundle;
import android.view.View;
import android.view.WindowManager;
import org.libsdl2.app.SDLActivity;

/**
 * Diablo / Hellfire (DevilutionX, libdevilutionx.so) on the launcher's SDL2. The player's folder holds
 * DIABDAT.MPQ (or spawn.mpq, hellfire.mpq); diablo.ini, saves and the language pack live in the app's own
 * folder. Runs in its own process (:d1): the native game can start only once per process.
 */
public class D1Activity extends SDLActivity {
    @Override protected String[] getLibraries() { return new String[] {"SDL2", "devilutionx"}; }

    @Override protected String[] getArguments() {
        String dir = getIntent().getStringExtra("dir"), home = getIntent().getStringExtra("home");
        ArrayList<String> a = new ArrayList<>();
        a.add("--data-dir"); a.add(dir + "/");
        a.add("--config-dir"); a.add(home + "/");
        a.add("--save-dir"); a.add(home + "/");
        // Diablo with hellfire.mpq next to it would start Hellfire on its own: say which one the player chose
        // (only with DIABDAT.MPQ: the spawn.mpq demo starts as itself)
        if (getIntent().getBooleanExtra("hellfire", false)) a.add("--hellfire");
        else if (new java.io.File(dir, "diabdat.mpq").isFile() || new java.io.File(dir, "DIABDAT.MPQ").isFile()) a.add("--diablo");
        return a.toArray(new String[0]);
    }

    /** Called by DevilutionX through JNI (platform/locale.cpp): the language the player picked in the launcher. */
    public String getLocale() {
        String l = getIntent().getStringExtra("lang");
        return l != null ? l : "en_US";
    }

    @Override protected void onCreate(Bundle state) {
        getWindow().getAttributes().layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        super.onCreate(state);
        GameLog.install(this, "d1");
        setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
    }

    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (focused) getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN
            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN);
    }

    @Override protected void onDestroy() {
        super.onDestroy();
        if (isFinishing()) android.os.Process.killProcess(android.os.Process.myPid());
    }
}
