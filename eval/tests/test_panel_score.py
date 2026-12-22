#!/usr/bin/env python3
"""Tests for panel_score.py and the frozen panels file it reads.

Run: python3 eval/tests/test_panel_score.py

Panel runs are written synthetically against the real eval/suites/panels-v1.json, so the cell ids,
deck pins and seeds under test are the published ones.
"""

import contextlib
import hashlib
import io
import json
import math
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock
import os
sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))  # eval/
import evalpath  # noqa: E402,F401  (every eval script folder on sys.path)

EVAL = evalpath.EVAL
import deck_legality  # noqa: E402
import panel_score as ps  # noqa: E402
import sanity_arms  # noqa: E402
import seed_policy  # noqa: E402
import seed_registry  # noqa: E402

PANELS = EVAL / "suites" / "panels-v1.json"
DOC = json.loads(PANELS.read_text())
ENGINE = (evalpath.REPO / "FORGE_COMMIT").read_text().strip()
PILOT = "openrouter:deepseek/deepseek-v4.1-flash"
SEEDS = [7800, 7801, 7802, 7803]
HELDOUT = EVAL / "suites" / "panels-heldout-v1.json"
HELDOUT_SEEDS = [30000, 30001, 30002, 30003]


def write_block(d, deck_sha, results, controller_a="llm", smart_a=PILOT, controller_b="ai", **kw):
    """results: {seed: (winner unswapped, winner swapped)}; 'crash' writes a file with no game line."""
    d = Path(d)
    d.mkdir(parents=True, exist_ok=True)
    for seed, ws in results.items():
        for swap, w in zip((False, True), ws):
            f = d / ("game-%d-%d.jsonl" % (seed, 1000 + swap))
            if w == "crash":
                f.write_text(json.dumps({"t": "decision", "seat": "Identity-A"}) + "\n")
                # run_batch.py's log for the seat order names the game file, as a real crash's does.
                (d / ("game-%d-%d.log" % (seed, swap))).write_text("[EVAL] jsonl %s\n" % f.name)
                continue
            g = {"t": "game", "seed": seed, "swap": swap, "winner": w, "deck_a": "Identity-A",
                 "deck_b": "Identity-B", "controller_a": controller_a, "controller_b": controller_b,
                 "smart_a": smart_a if controller_a == "llm" else None,
                 "fast_a": smart_a if controller_a == "llm" else None,
                 "deck_sha": deck_sha, "engine_sha": ENGINE, "overlay_sha": "o" * 12,
                 "context_profile": "v4-faithful", "context_sha": "c" * 12, "harness_epoch": "harness-epoch-5",
                 "plan_execute": False, "discipline": "cited"}
            if controller_a == "llm":
                g.update(DOC["pilot_condition"]["fields"])
            g.update(kw)
            # An LLM seat's game carries its decisions: an arm with none fails the fallback gate (audit 16).
            dec = (json.dumps({"t": "decision", "seat": "Identity-A", "tier": "smart", "type": "play",
                               "latency_ms": 1, "fallback": None}) + "\n") if g["controller_a"] == "llm" else ""
            f.write_text(json.dumps(g) + "\n" + dec)


def results(wins, n_seeds=4, seeds=SEEDS):
    """Identity A wins the first `wins` of 2*n_seeds games."""
    out, k = {}, 0
    for s in seeds[:n_seeds]:
        pair = []
        for _ in (0, 1):
            pair.append("A" if k < wins else "B")
            k += 1
        out[s] = tuple(pair)
    return out


def panel_run(root, name, wins_by_cell=None, default_wins=4, control_wins=4, sanity=None, skip=(),
              panels=PANELS, seeds=SEEDS):
    panel, pool, _ = ps.load_panel(panels, name)
    for c in panel["cells"]:
        if c["id"] in skip:
            continue
        dsha = ps.cell_deck_sha(c, pool)
        write_block(Path(root) / c["id"], dsha, results((wins_by_cell or {}).get(c["id"], default_wins), seeds=seeds))
        if panel.get("control"):
            write_block(Path(str(Path(root) / c["id"]) + ps.CONTROL_SUFFIX), dsha, results(control_wins, seeds=seeds),
                        controller_a="ai")
        for arm, w in (sanity or {}).items():
            ov = sanity_arms.arm_overrides(arm)
            write_block(sanity_arms.arm_dir(Path(root) / c["id"], arm), dsha,
                        w(c["id"]) if callable(w) else results(w, seeds=seeds),
                        controller_a=ov["controller_a"], smart_a=ov["smart_a"])
    return panel, pool


ZERO_ARMS = {"floor": 0, "random": 0, "empty": 0, "garbage": 0}


class TestFrozenPanelsFile(unittest.TestCase):
    def test_the_mirror_panel_is_every_archetype_against_itself(self):
        # The Legacy pool: every deck but the hook test decks and the other formats' decks (prefixed by format).
        decks = sorted(p.stem for p in (EVAL / "decks").glob("*.txt")
                       if not p.stem.startswith("hook-") and not deck_legality.is_format_deck(p.stem))
        self.assertEqual(len(decks), 16)
        self.assertEqual([d["name"] for d in DOC["deck_pool"]], decks)
        cells = DOC["panels"]["mirror"]["cells"]
        self.assertEqual([(c["deck_a"], c["deck_b"]) for c in cells], [(d, d) for d in decks])

    def test_the_cross_panel_is_the_published_cyclic_latin_square(self):
        names = [d["name"] for d in DOC["deck_pool"]]
        panel = DOC["panels"]["cross"]
        k = panel["k"]
        self.assertEqual(k, 5)
        cells = panel["cells"]
        self.assertEqual([(c["deck_a"], c["deck_b"]) for c in cells],
                         [(names[i], names[(i + k) % 16]) for i in range(16)])
        self.assertEqual(sorted(c["deck_a"] for c in cells), names)
        self.assertEqual(sorted(c["deck_b"] for c in cells), names)
        self.assertTrue(all(c["deck_a"] != c["deck_b"] for c in cells))
        self.assertEqual(panel["control"]["controller_a"], "ai")

    def test_every_deck_pin_matches_its_file(self):
        for d in DOC["deck_pool"]:
            self.assertEqual(hashlib.sha256((evalpath.REPO / d["path"]).read_bytes()).hexdigest()[:12], d["sha12"],
                             d["name"])

    def test_the_seeds_are_unreserved_eval_only_and_the_control_covers_them(self):
        reg = seed_registry.load_registry()
        for spec in (DOC["panels"]["mirror"]["seeds"], DOC["panels"]["cross"]["seeds"],
                     DOC["panels"]["cross"]["control"]["seeds"]):
            seeds = ps.parse_seed_spec(spec)
            self.assertEqual(seed_policy.check_seeds(seeds), {})
            self.assertEqual(seed_registry.cited_seed_violations(reg, seeds), [])
        self.assertTrue(set(ps.parse_seed_spec(DOC["panels"]["cross"]["seeds"]))
                        <= set(ps.parse_seed_spec(DOC["panels"]["cross"]["control"]["seeds"])))

    def test_seed_specs_and_pair_shas(self):
        self.assertEqual(ps.parse_seed_spec("7800..7802"), [7800, 7801, 7802])
        self.assertEqual(ps.parse_seed_spec("9,3"), [3, 9])
        self.assertEqual(ps.pair_deck_sha("a", "a"), "a")
        self.assertEqual(ps.pair_deck_sha("a", "b"), "a+b")


