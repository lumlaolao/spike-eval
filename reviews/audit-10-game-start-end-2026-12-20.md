# Audit 10 (read-only, 2026-12-20): the start and the end of a game, concession, between games, rare turn asks

Read at fix/combat-asks 6679d37e. PCL = PlayerControllerLLM.java. Nothing was run: each item needs a failing test.

## Suspects
CORRECTION (same day): item 1 was WRONG AS AN AUDIT FINDING. The pinned engine's LondonMulligan.mulliganDraw draws
7 and tucks at once, before the next keep ask, so the hand at the keep ask is already 7-N and "you play this hand"
was true. The fix for it (134819de) was reverted after review.
1. WRONG: the mulligan ask is false after the first mulligan. PCL:2787 ignores the engine's `cardsToReturn`; the
   ask (PCL:12278-12282, MultiSeat.java:206-208) says "This hand has 7 cards ... If you keep, you play this hand".
   Under London the redrawn hand is always 7 and a keep after one mulligan puts 1 on the bottom: the model judges a
   7-card hand that is really a 6.
2. WRONG: `divideShield` (PCL:3260-3270) says "divide N shield counters"; the engine call (ReplacementHandler
   731-738) divides a damage-prevention amount among targets about to be damaged, and their incoming damage is
   never shown.
3. WRONG in pods: the concede text (AnswerTool.java:260-261) says conceding "ends it at once as a loss for you";
   in a 3-4 player game the game goes on without the seat; in a bo3 it never says the match continues.
4. SUSPECT: declining the companion may crash the game: Player.java:3203-3205 passes an optional choice's null to
   moveTo; the overlay offers "Decline / none" and returns null on a lost answer (PCL:4581-4586).
5. SUSPECT: tied pod eliminations get different places (MultiSeat.java:265: place = n - lost.indexOf(p)).
6. SUSPECT: the match memory after a draw names one loser (MatchMemory.java:70-74).
7. SUSPECT (owner decision, scoring): in strict mode (panel_score.py:212, 234) a capped game, a crash or an endless
   mandatory loop scores 0 for the pilot; the default decisive mode drops them and reports only the crash count.
8. SUSPECT: opening-hand ability order is never asked (PCL:7810); the engine applies the returned order.
9. SUSPECT: the legend-rule ask carries an empty source " []" (the engine's source is `new Card(-1)`; PCL:1107).
10. SUSPECT: triggers with identical labels from different sources skip the order ask (PCL:6455-6458); wrong when
    the outcome differs by source state (two Hangarback Walkers with different counters).

## Read and found right
Play/draw asked in every game; the free first mulligan in pods and Brawl; the bottom ask (exactly N); the result
line (capped/crashed/missing = invalid, draw only when the engine says so); aggregate.py's invalid classes and
concession tally; the budget checked between games only; stray concede ignored, refused under control; a lost seat
is not asked; sideboarding shows the full 75, Forge's AI never sideboards; the Commander clause; cleanup discard;
replacement order with each effect's text; attackSetRejection wording; block tax shown then asked.

## Not checked
Whether the companion's {3} action is on the play menu; opening-hand ability labels; whether game 1 of a bo3 says
it is a match; who places how when a pod game is capped; a second cleanup step; extra combat phases.
