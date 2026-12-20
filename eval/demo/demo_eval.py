#!/usr/bin/env python3
"""The demo's eval page: what the benchmark measures and what the gate proves, from files already on disk.

  python3 eval/demo/demo_eval.py --acceptance /tmp/acc-<sha>            # print the report the page shows (JSON)
  python3 eval/demo/demo_server.py --game runs/loop/g33 --acceptance /tmp/acc-<sha>   # then open /eval.html

Two blocks, read from a scorer or a summary line; the one typed-in number is the per-game cost range from CLAUDE.md:
  1. The acceptance gate: every stage of one harness_acceptance.sh run (its OUT dir's summary.txt), with the two
     zero-model canaries checked against their pins (the canary stages fail when a pin moves).
  2. The headline scores (CLAUDE.md, "The benchmark"), each next to its floors. PUZ is computed here by
     puzzle_score.score from the recorded benchmark-v1 results; STR-AI and STR-HELDOUT are shown as not yet run,
     with the panel's size and the cost of running it (GAME_COST_USD), until a panel root is given.
Stdlib only.
"""
import argparse
import json
import os
import re
import sys
sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))  # eval/
import evalpath  # noqa: E402  (every eval script folder on sys.path)

EVAL = str(evalpath.EVAL)
import panel_score  # noqa: E402
import puzzle_format as pf  # noqa: E402
import puzzle_score as ps  # noqa: E402

REPO = str(evalpath.REPO)
STAGE = re.compile(r"^(PASS|FAIL|SKIP)\s+([\w-]+):\s*(.*)$")
PUZ_SUITE = os.path.join(EVAL, "suites", "puzzles-rules-sample-v1.json")
PUZ_DIR = os.path.join(EVAL, "puzzles", "rules-pilot", "benchmark-v1")
# The recorded PUZ runs (eval/puzzles/rules-pilot/benchmark-v1/REPORT.md): Luna, k=5, lookup tools off and on.
PUZ_RUNS = (("lookups off, epoch 66", "results/off"), ("lookups on, epoch 66", "results/on"),
            ("lookups off, epoch 67", "results-e67/off"), ("lookups on, epoch 67", "results-e67/on"))
PANELS = os.path.join(EVAL, "suites", "panels-v1.json")
# One one-tier Luna game against Forge's AI, on the provider's bill: 32 games, runs/loop g01-g33 and pair-4201, harness
# epochs 43-70 (CLAUDE.md, "Cost of paid runs", which test_demo_eval keeps equal to this).
GAME_COST_USD = {"mean": 0.094, "median": 0.067, "min": 0.02, "max": 0.38, "games": 32}


def acceptance(out_dir):
    """The stages of one acceptance run, in order: [{stage, status, detail}], from OUT/summary.txt."""
    path = os.path.join(out_dir, "summary.txt")
    stages = []
    with open(path) as f:
        for line in f:
            m = STAGE.match(line.strip())
            if m:
                detail = m.group(3)
                if m.group(2) == "preflight":  # the JVM's proxy options are environment, not evidence
                    detail = re.sub(r"Picked up JAVA_TOOL_OPTIONS:.*?, (decks)", r"\1", detail)
                stages.append({"stage": m.group(2), "status": m.group(1), "detail": detail})
    return {"out": out_dir, "stages": stages, "passed": sum(s["status"] == "PASS" for s in stages),
            "total": len(stages)}


def gate(rep, manifest, suite_path, split, verify_lines=True):
    """puzzle_score's command-line gate on one scored run (audit 16): the line verification its scored() requires
    (skipped for a pilot, as there) and the stale-floor rule (`withhold_floors`). Where the scorer would refuse or
    withhold the margin, the margin and floors are withheld here too and the reason returned; None when it passes."""
    reasons = []
    if verify_lines:
        try:
            rep["line_verification"] = ps.require_verified_lines(suite_path, manifest, rep.get("harness_epoch"), split)
        except ps.Refused as e:
            reasons.append("puzzle_score refuses this run (%s)" % e)
    if rep.get("stale_floors"):
        reasons.append(ps.stale_floors_text(rep, os.path.relpath(suite_path, REPO)))
    if not reasons:
        return None
    ps.withhold_floors(rep)
    return "margin withheld: " + "; ".join(reasons) + ". The raw solve rate (pass@1) shows, with no floor."


