#!/usr/bin/env python3
"""Checks the EulerSketch extension on a running PostgreSQL server that has it installed.

    python3 postgres/check_server.py "host=localhost user=postgres dbname=postgres"

The one argument is a libpq connection string or URI, passed to psql as it is. The user must be
allowed to create the extension, a schema and tables. The script uses only Python's standard
library and the psql client, and does three things:

1. Runs every case of the engine suite in conformance/v1/engine/ through SQL. An aggregate case
   runs five ways: as it stands, with its rows in order, in reverse order, split across parallel
   workers (which sends partial states between processes), and split across the partitions of a
   table. A scalar case runs twice: with constant arguments and with arguments read from a table.
2. Feeds the library suite's accept, reject and text cases through the eulersketch type.
3. Runs the extension's own tests: what the type, the casts, the aggregates and the row results
   do beyond the shared rules.

Results come back as hex text made by PostgreSQL itself (encode, float8send), so no number is
parsed or printed on the way.
"""

import json
import os
import pathlib
import re
import struct
import subprocess
import sys
import tempfile

SUITE_DIR = pathlib.Path(__file__).resolve().parent.parent / "conformance" / "v1"
ENGINE_DIR = SUITE_DIR / "engine"
SCHEMA = "eulersketch_check"
NULL = "<NULL>"
CODE = re.compile(r"\(([a-z_]+)\)\s*$")

COLUMN_TYPES = {
    "smallint": "smallint",
    "integer": "integer",
    "bigint": "bigint",
    "real": "real",
    "double": "double precision",
    "sketch": "bytea",
}
DECIMAL = re.compile(r"^decimal\((\d+),(\d+)\)$")

CASE_KEYS = {
    "aggregate": {"id", "op", "note", "function", "type", "values", "accuracy_level", "q", "q_rows",
                  "expect"},
    "scalar": {"id", "op", "note", "function", "args", "expect"},
}
# A result with several fields is a row: whether its fields are doubles or whole numbers, then
# their names, which are the spec's.
ROW = lambda *names: ("row", "double", names)  # noqa: E731
SCALARS = {
    # function: (argument kinds, result kind)
    "euler_sketch_merge": (("sketch", "sketch"), "sketch"),
    "euler_sketch_quantile": (("sketch", "double"), "double"),
    "euler_sketch_quantiles": (("sketch", "doubles"), "doubles"),
    "euler_sketch_count": (("sketch",), "plain"),
    "euler_sketch_accuracy": (("sketch",), "double"),
    "euler_sketch_accuracy_level": (("sketch",), "plain"),
    "euler_sketch_to_text": (("sketch",), "text"),
    "euler_sketch_from_text": (("text",), "sketch"),
    "euler_sketch_rank_bounds": (("sketch", "double"), ROW("lower", "upper")),
    "euler_sketch_count_between_bounds": (
        ("sketch", "double", "double"), ("row", "bigint", ("lower", "upper"))),
    "euler_sketch_quantile_with_bounds": (
        ("sketch", "double"),
        ROW("value", "value_lower", "value_upper", "rank_lower", "rank_upper")),
    "euler_sketch_sum": (("sketch",), "double"),
    "euler_sketch_mean": (("sketch",), "double"),
    "euler_sketch_sum_with_bounds": (("sketch",), ROW("value", "lower", "upper")),
    "euler_sketch_mean_with_bounds": (("sketch",), ROW("value", "lower", "upper")),
    "euler_sketch_subtract": (("sketch", "sketch"), "sketch"),
    "euler_sketch_ab_mann_whitney": (
        ("sketch", "sketch"),
        ROW("probability", "probability_lower", "probability_upper", "p_value")),
    "euler_sketch_ab_threshold_test": (
        ("sketch", "sketch", "double"), ROW("share_a", "share_b", "p_value")),
}
AGGREGATES = {
    # function: result kind
    "euler_sketch_agg": "sketch",
    "euler_sketch_merge_agg": "sketch",
    "euler_approx_percentile": "double",
    "euler_approx_percentiles": "doubles",
}
ARGUMENT_TYPES = {
    "sketch": "bytea", "double": "double precision", "doubles": "double precision[]",
    "text": "text",
}

# In PostgreSQL the eulersketch type itself checks a sketch's bytes, at the cast, before any
# function sees them. So a malformed sketch never reaches a function, even one whose other
# argument is NULL, and the case that expects NULL there cannot be asked. The extension's own
# tests pin what PostgreSQL does instead.
CHECKED_BY_THE_TYPE = {"scalar/quantile-null-q-malformed"}

SERIAL = ("SET max_parallel_workers_per_gather = 0;\n"
          "SET enable_partitionwise_aggregate = off;\n")
PARALLEL = ("SET max_parallel_workers_per_gather = 2;\n"
            "SET parallel_setup_cost = 0;\n"
            "SET parallel_tuple_cost = 0;\n"
            "SET min_parallel_table_scan_size = 0;\n"
            "SET parallel_leader_participation = off;\n"
            "SET enable_partitionwise_aggregate = off;\n")
PARTITIONED = ("SET max_parallel_workers_per_gather = 0;\n"
               "SET enable_partitionwise_aggregate = on;\n")


