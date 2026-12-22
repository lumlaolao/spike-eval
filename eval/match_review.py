#!/usr/bin/env python3
"""Review ONE match: everything in it that the model did not get to decide, or decided blind.

The loop this serves (.claude/skills/game-loop): play one game, read this sheet and the game, fix
what the harness got wrong, play the next. It is the mechanical half; the reading is the other.

For one recorded game it lists, each with its JSONL line so the row can be opened:

  TAKEN     the harness decided without asking and the choice was not forced: a subset decision
            with one candidate (attack with the one creature, keep the one scried card), a heuristic
  LOST      the model was asked and its answer was not used: a fallback after a model call
            (bridge-down, unparsed, no reply), i.e. a decision that cost time and then went to a
            deterministic default
  SKIP      a priority window the harness passed without asking while the seat had a spell or
            ability it could use (`t:"window"` rows; their `reason` names the shortcut)
  REPORT    the seat said a question was broken (report_unclear_decision): not a defect until read,
            but every one is read; a true one is a harness defect, a false one a model mistake
  TOOL      a tool request that was not served: REFUSED, FAILED, empty, bad-args, exhausted
  SLOW      a decision that needed more than one model attempt, or was cut off (finish_reason=length)
  LOG       anomalies in the game log: an AI fallback, an exception, a payment that failed

It does not judge play. A sheet with nothing on it means the harness stayed out of the way, not
that the model played well. Forced picks (one legal option in a pick-exactly-one menu) are counted
and not listed. Stdlib only.

  python3 eval/match_review.py runs/loop/g01                 # every game in the directory
  python3 eval/match_review.py runs/loop/g01 --fail-on-defect # exit 1 if anything is TAKEN, LOST, SKIP or FAILED
"""
import argparse
import glob
import json
import os
import re
import sys
from collections import Counter

from jsonl_rows import read_rows
import proposal_audit
import tool_audit


def repeated(r):
    """aggregate.repeated (one reading of a repeat's row); imported late: aggregate imports this module."""
    import aggregate
    return aggregate.repeated(r)
from defect_analyzer import SUBSET_TYPES

FORCED = re.compile(r"forced|only-legal|\(forced\)", re.I)
# A fallback that follows a model call: the answer was asked for and not used.
# LOST_REASONS: every "(reason)->" spelling the controller writes when it asked and could not use the answer;
# NOT_LOST_REASONS: the rest it writes (forced, zero-model arms, unasked defaults, payments). Each spelling in the
# overlay's Java is in one of the two (test_match_review.LostSpellingTest greps the source; audit 7 item 1:
# "split(unanswered)" and "target(unanswered)" were never counted). A row's lost_reason field counts on its own.
LOST_REASONS = ("unparsed", "unparsed-or-dead", "bridge-down", "err", "lost", "unanswered", "no-answer", "no-match",
                "illegal-twice", "illegal-set", "divided-count", "too-few", "short", "context-limit", "refused twice",
                "unusable", "empty pick", "pick of N", "not-added",
                "unparsed-pairs")
# TAKEN_REASONS: the harness acted while the model had something usable and was not asked, or paid otherwise than
# the model named (audit 14 items 3 and 5): the state did not render, or named mana sources were dropped.
# chain,unset and no-restrictions: the targeting safety nets that pick without an ask; turn-cap: the per-turn play cap.
TAKEN_REASONS = ("render-failed", "N of N named sources dropped", "unset", "no-restrictions", "turn-cap")
NOT_LOST_REASONS = (
    "forced", "forced-only-legal", "only-legal", "default", "random", "no-model", "model", "search", "mandatory",
    "empty", "cost", "no-budget", "no-pool", "no-options", "no options", "no-candidate", "none-legal", "no-defender",
    "no-blockers", "declined-again", "cannot-pay", "cannot pay", "cannot-pay-keeping-them", "cost not paid",
    "payment failed", "no legal choice", "no legal target", "no shared type", "none payable", "not a band",
    "only payable", "power short", "rest unpayable", "together unpayable", "unpayable set",
    "tap follows the power chosen", "the engine could not pay around the kept sources",
    "the payment could not be completed with the named sources", "game-over", "game-capped", "forced-all",
    "auto-in-order", "multi", "chain", "repeat", "over-budget", "empty range N..N",
    "drawn")   # a target the card says is chosen at random (TargetsAtRandom): no player picks it
