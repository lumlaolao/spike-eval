#!/usr/bin/env python3
"""Aggregate MTG Forge LLM eval JSONL logs into win rates + decision stats.

Reads every game-*.jsonl in a directory. Prints:
  - per-arm win rates with Wilson 95% CIs (draws/invalids excluded from
    denominators, reported separately)
  - paired analysis when both swap variants of a seed exist (per-seed
    paired outcomes + paired-bootstrap CI on the win-rate delta)
  - decision-level stats: per-tier counts, mean/p90 latency, fallback
    rates, per-decision-type volume

Contract (final, documented in eval/README.md): the game line is
IDENTITY-KEYED, not seat-keyed. winner "A" means deck-identity A (the
DECK_A/CONTROLLER_A/SMART_A configuration) won, REGARDLESS of seat swap;
controller_a/smart_a/... always describe identity A's raw config. swap:true
is pairing/seat metadata only: it records that identity B sat in seat 1
(went first into the players list). Arm attribution therefore never flips
on swap; only the seat-bias diagnostic consults it.

Experiment grouping (2026-09-06): a directory may hold games recorded under
more than one CONDITION (different context profile, memory tools, model,
checkpoint, budgets, ...). Games are grouped by their full recorded condition
BEFORE any seed/swap deduplication, so a rerun under a different profile can
never silently replace the original. Win rates and paired statistics are
computed per experiment; the top-level arms/paired blocks are only filled when
the directory holds exactly one experiment, otherwise they are refused and the
per-experiment results live under "experiments". Legacy lines missing the
newer fields form their own explicitly labelled experiment.

Served identity (2026-09-07): the served_* fields (what the endpoint said
answered) are part of the condition exactly as each game recorded them. An
unresolved value is never filled from another game, never paired with a
resolved game of the same seed and never deduplicated against one; two games
that each resolved only smart or only fast are two experiments, not one joint
model condition. A cited game whose llm seats name nothing is ineligible
(exit 3) on its own, regardless of its neighbours; baseline seats (floor,
random, ai) have no model to name and are reported not-applicable.

Usage:
  python3 eval/aggregate.py <dir> [--json] [--bootstrap-seed N] [--resamples N]
                                   [--experiment ID] [--sanity-arms]
"""

import argparse
import hashlib
import json
import math
import random
import re
import sys
from collections import Counter, defaultdict
from pathlib import Path

DEFAULT_RESAMPLES = 10_000
DEFAULT_BOOTSTRAP_SEED = 20260715  # fixed for reproducible CIs
DEFAULT_MAX_FALLBACK_RATE = 0.10
# The command's exit codes, one per failed gate (the first that failed). 0 is clean, 1 a
# usage or read error.
EXIT_FALLBACK_GATE = 2
EXIT_MODEL_IDENTITY_GATE = 3
EXIT_HARNESS_DECIDED_GATE = 4
EXIT_SANITY_VIOLATION = 5
EXIT_SANITY_MISSING = 6
# The harness-decided share: decisions the harness made when the model could have (match_review's
# TAKEN and LOST, and any Forge-AI row), over the llm identities' decisions that chose something: a play window the
# seat passed is not counted (critique E7: hundreds of passes made 2% of all decisions most of those that mattered).
# Forced picks (one legal option) are not counted; the fallback rate above counts them, which hides this number.
# Besides the share, any harness-decided row in a turn where the seat cast or activated something fails the gate:
# that is the turn a lost decision costs most (a combo turn).
DEFAULT_MAX_HARNESS_DECIDED_RATE = 0.02

# Default for fields the harness did not yet emit when the line was written.
# Kept DISTINCT from "unknown": absent means this run predates the field and
# cannot be judged; "unknown" means the run could have resolved the value and
# didn't. The identity gate fails the second and excuses the first, so adding
# the gate does not retroactively condemn every older run dir.
MISSING = "(pre-provenance)"

# Self-describing provenance fields appended to the game line (see spec B).
# (game-line key, display default when the field is absent on legacy lines)
PROVENANCE_FIELDS = (
    ("discipline", "unspecified"),
    ("engine_sha", "unknown"),
    ("overlay_sha", "unknown"),
    ("deck_sha", "unknown"),
    ("mulligan_heuristic", "unknown"),
    ("skip_heuristics", "unknown"),
    ("plan_a", "unknown"),
    ("plan_b", "unknown"),
    ("smart_budget", "unknown"),
    ("fast_budget", "unknown"),
    ("claude_deadline_ms", "unknown"),
    # OPENROUTER_TIMEOUT_MS as the operator set it; "" unset, as every line before the stamp (pr-review of #355).
    ("openrouter_timeout_ms", ""),
    ("game_cap_ms", "unknown"),
    # Resolved model identity (added 2026-07-26). The configured spec is not an
    # identity: SMART_MODEL_A="openrouter:default_model" against a local server
    # names no checkpoint, which is why stage1-student-eval and
    # stage2-student-eval are indistinguishable in provenance despite being
    # different adapters. served_* is what the endpoint said actually answered.
    ("served_smart_a", MISSING),
    ("served_smart_b", MISSING),
    ("served_fast_a", MISSING),
    ("served_fast_b", MISSING),
    ("openrouter_base_url", MISSING),
    # The precisions an openrouter: seat may be served at (OPENROUTER_QUANTIZATIONS): what the model ran at, so a
    # condition. Default "": a game from before the filter was unfiltered, as is one that stamps it empty.
    ("openrouter_quantizations", ""),
    # A price ceiling (OPENROUTER_MAX_PRICE) is a condition too: at list an open-weight model may find only a 4-bit
    # host (standards review of #327). Default "" as above.
    ("openrouter_max_price", ""),
    ("checkpoint_sha", MISSING),
    ("model_cfg_sha", MISSING),
    ("temperature_a", MISSING),
    ("temperature_b", MISSING),
    ("seed_bank", MISSING),
    ("context_profile", MISSING),
    ("context_sha", MISSING),
    # The faithful observation's version (SeatObservation.VERSION): what the seat reads is a condition.
    ("observation_version", MISSING),
    ("memory_tools", MISSING),
    ("memory_tools_version", MISSING),
    # Reasoning effort is part of the player's identity, like temperature.
    ("claude_effort_smart", MISSING),
    ("claude_effort_fast", MISSING),
    # The openrouter: smart tier's effort (SMART_REASONING_EFFORT, critique V1); a game from before it sent none.
    ("reasoning_effort_a", "provider-default"),
    ("reasoning_effort_b", "provider-default"),
    # What the seat can do beyond answering: the tool protocol (native vs text) and each opt-in
    # tool are conditions and never pool (CLAUDE.md). native_tools_downgraded is an observation
    # (a provider refused function calling mid-game): such a game is not a clean native-tools
    # game and stays apart, as served_* do.
    ("native_tools", MISSING),
    ("native_tools_seats", MISSING),
    ("native_tools_version", MISSING),
    ("native_tools_downgraded", MISSING),
    # How a decision is answered: a call to `answer` (AnswerTool) or a text tag line. Tool and text
    # answers are different conditions and never pool (CLAUDE.md, owner decision 2026-10-15).
    ("answer_tool", MISSING),
    ("answer_tool_seats", MISSING),
    ("answer_tool_version", MISSING),
    ("rules_tool", MISSING),
    ("rules_tool_version", MISSING),
    ("rules_effective", MISSING),
    ("lookahead", MISSING),
    ("lookahead_version", MISSING),
    # One bridge for every decision (ONE_TIER) vs the smart/fast split: how hard the model may
    # think per decision type is a condition.
    ("one_tier", MISSING),
    # PRINCIPLES and the static reference left out of the system prompt (NO_COACHING): an
    # assistance condition (docs/STANDARDS.md section 8).
    ("no_coaching", MISSING),
    # One conversation per seat (ONE_CHAT, an arm deleted on 2026-12-17: lines since say false) vs a stateless ask.
    # one_chat_version also records the carried-decision cap of a TURN_CHAT seat.
    ("one_chat", MISSING),
    ("one_chat_version", MISSING),
    # The conversation bounded by the game turn (TURN_CHAT).
    ("turn_chat", MISSING),
    ("turn_chat_version", MISSING),
    # The questions a jev: decision-model seat is asked (DecisionsBridge), per identity; stamped only for a
    # jev: seat, so a line without it had no such seat, before the stamp or after.
    ("decisions_bridge_version_a", "none"),
    ("decisions_bridge_version_b", "none"),
    # The Claude CLI answer bridge (ClaudeCliBridge) a claude-cli: seat plays through, per identity; stamped only for
    # such a seat.
    ("claude_cli_bridge_version_a", "none"),
    ("claude_cli_bridge_version_b", "none"),
    # Its thinking budget (CLAUDE_CLI_THINKING_TOKENS, "cli-default" when unset), per identity, only for such a seat.
    ("claude_cli_thinking_tokens_a", "none"),
    ("claude_cli_thinking_tokens_b", "none"),
    # A game with a development-lane seat (claude-cli:, owner 2026-10-24): never pooled with a benchmark game.
    ("dev_lane", "none"),
    # The interface the model plays through, as one number (docs/STANDARDS.md section 8).
    ("harness_epoch", MISSING),
    # Prompt caching (Anthropic models): changes what a run costs, not what the model answers.
    ("prompt_cache", MISSING),
    # The format the decks are built for (GAME_FORMAT). A line without it was Legacy: the only format then.
    ("game_format", "legacy"),
    # The seats at the table (PLAYERS, MultiSeat.java): a two-seat line carries none. A game of more seats is a
    # placement, never pooled with a two-seat one.
    ("n_players", 2),
    # What the seat reads in such a game beyond the two-player stamps (MultiSeat.VERSION); none on a two-seat line.
    ("multi_opponent_version", "none"),
    # Two opt-in switches that change how the seat plays (issue #117): PLAN_EXECUTE (deleted on 2026-12-17; lines
    # since say false) made the harness play steps of the model's own stated turn plan, TIER_FAST_TYPES moves decision types off the
    # reasoning tier. Neither was stamped, keyed or pinned, so games played with them on and off pooled
    # into one experiment. A legacy line that carries neither reads MISSING, as a distinct condition.
    ("plan_execute", MISSING),
    ("tier_fast_types", MISSING),
    # The hidden-menu arm (PROPOSE_ACTIONS, harness-epoch-74): every line before it was a menu game.
    ("propose_actions", False),
    ("propose_audit", False),
    # PROPOSE_TERSE (harness-epoch-80): a rules refusal said only "ILLEGAL", not the rule; every line before it did.
    ("propose_terse", False),
    # The Forge AI profile each identity's ai / ai-log seat played (AI_PROFILE_A / _B, issue #381). "" is the compiled
    # AiProps defaults, the opponent of every game before the stamp, so an old line and an empty stamp pool.
    ("ai_profile_a", ""),
    ("ai_profile_b", ""),
    # PROPOSE_NOTEBOOK (harness-epoch-81): a proposal decision listed the game's earlier refusals; no line before it did.
    ("propose_notebook", False),
    # SHADOW_AI asked Forge's AI on the side for a label (a DAgger corpus), and an AI timeout weakened the game's
    # isolation: a condition (#345). The labeller was removed with the training track (2026-12-17); lines say false.
    ("shadow_ai", False),
)

# Decisions lost to a dead model bridge, per identity (issue #369; the rule and its reasons:
# docs/harness/ARCHITECTURE.md, "A game the model's bridge did not play is not scored").
# (a puzzle row carries one count, `bridge_down_decisions`: lost_decisions reads it the same way)
BRIDGE_DOWN_FIELDS = ("bridge_down_decisions_a", "bridge_down_decisions_b", "bridge_down_decisions")
# Decisions lost to the model's context window (defect D2): the model's limit, not an outage, so counted apart, but
# the game is left out and replayed exactly as a dead-bridge one (lost_decisions). A line without the fields reads 0.
CONTEXT_LIMIT_FIELDS = ("context_limit_decisions_a", "context_limit_decisions_b", "context_limit_decisions")
# A line from before the fields is judged by its log (log_bridge_down): an ask's last attempt is the outcome line after
# "[BRIDGE <label>] no reply (attempt N/N)" and before that seat's next line; _TRANSPORT is HttpDeadline.transportError
# and gaveNoReply in the bridges' log words, and an outcome followed by an _ANSWERED_STATUS line was the provider's
# answer.
_LAST_ATTEMPT = re.compile(r"\[BRIDGE ([^\]]+)\] no reply \(attempt (\d+)/(\d+)\)")
_OUTCOME = re.compile(r"^\[(?:OPENROUTER|JEV) ([^\]]+)\] (.*)$")
_SEAT_LINE = re.compile(r"^\[([^\]]+)\] ")
_TRANSPORT = re.compile(r"^(?:\[JEV-NO-ANSWER\] )?(?:HTTP \d+|stalled connection|"
                        r"error: java\.net\.http\.HttpConnectTimeoutException|"
                        r"error: javax?\.(?:net|io|nio)\.(?!http\.HttpTimeoutException|UncheckedIOException)|"
                        r"no response within .*\((?:no-headers|silent)\))")
_ANSWERED_STATUS = ("[ROUTING-FILTER]", "[NATIVE-TOOLS->TEXT]")
_EVAL_JSONL = re.compile(r"\[EVAL\] jsonl (game-[0-9-]+\.jsonl)\s*$")


def log_bridge_down(text):
    """Decisions a game log shows lost to the transport (the rule above)."""
    lines = text.splitlines()
    pending, lost = {}, 0                       # bridge label -> its seat, awaiting the last attempt's outcome
    for i, line in enumerate(lines):
        m = _LAST_ATTEMPT.search(line)
        if m:
            pending.pop(m.group(1), None)
            if m.group(2) == m.group(3):
                pending[m.group(1)] = m.group(1).rsplit("/", 1)[0]
            continue
        m = _OUTCOME.match(line)
        if not m:
            seat = _SEAT_LINE.match(line)
            if seat:                            # the seat moved on: its last attempt printed no outcome
                for label in [k for k, v in pending.items() if v == seat.group(1)]:
                    del pending[label]
            continue
        label, rest = m.group(1), m.group(2)
        if pending.pop(label, None) is None:
            continue
        if _TRANSPORT.match(rest):
            nxt = _OUTCOME.match(lines[i + 1]) if i + 1 < len(lines) else None
            if not (nxt and nxt.group(1) == label and nxt.group(2).startswith(_ANSWERED_STATUS)):
                lost += 1
    return lost


def game_log(log_dir, seed, swap):
    """Where run_batch.py writes a game's log: game-<seed>-<0|1>.log."""
    return Path(log_dir) / ("game-%s-%d.log" % (seed, 1 if swap else 0))


