"""match_review: the rows are the shapes found by reading runs/lines/blocks (seed 50 and 51)."""
import contextlib
import io
import json
import os
import re
import tempfile
import unittest

import sys
sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))  # eval/
import evalpath  # noqa: E402,F401  (every eval script folder on sys.path)
import match_review as mr
from match_fixture import write_match


def dec(dtype, tier, fallback=None, **kw):
    r = {"t": "decision", "type": dtype, "tier": tier, "turn": 3, "fallback": fallback, "attempts": 1}
    r.update(kw)
    return r


ROWS = [
    dec("mulligan", "auto", "mulligan(heuristic-keep 3/7 lands)"),
    dec("attackers", "auto", "attackers(forced-only-legal)->attack Guide of Souls"),      # taken: not attacking is legal
    dec("surveil", "auto", "surveil(forced-only-legal)->keep-all-top"),                   # taken
    dec("choose-entity", "auto", "choose-entity(forced-only-legal) [Voice of Victory]"),  # a real forced pick
    dec("play", "auto", "play(bridge-down)->PASS", attempts=5, retry_ms=52109),           # lost after asking
    dec("play", "smart"),
    dec("play", "smart", attempts=2, retry_ms=900),
    dec("sacrifice", "ai", "sacrifice(ai)->Krenko"),
    {"t": "context_tool", "turn": 6, "request": "TOOL CALL simulate {\"option\":1}",
     "result": "LOOKAHEAD (option 1): (preview failed: RuntimeException)"},
    {"t": "context_tool", "turn": 6, "request": "TOOL CALL inspect {\"target\":\"@4\"}", "result": "@4 (current): Guide of Souls"},
    {"t": "game", "seed": 50, "swap": True, "winner": "B", "turns": 14, "win_condition": "AllOpponentsLost"},
]