LOST = re.compile(r"bridge-down|context-limit|unparsed|no-reply|budget-exhausted|parse|\((?:%s)\)|\(err:\w+\)"
                  % "|".join(re.escape(r) for r in LOST_REASONS), re.I)
REASON = re.compile(r"^[A-Za-z_-]+\(([^()]*)\)")


def reason_parts(fallback):
    """The parts of a fallback's "(reason)", normalized: "x(refused twice, refused)->..." is ["refused twice",
    "refused"]; "x(err:NullPointerException)" and a bare exception class ("sacrifice-cost(IllegalStateException)") are
    "err"; numbers are N and a trailing count is dropped ("short 3" is "short"). None when the fallback has no "(reason)"."""
    m = REASON.match(str(fallback or ""))
    if not m:
        return None
    parts = []
    for part in re.split(r"[,:]", m.group(1)):
        part = part.strip()
        if re.fullmatch(r"[A-Z][A-Za-z0-9_$]*", part):
            part = "err"
        part = re.sub(r"-?\d+", "N", part)
        # "short 3", "forced-all 2", "repeat 2": the count is no part of the spelling; "discard pick of 0" is "pick of N"
        part = re.sub(r"^([a-z][a-z-]*) N$", r"\1", re.sub(r"^[a-z-]+ (pick of N)$", r"\1", part))
        parts.append(part)
    return [p for p in parts if p]


KNOWN_REASONS = frozenset(LOST_REASONS + TAKEN_REASONS + NOT_LOST_REASONS)


def is_lost(row):
    """A decision whose answer was asked for and not used: by its lost_reason field, else by its fallback label."""
    return bool(row.get("lost_reason")) or bool(LOST.search(str(row.get("fallback") or "")))
# A decision made by a rule of thumb in the harness instead of by the seat.
# turn-cap: the per-turn loop guard stopped the seat asking (a combo turn cut short).
HEURISTIC = re.compile(r"heuristic|turn-cap", re.I)
# A choice the seat could have made and was not asked about: the harness's own fallback records how
# many options were legal, and more than one is not a forced pick (runs/loop/g06: four Painter's
# Servant colour choices recorded as "color(default)->first" against a five-colour legal set).
UNASKED_CHOICE = re.compile(r"of (\d+) legal", re.I)
LOG_PATTERNS = (("AI fallback", r"\[FALLBACK->AI\]"), ("exception", r"Exception"), ("preview failed", r"preview failed"),
                ("payment failed", r"FAILED to pay"), ("circuit breaker", r"CIRCUIT-BREAKER"),
                ("provider error", r"\] HTTP [45]\d\d"), ("truncated reply", r"TRUNCATED->RETRY"),
                ("native tools dropped", r"NATIVE-TOOLS->TEXT"), ("text parse on a tool ask", r"\[TEXT-PARSE\]"))
# Harness log lines that are a decision taken, lost or hidden, or a retry (audit 14 item 8): (class, name, pattern).
# A play offered that the stack then refused and a state that did not render are LOG (the harness broke); an engine
# refusal of the seat's attack is the model's illegal answer, refused with a reason and re-asked: SLOW, never a defect.
LOG_CLASSED = (("LOG", "a play offered with no legal target (the stack refused it)",
                r"has no legal target -> the stack refuse[sd] it"),
               ("LOST", "second block set illegal: the fallback blocks stood",
                r"\[BLOCK-INVALID\] the second block set was not legal either"),
               ("LOG", "state did not render: the seat was not asked", r"the state did not render: not asked"),
               ("TAKEN", "named mana sources dropped: the engine paid the rest", r"\[ROUTER\] pay_with: dropped"),
               ("SKIP", "a failed play hidden for the window", r"in this window is not offered again"),
               ("SLOW", "attackers refused by the engine and re-asked", r"\[ROUTER\] attackers: refused by the engine"))
TALLY = re.compile(r"(?m)^\[([^\]]+)\] \[TALLY\][^\n]*?\bai=(\d+)[^\n]*?\btextParses=(\d+)")


def lost_as(row):
    """The wording a lost row is listed under when its cause is not the bridge failing: the model's context window."""
    return "lost to the model's context limit: " if "(context-limit)" in str(row.get("fallback") or "") else ""