class TestMirrorPanel(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.root = Path(self.tmp.name)

    def tearDown(self):
        self.tmp.cleanup()

    def score(self, **kw):
        return ps.score_panel(self.root, "mirror", PANELS, resamples=200, **kw)

    def test_every_cell_weighs_the_same_whatever_its_game_count(self):
        panel_run(self.root, "mirror", default_wins=4, sanity=ZERO_ARMS)
        # One cell gets 100 extra won games: a game-weighted pool would move far, the cell pool only by
        # that cell's share.
        burn = DOC["deck_pool"][1]
        extra = {7900 + i: ("A", "A") for i in range(50)}
        write_block(self.root / "burn", burn["sha12"], extra)
        r = ps.score_panel(self.root, "mirror", PANELS, resamples=50)
        cell = r["cells"]["burn"]["score"]
        self.assertAlmostEqual(cell, 104 / 108)
        self.assertAlmostEqual(r["pooled"]["score"], (15 * 0.5 + cell) / 16)
        self.assertIn("outside the panel's list", " ".join(r["problems"]))

    def test_the_score_states_the_effort_it_was_measured_at(self):
        panel_run(self.root, "mirror", default_wins=4, sanity=ZERO_ARMS)
        self.assertEqual(self.score()["reasoning_effort"], "provider-default")   # lines from before the stamp sent none
        self.assertEqual(ps.reasoning_effort([{"reasoning_effort_a": "high"}] * 2), "high")
        self.assertEqual(ps.reasoning_effort([{"reasoning_effort_a": "high"}, {}]), ["high", "provider-default"])

    def test_pooled_ci_is_the_stratified_variance_with_seeds_as_n(self):
        # 4 won games of 8 per cell, over 4 seeds: n is the seed count (audit 11), not the game count
        panel_run(self.root, "mirror", default_wins=4, sanity=ZERO_ARMS)
        r = self.score()
        p = (2 + 0.5) / 5
        se = math.sqrt(16 * p * (1 - p) / 4) / 16
        self.assertAlmostEqual(r["pooled"]["se"], se)
        self.assertEqual(r["pooled"]["ci95_stratified_seeds"], [0.5 - ps.Z * se, 0.5 + ps.Z * se])
        lo, hi = r["pooled"]["ci95_bootstrap"]
        self.assertTrue(lo <= 0.5 <= hi)
        self.assertTrue(r["valid"], r["problems"] + r["gate_failures"] + r["sanity"]["violations"])

    def test_the_headline_interval_clusters_a_seeds_two_seat_orders(self):
        """Audit 11 item 1: 16 cells x 10 seeds, 5 seeds won in both orders and 5 lost in both. Counting the 20 games
        as independent gives [44.5, 55.5]; the seed bootstrap gives about [42.5, 58.1]. The headline interval is at
        least as wide as the seed bootstrap's."""
        panel, pool = ps.load_panel(PANELS, "mirror")[:2]
        ten = {7800 + i: ("A", "A") if i < 5 else ("B", "B") for i in range(10)}
        for c in panel["cells"]:
            write_block(self.root / c["id"], ps.cell_deck_sha(c, pool), ten)
        r = ps.score_panel(self.root, "mirror", PANELS, resamples=2000)
        p = r["pooled"]
        lo, hi = p["ci95_bootstrap"]
        self.assertLess(lo, 0.44)
        self.assertLessEqual(p["ci95"][0], lo)
        self.assertGreaterEqual(p["ci95"][1], hi)
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            ps.print_human(r)
        line = [x for x in out.getvalue().splitlines() if x.startswith("pooled")][0]
        self.assertIn("seed-clustered 95%% CI %s" % ps._ci(p["ci95"]), line)
        self.assertNotIn("[44.5, 55.5]", out.getvalue())

    def test_worst_best_and_cells_below_half_are_reported(self):
        panel_run(self.root, "mirror", wins_by_cell={"doomsday": 0, "elves": 8}, sanity=ZERO_ARMS)
        p = self.score()["pooled"]
        self.assertEqual(p["worst_cell"], ["doomsday", 0.0])
        self.assertEqual(p["best_cell"], ["elves", 1.0])
        self.assertEqual(p["n_cells_ci_below_half"], 1)

    def test_a_cells_ci_resamples_seeds_not_games(self):
        """E11: a seed's two seat orders share the shuffle; a cell won in one order and lost in the other on every
        seed is one coin per seed, and its seed bootstrap cannot be narrower than the per-game Wilson interval
        pretends. Here every seed splits 1-1, so every resample is exactly 50%."""
        panel, pool = panel_run(self.root, "mirror", default_wins=4, sanity=ZERO_ARMS)
        c = panel["cells"][0]
        write_block(self.root / c["id"], ps.cell_deck_sha(c, pool), {s: ("A", "B") for s in SEEDS[:4]})
        cell = self.score()["cells"][c["id"]]
        self.assertEqual(cell["ci95_seeds"], [0.5, 0.5])
        self.assertLess(cell["wilson95"][0], 0.3)

    def test_str_norm_uses_the_random_arm_and_the_fifty_percent_mirror_and_is_uncapped(self):
        panel_run(self.root, "mirror", default_wins=6, sanity=dict(ZERO_ARMS))
        r = self.score()
        self.assertEqual(r["anchors"]["wr_ai_mirror"], 0.5)
        self.assertEqual(r["anchors"]["wr_random"], 0.0)
        self.assertAlmostEqual(r["anchors"]["str_norm"], 0.75 / 0.5)
        self.assertGreater(r["anchors"]["str_norm"], 1.0)

    def test_without_a_random_arm_str_norm_is_not_computed(self):
        panel_run(self.root, "mirror")
        r = self.score()
        self.assertIsNone(r["anchors"]["str_norm"])
        self.assertIn("no random sanity arm", r["anchors"]["wr_random_note"])

    def test_a_missing_cell_is_scored_but_not_valid(self):
        panel_run(self.root, "mirror", sanity=ZERO_ARMS, skip=("painter",))
        r = self.score()
        self.assertEqual(r["missing"], ["painter"])
        self.assertEqual(r["pooled"]["n_cells"], 15)
        self.assertFalse(r["valid"])

    def test_cells_stopped_at_different_seeds_are_incomplete_not_valid(self):
        # A --budget-usd stop mid-panel: one cell holds one seed, the rest four. Each cell weighs the same in the
        # pool, so the score is not the seed-paired panel's.
        panel_run(self.root, "mirror", sanity=ZERO_ARMS, skip=("burn",))
        write_block(self.root / "burn", DOC["deck_pool"][1]["sha12"], results(1, n_seeds=1))
        r = self.score()
        self.assertFalse(r["valid"])
        self.assertEqual(r["status"], "INCOMPLETE")
        self.assertIn("different seed sets", " ".join(r["incomplete"]))
        self.assertEqual((r["games_played"], r["games_expected"]), (15 * 8 + 2, 16 * 100))

    def test_a_block_valid_only_on_a_prefix_of_the_published_seeds(self):
        """Audit 11 item 4: the panels file promises a smaller block plays a prefix of the published list (in its
        order). A common subset that skips a seed is not that block: NOT A PREFIX, naming the skipped seed."""
        panel_run(self.root, "mirror", sanity=ZERO_ARMS)
        for f in self.root.rglob("game-7803-*.jsonl"):
            f.unlink()
        r = self.score()
        self.assertEqual(r["status"], "VALID", r["incomplete"])            # 7800..7802: a prefix
        for f in self.root.rglob("game-7801-*.jsonl"):
            f.unlink()
        r = self.score()                                                     # 7800, 7802: 7801 skipped
        self.assertFalse(r["valid"])
        self.assertEqual(r["status"], "NOT A PREFIX")
        self.assertEqual(r["seeds_not_prefix"], {"missing": [7801]})
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            ps.print_human(r)
        self.assertIn("7801", out.getvalue().splitlines()[-1])

    def test_a_game_with_two_different_results_is_listed_and_not_valid(self):
        """Audit 11 item 5: aggregate keeps the latest of two results for one (seed, seat order) silently. A loss and
        a later win for the same game: the report names the cell, the game and both files, and is not VALID. An
        identical duplicate stays a note."""
        panel_run(self.root, "mirror", sanity=ZERO_ARMS)
        first = self.root / "burn" / "game-7802-1000.jsonl"            # identity A lost seed 7802 unswapped
        g, rest = json.loads(first.read_text().splitlines()[0]), first.read_text().split("\n", 1)[1]
        # each copy keeps the game's decision rows: a game with none fails the fallback gate on its own
        (self.root / "burn" / "game-7802-5000.jsonl").write_text(json.dumps(g) + "\n" + rest)   # the same loss again
        r = self.score()
        self.assertEqual(r["status"], "VALID")
        self.assertEqual(len(r["duplicate_notes"]), 1)
        g["winner"] = "A"
        (self.root / "burn" / "game-7802-6000.jsonl").write_text(json.dumps(g) + "\n" + rest)   # a later win
        r = self.score()
        self.assertEqual(r["status"], "NOT VALID")
        bad = [x for x in r["problems"] if "different results" in x]
        self.assertEqual(len(bad), 1, r["problems"])
        for part in ("burn", "seed 7802", "game-7802-1000.jsonl", "game-7802-6000.jsonl"):
            self.assertIn(part, bad[0])

    def test_a_panel_played_exploratory_is_never_valid(self):
        """Audit 11 item 6: the scorer never read `discipline`, so a panel played with run_batch --exploratory (its
        smoke test) under the pinned pilot fields scored VALID. One exploratory block is enough."""
        panel_run(self.root, "mirror", sanity=ZERO_ARMS)
        for f in (self.root / "burn").glob("game-*.jsonl"):
            g, rest = json.loads(f.read_text().splitlines()[0]), f.read_text().split("\n", 1)[1]
            f.write_text(json.dumps(dict(g, discipline="exploratory")) + "\n" + rest)
        r = self.score()
        self.assertFalse(r["valid"])
        self.assertEqual(r["status"], "EXPLORATORY")
        self.assertEqual(r["exploratory_blocks"], ["burn"])
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            ps.print_human(r)
        self.assertIn("EXPLORATORY", out.getvalue().splitlines()[-1])
        self.assertIn("burn", out.getvalue())

    def test_every_problem_line_prints_whatever_the_status(self):
        """A block both exploratory and with no random arm printed only the exploratory line: the "no random
        baseline in" line printed under that status alone."""
        panel_run(self.root, "mirror")                       # no sanity arms: no random baseline
        for f in (self.root / "burn").glob("game-*.jsonl"):
            g, rest = json.loads(f.read_text().splitlines()[0]), f.read_text().split("\n", 1)[1]
            f.write_text(json.dumps(dict(g, discipline="exploratory")) + "\n" + rest)
        r = self.score()
        self.assertEqual(r["status"], "EXPLORATORY")
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            ps.print_human(r)
        self.assertIn("exploratory (discipline=exploratory) blocks: burn", out.getvalue())
        self.assertIn("no random baseline in: ", out.getvalue())

    def test_a_game_line_with_no_discipline_stamp_is_not_valid(self):
        """run_batch always stamps discipline; a game line with none came from another launcher, so it read as not
        exploratory and the panel could score VALID."""
        panel_run(self.root, "mirror", sanity=ZERO_ARMS)
        for f in (self.root / "burn").glob("game-*.jsonl"):
            g, rest = json.loads(f.read_text().splitlines()[0]), f.read_text().split("\n", 1)[1]
            g.pop("discipline")
            f.write_text(json.dumps(g) + "\n" + rest)
        r = self.score()
        self.assertFalse(r["valid"])
        self.assertEqual((r["status"], r["unstamped_blocks"]), ("UNSTAMPED", ["burn"]))
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            ps.print_human(r)
        self.assertIn("UNSTAMPED", out.getvalue().splitlines()[-1])
        self.assertIn("no discipline stamp", out.getvalue())

    def test_the_headline_lines_carry_the_strict_score_and_every_arms_invalid_games(self):
        """Audit 11 item 3 (the headline mode is the owner's decision): the decisive score drops capped games, so
        A-A, A-B, B-cap, B-cap, cap-cap reads 50% decisive and 30% strict. The headline lines print the strict score
        beside the decisive one and, per arm, the capped / crashed / other invalid games of those started."""
        panel_run(self.root, "mirror", sanity=ZERO_ARMS)
        sha = DOC["deck_pool"][1]["sha12"]
        write_block(self.root / "burn", sha, {7800: ("A", "A"), 7801: ("A", "B"), 7802: ("B", "invalid"),
                                              7803: ("B", "invalid")}, capped=False)
        for seed in (7802, 7803):
            f = self.root / "burn" / ("game-%d-1001.jsonl" % seed)
            g, rest = json.loads(f.read_text().splitlines()[0]), f.read_text().split("\n", 1)[1]
            f.write_text(json.dumps(dict(g, capped=True)) + "\n" + rest)
        write_block(self.root / "elves", DOC["deck_pool"][[d["name"] for d in DOC["deck_pool"]].index("elves")]
                    ["sha12"], {7803: ("B", "crash")})
        write_block(self.root / "doomsday", DOC["deck_pool"][[d["name"] for d in DOC["deck_pool"]].index("doomsday")]
                    ["sha12"], {7803: ("B", "invalid")})
        r = self.score()
        self.assertAlmostEqual(r["cells"]["burn"]["win_rate"], 3 / 6)
        self.assertAlmostEqual(r["cells"]["burn"]["strict_score"], 3 / 8)
        self.assertEqual(r["pooled"]["invalid_games"]["model"],
                         {"capped": 2, "crashed": 1, "other_invalid": 1, "started": 128, "published": 1600})
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            ps.print_human(r)
        lines = out.getvalue().splitlines()
        i = [k for k, x in enumerate(lines) if x.startswith("pooled")][0]
        self.assertIn("strict %s" % ps._pc(r["pooled"]["strict_pooled"]), lines[i])
        self.assertIn("pilot: 2 capped, 1 crashed, 1 other invalid of 128 started (1600 published)", lines[i + 1])
        self.assertIn("random arm: 0 capped, 0 crashed, 0 other invalid of 128 started", lines[i + 1])

    def test_a_seed_played_in_one_seat_order_is_incomplete_not_valid(self):
        panel_run(self.root, "mirror", sanity=ZERO_ARMS)
        (self.root / "burn" / "game-7803-1001.jsonl").unlink()   # 7803 swapped never played
        r = self.score()
        self.assertFalse(r["valid"])
        self.assertEqual(r["status"], "INCOMPLETE")
        self.assertIn("burn played 1 seed(s) in one seat order only: [7803]", r["incomplete"])

    def test_a_cell_stopped_before_its_first_game_is_missing_not_a_refusal(self):
        panel_run(self.root, "mirror", sanity=ZERO_ARMS, skip=("burn",))
        (self.root / "burn").mkdir()
        (self.root / "burn" / "batch-manifest.json").write_text("{}")
        r = self.score()
        self.assertEqual((r["missing"], r["status"]), (["burn"], "INCOMPLETE"))

    def test_a_complete_panel_with_no_random_arm_is_not_a_bare_valid(self):
        # A score without its floor is not a score: STR_norm needs the random arm in every cell.
        panel_run(self.root, "mirror")
        r = self.score()
        self.assertFalse(r["valid"])
        self.assertEqual((r["status"], r["random_baseline_present"]), ("NO RANDOM BASELINE", False))
        panel_run(self.root, "mirror", sanity=ZERO_ARMS)
        r = self.score()
        self.assertEqual((r["status"], r["valid"], r["random_baseline_present"]), ("VALID", True, True))

    def test_a_cell_played_on_the_wrong_decks_is_refused(self):
        panel_run(self.root, "mirror")
        write_block(self.root / "lands", "f" * 12, {7804: ("A", "A")})
        with self.assertRaises(ps.PanelError):
            self.score()

    def test_a_cell_whose_opponent_is_not_the_forge_ai_is_refused(self):
        panel_run(self.root, "mirror", skip=("lands",))
        write_block(self.root / "lands", DOC["deck_pool"][10]["sha12"], results(4), controller_b="random")
        with self.assertRaises(ps.PanelError) as cm:
            self.score()
        self.assertIn("identity B", str(cm.exception))

    def test_a_cell_played_against_a_named_forge_ai_profile_is_refused(self):
        # The benchmark's opponent is Forge's compiled defaults; an empty stamp (or none) is that opponent.
        panel_run(self.root, "mirror", skip=("lands",))
        for kw in ({"ai_profile_b": "Reckless"}, {"ai_profile_a": "Default", "ai_profile_b": ""}):
            with self.subTest(kw=kw):
                write_block(self.root / "lands", DOC["deck_pool"][10]["sha12"], results(4), **kw)
                with self.assertRaises(ps.PanelError) as cm:
                    self.score()
                self.assertIn("Forge AI profile", str(cm.exception))

    def test_a_development_lane_cell_is_refused(self):
        # Owner, 2026-10-24: a claude-cli: seat is local development, never part of a benchmark score.
        panel_run(self.root, "mirror", skip=("lands",))
        write_block(self.root / "lands", DOC["deck_pool"][10]["sha12"], results(4), dev_lane="claude-cli",
                    claude_cli_bridge_version_a="claude-cli-bridge-v1")
        with self.assertRaises(ps.PanelError) as cm:
            self.score()
        self.assertIn("development lane", str(cm.exception))

    def test_a_cell_the_jev_search_lane_played_is_refused(self):
        # The harness picked the moves from Jev's evaluations (owner, 2026-11-29): exploratory only, never a score.
        panel_run(self.root, "mirror", skip=("lands",))
        write_block(self.root / "lands", DOC["deck_pool"][10]["sha12"], results(4),
                    decisions_bridge_version_a="decisions-bridge-v4+previews+search=d1w3g0.85")
        with self.assertRaises(ps.PanelError) as cm:
            self.score()
        self.assertIn("Jev + search", str(cm.exception))

    def test_a_pilot_on_the_bare_cli_lane_is_refused_even_unstamped(self):
        panel_run(self.root, "mirror", skip=("lands",))
        write_block(self.root / "lands", DOC["deck_pool"][10]["sha12"], results(4), smart_a="opus")
        with self.assertRaises(ps.PanelError) as cm:
            self.score()
        self.assertIn("development lane", str(cm.exception))

    def test_a_cell_with_a_decision_lost_to_a_dead_bridge_is_refused(self):
        # Issue #369: a 402 from the provider left the pilot passing and the game scored as decisive.
        panel_run(self.root, "mirror", skip=("lands",))
        write_block(self.root / "lands", DOC["deck_pool"][10]["sha12"], results(4), bridge_down_decisions_a=3,
                    bridge_down_decisions_b=0)
        with self.assertRaises(ps.PanelError) as cm:
            self.score()
        self.assertIn("dead model bridge", str(cm.exception))

    def test_a_cell_with_a_decision_lost_to_the_context_limit_is_refused_under_its_own_name(self):
        panel_run(self.root, "mirror", skip=("lands",))
        write_block(self.root / "lands", DOC["deck_pool"][10]["sha12"], results(4), context_limit_decisions_a=1,
                    context_limit_decisions_b=0)
        with self.assertRaises(ps.PanelError) as cm:
            self.score()
        self.assertIn("context-limit", str(cm.exception))

    def test_an_empty_sanity_arm_counts_no_dead_bridge_and_one_whose_transport_failed_is_refused(self):
        panel_run(self.root, "mirror", sanity=ZERO_ARMS)
        panel, pool, _ = ps.load_panel(PANELS, "mirror")
        for c in panel["cells"]:
            d = sanity_arms.arm_dir(self.root / c["id"], "empty")
            ov = sanity_arms.arm_overrides("empty")
            write_block(d, ps.cell_deck_sha(c, pool), results(0), controller_a=ov["controller_a"],
                        smart_a=ov["smart_a"], bridge_down_decisions_a=0, bridge_down_decisions_b=0)
            (d / "batch-manifest.json").write_text(json.dumps({"condition": {"fake_policy": "empty"}}))
        r = self.score()
        self.assertTrue(r["valid"], r["problems"] + r["gate_failures"] + r["sanity"]["violations"])
        c = panel["cells"][0]
        ov = sanity_arms.arm_overrides("empty")
        write_block(sanity_arms.arm_dir(self.root / c["id"], "empty"), ps.cell_deck_sha(c, pool), results(0),
                    controller_a=ov["controller_a"], smart_a=ov["smart_a"], bridge_down_decisions_a=3,
                    bridge_down_decisions_b=0)
        with self.assertRaises(ps.PanelError) as cm:
            self.score()
        self.assertIn("dead model bridge", str(cm.exception))

    def test_a_sanity_arms_crash_beside_its_replay_is_counted_as_a_file_with_no_game_line(self):
        # The arm's count is every file with no game line (sanity_arms.outcomes'), not the started games charged.
        panel_run(self.root, "mirror", sanity=ZERO_ARMS)
        panel, _, _ = ps.load_panel(PANELS, "mirror")
        cid = panel["cells"][0]["id"]
        d = sanity_arms.arm_dir(self.root / cid, "floor")
        (d / "game-7800-500.jsonl").write_text(json.dumps({"t": "decision", "seat": "Identity-A"}) + "\n")
        r = self.score()
        self.assertEqual(r["cells"][cid]["sanity"]["arms"]["floor"]["crashed"], 1)
        self.assertEqual(r["cells"][panel["cells"][1]["id"]]["sanity"]["arms"]["floor"]["crashed"], 0)

    def test_a_sanity_arm_that_beats_the_floor_invalidates_the_panel(self):
        arms = dict(ZERO_ARMS, garbage=lambda cid: results(1) if cid == "goblins" else results(0))
        panel_run(self.root, "mirror", sanity=arms)
        r = self.score()
        self.assertFalse(r["valid"])
        self.assertTrue(any(v.startswith("goblins: garbage won") for v in r["sanity"]["violations"]))

    def test_the_strict_score_counts_an_unfinished_game_as_zero(self):
        panel_run(self.root, "mirror", skip=("miracles",))
        write_block(self.root / "miracles", DOC["deck_pool"][12]["sha12"],
                    {7800: ("A", "crash"), 7801: ("A", "draw"), 7802: ("B", "B"), 7803: ("B", "B")})
        decisive = self.score()["cells"]["miracles"]
        strict = self.score(score="strict")["cells"]["miracles"]
        self.assertAlmostEqual(decisive["score"], 2 / 6)
        self.assertAlmostEqual(strict["score"], 2.5 / 8)

    def test_the_report_carries_a_version_and_mixed_epochs_are_refused(self):
        panel_run(self.root, "mirror")
        self.assertTrue(self.score()["benchmark_version"]["id"].startswith("bv1-"))
        write_block(self.root / "burn", DOC["deck_pool"][1]["sha12"], {7800: ("A", "A")},
                    harness_epoch="harness-epoch-4")
        with self.assertRaises(ps.PanelError):
            self.score()

    def test_a_pilot_off_the_pinned_condition_is_refused_whatever_the_flags(self):
        with tempfile.TemporaryDirectory() as d:
            panel_run(d, "mirror")
            panel, pool, _ = ps.load_panel(PANELS, "mirror")
            c = panel["cells"][0]
            write_block(Path(d) / c["id"], ps.cell_deck_sha(c, pool), results(4), lookahead=False)
            for allow in (False, True):
                with self.subTest(allow=allow), self.assertRaises(ps.PanelError) as cm:
                    ps.score_panel(d, "mirror", PANELS, resamples=20, allow_mixed=allow)
                self.assertIn("lookahead=false", str(cm.exception))

    def test_a_model_pilot_and_its_no_model_sanity_arms_are_one_environment(self):
        # A floor or random arm records answer_tool=false and the pilot true: a setting of the llm seat, not of
        # the environment. Read as the environment, every real panel with sanity arms was refused.
        with tempfile.TemporaryDirectory() as d:
            panel_run(d, "mirror", sanity=ZERO_ARMS)
            panel, pool, _ = ps.load_panel(PANELS, "mirror")
            for c in panel["cells"]:
                for arm in ("floor", "random"):
                    ov = sanity_arms.arm_overrides(arm)
                    write_block(sanity_arms.arm_dir(Path(d) / c["id"], arm), ps.cell_deck_sha(c, pool), results(0),
                                controller_a=ov["controller_a"], smart_a=ov["smart_a"], answer_tool=False)
            r = ps.score_panel(d, "mirror", PANELS, resamples=20)
            self.assertEqual(r["condition_problems"], [])

    def test_different_pilots_across_cells_are_a_problem(self):
        panel_run(self.root, "mirror", skip=("infect",))
        write_block(self.root / "infect", DOC["deck_pool"][9]["sha12"], results(4),
                    smart_a="openrouter:anthropic/claude-haiku-5.5")
        r = self.score()
        self.assertTrue(any("different pilots" in p for p in r["problems"]))

    # Started games and seat orders (docs/eval/SCORING.md, "Started games").

    def test_a_crash_left_beside_its_replay_does_not_stand_in_for_the_other_seat_order(self):
        panel_run(self.root, "mirror", sanity=ZERO_ARMS)
        (self.root / "burn" / "game-7803-1001.jsonl").unlink()            # 7803 swapped never played
        (self.root / "burn" / "game-7803-999.jsonl").write_text(json.dumps({"t": "decision"}) + "\n")
        r = self.score()
        self.assertFalse(r["valid"])
        self.assertIn("burn played 1 seed(s) in one seat order only: [7803]", r["incomplete"])
        self.assertEqual(r["cells"]["burn"]["started"], 7, "a crash beside a line of its seed is not a game")

    def test_a_crash_its_log_names_fills_that_seat_order_and_counts_as_started(self):
        panel_run(self.root, "mirror", sanity=ZERO_ARMS)
        write_block(self.root / "burn", DOC["deck_pool"][1]["sha12"], {7800: ("B", "crash")})   # swapped crashed
        r = self.score()
        self.assertEqual(r["status"], "VALID", r["incomplete"])
        self.assertEqual((r["cells"]["burn"]["started"], r["cells"]["burn"]["crashed"]), (8, 1))

    def test_a_random_arm_off_the_pilots_seeds_is_no_baseline_and_an_arm_off_the_list_is_a_problem(self):
        arms = dict(ZERO_ARMS, random=lambda cid: results(0, n_seeds=2) if cid == "burn" else results(0))
        panel_run(self.root, "mirror", sanity=arms)
        r = self.score()
        self.assertEqual((r["status"], r["cells_without_random_baseline"]), ("NO RANDOM BASELINE", ["burn"]))
        write_block(sanity_arms.arm_dir(self.root / "burn", "floor"), DOC["deck_pool"][1]["sha12"], {7900: ("B", "B")},
                    controller_a="floor", smart_a=None)
        r = self.score()
        self.assertEqual(r["status"], "NOT VALID")
        self.assertTrue(any("burn floor arm played seeds outside" in p for p in r["problems"]), r["problems"])

    def test_a_played_cell_with_no_decisive_game_is_incomplete(self):
        panel_run(self.root, "mirror", sanity=ZERO_ARMS, skip=("burn",))
        write_block(self.root / "burn", DOC["deck_pool"][1]["sha12"], {s: ("draw", "draw") for s in SEEDS})
        r = self.score()
        self.assertEqual(r["status"], "INCOMPLETE")
        self.assertTrue(any("no score" in x and "burn" in x for x in r["incomplete"]), r["incomplete"])

    def test_the_command_exits_1_and_says_why_for_an_incomplete_or_baseline_less_panel(self):
        panel_run(self.root, "mirror")
        (self.root / "burn" / "game-7803-1001.jsonl").unlink()            # one seat order: INCOMPLETE
        for argv_status in ("INCOMPLETE", "NO RANDOM BASELINE"):
            if argv_status == "NO RANDOM BASELINE":
                panel_run(self.root, "mirror")                              # complete again, no random arm
            out = io.StringIO()
            with contextlib.redirect_stdout(out):
                rc = ps.main([str(self.root), "--panel", "mirror", "--resamples", "20"])
            self.assertEqual(rc, 1, argv_status)
            self.assertIn("verdict: " + ps.VERDICT_TEXT[argv_status], out.getvalue())
            self.assertIn({"INCOMPLETE": "  - incomplete: ", "NO RANDOM BASELINE": "no random baseline in: "}[
                argv_status], out.getvalue())

    def test_a_random_arm_missing_one_seat_order_or_with_no_decisive_game_is_no_baseline(self):
        for name, arm in (("one order", lambda cid: {**results(0), 7803: ("B",)} if cid == "burn" else results(0)),
                          ("all draws", lambda cid: {s: ("draw", "draw") for s in SEEDS} if cid == "burn"
                           else results(0))):
            with self.subTest(name), tempfile.TemporaryDirectory() as d:
                panel_run(d, "mirror", sanity=dict(ZERO_ARMS, random=arm))
                r = ps.score_panel(d, "mirror", PANELS, resamples=20)
                self.assertEqual(r["status"], "NO RANDOM BASELINE", r["incomplete"] + r["problems"])

    def test_a_panel_both_incomplete_and_faulty_is_not_valid(self):
        panel_run(self.root, "mirror", sanity=ZERO_ARMS, skip=("elves",))
        write_block(sanity_arms.arm_dir(self.root / "burn", "floor"), DOC["deck_pool"][1]["sha12"], {7900: ("B", "B")},
                    controller_a="floor", smart_a=None)
        r = self.score()
        self.assertTrue(r["missing"] and r["problems"])
        self.assertEqual(r["status"], "NOT VALID")

    def test_a_cell_whose_every_file_has_no_game_line_is_missing_not_a_refusal(self):
        panel_run(self.root, "mirror", sanity=ZERO_ARMS, skip=("burn",))
        write_block(self.root / "burn", DOC["deck_pool"][1]["sha12"], {s: ("crash", "crash") for s in SEEDS})
        r = self.score()
        self.assertEqual((r["missing"], r["status"]), (["burn"], "INCOMPLETE"))


class TestHeldoutPanel(unittest.TestCase):
    """STR-HELDOUT: eval/suites/panels-heldout-v1.json, on the certification-holdout seeds."""

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name) / "run"
        self.log = Path(self.tmp.name) / "openings.jsonl"
        self.log.write_text("")
        patch = mock.patch.object(ps, "OPENINGS_LOG", self.log)
        patch.start()
        self.addCleanup(patch.stop)

    def opened(self, *pilots_and_dirs):
        self.log.write_text("".join(json.dumps({"pilot": p, "out": d}) + "\n" for p, d in pilots_and_dirs))

    def play(self, **kw):
        panel_run(self.root, "mirror", panels=HELDOUT, seeds=HELDOUT_SEEDS, sanity=ZERO_ARMS, **kw)

    def report(self):
        """(exit code, printed report) of the command."""
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            rc = ps.main([str(self.root), "--panel", "mirror", "--panel-file", str(HELDOUT), "--resamples", "50"])
        return rc, out.getvalue()

    def test_the_file_is_the_mirror_panel_on_the_certification_seeds_and_nothing_else_differs(self):
        doc = json.loads(HELDOUT.read_text())
        for key in ("deck_pool", "pilot_condition", "anchors"):
            self.assertEqual(doc[key], DOC[key], key)
        self.assertEqual(list(doc["panels"]), ["mirror"])
        mirror, v1 = doc["panels"]["mirror"], DOC["panels"]["mirror"]
        self.assertEqual({k: v for k, v in mirror.items() if k not in ("seeds", "note")},
                         {k: v for k, v in v1.items() if k not in ("seeds", "note")})
        self.assertEqual(ps.parse_seed_spec(mirror["seeds"]), list(range(30000, 30050)))
        self.assertEqual(ps.parse_seed_spec(doc["seed_policy"]["control_seeds"]), list(range(30000, 30100)))
        self.assertEqual({seed_policy.reserved_block(s) for s in range(30000, 30100)}, {doc["seed_policy"]["bank"]})
        self.assertEqual(seed_registry.cited_seed_violations(seed_registry.load_registry(), range(30000, 30050)), [])

    def test_the_held_out_decks_and_the_rest_are_pooled_apart_each_with_its_interval(self):
        self.opened(("llm:" + PILOT, "runs/x"))
        self.play(wins_by_cell={"painter": 8, "sneak-and-show": 6}, default_wins=2)
        r = ps.score_panel(self.root, "mirror", HELDOUT, resamples=200)
        self.assertEqual(r["status"], "VALID", r["problems"] + r["incomplete"])
        held, rest = r["heldout"]["held_out_decks"], r["heldout"]["other_decks"]
        self.assertEqual((held["cells"], held["n_cells"], held["score"]), (["painter", "sneak-and-show"], 2, 0.875))
        self.assertEqual((len(rest["cells"]), rest["n_cells"], rest["score"]), (14, 14, 0.25))
        self.assertAlmostEqual(r["pooled"]["score"], (2 * 0.875 + 14 * 0.25) / 16)
        for part in (held, rest):
            self.assertTrue(part["ci95"][0] < part["score"] < part["ci95"][1], part)
        # Two cells say less than fourteen.
        self.assertGreater(held["ci95"][1] - held["ci95"][0], rest["ci95"][1] - rest["ci95"][0])
        _, text = self.report()
        self.assertIn("held-out decks", text)
        self.assertIn("87.5%", text)

    def test_which_decks_are_held_out_is_read_from_the_registry_at_score_time(self):
        self.play()
        registry = Path(self.tmp.name) / "holdouts.json"
        registry.write_text(json.dumps({"decks": {"burn": {"status": "held-out"}, "painter": {"status": "in-corpus"}}}))
        with mock.patch.object(ps, "HOLDOUTS_FILE", registry):
            r = ps.score_panel(self.root, "mirror", HELDOUT, resamples=20)
            self.assertEqual(r["heldout"]["held_out_decks"]["cells"], ["burn"])
            for text in ("{nope", json.dumps({"decks": {}})):     # no declared holdout: refused, not an empty split
                registry.write_text(text)
                with self.assertRaises(ps.PanelError):
                    ps.score_panel(self.root, "mirror", HELDOUT, resamples=20)

    def test_the_report_counts_this_pilots_openings_and_the_verdict_says_a_second_one(self):
        self.play()
        me, other = "llm:" + PILOT, "llm:openrouter:other/model"
        self.opened((me, "runs/x"), (other, "runs/y"))
        rc, text = self.report()
        self.assertEqual(rc, 0, text)
        self.assertIn("openings logged for this pilot: 1", text)
        verdict = [l for l in text.splitlines() if l.startswith("verdict: ")][0]
        self.assertTrue(verdict.startswith("verdict: VALID (") and "opening" not in verdict, verdict)
        self.opened((me, "runs/x"), (other, "runs/y"), (me, "runs/z"))
        rc, text = self.report()
        verdict = [l for l in text.splitlines() if l.startswith("verdict: ")][0]
        self.assertEqual(rc, 0)
        self.assertIn("this pilot opened these seeds 2 times, in 2 run directories", verdict)

    def test_games_no_opening_is_logged_for_are_said_in_the_verdict(self):
        self.play()
        _, text = self.report()
        self.assertIn("NO OPENING LOGGED", [l for l in text.splitlines() if l.startswith("verdict: ")][0])
        self.log.unlink()                                      # a tracked file: its absence is no "0 openings"
        with self.assertRaises(ps.PanelError):
            ps.score_panel(self.root, "mirror", HELDOUT, resamples=20)

    def test_a_panels_v1_report_has_no_held_out_part(self):
        panel_run(self.root, "mirror", sanity=ZERO_ARMS)
        self.log.unlink()                                      # and never reads the log
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            ps.main([str(self.root), "--panel", "mirror", "--resamples", "20"])
        self.assertNotIn("opening", out.getvalue().lower())
        self.assertNotIn("held", out.getvalue().lower())
        self.assertNotIn("heldout", ps.score_panel(self.root, "mirror", PANELS, resamples=20))


