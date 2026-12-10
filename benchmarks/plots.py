"""SVG figures for the EulerSketch benchmark, written with the standard library only.

The centre of this file is one reusable layer, `DatasetFigure`: it draws a dataset's standard
picture (its shape on a log scale, its cumulative distribution and its exact quantiles) from the
committed background file in `backgrounds/`, and exposes the x scale so that a result can be
drawn on top of the data it came from. The overlays below all use it.

Output is deterministic: fixed fonts, fixed number formatting, no timestamps and no generated
ids, so regenerating an unchanged figure gives an identical file.
"""

import csv
import math
import os

HERE = os.path.dirname(os.path.abspath(__file__))

# Colours: three categorical hues that stay apart for colour-blind readers, and text inks.
BLUE = "#257de0"
ORANGE = "#f47230"
AQUA = "#00b894"
TEXT = "#191919"
MUTED = "#666666"
GRID = "#e4e4e4"
SURFACE = "#ffffff"
FONT = "Helvetica, Arial, sans-serif"

BINS_PER_DECADE = 20
QUANTILE_LABELS = ["p1", "p10", "p50", "p90", "p99", "p99.9"]


def f(x):
    """A coordinate with two decimals and no trailing zeros."""
    s = "%.2f" % x
    s = s.rstrip("0").rstrip(".") if "." in s else s
    return "0" if s == "-0" else s


def esc(text):
    return str(text).replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace('"', "&quot;")


def short(v):
    """A short label for a value."""
    if v == 0:
        return "0"
    a = abs(v)
    if a >= 1e7 or a < 1e-3:
        s = "%.2e" % v
        mant, exp = s.split("e")
        mant = mant.rstrip("0").rstrip(".")
        return "%se%d" % (mant, int(exp))
    if a >= 100:
        return "{:,.0f}".format(v)
    return ("%.3g" % v)


def pct(share):
    p = share * 100
    if p >= 10:
        return "%.0f%%" % p
    if p >= 1:
        return "%.1f%%" % p
    return "%.2g%%" % p


class Svg:
    def __init__(self, width, height, title, description):
        self.width, self.height = width, height
        self.parts = [
            '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 %s %s" width="%s" height="%s" role="img" font-family="%s">'
            % (f(width), f(height), f(width), f(height), FONT),
            "<title>%s</title>" % esc(title),
            "<desc>%s</desc>" % esc(description),
            '<rect width="%s" height="%s" fill="%s"/>' % (f(width), f(height), SURFACE),
        ]

    def line(self, x1, y1, x2, y2, stroke=GRID, width=1, dash=None, opacity=None):
        extra = (' stroke-dasharray="%s"' % dash if dash else "") + (' stroke-opacity="%s"' % opacity if opacity else "")
        self.parts.append('<line x1="%s" y1="%s" x2="%s" y2="%s" stroke="%s" stroke-width="%s"%s/>' % (f(x1), f(y1), f(x2), f(y2), stroke, f(width), extra))

    def rect(self, x, y, w, h, fill, opacity=None):
        extra = ' fill-opacity="%s"' % opacity if opacity else ""
        self.parts.append('<rect x="%s" y="%s" width="%s" height="%s" fill="%s"%s/>' % (f(x), f(y), f(max(w, 0)), f(max(h, 0)), fill, extra))

    def circle(self, x, y, r, fill, stroke=SURFACE):
        self.parts.append('<circle cx="%s" cy="%s" r="%s" fill="%s" stroke="%s" stroke-width="1.5"/>' % (f(x), f(y), f(r), fill, stroke))

    def path(self, d, fill="none", stroke="none", width=1, opacity=None):
        extra = ' fill-opacity="%s"' % opacity if opacity else ""
        self.parts.append('<path d="%s" fill="%s" stroke="%s" stroke-width="%s" stroke-linejoin="round"%s/>' % (d, fill, stroke, f(width), extra))

    def text(self, x, y, s, size=11, fill=MUTED, anchor="start", weight=None):
        extra = ' font-weight="%s"' % weight if weight else ""
        self.parts.append('<text x="%s" y="%s" font-size="%s" fill="%s" text-anchor="%s"%s>%s</text>' % (f(x), f(y), size, fill, anchor, extra, esc(s)))

    def render(self):
        return "\n".join(self.parts + ["</svg>", ""])


