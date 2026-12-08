#!/usr/bin/env bash
# build-game-so.sh builds the recompiled Hulk image for arm64-v8a as the shared library the APK ships (the Linux and
# macOS counterpart of build-game-so.ps1; android/README.md has the why).
#
# Android 10 (API 29) and later refuse to exec, and to dlopen, a file the app wrote itself, so the game's code cannot
# be built on the device. This runs xbe_recomp over the player's assets exactly as the desktop build does, compiles the
# generated C++ for aarch64-linux-android29 with the NDK's clang, and links it into
# android/app/src/main/jniLibs/arm64-v8a/libHulkRecompiled.so (or ...USA.so), which runtime/app/game_code.cpp dlopens
# from the APK by name.
#
#   ./android/tools/build-game-so.sh                       # EU; regenerate from assets/ when generated/game is missing
#   ./android/tools/build-game-so.sh -r usa -j 12
#   ./android/tools/build-game-so.sh -g /path/to/generated/game      # reuse the desktop build's image
#
# Options:
#   -r, --region eu|usa     the release to build (default: eu)
#   -n, --ndk <folder>      the NDK (default: $ANDROID_NDK_HOME, $ANDROID_NDK_LATEST_HOME, $ANDROID_HOME/ndk/<newest>)
#   -j, --jobs <count>      files compiled at once (default: the number of processors)
#   -x, --xbe-recomp <file> the xbe_recomp to generate with (default: $XBE_RECOMP, build/compiler/xbe_recomp,
#                           /d/Projects/Build Cache/Hulk Recompiled/release/compiler/xbe_recomp.exe)
#   -g, --generated-dir <folder>  reuse an image that is already generated instead of running xbe_recomp
#   -o, --out-dir <folder>  where the library goes (default: android/app/src/main/jniLibs/arm64-v8a)
#   -w, --work-dir <folder> objects, logs and $TMPDIR (default: $HULK_ANDROID_WORK, else
#                           /d/Projects/Build Cache/Hulk Recompiled/android-arm64, else android/build/game-so)
#   -f, --force             regenerate the image and recompile every file
#   -h, --help              this text
#
# Environment: HULK_ANDROID_WORK, XBE_RECOMP, ANDROID_NDK_HOME (XBE_RECOMP and the NDK variables are read when the
# matching option is not given).
set -eu

android_dir=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
repo_dir=$(CDPATH= cd -- "$android_dir/.." && pwd)

region=eu
ndk=${ANDROID_NDK_HOME:-}
jobs=0
recomp=${XBE_RECOMP:-}
generated_opt=
out_dir=
work_dir=
force=0

usage() { sed -n '2,/^set -eu$/p' "$0" | sed '$d' | sed 's/^# \{0,1\}//'; }

while [ $# -gt 0 ]; do
    case $1 in
        -r|--region) [ $# -ge 2 ] || { echo "$1 needs a value" >&2; exit 1; }; region=$2; shift 2 ;;
        -n|--ndk) [ $# -ge 2 ] || { echo "$1 needs a value" >&2; exit 1; }; ndk=$2; shift 2 ;;
        -j|--jobs) [ $# -ge 2 ] || { echo "$1 needs a value" >&2; exit 1; }; jobs=$2; shift 2 ;;
        -x|--xbe-recomp) [ $# -ge 2 ] || { echo "$1 needs a value" >&2; exit 1; }; recomp=$2; shift 2 ;;
        -g|--generated-dir) [ $# -ge 2 ] || { echo "$1 needs a value" >&2; exit 1; }; generated_opt=$2; shift 2 ;;
        -o|--out-dir) [ $# -ge 2 ] || { echo "$1 needs a value" >&2; exit 1; }; out_dir=$2; shift 2 ;;
        -w|--work-dir) [ $# -ge 2 ] || { echo "$1 needs a value" >&2; exit 1; }; work_dir=$2; shift 2 ;;
        -f|--force) force=1; shift ;;
        -h|--help) usage; exit 0 ;;
        *) echo "unknown option: $1 (--help)" >&2; exit 1 ;;
    esac
