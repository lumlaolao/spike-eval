# Review: fix/known-library-cards c74e38d4 (read-only, 2026-12-21)

VERDICT: MEDIUM (not fixed in this landing; carried to the next batch)

- MEDIUM: `someTargetNamed` now keeps the static for every targeted spell whose target list reads an unannounced
  X, also for "X or less" lists where the old most-X check was exact. Effect: beside a target-reading cost static
  that the spell can never target, such a spell is priced at its dearest set and can be labelled untested for a
  model seat when the raise is not payable (Agadeem's Awakening at 2 life beside Terror of the Peaks). Never
  dropped; an arm is still offered it.
- LOW: the Repeal test asserts the classification, not a menu outcome (Repeal beside the Regent is still tagged
  castable and costs {2} more aimed at the Regent: as on main). The docs and the commit say "X = 6" for Icefall
  Regent; its mana value is 5.
- LOW: for an arm "some" can be true when no legal set pays (more than 24 candidates, a second mandatory part
  empty); one failure removes it for the window. A play that pays only with two target-read reductions together
  tests as "none" for an arm.

Checked clean (the question that decided the landing): on a board with no target-dependent play the new code is
never reached, the candidates and their order come from the same loop, and every arm's menu is identical to the
previous head; for a model seat every refusal leads to untested, never to dropped; raises are placed together;
targets and X are restored in finally under PRICING_FOR_SNAPSHOT; each new test turns red without its fix.
