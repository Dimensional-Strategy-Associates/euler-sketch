package com.dimensionalstrategy.eulersketch.conformance;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A minimal JSON reader and writer for the conformance files, so the suite needs no dependency.
 *
 * <p>Objects are {@link LinkedHashMap}s in file order, arrays are {@link List}s, strings are
 * {@link String}s, whole numbers are {@link Long}s and null is null. Fractions, exponents,
 * booleans and duplicate keys are rejected: the conformance format uses none of them.
 */
final class Json {
  private Json() {}

  // ------------------------------------------------------------------ reading

  static Object parse(String text) {
    Parser p = new Parser(text);
    Object value = p.value();
    p.skipSpace();
    if (p.pos != text.length()) {
      throw p.error("unexpected text after the JSON value");
    }
    return value;
  }

  private static final class Parser {
    final String s;
    int pos;

    Parser(String s) {
      this.s = s;
    }

    IllegalArgumentException error(String message) {
      return new IllegalArgumentException("JSON: " + message + " at offset " + pos);
    }

    void skipSpace() {
      while (pos < s.length() && " \t\r\n".indexOf(s.charAt(pos)) >= 0) {
        pos++;
      }
    }

    char peek() {
      skipSpace();
      if (pos >= s.length()) {
        throw error("unexpected end");
      }
      return s.charAt(pos);
    }

    void expect(char c) {
      if (peek() != c) {
        throw error("expected '" + c + "'");
      }
      pos++;
    }

    Object value() {
      char c = peek();
      if (c == '{') {
        pos++;
        Map<String, Object> map = new LinkedHashMap<>();
        if (peek() == '}') {
          pos++;
          return map;
        }
        while (true) {
          if (peek() != '"') {
            throw error("expected a key");
          }
          String key = string();
          expect(':');
          if (map.containsKey(key)) {
            throw error("duplicate key \"" + key + "\"");
          }
          map.put(key, value());
          if (peek() == ',') {
            pos++;
          } else {
            expect('}');
            return map;
          }
        }
      }
      if (c == '[') {
        pos++;
        List<Object> list = new ArrayList<>();
        if (peek() == ']') {
          pos++;
          return list;
        }
        while (true) {
          list.add(value());
          if (peek() == ',') {
            pos++;
          } else {
            expect(']');
            return list;
          }
        }
      }
      if (c == '"') {
        return string();
      }
      if (s.startsWith("null", pos)) {
        pos += 4;
        return null;
      }
      int start = pos;
      while (pos < s.length() && Character.isDigit(s.charAt(pos))) {
        pos++;
      }
      if (pos == start) {
        throw error("unexpected character '" + c + "'");
      }
      return Long.parseLong(s.substring(start, pos));
    }

    String string() {
      pos++; // opening quote
      StringBuilder out = new StringBuilder();
      while (true) {
        if (pos >= s.length()) {
          throw error("unterminated string");
        }
        char c = s.charAt(pos++);
        if (c == '"') {
          return out.toString();
        }
        if (c < 0x20) {
          throw error("control character in string");
        }
        if (c != '\\') {
          out.append(c);
          continue;
        }
        if (pos >= s.length()) {
          throw error("unterminated escape");
        }
        char e = s.charAt(pos++);
        switch (e) {
          case '"': out.append('"'); break;
          case '\\': out.append('\\'); break;
          case '/': out.append('/'); break;
          case 'b': out.append('\b'); break;
          case 'f': out.append('\f'); break;
          case 'n': out.append('\n'); break;
          case 'r': out.append('\r'); break;
          case 't': out.append('\t'); break;
          case 'u':
            if (pos + 4 > s.length()) {
              throw error("short \\u escape");
            }
            out.append((char) Integer.parseInt(s.substring(pos, pos + 4), 16));
            pos += 4;
            break;
          default:
            throw error("unknown escape \\" + e);
        }
      }
    }
  }

  // ------------------------------------------------------------------ writing

  private static final int LINE_WIDTH = 100;

  /** Writes a value in the suite's fixed layout, ending with a newline. */
  static String write(Object value) {
    StringBuilder out = new StringBuilder();
    write(out, value, 0);
    out.append('\n');
    return out.toString();
  }

  private static boolean isScalar(Object v) {
    return v == null || v instanceof String || v instanceof Long || v instanceof Integer;
  }

  /** A scalar, or an object holding only scalars: something that sits on one line in an array. */
  private static boolean isFlat(Object v) {
    if (isScalar(v)) {
      return true;
    }
    if (v instanceof Map) {
      for (Object x : ((Map<?, ?>) v).values()) {
        if (!isScalar(x)) {
          return false;
        }
      }
      return true;
    }
    return false;
  }

  private static void write(StringBuilder out, Object v, int indent) {
    if (isScalar(v)) {
      out.append(inline(v));
    } else if (v instanceof Map) {
      Map<?, ?> map = (Map<?, ?>) v;
      if (map.isEmpty()) {
        out.append("{}");
        return;
      }
      out.append("{\n");
      int n = 0;
      for (Map.Entry<?, ?> e : map.entrySet()) {
        pad(out, indent + 2);
        out.append(quote((String) e.getKey())).append(": ");
        write(out, e.getValue(), indent + 2);
        out.append(++n < map.size() ? ",\n" : "\n");
      }
      pad(out, indent);
      out.append('}');
    } else {
      List<?> list = (List<?>) v;
      if (list.isEmpty()) {
        out.append("[]");
        return;
      }
      boolean flat = true;
      for (Object x : list) {
        flat &= isFlat(x);
      }
      out.append("[\n");
      if (flat) {
        // Flat elements are packed onto lines of about LINE_WIDTH characters.
        pad(out, indent + 2);
        int column = indent + 2;
        for (int i = 0; i < list.size(); i++) {
          String item = inline(list.get(i)) + (i + 1 < list.size() ? "," : "");
          if (column > indent + 2 && column + 1 + item.length() > LINE_WIDTH) {
            out.append('\n');
            pad(out, indent + 2);
            column = indent + 2;
          } else if (column > indent + 2) {
            out.append(' ');
            column++;
          }
          out.append(item);
          column += item.length();
        }
        out.append('\n');
      } else {
        for (int i = 0; i < list.size(); i++) {
          pad(out, indent + 2);
          write(out, list.get(i), indent + 2);
          out.append(i + 1 < list.size() ? ",\n" : "\n");
        }
      }
      pad(out, indent);
      out.append(']');
    }
  }

  private static String inline(Object v) {
    if (v == null) {
      return "null";
    }
    if (v instanceof String) {
      return quote((String) v);
    }
    if (v instanceof Map) {
      StringBuilder out = new StringBuilder("{ ");
      int n = 0;
      for (Map.Entry<?, ?> e : ((Map<?, ?>) v).entrySet()) {
        out.append(n++ > 0 ? ", " : "").append(quote((String) e.getKey())).append(": ");
        out.append(inline(e.getValue()));
      }
      return out.append(" }").toString();
    }
    return v.toString();
  }

  private static void pad(StringBuilder out, int n) {
    for (int i = 0; i < n; i++) {
      out.append(' ');
    }
  }

  private static String quote(String s) {
    StringBuilder out = new StringBuilder("\"");
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      if (c == '"' || c == '\\') {
        out.append('\\').append(c);
      } else if (c < 0x20) {
        out.append(String.format("\\u%04x", (int) c));
      } else {
        out.append(c);
      }
    }
    return out.append('"').toString();
  }
}