class MatchReviewTest(unittest.TestCase):
    def review(self, log=None):
        with tempfile.TemporaryDirectory() as d:
            p = os.path.join(d, "game-50-1.jsonl")
            with open(p, "w") as f:
                for r in ROWS:
                    f.write(json.dumps(r) + "\n")
            if log is not None:
                with open(os.path.join(d, "game-50-1.log"), "w") as f:
                    f.write(log)
            r = mr.review(p)
            with contextlib.redirect_stdout(io.StringIO()):
                rc = mr.main([d, "--fail-on-defect"])
            return r, mr.render(r), rc

    def test_taken_lost_and_forced_are_told_apart(self):
        r, text, rc = self.review()
        c = r["counts"]
        self.assertEqual((c["TAKEN"], c["LOST"], c["forced picks"], c["model decisions"]), (3, 2, 1, 2))
        self.assertEqual((c["tool requests"], c["tool FAILED"], c["SLOW"]), (2, 1, 1))
        self.assertEqual(rc, 1)
        self.assertIn("decided by the FORGE AI", text)
        self.assertNotIn("Voice of Victory", text, "a forced pick is counted, not listed")
        self.assertLess(text.index("LOST"), text.index("TAKEN x"), "lost decisions are listed first")

    def test_a_concession_is_one_line(self):
        r, text, _ = self.review()
        self.assertNotIn("CONCEDED", text, "no concession, no line")
        ROWS[-1]["conceded_b"] = True
        try:
            r, text, _ = self.review()
        finally:
            del ROWS[-1]["conceded_b"]
        self.assertEqual(text.count("CONCEDED"), 1, text)
        self.assertIn("seat B CONCEDED", text)

    def test_swallowed_exceptions_are_listed_as_log_lines(self):
        game = {"t": "game", "seed": 1, "swap": False, "swallowed": 3,
                "swallowed_sites": {"SeatObservation.describe#2": 2, "LlmSpikeGui.offerable#1": 1}}
        with tempfile.TemporaryDirectory() as d:
            p = os.path.join(d, "game-1-0.jsonl")
            with open(p, "w") as f:
                f.write(json.dumps(game) + "\n")
            r = mr.review(p)
        text = mr.render(r)
        self.assertIn("swallowed exception at SeatObservation.describe#2 x2", text)
        self.assertIn("swallowed exception at LlmSpikeGui.offerable#1 x1", text)

    def test_the_game_lines_harness_counts_are_printed_when_nonzero(self):
        # Audit 14 item 10: fields the game line (LlmSpikeGui) and a combat row (declared_error) carry that no script
        # read. stack_top, shadow_choice and tools_version stay unread on purpose.
        game = {"t": "game", "seed": 1, "swap": False, "circuit_breaker_trips_a": 1, "circuit_breaker_trips_b": 0,
                "menu_unpayable_a": 4, "menu_unpayable_b": 0, "untested_tried_a": 2, "untested_paid_a": 1,
                "untested_held_asks_b": 3, "pay_with_dropped_b": 2, "pay_with_used_b": 5}
        row = dec("attackers", "smart", declared_error="IllegalStateException")
        with tempfile.TemporaryDirectory() as d:
            p = os.path.join(d, "game-1-0.jsonl")
            with open(p, "w") as f:
                f.write(json.dumps(row) + "\n" + json.dumps(game) + "\n")
            r = mr.review(p)
        text = mr.render(r)
        self.assertRegex(text, r"LOG +x1 .*attackers: the declared combat could not be read \(IllegalStateException\)")
        self.assertRegex(text, r"LOG +x1 .*circuit_breaker_trips_a=1")
        for note in ("menu_unpayable_a=4", "untested_tried_a=2", "untested_paid_a=1", "untested_held_asks_b=3",
                     "pay_with_dropped_b=2"):
            self.assertRegex(text, r"NOTE +x1 .*%s" % note)
        for quiet in ("circuit_breaker_trips_b", "menu_unpayable_b", "pay_with_used"):
            self.assertNotIn(quiet, text)
        self.assertEqual(r["counts"]["LOG"], 2)

    def test_a_decision_lost_to_the_context_limit_is_lost_and_named(self):
        row = dec("play", "auto", "play(context-limit)->PASS")
        self.assertEqual(mr.classify_auto(row), "LOST")
        with tempfile.TemporaryDirectory() as d:
            p = os.path.join(d, "game-50-1.jsonl")
            with open(p, "w") as f:
                f.write(json.dumps(row) + "\n")
            text = mr.render(mr.review(p))
        self.assertIn("lost to the model's context limit", text)

    def test_refused_proposals_are_the_models_and_not_a_lost_answer(self):
        rows = [dec("play", "smart", "play(unparsed)->PASS", answer_via="lost", answer_invalid=4,
                    proposals=[{"action": {"verb": "cast", "card": "@3"}, "verdict": "illegal", "category": "timing"}] * 4),
                dec("play", "smart", "play(unparsed)->PASS")]
        with tempfile.TemporaryDirectory() as d:
            p = os.path.join(d, "game-1-0.jsonl")
            with open(p, "w") as f:
                for r in rows:
                    f.write(json.dumps(r) + "\n")
            r = mr.review(p)
        self.assertEqual(r["counts"]["PROPOSAL"], 1)
        self.assertEqual(r["counts"]["LOST"], 1, "a menu row's unparsed play is still lost")
        self.assertIn("4 proposals refused (timing, timing, timing, timing)", mr.render(r))

    def test_a_decision_lost_after_one_refusal_is_still_lost_and_the_gate_agrees(self):
        # One refused proposal, then replies with no `answer` call: lost by the nudge path, not by four refusals.
        once = dec("play", "smart", "play(unparsed)->PASS", answer_via="lost", answer_invalid=1,
                   proposals=[{"action": {"verb": "cast", "card": "@3"}, "verdict": "illegal", "category": "timing"}])
        # Two replies of two refused calls each, then no call: four records, two invalid replies, still lost.
        two = dec("play", "smart", "play(unparsed)->PASS", answer_via="lost", answer_invalid=2,
                  proposals=[{"action": {"verb": "cast", "card": "@3"}, "verdict": "illegal", "category": "cost"}] * 4)
        four = dec("play", "smart", "play(unparsed)->PASS", answer_via="lost", answer_invalid=4,
                   proposals=[{"action": {"verb": "cast", "card": "@3"}, "verdict": "illegal", "category": "cost"}] * 4)
        with tempfile.TemporaryDirectory() as d:
            p = os.path.join(d, "game-1-0.jsonl")
            with open(p, "w") as f:
                for x in (once, two, four):
                    f.write(json.dumps(x) + "\n")
            r = mr.review(p)
        self.assertEqual((r["counts"]["LOST"], r["counts"]["PROPOSAL"]), (2, 1))
        import aggregate
        self.assertEqual([aggregate.harness_decided(x) for x in (once, two, four)], [True, True, False],
                         "the 2% gate charges the harness exactly for the rows the sheet calls LOST")

    def test_a_choice_the_seat_was_not_asked_about_is_taken(self):
        # runs/loop/g06: four Painter's Servant colour choices with five colours legal, recorded as
        # "color(default)->first" -- neither "forced" nor a rule of thumb, so the sheet called them
        # other-automatic and TAKEN was 0 while the seat had lost the decision.
        self.assertEqual(mr.classify_auto(dec("color", "auto", "color(default)->first of 5 legal")), "TAKEN")
        self.assertEqual(mr.classify_auto(dec("some-type", "auto", "some-type(default)->first of 12 legal")), "TAKEN")
        # ONE legal colour is genuinely forced and stays free.
        self.assertEqual(mr.classify_auto(dec("color", "auto", "color(forced)->first")), "forced")

    def test_one_candidate_is_forced_only_in_a_pick_one_menu(self):
        self.assertEqual(mr.classify_auto(dec("attackers", "auto", "attackers(forced-only-legal)->attack X")), "TAKEN")
        self.assertEqual(mr.classify_auto(dec("target", "auto", "forced(only-legal)")), "forced")
        self.assertEqual(mr.classify_auto(dec("discard", "auto", "discard(forced) -> X")), "forced")
        self.assertEqual(mr.classify_auto(dec("scry", "auto", "scry(unparsed)->keep-all-top")), "LOST")

    def test_log_anomalies_are_reported(self):
        _, text, _ = self.review("[Seat] [FALLBACK->AI] x\n[LOOKAHEAD] preview failed: java.lang.RuntimeException: Couldn't map\n")
        self.assertIn("AI fallback x1", text)
        self.assertIn("preview failed x1", text)

    def test_a_text_parse_and_a_tally_with_ai_or_text_parses_on_any_seat_are_log_lines(self):
        # Audit 14 item 7: the sheet had no TEXT-PARSE or TALLY pattern (PCL p("[TEXT-PARSE] refused: ...") and the
        # [TALLY] line, both through p(), which prefixes "[<seat>] ").
        log = ("[A] [TALLY] smart=3 fast=0 auto=1 ai=1 textParses=2 avgSmart=5ms\n"
               "[A] [TEXT-PARSE] refused: a decision tried to read CHOICE from the text of a tool ask\n"
               "[B] [TALLY] smart=3 fast=0 auto=1 ai=0 textParses=0 avgSmart=5ms\n")
        _, text, _ = self.review(log)
        self.assertIn("text parse on a tool ask x1", text)
        self.assertIn("seat A: [TALLY] ai=1 textParses=2", text)
        self.assertNotIn("seat B: [TALLY]", text)

    def test_harness_log_lines_are_on_the_sheet_in_their_class(self):
        # Audit 14 item 8, each line as PlayerControllerLLM's p() writes it.
        log = ("[A] [ROUTER] play: cast Lightning Bolt @12 paid but has no legal target -> the stack refused it\n"
               "[A] [BLOCK-INVALID] the second block set was not legal either (Grizzly Bears must block)\n"
               "[BRIDGE A/smart] the state did not render: not asked; the decision takes its fixed legal option\n"
               "[A] [ROUTER] pay_with: dropped Forest is tapped\n"
               "[A] [ROUTER] play: a play that failed to pay in this window is not offered again\n"
               "[A] [ROUTER] attackers: refused by the engine: Grizzly Bears\n")
        r, text, _ = self.review(log)
        for kind, what in (("LOG", "a play offered with no legal target"), ("LOST", "second block set illegal"),
                           ("LOG", "state did not render"), ("TAKEN", "named mana sources dropped"),
                           ("SKIP", "a failed play hidden for the window"),
                           ("SLOW", "attackers refused by the engine and re-asked")):
            self.assertRegex(text, r"(?m)^   %s +x1 .*%s" % (kind, re.escape(what)), what)
        base, _, _ = self.review("")
        for kind in ("LOG", "LOST", "TAKEN", "SKIP", "SLOW"):
            self.assertEqual(r["counts"][kind] - base["counts"][kind], 2 if kind == "LOG" else 1, kind)

    def test_a_window_passed_with_something_usable_is_a_skip(self):
        # The play loop's shortcuts used to pass without any row, so the sheet read "nothing taken"
        # in games where the harness had declined dozens of windows for the seat.
        with tempfile.TemporaryDirectory() as d:
            p = os.path.join(d, "game-1-0.jsonl")
            rows = [{"t": "window", "turn": 4, "phase": "UPKEEP", "reason": "window-gate", "castable": 2},
                    {"t": "window", "turn": 4, "phase": "DRAW", "reason": "window-gate", "castable": 0},
                    {"t": "window", "turn": 4, "phase": "END_OF_TURN", "reason": "yield:end-of-turn", "castable": 3},
                    {"t": "window", "turn": 4, "phase": "UPKEEP", "reason": "last-sig", "castable": 1},
                    {"t": "window", "turn": 5, "phase": "MAIN1", "reason": "loop-guard", "castable": 0},
                    {"t": "window", "turn": 6, "phase": "MAIN2", "reason": "turn-cap", "castable": 3},
                    {"t": "game", "seed": 1, "swap": False, "winner": "A"}]
            with open(p, "w") as f:
                f.write("".join(json.dumps(r) + "\n" for r in rows))
            r = mr.review(p)
            self.assertEqual((r["counts"]["SKIP"], r["counts"]["windows with nothing usable"],
                              r["counts"]["windows the seat yielded"],
                              r["counts"]["windows repeating a spot the seat passed"]), (3, 1, 1, 1))
            self.assertIn("MAIN1 window ended by the loop guard", mr.render(r))
            self.assertIn("MAIN2 window passed by the per-turn play cap with 3 usable", mr.render(r))
            self.assertIn("UPKEEP window passed without asking (window-gate) with 2 usable", mr.render(r))
            with contextlib.redirect_stdout(io.StringIO()):
                self.assertEqual(mr.main([d, "--fail-on-defect"]), 1)

    def test_a_repeated_iteration_is_the_seats_answer_and_is_counted(self):
        # The loop shortcut (design full-play #3): rows a repeat answered are tier auto, marked "repeat"; never TAKEN.
        with tempfile.TemporaryDirectory() as d:
            p = os.path.join(d, "game-1-0.jsonl")
            rows = [dec("play", "smart", repeat="1/3"),
                    dec("play", "auto", "play(repeat 2/3)", repeat="2/3"),
                    dec("target", "auto", "target(repeat 2/3)", repeat="2/3"),
                    dec("target", "auto", "target(unparsed)->first", repeat="3/3"),
                    {"t": "window", "turn": 3, "phase": "MAIN1", "active": True, "stack": 1, "reason": "repeat-wait",
                     "castable": 2},
                    {"t": "game", "seed": 1, "swap": False, "winner": "A", "repeats_a": 1, "repeats_b": 0,
                     "repeat_stops_a": 1, "repeat_stops_b": 0}]
            with open(p, "w") as f:
                f.write("".join(json.dumps(r) + "\n" for r in rows))
            r = mr.review(p)
            c = r["counts"]
            # Final review: the unparsed fallback beside a repeat marker is LOST, not the seat's repeat.
            self.assertEqual((c["TAKEN"], c["SKIP"], c["LOST"]), (0, 0, 1), r["findings"])
            self.assertEqual(c["decisions answered by the seat's repeat"], 2)
            text = mr.render(r)
            self.assertIn("repeats: 1 iterations without an ask (A 1, B 0), 1 stopped early (A 1, B 0); 2 rows answered "
                          "by a repeat, 1 windows waited", text)

    def test_a_yield_that_passed_the_seats_own_main_phase_is_a_skip(self):
        # runs/luna-v8/g3: a yield given at the seat's own upkeep passed its main phases (15 of them).
        with tempfile.TemporaryDirectory() as d:
            p = os.path.join(d, "game-1-0.jsonl")
            rows = [{"t": "window", "turn": 9, "phase": "MAIN1", "active": True, "stack": 0,
                     "reason": "yield:end-of-turn", "castable": 3},
                    {"t": "window", "turn": 10, "phase": "MAIN1", "active": False, "stack": 0,
                     "reason": "yield:end-of-turn", "castable": 1},
                    {"t": "game", "seed": 1, "swap": False, "winner": "A"}]
            with open(p, "w") as f:
                f.write("".join(json.dumps(r) + "\n" for r in rows))
            r = mr.review(p)
            self.assertEqual((r["counts"]["SKIP"], r["counts"]["windows the seat yielded"]), (1, 1))
            self.assertIn("own MAIN1 passed by a yield", mr.render(r))

    def test_an_engine_id_in_a_prompt_is_a_leak(self):
        # runs/luna-v9/g5: "Aether Vial (4) - ..." in the stack, read as four charge counters.
        with tempfile.TemporaryDirectory() as d:
            p = os.path.join(d, "game-1-0.jsonl")
            rows = [dec("confirm", "smart", prompt="STACK: #1 ability of Aether Vial @9 (you): Aether Vial (4) - You may"),
                    dec("play", "smart", prompt="NOT VISIBLE: ForgeAI's hand (7 cards) and library (50); your library (48)"),
                    dec("mana-sources", "smart", prompt="  2) Lotus Petal [untapped] @36 — {T}, Sacrifice CARDNAME: Add one mana"),
                    dec("play", "smart", prompt="  1) CAST Force of Will @1 — cost: Pay 1 life, Exile a Card.Blue+Other card"),
                    {"t": "game", "seed": 1, "swap": False, "winner": "A"}]
            with open(p, "w") as f:
                f.write("".join(json.dumps(r) + "\n" for r in rows))
            r = mr.review(p)
            self.assertEqual(r["counts"]["LEAK"], 3, "an id, a placeholder and a filter; the library counts are not ids")
            self.assertIn("Card.Bl", mr.render(r))
            self.assertIn("Sacrifice CARDNAME", mr.render(r))
            self.assertIn("Vial (4)", mr.render(r))

    def test_a_pass_with_mana_floating_is_a_broken_line_not_a_harness_defect(self):
        # Review C2: a ritual cast, then the seat passed with its mana still in the pool.
        menu = "YOU [Seat] life 20 | mana pool {B:3} | spells cast this turn 1\nDECISION: You have priority\n  1) CAST Tendrils of Agony\n  2) PASS (do nothing)"
        empty = menu.replace("{B:3}", "empty")
        with tempfile.TemporaryDirectory() as d:
            p = os.path.join(d, "game-1-0.jsonl")
            rows = [dec("play", "smart", prompt=menu, choice=1, n_options=2),      # passed, floating: a broken line
                    dec("play", "smart", prompt=menu, choice=0, n_options=2),      # cast: fine
                    dec("play", "smart", prompt=empty, choice=1, n_options=2),     # passed with nothing made: fine
                    {"t": "game", "seed": 1, "swap": False, "winner": "A"}]
            with open(p, "w") as f:
                f.write("".join(json.dumps(r) + "\n" for r in rows))
            r = mr.review(p)
            self.assertEqual(r["counts"]["LINE"], 1)
            self.assertIn("mana floating {B:3}", mr.render(r))
            self.assertEqual(mr.defects(r), 0, "a broken line is the model's to answer for until a read says otherwise")

    def test_a_reply_that_was_not_the_option_used_is_lost(self):
        with tempfile.TemporaryDirectory() as d:
            p = os.path.join(d, "game-1-0.jsonl")
            rows = [dec("target", "smart", choice=0, n_options=3, raw_reply="Bolt the Lions.\nCHOICE: 2"),
                    dec("target", "smart", choice=1, n_options=3, raw_reply="CHOICE: 2"),
                    {"t": "game", "seed": 1, "swap": False, "winner": "A"}]
            with open(p, "w") as f:
                f.write("".join(json.dumps(x) + "\n" for x in rows))
            r = mr.review(p)
            self.assertEqual(r["counts"]["LOST"], 1)
            self.assertIn("the reply said CHOICE 2 but option 1 was used", mr.render(r))

    def test_a_model_row_whose_answer_was_not_used_is_lost(self):
        # The play loop turned an unparsed reply into a PASS row identical to a real PASS, and block
        # pairs that named no legal block vanished; both rows now carry a fallback and are LOST.
        with tempfile.TemporaryDirectory() as d:
            p = os.path.join(d, "game-1-0.jsonl")
            rows = [dec("play", "smart", choice=-1, n_options=3, fallback="play(unparsed)->PASS"),
                    dec("blockers", "smart", choice=1, n_options=2, fallback="blockers(unparsed-pairs:1)"),
                    dec("play", "auto", choice=-1, n_options=-1, fallback="play(turn-cap)->PASS"),
                    {"t": "game", "seed": 1, "swap": False, "winner": "A"}]
            with open(p, "w") as f:
                f.write("".join(json.dumps(x) + "\n" for x in rows))
            r = mr.review(p)
            self.assertEqual((r["counts"]["LOST"], r["counts"]["TAKEN"]), (2, 1))

    def test_a_report_from_the_seat_is_listed_and_is_not_a_defect(self):
        with tempfile.TemporaryDirectory() as d:
            p = os.path.join(d, "game-1-0.jsonl")
            req = 'TOOL CALL report_unclear_decision {"problem":"option 2 names a Mountain I do not control"}'
            rows = [{"t": "context_tool", "turn": 4, "request": req, "result": "Recorded for the harness maintainers."},
                    {"t": "game", "seed": 1, "swap": False, "winner": "A"}]
            with open(p, "w") as f:
                f.write("".join(json.dumps(x) + "\n" for x in rows))
            r = mr.review(p)
            self.assertEqual((r["counts"]["REPORT"], r["counts"]["TOOL"], mr.defects(r)), (1, 0, 0))
            self.assertRegex(mr.render(r), r"REPORT x1 +line 1 T4  option 2 names a Mountain")

    def test_a_stray_choice_beside_the_picks_of_a_subset_question_is_not_lost(self):
        with tempfile.TemporaryDirectory() as d:
            p = os.path.join(d, "game-1-0.jsonl")
            row = dec("discard", "smart", choice=1, n_options=4)
            row.update(prompt="DECISION: discard\nReason briefly, then end with EXACTLY: PICKS: <comma-separated numbers>",
                       raw_reply="Take Force.\nCHOICE: 1\nPICKS: 1")
            with open(p, "w") as f:
                f.write(json.dumps(row) + "\n" + json.dumps({"t": "game", "seed": 1, "swap": False, "winner": "A"}) + "\n")
            self.assertEqual(mr.review(p)["counts"]["LOST"], 0)

    def test_a_clean_game_says_so(self):
        with tempfile.TemporaryDirectory() as d:
            p = os.path.join(d, "game-1-0.jsonl")
            with open(p, "w") as f:
                f.write(json.dumps(dec("play", "smart")) + "\n" + json.dumps({"t": "game", "seed": 1, "swap": False, "winner": "A"}) + "\n")
            self.assertIn("nothing taken, lost or unserved", mr.render(mr.review(p)))
            with contextlib.redirect_stdout(io.StringIO()):
                self.assertEqual(mr.main([d, "--fail-on-defect"]), 0)

    def test_a_cut_log_is_reported_not_read_as_a_shorter_game(self):
        with tempfile.TemporaryDirectory() as d:
            p = os.path.join(d, "game-50-1.jsonl")
            with open(p, "w") as f:
                f.write("".join(json.dumps(r) + "\n" for r in ROWS[:-1]) + '{"t":"decision","turn":3,"cho')
            text = mr.render(mr.review(p))
        self.assertIn("1 unreadable row(s): the log is cut or corrupt", text)
        self.assertNotIn("unreadable", self.review()[1], "a clean log says nothing new")


