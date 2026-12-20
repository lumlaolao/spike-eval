"""puzzle_score.py's paired comparison: two solvers, or two conditions, on the same puzzles of one frozen suite."""
import contextlib
import io
import json
import sys
import tempfile
import unittest
from pathlib import Path

import os
sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))  # eval/
import evalpath  # noqa: E402,F401  (every eval script folder on sys.path)
import module_tmp  # noqa: E402
import puzzle_format as pf  # noqa: E402
import puzzle_score as ps  # noqa: E402
from test_puzzle_suite import lines_verified, rec, result, suite  # noqa: E402


def setUpModule():
    module_tmp.isolate(__name__)


class PairedTest(unittest.TestCase):

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        ids = [i for i in ("p%d" % n for n in range(40)) if pf.split_for(i) == "open"][:3]
        self.recs = [rec(i, self.tmp.name) for i in ids]
        self.m = suite(self.recs)

    def tearDown(self):
        self.tmp.cleanup()

    def rep(self, solves, recs=None, **kw):
        recs = recs or self.recs
        rows = []
        for r, c in zip(recs, solves):
            rows += [result(r, s, "solved" if s < c else "failed", **kw) for s in range(4)]
        return ps.score(suite(recs) if recs is not self.recs else self.m, rows, "open", k=4, n_boot=50)

    def test_the_difference_is_taken_puzzle_by_puzzle(self):
        c = ps.paired(self.rep([4, 2, 0]), self.rep([4, 4, 2]), n_boot=500)
        self.assertAlmostEqual(c["mean"], (0 + 0.5 + 0.5) / 3)
        self.assertEqual(c["n_puzzles"], 3)
        self.assertLessEqual(c["ci95"][0], c["mean"])
        self.assertLessEqual(c["mean"], c["ci95"][1])
        sd = ((2 * (0.5 - 1 / 3) ** 2 + (1 / 3) ** 2) / 2) ** 0.5
        self.assertAlmostEqual(c["ci95_clustered"][1] - c["mean"], 1.96 * sd / 3 ** 0.5)

    def test_a_difference_of_differences_pairs_four_runs(self):
        a, b = self.rep([4, 4, 4]), self.rep([4, 2, 4])     # B loses 0.5 on one puzzle
        c, d = self.rep([4, 4, 4]), self.rep([4, 4, 4])     # D loses nothing
        dd = ps.paired(a, b, base=(c, d), n_boot=200)
        self.assertAlmostEqual(dd["mean"], -1 / 6, msg="(B - A) - (D - C), not the other way round")

    def test_runs_on_other_puzzles_or_attempts_are_not_paired(self):
        with self.assertRaisesRegex(ps.Refused, "differ in suite_sha256"):
            ps.paired(self.rep([4, 2, 0]), self.rep([4, 2], recs=self.recs[:2]))
        a = self.rep([4, 2, 0])
        with self.assertRaisesRegex(ps.Refused, "differ in k"):
            ps.paired(a, dict(a, aggregate=dict(a["aggregate"], k=5)))
        rows = []
        for r in self.recs:
            rows += [result(r, s, "solved") for s in range(4)]
        two = ps.score(self.m, rows, "open", k=4, n_boot=20, ids={self.recs[0]["id"], self.recs[1]["id"]})
        one = ps.score(self.m, rows, "open", k=4, n_boot=20, ids={self.recs[0]["id"]})
        with self.assertRaisesRegex(ps.Refused, "cover different puzzles"):
            ps.paired(two, one)

    def write_run(self, name, recs, solves):
        out = Path(self.tmp.name) / name
        out.mkdir(exist_ok=True)
        rows = []
        for r, c in zip(recs, solves):
            rows += [result(r, s, "solved" if s < c else "failed") for s in range(4)]
        (out / "puzzle-results.jsonl").write_text("".join(json.dumps(x) + "\n" for x in rows))
        return str(out)

    def run_cli(self, *args):
        recs = [dict(r, pzl=str(Path(self.tmp.name) / r["pzl"])) for r in self.recs]  # the suite check reads the files
        sfile = Path(self.tmp.name) / "s.json"
        sfile.write_text(json.dumps(suite(recs)))
        lines_verified(sfile)
        dirs = {n: self.write_run(n, recs, sv) for n, sv in
                (("a", [4, 4, 4]), ("b", [4, 2, 4]), ("c", [4, 4, 4]), ("d", [4, 4, 0]))}
        buf = io.StringIO()
        with contextlib.redirect_stdout(buf):
            rc = ps.main(["--suite", str(sfile), "--split", "open", "--k", "4"] + [dirs.get(x, x) for x in args])
        return rc, buf.getvalue()

    def test_the_command_prints_the_paired_line(self):
        rc, out = self.run_cli("a", "--paired-with", "b")
        self.assertEqual(rc, 0)
        self.assertIn("paired B - A", out)
        self.assertIn("-0.167", out)

    def test_the_command_prints_the_difference_of_differences(self):
        rc, out = self.run_cli("a", "--paired-with", "b", "--against", "c", "d")
        self.assertEqual(rc, 0)
        self.assertIn("paired (B - A) - (D - C)", out)
        self.assertIn("+0.167", out, "(-1/6) - (-1/3)")

    def test_a_mean_that_rounds_to_zero_prints_without_a_sign(self):
        self.assertEqual(ps.signed(-1.9e-18), "+0.000")
        self.assertEqual(ps.signed(-0.0004), "+0.000")
        self.assertEqual(ps.signed(-0.076), "-0.076")


    def test_the_json_flag_writes_the_report_with_its_paired_block(self):
        # `if a.json:` body -> pass: the flag was accepted and nothing written
        out = Path(self.tmp.name) / "report.json"
        rc, _ = self.run_cli("a", "--paired-with", "b", "--json", str(out))
        self.assertEqual(rc, 0)
        rep = json.loads(out.read_text())
        self.assertIn("aggregate", rep)
        self.assertAlmostEqual(rep["paired"]["mean"], -1 / 6)

    def test_the_paired_flags_reach_the_interval(self):
        seen = {}
        real = ps.paired
        ps.paired = lambda a, b, base=None, n_boot=None, seed=None, **kw: seen.update(n_boot=n_boot, seed=seed) or real(
            a, b, base, n_boot=n_boot, seed=seed, **kw)
        try:
            _, out = self.run_cli("a", "--paired-with", "b", "--paired-seed", "3", "--paired-bootstrap", "200")
        finally:
            ps.paired = real
        self.assertEqual(seen, {"n_boot": 200, "seed": 3}, "the interval is drawn as the line says")
        self.assertIn("200 resamples, seed 3", out)

    def test_against_needs_paired_with_and_a_refusal_exits_2(self):
        with self.assertRaises(SystemExit):
            self.run_cli("a", "--against", "c", "d")
        with self.assertRaises(SystemExit):
            self.run_cli("a", "--paired-with", "b", "--paired-bootstrap", "0")
        rc, _ = self.run_cli("a", "--paired-with", "b", "--ids", self.recs[0]["id"])
        self.assertEqual(rc, 0, "both runs scored on the same --ids")
        short = self.write_run("e", [dict(r, pzl=str(Path(self.tmp.name) / r["pzl"])) for r in self.recs[:2]], [4, 4])
        err = io.StringIO()
        with contextlib.redirect_stderr(err):
            rc, _ = self.run_cli("a", "--paired-with", short)
        self.assertEqual(rc, 2, "a paired run missing a puzzle is refused, not a traceback")
        self.assertIn("REFUSED", err.getvalue())


