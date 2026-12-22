#!/usr/bin/env python3
"""Print a breakdown of an APK's contents (zlib/deflate + stored sizes) for size tracking.

Usage: python3 scripts/apk_breakdown.py apk-out/*.apk
"""

import sys
import zipfile
from collections import defaultdict


def human(n: int) -> str:
    if n >= 1024 * 1024:
        return f"{n / (1024 * 1024):.2f} MB"
    if n >= 1024:
        return f"{n / 1024:.1f} KB"
    return f"{n} B"


def group_of(name: str) -> str:
    if name.startswith("classes") and name.endswith(".dex"):
        return "dex"
    if name.startswith("lib/"):
        return "lib"
    if name.startswith("res/"):
        return "res"
    if name.startswith("assets/"):
        return "assets"
    if name.startswith("META-INF/"):
        return "META-INF"
    if name.endswith(".arsc"):
        return "resources.arsc"
    return "other"


def main(path: str) -> int:
    with zipfile.ZipFile(path) as apk:
        infos = apk.infolist()

    groups = defaultdict(lambda: [0, 0, 0])
    for info in infos:
        g = groups[group_of(info.filename)]
        g[0] += 1
        g[1] += info.compress_size
        g[2] += info.file_size

    total_comp = sum(i.compress_size for i in infos)
    total_size = sum(i.file_size for i in infos)

    print(f"APK: {path}")
    print(f"Entries: {len(infos)}")
    print(f"{'group':14} {'count':>6} {'stored':>12} {'raw':>12}")
    for name, (count, comp, raw) in sorted(groups.items(), key=lambda kv: -kv[1][1]):
        print(f"{name:14} {count:6d} {human(comp):>12} {human(raw):>12}")
    print(f"{'TOTAL':14} {len(infos):6d} {human(total_comp):>12} {human(total_size):>12}")

    print("\nLargest entries by stored size:")
    for info in sorted(infos, key=lambda i: -i.compress_size)[:20]:
        print(
            f"  {human(info.compress_size):>10} stored / {human(info.file_size):>10} raw"
            f"  {info.filename}"
        )

    return 0


if __name__ == "__main__":
    if len(sys.argv) < 2:
        print(__doc__, file=sys.stderr)
        sys.exit(2)
    sys.exit(main(sys.argv[1]))
