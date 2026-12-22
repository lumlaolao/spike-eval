fix(seat): effect casts, random targets and announced choices are right, with suites v3

## What

- **A spell the seat casts by an effect is the seat's to pay for.** Cascade, suspend and "you may cast it" went
  through the engine's routine, which lets Forge's AI decide: which creature Village Rites sacrifices, and
  whether the cast happens at all (under Nether Void a Lightning Bolt with one Mountain was refused, to keep mana
  for a tax the seat may choose not to pay). The seat now decides every cost part, the cast is refused only when
  the rules refuse it, and a payment that fails is rolled back.
- **A target "chosen at random" is drawn**, as the card says and as the engine's human path does (ten cards:
  Scab-Clan Giant's fight, Goblin Polka Band). The seat was asked to pick it.
- **A number, creature type or opponent a cast announces is asked** (six cards: Liquid Fire's "choose a number
  between 0 and 5"). The step was missing from the seat's cast path, so the spell was cast with none.
- **A play that is not made forgets what it announced**, and what it announced goes with the card to the stack
  on every cast path.
- **Suites v3.** These fixes change what the seat is asked, so the harness epoch is 122 and every suite's free
  arms were played again and frozen as v3 with their lines replayed. v2 (epoch 121, one day old, no recorded run)
  is removed; v1 stays for the recorded runs. `verify --write` keeps a puzzle retired in the last version in the
  suite.

## Why

Left open by PR #515 (its "Not done") and found by reading the same path: each has a test that fails on main.
The owner rule is that Forge's AI never decides for the seat and a legal action is never refused.

## Evidence

- acceptance @ @@SHA9@@: OUT=/tmp/claude-0/s/443346542116/scratchpad/acr/@@OUT@@ @@N@@/@@N@@ stages PASS, @@J@@ Java, @@P@@ Python
- @@FLOORS@@
- Tests that fail on main: Village Rites cast by an effect ("the seat was not asked which creature to
  sacrifice"); Lightning Bolt under Nether Void ("the cast the seat chose was refused"); Scab-Clan Giant ("the
  seat was asked to pick a random target"; twelve fights must not all take one creature); Liquid Fire ("the seat
  was not asked the number").
- Zero-model canaries unchanged: floor A/108/1828, random A/55/365; commander seed 5 B/51 and C/37.

## Provenance

HARNESS_EPOCH 121 -> 122. Suite files: five v3 manifests and line records replace the v2 ones; the benchmark
version hash moves with them. No paid game was played. @@BUILD@@

## Review

- review @ @@SHA9@@: @@REVIEW@@

## Not done

- No test reaches the effect-cast rollback (no scripted answer makes a cost decision fail there) or a copy with a
  random target; the creature-type and opponent branches of the announce step are untested.
- forge-PS_AFR3 still has no reference line.
- The floors are good for epoch 122 only (PUZZLES.md, "Suite versions").

🤖 Generated with [Claude Code](https://claude.com/claude-code)

https://claude.ai/code/session_01J4VWxRtivDTJUgT4tiWgHz
