# Review: fix/known-library-cards a905b5dd (read-only, 2026-12-20)

VERDICT: MEDIUM (fix with a worker; see LEFT-OFF.md for its commit)

- MEDIUM: after the second failure of a many-target play the seat was told it stays on the menu while it had been
  held back.
- MEDIUM: that second-failure rule hides a play the seat could still pay with another target set (Builder's Bane
  at one target). It collides with "a legal action is never hidden". Decision: the rule is removed; a many-target
  play is never held back; the note names the failed set.
- LOW: the bound could be priced at a candidate the spell cannot target (a shroud creature); a Type branch the
  engine does not have.

Checked clean: the statics are read from the zones the engine's adjust reads; the requirement copy can only
include extra statics (extra tests, nothing else); Icefall Regent with two targets is untested, alone with the
unraised mana it is dropped; the no-target shortcut is taken only when that price is the highest any target
costs; Ajani's Response with one tapped target is castable and the mixed case is still pinned untested;
`effectCostPaying` is restored in finally; about a hundred test payments per menu build at worst.
