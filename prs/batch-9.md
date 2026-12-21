fix(seat): known library cards are shown, and what the menu calls castable is what the payment pays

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
The menu and the payment agree now (a play tagged castable pays; one that cannot be paid is not offered; one that
pays at some targets only is offered as untested):
- **Mana beside a "tap N" cost** (Warlord's Elite: {2}{W} and tap two permanents). The menu tested the mana and
  the tap part separately, so both counted the same lands. The test now takes the mana plan's sources away before
  it checks the tap part, and the mana bound subtracts the least mana the tap part must cost, so a cast that
  another plan can pay stays offered. The tap part is tested against the payer, not the ability's controller
  (Charismatic Conqueror's unless-cost was forced to decline), in the real payment too.
- **A cost the target defines** (Reflecting Mirror: X is twice the targeted spell's mana value) and **a cost a
  target raises or reduces** (Mavinda's "{8} more unless it targets your creature", Icefall Regent, Terror of the
  Peaks, Ajani's Response; 72 scripts). For a model seat: castable only if payable at every legal target, untested
  if at some, dropped only if at none. A part of more than one target is priced at its dearest target set (the
  engine applies each cost static once per spell). A cost static counts only when a legal target of the spell can
  meet it. A failure is remembered per target: a single-target play leaves the menu only when every legal target
  has failed in this mana state, a many-target play never does, and the seat's note names what failed.
- **The zero-model arms keep every play main offered them**: random, first, pass, script and search have no
  untested list, so they are offered a target-dependent play when it pays at some legal target, in the same list
  position as before.
- **A may-play cast is priced as the cast it will be** (Elite Spellbinder: "costs {2} more"; the seat was shown
  `cost: {4}{B}` and charged {6}{B}). Every priced spell is now priced with itself as the cast spell, which is what
  the engine's cost statics read; the cost text the seat reads is the cost charged.
- **A failed or refused payment untaps the card its own {T} tapped** (it stayed tapped on main).

## Why

The owner's rules: every choice is the model's, a legal action is never hidden, no heuristic decides for the
model, and the seat sees what a player would know. The known-library gap came from an audit's "not checked" list;
the rest from reading every defect line of sweep blocks fz9 to fz16 on main (`sweep-main`, 40 random decks a
block, random and first-option policies).

## Evidence

- acceptance @ 1f66ae41: OUT=evidence/batch-9 TIER=full 23/23 stages PASS, 1791 Java, 1928 Python
- every pin unchanged: seed 42 floor A/108/1828, random A/55/365; commander seed 5 B/51 and C/37
- each fix has a test seen red first (PromptFidelityTest, SurfaceCostChoicesTest, MenuTruthTest, CombatAsksTest,
  RepeatTest, GoldenChecksTest, LineFindingProbeTest); the two legacy cases were seen red by removing their guards
- an early acceptance on 810c8569 passed 23/23 with every pin unchanged
- the keyword gauntlet, three arms of 29 games, on the final head: 0 defect lines and 0 untested tries failed in each
- the sweep on b78cdf8a, 6 blocks of 40 decks (seeds fz1, fz2 and the four blocks that showed the defects on
  main: fz9, fz10, fz12, fz15), random then first-option policy, 480 games: the defects are gone (fz9 first 390 to
  0, fz10 first's crash gone, fz12 61 to 0, fz15 61 to the one policy loop). It also found one regression: fz1
  random, 4 lines, Builder's Bane tagged castable with no legal target and no red mana; fixed in da85f30d with that
  position as a test. Left: the fake model's blockers answer on a must-block board (2 lost decisions, fz10 first),
  two policy loops that end unfinished (fz2 g-fz29, fz15 g-fz01)
- the sweep again on the final head, blocks fz1 and fz10: fz1 random and first 0 defect lines (Builder's Bane is gone), fz10 random 0, fz10
  first 4 (the fake model's blockers answer, as above)
- puzzle lines replayed at epoch 118 on the final head: rules-sample 36, hard-gen 116, hard-gen2 236, hard-gen3 68 with 0
  failed; forge-builtin 30 replayed, 2 failed (forge-PS_WAR1, forge-PS_GRND), as at epoch 117

## Provenance

harness-epoch-118 (was 117), observation-faithful-v56 (was v55: the known-bottom line, the guide sentence, the
tutored top), answer-tool-v35 (was v34: the REQUIRED line, the repeat sentence, refusals in handles; faithful
path only). The menu and the hand's castable tags change as described under What. Games before and after cannot
pool. No JSONL field changed.

## Review

- review @ 81efdde7 (known library): MEDIUM (the epoch had not moved), two LOW; fixed in d771d8f5 and ec5534b6
  (`reviews/review-batch-9-known-library-*`)
- review @ 22fe4128 (granting-card costs): MEDIUM (Hankyu with no counter was still refused), three LOW; fixed in
  1c476309 (`reviews/review-batch-9-cost-*`)
- review @ c7f55d36 (Station, the blockers ask, repeats): two MEDIUM (the repeat sentence reached legacy asks; a
  doc cited a legacy test that did not exist), four LOW; fixed in 4b0b56d3
  (`reviews/review-batch-9-sweep-items-*`)
- 1c476309 and 4b0b56d3 were read by the author's session only
- review @ f95eed56 (mana beside a tap part): HIGH (the tap part was tested against the wrong player), MEDIUM;
  fixed in 596222f7 (`reviews/review-batch-9-tap-beside-*`)
- review @ 0ac9b3f2 (the payer fix, the target-defined X): HIGH (a play that failed at one target was hidden
  though another target pays), three MEDIUM; fixed in d1e725e0 (`reviews/review-batch-9-payer-targetx-*`)
- review @ 810c8569 (pricing as the cast spell): HIGH (a raise a target switches off hid the cheap cast), two
  MEDIUM; fixed in a905b5dd (`reviews/review-batch-9-cast-pricing-*`)
- review @ a905b5dd: two MEDIUM (a second-failure rule hid a payable many-target play; a note that was not true),
  LOW; the rule is removed and the notes asserted in 39f6a1e6 (`reviews/review-batch-9-target-statics-*`)
- the first closing run on 39f6a1e6 stopped at the puzzle replay: forge-PS_ZNR2 no longer replayed (a905b5dd took
  every target-reading cost static in play, so Agadeem's Awakening beside Terror of the Peaks left the menu); fixed
  in e2c0c46e with the puzzle's position as a test
- review @ e2c0c46e: the zero-model arms had lost target-dependent plays main offered them; an exact-X target list
  dropped a static it should keep; fixed in c74e38d4 (`reviews/review-batch-9-static-narrowing-*`)
- da85f30d (the Builder's Bane fix, 14 lines) was read by the author's session only
- review @ c74e38d4: MEDIUM (a spell whose target list reads X is priced at its dearest set beside any
  target-reading cost static, so it can be labelled untested where castable was true), three LOW; not fixed here,
  listed under Not done (`reviews/review-batch-9-arms-dearest-*`). Clean on the deciding question: on a board with
  no target-dependent play every arm's menu is identical to the previous head

## Not done

- A multi-card search into the library is not recorded as known (only the single-card pick is).
- A play that reaches payment short of its targets pays its sacrifice or discard before the stack refuses it
  (older than this change; undone before payment in the next batch), and Back from the Brink's exile cost stays
  paid when its mana then fails.
- A cost X defined through a count, a remembered or sacrificed card, or a sub-ability is still priced at X = 0.
- From the last review: an "X or less" target list keeps a cost static it could drop (an untested label where
  castable is true); Repeal beside Icefall Regent is still tagged castable at the unraised price (as on main);
  ARCHITECTURE.md and a test comment say "X = 6" for the Regent, whose mana value is 5.
- The per-target tests are not cached per menu build (about a hundred test payments with a target-reading static
  and a full board).
- The exploratory `PROPOSE_ACTIONS` block proposal does not carry the REQUIRED line.
- A legacy seat has no loop guard for a play whose payment keeps failing (the faithful seat's 30-failure guard).
- Forge's own AI opponent crashes on Turtles Forever (sweep fz11); it is the engine's, listed apart by the scan.
- The fake model's first-option policy loops a free Equip until the turn cap (sweep fz11, fz2); the cap is the
  design.

---
🤖 Generated with [Claude Code](https://claude.com/claude-code)

https://claude.ai/code/session_01J4VWxRtivDTJUgT4tiWgHz