def seat_has_model(row, game):
    """Whether a model decides for the row's seat. The game line names each seat's controller (LlmSpikeGui writes
    "controller_a"/"controller_b" from CONTROLLER_A/B, default llm, beside "deck_a"/"deck_b"; a row's "seat" is its
    deck's name, and SWAP_SEATS reorders the seats without changing which controller plays which deck). Only "llm"
    asks a model; floor, random, ai and ai-log decide by themselves. With no game line (an unfinished game), a seat
    the line does not name (seats C and D) or two decks of one name under different controllers: a model seat, the
    strict reading."""
    if not game:
        return True
    ctls = [game.get("controller_" + s) for s in "ab" if game.get("deck_" + s) == row.get("seat")]
    return not ctls or any(c in (None, "llm") for c in ctls)


def classify_auto(row, model=True):
    """TAKEN / LOST / forced / other / UNCLASSIFIED for one decision row whose tier is auto. UNCLASSIFIED: a reason
    spelling the sheet does not know (none of its parts is in a list above): shown on the sheet, never "other".
    `model`: a model decides for the row's seat (seat_has_model); a zero-model arm's own picks are not taken from it."""
    fb = str(row.get("fallback") or "")
    if is_lost(row):
        return "LOST"
    parts = reason_parts(fb) or []
    if any(p in LOST_REASONS for p in parts):
        return "LOST"
    if any(p in TAKEN_REASONS for p in parts):
        return "TAKEN"
    # A play window passed for want of calls while the seat had plays on its menu: it was not asked (PCL "play("
    # + why + ")->PASS"; no window row is written for it, audit 14 item 4).
    # The floor arm passes every window this way by design (it has no calls to spend): its own pick, not taken.
    if row.get("type") == "play" and "no-budget" in parts and "->PASS" in fb:
        return "TAKEN" if model else "other"
    if HEURISTIC.search(fb):
        return "TAKEN"
    m = UNASKED_CHOICE.search(fb)
    if m and int(m.group(1)) >= 2:
        return "TAKEN"
    if FORCED.search(fb):
        # One candidate in a SUBSET decision is not forced (attack or not, keep or not).
        return "TAKEN" if row.get("type") in SUBSET_TYPES else "forced"
    # No "(reason)" at all on a zero-model seat: the arm's own pick (the random arm writes fallback null). On a model
    # seat the harness decided something without saying why: UNCLASSIFIED.
    if not parts and not model:
        return "other"
    return "other" if any(p in KNOWN_REASONS for p in parts) else "UNCLASSIFIED"


# An engine card id in what the seat reads: a count follows a lower-case word ("library (50)"), an id follows a
# card name ("Aether Vial (4)"; runs/luna-v9/g5 read it as four charge counters).
# The seat's own state line names its mana pool; anything but "empty" is mana it made and has not spent.
FLOATING = re.compile(r"(?m)^YOU \[[^\]]*\][^\n]*\| mana pool (\{[^}]+\})")
PASS_OPTION = re.compile(r"(?m)^\s*(\d+)\) PASS\b")
# The engine's own name placeholders in ability text, where the card's name belongs (runs/c3 T7: "Sacrifice CARDNAME").
PLACEHOLDER = re.compile(r".{0,30}\b(?:CARDNAME|NICKNAME)\b.{0,20}")
# Forge's filter syntax where words belong (runs/loop/g05: "Exile a Card.Blue+Other card", "(must match: Card.nonLand)").
# The same regex as AskContract.ENGINE_FILTER and PlayerControllerLLM.ENGINE_FILTER_REGEX (test_match_review keeps them equal).
ENGINE_FILTER = re.compile(r"\b[A-Z][a-z]+\.[a-z]*[A-Z!][A-Za-z]")
ENGINE_ID = re.compile(r"\b[A-Z][A-Za-z']* \((\d+)\)")


def _rows(path):
    rows = []
    read, unreadable = read_rows(path)
    for n, r in read:
        r["_line"] = n
        rows.append(r)
    return rows, unreadable


def review(path):
    rows, unreadable = _rows(path)
    game = next((r for r in rows if r.get("t") == "game"), None)
    return review_rows(path, rows, unreadable, game)


