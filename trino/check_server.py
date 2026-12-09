#!/usr/bin/env python3
"""Runs the engine suite against a running Trino server that has the plugin installed.

The module's JUnit tests run the suite inside a test cluster built from Trino's test kit. This
script is the other half: it proves the packaged plugin, unzipped into a real server's plugin
directory, is found by that server and gives the same answers. It speaks Trino's HTTP protocol
with the Python standard library alone, so it needs nothing installed.

    python3 trino/check_server.py http://localhost:8080

Every case of conformance/v1/engine/ runs once, as one query. Results come back as hex text
made by Trino itself (to_hex, to_ieee754_64), so no number is parsed or printed on the way.
"""

import json
import pathlib
import re
import struct
import sys
import time
import urllib.error
import urllib.request

ENGINE_DIR = pathlib.Path(__file__).resolve().parent.parent / "conformance" / "v1" / "engine"
CODE = re.compile(r"\(([a-z_]+)\)\s*$")


class QueryFailed(Exception):
    pass


def run(server, sql):
    """Runs one query and returns its rows."""
    request = urllib.request.Request(
        server + "/v1/statement", data=sql.encode("utf-8"), headers={"X-Trino-User": "check"})
    rows = []
    while True:
        with urllib.request.urlopen(request, timeout=120) as response:
            page = json.load(response)
        if "error" in page:
            raise QueryFailed(page["error"].get("message", ""))
        rows.extend(page.get("data", []))
        if "nextUri" not in page:
            return rows
        request = urllib.request.Request(page["nextUri"], headers={"X-Trino-User": "check"})


def wait_until_ready(server, seconds=180):
    deadline = time.time() + seconds
    while True:
        try:
            run(server, "SELECT 1")
            return
        except (QueryFailed, urllib.error.URLError, ConnectionError, OSError) as e:
            if time.time() > deadline:
                raise SystemExit("server not ready after %d seconds: %s" % (seconds, e))
            time.sleep(2)


def parse_double(text):
    if text in ("NaN", "Infinity", "-Infinity"):
        return float(text.replace("Infinity", "inf"))
    return float.fromhex(text)


def double_literal(text):
    return "from_ieee754_64(from_hex('%s'))" % struct.pack(">d", parse_double(text)).hex()


def real_literal(text):
    return "from_ieee754_32(from_hex('%s'))" % struct.pack(">f", parse_double(text)).hex()


def sketch_literal(text):
    return "from_hex('%s')" % text.replace(" ", "")


def hex_double(sql):
    return "to_hex(to_ieee754_64(%s))" % sql


def spaced(hex_text):
    hex_text = hex_text.lower()
    return " ".join(hex_text[i:i + 2] for i in range(0, len(hex_text), 2))


def bits_to_hex_float(hex_text):
    return struct.unpack(">d", bytes.fromhex(hex_text))[0].hex()


def normal(hex_float):
    """One spelling for a hex float, since Java and Python write the same double differently."""
    return None if hex_float is None else float.fromhex(hex_float).hex()


def value_literal(sql_type, value):
    if value is None:
        return "CAST(NULL AS %s)" % sql_type
    if sql_type in ("tinyint", "smallint", "integer", "bigint"):
        return "%s '%d'" % (sql_type.upper(), int(value))
    if sql_type == "real":
        return real_literal(value)
    if sql_type == "double":
        return double_literal(value)
    if sql_type == "varbinary":
        return sketch_literal(value)
    return "CAST(DECIMAL '%s' AS %s)" % (value, sql_type)


def array_literal(qs):
    items = ["CAST(NULL AS double)" if q is None else double_literal(q) for q in qs]
    return "ARRAY[%s]" % ", ".join(items) if items else "CAST(ARRAY[] AS array(double))"


