"""jev_probe: the offline probe set's scorer and sender. What counts as a match, what the floors are, and when a send
is refused decide whether a later paid measurement means anything, so each is pinned here, against the loopback
Decisions server (eval/fake_decisions_server.py) where a request is sent."""
import contextlib
import io
import json
import os
import sys
import tempfile
import threading
import unittest

import module_tmp

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))  # eval/
import evalpath  # noqa: E402,F401  (every eval script folder on sys.path)
import fake_decisions_server as fds  # noqa: E402
import jev_probe as jp  # noqa: E402


def row(kind, typ, questions, expected, variant="v3"):
    return {"t": "jev_probe", "version": "jev-probe-v1", "variant": variant, "bridge_version": "decisions-bridge-" + variant,
            "kind": kind, "type": typ, "prompt_sha1": "x", "args": {},
            "requests": [{"state": {"game": "the board " * 50}, "questions": questions, "expected": expected}]}


MENU = {"decision": {"type": "choice", "instructions": "Which?", "criteria": {"1": "CAST Bolt", "2": "PASS"}}}
PICKS = {"option1": {"type": "noul", "instructions": "pick 1?"}, "option2": {"type": "noul", "instructions": "pick 2?"}}
ROWS = [row("ONE", "play", MENU, {"decision": "1"}),
        row("ONE", "play", MENU, {"decision": "2"}),
        row("MANY", "sacrifice", PICKS, {"option1": True, "option2": False}),
        {"t": "jev_probe", "variant": "v3", "bridge_version": "decisions-bridge-v3", "kind": "CARD", "type": "name",
         "refusal": "naming a card has no closed list of options"}]


def args(*argv):
    a = jp.main.__globals__["argparse"].Namespace(**{"dataset": None, "variant": "v3", "model": jp.DEFAULT_MODEL,
                                                       "endpoint": None, "send": False, "budget_usd": None,
                                                       "limit": None, "timeout": 10.0, "answers": None, "json": None,
                                                       "shuffle": None})
    for k, v in zip(argv[::2], argv[1::2]):
        setattr(a, k, v)
    return a


def setUpModule():
    module_tmp.isolate(__name__)


class ScoreTest(unittest.TestCase):
    def test_a_match_is_every_question_answered_as_expected_beside_two_floors(self):
        answers = {0: {"decision": {"type": "choice", "choice": "1", "probabilities": {"1": 0.8, "2": 0.2}}},
                   1: {"decision": {"type": "choice", "choice": "1", "probabilities": {"1": 0.6, "2": 0.4}}},
                   2: {"option1": {"type": "noul", "noul": 0.9}, "option2": {"type": "noul", "noul": 0.7}}}
        rep = jp.score(ROWS, lambda ri, qi: answers.get(ri, {}))
        self.assertEqual(rep["type:play"]["matched"], 1)
        self.assertEqual(rep["type:play"]["match_rate"], 0.5)
        self.assertAlmostEqual(rep["type:play"]["mean_p_expected"], (0.8 + 0.4) / 2)
        self.assertEqual(rep["type:play"]["floor_first_key"], 0.5)     # always "1"
        self.assertEqual(rep["type:play"]["floor_last_key"], 0.5)      # always PASS
        self.assertEqual(rep["type:sacrifice"]["matched"], 0)          # option 2 said yes: not the line's picks
        self.assertEqual(rep["all"]["decisions"], 4)
        self.assertEqual(rep["all"]["asked_labelled"], 3)
        self.assertEqual(rep["kind:CARD"]["unasked_reasons"], {"naming a card has no closed list of options": 1})

    def test_a_refusal_or_a_missing_answer_is_no_match(self):
        self.assertEqual(jp.question_matches({"type": "refusal"}, "1"), (False, 0.0))
        self.assertEqual(jp.question_matches(None, True), (False, 0.0))
        self.assertEqual(jp.question_matches({"type": "noul", "noul": 0.5}, True), (True, 0.5))


