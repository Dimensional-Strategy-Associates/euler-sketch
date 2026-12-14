#!/usr/bin/env python3
"""Checks the documentation: that every example runs and every link resolves.

Uses only Python's standard library (3.9 or later). Run it from anywhere:

    python3 docs/check_examples.py structure          # links, headers, block tags, mirrored code
    python3 docs/check_examples.py python             # runs every Python example
    python3 docs/check_examples.py postgres "<conn>"  # runs every PostgreSQL example, through psql
    python3 docs/check_examples.py pyspark "<jars>"   # runs every PySpark example, in a local Spark

`pyspark` is the one mode that needs a package: the pyspark of the Spark line the plugin jar was
built for. <jars> is the plugin's jar and the core's jar, separated by a comma.

Add --record to `python`, `postgres` or `pyspark` to write the results into the pages instead of comparing.

How examples are marked, in every Markdown page:

- A fenced block's first line says what runs it:
    ```sql spark      Spark SQL, run by DocExamplesTest in spark/ (a JUnit test)
    ```sql trino      Trino SQL, run by DocExamplesTest in trino/ (a JUnit test)
    ```sql postgres   PostgreSQL, run by this script through psql
    ```python         a whole Python script, run by this script
    ```python pyspark a PySpark script, run by this script in a session named `spark` that has
                      the plugin and has run the page's ```sql spark blocks above it
    ```java           a copy of marked lines in a Java test, which the Java build runs
    ```rust           a copy of marked lines in a Rust test, which cargo test runs
    ```scala          a copy of marked lines in a Scala test source of spark/, which its build runs
  The SQL blocks of one page run in order in one session that starts with no tables. Add the
  word `error` (```sql spark error) to a block whose last statement must fail.
- A ```text block straight after an example, one blank line between, is the example's result and
  must match exactly: the rows of the last SQL statement, or what the Python script printed.
  After an `error` block it holds the error's short code.
- SQL results are written one row per line with cells joined by " | ", after a line of column
  names. A double is shown to 6 significant digits, NULL as NULL, an array in square brackets
  and a sketch as its length in bytes. Every engine's checker writes cells the same way.
- A ```java, ```rust or ```scala block is preceded by a comment naming its source,
  <!-- example: path/to/File.java#name -->, and must equal the lines between
  `// docs:begin name` and `// docs:end name` in that file, indentation aside.
- Other blocks must be tagged as what they are and are not run: ```text, ```console (shell
  commands), ```properties, ```math and ```json.

These rules hold in the pages of the usage docs and in every README: the root README and the
README of each library, plugin and extension.
"""

import decimal
import os
import re
import subprocess
import sys
import tempfile

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
FENCE = "```"
RUN_TAGS = {"sql spark", "sql trino", "sql postgres", "sql spark error", "sql trino error",
            "sql postgres error", "python", "python pyspark", "java", "rust", "scala"}
MIRRORED_TAGS = ("java", "rust", "scala")
PLAIN_TAGS = {"text", "console", "properties", "math", "json"}
# Pages written under the documentation guide: every block tagged, every page with the header.
STRICT_DIRS = ("docs/usage/", "docs/patterns/", "docs/design/")
STRICT_FILES = ("docs/USAGE.md", "docs/DESIGN.md", "CONTRIBUTING.md", "benchmarks/README.md")
# The READMEs: every block tagged and every example run, like the pages above, but with no
# standard header, since a README opens with what its package is.
README_FILES = ("README.md", "java/README.md", "rust/README.md", "python/README.md",
                "python-native/README.md", "spark/README.md", "trino/README.md",
                "postgres/README.md")
HEADER_PARTS = ("**Read this when", "**Applies to:**", "**Up:**", "**Related:**", "**Deeper:**")
# Generated tables and figures, which hold no hand-written links or examples.
SKIP_DIRS = {".git", "target", "node_modules", "__pycache__", ".venv", "figures"}