class MatchFileTest(unittest.TestCase):
    """A best-of-three match file (MATCH=bo3): one sheet per game under a match header, the sideboard ask a normal
    model decision, and the log read once for the match (a controller per seat per game is not a preview copy)."""

    def test_a_match_file_is_reviewed_per_game(self):
        g = {"t": "game", "turns": 9, "win_condition": "AllOpponentsLost"}
        games = [([dec("play", "smart"), dec("play", "auto", "play(bridge-down)->PASS", attempts=5)], dict(g, winner="A")),
                 ([dec("sideboard", "smart"), dec("play", "smart")], dict(g, winner="B")),
                 ([dec("sideboard", "smart"), dec("play", "smart")], dict(g, winner="A"))]
        with tempfile.TemporaryDirectory() as d:
            p = write_match(d, games, seed=50, swap=True, sideboarded_a=[0, 2, 0])
            with open(os.path.join(d, "game-50-1.log"), "w") as f:
                f.write("[Seat] [OBSERVATION] x\n" * 3 + "[Seat] [FALLBACK->AI] x\n")
            m = mr.review_match(p)
            out = io.StringIO()
            with contextlib.redirect_stdout(out):
                rc = mr.main([d, "--fail-on-defect"])
        text = out.getvalue()
        self.assertEqual(len(m["games"]), 3)
        self.assertEqual([r["counts"]["model decisions"] for r in m["games"]], [1, 2, 2])
        self.assertEqual([r["counts"]["LOST"] for r in m["games"]], [1, 0, 0])
        self.assertEqual([r["game"]["game_no"] for r in m["games"]], [1, 2, 3])
        self.assertIn("MATCH seed 50 swap True  winner A  games 3 (A B A)", text)
        self.assertIn("sideboarded A [0, 2, 0]", text)
        for n in (1, 2, 3):
            self.assertIn("-- game %d of 3" % n, text)
        self.assertEqual(text.count("AI fallback x1"), 1, "the match's one log is read once")
        self.assertNotIn("preview copies", text, "one controller per seat per game is the engine's, not a copy")
        self.assertEqual(rc, 1)

    def test_an_interrupted_match_says_so(self):
        g = {"t": "game", "turns": 9, "winner": "A"}
        with tempfile.TemporaryDirectory() as d:
            p = write_match(d, [([dec("play", "smart")], g)], line=False)
            text = mr.render_match(mr.review_match(p))
        self.assertIn("no match line: interrupted", text)

    def test_rows_after_the_last_game_of_a_whole_match_are_counted_not_a_game(self):
        g = {"t": "game", "turns": 9}
        with tempfile.TemporaryDirectory() as d:
            p = write_match(d, [([dec("play", "smart")], dict(g, winner="A")),
                                ([dec("play", "smart")], dict(g, winner="A"))])
            with open(p) as f:
                rows = f.read().splitlines()
            with open(p, "w") as f:         # two rows written after game 2's line, before the match line
                f.write("\n".join(rows[:-1] + [json.dumps(dec("play", "smart"))] * 2 + rows[-1:]) + "\n")
            m = mr.review_match(p)
            text = mr.render_match(m)
        self.assertEqual(len(m["games"]), 2)
        self.assertEqual(m["rows_after_last_game"], 2)
        self.assertNotIn("game 3 of", text)
        self.assertNotIn("(unfinished)", text)
        self.assertEqual(text.count("rows after the last game: 2"), 1)

    def test_a_single_game_file_is_not_a_match(self):
        with tempfile.TemporaryDirectory() as d:
            p = os.path.join(d, "game-50-1.jsonl")
            with open(p, "w") as f:
                for r in ROWS:
                    f.write(json.dumps(r) + "\n")
            self.assertIsNone(mr.review_match(p))


