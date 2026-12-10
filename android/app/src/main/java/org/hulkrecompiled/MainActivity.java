package org.hulkrecompiled;

import android.content.SharedPreferences;

import org.libsdl.app.SDLActivity;

import java.io.File;

/**
 * Hulk Recompiled's SDL3 activity. Loads {@code libSDL3.so} followed by either {@code libmain.so} (EU)
 * or {@code libmain_usa.so} (USA) depending on which validated disc/library is installed.
 */
public class MainActivity extends SDLActivity {
    @Override
    protected String[] getLibraries() {
        String libDir = getApplicationInfo().nativeLibraryDir;
        SharedPreferences prefs = getSharedPreferences("hulk_launcher", MODE_PRIVATE);
        String region = DiscManager.regionForSha1(prefs.getString("xbe_sha1", ""));
        if (region.isEmpty()) {
            String saved = prefs.getString("region", "");
            if ("usa".equals(saved) || "eu".equals(saved)) region = saved;
        }

        boolean useUsa = "usa".equals(region);
        if (region.isEmpty() && libDir != null) {
            boolean hasEu = new File(libDir, "libHulkRecompiled.so").isFile();
            boolean hasUsa = new File(libDir, "libHulkRecompiledUSA.so").isFile();
            if (!hasEu && hasUsa) useUsa = true;
        }
        return new String[] { "SDL3", useUsa ? "main_usa" : "main" };
    }
}
