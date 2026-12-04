# EulerSketch v1 conformance suite format

2026-12-04 · Johnny

## Summary

The proposal is a directory of small JSON files, one per operation, where every case is a black-box call (build, decode, query, merge, choose m) with its expected result. Sketch bytes are lowercase hex, every double is a hex float compared by its 64 bits, and every count is a decimal string.

Status: accepted by Johnny on 2026-12-03 as the working format ("good for now"), with every guess below taken as proposed; items may still be revisited. Every example below was generated with a throwaway Java program that follows the spec's normative steps with `StrictMath.log` and `StrictMath.exp`, and the worked example reproduces the spec's 14 bytes. That program is not the reference library, so the real suite must be regenerated from the reference once it exists.

The spec fixes what the suite must prove (identical bytes, bit-identical quantiles, the reject list, lenient reading) but says nothing about the file format, so the format itself is my proposal. Items marked **(guess)** are choices the spec does not settle; they are collected under Guesses and open questions with a recommendation each.

Planned home in the new repo: `conformance/v1/` for the case files and `docs/CONFORMANCE.md` for this document, next to `docs/SPEC.md`.

## Goals and non-goals

The suite has to let a port prove compliance "in both directions" as the spec defines it: decode the reference bytes, and write the same bytes back.

**Goals**

- Cover every normative rule: the index mapping (including bucket-boundary and zero-threshold values), canonical encoding, the reader reject list, lenient reading, merging and folding, and the quantile walk.
- Bit-exact comparison with no tolerance anywhere. Bytes compare as bytes, doubles compare as 64-bit patterns.
- Readable by all four implementations with almost no code: Java, Rust, pure Python (standard library only) and JavaScript around WebAssembly.
- Each case is small enough to read and check by hand, with a `note` saying which rule it exercises.
- Stable case ids, so "add a conformance case for every bug fixed" (CLAUDE.md) means appending one entry.

**Non-goals**

- Engine behaviour such as SQL NULL handling, type coercion to double, or `euler_sketch_agg` returning NULL over no rows. Those belong in each plugin's own tests. **(guess)**
- Performance or size benchmarks.
- Inspecting a decoder's internal state. Cases only use operations every port must expose anyway.
- Randomized or generated inputs that would need a shared random number generator. **(guess)**

## File layout and container

The suite is a flat directory of UTF-8 JSON files, one per operation, and a runner simply loads every `*.json` in it. **(guess: JSON over a custom line format or TOML)**

| File | Operation | What it proves |
| --- | --- | --- |
| `build.json` | `build` | Index mapping and canonical encoding: values in, exact bytes out |
| `accept.json` | `decode` | Lenient reading: non-canonical bytes decode and re-encode to the canonical bytes |
| `reject.json` | `decode` | Every rule in the reader reject list |
| `query.json` | `query` | Quantile walk, count and accuracy, bit for bit |
| `merge.json` | `merge` | Equal-factor merges, folding across factors, merge errors |
| `accuracy.json` | `choose_m` | m = ceil(0.32 / ln((1 + α) / (1 − α))) with fdlibm's log |

Every file has the same envelope:

```json
{
  "suite": "eulersketch-conformance",
  "format": 1,
  "sketch_version": 1,
  "cases": [ ]
}
```

- `format` is the version of this file format and `sketch_version` is the sketch's version byte. A runner refuses a `format` it does not know rather than skipping silently.
- Every case has a unique `id` (`<file>/<short-name>`, never reused or renamed), an `op`, a free-text `note`, the operation's inputs, and an `expect` object.
- An unknown `op` or an unknown key is a runner failure, so a port cannot pass by ignoring cases it does not understand.
- JSON has no comments, so explanation goes in `note`. JSON numbers are used only for `format` and `sketch_version`; everything else is a string, because JavaScript and many JSON parsers cannot hold a 64-bit count or guarantee a double's last bit.

JSON is in Python's and JavaScript's standard libraries and one test-scope dependency away in Java and Rust. The alternative is a hand-rolled line format with no dependencies at all, at the cost of four hand-written parsers.

## Value encodings

There are four value kinds, each a JSON string with exactly one meaning.