done

case $region in
    eu) config=$repo_dir/config/game.toml; game=game; library=libHulkRecompiled.so ;;
    usa) config=$repo_dir/config/game_usa.toml; game=game_usa; library=libHulkRecompiledUSA.so ;;
    *) echo "unknown region: $region (eu or usa)" >&2; exit 1 ;;
esac
[ -f "$config" ] || { echo "No $(basename "$config") in $repo_dir" >&2; exit 1; }

[ "$jobs" -ge 1 ] 2>/dev/null || jobs=$(getconf _NPROCESSORS_ONLN 2>/dev/null || echo 4)

if [ -z "$work_dir" ]; then
    if [ -n "${HULK_ANDROID_WORK:-}" ]; then work_dir=$HULK_ANDROID_WORK
    elif [ -d "/d/Projects/Build Cache" ]; then work_dir="/d/Projects/Build Cache/Hulk Recompiled/android-arm64"
    else work_dir=$android_dir/build/game-so
    fi
fi
work_dir=$work_dir/$game
obj_dir=$work_dir/obj
log_dir=$work_dir/log
export TMPDIR=$work_dir/tmp
export TEMP=$TMPDIR TMP=$TMPDIR
mkdir -p "$obj_dir" "$log_dir" "$TMPDIR"

if [ -z "$out_dir" ]; then out_dir=$android_dir/app/src/main/jniLibs/arm64-v8a; fi
output=$out_dir/$library

# The NDK, and the four tools this needs out of it: the aarch64-linux-android29 driver and llvm-readelf.
if [ -z "$ndk" ] && [ -n "${ANDROID_NDK_LATEST_HOME:-}" ]; then ndk=$ANDROID_NDK_LATEST_HOME; fi
if [ -z "$ndk" ] && [ -n "${ANDROID_HOME:-}" ] && [ -d "$ANDROID_HOME/ndk" ]; then
    ndk=$ANDROID_HOME/ndk/$(ls -1 "$ANDROID_HOME/ndk" | sort -V | tail -1)
fi
if [ -z "$ndk" ] && [ -d "/d/N/android-ndk-r27c" ]; then ndk=/d/N/android-ndk-r27c; fi
if [ -z "$ndk" ] || [ ! -d "$ndk/toolchains/llvm/prebuilt" ]; then
    echo "No Android NDK: set ANDROID_NDK_HOME (or pass --ndk) to an NDK r26 or later" >&2
    exit 1
fi
cxx=
readelf=
for host in "$ndk"/toolchains/llvm/prebuilt/*; do
    if [ -x "$host/bin/aarch64-linux-android29-clang++" ] && [ -x "$host/bin/llvm-readelf" ]; then
        cxx=$host/bin/aarch64-linux-android29-clang++
        readelf=$host/bin/llvm-readelf
        break
    fi
done
if [ -z "$cxx" ]; then
    echo "$ndk/toolchains/llvm/prebuilt holds no host with aarch64-linux-android29-clang++ and llvm-readelf" >&2
    exit 1
fi

# How the config partitions the image (config/game.toml: partitions = 128): that many x86_recomp.<n>.cpp files
partitions=$(sed -n 's/^[[:space:]]*partitions[[:space:]]*=[[:space:]]*\([0-9][0-9]*\).*/\1/p' "$config" | head -1)
if [ -z "$partitions" ] || [ "$partitions" -lt 1 ]; then
    echo "$config sets no partitions = <count>" >&2
    exit 1
fi

image_ok() {
    [ -f "$1/x86_func_mapping.cpp" ] || return 1
    [ -f "$1/x86_recomp_shared.h" ] || return 1
    i=0
    while [ "$i" -lt "$partitions" ]; do
        [ -f "$1/x86_recomp.$i.cpp" ] || return 1
        i=$((i + 1))
    done
    return 0
}

