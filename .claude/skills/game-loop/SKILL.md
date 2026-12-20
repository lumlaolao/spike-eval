---
name: game-loop
description: Play ONE game, watch it, notice everything the harness did wrong, fix the harness, then play the next. Use when asked to play a game or "run some games" (a paid game, so say its cost first). Not for testing the harness without a game (acceptance and the gauntlet are free) or for reviewing existing logs (harness-audit). This is the default way games are played in this repository; a batch of many games is not.
---

# The game loop: one match, read it, fix the harness, next match

## Cost of paid runs (moved here from CLAUDE.md, 2026-12-18)

A one-tier Luna game against Forge's AI costs about $0.09 and takes about 18 minutes: mean $0.094 (median $0.067,
range $0.02 to $0.38) on the provider's bill, mean 18.1 minutes (median 12, range 5 to 91), measured on 32 games
(`runs/loop/g01`..`g33` and `pair-4201`, harness epochs 43-70; audit of 2026-11-14). `python3 eval/cost_report.py <runs>` prices
any run (`--plan N` for N more). Always pass `run_batch.py --budget-usd X`. Start with a small block (about six games
per arm), read it, then decide; say the expected cost before any paid run. Play games one at a time with the
`game-loop` skill; a batch is not how the harness is tested. A scored panel is the exception: it runs its cells with
`--jobs` up to the measured ceiling of 6 to 10 `openrouter:` games (`docs/eval/CONCURRENCY.md` section 7;
`run_batch.py` warns above 10).


Wins over a batch tell you almost nothing here: sixteen paired games resolve a 35-point difference.
Every real defect so far was found by READING one game (a harness that attacked for the model, a
retry prompt with no board in it, previews that never worked). So games are played one at a time,
and each is read before the next is played.

**The rule of the loop: a problem is the harness's until the prompt proves the model had what it
needed.** You are looking for decisions the model did not get to make, made blind, or made and had
thrown away. Bad play by a model that was shown everything is recorded as a puzzle candidate and
left alone; it is not what this loop fixes.

## 0. Before the first game

```bash
uptime                                   # above 4 load per core: wait
git status --short                       # start from a clean tree on a branch
tail -40 docs/harness/GAME-LOOP-LOG.md   # what the last games found; do not rediscover it
```

A game runs from an isolated build of your worktree, not from the Forge checkout: an acceptance OUT
(`classes/`, `classpath.txt`, `overlay-sha.txt`). The OUT of your last passing acceptance run is one; a build alone
takes about 20 s: `STAGES="preflight classpath compile" OUT=runs/harness-acceptance/<name> FORGE_HOME=/root/forge bash
eval/harness_acceptance.sh`. `run_batch.py` takes the newest one under `runs/harness-acceptance` compiled from your
worktree's overlay (or `--build <OUT>`), refuses one of any other overlay, stamps the build's `overlay_sha` on the game
line, runs the JVM with the launcher's flags, and does not count a game whose class-load log
(`classload-<seed>-<swap>.log`) shows the harness loaded from anywhere else. So you can edit while a game plays and
the game keeps its build; but build or run acceptance only once it has ended: acceptance's preflight stage (in every
tier and in the build-only command above) fails while any harness game JVM (`forge.spike.LlmSpike*`) is live.

