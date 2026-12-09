"""The Python API: what it accepts, what it refuses, and how it fits Python's conventions.
The bytes and the numbers themselves are pinned by the conformance suite."""

import copy
import pickle
import unittest
from decimal import Decimal
from fractions import Fraction

import support  # noqa: F401 - puts the package on the path when it is not installed

import eulersketch
from eulersketch import (
    CountBounds,
    EulerSketch,
    IncompatibleSketchesError,
    LadderEulerSketch,
    MalformedSketchError,
    MannWhitneyResult,
    NotOnLadderError,
    QuantileWithBounds,
    RankBounds,
    ThresholdTestResult,
    ValueWithBounds,
)

WORKED_EXAMPLE = [1.0, 1.0, 1.0, 1.01, 1.03, 1.03, 1.05, 2.0, 0.0, -1.5]
WORKED_EXAMPLE_BYTES = bytes.fromhex("012a100104000500 7c0207012800")
WORKED_EXAMPLE_TEXT = "ASoQAQQABQB8AgcBKAA="


def worked_example() -> LadderEulerSketch:
    sketch = LadderEulerSketch()
    sketch.add_many(WORKED_EXAMPLE)
    return sketch


class Index:
    """A whole number that is not an int, as a NumPy integer is."""

    def __init__(self, value):
        self.value = value

    def __index__(self):
        return self.value


class CreatingTest(unittest.TestCase):
    def test_defaults(self):
        self.assertEqual(LadderEulerSketch().accuracy_level, 5)
        self.assertEqual(LadderEulerSketch().scaling_factor, 16)
        self.assertEqual(EulerSketch().scaling_factor, 16)
        self.assertEqual(LadderEulerSketch.DEFAULT_ACCURACY_LEVEL, 5)
        self.assertEqual(EulerSketch.DEFAULT_SCALING_FACTOR, 16)

    def test_level_and_factor_must_be_named(self):
        # A level and a scaling factor can never be passed in the same position.
        with self.assertRaises(TypeError):
            LadderEulerSketch(16)
        with self.assertRaises(TypeError):
            EulerSketch(16)
        with self.assertRaises(TypeError):
            LadderEulerSketch(scaling_factor=16)
        with self.assertRaises(TypeError):
            EulerSketch(accuracy_level=5)

    def test_a_level_is_not_a_scaling_factor(self):
        finest = LadderEulerSketch(accuracy_level=16)
        self.assertEqual(finest.scaling_factor, 32768)
        self.assertEqual(EulerSketch(scaling_factor=16).accuracy_level, 5)
        for level in range(1, 17):
            sketch = LadderEulerSketch(accuracy_level=level)
            self.assertEqual(sketch.accuracy_level, level)
            self.assertEqual(sketch.scaling_factor, 2 ** (level - 1))
            self.assertEqual(LadderEulerSketch.scaling_factor_of_level(level), 2 ** (level - 1))
            self.assertEqual(
                LadderEulerSketch.accuracy_of_level(level), sketch.relative_accuracy
            )

    def test_ranges(self):
        for level in (0, 17, -1, 32768):
            with self.assertRaises(ValueError):
                LadderEulerSketch(accuracy_level=level)
        for m in (0, 32769, -16):
            with self.assertRaises(ValueError):
                EulerSketch(scaling_factor=m)
        self.assertEqual(EulerSketch(scaling_factor=32768).scaling_factor, 32768)
        self.assertEqual(EulerSketch(scaling_factor=Index(24)).scaling_factor, 24)

    def test_types(self):
        for bad in (5.0, "5", None, True, Decimal(5)):
            with self.assertRaises(TypeError):
                LadderEulerSketch(accuracy_level=bad)
            with self.assertRaises(TypeError):
                EulerSketch(scaling_factor=bad)

    def test_for_accuracy(self):
        self.assertEqual(LadderEulerSketch.for_accuracy(0.01).accuracy_level, 5)
        self.assertEqual(LadderEulerSketch.for_accuracy(0.001).accuracy_level, 9)
        self.assertEqual(LadderEulerSketch.accuracy_level_for(0.001), 9)
        self.assertIsInstance(LadderEulerSketch.for_accuracy(0.01), LadderEulerSketch)
        self.assertEqual(EulerSketch.for_accuracy(0.001).scaling_factor, 160)
        self.assertEqual(EulerSketch.scaling_factor_for(0.01), 16)
        # A level's own accuracy maps back to that level.
        for level in range(1, 17):
            own = LadderEulerSketch.accuracy_of_level(level)
            self.assertEqual(LadderEulerSketch.accuracy_level_for(own), level)
        for bad in (0.0, 1.0, -0.01, float("nan"), 1e-9, float("inf")):
            with self.assertRaises(ValueError):
                LadderEulerSketch.for_accuracy(bad)
            with self.assertRaises(ValueError):
                EulerSketch.for_accuracy(bad)
        with self.assertRaises(TypeError):
            EulerSketch.for_accuracy("0.01")

    def test_properties_are_read_only(self):
        sketch = LadderEulerSketch()
        for name in ("count", "is_empty", "accuracy_level", "relative_accuracy", "scaling_factor"):
            with self.assertRaises(AttributeError):
                setattr(sketch, name, 1)
        self.assertAlmostEqual(sketch.relative_accuracy, 0.0099997, places=7)
        self.assertIsNone(EulerSketch(scaling_factor=24).accuracy_level)


