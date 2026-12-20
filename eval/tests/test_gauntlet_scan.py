"""gauntlet_scan.py: a clean run passes; each kind of harness defect in a game fails it."""
import contextlib
import io
import json
import os
import tempfile
import unittest

import sys
sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))  # eval/
import evalpath  # noqa: E402,F401  (every eval script folder on sys.path)
import module_tmp  # noqa: E402
import gauntlet_scan as gs

CLEAN = "[kw00] [TALLY] smart=28 fast=0 auto=9 ai=0 textParses=0\n"


def setUpModule():
    module_tmp.isolate(__name__)


def run_dir(games):
    root = tempfile.mkdtemp()
    for tag, (log, exit_code, winner) in games.items():
        d = os.path.join(root, "g-" + tag)
        os.makedirs(d)
        with open(os.path.join(d, "game.log"), "w") as f:
            f.write(log)
        with open(os.path.join(d, "exit_code"), "w") as f:
            f.write(exit_code)
        with open(os.path.join(d, "game-1.jsonl"), "w") as f:
            f.write(json.dumps({"t": "game", "turns": 12, "winner": winner}) + "\n")
    return root


def scan(root):
    with contextlib.redirect_stdout(io.StringIO()):
        return gs.scan(root)


class GauntletScanTest(unittest.TestCase):
    def test_a_clean_run_passes(self):
        self.assertEqual(scan(run_dir({"kw00": (CLEAN, "0", "B")})), 0)

    def test_a_winner_on_an_unscorable_game_fails(self):
        # #430: a cut log or a dead bridge has a winner on its line, but the seat did not fully play it.
        for extra in ({"eval_log_write_failed": True}, {"bridge_down_decisions_a": 3}):
            root = run_dir({"kw00": (CLEAN, "0", "B")})
            path = os.path.join(root, "g-kw00", "game-1.jsonl")
            row = dict(json.loads(open(path).readline()), **extra)
            with open(path, "w") as f:
                f.write(json.dumps(row) + "\n")
            out = io.StringIO()
            with contextlib.redirect_stdout(out):
                self.assertEqual(gs.scan(root), 1, extra)
            self.assertIn("unscorable game", out.getvalue())

    def test_a_swallowed_exception_fails_unless_its_site_is_expected(self):
        # CENSUS.md step 4: a [SWALLOWED] line is state or a play the seat lost; an (expected) site is a control path.
        bad = "[SWALLOWED] SeatObservation.describe#1 IllegalStateException: no zone @ x\n" + CLEAN
        ok = "[SWALLOWED] LlmSpikeGui.parse#1 (expected) NumberFormatException: x @ y\n" + CLEAN
        self.assertEqual(scan(run_dir({"kw00": (bad, "0", "B")})), 1)
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            self.assertEqual(gs.scan(run_dir({"kw00": (ok, "0", "B")})), 0)
        self.assertIn("1 swallowed at an (expected) site", out.getvalue())

    def test_an_untested_failure_is_counted_apart_and_fails_only_when_repeated_in_one_state(self):
        def line(state, card="Goblin Wardriver @3"):
            return ("[kw00] [ROUTER] play: untested play could not be paid: %s -> nothing was played (state %s)\n"
                    % (card, state))
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            self.assertEqual(gs.scan(run_dir({"kw00": (line("0000000a") + line("0000000b") + CLEAN, "0", "B")})), 0)
        self.assertIn("2 untested tries failed", out.getvalue())
        # One play failing twice in one mana state is the suppression rule broken: a stuck window fails at 2, not 41.
        self.assertEqual(scan(run_dir({"kw00": (line("0000000a") + line("0000000a", "Goblin Wardriver @9") + CLEAN,
                                                 "0", "B")})), 1)
        # The same state in two games is two games, not a repeat.
        self.assertEqual(scan(run_dir({"kw00": (line("0000000a") + CLEAN, "0", "B"),
                                       "kw01": (line("0000000a") + CLEAN, "0", "B")})), 0)
        # Distinct states up to the backstop pass; past it the game fails.
        many = "".join(line("%08x" % i) for i in range(gs.UNTESTED_FAIL_CEILING))
        self.assertEqual(scan(run_dir({"kw00": (many + CLEAN, "0", "B")})), 0)
        self.assertEqual(scan(run_dir({"kw00": (many + line("ffffffff") + CLEAN, "0", "B")})), 1)

    def test_a_text_parse_or_an_ai_decision_on_any_seat_fails(self):
        # Audit 14 item 7: only the last [TALLY] was read, so seat A's could hide behind seat B's clean one (the
        # line as PlayerControllerLLM writes it, through p(): "[<seat>] [TALLY] smart=.. ai=.. textParses=..").
        for a in ("[kw00] [TALLY] smart=9 fast=0 auto=2 ai=0 textParses=1 avgSmart=5ms",
                  "[kw00] [TALLY] smart=9 fast=0 auto=2 ai=1 textParses=0 avgSmart=5ms"):
            log = CLEAN + a + "\n[B] [TALLY] smart=4 fast=0 auto=1 ai=0 textParses=0 avgSmart=5ms\n"
            out = io.StringIO()
            with contextlib.redirect_stdout(out):
                self.assertEqual(gs.scan(run_dir({"kw00": (log, "0", "B")})), 1, a)
            self.assertIn("seat kw00", out.getvalue())

    def test_harness_log_lines_are_defects_and_an_engine_refused_attack_is_not(self):
        # Audit 14 item 8, each line as PlayerControllerLLM's p() writes it.
        for bad in ("[kw00] [ROUTER] play: cast Lightning Bolt @12 paid but has no legal target -> the stack refused it",
                    "[kw00] [ROUTER] play: cast Murder @13 has no legal target -> the stack refuses it, nothing was paid",
                    "[kw00] [BLOCK-INVALID] the second block set was not legal either (Grizzly Bears must block)",
                    "[BRIDGE kw00/smart] the state did not render: not asked; the decision takes its fixed legal option",
                    "[kw00] [ROUTER] pay_with: dropped Forest is tapped",
                    "[kw00] [ROUTER] play: a play that failed to pay in this window is not offered again"):
            self.assertEqual(scan(run_dir({"kw00": (bad + "\n" + CLEAN, "0", "B")})), 1, bad)
        ok = "[kw00] [ROUTER] attackers: refused by the engine: Grizzly Bears\n" + CLEAN
        self.assertEqual(scan(run_dir({"kw00": (ok, "0", "B")})), 0)

    def test_an_empty_run_fails(self):
        self.assertEqual(scan(tempfile.mkdtemp()), 1)

    def test_each_defect_fails(self):
        for log in ("[kw00] [FALLBACK->AI] chooseX\n" + CLEAN,
                    "[kw00] [ROUTER] play: FAILED to pay for Braided Net -> nothing was played\n" + CLEAN,
                    "[HEADLESS] game thread threw: java.lang.StackOverflowError\n" + CLEAN,
                    "[kw00] [AUTO-LEGAL] order(unparsed)->as-is\n" + CLEAN,
                    "[PLACEHOLDER-ASKED] kw00/smart (openrouter:x) asked; a seat that asks no model reached it\n" + CLEAN,
                    "[kw00] [TALLY] smart=28 fast=0 auto=9 ai=2 textParses=0\n"):
            self.assertEqual(scan(run_dir({"kw00": (log, "0", "B")})), 1, log)

    def test_a_broken_lookup_fails(self):
        root = run_dir({"kw00": (CLEAN, "0", "B")})
        with open(os.path.join(root, "g-kw00", "game-1.jsonl"), "a") as f:
            f.write(json.dumps({"t": "context_tool", "request": 'TOOL CALL simulate {"option": 2}',
                                "result": "ERROR: preview failed: java.lang.NullPointerException"}) + "\n")
        self.assertEqual(scan(root), 1)

    def test_a_failed_target_is_set_apart_only_when_the_card_is_the_opponents_alone(self):
        # runs/gauntlet-forecast-first: g-kw28's seat failed Govern the Guildless (a harness defect), while in g-kw27 the
        # Forge AI opponent's Karlov's Crossbow failed. The decks the log names decide whose card it is; anything not
        # provably the opponent's alone counts (pr-review of #344: a creature's label, an effect's cast, a trigger).
        d = tempfile.mkdtemp()
        seat_deck, ai_deck = os.path.join(d, "kw27.txt"), os.path.join(d, "kw28.txt")
        with open(seat_deck, "w") as f:
            f.write("2 Goblin Welder\n2 Armor of Thorns\n4 Forest\n")
        with open(ai_deck, "w") as f:
            f.write("3 Karlov's Crossbow\n3 Armor of Thorns\n12 Plains\n")
        decks = ("[DECK] loaded 'kw27': 8 main, 0 sideboard  (%s)\n"
                 "[DECK] loaded 'kw28-ai': 18 main, 0 sideboard  (%s)\n" % (seat_deck, ai_deck))
        fail = "%s (82) - [Couldn't add to stack, failed to target] - [[]]\n  STACK_ADD: %s (82) - [Couldn't add to stack, failed to target] -\n"
        ai = decks + fail % ("Karlov's Crossbow", "Karlov's Crossbow") + CLEAN
        self.assertEqual(scan(run_dir({"kw27": (ai, "0", "B")})), 0, "the opponent's card alone")
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            gs.scan(run_dir({"kw27": (ai, "0", "B")}))
        self.assertIn("not the seat's", out.getvalue(), "the line is reported, not hidden")
        for card in ("Goblin Welder", "Armor of Thorns"):   # the seat's card (a creature), and a card both decks hold
            self.assertEqual(scan(run_dir({"kw27": (decks + fail % (card, card) + CLEAN, "0", "B")})), 1, card)
        # A card the seat played is the seat's, even from the opponent's deck (a stolen Crossbow).
        stolen = decks + "[kw27] [ROUTER] play: activates Karlov's Crossbow @40 [Equip {1}]\n" + fail % (
            "Karlov's Crossbow", "Karlov's Crossbow") + CLEAN
        self.assertEqual(scan(run_dir({"kw27": (stolen, "0", "B")})), 1, "a stolen card's failure is the seat's")
        # No deck lines to tell the side by: counted.
        self.assertEqual(scan(run_dir({"kw27": (fail % ("Karlov's Crossbow", "Karlov's Crossbow") + CLEAN, "0", "B")})), 1)

    def test_an_exception_of_the_forge_ai_opponents_own_is_set_apart(self):
        # Sweep fz2 g-fz20: the Forge AI opponent's own choice threw (NumberFormatException "ChosenPlayerUID",
        # Elephant Resurgence) in AiController, on the game thread the headless launcher starts. Reported apart, not
        # counted; a trace with any other forge.spike frame (the seat's controller) still counts.
        head = ("java.util.concurrent.ExecutionException: java.lang.NumberFormatException: For input string: \"X\"\n"
                "\tat forge.ai.AiController.chooseSpellAbilityToPlayFromList(AiController.java:1689)\n"
                "\tat forge.ai.PlayerControllerAi.chooseSpellAbilityToPlay(PlayerControllerAi.java:850)\n")
        tail = ("\tat forge.game.Match.startGame(Match.java:77)\n"
                "\tat forge.spike.LlmSpikeHeadless.lambda$playGames$1(LlmSpikeHeadless.java:156)\n"
                "Caused by: java.lang.NumberFormatException: For input string: \"X\"\n"
                "\tat forge.ai.AiAttackController.canBlockAnAttacker(AiAttackController.java:322)\n"
                "\t... 12 more\n")
        ai = head + tail + CLEAN
        self.assertEqual(scan(run_dir({"fz20": (ai, "0", "B")})), 0, "the Forge AI opponent's own exception")
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            gs.scan(run_dir({"fz20": (ai, "0", "B")}))
        self.assertIn("the Forge AI opponent's own", out.getvalue(), "the trace is reported, not hidden")
        seat = head + "\tat forge.spike.PlayerControllerLLM.chooseSpellAbilityToPlay(PlayerControllerLLM.java:3800)\n"
        self.assertEqual(scan(run_dir({"fz20": (seat + tail + CLEAN, "0", "B")})), 1, "a seat frame counts")
        bare = ("java.lang.IllegalStateException: boom\n"
                "\tat forge.game.Match.startGame(Match.java:77)\n") + CLEAN
        self.assertEqual(scan(run_dir({"fz20": (bare, "0", "B")})), 1, "not through AiController: counted")

    def test_an_unfinished_game_fails(self):
        self.assertEqual(scan(run_dir({"kw00": (CLEAN, "0", "invalid")})), 1)
        self.assertEqual(scan(run_dir({"kw00": (CLEAN, "3", "B")})), 1)


if __name__ == "__main__":
    unittest.main()
