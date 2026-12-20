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

## Merged 2026-12-20 07:40 UTC: PR #506, main = c194620b
The eleven confirmed fixes of audits one to three (gift copies, target cost reductions, emerge marks, convoke,
waterbend, Phyrexian life, cards playable from another player's zones with the visibility filter, free casts with
no target, restricted mana, the loop guard, the turn-cap row) and the fake model's four answers. Harness epoch 113,
observation v52. Full acceptance 23/23 on b8bd1c49; three kw gauntlet arms clean; 640 sweep games: defect lines
1,0,0,3,5,2,3,4,5,0,14,2,3,92,6,9 -> 0,0,0,1,0,0,0,0,0,0,0,0,0,90,0,0.

## Merged 2026-12-20 12:19 UTC: PR #507, main = de625206
fix/completeness (hidden information + completeness, audits 4-6; epoch 114, observation v53, seat-tools v14,
lookahead-preview v21). Evidence: evidence/hidden-info-completeness (acceptance 23/23 on d739a7b4; gauntlets clean;
640 sweep games identical to main: only the two known defect games; replay as expected).

## Batch 2 closing chain: restarted 12:45 UTC on fix/scoring-truth 1a947458 (worktree /home/user/wt-s11)
The first run (12:20, on 98d72a0b) stopped at its first acceptance: 3 of 1661 Java tests. Fixed in b885267b and
1a947458: a REAL defect (a plan-only reply with no text threw an NPE in the reminder's audit row and passed the
play), the ownership ledger row for specifyManaCombo (now LLM), and the keyword sweep's scripted model answering a
split ask validly. Full acceptance then passed on 1a947458 (scratch wt-s11/acc2: 23/23, 1662 Java, 1865 Python,
all four canaries as pinned).
The branch contains answer-routing, seat-reads, combat-asks, game-start-end and scoring-truth (sections below),
with main merged in. DETACHED chain: scratch wt-s11/chain.sh, status wt-s11/chain.status (about 3.6 h; expects
replay at harness-epoch-115 with only forge-PS_GRND and forge-PS_WAR1 failing; the trigger-order ask adds a
random-arm draw, so a tape may drift: re-record that line if so). A container restart kills it: check
`pgrep -f wt-s11/chain.sh`. When ALL DONE: prs/batch-2.md, helper opens the PR (head fix/scoring-truth), merge.
Batch 3 is perf/request-cost (worktree /home/user/wt-p12, head f46c2b76): five lossless request-cost changes from
audit 12 (v5 state ordered stable-first; one reveal written once; archive repeats dropped; faithful instructions
no longer restate the schema; a yield line outside the main phases), reviewed and fixed (the record now ends at a
fixed "THE GAME NOW:" line in v5-cache, cache-v4; stale reveal ids; the yield line's wording). Unit-tested only.
Held as proposals (need a paid read to judge): an optional `targets` field on the play answer (about one request in
ten); v5-cache as the default (owner decision).
Audit 13 (reviews/audit-13-*): tools and system are stable and were cached in the stored paid calls (79% of prompt
tokens over ten calls); only v4's user message misses; v5 would save about $0.02-0.03 a game.
Audit 14 (reviews/audit-14-*): the sheet missed lost decisions spelled "(refused twice)" and "(err:Class)",
windows passed unasked (render-failed, no-budget), a dropped pay_with source, a text parse or AI fallback on any
seat but the last, five log lines; LostSpellingTest was one-directional; pooling ignored deck_sha and the plan /
decklist setting within a matchup. All fixed on perf/request-cost (8cb69a8a..f7f8ffa7, head f7f8ffa7; Python and
docs; each test red first; 97 Python test files green). Over 417 free-game logs the new patterns fire 0 times;
the stricter sheet surfaced two things a worker is tracing (started 13:10 UTC): a simulate call that could not
play a menu option on the copy (kw-tools g-kw04 row 718) and an attack lost after two engine refusals under the
random policy (r-fz2 g-fz36). On the faithful profile a twice-failed play stays on the menu, labelled.
Both traced findings were real and are fixed (56954efe; epoch 116, lookahead-preview v23): the first attackers ask
states requirements, restrictions, goad and limits and says when attacking with none is not legal; simulate names
the cost part the copy's AI declined. A review then ran the new sheet over 761 free-game folders and found false
alarms (floor-arm passes as TAKEN x1710, random-arm picks as UNCLASSIFIED); fixed in 001912ae..46e4b08c (head
01e47433): only a model seat's no-budget pass is TAKEN, the spelling pin reads reasons from the Java source, the
"can pay it" note only where the menu's test paid. UNCLASSIFIED is 0 over the free logs. Not re-reviewed.
Two known gaps closed (03753abc, e21dc780): a history line for a card exiled face down from a library or hand;
the seat's scried bottom stays at the bottom of the simulate copy. Review found two BLOCKERs (position records
kept by name matching: an unseen reorder or a same-name card made the copy pin a real hidden card). Fixed in
e940553e..8b32043e (head 8b32043e): the opponent-top knowledge is reverted (not kept: knowledge lost, nothing
leaked); the bottom record is dropped by library events and checked by card id. The same review found a REAL LEAK
IN OLDER CODE (on main): the seat's own known-top text named the card an opponent left on top after an unseen
reorder (fateseal-like); fixed the same way in 4659a97b. Not re-reviewed.
A final review of those fixes (BLOCKER: a shuffle of the seat's library under another player's control did not
clear the known-top record; five LOW) is fixed in 40cce964..70dfef2e (the observation listens for the engine's
shuffle event; a hidden leave from the known run forgets what is below it; "attacks B or C"; the spelling pin scans
call-site arguments). Head 70dfef2e; unit-tested only. A worker is setting this line's version stamps (started
14:45 UTC). Then: when batch 2 is on main, `git merge origin/main`, run the closing chain (copy wt-s11/chain.sh,
epoch 116), PR text prs/batch-3.md, helper, merge.
Batch 2 chain at 13:35 UTC: replay at epoch 115 as expected (no drift), records committed d09df6d6; final
acceptance, gauntlets and sweeps running (about 15:45 UTC). PR text drafted: prs/batch-2.md (fill HEAD_SHA,
JAVA_N, PY_N, KW_LINE, SWEEP_LINE).

