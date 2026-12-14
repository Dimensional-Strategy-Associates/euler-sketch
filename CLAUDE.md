# EulerSketch

EulerSketch is a relative-error quantile sketch with one byte format shared by every implementation in this repository: the Java reference library, the Rust and Python ports, and the Spark, Trino and PostgreSQL integrations.

## Source of truth

- `docs/SPEC.md` is the product specification and the source of truth for the format, the math and engine behaviour. Read it before changing any encoder, decoder, merge or query code.
- Rules in the spec are requirements, not suggestions. The "Exact steps (normative)" bullet under Index mapping, the binary layout, the reader reject rules and the quantile query steps must be followed exactly. Every implementation must produce identical bytes and bit-identical quantile results.
- Benchmark figures and design rationale in the spec explain decisions; they are not targets to re-litigate. If code and spec disagree, the spec wins. If the spec looks wrong or ambiguous, stop and ask rather than guessing.

## Dependencies

Minimize dependencies on other packages and libraries, in every implementation.

- If only a small piece of something is needed and it is not hard to write, write it in this repository instead of adding a dependency.
- Some dependencies are unavoidable, such as Spark for the Spark plugin. Those are fine.
- When it is unclear whether a dependency is worth it, ask John Souza before adding it.
- The core libraries use only their language's standard library at run time. Test-only tools such as JUnit are the existing exception; do not add more without asking.

## Vocabulary

Three terms name one thing, a sketch's maximum relative error. Use each only where it belongs (see "Accuracy vocabulary" in the spec).

- **Accuracy level:** a whole number from 1 to 16; level L means m = 2^(L − 1) and level 5 (about 1%) is the default. This is what users choose. Every connector function and every ladder class takes a level, never m. Name it `accuracy_level` or `accuracyLevel`, in full.
- **Accuracy:** the relative error α as a number, such as 0.01.
- **Scaling factor m:** what the bytes store. It appears only in the format, the codec and the general sketch class.

Never let an API accept a level and a scaling factor in the same position, and never document a level without saying it is not m.

## Rules that are easy to get wrong

- Use fdlibm 5.3's `log` and `exp` everywhere: `StrictMath.log` and `StrictMath.exp` in Java, a line-for-line port in other languages. Never use the platform math library, fast-math or fused multiply-add.
- The p-values of the two-sample tests use fdlibm 5.3's `erfc`, ported line for line in every language, Java included (`Erfc`), because Java has no `StrictMath.erfc`.
- Sums, means, bounds and test statistics are formed as exact whole-number arithmetic and rounded once: an estimate to nearest, a lower bound toward −∞, an upper bound toward +∞. Never accumulate them in doubles. A result that rounds to zero is +0.0.
- Subtraction and the two-sample tests check in one order in every port: the factors, then a NaN threshold, then emptiness, then the fold (which can fail with the count limit), then the counts. The conformance cases pin it.
- Compute v̂(i) as `exp(i / s) * c`, with `c = (2.0 * gamma) / (gamma + 1.0)` computed once per sketch. Do not use `pow` or bucket-edge comparisons.
- The scaling factor `m` is stored as a varint and must be 1 to 32,768; buckets use `s = m * 3.125`.
- Writers produce only canonical bytes: shortest varints, exact block widths, sparse only when strictly smaller than dense.
- Integers and decimals become doubles through the library's own conversion: the exact value rounded once to the nearest double, ties to even. Connectors call the typed add methods and never use an engine's cast.
- The text form is standard Base64 with padding on one line. Readers ignore only spaces and line breaks.

## Layout and builds

