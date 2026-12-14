"""The compiled package and the pure package always have the same version, and each pins the
other. This checks every place the version is written, in a checkout. Standard library only."""

import os
import re
import unittest

_ROOT = os.path.normpath(os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", ".."))


def read(*parts: str) -> str:
    with open(os.path.join(_ROOT, *parts), encoding="utf-8") as file:
        return file.read()


def find(pattern: str, text: str) -> str:
    found = re.findall(pattern, text, flags=re.MULTILINE)
    if len(found) != 1:
        raise AssertionError(f"expected one match of {pattern!r}, found {found}")
    return found[0]


@unittest.skipUnless(
    os.path.exists(os.path.join(_ROOT, "python", "pyproject.toml")), "not in a checkout"
)
class VersionsTest(unittest.TestCase):
    def test_every_version_is_the_pure_package_s(self):
        version = find(r'^__version__ = "([^"]+)"$', read("python", "src", "eulersketch", "__init__.py"))
        native = read("python-native", "pyproject.toml")
        self.assertEqual(find(r'^version = "([^"]+)"$', native), version)
        self.assertEqual(find(r'^dependencies = \["eulersketch==([^"]+)"\]$', native), version)
        self.assertEqual(
            find(r'^const VERSION: &str = "([^"]+)";$', read("python-native", "src", "lib.rs")),
            version,
        )
        self.assertEqual(
            find(r'^native = \["eulersketch-native==([^"]+)"\]$', read("python", "pyproject.toml")),
            version,
        )
        # The crates carry the release the Python version is, or leads up to: 0.1.0 for 0.1.0.dev0.
        release = re.match(r"\d+\.\d+\.\d+", version).group()
        for crate in ("rust", "python-native"):
            self.assertEqual(find(r'^version = "([^"]+)"$', read(crate, "Cargo.toml").split("[dependencies]")[0]), release)

    def test_python_floor(self):
        floor = find(r'^requires-python = ">=3\.(\d+)"$', read("python", "pyproject.toml"))
        self.assertEqual(find(r'^requires-python = ">=3\.(\d+)"$', read("python-native", "pyproject.toml")), floor)
        self.assertEqual(find(r'"abi3-py3(\d+)"', read("python-native", "Cargo.toml")), floor)


if __name__ == "__main__":
    unittest.main()
