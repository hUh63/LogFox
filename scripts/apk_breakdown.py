#!/usr/bin/env python3
"""Print a breakdown of an APK's contents (zlib/deflate + stored sizes) and gate on it.

Usage:
    python3 scripts/apk_breakdown.py apk-out/*.apk
    python3 scripts/apk_breakdown.py APK --gate [--max-apk-mb N] [--max-dex-mb N]
                                              [--max-lib-mb N] [--require PATH ...]

Without ``--gate`` the script only reports (exit code 0). With ``--gate`` it also enforces
the release size budget and the shape of the package, and exits 1 when anything is off:

* the package must contain AndroidManifest.xml, resources.arsc and at least one classes*.dex;
* no two entries may share a name (a duplicate entry makes ``adb install`` fail on some
  devices and silently keeps only one of the two on others);
* the APK file itself must stay within --max-apk-mb (default 12.0 MiB; 2.1.10-hUh63-1.150 is
  ~9.15 MiB), the dex group within --max-dex-mb (default 7.0 MiB) and the lib group within
  --max-lib-mb (default 4.0 MiB);
* every path given with --require must be present (e.g. the Rust library built by the
  workflow: lib/arm64-v8a/liblogfox_native.so);
* no single entry may unpack to more than 24 MiB (a red flag for an accidentally bundled
  resource or an unstripped debug library).

The thresholds are budgets to catch regressions, not goals: a legitimate change that needs
more room edits them together with that change.
"""

import argparse
import os
import sys
import zipfile
from collections import defaultdict

REQUIRED_ENTRIES = ("AndroidManifest.xml", "resources.arsc")
MAX_SINGLE_ENTRY_BYTES = 24 * 1024 * 1024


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


def gate(
    path: str,
    infos,
    groups,
    max_apk_mb: float,
    max_dex_mb: float,
    max_lib_mb: float,
    required,
) -> list:
    """Returns a list of human readable violations (empty = the gate passed)."""
    problems = []

    names = [i.filename for i in infos]

    for needed in REQUIRED_ENTRIES:
        if needed not in names:
            problems.append(f"required entry missing: {needed}")

    if not any(n.startswith("classes") and n.endswith(".dex") for n in names):
        problems.append("no classes*.dex in the package")

    seen = set()
    duplicates = sorted({n for n in names if n in seen or seen.add(n)})
    for duplicate in duplicates:
        problems.append(f"duplicate entry: {duplicate}")

    for wanted in required:
        if wanted not in names:
            problems.append(f"required entry missing: {wanted}")

    try:
        apk_bytes = os.path.getsize(path)
    except OSError:
        apk_bytes = sum(i.compress_size for i in infos)

    if apk_bytes > max_apk_mb * 1024 * 1024:
        problems.append(
            f"APK is {human(apk_bytes)} > budget {max_apk_mb:.1f} MB (--max-apk-mb)"
        )

    dex_bytes = groups["dex"][1]
    if dex_bytes > max_dex_mb * 1024 * 1024:
        problems.append(
            f"dex group is {human(dex_bytes)} > budget {max_dex_mb:.1f} MB (--max-dex-mb)"
        )

    lib_bytes = groups["lib"][1]
    if lib_bytes > max_lib_mb * 1024 * 1024:
        problems.append(
            f"lib group is {human(lib_bytes)} > budget {max_lib_mb:.1f} MB (--max-lib-mb)"
        )

    for info in infos:
        if info.file_size > MAX_SINGLE_ENTRY_BYTES:
            problems.append(
                f"entry unpacks to {human(info.file_size)} (limit {human(MAX_SINGLE_ENTRY_BYTES)}):"
                f" {info.filename}"
            )

    return problems


def main(argv) -> int:
    parser = argparse.ArgumentParser(add_help=True)
    parser.add_argument("apk")
    parser.add_argument("--gate", action="store_true")
    parser.add_argument("--max-apk-mb", type=float, default=12.0)
    parser.add_argument("--max-dex-mb", type=float, default=7.0)
    parser.add_argument("--max-lib-mb", type=float, default=4.0)
    parser.add_argument("--require", action="append", default=[])
    args = parser.parse_args(argv)

    path = args.apk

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

    if not args.gate:
        return 0

    problems = gate(
        path,
        infos,
        groups,
        max_apk_mb=args.max_apk_mb,
        max_dex_mb=args.max_dex_mb,
        max_lib_mb=args.max_lib_mb,
        required=args.require,
    )

    if problems:
        print("\nAPK GATE FAILED:")
        for problem in problems:
            print("  - " + problem)
        return 1

    print("\nAPK GATE OK")
    return 0


if __name__ == "__main__":
    if len(sys.argv) < 2:
        print(__doc__, file=sys.stderr)
        sys.exit(2)
    sys.exit(main(sys.argv[1:]))
