# EulerSketch

EulerSketch is a relative-error quantile sketch with one compact byte format shared by every implementation. It answers quantile queries such as the median with a guaranteed relative error on the returned value, merges exactly, and is built to be stored by the million in ordinary binary columns.

It uses the logarithmic bucket mapping of [DDSketch](https://arxiv.org/abs/1908.10693), so the accuracy guarantee and exact mergeability carry over. What it adds is a much smaller encoding and one byte format, with one portable logarithm, that Spark, Trino and other engines read, write and merge identically.

Created by John Souza. Licensed under [Apache 2.0](LICENSE).

## Status

EulerSketch is in development and has not been released. Until the first release the byte format can still change, so do not store sketches you need to keep.

| Part | Folder | Status |
| --- | --- | --- |
| Specification | [`docs/SPEC.md`](docs/SPEC.md) | Written |
| Conformance suite | [`conformance/v1/`](conformance/v1), format in [`docs/CONFORMANCE.md`](docs/CONFORMANCE.md) | 1,986 library cases and 304 engine cases |
| Java core (reference) | [`java/`](java) | Working; Java 8 or later |
| Rust port | [`rust/`](rust) | Working; Rust 1.85 or later |
| Python port (pure) | [`python/`](python) | Working; Python 3.9 or later |
| Python package (compiled) | [`python-native/`](python-native) | Working; the Rust port behind the Python API |
| Spark plugin | [`spark/`](spark) | Working; Spark 3.5, 4.0, 4.1, 4.2 and 4.3 |
| Trino plugin | [`trino/`](trino) | Working; Trino 467 to 484 |
| PostgreSQL extension | [`postgres/`](postgres) | Working; PostgreSQL 15 to 19 |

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

## Beyond quantiles

Bucket counts are exact, so the same sketch answers more than quantile queries, in every library and every engine:

- **Bounds that are certain:** the range that holds a value's rank, the number of values between two thresholds, and a quantile with the bounds on its value and its rank.
- **Sum and mean:** estimates within the sketch's accuracy, with bounds that always contain the true sum or mean.
- **Subtraction:** the inverse of merging, for sliding windows.
- **Two-sample tests:** Mann-Whitney and a threshold test with p-values, for comparing two groups such as the arms of an A/B experiment.
- **Percentiles in one call:** the SQL aggregates `euler_approx_percentile` and `euler_approx_percentiles` build a sketch and read its quantiles in one step.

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

## Spark example

The Spark plugin adds twenty-two functions to Spark SQL. Sketches live in ordinary binary columns. See [`spark/README.md`](spark/README.md) for setup and the full list.

```sql
SELECT day, euler_sketch_agg(latency_ms) AS sketch FROM requests GROUP BY day;

SELECT euler_sketch_quantile(euler_sketch_merge_agg(sketch), 0.99) FROM daily;
```

| Spark | Scala | Java versions tested |
| --- | --- | --- |
| 3.5 | 2.12 and 2.13 | 8, 11, 17 |
| 4.0 | 2.13 | 17, 21 |
| 4.1 | 2.13 | 17, 21 |
| 4.2 | 2.13 | 17, 21, 25 |
| 4.3 | 2.13 | 17, 21, 25 |

## Building and testing

The Java core builds with Maven from the repository root, on any JDK from 8 up:

```
mvn verify -pl java
```

This compiles the Java core as Java 8 bytecode, runs its tests and runs every conformance case. Continuous integration does the same on Java 8, 11, 17, 21 and 25.

The Spark plugin builds from the root too, for one Spark line at a time, on a Java version that line runs on:

```
mvn verify -pl spark -am -Pspark-3.5
```

This starts a local Spark session and runs every engine case of the conformance suite through Spark SQL, then the plugin's own tests. The profiles are `spark-3.5` (add `scala-2.13` for that build), `spark-4.0`, `spark-4.1`, `spark-4.2` and `spark-4.3`. Continuous integration runs every line on every Java version in the table above. A plain `mvn verify` builds the core and the plugin for the newest Spark line, and needs Java 17 or later.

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
