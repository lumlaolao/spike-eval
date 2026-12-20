fix(eval): a pod's seats C and D are judged, and no scorer reads a pod as A versus B

## What

A game of three or four players (a pod) keeps seats C and D only in the game line's `players` list. Every check
below read seats A and B only. Python only; no change to what a model is shown or asked.

Judged now:
- **The identity gate** covers a pod's model seats C and D (a cited pod whose seat C names no served model fails;
  a pod whose only model seat is C is no longer vacuous), with served-model attribution and tool accounting.
- **Lost decisions on seats C and D count**: the one reader of dead-bridge and context-limit decisions that
  `aggregate.py`, `defect_analyzer.py` and `run_batch.py` share adds the counts in the `players` entries.
- A pod's dead bridge, context limit or cut log stays in the games block.

Refused or left out:
- **`panel_score.py` and `rating.py` refuse a pod's games.** They scored a pod as A against B and dropped a game
  seat C or D won.
- **`aggregate.py` leaves pods out of every A-versus-B rate** (arms, pairs, decisive and seat-bias counts) and
  prints how many; a directory of only pods prints no win rate. Placement scoring is not built.

A note, never a gate:
- **A served model that differs from the one asked is listed** (seat, tier, asked, served, games) when the served
  id neither equals the asked id nor is that id followed by a dated snapshot's suffix. The CLI, replay and script
  lanes are exempt: they do not ask for a provider id.

A two-seat run's output is unchanged unless that note applies.

## Why

A pod could be scored as a two-player result, and its seats C and D escaped the gates that make a result
citable. Found by the review of the previous batch (`reviews/review-batch-6-*`); the pod fallback gate landed
there.

## Evidence

- acceptance @ HEAD_SHA: OUT=evidence/batch-7 TIER=full 23/23 stages PASS, JAVA_N Java, PY_N Python
- every pin unchanged: seed 42 floor A/108/1828, random A/55/365; commander seed 5 B/51 and C/37
- each check has a test seen red first: the new checks in test_aggregate (319 pass), and new cases in test_rating and
  test_panel_score
- no gauntlet or sweep: no Java and no launcher file changed

## Provenance

None: no stamp covers the scorers. Additive result keys: `pod_games_left_out`, `pod` (games block),
`served_differs_from_asked`, `served_smart_c`/`served_fast_c` (and `_d`) in the served-identity status.

## Review

- review @ 546b757d: MEDIUM (a pod's dead bridge left the games block), three LOW (two definitions of a pod, the
  served note hidden by a shorter asked id, SCORING.md silent on the refusals); all fixed in a08b3310, which also
  adds the seats C and D lost-decision counts (`reviews/review-batch-7-pods-*`)
- a08b3310 was read by the author's session only

## Not done

- A pod's `players` entries lack the per-seat plan, dev-lane and AI-profile fields the flat A and B fields
  carry, so a pod's matchup cannot be compared yet (a harness change).
- The served model is stored as its last value per seat and tier: a change inside one game is not visible.
- A hand-set pod with the match variables is not proven refused on the Java side (`run_batch.py` refuses it).

---
🤖 Generated with [Claude Code](https://claude.com/claude-code)

https://claude.ai/code/session_01J4VWxRtivDTJUgT4tiWgHz
