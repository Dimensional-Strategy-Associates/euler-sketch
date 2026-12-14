# EulerSketch for Python, compiled

The compiled implementation of the [`eulersketch`](../python) Python package: the same two classes, written over the [Rust port](../rust) of the EulerSketch core. It has the same API as the pure Python package, gives the same bytes and the same quantiles, and is 20 to 50 times faster at adding values.

New to EulerSketch? The [usage guide](../docs/USAGE.md) says when to use it and how, with [recipes for common cases](../docs/patterns/README.md). This README covers this implementation only.

The package is named `eulersketch-native`. It is not on PyPI yet: its wheels, for Linux, macOS and Windows, are files of the [0.1.0 release](https://github.com/Dimensional-Strategy-Associates/euler-sketch/releases/tag/v0.1.0). The Linux wheels need glibc 2.35 or later, which Ubuntu 22.04 and Debian 12 have. It needs Python 3.9 or later.

## Using it

There is nothing to change in your code. Install this package next to `eulersketch` and keep writing `import eulersketch`: the two sketch classes are then the compiled ones.

```console
pip install --no-index --find-links <folder with the release's wheels> "eulersketch[native]"
```

```python
import eulersketch
from eulersketch import LadderEulerSketch

eulersketch.IMPLEMENTATION              # "native"; "pure" without this package

sketch = LadderEulerSketch()            # accuracy level 5, about 1%
sketch.add_many([12.5, 14.0, 13.2, 250.0])
median = sketch.quantile(0.5)
```

See the [`eulersketch` README](../python/README.md) for the whole API. Everything there holds for both implementations.

- The two packages always have the same version, and each release of one pins the other. If the versions installed differ, `eulersketch` warns and uses its pure classes.
- Where no compiled wheel fits the platform, install `eulersketch` alone. It runs anywhere Python does.
- To use the pure classes even when this package is installed, set the environment variable `EULERSKETCH_PURE_PYTHON=1` before Python starts.
- A sketch pickled with one implementation unpickles with the other, and bytes and text are the shared format, so a job can mix machines with and without this package.

## Speed

Measured on one x86-64 Linux machine with Python 3.13, at accuracy level 5. Treat the figures as a rough guide.

| Operation | Pure Python | Compiled |
| --- | --- | --- |
| `add(value)`, one call per value | 1.4 µs | 0.06 µs |
| `add_many(values)`, per float | 1.3 µs | 0.03 µs |
| `add_many(values)`, per `Decimal` | 2.9 µs | 0.7 µs |
| `quantile(q)`, 130 buckets | 113 µs | 0.6 µs |
| `to_bytes()`, 130 buckets | 350 µs | 7 µs |
| `from_bytes(data)`, 130 buckets | 210 µs | 11 µs |

## How it is built

- `src/lib.rs` is the whole package: the two classes, written with [PyO3](https://pyo3.rs). It turns Python values into Rust ones and back and leaves every number to the Rust port, so it holds none of the specification's arithmetic. Whole numbers and decimals of any size go to the port's own exact conversions, never through a cast.
- The error classes are the pure package's, so `except eulersketch.MalformedSketchError` does not depend on which implementation is in use.
- One wheel per platform serves every Python from 3.9 up, through Python's stable ABI.
- PyO3 is the only dependency, with the 12 small crates it needs itself, all pinned in `Cargo.lock`. [maturin](https://www.maturin.rs) builds the wheel and is not installed with it. Neither is needed to use a wheel.

## Building and testing

Building needs Rust 1.85 or later. From the repository root, into a virtual environment:

```console
pip install ./python ./python-native
```

Then run two sets of tests:

```console
cd python
EULERSKETCH_EXPECT_IMPLEMENTATION=native python -m unittest discover -s tests
cd ../python-native
python -m unittest discover -s tests
```

- The first is the pure package's own suite, run against the compiled classes: its API tests, every case of the shared suite in `../conformance/v1/` in both directions, and the damaged-input tests. The variable makes the run fail if the pure classes are in use instead.
- The second sends the same random calls to a pure sketch and a compiled one and requires the same result from both, bit for bit, or the same error with the same message. It also requires the same public names, signatures and docstrings. One message differs: a full zero count is reported as a full bucket.

To check the compiled classes against the Java reference on random inputs, write cases with them installed and let the reference's runner check them:

```console
python python/tests/random_cases.py /tmp/random-cases 1 300
mvn -pl java test -Dtest=ConformanceTest -Dconformance.extraDir=/tmp/random-cases
```

Continuous integration does all of this on Linux, macOS and Windows.

See [`docs/SPEC.md`](../docs/SPEC.md) for the format and the math. Licensed under Apache 2.0 (see `LICENSE` at the repository root).