class Script:
    """A psql script made of numbered steps, and the outcome of each once it has run.

    After every step psql echoes whether it failed, so results and errors come back on one
    stream, in order.
    """

    def __init__(self):
        self.lines = [
            "\\set QUIET on",
            "\\pset tuples_only on",
            "\\pset format unaligned",
            "\\pset null '%s'" % NULL,
            "SET client_min_messages = warning;",
        ]
        self.count = 0

    def run_quietly(self, sql):
        """Adds setup SQL whose outcome is not looked at."""
        self.lines.append(sql)

    def step(self, sql):
        """Adds one statement and returns the number its outcome will have."""
        self.count += 1
        self.lines.append("\\echo @@begin %d" % self.count)
        self.lines.append(sql if sql.rstrip().endswith(";") or sql.startswith("\\") else sql + ";")
        self.lines.append("\\echo @@end :ERROR :SQLSTATE")
        self.lines.append("\\echo @@message :LAST_ERROR_MESSAGE")
        return self.count

    def execute(self, connection):
        """Runs the script and returns {step: ("ok", [rows]) or ("error", message)}."""
        with tempfile.TemporaryDirectory() as folder:
            path = pathlib.Path(folder) / "check.sql"
            path.write_text("\n".join(self.lines) + "\n", encoding="utf-8")
            env = dict(os.environ, PGCLIENTENCODING="UTF8")
            done = subprocess.run(
                ["psql", "-X", "-v", "ON_ERROR_STOP=0", "-f", str(path), connection],
                stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, env=env)
        if done.returncode != 0:
            raise SystemExit("psql failed with exit code %d" % done.returncode)
        outcomes, step, rows, failed = {}, None, [], False
        for line in done.stdout.decode("utf-8").split("\n"):
            if line.startswith("@@begin "):
                step, rows = int(line.split()[1]), []
            elif line.startswith("@@end "):
                failed = line.split()[1] == "true"
            elif line.startswith("@@message"):
                if step is not None:
                    outcomes[step] = ("error", line[len("@@message "):]) if failed else ("ok", rows)
                step = None
            elif step is not None:
                rows.append(line)
        if len(outcomes) != self.count:
            raise SystemExit("psql answered %d of %d steps" % (len(outcomes), self.count))
        return outcomes


# ---------------------------------------------------------------------------------------------
# SQL literals and result spellings
# ---------------------------------------------------------------------------------------------

def parse_double(text):
    if text in ("NaN", "Infinity", "-Infinity"):
        return float(text.replace("Infinity", "inf"))
    return float.fromhex(text)


def double_literal(text, sql_type="double precision"):
    # repr gives the shortest decimal that reads back as the same double, and PostgreSQL's input
    # is correctly rounded, so the column holds exactly this value. The engine cases check that:
    # a wrong value here would land in another bucket.
    value = parse_double(text)
    if value != value:
        return "'NaN'::%s" % sql_type
    if value in (float("inf"), float("-inf")):
        return "'%sInfinity'::%s" % ("-" if value < 0 else "", sql_type)
    return "'%r'::%s" % (value, sql_type)


def sketch_literal(text):
    return "'\\x%s'::bytea" % text.replace(" ", "")


def text_literal(text):
    out = []
    for ch in text:
        if ch == "'":
            out.append("''")
        elif ch == "\\":
            out.append("\\\\")
        elif ord(ch) < 32 or ord(ch) == 127:
            out.append("\\x%02x" % ord(ch))
        else:
            out.append(ch)
    return "E'%s'::text" % "".join(out)


def value_literal(case_type, value):
    column = column_type(case_type)
    if value is None:
        return "NULL::%s" % column
    if case_type in ("smallint", "integer", "bigint"):
        return "'%d'::%s" % (int(value), column)
    if case_type in ("real", "double"):
        return double_literal(value, column)
    if case_type == "sketch":
        return sketch_literal(value)
    return "'%s'::%s" % (value, column)


def quantile_literal(q, several):
    """The q of a percentile case: one double, or an array of them for the plural function."""
    if q is None:
        return "NULL"
    if several:
        return "ARRAY[%s]::double precision[]" % ", ".join(
            "NULL" if e is None else double_literal(e) for e in q)
    return double_literal(q)


def column_type(case_type):
    if case_type in COLUMN_TYPES:
        return COLUMN_TYPES[case_type]
    decimal = DECIMAL.match(case_type)
    if decimal:
        return "numeric(%s,%s)" % decimal.groups()
    raise SystemExit("unknown column type %r" % case_type)


def render(kind, expression):
    """SQL that prints a result of this kind exactly."""
    if kind == "sketch":
        return "encode((%s)::bytea, 'hex')" % expression
    if kind == "double":
        return "encode(float8send(%s), 'hex')" % expression
    if kind == "text":
        return "encode(convert_to(%s, 'UTF8'), 'hex')" % expression
    if isinstance(kind, tuple):
        # A row is read field by field, by name, after whether the row itself is NULL.
        _, of, names = kind
        fields = ["coalesce(%s, 'null')" % (
            "encode(float8send((r).%s), 'hex')" % name if of == "double" else "((r).%s)::text" % name)
            for name in names]
        return ("(SELECT (r IS NULL)::text || '|' || %s FROM (SELECT %s AS r) AS one)"
                % (" || '|' || ".join(fields), expression))
    if kind == "doubles":
        return ("(SELECT CASE WHEN r IS NULL THEN NULL ELSE '[' || coalesce((SELECT string_agg("
                "coalesce(encode(float8send(e), 'hex'), 'null'), ',' ORDER BY i) "
                "FROM unnest(r) WITH ORDINALITY AS u(e, i)), '') || ']' END "
                "FROM (SELECT %s AS r) AS one)" % expression)
    return "(%s)::text" % expression


def expected(kind, want):
    """The line PostgreSQL prints for an expected result."""
    if isinstance(kind, tuple):
        _, of, names = kind
        if want is None:
            return "|".join(["true"] + ["null"] * len(names))
        if set(want) != set(names):
            raise SystemExit("a result has fields %s, expected %s" % (sorted(want), names))
        return "|".join(["false"] + [
            "null" if want[name] is None
            else expected("double", want[name]) if of == "double" else str(int(want[name]))
            for name in names])
    if want is None:
        return NULL
    if kind == "sketch":
        return want.replace(" ", "").lower()
    if kind == "double":
        return struct.pack(">d", float.fromhex(want)).hex()
    if kind == "text":
        return want.encode("utf-8").hex()
    if kind == "doubles":
        return "[%s]" % ",".join("null" if w is None else expected("double", w) for w in want)
    return str(want)


