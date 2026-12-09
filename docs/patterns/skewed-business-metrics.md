# Skewed business metrics

For order values, basket sizes, prices and payouts, report the median and upper percentiles from a sketch, and keep the exact sum and count beside it for totals and means. On long-tailed data the mean sits far from the typical value, and a few large values move it.

**Read this when** a money or size metric has a long tail and people ask "what does a typical customer pay" or "how large are the top 1% of orders".

**Applies to:** EulerSketch 0.1.0 (in development, not yet released). The SQL is Spark SQL. The same functions exist in Trino and PostgreSQL, and [the function reference](../usage/functions.md) lists the syntax differences.

- **Up:** [Patterns index](README.md)
- **Related:** [Medians in aggregate tables](medians-in-aggregate-tables.md) · [Replacing approx_percentile](replacing-approx-percentile.md) · [Limits and gotchas](../usage/limits.md)
- **Deeper:** [Quantile guarantee (spec)](../SPEC.md#how-it-works) · [Sum and mean rules (spec)](../SPEC.md#bounds-sums-and-subtraction) · [Numeric inputs (spec)](../SPEC.md#numeric-inputs)

## The problem

Long-tailed metrics need percentiles, and percentiles over large tables are slow to compute exactly and cannot be stored and combined. A relative error suits money well: "the p99 order is 1,240, within 1%" is the kind of statement people expect, at 12 or at 12 million.

## Example data

Orders in two categories. Most are small consumer orders at x.99 prices, and 1 in 125 is a large business order.

```sql spark
CREATE TABLE orders USING parquet AS
SELECT id AS order_id,
       element_at(array('grocery', 'electronics'), CAST(1 + id % 2 AS INT)) AS category,
       CAST(CASE WHEN id % 250 IN (3, 8) THEN 2500 + pmod(id * 31, 20000)
                 ELSE (1 + pmod(id * 7919, 60) * (1 + 3 * (id % 2))) - 0.01
            END AS DECIMAL(12, 2)) AS order_value
FROM range(0, 100000);
```

`order_value` is a `DECIMAL(12, 2)` column. Pass it to the functions as it is. The library converts decimals itself, exactly, and the result is the same in every engine.

## Ad-hoc: percentiles in one call

For a one-off question, `euler_approx_percentiles` builds a sketch and reads several percentiles in one pass. q is a fraction from 0 to 1, so the 99th percentile is `0.99`.

```sql spark
SELECT category,
       avg(order_value) AS mean_order_value,
       euler_approx_percentiles(order_value, array(0.5, 0.9, 0.99)) AS p50_p90_p99
FROM orders
GROUP BY category
ORDER BY category;
```

```text
category | mean_order_value | p50_p90_p99
electronics | 219.714880 | [125.205, 219.192, 237.448]
grocery | 130.752880 | [30.8751, 55.1441, 58.554]
```

The mean is well above the median in both categories, because the business orders pull it up.

## Stored: a sketch with exact totals beside it

For a metric that is reported every day, store the sketch and the exact totals.

```sql spark
CREATE TABLE order_value_daily USING parquet AS
SELECT category,
       count(*) AS orders,
       sum(order_value) AS revenue,
       euler_sketch_agg(order_value) AS order_value_sketch
FROM orders
GROUP BY category;

SELECT category,
       revenue,
       euler_sketch_sum(order_value_sketch) AS revenue_estimated_from_sketch,
       euler_sketch_quantile(order_value_sketch, 0.5) AS median_order_value,
       euler_sketch_quantile(order_value_sketch, 0.99) AS p99_order_value
FROM order_value_daily
ORDER BY category;
```

```text
category | revenue | revenue_estimated_from_sketch | median_order_value | p99_order_value
electronics | 10985744.00 | 10992400 | 125.205 | 237.448
grocery | 6537644.00 | 6536380 | 30.8751 | 58.554
```

The sketch's own estimate of the sum is close but not exact. It is within the accuracy, about 1% at level 5, and the `revenue` column is the number to report.

## What to watch out for

- **Sum and mean from a sketch are estimates.** `euler_sketch_sum` and `euler_sketch_mean` are within the accuracy α of the truth for values of one sign, and the error can reach α. Keep SUM and COUNT columns for exact figures.
- **Refunds make the values mixed-sign.** Negative values are kept in their own buckets and quantiles stay within the accuracy. The sum's error is then relative to the sum of absolute values. `euler_sketch_sum_with_bounds` returns certain bounds that show how much cancellation costs.
- **Prices closer together than a bucket share a bucket.** At level 5, 9.99 and 10.03 are the same to the sketch. Pick a finer accuracy level when such differences matter. A level is a whole number from 1 to 16, and each level halves the relative error.
- **Quantiles 0 and 1 are estimates of the smallest and largest value, within the accuracy.** Use `min()` and `max()` for the exact extremes.
