# Standard errors from replicate sketches

Split each group into K sketches by a hash of the user ID. Merging all K gives the group's sketch, and the spread of a statistic across the K leave-one-out merges gives its standard error. This works for medians and tail percentiles as well as means, and needs nothing new in the format.

**Read this when** you need an error bar on a median, a p95 or a difference of percentiles, read from stored sketches.

**Applies to:** EulerSketch 0.1.0 (in development, not yet released). The SQL is Spark SQL. The same functions exist in Trino and PostgreSQL, and [the function reference](../usage/functions.md) lists the syntax differences.

- **Up:** [Patterns index](README.md)
- **Related:** [A/B experiments from stored sketches](ab-tests.md) · [Rolling windows with subtraction](rolling-windows.md)
- **Deeper:** [Subtraction rules (spec)](../SPEC.md#bounds-sums-and-subtraction) · [Future work: confidence intervals for quantiles (spec)](../SPEC.md#future-work)

## The problem

A quantile read from a sketch is within the accuracy of the quantile of the data. It says nothing about sampling noise: how much the median would move if the experiment were run again with other users. EulerSketch has no function for that yet. Replicates give it with the functions that exist.

## How it works

1. Assign every user to one of K replicates by a hash of the user ID, so all of a user's rows land in the same replicate.
2. Store one sketch per group per replicate.
3. The group's sketch is the merge of its K replicates.
4. Leaving replicate k out is one subtraction: the full sketch minus replicate k. Compute the statistic on each of the K leave-one-out sketches.
5. The jackknife standard error is the square root of (K − 1) / K times the sum of squared differences between the K leave-one-out statistics and their mean.

Because the split is by user, users with many events are handled correctly: a user's events never straddle replicates.

## Example data and build query

One arm of an experiment with 40,000 users, split into K = 20 replicates. Use K = 100 or so on real data. The sketches are built at accuracy level 9, about 0.0625%, so that a bucket is much narrower than the standard error being measured (see the first point under What to watch out for).

```sql spark
CREATE TABLE user_spend USING parquet AS
SELECT id AS user_id,
       4D + 25D * x + 300D * x * x * x * x AS spend
FROM (SELECT id, pmod(id * 7919, 99991) / 99991D AS x FROM range(0, 40000)) AS r;

CREATE TABLE spend_replicates USING parquet AS
SELECT CAST(pmod(xxhash64(user_id), 20) AS INT) AS replicate,
       euler_sketch_agg(spend, 9) AS spend_sketch
FROM user_spend
GROUP BY 1;
```

## Read query: the median and its standard error

```sql spark
WITH full_sketch AS (
  SELECT euler_sketch_merge_agg(spend_sketch) AS all_users FROM spend_replicates
),
leave_one_out AS (
  SELECT r.replicate,
         euler_sketch_quantile(euler_sketch_subtract(f.all_users, r.spend_sketch), 0.5) AS median_without_replicate
  FROM spend_replicates AS r CROSS JOIN full_sketch AS f
)
SELECT (SELECT euler_sketch_quantile(all_users, 0.5) FROM full_sketch) AS median,
       count(*) AS replicates,
       sqrt((count(*) - 1) / count(*) * sum(pow(median_without_replicate - m.mean_median, 2))) AS jackknife_standard_error
FROM leave_one_out
CROSS JOIN (SELECT avg(median_without_replicate) AS mean_median FROM leave_one_out) AS m;
```

```text
median | replicates | jackknife_standard_error
35.2292 | 20 | 0.561939
```

A simpler variant skips the subtraction: compute the statistic on each of the K replicates, and divide the standard deviation of those K numbers by the square root of K. It is noisier for tail percentiles, because each replicate holds only 1/K of the data.

## What to watch out for

- **Split by the unit that was randomized.** For an experiment that is the user. A split by row would treat one user's events as independent.
- **Bucketing limits what the error bar can resolve.** Every leave-one-out median is a bucket's value. When the sampling noise is smaller than a bucket, which is about 2α wide, the leave-one-out medians jump between neighbouring buckets and the result is wrong. On this page's data the standard error worked out from the data's density at the median is about 0.44, and the query returns 0.56 at level 9. Built at the default level 5, where a bucket at the median is about 0.7 wide, the same query returns 1.33. Build replicates at a level whose accuracy is well below the relative standard error you expect. A level is a whole number from 1 to 16, not the scaling factor m of the byte format.
- **The jackknife is known to be unreliable for the median of small samples.** With thousands of values per replicate, as here, it behaves well. For a small experiment, compute the interval from raw data.
- **Subtract only what was merged in.** `euler_sketch_subtract` fails if a count would go below zero, but it cannot check that the subtracted sketch was really part of the other.
- **Storage is K times one sketch per group.** See [how large a sketch is](../usage/storing-sketches.md#how-large-a-sketch-is).
