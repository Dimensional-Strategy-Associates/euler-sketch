# Latency and SLO percentiles at scale

Build one sketch per service per hour, store it, and merge the stored sketches into days, weeks and months. The raw request log is read once. Never average stored percentiles: an average of hourly p99s is not the p99 of the day.

**Read this when** you report p50, p95 or p99 latency over time windows and want to roll the windows up without scanning raw logs again.

**Applies to:** EulerSketch 0.1.0 (in development, not yet released). The SQL is Spark SQL. The same functions exist in Trino and PostgreSQL, and [the function reference](../usage/functions.md) lists the syntax differences.

- **Up:** [Patterns index](README.md)
- **Related:** [SLO compliance from count bounds](slo-compliance.md) · [Rolling windows with subtraction](rolling-windows.md) · [Medians in aggregate tables](medians-in-aggregate-tables.md)
- **Deeper:** [Merge rules (spec)](../SPEC.md#decoding-merging-and-queries) · [Quantile guarantee (spec)](../SPEC.md#how-it-works) · [Expected sketch sizes](../usage/storing-sketches.md#how-large-a-sketch-is)

## The problem

Percentiles do not add up. A sum for a day is the sum of its hourly sums, but the p99 for a day cannot be computed from 24 hourly p99s. Teams work around that by scanning the raw log for every window, or by averaging stored percentiles, which gives a wrong number that looks plausible.

A sketch is a summary that does add up. Merging the 24 hourly sketches gives exactly the sketch that the whole day's requests would have built, so every quantile read from it is within the accuracy of the true value: about 1% at accuracy level 5, the default.

## Example data

A request log with two services over three days. Night hours carry a tenth of the traffic and are faster, and 0.5% of requests hit a 5,000 ms timeout.

```sql spark
CREATE TABLE requests USING parquet AS
SELECT day, hour, service,
       CASE WHEN id % 200 = 7 THEN 5000D
            ELSE (20D + 60D * x + 1500D * x * x * x * x * x * x) * (CASE WHEN hour < 8 THEN 0.5D ELSE 2D END)
       END AS latency_ms
FROM (
  SELECT id,
         date_add(DATE'2026-03-01', CAST(id % 3 AS INT)) AS day,
         CAST(pmod(id * 31, 24) AS INT) AS hour,
         CASE WHEN id % 4 = 0 THEN 'checkout' ELSE 'search' END AS service,
         pmod(id * 7919, 99991) / 99991D AS x
  FROM range(0, 300000)
) AS r
WHERE hour >= 8 OR id % 10 = 0;
```

## Table design

One row per service per hour. The sketch is an ordinary binary column, and the row count sits beside it as a plain column.

| Column | Type | Holds |
| --- | --- | --- |
| `service`, `day`, `hour` | keys | The grain of the table |
| `latency_sketch` | `BINARY` | `euler_sketch_agg(latency_ms)`, accuracy level 5 (about 1%) |
| `requests` | `BIGINT` | An exact count, for convenience. `euler_sketch_count` returns the same number |

## Build query

```sql spark
CREATE TABLE latency_hourly USING parquet AS
SELECT service, day, hour,
       euler_sketch_agg(latency_ms) AS latency_sketch,
       count(*) AS requests
FROM requests
GROUP BY service, day, hour;
```

Run this once per hour for the new hour. Nothing in the table is ever recomputed.

## Read query: any window from the hourly rows

Merge the hourly sketches of each window with `euler_sketch_merge_agg`, then read the quantiles. `euler_sketch_quantiles` reads several from one merged sketch.

```sql spark
SELECT service, day,
       euler_sketch_quantiles(euler_sketch_merge_agg(latency_sketch), array(0.5, 0.95, 0.99)) AS p50_p95_p99,
       sum(requests) AS requests
FROM latency_hourly
GROUP BY service, day
ORDER BY service, day;
```

```text
service | day | p50_p95_p99 | requests
checkout | 2026-03-01 | [122.725, 2230.43, 2951.15] | 15000
checkout | 2026-03-02 | [122.725, 2230.43, 2951.15] | 15000
checkout | 2026-03-03 | [146.929, 2368.35, 3010.77] | 25000
search | 2026-03-01 | [141.168, 2465.01, 3133.64] | 52500
search | 2026-03-02 | [146.929, 2368.35, 3010.77] | 50000
search | 2026-03-03 | [144.02, 2465.01, 3133.64] | 52500
```

The same query with `GROUP BY service` gives the three-day figures, and a `date_trunc` on `day` gives weeks or months.

## Why averaging stored percentiles is wrong

This query compares three numbers per service over the three days: the average of the hourly p99s, the p99 read from the merged sketches, and the exact p99 from the raw log.

```sql spark
WITH from_sketches AS (
  SELECT service,
         avg(euler_sketch_quantile(latency_sketch, 0.99)) AS average_of_hourly_p99,
         euler_sketch_quantile(euler_sketch_merge_agg(latency_sketch), 0.99) AS p99_from_merged_sketches
  FROM latency_hourly
  GROUP BY service
),
exact AS (
  SELECT service, percentile(latency_ms, 0.99) AS exact_p99
  FROM requests
  GROUP BY service
)
SELECT s.service, s.average_of_hourly_p99, s.p99_from_merged_sketches, e.exact_p99
FROM from_sketches AS s JOIN exact AS e ON s.service = e.service
ORDER BY s.service;
```

```text
service | average_of_hourly_p99 | p99_from_merged_sketches | exact_p99
checkout | 2244.72 | 2951.15 | 2965.52
search | 2957.23 | 3071.59 | 3094.28
```

The merged figure is within 1% of the exact one. The average is not, because quiet, fast night hours count as much as busy, slow day hours.

## What to watch out for

- **Store sketches, not percentiles.** A stored percentile cannot be merged. A stored sketch can.
- **Pick one accuracy level per column and record it.** Sketches built at different levels merge at the coarser level, so one coarse row lowers the accuracy of every window that includes it. An accuracy level is a whole number from 1 to 16 and is not the scaling factor m of the byte format. See [Storing sketches](../usage/storing-sketches.md#record-the-accuracy-level).
- **Timeouts are kept as they are.** The 5,000 ms cluster lands in its own bucket and is counted exactly. A p99.9 that falls in it returns a value within 1% of 5,000.
- **The exact count of slow requests is a different question.** For "what share of requests took longer than 300 ms", use the certain bounds in [SLO compliance from count bounds](slo-compliance.md).