class MutationPinsTest(unittest.TestCase):
    """Pins found by mutation testing (eval/research/2026-11-08-scorer-mutation.md); each names the mutant it kills."""

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        ids = [i for i in ("p%d" % n for n in range(40)) if pf.split_for(i) == "open"][:3]
        self.recs = [rec(i, self.tmp.name, random_solved=20) for i in ids]
        self.m = suite(self.recs)

    def tearDown(self):
        self.tmp.cleanup()

    def rows(self, solves=3, recs=None, **kw):
        out = []
        for r in recs or self.recs:
            out += [result(r, s, "solved" if s < solves else "failed", **kw) for s in range(4)]
        return out

    def test_pass_hat_accepts_all_attempts_and_refuses_a_negative_count_by_name(self):
        self.assertEqual(ps.pass_hat(3, 3, 3), 1.0)    # j > n -> j >= n refused j == n
        self.assertEqual(ps.pass_hat(2, 3, 3), 0.0)
        with self.assertRaisesRegex(ValueError, r"pass\^-1 needs"):    # Or -> And: a math error, not this one
            ps.pass_hat(2, 3, -1)

    def test_the_policy_floor_is_the_binomial_tail_at_half_the_attempts(self):
        self.assertAlmostEqual(ps.p_solved_by_policy(0.5, 3), 0.5)        # c >= 2 of 3
        self.assertAlmostEqual(ps.p_solved_by_policy(0.3, 4), 6 * 0.3 ** 2 * 0.7 ** 2 + 4 * 0.3 ** 3 * 0.7 + 0.3 ** 4)

    def test_a_puzzle_margin_is_its_solve_rate_minus_the_random_rate(self):
        rep = ps.score(self.m, self.rows(3), "open", k=4, n_boot=20)
        self.assertAlmostEqual(rep["puzzles"][0]["margin"], 0.75 - 0.2)    # Sub -> Add gave 0.95

    def test_the_default_resamples_are_the_published_two_thousand(self):
        import inspect
        self.assertEqual(inspect.signature(ps.aggregate).parameters["n_boot"].default, 2000)

    def test_a_suite_edited_after_freezing_is_refused(self):
        edited = json.loads(json.dumps(self.m))
        edited["puzzles"][0]["tier"] = 3
        with self.assertRaisesRegex(ps.Refused, "edited after freezing"):    # the guard's body -> pass
            ps.score(edited, self.rows(), "open", k=4, n_boot=20)

    def test_rows_stamped_with_this_suite_score_and_rows_stamped_with_another_are_refused(self):
        sha = self.m["suite_sha256"]
        self.assertEqual(ps.score(self.m, self.rows(suite_sha256=sha), "open", k=4, n_boot=20)["suite_sha256"], sha)
        with self.assertRaisesRegex(ps.Refused, "not " + sha[:8]):    # NotEq -> Eq refused the right one, took the wrong
            ps.score(self.m, self.rows(suite_sha256="f" * 64), "open", k=4, n_boot=20)

    def test_a_result_for_an_edited_puzzle_is_told_apart_from_one_for_an_unknown_puzzle(self):
        edited = self.rows()
        edited[0]["pzl_sha256"] = "0" * 64
        with self.assertRaisesRegex(ps.Refused, "different version of that puzzle"):    # In -> NotIn swapped the two
            ps.score(self.m, edited, "open", k=4, n_boot=20)
        unknown = self.rows()
        unknown[0].update(id="nobody", pzl_sha256="0" * 64)
        with self.assertRaisesRegex(ps.Refused, "matches no puzzle"):
            ps.score(self.m, unknown, "open", k=4, n_boot=20)

    def test_the_normalized_score_needs_a_forge_ai_rate_on_every_puzzle(self):
        for r in self.recs:
            r["baselines"]["ai"] = {"solved": 50, "n": 100, "rate": 0.5}
        full = ps.score(suite(self.recs), self.rows(3), "open", k=4, n_boot=20)["aggregate"]
        self.assertAlmostEqual(full["normalized"]["value"], (0.75 - 0.2) / (0.5 - 0.2))   # guard body -> pass: absent
        del self.recs[0]["baselines"]["ai"]
        part = ps.score(suite(self.recs), self.rows(3), "open", k=4, n_boot=20)["aggregate"]
        self.assertNotIn("normalized", part)

    def test_two_runs_of_the_same_k_pair_without_a_k_floor(self):
        a = ps.score(self.m, self.rows(2), "open", k=4, n_boot=20)
        b = ps.score(self.m, self.rows(3), "open", k=4, n_boot=20)
        c = ps.paired(a, b, n_boot=50)
        self.assertFalse(c["cross_k"])       # Gt -> GtE made every pair cross-k
        self.assertIsNone(c["k_floors"])


class PassAtKTest(unittest.TestCase):
    """pass@k (any of k attempts solves: an oracle verifier picks the sample) and the pair of a k=1 run with a k=n run
    on it: one long attempt against n short ones at about the same compute (eval/research/2026-11-05-thinking-vs-
    sampling.md)."""

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        ids = [i for i in ("p%d" % n for n in range(40)) if pf.split_for(i) == "open"][:3]
        self.recs = [rec(i, self.tmp.name, random_solved=10) for i in ids]   # random rate 0.1: a floor that is not 0
        self.m = suite(self.recs)

    def tearDown(self):
        self.tmp.cleanup()

    def rows(self, solves, k, recs=None):
        out = []
        for r, c in zip(recs or self.recs, solves):
            out += [result(r, s, "solved" if s < c else "failed") for s in range(k)]
        return out

    def rep(self, solves, k):
        return ps.score(self.m, self.rows(solves, k), "open", k=k, n_boot=50)

    def test_pass_at_k_is_whether_any_attempt_solved(self):
        rep = self.rep([3, 1, 0], 3)
        self.assertEqual([p["pass@k"] for p in rep["puzzles"]], [1.0, 1.0, 0.0])
        a = rep["aggregate"]["pass@k"]
        self.assertAlmostEqual(a["value"], 2 / 3, msg="not pass@1's 4/9: one solve in three counts the puzzle")
        lo, hi = a["ci95_wilson"]
        self.assertLess(lo, 2 / 3)
        self.assertGreater(hi, 2 / 3)
        r = self.recs[0]["baselines"]["random"]["rate"]
        self.assertAlmostEqual(a["floors"]["random"], 1 - (1 - r) ** 3, msg="a trivial arm also gets three tries")

    def test_a_k1_run_is_reported_without_a_pass_at_k_line_of_its_own(self):
        rep = self.rep([1, 0, 0], 1)
        self.assertEqual([p["pass@k"] for p in rep["puzzles"]], [1.0, 0.0, 0.0])
        self.assertNotIn("pass@k", rep["aggregate"], "at k=1 it is pass@1, printed once")

    def test_a_k1_run_pairs_with_a_k3_run_on_each_runs_pass_at_k_and_says_so(self):
        c = ps.paired(self.rep([1, 0, 0], 1), self.rep([3, 1, 0], 3), metric="pass@k", n_boot=200)
        self.assertAlmostEqual(c["mean"], (0 + 1 + 0) / 3)
        self.assertEqual((c["metric"], c["k"], c["cross_k"]), ("pass@k", [1, 3], True))
        line = ps.render_paired(c, 200, 7)
        self.assertIn("B pass@3 - A pass@1", line)
        self.assertIn("CROSS-K", line)

    def test_pass_at_1_under_two_ks_is_still_refused(self):
        with self.assertRaisesRegex(ps.Refused, "differ in k"):
            ps.paired(self.rep([1, 0, 0], 1), self.rep([3, 1, 0], 3))
        with self.assertRaisesRegex(ps.Refused, "metric"):
            ps.paired(self.rep([1, 0, 0], 1), self.rep([3, 1, 0], 3), metric="pass@2")

    def run_cli(self, *args):
        recs = [dict(r, pzl=str(Path(self.tmp.name) / r["pzl"])) for r in self.recs]  # the suite check reads the files
        sfile = Path(self.tmp.name) / "s.json"
        sfile.write_text(json.dumps(suite(recs)))
        lines_verified(sfile)
        dirs = {}
        for name, solves, k in (("one", [1, 0, 0], 1), ("three", [3, 1, 0], 3)):
            out = Path(self.tmp.name) / name
            out.mkdir(exist_ok=True)
            (out / "puzzle-results.jsonl").write_text("".join(json.dumps(x) + "\n" for x in self.rows(solves, k, recs)))
            dirs[name] = str(out)
        buf, err = io.StringIO(), io.StringIO()
        with contextlib.redirect_stdout(buf), contextlib.redirect_stderr(err):
            rc = ps.main(["--suite", str(sfile), "--split", "open"] + [dirs.get(x, x) for x in args])
        return rc, buf.getvalue(), err.getvalue()

    def test_the_command_pairs_two_ks_only_on_pass_at_k(self):
        rc, out, _ = self.run_cli("--k", "1", "one", "--paired-with", "three", "--paired-k", "3", "--paired-metric",
                                  "pass@k")
        self.assertEqual(rc, 0)
        self.assertIn("paired B pass@3 - A pass@1", out)
        self.assertIn("+0.333", out)
        # pr-review of #361: more attempts raise pass@k for a solver with no skill, so the cross-k line prints what each
        # trivial arm gains from the change in k alone (fixture random rate 0.1: 1 - 0.9**3 - 0.1 = +0.171).
        self.assertRegex(out, r"CROSS-K 1 vs 3 .*floors from k alone: random \+0\.171")
        rc, _, err = self.run_cli("--k", "1", "one", "--paired-with", "three", "--paired-k", "3")
        self.assertEqual(rc, 2, "pass@1 of a k=1 and a k=3 run is no pair")
        self.assertIn("differ in k", err)
        with self.assertRaises(SystemExit):
            self.run_cli("--k", "1", "one", "--paired-k", "3")      # --paired-k names the paired runs' k
        with self.assertRaises(SystemExit):
            self.run_cli("--k", "1", "one", "--paired-with", "three", "--paired-k", "3", "--paired-metric", "pass@k",
                         "--against", "one", "three")