def log_game_file(log_path):
    """The game file a game's JVM named in its log ("[EVAL] jsonl <name>"), or None (no such line, no log)."""
    try:
        with open(log_path, encoding="utf-8", errors="replace") as f:
            for line in f:
                m = _EVAL_JSONL.match(line)
                if m:
                    return m.group(1)
    except OSError:
        pass
    return None


def paired_log(game, log_dir):
    """The game's own log in `log_dir`, or None. When the game knows its file (`_file`), the log whose "[EVAL] jsonl"
    line names it; else, or when no log names a file, the one named for its seat order. A log that names another
    game file is that game's, never this one's."""
    seed = game.get("seed")
    if seed is None or log_dir is None:
        return None
    swap = bool(game.get("swap"))
    own = game_log(log_dir, seed, swap)
    names = {p: log_game_file(p) for p in (own, game_log(log_dir, seed, not swap))}
    mine = game.get("_file")
    if mine:
        for p, name in names.items():
            if name == mine:
                return p
    if not own.is_file() or (mine and names[own] and names[own] != mine):
        return None
    return own


def bridge_down_decisions(game, log_dir=None):
    """Decisions this game lost to a dead model bridge: the game line's count when it carries one, else the transport
    failures its paired log in `log_dir` shows (paired_log, log_bridge_down; parse_dir_full keeps the result as
    `_bridge_down_log`). The one reader aggregate.py, defect_analyzer.py and run_batch.py share."""
    pod = _pod_seat_counts(game, "bridge_down_decisions")
    if any(f in game for f in BRIDGE_DOWN_FIELDS) or any(v is not None for v in pod):
        return sum(v for v in [game.get(f) for f in BRIDGE_DOWN_FIELDS] + pod
                   if isinstance(v, int) and not isinstance(v, bool) and v > 0)
    if "_bridge_down_log" in game:
        return game["_bridge_down_log"]
    p = paired_log(game, log_dir)
    if p is None:
        return 0
    try:
        return log_bridge_down(p.read_text(encoding="utf-8", errors="replace"))
    except OSError:
        return 0


def context_limit_decisions(game):
    """Decisions this game line or puzzle row lost to a context-length refusal (CONTEXT_LIMIT_FIELDS), 0 without them."""
    counts = [game.get(f) for f in CONTEXT_LIMIT_FIELDS] + _pod_seat_counts(game, "context_limit_decisions")
    return sum(v for v in counts if isinstance(v, int) and not isinstance(v, bool) and v > 0)


def log_write_failed(game):
    """Whether a row of this game's log failed to write (EvalLog's checkError, issue #427): its jsonl may be cut, so no
    score reads it. A line from before the key is not refused."""
    return game.get("eval_log_write_failed") is True


def lost_decisions(rec, log_dir=None):
    """Decisions a game line or puzzle row lost that were not the model's, 0 when it fully played: to a routing filter
    (a puzzle row's routing_refusals), to a dead model bridge (bridge_down_decisions), to the model's context window
    (context_limit_decisions), or 1 for a log that may be cut (log_write_failed). The one predicate every consumer
    reads: unscorable, puzzle_score, puzzle_solve, mtg_env."""
    return ((rec.get("routing_refusals") or 0) + bridge_down_decisions(rec, log_dir) + context_limit_decisions(rec)
            + (1 if log_write_failed(rec) else 0))


def unscorable(rec, log_dir=None):
    """A game or puzzle attempt no score is taken over: the model did not fully play it (lost_decisions). Its recorded
    winner is kept on the line."""
    return lost_decisions(rec, log_dir) > 0


def is_pod(game):
    """A game of three or four players (PLAYERS, MultiSeat.java): `n_players` above 2 or a `players` list of more
    than two seats. Its winner may be seat C or D, so it is a placement, never an A-versus-B result: the two-player
    rates (summarize_arms, summarize_paired, summarize_games' decisive and seat-bias counts) leave it out and say how
    many they left out. Placement scoring is not built. The gates (identity, fallback, tool accounting) judge it."""
    n, players = game.get("n_players"), game.get("players")
    return ((isinstance(n, int) and not isinstance(n, bool) and n > 2)
            or (isinstance(players, list) and len(players) > 2))


def _pod_seat_counts(game, field):
    """The counts a pod's seats C and D carry in their `players` entries (MultiSeat.gameLineFields); seats A and B
    are the line's flat `_a`/`_b` fields and are not read here a second time."""
    players = game.get("players")
    return [e.get(field) for e in players if isinstance(e, dict) and e.get("seat") in ("C", "D")] \
        if isinstance(players, list) else []


def scored_winner(game):
    """The winner a score reads: "invalid" for an unscorable game, else the line's."""
    return "invalid" if unscorable(game) else game.get("winner")


# Identity fields a cited run must resolve. A value in this set means the field
# is present but names nothing — an alias the endpoint never disambiguated.
UNATTRIBUTABLE_VALUES = ("unknown", "", "unregistered")

# ---------------------------------------------------------- experiment key
#
# An EXPERIMENT is the set of games that were played under one recorded
# condition. Its key is every behaviorally relevant field the game line
# carries: the arm configuration (who played, with which model spec and deck
# identity) plus every provenance field except the two that describe how the
# run was LABELLED rather than how it BEHAVED (discipline, seed_bank). Two
# games whose keys differ are different measurements and are never pooled
# into one win rate or one paired delta, whatever directory they share.
CONDITION_ARM_FIELDS = ("deck_a", "deck_b", "controller_a", "controller_b",
                        "smart_a", "smart_b", "fast_a", "fast_b")
# prompt_cache is recorded but does not split experiments: the provider returns the same output
# with or without its cache, so caching on and off are one measurement at two prices.
NON_BEHAVIORAL_PROVENANCE = ("discipline", "seed_bank", "prompt_cache", "openrouter_provider_sort")
# What the endpoint said answered, keyed by deck identity and tier. These are
# OBSERVATIONS and partition experiments exactly as recorded (2026-09-07): a
# game whose endpoint named nothing ("unknown") is a different measurement from
# one whose endpoint named a checkpoint, and two games that each named only
# half of a smart/fast pair are two measurements, not one joint condition.
# Nothing is ever filled in from another game. The absent-field state
# (MISSING, pre-provenance) stays distinct from the present-but-empty state
# ("unknown"); see served_identity_status() for the per-field classification.
SERVED_FIELDS = ("served_smart_a", "served_smart_b", "served_fast_a", "served_fast_b")
CONDITION_FIELDS = CONDITION_ARM_FIELDS + tuple(
    n for n, _ in PROVENANCE_FIELDS if n not in NON_BEHAVIORAL_PROVENANCE)
# A best-of-three match (MATCH=bo3, run_batch.py --match bo3): `match` is a condition, joined to the key only when the
# line carries it, so a single game's condition (and experiment id) is what it always was and a match game never pools
# with one. `match_id` ("<seed>-<swap>") and `game_no` say which match and which game of it: identity, not condition.
MATCH_CONDITION_FIELDS = ("match",)
MATCH_IDENTITY_FIELDS = ("match_id", "game_no")

# Per-field evidential status of a served identity (served_identity_status).
SERVED_RESOLVED = "resolved"            # the endpoint named a model
SERVED_UNRESOLVED = "unresolved"        # field present, names nothing (UNATTRIBUTABLE_VALUES)
SERVED_MISSING = "missing"              # field absent: pre-provenance line
SERVED_NOT_APPLICABLE = "not-applicable"  # seat is not llm-controlled; no model to name


def _is_resolved(v):
    return v != MISSING and str(v).strip() not in UNATTRIBUTABLE_VALUES


def served_identity_status(condition):
    """Classify each served_* field of a condition without altering its value.

    Returns {field: {"value": recorded value, "status": SERVED_*}}. A seat whose
    controller is not "llm" has no model to name, so whatever the harness
    stamped there (the Java side writes "unknown" for every seat it never
    routed) is NOT-APPLICABLE rather than unresolved: a floor/random/ai
    baseline seat must never read as an attribution failure."""
    out = {}
    for f in SERVED_FIELDS:
        ident = f[-1]
        ctrl = condition.get("controller_%s" % ident)
        v = condition.get(f, MISSING)
        if ctrl != "llm":
            status = SERVED_NOT_APPLICABLE
        elif v == MISSING:
            status = SERVED_MISSING
        elif not _is_resolved(v):
            status = SERVED_UNRESOLVED
        else:
            status = SERVED_RESOLVED
        out[f] = {"value": v, "status": status}
    # A pod's model seats C and D (models_cd, only seats whose controller is llm): served_smart_c and the like, a
    # served field the line lacks (written before the per-seat served models) MISSING as for A and B.
    for seat, vals in sorted((condition.get("models_cd") or {}).items()):
        for i, tier in ((2, "smart"), (3, "fast")):
            v = vals[i] if len(vals) > i and vals[i] is not None else MISSING
            status = (SERVED_MISSING if v == MISSING else SERVED_RESOLVED if _is_resolved(v)
                      else SERVED_UNRESOLVED)
            out["served_%s_%s" % (tier, seat)] = {"value": v, "status": status}
    return out


def identity_status(condition):
    """One word for the whole condition: 'unresolved' if any applicable served
    field names nothing, else 'legacy' if any is absent, else 'resolved' when at
    least one llm seat exists, else 'not-applicable' (no model played)."""
    statuses = {x["status"] for x in served_identity_status(condition).values()}
    if SERVED_UNRESOLVED in statuses:
        return SERVED_UNRESOLVED
    if SERVED_MISSING in statuses:
        return "legacy"
    if SERVED_RESOLVED in statuses:
        return SERVED_RESOLVED
    return SERVED_NOT_APPLICABLE


def _canon(obj):
    """Stable serialization for grouping keys and ids."""
    return json.dumps(obj, sort_keys=True, default=str, separators=(",", ":"))


def game_condition(game):
    """The recorded condition of one game line: every CONDITION_FIELDS entry,
    with the documented display default for fields the harness did not emit.
    Absent arm fields (a malformed or ancient line) read as MISSING."""
    cond = {}
    for f in CONDITION_ARM_FIELDS:
        v = game.get(f, MISSING)
        cond[f] = MISSING if v is None else v
    for name, default in PROVENANCE_FIELDS:
        if name in NON_BEHAVIORAL_PROVENANCE:
            continue
        v = game.get(name, default)
        cond[name] = default if v is None else v
    cd = pod_models(game)
    if cd:
        cond["models_cd"] = cd
    for f in MATCH_CONDITION_FIELDS:
        if game.get(f):
            cond[f] = game[f]
    return cond


def pod_models(game):
    """A pod line's model seats C and D ({seat: [smart, fast, served_smart, served_fast]} from `players`, then
    reasoning_effort and temperature as seats A and B carry them, each only when the line has it), {} when it has
    none: two pods whose seat C plays another model, or the same at another effort, are two experiments; a line with
    no model seat C or D, or written before the per-seat effort, keeps the condition (and id) it always had."""
    return {str(p.get("seat")).lower(): [p.get(k) for k in ("smart", "fast", "served_smart", "served_fast")]
            + [p[k] for k in ("reasoning_effort", "temperature") if k in p]
            for p in game.get("players") or [] if isinstance(p, dict)
            and str(p.get("seat")).upper() in ("C", "D") and p.get("controller") == "llm"}


def experiment_id(condition):
    return hashlib.sha256(_canon(condition).encode("utf-8")).hexdigest()[:12]


def group_experiments(games, unscored_matches=None):
    """Partition real game records into experiments by recorded condition.

    The partition key is the FULL recorded condition, served_* included, taken
    exactly as each game line observed it. Consequences that are the contract:
      - a game whose endpoint named nothing never joins a game whose endpoint
        named a model, however alike their configured specs are;
      - two games that each resolved only one of smart/fast do not combine
        into a joint condition that neither observed;
      - a same-seed rerun with a different served value is a second
        experiment, never a duplicate of (and never paired with) the first;
      - a pre-provenance line (MISSING) is distinct from a present-but-empty
        ("unknown") one.
    Every member therefore satisfies experiment_id(game_condition(g)) == id.

    Returns (experiments, crashed). Each experiment is a dict:
      id          sha256[:12] of the canonical condition (stable across dirs)
      condition   the full field -> value map, as recorded
      all_games   every record in file order, before dedupe
      games       after (seed, swap) dedupe within THIS experiment, latest kept
      duplicates  [{seed, swap, kept, dropped, conflicting, ...}]
      legacy_fields  condition fields that read MISSING (pre-provenance lines)
      served_identity  {served_field: {value, status}} (served_identity_status)
      identity_status  resolved | unresolved | legacy | not-applicable
    Crashed games (no game line, no seed) carry no condition and are returned
    separately; they are never merged into an experiment or deduped away.
    `unscored_matches` ({file: reason}, match_unscored_reason): the games of a kept match file named there go to the
    experiment's unscored_match_games, not to its games (a match not scored is no per-game result either).
    Sets game["_experiment"] = id on every grouped record."""
    crashed, groups, order = [], {}, []
    for g in games:
        if g.get("_no_game_line"):
            crashed.append(g)
            continue
        cond = game_condition(g)
        key = _canon(cond)
        if key not in groups:
            groups[key] = (cond, [])
            order.append(key)
        groups[key][1].append(g)
    return [_make_experiment(members, cond, unscored_matches or {}) for cond, members in
            (groups[k] for k in order)], crashed


def _make_experiment(members, cond, unscored_matches=None):
    cond = dict(cond)
    eid = experiment_id(cond)
    all_games, kept, latest, duplicates, unscored = [], [], {}, [], []
    # A match is replaced whole: the latest file per match_id holds every game kept of it, so a rerun that ended
    # in two games never keeps the old file's game 3 beside them (files sort by trailing millis: last is latest).
    match_file = {g["match_id"]: g["_file"] for g in members if g.get("match_id") is not None}
    match_kept = {(g["match_id"], g.get("game_no")): g for g in members
                  if g.get("match_id") is not None and g["_file"] == match_file[g["match_id"]]}
    for g in members:
        g["_experiment"] = eid
        all_games.append(g)
        seed = g.get("seed")
        mid = g.get("match_id")
        if mid is not None and g["_file"] != match_file[mid]:
            twin = match_kept.get((mid, g.get("game_no")))
            duplicates.append({
                "seed": seed, "swap": bool(g.get("swap", False)), "match_id": mid, "game_no": g.get("game_no"),
                "kept": match_file[mid], "dropped": g["_file"], "no_twin": twin is None,
                "kept_winner": twin.get("winner") if twin else None, "dropped_winner": g.get("winner"),
                "conflicting": twin is not None and twin.get("winner") != g.get("winner"),
                "same_outcome": twin is not None and (twin.get("winner"), twin.get("turns"))
                == (g.get("winner"), g.get("turns")),
            })
            continue
        if mid is not None and g["_file"] in (unscored_matches or {}):
            unscored.append(g)   # its match is not scored: left out of the per-game table, as an interrupted one's
            continue
        if seed is None:
            kept.append(g)   # unkeyed: keep, never merge
            continue
        # A match holds up to three game lines per seed and seating: each game of it is its own key.
        key = (seed, bool(g.get("swap", False))) + ((g["game_no"],) if g.get("game_no") is not None else ())
        if key in latest:
            old = latest[key]
            same = (old.get("winner") == g.get("winner")
                    and old.get("turns") == g.get("turns"))
            duplicates.append({
                "seed": seed, "swap": key[1],
                "kept": g["_file"], "dropped": old["_file"],
                "kept_winner": g.get("winner"), "dropped_winner": old.get("winner"),
                "conflicting": old.get("winner") != g.get("winner"),
                "same_outcome": same,
            })
            kept.remove(old)
        latest[key] = g
        kept.append(g)
    return {
        "id": eid,
        "condition": cond,
        "all_games": all_games,
        "games": kept,
        "duplicates": duplicates,
        "unscored_match_games": unscored,
        "legacy_fields": sorted(k for k, v in cond.items() if v == MISSING),
        "served_identity": served_identity_status(cond),
        "identity_status": identity_status(cond),
    }


