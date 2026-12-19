# Work plan: what is left (updated 2026-12-19)

The plan of 2026-11-14, with every item that was open then, is
[history/WORK-PLAN-2026-11-14.md](history/WORK-PLAN-2026-11-14.md); the one before it is
[history/WORK-PLAN-2026-10-19.md](history/WORK-PLAN-2026-10-19.md). Update this file when an item is finished or the
owner decides something. Keep it short: an agent reads it before choosing work.

## The goal (owner, 2026-12-17)

A benchmark in which the model plays the whole game with no restriction, that keeps separating models as they get
stronger, and that is cheap and fast to run. Not a stronger student: the training track was removed on 2026-12-17.

## Where things stand

- **The landing of 2026-12-18** (PR #499): the critique fixes, the training track and four retired arms removed,
  every cost with a choice routed to the seat, swallowed exceptions counted, acceptance in two tiers (a 90 s check
  tier by default), fifteen uncalled scripts deleted, a lighter process (one review, CLAUDE.md at 50 lines).
- **Stacked on it, each with its own PR:** the review tools count unreadable log rows and the gate checks skipped
  tests; the 88 catches that returned a default in silence are counted; reasoning effort as a named condition and
  the context-length refusal handling (harness epoch 108).
- **No headline score has been played yet** on any frozen panel at a current epoch. The last paid games are the 41
  Jev games of December (branch `results/jev-2026-12`).

## Open work, in order

1. **Play the two small paid blocks, when the owner approves** (about $3 together): the cache-friendly prompt order
   against the default, and reasoning effort low / medium (the provider default) / high. Six games an arm, read
   before deciding anything. `python3 eval/cost_report.py --by-decision` gives the split per decision type.
2. **Play a first STR-AI panel at the frozen epoch**, with its interval and the floor it beats. About 1,670 games a
   model resolve a five-point difference in win rate: say what difference a panel can resolve before quoting it.
3. **The restrictions left on the seat** (review of 2026-12-17): the seat does not choose which lands pay; a cast is
   left off the menu when the harness's own test payment fails; no shortcut for a loop; no concession; no
   best-of-three with sideboards; in a pod only seats A and B can be a model.
4. **The 81 instrumented catches that never fired in free play**, among them the menu checks that answer "not
   playable" on any exception. Only paid games or a wider card pool reach them: read `swallowed_sites` on every game
   line.
5. **Benchmark design:** the held-out split is public with its solutions (make the mined split private); puzzle
   intervals ignore that the generated suites come from seven template families; no anchor set of models; the hard
   suites saturate at the bottom (the game model solved 0 of 5 of the hardest).
6. **Structure:** `LlmSpikeGui.java` is 14,000 lines and every agent reads it in pieces (30% of agent usage was
   reading code): move its self-contained classes to their own files, with no behaviour change. `ARCHITECTURE.md`
   is 194 KB: move its dated history out.
7. **Small and known:** review items M1 to M6 of the isolated-build change (the card-script patch is not in
   `overlay_sha`; `launch` is not in the batch condition); `forge-builtin` has 11 of 30 stored lines that fail replay
   at every epoch since 101; the launcher GUI for format, decks and model.

## Waiting on the owner

- The text-grammar lane: drop it, or keep its four acceptance stages in the full tier only (the state now).
- The RL and harness-building environments (312 tests): delete, or keep in the slow group (the state now).
- How a game lost to a model's context limit is scored. Until decided it is not scored and can be replayed, like a
  bridge-down game, under its own reason.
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