class PriceCeilingRefusalTest(unittest.TestCase):
    """pr-review of #327: under a price ceiling an endpoint outage refuses every request, so the attempt's decisions
    fall to the fixed legal option. That row says nothing about the model: it is refused, never scored a 0."""

    def test_an_attempt_with_ceiling_refusals_is_refused_and_one_without_is_scored(self):
        row = {"id": "p", "seed": 1, "status": "failed", "routing_refusals": 3}
        with self.assertRaisesRegex(ps.Refused, "routing filter"):
            ps.attempt_success(row)
        self.assertEqual(ps.attempt_success(dict(row, routing_refusals=0)), (False, None))
        self.assertEqual(ps.attempt_success({"id": "p", "seed": 1, "status": "solved"}), (True, None))


# A puzzle JVM log (the 402 run of issue #378): the ask's last attempt failed in transport.
LOG_402 = "\n".join(['[OPENROUTER Solver/smart] HTTP 402: {"error": {"message": "credits"}}',
                     "[Solver] [BRIDGE Solver/smart] no reply (attempt 2/3) -> restarting session, retrying in 500ms",
                     '[OPENROUTER Solver/smart] HTTP 402: {"error": {"message": "credits"}}',
                     "[Solver] [BRIDGE Solver/smart] no reply (attempt 3/3) -> restarting session, retrying in 2000ms",
                     '[OPENROUTER Solver/smart] HTTP 402: {"error": {"message": "credits"}}']) + "\n"


class DeadBridgeRefusalTest(unittest.TestCase):
    """Issue #378: an attempt whose model bridge was dead (a 402 when the credits ran out) lost its decisions to the
    transport, not the model (bridge_down_decisions, issue #369's rule); it was scored a plain unsolved attempt."""

    def test_an_attempt_a_dead_bridge_played_is_refused_and_one_it_did_not_is_scored(self):
        row = {"id": "p", "seed": 1, "status": "failed", "bridge_down_decisions": 11}
        with self.assertRaisesRegex(ps.Refused, "dead model bridge"):
            ps.attempt_success(row)
        self.assertEqual(ps.attempt_success(dict(row, bridge_down_decisions=0)), (False, None))
        self.assertEqual(ps.lost_decisions(row), 11)
        self.assertEqual(ps.lost_decisions(dict(row, routing_refusals=2)), 13)
        self.assertEqual(ps.lost_decisions({"id": "p"}), 0, "a row from before the field counts nothing")

    def test_an_attempt_lost_to_the_context_limit_is_refused_like_a_dead_bridge(self):
        # Review of the context-limit branch: decisions lost to the model's context window were scored a failed attempt.
        row = {"id": "p", "seed": 1, "status": "failed", "bridge_down_decisions": 0, "context_limit_decisions": 2}
        with self.assertRaisesRegex(ps.Refused, "context limit.*--resume"):
            ps.attempt_success(row)
        with self.assertRaisesRegex(ps.Refused, "context limit"):
            ps.attempt_success(dict(row, status="solved"))
        self.assertEqual(ps.attempt_success(dict(row, context_limit_decisions=0)), (False, None))

    def test_an_attempt_whose_log_failed_to_write_is_refused(self):
        """Issue #427: the row's eval_log_write_failed says its jsonl may be cut."""
        row = {"id": "p", "seed": 1, "status": "failed", "eval_log_write_failed": True}
        with self.assertRaisesRegex(ps.Refused, "failed to write"):
            ps.attempt_success(row)
        self.assertEqual(ps.attempt_success(dict(row, eval_log_write_failed=False)), (False, None))
        self.assertEqual(ps.attempt_success({"id": "p", "seed": 1, "status": "failed"}), (False, None))

    def old_dir(self, log, **row):
        d = Path(tempfile.mkdtemp())
        (d / "puzzle-results.jsonl").write_text(json.dumps(dict({"schema": "pzl-result-v1", "id": "p", "seed": 1,
                                                                 "status": "failed", "model_calls": 11}, **row)) + "\n")
        (d / "jvm.log").write_text(log)
        return d

    def test_a_puzzle_whose_row_did_not_reach_the_disk_is_refused(self):
        # #430: the attempt's row is missing, so the k-1 that were written must not be scored as the puzzle's attempts.
        d = self.old_dir("[Solver] played\n[PUZZLE] write failed: a row of puzzle-results.jsonl did not reach the disk and is missing from it\n", bridge_down_decisions=0)
        with self.assertRaisesRegex(ps.Refused, "could not write a row"):
            ps.load_rows([d])
        (d / "jvm.log").write_text("[Solver] played\n")
        self.assertEqual(len(ps.load_rows([d])), 1)

    def test_a_row_of_the_jev_search_lane_is_refused(self):
        d = self.old_dir("[Solver] played\n", bridge_down_decisions=0,
                         decisions_bridge_version="decisions-bridge-v4+previews+search=d1w3g0.85")
        with self.assertRaisesRegex(ps.Refused, "exploratory only"):
            ps.load_rows([d])
        h = self.old_dir("[Solver] played\n", bridge_down_decisions=0,
                         decisions_bridge_version="decisions-bridge-v4+hybrid=cascade@0.6/openai/gpt-6-luna")
        with self.assertRaisesRegex(ps.Refused, "exploratory only"):
            ps.load_rows([h])

    def test_a_row_from_before_the_field_is_judged_by_its_puzzles_jvm_log(self):
        # pr-review of #389: a row written before bridge_down_decisions, played during an outage, still scored.
        rows = ps.load_rows([self.old_dir(LOG_402)])
        with self.assertRaisesRegex(ps.Refused, "jvm.log"):
            ps.attempt_success(rows[0])
        self.assertEqual(ps.lost_decisions(rows[0]), 1)
        clean = ps.load_rows([self.old_dir("[Solver] played\n")])
        self.assertEqual(ps.attempt_success(clean[0]), (False, None), "a log with no transport failure is scored")
        counted = ps.load_rows([self.old_dir(LOG_402, bridge_down_decisions=0)])
        self.assertEqual(ps.attempt_success(counted[0]), (False, None), "a row's own count is read, not the log")


class ReplayRowRefusalTest(unittest.TestCase):
    """pr-review of #365: a replay (ReplayBridge, `replay:`) plays a recorded attempt's answers again; its solved row
    scored PUZ 1.000. A replay is not an attempt, whatever its status."""

    def test_a_replay_row_is_refused_even_when_it_reproduced_a_solve(self):
        for status in ("solved", "failed", "drift"):
            with self.assertRaisesRegex(ps.Refused, "a replay is not an attempt"):
                ps.attempt_success({"id": "p", "seed": 1, "status": status, "replay_version": "replay-bridge-v2"})


