"""Writes randomly generated conformance cases, with the results this package computes for
them, so that the Java reference can check Python against itself on inputs nobody wrote by hand.

    python tests/random_cases.py <output directory> [seed] [rounds]
    mvn -pl java test -Dtest=ConformanceTest -Dconformance.extraDir=<output directory>

The second command runs from the repository root. The files use the format of
docs/CONFORMANCE.md, so the reference's own runner reads them. Each round adds one case of
every kind below; the default is 300 rounds.
"""

import json
import math
import os
import random
import sys

from support import evaluate, format_bytes, format_double, mutate

from eulersketch import EulerSketch
from eulersketch._fdlibm import exp, from_bits, log, to_bits

_INFINITY = float("inf")
_MIN_NORMAL = 2.2250738585072014e-308
_MAX_DOUBLE = 1.7976931348623157e308


def spell(d: float) -> str:
    """A double as the suite spells it, non-finite inputs included."""
    if d != d:
        return "NaN"
    if d in (_INFINITY, -_INFINITY):
        return "Infinity" if d > 0 else "-Infinity"
    return format_double(d)


def random_factor(rng) -> int:
    """A scaling factor: usually on the ladder, sometimes any other."""
    choice = rng.randrange(8)
    if choice == 0:
        return 1 + rng.randrange(32768)
    if choice == 1:
        return rng.choice([3, 5, 6, 10, 12, 24, 48, 100, 1000, 32767])
    return 1 << rng.randrange(16)


def random_value(rng, m: int) -> float:
    """A value to add: spread over every part of the double range that the mapping treats
    specially, with most of the weight on ordinary values."""
    s = m * 3.125
    unit = rng.random()
    sign = -1.0 if rng.randrange(4) == 0 else 1.0
    choice = rng.randrange(16)
    if choice == 0:
        return 0.0 * sign
    if choice == 1:
        return from_bits(rng.getrandbits(64))  # any double at all, NaN and infinities included
    if choice == 2:
        return sign * rng.randrange(1000)
    if choice == 3:
        return sign * rng.randrange(100000) / 100.0
    if choice in (4, 5):
        # Within a few steps of a bucket boundary, where a last-bit difference would show.
        lo = float(int(log(_MIN_NORMAL) * s) - 1)
        hi = float(int(log(_MAX_DOUBLE) * s))
        if rng.randrange(2) == 0:
            index = float(int(lo + unit * (hi - lo)))
        else:
            index = float(int(unit * 400.0) - 200)
        edge = exp(index / s)
        return sign * from_bits(max(0, to_bits(edge) + rng.randrange(7) - 3))
    if choice == 6:
        return sign * from_bits(rng.getrandbits(53))  # subnormals and the zero threshold
    if choice == 7:
        return sign * from_bits(0x0010000000000000 + rng.getrandbits(50))
    if choice == 8:
        return sign * from_bits(0x7FEFFFFFFFFFFFFF - rng.getrandbits(50))
    if choice == 9:
        return sign * exp(unit * 1400.0 - 700.0)  # the whole range, evenly in the log
    return sign * exp(unit * 7.0)  # three orders of magnitude


def random_sketch(rng, m: int):
    """A sketch of random values, and the ``values`` array that builds it."""
    sketch = EulerSketch(scaling_factor=m)
    values = []
    choice = rng.randrange(6)
    count = rng.randrange(3) if choice == 0 else rng.randrange(400 if choice == 1 else 40)
    for _ in range(count):
        value = random_value(rng, m)
        if rng.randrange(5) == 0:
            # Large repeat counts reach the wide block widths; the totals stay below 2^63.
            times = 1 + (rng.getrandbits(64) >> (12 + rng.randrange(52)))
            try:
                sketch.add(value, count=times)
            except OverflowError:
                continue  # the bucket is full: leave this repeat out
            values.append({"value": spell(value), "times": str(times)})
        else:
            sketch.add(value)
            values.append(spell(value))
    return sketch, values


