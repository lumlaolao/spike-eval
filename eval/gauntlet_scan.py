"""Reads a keyword gauntlet run (eval/keyword_gauntlet.sh) and lists every harness defect it shows.

Per game: exit code, turns, winner and the seat's [TALLY] line. Then every line that marks a defect: a choice
Forge's AI made (FALLBACK->AI, ai=N in the tally), an answer the seat could not read, a text parse or a text answer
format on a tool ask, a placeholder bridge asked (PLACEHOLDER-ASKED: a seat that asks no model reached one), a play
that failed to pay or to target (a failed target on a card only the opponent's deck holds, which the seat never played,
is listed apart, not counted, as is an exception of the Forge AI opponent's own choice), a decision lost, a
crash, and (with GAUNTLET_TOOLS=1) a lookup the harness refused or that broke (tool_audit's REFUSED and FAILED).
A game with no game line or a non-zero exit also counts. Exits 1 when
anything is found.

usage: python3 eval/gauntlet_scan.py <run dir>
"""
import collections
import glob
import json
import re
import sys

import aggregate
import deck_legality
import tool_audit

# The engine's "failed to target" line names the card, not the player. It is set apart (reported, not counted) only
# when the card is in the Forge AI opponent's deck and not the seat's, by the decks the game log names, and the seat
# never played it (a stolen card is the seat's: Control Magic, Gonti): the AI's own play (runs/gauntlet-forecast-first
# g-kw27: Karlov's Crossbow). Anything else counts, a line the decks cannot attribute included: the seat fails a target
# on paths that log no seat line (an effect's cast, a trigger).
FAILED_TARGET = re.compile(r"^(?:STACK_ADD: )?(.+?) \(\d+\) - \[Couldn't add to stack, failed to target\]")
DECK_LINE = re.compile(r"^\[DECK\] loaded '([^']*)': .*\((.+)\)\s*$", re.M)
# A seat play names its card, with a creature's power/toughness, before its handle: "activates Canopy Crawler 2/2 @32".
SEAT_PLAY = re.compile(r"\[ROUTER\] play: (?:casts |activates |plays |land )?(.+?)(?: -?\d+/-?\d+)? @\d+")


def deck_cards(path):
    """The card names a deck file lists, or None when it cannot be read."""
    try:
        return {name for _, name in deck_legality.read_deck(path)}
    except OSError:
        return None


def opponent_only(log):
    """Card names only the Forge AI opponent's deck holds (its deck name ends "-ai") and the seat never played; empty
    when either deck is not named or cannot be read, so nothing is set apart."""
    seat, ai = None, None
    for name, path in DECK_LINE.findall(log):
        cards = deck_cards(path)
        if name.endswith("-ai"):
            ai = cards
        elif seat is None:
            seat = cards
    if ai is None or seat is None:
        return set()
    return ai - seat - set(SEAT_PLAY.findall(log))


# An untested play (the harness's test payment missed it, the menu says so) whose real payment fails is not a defect:
# counted apart. The harness does not offer it again in the same mana state, so a game repeats it only when the state
# changed. The line ends with "(state <hash>)", the short hash of the play and the seat's mana state (untestedKey):
# the same hash twice in one game is that rule broken, and fails the game exactly (review of 2026-12-19, item 5: a
# ceiling alone let one stuck window of 30 identical failures pass). Before the rule (main 48a7d7e6) one game had
# 420 and the default-policy gauntlet 1,740 (random policy 75); after it, measured on the default and random
# policies (2026-12-19, harness-epoch-110): at most 8 in a game (default, 10 in all) and 21 (random seed s20261219:
# Grave Servitude, re-offered after each land drop changed the state; 24 in all). The per-game ceiling is only a
# backstop (a log with no hash, or a state that changes on every try), ten times the worst measured game.
UNTESTED_FAIL = re.compile(r"\[ROUTER\] play: untested play could not be paid: [^\n]*?(?:\(state ([0-9a-f]+)\))?$",
                           re.M)
UNTESTED_FAIL_CEILING = 200
TALLY = re.compile(r"(?m)^\[([^\]]+)\] (\[TALLY\][^\n]*)")

BAD = re.compile(r"FALLBACK->AI|\(unparsed|TEXT-PARSE|TEXT-FORMAT-LEAK|PLACEHOLDER-ASKED|Couldn't add to stack"
                 r"|failed to target|FAILED to pay|Exception|Error\b|threw|AI looped"
                 # audit 14 item 8: a play offered the stack refused, an illegal second block set that stood, a state
                 # that did not render, named mana sources dropped, a failed play hidden for its window. (An engine-
                 # refused attack is the model's answer re-asked, not a defect.)
                 r"|paid but has no legal target -> the stack refused it|second block set was not legal either"
                 r"|the state did not render: not asked|\[ROUTER\] pay_with: dropped|in this window is not offered again")

# A Java trace: a line and the "at ..." / "Caused by:" / "... N more" lines under it.
TRACE_LINE = re.compile(r"^\s+at |^Caused by: |^\s+\.\.\. \d+ more")
# The game thread the headless launcher starts: a frame of every trace on that thread, the AI's own included.
LAUNCHER_FRAME = re.compile(r"forge\.spike\.LlmSpike\w*\.lambda\$playGames")


