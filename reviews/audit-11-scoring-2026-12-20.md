# Audit 11 (read-only, 2026-12-20): from a game's result line to a headline score

Read at fix/game-start-end 60d0bbdf. Two small Python one-liners were run; no unit tests.

## Suspects
WRONG
1. The pooled "stratified 95% CI" is too narrow (eval/panel_score.py:250-262, used at 423, printed first at 593):
   n is the cell's game count, so a seed's two seat orders count as independent (the E11 error the cell CI and
   the bootstrap avoid). 16 cells x 10 seeds, 5 won both orders, 5 lost both: stratified [44.5, 55.5], seed
   bootstrap [42.5, 58.1]. The margin CI (442-451) has the same fault.
2. PUZ floors come from an older harness (eval/puzzles/puzzle_score.py:350-363): `random_rate` is read from the
   suite's stored baselines, which carry no harness epoch; only the line replays are re-checked at the scored epoch.
   forge-PS_STX4 is stored near 0 but random solves 9 of 40 at epoch 111 (WORK-PLAN.md:61-63).
SUSPECT
3. The decisive headline drops capped games (panel_score.py:196-197, 225): A-A, A-B, B-cap, B-cap, cap-cap scores
   50% decisive, 30% strict; no gate on the capped share. (Owner decision: which is the headline.)
4. Any common subset of seeds gives VALID (panel_score.py:490-516; SCORING.md:120 says a prefix).
5. A conflicting duplicate keeps the latest result with no flag in the panel report (aggregate.py:548-561;
   read_block never reads the duplicates).
6. The panel scorer never reads `discipline`: an exploratory panel with matching pilot fields scores VALID.
7. aggregate drops unscorable games from both denominators (aggregate.py:948-949; summarize_paired 1031-1033 drops
   any pair with a capped game).
8. Missing usage counts as $0 (cost_report.py:206); the budget guard under-counts; a file with no rows is not
   counted as unfinished (301).
Docs numbers without run directory, interval and baseline together: WORK-PLAN.md:58, :62-63; EVAL-DESIGN.md:29.

## Read and found right
Cap/crash = invalid; bridge-down, context-limit and cut-log games refused; cell CI a seed bootstrap; INCOMPLETE on
a missing cell, one-order seed or unequal seed sets; NO RANDOM BASELINE without the random arm on the same seeds;
mixed conditions or versions refused; `unknown` overlay refused; resume into another condition refused; puzzle
pooling checks (split, suite sha, pzl sha, epochs, k, repeated seeds); capped and deck-out taint = failed; cost:
cached tokens priced apart, unpriced models flagged and refused at launch, max prices for the budget.

## Not checked
rating.check_conditions' field list (context_profile, reasoning_effort in PLAYER_FIELDS?); place_crashes;
summarize_fallback_gate thresholds; match_review.py; defect_analyzer.py; long-context price tiers; the paired and
twin modes of puzzle_score.py.