class Background:
    """A dataset's committed background data: binned counts, spikes and exact quantiles."""

    def __init__(self, name, directory=None):
        self.name = name
        self.pos, self.neg, self.lin, self.spikes, self.quantiles, self.meta = {}, {}, {}, [], {}, {}
        self.zero = 0
        path = os.path.join(directory or os.path.join(HERE, "backgrounds"), name + ".csv")
        with open(path, newline="") as fh:
            for row in csv.DictReader(fh):
                kind, key, count = row["kind"], row["key"], row["count"]
                if kind == "meta":
                    self.meta[key] = count
                elif kind == "zero":
                    self.zero = int(count)
                elif kind == "pos":
                    self.pos[int(key)] = int(count)
                elif kind == "neg":
                    self.neg[int(key)] = int(count)
                elif kind == "lin":
                    self.lin[int(key)] = int(count)
                elif kind == "spike":
                    self.spikes.append((float(key), int(count), int(row["bin"]) if row["bin"] else None))
                elif kind == "quantile":
                    self.quantiles[key] = float(count)
        self.size = int(self.meta["size"])
        self.min = float(self.meta["min"])
        self.max = float(self.meta["max"])

    def without_spikes(self, bins, sign):
        out = dict(bins)
        for value, count, b in self.spikes:
            if b is not None and (value > 0) == (sign > 0) and b in out:
                out[b] = max(0, out[b] - count)
        return out


