# Where we are (2026-12-19)

## Waiting on the owner
- PR #499 (integrate/dec18 -> main, head 30651fb2): https://github.com/lumlaolao/spike-eval/pull/499
  Typing "go" in the session "spike-eval PR lander (Dec 18 landing)" merges it and deletes the merged branches; the
  helper then opens the follow-up PR and waits for a second "go". PR texts: branch pr-text/dec18.
- `autoCompactWindow` 1,000,000 in ~/.claude/settings.json; the Cloudflare plugin (25 skills in every agent).
- Text-grammar lane (drop, or full tier only as now); RL and harness-building environments (delete, or slow group as
  now); the scoring rule for a game lost to a model's context limit.
- Paid blocks (none approved): cache order about $1.13; reasoning effort about $1.70 (arms: low, medium = the
  provider default, high).

## Two landings, both ready, both waiting on the owner's go
| Landing | Branch | Head | Acceptance | Review |
|---|---|---|---|---|
| 1 (PR #499) | integrate/dec18 | 30651fb2 | full 22/22 | MEDIUM, nothing blocking |
| 2 (PR opened by the helper after #499 merges) | integrate/dec19 | 3353d417 | full 22/22, 1391 Java, 1766 Python (evidence/int19) | LOW |

Landing 2 = fix/unreadable-rows + fix/census-2 + feat/effort-and-context-limit + fix/context-limit-review +
docs/work-plan. Harness epoch 108; puzzle lines replayed at 108. PR text: prs/integrate-dec19.md on this branch.
The helper session ("spike-eval PR lander (Dec 18 landing)") has both instructions; each merge needs the owner to
type "go" there.

## Landing 3, in progress (2026-12-19, stacked on integrate/dec19; harness epoch 109)
Design note for the seat work: design/full-play.md. Worker rules: RULES-WORKER.md. All branches pushed when done.
| Branch (worktree) | State |
|---|---|
| fix/isolated-build-review (wt-m) 7d915029 | done: seven review items, tests red then green; no acceptance yet |
| eval/puzzle-family-intervals (wt-ci) 93c1f293 | done: family-clustered interval beside each puzzle interval |
| fix/context-limit-lows (wt-low) 338f1f7a | done: the four LOW notes of the last review |
| feat/seat-restrictions (wt-seat) | in progress: the seat may concede; next the dropped-cast log, explicit mana payment, the loop shortcut |
| feat/pod-model-seats (wt-pod, on isolated-build-review) | in progress: seats C and D as model seats |
To integrate: merge all five into integrate/dec20, full acceptance, puzzle lines replayed at epoch 109 (45 min),
one review, PR text. Best-of-three with sideboards (L) and the LlmSpikeGui.java split are not started.

## After the merges
- Play the reasoning-effort block (low, medium = provider default, high; about $1.70) and the cache-order block
  (about $1.13) when the owner approves. `run_batch.py --reasoning-effort X` now pins and records the effort.
- Four LOW notes from the last review (listed in the PR text's Not done).

## Not started
- perf/eval-cost-speed review items M1 to M6; LlmSpikeGui.java split (14,000 lines); ARCHITECTURE.md split; full-play restrictions (mana payment choice, casts hidden when the test payment fails, loop
  shortcut, concession, best-of-three, pod seats C/D); benchmark design (private held-out split, family-clustered
  puzzle intervals, anchor set); the launcher GUI.

## Facts worth keeping
- A new cloud container keeps only what was pushed. /root/forge is rebuilt at the pin by the environment.
- The 81 instrumented catches that never fired in free play can only be reached by paid games or a wider card pool.
- forge-builtin: 11 of 30 stored lines fail replay at every epoch since 101 (a long-standing state, not a regression).