# The image: the folder that was passed, else the repository's generated/<game> (the desktop build's output), which
# xbe_recomp writes again from the player's assets when it is missing or --force is given.
if [ -n "$generated_opt" ]; then
    generated=$(CDPATH= cd -- "$generated_opt" && pwd) || { echo "no such folder: $generated_opt" >&2; exit 1; }
    image_ok "$generated" || {
        echo "$generated is not a generated image for $config: x86_func_mapping.cpp, x86_recomp_shared.h or one of" >&2
        echo "its $partitions x86_recomp.<n>.cpp files is missing" >&2
        exit 1
    }
else
    generated=$repo_dir/generated/$game
    if [ "$force" = 1 ] || ! image_ok "$generated"; then
        found=
        if [ -n "$recomp" ]; then
            [ -x "$recomp" ] || [ -f "$recomp" ] || { echo "no xbe_recomp at $recomp" >&2; exit 1; }
            found=$recomp
        else
            for candidate in "$repo_dir/build/compiler/xbe_recomp" "$repo_dir/build/compiler/xbe_recomp.exe" \
                             "/d/Projects/Build Cache/Hulk Recompiled/release/compiler/xbe_recomp.exe"; do
                if [ -f "$candidate" ]; then found=$candidate; break; fi
            done
        fi
        if [ -z "$found" ]; then
            echo "No image in $generated and no xbe_recomp to generate one. Run the desktop build once" >&2
            echo "(tools/Build.ps1 -Stage Generate), or pass --xbe-recomp, or --generated-dir with an existing image." >&2
            exit 1
        fi
        echo "==> Recompiling $(basename "$config") into $generated"
        # xbe_recomp <config> [xbe] [out] --xdk <folder>; the image goes where the config's out = says (generated/)
        if ! (cd "$repo_dir" && "$found" "$config" --xdk "$repo_dir/sdk/xdk"); then
            echo "$found failed" >&2
            exit 1
        fi
        image_ok "$generated" || { echo "$found produced no image in $generated" >&2; exit 1; }
    fi
fi

# The tables the loader dlsyms out of the library. Declaring them extern here, before the generated file defines them,
# is what gives them external linkage: without it they are internal to x86_func_mapping.cpp's translation unit and
# clang drops them entirely, since nothing there uses them.
tables_header=$work_dir/hulk-android-tables.h
read -r -d '' tables_text <<'EOF' || true
// Written by android/tools/build-game-so.ps1 and build-game-so.sh: force-included into x86_func_mapping.cpp.
//
// cpu/dispatch.cpp dlsyms the image tables out of the library by name, so they have to be global symbols with
// default visibility. The generated file declares them as namespace-scope consts, which C++ gives internal linkage;
// a preceding extern declaration in the same translation unit gives the definition external linkage instead.
#pragma once
#include "x86_recomp_shared.h"

extern const uint32_t X86CodeBase;
extern const uint32_t X86CodeEnd;
extern const uint32_t X86EntryPoint;
extern const X86FuncMapping X86FuncMappings[];
extern const uint32_t X86Continuations[];
EOF
# rewritten only when it differs, so it does not make every object look stale on each run
if [ ! -f "$tables_header" ] || [ "$(cat "$tables_header")" != "$tables_text" ]; then
    printf '%s\n' "$tables_text" > "$tables_header"
fi

# The flags match the desktop game-code DLL (sdk/cmake/XbeRecomp.cmake) with what an ELF shared object needs instead:
# signed char, no strict aliasing and no C or C++ library (the SDK's freestanding headers stand in), plus PIC,
# default visibility and 16 KB-page reachable segments.
flags=(
    -O2 -std=c++20
    -fsigned-char
    -fno-strict-aliasing
    -fPIC -fvisibility=default
    -nostdinc -nostdinc++ -w
    -I "$repo_dir/sdk/runtime"
    -isystem "$repo_dir/sdk/runtime/cpu/freestanding"
    -I "$generated"
)