def experiment_labels(experiments):
    """Human labels naming the fields that DIFFER between the experiments of
    one directory (dir-relative; the id is the stable identifier). Values are
    printed exactly as recorded: an experiment whose endpoint named nothing is
    labelled served_smart_a=unknown, never with a substitute."""
    if len(experiments) <= 1:
        return {e["id"]: "(single condition)" for e in experiments}
    differing = []
    for f in CONDITION_FIELDS + ("models_cd",):
        vals = {_canon(e["condition"].get(f, "none")) for e in experiments}
        if len(vals) > 1:
            differing.append(f)
    labels = {}
    for e in experiments:
        labels[e["id"]] = " ".join("%s=%s" % (f, e["condition"].get(f, "none")) for f in differing)
    return labels

# The ai tier only counts fallbacks INSIDE overridden methods; several decision
# points are un-overridden and always run on Forge AI invisibly. ai=0 therefore
# does NOT mean the model drove every decision.
AI_PARTIAL_CAVEAT = (
    "NOTE (ai tier is PARTIAL): the ai counter only sees fallbacks inside "
    "overridden methods. Combat damage order, X announcement, edict sacrifices, "
    "mana tapping and mulligan bottoming are un-overridden and always run on "
    "Forge AI invisibly, emitting no decision line. ai=0 does NOT mean the "
    "model drove every decision."
)


# ---------------------------------------------------------------- parsing

def parse_dir_full(path):
    """Parse all game-*.jsonl files into every row type the harness emits.

    Returns a dict:
      games        deduped game records (crashed synthetic games included)
      decisions    every decision row, in file order, with _file attached
      context_calls / context_tools   memory-tool rows (see PLAYER-HARNESS.md)
      rows_by_file {file: [decision|context_call|context_tool rows in order]}
      experiments  group_experiments() output (post-dedupe games per condition)
      crashed      synthetic invalid games for files with no game line
      warnings     human-readable anomalies

    Every game line becomes a game record (parallel same-millisecond launches
    can interleave two games into one file, so we don't assume one game per
    file). Games are grouped by recorded CONDITION first and only then deduped
    by (seed, swap) WITHIN a condition, keeping the last seen — files sort by
    trailing millis, so "last" is the most recent rerun. A rerun under a
    different profile/model/tool setting therefore never replaces the
    original; it becomes a second experiment. Files with no game line at all
    become synthetic invalid games (crashed before summarizing)."""
    games, decisions, calls, tools, warnings = [], [], [], [], []
    matches, incomplete = [], []
    rows_by_file = {}
    files = sorted(Path(path).glob("game-*.jsonl"))
    if not files:
        warnings.append("no game-*.jsonl files found in %s" % path)
    for fp in files:
        found_game = False
        file_games, file_matches = [], []
        n_bad = 0
        rows = []
        try:
            with open(fp, "r", encoding="utf-8", errors="replace") as f:
                for line in f:
                    line = line.strip()
                    if not line:
                        continue
                    try:
                        rec = json.loads(line)
                    except (json.JSONDecodeError, ValueError):
                        n_bad += 1
                        continue
                    if not isinstance(rec, dict):
                        n_bad += 1
                        continue
                    t = rec.get("t")
                    if t == "decision":
                        rec["_file"] = fp.name
                        decisions.append(rec)
                        rows.append(rec)
                    elif t == "game":
                        rec["_file"] = fp.name
                        games.append(rec)
                        file_games.append(rec)
                        found_game = True
                    elif t == "match":
                        rec["_file"] = fp.name
                        file_matches.append(rec)
                    elif t == "context_call":
                        rec["_file"] = fp.name
                        calls.append(rec)
                        rows.append(rec)
                    elif t == "context_tool":
                        rec["_file"] = fp.name
                        tools.append(rec)
                        rows.append(rec)
        except OSError as e:
            warnings.append("unreadable file %s: %s" % (fp.name, e))
            continue
        rows_by_file[fp.name] = rows
        if file_matches:
            matches.append(dict(file_matches[-1], _games=file_games))
        elif any(g.get("match") for g in file_games):
            # An interrupted match (game lines, no match line): none of its games is scored, as a match or a game.
            for g in file_games:
                g["_experiment"] = experiment_id(game_condition(g))
                games.remove(g)
            incomplete.append({"file": fp.name, "games": file_games, "_experiment": file_games[0]["_experiment"]})
            warnings.append("%s: a match with %d game line(s) and no match line (interrupted) -> not scored; a "
                            "run_batch.py --resume sets it aside and plays it again" % (fp.name, len(file_games)))
        for g in file_games:
            lost = bridge_down_decisions(g, path)
            if not any(f in g for f in BRIDGE_DOWN_FIELDS):
                g["_bridge_down_log"] = lost
            if lost:
                warnings.append("%s: %d decision(s) lost to a dead model bridge -> counted as invalid"
                                % (fp.name, lost))
            ctx = context_limit_decisions(g)
            if ctx:
                warnings.append("%s: %d decision(s) lost to the model's context limit (context-limit) -> counted as "
                                "invalid" % (fp.name, ctx))
            if log_write_failed(g):
                warnings.append("%s: a row of its log failed to write (disk full?) -> counted as invalid" % fp.name)
        if n_bad:
            warnings.append("%s: skipped %d malformed line(s)" % (fp.name, n_bad))
        if not found_game:
            # Crashed game: no summary line was ever written. Count as invalid.
            m = re.match(r"game-(-?\d+)-\d+\.jsonl$", fp.name)
            games.append({"t": "game",
                          "seed": int(m.group(1)) if m else None,
                          "winner": "invalid", "_no_game_line": True,
                          "_file": fp.name})
            warnings.append("%s: no game line -> counted as invalid" % fp.name)

    # A finished match that is not scored (capped, no seat at two wins, a game not fully played): its games are no
    # per-game result either, as an interrupted match's are not (docs/harness/ARCHITECTURE.md, best of three).
    unscored_matches = {}
    for m in matches:
        why = match_unscored_reason(m, path)
        if why:
            unscored_matches[m["_file"]] = why
    experiments, crashed = group_experiments(games, unscored_matches)
    if len(experiments) > 1:
        labels = experiment_labels(experiments)
        warnings.append(
            "%d distinct experiment conditions in this directory; win rates are "
            "reported per experiment and NOT pooled: %s"
            % (len(experiments),
               "; ".join("%s (%d game lines) %s" % (e["id"], len(e["all_games"]),
                                                    labels[e["id"]])
                         for e in experiments)))
    for e in experiments:
        for d in e["duplicates"]:
            msg = ("duplicate game for seed=%s swap=%s%s in experiment %s: keeping %s, "
                   "dropping %s" % (d["seed"], d["swap"], " game %s" % d["game_no"] if d.get("match_id") else "",
                                    e["id"], d["kept"], d["dropped"]))
            if d.get("no_twin"):
                msg += " (no game %s in the rerun: a match is replaced whole)" % d["game_no"]
            elif d["conflicting"]:
                msg += (" — CONFLICTING outcome (%s vs %s); a retry artifact that "
                        "disagrees with the original is reported, not averaged"
                        % (d["dropped_winner"], d["kept_winner"]))
            elif not d["same_outcome"]:
                msg += " (same winner, different length)"
            else:
                msg += " (identical outcome: retry artifact)"
            warnings.append(msg)

    # Deduped list in original file order: crashed games plus every kept game.
    kept_ids = {id(g) for e in experiments for g in e["games"]}
    deduped = [g for g in games if g.get("_no_game_line") or id(g) in kept_ids]
    return {
        "games": deduped,
        "decisions": decisions,
        "context_calls": calls,
        "context_tools": tools,
        "rows_by_file": rows_by_file,
        "experiments": experiments,
        "crashed": crashed,
        "matches": matches,
        "incomplete_matches": incomplete,
        "warnings": warnings,
        "dir": str(path),
    }


def parse_dir(path):
    """Compatibility wrapper: (games, decisions, warnings).

    games is deduped per EXPERIMENT (see parse_dir_full), so a caller that
    keys on (seed, swap) alone may now see two records for one combo when the
    directory mixes conditions; each carries `_experiment`."""
    p = parse_dir_full(path)
    return p["games"], p["decisions"], p["warnings"]


def arm_label(game, identity):
    """Stable label for a deck-identity's configuration ('a' or 'b').
    Identity-keyed: describes the raw CONTROLLER_x/SMART_x config, never a
    seat. Model names only matter for llm controllers."""
    ctrl = game.get("controller_%s" % identity) or "unknown"
    if ctrl == "llm":
        smart = game.get("smart_%s" % identity) or "?"
        fast = game.get("fast_%s" % identity)
        return "llm[%s]" % smart if not fast else "llm[%s/%s]" % (smart, fast)
    return ctrl


# ------------------------------------------------------------- statistics

def wilson_ci(wins, n, z=1.96):
    """Wilson score interval for a binomial proportion. Returns (lo, hi).
    n=0 gives the maximally uninformative (0, 1)."""
    if n <= 0:
        return (0.0, 1.0)
    p = wins / n
    z2 = z * z
    denom = 1.0 + z2 / n
    center = (p + z2 / (2.0 * n)) / denom
    half = z * math.sqrt(p * (1.0 - p) / n + z2 / (4.0 * n * n)) / denom
    return (max(0.0, center - half), min(1.0, center + half))


def paired_bootstrap(pair_outcomes, resamples=DEFAULT_RESAMPLES, rng=None):
    """Bootstrap CI on the win-rate DELTA (focal arm minus opponent) for a
    paired-mirror design.

    pair_outcomes: list of (x1, x2) per seed — x1 = focal arm won the
    unswapped game, x2 = focal arm won the swapped game (both 0/1, both
    games decisive).

    The resampling unit is the SEED (the pair), not the individual game:
    the two games of a seed share deck shuffles and seat assignment, so
    they are correlated and must travel together in each resample —
    resampling single games would understate the variance the pairing
    removed. With two arms and draws excluded, opponent rate = 1 - p, so
    delta = 2p - 1.

    Returns (delta_point, lo, hi).
    """
    if not pair_outcomes:
        return (0.0, -1.0, 1.0)
    if rng is None:
        rng = random.Random(DEFAULT_BOOTSTRAP_SEED)
    k = len(pair_outcomes)
    point_p = sum(x1 + x2 for x1, x2 in pair_outcomes) / (2.0 * k)
    deltas = []
    for _ in range(resamples):
        wins = 0
        for _ in range(k):
            x1, x2 = pair_outcomes[rng.randrange(k)]
            wins += x1 + x2
        deltas.append(2.0 * (wins / (2.0 * k)) - 1.0)
    deltas.sort()
    lo = deltas[int(0.025 * resamples)]
    hi = deltas[min(resamples - 1, int(0.975 * resamples))]
    return (2.0 * point_p - 1.0, lo, hi)


def p90(values):
    """Nearest-rank 90th percentile."""
    if not values:
        return None
    vs = sorted(values)
    return vs[max(0, math.ceil(0.9 * len(vs)) - 1)]


# ------------------------------------------------------------- summaries

def summarize_games(games):
    counts = Counter()
    for g in games:
        if bridge_down_decisions(g):
            counts["bridge_down"] += 1  # invalid: a decision was the bridge's fallback, not the model's
        if context_limit_decisions(g):
            counts["context_limit"] += 1  # invalid the same way, under its own reason: the model's context window
        if log_write_failed(g):
            counts["log_write_failed"] += 1  # invalid: its log may be cut (issue #427)
        if is_pod(g):
            counts["pod"] += 1      # a placement: neither decisive nor invalid as A versus B (is_pod); the three
            continue                # counts above still name its dead bridge, context limit or cut log
        w = scored_winner(g)
        if w in ("A", "B"):
            counts["decisive"] += 1
            # Seat-bias diagnostic. winner is identity-keyed, so seat 1
            # (first player) won iff identity A won an unswapped game or
            # identity B won a swapped game (swap:true = B sat in seat 1).
            swap = bool(g.get("swap", False))
            if (w == "A") != swap:
                counts["seat1_wins"] += 1
        elif w == "draw":
            counts["draw"] += 1
        else:
            counts["invalid"] += 1  # includes crashed / missing winner
            if g.get("_no_game_line"):
                counts["no_game_line"] += 1
    counts["total"] = len(games)
    return dict(counts)


