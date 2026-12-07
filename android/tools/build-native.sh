# build-native.sh builds the Android native library (libmain.so) with the NDK alone: no Gradle, no Android SDK.
#
# It is what .github/workflows/android.yml runs, and it is the quickest way to see whether app/src/main/cpp still
# compiles for arm64-v8a without waiting for a full APK build. The APK itself comes from Gradle (android/README.md).
#
#   ANDROID_NDK_HOME=/path/to/ndk ./android/tools/build-native.sh
#
# Environment:
#   ANDROID_NDK_HOME       the NDK to build with (ANDROID_NDK_LATEST_HOME and $ANDROID_HOME/ndk/<newest> also work)
#   SDL3_AAR               an existing SDL3-<version>.aar; without it the pinned release asset is downloaded to app/libs
#   HULK_ANDROID_OUT       the build folder (default: android/build/native)
#   HULK_GENERATED_DIR     the image's generated headers (image_symbols.h, hook_exports.h, code_stubs.cpp), default
#                          generated/game in the repository: what the desktop build writes with xbe_recomp
#   XBE_RECOMP             a built xbe_recomp to generate those three files when HULK_GENERATED_DIR has none
#   HULK_IMGUI_DIR         an imgui checkout to use instead of fetching v1.91.0
#   HULK_TOMLPLUSPLUS_DIR  a toml++ (v3.4.0) checkout to use instead of fetching it
#
# The library is the real game host now, so it needs the image's generated headers: run the desktop build once (build.bat
# writes generated/game), or point HULK_GENERATED_DIR at the folder, or set XBE_RECOMP. They only come out of the config,
# not the disc: the APK carries the finished arm64 image as jniLibs/arm64-v8a/libHulkRecompiled.so (android/README.md).
set -eu

android_dir=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
repo_dir=$(CDPATH= cd -- "$android_dir/.." && pwd)
sdl3_version=3.4.16
sdl3_aar_name="SDL3-$sdl3_version.aar"
sdl3_sha256=e1da8d9298471ea4ab8c6d48a804c0ac5415f35f30fcf7eba61aa7357e165765
sdl3_url="https://github.com/libsdl-org/SDL/releases/download/release-$sdl3_version/SDL3-devel-$sdl3_version-android.zip"
out=${HULK_ANDROID_OUT:-$android_dir/build/native}
generated=${HULK_GENERATED_DIR:-$repo_dir/generated/game}
recomp=${XBE_RECOMP:-}

ndk=${ANDROID_NDK_HOME:-${ANDROID_NDK_LATEST_HOME:-}}
if [ -z "$ndk" ] && [ -n "${ANDROID_HOME:-}" ] && [ -d "$ANDROID_HOME/ndk" ]; then
    ndk=$ANDROID_HOME/ndk/$(ls -1 "$ANDROID_HOME/ndk" | sort -V | tail -1)
fi
if [ ! -f "$ndk/build/cmake/android.toolchain.cmake" ]; then
    echo "No NDK found: set ANDROID_NDK_HOME to a folder holding build/cmake/android.toolchain.cmake" >&2
    exit 1
fi
cmake=$(command -v cmake || true)
if [ -z "$cmake" ]; then
    echo "cmake was not found on PATH" >&2
    exit 1
fi

# The runtime is compiled against image_symbols.h, hook_exports.h and code_stubs.cpp: either the desktop build's output
# (or any folder holding them), or xbe_recomp writes them into the build tree. Without either there is nothing to
# compile the host against, so say where they come from rather than let CMake stop with the same news much later.
if [ ! -f "$generated/image_symbols.h" ] && [ -z "$recomp" ]; then
    guess=$(command -v xbe_recomp || true)
    if [ -n "${guess:-}" ]; then
        recomp=$guess
    else
        echo "No image headers in $generated, and no XBE_RECOMP to generate them." >&2
        echo "Run the desktop build once (build.bat writes generated/game), or set HULK_GENERATED_DIR to a folder with" >&2
        echo "image_symbols.h, hook_exports.h and code_stubs.cpp, or set XBE_RECOMP to a built xbe_recomp." >&2
        exit 1
    fi
fi

sha256_of() {
    if command -v sha256sum >/dev/null 2>&1; then
        sha256sum "$1" | cut -d' ' -f1
    else
        shasum -a 256 "$1" | cut -d' ' -f1
    fi
}

mkdir -p "$out"
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT

