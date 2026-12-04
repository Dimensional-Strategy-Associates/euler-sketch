# EulerSketch core (Java reference)

The reference implementation of the EulerSketch v1 format in `docs/SPEC.md`.

```
cd java
mvn test
```

| Class | Role |
| --- | --- |
| `EulerSketch` | General sketch: any whole scaling factor m from 1 to 32,768. Add, merge, quantile, encode, decode. |
| `LadderEulerSketch` | Subclass that accepts only powers of two, so any two of its sketches merge. |
| `Codec` | The byte format: one-pass dense/sparse sizing, canonical encode, lenient decode with every reject rule. |
| `Store` | In-memory bucket counts for one sign (a hash map from index to count). |
| `MalformedSketchException` | Thrown by `decode` for bytes a reader must reject. |

## Conformance suite

`mvn test` also runs every case in `../conformance/v1/` and checks that those files are exactly
what this library generates. The cases are defined in
`src/test/java/com/dimensionalstrategy/eulersketch/conformance/ConformanceCases.java`. After
adding one, regenerate the files with:

```
mvn test -Dconformance.regenerate=true
```

See `docs/CONFORMANCE.md` for the file format and the runner contract.

## Conventions

- Package `com.dimensionalstrategy.eulersketch`, Maven coordinates `com.dimensionalstrategy:eulersketch-core`.
- Built with Maven, targeting Java 17 bytecode.
- Licensed under Apache 2.0 (see `LICENSE` at the repository root).
