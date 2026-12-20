#!/usr/bin/env python3
"""Tests for rating.py: the Bradley-Terry fit, its anchors, bootstrap, checks and condition guard.

Run: python3 eval/tests/test_rating.py

Synthetic games are drawn from a known model so recovery can be checked; the recorded games in
eval/testdata/scoring/ (runs/compare and runs/frontier) check the guards on real game lines.
"""

import contextlib
import io
import math
import random
import sys
import unittest
from pathlib import Path
import os
sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))  # eval/
import evalpath  # noqa: E402,F401  (every eval script folder on sys.path)

EVAL = evalpath.EVAL
import aggregate  # noqa: E402
import rating  # noqa: E402

FIX = EVAL / "testdata" / "scoring"
ENGINE = (evalpath.REPO / "FORGE_COMMIT").read_text().strip()
LLM = "openrouter:anthropic/claude-haiku-5.5"


def seat(ctrl):
    """(controller, smart, fast) for a player label used in these tests."""
    if ctrl.startswith("llm:"):
        return "llm", ctrl[4:], ctrl[4:]
    return ctrl, None, None


def game(seed, swap, a, b, winner, **kw):
    ca, sa, fa = seat(a)
    cb, sb, fb = seat(b)
    g = {"t": "game", "seed": seed, "swap": swap, "winner": winner, "deck_a": "A", "deck_b": "B",
         "controller_a": ca, "controller_b": cb, "smart_a": sa, "fast_a": fa, "smart_b": sb, "fast_b": fb,
         "engine_sha": ENGINE, "overlay_sha": "o" * 12, "context_profile": "v4-faithful",
         "context_sha": "c" * 12, "harness_epoch": "harness-epoch-5", "deck_sha": "d" * 12,
         "_dir": "synthetic"}
    g.update(kw)
    return g


def simulate(pairs, h=0.0, seed=1):
    """pairs: [(a, b, true elo a - elo b, n seeds)] -> both seat orders per seed, drawn from BT."""
    rng = random.Random(seed)
    out, s = [], 0
    for a, b, diff, n in pairs:
        d = diff / rating.ELO_PER_LOGIT
        for _ in range(n):
            s += 1
            for swap in (False, True):
                p = rating._sigmoid(d + (h if not swap else -h))
                out.append(game(s, swap, a, b, "A" if rng.random() < p else "B"))
    return out


class TestPartition(unittest.TestCase):
    def test_every_condition_field_is_in_exactly_one_group(self):
        groups = [set(aggregate.CONDITION_ARM_FIELDS), set(rating.PLAYER_FIELDS), set(rating.MATCHUP_FIELDS),
                  set(rating.PLAYER_FIELDS_BY_IDENT["a"]) | set(rating.PLAYER_FIELDS_BY_IDENT["b"]),
                  set(rating.ENV_FIELDS)]
        for f in aggregate.CONDITION_FIELDS:
            self.assertEqual(sum(f in g for g in groups), 1, f)
        self.assertIn("harness_epoch", rating.ENV_FIELDS)
        self.assertIn("one_tier", rating.PLAYER_FIELDS)

    def test_the_decisions_bridge_version_belongs_to_the_seat_that_used_it(self):
        # pr-review of #305: a game-wide stamp in PLAYER_FIELDS split Luna's condition in a Luna-vs-jev game.
        self.assertNotIn("decisions_bridge_version", aggregate.CONDITION_FIELDS)
        self.assertIn("decisions_bridge_version_a", rating.PLAYER_FIELDS_BY_IDENT["a"])
        self.assertIn("decisions_bridge_version_b", rating.PLAYER_FIELDS_BY_IDENT["b"])
        # The same for a claude-cli: seat's bridge (ClaudeCliBridge).
        self.assertNotIn("claude_cli_bridge_version", aggregate.CONDITION_FIELDS)
        self.assertIn("claude_cli_bridge_version_a", rating.PLAYER_FIELDS_BY_IDENT["a"])
        self.assertIn("claude_cli_bridge_version_b", rating.PLAYER_FIELDS_BY_IDENT["b"])
        self.assertIn("claude_cli_bridge_version_a", aggregate.CONDITION_FIELDS)
        self.assertIn("claude_cli_thinking_tokens_a", rating.PLAYER_FIELDS_BY_IDENT["a"])
        self.assertIn("claude_cli_thinking_tokens_b", rating.PLAYER_FIELDS_BY_IDENT["b"])
        # A game with a development-lane seat is its own environment: it never pools with a benchmark game.
        self.assertIn("dev_lane", aggregate.CONDITION_FIELDS)
        self.assertIn("dev_lane", rating.ENV_FIELDS)


