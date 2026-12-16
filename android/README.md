# Hulk Recompiled on Android (arm64-v8a, Tester Preview)

The [Android tester preview](https://github.com/lookingcoding/hulk-ultimate-destruction-recomp-xbox-ver-/releases/tag/v0.5.9-android-preview.4) targets ARM64 devices. The changes below to guest linking and cache validation are newer than Preview 4.

This folder holds the Android build: a first-run ISO/XISO launcher (`LauncherActivity`), the on-device ARM64 recompiler/compiler/repacker pipeline (`xbe_recomp` + `clang` + `lld` + `apksig`), SDL3's activity (`MainActivity`), and both EU (`libmain.so`) and USA (`libmain_usa.so`) native host libraries in [`app/src/main/cpp`](app/src/main/cpp).

**Testing requires a controller.** Full gameplay on a physical Android device is still unverified. The preview repacks itself with a public debug key, so a matching signature cannot authenticate a download. Use the project release page and verify the APK checksum. Never bundle a production signing key. Back up saves before testing and avoid interrupting disc replacement. Report the first failing stage and a reviewed log on [#33](https://github.com/lookingcoding/hulk-ultimate-destruction-recomp-xbox-ver-/issues/33).

The launcher checks the cached executable against the recorded SHA-1 and re-extracts it from the disc on mismatch. This recovers a stale executable after an interruption. It does not guarantee recovery of every interrupted file swap.

The device invokes LLD directly. The launcher links against the selected regional host, ARM64 builtins, unwind support and Android API 29 system library stubs. Missing symbols now fail the link before repacking. The APK test exercises the same command with both hosts and checks the generated ELF dependencies.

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
| `tools/build-game-so.ps1`, `tools/build-game-so.sh` | build the recompiled image as `jniLibs/arm64-v8a/libHulkRecompiled[USA].so`, the library the APK ships (see [Build the game library](#build-the-game-library-arm64-image)) |

This project never compiles or links `sdk/`: the Windows build and the Linux CI are untouched by it. What the port does
add to the SDK are two patches under `patches/`, applied to `sdk/` by `tools/Build.ps1` in name order, the way the Linux
ones already are:

| Patch | What it adds |
| --- | --- |
| `zzzzzzzzzzzf-android-game-code-loader.patch` | `runtime/app/game_code.cpp`'s Android path: `dlopen`s the recompiled image from the APK as a prebuilt library instead of running clang, lld and `xbe_recomp` on the device |
| `zzzzzzzzzzzg-android-storage-paths.patch` | `runtime/app/main.cpp`'s `ExeDir()`/`BinDir()`: the APK's native library folder and the app's own storage instead of `/proc/self/exe` |

## Where the game's code comes from

Android 10 (API 29) and later refuse `exec` and `dlopen` of a file the app wrote itself, so the recompiled image cannot
be built on the device: `clang`, `lld` and `xbe_recomp` cannot run there, and a library they produced could not be
loaded if they did. It is built on a PC instead — the desktop build already produces exactly that — and packaged into
the APK:

| | |
| --- | --- |
| file | `app/src/main/jniLibs/arm64-v8a/libHulkRecompiled.so`, or `libHulkRecompiledUSA.so` for the North American release |
| found by | `dlopen("libHulkRecompiled.so", RTLD_NOW \| RTLD_GLOBAL)`, which searches the APK's native library folder; no path is involved |
| must export | `X86FuncMappings`, `X86Continuations`, `X86CodeBase`, `X86CodeEnd`, `X86EntryPoint` — what `runtime/cpu/dispatch.cpp` binds |
| name checked against | `GameInfo::images` (`src/common/game_info.cpp`), so an APK for one release does not load the other's library |

`jniLibs/` is git-ignored: the library is the per-disc recompiled image, not source. Without it the APK still builds
and starts, and `runtime/app/game_code.cpp` logs one error naming the library it looked for and where it belongs.

## Build the game library (arm64 image)

`tools/build-game-so.ps1` (Windows PowerShell) and `tools/build-game-so.sh` (Linux/macOS) produce that library from the
player's own files. They only need the NDK (r26+), the desktop build's `xbe_recomp`, and `assets/` for the release being
built:

```powershell
./android/tools/build-game-so.ps1                       # EU: libHulkRecompiled.so
./android/tools/build-game-so.ps1 -Region usa -Jobs 12  # NA: libHulkRecompiledUSA.so
```

```sh
./android/tools/build-game-so.sh                        # the same, -r usa -j 12 for the other release
```

In order:

1. **Generate.** `xbe_recomp config/game.toml --xdk sdk/xdk` — the command the desktop build runs, so the C++ is the
   same (`generated/game`; `config/game_usa.toml` and `generated/game_usa` for the other release). `-GeneratedDir`
   reuses an image that is already there instead, which needs neither `assets/` nor `xbe_recomp`.
2. **Compile.** Every `x86_recomp.<n>.cpp` (`partitions = 128` in the config) plus `x86_func_mapping.cpp`, which holds
   the image's tables, for `aarch64-linux-android29` with the NDK's clang: `-O2 -std=c++20 -fsigned-char
   -fno-strict-aliasing -fPIC -fvisibility=default -nostdinc -nostdinc++`, with `sdk/runtime/cpu/freestanding` in place
   of a C library — the flags the desktop builds its game DLL with. The biggest files go first, `-Jobs` at a time.
   Default visibility is deliberate: the host's weak stubs (`code_stubs.cpp`) look the image's functions up by name
   through `X86CodeImports`, so `sub_<va>` has to be in the dynamic symbol table too.
3. **Link.** One `-shared` link into `jniLibs/arm64-v8a/`, with `-Wl,-z,max-page-size=16384` (Android 15 and later map
   whole 16 KB segments) and `-Wl,--allow-shlib-undefined`: the runtime's own symbols (`x86_icall`, the host's
   overrides) are found when the library loads beside `libmain.so`, the way the Windows DLL imports them from its
   executable.
4. **Check.** `llvm-readelf` has to find an ELF64 AArch64 shared object exporting the five tables in the first table
   above, or the script fails instead of leaving a library a device would refuse. `build-native.sh` repeats the same
   check on whatever is in `jniLibs/`.

One detail about those tables: the generated file declares them as namespace-scope `const`s, which C++ gives internal
linkage, so clang would neither export nor even emit them (nothing in that file uses them). Both scripts write a small
header that declares them `extern` and pass it with `-include` to that one file, which gives the definitions in it
external linkage.

Options both take: `-Ndk`/`--ndk`, `-Jobs`/`-j`, `-XbeRecomp`/`--xbe-recomp`, `-GeneratedDir`/`--generated-dir`,
`-OutDir`/`--out-dir`, `-WorkDir`/`--work-dir`, `-Force`/`-f` (`--help` lists them). Objects and logs stay out of the
repository, by default in `D:\Projects\Build Cache\Hulk Recompiled\android-arm64\<game>` on this workstation and in
`android/build/game-so/<game>` where there is no `D:` build cache; a rebuild only recompiles what changed.

A verified EU run on 8 cores (2026-12-07, NDK r27c, `generated/game` from the desktop build) compiled all 129 files in
2.7 min into a 32.4 MB `libHulkRecompiled.so` (`SHA-256 3ec926b544450d134e15aef3f11bce092d5d75a589e03fd91aeaa181a33d5a76`):
ELF64 AArch64, `NEEDED libc.so libdl.so libm.so`, all five tables in `--dyn-syms`, and every `LOAD` segment aligned to
`0x4000`. A second run reuses the objects and only links. One file can run the compiler out of memory when all eight
slots hold a megabyte of generated code at once (`LLVM ERROR: out of memory`); that file is retried on its own, and
lowering `-Jobs` is the way to make it rarer on a smaller machine.

## Where the game's files go

`runtime/app/main.cpp`'s Android path takes both roots from SDL, which reads them from the activity's `Context`:

| | `ExeDir()` — what the game reads and writes | `BinDir()` — the libraries |
| --- | --- | --- |
| source | `SDL_GetAndroidExternalStoragePath()`, i.e. `getExternalFilesDir()`; `getFilesDir()` when no external storage is mounted | the APK's native library folder, found with `dladdr` on this library |
| on a device | `/sdcard/Android/data/org.hulkrecompiled/files/` | `/data/app/…/org.hulkrecompiled/lib/arm64/` |

The folders beside the executable on a desktop therefore sit under that external folder on a device:

| Desktop | Android |
| --- | --- |
| `assets/` (the disc image, or `default.xbe` with its folders) | `Android/data/org.hulkrecompiled/files/assets/` |
| `settings.toml` | `…/files/settings.toml` |
| `logs/` | `…/files/logs/` |
| `hdd/` (saves) | `…/files/hdd/` |

`assets/` is created on first start, so there is somewhere to copy the disc image to with a file manager. Nothing asks
for a storage permission: an app's own storage needs none.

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

The recompiled image is an earlier, separate step — [Build the game library](#build-the-game-library-arm64-image) —
because it needs the disc and the desktop toolchain, not the SDK. An APK built without it still installs and starts; it
logs the library it looked for and where it belongs.

On a device the log should show the SDL version and platform, the base/pref/internal/external storage paths, the GL ES
context, and one line that names the scaffold frame. Nothing else is drawn yet.

## Build just the native library (no SDK, no Gradle)

CI uses this path because it needs only the NDK:

```sh
ANDROID_NDK_HOME=/path/to/ndk ./android/tools/build-native.sh   # PYTHON=python on Windows Git Bash
```

It downloads the SDL3 archive (or takes `SDL3_AAR`), extracts it to a plain prefix with the archive's own
`__main__.py`, then configures `app/src/main/cpp` with the NDK toolchain file for `arm64-v8a`/`android-29` and checks the
result exports `SDL_main`. When a game library is in `jniLibs/arm64-v8a`, it also checks that it is arm64 and exports
the five tables the loader binds, so a library built for the wrong ABI or from a different generator fails here rather
than on a device. Output lands in `android/build/native/` (`libmain.so` beside its CMake cache).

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
4. **A library to load.** The loader is in (`zzzzzzzzzzzf-android-game-code-loader.patch`): the name, the exported
   tables and the error when the library is missing are settled. `tools/build-game-so.ps1` and `.sh` now produce the
   library itself (see [Build the game library](#build-the-game-library-arm64-image)), and the descriptor-side half is
   the last gap: no Android `dispatch::Load` exists yet in `runtime/cpu/dispatch.cpp` (only the Windows one), so a
   library that is packaged is opened and checked but not yet bound.
5. **Audio.** `runtime/audio/sdl_audio.cpp` already asks SDL for the device instead of XAudio2; Android needs the
   device's preferred rate/channels and a much shorter buffer, and AAudio's default backend left alone.
6. **The game files themselves.** The paths are settled (`zzzzzzzzzzzg-android-storage-paths.patch`): the desktop's
   `assets/`, `settings.toml`, `logs/` and `hdd/` sit under the app's external storage on a device. The *import* is not:
   today the disc image is copied there with a file manager, and SAF (`ACTION_OPEN_DOCUMENT` → a `ParcelFileDescriptor`
   that `kernel::Disc` takes) is the friendlier path.
7. **The frontend's ImGui backend.** The port's native Dolly menus draw through ImGui with `imgui_impl_opengl3`; the GL
   ES 3.0 loader replaces its desktop path. The menus themselves stay the game's own, as required.
8. **Input mapping.** The bindings page already maps pad buttons; Android adds touch (the port's own on-screen controls,
   not a Java UI) and the back gesture, which SDL forwards as a key event.
9. **The host itself.** `runtime/app/main.cpp`'s SDL path still asks for a desktop GL 3.3 core context and runs its
   message loop from `main()`; on Android the activity's `SDL_main` (`app/src/main/cpp/android_main.cpp`) has to drive
   it, with a GL ES context and the lifecycle events (background/foreground, context loss) that a device needs.

Each of those is a separate, reviewable change. `app/src/main/cpp/android_main.cpp` is where the host they replace gets
called from.
