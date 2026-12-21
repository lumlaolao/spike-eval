#!/usr/bin/env python3
"""What recorded games cost: tokens the provider billed, priced from eval/pricing/prices.json.

Counts every model round in a run directory. A MEMORY_TOOLS=1 game writes one `context_call` row per
round (tool rounds included), and those are counted; a game without them is counted from its
`decision` rows. The two are never added together (they describe the same calls).

It is an ESTIMATE of spend. Prompt tokens a row reports as read from the provider's cache
(`cached_tokens`) are priced at the model's `input_cache_read` rate, and tokens written to it
(`cache_write_tokens`) at `input_cache_write`; both default to the full prompt rate when the price file
has no such rate. Rows from before 2026-10-15 carry neither, so their input is an upper bound. It
cannot see calls that left no row (a request that timed out is still billed).

A `claude-cli:` seat (the Claude Code CLI, ClaudeCliBridge) is not priced from tokens: each of its rows carries the
CLI's own `total_cost_usd` as `cost_usd` (its side calls to another model included), and that sum is its spend at
list price and at the budget alike. A CLI process killed at its deadline reports nothing, so it is not counted.

  python3 eval/cost_report.py runs/lines/ctl2/native runs/lines/ctl2/native-lookahead
  python3 eval/cost_report.py --plan 16 runs/lines/ctl2/native     # what 16 more games like these would cost
  python3 eval/cost_report.py --by-decision runs/loop/g40          # calls, $ and seconds by decision type

Each run's dollars are split into uncached input, cached input read, cache write and output (reasoning included).
`--by-decision` is the time view (it replaced latency_report.py): calls, tokens, dollars and the calls' own wall seconds
by decision type and by round kind, the decisions that took a round only for a plan, play windows passed and yielded,
stalls, retries, and the ten slowest calls.
"""
import argparse
import ast
import datetime
import glob
import json
import os
import re
import sys
import urllib.parse

from jsonl_rows import read_rows
from pathlib import Path

PRICES = Path(__file__).resolve().parent / "pricing" / "prices.json"


def load_prices(path=PRICES):
    with open(path) as f:
        return json.load(f)["models"]


# The spec prefixes that reach openrouter.ai: a chat model, and a decision model on the Decisions API
# (`jev:`, LlmSpikeGui's DecisionsBridge). Both send the game state and need the egress opt-in.
DECISIONS_PREFIX = "jev:"
API_PREFIXES = ("openrouter:", DECISIONS_PREFIX)


# A Claude model through the local Claude Code CLI, answering by structured output (ClaudeCliBridge.PREFIX). It
# sends the game state to Anthropic, not to openrouter.ai. Owner, 2026-10-24: a development lane on the owner's own
# subscription, used only with its explicit opt-in (ClaudeCliBridge.OPT_IN) and never in a benchmark score.
CLI_PREFIX = "claude-cli:"
CLI_OPT_IN = "CLAUDE_CLI_SEAT"
# Specs that ask no model at all (LlmSpikeGui's ScriptBridge, GreedyBridge and ReplayBridge).
ZERO_MODEL_PREFIXES = ("script:", "greedy:", "replay:")
# Every prefix the JVM factory routes (LLMBridgeFactory.ROUTED_PREFIXES; test_cost_report checks the two agree). A spec
# with none of them was the bare Claude CLI text lane, retired on 2026-10-25.
KNOWN_PREFIXES = API_PREFIXES + (CLI_PREFIX,) + ZERO_MODEL_PREFIXES


def is_decisions(spec):
    """True for a decision-model spec: a seat with no lookups, answering typed questions."""
    return str(spec or "").startswith(DECISIONS_PREFIX)


def is_cli(spec):
    """True for a `claude-cli:` spec: priced from the CLI's reported cost, not from tokens."""
    return str(spec or "").startswith(CLI_PREFIX)


def lane_of(spec):
    """The prefix of a seat whose backend gives only the `answer` call (`jev:` or `claude-cli:`: no lookups, no preview,
    no text answers), or None."""
    return DECISIONS_PREFIX if is_decisions(spec) else CLI_PREFIX if is_cli(spec) else None


def is_bare(spec):
    """True for a spec no lane takes: a bare Claude name such as `opus`, once the Claude CLI text lane (retired
    2026-10-25). A recorded game line may still name one."""
    s = str(spec or "")
    return bool(s) and not s.startswith(KNOWN_PREFIXES)


def is_cli_lane(spec):
    """True for a spec the local Claude Code CLI answers or answered: `claude-cli:` (ClaudeCliBridge), or a bare name a
    game recorded before the text lane was retired. Both are the development lane (owner, 2026-10-24)."""
    return is_cli(spec) or is_bare(spec)


def misspelled_cli(spec):
    """True for a spec that names a "cli:" lane (any case) but is not `claude-cli:<model>`: a typo the JVM would
    otherwise send to the bare text lane."""
    s = str(spec or "")
    return "cli:" in s.lower() and not s.startswith(CLI_PREFIX)


def cli_flag_refusal(specs, effort, thinking_tokens):
    """Why --claude-cli-effort / --claude-cli-thinking-tokens are refused for these seats (run_batch.py and
    puzzle_solve.py), or None."""
    cli = any(is_cli(s) for s in specs)
    for flag, v in (("--claude-cli-effort", effort), ("--claude-cli-thinking-tokens", thinking_tokens)):
        if v is not None and not cli:
            return "%s is the Claude CLI's (a %s seat); no other seat reads it" % (flag, CLI_PREFIX)
    if thinking_tokens is not None and thinking_tokens < 1:
        return "--claude-cli-thinking-tokens must be a positive number"
    return None