mapping=$generated/x86_func_mapping.cpp
if [ ! -f "$mapping" ]; then
    # an image generator that writes the tables to their own file instead of x86_func_mapping.cpp
    mapping=$generated/code_tables.cpp
    [ -f "$mapping" ] || { echo "$generated has neither x86_func_mapping.cpp nor code_tables.cpp" >&2; exit 1; }
fi

sources=("$mapping")
i=0
while [ "$i" -lt "$partitions" ]; do
    sources+=("$generated/x86_recomp.$i.cpp")
    i=$((i + 1))
done

# An object is reused when it is newer than its source and the headers the generated code includes, so a full
# recompile only happens after xbe_recomp ran again, --force, or a change to the SDK's cpu headers.
newest=$mapping
for dependency in "$generated/x86_recomp_shared.h" "$repo_dir/sdk/runtime/cpu/x86_ops.h" \
                  "$repo_dir/sdk/runtime/cpu/x86_context.h" "$tables_header"; do
    if [ -f "$dependency" ] && [ "$dependency" -nt "$newest" ]; then newest=$dependency; fi
done
rm -f "$log_dir"/*.failed

compile() {
    src=$1
    name=$(basename "$src" .cpp)
    obj=$obj_dir/$name.o
    extra=()
    [ "$src" = "$mapping" ] && extra=(-include "$tables_header")
    if [ "$force" = 0 ] && [ -f "$obj" ] && [ "$obj" -nt "$src" ] && [ "$obj" -nt "$newest" ]; then
        return 0
    fi
    status=0
    "$cxx" "${flags[@]}" "${extra[@]}" -c "$src" -o "$obj.tmp" \
        >"$log_dir/$name.out.log" 2>"$log_dir/$name.log" || status=$?
    if [ "$status" -ne 0 ]; then
        echo "    FAILED $src (exit $status; log: $log_dir/$name.log)" >&2
        : > "$log_dir/$name.failed"
        return 1
    fi
    mv -f "$obj.tmp" "$obj"
    echo "    $name.o"
}

echo "==> Compiling $partitions partition(s) plus the tables for aarch64, $jobs at a time ($game)"
started=$(date +%s)
run=0
for src in "${sources[@]}"; do
    compile "$src" &
    run=$((run + 1))
    if [ "$run" -ge "$jobs" ]; then wait || true; run=0; fi
done
wait || true

failed=0
for marker in "$log_dir"/*.failed; do
    [ -f "$marker" ] || continue
    failed=1
done
if [ "$failed" = 1 ]; then
    # Every slot may be holding a megabyte of generated code at once, and a machine's memory is finite: a file that ran
    # the compiler out of memory compiles on its own. So the failures are retried one at a time, and only what still
    # fails is reported.
    echo "==> Retrying the failed file(s) one at a time"
    for marker in "$log_dir"/*.failed; do
        [ -f "$marker" ] || continue
        name=$(basename "$marker" .failed)
        src=$generated/$name.cpp
        [ -f "$src" ] || src=$mapping
        rm -f "$marker"
        if compile "$src"; then
            echo "    $name compiled on its own"
        elif [ -f "$marker" ]; then
            echo "    STILL FAILING $name" >&2
        fi
    done
fi

failed=0
for marker in "$log_dir"/*.failed; do
    [ -f "$marker" ] || continue
    failed=1
    echo "--- $marker"
    tail -25 "${marker%.failed}.log" | sed 's/^/    /'
done
if [ "$failed" = 1 ]; then
    echo "The flags no longer fit the generated code (see the logs above)." >&2
    exit 1
fi
if [ ! -f "$obj_dir/$(basename "${mapping%.cpp}").o" ]; then
    echo "No object for $mapping" >&2
    exit 1
fi

# Link. -shared has no entry point; --allow-shlib-undefined leaves the runtime's own symbols to be found when the
# library is loaded beside libmain.so, which is how the Windows DLL imports them too.
mkdir -p "$out_dir"
echo "==> Linking $library"
objects=()
for src in "${sources[@]}"; do objects+=("$obj_dir/$(basename "${src%.cpp}").o"); done
if ! "$cxx" -shared -nostdlib++ "-Wl,-soname,$library" \
        -Wl,-z,max-page-size=16384 -Wl,--allow-shlib-undefined \
        "${objects[@]}" -o "$output.tmp" >"$log_dir/link.out.log" 2>"$log_dir/link.log"; then
    tail -40 "$log_dir/link.log" | sed 's/^/    /'
    rm -f "$output.tmp"
    echo "Linking $library failed (see $log_dir/link.log)" >&2
    exit 1
fi
mv -f "$output.tmp" "$output"

# What the APK's loader and cpu/dispatch.cpp require: an arm64 ELF shared object exporting the image's five tables.
# build-native.sh checks the same things on a library that is already in jniLibs.
echo "==> Checking $output"
elf_class=$("$readelf" -h "$output" | sed -n 's/^ *Class: *//p')
machine=$("$readelf" -h "$output" | sed -n 's/^ *Machine: *//p')
if [ "$elf_class" != "ELF64" ] || [ "$machine" != "AArch64" ]; then
    echo "$library is $elf_class $machine, not an arm64-v8a library (ELF64 AArch64)" >&2
    exit 1
