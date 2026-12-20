# Review of fix/answer-routing at d2e7d09a (read-only, 2026-12-20)

Verdict BLOCKER (stamps), two HIGH, two MEDIUM, one LOW. A worker is on all of them (started 08:35 UTC).

- BLOCKER: answer-tool-v32 and harness-epoch-114 unchanged though the model reads three new texts and lost
  decisions end differently. Planned for the landing: answer tool v33, epoch 115, `versions.py --write`.
- HIGH: a lost emerge/offering sacrifice returns an empty pick; the engine only skips the reduction, so with mana
  for the unreduced cost the spell is cast with no sacrifice. The test passes only because 6 Islands cannot pay 7.
- HIGH: a lost cost that cancels goes through "[ROUTER] play: FAILED to pay": counted twice on the sheet, flagged
  by gauntlet_scan, the play marked failed, the seat told the engine refused its payment.
- MEDIUM: the null "cancel" of a lost ability-to-play ask reaches PlayEffect (a mandatory cast skipped) and
  DiscoverEffect (card to hand); the caller is picked by stack-frame name.
- MEDIUM: refusing `yield` on a play costs a model that fills it by habit the play after two invalid tries; an
  unknown keep_untapped handle refuses a PASS where the field has no effect. Change: apply the play, say truthfully
  the yield was not recorded.
- LOW: PLAN_THEN_ANSWER says the plan is recorded when set_plan was refused; two stacked javadocs.
- Lost cost picks that still pay while cancellable: `cards-for-effect(unparsed)->firstN` (every LlmCostDecision
  `ask`/`askValid` cost: exile, remove counters, discard, return, tap, reveal, collect evidence, forage, put to
  library), the short-pick firstLegal in `ask`, the counter-kind kinds[0]. `askCostOption` is clean.
- Checked clean: the split cancels (before payment, targets/modes/X reset, no loop), the sacrifice-cost cancel
  condition, the copy keep map, legacy profiles unchanged, no new gauntlet defect lines (and so no free coverage
  of these paths: the fake model never loses these answers).
