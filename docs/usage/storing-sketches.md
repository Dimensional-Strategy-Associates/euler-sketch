# Storing sketches

Store a sketch in an ordinary binary column: `BINARY` in Spark, `VARBINARY` in Trino, `eulersketch` or `bytea` in PostgreSQL. Write Parquet with zstd, use one accuracy level per column, and record that level in a table property or column comment. A level-5 sketch is typically a few hundred bytes to about 1.5 KB, whatever the number of values.

**Read this when** you are designing a table that holds sketches, or estimating how much space it will take.

**Applies to:** EulerSketch 0.1.0 (in development, not yet released). Until the first release the byte format can still change, so do not store sketches you need to keep.

- **Up:** [Usage guide](../USAGE.md)
- **Related:** [Write in one engine, read in another](../patterns/cross-engine.md) · [Limits and gotchas](limits.md) · [Keeping distributions after raw data expires](../patterns/retention.md)
- **Deeper:** [Binary layout (spec)](../SPEC.md#binary-layout) · [Parquet and Iceberg notes (spec)](../SPEC.md#engine-integration) · [Size results (benchmark)](../../benchmarks/RESULTS.md#size)

## Column types

| Engine | Column type | Notes |
| --- | --- | --- |
| Spark | `BINARY` | What `euler_sketch_agg` returns |
| Trino | `VARBINARY` | What `euler_sketch_agg` returns |
| PostgreSQL | `eulersketch` | Checks the bytes on the way in and prints as text. Casts to and from `bytea`, so a `bytea` column written by another system is read as `column::eulersketch` |
| Parquet, Iceberg, Delta | `BINARY` (Parquet `BYTE_ARRAY`) | No logical type is needed |
| Text files, logs, tickets | text | `euler_sketch_to_text` gives one line of Base64, and `euler_sketch_from_text` reads it back |

The bytes are the same in every one of them. Nothing has to be converted when a table written by one engine is read by another.

## A table of sketches in Spark

This creates a Parquet table with zstd compression, records the accuracy level in a column comment and a table property, and fills it.

```sql spark
CREATE TABLE latency_daily (
  day_number INT,
  requests BIGINT,
  latency_sketch BINARY COMMENT 'euler_sketch_agg(latency_ms), accuracy level 5 (about 1%)'
)
USING parquet
OPTIONS (compression 'zstd')
TBLPROPERTIES ('eulersketch.latency_sketch.accuracy_level' = '5');

INSERT INTO latency_daily
SELECT CAST(id % 3 AS INT) AS day_number,
       count(*) AS requests,
       euler_sketch_agg(20D + pmod(id * 7919, 1000) / 2D) AS latency_sketch
FROM range(0, 30000)
GROUP BY 1;

SELECT day_number, requests,
       length(latency_sketch) AS sketch_bytes,
       euler_sketch_accuracy_level(latency_sketch) AS accuracy_level
FROM latency_daily
ORDER BY day_number;
```

```text
day_number | requests | sketch_bytes | accuracy_level
0 | 10000 | 144 | 5
1 | 10000 | 144 | 5
2 | 10000 | 144 | 5
```

An Iceberg or Delta table is the same statement with `USING iceberg` or `USING delta`, where the cluster has that format installed. The sketch column is an ordinary binary column in all of them.

## Record the accuracy level

Every sketch carries its own level in its header, and `euler_sketch_accuracy_level(sketch)` reads it. But neither Spark nor Trino has a column type that can say "sketches at level 5", so nothing stops a job from writing a different level into the same column. Sketches at different levels merge at the coarser level, which lowers the accuracy of every merged result without an error.

- **Pick one level per column** and write it in the column comment or a table property, as the example above does.
- **Check a table** with one query over its sketches:

```sql spark
SELECT min(euler_sketch_accuracy_level(latency_sketch)) AS coarsest_level,
       max(euler_sketch_accuracy_level(latency_sketch)) AS finest_level
FROM latency_daily;
```

```text
coarsest_level | finest_level
5 | 5
```

An accuracy level is a whole number from 1 to 16, and it is not the scaling factor m that the header stores. Level 5, the default, is about 1%.

## How large a sketch is

A sketch's size depends on the range its values cover and on its accuracy level. It depends only weakly on how many values it holds, because more values mean larger counts in the same buckets, not more buckets.

Measured sizes of one sketch at level 5 (about 1%), from the [benchmark's size results](../../benchmarks/RESULTS.md#size). The datasets are synthetic and are described in the [dataset catalog](../../benchmarks/DATASETS.md).

| Dataset | Values | Decades covered | Bytes |
| --- | --- | --- | --- |
| `price_points` | 100M | 1.3 | 35 |
| `poisson_5` | 100M | 1.34 | 85 |
| `normal_100_15` | 100M | 1.05 | 235 |
| `page_load_ms` | 100M | 3.88 | 833 |
| `order_values` | 100M | 7.57 | 902 |
| `lognormal_4_1` | 100M | 5.08 | 976 |
| `api_latency_ms` | 100M | 5.44 | 1,248 |
| `file_sizes_bytes` | 100M | 13 | 2,193 |
| `payments` | 100M | 9.21 | 2,308 |
| `loguniform_12_decades` | 100M | 12 | 3,033 |

- **By level:** each level up multiplied the size by about 1.8 on these datasets. The [usage guide's level table](../USAGE.md#choosing-an-accuracy-level) lists all sixteen levels for two of them.
- **By range:** a sketch needs about s × ln(max / min) buckets, where s is 50 at level 5 and doubles with each level. The widest realistic case in the benchmark, values spread evenly over 12 decades, is the last row.
- **Few distinct values:** a column of small whole numbers or a few price points stays small at any level, because only the non-empty buckets are stored.
- **Upper limit:** at level 5 the whole range of doubles is about 70,900 buckets per sign, so a sketch cannot grow without bound.

To estimate a table: multiply the number of rows by the sketch size for data like yours, then expect the file format's compression to take a little more off.

## Compression

Sketches are already bit-packed, so compressing one sketch by itself does not shrink it: in the benchmark, zstd made a single level-5 sketch of 10 million lognormal values 772 bytes instead of 762 ([`lognormal_4_1` size file](../../benchmarks/results/size/lognormal_4_1.csv)). Compression helps across a column, where neighbouring sketches share headers and similar counts.

Use zstd at its default level for Parquet files that hold sketches. That is the recommendation of the [specification's Parquet and Iceberg notes](../SPEC.md#engine-integration), which report the column-level saving measured on a table of sketches.

## What to keep beside the sketch

A sketch answers quantile questions within its accuracy. Keep plain columns for what must be exact:

| Need | Column |
| --- | --- |
| Exact row count | `count(*)`. `euler_sketch_count` returns the same number for the values the sketch counted, which leaves out NULL, NaN and infinite inputs |
| Exact sum and mean | `sum(x)`. `euler_sketch_sum` and `euler_sketch_mean` are estimates within the accuracy |
| Exact minimum and maximum | `min(x)`, `max(x)`. Quantiles 0 and 1 are estimates |
| A t-test on means, a standard deviation | `count(*)`, `sum(x)`, `sum(x * x)` |
| Counts of special values, such as zeros or timeouts | `count_if(x = 0)` and the like |
| An exact share over a fixed threshold | `count_if(x > threshold)` |

## What to watch out for

- **Do not cast integer or decimal columns to double before building.** Pass them to `euler_sketch_agg` as they are, so every engine produces the same bytes.
- **A sketch cannot be split or filtered later.** Choose the grain of the table to match the filters people will use.
- **Equal sketches have equal bytes.** Writers produce one canonical encoding, so sketches can be compared and deduplicated as bytes. In PostgreSQL compare `a::bytea = b::bytea`.
- **A sketch of personal data is personal data.** A bucket holding one value reveals it to within the accuracy. See [a sketch is not anonymous](../patterns/retention.md#a-sketch-is-not-anonymous).
