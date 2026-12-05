# EulerSketch core (Java reference)

The reference implementation of the EulerSketch v1 format in `docs/SPEC.md`.

```
mvn verify
```

Run it from the repository root, or from `java/`. It needs any JDK from 8 up and has no runtime dependencies.

```java
LadderEulerSketch sketch = LadderEulerSketch.ofAccuracyLevel(5); // about 1%
sketch.add(12.5);
sketch.addLong(42L);
sketch.addDecimal(new BigDecimal("19.99"));
double median = sketch.quantile(0.5).getAsDouble();
byte[] bytes = sketch.encode();
String text = sketch.toText();
```

| Class | Role |
| --- | --- |
| `EulerSketch` | General sketch: any whole scaling factor m from 1 to 32,768. Add, merge, quantile, encode, decode. |
| `LadderEulerSketch` | The class most users want. Created from an accuracy level, 1 to 16 (`ofAccuracyLevel(5)` is about 1%), so any two of its sketches merge. A level is not a scaling factor: level L means m = 2^(L − 1). |
| `DoubleConversion` | Whole numbers and decimals to the nearest double, ties to even, behind `addLong` and `addDecimal`. |
| `Codec` | The byte format: one-pass dense/sparse sizing, canonical encode, lenient decode with every reject rule. |
| `Store` | In-memory bucket counts for one sign (a hash map from index to count). |
| `MalformedSketchException` | Thrown by `decode` and `fromText` for bytes or text a reader must reject. |

## Conformance suite

`mvn verify` also runs every case in `../conformance/v1/` and checks that those files are exactly
what this library generates. The cases are defined in
`src/test/java/com/dimensionalstrategy/eulersketch/conformance/ConformanceCases.java`. After
adding one, regenerate the files with:

```
mvn test -Dconformance.regenerate=true
```

To run case files from one more directory, such as the random cases the Rust port writes
(see `../rust/README.md`), name it:

```
mvn test -Dtest=ConformanceTest -Dconformance.extraDir=/path/to/cases
```

See `docs/CONFORMANCE.md` for the file format and the runner contract.

## Conventions

- Package `com.dimensionalstrategy.eulersketch`, Maven coordinates `com.dimensionalstrategy:eulersketch-core`.
- Built with Maven under the parent POM at the repository root, as Java 8 bytecode. The tests also compile and run on Java 8.
- Licensed under Apache 2.0 (see `LICENSE` at the repository root).
