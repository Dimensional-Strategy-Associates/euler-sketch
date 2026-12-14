#!/usr/bin/env python3
"""Checks that every version string in the repository is the one given.

    release_versions.py 0.1.0

All packages share one version. Uses only Python's standard library.
"""

import os
import re
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))

# File, and a pattern whose first group is a version. Every match in the file is checked.
PLACES = [
    ("pom.xml", r"<artifactId>eulersketch-parent</artifactId>\s*<version>([^<]+)</version>"),
    ("java/pom.xml", r"<artifactId>eulersketch-parent</artifactId>\s*<version>([^<]+)</version>"),
    ("spark/pom.xml", r"<artifactId>eulersketch-parent</artifactId>\s*<version>([^<]+)</version>"),
    ("trino/pom.xml", r"<artifactId>eulersketch-parent</artifactId>\s*<version>([^<]+)</version>"),
    ("benchmarks/compare/pom.xml", r"<artifactId>eulersketch-[a-z-]+</artifactId>\s*<version>([^<$]+)</version>"),
    ("rust/Cargo.toml", r'(?m)^version = "([^"]+)"'),
    ("postgres/Cargo.toml", r'(?m)^version = "([^"]+)"'),
    ("python-native/Cargo.toml", r'(?m)^version = "([^"]+)"'),
    ("python/src/eulersketch/__init__.py", r'(?m)^__version__ = "([^"]+)"'),
    ("python/pyproject.toml", r"eulersketch-native==([0-9A-Za-z.]+)"),
    ("python-native/pyproject.toml", r'(?m)^version = "([^"]+)"'),
    ("python-native/pyproject.toml", r"eulersketch==([0-9A-Za-z.]+)"),
    ("python-native/src/lib.rs", r'VERSION: &str = "([^"]+)"'),
]


def main(argv):
    if len(argv) != 1:
        print(__doc__)
        return 2
    wanted, problems = argv[0], 0
    for path, pattern in PLACES:
        with open(os.path.join(ROOT, path), encoding="utf-8") as f:
            found = re.findall(pattern, f.read())
        if not found:
            print("%s: no version found" % path)
            problems += 1
        for version in found:
            if version != wanted:
                print("%s: %s, expected %s" % (path, version, wanted))
                problems += 1
    print("%d problem(s)" % problems)
    return 1 if problems else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