class AddingTest(unittest.TestCase):
    def test_worked_example(self):
        sketch = worked_example()
        self.assertEqual(sketch.to_bytes(), WORKED_EXAMPLE_BYTES)
        self.assertEqual(sketch.count, 10)
        self.assertFalse(sketch.is_empty)

    def test_count(self):
        sketch = LadderEulerSketch()
        sketch.add(1.0, count=3)
        sketch.add(1.0, 0)
        sketch.add(2.0, count=Index(2))
        self.assertEqual(sketch.count, 5)
        with self.assertRaises(ValueError):
            sketch.add(1.0, count=-1)
        for bad in (1.5, "2", None, True):
            with self.assertRaises(TypeError):
                sketch.add(1.0, count=bad)
        self.assertEqual(sketch.count, 5)

    def test_skipped_values(self):
        sketch = LadderEulerSketch()
        sketch.add_many([float("nan"), float("inf"), float("-inf")])
        sketch.add(10**400)
        sketch.add(-(10**400))
        sketch.add(Decimal("NaN"))
        sketch.add(Decimal("sNaN"))
        sketch.add(Decimal("Infinity"))
        sketch.add(Decimal("-Infinity"))
        sketch.add(Decimal("1e400"))
        sketch.add(Decimal("1e999999999"))
        self.assertTrue(sketch.is_empty)
        self.assertEqual(sketch.to_bytes(), bytes.fromhex("010010"))

    def test_zero(self):
        sketch = LadderEulerSketch()
        sketch.add_many([0.0, -0.0, 0, Decimal(0), Decimal("-0"), Decimal("1e-400"), 5e-324])
        sketch.add(Decimal("-1e-999999999"))
        self.assertEqual(sketch.count, 8)
        self.assertEqual(sketch.quantiles([0, 1]), [0.0, 0.0])

    def test_whole_numbers_and_decimals_match_their_doubles(self):
        pairs = [
            (1, 1.0),
            (-3, -3.0),
            (2**53 + 1, 9007199254740992.0),  # a tie goes to the even neighbour
            (2**53 + 3, 9007199254740996.0),
            (10**30, 1e30),
            (-(10**300), -1e300),
            (Decimal("1.01"), 1.01),
            (Decimal("0.1"), 0.1),
            (Decimal("-19.99"), -19.99),
            (Decimal("6.02e23"), 6.02e23),
            (Decimal("1e-310"), 1e-310),
            (Decimal("123456789012345678901234567890.123456789"), 1.2345678901234568e29),
            (Index(42), 42.0),
        ]
        for exact, double in pairs:
            with self.subTest(exact=exact):
                a = EulerSketch(scaling_factor=32768)
                b = EulerSketch(scaling_factor=32768)
                a.add(exact)
                b.add(double)
                self.assertEqual(a.to_bytes(), b.to_bytes())
                self.assertEqual(a.count, 1)

    def test_float_subclasses_count_as_floats(self):
        class Celsius(float):
            pass

        a, b = LadderEulerSketch(), LadderEulerSketch()
        a.add(Celsius(21.5))
        b.add(21.5)
        self.assertEqual(a, b)

    def test_refused_types(self):
        sketch = LadderEulerSketch()
        for bad in (True, False, None, "1.5", b"1", Fraction(1, 3), 1 + 0j, [1.0], object()):
            with self.subTest(bad=bad):
                with self.assertRaises(TypeError):
                    sketch.add(bad)
                with self.assertRaises(TypeError):
                    sketch.add(bad, count=0)
                with self.assertRaises(TypeError):
                    sketch.add_many([bad])
        self.assertTrue(sketch.is_empty)

    def test_add_many(self):
        sketch = LadderEulerSketch()
        sketch.add_many(iter(WORKED_EXAMPLE))
        sketch.add_many((value for value in [3, Decimal("2.5")]))
        sketch.add_many([])
        self.assertEqual(sketch.count, 12)
        # The values before a refused one stay added.
        with self.assertRaises(TypeError):
            sketch.add_many([1.0, 2.0, "3", 4.0])
        self.assertEqual(sketch.count, 14)

    def test_limits_leave_the_sketch_unchanged(self):
        sketch = LadderEulerSketch()
        sketch.add(1.0, count=2**56 - 1)
        before = sketch.to_bytes()
        with self.assertRaises(OverflowError):
            sketch.add(1.0)
        sketch.add(0.0, count=2**56 - 1)
        with self.assertRaises(OverflowError):
            sketch.add(0.0)
        # 128 full buckets hold 2^63 - 128 values, so 127 more fit and 128 do not.
        for power in range(1, 127):
            sketch.add(2.0**power, count=2**56 - 1)
        self.assertEqual(sketch.count, 2**63 - 128)
        with self.assertRaises(OverflowError):
            sketch.add(3.0, count=128)
        self.assertEqual(sketch.count, 2**63 - 128)
        sketch.add(3.0, count=127)
        self.assertEqual(sketch.count, 2**63 - 1)
        self.assertNotEqual(sketch.to_bytes(), before)
        self.assertEqual(EulerSketch.from_bytes(sketch.to_bytes()), sketch)


