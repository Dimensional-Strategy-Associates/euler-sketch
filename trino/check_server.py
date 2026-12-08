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


def aggregate_sql(case):
    sql_type = "varbinary" if case["type"] == "sketch" else case["type"]
    level = case.get("accuracy_level")
    rows = []
    for i, value in enumerate(case["values"]):
        row_level = level[i] if isinstance(level, list) else "NULL"
        rows.append("(%s, CAST(%s AS integer))" % (value_literal(sql_type, value), row_level))
    if rows:
        table = "(VALUES %s) AS t(v, lvl)" % ", ".join(rows)
    else:
        table = ("(SELECT * FROM (VALUES (0, CAST(NULL AS %s), CAST(NULL AS integer)))"
                 " AS e(i, v, lvl) WHERE i < 0) AS t" % sql_type)
    if "accuracy_level" not in case:
        call = "%s(v)" % case["function"]
    elif level is None:
        call = "%s(v, NULL)" % case["function"]
    elif isinstance(level, list):
        call = "%s(v, lvl)" % case["function"]
    else:
        call = "%s(v, %s)" % (case["function"], level)
    return "SELECT to_hex(%s) FROM %s" % (call, table)


def scalar_sql(case):
    kind = case["function"][len("euler_sketch_"):]
    args = []
    for i, a in enumerate(case["args"]):
        if a is None:
            args.append("NULL")
        elif i == 0 and kind == "from_text":
            args.append("'%s'" % a.replace("'", "''"))
        elif i == 1 and kind == "quantile":
            args.append(double_literal(a))
        elif i == 1 and kind == "quantiles":
            qs = ["CAST(NULL AS double)" if q is None else double_literal(q) for q in a]
            args.append("ARRAY[%s]" % ", ".join(qs) if qs else "CAST(ARRAY[] AS array(double))")
        else:
            args.append(sketch_literal(a))
    call = "%s(%s)" % (case["function"], ", ".join(args))
    if kind in ("merge", "from_text"):
        return "SELECT to_hex(%s)" % call, "sketch"
    if kind in ("quantile", "accuracy"):
        return "SELECT %s" % hex_double(call), "double"
    if kind == "quantiles":
        return "SELECT transform(%s, q -> %s)" % (call, hex_double("q")), "doubles"
    return "SELECT %s" % call, "plain"


def check(server, case):
    """Returns None when the case passes, else a description of what went wrong."""
    expect = case["expect"]
    if case["op"] == "aggregate":
        sql, kind = aggregate_sql(case), "sketch"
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
        code = found.group(1) if found and "euler_sketch_" in str(e) else None
        return None if code == expect["error"] else "expected %s, got: %s" % (expect["error"], e)
    if "error" in expect:
        return "expected error %s but got %r" % (expect["error"], rows)
    if len(rows) != 1:
        return "expected one row, got %r" % (rows,)
    got, want = rows[0][0], expect["result"]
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

    functions = sorted({row[0] for row in run(server, "SHOW FUNCTIONS LIKE 'euler_sketch_%'")})
    if len(functions) != 10:
        raise SystemExit("expected the ten euler_sketch_ functions, the server has %r" % functions)

    passed, left_out, failures = 0, [], []
    files = sorted(ENGINE_DIR.glob("*.json"))
    if not files:
        raise SystemExit("no case files in %s" % ENGINE_DIR)
    for path in files:
        envelope = json.loads(path.read_text(encoding="utf-8"))
        if (envelope["suite"], envelope["format"]) != ("eulersketch-engine-conformance", 1):
            raise SystemExit("%s: not an engine suite file of format 1" % path)
        for case in envelope["cases"]:
            level = case.get("accuracy_level")
            if isinstance(level, list) and len(set(level)) == 1:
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
    if failures or passed == 0 or len(left_out) > 1:
        raise SystemExit(1)


if __name__ == "__main__":
    main()