def pages():
    out = []
    for base, dirs, files in os.walk(ROOT):
        dirs[:] = sorted(d for d in dirs if d not in SKIP_DIRS)
        for f in sorted(files):
            if f.endswith(".md") or f == "llms.txt":
                out.append(os.path.relpath(os.path.join(base, f), ROOT).replace(os.sep, "/"))
    return out


def read(page):
    with open(os.path.join(ROOT, page), encoding="utf-8") as f:
        return f.read().split("\n")


def blocks(lines):
    """Yields (info, first line index, closing line index) for every fenced block."""
    i = 0
    while i < len(lines):
        s = lines[i].strip()
        if s.startswith(FENCE):
            j = i + 1
            while j < len(lines) and lines[j].strip() != FENCE:
                j += 1
            if j == len(lines):
                raise SystemExit("a fenced block is not closed at line %d" % (i + 1))
            yield s[len(FENCE):].strip(), i, j
            i = j
        i += 1


def result_block(lines, end):
    """The ```text block one blank line after a block that closes at `end`, or None."""
    if end + 2 < len(lines) and lines[end + 1].strip() == "" and lines[end + 2].strip() == FENCE + "text":
        j = end + 3
        while lines[j].strip() != FENCE:
            j += 1
        return end + 2, j
    return None


def strict(page):
    return page in STRICT_FILES or page.startswith(STRICT_DIRS)


def tagged(page):
    """Whether every block of the page must be tagged and every example checked."""
    return strict(page) or page in README_FILES


# ---------------------------------------------------------------------------------------------
# Structure: block tags, page headers, links and anchors, mirrored code, the two indexes.

def anchor_of(heading):
    text = re.sub(r"\[([^\]]*)\]\([^)]*\)", r"\1", heading)
    text = text.replace("`", "").replace("*", "").strip().lower()
    text = "".join(c for c in text if c.isalnum() or c in " -_")
    return text.replace(" ", "-")


def anchors(lines):
    seen, out, fenced = {}, set(), False
    for line in lines:
        if line.strip().startswith(FENCE):
            fenced = not fenced
        m = None if fenced else re.match(r"#{1,6}\s+(.*)", line)
        if m:
            a = anchor_of(m.group(1))
            n = seen.get(a, 0)
            seen[a] = n + 1
            out.add(a if n == 0 else "%s-%d" % (a, n))
    return out


def without_code(lines):
    out, fenced = [], False
    for line in lines:
        if line.strip().startswith(FENCE):
            fenced = not fenced
            out.append("")
        else:
            out.append("" if fenced else re.sub(r"`[^`]*`", "", line))
    return out


def check_structure():
    problems = []
    all_pages = pages()
    cache = {p: read(p) for p in all_pages}
    anchor_cache = {}
    for page, lines in cache.items():
        # Links.
        for n, line in enumerate(without_code(lines), 1):
            for target in re.findall(r"\]\(([^)\s]+)\)", line):
                if re.match(r"[a-z]+:", target):
                    continue
                path, _, frag = target.partition("#")
                dest = page if path == "" else os.path.normpath(
                    os.path.join(os.path.dirname(page), path)).replace(os.sep, "/")
                full = os.path.join(ROOT, dest)
                if not os.path.exists(full):
                    problems.append("%s:%d: link to a missing file: %s" % (page, n, target))
                    continue
                if frag and dest.endswith(".md"):
                    if dest not in anchor_cache:
                        anchor_cache[dest] = anchors(cache[dest] if dest in cache else read(dest))
                    if frag not in anchor_cache[dest]:
                        problems.append("%s:%d: no heading for the link %s" % (page, n, target))
        # Block tags.
        for info, start, end in blocks(lines):
            if info in RUN_TAGS:
                if info in MIRRORED_TAGS and tagged(page):
                    problems.extend(check_mirror(page, lines, start, end))
            elif tagged(page) and info not in PLAIN_TAGS:
                problems.append("%s:%d: a fenced block must say what it is; `%s` is not a known tag"
                                % (page, start + 1, info))
        # The standard header.
        if strict(page) or page in ("docs/SPEC.md", "docs/CONFORMANCE.md"):
            head = "\n".join(lines[:30])
            for part in HEADER_PARTS:
                if part not in head:
                    problems.append("%s: the standard header is missing its %s line" % (page, part))
    # The README index and llms.txt name every page of the docs.
    docs = [p for p in all_pages if p.startswith("docs/") or p in ("CONTRIBUTING.md", "benchmarks/README.md",
            "benchmarks/RESULTS.md", "benchmarks/DATASETS.md")]
    for index in ("README.md", "llms.txt"):
        text = "\n".join(cache[index]) if index in cache else ""
        for p in docs:
            if "(" + p + ")" not in text:
                problems.append("%s does not list %s" % (index, p))
    # The generated function reference is current.
    gen = subprocess.run([sys.executable, os.path.join(ROOT, "docs", "generate_function_reference.py"),
                          "--check"], capture_output=True, text=True)
    if gen.returncode != 0:
        problems.append((gen.stdout + gen.stderr).strip())
    return problems


