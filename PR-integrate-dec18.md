feat(harness): the seat owns every cost, acceptance checks in 90 s, the training track is gone

## What

One landing of five branches (owner decisions of 2026-12-17 and 2026-12-18), merged in this order:
`fix/critique-landing`, `chore/remove-training-track`, `perf/eval-cost-speed`, `perf/acceptance-under-6`,
`perf/acceptance-tiers`, `feat/seat-full-play`.

- **The critique landing.** The fixes to the findings of the harness critique: what the seat is asked and shown, the
  retry on a cut-off reply, the page size, and the legacy context profiles frozen (they stay runnable; they are no
  longer byte-identical).
- **The training track is removed.** The training scripts and data, the shadow labeller, the fork mode and four
  retired arms (the mulligan and skip heuristics, plan-execute, one-chat): 26,336 lines. Two-tier stays as a named
  condition.
- **The seat plays fully.** Every cost with a choice is the seat's (`LlmCostDecision`), both land faces of a
  double-faced card are offered, mana sources and lands collapse only when visibly identical, a failed play stays on
  the menu and CANCEL stays offered (a loop guard ends a window after 30 failed or cancelled plays), a yield wakes
  on anything on the stack, and a preview resolves the stack correctly from either seat.
- **Swallowed errors are counted.** All 207 empty catch blocks in the overlay call `Swallow.note`; the game line
  carries `swallowed` and `swallowed_sites`; the canaries and the gauntlet fail on any outside the expected sites.
  The one that fired in free play is fixed: every game recorded its engine commit as "unknown".
- **Acceptance has two tiers.** `TIER=check`, the default, runs in about 90 s; path rules add the stages a change
  needs; a change to the gate, the build, the engine pin or a version stamp makes the run full. Acceptance needs no
  `install.sh`, `mvn` or lock: it compiles the worktree itself, drops the checkout's stale overlay classes, and a
  failed compile ends the run in 97 s instead of playing 22 stages on a partial build.
- **The cull.** Fifteen scripts nothing calls are deleted with their tests; the slow and side-lane tests run only when
  their code changes or in the full tier.
- **Games run from an isolated build**, and `cost_report.py` splits a bill into its parts and by decision type.
- **The process is lighter** (each its own commit, so any one can be reverted): one `review` skill instead of three,
  a prose `## What`, no acceptance records in ACCEPTANCE.md, the harness epoch pinned in one place and moved once
  per landing, CLAUDE.md at 50 lines.

## Why

- The owner's goal is a benchmark where the model plays the whole game: the review of 2026-12-17
  (`full-play` report) listed the choices still made for the seat; the cost choices were real hand-offs to Forge's AI.
- Usage: measured on 17-18 Dec, 83M input-token equivalents went to 13 agents; editing code was 7% of it, waiting
  on builds and acceptance 21%, and 20% was whole-context cache rewrites caused by waits over five minutes. A
  full acceptance run was about 380 s and every change ran it, after an install and a Maven build it never needed.
- Tests: 1,148 Java and 2,149 Python tests at the critique landing; 15 scripts had no caller.

## Evidence

- acceptance @ 30651fb2: OUT=/home/user/research_notes/acc/int-full3 22/22 stages PASS, 1377 Java, 1746 Python
  (TIER=full, no install or mvn before it; the same at 76bbb717 in 296 s wall on 4 cores, acc/int-full2)
- canaries unmoved: seed 42 floor A/108/1828, random A/55/365; commander seed 5 B/51 and C/37; 0 silent drops
- check tier on perf/acceptance-tiers: 89 s and 93 s wall (313 s and 326 s CPU) against about 380 s (1,470 s CPU)
- keyword gauntlet on feat/seat-full-play e2cf745f: 29 games, 0 defect lines, 0 swallowed; 116 more gauntlet games
  (default, random s1, random s2, tools) at f6a94364 with 0 swallowed
- a compile error: 97 s to a failed run (measured with a broken test file), was about 300 s
- puzzle lines replayed at epoch 107 (`puzzle_baselines.py verify --record`, build of 76bbb717, overlay unchanged
  since): rules-sample 36, hard-gen 116, hard-gen2 236, hard-gen3 68, all 0 failed; forge-builtin 30 replayed, 11
  failed, the same 11 as at epochs 101 to 106 (their records are in the same file)
- one review cost about 0.7M input-token equivalents (28 calls) against 1.3M to 4.1M for each of the eight before

## Provenance

`HARNESS_EPOCH` 106 to 107 (once for this landing), `AnswerTool.VERSION` answer-tool-v23 to v24,
`PlayerLookahead.VERSION` to lookahead-preview-v20. The game line gains `swallowed`, `swallowed_sites` (additive).
The legacy context profiles are frozen: their bytes changed in this landing and are not pinned.

## Review

- review @ 30651fb2: MEDIUM two tier-rule gaps left (score-path files no rule names; the gate compares stages but
  not the slow test lists); both are fixed on the follow-up branch fix/unreadable-rows
- that pass read the commits after 76bbb717. The pass at 76bbb717 read the merge, the tiers, the seat branch's
  commits since its last review and the gate fixes: HIGH (a dead glob let a changed decision hook merge on the check
  tier; no rule for the scorers or the native tools), fixed in 6db9fd4c and 35020c77 and confirmed closed at 30651fb2

## Not done

- `perf/decision-cost-speed` (hedged calls, reasoning effort as a condition, context-length refusals) is not in:
  four HIGH review findings are open on it, and the hedge has no measurement behind it.
- `perf/eval-cost-speed` review items M1 to M6 (the card-script patch in `overlay_sha`, `launch` in the batch
  condition, the preflight refusal beside a game from another build).
- Census part 2: 91 catch blocks that return a default without logging, several of them menu predicates.
- On the follow-up branch `fix/unreadable-rows`, not here: the review tools count an unreadable log row, the seed
  check says when it scanned nothing, puzzle and multiplayer seats default to no model name, and the two tier-rule
  gaps from the last review.
- Owner decisions: the text-grammar lane (four stages, full tier only), the RL and harness-building environments
  (slow group), the scoring rule for a context-limit loss.
- No paid game was played on this head.

🤖 Generated with [Claude Code](https://claude.com/claude-code)

https://claude.ai/code/session_01J4VWxRtivDTJUgT4tiWgHz
