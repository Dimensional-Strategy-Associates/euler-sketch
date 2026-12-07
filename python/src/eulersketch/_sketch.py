"""The two sketch classes: ``EulerSketch``, which takes a scaling factor, and
``LadderEulerSketch``, which takes an accuracy level."""

import math
import operator

from . import _codec, _text
from ._convert import integer_to_double, to_double
from ._errors import IncompatibleSketchesError, NotOnLadderError
from ._fdlibm import exp, log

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

    def __repr__(self) -> str:
        return f"{type(self).__name__}(accuracy_level={self.accuracy_level}, count={self.count})"


EulerSketch.__module__ = "eulersketch"
LadderEulerSketch.__module__ = "eulersketch"