def ai_own_traces(lines):
    """The indices of the lines of every trace that runs through forge.ai.AiController and through no forge.spike
    frame but the launcher's: an exception of the Forge AI opponent's own choice (sweep fz2 g-fz20, Elephant
    Resurgence's "ChosenPlayerUID"), not the seat's. Listed apart, not counted; a seat frame counts."""
    out = set()
    i = 0
    while i < len(lines):
        j = i + 1
        while j < len(lines) and TRACE_LINE.match(lines[j]):
            j += 1
        if j > i + 1:
            frames = [ln for ln in lines[i + 1:j] if ln.lstrip().startswith("at ")]
            if (any("forge.ai.AiController." in f for f in frames)
                    and not any("forge.spike." in f and not LAUNCHER_FRAME.search(f) for f in frames)):
                out.update(range(i, j))
        i = j
    return out


def scan(root):
    findings = collections.Counter()
    ai_exc = collections.Counter()   # exceptions of the Forge AI opponent's own (ai_own_traces): reported
    others = collections.Counter()   # failed targets on the opponent's cards alone (opponent_only): reported
    swallowed_expected = 0
    untested_failed = 0
    games = 0
    for d in sorted(glob.glob(root + "/g-*")):
        games += 1
        tag = d.rsplit("/", 1)[1]
        log = open(d + "/game.log", errors="replace").read()
        # A swallow at an (expected) site is a real control path (Swallow.java): counted, not a defect. Every other
        # [SWALLOWED] line matches BAD ("Exception"), so the gauntlet's ceiling for them is 0.
        expected = len(re.findall(r"(?m)^.*\[SWALLOWED\][^\n]*\(expected\)", log))
        if expected:
            swallowed_expected += expected
            log = re.sub(r"(?m)^.*\[SWALLOWED\][^\n]*\(expected\).*$", "", log)
        tally = re.findall(r"\[TALLY\][^\n]*", log)
        game = None
        for f in glob.glob(d + "/game-*.jsonl"):
            for line in open(f):
                try:
                    row = json.loads(line)
                except ValueError:
                    continue
                if row.get("t") == "game":
                    game = row
                if row.get("answer_via") == "lost":
                    findings["decision lost: %s" % row.get("type")] += 1
        tools = tool_audit.audit(glob.glob(d + "/game-*.jsonl"))
        for kind in ("REFUSED", "FAILED"):
            if tools["by_outcome"][kind]:
                findings["%s: lookup %s x%d, e.g. %s" % (tag, kind, tools["by_outcome"][kind],
                                                         tools["examples"].get(kind, "")[:160])] += 1
        exit_code = open(d + "/exit_code").read().strip() if glob.glob(d + "/exit_code") else "?"
        print(tag, "exit", exit_code, "turns", game and game.get("turns"), "winner", game and game.get("winner"),
              (tally[-1] if tally else "no tally")[:90])
        if exit_code != "0":
            findings["%s: exit %s" % (tag, exit_code)] += 1
        if game is None or game.get("winner") in (None, "invalid"):
            findings["%s: no finished game" % tag] += 1
        elif aggregate.unscorable(game, d):    # a winner on a game the seat did not fully play (#430)
            findings["%s: unscorable game, %d decisions lost" % (tag, aggregate.lost_decisions(game, d))] += 1
        # Every seat's [TALLY] (one per model seat; audit 14 item 7: only the log's last one was read, so a mirror's
        # seat A could hide behind seat B's clean line).
        for seat, line in sorted(set(TALLY.findall(log))):
            if not re.search(r"\bai=0\b", line):
                findings["%s: Forge AI decided for seat %s (%s)" % (tag, seat, line[:90])] += 1
            if re.search(r"\btextParses=[1-9]", line):
                findings["%s: a text parse on a tool ask, seat %s (%s)" % (tag, seat, line[:90])] += 1
        states = UNTESTED_FAIL.findall(log)
        untested = len(states)
        untested_failed += untested
        repeated = sorted(h for h, n in collections.Counter(h for h in states if h).items() if n > 1)
        if repeated:
            findings["%s: an untested play failed again in the same mana state (state %s): the suppression rule broken"
                     % (tag, ", ".join(repeated[:5]))] += 1
        if untested > UNTESTED_FAIL_CEILING:
            findings["%s: %d untested tries failed, over the ceiling of %d a game (an untested play re-offered in an "
                     "unchanged mana state?)" % (tag, untested, UNTESTED_FAIL_CEILING)] += 1
        theirs = opponent_only(log)
        lines = log.split("\n")
        ai_own = ai_own_traces(lines)
        for i, line in enumerate(lines):
            if BAD.search(line) and "JAVA_TOOL" not in line:
                line = line.strip()
                key = re.sub(r"\d+", "N", line)[:220]
                ft = FAILED_TARGET.match(line)
                if i in ai_own:
                    ai_exc["%s: %s" % (tag, key)] += 1
                elif ft and ft.group(1) in theirs:
                    others["%s: %s" % (tag, key)] += 1
                else:
                    findings[key] += 1
    print()
    print("%d games, %d defect lines, %d swallowed at an (expected) site, %d untested tries failed"
          % (games, sum(findings.values()), swallowed_expected, untested_failed))
    for k, n in findings.most_common():
        print(n, k)
    if others:
        print("not the seat's (a card only the Forge AI opponent's deck holds, never played by the seat), %d lines:"
              % sum(others.values()))
        for k, n in others.most_common():
            print(" ", n, k)
    if ai_exc:
        print("the Forge AI opponent's own (a trace through AiController and no seat frame), %d lines:"
              % sum(ai_exc.values()))
        for k, n in ai_exc.most_common():
            print(" ", n, k)
    return 0 if games and not findings else 1


if __name__ == "__main__":
    sys.exit(scan(sys.argv[1]))
