"""fake_model_server: the loopback stub the acceptance stages drive. Its native-tools policy decides
what the `nativetool` stage can prove, so the policy itself is pinned here."""
import argparse
import json
import threading
import unittest
import urllib.error
import urllib.request
from http.server import ThreadingHTTPServer

import sys
import os
sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))  # eval/
import evalpath  # noqa: E402,F401  (every eval script folder on sys.path)
import fake_model_server as fms

TOOLS = [{"type": "function", "function": {"name": n}} for n in ("inspect", "memory_search", "memory_read", "simulate")]


def policy(**kw):
    a = dict(policy="pass", log=None, stall_call=0, stall_ms=0, memory_call=0, native_calls=0, rules_call=0,
             refuse_tools=False, http_error=0, decisions=None, seed="0")
    a.update(kw)
    return fms.Policy(argparse.Namespace(**a))


def body(tools=TOOLS, choice="auto", extra=()):
    return {"tools": tools, "tool_choice": choice, "messages": [{"role": "user", "content": "x @41"}] + list(extra)}


class FakeModelServerTest(unittest.TestCase):
    def test_native_calls_cycle_search_inspect_and_one_malformed_call_then_stop(self):
        p = policy(native_calls=3)
        calls = [p.tool_calls_for(body(tools=TOOLS[:3]), "state @41 here")[0]["function"] for _ in range(3)]
        self.assertEqual([c["name"] for c in calls], ["memory_search", "inspect", "memory_read"])
        self.assertEqual(json.loads(calls[1]["arguments"]), {"target": "@41"})
        with self.assertRaises(ValueError):
            json.loads(calls[2]["arguments"])                       # deliberately not JSON
        self.assertIsNone(p.tool_calls_for(body(tools=TOOLS[:3]), "state"))   # the allowance is spent

    def test_no_call_without_tools_when_forbidden_or_after_a_tool_result(self):
        p = policy(native_calls=9)
        self.assertIsNone(p.tool_calls_for({"messages": []}, "x"))
        self.assertIsNone(p.tool_calls_for(body(choice="none"), "x"))
        self.assertIsNone(p.tool_calls_for(body(extra=[{"role": "tool", "content": "r"}]), "x"))

    def test_simulate_policy_previews_the_options_of_a_play_decision(self):
        """`simulate` is declared on every ask of a lookahead seat (the tool list opens the cache prefix),
        so the fake model previews only where a model would: a play decision, whose menu ends with PASS."""
        menu = "Choose ONE action:\n  1) CAST X\n  2) PLAY LAND\n  3) PASS (do nothing)"
        play = {"tools": TOOLS, "tool_choice": "auto", "messages": [{"role": "user", "content": menu}]}
        p = policy(policy="simulate")
        c = p.tool_calls_for(play, menu)[0]["function"]
        self.assertEqual((c["name"], json.loads(c["arguments"])), ("simulate", {"option": 1}))
        second = p.tool_calls_for(play, menu)[0]["function"]
        self.assertEqual(json.loads(second["arguments"]), {"option": 1, "then": [2]})      # every other one is a line
        # ... and every third one asks for PASS, whose menu number is read off the prompt, so the
        # acceptance game exercises the PASS preview (served, not refused).
        third = p.tool_calls_for(play, menu)[0]["function"]
        self.assertEqual(json.loads(third["arguments"]), {"option": 3})
        self.assertIsNone(p.tool_calls_for(body(), "x"))                      # no play menu: no preview
        self.assertIsNone(p.tool_calls_for(body(tools=TOOLS[:3]), "x"))       # not offered, no allowance

    def test_text_replies_are_always_a_legal_format(self):
        p = policy()
        self.assertEqual(p.reply_for("Keep? KEEP or MULLIGAN", 1), "KEEP")
        self.assertEqual(p.reply_for("Choose:\n  1) A\n  2) B\n  3) PASS\nCHOICE: <number>", 1), "CHOICE: 3")
        self.assertEqual(policy(policy="first").reply_for("  1) A\n  2) B\nCHOICE: <n>", 1), "CHOICE: 1")
        self.assertEqual(policy(policy="simulate").reply_for("  1) PLAY LAND\n  2) PASS\nCHOICE: <n>", 1), "CHOICE: 1")
        self.assertEqual(p.reply_for("PICKS: <numbers>", 1), "PICKS: none")

    def test_the_gaming_policies_never_answer(self):
        self.assertEqual(policy(policy="empty").reply_for("  1) A\n  2) B\nCHOICE: <n>", 1), "")
        g = policy(policy="garbage").reply_for("  1) A\n  2) B\nCHOICE: <n>", 1)
        self.assertNotRegex(g, r"CHOICE:\s*\d|PICKS:\s*(\d|none)|BLOCKS:\s*none|\bKEEP\b")


    def test_the_random_policy_answers_within_every_bound_and_replays_by_seed(self):
        def ask(p, content):
            msgs = [{"role": "user", "content": content}]
            props = fms.Policy.decision_props(msgs)
            return json.loads(p.random_answer(msgs, props, set(), lambda n, a: {"name": n, "arguments": json.dumps(a)})[0]["arguments"])
        menu = "call `answer` with `option`.\n  1) CAST X\n  2) CAST Y\n  3) PASS"
        picks = "call `answer` with `options`.\n`options`: the numbers you pick, between 1 and 2\n  1) a\n  2) b\n  3) c"
        split = "call `answer` with `amounts`.\n`amounts`: 3 numbers in the order listed, summing to 5"
        num = "call `answer` with `number`.\n`number`: an integer from 2 through 6"
        blocks = "call `answer` with `blocks`.\nATTACKERS: 1 = Bear; 2 = Elf\nYOUR BLOCKERS: 1 = Wall; 2 = Ape; 3 = Rat"
        p = policy(policy="random", seed="kw03")
        seen = set()
        for _ in range(40):
            seen.add(ask(p, menu)["option"])
            o = ask(p, picks)["options"]
            self.assertTrue(1 <= len(o) <= 2 and set(o) <= {1, 2, 3} and len(set(o)) == len(o))
            a = ask(p, split)["amounts"]
            self.assertEqual((len(a), sum(a), min(a) >= 0), (3, 5, True))
            self.assertTrue(2 <= ask(p, num)["number"] <= 6)
            for b in ask(p, blocks)["blocks"]:
                self.assertTrue(1 <= b["blocker"] <= 3 and 1 <= b["attacker"] <= 2)
        self.assertEqual(seen, {1, 2, 3}, "every option is drawn")
        run = lambda seed: [ask(q, menu)["option"] for q in [policy(policy="random", seed=seed)] for _ in range(12)]  # noqa: E731
        self.assertEqual(run("kw03"), run("kw03"), "a seed replays")
        self.assertNotEqual(run("kw03"), run("kw04"))


    def test_the_random_policy_looks_up_now_and_then_with_legal_arguments(self):
        menu = "Choose ONE action:\n  1) CAST X @12\n  2) PLAY LAND Y @13\n  3) PASS (do nothing)"
        play = {"tools": TOOLS + [{"type": "function", "function": {"name": "answer"}}], "tool_choice": "auto",
                "messages": [{"role": "user", "content": menu}]}
        p = policy(policy="random", seed="kw01")
        seen = set()
        for _ in range(60):
            out = p.lookup_calls(play, menu, ["inspect", "memory_search", "simulate"], lambda n, a: {"name": n, "arguments": a})
            if out:
                c = out[0]
                seen.add(c["name"])
                if c["name"] == "simulate":
                    self.assertIn(c["arguments"]["option"], (1, 2, 3))
                if c["name"] == "inspect":
                    self.assertIn(c["arguments"]["target"], ("@12", "@13"))
        self.assertTrue({"simulate", "inspect"} <= seen, seen)
        # A target choice of a play is previewed too, by a target's number.
        ask = "Choose the TARGET for Lightning Bolt:\n  1) Rival\n  2) Grizzly Bears @9\n  3) CANCEL: go back"
        tgt = {"tools": play["tools"], "tool_choice": "auto", "messages": [{"role": "user", "content": ask}]}
        targets = [c[0]["arguments"]["option"] for c in
                   (p.lookup_calls(tgt, ask, ["simulate"], lambda n, a: {"name": n, "arguments": a}) for _ in range(40)) if c]
        self.assertTrue(targets and set(targets) <= {1, 2, 3}, targets)


