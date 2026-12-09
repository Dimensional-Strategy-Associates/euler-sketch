"""The two sketch classes: ``EulerSketch``, which takes a scaling factor, and
``LadderEulerSketch``, which takes an accuracy level."""

import math
import operator

from . import _codec, _exact, _text
from ._convert import integer_to_double, to_double
from ._errors import IncompatibleSketchesError, NotOnLadderError
from ._fdlibm import erfc, exp, log
from ._results import (
    CountBounds,
    MannWhitneyResult,
    QuantileWithBounds,
    RankBounds,
    ThresholdTestResult,
    ValueWithBounds,
)

_MAX_BUCKET_COUNT = _codec.MAX_BUCKET_COUNT
_MAX_TOTAL_COUNT = _codec.MAX_TOTAL_COUNT

_INFINITY = float("inf")
#: The smallest normal double, 2^-1022.
_MIN_NORMAL = 2.2250738585072014e-308
#: The largest finite double.
_MAX_DOUBLE = 1.7976931348623157e308


def _whole_number(value, name: str) -> int:
    """``value`` as an ``int``. Refuses bool, float and anything else that is not whole."""
    if isinstance(value, bool):
        raise TypeError(f"{name} must be a whole number, not bool")
    try:
        return operator.index(value)
    except TypeError:
        raise TypeError(
            f"{name} must be a whole number, not {type(value).__name__}"
        ) from None


def _real_number(value, name: str) -> float:
    """``value`` as a ``float``. Refuses bool, text and anything else that is not a number."""
    if type(value) is float:
        return value
    if isinstance(value, bool) or not hasattr(type(value), "__float__"):
        raise TypeError(f"{name} must be a number, not {type(value).__name__}")
    try:
        return float(value)
    except OverflowError:
        return _INFINITY if value > 0 else -_INFINITY


def _accuracy_of(scaling_factor: int) -> float:
    """alpha(m): the accuracy a sketch with scaling factor m reports, by the exact steps."""
    gamma = exp(1.0 / (scaling_factor * 3.125))
    return (gamma - 1.0) / (gamma + 1.0)


def _index_range(scaling_factor: int):
    """lo and hi: the lowest and highest valid bucket index for a scaling factor."""
    s = scaling_factor * 3.125
    return math.floor(log(_MIN_NORMAL) * s), math.floor(log(_MAX_DOUBLE) * s)


def _count_as_double(count: int) -> float:
    """A count as the nearest double, which is exact up to 2^53."""
    return integer_to_double(count)


def _folded(store: dict, k: int) -> dict:
    """A new store with every bucket j moved to floor(j / k), rounding toward minus infinity."""
    out = {}
    for index, count in store.items():
        folded = index // k  # Python's // already rounds toward minus infinity
        total = out.get(folded, 0) + count
        if total > _MAX_BUCKET_COUNT:
            raise OverflowError("a bucket count would reach 2^56")
        out[folded] = total
    return out


def _check_add_all(target: dict, other: dict) -> None:
    for index, count in other.items():
        if count > _MAX_BUCKET_COUNT - target.get(index, 0):
            raise OverflowError("a bucket count would reach 2^56")


def _add_all(target: dict, other: dict) -> None:
    for index, count in other.items():
        target[index] = target.get(index, 0) + count


def _difference(a: dict, b: dict) -> dict:
    """A new store holding a's counts minus b's, without the buckets that reach 0."""
    for index, count in b.items():
        if count > a.get(index, 0):
            raise ValueError("cannot subtract: a count would go below zero")
    out = {}
    for index, count in a.items():
        left = count - b.get(index, 0)
        if left > 0:
            out[index] = left
    return out


def _rank_bounds(before: int, at: int, total: int) -> RankBounds:
    return RankBounds(
        _exact.ratio(before, total, 0, _exact.DOWN),
        _exact.ratio(before + at, total, 0, _exact.UP),
    )


def _p_value(numerator: int, denominator: int) -> float:
    """p = erfc(sqrt(z^2 / 2)), with z^2 the exact ratio rounded once to the nearest double."""
    z_squared = _exact.ratio(numerator, denominator, 0, _exact.NEAREST)
    h = z_squared / 2.0
    x = math.sqrt(h)
    return erfc(x)


#: The margin by which a bucket's computed edges are moved outward: 2^-36.
_BOUND_MARGIN = 1.0 / (1 << 36)

# Where a value sits on the quantile walk: a pair (part, key) that sorts in the walk's order.
# The parts are -2 for minus infinity, -1 for the negative store (keyed by the index negated,
# because the walk runs from the highest index down), 0 for the zero count, 1 for the positive
# store and 2 for plus infinity.
_BEFORE_ALL = (-2, 0)
_ZERO = (0, 0)
_AFTER_ALL = (2, 0)