def review_match(path):
    """A best-of-three match file (MATCH=bo3: game lines with game_no, the match line after the last), else None:
    {"file", "match" (the match line or None: interrupted), "games" (one review_rows per game: the rows up to and
    including its game line; in an interrupted match, rows after the last one are a game that never finished),
    "rows_after_last_game" (a file WITH a match line: rows after its last game line belong to no game, only counted),
    "log" (the findings and time of the match's one log, read once with one controller per seat per game expected)}."""
    rows, unreadable = _rows(path)
    match = next((r for r in rows if r.get("t") == "match"), None)
    lines = [r for r in rows if r.get("t") == "game"]
    if match is None and not any(g.get("game_no") is not None for g in lines):
        return None
    segments, cur = [], []
    for r in rows:
        if r.get("t") == "match":
            continue
        cur.append(r)
        if r.get("t") == "game":
            segments.append((cur, r))
            cur = []
    after = 0
    if cur and match is not None:
        after = len(cur)            # a whole match: no game follows its last game line
    elif cur:
        segments.append((cur, None))
    games = [review_rows(path, seg, unreadable if i == 0 else 0, g, read_log=False) for i, (seg, g) in enumerate(segments)]
    log = {"file": path, "game": None, "findings": [], "counts": Counter()}
    last = match or (lines[-1] if lines else None)
    if last is not None:
        duration = sum(g.get("duration_ms") or 0 for g in lines) if lines and all(
            g.get("duration_ms") is not None for g in lines) else None
        read_game_log(log, path, dict(last, duration_ms=duration), per_seat=max(1, len(segments)))
    return {"file": path, "match": match, "games": games, "rows_after_last_game": after, "log": log}


