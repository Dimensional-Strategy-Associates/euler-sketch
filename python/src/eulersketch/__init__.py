"""EulerSketch: a relative-error quantile sketch with exact merges and one compact byte format
shared by every implementation.

This is the pure Python port. It uses only the standard library and follows docs/SPEC.md bit
for bit, so its bytes and its quantiles are identical to the Java reference's::

    from eulersketch import LadderEulerSketch

    sketch = LadderEulerSketch()            # accuracy level 5, about 1%
    sketch.add_many([12.5, 14.0, 13.2, 250.0])
    median = sketch.quantile(0.5)

    data = sketch.to_bytes()                # the shared byte format
    other = LadderEulerSketch.from_bytes(data)
    sketch.merge(other)
"""

from ._errors import IncompatibleSketchesError, MalformedSketchError, NotOnLadderError
from ._sketch import EulerSketch, LadderEulerSketch

__version__ = "0.1.0.dev0"

__all__ = [
    "EulerSketch",
    "IncompatibleSketchesError",
    "LadderEulerSketch",
    "MalformedSketchError",
    "NotOnLadderError",
]
