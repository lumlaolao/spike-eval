"""cost_report: token counts priced from the price file; the figures are ones recomputed by hand."""
import contextlib
import datetime
import io
import json
import os
import pathlib
import re
import tempfile
import unittest
import unittest.mock

import sys
sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))  # eval/
import evalpath  # noqa: E402,F401  (every eval script folder on sys.path)
import cost_report as cr
from match_fixture import write_match

OR = "openrouter:deepseek/deepseek-v4.1-flash"
PRICES = {"deepseek/deepseek-v4.1-flash": {"prompt": 0.0000000441, "completion": 0.000000765, "checked": "2026-10-13"}}


def write(d, name, rows):
    with open(os.path.join(d, name), "w") as f:
        for r in rows:
            f.write(json.dumps(r) + "\n")


class LocalModelTest(unittest.TestCase):
    """A model the operator serves (openrouter:local/<name>) bills nobody and plays only against a loopback endpoint."""

    LOCAL = "openrouter:local/mine"

    def test_it_is_priced_at_nothing_without_a_row(self):
        self.assertEqual(cr.usd_of(cr.price_of({}, self.LOCAL), 10 ** 6, 10 ** 6, 5), 0)
        self.assertIsNone(cr.price_of({}, "openrouter:acme/mine"))
        with tempfile.TemporaryDirectory() as d:
            write(d, "game-1.jsonl", [{"t": "context_call", "tier": "smart", "prompt_tokens": 9, "completion_tokens": 9},
                                      {"t": "game", "smart_a": self.LOCAL, "fast_a": self.LOCAL}])
            r = cr.report_dir(d, {})
        self.assertEqual((r["usd"], list(r["unpriced"]), sorted(r["models"])), (0, [], ["local/mine"]))

    def test_it_is_refused_off_this_machine_and_beside_a_providers_model(self):
        here = "http://127.0.0.1:8000/v1"
        self.assertIsNone(cr.local_model_problem([self.LOCAL, None, "floor"], here))
        self.assertIsNone(cr.local_model_problem([OR], ""))
        for url in ("", None, "https://openrouter.ai/api/v1", "http://127.0.0.1.evil.com/v1"):
            self.assertIn("OPENROUTER_BASE_URL", cr.local_model_problem([self.LOCAL], url))
        self.assertIn(OR, cr.local_model_problem([self.LOCAL, OR], here))


