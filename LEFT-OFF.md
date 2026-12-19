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

## Merging (2026-12-19)
Standing permission to merge (owner: "You always have permission to merge. Stop asking me."), an owner rule in
CLAUDE.md on integrate/dec21. This session has no GitHub API access; a merge is a push of the merge commit to main,
which the branch protection accepts ONLY when an open pull request holds the pushed commits ("Changes must be made
through a pull request").
- Landing 1 is MERGED: main = bef8143d (PR #499).
- Landings 2 to 4 are merged LOCALLY in /home/user/spike-eval and pushed as the branch `integrate/landings-2-4`
  (7567379a: three merge commits whose messages carry each landing's full PR text). Full acceptance on that tree:
  22/22, 1452 Java, 1827 Python, pins unchanged (evidence/main-7567379a). It differs from the tested integrate/dec21
  only in keeping the epoch-107 replay records of the three hard suites.
- To finish: a pull request for `integrate/landings-2-4` into main must exist (text: prs/landings-2-4.md), then
  `git push origin 7567379a:main` (a fast-forward) merges it. Only a helper session can open the PR.
- Not done: deleting the merged branches (the proxy refuses branch deletes from this session).

## What is left needs the owner
- The two paid blocks (about $3); a paid read of the new play surface (one game, one match, one pod).
- The open decisions: `autoCompactWindow`, the text-grammar lane, the RL environments, the context-limit scoring rule.
- Not started and not blocked: splitting the controller by concern (a design decision, design/gui-split.md).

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