def random_digits(rng, max_digits: int) -> str:
    """A decimal integer of up to ``max_digits`` digits, sometimes negative."""
    length = 1 + rng.randrange(max_digits)
    digits = str(1 + rng.randrange(9)) + "".join(str(rng.randrange(10)) for _ in range(length - 1))
    return ("-" if rng.randrange(3) == 0 else "") + digits


class Suite:
    def __init__(self) -> None:
        self.files = {}

    def add(self, file: str, op: str, **inputs) -> None:
        """Adds a case to a file, filling in the expectation this package computes."""
        cases = self.files.setdefault(file, [])
        case = {"id": f"{file}/random-{len(cases)}", "op": op, "note": "randomly generated"}
        case.update(inputs)
        case["expect"] = evaluate(case)
        cases.append(case)


def main(argv) -> None:
    if len(argv) < 2:
        sys.exit("usage: random_cases.py <output directory> [seed] [rounds]")
    directory = argv[1]
    seed = int(argv[2]) if len(argv) > 2 else 1
    rounds = int(argv[3]) if len(argv) > 3 else 300
    rng = random.Random(seed)
    suite = Suite()

    for _ in range(rounds):
        # build: values in, bytes out.
        m = random_factor(rng)
        sketch, values = random_sketch(rng, m)
        suite.add("build", "build", m=str(m), values=values)
        hex_bytes = format_bytes(sketch.to_bytes())

        # query: the same sketch, at the ends, the middle and anywhere.
        quantiles = [0.0, 0.5, 1.0] + [rng.random() for _ in range(5)]
        if rng.randrange(20) == 0:
            quantiles = [from_bits(rng.getrandbits(64))]  # usually not a valid q
        suite.add("query", "query", sketch=hex_bytes, quantiles=[spell(q) for q in quantiles])
        suite.add("text", "to_text", sketch=hex_bytes)
        suite.add("level", "level_of", sketch=hex_bytes)

        # merge: usually factors that divide, so most merges fold.
        choice = rng.randrange(8)
        if choice == 0:
            other_m = random_factor(rng)
        elif choice == 1:
            other_m = m
        else:
            k = 1 << rng.randrange(5)
            other_m = m // k if rng.randrange(2) == 0 and m % k == 0 else min(m * k, 32768)
        other, _ = random_sketch(rng, other_m)
        suite.add("merge", "merge", a=hex_bytes, b=format_bytes(other.to_bytes()))

        # Bounds, sums and the two-sample tests on the same sketches.
        other_hex = format_bytes(other.to_bytes())
        probes = [float("-inf"), 0.0, _INFINITY]
        ranges = []
        for _ in range(4):
            x, y = random_value(rng, m), random_value(rng, m)
            probes.append(x)
            low, high = (x, y) if x <= y or rng.randrange(20) == 0 else (y, x)
            ranges.append({"low": spell(low), "high": spell(high)})
        suite.add("bounds", "rank_bounds", sketch=hex_bytes, values=[spell(x) for x in probes])
        suite.add("bounds", "count_between_bounds", sketch=hex_bytes, ranges=ranges)
        quantiles = [0.0, 0.5, 1.0] + [rng.random() for _ in range(3)]
        suite.add(
            "bounds", "quantile_with_bounds", sketch=hex_bytes, quantiles=[spell(q) for q in quantiles]
        )
        for op in ("sum", "mean", "sum_with_bounds", "mean_with_bounds"):
            suite.add("sum", op, sketch=hex_bytes)
        suite.add("tests", "mann_whitney", a=hex_bytes, b=other_hex)
        suite.add(
            "tests", "threshold_test", a=hex_bytes, b=other_hex, threshold=spell(random_value(rng, m))
        )
        # subtract: usually what a merge put in, sometimes an unrelated sketch.
        merged = sketch.copy()
        try:
            if rng.randrange(8) == 0:
                raise ValueError
            merged.merge(other)
        except (ValueError, OverflowError):
            suite.add("subtract", "subtract", a=hex_bytes, b=other_hex)
        else:
            part = other_hex if rng.randrange(2) == 0 else hex_bytes
            suite.add("subtract", "subtract", a=format_bytes(merged.to_bytes()), b=part)

        # decode: damaged bytes, which both readers must accept or refuse alike. These go in
        # accept.json because that file's inputs need not be canonical.
        damaged = mutate(rng, sketch.to_bytes(), other.to_bytes())
        if damaged:
            suite.add("accept", "decode", sketch=format_bytes(damaged))
        padded = sketch.to_text().replace("A", " A").replace("Q", "Q\n")
        suite.add("text", "from_text", text=padded)

        # The accuracy conversions, near the levels' own accuracies and anywhere.
        choice = rng.randrange(3)
        if choice == 0:
            accuracy = from_bits(rng.getrandbits(64))
        elif choice == 1:
            accuracy = exp(-rng.random() * 13.0)
        else:
            own = EulerSketch(scaling_factor=random_factor(rng)).relative_accuracy
            accuracy = from_bits(to_bits(own) + rng.randrange(5) - 2)
        suite.add("accuracy", "choose_m", accuracy=spell(accuracy))
        suite.add("level", "choose_level", accuracy=spell(accuracy))

        # Numeric conversion: whole numbers, and decimals short and long with any scale.
        integer = (rng.getrandbits(64) - (1 << 63)) >> rng.randrange(64)
        suite.add("convert", "convert_integer", integer=str(integer))
        for max_digits in (18, 38, 400):
            unscaled = random_digits(rng, max_digits)
            digits = len(unscaled.lstrip("-"))
            # Mostly scales that leave the value inside the double range.
            choice = rng.randrange(10)
            if choice == 0:
                scale = rng.getrandbits(32) - (1 << 31)
            elif choice == 1:
                scale = digits + 300 + rng.randrange(40)
            elif choice == 2:
                scale = digits - 300 - rng.randrange(20)
            elif choice == 3:
                scale = rng.randrange(23)
            else:
                scale = digits + rng.randrange(640) - 320
            suite.add("convert", "convert_decimal", unscaled=unscaled, scale=str(scale))

        # Raw log and exp: every finite argument a sketch could ever pass.
        for _ in range(20):
            choice = rng.randrange(4)
            if choice == 0:
                x = from_bits(1 + rng.randrange(0x7FEFFFFFFFFFFFFF))
            elif choice == 1:
                x = from_bits(0x3FF0000000000000 + rng.getrandbits(40))
            elif choice == 2:
                x = from_bits(0x3FF0000000000000 - rng.getrandbits(40))
            else:
                x = abs(random_value(rng, m))
            if 0.0 < x < _INFINITY:
                suite.add("math", "log", x=spell(x))
            unit = rng.random()
            choice = rng.randrange(4)
            if choice == 0:
                x = unit * 1454.0 - 745.0
            elif choice == 1:
                x = (unit - 0.5) * 2.0
            elif choice == 2:
                x = from_bits(rng.getrandbits(64) & 0xBFFFFFFFFFFFFFFF)  # tiny arguments
            else:
                x = (rng.randrange(140000) - 70000.0) / (m * 3.125)
            if x == x and abs(x) < _INFINITY and exp(x) < _INFINITY:
                suite.add("math", "exp", x=spell(x))
            # erfc: every argument a p-value could pass, which is never negative.
            choice = rng.randrange(4)
            if choice == 0:
                x = unit * 28.5
            elif choice == 1:
                x = unit * 1.3
            elif choice == 2:
                x = from_bits(rng.randrange(0x7FEFFFFFFFFFFFFF))
            else:
                x = math.sqrt(unit * 40.0)
            suite.add("math", "erfc", x=spell(x))

    os.makedirs(directory, exist_ok=True)
    total = 0
    for file, cases in suite.files.items():
        total += len(cases)
        envelope = {
            "suite": "eulersketch-conformance",
            "format": 3,
            "sketch_version": 1,
            "cases": cases,
        }
        with open(os.path.join(directory, file + ".json"), "w", encoding="utf-8") as out:
            json.dump(envelope, out, separators=(",", ":"))
            out.write("\n")
    print(f"random cases: wrote {total} cases to {directory} (seed {seed})")


if __name__ == "__main__":
    main(sys.argv)