class TestMutationPins(unittest.TestCase):
    """Pins found by mutation testing (eval/research/2026-11-08-scorer-mutation.md); each names the mutant it kills."""

    def test_log1pexp_is_the_stable_softplus_on_both_sides(self):
        for x in (-3.0, -0.5, 0.5, 2.0, 30.0):
            self.assertAlmostEqual(rating._log1pexp(x), math.log(1 + math.exp(x)), places=9)   # Add -> Sub broke x > 0
        self.assertAlmostEqual(rating._log1pexp(800.0), 800.0)      # no overflow
        self.assertAlmostEqual(rating._log1pexp(-800.0), 0.0)

    def test_goodness_of_fit_predicts_from_the_rating_gap_and_the_first_player_term(self):
        # ratings[pa] - ratings[pb] + h*s: the three signs each survived as a mutant
        ratings, h = {"A": 1.0, "B": 0.0}, 0.3
        recs = ([("A", "B", 1, 1, "x", None)] * 5 + [("A", "B", 1, 0, "x", None)] * 2
                + [("B", "A", 1, 1, "x", None)] * 1 + [("B", "A", 1, 0, "x", None)] * 2)
        p_ab, p_ba = rating._sigmoid(1.3), rating._sigmoid(-1.0 + 0.3)
        exp = 7 * p_ab + 3 * (1 - p_ba)           # expected wins of A (the sorted-first player)
        var = 7 * p_ab * (1 - p_ab) + 3 * p_ba * (1 - p_ba)
        obs = 5 + 2                               # A wins as seat A (5), A wins as seat B when B loses (2)
        row = rating.goodness_of_fit(recs, ratings, h)["pairs"][0]
        self.assertEqual(row["pair"], ["A", "B"])
        self.assertEqual(row["observed_wins"], obs)
        self.assertAlmostEqual(row["predicted_wins"], exp, places=3)
        self.assertAlmostEqual(row["z"], (obs - exp) / math.sqrt(var), places=3)    # var += p*(1-p), not p*(1+p)

    def test_goodness_of_fit_adds_the_fitted_matchup_term(self):
        # the last `+ matchup_value(...)` -> `-`: invisible while every record is a mirror
        rec = [("A", "B", 0, 1, "x", (("d1", "d2"), 1))]
        row = rating.goodness_of_fit(rec, {"A": 1.0, "B": 0.0}, 0.0, matchups={("d1", "d2"): 0.4})["pairs"][0]
        self.assertAlmostEqual(row["predicted_wins"], rating._sigmoid(1.4), places=3)


class TestRanks(unittest.TestCase):
    def test_a_gap_of_exactly_the_tie_tolerance_is_still_a_tie(self):
        # `s > r + SANITY_TIE_TOL` -> `>=`: the player exactly one tolerance behind was ranked below
        t = rating.SANITY_TIE_TOL
        self.assertEqual(rating.ranks({"a": t, "b": 0.0}), {"a": 1, "b": 1})
        self.assertEqual(rating.ranks({"a": 2 * t, "b": 0.0}), {"a": 1, "b": 2})


