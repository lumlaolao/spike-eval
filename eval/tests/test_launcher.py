"""eval/launcher.py: the local page that picks a format, decks, seats and models and opens the game in Forge.

plan() is tested as a pure function on a scratch repository and a scratch Forge checkout. The server tests bind
127.0.0.1 on a free port with an injected process starter and model fetcher: no window, JVM, model or network."""
import http.client
import json
import os
import re
import subprocess
import sys
import tempfile
import threading
import unittest
import urllib.parse

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))  # eval/
import evalpath  # noqa: E402,F401  (every eval script folder on sys.path)
import launcher  # noqa: E402

FAKE_KEY = "sk-or-v1-thisisnotarealkey0123456789"


def write(path, text):
    with open(path, "w") as f:
        f.write(text)


def scratch(tmp, built=True):
    """A repository with three decks and the real panels file, and a Forge checkout with two precons."""
    repo = os.path.join(tmp, "repo")
    os.makedirs(os.path.join(repo, "eval", "decks"))
    os.makedirs(os.path.join(repo, "eval", "suites"))
    for name in ("burn", "ur-delver", "hook-clash"):
        write(os.path.join(repo, "eval", "decks", name + ".txt"), "4 Mountain\n")
    with open(str(evalpath.EVAL / "suites" / "panels-v1.json")) as src:
        write(os.path.join(repo, "eval", "suites", "panels-v1.json"), src.read())
    write(os.path.join(repo, "play-vs-llm.sh"), "deck=burn; vs=x; model=openrouter:acme/house-model; games=1\n")
    forge = os.path.join(tmp, "forge")
    pre = os.path.join(forge, "forge-gui", "res", "quest", "commanderprecons")
    os.makedirs(pre)
    for f in ("Abzan Armor [TDC] [2025].dck", "Breed Lethality [C16] [2016].dck"):
        write(os.path.join(pre, f), "[metadata]\n")
    if built:
        write(os.path.join(forge, "run-llm-spike.sh"), "#!/bin/sh\n")
    os.makedirs(os.path.join(repo, "eval", "pricing"))
    write(os.path.join(repo, "eval", "pricing", "prices.json"), json.dumps({"models": {
        "acme/m1": {"prompt": 2e-07, "completion": 1.5e-06, "checked": "2026-12-01"},
        "acme/house-model": {"prompt": 1e-06, "completion": 4e-06, "checked": "2026-12-01"},
        "deepseek/deepseek-v4.1-flash": dict(DEEPSEEK_ROW)}}))
    cp = os.path.join(tmp, "forge_cp.txt")
    write(cp, "/x.jar")
    return repo, forge, {"HOME": tmp, "FORGE_CP_FILE": cp, "OPENROUTER_API_KEY": FAKE_KEY}


# eval/pricing/prices.json's row for this model: a list price and the dearest endpoint ("max") a budget uses.
with open(str(evalpath.EVAL / "pricing" / "prices.json")) as _f:
    DEEPSEEK_ROW = json.load(_f)["models"]["deepseek/deepseek-v4.1-flash"]


def seat(kind, deck="burn", model=""):
    return {"kind": kind, "deck": deck, "model": model}


class PlanTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.repo, self.forge, self.env = scratch(self.tmp.name)

    def tearDown(self):
        self.tmp.cleanup()

    def plan(self, **choices):
        return launcher.plan(choices, self.repo, self.forge, dict(self.env))

    def test_a_person_against_one_model_goes_through_play_vs_llm(self):
        p = self.plan(format="constructed", players=2, games=2, consent_openrouter=True,
                      seats=[seat("human", "burn"), seat("llm", "ur-delver", "openrouter:acme/m1")])
        self.assertEqual(p["problems"], [])
        self.assertEqual(p["argv"], ["bash", os.path.join(self.repo, "play-vs-llm.sh"), "--deck", "burn",
                                     "--vs", "ur-delver", "--model", "openrouter:acme/m1", "--games", "2"])
        self.assertEqual(p["cwd"], self.repo)
        self.assertEqual(p["env"]["FORGE_HOME"], self.forge)

    def test_the_persons_own_price_ceiling_reaches_a_play_vs_llm_game_without_a_drop_note(self):
        # play-vs-llm.sh keeps a set OPENROUTER_MAX_PRICE (test_play_vs_llm checks the script); the page no longer
        # warns that it is dropped, and the child's environment still holds it.
        self.env["OPENROUTER_MAX_PRICE"] = '{"prompt": 1, "completion": 2}'
        p = self.plan(format="constructed", players=2, games=1, consent_openrouter=True,
                      seats=[seat("human", "burn"), seat("llm", "ur-delver", "openrouter:acme/m1")])
        self.assertEqual(p["route"], "play-vs-llm")
        self.assertFalse(any("MAX_PRICE" in x for x in p["notes"]), p["notes"])
        self.assertEqual(launcher.child_env(p, self.repo, self.env)["OPENROUTER_MAX_PRICE"],
                         '{"prompt": 1, "completion": 2}')

    def test_a_commander_pod_of_four_with_a_model_in_seat_c_uses_the_forge_window_launcher(self):
        a, b = "Abzan Armor [TDC] [2025].dck", "Breed Lethality [C16] [2016].dck"
        p = self.plan(format="commander", players=4, consent_openrouter=True,
                      seats=[seat("ai", a), seat("ai", b), seat("llm", a, "openrouter:acme/m1"), seat("random", b)])
        self.assertEqual(p["problems"], [])
        self.assertEqual(p["argv"], [os.path.join(self.forge, "run-llm-spike.sh")])
        self.assertEqual(p["cwd"], self.forge)
        e = p["env"]
        self.assertEqual((e["PLAYERS"], e["GAME_FORMAT"]), ("4", "commander"))
        self.assertEqual([e["CONTROLLER_" + s] for s in "ABCD"], ["ai", "ai", "llm", "random"])
        self.assertEqual((e["SMART_MODEL_C"], e["FAST_MODEL_C"]), ("openrouter:acme/m1", "openrouter:acme/m1"))
        self.assertTrue(e["DECK_C"].endswith(os.path.join("commanderprecons", a)), e["DECK_C"])
        self.assertNotIn("SMART_MODEL_A", e)
        self.assertEqual(e["CONTEXT_PROFILE"], "v4-faithful")   # the panels' pilot condition
        self.assertIn("PLAN_A", p["unset"])                     # run_batch's run-defining keys are stripped

    def test_the_forge_window_names_seats_a_and_b_after_their_decks(self):
        # Unset, LlmSpikeGui falls back to two fixed deck names whatever was picked (audit 15, item 2).
        p = self.plan(format="constructed", players=2, seats=[seat("ai", "ur-delver"), seat("random", "burn")])
        self.assertEqual(p["problems"], [])
        self.assertEqual((p["env"]["DECK_A_NAME"], p["env"]["DECK_B_NAME"]), ("UR Delver", "Burn"))
        a, b = "Abzan Armor [TDC] [2025].dck", "Breed Lethality [C16] [2016].dck"
        p = self.plan(format="commander", players=3, seats=[seat("ai", a), seat("ai", b), seat("random", a)])
        self.assertEqual(p["env"]["DECK_B_NAME"], "Breed Lethality [C16] [2016]")
        self.assertNotIn("DECK_A_NAME", p["unset"])

    def test_seats_on_one_deck_get_distinct_names_so_four_copies_of_a_precon_can_play(self):
        # MultiSeat throws on a repeated name after the page said "Started" (audit 15, item 3).
        a = "Abzan Armor [TDC] [2025].dck"
        p = self.plan(format="commander", players=4, seats=[seat("ai", a), seat("random", a), seat("floor", a),
                                                            seat("ai", "Breed Lethality [C16] [2016].dck")])
        self.assertEqual(p["problems"], [])
        names = [p["env"]["DECK_%s_NAME" % x] for x in "ABCD"]
        self.assertEqual(names, ["Abzan Armor [TDC] [2025] (A)", "Abzan Armor [TDC] [2025] (B)",
                                 "Abzan Armor [TDC] [2025] (C)", "Breed Lethality [C16] [2016]"])
        p = self.plan(format="constructed", players=2, seats=[seat("ai", "burn"), seat("random", "burn")])
        self.assertEqual((p["env"]["DECK_A_NAME"], p["env"]["DECK_B_NAME"]), ("Burn (A)", "Burn (B)"))

    def test_a_model_with_no_known_price_needs_its_own_tick_and_a_priced_one_shows_its_price(self):
        for fmt, players, decks in (("constructed", 2, ("burn", "ur-delver")),
                                    ("commander", 2, ("Abzan Armor [TDC] [2025].dck",) * 2)):
            unpriced = [seat("human", decks[0]), seat("llm", decks[1], "openrouter:acme/new-model")]
            p = self.plan(format=fmt, players=players, consent_openrouter=True, seats=unpriced)
            self.assertTrue(any("Seat B" in x and "no known price" in x and launcher.TICK_UNPRICED in x
                                for x in p["problems"]), p["problems"])
            for not_a_tick in ("true", 1, None):
                p = self.plan(format=fmt, players=players, consent_openrouter=True, consent_unpriced=not_a_tick,
                              seats=unpriced)
                self.assertTrue(any("no known price" in x for x in p["problems"]), not_a_tick)
            p = self.plan(format=fmt, players=players, consent_openrouter=True, consent_unpriced=True, seats=unpriced)
            self.assertEqual(p["problems"], [])
            self.assertTrue(any("Seat B" in x and "no known price" in x for x in p["notes"]), p["notes"])
            priced = [seat("human", decks[0]), seat("llm", decks[1], "openrouter:acme/m1")]
            p = self.plan(format=fmt, players=players, consent_openrouter=True, seats=priced)
            self.assertEqual(p["problems"], [])
            self.assertTrue(any("Seat B" in x and "$0.20" in x and "$1.50" in x and "per million" in x
                                for x in p["notes"]), p["notes"])
            self.assertTrue(any("$0.094" in x for x in p["notes"]), "the cost of a Luna game, for scale")
        p = self.plan(format="constructed", players=2, seats=[seat("ai"), seat("random")])
        self.assertFalse(any("price" in x for x in p["notes"] + p["problems"]), "no model, no price talk")

    def test_the_page_shows_the_price_a_run_is_budgeted_at_not_the_list_price(self):
        # The page showed the list price ($0.02/M input) beside its own copy of the price lookup; run_batch
        # budgets at the dearest endpoint (cost_report.budget_prices), $0.60/M input and $2.40/M output.
        self.assertEqual(DEEPSEEK_ROW["max"]["prompt"], 6e-07)
        p = self.plan(format="constructed", players=2, consent_openrouter=True,
                      seats=[seat("human"), seat("llm", "burn", "openrouter:deepseek/deepseek-v4.1-flash")])
        self.assertEqual(p["problems"], [])
        price = [x for x in p["notes"] if "per million" in x]
        self.assertTrue(price and "$0.60" in price[0] and "$2.40" in price[0], price)
        self.assertFalse(any("$0.02 " in x for x in price), price)
        self.assertFalse(hasattr(launcher, "model_prices"), "one price lookup: cost_report's")

    def test_the_persons_own_price_ceiling_reaches_a_forge_window_game(self):
        # run_batch strips OPENROUTER_MAX_PRICE to keep a scored run's condition pinned; a launcher game is never
        # scored, and a person's own ceiling is a cost safety.
        self.env["OPENROUTER_MAX_PRICE"] = '{"prompt": 1, "completion": 2}'
        p = self.plan(format="commander", players=2, consent_openrouter=True,
                      seats=[seat("ai", "Abzan Armor [TDC] [2025].dck"), seat("llm", "Abzan Armor [TDC] [2025].dck",
                                                                             "openrouter:acme/m1")])
        self.assertEqual(p["problems"], [])
        self.assertNotIn("OPENROUTER_MAX_PRICE", p["unset"])
        self.assertEqual(launcher.child_env(p, self.repo, self.env)["OPENROUTER_MAX_PRICE"],
                         '{"prompt": 1, "completion": 2}')
        del self.env["OPENROUTER_MAX_PRICE"]
        self.assertIn("OPENROUTER_QUANTIZATIONS", self.plan(format="constructed", players=2, seats=[
            seat("ai"), seat("random")])["unset"])

    def test_a_model_seat_without_a_model_is_a_problem(self):
        p = self.plan(format="constructed", players=2, seats=[seat("human"), seat("llm", model="  ")])
        self.assertTrue(any("Seat B plays a model but names none" in x for x in p["problems"]), p["problems"])

    def test_openrouter_without_the_tick_is_a_problem_and_the_consent_is_not_set(self):
        p = self.plan(format="constructed", players=2, seats=[seat("human"), seat("llm", model="openrouter:acme/m1")])
        self.assertTrue(any("openrouter.ai" in x and "Send this game's state to openrouter.ai for this launch" in x
                            for x in p["problems"]), p["problems"])
        self.assertNotIn("OPENROUTER_ALLOW_EGRESS", p["env"])
        ticked = self.plan(format="constructed", players=2, consent_openrouter=True,
                           seats=[seat("human"), seat("llm", model="openrouter:acme/m1")])
        self.assertEqual(ticked["env"].get("OPENROUTER_ALLOW_EGRESS"), "1")
        again = self.plan(format="constructed", players=2, seats=[seat("human"), seat("llm", model="openrouter:acme/m1")])
        self.assertNotIn("OPENROUTER_ALLOW_EGRESS", again["env"], "the tick is never remembered")

    def test_a_model_served_on_this_machine_needs_its_address_and_no_consent(self):
        p = self.plan(format="constructed", players=2, seats=[seat("human"), seat("llm", model="openrouter:local/mine")])
        self.assertTrue(any("OPENROUTER_BASE_URL" in x for x in p["problems"]), p["problems"])
        self.assertFalse(any("consent" in x for x in p["problems"]), p["problems"])

    def test_claude_cli_needs_its_own_tick(self):
        p = self.plan(format="constructed", players=2, seats=[seat("ai"), seat("llm", model="claude-cli:opus")])
        self.assertTrue(any("CLAUDE_CLI_SEAT" in x for x in p["problems"]), p["problems"])
        self.assertNotIn("CLAUDE_CLI_SEAT", p["env"])
        p = self.plan(format="constructed", players=2, consent_claude_cli=True,
                      seats=[seat("ai"), seat("llm", model="claude-cli:opus")])
        self.assertEqual(p["problems"], [])
        self.assertEqual(p["env"]["CLAUDE_CLI_SEAT"], "1")

    def test_only_the_json_boolean_true_is_a_tick(self):
        for bad in ("false", "true", 1, ["x"]):
            p = self.plan(format="constructed", players=2, consent_openrouter=bad,
                          seats=[seat("human"), seat("llm", model="openrouter:acme/m1")])
            self.assertNotIn("OPENROUTER_ALLOW_EGRESS", p["env"], bad)
            p = self.plan(format="constructed", players=2, consent_claude_cli=bad,
                          seats=[seat("ai"), seat("llm", model="claude-cli:opus")])
            self.assertNotIn("CLAUDE_CLI_SEAT", p["env"], bad)
            p = self.plan(format="constructed", players=2, consent_openrouter=True, why=bad, commentary=bad,
                          seats=[seat("human"), seat("llm", model="openrouter:acme/m1")])
            self.assertFalse({"--why", "--commentary"} & set(p["argv"]), (bad, p["argv"]))
        p = self.plan(format="constructed", players=2, consent_openrouter=True, why=True,
                      seats=[seat("human"), seat("llm", model="openrouter:acme/m1")])
        self.assertEqual(p["env"].get("OPENROUTER_ALLOW_EGRESS"), "1")
        self.assertIn("--why", p["argv"])
        p = self.plan(format="constructed", players=2, consent_claude_cli=True,
                      seats=[seat("ai"), seat("llm", model="claude-cli:opus")])
        self.assertEqual(p["env"].get("CLAUDE_CLI_SEAT"), "1")

    def test_a_model_id_must_match_the_strict_pattern(self):
        for bad in ("openrouter:acme/m1\nEVIL=1", "openrouter:acme/m 1", "openrouter:-acme/m1", "openrouter:",
                    "claude-cli:", "jev:a b", "claude-cli:op\tus", "openrouter:acme/m'1", 'openrouter:acme/m"1',
                    "openrouter:acme/m;rm", "openrouter:acme/$(x)", "openrouter:acme/m|x", "openrouter:~-acme/m",
                    "openrouter:~~acme/m", "openrouter:acme/~m", "openrouter:@acme/m", "openrouter:+acme/m"):
            p = self.plan(format="constructed", players=2, consent_openrouter=True, consent_claude_cli=True,
                          seats=[seat("ai"), seat("llm", model=bad)])
            self.assertTrue(any("is not a model the harness can reach" in x for x in p["problems"]),
                            (bad, p["problems"]))
        # OpenRouter alias ids begin with "~", and "@" and "+" occur inside ids (final review, 2026-12-19).
        for good in ("openrouter:~acme/m1", "~acme/m1", "openrouter:acme/m1@2026-01", "openrouter:acme/m+1"):
            p = self.plan(format="constructed", players=2, consent_openrouter=True, consent_unpriced=True,
                          seats=[seat("ai"), seat("llm", model=good)])
            self.assertEqual(p["problems"], [], good)
        with open(str(evalpath.EVAL / "pricing" / "prices.json")) as f:
            ids = list(json.load(f)["models"])
        self.assertTrue(ids)
        for mid in ids:
            for spec in (mid, "openrouter:" + mid, "openrouter:" + mid + ":free"):
                p = self.plan(format="constructed", players=2, consent_openrouter=True, consent_unpriced=True,
                              seats=[seat("ai"), seat("llm", model=spec)])
                self.assertEqual(p["problems"], [], spec)

    def test_deck_names_are_confined(self):
        pre = "Abzan Armor [TDC] [2025].dck"
        for fmt, players, good in (("constructed", 2, "burn"), ("commander", 2, pre)):
            for bad in ("../../etc/hostname", "/etc/hostname", "../decks/burn"):
                p = self.plan(format=fmt, players=players, seats=[seat("ai", good), seat("ai", bad)])
                self.assertTrue(any("Seat B" in x for x in p["problems"]), (fmt, bad, p["problems"]))
            p = self.plan(format=fmt, players=players, seats=[seat("ai", good), seat("ai", good)])
            self.assertEqual(p["problems"], [], fmt)
        elsewhere = os.path.join(self.tmp.name, "mine.txt")
        write(elsewhere, "4 Mountain\n")
        p = self.plan(format="constructed", players=2, seats=[seat("ai"), seat("ai", elsewhere)])
        self.assertEqual(p["problems"], [])
        self.assertEqual(p["env"]["DECK_B"], elsewhere)
        p = self.plan(format="commander", players=2, seats=[seat("ai", pre), seat("ai", elsewhere)])
        self.assertTrue(any("Seat B" in x for x in p["problems"]), p["problems"])

    def test_a_commander_pod_with_no_person_plays_one_game_only(self):
        # Forge continues to the next game with no person seated only for GameType.Constructed (HostedMatch), so a
        # Commander pod of model and AI seats with games > 1 stopped after game 1 and waited for no one.
        pod = [seat("ai", "Abzan Armor [TDC] [2025].dck"), seat("random", "Breed Lethality [C16] [2016].dck")]
        p = self.plan(format="commander", players=2, games=3, seats=pod)
        self.assertTrue(any("one game" in x and "Commander" in x and "Constructed" in x for x in p["problems"]),
                        p["problems"])
        self.assertEqual(self.plan(format="commander", players=2, games=1, seats=pod)["problems"], [])
        with_person = [seat("human", "Abzan Armor [TDC] [2025].dck"), pod[1]]
        self.assertEqual(self.plan(format="commander", players=2, games=3, seats=with_person)["problems"], [])
        two = [seat("ai"), seat("random")]
        self.assertEqual(self.plan(format="constructed", players=2, games=3, seats=two)["problems"], [])

    def test_human_in_seat_c_is_a_problem(self):
        a = "Abzan Armor [TDC] [2025].dck"
        p = self.plan(format="commander", players=3, seats=[seat("ai", a), seat("ai", a), seat("human", a)])
        self.assertTrue(any("Seat C" in x and "only at seat A or B" in x for x in p["problems"]), p["problems"])

    def test_commander_needs_a_precon_per_seat_and_constructed_is_two_seats(self):
        p = self.plan(format="commander", players=2, seats=[seat("ai", ""), seat("ai", "nope.dck")])
        self.assertEqual(sum("precon" in x for x in p["problems"]), 2, p["problems"])
        p = self.plan(format="constructed", players=3, seats=[seat("ai"), seat("ai"), seat("ai")])
        self.assertTrue(any("two-player" in x for x in p["problems"]), p["problems"])

    def test_a_missing_or_unbuilt_forge_names_setup_sh(self):
        choices = dict(format="constructed", players=2, seats=[seat("ai"), seat("random")])
        p = launcher.plan(choices, self.repo, os.path.join(self.tmp.name, "nowhere"), dict(self.env))
        self.assertTrue(any("setup.sh" in x for x in p["problems"]), p["problems"])
        os.remove(os.path.join(self.forge, "run-llm-spike.sh"))
        p = launcher.plan(choices, self.repo, self.forge, dict(self.env))
        self.assertTrue(any("setup.sh" in x and "not built" in x for x in p["problems"]), p["problems"])

    def test_no_key_or_token_appears_in_any_plan(self):
        for consent in (False, True):
            for seats in ([seat("human"), seat("llm", model="openrouter:acme/m1")],
                          [seat("ai"), seat("llm", model="openrouter:acme/m1")]):
                p = self.plan(format="constructed", players=2, consent_openrouter=consent, seats=seats)
                text = json.dumps(p)
                self.assertNotIn(FAKE_KEY, text)
                self.assertNotIn("OPENROUTER_API_KEY=", text)

    def test_the_default_model_is_read_from_play_vs_llm(self):
        self.assertEqual(launcher.default_model(self.repo), "openrouter:acme/house-model")


class ServerTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.repo, self.forge, env = scratch(self.tmp.name)
        self.started = []
        self.fetches = []

        def offline():
            self.fetches.append(1)
            raise OSError("no network in this test")

        self.app = launcher.Launcher(self.repo, self.forge, env, starter=lambda plan, env: self.started.append(plan)
                                     or {"pid": 4242, "log": "x.log"}, fetch_models=offline)
        self.server = launcher.make_server(self.app, 0)
        self.port = self.server.server_address[1]
        threading.Thread(target=self.server.serve_forever, daemon=True).start()

    def tearDown(self):
        self.server.shutdown()
        self.server.server_close()
        self.tmp.cleanup()

    def call(self, method, path, body=None, token=True, host=None, origin=None, header=True, full=False):
        """token: send the session cookie (as the browser does after the one-time URL); header: the page's own
        request header. full: return (status, body, headers)."""
        c = http.client.HTTPConnection("127.0.0.1", self.port, timeout=10)
        headers = {"Host": host or "127.0.0.1:%d" % self.port, "Content-Type": "application/json"}
        if token:
            headers["Cookie"] = "other=1; %s=%s" % (launcher.cookie_name(self.port), self.app.token)
        if header:
            headers[launcher.REQUEST_HEADER] = "1"
        if origin:
            headers["Origin"] = origin
        c.request(method, path, body=json.dumps(body) if body is not None else None, headers=headers)
        r = c.getresponse()
        data = r.read().decode("utf-8")
        c.close()
        return (r.status, data, r.getheaders()) if full else (r.status, data)

    def once(self):
        return urllib.parse.urlsplit(self.app.url(self.port)).query.split("once=", 1)[1]

    def test_options_lists_the_decks_of_the_repository(self):
        status, data = self.call("GET", "/api/options")
        self.assertEqual(status, 200, data)
        opts = json.loads(data)
        names = [d["value"] for d in opts["decks"]["constructed"]]
        self.assertEqual(sorted(names), ["burn", "hook-clash", "ur-delver"])
        self.assertIn({"value": "ur-delver", "label": "UR Delver"}, opts["decks"]["constructed"])
        self.assertEqual(len(opts["decks"]["commander"]), 2)
        self.assertEqual(opts["default_model"], "openrouter:acme/house-model")
        self.assertEqual(opts["suggested_models"][0]["id"], "openrouter:acme/house-model")

    def test_the_printed_url_carries_a_one_time_nonce_never_the_session_token(self):
        # The URL carried the session token, and webbrowser.open puts it on xdg-open's command line, which every
        # local account can read in /proc; that account could then POST /api/launch with both consents ticked.
        url = self.app.url(self.port)
        self.assertNotIn(self.app.token, url)
        status, data, headers = self.call("GET", "/?once=" + self.once(), token=False, full=True)
        self.assertEqual(status, 303)
        h = {k.lower(): v for k, v in headers}
        self.assertEqual(h["location"], "/")
        cookie = [p.strip() for p in h["set-cookie"].split(";")]
        self.assertEqual(cookie[0], "%s=%s" % (launcher.cookie_name(self.port), self.app.token))
        self.assertEqual(sorted(cookie[1:]), ["HttpOnly", "Path=/", "SameSite=Strict"])   # http on loopback
        for k, v in headers:                         # no URL the server emits carries the token
            if k.lower() != "set-cookie":
                self.assertNotIn(self.app.token, v, k)
        self.assertNotIn(self.app.token, data)
        status, data = self.call("GET", "/")           # the cookie opens the page; the page holds no token
        self.assertEqual(status, 200)
        self.assertNotIn(self.app.token, data)
        self.assertNotIn("__LAUNCHER_TOKEN__", data)
        self.assertIn('"%s": "1"' % launcher.REQUEST_HEADER, data, "the page sends the header the server checks")

    def test_every_response_and_the_page_send_no_referrer(self):
        # With the nonce redirect the address bar shows /, not a secret; no-referrer keeps even that off any link.
        for args in (("GET", "/?once=" + self.once(), None, False), ("GET", "/", None, True),
                     ("GET", "/?once=wrong", None, False), ("POST", "/api/plan", {}, True)):
            status, data, headers = self.call(args[0], args[1], args[2], token=args[3], full=True)
            self.assertIn(("referrer-policy", "no-referrer"), [(k.lower(), v) for k, v in headers], args)
        self.assertIn('<meta name="referrer" content="no-referrer">', launcher.page_html())

    def test_the_nonce_works_once_and_a_second_use_says_how_to_restart(self):
        nonce = self.once()
        self.assertEqual(self.call("GET", "/?once=" + nonce, token=False)[0], 303)
        status, data, headers = self.call("GET", "/?once=" + nonce, token=False, full=True)
        self.assertEqual(status, 403)
        self.assertIn("already used", data)
        self.assertIn("Ctrl-C", data)
        self.assertFalse(any(k.lower() == "set-cookie" for k, _ in headers))
        self.assertEqual(self.call("GET", "/?once=" + nonce)[0], 303, "the person's own tab, cookie set, is let in")

    def test_an_unused_nonce_expires(self):
        self.app.clock = lambda: self.app.nonce_deadline + 1
        status, data = self.call("GET", "/?once=" + self.once(), token=False)
        self.assertEqual(status, 403)
        self.assertIn("expired", data)
        self.assertNotIn(self.app.token, data)

    def test_the_page_needs_the_session_cookie(self):
        for path in ("/", "/index.html", "/?once=", "/?once=wrong", "/?token=" + self.app.token):
            status, data = self.call("GET", path, token=False)
            self.assertEqual(status, 403, path)
            self.assertNotIn(self.app.token, data, path)
            self.assertIn("printed", data)
        self.assertEqual(self.call("GET", "/?once=" + self.once(), host="evil.example:%d" % self.port)[0], 403)
        self.assertEqual(self.call("GET", "/?once=" + self.once(), token=False)[0], 303, "a refused try spends nothing")

    def test_a_post_with_the_cookie_but_a_foreign_origin_or_without_the_header_is_refused(self):
        body = {"format": "constructed", "players": 2, "seats": [seat("ai"), seat("random")]}
        self.assertEqual(self.call("POST", "/api/launch", body, origin="https://evil.example")[0], 403)
        self.assertEqual(self.call("POST", "/api/launch", body, origin="null")[0], 403)
        self.assertEqual(self.call("POST", "/api/launch", body, header=False)[0], 403)
        self.assertEqual(self.started, [])

    def test_a_post_without_the_token_or_from_another_host_or_site_is_refused(self):
        body = {"format": "constructed", "players": 2, "seats": [seat("ai"), seat("random")]}
        self.assertEqual(self.call("POST", "/api/plan", body, token=False)[0], 403)
        self.assertEqual(self.call("POST", "/api/launch", body, host="evil.example:%d" % self.port)[0], 403)
        self.assertEqual(self.call("POST", "/api/launch", body, origin="https://evil.example")[0], 403)
        self.assertEqual(self.call("GET", "/api/options", host="evil.example")[0], 403)
        self.assertEqual(self.started, [])
        self.assertEqual(self.call("POST", "/api/plan", body, origin="http://127.0.0.1:%d" % self.port)[0], 200)

    def test_a_non_ascii_token_header_gets_the_normal_403(self):
        # hmac.compare_digest(str, str) raised TypeError on a non-ASCII header, dropping the connection.
        body = json.dumps({"format": "constructed", "players": 2, "seats": [seat("ai"), seat("random")]})
        c = http.client.HTTPConnection("127.0.0.1", self.port, timeout=10)
        c.putrequest("POST", "/api/plan", skip_host=True)
        c.putheader("Host", "127.0.0.1:%d" % self.port)
        c.putheader("Cookie", ("%s=t\u00e9st" % launcher.cookie_name(self.port)).encode("latin-1"))
        c.putheader(launcher.REQUEST_HEADER, "1")
        c.putheader("Content-Length", str(len(body)))
        c.endheaders(body.encode("utf-8"))
        r = c.getresponse()
        self.assertEqual(r.status, 403)
        self.assertIn("session", r.read().decode("utf-8"))
        c.close()
        self.assertEqual(self.started, [])

    def test_the_feed_shows_the_tail_of_a_launch_log_with_the_token_only_from_the_log_directory(self):
        # On the play-vs-llm route the commentary goes to the launch's log file (audit 15, item 5).
        logs = os.path.join(self.repo, "runs", "launcher")
        os.makedirs(logs)
        log = os.path.join(logs, "launcher-20261220T120000.log")
        write(log, "".join("line %d\n" % i for i in range(100)))
        q = "/api/feed?n=3&log=" + urllib.parse.quote(log)
        status, data = self.call("GET", q)
        self.assertEqual(status, 200, data)
        self.assertEqual(json.loads(data)["lines"], ["line 97", "line 98", "line 99"])
        self.assertEqual(self.call("GET", q, token=False)[0], 403, "the feed needs the session cookie")
        self.assertEqual(self.call("GET", q, host="evil.example:%d" % self.port)[0], 403)
        self.assertEqual(self.call("GET", q, origin="https://evil.example")[0], 403)
        secret = os.path.join(self.tmp.name, "launcher-20261220T120001.log")
        write(secret, "OPENROUTER_API_KEY=x\n")
        os.symlink(secret, os.path.join(logs, "launcher-20261220T120002.log"))
        write(os.path.join(logs, "notes.txt"), "x\n")
        for bad in (secret, os.path.join(logs, "..", "..", "launcher-20261220T120001.log"),
                    os.path.join(logs, "launcher-20261220T120002.log"), os.path.join(logs, "notes.txt"),
                    "/etc/hostname", "launcher-20261220T120000.log", ""):
            status, data = self.call("GET", "/api/feed?log=" + urllib.parse.quote(bad))
            self.assertEqual(status, 403, (bad, data))
            self.assertNotIn("OPENROUTER_API_KEY", data)

    def test_launch_with_problems_starts_nothing(self):
        body = {"format": "constructed", "players": 2, "seats": [seat("human"), seat("human")]}
        status, data = self.call("POST", "/api/launch", body)
        self.assertEqual(status, 409, data)
        self.assertTrue(json.loads(data)["problems"])
        self.assertEqual(self.started, [])

    def test_launch_on_a_clean_plan_starts_exactly_once(self):
        body = {"format": "constructed", "players": 2, "seats": [seat("ai"), seat("random", "ur-delver")]}
        status, data = self.call("POST", "/api/launch", body)
        self.assertEqual(status, 200, data)
        self.assertEqual(len(self.started), 1)
        self.assertEqual(json.loads(data)["pid"], 4242)

    def test_models_offline_is_an_empty_list_and_a_reason(self):
        status, data = self.call("GET", "/api/models?q=luna")
        self.assertEqual(status, 200)
        out = json.loads(data)
        self.assertEqual(out["models"], [])
        self.assertIn("type", out["reason"])

    def test_models_are_fetched_once_and_filtered(self):
        listing = {"data": [{"id": "acme/m1", "name": "Acme One", "context_length": 1000,
                             "pricing": {"prompt": "0.000001", "completion": "0.000002"}},
                            {"id": "other/m2", "name": "Other Two"}]}
        calls = []
        self.app.fetch_models = lambda: calls.append(1) or listing
        out = json.loads(self.call("GET", "/api/models?q=acme")[1])
        self.assertEqual([m["id"] for m in out["models"]], ["openrouter:acme/m1"])
        out = json.loads(self.call("GET", "/api/models?q=")[1])
        self.assertEqual(len(out["models"]), 2)
        self.assertEqual(len(calls), 1)