class EulerSketch:
    """EulerSketch v1: a relative-error quantile sketch with exact merges and one canonical
    byte format. This is the general class, which accepts any whole scaling factor m from 1 to
    32,768. ``LadderEulerSketch`` is the class most users want, and takes an accuracy level
    instead.

    Three terms describe one thing, a sketch's maximum relative error (see "Accuracy
    vocabulary" in docs/SPEC.md). The *scaling factor* m is what the bytes store and what this
    class takes. The *accuracy* is the error itself as a number, such as 0.01. The *accuracy
    level* is a whole number from 1 to 16 that names the ladder of factors that are powers of
    two: level L means m = 2^(L - 1), and level 5 is m = 16, about 1%.

    ``scaling_factor`` must be given by name. It is not an accuracy level; to create a sketch
    from a level, use ``LadderEulerSketch(accuracy_level=...)``.

    The arithmetic in this class follows the "Exact steps (normative)" of docs/SPEC.md and must
    not be rearranged: every implementation has to agree bit for bit. Logarithms and
    exponentials come from the package's own port of fdlibm, never from the ``math`` module.

    A sketch is not safe to change from several threads at once.
    """

    #: The smallest scaling factor, 1 (about 16%).
    MIN_SCALING_FACTOR = 1
    #: The largest scaling factor, 32,768 (about 0.0005%).
    MAX_SCALING_FACTOR = 32768
    #: m = 16, about 1% relative accuracy.
    DEFAULT_SCALING_FACTOR = 16

    __slots__ = (
        "_m",
        "_s",
        "_gamma",
        "_zero_threshold",
        "_c",
        "_zero_count",
        "_positive",
        "_negative",
        "_total",
    )

    def __init__(self, *, scaling_factor: int = DEFAULT_SCALING_FACTOR) -> None:
        m = _whole_number(scaling_factor, "scaling_factor")
        if not self.MIN_SCALING_FACTOR <= m <= self.MAX_SCALING_FACTOR:
            raise ValueError(f"scaling_factor must be from 1 to 32768, got {m}")
        self._set_scaling_factor(m)
        self._zero_count = 0
        self._positive = {}  # bucket index -> count, non-empty buckets only
        self._negative = {}  # the same for negative values, keyed on the magnitude's index
        self._total = 0

    @classmethod
    def _with_scaling_factor(cls, m: int) -> "EulerSketch":
        """An empty sketch of this class with factor m, which must already be valid for it."""
        sketch = cls.__new__(cls)
        EulerSketch.__init__(sketch, scaling_factor=m)
        return sketch

    def _set_scaling_factor(self, m: int) -> None:
        """Sets m and everything derived from it, by the spec's exact steps."""
        self._m = m
        self._s = m * 3.125
        self._gamma = exp(1.0 / self._s)
        self._zero_threshold = self._gamma * _MIN_NORMAL
        self._c = (2.0 * self._gamma) / (self._gamma + 1.0)

    # ------------------------------------------------------------ choosing a factor

    @staticmethod
    def scaling_factor_for(relative_accuracy: float) -> int:
        """The smallest scaling factor m from 1 to 32,768 whose own accuracy is at most
        ``relative_accuracy``, so the accuracy a sketch reports maps back to its own factor.

        Raises ``ValueError`` if the accuracy is NaN, 0 or less, 1 or more, or finer than the
        finest sketch allowed. The request is never clamped.
        """
        a = _real_number(relative_accuracy, "relative_accuracy")
        # Written so that NaN fails both tests.
        if not (0.0 < a < 1.0) or not (_accuracy_of(EulerSketch.MAX_SCALING_FACTOR) <= a):
            raise ValueError(
                "relative accuracy must be above 0, below 1 and no finer than the finest "
                f"sketch allowed (about 0.0000049), got {a!r}"
            )
        # The accuracy falls strictly as m grows, so a binary search finds the smallest m.
        lo = EulerSketch.MIN_SCALING_FACTOR  # the answer is in lo..hi
        hi = EulerSketch.MAX_SCALING_FACTOR
        while lo < hi:
            mid = (lo + hi) // 2
            if _accuracy_of(mid) <= a:
                hi = mid
            else:
                lo = mid + 1
        return lo

    @classmethod
    def for_accuracy(cls, relative_accuracy: float) -> "EulerSketch":
        """An empty sketch with the smallest m that is at least as accurate as requested."""
        return cls(scaling_factor=cls.scaling_factor_for(relative_accuracy))

    # ------------------------------------------------------------ settings and size

    @property
    def scaling_factor(self) -> int:
        """The scaling factor m. A merge with a coarser sketch lowers it."""
        return self._m

    @property
    def relative_accuracy(self) -> float:
        """The relative accuracy (gamma - 1) / (gamma + 1), such as 0.0099997 at level 5."""
        return (self._gamma - 1.0) / (self._gamma + 1.0)

    @property
    def accuracy_level(self):
        """The accuracy level, 1 to 16, when the scaling factor is a power of two: level L
        means m = 2^(L - 1). ``None`` for any other factor, which has no level."""
        m = self._m
        return m.bit_length() if m & (m - 1) == 0 else None

    @property
    def count(self) -> int:
        """The total number of values counted. It never exceeds 2^63 - 1."""
        return self._total

    @property
    def is_empty(self) -> bool:
        """Whether the sketch holds no values."""
        return self._total == 0

    # ------------------------------------------------------------ adding

    def add(self, value, count: int = 1) -> None:
        """Adds a value, ``count`` times.

        ``value`` is a ``float``, a whole number (an ``int`` or an object with ``__index__``)
        or a ``decimal.Decimal``. Whole numbers and decimals count as the nearest double to
        their exact value, ties to even. NaN, infinities and numbers too large for a double
        are skipped. Any other type raises ``TypeError``.

        A ``count`` of 0 adds nothing, and a negative one raises ``ValueError``. Raises
        ``OverflowError``, leaving the sketch unchanged, if a bucket would reach 2^56 or the
        total would exceed 2^63 - 1.
        """
        if type(count) is not int or count != 1:
            count = _whole_number(count, "count")
            if count < 0:
                raise ValueError(f"count must not be negative, got {count}")
            if count == 0:
                to_double(value)  # still refuse a value of the wrong type
                return
        self._add_double(value if type(value) is float else to_double(value), count)

    def add_many(self, values) -> None:
        """Adds every value of an iterable, each as ``add`` would.

        If a value raises an error, the values before it stay added.
        """
        add_double = self._add_double
        for value in values:
            add_double(value if type(value) is float else to_double(value), 1)

    def _add_double(self, value: float, count: int) -> None:
        """The spec's steps for one value: skip, count as zero, or count in a bucket."""
        if value != value or value == _INFINITY or value == -_INFINITY:
            return  # NaN and infinities are never counted
        if count > _MAX_TOTAL_COUNT - self._total:
            raise OverflowError("the total count would exceed 2^63 - 1")
        magnitude = -value if value < 0.0 else value
        if magnitude <= self._zero_threshold:
            if count > _MAX_BUCKET_COUNT - self._zero_count:
                raise OverflowError("the zero count would reach 2^56")
            self._zero_count += count
        else:
            index = math.floor(log(magnitude) * self._s)  # one multiply, then floor
            store = self._positive if value > 0.0 else self._negative
            current = store.get(index, 0)
            if count > _MAX_BUCKET_COUNT - current:
                raise OverflowError("a bucket count would reach 2^56")
            store[index] = current + count
        self._total += count

    # ------------------------------------------------------------ merging and copying

    def merge(self, other: "EulerSketch") -> None:
        """Merges ``other`` into this sketch, in place. ``other`` is not changed.

        One scaling factor must be a whole multiple of the other. The result keeps the coarser
        (smaller) factor, so this sketch's factor drops when ``other`` is coarser.

        Raises ``IncompatibleSketchesError`` if neither factor divides the other, and
        ``OverflowError`` if a count would reach 2^56 or the total would exceed 2^63 - 1. On
        any error this sketch is left unchanged.
        """
        if not isinstance(other, EulerSketch):
            raise TypeError(f"can only merge another sketch, not {type(other).__name__}")
        if self._m % other._m != 0 and other._m % self._m != 0:
            raise IncompatibleSketchesError(
                f"cannot merge scaling factors {self._m} and {other._m}: "
                "neither divides the other"
            )
        if other._total > _MAX_TOTAL_COUNT - self._total:
            raise OverflowError("the total count would exceed 2^63 - 1")
        if other._zero_count > _MAX_BUCKET_COUNT - self._zero_count:
            raise OverflowError("the zero count would reach 2^56")
        target = min(self._m, other._m)

        # The other sketch's stores at the target factor, folded only when it is the finer one.
        other_positive, other_negative = other._positive, other._negative
        if other._m > target:
            k = other._m // target
            other_positive = _folded(other_positive, k)
            other_negative = _folded(other_negative, k)

        if self._m > target:
            # Fold into fresh stores, so a failure leaves this sketch untouched.
            k = self._m // target
            positive = _folded(self._positive, k)
            negative = _folded(self._negative, k)
            _check_add_all(positive, other_positive)
            _check_add_all(negative, other_negative)
            _add_all(positive, other_positive)
            _add_all(negative, other_negative)
            self._positive = positive
            self._negative = negative
            self._set_scaling_factor(target)
        else:
            # Adding in place: check everything first, for the same reason.
            _check_add_all(self._positive, other_positive)
            _check_add_all(self._negative, other_negative)
            _add_all(self._positive, other_positive)
            _add_all(self._negative, other_negative)
        # The two zero thresholds differ only below 1e-307, so the zero counts simply add.
        self._zero_count += other._zero_count
        self._total += other._total

    def copy(self) -> "EulerSketch":
        """An independent copy of this sketch."""
        out = type(self)._with_scaling_factor(self._m)
        out._zero_count = self._zero_count
        out._positive = dict(self._positive)
        out._negative = dict(self._negative)
        out._total = self._total
        return out

    # ------------------------------------------------------------ querying

    def _value(self, index: int) -> float:
        """The value reported for bucket i: exp(i / s) * c, or the largest finite double when
        that product overflows to infinity in the highest buckets."""
        v = exp(float(index) / self._s) * self._c
        return _MAX_DOUBLE if v == _INFINITY else v

    def _walk_order(self) -> list:
        """Every non-empty part as (sign, bucket index, count), in the order the spec walks
        them: the negative store from its highest index down, the zero count, then the positive
        store from its lowest index up."""
        negative, positive = self._negative, self._positive
        order = [(-1, index, negative[index]) for index in sorted(negative, reverse=True)]
        if self._zero_count > 0:
            order.append((0, 0, self._zero_count))
        order.extend((1, index, positive[index]) for index in sorted(positive))
        return order

    def _walk(self, order: list, q: float) -> float:
        """The spec's quantile steps 3 to 5 on a sketch that is not empty."""
        rank = q * _count_as_double(self._total - 1)
        running = 0
        for sign, index, count in order:
            running += count
            # The running total is compared as a double, which matters only above 2^53.
            if _count_as_double(running) > rank:
                break
        # If no running total exceeded the rank, which can happen only when the total is above
        # 2^53, the loop ends on the last bucket of the walk, as the spec requires.
        if sign == 0:
            return 0.0
        return self._value(index) if sign > 0 else -self._value(index)

    @staticmethod
    def _checked_quantile(q) -> float:
        q = _real_number(q, "q")
        if not 0.0 <= q <= 1.0:  # false for NaN too
            raise ValueError(f"quantile must be from 0 to 1, got {q!r}")
        return q

    def quantile(self, q: float):
        """The value at quantile q, such as 0.5 for the median, or ``None`` for a sketch with
        no values. The result is within the sketch's relative accuracy of the true quantile.

        Raises ``ValueError`` if q is NaN or outside 0 to 1, even for an empty sketch.
        """
        q = self._checked_quantile(q)
        if self._total == 0:
            return None
        return self._walk(self._walk_order(), q)

    def quantiles(self, qs) -> list:
        """The values at several quantiles, as a list in the order given.

        Every q is checked before any is answered, so one invalid q fails the whole call. An
        empty sketch gives ``None`` in every position.
        """
        checked = [self._checked_quantile(q) for q in qs]
        if self._total == 0:
            return [None] * len(checked)
        order = self._walk_order()
        return [self._walk(order, q) for q in checked]

    # ------------------------------------------------------------ bounds

    def _position(self, x: float):
        """The position of a value on the walk. ``x`` must not be NaN."""
        if x == -_INFINITY:
            return _BEFORE_ALL
        if x == _INFINITY:
            return _AFTER_ALL
        magnitude = -x if x < 0.0 else x
        if magnitude <= self._zero_threshold:
            return _ZERO
        index = math.floor(log(magnitude) * self._s)
        return (1, index) if x > 0.0 else (-1, -index)

    def _count_before(self, position) -> int:
        """B: the total of all counts before a position on the walk."""
        part, key = position
        if part == -2:
            return 0
        if part == 2:
            return self._total
        if part == -1:
            return sum(count for index, count in self._negative.items() if -index < key)
        before = sum(self._negative.values())
        if part == 0:
            return before
        before += self._zero_count
        return before + sum(count for index, count in self._positive.items() if index < key)

    def _count_at(self, position) -> int:
        """c: the count at a position on the walk."""
        part, key = position
        if part == -1:
            return self._negative.get(-key, 0)
        if part == 0:
            return self._zero_count
        if part == 1:
            return self._positive.get(key, 0)
        return 0

    def rank_bounds(self, value: float):
        """The certain range that holds the rank of ``value``, the fraction of this sketch's
        values at or below it, as a ``RankBounds(lower, upper)``. ``None`` for a sketch with no
        values. Minus infinity gives 0 and 0, and plus infinity gives 1 and 1.

        The bounds are certain, but nothing is promised about how far apart they are: the gap
        is the share of all values that fell in the value's own bucket.

        Raises ``ValueError`` if ``value`` is NaN, even for an empty sketch.
        """
        x = _real_number(value, "value")
        if x != x:
            raise ValueError("value must not be NaN")
        if self._total == 0:
            return None
        position = self._position(x)
        return _rank_bounds(self._count_before(position), self._count_at(position), self._total)

    def count_between_bounds(self, low: float, high: float) -> CountBounds:
        """The certain range that holds the number of values v with ``low < v <= high``, as a
        ``CountBounds(lower, upper)`` of whole numbers. Minus and plus infinity mean no limit on
        that side. An empty sketch gives 0 and 0.

        Raises ``ValueError`` if a threshold is NaN or ``low`` is above ``high``.
        """
        low = _real_number(low, "low")
        high = _real_number(high, "high")
        if low != low or high != high:
            raise ValueError("low and high must not be NaN")
        if low > high:
            raise ValueError(f"low must not be above high, got {low!r} and {high!r}")
        if low == high:
            return CountBounds(0, 0)
        low_position = self._position(low)
        high_position = self._position(high)
        at_low = self._count_at(low_position)
        if low_position == high_position:
            return CountBounds(0, at_low)
        between = self._count_before(high_position) - self._count_before(low_position) - at_low
        return CountBounds(between, between + at_low + self._count_at(high_position))

    def _lower_edge(self, index: int) -> float:
        """The lower value bound of positive bucket i: exp(i / s) * (1 - 2^-36)."""
        return exp(float(index) / self._s) * (1.0 - _BOUND_MARGIN)

    def _upper_edge(self, index: int) -> float:
        """The upper value bound of positive bucket i: exp((i + 1) / s) * (1 + 2^-36), or the
        largest finite double when that is infinite."""
        v = exp(float(index + 1) / self._s) * (1.0 + _BOUND_MARGIN)
        return _MAX_DOUBLE if v == _INFINITY else v

    def quantile_with_bounds(self, q: float):
        """The value at quantile q with the bounds on that value and on its rank, as a
        ``QuantileWithBounds(value, value_lower, value_upper, rank_lower, rank_upper)``, or
        ``None`` for a sketch with no values. The value is exactly what ``quantile`` returns.

        Raises ``ValueError`` if q is NaN or outside 0 to 1, even for an empty sketch.
        """
        q = self._checked_quantile(q)
        if self._total == 0:
            return None
        rank = q * _count_as_double(self._total - 1)
        running = 0
        for sign, index, count in self._walk_order():
            before = running
            running += count
            if _count_as_double(running) > rank:
                break
        # If no running total exceeded the rank, the loop ends on the last bucket of the walk.
        if sign > 0:
            value = self._value(index)
            value_lower = self._lower_edge(index)
            value_upper = self._upper_edge(index)
        elif sign < 0:
            value = -self._value(index)
            value_lower = -self._upper_edge(index)
            value_upper = -self._lower_edge(index)
        else:
            value = 0.0
            value_lower = -self._zero_threshold
            value_upper = self._zero_threshold
        ranks = _rank_bounds(before, count, self._total)
        return QuantileWithBounds(value, value_lower, value_upper, ranks.lower, ranks.upper)

    # ------------------------------------------------------------ sum and mean

    def _exact_sum(self, part: int) -> int:
        """The exact sum of count * value over every bucket, as a whole number of units of
        2^-1074. ``part`` is 0 for the reported values, -1 for the lower value bounds and 1 for
        the upper value bounds; the zero count adds nothing to the estimate, and -t or t per
        value to the bounds."""
        scaled = _exact.scaled
        total = 0
        for index, count in self._positive.items():
            if part == 0:
                v = self._value(index)
            else:
                v = self._lower_edge(index) if part < 0 else self._upper_edge(index)
            total += scaled(v) * count
        for index, count in self._negative.items():
            if part == 0:
                v = self._value(index)
            else:
                v = self._upper_edge(index) if part < 0 else self._lower_edge(index)
            total -= scaled(v) * count
        if part != 0:
            total += part * scaled(self._zero_threshold) * self._zero_count
        return total

    def sum(self):
        """The estimated sum of the values, or ``None`` for a sketch with no values: the exact
        sum of every bucket's count times the value reported for that bucket, rounded once to
        the nearest double. It is an estimate within the sketch's relative accuracy for values
        of one sign, not an exact total.

        Raises ``OverflowError`` if the sum is too large for a double.
        """
        if self._total == 0:
            return None
        result = _exact.ratio(self._exact_sum(0), 1, _exact.DOUBLE_SCALE, _exact.NEAREST)
        if result == _INFINITY or result == -_INFINITY:
            raise OverflowError("the sum is too large for a double")
        return result

    def mean(self):
        """The estimated mean of the values, or ``None`` for a sketch with no values: the exact
        sum of ``sum`` divided by the count, rounded once to the nearest double. It never
        overflows."""
        if self._total == 0:
            return None
        return _exact.ratio(self._exact_sum(0), self._total, _exact.DOUBLE_SCALE, _exact.NEAREST)

    def _value_with_bounds(self, divisor: int) -> ValueWithBounds:
        scale = _exact.DOUBLE_SCALE
        return ValueWithBounds(
            _exact.ratio(self._exact_sum(0), divisor, scale, _exact.NEAREST),
            _exact.ratio(self._exact_sum(-1), divisor, scale, _exact.DOWN),
            _exact.ratio(self._exact_sum(1), divisor, scale, _exact.UP),
        )

    def sum_with_bounds(self):
        """The estimated sum with a lower and an upper bound that always contain the true sum,
        as a ``ValueWithBounds(value, lower, upper)``, or ``None`` for a sketch with no values.

        Raises ``OverflowError`` if the sum or a bound is too large for a double.
        """
        if self._total == 0:
            return None
        result = self._value_with_bounds(1)
        if any(v == _INFINITY or v == -_INFINITY for v in result):
            raise OverflowError("the sum is too large for a double")
        return result

    def mean_with_bounds(self):
        """The estimated mean with a lower and an upper bound that always contain the true
        mean, as a ``ValueWithBounds(value, lower, upper)``, or ``None`` for a sketch with no
        values."""
        if self._total == 0:
            return None
        return self._value_with_bounds(self._total)

    # ------------------------------------------------------------ subtracting

    def subtract(self, other: "EulerSketch") -> None:
        """Removes ``other``'s counts from this sketch, in place: the inverse of ``merge``.
        ``other`` is not changed.

        One scaling factor must be a whole multiple of the other. The result keeps the coarser
        (smaller) factor, so this sketch's factor drops when ``other`` is coarser.

        The sketch holds counts, not values, so this cannot tell whether ``other`` was ever
        merged in: it succeeds whenever every count is large enough.

        Raises ``IncompatibleSketchesError`` if neither factor divides the other,
        ``OverflowError`` if folding the finer sketch would take a count to 2^56, and
        ``ValueError`` if a count would go below zero. On any error this sketch is left
        unchanged.
        """
        if not isinstance(other, EulerSketch):
            raise TypeError(f"can only subtract another sketch, not {type(other).__name__}")
        if self._m % other._m != 0 and other._m % self._m != 0:
            raise IncompatibleSketchesError(
                f"cannot subtract scaling factors {self._m} and {other._m}: "
                "neither divides the other"
            )
        target = min(self._m, other._m)
        # Both folds come before any count is compared, so a fold that fails is reported first.
        positive, negative = self._positive, self._negative
        if self._m > target:
            k = self._m // target
            positive = _folded(positive, k)
            negative = _folded(negative, k)
        other_positive, other_negative = other._positive, other._negative
        if other._m > target:
            k = other._m // target
            other_positive = _folded(other_positive, k)
            other_negative = _folded(other_negative, k)
        if other._zero_count > self._zero_count:
            raise ValueError("cannot subtract: a count would go below zero")
        positive = _difference(positive, other_positive)
        negative = _difference(negative, other_negative)
        zero_count = self._zero_count - other._zero_count
        total = self._total - other._total
        self._positive = positive
        self._negative = negative
        self._zero_count = zero_count
        self._total = total
        if self._m > target:
            self._set_scaling_factor(target)

    # ------------------------------------------------------------ two-sample tests

    def _common_factor(self, other) -> int:
        """The coarser of the two factors, which must divide one another."""
        if not isinstance(other, EulerSketch):
            raise TypeError(f"can only compare with another sketch, not {type(other).__name__}")
        if self._m % other._m != 0 and other._m % self._m != 0:
            raise IncompatibleSketchesError(
                f"cannot compare scaling factors {self._m} and {other._m}: "
                "neither divides the other"
            )
        return min(self._m, other._m)

    def _folded_to(self, target: int) -> "EulerSketch":
        """This sketch folded to a coarser factor that divides its own, or itself."""
        if self._m == target:
            return self
        out = EulerSketch(scaling_factor=target)
        k = self._m // target
        out._positive = _folded(self._positive, k)
        out._negative = _folded(self._negative, k)
        out._zero_count = self._zero_count
        out._total = self._total
        return out

    def _walk_counts(self) -> list:
        """The counts in the quantile walk's order, each with its position."""
        return [
            ((sign, -index if sign < 0 else index), count)
            for sign, index, count in self._walk_order()
        ]

    def mann_whitney(self, other: "EulerSketch"):
        """The Mann-Whitney test of this sketch, A, against ``other``, B: whether A's values
        tend to be larger. Returns a ``MannWhitneyResult(probability, probability_lower,
        probability_upper, p_value)``, or ``None`` if either sketch has no values.

        ``probability`` is the share of pairs, one value from each sketch, in which A's value
        is the larger, with a tie counted as half. A pair of values in one bucket counts as a
        tie, and the two bounds are what the share would be if every tie went one way.
        ``p_value`` is two-sided, and ``None`` when every value of both sketches is in one
        bucket. The finer sketch is folded to the coarser factor first; neither is changed.

        Raises ``IncompatibleSketchesError`` if neither scaling factor divides the other, and
        ``OverflowError`` if folding the finer sketch would take a count to 2^56.
        """
        target = self._common_factor(other)
        if self._total == 0 or other._total == 0:
            return None
        a, b = self._folded_to(target), other._folded_to(target)
        walk_a = a._walk_counts()
        walk_b = b._walk_counts()
        u_low = 0  # sum of a * cumB
        ties = 0  # T = sum of a * b
        e = 0  # E = sum of (a + b)^3 - (a + b)
        cum_b = 0
        i = j = 0
        while i < len(walk_a) or j < len(walk_b):
            if j >= len(walk_b) or (i < len(walk_a) and walk_a[i][0] <= walk_b[j][0]):
                position = walk_a[i][0]
            else:
                position = walk_b[j][0]
            count_a = count_b = 0
            if i < len(walk_a) and walk_a[i][0] == position:
                count_a = walk_a[i][1]
                i += 1
            if j < len(walk_b) and walk_b[j][0] == position:
                count_b = walk_b[j][1]
                j += 1
            u_low += count_a * cum_b
            ties += count_a * count_b
            both = count_a + count_b
            e += both**3 - both
            cum_b += count_b

        n_a, n_b = a._total, b._total
        n = n_a + n_b
        pairs = n_a * n_b
        twice = 2 * u_low + ties
        probability = _exact.ratio(twice, 2 * pairs, 0, _exact.NEAREST)
        lower = _exact.ratio(u_low, pairs, 0, _exact.DOWN)
        upper = _exact.ratio(u_low + ties, pairs, 0, _exact.UP)
        spread = n**3 - n - e
        p_value = None
        if spread != 0:
            p_value = _p_value(3 * (twice - pairs) ** 2 * n * (n - 1), pairs * spread)
        return MannWhitneyResult(probability, lower, upper, p_value)

    def threshold_test(self, other: "EulerSketch", threshold: float):
        """The threshold test of this sketch, A, against ``other``, B: whether the share of
        values above ``threshold`` differs. Returns a ``ThresholdTestResult(share_a, share_b,
        p_value)``, or ``None`` if either sketch has no values.

        The split is at the top of the threshold's bucket, so values in the threshold's own
        bucket count as not above. ``p_value`` is two-sided, and ``None`` when every value of
        both sketches is on one side of the split. The finer sketch is folded to the coarser
        factor first; neither is changed.

        Raises ``IncompatibleSketchesError`` if neither scaling factor divides the other,
        ``ValueError`` if ``threshold`` is NaN, and ``OverflowError`` if folding the finer
        sketch would take a count to 2^56.
        """
        target = self._common_factor(other)
        x = _real_number(threshold, "threshold")
        if x != x:
            raise ValueError("threshold must not be NaN")
        if self._total == 0 or other._total == 0:
            return None
        a, b = self._folded_to(target), other._folded_to(target)
        position = a._position(x)
        n_a, n_b = a._total, b._total
        k_a = n_a - a._count_before(position) - a._count_at(position)
        k_b = n_b - b._count_before(position) - b._count_at(position)
        n = n_a + n_b
        k = k_a + k_b
        share_a = _exact.ratio(k_a, n_a, 0, _exact.NEAREST)
        share_b = _exact.ratio(k_b, n_b, 0, _exact.NEAREST)
        p_value = None
        if k != 0 and k != n:
            cross = k_a * n_b - k_b * n_a
            p_value = _p_value(n * cross * cross, n_a * n_b * k * (n - k))
        return ThresholdTestResult(share_a, share_b, p_value)

    # ------------------------------------------------------------ bytes and text

    def to_bytes(self) -> bytes:
        """This sketch in its canonical byte form: the same sketch always gives the same
        bytes, in every implementation."""
        return _codec.encode(self._m, self._zero_count, self._positive, self._negative)

    @classmethod
    def from_bytes(cls, data) -> "EulerSketch":
        """Reads a sketch from its bytes: ``bytes``, ``bytearray``, ``memoryview`` or any other
        bytes-like object. Well-formed but non-canonical bytes are accepted.

        Raises ``MalformedSketchError`` if the bytes are not a well-formed v1 sketch.
        """
        if isinstance(data, str):
            raise TypeError("from_bytes takes bytes; use from_text for a sketch's text form")
        if not isinstance(data, bytes):
            data = memoryview(data).tobytes()
        m, zero_count, positive, negative, total = _codec.decode(data, _index_range)
        sketch = cls._with_scaling_factor(m)
        sketch._zero_count = zero_count
        sketch._positive = positive
        sketch._negative = negative
        sketch._total = total
        return sketch

    def to_text(self) -> str:
        """This sketch's text form, for copying between engines and languages: the canonical
        bytes in standard Base64 with padding, on one line."""
        return _text.encode(self.to_bytes())

    @classmethod
    def from_text(cls, text: str) -> "EulerSketch":
        """Reads a sketch from its text form. Spaces and line breaks are ignored; what remains
        must be padded standard Base64, and the bytes it holds are read as ``from_bytes`` reads
        them.

        Raises ``MalformedSketchError`` if the text is not Base64 or the bytes are not a
        well-formed v1 sketch.
        """
        return cls.from_bytes(_text.decode(text))

    # ------------------------------------------------------------ standard Python behaviour

    def __eq__(self, other) -> bool:
        """Two sketches are equal when they have the same scaling factor and the same counts,
        which is exactly when they have the same bytes."""
        if not isinstance(other, EulerSketch):
            return NotImplemented
        return (
            self._m == other._m
            and self._total == other._total
            and self._zero_count == other._zero_count
            and self._positive == other._positive
            and self._negative == other._negative
        )

    __hash__ = None  # a sketch changes, so it cannot be a dict key or a set member

    def __repr__(self) -> str:
        return f"{type(self).__name__}(scaling_factor={self._m}, count={self._total})"

    def __bytes__(self) -> bytes:
        return self.to_bytes()

    def __copy__(self) -> "EulerSketch":
        return self.copy()

    def __deepcopy__(self, memo) -> "EulerSketch":
        return self.copy()

    def __reduce__(self):
        # Pickles as the shared byte format, read back by the public from_bytes.
        return (type(self).from_bytes, (self.to_bytes(),))


