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

## Merged 2026-12-20 15:29 UTC: PR #508, main = 460d4b55
fix/scoring-truth (batch 2: answer routing, seat reads, combat asks, game start and end, scoring; audits 7-11;
epoch 115, observation v54, answer tool v33, lookahead-preview v22). Evidence: evidence/batch-2 (acceptance 23/23
on d09df6d6, 1662 Java, 1865 Python; gauntlets clean; 640 sweep games: only the "repeat?" cap game left, the 90
failed payments gone; replay as expected).

## Merged 2026-12-20 18:14 UTC: PR #509, main = 06bc35c6
fix/launcher-commander e0a0d1fd (batches 3 and 4: request cost, the review sheet, the launcher's Commander route).
Evidence: evidence/batch-3 (23/23, 1705 Java, 1911 Python; gauntlets 0; sweeps 0,0,0,1,0,...,0 as main).

## Batch 5+6 closing chain: restarted 18:23 UTC on fix/leftovers 58513b9c (worktree /home/user/wt-b5)
The first run failed acceptance on one stale fixture (test_panel_score duplicate files had no decision rows; the
stricter gate made the score NOT VALID): fixed in a55e2740. fix/backlog-6 (four small Python/shell/test fixes:
play-vs-llm.sh keeps the price ceiling, pod seats C and D in the fallback gate, long-context lower bound in the
cost report, a test for a triggered up-to-N ask answered with none) is merged in. A read-only review of
a69cc068..58513b9c is running; a Python-only fix from it needs only the final acceptance re-run.
DETACHED chain /tmp/claude-0/s/443346542116/scratchpad/wt-b5/chain.sh, status in chain.status beside it (epoch 117;
expects only forge-PS_GRND and forge-PS_WAR1 to fail the replay). About 3.5 h. When ALL DONE: fill prs/batch-5.md
(add the backlog items), evidence/batch-5, helper opens the PR (head fix/leftovers), merge by push to main. If the
container restarted: `git -C /home/user/wt-b5 checkout -- eval/suites/verified/` unless the records commit exists.

## Batch 5: fix/leftovers (worktree /home/user/wt-b5; on top of fix/launcher-commander 42d9386b)
Audit 16 (reviews/audit-16-*, the earlier audits' "not checked" lists). All eight were real, each test red first
(3bf032a8..37dab093): the demo page goes through the scorer's checks and withholds PUZ margins over stale floors
(docs cite raw rates); paired mode applies the stale-floor rule; twin runs verify lines; the fallback gate fails
when no decision matched an LLM arm; a crashed file with no seed is unplaced; game 1 of a best-of-three is
announced (faithful only); a divided spell with TargetMin 0 offers zero targets; "mana in any combination" is one
ask of N picks. Reviewed twice and fixed (28ceba15..6e427a78, head 6e427a78): the zero-target offer is for model seats only (the
zero-model arms keep their bounds: no pin or tape should move); epoch 117 set; the fake model repeats picks.
Unit-tested only. PR text drafted: prs/batch-5.md. At landing: merge main in after batch 3+4, closing chain
(copy wt-l15/chain.sh, epoch 117), helper, merge.
The launcher's cost and effort notes were corrected in 42d9386b (reviewed: MEDIUM wording only), committed before
the batch 3+4 chain's final acceptance.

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

## Batches 7+8 ready as ONE landing: feat/pod-seat-fields 4a1d4a28 (worktree /home/user/wt-b8; contains
## fix/pod-seat-checks a08b3310; on top of fix/leftovers c1feb973)
Python: pod seats C and D in the identity gate, served attribution, tool accounting and the lost-decision reader;
rating.py and panel_score.py refuse pods; aggregate leaves pods out of A-versus-B rates; notes when the served model
differs from the one asked or changed within a game. Java, log-only: each `players` entry carries plan, ai_profile,
decisions_bridge_version, dev_lane; `LlmSpikeGui.noteServed` keeps every served id; line-level dev_lane covers C/D.
Both reviewed (reviews/review-batch-7-pods-*, review-batch-8-pod-fields-*), findings fixed. No stamp.
PR text: prs/batch-7.md (fill HEAD_SHA, JAVA_N, PY_N, KW_LINE, SWEEP_LINE). After batch 5 merges: in wt-b8
`git merge origin/main`, push, start /tmp/claude-0/s/443346542116/scratchpad/wt-b8/chain.sh detached (final
acceptance, three gauntlet arms, sweeps fz1 and fz2; about 50 min), then helper (head feat/pod-seat-fields), merge.

## Later candidate (changes the observation, needs a stamp)
- London mulligan bottoms and a tutored top are not recorded as cards the seat knows.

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

## 2026-12-20 20:56 UTC

- PR #510 (fix/leftovers 09d56422, batches 5+6) MERGED: main = 6564958d. Evidence in evidence/batch-5
  (23/23, 1723 Java, 1924 Python; gauntlets clean; 16 sweep runs identical to main at #509; replay at
  epoch 117 as at 116).
- Batches 7+8 (feat/pod-seat-fields): main merged in (c105bd2f, pushed); short chain started 20:56 UTC,
  pid 30794, status /tmp/claude-0/s/443346542116/scratchpad/wt-b8/chain.status (~50 min). When ALL DONE:
  fill prs/batch-7.md (HEAD_SHA c105bd2f, JAVA_N, PY_N, KW_LINE, SWEEP_LINE; re-count test_aggregate),
  evidence/batch-7, helper opens the PR (head feat/pod-seat-fields), merge by push to main.
- After that: free sweeps fz9..fz16 on main overnight, read the defects, fix in a new batch.

## 2026-12-20 21:40 UTC

- PR #511 (feat/pod-seat-fields c105bd2f, batches 7+8) MERGED: main = ffd73709. Evidence in evidence/batch-7
  (23/23, 1726 Java, 1928 Python; gauntlets clean; 4 sweep runs identical to main at #510).
- No branch is waiting to merge. Free sweeps fz9..fz32 started on main's tree (cwd /home/user/wt-b8, build
  wt-b8/final): script and status in /tmp/claude-0/s/443346542116/scratchpad/sweep-main (sweep.sh,
  sweep.status; about 4 min a run, 48 runs, about 3 h). It skips blocks already in sweep.status, so a
  restart after a container restart is the same command.
- Next: read every defect line of the sweeps, test-first fix in one new batch (one worker at a time).

## 2026-12-20 21:55 UTC

- Branch fix/known-library-cards (wt-b9): 81efdde7 (tutored top is the known top; mulligan and scry bottoms shown;
  observation-faithful-v56), d771d8f5 (harness-epoch-118; a pick lasts one read), ec5534b6 (four edge tests).
  Reviewed (reviews/review-batch-9-known-library-*). A worker is adding the Fishing Pole fix to the same branch:
  `tapXType<1/OriginalHost/...>` has no case in the inherited AI cost code, so the offered ability never pays
  (sweep fz9 first-option, g-fz09, 390 lines).
- Its full chain is ready: /tmp/claude-0/s/443346542116/scratchpad/wt-b9/chain.sh (expects epoch 118). Start it
  when the sweeps (sweep-main, fz9..fz32) are done or stopped: kill the sweep.sh pid first, the chain waits for
  running games to end. Fold every seat-side defect the sweeps show into this branch before the chain.
- After it merges: restart the sweeps from the first block not in sweep.status (FROM=N bash sweep.sh) on new main
  (the script's build path is wt-b8/final: point it at the new final build).

## 2026-12-20 22:15 UTC

- fix/known-library-cards (wt-b9) now also has 22fe4128 + 1c476309: a cost naming the granting card (tap: Fishing
  Pole; exile: The Dominion Bracelet; remove all counters: Hankyu, also with none) is paid. Reviewed.
- A worker is on three more items from sweep block fz10 (first-option), same branch:
  1. Station with only a 0-power creature: the seat's candidates copy Forge AI's power>0 filter (hides a legal
     choice) and the tail of visit(CostTapType) rethrows -> game thread dies (g-fz12).
  2. The blockers ask does not say when no blocks is illegal (must-be-blocked); add the engine's verdict on the
     empty declaration to the ask (g-fz07). Moves a stamp.
  3. Brokers Confluence "choose three, same mode more than once": check repeats are accepted, add the test (g-fz02).
- Known and left: "untested tries failed" counts (fz10: 78, Chronostutter 27 in one game) are the designed
  untested-play path, not defect lines.
- Sweeps: about 6 minutes a run; fz9 and fz10 read. Read each later block the same way:
  `sed -n '/^[0-9]* games/,/Forge AI opponent/p' <S>/f-fzN.log`.

## 2026-12-20 22:40 UTC

- wt-b9 head f95eed56 (plus a worker's fix in flight). Since the last note: c7f55d36 and before (Station with a
  0-power creature; the blockers ask's REQUIRED line; the repeat sentence), 4b0b56d3 (review fixes: the repeat
  sentence is faithful-only, legacy tests, refusals in handles, tap throws recorded as swallows; answer-tool-v35),
  f95eed56 (Warlord's Elite: mana and "tap N" tested together; sweep fz12, 60 failures).
- Review of f95eed56 found a HIGH (wrong payer in the new tap test: an unless-cost on an opponent's ability was
  forced to decline). A worker is fixing it with four tests. After its report: a short read-only review of its
  commit, then kill the sweep script (`pgrep -f sweep-main/sweep.sh`), start wt-b9/chain.sh detached (it waits for
  running games; sweeps fz1..fz10), fill prs/batch-9.md (WARLORD_ITEM and REVIEW_EXTRA placeholders too).
- The sweep baseline will not match main run for run on this branch (the fake model now repeats picks when the
  ANSWER line says so, Station candidates changed): read every defect line instead; fz9 first-option must lose its
  390 lines, fz10 its crash, fz12 (not in the chain) its 60.
- Sweep blocks read so far: fz9..fz12, fz13 random. Not the harness's: Forge AI crash on Turtles Forever (fz11
  g-fz08); first-option looping Equip {0} to the turn cap (fz11 g-fz27).

## 2026-12-20 22:58 UTC

- wt-b9 head 0ac9b3f2: 596222f7 (the tap part is tested against the payer; Charismatic Conqueror's unless-cost was
  forced to decline; four bound tests) and 0ac9b3f2 (a cost X defined by the target, Reflecting Mirror, is castable
  only if payable at every legal target, untested if at some, dropped if at none; an unrequested extra: a failed
  payment untaps the {T} cost's own card). A read-only review of both is running (the extra untap is its first
  question).
- Next item (sweep fz15 random, g-fz36): Bellowing Fiend cast from exile under Elite Spellbinder ("costs {2}
  more", `RaiseCost | ValidCard$ Card.IsRemembered+CastSa Spell.MayPlaySource`): the menu showed `cost: {4}{B}` and
  castable, the real cost was {6}{B} and the payment failed. 25 scripts pair MayPlay with RaiseCost. The cost shown
  and tested must be the cost the cast will have.
- Then start the chain; later sweep defects go to the next batch.

## Rollback refunds only mana (found in the review of 0ac9b3f2, item 4; not fixed)
CostPayment.payComputerCosts pays the parts in paymentOrder (Cost.sort: {T} -1, mana 0, put-counter 6, life/energy 7,
remove-counter 8, discard/return 10, exile and sacrifice 15, reveal-chosen/untap 20) and never fills paidCostParts, so
GameActionUtil.rollbackAbility's refundPayment gives back mana only. Branch 1, "paid but has no legal target / the
stack refused it" (PlayerControllerLLM ~5700): every part is already paid, so a sacrifice, discard, exile, life or
counter stays paid while the card goes back to hand (own {T} is now untapped, untapOwnTap). Branch 2, a failed payment
(~5760): mana pays second, so only {T} precedes it, except a mana part paid last (CostPartMana.shouldPayLast, an
exiled-creature cost, order 200), where every other part is paid before the mana fails. Real card: Bone Splinters
(Cost$ B Sac<1/Creature>, ValidTgts$ Creature): the seat targets its own creature A and sacrifices A as the cost; the
stack refuses the spell (no legal target), Bone Splinters returns to hand with {B} refunded, A stays in the graveyard.
Under the rules the spell would be cast and countered on resolution; here A is lost and the card kept. Not run as a test.

## 2026-12-20 23:05 UTC

- wt-b9 head d1e725e0 (review fixes: per-target suppression of a failed target-defined-X play, the payer on the
  tap-type search, "up to N targets" is untested, the own-{T} untap on the stack-refused branch). A worker is on
  the Elite Spellbinder item (a may-play cast that costs {2} more is shown and tested at its base cost). After its
  report: one read-only review of d1e725e0 + its commit, then the chain.
- Candidates for the NEXT batch (not in this one):
  1. Rollback refunds only mana (section above): the stack-refused branch should not lose paid parts.
  2. Sweep fz15 first-option g-fz01: Chain of Smog ("that player may copy this spell") looped copy after copy
     between the seat (always YES) and Forge's AI until the wall-clock cap. The 500-decision turn cap counts play
     decisions only (`play(turn-cap)->PASS`); a model that keeps confirming would pay for calls until the 120-minute
     cap. Check whether the turn cap should count every ask of the turn (it is one of the owner's open decisions:
     report, do not change the cap's value).
  3. X defined through `Count$`, `Remembered$`, `Sacrificed$` or a sub-ability's SVar is still priced at X=0.

## 2026-12-20 23:30 UTC

- wt-b9 head a905b5dd: 810c8569 (every priced spell is priced as the cast spell: a may-play cast shows and tests
  its source's raise; Elite Spellbinder) and a905b5dd (its review's fixes: a cost static that reads the target makes
  the play target-dependent, Mavinda; the unless-cost's own tap part in the real payment; a second failure of a
  many-target untested play holds it back). A read-only review of a905b5dd is running.
- EARLY ACCEPTANCE on 810c8569 (detached worktree /home/user/wt-b9x, OUT scratchpad/wt-b9x/acc): PASS 23/23, 1779
  Java, 1928 Python, pins unchanged (floor A/108/1828, random A/55/365, commander B/51 and C/37).
- The sweep script was stopped by me at 23:14 after fz16 (r-fz17 finished on its own, no status line). Blocks read:
  fz9..fz16. Resume after the merge with FROM=17 on the new main's build.
- Next: act on the review of a905b5dd, then start wt-b9/chain.sh detached (full chain, sweeps fz1..fz10).

## 2026-12-20 23:40 UTC

- wt-b9 head 39f6a1e6 (the second-failure hold-back removed: a many-target play is never held back; the three
  notes after a failed untested payment are asserted). All reviews recorded under reviews/review-batch-9-*.
- THE CHAIN IS RUNNING: started 23:37 UTC, pid 25997, script and status in
  /tmp/claude-0/s/443346542116/scratchpad/wt-b9 (chain.sh, chain.status). Stages: acceptance, five-suite replay
  at epoch 118 (expects only forge-PS_GRND and forge-PS_WAR1 failed), records commit + push, final acceptance,
  three gauntlet arms, sweeps fz1..fz10 random then first. About 4 h (end about 03:40 UTC).
- The sweep counts will differ from main (the fake model now repeats picks; Station; menu changes): read every
  defect line. fz9 first must not show Fishing Pole (390 on main); fz10 first must not show the Station crash;
  known not-the-harness lines: g-fz29 no finished game (fz2 first), Forge AI's own crashes, policy loops.
- When ALL DONE: fill prs/batch-9.md (HEAD_SHA, JAVA_N, PY_N, KW_LINE, SWEEP_LINE, REPLAY_LINE), evidence/batch-9,
  pr_format check, helper session opens the PR (head fix/known-library-cards), merge by push to main. Then restart
  the sweeps: copy sweep-main/sweep.sh with B pointing at wt-b9/final and cwd /home/user/wt-b9, FROM=17.
- If the chain is gone without ALL DONE (container restart): `git -C /home/user/wt-b9 checkout --
  eval/suites/verified/` unless the records commit exists, then restart chain.sh detached.

## 2026-12-20 23:55 UTC (next batch, branch fix/payment-rollback, worktree /home/user/wt-b10, on top of 39f6a1e6)

- f0917747: a play short of its minimum targets is undone BEFORE anything is paid (it was paid, refused by the
  stack and rolled back with only mana refunded: Bone Splinters with no target chosen lost the sacrificed
  creature). The recorded example (a target sacrificed as the cost) is already right by the rules: the spell is
  cast and does nothing. Scanners match both log forms. A read-only review is running, with a reading question on
  the turn cap (what it counts; Chain of Smog's copy loop).
- Still open there: Back from the Brink (exile from graveyard, mana paid last): a failed mana payment leaves the
  card exiled; needs a snapshot restore or an engine patch.
- This batch needs its own chain after batch 9 merges (merge main into wt-b10 first).

## For the owner (added 2026-12-20 23:58 UTC; nothing changed in code)
- A game in progress has no spend stop: `--budget-usd` is checked between games only; inside a game the bounds are
  10,000 smart + 10,000 fast calls a seat and the wall-clock cap. The per-turn cap counts play decisions only, so
  a model that keeps saying yes inside one resolving spell (Chain of Smog's copy loop with Forge's AI) is bounded
  only by those. Details: reviews/review-batch-10-rollback-2026-12-20.md.

## 2026-12-21 00:05 UTC

- THE BATCH 9 CHAIN WAS STOPPED BY ME (00:00 UTC): acceptance on 39f6a1e6 passed (496 s), rules-sample replayed
  36/0, but forge-builtin had 3 failed: forge-PS_ZNR2 is new. Its first menu lost a play: `menu: unpayable by
  test: Agadeem's Awakening {X}{B}{B}{B}` (5 castable on main, 4 on the branch). A legal X spell hidden by this
  branch's pricing changes. eval/suites/verified/ was restored with `git checkout`. Logs: scratchpad/wt-b9/
  znr2-old and znr2-new; one-puzzle suite scratchpad/wt-b9/znr2-suite.json.
- A worker is reproducing it test-first, fixing the cause and checking what else the cause hid. Then: a read-only
  review of that commit, restart wt-b9/chain.sh detached (unchanged script).
- Next batch (wt-b10, fix/payment-rollback): b0d2acec (review fixes; a real splice test reaches the backstop).
  Analysis of 215 failed untested tries in sweeps fz9..fz17: about 210 come from `manaUpperBound` returning
  "unlimited" (so the colour check is never reached): B1 a mana ability with a mana cost and no tap (Urn of
  Godfire) 143; B2 an extra-mana Aura trigger anywhere, even the opponent's (Wolfwillow Haven) 28; B3 a
  mana-costed source that is tapped, with mana in the pool (Signets) about 32; B4 counter-spending sources 6;
  colour proper 4. True bounds proposed for B1, B2, B3 and colour (about 60 lines together). To implement
  test-first on wt-b10 after batch 9 is back in its chain. Also noted: the untested note says "make the mana
  with the mana abilities on this menu" when the seat has none.

## 2026-12-21 00:15 UTC

- wt-b9 head e2c0c46e fixed the ZNR2 regression (cause: a905b5dd took every target-reading cost static in play,
  even one no target of the spell can meet: Terror of the Peaks beside a graveyard-targeting spell). The chain was
  restarted at 00:05 and KILLED by me at 00:08: the review of e2c0c46e showed the zero-model arms lose
  target-dependent plays main offered them (they have no untested list). eval/suites/verified/ is clean.
- A worker is building: arms are offered a target-dependent play payable at some target, in main's list position;
  a multi-target part is castable at its dearest price; an exact-X target list keeps the static. Then the
  one-puzzle replay, then restart wt-b9/chain.sh (move the old chain.status aside first). Consider a last short
  read-only review of that commit in parallel with the chain.
- Lesson for briefs: any change to what is "castable" must say what the zero-model arms get, and the stored puzzle
  lines are the regression test for it (replay the forge-builtin suite before the full chain: about 6 minutes).

## 2026-12-21 00:30 UTC  (the owner's new goal: work until 8pm tonight, read as 8pm Pacific = 04:00 UTC, then stop)

- wt-b9 head c74e38d4 (arms are offered a target-dependent play payable at some target, in main's list position;
  a multi-target part is priced at its dearest set; an unannounced-X target list keeps the static). Its review
  is recorded (MEDIUM and LOW notes carried to the next batch; clean on the deciding question).
- THE CHAIN IS RUNNING on c74e38d4: started 00:19 UTC, pid 7720, scratchpad/wt-b9/chain.sh and chain.status.
  Sweeps trimmed to 6 blocks (fz1, fz2, fz9, fz10, fz12, fz15) to end about 03:10 UTC. Land it if ALL DONE with
  expected results (prs/batch-9.md placeholders HEAD_SHA, JAVA_N, PY_N, KW_LINE, SWEEP_LINE, REPLAY_LINE).
  A wind-down check is scheduled for 03:40 UTC (trig_01Pfa2zwCLtcz6TpnY5YYBp4).
- wt-b10 (fix/payment-rollback) = b0d2acec + a merge of wt-b9's head (35e945d0). A worker is building the true
  mana bounds for untested plays (B3 tapped costed sources, B1 converting abilities, B2 Aura triggers), told to
  stop by 03:20 UTC. This batch is NOT landing tonight: it needs its own review and chain (epoch 119).

## 2026-12-21 00:55 UTC

- Batch 10 (wt-b10, branch fix/payment-rollback, head 18d6b9c9, pushed) is WRITTEN AND UNIT-TESTED, waiting for
  batch 9 to merge: the pre-payment undo (f0917747, b0d2acec), the true mana bounds (644f66a4 converters, e25456f3
  land Auras, ee814323 chosen colour; 3b5a8457 a test), the untapper sequence test (de8a093d: the review's HIGH
  was not a defect), the reducer-guard test (e78ca60d), "X or less" target lists checked at the most X (e4765138),
  harness-epoch-119 (18d6b9c9). MenuTruthTest 103/103. Reviews: reviews/review-batch-10-*.
- To land batch 10 (next session): `git -C /home/user/wt-b10 merge origin/main` after batch 9 is on main, push,
  then `(setsid nohup bash /tmp/claude-0/s/443346542116/scratchpad/wt-b10/chain.sh > .../chain.out 2>&1 &)`
  (full chain, expects epoch 119, sweeps fz1 fz2 fz9 fz10 fz12 fz14 fz15; about 3 h). PR text: prs/batch-10.md
  (placeholders HEAD_SHA, JAVA_N, PY_N, KW_LINE, SWEEP_LINE, UNTESTED_LINE, REPLAY_LINE). If the scratchpad was
  cleared, rebuild the chain script from wt-b5's pattern (LEFT-OFF sections above describe it).
- Batch 9 chain at 00:47: acceptance PASS on c74e38d4; rules-sample 36/0, forge-builtin 30/2 (the two known),
  hard-gen3 68/0, hard-gen 116/0; hard-gen2 running.

## 2026-12-21 01:15 UTC

- Batch 10 head is now aa13ea93 (pushed): the Signet group was two causes. A tapped mana-costed source still lent
  its colours to the colour check (`manaUnits` kept an ability whose other costs cannot be paid); and a costed
  source beside pool mana made the total unlimited (now `netSourceBound`: the pool plus each source once at its
  output minus the least its cost takes; Signet +1, Guild Globe 0; no bound if a static reduces ability costs or
  an output cannot be read). MenuTruthTest 105/105.
- aa13ea93 HAS NOT BEEN REVIEWED. Before batch 10's chain: one read-only review of aa13ea93 whose question is
  whether `netSourceBound` is a true upper bound (a source usable more than once: an untap-self mana ability, a
  non-tapping costed ability that nets mana, a source whose cost can be paid by another costed source in a cycle),
  and whether dropping an ability whose other costs cannot be paid from `manaUnits` can remove a colour the seat
  can still make. Then update prs/batch-10.md (the Signet line under Not done is now fixed; add the review).

## 2026-12-21 01:20 UTC

- Batch 10 head is b68ca15e (pushed): the review of aa13ea93 is done and fixed (one shared net count for adding
  and subtracting; a reducer-guard test). MenuTruthTest 108/108. Batch 10 is READY for its chain next session
  (steps in the 00:55 section; prs/batch-10.md is current except the evidence placeholders).
- The Combo miscount does NOT affect batch 9 (its adding side is the engine's estimate, which counts the same way).

## 2026-12-21 02:35 UTC  CURRENT STATE (read this section first)

- main = ffd73709 (PR #510 and #511 merged on 2026-12-20). Nothing else is merged.
- BATCH 9 (wt-b9, branch fix/known-library-cards, head da85f30d, pushed). Its complete chain ran on b78cdf8a and
  was as expected EXCEPT one regression found by the sweep (fz1 random: Builder's Bane tagged castable with no
  legal target and no red mana, 4 FAILED-to-pay lines; main says not castable). Fixed in da85f30d (14 lines, a
  test from that position; the ZNR2 puzzle still replays). Because the code changed, the whole re-check runs
  again: CHAIN3 started 02:23 UTC, pid 26310, script scratchpad/wt-b9/chain3.sh, status
  scratchpad/wt-b9/chain3.status, outputs in scratchpad/wt-b9/{acc3,final3,c3}. Stages: acceptance, five-suite
  replay with --record at epoch 118, a second records commit + push, final acceptance, three gauntlet arms,
  sweeps fz1 and fz10. Expected end about 04:20 UTC.
- TO LAND BATCH 9: run `bash /home/user/notes/land-batch-9.sh`. It checks every expected result and prints
  `LAND OK <head>` (having filled prs/batch-9.md and evidence/batch-9) or `DO NOT LAND: <reason>`. Only on LAND OK:
  commit and push notes/session; create a fresh helper session (create_session, source
  https://github.com/lumlaolao/spike-eval, model sonnet) that only opens the PR with `gh api -X POST
  repos/lumlaolao/spike-eval/pulls` (head fix/known-library-cards at that sha, base main, text from
  notes/session prs/batch-9.md, as for #510 and #511); wait for `git ls-remote origin 'refs/pull/*/head' | grep
  ^<sha>`; then in /home/user/spike-eval: checkout main, ff-only to origin/main, `git merge --no-ff --no-commit
  origin/fix/known-library-cards`, check `git diff --cached --quiet origin/fix/known-library-cards`, commit with
  subject "Merge pull request #N from lumlaolao/fix/known-library-cards" and the PR title + body wrapped to 100
  columns + the two trailers (the python snippet is in this session's history; the body is everything before the
  last `---`), `git push origin main`.
  On DO NOT LAND: merge nothing; write the reason here.
- BATCH 10 (wt-b10, branch fix/payment-rollback, head a83909b0, pushed: b68ca15e, a merge of batch 9 up to da85f30d (MenuTruthTest 109 of 109), and the fake model answering a required block) is written, unit-tested and reviewed; it
  needs `git merge origin/main` (after batch 9 lands; also merge origin/fix/known-library-cards if batch 9 has not
  landed, to pick up da85f30d), then its own full chain: scratchpad/wt-b10/chain.sh (epoch 119). Text:
  prs/batch-10.md.
- The owner's goal was "work until 8pm tonight then stop" (8pm Pacific = 04:00 UTC) and, later, "keep going and
  merge when its done". I told the owner at about 02:25 UTC that the re-check ends after 8pm and that one merge-only
  step is scheduled for after it; everything else stops at 04:00 UTC.
- After both batches: restart the free sweeps on main from block fz17 (sweep-main/sweep.sh with FROM=17, its build
  path B pointed at a current acceptance OUT and cwd at a worktree of main).
- For the owner (unchanged, nothing done in code): a game in progress has no spend stop and the per-turn cap
  counts play decisions only (reviews/review-batch-10-rollback-2026-12-20.md).

## 2026-12-21 03:50 UTC STOPPED FOR THE NIGHT (read this section first; it replaces the one above)

- main = 6c905d85: batch 9 merged as PR #512 (fix/known-library-cards at 1f66ae41). The re-check on the
  final code was clean: acceptance 23/23 twice (1791 Java, 1928 Python, every pin unchanged), 464 stored puzzle
  lines replayed with only the two known forge-builtin failures, three gauntlet arms 0 defect lines, sweeps fz1
  random/first 0 and fz10 random 0; fz10 first 4 lines, all the fake model's blockers answer (fixed in batch 10).
  Evidence: evidence/batch-9; status file kept at scratchpad/wt-b9/chain3.status.
- Nothing is running: no chain, no worker, no sweep, no scheduled step (the 04:25 merge step was deleted).
- No paid game has been played.

NEXT (in this order):
1. Batch 10: /home/user/wt-b10, branch fix/payment-rollback, head 46c0c070 (main merged in, pushed). Not yet run:
   `bash scratchpad/wt-b10/chain.sh` (acceptance, replay with --record at epoch 119, final acceptance, three
   gauntlet arms, sweeps fz1 fz2 fz9 fz10 fz12 fz14 fz15). Commit a83909b0 (the fake model answers a required
   block) has had no separate review. Then fill prs/batch-10.md, helper session opens the PR, merge.
2. Restart the free sweeps on main from fz17.
3. Owner decisions listed earlier in this file stay with the owner.

### 03:55 UTC addendum (batch 10, done in the last minutes before the 8pm stop)
- wt-b10 head is now a7ed74b2 (pushed): main merged in (46c0c070) plus one refactor of the fake model
  (the random policy uses block_counts; behaviour unchanged, fake-model tests pass).
- Early full acceptance on a7ed74b2: PASS 23/23, 1808 Java, 1929 Python (evidence/batch-10-early/summary.txt).
- My read of a83909b0 (the fake model answers a required block): LOW, nothing blocking. Refusals do arrive as
  `ERROR:` tool results in the same conversation, so its pair counter works; the random policy can still lose a
  required block when both drawn pairs are illegal (a limit of the fake, not the harness).
- Still to run for batch 10: the closing chain (scratchpad/wt-b10/chain.sh), then PR and merge.
- 03:58 UTC: sweep block fz10, first-option policy, on batch 10's early build: 40 games, 0 defect lines (4 on
  batch 9), 0 untested tries failed (89 on batch 9). The fake-model change does what it was meant to.
- Stopped at 04:00 UTC (8pm Pacific), as the owner asked. Nothing is running.

## 2026-12-21 22:15 UTC WORKING (owner: "work on the benchmark so i can work on training", "train our own model")

- Batch 10: closing chain running since 21:29 UTC (scratchpad/wt-b10/chain.sh). Then PR and merge.
- feat/train-ready (/home/user/wt-train, head 6f94e37f, feat/str-heldout merged in): the RL environment, demos,
  curriculum, training pool, exports, a model served on this machine ("local/"), the held-out panel. Reviewed once
  (HIGH: near-copies of held-out boards in the pool); every finding fixed in 6f94e37f. Python tests of the touched
  files pass. Missing: the pool manifest eval/rl/pools/train-v1.json (1000 boards drawn in scratchpad/pool2/train-v1,
  `draw --seed 1 --spec copy=6,elf=25,fling=5,grave=25,ping=200,red=450,splice=20,storm=270`; demos then `seal`),
  acceptance, PR.
- fix/random-allocation (/home/user/wt-alloc, a6fca51b): I read the diff, no defect. Needs acceptance, a re-pin of
  the random canary if it moved, tapes re-recorded.
- perf/puzzle-sessions (/home/user/wt-sess, a worker, on a6fca51b): many puzzles in one JVM (11 of 14 s of a
  puzzle JVM is loading the cards).
- After those: re-measure every suite's free arms at the new epoch and freeze suites v2 (WORK-PLAN item 7).
- Measured (6 boards x 10, random policy, epoch 118): 29/60 solved from 2 decisions before the end, 27/60 from 4,
  5/60 from 8, 0/60 from the beginning.
- No paid game played.

## 2026-12-22 01:25 UTC: training work

- Batch 10 landed: PR #513, main b473ee20 (epoch 119). Evidence in evidence/batch-10. The two sweep lines left (fz2
  g-fz29, fz15 g-fz01) are fake-model loops batch 9 had too.
- feat/train-ready (c75922a0, epoch 120, /home/user/wt-train) is next: TIER=full acceptance in the scratchpad's
  tr/acc1, PR text prs/train-ready.md, review reviews/review-train-ready-6b6ff431.md. Land with `land.sh` here.
- Then: re-record the drifting lines (PS_MKM4, PS_GRND, PS_WAR1), `verify --record` every suite at epoch 120, resume
  the free baselines (scratchpad v2/run.sh, resumable), freeze the v2 suites.
- Then the free sweeps on main from fz17. No paid runs.

## 2026-12-22 02:00 UTC: the training work is on main

- feat/train-ready landed: PR #514, main d7678f79 (epoch 120). Acceptance 23/23 at 0aa10901 (evidence/train-ready).
- Commits are made as `Claude <noreply@anthropic.com>` since 2026-12-22 (the stop hook asks for it).
- Running: the free baselines of all five suites at epoch 120, scratchpad v2/run.sh from /home/user/wt-train (do not
  edit that worktree while it runs; it resumes if killed). PS_GRND alone takes about an hour.
- Next: freeze the measured suites as v2 (WORK-PLAN item 7), one PR; then the free sweeps on main from fz17.

## 2026-12-22 05:15 UTC: suites v2 in progress (branch data/puzzle-suites-v2, worktree /home/user/wt-v2)
- main = d7678f79 (PR #514). Owner's goal: benchmark ready so they can train; "Continue until Tuesday".
- Found while re-measuring floors: forge-PS_ACR1 random seed 37 ran the JVM out of memory. Cause: an Announce$ X
  that mana pays (Kozilek's Command) was asked 0..2147483647. Fixed in 9dfe54eb (mostPayableManaX), harness epoch
  121, test anAnnouncedXThatManaPaysStopsAtWhatTheManaPays (red then green). Acceptance full tier PASS 23/23 at
  9dfe54eb: 1821 Java, 2002 Python, pins unchanged (scratchpad acr/acc1, also the build the floors use).
- 5a commit after it: verify --write retires an active puzzle whose line fails; freeze --version.
- Floors re-measured at epoch 121 from /home/user/wt-train (detached at 9dfe54eb; do not edit while lanes run):
  scratchpad v3/ (lane.sh, rules50.sh, build_v2.sh, chain.sh; status files v3/status and v3/build.status).
  forge-builtin and rules-sample done; hard-gen3, hard-gen, hard-gen2 running; then rules-sample's random arm at 50
  rollouts (its v1 count: at 40 RP_151 and RP_210 read 22% and 25% and would be dropped for sampling alone).
- chain.sh then builds each v2 suite: verify --write (retire failed lines), freeze --version 2 into
  wt-v2/eval/suites/puzzles-<s>-v2.json, verify --record. v1 files stay (recorded results score against them).
- Expected status changes in forge-builtin: STX4 dropped (random 9/40); AFR3 was dropped at 15/40, now 0/40 because
  the opponent's precast Revel in Silence is honoured, but its line (cast Pharika's Libation) no longer plays and
  1,540 random playouts found none: dropped, no_verified_line. GRND and WAR1 dropped the same way.
- Left after the freeze: point README, rl/README, PUZZLES.md, WORK-PLAN items 7 and 9, acceptance's scoring stage
  at v2; tests; full acceptance (no JVM running); PR; merge. Then free sweeps from block fz17.

## 2026-12-22 05:55 UTC: seat fixes reviewed clean; final floors running
- Branch data/puzzle-suites-v2 (worktree /home/user/wt-v2), head 5 commits of seat fixes ending 0bc7585b plus a
  test-only commit. Harness epoch 121. Fixed (each with a red-then-green test in GoldenChecksTest):
  announced mana X unlimited (PS_ACR1 out of memory); "pay any number of times" count taken by Forge's AI code;
  "you may pay {X}" in a trigger cost never asked; non-X counts asked by script variable with no limit; count lost
  on the move to the stack (Taste of Paradise free life); March cycle hidden when only castable by exiling; a
  cost-lowering count asked among the values that pay; counts forgotten after cancel/activation; effect-cast spells
  carry the count and the seat picks the cards; optional trigger text placeholders.
- Reviews (same reviewer, four passes): reviews/review-suites-v2-{17271126,0caaf698,0e505ae0,0bc7585b}.md:
  HIGH, MEDIUM, MEDIUM, CLEAN.
- Acceptance full tier on 0bc7585b (scratchpad acr/acc5): 22 PASS, 1 FAIL = one Python test's hand-built
  arguments (fixed in the next commit); Java 1837/1837, pins unchanged. Final head needs its own run.
- Floors: scratchpad v4/ (lane.sh, build_v2.sh, chain.sh), build acr/acc5 (overlay 25c44608673a), from
  /home/user/wt-train detached at 0bc7585b. Started 05:52 UTC, about 100 minutes, then chain.sh freezes v2 into
  wt-v2/eval/suites and records the replays. Do not edit forge-overlay in wt-v2 before that (the build must match).
- Uncommitted in wt-v2 on purpose until the v2 files exist: v1->v2 paths in README, rl/README, PUZZLES, DEMO, JEV,
  acceptance's scoring stage, puzzle_solve/twin docstrings; CommittedSuiteVersionsTest in test_puzzle_suite.py.
- Known gaps left (not in this PR): an effect cast that announces no count still pays non-mana costs through
  ComputerUtil.playStack with AiCostDecision (ownership row says so); Goblin Polka Band's "at random" targets are
  asked of the seat; forge-PS_AFR3 has no line (1,540 random playouts found none).

## 2026-12-22 08:15 UTC: suites v2 and the announced-count fixes are on main
- PR #515 merged: main = 6516a2a6 (harness epoch 121). Acceptance full tier PASS 23/23 at b6ed45d8 (1837 Java,
  2006 Python, pins unchanged); review CLEAN at 0bc7585b after four passes. Evidence: evidence/suites-v2/,
  reviews/review-suites-v2-*.md, prs/suites-v2.md.
- v2 suites: forge-builtin 23 active (19 open, 4 held out), rules-sample 29, hard-gen 116, hard-gen2 236,
  hard-gen3 68; floors at epoch 121, lines recorded at 121. `puzzle_score.py` scores them (checked end to end
  with a loopback fake model on hard-gen3 held out: exit 0, headline printed with floors).
- Any later HARNESS_EPOCH bump stales the floors: make v3 with the four commands in PUZZLES.md "Suite versions"
  (about 100 min free). Batch seat fixes first.
- Next: free sweeps on main from block fz17 (random and first policies), reading what they find. No paid runs.
- Candidates seen, not fixed: effect casts with no announced count pay non-mana costs via AiCostDecision; Goblin
  Polka Band's random targets are asked of the seat; forge-PS_AFR3 has no line.
- 08:15 UTC: free sweeps restarted on main (6516a2a6), blocks fz17..fz24, random then first policy, 40 games each:
  `FROM=17 TO=24 bash <scratchpad>/sweep-main/sweep.sh`, status in sweep-main/sweep.status, build acr/acc7.
  Read each block's defect lines when it ends; fz2-first g-fz29 and fz15-first g-fz01 style fake-model loops are
  known. Disk was cleared of merged batches' scratch output (38 GB free).

## 2026-12-22 13:50 UTC (session resumed 12:39 after a container suspension; goal: work 6 h, to about 18:40)
- The container is suspended when the session is idle: background jobs only run while the session works. The
  sweeps from fz17 did one block (fz17 random: 0 defect lines) and stopped; not restarted yet.
- FOUND: the training guide's step 3 (`rollout.py --policy demo` over the pool) crashed on main at board 365 of
  988 (red_41fec2e6dc0b): eval/rl's server took a second ask with byte-identical messages (two Glacial Rays
  spliced onto one spell) for a retry and answered it with the previous action. Fix on branch
  fix/rl-identical-asks (worktree /home/user/wt-rl, head 57f53298): the bridge numbers its requests
  (X-Harness-Ask, loopback only), the env keys on it. No epoch bump. Acceptance full PASS 23/23 at 9b6ab125
  (acr/accrl3; 1839 Java, 2008 Python); the head after it changes one test and a README wrap, needs its own run.
  Reviews: reviews/review-rl-identical-asks-{1f9c6591,9b6ab125}.md (MEDIUM then LOW, all fixed).
  Running: the whole-pool demo replay on build acr/accrl3 (scratchpad rl/full.sh, status rl/full.status), about
  60 min from 13:43. Then: acceptance on 57f53298, PR text prs/rl-identical-asks.md (fill the @@ marks), land.
- Branch fix/effect-cast-costs (worktree /home/user/wt-ec, head d89f9b6f, harness epoch 122, NOT to merge before
  v3 floors): effect-cast spells paid by the seat (playStackSeat: LlmCostDecision, legallyPayable), targets
  "chosen at random" drawn, announceType (Liquid Fire), verify --write drops a retired candidate. Under review
  (reviews/review-effect-cast-costs-d89f9b6f.md when done). After review clean: merge main (with the rl fix) in,
  acceptance into acr/acc122, then scratchpad v5/lane.sh (A: `1 grnd mkm4 hard-gen3`, B: `2 rest rules-sample
  hard-gen hard-gen2`), v5/chain.sh -> v3 suite files in wt-ec, docs v2->v3, test for v3, acceptance, PR, land.
  lane.sh runs from /home/user/wt-train: check it out at the measured commit first.

## 2026-12-22 14:56 UTC: the rl fix is on main
- PR #516 merged: main = c0ea6db1 (epoch 121, v2 floors stand). The whole pool replays on it: 988 of 988 valid and
  solved, 32,197 SFT examples, 61 min at --jobs 3 (evidence/rl-identical-asks/). Acceptance 23/23 at 57f53298.
- fix/effect-cast-costs (wt-ec) now holds main's tree plus the epoch-122 fixes: head ba6c62c7 (merge of the rl
  branch). Reviews: reviews/review-effect-cast-costs-{d89f9b6f,622c1f65}.md (MEDIUM then LOW; fixed in 622c1f65,
  ae47ebee). Acceptance running into acr/acc122; then wt-train checkout at that head, v5/lane.sh A `1 grnd mkm4
  hard-gen3` and B `2 rest rules-sample hard-gen hard-gen2`, v5/chain.sh; then v5/switch_docs.py in wt-ec, remove
  the v2 suite files and verified records, PUZZLES.md "Suite versions" for v3, PR text prs/effect-cast-v3.md.
  Do NOT merge this branch without the v3 files: main must not sit at epoch 122 with floors at 121.

## 2026-12-22 15:25 UTC
- v3 floors running since 15:13 from /home/user/wt-train at 15fe7686 (build acr/acc122, overlay 4258c88782df;
  later commits on the branch are Python, tests and docs only). Lanes: scratchpad v5/ (status in v5/status,
  v5/build.status); chain.sh then writes eval/suites/puzzles-*-v3.json and verified records into wt-ec.
- wt-ec head 25fe5700: + runner_error candidates stay candidates; README timings; env `legal` names a cancel row
  as picked alone (`alone`) and a repeatable pick (`repeat`), random/first policies follow (step 6 of the guide: 36
  attempts, 3 invalid before, 0 after). Review third pass: reviews/review-effect-cast-costs-15fe7686.md (MEDIUM,
  fixed in 46f91ba8); commits after 15fe7686 not re-read by the reviewer yet.
- After the chain: in wt-ec run `python3 <scratchpad>/v5/switch_docs.py`, `git rm` the v2 suite files and
  verified/*-v2.json, rewrite PUZZLES.md "Suite versions" for v3, WORK-PLAN item 7 (epoch 122, v3), run
  test_puzzle_suite/test_doc_paths, full acceptance (no JVM running), fill prs/effect-cast-v3.md, land.
- Checked on main today: guide steps 2-4 whole pool OK; step 6 OK; `openrouter:local/<name>` lane accepted with
  a loopback stand-in server (no key, no egress opt-in).

## 2026-12-22 17:26 UTC: epoch 122 and suites v3 are on main
- PR #517 merged: main = 463e259c. Harness epoch 122; suites v3 (identical to v2 in every status and floor, v2
  removed); acceptance 23/23 at 248111cc (1849 Java, 2010 Python); reviews reviews/review-effect-cast-costs-*.md
  (five passes, last LOW). Evidence evidence/suites-v3/. PR #516 (rl identical asks) merged before it.
- On main now: effect casts paid by the seat and refused only by the rules; random targets drawn; announceType;
  the training env numbers its requests and its `legal` names a cancel row (`alone`) and `repeat`.
- Next: free sweeps on main from fz17 (sweep-main/sweep.sh, build acr/accv3). Read defect lines; batch any seat
  fix (each epoch bump needs suites v4: PUZZLES.md "Suite versions").
- Open, small: no test reaches playStackSeat's rollback; CreatureType/Opponent announce branches untested;
  forge-PS_AFR3 has no line; fake_model_server.may_repeat matches card text ("may repeat this process").

## 2026-12-22 18:26 UTC: end of the six-hour window
- main = 463e259c (epoch 122, suites v3). Today's merges: #516 (training env: identical asks), #517 (effect casts,
  random targets, announced choices, `legal` alone/repeat, suites v3).
- Sweeps on main (build acr/accv3): fz17..fz21 random and first, 400 games: 0 defect lines except fz19 first, 2
  lines = one decision the fake model lost on a free-text ask ("Name a planeswalker type", Deification, 97 legal,
  none listed: the stand-in cannot name one). fz22 finished after this note, also clean (480 games in all); go on
  with `FROM=23 TO=28 bash <scratchpad>/sweep-main/sweep.sh` (a block's two runs take about 17 min).
- Seen, not a defect, worth a look when the menu is next touched: with a repeatable mana source in play (Lord of
  the Forsaken's pay-life mana, spendable only on graveyard casts) every unpayable card is offered as untested,
  even a {G} spell that mana can never pay (fz18: 15 and 51 failed untested tries in one deck). WORK-PLAN item 5
  describes the rule; a colour- and restriction-aware bound would cut the tries. It changes the menu: epoch bump.
- The container suspends when the session is idle: nothing runs between turns.

## 2026-12-22 18:45 UTC: OPEN DEFECT found in the last sweep run (not fixed; the six-hour window had ended)
- fz23 random, game g-fz13 (deck with Vexing Scuttler, an emerge card): `[HEADLESS] game thread threw:
  java.lang.StackOverflowError`, exit 3, no finished game. Evidence: evidence/sweep-fz23/ (the trace and the deck).
- Cause, read from the trace: while the seat is asked a real emerge sacrifice (choosePermanentsToSacrifice ->
  decideCost -> decideMany -> snapshot), the snapshot prices the hand tags (SeatObservation.handList -> castTag ->
  offerCheck -> seatCanPay -> CostAdjustment.adjustCostByEmerge), which calls choosePermanentsToSacrifice again;
  `payingForReal` is still true from the outer payment, so the pricing call asks again and builds a snapshot
  again, without end.
- Fix to try: PlayerControllerLLM.choosePermanentsToSacrifice, emerge/offering branch, line 9622 on main
  463e259c: `if (!payingForReal || askingConvoke) return new CardCollection(most);` should also return when
  `PRICING_FOR_SNAPSHOT` is set (the rule "no model ask while pricing"). Test first: an emerge card being cast
  with a second emerge card (or the same card priced as a hand tag) in hand, real seat: the cost ask must return.
  No epoch bump expected (it only stops a crash), so the v3 floors stand; it still needs acceptance and review.
- Probably older than today's changes (none of today's code is in the cycle), but not checked on an older build.