| Kind | Written as | Example | Compared by |
| --- | --- | --- | --- |
| Sketch bytes | Lowercase hex pairs separated by single spaces, as in the spec's tables | `"01 2a 10 01"` | Byte equality |
| Double | Hex float in the spelling of Java's `Double.toHexString` | `"0x1.028f5c28f5c29p0"` (1.01) | The 64-bit pattern, so `0x0.0p0` and `-0x0.0p0` differ |
| Non-finite double (inputs only) | `"NaN"`, `"Infinity"`, `"-Infinity"` | `"NaN"` | Never appears in an expectation |
| Integer (m, counts, repeat counts) | Decimal string, no sign, no leading zeros | `"72057594037927936"` | Integer equality |

**Hex float grammar.** `[-]0x1.<hex>p<exp>` for normal doubles, `[-]0x0.<hex>p-1022` for subnormals and `[-]0x0.0p0` for zero. The fraction is lowercase with trailing zeros removed (at least one digit), and the exponent is decimal with no plus sign. Runners parse the string to a double and compare bits; they never compare strings, so a port may print its own spelling in failure messages.

Parsing support: Java reads this with `Double.parseDouble` and Python with `float.fromhex`. Rust and JavaScript have no built-in hex float parser and need about 25 lines each. The alternative that needs no parser anywhere is the raw bit pattern as 16 hex digits (`"3ff028f5c28f5c29"`), which is less readable. **(guess: hex floats, as the brief asked)**

**Decimal doubles are not allowed**, even for inputs. `1.01` is not exactly representable, and a suite that depends on every language's decimal parser rounding the same way is testing the wrong thing. The human-readable value goes in `note`.

**Hex bytes.** An empty string is not a valid sketch; the shortest sketch is the 3-byte header `"01 00 10"`.

## Case types

Five operations cover the spec. Each `expect` holds either a result or an `error`, never both.

| `op` | Inputs | `expect` |
| --- | --- | --- |
| `build` | `m`, `values` | `sketch` |
| `decode` | `sketch` | `canonical` (accepted) or `error` (rejected) |
| `query` | `sketch`, `quantiles` | `count`, `accuracy`, `values`; or `error` |
| `merge` | `a`, `b` | `sketch` or `error` |
| `choose_m` | `accuracy` | `m` |

### build

Add the values in order to an empty sketch with factor `m`, encode, and compare bytes. This is the spec's worked example: ten values, 14 bytes.

```json
{
  "id": "build/spec-worked-example",
  "op": "build",
  "note": "SPEC worked example: 1.0 x3, 1.01, 1.03 x2, 1.05, 2.0, 0, -1.5 at m=16",
  "m": "16",
  "values": [
    "0x1.0p0", "0x1.0p0", "0x1.0p0", "0x1.028f5c28f5c29p0",
    "0x1.07ae147ae147bp0", "0x1.07ae147ae147bp0", "0x1.0cccccccccccdp0",
    "0x1.0p1", "0x0.0p0", "-0x1.8p0"
  ],
  "expect": { "sketch": "01 2a 10 01 04 00 05 00 7c 02 07 01 28 00" }
}
```

Boundary values are ordinary `build` cases with one value each. γ at m = 16 is `0x1.052bea3ec0132p0`; with fdlibm's log it and its lower neighbour land in bucket 0, and its upper neighbour lands in bucket 1:

```json
{ "id": "build/boundary-m16-gamma", "op": "build", "m": "16",
  "note": "gamma itself: log(v) * 50 floors to 0, not 1",
  "values": ["0x1.052bea3ec0132p0"],
  "expect": { "sketch": "01 02 10 01 00 00" } },
{ "id": "build/boundary-m16-gamma-next-up", "op": "build", "m": "16",
  "note": "one ulp above gamma: bucket 1",
  "values": ["0x1.052bea3ec0133p0"],
  "expect": { "sketch": "01 02 10 01 02 00" } },
{ "id": "build/zero-threshold-m16", "op": "build", "m": "16",
  "note": "t = gamma * 2.2250738585072014e-308 counts as zero; NaN and infinities are skipped",
  "values": ["0x1.052bea3ec0132p-1022", "NaN", "Infinity", "-Infinity"],
  "expect": { "sketch": "01 20 10 01" } },
{ "id": "build/zero-threshold-m16-next-up", "op": "build", "m": "16",
  "note": "one ulp above t: positive bucket -35419",
  "values": ["0x1.052bea3ec0133p-1022"],
  "expect": { "sketch": "01 02 10 01 b5 a9 04 00" } }
```

