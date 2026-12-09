"""Checks the compiled classes against the pure Python ones, which define the API.

The same random calls go to a pure sketch and a compiled one. Whatever a call does, it must do
in both: return the same value, bit for bit when it is a float, or raise the same error with
the same message. The public names, signatures and docstrings must match as well.

The numbers themselves are pinned by the conformance suite, which ``python/tests`` runs
against whichever implementation is installed. Standard library only.

Set ``EULERSKETCH_MATCH_ROUNDS`` to change the number of random rounds.
"""

import copy
import inspect
import os
import pickle
import random
import struct
import subprocess
import sys
import unittest
from decimal import Decimal
from fractions import Fraction

_HERE = os.path.dirname(os.path.abspath(__file__))

try:
    import eulersketch
except ImportError:  # running from a checkout without installing the pure package
    sys.path.insert(0, os.path.join(_HERE, "..", "..", "python", "src"))
    import eulersketch

import _eulersketch_native as native
from eulersketch import _convert, _fdlibm
from eulersketch import _sketch as pure

ROUNDS = int(os.environ.get("EULERSKETCH_MATCH_ROUNDS", "300"))

PAIRS = (
    (pure.EulerSketch, native.EulerSketch),
    (pure.LadderEulerSketch, native.LadderEulerSketch),
)


class Index:
    """A whole number that is not an int, as a NumPy integer is."""

    def __init__(self, value):
        self.value = value

    def __index__(self):
        return self.value

    def __repr__(self):
        return f"Index({self.value})"


class Celsius(float):
    pass


def bits(value):
    """A result in a form that compares floats by their 64 bits and tells 0.0 from -0.0."""
    if isinstance(value, float):
        return ("float", struct.pack(">d", value).hex())
    if isinstance(value, (list, tuple)):
        return [bits(item) for item in value]
    return value


def outcome(call):
    """What a call did: its result, or the class and message of the error it raised."""
    try:
        return ("returned", bits(call()))
    except Exception as error:  # noqa: BLE001 - every error is compared
        # The one message that differs: the Rust port reports a full zero count as a full
        # bucket, which the pure package names separately.
        message = str(error).replace("the zero count would", "a bucket count would")
        return ("raised", type(error).__name__, message, getattr(error, "reason", None))


def random_double(rng):
    choice = rng.randrange(10)
    if choice == 0:
        return rng.choice(
            [0.0, -0.0, float("nan"), float("inf"), float("-inf"), 5e-324, -5e-324]
            + [2.2250738585072014e-308, 1.7976931348623157e308, -1.7976931348623157e308]
            + [2.2250738585072014e-308 * 1.0000001, 1.0, -1.0]
        )
    if choice < 4:
        return struct.unpack(">d", struct.pack(">Q", rng.getrandbits(64)))[0]
    if choice < 7:
        return rng.uniform(-1000.0, 1000.0)
    return rng.lognormvariate(0.0, 3.0)


def random_whole(rng):
    choice = rng.randrange(8)
    if choice == 0:
        return rng.choice([0, 1, -1, 2**53, 2**53 + 1, 2**63 - 1, -(2**63), 2**63, 2**64])
    if choice == 1:
        return rng.choice([2**1023, 2**1024 - 1, 2**1024, -(2**1024), 10**308, 10**309, 10**400])
    if choice == 2:
        # Near the top of the double range, where rounding decides between a double and none.
        return (2**1024 - 2**970) + rng.randrange(-(2**971), 2**971)
    sign = rng.choice([1, -1])
    return sign * rng.getrandbits(rng.choice([8, 31, 53, 54, 62, 64, 65, 100, 128, 300, 1024]))


