fix(seat): known library cards are shown, granting-card costs pay, and the blockers ask states a requirement

## What

Two things a player at the table knows and the seat was not told, and the seat-side defects the first free sweep
blocks on main showed.

Shown now (faithful profile; legacy profiles byte for byte):
- **A card the seat tutored to the top of its own library is its known top** (Vampiric Tutor: search, shuffle, put
  on top). The shuffle cleared the known top and nothing put the card back. Recorded by the engine's move of the
  picked card, never by name; a pick is good for one read.
- **Mulligan and scry bottoms are shown**: `library bottom (known to you, bottom last): A, B`, in the engine's
  order, dropped by a shuffle and by any card put under or taken from the bottom. A read-time check against the
  real last cards means a wrong order can only hide the line.
- **The blockers ask says when no blocks is illegal**: `REQUIRED: no blocks is not legal here: <the engine's
  reason, in the ask's card handles>` before the ANSWER line, and "(an empty list for no blocks)" is dropped from
  that ask. Only the engine's verdict on the empty declaration; no block is suggested. A refusal after an illegal
  declaration names cards by the ask's handles too.
- **A repeatable pick's ANSWER line says so**: "; the same number may repeat." (Brokers Confluence, "choose three,
  the same mode more than once").

Paid now (nothing the model sees changes):
- **A cost that names the card that granted the ability**: tap (Fishing Pole), exile (The Dominion Bracelet),
  remove all counters (Hankyu, also with none: the engine calls "all" of none payable). The cost code the seat
  inherits from Forge's AI has the case for sacrifice only, so the ability was offered and never paid (390
  identical failures in one sweep game).
- **Station with only a 0-power creature.** The seat's candidates copied a Forge AI filter (power above 0), which
  hid a legal choice; with no other creature the AI code indexed an empty list and the game thread died. The filter
  is gone; a throw from the inherited pick now ends as "not paid" and is recorded as a swallow (a defect line),
  never as a crash.
WARLORD_ITEM

## Why

The owner's rules: every choice is the model's, a legal action is never hidden, no heuristic decides for the
model, and the seat sees what a player would know. The known-library gap came from an audit's "not checked" list;
the rest from reading every defect line of sweep blocks fz9 to fz12 on main (`sweep-main`, 40 random decks a
block, random and first-option policies).

## Evidence

- acceptance @ HEAD_SHA: OUT=evidence/batch-9 TIER=full 23/23 stages PASS, JAVA_N Java, PY_N Python
- every pin unchanged: seed 42 floor A/108/1828, random A/55/365; commander seed 5 B/51 and C/37
- each fix has a test seen red first (PromptFidelityTest, SurfaceCostChoicesTest, CombatAsksTest, RepeatTest,
  GoldenChecksTest); the two legacy cases were seen red by removing their guards
- the keyword gauntlet, three arms of 29 games: KW_LINE
- the sweep, 10 blocks of 40 decks (seeds fz1 to fz10), random then first-option policy, 800 games:
  SWEEP_LINE
- puzzle lines replayed at epoch 118: REPLAY_LINE

## Provenance

harness-epoch-118 (was 117), observation-faithful-v56 (was v55: the known-bottom line, the guide sentence, the
tutored top), answer-tool-v35 (was v34: the REQUIRED line, the repeat sentence, refusals in handles; faithful
path only). Games before and after cannot pool. No JSONL field changed.

## Review

- review @ 81efdde7 (known library): MEDIUM (the epoch had not moved), two LOW; fixed in d771d8f5 and ec5534b6
  (`reviews/review-batch-9-known-library-*`)
- review @ 22fe4128 (granting-card costs): MEDIUM (Hankyu with no counter was still refused), three LOW; fixed in
  1c476309 (`reviews/review-batch-9-cost-*`)
- review @ c7f55d36 (Station, the blockers ask, repeats): two MEDIUM (the repeat sentence reached legacy asks; a
  doc cited a legacy test that did not exist), four LOW; fixed in 4b0b56d3
  (`reviews/review-batch-9-sweep-items-*`)
- 1c476309 and 4b0b56d3 were read by the author's session only
REVIEW_EXTRA

## Not done

- A multi-card search into the library is not recorded as known (only the single-card pick is).
- The exploratory `PROPOSE_ACTIONS` block proposal does not carry the REQUIRED line.
- A legacy seat has no loop guard for a play whose payment keeps failing (the faithful seat's 30-failure guard).
- Forge's own AI opponent crashes on Turtles Forever (sweep fz11); it is the engine's, listed apart by the scan.
- The fake model's first-option policy loops a free Equip until the turn cap (sweep fz11, fz2); the cap is the
  design.

---
🤖 Generated with [Claude Code](https://claude.com/claude-code)

https://claude.ai/code/session_01J4VWxRtivDTJUgT4tiWgHz
