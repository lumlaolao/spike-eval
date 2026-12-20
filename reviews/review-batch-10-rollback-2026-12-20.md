# Review: fix/payment-rollback f0917747, and a reading of the turn cap (read-only, 2026-12-20)

VERDICT: MEDIUM (fixes with a worker)

- MEDIUM: the seat reads a new note on this path; the landing needs the harness epoch moved (119 at landing).
- MEDIUM: the claim overstated reach. Every menu play already passes the same target check in `carryOut` before
  anything is paid; the new branch is a backstop for splice re-targeting, a Charm whose modes are chosen late, or
  a minimum count read differently after `moveToStack`. Say so; test one of those paths.
- LOW: the added line in test_match_review cannot turn it red; `dropModes` missing on two refusal branches.

Checked clean: the new check can only refuse what the stack would refuse; nothing between it and the stack add
sets targets; a target sacrificed as the cost still passes; the refusal is counted as before; scanners match each
log form once.

## The turn cap (for the owner; nothing changed)
- The per-turn cap (500 for the faithful seat) counts play-menu asks only (`playDecisionsThisTurn`,
  PlayerControllerLLM.java ~4356), and the 30-failure loop guard counts only cancels and failed plays in one
  priority window.
- Nothing bounds confirm or target asks inside a resolving spell (Chain of Smog: "that player may copy this
  spell", the seat and Forge's AI copying back and forth). The only bounds are the per-game call budgets (10,000
  smart and 10,000 fast calls a seat), the wall-clock cap (`--cap-minutes`, 120 by default), and the provider's
  own credit. `--budget-usd` is checked only between games, so it does not stop a game in progress.
- The engine draws only for a stack over 999 items or a repeating mandatory trigger; optional loops are not
  detected.
- Smallest truthful bound: count every model ask of the turn against the existing per-turn cap; past it each hook
  takes its existing fixed legal option (for an optional confirm, "no") and logs it. The cap's value and whether
  to apply it this way are the owner's decision.
