"""A decision the seat made on a turn it controlled for another player (Mindslaver): the row's `seat` is the
controlling seat's own name and `controlled` names the player it controlled. Every reader attributes the
decision, its cost and its tallies to the model seat that made it; the review sheet marks it."""
import json
import os
import sys
import tempfile
import unittest
sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))  # eval/
import evalpath  # noqa: E402,F401  (every eval script folder on sys.path)
import aggregate  # noqa: E402
import cost_report as cr  # noqa: E402
import match_review as mr  # noqa: E402

OR = "openrouter:deepseek/deepseek-v4.1-flash"
PRICES = {"deepseek/deepseek-v4.1-flash": {"prompt": 0.0000000441, "completion": 0.000000765, "checked": "2026-10-13"}}
GAME = {"t": "game", "deck_a": "Delver", "deck_b": "Burn", "controller_a": "ai", "controller_b": "llm",
        "smart_a": "ai", "fast_a": "ai", "smart_b": OR, "fast_b": OR}
# Burn (seat B, the model) controls Delver's turn: its rows say seat Burn, controlled Delver.
CONTROLLED = {"t": "decision", "seat": "Burn", "controlled": "Delver", "type": "play", "tier": "auto",
              "fallback": "play(bridge-down)->PASS", "turn": 5, "attempts": 5, "choice": -1, "n_options": 2}
CALL = {"t": "context_call", "seat": "Burn", "controlled": "Delver", "tier": "smart",
        "prompt_tokens": 1000000, "completion_tokens": 0}


class ControlledRowsTest(unittest.TestCase):
    def test_the_fallback_gate_counts_a_controlled_decision_under_the_model_seat(self):
        gate = aggregate.summarize_fallback_gate([dict(GAME)], [dict(CONTROLLED)], 0.5)
        self.assertEqual((gate["n_llm_decisions"], gate["n_fallback"]), (1, 1), gate)

    def test_a_controlled_turns_call_is_priced_at_the_model_seats_spec(self):
        with tempfile.TemporaryDirectory() as d:
            with open(os.path.join(d, "game-1.jsonl"), "w") as f:
                for r in (CALL, GAME):
                    f.write(json.dumps(r) + "\n")
            r = cr.report_dir(d, PRICES)
        self.assertAlmostEqual(r["usd"], 0.0441, places=9)

    def test_the_review_sheet_marks_a_controlled_decision(self):
        out = mr.review_rows("game-1.jsonl", [dict(CONTROLLED)], 0, dict(GAME), read_log=False)
        texts = [f[3] for f in out["findings"]]
        self.assertTrue(any("[controlling Delver]" in t for t in texts), texts)
        self.assertEqual(out["counts"]["decisions on a controlled turn"], 1, out["counts"])


if __name__ == "__main__":
    unittest.main()