def cli_env(effort, thinking_tokens):
    """A claude-cli: seat's CLI settings as the JVM's environment, pinned for both tiers ("" is the CLI's own default),
    so the operator's shell (CLAUDE_BRIDGE_EFFORT_SMART, MAX_THINKING_TOKENS ...) never reaches it. run_batch.py and
    puzzle_solve.py both launch with these."""
    return {"CLAUDE_BRIDGE_EFFORT": effort or "", "CLAUDE_BRIDGE_EFFORT_SMART": "", "CLAUDE_BRIDGE_EFFORT_FAST": "",
            "CLAUDE_CLI_THINKING_TOKENS": str(thinking_tokens) if thinking_tokens else ""}


def cli_opt_in_refusal(specs, environ):
    """Why a launch whose model seats name `specs` is refused (the JVM's own refusal, said before anything starts): a
    misspelled "cli:" spec, a retired bare Claude name, or a `claude-cli:` seat without the operator's CLI_OPT_IN=1.
    None otherwise."""
    typo = [s for s in specs if misspelled_cli(s)]
    if typo:
        return "%s names a cli: lane but is not %s<model>" % (", ".join(map(str, typo)), CLI_PREFIX)
    bare = [s for s in specs if is_bare(s)]
    if bare:
        return ("%s: the bare Claude CLI text lane is retired (owner, 2026-10-25); use %s<model> with %s=1"
                % (", ".join(map(str, bare)), CLI_PREFIX, CLI_OPT_IN))
    if not any(is_cli(s) for s in specs) or environ.get(CLI_OPT_IN) == "1":
        return None
    return ("a %s seat runs the Claude Code CLI on the operator's own Claude subscription: it is for local development "
            "only and never part of a benchmark score (owner, 2026-10-24). Set %s=1 to choose it." % (CLI_PREFIX, CLI_OPT_IN))


def budget_prices(prices):
    """The prices a budget is checked at: each model's `max` (its dearest endpoint that takes tools) where it
    states one. A report prices at the list rate; a budget must not be overrun when latency routing lands on a
    dearer endpoint, a priority tier or another provider (provider audit, 2026-10-24)."""
    return {m: dict(p, **(p.get("max") or {})) for m, p in prices.items()}


# A price older than this is reported as stale: a provider's rise makes the budget guard under-count in silence.
PRICE_MAX_AGE_DAYS = 30


def stale_prices(prices, models, today=None):
    """[(model, oldest date, age in days)] for each priced, non-free model of `models` whose list price (`checked`,
    which must be a readable date) or budget bound (the date in `max_note`, when it has one) was last checked more
    than PRICE_MAX_AGE_DAYS ago; a price with no readable `checked` counts as stale. Free means $0 at the list rate
    and at the bound (`max`), which run_batch.py's budget reads (budget_prices)."""
    today = today or datetime.date.today()
    bounds = budget_prices(prices)
    out = []

    def age_of(text):
        for d in re.findall(r"\d{4}-\d{2}-\d{2}", str(text or "")):
            try:
                return (today - datetime.date.fromisoformat(d)).days, d
            except ValueError:
                continue                            # not a calendar date: read as no date
        return None

    for m in sorted(set(models)):
        p = prices.get(m)
        if not p or not any(bounds[m].get(k) for k in ("prompt", "completion")):
            continue                                # unpriced, or free at both rates (the loopback fake)
        checked = age_of(p.get("checked"))
        if checked is None:
            out.append((m, "no date", None))
            continue
        age, oldest = max(x for x in (checked, age_of(p.get("max_note"))) if x is not None)
        if age > PRICE_MAX_AGE_DAYS:
            out.append((m, oldest, age))
    return out


def stale_warning(stale):
    """One line naming each stale price, or None."""
    if not stale:
        return None
    return ("WARNING: price older than %d days, re-check eval/pricing/prices.json before trusting a budget: %s"
            % (PRICE_MAX_AGE_DAYS, ", ".join("%s (checked %s%s)" % (m, d, "" if a is None else ", %d days ago" % a)
                                             for m, d, a in stale)))


def model_id(spec):
    """`openrouter:deepseek/deepseek-v4.1-flash` -> `deepseek/deepseek-v4.1-flash`, `jev:typesafe/jev-1.14` ->
    `typesafe/jev-1.14`; None for a non-API spec."""
    if not spec or not str(spec).startswith(API_PREFIXES):
        return None
    return str(spec).split(":", 1)[1]


