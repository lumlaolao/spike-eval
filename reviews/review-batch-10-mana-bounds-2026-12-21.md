# Review: fix/payment-rollback 644f66a4, e25456f3, ee814323, the mana bounds (read-only, 2026-12-21)

VERDICT (the reviewer's): HIGH. My reading of that finding: not a hidden legal action; being settled by a test.

- The finding: "once per untapped land" is false when the seat has an untapper (Forest with Utopia Sprawl plus
  Arbor Elf: tap for 2, untap, tap again for 4; the bound says 2, so a four-mana spell whose test fails is
  dropped). The reviewer notes the same gap exists on main for a plain Forest plus Arbor Elf.
- My reading: only mana abilities can be activated while a spell is paid for. The Elf's untap is its own play
  through the stack, so the four-mana cast is not legal at that moment; the legal sequence is separate menu plays
  (tap by hand, activate the Elf, tap again, cast). What must hold: each step is on the menu when legal and the
  spell appears once the mana floats. A worker is writing exactly that as a test; if the spell does not come back,
  that is the defect.
- MEDIUM: no test covers the reducer guard of `convertsOnly` (Power Artifact, Zirda) or its X and Phyrexian
  exclusions. Tests being added.
- LOW: Dawn's Reflection (`Card.EnchantedBy`) falls back to unlimited (safe); a usable converter skips the colour
  check even when it cannot be fed (offers more, never fewer); the landing needs the epoch moved (119).

Checked clean: reducers of ability costs turn the converter rule off (Type Ability and Zirda's form); riders
disqualify a converter; global doublers and replacements keep unlimited; who gets an Aura's mana; the chosen colour
is read as the engine reads it; the bound is read only for the untested list and logging, never by an arm, so the
pins cannot move.