class QueryingTest(unittest.TestCase):
    def test_worked_example(self):
        sketch = worked_example()
        median = sketch.quantile(0.5)
        self.assertEqual(median.hex(), "0x1.028f56915c8b3p+0")
        self.assertEqual(sketch.quantile(0), -sketch.quantile(0) * -1)
        self.assertEqual(
            [value.hex() for value in sketch.quantiles([0.0, 0.25, 0.5, 0.9, 1.0])],
            [
                "-0x1.81b9df7eeaed8p+0",
                "0x1.028f56915c8b3p+0",
                "0x1.028f56915c8b3p+0",
                "0x1.0d1ca86cd2899p+0",
                "0x1.fe5d9bc37e8d0p+0",
            ],
        )

    def test_within_the_accuracy(self):
        sketch = LadderEulerSketch()
        values = [1.0 + 0.37 * n for n in range(1, 2001)]
        sketch.add_many(values)
        for q in (0.0, 0.01, 0.5, 0.9, 0.999, 1.0):
            exact = sorted(values)[int(q * (len(values) - 1))]
            self.assertLessEqual(abs(sketch.quantile(q) - exact), 0.01 * exact)

    def test_empty(self):
        sketch = LadderEulerSketch()
        self.assertIsNone(sketch.quantile(0.5))
        self.assertEqual(sketch.quantiles([0.1, 0.9]), [None, None])
        self.assertEqual(sketch.quantiles([]), [])
        self.assertEqual(worked_example().quantiles([]), [])

    def test_invalid_q_is_an_error_even_when_empty(self):
        for sketch in (LadderEulerSketch(), worked_example()):
            for bad in (-0.1, 1.0000001, float("nan"), float("inf"), 2, -1, 10**400):
                with self.assertRaises(ValueError):
                    sketch.quantile(bad)
                with self.assertRaises(ValueError):
                    sketch.quantiles([0.5, bad])
            for bad in ("0.5", None, True, [0.5]):
                with self.assertRaises(TypeError):
                    sketch.quantile(bad)
        self.assertEqual(worked_example().quantile(-0.0), worked_example().quantile(0))

    def test_q_may_be_any_real_number(self):
        sketch = worked_example()
        self.assertEqual(sketch.quantile(1), sketch.quantile(1.0))
        self.assertEqual(sketch.quantile(Decimal("0.5")), sketch.quantile(0.5))
        self.assertEqual(sketch.quantile(Fraction(1, 2)), sketch.quantile(0.5))
        self.assertEqual(sketch.quantiles(q for q in (0, 1)), sketch.quantiles([0.0, 1.0]))