- One top-level folder per implementation: `java/` (the reference core), `rust/`, `python/`, `python-native/`, `spark/`, `trino/`, `postgres/`. The suite is in `conformance/v1/`, the docs in `docs/` and the public benchmark in `benchmarks/`.
- The JVM modules build from the root `pom.xml`. `mvn verify -pl java` builds the core alone. `./mvnw`, the Maven wrapper (script only, no jar in the repository), stands in for `mvn` where Maven is not installed. The Java core compiles as Java 8 bytecode and its tests must compile and pass on Java 8, so use no newer language feature or API there.
- The Spark plugin is in `spark/`: Scala sources, Java tests on JUnit (the README's Scala examples are the one Scala test source, run by a Java test), one source tree for Spark 3.5, 4.0, 4.1, 4.2 and 4.3. Build one line at a time with `mvn verify -pl spark -am -Pspark-3.5` (profiles `spark-3.5`, plus `scala-2.13` for that build, and `spark-4.0` to `spark-4.3`; no profile means the newest line), on a Java version that line runs on, and add `clean` when switching lines.
  - It holds no sketch arithmetic and no number conversions; those are calls into the Java core. Integer and decimal columns go through `addLong` and `addDecimal`.
  - Use only Catalyst interfaces that are the same on every supported line, and never name a `private[sql]` type. Where a line differs, prefer a call that means the same everywhere over a version check.
  - Its tests must compile as Java 8, because the Spark 3.5 build runs on Java 8.
  - Spark and `scala-maven-plugin` are its only additions. Tests read JSON with the Jackson that Spark brings. One CI job installs `pyspark` with pip to run the README's PySpark example; nothing in the repository depends on it.
- The Trino plugin is in `trino/`: Java sources on the Trino SPI, Java tests on JUnit, one build for Trino 467 and later.
  - There is one artifact, not one per version. It is compiled against the oldest supported Trino, 467, as Java 23 bytecode, and that is the default: `mvn verify -pl trino -am`, on Java 23 or later.
  - To test that same build on another version, compile first and then run `mvn verify -pl trino -am -Dtrino.version=484 -Dmaven.main.skip` on the Java that version needs (23 up to 475, 24 for 476 to 478, 25 from 479). Never use `clean` in that second command. Tested versions are 467, 470, 475, 476, 477, 479, 480, 482 and 484; Trino 477 published no test kit, so 478 stands in for it and 477 is covered by the real-server check.
  - `python3 trino/check_server.py <url>` runs the engine suite against a real server with the plugin zip installed. It uses only Python's standard library.
  - It holds no sketch arithmetic and no number conversions. There is one aggregate input per numeric type, calling `addLong`, `addDecimal` or `add`, so Trino never casts a value.
  - Use only SPI and test-kit calls that are the same in every supported version.
  - A Trino function cannot tell a constant from a column, so the accuracy level, and the q of the one-call percentile functions, are checked row by row: the allowance in the spec and in runner rule 7 of `docs/CONFORMANCE.md`.
  - The Trino SPI is its only dependency, and Trino's test kit (`trino-testing`) its only test dependency beyond JUnit. `maven-assembly-plugin` packs the plugin zip.
- The PostgreSQL extension is in `postgres/`: Rust on pgrx over the crate in `rust/`, for PostgreSQL 15 to 19, one build per major version (`--no-default-features --features pg17`).
  - It holds no sketch arithmetic and no number conversions; those stay in `rust/`. There is one `euler_sketch_agg`, and one of each percentile aggregate, per numeric type, calling `add`, `add_i64` or `add_decimal_str`, so PostgreSQL never casts a value.
  - The SQL is written by hand in `postgres/sql/eulersketch.sql`, and every Rust function is declared with `sql = false`. A new function needs both. A result with several fields is a row whose columns are the function's OUT parameters, under the spec's field names.
  - The `eulersketch` type checks and canonicalizes bytes on every way in (text input, binary receive, the cast from `bytea`), so functions never see a malformed value: the allowance in the spec and in runner rule 8 of `docs/CONFORMANCE.md`.
  - The accuracy level, and the q of the one-call percentile aggregates, must be constants, checked from the aggregate's own call expression when the first row arrives. As a window function PostgreSQL does not expose that, and the rows must agree instead.
  - pgrx is its only dependency besides the core crate, with no test dependency: `python3 postgres/check_server.py "<connection string>"` runs the engine suite, the type cases and the extension's own tests against a real server with the extension installed, using only Python's standard library and `psql`. Add own tests there.
  - Build and install with `cargo pgrx install --release --no-default-features --features pg<N> --pg-config <path>` (cargo-pgrx 0.20.1, Rust 1.99.1 or later, the oldest Rust pgrx builds with).
- SQL-level behaviour is pinned by the engine suite in `conformance/v1/engine/`, generated from `EngineCases.java` and the reference model `EngineRunner.java` in the Java module's tests. Every engine plugin runs it through its own SQL. Add an engine case for every bug fixed in a plugin's SQL behaviour.
- The Rust port builds from `rust/` with `cargo test`. It has no dependencies, not even for tests: the JSON reader, Base64 and the big-number arithmetic for decimals are written in the crate. `rust-version` in `rust/Cargo.toml` is the oldest Rust it supports, and CI tests it.
- The pure Python port is in `python/` and tests from there with `python -m unittest discover -s tests`. It uses only the standard library, for tests too, and must run on Python 3.9, so use no newer language feature or API. Its only tool is the `setuptools` build backend. `accuracy_level` and `scaling_factor` are keyword-only in its API.
- The compiled Python package is in `python-native/`: PyO3 bindings over the crate in `rust/`, built with maturin as the distribution `eulersketch-native`. Users still write `import eulersketch`, which uses the compiled classes when that package is installed.
  - `python/` defines the API, including the named tuples in `eulersketch._results` that both packages return. Any change to it must be made in `python-native/src/lib.rs` too, with the same names, arguments, docstrings and error messages. `python-native/tests` compares the two call by call.
  - The bindings hold no sketch arithmetic and no number conversions of their own; those stay in `rust/`.
  - PyO3 is its only dependency and maturin its only build tool. The two Python packages always have the same version and pin each other.
  - Test it by installing both (`pip install ./python ./python-native`), then running `python/tests` with `EULERSKETCH_EXPECT_IMPLEMENTATION=native` and `python-native/tests`.
- CI (`.github/workflows/`) runs the Java core on Java 8, 11, 17, 21 and 25, the Rust port on Linux, macOS and Windows, on x86-64 and ARM64, the Python port on every Python release from 3.9 up, the compiled Python package on Linux, macOS and Windows, the Spark plugin on every supported Spark line with each Java version that line runs on, the Trino plugin on every supported Trino version, in a test cluster and in the official server image, and the PostgreSQL extension on every supported PostgreSQL version, in a real server. It also checks Rust, Python and the compiled package against Java on random cases (`rust/examples/random_cases.rs`, `python/tests/random_cases.py`). It also checks the docs (`docs.yml`) and runs the benchmark's smoke run (`benchmarks.yml`). Add a job for each new implementation. `snapshot.yml` builds the installable files of a commit as workflow artifacts, only when started by hand (or by a pull request that changes that file); it must never publish, tag or run on a merge. `release.yml` runs only when a version tag such as `v0.1.0` is pushed: it checks the versions (`.github/scripts/release_versions.py`), the changelog entry and the required checks of the tagged commit, builds the same files through `snapshot.yml`, and opens a draft GitHub release that John Souza publishes by hand. It sends nothing to a package registry. Pushing a version tag is a release step and needs his approval. A job that runs Maven uses the action in `.github/actions/maven-cache` (never `cache: maven` of `actions/setup-java`, which starts empty whenever a pom changes), with a `variant` naming the set of dependencies it downloads, and `read-only` when it builds only part of that set. `.mvn/maven.config` raises Maven's retries of a refused download (under both names of the setting, for Maven 3.9 and for 3.10), and the root `pom.xml` pins the plugin versions.
- Never publish a package or tag a release. Releases need John Souza's explicit approval.

## Documentation

- Docs change with the code. Any change that adds a feature or changes behaviour updates every affected document in the same pull request: the usage hub and its pages (`docs/USAGE.md`, `docs/usage/`, `docs/patterns/`), `docs/SPEC.md`, `docs/DESIGN.md` (a new or changed decision gets an entry), `docs/CONFORMANCE.md`, the per-port READMEs, the README index and `llms.txt`, and the benchmark results if a size, an error rate or a speed could move. `CONTRIBUTING.md` says which document owns which kind of fact.
- Every example in the docs and in every README is run in CI (`DocExamplesTest` in `spark/` and `trino/`, `docs/check_examples.py` for PostgreSQL, Python, PySpark, links and headers; Java, Rust and Scala blocks are copies of marked lines in tested sources). After changing an example, record its result and read it. `docs/usage/functions.md` is generated: run `python3 docs/generate_function_reference.py`.
- Figures in the docs come from `benchmarks/RESULTS.md` and link to it. Never quote a size, error rate or speed that the benchmark did not measure.

## Conformance

A port is compliant only when it passes the shared conformance suite in both directions: it decodes the reference bytes and re-encodes them identically. Add a conformance case for every bug fixed in format, merge or query code.