class TimeSplitTest(unittest.TestCase):
    def test_answers_deadline_waits_and_errors_are_counted(self):
        import tempfile, time
        text = ("[OPENROUTER S/smart] replied in 1000 ms with 1 tool call(s)\n"
                "[OPENROUTER S/smart] wall-clock timeout after 300000 ms (deadline 300000 ms)\n"
                "[OPENROUTER S/smart] HTTP 502: upstream request failed\n"
                "[OPENROUTER S/smart] replied in 2000 ms with 1 tool call(s)\n")
        with tempfile.NamedTemporaryFile("w", suffix=".log", delete=False) as f:
            f.write(text)
        try:
            start = int(time.time() * 1000) - 600000
            t = mr.time_split(text, "/x/game-7-%d.jsonl" % start, f.name)
        finally:
            os.unlink(f.name)
        self.assertEqual((t["answers"], t["answers_ms"], t["deadline_waits"], t["deadline_ms"], t["provider_errors"]),
                         (2, 3000, 1, 300000, 1))
        self.assertAlmostEqual(t["elapsed_ms"] / 60000.0, 10, delta=0.5)

    def test_the_game_rows_duration_beats_the_log_mtime(self):
        # runs/loop/g30 read "TIME 803 min" in a fresh clone: the log's mtime is the checkout, not the game's end.
        # The game row's duration_ms (736192, 12 min) is what the game took.
        import tempfile, time
        with tempfile.NamedTemporaryFile("w", suffix=".log", delete=False) as f:
            f.write("")
        try:
            start = int(time.time() * 1000) - 803 * 60000
            t = mr.time_split("", "/x/game-7-%d.jsonl" % start, f.name, duration_ms=736192)
        finally:
            os.unlink(f.name)
        self.assertEqual(t["elapsed_ms"], 736192)



