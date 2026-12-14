# EulerSketch

EulerSketch is a relative-error quantile sketch with one compact byte format shared by every implementation. It answers quantile queries such as the median with a guaranteed relative error on the returned value, merges exactly, and is built to be stored by the million in ordinary binary columns.

It uses the logarithmic bucket mapping of [DDSketch](https://arxiv.org/abs/1908.10693), so the accuracy guarantee and exact mergeability carry over. What it adds is a much smaller encoding and one byte format, with one portable logarithm, that Spark, Trino and other engines read, write and merge identically.

**Want to use EulerSketch?** Start with the [usage guide](docs/USAGE.md): when to use it, when not to, and recipes for common cases. This README is the overview of the repository. Every document is listed under [Documentation](#documentation).

Created by John Souza. Licensed under [Apache 2.0](LICENSE).

## Status

The current release is 0.1.0, the first one. It is an early release for testing: its files are on the [GitHub release page](https://github.com/Dimensional-Strategy-Associates/euler-sketch/releases/tag/v0.1.0), and no package is on Maven Central, crates.io or PyPI yet. [Getting the files](docs/usage/quick-start.md#getting-the-files) says which file each engine and library needs.

The byte format, version 1, is fixed as of 0.1.0: every later version reads sketches written by this one. Function names and library APIs can still change before 1.0.0.

| Part | Folder | Status |
| --- | --- | --- |
| Specification | [`docs/SPEC.md`](docs/SPEC.md) | Written |
| Usage docs | [`docs/USAGE.md`](docs/USAGE.md) | Written; every example is run in continuous integration |
| Benchmark | [`benchmarks/`](benchmarks) | Public and reproducible; results in [`benchmarks/RESULTS.md`](benchmarks/RESULTS.md) |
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

<!-- example: java/src/test/java/com/dimensionalstrategy/eulersketch/docs/ReadmeExamples.java#root-readme -->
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

```sql spark
-- Example data: 9,000 requests over 90 days.
CREATE TABLE requests USING parquet AS
SELECT CAST(id % 90 AS INT) AS day, 20D + pmod(id * 7919, 1000) / 2D AS latency_ms
FROM range(0, 9000);

-- One sketch per day, stored in a table.
CREATE TABLE daily USING parquet AS
SELECT day, euler_sketch_agg(latency_ms) AS sketch FROM requests GROUP BY day;

-- The 99th percentile of all 90 days, from the stored sketches alone.
SELECT euler_sketch_quantile(euler_sketch_merge_agg(sketch), 0.99) AS p99_ms FROM daily;
```

```text
p99_ms
517.987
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

```console
mvn verify -pl java
```

This compiles the Java core as Java 8 bytecode, runs its tests and runs every conformance case. Continuous integration does the same on Java 8, 11, 17, 21 and 25.

Maven does not have to be installed. The repository holds the Maven wrapper, so `./mvnw` (`mvnw.cmd` on Windows) works in place of `mvn` in every command here: it needs only a JDK, and fetches Maven itself the first time it runs.

The Spark plugin builds from the root too, for one Spark line at a time, on a Java version that line runs on:

```console
mvn verify -pl spark -am -Pspark-3.5
```

This starts a local Spark session and runs every engine case of the conformance suite through Spark SQL, then the plugin's own tests. The profiles are `spark-3.5` (add `scala-2.13` for that build), `spark-4.0`, `spark-4.1`, `spark-4.2` and `spark-4.3`. Continuous integration runs every line on every Java version in the table above. A plain `mvn verify` builds the core and the plugin for the newest Spark line, and needs Java 17 or later.

The Rust port builds with Cargo from `rust/`:

```console
cargo test
```

This runs its tests and every conformance case. Continuous integration does the same on Linux, macOS and Windows, on x86-64 and ARM64, and checks the port against the Java core on random inputs.

The Python port needs no build. Its tests run from `python/`:

```console
python -m unittest discover -s tests
```

This runs its tests and every conformance case. Continuous integration does the same on every Python release from 3.9 up, on Linux, macOS and Windows, and checks the port against the Java core on random inputs.

The compiled Python package builds with Rust, from the repository root into a virtual environment:

```console
pip install ./python ./python-native
```

The same Python tests then run against the compiled classes, and the tests in `python-native/` compare them with the pure ones call by call. Continuous integration does both on Linux, macOS and Windows, and checks the compiled classes against the Java core on random inputs.

### Snapshot builds

To try a commit that is newer than the latest release without building it yourself, run the `Snapshot build` workflow by hand, from the repository's Actions tab or with the GitHub command line:

```console
gh workflow run snapshot.yml --ref main -f parts=all
gh run download <run id>
```

It builds the core jar, the Spark plugin jar for every Spark line, the Trino plugin zip, the Python wheels and the PostgreSQL extension for every supported version, and keeps them on the run's page for 90 days. `parts` can be `all`, `jvm`, `python` or `postgres`. Every artifact's name carries the commit it was built from. The workflow never runs by itself on a merge, publishes nothing to a package registry and creates no tag or release.

## Documentation

Every document in the repository, grouped by who it is for. [`llms.txt`](llms.txt) lists the same documents for language models.

**Using EulerSketch**

| Document | What it answers |
| --- | --- |
| [Usage guide](docs/USAGE.md) | Whether EulerSketch fits your problem, which accuracy level to choose, and the core ideas. The place to start |
| [Quick start](docs/usage/quick-start.md) | The shortest path to a first result in Spark, Trino, PostgreSQL, Java, Rust and Python |
| [Patterns](docs/patterns/README.md) | Complete recipes for the fourteen common uses listed below |
| [Function reference](docs/usage/functions.md) | Every SQL function: arguments, results, NULL behaviour, errors and each engine's syntax |
| [Storing sketches](docs/usage/storing-sketches.md) | Column types, Parquet and Iceberg, recording the level, and how large sketches are |
| [Limits and gotchas](docs/usage/limits.md) | What surprises people, and what to do about each |
| [Comparison with alternatives](docs/usage/comparison.md) | How EulerSketch differs from exact percentiles, `approx_percentile`, KLL, REQ, t-digest and DDSketch |
| [How it works underneath](docs/usage/how-it-works.md) | The machinery in plain terms, with links into the specification |

**Patterns**

| Pattern | What it answers |
| --- | --- |
| [Latency and SLO percentiles at scale](docs/patterns/latency-slo-percentiles.md) | Rolling hourly percentiles up to days and months |
| [Medians in pre-aggregated tables and cubes](docs/patterns/medians-in-aggregate-tables.md) | Serving the median of any slice from an aggregate table |
| [Write in one engine, read in another](docs/patterns/cross-engine.md) | Sharing stored sketches between Spark, Trino, PostgreSQL and Python |
| [Skewed business metrics](docs/patterns/skewed-business-metrics.md) | Medians and upper percentiles of order values, prices and payouts |
| [Engagement and session metrics](docs/patterns/engagement-metrics.md) | Session metrics sliced by device, region and version |
| [ML features and drift monitoring](docs/patterns/ml-features-and-drift.md) | Percentile features per entity, and detecting a shifted distribution |
| [Data-quality monitoring](docs/patterns/data-quality-monitoring.md) | Profiling a column per partition and alerting on a shift |
| [Keeping distributions after raw data expires](docs/patterns/retention.md) | Distribution questions after retention deletes the rows |
| [A/B experiments from stored sketches](docs/patterns/ab-tests.md) | The two-sample tests, what each asks, and where tests on means belong |
| [Standard errors from replicate sketches](docs/patterns/replicate-standard-errors.md) | An error bar for a median or any other statistic |
| [Rolling windows with subtraction](docs/patterns/rolling-windows.md) | Moving a trailing window forward by one merge and one subtraction |
| [SLO compliance from count bounds](docs/patterns/slo-compliance.md) | Certain bounds on the share of requests over a target |
| [Replacing approx_percentile](docs/patterns/replacing-approx-percentile.md) | A one-line change to a value-error guarantee |
| [For AI agents answering distribution questions](docs/patterns/ai-agents.md) | What an agent should check, build and report |

**The format itself**

| Document | What it answers |
| --- | --- |
| [Specification](docs/SPEC.md) | The byte format, the math and every rule. The source of truth |
| [Conformance suite format](docs/CONFORMANCE.md) | The shared test suite every implementation must pass, and the format of its files |
| [Design goals and rationale](docs/DESIGN.md) | Why EulerSketch works the way it does: the decisions, their evidence and the alternatives |
| [Research notes](docs/design/research-notes.md) | The math behind three decisions: no standard deviation, no tests on means, and why the two-sample tests are valid |
| [Prior art](docs/design/prior-art.md) | Where the ideas come from and how EulerSketch differs: DDSketch, HdrHistogram, OpenTelemetry, DataSketches, t-digest |
| [Benchmark](benchmarks/README.md) | What the public benchmark measures and how to rerun it |
| [Benchmark results](benchmarks/RESULTS.md) | Every measured size, error, bound and speed |
| [Benchmark datasets](benchmarks/DATASETS.md) | Every dataset, with its exact statistics and its figure |

**Contributing**

| Document | What it answers |
| --- | --- |
| [Contributing](CONTRIBUTING.md) | The docs-change-with-the-code rule, which document owns which fact, building and testing, adding a port |
| [Changelog](CHANGELOG.md) | What each release holds |
| [Security policy](SECURITY.md) | How to report a security problem privately, and which versions get fixes |
| [Java core](java/README.md), [Rust port](rust/README.md), [Python port](python/README.md), [compiled Python package](python-native/README.md) | Each library's API, build and tests |
| [Spark plugin](spark/README.md), [Trino plugin](trino/README.md), [PostgreSQL extension](postgres/README.md) | Each plugin's setup, supported versions, syntax and tests |

Each implementation lives in its own top-level folder and depends on as little as it can. The core libraries use only their language's standard library.