def _normal(p, tmp):
    """A plan's environment, argv, unset list and directory with the scratch path and the run stamp made generic."""
    s = json.dumps({x: p[x] for x in ("route", "argv", "env", "unset", "cwd")}, sort_keys=True).replace(tmp, "<tmp>")
    return json.loads(re.sub(r"\d{8}T\d{6}Z", "<stamp>", s))


class ConditionControlsTest(unittest.TestCase):
    """The page's reasoning effort, simulate and memory-tool controls, and the cost estimate."""
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.repo, self.forge, self.env = scratch(self.tmp.name)

    def tearDown(self):
        self.tmp.cleanup()

    def plan(self, **choices):
        return launcher.plan(choices, self.repo, self.forge, dict(self.env))

    def forms(self):
        m = "openrouter:acme/m1"
        return {"play-vs-llm": dict(format="constructed", players=2, games=1, consent_openrouter=True,
                                    seats=[seat("human", "burn"), seat("llm", "ur-delver", m)]),
                "forge-window": dict(format="constructed", players=2, games=1, consent_openrouter=True,
                                     seats=[seat("ai", "burn"), seat("llm", "ur-delver", m)])}

    def test_the_default_form_plans_exactly_what_it_did_before_the_controls_for_each_route(self):
        with open(os.path.join(os.path.dirname(os.path.abspath(__file__)), "launcher_default_plans.json")) as f:
            before = json.load(f)["routes"]
        for route, form in self.forms().items():
            for extra in ({}, {"reasoning_effort": "default", "simulate": True, "memory_tools": True}):
                p = self.plan(**dict(form, **extra))
                self.assertEqual(p["problems"], [], (route, extra))
                self.assertEqual(_normal(p, self.tmp.name), before[route], (route, extra))

    def test_a_reasoning_effort_is_set_once_for_every_model_seat_of_a_forge_window_game(self):
        m = "openrouter:acme/m1"
        p = self.plan(format="constructed", players=2, consent_openrouter=True, reasoning_effort="high",
                      seats=[seat("llm", "burn", m), seat("llm", "ur-delver", m)])
        self.assertEqual(p["problems"], [])
        self.assertEqual(p["env"]["SMART_REASONING_EFFORT"], "high")
        self.assertNotIn("SMART_REASONING_EFFORT", p["unset"])
        self.assertIn("SMART_REASONING_EFFORT=high", p["command"])
        self.assertTrue(any("SMART_REASONING_EFFORT=high" in x and "every OpenRouter model seat" in x for x in p["notes"]),
                        p["notes"])
        for bad in ("turbo", "", 3):
            q = self.plan(format="constructed", players=2, consent_openrouter=True, reasoning_effort=bad,
                          seats=[seat("ai"), seat("llm", "ur-delver", m)])
            if bad == "":
                self.assertEqual(q["problems"], [])   # "" is the default, unset
                self.assertIn("SMART_REASONING_EFFORT", q["unset"])
            else:
                self.assertTrue(any("reasoning effort" in x for x in q["problems"]), (bad, q["problems"]))

    def test_an_effort_needs_an_openrouter_seat_and_a_level_a_listed_model_accepts(self):
        q = self.plan(format="constructed", players=2, reasoning_effort="low", seats=[seat("ai"), seat("random")])
        self.assertTrue(any("openrouter:" in x and "reasoning effort" in x for x in q["problems"]), q["problems"])
        q = self.plan(format="constructed", players=2, consent_openrouter=True, consent_unpriced=True,
                      reasoning_effort="minimal",
                      seats=[seat("ai"), seat("llm", "burn", "openrouter:openai/gpt-6-luna")])
        self.assertTrue(any("minimal" in x and "openai/gpt-6-luna" in x for x in q["problems"]), q["problems"])

    def test_simulate_and_memory_tools_can_each_be_turned_off_and_nothing_else_changes(self):
        form = self.forms()["forge-window"]
        base = self.plan(**form)["env"]
        for key, var in (("simulate", "LOOKAHEAD"), ("memory_tools", "MEMORY_TOOLS")):
            p = self.plan(**dict(form, **{key: False}))
            self.assertEqual(p["problems"], [])
            self.assertEqual(p["env"][var], "0")
            diff = {k for k in set(base) | set(p["env"]) if base.get(k) != p["env"].get(k)} - {"EVAL_OUT"}
            self.assertEqual(diff, {var}, key)
            self.assertTrue(any("%s=0" % var in x for x in p["notes"]), p["notes"])
            q = self.plan(**dict(form, **{key: "false"}))
            self.assertTrue(any(key.replace("_", " ") in x for x in q["problems"]), q["problems"])

    def test_play_vs_llm_refuses_a_changed_condition_with_its_reason(self):
        form = self.forms()["play-vs-llm"]
        for extra in ({"reasoning_effort": "high"}, {"simulate": False}, {"memory_tools": False}):
            p = self.plan(**dict(form, **extra))
            self.assertTrue(any("play-vs-llm.sh" in x and "pilot condition" in x for x in p["problems"]),
                            (extra, p["problems"]))

    def test_the_cost_estimate_scales_the_documented_luna_figures_by_price_and_by_games(self):
        luna = launcher.LUNA_BUDGET_PRICE
        one = launcher.cost_estimate([luna], 1)
        self.assertIn("rough estimate", one)
        self.assertIn("$0.094", one)
        self.assertIn("$0.02 to $0.38", one)
        three = launcher.cost_estimate([luna], 3)
        self.assertIn("$0.28 for 3 games", three)
        five = launcher.cost_estimate([{"prompt": 1e-06, "completion": 4e-06}], 1)   # 5x input, 4x output
        self.assertIn("$0.47", five)
        two = launcher.cost_estimate([luna, luna], 2)   # two model seats, two games
        self.assertIn("$0.19 a game", two)
        self.assertIn("$0.38 for 2 games", two)
        p = self.plan(**self.forms()["forge-window"])
        self.assertTrue(any("rough estimate" in x and "$0.094" in x for x in p["notes"]), p["notes"])
        p = self.plan(format="constructed", players=2, seats=[seat("ai"), seat("random")])
        self.assertFalse(any("estimate" in x for x in p["notes"]))

    def test_the_cost_estimate_says_how_it_scales_what_it_leaves_out_and_what_effort_does(self):
        luna = launcher.LUNA_BUDGET_PRICE
        one = launcher.cost_estimate([luna], 1)
        self.assertIn("scaled from GPT-6 Luna's measured games by the larger of the input and output price ratios",
                      one)
        self.assertNotIn("default effort", one)
        high = launcher.cost_estimate([luna], 1, effort="high")
        self.assertIn("measured at the provider's default reasoning effort", high)
        self.assertIn("a higher effort costs more", high)
        left = launcher.cost_estimate([luna], 1, unpriced=[("B", "openrouter:acme/m9")])
        self.assertIn("seat B (model openrouter:acme/m9): no known price, not included", left)
        free = launcher.cost_estimate([{"prompt": 0, "completion": 0}], 2)
        self.assertIn("no charge at the listed price", free)
        self.assertNotIn("under $0.01 to under $0.01", free)
        p = self.plan(format="constructed", players=2, consent_openrouter=True, consent_unpriced=True,
                      reasoning_effort="high",
                      seats=[seat("llm", "burn", "openrouter:acme/m1"), seat("llm", "ur-delver", "openrouter:acme/m9")])
        est = [x for x in p["notes"] if "rough estimate" in x]
        self.assertEqual(len(est), 1, p["notes"])
        self.assertIn("seat B (model openrouter:acme/m9): no known price, not included", est[0])
        self.assertIn("default reasoning effort", est[0])

    def test_the_effort_note_names_the_openrouter_lane_and_memory_off_says_rules_lookup_goes_too(self):
        p = self.plan(format="constructed", players=2, consent_openrouter=True, consent_claude_cli=True,
                      reasoning_effort="high",
                      seats=[seat("llm", "burn", "openrouter:acme/m1"), seat("llm", "ur-delver", "claude-cli:opus")])
        note = [x for x in p["notes"] if "SMART_REASONING_EFFORT=high" in x]
        self.assertEqual(len(note), 1, p["notes"])
        self.assertIn("every OpenRouter model seat", note[0])
        self.assertNotIn("the same for every model seat", note[0])
        self.assertIn("Seat B (claude-cli:) ignores this setting", note[0])
        q = self.plan(**dict(self.forms()["forge-window"], memory_tools=False))
        self.assertTrue(any("MEMORY_TOOLS=0" in x and "rules lookup" in x for x in q["notes"]), q["notes"])
        page = open(os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "launcher",
                                 "index.html"), encoding="utf-8").read()
        self.assertIn("rules lookup", page)
        self.assertNotIn("the same for every model seat", page)

    def test_the_luna_reference_price_is_the_price_tables_budget_row(self):
        real = launcher.cost_report.price_of(launcher.budget_table(str(evalpath.EVAL.parent)),
                                             "openrouter:openai/gpt-6-luna")
        self.assertEqual((real["prompt"], real["completion"]),
                         (launcher.LUNA_BUDGET_PRICE["prompt"], launcher.LUNA_BUDGET_PRICE["completion"]))

    def test_the_launch_log_starts_with_the_command_and_the_settings(self):
        p = self.plan(**dict(self.forms()["forge-window"], simulate=False, reasoning_effort="high"))
        out = os.path.join(self.tmp.name, "runs")
        p = dict(p, argv=["true"], cwd=self.tmp.name, env=dict(p["env"], EVAL_OUT=out))
        started = launcher.start_process(p, {"PATH": os.environ.get("PATH", "")})
        launcher.PROCS[started["log"]].wait()
        with open(started["log"]) as f:
            head = f.read().splitlines()[:4]
        self.assertTrue(head[0].startswith("launcher: cd "), head)
        self.assertTrue(any("SMART_REASONING_EFFORT=high" in x and "LOOKAHEAD=0" in x and "MEMORY_TOOLS=1" in x
                            for x in head), head)