class LookupRoundsTest(unittest.TestCase):
    def test_lookups_are_not_retries(self):
        # runs/loop/g08 T8: the model read its archive three times before answering; 5 attempts, 1 a real retry.
        with tempfile.TemporaryDirectory() as d:
            p = os.path.join(d, "game-1-0.jsonl")
            look = {"t": "context_call", "raw_reply": "TOOL CALL memory_read {\"evidence_id\":1}"}
            rows = [look, look, look, {"t": "context_call", "raw_reply": "TOOL CALL answer {\"option\":1}"},
                    dict(dec("zone-change", "smart"), attempts=4, retry_ms=9000),
                    look, dict(dec("zone-change", "smart"), attempts=3, retry_ms=7000),
                    {"t": "game", "seed": 1, "swap": False, "winner": "A"}]
            with open(p, "w") as f:
                f.write("".join(json.dumps(r) + "\n" for r in rows))
            r = mr.review(p)
            self.assertEqual(r["counts"]["SLOW"], 1, mr.render(r))
            self.assertIn("1 lookups, 1 retried", mr.render(r))

class LostSpellingTest(unittest.TestCase):
    """Every lost-decision spelling the controller writes is LOST on the sheet (audit 7, item 1: a lost split
    and a lost target were written as "(unanswered)" and never counted)."""

    def test_unanswered_split_and_target_are_lost(self):
        rows = [dec("split", "auto", "split(unanswered)->even 2,1 [Pyrotechnics]"),
                dec("target", "auto", "target(unanswered)->no target [Shock]"),
                dec("ability-cost", "auto", "sacrifice-cost(lost)->not paid"),
                dec("blockers", "auto", "blockers(illegal-twice)->none"),
                dec("sacrifice", "auto", "sacrifice(unparsed)->cancel play [Goblin Bombardment]"),
                dec("sacrifice", "auto", "sacrifice(bridge-down)->cancel play [Goblin Bombardment]"),
                dec("cards-for-effect", "auto", "cards-for-effect(unparsed)->cancel play [Wild Mongrel]"),
                dec("exile-cost", "auto", "exile-cost(short)->cancel play"),
                dec("remove-counters-cost", "auto", "remove-counters-cost(lost)->cancel play"),
                dec("remove-counters-cost", "auto", "remove-counters-cost(lost)->first kind")]
        for r in rows:
            self.assertEqual(mr.classify_auto(r), "LOST", r["fallback"])
        with tempfile.TemporaryDirectory() as d:
            p = os.path.join(d, "game-51-1.jsonl")
            with open(p, "w") as f:
                for r in rows:
                    f.write(json.dumps(r) + "\n")
            self.assertEqual(mr.review(p)["counts"]["LOST"], len(rows))

    def test_a_row_with_a_lost_reason_is_lost_whatever_its_label(self):
        self.assertEqual(mr.classify_auto(dec("play", "auto", "play->PASS", lost_reason="nudges")), "LOST")

    # A "(" + expr + ")" fallback site whose expr is a variable: the values it can hold, read from the call sites.
    # A site whose expr holds string literals (a ternary) is read from the source; "err:" sites are "err:<Class>".
    CAUSE = ("bridge-down", "unparsed")                         # PCL lostAnswerCause
    NO_ANSWER = ("no-budget", "unparsed", "bridge-down")        # PCL noAnswerCause
    DYNAMIC = {
        'kind + "-cost(" + why': ("empty pick", "NullPointerException", "sacrifice pick of 0"),  # LCD firstLegal callers
        '"ability-to-play(" + cause': ("bridge-down", "unparsed", "err"),                  # PCL abilityToPlayLost
        # PCL attack(): "refused twice"/"bridge-down", "unparsed"; makeAttackLegal adds ", refused" to each why
        '"attackers(" + why': ("refused twice", "bridge-down", "unparsed", "no-budget, refused", "no-model, refused",
                               "refused twice, refused", "bridge-down, refused", "unparsed, refused"),
        '"play(" + why': ("no-budget", "turn-cap"),                                         # PCL chooseSpellAbilityToPlay
        '"targets(multi," + cause': tuple("multi," + c for c in CAUSE),
        '"copy-division(short " + (total - given)': ("short 1",),
        '"target(" + noAnswerCause(c)': NO_ANSWER,
        '"phyrexian(" + noAnswerCause(c)': NO_ANSWER,
        'type + "(" + noAnswerCause(c)': NO_ANSWER,
        # PCL targetUnanswered and noAnswer callers: multi,<cause>, lostAnswerCause, noAnswerCause, literals, err:
        'type + "(" + cause': tuple("multi," + c for c in CAUSE + ("no-budget",)) + NO_ANSWER + ("err:X",),
        '"cards-for-effect(" + lostAnswerCause(picks)': CAUSE,
        '"sacrifice(" + lostAnswerCause(picks)': CAUSE,
        '"sacrifice(" + lostAnswerCause(pick)': tuple(c + ", " + k for c in CAUSE for k in ("emerge", "offering")),
        '"number(empty range " + min': ("empty range 0..-1",),
        '"pay_with(" + dropped': ("1 of 2 named sources dropped",),
        '"play(repeat " + at': ("repeat 2",),                     # PCL the seat's repeat (its own answer)
        'type + "(repeat " + repeatRow': ("repeat 2",),
        '"blockers(unparsed-pairs:" + dropped.size()': ("unparsed-pairs:1",),
        '"delve(forced-all " + min': ("forced-all 2",),
        '"trigger-order(forced: " + n': ("forced: 2 identical, any order is the same",),
        '"order(forced: " + destinationZone': ("forced: Graveyard has no order to choose",),
        # PCL namedCause: "(bridge-down)" renamed to render-failed, the stop (askStop) or context-limit
        '"(" + (renderFailed ? "render-failed" : stoppedBy != null ? stoppedBy': ("game-over", "game-capped"),
    }
    # Sites that are no decision fallback: menu and observation labels, the [SEATS] banner, a [ROUTER] line, noteAi's
    # tier-ai row (every tier-ai row is LOST whatever its reason) and auto()'s own "(err:<Class>)" rewrite.
    NOT_FALLBACKS = ('"(" + why', '"(" + ctlA', '"(" + ctlB', '"(" + ctl', '"(" + d', 'kind + "(" + why',
                     '"(err:" + hookError.getClass().getSimpleName()', '"(strip " + p.getName()',
                     '"(castable only with " + optionalName', '"(unnamed " + typeLine(c)', '"(a delayed " + t.getMode()',
                     '"(preview failed: " + t.getClass().getSimpleName()')
    SITE = re.compile(r'((?:\b(?:type|kind) \+ )?"[a-z_-]*\((?:[a-z][a-z ,:-]*)?") \+ ([^;]+?) \+ "', re.S)

    def spellings(self):
        """Every reason the overlay's Java can write in a fallback's parentheses, with the sites it came from."""
        spike = os.path.join(str(evalpath.REPO), "forge-overlay", "forge-gui-desktop", "src", "main", "java",
                             "forge", "spike")
        srcs = {}
        for name in sorted(os.listdir(spike)):
            if name.endswith(".java"):
                with open(os.path.join(spike, name), encoding="utf-8") as f:
                    srcs[name] = f.read()
        seen, sites, unlisted = set(), set(), []
        for src in srcs.values():
            seen.update(re.findall(r'[a-z_-]\(([a-z][a-z ,:.-]+)\)(?:->|")', src))
            for m in self.SITE.finditer(src):
                lit, expr = m.group(1), " ".join(m.group(2).split())
                key = lit + " + " + expr
                if key in self.NOT_FALLBACKS:
                    continue
                prefix = lit.rsplit("(", 1)[1].rstrip('"')
                if prefix == "err:":
                    seen.add("err:X")
                elif any(key.startswith(k) for k in self.DYNAMIC):
                    k = next(k for k in self.DYNAMIC if key.startswith(k))
                    sites.add(k)
                    seen.update(self.DYNAMIC[k] + tuple(re.findall(r'"([^"]+)"', expr)))
                else:
                    literals = re.findall(r'"([^"]+)"', expr)
                    if not literals:
                        unlisted.append(key)
                    seen.update(prefix + v for v in literals)
                    sites.add(key)
        self.assertEqual(unlisted, [], "%s: a fallback reason assembled at runtime the pin does not know: list its "
                         "values in DYNAMIC with the lines they come from (or the site in NOT_FALLBACKS)" % unlisted)
        return seen, sites, "\n".join(srcs.values())

    def test_the_sheet_knows_every_spelling_the_controller_writes(self):
        seen, sites, src = self.spellings()
        lists = {"LOST": mr.LOST_REASONS, "TAKEN": mr.TAKEN_REASONS, "NOT_LOST": mr.NOT_LOST_REASONS}
        everything = [e for v in lists.values() for e in v]
        self.assertEqual(sorted(e for e in set(everything) if everything.count(e) > 1), [], "an entry in two lists")
        unknown = sorted(r for r in seen if not set(mr.reason_parts("x(%s)->y" % r)) & set(everything))
        self.assertEqual(unknown, [], "a fallback spelling the sheet does not classify: add it to match_review's "
                         "LOST_REASONS (asked, answer not used), TAKEN_REASONS or NOT_LOST_REASONS")
        written = {p for r in seen for p in mr.reason_parts("x(%s)->y" % r)}
        self.assertEqual(sorted(set(everything) - written), [], "a list entry no Java line writes (stale)")
        self.assertEqual(sorted(set(self.DYNAMIC) - sites), [], "a DYNAMIC site no longer in the Java")
        for vals in self.DYNAMIC.values():      # a variable's value is a string literal somewhere in the source
            for v in vals:
                if not re.search(r"\d|[A-Z]|[,:]", v):     # a whole literal, not an assembled one
                    self.assertIn('"%s"' % v, src, v)
        for reason in mr.LOST_REASONS:
            self.assertEqual(mr.classify_auto(dec("x", "auto", "x(%s)->y" % reason)), "LOST", reason)


