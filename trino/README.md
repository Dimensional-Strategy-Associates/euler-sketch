# EulerSketch Trino plugin

The Trino plugin adds the ten `euler_sketch_` SQL functions to Trino. Sketches are stored in ordinary `VARBINARY` columns, in the one byte format that every EulerSketch implementation reads and writes, so a sketch built by a Trino query is readable byte for byte by the Java, Rust and Python libraries and by the other engine plugins.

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
       euler_sketch_quantiles(sketch, ARRAY[0.9, 0.99])  AS tail,
       euler_sketch_count(sketch)                        AS requests
FROM (
  SELECT date_trunc('month', day) AS month, euler_sketch_merge_agg(sketch) AS sketch
  FROM daily
  GROUP BY 1
);
```

## Supported versions

There is one build of the plugin, for Trino 467 and later. It is compiled against Trino 467 and tested in continuous integration on the current Trino release and on the versions that Starburst's long-term-support releases and Amazon EMR ship.

| Trino | Java | Also shipped as |
| --- | --- | --- |
| 467 | 23 | Amazon EMR 7.7 to 7.9 |
| 470 | 23 | Amazon EMR 7.10 |
| 475 | 23 | Amazon EMR 7.11 |
| 476 | 24 | Amazon EMR 7.12 |
| 477 | 24 | Starburst Enterprise 477-e LTS |
| 479 | 25 | Starburst Enterprise 479-e LTS, Amazon EMR 7.13 and 7.14 |
| 480 | 25 | Starburst Enterprise 480-e LTS |
| 482 | 25 | Starburst Enterprise 482-e LTS |
| 484 | 25 | |

The versions in between are expected to work, since the plugin uses only interfaces that are the same from 467 to 484, but they are not tested. Trino before 467 is not supported.

## Installing it

The build produces `eulersketch-trino-<version>-plugin.zip`, which holds one folder, `eulersketch`, with two jars: the plugin and `eulersketch-core`, the Java library that owns the format. It has no other dependencies.

1. Unzip it into the plugin directory of the coordinator and of every worker, so that each has `plugin/eulersketch/` beside Trino's own plugins.
2. Restart Trino.

There is nothing to configure and no catalog to add. The functions are global, like Trino's built-in ones, and `SHOW FUNCTIONS LIKE 'euler_sketch_%'` lists them.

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

The level must be a whole number: `TINYINT`, `SMALLINT` or `INTEGER`. A decimal such as `5.0`, a `BIGINT` or text fails the query when it is analysed. Write the level as a constant.

**How Trino differs from the other engines.** A Trino function sees the value of each row and cannot tell whether an argument was written as a constant. So the plugin checks the level as rows arrive, and the query fails if a level is NULL, is outside 1 to 16, or differs between two rows of the same group. A level read from a column is therefore accepted when every row of a group agrees, where Spark rejects any level that is not a constant. A row whose value is NULL is skipped before its level is looked at.

Sketches built at any two levels merge, and the result has the coarser (lower) level.

## Functions

| Function | Returns | What it does |
| --- | --- | --- |
| `euler_sketch_agg(value [, accuracy_level])` | `VARBINARY` | Aggregate. Builds a sketch from a numeric column |
| `euler_sketch_merge_agg(sketch)` | `VARBINARY` | Aggregate. Merges stored sketches, for example daily into monthly |
| `euler_sketch_merge(a, b)` | `VARBINARY` | Merges two sketches |
| `euler_sketch_quantile(sketch, q)` | `DOUBLE` | The value at quantile q, such as 0.5 for the median |
| `euler_sketch_quantiles(sketch, array)` | `ARRAY(DOUBLE)` | Several quantiles in one decode |
| `euler_sketch_count(sketch)` | `BIGINT` | The total number of values counted |
| `euler_sketch_accuracy(sketch)` | `DOUBLE` | The relative accuracy, such as 0.0099997 at level 5 |
| `euler_sketch_accuracy_level(sketch)` | `INTEGER` | The sketch's accuracy level, 1 to 16 |
| `euler_sketch_to_text(sketch)` | `VARCHAR` | The sketch as one line of Base64, for copying between systems |
| `euler_sketch_from_text(text)` | `VARBINARY` | Reads a sketch back from that text |

The rules, which are the same in every engine:

- **Values.** `euler_sketch_agg` accepts `TINYINT`, `SMALLINT`, `INTEGER`, `BIGINT`, `REAL`, `DOUBLE` and every `DECIMAL`. Whole numbers and decimals are converted to doubles by the EulerSketch library itself, never by a Trino cast, so the same number lands in the same bucket in every engine. Text and other types are an error, not a cast.
- **Skipped values.** NULL, NaN and infinite values are skipped, and so is a decimal too large for a double.
- **Nothing to count.** `euler_sketch_agg` over no rows, or over only skipped values, returns NULL, not an empty sketch.
- **Merging.** `euler_sketch_merge_agg` skips NULL sketches and returns NULL over no sketches. If at least one sketch went in, even an empty one, the result is a sketch.
- **NULL arguments.** Every scalar function returns NULL when any argument is NULL.
- **Quantiles.** q must be from 0 to 1. Anything else, NaN included, is an error, even for an empty sketch. An empty sketch has no quantiles, so `euler_sketch_quantile` returns NULL for it. `euler_sketch_quantiles` returns an array with the input array's length and order, with NULL where the input has NULL. A literal such as `0.5` is a decimal in Trino, and Trino turns it into a double.
- **Malformed sketches.** Bytes that are not a well-formed sketch are an error in every function. They are never treated as NULL or as an empty sketch.
- **No level.** A sketch written by a library with a scaling factor that is not a power of two has no accuracy level, and `euler_sketch_accuracy_level` returns NULL for it. Every other function reads it like any other sketch.
- **Factors that cannot merge.** Two such sketches merge only when one scaling factor divides the other. `euler_sketch_merge_agg` fails if any two of its inputs cannot merge, whatever order the rows arrive in. Sketches built by `euler_sketch_agg` always merge.

A function that fails at run time raises a Trino user error with the code `INVALID_FUNCTION_ARGUMENT`. Its message names the function and ends with a short reason in brackets: `malformed_sketch`, `invalid_quantile`, `invalid_accuracy_level`, `incompatible_factors`, `count_limit` or `total_overflow`.

## Storing sketches

Write sketches to Iceberg, Hive or Delta tables as an ordinary `VARBINARY` column. zstd at its default level is the recommended codec. A table property or a column comment is a good place to record the accuracy level the column was built at, since Trino has no parameterized type that could carry it. A table written by the Spark plugin reads in Trino unchanged, and the other way round.

## How it is built

- The two aggregates keep the sketch in memory as an object across the rows of a group and turn it into bytes only between stages, in the EulerSketch format itself. `euler_sketch_merge_agg` adds the list of scaling factors it has seen, so that its result never depends on the order of the rows.
- The plugin is written in Java and holds no sketch arithmetic: encoding, decoding, merging, quantiles and number conversion are all calls into `eulersketch-core`.
- It is Java 23 bytecode, the Java that Trino 467 runs on, and uses only plugin interfaces that are the same from Trino 467 to 484.
- The aggregates report their memory to Trino as an estimate that grows with each sketch's non-empty buckets.

## Building and testing

The plugin needs Java 23 or later to build. From the repository root:

```
mvn verify -pl trino -am
```

That compiles against Trino 467, runs the tests inside Trino 467 and packs `trino/target/eulersketch-trino-<version>-plugin.zip`. To run the same compiled classes inside another Trino version, on the Java that version needs, follow it with:

```
mvn verify -pl trino -am -Dtrino.version=484 -Dmaven.main.skip
```

The tests start a coordinator and two workers in one JVM from Trino's own test kit and run:

- every case of the shared engine suite in [`conformance/v1/engine/`](../conformance/v1/engine) through Trino SQL, each aggregate in row order, in reverse, spread across the workers and under a GROUP BY, and each scalar function on literals and on columns. One case is left out, by the allowance described under Accuracy levels;
- the plugin's own tests: registration, what Trino's analyzer rejects, the level checks, and grouping and merging 15,000 rows read on every node against the Java library byte for byte.

A second check runs the engine suite against a real server with the zip installed, through Trino's HTTP interface. It needs only Python:

```
python3 trino/check_server.py http://localhost:8080
```

Continuous integration runs the first set on every supported version and the second in the official `trinodb/trino` image of each. Trino 477 published no test kit, so 478 stands in for it in the first set, and 477 itself is covered by the second.

The tests are Java on JUnit. Beyond the Trino SPI, the only additions are Trino's test kit, for tests, and Maven's assembly plugin, which packs the zip.