An element of `values` may also be an object that repeats one value, so large counts do not need large files. **(guess)** This case puts 1,000,000 values in bucket 0 and 3 in bucket 1, forcing a 20-bit block width:

```json
{ "id": "build/repeat-wide-count", "op": "build", "m": "16",
  "note": "dense store, width 20",
  "values": [ { "value": "0x1.0p0", "times": "1000000" },
              { "value": "0x1.07ae147ae147bp0", "times": "3" } ],
  "expect": { "sketch": "01 04 10 02 00 14 40 42 3f 00 00" } }
```

A `build` with no countable values expects the bare header, `"01 00 10"`. **(guess: the library returns an empty sketch and only the SQL aggregate turns it into NULL)**

### decode: non-canonical inputs readers must accept

Decode `sketch`, then encode the result; the output must equal `canonical`. That one check proves the reader accepted the input and understood it the same way as every other reader, without exposing its internals. These five all describe a single value in bucket 0, whose canonical form is `01 02 10 01 00 00`:

```json
{ "id": "accept/dense-when-sparse-is-smaller", "op": "decode",
  "note": "layout choice is not the smaller one",
  "sketch": "01 04 10 01 00 01 01",
  "expect": { "canonical": "01 02 10 01 00 00" } },
{ "id": "accept/wide-block", "op": "decode",
  "note": "width 3 for a largest value of 1",
  "sketch": "01 04 10 01 00 03 01",
  "expect": { "canonical": "01 02 10 01 00 00" } },
{ "id": "accept/padding-bits-set", "op": "decode",
  "note": "width 1, one value, the 7 unused bits are set and ignored",
  "sketch": "01 04 10 01 00 01 ff",
  "expect": { "canonical": "01 02 10 01 00 00" } },
{ "id": "accept/dense-empty-end-buckets", "op": "decode",
  "note": "dense n=3 from index -1 with counts 0, 1, 0",
  "sketch": "01 04 10 03 01 01 02",
  "expect": { "canonical": "01 02 10 01 00 00" } },
{ "id": "accept/long-varint-m", "op": "decode",
  "note": "m = 16 written in two bytes",
  "sketch": "01 02 90 00 01 00 00",
  "expect": { "canonical": "01 02 10 01 00 00" } }
```

Canonical sketches need no separate file. Every canonical sketch anywhere in the suite is an implicit round-trip case (see Runner contract).

### decode: reject cases

Decoding must fail. `error` names the rule from the spec's reject list.

```json
{ "id": "reject/version-2", "op": "decode", "note": "version byte is not 1",
  "sketch": "02 00 10", "expect": { "error": "version" } },
{ "id": "reject/flag-bit-0", "op": "decode", "note": "double counts are reserved",
  "sketch": "01 01 10", "expect": { "error": "reserved_flag" } },
{ "id": "reject/store-code-3", "op": "decode", "note": "positive store code 3",
  "sketch": "01 06 10 01 00 00", "expect": { "error": "store_code" } },
{ "id": "reject/m-zero", "op": "decode", "note": "scaling factor 0",
  "sketch": "01 00 00", "expect": { "error": "factor_range" } },
{ "id": "reject/m-32769", "op": "decode", "note": "scaling factor above the cap",
  "sketch": "01 00 81 80 02", "expect": { "error": "factor_range" } },
{ "id": "reject/varint-11-bytes", "op": "decode", "note": "zero count varint runs past 10 bytes",
  "sketch": "01 20 10 80 80 80 80 80 80 80 80 80 80 01", "expect": { "error": "varint" } },
{ "id": "reject/width-57", "op": "decode", "note": "block width above 56",
  "sketch": "01 04 10 01 00 39 01 00 00 00 00 00 00 00", "expect": { "error": "width" } },
{ "id": "reject/truncated-store", "op": "decode", "note": "sparse store ends after k",
  "sketch": "01 02 10 01", "expect": { "error": "truncated" } },
{ "id": "reject/trailing-byte", "op": "decode", "note": "one byte after an empty sketch",
  "sketch": "01 00 10 00", "expect": { "error": "trailing_bytes" } },
{ "id": "reject/zero-count-0", "op": "decode", "note": "zero count present but 0",
  "sketch": "01 20 10 00", "expect": { "error": "empty_part" } },
{ "id": "reject/dense-all-zero", "op": "decode", "note": "dense n=1 at width 0",
  "sketch": "01 04 10 01 00 00", "expect": { "error": "dense_all_zero" } },
{ "id": "reject/zero-count-2-pow-56", "op": "decode", "note": "zero count of exactly 2^56",
  "sketch": "01 20 10 80 80 80 80 80 80 80 80 01", "expect": { "error": "count_limit" } },
{ "id": "reject/index-2-pow-31", "op": "decode", "note": "sparse first index 2^31",
  "sketch": "01 02 10 01 80 80 80 80 10 00", "expect": { "error": "index_range" } }
```