Paid games use only an authorised model and always a budget (`CLAUDE.md`, "Cost of paid runs").
A one-tier Luna game cost $0.05 (Elves, 98 calls, 11 turns) and $0.02 (Burn, 37 calls) on harness-epoch-43, with
most prompt tokens read from the cache; `--budget-usd 0.40` a game is ample. Time is the larger cost: 22 to 91
minutes, about half of it waiting on the provider (the sheet's TIME line says where it went). Decks that ask many
questions (Elves: 29 decisions in one turn) take hours; vary them, and pick fast ones when time matters.

Before paying for a game, the free checks find most defects: `bash eval/keyword_gauntlet.sh` (564 cards in 29
fake-model games), with `GAUNTLET_POLICY=random` (random legal answers; `GAUNTLET_SEED=<salt>` for new ones) and
`GAUNTLET_TOOLS=1` (lookups and previews too). Never edit `eval/keyword_gauntlet.sh` while it runs: bash reads the
script as it goes. The cap is 120 minutes: the seat may think for 32000 tokens (up to 300 s a call)
and make 16 tool calls a decision, and a capped game is scored invalid, so the cap must not end a
game while the model thinks (docs/harness/MODEL-LIMITS.md).

## 1. Play one game

```bash
N=$(printf %02d $(( $(ls -d runs/loop/g* 2>/dev/null | wc -l) + 1 )))     # g01, g02, ...
SEED=<a seed not used in runs/loop yet; not in a reserved block (eval/seed_policy.py)>
python3 eval/run_batch.py --seeds $SEED --exploratory --jobs 1 --budget-usd 0.40 \
  --deck $PWD/eval/decks/<deck>.txt --name-a Seat --name-b ForgeAI \
  --controller-a llm --controller-b ai \
  --smart-a openrouter:openai/gpt-6-luna --fast-a openrouter:openai/gpt-6-luna \
  --memory-tools --lookahead \
  --out $PWD/runs/loop/g$N --cap-minutes 120        # --build <OUT> to name the build
```

Vary the deck and the seating between games (`--deck-a/--deck-b`, add `--pairs` only when you want
both seatings of one seed): a defect usually belongs to a card type, and one deck shows few. The game
model is GPT-6 Luna (owner, 2026-10-15). Play through `run_batch.py`, not a hand-rolled launcher: it
stamps provenance that a direct JVM launch leaves unset: `overlay_sha` reads `unknown`, `discipline` `unspecified`
and `seed_bank` `unregistered` (independent review 2026-10-16, H3).

The defaults are the condition: the faithful profile (`v4-faithful`), one tier with reasoning on every
decision, the mulligan and every priority window with something usable asked of the seat (the
heuristic arms were deleted on 2026-12-17), answers by the `answer` call. The seat may stop being asked
until a point with the call's `yield` field (`end-of-turn`, `my-next-turn`); the opponent's spells always
ask. Passed windows are `t:"window"` rows; yielded ones were the seat's. `--two-tier` and the heuristic
switches are measurement arms only, each its own condition.

## 2. The sheet (mechanical, never skip)

```bash
python3 eval/match_review.py runs/loop/g$N        # the labels in the table below, then TIME, with JSONL lines
python3 eval/tool_audit.py   runs/loop/g$N
python3 eval/plan_audit.py   runs/loop/g$N
python3 eval/defect_analyzer.py runs/loop/g$N | tail -5      # the hard invariants (docs/STANDARDS.md section 4)
python3 eval/cost_report.py  runs/loop/g$N        # dollars: uncached input, cache read, cache write, output
python3 eval/cost_report.py  --by-decision runs/loop/g$N   # calls, $ and seconds by decision type; the slowest calls
```

`--by-decision` is the time view: which decision types and round kinds (`lookup`, `plan-only`, `answer`) took the
calls and the seconds, how many decisions took a round only for a plan, the play windows passed and yielded, the
stalls (a call of 60 s or more) and the ten slowest calls, each marked when its decision was retried.

| On the sheet | Means | It is a defect when |
|---|---|---|
| `TAKEN` | the harness decided without asking (a render failure, a no-budget play pass on a model seat, named `pay_with` sources dropped; a zero-model arm's own picks never are) | always, unless the choice really was forced: say why in the log |
| `LOST` | the model was asked and its answer was not used (`refused twice`, `err:<Class>`, an illegal second block set that stood) | always: open the row, read `raw_reply` and the rounds before it |
| `UNCLASSIFIED` | a fallback reason the sheet does not know, or a model seat's automatic row with no reason, with its JSONL line | always: classify it in `match_review.py` (`LostSpellingTest` names the list) |
| `SKIP` | a priority window the play loop passed without asking while the seat had something usable (`t:"window"` rows; `reason` names the shortcut), or a failed play hidden for its window (legacy profiles) | always, until the shortcut is replaced by a pass the model asked for |
| `TOOL REFUSED` / `FAILED` | the model asked for a lookup and the harness refused or broke (an unknown tool name, a preview the copy could not play) | always |
| `TOOL text-call` | a lookup written as text on a tool ask, not run | when it repeats: the model is not using its function calls |
| `TOOL empty` / `bad-args` | the lookup found nothing or named something not there | when what it asked for exists under other words, or it is something the model reasonably wants (a land drop previewed, a token inspected) |
| `SLOW`, `truncated reply` | retries (an attack the engine refused and re-asked), cut-off replies | when it repeats: it costs time and money and often precedes a `LOST` |
| `LOG` | an AI fallback, an exception, a failed payment, a `[TEXT-PARSE]` or a seat's `[TALLY]` with `ai=` / `textParses=` above 0, a circuit-breaker trip, a play offered with no legal target, a state that did not render | always |
| `NOTE` | the game line's `menu_unpayable`, `untested_*` and `pay_with_dropped` counts | when they explain a TAKEN or SKIP beside them |
| `LEAK` | the prompt showed an engine id, a placeholder or the engine's filter syntax | always |
| `REPORT` | the seat said a question was broken (`report_unclear_decision`) | when the report is true (read every one); a false one is a model mistake |
| `PROPOSAL` | under `PROPOSE_ACTIONS`, all four proposals refused by the engine | never a harness defect by itself (the model's error); read it when they repeat |
| `LINE` | the seat passed priority with mana it made still floating | when the menu lacked the option the line needed; otherwise the model lost its line |

## 3. Watch the game (the part a script cannot do)

Read the game log top to bottom once: `runs/loop/g$N/game-<seed>-<0|1>.log`. Then, for each turn of
the seat, open its decision rows in the JSONL (`prompt`, `options`, `raw_reply`) and ask:

1. **Was it asked?** Every choice a player would make this turn: land, each spell, each ability,
   attackers, blockers, targets, modes, costs, triggers, discards, scry. A choice that happened with
   no row, or with tier `auto`, was not the model's.
2. **Was the right action on the menu?** If a play a human would consider is missing, find out why
   in the engine before calling it a bug (mana, timing, legality).
3. **Did the prompt show what the decision turns on?** The rules text of every card involved, the
   opponent's visible board and mana, what is in the graveyards, what was revealed earlier. Search
   the prompt for it; do not assume.
4. **Did the answer take effect?** The log line after the decision must do what `raw_reply` chose.
   A reply that says one thing and a game that does another is a parser or router defect.
5. **Did it ask for something and not get it?** Every tool call and its result. A model that asks
   three different ways for the same thing is telling you what the harness is missing.
6. **Anything a person watching would call wrong**, even if no row flags it: a creature attacking
   into certain death every turn, a land never played, a pass with mana up and a full hand. Trace
   each to its row. Most turn out to be 1-5.

Ground a rules claim in the engine (`$FORGE_HOME`, card scripts under
`forge-gui/res/cardsfolder/`), never in memory of how a card works.

## 4. Fix what the harness got wrong

One defect at a time, smallest first:

1. Write the test FIRST, from the recorded row (cite the run and the turn). Run it and watch it
   fail: `LineFindingProbeTest`, `NativeToolsTest`, `LookaheadProbeTest`, `SeatObservationTest` are
   where these live. A test that passes before the fix is not a test of it.
2. Fix it in `forge-overlay/` (never the Forge checkout). If the fix changes what the model sees,
   bump the version that covers it (`docs/STANDARDS.md` section 4).
3. If a script missed it, teach the script: `match_review.py`, `tool_audit.py`, or an acceptance
   stage. The loop gets faster every time the sheet catches what you had to read for.
4. With the Forge checkout named (`/root/forge` in the cloud sessions, whose own `FORGE_HOME` may be the unexpanded
   text `$HOME/forge`; `~/code/forge`, the default, on the Mac): `FORGE_HOME=/root/forge bash
   eval/harness_acceptance.sh`, once no game is running (its preflight stage fails while a harness game JVM is
   live). It compiles your worktree into its own OUT, which is also the build the next game runs from: no
   `install.sh` or `mvn install` is needed for a game.
   (`install.sh` plus `mvn -q -pl forge-gui-desktop -am install -o -DskipTests -DskipLaunch4j` in the checkout are
   for the GUI, `play-vs-llm.sh` and `run_batch.py --from-checkout`.) A canary that moved because an automatic path
   changed on purpose is re-pinned with a dated reason; never to make a run pass.
5. Commit with `pr-format`. Land the batch of fixes through a PR and the gate when a natural stop
   comes (a few games, or one large fix), not after every line.

Not everything is fixed on the spot. A defect that needs design goes in the log as OPEN with its
evidence; a model mistake goes in as a PUZZLE candidate.

## 5. Write it down, then play the next game

Append to `docs/harness/GAME-LOOP-LOG.md`:

```
### g07  2026-10-14  seed 61  Burn (seat) vs Mardu Energy (Forge AI)  lost T9  $0.04  build a955cd8d
- FIXED  attackers taken when one creature could attack (TAKEN x6, line 18). Test: aSingleCreature... Commit 37cff95a.
- OPEN   the seat asked to preview PLAY LAND three times (TOOL bad-args, lines 21, 109, 165).
- PUZZLE T6 sacrificed Ajani to Cabal Therapy with Guide of Souls available (line 132).
- clean  mulligan, blocks, targets.
```

Then go to step 1. Stop when the budget the owner gave is spent, or when three games in a row put
nothing new on the sheet and nothing new in your reading; say which.

## What not to do

- Do not launch a batch to "measure" before the sheet is clean: a number from a harness that is
  taking decisions measures the harness.
- Do not fix play. No strategy hints, no heuristics that choose for the model, no fallback to the
  Forge AI. If the model plays badly with everything in front of it, that is the result.
- Do not rebuild or run acceptance while a game is running.