class PageTest(unittest.TestCase):
    def test_the_condition_controls_are_on_the_page_sent_and_default_as_before(self):
        page = launcher.PAGE.read_text(encoding="utf-8")
        self.assertIn('<input type="checkbox" id="simulate" checked>', page)
        self.assertIn('<input type="checkbox" id="memory_tools" checked>', page)
        self.assertIn('<option value="default" selected>', page)
        for e in launcher.run_batch.EFFORTS:
            self.assertIn('<option value="%s">' % e, page)
        for k in ("reasoning_effort: $(\"reasoning_effort\").value", "simulate: $(\"simulate\").checked",
                  "memory_tools: $(\"memory_tools\").checked"):
            self.assertIn(k, page)
        self.assertIn("not every model accepts every level", page)
        self.assertIn("every OpenRouter model seat", page)

    def test_the_unpriced_tick_is_never_pre_ticked_is_sent_and_resets_after_a_launch(self):
        page = launcher.PAGE.read_text(encoding="utf-8")
        self.assertIn('<input type="checkbox" id="consent_unpriced">', page)
        self.assertIn('consent_unpriced: $("consent_unpriced").checked', page)
        self.assertIn('$("consent_unpriced").checked = false;', page)


class LaunchEnvTest(unittest.TestCase):
    def test_the_child_environment_strips_and_adds_the_key_only_for_an_openrouter_seat(self):
        with tempfile.TemporaryDirectory() as tmp:
            repo, forge, env = scratch(tmp)
            env["PLAN_A"] = "x"
            env["CTX_FOO"] = "1"
            p = launcher.plan({"format": "constructed", "players": 2, "consent_openrouter": True,
                               "seats": [seat("ai"), seat("llm", model="openrouter:acme/m1")]}, repo, forge, env)
            child = launcher.child_env(p, repo, env)
            self.assertNotIn("PLAN_A", child)
            self.assertNotIn("CTX_FOO", child)
            self.assertEqual(child["OPENROUTER_API_KEY"], FAKE_KEY)
            p = launcher.plan({"format": "constructed", "players": 2,
                               "seats": [seat("ai"), seat("random")]}, repo, forge, env)
            self.assertNotIn("OPENROUTER_API_KEY", launcher.child_env(p, repo, env))

    def test_the_forge_window_strips_what_play_vs_llm_strips_from_the_shell(self):
        # play-vs-llm.sh scrubs these; the forge-window route kept them (audit 15, suspect).
        with tempfile.TemporaryDirectory() as tmp:
            repo, forge, env = scratch(tmp)
            leaks = dict(AUTO_EXIT="1", SMART_BUDGET="5", FAST_BUDGET="5", PUZZLE="x.pzl", PUZZLE_DIRS="/x",
                         PROMPT_CACHE="0", OPENROUTER_MODEL_CFG="{}")
            env.update(leaks)
            p = launcher.plan({"format": "commander", "players": 3, "seats": [
                seat("ai", "Abzan Armor [TDC] [2025].dck"), seat("random", "Abzan Armor [TDC] [2025].dck"),
                seat("floor", "Breed Lethality [C16] [2016].dck")]}, repo, forge, env)
            self.assertEqual(p["problems"], [])
            child = launcher.child_env(p, repo, env)
            self.assertEqual(sorted(k for k in leaks if k in child), [])
            self.assertEqual(sorted(k for k in leaks if k not in p["unset"]), [], "the shown command unsets them")


    def test_the_forge_window_strips_exactly_the_list_play_vs_llm_sh_unsets(self):
        # The two lists differed: the window route also unset GAME_SEED and the Claude CLI effort settings, which
        # play-vs-llm.sh keeps (a seed set on purpose; the operator's own CLI effort). The script's scrub is run
        # here from its own text, on a shell with override-prefixed keys, and compared with the launcher's list.
        script = open(str(evalpath.REPO / "play-vs-llm.sh"), encoding="utf-8").read()
        code = re.search(r"<<'PY'\n(.*?)\nPY\n", script, re.S).group(1)
        shell = dict(os.environ, CTX_SOME_OVERRIDE="1", PZL_X="1", FORK_Y="1")
        # With and without a price ceiling in the shell: both routes keep a set one and unset an empty one.
        for ceiling in ("", '{"prompt": 1}'):
            shell["OPENROUTER_MAX_PRICE"] = ceiling
            out = subprocess.run([sys.executable, "-c", code, str(evalpath.REPO)], env=shell, check=True,
                                 stdout=subprocess.PIPE, universal_newlines=True).stdout
            unset_by_script = sorted(line.split("=", 1)[0] for line in out.splitlines() if line)
            self.assertEqual(sorted(launcher.window_strip(shell)), unset_by_script, ceiling)
        for kept in ("GAME_SEED", "CLAUDE_BRIDGE_EFFORT", "CLAUDE_BRIDGE_EFFORT_SMART",
                     "CLAUDE_BRIDGE_EFFORT_FAST", "CLAUDE_CLI_THINKING_TOKENS"):
            self.assertIn(kept, launcher.KEPT_FROM_SHELL)
        with tempfile.TemporaryDirectory() as tmp:
            repo, forge, env = scratch(tmp)
            env.update(GAME_SEED="4242", CLAUDE_BRIDGE_EFFORT="low")
            p = launcher.plan({"format": "constructed", "players": 2, "seats": [seat("ai"), seat("random")]},
                              repo, forge, env)
            child = launcher.child_env(p, repo, env)
            self.assertEqual((child.get("GAME_SEED"), child.get("CLAUDE_BRIDGE_EFFORT")), ("4242", "low"))
            self.assertNotIn("GAME_SEED", p["unset"])


if __name__ == "__main__":
    unittest.main()
