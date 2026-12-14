# EulerSketch PostgreSQL extension

The PostgreSQL extension adds an `eulersketch` column type and twenty-two SQL functions. A sketch is stored in the one byte format that every EulerSketch implementation reads and writes, so a sketch built by a PostgreSQL query is readable byte for byte by the Java, Rust and Python libraries and by the Spark and Trino plugins, and the other way round.

New to EulerSketch? The [usage guide](../docs/USAGE.md) says when to use it and how, with [recipes for common cases](../docs/patterns/README.md). This README covers this implementation only.

The behaviour it implements is in [`docs/SPEC.md`](../docs/SPEC.md) under "Engine integration".

```sql postgres
-- Example data: 9,000 requests over the first 90 days of 2026.
CREATE TABLE requests AS
SELECT DATE '2026-01-01' + (n % 90) AS day,
       20 + (n * 7919 % 1000) / 2.0::double precision AS latency_ms
FROM generate_series(0, 8999) AS n;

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
  SELECT date_trunc('month', day)::date AS month, euler_sketch_merge_agg(sketch) AS sketch
  FROM daily
  GROUP BY 1
) AS monthly
ORDER BY month;
```

```text
month | median | tail | requests
2026-01-01 | 267.722 | [468.694, 517.987] | 3100
2026-02-01 | 267.722 | [468.694, 517.987] | 2800
2026-03-01 | 267.722 | [468.694, 517.987] | 3100
```

Every example in this README runs in continuous integration against a real server, in the order shown, in a database that has the extension. The block after an example is its result.

## Supported versions

PostgreSQL 15, 16, 17, 18 and 19: every version the PostgreSQL project supports today. Each is built and tested in continuous integration. The extension is compiled separately for each major version, as every PostgreSQL extension written in a compiled language is.

It installs on a PostgreSQL server you run yourself. Managed services such as Amazon RDS and Google Cloud SQL allow only the extensions on their own lists.

## Installing it

**From the release's files.** The [0.1.0 release](https://github.com/Dimensional-Strategy-Associates/euler-sketch/releases/tag/v0.1.0) has one archive for each PostgreSQL version, for Linux on x86-64 and on ARM64: `eulersketch-postgres-0.1.0-pg<version>-linux-<x86_64 or aarch64>.tar.gz`. Each was built on Ubuntu 24.04 against the PostgreSQL project's packages, and holds the extension's three files under the paths those packages use, such as `/usr/lib/postgresql/17/lib/eulersketch.so`. On a Debian or Ubuntu server of that age or newer, unpack it at the root:

```console
sudo tar --extract --gzip --directory / --file eulersketch-postgres-0.1.0-pg17-linux-x86_64.tar.gz
```

On another system, copy the three files into the directories that `pg_config --pkglibdir` and `pg_config --sharedir` name, or build from source. Then run `CREATE EXTENSION eulersketch;` as below.