class StaleFloorsTest(unittest.TestCase):
    """Audit 11 item 2: the suite's stored floors carried no harness epoch, so a random rate measured on an older
    harness was subtracted from attempts at the current one (forge-PS_STX4: stored near 0, 9 of 40 at epoch 111). A
    floor with no epoch, or another epoch than the attempts', withholds the margin unless --allow-stale-floors."""

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        ids = [i for i in ("p%d" % n for n in range(40)) if pf.split_for(i) == "open"][:3]
        self.recs = [dict(rec(i, self.tmp.name), pzl=str(Path(self.tmp.name) / "puzzles" / (i + ".pzl"))) for i in ids]
        out = Path(self.tmp.name) / "run"
        out.mkdir()
        rows = [result(r, s, "solved" if s < c else "failed") for r, c in zip(self.recs, (4, 2, 0)) for s in range(4)]
        (out / "puzzle-results.jsonl").write_text("".join(json.dumps(x) + "\n" for x in rows))
        self.run_dir = str(out)

    def tearDown(self):
        self.tmp.cleanup()

    def cli(self, epochs, *flags, also_verified_at=None):
        """epochs: per puzzle the epoch stamped on its floors (None: no stamp, as every stored floor before)."""
        for r, e in zip(self.recs, epochs):
            for b in r["baselines"].values():
                b.pop("harness_epoch", None)
                if e:
                    b["harness_epoch"] = e
        sfile = Path(self.tmp.name) / "s.json"
        sfile.write_text(json.dumps(suite(self.recs)))
        lines_verified(sfile)
        if also_verified_at:
            lines_verified(sfile, epoch=also_verified_at)
        buf, err = io.StringIO(), io.StringIO()
        with contextlib.redirect_stdout(buf), contextlib.redirect_stderr(err):
            rc = ps.main(["--suite", str(sfile), "--split", "open", "--k", "4", self.run_dir] + list(flags))
        return rc, buf.getvalue() + err.getvalue()

    def test_floors_with_no_epoch_withhold_the_margin_and_say_how_to_remeasure(self):
        rc, out = self.cli([None, None, "harness-epoch-T"])
        self.assertEqual(rc, 1)
        self.assertIn("STALE FLOORS", out)
        self.assertIn("margin withheld", out)
        for pid in (self.recs[0]["id"], self.recs[1]["id"]):
            self.assertIn(pid, out)
        self.assertNotIn(self.recs[2]["id"] + ",", out)
        self.assertIn("puzzle_baselines.py run", out)
        self.assertNotIn("mean(pass@1 - random_rate)  ", out)
        self.assertRegex(out, r"pass@1 +0\.500")            # the raw solve rate still prints

    def test_floors_from_another_epoch_withhold_the_margin(self):
        rc, out = self.cli(["harness-epoch-S"] * 3)
        self.assertEqual(rc, 1)
        self.assertIn("STALE FLOORS", out)
        self.assertIn("harness-epoch-S", out)

    def test_the_flag_lets_stale_floors_through_with_a_loud_line(self):
        rc, out = self.cli([None] * 3, "--allow-stale-floors")
        self.assertEqual(rc, 0)
        self.assertIn("STALE FLOORS ALLOWED BY FLAG", out)
        self.assertIn("mean(pass@1 - random_rate)", out)

    def test_an_ids_pilot_with_stale_floors_withholds_the_margin_and_exits_0(self):
        # An --ids run is a pilot (score: "pilot"), never a score: the margin is withheld, the exit is 0.
        rc, out = self.cli([None] * 3, "--ids", self.recs[0]["id"])
        self.assertEqual(rc, 0, out)
        self.assertIn("margin withheld", out)
        self.assertNotIn("mean(pass@1 - random_rate)  ", out)
        rc, _ = self.cli([None] * 3)
        self.assertEqual(rc, 1, "the same floors without --ids refuse")

    def paired_cli(self, epochs, run_epoch, *flags, k_b=4):
        """A second run (k_b attempts, stamped run_epoch) paired with the first on pass@k: audit 16 item 2."""
        out = Path(self.tmp.name) / ("runb-%s-%d" % (run_epoch, k_b))
        out.mkdir()
        rows = [result(r, s, "solved" if s < c else "failed", harness_epoch=run_epoch)
                for r, c in zip(self.recs, (1, 1, 0)) for s in range(k_b)]
        (out / "puzzle-results.jsonl").write_text("".join(json.dumps(x) + "\n" for x in rows))
        return self.cli(epochs, "--paired-with", str(out), "--paired-k", str(k_b), "--paired-metric", "pass@k",
                        "--paired-bootstrap", "100", *flags, also_verified_at=run_epoch)

    def test_cross_k_floor_rates_from_stale_floors_are_withheld(self):
        rc, out = self.paired_cli([None] * 3, "harness-epoch-T", k_b=1)
        self.assertEqual(rc, 1, out)
        self.assertIn("CROSS-K", out)
        self.assertNotIn("floors from k alone: random", out)
        self.assertIn("floors from k alone: withheld", out)

    def test_the_paired_runs_own_floors_are_checked(self):
        # Floors measured at the first run's epoch T; the paired run played at S: its floors are stale for it.
        rc, out = self.paired_cli(["harness-epoch-T"] * 3, "harness-epoch-S", k_b=1)
        self.assertEqual(rc, 1, out)
        self.assertIn("paired run", out)
        self.assertIn("STALE FLOORS", out)
        self.assertIn("harness-epoch-S", out)
        self.assertNotIn("floors from k alone: random", out)

    def test_the_flag_lets_the_paired_floors_through_under_the_stale_line(self):
        rc, out = self.paired_cli(["harness-epoch-T"] * 3, "harness-epoch-S", "--allow-stale-floors", k_b=1)
        self.assertEqual(rc, 0, out)
        self.assertIn("STALE FLOORS ALLOWED BY FLAG", out)
        self.assertIn("floors from k alone: random", out)

    def test_a_same_k_pairing_withholds_nothing_for_the_paired_runs_stale_floors(self):
        # Review of fix/leftovers, item 2: a paired run's floors enter only the cross-k floor rates; at one k nothing
        # is withheld, so the command neither says "withheld (REFUSED)" nor exits 1.
        rc, out = self.paired_cli(["harness-epoch-T"] * 3, "harness-epoch-S", k_b=4)
        self.assertEqual(rc, 0, out)
        self.assertNotIn("withheld (REFUSED)", out)
        self.assertNotIn("CROSS-K", out)
        self.assertIn("paired", out)

    def test_floors_at_the_attempts_epoch_score_as_before(self):
        rc, out = self.cli(["harness-epoch-T"] * 3)
        self.assertEqual(rc, 0)
        self.assertNotIn("STALE", out)
        self.assertIn("mean(pass@1 - random_rate)", out)