def game_usage(path):
    """{'game': the game row or None, 'tiers': {(seat, tier): [calls, prompt, completion, cached, cache_write,
    reported_usd, unreported]}} for one file. `seat` is the row's player name (None on a row that has none);
    `reported_usd` sums the rows' own `cost_usd`, and `unreported` is [prompt, completion, cached, cache_write] of the
    rows that carry none; 'unreadable' counts the rows that do not parse (a log cut mid-write)."""
    ctx, dec, game, games, match = {}, {}, None, 0, None
    # Model rows with no usage at all, by (seat, tier): priced as $0 (audit 11 item 8). report_dir counts them only
    # for a seat whose model has a token price (no_usage).
    missing = {"ctx": {}, "dec": {}}
    # Each call's prompt tokens by (seat, tier), for a price entry's long-context threshold (report_dir).
    prompts = {"ctx": {}, "dec": {}}

    def add(bucket, tier, r):
        if no_usage(r):
            m = missing["ctx" if bucket is ctx else "dec"]
            m[(r.get("seat"), tier)] = m.get((r.get("seat"), tier), 0) + 1
        b = bucket.setdefault((r.get("seat"), tier), [0, 0, 0, 0, 0, 0.0, [0, 0, 0, 0]])
        prompts["ctx" if bucket is ctx else "dec"].setdefault((r.get("seat"), tier), []).append(
            max(0, r.get("prompt_tokens") or 0))
        tokens = [max(0, r.get(k) or 0) for k in ("prompt_tokens", "completion_tokens", "cached_tokens", "cache_write_tokens")]
        b[0] += 1
        for i, t in enumerate(tokens):
            b[1 + i] += t
            if r.get("cost_usd") is None:
                b[6][i] += t
        b[5] += max(0.0, r.get("cost_usd") or 0.0)
    rows, unreadable = read_rows(path)
    for _, r in rows:
        t = r.get("t")
        if t == "game":
            game = r
            games += 1              # a best-of-three match file holds one per game
        elif t == "match":
            match = r
        elif t == "context_call":
            add(ctx, r.get("tier") or "?", r)
        elif t == "decision" and r.get("tier") in ("smart", "fast"):
            add(dec, r["tier"], r)
    return {"game": game, "tiers": ctx or dec, "unreadable": unreadable, "games": games, "match": match,
            "missing_by": missing["ctx"] if ctx else missing["dec"],
            "prompts_by": prompts["ctx"] if ctx else prompts["dec"],
            "missing_usage": sum((missing["ctx"] if ctx else missing["dec"]).values()), "rows": len(rows)}


def no_usage(r):
    """True for a model row that reports no usage: no token count and no cost. The harness writes -1 for a count the
    provider did not report (PlayerControllerLLM's context_call row, OpenRouterBridge) and omits a negative cost_usd;
    a missing key (an older line) means the same."""
    def absent(k):
        v = r.get(k)
        return not isinstance(v, (int, float)) or v < 0
    return all(absent(k) for k in ("prompt_tokens", "completion_tokens", "cost_usd"))


def token_priced(p):
    """True for a price entry that bills tokens: not None and not free at both rates (the loopback fake)."""
    return bool(p) and (p.get("prompt", 0) > 0 or p.get("completion", 0) > 0)


# What the budget guard charges a game holding a model row with no usage (no token fields, no cost): the per-game
# mean CLAUDE.md's cost section documents for a one-tier Luna game against Forge's AI (mean $0.094 over 32 games,
# audit of 2026-11-14). The documented figure, not this run's own mean: a run whose every row lacks usage has none.
MISSING_USAGE_GAME_USD = 0.094


# The four parts of a bill, in the order a report prints them. `output` includes reasoning tokens: a provider bills
# them as completion tokens. `reported` is a seat priced by the cost it reported itself (claude-cli:), never split.
PARTS = ("uncached", "cache_read", "cache_write", "output")
PART_LABELS = {"uncached": "uncached input", "cache_read": "cached input read", "cache_write": "cache write",
               "output": "output/reasoning", "reported": "CLI-reported"}


def usd_parts(p, pin, pout, cached=0, written=0):
    """{part: dollars} for one bucket of tokens (PARTS). `cached` and `written` are counted inside `pin`."""
    full = max(0, pin - cached - written)
    return {"uncached": full * p["prompt"], "cache_read": cached * p.get("input_cache_read", p["prompt"]),
            "cache_write": written * p.get("input_cache_write", p["prompt"]), "output": pout * p["completion"]}


def usd_of(p, pin, pout, cached=0, written=0):
    """Dollars for one bucket of tokens. `cached` and `written` are counted inside `pin`."""
    return sum(usd_parts(p, pin, pout, cached, written).values())


# A model the operator serves on this machine (`openrouter:local/<name>` with OPENROUTER_BASE_URL on loopback): it
# bills nobody, so it needs no price row. No provider on openrouter.ai uses this name, and the launchers refuse such a
# spec without a loopback endpoint (local_model_problem), so a typo cannot reach a paid one.
LOCAL_VENDOR = "local/"
LOCAL_PRICE = {"prompt": 0.0, "completion": 0.0, "input_cache_read": 0.0, "source": "served on this machine: no bill"}


def is_local(spec):
    return (model_id(spec) or "").startswith(LOCAL_VENDOR)


def is_loopback(url):
    """True when url names this machine (LlmSpikeGui.LLMBridgeFactory.isLoopbackEndpoint)."""
    try:
        return (urllib.parse.urlparse(url or "").hostname or "") in ("localhost", "127.0.0.1", "::1")
    except ValueError:
        return False


def local_model_problem(specs, base_url):
    """Why a run naming these specs may not start, or None: a local/ model needs a loopback OPENROUTER_BASE_URL, and
    one endpoint serves every API seat, so a provider's model cannot share the run with it."""
    api = sorted({s for s in specs if model_id(s)})
    if not any(is_local(s) for s in api):
        return None
    if not is_loopback(base_url):
        return ("a local/ model is served on this machine: set OPENROUTER_BASE_URL to its loopback address "
                "(http://127.0.0.1:<port>/v1; reach a remote GPU through an ssh tunnel)")
    if not all(is_local(s) or model_id(s).startswith("fake/") for s in api):
        return "one endpoint serves every seat: a local/ model cannot play in one run with %s" % ", ".join(
            s for s in api if not is_local(s))
    return None


