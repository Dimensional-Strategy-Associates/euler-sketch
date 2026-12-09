"""EulerSketch: a relative-error quantile sketch with exact merges and one compact byte format
shared by every implementation.

This is the pure Python port. It uses only the standard library and follows docs/SPEC.md bit
for bit, so its bytes and its quantiles are identical to the Java reference's. When the
``eulersketch-native`` package is installed as well, the two sketch classes are its compiled
ones, with the same API and the same results::

    from eulersketch import LadderEulerSketch

    sketch = LadderEulerSketch()            # accuracy level 5, about 1%
    sketch.add_many([12.5, 14.0, 13.2, 250.0])
    median = sketch.quantile(0.5)

    data = sketch.to_bytes()                # the shared byte format
    other = LadderEulerSketch.from_bytes(data)
    sketch.merge(other)
"""

import os as _os
import warnings as _warnings

from ._errors import IncompatibleSketchesError, MalformedSketchError, NotOnLadderError
from ._results import (
    CountBounds,
    MannWhitneyResult,
    QuantileWithBounds,
    RankBounds,
    ThresholdTestResult,
    ValueWithBounds,
)
from ._sketch import EulerSketch, LadderEulerSketch

__version__ = "0.1.0.dev0"

#: Which implementation the two sketch classes come from: ``"pure"`` for the ones written in
#: Python in this package, or ``"native"`` for the compiled ones of the ``eulersketch-native``
#: package, which are used whenever that package is installed. The two behave identically.
IMPLEMENTATION = "pure"

# Setting EULERSKETCH_PURE_PYTHON to anything but 0 keeps the pure classes even when the
# compiled package is installed.
if _os.environ.get("EULERSKETCH_PURE_PYTHON", "0") in ("", "0"):
    try:
        import _eulersketch_native as _native
    except ImportError:
        pass  # not installed, or not built for this interpreter
    else:
        if getattr(_native, "__version__", None) == __version__:
            EulerSketch = _native.EulerSketch
            LadderEulerSketch = _native.LadderEulerSketch
            IMPLEMENTATION = "native"
        else:
            _warnings.warn(
                "eulersketch-native "
                + str(getattr(_native, "__version__", "of an unknown version"))
                + " does not match eulersketch "
                + __version__
                + ", so the pure Python implementation is in use; install the same version "
                "of both to use the compiled one",
                RuntimeWarning,
                stacklevel=2,
            )
        del _native
del _os, _warnings

__all__ = [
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
]
