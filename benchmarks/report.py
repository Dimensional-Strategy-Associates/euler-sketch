"""Turns the benchmark's measurements into the committed results, tables and figures.

    python3 report.py publish PARTS   copy a full run's output into results/, then render
    python3 report.py render          rebuild DATASETS.md, RESULTS.md and figures/ from committed files
    python3 report.py check PARTS     the CI smoke run: compare a small run with the committed results,
                                      and check that rendering reproduces the committed pages and figures

Standard library only.
"""

import csv
import glob
import json
import math
import os
import platform
import shutil
import subprocess
import sys

import plots

HERE = os.path.dirname(os.path.abspath(__file__))
RESULTS = os.path.join(HERE, "results")
QS = [("0.01", "p1"), ("0.1", "p10"), ("0.5", "p50"), ("0.9", "p90"), ("0.99", "p99"), ("0.999", "p99.9")]
PER_DATASET = [("compare", "size"), ("quantiles", "quantiles"), ("sums", "sums"), ("rank", "rank_comparison")]
SINGLE = ["tests_rejection_rates.csv", "tests_error.csv", "stddev.csv", "speed_rust.csv", "levels.csv", "versions.csv"]


def read(path):
    with open(path, newline="") as fh:
        return list(csv.DictReader(fh))


def num(text):
    return float(text) if text not in ("", None) else None


def catalog():
    with open(os.path.join(HERE, "datasets.json")) as fh:
        return json.load(fh)


def truth_rows(name):
    return {int(r["size"]): r for r in read(os.path.join(HERE, "truth", name + ".csv"))}


def result(kind, name):
    path = os.path.join(RESULTS, kind, name + ".csv")
    return read(path) if os.path.exists(path) else []