# ---------------------------------------------------------------------------------------------
# The engine suite
# ---------------------------------------------------------------------------------------------

def aggregate_steps(script, number, case):
    """Adds one aggregate case, five ways. Returns [(way, step)]."""
    column = column_type(case["type"])
    level = case.get("accuracy_level")
    plain, parts = "%s.a%d" % (SCHEMA, number), "%s.p%d" % (SCHEMA, number)
    function = case["function"]
    percentile = function.startswith("euler_approx_")
    several = function == "euler_approx_percentiles"
    if percentile != (("q" in case) != ("q_rows" in case)):
        raise SystemExit("%s: a percentile case has q or q_rows, and no other case" % case["id"])
    q_type = "double precision[]" if several else "double precision"
    columns = "(ord integer, v %s, lvl integer, q %s)" % (column, q_type)
    script.run_quietly("CREATE TABLE %s %s;" % (plain, columns))
    script.run_quietly("CREATE TABLE %s %s PARTITION BY HASH (ord);" % (parts, columns))
    for i in range(3):
        script.run_quietly("CREATE TABLE %s_%d PARTITION OF %s FOR VALUES WITH (MODULUS 3, "
                           "REMAINDER %d);" % (parts, i, parts, i))
    rows = []
    for i, value in enumerate(case["values"]):
        row_level = str(level[i]) if isinstance(level, list) else "NULL"
        row_q = quantile_literal(case["q_rows"][i], several) if "q_rows" in case else "NULL"
        rows.append("(%d, %s, %s, %s)" % (i, value_literal(case["type"], value), row_level, row_q))
    if rows:
        script.run_quietly("INSERT INTO %s VALUES %s;" % (plain, ", ".join(rows)))
        script.run_quietly("INSERT INTO %s SELECT * FROM %s;" % (parts, plain))

    value = "v::eulersketch" if case["type"] == "sketch" else "v"
    if "q_rows" in case:
        value += ", q"  # read from a column, which is an error
    elif percentile:
        value += ", " + quantile_literal(case["q"], several)
    if "accuracy_level" not in case:
        arguments = value
    elif level is None:
        arguments = value + ", NULL"
    elif isinstance(level, list):
        arguments = value + ", lvl"
    else:
        arguments = "%s, %d" % (value, int(level))
    kind = AGGREGATES[function]

    def query(order, table):
        return "SELECT %s FROM %s" % (render(kind, "%s(%s%s)" % (function, arguments, order)),
                                      table)

    steps = []
    script.run_quietly(SERIAL)
    steps.append(("as it stands", script.step(query("", plain))))
    steps.append(("rows in order", script.step(query(" ORDER BY ord", plain))))
    steps.append(("rows reversed", script.step(query(" ORDER BY ord DESC", plain))))
    script.run_quietly(PARALLEL)
    steps.append(("parallel workers", script.step(query("", plain))))
    script.run_quietly(PARTITIONED)
    steps.append(("partitions", script.step(query("", parts))))
    return steps


def scalar_steps(script, number, case):
    """Adds one scalar case, with constant arguments and with arguments from a table."""
    kinds, _ = SCALARS[case["function"]]
    if len(kinds) != len(case["args"]):
        raise SystemExit("%s: wrong number of arguments" % case["id"])
    literals = []
    for kind, argument in zip(kinds, case["args"]):
        if argument is None:
            literals.append("NULL::%s" % ARGUMENT_TYPES[kind])
        elif kind == "sketch":
            literals.append(sketch_literal(argument))
        elif kind == "double":
            literals.append(double_literal(argument))
        elif kind == "doubles":
            elements = ["NULL" if q is None else double_literal(q) for q in argument]
            literals.append("ARRAY[%s]::double precision[]" % ", ".join(elements))
        else:
            literals.append(text_literal(argument))
    table = "%s.s%d" % (SCHEMA, number)
    names = ["a%d" % i for i in range(len(kinds))]
    script.run_quietly("CREATE TABLE %s (%s);" % (table, ", ".join(
        "%s %s" % (name, ARGUMENT_TYPES[kind]) for name, kind in zip(names, kinds))))
    script.run_quietly("INSERT INTO %s VALUES (%s);" % (table, ", ".join(literals)))

    def call(arguments):
        cast = ["%s::eulersketch" % a if kind == "sketch" else a
                for a, kind in zip(arguments, kinds)]
        return "%s(%s)" % (case["function"], ", ".join(cast))

    result = SCALARS[case["function"]][1]
    script.run_quietly(SERIAL)
    return [
        ("constants", script.step("SELECT %s" % render(result, call(literals)))),
        ("columns", script.step("SELECT %s FROM %s" % (render(result, call(names)), table))),
    ]


def judge(outcome, want_line, want_error):
    """None when a step's outcome is the expected one, else what went wrong."""
    state, detail = outcome
    if want_error is not None:
        if state != "error":
            return "expected error %s but got %r" % (want_error, detail)
        found = CODE.search(detail)
        if not found or found.group(1) != want_error:
            return "expected error %s, got: %s" % (want_error, detail)
        return None
    if state == "error":
        return "expected %s but the query failed: %s" % (want_line, detail)
    if detail != [want_line]:
        return "expected %s, got %r" % (want_line, detail)
    return None


