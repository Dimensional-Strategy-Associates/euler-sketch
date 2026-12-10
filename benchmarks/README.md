# The EulerSketch benchmark

A public, reproducible benchmark of EulerSketch: how large sketches are, how accurate their answers and bounds are, how the two-sample tests behave, and how the encoding compares with DDSketch, KLL and t-digest. One command regenerates every dataset bit for bit and reruns every measurement. Every figure quoted in this repository's documentation comes from the committed results here.

**Read this when** you want to rerun the benchmark, check where a documented figure comes from, or see what was measured on which data.

**Applies to:** EulerSketch 0.1.0 (in development, not yet released). The commit and date of the committed results are at the top of [the results](RESULTS.md).

- **Up:** [Documentation index (README)](../README.md#documentation)
- **Related:** [Benchmark results](RESULTS.md) · [Benchmark datasets](DATASETS.md) · [Usage guide](../docs/USAGE.md)
- **Deeper:** [Design decisions and their evidence](../docs/DESIGN.md) · [Specification](../docs/SPEC.md) · [Result files](results) · [Ground-truth files](truth)

## What is here

| Path | What it is |
| --- | --- |
| [`RESULTS.md`](RESULTS.md) | Every result as tables, with the environment it ran in. Generated |
| [`DATASETS.md`](DATASETS.md) | Every dataset: what it stands for, its parameters, its exact statistics and its figure. Generated |
| `datasets.json` | The machine-readable catalog: name, version, family, scenario, parameters, seed text and sizes of every dataset |
| `truth/` | Exact statistics of every dataset at every size, with the SHA-256 of its values. One CSV per dataset |
| `backgrounds/` | Binned densities, spikes and quantiles of every dataset, for drawing figures without regenerating data |
| `results/` | Every measurement as CSV, plus `environment.json` and `headline.json` |
| `figures/` | Every figure as SVG, rendered from `backgrounds/` and `results/` |
| `src/` | The generator and the measurements: a Rust program, `esbench`, over the crate in [`../rust`](../rust) |
| `compare/` | The comparison measurements: a Java program over the Java core and the DDSketch, DataSketches, t-digest and zstd libraries |
| `plots.py`, `report.py` | Figures and pages, in Python with the standard library only |
| `run.sh` | The one command |

The generated data itself is not committed. It is written to a cache folder outside the repository and deleted as each dataset is finished.

## Running it

```console
./run.sh --smoke             # about a minute: sizes up to 1,000, checked against the committed results
./run.sh                     # the full run: every dataset up to 100,000,000 values
./run.sh --max-size 1000000  # a shorter run, which leaves the committed results unchanged
./run.sh --only api_latency_ms,lognormal_4_1
```

It needs Rust (cargo), Java 25 with Maven, and Python 3.9 or later.

- **The smoke run** is what continuous integration runs on every pull request. It regenerates every dataset up to 1,000 values and fails if a SHA-256 differs from the committed one, if any size, quantile, bound or sum differs from the committed row, or if `RESULTS.md`, `DATASETS.md` or a figure is not what the committed result files render to.
- **The full run** is manual and is run for every release, at the release commit. It rewrites `results/`, `RESULTS.md`, `DATASETS.md` and `figures/`.
- **`--write-truth`** also rewrites `truth/` and `backgrounds/`. Use it only when the catalog changes. Without it, every measurement compares against the committed ground truth, never against numbers recomputed during the run.
- **After changing how pages or figures are drawn,** `python3 report.py render` redraws them from the committed result files without running anything.

### Machine requirements for the full run

The committed run used 4 cores and 16 GB of memory and took about an hour. Exact quantiles need a sort, so the 100M sizes hold 800 MB of doubles in memory, twice over while sorting. Allow 4 GB of free memory and 2 GB of disk for the cache. The cache folder is `$ESBENCH_CACHE`, or `eulersketch-benchmark` under the system temp directory.

## What is measured, on what

Not every measurement runs on every dataset. Size and accuracy cover the whole catalog at every size. The expensive comparisons use a representative subset.

| Measurement | Datasets | Sizes | Levels | Why this scope |
| --- | --- | --- | --- | --- |
| Ground truth, profile and figure | All 57 | Every power of ten from 10 to 100M | n/a | Everything else compares against it |
| Size of EulerSketch | All 57 | Every size | 1 to 16 | Cheap: one pass builds all 16 levels |
| Size of DDSketch at the same relative accuracy | All 57 | Every size | 1 to 16 | DDSketch is the closest algorithm. The results page compares with its compact encoding; the result files also hold its protobuf encoding, and every size after zstd |
| Quantile error at p1, p10, p50, p90, p99, p99.9, against the guarantee | All 57 | Every size | 1 to 16 | The guarantee must hold everywhere |
| Actual rank error and rank-bound width at the same quantiles | All 57 | Every size | 1 to 16 | Depends heavily on the data, so it needs the whole catalog |
| Sum and mean error, and whether the bounds contain the truth | All 57 | Every size | 1 to 16 | Includes the mixed-sign and near-cancelling datasets |
| Java core reads and rewrites every Rust-built sketch identically | All 57 | Every size | 1 to 16 | Shows the figures do not depend on the implementation |
| Value and rank error of KLL and t-digest at equal encoded size | 15: the realistic mixtures and the original smooth distributions | 1M and 10M | 5 and 8 | Each needs a search for the setting that matches EulerSketch's size, repeated over seeds for KLL |
| Smallest KLL and t-digest setting that matches EulerSketch's accuracy at p50, p99 and p99.9 | The same 15 | 1M and 10M | 5 and 8 | A fixed ladder of settings, five seeds for KLL |
| Value and rank error of DDSketch at the same relative accuracy | The same 15 | 1M and 10M | 5 and 8 | In the result files only: same buckets, so nearly the same errors |
| Two-sample tests: false-positive rate | 4 pairs with identical arms, one of them clustered | 2,000 per arm, 3,000 trials | 5, 8, 11 | Rates need thousands of trials, so samples are small |
| Two-sample tests: power | 5 pairs with a real difference | 20,000 and 200,000 per arm | 5, 8, 11 | |
| Mann-Whitney: actual error and guaranteed bound against sampling noise | All 9 pairs | 20,000, 200,000 and 2,000,000 per arm | 5, 8, 11 | The sizes of the study this reproduces |
| Standard deviation from buckets (supporting evidence only) | Datasets across a range of coefficients of variation | 1M | 5, 8, 11 | EulerSketch has no standard-deviation function. These back the explanation in the design document |
| Speed: add, merge, encode, decode, quantile and the tests | Rust port only | 10M values | 5, 8, 11 | Labelled with the machine. Per-language speed is not measured yet |
| Smoke run | All 57 | Up to 1,000 | 1 to 16 | Fast enough for every pull request |

Two datasets do not reach 100M: `full_double_range` stops at 1M, where it already fills every bucket a sketch can have, and `single_value` has one value.

## How datasets are made reproducible

- **Defined in code.** Each dataset is an expression over a small set of distributions in [`src/dist.rs`](src/dist.rs), listed in [`src/catalog.rs`](src/catalog.rs). `datasets.json` is that catalog, exported.
- **One named generator.** Random bits come from xoshiro256++. Nothing else is used: no library turns bits into distributions.
- **Seeds derived from names.** A stream is seeded from the first 8 bytes of the SHA-256 of the text `eulersketch-benchmarks/<dataset>/v<version>/<stream>/chunk-<k>`, expanded with SplitMix64.
- **Chunks of 1,000,000 values,** each from its own seed, so a size never needs more than a chunk in memory to generate and any chunk can be regenerated alone.
- **Sizes are prefixes.** The 1K dataset is the first 1,000 values of the 1M dataset.
- **Portable arithmetic.** Distributions are built from IEEE 754 arithmetic and the crate's own fdlibm `log` and `exp`, never the platform math library, so every machine produces the same doubles.
- **A fingerprint per size.** `truth/<dataset>.csv` records the SHA-256 of the values at every size, as little-endian doubles. A run that generates anything else stops.
- **Exact ground truth.** Quantiles use the specification's definition, the value at position floor(q × (N − 1)) of the sorted data. Sums are exact, by error-free summation, not a loop of floating-point adds.
- **One input for every implementation.** Values are generated once and the same file of doubles is read by the Rust and the Java programs.

The realistic mixtures are synthetic models of real scenarios. They are not measurements of real systems, and [`DATASETS.md`](DATASETS.md) says so for each.

## Dependencies

The benchmark is kept apart from the released libraries, and none of its dependencies reaches a released artifact.

- The Rust program depends only on the `eulersketch` crate in this repository.
- The Java program uses four libraries for the comparisons, pinned in [`compare/pom.xml`](compare/pom.xml): Datadog `sketches-java` (which brings `protobuf-java`), Apache `datasketches-java`, `t-digest` and `zstd-jni`. `compare/` is not a module of the repository's root build.
- Figures are SVG written by `plots.py` with no plotting library, with fixed fonts and no timestamps, so an unchanged figure regenerates to an identical file.

## Reading the results

Every table in [`RESULTS.md`](RESULTS.md) names the dataset its numbers come from, and every dataset has its profile and figure in [`DATASETS.md`](DATASETS.md): count, mean, standard deviation, minimum and maximum, share of zeros, share of tied values, the standard deviation of ln|x| and the dynamic range. Results that depend on the shape of the data, above all rank error and rank-bound width, should be read next to that profile. The patterns the results show are observations from these synthetic datasets, not laws.