def check_mirror(page, lines, start, end):
    k = start - 1
    while k >= 0 and lines[k].strip() == "":
        k -= 1
    m = re.match(r"<!-- example: (\S+)#(\S+) -->", lines[k].strip()) if k >= 0 else None
    if not m:
        return ["%s:%d: a java, rust or scala block needs an <!-- example: file#name --> line before it"
                % (page, start + 1)]
    path, name = m.group(1), m.group(2)
    full = os.path.join(ROOT, path)
    if not os.path.exists(full):
        return ["%s:%d: the example's source %s does not exist" % (page, start + 1, path)]
    with open(full, encoding="utf-8") as f:
        source = f.read().split("\n")
    try:
        a = next(i for i, s in enumerate(source) if s.strip() == "// docs:begin " + name)
        b = next(i for i, s in enumerate(source) if s.strip() == "// docs:end " + name)
    except StopIteration:
        return ["%s:%d: %s has no docs:begin/docs:end pair named %s" % (page, start + 1, path, name)]
    want = [s.strip() for s in source[a + 1:b]]
    got = [s.strip() for s in lines[start + 1:end]]
    if want != got:
        return ["%s:%d: the block differs from %s#%s" % (page, start + 1, path, name)]
    return []


# ---------------------------------------------------------------------------------------------
# Python examples.

def run_python(record):
    problems, count = [], 0
    env = dict(os.environ)
    env["PYTHONPATH"] = os.path.join(ROOT, "python", "src") + os.pathsep + env.get("PYTHONPATH", "")
    for page in pages():
        lines = read(page)
        changed = False
        found = [(s, e) for info, s, e in blocks(lines) if info == "python"]
        for start, end in reversed(found):
            count += 1
            code = "\n".join(lines[start + 1:end]) + "\n"
            with tempfile.TemporaryDirectory() as tmp:
                script = os.path.join(tmp, "example.py")
                with open(script, "w", encoding="utf-8") as f:
                    f.write(code)
                done = subprocess.run([sys.executable, script], capture_output=True, text=True,
                                      env=env, cwd=tmp)
            where = "%s:%d" % (page, start + 1)
            if done.returncode != 0:
                problems.append("%s: the example failed:\n%s" % (where, done.stderr.strip()))
                continue
            changed |= compare(lines, end, done.stdout.rstrip("\n").split("\n"), where, record, problems)
        if changed:
            write(page, lines)
    print("Python documentation examples run: %d" % count)
    return problems


def compare(lines, end, actual, where, record, problems):
    """Compares a result with the page's text block, or records it. True if the page changed."""
    block = result_block(lines, end)
    if block is None:
        return False
    a, b = block
    expected = lines[a + 1:b]
    if expected == actual:
        return False
    if record:
        lines[a + 1:b] = actual
        return True
    problems.append("%s: the result differs from the page.\n--- page\n%s\n--- actual\n%s"
                    % (where, "\n".join(expected), "\n".join(actual)))
    return False