The full set of decode error codes, one per bullet of the spec's reject list: `version`, `reserved_flag`, `store_code`, `factor_range`, `varint`, `width`, `truncated`, `trailing_bytes`, `empty_part`, `dense_all_zero`, `count_limit`, `index_range`, `total_overflow`.

### query

Decode `sketch`, then check the total count, the reported accuracy and each quantile. `quantiles` and `values` are parallel arrays. These are the worked example's results:

```json
{
  "id": "query/spec-worked-example",
  "op": "query",
  "note": "q = 0, 0.25, 0.5, 0.9, 1 -> -1.5067, 1.0100, 1.0100, 1.0512, 1.9936",
  "sketch": "01 2a 10 01 04 00 05 00 7c 02 07 01 28 00",
  "quantiles": ["0x0.0p0", "0x1.0p-2", "0x1.0p-1", "0x1.ccccccccccccdp-1", "0x1.0p0"],
  "expect": {
    "count": "10",
    "accuracy": "0x1.47ab48ae45954p-7",
    "values": ["-0x1.81b9df7eeaed8p0", "0x1.028f56915c8b3p0", "0x1.028f56915c8b3p0",
               "0x1.0d1ca86cd2899p0", "0x1.fe5d9bc37e8dp0"]
  }
}
```

An empty sketch returns NULL for every quantile, written as JSON `null`. An invalid q is an error for the whole case, so such cases carry a single quantile:

```json
{ "id": "query/empty", "op": "query", "note": "no values: every quantile is NULL",
  "sketch": "01 00 10", "quantiles": ["0x1.0p-1"],
  "expect": { "count": "0", "accuracy": "0x1.47ab48ae45954p-7", "values": [null] } },
{ "id": "query/q-above-1", "op": "query", "note": "q = 1 + one ulp",
  "sketch": "01 02 10 01 00 00", "quantiles": ["0x1.0000000000001p0"],
  "expect": { "error": "invalid_quantile" } }
```

### merge

Decode `a` and `b`, merge, encode. The runner also merges `b` into `a`'s place (swapped) and expects the same bytes, since merging is commutative. Here the worked example at m = 16 merges with the same ten values built at m = 32, which folds to the coarser factor:

```json
{ "id": "merge/fold-32-into-16", "op": "merge",
  "note": "m=32 buckets 0, 2, 4, 69 fold to 0, 1, 2, 34; every count doubles",
  "a": "01 2a 10 01 04 00 05 00 7c 02 07 01 28 00",
  "b": "01 2a 20 01 04 00 07 81 00 10 02 07 01 50 00",
  "expect": { "sketch": "01 32 10 02 04 00 05 00 7c 03 5f 02 01 28 02 02" } },
{ "id": "merge/factors-16-and-24", "op": "merge",
  "note": "neither factor divides the other",
  "a": "01 02 10 01 00 00",
  "b": "01 02 18 02 00 06 32 00",
  "expect": { "error": "incompatible_factors" } }
```

Merge error codes: `incompatible_factors`, `count_limit` (a bucket or the zero count would reach 2⁵⁶) and `total_overflow` (the total would exceed 2⁶³ − 1). Those two limits can only be reached by merging hand-built sketches, never by `build`.

### choose_m

Check the accuracy-to-factor formula. 0.01 gives 16 and 0.001 gives 160:

```json
{ "id": "accuracy/one-percent", "op": "choose_m", "note": "alpha = 0.01",
  "accuracy": "0x1.47ae147ae147bp-7", "expect": { "m": "16" } },
{ "id": "accuracy/tenth-percent", "op": "choose_m", "note": "alpha = 0.001",
  "accuracy": "0x1.0624dd2f1a9fcp-10", "expect": { "m": "160" } }
```

## Runner contract

A port is compliant when its runner loads every file in `conformance/v1/` and every case passes; there is no partial compliance and no skip list.

1. **Exact comparison.** Bytes must be equal byte for byte. Doubles must have equal bit patterns. Counts and m must be equal integers. No tolerance, anywhere.
2. **Implicit round trip.** For every sketch string that is canonical (every `expect.sketch`, every `expect.canonical`, and every input `sketch`, `a` and `b` outside `accept.json` and `reject.json`), the runner decodes it and re-encodes it and expects identical bytes. This is the spec's "both directions" rule applied to the whole suite.
3. **Rejects.** A case expecting `error` passes only if the operation fails with an error. Returning a sketch, a NULL or a partial result is a failure, and so is a crash, panic or out-of-memory. **(guess)** The error code is advisory in format 1: a port that reports categories should match it, but a mismatch is a warning, because a malformed sketch can break two rules and decoders check them in different orders.
4. **Commutative merge.** Each `merge` case runs as (a, b) and as (b, a) with the same expectation.
5. **No silent passes.** Unknown `op`, unknown key, unknown `format` or a file that fails to parse fails the run. The runner prints the number of cases run, so two ports can confirm they ran the same suite.
6. **Failure output.** A failing case reports its `id`, then expected and actual in the suite's own encodings (hex bytes, hex floats).

**How the files are produced.** The Java reference generates `build.json`, `query.json`, `merge.json` and `accuracy.json` from a checked-in list of inputs, so expectations are never typed by hand. `accept.json` and `reject.json` are written by hand, since no conforming writer can produce their inputs; the generator fills in `canonical` for accepted cases. The files are committed, and CI regenerates them and fails on any diff. **(guess)**

**Changing the suite.** Cases are only added. A case is changed or removed only when the spec itself changes, in the same commit. New operations or keys bump `format`.

## Guesses and open questions

Each row is a choice the spec does not settle. The draft assumes my recommendation; tell me which ones to change.

| # | Question | Draft assumes | Alternative |
| --- | --- | --- | --- |
| 1 | Container syntax | JSON, one file per operation | A custom line-based text format with no parser dependency in Java or Rust |
| 2 | Spelling of doubles | Hex floats (`0x1.028f5c28f5c29p0`) | Raw bits as 16 hex digits (`3ff028f5c28f5c29`): no parser needed in Rust or JavaScript, harder to read |
| 3 | Are reject error codes binding? | Advisory: a port must reject, the code is a hint | Binding: every port must report the same category, which fixes the order decoders check rules in |
| 4 | Repeated inputs | `{"value", "times"}` objects inside `values` | Plain arrays only; large counts reached only through hand-built sketches and merges |
| 5 | `build` over no countable values | Library returns the 3-byte empty sketch; NULL is an engine concern | Library returns no sketch, and the case expects `null` |
| 6 | Engine behaviour (NULLs, numeric coercion) | Out of the suite, tested per plugin | A SQL-level section of the suite shared by Spark and Trino |
| 7 | Generated or random inputs | None; every input is listed | A specified generator for large smooth-distribution cases |
| 8 | Who writes the expectations | Java reference generates them; CI fails on a diff | Hand-maintained files |

Three spec readings also need a yes or no, because the cases depend on them:

- [ ] **Layout choice is leniently accepted.** The spec's list of accepted non-canonical inputs says "such as" and does not name a store written in the larger layout (dense when sparse is strictly smaller, or sparse on a tie). I assumed readers accept it.
- [ ] **Long varints apply to every varint**, including m (`90 00` for 16), k, n and the zero count, up to 10 bytes. I assumed yes, which means a non-canonical header can exceed 5 bytes.
- [ ] **Accuracy of an empty sketch.** I assumed `euler_sketch_accuracy` works on an empty sketch and returns α from the stored m, and that count returns 0.

Still to do after confirmation: write the generator against the Java reference, and fill out coverage (every power-of-two m, negative-index folding, the N above 2⁵³ walk, the 2⁵⁶ and 2⁶³ limits, multi-block stores, sparse and dense ties).
