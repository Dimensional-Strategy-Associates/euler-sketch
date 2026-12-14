#!/usr/bin/env python3
"""Prints the changelog's entry for one version, as the text of its GitHub release.

    release_notes.py 0.1.0

The entry is the part of CHANGELOG.md under the heading "## 0.1.0" or "## 0.1.0 (date)". Fails
if there is none. A link to a file of the repository is rewritten to that file at the release's
tag, since a release's text is not shown inside the repository. Uses only Python's standard
library.
"""

import os
import re
import sys

REPOSITORY = "https://github.com/Dimensional-Strategy-Associates/euler-sketch"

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
    def absolute(match):
        target = match.group(2)
        if re.match(r"[a-z][a-z0-9+.-]*:|#", target):
            return match.group(0)
        kind = "tree" if os.path.isdir(os.path.join(ROOT, target.split("#")[0])) else "blob"
        return "%s%s/%s/v%s/%s)" % (match.group(1), REPOSITORY, kind, version, target)

    print(re.sub(r"(\]\()([^)\s]+)\)", absolute, text))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
