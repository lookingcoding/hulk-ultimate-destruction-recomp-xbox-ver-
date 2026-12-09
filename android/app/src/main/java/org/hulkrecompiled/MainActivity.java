package org.hulkrecompiled;

import org.libsdl.app.SDLActivity;

import java.io.File;

/**
 * Hulk Recompiled's SDL3 activity. Loads {@code libSDL3.so} followed by either {@code libmain.so} (EU)
 * or {@code libmain_usa.so} (USA) depending on which disc/library is installed.
 */
public class MainActivity extends SDLActivity {
    @Override
    protected String[] getLibraries() {
        String libDir = getApplicationInfo().nativeLibraryDir;
        String region = getSharedPreferences("hulk_launcher", MODE_PRIVATE).getString("region", "");
        boolean useUsa = "usa".equals(region);
        if (!useUsa && libDir != null) {
            boolean hasEu = new File(libDir, "libHulkRecompiled.so").isFile();
            boolean hasUsa = new File(libDir, "libHulkRecompiledUSA.so").isFile();
            if (!hasEu && hasUsa) useUsa = true;
        }
        return new String[] { "SDL3", useUsa ? "main_usa" : "main" };
    }
}