class TestFit(unittest.TestCase):
    def test_a_known_gap_to_the_anchor_is_recovered(self):
        games = simulate([("llm:" + LLM, "ai", 200, 1500)])
        rep = rating.rate([], resamples=0, games=games)
        self.assertAlmostEqual(rep["players"]["llm:" + LLM]["elo"], 1700, delta=30)
        self.assertEqual(rep["players"]["ai"]["elo"], 1500)
        self.assertTrue(rep["players"]["ai"]["pinned"])

    def test_the_first_player_term_is_recovered_from_mirror_games(self):
        games = simulate([("ai", "ai", 0, 2000)], h=math.log(0.7 / 0.3))
        rep = rating.rate([], resamples=0, games=games)
        self.assertAlmostEqual(rep["first_player"]["win_prob_between_equals"], 0.7, delta=0.02)

    def test_players_that_never_win_stay_finite_and_ordered(self):
        games = simulate([("floor", "ai", -3000, 10), ("random", "ai", -3000, 10), ("random", "floor", 0, 1)])
        games[-2]["winner"], games[-1]["winner"] = "A", "A"   # random beats floor twice
        rep = rating.rate([], resamples=200, games=games)
        f, r = rep["players"]["floor"]["elo"], rep["players"]["random"]["elo"]
        self.assertTrue(math.isfinite(f) and f < r < 1500)
        self.assertTrue(rep["sanity"]["valid"])

    def test_a_floor_that_beats_random_invalidates_the_run(self):
        games = simulate([("floor", "random", 400, 30), ("random", "ai", -400, 30), ("floor", "ai", -400, 30)])
        rep = rating.rate([], resamples=50, games=games)
        self.assertFalse(rep["sanity"]["valid"])
        self.assertIn("floor above random", rep["sanity"]["point_violations"])

    def test_bootstrap_cis_contain_the_point_and_are_reproducible(self):
        games = simulate([("llm:" + LLM, "ai", 100, 40), ("random", "ai", -800, 20)])
        r1 = rating.rate([], resamples=200, bootstrap_seed=3, games=games)
        r2 = rating.rate([], resamples=200, bootstrap_seed=3, games=games)
        self.assertEqual(r1["players"], r2["players"])
        for p in r1["players"].values():
            lo, hi = p["elo_ci95"]
            self.assertTrue(lo <= p["elo"] + 1e-6 and p["elo"] - 1e-6 <= hi)
            self.assertTrue(p["rank_ci95"][0] <= p["rank"] <= p["rank_ci95"][1])

    def test_both_seat_orders_of_a_seed_are_one_cluster(self):
        recs = rating.decisive_records([game(5, False, "random", "ai", "B"), game(5, True, "random", "ai", "A")])
        self.assertEqual(recs[0][4], recs[1][4])
        self.assertEqual((recs[0][2], recs[1][2]), (1, -1))

    def test_draws_and_unfinished_games_are_not_rated(self):
        recs = rating.decisive_records([game(1, False, "random", "ai", "draw"),
                                        game(2, False, "random", "ai", "invalid")])
        self.assertEqual(recs, [])


class TestChecks(unittest.TestCase):
    def test_a_rock_paper_scissors_cycle_is_found_and_misfit(self):
        x, y = "llm:" + LLM, "llm:openrouter:deepseek/deepseek-v4.1-flash"
        games = simulate([("ai", x, 3000, 15), (x, y, 3000, 15), (y, "ai", 3000, 15)])
        rep = rating.rate([], resamples=0, games=games)
        self.assertEqual(len(rep["intransitivity"]["three_cycles"]), 1)
        self.assertEqual(rep["goodness_of_fit"]["n_flagged"], 3)

    def test_a_transitive_field_has_no_cycle(self):
        games = simulate([("ai", "random", 3000, 15), ("random", "floor", 3000, 15), ("ai", "floor", 3000, 15)])
        rep = rating.rate([], resamples=0, games=games)
        self.assertEqual(rep["intransitivity"]["three_cycles"], [])

    def test_chi_square_tail_matches_tables(self):
        self.assertAlmostEqual(rating.chi2_sf(3.841, 1), 0.05, places=3)
        self.assertAlmostEqual(rating.chi2_sf(18.307, 10), 0.05, places=3)
        self.assertAlmostEqual(rating.chi2_sf(1.0, 30), 1.0, places=6)