def place_crashes(games, crashed, log_dir=None):
    """(charged, unplaced): the files with no game line that are started games, and those that may be, by the decision
    table in docs/eval/SCORING.md, "Started games". A file is skipped silently only where the directory proves it an
    earlier attempt; every other file not charged is unplaced (the strict score may then be an upper bound).

    A started game is one launch of a (seed, seat order). A file's order is known when a run_batch.py log of its seed
    (game_log, in log_dir) names it. The experiment has two orders when a game line or a named file is swapped, else
    one, which is then not proven. The caller passes only crashes whose condition is known (a directory of one
    experiment). `games` are the condition's game lines; a charged record is a copy with `swap` set to its order, or
    None when no log names it."""
    played = {}
    line_files = set()
    for g in games:
        played.setdefault(g.get("seed"), set()).add(bool(g.get("swap", False)))
        line_files.add(g.get("_file"))
    names, logged = {}, set()                   # file -> the order whose log names it; seeds a log names a line of
    if log_dir is not None:
        for seed in {c.get("seed") for c in crashed} - {None}:
            for swap in (False, True):
                name = log_game_file(game_log(log_dir, seed, swap))
                if name in line_files:
                    logged.add(seed)
                elif name:
                    names[name] = swap
    orders = 2 if any(True in o for o in played.values()) or any(names.get(c.get("_file")) for c in crashed) else 1

    charged, unplaced, named, unnamed = [], [], {}, {}
    for c in sorted(crashed, key=lambda c: c.get("_file") in names, reverse=True):   # named files first
        seed = c.get("seed")
        if seed is None:
            unplaced.append(c)                      # no slot to charge, and not proven an earlier attempt
            continue
        order = names.get(c.get("_file"))
        lines = played.get(seed, set())
        if order is not None:
            if order in lines:
                continue                            # its slot's replay holds the line: an earlier attempt
            named.setdefault(seed, set()).add(order)
        else:
            known = named.get(seed, set())
            if lines:
                if len(lines | known) < orders or (orders == 1 and seed not in logged):
                    unplaced.append(c)              # it may be the crash of an order nothing shows
                continue                            # else every order is accounted for, and proven so
            if len(known) + unnamed.get(seed, 0) >= orders:
                if orders == 1:
                    unplaced.append(c)              # the one order is a guess; it may be the other's crash
                continue                            # both orders already charged
            unnamed[seed] = unnamed.get(seed, 0) + 1
        charged.append(dict(c, swap=order))
    return charged, unplaced


def charged_crashes(games, crashed, log_dir=None):
    """The started games that files with no game line add (place_crashes)."""
    return place_crashes(games, crashed, log_dir)[0]


def own_crashes(parsed):
    """The directory's files with no game line whose condition is known: all of them when it holds one experiment,
    none otherwise."""
    return parsed["crashed"] if len(parsed["experiments"]) == 1 else []


def summarize_arms(games, crashed=(), log_dir=None):
    """Unpaired per-arm win rates over decisive games only.

    Identity-keyed: winner "A" is identity A's win and controller_a/smart_a
    are identity A's config, so attribution never flips on swap.

    `crashed`: files with no game line whose condition is this one (callers pass them only for a directory that holds
    one experiment). Those charged_crashes keeps are started games that score 0 in the strict score of the arms that
    played here, once per identity as a played game is (docs/eval/SCORING.md, "Started games")."""
    arms = defaultdict(lambda: {"wins": 0, "games": 0, "started": 0, "draws": 0, "crashed": 0, "conceded": 0,
                                "unscorable": 0, "capped": 0, "no_winner": 0})
    pairs = set()
    for g in games:
        if is_pod(g):
            continue                # a placement, in no A-versus-B count (is_pod; summarize_paired counts it)
        w = g.get("winner")
        la, lb = arm_label(g, "a"), arm_label(g, "b")
        if unscorable(g):
            # not fully played by the model: in no count, the strict score's too; counted apart (audit 11 item 7)
            for label in {la, lb}:
                arms[label]["unscorable"] += 1
            continue
        if w not in ("A", "B", "draw"):
            for label in {la, lb}:
                arms[label]["capped" if g.get("capped") else "no_winner"] += 1
        pairs.add((la, lb))
        # Every started game, for the strict score: a game that ended in a draw or never finished (the
        # wall-clock cap, a crash) is not dropped there, so stalling a lost game into the cap cannot
        # erase the loss.
        arms[la]["started"] += 1
        arms[lb]["started"] += 1
        # A concession is scored by `winner` like any loss; the count says how often the arm conceded.
        arms[la]["conceded"] += 1 if g.get("conceded_a") else 0
        arms[lb]["conceded"] += 1 if g.get("conceded_b") else 0
        if w == "draw":
            arms[la]["draws"] += 1
            arms[lb]["draws"] += 1
        if w not in ("A", "B"):
            continue
        arms[la]["games"] += 1
        arms[lb]["games"] += 1
        arms[la if w == "A" else lb]["wins"] += 1
    charged = charged_crashes(games, crashed, log_dir)
    if len(pairs) == 1 and charged:
        (la, lb), = pairs
        for label in (la, lb):              # once per identity: both when the two share a label, as a played game
            arms[label]["started"] += len(charged)
            arms[label]["crashed"] += len(charged)
    out = {}
    for label, d in sorted(arms.items()):
        if not d["games"]:
            continue                        # an arm with no decisive game is not listed (as before)
        lo, hi = wilson_ci(d["wins"], d["games"])
        out[label] = {"wins": d["wins"], "games": d["games"],
                      "win_rate": d["wins"] / d["games"] if d["games"] else None,
                      "wilson95": [lo, hi],
                      "started": d["started"], "draws": d["draws"], "crashed": d["crashed"],
                      "conceded": d["conceded"],
                      # The games this win rate leaves out, by reason (audit 11 item 7); unscorable ones are in no count.
                      "left_out": {"unscorable": d["unscorable"], "draw": d["draws"], "capped": d["capped"],
                                   "no_winner": d["no_winner"], "crashed": d["crashed"]},
                      # Strict score: wins + half the draws over every started game (an unfinished
                      # game scores 0). Equal to win_rate when every game finished decisively.
                      "strict_score": (d["wins"] + 0.5 * d["draws"]) / d["started"] if d["started"] else None}
    return out


def summarize_paired(games, resamples, bootstrap_seed):
    """Pair games by seed (swap=False vs swap=True), a match's by seed and game number. Focal arm = identity A.

    Identity-keyed contract: winner "A" means identity A won in BOTH swap
    variants (the Java side maps by player name), so no flip on swap —
    swap only tells us which seat identity A occupied, which the paired
    delta deliberately averages out."""
    by_seed = defaultdict(dict)
    dup = 0
    pods = sum(1 for g in games if is_pod(g))
    for g in games:
        if is_pod(g):
            continue                # a placement, never a pair (is_pod)
        seed = g.get("seed")
        if seed is None:
            continue
        key = bool(g.get("swap", False))
        # A match game pairs with the same game number of the other seating's match (game 1 with game 1, ...); a
        # single game has no game_no and pairs by seed as it always did.
        if g.get("game_no") is not None:
            seed = (seed, g["game_no"])
        if key in by_seed[seed]:
            dup += 1  # rerun of same combo: keep the later file (sorted order)
        by_seed[seed][key] = g

    focal = None
    outcomes = []   # (x1, x2) per usable seed
    tallies = Counter()
    reasons = Counter({"capped": 0, "unscorable": 0, "draw": 0, "no_winner": 0})
    n_pairs = n_excluded_nondecisive = n_excluded_mismatch = 0
    for seed in sorted(by_seed):
        pair = by_seed[seed]
        if False not in pair or True not in pair:
            continue
        n_pairs += 1
        g1, g2 = pair[False], pair[True]
        if focal is None:
            focal = arm_label(g1, "a")
        # Identity A's config must be the same in both variants (the fields
        # are raw config, never post-swap). Drop pairs from a different mix.
        if arm_label(g1, "a") != focal or arm_label(g2, "a") != focal:
            n_excluded_mismatch += 1
            continue
        w1, w2 = scored_winner(g1), scored_winner(g2)
        if w1 not in ("A", "B") or w2 not in ("A", "B"):
            n_excluded_nondecisive += 1
            for gx, wx in ((g1, w1), (g2, w2)):
                if wx not in ("A", "B"):
                    reasons["unscorable" if unscorable(gx) else "draw" if wx == "draw"
                            else "capped" if gx.get("capped") else "no_winner"] += 1
            continue
        # winner is identity-keyed: "A" = focal won, in either swap variant.
        x1 = 1 if w1 == "A" else 0
        x2 = 1 if w2 == "A" else 0
        outcomes.append((x1, x2))
        tallies["WW" if x1 + x2 == 2 else "LL" if x1 + x2 == 0 else "split"] += 1

    one_order = sum(1 for pair in by_seed.values() if len(pair) < 2)
    # The pod games no A-versus-B rate of this result counts (is_pod): a key only when there are any.
    pod_key = {"pod_games_left_out": pods} if pods else {}
    if not outcomes:
        return dict({"n_pairs_complete": n_pairs, "n_pairs_used": 0,
                     "note": "no seed has both swap variants decisive",
                     "n_pairs_excluded_nondecisive": n_excluded_nondecisive,
                     "excluded_nondecisive_reasons": dict(reasons), "n_seeds_one_order": one_order}, **pod_key)

    rng = random.Random(bootstrap_seed)
    delta, lo, hi = paired_bootstrap(outcomes, resamples, rng)
    k = len(outcomes)
    focal_wins = sum(x1 + x2 for x1, x2 in outcomes)
    # Opponent label: identity B's config in any game whose identity A is focal.
    opponent = None
    for seed in sorted(by_seed):
        g = by_seed[seed].get(False)
        if g is not None and arm_label(g, "a") == focal:
            opponent = arm_label(g, "b")
            break
    result = {
        "focal_arm": focal,
        "opponent_arm": opponent,
        "n_pairs_complete": n_pairs,
        "n_pairs_used": k,
        "n_pairs_excluded_nondecisive": n_excluded_nondecisive,
        "n_pairs_excluded_config_mismatch": n_excluded_mismatch,
        # The non-decisive games in the excluded pairs, by reason, and the seeds with one seat order (audit 11 item 7).
        "excluded_nondecisive_reasons": dict(reasons),
        "n_seeds_one_order": one_order,
        "duplicate_combos": dup,
        "per_seed": {"focal_swept": tallies["WW"], "split": tallies["split"],
                     "focal_lost_both": tallies["LL"]},
        "focal_wins": focal_wins,
        "focal_win_rate": focal_wins / (2.0 * k),
        "delta": delta,
        "delta_ci95": [lo, hi],
        "resamples": resamples,
        "bootstrap_seed": bootstrap_seed,
    }
    result.update(pod_key)
    return result


def summarize_decisions(decisions):
    tiers = defaultdict(lambda: {"n": 0, "latencies": [], "fallbacks": 0})
    types = Counter()
    for d in decisions:
        tier = d.get("tier") or "unknown"
        t = tiers[tier]
        t["n"] += 1
        lat = d.get("latency_ms")
        if isinstance(lat, (int, float)):
            t["latencies"].append(lat)
        if d.get("fallback"):
            t["fallbacks"] += 1
        types[d.get("type") or "unknown"] += 1
    tier_out = {}
    for tier, t in sorted(tiers.items()):
        lats = t["latencies"]
        tier_out[tier] = {
            "calls": t["n"],
            "mean_latency_ms": sum(lats) / len(lats) if lats else None,
            "p90_latency_ms": p90(lats),
            "fallback_rate": t["fallbacks"] / t["n"] if t["n"] else None,
            "fallbacks": t["fallbacks"],
        }
    return {"total": len(decisions), "by_tier": tier_out,
            "by_type": dict(types.most_common())}


def summarize_provenance(games):
    """Collect the self-describing provenance fields across real game lines.

    A field with more than one distinct value across the directory means the
    batch mixes runs that are not comparable (different engine, decklist,
    discipline, budgets, ...): we flag that as MIXED-PROVENANCE. Legacy game
    lines without the fields fall back to the documented default, so an old
    dir reports 'unknown' rather than crashing."""
    real = [g for g in games if not g.get("_no_game_line")]
    fields = {}
    mixed_fields = []
    for name, default in PROVENANCE_FIELDS:
        distinct, seen = [], set()
        for g in real:
            v = g.get(name, default)
            if v is None:
                v = default
            key = repr(v)
            if key not in seen:
                seen.add(key)
                distinct.append(v)
        fields[name] = distinct
        if len(distinct) > 1:
            mixed_fields.append(name)
    return {
        "n_games": len(real),
        "mixed": bool(mixed_fields),
        "mixed_fields": mixed_fields,
        "fields": fields,
    }


# Lanes whose spec names no provider model id, so a served id is never compared with it (served_differs_from_asked):
# claude-cli: asks the Claude Code CLI for an alias ("opus") and stamps the id its reply's modelUsage names, which
# never equals or starts with the alias; replay: and script: name a recording or a file, not a model (neither bridge
# stamps a served model). jev: (DecisionsBridge) and openrouter: (fake model included) ask a provider id and stamp the
# reply's `model`, so they are compared.
SERVED_COMPARE_EXEMPT_LANES = ("claude-cli:", "replay:", "script:")


def served_differs(asked, served):
    """True when a resolved served id neither equals the asked id (its lane prefix, the text up to the first colon,
    removed, and an OpenRouter variant suffix such as ":free" after the vendor/name) nor is that id followed by a
    dated snapshot's "-<digit>..." (so asking a shorter id never hides a longer model's name). Letter case is not a
    difference. False for an exempt lane, an unresolved served id, an empty asked id or a spec that is not text."""
    if not isinstance(asked, str) or not isinstance(served, str) or not _is_resolved(served) \
            or asked.startswith(SERVED_COMPARE_EXEMPT_LANES):
        return False
    ident = asked.split(":", 1)[1] if ":" in asked else asked
    if "/" in ident and ":" in ident.rsplit("/", 1)[1]:
        ident = ident.rsplit(":", 1)[0]
    ident, got = ident.strip().casefold(), served.strip().casefold()
    if not ident or got == ident:
        return False
    rest = got[len(ident):] if got.startswith(ident) else ""
    return not (len(rest) > 1 and rest[0] == "-" and rest[1].isdigit())


