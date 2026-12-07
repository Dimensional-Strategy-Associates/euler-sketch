# EulerSketch Spark plugin

The Apache Spark plugin adds the ten `euler_sketch_` SQL functions to Spark. Sketches are stored in ordinary `BINARY` columns, in the one byte format that every EulerSketch implementation reads and writes, so a sketch built by a Spark job is readable byte for byte by the Java, Rust and Python libraries and by the other engine plugins.

The plugin is in development and has not been released. The behaviour it implements is in [`docs/SPEC.md`](../docs/SPEC.md) under "Engine integration".

```sql
-- Build one sketch per day, at the default accuracy level 5 (about 1%).
CREATE TABLE daily AS
SELECT day, euler_sketch_agg(latency_ms) AS sketch
FROM requests
GROUP BY day;

-- Merge the days into months and read quantiles from the merged sketches.
SELECT month,
       euler_sketch_quantile(sketch, 0.5)                AS median,
       euler_sketch_quantiles(sketch, array(0.9, 0.99))  AS tail,
       euler_sketch_count(sketch)                        AS requests
FROM (
  SELECT date_trunc('month', day) AS month, euler_sketch_merge_agg(sketch) AS sketch
  FROM daily
  GROUP BY 1
);
```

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

Add the two jars to the cluster, then name the extension in the Spark configuration. Every session then has the functions, in SQL and in every language.

```
spark.sql.extensions=com.dimensionalstrategy.eulersketch.spark.EulerSketchExtensions
```

With `spark-submit` or `spark-sql` that is `--conf spark.sql.extensions=...`. If the setting already names another extension, list both, separated by a comma.

Where the configuration cannot be changed, such as a notebook attached to a running cluster, add the functions to the session instead. They are then temporary functions that last as long as the session.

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

A function that fails at run time raises `EulerSketchFunctionException`, which Spark reports as the cause of the failed query. Its message names the function and ends with a short code: `malformed_sketch`, `invalid_quantile`, `incompatible_factors`, `count_limit` or `total_overflow`.

## DataFrame API

The same ten functions exist for the Scala and Java DataFrame API, with the same names and arguments. They call the SQL functions by name, so the session must have them.

```scala
import com.dimensionalstrategy.eulersketch.spark.functions._
import org.apache.spark.sql.functions.col

val daily = requests.groupBy("day").agg(euler_sketch_agg(col("latency_ms")).as("sketch"))
val fine  = requests.agg(euler_sketch_agg(col("latency_ms"), 8).as("sketch"))  // accuracy level 8
daily.select(euler_sketch_quantile(col("sketch"), 0.99))
```

In PySpark, call the SQL functions through `expr` or `call_function`. There is no Python package to install.

```python
from pyspark.sql import functions as F

daily = requests.groupBy("day").agg(F.call_function("euler_sketch_agg", F.col("latency_ms")).alias("sketch"))
daily.select(F.expr("euler_sketch_quantile(sketch, 0.99)"))
```

## Storing sketches

Write sketches to Parquet, Iceberg or Delta as an ordinary binary column. zstd at its default level is the recommended codec. A table property or a column comment is a good place to record the accuracy level the column was built at, since Spark has no parameterized type that could carry it.

## How it is built

- The two aggregates are native Catalyst aggregates in the style of `approx_percentile`: the sketch stays in memory as an object across the rows of a partition and becomes bytes only between stages.
- The plugin is written in Scala and holds no sketch arithmetic: encoding, decoding, merging, quantiles and number conversion are all calls into `eulersketch-core`.
- One source tree builds for every Spark line. It uses only Catalyst interfaces that are the same from Spark 3.5 to 4.3.

## Building and testing

From the repository root, pick a Spark line with a Maven profile. With no profile the build uses the newest line.

```
mvn verify -pl spark -am -Pspark-3.5                 # Spark 3.5, Scala 2.12
mvn verify -pl spark -am -Pspark-3.5,scala-2.13      # Spark 3.5, Scala 2.13
mvn verify -pl spark -am -Pspark-4.0                 # also spark-4.1, spark-4.2, spark-4.3
```

Run it on a Java version that Spark line supports. The Spark 3.5 build for Scala 2.13 also needs Java 17 or older to compile, because the Scala release that Spark 3.5 uses cannot read newer JDKs. Add `clean` when switching lines.

The tests start a local Spark session and run:

- every case of the shared engine suite in [`conformance/v1/engine/`](../conformance/v1/engine) through Spark SQL, each aggregate in one partition, across a shuffle and in reverse row order, and each scalar function on table columns and on literals;
- the plugin's own tests: registration, grouping and merging 20,000 rows across partitions against the Java library byte for byte, windows, a Parquet round trip, the DataFrame API and the errors Spark reports before a query runs.

The tests are Java on JUnit. The only build tool beyond Maven's own plugins is `scala-maven-plugin`.
