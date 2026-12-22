#!/usr/bin/env python3
"""A local page for picking a format, decks, seats and models, which then opens the game in Forge.

    python3 eval/launcher.py                 # serves the page on 127.0.0.1 (a free port) and opens it
    python3 eval/launcher.py --no-browser --port 8765

Two routes, both play and never a benchmark score:
- a person against one model in two-player constructed goes through play-vs-llm.sh with its flags (that script
  plays the panels' pilot condition and scrubs the run-defining keys itself);
- anything else (Forge's AI against a model watched in the window, Commander pods of 2 to 4, two models) goes through
  run-llm-spike.sh in the Forge checkout. Its games get their conditions here as play-vs-llm.sh gives them: every
  key of run_batch.RUN_DEFINING_KEYS and CITED_FORCED_KEYS (and CTX_/PZL_/FORK_ names) is stripped from the
  environment except a seed and the Claude CLI effort (window_strip, the list play-vs-llm.sh unsets), then the
  panels' pilot condition is set (eval/tests/test_launchers.py, kind "strips"). The page's model-seat controls
  change that condition for every model seat alike: a reasoning effort (SMART_REASONING_EFFORT), and the simulate tool
  (LOOKAHEAD) and memory tools (MEMORY_TOOLS) off; left at their defaults the plan is what it was before them
  (eval/tests/launcher_default_plans.json). play-vs-llm.sh takes the pilot condition only, so a change is refused there.

Consent is never defaulted, written or remembered: OPENROUTER_ALLOW_EGRESS=1 and CLAUDE_CLI_SEAT=1 enter one launch's
environment only when the person ticks the page's box for that launch (or already set them in their own shell or
secrets.env). No key ever appears in a plan or the page; a forge-window launch reads OPENROUTER_API_KEY from the
environment or secrets.env when it starts the process.

Who can use the page. The server answers loopback clients only and checks the Host header on every request (no DNS
rebinding). The URL it prints (and opens, unless --no-browser) carries a one-time nonce, never the session token: the
first GET with it, within NONCE_TTL_S, is answered with the session in a cookie (HttpOnly, SameSite=Strict, Path=/;
not Secure, as this is http on loopback) and a redirect to /, so no URL the server emits, and no address bar,
history entry or Referer, holds the token. A second use of the nonce gets a page saying it was already used and how to
restart; an unused one expires. Every POST and the game feed need that cookie, the page's own X-Launcher-Request header
and, when the browser sends one, an Origin of this launcher. A cross-site page cannot ride the cookie: a browser
withholds a SameSite=Strict cookie from a request another site starts, and a cross-origin request with a custom header
needs a CORS preflight this server never grants (a form cannot set a header at all).
What this does not cover: webbrowser.open puts the URL on the browser's command line, which another account on this
computer can read; it can spend the nonce first only in the moment before the browser does, and then the person's own
browser shows the already-used page (restarting the launcher ends that session). --no-browser and pasting the URL
avoids the command line. Anyone who can read the launcher's own terminal or the person's cookie store is out of scope.
"""
import argparse
import datetime
import ipaddress
import json
import os
import re
import secrets
import shlex
import subprocess
import sys
import threading
import time
import urllib.parse
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))  # eval/
import evalpath  # noqa: E402,F401  (every eval script folder on sys.path)
import cost_report  # noqa: E402
import run_batch  # noqa: E402

PAGE = Path(__file__).resolve().parent / "launcher" / "index.html"
MODELS_URL = "https://openrouter.ai/api/v1/models"
SEATS = "ABCD"
KINDS = {
    "human": "you, on Forge's match screen (seat A or B only)",
    "ai": "Forge's own AI",
    "llm": "a model (any OpenRouter model, or claude-cli: for local development)",
    "random": "picks uniformly among the legal options (a free baseline)",
    "floor": "always takes a fixed legal fallback (a free baseline)",
}
OPENROUTER_PREFIXES = ("openrouter:", "jev:")     # models reached through openrouter.ai
MODEL_PREFIXES = OPENROUTER_PREFIXES + ("claude-cli:",)
# A whole model id: a known prefix, an optional leading ~ (an OpenRouter alias, "~vendor/model"), then letters,
# digits and . _ / : - @ + only, never starting with a dash, @ or + (no whitespace, quote, newline or shell
# metacharacter can ride into the child's environment or argv).
MODEL_ID = re.compile(r"(?:%s)~?[A-Za-z0-9._/:][A-Za-z0-9._/:@+-]*\Z" % "|".join(map(re.escape, MODEL_PREFIXES)))
PRECON_DIR = ("forge-gui", "res", "quest", "commanderprecons")
COLORS = set("wubrg")
TICK_OPENROUTER = "Send this game's state to openrouter.ai for this launch"
TICK_CLAUDE = "Run Claude Code on my subscription for this launch"
STRIP_PREFIXES = (run_batch.CTX_OVERRIDE_PREFIX, "PZL_", "FORK_")
# The printed URL's nonce works once, and only this long after the launcher starts.
NONCE_TTL_S = 120
# The header the page sets on every API request. A cross-origin page cannot add a custom header without a CORS
# preflight, which this server never answers, and an HTML form cannot set one at all.
REQUEST_HEADER = "X-Launcher-Request"
TICK_UNPRICED = "This model has no known price; play anyway"
# CLAUDE.md's cost section: what a model game costs, for scale beside a picked model's price.
LUNA_GAME_COST = ("For scale: a one-tier GPT-6 Luna game against Forge's AI cost $0.094 on average (median $0.067, "
                  "range $0.02 to $0.38) and took 18 minutes on average, measured on 32 games.")