def price_of(prices, spec):
    return LOCAL_PRICE if is_local(spec) else prices.get(model_id(spec) or "")


def identities_of(g, seat):
    """The deck identities ('a', 'b') a row's seat (player name) may belong to. The game row names them
    deck_a/deck_b, a batch manifest name_a/name_b. Both, when both identities carry that name (an
    exploratory batch may give them one); only 'a' for a row with no seat or one matching neither.
    A pod's seat C or D ('c', 'd') when the name is neither A's nor B's and that seat names its models
    (the line's players[] entry, or a manifest's seats_cd)."""
    a = seat is not None and seat in (g.get("deck_a"), g.get("name_a"))
    b = seat is not None and seat in (g.get("deck_b"), g.get("name_b"))
    if not (a or b) and seat is not None:
        for ident, entry in pod_seats(g).items():
            if entry.get("name") == seat and ("smart" in entry or "fast" in entry):
                return (ident,)
    return ("a", "b") if a and b else ("b",) if b else ("a",)


def pod_seats(g):
    """A pod's seats C and D by id ({'c': entry}): the game line's players[] entries, else a manifest's seats_cd;
    {} for a two-seat row."""
    seats = {str(p.get("seat", "")).lower(): p for p in g.get("players") or [] if isinstance(p, dict)}
    seats = {i: p for i, p in seats.items() if i in ("c", "d")}
    return seats or {i: p for i, p in (g.get("seats_cd") or {}).items() if isinstance(p, dict)}


def tier_spec(g, ident, tier):
    """The spec seat `ident` ('a' to 'd') names for `tier`: smart_a / fast_b on the row, a pod seat's own entry."""
    key = "smart" if tier == "smart" else "fast"
    if ident in ("a", "b"):
        return g.get("%s_%s" % (key, ident))
    return (pod_seats(g).get(ident) or {}).get(key)


GAME_FILE = re.compile(r"(?:^|-)game-[^/]*\.jsonl$")


def report_dir(run_dir, prices):
    out = {"dir": run_dir, "games": 0, "calls": 0, "prompt_tokens": 0, "completion_tokens": 0, "cached_tokens": 0,
           "cache_write_tokens": 0, "usd": 0.0, "usd_parts": dict.fromkeys(PARTS + ("reported",), 0.0), "row_cost_usd": 0.0,
           "unfinished": 0, "unpriced": set(), "models": set(), "checked": set(), "unreadable": 0,
           "missing_usage_rows": 0, "games_missing_usage": 0, "missing_usage_allowance_usd": 0.0}
    # A game that was killed or capped has no game row but was billed all the same: its tiers are
    # priced from the batch manifest, and it is counted as unfinished.
    manifest = {}
    try:
        with open(os.path.join(run_dir, "batch-manifest.json")) as f:
            manifest = json.load(f).get("condition") or {}
    except (OSError, ValueError):
        pass
    for path in sorted(glob.glob(os.path.join(run_dir, "*.jsonl"))):
        u = game_usage(path)
        g = u["game"] or manifest
        out["games"] += u["games"]      # a match file's games each count; its tokens below sum over all of them
        if u["match"]:
            out["matches"] = out.get("matches", 0) + 1     # absent for single games: their report is unchanged
        out["unreadable"] += u["unreadable"]
        # A file with no game line is unfinished when it billed a model tier, or holds no row at all (a JVM killed
        # before its first write: audit 11 item 8).
        # Only a game file counts (EvalLog's game-<seed>-<ms>.jsonl, run_batch's crashed/unfinished-...-game-...):
        # an empty fake_requests.jsonl is no game started.
        is_game = GAME_FILE.search(os.path.basename(path)) is not None
        out["unfinished"] += 0 if not is_game or u["game"] or (not u["tiers"] and u["rows"]) else 1
        # Rows with no usage price as $0: the cost is a lower bound. The budget guard charges such a game the
        # documented per-game mean on top (MISSING_USAGE_GAME_USD), so it never under-counts. Only a seat whose model
        # bills tokens counts: the loopback fake (free), script:, greedy:, replay: and claude-cli: (no token price)
        # write -1 too and cost nothing to the budget.
        missing = sum(n for (seat, tier), n in u["missing_by"].items()
                      if any(token_priced(price_of(prices, tier_spec(g, i, tier))) for i in identities_of(g, seat)))
        if missing:
            out["missing_usage_rows"] += missing
            out["games_missing_usage"] += 1
            out["missing_usage_allowance_usd"] += MISSING_USAGE_GAME_USD
        # An interrupted match (game lines of a match, no match line) was cut in a game beyond its game lines.
        out["unfinished"] += 1 if u["game"] and u["game"].get("match") and not u["match"] else 0
        for (seat, tier), (calls, pin, pout, cached, written, reported, unreported) in u["tiers"].items():
            out["calls"] += calls
            out["prompt_tokens"] += pin
            out["cached_tokens"] += cached
            out["cache_write_tokens"] += written
            out["row_cost_usd"] += reported
            out["completion_tokens"] += pout
            # Priced by the calling seat's own spec: under seat A's, a model-B-vs-ai batch reads as $0 and
            # --budget-usd never stops it. A name both seats share is priced at the dearer spec (an upper bound).
            specs = [tier_spec(g, i, tier) for i in identities_of(g, seat)]
            cli = [s for s in specs if is_cli(s)]
            priced = {s: p for s, p in ((s, price_of(prices, s)) for s in specs) if p is not None}
            out["unpriced"].update(model_id(s) for s in specs if s not in priced and model_id(s))
            parts = {s: usd_parts(p, pin, pout, cached, written) for s, p in priced.items()}
            if cli:
                # The CLI's own figure for every row it reported (ClaudeCliBridge), plus a name-sharing token-priced
                # seat's rows (those with no cost_usd) at that seat's price: the two seats' spends add.
                others = [usd_of(p, *unreported) for s, p in priced.items()]
                parts = {cli[0]: {"reported": reported + max(others or [0.0])}}
                priced[cli[0]] = {"checked": "CLI-reported"}
            if not parts:
                continue
            spec = max(parts, key=lambda s: sum(parts[s].values()))
            out["models"].add(model_id(spec) or spec)
            # A provider may bill more per token once a call's prompt passes `long_context_over`; the table keeps one
            # rate, so such a call is under-priced: counted, and the cost reported as a lower bound (fmt). Strictly
            # over: the table's comment records each tier as "above" its threshold.
            over = priced[spec].get("long_context_over")
            n_over = sum(1 for t in u["prompts_by"].get((seat, tier), ()) if over and t > over)
            if n_over:
                m = model_id(spec) or spec
                lc = out.setdefault("long_context_calls", {})
                lc[m] = lc.get(m, 0) + n_over
                out.setdefault("long_context_over", {})[m] = over
            out["checked"].add(priced[spec].get("checked", "?"))
            out["usd"] += sum(parts[spec].values())
            for k, v in parts[spec].items():
                out["usd_parts"][k] += v
    return out


