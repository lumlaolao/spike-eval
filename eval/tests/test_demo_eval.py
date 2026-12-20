"""demo_eval: the eval page shows the acceptance stages as the summary wrote them, PUZ as puzzle_score computes it from
the recorded results (the numbers REPORT.md quotes), and STR-AI as not yet run with its panel's size and cost."""
import json
import os
import shutil
import tempfile
import unittest
from unittest import mock

import sys
sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))  # eval/
import evalpath  # noqa: E402,F401  (every eval script folder on sys.path)
import demo_eval

SUMMARY = """PASS preflight: engine 34a8662, Picked up JAVA_TOOL_OPTIONS: -Dhttps.proxyHost=127.0.0.1, decks + ledger present
PASS canary-floor: seed 42: winner=A turns=108 decisions=1828 as pinned (linux pins)
FAIL canary-random: seed 42: winner=B turns=54 (pin moved)
total=2
"""


class EvalTest(unittest.TestCase):
    def test_the_gate_is_every_stage_line_in_order_without_the_jvms_proxy_options(self):
        d = tempfile.mkdtemp()
        try:
            with open(os.path.join(d, "summary.txt"), "w") as f:
                f.write(SUMMARY)
            acc = demo_eval.acceptance(d)
        finally:
            shutil.rmtree(d)
        self.assertEqual([(s["stage"], s["status"]) for s in acc["stages"]],
                         [("preflight", "PASS"), ("canary-floor", "PASS"), ("canary-random", "FAIL")])
        self.assertEqual((acc["passed"], acc["total"]), (2, 3))
        self.assertNotIn("proxyHost", acc["stages"][0]["detail"])
        self.assertIn("decks + ledger", acc["stages"][0]["detail"])

    def test_puz_goes_through_the_scorers_gate_and_withholds_what_it_withholds(self):
        # The rules-sample suite as stored: its floors carry no epoch and its results no harness epoch, so
        # puzzle_score's command line refuses the margin (no line verification, stale floors). The page must not
        # show it either (audit 16): the raw solve rate, and a plain line saying why the margin is withheld.
        runs = {r["label"]: r for r in demo_eval.puz()["runs"]}
        self.assertEqual(len(runs), 4)
        on67 = runs["lookups on, epoch 67"]
        self.assertEqual((on67["puzzles"], on67["k"], on67["attempts"]), (29, 5, 145))
        for r in runs.values():
            self.assertIsNone(r["headline"]["value"], r["label"])
            self.assertIsNone(r["pass@1"]["floors"], r["label"])
            self.assertIn("margin withheld", r["withheld"])
            self.assertIn("no harness epoch", r["withheld"])   # the line-verification refusal, as the CLI says it
            self.assertIn("STALE FLOORS", r["withheld"])
            self.assertIsNotNone(r["pass@1"]["value"])          # the raw solve rate still shows
        self.assertNotIn("0.81", json.dumps(demo_eval.report()["headlines"][2]["result"]["runs"][0]["headline"]))

    def test_the_raw_puz_rates_explainer_md_quotes_are_the_stored_runs(self):
        # Review of fix/leftovers, item 5: EXPLAINER.md quotes these raw pass@1 rates with n=29, k=5 and the
        # scorer's own 95% interval (puzzle_score.bootstrap_ci over puzzles, its default resamples and seed).
        runs = {r["label"]: r for r in demo_eval.puz()["runs"]}
        want = {"lookups off, epoch 66": (0.897, [0.793, 0.972]), "lookups on, epoch 66": (0.897, [0.800, 0.972]),
                "lookups off, epoch 67": (0.821, [0.697, 0.931]), "lookups on, epoch 67": (0.876, [0.779, 0.952])}
        for label, (rate, ci) in want.items():
            r = runs[label]
            self.assertEqual((r["puzzles"], r["k"]), (29, 5), label)
            self.assertEqual(round(r["pass@1"]["value"], 3), rate, label)
            self.assertEqual([round(x, 3) for x in r["pass@1"]["ci95"]], ci, label)

    def test_a_check_dir_is_scored_as_a_labelled_pilot_on_its_own_suite_and_ids(self):
        self.assertIsNone(demo_eval.puz_check(None))
        self.assertIn("no such directory", demo_eval.puz_check("/nowhere")["error"])  # a mistyped path says so
        broken = tempfile.mkdtemp()  # exists but holds no check: the pilot row errors, the page still renders
        try:
            self.assertIn("error", demo_eval.report(None, broken)["headlines"][2]["result"]["hard"])
        finally:
            shutil.rmtree(broken)
        d = tempfile.mkdtemp()
        try:
            open(os.path.join(d, "check-suite.json"), "w").close()
            with open(os.path.join(d, "ids.txt"), "w") as f:
                f.write("hard-a,hard-b\n")  # puzzle_score's --ids form
            os.makedirs(os.path.join(d, "results"))
            seen = {}
            agg = {"n_puzzles": 2, "k": 1, "headline": {"value": 0.5}, "pass@1": {"value": 0.5, "ci95": [0, 1], "floors": {}}}

            def score(manifest, rows, split, k, ids=None):
                seen.update(split=split, k=k, ids=ids)
                return {"aggregate": agg, "solver": "llm/openrouter:x/y", "suite": "hard-gen-check",
                        "integrity": {"attempts": 2}}
            with mock.patch.object(demo_eval.pf, "load_suite", lambda p: {}), \
                    mock.patch.object(demo_eval.ps, "load_rows", lambda paths: []), \
                    mock.patch.object(demo_eval.ps, "score", score):
                h = demo_eval.puz_check(d)
        finally:
            shutil.rmtree(d)
        self.assertEqual(seen, {"split": "open", "k": 1, "ids": {"hard-a", "hard-b"}})
        self.assertTrue(h["pilot"])
        self.assertEqual((h["puzzles"], h["label"]), (2, "openrouter:x/y, 2 boards, one attempt each"))

    def test_str_ai_is_not_yet_run_and_carries_its_cost(self):
        h = {x["key"]: x for x in demo_eval.report()["headlines"]}
        self.assertEqual(h["STR-AI"]["status"], "not yet run")
        plan = h["STR-AI"]["plan"]
        self.assertEqual((plan["cells"], plan["games"]), (16, 1600))
        self.assertEqual(plan["cost_usd"], 150.4)   # 1600 games at the measured mean, $0.094

    def test_the_cost_of_a_game_is_the_one_claude_md_and_play_vs_llm_state(self):
        # One measured figure in three places (STANDARDS section 4, copies): the panel plan here, CLAUDE.md's cost
        # line and play-vs-llm.sh's start line.
        c = demo_eval.GAME_COST_USD
        with open(os.path.join(str(evalpath.REPO), "CLAUDE.md"), encoding="utf-8") as f:
            claude = " ".join(f.read().split())
        self.assertIn("mean $%.3f (median $%.3f, range $%.2f to $%.2f)" % (c["mean"], c["median"], c["min"], c["max"]),
                      claude)
        self.assertIn("measured on %d games" % c["games"], claude)
        with open(os.path.join(str(evalpath.REPO), "play-vs-llm.sh"), encoding="utf-8") as f:
            launcher = f.read()
        self.assertIn("mean \\$%.3f, median \\$%.3f, \\$%.2f to \\$%.2f over %d games"
                      % (c["mean"], c["median"], c["min"], c["max"], c["games"]), launcher)
        self.assertIsNone(demo_eval.report()["acceptance"])


if __name__ == "__main__":
    unittest.main()
