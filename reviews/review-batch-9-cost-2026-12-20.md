# Review: fix/known-library-cards 22fe4128, the granting-card costs (read-only, 2026-12-20)

VERDICT: MEDIUM (fixed in 1c476309)

- MEDIUM: Hankyu with no aim counter (its state after equipping and after every use) is payable by the engine's
  canPay and offered; the new branch refused it, so the offered play still never paid. Fixed: paid with an empty
  counter table; the test asserts canPay first and was seen red.
- LOW: the tap branch's comment claimed the mana payment could not tap the granting card; mana is paid first.
  Fixed: a granting card in this payment's mana plan is refused, and the comment says what holds.
- LOW: the exile branch checks the zone type, not the payer's own zone (matches the engine's canPay; no reachable
  bad payment found). Not changed.
- LOW: two of the five tests are pins of inherited behaviour; negative cases missing for the exile checks.

Checked clean: every real script with the suffix (Exile 1, Sac 7, SubCounter 1, tapXType 1, Unattach); no skipped
choice; no model ask in the new branches; the seat's cost class does not run on a lookahead copy.
