# Write in one engine, read in another

A sketch is the same bytes in every engine and library. Spark can build sketches into a table, and Trino, PostgreSQL, Python, Java or Rust can read, merge and query them with identical results.

**Read this when** one system builds summaries and another serves them, for example Spark jobs writing a lake table that Trino or a notebook queries.

**Applies to:** EulerSketch 0.1.0. Spark 3.5 to 4.3, Trino 467 to 484, PostgreSQL 15 to 19, Python 3.9 or later.

- **Up:** [Patterns index](README.md)
- **Related:** [Storing sketches](../usage/storing-sketches.md) · [Quick start in each engine and library](../usage/quick-start.md)
- **Deeper:** [Binary layout (spec)](../SPEC.md#binary-layout) · [Text form (spec)](../SPEC.md#text-form) · [Numeric inputs (spec)](../SPEC.md#numeric-inputs) · [Conformance suite](../CONFORMANCE.md)

## The problem

Most sketch formats belong to one engine. A digest written by one system is opaque bytes to the next, so the summaries have to be rebuilt wherever they are needed.

EulerSketch has one byte format, and every implementation must pass the same conformance suite: equal values give equal bytes, and equal bytes give bit-identical quantiles. A table of sketches is therefore readable by anything that can read a binary column.

## Build in Spark

```sql spark
CREATE TABLE page_loads USING parquet AS
SELECT date_add(DATE'2026-05-01', CAST(id % 2 AS INT)) AS day,
       CAST(200 + pmod(id * 7919, 400) AS INT) AS load_ms
FROM range(0, 5000);

CREATE TABLE page_load_daily USING parquet AS
SELECT day, euler_sketch_agg(load_ms) AS load_sketch
FROM page_loads
GROUP BY day;
```

`load_ms` is an `INT` column and goes to `euler_sketch_agg` as it is. Do not cast it to double first: the library converts whole numbers and decimals itself, so every engine lands every value in the same bucket.

In a lake, write `page_load_daily` as an Iceberg, Delta or Parquet table. The sketch column is an ordinary binary column, and Trino reads it as `VARBINARY`.

## Read in Spark

```sql spark
SELECT euler_sketch_quantile(euler_sketch_merge_agg(load_sketch), 0.5) AS median_ms,
       euler_sketch_quantile(euler_sketch_merge_agg(load_sketch), 0.99) AS p99_ms,
       euler_sketch_count(euler_sketch_merge_agg(load_sketch)) AS page_loads
FROM page_load_daily;
```

```text
median_ms | p99_ms | page_loads
399.395 | 595.827 | 5000
```

## The same sketches as text

To show the other engines reading the same bytes without a shared catalog, this page moves one day's sketch as text. `euler_sketch_to_text` gives a sketch as one line of Base64, which is the same in every engine.

```sql spark
SELECT euler_sketch_to_text(load_sketch) AS sketch_text
FROM page_load_daily
WHERE day = DATE'2026-05-01';
```

```text
sketch_text
AQQQOJAEBk2WZRmWlVlWaqVWmgaZWZplWZambJqyKccGZizHs/zLs+/H/v//Bz+f0sdc/n4=
```

## Read in Trino

With a shared table the query is the Spark read query unchanged, apart from the catalog name. Here the sketch comes in as the text above:

```sql trino
SELECT euler_sketch_quantile(sketch, 0.5) AS median_ms,
       euler_sketch_quantile(sketch, 0.99) AS p99_ms,
       euler_sketch_count(sketch) AS page_loads
FROM (SELECT euler_sketch_from_text('AQQQOJAEBk2WZRmWlVlWaqVWmgaZWZplWZambJqyKccGZizHs/zLs+/H/v//Bz+f0sdc/n4=') AS sketch) AS t;
```

```text
median_ms | p99_ms | page_loads
399.395 | 595.827 | 2500
```

## Read in PostgreSQL

The `eulersketch` type reads the text form directly. A `bytea` column loaded from Parquet is read by casting it: `load_sketch::eulersketch`.

```sql postgres
SELECT euler_sketch_quantile(sketch, 0.5) AS median_ms,
       euler_sketch_quantile(sketch, 0.99) AS p99_ms,
       euler_sketch_count(sketch) AS page_loads
FROM (SELECT 'AQQQOJAEBk2WZRmWlVlWaqVWmgaZWZplWZambJqyKccGZizHs/zLs+/H/v//Bz+f0sdc/n4='::eulersketch AS sketch) AS t;
```

```text
median_ms | p99_ms | page_loads
399.395 | 595.827 | 2500
```

## Read in Python

```python
from eulersketch import LadderEulerSketch

text = "AQQQOJAEBk2WZRmWlVlWaqVWmgaZWZplWZambJqyKccGZizHs/zLs+/H/v//Bz+f0sdc/n4="
sketch = LadderEulerSketch.from_text(text)
print(sketch.quantile(0.5), sketch.quantile(0.99), sketch.count)
print(sketch.to_text() == text)
```

```text
399.39464002869363 595.8267881003495 2500
True
```

`from_bytes` does the same for the raw bytes of a binary column, for example a column read with PyArrow.

## What to watch out for

- **Pass integer and decimal columns straight to `euler_sketch_agg`.** An engine's own cast to double can round a large integer or a decimal differently from another engine's, and a one-bit difference can move a value to the next bucket.
- **A malformed sketch is an error, never NULL.** Bytes that are not a sketch fail in every function. In PostgreSQL they fail earlier, when the text is read or the `bytea` is cast.
- **Only the stored bytes are shared.** Each engine has its own way to return multi-field results: a struct in Spark, a ROW in Trino and a row with named columns in PostgreSQL. See [reading multi-field results](../usage/functions.md#reading-a-result-with-several-fields).
- **The byte format is fixed as of 0.1.0.** Every later version reads sketches written by 0.1.0 or later. Sketches written by a build older than 0.1.0 are not covered.
