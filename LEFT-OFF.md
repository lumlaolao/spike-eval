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

## The stack (each on top of the one before; all pushed)
| Branch | Head | Acceptance | Review |
|---|---|---|---|
| integrate/dec18 (PR #499) | 30651fb2 | full 22/22 | MEDIUM, nothing blocking |
| fix/unreadable-rows | 8ba1c157 | full 22/22 | LOW |
| fix/census-2 | e2e15418 | full 22/22; gauntlet 0 swallowed | not reviewed |
| feat/effort-and-context-limit | see `git log` | in progress | review of the original branch: 4 HIGH (below) |

## feat/effort-and-context-limit (worktree /home/user/wt-eff)
Reasoning effort as a named condition (`run_batch.py --reasoning-effort`) and the context-length refusal handling,
ported from perf/decision-cost-speed WITHOUT the hedge (no measurement behind it). Harness epoch 108.
Done (eafdded3): the port; the effort table corrected from OpenRouter's listing (max, xhigh, high, medium, low,
none; default medium); the Maven plugin fetch on a fresh machine; the three review findings (the room parser reads
the recorded refusal wordings; every scorer sets a context-limit game aside under its own reason; the tests, each
seen red). Full acceptance 22/22 at dedce2a4 plus the tests commit.
In progress: puzzle lines replayed at epoch 108, then the final full acceptance; one review of e2e15418..eafdded3.
Then: PR text.

## docs/work-plan (worktree /home/user/wt-docs, head 35210ceb, based on fix/census-2)
WORK-PLAN.md rewritten for 2026-12-19 (64 lines); the November plan archived under history/. Docs only. The effort
branch also edited the old WORK-PLAN.md: merge it in and keep the new file.

## Not started
- perf/eval-cost-speed review items M1 to M6; LlmSpikeGui.java split (14,000 lines); WORK-PLAN.md rewrite;
  ARCHITECTURE.md split; full-play restrictions (mana payment choice, casts hidden when the test payment fails, loop
  shortcut, concession, best-of-three, pod seats C/D); benchmark design (private held-out split, family-clustered
  puzzle intervals, anchor set); the launcher GUI.

## Facts worth keeping
- A new cloud container keeps only what was pushed. /root/forge is rebuilt at the pin by the environment.
- The 81 instrumented catches that never fired in free play can only be reached by paid games or a wider card pool.
- forge-builtin: 11 of 30 stored lines fail replay at every epoch since 101 (a long-standing state, not a regression).
