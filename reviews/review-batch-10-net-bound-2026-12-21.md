# Review: fix/payment-rollback aa13ea93, the net bound of a costed source (read-only, 2026-12-21)

VERDICT: MEDIUM (fixes with a worker)

- MEDIUM: the bound adds a source with one count and subtracts with a larger one. `bestManaOf` splits `Produced`
  on spaces, so a land making "Combo B R" (one mana of either colour; 410 scripts) counts 3 where the adding side
  counts 1. It is what is subtracted for the play's own card and, since f95eed56 in the PREVIOUS landing, for the
  permanents a "tap N" cost taps (`leastManaTappedByTapPart`). The bound can then be too low and a payable play
  whose test payment failed is dropped (Billiard Room's "{4}, {T}: Investigate" with a Signet, two Plains and {C}
  floating). The own-card subtraction is older than both landings; the tap-N subtraction is in batch 9.
- MEDIUM: no test covers the ReduceCost guard of `netSourceBound`.

Checked clean: abilities usable more than once keep the bound unlimited (no-tap costed abilities, counter
removal, sacrificing another card); no mana ability untaps a source; doublers and replacements keep unlimited;
count outputs are exact during a payment; Signet chains and filter lands sum to +1 each; no double subtraction
between the new rules; dropping an unpayable costed ability from the colour units cannot remove a colour the seat
can make now; the changed test expectation is right by the rule; nothing else reads the bound.

Correction after the fix (b68ca15e): on main and in batch 9 the adding side is the engine's estimate, which also
counts such a land as three, so adding and subtracting agree there; the mismatch came in only with
`netSourceBound` on this branch. Batch 9 does not have this corner.