# ---------------------------------------------------------------- --by-decision: where the calls and seconds go
# A call slower than this is counted as a stall (a provider holding the request, not the model thinking: g01's eight
# stalls were held to the 300 s deadline, and its retries answered in about 10 s).
STALL_S = 60
TOOL_CALL = re.compile(r"^TOOL CALL (\S+)", re.M)
ANSWER, PLAN = "answer", "set_plan"


def round_kind(reply):
    """What one model round did, from its context_call `raw_reply`: `answer` (it answered, with or without a plan or a
    lookup), `plan-only` (only set_plan: the decision needs another round), `lookup` (only lookups), `no-call` (text and
    no call: a nudge follows) or `failed` (no reply)."""
    if reply is None:
        return "failed"
    names = set(TOOL_CALL.findall(reply))
    if ANSWER in names:
        return "answer"
    if names == {PLAN}:
        return "plan-only"
    return "lookup" if names else "no-call"


def options_of(d):
    """A decision row's option labels (written as a Python list literal), or []."""
    o = d.get("options")
    if isinstance(o, list):
        return o
    try:
        v = ast.literal_eval(o or "[]")
        return v if isinstance(v, list) else []
    except (ValueError, SyntaxError):
        return []


def is_pass(d):
    """A play-window decision that passed: the play row writes a PASS as choice -1 (LlmSpikeGui, evalDec("play", ...));
    one with a fallback (`play(unparsed)->PASS`) was not the model's pass."""
    opts, c = options_of(d), d.get("choice")
    if c == -1:
        return not d.get("fallback")
    return isinstance(c, int) and 0 <= c < len(opts) and str(opts[c]).startswith("PASS")


def call_price(g, seat, tier, prices):
    """The price a model round of `seat` at `tier` is billed at (the dearer spec when both identities share the name;
    report_dir's rule), and whether that seat is a claude-cli: seat (priced by its rows' cost_usd)."""
    specs = call_specs(g, seat, tier)
    priced = [p for p in (price_of(prices, s) for s in specs) if p]
    return (max(priced, key=lambda p: p["prompt"] + p["completion"]) if priced else None), any(is_cli(s) for s in specs)


def call_specs(g, seat, tier):
    """The model specs a round of `seat` at `tier` may be billed under (report_dir's rule)."""
    return [tier_spec(g, i, tier) for i in identities_of(g, seat)]


def _tok(r, k):
    return max(0, r.get(k) or 0)


def decision_calls(rows):
    """[(decision row or None, [call rows])] of one game file, in order. A game with context_call rows (MEMORY_TOOLS=1)
    attributes each seat's calls to that seat's next decision row (the rows are written in that order); calls left at
    the end answered nothing. A game without them counts each smart/fast decision row as its own one call."""
    if not any(r.get("t") == "context_call" for r in rows):
        return [(r, [r]) for r in rows if r.get("t") == "decision" and r.get("tier") in ("smart", "fast")]
    out, pending = [], {}
    for r in rows:
        t = r.get("t")
        if t == "context_call":
            pending.setdefault(r.get("seat"), []).append(r)
        elif t == "decision":
            calls = pending.pop(r.get("seat"), [])
            if calls or r.get("tier") in ("smart", "fast", "plan"):
                out.append((r, calls))
    out.extend((None, calls) for calls in pending.values() if calls)
    return out


