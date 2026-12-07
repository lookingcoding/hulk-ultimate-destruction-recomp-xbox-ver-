# The Android native library: libmain.so, the library org.libsdl.app.SDLActivity loads and calls SDL_main in.
#
# It is its own CMake project on purpose. The top-level CMakeLists.txt describes the Windows/Linux port (Direct3D,
# XAudio2, COM and the recompiled image's Win32 host), and Android is neither: keeping this project separate means
# adding Android cannot configure, link or break a desktop build. Gradle builds it through externalNativeBuild, and a
# stand-alone configure builds it with the NDK alone (android/README.md).
cmake_minimum_required(VERSION 3.22)
project(HulkRecompiledAndroid LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# SDL3 comes from the official SDL3 Android archive (SDL3-3.4.16.aar): Gradle passes its prefab package to CMake, and a
# stand-alone configure is given the prefix the archive extracts to through CMAKE_PREFIX_PATH. Same SDL version the SDK
# pins for the desktop builds (cmake/XbeRecomp.cmake: release-3.4.16), so the host compiles against one SDL.
find_package(SDL3 CONFIG REQUIRED)

add_library(main SHARED android_main.cpp)
target_compile_definitions(main PRIVATE HULK_ANDROID=1)
target_link_libraries(main PRIVATE SDL3::SDL3 GLESv2 log android)

# SDLActivity derives the file name from getLibraries() ("main"), so the output has to be libmain.so exactly.
set_target_properties(main PROPERTIES OUTPUT_NAME "main")

# When the recompiled game's non-Windows host exists, it links in here rather than in a second project: main.cpp in the
# SDK becomes the host (the Linux patches already split the Win32 window code out of it), the SDK's GL backend needs a
# GL ES path, and the per-image code library is loaded by name instead of delay loading a .dll. android/README.md keeps
# the list of what that still needs.