def summarize_model_identity(games, prov):
    """Can this directory's numbers be attributed to a specific model?

    Three states, and the difference between the last two is the whole point:

      legacy         the identity fields are absent -> the run predates them.
                     Unattributable, but not a harness failure: nothing was
                     asked of it. Reported, never gated.
      unattributable the fields are present and still name nothing ("unknown"),
                     e.g. an alias spec against a server that reports no model.
                     A cited run in this state FAILS -- it is exactly the
                     stage1-vs-stage2 situation, where two different adapters
                     produced two artifacts no one can tell apart afterwards.
      attributable   every llm identity resolves to a served model name.

    Only llm-controlled identities are checked: a floor/random/ai seat has no
    model to name, so demanding one would fail every baseline arm."""
    real = [g for g in games if not g.get("_no_game_line")]
    f = prov["fields"]

    def one(field):
        vals = f.get(field, [])
        return vals[0] if len(vals) == 1 else None

    llm_identities = sorted({ident for g in real for ident in ("a", "b")
                             if g.get("controller_%s" % ident) == "llm"} | {s for g in real for s in pod_models(g)})

    # Configured specs live on the game line but are not provenance fields (they
    # are part of the arm label), so read them off the records directly; a pod's
    # seats C and D off its `players` entry (smart_c is that entry's "smart").
    def value(g, field):
        tier, ident = field.rsplit("_", 1)
        if ident in ("c", "d"):
            seat = [p for p in g.get("players") or [] if isinstance(p, dict) and str(p.get("seat")).lower() == ident]
            v = seat[0].get(tier, MISSING) if seat else MISSING
            return MISSING if v is None else v
        return g.get(field, MISSING)

    def distinct(field):
        out, seen = [], set()
        for g in real:
            v = value(g, field)
            if repr(v) not in seen:
                seen.add(repr(v))
                out.append(v)
        return out

    configured = {"%s_%s" % (tier, ident): distinct("%s_%s" % (tier, ident))
                  for ident in llm_identities for tier in ("smart", "fast")}

    # Judged per game and per seat: a field counts as unresolved or legacy only
    # in a game where THAT seat was llm-controlled. A floor/random/ai seat's
    # "unknown" is not-applicable and never names the directory unresolved.
    unresolved, legacy_fields = [], []
    for g in real:
        for field, x in served_identity_status(game_condition(g)).items():
            if x["status"] == SERVED_MISSING:
                legacy_fields.append(field)
            elif x["status"] == SERVED_UNRESOLVED:
                unresolved.append(field)

    ckpt = f.get("checkpoint_sha", [])
    ckpt_legacy = any(v == MISSING for v in ckpt)

    legacy = bool(legacy_fields) or (not llm_identities and ckpt_legacy)
    # A run with no llm arm has nothing to attribute -> vacuous, like the
    # fallback gate. Never fail it.
    vacuous = not llm_identities
    attributable = bool(llm_identities) and not unresolved and not legacy_fields
    discipline = one("discipline")
    disciplines = f.get("discipline", [])

    # The gate is decided per GAME, not per directory: a game stamped cited
    # whose own llm seats name nothing is ineligible, whatever the games next
    # to it are stamped, and whatever their endpoints happened to name. A
    # pre-provenance game (fields absent) is excused because nothing was asked
    # of it; a game that HAS the fields and left them empty is not.
    # A NOTE, never a failure: a provider may answer with an alias or a dated snapshot name, and three pairs on
    # record are too few to gate on. Per (seat, tier, asked, served), the games in which that llm seat was served a
    # model other than the one it asked for (served_differs).
    differs = Counter()
    for g in real:
        seats = [i for i in ("a", "b") if g.get("controller_%s" % i) == "llm"] + sorted(pod_models(g))
        for ident in seats:
            for tier in ("smart", "fast"):
                asked, served = value(g, "%s_%s" % (tier, ident)), value(g, "served_%s_%s" % (tier, ident))
                if served_differs(asked, served):
                    differs[(ident, tier, asked, served)] += 1
    differs_key = {"served_differs_from_asked": [
        {"seat": i, "tier": t, "asked": a, "served": v, "games": n}
        for (i, t, a, v), n in sorted(differs.items())]} if differs else {}

    # A NOTE, never a failure: served_* is a seat's LAST served model, so the game line adds every id a seat and tier
    # was served when it saw more than one in that game (served_seen_smart_a; served_seen_smart in a pod's C or D
    # entry). A provider may alternate between an alias and its dated snapshot name, which is no model change.
    changed = Counter()
    for g in real:
        for ident in ("a", "b", "c", "d"):
            for tier in ("smart", "fast"):
                if ident in ("a", "b"):
                    ids = g.get("served_seen_%s_%s" % (tier, ident))
                else:
                    seat = [p for p in g.get("players") or [] if isinstance(p, dict)
                            and str(p.get("seat")).lower() == ident]
                    ids = seat[0].get("served_seen_" + tier) if seat else None
                if isinstance(ids, list) and len(ids) > 1:
                    changed[(ident, tier, tuple(str(x) for x in ids))] += 1
    changed_key = {"served_changed_within_game": [
        {"seat": i, "tier": t, "ids": list(ids), "games": n}
        for (i, t, ids), n in sorted(changed.items())]} if changed else {}

    unresolved_cited = []
    for g in real:
        if g.get("discipline") != "cited":
            continue
        status = served_identity_status(game_condition(g))
        if any(x["status"] == SERVED_UNRESOLVED for x in status.values()):
            unresolved_cited.append(g.get("_file"))

    return dict({
        "llm_identities": llm_identities,
        "vacuous": vacuous,
        "legacy": legacy,
        "legacy_fields": sorted(set(legacy_fields)),
        "unresolved_fields": sorted(set(unresolved)),
        "attributable": attributable,
        "discipline": discipline,
        "disciplines": disciplines,
        "unresolved_cited_games": len(unresolved_cited),
        "configured": configured,
        "served": dict({k: f.get(k, []) for k in
                        ("served_smart_a", "served_smart_b", "served_fast_a", "served_fast_b")},
                       **{"served_%s_%s" % (t, i): distinct("served_%s_%s" % (t, i))
                          for i in llm_identities if i in ("c", "d") for t in ("smart", "fast")}),
        "checkpoint_sha": ckpt,
        "base_url": f.get("openrouter_base_url", []),
        "model_cfg_sha": f.get("model_cfg_sha", []),
        "temperature": {k: f.get(k, []) for k in ("temperature_a", "temperature_b")},
        "seed_bank": f.get("seed_bank", []),
        # Cited numbers must be attributable; exploratory ones only warn. A game
        # that predates the fields is excused either way -- see MISSING.
        "failed": bool(unresolved_cited),
    }, **differs_key, **changed_key)


def _llm_seat_names(g):
    """The names (None when the line has none) of a game line's model seats: A and B from controller_x/deck_x, then
    a pod's seats C and D from its `players` list (MultiSeat.gameLineFields), which a decision's `seat` matches."""
    names = [g.get("deck_%s" % ident) for ident in ("a", "b") if g.get("controller_%s" % ident) == "llm"]
    names += [p.get("name") for p in g.get("players") or [] if isinstance(p, dict)
              and str(p.get("seat")).upper() in ("C", "D") and p.get("controller") == "llm"]
    return names


def summarize_fallback_gate(games, decisions, max_rate, max_harness_rate=DEFAULT_MAX_HARNESS_DECIDED_RATE):
    """Fallback gate over decisions of LLM-controlled identities only.

    Decisions are attributed by seat: a decision's `seat` is the player/deck
    NAME, which we map to an identity via the game line's deck_a/deck_b names
    and then to controller_a/controller_b (a pod's seats C and D by their
    `players` entry's name and controller). Only decisions whose identity has
    controller == 'llm' count. A decision is a fallback if its tier is auto or
    ai, or if it is smart/fast with a non-null fallback reason.

    rate = fallbacks / all-decisions-of-llm-identities. If any llm arm exists
    and the rate exceeds the ceiling, the gate FAILS (caller exits 2). With no
    llm arm the gate is vacuous (never fails)."""
    # A name that is llm in any game is treated as llm (identity-keyed config
    # is stable within a batch; mixed config is surfaced by provenance).
    # Over the scored games only: a dead-bridge game's fallbacks are the bridge's, and it is in no score (#369).
    dead = {g.get("_file") for g in games if unscorable(g)} - {None}
    games = [g for g in games if not unscorable(g)]
    decisions = [d for d in decisions if d.get("_file") not in dead]
    llm_names = set()
    any_llm_arm = False
    for g in games:
        for name in _llm_seat_names(g):
            any_llm_arm = True
            if name is not None:
                llm_names.add(name)

    denom = numer = harness = chose = repeats = 0
    acting_turns, harness_turns = set(), set()
    matched = set()
    for d in decisions:
        seat = d.get("seat")
        if seat not in llm_names:
            continue
        matched.add(seat)
        if repeated(d):         # the seat's own `repeat` carried out: neither a fallback nor a fresh choice
            repeats += 1
            continue
        denom += 1
        tier = d.get("tier")
        if tier in ("auto", "ai"):
            numer += 1
        elif tier in ("smart", "fast") and d.get("fallback") is not None:
            numer += 1
        turn = (d.get("_file"), seat, d.get("turn"))
        if harness_decided(d):
            harness += 1
            chose += 1
            harness_turns.add(turn)
        elif not passed(d):
            chose += 1
        if acted(d):
            acting_turns.add(turn)
    rate = (numer / denom) if denom else None
    # An LLM arm with games and no decision matched to it (a seat-name mismatch, a missing decisions file) is no
    # evidence the seat decided anything: a failure with its own reason, never a pass (audit 16).
    without = sorted(llm_names - matched) + (["(llm arm with no deck name)"] if any_llm_arm and not llm_names else [])
    # Per game, not only per name over the directory (review of fix/leftovers, item 7): one game of N with no
    # decisions file passed while the name matched elsewhere. Each LLM game needs a matched decision of its own; a
    # game that ended before any turn (turns 0) had no ask to answer. A capped game is named separately.
    seen = {(d.get("_file"), d.get("seat")) for d in decisions}
    bare, bare_capped = [], []
    for g in games:
        if g.get("turns") == 0:
            continue
        for name in _llm_seat_names(g):
            if name is not None and (g.get("_file"), name) not in seen:
                (bare_capped if g.get("capped") else bare).append("%s (%s)" % (g.get("_file"), name))
    bare, bare_capped = sorted(bare), sorted(bare_capped)
    reason = None
    if without:
        reason = "no decisions matched this arm: " + ", ".join(without)
    elif bare or bare_capped:
        reason = "no decisions matched in %d LLM game(s): %s" % (
            len(bare) + len(bare_capped), ", ".join(bare + ["capped: " + x for x in bare_capped]))
    elif any_llm_arm and rate is not None and rate > max_rate:
        reason = "fallback rate above the ceiling"
    failed = bool(any_llm_arm and reason)
    hrate = (harness / chose) if chose else None
    lost_acting = sorted("%s %s turn %s" % t for t in harness_turns & acting_turns
                         if all(x is not None for x in t))
    hfailed = bool(any_llm_arm and ((hrate is not None and hrate > max_harness_rate) or lost_acting))
    return {
        "max_fallback_rate": max_rate,
        "any_llm_arm": any_llm_arm,
        "vacuous": not any_llm_arm,
        "llm_identities": sorted(llm_names),
        "n_llm_decisions": denom,
        "n_fallback": numer,
        "n_repeat_rows": repeats,
        "fallback_rate": rate,
        "failed": failed,
        "failure_reason": reason,
        "arms_without_decisions": without,
        "games_without_decisions": bare,
        "capped_games_without_decisions": bare_capped,
        "max_harness_decided_rate": max_harness_rate,
        "n_harness_decided": harness,
        "n_choosing_decisions": chose,
        "harness_decided_rate": hrate,
        "harness_decided_in_acting_turns": lost_acting,
        "harness_failed": hfailed,
    }


def repeated(d):
    """A row a seat's `repeat: N` carried out (design full-play #3; review C1): an iteration's play or a sub-ask
    answered as the seat answered it in the previous iteration. Tier auto with a fallback such as
    "play(repeat 2/5)", but the seat's own choice: never a fallback (match_review.py reads it the same way).
    Only the repeat's own fallback text counts: a row in a repeat whose hook still fell back (for example
    "target(unparsed)->first") keeps that fallback and is one (final review, 2026-12-19)."""
    return d.get("tier") == "auto" and bool(d.get("repeat")) and bool(REPEAT_FALLBACK.search(d.get("fallback") or ""))


# The fallback text the harness writes on a row a repeat answered: "<type>(repeat i/N)" (LlmSpikeGui.evalDec).
REPEAT_FALLBACK = re.compile(r"\(repeat \d+/\d+\)$")


def passed(d):
    """A play window the seat passed: the play menu does not list PASS, so its choice is -1."""
    return d.get("type") == "play" and isinstance(d.get("choice"), int) and d["choice"] < 0


def acted(d):
    """A play decision that cast, activated or played something (the option chosen)."""
    opts, ch = d.get("options") or [], d.get("choice")
    if d.get("type") != "play" or not isinstance(ch, int) or not 0 <= ch < len(opts):
        return False
    return str(opts[ch]).split(" ", 1)[0] in ("CAST", "ACTIVATE", "PLAY")


def harness_decided(d):
    """True when the harness, not the model, made a choice the model could have made."""
    import match_review, proposal_audit     # lazy: aggregate stays importable on its own
    tier = d.get("tier")
    if tier == "ai":
        return True
    if tier == "auto":
        return match_review.classify_auto(d) in ("TAKEN", "LOST")
    # A propose decision whose four tries were all refused is the model's error (proposal_audit.lost_to_refusals).
    return (tier in ("smart", "fast") and bool(match_review.LOST.search(str(d.get("fallback") or "")))
            and not proposal_audit.lost_to_refusals(d))


# ------------------------------------------------------- tool accounting
#
# Memory-tool games (MEMORY_TOOLS=1) emit, per model round, a `context_call`
# row {seat, turn, call, tier, elapsed_ms, prompt_tokens, completion_tokens,
# prompt, raw_reply} and, per tool request, a `context_tool` row {seat, turn,
# call, request, result}. These rows are SUPPLEMENTARY to decision rows: the
# decision row's prompt_tokens/completion_tokens are the LAST attempt's, i.e.
# the same numbers as the final context_call row of that decision, so summing
# both double counts. Token fields describe the last transport attempt only;
# failed bridge attempts (decision-row `attempts` beyond the recorded rounds)
# have no token record at all. Everything here is therefore "reported", never
# "billed".

TOOL_DENIED_PREFIX = ("ERROR: tool budget exhausted", "ERROR: no lookups left")   # the old and the new wording (T10)
TOOL_ERROR_PREFIX = "ERROR:"
TOOL_ACCOUNTING_CAVEAT = (
    "Token counts are what the backend reported for the LAST transport attempt "
    "of each round; retried attempts, truncation retries and rounds that report "
    "no usage are not costed. Decision-row tokens overlap the final context_call "
    "row of the same decision and are counted only for decisions with no "
    "context_call rows. These are reported counts, not billing.")


def _tok(v):
    """A usable token count, or None. The Java side writes -1 into context_call
    rows and null into decision rows when the backend reported nothing."""
    return v if isinstance(v, int) and not isinstance(v, bool) and v >= 0 else None


def classify_tool_result(result):
    if not isinstance(result, str):
        return "unknown"
    if result.startswith(TOOL_DENIED_PREFIX):
        return "denied"
    if result.startswith(TOOL_ERROR_PREFIX):
        return "error"
    return "ok"


def tool_command(request):
    """'MEMORY SEARCH 0 x' -> 'SEARCH'; anything else -> 'other'."""
    if not isinstance(request, str):
        return "other"
    parts = request.strip().split(None, 2)
    if len(parts) >= 2 and parts[0] == "MEMORY" and parts[1] in ("SEARCH", "READ", "NOTE"):
        return parts[1]
    return "other"