class SendTest(unittest.TestCase):
    def setUp(self):
        self.dir = tempfile.mkdtemp()
        self.set = os.path.join(self.dir, "set.jsonl")
        with open(self.set, "w") as f:
            for r in ROWS:
                f.write(json.dumps(r) + "\n")
        self.log = os.path.join(self.dir, "requests.jsonl")
        srv = fds.serve(fds.parser().parse_args(["--policy", "first", "--log", self.log]))
        threading.Thread(target=srv.serve_forever, daemon=True).start()
        self.addCleanup(srv.server_close)
        self.addCleanup(srv.shutdown)
        self.base = "http://127.0.0.1:%d/api/v1" % srv.server_address[1]

    def run_quiet(self, a, environ):
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            rc = jp.run_set(a, environ)
        return rc, out.getvalue()

    def test_a_dry_run_prints_the_calls_and_the_cost_and_sends_nothing(self):
        rc, out = self.run_quiet(args("dataset", self.set, "endpoint", self.base), {})
        self.assertEqual(rc, 0)
        self.assertIn("3 requests", out)
        self.assertIn("dry run", out)
        self.assertFalse(os.path.exists(self.log) and open(self.log).read())

    def test_loopback_is_asked_every_request_with_its_state_and_questions_and_scored(self):
        rep_path = os.path.join(self.dir, "rep.json")
        rc, out = self.run_quiet(args("dataset", self.set, "endpoint", self.base, "send", True, "budget_usd", 0.0,
                                      "json", rep_path), {})
        self.assertEqual(rc, 0, out)
        sent = [json.loads(l) for l in open(self.log)]
        self.assertEqual(len(sent), 3)
        self.assertFalse(any(s["has_authorization"] for s in sent))
        self.assertEqual(sent[0]["questions"], MENU)
        self.assertEqual(sent[0]["model"], "typesafe/jev-1.14")
        rep = json.load(open(rep_path))
        # The stub's `first` policy takes key "1" and says yes to every noul.
        self.assertEqual(rep["groups"]["type:play"]["matched"], 1)
        self.assertEqual(rep["groups"]["type:sacrifice"]["matched"], 0)
        self.assertEqual(rep["requests_sent"], 3)

    def test_a_real_endpoint_needs_consent_a_key_and_a_budget(self):
        real = "https://openrouter.ai/api/v1"
        with self.assertRaises(SystemExit) as cm:
            self.run_quiet(args("dataset", self.set, "endpoint", real, "send", True, "budget_usd", 1.0), {})
        self.assertIn("OPENROUTER_ALLOW_EGRESS", str(cm.exception.code))
        with self.assertRaises(SystemExit) as cm:
            self.run_quiet(args("dataset", self.set, "endpoint", real, "send", True, "budget_usd", 1.0),
                           {"OPENROUTER_ALLOW_EGRESS": "1"})
        self.assertIn("no OPENROUTER_API_KEY", str(cm.exception.code))
        with self.assertRaises(SystemExit) as cm:
            self.run_quiet(args("dataset", self.set, "endpoint", self.base, "send", True), {})
        self.assertIn("--budget-usd", str(cm.exception.code))
        # The estimate is checked against the budget before anything is sent.
        with self.assertRaises(SystemExit) as cm:
            self.run_quiet(args("dataset", self.set, "endpoint", real, "send", True, "budget_usd", 1e-9),
                           {"OPENROUTER_ALLOW_EGRESS": "1", "OPENROUTER_API_KEY": "k"})
        self.assertIn("over --budget-usd", str(cm.exception.code))
        self.assertEqual(jp.endpoint("http://127.0.0.1:5/api/v1/"), "http://127.0.0.1:5/api/alpha/decisions")

    def test_a_variant_the_set_does_not_hold_is_refused(self):
        with self.assertRaises(SystemExit) as cm:
            jp.load_set(self.set, "v9")
        self.assertIn("no rows of variant v9", str(cm.exception.code))


class ShuffleTest(unittest.TestCase):
    def test_a_shuffle_reorders_choice_criteria_only_and_is_seeded(self):
        qs = {"move": {"type": "choice", "criteria": {k: "t" + k for k in "abcdefgh"}}, "gate": {"type": "noul"}}
        one, two = jp.shuffled(qs, 1), jp.shuffled(qs, 1)
        self.assertEqual(list(one["move"]["criteria"]), list(two["move"]["criteria"]))
        self.assertNotEqual(list(one["move"]["criteria"]), list("abcdefgh"))
        self.assertEqual(one["move"]["criteria"], qs["move"]["criteria"])     # same keys, same texts
        self.assertEqual(one["gate"], qs["gate"])
        self.assertIs(jp.shuffled(qs, None), qs)


class ThresholdTest(unittest.TestCase):
    def test_the_best_cut_is_read_from_the_recorded_nouls(self):
        rows = [row("MANY", "x", PICKS, {"pick_any": want}) for want in (True, True, False, False)]
        nouls = [0.45, 0.6, 0.2, 0.1]   # the yeses sit at 0.45 and 0.6: 0.5 misreads one
        answers = {(i, 0): {"pick_any": {"type": "noul", "noul": p}} for i, p in enumerate(nouls)}
        t = jp.threshold_table(rows, answers)["companion"]
        self.assertEqual(t["n"], 4)
        self.assertEqual(t["at_0.5"], 0.75)
        self.assertEqual(t["at_best"], 1.0)
        self.assertTrue(0.2 < t["best"] <= 0.45, t["best"])

    def test_the_gate_is_cut_on_the_mean_with_the_pass_noul_inverted(self):
        gate = {"gate_act": True, "gate_window": True, "gate_pass": False}
        r = row("ONE", "play", MENU, dict(gate, move_all="1"))
        ans = {(0, 0): {"gate_act": {"type": "noul", "noul": 0.9}, "gate_window": {"type": "noul", "noul": 0.6},
                        "gate_pass": {"type": "noul", "noul": 0.3}}}
        t = jp.threshold_table([r], ans)["gate"]
        self.assertEqual(t["n"], 1)
        self.assertEqual(t["curve"][0.7], 1.0)     # mean (0.9 + 0.6 + 0.7) / 3 = 0.733
        self.assertEqual(t["curve"][0.75], 0.0)


class BuildTest(unittest.TestCase):
    def test_the_decision_type_is_joined_by_the_prompts_hash(self):
        d = tempfile.mkdtemp()
        with open(os.path.join(d, "game-1-2.jsonl"), "w") as f:
            f.write(json.dumps({"t": "decision", "type": "target", "prompt": "P1"}) + "\n")
        types = jp.decision_types(d)
        rows = jp.label_rows([{"prompt_sha1": jp.sha1("P1")}, {"prompt_sha1": "zz"}], types, {"kind": "written"})
        self.assertEqual([r["type"] for r in rows], ["target", "unknown"])
        self.assertEqual(rows[0]["source"], {"kind": "written"})


if __name__ == "__main__":
    unittest.main()