def random_decimal(rng):
    choice = rng.randrange(12)
    if choice == 0:
        return Decimal(rng.choice(["NaN", "sNaN", "-NaN", "Infinity", "-Infinity", "NaN123"]))
    if choice == 1:
        return Decimal(rng.choice(["0", "-0", "0E+400", "0E-400", "1E-400", "-1E-400"]))
    if choice == 2:
        return Decimal(rng.choice(["1E+400", "-1E+400", "1E+999999999", "-1E-999999999"]))
    if choice == 3:
        # A double written out exactly, and a tie half way to its neighbour.
        d = abs(random_double(rng))
        if d != d or d in (float("inf"), 0.0):
            d = 1.5
        exact = Decimal(d)
        return exact if rng.randrange(2) else (exact + Decimal(_fdlibm.from_bits(_fdlibm.to_bits(d) + 1))) / 2
    digits = "".join(rng.choice("0123456789") for _ in range(rng.choice([1, 3, 9, 17, 18, 38, 39, 60])))
    sign = rng.choice(["", "-"])
    return Decimal(f"{sign}{digits}E{rng.randrange(-340, 320)}")


BAD_VALUES = (True, False, None, "1.5", b"1", Fraction(1, 3), 1 + 0j, [1.0], object, Index("x"))


def random_value(rng):
    choice = rng.randrange(20)
    if choice == 0:
        return rng.choice(BAD_VALUES)
    if choice == 1:
        return Index(random_whole(rng))
    if choice == 2:
        return Celsius(random_double(rng))
    if choice < 9:
        return random_whole(rng)
    if choice < 13:
        return random_decimal(rng)
    return random_double(rng)


def random_count(rng):
    choice = rng.randrange(12)
    if choice < 6:
        return 1 + rng.randrange(1000)
    return rng.choice(
        [0, 1, -1, -(2**70), 2**56 - 1, 2**56, 2**63 - 1, 2**63, 2**64, 2**70, True, None, 1.5]
        + ["2", Index(3), Index(-3), Index(1.5), Decimal(2)]
    )


def random_q(rng):
    choice = rng.randrange(10)
    if choice == 0:
        return rng.choice(
            [-0.1, 1.0000001, float("nan"), float("inf"), 2, -1, 10**400, -(10**400), "0.5", None]
            + [True, [0.5], 0, 1, -0.0, Decimal("0.5"), Fraction(1, 2), Decimal("NaN"), 1 + 0j]
        )
    return rng.choice([0.0, 1.0, 0.5, rng.random(), rng.random()])


def random_threshold(rng):
    choice = rng.randrange(12)
    if choice == 0:
        return rng.choice([float("nan"), "1.5", None, True, [1.0], 10**400, -(10**400), 1 + 0j])
    if choice == 1:
        return rng.choice([float("inf"), float("-inf"), 0, 0.0, -0.0, 1, Decimal("2.5"), Fraction(1, 3)])
    return random_double(rng)


def random_factor(rng):
    if rng.randrange(4) == 0:
        return 1 + rng.randrange(32768)
    return 1 << rng.randrange(16)


def damaged(rng, data: bytes) -> bytes:
    out = bytearray(data)
    for _ in range(1 + rng.randrange(3)):
        choice = rng.randrange(4)
        if choice == 0 and out:
            out[rng.randrange(len(out))] ^= 1 << rng.randrange(8)
        elif choice == 1:
            out.insert(rng.randrange(len(out) + 1), rng.randrange(256))
        elif choice == 2 and out:
            del out[rng.randrange(len(out))]
        else:
            del out[rng.randrange(len(out) + 1) :]
    return bytes(out)


