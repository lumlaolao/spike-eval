#!/usr/bin/env python3
"""Self-test for seed_policy.py: boundary seeds, aggregation, CLI exit codes. The training-corpus builder that refused
a reserved seed was removed with the training track (2026-12-17); mine_puzzles.py tags each candidate with its block,
and run_batch.py checks cited seeds against the registry (test_run_batch.py).

Run: python3 eval/tests/test_seed_policy.py
"""

import subprocess
import sys

import os
sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))  # eval/
import evalpath  # noqa: E402,F401  (every eval script folder on sys.path)
import seed_policy as sp  # noqa: E402

FAILURES = []
EVAL = evalpath.EVAL


def check(name, cond, detail=""):
    status = "ok" if cond else "FAIL"
    print("[%s] %s%s" % (status, name, (" — " + detail) if detail and not cond else ""))
    if not cond:
        FAILURES.append(name)


# --------------------------------------------------------- reserved_block

def test_boundaries():
    cases = [
        (42, None), (7, None),                       # canaries: open
        (500, None), (501, "frozen-legacy"),
        (525, "frozen-legacy"), (526, None),
        (1000, None), (8999, None),                   # dev/exploratory lane
        (19999, None), (20000, "puzzle-mining"),
        (29999, "puzzle-mining"), (30000, "certification-holdout"),
        (30099, "certification-holdout"), (30100, None),
        (-5, None), (0, None),
    ]
    for seed, expect in cases:
        got = sp.reserved_block(seed)
        check("reserved_block(%d) == %r" % (seed, expect), got == expect,
              "got %r" % got)


def test_blocks_table_shape():
    names = [n for n, _, _ in sp.RESERVED_BLOCKS]
    check("three named blocks",
          names == ["frozen-legacy", "puzzle-mining", "certification-holdout"],
          "got %s" % names)
    for name, lo, hi in sp.RESERVED_BLOCKS:
        check("%s: lo <= hi" % name, lo <= hi)
    # blocks don't overlap each other
    ranges = sorted((lo, hi) for _, lo, hi in sp.RESERVED_BLOCKS)
    for (lo1, hi1), (lo2, hi2) in zip(ranges, ranges[1:]):
        check("no overlap between adjacent reserved blocks", hi1 < lo2,
              "%d..%d vs %d..%d" % (lo1, hi1, lo2, hi2))


# ------------------------------------------------------------- check_seeds

def test_check_seeds_clean():
    check("all-clean input -> empty dict",
          sp.check_seeds([1, 42, 500, 526, 19999, 30100]) == {})
    check("empty input -> empty dict", sp.check_seeds([]) == {})


def test_check_seeds_aggregation():
    seeds = [501, 510, 510, 525, 900, 20000, 25000, 29999, 30000, 30099, 40000]
    got = sp.check_seeds(seeds)
    check("three blocks flagged", sorted(got) ==
          ["certification-holdout", "frozen-legacy", "puzzle-mining"],
          "got %s" % sorted(got))
    check("frozen-legacy offenders deduped + sorted",
          got["frozen-legacy"] == [501, 510, 525], "got %s" % got["frozen-legacy"])
    check("puzzle-mining offenders", got["puzzle-mining"] == [20000, 25000, 29999],
          "got %s" % got["puzzle-mining"])
    check("certification-holdout offenders",
          got["certification-holdout"] == [30000, 30099],
          "got %s" % got["certification-holdout"])
    check("clean seeds (900, 40000) contribute no entries",
          all(900 not in v and 40000 not in v for v in got.values()))


def test_check_seeds_single_block():
    got = sp.check_seeds([501])
    check("single offender -> single block, single seed",
          got == {"frozen-legacy": [501]}, "got %s" % got)


# --------------------------------------------------------------------- CLI

def run_cli(*args):
    proc = subprocess.run(
        [sys.executable, str(EVAL / "seed_policy.py")] + list(args),
        capture_output=True, text=True)
    return proc.returncode, proc.stdout, proc.stderr


def test_cli_all_clean_exits_0():
    code, out, err = run_cli("1", "900", "40000")
    check("clean seeds -> exit 0", code == 0, "exit %d, stderr=%s" % (code, err))
    check("clean seeds print 'clean'", "clean" in out and "RESERVED" not in out)


def test_cli_any_reserved_exits_1():
    code, out, err = run_cli("501", "900", "20005")
    check("mixed clean+reserved -> exit 1", code == 1, "exit %d" % code)
    check("reserved seed labeled RESERVED", "RESERVED" in out)
    check("reserved seed names its block",
          "frozen-legacy" in out and "puzzle-mining" in out)
    check("clean seed still labeled clean", "900\tclean" in out)
    check("stderr points at the policy doc", sp.DOC_POINTER in err)


def test_cli_no_args_exits_2():
    code, out, err = run_cli()
    check("no args -> exit 2 (usage error)", code == 2, "exit %d" % code)


def test_cli_bad_arg_exits_2():
    code, out, err = run_cli("not-an-int")
    check("non-integer arg -> exit 2", code == 2, "exit %d" % code)


def main():
    for name, fn in sorted(globals().items()):
        if name.startswith("test_") and callable(fn):
            fn()
    print()
    if FAILURES:
        print("FAILED: %s" % ", ".join(FAILURES))
        return 1
    print("all tests passed")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
