# Patterns: recipes for common uses

Each page is one complete recipe: the problem, the table design, the build query, the read query and what to watch out for. Every query on these pages is run by the repository's tests, and the results shown are the real output.

**Read this when** you know what you want to do and need a worked example to copy.

**Applies to:** EulerSketch 0.1.0 (in development, not yet released). The recipes are written in Spark SQL. The same twenty-two functions exist in Trino and PostgreSQL, and [the function reference](../usage/functions.md) lists the few syntax differences.

- **Up:** [Usage guide](../USAGE.md)
- **Related:** [Quick start in each engine and library](../usage/quick-start.md) · [Limits and gotchas](../usage/limits.md)
- **Deeper:** [Function reference](../usage/functions.md) · [Specification](../SPEC.md)

## The patterns

| Pattern | What it answers |
| --- | --- |
| [Latency and SLO percentiles at scale](latency-slo-percentiles.md) | How to keep p50, p95 and p99 per service per hour and roll them up to days and months, and why averaging stored p99s is wrong |
| [Medians in pre-aggregated tables and cubes](medians-in-aggregate-tables.md) | How a sketch column lets an aggregate table serve the median of any slice |
| [Write in one engine, read in another](cross-engine.md) | How Spark, Trino, PostgreSQL and Python read the same stored sketches with identical results |
| [Skewed business metrics](skewed-business-metrics.md) | How to report medians and upper percentiles of order values, prices and payouts, with exact totals beside them |
| [Engagement and session metrics](engagement-metrics.md) | How to slice session length and similar metrics by device, region and version from one table of sketches |
| [ML features and drift monitoring](ml-features-and-drift.md) | How to maintain percentile features per entity and detect a shifted distribution |
| [Data-quality monitoring](data-quality-monitoring.md) | How to profile a column per partition and alert when its quantiles move |
| [Keeping distributions after raw data expires](retention.md) | How sketches answer distribution questions after retention deletes the rows, and why a sketch is not anonymous |
| [A/B experiments from stored sketches](ab-tests.md) | How to run the Mann-Whitney and threshold tests on stored sketches, what each asks, and where tests on means belong |
| [Standard errors from replicate sketches](replicate-standard-errors.md) | How to get a standard error for a median or any other statistic from K hash-split sketches |
| [Rolling windows with subtraction](rolling-windows.md) | How to move a trailing window forward by one merge and one subtraction |
| [SLO compliance from count bounds](slo-compliance.md) | How to bound the share of requests over a latency target with certainty |
| [Replacing approx_percentile](replacing-approx-percentile.md) | How to switch a query to a value-error guarantee with a one-line change |
| [For AI agents answering distribution questions](ai-agents.md) | What an agent should check, build and report when asked for percentiles over a large table |

## Rules every recipe repeats

- **Store sketches, not percentiles.** A stored percentile cannot be merged. A stored sketch can.
- **An accuracy level is a whole number from 1 to 16, and it is not the scaling factor m.** Level 5, about 1%, is the default. Each level up halves the relative error.
- **One level per column.** Sketches at different levels merge at the coarser level.
- **Pass integer and decimal columns as they are.** Do not cast them to double.
- **q is a fraction from 0 to 1,** never a percentage.
