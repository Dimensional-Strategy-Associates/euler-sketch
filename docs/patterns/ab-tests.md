# A/B experiments from stored sketches

Store one sketch per arm per day, holding one value per user. Merge the days of the experiment's window, then compare the arms with `euler_sketch_ab_mann_whitney` and `euler_sketch_ab_threshold_test`. For a test on means, keep count, sum and sum-of-squares columns beside the sketch: EulerSketch leaves the t-test to them.

**Read this when** you analyse experiments from summary tables and want p-values without going back to raw rows.

**Applies to:** EulerSketch 0.1.0 (in development, not yet released). The SQL is Spark SQL. The same functions exist in Trino and PostgreSQL, and [the function reference](../usage/functions.md) lists the syntax differences.

- **Up:** [Patterns index](README.md)
- **Related:** [Standard errors from replicate sketches](replicate-standard-errors.md) · [Limits and gotchas](../usage/limits.md) · [Why tests on means are left to plain columns (design)](../DESIGN.md#tests-on-means-are-left-to-plain-columns)
- **Deeper:** [Two-sample test rules (spec)](../SPEC.md#two-sample-tests) · [Two-sample test measurements (benchmark)](../../benchmarks/RESULTS.md#two-sample-tests)

## What each test asks

- **`euler_sketch_ab_mann_whitney(a, b)`** asks whether values of a tend to be larger than values of b. Its `probability` field is the share of pairs, one value from each sketch, in which a's value is the larger, with ties counted as half. It is not a test of medians or of means.
- **`euler_sketch_ab_threshold_test(a, b, threshold)`** asks whether the share of values above a threshold differs between a and b. It is a two-proportion test on exact counts.

Both return a two-sided p-value from a large-sample normal approximation. The p-values assume the values in each sketch are independent.

## One value per user or one per event

A sketch holds whatever rows it was built from, and that choice is yours. When users were assigned to the arms, build the sketch from one value per user, such as each user's total spend. A sketch of one value per event treats every event as independent. A few users with many events then count as a lot of evidence, and the p-value is too small. The benchmark measures this: on its clustered data a test at the 5% level rejected a true "no difference" far more often than 5% when run on one value per event, and at about 5% on one value per user. See [the clustered-events measurement](../../benchmarks/RESULTS.md#two-sample-tests).

## Example data

A 3-day experiment with 30,000 users in each arm. The treatment raises every user's spend by 2%.

```sql spark
CREATE TABLE user_spend USING parquet AS
SELECT id AS user_id,
       CAST(id % 3 AS INT) AS day_number,
       CASE WHEN id % 2 = 0 THEN 'control' ELSE 'treatment' END AS arm,
       (4D + 25D * x + 300D * x * x * x * x) * (CASE WHEN id % 2 = 0 THEN 1D ELSE 1.02D END) AS spend
FROM (SELECT id, pmod(id * 7919, 99991) / 99991D AS x FROM range(0, 60000)) AS r;
```

## Table design and build query

One row per arm per day, with the sketch at accuracy level 8 (about 0.125%), the level to start from when sketches will be compared with the Mann-Whitney test ([why level 5 is too coarse for it](#choose-level-8-or-finer-for-mann-whitney)). The three plain columns are the companions for a test on means.

```sql spark
CREATE TABLE experiment_daily USING parquet AS
SELECT arm, day_number,
       euler_sketch_agg(spend, 8) AS spend_sketch,
       count(*) AS users,
       sum(spend) AS spend_sum,
       sum(spend * spend) AS spend_sum_of_squares
FROM user_spend
GROUP BY arm, day_number;
```

## Read query: both tests over the experiment's window

Merge each arm's days, then run the tests. Show `euler_sketch_count` beside every p-value: there is no minimum sample size, so the counts are how a reader judges how much data stands behind the result.

```sql spark
WITH arms AS (
  SELECT euler_sketch_merge_agg(spend_sketch) FILTER (WHERE arm = 'treatment') AS treatment,
         euler_sketch_merge_agg(spend_sketch) FILTER (WHERE arm = 'control') AS control
  FROM experiment_daily
),
tests AS (
  SELECT treatment, control,
         euler_sketch_ab_mann_whitney(treatment, control) AS mw,
         euler_sketch_ab_threshold_test(treatment, control, 100) AS above_100
  FROM arms
)
SELECT euler_sketch_count(treatment) AS treatment_users,
       euler_sketch_count(control) AS control_users,
       mw.probability, mw.probability_lower, mw.probability_upper, mw.p_value AS mann_whitney_p_value,
       above_100.share_a AS treatment_share_above_100,
       above_100.share_b AS control_share_above_100,
       above_100.p_value AS threshold_p_value
FROM tests;
```

```text
treatment_users | control_users | probability | probability_lower | probability_upper | mann_whitney_p_value | treatment_share_above_100 | control_share_above_100 | threshold_p_value
30000 | 30000 | 0.504636 | 0.50435 | 0.504922 | 0.049209 | 0.2894 | 0.285033 | 0.237212
```

How to read the fields:

- **`probability`** above 0.5 means treatment values tend to be larger. `probability_lower` and `probability_upper` are certain bounds on the share the raw values would give: pairs of values in the same bucket cannot be ordered, and the bounds show how far they could move it.
- **`mann_whitney_p_value`** is a correct p-value for the tie-corrected test on the bucketed values. It is not a bound on the p-value the raw values would give.
- **The threshold test's p-value** is exactly what the raw values would give for the same split. The split is at the top of the threshold's bucket, which is at most about 2α above the threshold asked for: about 0.25% at level 8, the level of this table.
- **`p_value` is NULL** when the test cannot be computed: every value of both sketches is in one bucket, or on one side of the threshold. If either sketch is empty, the whole result is NULL.

## A test on means, from the companion columns

EulerSketch has no t-test. The sketch's mean is only within the accuracy α, about 1% at level 5, which is the size of many real lifts. Count, sum and sum of squares are exact, add up with SUM, and give the Welch statistic:

```sql spark
WITH arm_totals AS (
  SELECT arm,
         sum(users) AS n,
         sum(spend_sum) / sum(users) AS mean,
         (sum(spend_sum_of_squares) - sum(spend_sum) * sum(spend_sum) / sum(users)) / (sum(users) - 1) AS variance
  FROM experiment_daily
  GROUP BY arm
)
SELECT t.mean AS treatment_mean,
       c.mean AS control_mean,
       (t.mean - c.mean) / sqrt(t.variance / t.n + c.variance / c.n) AS welch_t
FROM arm_totals AS t CROSS JOIN arm_totals AS c
WHERE t.arm = 'treatment' AND c.arm = 'control';
```

```text
treatment_mean | control_mean | welch_t
78.0398 | 76.4795 | 2.19157
```

Turn `welch_t` into a p-value with the statistics tool you already use. Ratio metrics and variance reduction such as CUPED need one more column each, for a sum of products, and are outside EulerSketch.

## Discrete data: differences smaller than a bucket

Values closer together than a bucket cannot be told apart. At level 5, the prices 9.99 and 10.03 share a bucket, so a test between them sees no difference at all. At level 8, about 0.125%, they are in different buckets.

```sql spark
SELECT euler_sketch_quantile(euler_sketch_agg(price, 5) FILTER (WHERE arm = 'a'), 0.5) AS a_at_level_5,
       euler_sketch_quantile(euler_sketch_agg(price, 5) FILTER (WHERE arm = 'b'), 0.5) AS b_at_level_5,
       euler_sketch_quantile(euler_sketch_agg(price, 8) FILTER (WHERE arm = 'a'), 0.5) AS a_at_level_8,
       euler_sketch_quantile(euler_sketch_agg(price, 8) FILTER (WHERE arm = 'b'), 0.5) AS b_at_level_8
FROM (VALUES ('a', 9.99D), ('b', 10.03D)) AS prices(arm, price);
```

```text
a_at_level_5 | b_at_level_5 | a_at_level_8 | b_at_level_8
10.0739 | 10.0739 | 9.98665 | 10.0367
```

Choose a finer accuracy level when small differences between nearby values matter. A level is a whole number from 1 to 16 and is not the scaling factor m of the byte format.

### Choose level 8 or finer for Mann-Whitney

As a rule of thumb, start at level 8 for any sketch that will go into `euler_sketch_ab_mann_whitney`. Two things make level 5 too coarse for it. A difference smaller than a bucket, about 2% at level 5, is invisible to the test. And the certain bounds on the test's probability do not shrink as the sample grows, while the test's sampling noise does: at level 5 they are about as wide as the noise at 20,000 values per arm and about ten times wider at 2 million. Level 8 makes both eight times smaller, for a sketch about five to six times the size. The derivation and the benchmark's measurements are under [Mann-Whitney: what bucketing changes](../design/research-notes.md#mann-whitney-what-bucketing-changes).

## What to watch out for

- **Independence is your responsibility.** The functions cannot tell whether rows were users or events.
- **Bucketing can only cost power, and only for differences smaller than a bucket.** If the arms have the same distribution, their bucket counts do too, so the tests reject a true "no difference" no more often than they should. The benchmark's measurements are under [Two-sample tests](../../benchmarks/RESULTS.md#two-sample-tests).
- **No minimum sample size is enforced.** The p-values are large-sample forms. With a few dozen values per arm, treat them with the caution you would give any normal approximation.
- **Both arms must be on the accuracy ladder or have factors that divide.** Sketches built by `euler_sketch_agg` always can be compared, at the coarser of the two levels.
- **Kolmogorov-Smirnov tests and confidence intervals for quantiles are future work.** For a standard error of a median or a tail percentile today, see [Standard errors from replicate sketches](replicate-standard-errors.md).
