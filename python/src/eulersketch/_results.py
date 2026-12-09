"""The results of the methods that return more than one number. Each is a named tuple, so it
unpacks like a plain tuple and its fields also have names."""

from typing import NamedTuple, Optional


class RankBounds(NamedTuple):
    """The certain range that holds the rank of a value: the fraction of a sketch's values at
    or below it. Both bounds are from 0 to 1."""

    #: The rank is at least this.
    lower: float
    #: The rank is at most this.
    upper: float


class CountBounds(NamedTuple):
    """The certain range that holds a count of values, as exact whole numbers."""

    #: The count is at least this.
    lower: int
    #: The count is at most this.
    upper: int


class QuantileWithBounds(NamedTuple):
    """A quantile with the bounds on its value and on its rank. Every bound is certain."""

    #: The quantile, identical to what ``quantile`` returns.
    value: float
    #: Every value counted in the selected bucket is at least this.
    value_lower: float
    #: Every value counted in the selected bucket is at most this.
    value_upper: float
    #: The fraction of values before the selected bucket.
    rank_lower: float
    #: The fraction of values before or in the selected bucket.
    rank_upper: float


class ValueWithBounds(NamedTuple):
    """An estimate with a lower and an upper bound that always contain the true number."""

    #: The estimate.
    value: float
    #: The true number is at least this.
    lower: float
    #: The true number is at most this.
    upper: float


class MannWhitneyResult(NamedTuple):
    """The result of a Mann-Whitney test of sketch A against sketch B."""

    #: The share of pairs, one value from each sketch, in which A's value is the larger, with a
    #: tie counted as half.
    probability: float
    #: The share if every tied pair went B's way.
    probability_lower: float
    #: The share if every tied pair went A's way.
    probability_upper: float
    #: The two-sided p-value, or ``None`` when every value of both sketches is in one bucket.
    p_value: Optional[float]


class ThresholdTestResult(NamedTuple):
    """The result of a threshold test of sketch A against sketch B."""

    #: The share of A's values above the split.
    share_a: float
    #: The share of B's values above the split.
    share_b: float
    #: The two-sided p-value, or ``None`` when every value of both sketches is on one side of
    #: the split.
    p_value: Optional[float]


for _public in (
    RankBounds,
    CountBounds,
    QuantileWithBounds,
    ValueWithBounds,
    MannWhitneyResult,
    ThresholdTestResult,
):
    _public.__module__ = "eulersketch"
del _public
