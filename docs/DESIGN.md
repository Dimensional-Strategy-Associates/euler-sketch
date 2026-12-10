# Design goals and rationale

Why EulerSketch works the way it does: its goals, each significant decision with the problem it solves, the evidence, the alternatives that were turned down and its status. The specification says what the format and functions do. This document says why. It explains decisions and never changes them: where the two differ, the specification is right.

**Read this when** you want to check the reasoning behind a behaviour before relying on it, or before proposing to change it.

**Applies to:** EulerSketch 0.1.0 (in development, not yet released).

- **Up:** [Documentation index (README)](../README.md#documentation)
- **Related:** [How it works underneath](usage/how-it-works.md) · [Comparison with alternatives](usage/comparison.md) · [Contributing](../CONTRIBUTING.md)
- **Deeper:** [Research notes: the math behind the decisions](design/research-notes.md) · [Prior art](design/prior-art.md) · [Specification](SPEC.md) · [Benchmark results](../benchmarks/RESULTS.md)

**Where the evidence comes from.** Figures marked "benchmark" are from this repository's public benchmark and link to its results. Figures marked "design benchmark" are from the format benchmark run while the byte format was designed, in November 2026 with Datadog's Go library, as the [specification's decision table](SPEC.md#design-decisions) records them. They compare encodings that were not adopted, and the public benchmark does not reproduce them.

## Vision

I built EulerSketch because the number people read off a dashboard with an approximate percentile is a value. Most people see that value and think of the approximation error in terms of that value; not its rank. "The p99 is 2,000 ms, within 1%" is a statement I can act on. "The value at some rank within 1% of the 99th" is not - especially when the tail is long.

The idea is not mine. DDSketch showed that log-spaced buckets give a relative error on the value with exact merges. What was missing was a common format: one compact set of bytes that every engine and every language reads and writes identically, so that a summary built in one system is useful in the next.

I chose constraints that fit real workloads over mathematical generality. The cap on the scaling factor and the 56-bit count limit are practical limits, set once, so that the format can stay small and simple.

Equal data should give equal bytes, in every engine and in every merge order. That rule decides many small questions, from the logarithm to how a decimal becomes a double.

My focus for this sketch is to do well what it can clearly guarantee. What it cannot guarantee (such as a tight limit on rank error) should be avoided. This is why we do not include methods to test on means but we do include methods to perform Mann-Whitney tests. Testing on means is far easier to do on a dataset by aggregating two additional columns that can live next to an EulerSketch rather than inside it (sum and sum of squares of the metric).

## Goals and non-goals

**Goals**

- A guaranteed relative error on the value of every quantile, chosen when the sketch is built.
- Small on disk, for tables holding millions of stored sketches.
- Exact, associative merges: partial sketches from any partitioning combine into the same result.
- One byte format that every engine and language reads and writes identically, in a plain binary column.
- Everything the sketch reports is either certain, or an estimate with a stated bound.

**Non-goals**

- Fractional weights, and counts above 2⁵⁶ − 1 in one bucket.
- Bounded memory by collapsing buckets.
- Reading or writing DDSketch's own formats.
- A tight single-number rank. Rank-error sketches such as KLL do that.
- Exact sums, minima and maxima, standard deviations, and tests on means. Plain columns do those.

These are the specification's [goals and non-goals](SPEC.md#overview), with the later function decisions added.

## Decisions

Each entry has the same shape: the decision, the problem, the evidence, the alternatives and the status. "Decided" means it is part of version 1.

### Bucket mapping and the accuracy guarantee

- **Decision:** DDSketch's logarithmic mapping, unchanged. A value v goes to bucket floor(s × ln v), and a bucket reports the point at equal relative distance from both edges.
- **Problem:** equal-width buckets cannot promise a relative error. They are coarse next to small values and needlessly fine next to large ones.
- **Evidence:** the math is two lines, in [How it works (spec)](SPEC.md#how-it-works). The benchmark checked 40,652 quantile estimates across every dataset, level and size, and none were outside the guarantee ([accuracy results](../benchmarks/RESULTS.md#accuracy-of-quantiles)).
- **Alternatives:** rank-error sketches (KLL, q-digest, Greenwald-Khanna) bound the wrong quantity for long-tailed values. t-digest has no proven bound. See [Comparison with alternatives](usage/comparison.md).
- **Status:** decided.

### The accuracy ladder and the constant 3.125

- **Decision:** the format stores a whole-number scaling factor m, with s = 3.125 × m. Users choose an accuracy level L from 1 to 16, meaning m = 2^(L − 1). Level 5 is the default.
- **Problem:** sketches built at different accuracies must still merge, and users need a setting that is hard to get wrong.
- **Evidence:** a whole-number factor lets a sketch merge with any sketch whose factor divides its own. Powers of two form a chain in which every pair divides, so any two levels merge. The constant 3.125 is exact in binary and puts 1% at m = 16, so every power of two from 1 (about 16%) to 32,768 (about 0.0005%) is a usable level. As a varint, m takes one byte at every level from 1 to 7 (about 16% to about 0.25%).
- **Alternatives:** storing the accuracy as a double would give different bucket edges on any engine that computed γ slightly differently. Asking users for m directly invites confusing level 16 with factor 16, which is why no SQL function takes m.
- **Status:** decided. See [Accuracy vocabulary (spec)](SPEC.md#accuracy-vocabulary).

### The cap on the scaling factor

- **Decision:** m is from 1 to 32,768.
- **Problem:** a limit must be fixed once, because raising it later would make version 1 readers reject new sketches.
- **Evidence:** the mapping works up to about m = 920,000 before indexes overflow 32 bits. Each level past the cap would need about half a million to a million buckets per decade of values, more than exact methods cost, and few measurements carry six significant digits.
- **Alternatives:** no cap, with 64-bit indexes: a larger format for accuracies nobody can use.
- **Status:** decided. A practical limit, not a mathematical one.

### Whole-number counts, bit-packed in blocks of 16

- **Decision:** counts are unsigned whole numbers, bit-packed in blocks of 16 with one width byte per block.
- **Problem:** DDSketch's encodings store counts as doubles or varints, which dominates the size of a small sketch.
- **Evidence:** benchmark: at level 5 and 10 million values, averaged over 54 datasets, a sketch took 721 bytes, against 1,358 for DDSketch's compact encoding, the smaller of its two ([size results](../benchmarks/RESULTS.md#size)). Design benchmark: plain varints took 1,050 bytes where bit-packing took 704, and blocks of 8, 32, 64, 128 and 256 were all larger than blocks of 16.
- **Alternatives:** doubles (8 bytes per bucket), varints, other block sizes.
- **Status:** decided.

### Dense or sparse layout per store

- **Decision:** each store is written densely or sparsely, whichever is smaller, flagged in the header.
- **Problem:** smooth data fills every bucket in a range, and data on a few distinct values fills almost none.
- **Evidence:** design benchmark: for columns of small integers, sparse took 39% of dense at 1% accuracy. The flag uses spare header bits and costs no bytes. In the public benchmark the few-valued datasets stay small at every size ([size by dataset](../benchmarks/RESULTS.md#size)).
- **Alternatives:** one layout only. Either choice is far from the best for one kind of data.
- **Status:** decided.

### The 56-bit count limit

- **Decision:** a bucket holds at most 2⁵⁶ − 1 values, with no escape encoding.
- **Problem:** the bit-packer needs a maximum width.
- **Evidence:** 2⁵⁶ is about 72 quadrillion values in one bucket.
- **Alternatives:** widths up to 64 bits. Widths 57 to 63 are reserved so a later version can add them.
- **Status:** decided.

### No outlier coding

- **Decision:** no patched frame-of-reference (PFOR) coding of counts.
- **Problem:** one large count in a block forces a wide bit width on all 16.
- **Evidence:** design benchmark: PFOR was 0% to 6% smaller on average at 1% accuracy, 24% smaller on price points and 14% larger on small integers, for a much larger specification.
- **Alternatives:** PFOR. A store code is reserved for a third layout.
- **Status:** decided for version 1.

### No magic byte, lenient readers, canonical writers

- **Decision:** a sketch starts with a version byte, not a magic number. Readers accept well-formed non-canonical bytes. Writers produce exactly one encoding.
- **Problem:** stray bytes must be rejected, other implementations must stay readable, and equal sketches should have equal bytes.
- **Evidence:** the version byte and the strict reject rules already refuse stray data. Canonical writing is what makes byte comparison of sketches meaningful.
- **Alternatives:** a magic prefix costs bytes in every sketch of a table of millions. Strict readers would reject a valid sketch over a harmless encoding choice.
- **Status:** decided. See [Decoding (spec)](SPEC.md#decoding-merging-and-queries).

### Numeric conversion in the library

- **Decision:** whole numbers and decimals become doubles through the library's own conversion, the exact value rounded once to nearest, ties to even. Connectors never use an engine's cast.
- **Problem:** engines round large integers and decimals differently, and a one-bit difference can move a value to the next bucket.
- **Evidence:** the rule is deterministic, and the conformance suite's conversion cases pin it bit for bit.
- **Alternatives:** trusting each engine's cast, which would give different bytes for the same column in different engines.
- **Status:** decided. See [Numeric inputs (spec)](SPEC.md#numeric-inputs).

### One text form

- **Decision:** a sketch's text form is its canonical bytes in standard Base64 with padding, on one line.
- **Problem:** people copy sketches between engines, logs and tickets.
- **Evidence:** every platform has Base64 built in, and it is a third shorter than hex.
- **Alternatives:** hex, or several accepted forms.
- **Status:** decided.

### fdlibm math everywhere

- **Decision:** every implementation uses fdlibm 5.3's `log`, `exp` and `erfc`: `StrictMath` in Java, and a line-for-line port elsewhere and for `erfc`.
- **Problem:** platform math libraries can differ in the last bit, which can put a value on a bucket edge into different buckets in different engines.
- **Evidence:** design benchmark: `StrictMath.log` cost about 1 ns more per value than `Math.log` on JDK 21, and over 50 million values the two differed in the last bit 0.45% of the time. Every port passes the same raw `log`, `exp` and `erfc` vectors in the conformance suite.
- **Alternatives:** the platform logarithm, with no guarantee of agreement. A fast logarithm with an exact recheck near bucket edges was slower in the design benchmark.
- **Status:** decided.

### No summary values in the sketch

- **Decision:** a sketch stores no exact minimum, maximum, sum or other moment.
- **Problem:** an exact sum in the sketch would break "equal data gives equal bytes".
- **Evidence:** a floating-point sum depends on the order of additions, so the same data merged in a different order would encode differently. An exact whole-number sum would avoid that but would make a small sketch several times larger and slow every add. Plain SUM, MIN and MAX columns are exact, cost 8 bytes each and are understood by storage statistics.
- **Alternatives:** summary fields in the header.
- **Status:** decided, and not planned for a later version.

### Certain bounds, and no single-number rank

- **Decision:** the rank of a value and the count between two thresholds are returned as a lower and an upper bound that are certain. There is no function that returns one number for a rank.
- **Problem:** a value-error sketch cannot bound rank error, but its counts are exact.
- **Evidence:** every value in a bucket below the threshold's bucket is certainly below the threshold. Only the threshold's own bucket is undecided, so the truth lies between the count without it and the count with it. The benchmark reports the width of that gap by dataset and level, and it varies from near zero to the whole share of a repeated value ([rank results](../benchmarks/RESULTS.md#rank-error-and-rank-bound-width)).
- **Alternatives:** a single interpolated rank would look precise and carry an error that depends on the data in a way the function could not report.
- **Status:** decided.

### Sums, means and statistics in exact arithmetic, rounded once

- **Decision:** the sum, the mean, every bound and every test statistic is formed as an exact number from whole-number counts and rounded once.
- **Problem:** a result accumulated in doubles depends on the order of operations, so two implementations would disagree in the last bits.
- **Evidence:** there is only one correctly rounded answer, so every implementation returns the same double. In the benchmark the true sum or mean was inside the reported bounds in 14,048 of 14,048 checks ([sum and mean results](../benchmarks/RESULTS.md#sum-and-mean)).
- **Alternatives:** double accumulation with a fixed order, which is fragile and still not exact.
- **Status:** decided.

### No standard-deviation function

- **Decision:** there is no standard-deviation or variance function.
- **Problem:** people expect one next to a mean.
- **Evidence:** from bucket counts, the error of a standard deviation is bounded only by α times the root mean square of the values, which is no fixed share of the standard deviation itself, and no method that uses only the buckets can do better. In the benchmark, the bucket-only standard deviation of `normal_100_1` was off by 15.2% at level 5 and 0.27% at level 8 ([standard deviation results](../benchmarks/RESULTS.md#standard-deviation-from-buckets)). The derivation is in the [research notes](design/research-notes.md#standard-deviation-from-buckets).
- **Alternatives:** a function with no usable guarantee. A function that returns certain bounds is possible and is listed under Future work.
- **Status:** decided for now. May be added later, with bounds.

### Tests on means are left to plain columns

- **Decision:** EulerSketch has no t-test. Anyone who needs one keeps count, sum and sum-of-squares columns beside the sketch.
- **Problem:** most A/B analyses compare means.
- **Evidence:** the difference of two means read from sketches can be off by α times the sum of the two arms' mean absolute values, about 2% of the mean at level 5, which is the size of many real effects. Three plain columns give the exact mean, variance and Welch statistic, and they merge with SUM. The derivation is in the [research notes](design/research-notes.md#a-difference-of-means-is-blurry-at-sketch-accuracy).
- **Alternatives:** moments inside the sketch (see "No summary values in the sketch").
- **Status:** decided. Ratio metrics and variance reduction serve tests on means and are outside EulerSketch for the same reason.

### Two tests shipped: Mann-Whitney and the threshold test

- **Decision:** the first release has two two-sample tests, `euler_sketch_ab_mann_whitney` and `euler_sketch_ab_threshold_test`.
- **Problem:** comparing two groups from stored sketches, without raw rows.
- **Evidence:** bucketing is one fixed rule applied to both groups, so identical distributions give identical bucket-count distributions, and a test on the counts keeps its false-positive rate. Pairs in different buckets are ordered with certainty, and counts on each side of a bucket edge are exact. In the benchmark, with identical arms the Mann-Whitney test rejected at 4.47% on sketches against 4.47% on raw values, at a nominal 5% ([two-sample test results](../benchmarks/RESULTS.md#two-sample-tests)). The reasoning is in the [research notes](design/research-notes.md#why-rank-based-tests-survive-bucketing).
- **Alternatives:** Kolmogorov-Smirnov and confidence intervals for quantiles are also valid on buckets and are future work.
- **Status:** decided for the two tests. The others are future work.

### No minimum sample size

- **Decision:** the tests return a p-value whenever it is defined. No minimum number of values is enforced.
- **Problem:** the p-values are large-sample normal approximations.
- **Evidence:** the usual minimums, such as 20 values per group or an expected count of 5 per cell, are conventions, not mathematical boundaries. A hard limit would return NULL for data on one side of an arbitrary line. `euler_sketch_count` tells a caller how much data stands behind a p-value.
- **Alternatives:** returning NULL below a threshold.
- **Status:** decided.

### One value per user or one per event is the user's choice

- **Decision:** a sketch holds whatever rows it was built from, and the functions do not ask what a row is.
- **Problem:** a p-value assumes independent values. Events from one user are not independent.
- **Evidence:** benchmark: on the clustered-events pair with identical arms, Mann-Whitney at a nominal 5% rejected 50.9% of the time on one value per event and 4.9% on one value per user ([two-sample test results](../benchmarks/RESULTS.md#two-sample-tests)). The sketch cannot know which it holds, so the docs give worked examples of both.
- **Alternatives:** none in the format. A sketch has no notion of a user.
- **Status:** decided.

### Name and license

- **Decision:** EulerSketch, with `euler_sketch_` functions, under Apache 2.0.
- **Evidence:** the prefix follows Spark's `hll_sketch_` functions. Apache 2.0 matches Spark, Trino, Iceberg and DataSketches and includes a patent grant.
- **Status:** decided.

## Future work

What has been considered and deferred, and what would need to be true to take each up. None is designed yet. The specification's list is under [Future work (spec)](SPEC.md#future-work).

| Item | What it would answer | What it needs |
| --- | --- | --- |
| Kolmogorov-Smirnov test | Whether two sketches differ anywhere in their distributions | The gap at every bucket edge is exact, so the test is valid and conservative. It needs a specified, portable p-value computation |
| Confidence interval for a quantile | A range for a quantile, or for a difference of two | Ranks are exact and each end is within α. It needs a rule for the order-statistic interval. Until then, see [Standard errors from replicate sketches](patterns/replicate-standard-errors.md) |
| Standard deviation with bounds | A standard deviation that says how wrong it can be | Certain lower and upper bounds are computable from the buckets. It should ship only with them |
| Coarsening, bucket export, trimmed mean | Shrinking old sketches, plotting, robust means | Each fits the format as it is |
| BigQuery | The same functions over BYTES | The Rust port compiled to WebAssembly inside JavaScript aggregates, passing the engine suite |