def attach_context_calls(rows):
    """Attribute context_call rows to the decision row that follows them for
    the same seat, in file order (the Java side writes every round's row
    before the decision row). Returns (attached, unattached) where attached is
    {id(decision): [call rows]} and unattached lists rounds that no decision
    row ever claimed (crash before the decision was recorded)."""
    pending = defaultdict(list)
    attached = {}
    for r in rows:
        t = r.get("t")
        seat = r.get("seat")
        if t == "context_call":
            pending[seat].append(r)
        elif t == "decision":
            if pending[seat]:
                attached[id(r)] = pending.pop(seat)
    unattached = [r for lst in pending.values() for r in lst]
    return attached, unattached


def _seat_identity(games):
    """seat name -> (identity letter, controller) from the game lines: A and B from deck_x/controller_x, a pod's
    seats C and D from their `players` entry's name and controller."""
    out = {}
    for g in games:
        if g.get("_no_game_line"):
            continue
        seats = [(ident, g.get("deck_%s" % ident), g.get("controller_%s" % ident)) for ident in ("a", "b")]
        seats += [(str(p.get("seat")).lower(), p.get("name"), p.get("controller")) for p in g.get("players") or []
                  if isinstance(p, dict) and str(p.get("seat")).upper() in ("C", "D")]
        for ident, name, ctrl in seats:
            if name is None:
                continue
            ctrl = ctrl or "unknown"
            prev = out.get(name)
            if prev and prev != (ident, ctrl):
                out[name] = (prev[0] if prev[0] == ident else "mixed",
                             prev[1] if prev[1] == ctrl else "mixed")
            else:
                out[name] = (ident, ctrl)
    return out


def summarize_tool_accounting(games, rows_by_file):
    """Per-seat model-round, tool and token accounting over the files of the
    given games (see the module comment above for what is and is not costed)."""
    files = []
    seen = set()
    for g in games:
        fn = g.get("_file")
        if fn is not None and fn not in seen and fn in rows_by_file:
            seen.add(fn)
            files.append(fn)
    n_games_per_file = Counter(g.get("_file") for g in games if not g.get("_no_game_line"))
    ident = _seat_identity(games)
    memory_games = sum(1 for g in games if g.get("memory_tools") is True)
    versions = set()

    seats = {}

    def seat_entry(seat):
        if seat not in seats:
            seats[seat] = {
                "files": set(),
                "rounds": 0, "rounds_by_tier": Counter(), "rounds_without_reply": 0,
                "rounds_unattached": 0,
                "elapsed": [],
                "tool_requests": 0, "tool_ok": 0, "tool_errors": 0, "tool_denied": 0,
                "tool_unknown": 0, "tool_by_command": Counter(),
                "tools_per_file": Counter(),
                "ctx_prompt": 0, "ctx_completion": 0, "ctx_known": 0, "ctx_unknown": 0,
                "dec_total": 0, "dec_with_model": 0, "dec_prompt": 0, "dec_completion": 0,
                "dec_known": 0, "dec_unknown": 0, "dec_overlap_skipped": 0,
                "attempts_sum": 0, "attempts_unrecorded": 0, "dec_with_retries": 0,
                "dec_legacy_no_attempts": 0,
            }
        return seats[seat]

    ambiguous_files = 0
    for fn in files:
        rows = rows_by_file.get(fn, [])
        if n_games_per_file.get(fn, 0) > 1:
            ambiguous_files += 1
        attached, unattached = attach_context_calls(rows)
        for r in unattached:
            seat_entry(r.get("seat"))["rounds_unattached"] += 1
        for r in rows:
            t = r.get("t")
            seat = r.get("seat")
            s = seat_entry(seat)
            s["files"].add(fn)
            if r.get("version") is not None:
                versions.add(str(r["version"]))
            if t == "context_call":
                s["rounds"] += 1
                s["rounds_by_tier"][r.get("tier") or "unknown"] += 1
                if r.get("raw_reply") is None:
                    s["rounds_without_reply"] += 1
                el = r.get("elapsed_ms")
                if isinstance(el, (int, float)) and not isinstance(el, bool):
                    s["elapsed"].append(el)
                pt, ct = _tok(r.get("prompt_tokens")), _tok(r.get("completion_tokens"))
                if pt is None or ct is None:
                    s["ctx_unknown"] += 1
                else:
                    s["ctx_known"] += 1
                    s["ctx_prompt"] += pt
                    s["ctx_completion"] += ct
            elif t == "context_tool":
                s["tool_requests"] += 1
                s["tools_per_file"][fn] += 1
                s["tool_by_command"][tool_command(r.get("request"))] += 1
                kind = classify_tool_result(r.get("result"))
                if kind == "ok":
                    s["tool_ok"] += 1
                elif kind == "denied":
                    s["tool_denied"] += 1
                elif kind == "error":
                    s["tool_errors"] += 1
                else:
                    s["tool_unknown"] += 1
            elif t == "decision":
                s["dec_total"] += 1
                calls = attached.get(id(r), [])
                tier = r.get("tier")
                attempts = r.get("attempts")
                has_attempts = isinstance(attempts, int) and not isinstance(attempts, bool)
                used_model = bool(calls) or tier in ("smart", "fast") or (has_attempts and attempts >= 1)
                if not used_model:
                    continue
                s["dec_with_model"] += 1
                if has_attempts:
                    s["attempts_sum"] += attempts
                    recorded = len(calls) if calls else 1
                    extra = attempts - recorded
                    if extra > 0:
                        s["attempts_unrecorded"] += extra
                        s["dec_with_retries"] += 1
                else:
                    s["dec_legacy_no_attempts"] += 1
                if calls:
                    # Same numbers as the final context_call row: never add twice.
                    s["dec_overlap_skipped"] += 1
                    continue
                pt, ct = _tok(r.get("prompt_tokens")), _tok(r.get("completion_tokens"))
                if pt is None or ct is None:
                    s["dec_unknown"] += 1
                else:
                    s["dec_known"] += 1
                    s["dec_prompt"] += pt
                    s["dec_completion"] += ct

    out_seats = {}
    for seat, s in sorted(seats.items(), key=lambda kv: str(kv[0])):
        letter, ctrl = ident.get(seat, (None, "unknown"))
        is_model_seat = ctrl in ("llm", "unknown", "mixed")
        reasons = []
        if not is_model_seat:
            reasons.append("no model on this seat (%s)" % ctrl)
        else:
            if s["ctx_unknown"]:
                reasons.append("%d context round(s) report no token counts" % s["ctx_unknown"])
            if s["dec_unknown"]:
                reasons.append("%d decision row(s) with a model call report no token counts"
                               % s["dec_unknown"])
            if s["attempts_unrecorded"]:
                reasons.append("%d backend attempt(s) across %d decision(s) were retried "
                               "and have no token record" % (s["attempts_unrecorded"],
                                                             s["dec_with_retries"]))
            if s["rounds_without_reply"]:
                reasons.append("%d round(s) ended without a reply" % s["rounds_without_reply"])
            if s["rounds_unattached"]:
                reasons.append("%d context round(s) were never followed by a decision row"
                               % s["rounds_unattached"])
            if s["dec_legacy_no_attempts"]:
                reasons.append("%d decision row(s) predate the attempts field"
                               % s["dec_legacy_no_attempts"])
        n_rounds_costed = s["ctx_known"] + s["dec_known"]
        out_seats[seat] = {
            "identity": letter,
            "controller": ctrl,
            "games": len(s["files"]),
            "model_rounds": {"total": s["rounds"], "by_tier": dict(s["rounds_by_tier"]),
                             "without_reply": s["rounds_without_reply"],
                             "unattached": s["rounds_unattached"]},
            "elapsed_ms": {"sum": sum(s["elapsed"]),
                           "mean": (sum(s["elapsed"]) / len(s["elapsed"])) if s["elapsed"] else None,
                           "p90": p90(s["elapsed"]), "n": len(s["elapsed"])},
            "tools": {"requests": s["tool_requests"], "ok": s["tool_ok"],
                      "errors": s["tool_errors"], "denied": s["tool_denied"],
                      "unknown": s["tool_unknown"],
                      "by_command": dict(s["tool_by_command"]),
                      "max_per_game": max(s["tools_per_file"].values()) if s["tools_per_file"] else 0},
            "tokens": {
                "context_call": {"prompt": s["ctx_prompt"], "completion": s["ctx_completion"],
                                 "rounds_known": s["ctx_known"], "rounds_unknown": s["ctx_unknown"]},
                "decision_rows": {"prompt": s["dec_prompt"], "completion": s["dec_completion"],
                                  "rows_known": s["dec_known"], "rows_unknown": s["dec_unknown"],
                                  "rows_overlapping_skipped": s["dec_overlap_skipped"]},
                "reported_prompt": s["ctx_prompt"] + s["dec_prompt"],
                "reported_completion": s["ctx_completion"] + s["dec_completion"],
                "rounds_costed": n_rounds_costed,
                "rounds_uncosted": s["ctx_unknown"] + s["dec_unknown"] + s["attempts_unrecorded"],
            },
            "decision_rows": {"total": s["dec_total"], "with_model_call": s["dec_with_model"],
                              "attempts_sum": s["attempts_sum"],
                              "with_retries": s["dec_with_retries"],
                              "attempts_without_token_record": s["attempts_unrecorded"],
                              "legacy_without_attempts": s["dec_legacy_no_attempts"]},
            "billing": {"complete": is_model_seat and not reasons,
                        "applicable": is_model_seat,
                        "incomplete_reasons": reasons},
        }
    return {
        "n_files": len(files),
        "files_with_multiple_games": ambiguous_files,
        "memory_tools_games": memory_games,
        "n_context_calls": sum(1 for fn in files for r in rows_by_file.get(fn, [])
                               if r.get("t") == "context_call"),
        "n_context_tools": sum(1 for fn in files for r in rows_by_file.get(fn, [])
                               if r.get("t") == "context_tool"),
        "versions": sorted(versions),
        "seats": out_seats,
        "caveat": TOOL_ACCOUNTING_CAVEAT,
    }


# ------------------------------------------------------------ experiments

REFUSED_NOTE = ("pooled statistics refused: this directory holds more than one "
                "experiment condition; see 'experiments'")


def _experiment_decisions(exp, decisions):
    """Decision rows attributable to this experiment: those in files whose
    kept game(s) belong to it. Rows in files whose game was dropped as a
    duplicate, or that hold no game line, are not attributed."""
    files = {g["_file"] for g in exp["games"]}
    return [d for d in decisions if d.get("_file") in files]


MATCH_PAIRED_NOTE = ("a match experiment: no paired analysis (games 2 and 3 follow sideboarding and depend on "
                     "game 1); the match block's match win rate is its score")


def describe_match_games(arms, paired):
    """The per-game arms and paired blocks of a match experiment as a description: counts and the raw win share, no
    interval, no paired bootstrap (the match block's Wilson interval is the only interval of a match experiment)."""
    return ({label: {k: v for k, v in a.items() if k != "wilson95"} for label, a in arms.items()},
            {"n_pairs_complete": 0, "n_pairs_used": 0, "match_description": True, "note": MATCH_PAIRED_NOTE})


def _pod_key(games):
    """{"pod_games_left_out": n} for the pod games (is_pod) no A-versus-B rate counts, {} when there are none (a
    two-seat run's result is unchanged)."""
    n = sum(1 for g in games if is_pod(g))
    return {"pod_games_left_out": n} if n else {}


def summarize_experiment(exp, label, parsed, resamples, bootstrap_seed, max_fallback_rate):
    games = exp["games"]
    crashed = own_crashes(parsed)
    log_dir = parsed.get("dir")
    decisions = _experiment_decisions(exp, parsed["decisions"])
    prov = summarize_provenance(games)
    arms = summarize_arms(games, crashed, log_dir)
    paired = summarize_paired(games, resamples, bootstrap_seed)
    if exp["condition"].get("match"):
        arms, paired = describe_match_games(arms, paired)
    return dict({
        "id": exp["id"],
        "label": label,
        "condition": exp["condition"],
        "legacy": bool(exp["legacy_fields"]),
        "legacy_fields": exp["legacy_fields"],
        "served_identity": exp["served_identity"],
        "identity_status": exp["identity_status"],
        "n_game_lines": len(exp["all_games"]),
        "n_games": len(games),
        "duplicates": exp["duplicates"],
        "n_duplicates_conflicting": sum(1 for d in exp["duplicates"] if d["conflicting"]),
        "games": summarize_games(games),
        "arms": arms,
        "paired": paired,
        "decisions": summarize_decisions(decisions),
        "model_identity": summarize_model_identity(games, prov),
        "fallback_gate": summarize_fallback_gate(games, decisions, max_fallback_rate),
        "tool_accounting": summarize_tool_accounting(games, parsed["rows_by_file"]),
        "matches": summarize_matches(exp, parsed, log_dir),
    }, **_pod_key(games))


# Why a finished match is not scored, in the order the reasons are read: a game the model did not fully play (the
# per-game rules: aggregate.unscorable), the match's cap, then no seat at two wins (the match line's winner is null).
def match_unscored_reason(match, log_dir=None):
    """None for a match whose result counts, else the reason it does not: "bridge-down", "context-limit" or
    "log-write-failed" (a game of it lost decisions or its log; its game is invalid per game too), "capped", or
    "no-winner" (a capped or invalid game, or three games with nobody at two wins: the JVM writes winner null).
    First, "game-count-mismatch": the file's game lines are not the `games` its match line counts (a cut write)."""
    if isinstance(match.get("games"), int) and match["games"] != len(match.get("_games") or []):
        return "game-count-mismatch"
    for g in match.get("_games") or []:
        if unscorable(g, log_dir):
            if bridge_down_decisions(g, log_dir):
                return "bridge-down"
            if context_limit_decisions(g):
                return "context-limit"
            return "log-write-failed"
    if match.get("capped"):
        return "capped"
    if match.get("winner") not in ("A", "B"):
        return "no-winner"
    return None