def engine_suite(script):
    """Adds every engine case. Returns ([(case, kind, steps)], tinyint cases left out, ids of
    cases left out because the type checks the bytes)."""
    planned, left_out, by_type = [], 0, []
    files = sorted(ENGINE_DIR.glob("*.json"))
    if not files:
        raise SystemExit("no case files in %s" % ENGINE_DIR)
    number = 0
    for path in files:
        envelope = json.loads(path.read_text(encoding="utf-8"))
        if (envelope.get("suite"), envelope.get("format"), envelope.get("sketch_version")) != (
                "eulersketch-engine-conformance", 2, 1):
            raise SystemExit("%s: not an engine suite file of format 2" % path)
        for case in envelope["cases"]:
            number += 1
            op = case.get("op")
            if op not in CASE_KEYS or set(case) - CASE_KEYS[op]:
                raise SystemExit("%s: unknown op or key" % case.get("id"))
            if set(case["expect"]) not in ({"result"}, {"error"}):
                raise SystemExit("%s: expect must hold result or error" % case["id"])
            if op == "aggregate":
                if case["function"] not in AGGREGATES:
                    raise SystemExit("%s: unknown function" % case["id"])
                if case["type"] == "tinyint":
                    left_out += 1  # PostgreSQL has no one-byte integer type.
                    continue
                planned.append((case, AGGREGATES[case["function"]],
                                aggregate_steps(script, number, case)))
            else:
                if case["function"] not in SCALARS:
                    raise SystemExit("%s: unknown function" % case["id"])
                if case["id"] in CHECKED_BY_THE_TYPE:
                    by_type.append(case["id"])
                    continue
                kind = SCALARS[case["function"]][1]
                planned.append((case, kind, scalar_steps(script, number, case)))
    return planned, left_out, by_type


# ---------------------------------------------------------------------------------------------
# The library suite's decode and text cases, through the eulersketch type
# ---------------------------------------------------------------------------------------------

def type_suite(script):
    """Returns [(id, step, expected line or None, True if an error is expected)]."""
    planned = []
    for name in ("accept", "reject", "text"):
        envelope = json.loads((SUITE_DIR / (name + ".json")).read_text(encoding="utf-8"))
        for case in envelope["cases"]:
            expect = case["expect"]
            if case["op"] == "decode":
                sql = render("sketch", sketch_literal(case["sketch"]) + "::eulersketch")
                want = expect.get("canonical")
            elif case["op"] == "to_text":
                sql = render("text", "(%s::eulersketch)::text" % sketch_literal(case["sketch"]))
                want = expect.get("text")
                want = None if want is None else want.encode("utf-8").hex()
            elif case["op"] == "from_text":
                if "\x00" in case["text"]:
                    continue  # PostgreSQL text cannot hold a NUL.
                sql = render("sketch", "%s::eulersketch" % text_literal(case["text"]))
                want = expect.get("canonical")
            else:
                raise SystemExit("%s: unknown op" % case["id"])
            if "error" not in expect and case["op"] != "to_text":
                want = want.replace(" ", "").lower()
            planned.append((case["id"], script.step("SELECT " + sql), want, "error" in expect))
    return planned


# ---------------------------------------------------------------------------------------------
# The extension's own tests
# ---------------------------------------------------------------------------------------------

WORKED = "012a1001040005007c0207012800"
WORKED_TEXT = "ASoQAQQABQB8AgcBKAA="