class ScoreV2Test(unittest.TestCase):
    """BENCHMARK-V2 phase 2: clustered intervals and the power line, the budget and integrity lines, epochs never pooled,
    and the score by v2 tier."""

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        ids = [i for i in ("p%d" % n for n in range(40)) if pf.split_for(i) == "open"][:3]
        self.recs = [rec(i, self.tmp.name) for i in ids]
        for r, t in zip(self.recs, (1, 2, 3)):
            r["tier_v2"] = t
        self.m = suite(self.recs)

    def tearDown(self):
        self.tmp.cleanup()

    def rows(self, solves, **kw):
        out = []
        for r, c in zip(self.recs, solves):
            out += [result(r, s, "solved" if s < c else "failed", **kw) for s in range(4)]
        return out

    def test_the_clustered_interval_and_the_smallest_difference_it_can_see(self):
        a = ps.score(self.m, self.rows([4, 2, 0]), "open", k=4, n_boot=50)["aggregate"]
        sd = ((0.5 ** 2 + 0 + 0.5 ** 2) / 2) ** 0.5
        lo, hi = a["pass@1"]["ci95_clustered"]
        self.assertAlmostEqual(lo, 0.5 - 1.96 * sd / 3 ** 0.5)
        self.assertAlmostEqual(hi, 0.5 + 1.96 * sd / 3 ** 0.5)
        self.assertAlmostEqual(a["pass@1"]["mde80"], 2.8 * 2 ** 0.5 * sd / 3 ** 0.5)
        self.assertIsNotNone(a["headline"]["ci95_clustered"])

    def test_the_budget_line_reads_what_each_attempt_spent(self):
        rows = self.rows([4, 2, 0], harness_epoch="harness-epoch-69")
        for i, r in enumerate(rows):
            r.update(model_calls=3, prompt_tokens=1000 + i, completion_tokens=50, model_ms=200, lookups=i % 2)
        rep = ps.score(self.m, rows, "open", k=4, n_boot=50)
        b = rep["budget"]
        self.assertEqual((b["attempts"], b["recorded"]), (12, 12))
        self.assertEqual(b["model_calls"]["total"], 36)
        self.assertEqual(b["prompt_tokens"]["median"], 1005.5)
        self.assertEqual(b["lookups"]["total"], 6)
        text = ps.render(rep)
        self.assertIn("budget per attempt", text)
        self.assertIn("clustered", text)
        self.assertEqual(ps.score(self.m, self.rows([4, 2, 0]), "open", k=4, n_boot=20)["budget"]["recorded"], 0)
        self.assertIn("budget: not recorded", ps.render(ps.score(self.m, self.rows([4, 2, 0]), "open", k=4, n_boot=20)))

    def test_integrity_counts_what_is_not_a_clean_attempt(self):
        rows = self.rows([4, 2, 0])
        rows[0]["status"] = "invalid"
        rows[1]["tainted_by_deckout"] = True
        rep = ps.score(self.m, rows, "open", k=4, n_boot=20)
        self.assertEqual(rep["integrity"], {"attempts": 12, "capped": 1, "tainted": 1})
        self.assertIn("integrity", ps.render(rep))

    def test_attempts_from_two_harness_epochs_are_never_pooled(self):
        rows = self.rows([4, 2, 0], harness_epoch="harness-epoch-69")
        ps.score(self.m, rows, "open", k=4, n_boot=20)
        rows[0]["harness_epoch"] = "harness-epoch-68"
        with self.assertRaisesRegex(ps.Refused, "harness epochs"):
            ps.score(self.m, rows, "open", k=4, n_boot=20)
        del rows[0]["harness_epoch"]
        with self.assertRaisesRegex(ps.Refused, "harness epochs"):  # an unstamped row cannot be told apart
            ps.score(self.m, rows, "open", k=4, n_boot=20)
        ps.score(self.m, self.rows([4, 2, 0]), "open", k=4, n_boot=20)  # none stamped: older runs still score

    def test_proposed_and_menu_attempts_are_never_pooled(self):
        # PROPOSE_ACTIONS: the seat proposed its plays with no menu; a menu attempt is another condition.
        rows = self.rows([4, 2, 0])
        for r in rows:
            r["propose_actions"] = True
        ps.score(self.m, rows, "open", k=4, n_boot=20)
        del rows[0]["propose_actions"]
        with self.assertRaisesRegex(ps.Refused, "play interfaces"):
            ps.score(self.m, rows, "open", k=4, n_boot=20)

    def test_terse_and_detailed_refusals_are_never_pooled(self):
        # PROPOSE_TERSE: an illegal proposal was told only "ILLEGAL", not the rule; the detailed arm is another condition.
        rows = self.rows([4, 2, 0])
        for r in rows:
            r["propose_actions"] = True
            r["propose_terse"] = True
        ps.score(self.m, rows, "open", k=4, n_boot=20)
        del rows[0]["propose_terse"]
        with self.assertRaisesRegex(ps.Refused, "refusal texts"):
            ps.score(self.m, rows, "open", k=4, n_boot=20)

    def test_attempts_with_and_without_the_refusal_notebook_are_never_pooled(self):
        # PROPOSE_NOTEBOOK: a proposal decision listed the game's earlier refusals; without it, another condition.
        rows = self.rows([4, 2, 0])
        for r in rows:
            r["propose_actions"] = True
            r["propose_notebook"] = True
        ps.score(self.m, rows, "open", k=4, n_boot=20)
        del rows[0]["propose_notebook"]
        with self.assertRaisesRegex(ps.Refused, "refusal notebooks"):
            ps.score(self.m, rows, "open", k=4, n_boot=20)

    def test_attempts_from_two_decisions_bridge_versions_are_never_pooled(self):
        # A jev: solver's questions are versioned like the interface (DecisionsBridge.VERSION).
        rows = self.rows([4, 2, 0], decisions_bridge_version="decisions-bridge-v1")
        rep = ps.score(self.m, rows, "open", k=4, n_boot=20)
        self.assertEqual(rep["decisions_bridge_version"], "decisions-bridge-v1")
        rows[0]["decisions_bridge_version"] = "decisions-bridge-v2"
        with self.assertRaisesRegex(ps.Refused, "decisions bridge versions"):
            ps.score(self.m, rows, "open", k=4, n_boot=20)
        self.assertIsNone(ps.score(self.m, self.rows([4, 2, 0]), "open", k=4, n_boot=20)["decisions_bridge_version"])

    def test_attempts_from_two_claude_cli_bridges_or_efforts_are_never_pooled(self):
        # A claude-cli: solver's bridge (ClaudeCliBridge.VERSION) and its effort are conditions of the solver.
        for key, a, b in (("claude_cli_bridge_version", "claude-cli-bridge-v1", "claude-cli-bridge-v2"),
                          ("claude_cli_effort", "high", "cli-default"),
                          ("claude_cli_thinking_tokens", "16000", "cli-default")):
            rows = self.rows([4, 2, 0], **{key: a})
            self.assertEqual(ps.score(self.m, rows, "open", k=4, n_boot=20)[key], a)
            rows[0][key] = b
            with self.assertRaisesRegex(ps.Refused, "claude-cli"):
                ps.score(self.m, rows, "open", k=4, n_boot=20)

    def test_attempts_under_two_routing_filters_are_never_pooled(self):
        # pr-review of #327: a precision list or price ceiling is what the model ran at, so two directories played
        # under different filters are not one score. The row carries each (absent: none).
        for key, a in (("openrouter_quantizations", '{"m":["bf16","fp8"]}'),
                       ("openrouter_max_price", '{"m":{"prompt":"2","completion":"10"}}')):
            rows = self.rows([4, 2, 0], **{key: a})
            self.assertEqual(ps.score(self.m, rows, "open", k=4, n_boot=20)[key], a)
            del rows[0][key]
            with self.assertRaisesRegex(ps.Refused, "routing filters"):
                ps.score(self.m, rows, "open", k=4, n_boot=20)

    def test_games_under_two_caps_are_never_pooled(self):
        # Owner, 2026-10-26: a run's cap was raised from 30 to 90 minutes. Even a game that ended under 30 is not
        # kept beside 90-minute ones: only slow first draws would be drawn again (pr-review of #329).
        rows = self.rows([4, 2, 0], game_cap_ms=5400000)
        self.assertEqual(ps.score(self.m, rows, "open", k=4, n_boot=20)["game_cap_ms"], 5400000)
        rows[0]["game_cap_ms"] = 1800000
        with self.assertRaisesRegex(ps.Refused, "game caps"):
            ps.score(self.m, rows, "open", k=4, n_boot=20)

    def test_two_runs_under_other_caps_are_never_paired_and_the_report_names_its_cap(self):
        a = ps.score(self.m, self.rows([4, 2, 0], game_cap_ms=1800000), "open", k=4, n_boot=20)
        b = ps.score(self.m, self.rows([4, 4, 0], game_cap_ms=5400000), "open", k=4, n_boot=20)
        self.assertIn("cap=90min", ps.render(b))
        with self.assertRaisesRegex(ps.Refused, "game_cap_ms"):
            ps.paired(a, b, n_boot=50)
        ps.paired(b, ps.score(self.m, self.rows([4, 4, 0]), "open", k=4, n_boot=20), n_boot=50)   # no cap: unknown

    def test_games_under_two_call_deadlines_are_never_pooled_or_paired(self):
        a = ps.score(self.m, self.rows([4, 2, 0], call_timeout_ms=1200000), "open", k=4, n_boot=20)
        self.assertEqual(a["call_timeout_ms"], 1200000)
        rows = self.rows([4, 2, 0], call_timeout_ms=1200000)
        rows[0]["call_timeout_ms"] = None
        with self.assertRaisesRegex(ps.Refused, "call deadlines"):
            ps.score(self.m, rows, "open", k=4, n_boot=20)
        b = ps.score(self.m, self.rows([4, 4, 0], call_timeout_ms=None), "open", k=4, n_boot=20)
        with self.assertRaisesRegex(ps.Refused, "call_timeout_ms"):
            ps.paired(a, b, n_boot=50)

    def test_games_under_two_token_caps_are_never_pooled_and_a_pair_says_so(self):
        # max_tokens is the thinking budget: a condition the scorer must read.
        a = ps.score(self.m, self.rows([4, 2, 0], max_tokens=131072), "open", k=4, n_boot=20)
        self.assertEqual(a["max_tokens"], 131072)
        rows = self.rows([4, 2, 0], max_tokens=131072)
        rows[0]["max_tokens"] = None
        with self.assertRaisesRegex(ps.Refused, "token caps"):
            ps.score(self.m, rows, "open", k=4, n_boot=20)
        # Two models at their own maximum (frontier5) are a fair pair; the pair names the caps rather than refusing.
        b = ps.score(self.m, self.rows([4, 4, 0], max_tokens=943718), "open", k=4, n_boot=20)
        c = ps.paired(a, b, n_boot=50)
        self.assertEqual(c["max_tokens"], [131072, 943718])
        self.assertTrue(c["cross_max_tokens"])
        self.assertFalse(ps.paired(a, a, n_boot=50)["cross_max_tokens"])
        base = ps.score(self.m, self.rows([0, 0, 0], max_tokens=ps.NO_MANIFEST), "open", k=4, n_boot=20)
        self.assertFalse(ps.paired(base, a, n_boot=50)["cross_max_tokens"], "a baseline arm has no cap to differ")
        self.assertIn("CROSS-MAX-TOKENS 131072 vs 943718", ps.render_paired(c, 50, 7))
        self.assertIn("max_tokens=131072", ps.render(a), "the PUZ line names the token cap")
        self.assertNotIn("max_tokens=", ps.render(base), "a baseline arm has none to name")
        own = ps.score(self.m, self.rows([4, 4, 0], max_tokens=None), "open", k=4, n_boot=20)
        self.assertIn("CROSS-MAX-TOKENS 131072 vs default", ps.render_paired(ps.paired(a, own, n_boot=50), 50, 7))

    def test_a_run_with_no_manifest_is_not_known_to_differ_in_call_deadline(self):
        # A baseline arm has no manifest; that is not "no --call-timeout-minutes".
        a = ps.score(self.m, self.rows([4, 2, 0], call_timeout_ms=1200000), "open", k=4, n_boot=20)
        base = ps.score(self.m, self.rows([4, 4, 0], call_timeout_ms=ps.NO_MANIFEST), "open", k=4, n_boot=20)
        ps.paired(a, base, n_boot=50)
        self.assertIn("call_timeout_ms=1200000", ps.render(a), "the PUZ line names the deadline")
        # ...but the runs that have one are still checked against each other, not only against the first.
        b = ps.score(self.m, self.rows([4, 4, 0], call_timeout_ms=3600000), "open", k=4, n_boot=20)
        with self.assertRaisesRegex(ps.Refused, "call_timeout_ms"):
            ps.paired(base, a, base=(b, a), n_boot=50)

    def test_an_unreadable_manifest_is_named_not_read_as_30_minutes(self):
        d = Path(tempfile.mkdtemp())
        (d / "p").mkdir()
        (d / "p" / "puzzle-results.jsonl").write_text(json.dumps({"schema": "pzl-result-v1", "id": "x"}) + "\n")
        (d / "p" / "batch-manifest.json").write_text('{"record": {"game_cap')
        with self.assertRaisesRegex(ps.Refused, "batch-manifest.json"):
            ps.load_rows([d])

    def test_a_row_takes_its_game_cap_from_its_puzzles_manifest(self):
        d = Path(tempfile.mkdtemp())
        (d / "p").mkdir()
        (d / "p" / "puzzle-results.jsonl").write_text(json.dumps({"schema": "pzl-result-v1", "id": "x"}) + "\n")
        self.assertIsNone(ps.load_rows([d])[0]["game_cap_ms"], "no puzzle_solve manifest (a baseline arm): unknown")
        self.assertEqual(ps.load_rows([d])[0]["call_timeout_ms"], ps.NO_MANIFEST)
        self.assertEqual(ps.load_rows([d])[0]["max_tokens"], ps.NO_MANIFEST)
        (d / "p" / "batch-manifest.json").write_text(json.dumps({"record": {"game_cap_ms": 5400000}}))
        self.assertEqual(ps.load_rows([d])[0]["game_cap_ms"], 5400000)
        self.assertIsNone(ps.load_rows([d])[0]["call_timeout_ms"])
        (d / "p" / "batch-manifest.json").write_text(json.dumps({"record": {"call_timeout_ms": 1200000,
                                                                               "max_tokens": 131072}}))
        self.assertEqual(ps.load_rows([d])[0]["call_timeout_ms"], 1200000)
        self.assertEqual(ps.load_rows([d])[0]["max_tokens"], 131072)
        (d / "p" / "batch-manifest.json").write_text(json.dumps({"condition": {}}))   # from before the record
        self.assertEqual(ps.load_rows([d])[0]["game_cap_ms"], ps.LEGACY_GAME_CAP_MS)

    def test_a_development_lane_run_is_labelled_so_and_never_called_a_score(self):
        rows = self.rows([4, 2, 0], dev_lane="claude-cli")
        rep = ps.score(self.m, rows, "open", k=4, n_boot=20)
        self.assertEqual(rep["dev_lane"], "claude-cli")
        self.assertIn("DEVELOPMENT LANE", ps.render(rep).splitlines()[0])
        self.assertFalse(any(l.startswith("PUZ") or "headline" in l for l in ps.render(rep).splitlines()), ps.render(rep))
        self.assertNotIn("DEVELOPMENT LANE", ps.render(ps.score(self.m, self.rows([4, 2, 0]), "open", k=4, n_boot=20)))

    def test_no_spread_gives_no_smallest_difference(self):
        # pr-review of #282: three puzzles all solved 4/4 printed "detect: 0.000", the opposite of what they show.
        a = ps.score(self.m, self.rows([4, 4, 4]), "open", k=4, n_boot=20)["aggregate"]
        self.assertIsNone(a["pass@1"]["mde80"])
        self.assertIn("not estimable (no spread)", ps.render(ps.score(self.m, self.rows([4, 4, 4]), "open", k=4,
                                                                         n_boot=20)))

    def test_the_report_names_its_epoch_and_a_cross_epoch_pair_says_so(self):
        # pr-review of #282: neither the score nor a paired difference said which interface it measured.
        rep = ps.score(self.m, self.rows([4, 2, 0], harness_epoch="harness-epoch-69"), "open", k=4, n_boot=20)
        self.assertEqual(rep["harness_epoch"], "harness-epoch-69")
        self.assertIn("epoch=harness-epoch-69", ps.render(rep))
        old = ps.score(self.m, self.rows([4, 4, 0], harness_epoch=None), "open", k=4, n_boot=20)
        self.assertIsNone(old["harness_epoch"])
        c = ps.paired(old, rep, n_boot=50)
        self.assertEqual(c["epochs"], [None, "harness-epoch-69"])
        self.assertTrue(c["cross_epoch"])
        self.assertFalse(ps.paired(rep, rep, n_boot=50)["cross_epoch"])

    def test_the_score_by_v2_tier(self):
        s = ps.score(self.m, self.rows([4, 2, 0]), "open", k=4, n_boot=20)["aggregate"]["solved"]
        self.assertEqual({t: b["solved"] for t, b in s["by_tier_v2"].items()}, {"1": 1, "2": 1, "3": 0})


