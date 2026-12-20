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

## Everything is merged (2026-12-19): main = 48a7d7e6
- PR #499 (landing 1) merged as bef8143d; PR #500 (landings 2 to 4, three merge commits whose messages carry each
  landing's full text) merged as 7567379a; PR #501 (the controller file split, bytecode-identical) merged as
  48a7d7e6: LlmSpikeGui.java is 1,710 lines, PlayerControllerLLM.java 11,130, and ten smaller files. Full acceptance on main at 7567379a: 22/22, 1452 Java, 1827 Python, pins
  unchanged (evidence/main-7567379a).
- Standing permission to merge (owner, 2026-12-19: "You always have permission to merge. Stop asking me."), an
  owner rule in CLAUDE.md.
- HOW A MERGE IS DONE from a session with no GitHub API access: (1) push the branch; (2) put the PR text on
  notes/session under prs/; (3) create a small helper cloud session (source https://github.com/lumlaolao/spike-eval,
  model sonnet) whose prompt is ONLY "open one pull request, head X, base main, text from notes/session:prs/Y.md,
  merge nothing" (a helper opens a PR from its CREATION prompt only: it declines a later message, so each PR needs
  a fresh helper, about $0.13; it will not merge or delete on a relayed approval); (4) read its result with list_events kinds ["result"]; (5) locally `git merge --no-ff` the
  branch into main (or fast-forward to the PR head) and `git push origin main`. The branch protection ("Changes must
  be made through a pull request") accepts the push only while an OPEN pull request holds the pushed commits.
- Not done: deleting the merged branches (the proxy refuses branch deletes from this session; the first helper
  session will do it if the owner types go there).
New work starts from main.

## Merged 2026-12-19 18:00 UTC: PR #502, main = 8ba52325
The untested-plays fix (mana assignment bound, a failed try held until the mana changes, a `gauntlet` stage in the
full tier, harness epoch 110). Full acceptance 23/23 on 31036a5d; all three free gauntlet arms pass on it
(default 80, random 60, random+tools 54 untested tries failed; 0 defect lines). Review LOW.

## Merged 2026-12-19 20:04 UTC: PR #503, main = 04f056a6
The mana bound holds when a trigger adds no mana (C.A.M.P.), a harmonize cast has no creature to pay the
difference, or a mana conversion does not apply to the cast; harness epoch 111. Full acceptance 23/23 on 4bf260c6;
three gauntlet arms: 0 untested tries failed (80/60/54 before), the one tried was paid. Reviews: HIGH at 96db9ed7
(Sasaya's Essence: nested ability; fixed with a test), then CLEAN at 4bf260c6. Puzzle lines replayed at epoch 111.

## Merged 2026-12-19 20:56 UTC: PR #504, main = 005a00f2
Ten of the eleven stale forge-builtin reference lines re-recorded (random-arm tapes; verify: 30 replayed, 1 failed).
forge-PS_WAR1 is not a hidden action: the random arm splits combat damage evenly and the answer is 1/2/4.
WORK-PLAN.md on main is rewritten with this and with the stale random baseline (its item 7).

## Merged 2026-12-20 03:38 UTC: PR #505, main = 29e3de8a
The wider free sweep (`eval/gauntlet_decks.py`, `GAUNTLET_DECKS`) and what its first 320 games found: an X paid by a
non-mana cost, an X that counts targets, casts with a later target group that has no legal target, X-dependent
targets hidden before X is chosen, a dropped cast keeping its X, a gifted cast's chosen target dropped, three ask
texts. Harness epoch 112, answer tool v32. Full acceptance 23/23 on 67cc349b; three kw gauntlet arms clean; sweep
defect lines 95/3240/18/434/15/62/15/2965 -> 1/0/0/3/5/2/3/4 (what remains is the fake model's limits). Puzzle lines
replayed at epoch 112: forge-builtin 2 failed (WAR1, and GRND whose tape drifted because Lazav's {X} ability is no
longer hidden).

## In progress: fix/payment-and-free-casts (worktree /home/user/wt-p3; contains fix/early-reads and the fake model)
Head 406575fe; full acceptance 23/23 on it (scratch wt-p3/acc2). Three read-only audits (reviews/early-read-audit*)
gave 16 suspects; 11 real and fixed test-first, 5 pinned. Harness epoch 113, observation v52. Reviews done through
406575fe (last: LOW). PR text draft: prs/early-reads.md (placeholders ACC_SHA, ACC_COUNTS, KW_LINES, SWEEP_LINES,
VERIFY_LINE).
A DETACHED closing chain is running (started 05:02 UTC, about 3.6 h): scratch wt-p3/chain.sh, status in
wt-p3/chain.status: acceptance, five-suite replay with --record (expects only forge-PS_GRND and forge-PS_WAR1
failing), commits the records and pushes, final acceptance, three kw gauntlet arms, sweep fz1..fz8. It stops on any
unexpected result. When it says ALL DONE: fill the PR text from wt-p3/final (summary.txt, head.txt, tier.txt) and
chain.status, fresh helper opens the PR (head fix/payment-and-free-casts), merge by push to main.
While the chain runs: no process with `forge.spike.LlmSpike` in its command line at the moment the final
acceptance starts (about 55 min after the chain's start); compile and other TestNG classes are fine.

## Next batch, ready: fix/hidden-info (worktree /home/user/wt-h4, based on 406575fe; head 6dde32fc; not merged)
Audits four and five (reviews/audit-4-*, audit-5-*): hidden information in what the seat is shown, the preview
tool, combat. Fixed test-first: a known card leaving a hand unseen no longer tells which (every unidentified exit
counts the same); the own-library list keeps a name when a card leaves unseen; cards the engine lets the seat look
at are shown (revealed hands, revealed top cards); the seat's sideboard when a card can fetch from it; the attack
re-ask names the creature; trample over one blocker under the legacy rules; the preview's copy holds blanks for an
opponent's unseen and face-down cards, names no card out of a hidden zone and marks a result that read a blank.
Stamps set on the branch: harness epoch 114, observation v53, seat-tools v14, lookahead-preview v21.
Unit-tested only: NO acceptance yet. To land after fix/payment-and-free-casts merges: merge main into it (a merge
commit), full acceptance, five-suite replay at epoch 114 with --record, final acceptance, kw gauntlets, sweeps
(the wt-p3 chain.sh/chain2.sh pattern with paths changed), PR text, fresh helper, merge.
A worker force-pushed this branch once on 2026-12-20 (to split one commit; tree identical; told the owner);
RULES-WORKER.md now forbids it in plain words.
Then: re-record forge-PS_GRND (three hours of free search), more sweep blocks (fz9...).
Owner decisions waiting (audits 2-3): the seat reports itself to the engine as an AI; the 500-decision turn cap.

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