def post(port, body):
    """POST one chat completion to the stub; (status, parsed body), an HTTP error included."""
    req = urllib.request.Request("http://127.0.0.1:%d/v1/chat/completions" % port, data=json.dumps(body).encode(),
                                 headers={"Content-Type": "application/json"})
    try:
        with urllib.request.urlopen(req, timeout=5) as r:
            return r.status, json.loads(r.read())
    except urllib.error.HTTPError as e:
        return e.code, json.loads(e.read())


def serve(p):
    """The stub on a free port with policy `p`; the caller shuts it down."""
    fms.Handler.policy = p
    srv = ThreadingHTTPServer(("127.0.0.1", 0), fms.Handler)
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    return srv


# The fixed `answer` schema: every field named, so the legal values come off the question (decision_props).
FIXED = [{"type": "function", "function": {"name": "answer", "parameters": {"properties": {
    k: {} for k in ("option", "options", "keep", "blocks", "number", "amounts", "card")}}}}]
TYPE_ASK = ("DECISION: Name a creature type [Gathering Stone: As this artifact enters, choose a creature type.]. 357 are "
            "legal; the ones on your own cards: Spirit, Plant, Centaur, Sphinx, Human.\nANSWER: call `answer` with "
            "`card`: the creature type you choose (a type, not a card name).\n")
