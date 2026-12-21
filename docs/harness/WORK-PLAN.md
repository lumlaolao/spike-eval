# Work plan: what is left (updated 2026-12-19, after PR #503)

The plan of 2026-11-14, with every item that was open then, is
[history/WORK-PLAN-2026-11-14.md](history/WORK-PLAN-2026-11-14.md); the one before it is
[history/WORK-PLAN-2026-10-19.md](history/WORK-PLAN-2026-10-19.md). Update this file when an item is finished or the
owner decides something. Keep it short: an agent reads it before choosing work.

## The goal (owner, 2026-12-17)

A benchmark in which the model plays the whole game with no restriction, that keeps separating models as they get
stronger, and that is cheap and fast to run. **And, since 2026-12-21 (owner): the environment to train our own model
on, measured by this benchmark.** The old student-training track stays removed (2026-12-17); training now goes through
`eval/rl/` (its README is the start-to-finish guide), on boards no suite holds.

## Where things stand

The landings so far:

- **2026-12-18** (PR #499): the critique fixes, the training track and four retired arms removed, every cost with a
  choice routed to the seat, swallowed exceptions counted, acceptance in two tiers (a 90 s check tier by default),
  fifteen uncalled scripts deleted, a lighter process (one review, a short CLAUDE.md).
- **Second:** reasoning effort as a named condition; a context-length refusal as its own cause; the review tools
  count unreadable log rows; the 88 catches that returned a default in silence are counted. Harness epoch 108.
- **Third:** the seat may concede, is offered a cast the test payment rejects, chooses which sources pay
  (`pay_with`), and shortcuts a loop (`repeat`); seats C and D of a pod can be model seats; puzzle intervals know
  the template families; a launcher page (`python3 eval/launcher.py`). Harness epoch 109.
- **Fourth:** a best-of-three match with sideboarding (`run_batch.py --match bo3`, exploratory), and a concession in
  a pod.
- **2026-12-19** (PRs #502, #503): the free keyword gauntlet failed on the merged main and is now a stage of the
  full tier. The mana bound behind an untested offer is an assignment of mana units to symbols, a failed try waits
  for the mana to change, and the bound holds when a trigger adds no mana, a harmonize cast has no creature to pay
  the difference, or a mana conversion does not apply to the cast: failed untested tries in the three gauntlet arms
  went from 1,740 and 75 to none. Harness epoch 111.

- **2026-12-20** (PRs #505 to #507 and the two landings after them): fourteen read-only audits, each suspect
  tested before it was fixed. One fault class in the menu (a check reading something before the cast-time choice
  it depends on); hidden cards stay hidden in the state, the history and the simulate copy; the seat plays a turn
  it controls and chooses a copy's targets; a lost answer cancels a play that can still be cancelled instead of
  choosing for the model; the state says what was kicked, a card's other face, the real cost on the menu, attack
  requirements before the first answer; the panel interval clusters on seeds and a puzzle margin is withheld over
  stale floors; the review sheet shows lost and taken decisions it used to file as "other". Harness epoch 116.
  The audits and reviews are on the `notes/session` branch (`reviews/`).

- **2026-12-21:** the RL environment trains: many attempts a JVM, a curriculum from recorded solutions, a sealed
  training pool, chat-format exports, and a model served on this machine benchmarked for $0. The third hard suite's
  four families are test-only. What it has not had is a real model: no training run has been done.

**No headline score has been played yet** on any frozen panel at a current epoch, and no paid game has used any of
the new answer fields. The last paid games are the 41 Jev games of December (branch `results/jev-2026-12`).

## Open work, in order

1. **Play the two small paid blocks, when the owner approves** (about $3 together): the cache-friendly prompt order
   against the default, and reasoning effort low / medium (the provider default) / high. Six games an arm, read
   before deciding anything. `python3 eval/cost_report.py --by-decision` gives the split per decision type.
2. **Play the new play surface once, paid and read by hand** (the `game-loop` skill): a game where the model can
   concede, pay with named sources, repeat a loop and is offered an untested cast; one best-of-three match; one pod
   with a model in seat C. Free tests cover the mechanics; only a model shows whether the wording is understood.
3. **Play a first STR-AI panel at the frozen epoch**, with its interval and the floor it beats. About 1,670 games a
   model resolve a five-point difference in win rate: say what difference a panel can resolve before quoting it.
4. **A match score.** Best-of-three is exploratory: no panel has sideboards frozen, no baseline (Forge AI against
   itself in a match) is measured, and a match of three or four seats is refused.
5. **What still restricts the seat:** spells that spend before paying (delve, convoke, improvise, assist) are left
   off the untested list on purpose; where mana can come from somewhere the bound cannot count (a repeatable mana
   ability, one in hand, a trigger or replacement that adds mana) every card the test payment rejects is offered as
   untested; a mana ability whose product the harness cannot name cannot be picked with `pay_with`; a text-only
   backend gets none of the new answer fields. A held untested play makes every land-only window of that turn an
   ask: count those asks in a paid game before deciding whether it earns its calls.
6. **The 81 instrumented catches that never fired in free play**, among them the menu checks that answer "not
   playable" on any exception. Only paid games or a wider card pool reach them: read `swallowed_sites` on every game
   line.
7. **Benchmark design:** the held-out split is public with its solutions (make the mined split private); no anchor
   set of models; the hard suites saturate at the bottom (the game model solved 0 of the 5 hardest gen2 boards, one
   kept game each, Wilson [0, 43.4%]; floor 0 is stale (every zero-model arm failed them at an earlier harness:
   those floors carry no epoch, so no margin is quoted); exploratory, not a PUZ score;
   `runs/puzzles/frontier5`, on the machine that ran it, results on branch `results/frontier5-2026-10-26`,
   [PUZZLE-COMPARISON.md](PUZZLE-COMPARISON.md)); the
   generated suites have 6, 7 and 4 template families, too few for a tight family interval.
   **The random baseline is stale and blind to one kind of answer** (found 2026-12-19 re-recording the built-in
   lines): the random arm splits combat damage evenly instead of drawing a split (`decideAllocation`), so it can
   never solve a puzzle whose answer is an uneven split (forge-PS_WAR1: 1/2/4), and the built-in suite's hashed
   random rates were measured at an older harness (re-measured once at epoch 111, forge-PS_STX4 was solved 9 times
   in 40, above the cut-off; AKH1 and GRND 0 in 40; no run kept, so not quotable: re-measure before quoting). Fix both together: draw the split, re-pin the random canary,
   re-measure every suite's free arms and freeze the suites as v2. That changes every random floor, so it is done
   once, before the first PUZ score is quoted. Until then `puzzle_score.py` refuses it (audit 11, 2026-12-20): a
   stored floor now carries the `harness_epoch` it was measured at (`puzzle_baselines.py run` stamps it), and a
   margin over a floor with no epoch or another epoch than the attempts' is withheld (exit 1, the puzzles named,
   the re-measure command printed; `--allow-stale-floors` prints it under a loud STALE FLOORS line). Every floor
   stored before that day has no epoch, so every suite scores stale until re-measured.
8. **Structure:** `LlmSpikeGui.java` is 15,000 lines, 11,000 of them one controller class. Moving whole classes out
   gains little; a useful split breaks the controller by concern (menu, payment, targeting, the repeat), which is a
   design decision. `ARCHITECTURE.md` is 215 KB and read by section.
9. **Small and known:** `forge-builtin` has one stored line that fails replay (forge-PS_WAR1, see item 7); ten
   others were re-recorded on 2026-12-19 as random-arm tapes, which drift again when the harness changes the order
   of its asks. A line that survives needs the search replay to accept a puzzle with no `[acceptance]` section, or
   a written line kept beside a Forge puzzle. The launcher's Forge-window route has not been tried on a machine
   with a display; it plays Commander under Commander rules since 2026-12-20 (unit-tested, not seen on a screen).

## Waiting on the owner

- The text-grammar lane: drop it, or keep its four acceptance stages in the full tier only (the state now).
- The harness-building environment (`harness_env*.py`): delete, or keep in the slow group (the state now). The RL
  environment stays (2026-12-21).
- How a game lost to a model's context limit is scored. Until decided it is not scored and can be replayed, like a
  bridge-down game, under its own reason.
- Which panel score is the headline when games hit the cap: the decisive score drops them, the strict score counts
  them against the model; both now print with the capped count beside them.
- The cache-ordered profile (`v5-cache`) as the default: by the stored paid calls it saves about $0.02 to $0.03 a
  game, and it is a new condition (item 1's paid block measures it).
- An optional `targets` field on the play answer: one request in ten was a target ask after a play ask in the
  measured free game; it needs a paid read to judge.
- The seat's controller reports itself to the engine as an AI (the engine then asks multi-card fetches one card at
  a time and drops cards flagged unsuitable for AI from random pools); the cap of 500 play decisions a turn.
- The older questions carried in the archived plan: benchmark v2, the Forge AI opponent's profile (issue #381), the
  niche-rules puzzles and the third hard suite, the twin puzzles and the misreading probes.

## Owner decisions this plan rests on

- The game model is GPT-6 Luna for every seat and tier unless the owner names another; never Opus. The `claude-cli:`
  lane is for local development only and never in a score.
- Every decision is a tool call; no heuristic decides for the model; a legal action is never hidden; Forge's AI
  never answers for the seat.
- Paid runs need the owner's approval and a budget; say the expected cost first. Never set the egress flag.
- The legacy context profiles are frozen (2026-12-17). Reasoning effort is a named condition (2026-12-17).
- One review per landing; none for a change to docs, tests or comments only (2026-12-18).