class TestConditionGuard(unittest.TestCase):
    def test_games_from_two_harness_epochs_are_refused(self):
        games = simulate([("random", "ai", -800, 3)])
        games[0]["harness_epoch"] = "harness-epoch-4"
        with self.assertRaises(rating.MixedConditionError):
            rating.rate([], resamples=0, games=games)
        rep = rating.rate([], resamples=0, games=games, allow_mixed=True)
        self.assertTrue(rep["mixed_allowed"])
        self.assertIsNone(rep["benchmark_version"])

    def test_one_player_under_two_settings_is_refused(self):
        with self.assertRaises(rating.MixedConditionError) as cm:
            rating.rate([FIX / "compare-one-tier", FIX / "compare-two-tier"], resamples=0)
        self.assertIn("one_tier", str(cm.exception))

    def test_games_against_two_forge_ai_profiles_are_refused(self):
        # Issue #381: the opponent's profile is the environment, so a rating never pools two. The empty stamp (the
        # compiled defaults) and a line from before the stamp are one opponent.
        self.assertIn("ai_profile_a", aggregate.CONDITION_FIELDS)
        self.assertIn("ai_profile_b", rating.ENV_FIELDS)
        games = simulate([("random", "ai", -800, 3)])
        rating.rate([], resamples=0, games=games)
        for g in games[:2]:
            g["ai_profile_b"] = ""
        rating.rate([], resamples=0, games=games)
        games[0]["ai_profile_b"] = "Reckless"
        with self.assertRaises(rating.MixedConditionError) as cm:
            rating.rate([], resamples=0, games=games)
        self.assertIn("ai_profile_b", str(cm.exception))
        self.assertTrue(rating.rate([], resamples=0, games=games, allow_mixed=True)["mixed_allowed"])

    def test_different_decks_do_not_count_as_different_conditions(self):
        # A panel has many decks by design: another deck (another name) with its own sha and plan pools.
        games = simulate([("random", "ai", -800, 3)])
        for g in games:
            g.update(_deck_a="burn", _deck_b="elves")
        games[0].update(_deck_a="mono-red", deck_sha="e" * 12, plan_a="go face")
        rating.rate([], resamples=0, games=games)

    def test_one_deck_name_under_two_deck_files_or_plans_is_refused(self):
        # Audit 14: an edited deck file under one name, or DECKLIST=0 against 1 / PLAN_SIDECAR (plan_a, plan_b),
        # pooled silently because the matchup keys on the deck names only (the manifest's, as load_games tags them).
        for field, other in (("deck_sha", "e" * 12), ("plan_a", "<your_deck>4 Lightning Bolt</your_deck>"),
                             ("plan_b", "advice")):
            games = simulate([("random", "ai", -800, 3)])
            for g in games:
                g.update(_deck_a="burn", _deck_b="elves")
            rating.rate([], resamples=0, games=games)
            games[0][field] = other
            with self.assertRaises(rating.MixedConditionError) as cm:
                rating.rate([], resamples=0, games=games)
            self.assertIn(field, str(cm.exception))
            self.assertIn("burn vs elves", str(cm.exception))
            self.assertTrue(rating.rate([], resamples=0, games=games, allow_mixed=True)["mixed_allowed"])

    def test_missing_and_empty_are_one_value_and_missing_is_named_against_a_real_one(self):
        # Review 14: a game line with no deck_sha beside a real one read "'' and ''", and plan_a None (an older line)
        # beside '' (no plan) was refused though both mean "no plan".
        games = simulate([("random", "ai", -800, 3)])
        for g in games:
            g.update(_deck_a="burn", _deck_b="elves", plan_a="")
        games[0]["plan_a"] = None
        self.assertEqual(rating.matchup_problems(games), [])
        games[1]["deck_sha"] = None
        games[2]["deck_sha"] = "e" * 12
        probs = rating.matchup_problems(games)
        self.assertEqual(len(probs), 1, probs)
        self.assertIn("deck_sha", probs[0])
        self.assertIn("missing", probs[0])
        self.assertNotIn("'' and ''", probs[0])

    def test_games_with_no_manifest_decks_say_the_matchup_check_was_skipped(self):
        games = simulate([("random", "ai", -800, 3)])
        for g in games:
            g.update(_deck_a=None, _deck_b=None, _dir="runs/x")
        err = io.StringIO()
        with contextlib.redirect_stderr(err):
            self.assertEqual(rating.matchup_problems(games), [])
        lines = [l for l in err.getvalue().splitlines() if l]
        self.assertEqual(len(lines), 1, lines)
        self.assertIn("matchup check skipped", lines[0])
        self.assertIn("runs/x", lines[0])
        self.assertIn("batch-manifest.json", lines[0])

    def test_a_game_with_a_decision_lost_to_a_dead_bridge_is_refused(self):
        # Issue #369: the seat's decisions were the harness's fallbacks, not the model's; no flag pools it.
        games = simulate([("llm:" + LLM, "ai", -200, 3)])
        games[0]["bridge_down_decisions_a"] = 5
        for allow in (False, True):
            with self.subTest(allow=allow), self.assertRaises(rating.InvalidGameError) as cm:
                rating.rate([], resamples=0, games=games, allow_mixed=allow)
            self.assertIn("dead model bridge", str(cm.exception))
        games[0]["bridge_down_decisions_a"] = 0
        rating.rate([], resamples=0, games=games)

    def test_a_game_with_a_decision_lost_to_the_context_limit_is_refused_under_its_own_name(self):
        games = simulate([("llm:" + LLM, "ai", -200, 3)])
        games[0]["context_limit_decisions_a"] = 1
        with self.assertRaises(rating.InvalidGameError) as cm:
            rating.rate([], resamples=0, games=games, allow_mixed=True)
        self.assertIn("context-limit", str(cm.exception))
        self.assertNotIn("dead model bridge", str(cm.exception))
        games[0]["context_limit_decisions_a"] = 0
        rating.rate([], resamples=0, games=games)

    def test_a_game_whose_log_failed_to_write_is_refused(self):
        # Issue #427: its log may be cut, so no flag pools it.
        games = simulate([("llm:" + LLM, "ai", -200, 3)])
        games[0]["eval_log_write_failed"] = True
        for allow in (False, True):
            with self.subTest(allow=allow), self.assertRaises(rating.InvalidGameError) as cm:
                rating.rate([], resamples=0, games=games, allow_mixed=allow)
            self.assertIn("failed to write", str(cm.exception))
        games[0]["eval_log_write_failed"] = False
        rating.rate([], resamples=0, games=games)

    def test_a_fake_model_sanity_arm_is_rated_and_refused_only_when_its_transport_failed(self):
        # Its empty replies are the model answering (count 0); a 402 from its loopback server is not.
        games = simulate([("llm:openrouter:fake/harness-model", "ai", -800, 3)])
        for g in games:
            g["bridge_down_decisions_a"], g["_fake_policy"] = 0, "empty"
        rating.rate([], resamples=0, games=games)
        games[0]["bridge_down_decisions_a"] = 2
        with self.assertRaises(rating.InvalidGameError):
            rating.rate([], resamples=0, games=games)

    def test_no_forge_ai_means_no_scale(self):
        with self.assertRaises(rating.MixedConditionError):
            rating.rate([], resamples=0, games=simulate([("random", "floor", 100, 3)]))


