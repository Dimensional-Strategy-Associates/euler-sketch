# Research notes: the math behind the decisions

The derivations behind three decisions: why there is no standard-deviation function, why tests on means are left to plain columns, and why the two shipped tests stay valid on bucketed data. Each result is shown with its math and, where the public benchmark measured it, with the measured number.

**Read this when** you want to check the reasoning for one of those decisions, or are considering a function that would compute a statistic from bucket counts.

**Applies to:** EulerSketch 0.1.0 (in development, not yet released).

- **Up:** [Design goals and rationale](../DESIGN.md)
- **Related:** [Prior art](prior-art.md) · [A/B experiments from stored sketches](../patterns/ab-tests.md) · [Limits and gotchas](../usage/limits.md)
- **Deeper:** [Two-sample tests (spec)](../SPEC.md#two-sample-tests) · [Bounds, sums and subtraction (spec)](../SPEC.md#bounds-sums-and-subtraction) · [Two-sample test results (benchmark)](../../benchmarks/RESULTS.md#two-sample-tests) · [Standard deviation results (benchmark)](../../benchmarks/RESULTS.md#standard-deviation-from-buckets)

## Notation

A sketch with accuracy α reports every value x as its bucket's value v̂, with |v̂ − x| ≤ α |x|. At accuracy level 5, α is about 0.01. For a set of n values, σ is the standard deviation, RMS is the root mean square √(Σx² / n), and CV = σ / |mean| is the coefficient of variation.

## Standard deviation from buckets

### Only an absolute bound is possible

Write the values as a vector x and the bucket values as v̂. The standard deviation is the length of the centred vector divided by √n: σ(x) = ‖Px‖ / √n, where P subtracts the mean from every entry. P is a projection, so it never lengthens a vector. Then, by the triangle inequality:

```math
|\hat\sigma - \sigma| = \frac{\bigl|\,\lVert P\hat v\rVert - \lVert Px\rVert\,\bigr|}{\sqrt n} \le \frac{\lVert P(\hat v - x)\rVert}{\sqrt n} \le \frac{\lVert \hat v - x\rVert}{\sqrt n} \le \alpha\,\frac{\lVert x\rVert}{\sqrt n} = \alpha \cdot \mathrm{RMS}(x)
```

So a standard deviation computed from the buckets is never off by more than α times the root mean square of the data. Since RMS² = mean² + σ², that bound as a share of σ is

```math
\frac{|\hat\sigma - \sigma|}{\sigma} \le \alpha \sqrt{1 + \frac{1}{\mathrm{CV}^2}}
```

At level 5 that is about 1.4% when CV = 1, about 10% when CV = 0.1 and about 100% when CV = 0.01. The bound is relative to the size of the values, not to their spread, so data that is narrow compared with its mean has no useful guarantee.

### No method that uses only bucket counts can do better

Take one million copies of 100.0, and one million values spread evenly from 100.0 to 100.5. At level 5 the bucket that holds 100 runs from about 99.48 to about 101.49, so every value of both columns lands in that one bucket, and the two columns encode to the same bytes. One column has σ = 0 and the other has σ of about 0.14. Any function of the bytes returns the same number for both, so it is badly wrong for at least one. A finer level only moves the same example to a smaller scale.

### Typical error is far smaller than the bound

When values are spread smoothly across each bucket, the errors of individual values have both signs and largely cancel, and what remains is of order α² rather than α. Discrete data does not cancel this way, because every copy of a value gets the same error.

The benchmark computed a bucket-only standard deviation, outside the library, to measure this. EulerSketch has no such function.

| Dataset | Level | CV | True std dev | From buckets | Relative error | Bound |
| --- | --- | --- | --- | --- | --- | --- |
| `uniform_0_1000` | 5 | 0.578 | 289 | 289 | 0.0114% | 2.00% |
| `uniform_0_1000` | 8 | 0.578 | 289 | 289 | 0.000182% | 0.25% |
| `exponential_100` | 5 | 0.999 | 99.844 | 99.843 | 0.00075% | 1.41% |
| `exponential_100` | 8 | 0.999 | 99.844 | 99.844 | 0.000456% | 0.18% |
| `lognormal_0_1` | 5 | 1.31 | 2.1591 | 2.1591 | 0.000757% | 1.26% |
| `lognormal_0_1` | 8 | 1.31 | 2.1591 | 2.1591 | 0.0014% | 0.16% |
| `normal_100_30` | 5 | 0.3 | 30.036 | 30.043 | 0.0228% | 3.48% |
| `normal_100_30` | 8 | 0.3 | 30.036 | 30.037 | 0.000157% | 0.43% |
| `normal_100_10` | 5 | 0.0999 | 9.9939 | 10.011 | 0.17% | 10.1% |
| `normal_100_10` | 8 | 0.0999 | 9.9939 | 9.9941 | 0.0024% | 1.26% |
| `normal_100_1` | 5 | 0.01 | 1.0006 | 1.1523 | 15.2% | 99.9% |
| `normal_100_1` | 8 | 0.01 | 1.0006 | 1.0033 | 0.27% | 12.5% |
| `price_points` | 5 | 1.03 | 19.935 | 20.006 | 0.36% | 1.39% |
| `price_points` | 8 | 1.03 | 19.935 | 19.954 | 0.0959% | 0.17% |
| `poisson_5` | 5 | 0.447 | 2.2347 | 2.23 | 0.21% | 2.45% |
| `poisson_5` | 8 | 0.447 | 2.2347 | 2.2339 | 0.037% | 0.31% |
| `one_bucket_spread` | 5 | 0.00144 | 0.14439 | 6.0994e-10 | 100.0% | 694.3% |
| `one_bucket_spread` | 8 | 0.00144 | 0.14439 | 0.13927 | 3.54% | 86.8% |

The low-CV rows are the ones the bound warns about. Full results: [standard deviation from buckets (benchmark)](../../benchmarks/RESULTS.md#standard-deviation-from-buckets).

### What a future function would need

The same inequality gives certain bounds computable from the sketch alone: σ̂ ± α / (1 − α) × RMS(v̂), since ‖x‖ ≤ ‖v̂‖ / (1 − α). A standard-deviation function, if one is added, should return those bounds with its estimate, as the sum and the mean do.

## A difference of means is blurry at sketch accuracy

For one arm, the mean of the bucket values differs from the true mean by at most the mean of the individual errors:

```math
\bigl|\operatorname{mean}(\hat v) - \operatorname{mean}(x)\bigr| \le \operatorname{mean}|\hat v - x| \le \alpha \cdot \operatorname{mean}|x|
```

A difference of two arms' means can therefore be off by α × (mean|x| of A + mean|x| of B): for positive data, about 2α of the mean, or 2% at level 5. Real A/B effects are often 0.5% to 2% of the mean, the same size as the possible error.

A t-test on bucket values is still a valid test of "the two arms have the same distribution", because bucketing treats both arms alike. What it loses is the ability to see small differences. The clearest case is discrete data. The benchmark's price pair moves a price from 9.99 to 10.03 for 1% of users. At level 5 both prices share a bucket, so the two arms' sketches are built from the same bucket values and no statistic can tell them apart. At level 8 the prices are in different buckets.

| Pair | Level | Mann-Whitney p, raw | Mann-Whitney p, sketch | Threshold p, raw | Threshold p, sketch | Raw shares above (A / B) | Sketch shares above (A / B) |
| --- | --- | --- | --- | --- | --- | --- | --- |
| `pair_price_change` | 5 | 0.00236 | 0.993 | 7.24e-15 | 0.445 | 29.9% / 31.0% | 29.9% / 30.0% |
| `pair_price_change` | 8 | 0.00236 | 0.00236 | 7.24e-15 | 7.24e-15 | 29.9% / 31.0% | 29.9% / 31.0% |
| `pair_price_change` | 11 | 0.00236 | 0.00236 | 7.24e-15 | 7.24e-15 | 29.9% / 31.0% | 29.9% / 31.0% |

Count, sum and sum of squares as plain columns give the exact mean and variance and merge with SUM. The subtraction in the variance formula, Σx² − (Σx)² / n, loses precision in doubles only when the CV is very small, below about 10⁻⁶. That is why the decision is to keep tests on means outside the sketch: the plain columns are exact and cost 24 bytes.

Putting the moments inside the sketch was turned down for a different reason. A floating-point sum depends on the order of additions, so the same data merged in a different order would give different bytes. Exact whole-number accumulators would keep the bytes equal, at the cost of a much larger small sketch and wide-integer arithmetic on every add.

## Why rank-based tests survive bucketing

### The principle

Bucketing is one fixed rule applied to both arms. If the two arms have the same distribution, their bucket counts have the same distribution too. A test computed from the counts is then an ordinary test on discrete data, and it rejects a true "no difference" no more often than its nominal rate. Bucketing can only cost power, and only for differences smaller than a bucket.

The benchmark measured the false-positive rate with identical arms, on raw values and on sketches:

| Pair | Unit | Values per arm | Trials | Test | Raw values | Level 5 | Level 8 | Level 11 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| `pair_identical` | independent values | 2,000 | 3,000 | Mann-Whitney | 4.47% | 4.47% | 4.47% | 4.47% |
| `pair_identical` | independent values | 2,000 | 3,000 | Threshold | 4.57% | 4.93% | 4.57% | 4.57% |
| `pair_identical_normal` | independent values | 2,000 | 3,000 | Mann-Whitney | 5.40% | 5.40% | 5.37% | 5.40% |
| `pair_identical_normal` | independent values | 2,000 | 3,000 | Threshold | 5.93% | 5.43% | 5.53% | 5.83% |
| `pair_identical_poisson` | independent values | 2,000 | 3,000 | Mann-Whitney | 5.17% | 5.17% | 5.17% | 5.17% |
| `pair_identical_poisson` | independent values | 2,000 | 3,000 | Threshold | 5.37% | 5.37% | 5.37% | 5.37% |
| `pair_clustered` | one value per event | 2,000 | 3,000 | Mann-Whitney | 50.9% | 50.9% | 50.9% | 50.9% |
| `pair_clustered` | one value per event | 2,000 | 3,000 | Threshold | 46.0% | 46.2% | 46.2% | 46.0% |
| `pair_clustered` | one value per user | 2,000 | 3,000 | Mann-Whitney | 4.87% | 4.93% | 4.87% | 4.87% |
| `pair_clustered` | one value per user | 2,000 | 3,000 | Threshold | 5.07% | 4.97% | 5.03% | 5.10% |

### The threshold test is exact

The counts on each side of a bucket edge are exact. So the two-proportion test at a bucket edge has exactly the p-value the raw values would give for the same split. The only approximation is where the split is: at the top of the threshold's bucket, at most a factor γ, about 2α, above the threshold asked for.

### Mann-Whitney: what bucketing changes

The Mann-Whitney statistic counts pairs, one value from each arm, by which value is larger. A pair of values in different buckets is ordered with certainty. A pair in the same bucket cannot be ordered and is counted as a tie, which gives the standard tie-corrected test on the bucketed values.

With n_A and n_B values, U_low the number of pairs certainly ordered A above B, and T the number of pairs sharing a bucket, the probability that A's value is the larger lies between

```math
\frac{U_{\text{low}}}{n_A n_B} \quad\text{and}\quad \frac{U_{\text{low}} + T}{n_A n_B}
```

and the function reports the midpoint. Its error is therefore at most half the share of pairs that share a bucket, T / (2 n_A n_B).

**How large that is.** For lognormal data whose logarithm has standard deviation τ, the difference of two independent log-values is normal with standard deviation τ√2, with density 1 / (2τ√π) at zero. A bucket is 1/s wide in log space, and 1/s is about 2α, so the share of pairs in the same bucket is about 2α / (2τ√π), and half of it is

```math
\frac{\alpha}{2\sqrt{\pi}\,\tau}
```

At level 5 with τ = 1 that is about 0.0028. It halves with each level. Over all possible data the worst case is 0.5: every value in one bucket.

**The bound does not shrink with sample size, and the test's noise does.** Under "no difference" the standard deviation of the probability is about √((n_A + n_B + 1) / (12 n_A n_B)), which is 1 / √(6n) for two arms of n values: about 0.0029 at n = 20,000 and 0.00029 at n = 2,000,000. So the guaranteed bound is about as large as the sampling noise at 20,000 values per arm and about ten times larger at 2,000,000. The actual error behaves differently: values spread smoothly within buckets split close to evenly, and the midpoint stays near the raw value.

The benchmark measured both, each divided by the sampling noise:

| Pair | Values per arm | Level | Actual error ÷ noise | Bound ÷ noise | Noise | Trials |
| --- | --- | --- | --- | --- | --- | --- |
| `pair_identical` | 20,000 | 5 | 0.005 | 0.977 | 0.0029 | 20 |
| `pair_identical` | 20,000 | 8 | 5.7e-04 | 0.122 | 0.0029 | 20 |
| `pair_identical` | 20,000 | 11 | 1.2e-04 | 0.0152 | 0.0029 | 20 |
| `pair_identical` | 200,000 | 5 | 0.0036 | 3.09 | 9.1e-04 | 20 |
| `pair_identical` | 200,000 | 8 | 7.0e-04 | 0.386 | 9.1e-04 | 20 |
| `pair_identical` | 200,000 | 11 | 7.2e-05 | 0.0483 | 9.1e-04 | 20 |
| `pair_identical` | 2,000,000 | 5 | 0.0027 | 9.77 | 2.9e-04 | 5 |
| `pair_identical` | 2,000,000 | 8 | 9.3e-04 | 1.22 | 2.9e-04 | 5 |
| `pair_identical` | 2,000,000 | 11 | 3.0e-05 | 0.153 | 2.9e-04 | 5 |
| `pair_identical_normal` | 20,000 | 5 | 0.023 | 6.52 | 0.0029 | 20 |
| `pair_identical_normal` | 20,000 | 8 | 0.0033 | 0.816 | 0.0029 | 20 |
| `pair_identical_normal` | 20,000 | 11 | 4.7e-04 | 0.102 | 0.0029 | 20 |
| `pair_identical_normal` | 200,000 | 5 | 0.036 | 20.6 | 9.1e-04 | 20 |
| `pair_identical_normal` | 200,000 | 8 | 0.0035 | 2.58 | 9.1e-04 | 20 |
| `pair_identical_normal` | 200,000 | 11 | 4.9e-04 | 0.322 | 9.1e-04 | 20 |
| `pair_identical_normal` | 2,000,000 | 5 | 0.01 | 65.1 | 2.9e-04 | 5 |
| `pair_identical_normal` | 2,000,000 | 8 | 0.005 | 8.14 | 2.9e-04 | 5 |
| `pair_identical_normal` | 2,000,000 | 11 | 3.2e-04 | 1.02 | 2.9e-04 | 5 |
| `pair_identical_poisson` | 20,000 | 5 | 0 | 22.2 | 0.0029 | 20 |
| `pair_identical_poisson` | 20,000 | 8 | 0 | 22.2 | 0.0029 | 20 |
| `pair_identical_poisson` | 20,000 | 11 | 0 | 22.2 | 0.0029 | 20 |
| `pair_identical_poisson` | 200,000 | 5 | 0 | 70 | 9.1e-04 | 20 |
| `pair_identical_poisson` | 200,000 | 8 | 0 | 70 | 9.1e-04 | 20 |
| `pair_identical_poisson` | 200,000 | 11 | 0 | 70 | 9.1e-04 | 20 |
| `pair_identical_poisson` | 2,000,000 | 5 | 0 | 221 | 2.9e-04 | 5 |
| `pair_identical_poisson` | 2,000,000 | 8 | 0 | 221 | 2.9e-04 | 5 |
| `pair_identical_poisson` | 2,000,000 | 11 | 0 | 221 | 2.9e-04 | 5 |

This is why the p-value is described as correct for the bucketed data and not as a bound on the raw-data p-value: the certain bounds on the probability are honest, and at large samples they are wider than the noise.

### Ties in the raw data keep the bounds wide

For whole numbers and data on a few distinct values, many pairs are tied in the raw data itself. The sketch cannot tell equal values from different values in one bucket, so the bounds stay wide at every level even when the midpoint is exactly right. The benchmark's Poisson and price pairs show this ([two-sample test results](../../benchmarks/RESULTS.md#two-sample-tests)).

### Cost

Both tests take one pass over the two sketches' buckets, so their cost depends on the number of buckets, not on the number of values. The benchmark timed the Rust port at about 107 microseconds per Mann-Whitney test on two level-5 sketches ([speed results](../../benchmarks/RESULTS.md#speed)). The exact whole-number arithmetic, wider than 128 bits, is most of that time.

## What stays outside the sketch

- **One value per user or one per event** is the user's choice. The math above assumes independent values. The benchmark's clustered pair shows the false-positive rate rising when per-event values from the same users are tested as if independent ([Design: one value per user or one per event](../DESIGN.md#one-value-per-user-or-one-per-event-is-the-users-choice)).
- **Ratio metrics and variance reduction** serve tests on means, and need sums of products. They belong with the plain columns.
- **Standard errors for quantiles** have no function yet. Replicate sketches give them with the functions that exist: see [Standard errors from replicate sketches](../patterns/replicate-standard-errors.md).