class AuditFourteenSpellingTest(unittest.TestCase):
    """Audit 14 items 1-5: spellings PlayerControllerLLM writes that fell into "other" (the rows are as the Java writes
    them: PCL "attackers(" + why + ")->none", auto()'s "(err:<Class>)" rewrite, namedCause's render-failed, the no-budget
    play pass and the pay_with drop)."""

    def sheet(self, rows):
        with tempfile.TemporaryDirectory() as d:
            p = os.path.join(d, "game-51-0.jsonl")
            with open(p, "w") as f:
                for r in rows:
                    f.write(json.dumps(r) + "\n")
            r = mr.review(p)
            return r, mr.render(r)

    def test_refused_twice_and_a_hook_exception_are_lost(self):
        for fb in ("attackers(refused twice)->none", "attackers(refused twice, refused)->engine legal x2",
                   "play(err:NullPointerException)->PASS", "sacrifice(err:IllegalStateException)->not paid",
                   "sacrifice-cost(IllegalArgumentException)->first 1"):
            self.assertEqual(mr.classify_auto(dec(fb.split("(")[0], "auto", fb)), "LOST", fb)
        r, text = self.sheet([dec("play", "auto", "play(err:NullPointerException)->PASS")])
        self.assertIn("NullPointerException", text)
        self.assertEqual(r["counts"]["LOST"], 1)

    def test_a_render_failure_a_budget_pass_and_dropped_sources_are_taken(self):
        for fb in ("play(render-failed)->PASS", "play(no-budget)->PASS",
                   "pay_with(1 of 2 named sources dropped)->engine payment for the rest [Lightning Bolt]"):
            self.assertEqual(mr.classify_auto(dec(fb.split("(")[0], "auto", fb)), "TAKEN", fb)
        # A no-budget answer elsewhere is not a play window passed for the seat.
        self.assertEqual(mr.classify_auto(dec("attackers", "auto", "attackers(no-budget)->none")), "other")

    def test_an_unknown_reason_is_on_the_sheet_with_its_line(self):
        r, text = self.sheet([dec("play", "smart"), dec("scry", "auto", "scry(brand-new cause)->top")])
        self.assertEqual(mr.classify_auto(dec("scry", "auto", "scry(brand-new cause)->top")), "UNCLASSIFIED")
        self.assertRegex(text, r"UNCLASSIFIED x1 +line 2 T3  scry: reason 'brand-new cause' not known")
        self.assertEqual(mr.defects(r), 1)


