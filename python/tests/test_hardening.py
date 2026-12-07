"""Feeds damaged sketches to the decoder. Whatever the bytes, ``from_bytes`` must either return
a sketch or raise ``MalformedSketchError``, never any other exception, and anything it accepts
must behave as a sound sketch."""

import json
import os
import random
import time
import unittest

from support import mutate, parse_bytes, suite_dir

from eulersketch import EulerSketch, MalformedSketchError

ROUNDS = int(os.environ.get("EULERSKETCH_HARDENING_ROUNDS", "100000"))


def suite_sketches() -> list:
    """Every sketch that appears in the shared suite, well-formed or not."""
    found = set()
    for name in sorted(os.listdir(suite_dir())):
        if not name.endswith(".json"):
            continue
        with open(os.path.join(suite_dir(), name), encoding="utf-8") as file:
            for case in json.load(file)["cases"]:
                texts = [case.get(key) for key in ("sketch", "a", "b")]
                texts += [case["expect"].get(key) for key in ("sketch", "canonical")]
                found.update(text for text in texts if text)
    return [parse_bytes(text) for text in sorted(found)]


class HardeningTest(unittest.TestCase):
    def check_accepted(self, sketch: EulerSketch, data: bytes) -> None:
        """The properties every accepted sketch has, whatever bytes it came from."""
        canonical = sketch.to_bytes()
        self.assertLessEqual(len(canonical), len(data) + 8, data.hex(" "))
        again = EulerSketch.from_bytes(canonical)
        self.assertEqual(again, sketch, data.hex(" "))
        self.assertEqual(again.to_bytes(), canonical, data.hex(" "))
        self.assertEqual(EulerSketch.from_text(sketch.to_text()), sketch)
        self.assertLessEqual(sketch.count, (1 << 63) - 1)

        low, mid, high = sketch.quantiles([0.0, 0.5, 1.0])
        self.assertEqual(low is None, sketch.is_empty)
        if low is not None:
            self.assertTrue(float("-inf") < low <= mid <= high < float("inf"), data.hex(" "))

        # A sketch always merges with itself unless a count limit is in the way.
        doubled = sketch.copy()
        try:
            doubled.merge(sketch)
        except OverflowError:
            self.assertEqual(doubled, sketch)
        else:
            self.assertEqual(doubled.count, sketch.count * 2)
            self.assertEqual(doubled.quantiles([0.0, 1.0]), [low, high])

    def test_damaged_sketches_raise_only_malformed(self):
        seeds = suite_sketches()
        self.assertGreater(len(seeds), 200)
        rng = random.Random(0x45756C6572)  # "Euler"
        accepted = rejected = 0
        for round_number in range(max(ROUNDS, len(seeds))):
            # Every seed goes through undamaged once, then only damaged.
            if round_number < len(seeds):
                data = seeds[round_number]
            else:
                data = mutate(rng, rng.choice(seeds), rng.choice(seeds))
            try:
                sketch = EulerSketch.from_bytes(data)
            except MalformedSketchError:
                rejected += 1
            else:
                accepted += 1
                self.check_accepted(sketch, data)
        print(f"hardening: {accepted} accepted, {rejected} rejected")
        self.assertGreater(accepted, ROUNDS // 20)
        self.assertGreater(rejected, ROUNDS // 20)

    def test_random_bytes_raise_only_malformed(self):
        rng = random.Random(7)
        for _ in range(ROUNDS):
            data = bytearray(rng.randrange(256) for _ in range(rng.randrange(40)))
            # Start most of them with a plausible header so the stores are reached.
            if len(data) >= 3 and rng.randrange(4) != 0:
                data[0] = 1
                data[1] &= 0x3E
                data[2] = 1 << rng.randrange(7)
            try:
                sketch = EulerSketch.from_bytes(bytes(data))
            except MalformedSketchError:
                continue
            self.check_accepted(sketch, bytes(data))

    def test_a_huge_claimed_store_is_refused_before_any_work(self):
        # A dense store claiming 2^56 buckets in a handful of bytes, and a sparse one likewise.
        for flags in (0x04, 0x02):
            data = bytes([0x01, flags, 0x10] + [0x80] * 8 + [0x01, 0x00, 0x00])
            start = time.perf_counter()
            with self.assertRaises(MalformedSketchError):
                EulerSketch.from_bytes(data)
            self.assertLess(time.perf_counter() - start, 1.0)

    def test_two_buckets_at_opposite_ends_stay_cheap(self):
        # At the finest factor the dense layout would span about 145 million buckets.
        sketch = EulerSketch(scaling_factor=32768)
        sketch.add(2.3e-308)
        sketch.add(1.7e308)
        start = time.perf_counter()
        data = sketch.to_bytes()
        self.assertEqual(EulerSketch.from_bytes(data), sketch)
        self.assertLess(len(data), 24)
        self.assertLess(time.perf_counter() - start, 1.0)


if __name__ == "__main__":
    unittest.main()