def write(page, lines):
    with open(os.path.join(ROOT, page), "w", encoding="utf-8") as f:
        f.write("\n".join(lines))
    print("Recorded results in " + page)


# ---------------------------------------------------------------------------------------------
# PySpark examples, in a local Spark session with the plugin's jars.

PYSPARK_DRIVER = r"""
import json, sys
from pyspark.sql import SparkSession

jars, warehouse, work = sys.argv[1:4]
with open(work, encoding="utf-8") as f:
    job = json.load(f)
spark = (SparkSession.builder.master("local[1]")
         .config("spark.jars", jars)
         .config("spark.sql.extensions",
                 "com.dimensionalstrategy.eulersketch.spark.EulerSketchExtensions")
         .config("spark.sql.warehouse.dir", warehouse)
         .config("spark.sql.shuffle.partitions", "1")
         .config("spark.ui.enabled", "false")
         .getOrCreate())
spark.sparkContext.setLogLevel("ERROR")
for statement in job["sql"]:
    spark.sql(statement).collect()
sys.stdout.flush()
exec(compile(job["code"], "example.py", "exec"), {"spark": spark, "__name__": "__main__"})
sys.stdout.flush()
spark.stop()
"""


def run_pyspark(jars, record):
    import json
    problems, count = [], 0
    jars = ",".join(os.path.abspath(j) for j in jars.split(","))
    for page in pages():
        lines = read(page)
        changed = False
        every = list(blocks(lines))
        found = [(s, e) for info, s, e in every if info == "python pyspark"]
        for start, end in reversed(found):
            count += 1
            # The session starts with the page's Spark SQL examples above this one already run.
            sql = []
            for info, s, e in every:
                if info == "sql spark" and e < start:
                    sql += statements("\n".join(lines[s + 1:e]))
            job = {"sql": sql, "code": "\n".join(lines[start + 1:end]) + "\n"}
            with tempfile.TemporaryDirectory() as tmp:
                for name, text in (("driver.py", PYSPARK_DRIVER), ("job.json", json.dumps(job))):
                    with open(os.path.join(tmp, name), "w", encoding="utf-8") as f:
                        f.write(text)
                done = subprocess.run(
                    [sys.executable, os.path.join(tmp, "driver.py"), jars,
                     os.path.join(tmp, "warehouse"), os.path.join(tmp, "job.json")],
                    capture_output=True, text=True, cwd=tmp)
            where = "%s:%d" % (page, start + 1)
            if done.returncode != 0:
                problems.append("%s: the example failed:\n%s" % (where, done.stderr.strip()[-4000:]))
                continue
            changed |= compare(lines, end, done.stdout.rstrip("\n").split("\n"), where, record, problems)
        if changed:
            write(page, lines)
    print("PySpark documentation examples run: %d" % count)
    return problems


# ---------------------------------------------------------------------------------------------
# PostgreSQL examples, through psql.

def psql(conn, sql):
    done = subprocess.run(["psql", conn, "-X", "-q", "-v", "ON_ERROR_STOP=1", "--csv", "-f", "-"],
                          input=sql, capture_output=True, text=True)
    return done.returncode, done.stdout, done.stderr


def statements(sql):
    out, current = [], []
    for line in sql.split("\n"):
        if line.strip().endswith(";"):
            current.append(line[:line.rindex(";")])
            out.append("\n".join(current))
            current = []
        else:
            current.append(line)
    out.append("\n".join(current))
    return [s.strip() for s in out
            if any(t.strip() and not t.strip().startswith("--") for t in s.split("\n"))]