def summarize_matches(exp, parsed, log_dir=None):
    """The match block of a match experiment (its condition has `match`), None for single games. Read from the
    {"t":"match"} lines whose games belong to this experiment, the latest per match_id: matches played (with a match
    line), scored, wins per identity, identity A's match win rate with its Wilson interval, the unscored by reason,
    interrupted matches (game lines, no match line: incomplete), games per match, and how many matches each seat
    sideboarded in (any card swapped in before game 2 or 3)."""
    if not exp["condition"].get("match"):
        return None
    eid = exp["id"]
    latest = {}
    for m in parsed.get("matches") or []:
        if any(g.get("_experiment") == eid for g in m["_games"]):
            latest[m.get("match_id") or m["_file"]] = m
    out = {"played": len(latest), "scored": 0, "wins_a": 0, "wins_b": 0, "not_scored": {},
           "incomplete": 0, "incomplete_game_lines": 0, "sideboarded_a": 0, "sideboarded_b": 0}
    for m in latest.values():
        why = match_unscored_reason(m, log_dir)
        if why:
            out["not_scored"][why] = out["not_scored"].get(why, 0) + 1
        else:
            out["scored"] += 1
            out["wins_" + m["winner"].lower()] += 1
        for ident in ("a", "b"):
            if any(n for n in (m.get("sideboarded_" + ident) or [])[1:] if isinstance(n, (int, float))):
                out["sideboarded_" + ident] += 1
    out["unscored_match_games"] = len(exp.get("unscored_match_games") or [])
    for inc in parsed.get("incomplete_matches") or []:
        if inc["_experiment"] == eid:
            out["incomplete"] += 1
            out["incomplete_game_lines"] += len(inc["games"])
    n = out["scored"]
    out["win_rate_a"] = out["wins_a"] / n if n else None
    out["wilson95_a"] = list(wilson_ci(out["wins_a"], n)) if n else [None, None]
    out["mean_games"] = (sum(m.get("games") or len(m["_games"]) for m in latest.values()) / len(latest)
                         if latest else None)
    return out


def print_matches_block(m, indent=""):
    """The match block (summarize_matches) as the summary prints it."""
    print("%s=== matches (best of three) ===" % indent)
    lo, hi = m["wilson95_a"]
    print("%splayed: %d   scored: %d   identity A won %d, identity B won %d   A's match win rate: %s%s"
          % (indent, m["played"], m["scored"], m["wins_a"], m["wins_b"], fmt_pct(m["win_rate_a"]),
             "" if lo is None else " (Wilson 95%% %s-%s)" % (fmt_pct(lo), fmt_pct(hi))))
    print("%snot scored: %d%s   interrupted (no match line, incomplete): %d match(es), %d game line(s)"
          % (indent, sum(m["not_scored"].values()),
             "" if not m["not_scored"] else " (" + ", ".join("%s %d" % kv for kv in sorted(m["not_scored"].items()))
             + ")", m["incomplete"], m["incomplete_game_lines"]))
    print("%sgames per match: %s   sideboarded (a swap before game 2 or 3): A in %d match(es), B in %d"
          % (indent, "-" if m["mean_games"] is None else "%.2f" % m["mean_games"], m["sideboarded_a"],
             m["sideboarded_b"]))
    print("%sa match counts only with a seat at two wins and every game fully played; only a scored match's games "
          "are described per game." % indent)


def select_experiment(experiments, wanted):
    """Resolve an --experiment id (or unique prefix) or raise ValueError."""
    hits = [e for e in experiments if e["id"] == wanted or e["id"].startswith(wanted)]
    if len(hits) == 1:
        return hits[0]
    if not hits:
        raise ValueError("no experiment matches %r; known: %s"
                         % (wanted, ", ".join(e["id"] for e in experiments) or "(none)"))
    raise ValueError("%r is ambiguous: %s" % (wanted, ", ".join(e["id"] for e in hits)))


def build_summary(path, resamples, bootstrap_seed,
                  max_fallback_rate=DEFAULT_MAX_FALLBACK_RATE, experiment=None):
    parsed = parse_dir_full(path)
    experiments = parsed["experiments"]
    warnings = list(parsed["warnings"])
    selected = None
    if experiment is not None:
        selected = select_experiment(experiments, experiment)
        experiments = [selected]
        warnings.append("--experiment %s: only that condition's games are summarized"
                        % selected["id"])
    labels = experiment_labels(parsed["experiments"])
    exp_summaries = [summarize_experiment(e, labels[e["id"]], parsed, resamples,
                                          bootstrap_seed, max_fallback_rate)
                     for e in experiments]

    crashed = parsed["crashed"]
    games = [g for e in experiments for g in e["games"]] + crashed
    decisions = parsed["decisions"]
    if selected is not None:
        decisions = _experiment_decisions(selected, decisions)
    prov = summarize_provenance(games)
    single = len(experiments) <= 1

    # The directory-level gate is the union of the per-experiment gates: one
    # cited experiment that cannot name its model makes the directory
    # ineligible even when a neighbouring experiment (or a legacy one) is fine.
    model_identity = summarize_model_identity(games, prov)
    failed_experiments = [s["id"] for s in exp_summaries if s["model_identity"]["failed"]]
    model_identity["failed_experiments"] = failed_experiments
    model_identity["failed"] = bool(model_identity["failed"] or failed_experiments)
    model_identity["experiments"] = {
        s["id"]: {"identity_status": s["identity_status"],
                  "served_identity": s["served_identity"],
                  "failed": s["model_identity"]["failed"]}
        for s in exp_summaries}

    games_summary = summarize_games(games)
    # A crash's condition is known only in a directory of one experiment (--experiment does not change that).
    own = own_crashes(parsed)
    lines = [g for e in experiments for g in e["games"]]
    if crashed and not own:
        warnings.append("%d file(s) with no game line in a directory of %d conditions: their condition is unknown, "
                        "so they are charged to no experiment's strict score"
                        % (len(crashed), len(parsed["experiments"])))
    games_summary["uncharged_no_game_line"] = len(crashed) - len(own)
    unplaced = place_crashes(lines, own, path)[1]
    games_summary["unplaced_no_game_line"] = len(unplaced)
    if unplaced:
        warnings.append("%d file(s) with no game line that no log places, on a seed missing a seat order or past the one "
                        "order of an unpaired experiment: each may be a game that was not counted, so the strict score "
                        "may be an upper bound (%s)"
                        % (len(unplaced), ", ".join(sorted(c.get("_file") or "?" for c in unplaced)[:5])))
    if single:
        arms = summarize_arms(lines, own, path)
        paired = summarize_paired(games, resamples, bootstrap_seed)
        if experiments and experiments[0]["condition"].get("match"):
            arms, paired = describe_match_games(arms, paired)
    else:
        # Counts may pool (they are totals); rates and deltas may not.
        games_summary["seat1_wins"] = None
        games_summary["pooled_refused"] = True
        arms = {}
        paired = {"n_pairs_complete": sum(s["paired"].get("n_pairs_complete", 0)
                                          for s in exp_summaries),
                  "n_pairs_used": 0, "pooled_refused": True, "note": REFUSED_NOTE}

    return dict({
        "dir": str(path),
        "games": games_summary,
        "arms": arms,
        "paired": paired,
        # ai tier counts are PARTIAL — carry the caveat in machine output too.
        "decisions": dict(summarize_decisions(decisions),
                          ai_partial_caveat=AI_PARTIAL_CAVEAT),
        "provenance": prov,
        "provenance_mixed": prov["mixed"],
        "model_identity": model_identity,
        "fallback_gate": summarize_fallback_gate(games, decisions, max_fallback_rate),
        "experiments": {
            "n": len(experiments),
            "n_in_dir": len(parsed["experiments"]),
            "selected": selected["id"] if selected else None,
            "pooled": single,
            "condition_fields": list(CONDITION_FIELDS),
            "by_id": {s["id"]: s for s in exp_summaries},
            "order": [s["id"] for s in exp_summaries],
        },
        "tool_accounting": summarize_tool_accounting(games, parsed["rows_by_file"]),
        # The match block of a one-experiment directory of match games (per experiment under experiments.by_id).
        "matches": exp_summaries[0]["matches"] if single and exp_summaries else None,
        "warnings": warnings,
    }, **_pod_key(lines))


# --------------------------------------------------------------- output

def fmt_pct(x):
    return "-" if x is None else "%.1f%%" % (100.0 * x)


def _prov_val(distinct):
    """Render one provenance field's distinct value(s) for humans."""
    if not distinct:
        return "unknown"
    if len(distinct) == 1:
        return str(distinct[0])
    return "MIXED {%s}" % ", ".join(str(v) for v in distinct)


def print_provenance(s):
    p = s["provenance"]
    if p["mixed"]:
        print("!!! MIXED-PROVENANCE WARNING !!! these games do NOT share the same "
              "run configuration and are NOT comparable as one batch.")
        print("    differing fields: %s" % ", ".join(p["mixed_fields"]))
    print("=== provenance (%d game line(s)) ===" % p["n_games"])
    f = p["fields"]
    print("discipline:  %s" % _prov_val(f.get("discipline", [])))
    print("engine_sha:  %s   overlay_sha: %s   deck_sha: %s"
          % (_prov_val(f.get("engine_sha", [])), _prov_val(f.get("overlay_sha", [])),
             _prov_val(f.get("deck_sha", []))))
    print("heuristics:  mulligan_heuristic=%s  skip_heuristics=%s"
          % (_prov_val(f.get("mulligan_heuristic", [])),
             _prov_val(f.get("skip_heuristics", []))))
    print("plans:       plan_a=%s  plan_b=%s"
          % (_prov_val(f.get("plan_a", [])), _prov_val(f.get("plan_b", []))))
    print("budgets:     smart_budget=%s  fast_budget=%s  claude_deadline_ms=%s"
          % (_prov_val(f.get("smart_budget", [])), _prov_val(f.get("fast_budget", [])),
             _prov_val(f.get("claude_deadline_ms", []))))
    print("caps:        game_cap_ms=%s" % _prov_val(f.get("game_cap_ms", [])))
    print("seed bank:   %s" % _prov_val(f.get("seed_bank", [])))


def print_model_identity(s):
    """Who actually played. Printed next to the win rate because a win rate
    whose player cannot be named is not a result about a model."""
    m = s["model_identity"]
    print("\n=== model identity ===")
    if m["vacuous"]:
        print("no llm arm in this dir -> nothing to attribute (gate vacuous).")
        return
    print("endpoint:    %s   model_cfg=%s"
          % (_prov_val(m["base_url"]), _prov_val(m["model_cfg_sha"])))
    print("checkpoint:  %s" % _prov_val(m["checkpoint_sha"]))
    for ident in m["llm_identities"]:
        print("identity %s:  configured smart=%s fast=%s"
              % (ident.upper(), _prov_val(m["configured"].get("smart_%s" % ident, [])),
                 _prov_val(m["configured"].get("fast_%s" % ident, []))))
        print("             served     smart=%s fast=%s   temperature=%s"
              % (_prov_val(m["served"].get("served_smart_%s" % ident, [])),
                 _prov_val(m["served"].get("served_fast_%s" % ident, [])),
                 _prov_val(m["temperature"].get("temperature_%s" % ident, []))))
    if m["legacy_fields"]:
        print("verdict: LEGACY — this dir predates the identity fields, so which model "
              "played it cannot be recovered from the artifact. Not gated (nothing was "
              "asked of the run), but do not cite it as a per-checkpoint result.")
    elif m["unresolved_fields"]:
        print("verdict: UNATTRIBUTABLE — the endpoint never named what answered (%s). "
              "The configured spec is an alias, so this artifact cannot distinguish one "
              "checkpoint from another." % ", ".join(m["unresolved_fields"]))
    else:
        print("verdict: attributable — every llm identity resolves to a served model.")
    if m.get("failed_experiments"):
        print("ineligible experiment(s): %s — cited games whose endpoint never named "
              "the model; kept apart from every resolved experiment, never merged."
              % ", ".join(m["failed_experiments"]))
    for x in m.get("served_differs_from_asked") or []:
        print("note: served model differs from the one asked: identity %s %s asked %s, served %s (%d game(s)); "
              "not gated (a provider may name an alias or a snapshot)"
              % (x["seat"].upper(), x["tier"], x["asked"], x["served"], x["games"]))
    for x in m.get("served_changed_within_game") or []:
        print("note: served model changed within a game: identity %s %s was served %s (%d game(s)); not gated (a "
              "provider may alternate between an alias and its snapshot)"
              % (x["seat"].upper(), x["tier"], ", ".join(x["ids"]), x["games"]))


def print_fallback_gate(s):
    fg = s["fallback_gate"]
    print("\n=== fallback gate (ceiling %s) ===" % fmt_pct(fg["max_fallback_rate"]))
    if fg["vacuous"]:
        print("no llm arm in this dir -> gate vacuous (nothing to enforce).")
        return
    print("llm identities: %s" % (", ".join(fg["llm_identities"]) or "(none matched)"))
    if fg.get("arms_without_decisions") or fg.get("games_without_decisions") or fg.get(
            "capped_games_without_decisions"):
        print("%s -> gate FAILS (no evidence the seat decided)." % fg["failure_reason"])
    if fg["fallback_rate"] is not None:
        print("fallbacks: %d/%d = %s of llm-identity decisions (auto+ai plus "
              "smart/fast with a fallback reason)"
              % (fg["n_fallback"], fg["n_llm_decisions"], fmt_pct(fg["fallback_rate"])))
        print("harness-decided: %d/%d = %s of the decisions that chose something (TAKEN + LOST + Forge AI; passes "
              "and forced picks excluded; ceiling %s)"
              % (fg["n_harness_decided"], fg["n_choosing_decisions"], fmt_pct(fg["harness_decided_rate"]),
                 fmt_pct(fg["max_harness_decided_rate"])))
        for t in fg["harness_decided_in_acting_turns"]:
            print("  harness-decided in a turn the seat acted: %s" % t)
    if fg.get("n_repeat_rows"):
        print("repeat rows (the seat's own `repeat` carried out; in neither count): %d" % fg["n_repeat_rows"])
    print("gate: %s" % ("FAILED" if fg["failed"] or fg.get("harness_failed") else "passed"))


def print_games_block(g, indent=""):
    print("%stotal: %d   decisive: %d   draws: %d   invalid: %d (of which %d crashed with no game line, %d lost "
          "decisions to a dead model bridge, %d to the model's context limit, %d with a log that failed to write)"
          % (indent, g.get("total", 0), g.get("decisive", 0), g.get("draw", 0),
             g.get("invalid", 0), g.get("no_game_line", 0), g.get("bridge_down", 0), g.get("context_limit", 0),
             g.get("log_write_failed", 0))
          + ("   (%d pod game(s): in none of these counts)" % g["pod"] if g.get("pod") else ""))
    if g.get("decisive") and g.get("seat1_wins") is not None:
        # Seat 1 = first player. Computed identity-aware: wins-by-A among
        # swap=false games plus wins-by-B among swap=true games. In a
        # seat-swapped mirror this should hover near 50% even when one arm
        # dominates; a large skew means seat order matters (play/draw
        # advantage) or SWAP_SEATS broke.
        print("%sseat-bias check: seat 1 (first player) win rate %d/%d decisive (%s)"
              % (indent, g.get("seat1_wins", 0), g["decisive"],
                 fmt_pct(g.get("seat1_wins", 0) / g["decisive"])))


MATCH_GAMES_HEADER = ("--- match games (games 2 and 3 follow sideboarding and depend on game 1: a description, not a "
                      "per-game score) ---")


