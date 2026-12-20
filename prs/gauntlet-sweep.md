fix(seat): a wider free sweep, and the X, target and ask defects its first 320 games found

## What

- **A wider free sweep.** `eval/gauntlet_decks.py` draws random decks from the 29,778 eligible cards of the pinned
  engine (the keyword gauntlet covers 564) and `GAUNTLET_DECKS=<dir>` plays them through the gauntlet's machinery:
  fake model, no cost, read by `gauntlet_scan.py`. The scan lists the Forge AI opponent's own exceptions apart.
- **An X paid by a non-mana cost is asked among the values that can be paid** (Sickening Shoal: "exile a black card
  with mana value X"; Osgir and Bosh: a mana X plus "sacrifice an artifact with mana value X"). It was announced as
  0 or as the engine's maximum, about two billion, and the cast with no payable X was on the menu.
- **An X that counts targets is capped by the legal targets** (Release the Gremlins).
- **A cast is offered only if every required target group has a legal target**, a modal spell only with enough
  such modes, and the mode ask leaves out modes that cannot be targeted. Before, only the first group was checked:
  Animist's Might, Felling Blow, Stolen Uniform and a Plow Through mode were offered, paid for and refused.
- **A target that depends on X does not hide the cast**: targets are counted at each payable X, the mana is priced
  at the least X that has one, and a cast dropped for its X forgets that X. Entrancing Melody ("target creature
  with mana value X") had been hidden whenever no creature had mana value 0; Lazav's {X} ability likewise.
- **Before any cost is paid, a cast with a required target missing is dropped** and the seat is asked again with a
  note saying which part had no target. The count reads the spell being cast, so a promised gift counts.
- **Three ask texts tell the truth:** a type ask says it names a type, not a card; an exact-count pick with a cancel
  row says the cancel row goes alone; the note after a dropped cast says nothing was paid.
- **The game line counts the asks a held untested play caused** (`untested_held_asks_a/_b`), and the untested list
  tests a mana X with a non-mana part at every X.

Harness epoch 112; answer tool v32.

## Why

Both of yesterday's menu defects were found by reading free games, so the free games were widened. The first 320
games over 1,600 new cards found four defect classes, each a loop in waiting for a paid game: one game asked the
same unpayable Shoal 7,270 times, another the same untargetable Stolen Uniform 1,470 times.

The reviews and the stored puzzle lines then found what the fixes themselves broke or exposed, before anything
landed: a modal spell with an X-dependent target hidden (review), the stale X of a dropped cast hiding it from the
next menu (review, confirmed by a test), and a gifted spell whose chosen target was a player dropped as untargeted
(the replay of rules-RP_475).

## Evidence

- acceptance @ 67cc349b: OUT=evidence/gauntlet-sweep 23/23 stages PASS, 1482 Java, 1833 Python
- every pin unchanged: seed 42 floor A/108/1828, random A/55/365; commander seed 5 B/51 and C/37
- the sweep, 4 blocks of 40 decks (seeds fz1 to fz4), random then first-option policy, defect lines before the
  fixes and on the final code: fz1 95 and 3,240 to 1 and 0; fz2 18 and 434 to 0
  and 3; fz3 15 and 62 to 5 and 2; fz4 15 and 2,965 to 3 and 4 (320 games; no seat-side failed payment or failed
  target is left)
- what remains in the sweep is the fake model's own limit (it names a card for a type, splits with zeros, picks the
  cancel row with others) and one game capped while the first-option policy answers yes to "repeat?" for ever
- the keyword gauntlet, three arms of 29 games: 0 defect lines and 0 untested tries failed in each
- each fix has a test seen red first: GoldenChecksTest (3 X tests), MenuTruthTest (the two target-group tests, the
  two X-target tests, the dropped-X test, the pricing test, the gifted-cast test), AnswerToolTest (2),
  test_gauntlet_scan.py, test_gauntlet_decks.py
- puzzle lines replayed at epoch 112 on all five suites: rules-sample 36, hard-gen 116, hard-gen2 236, hard-gen3
  68 with 0 failed; forge-builtin 30 replayed, 2 failed (forge-PS_WAR1 as before, forge-PS_GRND: see Provenance).
  The replay first failed rules-RP_475 on 0e450eca, which is how the gifted-cast defect was found

## Provenance

`HARNESS_EPOCH` 111 to 112; `AnswerTool.VERSION` v31 to v32 (the ANSWER line of two ask kinds). Additive game-line
fields `untested_held_asks_a/_b`. New: `eval/gauntlet_decks.py`, `GAUNTLET_DECKS`. forge-PS_GRND's stored line no
longer replays: its first menu now has Lazav's {X} ability, a legal play that was hidden; the line is to be
re-recorded (about three hours of free search).

## Review

- review @ 390c1948: LOW (the two X fixes; its low notes fixed in 25763d24)
- review @ d70ba909: HIGH: a mode or part whose target depends on X was counted at X = 0 and hid the cast (Confront
  the Past); fixed in f48aa9c2 with tests
- review @ f48aa9c2: HIGH, plausible: a dropped cast kept its X and the next menu hid it; confirmed by a red test
  and fixed in 0e450eca
- review @ 0e450eca: LOW (a misplaced comment)
- review @ 8833c462: LOW: the target ask reads its count without the gift, so it offers "No target" on a gifted
  Wildfire Howl, and that pick is then dropped with a misleading note; nothing is paid. Under Not done

## Not done

- The target ask (`ensureTargetsSet`) reads the number of targets before the optional costs count (review above).
- An X spell that was cast, returned to hand and is cast again: whether its old X is forgotten is not tested.
- forge-PS_GRND's line is not re-recorded; forge-PS_WAR1 still fails (the random arm's even damage split).
- The random arm can pick a cancel row together with other rows; the fake model cannot name a type.
- `GoldenChecksTest.disciplesExileModeMakesThatPlayerLoseOneLife` and two `ProposeActionsTest` cases fail when
  their class runs alone and pass inside acceptance.

---
🤖 Generated with [Claude Code](https://claude.com/claude-code)

https://claude.ai/code/session_01J4VWxRtivDTJUgT4tiWgHz