class ZeroModelSeatTest(unittest.TestCase):
    """Review 14: a seat no model decides (CONTROLLER floor/random/ai: the game line's controller_a/b, keyed by deck
    name like the rows' seat) makes its own picks. The floor arm passes every play window as play(no-budget)->PASS
    and the random arm picks with no reason at all: neither is TAKEN or UNCLASSIFIED (canary-floor read TAKEN 1710,
    canary-random UNCLASSIFIED 300). A model seat keeps both classes."""

    GAME = {"t": "game", "seed": 42, "swap": False, "deck_a": "Grixis Reanimator", "deck_b": "Mardu Energy",
            "controller_a": "floor", "controller_b": "floor", "smart_a": "none", "smart_b": "none",
            "winner": "A", "turns": 108, "win_condition": "AllOpponentsLost"}

    @staticmethod
    def row(seat, fallback, dtype="play"):
        return {"t": "decision", "seat": seat, "turn": 1, "phase": "MAIN1", "type": dtype, "n_options": -1,
                "choice": -1, "tier": "auto", "latency_ms": 0, "fallback": fallback, "options": [], "prompt": None,
                "raw_reply": None, "retry_ms": 0, "attempts": 0}

    def sheet(self, rows, **ctl):
        game = dict(self.GAME, **ctl)
        with tempfile.TemporaryDirectory() as d:
            p = os.path.join(d, "game-42-0.jsonl")
            with open(p, "w") as f:
                for r in rows + [game]:
                    f.write(json.dumps(r) + "\n")
            return mr.review(p)

    def test_a_floor_seats_budget_pass_is_its_own_pick(self):
        rows = [self.row("Grixis Reanimator", "play(no-budget)->PASS"), self.row("Mardu Energy", "play(no-budget)->PASS")]
        self.assertEqual(self.sheet(rows)["counts"]["TAKEN"], 0)
        self.assertEqual(self.sheet(rows, controller_a="llm", controller_b="llm")["counts"]["TAKEN"], 2)
        # Mixed: only the model seat's pass is taken from it.
        self.assertEqual(self.sheet(rows, controller_a="llm")["counts"]["TAKEN"], 1)
        self.assertEqual(mr.classify_auto(rows[0], model=False), "other")
        self.assertEqual(mr.classify_auto(rows[0]), "TAKEN")

    def test_a_random_seats_pick_without_a_reason_is_its_own_pick(self):
        rows = [self.row("Grixis Reanimator", None), self.row("Mardu Energy", None, "target")]
        r = self.sheet(rows, controller_a="random", controller_b="ai")
        self.assertEqual((r["counts"]["UNCLASSIFIED"], r["counts"]["other automatic"]), (0, 2))
        self.assertEqual(mr.defects(r), 0)
        # On a model seat the harness decided without saying why: still UNCLASSIFIED.
        r = self.sheet(rows, controller_a="llm", controller_b="random")
        self.assertEqual(r["counts"]["UNCLASSIFIED"], 1)
        self.assertEqual(mr.classify_auto(rows[0]), "UNCLASSIFIED")
        self.assertEqual(mr.classify_auto(rows[0], model=False), "other")
        # An unknown spelling is UNCLASSIFIED whoever decided.
        self.assertEqual(mr.classify_auto(self.row("x", "scry(brand-new cause)->top", "scry"), model=False),
                         "UNCLASSIFIED")

    def test_a_seat_the_game_line_does_not_name_is_read_as_a_model_seat(self):
        # No game line (an unfinished game), or a seat C/D the line has no controller for: the strict reading.
        rows = [self.row("Abzan Armor", "play(no-budget)->PASS")]
        self.assertEqual(self.sheet(rows)["counts"]["TAKEN"], 1)
        game = dict(self.GAME, deck_a="Same", deck_b="Same", controller_a="floor", controller_b="llm")
        self.assertTrue(mr.seat_has_model({"seat": "Same"}, game))
        self.assertFalse(mr.seat_has_model({"seat": "Same"}, dict(game, controller_b="random")))
        self.assertTrue(mr.seat_has_model({"seat": "Same"}, None))