def print_match_games(arms, m, indent=""):
    """The per-game table of a match experiment: counts and the raw win share, no interval, no paired bootstrap."""
    print("%s%s" % (indent, MATCH_GAMES_HEADER))
    if not arms:
        print("%s(no decisive games)" % indent)
    for label, a in arms.items():
        print("%s%-24s %3d/%3d  %s won (decisive games of scored matches)"
              % (indent, label, a["wins"], a["games"], fmt_pct(a["win_rate"])))
    print("%sgames of unscored matches: %d (left out, as an interrupted match's are)"
          % (indent, m.get("unscored_match_games", 0)))


def print_arms_and_paired(arms, p, indent="", matches=None):
    if matches is not None:
        print_match_games(arms, matches, indent)
        return
    print("%s--- per-arm win rates (unpaired, decisive games only) ---" % indent)
    if p.get("pod_games_left_out"):
        print("%s%d pod game(s) of 3 or 4 players left out of every A-versus-B rate: a pod is a placement, "
              "which is not scored" % (indent, p["pod_games_left_out"]))
    if not arms:
        print("%s(no decisive games)" % indent)
    for label, a in arms.items():
        lo, hi = a["wilson95"]
        lo_ = a.get("left_out") or {}
        print("%s%-24s %3d/%3d  %s  Wilson95 [%.1f%%, %.1f%%]%s"
              % (indent, label, a["wins"], a["games"], fmt_pct(a["win_rate"]),
                 100 * lo, 100 * hi,
                 "  (left out of this rate: %d unscorable, %d draw, %d capped, %d no winner, %d crashed)"
                 % (lo_["unscorable"], lo_["draw"], lo_["capped"], lo_["no_winner"], lo_["crashed"])
                 if any(lo_.values()) else ""))
        if a.get("started", a["games"]) != a["games"]:
            print("%s%-24s strict score %s over all %d started games (draws half, unfinished 0)"
                  % (indent, "", fmt_pct(a["strict_score"]), a["started"]))
    print("%s--- paired analysis (seed x seat-swap) ---" % indent)
    if p.get("n_pairs_used", 0) == 0:
        print("%s%s" % (indent, p.get("note", "no usable pairs")))
        if p.get("n_pairs_complete"):
            print("%s(complete pairs found: %d)" % (indent, p["n_pairs_complete"]))
    else:
        print("%sfocal arm: %s   vs   %s" % (indent, p["focal_arm"], p["opponent_arm"]))
        print("%spairs used: %d  (complete: %d, excluded non-decisive: %d, config-mismatch: %d)"
              % (indent, p["n_pairs_used"], p["n_pairs_complete"],
                 p["n_pairs_excluded_nondecisive"],
                 p["n_pairs_excluded_config_mismatch"]))
        ps = p["per_seed"]
        print("%sper-seed: focal swept both %d | split %d | lost both %d"
              % (indent, ps["focal_swept"], ps["split"], ps["focal_lost_both"]))
        r = p.get("excluded_nondecisive_reasons") or {}
        print("%sfocal win rate: %d/%d = %s  (left out: %d pair(s) not decisive in both orders (their games: %d capped, "
              "%d unscorable, %d draw, %d no winner), %d config-mismatch, %d seed(s) in one order only)"
              % (indent, p["focal_wins"], 2 * p["n_pairs_used"], fmt_pct(p["focal_win_rate"]),
                 p["n_pairs_excluded_nondecisive"], r.get("capped", 0), r.get("unscorable", 0), r.get("draw", 0),
                 r.get("no_winner", 0), p["n_pairs_excluded_config_mismatch"], p.get("n_seeds_one_order", 0)))
        print("%swin-rate delta (focal - opponent): %+.1f pts  "
              "paired-bootstrap 95%% CI [%+.1f, %+.1f]  (%d resamples, seed %d)"
              % (indent, 100 * p["delta"], 100 * p["delta_ci95"][0],
                 100 * p["delta_ci95"][1], p["resamples"], p["bootstrap_seed"]))


def print_experiments(s):
    e = s["experiments"]
    print("\n=== experiments (%d condition(s) in dir%s) ==="
          % (e["n_in_dir"], ", showing --experiment %s" % e["selected"] if e["selected"] else ""))
    if e["n"] > 1:
        print("!!! %d DISTINCT CONDITIONS !!! win rates below are per experiment; the "
              "pooled arms/paired blocks are refused." % e["n"])
    for eid in e["order"]:
        x = e["by_id"][eid]
        flags = []
        if x["legacy"]:
            flags.append("LEGACY: %s missing" % ", ".join(x["legacy_fields"]))
        if x["identity_status"] == SERVED_UNRESOLVED:
            flags.append("served identity UNRESOLVED: %s" % ", ".join(
                "%s=%r" % (f, v["value"]) for f, v in sorted(x["served_identity"].items())
                if v["status"] == SERVED_UNRESOLVED))
        if x["n_duplicates_conflicting"]:
            flags.append("%d CONFLICTING duplicate(s)" % x["n_duplicates_conflicting"])
        elif x["duplicates"]:
            flags.append("%d duplicate retry artifact(s) dropped" % len(x["duplicates"]))
        print("experiment %s  games=%d (lines=%d)  %s%s"
              % (eid, x["n_games"], x["n_game_lines"], x["label"],
                 ("  [" + "; ".join(flags) + "]") if flags else ""))
        if e["n"] > 1:
            print_games_block(x["games"], indent="    ")
            print_arms_and_paired(x["arms"], x["paired"], indent="    ", matches=x.get("matches"))
            if x.get("matches"):
                print_matches_block(x["matches"], indent="    ")


def _fmt_ms(v):
    return "-" if v is None else ("%.1fs" % (v / 1000.0))


def print_tool_accounting(s):
    ta = s["tool_accounting"]
    print("\n=== tool accounting (context_call/context_tool rows) ===")
    print("files: %d   memory-tool games: %d   context rounds: %d   tool requests: %d   versions: %s"
          % (ta["n_files"], ta["memory_tools_games"], ta["n_context_calls"],
             ta["n_context_tools"], ", ".join(ta["versions"]) or "-"))
    if ta["files_with_multiple_games"]:
        print("NOTE: %d file(s) hold more than one game line; per-decision attribution "
              "there is order-based and may cross games." % ta["files_with_multiple_games"])
    for seat, x in ta["seats"].items():
        who = ("identity %s, %s" % (x["identity"].upper(), x["controller"])
               if x["identity"] else x["controller"])
        mr = x["model_rounds"]
        print("seat %-16s (%s) games=%d  model rounds=%d %s no-reply=%d unattached=%d"
              % (seat, who, x["games"], mr["total"],
                 "(" + ", ".join("%s %d" % kv for kv in sorted(mr["by_tier"].items())) + ")"
                 if mr["by_tier"] else "", mr["without_reply"], mr["unattached"]))
        t = x["tools"]
        if t["requests"]:
            print("    tools: requests=%d ok=%d errors=%d denied=%d  [%s]  max/game=%d"
                  % (t["requests"], t["ok"], t["errors"], t["denied"],
                     ", ".join("%s %d" % kv for kv in sorted(t["by_command"].items())),
                     t["max_per_game"]))
        el = x["elapsed_ms"]
        if el["n"]:
            print("    elapsed: sum=%s mean=%s p90=%s over %d round(s)"
                  % (_fmt_ms(el["sum"]), _fmt_ms(el["mean"]), _fmt_ms(el["p90"]), el["n"]))
        tk = x["tokens"]
        dr = x["decision_rows"]
        if x["billing"]["applicable"]:
            print("    tokens (reported, last attempt only): prompt=%d completion=%d over %d "
                  "round(s); %d round/attempt(s) uncosted"
                  % (tk["reported_prompt"], tk["reported_completion"], tk["rounds_costed"],
                     tk["rounds_uncosted"]))
            print("    decision rows: %d (%d with a model call, %d overlapping context rows "
                  "skipped); attempts=%d, %d without token record"
                  % (dr["total"], dr["with_model_call"],
                     tk["decision_rows"]["rows_overlapping_skipped"], dr["attempts_sum"],
                     dr["attempts_without_token_record"]))
        b = x["billing"]
        print("    accounting: %s%s"
              % ("complete" if b["complete"] else ("n/a" if not b["applicable"] else "INCOMPLETE"),
                 (" — " + "; ".join(b["incomplete_reasons"])) if b["incomplete_reasons"] else ""))
    print(TOOL_ACCOUNTING_CAVEAT)


def print_human(s):
    print_provenance(s)
    print_experiments(s)
    print()
    g = s["games"]
    print("=== games (%s) ===" % s["dir"])
    print_games_block(g)
    print("draws and invalids are EXCLUDED from all win-rate denominators.")
    if s.get("matches"):
        print()
        print_matches_block(s["matches"])
    if s["experiments"]["n"] > 1:
        print("\n=== per-arm win rates / paired analysis ===")
        print(REFUSED_NOTE)
    else:
        print()
        print_arms_and_paired(s["arms"], s["paired"], matches=s.get("matches"))

    d = s["decisions"]
    print("\n=== decisions (%d total) ===" % d["total"])
    for tier, t in d["by_tier"].items():
        mean = "-" if t["mean_latency_ms"] is None else "%.0fms" % t["mean_latency_ms"]
        pp = "-" if t["p90_latency_ms"] is None else "%.0fms" % t["p90_latency_ms"]
        print("tier %-6s calls=%5d  mean=%7s  p90=%7s  fallbacks=%d (%s)"
              % (tier, t["calls"], mean, pp, t["fallbacks"],
                 fmt_pct(t["fallback_rate"])))
    if d["by_type"]:
        print("by type: " + "  ".join("%s=%d" % (k, v)
                                      for k, v in d["by_type"].items()))
    print(AI_PARTIAL_CAVEAT)

    print_model_identity(s)
    print_fallback_gate(s)
    print_tool_accounting(s)

    if s["warnings"]:
        print("\n=== warnings ===")
        for w in s["warnings"]:
            print("- " + w)


def main():
    ap = argparse.ArgumentParser(description=__doc__,
                                 formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("dir", help="directory of game-*.jsonl files (EVAL_OUT)")
    ap.add_argument("--json", action="store_true",
                    help="emit machine-readable JSON summary instead of text")
    ap.add_argument("--resamples", type=int, default=DEFAULT_RESAMPLES,
                    help="bootstrap resamples (default %d)" % DEFAULT_RESAMPLES)
    ap.add_argument("--bootstrap-seed", type=int, default=DEFAULT_BOOTSTRAP_SEED,
                    help="RNG seed for the bootstrap (default %d)" % DEFAULT_BOOTSTRAP_SEED)
    ap.add_argument("--max-fallback-rate", type=float, default=DEFAULT_MAX_FALLBACK_RATE,
                    help="fallback-gate ceiling over llm-identity decisions; exceeding "
                         "it exits 2 (default %.2f). A cited run whose serving endpoint "
                         "never named the model exits 3." % DEFAULT_MAX_FALLBACK_RATE)
    ap.add_argument("--experiment", metavar="ID",
                    help="summarize only the experiment with this id (or unique "
                         "prefix) when the dir holds several conditions. Without "
                         "it, a multi-condition dir reports per experiment and "
                         "refuses pooled win rates.")
    ap.add_argument("--sanity-arms", action="store_true",
                    help="also check this block's sanity arms (<dir>__sanity-<arm>, written by "
                         "run_batch.py --sanity-arms): none may beat the floor. A violation exits 5, "
                         "a missing arm 6 (eval/sanity_arms.py)")
    args = ap.parse_args()

    path = Path(args.dir).expanduser()
    if not path.is_dir():
        raise SystemExit("not a directory: %s" % path)

    try:
        summary = build_summary(path, args.resamples, args.bootstrap_seed,
                                args.max_fallback_rate, experiment=args.experiment)
    except ValueError as e:
        raise SystemExit("--experiment: %s" % e)
    sanity = None
    if args.sanity_arms:
        import sanity_arms                  # lazy: sanity_arms imports this module
        sanity = sanity_arms.check(path)
        summary["sanity_arms"] = sanity
    if args.json:
        json.dump(summary, sys.stdout, indent=2)
        print()
    else:
        print_human(summary)
        if sanity is not None:
            print()
            sanity_arms.print_human(sanity)

    # Gates are enforced AFTER the full report is printed.
    mi = summary["model_identity"]
    if mi["failed"]:
        print("\n" + "!" * 60, file=sys.stderr)
        print("FAILED MODEL-IDENTITY GATE: this run is stamped discipline=cited but the "
              "serving endpoint never named what answered (%s). A citable number has to "
              "say which model produced it."
              % ", ".join(mi["unresolved_fields"]), file=sys.stderr)
        print("!" * 60, file=sys.stderr)

    fg = summary["fallback_gate"]
    if fg["failed"]:
        print("\n" + "!" * 60, file=sys.stderr)
        if fg.get("arms_without_decisions") or fg.get("games_without_decisions") or fg.get(
                "capped_games_without_decisions"):
            print("FAILED FALLBACK GATE: %s. The games carry no evidence the seat decided anything (a seat-name "
                  "mismatch or a missing decisions file)." % fg["failure_reason"], file=sys.stderr)
        else:
            print("FAILED FALLBACK GATE: %s of llm-identity decisions were fallbacks "
                  "(ceiling %s). These games are too degraded to cite."
                  % (fmt_pct(fg["fallback_rate"]), fmt_pct(fg["max_fallback_rate"])),
                  file=sys.stderr)
        print("!" * 60, file=sys.stderr)

    # Exit 2 stays the fallback gate's documented code; the identity gate gets
    # its own 3 so a caller can tell "degraded games" from "unidentifiable
    # player". Both messages print even when both fail.
    if fg.get("harness_failed"):
        print("\n" + "!" * 60, file=sys.stderr)
        print("FAILED HARNESS-DECIDED GATE: the harness made %s of the llm identities' choices "
              "(ceiling %s). The score measures the harness as much as the model."
              % (fmt_pct(fg["harness_decided_rate"]), fmt_pct(fg["max_harness_decided_rate"])), file=sys.stderr)
        for t in fg.get("harness_decided_in_acting_turns") or ():
            print("  and decided in a turn the seat acted: %s" % t, file=sys.stderr)
        print("!" * 60, file=sys.stderr)
    if fg["failed"]:
        sys.exit(EXIT_FALLBACK_GATE)
    if mi["failed"]:
        sys.exit(EXIT_MODEL_IDENTITY_GATE)
    if fg.get("harness_failed"):
        sys.exit(EXIT_HARNESS_DECIDED_GATE)
    if sanity is not None and sanity["violations"]:
        sys.exit(EXIT_SANITY_VIOLATION)
    if sanity is not None and sanity["missing"]:
        sys.exit(EXIT_SANITY_MISSING)


if __name__ == "__main__":
    main()