class TestRecordedPanelSmoke(unittest.TestCase):
    """eval/testdata/scoring/panel-smoke: run_batch.py --panel mirror --panel-cells burn --seeds 7800
    --controller-a floor --sanity-arms --exploratory against /root/forge on 2026-10-15 (game lines and
    each arm's fake_policy kept). Its first scoring refused: the empty and garbage arms read as one
    player whose openrouter_base_url (a fresh loopback port per launch) differed."""

    def test_a_real_one_cell_panel_with_all_four_arms_scores(self):
        r = ps.score_panel(EVAL / "testdata" / "scoring" / "panel-smoke", "mirror", PANELS, resamples=50)
        burn = r["cells"]["burn"]
        self.assertEqual((burn["wins"], burn["decisive"]), (0, 2))
        self.assertTrue(burn["sanity"]["ok"] and burn["sanity"]["complete"])
        self.assertEqual(len(r["missing"]), 15)
        self.assertFalse(r["valid"])
        self.assertEqual(r["condition_problems"], [])
        self.assertTrue(0.0 <= r["pooled"]["ci95"][0] <= r["pooled"]["ci95"][1] <= 1.0)


class TestCrossPanel(unittest.TestCase):
    def test_the_margin_subtracts_the_ai_vs_ai_control(self):
        with tempfile.TemporaryDirectory() as tmp:
            panel_run(tmp, "cross", default_wins=6, control_wins=2, sanity=ZERO_ARMS)
            r = ps.score_panel(tmp, "cross", PANELS, resamples=100)
            self.assertAlmostEqual(r["margin"]["score"], 0.75 - 0.25)
            self.assertEqual(r["anchors"]["wr_ai_mirror"], 0.25)
            self.assertAlmostEqual(r["anchors"]["str_norm"], 0.75 / 0.25)
            self.assertTrue(r["valid"], r["problems"])

    def test_a_missing_control_makes_the_panel_incomplete(self):
        with tempfile.TemporaryDirectory() as tmp:
            panel_run(tmp, "cross")
            cid = DOC["panels"]["cross"]["cells"][0]["id"]
            ctl = Path(tmp) / (cid + ps.CONTROL_SUFFIX)
            for f in ctl.iterdir():
                f.unlink()
            ctl.rmdir()
            r = ps.score_panel(tmp, "cross", PANELS, resamples=20)
            self.assertIn(cid + ps.CONTROL_SUFFIX, r["missing"])
            self.assertFalse(r["valid"])

    def test_a_control_with_no_decisive_game_is_incomplete(self):
        with tempfile.TemporaryDirectory() as tmp:
            panel_run(tmp, "cross", sanity=ZERO_ARMS)
            cid = DOC["panels"]["cross"]["cells"][0]["id"]
            write_block(Path(tmp) / (cid + ps.CONTROL_SUFFIX), ps.cell_deck_sha(DOC["panels"]["cross"]["cells"][0],
                                                                                ps.load_panel(PANELS, "cross")[1]),
                        {s: ("draw", "draw") for s in SEEDS}, controller_a="ai")
            r = ps.score_panel(tmp, "cross", PANELS, resamples=20)
            self.assertEqual(r["status"], "INCOMPLETE")
            self.assertTrue(any(cid + ps.CONTROL_SUFFIX in x for x in r["incomplete"]), r["incomplete"])

    def test_controls_on_different_seeds_or_in_one_order_are_incomplete(self):
        with tempfile.TemporaryDirectory() as tmp:
            panel_run(tmp, "cross", sanity=ZERO_ARMS)
            cid = DOC["panels"]["cross"]["cells"][0]["id"]
            ctl = Path(tmp) / (cid + ps.CONTROL_SUFFIX)
            (ctl / "game-7803-1001.jsonl").unlink()
            r = ps.score_panel(tmp, "cross", PANELS, resamples=20)
            self.assertIn("%s control played 1 seed(s) in one seat order only: [7803]" % cid, r["incomplete"])
            (ctl / "game-7803-1000.jsonl").unlink()
            r = ps.score_panel(tmp, "cross", PANELS, resamples=20)
            self.assertEqual(r["status"], "INCOMPLETE")
            self.assertIn("the controls played different seed sets: the margin is not seed-paired", r["incomplete"])


