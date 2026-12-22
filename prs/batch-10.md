fix(menu): untested plays are bounded by the mana the seat can really make

## What

A model seat is offered a play as "untested" when its test payment failed but it is within the mana bound. The
bound gave up ("unlimited") in three common situations, so nothing was dropped there: in free sweep games 215
untested tries failed, about 210 of them with the bound unlimited and usually with no untapped mana at all. Each
is a decision a model spends on a play that cannot be made.

True bounds now (a play is dropped only when no payment with mana abilities and the pool can pay it now):
- **A mana ability that only converts mana** (a fixed mana cost at least its fixed output: Urn of Godfire, "{2}:
  add one mana of any colour") is left out of the total; while one is usable the colour check is skipped. A static
  that reduces ability costs (Power Artifact, Zirda) turns the rule off; an ability that nets mana stays unlimited.
- **A land Aura's extra mana** (Wolfwillow Haven, Utopia Sprawl) counts once per land that is the seat's and
  untapped, not as unlimited; an opponent's Aura counts nothing. Global doublers and replacements stay unlimited.
- **A source of a chosen colour** (Coldsteel Heart) is read as its chosen colour.
- **A mana-costed source beside pool mana** (a Signet, Guild Globe) counts its net output once (Signet +1, Globe
  0), not as unlimited; and a costed ability whose other costs cannot be paid (a tapped Signet) lends no colour.
- What "payable" means for the bound is written down: payable now. A play that first needs another play (an untap
  ability, a ritual) comes back on the next menu; a test walks Forest, Utopia Sprawl and Arbor Elf step by step.

Also:
- **A play short of its minimum targets is undone before anything is paid** (a backstop behind the menu's own
  check, reachable after splice re-targeting or a late mode choice); the seat's note says nothing was paid.
- **An "X or less" target list is checked at the most X** when deciding whether a cost static can apply, so a
  graveyard-targeting X spell beside Terror of the Peaks is castable, not untested (carried from the last review of
  the previous landing).

- **The fake model answers a required block**: on a blockers ask carrying the REQUIRED line its first-option and
  random policies send a block (the next pair after each refusal), so sweeps stop showing two lost decisions that
  were the fake model's doing. Asks without the line get the old answers.

The zero-model arms never see untested plays; their menus do not change.

## Why

Cost and truth of the menu: a failed untested try is a paid call for nothing, and the owner's rule is that a legal
action is never hidden, so each bound had to be a true upper bound. Found by reading every failed untested try of
sweep blocks fz9 to fz17 on main.

## Evidence

- acceptance @ 9a74f4b6: OUT=evidence/batch-10 TIER=full 23/23 stages PASS, 1808 Java, 1929 Python
- every pin unchanged: seed 42 floor A/108/1828, random A/55/365; commander seed 5 B/51 and C/37
- each bound has a test seen red first from a real sweep position, and an escape test showing the play is still
  offered when it can be paid (MenuTruthTest); the reducer guard was seen red by breaking it
- the keyword gauntlet, three arms of 29 games: 0 defect lines, 0 untested tries failed
- the sweep, 7 blocks of 40 decks (fz1, fz2, fz9, fz10, fz12, fz14, fz15), random then first-option policy:
  560 games, 2 defect lines, both "no finished game" in games
  batch 9 also did not finish: the first-option fake model repeats Kindle the Carnage and copies Chain of Smog
  without end
- failed untested tries in those blocks, before and after: 201 on batch 9 and 6 now in the six blocks both ran
  (fz10 alone 180 and 1); fz14, which batch 9 did not run, has 6
- puzzle lines replayed at epoch 119: rules-sample 36 and hard-gen 116, hard-gen2 236, hard-gen3 68 all replay; of
  forge-builtin 2 do not (PS_GRND and PS_WAR1, re-recorded in the next landing)

## Provenance

harness-epoch-119 (was 118): the menu a model seat sees changes (fewer plays offered untested; the hand's castable
tags follow), and one note is new. No JSONL field changed.

## Review

- review @ f0917747 (the pre-payment undo): MEDIUM (reach overstated: it is a backstop; the epoch), LOW; fixed in
  b0d2acec and 18d6b9c9 (`reviews/review-batch-10-rollback-*`)
- review @ ee814323 (the bounds): the reviewer rated one finding HIGH (an untapper makes "once per land" false);
  it assumed a non-mana ability could be used while a spell is paid for. Settled by a test of the legal sequence
  (de8a093d): every step is on the menu and the spell returns once the mana floats. MEDIUM (no test of the
  reducer guard): e78ca60d (`reviews/review-batch-10-mana-bounds-*`)
- de8a093d, e78ca60d, e4765138 and 18d6b9c9 were read by the author's session only
- aa13ea93 (the net bound of a costed source): review: two MEDIUM (the bound subtracted a land making
  one mana of either colour as three while the new net bound added it as one; no test of its reducer guard); fixed
  in b68ca15e, which the author's session read (`reviews/review-batch-10-net-bound-*`)

## Not done

- Counter-spending sources (6 failed tries in the sweeps) are not bounded.
- Back from the Brink: a failed mana payment after its exile cost leaves the card exiled (needs a snapshot restore
  or an engine patch).
- A game in progress has no spend stop and the per-turn cap counts play decisions only (written up for the owner
  in `reviews/review-batch-10-rollback-*`).
- A multi-card search into the library is not recorded as known.

---
🤖 Generated with [Claude Code](https://claude.com/claude-code)

https://claude.ai/code/session_01J4VWxRtivDTJUgT4tiWgHz