class DatasetFigure:
    """The standard picture of a dataset, and the layer every benchmark chart draws on.

    Layout, left to right: a mirrored log axis for negative values (if any), a bar for zeros (if
    any), and a log axis for positive values. Top panel: the share of values per bin (20 bins per
    decade), with spikes drawn as separate lollipops labelled with their share. Bottom panel: the
    cumulative distribution on the same x-axis. The exact quantiles are vertical lines on both.
    """

    WIDTH = 760
    LEFT, RIGHT = 56, 20
    TOP = 34
    DENSITY_H = 150
    GAP = 34
    CDF_H = 120
    BOTTOM = 40

    def __init__(self, bg, title=None, subtitle=None, extra_height=0, cdf_height=None):
        self.bg = bg
        if cdf_height:
            self.CDF_H = cdf_height
        self.height = self.TOP + self.DENSITY_H + self.GAP + self.CDF_H + self.BOTTOM + extra_height
        self.title = title or bg.name
        self.svg = Svg(self.WIDTH, self.height, self.title, "")
        self.subtitle = subtitle
        self._layout()

    # ---- scales ----

    def _layout(self):
        bg = self.bg
        inner = self.WIDTH - self.LEFT - self.RIGHT
        self.has_neg, self.has_pos, self.has_zero = bool(bg.neg), bool(bg.pos), bg.zero > 0
        zero_w = 26 if self.has_zero or (self.has_neg and self.has_pos) else 0
        span = lambda bins: (min(bins), max(bins) + 1) if bins else (0, 0)
        self.neg_lo, self.neg_hi = span(bg.neg)
        self.pos_lo, self.pos_hi = span(bg.pos)
        # Pad narrow spans so a single bin is not stretched over the whole axis.
        def pad(lo, hi):
            if hi - lo < 10:
                extra = (10 - (hi - lo) + 1) // 2
                return lo - extra, hi + extra
            return lo, hi
        if self.has_neg:
            self.neg_lo, self.neg_hi = pad(self.neg_lo, self.neg_hi)
        if self.has_pos:
            self.pos_lo, self.pos_hi = pad(self.pos_lo, self.pos_hi)
        neg_bins = self.neg_hi - self.neg_lo
        pos_bins = self.pos_hi - self.pos_lo
        total = max(neg_bins + pos_bins, 1)
        room = inner - zero_w - (8 if self.has_neg and self.has_pos else 0)
        self.neg_w = room * neg_bins / total
        self.pos_w = room * pos_bins / total
        self.neg_x0 = self.LEFT
        self.zero_x0 = self.neg_x0 + self.neg_w + (4 if self.has_neg else 0)
        self.zero_w = zero_w
        self.pos_x0 = self.zero_x0 + zero_w + (4 if zero_w else 0)
        self.density_top = self.TOP
        self.density_bottom = self.TOP + self.DENSITY_H
        self.cdf_top = self.density_bottom + self.GAP
        self.cdf_bottom = self.cdf_top + self.CDF_H

    def bin_x(self, b, sign=1):
        """The x of the left edge of log bin b (b may be fractional)."""
        if sign > 0:
            return self.pos_x0 + (b - self.pos_lo) / max(self.pos_hi - self.pos_lo, 1) * self.pos_w
        return self.neg_x0 + (self.neg_hi - b) / max(self.neg_hi - self.neg_lo, 1) * self.neg_w

    def x(self, value):
        """The x of a value. This is the scale overlays use."""
        if value == 0:
            return self.zero_x0 + self.zero_w / 2
        b = math.log10(abs(value)) * BINS_PER_DECADE
        if value > 0:
            return min(max(self.bin_x(b, 1), self.pos_x0), self.pos_x0 + self.pos_w)
        return min(max(self.bin_x(b, -1), self.neg_x0), self.neg_x0 + self.neg_w)

    def cdf_y(self, share):
        return self.cdf_bottom - share * self.CDF_H

    # ---- drawing ----

    def _axis(self, lo, hi, sign, y):
        decades = (hi - lo) / BINS_PER_DECADE
        step = 1
        for candidate in (1, 2, 3, 5, 10, 20, 50, 100, 200):
            step = candidate
            if decades / candidate <= 7:
                break
        first = math.ceil(lo / BINS_PER_DECADE / step) * step
        k = first
        while k * BINS_PER_DECADE <= hi:
            xx = self.bin_x(k * BINS_PER_DECADE, sign)
            self.svg.line(xx, self.density_top, xx, self.density_bottom, GRID)
            self.svg.line(xx, self.cdf_top, xx, self.cdf_bottom, GRID)
            if -4 <= k <= 6:
                label = short(10.0 ** k)
            else:
                label = "1e%d" % k
            self.svg.text(xx, y, ("-" if sign < 0 else "") + label, anchor="middle")
            k += step

    def draw(self):
        bg, svg = self.bg, self.svg
        svg.text(self.LEFT, 16, self.title, size=13, fill=TEXT, weight="bold")
        if self.subtitle:
            svg.text(self.LEFT, 29, self.subtitle, size=10.5)
        axis_y = self.cdf_bottom + 14
        if self.has_neg:
            self._axis(self.neg_lo, self.neg_hi, -1, axis_y)
        if self.has_pos:
            self._axis(self.pos_lo, self.pos_hi, 1, axis_y)
        if self.zero_w:
            svg.text(self.zero_x0 + self.zero_w / 2, axis_y, "0", anchor="middle")
        svg.text(self.LEFT + (self.WIDTH - self.LEFT - self.RIGHT) / 2, axis_y + 16, "value (log scale, 20 bins per decade)", anchor="middle")
        # Density.
        pos = bg.without_spikes(bg.pos, 1)
        neg = bg.without_spikes(bg.neg, -1)
        peak = max(list(pos.values()) + list(neg.values()) + [1]) / bg.size
        self.density_peak = peak
        for bins, sign, lo, hi in ((neg, -1, self.neg_lo, self.neg_hi), (pos, 1, self.pos_lo, self.pos_hi)):
            if not bins or max(bins.values()) == 0:
                continue
            d = []
            base = self.density_bottom
            for b in range(lo, hi):
                share = bins.get(b, 0) / bg.size
                x1, x2 = self.bin_x(b, sign), self.bin_x(b + 1, sign)
                y = base - share / peak * (self.DENSITY_H - 14)
                if not d:
                    d.append("M%s %s" % (f(x1), f(base)))
                d.append("L%s %s L%s %s" % (f(x1), f(y), f(x2), f(y)))
            d.append("L%s %s Z" % (f(self.bin_x(hi, sign)), f(base)))
            svg.path(" ".join(d), fill=BLUE, opacity="0.75")
        svg.line(self.LEFT, self.density_bottom, self.WIDTH - self.RIGHT, self.density_bottom, MUTED)
        svg.text(self.LEFT - 6, self.density_top + 14, pct(peak), anchor="end")
        svg.text(self.LEFT - 6, self.density_bottom, "0", anchor="end")
        svg.text(12, self.density_top + self.DENSITY_H / 2, "share per bin", anchor="middle")
        svg.parts[-1] = svg.parts[-1].replace("<text ", '<text transform="rotate(-90 12 %s)" ' % f(self.density_top + self.DENSITY_H / 2))
        # Spikes: lollipops on their own scale, each labelled with its share.
        spikes = list(bg.spikes)
        if bg.zero and not any(v == 0 for v, _, _ in spikes):
            spikes.append((0.0, bg.zero, None))
        if spikes:
            top_share = max(c for _, c, _ in spikes) / bg.size
            labelled = sorted(spikes, key=lambda s: -s[1])[:8]
            last_label_x = -1e9
            for value, count, _ in sorted(spikes, key=lambda s: self.x(s[0])):
                share = count / bg.size
                xx = self.x(value)
                y = self.density_bottom - share / top_share * (self.DENSITY_H - 26)
                svg.line(xx, self.density_bottom, xx, y, ORANGE, 2)
                svg.circle(xx, y, 4, ORANGE)
                if (value, count, _) in labelled and xx - last_label_x > 44:
                    anchor = "end" if xx > self.WIDTH - self.RIGHT - 30 else ("start" if xx < self.LEFT + 24 else "middle")
                    svg.text(xx, y - 7, "%s: %s" % (short(value), pct(share)), size=9.5, fill=TEXT, anchor=anchor)
                    last_label_x = xx
        # Cumulative distribution.
        for share in (0, 0.5, 1):
            yy = self.cdf_y(share)
            svg.line(self.LEFT, yy, self.WIDTH - self.RIGHT, yy, GRID if share else MUTED)
            svg.text(self.LEFT - 6, yy + 4, "%d%%" % (share * 100), anchor="end")
        svg.text(12, self.cdf_top + self.CDF_H / 2, "cumulative share", anchor="middle")
        svg.parts[-1] = svg.parts[-1].replace("<text ", '<text transform="rotate(-90 12 %s)" ' % f(self.cdf_top + self.CDF_H / 2))
        d, running = [], 0
        def step_to(xx):
            yy = self.cdf_y(running / bg.size)
            d.append(("L" if d else "M") + "%s %s" % (f(xx), f(yy)))
        if self.has_neg:
            step_to(self.neg_x0)
            for b in range(self.neg_hi - 1, self.neg_lo - 1, -1):
                step_to(self.bin_x(b, -1))
                running += bg.neg.get(b, 0)
                step_to(self.bin_x(b, -1))
        if self.zero_w:
            step_to(self.zero_x0 + self.zero_w / 2)
            running += bg.zero
            step_to(self.zero_x0 + self.zero_w / 2)
        if self.has_pos:
            step_to(self.pos_x0)
            for b in range(self.pos_lo, self.pos_hi):
                step_to(self.bin_x(b + 1, 1))
                running += bg.pos.get(b, 0)
                step_to(self.bin_x(b + 1, 1))
        if d:
            svg.path(" ".join(d), stroke=BLUE, width=2)
        # Exact quantiles.
        rows = {}
        for i, label in enumerate(QUANTILE_LABELS):
            if label not in bg.quantiles:
                continue
            xx = self.x(bg.quantiles[label])
            svg.line(xx, self.density_top, xx, self.cdf_bottom, TEXT, 1, dash="3 3", opacity="0.55")
            row = 0
            while any(abs(xx - other) < 30 for other in rows.get(row, [])):
                row += 1
            rows.setdefault(row, []).append(xx)
            svg.text(xx, self.density_bottom + 12 + 10 * row, label, size=9.5, fill=TEXT, anchor="middle")
        return self

    def describe(self):
        bg = self.bg
        q = ", ".join("%s %s" % (k, short(bg.quantiles[k])) for k in QUANTILE_LABELS if k in bg.quantiles)
        parts = ["Distribution of %s over %s values from %s to %s." % (bg.name, "{:,}".format(bg.size), short(bg.min), short(bg.max))]
        if bg.zero:
            parts.append("%s of values are zero." % pct(bg.zero / bg.size))
        named = [s for s in sorted(bg.spikes, key=lambda s: -s[1]) if s[0] != 0][:5]
        if named:
            parts.append("Spikes: " + ", ".join("%s (%s)" % (short(v), pct(c / bg.size)) for v, c, _ in named) + ".")
        parts.append("Exact quantiles: %s." % q)
        return " ".join(parts)

    def render(self, description=None):
        self.svg.parts[2] = "<desc>%s</desc>" % esc(description or self.describe())
        return self.svg.render()

    # ---- overlays: results drawn on the data they came from ----

    def overlay_bucket_edges(self, level, color=ORANGE):
        """Ticks under the density panel at every bucket boundary of an accuracy level.

        Bucket i covers exp(i / s) to exp((i + 1) / s) with s = 3.125 × 2^(level − 1). Edges are
        drawn only where they are at least 1.5 pixels apart.
        """
        s = 3.125 * 2 ** (level - 1)
        per_bin = s * math.log(10) / BINS_PER_DECADE
        for sign, lo, hi, w in ((1, self.pos_lo, self.pos_hi, self.pos_w), (-1, self.neg_lo, self.neg_hi, self.neg_w)):
            if hi <= lo or w / ((hi - lo) * per_bin) < 1.5:
                continue
            i = math.ceil(lo * per_bin)
            while i / per_bin <= hi:
                xx = self.bin_x(i / per_bin, sign)
                self.svg.line(xx, self.density_bottom, xx, self.density_bottom + 6, color, 1)
                i += 1
        return self

    def overlay_rank_bounds(self, rows, color=ORANGE):
        """The certain rank bounds of each quantile's bucket, on the cumulative panel.

        `rows` are result rows with q, estimate, rank_lower and rank_upper. Each is drawn as a
        vertical bar from the lower to the upper bound at the returned value, with a dot at q.
        """
        for r in rows:
            xx = self.x(float(r["estimate"]))
            y1, y2 = self.cdf_y(float(r["rank_lower"])), self.cdf_y(float(r["rank_upper"]))
            self.svg.rect(xx - 3, y2, 6, max(y1 - y2, 1), color, opacity="0.55")
            self.svg.circle(xx, self.cdf_y(float(r["q"])), 3, color)
        return self

    def overlay_estimates(self, series):
        """Estimates of several sketches at each quantile, on the cumulative panel.

        `series` is a list of (label, colour, [(q, estimate)]). A marker sits at the height of
        the q asked for and at the x of the value returned, so its horizontal distance from the
        cumulative curve is the value error and its vertical distance is the rank error.
        """
        legend_x = self.LEFT + 8
        for i, (label, color, points) in enumerate(series):
            for q, estimate in points:
                xx, yy = self.x(estimate), self.cdf_y(q)
                if i == 0:
                    self.svg.circle(xx, yy, 4.5, color)
                elif i == 1:
                    self.svg.rect(xx - 4, yy - 4, 8, 8, color)
                else:
                    self.svg.path("M%s %s L%s %s L%s %s Z" % (f(xx), f(yy - 5.5), f(xx + 5), f(yy + 4), f(xx - 5), f(yy + 4)), fill=color)
            ly = self.cdf_top + 12 + 14 * i
            if i == 0:
                self.svg.circle(legend_x, ly - 4, 4, color)
            elif i == 1:
                self.svg.rect(legend_x - 4, ly - 8, 8, 8, color)
            else:
                self.svg.path("M%s %s L%s %s L%s %s Z" % (f(legend_x), f(ly - 9), f(legend_x + 5), f(ly), f(legend_x - 5), f(ly)), fill=color)
            self.svg.text(legend_x + 10, ly, label, size=10.5, fill=TEXT)
        return self

    def overlay_sketch_histogram(self, buckets, color=ORANGE):
        """The sketch's own bucket counts against the true shape.

        `buckets` is a list of (lower_edge, upper_edge, count) for positive buckets. Each count is
        spread evenly on the log axis and drawn as an outline at the density panel's scale.
        """
        d = []
        for lower, upper, count in buckets:
            b1 = math.log10(lower) * BINS_PER_DECADE
            b2 = math.log10(upper) * BINS_PER_DECADE
            share_per_bin = count / self.bg.size / (b2 - b1)
            y = self.density_bottom - min(share_per_bin / self.density_peak, 1.08) * (self.DENSITY_H - 14)
            d.append("M%s %s L%s %s" % (f(self.bin_x(b1)), f(y), f(self.bin_x(b2)), f(y)))
        self.svg.path(" ".join(d), stroke=color, width=1.5)
        return self

    def overlay_second_arm(self, other, color=ORANGE, label_a="arm A", label_b="arm B"):
        """A second dataset (arm B of a pair) as a translucent layer on the same axes."""
        for bins, sign, lo, hi in ((other.neg, -1, self.neg_lo, self.neg_hi), (other.pos, 1, self.pos_lo, self.pos_hi)):
            bins = other.without_spikes(bins, sign)
            if not bins:
                continue
            d = []
            for b in range(lo, hi):
                share = bins.get(b, 0) / other.size
                y = self.density_bottom - min(share / self.density_peak, 1.08) * (self.DENSITY_H - 14)
                if not d:
                    d.append("M%s %s" % (f(self.bin_x(b, sign)), f(self.density_bottom)))
                d.append("L%s %s L%s %s" % (f(self.bin_x(b, sign)), f(y), f(self.bin_x(b + 1, sign)), f(y)))
            d.append("L%s %s Z" % (f(self.bin_x(hi, sign)), f(self.density_bottom)))
            self.svg.path(" ".join(d), fill=color, opacity="0.45")
        for value, count, _ in other.spikes:
            xx = self.x(value)
            top = max(c for _, c, _ in other.spikes) / other.size
            y = self.density_bottom - (count / other.size) / top * (self.DENSITY_H - 26)
            self.svg.line(xx + 3, self.density_bottom, xx + 3, y, color, 2)
            self.svg.rect(xx - 1, y - 4, 8, 8, color)
        x0 = self.WIDTH - self.RIGHT - 120
        self.svg.rect(x0, self.density_top + 2, 10, 10, BLUE, opacity="0.75")
        self.svg.text(x0 + 14, self.density_top + 11, label_a, size=10.5, fill=TEXT)
        self.svg.rect(x0 + 60, self.density_top + 2, 10, 10, color, opacity="0.45")
        self.svg.text(x0 + 74, self.density_top + 11, label_b, size=10.5, fill=TEXT)
        return self


