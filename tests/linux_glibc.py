"""Check the AppImage payload against the glibc provided by Mint 22.x (#38)."""

import os
from pathlib import Path
import re
import subprocess
import sys


MAX_GLIBC = (2, 39)


def required_glibc(path):
    info = subprocess.check_output(
        [os.environ.get("READELF", "readelf"), "--wide", "--version-info", str(path)],
        text=True, env={**os.environ, "LC_ALL": "C"},
    )
    # Only imports count. Ignore version definitions exported by a bundled library.
    needs = info.partition("Version needs section")[2]
    versions = re.findall(r"Name:\s+GLIBC_([0-9.]+)\b", needs)
    return max((tuple(map(int, v.split("."))) for v in versions), default=())


def main(appdir):
    hosts = {appdir / "usr/bin/game" / name for name in ("HulkRecompiled", "HulkRecompiledUSA")}
    failed = False
    checked = 0
    for path in sorted(appdir.rglob("*")):
        if not path.is_file():
            continue
        with path.open("rb") as stream:
            if stream.read(4) != b"\x7fELF":
                continue
        version = required_glibc(path)
        checked += 1
        if version:
            hosts.discard(path)
        if version > MAX_GLIBC:
            print(f"{path} requires GLIBC_{'.'.join(map(str, version))}, above the 2.39 limit", file=sys.stderr)
            failed = True
    for path in sorted(hosts):
        print(f"Missing host or unreadable glibc requirements: {path}", file=sys.stderr)
    print(f"Checked glibc requirements of {checked} ELF files in {appdir}")
    return int(failed or bool(hosts))


if __name__ == "__main__":
    sys.exit(main(Path(sys.argv[1])))