class TestScorerArithmetic(unittest.TestCase):
    """Pins found by mutation testing (eval/research/2026-11-08-scorer-mutation.md): each fails on the mutant named."""

    def test_the_strict_cluster_score_weighs_a_win_one_a_draw_half_and_a_loss_zero(self):
        # 0.0 -> 1 (a loss worth a point) survived: only the decisive score was pinned
        self.assertAlmostEqual(ps._cluster_score([["A", "draw", "B", "B"]], "strict"), 1.5 / 4)
        self.assertAlmostEqual(ps._cluster_score([["A", "draw", "B", "B"]], "decisive"), 1 / 3)
        self.assertIsNone(ps._cluster_score([["draw"]], "decisive"))

    def test_a_pool_of_cells_with_no_score_or_no_games_has_no_score(self):
        # `if not pts: return ...` -> pass: a divide by zero instead of an empty pool
        for pts in ([], [(None, 8)], [(0.5, 0)]):
            self.assertEqual(ps.stratified(pts), {"score": None, "ci95": None, "se": None, "n_cells": 0})

    def test_a_cell_that_played_other_seeds_names_at_most_eight_of_them(self):
        # `stray[:8]` -> `[:9]`
        with tempfile.TemporaryDirectory() as tmp:
            panel_run(tmp, "mirror", sanity=ZERO_ARMS)
            write_block(Path(tmp) / "burn", DOC["deck_pool"][1]["sha12"], {7900 + i: ("A", "A") for i in range(12)})
            r = ps.score_panel(tmp, "mirror", PANELS, resamples=20)
            msg = [p for p in r["problems"] if "outside the panel's list" in p]
            self.assertEqual(len(msg), 1)
            self.assertIn("7907]", msg[0])
            self.assertNotIn("7908", msg[0])

    def test_str_norm_is_undefined_unless_the_ai_anchor_beats_the_random_anchor(self):
        # wr_ai - wr_random <= 0 as a sum survived: an AI mirror below the random arm must not give a number
        self.assertIsNone(ps.str_norm(0.5, 0.6, 0.5))
        self.assertIsNone(ps.str_norm(0.5, 0.5, 0.5))
        self.assertAlmostEqual(ps.str_norm(0.5, 0.2, 0.6), 0.75)

    def test_str_norm_needs_a_random_arm_in_every_cell_not_in_one(self):
        # `all(...) and randoms` -> `or` survived: one random arm used to stand for the panel
        with tempfile.TemporaryDirectory() as tmp:
            panel_run(tmp, "mirror", sanity=ZERO_ARMS)
            arm = sanity_arms.arm_dir(Path(tmp) / "burn", "random")
            for f in arm.iterdir():
                f.unlink()
            arm.rmdir()
            r = ps.score_panel(tmp, "mirror", PANELS, resamples=20)
            self.assertIsNone(r["anchors"]["wr_random"])
            self.assertIsNone(r["anchors"]["str_norm"])

    def test_the_margin_interval_is_the_laplace_smoothed_variance_of_both_arms(self):
        # (p*n + .5)/(n + 1), mean -/+ Z*se, and the bootstrap's model - control each survived as a mutant
        with tempfile.TemporaryDirectory() as tmp:
            panel_run(tmp, "cross", default_wins=6, control_wins=2, sanity=ZERO_ARMS)
            r = ps.score_panel(tmp, "cross", PANELS, resamples=60)
            m, cells = r["margin"], r["margin"]["n_cells"]
            # n is each arm's seed count (4 seeds; audit 11), the score 6/8 and 2/8
            pm, pc = (3 + 0.5) / 5, (1 + 0.5) / 5
            se = math.sqrt(cells * (pm * (1 - pm) / 4 + pc * (1 - pc) / 4)) / cells
            self.assertAlmostEqual(m["se"], se)
            self.assertAlmostEqual(m["ci95_stratified_seeds"][0], 0.5 - ps.Z * se)
            self.assertAlmostEqual(m["ci95_stratified_seeds"][1], 0.5 + ps.Z * se)
            lo, hi = m["ci95_bootstrap"]   # a model - control margin of 0.5, not the sum (1.0)
            self.assertTrue(0.3 < lo <= 0.5 <= hi < 0.7, m["ci95_bootstrap"])
            # the headline margin interval is the hull of both seed-clustered intervals
            self.assertEqual(m["ci95"], [min(lo, 0.5 - ps.Z * se), max(hi, 0.5 + ps.Z * se)])

    def test_the_margin_interval_clusters_seeds_in_both_arms(self):
        # Audit 11 item 1 for the margin: 10 seeds, each won or lost in both orders, in pilot and control
        with tempfile.TemporaryDirectory() as tmp:
            panel, pool = ps.load_panel(PANELS, "cross")[:2]
            ten = {7800 + i: ("A", "A") if i < 5 else ("B", "B") for i in range(10)}
            for c in panel["cells"]:
                write_block(Path(tmp) / c["id"], ps.cell_deck_sha(c, pool), ten)
                write_block(Path(tmp) / (c["id"] + ps.CONTROL_SUFFIX), ps.cell_deck_sha(c, pool), ten,
                            controller_a="ai")
            m = ps.score_panel(tmp, "cross", PANELS, resamples=2000)["margin"]
            lo, hi = m["ci95_bootstrap"]
            self.assertLessEqual(m["ci95"][0], lo)
            self.assertGreaterEqual(m["ci95"][1], hi)
            # the per-game formula (each arm's 20 games as n, both arms' variance added) is narrower
            per_game = ps.Z * math.sqrt(16 * 2 * 0.25 / 20) / 16
            self.assertGreater(m["ci95"][1] - m["ci95"][0], 2 * per_game)