class CostReportTest(unittest.TestCase):
    def test_context_calls_are_priced_and_decision_rows_are_not_added_on_top(self):
        with tempfile.TemporaryDirectory() as d:
            write(d, "game-1.jsonl", [
                {"t": "context_call", "tier": "smart", "prompt_tokens": 1000000, "completion_tokens": 100000},
                {"t": "context_call", "tier": "fast", "prompt_tokens": 1000000, "completion_tokens": 0},
                {"t": "decision", "tier": "smart", "prompt_tokens": 999999, "completion_tokens": 999999},   # same call again
                {"t": "game", "smart_a": OR, "fast_a": OR}])
            r = cr.report_dir(d, PRICES)
        self.assertEqual((r["games"], r["calls"], r["prompt_tokens"], r["completion_tokens"]), (1, 2, 2000000, 100000))
        self.assertAlmostEqual(r["usd"], 2 * 0.0441 + 0.0765, places=6)

    def test_a_call_past_a_long_context_threshold_makes_the_cost_a_lower_bound(self):
        # The table keeps one rate; a provider may bill more per token past a prompt size (`long_context_over`).
        # A call past it is under-priced: the report says so on its own line and never prints the total as exact.
        lc = {"deepseek/deepseek-v4.1-flash": dict(PRICES["deepseek/deepseek-v4.1-flash"], long_context_over=500000)}
        rows = [{"t": "context_call", "tier": "smart", "prompt_tokens": 600000, "completion_tokens": 10},
                {"t": "context_call", "tier": "smart", "prompt_tokens": 1000, "completion_tokens": 10},
                {"t": "game", "smart_a": OR, "fast_a": OR}]
        with tempfile.TemporaryDirectory() as d:
            write(d, "game-1.jsonl", rows)
            r = cr.report_dir(d, lc)
            plain = cr.report_dir(d, PRICES)
        self.assertEqual(r.get("long_context_calls"), {"deepseek/deepseek-v4.1-flash": 1})
        self.assertAlmostEqual(r["usd"], plain["usd"], places=9)
        text = cr.fmt(r)
        self.assertIn("-> at least $", text)
        self.assertIn("\n    1 call(s) to deepseek/deepseek-v4.1-flash passed its long-context threshold (500000 "
                      "prompt tokens), priced at the list rate: the cost is a lower bound", text)
        self.assertNotIn("at least", cr.fmt(plain))
        self.assertNotIn("long-context", cr.fmt(plain))
        # The budget guard prices with the same function: it warns rather than read an under-priced call as spent.
        import run_batch
        with tempfile.TemporaryDirectory() as d:
            write(d, "game-1.jsonl", rows)
            err = io.StringIO()
            with contextlib.redirect_stderr(err):
                run_batch._USD_CACHE.clear()
                usd, _ = run_batch._dir_cost(pathlib.Path(d), cr.budget_prices(lc))
        self.assertAlmostEqual(usd, plain["usd"], places=9)
        self.assertIn("long-context", err.getvalue())
        self.assertIn("lower bound", err.getvalue())

    def test_the_recorded_long_context_thresholds_are_on_their_models(self):
        # prices.json's comment records three thresholds (OpenRouter pricing.overrides, 2026-10-24); each entry
        # carries its own, and no rate is invented for them.
        prices = cr.load_prices()
        self.assertEqual(prices["openai/gpt-6-luna"].get("long_context_over"), 272000)
        self.assertEqual(prices["anthropic/claude-haiku-5.5"].get("long_context_over"), 100000)
        self.assertEqual(prices["x-ai/grok-4.7"].get("long_context_over"), 200000)

    def test_cached_and_cache_written_prompt_tokens_are_priced_at_their_own_rates(self):
        p = {"prompt": 1.0, "completion": 10.0, "input_cache_read": 0.1, "input_cache_write": 1.25}
        # 1000 prompt tokens: 800 read from cache, 100 written to it, 100 at the full rate; 10 completion.
        self.assertAlmostEqual(cr.usd_of(p, 1000, 10, 800, 100), 100 * 1.0 + 800 * 0.1 + 100 * 1.25 + 10 * 10.0)
        # No cache rates in the price file: every prompt token at the full rate, as before.
        self.assertAlmostEqual(cr.usd_of({"prompt": 1.0, "completion": 10.0}, 1000, 10, 800, 100), 1000 + 100)
        with tempfile.TemporaryDirectory() as d:
            write(d, "game-1.jsonl", [
                {"t": "context_call", "tier": "smart", "prompt_tokens": 1000, "completion_tokens": 10, "cached_tokens": 800,
                 "cache_write_tokens": 100},
                {"t": "context_call", "tier": "smart", "prompt_tokens": 1000, "completion_tokens": 10},   # a row from before
                {"t": "game", "smart_a": "openrouter:x/y", "fast_a": "openrouter:x/y"}])
            r = cr.report_dir(d, {"x/y": dict(p, checked="t")})
        self.assertEqual(r["cached_tokens"], 800)
        self.assertAlmostEqual(r["usd"], (100 + 80 + 125 + 100) + (1000 + 100))
        self.assertIn("40% of prompt tokens read from cache", cr.fmt(r))

    def test_a_game_without_tool_rounds_is_priced_from_its_decisions(self):
        with tempfile.TemporaryDirectory() as d:
            write(d, "game-1.jsonl", [
                {"t": "decision", "tier": "smart", "prompt_tokens": 2000, "completion_tokens": 100},
                {"t": "decision", "tier": "auto", "prompt_tokens": None, "completion_tokens": None},     # no model call
                {"t": "game", "smart_a": OR, "fast_a": OR}])
            r = cr.report_dir(d, PRICES)
        self.assertEqual(r["calls"], 1)
        self.assertAlmostEqual(r["usd"], 2000 * 0.0000000441 + 100 * 0.000000765, places=9)

    def test_a_killed_game_is_still_billed_and_counted_as_unfinished(self):
        with tempfile.TemporaryDirectory() as d:
            write(d, "game-1.jsonl", [{"t": "context_call", "tier": "smart", "prompt_tokens": 1000000, "completion_tokens": 0}])
            write(d, "batch-manifest.json", [{"condition": {"smart_a": OR, "fast_a": OR}}])
            r = cr.report_dir(d, PRICES)
        self.assertEqual((r["games"], r["unfinished"]), (0, 1))
        self.assertAlmostEqual(r["usd"], 0.0441, places=6)
        self.assertIn("1 unfinished", cr.fmt(dict(r, dir=d)))

    def test_a_model_row_with_no_usage_is_counted_and_the_cost_called_a_lower_bound(self):
        # Audit 11 item 8: a smart/fast row with no token fields priced as $0 with no word.
        with tempfile.TemporaryDirectory() as d:
            write(d, "game-1.jsonl", [
                {"t": "decision", "tier": "smart", "prompt_tokens": 2000, "completion_tokens": 100},
                {"t": "decision", "tier": "fast"},                                                # no usage recorded
                {"t": "game", "smart_a": OR, "fast_a": OR}])
            write(d, "game-2.jsonl", [
                {"t": "decision", "tier": "smart", "prompt_tokens": 2000, "completion_tokens": 100},
                {"t": "game", "smart_a": OR, "fast_a": OR}])
            r = cr.report_dir(d, PRICES)
        self.assertEqual((r["missing_usage_rows"], r["games_missing_usage"]), (1, 1))
        self.assertAlmostEqual(r["missing_usage_allowance_usd"], cr.MISSING_USAGE_GAME_USD)
        self.assertIn("1 rows had no usage: cost is a lower bound", cr.fmt(dict(r, dir=d)))

    def test_a_priced_row_with_minus_one_usage_is_flagged_and_a_free_lane_row_is_not(self):
        # The harness writes -1 when usage is absent (PlayerControllerLLM's context_call row, OpenRouterBridge), never
        # a missing key: max(0, -1) priced such a row at $0 with missing_usage_rows 0.
        fake = "openrouter:fake/harness-model"
        prices = dict(PRICES, **{"fake/harness-model": {"prompt": 0.0, "completion": 0.0, "checked": "2026-10-13"}})
        no_usage = {"t": "context_call", "seat": "A", "tier": "smart", "prompt_tokens": -1, "completion_tokens": -1}
        real = {"t": "context_call", "seat": "A", "tier": "smart", "prompt_tokens": 2000, "completion_tokens": 100}
        with tempfile.TemporaryDirectory() as d:
            write(d, "game-1.jsonl", [no_usage, real, {"t": "game", "deck_a": "A", "smart_a": OR, "fast_a": OR}])
            r = cr.report_dir(d, prices)
        self.assertEqual((r["missing_usage_rows"], r["games_missing_usage"]), (1, 1))
        self.assertAlmostEqual(r["missing_usage_allowance_usd"], cr.MISSING_USAGE_GAME_USD)
        self.assertAlmostEqual(r["usd"], 2000 * 0.0000000441 + 100 * 0.000000765, places=9)
        for spec in (fake, "script:line.txt", "claude-cli:opus"):        # lanes with no token price
            with tempfile.TemporaryDirectory() as d:
                write(d, "game-1.jsonl", [no_usage, {"t": "game", "deck_a": "A", "smart_a": spec, "fast_a": spec}])
                r = cr.report_dir(d, prices)
            self.assertEqual((r["missing_usage_rows"], r["missing_usage_allowance_usd"]), (0, 0.0), spec)

    def test_only_game_files_count_as_unfinished(self):
        # An empty fake_requests.jsonl (the loopback server's log) counted as an unfinished game, raising `started`.
        with tempfile.TemporaryDirectory() as d:
            open(os.path.join(d, "fake_requests.jsonl"), "w").close()
            write(d, "notes.jsonl", [{"t": "context_call", "tier": "smart", "prompt_tokens": 5, "completion_tokens": 5}])
            write(d, "game-2.jsonl", [{"t": "game", "smart_a": OR, "fast_a": OR}])
            open(os.path.join(d, "unfinished-swap0-game-3-111.jsonl"), "w").close()   # run_batch's crashed/ name
            r = cr.report_dir(d, PRICES)
        self.assertEqual((r["games"], r["unfinished"]), (1, 1))

    def test_an_empty_game_file_is_counted_as_unfinished(self):
        # Audit 11 item 8: a game file with no rows (a JVM killed before its first write) was in no count.
        with tempfile.TemporaryDirectory() as d:
            open(os.path.join(d, "game-1.jsonl"), "w").close()
            write(d, "game-2.jsonl", [{"t": "game", "smart_a": OR, "fast_a": OR}])
            r = cr.report_dir(d, PRICES)
        self.assertEqual((r["games"], r["unfinished"]), (1, 1))

    def test_a_model_with_no_price_is_named_not_priced_at_zero_silently(self):
        with tempfile.TemporaryDirectory() as d:
            write(d, "game-1.jsonl", [{"t": "context_call", "tier": "smart", "prompt_tokens": 10, "completion_tokens": 10},
                                      {"t": "game", "smart_a": "openrouter:acme/unknown", "fast_a": "haiku"}])
            r = cr.report_dir(d, PRICES)
        self.assertEqual(r["unpriced"], {"acme/unknown"})
        self.assertIn("NOT PRICED: acme/unknown", cr.fmt(dict(r, dir=d)))
        self.assertIsNone(cr.model_id("haiku"))

    def test_a_price_older_than_thirty_days_is_named_with_its_age(self):
        # The budget guard trusts the table; a rise since the last check under-counts in silence. Free is $0 at the
        # list rate and at the bound; an impossible date is no date.
        prices = {"a/old": {"prompt": 1e-6, "completion": 1e-6, "checked": "2026-10-24",
                            "max_note": "the dearest of 3 endpoints, 2026-10-10"},
                  "a/new": {"prompt": 1e-6, "completion": 1e-6, "checked": "2026-11-01"},
                  "a/undated": {"prompt": 1e-6, "completion": 1e-6},
                  "fake/free": {"prompt": 0, "completion": 0, "checked": "2020-01-01"},
                  "a/free-list-dear-bound": {"prompt": 0, "completion": 0, "checked": "2026-09-01",
                                             "max": {"prompt": 1e-6, "completion": 1e-6}},
                  "a/bad-date": {"prompt": 1e-6, "completion": 1e-6, "checked": "2026-13-45"},
                  "a/bound-dated-only": {"prompt": 1e-6, "completion": 1e-6, "max_note": "dearest, 2026-11-12"}}
        stale = cr.stale_prices(prices, ["a/old", "a/new", "a/undated", "fake/free", "a/unpriced",
                                         "a/free-list-dear-bound", "a/bad-date", "a/bound-dated-only"],
                                today=datetime.date(2026, 11, 13))
        self.assertEqual(stale, [("a/bad-date", "no date", None), ("a/bound-dated-only", "no date", None),
                                 ("a/free-list-dear-bound", "2026-09-01", 73), ("a/old", "2026-10-10", 34),
                                 ("a/undated", "no date", None)])
        self.assertIn("a/old (checked 2026-10-10, 34 days ago)", cr.stale_warning(stale))
        self.assertIsNone(cr.stale_warning([]))

    def test_the_report_prints_the_stale_price_warning(self):
        with tempfile.TemporaryDirectory() as d:
            write(d, "game-1.jsonl", [{"t": "context_call", "tier": "smart", "prompt_tokens": 10, "completion_tokens": 10},
                                      {"t": "game", "smart_a": OR, "fast_a": OR}])
            out = io.StringIO()
            with unittest.mock.patch.object(cr, "load_prices", return_value=PRICES), contextlib.redirect_stdout(out):
                cr.main([d])
        self.assertIn("WARNING: price older than 30 days", out.getvalue())   # PRICES was checked 2026-10-13
        with tempfile.TemporaryDirectory() as d:
            write(d, "game-1.jsonl", [{"t": "context_call", "tier": "smart", "prompt_tokens": 10, "completion_tokens": 10},
                                      {"t": "game", "smart_a": OR, "fast_a": OR}])
            out = io.StringIO()
            with unittest.mock.patch.object(cr, "load_prices", return_value=PRICES), contextlib.redirect_stdout(out):
                cr.main([d, "--json"])
        self.assertEqual(json.loads(out.getvalue())[0]["stale"], ["deepseek/deepseek-v4.1-flash"])

    def test_each_seat_is_priced_by_its_own_model(self):
        # Each call is priced by its own seat's model: two different models first, then a killed game
        # where only B is a model.
        dear = "openrouter:acme/dear"
        prices = dict(PRICES, **{"acme/dear": {"prompt": 0.000001, "completion": 0.000002, "checked": "2026-10-14"}})
        with tempfile.TemporaryDirectory() as d:
            write(d, "game-1.jsonl", [
                {"t": "context_call", "seat": "Burn", "tier": "smart", "prompt_tokens": 1000000, "completion_tokens": 0},
                {"t": "context_call", "seat": "Delver", "tier": "fast", "prompt_tokens": 0, "completion_tokens": 1000},
                {"t": "game", "deck_a": "Delver", "deck_b": "Burn", "controller_a": "llm", "controller_b": "llm",
                 "smart_a": dear, "fast_a": dear, "smart_b": OR, "fast_b": OR}])
            r = cr.report_dir(d, prices)
            self.assertAlmostEqual(r["usd"], 0.0441 + 1000 * 0.000002, places=9)
            self.assertEqual(r["models"], {"acme/dear", "deepseek/deepseek-v4.1-flash"})
            # A killed game names its seats through the manifest.
            write(d, "game-1.jsonl", [{"t": "context_call", "seat": "Burn", "tier": "smart",
                                       "prompt_tokens": 1000000, "completion_tokens": 0}])
            write(d, "batch-manifest.json", [{"condition": {"name_a": "Delver", "name_b": "Burn",
                                                            "smart_a": "ai", "smart_b": OR}}])
            self.assertAlmostEqual(cr.report_dir(d, prices)["usd"], 0.0441, places=9)
            # Both identities under one name (an exploratory batch allows it): the dearer spec, never $0.
            write(d, "batch-manifest.json", [{"condition": {"name_a": "Burn", "name_b": "Burn",
                                                            "smart_a": "ai", "smart_b": OR}}])
            self.assertAlmostEqual(cr.report_dir(d, prices)["usd"], 0.0441, places=9)
            write(d, "batch-manifest.json", [{"condition": {"name_a": "Burn", "name_b": "Burn",
                                                            "smart_a": dear, "smart_b": OR}}])
            self.assertAlmostEqual(cr.report_dir(d, prices)["usd"], 1.0, places=9)

    def test_a_pod_seat_c_is_priced_by_its_own_model(self):
        dear = "openrouter:acme/dear"
        prices = dict(PRICES, **{"acme/dear": {"prompt": 0.000001, "completion": 0.000002, "checked": "2026-10-14"}})
        with tempfile.TemporaryDirectory() as d:
            write(d, "game-1.jsonl", [
                {"t": "context_call", "seat": "Third", "tier": "smart", "prompt_tokens": 1000000, "completion_tokens": 0},
                {"t": "context_call", "seat": "Seat", "tier": "smart", "prompt_tokens": 1000000, "completion_tokens": 0},
                {"t": "game", "deck_a": "Seat", "deck_b": "Rival", "controller_a": "llm", "controller_b": "ai",
                 "smart_a": OR, "fast_a": OR, "smart_b": "none", "fast_b": "none", "n_players": 3,
                 "players": [{"seat": "A", "name": "Seat"}, {"seat": "B", "name": "Rival"},
                             {"seat": "C", "name": "Third", "controller": "llm", "smart": dear, "fast": dear}]}])
            r = cr.report_dir(d, prices)
            self.assertAlmostEqual(r["usd"], 0.0441 + 1.0, places=9)
            self.assertEqual(r["models"], {"acme/dear", "deepseek/deepseek-v4.1-flash"})
            self.assertEqual(cr.call_specs(json.loads(open(os.path.join(d, "game-1.jsonl")).readlines()[-1]),
                                           "Third", "smart"), [dear])
            # A killed pod game names seat C's models through the manifest's seats_cd.
            write(d, "game-1.jsonl", [{"t": "context_call", "seat": "Third", "tier": "smart",
                                       "prompt_tokens": 1000000, "completion_tokens": 0}])
            write(d, "batch-manifest.json", [{"condition": {"name_a": "Seat", "name_b": "Rival", "smart_a": OR,
                                                            "seats_cd": {"c": {"name": "Third", "smart": dear}}}}])
            self.assertAlmostEqual(cr.report_dir(d, prices)["usd"], 1.0, places=9)

    def test_the_price_file_has_the_authorised_model(self):
        p = cr.load_prices()["deepseek/deepseek-v4.1-flash"]
        self.assertTrue(0 < p["prompt"] < p["completion"] < 0.001)
        self.assertRegex(p["checked"], r"^\d{4}-\d\d-\d\d$")

    def test_a_decision_model_spec_is_priced_by_its_slug(self):
        # A jev: seat (DecisionsBridge) bills input tokens only; its rows carry them as prompt_tokens. The tutorial's
        # recorded call, 476 input tokens, cost $0.000019992 by the provider's own usage.cost.
        spec = "jev:typesafe/jev-1.14"
        self.assertEqual(cr.model_id(spec), "typesafe/jev-1.14")
        p = cr.load_prices()["typesafe/jev-1.14"]
        self.assertEqual((p["prompt"], p["completion"], p["checked"]), (0.000000042, 0, "2026-10-24"))
        with tempfile.TemporaryDirectory() as d:
            write(d, "game-1.jsonl", [{"t": "context_call", "tier": "smart", "prompt_tokens": 476, "completion_tokens": 70}])
            write(d, "batch-manifest.json", [{"condition": {"smart_a": spec, "fast_a": spec}}])
            r = cr.report_dir(d, cr.load_prices())
        self.assertAlmostEqual(r["usd"], 0.000019992, places=12)
        self.assertEqual((r["models"], r["unpriced"]), ({"typesafe/jev-1.14"}, set()))

    def test_the_decision_model_prefix_is_the_bridges_own(self):
        # run_batch.py refuses lookups and text answers for a seat cost_report calls a decision model; a prefix that
        # drifted from DecisionsBridge.PREFIX would let such a seat launch and be refused only inside the JVM.
        java = os.path.join(str(evalpath.REPO), "forge-overlay", "forge-gui-desktop",
                            "src", "main", "java", "forge", "spike", "DecisionsBridge.java")
        with open(java, encoding="utf-8") as f:
            m = re.search(r'static final String PREFIX = "([^"]*)";', f.read())
        self.assertIsNotNone(m, "DecisionsBridge.PREFIX not found")
        self.assertEqual(cr.DECISIONS_PREFIX, m.group(1))

    def test_a_claude_cli_seat_is_priced_at_the_cost_the_cli_reported(self):
        # ClaudeCliBridge writes the CLI's total_cost_usd (its side call to another model included) as each row's
        # cost_usd; the tokens are not priced, and the budget's dearest-endpoint prices change nothing.
        spec = "claude-cli:claude-opus-5-5"
        self.assertTrue(cr.is_cli(spec) and cr.lane_of(spec) and cr.lane_of("jev:typesafe/jev-1.14"))
        self.assertFalse(cr.lane_of(OR) or cr.lane_of("claude-opus-5-5"))
        with tempfile.TemporaryDirectory() as d:
            write(d, "game-1.jsonl", [
                {"t": "context_call", "tier": "smart", "prompt_tokens": 3512, "completion_tokens": 140, "cost_usd": 0.0123},
                {"t": "context_call", "tier": "smart", "prompt_tokens": 3600, "completion_tokens": 90, "cost_usd": 0.0101},
                {"t": "context_call", "tier": "smart", "prompt_tokens": -1, "completion_tokens": -1},   # killed at its deadline
                {"t": "decision", "tier": "smart", "prompt_tokens": 3600, "completion_tokens": 90},
                {"t": "game", "smart_a": spec, "fast_a": spec}])
            for prices in (cr.load_prices(), cr.budget_prices(cr.load_prices())):
                r = cr.report_dir(d, prices)
                self.assertAlmostEqual(r["usd"], 0.0224, places=12)
                self.assertEqual((r["models"], r["unpriced"], r["checked"]), ({spec}, set(), {"CLI-reported"}))

    def test_a_name_shared_by_a_claude_cli_seat_and_a_token_priced_seat_adds_both_seats_spend(self):
        # Both identities named "Burn": one on the CLI, one on openrouter. The CLI's rows carry its reported cost
        # ($1.00); the other seat's rows carry none and are priced from their tokens (30000 at $1 per million, $0.03).
        spec = "claude-cli:claude-opus-5-5"
        prices = {"deepseek/deepseek-v4.1-flash": {"prompt": 1e-06, "completion": 0, "checked": "2026-10-24"}}
        with tempfile.TemporaryDirectory() as d:
            write(d, "game-1.jsonl", [
                {"t": "context_call", "seat": "Burn", "tier": "smart", "prompt_tokens": 5000, "completion_tokens": 900,
                 "cost_usd": 1.00},
                {"t": "context_call", "seat": "Burn", "tier": "smart", "prompt_tokens": 30000, "completion_tokens": 0},
                {"t": "game", "deck_a": "Burn", "deck_b": "Burn", "smart_a": spec, "fast_a": spec, "smart_b": OR, "fast_b": OR}])
            self.assertAlmostEqual(cr.report_dir(d, prices)["usd"], 1.03, places=9)

    def test_the_opt_in_names_the_lane_and_its_purpose(self):
        spec = "claude-cli:claude-opus-5-5"
        msg = cr.cli_opt_in_refusal([spec, None], {})
        self.assertIn("CLAUDE_CLI_SEAT=1", msg)
        self.assertIn("local development", msg)
        self.assertIsNone(cr.cli_opt_in_refusal([spec], {"CLAUDE_CLI_SEAT": "1"}))
        self.assertIsNone(cr.cli_opt_in_refusal([OR, "jev:typesafe/jev-1.14"], {}))
        self.assertEqual(cr.lane_of(spec), "claude-cli:")
        # The bare-name text lane is retired (owner, 2026-10-25): refused whatever the opt-in, saying what to use instead.
        for env in ({}, {"CLAUDE_CLI_SEAT": "1"}):
            msg = cr.cli_opt_in_refusal(["opus"], env)
            self.assertIn("retired", msg)
            self.assertIn("claude-cli:<model>", msg)
            self.assertIn("CLAUDE_CLI_SEAT=1", msg)
        self.assertTrue(cr.is_bare("opus") and cr.is_bare("claude-opus-5-5"))
        self.assertFalse(cr.is_bare(spec) or cr.is_bare(OR) or cr.is_bare("greedy:") or cr.is_bare(None))
        # A recorded game from before the retirement still reads as the Claude CLI's (panel_score refuses it).
        self.assertTrue(cr.is_cli_lane("opus") and cr.is_cli_lane("claude-opus-5-5") and cr.is_cli_lane(spec))
        self.assertFalse(cr.is_cli_lane(OR) or cr.is_cli_lane("jev:typesafe/jev-1.14") or cr.is_cli_lane(None))
        # Any other spec naming a "cli:" lane is a typo, refused before anything runs.
        for typo in ("Claude-CLI:opus", "cli:opus", "claude_cli:opus"):
            self.assertIn("claude-cli:", cr.cli_opt_in_refusal([typo], {"CLAUDE_CLI_SEAT": "1"}) or "")
        # The CLI-only flags: refused for a batch without a CLI seat, and a thinking budget must be positive.
        self.assertIsNone(cr.cli_flag_refusal([spec], "high", 16000))
        self.assertIn("--claude-cli-effort", cr.cli_flag_refusal([OR], "high", None))
        self.assertIn("--claude-cli-thinking-tokens", cr.cli_flag_refusal([OR], None, 16000))
        self.assertIn("positive", cr.cli_flag_refusal([spec], None, 0))
        self.assertEqual(cr.lane_of("jev:typesafe/jev-1.14"), "jev:")
        self.assertIsNone(cr.lane_of(OR))

    def test_the_spec_prefixes_are_the_factorys_own(self):
        # Every prefix the JVM factory routes (LLMBridgeFactory.ROUTED_PREFIXES), resolved through each class's PREFIX:
        # a spec with none of them was the retired bare lane, on both sides.
        spike = os.path.join(str(evalpath.REPO), "forge-overlay", "forge-gui-desktop",
                             "src", "main", "java", "forge", "spike")

        def read(name):
            with open(os.path.join(spike, name), encoding="utf-8") as f:
                return f.read()
        arr = re.search(r"static final String\[\] ROUTED_PREFIXES = \{([^}]*)\}", read("LLMBridgeFactory.java"))
        self.assertIsNotNone(arr, "LLMBridgeFactory.ROUTED_PREFIXES not found")
        java = set()
        for item in (x.strip() for x in arr.group(1).split(",")):
            if item.startswith('"'):
                java.add(item.strip('"'))
            else:
                cls = item.split(".")[0]
                m = re.search(r'static final String PREFIX = "([^"]*)";', read(cls + ".java"))
                java.add(m.group(1))
        self.assertEqual(set(cr.KNOWN_PREFIXES), java)

    def test_the_claude_cli_prefix_is_the_bridges_own(self):
        java = os.path.join(str(evalpath.REPO), "forge-overlay", "forge-gui-desktop",
                            "src", "main", "java", "forge", "spike", "ClaudeCliBridge.java")
        with open(java, encoding="utf-8") as f:
            m = re.search(r'static final String PREFIX = "([^"]*)";', f.read())
        self.assertIsNotNone(m, "ClaudeCliBridge.PREFIX not found")
        self.assertEqual(cr.CLI_PREFIX, m.group(1))
        self.assertIn('static final String OPT_IN = "%s";' % cr.CLI_OPT_IN, open(java, encoding="utf-8").read())

    def test_a_budget_is_checked_at_the_dearest_endpoint_and_a_report_at_the_list_price(self):
        # Latency routing may land on a priority tier: gpt-6.1-sol's "ultrafast" endpoint lists 6x its list price
        # (OpenRouter /models/.../endpoints, 2026-10-24), so a budget priced at the list rate could be overrun 6x.
        prices = {"m/x": {"prompt": 1e-06, "completion": 2e-06, "checked": "2026-10-24",
                          "max": {"prompt": 6e-06, "completion": 1.2e-05}}}
        with tempfile.TemporaryDirectory() as d:
            write(d, "game-1-0.jsonl", [
                {"t": "context_call", "tier": "smart", "prompt_tokens": 1000, "completion_tokens": 100},
                {"t": "game", "smart_a": "openrouter:m/x", "fast_a": "openrouter:m/x"}])
            listed = cr.report_dir(d, prices)["usd"]
            bound = cr.report_dir(d, cr.budget_prices(prices))["usd"]
        self.assertAlmostEqual(listed, 1000 * 1e-06 + 100 * 2e-06)
        self.assertAlmostEqual(bound, 1000 * 6e-06 + 100 * 1.2e-05)
        self.assertEqual(cr.budget_prices({"m/y": {"prompt": 1.0, "completion": 2.0}})["m/y"]["prompt"], 1.0,
                         "an entry with no max is its own bound")

    def test_every_paid_price_states_its_bound_and_the_bound_covers_every_listed_rate(self):
        # A budget is checked at `max`; a model with no `max` must say why (`max_note`: one endpoint), and a `max`
        # that leaves out a rate the entry lists (cache writes) would check that rate at the list price. A rate the
        # entry does not list falls back to the prompt rate, so `max` holds it only where an endpoint charges more.
        for mid, p in cr.load_prices().items():
            if mid.startswith("fake/"):
                continue
            self.assertTrue("max" in p or "max_note" in p, mid)
            bound = p.get("max") or {}
            for k in ("prompt", "completion", "input_cache_read", "input_cache_write"):
                if k in p and bound:
                    self.assertIn(k, bound, (mid, k))
                if k in bound:
                    self.assertGreaterEqual(bound[k], p.get(k, 0), (mid, k))
                if k in bound and k not in p:
                    # The list price bills this rate at the prompt rate; a bound below it would lower the check.
                    self.assertGreaterEqual(bound[k], bound["prompt"], (mid, k))


