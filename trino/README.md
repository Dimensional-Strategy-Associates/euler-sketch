# EulerSketch Trino plugin

The Trino plugin adds twenty-two SQL functions to Trino. Sketches are stored in ordinary `VARBINARY` columns, in the one byte format that every EulerSketch implementation reads and writes, so a sketch built by a Trino query is readable byte for byte by the Java, Rust and Python libraries and by the other engine plugins.

New to EulerSketch? The [usage guide](../docs/USAGE.md) says when to use it and how, with [recipes for common cases](../docs/patterns/README.md). This README covers this implementation only.

The behaviour it implements is in [`docs/SPEC.md`](../docs/SPEC.md) under "Engine integration".

```sql trino
WITH requests AS (
  -- Example data: 9,000 requests over the first 90 days of 2026.
  SELECT date_add('day', n % 90, DATE '2026-01-01') AS day,
         20e0 + (n * 7919 % 1000) / 2e0 AS latency_ms
  FROM UNNEST(sequence(0, 8999)) AS t(n)
),
daily AS (
  -- One sketch per day, at the default accuracy level 5 (about 1%).
  SELECT day, euler_sketch_agg(latency_ms) AS sketch
  FROM requests
  GROUP BY day
)
-- Merge the days into months and read quantiles from the merged sketches.
SELECT month,
       euler_sketch_quantile(sketch, 0.5)                AS median,
       euler_sketch_quantiles(sketch, ARRAY[0.9, 0.99])  AS tail,
       euler_sketch_count(sketch)                        AS requests
FROM (
  SELECT date_trunc('month', day) AS month, euler_sketch_merge_agg(sketch) AS sketch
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

In practice `daily` is a table, created with `CREATE TABLE daily AS` over the same `SELECT`. Every example in this README runs in the plugin's tests, where there is no catalog to create tables in, so each one is a single query that carries its own rows. The block after an example is its result.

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

Download `eulersketch-trino-0.1.0-plugin.zip` from the [0.1.0 release](https://github.com/Dimensional-Strategy-Associates/euler-sketch/releases/tag/v0.1.0). It holds one folder, `eulersketch`, with two jars: the plugin and `eulersketch-core`, the Java library that owns the format. It has no other dependencies.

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

A function that fails at run time raises a Trino user error with the code `INVALID_FUNCTION_ARGUMENT`. Its message names the function and ends with a short reason in brackets: `malformed_sketch`, `invalid_quantile`, `invalid_accuracy_level`, `incompatible_factors`, `count_limit`, `total_overflow`, `invalid_value`, `invalid_range`, `sum_too_large` or `negative_count`.

## Percentiles, bounds, sums and tests

Twelve more functions read more from the same sketches. None of them changes what a sketch stores.

| Function | Returns | What it does |
| --- | --- | --- |
| `euler_approx_percentile(value, q [, accuracy_level])` | `DOUBLE` | Aggregate. The value at quantile q of a numeric column, in one call |
| `euler_approx_percentiles(value, array [, accuracy_level])` | `ARRAY(DOUBLE)` | Aggregate. Several quantiles of a column from one sketch |
| `euler_sketch_rank_bounds(sketch, value)` | `ROW(lower DOUBLE, upper DOUBLE)` | The certain range that holds the fraction of values at or below `value` |
| `euler_sketch_count_between_bounds(sketch, low, high)` | `ROW(lower BIGINT, upper BIGINT)` | The certain range that holds the number of values above `low` and at or below `high` |
| `euler_sketch_quantile_with_bounds(sketch, q)` | `ROW(value DOUBLE, value_lower DOUBLE, value_upper DOUBLE, rank_lower DOUBLE, rank_upper DOUBLE)` | The quantile with the bounds on its value and on its rank |
| `euler_sketch_sum(sketch)` | `DOUBLE` | The estimated sum of the values |
| `euler_sketch_mean(sketch)` | `DOUBLE` | The estimated mean of the values |
| `euler_sketch_sum_with_bounds(sketch)` | `ROW(value DOUBLE, lower DOUBLE, upper DOUBLE)` | The estimated sum with bounds that always contain the true sum |
| `euler_sketch_mean_with_bounds(sketch)` | `ROW(value DOUBLE, lower DOUBLE, upper DOUBLE)` | The estimated mean with bounds that always contain the true mean |
| `euler_sketch_subtract(a, b)` | `VARBINARY` | Removes sketch b's counts from sketch a, the inverse of `euler_sketch_merge` |
| `euler_sketch_ab_mann_whitney(a, b)` | `ROW(probability DOUBLE, probability_lower DOUBLE, probability_upper DOUBLE, p_value DOUBLE)` | Tests whether values of sketch a tend to be larger than values of sketch b |
| `euler_sketch_ab_threshold_test(a, b, threshold)` | `ROW(share_a DOUBLE, share_b DOUBLE, p_value DOUBLE)` | Tests whether the share of values above `threshold` differs between the two sketches |

A result with several fields is a row with the names above. Read one field as `euler_sketch_rank_bounds(sketch, 250).upper`, or all of them:

```sql trino
WITH requests AS (
  -- Example data: 9,000 requests over the first 90 days of 2026.
  SELECT date_add('day', n % 90, DATE '2026-01-01') AS day,
         20e0 + (n * 7919 % 1000) / 2e0 AS latency_ms
  FROM UNNEST(sequence(0, 8999)) AS t(n)
),
daily AS (
  -- One sketch per day, at the default accuracy level 5 (about 1%).
  SELECT day, euler_sketch_agg(latency_ms) AS sketch
  FROM requests
  GROUP BY day
)
SELECT day, t.value, t.lower, t.upper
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
- Write q and the array as constants, like the accuracy level. As with the level, Trino checks them as rows arrive: the query fails if a q is NaN or outside 0 to 1, or differs between two rows of the same group, and a q read from a column is accepted when every row of a group agrees. A NULL q, or a NULL array, gives NULL.
- **For several percentiles use the array form.** Two `euler_approx_percentile` calls in one query build two sketches; `euler_approx_percentiles(x, ARRAY[0.5, 0.9, 0.99])` builds one.
- **Store sketches, not percentiles.** A stored percentile cannot be merged, and a stored sketch can. For anything that will be kept and combined later, such as daily results rolled up into months, store `euler_sketch_agg(x)` and read the percentiles from the merged sketch.

