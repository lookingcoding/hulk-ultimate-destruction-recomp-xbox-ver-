// Hulk Recompiled on Android (arm64-v8a): the entry point SDL3's activity runs.
//
// org.libsdl.app.SDLActivity (from the official SDL3 Android archive) loads libSDL3.so and then libmain.so, and calls
// the SDL_main symbol below on a thread of its own. This file is the Android counterpart of the host in the SDK's
// runtime/app/main.cpp: it brings the platform up (window, GL ES context, storage paths, log) and is where the
// recompiled game's host starts once the renderer side of the port exists (android/README.md lists what is missing).
//
// Until then it shows a plain cleared frame. That keeps the scaffold honest: it proves SDL3, EGL/GL ES and the APK's
// native library load and present on a device, without pretending the game runs on Android yet.
#include <SDL3/SDL.h>
#include <SDL3/SDL_main.h>
#include <SDL3/SDL_opengles2.h>

#include <cstdio>

namespace {

// The window the game's frames go to. On Android the size is the surface's, so the window is created at the device's
// current display mode and SDL resizes it as the surface changes.
constexpr int kWindowWidth = 1280;
constexpr int kWindowHeight = 720;

// The icon the desktop packages use (0x1b3a1a), so a scaffold frame still looks like the port rather than a test card.
constexpr float kClearRed = 0x1b / 255.0f;
constexpr float kClearGreen = 0x3a / 255.0f;
constexpr float kClearBlue = 0x1a / 255.0f;

void LogCommandLine(int argc, char** argv) {
    SDL_Log("Hulk Recompiled, Android host: %d argument(s) from the activity", argc - 1);
    for (int i = 1; i < argc; ++i) SDL_Log("  argv[%d] = %s", i, argv[i]);
}

// Everything the game's asset loading will need to find: the archive beside the APK's files, the save folder, the log.
void LogPlatform() {
    const int version = SDL_GetVersion();
    SDL_Log("SDL %d.%d.%d on %s, %d CPU(s), %d MiB RAM", SDL_VERSIONNUM_MAJOR(version), SDL_VERSIONNUM_MINOR(version),
            SDL_VERSIONNUM_MICRO(version), SDL_GetPlatform(), SDL_GetNumLogicalCPUCores(), SDL_GetSystemRAM());
    SDL_Log("  base path:     %s", SDL_GetBasePath());
    char* pref = SDL_GetPrefPath("hulkrecompiled", "Hulk Recompiled");
    SDL_Log("  pref path:     %s", pref ? pref : "(unavailable)");
    SDL_free(pref);
    // the internal folder is where the APK's own files can be unpacked, the external one where the player's game files go
    SDL_Log("  internal:      %s", SDL_GetAndroidInternalStoragePath());
    SDL_Log("  external:      %s (state %d)", SDL_GetAndroidExternalStoragePath(),
            SDL_GetAndroidExternalStorageState());
}

class ScaffoldFrame {
public:
    bool Open() {
        // GL ES 3.0 is the floor the renderer needs; ask for it before the window so SDL creates the context with the
        // surface (SDLActivity hands the native side the surface it is drawing into).
        SDL_GL_SetAttribute(SDL_GL_CONTEXT_PROFILE_MASK, SDL_GL_CONTEXT_PROFILE_ES);
        SDL_GL_SetAttribute(SDL_GL_CONTEXT_MAJOR_VERSION, 3);
        SDL_GL_SetAttribute(SDL_GL_CONTEXT_MINOR_VERSION, 0);
        SDL_GL_SetAttribute(SDL_GL_DOUBLEBUFFER, 1);

        window_ = SDL_CreateWindow("Hulk Recompiled", kWindowWidth, kWindowHeight, SDL_WINDOW_OPENGL | SDL_WINDOW_RESIZABLE);
        if (!window_) {
            SDL_LogError(SDL_LOG_CATEGORY_APPLICATION, "SDL_CreateWindow: %s", SDL_GetError());
            return false;
        }
        context_ = SDL_GL_CreateContext(window_);
        if (!context_) {
            SDL_LogError(SDL_LOG_CATEGORY_APPLICATION, "SDL_GL_CreateContext: %s", SDL_GetError());
            return false;
        }
        SDL_Log("GL ES context: %s / %s", reinterpret_cast<const char*>(glGetString(GL_VERSION)),
                reinterpret_cast<const char*>(glGetString(GL_RENDERER)));
        SDL_GL_SetSwapInterval(1);
        return true;
    }

    // The frame loop the recompiled game's host replaces: input, the guest's boot, a renderer per frame. Today it
    // presents one cleared frame per refresh and stops when the player leaves.
    void Run() {
        bool first = true;
        for (;;) {
            SDL_Event event;
            while (SDL_PollEvent(&event)) {
                if (event.type == SDL_EVENT_QUIT || event.type == SDL_EVENT_WINDOW_CLOSE_REQUESTED) {
                    SDL_Log("Window closed after %llu frame(s)", static_cast<unsigned long long>(frames_));
                    return;
                }
            }
            int width = 0, height = 0;
            SDL_GetWindowSizeInPixels(window_, &width, &height);
            glViewport(0, 0, width, height);
            glClearColor(kClearRed, kClearGreen, kClearBlue, 1.0f);
            glClear(GL_COLOR_BUFFER_BIT);
            SDL_GL_SwapWindow(window_);
            if (first) {
                SDL_Log("Scaffold frame presented at %dx%d; the recompiled game is not linked into this build yet",
                        width, height);
                first = false;
            }
            ++frames_;
        }
    }

    void Close() {
        if (context_) {
            SDL_GL_DestroyContext(context_);
            context_ = nullptr;
        }
        if (window_) {
            SDL_DestroyWindow(window_);
            window_ = nullptr;
        }
    }

private:
    SDL_Window* window_ = nullptr;
    SDL_GLContext context_ = nullptr;
    unsigned long long frames_ = 0;
};

}  // namespace

// SDL_main.h on Android maps main to the SDL_main SDLActivity.java looks up in this library.
int main(int argc, char** argv) {
    LogCommandLine(argc, argv);
    if (!SDL_Init(SDL_INIT_VIDEO | SDL_INIT_EVENTS | SDL_INIT_GAMEPAD)) {
        SDL_LogError(SDL_LOG_CATEGORY_APPLICATION, "SDL_Init: %s", SDL_GetError());
        return 1;
    }
    LogPlatform();

    ScaffoldFrame frame;
    if (frame.Open()) frame.Run();
    frame.Close();

    SDL_Quit();
    return 0;
}
