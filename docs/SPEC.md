# EulerSketch v1 Product Specification

The normative definition of EulerSketch: the byte format, the math, the rules of every query and function, and how the engines behave. It is the source of truth for every implementation in this repository. If code and this document disagree, this document is right.

**Read this when** you are implementing or changing an encoder, decoder, merge or query, or need the exact rule behind a behaviour that the usage docs describe.

**Applies to:** EulerSketch 0.1.0 (in development, not yet released), format version 1. By John Souza, 2026-11-30, last revised 2026-12-09.

- **Up:** [Documentation index (README)](../README.md#documentation)
- **Related:** [Usage guide, for people using EulerSketch rather than implementing it](USAGE.md) · [Design goals and rationale](DESIGN.md)
- **Deeper:** [Conformance suite format](CONFORMANCE.md) · [Public benchmark and its results](../benchmarks/README.md)

## Contents

- [Overview](#overview)
- [Design decisions](#design-decisions)
- [Accuracy vocabulary](#accuracy-vocabulary)
- [Index mapping](#index-mapping)
- [Binary layout](#binary-layout)
- [Store layouts](#store-layouts)
- [Block bit-packing](#block-bit-packing)
- [Encoding](#encoding)
- [Decoding, merging and queries](#decoding-merging-and-queries)
- [Bounds, sums and subtraction](#bounds-sums-and-subtraction)
- [Two-sample tests](#two-sample-tests)
- [Numeric inputs](#numeric-inputs)
- [Text form](#text-form)
- [Worked example](#worked-example)
- [Engine integration](#engine-integration)
- [Repository and implementations](#repository-and-implementations)
- [Out of scope for v1](#out-of-scope-for-v1)
- [Future work](#future-work)
- [Open questions](#open-questions)

## Overview

EulerSketch v1 stores a relative-error quantile sketch as integer bucket counts, bit-packed in blocks of 16, with each store laid out densely or sparsely, whichever is smaller. At 1% accuracy and 10M values a sketch averages about 691 bytes across five smooth distributions, 7.5× smaller than DDSketch's protobuf encoding (5,159 bytes) and 1.9× smaller than its compact encoding (1,334 bytes), as measured by the [public benchmark](../benchmarks/RESULTS.md#size).

The sketch answers quantile queries such as the median with a guaranteed relative error on the returned value: at 1% accuracy, a reported median of 50 means the true median lies between about 49.5 and 50.5. It uses the same logarithmic bucket mapping as DDSketch, so its accuracy guarantee and exact mergeability carry over.

**Goals**

- Small on disk, for tables holding millions of stored sketches.
- Exact, associative merges, so partial sketches from any partitioning combine into the same result.
- One byte format that Spark, Trino and every other implementation read and write identically, stored as a plain binary column.
- A guaranteed relative error on every quantile, chosen when the sketch is built.

**Non-goals for v1**

- Weighted values (fractional counts).
- Counts above 2⁵⁶ − 1 in a single bucket.
- Bounded memory by collapsing buckets, as DDSketch's collapsing stores do.
- Reading or writing DDSketch's own protobuf or compact formats.

### How it works

EulerSketch builds on DDSketch, by Charles Masson, Jee E. Rim and Homin K. Lee at Datadog: [DDSketch: A Fast and Fully-Mergeable Quantile Sketch with Relative-Error Guarantees](https://arxiv.org/abs/1908.10693), PVLDB 12(12), 2019. The core idea is a histogram whose buckets are evenly spaced in log space rather than in value space.

The goal is relative error: an estimate x̂ of a true quantile x is α-accurate if |x̂ − x| ≤ α·x. Equal-width buckets cannot promise that, because a fixed width is coarse next to small values and needlessly fine next to large ones. Taking the natural logarithm turns ratios into differences, so the sketch cuts the log axis into equal steps of width 1/s, where s = 3.125 m grows with the sketch's scaling factor m:

```math
i = \left\lfloor s \ln v \right\rfloor \quad\Longleftrightarrow\quad \gamma^{i} \le v < \gamma^{i+1}, \qquad \gamma = e^{1/s}
```

Back in value space, every bucket's upper edge is γ times its lower edge, so buckets widen in proportion to the values they hold. Each bucket reports the point at the same relative distance from both edges, which bounds the error for every value it covers:

```math
\hat{v}_i = \gamma^{i}(1+\alpha), \qquad \frac{|\hat{v}_i - v|}{v} \le \alpha = \frac{\gamma-1}{\gamma+1} \quad \text{for all } v \in [\gamma^{i}, \gamma^{i+1})
```

These formulas describe the math. The exact floating-point steps, which every implementation must follow to agree bit for bit, are under Index mapping.

A quantile query walks the counts in index order until the running total reaches the requested rank. The counts are exact, so that bucket holds the true quantile, and its v̂ is within α of it. Three properties matter in practice:

- **Size depends on the range, not the count.** Values from a to b need about s·ln(b/a) buckets: at 1% (s = 50), nine orders of magnitude take about 1,040 buckets whether the sketch holds a thousand values or a billion.
- **Merges are exact.** Sketches with the same m share bucket boundaries, so merging adds counts bucket by bucket and matches a sketch built from all the values at once. Because the result does not depend on the order in which values arrive or how the data is split, a large dataset can be sketched in parallel across a cluster and the partial sketches merged at the end.
- **Signs and zero are handled separately.** Negative values go in a mirror store keyed on |v|, and zero gets its own count.

EulerSketch keeps this mapping unchanged (see [Index mapping](#index-mapping)). What it changes serves two aims. First, several small storage savings add up: integer counts instead of doubles, bit-packing in blocks of 16, a dense or sparse layout per store and a header of only 3 bytes at common accuracies together make a sketch about 7.5× smaller than DDSketch's protobuf encoding ([size results](../benchmarks/RESULTS.md#size)). Second, the design favors general-purpose use and interoperability: a whole-number m, whose powers of two form a ladder of 16 accuracy levels (level 5, m = 16, is 1%), lets any two sketches on the ladder merge, and one byte format with one portable logarithm lets Spark, Trino and other big data engines read, write and merge each other's sketches identically.

## Design decisions

The sizes of the finished format, against DDSketch's own encodings, come from this repository's [public benchmark](../benchmarks/README.md), which anyone can rerun; its results are in [`benchmarks/RESULTS.md`](../benchmarks/RESULTS.md). The comparisons between encodings that were not adopted (varints, other block sizes, PFOR, a sparse-only or dense-only layout) and the timings come from the design benchmark run in November 2026 while the format was being chosen, using Datadog's sketches-go library, 9 distributions and sketches of 1K to 100M values. The public benchmark does not repeat those, and the table marks them "design benchmark". Throughout, EulerSketch sets reasonable constraints so it can optimize for real-world use. Several limits below, such as the cap on m and the 56-bit count limit, are practical choices, not mathematical ones.

| Decision | v1 choice | Evidence |
| --- | --- | --- |
| Count type | Unsigned integers | Real Spark and Trino workloads almost always add values with weight 1. Doubles cost 8 bytes per bucket. |
| Count encoding | Bit-packed in blocks of 16, one width byte per block | Smaller than DDSketch's encodings at 1% accuracy at every size from 10 to 100M values: 691 B at 10M values, against 1,334 B for DDSketch compact and 5,159 B for protobuf ([size results](../benchmarks/RESULTS.md#size)). Design benchmark: smaller than varints at every size from 1K to 100M, 704 B against 1,050 B at 10M values. |
| Block size | 16 | Design benchmark: blocks of 8, 32, 64, 128 and 256 were all larger at 1%; 128 adds about 15%. |
| Bucket layout | Dense or sparse per store, flagged in the header | Design benchmark: columns of small integers stay sparse at any size: sparse takes 39% of dense at 1% accuracy and 15% at 0.1%. Long-tailed integer data (Zipf) saves 12–19% at 1%; smooth distributions stay dense. The flag costs no extra bytes. |
| Mapping parameter | A whole-number scaling factor m, stored as a varint (1 byte up to m = 127); buckets use s = 3.125 m | Whole-number factors let a sketch merge with any sketch whose factor divides its own, at the coarser accuracy. Storing the factor keeps Spark and Trino on identical bucket boundaries; computing it would cost only about 9 ns per load (design benchmark). The constant 3.125 is exact in binary and puts the 1% level at m = 16, so every power of two from 1 (about 16%) to 32,768 (0.0005%) is a useful level. As a varint, m takes 1 byte at every level from 16% to 0.25%, so the header is 3 bytes instead of 6: 9–13% smaller for sketches of 1 to 100 values, though zstd in Parquet already compresses the repeated header bytes away. |
| Scaling factor cap | m from 1 to 32,768 (s up to 102,400, about 0.0005%) | A practical limit, not a mathematical one: the mapping works up to about m = 920,000 before indexes overflow 32 bits. Each level past the cap would need about half a million to a million buckets per decade of values, more than exact methods cost, and few measurements carry six significant digits. Raising the cap later would make v1 readers reject the new sketches, so it is set once, here. |
| Count limit | 2⁵⁶ − 1 per bucket, no escape | That is about 72 quadrillion values in one bucket. |
| Outliers (PFOR) | Not in v1 | Design benchmark: on average 0–6% smaller at 1% accuracy (most at small sizes) and about 3% at 0.1%; by distribution it ranged from 24% smaller (price points) to 14% larger (small integers), for a much larger spec. |
| Accuracy levels | Any whole m in the format; a general library class that takes m, plus a ladder class that takes an accuracy level L from 1 to 16, meaning m = 2^(L − 1) | The ladder guarantees that any two sketches merge, and a level from 1 to 16 is easier to choose and harder to get wrong than a power of two. The general class keeps other factors possible. See [Accuracy vocabulary](#accuracy-vocabulary). |
| Numeric inputs | The library converts whole numbers and decimals to doubles itself: the exact value, rounded once to the nearest double, ties to even | Engines round large integers and decimals differently in their own casts, and a one-bit difference can move a value to the next bucket. One conversion, in the library, keeps every engine on the same bytes. |
| Text form | Standard Base64 with padding, on one line | One form to copy a sketch between engines, languages and tickets. Every platform has Base64 built in, and it is a third shorter than hex. |
| Summary values | None in v1: no exact min, max or sum | Keeps every sketch minimal. Quantiles 0 and 1 still return bucket estimates within the accuracy guarantee, and exact summary values are better kept in their own columns. |
| Validation | No magic byte; readers accept non-canonical sketches, writers produce only canonical ones | The version byte and strict checks already reject stray data, and lenient readers stay robust to other implementations. |
| Name and license | EulerSketch, with euler_sketch_ functions; Apache 2.0 | The prefix follows Spark's hll_sketch_ functions. Apache 2.0 matches Spark, Trino, Iceberg and DataSketches and includes a patent grant. |
| Logarithm | fdlibm's log and exp everywhere: StrictMath.log and StrictMath.exp in Java, a port of the same algorithm in every other language | On JDK 21 it adds about 1 ns per value: 8.0 against 7.0 ns per ingested value with Math.log (13%). Over 50M test values the two logs differed in the last bit 0.45% of the time; no bucket changed, but agreement was not guaranteed. A fast log with an exact recheck near boundaries was slower, at 9.3 ns. |

Decoding takes about 2–3 µs per sketch in Go for every candidate format except DDSketch's compact encoding (about 4 µs), so these choices trade storage and simplicity, not read speed. Adding values costs about 11–12 ns per value in Go and about 8 ns in Java with StrictMath.log, whatever the storage format, since counts stay in memory and are encoded once.

## Accuracy vocabulary

Three terms describe one thing, the maximum relative error of a sketch. They are three views of the same setting, each for a different reader, and they convert into one another exactly.

| Term | What it is | Who uses it | Where it appears |
| --- | --- | --- | --- |
| **Accuracy level** | A whole number L from 1 to 16. Each level is twice as accurate as the one before; level 5 is about 1% and is the default | Anyone building sketches, in SQL or in code | The `accuracy_level` argument of `euler_sketch_agg`, the result of `euler_sketch_accuracy_level`, and the ladder class of every library |
| **Accuracy** | The relative error itself as a number α, such as 0.01 for 1% | Anyone reasoning about how far a result can be from the truth | The result of `euler_sketch_accuracy`, and the libraries' by-accuracy constructors |
| **Scaling factor m** | The whole number from 1 to 32,768 stored in a sketch's header, which sets the bucket width through s = 3.125 m | Implementers of the format | The byte format and the general class of every library. No SQL function takes or returns m |

- **Level to scaling factor:** level L means m = 2^(L − 1). The factor of a ladder sketch gives its level back as L = log₂(m) + 1. A sketch whose m is not a power of two has no level.
- **Scaling factor to accuracy:** α(m) = (γ − 1) / (γ + 1) with γ = exp(1 / (3.125 m)), which is tanh(0.16 / m) on paper. The exact floating-point steps are under [Index mapping](#index-mapping).
- **Accuracy to level:** asked for an accuracy α, the ladder uses the lowest level whose own accuracy is at most α. That is the level of the smallest power of two at or above the m that Choosing m (under Index mapping) gives, so the same requests are errors: NaN, 0 or less, 1 or more, or finer than level 16.
- **A level is not a scaling factor.** Level 16 is the finest level, about 0.0005%; the scaling factor 16 is level 5, about 1%. Everything a user touches takes a level, so that the two are never confused: the SQL functions and the ladder classes accept only levels, and a level outside 1 to 16 is an error, never a factor in disguise.
- **Why three terms:** the level is what people choose, because 16 evenly spaced steps are easy to remember and every pair of levels merges. The accuracy is what people reason with. The scaling factor is what the bytes hold, because a whole number gives every implementation identical bucket boundaries and leaves room for factors off the ladder.

| Accuracy level L | Scaling factor m | s = 3.125 m | Accuracy α |
| --- | --- | --- | --- |
| 1 | 1 | 3.125 | about 15.86% |
| 2 | 2 | 6.25 | about 7.98% |
| 3 | 4 | 12.5 | about 4.00% |
| 4 | 8 | 25 | about 2.00% |
| 5 (default) | 16 | 50 | about 1.00% |
| 6 | 32 | 100 | about 0.500% |
| 7 | 64 | 200 | about 0.250% |
| 8 | 128 | 400 | about 0.125% |
| 9 | 256 | 800 | about 0.0625% |
| 10 | 512 | 1,600 | about 0.0313% |
| 11 | 1,024 | 3,200 | about 0.0156% |
| 12 | 2,048 | 6,400 | about 0.0078% |
| 13 | 4,096 | 12,800 | about 0.0039% |
| 14 | 8,192 | 25,600 | about 0.0020% |
| 15 | 16,384 | 51,200 | about 0.00098% |
| 16 | 32,768 | 102,400 | about 0.00049% |

The byte format is the same whichever term a sketch was created from: the header stores m. The general library class accepts any whole m from 1 to 32,768, on the ladder or off it, and sketches off the ladder are valid in every reader.

## Index mapping

A value goes into bucket i = floor(ln|v| × s), where s = m × 3.125, the scaling factor m is a whole number stored in the header, and the relative accuracy α follows from it. The constant 3.125 is exact in binary, so s is exact for every m, and it puts the 1% level at m = 16. This is DDSketch's logarithmic mapping with multiplier s and an index offset of 0.

```math
s = 3.125\,m, \qquad \gamma = e^{1/s}, \qquad \alpha = \frac{\gamma-1}{\gamma+1} = \tanh\frac{1}{2s} = \tanh\frac{0.16}{m}, \qquad i = \left\lfloor s \ln |v| \right\rfloor
```

Bucket i holds the values with γ^i ≤ |v| < γ^(i+1). A query that lands in bucket i returns the value below, which is within α of every value in the bucket.

```math
\hat{v}(i) = \gamma^{i}\,(1+\alpha)
```

- **Scaling factor range:** m is a whole number from 1 to 32,768 (s up to 102,400), which is α from about 16% down to 0.0005%. The cap is a practical choice, not a mathematical one (see Design decisions). Indexes stay within about ±73 million, far inside a signed 32-bit integer; at m = 16 (s = 50, α ≈ 1%) they run from about −35,400 to +35,500.
- **Index range:** for a given m, every valid index lies from lo = floor(log(2.2250738585072014e-308) × s) to hi = floor(log(1.7976931348623157e308) × s), the smallest normal and the largest finite double, each computed as one fdlibm log, one multiply and then floor. At m = 16 that is −35,420 to 35,489. No finite value maps above hi. A value added directly never maps below lo + 1, but folding a finer sketch into a coarser one during a merge can reach lo, which is why the range starts there. Readers reject any index outside lo to hi (see Decoding).
- **Choosing m:** a writer asked for accuracy α uses the smallest whole m from 1 to 32,768 whose own accuracy α(m) is at most α. α(m) is the accuracy a sketch with that factor reports, computed by the exact steps below: s = m × 3.125, γ = exp(1.0 / s), α(m) = (γ − 1.0) / (γ + 1.0). The test is the plain double comparison α(m) ≤ α, so asking for the accuracy a level itself reports gives back that level. α(m) falls strictly as m grows, in double arithmetic as well as on paper, so any search finds the same m; a binary search takes about 15 calls to exp. The closed form ceil(0.32 / ln((1 + α) / (1 − α))) describes the math and makes a good first guess, but it is not the rule: rounding inside it lands one too high for 10 of the 16 ladder levels' own accuracies, m = 16 included. A requested α that is NaN, 0 or less, or 1 or more is an error, and so is one below α(32,768), about 0.00049%, which no allowed m satisfies; a writer never clamps the request to the nearest allowed m. Any α from α(1), about 15.9%, up to just under 1 gives m = 1. The ladder is the powers of two, m = 1, 2, 4 … 32,768, which are accuracy levels 1 to 16: about 16%, 8%, 4%, 2%, 1% (level 5, m = 16), 0.5%, 0.25% and finer (see [Accuracy vocabulary](#accuracy-vocabulary)). Each divides the next, so every level merges into every coarser one. Because levels differ by powers of two, s scales exactly too, so folding a sketch to a coarser level puts every value in the same bucket that a sketch built at that level would (apart from values near 10⁻³⁰⁸). Each library has a general sketch class that accepts any whole m, and a ladder class built on it that is created from an accuracy level from 1 to 16 and never from m, so any two of its sketches can merge. Asked for an accuracy α, the ladder class uses the lowest level whose own accuracy is at most α.
- **Negative values:** v < 0 goes to bucket floor(ln|v| × s) of a separate negative store.
- **Zero:** any |v| ≤ γ × 2.2250738585072014 × 10⁻³⁰⁸ (the smallest normal double times γ) counts in the zero count, including exact 0 and −0.
- **NaN and infinities:** never counted. Engines skip them as they skip NULL.
- **Whole numbers and decimals:** converted to the nearest double by the library before any of the steps here (see [Numeric inputs](#numeric-inputs)).
- **The logarithm:** JVM implementations use `StrictMath.log`, not `Math.log`, so Spark and Trino assign every value to the same bucket. A last-bit difference in the log only matters for values within one rounding step of a bucket boundary; it can move them to the adjacent bucket but never breaks a merge. Every other language implements fdlibm's log, the algorithm behind StrictMath.log, with plain IEEE arithmetic in the same order and no fused multiply-add, so all implementations agree bit for bit.
- **Quantile values:** each sketch computes c = (2 × γ) / (γ + 1) once, then v̂(i) = exp(i / s) × c, with i converted exactly to a double and i / s a single division; α is (γ − 1) / (γ + 1). exp is fdlibm's (StrictMath.exp in Java). The zero threshold uses the same γ. In the highest buckets the product can overflow: for about half of all m, m = 16 included, exp(hi / s) × c is infinite even though the bucket holds finite values. Whenever the product is infinite, v̂(i) is the largest finite double, 1.7976931348623157 × 10³⁰⁸, which is still within α of every value in the bucket. Quantile results and the reported accuracy then also agree bit for bit across implementations.
- **Exact steps (normative):** all arithmetic is IEEE 754 double precision, rounding to nearest even, with no fused multiply-add. Per sketch: s = m × 3.125; γ = exp(1.0 / s); the zero threshold t = γ × 2.2250738585072014e-308; c = (2.0 × γ) / (γ + 1.0). Per value: skip NaN and infinities; if |v| ≤ t, count it as zero; otherwise i = floor(log(|v|) × s), one multiply and then floor, in the positive or negative store by sign. Per query: v̂(i) = exp(i / s) × c, replaced by 1.7976931348623157e308 when that product is infinite. The reported accuracy is α(m) = (γ − 1.0) / (γ + 1.0), and a requested accuracy α maps to the smallest m from 1 to 32,768 with α(m) ≤ α. Accuracy level L, a whole number from 1 to 16, is m = 2^(L − 1). The valid index range is lo = floor(log(2.2250738585072014e-308) × s) to hi = floor(log(1.7976931348623157e308) × s). log and exp are fdlibm 5.3's e_log.c and e_exp.c, which Java's StrictMath.log and StrictMath.exp implement. The interval γ^i ≤ |v| < γ^(i+1) and the form γ^i(1 + α) only describe the math: assigning buckets by comparing against bucket edges, or computing v̂ with a power function, gives different last bits.

## Binary layout

A sketch is a header of 3 to 5 bytes (version, flags and the scaling factor as a varint) followed by up to three optional parts, in this order: the zero count, the positive store, the negative store. A sketch with no values is just the header: 3 bytes for any m up to 127.

| Offset | Size | Field | Contents |
| --- | --- | --- | --- |
| 0 | 1 byte | Version | `0x01` for this specification |
| 1 | 1 byte | Flags | Bit fields, below |
| 2 | 1–3 bytes | Scaling factor m | Varint, 1 to 32,768: 1 byte up to 127, 2 bytes up to 16,383, 3 bytes above |
| … | varint | Zero count | Present only if flag bit 5 is set |
| … | varies | Positive store | Present only if flag bits 1–2 are not 0 |
| … | varies | Negative store | Present only if flag bits 3–4 are not 0 |

| Flag bits | Meaning |
| --- | --- |
| 0 | Set: counts are doubles. Reserved for a later weighted version: v1 writers leave it clear and v1 readers reject a sketch that sets it |
| 1–2 | Positive store code: 0 = no positive store, 1 = sparse layout, 2 = dense layout, 3 = reserved for a third layout (v1 readers reject it) |
| 3–4 | Negative store code, with the same four values |
| 5 | Set: a zero count follows |
| 6–7 | Reserved: writers leave them clear and readers reject a sketch that sets them |

**Conventions used throughout**

- *varint*: unsigned LEB128, 7 bits per byte with the high bit set on every byte but the last, at most 10 bytes. Writers always use the shortest encoding.
- *zigzag varint*: a signed integer n written as the varint of (n << 1) XOR (n >> 63), so small negative indexes stay short.
- A part that is present is never empty: the zero count is at least 1 and each store holds at least one non-empty bucket.
- The bytes end exactly where the last present part ends.
- Bit 0 is the least significant bit of a byte. The store codes read as (flags >> 1) & 3 for the positive store and (flags >> 3) & 3 for the negative store.

## Store layouts

Each store is written in one of two layouts, chosen per store by its 2-bit code in the flags (bits 1–2 for the positive store, bits 3–4 for the negative). Dense lists every bucket from the lowest non-empty index to the highest, empty ones included; sparse lists only non-empty buckets, as gaps and counts.

**Dense layout**

| Field | Encoding | Meaning |
| --- | --- | --- |
| n | varint | Number of buckets, from the lowest to the highest non-empty index (n ≥ 1) |
| first | zigzag varint | Index of the first bucket |
| counts | n values, bit-packed in blocks of 16 | Count of each bucket, first to last; empty buckets are 0 |

**Sparse layout**

| Field | Encoding | Meaning |
| --- | --- | --- |
| k | varint | Number of non-empty buckets (k ≥ 1) |
| first | zigzag varint | Index of the first non-empty bucket |
| gaps | k − 1 values, bit-packed in blocks of 16 | For each later bucket, its index minus the previous index minus 1; adjacent buckets give 0 |
| counts | k values, bit-packed in blocks of 16 | Each bucket's count minus 1, since every count is at least 1 |

In the sparse layout the gaps are all packed first, then the counts, each sequence starting a fresh block. With k = 1 the gaps take no bytes at all.

## Block bit-packing

A sequence of N values is cut into ceil(N / 16) blocks of 16, the last one shorter when N is not a multiple of 16. Each block is one width byte w followed by ceil(L × w / 8) data bytes, where L is the number of values in the block.

- **Width:** w is the bit length of the block's largest value, 0 to 56. Writers use exactly that width. Width 0 means every value in the block is 0, and no data bytes follow.
- **Bit order:** value j of the block occupies bits j×w to (j+1)×w − 1 of the block's bit stream, least significant bit first. Stream bit b is bit (b mod 8) of data byte floor(b / 8). Unused high bits of the last byte are 0.
- **Reserved widths:** 57–255 are invalid in v1. Values 57–63 are kept free so a later version can add an escape for larger counts.
- **Count limit:** a value of 2⁵⁶ or more cannot be written. A writer that meets one fails with an error rather than truncating it.

Example: the 16 values 4, 2, 1, 0, …, 0 have largest value 4, so w = 3 and the data is 16 × 3 = 48 bits, 6 bytes. Value 0 sets stream bit 2, value 1 sets bit 4 and value 2 sets bit 6, so the block is `03 54 00 00 00 00 00`.

![Block bit-packing: the example block of 16 counts (4, 2, 1, then zeros) packed at width 3 into the bytes 03 54 00 00 00 00 00](images/block-bitpacking.svg)

The width byte comes first, then the values back to back at w bits each; a value can run across a byte boundary, as v2 does here.

## Encoding

An encoder sizes both layouts of each store in one pass, writes the smaller one, and so produces the same bytes for the same sketch every time. Byte equality then means sketch equality, which helps deduplication and caching.

1. Take the column's whole-number m, from 1 to 32,768, or derive it from a requested accuracy α as the smallest m whose own accuracy α(m) is at most α (see Choosing m under Index mapping). Fail with an error if α is NaN, 0 or less, or 1 or more, or below α(32,768).
2. For each store, find the lowest and highest non-empty index. Leave out a store with no values, and the zero count when it is 0.
3. Size the dense layout: varint(n) + zigzag varint(first) + 1 + ceil(L × w / 8) for each block of 16 counts.
4. Size the sparse layout, varint(k) + zigzag varint(first) + the gap blocks + the count blocks, in the same walk over the buckets. Keep two running blocks, one for gaps and one for counts minus 1, each tracking its length and largest value, and add a block's size whenever it reaches 16 values or the walk ends.
5. Pick sparse only when it is strictly smaller; a tie goes to dense.
6. Write the version byte, the flags, the scaling factor as a varint, then the zero count, the positive store and the negative store, as each is present.
7. Fail with an error if any count, including the zero count, reaches 2⁵⁶.

In the design benchmark, sizing both layouts in one pass and writing only the smaller took about 2.1 µs per sketch at 1% accuracy, against 5.7 µs for writing both and 0.8 µs for dense alone, and the bytes are identical. At 0.1% accuracy the figures were 21, 39 and 6.3 µs. Timings of the released Rust port are in the [speed results](../benchmarks/RESULTS.md#speed).

## Decoding, merging and queries

Readers reject any malformed sketch outright, merge sketches whose scaling factors divide one another, and answer quantiles by walking the buckets from most negative to most positive.

**A reader rejects the sketch when**

- the version is not 1, flag bit 0, 6 or 7 is set, or a store code is 3;
- the scaling factor is 0 or above 32,768;
- a varint runs past 10 bytes or overflows 64 bits;
- a block's width is above 56;
- the bytes end early or continue after the last part;
- a present part is empty (zero count 0, n = 0 or k = 0);
- a dense store's counts are all 0, or any count, including the zero count, is 2⁵⁶ or more;
- n or k is greater than 16 times the number of bytes left after that field;
- an index falls outside lo to hi for the sketch's m (see Index range under Index mapping), whether it is a store's first index, a dense store's last index first + n − 1, or a sparse index reached by adding gaps;
- the total count exceeds 2⁶³ − 1, the largest signed 64-bit integer.

Two of these checks protect the reader itself. Every block of 16 values takes at least its width byte, so a store whose n or k is more than 16 times the bytes left can never be complete; a reader makes that check before it allocates anything sized by n or k, so a few hostile bytes cannot claim a huge store. The check rejects nothing that the early-end rule would not reject anyway. A sparse gap can be as large as 2⁵⁶ − 1, so a reader adds gaps with arithmetic that cannot overflow and rejects the sketch as soon as an index passes hi.

Readers accept well-formed sketches that are not canonical, such as wider-than-needed blocks, dense stores with empty end buckets, varints longer than needed (up to 10 bytes) and set padding bits, which they ignore, but writers never produce them.

**Merging**

Two sketches merge when one scaling factor is a whole multiple k of the other; otherwise the merge fails with an error. With equal factors the merge adds the zero counts and adds counts index by index in each store. With k > 1, each bucket j of the finer sketch first folds into bucket floor(j / k) of the coarser one, rounding toward minus infinity for negative indexes. The result keeps the coarser factor and its accuracy. A folded index always stays within the coarser sketch's lo to hi. Every coarse bucket boundary is also a fine one, so folding loses only the finer sketch's extra precision, and merging stays exact, commutative and associative. The two zero thresholds differ only below 10⁻³⁰⁷, so the zero counts simply add. A merge fails with an error if any count would reach 2⁵⁶ or the total would exceed 2⁶³ − 1.

**Quantile queries**

1. Check q first: a q that is NaN or outside 0 to 1 is an error, even for an empty sketch. −0 counts as 0.
2. Total count N = zero count + all positive counts + all negative counts. An empty sketch returns NULL.
3. Rank r = q × (N − 1) in double precision, with N − 1 converted to the nearest double.
4. Walk the negative store from its highest index down, then the zero count, then the positive store from its lowest index up, adding counts as you go.
5. Stop at the first bucket where the running total, converted to a double, exceeds r; if none does, which can happen only when N is above 2⁵³, use the last bucket of the walk. Return −v̂(i) for a negative bucket, 0 for the zero count, or v̂(i) for a positive bucket. v̂(i) is always finite, because an infinite product is replaced by the largest finite double (see Quantile values).

An implementation may walk in the other direction, for example from the top for a high q, as long as it returns the bucket these steps select. Walking down from the last bucket with B, the exact whole-number total of all buckets before the current one, it stops at the first bucket where B, converted to a double, does not exceed r. That picks the same bucket in every case, the fallback included, because converting to a double never reorders the running totals.

This matches DDSketch's quantile definition, so results agree with the library for the same values, apart from values within one rounding step of a bucket boundary, where the library's own logarithm and multiplier can differ in the last bit.

## Bounds, sums and subtraction

Bucket counts are exact, so a sketch can say with certainty how many of its values lie around any point, and one sketch can be taken out of another. Five operations follow: the rank bounds of a value, the count between two thresholds, a quantile with its bounds, the sum and mean, and subtraction. None changes the byte format.

Every bound in this section is certain, and where a bound is a double it is rounded outward: a lower bound toward −∞ and an upper bound toward +∞, so rounding never puts the truth outside. A result or a bound that rounds to zero is +0.0, never −0.0.

**The position of a value**

Every operation here starts by placing a double x on the quantile walk, which runs through the negative store from its highest index down, then the zero count, then the positive store from its lowest index up.

1. A NaN x is an error.
2. −∞ sits before every bucket and +∞ after every bucket. Neither is in a bucket.
3. Any other x goes where adding it would put it: the zero count if |x| ≤ t, otherwise bucket i = floor(log(|x|) × s) of the positive or negative store by sign, by the exact steps under Index mapping.
4. B(x) is the total of all counts before that position on the walk, and c(x) is the count at that position: 0 for an infinity, and 0 when the sketch has no bucket there.

Values in x's own bucket may be below, equal to or above x, and the sketch cannot tell which. So the number of values at or below x is at least B(x) and at most B(x) + c(x). The number strictly below x lies in the same range.

**Rank bounds**

The rank of x is the fraction of the sketch's values at or below x, the usual cumulative distribution convention. With N the total count:

```math
\frac{B(x)}{N} \;\le\; \operatorname{rank}(x) \;\le\; \frac{B(x) + c(x)}{N}
```

- An empty sketch returns NULL. A NaN x is an error even then.
- Each bound is the exact quotient of two whole numbers, rounded once: the lower bound toward −∞ and the upper bound toward +∞. Both bounds are from 0 to 1, and lower ≤ upper.
- −∞ returns 0 and 0. +∞ returns 1 and 1.
- The bounds are certain, not probabilistic, but the sketch promises nothing about how far apart they are: the gap is the share of all values that fell in one bucket, which depends on the data (see How wide the rank bounds are).
- There is no single-number rank. The true rank can be anywhere in the range, so a caller who wants one number chooses how to take it.
- The count between thresholds gives the same bounds as exact whole numbers.

**Count between thresholds**

Given a low and a high threshold, the sketch bounds the number of values v with low < v ≤ high.

1. A NaN threshold is an error, and so is low > high. −∞ and +∞ are allowed and mean no limit on that side.
2. If low equals high, the result is 0 and 0.
3. If both thresholds have the same position on the walk, the result is 0 and c, that position's count.
4. Otherwise the lower bound is the total of all counts strictly between the two positions, and the upper bound adds c(low) and c(high).

Both results are whole numbers, exact, and never above N. An empty sketch returns 0 and 0. With low = −∞ the result is B(high) and B(high) + c(high), the numerators of high's rank bounds. The number of values above a threshold x is the count between x and +∞.

**Quantile with bounds**

A quantile query can return, with its value, the bounds on that value and on its rank. The query selects a bucket exactly as steps 1 to 5 of Quantile queries do, and returns five numbers:

| Field | What it is |
| --- | --- |
| value | The quantile itself, identical to the plain quantile query |
| value_lower, value_upper | The value bounds of the selected bucket (below). Every value counted in the bucket lies between them |
| rank_lower, rank_upper | B / N and (B + c) / N for the selected bucket, computed as under Rank bounds |

An invalid q is an error and an empty sketch returns NULL, as for the plain query.

**Value bounds of a bucket (normative)**

The edges γ^i and γ^(i+1) describe the math, but a value is assigned to a bucket by a rounded logarithm, so it can sit a few rounding steps outside the edges a double computation gives. The bounds are therefore the computed edges moved outward by a fixed margin of 2⁻³⁶, about 1.5 × 10⁻¹¹:

- **Positive bucket i:** lower = exp(i / s) × (1.0 − 2⁻³⁶) and upper = exp((i + 1) / s) × (1.0 + 2⁻³⁶), with exp, s and the single division i / s as under Index mapping. An infinite upper is replaced by the largest finite double.
- **Negative bucket i:** the same two numbers negated and swapped, so lower = −upper(i) and upper = −lower(i).
- **Zero count:** lower = −t and upper = t, the zero threshold.

The rounding in the logarithm, the multiply by s and the exponential moves an edge by less than 5 × 10⁻¹³ of its value at every allowed m, so the margin covers it about thirty times over. It is far below any accuracy the sketch offers, the finest being about 4.9 × 10⁻⁶.

**Sum and mean**

A sketch can estimate the sum and the mean of its values by treating every value as the v̂ of its bucket. The estimate is computed from the bucket counts at query time, so it depends only on the sketch's bytes, never on row order, partitioning or merge order.

```math
\hat{P} = \sum_{i \in \text{positive}} n_i\,\hat{v}(i), \qquad \hat{M} = \sum_{j \in \text{negative}} n_j\,\hat{v}(j), \qquad \hat{S} = \hat{P} - \hat{M}, \qquad \widehat{\text{mean}} = \frac{\hat{S}}{N}
```

1. For each non-empty bucket take v̂(i) exactly as the quantile steps give it, including the replacement by the largest finite double when the product is infinite. The zero count adds nothing to the sum and is counted in N.
2. Form P̂ − M̂ as an exact number: each count times each v̂(i), with no rounding in any product or addition.
3. The sum is that exact number rounded once to the nearest double, ties to even. An exact result of zero is +0.0. If its magnitude is at or above 2¹⁰²⁴ − 2⁹⁷⁰, which has no finite nearest double, the sum is an error.
4. The mean is that exact number divided by N, the quotient rounded once to the nearest double, ties to even. The mean never overflows, even when the sum does.
5. An empty sketch returns NULL for both.

Every double is a whole number times 2⁻¹⁰⁷⁴, so the exact sum is one whole number of at most 2,161 bits and no order of addition needs fixing: there is only one correctly rounded answer. This is the principle of [Numeric inputs](#numeric-inputs), the exact value rounded once.

- **Values of one sign:** when no two values have opposite signs, the sum and the mean are within α of the truth as a relative error, the guarantee a quantile has. Zeros do not weaken it.
- **Mixed signs:** the error is at most α times the sum of the absolute values. Relative to the sum itself there is no fixed bound, because positives and negatives can cancel; the bounds below show when that has happened.
- **The bound can be reached:** values on a bucket's lower edge are each reported α too high and nothing averages out. The value 1.0 is the lower edge of bucket 0 at every level, so a column of all 1.0 sums exactly α high. Smooth data lands far inside the bound, and an exact total belongs in its own column.
- **Rounding slack:** these bounds describe the mathematical buckets. Rounding in log, exp and one division adds a slack of less than 5 × 10⁻¹³ to α, as it does for quantiles.

**Sum and mean with bounds**

The with-bounds forms return three numbers: the value, exactly as above, and a lower and an upper bound that always contain the true sum or mean.

1. The exact lower bound of the sum takes every positive bucket at its lower value bound, every negative bucket at its lower value bound and the zero count at −t: each count times each bound, added with no rounding. The exact upper bound uses the upper value bounds and +t. The value bounds are those of Value bounds of a bucket, margin included.
2. The lower bound is that exact number rounded once toward −∞, and the upper bound is rounded once toward +∞.
3. The bounds of the mean are the same two exact numbers divided by N, with the quotients rounded the same two ways.
4. For the sum, a value or bound too large for a double is an error. A bound is rounded outward, so it is too large when its exact magnitude is above the largest finite double. An empty sketch returns NULL.

For values of one sign the bounds are about α either side of the estimate. With mixed signs their width is about 2α times the sum of the absolute values, so a caller sees directly when cancellation has made the estimate unreliable.

**Subtraction**

Subtracting sketch b from sketch a removes b's counts from a's. It is the inverse of merging, and it is what a sliding window needs: a 30-day sketch becomes the next 30-day sketch by merging the new day and subtracting the oldest, with no need to re-merge the 29 days between.

1. The two scaling factors must divide one another, as for merging; otherwise it is an error.
2. The result has the coarser factor. Whichever sketch is finer is first folded to it, by the merge rule.
3. Each count of the result, the zero count included, is a's count minus b's. If any would be negative, the subtraction is an error: b was not part of a.
4. Buckets that reach 0 are dropped, and the result is encoded canonically. Subtracting everything gives an empty sketch with the result's factor, not NULL.
5. The checks run in that order: the factors, then the fold, then the counts. A fold that would take a count to 2⁵⁶ is an error, as it is in a merge. A failed subtraction leaves both sketches unchanged.

- **What it undoes:** if c is the merge of a and b, then c minus b has the same bytes as a folded to c's factor. When a already has c's factor, that is a itself.
- **What it cannot check:** the sketch holds counts, not values, so subtracting a sketch that was never merged in succeeds whenever every count happens to be large enough. The caller is responsible for subtracting only what went in.
- **Near the zero threshold:** the zero thresholds of two factors differ below 10⁻³⁰⁷. A value between them is counted as zero at one factor and in the lowest bucket at the other, so subtracting across factors can fail for data that small.

**In the libraries**

Every library gains eight methods on its sketch class, with the same rules: rank bounds of a value, count between two thresholds, quantile with bounds, sum, mean, sum with bounds, mean with bounds, and subtract. In Java they are `rankBounds(double)`, `countBetweenBounds(double, double)`, `quantileWithBounds(double)`, `sum()`, `mean()`, `sumWithBounds()`, `meanWithBounds()` and `subtract(EulerSketch)`; Rust and Python use the same names in snake case. Subtraction changes the sketch in place, as merging does. The conformance suite gains a case type for each.

**How wide the rank bounds are**

The gap between the two rank bounds is the share of all values in one bucket. The figures below are from the public benchmark, at level 5 and 1,000,000 values ([rank results](../benchmarks/RESULTS.md#rank-error-and-rank-bound-width), which cover every dataset and level).

| Distribution | p50 | p90 | p99 | p99.9 |
| --- | --- | --- | --- | --- |
| Lognormal (σ = 1) | 0.81% | 0.35% | 0.051% | 0.0081% |
| Exponential | 0.69% | 0.46% | 0.0883% | 0.016% |
| Pareto (shape 1.5) | 1.48% | 0.31% | 0.0289% | 0.0027% |
| Whole numbers 1 to 1,000, uniform | 1.01% | 1.79% | 2.01% | 0.79% |

Long-tailed data gets its tightest bounds at high quantiles. Data with no tail gets a gap near 2α at the top, where the buckets are widest. Each accuracy level up halves the gap, and a value repeated many times widens it, since the rank of a tied value is uncertain in the data itself.

## Two-sample tests

Two sketches can be compared with a significance test, for example the two arms of an A/B experiment. Bucketing is one fixed rule applied to both sketches, so if the two sets of values have the same distribution, their bucket counts do too, and a test on the counts rejects a true "no difference" no more often than it should. Bucketing can only cost power, and only for differences smaller than a bucket. Both tests run in one pass over the buckets, so their cost depends on the number of buckets, not on the number of values.

**Common rules**

1. The two scaling factors must divide one another; otherwise the test is an error, as a merge would be. The finer sketch is first folded to the coarser factor by the merge rule, and the test runs on the folded counts.
2. If either sketch is empty the result is NULL.
3. Every statistic is first formed as an exact number from whole-number counts, with no rounding in any product or sum, and then rounded once to a double. The totals can reach 2⁶³ − 1, so the products need whole-number arithmetic wider than 128 bits.
4. A p-value is two-sided and comes from the normal distribution: the exact z², a ratio of two whole numbers, is rounded once to the nearest double, ties to even; then h = z² / 2, x = sqrt(h) and p = erfc(x). sqrt is the IEEE 754 square root, and erfc is fdlibm 5.3's, from s_erf.c, ported line for line as log and exp are. Java has no `StrictMath.erfc`, so the Java core carries the port too.
5. A p-value below about 10⁻³⁰⁸ is returned as 0.0, which is what erfc gives.
6. There is no minimum sample size. The normal distribution is the large-sample form of both tests, and the usual advice for small samples, such as at least 20 values per group for Mann-Whitney or an expected count of 5 in every cell for a two-proportion test, is convention, not a mathematical boundary. The functions return the large-sample p-value whenever it is defined, and `euler_sketch_count` tells a caller how much data stands behind it.
7. The checks run in one order: the factors, then a NaN threshold, then rule 2, then the fold. So two sketches whose factors do not divide are an error even when one is empty, and an empty sketch gives NULL without being folded. A fold that would take a count to 2⁵⁶ is an error, as it is in a merge.

**Mann-Whitney**

The Mann-Whitney test asks whether values of sketch A tend to be larger than values of sketch B. A pair of values in different buckets is ordered with certainty. A pair in the same bucket cannot be ordered and counts as a tie, which is the standard tie-corrected form of the test.

Walk both sketches together in the quantile walk's order. At each position let a and b be the two counts there, either of which may be 0, and let cumB be the total of B's counts at earlier positions. With n_A and n_B the two totals and N = n_A + n_B:

```math
U_{\text{low}} = \sum a \cdot \text{cumB}, \qquad T = \sum a \cdot b, \qquad E = \sum \bigl((a+b)^3 - (a+b)\bigr)
```

```math
\text{probability} = \frac{2\,U_{\text{low}} + T}{2\,n_A n_B}, \qquad \text{lower} = \frac{U_{\text{low}}}{n_A n_B}, \qquad \text{upper} = \frac{U_{\text{low}} + T}{n_A n_B}
```

```math
z^2 = \frac{3\,(2\,U_{\text{low}} + T - n_A n_B)^2\; N (N - 1)}{n_A n_B\,(N^3 - N - E)}
```

- **probability** is the share of all pairs, one value from each sketch, in which A's value is the larger, with a tie counted as half. It is rounded to nearest. A value above 0.5 means A tends to be larger.
- **probability_lower and probability_upper** are what the share would be if every tied pair went B's way or A's way. The share computed from the raw values always lies between them. They are rounded outward.
- **p_value** follows the common rules. It is NULL when N³ − N − E is zero, which means every value of both sketches is in one bucket and nothing can be compared.
- There is no continuity correction.
- The p-value is a correct p-value for the tie-corrected test on the buckets. It is not a bound on the p-value the raw values would give: the gap between the two probability bounds does not shrink as the samples grow, while the test's own noise does.

**Threshold test**

The threshold test asks whether the share of values above a threshold differs between sketch A and sketch B. It is a two-proportion test on exact counts.

1. A NaN threshold is an error. The threshold is placed on the quantile walk as under The position of a value, using the coarser factor.
2. The split is at the top of the threshold's bucket: k_A and k_B are the counts of A and B at positions after the threshold's position, so values in the threshold's own bucket count as not above. The split is therefore at most a factor γ, about 2α, above the threshold asked for.
3. With K = k_A + k_B:

```math
\text{share\_a} = \frac{k_A}{n_A}, \qquad \text{share\_b} = \frac{k_B}{n_B}, \qquad z^2 = \frac{N\,(k_A n_B - k_B n_A)^2}{n_A n_B\,K\,(N - K)}
```

- **share_a and share_b** are exact quotients rounded to nearest.
- **p_value** follows the common rules. It is the pooled two-proportion test, the same as a chi-square test on the two-by-two table without continuity correction. It is NULL when K is 0 or N, which means every value of both sketches is on one side of the split.
- The counts on each side of the split are exact, so this p-value is exactly the one the raw values would give for the same split.

**In the libraries**

Every library gains two methods on its sketch class, `mannWhitney(EulerSketch)` and `thresholdTest(EulerSketch, double)` in Java and the same names in snake case in Rust and Python, with the sketch they are called on as A. The conformance suite gains a case type for each, and raw vectors for erfc.

## Numeric inputs

Every value enters a sketch as a double. Whole numbers and decimals are converted by the library itself, never by an engine's cast, so the same number lands in the same bucket in every engine and language.

- **The rule:** the result is the input's exact value rounded once to the nearest double, ties to even (IEEE 754 roundTiesToEven). There is no intermediate type and no second rounding.
- **Whole numbers:** every library has a typed add for signed 64-bit integers. For example 2⁵³ + 1 is a tie between 2⁵³ and 2⁵³ + 2 and becomes 2⁵³, the even one.
- **Decimals:** every library has a typed add for a decimal given as an unscaled whole number u and a scale e, meaning u × 10^(−e). It must accept at least 38 digits of u, the widest decimal in Spark and Trino, and any scale that fits a signed 32-bit integer; an implementation is free to accept longer u. The conversion works on the exact value in whole-number arithmetic. Parsing the decimal's text with a platform routine is allowed only where that routine is known to round correctly.
- **Too large:** a finite input whose magnitude is at or above 2¹⁰²⁴ − 2⁹⁷⁰, halfway between the largest finite double and 2¹⁰²⁴, has no finite nearest double. It is skipped, exactly as an infinity is.
- **Too small:** an input that rounds to zero is counted as zero. So is any input at or below the zero threshold, as for doubles.
- **Floats:** a 32-bit float converts to a double exactly, so it needs no rule.
- **Text:** a port may also take a decimal as text, for engines whose decimals have no fixed width, such as PostgreSQL's `numeric`. The same rule applies to the number the text spells.

Engine connectors call these typed adds for integer and decimal columns. The conformance suite's `convert` cases pin the results bit for bit.

## Text form

A sketch has one text form, for copying it between engines, languages, logs and tickets: its canonical bytes in standard Base64.

- **Alphabet:** the standard alphabet of RFC 4648 section 4, `A` to `Z`, `a` to `z`, `0` to `9`, `+` and `/`, with `=` padding. It is not the URL-safe alphabet.
- **Writers** emit the Base64 of the canonical bytes on a single line: no line breaks, no spaces, padding always present. Because the bytes are canonical, equal sketches have equal text.
- **Readers** first remove every space (U+0020), line feed (U+000A) and carriage return (U+000D), wherever they appear. What remains must be exactly the padded Base64 of some bytes: only alphabet characters, a length that is a multiple of 4, `=` only as the last one or two characters, and no stray bits in the last character before the padding. Anything else is an error.
- **Then the bytes are read as usual.** Every reject rule under Decoding applies, and so does the leniency: text that holds well-formed but non-canonical bytes is accepted. Empty text holds no bytes, which is a sketch that ends early.

The worked example's 14 bytes are `ASoQAQQABQB8AgcBKAA=` as text, and an empty sketch at m = 16 is `AQAQ`.

## Worked example

Ten values at m = 16 (s = 50, α ≈ 1%) encode to 14 bytes, with both stores in the sparse layout. The values are 1.0, 1.0, 1.0, 1.01, 1.03, 1.03, 1.05, 2.0, 0 and −1.5. With s = 50 they land in positive buckets 0 (four values), 1 (two), 2 (one) and 34 (one), negative bucket 20 (one), and the zero count (one).

| Bytes | Field | Meaning |
| --- | --- | --- |
| `01` | Version | 1 |
| `2a` | Flags | Binary 0010 1010: positive store code 1 (sparse), negative store code 1 (sparse), zero count present |
| `10` | Scaling factor | 16 (s = 50), one varint byte |
| `01` | Zero count | 1 |
| `04` | Positive k | 4 non-empty buckets |
| `00` | Positive first | Zigzag 0 = index 0 |
| `05 00 7c` | Positive gaps | Width 5; gaps 0, 0, 31 (indexes 1, 2, 34) |
| `02 07` | Positive counts − 1 | Width 2; 3, 1, 0, 0 (counts 4, 2, 1, 1) |
| `01` | Negative k | 1 non-empty bucket |
| `28` | Negative first | Zigzag 40 = index 20 |
| `00` | Negative counts − 1 | Width 0; one value, 0 (count 1) |

The dense layouts would have taken 12 bytes for the positive store (`23 00 03 54 00 00 00 00 00 00 01 04`, 35 buckets in three blocks) and 4 bytes for the negative store (`01 28 01 01`), so the encoder picked sparse for both.

The median query has N = 10 and rank r = 0.5 × 9 = 4.5. The walk passes the negative bucket (running total 1) and the zero count (2), then stops at positive bucket 0 (6). It returns v̂(0) ≈ 1.01; the true median lies between 1.0 and 1.01. Bucket 34 would return 1.9936 for the value 2.0, an error of 0.3%.

The sketch is at accuracy level 5, and its text form is `ASoQAQQABQB8AgcBKAA=`.

## Engine integration

Both engines store a sketch as plain bytes (BINARY in Spark, VARBINARY in Trino), and both run on the JVM, so one shared Java library can own the format and the two engines only wrap it. A sketch written by a Spark job is then readable by Trino byte for byte, which is the cross-engine gap that DataSketches users run into today. Spark 4.1 added DataSketches KLL quantile sketches, but Trino's DataSketches functions read only theta sketches, and KLL bounds the error in rank, not in value.

| Function | Kind | Returns | What it does |
| --- | --- | --- | --- |
| `euler_sketch_agg(value [, accuracy_level])` | Aggregate | Sketch | Builds a sketch from a numeric column. `accuracy_level` is a whole number from 1 to 16 and defaults to 5 (about 1%) |
| `euler_sketch_merge_agg(sketch)` | Aggregate | Sketch | Merges stored sketches, for example daily into monthly |
| `euler_sketch_merge(a, b)` | Scalar | Sketch | Merges two sketches |
| `euler_sketch_quantile(sketch, q)` | Scalar | DOUBLE | Value at quantile q, such as 0.5 for the median |
| `euler_sketch_quantiles(sketch, array)` | Scalar | Array of DOUBLE | Several quantiles in one decode |
| `euler_sketch_count(sketch)` | Scalar | BIGINT | Total number of values counted |
| `euler_sketch_accuracy(sketch)` | Scalar | DOUBLE | The relative accuracy α recovered from the stored factor, such as 0.0099997 at level 5 |
| `euler_sketch_accuracy_level(sketch)` | Scalar | INTEGER | The sketch's accuracy level, 1 to 16 |
| `euler_sketch_to_text(sketch)` | Scalar | Text | The sketch's text form: Base64 on one line |
| `euler_sketch_from_text(text)` | Scalar | Sketch | Reads a sketch back from its text form |

These ten functions, and the twelve under [Bounds, percentiles and tests in SQL](#bounds-percentiles-and-tests-in-sql), exist in every engine, with the same names, arguments and results. The engine cases of the conformance suite pin the rules below, and every plugin runs them through its own SQL.

- **Accuracy level, not scaling factor:** `euler_sketch_agg` takes an accuracy level, never m, and every connector's documentation shows the level table from [Accuracy vocabulary](#accuracy-vocabulary) next to the function. `euler_sketch_agg(x, 16)` asks for level 16, about 0.0005%, not for the scaling factor 16. The level must be a constant whole number from 1 to 16: a NULL level, a level that varies by row, or a value outside 1 to 16 is an error. An engine that can tell a constant from a column, as Spark can, rejects any level that is not a constant before it reads a row. A Trino function sees only row values, so Trino checks the level as rows arrive: a NULL, a value outside 1 to 16, or two rows of one group that disagree is an error, and a level column whose rows agree within each group is accepted. That is the only difference between Spark and Trino; what PostgreSQL does is under PostgreSQL below. Connectors build only ladder sketches, but they read, merge and query any valid sketch, on the ladder or off it.
- **Inputs:** `euler_sketch_agg` accepts any numeric type. Integer and decimal values go through the library's own conversion (see [Numeric inputs](#numeric-inputs)), never the engine's cast to double. NULL, NaN and infinite inputs are skipped, and so is a decimal too large for a double.
- **Building over nothing:** `euler_sketch_agg` over no rows, or over no countable values, returns NULL, not an empty sketch.
- **Merging:** `euler_sketch_merge_agg` skips NULL sketches. Over no rows, or only NULL sketches, it returns NULL, because there is no m to give an empty result. If at least one sketch went in, even an empty one, it returns a sketch merged by the usual rule, so empty inputs give an empty sketch that carries the coarsest m among them. A merge of factors that do not divide one another is an error. For `euler_sketch_merge_agg` that means any two of its inputs, empty ones included, whatever order they arrive in: factors 4, 6 and 2 fail together, even though merging 2 first would let each of the others fold into it. An aggregate therefore remembers every distinct factor it has seen, in its partial state too, so the same rows never succeed on one run and fail on another. Factors that all divide one another form a chain of at most 16, and ladder sketches always pass.
- **Scalar functions and NULL:** every scalar function, `euler_sketch_merge` included, returns NULL when any argument is NULL.
- **Quantiles:** a q that is NaN or outside 0 to 1 is an error, even for an empty sketch. `euler_sketch_quantile` on an empty sketch returns NULL. `euler_sketch_quantiles` returns an array with the input array's length and order: a NULL element gives NULL in that position, an empty array gives an empty array, an empty sketch gives NULL in every position, and a NaN or out-of-range element is an error for the whole call.
- **Malformed sketches:** bytes that a reader must reject (see Decoding) raise an error in every function that takes a sketch. They are never treated as NULL or as an empty sketch. `euler_sketch_from_text` raises the same error for text that is not valid Base64 or whose bytes are malformed.
- **Result types:** `euler_sketch_count` returns a signed 64-bit integer, which always fits because the format caps a sketch's total at 2⁶³ − 1. `euler_sketch_quantile` and `euler_sketch_accuracy` return a double, and `euler_sketch_quantiles` an array of doubles. `euler_sketch_accuracy_level` returns a 32-bit integer, or NULL for a sketch whose scaling factor is not a power of two, since such a sketch has no level.
- **Text:** `euler_sketch_to_text` returns the form under [Text form](#text-form), and `euler_sketch_from_text` returns the canonical bytes of the sketch it reads. In PostgreSQL the `eulersketch` type prints and parses this same form, and casts to and from `bytea`.
- **Spark:** native aggregates in the style of `approx_percentile`, which keep the sketch in memory across rows and serialize it only between stages. A typed `Aggregator` would do the same but cannot take the optional level or every numeric type cleanly, and the deprecated `UserDefinedAggregateFunction` re-serialized its buffer on every row. The plugin supports Spark 3.5, 4.0, 4.1, 4.2 and 4.3, registers the functions through `spark.sql.extensions`, and is described in [`spark/README.md`](../spark/README.md).
- **Trino:** a plugin registering the functions, with the aggregation state serialized in this format between stages. One build of the plugin, compiled against Trino 467, serves Trino 467 and later, and is tested on 467, 470, 475, 476, 477, 479, 480, 482 and 484: the current release and the versions that Starburst's long-term-support releases and Amazon EMR ship. It installs as a folder in the server's plugin directory and is described in [`trino/README.md`](../trino/README.md).
- **PostgreSQL:** an extension built on the Rust core with pgrx, adding an `eulersketch` column type and the same twenty-two functions, for PostgreSQL 15 to 19. It is described in [`postgres/README.md`](../postgres/README.md), and three things follow from PostgreSQL itself. The type checks a sketch's bytes when text is read or a `bytea` is cast, and stores them in canonical form, so a malformed sketch fails there, before any function sees it, whatever the function's other arguments are; that is the one place where a NULL argument does not give NULL first. PostgreSQL can tell a constant level from a column, and rejects any level that is not a constant, but it looks when the first row of a group arrives, so a query over no rows is not an error; called as a window function it cannot tell, and checks the level row by row as Trino does. There is one `euler_sketch_agg` for each numeric type, and a `numeric` of any length goes to the Rust core as its digits. The aggregates have combine, serialize and deserialize functions, so parallel queries and partitioned tables merge partial sketches. Self-hosted Postgres can install it; managed services such as RDS and Cloud SQL allow only extensions on their approved lists.
- **BigQuery (planned):** BigQuery runs no native code, but its JavaScript aggregate functions (initialState, aggregate, merge, finalize) can call WebAssembly. The Rust core compiles to WebAssembly and a JavaScript aggregate wraps it, over BYTES columns. WebAssembly's floating-point maths is exact IEEE 754, so it lands values in the same buckets as the JVM.
- **Declared accuracy:** neither Spark nor Trino has a parameterized type for this, so the accuracy level is an argument when building and lives in each sketch's header as m. A table property or column comment can record the intended level. Every level's factor divides the next one's, so sketches built at any two levels merge, at the coarser level.
- **Parquet and Iceberg:** the sketches go in an ordinary binary column. In the design benchmark, on a test table of 20,000 sketches averaging 199 bytes, page-level zstd shrank the sketch column by 12% at zstd compression levels 1 to 9, against 5% for Snappy and 6% for LZ4, and reads stayed fast with every codec. zstd at its default level is the recommended codec. Iceberg's Puffin statistics files could later carry this format as a registered blob type.

### Bounds, percentiles and tests in SQL

Twelve more functions exist in every engine beside the ten above, and the engine cases of the conformance suite pin them the same way.

| Function | Kind | Returns | What it does |
| --- | --- | --- | --- |
| `euler_approx_percentile(value, q [, accuracy_level])` | Aggregate | DOUBLE | Builds a sketch from a numeric column and returns its quantile q in one call |
| `euler_approx_percentiles(value, array [, accuracy_level])` | Aggregate | Array of DOUBLE | The same, for several quantiles from one sketch |
| `euler_sketch_rank_bounds(sketch, value)` | Scalar | Two DOUBLEs: lower, upper | The certain range that holds the fraction of values at or below `value` |
| `euler_sketch_count_between_bounds(sketch, low, high)` | Scalar | Two BIGINTs: lower, upper | The certain range that holds the number of values above `low` and at or below `high` |
| `euler_sketch_quantile_with_bounds(sketch, q)` | Scalar | Five DOUBLEs: value, value_lower, value_upper, rank_lower, rank_upper | The quantile with the bounds on its value and on its rank |
| `euler_sketch_sum(sketch)` | Scalar | DOUBLE | The estimated sum of the values |
| `euler_sketch_mean(sketch)` | Scalar | DOUBLE | The estimated mean of the values |
| `euler_sketch_sum_with_bounds(sketch)` | Scalar | Three DOUBLEs: value, lower, upper | The estimated sum with bounds that always contain the true sum |
| `euler_sketch_mean_with_bounds(sketch)` | Scalar | Three DOUBLEs: value, lower, upper | The estimated mean with bounds that always contain the true mean |
| `euler_sketch_subtract(a, b)` | Scalar | Sketch | Removes sketch b's counts from sketch a |
| `euler_sketch_ab_mann_whitney(a, b)` | Scalar | Four DOUBLEs: probability, probability_lower, probability_upper, p_value | Tests whether values of sketch a tend to be larger than values of sketch b |
| `euler_sketch_ab_threshold_test(a, b, threshold)` | Scalar | Three DOUBLEs: share_a, share_b, p_value | Tests whether the share of values above `threshold` differs between the two sketches |

- **One-call percentiles:** `euler_approx_percentile(value, q, accuracy_level)` returns exactly what `euler_sketch_quantile(euler_sketch_agg(value, accuracy_level), q)` returns, and `euler_approx_percentiles` what `euler_sketch_quantiles` over the same aggregate returns. Every rule of those functions carries over: the inputs and their conversion, the level and its default of 5, NULL over no countable values, the checks on q, NULL for a NULL q or a NULL array, and the rules for the array. q is a fraction from 0 to 1, never a percentage from 0 to 100, and the result is always a double, whatever the input type. The names differ from the `euler_sketch_` functions on purpose: nothing here takes or returns a sketch.
- **q is a constant:** q and the array must be constants, like the level, and an engine checks them the way it checks the level. Trino checks row by row and accepts values that agree within a group, and PostgreSQL does the same where the function is called as a window function.
- **One sketch, several percentiles:** two `euler_approx_percentile` calls in one query build two sketches. Every connector's documentation points to the array form for several percentiles, and to `euler_sketch_agg` for anything that will be stored: a stored percentile cannot be merged, a stored sketch can.
- **Bounds, sum and mean:** the bounds, sum and mean functions follow [Bounds, sums and subtraction](#bounds-sums-and-subtraction). Results with several fields are a struct in Spark, a ROW in Trino and a row with named columns in PostgreSQL, with the field names of the table above.
- **Two-sample tests:** `euler_sketch_ab_mann_whitney` and `euler_sketch_ab_threshold_test` follow [Two-sample tests](#two-sample-tests). The functions carry `ab` in their names because they compare two groups, as an A/B experiment does. The `p_value` field is NULL where that section says so, while the other fields are still returned. Whether a sketch holds one value per user or one per event is decided by whoever builds it, and the connectors' documentation gives worked examples of both.
- **Thresholds and NULL:** in `euler_sketch_count_between_bounds`, a NULL `low` or `high` means no limit on that side, the same as −∞ or +∞. That is the one exception to the rule that a NULL argument gives NULL; a NULL sketch still gives NULL.
- **Empty sketches:** `euler_sketch_rank_bounds`, `euler_sketch_quantile_with_bounds` and the four sum and mean functions return NULL for an empty sketch, and `euler_sketch_count_between_bounds` returns 0 and 0.
- **Sums are estimates:** every connector's documentation says that `euler_sketch_sum` and `euler_sketch_mean` are within α, not exact, shows the column of ones that sums 1% high at level 5, and points to an ordinary SUM column where an exact total matters.
- **Errors:** a NaN `value` or threshold, and `low` above `high`, are errors. `euler_sketch_subtract` fails when the factors do not divide one another or when a count would go negative. `euler_sketch_sum` and `euler_sketch_sum_with_bounds` fail when the result is too large for a double.

## Repository and implementations

EulerSketch lives in one public repository, [Dimensional-Strategy-Associates/euler-sketch](https://github.com/Dimensional-Strategy-Associates/euler-sketch), licensed Apache 2.0, with the core libraries and the engine plugins side by side. Every part depends on as little as it can: the core libraries use only their language's standard library.

| Part | Language | Role |
| --- | --- | --- |
| Core library | Java 8 or later | Reference implementation: the general and ladder sketch classes, encoding, decoding, merging, queries, numeric conversion and the text form |
| Rust port | Rust | Native speed outside the JVM; the base of the PostgreSQL extension and, compiled to WebAssembly, of the BigQuery functions |
| Python port (pure) | Pure Python, standard library only | Not built for speed. It runs anywhere Python does, for emergency portability, and is the easiest way to read how the code and the byte format work |
| Python port (high-performance) | Python bindings over the Rust port (PyO3), shipped as prebuilt wheels | For Python in high-performance computing: builds, merges and queries sketches from whole NumPy arrays in one call, with no per-value Python loop. Less portable, since each platform needs a compiled wheel. Same API as the pure port, so code can switch between them |
| Spark plugin | Scala, on the core library | The `euler_sketch_` aggregates and functions over BINARY, for Spark 3.5 to 4.3 |
| Trino plugin | Java, on the core library | The same functions over VARBINARY, for Trino 467 to 484 |
| PostgreSQL extension | Rust with pgrx, on the Rust port | An `eulersketch` column type and the same functions, for PostgreSQL 15 to 19 |
| BigQuery functions (planned) | JavaScript wrapping the Rust port compiled to WebAssembly | The same aggregates and functions over BYTES |
| Conformance suite | Language-neutral files | Inputs, encoded sketches, expected quantiles, conversions, text forms and raw `log` and `exp` vectors that every implementation must reproduce bit for bit, and SQL-level cases that every engine plugin must reproduce |

- **One format, many implementations:** the Java library is the reference. A port counts as compliant only when it passes the whole conformance suite, in both directions: it decodes the reference bytes and its own encoder writes them back identically.
- **The logarithm outside the JVM:** Java's `StrictMath.log` follows fdlibm, while Python's `math.log` and Rust's `ln` call the platform math library, which can differ in the last bit. A value sitting on a bucket boundary could then land in the neighbouring bucket. So each port carries its own copy of fdlibm's log, built without fast-math or fused multiply-add, and the conformance suite includes boundary values to prove the match. Pure Python suits this well: every float operation is a correctly rounded IEEE 754 double with no fused multiply-add, so a line-for-line port of fdlibm matches StrictMath.log exactly.

## Out of scope for v1

Each feature left out of v1 has a reserved bit, a reserved value or the version byte waiting for it, so a later version can add it while still reading every v1 sketch.

| Feature | Why not in v1 | How a later version adds it |
| --- | --- | --- |
| Weighted values | Almost every Spark and Trino workload adds values with weight 1 | Flag bit 0 marks double counts; the stores could reuse DDSketch's compact encoding |
| Counts of 2⁵⁶ or more | About 72 quadrillion values in one bucket | Widths 57–63 are reserved for an escape, or a later packer accepts widths up to 64 |
| PFOR and larger blocks | About 0–6% smaller on average, and larger on some distributions | Store code 3, reserved for a third layout, or a new version number |
| Bounded memory | At 1% a store spans at most about 70,900 buckets across the whole double range, so growth is capped already | A collapsing rule recorded in the header |
| Exact min, max and sum | Not needed for the quantile guarantee, and a floating-point sum depends on merge order, so the same data could encode differently. They are better kept in their own columns | Not planned (see [Future work](#future-work)). Flag bits 6 and 7 stay reserved |

Readers for a later version must still read v1. A v1 reader rejects any sketch whose version byte is not 1, so a newer sketch fails cleanly instead of being misread.

## Future work

These functions fit the format as it is and are candidates for a later release. None is designed yet.

| Function | What it would answer | Notes |
| --- | --- | --- |
| Coarsen a sketch to a lower accuracy level | Shrinking old sketches for long retention | Exact: it is the fold that merging already performs |
| Bucket export | The buckets as lower edge, upper edge and count, for plotting a histogram | Counts are exact; the edges would use the value bounds rule |
| Trimmed or winsorized mean | The mean of the values between two quantiles | Builds on the sum and mean |
| Kolmogorov-Smirnov test | Whether two sketches differ anywhere in their distributions, from the largest gap between them | The gap at every bucket edge is exact, so the test is valid and conservative |
| Confidence interval for a quantile | A range for a quantile, or for the difference of two, from order statistics | Ranks are exact; each end is within α |

A standard deviation function is not planned for now and may be added later: from buckets its error is bounded by α times the root mean square of the values, which is no fixed share of the standard deviation itself.

**Not planned**

| Idea | Why not |
| --- | --- |
| Exact min, max and sum inside the sketch | They belong in their own columns, where storage metadata and column statistics can use them |
| Minimum and maximum as named functions | Quantiles 0 and 1 already return them within α, and a function called min that is not exact would mislead |
| Rescaling a sketch, for a change of unit | A unit change is almost never a whole number of buckets, so it would break the guarantee |
| Weighted values | Almost every workload adds values with weight 1 |
| Sum of squares or other moments inside the sketch | A test on means needs exact moments, which belong in their own columns beside the sketch, as the exact sum does |
| Ratio metrics and variance reduction for experiments | They serve tests on means, which this project leaves to plain columns. The two-sample tests here do not need them |

## Open questions

None at this time.
