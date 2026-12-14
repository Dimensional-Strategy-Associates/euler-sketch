# Comparison with alternatives

EulerSketch bounds the error of the **value** a quantile query returns, and its sketches are one byte format that several engines read. Most alternatives bound the error in **rank**, or give no bound, and their stored forms belong to one engine. If you need a tight rank, an exact answer or a tool your engine already ships, one of the alternatives may fit better. This page says which and why.

**Read this when** you are choosing between EulerSketch and the function or sketch you would otherwise reach for.

**Applies to:** EulerSketch 0.1.0 (in development, not yet released). Claims about other tools were checked against their documentation on 2026-12-14, for the versions named in each section. Those tools change, so check the linked pages for your version.

- **Up:** [Usage guide](../USAGE.md)
- **Related:** [When to use something else](../USAGE.md#when-to-use-something-else) · [Replacing approx_percentile](../patterns/replacing-approx-percentile.md) · [SLO compliance from count bounds](../patterns/slo-compliance.md)
- **Deeper:** [Comparison with KLL and t-digest (benchmark)](../../benchmarks/RESULTS.md#comparison-with-kll-and-t-digest) · [Size results (benchmark)](../../benchmarks/RESULTS.md#size) · [Prior art (design)](../design/prior-art.md)

## Rank error and value error

A quantile query asks for the value at a rank, such as the value below which 99% of the data lies. An approximate answer can be wrong in two ways.

- **Rank error:** the answer is the exact value at a slightly wrong rank, say the p98.9 or the p99.1 instead of the p99.
- **Value error:** the answer is a slightly wrong value, say 1,990 ms instead of 2,000 ms.

On data with a long tail the two are very different. Near the top of a latency distribution, values spread out, so a small step in rank can be a large step in value. A sketch with 1% rank error can return a p99.9 that is far from the true one in milliseconds. EulerSketch guarantees the value: at accuracy level 5 the answer is within about 1% of the true quantile's value, at every quantile.

The reverse also holds. EulerSketch does not bound rank error. For "what share of requests were under 200 ms" it gives certain lower and upper bounds whose gap depends on the data, where a rank-error sketch gives one number with a known error.

## What the benchmark measured

On the benchmark's synthetic API-latency dataset (cache hits and misses, a slow tail, retries and timeout spikes), at 1 million values, each sketch was set to the largest size that is at most an EulerSketch's at level 5, and the relative error of the returned value was measured at each quantile. KLL's smallest setting is still larger than the EulerSketch. KLL is randomized, so its figures are medians over five runs and change from one benchmark run to the next.

| Quantile | EulerSketch, level 5 (752 bytes) | KLL, k = 8 (1,124 bytes) | t-digest, compression 137 (750 bytes) |
| --- | --- | --- | --- |
| p50 | 0.87% | 6.9% | 3.5% |
| p99 | 0.35% | 66.7% | 18.7% |
| p99.9 | 0.1% | 96.7% | 0% |

At each library's default setting on the same data (KLL at k = 200 in 5,000 bytes, t-digest at compression 100 in 598 bytes), the error at p99 was 41.5% for KLL and 48.7% for t-digest, against 0.35% for EulerSketch in 752 bytes. The p99 of this dataset lies between its timeout spikes at 1,000 and 5,000 ms, where a small step in rank is a large step in value.

The full tables, with each sketch's rank error beside its value error so the comparison is fair in both directions, and with other datasets and sizes, are under [comparison with KLL and t-digest](../../benchmarks/RESULTS.md#comparison-with-kll-and-t-digest). Rank-error sketches do better on rank, as they are built to.

The benchmark also asks the question the other way round: how large must each library's sketch be to match an EulerSketch's value accuracy at p50, p99 and p99.9? Over the fifteen datasets at 1 million and 10 million values, t-digest matched level 5 at a median 1.7 times the EulerSketch's size, and was smaller in 5 of the 30 cases. KLL matched it in 23 cases, at a median 518 times the size, and not at all in 7. Those settings were found by measuring against the exact answers; neither library promises the same accuracy on other data ([at equal accuracy](../../benchmarks/RESULTS.md#at-equal-accuracy)).

## The alternatives

### Exact percentiles

Spark's `percentile`, and `percentile_cont` and `percentile_disc` in Spark, Trino and PostgreSQL, compute the exact answer. PostgreSQL 19 describes `percentile_cont` as one that "will interpolate between adjacent input items if needed" ([PostgreSQL aggregate functions](https://www.postgresql.org/docs/current/functions-aggregate.html)).

- **Use them when** the answer must be exact or the data is small.
- **What they cost:** they need all the values of a group at once, and their result cannot be stored and merged. The percentile of a month cannot be computed from the percentiles of its days.

### Spark `approx_percentile` and `percentile_approx`

Spark's documentation describes the result as "the smallest value in the ordered col values ... such that no more than percentage of col values is less than the value or equal to that value", with an `accuracy` parameter where "1.0/accuracy is the relative error of the approximation" and a default of 10000 ([Spark 3.5 `approx_percentile`](https://spark.apache.org/docs/3.5.0/api/python/reference/pyspark.sql/api/pyspark.sql.functions.approx_percentile.html)). The error is in rank: Spark's `approxQuantile`, which documents the same Greenwald-Khanna method, states the bound on the rank of the returned value x, for a probability p, an error err and N rows ([Spark 3.5 `approxQuantile`](https://spark.apache.org/docs/3.5.0/api/python/reference/pyspark.sql/api/pyspark.sql.DataFrame.approxQuantile.html)):

```math
\lfloor (p - \mathrm{err}) \cdot N \rfloor \;\le\; \mathrm{rank}(x) \;\le\; \lceil (p + \mathrm{err}) \cdot N \rceil
```

- **Use it when** a rank error is what you want and the result is used once.
- **What it lacks:** it returns a value, not a sketch, so nothing can be stored and merged later.
- **Switching:** see [Replacing approx_percentile](../patterns/replacing-approx-percentile.md). The third argument of `euler_approx_percentile` is an accuracy level from 1 to 16, not Spark's accuracy parameter.

### Trino `approx_percentile`, `qdigest` and `tdigest`

Trino 484 documents `approx_percentile` as returning "the approximate percentile" with no accuracy statement ([Trino aggregate functions](https://trino.io/docs/current/functions/aggregate.html)). Trino has two digest types that can be stored:

- **`qdigest`** is "a data sketch which stores approximate percentile information", can be merged "without losing precision", and converts to and from `VARBINARY`. `qdigest_agg(x, w, accuracy)` takes a "maximum error", which the page does not define as rank or value error ([Trino quantile digest functions](https://trino.io/docs/current/functions/qdigest.html)). The q-digest algorithm bounds the error in rank.
- **`tdigest`** can also be merged and converted to and from `VARBINARY`. Its page gives no error bound ([Trino T-digest functions](https://trino.io/docs/current/functions/tdigest.html)).

- **Use them when** everything stays inside Trino.
- **What they lack:** their stored bytes are Trino's own formats. Spark and PostgreSQL do not read them.

### Apache DataSketches KLL and REQ

- **KLL** bounds the error in normalized rank. Its documentation gives the default K of 200 a normalized rank error of about 1.65% ([DataSketches KLL sketch](https://datasketches.apache.org/docs/KLL/KLLSketch.html)). Spark added KLL functions in 4.1, such as `kll_sketch_agg_double` and `kll_merge_agg_double` ([Spark sketch-based aggregates](https://spark.apache.org/docs/4.2.0/sql-ref-sketch-aggregates.html)). Trino's DataSketches functions read only theta sketches, which count distinct values ([Trino DataSketches functions](https://trino.io/docs/current/functions/datasketches.html)).
- **REQ** is the "Relative Error Quantiles" sketch. **Its relative error is relative to the rank, not to the value.** The documentation says the error is "relative to the requested rank" ([DataSketches REQ sketch](https://datasketches.apache.org/docs/REQ/ReqSketch.html)). It gives very accurate ranks at one end of the distribution. It is not a value-error sketch, despite the similar name.

- **Use KLL when** the rank itself must be tight, such as an SLO written as a share of requests.
- **Use REQ when** you need very accurate ranks in one tail.
- **What they lack for this use:** no bound on the value returned.

### t-digest

t-digest is usually very accurate at the extreme quantiles and has no proven error bound. Its authors write that "a rigorous explanation of the scaling of error with δ is still not available", and that after merging, digests are only weakly ordered, which "makes it difficult to compute rigorous error bounds" ([Dunning, Computing Extremely Accurate Quantiles Using t-Digests](https://arxiv.org/pdf/1902.04023)). The result also depends on the order in which values and digests are combined, so the same data can give different bytes and slightly different answers.

- **Use it when** your system already has it and typical accuracy, without a guarantee, is enough.
- **What it lacks:** a guarantee, and identical results across merge orders.

### DDSketch

DDSketch, from Datadog, is the origin of the bucket mapping EulerSketch uses, and it makes the same promise: a relative error on the value, with exact merges ([Masson, Rim and Lee, DDSketch, PVLDB 2019](https://arxiv.org/abs/1908.10693)). EulerSketch is a different encoding and a wider set of rules around the same idea. It differs in three ways:

- **Size.** In the benchmark, at 1% accuracy and 10 million values, averaged over 54 datasets, an EulerSketch took 721 bytes, against 1,358 for DDSketch's compact encoding, the smaller of its two, written by Datadog's Java library ([size results](../../benchmarks/RESULTS.md#size)).
- **One byte format across engines.** The format, the logarithm and the number conversion are specified to the bit, and every implementation passes one conformance suite, so equal data gives equal bytes in Spark, Trino, PostgreSQL, Java, Rust and Python.
- **An accuracy ladder.** Sixteen levels whose sketches all merge with each other.

DDSketch has things EulerSketch leaves out: collapsing stores that bound memory, and fractional weights. EulerSketch does not read or write DDSketch's formats.

## What EulerSketch adds beyond the guarantee

From the same stored sketch, in SQL in every supported engine:

- **Certain bounds on ranks and counts.** `euler_sketch_rank_bounds` and `euler_sketch_count_between_bounds` return bounds that always contain the truth. Rank-error sketches estimate a rank with an error bound that holds with a stated probability. We haven't found another quantile sketch in these engines that returns bounds that are certain.
- **Approximate sum and mean, with bounds** that always contain the true value.
- **Subtraction,** the inverse of a merge, for rolling windows.
- **Two-sample tests.** A Mann-Whitney test and a threshold test on two stored sketches. ClickHouse has `mannWhitneyUTest` as an aggregate over raw rows ([ClickHouse mannWhitneyUTest](https://clickhouse.com/docs/sql-reference/aggregate-functions/reference/mannwhitneyutest)). The Apache DataSketches library has a Kolmogorov-Smirnov test on two KLL or classic quantile sketches, called from Java or C++, which answers whether to reject at a chosen p-value ([DataSketches `KolmogorovSmirnov`](https://apache.github.io/datasketches-java/main/org/apache/datasketches/quantilescommon/KolmogorovSmirnov.html)). We haven't found a Mann-Whitney or threshold test on stored sketches, or any two-sample test on sketches among the SQL functions of Spark, Trino or PostgreSQL.

## Summary table

Sizes are from the benchmark at 1 million values, for each library's default setting and for EulerSketch at level 5, over the fifteen datasets of the comparison; DDSketch is at the same 1% accuracy, in its compact encoding ([comparison with KLL and t-digest](../../benchmarks/RESULTS.md#comparison-with-kll-and-t-digest), [result files](../../benchmarks/results/rank_comparison)). "n/a" means the tool does not produce a stored summary.

| Tool | What is guaranteed | Can be stored and merged | Same bytes across engines | Typical size |
| --- | --- | --- | --- | --- |
| Exact percentile | The exact answer | No | n/a | n/a |
| Spark `approx_percentile` | Rank error, 1/accuracy | No, it returns a value | n/a | n/a |
| Trino `qdigest` | A "maximum error" in rank | Yes, in Trino | No, Trino's format | Not measured |
| Trino `tdigest`, t-digest | No bound | Yes. Results depend on merge order | No, each system's own format | 582 to 606 bytes |
| DataSketches KLL | Rank error, about 1.65% at the default K | Yes | Where the DataSketches library is used: Spark 4.1 and later, not Trino | 5,000 bytes |
| DataSketches REQ | Error relative to the rank | Yes | Where the DataSketches library is used | Not measured |
| DDSketch | Relative error on the value | Yes | Among Datadog's own libraries | 236 to 3,506 bytes |
| EulerSketch | Relative error on the value, about 1% at level 5 | Yes, exactly, in any order | Yes: Spark, Trino, PostgreSQL, Java, Rust, Python | 147 to 1,823 bytes |
