# EulerSketch for Python

The pure Python port of the EulerSketch core: a relative-error quantile sketch with exact merges and the same byte format as every other implementation.

New to EulerSketch? The [usage guide](../docs/USAGE.md) says when to use it and how, with [recipes for common cases](../docs/patterns/README.md). This README covers this implementation only.

The package is named `eulersketch`. It is not on PyPI yet: install the wheel from the [0.1.0 release](https://github.com/Dimensional-Strategy-Associates/euler-sketch/releases/tag/v0.1.0), as [Getting the files](../docs/usage/quick-start.md#getting-the-files) shows. It uses only the standard library and needs Python 3.9 or later.

```python
from decimal import Decimal
from eulersketch import LadderEulerSketch

sketch = LadderEulerSketch()            # accuracy level 5, about 1%
sketch.add(12.5)
sketch.add_many([14.0, 13.2, 250.0])
sketch.add(42)                          # whole numbers, exactly
sketch.add(Decimal("19.99"))            # decimals, exactly
sketch.add(0.5, count=1000)             # one value many times

median = sketch.quantile(0.5)           # None for an empty sketch
p50, p99 = sketch.quantiles([0.5, 0.99])
sketch.count                            # 1006

data = sketch.to_bytes()                # the shared byte format
text = sketch.to_text()                 # the same sketch as one line of Base64
other = LadderEulerSketch.from_bytes(data)
sketch.merge(other)                     # in place
```

## Accuracy levels

A sketch is built at an accuracy level from 1 to 16. Each level is twice as accurate as the one before, and any two levels merge. Level 5, about 1%, is the default.

| Accuracy level | Relative error | Accuracy level | Relative error |
| --- | --- | --- | --- |
| 1 | about 16% | 9 | about 0.0625% |
| 2 | about 8% | 10 | about 0.031% |
| 3 | about 4% | 11 | about 0.016% |
| 4 | about 2% | 12 | about 0.0078% |
| 5 (default) | about 1% | 13 | about 0.0039% |
| 6 | about 0.5% | 14 | about 0.002% |
| 7 | about 0.25% | 15 | about 0.001% |
| 8 | about 0.125% | 16 | about 0.0005% |

An accuracy level is not the scaling factor m that a sketch's bytes store. Level L means m = 2^(L − 1), so level 16 is the finest level, about 0.0005%, while the scaling factor 16 is level 5. To keep the two apart, both must be given by name: `LadderEulerSketch(accuracy_level=5)` and `EulerSketch(scaling_factor=16)`. Passing either one without its name raises `TypeError`.

## What is in the package

| Name | Role |
| --- | --- |
| `LadderEulerSketch` | The class most users want. Created from an accuracy level, 1 to 16, so any two of its sketches merge. |
| `EulerSketch` | The general sketch: any whole scaling factor m from 1 to 32,768. `LadderEulerSketch` is a subclass of it. |
| `MalformedSketchError` | Bytes or text that are not a well-formed sketch. Its `reason` is a short code such as `"truncated"`. |
| `IncompatibleSketchesError` | A merge of two scaling factors where neither divides the other. |
| `NotOnLadderError` | A sketch off the ladder where a ladder sketch is required. |

All three errors are kinds of `ValueError`.

The methods that return several numbers return named tuples, which the package also exports: `RankBounds`, `CountBounds`, `QuantileWithBounds`, `ValueWithBounds`, `MannWhitneyResult` and `ThresholdTestResult`. A `p_value` is `None` where the test has none. A sum too large for a float raises `OverflowError`.

| Member | What it does |
| --- | --- |
| `add(value, count=1)` | Adds a value. A count of 0 adds nothing. |
| `add_many(values)` | Adds every value of an iterable. |
| `quantile(q)` | The value at quantile q from 0 to 1, or `None` for an empty sketch. |
| `quantiles(qs)` | A list of values, in the order given. |
| `merge(other)` | Merges another sketch into this one. The result keeps the coarser accuracy. |
| `subtract(other)` | Removes another sketch's counts from this one, the inverse of `merge`. `ValueError` if a count would go below zero. |
| `rank_bounds(value)` | The certain range, `lower` and `upper`, that holds the fraction of values at or below `value`. `None` for an empty sketch. |
| `count_between_bounds(low, high)` | The certain range that holds the number of values above `low` and at or below `high`. `-math.inf` and `math.inf` mean no limit. |
| `quantile_with_bounds(q)` | The quantile with the bounds on its value and on its rank. `None` for an empty sketch. |
| `sum()`, `mean()` | The estimated sum and mean, within the sketch's accuracy and not exact. `None` for an empty sketch. |
| `sum_with_bounds()`, `mean_with_bounds()` | The estimate as `value`, with a `lower` and an `upper` that always contain the true sum or mean. |
| `mann_whitney(other)` | The Mann-Whitney test of this sketch against another: `probability`, its two bounds and a two-sided `p_value`. `None` if either is empty. |
| `threshold_test(other, threshold)` | Whether the share of values above a threshold differs between the two: `share_a`, `share_b` and `p_value`. `None` if either is empty. |
| `copy()` | An independent copy. |
| `to_bytes()`, `from_bytes(data)` | The shared byte format. |
| `to_text()`, `from_text(text)` | The same bytes as Base64 on one line. |
| `count`, `is_empty` | How many values the sketch holds. |
| `accuracy_level` | The level, 1 to 16. `None` for a general sketch whose m is not a power of two. |
| `relative_accuracy` | The relative error as a number, such as 0.0099997 at level 5. |
| `scaling_factor` | The stored m. |
| `for_accuracy(relative_accuracy)` | A new sketch that is at least as accurate as asked. |

Sketches compare equal when their bytes are equal. They can be copied with the `copy` module and pickled, so they cross process boundaries in PySpark and `multiprocessing`. They are not hashable, `len()` is not defined, and they are not safe to change from several threads at once.

## Values a sketch accepts

`add` and `add_many` take four kinds of value and raise `TypeError` for everything else, so no value is ever rounded by a rule the specification does not define.

| Value | Treatment |
| --- | --- |
| `float`, and subclasses such as `numpy.float64` | Used as it is. NaN and infinities are skipped. |
| `int`, of any size | The exact value rounded once to the nearest double, ties to even. Too large for a double: skipped. |
| An object with `__index__`, such as `numpy.int64` | Treated as the whole number it stands for. |
| `decimal.Decimal` | The exact value rounded once to the nearest double, ties to even. NaN, infinities and values too large for a double are skipped. |
| `bool`, `None`, `str`, `fractions.Fraction`, `numpy.float32`, anything else | `TypeError`. Convert first, for example `Decimal(text)` or `float(x)`. |

The conversions are done in the package with Python's own whole numbers, not with `float()`, so the result does not depend on the interpreter.

## Bit-for-bit agreement

Every implementation must produce identical bytes and identical quantiles. Two rules in this package keep that true:

- All sketch arithmetic uses the package's own line-for-line port of fdlibm 5.3's `log` and `exp`, in `_fdlibm.py`. `math.log`, `math.exp` and powers of floats call the platform's math library, which can differ in the last bit, and are never used.
- The arithmetic follows the "Exact steps (normative)" of the specification in the order written. Python's float operations are IEEE 754 doubles and are never fused, so the results match on every platform.

## Speed, and the compiled package

This port is written to be read and to run anywhere, not to be fast. Adding a value takes roughly 1 microsecond, since each one runs a logarithm in interpreted Python.

For work that needs speed there is a second package, `eulersketch-native` in [`../python-native/`](../python-native), which holds the same two classes compiled from the Rust port. It is 20 to 50 times faster at adding values and gives the same bytes and the same quantiles. Nothing changes in your code: once it is installed, `import eulersketch` gives the compiled classes.

```console
pip install --no-index --find-links <folder with the release's wheels> "eulersketch[native]"
```

- `eulersketch.IMPLEMENTATION` is `"native"` when the compiled classes are in use and `"pure"` otherwise.
- The two packages always have the same version. If the versions installed differ, `eulersketch` warns and uses its pure classes.
- Setting the environment variable `EULERSKETCH_PURE_PYTHON=1` before Python starts keeps the pure classes even when the compiled package is installed.
- A sketch pickled with one implementation unpickles with the other.

## Testing

From this folder:

```console
python -m unittest discover -s tests
```

This runs the API tests, every case of the shared suite in `../conformance/v1/` in both directions, and tests that feed damaged sketches to the decoder. The tests use only the standard library, and they find the package in `src/` when it is not installed. The run prints the number of conformance cases, which must match the other implementations.

The tests run against whichever implementation `import eulersketch` gives, so with `eulersketch-native` installed they test the compiled classes. To make a run fail unless it tests the one you mean, set `EULERSKETCH_EXPECT_IMPLEMENTATION` to `pure` or `native`.

To check the package against the Java reference on random inputs, let Python write cases with the results it computed and let the reference's runner check them:

```console
python tests/random_cases.py /tmp/random-cases 1 300
mvn -pl java test -Dtest=ConformanceTest -Dconformance.extraDir=/tmp/random-cases
```

The second command runs from the repository root. The arguments after the directory are a seed and a number of rounds; 300 rounds write about 15,000 cases. Continuous integration does this on every pull request with a new seed.

To run cases that another implementation wrote, such as the Rust port's random cases, point the tests at their folder:

```console
EULERSKETCH_EXTRA_CASES=/tmp/random-cases python -m unittest discover -s tests
```

See [`docs/SPEC.md`](../docs/SPEC.md) for the format and the math, and [`docs/CONFORMANCE.md`](../docs/CONFORMANCE.md) for the suite. Licensed under Apache 2.0 (see `LICENSE` at the repository root).
