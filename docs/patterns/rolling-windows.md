# Rolling windows with subtraction

Keep a rolling 30-day sketch current by merging the newest day and subtracting the oldest. `euler_sketch_subtract` is the exact inverse of a merge, so the result has the same bytes as re-merging all 30 days.

**Read this when** you maintain trailing-window percentiles, such as a 7-day or 30-day p95, and re-merging the whole window every day costs too much.

**Applies to:** EulerSketch 0.1.0 (in development, not yet released). The SQL is Spark SQL. The same functions exist in Trino and PostgreSQL, and [the function reference](../usage/functions.md) lists the syntax differences.

- **Up:** [Patterns index](README.md)
- **Related:** [Latency and SLO percentiles at scale](latency-slo-percentiles.md) · [ML features and drift monitoring](ml-features-and-drift.md) · [Standard errors from replicate sketches](replicate-standard-errors.md)
- **Deeper:** [Subtraction rules (spec)](../SPEC.md#bounds-sums-and-subtraction)

## The problem

A trailing 30-day percentile per customer or per service means merging 30 daily sketches for every key, every day. Most of that work repeats yesterday's.

## Example data and build query

Ten days of latencies, sketched per day. The example uses a 7-day window to stay small.

```sql spark
CREATE TABLE requests USING parquet AS
SELECT CAST(id % 10 AS INT) AS day_number,
       (20D + 60D * x + 1500D * x * x * x * x * x * x) * (1 + (id % 10) / 20D) AS latency_ms
FROM (SELECT id, pmod(id * 7919, 99991) / 99991D AS x FROM range(0, 50000)) AS r;

CREATE TABLE latency_daily USING parquet AS
SELECT day_number, euler_sketch_agg(latency_ms) AS latency_sketch
FROM requests
GROUP BY day_number;
```

Start the window once, by merging days 0 to 6:

```sql spark
CREATE TABLE latency_window USING parquet AS
SELECT 6 AS last_day, euler_sketch_merge_agg(latency_sketch) AS window_sketch
FROM latency_daily
WHERE day_number BETWEEN 0 AND 6;
```

## Move the window forward one day

The window for days 1 to 7 is the window for days 0 to 6, plus day 7, minus day 0.

```sql spark
CREATE TABLE latency_window_next USING parquet AS
SELECT 7 AS last_day,
       euler_sketch_subtract(euler_sketch_merge(w.window_sketch, newest.latency_sketch), oldest.latency_sketch) AS window_sketch
FROM latency_window AS w
JOIN latency_daily AS newest ON newest.day_number = w.last_day + 1
JOIN latency_daily AS oldest ON oldest.day_number = w.last_day - 6;
```

## Read query, with a check against a full re-merge

Equal sketches have equal bytes, so the result can be compared directly with a merge of days 1 to 7.

```sql spark
SELECT n.last_day,
       euler_sketch_quantile(n.window_sketch, 0.95) AS p95_ms,
       euler_sketch_count(n.window_sketch) AS requests,
       n.window_sketch = r.remerged AS same_bytes_as_remerge
FROM latency_window_next AS n
CROSS JOIN (
  SELECT euler_sketch_merge_agg(latency_sketch) AS remerged
  FROM latency_daily
  WHERE day_number BETWEEN 1 AND 7
) AS r;
```

```text
last_day | p95_ms | requests | same_bytes_as_remerge
7 | 1408.03 | 35000 | true
```

## What to watch out for

- **Subtraction trusts the caller.** A sketch holds counts, not values. Subtracting a sketch that was never merged in fails only if some count would go below zero. Otherwise it succeeds and the result is wrong. Subtract only what went in, and keep the daily sketches so the window can be rebuilt.
- **Re-merge from the daily sketches now and then.** It costs little, and it corrects a window that an out-of-order or repeated job run has damaged. The byte comparison above is a cheap way to check.
- **Late data needs a rebuild of that day.** If day 3 is rebuilt after it was merged in, subtract the old day-3 sketch and merge the new one, or re-merge the window.
- **Keep one accuracy level.** Subtraction across levels works on the ladder and gives the coarser level, like a merge. A level is a whole number from 1 to 16 and is not the scaling factor m of the byte format.
- **Subtracting everything gives an empty sketch, not NULL.** Its quantiles are NULL and its count is 0.