def own_tests(script, binary_file):
    """Returns [(name, step, expected rows, or an error code or SQLSTATE after 'error:')]."""
    s = SCHEMA
    tests = []

    def test(name, sql, want):
        tests.append((name, script.step(sql), want))

    script.run_quietly(SERIAL)

    # The type prints and parses the text form, and casts to and from bytea.
    test("type prints Base64", "SELECT '\\x%s'::bytea::eulersketch" % WORKED, [WORKED_TEXT])
    test("type parses Base64", "SELECT encode('%s'::eulersketch::bytea, 'hex')" % WORKED_TEXT,
         [WORKED])
    test("type input ignores spaces and line breaks",
         "SELECT E' ASoQAQQA\\nBQB8 AgcB\\r\\nKAA= '::eulersketch", [WORKED_TEXT])
    test("type input stores canonical bytes",
         "SELECT encode('AQQQAQABAQ=='::eulersketch::bytea, 'hex')", ["010210010000"])
    test("type input rejects bad text", "SELECT 'not a sketch'::eulersketch", "error:22P02")
    test("cast from bytea rejects bad bytes", "SELECT '\\x00'::bytea::eulersketch",
         "error:22P03")
    test("bad bytes fail at the cast, whatever else the call holds",
         "SELECT euler_sketch_quantile('\\x020010'::bytea::eulersketch, NULL)",
         "error:malformed_sketch")
    test("bytea is not accepted without a cast", "SELECT euler_sketch_count('\\x010010'::bytea)",
         "error:42883")
    test("text is not accepted without a cast",
         "SELECT euler_sketch_count('AQAQ'::text)", "error:42883")
    test("an untyped literal is read as a sketch", "SELECT euler_sketch_count('%s')" % WORKED_TEXT,
         ["10"])

    # A stored column: assignment from bytea and text literals, and binary COPY both ways.
    script.run_quietly("CREATE TABLE %s.stored (id integer, sketch eulersketch);" % s)
    test("a bytea is assigned to a column", "INSERT INTO %s.stored VALUES "
         "(1, '\\x%s'::bytea), (2, 'AQAQ'), (3, NULL) RETURNING id" % (s, WORKED), ["1", "2", "3"])
    test("a bad bytea is not assigned",
         "INSERT INTO %s.stored VALUES (4, '\\x0100'::bytea)" % s, "error:malformed_sketch")
    test("a column reads back", "SELECT id, sketch, euler_sketch_count(sketch) FROM %s.stored "
         "ORDER BY id" % s, ["1|%s|10" % WORKED_TEXT, "2|AQAQ|0", "3|%s|%s" % (NULL, NULL)])
    test("merge_agg over a column",
         "SELECT euler_sketch_merge_agg(sketch) FROM %s.stored" % s, [WORKED_TEXT])
    script.run_quietly("CREATE TABLE %s.copied (LIKE %s.stored);" % (s, s))
    test("binary copy out", "\\copy %s.stored TO '%s' WITH (FORMAT binary)" % (s, binary_file), [])
    test("binary copy in", "\\copy %s.copied FROM '%s' WITH (FORMAT binary)" % (s, binary_file),
         [])
    test("binary copy keeps every sketch", "SELECT count(*) FROM %s.stored AS a JOIN %s.copied "
         "AS b USING (id) WHERE a.sketch::bytea IS NOT DISTINCT FROM b.sketch::bytea" % (s, s),
         ["3"])
    test("the default text cast is the text form", "SELECT sketch::text = "
         "euler_sketch_to_text(sketch) FROM %s.stored WHERE id = 1" % s, ["t"])

    # The accuracy level: a constant, a folded expression or a query parameter, never a column.
    script.run_quietly("CREATE TABLE %s.numbers AS SELECT g AS ord, g::double precision AS v, "
                       "7 AS lvl, g %% 3 + 1 AS mixed FROM generate_series(1, 10) AS g;" % s)
    script.run_quietly("CREATE TABLE %s.nothing (v double precision, lvl integer);" % s)
    level_of = "SELECT euler_sketch_accuracy_level(euler_sketch_agg(v, %s)) FROM " + s + ".%s"
    test("level: default is 5",
         "SELECT euler_sketch_accuracy_level(euler_sketch_agg(v)) FROM %s.numbers" % s, ["5"])
    test("level: a constant expression", level_of % ("2 + 3 * 2", "numbers"), ["8"])
    test("level: a smallint constant", level_of % ("3::smallint", "numbers"), ["3"])
    test("level: a bigint is not a level", level_of % ("3::bigint", "numbers"), "error:42883")
    test("level: a column whose rows agree is still an error", level_of % ("lvl", "numbers"),
         "error:invalid_accuracy_level")
    test("level: an expression over a column is an error", level_of % ("lvl - ord + ord",
         "numbers"), "error:invalid_accuracy_level")
    test("level: a subquery is not a constant", level_of % ("(SELECT 7)", "numbers"),
         "error:invalid_accuracy_level")
    test("level: only looked at when a row arrives", level_of % ("lvl", "nothing"), [NULL])
    test("level: 0", level_of % ("0", "numbers"), "error:invalid_accuracy_level")
    test("level: negative", level_of % ("-1", "numbers"), "error:invalid_accuracy_level")
    script.run_quietly("PREPARE with_level(integer) AS %s;" % (level_of % ("$1", "numbers")))
    test("level: a query parameter", "EXECUTE with_level(9)", ["9"])
    script.run_quietly("SET plan_cache_mode = force_generic_plan;")
    test("level: a query parameter in a generic plan", "EXECUTE with_level(11)", ["11"])
    test("level: a bad query parameter", "EXECUTE with_level(17)", "error:invalid_accuracy_level")
    script.run_quietly("RESET plan_cache_mode;")
    test("level: grouped", "SELECT mixed, euler_sketch_accuracy_level(euler_sketch_agg(v, 2)), "
         "euler_sketch_count(euler_sketch_agg(v)) FROM %s.numbers GROUP BY mixed ORDER BY mixed"
         % s, ["1|2|3", "2|2|4", "3|2|3"])

    # As a window function PostgreSQL does not show the function its arguments, so there the
    # rows must agree, as in Trino.
    test("window: running sketches", "SELECT string_agg(euler_sketch_count(w)::text, ',' ORDER BY "
         "ord) FROM (SELECT ord, euler_sketch_agg(v) OVER (ORDER BY ord) AS w FROM %s.numbers) "
         "AS x" % s, ["1,2,3,4,5,6,7,8,9,10"])
    test("window: a level column whose rows agree", "SELECT DISTINCT euler_sketch_accuracy_level("
         "euler_sketch_agg(v, lvl) OVER ()) FROM %s.numbers" % s, ["7"])
    test("window: a level column that varies", "SELECT euler_sketch_agg(v, mixed) OVER () FROM "
         "%s.numbers" % s, "error:invalid_accuracy_level")
    test("window: merge_agg", "SELECT DISTINCT euler_sketch_count(euler_sketch_merge_agg(sketch) "
         "OVER ()) FROM %s.stored" % s, ["10"])
    test("a transition function is not callable on its own",
         "SELECT euler_sketch_agg_float8(NULL, 1.0)", "error:0A000")

    # A percentile in one call is the quantile of the sketch euler_sketch_agg builds. q is a
    # constant like the level: a literal of any numeric type, a folded expression or a parameter.
    def same_as_quantile(arguments, q, level=""):
        return ("SELECT euler_approx_percentile(v, %s) = euler_sketch_quantile(euler_sketch_agg(v%s"
                "), %s) FROM %s.numbers" % (arguments, level, q, s))

    percentile_of = "SELECT euler_approx_percentile(v, %s) FROM " + s + ".%s"
    test("percentile: a numeric literal", same_as_quantile("0.5", "0.5"), ["t"])
    test("percentile: a constant expression", same_as_quantile("1.0 / 4", "0.25"), ["t"])
    test("percentile: an integer literal", same_as_quantile("1", "1.0"), ["t"])
    test("percentile: with a level", same_as_quantile("0.9, 9", "0.9", ", 9"), ["t"])
    test("percentile: a column whose rows agree is still an error",
         percentile_of % ("lvl / 14.0", "numbers"), "error:invalid_quantile")
    test("percentile: a subquery is not a constant", percentile_of % ("(SELECT 0.5)", "numbers"),
         "error:invalid_quantile")
    test("percentile: a percentage is not a fraction", percentile_of % ("50", "numbers"),
         "error:invalid_quantile")
    test("percentile: q is only looked at when a row arrives",
         "SELECT euler_approx_percentile(v, lvl::double precision) FROM %s.nothing" % s, [NULL])
    test("percentile: a level column is an error",
         "SELECT euler_approx_percentile(v, 0.5, lvl) FROM %s.numbers" % s,
         "error:invalid_accuracy_level")
    script.run_quietly("PREPARE with_q(double precision) AS %s;"
                       % same_as_quantile("$1", "$1"))
    test("percentile: a query parameter", "EXECUTE with_q(0.75)", ["t"])
    script.run_quietly("SET plan_cache_mode = force_generic_plan;")
    test("percentile: a query parameter in a generic plan", "EXECUTE with_q(0.1)", ["t"])
    test("percentile: a bad query parameter", "EXECUTE with_q(1.5)", "error:invalid_quantile")
    script.run_quietly("RESET plan_cache_mode;")
    test("percentile: every numeric type", "SELECT count(DISTINCT p) FROM (SELECT unnest(ARRAY["
         "euler_approx_percentile(ord::smallint, 0.5), euler_approx_percentile(ord::integer, 0.5), "
         "euler_approx_percentile(ord::bigint, 0.5), euler_approx_percentile(ord::real, 0.5), "
         "euler_approx_percentile(ord::numeric, 0.5), euler_approx_percentile(v, 0.5)]) AS p "
         "FROM %s.numbers) AS x" % s, ["1"])
    test("percentile: grouped", "SELECT mixed, euler_approx_percentile(v, 1.0) = "
         "euler_sketch_quantile(euler_sketch_agg(v), 1.0) FROM %s.numbers GROUP BY mixed "
         "ORDER BY mixed" % s, ["1|t", "2|t", "3|t"])
    test("percentiles: a numeric array literal", "SELECT euler_approx_percentiles(v, ARRAY[0.1, "
         "NULL, 0.9]) = euler_sketch_quantiles(euler_sketch_agg(v), ARRAY[0.1, NULL, 0.9]) "
         "FROM %s.numbers" % s, ["t"])
    test("percentiles: a text array literal with a level", "SELECT euler_approx_percentiles(v, "
         "'{0.5,1}', 3) = euler_sketch_quantiles(euler_sketch_agg(v, 3), '{0.5,1}') "
         "FROM %s.numbers" % s, ["t"])
    test("percentiles: an empty array", "SELECT euler_approx_percentiles(v, "
         "'{}'::double precision[]) FROM %s.numbers" % s, ["{}"])
    test("percentiles: an array built from a column is an error", "SELECT "
         "euler_approx_percentiles(v, ARRAY[lvl / 14.0]) FROM %s.numbers" % s,
         "error:invalid_quantile")
    test("percentiles: a two-dimensional array", "SELECT euler_approx_percentiles(v, "
         "'{{0.1,0.2},{0.3,0.4}}') FROM %s.numbers" % s, "error:invalid_quantile")
    test("window: a running percentile", "SELECT bool_and(p = euler_sketch_quantile(w, 0.5)) FROM "
         "(SELECT euler_approx_percentile(v, 0.5) OVER (ORDER BY ord) AS p, euler_sketch_agg(v) "
         "OVER (ORDER BY ord) AS w FROM %s.numbers) AS x" % s, ["t"])
    test("window: a q column whose rows agree", "SELECT DISTINCT euler_approx_percentile(v, "
         "lvl / 14.0) OVER () = (SELECT euler_approx_percentile(v, 0.5) FROM %s.numbers) "
         "FROM %s.numbers" % (s, s), ["t"])
    test("window: a q column that varies", "SELECT euler_approx_percentile(v, mixed / 4.0) "
         "OVER () FROM %s.numbers" % s, "error:invalid_quantile")
    test("window: an array column that varies", "SELECT euler_approx_percentiles(v, "
         "ARRAY[mixed / 4.0]) OVER () FROM %s.numbers" % s, "error:invalid_quantile")
    test("a percentile transition function is not callable on its own",
         "SELECT euler_approx_percentile_float8(NULL, 1.0, 0.5)", "error:0A000")

    # A result with several fields is a row whose columns have the spec's names.
    worked = "'%s'::eulersketch" % WORKED_TEXT
    test("row: one field by name", "SELECT (euler_sketch_rank_bounds(%s, 'Infinity')).upper"
         % worked, ["1"])
    test("row: every field as a column", "SELECT lower, upper FROM "
         "euler_sketch_count_between_bounds(%s, NULL, NULL)" % worked, ["10|10"])
    for function, arguments, names in (
            ("rank_bounds", "%s, 1.0", "lower,upper"),
            ("count_between_bounds", "%s, 1.0, 2.0", "lower,upper"),
            ("quantile_with_bounds", "%s, 0.5",
             "value,value_lower,value_upper,rank_lower,rank_upper"),
            ("sum_with_bounds", "%s", "value,lower,upper"),
            ("mean_with_bounds", "%s", "value,lower,upper"),
            ("ab_mann_whitney", "%s, 'AQAQ'",
             "probability,probability_lower,probability_upper,p_value"),
            ("ab_threshold_test", "%s, 'AQAQ', 1.0", "share_a,share_b,p_value")):
        test("row: the columns of euler_sketch_%s" % function,
             "SELECT string_agg(key, ',' ORDER BY ordinality) FROM json_object_keys(to_json("
             "(SELECT r FROM euler_sketch_%s(%s) AS r))) WITH ORDINALITY AS k(key, ordinality)"
             % (function, arguments % worked), [names])
    test("row: a NULL sketch gives a NULL row", "SELECT euler_sketch_count_between_bounds(NULL, "
         "1.0, 2.0) IS NULL, euler_sketch_sum_with_bounds(NULL) IS NULL", ["t|t"])
    test("row: an empty sketch gives a NULL row", "SELECT euler_sketch_mean_with_bounds('AQAQ') "
         "IS NULL, euler_sketch_ab_mann_whitney(%s, 'AQAQ') IS NULL" % worked, ["t|t"])
    test("row: the bounds hold the estimate", "SELECT lower <= value AND value <= upper AND "
         "value = euler_sketch_sum(sk) FROM (SELECT euler_sketch_agg(v) AS sk FROM %s.numbers) "
         "AS x, LATERAL euler_sketch_sum_with_bounds(sk)" % s, ["t"])
    test("subtract undoes merge", "SELECT euler_sketch_subtract(euler_sketch_merge(a, b), b)"
         "::bytea = a::bytea FROM (SELECT euler_sketch_agg(v) FILTER (WHERE ord <= 4) AS a, "
         "euler_sketch_agg(v) FILTER (WHERE ord > 4) AS b FROM %s.numbers) AS x" % s, ["t"])
    test("subtract: more than was there", "SELECT euler_sketch_subtract('AQAQ', %s)" % worked,
         "error:negative_count")
    test("tests: the same sample on both sides", "SELECT probability, p_value FROM "
         "euler_sketch_ab_mann_whitney(%s, %s)" % (worked, worked), ["0.5|1"])

    # numeric has no fixed width: digits beyond any double, NaN and the infinities.
    def numerics(values):
        return ("SELECT %s FROM (VALUES %s) AS t(v)"
                % (render("sketch", "euler_sketch_agg(v)"),
                   ", ".join("('%s'::numeric)" % v for v in values)))

    def doubles(values):
        return ("SELECT %s FROM (VALUES %s) AS t(v)"
                % (render("sketch", "euler_sketch_agg(v)"),
                   ", ".join("('%s'::double precision)" % v for v in values)))

    pairs = [
        ("numeric: NaN and infinities are skipped", ["1.5", "NaN", "Infinity", "-Infinity"],
         ["1.5"]),
        ("numeric: too large for a double is skipped", ["1" + "0" * 400, "-1" + "0" * 400, "2"],
         ["2"]),
        ("numeric: too small counts as zero", ["0." + "0" * 400 + "1", "3"], ["0", "3"]),
        ("numeric: 2^53 + 1 rounds to even", ["9007199254740993"], ["9007199254740992"]),
        ("numeric: fifty digits", ["12345678901234567890123456789012345678901234567890"],
         ["1.2345678901234568e49"]),
        ("numeric: a long fraction", ["0.1000000000000000055511151231257827021181583404541015625"],
         ["0.1"]),
    ]
    for name, numeric_values, double_values in pairs:
        tests.append((name, script.step(numerics(numeric_values)),
                      ("same", script.step(doubles(double_values)))))
    test("numeric: only uncountable values give NULL", numerics(["NaN", "Infinity"]), [NULL])
    test("bigint: 2^53 + 1 rounds to even", "SELECT %s = %s FROM (VALUES (9007199254740993::bigint, "
         "9007199254740992::double precision)) AS t(a, b)" % (
             render("sketch", "euler_sketch_agg(a)"), render("sketch", "euler_sketch_agg(b)")),
         ["t"])

    # A multi-dimensional quantile array has no single order.
    test("quantiles: a two-dimensional array", "SELECT euler_sketch_quantiles('AQAQ', "
         "'{{0.1,0.2},{0.3,0.4}}')", "error:invalid_quantile")

    # Many rows, split for real across parallel workers and across partitions: the same bytes as
    # one process reading them all, because merges are exact.
    script.run_quietly(
        "CREATE TABLE %s.big (grp integer, v double precision) PARTITION BY HASH (grp);" % s)
    for i in range(4):
        script.run_quietly("CREATE TABLE %s.big_%d PARTITION OF %s.big FOR VALUES WITH (MODULUS 4,"
                           " REMAINDER %d);" % (s, i, s, i))
    script.run_quietly("INSERT INTO %s.big SELECT g %% 50, exp((g %% 9973) / 500.0) * "
                       "(CASE WHEN g %% 7 = 0 THEN -1 ELSE 1 END) "
                       "FROM generate_series(1, 200000) AS g;" % s)
    script.run_quietly("ANALYZE %s.big;" % s)
    whole = "SELECT md5(euler_sketch_agg(v, 9)::bytea) FROM %s.big" % s
    percentile = ("SELECT euler_approx_percentile(v, 0.99, 9), euler_approx_percentiles(v, "
                  "ARRAY[0, 0.5, NULL, 1]) FROM %s.big" % s)
    grouped = ("SELECT md5(string_agg(sk::text, ',' ORDER BY grp)) FROM (SELECT grp, "
               "euler_sketch_agg(v) AS sk FROM %s.big GROUP BY grp) AS g" % s)
    script.run_quietly("CREATE TABLE %s.daily AS %s;" % (s, " UNION ALL ".join(
        "SELECT grp, d, euler_sketch_agg(v, %d) AS sk FROM (SELECT grp, v, "
        "(abs(v)::bigint %% 40)::integer AS d FROM %s.big) AS x WHERE d %% 3 = %d GROUP BY grp, d"
        % (4 + i, s, i) for i in range(3))))
    script.run_quietly("ANALYZE %s.daily;" % s)
    merged = "SELECT md5(euler_sketch_merge_agg(sk)::bytea) FROM %s.daily" % s
    for name, query in (("build", whole), ("grouped build", grouped), ("merge", merged),
                        ("percentile", percentile)):
        script.run_quietly(SERIAL)
        base = script.step(query)
        tests.append(("big %s: one process" % name, base, "any"))
        script.run_quietly(PARALLEL)
        tests.append(("big %s: parallel workers" % name, script.step(query), ("same", base)))
        script.run_quietly(PARTITIONED)
        tests.append(("big %s: partitions" % name, script.step(query), ("same", base)))
    script.run_quietly(SERIAL)
    test("the big percentiles are the big sketch's quantiles",
         "SELECT (%s) = (SELECT (euler_sketch_quantile(euler_sketch_agg(v, 9), 0.99), "
         "euler_sketch_quantiles(euler_sketch_agg(v), ARRAY[0, 0.5, NULL, 1])) FROM %s.big)"
         % (percentile.replace("SELECT ", "SELECT (", 1).replace(" FROM", ") FROM", 1), s), ["t"])
    test("merging the daily sketches equals building at the coarsest level",
         "SELECT (SELECT euler_sketch_merge_agg(sk)::bytea FROM %s.daily) = "
         "(SELECT euler_sketch_agg(v, 4)::bytea FROM %s.big)" % (s, s), ["t"])

    # The plans really are split the way the tests above assume.
    script.run_quietly(PARALLEL)
    tests.append(("the parallel plan sends partial states between processes",
                  script.step("EXPLAIN (COSTS OFF) " + whole),
                  ("plan", ["Finalize Aggregate", "Gather", "Partial Aggregate"])))
    tests.append(("the parallel merge plan does too",
                  script.step("EXPLAIN (COSTS OFF) " + merged),
                  ("plan", ["Finalize Aggregate", "Gather", "Partial Aggregate"])))
    tests.append(("the parallel percentile plan does too",
                  script.step("EXPLAIN (COSTS OFF) " + percentile),
                  ("plan", ["Finalize Aggregate", "Gather", "Partial Aggregate"])))
    script.run_quietly(PARTITIONED)
    tests.append(("the partitioned plan combines one partial state per partition",
                  script.step("EXPLAIN (COSTS OFF) " + whole),
                  ("plan", ["Finalize Aggregate", "Append", "Partial Aggregate"])))
    script.run_quietly(SERIAL)
    return tests