# A fixture game of seat "Seat" (model A) against Forge's AI, priced at P: round kinds, a plan-only round, a pass with
# a yield, a stall that was retried, a call that answered nothing, and a window the yield skipped.
P = {"x/y": {"prompt": 1.0, "completion": 10.0, "input_cache_read": 0.1, "input_cache_write": 1.25, "checked": "t"}}
GAME = {"t": "game", "smart_a": "openrouter:x/y", "fast_a": "openrouter:x/y", "deck_a": "Seat", "deck_b": "AI",
        "turns": 4, "winner": "A"}


def call(reply, pin=100, pout=10, ms=1000, **kw):
    return dict({"t": "context_call", "seat": "Seat", "tier": "smart", "turn": 2, "prompt_tokens": pin,
                 "completion_tokens": pout, "elapsed_ms": ms, "raw_reply": reply}, **kw)


SPLIT_ROWS = [
    call('TOOL CALL simulate {"option": 1}', pin=1000, cached_tokens=800, cache_write_tokens=100, round=0),
    call('TOOL CALL set_plan {"goal": "g"}', round=1),
    call('TOOL CALL answer {"option": 2, "yield": "end-of-turn"}', round=2),
    {"t": "decision", "seat": "Seat", "type": "play", "tier": "smart", "choice": -1, "options": ["PLAY LAND X", "PASS"],
     "raw_reply": "CHOICE: 2\nYIELD: end-of-turn", "retry_ms": 0, "attempts": 3},
    {"t": "window", "seat": "Seat", "reason": "yield:end-of-turn"},
    {"t": "decision", "seat": "AI", "type": "blockers", "tier": "auto"},          # Forge's AI: no call
    call('TOOL CALL answer {"attackers": []}', ms=70000, round=0),
    {"t": "decision", "seat": "Seat", "type": "attackers", "tier": "smart", "choice": 0, "options": "[]",
     "raw_reply": "PICKS:", "retry_ms": 9000, "attempts": 2},
    call(None, ms=500, round=0),                                                 # the game ended under it
    GAME]