TYPE_ASK_BARE = ("DECISION: Name a creature type [Cavern of Souls]. 357 are legal.\nANSWER: call `answer` with `card`: "
                 "the creature type you choose (a type, not a card name).\n")
SPLIT_ASK = ("DECISION: Split 3 for Arc Lightning @11 2{R} [Arc Lightning deals 3 damage divided as you choose among one, two, "
             "or three targets.] among the chosen targets, in order, at least 1 each.\nOptions:\n  1) opponent\n  2) Elf"
             "\n  3) Bear\nANSWER: call `answer` with `amounts`: 3 numbers in the order listed, summing to 3.\n")
CANCEL_PICK = ("DECISION: Choose the cards to sacrifice.\nOptions:\n  1) Elf\n  2) Bear\n  3) Wall\n  4) CANCEL\n"
               "ANSWER: call `answer` with `options`: the numbers you pick, exactly 2, none of them 4; or 4 alone, "
               "to cancel the play.\n")
NAME_ASK = ("DECISION: NAME A CARD [Dispossess: Choose an artifact card name.] This spell targets: YOU (fz14). Name an "
            "artifact card.\nANSWER: call `answer` with `card`: the exact card name.\n")
MUST_BLOCK = "Wall 0/4 @14 must block an attacker, but has not been assigned to block any."
PLAIN_BLOCKS = ("DECISION: COMBAT — declare blockers. Incoming: Bear 2/2 @66, Elf 1/1 @61.\n"
                "ATTACKERS: 1 = Bear 2/2 @66; 2 = Elf 1/1 @61\nYOUR BLOCKERS: 1 = Wall 0/4 @14; 2 = Ape 3/3 @15; "
                "3 = Rat 1/1 @16\nANSWER: call `answer` with `blocks`: pairs of a blocker number and an attacker "
                "number (an empty list for no blocks).\n")
REQUIRED_BLOCKS = ("DECISION: COMBAT — declare blockers. Incoming: Bear 2/2 @66, Elf 1/1 @61.\n"
                   "ATTACKERS: 1 = Bear 2/2 @66; 2 = Elf 1/1 @61\nYOUR BLOCKERS: 1 = Wall 0/4 @14; 2 = Ape 3/3 @15; "
                   "3 = Rat 1/1 @16\nREQUIRED: no blocks is not legal here: " + MUST_BLOCK + "\nANSWER: call "
                   "`answer` with `blocks`: pairs of a blocker number and an attacker number.\n")


