# Fix list for feat/seat-restrictions (reviews of 3208142e and 5a318282, 2026-12-19)

Line numbers are from those commits; re-find with grep. Each fix: test first, seen red (a compile error is not red).

## A. The offered "untested" plays (mightPay)
A1 MEDIUM. A failed try does not undo delve or improvise. The real payment (`super.payManaCost` ->
   ComputerUtilMana.calculateManaCost(test=false) -> CostAdjustment.adjust(test=false)) exiles the delved cards
   (engine CostAdjustment ~260-279) and taps improvise artifacts (~369) BEFORE any mana source is tapped, and
   GameActionUtil.rollbackAbility (~953-1024) only untaps convoke creatures. Since untested plays are the ones the
   payment is expected to miss, a model that picks Treasure Cruise loses its graveyard and keeps the card.
   Fix: keep a spell with delve, improvise, convoke or TapCreaturesForMana (any cost adjustment that spends a
   resource other than mana before the payment) OUT of mightPay: it stays logged as unpayable by test, with its own
   reason in the log line. Test: Treasure Cruise with a full graveyard on a board where the test payment fails is
   not offered; the graveyard is untouched.
A2 LOW. `menu_unpayable_a/_b` counts every card the seat simply cannot afford, once per window, so it carries no
   signal and logs a line per card per window. Count (and log) only the plays the test payment rejected AND the mana
   bound allows (the mightPay set, plus the A1 exclusions under their own reason). Keep the field names; say in
   ARCHITECTURE.md what they count now. Update the tests that pinned the old count (Serra Angel with one Plains is
   NOT counted).
A3 LOW. A `concede: true` sent together with an option drops the option silently: log one `[ROUTER]` line naming the
   dropped option.

## B. pay_with
B1 LOW. In `payManaCost`, the life-check failure branch (the mana was paid, then the life payment fails and the mana
   goes back to the pool) never undoes the sources `pay_with` tapped: they stay tapped with their mana floating. Undo
   them there exactly as the mana-failure branch does (`grep -n "payWithDone" LlmSpikeGui.java`).
B2 LOW. A named source whose mana ability cannot be undone (a painland's damage, a Treasure's sacrifice, a trigger on
   tapping) is tapped first and, if the cast then fails, the damage or sacrifice stands. Do not refuse such sources
   (a player may tap them); say so in one clause of the `pay_with` description ("a source's own cost or damage is
   paid even if the play then fails") and keep the existing "cannot be undone" log line. If the description changes,
   AnswerTool.VERSION moves (v27/v28 -> next) with its mirror eval/tooluse/answer_tools.json and its acceptance pin.
B3 TEST. PayWithTest.aFailedCastLeavesTheNamedSourcesAsTheyWere never asserts that pay_with actually tapped the
   Plains before the failure (it would pass if payWith silently skipped): assert the `[ROUTER] pay_with` use or the
   used counter. Add a case with mana floating before the play (restored after a failed cast).

## C. repeat
C1 MEDIUM. Scorers count repeated iterations as fallbacks. Each repeat iteration's play row and each reused sub-ask
   is tier `auto` with a fallback such as "play(repeat 2/5)". eval/aggregate.py `summarize_fallback_gate` (~1195)
   counts every `auto` row against DEFAULT_MAX_FALLBACK_RATE = 0.10 (exit 2), and eval/defect_analyzer.py (~332-340)
   lists them as fallbacks. Only match_review.py knows the `repeat` field. Skip rows that carry `repeat` in both
   (they are the seat's own choice, carried out), and count them separately. Tests in test_aggregate.py and
   test_defect_analyzer.py: a game with a 20-iteration repeat does not trip the gate; a real auto fallback still does.
   Also check the `repeat-wait` window rows are not counted by aggregate or defect_analyzer as skipped windows.
C2 MEDIUM. Sub-ask reuse can decide for the model. `ask()`'s reuse block hashes kind, what, bounds and ordered
   labels, not the prose; `spec.check` only checks form. A yes/no or optional-cost ask whose deciding fact is in the
   prose ("pay 2 life?" at 20 life, then at 3) is answered as before. Fix: the hash covers the WHOLE question text
   the model would be shown for that ask, with nothing stripped (so any changed number ends the repeat and the seat
   is asked), and labels must carry the handle of the object they name (check whether target and choice labels
   include handles: if two same-named creatures give identical labels, the option lists must still differ by handle,
   or reuse is off for that ask). REPEAT_RULE's promise "as soon as anything differs" is then true. Test in
   RepeatTest: a looped activation with a yes/no ask whose text changes between iterations ends the repeat before
   the second ask.
C3 LOW. `repeatNext`'s stack check keys the loop's own objects by host card id plus description. A spell cast from
   hand (a different copy each time) or a trigger from a new token has a new id at iteration 2, so such repeats stop
   at 2. Key the seat's own loop objects by card NAME plus description. Test: `repeat: 3` on a spell with three
   copies in hand (pick a cheap instant and enough lands; the play key must match across copies: check what
   `failedPlayKey` gives for two copies) is asked once and casts three.
C4 LOW. pay_with plus repeat: the check requires every named source untapped, including sources iteration 1 never
   needed. Check only the sources iteration 1 actually used; if those are not all untapped the repeat ends before the
   iteration (the seat is asked and can name sources again). Test it.
C5 LOW. The repeat continues if the same play key is on the menu even when its cost changed (a reducer died, a tax
   appeared) with nothing on the stack. Include the play's current mana cost (as the menu label shows it) in what must
   be equal; a change ends the repeat. Test: a cost that rises between iterations ends it.

## Finish
Full acceptance PASS, canaries at their pins (seed 42 floor A/108/1828, random A/55/365). Harness epoch stays 109.