class MergingTest(unittest.TestCase):
    def test_in_place(self):
        a, b = worked_example(), worked_example()
        self.assertIsNone(a.merge(b))
        self.assertEqual(a.count, 20)
        self.assertEqual(b, worked_example())
        a.merge(a)
        self.assertEqual(a.count, 40)

    def test_the_coarser_level_wins(self):
        fine = LadderEulerSketch(accuracy_level=8)
        coarse = LadderEulerSketch(accuracy_level=3)
        fine.add_many(WORKED_EXAMPLE)
        coarse.add_many(WORKED_EXAMPLE)
        expected = LadderEulerSketch(accuracy_level=3)
        expected.add_many(WORKED_EXAMPLE * 2)
        merged = fine.copy()
        merged.merge(coarse)
        self.assertEqual(merged.accuracy_level, 3)
        self.assertEqual(merged, expected)
        self.assertEqual(merged.relative_accuracy, coarse.relative_accuracy)
        coarse.merge(fine)
        self.assertEqual(coarse, expected)
        self.assertEqual(fine.accuracy_level, 8)

    def test_incompatible_factors(self):
        a = EulerSketch(scaling_factor=16)
        b = EulerSketch(scaling_factor=24)
        a.add(1.0)
        b.add(2.0)
        with self.assertRaises(IncompatibleSketchesError):
            a.merge(b)
        self.assertEqual(a.count, 1)
        c = EulerSketch(scaling_factor=48)
        c.add(3.0)
        b.merge(c)
        self.assertEqual((b.scaling_factor, b.count), (24, 2))

    def test_a_ladder_sketch_stays_on_the_ladder(self):
        ladder = LadderEulerSketch(accuracy_level=5)
        off = EulerSketch(scaling_factor=48)
        off.add(1.0)
        with self.assertRaises(NotOnLadderError):
            ladder.merge(off)
        self.assertTrue(ladder.is_empty)
        # A general sketch on the ladder merges, in either direction.
        general = EulerSketch(scaling_factor=4)
        general.add(1.0)
        ladder.merge(general)
        self.assertEqual((ladder.accuracy_level, ladder.count), (3, 1))
        general.merge(LadderEulerSketch(accuracy_level=1))
        self.assertEqual(general.scaling_factor, 1)

    def test_only_sketches_merge(self):
        for bad in (None, b"\x01\x00\x10", "AQAQ", 5):
            with self.assertRaises(TypeError):
                LadderEulerSketch().merge(bad)
            with self.assertRaises(TypeError):
                EulerSketch().merge(bad)

    def test_a_failed_merge_changes_nothing(self):
        full = LadderEulerSketch(accuracy_level=6)
        full.add(1.0, count=2**56 - 1)
        other = LadderEulerSketch(accuracy_level=5)
        other.add(1.0)
        before = full.to_bytes()
        with self.assertRaises(OverflowError):
            full.merge(other)
        self.assertEqual(full.to_bytes(), before)
        self.assertEqual(full.accuracy_level, 6)