def review_rows(path, rows, unreadable, game, read_log=True):
    """The sheet of one game: its rows, its game line (None: unfinished) and, with read_log, the log beside it."""
    out = {"file": path, "game": game, "findings": [], "counts": Counter()}

    def add(kind, r, text):
        if r.get("controlled"):     # decided on a turn the seat controlled for another player (Mindslaver)
            text += " [controlling %s]" % r.get("controlled")
        out["findings"].append((kind, r.get("_line", 0), r.get("turn"), text))
        out["counts"][kind] += 1
    lookup_rounds = 0   # model rounds since the last decision that were lookups (inspect, memory, simulate), not retries
    for r in rows:
        t = r.get("t")
        if t == "context_call":
            reply = str(r.get("raw_reply") or "")
            calls = re.findall(r"TOOL CALL (\w+)", reply)
            if calls and not any(c in ("answer", "set_plan") for c in calls):
                lookup_rounds += 1
        if t == "decision":
            looked, lookup_rounds = lookup_rounds, 0
            if r.get("declared_error"):    # the combat the seat declared could not be read back for its row
                add("LOG", r, "%s: the declared combat could not be read (%s)" % (r.get("type"), r["declared_error"]))
            if r.get("controlled"):
                out["counts"]["decisions on a controlled turn"] += 1
            tier = r.get("tier")
            if tier in ("smart", "fast"):
                out["counts"]["model decisions"] += 1
                leak = ENGINE_ID.search(str(r.get("prompt") or ""))
                if leak:
                    add("LEAK", r, "an engine id is shown: '%s'" % leak.group())
                placeholder = PLACEHOLDER.search(str(r.get("prompt") or ""))
                if placeholder:
                    add("LEAK", r, "an engine placeholder is shown: '...%s...'" % placeholder.group())
                engine_filter = ENGINE_FILTER.search(str(r.get("prompt") or ""))
                if engine_filter:
                    add("LEAK", r, "the engine's filter syntax is shown: '...%s...'" % engine_filter.group())
                # The answer must be the one used: the last CHOICE in the reply against the recorded
                # pick (9,570 replies checked over runs/loop and runs/lines: 2 differed, both attackers).
                # Only a single-pick question has a CHOICE to compare: on a PICKS (subset) question the
                # row's choice is not an option index, and a stray "CHOICE: 1" written beside the real
                # "PICKS: 1" read as a lost answer (runs/combo/haiku-ant-storm: 3 false findings).
                said = [] if "PICKS:" in str(r.get("prompt") or "")[-1500:] else \
                    re.findall(r"CHOICE:\s*(\d+)", str(r.get("raw_reply") or ""))
                ch, n = r.get("choice"), r.get("n_options") or 0
                if said and isinstance(ch, int) and ch >= 0 and n > 1 and r.get("type") != "attackers" \
                        and int(said[-1]) - 1 != ch and int(said[-1]) <= n:
                    add("LOST", r, "%s: the reply said CHOICE %s but option %d was used" % (r.get("type"), said[-1], ch + 1))
                # Coherence of a line (review C2): the seat passed its priority while mana it made sat in its
                # pool, so the ritual or the land tapped for it was spent for nothing. Usually the model losing
                # its line between decisions; read the decision to tell that from a missing menu option (a
                # harness defect). Not counted as a harness defect here.
                if r.get("type") == "play":
                    p = str(r.get("prompt") or "")
                    pool = FLOATING.search(p)
                    pas = PASS_OPTION.findall(p)
                    if pool and pas and isinstance(ch, int) and ch == int(pas[-1]) - 1:
                        add("LINE", r, "passed with mana floating %s" % pool.group(1))
                # A model row with a failure fallback: asked, and the answer (or part of it) not used
                # (an unparsed play read as PASS, a block pair that named no legal block).
                # PROPOSE_ACTIONS: all four tries refused by the rules engine is the model's error, not a lost answer; its
                # PASS is the arm's fixed fallback (docs/harness/ARCHITECTURE.md, "The propose condition").
                props = r.get("proposals")
                if proposal_audit.lost_to_refusals(r):
                    add("PROPOSAL", r, "%s: %d proposals refused (%s), %s" % (
                        r.get("type"), len(props), ", ".join(str(p.get("category") or p.get("verdict")) for p in props),
                        proposal_audit.LOST_AS[proposal_audit.kind_of(r)]))
                elif is_lost(r):
                    add("LOST", r, "%s: %s%s" % (r.get("type"), lost_as(r), r.get("fallback")))
                # `attempts` and `retry_ms` count every round of the conversation, lookups included: a decision is
                # slow when it needed more rounds than its lookups explain (runs/loop/g08 T8: 5 attempts, 3 of them
                # the model reading its archive, read as 12 s wasted).
                retries = (r.get("attempts") or 1) - 1 - looked
                if ((r.get("retry_ms") or 0) > 0 and retries > 0) or r.get("finish_reason") == "length":
                    add("SLOW", r, "%s: %s attempts (%d lookups, %d retried), %sms before the answering round, finish=%s" % (
                        r.get("type"), r.get("attempts"), looked, max(retries, 0), r.get("retry_ms"), r.get("finish_reason")))
            elif tier == "ai":
                add("LOST", r, "%s decided by the FORGE AI: %s" % (r.get("type"), r.get("fallback")))
            elif tier == "auto" and repeated(r):
                # The seat's own `repeat: N` (the loop shortcut, design full-play #3): the play again, or a question
                # answered as the seat answered it in the previous iteration. Its answer, not one the harness took.
                out["counts"]["decisions answered by the seat's repeat"] += 1
            elif tier == "auto":
                kind = classify_auto(r, seat_has_model(r, game))
                out["counts"]["forced picks" if kind == "forced" else "other automatic"] += kind in ("forced", "other")
                if kind in ("TAKEN", "LOST"):
                    add(kind, r, "%s: %s%s" % (r.get("type"), lost_as(r), r.get("fallback")))
                elif kind == "UNCLASSIFIED":
                    add(kind, r, "%s: reason %r not known to the sheet (JSONL line %s): %s" % (
                        r.get("type"), "/".join(reason_parts(r.get("fallback")) or ["(none)"]), r.get("_line"),
                        r.get("fallback")))
        elif t == "window":
            if (str(r.get("reason") or "").startswith("yield:") and r.get("active")
                    and r.get("phase") in ("MAIN1", "MAIN2") and not r.get("stack")):
                # A yield never covers the seat's own main phase (runs/luna-v8/g3 lost 15 of them, and
                # with them its land drops): a harness pass, not the seat's.
                add("SKIP", r, "own %s passed by a yield (%s) with %d usable" % (
                    r.get("phase"), r.get("reason"), r.get("castable") or 0))
            elif str(r.get("reason") or "").startswith("yield:"):
                out["counts"]["windows the seat yielded"] += 1      # a pass the model asked for
            elif r.get("reason") == "repeat-wait":
                # The seat's repeat passes while its own iteration's objects resolve (the opponent gets priority).
                out["counts"]["windows a repeat waited for its own objects to resolve"] += 1
            elif r.get("reason") == "last-sig":
                # The same turn, phase, stack, board and menu the seat just passed on (its key covers all
                # of them): the seat's own answer repeated, not a guess (runs/loop/g09 T6: Rift Bolt's
                # suspend trigger offered the identical upkeep spot twice).
                out["counts"]["windows repeating a spot the seat passed"] += 1
            elif r.get("reason") == "loop-guard":
                # The play loop ended the window for the seat after WINDOW_LOOP_GUARD failed or cancelled plays. The
                # plays were still on the menu (the row's castable is 0 only because the menu was not rebuilt).
                add("SKIP", r, "%s window ended by the loop guard: the seat's failed or cancelled plays reached the cap" % r.get("phase"))
            elif r.get("reason") == "turn-cap":
                # MAX_PLAY_DECISIONS_PER_TURN_FAITHFUL play asks in one turn: the seat passes every later window
                # of the turn, one row each (its decision row is also counted HEURISTIC above).
                add("SKIP", r, "%s window passed by the per-turn play cap with %d usable" % (
                    r.get("phase"), r.get("castable") or 0))
            elif (r.get("castable") or 0) > 0:
                add("SKIP", r, "%s window passed without asking (%s) with %d usable" % (
                    r.get("phase"), r.get("reason"), r["castable"]))
            else:
                out["counts"]["windows with nothing usable"] += 1
        elif t == "context_tool":
            if tool_audit.tool_name(r.get("request")) in tool_audit.ANSWER_TOOLS:
                # The decision answered by a call (AnswerTool), not a lookup; a lost answer is a
                # fallback on its decision row, read above.
                out["counts"]["answer-tool calls"] += 1
                continue
            if tool_audit.tool_name(r.get("request")) == "report_unclear_decision" \
                    and not str(r.get("result") or "").startswith("ERROR"):
                args = str(r.get("request")).split(" ", 3)[-1]
                try:
                    args = json.loads(args).get("problem", args)
                except (ValueError, AttributeError):
                    pass
                add("REPORT", r, " ".join(str(args).split())[:140])
                out["counts"]["tool requests"] += 1
                continue
            kind = tool_audit.classify(r.get("request"), r.get("result"))
            out["counts"]["tool requests"] += 1
            if kind != "served":
                add("TOOL", r, "%s  %s -> %s" % (kind, " ".join(str(r.get("request")).split())[:70],
                                                 " ".join(str(r.get("result")).split())[:90]))
                out["counts"]["tool " + kind] += 1
    if unreadable:
        out["findings"].append(("LOG", 0, None, "%d unreadable row(s): the log is cut or corrupt" % unreadable))
        out["counts"]["LOG"] += 1
    if game and game.get("swallowed"):
        # Exceptions the harness caught and reported nowhere else (Swallow; CENSUS.md): what the seat may have lost.
        for site, n in sorted((game.get("swallowed_sites") or {}).items(), key=lambda kv: -kv[1]):
            out["findings"].append(("LOG", 0, None, "swallowed exception at %s x%d" % (site, n)))
            out["counts"]["LOG"] += 1
    for field in GAME_LOG_FIELDS + GAME_NOTE_FIELDS:
        for seat in ("a", "b"):
            v = (game or {}).get("%s_%s" % (field, seat))
            if v:
                kind = "LOG" if field in GAME_LOG_FIELDS else "NOTE"
                out["findings"].append((kind, 0, None, "game line: %s_%s=%s" % (field, seat, v)))
                out["counts"][kind] += 1
    if read_log:
        read_game_log(out, path, game)
    return out