def aggregate_sql(case):
    """The query for an aggregate case and the kind of its result."""
    function = case["function"]
    percentile = function.startswith("euler_approx_percentile")
    several = function == "euler_approx_percentiles"
    if percentile != (("q" in case) != ("q_rows" in case)):
        raise SystemExit("%s: a percentile case needs q or q_rows, and no other case may" % case["id"])
    sql_type = "varbinary" if case["type"] == "sketch" else case["type"]
    q_type = "array(double)" if several else "double"
    level = case.get("accuracy_level")
    q_rows = case.get("q_rows")
    rows = []
    for i, value in enumerate(case["values"]):
        row_level = level[i] if isinstance(level, list) else "NULL"
        if q_rows is None:
            row_q = "CAST(NULL AS %s)" % q_type
        else:
            row_q = array_literal(q_rows[i]) if several else double_literal(q_rows[i])
        rows.append(
            "(%s, CAST(%s AS integer), %s)" % (value_literal(sql_type, value), row_level, row_q))
    if rows:
        table = "(VALUES %s) AS t(v, lvl, q)" % ", ".join(rows)
    else:
        table = ("(SELECT * FROM (VALUES (0, CAST(NULL AS %s), CAST(NULL AS integer), CAST(NULL AS %s)))"
                 " AS e(i, v, lvl, q) WHERE i < 0) AS t" % (sql_type, q_type))
    arguments = ["v"]
    if q_rows is not None:
        arguments.append("q")
    elif percentile:
        q = case["q"]
        arguments.append("NULL" if q is None else array_literal(q) if several else double_literal(q))
    if "accuracy_level" in case:
        arguments.append("NULL" if level is None else "lvl" if isinstance(level, list) else level)
    call = "%s(%s)" % (function, ", ".join(arguments))
    if several:
        return "SELECT transform(%s, q -> %s) FROM %s" % (call, hex_double("q"), table), "doubles"
    if percentile:
        return "SELECT %s FROM %s" % (hex_double(call), table), "double"
    return "SELECT to_hex(%s) FROM %s" % (call, table), "sketch"


# The kinds of each scalar function's arguments, then of its result. A result written as a tuple
# is a ROW: whether its fields are doubles or whole numbers, then their names.
ROW = lambda *names: ("double", names)  # noqa: E731
SIGNATURES = {
    "merge": ("sketch", "sketch", "sketch"),
    "subtract": ("sketch", "sketch", "sketch"),
    "quantile": ("sketch", "double", "double"),
    "quantiles": ("sketch", "doubles", "doubles"),
    "count": ("sketch", "plain"),
    "accuracy": ("sketch", "double"),
    "sum": ("sketch", "double"),
    "mean": ("sketch", "double"),
    "accuracy_level": ("sketch", "plain"),
    "to_text": ("sketch", "plain"),
    "from_text": ("text", "sketch"),
    "rank_bounds": ("sketch", "double", ROW("lower", "upper")),
    "count_between_bounds": ("sketch", "double", "double", ("bigint", ("lower", "upper"))),
    "quantile_with_bounds": (
        "sketch", "double", ROW("value", "value_lower", "value_upper", "rank_lower", "rank_upper")),
    "sum_with_bounds": ("sketch", ROW("value", "lower", "upper")),
    "mean_with_bounds": ("sketch", ROW("value", "lower", "upper")),
    "ab_mann_whitney": (
        "sketch", "sketch", ROW("probability", "probability_lower", "probability_upper", "p_value")),
    "ab_threshold_test": ("sketch", "sketch", "double", ROW("share_a", "share_b", "p_value")),
}


def scalar_sql(case):
    kind = case["function"][len("euler_sketch_"):]
    if kind not in SIGNATURES:
        raise SystemExit("%s: unknown function %s" % (case["id"], case["function"]))
    signature = SIGNATURES[kind]
    if len(case["args"]) != len(signature) - 1:
        raise SystemExit("%s: %s takes %d arguments" % (case["id"], case["function"], len(signature) - 1))
    args = []
    for a, argument in zip(case["args"], signature):
        if a is None:
            args.append("NULL")
        elif argument == "text":
            args.append("'%s'" % a.replace("'", "''"))
        elif argument == "double":
            args.append(double_literal(a))
        elif argument == "doubles":
            args.append(array_literal(a))
        else:
            args.append(sketch_literal(a))
    call = "%s(%s)" % (case["function"], ", ".join(args))
    result = signature[-1]
    if isinstance(result, tuple):
        # A ROW is read field by field, by the spec's names, after a column that says whether
        # the row itself is NULL.
        of, names = result
        fields = [hex_double("r." + name) if of == "double" else "r." + name for name in names]
        return "SELECT r IS NULL, %s FROM (SELECT %s) AS x(r)" % (", ".join(fields), call), result
    if result == "sketch":
        return "SELECT to_hex(%s)" % call, "sketch"
    if result == "double":
        return "SELECT %s" % hex_double(call), "double"
    if result == "doubles":
        return "SELECT transform(%s, q -> %s)" % (call, hex_double("q")), "doubles"
    return "SELECT %s" % call, "plain"