class BoundsTest(unittest.TestCase):
    def test_rank_bounds(self):
        sketch = LadderEulerSketch()
        sketch.add_many([1.0, 2.0, 2.0, 3.0])
        bounds = sketch.rank_bounds(2.0)
        self.assertIs(type(bounds), RankBounds)
        self.assertEqual(bounds, (0.25, 0.75))
        self.assertEqual((bounds.lower, bounds.upper), (0.25, 0.75))
        lower, upper = sketch.rank_bounds(1.5)  # no bucket there: the bounds meet
        self.assertEqual((lower, upper), (0.25, 0.25))
        self.assertEqual(sketch.rank_bounds(float("-inf")), (0.0, 0.0))
        self.assertEqual(sketch.rank_bounds(float("inf")), (1.0, 1.0))
        # Whole numbers and decimals are taken as the number they are.
        self.assertEqual(sketch.rank_bounds(2), bounds)
        self.assertEqual(sketch.rank_bounds(Decimal("2.0")), bounds)
        self.assertEqual(sketch.rank_bounds(10**400), (1.0, 1.0))

    def test_rank_bounds_empty_and_invalid(self):
        self.assertIsNone(LadderEulerSketch().rank_bounds(1.0))
        for sketch in (LadderEulerSketch(), worked_example()):
            with self.assertRaisesRegex(ValueError, "value must not be NaN"):
                sketch.rank_bounds(float("nan"))
            with self.assertRaises(TypeError):
                sketch.rank_bounds("1.0")
            with self.assertRaises(TypeError):
                sketch.rank_bounds(None)
            with self.assertRaises(TypeError):
                sketch.rank_bounds(True)

    def test_count_between_bounds(self):
        sketch = LadderEulerSketch()
        sketch.add_many([-3.0, -3.0, 0.0, 1.0, 2.0, 2.0, 3.0])
        counts = sketch.count_between_bounds(1.0, 3.0)
        self.assertIs(type(counts), CountBounds)
        self.assertEqual(counts, (2, 4))
        self.assertIs(type(counts.lower), int)
        self.assertEqual(sketch.count_between_bounds(float("-inf"), float("inf")), (7, 7))
        self.assertEqual(sketch.count_between_bounds(2.0, 2.0), (0, 0))
        self.assertEqual(sketch.count_between_bounds(1, 3), (2, 4))
        self.assertEqual(LadderEulerSketch().count_between_bounds(1.0, 2.0), (0, 0))
        with self.assertRaisesRegex(ValueError, "low and high must not be NaN"):
            sketch.count_between_bounds(float("nan"), 1.0)
        with self.assertRaisesRegex(ValueError, "low must not be above high, got 2.0 and 1.0"):
            sketch.count_between_bounds(2.0, 1.0)
        with self.assertRaises(TypeError):
            sketch.count_between_bounds(None, 1.0)  # no limit is an infinity, not None

    def test_quantile_with_bounds(self):
        sketch = worked_example()
        result = sketch.quantile_with_bounds(0.5)
        self.assertIs(type(result), QuantileWithBounds)
        self.assertEqual(result.value, sketch.quantile(0.5))
        self.assertLessEqual(result.value_lower, 1.0)
        self.assertGreaterEqual(result.value_upper, 1.01)
        self.assertEqual((result.rank_lower, result.rank_upper), sketch.rank_bounds(1.0))
        value, value_lower, value_upper, rank_lower, rank_upper = result
        self.assertEqual(value, result.value)
        self.assertIsNone(LadderEulerSketch().quantile_with_bounds(0.5))
        with self.assertRaises(ValueError):
            LadderEulerSketch().quantile_with_bounds(1.5)

    def test_sum_and_mean(self):
        sketch = LadderEulerSketch()
        sketch.add(1.0, 1000)
        c = sketch.quantile(0.5)
        self.assertEqual(sketch.mean(), c)
        self.assertAlmostEqual(sketch.sum(), 1000 * c, delta=1e-9)
        self.assertAlmostEqual(sketch.mean(), 1.0 + sketch.relative_accuracy, delta=1e-15)
        bounds = sketch.sum_with_bounds()
        self.assertIs(type(bounds), ValueWithBounds)
        self.assertEqual(bounds.value, sketch.sum())
        self.assertLess(bounds.lower, 1000.0)
        self.assertGreater(bounds.upper, bounds.value)
        mean = sketch.mean_with_bounds()
        self.assertIs(type(mean), ValueWithBounds)
        self.assertLess(mean.lower, 1.0)
        for empty in (LadderEulerSketch(), EulerSketch()):
            self.assertIsNone(empty.sum())
            self.assertIsNone(empty.mean())
            self.assertIsNone(empty.sum_with_bounds())
            self.assertIsNone(empty.mean_with_bounds())

    def test_a_sum_too_large_is_an_error(self):
        sketch = LadderEulerSketch()
        sketch.add(1.7976931348623157e308, 3)
        with self.assertRaisesRegex(OverflowError, "the sum is too large for a double"):
            sketch.sum()
        with self.assertRaisesRegex(OverflowError, "the sum is too large for a double"):
            sketch.sum_with_bounds()
        self.assertEqual(sketch.mean(), sketch.quantile(0.5))
        self.assertEqual(sketch.mean_with_bounds().upper, 1.7976931348623157e308)


