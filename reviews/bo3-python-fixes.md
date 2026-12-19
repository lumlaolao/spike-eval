# Fix list for feat/bo3, Python half (review of 9a87f758, 2026-12-19)

Line numbers are from 9a87f758; re-find with grep. Each fix: test first, seen red.

M1 MEDIUM. eval/aggregate.py ~524-525 (`_make_experiment`): duplicates are removed per game (seed, swap, game_no),
   not per match. A rerun of the same match mixes games from two matches: an old file with games B, A, B and a rerun
   with games A, A leave the rerun's games 1-2 plus the OLD game 3 in the per-game table. Remove duplicates by whole
   match first: keep the latest file per (condition, match_id) and take every game from that file only. Test: that
   exact scenario gives 2 games, both from the rerun.
M2 MEDIUM. eval/aggregate.py ~651-662 and the print at ~1705: an interrupted match (no match line) has all its games
   dropped, but a match that is NOT SCORED (capped, a null winner, a bridge-down or context-limit game) still feeds
   its games into the per-game win rate, its Wilson interval and the paired bootstrap, although games 2-3 of a match
   are sideboarded and not independent draws. Decision: the per-game table of a match experiment is a DESCRIPTION,
   not a score. (a) Games of a match that is not scored are left out of it, as an interrupted match's are, and
   counted in a "games of unscored matches: N" line. (b) The table for match games is headed plainly, e.g. "match
   games (games 2 and 3 follow sideboarding and depend on game 1: a description, not a per-game score)", and prints
   counts and the raw win share with NO interval and no paired bootstrap; the match block's match win rate with its
   Wilson interval is the only interval for a match experiment. Single-game experiments are unchanged (assert their
   output byte for byte on an existing fixture). Tests: a capped 1-1 match adds nothing to the per-game table; the
   match-games table prints no interval.
L1. eval/run_batch.py ~946 (`combo_status`): a file is "ok" if it has any match line. Require the number of game
   lines to equal the match line's `games`; otherwise the file is "incomplete" (set aside, replayed on --resume). And
   in aggregate, a match whose game-line count differs from its match line's `games` is not scored, under its own
   reason. Tests for both.
L2. eval/run_batch.py budget under `--match bo3`: the check is "spent >= budget" before each JVM start, so a match of
   up to three games can start with almost nothing left. Before starting a match, require the remaining budget to
   cover the estimated cost of one whole match (three times the per-game estimate the budget code already uses, or
   its measured running mean if it keeps one); otherwise stop the batch as it stops today when the budget is spent,
   with a message that names the match estimate. Test it.
L3. eval/cost_report.py ~301: for an interrupted match the game in progress is not counted as unfinished, so "$ per
   game started" divides by one game too few. Count it (a match file with no match line has one unfinished game
   beyond its game lines). Test.
L4. eval/match_review.py ~131: rows after the last game line become a phantom "unfinished" game sheet. For a file
   that HAS a match line, rows after the last game line belong to no game: report them once as "rows after the last
   game" (a count), not as a game sheet. Test.
T. Missing tests named by the review: a deck whose sideboard is empty after the "Sideboard" marker is refused by
   `--match bo3`; `--resume` of an incomplete match end to end through the block runner if a fake launcher exists in
   test_run_batch (look at how other resume tests stub the JVM), else say so.

Finish: every touched test file passes, plus test_experiments, test_acceptance_tiers, test_docs_index, test_doc_paths;
update the eval paragraph on matches in docs/harness/ARCHITECTURE.md for M2 and L2.
