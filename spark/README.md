# EulerSketch Spark plugin

The Apache Spark plugin adds twenty-two SQL functions to Spark. Sketches are stored in ordinary `BINARY` columns, in the one byte format that every EulerSketch implementation reads and writes, so a sketch built by a Spark job is readable byte for byte by the Java, Rust and Python libraries and by the other engine plugins.

New to EulerSketch? The [usage guide](../docs/USAGE.md) says when to use it and how, with [recipes for common cases](../docs/patterns/README.md). This README covers this implementation only.

The behaviour it implements is in [`docs/SPEC.md`](../docs/SPEC.md) under "Engine integration".

```sql spark
-- Example data: 9,000 requests over the first 90 days of 2026.
CREATE TABLE requests USING parquet AS
SELECT date_add(DATE '2026-01-01', CAST(id % 90 AS INT)) AS day,
       20D + pmod(id * 7919, 1000) / 2D AS latency_ms
FROM range(0, 9000);

-- Build one sketch per day, at the default accuracy level 5 (about 1%).
CREATE TABLE daily USING parquet AS
SELECT day, euler_sketch_agg(latency_ms) AS sketch
FROM requests
GROUP BY day;

-- Merge the days into months and read quantiles from the merged sketches.
SELECT month,
       euler_sketch_quantile(sketch, 0.5)                AS median,
       euler_sketch_quantiles(sketch, array(0.9, 0.99))  AS tail,
       euler_sketch_count(sketch)                        AS requests
FROM (
  SELECT trunc(day, 'MM') AS month, euler_sketch_merge_agg(sketch) AS sketch
  FROM daily
  GROUP BY 1
)
ORDER BY month;
```

```text
month | median | tail | requests
2026-01-01 | 267.722 | [468.694, 517.987] | 3100
2026-02-01 | 267.722 | [468.694, 517.987] | 2800
2026-03-01 | 267.722 | [468.694, 517.987] | 3100
```

Every example in this README runs in the plugin's tests, in the order shown, and the block after an example is its result.

## Supported versions

Each Spark line has its own build, tested in continuous integration on every Java version that line runs on.

| Spark | Scala | Java | Artifact |
| --- | --- | --- | --- |
| 3.5 | 2.12 | 8, 11, 17 | `eulersketch-spark-3.5_2.12` |
| 3.5 | 2.13 | 8, 11, 17 | `eulersketch-spark-3.5_2.13` |
| 4.0 | 2.13 | 17, 21 | `eulersketch-spark-4.0_2.13` |
| 4.1 | 2.13 | 17, 21 | `eulersketch-spark-4.1_2.13` |
| 4.2 | 2.13 | 17, 21, 25 | `eulersketch-spark-4.2_2.13` |
| 4.3 | 2.13 | 17, 21, 25 | `eulersketch-spark-4.3_2.13` |

The plugin needs two jars on the classpath: its own and `eulersketch-core`, the Java library that owns the format. It has no other dependencies. Spark and the Scala library come from the cluster.

## Setting it up

