# The Android native library: libmain.so, the library org.libsdl.app.SDLActivity loads and calls SDL_main in.
#
# It is its own CMake project on purpose. The top-level CMakeLists.txt describes the Windows/Linux port (Direct3D,
# XAudio2, COM and the recompiled image's Win32 host), and Android is neither: keeping this project separate means
# adding Android cannot configure, link or break a desktop build. Gradle builds it through externalNativeBuild, and a
# stand-alone configure builds it with the NDK alone (android/README.md).
#
# What it builds is the real game host, not a scaffold: the SDK's runtime/ (kernel, GPU, app), the port's src/common
# and src/game (the Dolly frontend, input, hooks and patches for this disc), the SDK's cross-platform SDL3 host
# (runtime/app/main.cpp) and the GL ES 3.2 renderer (runtime/gpu/gl_backend.cpp with XBE_GLES). The recompiled image
# itself is not linked in: runtime/app/game_code.cpp dlopens it from the APK's native library folder as
# libHulkRecompiled.so (the Android branch of patches/zzzzzzzzzzzf-android-game-code-loader.patch).
cmake_minimum_required(VERSION 3.22)
project(HulkRecompiledAndroid LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# The repository this app is built out of: android/app/src/main/cpp -> the project root.
get_filename_component(HULK_ROOT "${CMAKE_CURRENT_LIST_DIR}/../../../../.." ABSOLUTE)
set(HULK_SDK "${HULK_ROOT}/sdk")

# The recompiled guest and the host code written against it assume the x86 signed char, while ARM defaults to unsigned.
# The desktop project (CMakeLists.txt) and the SDK's cross-architecture branch set the same flags; -fno-strict-aliasing
# is what the desktop image target compiles with too.
add_compile_options(-fsigned-char -fno-strict-aliasing)

# SDL3 comes from the official SDL3 Android archive (SDL3-3.4.16.aar): Gradle passes its prefab package to CMake, and a
# stand-alone configure is given the prefix the archive extracts to through SDL3_DIR/CMAKE_PREFIX_PATH.
find_package(SDL3 CONFIG REQUIRED)

# --- The image's generated headers -------------------------------------------------
# The runtime compiles against what xbe_recomp writes out of config/game.toml: image_symbols.h (SYM_*, the XDK layout
# offsets and IMAGE_ABI), hook_exports.h, and code_stubs.cpp — the weak stubs of the image's functions that the port's
# hooks call by address, which dispatch.cpp rebinds to the library it opens with dlopen. The desktop build writes them
# (tools/Build.ps1, add_xbe_image in cmake/XbeRecomp.cmake) and the Linux host uses the same files.
#
# Three ways to get them, in order:
#   1. -DHULK_GENERATED_DIR=<dir> with the three files (what the desktop build leaves in generated/<image>), or
#   2. -DHULK_XBE_RECOMP=<xbe_recomp executable> / $XBE_RECOMP / one on PATH, which generates them into the build tree
#      at build time (xbe_recomp <config> <out> --xdk <xdk> --host-headers <src>, the same call the SDK uses), or
#   3. <repo>/generated/game, where the desktop build's junction points.
# Nothing is generated from a disc here: the Android APK carries the finished image as a library, and these headers
# only depend on the config, not on the xbe.
set(HULK_GENERATED_DIR "${HULK_ROOT}/generated/game" CACHE PATH
    "Folder holding the image's generated headers (image_symbols.h, hook_exports.h, code_stubs.cpp)")
set(HULK_XBE_RECOMP "" CACHE FILEPATH "xbe_recomp executable that generates the image's host headers")

function(hulk_has_generated_headers dir out)
    if(EXISTS "${dir}/image_symbols.h" AND EXISTS "${dir}/hook_exports.h" AND EXISTS "${dir}/code_stubs.cpp")
        set(${out} TRUE PARENT_SCOPE)
    else()
        set(${out} FALSE PARENT_SCOPE)
    endif()
endfunction()

hulk_has_generated_headers("${HULK_GENERATED_DIR}" hulk_generated_ready)
if(hulk_generated_ready)
    set(HULK_GEN "${HULK_GENERATED_DIR}")
    message(STATUS "Hulk: generated image headers from ${HULK_GEN}")
else()
    set(hulk_recomp "${HULK_XBE_RECOMP}")
    if(NOT hulk_recomp AND DEFINED ENV{XBE_RECOMP})
        set(hulk_recomp "$ENV{XBE_RECOMP}")
    endif()
    if(NOT hulk_recomp)
        find_program(hulk_recomp xbe_recomp)
    endif()
    if(NOT hulk_recomp)
        message(FATAL_ERROR
            "The Android host needs the image's generated headers (image_symbols.h, hook_exports.h, code_stubs.cpp) in "
            "${HULK_GENERATED_DIR}.\n"
            "Run the desktop build once (build.bat, which writes generated/game), or point HULK_GENERATED_DIR at a folder "
            "that has them, or set HULK_XBE_RECOMP/XBE_RECOMP to a built xbe_recomp so they are generated here.")
    endif()

    set(HULK_GEN "${CMAKE_CURRENT_BINARY_DIR}/generated/game")
    set(HULK_GEN_USA "${CMAKE_CURRENT_BINARY_DIR}/generated/game_usa")
    file(GLOB HULK_HOST_SOURCES CONFIGURE_DEPENDS "${HULK_ROOT}/src/*/*.cpp" "${HULK_ROOT}/src/*/*.h")
    add_custom_command(
        OUTPUT "${HULK_GEN}/image_symbols.h" "${HULK_GEN}/hook_exports.h" "${HULK_GEN}/code_stubs.cpp"
        COMMAND "${CMAKE_COMMAND}" -E make_directory "${HULK_GEN}"
        COMMAND "${hulk_recomp}" "${HULK_ROOT}/config/game.toml" "${HULK_GEN}" --xdk "${HULK_SDK}/xdk"
                --host-headers "${HULK_ROOT}/src"
        DEPENDS "${HULK_ROOT}/config/game.toml" ${HULK_HOST_SOURCES}
        COMMENT "Generating the EU image's headers and the host's code stubs"
        VERBATIM)
    add_custom_target(hulk_host_headers DEPENDS "${HULK_GEN}/image_symbols.h" "${HULK_GEN}/hook_exports.h"
                                               "${HULK_GEN}/code_stubs.cpp")
    add_custom_command(
        OUTPUT "${HULK_GEN_USA}/image_symbols.h" "${HULK_GEN_USA}/hook_exports.h" "${HULK_GEN_USA}/code_stubs.cpp"
        COMMAND "${CMAKE_COMMAND}" -E make_directory "${HULK_GEN_USA}"
        COMMAND "${hulk_recomp}" "${HULK_ROOT}/config/game_usa.toml" "${HULK_GEN_USA}" --xdk "${HULK_SDK}/xdk"
                --host-headers "${HULK_ROOT}/src"
        DEPENDS "${HULK_ROOT}/config/game_usa.toml" ${HULK_HOST_SOURCES}
        COMMENT "Generating the USA image's headers and the host's code stubs"
        VERBATIM)
    add_custom_target(hulk_host_headers_usa DEPENDS "${HULK_GEN_USA}/image_symbols.h" "${HULK_GEN_USA}/hook_exports.h"
                                                   "${HULK_GEN_USA}/code_stubs.cpp")
    message(STATUS "Hulk: EU & USA image headers generated at build time by ${hulk_recomp}")
endif()
if(NOT DEFINED HULK_GEN_USA)
    set(HULK_GEN_USA "${HULK_ROOT}/generated/game_usa")
endif()

# --- The image's SHA-1 -----------------------------------------------------------------
file(STRINGS "${HULK_ROOT}/config/game.toml" hulk_sha1_line REGEX "^sha1 *=")
string(REGEX REPLACE "^sha1 *= *\"([0-9a-fA-F]+)\".*$" "\\1" hulk_image_sha1 "${hulk_sha1_line}")
string(LENGTH "${hulk_image_sha1}" hulk_image_sha1_len)
if(NOT hulk_image_sha1_len EQUAL 40)
    message(FATAL_ERROR "config/game.toml has no 40-char hex sha1 (got '${hulk_image_sha1}'): the host cannot check the game files it loads")
endif()
set(HULK_XBE_HASH "${CMAKE_CURRENT_BINARY_DIR}/HulkRecompiled_xbe.cpp")
file(CONFIGURE OUTPUT "${HULK_XBE_HASH}" CONTENT "extern const char kImageSha1[] = \"${hulk_image_sha1}\";\n")

file(STRINGS "${HULK_ROOT}/config/game_usa.toml" hulk_usa_sha1_line REGEX "^sha1 *=")
string(REGEX REPLACE "^sha1 *= *\"([0-9a-fA-F]+)\".*$" "\\1" hulk_usa_image_sha1 "${hulk_usa_sha1_line}")
string(LENGTH "${hulk_usa_image_sha1}" hulk_usa_image_sha1_len)
if(NOT hulk_usa_image_sha1_len EQUAL 40)
    message(FATAL_ERROR "config/game_usa.toml has no 40-char hex sha1 (got '${hulk_usa_image_sha1}')")
endif()
set(HULK_USA_XBE_HASH "${CMAKE_CURRENT_BINARY_DIR}/HulkRecompiledUSA_xbe.cpp")
file(CONFIGURE OUTPUT "${HULK_USA_XBE_HASH}" CONTENT "extern const char kImageSha1[] = \"${hulk_usa_image_sha1}\";\n")

# --- ImGui and toml++ --------------------------------------------------------------
# The port's native Dolly frontend draws through ImGui (imgui_impl_sdl3 + imgui_impl_opengl3) and reads its settings
# and configs with toml++. The SDK pins both (cmake/XbeRecomp.cmake); a checkout can be reused instead of fetching.
include(FetchContent)

set(HULK_IMGUI_DIR "" CACHE PATH "imgui checkout to reuse (default: v1.91.0 fetched)")
if(HULK_IMGUI_DIR)
    set(hulk_imgui "${HULK_IMGUI_DIR}")
else()
    FetchContent_Declare(imgui GIT_REPOSITORY https://github.com/ocornut/imgui.git GIT_TAG v1.91.0 GIT_SHALLOW TRUE)
    FetchContent_MakeAvailable(imgui)
    set(hulk_imgui "${imgui_SOURCE_DIR}")
endif()

set(TOMLPLUSPLUS_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(HULK_TOMLPLUSPLUS_DIR "" CACHE PATH "toml++ (v3.4.0) checkout to reuse")
if(HULK_TOMLPLUSPLUS_DIR)
    add_library(hulk_tomlplusplus INTERFACE)
    target_include_directories(hulk_tomlplusplus INTERFACE "${HULK_TOMLPLUSPLUS_DIR}/include")
    set(hulk_toml hulk_tomlplusplus)
else()
    FetchContent_Declare(tomlplusplus GIT_REPOSITORY https://github.com/marzer/tomlplusplus.git GIT_TAG v3.4.0
                                       GIT_SHALLOW TRUE)
    FetchContent_MakeAvailable(tomlplusplus)
    set(hulk_toml tomlplusplus::tomlplusplus)
endif()

# --- The library -------------------------------------------------------------------
# The SDK runtime (its own host in app/main.cpp, the kernel, the GPU backends), the port's common and per-image code,
# the generated stubs, the Android entry point, and the ImGui backend the Dolly menus draw through.
file(GLOB HULK_RUNTIME_SOURCES CONFIGURE_DEPENDS "${HULK_SDK}/runtime/*/*.cpp")
file(GLOB HULK_GAME_SOURCES CONFIGURE_DEPENDS "${HULK_ROOT}/src/common/*.cpp" "${HULK_ROOT}/src/game/*.cpp")

add_library(main SHARED
    android_main.cpp
    ${HULK_RUNTIME_SOURCES}
    ${HULK_GAME_SOURCES}
    "${HULK_GEN}/code_stubs.cpp"
    "${HULK_XBE_HASH}"
    "${hulk_imgui}/imgui.cpp"
    "${hulk_imgui}/imgui_draw.cpp"
    "${hulk_imgui}/imgui_tables.cpp"
    "${hulk_imgui}/imgui_widgets.cpp"
    "${hulk_imgui}/backends/imgui_impl_sdl3.cpp"
    "${hulk_imgui}/backends/imgui_impl_opengl3.cpp")
set_source_files_properties("${HULK_GEN}/code_stubs.cpp" PROPERTIES GENERATED TRUE)
if(TARGET hulk_host_headers)
    add_dependencies(main hulk_host_headers)
endif()

target_include_directories(main PRIVATE
    "${HULK_ROOT}/src"
    "${HULK_SDK}/runtime"
    "${HULK_GEN}"
    "${hulk_imgui}")

target_compile_definitions(main PRIVATE
    HULK_ANDROID=1
    # the GL ES 3.2 renderer: runtime/gpu/gl_backend.cpp takes its entry points from libGLESv3 instead of loading
    # desktop GL, expands DXT textures on the CPU when the driver has no S3TC, and draws a BGRA upload as RGBA
    XBE_GLES=1
    # the image is a library dlopen'd from the APK, not code linked beside the host (runtime/cpu/dispatch.cpp)
    X86_GAME_CODE_DYNAMIC=1
    # imgui_impl_opengl3.cpp for ES 3 (GLES3/gl3.h, "#version 300 es")
    IMGUI_IMPL_OPENGL_ES3=1)

target_link_libraries(main PRIVATE SDL3::SDL3 ${hulk_toml} GLESv3 EGL log android dl)

# The dlopen'd image resolves the host's symbols (x86_trap, the kernel exports, the CRT) through libmain, so the
# dynamic symbol table has to carry them; 16 KB pages are what Android 15 devices and newer use.
target_link_options(main PRIVATE -Wl,--export-dynamic -Wl,-z,max-page-size=16384)

# SDLActivity derives the file name from getLibraries() ("main"), so the output has to be libmain.so exactly.
set_target_properties(main PROPERTIES OUTPUT_NAME "main")

# Second host library for the North American (USA) release, loaded by MainActivity when a USA ISO is installed.
if(TARGET hulk_host_headers_usa OR EXISTS "${HULK_GEN_USA}/code_stubs.cpp")
    add_library(main_usa SHARED
        android_main.cpp
        ${HULK_RUNTIME_SOURCES}
        ${HULK_GAME_SOURCES}
        "${HULK_GEN_USA}/code_stubs.cpp"
        "${HULK_USA_XBE_HASH}"
        "${hulk_imgui}/imgui.cpp"
        "${hulk_imgui}/imgui_draw.cpp"
        "${hulk_imgui}/imgui_tables.cpp"
        "${hulk_imgui}/imgui_widgets.cpp"
        "${hulk_imgui}/backends/imgui_impl_sdl3.cpp"
        "${hulk_imgui}/backends/imgui_impl_opengl3.cpp")
    set_source_files_properties("${HULK_GEN_USA}/code_stubs.cpp" PROPERTIES GENERATED TRUE)
    if(TARGET hulk_host_headers_usa)
        add_dependencies(main_usa hulk_host_headers_usa)
    endif()
    target_include_directories(main_usa PRIVATE
        "${HULK_ROOT}/src"
        "${HULK_SDK}/runtime"
        "${HULK_GEN_USA}"
        "${hulk_imgui}")
    target_compile_definitions(main_usa PRIVATE
        HULK_ANDROID=1
        HULK_USA=1
        XBE_GLES=1
        X86_GAME_CODE_DYNAMIC=1
        IMGUI_IMPL_OPENGL_ES3=1)
    target_link_libraries(main_usa PRIVATE SDL3::SDL3 ${hulk_toml} GLESv3 EGL log android dl)
    target_link_options(main_usa PRIVATE -Wl,--export-dynamic -Wl,-z,max-page-size=16384)
    set_target_properties(main_usa PROPERTIES OUTPUT_NAME "main_usa")
endif()

if(HULK_HOOK_ASSETS)
    get_filename_component(ndk_bin "${CMAKE_CXX_COMPILER}" DIRECTORY)
    find_program(HULK_LLVM_NM llvm-nm PATHS "${ndk_bin}" NO_DEFAULT_PATH REQUIRED)
    foreach(host main main_usa)
        if(NOT TARGET ${host})
            continue()
        endif()
        set(header "${HULK_HOOK_ASSETS}/recomp/${host}-hooks.h")
        set(generator "${CMAKE_CURRENT_SOURCE_DIR}/guest-hooks.cmake")
        set_property(TARGET ${host} APPEND PROPERTY LINK_DEPENDS "${generator}")
        add_custom_command(TARGET ${host} POST_BUILD
            COMMAND "${CMAKE_COMMAND}" "-DNM=${HULK_LLVM_NM}" "-DHOST=$<TARGET_FILE:${host}>"
                    "-DHEADER=${header}" -P "${generator}"
            BYPRODUCTS "${header}" VERBATIM)
    endforeach()
endif()
