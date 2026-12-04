# EulerSketch v1 Product Specification

2026-11-30, revised 2026-12-04 · John Souza

## Overview

EulerSketch v1 stores a relative-error quantile sketch as integer bucket counts, bit-packed in blocks of 16, with each store laid out densely or sparsely, whichever is smaller. At 1% accuracy and 10M values a sketch averages about 704 bytes across five smooth distributions, 6.8× smaller than DDSketch's protobuf encoding (4,779 bytes).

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

EulerSketch keeps this mapping unchanged (see [Index mapping](#index-mapping)). What it changes serves two aims. First, several small storage savings add up: integer counts instead of doubles, bit-packing in blocks of 16, a dense or sparse layout per store and a header of only 3 bytes at common accuracies together make a sketch about 6.8× smaller than DDSketch's protobuf encoding. Second, the design favors general-purpose use and interoperability: a whole-number m, with every power of two an accuracy level (16 is 1%), lets sketches at levels that divide each other merge, and one byte format with one portable logarithm lets Spark, Trino and other big data engines read, write and merge each other's sketches identically.

## Design decisions

The measured choices below were tested in the [format benchmark](https://claude.ai/artifact/DwNDvRmbZbCe3m2i9tUw1D) against DDSketch's own encodings, using Datadog's sketches-go library, 9 distributions and sketches of 1K to 100M values. Throughout, EulerSketch sets reasonable constraints so it can optimize for real-world use. Several limits below, such as the cap on m and the 56-bit count limit, are practical choices, not mathematical ones.

| Decision | v1 choice | Evidence |
| --- | --- | --- |
| Count type | Unsigned integers | Real Spark and Trino workloads almost always add values with weight 1. Doubles cost 8 bytes per bucket. |
| Count encoding | Bit-packed in blocks of 16, one width byte per block | Smaller than varints and DDSketch's encodings at 1% accuracy for every size from 1K to 100M: 704 B at 10M values, against 1,050 B for varints and 1,286 B for DDSketch compact. |
| Block size | 16 | Blocks of 8, 32, 64, 128 and 256 were all larger at 1%; 128 adds about 15%. |
| Bucket layout | Dense or sparse per store, flagged in the header | Columns of small integers stay sparse at any size: sparse takes 39% of dense at 1% accuracy and 15% at 0.1%. Long-tailed integer data (Zipf) saves 12–19% at 1%; smooth distributions stay dense. The flag costs no extra bytes. |
| Mapping parameter | A whole-number scaling factor m, stored as a varint (1 byte up to m = 127); buckets use s = 3.125 m | Whole-number factors let a sketch merge with any sketch whose factor divides its own, at the coarser accuracy. Storing the factor keeps Spark and Trino on identical bucket boundaries; computing it would cost only about 9 ns per load. The constant 3.125 is exact in binary and puts the 1% level at m = 16, so every power of two from 1 (about 16%) to 32,768 (0.0005%) is a useful level. As a varint, m takes 1 byte at every level from 16% to 0.25%, so the header is 3 bytes instead of 6: 9–13% smaller for sketches of 1 to 100 values, though zstd in Parquet already compresses the repeated header bytes away. |
| Scaling factor cap | m from 1 to 32,768 (s up to 102,400, about 0.0005%) | A practical limit, not a mathematical one: the mapping works up to about m = 920,000 before indexes overflow 32 bits. Each level past the cap would need about half a million to a million buckets per decade of values, more than exact methods cost, and few measurements carry six significant digits. Raising the cap later would make v1 readers reject the new sketches, so it is set once, here. |
| Count limit | 2⁵⁶ − 1 per bucket, no escape | That is about 72 quadrillion values in one bucket. |
| Outliers (PFOR) | Not in v1 | On average 0–6% smaller at 1% accuracy (most at small sizes) and about 3% at 0.1%; by distribution it ranged from 24% smaller (price points) to 14% larger (small integers), for a much larger spec. |
| Accuracy levels | Any whole m in the format; a general library class plus a ladder subclass (m = 2ᵏ, 1 to 32,768) | The ladder guarantees that any two sketches merge; the general class keeps other levels possible. |
| Summary values | None in v1: no exact min, max or sum | Keeps every sketch minimal. Quantiles 0 and 1 still return bucket estimates within the accuracy guarantee, and a later version can add summary values behind reserved flag bits. |
| Validation | No magic byte; readers accept non-canonical sketches, writers produce only canonical ones | The version byte and strict checks already reject stray data, and lenient readers stay robust to other implementations. |
| Name and license | EulerSketch, with euler_sketch_ functions; Apache 2.0 | The prefix follows Spark's hll_sketch_ functions. Apache 2.0 matches Spark, Trino, Iceberg and DataSketches and includes a patent grant. |
| Logarithm | fdlibm's log and exp everywhere: StrictMath.log and StrictMath.exp in Java, a port of the same algorithm in every other language | On JDK 21 it adds about 1 ns per value: 8.0 against 7.0 ns per ingested value with Math.log (13%). Over 50M test values the two logs differed in the last bit 0.45% of the time; no bucket changed, but agreement was not guaranteed. A fast log with an exact recheck near boundaries was slower, at 9.3 ns. |

Decoding takes about 2–3 µs per sketch in Go for every candidate format except DDSketch's compact encoding (about 4 µs), so these choices trade storage and simplicity, not read speed. Adding values costs about 11–12 ns per value in Go and about 8 ns in Java with StrictMath.log, whatever the storage format, since counts stay in memory and are encoded once.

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
- **Choosing m:** a writer asked for accuracy α uses the smallest whole m from 1 to 32,768 whose own accuracy α(m) is at most α. α(m) is the accuracy a sketch with that factor reports, computed by the exact steps below: s = m × 3.125, γ = exp(1.0 / s), α(m) = (γ − 1.0) / (γ + 1.0). The test is the plain double comparison α(m) ≤ α, so asking for the accuracy a level itself reports gives back that level. α(m) falls strictly as m grows, in double arithmetic as well as on paper, so any search finds the same m; a binary search takes about 15 calls to exp. The closed form ceil(0.32 / ln((1 + α) / (1 − α))) describes the math and makes a good first guess, but it is not the rule: rounding inside it lands one too high for 10 of the 16 ladder levels' own accuracies, m = 16 included. A requested α that is NaN, 0 or less, or 1 or more is an error, and so is one below α(32,768), about 0.00049%, which no allowed m satisfies; a writer never clamps the request to the nearest allowed m. Any α from α(1), about 15.9%, up to just under 1 gives m = 1. The recommended ladder is the powers of two, m = 1, 2, 4 … 32,768: about 16%, 8%, 4%, 2%, 1% (m = 16), 0.5%, 0.25% and finer, 16 levels in all. Each divides the next, so every level merges into every coarser one. Because levels differ by powers of two, s scales exactly too, so folding a sketch to a coarser level puts every value in the same bucket that a sketch built at that level would (apart from values near 10⁻³⁰⁸). The shared library has a general sketch class that accepts any whole m, and a ladder subclass built on it that accepts only the ladder levels, so any two of its sketches can merge.
- **Negative values:** v < 0 goes to bucket floor(ln|v| × s) of a separate negative store.
- **Zero:** any |v| ≤ γ × 2.2250738585072014 × 10⁻³⁰⁸ (the smallest normal double times γ) counts in the zero count, including exact 0 and −0.
- **NaN and infinities:** never counted. Engines skip them as they skip NULL.
- **The logarithm:** JVM implementations use `StrictMath.log`, not `Math.log`, so Spark and Trino assign every value to the same bucket. A last-bit difference in the log only matters for values within one rounding step of a bucket boundary; it can move them to the adjacent bucket but never breaks a merge. Every other language implements fdlibm's log, the algorithm behind StrictMath.log, with plain IEEE arithmetic in the same order and no fused multiply-add, so all implementations agree bit for bit.
- **Quantile values:** each sketch computes c = (2 × γ) / (γ + 1) once, then v̂(i) = exp(i / s) × c, with i converted exactly to a double and i / s a single division; α is (γ − 1) / (γ + 1). exp is fdlibm's (StrictMath.exp in Java). The zero threshold uses the same γ. In the highest buckets the product can overflow: for about half of all m, m = 16 included, exp(hi / s) × c is infinite even though the bucket holds finite values. Whenever the product is infinite, v̂(i) is the largest finite double, 1.7976931348623157 × 10³⁰⁸, which is still within α of every value in the bucket. Quantile results and the reported accuracy then also agree bit for bit across implementations.
- **Exact steps (normative):** all arithmetic is IEEE 754 double precision, rounding to nearest even, with no fused multiply-add. Per sketch: s = m × 3.125; γ = exp(1.0 / s); the zero threshold t = γ × 2.2250738585072014e-308; c = (2.0 × γ) / (γ + 1.0). Per value: skip NaN and infinities; if |v| ≤ t, count it as zero; otherwise i = floor(log(|v|) × s), one multiply and then floor, in the positive or negative store by sign. Per query: v̂(i) = exp(i / s) × c, replaced by 1.7976931348623157e308 when that product is infinite. The reported accuracy is α(m) = (γ − 1.0) / (γ + 1.0), and a requested accuracy α maps to the smallest m from 1 to 32,768 with α(m) ≤ α. The valid index range is lo = floor(log(2.2250738585072014e-308) × s) to hi = floor(log(1.7976931348623157e308) × s). log and exp are fdlibm 5.3's e_log.c and e_exp.c, which Java's StrictMath.log and StrictMath.exp implement. The interval γ^i ≤ |v| < γ^(i+1) and the form γ^i(1 + α) only describe the math: assigning buckets by comparing against bucket edges, or computing v̂ with a power function, gives different last bits.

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

Sizing both layouts in one pass and writing only the smaller takes about 2.1 µs per sketch at 1% accuracy, against 5.7 µs for writing both and 0.8 µs for dense alone, and the bytes are identical. At 0.1% accuracy the figures are 21, 39 and 6.3 µs.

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

## Engine integration

Both engines store a sketch as plain bytes (BINARY in Spark, VARBINARY in Trino), and both run on the JVM, so one shared Java library can own the format and the two engines only wrap it. A sketch written by a Spark job is then readable by Trino byte for byte, which is the cross-engine gap that DataSketches users run into today. Spark 4.1 added DataSketches KLL quantile sketches, but Trino's DataSketches functions read only theta sketches, and KLL bounds the error in rank, not in value.

| Function | Kind | What it does |
| --- | --- | --- |
| `euler_sketch_agg(value [, m])` | Aggregate | Builds a sketch from a numeric column; m defaults to 16 (about 1%) and must be a power of two from 1 to 32,768 |
| `euler_sketch_merge_agg(sketch)` | Aggregate | Merges stored sketches, for example daily into monthly |
| `euler_sketch_merge(a, b)` | Scalar | Merges two sketches |
| `euler_sketch_quantile(sketch, q)` | Scalar | Value at quantile q, such as 0.5 for the median |
| `euler_sketch_quantiles(sketch, array)` | Scalar | Several quantiles in one decode |
| `euler_sketch_count(sketch)` | Scalar | Total number of values counted |
| `euler_sketch_accuracy(sketch)` | Scalar | The relative accuracy recovered from the stored factor |

- **NULLs, inputs and errors (every engine):** inputs of any numeric type are converted to the nearest double first. NULL, NaN and infinite inputs are skipped, and `euler_sketch_agg` over no countable values returns NULL, not an empty sketch. `euler_sketch_merge_agg` skips NULL sketches. Scalar functions, `euler_sketch_merge` included, return NULL when any argument is NULL. A q that is NaN or outside 0 to 1, or a merge of factors that do not divide, raises an error.
- **Spark:** a native aggregate in the style of `approx_percentile`, which keeps the sketch in memory across rows and serializes it only between stages. A typed `Aggregator` registered with `functions.udaf` works the same way and is a simpler option; only the deprecated `UserDefinedAggregateFunction` re-serialized its buffer on every row.
- **Trino:** a plugin registering the functions, with the aggregation state serialized in this format between stages.
- **PostgreSQL (planned):** an extension built on the Rust core with pgrx, adding an `eulersketch` column type and the same functions. Its aggregates include a combine function, so parallel queries merge partial sketches. Self-hosted Postgres can install it; managed services such as RDS and Cloud SQL allow only extensions on their approved lists.
- **BigQuery (planned):** BigQuery runs no native code, but its JavaScript aggregate functions (initialState, aggregate, merge, finalize) can call WebAssembly. The Rust core compiles to WebAssembly and a JavaScript aggregate wraps it, over BYTES columns. WebAssembly's floating-point maths is exact IEEE 754, so it lands values in the same buckets as the JVM.
- **Declared accuracy:** neither Spark nor Trino has a parameterized type for this, so the accuracy is an argument when building and lives in each sketch's header. A table property or column comment can record the intended accuracy; sketches merge across levels only when one factor divides the other, so the power-of-two ladder 1, 2, 4 … 32,768 keeps every level mergeable.
- **Parquet and Iceberg:** the sketches go in an ordinary binary column. On a test table of 20,000 sketches averaging 199 bytes, page-level zstd shrank the sketch column by 12% at levels 1 to 9, against 5% for Snappy and 6% for LZ4, and reads stayed fast with every codec. zstd at its default level is the recommended codec. Iceberg's Puffin statistics files could later carry this format as a registered blob type.

## Repository and implementations

EulerSketch will ship as a new public repository under the author's company GitHub organization, licensed Apache 2.0, with the core libraries and the engine plugins side by side.

| Part | Language | Role |
| --- | --- | --- |
| Core library | Java | Reference implementation: the general and ladder sketch classes, encoding, decoding, merging and queries |
| Rust port | Rust | Native speed outside the JVM; the base of the PostgreSQL extension and, compiled to WebAssembly, of the BigQuery functions |
| Python port (pure) | Pure Python, standard library only | Not built for speed. It runs anywhere Python does, for emergency portability, and is the easiest way to read how the code and the byte format work |
| Python port (high-performance) | Python bindings over the Rust port (PyO3), shipped as prebuilt wheels | For Python in high-performance computing: builds, merges and queries sketches from whole NumPy arrays in one call, with no per-value Python loop. Less portable, since each platform needs a compiled wheel. Same API as the pure port, so code can switch between them |
| Spark plugin | Scala or Java, on the core library | The `euler_sketch_` aggregates and functions over BINARY |
| Trino plugin | Java, on the core library | The same functions over VARBINARY |
| PostgreSQL extension (planned) | Rust with pgrx, on the Rust port | An eulersketch column type and the same functions |
| BigQuery functions (planned) | JavaScript wrapping the Rust port compiled to WebAssembly | The same aggregates and functions over BYTES |
| Conformance suite | Language-neutral files | Inputs, encoded sketches and expected quantiles that every implementation must reproduce byte for byte |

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
| Exact min, max and sum | Not needed for the quantile guarantee, and a floating-point sum depends on merge order, so the same data could encode differently | Optional fields behind reserved flag bit 6 or 7, with the sum kept exactly mergeable |

Readers for a later version must still read v1. A v1 reader rejects any sketch whose version byte is not 1, so a newer sketch fails cleanly instead of being misread.

## Open questions

None at this time.