class SubtractingTest(unittest.TestCase):
    def test_undoes_a_merge(self):
        a = worked_example()
        b = LadderEulerSketch()
        b.add_many([2.0, 3.0, 0.0, -7.0])
        merged = a.copy()
        merged.merge(b)
        self.assertIsNone(merged.subtract(b))
        self.assertEqual(merged, a)
        merged.subtract(a)
        self.assertEqual(merged, LadderEulerSketch())
        self.assertTrue(merged.is_empty)

    def test_the_coarser_level_wins(self):
        fine = LadderEulerSketch(accuracy_level=7)
        fine.add_many([1.0, 2.0])
        coarse = LadderEulerSketch(accuracy_level=5)
        coarse.add(2.0)
        fine.subtract(coarse)
        self.assertEqual(fine.accuracy_level, 5)
        self.assertEqual(fine.count, 1)
        self.assertEqual(coarse.accuracy_level, 5)

    def test_a_failed_subtract_changes_nothing(self):
        a = worked_example()
        before = a.to_bytes()
        too_many = LadderEulerSketch()
        too_many.add(2.0, 2)
        with self.assertRaisesRegex(ValueError, "cannot subtract: a count would go below zero"):
            a.subtract(too_many)
        with self.assertRaises(TypeError):
            a.subtract(None)
        with self.assertRaisesRegex(TypeError, "can only subtract another sketch, not bytes"):
            a.subtract(before)
        general = EulerSketch(scaling_factor=16)
        general.add(1.0)
        other = EulerSketch(scaling_factor=24)
        with self.assertRaisesRegex(
            IncompatibleSketchesError,
            "cannot subtract scaling factors 16 and 24: neither divides the other",
        ):
            general.subtract(other)
        self.assertEqual(a.to_bytes(), before)

    def test_a_ladder_sketch_stays_on_the_ladder(self):
        ladder = LadderEulerSketch()
        ladder.add(1.0)
        off = EulerSketch(scaling_factor=48)
        with self.assertRaises(NotOnLadderError):
            ladder.subtract(off)
        on = EulerSketch(scaling_factor=4)
        on.add(1.0)
        ladder.subtract(on)
        self.assertEqual(ladder.accuracy_level, 3)
        self.assertTrue(ladder.is_empty)
        # A general sketch takes out a ladder sketch.
        general = EulerSketch(scaling_factor=48)
        general.add(5.0)
        part = LadderEulerSketch()
        part.add(5.0)
        general.subtract(part)
        self.assertEqual(general.scaling_factor, 16)