def check(server, case):
    """Returns None when the case passes, else a description of what went wrong."""
    expect = case["expect"]
    if case["op"] == "aggregate":
        sql, kind = aggregate_sql(case)
    elif case["op"] == "scalar":
        sql, kind = scalar_sql(case)
    else:
        return "unknown op %r" % case["op"]
    try:
        rows = run(server, sql)
    except QueryFailed as e:
        if "error" not in expect:
            return "expected %r but the query failed: %s" % (expect, e)
        found = CODE.search(str(e))
        ours = "euler_sketch_" in str(e) or "euler_approx_" in str(e)
        code = found.group(1) if found and ours else None
        return None if code == expect["error"] else "expected %s, got: %s" % (expect["error"], e)
    if "error" in expect:
        return "expected error %s but got %r" % (expect["error"], rows)
    if len(rows) != 1:
        return "expected one row, got %r" % (rows,)
    got, want = rows[0][0], expect["result"]
    if isinstance(kind, tuple):
        of, names = kind
        if got or want is None:
            return None if got and want is None else "expected %r, got a NULL row: %r" % (want, got)
        shown, wanted = {}, {}
        for name, field in zip(names, rows[0][1:]):
            if of == "double":
                shown[name] = None if field is None else bits_to_hex_float(field)
                wanted[name] = normal(want[name])
            else:
                shown[name], wanted[name] = str(field), want[name]
        if list(want) != list(names):
            return "the case's fields %r are not the function's %r" % (list(want), list(names))
        return None if shown == wanted else "expected %r, got %r" % (wanted, shown)
    if got is None or want is None:
        return None if got is None and want is None else "expected %r, got %r" % (want, got)
    if kind == "sketch":
        got = spaced(got)
    elif kind == "double":
        got, want = bits_to_hex_float(got), normal(want)
    elif kind == "doubles":
        got = [None if g is None else bits_to_hex_float(g) for g in got]
        want = [normal(w) for w in want]
    else:
        got = str(got)
    return None if got == want else "expected %r, got %r" % (want, got)


def main():
    if len(sys.argv) != 2:
        raise SystemExit(__doc__)
    server = sys.argv[1].rstrip("/")
    wait_until_ready(server)
    version = run(server, "SELECT version()")[0][0]

    functions = sorted({row[0] for row in run(server, "SHOW FUNCTIONS LIKE 'euler_%'")})
    if len(functions) != 22:
        raise SystemExit("expected the twenty-two functions, the server has %r" % functions)

    passed, left_out, failures = 0, [], []
    files = sorted(ENGINE_DIR.glob("*.json"))
    if not files:
        raise SystemExit("no case files in %s" % ENGINE_DIR)
    for path in files:
        envelope = json.loads(path.read_text(encoding="utf-8"))
        if (envelope["suite"], envelope["format"]) != ("eulersketch-engine-conformance", 2):
            raise SystemExit("%s: not an engine suite file of format 2" % path)
        for case in envelope["cases"]:
            level, q_rows = case.get("accuracy_level"), case.get("q_rows")
            if (isinstance(level, list) and len(set(level)) == 1
                    or isinstance(q_rows, list) and len({json.dumps(q) for q in q_rows}) == 1):
                # The contract's allowance: Trino cannot tell a constant from a column.
                left_out.append(case["id"])
                continue
            problem = check(server, case)
            if problem is None:
                passed += 1
            else:
                failures.append("%s: %s" % (case["id"], problem))

    for failure in failures:
        print("FAILED " + failure)
    print("conformance: %d engine cases passed on a Trino %s server; left out %d that need an"
          " engine to tell a constant from a column: %s" % (passed, version, len(left_out), left_out))
    if failures or passed == 0 or len(left_out) > 3:
        raise SystemExit(1)


if __name__ == "__main__":
    main()
