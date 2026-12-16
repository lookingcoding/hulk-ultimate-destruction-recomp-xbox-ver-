#!/usr/bin/env bash
# Prepares the on-device ARM64 recompile toolchain inside android/app/src/main/:
#   1. Cross-compiles xbe_recomp for Android arm64-v8a -> jniLibs/arm64-v8a/libxbe_recomp.so
#   2. Fetches Termux aarch64 clang + lld + shared lib deps -> jniLibs/arm64-v8a/libclang.so, liblld.so, lib*.so
#   3. Normalizes any versioned DT_NEEDED/SONAME (libfoo.so.X -> libfoo.so) via patchelf and verifies
#      every non-system DT_NEEDED is present in jniLibs/arm64-v8a/.
#   4. Stages configs, XDK signatures, freestanding CPU headers, and tables header
#      into assets/recomp/ for on-device compilation and APK self-repacking.
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
ANDROID_DIR="$REPO_ROOT/android"
JNI_DIR="$ANDROID_DIR/app/src/main/jniLibs/arm64-v8a"
ASSETS_DIR="$ANDROID_DIR/app/src/main/assets/recomp"
WORK_DIR="${HULK_ANDROID_TOOLCHAIN_WORK:-$REPO_ROOT/.android-toolchain}"

NDK="${ANDROID_NDK_HOME:-${ANDROID_NDK_LATEST_HOME:-}}"
if [ -z "$NDK" ] || [ ! -f "$NDK/build/cmake/android.toolchain.cmake" ]; then
    echo "ANDROID_NDK_HOME must point to an Android NDK" >&2
    exit 1
