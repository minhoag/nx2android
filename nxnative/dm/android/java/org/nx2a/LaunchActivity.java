package org.nx2a;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.util.Log;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;

public final class LaunchActivity extends Activity {
    private static final String META_GAME_ACTIVITY = "org.nx2a.game_activity";
    private static final String DEFAULT_GAME_ACTIVITY = "org.nx2a.ImportActivity";

    private boolean hasBundledRuntime() {
        try (InputStream ignored = getAssets().open("runtime/manifest.json")) {
            return true;
        } catch (FileNotFoundException e) {
            return false;
        } catch (IOException e) {
            Log.e("nx2a", "[RED] Failed to check bundled runtime manifest", e);
            return false;
        }
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        // Ensure Android creates /sdcard/Android/data/<pkg>/files without starting NativeActivity or loading a GPU driver.
        File external = getExternalFilesDir(null);
        if (hasBundledRuntime()) {
            boolean missing = external == null
                    || !Files.exists(external.toPath().resolve("nx2a-data.json"), LinkOption.NOFOLLOW_LINKS);
            if (missing) {
                String path = external == null ? "external files directory" : external.getAbsolutePath();
                String msg = external == null
                        ? "Game data is unavailable: external files directory is not accessible."
                        : "Game data is missing.\nExpected location: " + path;
                try {
                    startActivity(new Intent(this, DataImportActivity.class).putExtra("error", msg));
                } catch (RuntimeException e) {
                    Log.e("nx2a", "[RED] Failed to launch DataImportActivity", e);
                }
                finish();
                return;
            }
        }
        String target = DEFAULT_GAME_ACTIVITY;
        try {
            ActivityInfo info = getPackageManager().getActivityInfo(getComponentName(), PackageManager.GET_META_DATA);
            if (info.metaData != null) {
                String name = info.metaData.getString(META_GAME_ACTIVITY);
                if (name != null && !name.isEmpty()) target = name;
            }
        } catch (PackageManager.NameNotFoundException ignored) {
        }
        try {
            startActivity(new Intent().setClassName(this, target));
        } catch (RuntimeException e) {
            Log.e("nx2a", "[RED] Failed to launch game activity " + target, e);
        }
        finish();
    }
}