class TestRecordedGames(unittest.TestCase):
    def test_compare_baselines_and_deepseek_rate_in_the_expected_order(self):
        rep = rating.rate([FIX / "compare-baseline-floor", FIX / "compare-baseline-random",
                           FIX / "compare-two-tier"], resamples=100)
        p = rep["players"]
        ds = p["llm:openrouter:deepseek/deepseek-v4.1-flash"]
        self.assertEqual((ds["wins"], ds["decisive_games"]), (2, 6))
        self.assertTrue(p["floor"]["elo"] <= p["random"]["elo"] < ds["elo"] < 1500)
        self.assertTrue(rep["sanity"]["valid"])
        self.assertTrue(rep["benchmark_version"]["id"].startswith("bv1-"))

    def test_the_fake_model_arms_are_two_players_and_their_ports_do_not_split_them(self):
        smoke = FIX / "panel-smoke"
        rep = rating.rate([smoke / "burn__sanity-empty", smoke / "burn__sanity-garbage",
                           smoke / "burn__sanity-random", smoke / "burn__sanity-floor"], resamples=20)
        fakes = sorted(p for p in rep["players"] if "fake" in p)
        self.assertEqual(fakes, ["llm:openrouter:fake/harness-model[empty]",
                                 "llm:openrouter:fake/harness-model[garbage]"])
        a = game(1, False, "llm:x", "ai", "B", openrouter_base_url="http://127.0.0.1:41000/v1")
        b = dict(a, openrouter_base_url="http://127.0.0.1:52000/v1")
        c = dict(a, openrouter_base_url="https://openrouter.ai/api/v1")
        self.assertEqual(rating.player_condition(a, "a"), rating.player_condition(b, "a"))
        self.assertNotEqual(rating.player_condition(a, "a"), rating.player_condition(c, "a"))

    def test_compare_and_frontier_epochs_do_not_pool(self):
        with self.assertRaises(rating.MixedConditionError):
            rating.rate([FIX / "compare-baseline-floor", FIX / "frontier-opus"], resamples=0)