class TwinPairingTest(unittest.TestCase):
    """Original against twin, pair by pair: the recall gap with its interval, the discordant pairs, the floors."""

    N = 6

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.ids = [i for i in ("p%d" % n for n in range(60)) if pf.split_for(i) == "open"][:self.N]
        self.orig = [rec(i, self.tmp.name) for i in self.ids]
        self.twins = []
        for r in self.orig:
            t = rec(r["id"] + "-twin", self.tmp.name)
            cards = {"Zorbin %s" % r["id"]: "a" * 64}
            t.update(split=r["split"], twin_of=r["id"], original_pzl_sha256=r["pzl_sha256"], twin_cards=cards,
                     twin_set_sha256=pf.twin_set_sha(cards))
            self.twins.append(t)
        self.mo, self.mt = suite(self.orig), suite(self.twins)
        self.twin_of = pf.twin_originals(self.mt)

    def tearDown(self):
        self.tmp.cleanup()

    def rep(self, manifest, recs, solves, **kw):
        rows = []
        for r, c in zip(recs, solves):
            rows += [result(r, s, "solved" if s < c else "failed", **kw) for s in range(4)]
        return ps.score(manifest, rows, "open", k=4, n_boot=50)

    def pair(self, so, st, **kw):
        return ps.twin_pairing(self.rep(self.mo, self.orig, so), self.rep(self.mt, self.twins, st, **kw), self.twin_of,
                               n_boot=300)

    def test_the_gap_is_original_minus_twin_per_pair(self):
        c = self.pair([4, 4, 4, 4, 2, 0], [4, 2, 0, 4, 2, 0])
        self.assertEqual(c["n_pairs"], 6)
        self.assertAlmostEqual(c["gap"]["value"], (0 + 0.5 + 1 + 0 + 0 + 0) / 6)
        self.assertLessEqual(c["gap"]["ci95"][0], c["gap"]["value"])
        self.assertGreaterEqual(c["gap"]["ci95"][1], c["gap"]["value"])
        self.assertIsNotNone(c["gap"]["ci95_clustered"])
        self.assertEqual(c["floors"]["no_recall"], 0.0)
        self.assertEqual(set(c["floors"]), {"no_recall", "random", "pass", "first"})
        flipped = self.pair([4, 2, 0, 4, 2, 0], [4, 4, 4, 4, 2, 0])
        self.assertAlmostEqual(flipped["gap"]["value"], -c["gap"]["value"], msg="a twin that is easier is a negative gap")

    def test_discordant_pairs_are_counted_on_solved_and_the_test_is_exact(self):
        c = self.pair([4, 4, 4, 4, 4, 0], [4, 0, 0, 0, 0, 0])   # solved c >= 2 of 4: 5 vs 1; only original: 4
        s = c["solved"]
        self.assertEqual((s["original"], s["twin"], s["only_original"], s["only_twin"], s["both"], s["neither"]),
                         (5, 1, 4, 0, 1, 1))
        self.assertAlmostEqual(s["mcnemar_p"], 2 * 1 / 16, msg="two-sided exact: 2 * P(X <= 0 of 4 fair draws)")
        self.assertAlmostEqual(s["difference"], 4 / 6)
        even = self.pair([4, 4, 0, 0, 4, 4], [4, 0, 4, 0, 0, 4])
        self.assertEqual((even["solved"]["only_original"], even["solved"]["only_twin"]), (2, 1))
        self.assertAlmostEqual(even["solved"]["mcnemar_p"], 1.0, msg="2 vs 1 discordant: p = 1")

    def test_no_discordant_pair_says_nothing_and_a_symmetric_split_is_no_recall(self):
        same = self.pair([4, 2, 0, 4, 2, 0], [4, 2, 0, 4, 2, 0])
        self.assertIsNone(same["solved"]["mcnemar_p"])
        self.assertAlmostEqual(same["gap"]["value"], 0.0)
        self.assertIn("the test says nothing", ps.render_twins(same))
        self.assertEqual(ps.mcnemar_exact(0, 0), None)
        self.assertEqual(ps.mcnemar_exact(3, 3), 1.0)
        self.assertAlmostEqual(ps.mcnemar_exact(0, 10), 2 / 1024)

    def test_the_trivial_arms_are_measured_on_both_boards(self):
        for r in self.twins[:2]:
            r["baselines"]["random"] = {"solved": 10, "n": 100, "rate": 0.1}
        c = ps.twin_pairing(self.rep(self.mo, self.orig, [4] * 6), self.rep(suite(self.twins), self.twins, [4] * 6),
                            self.twin_of, n_boot=50)
        self.assertAlmostEqual(c["floors"]["random"], -0.2 / 6, msg="original 0 minus twin 0.1 on two pairs, over six")
        self.assertEqual(c["floors"]["pass"], 0.0)

    def test_runs_under_other_conditions_or_without_a_pair_are_refused(self):
        a = self.rep(self.mo, self.orig, [4] * 6)
        b = self.rep(self.mt, self.twins, [4] * 6)
        for key, val in (("solver", "llm/other"), ("harness_epoch", "e2"), ("engine_sha", "zzz"), ("max_tokens", 99),
                         ("game_cap_ms", 1)):
            with self.assertRaisesRegex(ps.Refused, key):
                ps.twin_pairing(a, dict(b, **{key: val}), self.twin_of)
        with self.assertRaisesRegex(ps.Refused, "differ in k"):
            ps.twin_pairing(a, dict(b, aggregate=dict(b["aggregate"], k=5)), self.twin_of)
        with self.assertRaisesRegex(ps.Refused, "nothing to pair"):
            ps.twin_pairing(a, b, {"nope-twin": "nope"})

    def test_unpaired_puzzles_are_listed_and_not_scored(self):
        a = self.rep(self.mo, self.orig, [4] * 6)
        rows = [result(r, k) for r in self.twins[:4] for k in range(4)]
        b = ps.score(self.mt, rows, "open", k=4, n_boot=50, ids={r["id"] for r in self.twins[:4]})
        c = ps.twin_pairing(a, b, self.twin_of)
        self.assertEqual(c["n_pairs"], 4)
        self.assertEqual(c["unpaired_originals"], sorted(self.ids[4:]))

    def write_run(self, name, recs, solves):
        out = Path(self.tmp.name) / name
        out.mkdir()
        rows = []
        for r, c in zip(recs, solves):
            rows += [result(r, s, "solved" if s < c else "failed") for s in range(4)]
        (out / "puzzle-results.jsonl").write_text("".join(json.dumps(x) + "\n" for x in rows))
        return str(out)

    def test_the_command_pairs_the_twin_suite_with_the_original_one(self):
        def suite_file(name, recs, frozen_suite):
            recs = [dict(r, pzl=str(Path(self.tmp.name) / r["pzl"])) for r in recs]
            f = Path(self.tmp.name) / name
            f.write_text(json.dumps(suite(recs)))
            lines_verified(f)
            return str(f)
        so, st = suite_file("so.json", self.orig, self.mo), suite_file("st.json", self.twins, self.mt)
        o = self.write_run("o", self.orig, [4, 4, 4, 4, 2, 0])
        t = self.write_run("t", self.twins, [4, 2, 0, 4, 2, 0])
        buf, jf = io.StringIO(), str(Path(self.tmp.name) / "out.json")
        with contextlib.redirect_stdout(buf):
            rc = ps.main([o, "--suite", so, "--split", "open", "--k", "4", "--twin-suite", st, "--twin-results", t,
                          "--json", jf, "--paired-bootstrap", "200"])
        self.assertEqual(rc, 0, buf.getvalue())
        out = buf.getvalue()
        self.assertIn("TWINS", out)
        self.assertIn("+0.250", out)
        self.assertIn("McNemar exact p", out)
        self.assertIn("no recall 0.000", out)
        self.assertEqual(json.loads(Path(jf).read_text())["twins"]["n_pairs"], 6)
        # a twin suite with no twin record is refused, not scored as an original run
        err = io.StringIO()
        with contextlib.redirect_stderr(err), contextlib.redirect_stdout(io.StringIO()):
            rc = ps.main(["--suite", so, "--split", "open", "--k", "4", o, "--twin-suite", so, "--twin-results", o])
        self.assertEqual(rc, 2)
        self.assertIn("no active open twin puzzles", err.getvalue())


    def twin_cli(self, *flags):
        """The twin command with the twins' floors measured at another epoch than their attempts (item 3)."""
        def suite_file(name, recs):
            recs = [dict(r, pzl=str(Path(self.tmp.name) / r["pzl"])) for r in recs]
            f = Path(self.tmp.name) / name
            f.write_text(json.dumps(suite(recs)))
            lines_verified(f)
            return str(f)
        twins = [dict(t, baselines={a: dict(b, harness_epoch="harness-epoch-S") for a, b in t["baselines"].items()})
                 for t in self.twins]
        so, st = suite_file("so.json", self.orig), suite_file("st.json", twins)
        o = self.write_run("o", self.orig, [4, 4, 4, 4, 2, 0])
        t = self.write_run("t", twins, [4, 2, 0, 4, 2, 0])
        buf = io.StringIO()
        with contextlib.redirect_stdout(buf), contextlib.redirect_stderr(buf):
            rc = ps.main([o, "--suite", so, "--split", "open", "--k", "4", "--twin-suite", st, "--twin-results", t,
                          "--paired-bootstrap", "100"] + list(flags))
        return rc, buf.getvalue()

    def test_twin_floors_over_stale_floors_are_withheld(self):
        # Review of fix/leftovers, item 3: the twin line printed random/PASS/first gaps over stale floors.
        rc, out = self.twin_cli()
        self.assertEqual(rc, 1, out)
        self.assertIn("TWINS", out)
        self.assertIn("twin floors withheld (REFUSED)", out)
        self.assertIn("STALE FLOORS", out)
        self.assertIn("floors: withheld (stale floors)", out)
        self.assertNotIn(", random ", out.split("TWINS", 1)[1])

    def test_the_flag_lets_the_twin_floors_through_under_the_stale_line(self):
        rc, out = self.twin_cli("--allow-stale-floors")
        self.assertEqual(rc, 0, out)
        self.assertIn("STALE FLOORS ALLOWED BY FLAG", out)
        self.assertIn("no recall 0.000, random ", out)

    def test_a_twin_whose_line_fails_verification_is_refused_not_shown_as_a_recall_gap(self):
        # Audit 16 item 3: twin results were scored by score() alone, so a twin whose line no longer replays (a
        # certain failure, not the model's) showed as a recall gap. They now pass require_verified_lines too.
        def suite_file(name, recs, failed=()):
            recs = [dict(r, pzl=str(Path(self.tmp.name) / r["pzl"])) for r in recs]
            f = Path(self.tmp.name) / name
            f.write_text(json.dumps(suite(recs)))
            lines_verified(f, failed=failed)
            return str(f)
        so = suite_file("so.json", self.orig)
        st = suite_file("st.json", self.twins, failed=[self.twins[0]["id"]])
        o = self.write_run("o", self.orig, [4] * 6)
        t = self.write_run("t", self.twins, [0] + [4] * 5)
        buf, err = io.StringIO(), io.StringIO()
        with contextlib.redirect_stdout(buf), contextlib.redirect_stderr(err):
            rc = ps.main([o, "--suite", so, "--split", "open", "--k", "4", "--twin-suite", st, "--twin-results", t,
                          "--paired-bootstrap", "100"])
        self.assertEqual(rc, 2, buf.getvalue())
        self.assertIn("do not replay their line", err.getvalue())
        self.assertIn(self.twins[0]["id"], err.getvalue())
        self.assertNotIn("TWINS", buf.getvalue())