fi
dynamic=$("$readelf" --dyn-syms --wide "$output")
for table in X86FuncMappings X86Continuations X86CodeBase X86CodeEnd X86EntryPoint; do
    line=$(printf '%s\n' "$dynamic" | grep -E "[[:space:]]$table$" | head -1)
    [ -n "$line" ] || { echo "$library exports no $table: dlsym would not find the image's tables" >&2; exit 1; }
    if printf '%s\n' "$line" | grep -qE '[[:space:]]UND[[:space:]]'; then
        echo "$library has $table as an undefined symbol" >&2
        exit 1
    fi
    if ! printf '%s\n' "$line" | grep -qE '[[:space:]]GLOBAL[[:space:]]'; then
        echo "$library has $table with the wrong binding: $(printf '%s\n' "$line" | tr -s ' ')" >&2
        exit 1
    fi
done
# a 16 KB-page device maps whole 16 KB segments: lld sets the LOAD alignment from max-page-size
alignments=$("$readelf" -l --wide "$output" | sed -n 's/^ *LOAD.* \(0x[0-9a-fA-F]*\)$/\1/p' | sort -u | tr '\n' ' ')
for align in $alignments; do
    if [ $((align)) -lt 16384 ]; then
        echo "    warning: a LOAD segment is smaller than 16 KB aligned ($alignments): 16 KB-page devices will refuse"
        break
    fi
done
needed=$("$readelf" -d --wide "$output" | sed -n 's/.*NEEDED.*\[\(.*\)\]/\1/p' | sort -u | tr '\n' ' ')
[ -n "$needed" ] || needed=nothing
if command -v sha256sum >/dev/null 2>&1; then hash=$(sha256sum "$output" | cut -d' ' -f1)
else hash=$(shasum -a 256 "$output" | cut -d' ' -f1); fi
size=$(($(wc -c < "$output") / 1048576))
minutes=$((($(date +%s) - started) / 60))

echo ""
echo "Game code: $output"
echo "    $elf_class AArch64, ${size} MB, SHA-256 $hash"
echo "    exports X86FuncMappings X86Continuations X86CodeBase X86CodeEnd X86EntryPoint"
echo "    needs $needed; LOAD alignment $alignments"
echo "    compiled in $minutes min; objects and logs in $work_dir"