LUNA_GAME_USD = (0.094, 0.02, 0.38)   # mean, low, high of those 32 games (CLAUDE.md's cost section)
# The price those games were billed at: GPT-6 Luna's budget row in eval/pricing/prices.json (a test checks it), the
# reference cost_estimate scales by.
LUNA_BUDGET_PRICE = {"prompt": 2e-07, "completion": 1e-06}
# The page's model-seat condition controls: (choice key, the variable the JVM reads, what it is called on the page).
# Both default on, as the panels' pilot condition has them; "off" sets the variable to 0.
TOOL_SWITCHES = (("simulate", "LOOKAHEAD", "simulate tool"), ("memory_tools", "MEMORY_TOOLS", "memory tools"))
# Kept from the person's shell on both routes (play-vs-llm.sh skips a set one in its scrub) although run_batch
# strips it: run_batch strips a price ceiling to keep a scored run's condition pinned, and a launcher game is never
# scored; the ceiling is a cost safety.
PASSED_THROUGH = ("OPENROUTER_MAX_PRICE",)
# Unset from the person's shell on the forge-window route, as play-vs-llm.sh unsets them: an exit switch, turn
# budgets, the puzzle runner, the prompt cache and the per-model config would change the game the page asked for.
SHELL_STRIPPED = ("AUTO_EXIT", "SMART_BUDGET", "FAST_BUDGET", "PUZZLE", "PUZZLE_DIRS", "PROMPT_CACHE",
                  "OPENROUTER_MODEL_CFG")


# Kept from the person's shell on both routes although run_batch strips them, as play-vs-llm.sh keeps them (its
# scrub skips GAME_SEED and every CLAUDE_ name): GAME_SEED seeds the game's shuffle and random choices
# (LlmSpikeGui's envLong("GAME_SEED")), a seed the person set on purpose to replay a deal; the CLAUDE_ settings
# are the operator's own Claude CLI effort and thinking budget (ClaudeCliBridge), read only on the claude-cli:
# lane, which is local development and never scored. The test checks this against the script's own scrub.
KEPT_FROM_SHELL = ("GAME_SEED", "CLAUDE_BRIDGE_EFFORT", "CLAUDE_BRIDGE_EFFORT_SMART", "CLAUDE_BRIDGE_EFFORT_FAST",
                   "CLAUDE_CLI_THINKING_TOKENS")


def window_strip(env):
    """The one list of shell variables the forge-window route unsets (play-vs-llm.sh's scrub): run_batch's
    run-defining and forced keys, SHELL_STRIPPED and the override prefixes, less KEPT_FROM_SHELL and a set
    PASSED_THROUGH ceiling."""
    strip = list(dict.fromkeys(run_batch.RUN_DEFINING_KEYS + run_batch.CITED_FORCED_KEYS + SHELL_STRIPPED))
    strip += sorted(k for k in env if k.startswith(STRIP_PREFIXES))
    return [k for k in strip if k not in KEPT_FROM_SHELL and not (k in PASSED_THROUGH and env.get(k))]


def default_model(repo):
    """The model play-vs-llm.sh plays by default (its `model=` line), so the default lives in one place."""
    try:
        text = Path(repo, "play-vs-llm.sh").read_text(encoding="utf-8")
    except OSError:
        return ""
    m = re.search(r"(?:^|[;\s])model=([^\s;]+)", text, re.M)
    return m.group(1) if m else ""


def read_secrets(repo):
    """OPENROUTER_API_KEY and OPENROUTER_ALLOW_EGRESS from secrets.env, parsed as play-vs-llm.sh does (first kept)."""
    out = {}
    try:
        lines = Path(repo, "secrets.env").read_text(encoding="utf-8").splitlines()
    except OSError:
        return out
    for ln in lines:
        ln = ln.rstrip("\r")
        if ln.lstrip().startswith("#") or "=" not in ln:
            continue
        k, v = ln.split("=", 1)
        k = "".join(k.split())
        if k in ("OPENROUTER_API_KEY", "OPENROUTER_ALLOW_EGRESS") and k not in out:
            out[k] = v.strip()
    return out


def find_forge_home(repo, env):
    """(path, where it came from): FORGE_HOME, else setup.sh's .forge-home, else ~/code/forge (play-vs-llm.sh's order)."""
    if env.get("FORGE_HOME"):
        return os.path.expanduser(os.path.expandvars(env["FORGE_HOME"])), "the FORGE_HOME variable"
    try:
        recorded = Path(repo, ".forge-home").read_text(encoding="utf-8").splitlines()[0].strip()
    except (OSError, IndexError):
        recorded = ""
    if recorded:
        return recorded, "setup.sh's record, .forge-home"
    return os.path.join(env.get("HOME", os.path.expanduser("~")), "code", "forge"), "the default place"


def deck_label(name):
    words = name.replace("_", "-").split("-")
    label = " ".join(w.upper() if 1 < len(w) <= 4 and set(w) <= COLORS else w.capitalize() for w in words)
    return label + (" (harness test deck)" if name.startswith("hook-") else "")


def list_decks(repo, forge_home):
    d = Path(repo, "eval", "decks")
    names = sorted(p.stem for p in d.glob("*.txt")) if d.is_dir() else []
    names.sort(key=lambda n: n.startswith("hook-"))
    pre = Path(forge_home or "", *PRECON_DIR)
    precons = sorted(p.name for p in pre.glob("*.dck")) if forge_home and pre.is_dir() else []
    return {"constructed": [{"value": n, "label": deck_label(n)} for n in names],
            "commander": [{"value": f, "label": f[:-4]} for f in precons]}


