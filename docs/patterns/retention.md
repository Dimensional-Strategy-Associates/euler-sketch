# Keeping distributions after raw data expires

Build daily sketches before the retention job deletes the raw rows. The sketches are small, stay for years, and still answer percentile questions over any range of days. A sketch is not an anonymization method.

**Read this when** raw events are deleted after a retention period and you still need long-term distribution trends.

**Applies to:** EulerSketch 0.1.0 (in development, not yet released). The SQL is Spark SQL. The same functions exist in Trino and PostgreSQL, and [the function reference](../usage/functions.md) lists the syntax differences.

- **Up:** [Patterns index](README.md)
- **Related:** [Latency and SLO percentiles at scale](latency-slo-percentiles.md) · [Storing sketches](../usage/storing-sketches.md)
- **Deeper:** [Value bounds of a bucket (spec)](../SPEC.md#bounds-sums-and-subtraction) · [Format versions and later readers (spec)](../SPEC.md#out-of-scope-for-v1)

## The problem

Retention rules delete rows after 30 or 90 days. Stored sums and counts survive, but a stored percentile only answers for the exact window it was computed over. Two years later, "how did the median change quarter by quarter" has no answer.

## Example data and build query

Seven days of response sizes, sketched per day.

```sql spark
CREATE TABLE responses USING parquet AS
SELECT CAST(id % 7 AS INT) AS day_number,
       200D + 5000D * x + 900000D * x * x * x * x * x * x AS response_bytes
FROM (SELECT id, pmod(id * 7919, 99991) / 99991D AS x FROM range(0, 70000)) AS r;

CREATE TABLE response_size_daily USING parquet AS
SELECT day_number,
       count(*) AS responses,
       euler_sketch_agg(response_bytes) AS size_sketch
FROM responses
GROUP BY day_number;
```

## The raw data expires

```sql spark
DROP TABLE responses;
```

## Read query: the sketches still answer

```sql spark
SELECT euler_sketch_count(euler_sketch_merge_agg(size_sketch)) AS responses,
       euler_sketch_quantiles(euler_sketch_merge_agg(size_sketch), array(0.5, 0.9, 0.99)) AS p50_p90_p99_bytes
FROM response_size_daily
WHERE day_number BETWEEN 2 AND 5;
```

```text
responses | p50_p90_p99_bytes
40000 | [16813.7, 484053, 847419]
```

## A sketch is not anonymous

A bucket that holds one value reveals that value to within the accuracy. This sketch holds a single salary, and its quantile bounds give the salary back to within about 1%:

```sql spark
SELECT t.value, t.value_lower, t.value_upper
FROM (
  SELECT euler_sketch_quantile_with_bounds(euler_sketch_agg(salary), 0.5) AS t
  FROM (VALUES (83250D)) AS one_person(salary)
) AS x;
```

```text
value | value_lower | value_upper
83278.9 | 82454.3 | 84120
```

Treat a sketch of personal data as personal data. Small groups, rare values and outliers can all be read back from the buckets.

## What to watch out for

- **Decide the grain before the raw data goes.** A sketch can be merged with others but never split or filtered. If a slice by region will be wanted later, build per region now.
- **Keep exact counts and sums as columns.** `euler_sketch_sum` and `euler_sketch_mean` are estimates within the accuracy, about 1% at level 5.
- **Build at the finest level you may ever need.** A sketch cannot be made more accurate later. An accuracy level is a whole number from 1 to 16, each level halving the relative error and growing the sketch by about 1.8 times on the benchmark's smooth data. It is not the scaling factor m of the byte format.
- **Until the first release the byte format can still change.** From 0.1.0 on, later versions must still read version 1 sketches.