def n_label(n):
    n = int(n)
    for unit, label in ((10 ** 6, "M"), (10 ** 3, "K")):
        if n >= unit:
            return "%d%s" % (n // unit, label)
    return str(n)


def b(n):
    return "{:,}".format(int(round(n)))


def p(share, digits=3):
    """A share as a percentage with a sensible number of digits."""
    if share is None:
        return ""
    v = share * 100
    if v == 0:
        return "0%"
    if abs(v) >= 10:
        return "%.1f%%" % v
    if abs(v) >= 0.1:
        return "%.2f%%" % v
    return ("%." + str(digits) + "g%%") % v


def g(v, digits=3):
    if v is None:
        return ""
    if v == 0:
        return "0"
    if abs(v) >= 1e7 or abs(v) < 1e-3:
        return ("%." + str(digits - 1) + "e") % v
    if abs(v) >= 100:
        return "{:,.0f}".format(v)
    return ("%." + str(digits) + "g") % v


def table(header, rows):
    out = ["| " + " | ".join(header) + " |", "| " + " | ".join("---" for _ in header) + " |"]
    for r in rows:
        out.append("| " + " | ".join(str(c) for c in r) + " |")
    return "\n".join(out) + "\n"


def median(values):
    s = sorted(values)
    if not s:
        return None
    m = len(s) // 2
    return s[m] if len(s) % 2 else (s[m - 1] + s[m]) / 2


def spearman(xs, ys):
    def ranks(v):
        order = sorted(range(len(v)), key=lambda i: v[i])
        r = [0.0] * len(v)
        i = 0
        while i < len(order):
            j = i
            while j + 1 < len(order) and v[order[j + 1]] == v[order[i]]:
                j += 1
            for k in range(i, j + 1):
                r[order[k]] = (i + j) / 2 + 1
            i = j + 1
        return r
    rx, ry = ranks(xs), ranks(ys)
    mx, my = sum(rx) / len(rx), sum(ry) / len(ry)
    cov = sum((a - mx) * (c - my) for a, c in zip(rx, ry))
    vx = math.sqrt(sum((a - mx) ** 2 for a in rx))
    vy = math.sqrt(sum((c - my) ** 2 for c in ry))
    return cov / (vx * vy) if vx and vy else float("nan")


# ---------------------------------------------------------------------------------------------
# publish


def run(cmd, cwd=HERE):
    try:
        return subprocess.run(cmd, cwd=cwd, capture_output=True, text=True, check=True).stdout.strip()
    except Exception:
        return "unknown"


def environment(parts):
    cpu = "unknown"
    try:
        with open("/proc/cpuinfo") as fh:
            for line in fh:
                if line.startswith("model name"):
                    cpu = line.split(":", 1)[1].strip()
                    break
    except OSError:
        cpu = platform.processor() or "unknown"
    memory = "unknown"
    try:
        with open("/proc/meminfo") as fh:
            memory = "%d GB" % round(int(fh.readline().split()[1]) / 1024 / 1024)
    except OSError:
        pass
    env = {
        "eulersketch_version": "0.1.0 (unreleased)",
        "eulersketch_commit": run(["git", "rev-parse", "HEAD"]),
        "run_date": run(["date", "-u", "+%Y-%m-%d"]),
        "rustc": run(["rustc", "--version"]),
        "python": platform.python_version(),
        "os": platform.platform(),
        "cpu": cpu,
        "cores": os.cpu_count(),
        "memory": memory,
    }
    for row in csv.reader(open(os.path.join(parts, "versions.csv"))):
        env[row[0]] = row[1]
    return env


def publish(parts):
    for _, kind in PER_DATASET:
        shutil.rmtree(os.path.join(RESULTS, kind), ignore_errors=True)
        os.makedirs(os.path.join(RESULTS, kind))
    for suffix, kind in PER_DATASET:
        for path in sorted(glob.glob(os.path.join(parts, "*." + suffix + ".csv"))):
            name = os.path.basename(path)[: -len("." + suffix + ".csv")]
            shutil.copy(path, os.path.join(RESULTS, kind, name + ".csv"))
    for name in SINGLE:
        if name != "versions.csv":
            shutil.copy(os.path.join(parts, name), os.path.join(RESULTS, name))
    with open(os.path.join(RESULTS, "environment.json"), "w") as fh:
        json.dump(environment(parts), fh, indent=2)
        fh.write("\n")
    render(HERE)


# ---------------------------------------------------------------------------------------------
# DATASETS.md and the dataset figures


def needs_linear(t):
    rng = num(t["log10_dynamic_range"])
    return (num(t["negative_share"]) or 0) > 0 and (num(t["negative_share"]) or 0) < 1 or (rng is not None and rng < 0.5 and int(t["distinct"]) > 2)


def dataset_page(out):
    cat = catalog()
    os.makedirs(os.path.join(out, "figures", "datasets"), exist_ok=True)
    md = []
    md.append("# Benchmark datasets\n")
    md.append("Every dataset the EulerSketch benchmark runs on: what it stands for, its exact parameters, a picture of its shape and its exact statistics. This page is generated by `report.py` from [`datasets.json`](datasets.json), [`truth/`](truth) and [`backgrounds/`](backgrounds); do not edit it by hand.\n")
    md.append("**Read this when** you want to know what data a benchmark figure came from, or how properties of your own data compare.\n")
    md.append("**Applies to:** EulerSketch 0.1.0 (unreleased), catalog version %d.\n" % cat["catalog_version"])
    md.append("- **Up:** [Benchmark overview](README.md)\n- **Related:** [Benchmark results](RESULTS.md)\n- **Deeper:** [The catalog as data](datasets.json), [ground truth per dataset](truth), [the generator's source](src/catalog.rs)\n")
    md.append("## What these datasets are\n")
    md.append("- **They are synthetic.** The realistic mixtures are models of real scenarios, built from stated components and weights. They are not measurements of real systems.\n- **They are reproducible bit for bit.** Each dataset is generated from a fixed seed by code in this folder that uses only IEEE 754 arithmetic and fdlibm's `log` and `exp`. The SHA-256 of every dataset at every size is committed in `truth/`, and a run that generates different values fails.\n- **Sizes are prefixes.** Each dataset is generated at 10, 100, 1K, 10K, 100K, 1M, 10M and 100M values, and each size is the first values of one stream, so the sizes are directly comparable.\n- **The statistics are exact.** Quantiles use the specification's definition (the sorted value at index floor(q × (N − 1))). Sums are exact sums rounded once. The standard deviation is the population form.\n")
    md.append("## How to read a figure\n")
    md.append("Each figure is drawn from the dataset's largest size. The top panel is the share of values in each bin on a log axis with 20 bins per decade. A single value that holds at least 0.2% of the data is a spike: it is drawn as an orange lollipop with its share, on its own scale, and left out of the blue shape. Zeros have their own position, and negative values a mirrored axis on the left. The bottom panel is the cumulative distribution on the same axis. Dashed lines mark the exact p1, p10, p50, p90, p99 and p99.9. Every number a figure shows is also in the table beside it.\n")
    md.append("## Contents\n")
    families = [("textbook", "Textbook distributions"), ("realistic mixture", "Realistic mixtures"), ("edge case", "Edge and stress cases"), ("wrong tool", "Wrong-tool demonstrations")]
    for key, title in families:
        names = [d["name"] for d in cat["datasets"] if d["family"] == key]
        md.append("- [%s](#%s): %s" % (title, title.lower().replace(" ", "-"), ", ".join("[`%s`](#%s)" % (n, n) for n in names)))
    md.append("- [Paired datasets for the two-sample tests](#paired-datasets-for-the-two-sample-tests)\n")
    for key, title in families:
        md.append("## %s\n" % title)
        for d in cat["datasets"]:
            if d["family"] != key:
                continue
            name = d["name"]
            try:
                rows = truth_rows(name)
                bg = plots.Background(name)
            except OSError:
                continue
            size = max(rows)
            t = rows[size]
            fig = plots.DatasetFigure(bg, name, "%s values" % "{:,}".format(size)).draw()
            alt = fig.describe()
            with open(os.path.join(out, "figures", "datasets", name + ".svg"), "w") as fh:
                fh.write(fig.render())
            md.append("### %s\n" % name)
            md.append("%s\n" % d["scenario"])
            md.append("**Why it is included:** %s\n" % d["why"])
            md.append("![%s](figures/datasets/%s.svg)\n" % (alt, name))
            if needs_linear(t):
                with open(os.path.join(out, "figures", "datasets", name + "_linear.svg"), "w") as fh:
                    fh.write(plots.linear_view(bg, name + ", linear axis"))
                md.append("![Linear-axis histogram of %s from %s to %s: the same data on an ordinary axis, because it is narrow or crosses zero.](figures/datasets/%s_linear.svg)\n" % (name, plots.short(bg.min), plots.short(bg.max), name))
            md.append(table(
                ["Values", "Mean", "Std dev", "Min", "Max", "Zeros", "Negative", "Tied values", "Std dev of ln\\|x\\|", "Decades spanned"],
                [[b(size), g(num(t["mean"]), 5), g(num(t["sd"]), 5), g(num(t["min"]), 5), g(num(t["max"]), 5), p(num(t["zero_share"])), p(num(t["negative_share"])), p(num(t["tie_share"])), g(num(t["sd_ln_abs"]), 4), g(num(t["log10_dynamic_range"]), 4)]]))
            md.append(table(["p1", "p10", "p50", "p90", "p99", "p99.9", "Exact sum"], [[g(num(t[l]), 6) for _, l in QS] + [g(num(t["sum"]), 8) if t["sum"] else "overflows a double"]]))
            md.append("Parameters: `%s`\n" % json.dumps(d["distribution"], separators=(",", ":")))
            md.append("Seed text of chunk 0: `%s`. Sizes: %s. Statistics and SHA-256 at every size: [`truth/%s.csv`](truth/%s.csv). Figure data: [`backgrounds/%s.csv`](backgrounds/%s.csv).\n" % (d["seed_text_chunk_0"], ", ".join(n_label(s) for s in d["sizes"]), name, name, name, name))
    md.append("## Paired datasets for the two-sample tests\n")
    md.append("Each pair has an arm A and an arm B. False-positive and power trials draw fresh arms for every trial from the streams `a/trial-<t>` and `b/trial-<t>`; the error measurements use the streams `a/error-<n>-trial-<t>` and `b/error-<n>-trial-<t>`. Sizes per arm are 2,000 (false-positive trials), 20,000 and 200,000 (power) and 20,000, 200,000 and 2,000,000 (error against sampling noise).\n")
    rows = []
    for pair in cat["pairs"]:
        rows.append(["`%s`" % pair["name"], pair["scenario"], pair["why"], g(pair["threshold"])])
    md.append(table(["Pair", "Arms", "Why it is included", "Threshold used"], rows))
    for pair in cat["pairs"]:
        md.append("- `%s`: arm A `%s`, arm B `%s`" % (pair["name"], json.dumps(pair["arm_a"], separators=(",", ":")), json.dumps(pair["arm_b"], separators=(",", ":"))))
    md.append("")
    for pair in cat["pairs"]:
        try:
            a = plots.Background(pair["name"] + "__a")
            bb = plots.Background(pair["name"] + "__b")
        except OSError:
            continue
        fig = plots.DatasetFigure(a, pair["name"], "arm A and arm B, %s values each" % "{:,}".format(a.size)).draw().overlay_second_arm(bb)
        alt = "The two arms of %s drawn on the same axes as two translucent layers. %s" % (pair["name"], pair["scenario"])
        with open(os.path.join(out, "figures", "datasets", pair["name"] + ".svg"), "w") as fh:
            fh.write(fig.render(alt))
        md.append("![%s](figures/datasets/%s.svg)\n" % (alt, pair["name"]))
    with open(os.path.join(out, "DATASETS.md"), "w") as fh:
        fh.write("\n".join(md))


# ---------------------------------------------------------------------------------------------
# RESULTS.md and the result figures


def times(x):
    """A ratio: one decimal below 10, a whole number with separators above."""
    return ("%.1f×" % x) if x < 9.95 else (b(int(round(x))) + "×")


def sg(x):
    """A signed number with a real minus sign."""
    return ("%+.2f" % x).replace("-", "−")


def results_page(out):
    cat = catalog()
    names = [d["name"] for d in cat["datasets"] if result("size", d["name"])]
    family = {d["name"]: d["family"] for d in cat["datasets"]}
    truth = {n: truth_rows(n) for n in names}
    size = {n: result("size", n) for n in names}
    quant = {n: result("quantiles", n) for n in names}
    sums = {n: result("sums", n) for n in names}
    levels = {int(r["level"]): float(r["alpha"]) for r in read(os.path.join(RESULTS, "levels.csv"))}
    env = json.load(open(os.path.join(RESULTS, "environment.json")))
    fig_dir = os.path.join(out, "figures")
    os.makedirs(fig_dir, exist_ok=True)
    headline = {}

    def srow(name, n, level):
        for r in size[name]:
            if int(r["size"]) == n and int(r["level"]) == level:
                return r
        return None

    def qrows(name, n, level):
        return {r["q"]: r for r in quant[name] if int(r["size"]) == n and int(r["level"]) == level}

    md = []
    md.append("# Benchmark results\n")
    md.append("The measured sizes, errors, bounds, test behaviour and speed of EulerSketch, from the full benchmark run. Every figure quoted anywhere in this repository's documentation comes from this page or the CSV files behind it. This page is generated by `report.py` from the files in [`results/`](results); do not edit it by hand.\n")
    md.append("**Read this when** you need a measured number: how big a sketch is, how close its answers are, how wide its bounds are, or how it compares with DDSketch, KLL and t-digest.\n")
    md.append("**Applies to:** EulerSketch %s at commit `%s`, run on %s.\n" % (env["eulersketch_version"], env["eulersketch_commit"][:12], env["run_date"]))
    md.append("- **Up:** [Benchmark overview](README.md)\n- **Related:** [Benchmark datasets](DATASETS.md), [Usage guide](../docs/USAGE.md)\n- **Deeper:** [Result files](results), [Design decisions and their evidence](../docs/DESIGN.md), [Specification](../docs/SPEC.md)\n")
    md.append("## Contents\n")
    md.append("- [The short version](#the-short-version)\n- [Environment](#environment)\n- [Size](#size)\n- [Accuracy of quantiles](#accuracy-of-quantiles)\n- [Rank error and rank-bound width](#rank-error-and-rank-bound-width)\n- [Sum and mean](#sum-and-mean)\n- [Comparison with KLL and t-digest](#comparison-with-kll-and-t-digest)\n- [Two-sample tests](#two-sample-tests)\n- [Standard deviation from buckets](#standard-deviation-from-buckets)\n- [Speed](#speed)\n")
    short_at = len(md)
    md.append("")

    # ---- Environment ----
    md.append("## Environment\n")
    md.append(table(["Item", "Value"], [
        ["EulerSketch", "%s, commit `%s`" % (env["eulersketch_version"], env["eulersketch_commit"])],
        ["Run date (UTC)", env["run_date"]],
        ["Machine", "%s, %s cores, %s memory" % (env["cpu"], env["cores"], env["memory"])],
        ["Operating system", env["os"]],
        ["Rust", env["rustc"]], ["Java", env.get("java", "")], ["Python (report only)", env["python"]],
        ["DDSketch", "Datadog sketches-java %s, logarithmic mapping, unbounded dense store" % env.get("sketches-java", "")],
        ["KLL", "Apache datasketches-java %s, `KllDoublesSketch`" % env.get("datasketches-java", "")],
        ["t-digest", "com.tdunning t-digest %s, `MergingDigest`" % env.get("t-digest", "")],
        ["zstd", "zstd-jni %s, default level 3, one sketch at a time" % env.get("zstd-jni", "")],
    ]))
    md.append("EulerSketch figures come from the Rust port (`rust/`), one `add` per value. The Java core then read every one of those sketches and wrote it back, and the bytes were identical in every case (column `java_core_rewrites_identical_bytes` in [`results/size/`](results/size)).\n")

    # ---- Size ----
    md.append("## Size\n")
    md.append("A sketch's size depends on the range of its values and on its accuracy level, and only slowly on how many values it holds. Sizes are in bytes for one sketch, as encoded, before any compression.\n\nEvery size is set beside DDSketch's, built at the same relative accuracy on the same values, because DDSketch is the closest algorithm to EulerSketch: the same kind of buckets and the same guarantee on the value, so for one dataset and one accuracy the two hold nearly the same counts and differ only in how they are encoded. The comparison is with DDSketch's compact encoding, the smaller of its two. Its protobuf encoding is larger; those sizes, and both formats after zstd, are columns in [`results/size/`](results/size).\n\nThe first two tables average over the same datasets on both sides and in every row: the datasets of the catalog that run to 100M values and that DDSketch accepted. That leaves out `single_value`, the stress case `full_double_range`, which stops at 1M values, and `largest_doubles`, which DDSketch rejects; all three are in the by-dataset table. Dataset names link to the [dataset catalog](DATASETS.md).\n")

    def link(d):
        return "[`%s`](DATASETS.md#%s)" % (d, d)

    def both(n, level):
        """(EulerSketch bytes, DDSketch compact bytes, dataset) for every dataset measured by both."""
        out = []
        for d in names:
            if max(truth[d]) != 10 ** 8:
                continue  # the two datasets that stop below 100M are in the by-dataset table
            r = srow(d, n, level)
            if r and num(r["ddsketch_compact_bytes"]):
                out.append((float(r["eulersketch_bytes"]), float(r["ddsketch_compact_bytes"]), d))
        return out

    def size_cells(rs):
        e = sum(x[0] for x in rs) / len(rs)
        c = sum(x[1] for x in rs) / len(rs)
        big = max(rs)
        return e, c, [b(e), b(big[0]), b(c), b(max(x[1] for x in rs)), link(big[2]), "%.1f×" % (c / e), len(rs)]

    size_header = ["EulerSketch, average", "EulerSketch, largest", "DDSketch compact, average", "DDSketch compact, largest", "Largest EulerSketch is", "Average DDSketch ÷ EulerSketch", "Datasets"]
    md.append("### By number of values, at level 5 (about 1%)\n")
    sizes_all = [10, 100, 1000, 10 ** 4, 10 ** 5, 10 ** 6, 10 ** 7, 10 ** 8]
    rows, series = [], {"e": [], "c": []}
    for n in sizes_all:
        rs = both(n, 5)
        if not rs:
            continue
        e, c, cells = size_cells(rs)
        rows.append([n_label(n)] + cells)
        series["e"].append(e); series["c"].append(c)
    md.append(table(["Values"] + size_header, rows))
    if rows:
        labels = [r[0] for r in rows]
        with open(os.path.join(fig_dir, "size_by_count.svg"), "w") as fh:
            fh.write(plots.line_chart("Bytes per sketch by number of values, level 5 (about 1%)", "Mean encoded bytes over the catalog at each size. " + "; ".join("%s values: EulerSketch %s, DDSketch compact %s" % (l, b(e), b(c)) for l, e, c in zip(labels, series["e"], series["c"])) + ".", labels, [("EulerSketch", plots.BLUE, series["e"]), ("DDSketch compact", plots.ORANGE, series["c"])], "bytes (log scale)", log_y=True))
        md.append("![Line chart of mean bytes per sketch against the number of values, on a log scale, for EulerSketch and DDSketch compact. EulerSketch is the smaller at every size; the table above holds every number.](figures/size_by_count.svg)\n")

    md.append("### By accuracy level, at 10M values\n")
    md.append("Each level halves the relative error and roughly doubles the number of buckets.\n")
    rows, se, sc = [], [], []
    for level in range(1, 17):
        rs = both(10 ** 7, level)
        if not rs:
            continue
        e, c, cells = size_cells(rs)
        rows.append([level, p(levels[level])] + cells)
        se.append(e); sc.append(c)
        headline["catalog_10m_level_%d" % level] = e
        if level == 5:
            headline.update(catalog_10m_euler=e, catalog_10m_compact=c, catalog_10m_datasets=len(rs))
    md.append(table(["Level", "Relative error"] + size_header, rows))
    if rows:
        with open(os.path.join(fig_dir, "size_by_level.svg"), "w") as fh:
            fh.write(plots.line_chart("Bytes per sketch by accuracy level, 10M values", "Mean encoded bytes over the catalog at 10M values for each accuracy level from 1 to 16, on a log scale. Each level roughly doubles the size.", [str(r[0]) for r in rows], [("EulerSketch", plots.BLUE, se), ("DDSketch compact", plots.ORANGE, sc)], "bytes (log scale)", log_y=True))
        md.append("![Line chart of mean bytes per sketch against accuracy level 1 to 16 at 10M values, on a log scale, for EulerSketch and DDSketch compact. Each level roughly doubles the size; the table above holds every number.](figures/size_by_level.svg)\n")

    md.append("### By dataset, at level 5 (about 1%) and each dataset's largest size\n")
    md.append("Sorted by EulerSketch size. Each name links to the dataset's description, exact statistics and figure.\n")
    rows = []
    for d in names:
        n = max(truth[d])
        r = srow(d, n, 5)
        if not r:
            continue
        e = float(r["eulersketch_bytes"])
        c = num(r["ddsketch_compact_bytes"])
        rows.append((e, [link(d), n_label(n), b(e), b(c) if c else "rejected", "%.1f×" % (c / e) if c else ""]))
    rows.sort(key=lambda x: x[0])
    md.append(table(["Dataset", "Values", "EulerSketch", "DDSketch compact", "DDSketch ÷ EulerSketch"], [r[1] for r in rows]))
    md.append("\"Rejected\" means the DDSketch library refused a value outside the range its mapping can index. Every size, level and dataset is in [`results/size/`](results/size).\n")

    # ---- Accuracy ----
    md.append("## Accuracy of quantiles\n")
    md.append("For every dataset, size and level, the sketch's p1, p10, p50, p90, p99 and p99.9 were compared with the exact quantiles. The relative error is |estimate − exact| ÷ |exact|. The guarantee is that it never exceeds the level's relative error α.\n")
    rows = []
    total_checks = total_out = total_tiny = 0
    for level in range(1, 17):
        worst, where, checks, outside, tiny = 0.0, "", 0, 0, 0
        for d in names:
            for r in quant[d]:
                if int(r["level"]) != level:
                    continue
                if r["at_or_below_zero_threshold"] == "true":
                    tiny += 1
                    continue
                checks += 1
                if r["within_guarantee"] != "true":
                    outside += 1
                e = float(r["rel_err"])
                if e > worst:
                    worst, where = e, "`%s` at %s, %s" % (d, n_label(r["size"]), dict(QS)[r["q"]])
        total_checks += checks; total_out += outside; total_tiny += tiny
        rows.append([level, p(levels[level], 4), p(worst, 4), "%.1f%%" % (100 * worst / levels[level]), where, b(checks), outside])
    md.append(table(["Level", "Guarantee α", "Worst error seen", "Worst as share of α", "Where", "Quantiles checked", "Outside the guarantee"], rows))
    headline.update(accuracy_checks=total_checks, accuracy_outside=total_out, accuracy_tiny=total_tiny)
    md.append("%s quantiles were checked and %s were outside the guarantee. %s more are not counted above: their exact value is at or below the zero threshold (about 2.2 × 10⁻³⁰⁸), where the specification counts a value as zero and returns 0, so a relative error does not apply. They come from `near_zero_threshold` and `full_double_range`. Every row is in [`results/quantiles/`](results/quantiles).\n" % (b(total_checks), b(total_out), b(total_tiny)))

    # ---- Rank ----
    md.append("## Rank error and rank-bound width\n")
    md.append("EulerSketch guarantees the value it returns, not the rank. Two things were measured for the rank, side by side:\n\n- **Actual rank error:** the true rank of the returned value in the raw data (the share of values at or below it) minus the q asked for.\n- **Rank-bound width:** the gap between the lower and upper rank bounds that `quantile_with_bounds` reports. The bounds are certain. Their width is the share of all values in the selected bucket.\n\nBoth depend on the data and on the accuracy level.\n")
    md.append("### Rank bounds by accuracy level\n")
    fig_sets = [d for d in ("one_bucket_spread", "normal_100_1", "bimodal_latency_ms", "poisson_5") if d in quant]
    panels = []
    for d in fig_sets:
        n = max(truth[d])
        data = {}
        for r in quant[d]:
            if int(r["size"]) == n:
                data[(int(r["level"]), r["q"])] = (float(r["rank_lower"]), float(r["rank_upper"]), float(r["true_rank_at_or_below"]))
        panels.append((d, data))
    if panels:
        md.append("Four datasets that span the range of outcomes, each at its largest size: %s. For every level from 1 to 16, a box is the certain rank bounds of p10, p50 or p99.9, the dot inside it is the true rank of the value the sketch returned, and the dashed line is the rank asked for. The upper strip magnifies the top 1%% of ranks so the p99.9 boxes can be read.\n" % ", ".join(link(d) for d in fig_sets))
        alt = "Four columns of panels, one per dataset, with accuracy level 1 to 16 across and rank from 0 to 100% up. one_bucket_spread: all three boxes span nearly the whole scale up to level 7, then shrink level by level. normal_100_1: the boxes span the whole scale at levels 1 to 3 and are narrow from about level 9. bimodal_latency_ms: the boxes are narrow from level 1 and invisible from about level 5. poisson_5: the boxes stay the same size at every level, about 4% to 12% for p10 and 44% to 62% for p50, because the data is whole numbers and each one's copies share a bucket. In every panel the dot lies inside its box."
        with open(os.path.join(fig_dir, "rank_bounds_by_level.svg"), "w") as fh:
            fh.write(plots.rank_bounds_by_level("Rank bounds by accuracy level", alt, panels))
        md.append("![%s](figures/rank_bounds_by_level.svg)\n" % alt)
        md.append("- **Narrow data needs a fine level.** `one_bucket_spread` and `normal_100_1` put most of their values in a handful of buckets at coarse levels, so the bounds say almost nothing until the buckets are narrower than the data.\n- **Wide data has tight bounds from the start.** `bimodal_latency_ms` covers several decades, so even a coarse bucket holds a small share of it.\n- **Ties set a floor that no level removes.** In `poisson_5` every copy of a whole number shares a bucket at every level. The dot moves between the two ends of the box from level to level, as the returned value falls just below or just above the repeated value.\n\nThe bounds and ranks of every dataset, size, level and quantile are in [`results/quantiles/`](results/quantiles).\n")

    md.append("### How the data's properties relate to the rank results\n")
    md.append("Each row below is a Spearman rank correlation between one property of the data and one rank result, at one accuracy level, across every dataset and every size from 1,000 values up in the [dataset catalog](DATASETS.md). A value near −1 means the result shrinks steadily as the property grows, a value near +1 means it grows, and a value near 0 means no steady relation.\n\nThe properties, all of the dataset and not of the sketch:\n\n- **Spread:** the standard deviation of ln|x| over the nonzero values. EulerSketch's buckets are equally wide in ln x, so this says roughly how many buckets the bulk of the data covers.\n- **Decades:** log10 of the largest magnitude divided by the smallest nonzero magnitude, that is, how many powers of ten the data spans from end to end. Spread describes the bulk and Decades the extremes.\n- **Std dev:** the ordinary standard deviation of x, in the data's own units. It measures differences where Spread measures ratios: values from 1,000 to 1,010 and values from 1 to 11 have the same Std dev and very different Spread.\n- **CV:** the coefficient of variation, Std dev divided by the absolute mean. It is the standard deviation as a fraction of the typical value, so it has no units.\n- **Ties:** the share of values that are equal to at least one other value in the dataset.\n- **N:** the number of values in the dataset.\n\nThe results: **Width** is the rank-bound width and **Rank error** the absolute actual rank error, each at p50 and at p99.\n")
    prop_fns = [("Spread", lambda t: num(t["sd_ln_abs"])), ("Decades", lambda t: num(t["log10_dynamic_range"])), ("Std dev", lambda t: num(t["sd"])),
                ("CV", lambda t: num(t["sd"]) / abs(num(t["mean"])) if num(t["sd"]) is not None and num(t["mean"]) else None),
                ("Ties", lambda t: num(t["tie_share"])), ("N", lambda t: float(t["size"]))]
    crow, corr = [], {}
    for metric, qk, col in (("Width at p50", "0.5", "rank_bound_width"), ("Width at p99", "0.99", "rank_bound_width"), ("Rank error at p50", "0.5", "rank_err"), ("Rank error at p99", "0.99", "rank_err")):
        for level in range(1, 17):
            obs = [(truth[d][int(r["size"])], abs(float(r[col]))) for d in names for r in quant[d]
                   if int(r["level"]) == level and r["q"] == qk and int(r["size"]) >= 1000]
            cells = [metric, level]
            for label, fn in prop_fns:
                pairs_ = [(fn(t), y) for t, y in obs if fn(t) is not None]
                c = spearman([a for a, _ in pairs_], [y for _, y in pairs_]) if len(pairs_) > 3 else None
                corr[(metric, level, label)] = c
                cells.append("" if c is None else ("%+.2f" % c).replace("-", "−"))
            cells.append(len(obs))
            crow.append(cells)
    md.append(table(["Result", "Level"] + [l for l, _ in prop_fns] + ["Datasets × sizes"], crow))
    cw = lambda level, label: corr.get(("Width at p50", level, label)) or 0.0
    headline.update(corr_w50_spread_l1=cw(1, "Spread"), corr_w50_spread_l5=cw(5, "Spread"), corr_w50_spread_l16=cw(16, "Spread"), corr_w50_ties_l1=cw(1, "Ties"), corr_w50_ties_l5=cw(5, "Ties"), corr_w50_ties_l16=cw(16, "Ties"), corr_w50_n_l5=cw(5, "N"), corr_w50_n_l16=cw(16, "N"))
    md.append("What these datasets show:\n\n- **At coarse levels, how widely the data is spread on a log scale governs the bounds.** Up to level 5, Spread, Decades and CV all track the width at p50 (Spread is %s at level 1 and %s at level 5): data spread over more log-scale distance puts a smaller share of values in any one bucket. Std dev tracks it less well, because it measures spread in units, not in ratios.\n- **At fine levels, ties and the number of values take over.** Once buckets are narrower than the gaps between distinct values, a finer level cannot split a repeated value, so the width is the share of that value. The correlation with Ties rises from %s at level 1 to %s at level 5 and %s at level 16, while Spread fades to %s.\n- **N matters only at fine levels.** It is %s at level 5 and %s at level 16: when most buckets hold one value, each bucket's share is about 1/N, so more values mean narrower bounds.\n- **The actual rank error follows the same pattern** and is never larger than the width, because the returned value lies inside the selected bucket.\n- **These are observations from synthetic datasets, not laws.** Mixtures break the pattern: a dataset can be wide overall and still have a dense cluster at one quantile (see %s and %s). Check the bounds on your own data with `euler_sketch_quantile_with_bounds`.\n" % (sg(cw(1, "Spread")), sg(cw(5, "Spread")), sg(cw(1, "Ties")), sg(cw(5, "Ties")), sg(cw(16, "Ties")), sg(cw(16, "Spread")), sg(cw(5, "N")), sg(cw(16, "N")), link("batch_two_sizes"), link("sensor_temperature")))
    md.append("### Four reference distributions at level 5 and 1M values\n")
    md.append("The specification quotes this table under [Bounds, sums and subtraction](../docs/SPEC.md#bounds-sums-and-subtraction), to give a reader of the rank-bound functions a feel for how wide the bounds are at the default level. These four are the shapes people most often have in mind: a long-tailed lognormal, an exponential, a heavy-tailed Pareto, and whole numbers with no tail. The first three show the bounds tightening toward the tail, and the last shows them widening to about 2α at the top, where the buckets are widest.\n")
    rows = []
    for d, label in (("lognormal_0_1", "Lognormal (σ = 1)"), ("exponential_100", "Exponential"), ("pareto_15", "Pareto (shape 1.5)"), ("integers_1_1000", "Whole numbers 1 to 1,000, uniform")):
        if d in quant:
            q = qrows(d, 10 ** 6, 5)
            if q:
                rows.append(["%s, %s" % (label, link(d))] + [p(float(q[k]["rank_bound_width"])) for k in ("0.5", "0.9", "0.99", "0.999")])
                for k, l in (("0.5", "p50"), ("0.9", "p90"), ("0.99", "p99"), ("0.999", "p99.9")):
                    headline["width_%s_%s" % (d, l)] = float(q[k]["rank_bound_width"])
    md.append(table(["Distribution", "p50", "p90", "p99", "p99.9"], rows))
    md.append("### Rank-bound width at p50 by level, 1M values\n")
    md.append("Every figure in this table is a width in rank: the upper rank bound minus the lower one at p50, as a share of all values. None is an error in the value. Each level halves the bucket width, so on smooth data it halves the rank-bound width. On data with ties it stops helping once each distinct value has its own bucket.\n")
    show = [d for d in ("lognormal_0_1", "normal_100_1", "api_latency_ms", "order_values", "poisson_5") if d in quant]
    rows = []
    for level in range(1, 17):
        cells = [level]
        for d in show:
            q = qrows(d, 10 ** 6, level)
            cells.append(p(float(q["0.5"]["rank_bound_width"])) if q else "")
        rows.append(cells)
    md.append(table(["Level"] + ["`%s`" % d for d in show], rows))
    for d, level, what in (("lognormal_0_1", 5, "a smooth, wide dataset"), ("normal_100_1", 5, "a narrow dataset whose values share a handful of buckets")):
        try:
            bg = plots.Background(d)
        except OSError:
            continue
        if d not in truth:
            continue
        n = max(truth[d])
        q = qrows(d, n, level)
        if not q:
            continue
        fig = plots.DatasetFigure(bg, "%s: rank bounds at level %d" % (d, level), "orange ticks: bucket boundaries; orange bars: the certain rank bounds of each returned quantile").draw().overlay_bucket_edges(level).overlay_rank_bounds(q.values())
        alt = "The distribution of %s (%s) with the level-%d bucket boundaries as ticks and, on the cumulative panel, the rank bounds of p1 to p99.9 as bars. Widths: %s." % (d, what, level, ", ".join("%s %s" % (l, p(float(q[k]["rank_bound_width"]))) for k, l in QS))
        with open(os.path.join(fig_dir, "rank_bounds_%s.svg" % d), "w") as fh:
            fh.write(fig.render(alt))
        md.append("![%s](figures/rank_bounds_%s.svg)\n" % (alt, d))
    for d, level in (("api_latency_ms", 3),):
        path = os.path.join(RESULTS, "buckets_%s_level_%d.csv" % (d, level))
        if os.path.exists(path) and d in truth:
            bg = plots.Background(d)
            buckets = [(float(r["lower_edge"]), float(r["upper_edge"]), int(r["count"]) * bg.size / int(r["size"])) for r in read(path) if r["store"] == "positive"]
            fig = plots.DatasetFigure(bg, "%s: the sketch's own histogram at level %d" % (d, level), "blue: the data; orange: the sketch's bucket counts, each spread over its bucket").draw().overlay_sketch_histogram(buckets)
            alt = "The distribution of %s with the level-%d sketch's bucket counts drawn over it as an outline. The outline follows the data's shape: the sketch is a histogram with log-spaced buckets, about %s wide at this level." % (d, level, p(2 * levels[level]))
            with open(os.path.join(fig_dir, "sketch_histogram_%s.svg" % d), "w") as fh:
                fh.write(fig.render(alt))
            md.append("![%s](figures/sketch_histogram_%s.svg)\n" % (alt, d))
    md.append("Every dataset, size, level and quantile is in [`results/quantiles/`](results/quantiles), with both rank columns.\n")

    # ---- Sum and mean ----
    md.append("## Sum and mean\n")
    md.append("`sum` and `mean` were compared with the exact sum and mean of the raw data. For data of one sign the guarantee is a relative error of at most α. For mixed signs it is α times the sum of absolute values. The with-bounds forms must always contain the truth.\n")
    rows = []
    inside = total = 0
    for level in range(1, 17):
        w1, where1, w2, where2, wm = 0.0, "", 0.0, "", 0.0
        for d in names:
            for r in sums[d]:
                if int(r["level"]) != level:
                    continue
                t = truth[d][int(r["size"])]
                for col in ("sum_inside_bounds", "mean_inside_bounds"):
                    if r[col] != "":
                        total += 1
                        inside += r[col] == "true"
                neg = num(t["negative_share"])
                if r["sum_rel_err"] != "" and neg in (0.0, 1.0):
                    e = float(r["sum_rel_err"])
                    if e > w1:
                        w1, where1 = e, "`%s` at %s" % (d, n_label(r["size"]))
                if r["sum_err_over_sum_abs"] != "" and neg not in (0.0, 1.0):
                    e = float(r["sum_err_over_sum_abs"])
                    if e > w2:
                        w2, where2 = e, "`%s` at %s" % (d, n_label(r["size"]))
        rows.append([level, p(levels[level], 4), p(w1, 4), where1, p(w2, 4), where2])
        if level == 5:
            headline.update(sum_worst_one_sign_l5=w1, sum_worst_mixed_l5=w2)
    md.append(table(["Level", "α", "Worst relative error, one sign", "Where", "Worst error ÷ sum of \\|x\\|, mixed signs", "Where"], rows))
    headline.update(sum_inside=inside, sum_total=total)
    md.append("The true sum or mean was inside the reported bounds in %s of %s checks.\n" % (b(inside), b(total)))
    rows = []
    for d in ("lognormal_4_1", "api_latency_ms", "all_identical", "bucket_edge_pair", "payments", "mixed_signs_cancel", "student_t_3", "temperature_celsius"):
        if d not in sums:
            continue
        n = max(truth[d])
        for r in sums[d]:
            if int(r["size"]) == n and int(r["level"]) == 5:
                rel_width = (float(r["sum_upper"]) - float(r["sum_lower"])) / abs(float(r["sum"])) if r["sum"] and float(r["sum"]) != 0 else None
                rows.append(["`%s`" % d, n_label(n), p(num(truth[d][n]["negative_share"])), g(num(r["exact_sum"]), 6), g(num(r["sum"]), 6), p(num(r["sum_rel_err"])), p(num(r["sum_err_over_sum_abs"])), p(rel_width) if rel_width is not None else ""])
                headline["sum_rel_err_%s" % d] = num(r["sum_rel_err"])
    md.append("Selected datasets at level 5 (α about 1%):\n")
    md.append(table(["Dataset", "Values", "Negative", "Exact sum", "Sketch sum", "Relative error", "Error ÷ sum of \\|x\\|", "Bound width ÷ \\|sum\\|"], rows))
    md.append("- `all_identical` (every value 42.0) shows that nothing averages out when all values sit at one point of a bucket; `bucket_edge_pair` is half 1.0, on the lower edge of its bucket, and half the double just below it, at the top of the bucket beneath. Each value is off by nearly α, in opposite directions, so the sum cancels while every single estimate is at the limit.\n- `mixed_signs_cancel` shows cancellation: the error is small next to the sum of absolute values and large next to the sum itself, and the bound width says so.\n- For `largest_doubles` the exact sum overflows a double, and the sketch's `sum` is an error, as the specification requires. Its `mean` is still returned.\n\nEvery row is in [`results/sums/`](results/sums).\n")

    # ---- KLL and t-digest ----
    md.append("## Comparison with KLL and t-digest\n")
    md.append("KLL (Apache DataSketches) bounds the error in rank. t-digest is usually accurate in rank near the tails, with no hard bound. Neither bounds the error in the returned value. This section measures that value error, and the rank error beside it so the comparison is fair in both directions, in three ways: at equal size, at equal accuracy, and with each library at its default setting. It covers 15 datasets at 1M and 10M values.\n\n- KLL is randomized, so it was run 5 times. Tables give its median, and its worst run in parentheses. Its figures change from one benchmark run to the next; every other figure on this page is reproduced exactly.\n- \"Value error\" is |estimate − exact| ÷ |exact|. \"Rank error\" is the true rank of the returned value minus q.\n")
    rankd = {d: result("rank_comparison", d) for d in names}
    dd_rows = [r for d in names for r in rankd[d] if r["sketch"] == "ddsketch"]
    if dd_rows:
        dd_out = [r for r in dd_rows if float(r["value_rel_err"]) > levels[int(r["eulersketch_level"])] * (1 + 1e-9)]
        dd_ratio = max(float(r["value_rel_err"]) / levels[int(r["eulersketch_level"])] for r in dd_rows)
        headline.update(ddsketch_rank_rows=len(dd_rows), ddsketch_rank_outside=len(dd_out))
        md.append("DDSketch is not in these tables. It gives the same guarantee as EulerSketch, a relative error on the value, so its errors are of the same size: across the %s DDSketch estimates measured here at the same relative accuracy, %s, and the largest %s. Its rows are in the result files with the others.\n" % (b(len(dd_rows)), "none was outside the guarantee" if not dd_out else "%d were outside the guarantee" % len(dd_out), "reached the allowed error without passing it" if dd_ratio >= 0.9995 else "was %.1f%% of the allowed error" % (100 * dd_ratio)))
    md.append("### At equal size\n")
    md.append("Each sketch is set to the largest size that is at most the EulerSketch's. At level 5 even the smallest KLL (k = 8) is larger than the EulerSketch, so KLL is shown at that smallest setting. At level 8 all three are the same size.\n")
    for level in (5, 8):
        for n in (10 ** 6, 10 ** 7):
            rows = []
            for d in names:
                rr = [r for r in rankd[d] if int(r["size"]) == n and r["eulersketch_level"] == str(level) and r["match"] in ("equal_size", "smallest_possible")]
                q = qrows(d, n, level)
                if not rr or not q:
                    continue
                e_bytes = int(srow(d, n, level)["eulersketch_bytes"])
                for qk, ql in (("0.5", "p50"), ("0.99", "p99"), ("0.999", "p99.9")):
                    k = [r for r in rr if r["sketch"] == "kll" and float(r["q"]) == float(qk)]
                    t = [r for r in rr if r["sketch"] == "tdigest" and float(r["q"]) == float(qk)]
                    kv = [float(r["value_rel_err"]) for r in k]
                    kr = [abs(float(r["rank_err"])) for r in k]
                    tv, tr = float(t[0]["value_rel_err"]), abs(float(t[0]["rank_err"]))
                    ev, er = float(q[qk]["rel_err"]), abs(float(q[qk]["rank_err"]))
                    rows.append([link(d) if ql == "p50" else "", ql, g(float(q[qk]["exact"]), 5),
                                 p(ev), "%s (%s)" % (p(median(kv)), p(max(kv))), p(tv),
                                 p(er), "%s (%s)" % (p(median(kr)), p(max(kr))), p(tr),
                                 "%s B; KLL %s, %s B; t-digest %s, %s B" % (b(e_bytes), k[0]["setting"], b(int(k[0]["bytes"])), t[0]["setting"].replace("compression=", "δ="), b(int(t[0]["bytes"]))) if ql == "p50" else ""])
                    if d == "api_latency_ms" and n == 10 ** 6 and level == 5:
                        headline["latency_%s_euler" % ql] = ev
                        headline["latency_%s_kll" % ql] = median(kv)
                        headline["latency_%s_tdigest" % ql] = tv
            if rows:
                md.append("#### %s values, sized to match EulerSketch level %d (about %s)\n" % (n_label(n), level, p(levels[level])))
                md.append(table(["Dataset", "Quantile", "Exact value", "Value error: EulerSketch", "KLL", "t-digest", "\\|Rank error\\|: EulerSketch", "KLL", "t-digest", "Sizes (EulerSketch; KLL; t-digest)"], rows))

    md.append("### At equal accuracy\n")
    md.append("How large must a KLL or a t-digest be to return values as accurate as an EulerSketch's? For each dataset, each library was tried at growing settings (KLL at k = 8, 16, 32 and so on up to 65,535, its largest; t-digest at compression 25, 50, 100, 200, 500 and so on up to 20,000) until its value error at p50, p99 and p99.9 was within the EulerSketch level's relative error, in all 5 runs for KLL. The table gives the first setting that got there and its size. \"Not reached\" means even the largest setting tried was outside it at one of the three quantiles; its size is given in parentheses.\n\nThis is a measurement on one dataset, not a guarantee: KLL and t-digest promise nothing about the value, so the same setting can miss on other data.\n")
    for level in (5, 8):
        rows, ratio_k, ratio_t, miss_k, miss_t, cases = [], [], [], 0, 0, 0
        for d in names:
            for n in (10 ** 6, 10 ** 7):
                rr = [r for r in rankd[d] if int(r["size"]) == n and r["eulersketch_level"] == str(level) and r["match"] in ("equal_accuracy", "accuracy_not_reached")]
                sr = srow(d, n, level)
                if not rr or not sr:
                    continue
                e_bytes = int(sr["eulersketch_bytes"])
                cells = [link(d), n_label(n), b(e_bytes)]
                cases += 1
                for sk in ("kll", "tdigest"):
                    one = [r for r in rr if r["sketch"] == sk]
                    size_ = max(int(r["bytes"]) for r in one)
                    setting = one[0]["setting"].replace("compression=", "compression ").replace("k=", "k = ")
                    if one[0]["match"] == "equal_accuracy":
                        cells += [setting, b(size_), times(size_ / e_bytes)]
                        (ratio_k if sk == "kll" else ratio_t).append(size_ / e_bytes)
                    else:
                        cells += ["not reached", "(%s at %s)" % (b(size_), setting), ""]
                        if sk == "kll":
                            miss_k += 1
                        else:
                            miss_t += 1
                rows.append(cells)
        if rows:
            md.append("#### Within the relative error of EulerSketch level %d (about %s)\n" % (level, p(levels[level])))
            md.append(table(["Dataset", "Values", "EulerSketch bytes", "KLL setting", "KLL bytes", "KLL ÷ EulerSketch", "t-digest setting", "t-digest bytes", "t-digest ÷ EulerSketch"], rows))
            headline["equal_accuracy_l%d" % level] = dict(cases=cases, kll_not_reached=miss_k, tdigest_not_reached=miss_t, kll_median_ratio=median(ratio_k) if ratio_k else None, tdigest_median_ratio=median(ratio_t) if ratio_t else None)
            small_t = sum(1 for x in ratio_t if x < 1)
            md.append("At level %d, over these %d cases: KLL reached the accuracy in %d, at a median %s the EulerSketch's size, and did not reach it at its largest setting in %d. t-digest reached it in %d, at a median %s the EulerSketch's size, and was the smaller of the two in %d.\n" % (level, cases, len(ratio_k), times(median(ratio_k)) if ratio_k else "n/a", miss_k, len(ratio_t), times(median(ratio_t)) if ratio_t else "n/a", small_t))
            headline["equal_accuracy_l%d" % level]["tdigest_smaller"] = small_t
    md.append("What these datasets show:\n\n- **KLL needs from about ten to a few thousand times the bytes, or does not get there.** A rank-error sketch has to resolve ranks in the tail finely enough for the value to follow, and in a long tail that takes a very large sketch.\n- **t-digest gets there at a size close to EulerSketch's.** It was larger on most of the heavy-tailed and spiky datasets and smaller on several others, the uniform one most of all.\n- **The difference that remains is the guarantee.** Each t-digest setting above was found by measuring against the exact answer, dataset by dataset, at three quantiles. An EulerSketch level gives its relative error on any data and at every quantile, without that search.\n")


    rows = []
    for d in names:
        rr = [r for r in rankd[d] if int(r["size"]) == 10 ** 6 and r["match"] == "default"]
        q = qrows(d, 10 ** 6, 5)
        if not rr or not q:
            continue
        cells = ["`%s`" % d]
        for qk in ("0.99", "0.999"):
            k = [float(r["value_rel_err"]) for r in rr if r["sketch"] == "kll" and float(r["q"]) == float(qk)]
            t = [float(r["value_rel_err"]) for r in rr if r["sketch"] == "tdigest" and float(r["q"]) == float(qk)]
            cells += [p(float(q[qk]["rel_err"])), "%s (%s)" % (p(median(k)), p(max(k))), p(t[0])]
        kb = [r for r in rr if r["sketch"] == "kll"][0]["bytes"]
        tb = [r for r in rr if r["sketch"] == "tdigest"][0]["bytes"]
        cells.append("%s; %s; %s" % (b(int(srow(d, 10 ** 6, 5)["eulersketch_bytes"])), b(int(kb)), b(int(tb))))
        rows.append(cells)
    if rows:
        md.append("### Each library at its default setting, 1M values\n")
        md.append("KLL at k = 200 and t-digest at compression 100, against EulerSketch at its default level 5. Sizes differ here; the last column gives them.\n")
        md.append(table(["Dataset", "p99 value error: EulerSketch", "KLL", "t-digest", "p99.9 value error: EulerSketch", "KLL", "t-digest", "Bytes (EulerSketch; KLL; t-digest)"], rows))
    md.append("What these datasets show: on smooth data all three return values close to the truth at the median. In long tails and around spikes, a small error in rank becomes a large error in value for the rank-error sketches, while EulerSketch stays within α. On rank error the order is the other way round wherever many values share a bucket.\n")
    d = "api_latency_ms"
    if d in rankd and rankd[d]:
        n = 10 ** 6
        bg = plots.Background(d)
        q = qrows(d, n, 5)
        rr = [r for r in rankd[d] if int(r["size"]) == n and r["eulersketch_level"] == "5" and r["match"] in ("equal_size", "smallest_possible")]
        pick = lambda s: [(float(r["q"]), float(r["estimate"])) for r in rr if r["sketch"] == s and r["trial"] == "0"]
        fig = plots.DatasetFigure(bg, "api_latency_ms: estimates of p1 to p99.9 at equal size", "each marker sits at the height of the q asked for and at the value the sketch returned (1M values, sized to EulerSketch level 5)", cdf_height=360).draw().overlay_estimates([("EulerSketch", plots.BLUE, [(float(k), float(q[k]["estimate"])) for k, _ in QS]), ("KLL", plots.ORANGE, pick("kll")), ("t-digest", plots.AQUA, pick("tdigest"))])
        alt = "The distribution of api_latency_ms with the p1 to p99.9 estimates of EulerSketch, KLL and t-digest marked on the cumulative panel. EulerSketch's markers sit on the curve at every quantile. In the tail, where the curve is nearly flat between the timeout spikes, the KLL and t-digest markers sit far to the left or right of it: a small rank error there is a large value error. The tables above hold every number."
        with open(os.path.join(fig_dir, "estimates_api_latency_ms.svg"), "w") as fh:
            fh.write(fig.render(alt))
        md.append("![%s](figures/estimates_api_latency_ms.svg)\n" % alt)
    md.append("### What the result files hold\n")
    md.append("[`results/rank_comparison/`](results/rank_comparison) has one file per dataset, and one row per sketch, setting, run and quantile. EulerSketch's own rows are in [`results/quantiles/`](results/quantiles).\n")
    md.append(table(["Column", "Meaning"], [
        ["`dataset`", "The dataset's name in the [catalog](DATASETS.md)"],
        ["`size`", "How many values the sketch was built from: the first 1,000,000 or 10,000,000 of the dataset"],
        ["`eulersketch_level`", "The EulerSketch accuracy level this row is matched against, 5 or 8. It is 0 for the default-setting rows, which are matched against nothing"],
        ["`match`", "Why this setting was chosen. `equal_size`: the largest setting whose bytes are at most the EulerSketch's. `smallest_possible`: the library's smallest setting, used when even that is larger than the EulerSketch. `equal_accuracy`: the first setting on the ladder whose value error at p50, p99 and p99.9 is within the level's relative error. `accuracy_not_reached`: the largest setting on the ladder, which was still outside it. `default`: the library's default setting. `same_accuracy`: DDSketch built at the level's relative accuracy"],
        ["`sketch`", "`kll`, `tdigest` or `ddsketch`"],
        ["`setting`", "The library's parameter: k for KLL, compression for t-digest, relative accuracy for DDSketch"],
        ["`bytes`", "The sketch's serialized size: `toByteArray` for KLL, `smallByteSize` for t-digest, the compact encoding for DDSketch"],
        ["`trial`", "The run number, 0 to 4 for KLL, which is randomized, and 0 for the others"],
        ["`q`", "The quantile asked for, from 0.01 to 0.999"],
        ["`exact`", "The exact quantile of the raw values, from the committed ground truth"],
        ["`estimate`", "The value the sketch returned"],
        ["`value_rel_err`", "\\|estimate − exact\\| ÷ \\|exact\\|"],
        ["`true_rank_at_or_below`", "The share of the raw values at or below the estimate: the rank the returned value really has"],
        ["`rank_err`", "`true_rank_at_or_below` minus `q`"],
    ]))

    # ---- Two-sample tests ----
    md.append("## Two-sample tests\n")
    md.append("The two tests were run through the released library on sketches at levels 5, 8 and 11 (about 1%, 0.125% and 0.016%), next to the same large-sample tests computed on the raw values. Pairs are described under [paired datasets](DATASETS.md#paired-datasets-for-the-two-sample-tests).\n")
    rates = read(os.path.join(RESULTS, "tests_rejection_rates.csv"))
    inputs = ["raw", "level 5", "level 8", "level 11"]

    def rate_table(rows_in, nominal):
        keyed = {}
        for r in rows_in:
            if r["nominal_rate"] != nominal:
                continue
            keyed.setdefault((r["pair"], r["unit"], r["values_per_arm"], r["trials"], r["test"]), {})[r["input"]] = r
        out_rows = []
        for (pair, unit, n, trials, test), by in keyed.items():
            out_rows.append(["`%s`" % pair, unit, b(int(n)), b(int(trials)), "Mann-Whitney" if test == "mann_whitney" else "Threshold"] + [p(num(by[i]["rejection_rate"])) if by[i]["rejection_rate"] else "no p-value" for i in inputs])
        return out_rows
    null = [r for r in rates if r["pair"].startswith("pair_identical") or r["pair"] == "pair_clustered"]
    md.append("### False-positive rate when the two arms are the same\n")
    md.append("The share of trials rejected at a 5% threshold. It should be near 5%. With 3,000 trials, a true rate of 5% gives a measured rate between about 4.2% and 5.8% in 95 of 100 runs.\n")
    md.append(table(["Pair", "Unit", "Values per arm", "Trials", "Test", "Raw values", "Level 5", "Level 8", "Level 11"], rate_table(null, "0.05")))
    md.append("`pair_clustered` is the unit-of-analysis case. Its arms are identical, but each user contributes about 10 correlated events. Tested as one value per event, both tests reject far more often than 5%, on raw values and on sketches alike: the values are not independent, and no test of this kind can know. Tested as one value per user (each user's mean), the rate returns to the nominal one.\n")
    for r in null:
        if r["nominal_rate"] == "0.05" and r["test"] == "mann_whitney" and r["input"] == "level 5":
            headline["fpr_mw_l5_%s_%s" % (r["pair"], r["unit"].replace(" ", "_"))] = num(r["rejection_rate"])
    md.append("### Power when the arms differ\n")
    md.append("The share of trials rejected at a 5% threshold. Higher is better. Bucketing can cost power only for differences smaller than a bucket.\n")
    md.append(table(["Pair", "Unit", "Values per arm", "Trials", "Test", "Raw values", "Level 5", "Level 8", "Level 11"], rate_table([r for r in rates if r not in null], "0.05")))
    md.append("`pair_price_change` is the discrete case: 9.99 and 10.03 share a bucket at level 5, so the level-5 sketch cannot see the change at all, and level 8 separates them and matches the raw test.\n")
    errs = read(os.path.join(RESULTS, "tests_error.csv"))
    md.append("### Mann-Whitney: actual error and guaranteed bound, against the test's sampling noise\n")
    md.append("The sketch's probability differs from the raw-data probability by at most half the share of pairs that share a bucket; that is the guaranteed bound (half the gap between `probability_lower` and `probability_upper`). The sampling noise is the standard error of the probability when the arms are the same. Each cell is the median over trials of the quantity divided by that noise.\n")
    keyed = {}
    for r in errs:
        keyed.setdefault((r["pair"], int(r["values_per_arm"]), int(r["level"])), []).append(r)
    rows = []
    for (pair, n, level), rs in sorted(keyed.items()):
        a = median([float(r["actual_error_over_noise"]) for r in rs])
        bd = median([float(r["bound_half_width_over_noise"]) for r in rs])
        rows.append(["`%s`" % pair, b(n), level, g(a, 2), g(bd, 3), g(median([float(r["sampling_noise"]) for r in rs]), 2), len(rs)])
        headline["mw_%s_%d_%d" % (pair, n, level)] = (a, bd)
    md.append(table(["Pair", "Values per arm", "Level", "Actual error ÷ noise", "Bound ÷ noise", "Noise", "Trials"], rows))
    md.append("The bound does not shrink as samples grow, while the noise does, so the bound grows relative to the noise. The actual error shrinks with the noise on continuous data. On data with ties (`pair_identical_poisson`, `pair_poisson_shift`, `pair_price_change`) the bound stays wide at every level even where the answer is exact, because the sketch cannot tell equal values from different values in one bucket.\n")
    md.append("### Raw and sketch p-values side by side\n")
    md.append("The first trial of each pair at 200,000 values per arm. The threshold test's sketch p-value is for a split at the top of the threshold's bucket, so its shares can differ from the raw shares at the threshold itself.\n")
    rows = []
    for (pair, n, level), rs in sorted(keyed.items()):
        if n != 200000:
            continue
        r = [x for x in rs if x["trial"] == "0"][0]
        rows.append(["`%s`" % pair, level, g(num(r["raw_p_value"]), 3), g(num(r["sketch_p_value"]), 3), g(num(r["raw_threshold_p_value"]), 3), g(num(r["sketch_threshold_p_value"]), 3), "%s / %s" % (p(num(r["raw_share_a"])), p(num(r["raw_share_b"]))), "%s / %s" % (p(num(r["sketch_share_a"])), p(num(r["sketch_share_b"])))])
        headline["p_%s_%d" % (pair, level)] = (num(r["raw_p_value"]), num(r["sketch_p_value"]))
    md.append(table(["Pair", "Level", "Mann-Whitney p, raw", "Mann-Whitney p, sketch", "Threshold p, raw", "Threshold p, sketch", "Raw shares above (A / B)", "Sketch shares above (A / B)"], rows))
    md.append("Files: [`results/tests_rejection_rates.csv`](results/tests_rejection_rates.csv) and [`results/tests_error.csv`](results/tests_error.csv).\n")

    # ---- Standard deviation ----
    md.append("## Standard deviation from buckets\n")
    md.append("EulerSketch has no standard-deviation function. This is the evidence behind that decision ([design notes](../docs/DESIGN.md)): the standard deviation computed from bucket values alone, against the truth, on 1M values. The bound is α × √(1 + 1/CV²), where CV is the standard deviation divided by the mean.\n")
    rows = []
    for r in read(os.path.join(RESULTS, "stddev.csv")):
        rows.append(["`%s`" % r["dataset"], r["level"], g(num(r["cv"]), 3), g(num(r["true_sd"]), 5), g(num(r["bucket_sd"]), 5), p(num(r["rel_err"])) if r["rel_err"] else "true value is 0", p(num(r["bound_rel_err"])) if r["bound_rel_err"] else "none"])
        headline["sd_%s_%s" % (r["dataset"], r["level"])] = num(r["rel_err"])
    md.append(table(["Dataset", "Level", "CV", "True std dev", "From buckets", "Relative error", "Bound"], rows))
    md.append("`one_bucket_spread` and `all_identical` land in the same single bucket at level 5 and encode to the same bytes, yet one has a standard deviation of 0 and the other does not. No function of the bytes can be right for both. File: [`results/stddev.csv`](results/stddev.csv).\n")

    # ---- Speed ----
    md.append("## Speed\n")
    md.append("Timings of the Rust port on the machine under [Environment](#environment), best of five runs, on sketches of 10M lognormal values. They depend on the machine; read them as orders of magnitude. The other ports were not timed in this run.\n")
    rows = []
    for r in read(os.path.join(RESULTS, "speed_rust.csv")):
        rows.append([r["operation"].replace("_", " "), r["level"], r["value"], r["unit"], r["detail"]])
        headline["speed_%s_%s" % (r["operation"], r["level"])] = float(r["value"])
    md.append(table(["Operation", "Level", "Time", "Unit", "On"], rows))

    # ---- The short version ----
    h = headline
    lines = ["## The short version\n"]
    if "catalog_10m_euler" in h:
        lines.append("- **Size.** At level 5 (about 1%%) and 10M values, a sketch averages %s bytes over %d datasets, against %s bytes for DDSketch's compact encoding (%.1f× larger), before any compression. Each level roughly doubles the size." % (b(h["catalog_10m_euler"]), h["catalog_10m_datasets"], b(h["catalog_10m_compact"]), h["catalog_10m_compact"] / h["catalog_10m_euler"]))
    lines.append("- **Accuracy.** %s quantile estimates were checked against exact values across %d datasets, 16 levels and up to 100M values. %s were outside the guarantee." % (b(h["accuracy_checks"]), len(names), b(h["accuracy_outside"])))
    lines.append("- **Bounds.** The true sum or mean was inside the reported bounds in %s of %s checks. Rank-bound width depends on the data: it shrinks as the data's spread on a log scale grows, and a repeated value sets a floor." % (b(h["sum_inside"]), b(h["sum_total"])))
    if "latency_p99_kll" in h:
        lines.append("- **Against rank-error sketches.** On the latency dataset with timeout spikes, at 1M values and equal size, the value error at p99 was %s for EulerSketch, %s for KLL and %s for t-digest." % (p(h["latency_p99_euler"]), p(h["latency_p99_kll"]), p(h["latency_p99_tdigest"])))
        ea = h.get("equal_accuracy_l5")
        if ea and ea.get("tdigest_median_ratio") and ea.get("kll_median_ratio"):
            lines[-1] += " To match level 5's value accuracy at p50, p99 and p99.9 on 15 datasets, t-digest needed a median %s the EulerSketch's size and KLL a median %s where it got there at all; neither guarantees it on other data." % (times(ea["tdigest_median_ratio"]), times(ea["kll_median_ratio"]))
    lines.append("- **Two-sample tests.** With identical arms, both tests reject at the nominal rate on sketches as on raw values. Tested per event on clustered data they over-reject, as any test would; one value per user restores the rate.\n")
    md[short_at] = "\n".join(lines)

    with open(os.path.join(out, "RESULTS.md"), "w") as fh:
        fh.write("\n".join(md))
    with open(os.path.join(out, "results", "headline.json") if out == HERE else os.path.join(out, "headline.json"), "w") as fh:
        json.dump(h, fh, indent=2, sort_keys=True)
        fh.write("\n")


def render(out):
    dataset_page(out)
    results_page(out)


# ---------------------------------------------------------------------------------------------
# check


def check(parts):
    """A small run must reproduce the committed rows, and rendering must reproduce the pages."""
    problems = []
    compared = 0
    for suffix, kind in PER_DATASET:
        if suffix == "rank":
            continue  # KLL is randomized, so its rows are not reproducible.
        for path in sorted(glob.glob(os.path.join(parts, "*." + suffix + ".csv"))):
            name = os.path.basename(path)[: -len("." + suffix + ".csv")]
            committed_path = os.path.join(RESULTS, kind, name + ".csv")
            if not os.path.exists(committed_path):
                problems.append("%s: no committed %s results" % (name, kind))
                continue
            key = lambda r: (r["size"], r["level"], r.get("q", ""))
            committed = {key(r): r for r in read(committed_path)}
            for r in read(path):
                compared += 1
                if committed.get(key(r)) != r:
                    problems.append("%s %s size %s level %s: the run does not match the committed row" % (kind, name, r["size"], r["level"]))
                    break
    import tempfile
    with tempfile.TemporaryDirectory() as tmp:
        render(tmp)
        for root, _, files in os.walk(tmp):
            for name in files:
                rel = os.path.relpath(os.path.join(root, name), tmp)
                target = os.path.join(HERE, "results", rel) if rel == "headline.json" else os.path.join(HERE, rel)
                if not os.path.exists(target):
                    problems.append("%s is not committed" % rel)
                elif open(target, "rb").read() != open(os.path.join(root, name), "rb").read():
                    problems.append("%s is out of date: run `python3 report.py render`" % rel)
    if problems:
        print("FAILED:")
        for line in problems[:40]:
            print("  " + line)
        sys.exit(1)
    print("Smoke run matches the committed results (%d rows compared) and the rendered pages are current." % compared)


if __name__ == "__main__":
    if len(sys.argv) >= 3 and sys.argv[1] == "publish":
        publish(sys.argv[2])
    elif len(sys.argv) >= 2 and sys.argv[1] == "render":
        render(HERE)
    elif len(sys.argv) >= 3 and sys.argv[1] == "check":
        check(sys.argv[2])
    else:
        print(__doc__)
        sys.exit(2)
