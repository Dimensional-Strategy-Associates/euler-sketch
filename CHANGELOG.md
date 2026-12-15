# Changelog

Every release of EulerSketch, newest first. All packages share one version number and are released together. The byte format has its own version, which is 1 and is described in [`docs/SPEC.md`](docs/SPEC.md).

## Unreleased

Nothing yet. `main` carries the development versions that lead up to 0.2.0.

## 0.1.0 (2026-12-14)

The first release. It is an early release for testing: its files are on the [GitHub release page](https://github.com/Dimensional-Strategy-Associates/euler-sketch/releases/tag/v0.1.0), and no package is on Maven Central, crates.io or PyPI yet. It holds:

- **The byte format, version 1,** with the conformance suite in [`conformance/v1/`](conformance/v1) that every implementation passes in both directions.
- **Three libraries:** the Java reference core (Java 8 or later), the Rust port (Rust 1.85 or later) and the Python port (Python 3.9 or later), pure and compiled. Each uses only its language's standard library at run time.
- **Three engine integrations:** the Spark plugin (Spark 3.5 to 4.3), the Trino plugin (Trino 467 to 484) and the PostgreSQL extension (PostgreSQL 15 to 19).
- **Twenty-two SQL functions** in every engine, with the same operations in every library: building and merging sketches, quantiles, certain bounds on ranks and counts, sums and means with bounds, subtraction, two-sample tests and percentiles in one call. The [function reference](docs/usage/functions.md) lists them.
- **The documentation:** the [usage guide](docs/USAGE.md), the [design document](docs/DESIGN.md) and the [public benchmark](benchmarks/README.md).

The byte format, version 1, is fixed as of this release: every later version reads sketches written by 0.1.0. Function names and library APIs can still change before 1.0.0.
