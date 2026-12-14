# Prior art

Where EulerSketch's ideas come from and how it differs from each source. The bucket mapping and the guarantee are DDSketch's. The contribution here is a compact encoding, one byte format specified to the bit for many engines, and a set of functions that use the exact bucket counts.

**Read this when** you want to know what EulerSketch borrows, what it changes, and which existing systems do neighbouring things.

**Applies to:** EulerSketch 0.1.0 (in development, not yet released). Claims about other systems were checked against the linked sources on 2026-12-14.

- **Up:** [Design goals and rationale](../DESIGN.md)
- **Related:** [Comparison with alternatives](../usage/comparison.md) · [Research notes](research-notes.md)
- **Deeper:** [How it works (spec)](../SPEC.md#how-it-works) · [Benchmark results](../../benchmarks/RESULTS.md)

## Quantile sketches

### DDSketch

DDSketch, by Charles Masson, Jee E. Rim and Homin K. Lee at Datadog, introduced the design EulerSketch builds on: a histogram whose buckets are evenly spaced in log space, giving a relative error on the value of every quantile and merges that are exact ([DDSketch: A Fast and Fully-Mergeable Quantile Sketch with Relative-Error Guarantees, PVLDB 2019](https://arxiv.org/abs/1908.10693)).

EulerSketch keeps the mapping and the guarantee unchanged. It differs in the encoding (whole-number counts bit-packed in blocks, a dense or sparse layout per store, a three-byte header at common accuracies), in fixing every floating-point step so that all implementations agree to the bit, and in the accuracy ladder that lets any two sketches merge. DDSketch offers collapsing stores that bound memory and supports fractional weights. EulerSketch has neither.

### HdrHistogram

HdrHistogram records values across a configured range with a configured number of significant digits, which is also a relative precision on the value, using buckets that are linear within each power of two ([HdrHistogram `Histogram` class](https://www.javadoc.io/static/org.hdrhistogram/HdrHistogram/2.1.12/org/HdrHistogram/Histogram.html)). It is built for recording latencies in a running process at very low cost. Its range and precision are fixed when the histogram is created.

### OpenTelemetry exponential histograms

OpenTelemetry's exponential histogram uses buckets with base 2^(2^−scale), and a histogram at one scale maps exactly into the buckets of any lower scale ([OpenTelemetry metrics data model](https://opentelemetry.io/docs/specs/otel/metrics/data-model/)). That "perfect subsetting" is the same nesting idea as EulerSketch's accuracy ladder, where each level's buckets split the level below in two. An OpenTelemetry data point also carries count, sum, min and max beside the buckets. It has no sum of squares. OpenTelemetry defines a data model and wire protocol for metrics. EulerSketch defines a storage format and query rules for analytics engines.

### Apache DataSketches

DataSketches provides the KLL and REQ quantile sketches, among many others. KLL bounds the error in rank ([KLL sketch](https://datasketches.apache.org/docs/KLL/KLLSketch.html)). REQ gives an error relative to the rank, with high accuracy at one end of the rank range ([REQ sketch](https://datasketches.apache.org/docs/REQ/ReqSketch.html)). Both are the right tools when the rank is what must be accurate. DataSketches also shows the value of one library shared by several engines, which is the model EulerSketch follows with a byte format instead of a shared library.

### t-digest

t-digest, by Ted Dunning, clusters values into centroids that are small near the tails, and is usually very accurate at extreme quantiles ([Computing Extremely Accurate Quantiles Using t-Digests](https://arxiv.org/pdf/1902.04023)). It has no proven error bound, and its results depend on the order of insertions and merges.

## Statistics from stored summaries

These systems are the precedent for keeping moments in plain columns and for running tests in SQL.

- **Timescale Toolkit's `stats_agg`** is a mergeable summary of moments: mean, variance and more, kept apart from its percentile sketches ([timescaledb-toolkit `stats_agg`](https://github.com/timescale/timescaledb-toolkit/blob/main/docs/stats_agg.md)).
- **OpenTelemetry and Prometheus histograms** carry a count and a sum beside the buckets ([OpenTelemetry metrics data model](https://opentelemetry.io/docs/specs/otel/metrics/data-model/), [Prometheus metric types](https://prometheus.io/docs/concepts/metric_types/#histogram)).
- **GrowthBook** computes A/B statistics from sums, sums of squares and sums of cross products ([GrowthBook: aggregating data](https://docs.growthbook.io/statistics/aggregation)).
- **ClickHouse** has statistical tests as SQL aggregates over raw rows, including `mannWhitneyUTest` ([ClickHouse `mannWhitneyUTest`](https://clickhouse.com/docs/sql-reference/aggregate-functions/reference/mannwhitneyutest)).
- **LinkedIn and Spotify** have described quantile metrics in A/B testing at scale, from mergeable histograms and from order statistics ([Liu and others, Large-Scale Online Experimentation with Quantile Metrics](https://arxiv.org/abs/1903.08762); [Spotify: Comparing quantiles at scale in online A/B testing](https://engineering.atspotify.com/2022/3/comparing-quantiles-at-scale-in-online-a-b-testing)).
- **The moments sketch** makes the reverse trade: it stores moments, from which quantiles are estimated without a guarantee on the value ([Gan and others, Moment-Based Quantile Sketches for Efficient High Cardinality Aggregation Queries](https://arxiv.org/abs/1803.01969)).

Two-sample tests on stored sketches have one precedent we know of: the Apache DataSketches library has a Kolmogorov-Smirnov test on two KLL or classic quantile sketches, which answers whether to reject at a chosen p-value and does not return the p-value ([DataSketches `KolmogorovSmirnov`](https://apache.github.io/datasketches-java/main/org/apache/datasketches/quantilescommon/KolmogorovSmirnov.html)). It is a library call, not a SQL function in Spark, Trino or PostgreSQL. Eck, Kabakci-Zorlu and Ba run the same test in Spark from the points `approxQuantile` returns ([Two-sample KS test with approxQuantile in Apache Spark](https://arxiv.org/abs/2312.09380)).

We haven't found a system that derives a guaranteed variance from a quantile sketch, or one that runs a Mann-Whitney or threshold test on stored sketches. Both statements describe what we found in the sources above and in a search on 2026-12-14, not a proof that none exists.

## Shared numerics

- **fdlibm 5.3,** the "Freely Distributable LIBM" from Sun Microsystems, is the source of the `log`, `exp` and `erfc` every implementation ports. Java's `StrictMath` is defined by it, which is why the Java reference can use `StrictMath.log` and `StrictMath.exp` directly.
- **Error-free summation** (Shewchuk's algorithm, the one behind Python's `math.fsum`) is used by the benchmark to compute exact ground-truth sums. The libraries themselves form sums in exact whole-number arithmetic.