def linear_view(bg, title):
    """A linear-axis histogram, for data that is narrow or crosses zero."""
    width, height, left, right, top, bottom = 760, 170, 56, 20, 30, 34
    svg = Svg(width, height, title, "Linear-axis histogram of %s from %s to %s in 120 equal bins." % (bg.name, short(bg.min), short(bg.max)))
    svg.text(left, 16, title, size=13, fill=TEXT, weight="bold")
    if not bg.lin:
        return svg.render()
    bins = 120
    peak = max(bg.lin.values())
    plot_w, plot_h = width - left - right, height - top - bottom
    for i, count in sorted(bg.lin.items()):
        h = count / peak * plot_h
        svg.rect(left + i * plot_w / bins, top + plot_h - h, plot_w / bins - 0.5, h, BLUE, opacity="0.75")
    svg.line(left, top + plot_h, width - right, top + plot_h, MUTED)
    for k in range(5):
        v = bg.min + (bg.max - bg.min) * k / 4
        xx = left + plot_w * k / 4
        svg.text(xx, top + plot_h + 14, short(v), anchor="middle" if 0 < k < 4 else ("start" if k == 0 else "end"))
    if bg.min < 0 < bg.max:
        xx = left + plot_w * (0 - bg.min) / (bg.max - bg.min)
        svg.line(xx, top, xx, top + plot_h, TEXT, 1, dash="3 3", opacity="0.55")
        svg.text(xx, top - 3, "0", size=9.5, fill=TEXT, anchor="middle")
    svg.text(left - 6, top + 10, pct(peak / bg.size), anchor="end")
    svg.text(left + plot_w / 2, height - 6, "value (linear scale, 120 equal bins)", anchor="middle")
    return svg.render()


