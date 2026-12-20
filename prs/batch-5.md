fix(seat): the last unchecked items: zero targets, colours in one ask, pod seats in the gate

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
- **The fallback gate judges a pod's model seats C and D** (it read seats A and B only); a two-seat run's output
  is unchanged.

Cost:
- **`play-vs-llm.sh` keeps the person's own `OPENROUTER_MAX_PRICE`** (its scrub dropped it; the launcher's note
  saying so is gone).
- **A call past a price entry's long-context threshold makes the cost "at least"**: eight entries carry the
  threshold the table's comment already recorded (`long_context_over`), the report prints one line per model, and
  the budget guard says the same on stderr. No rate was invented; a report with no such call is unchanged.

Tests only: a triggered "up to two targets" ability answered with none goes on the stack and resolves with no
target, no lost-decision row and no fallback (Intrusive Packbeast); the duplicate-result fixture of the panel
scorer keeps each copy's decision rows, which the gate above now requires.

Harness epoch 117.

## Why

A legal action is never hidden; a number is not shown where the scorer would refuse it. The audit and the two
reviews are on the notes branch (`reviews/audit-16-*`).

## Evidence

- acceptance @ 09d56422: OUT=evidence/batch-5 23/23 stages PASS, 1723 Java, 1924 Python
- every pin unchanged: seed 42 floor A/108/1828, random A/55/365; commander seed 5 B/51 and C/37
- the keyword gauntlet, three arms of 29 games: 0 defect lines and 0 untested tries failed in each
- the sweep, 8 blocks of 40 decks (seeds fz1 to fz8), random then first-option policy, 640 games: defect lines
  0,0,0,1,0,0,0,0,0,0,0,0,0,0,0,0 and the same untested-try counts run for run as main at #509
  (the one line is `g-fz29: no finished game` in fz2 first-option, as on main)
- puzzle lines replayed at epoch 117: rules-sample 36, hard-gen 116, hard-gen2 236, hard-gen3 68 with 0 failed; forge-builtin 30 replayed,
  2 failed (forge-PS_WAR1, forge-PS_GRND), as at epoch 116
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
- the last three commits of that line were read by the author's session only
- review of a69cc068..58513b9c (the pod seats, the price ceiling, the long-context bound, the two tests): LOW, two
  wording notes, applied in c1feb973 (`reviews/review-batch-6-*`)

## Not done

- No long-context rate is recorded, only the threshold: such a call is flagged, not priced (the largest prompt
  on record is 69K tokens; latent). For Haiku 5.5, whose `max` already is that rate, the budget note is wrong on
  the safe side.
- Other pod checks still read seats A and B only (served-model attribution, model identity, the panel scorer's
  dev-lane and controller checks, the rating's per-player condition); no panel launcher makes a pod. Next batch.
- The random baselines stored with the suites still predate these changes; margins stay withheld until measured.

---
🤖 Generated with [Claude Code](https://claude.com/claude-code)

https://claude.ai/code/session_01J4VWxRtivDTJUgT4tiWgHz