# Game-line counts no other line of the sheet shows (audit 14 item 10), printed when non-zero: a circuit-breaker trip
# is a LOG line; menu plays the payment test could not pay, untested plays tried / paid / held, and named mana sources
# dropped are NOTE lines (read them beside the TAKEN and SKIP lines). stack_top, shadow_choice and tools_version are
# not read: a row's context, a measurement arm's field and a version stamp, none a defect.
GAME_LOG_FIELDS = ("circuit_breaker_trips",)
GAME_NOTE_FIELDS = ("menu_unpayable", "untested_tried", "untested_paid", "untested_held_asks", "pay_with_dropped")


def read_game_log(out, path, game, per_seat=1):
    """Add the log's findings and time split to `out`. `per_seat` controllers per seat are expected: one per game (a
    match builds new controllers for each game)."""
    log = None
    if game:
        log = os.path.join(os.path.dirname(path), "game-%s-%d.log" % (game.get("seed"), 1 if game.get("swap") else 0))
    if log and os.path.isfile(log):
        with open(log, errors="replace") as f:
            text = f.read()
        # One controller per seat. A second banner for the same seat is a preview copy that was given
        # the seat's model (runs/loop/g01: it answered attack and trigger questions for the copy).
        for seat, n in sorted(Counter(re.findall(r"(?m)^\[([^\]]+)\] \[OBSERVATION\]", text)).items()):
            if n > per_seat:
                out["findings"].append(("LOG", 0, None, "seat %s: the model controller was built %d times (preview copies) (%s)"
                                        % (seat, n, os.path.basename(log))))
                out["counts"]["LOG"] += 1
        out["time"] = time_split(text, path, log, game.get("duration_ms"))
        for name, pat in LOG_PATTERNS:
            n = len(re.findall(pat, text))
            if n:
                out["findings"].append(("LOG", 0, None, "%s x%d  (%s)" % (name, n, os.path.basename(log))))
                out["counts"]["LOG"] += 1
        for kind, name, pat in LOG_CLASSED:
            n = len(re.findall(pat, text))
            if n:
                out["findings"].append((kind, 0, None, "%s x%d  (%s)" % (name, n, os.path.basename(log))))
                out["counts"][kind] += 1
        # Every seat's last [TALLY] (cumulative): a Forge-AI decision or a text parse on any seat (audit 14 item 7).
        for seat, (ai, tp) in sorted({m.group(1): (m.group(2), m.group(3)) for m in TALLY.finditer(text)}.items()):
            if ai != "0" or tp != "0":
                out["findings"].append(("LOG", 0, None, "seat %s: [TALLY] ai=%s textParses=%s  (%s)"
                                        % (seat, ai, tp, os.path.basename(log))))
                out["counts"]["LOG"] += 1


