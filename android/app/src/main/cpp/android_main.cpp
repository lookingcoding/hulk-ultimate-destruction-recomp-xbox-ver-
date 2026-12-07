// Hulk Recompiled on Android (arm64-v8a): the entry point SDL3's activity runs.
//
// org.libsdl.app.SDLActivity (from the official SDL3 Android archive) loads libSDL3.so and then libmain.so, and calls
// the SDL_main symbol below on a thread of its own. The host behind it is the SDK's cross-platform SDL3 host in
// sdk/runtime/app/main.cpp (app::HostMain): it puts the platform up (an SDL window over the activity's surface, a GL ES
// 3.2 context, ImGui for the Dolly menus), takes the game's files and saves from the app's own storage
// (patches/zzzzzzzzzzzg-android-storage-paths.patch), dlopens the recompiled image from the APK's native library folder
// (patches/zzzzzzzzzzzf-android-game-code-loader.patch), boots it and runs its frames through the GL ES renderer
// (runtime/gpu/gl_backend.cpp, patches/zzzzzzzzzzzh-android-gles3-dxt.patch).
//
// All this file does is hand that host the entry point Android has: the name SDLActivity looks up in this library, which
// is not main(). The desktop entry (main.cpp's main()) is compiled out on Android so there is exactly one.
#include <SDL3/SDL_main.h>

namespace app {
int HostMain(int argc, char** argv);
}

// SDL_main.h maps main to SDL_main on Android. SDLActivity finds it with dlsym and calls it with the activity's
// arguments, so returning from here returns from the game.
int main(int argc, char** argv) { return app::HostMain(argc, argv); }
