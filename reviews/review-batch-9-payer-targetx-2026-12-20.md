# Review: fix/known-library-cards 596222f7 and 0ac9b3f2 (read-only, 2026-12-20)

VERDICT: HIGH (fixes with a worker; see LEFT-OFF.md for their commit)

- HIGH: a target-defined-X play (Reflecting Mirror) that failed at one target was suppressed as a failed untested
  play although another legal target pays: the suppression key has no target. Fix: suppress per target, or never
  suppress such a play with several legal targets.
- MEDIUM: the payer fix missed the `tapTypeStep` branch of `seatCanPay` (a seat with Springleaf Drum paying an
  unless-cost on an opponent's ability).
- MEDIUM: `atEveryLegalTarget` tests "up to N targets" at one target, and takes the first untargeted part even
  when another part's target defines X: both must be untested, not castable.
- MEDIUM (older than the branch): on the "paid but the stack refused it" branch the own-{T} card stays tapped;
  and `payComputerCosts` never fills `paidCostParts`, so only mana is refunded after a failed or refused payment:
  parts paid before the failure (sacrifice, discard, exile, life) can be lost for nothing. Minimal fix here (the
  untap); the rest is recorded as an open defect.
- LOW: no caching of the per-target tests per menu build; a doc sentence.

Checked clean: the extra untap restores only a card this payment tapped, silently (no untap trigger, as the
engine's own refund); targets are reset in `finally` under PRICING_FOR_SNAPSHOT; the bound never drops a play
payable at some legal target; the stale tap was a real bug on main.