def time_split(text, jsonl_path, log_path, duration_ms=None):
    """Where a game's wall time went (owner, 2026-10-17: "why is it taking so long"): model answers, waits that ran
    to the call deadline (a provider that keeps the connection open sends no answer; a long think looks the same),
    stalled connections cut early, and provider errors. Elapsed is the game row's duration_ms; without one, the start
    stamp in the JSONL name to the log's last write (a copied or checked-out log has a later mtime: g30 read 803 min
    for a 12-minute game)."""
    ms = lambda pat: sum(int(x) for x in re.findall(pat, text))  # noqa: E731
    answers = ms(r"replied in (\d+) ms")
    deadline = re.findall(r"wall-clock timeout after (\d+) ms", text)
    started = re.search(r"game-\d+-(\d{13})\.jsonl$", jsonl_path)
    if duration_ms is not None:
        elapsed = int(duration_ms)
    else:
        elapsed = (os.path.getmtime(log_path) * 1000 - int(started.group(1))) if started else None
    return {"elapsed_ms": elapsed, "answers_ms": answers, "answers": len(re.findall(r"replied in \d+ ms", text)),
            "deadline_waits": len(deadline), "deadline_ms": sum(int(x) for x in deadline),
            "stalls_cut": len(re.findall(r"stalled connection", text)), "provider_errors": len(re.findall(r"\] HTTP [45]\d\d", text))}


def defects(r):
    """The findings that mean the harness got in the way, as opposed to cost or noise."""
    c = r["counts"]
    return (c["TAKEN"] + c["LOST"] + c["SKIP"] + c["LEAK"] + c["UNCLASSIFIED"] + c["tool FAILED"]
            + c["tool REFUSED"])


def render_match(m):
    """A match's sheet: its header (result, games, sideboarding), one sheet per game, then the match log's lines."""
    x = m["match"]
    g0 = (m["games"][0]["game"] if m["games"] else None) or {}
    n = len(m["games"])
    if x is None:
        head = "== %s  MATCH seed %s swap %s  no match line: interrupted after %d game line(s), not scored" % (
            os.path.basename(m["file"]), g0.get("seed"), g0.get("swap"), sum(1 for r in m["games"] if r["game"]))
    else:
        head = "== %s  MATCH seed %s swap %s  winner %s  games %s (%s)%s  sideboarded A %s B %s" % (
            os.path.basename(m["file"]), x.get("seed"), x.get("swap"), x.get("winner"), x.get("games"),
            " ".join(str(w) for w in x.get("game_winners") or []), "  CAPPED" if x.get("capped") else "",
            x.get("sideboarded_a"), x.get("sideboarded_b"))
    lines = [head]
    if m.get("rows_after_last_game"):
        lines.append("   rows after the last game: %d (in no game's sheet)" % m["rows_after_last_game"])
    for i, r in enumerate(m["games"], 1):
        lines.append(render(r, "-- game %d of %d" % (i, n)))
    log = render(m["log"], "-- the match's log").split("\n")[2:]
    if log and log != ["   nothing taken, lost or unserved"]:
        lines.append("   -- the match's log")
        lines += log
    return "\n".join(lines)


