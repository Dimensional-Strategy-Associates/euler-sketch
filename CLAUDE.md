# EulerSketch

EulerSketch is a relative-error quantile sketch with one byte format shared by every implementation in this repository: the Java reference library, the Rust and Python ports, and the Spark, Trino, PostgreSQL and BigQuery integrations.

## Source of truth

- `docs/SPEC.md` is the product specification and the source of truth for the format, the math and engine behaviour. Read it before changing any encoder, decoder, merge or query code.
- Rules in the spec are requirements, not suggestions. The "Exact steps (normative)" bullet under Index mapping, the binary layout, the reader reject rules and the quantile query steps must be followed exactly. Every implementation must produce identical bytes and bit-identical quantile results.
- Benchmark figures and design rationale in the spec explain decisions; they are not targets to re-litigate. If code and spec disagree, the spec wins. If the spec looks wrong or ambiguous, stop and ask rather than guessing.

## Rules that are easy to get wrong

- Use fdlibm 5.3's `log` and `exp` everywhere: `StrictMath.log` and `StrictMath.exp` in Java, a line-for-line port in other languages. Never use the platform math library, fast-math or fused multiply-add.
- Compute v̂(i) as `exp(i / s) * c`, with `c = (2.0 * gamma) / (gamma + 1.0)` computed once per sketch. Do not use `pow` or bucket-edge comparisons.
- The scaling factor `m` is stored as a varint and must be 1 to 32,768; buckets use `s = m * 3.125`.
- Writers produce only canonical bytes: shortest varints, exact block widths, sparse only when strictly smaller than dense.

## Conformance

A port is compliant only when it passes the shared conformance suite in both directions: it decodes the reference bytes and re-encodes them identically. Add a conformance case for every bug fixed in format, merge or query code.
