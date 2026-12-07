package org.hulkrecompiled;

import org.libsdl.app.SDLActivity;

/**
 * Hulk Recompiled's activity.
 *
 * <p>SDL3's own {@link SDLActivity} is the activity: it creates the surface, forwards input and lifecycle events to
 * native code and runs the app on a thread of its own. This subclass only names the libraries to load, in order:
 * {@code libSDL3.so} first, then {@code libmain.so}, whose {@code SDL_main} is this port's host (see
 * android/app/src/main/cpp/android_main.cpp).
 *
 * <p>The game's settings, menus and gameplay UI are the port's own native Dolly frontend drawn by the renderer, exactly
 * as on the desktop builds; there is no Java UI here to keep in sync.
 */
public class MainActivity extends SDLActivity {
    @Override
    protected String[] getLibraries() {
        return new String[] { "SDL3", "main" };
    }
}