def suggested_models(repo):
    """The game model first, then the price table's chat models (the models the repository's tests and runs name)."""
    first = default_model(repo)
    out = [{"id": first, "label": "the benchmark's game model (default)"}] if first else []
    try:
        models = json.loads(Path(repo, "eval", "pricing", "prices.json").read_text(encoding="utf-8"))["models"]
    except (OSError, ValueError, KeyError):
        models = {}
    for slug in models:
        # fake/ is the loopback test model; jev and -decisions are decision models, not chat seats.
        if slug.startswith(("fake/", "typesafe/")) or slug.endswith("-decisions"):
            continue
        spec = "openrouter:" + slug
        if spec != first:
            out.append({"id": spec, "label": "in the price table"})
    out.append({"id": "claude-cli:opus", "label": "Claude Code on your subscription (local development only)"})
    return out


def _seat_list(choices, n):
    seats = choices.get("seats") or []
    return [seats[i] if i < len(seats) and isinstance(seats[i], dict) else {} for i in range(n)]


def _condition():
    fields = json.loads(run_batch.PANEL_FILE.read_text(encoding="utf-8"))["pilot_condition"]["fields"]
    return {k.upper(): ("1" if v else "0") if isinstance(v, bool) else str(v) for k, v in fields.items()}


def _bare(name):
    """A plain file name: no path separator and no '..', so it cannot leave its deck directory."""
    return not any(c in name for c in ("/", "\\", os.sep)) and ".." not in name


def _ticked(choices, key):
    """A tick is the JSON boolean true only: the string "false", a 1 or a list is not a consent."""
    return choices.get(key) is True


def _seat_name(s):
    """A seat's name in the game (DECK_X_NAME) from its deck: the label the page shows (a precon's file name)."""
    deck = s["deck"]
    if deck.endswith(".dck"):
        return os.path.basename(deck)[:-4]
    if os.path.isabs(deck):
        return os.path.splitext(os.path.basename(deck))[0]
    return deck_label(deck)


def budget_table(repo):
    """The prices run_batch budgets a run at (cost_report.budget_prices: each model's dearest endpoint where
    eval/pricing/prices.json states one); {} when the table cannot be read."""
    try:
        return cost_report.budget_prices(cost_report.load_prices(Path(repo, "eval", "pricing", "prices.json")))
    except (OSError, ValueError, KeyError):
        return {}


def _usd_per_m(per_token):
    v = float(per_token) * 1e6
    return "$%.2f" % v if v >= 0.01 else "$%.4g" % v


def _usd(v):
    return "$%.2f" % v if v >= 0.005 else "under $0.01"


def cost_estimate(rows, games, effort=None, unpriced=()):
    """A rough cost for a launch: CLAUDE.md's measured GPT-6 Luna game cost scaled, per model seat, by the larger of
    its input and output price ratios to Luna's, summed over the seats and multiplied by the games. Not a cap: no
    budget stops a game on these routes. effort: the picked reasoning effort (None for the provider's default);
    unpriced: (seat, model) pairs with no known price, named as left out."""
    ratio = sum(max(float(r["prompt"]) / LUNA_BUDGET_PRICE["prompt"],
                    float(r["completion"]) / LUNA_BUDGET_PRICE["completion"]) for r in rows)
    mean, low, high = (ratio * v for v in LUNA_GAME_USD)
    if ratio <= 0:
        text = "A rough estimate of what this launch costs: no charge at the listed price"
    else:
        text = "A rough estimate of what this launch costs: about %s a game (%s to %s)" % (_usd(mean), _usd(low),
                                                                                          _usd(high))
        if games > 1:
            text += ", about %s for %d games" % (_usd(mean * games), games)
    text += (". It is scaled from GPT-6 Luna's measured games by the larger of the input and output price ratios "
             "(mean $0.094, range $0.02 to $0.38 a game, 32 games); nothing caps a game's spending here, so a long "
             "game can cost more.")
    if effort:
        text += (" Those games were measured at the provider's default reasoning effort; at %s, a higher effort "
                 "costs more than this figure." % effort)
    for seat_id, model in unpriced:
        text += " Left out: seat %s (model %s): no known price, not included." % (seat_id, model)
    return text


