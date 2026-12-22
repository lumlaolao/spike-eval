VERDICT: CLEAN
HEAD: 0bc7585b

Fourth pass, on the whole branch. Nothing Java was run; the checks are by reading the committed files.
The finding of 0e505ae0 is fixed: playStackWithCounts pays with LlmCostDecision, and the javadoc, ENGINE-PIN.md and the
ownership row say so. No open findings from the earlier passes, and none new in this diff.

Lost, unparsed or short cost answer on this path (LlmCostDecision without offerCancel):
- cancellable is false, so mayCancel() is false and offer() sets seat.offerCostCancel to false. Every costUnanswered call
  needs mayCancel(), the ask's canCancel or playMayCancel, so none is reached here and costUnanswered stays false.
- playMayCancel is set only in playChosenSpellAbility and is cleared there in a finally; this path neither sets it nor
  leaves it set. passAfterLostCost is set only there too.
- costCancelled is set false by offer(), and no CANCEL is offered, so it is not left true.
- lostCancel() reads costUnanswered, which playChosenSpellAbility clears on its exits, so a stale value from an earlier
  play does not refuse this payment.
- The answer taken is the first legal cards, logged ("cards-for-effect(unparsed)"): a fixed legal option, as for playNoStack.
  The effect's cast is already under way, so there is no menu to go back to.

Test: theCardsThatPayForACountOfASpellCastByAnEffectAreTheSeats can fail. Three white cards for a count of two leave a
real choice, and it asserts the two named are exiled and the third stays in hand.

SIMPLIFY: optional, as noted on 0caaf698: offerCheck and payableCounts hold two copies of one scan.
STANDARDS: none found.
NOT CHECKED: any Java run, including the acceptance run and the author's "fails with AiCostDecision restored"; the text of
  docs/STANDARDS.md. Outside this diff and unchanged by it: an effect cast that announces no count is still paid through
  ComputerUtil.playStack with AiCostDecision for non-mana costs, as the ownership row records.
