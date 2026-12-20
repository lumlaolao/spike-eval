# Audit round seven (read-only, at c491697a on fix/completeness): does the model's answer do what it says?

Nothing was run: each item needs a failing test first. AT = AnswerTool.java, PCL = PlayerControllerLLM.java.

## Suspects
1. WRONG: two kinds of lost decision never reach the review sheet's LOST count: `split(unanswered)->even`
   (PCL:4777, 4995) and `target(unanswered)->no target` (PCL:4951) do not match eval/match_review.py:50's LOST
   pattern. TEST: Pyrotechnics with the amounts invalid twice: one LOST on the sheet.
2. SUSPECT: a lost split of a divided spell is split evenly and the cast goes on, though the play could still be
   cancelled (lost targets on such a play cancel it: PCL:4719-4721, 4960). PCL:4774-4778, 4992-4996.
3. SUSPECT: a lost emerge/offering sacrifice sacrifices the creature with the largest reduction (PCL:8714): the
   harness picks a permanent to sacrifice before the cast is committed. Expected: the cast is cancelled.
4. SUSPECT: a lost ability-to-play ask (alternative additional costs) plays the first ability with no cancel
   (PCL:2804, 2811).
5. SUSPECT: a lost mandatory target takes the first of `opponentsFirst`, so a mandatory pump or bounce trigger goes
   to an opponent's creature (PCL:4961, 4720-4723).
6. SUSPECT: a lost `chooseBinary` takes the engine's default value, which can be TRUE, not a fixed "no" (PCL:6802,
   6824).
7. SUSPECT: a play answer that also says `yield: end-of-turn` has its play applied and the yield dropped
   (PCL:4359), but the tool result still echoes "YIELD: end-of-turn" (AT:1281, 1645).
8. SUSPECT: `keep_untapped` handles are parsed as numbers and never checked against what was shown (`pay_with`
   is): a stale handle is silently ignored (AT:1127-1136).
9. SUSPECT: a reply that calls only `set_plan` gets no reminder; it burns rounds until MAX_ROUNDS and is lost with
   reason "rounds" (AT:1615, 1670).
10. LOW (review of 1d11ce27): `copyKeepOnly` is one set shared by a copy's sub-abilities, so an object illegal for
    part A but legal for part B is labelled "(keep: no longer a legal target)" in B's list too.

## Read and found right
Indices are 1-based everywhere and the menu routed is the list rendered; handles are refused in option fields; form
slips ("2", 2.0, options:[n] for option) are accepted and 2.5 refused; out-of-range errors repeat the range; stray
`yield`/`repeat` are read only when offered; a stray concede is refused or ignored; 2 nudges then lost, 2 invalid
replies then lost; fallbacks: attackers none or the minimum required, blocks none, play PASS, mulligan KEEP, scry
keep on top, confirm NO; a yield skips only priority windows and ends on anything on the stack, attackers at the
seat, a new opposing permanent, a turn change; repeat stops on any change; several answer calls: the first valid
one wins; malformed arguments are refused with no repair.

## Not checked
askHash's scope; the check lambdas for blocks, attack and allocation; the sideboard swaps parser's order; how
`opponentsFirst` orders.