class TwoSampleTest(unittest.TestCase):
    def test_mann_whitney(self):
        a = LadderEulerSketch()
        a.add_many([1.0, 2.0, 3.0])
        b = LadderEulerSketch()
        b.add_many([4.0, 5.0, 6.0])
        result = a.mann_whitney(b)
        self.assertIs(type(result), MannWhitneyResult)
        self.assertEqual(result[:3], (0.0, 0.0, 0.0))
        self.assertAlmostEqual(result.p_value, 0.04953461343562674, delta=1e-15)
        swapped = b.mann_whitney(a)
        self.assertEqual(swapped.probability, 1.0)
        self.assertEqual(swapped.p_value, result.p_value)
        probability, lower, upper, p_value = a.mann_whitney(a)
        self.assertEqual((probability, p_value), (0.5, 1.0))
        self.assertLess(lower, probability)
        self.assertGreater(upper, probability)

    def test_mann_whitney_without_a_p_value(self):
        a = LadderEulerSketch()
        a.add(5.0, 2)
        result = a.mann_whitney(a)
        self.assertEqual(result, (0.5, 0.0, 1.0, None))
        self.assertIsNone(a.mann_whitney(LadderEulerSketch()))
        self.assertIsNone(LadderEulerSketch().mann_whitney(a))

    def test_threshold_test(self):
        a = LadderEulerSketch()
        a.add(1.0, 70)
        a.add(10.0, 30)
        b = LadderEulerSketch()
        b.add(1.0, 110)
        b.add(10.0, 90)
        result = a.threshold_test(b, 5.0)
        self.assertIs(type(result), ThresholdTestResult)
        self.assertEqual((result.share_a, result.share_b), (0.3, 0.45))
        self.assertAlmostEqual(result.p_value, 0.012419330651552266, delta=1e-16)
        self.assertEqual(a.threshold_test(b, 5), result)
        self.assertEqual(a.threshold_test(b, Decimal(5)), result)
        # Values in the threshold's own bucket are not above it.
        self.assertEqual(a.threshold_test(b, 10.0), (0.0, 0.0, None))
        self.assertEqual(a.threshold_test(b, float("-inf")), (1.0, 1.0, None))
        self.assertIsNone(a.threshold_test(LadderEulerSketch(), 5.0))
        with self.assertRaisesRegex(ValueError, "threshold must not be NaN"):
            a.threshold_test(b, float("nan"))
        with self.assertRaisesRegex(ValueError, "threshold must not be NaN"):
            a.threshold_test(LadderEulerSketch(), float("nan"))
        with self.assertRaises(TypeError):
            a.threshold_test(b, "5")

    def test_any_two_sketches_whose_factors_divide_compare(self):
        fine = LadderEulerSketch(accuracy_level=9)
        fine.add_many([1.0, 1.05, 1.1, 1.2, 2.0, 3.0])
        coarse = EulerSketch(scaling_factor=4)
        coarse.add_many([1.0, 1.15, 2.5, 2.5])
        before = fine.to_bytes()
        folded = EulerSketch(scaling_factor=4)
        folded.add_many([1.0, 1.05, 1.1, 1.2, 2.0, 3.0])
        self.assertEqual(fine.mann_whitney(coarse), folded.mann_whitney(coarse))
        self.assertEqual(fine.threshold_test(coarse, 1.1), folded.threshold_test(coarse, 1.1))
        self.assertEqual(fine.to_bytes(), before)
        other = EulerSketch(scaling_factor=24)
        for call in (lambda: fine.mann_whitney(other), lambda: fine.threshold_test(other, 1.0)):
            with self.assertRaisesRegex(
                IncompatibleSketchesError,
                "cannot compare scaling factors 256 and 24: neither divides the other",
            ):
                call()
        with self.assertRaisesRegex(TypeError, "can only compare with another sketch, not int"):
            fine.mann_whitney(5)
        with self.assertRaisesRegex(TypeError, "can only compare with another sketch, not int"):
            fine.threshold_test(5, 1.0)
        # The factors are checked before the threshold.
        with self.assertRaises(IncompatibleSketchesError):
            fine.threshold_test(other, float("nan"))


class BytesAndTextTest(unittest.TestCase):
    def test_round_trip(self):
        sketch = worked_example()
        self.assertEqual(sketch.to_text(), WORKED_EXAMPLE_TEXT)
        self.assertEqual(bytes(sketch), WORKED_EXAMPLE_BYTES)
        for read in (
            LadderEulerSketch.from_bytes(WORKED_EXAMPLE_BYTES),
            LadderEulerSketch.from_bytes(bytearray(WORKED_EXAMPLE_BYTES)),
            LadderEulerSketch.from_bytes(memoryview(WORKED_EXAMPLE_BYTES)),
            LadderEulerSketch.from_text(WORKED_EXAMPLE_TEXT),
            LadderEulerSketch.from_text(" ASoQ AQQA\r\nBQB8 AgcB KAA= \n"),
        ):
            self.assertEqual(read, sketch)
            self.assertIs(type(read), LadderEulerSketch)
        self.assertIs(type(EulerSketch.from_bytes(WORKED_EXAMPLE_BYTES)), EulerSketch)
        self.assertEqual(LadderEulerSketch().to_text(), "AQAQ")

    def test_off_the_ladder(self):
        off = EulerSketch(scaling_factor=24)
        off.add(1.0)
        self.assertEqual(EulerSketch.from_bytes(off.to_bytes()), off)
        with self.assertRaises(NotOnLadderError):
            LadderEulerSketch.from_bytes(off.to_bytes())
        with self.assertRaises(NotOnLadderError):
            LadderEulerSketch.from_text(off.to_text())

    def test_malformed(self):
        with self.assertRaises(MalformedSketchError) as caught:
            EulerSketch.from_bytes(b"\x02\x00\x10")
        self.assertEqual(caught.exception.reason, "version")
        self.assertIsInstance(caught.exception, ValueError)
        self.assertIn("version", str(caught.exception))
        with self.assertRaises(MalformedSketchError) as caught:
            EulerSketch.from_bytes(b"")
        self.assertEqual(caught.exception.reason, "truncated")
        for bad in ("ASoQAQQABQB8AgcBKAA", "AQAQ\t", "AQ-_", "AQAR=", "é", "===="):
            with self.assertRaises(MalformedSketchError) as caught:
                EulerSketch.from_text(bad)
            self.assertEqual(caught.exception.reason, "text", bad)
        with self.assertRaises(MalformedSketchError) as caught:
            EulerSketch.from_text("")
        self.assertEqual(caught.exception.reason, "truncated")
        again = pickle.loads(pickle.dumps(caught.exception))
        self.assertEqual((type(again), again.reason), (MalformedSketchError, "truncated"))

    def test_types(self):
        with self.assertRaises(TypeError):
            EulerSketch.from_bytes(WORKED_EXAMPLE_TEXT)
        with self.assertRaises(TypeError):
            EulerSketch.from_bytes(None)
        with self.assertRaises(TypeError):
            EulerSketch.from_text(WORKED_EXAMPLE_BYTES)


