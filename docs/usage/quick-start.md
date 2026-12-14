# Quick start in each engine and library

The shortest path to a first result in Spark, Trino, PostgreSQL, Java, Rust and Python. In every one of them: build a sketch from a numeric column or from values, read a quantile from it, and get the value within the sketch's accuracy, about 1% at the default accuracy level 5.

**Read this when** you want to see EulerSketch work once before reading anything else.

**Applies to:** EulerSketch 0.1.0. Its files are on the GitHub release page, and no package is on Maven Central, crates.io or PyPI yet: see [Getting the files](#getting-the-files). BigQuery is not supported.

- **Up:** [Usage guide](../USAGE.md)
- **Related:** [Patterns: recipes for common uses](../patterns/README.md) · [Function reference](functions.md) · [Limits and gotchas](limits.md)
- **Deeper:** [Spark plugin README](../../spark/README.md) · [Trino plugin README](../../trino/README.md) · [PostgreSQL extension README](../../postgres/README.md) · [Java README](../../java/README.md) · [Rust README](../../rust/README.md) · [Python README](../../python/README.md)

## Three rules to carry everywhere

- **An accuracy level is a whole number from 1 to 16.** Level 5, about 1%, is the default, and each level up halves the relative error. A level is not the scaling factor m that the byte format stores.
- **q is a fraction from 0 to 1.** The median is `0.5` and the 99th percentile is `0.99`.
- **A sketch is the same bytes everywhere.** Anything built in one section of this page can be read in any other.

## Getting the files

Every file of 0.1.0 is on its [GitHub release page](https://github.com/Dimensional-Strategy-Associates/euler-sketch/releases/tag/v0.1.0), with a `SHA256SUMS` file to check a download against. Nothing is on Maven Central, crates.io or PyPI yet.

| For | File on the release page |
| --- | --- |
| Spark | `eulersketch-spark-<Spark line>_<Scala version>-0.1.0.jar`, such as `eulersketch-spark-4.3_2.13-0.1.0.jar`, and `eulersketch-core-0.1.0.jar` |
| Trino | `eulersketch-trino-0.1.0-plugin.zip` |
| PostgreSQL | `eulersketch-postgres-0.1.0-pg<version>-linux-<x86_64 or aarch64>.tar.gz` |
| Java | `eulersketch-core-0.1.0.jar` |
| Python | `eulersketch-0.1.0-py3-none-any.whl`, and for the compiled package the `eulersketch_native-0.1.0-...whl` for your platform |
| Rust | No file: depend on the crate in this repository at the tag `v0.1.0` |

Each section below says what to do with its file. Every part can also be built from this repository at the tag `v0.1.0`, as the [README](../../README.md#building-and-testing) describes.

## Spark

Supported: Spark 3.5, 4.0, 4.1, 4.2 and 4.3. Add the plugin jar for your Spark line and the `eulersketch-core` jar to the cluster and name the extension in the Spark configuration:

```properties
spark.sql.extensions=com.dimensionalstrategy.eulersketch.spark.EulerSketchExtensions
```

Then, in Spark SQL:

```sql spark
CREATE TABLE requests USING parquet AS
SELECT CAST(id % 3 AS INT) AS day_number,
       20D + pmod(id * 7919, 1000) / 2D AS latency_ms
FROM range(0, 30000);

CREATE TABLE latency_daily USING parquet AS
SELECT day_number, euler_sketch_agg(latency_ms) AS latency_sketch
FROM requests
GROUP BY day_number;

SELECT euler_sketch_quantile(euler_sketch_merge_agg(latency_sketch), 0.5) AS median_ms,
       euler_sketch_quantile(euler_sketch_merge_agg(latency_sketch), 0.99) AS p99_ms,
       euler_sketch_count(euler_sketch_merge_agg(latency_sketch)) AS requests
FROM latency_daily;
```

```text
median_ms | p99_ms | requests
267.722 | 517.987 | 30000
```

Setup without changing the cluster configuration, the DataFrame API and PySpark are in the [Spark plugin README](../../spark/README.md).

## Trino

Supported: Trino 467 to 484, with one build of the plugin. Unzip the plugin into the `plugin/` directory of the coordinator and every worker and restart Trino. There is nothing to configure. Sketches are `VARBINARY` values.

```sql trino
WITH requests AS (
  SELECT n % 3 AS day_number, 20e0 + (n * 7919 % 1000) / 2e0 AS latency_ms
  FROM UNNEST(sequence(0, 9999)) AS t(n)
),
latency_daily AS (
  SELECT day_number, euler_sketch_agg(latency_ms) AS latency_sketch
  FROM requests
  GROUP BY day_number
)
SELECT euler_sketch_quantile(euler_sketch_merge_agg(latency_sketch), 0.5) AS median_ms,
       euler_sketch_quantile(euler_sketch_merge_agg(latency_sketch), 0.99) AS p99_ms,
       euler_sketch_count(euler_sketch_merge_agg(latency_sketch)) AS requests
FROM latency_daily;
```

```text
median_ms | p99_ms | requests
267.722 | 517.987 | 10000
```

In practice `latency_daily` is a table, created with `CREATE TABLE latency_daily AS` over the same `SELECT`. Installation details and the one way Trino differs from the other engines, checking the accuracy level row by row, are in the [Trino plugin README](../../trino/README.md).

## PostgreSQL

Supported: PostgreSQL 15 to 19, on a server you run yourself. Install the extension from the release's archive for your PostgreSQL version, or build it with `cargo pgrx`. The [PostgreSQL extension README](../../postgres/README.md#installing-it) describes both. Then:

```sql postgres
CREATE EXTENSION IF NOT EXISTS eulersketch WITH SCHEMA public;

CREATE TABLE requests AS
SELECT n % 3 AS day_number,
       20 + (n * 7919 % 1000) / 2.0::double precision AS latency_ms
FROM generate_series(0, 29999) AS n;

CREATE TABLE latency_daily AS
SELECT day_number, euler_sketch_agg(latency_ms) AS latency_sketch
FROM requests
GROUP BY day_number;

SELECT euler_sketch_quantile(euler_sketch_merge_agg(latency_sketch), 0.5) AS median_ms,
       euler_sketch_quantile(euler_sketch_merge_agg(latency_sketch), 0.99) AS p99_ms,
       euler_sketch_count(euler_sketch_merge_agg(latency_sketch)) AS requests
FROM latency_daily;
```

```text
median_ms | p99_ms | requests
267.722 | 517.987 | 30000
```

The column `latency_sketch` has the type `eulersketch`, which prints as the sketch's text form and casts to and from `bytea`.

## Java

Java 8 or later, no dependencies. Put `eulersketch-core-0.1.0.jar` on the classpath. For a Maven or Gradle build, `./mvnw install -pl java -am` at the tag `v0.1.0` puts `com.dimensionalstrategy:eulersketch-core:0.1.0` into your local Maven repository.

<!-- example: java/src/test/java/com/dimensionalstrategy/eulersketch/docs/QuickStart.java#quick-start -->
```java
import com.dimensionalstrategy.eulersketch.LadderEulerSketch;
import com.dimensionalstrategy.eulersketch.RankBounds;
import java.math.BigDecimal;

public class QuickStart {
  public static void main(String[] args) {
    LadderEulerSketch sketch = LadderEulerSketch.ofAccuracyLevel(5); // level 5 is about 1%
    for (int i = 1; i <= 1000; i++) {
      sketch.add(i * 0.5);                        // a double
    }
    sketch.addLong(42L);                          // a whole number, converted exactly
    sketch.addDecimal(new BigDecimal("19.99"));   // a decimal, converted exactly

    double median = sketch.quantile(0.5).getAsDouble();  // empty for an empty sketch
    RankBounds rank = sketch.rankBounds(100.0).get();    // certain bounds on the share at or below 100
    System.out.println(sketch.count() + " values, median " + median);
    System.out.println("share at or below 100: " + rank.lower() + " to " + rank.upper());

    byte[] bytes = sketch.encode();               // the shared byte format
    String text = sketch.toText();                // the same bytes as one line of Base64
    LadderEulerSketch other = LadderEulerSketch.decode(bytes);
    sketch.merge(other);                          // in place
    System.out.println(sketch.count() + " values after the merge, " + bytes.length + " bytes, "
        + text.length() + " characters of text");
  }
}
```

```text
1002 values, median 247.1387700261476
share at or below 100: 0.19960079840319359 to 0.2035928143712575
2004 values after the merge, 109 bytes, 148 characters of text
```

The true median of the 1,002 values is 247.5, so the result is 0.15% low, inside the 1% of level 5. `LadderEulerSketch` is the class most users want. Its methods are listed in the [Java README](../../java/README.md).

## Rust

Rust 1.85 or later, no dependencies. The crate is `eulersketch`, in [`rust/`](../../rust). Depend on it from this repository, in `Cargo.toml`:

```text
[dependencies]
eulersketch = { git = "https://github.com/Dimensional-Strategy-Associates/euler-sketch", tag = "v0.1.0" }
```

<!-- example: rust/examples/quick_start.rs#quick-start -->
```rust
use eulersketch::LadderEulerSketch;

fn main() -> Result<(), eulersketch::Error> {
    let mut sketch = LadderEulerSketch::of_accuracy_level(5)?; // level 5 is about 1%
    for i in 1..=1000 {
        sketch.add(f64::from(i) * 0.5)?; // a double
    }
    sketch.add_i64(42)?; // a whole number, converted exactly
    sketch.add_decimal(1999, 2)?; // 19.99 as an unscaled value and a scale, converted exactly

    let median = sketch.quantile(0.5)?.expect("the sketch is not empty");
    let rank = sketch.rank_bounds(100.0)?.expect("the sketch is not empty");
    println!("{} values, median {}", sketch.count(), median);
    println!("share at or below 100: {} to {}", rank.lower, rank.upper);

    let bytes = sketch.encode(); // the shared byte format
    let text = sketch.to_text(); // the same bytes as one line of Base64
    let other = LadderEulerSketch::decode(&bytes)?;
    sketch.merge(&other)?; // in place
    println!(
        "{} values after the merge, {} bytes, {} characters of text",
        sketch.count(),
        bytes.len(),
        text.len()
    );
    Ok(())
}
```

```text
1002 values, median 247.1387700261476
share at or below 100: 0.19960079840319359 to 0.2035928143712575
2004 values after the merge, 109 bytes, 148 characters of text
```

The output is the same as the Java example's, digit for digit: every implementation gives bit-identical results. Operations that can fail return `Result`, and `quantile` returns `None` inside it for an empty sketch. See the [Rust README](../../rust/README.md).

## Python

Python 3.9 or later. The package `eulersketch` in [`python/`](../../python) is pure Python with no dependencies. Download its wheel from the release page and install it with `pip install eulersketch-0.1.0-py3-none-any.whl`.

```python
from decimal import Decimal
from eulersketch import LadderEulerSketch

sketch = LadderEulerSketch(accuracy_level=5)   # level 5 is about 1%; the name is required
sketch.add_many(i * 0.5 for i in range(1, 1001))
sketch.add(42)                                 # a whole number, converted exactly
sketch.add(Decimal("19.99"))                   # a decimal, converted exactly

rank = sketch.rank_bounds(100.0)               # certain bounds on the share at or below 100
print(sketch.count, "values, median", sketch.quantile(0.5))
print("share at or below 100:", rank.lower, "to", rank.upper)

data = sketch.to_bytes()                       # the shared byte format
text = sketch.to_text()                        # the same bytes as one line of Base64
other = LadderEulerSketch.from_bytes(data)
sketch.merge(other)                            # in place
print(sketch.count, "values after the merge,", len(data), "bytes,", len(text), "characters of text")
```

```text
1002 values, median 247.1387700261476
share at or below 100: 0.19960079840319359 to 0.2035928143712575
2004 values after the merge, 109 bytes, 148 characters of text
```

**The compiled package.** `eulersketch-native`, in [`python-native/`](../../python-native), holds the same classes compiled from the Rust port. Download its wheel for your platform into the same folder as the pure wheel and install both with `pip install --no-index --find-links <that folder> "eulersketch[native]"`. There are wheels for Linux (x86-64 and ARM64), macOS (ARM64) and Windows (x86-64); elsewhere, `pip install ./python ./python-native` builds it from this repository with a Rust toolchain. Nothing changes in the code: `import eulersketch` then uses the compiled classes, with the same bytes and the same results. `eulersketch.IMPLEMENTATION` says which is in use, `"native"` or `"pure"`.

## Where to go next

- A recipe for your use case: [Patterns](../patterns/README.md).
- Every function with its arguments, results and errors: [Function reference](functions.md).
- What surprises people: [Limits and gotchas](limits.md).
