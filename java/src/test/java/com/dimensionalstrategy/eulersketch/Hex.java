package com.dimensionalstrategy.eulersketch;

/** Test helper: bytes to and from spaced hex such as "01 2a 10". */
final class Hex {
  private Hex() {}

  static byte[] bytes(String hex) {
    String h = hex.replaceAll("\\s+", "");
    byte[] out = new byte[h.length() / 2];
    for (int i = 0; i < out.length; i++) {
      out[i] = (byte) Integer.parseInt(h.substring(2 * i, 2 * i + 2), 16);
    }
    return out;
  }

  static String hex(byte[] bytes) {
    StringBuilder sb = new StringBuilder();
    for (byte b : bytes) {
      if (sb.length() > 0) {
        sb.append(' ');
      }
      sb.append(String.format("%02x", b));
    }
    return sb.toString();
  }
}
