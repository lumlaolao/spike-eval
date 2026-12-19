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

## Standing permission to merge (owner, 2026-12-19)
"You always have permission to merge. Stop asking me." It is an owner rule in CLAUDE.md (on integrate/dec21). This
session has no GitHub API access, so a merge is a push of the merge commit to main (`git merge --no-ff`, subject
"Merge pull request #N from lumlaolao/<branch>"); GitHub then marks the PR merged. The helper session only opens PRs.
Landing 1 (PR #499) was merged this way: main = bef8143d.

## The four landings
| Landing | Branch | Head | Acceptance | Review |
|---|---|---|---|---|
| 1 (PR #499, open) | integrate/dec18 | 30651fb2 | full 22/22 | MEDIUM, nothing blocking |
| 2 | integrate/dec19 | 3353d417 | full 22/22 (evidence/int19) | LOW |
| 3 | integrate/dec20 | b3dc80cd | full 22/22 (evidence/int20) | LOW |
| 4 | integrate/dec21 | 6663d582 | full 22/22, 1452 Java, 1827 Python (evidence/int21) | LOW |
PR texts: prs/integrate-dec19.md, -dec20.md, -dec21.md on this branch. The helper session ("spike-eval PR lander
(Dec 18 landing)") has the sequence: each PR is opened after the one before it merges, and each merge needs the
owner to type "go" there.
Landing 3 (epoch 109): concede, untested plays offered, pay_with, repeat, the board's makes: note, pod seats C/D as
model seats, family-clustered puzzle intervals, the launcher (`python3 eval/launcher.py`).
Landing 4 (epoch stays 109): best-of-three with sideboarding (`run_batch.py --match bo3`, exploratory), a concession
in a pod, the work plan rewritten (docs/harness/WORK-PLAN.md lists what is open).

## What is left needs the owner
- The four "go"s; the two paid blocks (about $3); a paid read of the new play surface (one game, one match, one pod).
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
