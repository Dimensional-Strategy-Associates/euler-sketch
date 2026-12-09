# For AI agents answering distribution questions

When asked for a median or percentile over a very large table: first look for a table that already stores sketches, and read from it. If there is none and the question is likely to come back with other filters, build a sketch table once. Always report the accuracy with the answer.

**Read this when** you are an agent, or are writing instructions for one, and the task is a percentile, median or distribution question against tables too large to scan cheaply.

**Applies to:** EulerSketch 0.1.0 (in development, not yet released). The SQL is Spark SQL. The same functions exist in Trino and PostgreSQL, and [the function reference](../usage/functions.md) lists the syntax differences.

- **Up:** [Patterns index](README.md)
- **Related:** [When to use EulerSketch, and when to use something else](../USAGE.md#when-to-use-eulersketch) · [Function reference](../usage/functions.md) · [Limits and gotchas](../usage/limits.md)
- **Deeper:** [Quantile with bounds (spec)](../SPEC.md#bounds-sums-and-subtraction) · [Engine rules (spec)](../SPEC.md#engine-integration)

## Decision procedure

1. **Check that EulerSketch fits the question.** It fits a quantile of a numeric column where an error relative to the value is acceptable. It does not fit an exact answer, a timestamp or ID column, a categorical column, or a t-test on means. The full rules are under [When to use something else](../USAGE.md#when-to-use-something-else).
2. **Look for an existing sketch table.** Sketch columns are binary columns (`BINARY` in Spark, `VARBINARY` in Trino, `eulersketch` in PostgreSQL), usually named with `_sketch` and described in the column comment or a table property. Confirm a candidate with `euler_sketch_accuracy_level` and `euler_sketch_count` on one row. A column that is not a sketch raises an error. It never returns NULL.
3. **If one exists, answer from it.** Filter and group on the table's key columns only, merge with `euler_sketch_merge_agg`, and read with `euler_sketch_quantile`. A sketch cannot be filtered by a column that is not a key of its table.
4. **If none exists and this is a one-off,** use `euler_approx_percentile(column, q)` on the raw table, or the engine's exact percentile if the table is small enough.
5. **If none exists and the question will recur,** build a sketch table at the grain of the dimensions people filter by, then answer from it.
6. **Report the accuracy.** Say "median ≈ 48.2 (within 1%)", or give the certain bounds from `euler_sketch_quantile_with_bounds`.

## Rules that are easy to get wrong

- q is a fraction from 0 to 1. The median is `0.5`. `50` is an error.
- The accuracy level is a whole number from 1 to 16, with 5 (about 1%) the default. It is not the scaling factor m. `euler_sketch_agg(x, 16)` asks for level 16, about 0.0005%.
- Pass integer and decimal columns as they are. Do not cast them to double.
- Never average, sum or otherwise combine stored percentiles. Merge sketches, then read the percentile.
- `euler_sketch_agg` over no rows returns NULL.
- `euler_sketch_sum` and `euler_sketch_mean` are estimates within the accuracy. Use SUM and COUNT columns for exact totals.

## Example: check, answer and report

A table that an earlier job built, with one sketch per region per day:

```sql spark
CREATE TABLE orders USING parquet AS
SELECT date_add(DATE'2026-04-01', CAST(id % 7 AS INT)) AS day,
       element_at(array('EU', 'US', 'APAC'), CAST(1 + pmod(id * 13, 3) AS INT)) AS region,
       round((5D + 40D * x + 900D * x * x * x * x * x) * (1D + pmod(id * 13, 3) / 4D), 2) AS order_value
FROM (SELECT id, pmod(id * 7919, 99991) / 99991D AS x FROM range(0, 210000)) AS r;

CREATE TABLE order_value_daily USING parquet AS
SELECT day, region, euler_sketch_agg(order_value) AS order_value_sketch
FROM orders
GROUP BY day, region;
```

Step 2, confirm the column holds sketches and see their level and size:

```sql spark
SELECT min(euler_sketch_accuracy_level(order_value_sketch)) AS coarsest_level,
       max(euler_sketch_accuracy(order_value_sketch)) AS largest_relative_error,
       sum(euler_sketch_count(order_value_sketch)) AS order_count
FROM order_value_daily;
```

```text
coarsest_level | largest_relative_error | order_count
5 | 0.00999967 | 210000
```

Steps 3 and 6, answer "what was the median order value by region in the first week of April" with its bounds:

```sql spark
SELECT region, t.value AS median, t.value_lower, t.value_upper
FROM (
  SELECT region,
         euler_sketch_quantile_with_bounds(euler_sketch_merge_agg(order_value_sketch), 0.5) AS t
  FROM order_value_daily
  WHERE day BETWEEN DATE'2026-04-01' AND DATE'2026-04-07'
  GROUP BY region
) AS x
ORDER BY region;
```

```text
region | median | value_lower | value_upper
APAC | 79.0397 | 78.2571 | 79.838
EU | 52.9819 | 52.4573 | 53.517
US | 66.0195 | 65.3659 | 66.6863
```

Report it as: "The median order value in the EU was about `median`, and certainly between `value_lower` and `value_upper`", with the numbers from the row. The two bounds are the edges of the bucket that holds the true median, so the statement is certain for the data the sketches were built from.

## What to watch out for

- **The bounds are about the stored data, not about sampling.** They say where the median of the rows that were sketched lies. They are not a confidence interval for a population.
- **Check the level before promising an accuracy.** A table can hold sketches built at different levels, and a merge has the coarsest level of its inputs. `euler_sketch_accuracy` on the merged sketch gives the relative error that applies.
- **Do not build a sketch table for a column where relative error is meaningless,** such as epoch timestamps or IDs.
