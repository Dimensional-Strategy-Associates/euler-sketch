"""The text form of a sketch: its bytes in standard Base64 (RFC 4648 section 4, the alphabet
with ``+`` and ``/``), with ``=`` padding, on one line."""

import base64

from ._errors import MalformedSketchError

# Readers ignore only spaces, line feeds and carriage returns.
_IGNORED = {ord(" "): None, ord("\n"): None, ord("\r"): None}


def encode(data: bytes) -> str:
    return base64.b64encode(data).decode("ascii")


def decode(text: str) -> bytes:
    """Removes spaces and line breaks, then requires exactly the text a writer produces for
    some bytes: only alphabet characters, a length that is a multiple of 4, padding present
    and only at the end, and unused bits clear."""
    if not isinstance(text, str):
        raise TypeError("a sketch's text form is a str, not " + type(text).__name__)
    compact = text.translate(_IGNORED)
    try:
        data = base64.b64decode(compact.encode("ascii"), validate=True)
    except ValueError:  # not ASCII, a character outside the alphabet, or bad padding
        raise MalformedSketchError("text") from None
    # A writer produces one text for these bytes. Anything else, such as stray bits before
    # the padding, is not that text.
    if encode(data) != compact:
        raise MalformedSketchError("text")
    return data
