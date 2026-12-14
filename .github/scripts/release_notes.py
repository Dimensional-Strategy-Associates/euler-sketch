#!/usr/bin/env python3
"""Prints the changelog's entry for one version, as the text of its GitHub release.

    release_notes.py 0.1.0

The entry is the part of CHANGELOG.md under the heading "## 0.1.0" or "## 0.1.0 (date)". Fails
if there is none. Uses only Python's standard library.
"""

import os
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))


def main(argv):
    if len(argv) != 1:
        print(__doc__)
        return 2
    version = argv[0]
    with open(os.path.join(ROOT, "CHANGELOG.md"), encoding="utf-8") as f:
        lines = f.read().split("\n")
    entry, inside = [], False
    for line in lines:
        if line.startswith("## "):
            title = line[3:].strip()
            inside = title == version or title.startswith(version + " ")
            continue
        if inside:
            entry.append(line)
    text = "\n".join(entry).strip()
    if not text:
        print("CHANGELOG.md has no entry for %s" % version, file=sys.stderr)
        return 1
    print(text)
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