class DecisionSplitTest(unittest.TestCase):
    def split(self, rows, **kw):
        with tempfile.TemporaryDirectory() as d:
            write(d, "game-1-1.jsonl", rows)
            return cr.decision_split(d, P, **kw)

    def test_the_bill_is_split_into_its_four_parts_and_the_parts_add_up_to_the_total(self):
        p = P["x/y"]
        parts = cr.usd_parts(p, 1000, 10, 800, 100)
        self.assertEqual(parts, {"uncached": 100.0, "cache_read": 80.0, "cache_write": 125.0, "output": 100.0})
        with tempfile.TemporaryDirectory() as d:
            write(d, "game-1-1.jsonl", SPLIT_ROWS)
            r = cr.report_dir(d, P)
        self.assertEqual(r["cache_write_tokens"], 100)
        self.assertAlmostEqual(sum(r["usd_parts"].values()), r["usd"])
        # 1000 + 4 x 100 prompt tokens, 50 out; the first call 100/800/100, the others 400 at the full rate.
        self.assertAlmostEqual(r["usd_parts"]["uncached"], 100 + 400)
        self.assertAlmostEqual(r["usd_parts"]["output"], 50 * 10.0)
        line = cr.fmt(dict(r, dir=d))
        self.assertIn("uncached input $500.0000, cached input read $80.0000, cache write $125.0000, "
                      "output/reasoning $500.0000", line)
        self.assertIn("input tokens: 57.1% cached, 7.1% cache write", line)
        t = cr.summed([r, r])
        self.assertAlmostEqual(t["usd_parts"]["cache_read"], 160.0)
        self.assertEqual(t["cached_tokens"], 1600)

    def test_calls_tokens_dollars_and_seconds_go_to_the_decision_they_answered(self):
        r = self.split(SPLIT_ROWS)
        play, att, none = r["by_type"]["play"], r["by_type"]["attackers"], r["by_type"]["(answered nothing)"]
        self.assertEqual((play["decisions"], play["calls"], play["prompt_tokens"], play["cached_tokens"]), (1, 3, 1200, 800))
        self.assertAlmostEqual(play["usd"], (100 + 80 + 125 + 100) + 2 * (100 + 100))
        self.assertAlmostEqual(play["wall_s"], 3.0)
        self.assertEqual((att["decisions"], att["calls"], att["retried"], att["wall_s"]), (1, 1, 1, 70.0))
        self.assertEqual((none["decisions"], none["calls"]), (0, 1))
        self.assertNotIn("blockers", r["by_type"])                     # Forge's AI's decision made no call
        self.assertEqual(sorted(r["by_round"]), ["answer", "failed", "lookup", "plan-only"])
        self.assertEqual(r["by_round"]["answer"]["calls"], 2)
        self.assertEqual((r["calls"], r["model_decisions"], r["turns"]), (5, 2, 4))

    def test_plan_only_rounds_passes_yields_and_stalls_are_counted(self):
        r = self.split(SPLIT_ROWS)
        self.assertEqual((r["plan_only_decisions"], r["plan_only_rounds"]), (1, 1))
        self.assertEqual((r["play_decisions"], r["play_passes"], r["play_yields"], r["windows_yield_skipped"]),
                         (1, 1, 1, 1))
        self.assertEqual((r["stalls"], r["stall_wait_s"], r["retried_decisions"], r["retry_s"]), (1, 70.0, 1, 9.0))
        self.assertEqual(self.split(SPLIT_ROWS, stall_s=80)["stalls"], 0)
        slow = r["slowest"][0]
        self.assertEqual((slow["type"], slow["wall_s"], slow["retried"], slow["attempts"]), ("attackers", 70.0, True, 2))
        self.assertFalse(r["slowest"][1]["retried"])
        text = cr.fmt_split(r)
        self.assertIn("a round only for a plan: 1 decisions of 2 (50%), 1 rounds", text)
        self.assertIn("passed 1 (100%), answered with a yield 1 (100%); windows skipped by a yield: 1", text)
        self.assertIn("RETRIED: 2 attempts over 1 rounds, 9.0 s of retry", text)

    def test_a_pass_is_the_play_rows_choice_minus_one_unless_it_was_a_fallback(self):
        self.assertTrue(cr.is_pass({"choice": -1, "options": ["CAST X", "PASS (do nothing)"]}))
        self.assertFalse(cr.is_pass({"choice": -1, "fallback": "play(unparsed)->PASS"}))
        self.assertFalse(cr.is_pass({"choice": 0, "options": "['CAST X', 'PASS (do nothing)']"}))
        self.assertTrue(cr.is_pass({"choice": 1, "options": "['CAST X', 'PASS (do nothing)']"}))

    def test_a_game_without_context_calls_counts_each_model_decision_as_one_call(self):
        rows = [{"t": "decision", "seat": "Seat", "type": "mulligan", "tier": "smart", "prompt_tokens": 100,
                 "completion_tokens": 10, "latency_ms": 2000, "retry_ms": 500, "options": "['KEEP', 'MULLIGAN']",
                 "choice": 0},
                {"t": "decision", "seat": "Seat", "type": "play", "tier": "auto"}, GAME]
        r = self.split(rows)
        self.assertEqual(list(r["by_type"]), ["mulligan"])
        m = r["by_type"]["mulligan"]
        self.assertEqual((m["calls"], m["wall_s"], m["retried"]), (1, 2.5, 1))
        self.assertAlmostEqual(m["usd"], 100 + 100)
        self.assertEqual(list(r["by_round"]), ["decision-row"])

    def test_a_game_the_model_did_not_fully_play_is_named_unscorable_and_its_calls_stay(self):
        # latency_report.py's rule (#430), folded in here: latency is per call, and a dead bridge's retries are the point.
        for extra in ({"eval_log_write_failed": True}, {"bridge_down_decisions_a": 2}):
            r = self.split(SPLIT_ROWS[:-1] + [dict(GAME, **extra)])
            self.assertEqual((r["unscorable"], r["calls"]), (1, 5), extra)
            self.assertIn("(1 unscorable)", cr.fmt_split(r))
        self.assertEqual(self.split(SPLIT_ROWS)["unscorable"], 0)

    def test_by_decision_prints_text_and_json(self):
        with tempfile.TemporaryDirectory() as d:
            write(d, "game-1-1.jsonl", SPLIT_ROWS)
            with unittest.mock.patch.object(cr, "load_prices", return_value=P):
                out = io.StringIO()
                with contextlib.redirect_stdout(out):
                    cr.main(["--by-decision", d])
                self.assertIn("by decision type:", out.getvalue())
                self.assertIn("slowest calls:", out.getvalue())
                out = io.StringIO()
                with contextlib.redirect_stdout(out):
                    cr.main(["--by-decision", "--json", d])
                self.assertEqual(json.loads(out.getvalue())[0]["by_type"]["play"]["calls"], 3)


    def test_the_split_marks_an_unpriced_model_and_prints_the_price_date_and_staleness(self):
        """--by-decision priced a model missing from prices.json at $0 with no marker, and printed no price date nor
        stale warning; it says both now, as the default report does."""
        with tempfile.TemporaryDirectory() as d:
            write(d, "game-1-1.jsonl", SPLIT_ROWS)
            r = cr.decision_split(d, {})
            self.assertEqual(sorted(r["unpriced"]), ["x/y"])
            self.assertIn("NOT PRICED: x/y", cr.fmt_split(r))
            self.assertEqual((sorted(cr.decision_split(d, P)["checked"]), cr.decision_split(d, P)["unpriced"]),
                             (["t"], set()))
            for prices, want, absent in ((P, ["prices checked t", "price older than"], "NOT PRICED"),
                                         ({}, ["NOT PRICED: x/y", "prices checked n/a"], "price older than")):
                with unittest.mock.patch.object(cr, "load_prices", return_value=prices):
                    out = io.StringIO()
                    with contextlib.redirect_stdout(out):
                        cr.main(["--by-decision", d])
                    for w in want:
                        self.assertIn(w, out.getvalue())
                    self.assertNotIn(absent, out.getvalue())
                    out = io.StringIO()
                    with contextlib.redirect_stdout(out):
                        cr.main(["--by-decision", "--json", d])
                    j = json.loads(out.getvalue())[0]
                    self.assertEqual(j["unpriced"], [] if prices else ["x/y"])
                    self.assertEqual(j["stale"], ["x/y"] if prices else [])

    def test_a_cut_log_reports_its_unreadable_rows(self):
        def printed(cut, *flags):
            with tempfile.TemporaryDirectory() as d:
                write(d, "game-1-1.jsonl", SPLIT_ROWS)
                if cut:
                    with open(os.path.join(d, "game-1-1.jsonl"), "a") as f:
                        f.write('{"t":"decision","turn":3,"cho')
                with unittest.mock.patch.object(cr, "load_prices", return_value=P):
                    out = io.StringIO()
                    with contextlib.redirect_stdout(out):
                        cr.main(list(flags) + [d])
                return out.getvalue()
        for flags in ((), ("--by-decision",)):
            self.assertIn("unreadable rows: 1", printed(True, *flags), flags)
            self.assertNotIn("unreadable", printed(False, *flags), flags)

