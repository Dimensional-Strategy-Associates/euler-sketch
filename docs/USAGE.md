# EulerSketch usage guide

EulerSketch is a quantile sketch: a small, mergeable summary of a numeric column that answers median and percentile queries with a guaranteed **relative error on the returned value**. At the default accuracy level, a reported p99 of 2,000 ms means the true p99 is within 1% of 2,000 ms. It exists so that percentiles can be stored and added up like sums: build sketches once, keep them in an ordinary binary column, and merge them later into any window or slice. One byte format is shared by every implementation, so a sketch written by Spark is read by Trino, PostgreSQL, Java, Rust and Python with identical results.

**Read this when** you need to decide whether EulerSketch fits a problem, or need the shortest route to the page that tells you how to use it.

**Applies to:** EulerSketch 0.1.0, which is in development and not yet released. Supported: Spark 3.5 to 4.3, Trino 467 to 484, PostgreSQL 15 to 19, Java 8 or later, Rust 1.85 or later, Python 3.9 or later. BigQuery is not supported, and is listed under [Future work (design)](DESIGN.md#future-work).

- **Up:** [Repository README](../README.md)
- **Related:** [Quick start in each engine and library](usage/quick-start.md) · [Patterns: recipes for common uses](patterns/README.md) · [Comparison with alternatives](usage/comparison.md)
- **Deeper:** [Function reference](usage/functions.md) · [How it works underneath](usage/how-it-works.md) · [Specification](SPEC.md) · [Benchmark results](../benchmarks/RESULTS.md)

## When to use EulerSketch

Use it when most of these hold:

- The question is about quantiles of a numeric column: the median, p90, p99 and so on.
- The data is large enough that an exact percentile is slow or costly, or it arrives over time and will be summarized again later.
- An error relative to the value is the right kind of error, such as "within 1% of the true p99 latency".
- The summary should be **stored and merged later**: daily into monthly, partitions into totals, the rows of a cube into any slice.
- More than one engine or language needs to read the same stored summaries.
- Two groups need comparing from stored sketches rather than raw rows, such as the arms of an A/B experiment.
- A sliding window over stored sketches should be cheap to move: add the newest period's sketch and subtract the oldest with `euler_sketch_subtract`, instead of merging the whole window again. See [Rolling windows with subtraction](patterns/rolling-windows.md).
- A query uses `approx_percentile` today and should get a guarantee on the value instead. `euler_approx_percentile` and `euler_approx_percentiles` are one-call replacements. Switch to `euler_sketch_agg` as soon as the result should be stored or merged.

## When to use something else

- **You need the exact answer,** for billing, reconciliation or compliance. Use the engine's exact percentile (`percentile`, `percentile_cont`).
- **The data is small.** If the exact percentile is cheap, use it.
- **You need a single, tight rank,** such as "exactly what share of requests finished under 200 ms". EulerSketch gives certain bounds on a rank (`euler_sketch_rank_bounds`) and on a count between thresholds (`euler_sketch_count_between_bounds`), but no single number, and the width of the bounds depends on the data. Use a rank-error sketch such as KLL, or an exact count column.
- **You need a t-test on means, a standard deviation, ratio metrics or variance reduction such as CUPED.** Keep count, sum and sum-of-squares columns, plus cross-product columns for ratio metrics, and use standard tools. EulerSketch does not cover these. Kolmogorov-Smirnov tests and confidence intervals for quantiles are future work.
- **You need an exact sum or mean.** `euler_sketch_sum` and `euler_sketch_mean` are estimates within the accuracy. Keep ordinary SUM and COUNT columns beside the sketch.
- **Relative error is the wrong yardstick.** 1% of an epoch-millisecond timestamp is many days. Sketch durations and amounts, never raw timestamps, IDs or other values whose zero point is arbitrary.
- **Values carry fractional weights.** Counts are whole numbers. The SQL aggregates count each row once.
- **You need the exact minimum or maximum.** Quantiles 0 and 1 are estimates within the accuracy. Use `min()` and `max()` beside the sketch.
- **The column is categorical or has few distinct values.** Count the values exactly.

## Choosing an accuracy level

Every sketch is built at an **accuracy level**, a whole number from 1 to 16. Each level up halves the relative error. Level 5, about 1%, is the default.

**An accuracy level is not the scaling factor m** that the byte format stores. `euler_sketch_agg(x, 16)` asks for level 16, about 0.0005%. No SQL function takes or returns m.

The sizes below are measured bytes for one sketch of 10 million values, on two of the benchmark's datasets: a lognormal distribution and a synthetic API-latency mixture with retries and timeouts. See [size results (benchmark)](../benchmarks/RESULTS.md#size).

| Accuracy level | Relative error | `lognormal_4_1` | `api_latency_ms` |
| --- | --- | --- | --- |
| 1 | about 16% | 93 B | 107 B |
| 2 | about 8% | 149 B | 191 B |
| 3 | about 4% | 250 B | 332 B |
| 4 | about 2% | 432 B | 582 B |
| 5 (default) | about 1% | 762 B | 1,012 B |
| 6 | about 0.5% | 1,377 B | 1,783 B |
| 7 | about 0.25% | 2,498 B | 3,197 B |
| 8 | about 0.125% | 4,532 B | 5,761 B |
| 9 | about 0.0625% | 8,195 B | 10,363 B |
| 10 | about 0.031% | 14,765 B | 18,572 B |
| 11 | about 0.016% | 26,426 B | 33,147 B |
| 12 | about 0.0078% | 47,001 B | 58,662 B |
| 13 | about 0.0039% | 83,010 B | 103,062 B |
| 14 | about 0.002% | 145,409 B | 179,015 B |
| 15 | about 0.001% | 252,419 B | 307,518 B |
| 16 | about 0.0005% | 433,019 B | 523,547 B |

- **Size grows by about 1.8 times per level** on this data, because each level doubles the number of buckets.
- **Size depends on the range of the values, not much on their number.** The level-5 `api_latency_ms` sketch is 194 bytes at 1,000 values, 752 bytes at 1 million and 1,248 bytes at 100 million.
- **Rule of thumb:** start at level 5. Go finer only when a specific decision needs it, such as telling apart values less than 2% apart or a drift threshold near 1%.
- **For A/B tests, start at level 8.** If the sketches will be compared with `euler_sketch_ab_mann_whitney`, level 5 is likely too coarse: a difference smaller than a bucket is invisible to the test, and the certain bounds on its probability are about as wide as the test's own sampling noise at 20,000 values per arm and wider beyond that. Level 8 makes both eight times smaller. The math is under [Mann-Whitney: what bucketing changes](design/research-notes.md#mann-whitney-what-bucketing-changes).
- **Use one level per column and record it.** Sketches at different levels merge at the coarser level. See [Storing sketches](usage/storing-sketches.md#record-the-accuracy-level).

## Core ideas in five minutes

- **A sketch is a histogram with exact counts.** Its buckets are evenly spaced on a log scale, each about 2% wide at level 5. A quantile query finds the bucket that holds the true quantile and returns that bucket's middle value. That is the whole guarantee.
- **Stored sketches merge. Stored percentiles do not.** Merging adds bucket counts, and the result is exactly the sketch all the values together would have built, in any order and across any split of the data. The p99 of a month cannot be computed from 30 daily p99s, but it can be read from 30 merged daily sketches.
- **Two levels merge at the coarser level.** The buckets of a finer level nest inside those of a coarser one, so any two levels combine, with the lower level's accuracy.
- **A sketch has one text form:** its bytes as one line of Base64, from `euler_sketch_to_text`. Use it to move a sketch between engines, logs and tickets.
- **Errors and NULLs are strict.** A NULL argument gives NULL. `euler_sketch_agg` over no rows gives NULL, not an empty sketch. Bytes that are not a sketch raise an error and are never treated as NULL. q is a fraction from 0 to 1, and anything else is an error.
- **Exact counts give more than quantiles.** Because the sketch knows for certain how many values are in each bucket, it also gives: certain bounds on the rank of a value and on the count between two thresholds, the sum and mean as estimates with bounds that always contain the truth, subtraction as the inverse of a merge, and two-sample tests for comparing two groups.

## Documentation map

| Page | What it answers |
| --- | --- |
| [Quick start](usage/quick-start.md) | How to get a first result in Spark, Trino, PostgreSQL, Java, Rust and Python |
| [Patterns](patterns/README.md) | Complete recipes: latency percentiles, cubes, cross-engine tables, business and engagement metrics, ML features, data quality, retention, A/B tests, standard errors, rolling windows, SLO compliance, replacing `approx_percentile`, and guidance for AI agents |
| [Function reference](usage/functions.md) | Every SQL function: signature, result fields, NULL behaviour, errors and engine syntax |
| [Storing sketches](usage/storing-sketches.md) | Column types, Parquet and Iceberg, recording the level, and measured sizes |
| [Limits and gotchas](usage/limits.md) | What surprises people, and what to do about each |
| [Comparison with alternatives](usage/comparison.md) | How EulerSketch differs from exact percentiles, `approx_percentile`, KLL, REQ, t-digest and DDSketch |
| [How it works underneath](usage/how-it-works.md) | The machinery in plain terms, each point linked to the specification |
| [Design goals and rationale](DESIGN.md) | Why each decision was made, with its evidence and the alternatives |
| [Specification](SPEC.md) | The byte format, the math and every rule. The source of truth |
| [Benchmark results](../benchmarks/RESULTS.md) | Every measured size, error, bound and speed |
| [Contributing](../CONTRIBUTING.md) | How to change EulerSketch, report a problem or ask a question |