**From source.** The extension builds with Rust 1.99.1 or later and [`cargo-pgrx`](https://github.com/pgcentralfoundation/pgrx) 0.20.1, on a machine that has the server's development files (the `postgresql-server-dev-<version>` package on Debian and Ubuntu).

```console
cargo install cargo-pgrx --version 0.20.1 --locked
cargo pgrx init --pg17 "$(which pg_config)"
cd postgres
cargo pgrx install --release --no-default-features --features pg17 --pg-config "$(which pg_config)"
```

Put your server's major version in place of 17. The last command copies three files into the server's own directories, so it needs to be allowed to write there: `eulersketch.so` into its library directory, and `eulersketch.control` and `eulersketch--<version>.sql` into its extension directory. Then, in each database that should have it, run `CREATE EXTENSION eulersketch;` as a superuser.

## The eulersketch type

An `eulersketch` value is a sketch's bytes, stored the way a `bytea` is, and always a valid sketch in canonical form: every way in checks the bytes.

- **As text** it is the sketch's text form, standard Base64 on one line. That is what `SELECT` shows, what `pg_dump` writes and what a literal holds, so a sketch copied from a Spark job, a Python session or a log pastes straight into a query: `SELECT euler_sketch_quantile('ASoQAQQABQB8AgcBKAA=', 0.5)`. Spaces and line breaks in the text are ignored.
- **To and from `bytea`** there are casts, `sketch::bytea` and `bytes::eulersketch`. The cast from `bytea` checks the bytes and fails if they are not a well-formed sketch. Both casts also apply on assignment, so `INSERT` and `UPDATE` put a `bytea` into an `eulersketch` column without a cast written out. Inside an expression the cast must be written: `euler_sketch_count(some_bytea_column::eulersketch)`.
- **In binary** (`COPY ... WITH (FORMAT binary)` and binary-mode clients) it is the sketch's bytes.

Sketches written by another engine, for example into a `bytea` column loaded from Parquet, are read by casting that column to `eulersketch`.

The type has no comparison operators, so a sketch column cannot be used in `ORDER BY`, `GROUP BY`, `DISTINCT` or an index. Compare two sketches as `a::bytea = b::bytea`: equal sketches have equal bytes.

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

The level is an `integer` and must be a constant: a literal, an expression of constants such as `2 + 3`, or a query parameter such as `$1` in a prepared statement or a variable in PL/pgSQL. A level read from a column, an expression over one, or a subquery is an error, even when every row would give the same level. So is NULL or a number outside 1 to 16. A `bigint` or a decimal such as `5.0` is not a level, and PostgreSQL finds no function for it.

Two things are particular to PostgreSQL:

- The level is checked when the first row of a group arrives, not when the query is planned. A query over no rows therefore returns NULL without the level being looked at.
- When `euler_sketch_agg` is called as a window function, with `OVER`, PostgreSQL does not show a function how its arguments were written. There the level is checked row by row instead: it must not be NULL, must be from 1 to 16, and must be the same for every row.

Sketches built at any two levels merge, and the result has the coarser (lower) level.

## Functions

| Function | Returns | What it does |
| --- | --- | --- |
| `euler_sketch_agg(value [, accuracy_level])` | `eulersketch` | Aggregate. Builds a sketch from a numeric column |
| `euler_sketch_merge_agg(sketch)` | `eulersketch` | Aggregate. Merges stored sketches, for example daily into monthly |
| `euler_sketch_merge(a, b)` | `eulersketch` | Merges two sketches |
| `euler_sketch_quantile(sketch, q)` | `double precision` | The value at quantile q, such as 0.5 for the median |
| `euler_sketch_quantiles(sketch, array)` | `double precision[]` | Several quantiles in one decode |
| `euler_sketch_count(sketch)` | `bigint` | The total number of values counted |
| `euler_sketch_accuracy(sketch)` | `double precision` | The relative accuracy, such as 0.0099997 at level 5 |
| `euler_sketch_accuracy_level(sketch)` | `integer` | The sketch's accuracy level, 1 to 16 |
| `euler_sketch_to_text(sketch)` | `text` | The sketch as one line of Base64, for copying between systems |
| `euler_sketch_from_text(text)` | `eulersketch` | Reads a sketch back from that text |

The rules, which are the same in every engine:

- **Values.** `euler_sketch_agg` accepts `smallint`, `integer`, `bigint`, `real`, `double precision` and `numeric`. There is one aggregate for each type, so PostgreSQL never casts a value on its way in: whole numbers and `numeric` values are converted to doubles by the EulerSketch library itself, and the same number lands in the same bucket in every engine. A `numeric` of any length is accepted and rounded once to the nearest double. Text and other types are an error, not a cast.
- **Skipped values.** NULL, NaN and infinite values are skipped, and so is a `numeric` too large for a double.
- **Nothing to count.** `euler_sketch_agg` over no rows, or over only skipped values, returns NULL, not an empty sketch.
- **Merging.** `euler_sketch_merge_agg` skips NULL sketches and returns NULL over no sketches. If at least one sketch went in, even an empty one, the result is a sketch.
- **NULL arguments.** Every scalar function returns NULL when any argument is NULL.
- **Quantiles.** q must be from 0 to 1. Anything else, NaN included, is an error, even for an empty sketch. An empty sketch has no quantiles, so `euler_sketch_quantile` returns NULL for it. `euler_sketch_quantiles` returns an array with the input array's length and order, with NULL where the input has NULL. The array must have one dimension.
- **Malformed sketches.** Bytes or text that are not a well-formed sketch are an error. They are never treated as NULL or as an empty sketch. In PostgreSQL the `eulersketch` type makes that check, when the text is read or the `bytea` is cast, before any function sees the value. So `euler_sketch_quantile(bad_bytes::eulersketch, NULL)` is an error, where an engine that hands plain bytes to its functions returns NULL for the NULL q without reading the bytes.
- **No level.** A sketch written by a library with a scaling factor that is not a power of two has no accuracy level, and `euler_sketch_accuracy_level` returns NULL for it. Every other function reads it like any other sketch.
- **Factors that cannot merge.** Two such sketches merge only when one scaling factor divides the other. `euler_sketch_merge_agg` fails if any two of its inputs cannot merge, whatever order the rows arrive in. Sketches built by `euler_sketch_agg` always merge.

An error's message starts with `eulersketch:` and ends with a short reason in brackets: `malformed_sketch`, `invalid_quantile`, `invalid_accuracy_level`, `incompatible_factors`, `count_limit`, `total_overflow`, `invalid_value`, `invalid_range`, `sum_too_large` or `negative_count`. The SQLSTATE is `22P02` or `22P03` for a malformed sketch (text or bytes), `22023` for a quantile, a level, a NaN value or a low threshold above the high one, `22000` for factors that cannot merge and for a subtraction that would take a count below zero, and `22003` for the two count limits and a sum too large for a double.

## Percentiles, bounds, sums and tests

Twelve more functions read more from the same sketches. None of them changes what a sketch stores.

| Function | Returns | What it does |
| --- | --- | --- |
| `euler_approx_percentile(value, q [, accuracy_level])` | `double precision` | Aggregate. The value at quantile q of a numeric column, in one call |
| `euler_approx_percentiles(value, array [, accuracy_level])` | `double precision[]` | Aggregate. Several quantiles of a column from one sketch |
| `euler_sketch_rank_bounds(sketch, value)` | Row: `lower`, `upper` | The certain range that holds the fraction of values at or below `value` |
| `euler_sketch_count_between_bounds(sketch, low, high)` | Row: `lower`, `upper` (`bigint`) | The certain range that holds the number of values above `low` and at or below `high` |
| `euler_sketch_quantile_with_bounds(sketch, q)` | Row: `value`, `value_lower`, `value_upper`, `rank_lower`, `rank_upper` | The quantile with the bounds on its value and on its rank |
| `euler_sketch_sum(sketch)` | `double precision` | The estimated sum of the values |
| `euler_sketch_mean(sketch)` | `double precision` | The estimated mean of the values |
| `euler_sketch_sum_with_bounds(sketch)` | Row: `value`, `lower`, `upper` | The estimated sum with bounds that always contain the true sum |
| `euler_sketch_mean_with_bounds(sketch)` | Row: `value`, `lower`, `upper` | The estimated mean with bounds that always contain the true mean |
| `euler_sketch_subtract(a, b)` | `eulersketch` | Removes sketch b's counts from sketch a, the inverse of `euler_sketch_merge` |
| `euler_sketch_ab_mann_whitney(a, b)` | Row: `probability`, `probability_lower`, `probability_upper`, `p_value` | Tests whether values of sketch a tend to be larger than values of sketch b |
| `euler_sketch_ab_threshold_test(a, b, threshold)` | Row: `share_a`, `share_b`, `p_value` | Tests whether the share of values above `threshold` differs between the two sketches |

A result with several fields is a row with the names above. Read one field as `(euler_sketch_rank_bounds(sketch, 250)).upper`, or all of them:

```sql postgres
SELECT day, t.value, t.lower, t.upper
FROM daily, euler_sketch_sum_with_bounds(sketch) AS t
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
- q and the array must be constants, like the accuracy level: a literal, an expression of constants or a query parameter. A q read from a column, a NaN, or a number outside 0 to 1 is an error, checked when the first row of a group arrives. As a window function, with `OVER`, the rows must agree instead. A NULL q, or a NULL array, gives NULL, and an array must have one dimension.
- **For several percentiles use the array form.** Two `euler_approx_percentile` calls in one query build two sketches; `euler_approx_percentiles(x, ARRAY[0.5, 0.9, 0.99])` builds one.
- **Store sketches, not percentiles.** A stored percentile cannot be merged, and a stored sketch can. For anything that will be kept and combined later, such as daily results rolled up into months, store `euler_sketch_agg(x)` and read the percentiles from the merged sketch.

**Bounds are certain.** Bucket counts are exact, so the bounds are not confidence intervals: the true answer for the values the sketch was built from is always inside them. A rank is the fraction of values at or below a value. In `euler_sketch_count_between_bounds` a NULL `low` or `high` means no limit on that side, which is the one place where a NULL argument does not give NULL. An empty sketch gives NULL from every one of these functions except that one, which gives 0 and 0.

**Sums and means are estimates, not exact.** `euler_sketch_sum` and `euler_sketch_mean` are within the sketch's accuracy of the truth when all values have the same sign, about 1% at level 5, and the error can reach that limit: a column of one million rows that all hold `1.0` sums to about 1,010,000, because 1.0 sits on the low edge of its bucket. With mixed signs the error is within the accuracy times the sum of the absolute values, so positives and negatives that cancel can leave a large relative error; the with-bounds forms show when that has happened. Where an exact total matters, keep an ordinary `SUM` column beside the sketch.

**Subtraction** undoes a merge, which is what a sliding window needs: a 30-day sketch becomes the next 30-day sketch by merging the new day and subtracting the oldest. A sketch holds counts, not values, so it can only refuse a subtraction that would take a count below zero. Subtract only what was merged in.

**Comparing two groups.** The two `ab` functions compare two sketches, such as the arms of an A/B experiment, and return a two-sided p-value. They take sketches of any size and answer in one pass over the buckets.

The two examples below use these tables: 10,000 checkout events and 9,000 orders from 3,000 users, half of each in either arm.

```sql postgres
CREATE TABLE checkout_events AS
SELECT CASE WHEN n % 2 = 0 THEN 'control' ELSE 'treatment' END AS arm,
       20 + (n * 7919 % 1000) / 2.0::double precision + 5 * (n % 2) AS latency_ms
FROM generate_series(0, 9999) AS n;

CREATE TABLE orders AS
SELECT n % 3000 AS user_id,
       CASE WHEN n % 2 = 0 THEN 'control' ELSE 'treatment' END AS arm,
       (16 + n * 7919 % 400) / 4.0::double precision + 2 * (n % 2) AS amount
FROM generate_series(0, 8999) AS n;
```

One value per event: do checkout latencies differ between the arms?

```sql postgres
SELECT (t).probability, (t).p_value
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

```sql postgres
SELECT (t).share_a, (t).share_b, (t).p_value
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

## Parallel queries

Every aggregate, the one-call percentiles included, is marked parallel safe and has combine, serialize and deserialize functions, so PostgreSQL can build partial sketches in parallel workers, or one per partition, and merge them. Merges are exact, so the result has the same bytes however the rows were split. Every scalar function is immutable and parallel safe.

## How it is built

- The extension is written in Rust on [pgrx](https://github.com/pgcentralfoundation/pgrx), over the Rust port in [`rust/`](../rust). It holds no sketch arithmetic and no number conversion: encoding, decoding, merging, quantiles, the text form and the conversion of whole numbers and `numeric` values are all calls into that crate. pgrx is its only other dependency.
- The SQL is written by hand, in [`sql/eulersketch.sql`](sql/eulersketch.sql), so every signature and every property of a function or aggregate can be read in one place.
- An aggregate keeps its sketch in memory as a Rust value across the rows of a group and turns it into bytes only at the end, or between processes. The partial state of `euler_sketch_merge_agg` adds the list of scaling factors it has seen, so that its result never depends on the order of the rows. That memory is the server process's own and is released when the aggregate ends or fails; PostgreSQL does not count it against `work_mem`.

## Building and testing

With `cargo-pgrx` set up as under Installing it, `cargo pgrx install` builds and installs the extension, and one script checks a running server that has it. It needs only Python 3 and `psql`:

```console
python3 postgres/check_server.py "host=localhost user=postgres dbname=postgres"
```

The argument is any connection string `psql` accepts, for a user who may create the extension, a schema and tables. The script runs:

- every case of the shared engine suite in [`conformance/v1/engine/`](../conformance/v1/engine) through SQL. Each aggregate case runs five ways: as it stands, with its rows in order, in reverse, split across parallel workers, and split across the partitions of a table. Each scalar case runs on constants and on columns. The `tinyint` case is left out, since PostgreSQL has no such type, and so is the one case that hands a function a malformed sketch with a NULL q, by the allowance described under Functions;
- the library suite's decode and text cases through the `eulersketch` type: what it accepts and stores in canonical form, what it rejects, and what it prints;
- the extension's own tests: the type and its casts, binary `COPY`, the level and q rules, window functions, the row results, `numeric` values beyond any double, and 200,000 rows built and merged in one process, across parallel workers and across partitions, with the same bytes each time.