class PythonBehaviourTest(unittest.TestCase):
    def test_equality(self):
        self.assertEqual(worked_example(), worked_example())
        self.assertNotEqual(worked_example(), LadderEulerSketch())
        self.assertNotEqual(LadderEulerSketch(accuracy_level=4), LadderEulerSketch())
        # The class does not matter, only the factor and the counts.
        self.assertEqual(EulerSketch(scaling_factor=16), LadderEulerSketch(accuracy_level=5))
        self.assertNotEqual(LadderEulerSketch(), None)
        self.assertNotEqual(LadderEulerSketch(), b"\x01\x00\x10")

    def test_not_hashable(self):
        with self.assertRaises(TypeError):
            hash(LadderEulerSketch())
        with self.assertRaises(TypeError):
            {EulerSketch()}

    def test_repr(self):
        self.assertEqual(repr(worked_example()), "LadderEulerSketch(accuracy_level=5, count=10)")
        self.assertEqual(
            repr(EulerSketch(scaling_factor=24)), "EulerSketch(scaling_factor=24, count=0)"
        )

    def test_len_and_truth_are_not_defined(self):
        with self.assertRaises(TypeError):
            len(LadderEulerSketch())
        self.assertTrue(LadderEulerSketch())  # an object like any other, even when empty

    def test_copies_are_independent(self):
        original = worked_example()
        for duplicate in (original.copy(), copy.copy(original), copy.deepcopy(original)):
            self.assertEqual(duplicate, original)
            self.assertIs(type(duplicate), LadderEulerSketch)
            duplicate.add(5.0)
            self.assertEqual(original.count, 10)

    def test_pickle(self):
        general = EulerSketch(scaling_factor=24)
        general.add(7)
        for sketch in (worked_example(), LadderEulerSketch(accuracy_level=16), general):
            for protocol in range(pickle.HIGHEST_PROTOCOL + 1):
                again = pickle.loads(pickle.dumps(sketch, protocol))
                self.assertEqual(again, sketch)
                self.assertIs(type(again), type(sketch))

    def test_public_names(self):
        self.assertEqual(
            sorted(eulersketch.__all__),
            [
                "CountBounds",
                "EulerSketch",
                "IncompatibleSketchesError",
                "LadderEulerSketch",
                "MalformedSketchError",
                "MannWhitneyResult",
                "NotOnLadderError",
                "QuantileWithBounds",
                "RankBounds",
                "ThresholdTestResult",
                "ValueWithBounds",
            ],
        )
        for name in eulersketch.__all__:
            self.assertEqual(getattr(eulersketch, name).__module__, "eulersketch")
        self.assertRegex(eulersketch.__version__, r"^\d+\.\d+\.\d+")

    def test_subclasses_keep_their_class(self):
        class Latencies(LadderEulerSketch):
            __slots__ = ()

        sketch = Latencies(accuracy_level=6)
        sketch.add(1.0)
        self.assertIs(type(sketch.copy()), Latencies)
        self.assertIs(type(Latencies.from_bytes(sketch.to_bytes())), Latencies)


if __name__ == "__main__":
    unittest.main()
