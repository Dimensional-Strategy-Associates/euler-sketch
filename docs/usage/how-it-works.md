# How it works underneath

A sketch is a histogram whose buckets are evenly spaced on a logarithmic scale. Each bucket holds an exact count, and a quantile query returns the middle of the bucket that holds the true quantile, which is why the answer is within a fixed relative error. This page walks through the machinery in plain terms and links each point to the section of the specification that defines it.

**Read this when** you want to understand why EulerSketch behaves as it does, before trusting it, debugging it or contributing to it.

**Applies to:** EulerSketch 0.1.0 (in development, not yet released), format version 1.

- **Up:** [Usage guide](../USAGE.md)
- **Related:** [Limits and gotchas](limits.md) · [Storing sketches](storing-sketches.md) · [Comparison with alternatives](comparison.md)
- **Deeper:** [Specification](../SPEC.md) · [Conformance suite](../CONFORMANCE.md) · [Design goals and rationale](../DESIGN.md)

This page is a map into the specification, not a second copy of it. Where the two differ, the specification is right.

## A value maps to a bucket by its logarithm

A positive value v goes into bucket i = floor(s × ln v), where s sets the bucket width. Every bucket's upper edge is the same ratio γ above its lower edge, so buckets are narrow for small values and wide for large ones, always in proportion. At accuracy level 5, γ is about 1.02: each bucket is about 2% wide.

A bucket reports one value for everything in it: the point that is the same relative distance from both edges. No value in the bucket is more than α away from that point, relative to the value itself. That α is the sketch's accuracy, about 1% at level 5.

- Negative values go into a second, mirrored set of buckets, keyed on |v|.
- Zero, and anything closer to zero than the smallest normal double times γ, goes into one zero count.
- NaN and infinite values are skipped.

The bucket mapping is DDSketch's. Defined in: [How it works (spec)](../SPEC.md#how-it-works) and [Index mapping (spec)](../SPEC.md#index-mapping).

This example shows the mapping at work: three values, the bucket value each one is reported as, and the bucket's edges. Every true value lies between its `value_lower` and `value_upper`.

```sql spark
SELECT v AS true_value, t.value AS reported_as, t.value_lower, t.value_upper
FROM (
  SELECT v, euler_sketch_quantile_with_bounds(euler_sketch_agg(v), 0.5) AS t
  FROM (VALUES (0.42D), (100D), (83250D)) AS data(v)
  GROUP BY v
) AS x
ORDER BY v;
```

```text
true_value | reported_as | value_lower | value_upper
0.42 | 0.418931 | 0.414783 | 0.423162
100 | 100.479 | 99.4843 | 101.494
83250 | 83278.9 | 82454.3 | 84120
```

## A quantile query walks the counts

To answer quantile q over N values, the sketch walks its buckets in value order, negative buckets first, then the zero count, then positive buckets, adding up counts until it reaches rank q × (N − 1). It returns that bucket's value. The counts are exact, so that bucket really does hold the true quantile, and the returned value is within α of it.