def plan(choices, repo, forge_home, env):
    """What a launch would run: {"route", "argv", "env", "unset", "cwd", "command", "problems", "notes"}.

    Pure apart from reading the repository, the Forge checkout and secrets.env's consent line; starts nothing. The
    returned env holds only what the launch sets on top of the caller's environment, never a key."""
    repo = str(repo)
    problems, notes = [], []
    fmt = choices.get("format") or ""
    if fmt not in ("constructed", "commander"):
        problems.append("Pick a format: constructed (two players, a decklist each) or commander (2 to 4 seats, a "
                        "precon each).")
    try:
        n = int(choices.get("players") or 2)
    except (TypeError, ValueError):
        n = 0
    if n not in (2, 3, 4):
        problems.append("A table has 2, 3 or 4 seats (got %s)." % choices.get("players"))
        n = max(2, min(4, n))
    if fmt == "constructed" and n != 2:
        problems.append("Constructed games here are two-player; pick commander for %d seats." % n)
    try:
        games = int(choices.get("games") or 1)
    except (TypeError, ValueError):
        games = 0
    if games < 1:
        problems.append("Games must be a whole number from 1 up (got %s)." % choices.get("games"))
        games = 1
    effort = choices.get("reasoning_effort")
    if effort in (None, "", "default"):
        effort = None
    elif effort not in run_batch.EFFORTS:
        problems.append("'%s' is not a reasoning effort the harness sends; pick default or one of %s."
                        % (effort, ", ".join(run_batch.EFFORTS)))
        effort = None
    switches = {}
    for key, var, label in TOOL_SWITCHES:
        on = choices.get(key, True)
        if not isinstance(on, bool):
            problems.append("The %s setting is on or off (got %r)." % (label, on))
            on = True
        switches[var] = on
    model_default = default_model(repo)
    secret = read_secrets(repo)

    seats = []
    for i, s in enumerate(_seat_list(choices, n)):
        letter = SEATS[i]
        kind = (s.get("kind") or "").strip()
        deck = (s.get("deck") or "").strip()
        model = (s.get("model") or "").strip()
        if not kind:
            problems.append("Seat %s has no player chosen: pick human, ai, llm, random or floor." % letter)
        elif kind not in KINDS:
            problems.append("Seat %s: '%s' is not a kind of player; pick human, ai, llm, random or floor."
                            % (letter, kind))
        if kind == "human" and letter not in "AB":
            problems.append("Seat %s is a person, but a person can sit only at seat A or B (Forge's match screen "
                            "plays a person there)." % letter)
        if kind == "llm":
            if not model:
                problems.append("Seat %s plays a model but names none: type a model id, e.g. %s."
                                % (letter, model_default or "openrouter:<vendor>/<model>"))
            else:
                if not model.startswith(MODEL_PREFIXES) and MODEL_ID.match("openrouter:" + model) and "/" in model:
                    notes.append("Seat %s: %s read as the OpenRouter model openrouter:%s." % (letter, model, model))
                    model = "openrouter:" + model
                if not MODEL_ID.match(model):
                    problems.append("Seat %s: '%s' is not a model the harness can reach; use "
                                    "openrouter:<vendor>/<model> (any OpenRouter id) or claude-cli:<name>."
                                    % (letter, model))
        path = None
        if fmt == "commander":
            pre = os.path.join(forge_home or "", *PRECON_DIR)
            if not deck:
                problems.append("Seat %s needs a Commander precon: pick one of Forge's precons." % letter)
            elif _bare(deck) and os.path.isfile(os.path.join(pre, deck)):
                path = os.path.join(pre, deck)
            else:
                problems.append("Seat %s: no Commander precon '%s' in %s." % (letter, deck, pre))
        elif fmt == "constructed":
            if not deck:
                problems.append("Seat %s has no deck: pick one of eval/decks." % letter)
            elif _bare(deck) and os.path.isfile(os.path.join(repo, "eval", "decks", deck + ".txt")):
                path = os.path.join(repo, "eval", "decks", deck + ".txt")
            elif os.path.isabs(deck) and deck.endswith((".txt", ".dck")) and os.path.isfile(deck):
                path = deck   # a decklist kept elsewhere, as play-vs-llm.sh takes a path (absolute here)
            else:
                problems.append("Seat %s: no deck '%s' in eval/decks." % (letter, deck))
        seats.append({"seat": letter, "kind": kind, "deck": deck, "path": path, "model": model})

    humans = [s["seat"] for s in seats if s["kind"] == "human"]
    if len(humans) > 1:
        problems.append("Only one seat can be a person (Forge's match screen has one); seats %s are all human."
                        % " and ".join(humans))
    models = [s for s in seats if s["kind"] == "llm" and s["model"].startswith(MODEL_PREFIXES)]
    out_env = {}
    served = cost_report.local_model_problem([s["model"] for s in models], env.get("OPENROUTER_BASE_URL", ""))
    if served:
        problems.append(served[0].upper() + served[1:] + ".")
    remote = [s["seat"] for s in models if s["model"].startswith(OPENROUTER_PREFIXES)
              and not cost_report.is_local(s["model"])]
    if remote:
        if _ticked(choices, "consent_openrouter"):
            out_env["OPENROUTER_ALLOW_EGRESS"] = "1"
            notes.append("OPENROUTER_ALLOW_EGRESS=1 is set for this launch only (your tick); nothing is saved.")
        elif env.get("OPENROUTER_ALLOW_EGRESS") == "1":
            notes.append("Your shell already gives the openrouter.ai consent (OPENROUTER_ALLOW_EGRESS=1).")
        elif secret.get("OPENROUTER_ALLOW_EGRESS") == "1":
            notes.append("Your secrets.env already gives the openrouter.ai consent (OPENROUTER_ALLOW_EGRESS=1).")
            out_env["OPENROUTER_ALLOW_EGRESS"] = "1"
        else:
            problems.append("Seat%s %s use%s an openrouter: model, so this game sends its state (what that seat "
                            "may see, and its decisions) to openrouter.ai. That needs your consent: tick \"%s\" "
                            "(it sets OPENROUTER_ALLOW_EGRESS=1 for this launch only), or put "
                            "OPENROUTER_ALLOW_EGRESS=1 in secrets.env yourself."
                            % ("s" if len(remote) > 1 else "", " and ".join(remote),
                               "" if len(remote) > 1 else "s", TICK_OPENROUTER))
        table = budget_table(repo)
        unpriced, unpriced_models, priced = [], [], []
        for s in models:
            if not s["model"].startswith(OPENROUTER_PREFIXES):
                continue
            row = cost_report.price_of(table, s["model"])
            try:
                notes.append("Seat %s's model is budgeted at %s per million input tokens and %s per million output "
                             "tokens (its dearest endpoint, as run_batch budgets; eval/pricing/prices.json, "
                             "checked %s)." % (s["seat"], _usd_per_m(row["prompt"]), _usd_per_m(row["completion"]),
                                               row.get("checked", "on an unknown date")))
                priced.append(row)
            except (TypeError, KeyError, ValueError):
                unpriced.append(s["seat"])
                unpriced_models.append((s["seat"], s["model"]))
        if unpriced and _ticked(choices, "consent_unpriced"):
            notes.append("Seat %s: the model has no known price; you ticked \"%s\" for this launch."
                         % (" and ".join(unpriced), TICK_UNPRICED))
        elif unpriced:
            problems.append("Seat %s: the model has no known price (no row in eval/pricing/prices.json), so what "
                            "this game costs cannot be told. Tick \"%s\" to play it anyway, or pick a priced model."
                            % (" and ".join(unpriced), TICK_UNPRICED))
        notes.append(LUNA_GAME_COST)
        if priced:
            notes.append(cost_estimate(priced, games, effort, unpriced_models))
        if not env.get("OPENROUTER_API_KEY") and not secret.get("OPENROUTER_API_KEY"):
            problems.append("No OpenRouter key found: put OPENROUTER_API_KEY=... in secrets.env (secrets.env.example "
                            "shows the line); the launch reads it there and the page never shows it.")
    local = [s["seat"] for s in models if s["model"].startswith("claude-cli:")]
    if local:
        if _ticked(choices, "consent_claude_cli"):
            out_env["CLAUDE_CLI_SEAT"] = "1"
            notes.append("CLAUDE_CLI_SEAT=1 is set for this launch only (your tick); nothing is saved.")
        elif env.get("CLAUDE_CLI_SEAT") != "1":
            problems.append("Seat %s uses claude-cli:, which runs Claude Code on your own subscription (local "
                            "development, never scored). Tick \"%s\" (it sets CLAUDE_CLI_SEAT=1 for this launch "
                            "only)." % (" and ".join(local), TICK_CLAUDE))

    if effort and not remote:
        problems.append("A reasoning effort is sent only by an openrouter: model seat (no other lane sends it), and "
                        "this game has none: set reasoning effort to default.")
    for s in models:
        ok = run_batch.MODEL_EFFORTS.get(s["model"].split(":", 1)[1].lower()) if effort else None
        if ok and effort not in ok:
            problems.append("Seat %s: the reasoning effort %s is not a level %s accepts (it takes %s)."
                            % (s["seat"], effort, s["model"].split(":", 1)[1], ", ".join(ok)))
    condition = " ".join(["SMART_REASONING_EFFORT=" + effort if effort else "SMART_REASONING_EFFORT unset"]
                         + ["%s=%s" % (var, "1" if on else "0") for var, on in switches.items()])
    if models:
        text = ("Model seats play with %s: %s for every OpenRouter model seat; the simulate tool (LOOKAHEAD) "
                "lets the model try an option before it chooses, the memory tools (MEMORY_TOOLS) let it look "
                "things up and keep notes during the game (off, the rules lookup goes too: it rides the memory "
                "tools)." % (condition, "the provider's default reasoning effort" if not effort
                             else "reasoning effort " + effort))
        if local:
            text += (" Seat%s %s (claude-cli:) ignore%s this setting: only openrouter: seats read "
                     "SMART_REASONING_EFFORT." % ("s" if len(local) > 1 else "", " and ".join(local),
                                                  "" if len(local) > 1 else "s"))
        notes.append(text)
    changed = bool(effort) or not all(switches.values())

    forge = forge_home or ""
    if not forge or not os.path.isdir(forge):
        problems.append("No Forge checkout at %s. Run 'bash setup.sh' to build one, or set FORGE_HOME to yours."
                        % (forge or "(none found)"))
    elif not os.path.isfile(os.path.join(forge, "run-llm-spike.sh")):
        problems.append("Forge at %s is not built for the harness (no run-llm-spike.sh there). Run 'bash "
                        "setup.sh' (it installs the overlay and builds Forge)." % forge)

    kinds = sorted(s["kind"] for s in seats)
    if fmt == "commander" and games > 1 and "human" not in kinds:
        # HostedMatch continues to the next game with no person seated only for GameType.Constructed: a pod of
        # model and AI seats would stop after game 1 with the window waiting for a click no one makes.
        problems.append("A Commander pod with no person seated plays one game only (got %d): with no person, Forge "
                        "goes on to the next game only in Constructed. Set games to 1, or sit at seat A or B."
                        % games)
    stamp = datetime.datetime.now(datetime.timezone.utc).strftime("%Y%m%dT%H%M%SZ")
    if fmt == "constructed" and n == 2 and kinds == ["human", "llm"]:
        person = seats[0] if seats[0]["kind"] == "human" else seats[1]
        bot = seats[1] if person is seats[0] else seats[0]
        if changed:
            problems.append("play-vs-llm.sh (a person against one model) plays the panels' pilot condition only: "
                            "the provider's default reasoning effort, the simulate tool and the memory tools on. "
                            "Set those back to their defaults for this game.")
        if person["seat"] == "B":
            notes.append("play-vs-llm.sh seats the person at A; your deck and the model's stay as you picked them.")
        argv = ["bash", os.path.join(repo, "play-vs-llm.sh"), "--deck", person["deck"], "--vs", bot["deck"],
                "--model", bot["model"], "--games", str(games)]
        if _ticked(choices, "why"):
            argv.append("--why")
        elif _ticked(choices, "commentary"):
            argv.append("--commentary")
        out_env["FORGE_HOME"] = forge
        if not _ticked(choices, "consent_openrouter"):
            out_env.pop("OPENROUTER_ALLOW_EGRESS", None)   # the script reads secrets.env's consent itself
        result = {"route": "play-vs-llm", "argv": argv, "env": out_env, "unset": [], "cwd": repo}
        notes.append("You play on Forge's match screen; the model plays under the benchmark's pilot condition. "
                     "Its decisions are kept under runs/human/.")
    else:
        if _ticked(choices, "commentary") or _ticked(choices, "why"):
            notes.append("Commentary is printed only for a person against one model (play-vs-llm.sh); this game "
                         "has none, but its transcripts are kept under runs/launcher/.")
        cond = _condition()
        strip = window_strip(env)
        game = {k: cond[k] for k in strip if cond.get(k)}
        if fmt == "commander":
            game["GAME_FORMAT"] = "commander"
        game["PLAYERS"] = str(n)
        # The game finds a seat by its name (MultiSeat refuses a repeat), so seats on one deck carry their letter.
        named = [_seat_name(s) for s in seats if s["path"]]
        for s in seats:
            game["CONTROLLER_" + s["seat"]] = s["kind"]
            if s["path"]:
                game["DECK_" + s["seat"]] = s["path"]
                name = _seat_name(s)
                game["DECK_%s_NAME" % s["seat"]] = name if named.count(name) < 2 else "%s (%s)" % (name, s["seat"])
            if s["kind"] == "llm" and s["model"]:
                game["SMART_MODEL_" + s["seat"]] = game["FAST_MODEL_" + s["seat"]] = s["model"]
        if effort:
            game["SMART_REASONING_EFFORT"] = effort   # one variable: the smart tier of every model seat
        for var, on in switches.items():
            if not on:
                game[var] = "0"
        game.update(MATCH_GAMES=str(games), TRANSCRIPTS="1", EVAL_OUT=os.path.join(repo, "runs", "launcher", stamp))
        game.update(out_env)
        cp = env.get("FORGE_CP_FILE") or "/tmp/forge_cp.txt"
        game["FORGE_CP_FILE"] = cp
        if forge and os.path.isfile(os.path.join(forge, "run-llm-spike.sh")) and not (
                os.path.isfile(cp) and os.path.getsize(cp) > 0):
            problems.append("Forge's classpath list %s is missing (a reboot clears /tmp). Rebuild it once: cd %s && "
                            "mvn -q -o -pl forge-gui-desktop -am dependency:build-classpath -Dmdep.outputFile=%s"
                            % (cp, forge, cp))
        unset = [k for k in strip if k not in game]
        result = {"route": "forge-window", "argv": [os.path.join(forge, "run-llm-spike.sh")], "env": game,
                  "unset": unset, "cwd": forge}
        if remote:
            notes.append("The launch reads OPENROUTER_API_KEY from your environment or secrets.env; to run the "
                         "command by hand, export it yourself first.")
        if humans:
            notes.append("You play seat %s on Forge's match screen." % humans[0])
        else:
            notes.append("No person plays: the game opens in a Forge window for you to watch.")
    notes.append("A game started here is play, never a benchmark score.")
    unset_args = [a for k in result["unset"] for a in ("-u", k)]
    result["command"] = "cd %s && env %s %s" % (shlex.quote(result["cwd"]), " ".join(
        shlex.quote(a) for a in unset_args + ["%s=%s" % kv for kv in sorted(result["env"].items())]),
        " ".join(shlex.quote(a) for a in result["argv"]))
    result.update(problems=problems, notes=notes, condition=condition)
    return result