class FakeModelAnswerKindsTest(unittest.TestCase):
    """The four ask kinds the free sweeps lost to the fake's own limits: each now gets a legal answer."""

    def ask(self, name, content, seed="s1", p=None, error=None):
        p = p or policy(policy=name, seed=seed, answer_tool=True, answer_invalid=0)
        msgs = [{"role": "user", "content": content}]
        if error:
            msgs += [{"role": "assistant", "content": ""}, {"role": "tool", "content": "ERROR: " + error}]
        out = p.answer_calls({"tools": FIXED}, msgs, {"answer"}, lambda n, a: {"name": n, "arguments": json.dumps(a)})
        return json.loads(out[-1]["arguments"])

    def test_a_type_ask_is_answered_with_a_listed_type_and_another_after_a_refusal(self):
        own = {"Spirit", "Plant", "Centaur", "Sphinx", "Human"}
        self.assertEqual(self.ask("first", TYPE_ASK)["card"], "Spirit")
        self.assertEqual(self.ask("first", TYPE_ASK, error='"Spirit" is not a legal creature type here.')["card"], "Plant")
        self.assertEqual(self.ask("first", TYPE_ASK_BARE)["card"], "Human")
        p = policy(policy="random", seed="t", answer_tool=True, answer_invalid=0)
        got = {self.ask("random", TYPE_ASK, p=p)["card"] for _ in range(30)}
        self.assertTrue(got <= own and len(got) > 1, got)
        self.assertNotEqual(self.ask("random", TYPE_ASK, error='"Spirit" is not a legal creature type here.',
                                     p=policy(policy="random", seed="t", answer_tool=True, answer_invalid=0))["card"], "Spirit")
        bare = {self.ask("random", TYPE_ASK_BARE, p=p)["card"] for _ in range(30)}
        self.assertTrue(bare <= set(fms.CREATURE_TYPES), bare)

    def test_a_colour_ask_whose_picks_may_repeat_gets_every_pick_and_other_asks_replay_as_before(self):
        # Culling Ritual's three mana over two colours: "exactly 3" picks from 2 rows (PlayerControllerLLM's
        # colour ask). The fake once sent [1, 2] (first) and the tool refused it: the answer was lost.
        rep = ("Choose the colors of 3 mana in any combination: exactly 3 picks, one per mana; the same color may "
               "repeat. Answer with the `options` field.\ncall `answer` with `options`.\n"
               "`options`: the numbers you pick, exactly 3\n  1) white\n  2) black")
        norep = ("call `answer` with `options`.\n`options`: the numbers you pick, between 0 and 3\n"
                 "  1) a\n  2) b\n  3) c\n  4) d")
        self.assertEqual(self.ask("first", rep)["options"], [1, 2, 1])
        p = policy(policy="random", seed="r7", answer_tool=True, answer_invalid=0)
        got = [self.ask("random", c, p=p)["options"] for c in (rep, norep, norep, norep, norep)]
        self.assertEqual(len(got[0]), 3)
        self.assertTrue(set(got[0]) <= {1, 2})
        # Pinned on the code before the change: an ask without repeats draws the same stream (gauntlet seeds).
        self.assertEqual(got[1:], [[], [], [], [1, 3, 2]])
        p = policy(policy="random", seed="r8", answer_tool=True, answer_invalid=0)
        for _ in range(20):
            o = self.ask("random", rep, p=p)["options"]
            self.assertTrue(len(o) == 3 and set(o) <= {1, 2}, o)
        self.assertEqual(self.ask("first", norep)["options"], [1])

    def test_a_split_with_a_minimum_gives_every_target_at_least_that_much(self):
        self.assertEqual(self.ask("first", SPLIT_ASK)["amounts"], [1, 1, 1])
        five = SPLIT_ASK.replace("3 numbers", "2 numbers").replace("summing to 3", "summing to 5")
        self.assertEqual(self.ask("first", five)["amounts"], [3, 2])
        p = policy(policy="random", seed="t", answer_tool=True, answer_invalid=0)
        for _ in range(30):
            a = self.ask("random", SPLIT_ASK.replace("summing to 3", "summing to 7"), p=p)["amounts"]
            self.assertEqual((len(a), sum(a), min(a) >= 1), (3, 7, True), a)
        a = self.ask("random", five, error="the amounts must be at least 1 each.", p=p)["amounts"]
        self.assertEqual((sum(a), min(a) >= 1), (5, True), a)
        # A split with no stated minimum (damage assignment) is answered as before.
        plain = "call `answer` with `amounts`: 2 numbers in the order listed, summing to 3."
        self.assertEqual(self.ask("first", plain)["amounts"], [3, 0])

    def test_a_pick_with_a_cancel_row_sends_that_row_alone_or_not_at_all(self):
        self.assertEqual(self.ask("first", CANCEL_PICK)["options"], [1, 2])
        p = policy(policy="random", seed="t", answer_tool=True, answer_invalid=0)
        alone = 0
        for _ in range(80):
            o = self.ask("random", CANCEL_PICK, p=p)["options"]
            if 4 in o:
                self.assertEqual(o, [4])
                alone += 1
            else:
                self.assertTrue(len(set(o)) == 2 and set(o) <= {1, 2, 3}, o)
        self.assertTrue(0 < alone < 30, alone)
        for _ in range(10):
            self.assertNotIn(4, self.ask("random", CANCEL_PICK, error="pick exactly 2.", p=p)["options"])

    def test_a_ranged_pick_with_a_cancel_row_takes_the_first_rows_unless_that_takes_the_cancel_row_with_others(self):
        def ranged(rows, lo, hi, cancel):
            opts = "".join("  %d) %s\n" % (i + 1, r) for i, r in enumerate(rows))
            return ("DECISION: Choose the cards to sacrifice.\nOptions:\n" + opts + "ANSWER: call `answer` with "
                    "`options`: the numbers you pick, between %d and %d, none of them %d; or %d alone, to cancel "
                    "the play.\n" % (lo, hi, cancel, cancel))
        self.assertEqual(self.ask("first", ranged(["Elf", "Bear", "CANCEL"], 1, 2, 3))["options"], [1])
        # The first row is the cancel row and one is wanted: that row alone is legal, and it stays the answer.
        self.assertEqual(self.ask("first", ranged(["CANCEL", "Elf", "Bear"], 1, 2, 1))["options"], [1])
        # Two wanted and the first two take the cancel row with another: the first two other rows instead.
        self.assertEqual(self.ask("first", ranged(["Elf", "CANCEL", "Bear", "Wall"], 2, 3, 2))["options"], [1, 3])

    def test_the_question_is_the_current_ask_never_an_older_one(self):
        newer = "DECISION: Name a card.\nANSWER: name it.\n"
        msgs = [{"role": "user", "content": CANCEL_PICK}, {"role": "assistant", "content": ""},
                {"role": "tool", "content": "ok"}, {"role": "user", "content": newer}]
        self.assertEqual(fms.question(msgs), newer)
        nudged = [{"role": "user", "content": CANCEL_PICK}, {"role": "assistant", "content": "I pick 1"},
                  {"role": "user", "content": "You did not call `answer`, so nothing was done. Call `answer` now."}]
        self.assertEqual(fms.question(nudged), CANCEL_PICK)

    def blocks_after(self, name, content, refusals, seed="s1"):
        """The `blocks` answered to `content` after `refusals` refused declarations in the same conversation."""
        p = policy(policy=name, seed=seed, answer_tool=True, answer_invalid=0)
        msgs = [{"role": "user", "content": content}]
        for _ in range(refusals):
            msgs += [{"role": "assistant", "content": ""}, {"role": "tool", "content": "ERROR: " + MUST_BLOCK
                     + " Nothing was done. Call `answer` again with a legal value."}]
        out = p.answer_calls({"tools": FIXED}, msgs, {"answer"}, lambda n, a: {"name": n, "arguments": json.dumps(a)})
        return [(b["blocker"], b["attacker"]) for b in json.loads(out[-1]["arguments"])["blocks"]]

    def test_a_blockers_ask_that_requires_a_block_gets_one_pair_then_the_next_after_each_refusal(self):
        self.assertEqual(self.blocks_after("first", REQUIRED_BLOCKS, 0), [(1, 1)])
        self.assertEqual([self.blocks_after("first", REQUIRED_BLOCKS, k)[0] for k in range(1, 7)],
                         [(1, 2), (2, 1), (2, 2), (3, 1), (3, 2), (1, 1)])
        self.assertEqual(self.blocks_after("first", PLAIN_BLOCKS, 0), [], "no REQUIRED line: no blocks, as before")
        self.assertEqual(self.blocks_after("first", PLAIN_BLOCKS, 1), [])
        got = {tuple(self.blocks_after("random", REQUIRED_BLOCKS, k, seed=s)) for s in "abcdefgh" for k in (0, 1)}
        self.assertTrue(all(len(g) == 1 and 1 <= g[0][0] <= 3 and 1 <= g[0][1] <= 2 for g in got), got)
        self.assertTrue(len(got) > 1, got)
        self.assertEqual(self.blocks_after("random", REQUIRED_BLOCKS, 0, seed="q"),
                         self.blocks_after("random", REQUIRED_BLOCKS, 0, seed="q"), "a seed replays")

    def test_a_card_name_ask_for_a_kind_names_a_card_of_that_kind(self):
        self.assertEqual(self.ask("first", NAME_ASK)["card"], "Sol Ring")
        bare = NAME_ASK.replace("Name an artifact card.", "Name a card.")
        self.assertEqual(self.ask("first", bare)["card"], "Lightning Bolt")
        p = policy(policy="random", seed="t", answer_tool=True, answer_invalid=0)
        nonland = NAME_ASK.replace("Name an artifact card.", "Name a nonland card.")
        for _ in range(20):
            self.assertIn(self.ask("random", NAME_ASK, p=p)["card"], fms.CARD_NAMES["artifact"])
            self.assertNotEqual(self.ask("random", nonland, p=p)["card"], "Island")