class MatchTest(unittest.TestCase):
    def same(self, pure_call, native_call, what):
        expected = outcome(pure_call)
        self.assertEqual(outcome(native_call), expected, what)
        return expected

    def same_sketches(self, a, b, what):
        """A pure sketch and a compiled one in the same state, by everything they report."""
        self.assertEqual(b.to_bytes(), a.to_bytes(), what)
        self.assertEqual(b.count, a.count, what)
        self.assertIs(type(b.count), int)
        self.assertEqual(b.is_empty, a.is_empty, what)
        self.assertEqual(b.scaling_factor, a.scaling_factor, what)
        self.assertEqual(b.accuracy_level, a.accuracy_level, what)
        self.assertEqual(bits(b.relative_accuracy), bits(a.relative_accuracy), what)
        self.assertEqual(repr(b), repr(a), what)
        self.assertEqual(b.to_text(), a.to_text(), what)
        self.assertEqual(bytes(b), bytes(a), what)

    def new_calls(self, rng, a, b, where):
        """One random call of the bounds, sums, subtraction or the two-sample tests."""
        choice = rng.randrange(8)
        if choice == 0:
            value = random_threshold(rng)
            self.same(lambda: a.rank_bounds(value), lambda: b.rank_bounds(value), f"{where}: rank_bounds({value!r})")
        elif choice == 1:
            low, high = random_threshold(rng), random_threshold(rng)
            if rng.randrange(3) and isinstance(low, float) and isinstance(high, float) and low > high:
                low, high = high, low
            self.same(
                lambda: a.count_between_bounds(low, high),
                lambda: b.count_between_bounds(low, high),
                f"{where}: count_between_bounds({low!r}, {high!r})",
            )
        elif choice == 2:
            q = random_q(rng)
            self.same(
                lambda: a.quantile_with_bounds(q),
                lambda: b.quantile_with_bounds(q),
                f"{where}: quantile_with_bounds({q!r})",
            )
        elif choice == 3:
            for name in ("sum", "mean", "sum_with_bounds", "mean_with_bounds"):
                got = self.same(lambda: getattr(a, name)(), lambda: getattr(b, name)(), f"{where}: {name}()")
                if got[0] == "returned" and "bounds" in name and b.count:
                    self.assertIs(type(getattr(b, name)()), eulersketch.ValueWithBounds)
        else:
            # Another sketch: often a part of this one, so that a subtraction succeeds.
            other_m = random_factor(rng) if rng.randrange(4) == 0 else 1 << rng.randrange(16)
            other_a = pure.EulerSketch(scaling_factor=other_m)
            other_b = native.EulerSketch(scaling_factor=other_m)
            for _ in range(rng.randrange(12)):
                value = random_double(rng)
                count = rng.choice([1, 1, 1, 7, 2**40])
                self.same(lambda: other_a.add(value, count), lambda: other_b.add(value, count), where)
            if rng.randrange(2):
                self.same(lambda: a.merge(other_a), lambda: b.merge(other_b), f"{where}: merge first")
            others = rng.choice([(other_a, other_b), (a, b), (None, None), (1.5, 1.5)])
            if choice == 4:
                self.same(lambda: a.subtract(others[0]), lambda: b.subtract(others[1]), f"{where}: subtract")
                back_a, back_b = other_a.copy(), other_b.copy()
                self.same(lambda: back_a.subtract(a), lambda: back_b.subtract(b), f"{where}: subtract back")
                self.same_sketches(back_a, back_b, where)
            elif choice < 7:
                self.same(lambda: a.mann_whitney(others[0]), lambda: b.mann_whitney(others[1]), f"{where}: mann_whitney")
                self.same(lambda: other_a.mann_whitney(a), lambda: other_b.mann_whitney(b), f"{where}: mann_whitney back")
            else:
                threshold = random_threshold(rng)
                self.same(
                    lambda: a.threshold_test(others[0], threshold),
                    lambda: b.threshold_test(others[1], threshold),
                    f"{where}: threshold_test({threshold!r})",
                )
                self.same(
                    lambda: other_a.threshold_test(a, threshold),
                    lambda: other_b.threshold_test(b, threshold),
                    f"{where}: threshold_test back({threshold!r})",
                )

    def test_results_are_the_same_classes(self):
        a, b = native.EulerSketch(), native.EulerSketch()
        a.add_many([1.0, 2.0, 3.0])
        b.add_many([2.0, 5.0])
        self.assertIs(type(a.rank_bounds(2.0)), eulersketch.RankBounds)
        counts = a.count_between_bounds(1.5, 9)
        self.assertIs(type(counts), eulersketch.CountBounds)
        self.assertEqual([type(c) for c in counts], [int, int])
        self.assertIs(type(a.quantile_with_bounds(0.5)), eulersketch.QuantileWithBounds)
        self.assertIs(type(a.sum_with_bounds()), eulersketch.ValueWithBounds)
        self.assertIs(type(a.mean_with_bounds()), eulersketch.ValueWithBounds)
        self.assertIs(type(a.mann_whitney(b)), eulersketch.MannWhitneyResult)
        self.assertIs(type(a.threshold_test(b, 2.5)), eulersketch.ThresholdTestResult)

    def test_random_calls(self):
        seed = int(os.environ.get("EULERSKETCH_MATCH_SEED", "20261207"))
        rng = random.Random(seed)
        for round_number in range(ROUNDS):
            what = f"seed {seed}, round {round_number}"
            ladder = rng.randrange(2) == 0
            if ladder:
                level = 1 + rng.randrange(16)
                a = pure.LadderEulerSketch(accuracy_level=level)
                b = native.LadderEulerSketch(accuracy_level=level)
            else:
                m = random_factor(rng)
                a = pure.EulerSketch(scaling_factor=m)
                b = native.EulerSketch(scaling_factor=m)
            for step in range(rng.randrange(60)):
                where = f"{what}, step {step}"
                choice = rng.randrange(16)
                if choice >= 12:
                    self.new_calls(rng, a, b, where)
                elif choice < 4:
                    value = random_value(rng)
                    self.same(lambda: a.add(value), lambda: b.add(value), f"{where}: add({value!r})")
                elif choice < 6:
                    value, count = random_value(rng), random_count(rng)
                    named = rng.randrange(2) == 0
                    self.same(
                        lambda: a.add(value, count=count) if named else a.add(value, count),
                        lambda: b.add(value, count=count) if named else b.add(value, count),
                        f"{where}: add({value!r}, {count!r})",
                    )
                elif choice < 8:
                    values = [random_value(rng) for _ in range(rng.randrange(30))]
                    shape = rng.choice([list, tuple, iter])
                    self.same(
                        lambda: a.add_many(shape(values)),
                        lambda: b.add_many(shape(values)),
                        f"{where}: add_many({values!r})",
                    )
                elif choice < 10:
                    other_m = random_factor(rng) if rng.randrange(3) == 0 else 1 << rng.randrange(16)
                    other_a = pure.EulerSketch(scaling_factor=other_m)
                    other_b = native.EulerSketch(scaling_factor=other_m)
                    for _ in range(rng.randrange(20)):
                        value = random_double(rng)
                        count = rng.choice([1, 1, 1, 7, 2**55, 2**56 - 1])
                        self.same(lambda: other_a.add(value, count), lambda: other_b.add(value, count), where)
                    self.same(lambda: a.merge(other_a), lambda: b.merge(other_b), f"{where}: merge m={other_m}")
                    # The other direction, on copies.
                    back_a, back_b = other_a.copy(), other_b.copy()
                    self.same(lambda: back_a.merge(a), lambda: back_b.merge(b), f"{where}: merge back")
                    self.same_sketches(back_a, back_b, where)
                elif choice == 10:
                    self.same(lambda: a.merge(a), lambda: b.merge(b), f"{where}: merge self")
                else:
                    q = random_q(rng)
                    self.same(lambda: a.quantile(q), lambda: b.quantile(q), f"{where}: quantile({q!r})")
                    qs = [random_q(rng) for _ in range(rng.randrange(6))]
                    self.same(lambda: a.quantiles(qs), lambda: b.quantiles(iter(qs)), f"{where}: quantiles({qs!r})")
                self.same_sketches(a, b, where)

            # Bytes and text, sound and damaged, through both classes of each implementation.
            data = a.to_bytes()
            for pure_class, native_class in PAIRS:
                for sample in (data, bytearray(data), memoryview(data), damaged(rng, data), a.to_text(), None):
                    got = self.same(
                        lambda: pure_class.from_bytes(sample).to_bytes(),
                        lambda: native_class.from_bytes(sample).to_bytes(),
                        f"{what}: from_bytes({sample!r})",
                    )
                text = a.to_text()
                cut = rng.randrange(len(text) + 1)
                for sample in (text, " " + text[:cut] + "\r\n" + text[cut:], text[:cut] + "-" + text[cut:], text[:-1], data, "\ud800"):
                    self.same(
                        lambda: pure_class.from_text(sample).to_bytes(),
                        lambda: native_class.from_text(sample).to_bytes(),
                        f"{what}: from_text({sample!r})",
                    )

    def test_conversions_bit_for_bit(self):
        rng = random.Random(7)
        for _ in range(ROUNDS * 100):
            value = random_value(rng)
            self.same(lambda: _convert.to_double(value), lambda: native._to_double(value), repr(value))

    def test_math_bit_for_bit(self):
        rng = random.Random(11)
        for _ in range(ROUNDS * 100):
            x = random_double(rng)
            self.assertEqual(bits(native._log(x)), bits(_fdlibm.log(x)), x.hex())
            self.assertEqual(bits(native._exp(x)), bits(_fdlibm.exp(x)), x.hex())
            x = abs(x) if rng.randrange(2) else rng.uniform(0.0, 30.0)
            if x == x and x != float("inf"):
                self.assertEqual(bits(native._erfc(x)), bits(_fdlibm.erfc(x)), x.hex())

    def test_choosing(self):
        rng = random.Random(13)
        accuracies = [0.01, 0.001, 0.0, 1.0, -0.01, float("nan"), 1e-9, float("inf"), "0.01", None, True]
        accuracies += [1, Decimal("0.01"), Fraction(1, 100), 10**400, 4.9e-6, 4.76837158203e-06]
        accuracies += [pure.LadderEulerSketch.accuracy_of_level(level) for level in range(1, 17)]
        accuracies += [rng.random() ** 4 for _ in range(200)]
        for accuracy in accuracies:
            what = repr(accuracy)
            self.same(
                lambda: pure.EulerSketch.scaling_factor_for(accuracy),
                lambda: native.EulerSketch.scaling_factor_for(accuracy),
                what,
            )
            self.same(
                lambda: pure.LadderEulerSketch.accuracy_level_for(accuracy),
                lambda: native.LadderEulerSketch.accuracy_level_for(accuracy),
                what,
            )
            for pure_class, native_class in PAIRS:
                self.same(
                    lambda: repr(pure_class.for_accuracy(accuracy)),
                    lambda: repr(native_class.for_accuracy(accuracy)),
                    what,
                )
        levels = list(range(-2, 20)) + [32768, 2**64, -(2**64), 5.0, "5", None, True, Decimal(5), Index(5), Index(0)]
        for level in levels:
            what = repr(level)
            for name in ("scaling_factor_of_level", "accuracy_of_level"):
                self.same(
                    lambda: getattr(pure.LadderEulerSketch, name)(level),
                    lambda: getattr(native.LadderEulerSketch, name)(level),
                    what,
                )
            self.same(
                lambda: repr(pure.LadderEulerSketch(accuracy_level=level)),
                lambda: repr(native.LadderEulerSketch(accuracy_level=level)),
                what,
            )
            self.same(
                lambda: repr(pure.EulerSketch(scaling_factor=level)),
                lambda: repr(native.EulerSketch(scaling_factor=level)),
                what,
            )

    def test_the_same_public_names(self):
        for pure_class, native_class in PAIRS:
            public = lambda cls: sorted(name for name in dir(cls) if not name.startswith("_"))  # noqa: E731
            self.assertEqual(public(native_class), public(pure_class))
            self.assertEqual(native_class.__name__, pure_class.__name__)
            self.assertEqual(native_class.__qualname__, pure_class.__qualname__)
            self.assertEqual(native_class.__module__, pure_class.__module__)
            for name in public(pure_class):
                ours, theirs = getattr(native_class, name), getattr(pure_class, name)
                if isinstance(theirs, int):
                    self.assertEqual(ours, theirs, name)  # a constant such as MAX_ACCURACY_LEVEL
                    continue
                self.assertEqual(
                    inspect.getdoc(ours), inspect.getdoc(theirs), f"{pure_class.__name__}.{name}"
                )
                if callable(theirs):
                    # The same parameters, by name, kind and default. Annotations are the pure
                    # package's alone: type checkers read them from its source.
                    # A compiled method's self is positional-only, which no call can tell.
                    plain = lambda function: [  # noqa: E731
                        (p.name, p.kind, p.default)
                        for p in inspect.signature(function).parameters.values()
                        if p.name != "self"
                    ]
                    self.assertEqual(plain(ours), plain(theirs), f"{pure_class.__name__}.{name}")
            try:
                ours = inspect.signature(native_class)
            except ValueError:
                continue  # before Python 3.10, a compiled class cannot carry a signature
            self.assertEqual(
                [(p.name, p.kind, p.default) for p in ours.parameters.values()],
                [(p.name, p.kind, p.default) for p in inspect.signature(pure_class).parameters.values()],
            )
        self.assertTrue(issubclass(native.LadderEulerSketch, native.EulerSketch))

    def test_pickles_cross_between_the_two(self):
        # Both pickle as a call of eulersketch.<class>.from_bytes on the shared bytes, so a
        # pickle written with one implementation is read with the other. The pure pickles are
        # written by another interpreter, in which the compiled classes are switched off.
        script = (
            "import pickle, sys, eulersketch\n"
            "assert eulersketch.IMPLEMENTATION == 'pure'\n"
            "for name in ('EulerSketch', 'LadderEulerSketch'):\n"
            "    sketch = getattr(eulersketch, name)()\n"
            "    sketch.add_many([1.0, 2.5, -3.0, 0.0])\n"
            "    for protocol in range(pickle.HIGHEST_PROTOCOL + 1):\n"
            "        print(pickle.dumps(sketch, protocol).hex())\n"
        )
        environment = dict(os.environ, EULERSKETCH_PURE_PYTHON="1")
        environment["PYTHONPATH"] = os.pathsep.join(sys.path)
        written = subprocess.run(
            [sys.executable, "-c", script], env=environment, check=True, capture_output=True, text=True
        ).stdout.split()
        for _, native_class in PAIRS:
            sketch = native_class()
            sketch.add_many([1.0, 2.5, -3.0, 0.0])
            for protocol in range(pickle.HIGHEST_PROTOCOL + 1):
                pure_pickle = bytes.fromhex(written.pop(0))
                if eulersketch.IMPLEMENTATION == "native":
                    self.assertEqual(pickle.dumps(sketch, protocol), pure_pickle)
                    again = pickle.loads(pure_pickle)
                    self.assertIs(type(again), native_class)
                    self.assertEqual(again, sketch)
            for duplicate in (sketch.copy(), copy.copy(sketch), copy.deepcopy(sketch)):
                self.assertIs(type(duplicate), native_class)
                self.assertEqual(duplicate, sketch)
        self.assertEqual(written, [])

    def test_subclasses_keep_their_class(self):
        for base in (native.EulerSketch, native.LadderEulerSketch):

            class Named(base):
                pass

            sketch = Named()
            sketch.add(1.0)
            sketch.label = "latency"  # a subclass without __slots__ has a __dict__, as in Python
            self.assertIs(type(sketch.copy()), Named)
            self.assertIs(type(Named.from_bytes(sketch.to_bytes())), Named)
            self.assertIs(type(Named.from_text(sketch.to_text())), Named)
            self.assertIs(type(Named.for_accuracy(0.01)), Named)
            self.assertEqual(repr(sketch)[:6], "Named(")

    def test_the_two_do_not_mix(self):
        a, b = pure.EulerSketch(), native.EulerSketch()
        self.assertNotEqual(a, b)
        with self.assertRaises(TypeError):
            b.merge(a)
        with self.assertRaises(TypeError):
            a.merge(b)

    def test_a_sketch_may_be_used_while_it_is_being_filled(self):
        # The iterator behind add_many, and an __index__, may read the sketch they feed.
        for cls in (pure.LadderEulerSketch, native.LadderEulerSketch):
            sketch = cls()
            seen = []

            def values():
                for value in (1.0, 2.0, 3.0):
                    seen.append(sketch.count)
                    yield value

            sketch.add_many(values())
            self.assertEqual(seen, [0, 1, 2])

            class Curious:
                def __index__(self):
                    sketch.add(9.0)
                    return 2

            sketch.add(5.0, count=Curious())
            self.assertEqual(sketch.count, 6)


if __name__ == "__main__":
    unittest.main()
