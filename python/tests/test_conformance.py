"""Runs the shared conformance suite in ``conformance/v1/`` against this package, following the
runner contract in docs/CONFORMANCE.md.

Every case must pass: there is no skip list. Bytes compare as bytes, doubles by their 64 bits,
and every canonical sketch in the suite must decode and re-encode to the same bytes.

Set ``EULERSKETCH_EXTRA_CASES`` to a directory of further case files in the same format, such
as the random cases another implementation wrote, to run those as well.
"""

import json
import os
import unittest

from support import decode, evaluate, format_bytes, suite_dir

SUITE = "eulersketch-conformance"
FORMAT = 3
SKETCH_VERSION = 1

#: The input keys and the result keys of each operation.
KEYS = {
    "build": (["m", "values"], ["sketch"]),
    "decode": (["sketch"], ["canonical"]),
    "query": (["sketch", "quantiles"], ["count", "accuracy", "values"]),
    "merge": (["a", "b"], ["sketch"]),
    "choose_m": (["accuracy"], ["m"]),
    "to_text": (["sketch"], ["text"]),
    "from_text": (["text"], ["canonical"]),
    "level_to_m": (["accuracy_level"], ["m", "accuracy"]),
    "level_of": (["sketch"], ["accuracy_level"]),
    "choose_level": (["accuracy"], ["accuracy_level"]),
    "convert_integer": (["integer"], ["double"]),
    "convert_decimal": (["unscaled", "scale"], ["double"]),
    "log": (["x"], ["y"]),
    "exp": (["x"], ["y"]),
    "erfc": (["x"], ["y"]),
    "rank_bounds": (["sketch", "values"], ["bounds"]),
    "count_between_bounds": (["sketch", "ranges"], ["counts"]),
    "quantile_with_bounds": (["sketch", "quantiles"], ["results"]),
    "sum": (["sketch"], ["sum"]),
    "mean": (["sketch"], ["mean"]),
    "sum_with_bounds": (["sketch"], ["result"]),
    "mean_with_bounds": (["sketch"], ["result"]),
    "subtract": (["a", "b"], ["sketch"]),
    "mann_whitney": (["a", "b"], ["result"]),
    "threshold_test": (["a", "b", "threshold"], ["result"]),
}


def _reject_duplicate_keys(pairs):
    keys = [key for key, _ in pairs]
    if len(keys) != len(set(keys)):
        raise ValueError(f"duplicate key in {keys}")
    return dict(pairs)


def check(file_stem: str, case: dict) -> None:
    """Checks one case, including its shape and the round trip of its canonical sketches."""
    case_id, op = case["id"], case["op"]
    if not isinstance(case_id, str) or not isinstance(case["note"], str):
        raise ValueError('"id" and "note" must be strings')
    if not case_id.startswith(file_stem + "/"):
        raise ValueError(f'id must start with "{file_stem}/"')
    if op not in KEYS:
        raise ValueError(f'unknown op "{op}"')
    inputs, results = KEYS[op]
    if set(case) != {"id", "op", "note", "expect", *inputs}:
        raise ValueError(f"unexpected keys {sorted(case)}")
    expect = case["expect"]
    if not isinstance(expect, dict) or set(expect) not in ({"error"}, set(results)):
        raise ValueError(f'unexpected "expect": {expect!r}')

    actual = evaluate(case)
    if actual != expect:
        raise AssertionError(f"\n  expected: {expect}\n  actual:   {actual}")

    # Every canonical sketch in the suite must decode and re-encode to the same bytes.
    canonical = [expect[key] for key in ("sketch", "canonical") if key in expect]
    if file_stem not in ("accept", "reject"):
        canonical += [case[key] for key in ("sketch", "a", "b") if key in case]
    for hex_bytes in canonical:
        again = format_bytes(decode(hex_bytes).to_bytes())
        if again != hex_bytes:
            raise AssertionError(f"round trip changed {hex_bytes} to {again}")


class ConformanceTest(unittest.TestCase):
    def run_directory(self, directory: str) -> int:
        names = sorted(name for name in os.listdir(directory) if name.endswith(".json"))
        self.assertTrue(names, f"no case files in {directory}")
        ids = set()
        failures = []
        for name in names:
            with open(os.path.join(directory, name), encoding="utf-8") as file:
                envelope = json.load(file, object_pairs_hook=_reject_duplicate_keys)
            self.assertEqual(
                set(envelope), {"suite", "format", "sketch_version", "cases"}, name
            )
            self.assertEqual(
                (envelope["suite"], envelope["format"], envelope["sketch_version"]),
                (SUITE, FORMAT, SKETCH_VERSION),
                f"{name}: unknown suite, format or sketch version",
            )
            for case in envelope["cases"]:
                case_id = case.get("id") if isinstance(case, dict) else None
                self.assertNotIn(case_id, ids, "duplicate id")
                ids.add(case_id)
                try:
                    check(name[: -len(".json")], case)
                except Exception as error:  # a crash is a failure of that case
                    failures.append(f"{case_id}: {type(error).__name__}: {error}")
        self.assertFalse(
            failures, f"{len(failures)} of {len(ids)} cases failed:\n" + "\n".join(failures[:40])
        )
        return len(ids)

    def test_passes_every_case_of_the_shared_suite(self):
        count = self.run_directory(suite_dir())
        print(f"conformance: {count} cases passed")
        self.assertGreaterEqual(count, 1977)

    @unittest.skipUnless(os.environ.get("EULERSKETCH_EXTRA_CASES"), "no extra cases given")
    def test_passes_every_extra_case(self):
        count = self.run_directory(os.environ["EULERSKETCH_EXTRA_CASES"])
        print(f"conformance: {count} extra cases passed")


class RunnerTest(unittest.TestCase):
    """The runner itself must refuse what the contract tells it to refuse."""

    GOOD = {
        "id": "build/x",
        "op": "build",
        "note": "one value",
        "m": "16",
        "values": ["0x1.0p0"],
        "expect": {"sketch": "01 02 10 01 00 00"},
    }

    def test_accepts_a_good_case(self):
        check("build", dict(self.GOOD))

    def test_refuses_a_wrong_expectation(self):
        with self.assertRaises(AssertionError):
            check("build", dict(self.GOOD, expect={"sketch": "01 02 10 01 02 00"}))

    def test_refuses_an_unknown_key_or_op(self):
        with self.assertRaises(ValueError):
            check("build", dict(self.GOOD, extra="1"))
        with self.assertRaises(ValueError):
            check("build", dict(self.GOOD, op="construct"))
        with self.assertRaises(ValueError):
            check("merge", dict(self.GOOD))

    def test_refuses_a_decimal_double(self):
        with self.assertRaises(ValueError):
            check("build", dict(self.GOOD, values=["1.0"]))


if __name__ == "__main__":
    unittest.main()
