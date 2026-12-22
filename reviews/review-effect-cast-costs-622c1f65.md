VERDICT: LOW
HEAD: 622c1f65

Second pass over the whole branch: d89f9b6f..622c1f65 read in full, the rest as reviewed at d89f9b6f. No Java was run; "CONFIRMED" on Java means by reading. `python3 eval/tests/test_puzzle_baselines.py`: 41 tests, OK.

The five MEDIUM findings of the first pass are fixed. LOW 6, 8, 9 and 10 are fixed; LOW 7 is partly fixed.

[LOW] PlayerControllerLLM.java:3766  the rollback, run while an effect is resolving, also drops triggers already waiting
  scenario: GameActionUtil.rollbackAbility ends with stack.clearFrozen() and TriggerHandler.clearWaitingTriggers(). The menu path runs it between resolutions; this path runs inside resolveStack, where the stack is frozen and triggers are queued (TriggerHandler.java:273). An effect that casts two spells: the first is cast and its "whenever you cast" triggers wait; the second fails to pay; those triggers, either player's, are lost and the stack is unfrozen for the rest of the resolution. Spells already cast by the effect are safe: isCastFromPlayEffect skips the frozen stack (MagicStack.java:268).
  why LOW: the engine's human path calls the same rollback in the same place (PlaySpellAbility.java:700), the checkRestrictions exit already did, and it needs a failed payment.
  fix: none needed to merge. Say so in the comment, or raise it as an engine patch: the waiting list is private to TriggerHandler.
  confidence: CONFIRMED by reading; not reproduced.

[LOW] PlayerControllerLLM.java:3763  the new rollback has no test
  scenario: removing the call leaves every test green. The author found no scripted answer that reaches it.
  fix: try a throwing cost decision (LlmCostDecision.java:597, :1095 return "not paid" on an exception), or a cost added after the payability test (Conspire tapping the creature whose mana is needed).
  confidence: CONFIRMED (no test in the diff reaches it); the suggested inputs are PLAUSIBLE.

[LOW] GoldenChecksTest  the CreatureType and Opponent branches of announceType, and their clearing in forgetCounts, have no test
  fix: Selective Snare through to resolution with a named type; Bargaining Table activated once, then its ChosenPlayer read as null.
  confidence: CONFIRMED.

[LOW] eval/puzzles/puzzle_baselines.py:981  a retired puzzle whose replay passes this time stays a candidate
  scenario: PUZZLES.md says the tapes of PS_GRND and PS_WAR1 drift. After `run --baselines-only` they are candidates; if verify then passes, retire_unverified returns the record unchanged: status candidate, verified, with a stale no_verified_line flag. `freeze` then leaves it out, and the training guard loses its board.
  fix: before freezing v3, check that no candidate is left; re-run decide_status on a candidate that verifies.
  confidence: CONFIRMED by reading retire_unverified and cmd_verify; whether a tape passes is unknown. That freeze omits candidates is taken from the author's docstring.

Asked and found sound:
- Rollback arguments: `sa` is the object payment was built on, also when addExtraKeywordCost returned a copy, which the engine routine expects ("rolled back ability was copy"); `source` is the pre-move card, as the menu path passes.
- No double refund: payComputerCosts records no paid part, so refundPayment refunds only mana, once. The other side of that: a sacrifice, discard or life already paid is not given back, as on the menu path.
- playSaFromPlayEffect calls forgetX(tgtSA) after the rollback has put the host back, so the values are cleared on the card in its old zone.
- forgetCounts after a successful activation: only two activated abilities have AnnounceType. Bargaining Table's X is in its cost only (it draws one card), and A-Baba Lysaga's X is the sacrifice cost, while resolution reads Y (Sacrificed$CardTypes). Both are paid before the clear. The stack's copy does read the same host card, so a future activated ability that reads the chosen value at resolution would break; no card at this pin does.
- A successful spell cast never reaches the clear: the menu path clears only for isActivatedAbility, the effect path only when not played.
- v2 to v3: PS_AFR3, PS_GRND and PS_WAR1 are stored dropped, with no_verified_line, verification failed, and a line. `run --baselines-only` keeps the failed verification, so decide_status gives candidate + no_verified_line (or dropped, if the random rate is over the threshold). verify --write then drops them if the replay fails again. If the replay is stopped by the cap the record is written as read, a candidate, and the command exits 1.
- The draw is skipped for a copy being retargeted; `proposed` is consumed.
- The twelve-fight test goes red if the draw becomes "first legal"; chance of a false red is (1/3)^11.

SIMPLIFY: GoldenChecksTest: remove the doubled blank line after aTargetChosenAtRandomIsNotTheSeatsPick. Re-wrap the edited long lines PUZZLES.md:138 and ENGINE-PIN.md:76.
STANDARDS: none found.
NOT CHECKED: no Java was run, so neither the new tests nor the author's results are reproduced. Still open from the first pass: Nether Void's unless-pay ask reaching the seat; lookahead games reaching this path; a free redraw by cancelling at a cost ask after a random draw; random-arm tapes shifted by the draw (the suites are to be measured again at epoch 122).
