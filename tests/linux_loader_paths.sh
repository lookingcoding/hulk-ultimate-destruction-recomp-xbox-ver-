#!/bin/sh
# Linux launcher path tests (tools/loader.cpp and the packaged AppRun). No window, GPU or disc is used: a fake game
# executable records the environment, working directory and arguments the loader hands it.
# Usage: linux_loader_paths.sh /path/to/"Hulk Recompiled" [/path/to/AppRun]
set -eu

loader_src=$1
apprun_src=${2:-}
[ -x "$loader_src" ] || { echo "loader is not executable: $loader_src" >&2; exit 1; }

root=$(mktemp -d "${TMPDIR:-/tmp}/hulk-loader-paths.XXXXXX")
cleanup() { rm -rf "$root"; }
trap cleanup EXIT
trap 'exit 1' HUP INT TERM

capture_dir="$root/capture"
mkdir -p "$capture_dir"

fail() {
    echo "linux_loader_paths: $*" >&2
    exit 1
}

make_fake_game() {
    cat > "$1" <<'EOF'
#!/bin/sh
{
    printf 'cwd=%s\n' "$(pwd -P)"
    printf 'appimage=%s\n' "${APPIMAGE-}"
    printf 'args='
    for arg in "$@"; do printf ' [%s]' "$arg"; done
    printf '\n'
} > "$CAPTURE_DIR/launch.txt"
exit "${FAKE_GAME_STATUS:-0}"
EOF
    chmod +x "$1"
}

appdir="$root/AppDir"
mkdir -p "$appdir/usr/bin/game"
cp "$loader_src" "$appdir/usr/bin/Hulk Recompiled"
chmod +x "$appdir/usr/bin/Hulk Recompiled"
make_fake_game "$appdir/usr/bin/game/HulkRecompiled"

outer="$root/outer dir"
mkdir -p "$outer"
touch "$outer/Hulk Recompiled.AppImage"
outer_canon=$(CDPATH= cd -- "$outer" && pwd -P)

# 1. First run beside an AppImage with no assets/: create assets/ and the instructions, report its absolute path,
#    and do not launch the game with no disc files.
rm -f "$capture_dir/launch.txt"
set +e
out=$(cd "$root" && env -u DISPLAY -u WAYLAND_DISPLAY APPIMAGE="$outer/Hulk Recompiled.AppImage" \
    CAPTURE_DIR="$capture_dir" "$appdir/usr/bin/Hulk Recompiled" 2>&1)
status=$?
set -e
[ "$status" -ne 0 ] || fail "loader started without any game files"
[ -d "$outer/assets" ] || fail "loader did not create assets/ beside the AppImage"
[ -f "$outer/assets/PUT YOUR GAME ISO HERE.txt" ] || fail "loader did not write the assets instructions"
printf '%s\n' "$out" | grep -Fq "$outer_canon/assets" || fail "missing-game message does not name $outer_canon/assets"
[ ! -e "$capture_dir/launch.txt" ] || fail "fake game ran without game files"

# 2. Manual assets/ with default.xbe, a relative APPIMAGE and spaces in paths/arguments: the loader must keep the
#    user's instructions, chdir to the AppImage folder, and export an absolute APPIMAGE to the game.
touch "$outer/assets/default.xbe"
printf 'keep me\n' > "$outer/assets/PUT YOUR GAME ISO HERE.txt"
rm -f "$capture_dir/launch.txt"
(cd "$root" && env -u DISPLAY -u WAYLAND_DISPLAY APPIMAGE="./outer dir/Hulk Recompiled.AppImage" \
    CAPTURE_DIR="$capture_dir" "$appdir/usr/bin/Hulk Recompiled" "arg one" "--flag")
expected=$(printf 'cwd=%s\nappimage=%s\nargs= [arg one] [--flag]\n' "$outer_canon" "$outer_canon/Hulk Recompiled.AppImage")
actual=$(cat "$capture_dir/launch.txt")
[ "$actual" = "$expected" ] || fail "unexpected launch environment: $actual"
grep -qx 'keep me' "$outer/assets/PUT YOUR GAME ISO HERE.txt" || fail "loader overwrote the existing assets note"

# 3. Uppercase .ISO is recognized too, and the game still gets the absolute APPIMAGE.
rm -f "$outer/assets/default.xbe" "$capture_dir/launch.txt"
touch "$outer/assets/Disc.ISO"
(cd "$root" && env -u DISPLAY -u WAYLAND_DISPLAY APPIMAGE="$outer/Hulk Recompiled.AppImage" \
    CAPTURE_DIR="$capture_dir" "$appdir/usr/bin/Hulk Recompiled")
grep -qx "appimage=$outer_canon/Hulk Recompiled.AppImage" "$capture_dir/launch.txt" ||
    fail "uppercase ISO launch did not preserve absolute APPIMAGE"

# A disc-shaped file can still fail validation in the game. Surface that failure to desktop users.
set +e
out=$(env -u DISPLAY -u WAYLAND_DISPLAY APPIMAGE="$outer/Hulk Recompiled.AppImage" FAKE_GAME_STATUS=7 \
    CAPTURE_DIR="$capture_dir" "$appdir/usr/bin/Hulk Recompiled" 2>&1)
status=$?
set -e
[ "$status" -eq 7 ] || fail "loader lost the game exit status"
printf '%s\n' "$out" | grep -Fq "$outer_canon/logs" || fail "missing log location on game failure"

if [ -n "$apprun_src" ]; then
    # 4. AppRun locates its AppDir when started directly without APPDIR/APPIMAGE (an extracted AppDir), and passes
    #    arguments through to the loader. With no APPIMAGE the loader uses the game folder as its data folder.
    cp "$apprun_src" "$appdir/AppRun"
    chmod +x "$appdir/AppRun"
    mkdir -p "$appdir/usr/bin/game/assets"
    touch "$appdir/usr/bin/game/assets/default.xbe"
    rm -f "$capture_dir/launch.txt"
    (cd "$root" && env -u APPDIR -u APPIMAGE -u DISPLAY -u WAYLAND_DISPLAY \
        CAPTURE_DIR="$capture_dir" "$appdir/AppRun" "hello world")
    game_canon=$(CDPATH= cd -- "$appdir/usr/bin/game" && pwd -P)
    expected=$(printf 'cwd=%s\nappimage=\nargs= [hello world]\n' "$game_canon")
    actual=$(cat "$capture_dir/launch.txt")
    [ "$actual" = "$expected" ] || fail "AppRun fallback gave unexpected launch environment: $actual"

    # 5. AppRun + loader with a relative APPIMAGE from the AppImage's own folder.
    rm -f "$capture_dir/launch.txt"
    (cd "$outer" && env -u APPDIR -u DISPLAY -u WAYLAND_DISPLAY APPIMAGE="./Hulk Recompiled.AppImage" \
        CAPTURE_DIR="$capture_dir" "$appdir/AppRun" "via apprun")
    expected=$(printf 'cwd=%s\nappimage=%s\nargs= [via apprun]\n' "$outer_canon" "$outer_canon/Hulk Recompiled.AppImage")
    actual=$(cat "$capture_dir/launch.txt")
    [ "$actual" = "$expected" ] || fail "AppRun + relative APPIMAGE gave unexpected environment: $actual"
fi

echo "linux_loader_paths: ok"