def child_env(p, repo, env):
    """The environment a launch starts with: the caller's, stripped and set as the plan says. The key is added here,
    for a forge-window game with a model on openrouter.ai, and removed from every other forge-window game."""
    out = {k: v for k, v in env.items() if k not in p["unset"]}
    if p["route"] == "forge-window":
        out = {k: v for k, v in out.items() if not k.startswith(STRIP_PREFIXES)}
    out.update(p["env"])
    if p["route"] == "forge-window":
        remote = any(v.startswith(OPENROUTER_PREFIXES) for k, v in p["env"].items() if "_MODEL_" in k)
        if remote and not out.get("OPENROUTER_API_KEY"):
            key = read_secrets(repo).get("OPENROUTER_API_KEY")
            if key:
                out["OPENROUTER_API_KEY"] = key
        elif not remote:
            out.pop("OPENROUTER_API_KEY", None)
    return out


PROCS = {}   # a started game's log file -> its process, so the feed can say whether the game still runs
LOG_NAME = re.compile(r"launcher-\d{8}T\d{6}\.log\Z")


def start_process(p, env):
    """Start the plan's command detached, its output in a log file beside the game's records."""
    logdir = os.path.join(p["env"].get("EVAL_OUT") or os.path.join(os.path.dirname(os.path.abspath(__file__)),
                                                                     "..", "runs", "launcher"))
    os.makedirs(logdir, exist_ok=True)
    log = os.path.join(logdir, "launcher-%s.log" % datetime.datetime.now().strftime("%Y%m%dT%H%M%S"))
    kw = {"start_new_session": True} if os.name == "posix" else {}
    with open(log, "ab") as fh:
        fh.write(("launcher: %s\nlauncher: model seats' condition: %s\n" % (
            p.get("command", ""), p.get("condition", ""))).encode("utf-8"))
        fh.flush()
        proc = subprocess.Popen(p["argv"], cwd=p["cwd"], env=env, stdout=fh, stderr=subprocess.STDOUT,
                                stdin=subprocess.DEVNULL, **kw)
    PROCS[log] = proc
    return {"pid": proc.pid, "log": log}


