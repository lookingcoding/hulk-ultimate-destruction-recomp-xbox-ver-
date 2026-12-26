#!/usr/bin/env bash
# Verify Android guest symbol resolution in both packaged regions, without an XBE.
set -euo pipefail
work=$1
bin=$2
inc="$work/assets/recomp/include"
cat > "$work/hooks.cpp" <<'EOF'
X86_EXTERN_FUNC(MOUNT);
X86_FUNC(__imp__mount) {}
X86_WEAK_FUNC(MOUNT, __imp__mount)
X86_FUNC(__imp__sub_00FFFFFF) {}
X86_WEAK_FUNC(sub_00FFFFFF, __imp__sub_00FFFFFF)
X86_FUNC(direct) { MOUNT(ctx, base); }
auto mapping = &MOUNT;
EOF
for host in main main_usa; do
    mount=sub_00209BE2
    if [[ $host == main_usa ]]; then mount=sub_00209132; fi
    lib="$work/lib/arm64-v8a/lib$host.so"
    header="$work/assets/recomp/$host-hooks.h"
    "$bin/llvm-nm" -D --defined-only --format=posix "$lib" |
        awk '$1 ~ /^sub_[0-9A-F]+$/ && $2 == "T" {print $1}' | sort > "$work/exports"
    sed -n 's/^#define HULK_HOST_\(sub_[0-9A-F]*\) ,$/\1/p' "$header" | sort > "$work/markers"
    diff -u "$work/exports" "$work/markers"
    sed "s/MOUNT/$mount/g; s/__imp__mount/__imp__$mount/g" "$work/hooks.cpp" > "$work/$host.cpp"
    "$bin/clang++" --target=aarch64-linux-android29 -std=c++20 -fPIC -O1 -nostdinc -nostdinc++ \
        -I "$inc" -isystem "$inc/cpu/freestanding" -include "$header" -c "$work/$host.cpp" -o "$work/$host.o"
    "$bin/ld.lld" -shared -z defs "$work/$host.o" "$lib" -o "$work/hooks-$host.so"
    "$bin/llvm-nm" -D --format=posix "$work/hooks-$host.so" > "$work/symbols"
    grep "^$mount U " "$work/symbols"
    grep "^__imp__$mount T " "$work/symbols"
    grep '^sub_00FFFFFF W ' "$work/symbols"
    "$bin/llvm-readelf" --relocations --wide "$work/hooks-$host.so" > "$work/relocations"
    grep "R_AARCH64_JUMP_SLOT .* $mount " "$work/relocations"
    grep "R_AARCH64_ABS64 .* $mount " "$work/relocations"
done