def decision_split(run_dir, prices, stall_s=STALL_S):
    """Calls, tokens, dollars (list price) and wall seconds of one run directory by decision type and by round kind
    (round_kind), the slowest calls, and the counts that rank the cost and speed levers: decisions that took a round
    only for a plan, play windows passed, yields given and the windows they skipped, stalls and retries."""
    from aggregate import unscorable               # aggregate imports nothing of this file; loaded only when asked
    manifest = {}
    try:
        with open(os.path.join(run_dir, "batch-manifest.json")) as f:
            manifest = json.load(f).get("condition") or {}
    except (OSError, ValueError):
        pass

    def bucket():
        return {"decisions": 0, "calls": 0, "prompt_tokens": 0, "cached_tokens": 0, "completion_tokens": 0, "usd": 0.0,
                "wall_s": 0.0, "retried": 0, "completions": []}
    by_type, by_round, calls_all = {}, {}, []
    out = {"dir": run_dir, "games": 0, "unscorable": 0, "turns": 0, "model_decisions": 0, "plan_only_decisions": 0,
           "plan_only_rounds": 0, "play_decisions": 0, "play_passes": 0, "play_yields": 0, "windows_yield_skipped": 0,
           "stalls": 0, "stall_s": stall_s, "stall_wait_s": 0.0, "retried_decisions": 0, "retry_s": 0.0,
           "bridge_down_decisions": 0, "unreadable": 0, "unpriced": set(), "models": set(), "checked": set()}
    for path in sorted(glob.glob(os.path.join(run_dir, "*.jsonl"))):
        read, unreadable = read_rows(path)
        rows = [r for _, r in read]
        out["unreadable"] += unreadable
        lines = [r for r in rows if r.get("t") == "game"]      # one per game of a best-of-three match
        game = lines[0] if lines else None
        g = game or manifest
        for line in lines:
            out["games"] += 1
            out["turns"] += line.get("turns") or 0
            out["unscorable"] += 1 if unscorable(dict(line, _file=os.path.basename(path)), run_dir) else 0
            out["bridge_down_decisions"] += sum(line.get(k) or 0 for k in ("bridge_down_decisions_a",
                                                                               "bridge_down_decisions_b"))
        out["windows_yield_skipped"] += sum(1 for r in rows if r.get("t") == "window"
                                            and str(r.get("reason", "")).startswith("yield"))
        for d, calls in decision_calls(rows):
            dtype = "(answered nothing)" if d is None else "plan" if d.get("tier") == "plan" else d.get("type") or "?"
            tb = by_type.setdefault(dtype, bucket())
            retried = bool(d and (d.get("retry_ms") or 0) > 0)
            if d is not None:
                tb["decisions"] += 1
                out["model_decisions"] += 1
                if retried:
                    tb["retried"] += 1
                    out["retried_decisions"] += 1
                    out["retry_s"] += d["retry_ms"] / 1000.0
                if d.get("type") == "play" and d.get("tier") != "plan":
                    out["play_decisions"] += 1
                    out["play_passes"] += 1 if is_pass(d) else 0
                    out["play_yields"] += 1 if "YIELD:" in str(d.get("raw_reply") or "") else 0
            kinds = [round_kind(c.get("raw_reply")) if c.get("t") == "context_call" else "decision-row" for c in calls]
            if "plan-only" in kinds:
                out["plan_only_decisions"] += 1
                out["plan_only_rounds"] += kinds.count("plan-only")
            for c, kind in zip(calls, kinds):
                p, cli = call_price(g, c.get("seat"), c.get("tier"), prices)
                # Which prices the dollars rest on, and which models had none (report_dir's markers).
                specs = [s for s in call_specs(g, c.get("seat"), c.get("tier")) if s]
                out["unpriced"].update(model_id(s) for s in specs if price_of(prices, s) is None and model_id(s))
                if cli:
                    out["models"].update(s for s in specs if is_cli(s))
                    out["checked"].add("CLI-reported")
                elif p:
                    out["models"].update(model_id(s) for s in specs if price_of(prices, s) is p)
                    out["checked"].add(p.get("checked", "?"))
                pin, pout = _tok(c, "prompt_tokens"), _tok(c, "completion_tokens")
                cached, written = _tok(c, "cached_tokens"), _tok(c, "cache_write_tokens")
                usd = max(0.0, c.get("cost_usd") or 0.0) if cli else usd_of(p, pin, pout, cached, written) if p else 0.0
                ms = c["elapsed_ms"] if c.get("t") == "context_call" else (c.get("latency_ms") or 0) + (c.get("retry_ms") or 0)
                wall = max(0, ms or 0) / 1000.0
                for b in (tb, by_round.setdefault(kind, bucket())):
                    b["calls"] += 1
                    b["prompt_tokens"] += pin
                    b["cached_tokens"] += cached
                    b["completion_tokens"] += pout
                    b["usd"] += usd
                    b["wall_s"] += wall
                    b["completions"].append(pout)
                if wall >= stall_s:
                    out["stalls"] += 1
                    out["stall_wait_s"] += wall
                calls_all.append({"file": os.path.basename(path), "seat": c.get("seat"), "turn": c.get("turn"),
                                  "type": dtype, "round": c.get("round"), "kind": kind, "wall_s": wall,
                                  "retried": retried, "attempts": d.get("attempts") if d else None,
                                  "rounds": len(calls), "retry_s": (d.get("retry_ms") or 0) / 1000.0 if d else 0.0,
                                  "provider": c.get("provider")})
    for b in list(by_type.values()) + list(by_round.values()):
        comp = sorted(b.pop("completions"))
        b["completion_median"] = comp[len(comp) // 2] if comp else None
        b["completion_max"] = comp[-1] if comp else None
    out["by_type"], out["by_round"] = by_type, by_round
    out["calls"] = len(calls_all)
    out["wall_s"] = sum(c["wall_s"] for c in calls_all)
    out["slowest"] = sorted(calls_all, key=lambda c: -c["wall_s"])[:10]
    return out


def pct(n, d):
    return "%.0f%%" % (100.0 * n / d) if d else "n/a"


def fmt_split(r):
    """The --by-decision text of one run directory."""
    lines = ["%s: %d games (%d unscorable), %d turns, %d model decisions, %d model calls (%s per turn), %.0f s in calls"
             % (r["dir"].rstrip("/"), r["games"], r["unscorable"], r["turns"], r["model_decisions"], r["calls"],
                "%.1f" % (r["calls"] / float(r["turns"])) if r["turns"] else "n/a", r["wall_s"])]
    if r.get("unpriced"):
        lines[0] += "  [NOT PRICED: %s -- add to eval/pricing/prices.json]" % ", ".join(sorted(r["unpriced"]))
    head = "    %-20s %5s %6s %10s %7s %9s %11s %9s %8s %7s"
    row = "    %-20s %5s %6d %10d %7s %9d %11s %9.4f %8.0f %7d"
    for title, table, key in (("by decision type", r["by_type"], "decisions"), ("by round kind", r["by_round"], None)):
        lines.append("  " + title + ":")
        lines.append(head % ("", "dec" if key else "", "calls", "prompt", "cached", "complet.", "comp med/max",
                             "usd", "wall s", "retried"))
        for k in sorted(table, key=lambda k: -table[k]["usd"] - table[k]["wall_s"] / 1e6):
            b = table[k]
            lines.append(row % (k[:20], b["decisions"] if key else "", b["calls"], b["prompt_tokens"],
                                pct(b["cached_tokens"], b["prompt_tokens"]), b["completion_tokens"],
                                "%s/%s" % (b["completion_median"], b["completion_max"]), b["usd"], b["wall_s"],
                                b["retried"]))
    lines.append("  a round only for a plan: %d decisions of %d (%s), %d rounds"
                 % (r["plan_only_decisions"], r["model_decisions"], pct(r["plan_only_decisions"], r["model_decisions"]),
                    r["plan_only_rounds"]))
    lines.append("  play windows asked: %d, passed %d (%s), answered with a yield %d (%s); windows skipped by a yield: %d"
                 % (r["play_decisions"], r["play_passes"], pct(r["play_passes"], r["play_decisions"]), r["play_yields"],
                    pct(r["play_yields"], r["play_decisions"]), r["windows_yield_skipped"]))
    lines.append("  stalls (a call of %d s or more): %d, %.0f s; decisions retried: %d, %.0f s of retry; "
                 "decisions lost to a dead bridge: %d" % (r["stall_s"], r["stalls"], r["stall_wait_s"],
                                                          r["retried_decisions"], r["retry_s"], r["bridge_down_decisions"]))
    if r.get("unreadable"):
        lines.append("  unreadable rows: %d (a log cut or corrupt)" % r["unreadable"])
    lines.append("  slowest calls:")
    for c in r["slowest"]:
        lines.append("    %6.1f s  %s %s turn %s %s round %s (%s)%s%s" % (
            c["wall_s"], c["file"], c["seat"], c["turn"], c["type"], c["round"], c["kind"],
            "  RETRIED: %s attempts over %d rounds, %.1f s of retry" % (c["attempts"], c["rounds"], c["retry_s"])
            if c["retried"] else "", "  [%s]" % c["provider"] if c["provider"] else ""))
    return "\n".join(lines)


def fmt(r):
    n = r["games"] + r["unfinished"]
    per = r["usd"] / n if n else 0.0
    line = "%s: %d games%s%s, %d model calls, %.2fM prompt + %.2fM completion tokens -> $%.2f ($%.3f per game started)" % (
        r["dir"].rstrip("/"), r["games"], " (in %d best-of-three match%s)" % (r["matches"], "" if r["matches"] == 1 else "es")
        if r.get("matches") else "", (" + %d unfinished" % r["unfinished"]) if r["unfinished"] else "", r["calls"], r["prompt_tokens"] / 1e6, r["completion_tokens"] / 1e6, r["usd"], per)
    if r.get("missing_usage_rows"):
        line += ("  [%d rows had no usage: cost is a lower bound (%d game(s); the budget guard adds $%.3f each)]"
                 % (r["missing_usage_rows"], r["games_missing_usage"], MISSING_USAGE_GAME_USD))
    if r["unpriced"]:
        line += "  [NOT PRICED: %s -- add to eval/pricing/prices.json]" % ", ".join(sorted(r["unpriced"]))
    if r.get("cached_tokens"):
        line += "  (%.0f%% of prompt tokens read from cache)" % (100.0 * r["cached_tokens"] / max(1, r["prompt_tokens"]))
    line += "\n    " + split_line(r)
    if r.get("row_cost_usd") and not r["usd_parts"].get("reported"):
        line += "; the rows' own cost_usd (the provider's figure) sums to $%.4f" % r["row_cost_usd"]
    if r.get("unreadable"):
        line += "\n    unreadable rows: %d (a log cut or corrupt)" % r["unreadable"]
    if r.get("long_context_calls"):
        line = line.replace(" -> $", " -> at least $", 1) + "\n    " + long_context_note(r)
    return line


def long_context_note(r):
    """One line per model with calls past its price entry's `long_context_over` (report_dir): priced at the one
    rate the table keeps, so the cost is a lower bound."""
    return "\n    ".join("%d call(s) to %s passed its long-context threshold (%d prompt tokens), priced at the list "
                         "rate: the cost is a lower bound" % (n, m, (r.get("long_context_over") or {}).get(m, 0))
                         for m, n in sorted(r["long_context_calls"].items()))


def split_line(r):
    """Where a run's dollars went: each part of the bill (PARTS, then a CLI-reported sum) and the cached share of its
    input tokens. A part a row never reports (cache tokens before 2026-10-15) is billed as uncached input."""
    parts = r.get("usd_parts") or {}
    shown = [k for k in PARTS + ("reported",) if k in PARTS or parts.get(k)]
    return "%s; input tokens: %.1f%% cached, %.1f%% cache write" % (
        ", ".join("%s $%.4f" % (PART_LABELS[k], parts.get(k, 0.0)) for k in shown),
        100.0 * r.get("cached_tokens", 0) / max(1, r.get("prompt_tokens", 0)),
        100.0 * r.get("cache_write_tokens", 0) / max(1, r.get("prompt_tokens", 0)))


def summed(rows):
    """The run reports of `rows` added into one (its `dir` is TOTAL)."""
    t = {"dir": "TOTAL", "usd_parts": dict.fromkeys(PARTS + ("reported",), 0.0)}
    for r in rows:
        for k in ("games", "unfinished", "calls", "prompt_tokens", "completion_tokens", "cached_tokens",
                  "cache_write_tokens", "usd", "row_cost_usd", "missing_usage_rows", "games_missing_usage"):
            t[k] = t.get(k, 0) + r.get(k, 0)
        if r.get("matches"):
            t["matches"] = t.get("matches", 0) + r["matches"]
        for k, v in r["usd_parts"].items():
            t["usd_parts"][k] += v
        for m, n in (r.get("long_context_calls") or {}).items():
            lc = t.setdefault("long_context_calls", {})
            lc[m] = lc.get(m, 0) + n
            t.setdefault("long_context_over", {})[m] = r["long_context_over"][m]
    return t


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("dirs", nargs="+", help="run directories")
    ap.add_argument("--plan", type=int, default=0, metavar="N",
                    help="also print what N more games at each directory's per-game cost would be")
    ap.add_argument("--json", action="store_true")
    ap.add_argument("--by-decision", action="store_true",
                    help="split calls, tokens, dollars and wall seconds by decision type and by round kind, and list "
                         "the slowest calls (replaces latency_report.py)")
    ap.add_argument("--stall-seconds", type=float, default=STALL_S, metavar="S",
                    help="with --by-decision: a call this slow counts as a stall (default %(default)s)")
    a = ap.parse_args(argv)
    prices = load_prices()
    if a.by_decision:
        splits = [decision_split(d, prices, a.stall_seconds) for d in a.dirs]
        if a.json:
            print(json.dumps([dict(r, unpriced=sorted(r["unpriced"]), models=sorted(r["models"]),
                                   checked=sorted(r["checked"]),
                                   stale=[m for m, _, _ in stale_prices(prices, r["models"])])
                              for r in splits], indent=1))
            return 0
        print("\n\n".join(fmt_split(s) for s in splits))
        print("prices checked %s" % (", ".join(sorted(set(c for r in splits for c in r["checked"]))) or "n/a"))
        warn = stale_warning(stale_prices(prices, [m for r in splits for m in r["models"]]))
        if warn:
            print(warn)
        return 0
    rows = [report_dir(d, prices) for d in a.dirs]
    if a.json:
        print(json.dumps([dict(r, unpriced=sorted(r["unpriced"]), models=sorted(r["models"]), checked=sorted(r["checked"]),
                               stale=[m for m, _, _ in stale_prices(prices, r["models"])])
                          for r in rows], indent=1))
        return 0
    for r in rows:
        print(fmt(r))
        if a.plan and r["games"] + r["unfinished"]:
            print("    %d more games like these: about $%.2f" % (a.plan, a.plan * r["usd"] / (r["games"] + r["unfinished"])))
            if r.get("matches"):
                print("    (these games were played in matches of up to three games: %d more matches cost up to "
                      "three times that)" % a.plan)
    if len(rows) > 1:
        t = summed(rows)
        print("TOTAL: %d games + %d unfinished, %s$%.2f%s" % (
            t["games"], t["unfinished"], "at least " if t.get("long_context_calls") else "", t["usd"],
            "  [%d rows had no usage: cost is a lower bound]" % t["missing_usage_rows"]
            if t.get("missing_usage_rows") else ""))
        if t.get("long_context_calls"):
            print("    " + long_context_note(t))
        print("    " + split_line(t))
    checked = sorted(set(c for r in rows for c in r["checked"]))
    print("prices checked %s; cached prompt tokens priced at the cache rate where rows record them; "
          "calls with no row are not counted" % (", ".join(checked) or "n/a"))
    warn = stale_warning(stale_prices(prices, [m for r in rows for m in r["models"]]))
    if warn:
        print(warn)
    return 0


if __name__ == "__main__":
    sys.exit(main())
