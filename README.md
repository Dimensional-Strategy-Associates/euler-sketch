# EulerSketch

EulerSketch is a relative-error quantile sketch with one compact byte format shared by every implementation. It answers quantile queries such as the median with a guaranteed relative error on the returned value, merges exactly, and is built to be stored by the million in ordinary binary columns.

It uses the logarithmic bucket mapping of [DDSketch](https://arxiv.org/abs/1908.10693), so the accuracy guarantee and exact mergeability carry over. What it adds is a much smaller encoding and one byte format, with one portable logarithm, that Spark, Trino and other engines read, write and merge identically.

Created by John Souza. Licensed under [Apache 2.0](LICENSE).

## Status

EulerSketch is in development and has not been released. Until the first release the byte format can still change, so do not store sketches you need to keep.

| Part | Folder | Status |
| --- | --- | --- |
| Specification | [`docs/SPEC.md`](docs/SPEC.md) | Written |
| Conformance suite | [`conformance/v1/`](conformance/v1), format in [`docs/CONFORMANCE.md`](docs/CONFORMANCE.md) | 1,105 cases |
| Java core (reference) | [`java/`](java) | Working; Java 8 or later |
| Rust port | [`rust/`](rust) | Working; Rust 1.85 or later |
| Python port (pure) | [`python/`](python) | Working; Python 3.9 or later |
| Python package (compiled) | [`python-native/`](python-native) | Working; the Rust port behind the Python API |
| Spark plugin | [`spark/`](spark) | Planned |
| Trino plugin | [`trino/`](trino) | Planned |
| PostgreSQL extension | [`postgres/`](postgres) | Planned |

## Accuracy levels

A sketch is built at an accuracy level from 1 to 16. Each level is twice as accurate as the one before, and any two levels merge. Level 5, about 1%, is the default.

| Level | Relative error | Level | Relative error |
| --- | --- | --- | --- |
| 1 | about 16% | 9 | about 0.0625% |
| 2 | about 8% | 10 | about 0.031% |
| 3 | about 4% | 11 | about 0.016% |
| 4 | about 2% | 12 | about 0.0078% |
| 5 (default) | about 1% | 13 | about 0.0039% |
| 6 | about 0.5% | 14 | about 0.002% |
| 7 | about 0.25% | 15 | about 0.001% |
| 8 | about 0.125% | 16 | about 0.0005% |

The specification explains how a level relates to a sketch's accuracy and to the scaling factor stored in its bytes.

## Java example

```java
LadderEulerSketch sketch = LadderEulerSketch.ofAccuracyLevel(5);
for (double latency : latencies) {
  sketch.add(latency);
}
double median = sketch.quantile(0.5).getAsDouble();

byte[] bytes = sketch.encode();          // the shared byte format
String text = sketch.toText();           // the same sketch as one line of Base64
LadderEulerSketch other = LadderEulerSketch.decode(bytes);
sketch.merge(other);
```

## Building and testing

The JVM modules build with Maven from the repository root, on any JDK from 8 up:

```
mvn verify
```

This compiles the Java core as Java 8 bytecode, runs its tests and runs every conformance case. Continuous integration does the same on Java 8, 11, 17, 21 and 25.

The Rust port builds with Cargo from `rust/`:

```
cargo test
```

This runs its tests and every conformance case. Continuous integration does the same on Linux, macOS and Windows, on x86-64 and ARM64, and checks the port against the Java core on random inputs.

The Python port needs no build. Its tests run from `python/`:

```
python -m unittest discover -s tests
```

This runs its tests and every conformance case. Continuous integration does the same on every Python release from 3.9 up, on Linux, macOS and Windows, and checks the port against the Java core on random inputs.

The compiled Python package builds with Rust, from the repository root into a virtual environment:

```
pip install ./python ./python-native
```

The same Python tests then run against the compiled classes, and the tests in `python-native/` compare them with the pure ones call by call. Continuous integration does both on Linux, macOS and Windows, and checks the compiled classes against the Java core on random inputs.

## Where things are

- [`docs/SPEC.md`](docs/SPEC.md) is the specification and the source of truth for the format, the math and engine behaviour.
- [`docs/CONFORMANCE.md`](docs/CONFORMANCE.md) describes the conformance suite. An implementation is compliant only when it passes every case.
- Each implementation lives in its own top-level folder and depends on as little as it can. The core libraries use only their language's standard library.
