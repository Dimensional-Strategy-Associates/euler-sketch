# Medians in pre-aggregated tables and cubes

Put a sketch column in the aggregate table, next to the sums and counts. The median, or any other percentile, of any slice or combination of dimensions is then read from the aggregate table by merging sketches, with no scan of the raw data.

**Read this when** you maintain a summary table or cube and people ask for medians or percentiles that the table cannot serve today.

**Applies to:** EulerSketch 0.1.0 (in development, not yet released). The SQL is Spark SQL. The same functions exist in Trino and PostgreSQL, and [the function reference](../usage/functions.md) lists the syntax differences.

- **Up:** [Patterns index](README.md)
- **Related:** [Latency and SLO percentiles at scale](latency-slo-percentiles.md) · [Skewed business metrics](skewed-business-metrics.md) · [Storing sketches](../usage/storing-sketches.md)
- **Deeper:** [Merge rules (spec)](../SPEC.md#decoding-merging-and-queries) · [Sum and mean rules (spec)](../SPEC.md#bounds-sums-and-subtraction)

## The problem

Sums and counts are additive: the total for a region is the sum of its rows in the aggregate table. A median is not. The median of a region cannot be worked out from the medians of its rows, so a question about medians usually goes back to the raw data, however good the aggregate table is.

A sketch makes the median additive in the same sense. Merging the sketches of any set of rows gives the sketch of all their values, and its quantiles are within the accuracy of the true ones: about 1% at accuracy level 5, the default.

## Example data

Orders with a region, a device and a day. Order values are skewed, as money usually is.

```sql spark
CREATE TABLE orders USING parquet AS
SELECT id AS order_id,
       date_add(DATE'2026-04-01', CAST(id % 7 AS INT)) AS day,
       element_at(array('EU', 'US', 'APAC'), CAST(1 + pmod(id * 13, 3) AS INT)) AS region,
       element_at(array('mobile', 'desktop'), CAST(1 + pmod(id * 7, 2) AS INT)) AS device,
       round((5D + 40D * x + 900D * x * x * x * x * x)
             * (CASE WHEN pmod(id * 7, 2) = 1 THEN 1.6D ELSE 1D END)
             * (1D + pmod(id * 13, 3) / 4D), 2) AS order_value
FROM (SELECT id, pmod(id * 7919, 99991) / 99991D AS x FROM range(0, 210000)) AS r;
```

## Table design

One row per day, region and device: the grain of the cube. Keep exact totals as plain columns beside the sketch.

| Column | Type | Holds |
| --- | --- | --- |
| `day`, `region`, `device` | keys | The grain |
| `orders` | `BIGINT` | Exact count |
| `revenue` | `DOUBLE` | Exact sum. `euler_sketch_sum` is an estimate within about 1% and does not replace it |
| `order_value_sketch` | `BINARY` | `euler_sketch_agg(order_value)`, accuracy level 5 (about 1%) |

## Build query

```sql spark
CREATE TABLE orders_cube USING parquet AS
SELECT day, region, device,
       count(*) AS orders,
       sum(order_value) AS revenue,
       euler_sketch_agg(order_value) AS order_value_sketch
FROM orders
GROUP BY day, region, device;
```

## Read query: any slice from the cube

The median by region, over all days and devices, from the 42 rows of the cube:

```sql spark
SELECT region,
       sum(orders) AS orders,
       sum(revenue) / sum(orders) AS mean_order_value,
       euler_sketch_quantile(euler_sketch_merge_agg(order_value_sketch), 0.5) AS median_order_value,
       euler_sketch_quantile(euler_sketch_merge_agg(order_value_sketch), 0.9) AS p90_order_value
FROM orders_cube
GROUP BY region
ORDER BY region;
```

```text
region | orders | mean_order_value | median_order_value | p90_order_value
APAC | 70000 | 341.246 | 100.479 | 1085.67
EU | 70000 | 227.501 | 67.3532 | 727.744
US | 70000 | 284.339 | 83.9272 | 906.825
```

Change the `GROUP BY` to slice another way. Here the same cube answers by device, with the exact medians from the raw table beside them for comparison:

```sql spark
WITH from_cube AS (
  SELECT device, euler_sketch_quantile(euler_sketch_merge_agg(order_value_sketch), 0.5) AS median_from_cube
  FROM orders_cube
  GROUP BY device
),
exact AS (
  SELECT device, percentile(order_value, 0.5) AS exact_median
  FROM orders
  GROUP BY device
)
SELECT c.device, c.median_from_cube, e.exact_median
FROM from_cube AS c JOIN exact AS e ON c.device = e.device
ORDER BY c.device;
```

```text
device | median_from_cube | exact_median
desktop | 104.58 | 104.985
mobile | 66.0195 | 65.65
```

## What to watch out for

- **Every slice must be a union of whole rows.** A sketch can be merged with others but not split. A filter on a column that is not a key of the cube, such as one customer, needs a cube with that key or the raw data.
- **Keep SUM and COUNT columns for exact totals and means.** `euler_sketch_sum` and `euler_sketch_mean` are estimates within the accuracy, about 1% at level 5.
- **One accuracy level per sketch column.** Mixed levels merge at the coarser level. An accuracy level is a whole number from 1 to 16, not the scaling factor m of the byte format.
- **`euler_sketch_agg` over no rows returns NULL,** so a slice with no data gives a NULL sketch, and `euler_sketch_merge_agg` skips NULL sketches.
- **Size.** A sketch's size depends on the range of the values and the accuracy level, not on how many values it holds. See [how large a sketch is](../usage/storing-sketches.md#how-large-a-sketch-is) before adding one to a cube with many millions of rows.