def _row(pid, ok):
    """One per-puzzle row as per_puzzle builds it, at k=1."""
    c = 1 if ok else 0
    return {"id": pid, "tier": 1, "tier_v2": None, "category": None, "k": 1, "solves": c, "pass@1": float(c),
            "pass^2": None, "pass^k": float(c), "pass@k": float(c), "solved": bool(c), "random_rate": 0.0,
            "pass_rate": 0.0, "first_rate": 0.0, "ai_rate": None, "margin": float(c), "notes": []}


def _rep(rows):
    return {"suite": "s", "suite_version": 1, "suite_sha256": "0" * 64, "split": "open", "solver": "x",
            "pilot": False, "aggregate": ps.aggregate(rows, 1, n_boot=400, seed=0)}


class FamilyIntervalTest(unittest.TestCase):
    """A generated suite's puzzles are instances of template families, not independent draws: the score carries
    an interval that resamples families beside the one that resamples puzzles."""

    def test_family_of(self):
        self.assertEqual(ps.family_of("hard-splice2-ca4d8b8d7a21"), "hard-splice2")
        self.assertEqual(ps.family_of("hard-drain-0123456789abcdef"), "hard-drain")
        self.assertEqual(ps.family_of("rules-first-strike"), "rules-first-strike", "no hash: its own family")
        self.assertEqual(ps.family_of("p-abc"), "p-abc", "fewer than 8 hex chars is not a hash")
        self.assertEqual(ps.family_of("PS_GRN1"), "PS_GRN1")

    def two_families(self):
        return ([_row("hard-a-%012x" % i, True) for i in range(20)]
                + [_row("hard-b-%012x" % i, False) for i in range(20)])

    def test_two_families_widen(self):
        a = ps.aggregate(self.two_families(), 1, n_boot=400, seed=0)
        self.assertEqual(a["n_families"], 2)
        lo, hi = a["pass@1"]["ci95"]
        self.assertTrue(0.3 <= lo and hi <= 0.7, (lo, hi))
        self.assertEqual(a["pass@1"]["ci95_family"], [0.0, 1.0])
        self.assertEqual(a["headline"]["ci95_family"], [0.0, 1.0])
        self.assertEqual(a["solved"]["all"]["ci95_family"], [0, 40])
        self.assertEqual([(f["family"], f["puzzles"], f["solved"]) for f in a["families"]],
                         [("hard-a", 20, 20), ("hard-b", 20, 0)])

    def test_singletons_match(self):
        rows = [_row("p%d" % i, i % 3 == 0) for i in range(30)]
        a = ps.aggregate(rows, 1, n_boot=400, seed=0)
        self.assertEqual(a["n_families"], 30)
        for b in (a["headline"], a["pass@1"], a["pass^k"], a["solved"]["all"]):
            self.assertEqual(b["ci95_family"], b["ci95"])

    def test_unequal_families_count_stays_within_suite(self):
        # One family of 46 solved, five of 5 unsolved: a family resample can hold more than 71 puzzles, so the
        # count interval must be the resample's solved share times 71, not its raw count ([0, 138] before).
        rows = ([_row("hard-big-%012x" % i, True) for i in range(46)]
                + [_row("hard-s%d-%012x" % (f, i), False) for f in range(5) for i in range(5)])
        b = ps.aggregate(rows, 1, n_boot=400, seed=0)["solved"]["all"]
        self.assertEqual(b["of"], 71)
        lo, hi = b["ci95_family"]
        self.assertTrue(0 <= lo <= hi <= 71, (lo, hi))
        self.assertEqual(b["ci95"], [39, 54], "the puzzle-level interval is unchanged")

    def test_render(self):
        text = ps.render(_rep(self.two_families()))
        self.assertIn("family-clustered 95% CI", text)
        self.assertIn("2 families", text)
        self.assertIn("fewer than 10 families", text)
        self.assertIn("hard-a", text)
        plain = ps.render(_rep([_row("p%d" % i, i % 3 == 0) for i in range(30)]))
        self.assertNotIn("famil", plain)


if __name__ == "__main__":
    unittest.main()