def render(r, label=None):
    g = r["game"] or {}
    c = r["counts"]
    lines = ["%s%s  seed %s swap %s  winner %s  turns %s  %s" % (
        "   " if label else "== ", label or os.path.basename(r["file"]), g.get("seed"), g.get("swap"), g.get("winner", "(unfinished)"), g.get("turns"),
        g.get("win_condition", "")),
        "   model decisions %d | forced picks %d | tool requests %d | TAKEN %d  LOST %d  SKIP %d  TOOL %d  SLOW %d" % (
            c["model decisions"], c["forced picks"], c["tool requests"], c["TAKEN"], c["LOST"], c["SKIP"], c["TOOL"],
            c["SLOW"]) + ("  LEAK %d" % c["LEAK"] if c["LEAK"] else "") + ("  REPORT %d" % c["REPORT"] if c["REPORT"] else "")]
    for seat in ("a", "b"):                 # the seat may concede (design full-play #4): one line when it did
        if g.get("conceded_" + seat):
            lines.append("   seat %s CONCEDED (a loss for it, a win for the other seat)" % seat.upper())
    reps = [g.get("repeats_" + s) for s in ("a", "b")]
    if any(reps) or c["decisions answered by the seat's repeat"]:   # the loop shortcut (design full-play #3)
        lines.append("   repeats: %d iterations without an ask (A %s, B %s), %d stopped early (A %s, B %s); %d rows answered "
                     "by a repeat, %d windows waited" % (
                         sum(x or 0 for x in reps), reps[0] or 0, reps[1] or 0,
                         sum(g.get("repeat_stops_" + s) or 0 for s in ("a", "b")), g.get("repeat_stops_a") or 0,
                         g.get("repeat_stops_b") or 0, c["decisions answered by the seat's repeat"],
                         c["windows a repeat waited for its own objects to resolve"]))
    grouped = Counter()
    first = {}
    for kind, line, turn, text in r["findings"]:
        key = (kind, re.sub(r"@?\d+", "#", text))
        grouped[key] += 1
        first.setdefault(key, (line, turn, text))
    order = {"LOST": 0, "TAKEN": 1, "UNCLASSIFIED": 1, "SKIP": 2, "LEAK": 3, "REPORT": 4, "TOOL": 5, "LOG": 6,
             "NOTE": 7, "SLOW": 8, "PROPOSAL": 9}
    for (kind, _), n in sorted(grouped.items(), key=lambda kv: (order.get(kv[0][0], 9), -kv[1])):
        line, turn, text = first[(kind, _)]
        where = (" line %d" % line if line else "") + (" T%s" % turn if turn is not None else "")
        lines.append("   %-5s x%-3d%s  %s" % (kind, n, where, text[:150]))
    if len(lines) == 2:
        lines.append("   nothing taken, lost or unserved")
    t = r.get("time")
    if t and t["elapsed_ms"] is not None:
        m = lambda v: "%.0f min" % (v / 60000.0)  # noqa: E731
        lines.append("   TIME  %s: %s in %d model answers, %s in %d waits to the call deadline, %d stalls cut early, "
                     "%d provider errors" % (m(t["elapsed_ms"]), m(t["answers_ms"]), t["answers"], m(t["deadline_ms"]),
                                              t["deadline_waits"], t["stalls_cut"], t["provider_errors"]))
    return "\n".join(lines)


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("paths", nargs="+", help="run directories or game JSONL files")
    ap.add_argument("--fail-on-defect", action="store_true")
    a = ap.parse_args(argv)
    files = []
    for p in a.paths:
        files += sorted(glob.glob(os.path.join(p, "game-*.jsonl"))) if os.path.isdir(p) else [p]
    if not files:
        ap.error("no game JSONL found")
    bad = 0
    for f in files:
        m = review_match(f)
        if m is not None:       # a best-of-three match: a sheet per game under the match's header
            print(render_match(m))
            bad += sum(defects(r) for r in m["games"]) + defects(m["log"])
            continue
        r = review(f)
        print(render(r))
        bad += defects(r)
    return 1 if a.fail_on_defect and bad else 0


if __name__ == "__main__":
    sys.exit(main())