def fetch_openrouter_models():
    req = urllib.request.Request(MODELS_URL, headers={"User-Agent": "mtg-launcher"})
    with urllib.request.urlopen(req, timeout=15) as r:
        return json.loads(r.read().decode("utf-8"))


class Launcher:
    """The server's state: where things are, the per-run token, and the two injected effects (process, network)."""

    def __init__(self, repo, forge_home, env, starter=None, fetch_models=None, forge_from=""):
        self.repo, self.forge_home, self.env, self.forge_from = str(repo), forge_home, dict(env), forge_from
        self.token = secrets.token_urlsafe(24)          # the session: only ever in the HttpOnly cookie
        self.nonce = secrets.token_urlsafe(24)          # the one-time key the printed URL carries
        self.clock = time.monotonic
        self.nonce_deadline = self.clock() + NONCE_TTL_S
        self.nonce_used = False
        self.starter = starter or start_process
        self.fetch_models = fetch_models or fetch_openrouter_models
        self._models = None
        self._lock = threading.Lock()

    def options(self):
        return {"formats": [{"value": "constructed", "label": "Constructed, two players (a decklist each)"},
                            {"value": "commander", "label": "Commander, 2 to 4 seats (Forge's precons)"}],
                "decks": list_decks(self.repo, self.forge_home),
                "kinds": [{"value": k, "label": v} for k, v in KINDS.items()],
                "default_model": default_model(self.repo), "suggested_models": suggested_models(self.repo),
                "forge_home": self.forge_home, "forge_from": self.forge_from,
                "ticks": {"openrouter": TICK_OPENROUTER, "claude_cli": TICK_CLAUDE,
                          "unpriced": TICK_UNPRICED}}

    def models(self, q):
        with self._lock:
            if self._models is None:
                try:
                    data = self.fetch_models().get("data") or []
                except Exception as e:   # offline, a proxy, a changed reply: free typing still works
                    return {"models": [], "reason": "Could not read OpenRouter's model list (%s). You can still "
                            "type any model id, e.g. openrouter:<vendor>/<model>." % (str(e)[:120] or type(e).__name__)}
                self._models = []
                for m in data:
                    if not isinstance(m, dict) or not m.get("id"):
                        continue
                    price = m.get("pricing") or {}
                    per_m = lambda x: round(float(x) * 1e6, 3) if x not in (None, "") else None
                    try:
                        prices = (per_m(price.get("prompt")), per_m(price.get("completion")))
                    except (TypeError, ValueError):
                        prices = (None, None)
                    self._models.append({"id": "openrouter:" + m["id"], "name": m.get("name") or m["id"],
                                         "context": m.get("context_length"), "usd_per_m_in": prices[0],
                                         "usd_per_m_out": prices[1]})
            q = (q or "").lower().strip()
            hits = [m for m in self._models if q in m["id"].lower() or q in m["name"].lower()]
            return {"models": hits[:80], "reason": "" if hits else "No OpenRouter model matches '%s'." % q}

    def url(self, port):
        """The URL printed on the launcher's terminal (and opened in the browser): a one-time nonce, never the
        session token."""
        return "http://127.0.0.1:%d/?once=%s" % (port, self.nonce)

    def redeem(self, given):
        """Spend the one-time nonce: "ok" the first time a matching nonce arrives in time, then "used"; "expired"
        once NONCE_TTL_S has passed unused; "wrong" for anything else (which spends nothing)."""
        with self._lock:
            if not given or not _same(given, self.nonce):
                return "wrong"
            if self.nonce_used:
                return "used"
            if self.clock() > self.nonce_deadline:
                return "expired"
            self.nonce_used = True
            return "ok"

    def plan(self, choices):
        return plan(choices, self.repo, self.forge_home, self.env)

    def feed(self, log, n):
        """The last n lines of a launch's log file (where play-vs-llm.sh's commentary goes), or None when the path
        is not a launch log inside the launcher's own log directory (resolved, so no '..' or link leaves it)."""
        root = os.path.realpath(os.path.join(self.repo, "runs", "launcher"))
        if not log or not os.path.isabs(log):
            return None
        real = os.path.realpath(log)
        if os.path.commonpath([real, root]) != root or not LOG_NAME.match(os.path.basename(real)) \
                or not os.path.isfile(real):
            return None
        with open(real, "rb") as fh:
            fh.seek(max(0, os.path.getsize(real) - 65536))
            lines = fh.read().decode("utf-8", "replace").splitlines()
        proc = PROCS.get(log)
        return {"lines": lines[-max(1, min(n, 200)):], "running": None if proc is None else proc.poll() is None}

    def launch(self, choices):
        p = self.plan(choices)
        if p["problems"]:
            return 409, dict(p, started=False)
        started = self.starter(p, child_env(p, self.repo, self.env))
        return 200, dict(p, started=True, **started)


