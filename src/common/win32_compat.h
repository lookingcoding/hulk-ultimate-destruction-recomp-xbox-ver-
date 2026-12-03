#pragma once
#ifdef _WIN32
#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>
#else
#include <chrono>
#include <cstdint>
#include <thread>

using UINT = unsigned int;
using WPARAM = uintptr_t;
using LPARAM = intptr_t;

#ifndef MAKEWPARAM
#define MAKEWPARAM(l, h) ((WPARAM)((uint16_t)(l) | ((uint32_t)(uint16_t)(h) << 16)))
#endif
#ifndef MAKELPARAM
#define MAKELPARAM(l, h) ((LPARAM)((uint16_t)(l) | ((uint32_t)(uint16_t)(h) << 16)))
#endif

constexpr unsigned int WM_SETFOCUS = 0x0007;
constexpr unsigned int WM_KILLFOCUS = 0x0008;
constexpr unsigned int WM_ACTIVATEAPP = 0x001C;
constexpr unsigned int WM_KEYDOWN = 0x0100;
constexpr unsigned int WM_KEYUP = 0x0101;
constexpr unsigned int WM_MOUSEMOVE = 0x0200;
constexpr unsigned int WM_LBUTTONDOWN = 0x0201;
constexpr unsigned int WM_LBUTTONUP = 0x0202;
constexpr unsigned int WM_RBUTTONDOWN = 0x0204;
constexpr unsigned int WM_RBUTTONUP = 0x0205;
constexpr unsigned int WM_MOUSEWHEEL = 0x020A;
constexpr unsigned int WM_XBUTTONDOWN = 0x020B;
constexpr unsigned int WM_XBUTTONUP = 0x020C;
constexpr unsigned int WM_MOUSEHWHEEL = 0x020E;

constexpr unsigned int VK_XBUTTON1 = 0x05;
constexpr unsigned int VK_RETURN = 0x0D;
constexpr unsigned int VK_SHIFT = 0x10;
constexpr unsigned int VK_ESCAPE = 0x1B;
constexpr unsigned int VK_SPACE = 0x20;
constexpr unsigned int VK_RIGHT = 0x27;

constexpr int MK_LBUTTON = 0x0001;
constexpr int MK_RBUTTON = 0x0002;
constexpr unsigned int XBUTTON1 = 0x0001;
constexpr unsigned int XBUTTON2 = 0x0002;
constexpr int WHEEL_DELTA = 120;

inline void Sleep(unsigned int ms) { std::this_thread::sleep_for(std::chrono::milliseconds(ms)); }
#endif
