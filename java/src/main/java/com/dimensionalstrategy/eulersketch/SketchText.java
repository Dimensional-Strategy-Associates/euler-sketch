package com.dimensionalstrategy.eulersketch;

import com.dimensionalstrategy.eulersketch.MalformedSketchException.Reason;
import java.util.Base64;

/**
 * The text form of a sketch: its bytes in standard Base64 (RFC 4648 section 4, the alphabet with
 * {@code +} and {@code /}), with {@code =} padding, on one line.
 */
final class SketchText {
  private SketchText() {}

  static String encode(byte[] bytes) {
    return Base64.getEncoder().encodeToString(bytes);
  }

  /**
   * Removes spaces and line breaks, then requires exactly the Base64 text a writer produces for
   * some bytes: only alphabet characters, a length that is a multiple of 4, padding present, and
   * unused bits clear.
   */
  static byte[] decode(CharSequence text) {
    StringBuilder compact = new StringBuilder(text.length());
    for (int i = 0; i < text.length(); i++) {
      char ch = text.charAt(i);
      if (ch != ' ' && ch != '\n' && ch != '\r') {
        compact.append(ch);
      }
    }
    String base64 = compact.toString();
    byte[] bytes;
    try {
      bytes = Base64.getDecoder().decode(base64);
    } catch (IllegalArgumentException e) {
      throw new MalformedSketchException(Reason.TEXT, "sketch text is not Base64: " + e.getMessage());
    }
    // The JDK decoder tolerates missing padding and stray bits in the last character. A second
    // encoding catches both, so every implementation accepts exactly the same texts.
    if (!encode(bytes).equals(base64)) {
      throw new MalformedSketchException(Reason.TEXT, "sketch text is not canonical padded Base64");
    }
    return bytes;
  }
}
