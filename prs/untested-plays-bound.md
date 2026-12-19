fix(menu): untested plays need a real mana assignment, and a failed one waits for the mana to change

## What

After the four landings merged, the free keyword gauntlet failed on main: the "untested" plays a model seat is
offered (a cast the harness's greedy test payment rejects but a bound on the seat's mana allows) were far too many,
and one that failed was offered again in the same state until the window's loop guard.

- **The bound is an assignment.** Each coloured symbol of the cost needs its own unit of mana from a source that can
  make that colour (hybrid either half; Phyrexian none; generic any). It is exact for what it models (checked against
  brute force over 600 random instances) and sound: where mana can come from somewhere the count cannot see (a
  repeatable mana ability, a mana ability in hand, a "whenever a land is tapped for mana" trigger such as Utopia
  Sprawl, a replacement effect) there is no bound and the play is offered.
- **A failed untested play waits.** It leaves the menu until the seat's mana state changes (the turn, the floating
  pool, the untapped mana sources). The seat is told so in plain words, and the window is asked, not passed, while a
  play is held back, so the seat can make the mana with a mana ability on the menu; the play then returns and can be
  cast. The key names the card, its cost, its face, its zone and what lets it be played.
- **Its failure has its own log line and counters** (`untested_tried_a/_b`, `untested_paid_a/_b`), so a paid game
  shows whether the offer earns its place. A normally offered play that fails to pay keeps the old defect line.
- **The gauntlet is in the gate.** A third of it (every third deck, 10 games) is a new stage of the full acceptance
  tier, which must scan every game its stride implies; the scan fails on any untested failure repeated in the same
  state. Harness epoch 110.

## Why

On main at 48a7d7e6 the default-policy gauntlet logged 1,740 failed payments in 29 fake-model games (58 windows of
30 identical tries), the random policy 75. The acceptance run had passed: nothing in it plays a model that keeps
choosing the first option against a menu with untested plays on it. The old bound asked only that some source made
each colour, so a double-red spell was offered with one Mountain.

## Evidence

- acceptance @ 31036a5d: OUT=evidence/untested-fix 23/23 stages PASS, 1460 Java, 1828 Python
- the whole gauntlet on the final head: default policy 29 games, 0 defect lines, 80 untested tries failed, exit 0; random policy (seed s20261219) 29 games, 0 defect lines, 60 untested tries failed, exit 0
  (before: 1,740 and 75 failed payments, and both runs failed)
- every pin unchanged: seed 42 floor A/108/1828, random A/55/365; commander seed 5 B/51 and C/37
- puzzle lines replayed at epoch 110 on all five suites (rules-sample 36, hard-gen 116, hard-gen2 236, hard-gen3 68:
  0 failed; forge-builtin 30 replayed, 11 failed, the same 11 as at every epoch since 101). They were replayed on the
  build of 080a6d24; the commits after it change only what a model seat is offered, and the arm that replays a line
  never has untested plays on its menu (`menuSpells` returns early for it)
- full-tier wall time with the new stage: about 400 s (300 s before)

## Provenance

`HARNESS_EPOCH` 109 to 110 (the menu a model seat sees). Additive game-line fields: `untested_tried_a/_b`,
`untested_paid_a/_b`. A new acceptance stage, `gauntlet` (23 PASS lines in a full run).

## Review

- review @ 31036a5d: LOW (a fresh reader, read-only, on the commits after 080a6d24; the first review of 080a6d24 was MEDIUM
  and its items are fixed in those commits). Two low notes, both under Not done

## Not done

- The bound is a relaxation: some offered tries still fail (80 in the default gauntlet, 60 in the random one), each
  once per mana state. The count is higher than before the review fixes because the seat is now asked, not passed,
  while a play is held back, and the first-option fake model then floats a mana and tries again in the new state.
- A held play makes every window of that turn whose menu is only land taps an ask instead of a pass, also when the
  payment failed for a reason other than mana: model calls, not correctness, bounded by the turn. Not counted yet.
- No test covers the may-play source's name in the suppression key (the zone part is tested).
- No Java test covers a rolled-back card coming back with a new id; the random gauntlet does.
- No paid game has shown how a real model uses the offer.

🤖 Generated with [Claude Code](https://claude.com/claude-code)

https://claude.ai/code/session_01J4VWxRtivDTJUgT4tiWgHz
