# Limits and gotchas

The behaviours that most often surprise people and agents, each with what happens and what to do. The three that matter most: an accuracy level is not a scaling factor, sums and means from a sketch are estimates, and sketches at different levels merge at the coarser level.

**Read this when** a result looks wrong, a query fails, or you are about to design a table of sketches and want to avoid the known mistakes.

**Applies to:** EulerSketch 0.1.0. The examples are Spark SQL. The same rules hold in Trino and PostgreSQL unless a point says otherwise.

- **Up:** [Usage guide](../USAGE.md)
- **Related:** [Function reference](functions.md) · [Storing sketches](storing-sketches.md) · [Comparison with alternatives](comparison.md)
- **Deeper:** [Engine integration rules (spec)](../SPEC.md#engine-integration) · [Bounds, sums and subtraction (spec)](../SPEC.md#bounds-sums-and-subtraction) · [Two-sample tests (spec)](../SPEC.md#two-sample-tests) · [Design decisions and their reasons](../DESIGN.md)

## Accuracy levels

### An accuracy level is not a scaling factor

`euler_sketch_agg(x, 16)` asks for accuracy level 16, about 0.0005%, the finest level. It does not ask for the scaling factor 16, which is what level 5 stores. Users choose a level from 1 to 16. The scaling factor m appears only in the byte format, and no SQL function takes or returns it.

```sql spark
SELECT euler_sketch_accuracy(euler_sketch_agg(id)) AS default_level_5,
       euler_sketch_accuracy(euler_sketch_agg(id, 8)) AS level_8,
       euler_sketch_accuracy(euler_sketch_agg(id, 16)) AS level_16
FROM range(1, 1001);
```

```text
default_level_5 | level_8 | level_16
0.00999967 | 0.00125 | 0.00000488281
```

A level outside 1 to 16 is an error. It is never read as a factor.

### Sketches at different levels merge at the coarser level

Any two levels merge, and the result has the lower of the two. One coarse sketch in a table therefore lowers the accuracy of every merged result that includes it, without an error. Pick one level per column and record it (see [Record the accuracy level](storing-sketches.md#record-the-accuracy-level)).

```sql spark
SELECT euler_sketch_accuracy_level(euler_sketch_merge(fine, coarse)) AS merged_level
FROM (
  SELECT euler_sketch_agg(id, 8) AS fine, euler_sketch_agg(id, 5) AS coarse
  FROM range(1, 1001)
) AS s;
```

```text
merged_level
5
```

A sketch cannot be made finer afterwards. Build at the finest level you will need.

### The level must be a constant

The accuracy level is written as a constant, not read from a column. Spark rejects anything else when it analyses the query. PostgreSQL rejects it when a group's first row arrives. Trino cannot tell a constant from a column, so it checks row by row and fails when two rows of a group disagree.

```sql spark error
SELECT euler_sketch_agg(id, CAST(id % 3 + 1 AS INT)) FROM range(1, 1001);
```

```text
invalid_accuracy_level
```

The same holds for the q and the array of `euler_approx_percentile` and `euler_approx_percentiles`.

## Building sketches

### Pass integer and decimal columns as they are

Do not write `euler_sketch_agg(CAST(amount AS DOUBLE))`. Engines round large integers and decimals differently in their own casts, and a one-bit difference can move a value to the next bucket. `euler_sketch_agg` accepts every numeric type and converts whole numbers and decimals itself: the exact value, rounded once to the nearest double. That keeps every engine on identical bytes.

### No rows gives NULL, not an empty sketch

`euler_sketch_agg` over no rows, or over only NULL, NaN and infinite values, returns NULL. So does `euler_sketch_merge_agg` over no sketches. NULL, NaN and infinite inputs are skipped, never counted.

```sql spark
SELECT euler_sketch_agg(id) IS NULL AS sketch_is_null
FROM range(1, 1001)
WHERE id < 0;
```

```text
sketch_is_null
true
```

### Counts are whole numbers

Version 1 has no fractional weights. The SQL aggregates count each row once. The libraries can add one value many times with a whole-number count (`add(value, count)` in Java and Python, `add_n` in Rust).

### A sketch cannot be filtered or split

A sketch can be merged with others and, with care, subtracted. It cannot be filtered by a column that was not a key when it was built, and it cannot be turned from one value per event into one value per user. Decide the grain and the unit of a row before building.

## Reading results

### q is a fraction from 0 to 1, never a percentage

`euler_sketch_quantile(sketch, 0.99)` is the 99th percentile. `euler_sketch_quantile(sketch, 99)` is an error, and so is `euler_approx_percentile(x, 99)`. An invalid q is an error even for an empty sketch.

### Quantiles 0 and 1 are estimates, not the exact extremes

The sketch stores no minimum or maximum. Quantile 0 and quantile 1 return the values of the lowest and highest buckets, which are within the accuracy of the true extremes. Use `min()` and `max()` beside the sketch for exact ones.

```sql spark
SELECT min(id) AS exact_min,
       euler_sketch_quantile(euler_sketch_agg(id), 0) AS quantile_0,
       max(id) AS exact_max,
       euler_sketch_quantile(euler_sketch_agg(id), 1) AS quantile_1
FROM range(1, 1001);
```

```text
exact_min | quantile_0 | exact_max | quantile_1
1 | 1.01 | 1000 | 1002.2
```

### A quantile is a bucket's value, not one of the inputs

Every result is the representative value of a bucket. It is within the accuracy of the true quantile, but it is usually not a number that occurs in the data, and nearby quantiles often return the same value.

### Two `euler_approx_percentile` calls build two sketches

Each call builds its own sketch. For several percentiles of one column, use `euler_approx_percentiles(x, array(0.5, 0.9, 0.99))`, which builds one.

### A stored percentile cannot be merged

Only sketches merge. If a result will be combined later, across days or across slices, store `euler_sketch_agg(x)` and read the percentile from the merged sketch. The average of stored p99s is not a p99: see [why averaging stored percentiles is wrong](../patterns/latency-slo-percentiles.md#why-averaging-stored-percentiles-is-wrong).

### Multi-field results differ by engine

A result with several fields is a struct in Spark, a ROW in Trino and a row with named columns in PostgreSQL. The field names are the same. See [reading a result with several fields](functions.md#reading-a-result-with-several-fields).

## Sum and mean

### Sum and mean are estimates within the accuracy, and the bound can be reached

`euler_sketch_sum` and `euler_sketch_mean` treat every value as its bucket's value. For values of one sign the result is within the accuracy α of the truth. Errors usually cancel on smooth data, but not always: 1.0 sits on the low edge of its bucket, so a column of one million rows of 1.0 sums about 1% high at level 5. The with-bounds form returns a range that always contains the true sum.

```sql spark
SELECT sum(x) AS exact_sum, t.value AS sketch_sum, t.lower, t.upper
FROM (
  SELECT sum(x) AS x, euler_sketch_sum_with_bounds(euler_sketch_agg(x)) AS t
  FROM (SELECT 1D AS x FROM range(0, 1000000)) AS ones
) AS s
GROUP BY t;
```

```text
exact_sum | sketch_sum | lower | upper
1000000 | 1010000 | 1000000 | 1020200
```

Keep ordinary SUM and COUNT columns beside the sketch wherever an exact total or mean matters.

### With mixed signs, cancellation can leave a large relative error

For data with both signs, the error of the sum is at most α times the sum of the absolute values. When positives and negatives nearly cancel, that can be many times the sum itself. `euler_sketch_sum_with_bounds` shows it: the bounds are wide compared with the value.

```sql spark
SELECT sum(amount) AS exact_sum, t.value AS sketch_sum, t.lower, t.upper
FROM (
  SELECT sum(amount) AS amount, euler_sketch_sum_with_bounds(euler_sketch_agg(amount)) AS t
  FROM (SELECT CASE WHEN id % 2 = 0 THEN 100D + id % 7 ELSE -(100D + id % 5) END AS amount FROM range(0, 10000)) AS payments
) AS s
GROUP BY t;
```

```text
exact_sum | sketch_sum | lower | upper
4996 | 5032.33 | -5229.29 | 15295
```

## Subtraction

### Subtraction trusts the caller

`euler_sketch_subtract(a, b)` removes b's counts from a's. It fails only when a count would go below zero. A sketch holds counts, not values, so subtracting a sketch that was never merged in can succeed and give a wrong result without any error. Here a holds even numbers and b holds odd ones, so b was never part of a, and the subtraction still succeeds:

```sql spark
SELECT euler_sketch_count(euler_sketch_subtract(a, b)) AS count_after_wrong_subtraction
FROM (
  SELECT euler_sketch_agg(id) FILTER (WHERE id % 2 = 0) AS a,   -- even numbers
         euler_sketch_agg(id) FILTER (WHERE id % 4 = 1) AS b    -- odd numbers, none of them in a
  FROM range(1000, 100001)
) AS s;
```

```text
count_after_wrong_subtraction
24751
```

Subtract only what was merged in, and keep the pieces so the result can be rebuilt. See [Rolling windows with subtraction](../patterns/rolling-windows.md).

## Bounds and two-sample tests

### Rank and count bounds are certain, but there is no single-number rank

`euler_sketch_rank_bounds` and `euler_sketch_count_between_bounds` return a lower and an upper bound that always contain the truth. They do not return one number, and how far apart the bounds are depends on the data: the gap is the share of values in one bucket. If a single tight rank is what you need, a rank-error sketch such as KLL fits better (see [Comparison with alternatives](comparison.md)).

In `euler_sketch_count_between_bounds`, a NULL `low` or `high` means no limit on that side. That is the one place where a NULL argument does not give NULL.

### What the p-values assume

The p-values of `euler_sketch_ab_mann_whitney` and `euler_sketch_ab_threshold_test`:

- assume the values in each sketch are independent. One value per event, when users were randomized, breaks that and makes p-values too small;
- are two-sided;
- come from a large-sample normal approximation, with no minimum sample size enforced. Show `euler_sketch_count` beside them;
- are correct for the bucketed data. The Mann-Whitney p-value is not a bound on the p-value the raw values would give. The threshold test's p-value is exactly the raw-data p-value for a split at the top of the threshold's bucket, at most about 2α above the threshold asked for.

Mann-Whitney asks whether values of one group tend to be larger than values of the other. It is not a test of medians or of means. See [A/B experiments from stored sketches](../patterns/ab-tests.md).

### Values closer together than a bucket are the same to the sketch

At level 5 a bucket is about 2% wide, so 9.99 and 10.03 share a bucket and no function can tell them apart. Each level up halves the bucket.

## Errors and malformed data

### Malformed bytes are an error, never NULL

A function given bytes that are not a well-formed sketch raises an error. It never returns NULL and never treats the bytes as an empty sketch.

```sql spark error
SELECT euler_sketch_count(X'0102');
```

```text
malformed_sketch
```

In PostgreSQL the `eulersketch` type checks the bytes when text is read or a `bytea` is cast, so a malformed sketch fails there, before any function sees it.

### An off-ladder sketch has no level

The libraries' general class can build a sketch whose scaling factor is not a power of two. Every function reads it, but `euler_sketch_accuracy_level` returns NULL for it, and it merges only with sketches whose factor divides its own or is divided by it. Sketches built by the SQL functions are always on the ladder.

## Size

### Size depends on the range of values and the level, not on the row count

A sketch needs about s × ln(max / min) buckets, where s is 50 at level 5 and doubles with each level. A billion values between 1 and 1,000 take no more buckets than a thousand do. Very fine levels over very wide ranges produce large sketches. Measured sizes are under [how large a sketch is](storing-sketches.md#how-large-a-sketch-is).

## Engines

### PostgreSQL: the sketch type has no comparison operators

An `eulersketch` column cannot be used in `ORDER BY`, `GROUP BY`, `DISTINCT` or an index. Compare two sketches as `a::bytea = b::bytea`: equal sketches have equal bytes.

### The byte format is fixed, but only from 0.1.0 on

Every later version reads sketches written by 0.1.0 or later. Do not keep sketches written by a build older than 0.1.0.
