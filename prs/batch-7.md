fix(eval): a pod's seats C and D are judged and logged, and no scorer reads a pod as A versus B

## What

A game of three or four players (a pod) keeps seats C and D only in the game line's `players` list. Every check
below read seats A and B only. Scorers and log fields only; no change to what a model is shown or asked.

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

Logged now (additive; a two-seat line whose model never changed is byte-identical):
- **Each `players` entry carries the seat's `ai_profile`, its `plan`, and on its lane `decisions_bridge_version`
  and `dev_lane`**; the line-level `dev_lane` is stamped for a dev-lane seat C or D too, so the panel and score
  refusals see it.
- **Every distinct served model id is kept per seat and tier** (one helper the three bridges call; the stored
  value was only the last). A game that saw more than one carries `served_seen_smart_a` and the like, and the
  identity summary lists it as a note.

A two-seat run's scorer output is unchanged unless one of the two notes applies.

## Why

A pod could be scored as a two-player result, and its seats C and D escaped the gates that make a result
citable. Found by the review of the previous batch (`reviews/review-batch-6-*`); the pod fallback gate landed
there.

## Evidence

- acceptance @ c105bd2f: OUT=evidence/batch-7 TIER=full 23/23 stages PASS, 1726 Java, 1928 Python
- every pin unchanged: seed 42 floor A/108/1828, random A/55/365; commander seed 5 B/51 and C/37
- each check has a test seen red first: the new checks in test_aggregate (323 pass), and new cases in test_rating and
  test_panel_score
- the keyword gauntlet, three arms of 29 games: 0 defect lines and 0 untested tries failed in each
- the sweep, 2 blocks of 40 decks (seeds fz1, fz2), random then first-option policy, 160 games: defect lines
  0,0,0,1 and the same untested-try counts run for run as main at #510 (the one line is `g-fz29: no finished
  game` in fz2 first-option, as on main)
- the two-seat game line compared byte for byte before and after the log change (3,428 bytes, identical);
  acceptance's fake-model game now fails if a two-seat line carries a pod's or a changed model's key
- no puzzle replay: no stamp moved, the stored records stay at epoch 117

## Provenance

No stamp: nothing a model sees changed and no stamp covers the scorers. Additive game-line fields: `plan`,
`ai_profile`, `decisions_bridge_version`, `dev_lane`, `served_seen_smart`, `served_seen_fast` in a `players` entry;
`served_seen_smart_a`/`_b`, `served_seen_fast_a`/`_b` on the line. A pod with a dev-lane seat C or D now carries
`dev_lane` (a condition field), so it no longer pools with older such games. Additive result keys:
`served_changed_within_game`, `pod_games_left_out`, `pod` (games block),
`served_differs_from_asked`, `served_smart_c`/`served_fast_c` (and `_d`) in the served-identity status.

## Review

- review @ 546b757d: MEDIUM (a pod's dead bridge left the games block), three LOW (two definitions of a pod, the
  served note hidden by a shorter asked id, SCORING.md silent on the refusals); all fixed in a08b3310, which also
  adds the seats C and D lost-decision counts (`reviews/review-batch-7-pods-*`)
- a08b3310 was read by the author's session only
- review @ e143bf52 (the log fields): LOW, four notes (a test that passed through test order, a doc nuance, no
  pin of the two-seat line, repeated plans on pod lines); the first three fixed in 4a1d4a28, which the author's
  session read (`reviews/review-batch-8-pod-fields-*`)

## Not done

- Placement scoring for pods is not built: pods are logged and gated, never scored.
- On a pod line seats A and B's plans appear twice (flat and in the entry), kept for one entry shape.
- A hand-set pod with the match variables is not proven refused on the Java side (`run_batch.py` refuses it).

---
🤖 Generated with [Claude Code](https://claude.com/claude-code)

https://claude.ai/code/session_01J4VWxRtivDTJUgT4tiWgHz
