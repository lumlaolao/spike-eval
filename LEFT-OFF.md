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
Design note: design/full-play.md. Worker rules: RULES-WORKER.md. Review fix list: reviews/seat-landing3-fixes.md.
Integration branch: integrate/dec20 (worktree /home/user/wt-int3) already holds pod + intervals + launcher, merged
clean, Python tests green.
| Branch (worktree) | Head | State |
|---|---|---|
| feat/pod-model-seats (wt-pod), contains fix/isolated-build-review | 073a57b1 | done; reviewed HIGH -> fixed; no acceptance on its own |
| eval/puzzle-family-intervals (wt-ci) | 4a0438fe | done; reviewed MEDIUM -> fixed |
| feat/launcher-gui (wt-launch) | 32cb1a77 | done; reviewed LOW -> hardened; page screenshot checked |
| feat/seat-restrictions (wt-seat), contains fix/context-limit-lows | a9c5ee00 + fixes | concede, untested plays offered (colour-aware), pay_with, repeat, the board's makes: note; each passed full acceptance; two reviews MEDIUM; the fix worker is on the list |
Then: merge feat/seat-restrictions into integrate/dec20; full acceptance; puzzle lines replayed at epoch 109
(`puzzle_baselines.py verify --suite S --record`, five suites, about 45 minutes, needs the build under
runs/harness-acceptance: symlink the acceptance OUT); one budgeted review of the merged head (the fix commits and the
merge); PR text prs/integrate-dec20.md; tell the helper session.
Open after that: concession in a pod of 3-4 (untested: does the conceded player's controller get further asks?);
best-of-three with sideboards (L, design section 5); the LlmSpikeGui.java split; the ARCHITECTURE.md split.
Not tried on a real machine: the launcher's Forge-window route (needs the owner's machine).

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
