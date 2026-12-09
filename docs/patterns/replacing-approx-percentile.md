# Replacing approx_percentile

Change `approx_percentile(x, 0.99)` to `euler_approx_percentile(x, 0.99)` to get a result with a guaranteed relative error on the value, about 1% by default. For several percentiles use the array form, `euler_approx_percentiles`. Move to `euler_sketch_agg` as soon as the result should be stored or merged.

**Read this when** a query uses the engine's `approx_percentile` today.

**Applies to:** EulerSketch 0.1.0 (in development, not yet released). The SQL is Spark SQL. The same functions exist in Trino and PostgreSQL, and [the function reference](../usage/functions.md) lists the syntax differences.

- **Up:** [Patterns index](README.md)
- **Related:** [Comparison with alternatives](../usage/comparison.md) · [Latency and SLO percentiles at scale](latency-slo-percentiles.md) · [Limits and gotchas](../usage/limits.md)
- **Deeper:** [One-call percentile rules (spec)](../SPEC.md#bounds-percentiles-and-tests-in-sql)

## The problem

An engine's `approx_percentile` bounds the error in rank: the value returned is the true value at a rank near the one asked for. On long-tailed data, a small step in rank near the top can be a large step in value, so the p99 or p99.9 can be far off in the units people read. The benchmark measures this on latency data under [value error of rank-error sketches](../../benchmarks/RESULTS.md#value-error-of-kll-and-t-digest-at-equal-size).

`euler_approx_percentile` bounds the error in the value instead: the result is within the accuracy of the true percentile, about 1% at the default level 5.

## Example data

```sql spark
CREATE TABLE requests USING parquet AS
SELECT CASE WHEN id % 4 = 0 THEN 'checkout' ELSE 'search' END AS service,
       (20D + 60D * x + 1500D * x * x * x * x * x * x) * (CASE WHEN id % 4 = 0 THEN 1.5D ELSE 1D END) AS latency_ms
FROM (SELECT id, pmod(id * 7919, 99991) / 99991D AS x FROM range(0, 100000)) AS r;
```

## The one-line change

Before:

```sql spark
SELECT service, approx_percentile(latency_ms, 0.99) AS p99_ms
FROM requests
GROUP BY service
ORDER BY service;
```

After:

```sql spark
SELECT service, euler_approx_percentile(latency_ms, 0.99) AS p99_ms
FROM requests
GROUP BY service
ORDER BY service;
```

```text
service | p99_ms
checkout | 2230.43
search | 1495.1
```

`euler_approx_percentile(x, q)` returns exactly what `euler_sketch_quantile(euler_sketch_agg(x), q)` returns. A third argument sets the accuracy level: `euler_approx_percentile(latency_ms, 0.99, 8)` asks for level 8, about 0.125%.

## Several percentiles: the array form

Two `euler_approx_percentile` calls in one query build two sketches. The array form builds one.

```sql spark
SELECT service, euler_approx_percentiles(latency_ms, array(0.5, 0.95, 0.99)) AS p50_p95_p99_ms
FROM requests
GROUP BY service
ORDER BY service;
```

```text
service | p50_p95_p99_ms
checkout | [111.047, 1754.52, 2230.43]
search | [72.9628, 1176.09, 1495.1]
```

## q is a fraction, not a percentage

The 99th percentile is `0.99`. `99` is an error, not p99.

```sql spark error
SELECT euler_approx_percentile(latency_ms, 99) FROM requests;
```

```text
invalid_quantile
```

## When to move to stored sketches

A percentile returned by any function, this one included, cannot be merged with another. If the same figure will be wanted per day and then per month, or by any combination of dimensions, store the sketch instead and read percentiles from merged sketches:

```sql spark
SELECT euler_sketch_quantile(euler_sketch_merge_agg(latency_sketch), 0.99) AS p99_ms_all_services
FROM (
  SELECT service, euler_sketch_agg(latency_ms) AS latency_sketch
  FROM requests
  GROUP BY service
) AS per_service;
```

```text
p99_ms_all_services
1863.01
```

The full recipe is [Latency and SLO percentiles at scale](latency-slo-percentiles.md).

## What to watch out for

- **The third argument is an accuracy level from 1 to 16, not an accuracy and not the scaling factor m.** Spark's `approx_percentile` takes an accuracy parameter such as 10000 in that position. Do not carry it over: `euler_approx_percentile(x, 0.5, 10000)` is an error.
- **q, the array and the level must be constants.** Spark rejects a q read from a column when it analyses the query.
- **The result is always a double,** whatever the input type. Spark's `approx_percentile` returns the input's type.
- **The result is a bucket's value, not one of the input values.** It is within the accuracy of the true percentile but is usually not a value that occurs in the data.
- **A NULL q gives NULL, and a column with nothing to count gives NULL.**