**Bounds are certain.** Bucket counts are exact, so the bounds are not confidence intervals: the true answer for the values the sketch was built from is always inside them. A rank is the fraction of values at or below a value. In `euler_sketch_count_between_bounds` a NULL `low` or `high` means no limit on that side, which is the one place where a NULL argument does not give NULL. An empty sketch gives NULL from every one of these functions except that one, which gives 0 and 0.

**Sums and means are estimates, not exact.** `euler_sketch_sum` and `euler_sketch_mean` are within the sketch's accuracy of the truth when all values have the same sign, about 1% at level 5, and the error can reach that limit: a column of one million rows that all hold `1.0` sums to about 1,010,000, because 1.0 sits on the low edge of its bucket. With mixed signs the error is within the accuracy times the sum of the absolute values, so positives and negatives that cancel can leave a large relative error; the with-bounds forms show when that has happened. Where an exact total matters, keep an ordinary `SUM` column beside the sketch.

**Subtraction** undoes a merge, which is what a sliding window needs: a 30-day sketch becomes the next 30-day sketch by merging the new day and subtracting the oldest. A sketch holds counts, not values, so it can only refuse a subtraction that would take a count below zero. Subtract only what was merged in.

**Comparing two groups.** The two `ab` functions compare two sketches, such as the arms of an A/B experiment, and return a two-sided p-value. They take sketches of any size and answer in one pass over the buckets.

One value per event: do checkout latencies differ between the arms? The example data is 10,000 checkout events, half in either arm.

```sql trino
WITH checkout_events AS (
  SELECT IF(n % 2 = 0, 'control', 'treatment') AS arm,
         20e0 + (n * 7919 % 1000) / 2e0 + 5e0 * (n % 2) AS latency_ms
  FROM UNNEST(sequence(0, 9999)) AS t(n)
)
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

One value per user: does the share of users who spent more than 100 differ? The example data is 9,000 orders from 3,000 users, half in either arm.

```sql trino
WITH orders AS (
  SELECT n % 3000 AS user_id,
         IF(n % 2 = 0, 'control', 'treatment') AS arm,
         (16e0 + n * 7919 % 400) / 4e0 + 2e0 * (n % 2) AS amount
  FROM UNNEST(sequence(0, 8999)) AS t(n)
)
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

## Storing sketches

Write sketches to Iceberg, Hive or Delta tables as an ordinary `VARBINARY` column. zstd at its default level is the recommended codec. A table property or a column comment is a good place to record the accuracy level the column was built at, since Trino has no parameterized type that could carry it. A table written by the Spark plugin reads in Trino unchanged, and the other way round.

## How it is built

- The aggregates keep the sketch in memory as an object across the rows of a group and turn it into bytes only between stages, in the EulerSketch format itself. `euler_sketch_merge_agg` adds the list of scaling factors it has seen, so that its result never depends on the order of the rows.
- The plugin is written in Java and holds no sketch arithmetic: encoding, decoding, merging, quantiles and number conversion are all calls into `eulersketch-core`.
- It is Java 23 bytecode, the Java that Trino 467 runs on, and uses only plugin interfaces that are the same from Trino 467 to 484.
- The aggregates report their memory to Trino as an estimate that grows with each sketch's non-empty buckets.

## Building and testing

The plugin needs Java 23 or later to build. From the repository root:

```console
mvn verify -pl trino -am
```

That compiles against Trino 467, runs the tests inside Trino 467 and packs `trino/target/eulersketch-trino-<version>-plugin.zip`. To run the same compiled classes inside another Trino version, on the Java that version needs, follow it with:

```console
mvn verify -pl trino -am -Dtrino.version=484 -Dmaven.main.skip
```

The tests start a coordinator and two workers in one JVM from Trino's own test kit and run:

- every case of the shared engine suite in [`conformance/v1/engine/`](../conformance/v1/engine) through Trino SQL, each aggregate in row order, in reverse, spread across the workers and under a GROUP BY, and each scalar function on literals and on columns. Three cases are left out, a level column and two q columns whose rows agree, by the allowance described under Accuracy levels and under Percentiles in one call;
- the plugin's own tests: registration, what Trino's analyzer rejects, the level and q checks, the row results, and grouping and merging 15,000 rows read on every node against the Java library byte for byte.

A second check runs the engine suite against a real server with the zip installed, through Trino's HTTP interface. It needs only Python:

```console
python3 trino/check_server.py http://localhost:8080
```

Continuous integration runs the first set on every supported version and the second in the official `trinodb/trino` image of each. Trino 477 published no test kit, so 478 stands in for it in the first set, and 477 itself is covered by the second.

The tests are Java on JUnit. Beyond the Trino SPI, the only additions are Trino's test kit, for tests, and Maven's assembly plugin, which packs the zip.