## Batch 4: fix/launcher-commander (worktree /home/user/wt-l15; on top of perf/request-cost 6cdcb966)
Audit 15 (reviews/audit-15-*): the Forge-window route played Commander under Constructed rules (the owner's main
launcher request); seats A/B misnamed; colliding seat names crashed after "Started"; no price check; commentary
went to a log file; the token was served to any loopback client. Fixed in 46bbb44f..72d0514e, each test red first
(the window route builds its rules through MultiSeat; an unpriced model needs a separate tick; /api/feed; the
token only through the printed URL). NOT verifiable here: a real Forge window (no display). A read-only review
started 15:00 UTC. Not done: controls for reasoning effort, lookahead, memory tools, bo3.
Batch 3 (perf/request-cost) is stamped (0a3460a2: epoch 116, observation v55, answer tool v34, evidence-tools v9,
lookahead v23, cache-v4), has the work plan updated (6cdcb966) and PR text drafted (prs/batch-3.md).

## In progress: fix/answer-routing (worktree /home/user/wt-a7; contains fix/completeness 3de0f201; head eb2d229a)
Audit seven plus two reviews (reviews/audit-7-*, answer-routing-review-*). Unit-tested only, no acceptance yet (the
machine is on the fix/completeness chain). What it does: the review sheet counts every lost spelling; a lost answer
to a damage split or to ANY cost of a play that can still be cancelled (sacrifice, discard, exile, tap, crew,
return, remove counters, reveal, collect evidence, forage, emerge) cancels the play through `costUnanswered`, one
LOST row, no "FAILED to pay"; an effect's lost choice keeps its first-N; a lost ability-to-play ask takes the
first; yield on a play is dropped with a truthful note; a stale keep_untapped handle is refused on a play only; a
plan-only reply is reminded (and told when the plan was refused); a copy's keep mark is per part; lost binary and
lost mandatory target pinned. Stamps moved: answer-tool-v33, harness-epoch-115. Second review's HIGH (crew) and
three LOWs fixed in 12c481c2..f0557837, not re-reviewed.
Next: when the fix/completeness chain is ALL DONE and merged, merge main into this branch, run the closing chain
for it (copy wt-c6/chain.sh, want-string at harness-epoch-115), PR text prs/answer-routing.md, helper, merge.
The container restarted about 08:54 UTC and killed the fix/completeness chain in its hard-gen replay (uptime showed
it; nothing else was lost). Restarted 09:30 UTC on 3de0f201. A chain does not survive a restart: check
`pgrep -f wt-c6/chain.sh` at each check-in, and restart it (after `git checkout -- eval/suites/verified/`) if gone.