class TestMatchupTerm(unittest.TestCase):
    """logit P(A beats B) gains m(d_A, d_B): a favoured deck must not inflate its pilot's rating."""

    def cross(self, a, b, da, db, diff_logit, m, n, seed0, rng):
        out = []
        for i in range(n):
            for swap in (False, True):
                p = rating._sigmoid(diff_logit + m)
                out.append(game(seed0 + i, swap, a, b, "A" if rng.random() < p else "B", _deck_a=da, _deck_b=db))
        return out

    def test_a_pilot_on_the_favoured_deck_is_rated_on_its_play_not_its_deck(self):
        rng = random.Random(7)
        m_true, llm = 1.0, "llm:" + LLM
        # The controls: Forge AI against itself, burn against delver, pin the matchup down.
        games = self.cross("ai", "ai", "burn", "delver", 0.0, m_true, 400, 1, rng)
        # The pilot is exactly as strong as the AI but only ever plays the favoured deck.
        games += self.cross(llm, "ai", "burn", "delver", 0.0, m_true, 300, 5000, rng)
        rep = rating.rate([], resamples=0, games=games)
        self.assertIn("burn vs delver", rep["matchups"])
        self.assertAlmostEqual(rep["matchups"]["burn vs delver"]["logit"], m_true, delta=0.2)
        self.assertLess(abs(rep["players"][llm]["elo"] - 1500), 50, rep["players"][llm])
        # Without the deck information, the deck's edge lands in the pilot's rating.
        blind = rating.rate([], resamples=0, games=[dict(g, _deck_a=None, _deck_b=None) for g in games])
        self.assertEqual(blind["matchups"], {})
        self.assertGreater(blind["players"][llm]["elo"] - 1500, 100)

    def test_the_term_is_antisymmetric_and_absent_in_a_mirror(self):
        self.assertEqual(rating.matchup_of("burn", "delver"), (("burn", "delver"), 1))
        self.assertEqual(rating.matchup_of("delver", "burn"), (("burn", "delver"), -1))
        self.assertIsNone(rating.matchup_of("burn", "burn"))
        self.assertIsNone(rating.matchup_of(None, "burn"))

    def test_the_decks_come_from_the_run_directorys_manifest(self):
        import json
        import tempfile
        with tempfile.TemporaryDirectory() as d:
            self.assertEqual(rating.manifest_decks(d), (None, None))
            Path(d, "batch-manifest.json").write_text(json.dumps(
                {"condition": {"deck_a": "/x/eval/decks/burn.txt", "deck_b": "/x/eval/decks/ur-delver.txt"}}))
            self.assertEqual(rating.manifest_decks(d), ("burn", "ur-delver"))


class TestMatchGamesRefused(unittest.TestCase):
    """No match score family is frozen: a best-of-three match's games are refused, never rated as independent games,
    whatever --allow-mixed says."""

    def test_match_games_are_refused_with_a_plain_message(self):
        games = [game(s, w, "llm:m", "ai", "A", match="bo3", match_id="%d-%d" % (s, w), game_no=1)
                 for s in range(1, 5) for w in (False, True)]
        for mixed in (False, True):
            with self.assertRaises(rating.InvalidGameError) as cm:
                rating.rate([], resamples=0, games=games, allow_mixed=mixed)
            self.assertIn("best-of-three", str(cm.exception))
            self.assertIn("no match score is frozen", str(cm.exception))


class TestPodGamesRefused(unittest.TestCase):
    """A game of three or four seats (a pod, run_batch.py --players 3|4) has no two-player result: its A-versus-B
    outcome ignores seats C and D (who may have won), and its per-player settings check reads A and B only. It is
    refused, never rated as a game between A and B, whatever --allow-mixed says."""

    def test_pod_games_are_refused_with_a_plain_message(self):
        pod = [{"seat": "A", "name": "Identity-A", "controller": "llm"}, {"seat": "B", "name": "Identity-B", "controller": "ai"},
       {"seat": "C", "name": "Coven", "controller": "ai"}, {"seat": "D", "name": "Dregs", "controller": "ai"}]
        for players in (3, 4):
            games = [game(s, w, "llm:m", "ai", "A", n_players=players, players=pod[:players])
                     for s in range(1, 5) for w in (False, True)]
            for mixed in (False, True):
                with self.subTest(players=players, mixed=mixed), self.assertRaises(rating.InvalidGameError) as cm:
                    rating.rate([], resamples=0, games=games, allow_mixed=mixed)
                self.assertIn("%d players" % players, str(cm.exception))
                self.assertIn("two-player", str(cm.exception))

    def test_a_line_with_only_a_players_list_is_a_pod(self):
        g = game(1, False, "llm:m", "ai", "A", players=[{"seat": x} for x in "ABC"])
        self.assertEqual(len(rating.pod_problems([g])), 1)
        self.assertEqual(rating.pod_problems([game(1, False, "llm:m", "ai", "A", n_players=2)]), [])

    def test_the_rating_and_the_aggregate_agree_on_what_a_pod_is(self):
        """Review of 546b757d: two definitions disagreed on a line whose n_players says 2 beside three seats."""
        three = [{"seat": s, "name": "P" + s, "controller": "ai"} for s in "ABC"]
        g = game(1, False, "llm:m", "ai", "A", n_players=2, players=three)
        self.assertTrue(aggregate.is_pod(g))
        self.assertEqual(len(rating.pod_problems([g])), 1)


if __name__ == "__main__":
    unittest.main(verbosity=2)
