# Review: fix/known-library-cards f95eed56, mana beside a tap part (read-only, 2026-12-20)

VERDICT: HIGH (fix with a worker; see LEFT-OFF.md for its commit)

- HIGH: `tapPartsPayable` tested the tap part against the ability's activating player, not the payer. An
  unless-cost the seat pays on an opponent's ability (Reservoir Kraken, Charismatic Conqueror) then counted the
  opponent's battlefield and was forced to decline: a legal option hidden. Fix: pass the payer through.
- MEDIUM: no test where the greedy plan fails beside the tap part while another plan pays (must stay offered,
  untested); `bound -= 99` left the tests green. Tests being added (also Sol Ring and a sick mana creature as
  tap candidates).
- LOW: a Javadoc left dangling above the new method; a null check to inline.

Checked clean: `leastManaTappedByTapPart` is a true lower bound on mana lost (the N least terms of the same
estimate the bound sums), so the bound stays a true upper bound and only a truly unpayable cast is dropped; a
greedy plan that fails beside while another pays stays an untested offer; the real payment reads the same plan as
the test; no model ask under pricing; the hand's castable tag and the menu share `seatCanPay`.