Download the two jars from the [0.1.0 release](https://github.com/Dimensional-Strategy-Associates/euler-sketch/releases/tag/v0.1.0): the plugin jar named in the table above for your Spark line, with `-0.1.0.jar` at the end, and `eulersketch-core-0.1.0.jar`. They are not on Maven Central yet.

Add the two jars to the cluster, then name the extension in the Spark configuration. Every session then has the functions, in SQL and in every language.

```properties
spark.sql.extensions=com.dimensionalstrategy.eulersketch.spark.EulerSketchExtensions
```

With `spark-submit` or `spark-sql` that is `--conf spark.sql.extensions=...`. If the setting already names another extension, list both, separated by a comma.

Where the configuration cannot be changed, such as a notebook attached to a running cluster, add the functions to the session instead. They are then temporary functions that last as long as the session.

<!-- example: spark/src/test/scala/com/dimensionalstrategy/eulersketch/spark/docs/ReadmeExamples.scala#register -->
```scala
import com.dimensionalstrategy.eulersketch.spark.EulerSketchFunctions
EulerSketchFunctions.register(spark)
```

## Accuracy levels

`euler_sketch_agg` takes an accuracy level, a whole number from 1 to 16. Each level is twice as accurate as the one before, and level 5, about 1%, is the default.

| Level | Relative error | Level | Relative error |
| --- | --- | --- | --- |
| 1 | about 16% | 9 | about 0.0625% |
| 2 | about 8% | 10 | about 0.031% |
| 3 | about 4% | 11 | about 0.016% |
| 4 | about 2% | 12 | about 0.0078% |
| 5 (default) | about 1% | 13 | about 0.0039% |
| 6 | about 0.5% | 14 | about 0.002% |
| 7 | about 0.25% | 15 | about 0.001% |
| 8 | about 0.125% | 16 | about 0.0005% |

**The accuracy level is not the scaling factor m** that the specification and the byte format talk about. Level L means m = 2^(L − 1), so `euler_sketch_agg(x, 16)` asks for level 16, about 0.0005%, not for the scaling factor 16, which is level 5. No SQL function takes or returns m.

The level must be a constant whole number. A NULL level, a level read from a column, a decimal such as `5.0`, or a number outside 1 to 16 fails the query when it is analysed, before any data is read.

Sketches built at any two levels merge, and the result has the coarser (lower) level.

## Functions

| Function | Returns | What it does |
| --- | --- | --- |
| `euler_sketch_agg(value [, accuracy_level])` | `BINARY` | Aggregate. Builds a sketch from a numeric column |
| `euler_sketch_merge_agg(sketch)` | `BINARY` | Aggregate. Merges stored sketches, for example daily into monthly |
| `euler_sketch_merge(a, b)` | `BINARY` | Merges two sketches |
| `euler_sketch_quantile(sketch, q)` | `DOUBLE` | The value at quantile q, such as 0.5 for the median |
| `euler_sketch_quantiles(sketch, array)` | `ARRAY<DOUBLE>` | Several quantiles in one decode |
| `euler_sketch_count(sketch)` | `BIGINT` | The total number of values counted |
| `euler_sketch_accuracy(sketch)` | `DOUBLE` | The relative accuracy, such as 0.0099997 at level 5 |
| `euler_sketch_accuracy_level(sketch)` | `INT` | The sketch's accuracy level, 1 to 16 |
| `euler_sketch_to_text(sketch)` | `STRING` | The sketch as one line of Base64, for copying between systems |
| `euler_sketch_from_text(text)` | `BINARY` | Reads a sketch back from that text |

The rules, which are the same in every engine:

- **Values.** `euler_sketch_agg` accepts `TINYINT`, `SMALLINT`, `INT`, `BIGINT`, `FLOAT`, `DOUBLE` and every `DECIMAL`. Whole numbers and decimals are converted to doubles by the EulerSketch library itself, never by a Spark cast, so the same number lands in the same bucket in every engine. Text and other types are an error, not a cast.
- **Skipped values.** NULL, NaN and infinite values are skipped, and so is a decimal too large for a double.
- **Nothing to count.** `euler_sketch_agg` over no rows, or over only skipped values, returns NULL, not an empty sketch.
- **Merging.** `euler_sketch_merge_agg` skips NULL sketches and returns NULL over no sketches. If at least one sketch went in, even an empty one, the result is a sketch.
- **NULL arguments.** Every scalar function returns NULL when any argument is NULL.
- **Quantiles.** q must be from 0 to 1. Anything else, NaN included, is an error, even for an empty sketch. An empty sketch has no quantiles, so `euler_sketch_quantile` returns NULL for it. `euler_sketch_quantiles` returns an array with the input array's length and order, with NULL where the input has NULL.
- **Malformed sketches.** Bytes that are not a well-formed sketch are an error in every function. They are never treated as NULL or as an empty sketch.
- **No level.** A sketch written by a library with a scaling factor that is not a power of two has no accuracy level, and `euler_sketch_accuracy_level` returns NULL for it. Every other function reads it like any other sketch.
- **Factors that cannot merge.** Two such sketches merge only when one scaling factor divides the other. `euler_sketch_merge_agg` fails if any two of its inputs cannot merge, whatever order the rows arrive in. Sketches built by `euler_sketch_agg` always merge.

A function that fails at run time raises `EulerSketchFunctionException`, which Spark reports as the cause of the failed query. Its message names the function and ends with a short code: `malformed_sketch`, `invalid_quantile`, `incompatible_factors`, `count_limit`, `total_overflow`, `invalid_value`, `invalid_range`, `sum_too_large` or `negative_count`.

## Percentiles, bounds, sums and tests

Twelve more functions read more from the same sketches. None of them changes what a sketch stores.

| Function | Returns | What it does |
| --- | --- | --- |
| `euler_approx_percentile(value, q [, accuracy_level])` | `DOUBLE` | Aggregate. The value at quantile q of a numeric column, in one call |
| `euler_approx_percentiles(value, array [, accuracy_level])` | `ARRAY<DOUBLE>` | Aggregate. Several quantiles of a column from one sketch |
| `euler_sketch_rank_bounds(sketch, value)` | `STRUCT<lower: DOUBLE, upper: DOUBLE>` | The certain range that holds the fraction of values at or below `value` |
| `euler_sketch_count_between_bounds(sketch, low, high)` | `STRUCT<lower: BIGINT, upper: BIGINT>` | The certain range that holds the number of values above `low` and at or below `high` |
| `euler_sketch_quantile_with_bounds(sketch, q)` | `STRUCT<value: DOUBLE, value_lower: DOUBLE, value_upper: DOUBLE, rank_lower: DOUBLE, rank_upper: DOUBLE>` | The quantile with the bounds on its value and on its rank |
| `euler_sketch_sum(sketch)` | `DOUBLE` | The estimated sum of the values |
| `euler_sketch_mean(sketch)` | `DOUBLE` | The estimated mean of the values |
| `euler_sketch_sum_with_bounds(sketch)` | `STRUCT<value: DOUBLE, lower: DOUBLE, upper: DOUBLE>` | The estimated sum with bounds that always contain the true sum |
| `euler_sketch_mean_with_bounds(sketch)` | `STRUCT<value: DOUBLE, lower: DOUBLE, upper: DOUBLE>` | The estimated mean with bounds that always contain the true mean |
| `euler_sketch_subtract(a, b)` | `BINARY` | Removes sketch b's counts from sketch a, the inverse of `euler_sketch_merge` |
| `euler_sketch_ab_mann_whitney(a, b)` | `STRUCT<probability: DOUBLE, probability_lower: DOUBLE, probability_upper: DOUBLE, p_value: DOUBLE>` | Tests whether values of sketch a tend to be larger than values of sketch b |
| `euler_sketch_ab_threshold_test(a, b, threshold)` | `STRUCT<share_a: DOUBLE, share_b: DOUBLE, p_value: DOUBLE>` | Tests whether the share of values above `threshold` differs between the two sketches |

A result with several fields is a struct with the names above. Read one field as `euler_sketch_rank_bounds(sketch, 250).upper`, or all of them:

```sql spark
SELECT day, t.*
FROM (SELECT day, euler_sketch_sum_with_bounds(sketch) AS t FROM daily)
WHERE day <= DATE '2026-01-03'
ORDER BY day;
```

```text
day | value | lower | upper
2026-01-01 | 26762 | 26497.1 | 27032.3
2026-01-02 | 27188.1 | 26918.9 | 27462.7
2026-01-03 | 27146.4 | 26877.6 | 27420.6
```

**Percentiles in one call.** `euler_approx_percentile(x, 0.99)` returns exactly what `euler_sketch_quantile(euler_sketch_agg(x), 0.99)` returns, with the same inputs, the same skipped values, the same accuracy levels and NULL over nothing to count. The result is always a double.

- **q is a fraction from 0 to 1, not a percentage.** The 99th percentile is `0.99`; `99` is an error.
- q and the array must be constants, like the accuracy level. A q read from a column, a NaN, or a number outside 0 to 1 fails the query when it is analysed. A NULL q, or a NULL array, gives NULL.
- **For several percentiles use the array form.** Two `euler_approx_percentile` calls in one query build two sketches; `euler_approx_percentiles(x, array(0.5, 0.9, 0.99))` builds one.
- **Store sketches, not percentiles.** A stored percentile cannot be merged, and a stored sketch can. For anything that will be kept and combined later, such as daily results rolled up into months, store `euler_sketch_agg(x)` and read the percentiles from the merged sketch.

**Bounds are certain.** Bucket counts are exact, so the bounds are not confidence intervals: the true answer for the values the sketch was built from is always inside them. A rank is the fraction of values at or below a value. In `euler_sketch_count_between_bounds` a NULL `low` or `high` means no limit on that side, which is the one place where a NULL argument does not give NULL. An empty sketch gives NULL from every one of these functions except that one, which gives 0 and 0.

**Sums and means are estimates, not exact.** `euler_sketch_sum` and `euler_sketch_mean` are within the sketch's accuracy of the truth when all values have the same sign, about 1% at level 5, and the error can reach that limit: a column of one million rows that all hold `1.0` sums to about 1,010,000, because 1.0 sits on the low edge of its bucket. With mixed signs the error is within the accuracy times the sum of the absolute values, so positives and negatives that cancel can leave a large relative error; the with-bounds forms show when that has happened. Where an exact total matters, keep an ordinary `SUM` column beside the sketch.

**Subtraction** undoes a merge, which is what a sliding window needs: a 30-day sketch becomes the next 30-day sketch by merging the new day and subtracting the oldest. A sketch holds counts, not values, so it can only refuse a subtraction that would take a count below zero. Subtract only what was merged in.

**Comparing two groups.** The two `ab` functions compare two sketches, such as the arms of an A/B experiment, and return a two-sided p-value. They take sketches of any size and answer in one pass over the buckets.

The two examples below use these tables: 10,000 checkout events and 9,000 orders from 3,000 users, half of each in either arm.

```sql spark
CREATE TABLE checkout_events USING parquet AS
SELECT CASE WHEN id % 2 = 0 THEN 'control' ELSE 'treatment' END AS arm,
       20D + pmod(id * 7919, 1000) / 2D + 5D * (id % 2) AS latency_ms
FROM range(0, 10000);

CREATE TABLE orders USING parquet AS
SELECT id % 3000 AS user_id,
       CASE WHEN id % 2 = 0 THEN 'control' ELSE 'treatment' END AS arm,
       (16D + pmod(id * 7919, 400)) / 4D + 2D * (id % 2) AS amount
FROM range(0, 9000);
```

One value per event: do checkout latencies differ between the arms?

```sql spark
SELECT t.probability, t.p_value
FROM (
  SELECT euler_sketch_ab_mann_whitney(
           euler_sketch_agg(latency_ms) FILTER (WHERE arm = 'treatment'),
           euler_sketch_agg(latency_ms) FILTER (WHERE arm = 'control')) AS t
  FROM checkout_events
) AS x;
```

```text
probability | p_value
0.510812 | 0.0611044
```

One value per user: does the share of users who spent more than 100 differ?

```sql spark
SELECT t.share_a, t.share_b, t.p_value
FROM (
  SELECT euler_sketch_ab_threshold_test(
           euler_sketch_agg(spend) FILTER (WHERE arm = 'treatment'),
           euler_sketch_agg(spend) FILTER (WHERE arm = 'control'),
           100) AS t
  FROM (SELECT user_id, arm, sum(amount) AS spend FROM orders GROUP BY user_id, arm) AS per_user
) AS x;
```

```text
share_a | share_b | p_value
0.890667 | 0.865333 | 0.0340225
```

- **What a row is, is your choice.** A p-value assumes the values are independent. When users were assigned to the arms, a sketch of one value per user, as in the second query, meets that; a sketch of one value per event treats every event as independent, which overstates the evidence when a few users produce many events.
- **`probability`** is the share of pairs, one value from each sketch, in which a's value is the larger, with ties counted as half. Above 0.5 means a tends to be larger. Its two bounds say how far values sharing a bucket could move it.
- **The threshold test** splits at the top of the threshold's bucket, at most about twice the sketch's accuracy above the threshold asked for, and its p-value is exactly what the raw values would give for that split.
- **`p_value` is NULL** when the test cannot be computed: every value of both sketches is in one bucket, or on one side of the threshold. The other fields are still returned. If either sketch is empty the whole result is NULL.
- There is no minimum sample size. The p-values are the large-sample forms of both tests, and `euler_sketch_count` says how much data stands behind one.

## DataFrame API

All twenty-two functions exist for the Scala and Java DataFrame API, with the same names and arguments. They call the SQL functions by name, so the session must have them.

<!-- example: spark/src/test/scala/com/dimensionalstrategy/eulersketch/spark/docs/ReadmeExamples.scala#dataframe-api -->
```scala
import com.dimensionalstrategy.eulersketch.spark.functions._
import org.apache.spark.sql.functions.col

val daily = requests.groupBy("day").agg(euler_sketch_agg(col("latency_ms")).as("sketch"))
val fine = requests.agg(euler_sketch_agg(col("latency_ms"), 8).as("sketch")) // accuracy level 8
val p99 = daily.select(euler_sketch_quantile(col("sketch"), 0.99))
```

In PySpark, call the SQL functions through `expr` or `call_function`. There is no Python package to install.

```python pyspark
from pyspark.sql import functions as F

requests = spark.table("requests")
daily = requests.groupBy("day").agg(F.call_function("euler_sketch_agg", F.col("latency_ms")).alias("sketch"))
p99 = daily.select("day", F.expr("euler_sketch_quantile(sketch, 0.99)").alias("p99_ms"))
p99.orderBy("day").show(3)
```

```text
+----------+------------------+
|       day|            p99_ms|
+----------+------------------+
|2026-01-01|507.73009677939973|
|2026-01-02| 517.9869251062582|
|2026-01-03| 517.9869251062582|
+----------+------------------+
only showing top 3 rows
```

## Storing sketches

Write sketches to Parquet, Iceberg or Delta as an ordinary binary column. zstd at its default level is the recommended codec. A table property or a column comment is a good place to record the accuracy level the column was built at, since Spark has no parameterized type that could carry it.

## How it is built

- The aggregates are native Catalyst aggregates in the style of `approx_percentile`: the sketch stays in memory as an object across the rows of a partition and becomes bytes only between stages.
- The plugin is written in Scala and holds no sketch arithmetic: encoding, decoding, merging, quantiles and number conversion are all calls into `eulersketch-core`.
- One source tree builds for every Spark line. It uses only Catalyst interfaces that are the same from Spark 3.5 to 4.3.

## Building and testing

From the repository root, pick a Spark line with a Maven profile. With no profile the build uses the newest line.

```console
mvn verify -pl spark -am -Pspark-3.5                 # Spark 3.5, Scala 2.12
mvn verify -pl spark -am -Pspark-3.5,scala-2.13      # Spark 3.5, Scala 2.13
mvn verify -pl spark -am -Pspark-4.0                 # also spark-4.1, spark-4.2, spark-4.3
```

Run it on a Java version that Spark line supports. The Spark 3.5 build for Scala 2.13 also needs Java 17 or older to compile, because the Scala release that Spark 3.5 uses cannot read newer JDKs. Add `clean` when switching lines.

The tests start a local Spark session and run:

- every case of the shared engine suite in [`conformance/v1/engine/`](../conformance/v1/engine) through Spark SQL, each aggregate in one partition, across a shuffle and in reverse row order, and each scalar function on table columns and on literals;
- the plugin's own tests: registration, grouping and merging 20,000 rows across partitions against the Java library byte for byte, windows, a Parquet round trip, the DataFrame API, the one-call percentiles, the struct results and the errors Spark reports before a query runs.

The tests are Java on JUnit. The only build tool beyond Maven's own plugins is `scala-maven-plugin`.