# SDL3 comes from its official Android archive: the Java classes, libSDL3.so for arm64-v8a and the CMake package it
# declares. Only the arm64-v8a pieces are unpacked.
aar=${SDL3_AAR:-$android_dir/app/libs/$sdl3_aar_name}
if [ ! -f "$aar" ]; then
    mkdir -p "$android_dir/app/libs"
    echo "Downloading $sdl3_url"
    curl -fsSL -o "$work/sdl3.zip" "$sdl3_url"
    actual=$(sha256_of "$work/sdl3.zip")
    if [ "$actual" != "$sdl3_sha256" ]; then
        echo "SDL3 archive: SHA-256 $actual does not match the pinned $sdl3_sha256" >&2
        exit 1
    fi
    unzip -q "$work/sdl3.zip" "$sdl3_aar_name" -d "$work"
    cp "$work/$sdl3_aar_name" "$aar"
fi

# the archive is a prefab package; SDL3Config.cmake reads a plain prefix (include/, lib/<abi>/libSDL3.so, lib/cmake/SDL3)
prefix=$out/sdl3
if [ ! -f "$prefix/lib/cmake/SDL3/SDL3Config.cmake" ]; then
    echo "Unpacking $sdl3_aar_name to $prefix"
    unzip -q "$aar" -d "$work/aar"
    mkdir -p "$prefix/include" "$prefix/lib/arm64-v8a" "$prefix/lib/cmake/SDL3" "$prefix/share/java/SDL3" \
        "$prefix/share/licenses/SDL3"
    cp -R "$work/aar/prefab/modules/SDL3-Headers/include/." "$prefix/include/"
    cp "$work/aar/prefab/modules/SDL3-shared/libs/android.arm64-v8a/libSDL3.so" "$prefix/lib/arm64-v8a/"
    cp "$work/aar/prefab/modules/SDL3_test/libs/android.arm64-v8a/libSDL3_test.a" "$prefix/lib/arm64-v8a/"
    cp "$work/aar/cmake/"*.cmake "$prefix/lib/cmake/SDL3/"
    cp "$work/aar/classes.jar" "$prefix/share/java/SDL3/SDL3-$sdl3_version.jar"
    cp "$work/aar/META-INF/LICENSE.txt" "$prefix/share/licenses/SDL3/LICENSE.txt"
fi

set -- \
    -DCMAKE_TOOLCHAIN_FILE="$ndk/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI=arm64-v8a \
    -DANDROID_PLATFORM=android-29 \
    -DANDROID_STL=c++_static \
    -DCMAKE_BUILD_TYPE=RelWithDebInfo \
    -DCMAKE_FIND_ROOT_PATH_MODE_PACKAGE=BOTH \
    -DSDL3_DIR="$prefix/lib/cmake/SDL3" \
    -DHULK_GENERATED_DIR="$generated"
if [ -n "$recomp" ]; then set -- "$@" -DHULK_XBE_RECOMP="$recomp"; fi
if [ -n "${HULK_IMGUI_DIR:-}" ]; then set -- "$@" -DHULK_IMGUI_DIR="$HULK_IMGUI_DIR"; fi
if [ -n "${HULK_TOMLPLUSPLUS_DIR:-}" ]; then set -- "$@" -DHULK_TOMLPLUSPLUS_DIR="$HULK_TOMLPLUSPLUS_DIR"; fi

"$cmake" -S "$android_dir/app/src/main/cpp" -B "$out/build" -G Ninja "$@"
"$cmake" --build "$out/build" --parallel 4

lib=$out/build/libmain.so
if [ ! -f "$lib" ]; then
    echo "The build produced no libmain.so in $out/build" >&2
    exit 1
fi

# SDLActivity loads libmain.so by name and calls SDL_main, so a library without that symbol is useless on a device
readelf=$(ls "$ndk"/toolchains/llvm/prebuilt/*/bin/llvm-readelf 2>/dev/null | head -1)
if [ -n "$readelf" ] && ! "$readelf" --dyn-syms "$lib" | grep -q ' SDL_main$'; then
    echo "$lib does not export SDL_main" >&2
    exit 1
fi

# The APK's game code, when one was packaged into it (android/README.md): arm64, and exporting the tables
# runtime/cpu/dispatch.cpp binds by name. It stays optional — an APK without it builds, starts, and logs the library it
# looked for — but one that is there and wrong should not reach a device.
if [ -n "$readelf" ]; then
    for so in "$android_dir"/app/src/main/jniLibs/arm64-v8a/libHulkRecompiled*.so; do
        [ -f "$so" ] || continue
        machine=$("$readelf" -h "$so" | sed -n 's/^ *Machine: *//p')
        if [ "$machine" != "AArch64" ]; then
            echo "$so is for $machine, not arm64-v8a" >&2
            exit 1
        fi
        for table in X86FuncMappings X86Continuations X86CodeBase X86CodeEnd X86EntryPoint; do
            if ! "$readelf" --dyn-syms "$so" | grep -q " $table\$"; then
                echo "$so exports no $table" >&2
                exit 1
            fi
        done
        echo "Game code: $(basename "$so") exports the recompiled image's tables"
    done
fi

echo "Built $lib"