class RefuseToolsTest(unittest.TestCase):
    """--refuse-tools over real HTTP: the 404 wording is the one OpenRouterBridge.refusesTools reads."""

    def test_a_request_with_tools_is_refused_and_one_without_is_answered(self):
        srv = serve(policy(refuse_tools=True))
        try:
            port = srv.server_address[1]
            status, out = post(port, body())
            self.assertEqual(status, 404)
            self.assertIn("support tool use", out["error"]["message"])
            status, out = post(port, {"messages": [{"role": "user", "content": "  1) A\n  2) PASS\nCHOICE: <n>"}]})
            self.assertEqual((status, out["choices"][0]["message"]["content"]), (200, "CHOICE: 2"))
        finally:
            srv.shutdown()
            srv.server_close()


class HttpErrorTest(unittest.TestCase):
    """--http-error 402: the provider refuses every call the way OpenRouter does when the credits run out
    (issue #369), so a zero-cost game shows what a dead bridge leaves on the game line."""

    def test_an_out_of_credits_provider_refuses_every_request_with_402(self):
        srv = serve(policy(http_error=402))
        try:
            port = srv.server_address[1]
            for b in (body(), {"messages": [{"role": "user", "content": "  1) A\n  2) PASS\nCHOICE: <n>"}]}):
                status, out = post(port, b)
                self.assertEqual(status, 402)
                self.assertIn("exceed your available credits", out["error"]["message"])
        finally:
            srv.shutdown()
            srv.server_close()

if __name__ == "__main__":
    unittest.main()


class DecisionsBesideChatTest(unittest.TestCase):
    """--decisions: a jev: seat with an LLM partner (HybridBridge) reaches both stubs through one loopback base."""

    def test_a_decisions_request_is_answered_beside_chat(self):
        srv = serve(policy(decisions="first"))
        try:
            port = srv.server_address[1]
            dec = {"model": "m", "state": {"x": 1},
                   "questions": {"move": {"type": "choice", "instructions": "?", "criteria": {"a": "A", "b": "B"}}}}
            req = urllib.request.Request("http://127.0.0.1:%d/api/alpha/decisions" % port, data=json.dumps(dec).encode(),
                                         headers={"Content-Type": "application/json"})
            with urllib.request.urlopen(req, timeout=5) as r:
                out = json.loads(r.read())
            self.assertEqual(out["answers"]["move"]["choice"], "a")
            status, chat = post(port, {"messages": [{"role": "user", "content": "  1) A\n  2) PASS\nCHOICE: <n>"}]})
            self.assertEqual(status, 200)
        finally:
            srv.shutdown()
            srv.server_close()
