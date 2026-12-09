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
SMOOTH5 = ["normal_100_15", "uniform_0_1000", "exponential_100", "lognormal_4_1", "pareto_15"]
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


def profile(t):
    return [g(num(t["sd_ln_abs"]), 3), g(num(t["log10_dynamic_range"]), 3), p(num(t["tie_share"]))]


PROFILE_HEADER = ["Std dev of ln\\|x\\|", "Decades", "Tied"]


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
    md.append("- [The short version](#the-short-version)\n- [Environment](#environment)\n- [Size](#size)\n- [Accuracy of quantiles](#accuracy-of-quantiles)\n- [Rank error and rank-bound width](#rank-error-and-rank-bound-width)\n- [Sum and mean](#sum-and-mean)\n- [Value error of KLL and t-digest at equal size](#value-error-of-kll-and-t-digest-at-equal-size)\n- [Two-sample tests](#two-sample-tests)\n- [Standard deviation from buckets](#standard-deviation-from-buckets)\n- [Speed](#speed)\n")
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
    md.append("A sketch's size depends on the range of its values and on its accuracy level, and only slowly on how many values it holds. Sizes are in bytes for one sketch. \"zstd\" compresses one sketch by itself at zstd's default level; Parquet compresses whole pages of sketches, which usually does better.\n")
    md.append("### The five smooth distributions of the original format benchmark, at level 5 (about 1%)\n")
    md.append("Mean over `normal_100_15`, `uniform_0_1000`, `exponential_100`, `lognormal_4_1` and `pareto_15`. DDSketch is built at the same relative accuracy.\n")
    sizes_all = [10, 100, 1000, 10 ** 4, 10 ** 5, 10 ** 6, 10 ** 7, 10 ** 8]
    have5 = [n for n in SMOOTH5 if n in size]
    rows, series = [], {"e": [], "c": [], "pb": []}
    for n in sizes_all:
        rs = [srow(d, n, 5) for d in have5]
        if not rs or any(r is None for r in rs):
            continue
        mean = lambda col: sum(float(r[col]) for r in rs) / len(rs)
        e, ez, pb, pbz, c, cz = (mean(k) for k in ("eulersketch_bytes", "eulersketch_zstd_bytes", "ddsketch_protobuf_bytes", "ddsketch_protobuf_zstd_bytes", "ddsketch_compact_bytes", "ddsketch_compact_zstd_bytes"))
        rows.append([n_label(n), b(e), b(ez), b(pb), b(pbz), b(c), b(cz), "%.1f×" % (pb / e), "%.1f×" % (c / e)])
        series["e"].append(e); series["c"].append(c); series["pb"].append(pb)
        if n == 10 ** 7:
            headline.update(smooth5_10m_euler=e, smooth5_10m_proto=pb, smooth5_10m_compact=c, smooth5_10m_euler_zstd=ez)
    md.append(table(["Values", "EulerSketch", "EulerSketch + zstd", "DDSketch protobuf", "protobuf + zstd", "DDSketch compact", "compact + zstd", "protobuf ÷ EulerSketch", "compact ÷ EulerSketch"], rows))
    if rows:
        labels = [r[0] for r in rows]
        with open(os.path.join(fig_dir, "size_by_count.svg"), "w") as fh:
            fh.write(plots.line_chart("Bytes per sketch by number of values, level 5 (about 1%)", "Mean encoded bytes over five smooth distributions at each size. " + "; ".join("%s values: EulerSketch %s, DDSketch compact %s, DDSketch protobuf %s" % (l, b(e), b(c), b(pb)) for l, e, c, pb in zip(labels, series["e"], series["c"], series["pb"])) + ".", labels, [("EulerSketch", plots.BLUE, series["e"]), ("DDSketch compact", plots.ORANGE, series["c"]), ("DDSketch protobuf", plots.AQUA, series["pb"])], "bytes (log scale)", log_y=True))
        md.append("![Line chart of mean bytes per sketch against the number of values, on a log scale, for EulerSketch, DDSketch compact and DDSketch protobuf. EulerSketch is the smallest at every size; the table above holds every number.](figures/size_by_count.svg)\n")

    md.append("### By accuracy level, at 10M values\n")
    md.append("\"Five smooth\" is the mean over the same five distributions. \"Catalog median\" and \"largest\" are over every dataset in the catalog that has 10M values.\n")
    rows, se, sc, sp = [], [], [], []
    for level in range(1, 17):
        rs = [srow(d, 10 ** 7, level) for d in have5]
        if not rs or any(r is None for r in rs):
            continue
        e = sum(float(r["eulersketch_bytes"]) for r in rs) / len(rs)
        ez = sum(float(r["eulersketch_zstd_bytes"]) for r in rs) / len(rs)
        c = sum(float(r["ddsketch_compact_bytes"]) for r in rs) / len(rs)
        pb = sum(float(r["ddsketch_protobuf_bytes"]) for r in rs) / len(rs)
        every = [(float(r["eulersketch_bytes"]), d) for d in names for r in [srow(d, 10 ** 7, level)] if r]
        biggest = max(every)
        rows.append([level, p(levels[level]), b(e), b(ez), b(c), b(pb), b(median([x[0] for x in every])), "%s (`%s`)" % (b(biggest[0]), biggest[1])])
        se.append(e); sc.append(c); sp.append(pb)
        headline["smooth5_10m_level_%d" % level] = e
    md.append(table(["Level", "Relative error", "EulerSketch, five smooth", "+ zstd", "DDSketch compact", "DDSketch protobuf", "EulerSketch, catalog median", "EulerSketch, largest"], rows))
    if rows:
        with open(os.path.join(fig_dir, "size_by_level.svg"), "w") as fh:
            fh.write(plots.line_chart("Bytes per sketch by accuracy level, 10M values", "Mean encoded bytes over five smooth distributions at 10M values for each accuracy level from 1 to 16, on a log scale. Each level roughly doubles the size.", [str(r[0]) for r in rows], [("EulerSketch", plots.BLUE, se), ("DDSketch compact", plots.ORANGE, sc), ("DDSketch protobuf", plots.AQUA, sp)], "bytes (log scale)", log_y=True))
        md.append("![Line chart of mean bytes per sketch against accuracy level 1 to 16 at 10M values, on a log scale, for EulerSketch, DDSketch compact and DDSketch protobuf. Each level roughly doubles the size; the table above holds every number.](figures/size_by_level.svg)\n")

    md.append("### By dataset, at level 5 (about 1%) and each dataset's largest size\n")
    md.append("Sorted by EulerSketch size. The profile columns describe the dataset: the standard deviation of ln|x| over nonzero values, the decades between the smallest and largest nonzero magnitude, and the share of values that are repeated.\n")
    rows = []
    for d in names:
        n = max(truth[d])
        r = srow(d, n, 5)
        if not r:
            continue
        e = float(r["eulersketch_bytes"])
        pb = num(r["ddsketch_protobuf_bytes"])
        c = num(r["ddsketch_compact_bytes"])
        rows.append((e, ["`%s`" % d, n_label(n)] + profile(truth[d][n]) + [b(e), b(float(r["eulersketch_zstd_bytes"])), b(pb) if pb else "rejected", b(c) if c else "rejected", "%.1f×" % (pb / e) if pb else "", "%.1f×" % (c / e) if c else ""]))
    rows.sort(key=lambda x: x[0])
    md.append(table(["Dataset", "Values"] + PROFILE_HEADER + ["EulerSketch", "+ zstd", "DDSketch protobuf", "DDSketch compact", "protobuf ÷ EulerSketch", "compact ÷ EulerSketch"], [r[1] for r in rows]))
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
    md.append("EulerSketch guarantees the value it returns, not the rank. Two things were measured for the rank, side by side:\n\n- **Actual rank error:** the true rank of the returned value in the raw data (the share of values at or below it) minus the q asked for.\n- **Rank-bound width:** the gap between the lower and upper rank bounds that `quantile_with_bounds` reports. The bounds are certain. Their width is the share of all values in the selected bucket.\n\nBoth depend on the data. The table is for level 5 (about 1%) at each dataset's largest size, sorted by the standard deviation of ln|x|.\n")
    rows, points = [], []
    stat = {}
    for d in names:
        n = max(truth[d])
        q = qrows(d, n, 5)
        if not q:
            continue
        t = truth[d][n]
        sd_ln = num(t["sd_ln_abs"])
        w = {l: float(q[k]["rank_bound_width"]) for k, l in QS}
        e = {l: abs(float(q[k]["rank_err"])) for k, l in QS}
        stat[d] = dict(sd_ln=sd_ln, decades=num(t["log10_dynamic_range"]), tie=num(t["tie_share"]), sd=num(t["sd"]), cv=(num(t["sd"]) / abs(num(t["mean"])) if num(t["sd"]) is not None and num(t["mean"]) else None), w=w, e=e)
        rows.append((sd_ln if sd_ln is not None else -1, ["`%s`" % d] + profile(t) + [p(w["p50"]), p(w["p90"]), p(w["p99"]), p(w["p99.9"]), p(e["p50"]), p(e["p99"])]))
        if sd_ln and w["p50"] > 0:
            points.append((sd_ln, w["p50"], d if family[d] != "textbook" or d in ("normal_100_1", "lognormal_0_2", "loguniform_12_decades", "pareto_15") else ""))
    rows.sort(key=lambda x: x[0])
    md.append(table(["Dataset"] + PROFILE_HEADER + ["Width at p50", "Width at p90", "Width at p99", "Width at p99.9", "\\|Rank error\\| at p50", "\\|Rank error\\| at p99"], [r[1] for r in rows]))
    md.append("### How the data's profile relates to the rank results\n")
    md.append("Spearman rank correlation across the datasets in the table above (level 5, largest size), between each property of the data and each result. A value near −1 means the result shrinks steadily as the property grows; near 0 means no steady relation.\n")
    props = [("Std dev of ln\\|x\\|", "sd_ln"), ("Decades spanned", "decades"), ("Ordinary std dev", "sd"), ("Coefficient of variation", "cv"), ("Share of tied values", "tie")]
    crow = []
    for label, key in props:
        cells = [label]
        for metric, ql in (("w", "p50"), ("w", "p99"), ("e", "p50"), ("e", "p99")):
            pairs_ = [(s[key], s[metric][ql]) for s in stat.values() if s[key] is not None]
            cells.append("%.2f" % spearman([a for a, _ in pairs_], [c for _, c in pairs_]) if len(pairs_) > 3 else "")
            headline["spearman_%s_%s_%s" % (key, metric, ql)] = cells[-1]
        cells.append(len([1 for s in stat.values() if s[key] is not None]))
        crow.append(cells)
    md.append(table(["Property of the data", "Width at p50", "Width at p99", "\\|Rank error\\| at p50", "\\|Rank error\\| at p99", "Datasets"], crow))
    md.append("What these datasets show:\n\n- **Spread on a log scale is the property that tracks the bound width.** Data spread over more log-scale distance puts a smaller share of values in any one bucket. Ordinary standard deviation tracks it less well, because it measures spread in units, not in ratios.\n- **Ties set a floor.** A value repeated many times puts all its copies in one bucket, so the width at a quantile that lands on a spike is at least that spike's share, at every level. `all_identical`, the count datasets and the price datasets show this.\n- **The actual rank error is usually far smaller than the width,** and never larger, because the returned value lies inside the selected bucket.\n- **These are observations from synthetic datasets, not laws.** Mixtures break the pattern: a dataset can be wide overall and still have a dense cluster at one quantile (see `batch_two_sizes` and `sensor_temperature`). Check the bounds on your own data with `euler_sketch_quantile_with_bounds`.\n")
    if points:
        with open(os.path.join(fig_dir, "rank_width_by_spread.svg"), "w") as fh:
            fh.write(plots.scatter("Rank-bound width at p50 by log-scale spread, level 5", "Scatter of each dataset's rank-bound width at the median (log scale) against the standard deviation of ln|x| (log scale). Width falls as log-scale spread grows; datasets with heavy ties sit above the trend.", points, "standard deviation of ln|x| (log scale)", "rank-bound width at p50 (log scale)", log_x=True, log_y=True))
        md.append("![Scatter of rank-bound width at the median against the standard deviation of ln|x|, both on log scales, one point per dataset at level 5. Width falls as the spread grows; the table above holds every number.](figures/rank_width_by_spread.svg)\n")
    md.append("### Four reference distributions at level 5 and 1M values\n")
    md.append("The specification quotes this table under [Bounds, sums and subtraction](../docs/SPEC.md#bounds-sums-and-subtraction).\n")
    rows = []
    for d, label in (("lognormal_0_1", "Lognormal (σ = 1)"), ("exponential_100", "Exponential"), ("pareto_15", "Pareto (shape 1.5)"), ("integers_1_1000", "Whole numbers 1 to 1,000, uniform")):
        if d in quant:
            q = qrows(d, 10 ** 6, 5)
            if q:
                rows.append([label] + [p(float(q[k]["rank_bound_width"])) for k in ("0.5", "0.9", "0.99", "0.999")])
                for k, l in (("0.5", "p50"), ("0.9", "p90"), ("0.99", "p99"), ("0.999", "p99.9")):
                    headline["width_%s_%s" % (d, l)] = float(q[k]["rank_bound_width"])
    md.append(table(["Distribution", "p50", "p90", "p99", "p99.9"], rows))
    md.append("### Width at p50 by level, 1M values\n")
    md.append("Each level halves the bucket width, so on smooth data it halves the rank-bound width. On data with ties it stops helping once each distinct value has its own bucket.\n")
    show = [d for d in ("lognormal_0_1", "normal_100_1", "api_latency_ms", "order_values", "poisson_5") if d in quant]
    rows = []
    for level in range(1, 17):
        cells = [level, p(levels[level])]
        for d in show:
            q = qrows(d, 10 ** 6, level)
            cells.append(p(float(q["0.5"]["rank_bound_width"])) if q else "")
        rows.append(cells)
    md.append(table(["Level", "Relative error"] + ["`%s`" % d for d in show], rows))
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
    md.append("## Value error of KLL and t-digest at equal size\n")
    md.append("KLL (Apache DataSketches) bounds the error in rank. t-digest is usually accurate in rank near the tails, with no hard bound. Neither bounds the error in the returned value. This section measures that value error at the same quantiles, with each sketch set to the largest size that is at most the EulerSketch's size at level 5, and reports the rank error too, so the comparison is fair in both directions.\n\n- KLL is randomized, so it was run 5 times; the table gives its median, and its worst run in parentheses.\n- \"Value error\" is |estimate − exact| ÷ |exact|. \"Rank error\" is the true rank of the returned value minus q.\n- Where even the smallest KLL (k = 8) is larger than the EulerSketch, the setting column says so.\n")
    rankd = {d: result("rank_comparison", d) for d in names}
    for n in (10 ** 6, 10 ** 7):
        rows = []
        for d in names:
            rr = [r for r in rankd[d] if int(r["size"]) == n and r["eulersketch_level"] == "5"]
            q = qrows(d, n, 5)
            if not rr or not q:
                continue
            e_bytes = int(srow(d, n, 5)["eulersketch_bytes"])
            for qk, ql in (("0.5", "p50"), ("0.99", "p99"), ("0.999", "p99.9")):
                k = [r for r in rr if r["sketch"] == "kll" and float(r["q"]) == float(qk)]
                t = [r for r in rr if r["sketch"] == "tdigest" and float(r["q"]) == float(qk)]
                kv = [float(r["value_rel_err"]) for r in k]
                kr = [abs(float(r["rank_err"])) for r in k]
                tv, tr = float(t[0]["value_rel_err"]), abs(float(t[0]["rank_err"]))
                ev, er = float(q[qk]["rel_err"]), abs(float(q[qk]["rank_err"]))
                rows.append(["`%s`" % d if ql == "p50" else "", ql, g(float(q[qk]["exact"]), 5),
                             p(ev), "%s (%s)" % (p(median(kv)), p(max(kv))), p(tv),
                             p(er), "%s (%s)" % (p(median(kr)), p(max(kr))), p(tr),
                             "%s B; KLL %s, %s B; t-digest %s, %s B" % (b(e_bytes), k[0]["setting"], b(int(k[0]["bytes"])), t[0]["setting"].replace("compression=", "δ="), b(int(t[0]["bytes"]))) if ql == "p50" else ""])
                if d == "api_latency_ms" and n == 10 ** 6:
                    headline["latency_%s_euler" % ql] = ev
                    headline["latency_%s_kll" % ql] = median(kv)
                    headline["latency_%s_tdigest" % ql] = tv
        if rows:
            md.append("### At %s values, sized to match EulerSketch level 5\n" % n_label(n))
            md.append(table(["Dataset", "Quantile", "Exact value", "Value error: EulerSketch", "KLL", "t-digest", "\\|Rank error\\|: EulerSketch", "KLL", "t-digest", "Sizes (EulerSketch; KLL; t-digest)"], rows))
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
        md.append("### At 1M values, each library at its default setting\n")
        md.append("KLL at k = 200 and t-digest at compression 100, against EulerSketch at its default level 5. Sizes differ here; the last column gives them.\n")
        md.append(table(["Dataset", "p99 value error: EulerSketch", "KLL", "t-digest", "p99.9 value error: EulerSketch", "KLL", "t-digest", "Bytes (EulerSketch; KLL; t-digest)"], rows))
    md.append("What these datasets show: on smooth data all three return values close to the truth at the median. In long tails and around spikes, a small error in rank becomes a large error in value for the rank-error sketches, while EulerSketch stays within α. On rank error the order is the other way round wherever many values share a bucket. Every row, including each KLL run, is in [`results/rank_comparison/`](results/rank_comparison).\n")
    d = "api_latency_ms"
    if d in rankd and rankd[d]:
        n = 10 ** 6
        bg = plots.Background(d)
        q = qrows(d, n, 5)
        rr = [r for r in rankd[d] if int(r["size"]) == n and r["eulersketch_level"] == "5"]
        pick = lambda s: [(float(r["q"]), float(r["estimate"])) for r in rr if r["sketch"] == s and r["trial"] == "0"]
        fig = plots.DatasetFigure(bg, "api_latency_ms: estimates of p1 to p99.9 at equal size", "each marker sits at the height of the q asked for and at the value the sketch returned (1M values, sized to EulerSketch level 5)").draw().overlay_estimates([("EulerSketch", plots.BLUE, [(float(k), float(q[k]["estimate"])) for k, _ in QS]), ("KLL", plots.ORANGE, pick("kll")), ("t-digest", plots.AQUA, pick("tdigest"))])
        alt = "The distribution of api_latency_ms with the p1 to p99.9 estimates of EulerSketch, KLL and t-digest marked on the cumulative panel. EulerSketch's markers sit on the curve at every quantile. In the tail, where the curve is nearly flat between the timeout spikes, the KLL and t-digest markers sit far to the left or right of it: a small rank error there is a large value error. The tables above hold every number."
        with open(os.path.join(fig_dir, "estimates_api_latency_ms.svg"), "w") as fh:
            fh.write(fig.render(alt))
        md.append("![%s](figures/estimates_api_latency_ms.svg)\n" % alt)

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
    if "smooth5_10m_euler" in h:
        lines.append("- **Size.** At level 5 (about 1%%) and 10M values, a sketch averages %s bytes over five smooth distributions, against %s bytes for DDSketch's protobuf encoding (%.1f× larger) and %s for its compact encoding (%.1f×). Each level roughly doubles the size." % (b(h["smooth5_10m_euler"]), b(h["smooth5_10m_proto"]), h["smooth5_10m_proto"] / h["smooth5_10m_euler"], b(h["smooth5_10m_compact"]), h["smooth5_10m_compact"] / h["smooth5_10m_euler"]))
    lines.append("- **Accuracy.** %s quantile estimates were checked against exact values across %d datasets, 16 levels and up to 100M values. %s were outside the guarantee." % (b(h["accuracy_checks"]), len(names), b(h["accuracy_outside"])))
    lines.append("- **Bounds.** The true sum or mean was inside the reported bounds in %s of %s checks. Rank-bound width depends on the data: it shrinks as the data's spread on a log scale grows, and a repeated value sets a floor." % (b(h["sum_inside"]), b(h["sum_total"])))
    if "latency_p99_kll" in h:
        lines.append("- **Against rank-error sketches.** On the latency dataset with timeout spikes, at 1M values and equal size, the value error at p99 was %s for EulerSketch, %s for KLL and %s for t-digest." % (p(h["latency_p99_euler"]), p(h["latency_p99_kll"]), p(h["latency_p99_tdigest"])))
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