def run_entry(rep, label, path, withheld=None, **extra):
    """One plotted PUZ run, as eval.js's forest() reads it; `withheld` says why the margin is not shown."""
    agg = rep["aggregate"]
    return dict({"label": label, "path": path, "solver": rep["solver"], "puzzles": agg["n_puzzles"], "k": agg["k"],
                 "headline": agg["headline"], "pass@1": {k: agg["pass@1"][k] for k in ("value", "ci95", "floors")},
                 "attempts": rep["integrity"]["attempts"], "withheld": withheld}, **extra)


def puz():
    manifest = pf.load_suite(PUZ_SUITE)
    runs = []
    for label, rel in PUZ_RUNS:
        path = os.path.join(PUZ_DIR, rel)
        if not os.path.isdir(path):
            continue
        rep = ps.score(manifest, ps.load_rows([path]), "open", 5)
        runs.append(run_entry(rep, label, os.path.relpath(path, REPO), gate(rep, manifest, PUZ_SUITE, "open")))
    return {"suite": os.path.relpath(PUZ_SUITE, REPO), "report": os.path.relpath(os.path.join(PUZ_DIR, "REPORT.md"), REPO),
            "runs": runs}


def puz_check(check_dir):
    """A pilot PUZ score from a check directory (check-suite.json, ids.txt, results/: the layout of the hard-suite
    Luna check on the demo-recordings branch), scored by puzzle_score.score on that suite's open split. None when no
    directory is given; an error when it is not there. A pilot (one attempt, a sample of boards) is labelled so, never
    pooled."""
    if not check_dir:
        return None
    if not os.path.isdir(check_dir):
        return {"error": "%s: no such directory" % check_dir}
    suite_path = os.path.join(check_dir, "check-suite.json")
    manifest = pf.load_suite(suite_path)
    with open(os.path.join(check_dir, "ids.txt")) as f:
        ids = set(f.read().replace(",", " ").split())  # puzzle_score's --ids form: comma-separated
    rep = ps.score(manifest, ps.load_rows([os.path.join(check_dir, "results")]), "open", 1, ids=ids)
    return run_entry(rep, "%s, %d boards, one attempt each" % (rep["solver"].split("/", 1)[-1], rep["aggregate"]["n_puzzles"]),
                     check_dir, gate(rep, manifest, suite_path, "open", verify_lines=False), suite=rep["suite"],
                     pilot=True)


def panel_plan(panel):
    spec, _, _ = panel_score.load_panel(PANELS, panel)
    games = len(spec["cells"]) * len(panel_score.parse_seed_spec(spec["seeds"])) * (2 if spec.get("pairs") else 1)
    return {"panel": panel, "cells": len(spec["cells"]), "games": games, "seeds": spec["seeds"],
            "cost_usd": round(games * GAME_COST_USD["mean"], 2), "game_cost_usd": dict(GAME_COST_USD)}


def report(acceptance_dir=None, hard_dir=None):
    try:
        hard = puz_check(hard_dir)
    except Exception as e:  # a wrong check dir costs the pilot row, never the whole page
        hard = {"error": "%s: %s" % (hard_dir, e)}
    return {
        "acceptance": acceptance(acceptance_dir) if acceptance_dir else None,
        "headlines": [
            {"key": "STR-AI", "what": "win rate against Forge's AI on the frozen mirror panel (eval/panel_score.py)",
             "floor": "the floor and random sanity arms on the same cells; Forge's AI mirror is 0.5",
             "status": "not yet run", "plan": panel_plan("mirror")},
            {"key": "STR-HELDOUT", "what": "the same, on seeds blocked from every training corpus (eval/seed_policy.py)",
             "floor": "as STR-AI", "status": "not yet run", "plan": None},
            {"key": "PUZ", "what": "mean over puzzles of pass@1 minus the puzzle's random solve rate (eval/puzzles/puzzle_score.py)",
             "floor": "0 for random play by construction; the PASS and first-option policies alongside",
             "status": "recorded", "result": dict(puz(), hard=hard)},
        ],
    }


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--acceptance", help="an OUT dir of eval/harness_acceptance.sh (holds summary.txt)")
    ap.add_argument("--hard-results", help="a PUZ check dir (check-suite.json, ids.txt, results/), scored as a pilot")
    a = ap.parse_args(argv)
    print(json.dumps(report(a.acceptance, a.hard_results), indent=2))
    return 0


if __name__ == "__main__":
    sys.exit(main())