## In progress: fix/seat-reads (worktree /home/user/wt-s8; on top of fix/answer-routing; head 9f9ebbcc)
Audit 8 (reviews/audit-8-*): all eight items were real, each with a test seen red first (SeatReadsTest). The seat
now reads: optional costs and cast-from marks on stack entries, a double-faced card's other face, the play-menu
cost after increases, reductions and commander tax, "[ring-bearer]", token rules text and copy marks, the turn
order with 3+ players, cards drawn this turn and extra turns queued, and a history line for an unrevealed
library-to-hand move. observation-faithful-v54. Unit-tested only. Reviewed at 6ed360fb (reviews/seat-reads-review-*:
a BLOCKER, a token copy of a face-down card named it; a HIGH, a normal draw read as a tutor; seven MEDIUM); all
fixed in 87e2c4ac..9f9ebbcc, head 9f9ebbcc, not re-reviewed. Known gap left: a card exiled face down from a library
(hideaway, Praetor's Grasp) gets no history line (the engine turns it face down after the move event).

## In progress: fix/combat-asks (worktree /home/user/wt-c9; on top of fix/seat-reads; head 6679d37e)
Audit 9 (reviews/audit-9-*). Fixed, each with a test seen red (CombatAsksTest): Butcher Orgg's free division offers
the defending player; a planeswalker's lethal under trample-over is its loyalty; simulate says inside-line choices
were the engine AI's (lookahead-preview v22); attack and block tax stated on the declare asks; the repeat-window
key also covers face up/down, name, damage, attachments and pool colours; the commander zone ask, Fact or
Fiction's chooser and counters division say what is decided; "mana i of N" on colour-combination asks; an "OUT OF
THE GAME" line. Not done: keeping a known opponent library top / the seat's scried bottom in the simulate copy
(needs a new record fed by the look and scry hooks). Unit-tested only. Reviewed at ebf1df88 (MEDIUM x3, no HIGH):
fixed in 20ff1f4d..6679d37e (attack tax names the payers; the simulate note only when a copy controller was asked a
choice, through the new PreviewChoiceCounter and `resolveCounting`; the repeat-window key also covers keywords,
player counters, monarch, stack item ids, own hand and graveyard ids). Head 6679d37e; the last two fixes are read by
the orchestrator only.
fix/completeness chain at 11:04 UTC: replay as expected, records committed (d739a7b4), final acceptance PASS, all
three kw gauntlet arms clean, sweeps fz1 and fz2 (random) clean; the rest of 16 sweeps to go (about 12:50 UTC).

## In progress: fix/game-start-end (worktree /home/user/wt-g10; on top of fix/combat-asks; head = origin's)
Audit 10 (reviews/audit-10-*). The audit's mulligan finding was WRONG (this engine bottoms right after the redraw,
before the keep ask; the old text was true): its fix 134819de is being reverted, multi-opponent back to v3, with a
real-engine pin. Fixed, each with a test seen red: the damage-prevention split shows each
target's incoming damage; the concede text is true in pods and matches; tied pod eliminations share a place; a
drawn game's memory names every loser; the opening-hand ask says its order is used; the legend-rule ask has no
empty bracket; same-text triggers from different sources are asked. Not defects (pinned): declining a companion
(an older engine patch handles null). Unit-tested only. Reviewed (BLOCKER: the mulligan text; MEDIUM: the trigger-order ask compared the moved card,
not the trigger's host; LOWs); a worker is fixing them (started 11:12 UTC). Checked clean: no scorer reads `place`,
a drawn pod game is never a win; only the trigger-order ask adds a random-arm draw.
Owner decision, not changed: strict scoring counts a capped or crashed game as the model's loss.
Review fixes pushed (head 60d0bbdf): the mulligan fix reverted (b9e8630b) with a real-engine pin; trigger order
asked only for different hosts whose counters or P/T differ; concede wording; legacy memory pin; shield source.

## In progress: fix/scoring-truth (worktree /home/user/wt-s11; on top of fix/game-start-end; Python and docs only)
Audit 11 (reviews/audit-11-*). Each with a test seen red: the pooled and margin intervals cluster on seeds; PUZ
margins are withheld when a floor's harness epoch is missing or differs (--allow-stale-floors); panel seeds must be
a prefix; conflicting duplicates make a panel NOT VALID; EXPLORATORY status; strict score and capped counts on the
headline (headline mode unchanged: owner decision); aggregate says what it left out; cost rows with no usage
flagged. Docs numbers given their run or marked not quotable. Reviewed (HIGH: the missing-usage flag missed the
harness's -1; fixed with the free lanes kept free; MEDIUM and four LOW fixed: only game files count as unfinished,
UNSTAMPED status, the baseline line always listed). Head 3b8e0df3. Docs numbers were traced and recompute.
Audit 12 (read-only: where tokens and requests go per decision, from the free game's request log) started 11:45.
Plan: answer-routing, seat-reads, combat-asks, game-start-end and scoring-truth land together (one closing chain on
fix/scoring-truth, epoch 115) after fix/completeness is merged.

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