def line_chart(title, description, x_labels, series, y_label, log_y=False, width=760, height=300, y_format=None):
    """Lines over a categorical x-axis. `series` is a list of (label, colour, [y or None])."""
    left, right, top, bottom = 64, 150, 34, 40
    svg = Svg(width, height, title, description)
    svg.text(left, 16, title, size=13, fill=TEXT, weight="bold")
    values = [v for _, _, ys in series for v in ys if v is not None and (v > 0 or not log_y)]
    lo, hi = min(values), max(values)
    if log_y:
        lo_e, hi_e = math.floor(math.log10(lo)), math.ceil(math.log10(hi))
        ty = lambda v: top + (hi_e - math.log10(v)) / max(hi_e - lo_e, 1) * (height - top - bottom)
        ticks = [10.0 ** e for e in range(lo_e, hi_e + 1)]
    else:
        hi = hi * 1.05 if hi > 0 else 1
        ty = lambda v: top + (hi - v) / hi * (height - top - bottom)
        ticks = [hi * k / 4 for k in range(5)]
    fmt = y_format or short
    for t in ticks:
        svg.line(left, ty(t), width - right, ty(t), GRID)
        svg.text(left - 6, ty(t) + 4, fmt(t), anchor="end")
    n = len(x_labels)
    tx = lambda i: left + (width - left - right) * (i + 0.5) / n
    for i, label in enumerate(x_labels):
        svg.text(tx(i), height - bottom + 15, label, anchor="middle")
    svg.text(12, top + (height - top - bottom) / 2, y_label, anchor="middle")
    svg.parts[-1] = svg.parts[-1].replace("<text ", '<text transform="rotate(-90 12 %s)" ' % f(top + (height - top - bottom) / 2))
    ends = []
    for label, color, ys in series:
        pts = [(tx(i), ty(v)) for i, v in enumerate(ys) if v is not None and (v > 0 or not log_y)]
        if not pts:
            continue
        svg.path("M" + " L".join("%s %s" % (f(x), f(y)) for x, y in pts), stroke=color, width=2)
        for x, y in pts:
            svg.circle(x, y, 4, color)
        ends.append([pts[-1][1], label, color])
    ends.sort()
    for i in range(1, len(ends)):
        if ends[i][0] - ends[i - 1][0] < 13:
            ends[i][0] = ends[i - 1][0] + 13
    for y, label, color in ends:
        svg.circle(width - right + 12, y, 4, color)
        svg.text(width - right + 20, y + 4, label, size=10.5, fill=TEXT)
    return svg.render()