Defined in: [Decoding, merging and queries (spec)](../SPEC.md#decoding-merging-and-queries).

## The accuracy ladder: sixteen levels

The byte format stores a whole-number scaling factor m, with s = 3.125 × m. Users never set m. They choose an **accuracy level** L from 1 to 16, which means m = 2^(L − 1). Level 5 is m = 16, s = 50, about 1%, and each level up halves the bucket width and the relative error.

**An accuracy level is not a scaling factor.** Level 16 is the finest level, about 0.0005%. The scaling factor 16 is level 5.

Because every level's factor divides the next one's, the buckets of a finer level nest exactly inside the buckets of a coarser one. That is what lets any two levels merge.

Defined in: [Accuracy vocabulary (spec)](../SPEC.md#accuracy-vocabulary), with the table of all sixteen levels.

## Merging adds counts

Two sketches at the same level have the same bucket edges, so merging adds their counts bucket by bucket. The result is exactly the sketch that all the values together would have built, whatever the order of merges and however the data was split. That is why a cluster can sketch partitions in parallel, and why daily sketches roll up into months.

When the levels differ, each bucket of the finer sketch is first folded into the coarser bucket that contains it, and the result has the coarser level.

Subtraction is the inverse: it removes one sketch's counts from another's, and fails if any count would go below zero.

Defined in: [Decoding, merging and queries (spec)](../SPEC.md#decoding-merging-and-queries) and [Subtraction (spec)](../SPEC.md#bounds-sums-and-subtraction).

## How buckets are stored

A sketch's bytes are a short header and up to two stores, one for positive values and one for negative values.

- **Header:** a version byte, a flags byte, the scaling factor as a varint, and the zero count if there is one. At level 5 the header is 3 bytes.
- **Counts are whole numbers,** bit-packed in blocks of 16 with one width byte per block, so a block of small counts takes few bits per count.
- **Each store is dense or sparse,** whichever is smaller. Dense lists a count for every bucket in a range. Sparse lists only the non-empty buckets with the gaps between them. Smooth data is usually dense, and data on a few distinct values is sparse.
- **Writers produce one canonical encoding.** Equal sketches have equal bytes, so sketches can be compared, deduplicated and hashed as bytes.

Defined in: [Binary layout (spec)](../SPEC.md#binary-layout), [Store layouts (spec)](../SPEC.md#store-layouts), [Block bit-packing (spec)](../SPEC.md#block-bit-packing) and [Encoding (spec)](../SPEC.md#encoding). A byte-by-byte example is under [Worked example (spec)](../SPEC.md#worked-example). Measured sizes are in the [benchmark results](../../benchmarks/RESULTS.md#size).

The text form of a sketch is its bytes in standard Base64 on one line. Defined in: [Text form (spec)](../SPEC.md#text-form).

## Why every implementation gives identical bytes

A value on a bucket edge must land in the same bucket everywhere, or two engines would write different bytes for the same data. Three rules make that hold:

- **One logarithm.** Every implementation uses the same algorithm for `log` and `exp`, fdlibm 5.3's: `StrictMath` in Java and a line-for-line port in Rust and Python. Platform math libraries can differ in the last bit, so none is used.
- **One number conversion.** Whole numbers and decimals are converted to doubles by the library, as the exact value rounded once, never by an engine's cast. Engines round differently.
- **Exact steps.** The specification lists the floating-point operations in order, with no fused multiply-add.

A port is compliant only when it passes the shared conformance suite in both directions: it reads the reference bytes and writes the same bytes back. The engine plugins also run a shared suite of SQL cases.

Defined in: [Index mapping, exact steps (spec)](../SPEC.md#index-mapping), [Numeric inputs (spec)](../SPEC.md#numeric-inputs), [Repository and implementations (spec)](../SPEC.md#repository-and-implementations), [Runner contract (conformance)](../CONFORMANCE.md#runner-contract) and [Engine suite (conformance)](../CONFORMANCE.md#engine-suite).

## Beyond quantiles: what exact counts allow

Because bucket counts are exact, a sketch knows for certain how many values lie in each bucket. Everything else follows from that.

- **Rank and count bounds.** The values in buckets wholly below a threshold are certainly below it. Only the threshold's own bucket is undecided. That gives a certain lower and upper bound on a rank or on a count between two thresholds.
- **Sum and mean.** Each bucket's count times its value, added exactly and rounded once. The estimate is within α for values of one sign, and the with-bounds forms use the bucket edges to return a range that always contains the truth.
- **Two-sample tests.** A pair of values in different buckets is ordered with certainty, which is what the Mann-Whitney test needs. Counts on each side of a bucket edge are exact, which is what the threshold test needs. Statistics are formed in exact whole-number arithmetic and rounded once, so every implementation returns the same p-value to the last bit.

Defined in: [Bounds, sums and subtraction (spec)](../SPEC.md#bounds-sums-and-subtraction) and [Two-sample tests (spec)](../SPEC.md#two-sample-tests).

## What the sketch deliberately does not do

Each of these was left out on purpose. The reasoning and the math are in [Design goals and rationale](../DESIGN.md).

- **No standard deviation.** From buckets, its error has no fixed relative bound. Keep count, sum and sum-of-squares columns.
- **No test on means.** The sketch's mean is only within α, which is the size of many real effects. Run a t-test from count, sum and sum-of-squares columns.
- **No exact minimum, maximum or sum.** Quantiles 0 and 1 and `euler_sketch_sum` are estimates within α. Keep `min()`, `max()` and `sum()` columns.
- **No single-number rank.** Rank bounds are certain but can be wide. For a tight rank, use a rank-error sketch such as KLL.
- **No fractional weights.** Counts are whole numbers.
- **No bounded memory by collapsing buckets.** The number of buckets is capped by the range of doubles instead.