class MatchFileTest(unittest.TestCase):
    """A best-of-three match file: its cost sums over every game, each game line is a game, and the report says how
    many matches they were."""

    def test_a_match_is_priced_over_its_games(self):
        ctx = {"t": "context_call", "tier": "smart", "prompt_tokens": 1000000, "completion_tokens": 0, "elapsed_ms": 900}
        line = {"t": "game", "smart_a": OR, "fast_a": OR, "turns": 10}
        games = [([ctx], dict(line, winner="A")), ([ctx], dict(line, winner="B")), ([ctx], dict(line, winner="A"))]
        with tempfile.TemporaryDirectory() as d:
            write_match(d, games)
            r = cr.report_dir(d, PRICES)
            s = cr.decision_split(d, PRICES)
        self.assertEqual((r["games"], r["matches"], r["calls"]), (3, 1, 3))
        self.assertAlmostEqual(r["usd"], 3 * 0.0441, places=6)
        self.assertIn(": 3 games (in 1 best-of-three match), 3 model calls", cr.fmt(r))
        self.assertIn("($0.044 per game started)", cr.fmt(r))
        self.assertEqual((s["games"], s["turns"]), (3, 30))
        self.assertEqual(cr.summed([r, r])["matches"], 2)

    def test_an_interrupted_match_counts_its_game_in_progress_as_unfinished(self):
        # Two game lines and no match line: the JVM died in game 3, billed all the same.
        ctx = {"t": "context_call", "tier": "smart", "prompt_tokens": 1000000, "completion_tokens": 0, "elapsed_ms": 900}
        line = {"t": "game", "smart_a": OR, "fast_a": OR, "turns": 10}
        games = [([ctx], dict(line, winner="A")), ([ctx], dict(line, winner="B"))]
        with tempfile.TemporaryDirectory() as d:
            write_match(d, games, line=False)
            r = cr.report_dir(d, PRICES)
        self.assertEqual((r["games"], r["unfinished"]), (2, 1))
        self.assertIn("($0.029 per game started)", cr.fmt(r))
        with tempfile.TemporaryDirectory() as d:
            write_match(d, games)                               # a whole match: nothing unfinished
            self.assertEqual(cr.report_dir(d, PRICES)["unfinished"], 0)

    def test_single_games_carry_no_match_count(self):
        with tempfile.TemporaryDirectory() as d:
            write(d, "game-1.jsonl", [{"t": "game", "smart_a": OR, "fast_a": OR}])
            r = cr.report_dir(d, PRICES)
        self.assertNotIn("matches", r)
        self.assertNotIn("match", cr.fmt(r))


if __name__ == "__main__":
    unittest.main()
