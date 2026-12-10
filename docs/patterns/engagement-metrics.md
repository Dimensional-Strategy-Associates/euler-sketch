# Engagement and session metrics

Build one sketch per day for each combination of the dimensions people slice by, such as device, region and app version. Session length, time to first action and items per session can then be read for any slice and any date range by merging sketches.

**Read this when** engagement metrics come from very large event or UI-logging tables and are sliced many ways.

**Applies to:** EulerSketch 0.1.0 (in development, not yet released). The SQL is Spark SQL. The same functions exist in Trino and PostgreSQL, and [the function reference](../usage/functions.md) lists the syntax differences.

- **Up:** [Patterns index](README.md)
- **Related:** [Medians in aggregate tables](medians-in-aggregate-tables.md) · [A/B experiments from stored sketches](ab-tests.md) · [Limits and gotchas](../usage/limits.md)
- **Deeper:** [Zero and negative values (spec)](../SPEC.md#index-mapping) · [Count between thresholds (spec)](../SPEC.md#bounds-sums-and-subtraction)

## The problem

Session metrics have awkward shapes: a spike of zero-length bounces, a long body, and a spike at the session timeout. An average hides all three. Percentiles show them, but the event table is too large to scan for every slice.

## Example data

One row per session. One session in five is a bounce of 0 seconds, and sessions are cut off at 1,800 seconds.

```sql spark
CREATE TABLE sessions USING parquet AS
SELECT id AS session_id,
       date_add(DATE'2026-06-01', CAST(id % 2 AS INT)) AS day,
       element_at(array('ios', 'android', 'web'), CAST(1 + pmod(id * 11, 3) AS INT)) AS device,
       element_at(array('4.1', '4.2'), CAST(1 + pmod(id * 5, 2) AS INT)) AS app_version,
       CASE WHEN id % 5 = 0 THEN 0D
            ELSE least(1800D, (10D + 300D * x + 2000D * x * x * x * x * x * x) * (CASE WHEN pmod(id * 11, 3) = 2 THEN 0.6D ELSE 1D END))
       END AS session_seconds
FROM (SELECT id, pmod(id * 7919, 99991) / 99991D AS x FROM range(0, 120000)) AS r;
```

## Table design and build query

One row per day, device and app version, with the count of bounces as its own exact column.

```sql spark
CREATE TABLE session_daily USING parquet AS
SELECT day, device, app_version,
       count(*) AS sessions,
       count_if(session_seconds = 0) AS bounces,
       euler_sketch_agg(session_seconds) AS session_seconds_sketch
FROM sessions
GROUP BY day, device, app_version;
```

## Read query

Median and p90 session length by device, over both days and both app versions:

```sql spark
SELECT device,
       sum(sessions) AS sessions,
       sum(bounces) / sum(sessions) AS bounce_share,
       euler_sketch_quantiles(euler_sketch_merge_agg(session_seconds_sketch), array(0.5, 0.9, 0.99)) AS p50_p90_p99_seconds
FROM session_daily
GROUP BY device
ORDER BY device;
```

```text
device | sessions | bounce_share | p50_p90_p99_seconds
android | 40000 | 0.2 | [127.734, 1176.09, 1789.96]
ios | 40000 | 0.2 | [127.734, 1176.09, 1789.96]
web | 40000 | 0.2 | [77.4746, 699.209, 1299.78]
```

The p99 is the 1,800-second cap, within 1%: the spike at the cap is counted in its own bucket.

To leave the bounces out of the percentiles, build a second sketch with a filter, `euler_sketch_agg(session_seconds) FILTER (WHERE session_seconds > 0)`. A sketch cannot be filtered after it is built.

## What to watch out for

- **Zeros are counted, not dropped.** A zero goes into the sketch's zero count, and a median over data that is half zeros is 0. NULL values are skipped.
- **Keep exact counts of special values as columns.** The share of bounces above comes from the `bounces` column. The sketch gives certain bounds on a count between two thresholds, but not a single exact number. See [SLO compliance from count bounds](slo-compliance.md).
- **Choose the unit of a row before building.** One value per session and one value per user answer different questions, and a sketch of one cannot be turned into the other. For experiments, see the unit-of-analysis rule in [A/B experiments from stored sketches](ab-tests.md#one-value-per-user-or-one-per-event).
- **One accuracy level per column.** The default level 5 is about 1%. A level is a whole number from 1 to 16 and is not the scaling factor m of the byte format.