def page_html():
    try:
        return PAGE.read_text(encoding="utf-8")
    except OSError:
        return "<!doctype html><title>launcher</title><p>The page file %s is missing.</p>" % PAGE


def _refusal(text):
    return "<!doctype html><meta charset=\"utf-8\"><title>launcher</title><p>%s</p>" % text


RESTART = ("Stop the launcher (Ctrl-C in its terminal) and start it again: that ends every session it handed out and "
           "prints a new one-time URL.")
NO_SESSION_PAGE = _refusal("Open the launcher with the one-time URL it printed in its terminal; this browser has no "
                           "session with it.")
USED_PAGE = _refusal("This one-time link was already used. If that was not you in another tab or browser, another "
                     "program on this computer opened it first and holds the session. " + RESTART)
EXPIRED_PAGE = _refusal("This one-time link expired: it works only within %d minutes of the launcher's start. %s"
                        % (NONCE_TTL_S // 60, RESTART))


def cookie_name(port):
    """The session cookie's name, per port: a browser's cookies ignore the port, so two launchers would collide."""
    return "launcher_session_%d" % port


def _same(given, secret):
    """A constant-time comparison of a request's value with a secret, on bytes: compare_digest raises TypeError on a
    str with a non-ASCII character, and a header may carry any byte (surrogateescape keeps every one)."""
    return secrets.compare_digest(given.encode("utf-8", "surrogateescape"), secret.encode("utf-8"))


def _loopback(ip):
    try:
        return ipaddress.ip_address(ip.split("%")[0]).is_loopback
    except ValueError:
        return False


def make_server(app, port, host="127.0.0.1"):
    class Handler(BaseHTTPRequestHandler):
        def log_message(self, fmt, *args):   # keep the terminal for the URL and real errors
            pass

        def end_headers(self):
            # Every response: no page of this server hands its address (or anything after it) to another site.
            self.send_header("Referrer-Policy", "no-referrer")
            super().end_headers()

        def _send(self, status, obj, ctype="application/json"):
            body = obj.encode("utf-8") if isinstance(obj, str) else json.dumps(obj).encode("utf-8")
            self.send_response(status)
            self.send_header("Content-Type", ctype + "; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Cache-Control", "no-store")
            self.send_header("X-Content-Type-Options", "nosniff")
            self.end_headers()
            self.wfile.write(body)

        def _allowed_origins(self):
            p = self.server.server_address[1]
            return {"127.0.0.1:%d" % p, "localhost:%d" % p}

        def _session(self):
            """True when the request carries this launcher's session cookie."""
            name = cookie_name(self.server.server_address[1])
            for part in self.headers.get("Cookie", "").split(";"):
                k, _, v = part.strip().partition("=")
                if k == name and _same(v, app.token):
                    return True
            return False

        def _guard(self, auth=False):
            if not _loopback(self.client_address[0]):
                return "only this computer may use the launcher"
            if self.headers.get("Host", "") not in self._allowed_origins():
                return "the Host header is not this launcher's loopback address"
            if auth:
                origin = self.headers.get("Origin")
                if origin is not None and urllib.parse.urlsplit(origin).netloc not in self._allowed_origins():
                    return "a request from another site"
                if self.headers.get(REQUEST_HEADER) != "1":
                    return "the request did not come from the launcher's page (reload the page)"
                if not self._session():
                    return "the request lacks this launcher's session (open the URL it printed in its terminal)"
            return None

        def _redirect_home(self, cookie=None):
            self.send_response(303)
            self.send_header("Location", "/")
            if cookie:
                self.send_header("Set-Cookie", "%s=%s; HttpOnly; SameSite=Strict; Path=/"
                                 % (cookie_name(self.server.server_address[1]), cookie))
            self.send_header("Content-Length", "0")
            self.send_header("Cache-Control", "no-store")
            self.end_headers()

        def do_GET(self):
            why = self._guard()
            if why:
                return self._send(403, {"error": why})
            url = urllib.parse.urlsplit(self.path)
            if url.path in ("/", "/index.html"):
                given = urllib.parse.parse_qs(url.query).get("once", [""])[0]
                if self._session():
                    return self._redirect_home() if given else self._send(200, page_html(), "text/html")
                state = app.redeem(given)
                if state == "ok":
                    return self._redirect_home(app.token)
                page = {"used": USED_PAGE, "expired": EXPIRED_PAGE}.get(state, NO_SESSION_PAGE)
                return self._send(403, page, "text/html")
            if url.path == "/api/options":
                return self._send(200, app.options())
            if url.path == "/api/feed":
                why = self._guard(auth=True)
                q = urllib.parse.parse_qs(url.query)
                try:
                    n = int(q.get("n", ["40"])[0])
                except ValueError:
                    n = 40
                out = None if why else app.feed(q.get("log", [""])[0], n)
                if out is None:
                    return self._send(403, {"error": why or "not a launch log in the launcher's log directory"})
                return self._send(200, out)
            if url.path == "/api/models":
                q = urllib.parse.parse_qs(url.query).get("q", [""])[0]
                return self._send(200, app.models(q))
            return self._send(404, {"error": "no such page"})

        def do_POST(self):
            why = self._guard(auth=True)
            if why:
                return self._send(403, {"error": why})
            try:
                n = int(self.headers.get("Content-Length") or 0)
                choices = json.loads(self.rfile.read(min(n, 1 << 20)).decode("utf-8") or "{}")
                if not isinstance(choices, dict):
                    raise ValueError("not an object")
            except (ValueError, UnicodeDecodeError) as e:
                return self._send(400, {"error": "the choices are not a JSON object: %s" % e})
            path = urllib.parse.urlsplit(self.path).path
            if path == "/api/plan":
                return self._send(200, app.plan(choices))
            if path == "/api/launch":
                status, out = app.launch(choices)
                return self._send(status, out)
            return self._send(404, {"error": "no such endpoint"})

    return ThreadingHTTPServer((host, port), Handler)


def main(argv=None):
    ap = argparse.ArgumentParser(description="A local page that picks a format, decks, seats and models, then opens "
                                 "the game in Forge. Games started here are play, never a benchmark score.")
    ap.add_argument("--port", type=int, default=0, help="the port on 127.0.0.1 (default: a free one)")
    ap.add_argument("--no-browser", action="store_true", help="print the URL, do not open a browser")
    args = ap.parse_args(argv)
    repo = evalpath.REPO
    forge, source = find_forge_home(repo, os.environ)
    app = Launcher(repo, forge, os.environ, forge_from=source)
    server = make_server(app, args.port)
    url = app.url(server.server_address[1])
    print("launcher: open %s (a one-time link: it works once, within %d minutes) (Forge at %s, from %s); "
          "Ctrl-C stops it" % (url, NONCE_TTL_S // 60, forge, source), flush=True)
    if not args.no_browser:
        import webbrowser
        webbrowser.open(url)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        server.server_close()


if __name__ == "__main__":
    main()
