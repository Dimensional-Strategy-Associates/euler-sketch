# Data-quality monitoring

Keep one sketch per numeric column per partition, and compare each new partition's quantiles with a baseline merged from earlier partitions. A unit change, a new default value or a broken upstream join shows up as a shifted quantile.

**Read this when** you want to catch a column whose distribution changed, without storing or rescanning old partitions.

**Applies to:** EulerSketch 0.1.0 (in development, not yet released). The SQL is Spark SQL. The same functions exist in Trino and PostgreSQL, and [the function reference](../usage/functions.md) lists the syntax differences.

- **Up:** [Patterns index](README.md)
- **Related:** [ML features and drift monitoring](ml-features-and-drift.md) · [Keeping distributions after raw data expires](retention.md)
- **Deeper:** [Quantile guarantee (spec)](../SPEC.md#how-it-works) · [Engine rules for NULL and skipped values (spec)](../SPEC.md#engine-integration)

## The problem

Row counts and null counts miss the common failures: a column that switches from milliseconds to seconds, a default of 0 that starts filling 20% of rows, a currency conversion applied twice. The values are all valid numbers. Only their distribution is wrong.

## Example data

Five daily partitions of a payments table. On day 4 an upstream change starts sending `amount` in cents instead of units.

```sql spark
CREATE TABLE payments USING parquet AS
SELECT CAST(id % 5 AS INT) AS partition_day,
       (2D + 50D * x + 600D * x * x * x * x) * (CASE WHEN id % 5 = 4 THEN 100D ELSE 1D END) AS amount
FROM (SELECT id, pmod(id * 7919, 99991) / 99991D AS x FROM range(0, 50000)) AS r;
```

## Table design and build query

A profile table with one row per table, column and partition. Each load appends the rows for the new partition.

```sql spark
CREATE TABLE column_profiles USING parquet AS
SELECT 'payments' AS table_name,
       'amount' AS column_name,
       partition_day,
       count(*) AS row_count,
       count_if(amount IS NULL) AS null_count,
       euler_sketch_agg(amount) AS value_sketch
FROM payments
GROUP BY partition_day;
```

## Read query: each partition against the partitions before it

For every partition, merge the sketches of all earlier partitions into a baseline, and report the ratio of medians and of p99s. A ratio far from 1 is the alert.

```sql spark
SELECT p.partition_day,
       euler_sketch_quantile(first(p.value_sketch), 0.5) AS median,
       euler_sketch_quantile(first(p.value_sketch), 0.5)
         / euler_sketch_quantile(euler_sketch_merge_agg(b.value_sketch), 0.5) AS median_ratio_to_baseline,
       euler_sketch_quantile(first(p.value_sketch), 0.99)
         / euler_sketch_quantile(euler_sketch_merge_agg(b.value_sketch), 0.99) AS p99_ratio_to_baseline
FROM column_profiles AS p
JOIN column_profiles AS b
  ON b.table_name = p.table_name AND b.column_name = p.column_name AND b.partition_day < p.partition_day
GROUP BY p.partition_day
ORDER BY p.partition_day;
```

```text
partition_day | median | median_ratio_to_baseline | p99_ratio_to_baseline
1 | 64.7122 | 1 | 1
2 | 64.7122 | 1 | 1
3 | 64.7122 | 1 | 1
4 | 6437.85 | 99.4843 | 99.4843
```

Days 1 to 3 sit at a ratio of about 1. Day 4 is about 100 times the baseline.

## What to watch out for

- **A ratio of two quantiles is within about 2α,** where α is the accuracy: 2% at the default level 5. Alert thresholds such as "more than 10% from baseline" are far outside that. For thresholds near 1%, build at a finer level.
- **NULL, NaN and infinite values are skipped by `euler_sketch_agg`.** Count them in their own columns, as `null_count` does here. A partition with nothing to count gives a NULL sketch, not an empty one.
- **Compare several quantiles.** A new default value moves the low quantiles, and a duplicated join moves counts but not quantiles. Watch `row_count` too.
- **Do not profile identifiers or timestamps.** Relative error is the wrong yardstick for a column whose zero point is arbitrary. Sketch durations and amounts. See [when to use something else](../USAGE.md#when-to-use-something-else).
- **An accuracy level is not a scaling factor.** `euler_sketch_agg(amount, 8)` asks for level 8, about 0.125%.
