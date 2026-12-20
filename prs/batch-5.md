fix(seat): the last unchecked items: zero targets, colours in one ask, and scorer side modes

## What

The earlier audits' "not checked" lists, read as one more audit. Every item got a test first; all were real.

The seat:
- **A many-target ask with a minimum of zero and one candidate is asked** ("pick 0 to 1") instead of the single
  candidate being taken as forced, and a divided spell whose minimum is zero offers zero targets (Blessings of
  Nature: "pick 0 to 2"). A cast with no targets resolves and does nothing. The zero-model arms keep their old
  bounds at these asks, so the canaries and the stored puzzle tapes do not move; a test pins that.
- **"Add N mana in any combination of colours" is one ask of exactly N picks** for a model seat (it was one
  request per mana). Per mana still when a `pay_with` colour applies, for "different colors", and on the
  zero-model arms. The fake model can repeat a pick.
- **Game 1 of a best-of-three says so** and that the seat may sideboard after each game (faithful profile only; a
  single game's text is unchanged).
- A lost optional many-target answer is labelled `->none`; a lost colour-combination row names its cause.

Scoring:
- **The demo page goes through the scorer's own checks**: where the scorer withholds a PUZ margin over stale
  floors, the page shows the raw solve rate and says why. EXPLAINER.md and DEMO.md cite the raw rates with their n,
  k and intervals; the old pilot report keeps its numbers under a dated note.
- The paired mode applies the stale-floor rule where it prints floors (cross-k); twin runs verify their stored
  lines and withhold floors the same way.
- **The fallback gate fails when a model game has no matched decision** (it passed with no evidence); the check is
  per game; a game that ended before its first ask is excused, a capped one is listed.
- A crashed file with no seed is returned as unplaced.

Harness epoch 117.

## Why

A legal action is never hidden; a number is not shown where the scorer would refuse it. The audit and the two
reviews are on the notes branch (`reviews/audit-16-*`).

## Evidence

- acceptance @ HEAD_SHA: OUT=evidence/batch-5 23/23 stages PASS, JAVA_N Java, PY_N Python
- every pin unchanged: seed 42 floor A/108/1828, random A/55/365; commander seed 5 B/51 and C/37
- the keyword gauntlet, three arms of 29 games: KW_LINE
- the sweep, 8 blocks of 40 decks (seeds fz1 to fz8), random then first-option policy, 640 games: defect lines
  SWEEP_LINE
- puzzle lines replayed at epoch 117: REPLAY_LINE
- the raw rates now cited (0.897, 0.897, 0.821, 0.876; n=29, k=5) reproduce from the stored Luna runs through
  the demo's own scorer call; a test pins them
- one existing test (MenuTruthTest, a failed untested try) went red on this line: its scripted model had no
  answer for the new colour ask, the answer was lost and a second cast could not be paid; the script answers it
  now, every assertion unchanged

## Provenance

`HARNESS_EPOCH` 116 to 117 (ask text and decision behaviour for model seats: the zero-target offer, the colour
ask, the game-1 sentence). No other stamp: the answer tool's schema and validation are unchanged. Additive:
`capped_games_without_decisions` in the fallback gate's result.

## Review

- review @ 37dab093: HIGH (with one candidate and minimum 0 the target was still forced), four MEDIUM (a same-k
  pairing refused for nothing; twin floors printed over stale floors; the ownership ledger's prose; the pilot
  report's margins), fixed in 28ceba15..b40d80fa
- review of 28ceba15, 4ce06a02, 37dab093: MEDIUM (the fake model could not repeat a pick), two LOW; fixed in
  ad7c4c92..6e427a78
- the last three commits were read by the author's session only

## Not done

- An "up to N" triggered ability answered with zero targets has no test of its own.
- Long-context price tiers are in no price row (the largest prompt on record is 69K tokens; latent).
- The random baselines stored with the suites still predate these changes; margins stay withheld until measured.

---
🤖 Generated with [Claude Code](https://claude.com/claude-code)

https://claude.ai/code/session_01J4VWxRtivDTJUgT4tiWgHz