def judge_own(name, outcomes, step, want):
    state, detail = outcomes[step]
    if isinstance(want, str) and want.startswith("error:"):
        code = want[len("error:"):]
        if state != "error":
            return "expected an error but got %r" % (detail,)
        return None  # the code is checked by the caller, which knows the SQLSTATE
    if state == "error":
        return "failed: %s" % detail
    if want == "any":
        return None if len(detail) == 1 else "expected one row, got %r" % (detail,)
    if isinstance(want, tuple) and want[0] == "same":
        other = outcomes[want[1]]
        return None if other == (state, detail) else "got %r, the other way gave %r" % (
            detail, other[1])
    if isinstance(want, tuple) and want[0] == "plan":
        plan = "\n".join(detail)
        missing = [node for node in want[1] if node not in plan]
        return "the plan has no %s:\n%s" % (missing, plan) if missing else None
    return None if detail == want else "expected %r, got %r" % (want, detail)


# ---------------------------------------------------------------------------------------------

def main():
    if len(sys.argv) != 2:
        raise SystemExit(__doc__)
    connection = sys.argv[1]

    script = Script()
    script.run_quietly("CREATE EXTENSION IF NOT EXISTS eulersketch;")
    script.run_quietly("DROP SCHEMA IF EXISTS %s CASCADE;" % SCHEMA)
    script.run_quietly("CREATE SCHEMA %s;" % SCHEMA)
    version_step = script.step("SHOW server_version")
    functions_step = script.step(
        "SELECT count(DISTINCT p.proname) FROM pg_proc AS p JOIN pg_depend AS d ON d.objid = p.oid "
        "JOIN pg_extension AS e ON e.oid = d.refobjid WHERE e.extname = 'eulersketch' "
        "AND d.deptype = 'e' AND p.proname IN (%s)"
        % ", ".join("'%s'" % f for f in list(SCALARS) + list(AGGREGATES)))
    engine, left_out, by_type = engine_suite(script)
    types = type_suite(script)
    with tempfile.TemporaryDirectory() as folder:
        own = own_tests(script, os.path.join(folder, "sketches.bin"))
        script.run_quietly("DROP SCHEMA %s CASCADE;" % SCHEMA)
        outcomes = script.execute(connection)

    if outcomes[version_step][0] != "ok":
        raise SystemExit("cannot query the server: %s" % outcomes[version_step][1])
    version = outcomes[version_step][1][0]
    if outcomes[functions_step] != ("ok", ["22"]):
        raise SystemExit("expected the twenty-two functions, the server answered %r"
                         % (outcomes[functions_step],))

    failures = []
    engine_passed = 0
    for case, kind, steps in engine:
        expect = case["expect"]
        want_error = expect.get("error")
        want_line = None if want_error else expected(kind, expect["result"])
        problems = ["%s (%s): %s" % (case["id"], way, problem) for way, step in steps
                    for problem in [judge(outcomes[step], want_line, want_error)] if problem]
        failures.extend(problems)
        engine_passed += not problems

    types_passed = 0
    for case_id, step, want, is_error in types:
        state, detail = outcomes[step]
        if is_error:
            ok = state == "error" and detail.endswith("(malformed_sketch)")
        else:
            ok = (state, detail) == ("ok", [want])
        types_passed += ok
        if not ok:
            failures.append("%s (through the type): got %r" % (case_id, (state, detail)))

    own_passed = 0
    for name, step, want in own:
        problem = judge_own(name, outcomes, step, want)
        if problem is None and isinstance(want, str) and want.startswith("error:"):
            code, message = want[len("error:"):], outcomes[step][1]
            if code.islower() and not message.endswith("(%s)" % code):
                problem = "expected error %s, got: %s" % (code, message)
        own_passed += problem is None
        if problem:
            failures.append("%s: %s" % (name, problem))

    for failure in failures:
        print("FAILED " + failure)
    print("conformance: %d engine cases passed on PostgreSQL %s, each aggregate five ways and "
          "each scalar two; left out %d of a type PostgreSQL lacks (tinyint) and %d whose "
          "malformed sketch the eulersketch type rejects first: %s"
          % (engine_passed, version, left_out, len(by_type), by_type))
    print("type: %d of the library suite's decode and text cases passed through the eulersketch "
          "type" % types_passed)
    print("extension: %d of its own tests passed" % own_passed)
    if (failures or engine_passed == 0 or types_passed == 0 or own_passed == 0
            or set(by_type) != CHECKED_BY_THE_TYPE):
        raise SystemExit(1)


if __name__ == "__main__":
    main()