def cell(value, kind):
    """One cell as text, by the rule in this file's first comment."""
    if value == "":
        return "NULL"
    if kind in ("double precision", "real"):
        if value in ("NaN", "Infinity", "-Infinity"):
            return value
        d = decimal.Decimal(float(value))
        if d == 0:
            return "0"
        rounded = decimal.Context(prec=6, rounding=decimal.ROUND_HALF_EVEN).plus(d)
        text = format(rounded.normalize(), "f")
        return text
    if kind.endswith("[]"):
        inner = value.strip("{}")
        parts = inner.split(",") if inner else []
        return "[" + ", ".join(cell("" if p == "NULL" else p, kind[:-2]) for p in parts) + "]"
    if kind == "eulersketch":
        import base64
        return "<%d bytes>" % len(base64.b64decode(value))
    if kind == "boolean":
        return {"t": "true", "f": "false"}.get(value, value)
    return value


def render(conn, statement):
    import csv
    import io
    code, out, err = psql(conn, statement + " \\gdesc")
    if code != 0:
        raise RuntimeError(err.strip())
    described = list(csv.reader(io.StringIO(out)))[1:]
    names = [d[0] for d in described]
    kinds = [d[1] for d in described]
    code, out, err = psql(conn, "SET extra_float_digits = 3;\n" + statement + ";")
    if code != 0:
        raise RuntimeError(err.strip())
    rows = list(csv.reader(io.StringIO(out)))[1:]
    lines = [" | ".join(names)]
    for row in rows:
        lines.append(" | ".join(cell(v, k) for v, k in zip(row, kinds)))
    return lines


def run_postgres(conn, record):
    problems, count = [], 0
    for page in pages():
        lines = read(page)
        found = [(info, s, e) for info, s, e in blocks(lines) if info.startswith("sql postgres")]
        if not found:
            continue
        schema = "docs_examples"
        prefix = "SET search_path = %s, public;\n" % schema
        code, _, err = psql(conn, "DROP SCHEMA IF EXISTS %s CASCADE; CREATE SCHEMA %s;" % (schema, schema))
        if code != 0:
            return ["could not prepare the examples schema: " + err.strip()]
        edits = []
        for info, start, end in found:
            count += 1
            where = "%s:%d" % (page, start + 1)
            parts = statements("\n".join(lines[start + 1:end]))
            failure, actual = None, None
            for k, statement in enumerate(parts):
                last = k == len(parts) - 1
                try:
                    if last and re.match(r"(?is)\s*(--[^\n]*\n\s*)*(select|with|values)\b", statement):
                        actual = render(conn, prefix + statement)
                    else:
                        code, _, err = psql(conn, prefix + statement + ";")
                        if code != 0:
                            raise RuntimeError(err.strip())
                except RuntimeError as e:
                    failure = str(e)
                    break
            block = result_block(lines, end)
            if info.endswith("error"):
                if failure is None:
                    problems.append(where + ": expected an error, and the example ran")
                elif block is not None:
                    want = "\n".join(lines[block[0] + 1:block[1]]).strip()
                    if "(" + want + ")" not in failure and want not in failure:
                        problems.append("%s: expected the error %s, got: %s" % (where, want, failure))
            elif failure is not None:
                problems.append("%s: %s" % (where, failure))
            elif actual is not None:
                edits.append((end, actual, where))
        changed = False
        for end, actual, where in reversed(edits):
            changed |= compare(lines, end, actual, where, record, problems)
        if changed:
            write(page, lines)
        psql(conn, "DROP SCHEMA IF EXISTS %s CASCADE;" % schema)
    print("PostgreSQL documentation examples run: %d" % count)
    return problems


def main(argv):
    record = "--record" in argv
    args = [a for a in argv if a != "--record"]
    if args[:1] == ["structure"]:
        problems = check_structure()
    elif args[:1] == ["python"]:
        problems = run_python(record)
    elif args[:1] == ["postgres"] and len(args) == 2:
        problems = run_postgres(args[1], record)
    elif args[:1] == ["pyspark"] and len(args) == 2:
        problems = run_pyspark(args[1], record)
    else:
        print(__doc__)
        return 2
    for p in problems:
        print(p)
    print("%d problem(s)" % len(problems))
    return 1 if problems else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