def rank_bounds_by_level(title, description, panels, quantiles=(("0.1", "p10", BLUE), ("0.5", "p50", ORANGE), ("0.999", "p99.9", AQUA))):
    """Rank bounds against accuracy level, one column of panels per dataset.

    `panels` is a list of (name, {(level, q): (rank_lower, rank_upper, actual_rank)}). In each
    column the lower panel is the whole 0 to 100% rank scale and the upper strip magnifies the top
    1%, where the bounds of a high quantile would otherwise be a hairline. A box is the certain
    rank bounds of one quantile at one level, the dot inside it is the true rank of the value the
    sketch returned, and the dashed line is the rank asked for. The quantiles sit side by side
    within a level so their boxes never overlap.
    """
    pw, gap, left = 238, 44, 56
    top, strip_h, main_top, main_h = 92, 130, 244, 320
    width = left + len(panels) * pw + (len(panels) - 1) * gap + 20
    height = main_top + main_h + 56
    svg = Svg(width, height, title, description)
    svg.text(16, 22, title, size=13, fill=TEXT, weight="600")
    lx = 16
    for q, label, color in quantiles:
        svg.parts.append('<rect x="%s" y="34" width="12" height="12" fill="%s" fill-opacity="0.28" stroke="%s"/>' % (f(lx), color, color))
        svg.text(lx + 18, 45, "%s: certain rank bounds" % label, size=11, fill=TEXT)
        lx += 170
    svg.circle(lx + 4, 40, 3, MUTED)
    svg.text(lx + 12, 45, "dot: true rank of the returned value", size=11, fill=TEXT)
    lx += 230
    svg.line(lx, 40, lx + 24, 40, stroke=MUTED, dash="4 3")
    svg.text(lx + 30, 45, "dashed: the rank asked for", size=11, fill=TEXT)
    svg.text(16, 66, "upper strip: the top 1% of ranks, magnified", size=10.5)
    offsets = [(i - (len(quantiles) - 1) / 2.0) * 0.26 for i in range(len(quantiles))]

    def panel(x0, y0, h, lo, hi, data, which, ticks, fmt, name=None, x_labels=False):
        x = lambda level, off: x0 + (level - 0.5 + off) * pw / 16.0
        y = lambda v: y0 + h - (min(max(v, lo), hi) - lo) / (hi - lo) * h
        svg.parts.append('<rect x="%s" y="%s" width="%s" height="%s" fill="%s" stroke="%s"/>' % (f(x0), f(y0), f(pw), f(h), SURFACE, GRID))
        for t in ticks:
            svg.line(x0, y(t), x0 + pw, y(t))
            svg.text(x0 - 6, y(t) + 4, fmt % (t * 100), anchor="end")
        box_w = pw / 16.0 * 0.22
        for i in which:
            q, _, color = quantiles[i]
            if lo <= float(q) <= hi:
                svg.line(x0, y(float(q)), x0 + pw, y(float(q)), stroke=color, dash="4 3")
            for level in range(1, 17):
                if (level, q) not in data:
                    continue
                a, b_, dot = data[(level, q)]
                if b_ < lo or a > hi:
                    continue
                ya, yb = y(b_), y(a)
                hh = max(yb - ya, 1.5)
                svg.parts.append('<rect x="%s" y="%s" width="%s" height="%s" fill="%s" fill-opacity="0.28" stroke="%s"/>' % (f(x(level, offsets[i]) - box_w / 2), f(ya - (hh - (yb - ya)) / 2), f(box_w), f(hh), color, color))
                if lo <= dot <= hi:
                    svg.parts.append('<circle cx="%s" cy="%s" r="2.6" fill="%s" stroke="%s" stroke-width="0.8"/>' % (f(x(level, offsets[i])), f(y(dot)), color, SURFACE))
        if x_labels:
            for level in range(1, 17):
                svg.text(x(level, 0), y0 + h + 15, str(level), anchor="middle")
        if name:
            svg.text(x0, y0 - 8, name, size=12, fill=TEXT, weight="600")

    for k, (name, data) in enumerate(panels):
        x0 = left + k * (pw + gap)
        panel(x0, top, strip_h, 0.99, 1.0, data, [len(quantiles) - 1], [0.99, 0.995, 0.999, 1.0], "%.4g%%", name=name)
        panel(x0, main_top, main_h, 0.0, 1.0, data, range(len(quantiles)), [0, 0.1, 0.25, 0.5, 0.75, 0.9, 1.0], "%g%%", x_labels=True)
    svg.text(width / 2.0, height - 14, "accuracy level", anchor="middle")
    return svg.render()
