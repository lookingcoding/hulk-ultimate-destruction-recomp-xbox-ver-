#ifdef _WIN32
#define WIN32_LEAN_AND_MEAN
#define NOMINMAX
#include <windows.h>
#include <windowsx.h>
#else
#include <cstdint>
using HWND = void*;
using UINT = unsigned int;
using BOOL = int;
using WPARAM = uintptr_t;
using LPARAM = intptr_t;
struct POINT { int x = 0, y = 0; };
struct RECT { int left = 0, top = 0, right = 0, bottom = 0; };
#ifndef TRUE
#define TRUE 1
#endif
#ifndef FALSE
#define FALSE 0
#endif
#ifndef LOWORD
#define LOWORD(l) ((uint16_t)(uintptr_t(l) & 0xFFFF))
#endif
#ifndef HIWORD
#define HIWORD(l) ((uint16_t)((uintptr_t(l) >> 16) & 0xFFFF))
#endif
#ifndef GET_X_LPARAM
#define GET_X_LPARAM(lp) ((int)(int16_t)LOWORD(lp))
#endif
#ifndef GET_Y_LPARAM
#define GET_Y_LPARAM(lp) ((int)(int16_t)HIWORD(lp))
#endif
#ifndef GET_WHEEL_DELTA_WPARAM
#define GET_WHEEL_DELTA_WPARAM(wp) ((int16_t)HIWORD(wp))
#endif
#ifndef WHEEL_DELTA
#define WHEEL_DELTA 120
#endif
#ifndef WM_APP
#define WM_APP 0x8000
#endif
#ifndef WM_SETFOCUS
#define WM_SETFOCUS 0x0007
#define WM_KILLFOCUS 0x0008
#define WM_ACTIVATE 0x0006
#define WM_ACTIVATEAPP 0x001C
#define WM_SETCURSOR 0x0020
#define WM_INPUT 0x00FF
#define WM_KEYDOWN 0x0100
#define WM_KEYUP 0x0101
#define WM_SYSKEYDOWN 0x0104
#define WM_SYSKEYUP 0x0105
#define WM_MOUSEMOVE 0x0200
#define WM_LBUTTONDOWN 0x0201
#define WM_LBUTTONUP 0x0202
#define WM_LBUTTONDBLCLK 0x0203
#define WM_RBUTTONDOWN 0x0204
#define WM_RBUTTONUP 0x0205
#define WM_RBUTTONDBLCLK 0x0206
#define WM_MBUTTONDOWN 0x0207
#define WM_MBUTTONUP 0x0208
#define WM_MBUTTONDBLCLK 0x0209
#define WM_MOUSEWHEEL 0x020A
#define WM_XBUTTONDOWN 0x020B
#define WM_XBUTTONUP 0x020C
#define WM_XBUTTONDBLCLK 0x020D
#define WM_MOUSEHWHEEL 0x020E
#define WA_INACTIVE 0
#define HTCLIENT 1
#define XBUTTON1 0x0001
#define XBUTTON2 0x0002
#define VK_LBUTTON 0x01
#define VK_RBUTTON 0x02
#define VK_MBUTTON 0x04
#define VK_XBUTTON1 0x05
#define VK_XBUTTON2 0x06
#define VK_SHIFT 0x10
#define VK_LSHIFT 0xA0
#define VK_RSHIFT 0xA1
#endif
#endif
#include <algorithm>
#include <array>
#include <atomic>
#include <chrono>
#include <cmath>
#include <cstring>
#include <deque>
#include <mutex>
#include <optional>
#include <string>
#include <vector>
#include "common/addresses.h"
#include "common/keyboard.h"
#include "common/bindings.h"
#include "common/native_controls.h"
#include "common/input_mapping.h"
#include "common/display_menu.h"
#include "common/view.h"
#include "common/replay.h"
#include "core/input.h"
#include "kernel/memory.h"

#ifdef HULK_KEYBOARD_HEADLESS_TEST
// Input tests must not release the cursor lock of a running game.
static BOOL HeadlessClipCursor(const RECT*) { return TRUE; }
#define ClipCursor HeadlessClipCursor
#endif

namespace hulk {
namespace {
using Clock = std::chrono::steady_clock;
constexpr auto kPulseMinHold = std::chrono::milliseconds(25);
constexpr auto kPulseMinGap = std::chrono::milliseconds(20);
constexpr int kMinPollsPerPhase = 1;
constexpr int kMenuMoveStepPixels = 40;
constexpr size_t kMaxQueuedSteps = 4;
constexpr UINT kSyncCursorMsg = WM_APP + 42;

struct ButtonLatch {
    bool held = false;
    int polls_remaining = 0;
    Clock::time_point release_after{};

    void Press() {
        held = true;
        polls_remaining = kMinPollsPerPhase;
        release_after = Clock::now() + kPulseMinHold;
    }
    void Release() {
        held = false;
    }
    void Reset() {
        held = false;
        polls_remaining = 0;
        release_after = {};
    }
    bool Sample(Clock::time_point now) {
        if (held) return true;
        if (polls_remaining <= 0) return false;
        --polls_remaining;
        if (polls_remaining == 0 && now < release_after) {
            polls_remaining = 1;
        }
        return true;
    }
};

struct StepQueue {
    std::deque<uint16_t> masks;
    uint16_t active_mask = 0;
    bool in_gap = false;
    int polls_remaining = 0;
    Clock::time_point phase_until{};

