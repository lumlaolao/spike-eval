# Review: fix/known-library-cards e2c0c46e (read-only, 2026-12-21)

VERDICT: MEDIUM, with a regression for the zero-model arms that I rate HIGH (fixes with a worker)

- The zero-model arms (random, first, pass, script, search) draw from the tested list only; they have no
  untested list. A target-dependent play that is not payable at every legal target, or has a multi-target part,
  is therefore absent for them where main offered it (baselines move; a stored puzzle line can be lost). Rule
  being built: an arm is offered such a play when it is payable at some legal target, in its old list position.
- MEDIUM: `someTargetNamed` checks the target list at X unset and one high X; an exact-X list (`cmcEQX`: Repeal
  beside Icefall Regent) never shows the host, the static is dropped and the play is tagged castable. Keep the
  static when the target list reads an unannounced X.
- A multi-target part need not be untested: the engine applies each cost static once per spell, so the dearest
  price is the untargeted price with every kept raise; castable iff that pays.
- LOW: `getAnnouncementBounds` ran outside the try; no test for the kept direction.

Checked clean: only the X field is changed and it is restored in finally; no target is set; the match reads
ValidTarget as the engine does (controller and host of the static); the two new tests turn red without the fix.
