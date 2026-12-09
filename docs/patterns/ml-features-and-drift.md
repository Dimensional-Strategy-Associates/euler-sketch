# ML features and drift monitoring

Keep one sketch per entity per day. A distribution feature over any window, such as a customer's median transaction amount over 90 days, is a merge of daily sketches. The same sketches show drift: compare a feature's quantiles between the training window and the serving window.

**Read this when** you maintain percentile features incrementally, or want a cheap check that a feature's distribution has not moved.

**Applies to:** EulerSketch 0.1.0 (in development, not yet released). The SQL is Spark SQL. The same functions exist in Trino and PostgreSQL, and [the function reference](../usage/functions.md) lists the syntax differences.

- **Up:** [Patterns index](README.md)
- **Related:** [Rolling windows with subtraction](rolling-windows.md) · [Data-quality monitoring](data-quality-monitoring.md) · [A/B experiments from stored sketches](ab-tests.md)
- **Deeper:** [Merge rules (spec)](../SPEC.md#decoding-merging-and-queries) · [Mann-Whitney rules (spec)](../SPEC.md#two-sample-tests)

## The problem

A feature such as "median transaction amount over the last 90 days" is expensive to recompute per customer per day from raw transactions. And a model's inputs drift: the serving data slowly stops looking like the training data, and nothing fails loudly.

## Example data

Transactions for three customers over 40 days. From day 30 on, every amount is 30% larger.

```sql spark
CREATE TABLE transactions USING parquet AS
SELECT CAST(id % 3 AS INT) AS customer_id,
       CAST(pmod(id * 17, 40) AS INT) AS day_number,
       (8D + 30D * x + 400D * x * x * x) * (1 + id % 3) * (CASE WHEN pmod(id * 17, 40) >= 30 THEN 1.3D ELSE 1D END) AS amount
FROM (SELECT id, pmod(id * 7919, 99991) / 99991D AS x FROM range(0, 60000)) AS r;
```

## Build query

```sql spark
CREATE TABLE customer_amount_daily USING parquet AS
SELECT customer_id, day_number,
       euler_sketch_agg(amount) AS amount_sketch
FROM transactions
GROUP BY customer_id, day_number;
```

## Read query: a window feature per entity

The median and p90 amount per customer over days 0 to 29, from the daily sketches:

```sql spark
SELECT customer_id,
       euler_sketch_quantile(euler_sketch_merge_agg(amount_sketch), 0.5) AS median_amount_30d,
       euler_sketch_quantile(euler_sketch_merge_agg(amount_sketch), 0.9) AS p90_amount_30d
FROM customer_amount_daily
WHERE day_number BETWEEN 0 AND 29
GROUP BY customer_id
ORDER BY customer_id;
```

```text
customer_id | median_amount_30d | p90_amount_30d
0 | 72.9628 | 326.997
1 | 146.929 | 658.49
2 | 219.192 | 982.352
```

To move the window forward a day without re-merging it, see [Rolling windows with subtraction](rolling-windows.md).

## Read query: drift between two windows

Compare the quantiles of the training window, days 0 to 29, with the serving window, days 30 to 39. The ratio of each pair of quantiles is the drift measure. `euler_sketch_ab_mann_whitney` adds one number for the whole distribution: `probability` is the share of pairs, one value from each window, in which the serving value is the larger, with ties counted as half. 0.5 means neither window tends to be larger.

```sql spark
WITH windows AS (
  SELECT euler_sketch_merge_agg(amount_sketch) FILTER (WHERE day_number < 30) AS training,
         euler_sketch_merge_agg(amount_sketch) FILTER (WHERE day_number >= 30) AS serving
  FROM customer_amount_daily
)
SELECT euler_sketch_quantile(serving, 0.5) / euler_sketch_quantile(training, 0.5) AS median_ratio,
       euler_sketch_quantile(serving, 0.99) / euler_sketch_quantile(training, 0.99) AS p99_ratio,
       euler_sketch_ab_mann_whitney(serving, training).probability AS probability_serving_larger
FROM windows;
```

```text
median_ratio | p99_ratio | probability_serving_larger
1.29693 | 1.29693 | 0.555773
```

Both ratios are close to the true shift of 1.3.

## What to watch out for

- **A ratio of two quantiles carries both errors.** Each quantile is within the accuracy α of the truth, so the ratio is within about 2α: 2% at level 5. Set drift thresholds well above that, or build at a finer level.
- **Shifts smaller than a bucket are invisible.** Two values closer than about 2α apart can share a bucket. A drift of 0.5% needs level 7 (about 0.25%) or finer to show.
- **`probability` is a drift score here, not a verdict.** With millions of values, the p-value of the same function is tiny for shifts too small to matter. Alert on the size of the shift, not on the p-value.
- **One accuracy level per feature column.** A level is a whole number from 1 to 16 and is not the scaling factor m of the byte format. Mixed levels merge at the coarser one.
