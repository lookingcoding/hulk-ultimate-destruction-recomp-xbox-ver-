# Hulk Recompiled on Android (arm64-v8a)

This folder is the Android build scaffold: a real, buildable app shell around SDL3's activity, with the port's native
library in [`app/src/main/cpp`](app/src/main/cpp). It is deliberately separate from the desktop CMake project, so
adding Android changes nothing about the Windows or Linux builds.

**The recompiled game is not linked into this build yet.** The library currently brings up SDL3, a GL ES 3.0 context and
the storage paths, presents a cleared frame, and logs what a device reports. That keeps the scaffold honest and
testable, and keeps the remaining work where it can be reviewed instead of hidden in one giant commit.

## Layout

| Path | What it is |
| --- | --- |
| `settings.gradle.kts`, `build.gradle.kts`, `gradle.properties` | the Gradle build (AGP 8.7.3, Gradle 8.12, JDK 17) |
| `app/build.gradle.kts` | the app module: compile/target SDK 35, min SDK 29, `arm64-v8a`, prefab on, `externalNativeBuild` |
| `app/src/main/AndroidManifest.xml` | SDL3's activity, GL ES 3.0 requirement, landscape, no custom UI |
| `app/src/main/java/org/hulkrecompiled/MainActivity.java` | `extends org.libsdl.app.SDLActivity`; names `SDL3` then `main` |
| `app/src/main/cpp/CMakeLists.txt` | its own CMake project; `find_package(SDL3 CONFIG)`; builds `libmain.so` |
| `app/src/main/cpp/android_main.cpp` | `SDL_main`: the Android counterpart of the SDK's `runtime/app/main.cpp` host |
| `tools/build-native.sh` | builds `libmain.so` with the NDK alone (what `.github/workflows/android.yml` runs) |

`sdk/` is not involved: none of the Android build reads it, so the SDK patches, the Windows build and the Linux CI are
untouched by this folder.

## SDL3

The one dependency is SDL3, the same version the SDK pins for the desktop builds (`release-3.4.16` in
`cmake/XbeRecomp.cmake`). It comes from SDL's official Android archive,
`SDL3-devel-3.4.16-android.zip` → `SDL3-3.4.16.aar`, which carries the `org.libsdl.app` Java classes, the prebuilt
`arm64-v8a` `libSDL3.so` and a prefab package for CMake.

The archive is **not** committed: it is a 16 MiB binary published as a release asset. `app/build.gradle.kts` downloads
it into `app/libs/` (git-ignored) once, checked against the release asset's SHA-256
(`e1da8d9298471ea4ab8c6d48a804c0ac5415f35f30fcf7eba61aa7357e165765`). To use a copy you already have:

```sh
./gradlew -p android assembleDebug -Psdl3Aar=/path/to/SDL3-3.4.16.aar   # or export SDL3_AAR
```

## Build the APK

Needs the Android SDK (`platforms;android-35`, `build-tools;35.0.0`), an NDK (r26+; the plugin's default is used unless
`ANDROID_NDK_LATEST_HOME`/`ANDROID_NDK_HOME` names one) and JDK 17.

```sh
export ANDROID_HOME=~/Android/Sdk          # or local.properties: sdk.dir=/path/to/sdk
export ANDROID_NDK_HOME=$ANDROID_HOME/ndk/27.2.12479018
cd android
gradle assembleDebug                        # or: ./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell am start -n org.hulkrecompiled/.MainActivity
adb logcat -s SDL:V HulkRecompiled:V
```

The Gradle wrapper properties pin Gradle 8.12, but `gradle-wrapper.jar` is not committed (a binary blob that the wrapper
would then have to be kept in step with). Run `gradle wrapper` once in `android/` if you want `./gradlew`.

On a device the log should show the SDL version and platform, the base/pref/internal/external storage paths, the GL ES
context, and one line that names the scaffold frame. Nothing else is drawn yet.

## Build just the native library (no SDK, no Gradle)

CI uses this path because it needs only the NDK:

```sh
ANDROID_NDK_HOME=/path/to/ndk ./android/tools/build-native.sh   # PYTHON=python on Windows Git Bash
```