class LadderEulerSketch(EulerSketch):
    """An ``EulerSketch`` on the ladder of accuracy levels, the class most users want. It is
    created from an *accuracy level*, a whole number from 1 to 16, never from a scaling factor.
    Each level is twice as accurate as the one before:

    ==============  ==============  ==============  ==============
    Accuracy level  Relative error  Accuracy level  Relative error
    ==============  ==============  ==============  ==============
    1               about 16%       9               about 0.0625%
    2               about 8%        10              about 0.031%
    3               about 4%        11              about 0.016%
    4               about 2%        12              about 0.0078%
    5 (default)     about 1%        13              about 0.0039%
    6               about 0.5%      14              about 0.002%
    7               about 0.25%     15              about 0.001%
    8               about 0.125%    16              about 0.0005%
    ==============  ==============  ==============  ==============

    The level is not the scaling factor m that the bytes store: level L means m = 2^(L - 1), so
    the default level 5 is m = 16, and level 16 is the finest level, not m = 16. Every level's
    factor divides the next one's, so any two ladder sketches merge, and the result takes the
    coarser (lower) level.

    ``accuracy_level`` must be given by name::

        sketch = LadderEulerSketch(accuracy_level=5)   # about 1%
        sketch.add_many([12.5, 14.0, 13.2, 250.0])
        median = sketch.quantile(0.5)
    """

    #: The lowest (coarsest) accuracy level, 1 (about 16%).
    MIN_ACCURACY_LEVEL = 1
    #: The highest (finest) accuracy level, 16 (about 0.0005%).
    MAX_ACCURACY_LEVEL = 16
    #: Level 5: m = 16, about 1% relative accuracy.
    DEFAULT_ACCURACY_LEVEL = 5

    __slots__ = ()

    def __init__(self, *, accuracy_level: int = DEFAULT_ACCURACY_LEVEL) -> None:
        super().__init__(scaling_factor=self.scaling_factor_of_level(accuracy_level))

    @classmethod
    def _with_scaling_factor(cls, m: int) -> "LadderEulerSketch":
        if m & (m - 1) != 0:
            raise NotOnLadderError(
                f"a ladder sketch needs a scaling factor that is a power of two, got {m}"
            )
        return super()._with_scaling_factor(m)

    # ------------------------------------------------------------ levels

    @staticmethod
    def scaling_factor_of_level(accuracy_level: int) -> int:
        """The scaling factor of an accuracy level: m = 2^(L - 1).

        Raises ``ValueError`` if the level is outside 1 to 16.
        """
        level = _whole_number(accuracy_level, "accuracy_level")
        if not 1 <= level <= 16:
            raise ValueError(
                f"accuracy level must be a whole number from 1 to 16, got {level} "
                "(a level is not a scaling factor: level L means m = 2^(L - 1))"
            )
        return 1 << (level - 1)

    @staticmethod
    def accuracy_of_level(accuracy_level: int) -> float:
        """The relative accuracy of an accuracy level, such as 0.0099997 for level 5.

        Raises ``ValueError`` if the level is outside 1 to 16.
        """
        return _accuracy_of(LadderEulerSketch.scaling_factor_of_level(accuracy_level))

    @staticmethod
    def accuracy_level_for(relative_accuracy: float) -> int:
        """The lowest accuracy level whose own accuracy is at most ``relative_accuracy``.

        Raises ``ValueError`` for the same requests as ``EulerSketch.scaling_factor_for``.
        """
        m = EulerSketch.scaling_factor_for(relative_accuracy)
        # The level of the smallest power of two at or above m.
        return (m - 1).bit_length() + 1

    @classmethod
    def for_accuracy(cls, relative_accuracy: float) -> "LadderEulerSketch":
        """An empty sketch at the lowest level that is at least as accurate as requested."""
        return cls(accuracy_level=cls.accuracy_level_for(relative_accuracy))

    # ------------------------------------------------------------ staying on the ladder

    def merge(self, other: EulerSketch) -> None:
        """Merges ``other`` into this sketch, in place. Any two ladder sketches merge, and the
        result takes the coarser (lower) accuracy level. ``other`` is not changed.

        ``other`` may be any sketch whose scaling factor is on the ladder. Raises
        ``NotOnLadderError`` for one that is not, so a ladder sketch never leaves the ladder,
        and ``OverflowError`` if a count would reach 2^56 or the total would exceed 2^63 - 1.
        """
        if isinstance(other, EulerSketch) and other.accuracy_level is None:
            raise NotOnLadderError(
                "a ladder sketch merges only sketches whose scaling factor is a power of "
                f"two, got {other.scaling_factor}"
            )
        super().merge(other)

    def subtract(self, other: EulerSketch) -> None:
        """Removes ``other``'s counts from this sketch, in place: the inverse of ``merge``. The
        result takes the coarser (lower) accuracy level. ``other`` is not changed.

        ``other`` may be any sketch whose scaling factor is on the ladder. Raises
        ``NotOnLadderError`` for one that is not, so a ladder sketch never leaves the ladder,
        ``OverflowError`` if folding the finer sketch would take a count to 2^56, and
        ``ValueError`` if a count would go below zero.
        """
        if isinstance(other, EulerSketch) and other.accuracy_level is None:
            raise NotOnLadderError(
                "a ladder sketch subtracts only sketches whose scaling factor is a power of "
                f"two, got {other.scaling_factor}"
            )
        super().subtract(other)

    def __repr__(self) -> str:
        return f"{type(self).__name__}(accuracy_level={self.accuracy_level}, count={self.count})"


EulerSketch.__module__ = "eulersketch"
LadderEulerSketch.__module__ = "eulersketch"