class TestMatchGamesRefused(unittest.TestCase):
    """A panel cell is single games: a best-of-three match's games (or an interrupted match's) are refused with a plain
    message, never counted as independent games."""

    def test_a_cell_of_match_games_is_refused(self):
        for line in (True, False):
            with tempfile.TemporaryDirectory() as d, self.subTest(match_line=line):
                write_block(d, "d" * 12, {7800: ("A", "B")}, match="bo3", game_no=1, match_id="7800-0")
                if line:
                    with open(Path(d) / "game-7800-1000.jsonl", "a") as f:
                        f.write(json.dumps({"t": "match", "match": "bo3", "seed": 7800, "swap": False}) + "\n")
                with self.assertRaises(ps.PanelError) as cm:
                    ps.read_block(d)
                self.assertIn("best-of-three", str(cm.exception))
                self.assertIn("no match score is frozen", str(cm.exception))

    def test_a_cell_of_one_unscored_match_is_refused(self):
        # A capped match leaves aggregate's per-game games (set apart as unscored); the panel still refuses it.
        with tempfile.TemporaryDirectory() as d:
            write_block(d, "d" * 12, {7800: ("A", "B")}, match="bo3", game_no=1, match_id="7800-0")
            for f in sorted(Path(d).glob("game-*.jsonl")):
                with open(f, "a") as fh:
                    fh.write(json.dumps({"t": "match", "match": "bo3", "match_id": "7800-0", "seed": 7800,
                                         "games": 1, "winner": None, "capped": True}) + "\n")
            with self.assertRaises(ps.PanelError) as cm:
                ps.read_block(d)
            self.assertIn("best-of-three", str(cm.exception))


class TestPodGamesRefused(unittest.TestCase):
    """A panel cell is two-seat Constructed: a game of three or four seats is refused with a plain message, never
    scored as a game between A and B (a pod's seat C or D may have won, and the dev-lane and identity checks read
    seats A and B only)."""

    def test_a_cell_of_pod_games_is_refused(self):
        pod = [{"seat": "A", "name": "Identity-A", "controller": "llm"}, {"seat": "B", "name": "Identity-B", "controller": "ai"},
       {"seat": "C", "name": "Coven", "controller": "ai"}, {"seat": "D", "name": "Dregs", "controller": "ai"}]
        with tempfile.TemporaryDirectory() as d:
            write_block(d, "d" * 12, {7800: ("A", "B")}, n_players=4, players=pod)
            with self.assertRaises(ps.PanelError) as cm:
                ps.read_block(d)
            self.assertIn("4 players", str(cm.exception))
            self.assertIn("two-player", str(cm.exception))


if __name__ == "__main__":
    unittest.main(verbosity=2)