fi
READELFS=("$NDK"/toolchains/llvm/prebuilt/*/bin/llvm-readelf)
READELF="${READELFS[0]}"
test -x "$READELF"

mkdir -p "$JNI_DIR" "$ASSETS_DIR" "$WORK_DIR"

echo "==> 1/4: Cross-compiling xbe_recomp for Android arm64-v8a"
cmake -S "$ANDROID_DIR/tools/xbe_recomp" -B "$WORK_DIR/xbe_recomp-build" -G Ninja \
    -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI=arm64-v8a \
    -DANDROID_PLATFORM=android-29 \
    -DANDROID_STL=c++_static \
    -DCMAKE_BUILD_TYPE=Release
cmake --build "$WORK_DIR/xbe_recomp-build" --parallel "$(nproc)" --target xbe_recomp
cp -f "$WORK_DIR/xbe_recomp-build/xbe_recomp" "$JNI_DIR/libxbe_recomp.so"
chmod 755 "$JNI_DIR/libxbe_recomp.so"

echo "==> 2/4: Fetching Termux aarch64 clang + lld + runtime libs"
TERMUX_MIRROR="https://packages-cf.termux.dev/apt/termux-main"
PKGS_IDX="$WORK_DIR/Packages"
curl -fsSL "$TERMUX_MIRROR/dists/stable/main/binary-aarch64/Packages" -o "$PKGS_IDX"

TERMUX_EXTRACT="$WORK_DIR/termux-root"
rm -rf "$TERMUX_EXTRACT"
mkdir -p "$TERMUX_EXTRACT"

# Packages needed by clang + lld + libLLVM on Android aarch64
PACKAGES=(clang lld libllvm libc++ zlib zstd libxml2 libffi ncurses libiconv liblzma)

python3 - "$PKGS_IDX" "$TERMUX_MIRROR" "$WORK_DIR/debs" "$TERMUX_EXTRACT" "${PACKAGES[@]}" <<'PY'
import os, re, subprocess, sys

idx_path, mirror, deb_dir, out_dir = sys.argv[1:5]
wanted = sys.argv[5:]
os.makedirs(deb_dir, exist_ok=True)

with open(idx_path, "r", encoding="utf-8", errors="replace") as f:
    blocks = f.read().split("\n\n")

pkg_file = {}
for b in blocks:
    m_pkg = re.search(r"^Package:\s*(\S+)", b, re.M)
    m_fn = re.search(r"^Filename:\s*(\S+)", b, re.M)
    if m_pkg and m_fn:
        pkg_file[m_pkg.group(1)] = m_fn.group(1)

for p in wanted:
    if p not in pkg_file:
        print(f"WARNING: package {p} not found in Termux index", file=sys.stderr)
        continue
    rel = pkg_file[p]
    deb = os.path.join(deb_dir, os.path.basename(rel))
    if not os.path.exists(deb):
        url = f"{mirror}/{rel}"
        print(f"Downloading {p}: {url}")
        subprocess.check_call(["curl", "-fsSL", "--retry", "3", "-o", deb, url])
    subprocess.check_call(["dpkg-deb", "-x", deb, out_dir])
PY

TERMUX_BIN="$TERMUX_EXTRACT/data/data/com.termux/files/usr/bin"
TERMUX_LIB="$TERMUX_EXTRACT/data/data/com.termux/files/usr/lib"

# Resolve real clang and lld binaries (follow symlinks)
CLANG_REAL="$(readlink -f "$TERMUX_BIN/clang")"
LLD_REAL="$(readlink -f "$TERMUX_BIN/lld")"
test -f "$CLANG_REAL"
test -f "$LLD_REAL"

STAGING="$WORK_DIR/lib-staging"
rm -rf "$STAGING"
mkdir -p "$STAGING"
cp -f "$CLANG_REAL" "$STAGING/libclang.so"
cp -f "$LLD_REAL" "$STAGING/liblld.so"

echo "==> 3/4: Resolving DT_NEEDED closure and normalizing SONAMEs for Android jniLibs"
python3 - "$READELF" "$TERMUX_LIB" "$STAGING" "$JNI_DIR" <<'PY'
import os, re, shutil, subprocess, sys

readelf, termux_lib, staging, jni_dir = sys.argv[1:5]

ANDROID_SYS = {
    "libc.so", "libm.so", "libdl.so", "liblog.so", "libandroid.so",
    "libGLESv3.so", "libEGL.so", "libOpenSLES.so", "libz.so",
}

def needed(path):
    out = subprocess.check_output([readelf, "-d", path], text=True, errors="replace")
    return re.findall(r"\(NEEDED\)\s+Shared library:\s+\[([^\]]+)\]", out)

def norm_name(name):
    # Android jniLibs only packages files matching lib*.so (no trailing .1 / .21)
    m = re.match(r"^(lib[^/]+\.so)\..+$", name)
    return m.group(1) if m else name

# BFS over DT_NEEDED starting from libclang.so and liblld.so
queue = [os.path.join(staging, "libclang.so"), os.path.join(staging, "liblld.so")]
seen = set()
renames = {}  # orig_needed -> normalized_name

while queue:
    cur = queue.pop(0)
    if cur in seen:
        continue
    seen.add(cur)
    for dep in needed(cur):
        if dep in ANDROID_SYS:
            continue
        norm = norm_name(dep)
        if norm != dep:
            renames[dep] = norm
        dst = os.path.join(staging, norm)
        if not os.path.exists(dst):
            src = os.path.join(termux_lib, dep)
            if not os.path.exists(src):
                src = os.path.join(termux_lib, norm)
            if not os.path.exists(src):
                raise RuntimeError(f"Missing Termux shared library: {dep} (needed by {os.path.basename(cur)})")
            shutil.copyfile(os.path.realpath(src), dst)
            os.chmod(dst, 0o755)
            queue.append(dst)

# Patch SONAMEs and NEEDED entries so Android linker finds every normalized lib*.so in nativeLibraryDir
all_files = [os.path.join(staging, f) for f in sorted(os.listdir(staging))]
for path in all_files:
    base = os.path.basename(path)
    cmd = ["patchelf"]
    changed = False
    if base not in ("libclang.so", "liblld.so"):
        cmd += ["--set-soname", base]
        changed = True
    for dep in needed(path):
        if dep in renames:
            cmd += ["--replace-needed", dep, renames[dep]]
            changed = True
    if changed:
        cmd.append(path)
        subprocess.check_call(cmd)

# Copy to jniLibs and verify closure
packaged = set(os.listdir(staging)) | ANDROID_SYS
for path in all_files:
    base = os.path.basename(path)
    for dep in needed(path):
        if dep not in packaged:
            raise RuntimeError(f"Unresolved DT_NEEDED {dep} in {base}")
    dst = os.path.join(jni_dir, base)
    shutil.copyfile(path, dst)
    os.chmod(dst, 0o755)
    print(f"  staged {base} ({os.path.getsize(dst) / (1024*1024):.2f} MiB)")
PY

echo "==> 4/4: Staging configs, XDK signatures, and freestanding headers into assets/recomp/"
rm -rf "$ASSETS_DIR"
mkdir -p "$ASSETS_DIR/config" "$ASSETS_DIR/xdk" "$ASSETS_DIR/include/cpu/freestanding"
cp -f "$REPO_ROOT/config/game.toml" "$ASSETS_DIR/config/game.toml"
cp -f "$REPO_ROOT/config/game_usa.toml" "$ASSETS_DIR/config/game_usa.toml"
cp -rf "$REPO_ROOT/sdk/xdk/." "$ASSETS_DIR/xdk/"
cp -f "$REPO_ROOT/sdk/runtime/cpu/"*.h "$ASSETS_DIR/include/cpu/"
cp -rf "$REPO_ROOT/sdk/runtime/cpu/freestanding/." "$ASSETS_DIR/include/cpu/freestanding/"

# LLD runs directly on the device, without the NDK clang driver's runtime inputs.
# Keep link-only API stubs out of jniLibs so Android loads its own system libraries.
prebuilt="${READELF%/bin/llvm-readelf}"
runtime=$("$prebuilt/bin/clang" --print-resource-dir)/lib/linux
mkdir -p "$ASSETS_DIR/link"
cp "$runtime/aarch64/libunwind.a" "$ASSETS_DIR/link/libunwind.a"
cp "$runtime/libclang_rt.builtins-aarch64-android.a" "$ASSETS_DIR/link/builtins.a"
for lib in m c dl; do
    cp "$prebuilt/sysroot/usr/lib/aarch64-linux-android/29/lib$lib.so" "$ASSETS_DIR/link/lib$lib.stub"
done

cat > "$ASSETS_DIR/hulk-android-tables.h" <<'EOF'
#pragma once
#include "x86_recomp_shared.h"

extern const uint32_t X86CodeBase;
extern const uint32_t X86CodeEnd;
extern const uint32_t X86EntryPoint;
extern const X86FuncMapping X86FuncMappings[];
extern const uint32_t X86Continuations[];
EOF

echo "On-device Android toolchain ready."