It downloads the SDL3 archive (or takes `SDL3_AAR`), extracts it to a plain prefix with the archive's own
`__main__.py`, then configures `app/src/main/cpp` with the NDK toolchain file for `arm64-v8a`/`android-29` and checks the
result exports `SDL_main`. Output lands in `android/build/native/` (`libmain.so` beside its CMake cache).

The same configure by hand (`SDL3_DIR` and the package root-path mode are what the NDK toolchain needs: its
`CMAKE_FIND_ROOT_PATH` otherwise hides a prefix outside the sysroot):

```sh
cmake -S android/app/src/main/cpp -B /tmp/hulk-android -G Ninja \
  -DCMAKE_TOOLCHAIN_FILE=$ANDROID_NDK_HOME/build/cmake/android.toolchain.cmake \
  -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-29 -DANDROID_STL=c++_static \
  -DCMAKE_FIND_ROOT_PATH_MODE_PACKAGE=BOTH \
  -DSDL3_DIR=/path/to/extracted/sdl3/lib/cmake/SDL3
cmake --build /tmp/hulk-android
```

A verified local run produces `libmain.so` (ELF64 AArch64, needs `libSDL3.so`/`libGLESv2.so`/`liblog.so`) exporting
`SDL_main`.

## What the game itself still needs

In the order a bring-up would tackle them. None of these change the desktop builds; each is a non-Windows path beside
the existing one, the way `zzzzzzzzzze-linux-runtime.patch` already does for Linux. A read-only audit of the SDK's GL
backend (2026-12-07) is the source of the specifics below.

1. **A GL ES renderer.** `runtime/gpu/gl_backend.cpp` is desktop OpenGL 3.3: `<GL/gl.h>` and a `PFNGL...PROC` loader
   table (GL ES headers declare the functions directly), `#version 330 core` with no fragment `precision`,
   `glClearDepth` (ES has `glClearDepthf`), and `GL_BGRA` texture uploads (`Host::BGRA8` would fail). It is also an
   approximation renderer: it never reads `s.vs`/`s.ps`, so the HLSL generator in `runtime/gpu/shaders.cpp` is unused
   and no GLSL emitter exists — a real port needs one. GL ES 3.2 is the sensible floor (ASTC among other things).
2. **BC1/2/3 textures.** `runtime/gpu/texture.cpp` passes the Xbox's DXT blocks through as
   `GL_COMPRESSED_RGBA_S3TC_DXT*_EXT`, which mobile GPUs do not expose: a CPU BC1/2/3 → RGBA8 decoder is required
   before the game's textures can be uploaded at all.
3. **The render thread's GL context.** `runtime/xdk/d3d8.cpp` builds the backend through `CreateThreadedBackend()` by
   default and `runtime/gpu/render_thread.cpp` never calls `SDL_GL_MakeCurrent`, so draws run on a worker thread with no
   current context. That is survivable on the desktop and fatal on Android.
4. **The image's code library as a `.so`.** Linux already `dlopen`s the per-image library by name
   (`runtime/cpu/dispatch.cpp`); on Android that library has to be packaged into the APK's `lib/arm64-v8a` (or unpacked
   from the APK) and loaded with the same table lookups. On-device compilation of the image is not an option: API 29+
   forbids `exec`/`dlopen` of `app_data_file`, and `runtime/app/game_code.cpp` drives a host clang/lld.
5. **Audio.** `runtime/audio/sdl_audio.cpp` already asks SDL for the device instead of XAudio2; Android needs the
   device's preferred rate/channels and a much shorter buffer, and AAudio's default backend left alone.
6. **Where the game files live.** The desktop host finds `assets/` beside the executable and mounts a disc image as
   `D:`. Android has no such path: the game's files come from storage (`SDL_GetAndroidExternalStoragePath()` or a
   document-tree import), and the `hdd` save folder goes beside them.
7. **The frontend's ImGui backend.** The port's native Dolly menus draw through ImGui with `imgui_impl_opengl3`; the GL
   ES 3.0 loader replaces its desktop path. The menus themselves stay the game's own, as required.
8. **Input mapping.** The bindings page already maps pad buttons; Android adds touch (the port's own on-screen controls,
   not a Java UI) and the back gesture, which SDL forwards as a key event.

Each of those is a separate, reviewable change. `app/src/main/cpp/android_main.cpp` is where the host they replace gets
called from.