    void Reset() {
        masks.clear();
        active_mask = 0;
        in_gap = false;
        polls_remaining = 0;
        phase_until = {};
    }

    void Push(uint16_t mask, size_t limit = kMaxQueuedSteps) {
        if (masks.size() < limit) masks.push_back(mask);
    }

    bool Busy() const {
        return active_mask != 0 || in_gap || !masks.empty();
    }

    uint16_t Sample(Clock::time_point now) {
        if (in_gap) {
            if (polls_remaining > 0) --polls_remaining;
            if (polls_remaining == 0 && now >= phase_until) {
                in_gap = false;
            } else {
                return 0;
            }
        }
        if (active_mask == 0) {
            if (masks.empty()) return 0;
            active_mask = masks.front();
            masks.pop_front();
            polls_remaining = kMinPollsPerPhase;
            phase_until = now + kPulseMinHold;
        }
        uint16_t out = active_mask;
        if (polls_remaining > 0) --polls_remaining;
        if (polls_remaining == 0 && now >= phase_until) {
            active_mask = 0;
            in_gap = true;
            polls_remaining = kMinPollsPerPhase;
            phase_until = now + kPulseMinGap;
        }
        return out;
    }
};

std::array<std::atomic<bool>, bindings::InputCount> keys{};
std::atomic<bool> enter_on_selector{false};
std::atomic<HWND> game_hwnd{nullptr};
std::atomic<bool> window_focused{true};
std::atomic<int> test_mode_override{0};
std::atomic<bool> cursor_hidden{false};
std::atomic<bool> gamepad_detected{false};

enum class CursorMode {
    Unknown = -1,
    Visible = 0,    // unhidden, unclipped (menu without gamepad, or unfocused)
    GameplayLock,   // hidden, centered and clipped for mouse-look (gameplay)
    MenuHidden,     // hidden, unclipped (menu with gamepad)
};
CursorMode current_cursor_mode = CursorMode::Unknown;
std::atomic<int> last_polled_menu_state{-1};
std::atomic<bool> raw_input_registered{false};

// Configurable PC controls (persisted in settings.toml)
std::atomic<float> mouse_sensitivity_x{kMouseSensitivityDefault};
std::atomic<float> mouse_sensitivity_y{kMouseSensitivityDefault};
std::atomic<bool> mouse_invert_y{false};
std::atomic<bool> mouse_smoothing{false};

// A frontend slot: the main menu's tabs (row 0, columns 0 to 2) or a list row (column -1, rows from 1)
struct Slot {
    int col, row;
};

// Where the mouse wants the highlight: the D-pad steps there one press at a time, checking the game's highlight
// between presses, so disabled rows, wrapping and any row count come out as the game has them
struct MenuTarget {
    bool active = false;
    Slot slot{};
    bool press = false;      // a click: select it once highlighted
    bool back_sent = false;  // a click on a tab from a list goes back to the tabs first
    int steps = 0;
    int last_diff = 0;
    Clock::time_point next_step{}, until{};
};

std::mutex mouse_mutex;
MenuTarget menu_target{};
ButtonLatch mouse_left{};
ButtonLatch mouse_right{};
std::array<ButtonLatch, bindings::InputCount> binding_latches{};
bool pointer_confirm_pending = false;
std::atomic<bool> controls_were_open{false};
StepQueue dpad_steps{};
StepQueue enter_steps{};
int wheel_v_accum = 0;
int wheel_h_accum = 0;
bool has_cursor_pos = false;
int last_cursor_x = 0;
int last_cursor_y = 0;
int move_accum_x = 0;
int move_accum_y = 0;
MouseLook mouse_look{};

bool Down(unsigned key) { return keys[key].load(std::memory_order_relaxed); }

bool ReadGuestU32(const uint8_t* base, uint32_t va, uint32_t& out) {
    if (!base || va < 0x00010000u || va > 0xDFFFFFFCu) return false;
#ifdef _WIN32
    __try {
        std::memcpy(&out, base + va, sizeof(uint32_t));
        return true;
    } __except (EXCEPTION_EXECUTE_HANDLER) {
        return false;
    }
#else
    if (!mem::IsCommitted(va)) return false;
    std::memcpy(&out, base + va, sizeof(uint32_t));
    return true;
#endif
}

bool IsInMenuState() {
    const int override_mode = test_mode_override.load(std::memory_order_relaxed);
    if (override_mode != 0) return override_mode > 0;
    const uint8_t* base = mem::Base();
    if (!base) return true;
    uint32_t app_ptr = 0, flow_mgr = 0, state_obj = 0, req_state = 0, cur_state = 0;
    if (!ReadGuestU32(base, hulk::addr::kApp, app_ptr) || !app_ptr) return true;
    if (!ReadGuestU32(base, app_ptr + 0x54u, flow_mgr) || !flow_mgr) return true;
    if (!ReadGuestU32(base, flow_mgr + 0x04u, state_obj) || !state_obj) return true;
    if (!ReadGuestU32(base, state_obj + 0x00u, req_state)) return true;
    if (!ReadGuestU32(base, state_obj + 0x04u, cur_state)) return true;
    return !(cur_state == 4u && req_state == 4u);
}

// The slot under the cursor, in the 640x480 frame the frontend is laid out in: the main menu's tabs across the top,
// then list rows whose bars span the screen, the first centred at y 117 and each 25.3 below the last (the main menu's
// FEmain_*_itemN, sub-screens' FEsubMenu_textN and the pause menu's FEpause_textN all sit there)
std::optional<Slot> SlotAt(int cursor_x, int cursor_y, int client_w, int client_h) {
    if (client_w <= 0 || client_h <= 0) return std::nullopt;
    const float vx = (static_cast<float>(cursor_x) / static_cast<float>(client_w)) * 640.0f;
    const float vy = (static_cast<float>(cursor_y) / static_cast<float>(client_h)) * 480.0f;
    if (vy >= 48.0f && vy < 84.0f) return Slot{vx < 253.0f ? 0 : vx < 387.0f ? 1 : 2, 0};
    const int row = static_cast<int>(std::floor((vy - 104.5f) / 25.3f)) + 1;
    if (row < 1 || row > 9) return std::nullopt;
    return Slot{-1, row};
}

// the frontend's hash of a widget's slot name (0x002CF820)
uint64_t SlotHash(const char* name) {
    uint64_t h = 0;
    for (const char* p = name; *p; ++p) h = (h * 0x1003Full) ^ uint64_t(int64_t(static_cast<signed char>(*p)));
    return h;
}

const std::vector<std::pair<uint64_t, Slot>>& SlotNames() {
    static const std::vector<std::pair<uint64_t, Slot>> names = [] {
        std::vector<std::pair<uint64_t, Slot>> v;
        const char* tabs[] = {"FEmain_left_title", "FEmain_center_title", "FEmain_right_title"};
        for (int c = 0; c < 3; ++c) v.push_back({SlotHash(tabs[c]), Slot{c, 0}});
        for (const char* prefix : {"FEmain_left_item", "FEmain_center_item", "FEmain_right_item", "FEsubMenu_text", "FEpause_text"}) {
            for (int r = 1; r <= 9; ++r) v.push_back({SlotHash((std::string(prefix) + std::to_string(r)).c_str()), Slot{-1, r}});
        }
        return v;
    }();
    return names;
}

// The highlighted widget's slot. The FE manager (addresses.h) keeps its screen at +0x175C, a dialog over it at +0x1760;
// a screen's children are at +0x44C and the highlighted one's text at +0x48, the text's slot name hash at +0x20.
// Nothing for a dialog or a slot the list does not name: the mouse then clicks as the A button.
std::optional<Slot> HighlightedSlot(bool* selector = nullptr) {
    const uint8_t* base = mem::Base();
    uint32_t mgr = 0, screen = 0, dialog = 0, text = 0, lo = 0, hi = 0;
    if (!ReadGuestU32(base, hulk::addr::kFrontend, mgr) || !mgr) return std::nullopt;
    if (!ReadGuestU32(base, mgr + 0x1760u, dialog) || dialog) return std::nullopt;
    if (!ReadGuestU32(base, mgr + 0x2218u, dialog) || dialog) return std::nullopt;
    if (!ReadGuestU32(base, mgr + 0x175Cu, screen) || !screen) return std::nullopt;
    if (!ReadGuestU32(base, screen + 0x48u, text) || !text) return std::nullopt;
    if (!ReadGuestU32(base, text + 0x20u, lo) || !ReadGuestU32(base, text + 0x24u, hi)) return std::nullopt;
    const uint64_t hash = uint64_t(hi) << 32 | lo;
    for (const auto& [h, slot] : SlotNames()) {
        if (h != hash) continue;
        if (selector) {
            // The label is separately allocated; both frontend layouts keep its pointer
            // at +0x14. Follow that ownership link rather than guessing by proximity.
            constexpr uint32_t kLabelPointer = 0x14;
            *selector = false;
            for (uint32_t i = 0; i < 0x80; ++i) {
                uint32_t child = 0, label = 0, vtable = 0;
                if (!ReadGuestU32(base, screen + 0x44Cu + i * 4, child) || !child) break;
                if (ReadGuestU32(base, child + kLabelPointer, label) && label == text &&
                    ReadGuestU32(base, child, vtable) && (vtable == hulk::addr::kTextSelectorVtable || vtable == hulk::addr::kHSliderVtable)) {
                    *selector = true;
                    break;
                }
            }
        }
        return slot;
    }
    return std::nullopt;
}

// a pulse of a latched button, as a click is
void Pulse(ButtonLatch& button) {
    button.Press();
    button.Release();
}

// one D-pad press toward the target once the last has been taken in, then the click when it is highlighted
void StepTowardTarget(Clock::time_point now) {
    MenuTarget& t = menu_target;
    if (!t.active) return;
    if (now > t.until) {
        t.active = false;
        return;
    }
    if (dpad_steps.Busy() || now < t.next_step) return;
    bool selector = false;
    const std::optional<Slot> cur = HighlightedSlot(&selector);
    if (!cur) {
        // A dialog may have opened since this row was clicked. Never forward the old click to it.
        t.active = false;
        return;
    }
    const bool want_tab = t.slot.row == 0, at_tab = cur->row == 0;
    if (want_tab != at_tab) {
        // Exit Game sits directly below the main tabs. Step into the list once and
        // wait for Dolly to report the highlighted row before issuing Select.
        if (at_tab && t.press && t.slot.row == 5 && !t.steps) {
            dpad_steps.Push(0x02u);
            t.steps++;
            t.next_step = now + std::chrono::milliseconds(90);
            return;
        }
        if (want_tab && t.press && !t.back_sent) {
            Pulse(mouse_right);
            t.back_sent = true;
            t.next_step = now + std::chrono::milliseconds(300);
            return;
        }
        t.active = false;
        return;
    }
    const int diff = want_tab ? t.slot.col - cur->col : t.slot.row - cur->row;
    if (diff == 0) {
        if (t.press) {
            if (selector) dpad_steps.Push(0x08u);  // a selector's next choice
            else Pulse(mouse_left);
        }
        t.active = false;
        return;
    }
    // a disabled or missing slot: the last press went past it or nowhere
    if (t.steps >= 12 || (t.last_diff && std::abs(diff) >= std::abs(t.last_diff))) {
        t.active = false;
        return;
    }
    dpad_steps.Push(want_tab ? (diff > 0 ? 0x08u : 0x04u) : (diff > 0 ? 0x02u : 0x01u));
    t.steps++;
    t.last_diff = diff;
    t.next_step = now + std::chrono::milliseconds(90);
}

void SetMenuTarget(Slot slot, bool press) {
    MenuTarget& t = menu_target;
    if (!press && t.active && !t.press && t.slot.col == slot.col && t.slot.row == slot.row) return;
    t = MenuTarget{};
    t.active = true;
    t.slot = slot;
    t.press = press;
    t.until = Clock::now() + std::chrono::milliseconds(2500);
}

bool CenterCursorInWindow(HWND hwnd, POINT& center_client) {
#ifdef _WIN32
    if (!hwnd || !IsWindow(hwnd) || !IsWindowVisible(hwnd) || IsIconic(hwnd)) return false;
    RECT rc{};
    if (!GetClientRect(hwnd, &rc) || rc.right <= rc.left || rc.bottom <= rc.top) return false;
    center_client.x = (rc.right - rc.left) / 2;
    center_client.y = (rc.bottom - rc.top) / 2;
    POINT top_left{rc.left, rc.top};
    POINT bottom_right{rc.right, rc.bottom};
    POINT center_screen = center_client;
    if (!ClientToScreen(hwnd, &top_left) || !ClientToScreen(hwnd, &bottom_right) || !ClientToScreen(hwnd, &center_screen)) {
        return false;
    }
    RECT clip_rc{top_left.x, top_left.y, bottom_right.x, bottom_right.y};
    ClipCursor(&clip_rc);
    SetCursorPos(center_screen.x, center_screen.y);
    return true;
#else
    (void)hwnd;
    (void)center_client;
    return false;
#endif
}

void ApplyCursorVisibilityOnWindowThread(HWND hwnd, bool in_menu) {
    const bool focused = window_focused.load(std::memory_order_relaxed);
    const bool gamepad = gamepad_detected.load(std::memory_order_relaxed);

    CursorMode target_mode;
    if (!focused || ControlsCapturing()) {
        target_mode = CursorMode::Visible;
    } else if (!in_menu) {
        target_mode = CursorMode::GameplayLock;
    } else if (gamepad) {
        target_mode = CursorMode::MenuHidden;
    } else {
        target_mode = CursorMode::Visible;
    }

    const bool should_hide = (target_mode != CursorMode::Visible);
    cursor_hidden.store(should_hide, std::memory_order_relaxed);

    if (target_mode == current_cursor_mode) return;
    current_cursor_mode = target_mode;

    switch (target_mode) {
        case CursorMode::GameplayLock: {
#ifdef _WIN32
            if (hwnd && IsWindow(hwnd)) {
                while (ShowCursor(FALSE) >= 0) {}
                SetCursor(nullptr);
            }
#endif
            std::lock_guard lock(mouse_mutex);
            dpad_steps.Reset();
            menu_target = MenuTarget{};
            move_accum_x = 0;
            move_accum_y = 0;
            mouse_look.Reset();
            POINT center{};
            if (CenterCursorInWindow(hwnd, center)) {
                has_cursor_pos = true;
                last_cursor_x = center.x;
                last_cursor_y = center.y;
            } else {
                has_cursor_pos = false;
            }
            break;
        }
        case CursorMode::MenuHidden: {
#ifdef _WIN32
            if (hwnd && IsWindow(hwnd)) {
                ClipCursor(nullptr);
                while (ShowCursor(FALSE) >= 0) {}
                SetCursor(nullptr);
            } else {
                ClipCursor(nullptr);
            }
#endif
            std::lock_guard lock(mouse_mutex);
            dpad_steps.Reset();
            menu_target = MenuTarget{};
            move_accum_x = 0;
            move_accum_y = 0;
            mouse_look.Reset();
            has_cursor_pos = false;
            break;
        }
        case CursorMode::Visible: {
#ifdef _WIN32
            if (hwnd && IsWindow(hwnd)) {
                ClipCursor(nullptr);
                while (ShowCursor(TRUE) < 0) {}
                SetCursor(LoadCursor(nullptr, IDC_ARROW));
            } else {
                ClipCursor(nullptr);
            }
#endif
            std::lock_guard lock(mouse_mutex);
            mouse_look.Reset();
            has_cursor_pos = false;
            break;
        }
        default:
            break;
    }
}

void Clear() {
    for (auto& key : keys) key.store(false, std::memory_order_relaxed);
    enter_on_selector.store(false, std::memory_order_relaxed);
    std::lock_guard lock(mouse_mutex);
    mouse_left.Reset();
    mouse_right.Reset();
    for (auto& latch : binding_latches) latch.Reset();
    pointer_confirm_pending = false;
    dpad_steps.Reset();
    enter_steps.Reset();
    menu_target = MenuTarget{};
    wheel_v_accum = 0;
    wheel_h_accum = 0;
    has_cursor_pos = false;
    move_accum_x = 0;
    move_accum_y = 0;
    mouse_look.Reset();
}
}  // namespace

void SetMouseSensitivity(float s) { SetMouseSensitivityX(s); SetMouseSensitivityY(s); }
float GetMouseSensitivity() { return GetMouseSensitivityX(); }
void SetMouseSensitivityX(float s) { mouse_sensitivity_x.store(SanitizeMouseSensitivity(s), std::memory_order_relaxed); }
float GetMouseSensitivityX() { return mouse_sensitivity_x.load(std::memory_order_relaxed); }
void SetMouseSensitivityY(float s) { mouse_sensitivity_y.store(SanitizeMouseSensitivity(s), std::memory_order_relaxed); }
float GetMouseSensitivityY() { return mouse_sensitivity_y.load(std::memory_order_relaxed); }
void SetMouseInvertY(bool invert) { mouse_invert_y.store(invert, std::memory_order_relaxed); }
bool GetMouseInvertY() { return mouse_invert_y.load(std::memory_order_relaxed); }
void SetMouseSmoothing(bool smoothing) { mouse_smoothing.store(smoothing, std::memory_order_relaxed); }
bool GetMouseSmoothing() { return mouse_smoothing.load(std::memory_order_relaxed); }

void SetGameWindow(void* hwnd) {
    HWND w = static_cast<HWND>(hwnd);
    game_hwnd.store(w, std::memory_order_relaxed);
#ifdef _WIN32
    if (w && IsWindow(w) && !raw_input_registered.load(std::memory_order_relaxed)) {
        RAWINPUTDEVICE rid{};
        rid.usUsagePage = 0x01;  // Generic Desktop Controls
        rid.usUsage = 0x02;      // Mouse
        rid.dwFlags = 0;
        rid.hwndTarget = w;
        const bool registered = RegisterRawInputDevices(&rid, 1, sizeof(rid)) != FALSE;
        raw_input_registered.store(registered, std::memory_order_relaxed);
        std::lock_guard lock(mouse_mutex);
        mouse_look.SetRawInputAvailable(registered);
    }
#else
    raw_input_registered.store(true, std::memory_order_relaxed);
    std::lock_guard lock(mouse_mutex);
    mouse_look.SetRawInputAvailable(true);
#endif
}

void SetClientSize(int width, int height);
static std::atomic<int> client_width{640};
static std::atomic<int> client_height{480};

void SetClientSize(int width, int height) {
    if (width > 0) client_width.store(width, std::memory_order_relaxed);
    if (height > 0) client_height.store(height, std::memory_order_relaxed);
}

void AddRawMouseDelta(int dx, int dy) {
    if (!window_focused.load(std::memory_order_relaxed) || IsInMenuState()) return;
    std::lock_guard lock(mouse_mutex);
    mouse_look.AddRaw(dx, dy);
}

void SetMenuModeForTest(int mode) {
    test_mode_override.store(mode, std::memory_order_relaxed);
    ApplyCursorVisibilityOnWindowThread(game_hwnd.load(std::memory_order_relaxed), IsInMenuState());
}

bool IsCursorHiddenForTest() {
    return cursor_hidden.load(std::memory_order_relaxed);
}

void SetGamepadDetected(bool detected) {
    const bool prev = gamepad_detected.exchange(detected, std::memory_order_relaxed);
    if (prev != detected) {
#ifdef _WIN32
        HWND hwnd = game_hwnd.load(std::memory_order_relaxed);
        if (hwnd && IsWindow(hwnd)) {
            PostMessageW(hwnd, kSyncCursorMsg, static_cast<WPARAM>(IsInMenuState() ? 1 : 0), 0);
        } else {
            ApplyCursorVisibilityOnWindowThread(nullptr, IsInMenuState());
        }
#else
        ApplyCursorVisibilityOnWindowThread(nullptr, IsInMenuState());
#endif
    }
}

bool IsGamepadDetected() {
    return gamepad_detected.load(std::memory_order_relaxed);
}

bool KeyboardMessage(void* hwnd_ptr, uint32_t message, uintptr_t wp, intptr_t lp, intptr_t* result) {
    HWND hwnd = static_cast<HWND>(hwnd_ptr);
    if (hwnd) game_hwnd.store(hwnd, std::memory_order_relaxed);
    else hwnd = game_hwnd.load(std::memory_order_relaxed);

    if (message == WM_KILLFOCUS || (message == WM_ACTIVATEAPP && !wp) ||
        (message == WM_ACTIVATE && LOWORD(wp) == WA_INACTIVE)) {
        window_focused.store(false, std::memory_order_relaxed);
        Clear();
        ApplyCursorVisibilityOnWindowThread(hwnd, true);
        return false;
    }
    if ((message == WM_ACTIVATEAPP && wp) || (message == WM_ACTIVATE && LOWORD(wp) != WA_INACTIVE) ||
        message == WM_SETFOCUS) {
        window_focused.store(true, std::memory_order_relaxed);
        ApplyCursorVisibilityOnWindowThread(hwnd, IsInMenuState());
    }

    if (message == kSyncCursorMsg) {
        ApplyCursorVisibilityOnWindowThread(hwnd, wp != 0);
        if (result) *result = 0;
        return true;
    }

    const bool in_menu = IsInMenuState();
    ApplyCursorVisibilityOnWindowThread(hwnd, in_menu);

    if (message == WM_SETCURSOR && LOWORD(lp) == HTCLIENT) {
        if (cursor_hidden.load(std::memory_order_relaxed)) {
#ifdef _WIN32
            if (hwnd && IsWindow(hwnd)) SetCursor(nullptr);
#endif
            if (result) *result = 1;
            return true;
        }
#ifdef _WIN32
        if (hwnd && IsWindow(hwnd)) SetCursor(LoadCursor(nullptr, IDC_ARROW));
#endif
        if (result) *result = 1;
        return true;
    }

    if (ControlsCapturing()) {
        Clear();
        ApplyCursorVisibilityOnWindowThread(hwnd, true);
        return false;
    }
    const auto map = bindings::Get();
    using Action = bindings::Action;
    const auto matches = [&](Action action, bindings::Input code) { return bindings::Matches(*map, action, code); };
    const auto press = [&](bindings::Input code, bool down) {
        const bool mouse_input = code == VK_LBUTTON || code == VK_RBUTTON || code == VK_MBUTTON ||
            code == VK_XBUTTON1 || code == VK_XBUTTON2 || code >= bindings::WheelUp;
        if (in_menu && gamepad_detected.load(std::memory_order_relaxed) && mouse_input) {
            keys[code].store(false, std::memory_order_relaxed);
            std::lock_guard lock(mouse_mutex);
            binding_latches[code].Reset();
            return;
        }
        const bool fresh = down && !Down(code);
        keys[code].store(down, std::memory_order_relaxed);
        if (mouse_input) {
            std::lock_guard lock(mouse_mutex);
            if (down) binding_latches[code].Press(); else binding_latches[code].Release();
        }
        if (!fresh) return;
        if (in_menu) {
            bool selector = false;
            if (matches(Action::MenuSelect, code)) {
                HighlightedSlot(&selector);
                enter_on_selector.store(selector, std::memory_order_relaxed);
                if (selector) {
                    std::lock_guard lock(mouse_mutex);
                    menu_target.active = false;
                    enter_steps.Push(0x08u);
                }
            }
            const bool up = matches(Action::MenuScrollUp, code), down_scroll = matches(Action::MenuScrollDown, code);
            if (up || down_scroll) {
                HighlightedSlot(&selector);
                std::lock_guard lock(mouse_mutex);
                menu_target.active = false;
                const bool horizontal = code == bindings::WheelLeft || code == bindings::WheelRight || selector || Down(VK_SHIFT) || Down(VK_LSHIFT) || Down(VK_RSHIFT);
                if (up) dpad_steps.Push(horizontal ? 0x04u : 0x01u);
                if (down_scroll) dpad_steps.Push(horizontal ? 0x08u : 0x02u);
            }
        } else {
            const int steps = int(matches(Action::ZoomOut, code)) - int(matches(Action::ZoomIn, code));
            if (steps && StepCameraDistance(steps)) NoteSettingChanged();
        }
    };
    if (message == WM_KEYDOWN || message == WM_KEYUP || message == WM_SYSKEYDOWN || message == WM_SYSKEYUP) {
        const auto code = bindings::KeyInput(uint32_t(wp), lp);
        if (code) press(code, message == WM_KEYDOWN || message == WM_SYSKEYDOWN);
        return false;
    }
    switch (message) {
        case WM_LBUTTONDOWN: case WM_LBUTTONDBLCLK: press(VK_LBUTTON, true); break;
        case WM_LBUTTONUP: press(VK_LBUTTON, false); break;
        case WM_RBUTTONDOWN: case WM_RBUTTONDBLCLK: press(VK_RBUTTON, true); break;
        case WM_RBUTTONUP: press(VK_RBUTTON, false); break;
        case WM_MBUTTONDOWN: case WM_MBUTTONDBLCLK: press(VK_MBUTTON, true); break;
        case WM_MBUTTONUP: press(VK_MBUTTON, false); break;
        case WM_XBUTTONDOWN: case WM_XBUTTONDBLCLK: press(HIWORD(wp) == XBUTTON1 ? VK_XBUTTON1 : VK_XBUTTON2, true); break;
        case WM_XBUTTONUP: press(HIWORD(wp) == XBUTTON1 ? VK_XBUTTON1 : VK_XBUTTON2, false); break;
    }

    if (message == WM_INPUT) {
        if (!window_focused.load(std::memory_order_relaxed) || in_menu) {
            return false;
        }
#ifdef _WIN32
        RAWINPUT raw{};
        UINT size = sizeof(raw);
        const UINT bytes = GetRawInputData(reinterpret_cast<HRAWINPUT>(lp), RID_INPUT, &raw, &size, sizeof(RAWINPUTHEADER));
        if (bytes != (UINT)-1 && bytes >= sizeof(RAWINPUTHEADER) + sizeof(RAWMOUSE) &&
            raw.header.dwType == RIM_TYPEMOUSE && (raw.data.mouse.usFlags & MOUSE_MOVE_ABSOLUTE) == 0) {
            std::lock_guard lock(mouse_mutex);
            mouse_look.AddRaw(raw.data.mouse.lLastX, raw.data.mouse.lLastY);
        }
#else
        std::lock_guard lock(mouse_mutex);
        mouse_look.AddRaw(static_cast<int>(static_cast<intptr_t>(wp)), static_cast<int>(lp));
#endif
        return false;
    }

    // Determine window client dimensions
    int client_w = client_width.load(std::memory_order_relaxed);
    int client_h = client_height.load(std::memory_order_relaxed);
#ifdef _WIN32
    if (hwnd && IsWindow(hwnd)) {
        RECT rc{};
        if (GetClientRect(hwnd, &rc)) {
            if (rc.right > rc.left) client_w = rc.right - rc.left;
            if (rc.bottom > rc.top) client_h = rc.bottom - rc.top;
        }
    }
#endif

    switch (message) {
        case WM_LBUTTONDOWN:
        case WM_LBUTTONDBLCLK: {
            std::lock_guard lock(mouse_mutex);
            // In menus, the click selects the slot under the cursor; off every slot it does nothing, and where the
            // highlight cannot be read (a dialog) it is the A button
            pointer_confirm_pending = false;
            if (in_menu && matches(Action::MenuConfirm, VK_LBUTTON)) {
                if (gamepad_detected.load(std::memory_order_relaxed)) break;
                if (HighlightedSlot()) {
                    if (auto slot = SlotAt(GET_X_LPARAM(lp), GET_Y_LPARAM(lp), client_w, client_h)) SetMenuTarget(*slot, true);
                    pointer_confirm_pending = true;
                    break;
                }
            }

            break;
        }
        case WM_MOUSEWHEEL:
        case WM_MOUSEHWHEEL: {
            if (in_menu && gamepad_detected.load(std::memory_order_relaxed)) break;
            int steps = 0;
            {
                std::lock_guard lock(mouse_mutex);
                int& accum = message == WM_MOUSEWHEEL ? wheel_v_accum : wheel_h_accum;
                accum += GET_WHEEL_DELTA_WPARAM(wp);
                steps = accum / WHEEL_DELTA;
                accum %= WHEEL_DELTA;
            }
            const auto positive = message == WM_MOUSEWHEEL ? bindings::WheelUp : bindings::WheelRight;
            const auto negative = message == WM_MOUSEWHEEL ? bindings::WheelDown : bindings::WheelLeft;
            const auto code = steps > 0 ? positive : negative;
            for (int i = 0; i < std::abs(steps); ++i) { press(code, true); press(code, false); }
            break;
        }
        case WM_MOUSEMOVE: {
            const int x = GET_X_LPARAM(lp);
            const int y = GET_Y_LPARAM(lp);
            std::lock_guard lock(mouse_mutex);
            if (!has_cursor_pos) {
                has_cursor_pos = true;
                last_cursor_x = x;
                last_cursor_y = y;
                break;
            }
            const int dx = x - last_cursor_x;
            const int dy = y - last_cursor_y;
            last_cursor_x = x;
            last_cursor_y = y;
            if (dx == 0 && dy == 0) break;

            if (in_menu) {
                if (gamepad_detected.load(std::memory_order_relaxed)) break;
                // hovering highlights the slot under the cursor, within the tabs or within the list
                if (HighlightedSlot()) {
                    if (auto slot = SlotAt(x, y, client_w, client_h); slot && !(menu_target.active && menu_target.press))
                        SetMenuTarget(*slot, false);
                } else if (test_mode_override.load(std::memory_order_relaxed) > 0) {
                    // For synthetic unit tests: pulse D-pad on relative dy
                    move_accum_y += dy;
                    if (move_accum_y <= -kMenuMoveStepPixels) {
                        dpad_steps.Push(0x01u);  // Up
                        move_accum_y = 0;
                    } else if (move_accum_y >= kMenuMoveStepPixels) {
                        dpad_steps.Push(0x02u);  // Down
                        move_accum_y = 0;
                    }
                }
            } else if (window_focused.load(std::memory_order_relaxed)) {
                mouse_look.AddFallback(dx, dy);
                POINT center{};
                if (CenterCursorInWindow(hwnd, center)) {
                    last_cursor_x = center.x;
                    last_cursor_y = center.y;
                }
            }
            break;
        }
        default:
            break;
    }
    return false;
}

void KeyboardPad(int port, input::Pad& pad) {
    if (port != 0) return;
    const bool physical_connected = pad.connected;
    SetGamepadDetected(physical_connected);
    pad.connected = true;

    const bool controls_open = ControlsCapturing();
    if (controls_were_open.exchange(controls_open) != controls_open) {
        Clear();
#ifdef _WIN32
        if (HWND hwnd = game_hwnd.load(std::memory_order_relaxed); hwnd && IsWindow(hwnd))
            PostMessageW(hwnd, kSyncCursorMsg, IsInMenuState() ? 1 : 0, 0);
        else ApplyCursorVisibilityOnWindowThread(nullptr, IsInMenuState());
#else
        ApplyCursorVisibilityOnWindowThread(nullptr, IsInMenuState());
#endif
    }
    if (controls_open) {
        Clear();
        pad = {};
        pad.connected = true;
        return;
    }

    const bool in_menu = IsInMenuState();
    const int menu_flag = in_menu ? 1 : 0;
    if (last_polled_menu_state.exchange(menu_flag, std::memory_order_relaxed) != menu_flag) {
#ifdef _WIN32
        if (HWND hwnd = game_hwnd.load(std::memory_order_relaxed); hwnd && IsWindow(hwnd)) {
            PostMessageW(hwnd, kSyncCursorMsg, static_cast<WPARAM>(menu_flag), 0);
        }
#else
        ApplyCursorVisibilityOnWindowThread(nullptr, in_menu);
#endif
    }

    {
        std::lock_guard lock(mouse_mutex);
        const auto now = Clock::now();
        const bool left_pressed = mouse_left.Sample(now);
        const bool right_pressed = mouse_right.Sample(now);
        const auto map = bindings::Get();
        bindings::InputState state{};
        for (size_t i = 0; i < state.size(); ++i)
            state[i] = keys[i].load(std::memory_order_relaxed) || binding_latches[i].Sample(now);
        if (in_menu) {
            if (pointer_confirm_pending) state[VK_LBUTTON] = false;
            if (gamepad_detected.load(std::memory_order_relaxed))
                for (const auto code : {VK_LBUTTON, VK_RBUTTON, VK_MBUTTON, VK_XBUTTON1, VK_XBUTTON2}) state[code] = false;
        }
        ApplyInputBindings(*map, state, in_menu, enter_on_selector.load(std::memory_order_relaxed), pad);

        if (in_menu) {
            // Enter advances a highlighted selector; ordinary rows/dialogs still receive A.
            // Keep keyboard input available even when a physical controller is connected.
            pad.buttons |= enter_steps.Sample(now);
            // In menus:
            // Left Click = Button A (Select)
            // Right Click = Button B (Back)
            // Delete = Button X (Delete)
            // Mouse Wheel & Cursor Move = D-Pad navigation
            if (!gamepad_detected.load(std::memory_order_relaxed)) {
                StepTowardTarget(now);
                if (left_pressed || mouse_left.Sample(now)) pad.analog[0] = 255;
                if (right_pressed || mouse_right.Sample(now)) pad.analog[1] = 255;
                pad.buttons |= dpad_steps.Sample(now);
            }
            mouse_look.Reset();
        } else {
            enter_steps.Reset();
            // In gameplay:
            // Left Click = Button X (Punch)
            // Right Click = Left Trigger (Lock-On / Guard)
            // Mouse Move = Camera Look (Right Analog Stick)

            if (!window_focused.load(std::memory_order_relaxed)) {
                mouse_look.Reset();
            } else {
                const MouseStick look = mouse_look.Poll(std::chrono::duration<double>(now.time_since_epoch()).count(),
                    GetMouseSensitivityX(), GetMouseSensitivityY(), GetMouseInvertY(), GetMouseSmoothing());
                if (look.x) pad.rx = look.x;
                if (look.y) pad.ry = look.y;
            }
        }
    }

    ReplayPad(port, pad);
}

bool InGameplay() { return !IsInMenuState(); }

}  // namespace hulk