class EngineFilterLintTest(unittest.TestCase):
    """The filter-syntax lint is one regex in three places: the sheet, AskContract and the harness (which says the
    filter in words). They had drifted apart once; this keeps them equal and pins what they catch."""

    def test_the_three_copies_are_one_regex(self):
        root = str(evalpath.REPO)
        spike = os.path.join(root, "forge-overlay", "forge-gui-desktop", "src")
        ask = open(os.path.join(spike, "test", "java", "forge", "spike", "AskContract.java"), encoding="utf-8").read()
        gui = open(os.path.join(spike, "main", "java", "forge", "spike", "PlayerControllerLLM.java"),
                   encoding="utf-8").read()
        java_ask = re.search(r'ENGINE_FILTER = Pattern\.compile\("((?:[^"\\]|\\.)*)"\)', ask).group(1)
        java_gui = re.search(r'ENGINE_FILTER_REGEX = "((?:[^"\\]|\\.)*)"', gui).group(1)
        unescape = lambda j: j.replace("\\\\", "\\")
        self.assertEqual(unescape(java_ask), mr.ENGINE_FILTER.pattern)
        self.assertEqual(unescape(java_gui), mr.ENGINE_FILTER.pattern)

    def test_what_it_catches(self):
        for leak in ("Exile a Card.Blue+Other card", "(must match: Card.nonLand)", "Sacrifice an Eldrazi.Spawn",
                     "Creature.cmcEQX"):
            self.assertTrue(mr.ENGINE_FILTER.search(leak), leak)
        for prose in ("Pay 1 life. Exile a blue card", "your hand (7 cards). Library 50", "Aether Vial @9"):
            self.assertFalse(mr.ENGINE_FILTER.search(prose), prose)

if __name__ == "__main__":
    unittest.main()
