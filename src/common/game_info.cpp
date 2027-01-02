#include "app/app.h"
#include "common/addresses.h"
#include "common/camera.h"
#include "common/native_controls.h"
#include "common/diagnostics.h"
#include "common/display_menu.h"
#include "common/keyboard.h"
#include "common/mods.h"
#include "common/plugins.h"
#include "common/release.h"
#include "common/replay.h"
#include "common/settings_ui.h"
#include "common/view.h"
#include "core/input.h"
#include "kernel/memory.h"
#ifdef _WIN32
#define WIN32_LEAN_AND_MEAN
#define NOMINMAX
#include <windows.h>
#else
#include "kernel/kernel.h"
#endif

void hulk::RequestGameExit() {
#ifdef _WIN32
    // Let the window thread unload plugins and restore the desktop display mode.
    if (auto window = static_cast<HWND>(app::Window())) PostMessageW(window, WM_CLOSE, 0, 0);
#else
    kernel::Shutdown(0);
#endif
}

// SDL3, linked into the executable for the runtime's controllers (input::Init opens it before boot)
extern "C" bool SDL_HasGamepad(void);

#ifndef WM_DESTROY  // windows.h's, which this file does not include
#define WM_DESTROY 0x0002
#endif

#ifdef HULK_USA
constexpr const char* kExe = "HulkRecompiledUSA";  // the North American release
#else
constexpr const char* kExe = "HulkRecompiled";     // the European release
#endif

namespace {
// whose button prompts the string tables carry: settings.toml's button_prompts, or by what is plugged in
void ApplyPrompts(bool controller) {
    switch (hulk::GetPromptDevice()) {
        case hulk::PromptDevice::Keyboard: hulk::SetControllerPrompts(false); break;
        case hulk::PromptDevice::Controller: hulk::SetControllerPrompts(true); break;
        case hulk::PromptDevice::Playstation: hulk::SetControllerPrompts(false); break;
        default: hulk::SetControllerPrompts(controller); break;
    }
}

void OnInit() {
    hulk::SetControlsMouseHooks({hulk::GetMouseSensitivityX, hulk::SetMouseSensitivityX,
        hulk::GetMouseSensitivityY, hulk::SetMouseSensitivityY,
        hulk::GetMouseInvertY, hulk::SetMouseInvertY});
    hulk::InitDiagnostics();
    hulk::RunMatchingRelease();  // the other release's game in assets: its own executable runs it
    hulk::LoadMods();            // mods\ beside assets (mods.h)
    hulk::plugins::Load();       // mods\*.dll and *.asi, the script plugins (plugins.h)
}

void OnImageLoaded() {
    hulk::KeepCameraInvert();  // Camera Options' Invert X/Y as the player set them, not inverted at first
    // button prompts: a controller's when one is plugged in, before the game reads its strings
    const bool has_pad = !hulk::BackgroundTest() && SDL_HasGamepad();
    ApplyPrompts(has_pad);
    hulk::SetGamepadDetected(has_pad);
}

void OnWindowReady(void* hwnd) {
    if (!hulk::BackgroundTest()) hulk::SetGameWindow(hwnd);
}

void OnPad(int port, input::Pad& pad) {
    hulk::TickDisplaySettings();
    if (hulk::BackgroundTest()) {
        pad = {}; pad.connected = port == 0;
        hulk::ReplayPad(port, pad);
        hulk::ControlsPad(port, pad);
        return;
    }
    hulk::KeepCameraInvert();
    if (port == 0) {
        ApplyPrompts(pad.connected);  // a physical controller; keyboard input joins after
        hulk::SetGamepadDetected(pad.connected);
    }
    hulk::ControlsPad(port, pad);
    hulk::KeyboardPad(port, pad);
}

bool OnMessage(void* hwnd, uint32_t message, uintptr_t wp, intptr_t lp, intptr_t* result) {
    // the game window's last message: the plugins are unloaded on the way out (plugins.h)
    if (message == WM_DESTROY && hwnd == app::Window()) hulk::plugins::Unload();
    if (hulk::BackgroundTest()) return false;
    if (hulk::ControlsMessage(message, wp, lp, result)) return true;
    return hulk::KeyboardMessage(hwnd, message, wp, lp, result);
}
}  // namespace

// What the runtime asks of the game; strings must be set, hooks may stay null
const app::GameInfo app::kGame = {
    .background_test = hulk::BackgroundTest,
    .title = L"The Incredible Hulk: Ultimate Destruction",               // window and splash
    .short_title = L"Hulk Recompiled",               // message boxes
    .name = L"Hulk Recompiled",                      // window classes, crash dumps, handover event
    .log = "hulk",                                   // log file prefix
    .settings = "settings.toml",                     // settings file beside the exe
    .splash = L"splash",                             // optional splash.png or splash.bmp beside the exe
    .missing = L"No working copy of the game was found. Put your Xbox disc image of The Incredible Hulk: Ultimate "
               L"Destruction (.iso or .xiso, any file name) in the assets folder, or default.xbe with its folders beside it.",
    .images = {{"default.xbe", kExe}},               // each recompiled xbe and its exe, for title launches
    .options = {},                                   // game settings kept in the settings file
    .load = hulk::LoadCustomSettings,                // reads more from the settings file's toml::table
    .save = hulk::SaveCustomSettings,                // writes more into it
    .init = OnInit,
    .loaded = OnImageLoaded,                         // image in memory, before its entry point runs
    .window = OnWindowReady,                         // the game window is up
    .message = OnMessage,
    .ui = nullptr,                                 // UI is rendered by the native frontend
    .pad = OnPad,
    .rumble = nullptr,                               // changes a rumble before it is set
    .file = hulk::ModFileView,                       // mods, and misc.rcf with the Display Options screen
};
