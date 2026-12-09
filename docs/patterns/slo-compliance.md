# SLO compliance from count bounds

`euler_sketch_count_between_bounds` returns a certain lower and upper bound on the number of values between two thresholds. Use it for "what share of requests took longer than 1,500 ms", next to the p99 from the same sketch. The bounds are guaranteed, not confidence intervals. There is no single-number answer: how far apart the bounds are depends on the data.

**Read this when** an SLO is written as a share of requests under or over a latency target.

**Applies to:** EulerSketch 0.1.0 (in development, not yet released). The SQL is Spark SQL. The same functions exist in Trino and PostgreSQL, and [the function reference](../usage/functions.md) lists the syntax differences.

- **Up:** [Patterns index](README.md)
- **Related:** [Latency and SLO percentiles at scale](latency-slo-percentiles.md) · [Comparison with rank-error sketches](../usage/comparison.md)
- **Deeper:** [Count between thresholds (spec)](../SPEC.md#bounds-sums-and-subtraction) · [Measured width of the rank bounds (benchmark)](../../benchmarks/RESULTS.md#rank-error-and-rank-bound-width)

## The problem

"98% of requests complete within 1,500 ms" is a question about a count, not a quantile. A value-error sketch answers "what is the p99" within 1%, but the share of requests on one side of 1,500 ms is a rank, and it has no relative-error guarantee.

What the sketch can say is certain. Bucket counts are exact, so every value in a bucket below the threshold's bucket is surely below it, and every value in a bucket above is surely above. Only the values in the threshold's own bucket are undecided. The two bounds are the count without and with that bucket.

## Example data and build query

```sql spark
CREATE TABLE requests USING parquet AS
SELECT CAST(id % 2 AS INT) AS day_number,
       CASE WHEN id % 200 = 7 THEN 5000D
            ELSE 20D + 60D * x + 1500D * x * x * x * x * x * x END AS latency_ms
FROM (SELECT id, pmod(id * 7919, 99991) / 99991D AS x FROM range(0, 100000)) AS r;

CREATE TABLE latency_daily USING parquet AS
SELECT day_number, euler_sketch_agg(latency_ms) AS latency_sketch
FROM requests
GROUP BY day_number;
```

## Read query: the share over the target, with the p99

The count of values above 1,500 is the count between 1,500 and no upper limit. A NULL threshold means no limit on that side.

```sql spark
WITH merged AS (
  SELECT euler_sketch_merge_agg(latency_sketch) AS s FROM latency_daily
),
bounds AS (
  SELECT s, euler_sketch_count_between_bounds(s, 1500, NULL) AS over_target FROM merged
)
SELECT euler_sketch_count(s) AS requests,
       over_target.lower AS over_1500ms_at_least,
       over_target.upper AS over_1500ms_at_most,
       over_target.lower / euler_sketch_count(s) AS share_over_at_least,
       over_target.upper / euler_sketch_count(s) AS share_over_at_most,
       (SELECT count_if(latency_ms > 1500) FROM requests) AS exact_count_over_1500ms,
       euler_sketch_quantile(s, 0.99) AS p99_ms
FROM bounds;
```

```text
requests | over_1500ms_at_least | over_1500ms_at_most | share_over_at_least | share_over_at_most | exact_count_over_1500ms | p99_ms
100000 | 1281 | 1626 | 0.01281 | 0.01626 | 1398 | 1525.31
```

The exact count is inside the bounds, as it always is. The SLO "at most 2% of requests over 1,500 ms" is met for certain when `share_over_at_most` is at most 0.02, missed for certain when `share_over_at_least` is above 0.02, and undecided by this sketch otherwise.

## What to watch out for

- **The gap is the share of values in the threshold's bucket.** At level 5 a bucket is about 2% wide in value. Where the data is dense around the target, the gap is wide. Each accuracy level up halves the bucket. A level is a whole number from 1 to 16, not the scaling factor m of the byte format. The benchmark reports measured gaps by dataset under [rank error, actual and bounded](../../benchmarks/RESULTS.md#rank-error-and-rank-bound-width).
- **If the rank itself must be tight, a rank-error sketch fits better.** KLL bounds the error in rank. See [Comparison with alternatives](../usage/comparison.md).
- **An exact count is one more column.** If the target is fixed, `count_if(latency_ms > 1500)` in the build query is exact and costs 8 bytes. The sketch is for targets chosen later.
- **The interval is low < v ≤ high.** `euler_sketch_count_between_bounds(s, 1500, NULL)` counts values strictly above 1,500. `low` above `high` is an error, and so is a NaN threshold.
- **`euler_sketch_rank_bounds(sketch, value)`** returns the same information as fractions: the certain range for the share of values at or below `value`.
