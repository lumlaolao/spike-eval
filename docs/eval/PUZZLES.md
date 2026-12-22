# PUZ: the puzzle suite (how it is built, run and scored)

PUZ is the third headline score (`CLAUDE.md`). A puzzle is a hand-built position with a goal and a turn
limit; the solver either meets the goal or does not. **The rules engine decides, not us:** Forge's own
puzzle mode (`Puzzle.addGoalEnforcement`, unmodified at the pinned engine) puts a hidden "Puzzle Goal"
card in the solver's command zone that makes the solver lose at the limit unless the goal is met. No
answer key, rollout or scoring code of ours decides an attempt. `LlmSpikePuzzle` only reads the outcome.

This replaces the rollout-graded design in `EVAL-DESIGN.md` §3.3 for the suites built so far. Positions
mined from our own games (§3.1–3.2) join the same format later as `source.kind: "mined"`, with a goal
Forge enforces ("Win" or "Survive" by turn N).

## Files

| File | What it does |
|---|---|
| `eval/puzzles/puzzle_format.py` | the record and suite format, validation, the split, `forge-candidates`, `freeze`, `check` |
| `eval/puzzles/puzzle_baselines.py` | the free arms (random, pass, first, floor, Forge AI), reference lines, tiers, `verify` |
| `eval/puzzles/puzzle_solve.py` | runs one model on one split of a frozen suite, k attempts per puzzle, with `--budget-usd` |
| `eval/puzzles/puzzle_score.py` | scores one solver on one split, every number beside its floors |
| `eval/puzzles/puzzle_watch.py` | reads a `puzzle_solve.py` run while it plays or after: per-puzzle state, cost and flags |
| `eval/puzzles/puzzle_twin.py` | twin cards: renames every card on a board (`make`, boards and a manifest under `runs/`) and writes the twin scripts, regenerated from the checkout's originals, into a checkout (`install`, which refuses to delete another manifest's twins unless `--keep`/`--replace`; `uninstall --forge F` removes exactly what install wrote and names, without deleting, any file it did not write); `suite` writes the twin records (`twin_of` with the original's split, `original_pzl_sha256`, `twin_set_sha256`) and refuses one whose board is not its original renamed; `verify --suite F` re-checks a suite's twins (exit 1 on any it cannot verify, and on a malformed manifest, which every command refuses with a message; what `validate_puzzle` and `eval_only` do with a missing or malformed manifest: `docs/harness/ARCHITECTURE.md`); `puzzle_baselines.py probe` refuses a twin board whose scripts are not installed; `puzzle_score.py --twin-results` pairs a twin's score with its original's; `install.sh` installs the scripts when `TWIN_MANIFEST` is set; a twin name of another length moves the seat's description cut |
| `eval/tests/test_puzzle_suite.py` | Python tests (no JVM) |
| `LlmSpikePuzzle.java` | runs one puzzle headless, many seeds per JVM (`PZL_SEEDS`), one result row each |
| `PuzzleJobs.java`, `eval/puzzles/puzzle_sessions.py` | many zero-model runs in one JVM ("Many runs in one JVM") |
| `PuzzleArms.java` (+ `PuzzleArmsTest`) | the zero-model arms and the draw tape that makes a random rollout replayable |
| `eval/suites/puzzles-*.json` | frozen suites |

## A puzzle record (`puzzle.v1`)

- `id`, `split` and `status`:
  - the split is `sha256(id)`: about 30% are held out, and no one picks which;
  - the status is `active` (scored), `dropped` (measured and excluded, with `flags` saying why) or
    `candidate` (not yet measured, or not proven solvable).
- `goal`: Forge's goal and turn limit, read from the `.pzl`.
  - A goal Forge has no case for is refused, since Forge would silently enforce "win" instead.
  - So is a turn limit that can never fire.
- `pzl` and `pzl_sha256`: the position.
  - `forge:NAME.pzl` is a puzzle Forge ships (`forge-gui/res/puzzle` in the pinned checkout).
  - Most of those are third-party works (Possibility Storm, Gathering Magic, Pauper Puzzles and
    others), so they are read where Forge distributes them and not copied here.
  - The hash catches a checkout whose file differs.
- `baselines`: solves and attempts for each free arm: `random` (uniform over the same legal menus the
  model sees), `pass`, `first`, `floor`, `ai` (Forge's AI as the solver) and, when measured (`--arms greedy`; not in
  the frozen v1 suites, and not a default arm), `greedy` (the one-move-deep preview floor; `GreedyBridge`, see
  docs/harness/ARCHITECTURE.md), stored with the condition it ran under (`condition`: its env and the harness
  epoch; the record is refused without it). A puzzle `greedy` solves is one move deep.
- `reference_line`: the proof that the position is solvable in this engine. It is one of:
  - a random rollout's draw tape and seed, replayed by the `script` arm, which must not drift and must
    reach the goal;
  - when random never solves the puzzle, a Forge AI solve's seed and game-log hash, replayed by seed,
    which must reproduce the same log.
  - a rules puzzle's search proof (`arm: search`, below);
  - a generated board's own `[solution]` (`arm: written`, with the step count it was gated at), replayed as
    written against Forge's AI, which must play every line and solve (the hard suite, below).
- `verification`: the result of that replay, with the engine commit. A search re-proof may prove the puzzle on another
  line; then `replay_line` and `replay_solver_actions` name it (#269).
- `tier`:
  - 1: Forge's AI solves at least half its attempts;
  - 2: it does not, and the line takes three or fewer solver actions;
  - 3: four or more.

- `difficulty`, `tier_v2` and `skills` (additive, `docs/harness/BENCHMARK-V2.md` section 4), computed from the
  proof, never typed in (`puzzle_format.difficulty`, `tier_v2`, `skill_tags`; `puzzle_baselines.py retier`):
  - `L` solver actions; `D` the solver's search draws with two or more values and `B` the product of their sizes
    (capped at 10^12), so `B` is the size of the answer space the proof searched (an order over n items is n-1
    draws, a subset ask one draw per option), not the menus a player sees; `O` opponent choice points, counted
    only for a proof against the search opponent (null against Forge's AI); `T` turns played, from the puzzle's
    start turn (the next one when it starts in CLEANUP) and capped at its `Turns:` limit, null without the
    pzl's `Turns:` header or a real end turn; `board_objects` the cards in both players' battlefield, hand,
    graveyard and exile;
  - `tier_v2`: 3 when `L >= 6` or `O >= 2`; else 2 when `L >= 3`, `O >= 1` or `T >= 2`; else 1 when
    Forge's AI solves at least half, 2 when it does not; null without a proof, its turns, its opponent count or
    (for a short line) the AI's rate. Difficulty, `tier_v2` and `skills` are all null when the pzl cannot be read or
    is not the file `pzl_sha256` names, and `prove`, `run` and `retier` refuse such a record before anything runs.
    `B` is recorded but is not a tier-3 trigger until it counts the menus the seat is shown, not the search's
    draws (RP_035, one cast Forge's AI solves 4/4, read `B = 92160` from `puzzle_baselines.py prove --suite
    eval/suites/greedy-check-v0.json --ids rules-RP_035 --budget 600 --unique-budget 0 --write <copy>`, then
    `run --arms ai --baselines-only` and `retier` on the copy). The AI's rate that splits a short line between
    tiers 1 and 2 rests on its default seeds `1..4`, so 2/4 and 1/4 land in different tiers within one wide
    interval. The thresholds are the proposed ones, to be refit after the first full run;
  - `skills`: the tags that can be read off the source and the proof (rules application, sequencing, combat
    arithmetic, long lines, adversarial, multi-turn, restraint). Hidden information is not tagged.

An active puzzle needs the three floor baselines (random, pass, first), a verified line and a tier.

**Floors carry their epoch** (audit 11, 2026-12-20). Each baseline record `puzzle_baselines.py run` (re)measures
stores `harness_epoch`, the one epoch its rows were played at (none for a mix). `puzzle_score.py` withholds every
number a floor enters (the headline margin, the floors, `normalized`, each puzzle's `margin`) when a scored puzzle's
floor has no epoch or another epoch than the attempts': it names the puzzles, prints the `run --ids ...
--baselines-only` command that re-measures them, prints the raw solve rate with no floor, and exits 1 (0 for a pilot,
`--ids`). `--allow-stale-floors` prints the margin under a loud `STALE FLOORS ALLOWED BY FLAG` line. In paired
mode the rule applies to every run (audit 16): a paired or `--against` run whose floors are stale for its own
epoch is named the same way, the cross-k floor rates (`floors from k alone`) print as withheld, and the exit is 1
unless the flag lets them through; a paired run's floors count only where they enter a number (a cross-k pairing
with no `--against`), so a same-k pairing withholds nothing and exits 0. The twin line's floors (`--twin-results`)
follow the same rule over the original and twin runs. The v1 suites' floors
were stored before that day and carry no epoch; the current suites' floors were all measured at one epoch
("Suite versions", below).
Random must solve it at most 20% of the time; anything easier measures luck and is dropped.

## Building a suite

```bash
STAGES="preflight classpath compile" bash eval/harness_acceptance.sh   # an isolated build
python3 eval/puzzles/puzzle_format.py forge-candidates --suite forge-builtin --out runs/puzzles/candidates.json
python3 eval/puzzles/puzzle_baselines.py run --suite runs/puzzles/candidates.json --rollouts 200 -j 4 --write runs/puzzles/measured.json
python3 eval/puzzles/puzzle_format.py freeze runs/puzzles/measured.json --out eval/suites/puzzles-forge-builtin-v1.json
python3 eval/puzzles/puzzle_format.py check eval/suites/puzzles-forge-builtin-v1.json
```

- Everything here is free: the baseline JVMs point the model at a closed loopback port and carry no
  API key.
- The compile stage writes `overlay-sha.txt` beside `classes/`: the hash of the overlay sources it compiled
  (`benchmark_version.overlay_sha_of_checkout`, the `overlay_sha` run_batch.py stamps), the same before and after
  javac or the stage fails. `puzzle_baselines.py` and `puzzle_solve.py` run only a build whose hash is this
  checkout's: `--build DIR` is refused when it is another or missing, and with no `--build` the newest matching
  build under `runs/harness-acceptance/` (by compile time, not name) is used, or none and the command to build one
  is printed. `--allow-stale-build` runs a named old build anyway (`ALLOW_STALE_BUILD=1` for
  `scripts/puzzle-gate/run_one.py`). The build is recorded in `build.json` in each JVM's run directory (build dir,
  its hash, the checkout's, whether it was stale) and by `puzzle_solve.py` in `puzzle-run.json` and each puzzle's
  `batch-manifest.json`, only there: a puzzle result row carries no overlay hash. `scripts/puzzle-gate/gen_gate.py`
  checks its `--build` the same way before playing any board and passes `--allow-stale-build` on.
- Runs share JVMs ("Many runs in one JVM", below); `--fresh-jvm` before the command gives each its own.
- `run` can be split into stages with `--arms` and `--ids`, since baselines accumulate in the record.
- `run` writes the manifest after every puzzle. `--resume` with the same `--out-dir` and `--build`
  reuses each arm whose rows that build already wrote for exactly the requested seeds, so a killed run
  continues where it stopped. Rows from another build (another classes dir, or a `build.json` naming another
  compiled overlay or none) or a partial seed set are run again; `gen_gate.py --resume` reuses a line on the same
  terms.
- A frozen suite carries `suite_sha256`, computed over everything that defines a score: ids, file
  hashes, goals, splits, statuses, tiers, the random rate and the engine commit. Editing a frozen
  suite breaks the hash, and every tool then refuses it.
- `puzzle_baselines.py verify --suite S` replays every stored line. Run it after an engine bump: a puzzle whose line
  no longer reaches the goal is retired. `--write FILE` writes the manifest with that done: an active puzzle whose
  line replayed to the end and failed, or that has none, is `dropped` with the flag `no_verified_line`; so is a
  candidate whose line failed or that carries the flag already (a puzzle retired in the last version is a candidate
  to the next `run`; one never measured stays a candidate, and so does one whose `run` failed). A candidate whose
  line replays again is active or dropped as its floors decide. It stays in the suite unscored, so the training
  guard still holds its board out. A replay the wall-clock cap stopped decides nothing: that record is written as it
  was read, named, and the command exits 1. A frozen suite is never written over.
- `puzzle_format.py freeze MANIFEST --version N --out FILE` stamps a new version of a suite.
- **A score needs its lines replayed on its own epoch (E28).** A line is played through the seat's menus, so a menu or
  payment change at a later harness epoch can hide one step, and the puzzle is then a certain failure scored as the
  model's. `verify --suite S --record` writes the run to `verified/<suite>.json` beside the suite (the harness epoch
  the lines replayed on, from the result rows; the suite version; the build's overlay; the active puzzles whose line
  failed or that have none). `puzzle_score.py` refuses a score at an epoch with no record for that suite version, or
  with an active puzzle of the split in either list, and names them. An `--ids` pilot is not a score and needs none.
  Run `verify --record` on every suite after any change that moves `HARNESS_EPOCH`.

### Suite versions

Each suite is in `eval/suites/` twice: v1 and the current version. **Score on the current one, v3.** v1 is kept
because the recorded runs were scored against it (`eval/puzzles/rules-pilot/benchmark-v1/`, the demo page); its
floors carry no epoch, so the scorer quotes no margin over them.

The current version holds v1's boards on the same splits (`CommittedSuiteVersionsTest`), with every free arm
played again at one harness epoch on one build and every stored line replayed there (`verified/<suite>-vN.json`, 0
failed). It was first made on 2026-12-22 as v2 at harness-epoch-121 (PR #515) and made again the same day as v3 at
harness-epoch-122 (overlay 4258c88782df), when the seat's interface moved; v2 was removed, no run having been
recorded on it. From v2 to v3 no status and no floor changed, on any of the 490 records.

| Suite | Records | Active (open / held out) | Random rollouts a puzzle | What changed from v1 |
|---|---|---|---|---|
| `puzzles-forge-builtin-v3.json` | 34 | 23 (19 / 4) | 40 | 26 were active. PS_STX4 dropped (random solved 9 of 40). PS_GRND and PS_WAR1 dropped, `no_verified_line`: their tapes drift. PS_AFR3, dropped in v1 at random 15 of 40, is solved 0 of 40 now that the opponent's precast Revel in Silence is honoured; its line (cast Pharika's Libation) no longer plays, 1,540 random playouts and a 3,000-rollout search found no other, so it stays dropped |
| `puzzles-rules-sample-v3.json` | 36 | 29 (29 / 0) | 50 | no status changed |
| `puzzles-hard-gen-v3.json` | 116 | 116 (84 / 32) | 40 | none: every free arm 0 on every board |
| `puzzles-hard-gen2-v3.json` | 236 | 236 (156 / 80) | 40 | none: every free arm 0 on every board |
| `puzzles-hard-gen3-v3.json` | 68 | 68 (44 / 24) | 40 | none: every free arm 0 on every board |

The floors are good for attempts played at harness-epoch-122. **A change that moves `HARNESS_EPOCH` makes them stale
again** (the scorer withholds the margin and prints the command). Making the next version of a suite, about 100
minutes of free machine time for all five on four cores (the two slow built-in puzzles, PS_GRND and PS_MKM4, take
about 37 minutes each on their own):

```bash
B=<a build of this checkout>; S=eval/suites/puzzles-hard-gen3
python3 eval/puzzles/puzzle_baselines.py --build $B run --suite $S-v3.json --rollouts 40 -j 2 --baselines-only \
  --resume --arms random,pass,first,floor,ai,greedy --out-dir runs/puzzles/v4/out --write runs/puzzles/v4/measured.json
python3 eval/puzzles/puzzle_baselines.py --build $B verify --suite runs/puzzles/v4/measured.json \
  --write runs/puzzles/v4/verified.json      # replays every line; retires a puzzle whose line fails
python3 eval/puzzles/puzzle_format.py freeze runs/puzzles/v4/verified.json --version 4 --out $S-v4.json
python3 eval/puzzles/puzzle_baselines.py --build $B verify --suite $S-v4.json --record
git rm $S-v3.json eval/suites/verified/puzzles-hard-gen3-v3.json   # only v1 and the current version are kept
```

`greedy` is an arm of the generated suites only; the rules sample takes `--rollouts 50`.

### Many runs in one JVM

Loading the card database takes most of a puzzle JVM's life, so `puzzle_baselines.Build.run` plays zero-model runs in
sessions: a JVM started with `PUZZLE_JOBS=1` (`PuzzleJobs.java`) loads it once, then plays one run per JSON line on its
stdin and answers each with the exit code a process of its own would have had.

- A run sets only `PuzzleJobs.NAMES` (`JOB_NAMES` in `puzzle_sessions.py`): the puzzle, seeds, tape, output directory,
  controllers, solver model, cap and the two search budgets. Everything else in the environment is one value for the
  whole JVM: two runs that differ in it get two JVMs, and Java refuses a run that names another setting.
- Before each run `PuzzleJobs.fresh` puts the harness's statics back as a new JVM has them. `PuzzleJobsTest` reads every
  mutable static by reflection, so a new one fails the test until it is reset there or named with why it may stay.
- What a run prints goes to its own `jvm.log`. What the JVM prints outside any run (its startup) is kept apart and joins
  the `jvm.log` of a run the JVM died in.
- `puzzle_sessions.Pool` keeps at most two idle JVMs (about 0.9 GB each) beyond the `-j` that play.
- A run over its timeout costs its JVM (exit -9), and a JVM that dies loses the run it was playing: that run is reported
  as a dead JVM is and never played again by itself. A JVM ends itself after a run that left a game thread behind, and
  on an exhausted heap (`-XX:+ExitOnOutOfMemoryError`).
- A run with a model (`puzzle_solve.py`), a probe and a step search always have a JVM each.

## Proving a puzzle against every opponent reply

```bash
python3 eval/puzzles/puzzle_baselines.py prove --suite S.json [--ids a,b] --budget 1500 -j 4 --write S2.json
```

- Runs `CONTROLLER_A=search CONTROLLER_B=search` (`PuzzleSearch.java`): both seats choose from the legal
  menus through one shared line of choices, and the search finds a winning line, then beats every other
  opponent choice on it, recursively. The result is the record's `proof`.
- `proven`: a strategy that wins against every opponent choice the engine offers, each leaf a Forge-scored
  solve; the main line replays twice to the same game log. `not_found`: the budget ran out, never "unsolvable".
  `--opponent ai` proves against the Forge AI's replies only.
- A rollout stops after `PZL_SEARCH_MAX_DRAWS` choices (default 3000), outside its prefix only, and counts as
  not solved: a random completion can loop (an ability activated forever) until the wall-clock cap or the heap
  ends it, and is not drift (prove-v1 called PS_ELD1, PS_DOM0 and PS_M204 drift for this).
- A subtree whose every line has been played is never replayed (rollouts are deterministic given their line),
  and its solves are remembered.
- Not yet branched on: the engine seed (one seed per proof). The search arm branches over every split of combat
  damage and of a divided spell ("distribute 5 damage"); the random arm draws one legal split (since
  harness-epoch-120) and the script arm replays it; the pass and first arms split evenly.
- Why: `BENCHMARK-V1.md`, "What a puzzle must pass before it is frozen".

## Step regret: which decision lost a winnable attempt

```bash
python3 eval/puzzles/step_regret.py <attempt dir> --out runs/step-regret/<name> --budget 600 --jobs 2 \
  [--refine-budget 2400 --refine-most 2] [--resume]
```

- Position K is the game after the seat's first K decision rows. The runner (`REPLAY_HANDOVER=K`) replays them
  exactly (`ReplayBridge`), hands the seat to the search arm with no draw from the engine RNG, and searches the
  rest against the recorded opponent (Forge AI) on the recorded seed: `proven`, `unwinnable` (every line played,
  none capped), `not_found` (no verdict) or `drift`. The seat switches inside row K's write, so the rest of that
  hook runs the arm's branches (no yield, no CANCEL); each rollout is a `drift` unless its first decision after K is
  the recording's row K+1, asked the same way. Rows: `step-search.jsonl` per search, `step-regret.jsonl`
  (`t: "step_regret"`, `t: "step_regret_summary"`) per attempt; `--summary <out dirs>` prints the verdict totals.
- Against a deterministic opponent a lost win never comes back, so the scan runs from the end and stops at the
  first proven position. The regret decision is exact only when the next position is `unwinnable`; else the
  summary gives `last_proven_k`, `first_unwinnable_k` and a bracket. The floor at an exact step forces each
  option (`REPLAY_FORCE`): options kept / n, exact only when every option is decided. v1 forces play and
  single-choice decisions only.
- **Limit, measured.** The 4 failed claude-cli attempts of `hard-splice-06dad20af5b3` (epoch 80, replayed on
  epoch 82, budget 600, the boundary refined at 2400): 72 searches, no drift. The last 7 to 8 positions of each
  attempt are `unwinnable` (seconds to 20 minutes); 38 searches at 600 and 3 at 2400 came back `not_found`; one
  position is proven (C seed 1, K=4). So no attempt got an exact regret step and no floor was taken: C seed 1 is a bracket (K 4 to 10), the
  other three only a bound (lost by K=10 to 12). About 6 CPU-hours at 2 JVMs. The board's own model (`puzzle_gen.splice_best`, a check, never the verdict) puts
  the regret at casting the second Desperate Ritual before a Lava Spike could carry it (the damage reachable before and
  after it: `eval/research/2026-11-06-step-regret-board-model.md`)
  in all four. The prover's unwinnable side needs every line played, which a 4-spell position with pings does not
  allow at 2400 rollouts: step regret is exact near the end of a long board and a bracket elsewhere
  (`docs/harness/HARD-PUZZLES.md`).
- **On a splice board, the model labels every position** (`python3 eval/puzzles/step_regret_board.py <attempt dir>
  --search <step-regret.jsonl>`): it reads the state from each recorded prompt and values it with
  `puzzle_gen.splice_best`, refusing anything outside the model. Model-derived, never an engine proof: on the 4
  attempts above it agrees with all 31 decided search positions (the "all lost" baseline: 30) and puts the regret
  step at the second bare Desperate Ritual in each (floor 1/4, or 2/6 in C seed 1); its assumptions are in
  `eval/research/2026-11-06-step-regret-board-model.md`. `--scripts DIR` writes an engine witness per position it
  calls winnable (the recorded prefix, then its line) for `puzzle_baselines.py line`; `--witnesses DIR` checks each
  game reached the recorded position: all 18 were proven.

## Proving a written line

```bash
python3 eval/puzzles/puzzle_baselines.py line --pzl eval/puzzles/hard/h_1.pzl [--script L.txt] [--seeds 1..3]
```

- A puzzle's `[solution]` section (or `--script`) holds one line per decision in the words the seat is shown:
  `cast Lava Spike`, `opponent` (a target), `Desperate Ritual` (a splice pick), `Mountain; Mountain` (two picks),
  `Grizzly Bears -> Hill Giant` (a block), `none`, a number. A line names the option whose label starts with it;
  ` ... ` skips ahead in the label (`activate Tundra ... Add {U}`); `at [T2] PHASE: line` waits for that step.
  `untap: Mountain; Swamp` names the permanents to keep untapped when a payment asks; a handle after the label
  (`activate Smuggler's Copter @27`) tells twins apart; `0 6` (space-separated numbers) answers a damage or
  amount split; `yes` / `no` answer a confirm (`ScriptBridge.java` holds the full grammar).
  The section is in the file the solver never reads; it is a public answer, so a held-out puzzle keeps its line out
  of the public repository. The generated hard suites are the exception while the repository is private (owner,
  2026-10-21): their held-out boards carry their `[solution]` and `Rule:` lines, which must be stripped (and kept
  outside the repository) before it is made public.
- It is played by the model seat with `SMART_MODEL_A=script:<file>` (`ScriptBridge.java`) under the condition a
  paid run pins with the tools off, so the line meets the menus a model meets. A priority menu the next line does
  not fit is passed (the line waits); every other decision it does not fit is a drift, recorded on the row
  (`script_drift`), and the rest of the game is answered by the do-nothing option.
- Exit 0 only when every seed played every line (`script_played`) and solved. A drift can still solve (the
  do-nothing answers can stumble into the acceptance state), so the solve alone is never read. The verdict also
  refuses a row where a play the line chose did not happen (`plays_not_made`, counted by the seat; the list is on
  `PlayerControllerLLM.playsNotMade`); a cancel the line wrote is its own choice and is not counted.
- Forge's AI is the opponent by default: the line is then proven against its replies only. `--opponent search`
  runs the prover with the written line as the solver (`CONTROLLER_A=llm` on a `script:` spec, `CONTROLLER_B=search`):
  every draw on the search line is the opponent's, so `proven` means this one fixed line beats every reply the
  engine offers, and `not_found` names the reply that beats it (`refutation_line`, RP_141 with one attacker: the
  Persecutor blocks it; the verdict says whether the line lost or drifted under it). A reply under which the line
  drifts counts as beaten; one under which it wins before its last line does not. Uniqueness is not searched (the
  line has no solver choice on the search line to vary).
- `--minimality` replays the line with each action removed in turn and exits 0 only when every removal fails. An
  action is the line that opened it (a priority play, an attack, a block; the row's `script_actions`) and the lines
  after it; removing a line's only action plays the pass arm. A removal is replayed relaxed (`script:relaxed:<file>`):
  a decision the next line does not fit takes the do-nothing answer and the line keeps its place, so the rest is
  played as far as it goes. Only a game played out and lost counts as "fails"; a solve is "played" (the action is
  not needed), and a drift, the cap, a deck-out, a lost play or a line that stalled with lines unplayed (a play
  that can never fit again, as a source the removed action would have untapped) is "inconclusive". Against Forge's
  AI only, on the first seed. The record is `minimality.json` in the output directory, each removal with its verdict
  and its skipped and unplayed counts.

## Rules puzzles: an acceptance state and one solution

A rules puzzle (made from a question in `eval/puzzles/modern/puzzles.jsonl`; triage in `eval/puzzles/rules/`) adds
an `[acceptance]` section to its `.pzl`: one condition per line on the final engine state, all of which must hold.
Forge ignores the section; `PuzzleAcceptance.java` reads it, and the puzzle is solved when the conditions hold
when the game ends (the Forge goal, usually `Survive`, still bounds the turns), whoever won.

```
[acceptance]
life p1 = 20                                       p0 is the solver, p1 the opponent
count p1 Graveyard "Grizzly Bears" = 1             exact card name, or * for any card
tokens p0 Battlefield "Goblin Token" = 2           tokens only (Forge names them "Goblin Token")
counters p0 Battlefield "Walking Ballista" P1P1 >= 3
winner p0                                          p0, p1 or none
```

A line it cannot read stops the run before any game. A `counters` line names an enum counter (`P1P1`, in any case)
or a one-word keyword counter (`Flying`; the two-word `First Strike` and `Double Strike` cannot be named). Any other
name is refused: Forge makes a custom type for it, so a misspelt one read 0 on every card with no warning (#269). The
few custom types real cards use (Replicating Ring's `NIGHT`, Promise of Loyalty's `VOW`) are refused with it. Result
rows carry `acceptance` (accepted or rejected) and `acceptance_failed` (each failed condition with what was there).

Two things the state does not say. When a player loses, Forge turns face up every face-down card that player owns
(`Game.onPlayerLost`, CR 707.9), so a name condition on a face-down permanent reads its real name whenever the solver
lost: condition on a counter or on `*` instead (RP_199). And setup counter names are case-sensitive with no warning:
`Counters:FLYING=1` makes a custom counter that grants nothing, where `Flying` is the keyword counter (RP_205).

**Uniqueness.** After a proof, a puzzle with an acceptance state (or any puzzle with `PZL_UNIQUE_BUDGET=N`) is
searched for a second solution: every other option at every solver choice on the main line, looking for a line
whose solver actions (its game-log actions) or solver choices the log does not show (a mode, a clone pick, a
number, a card named; card handles dropped) differ, and which is itself proven against every opponent reply. The
choices that make no second solution on their own are not compared either (`UNIQUENESS_NEUTRAL`: an order, a
scry or clash, a confirm, which source paid, ...), and a choice's label drops the object's current size, negative
sizes included (a target shown as "(5/5)" before Mystic Subdual and "(-1/1)" after is one choice), and so does a
planeswalker's current loyalty. The final state is deliberately not compared: the opponent's replies change it too
(RP_045's first check called a line where the opponent's Scavenging Ooze ate a card a second solution).
`uniqueness_difference` lists what differed.
`PZL_SEARCH_LINES` (default 32; 4 gave up on RP_034) bounds the lines tried per choice point.
`uniqueness`: `unique` (none found) or `multiple` (`uniqueness_second_line` and `uniqueness_second_actions`
show it); `uniqueness_exhausted` of `uniqueness_deviations` deviations were played out completely, and when all
were, "unique" is exhaustive rather than "not found within the budget". `uniqueness_unproven_alternatives`
counts other solving lines an opponent reply beat (not solutions). Smoke checks: `eval/puzzles/rules-pilot/
RP_SMOKE.pzl` (unique) and `RP_SMOKE2.pzl` (multiple).

**The misreading probe.** A rules puzzle is only a test of the rule if the play a solver makes who got the rule
wrong does not reach the acceptance state. `python3 eval/puzzles/puzzle_baselines.py probe --pzl <puzzle>
--line "Solver:2:1 Solver:3:0"` (the same `Seat:bound:value` form as a proof row's `line`; an `Opponent:` step
needs `--opponent search`, the only opponent that draws from the line) plays that one line to game end in the search
runner (`PZL_PROBE`), a seeded random play (`--completion-seed`) past it, and reads the final state against
`[acceptance]`. It exits 0 only when the row says `rejected`, and that means one thing: this line plus ONE seeded
random completion failed the acceptance state. It does not mean no completion of the misreading is accepted, so a
probe line must contain the whole misreading (every play the misreading makes, to the end of the decisions that
matter); a line that stops short only shows what one random finish of the first steps did. An `accepted` probe means
the line plus one seeded completion reached the state: for a whole misreading, the puzzle does not test the rule. A
game the draw cap ended, a line that drifted or was not fully drawn, a game the wall clock ended and a game run
without the puzzle's goal enforced are named as no evidence, never as rejected; a puzzle with no `[acceptance]`
section is refused before the JVM starts. The row is `kind: probe`; `puzzle_score` refuses it as no attempt. A probe
plays no model and costs nothing.

The line writer for a probe (`probe_walk.py`) was deleted on 2026-12-18: nothing called it.

### The rules suite

The converted rules puzzles (`eval/puzzles/rules-pilot/manifest.jsonl`, `result: converted`) are built the same way:

```bash
python3 eval/puzzles/puzzle_format.py rules-candidates --suite rules --out runs/puzzles/rules-candidates.json
python3 eval/puzzles/puzzle_baselines.py run --suite runs/puzzles/rules-candidates.json --rollouts 50 -j 2 --write runs/puzzles/rules-measured.json
python3 eval/puzzles/puzzle_format.py freeze runs/puzzles/rules-measured.json --out eval/suites/puzzles-rules-v1.json
```

The full rules suite is not frozen yet. The frozen one is a 36-puzzle sample,
`eval/suites/puzzles-rules-sample-v3.json` (29 active, all on the open split; v1 is the same boards; how it was built:
`eval/puzzles/rules-pilot/benchmark-v1/REPORT.md`).

A rules puzzle is solved when its acceptance state holds, so the arms and the scorer need nothing new. Its reference
line may also be its search proof (`arm: search`): when neither a random rollout nor Forge's AI solves it, the search
proves it again at the gate's budget (`SEARCH_LINE_BUDGET`, opponent `search`, no uniqueness search), and the
verification proves it once more, which must come out proven and accepted (on any line: a rollout capped under load
steers the search elsewhere).

A converted row marked `ai_blind` in the manifest is carried into its record's `source` and dropped with the flag
`ai_blind`: its misreading also reaches the acceptance state against Forge's AI, the suite's scoring opponent, so it
does not test its rule as scored (#447). RP_034 is the one found so far: in two random samples of 20 misreading
probes and in the uniqueness sweep against the AI (`docs/harness/evidence/2026-11-09-misreading-probes-sample/`,
`2026-11-10-misreading-probes-sample2/`, `2026-11-09-ai-blind-sweep/`).

### The generated hard suite

`eval/suites/puzzles-hard-gen-v1.json` holds boards drawn by `eval/puzzles/puzzle_gen.py` (families and research:
`docs/harness/history/2026-10-20-generated-hard-puzzles.md`), each one turn long with a written line of 10 to 15 steps
and the opponent's life set to exactly what that line deals. `scripts/puzzle-gate/gen_gate.py` replays each line and
measures the floors; `scripts/puzzle-gate/gen_suite.py` freezes the result. A board is active only when its line
played as written and solved, and random (0 of 20), PASS, first option and greedy (0 of 4 each) all failed it and
Forge's AI solved it at most once in 4. Every other board the gate measured stays in the file as dropped, with
its reason.

```bash
FORGE_HOME=/root/forge python3 scripts/puzzle-gate/gen_gate.py --build B --forge /root/forge \
  --boards eval/puzzles/hard/gen --out runs/puzzles/hard-gen-gate -j 3
python3 scripts/puzzle-gate/gen_suite.py --gate runs/puzzles/hard-gen-gate --boards eval/puzzles/hard/gen \
  --out eval/suites/puzzles-hard-gen-v1.json
```

### The second hard suite

`eval/suites/puzzles-hard-gen2-v1.json` (236 boards in `eval/puzzles/hard/gen2/`; 156 open, 80 held out) raises the
bar: a line of 13 to 15 steps, the opponent's life the exact maximum of an exhaustive search over a model of the
board, no mana left unused at the end of the best line where the model can check it, and a trap: a natural plain
plan, searched to its own best, falls 1 to 3 short. Families and their traps:

| Family | Boards | Trap (the plain plan that falls short) |
|---|---|---|
| splice2 | 77 | never splice, or splice every payable card onto each Arcane spell |
| hoofdrain | 51 | sacrifice only the elves cast this turn |
| copy | 35 | copy only burn, never the ritual on the stack |
| grave | 35 | cast every mana spell first |
| drain2 | 21 | play the land first; cast the drainers last; sacrifice as soon as a death drains |
| atog | 15 | Atog eats every artifact; the Ironworks makes no mana |
| elf2 | 2 | cast Craterhoof as soon as payable; tap the mana creatures first |

Every board passed the gate (random 0 of 20; PASS, first, greedy and Forge's AI 0 of 4 each), each family on a build
of main 96caa9b's overlay (unchanged by this suite) with its family's generator, at harness-epoch-70; the gate's rows
are in `runs/puzzles/hard-gen2-gate`. "Maximum" means the maximum within the generator's model of the board: the gate
replays only the written line, so a line the engine allows and the model leaves out is not caught.
`eval/tests/test_puzzle_gen.py` re-derives each committed splice2, drain2, elf2 and hoofdrain board's life, steps and trap
from its .pzl; copy, grave and atog are tested on freshly drawn boards only. Notes:
`docs/harness/history/2026-10-21-harder-splice.md`, `docs/harness/history/2026-10-22-harder-engines.md`,
`docs/harness/history/2026-10-20-generated-hard-puzzles.md` ("second set").

```bash
python3 scripts/puzzle-gate/gen_suite.py --name hard-gen2 --gate G1 G2 ... --boards eval/puzzles/hard/gen2 \
  --out eval/suites/puzzles-hard-gen2-v1.json
```

### The third hard suite

`eval/suites/puzzles-hard-gen3-v1.json` (68 boards in `eval/puzzles/hard/gen3/`; 44 open, 24 held out) adds four
families mechanically unlike the earlier ones, to the second suite's bar (13 to 15 steps, the goal the exact searched
maximum, no mana unused, the best plain plan 1 to 3 short):

| Family | Boards | Goal | Trap (the plain plans that fall short) |
|---|---|---|---|
| tokens | 24 | life | sacrifice a token whenever there is one; cast the payoffs as soon as the lands pay for them |
| landfall | 17 | life | play a land before anything else; cast each landfall creature as soon as it can be paid |
| equip | 15 | life, in one combat with no blockers | everything on the creature with the most power; cast every Equipment before equipping; Embercleave in the main phase; equip each Equipment at once |
| infect | 12 | the opponent's tenth poison counter (`p1counters=POISON=N`, `Goal:Win`, `winner p0`: acceptance has no poison condition) | Become Immense as soon as it can be paid; pump only in combat; proliferate only after combat; never proliferate; Inkmoth Nexus always attacks; the land first |

Every board passed the gate (random 0 of 20; PASS, first, greedy and Forge's AI 0 of 4 each, against a gate bar of
at most 1 of 4 for the AI); the rows are in `runs/puzzles/hard-gen3-gate` (six gate runs). Five tokens boards whose
written line did not play were left out of the folder before freezing. `eval/tests/test_puzzle_gen.py` re-derives every
committed board from its `# search:` and `# trap:` lines, the written line included. Searches, line rules and limits:
`docs/harness/history/2026-10-22-infect-equip.md`, `docs/harness/history/2026-10-22-landfall-tokens.md`.

```bash
G=runs/puzzles/hard-gen3-gate
python3 scripts/puzzle-gate/gen_suite.py --name hard-gen3 --gate $G/gen3-gate-A $G/gen3-gate-B $G/gate-lf-a \
  $G/gate-b $G/gate-c $G/gate-d --boards eval/puzzles/hard/gen3 --out eval/suites/puzzles-hard-gen3-v1.json
```

## Running a model

```bash
python3 eval/puzzles/puzzle_solve.py --suite eval/suites/puzzles-forge-builtin-v3.json --split open \
    --model openrouter:openai/gpt-6-luna --k 4 --budget-usd 1.00 --out runs/puzzles/luna-open
python3 eval/puzzles/puzzle_score.py --suite eval/suites/puzzles-forge-builtin-v3.json --split open runs/puzzles/luna-open
```

- Each attempt is a fresh game on seeds 1..k: the same seeds for every solver, so attempts differ only
  in the opponent AI's and the engine's random choices.
- A run stopped part way (a container restart) continues with the same command plus `--resume`: a puzzle whose
  k attempts on this suite are already in `--out` is skipped; one cut off part way is played again from seed 1,
  its rows so far and its JVM log renamed `puzzle-results.partial<n>.jsonl` and `jvm.partial<n>.log` (never
  scored, still priced), and its manifest copied to `batch-manifest.partial<n>.json` (the cap they were played
  under). A resume into a directory made under another model, suite or seat condition, or on
  another build (`puzzle_solve.resume_conflicts` lists what counts), is refused.
- Each model call has a deadline: the model's own (`ModelCfg`, 300 s for the seat; a `jev:` seat 120 s,
  `DecisionsBridge`) unless `--call-timeout-minutes` sets one for every tier (`OPENROUTER_TIMEOUT_MS`, or
  `CLAUDE_DEADLINE_MS` for a `claude-cli:` seat, recorded as `record.call_timeout_ms`; a resume under another value
  is refused; an `openrouter:`, `jev:` or `claude-cli:` seat only, since no other bridge reads one; a shell
  `CLAUDE_DEADLINE_MS` never reaches a puzzle game). A call past it is retried, then its decision goes to a fixed
  legal option (the frontier5 run's deadlines: `docs/harness/PUZZLE-COMPARISON.md`, "How it ran").
  A deadline above 5 minutes needs `--k 1`, and is refused otherwise. The JVM's grace after a game cap is sized from
  `ModelCfg` (about 15 minutes), not from this flag. A game capped while a longer call is in flight can outlive that
  grace and leave its puzzle's later seeds unplayed. A resume that replayed them would redraw only the slow puzzles,
  which biases the score.
- Each smart-tier call's `max_tokens`, which is also its thinking budget, is the model's own (`ModelCfg`, 32000) unless
  `--max-tokens` sets one for every model family (`OPENROUTER_MODEL_CFG`, recorded as `record.max_tokens`, at most
  2^31-1; a resume under another value is refused; an `openrouter:` seat only, since no other bridge reads it). The
  fast tier keeps 8192 with reasoning off. The cap is sent as is, and a provider counts it against the context window
  with the prompt: with a model's listed maximum output, calls can be refused for context length (frontier5, Kimi
  K2.6: `docs/harness/PUZZLE-COMPARISON.md`, "Decisions the harness lost").
- Each game has a wall-clock cap, 30 minutes unless `--game-cap-minutes` says otherwise; a capped game is
  status `invalid` and counts as unsolved. Each puzzle's `batch-manifest.json` records it (`record.game_cap_ms`;
  absent: 30 minutes). The cap is a condition. A resume may raise it, never lower it, and under a higher cap every
  puzzle played under a lower one is played again, all k attempts: replaying only the games the lower cap cut off
  would draw again only where the first draw was slow, which biases the score toward fast games. `puzzle_score.py`
  reports it (`game_cap_ms`, and `cap=` on the PUZ line) and refuses a mix (below).
- The seat is the one the games use:
  - the faithful profile, with the answer tool;
  - no lookup tools unless `--memory-tools` is given, and the rules lookup only with `--memory-tools --rules-tool`
    (`--rules-tool` alone is refused: the seat would not offer it);
  - no harness shortcuts;
  - every setting pinned explicitly and written to each puzzle's `batch-manifest.json`.
- The system prompt states the puzzle's brief (`LlmSpikePuzzle.seatBrief`: goal, turn limit and anything the
  solver is told, such as the top cards of the library; never the name or difficulty label), in place of "win the
  game". The eval pool's archetype reference is left out.
- Since harness-epoch-86 (#391) the solver is shown its own cards' rules text (what and when:
  `docs/harness/ARCHITECTURE.md` section 5). **PUZ results from before and after epoch 86 are different conditions
  and never pool**: `puzzle_score.py` refuses a mix of epochs (below), and every model result on the frozen suites
  is re-run at epoch 86 or later. The zero-model baselines read no prompt and are unaffected.
- Each result row carries `harness_epoch` and, for a model seat, what the attempt spent: `model_calls`,
  `prompt_tokens` and `completion_tokens` as the provider reported them, `model_ms`, `lookups`, and
  `bridge_down_decisions` (decisions lost to a dead model bridge).
- An `openrouter:` model sends each position to openrouter.ai. That needs the owner's egress opt-in
  (`OPENROUTER_ALLOW_EGRESS=1` in `secrets.env`), which no tool here sets.
- `--max-price-at-list` (an `openrouter:` model only) sends every request a price ceiling at the model's list
  price in `eval/pricing/prices.json` (OpenRouter's `provider.max_price`, USD per million tokens), so latency
  routing never lands on a dearer priority tier (owner, 2026-10-25). `--quantizations fp8,bf16` (an `openrouter:`
  model only) serves it only at those precisions (`provider.quantizations`; OpenRouter's names, `unknown` included
  only if listed), so an open-weight model plays at its maker's released precision, never on a host that compresses
  it further (owner, 2026-10-26). A list price is often a compressed host's, so an open-weight model takes the
  precision list and no ceiling. Either filter can leave no endpoint, so before a run check each model has one it
  allows (`/api/v1/models/<id>/endpoints`; the frontier run script on `docs/writeup-notes` does this). Each puzzle's
  `batch-manifest.json` records both (`record.openrouter_max_price`, `record.openrouter_quantizations`, null without
  the flag) and `--resume` refuses other values. A row with a decision lost to a filter (refused after every retry)
  is not scored, is flagged on the progress line and by `puzzle_watch.py`, and is replayed on `--resume`
  (`docs/harness/ARCHITECTURE.md` section 9); a puzzle that loses decisions on every resume means the list price
  moved (the run prints the date it was checked) or the allowed hosts are gone. The ceiling is the base list price,
  so it also rules out a long-context tier (above 272K prompt tokens on GPT-6.1 Sol, 200K on Grok, 100K on Haiku
  5.5; the largest prompt recorded is 69K, per the `prices.json` comment). `--budget-usd` is still checked at the
  dearest endpoint.
- A `jev:` model (a decision model on OpenRouter's Decisions API, `docs/harness/ARCHITECTURE.md` section 9) needs
  the same opt-in, and runs without `--memory-tools`: it cannot call a lookup.
- A `claude-cli:` model (Claude Code in print mode, `docs/harness/ARCHITECTURE.md` section 9) is a development lane
  on the owner's subscription: it runs only with `CLAUDE_CLI_SEAT=1`, its rows are stamped `dev_lane`, and
  `puzzle_score.py` heads its report "DEVELOPMENT LANE", never a PUZ score. It sends each position to Anthropic under
  the CLI's own login and needs no OpenRouter opt-in. It runs without `--memory-tools`, with `-j 1`;
  `--claude-cli-effort` and `--claude-cli-thinking-tokens` pin its CLI settings (the row's `claude_cli_effort`,
  `claude_cli_thinking_tokens`); its spend is the CLI's reported cost.

- Every run keeps its full record (owner, 2026-10-25): see "Keeping a run".

### Keeping a run

Every `puzzle_solve.py` run records everything needed to reconstruct each model conversation and each game, in the
run directory, with nothing cut:

| File | Holds |
|---|---|
| `suite.json` (run root) | the suite the run was played on, byte for byte (`puzzle-run.json` names it) |
| `<puzzle>/<name>.pzl` | the position the JVM read, byte for byte; `batch-manifest.json` `record` gives its sha256 |
| `<puzzle>/transcripts/http-<jvm>-<n>.jsonl` | every HTTP round-trip to the model, retries, refusals, timeouts and connection errors included, as two `t:"http"` rows of one `seq`: a `phase:"sent"` row written before the request goes out, with the request body exactly as sent (system prompt, every message, tools, `tool_choice`, reasoning and token settings, the `provider` object, the model), then a `phase:"response"` row with the response body exactly as received (content, tool calls, `reasoning` and `reasoning_details`, finish reasons, provider, generation id, usage and cost), or the `stop` or `error` that ended the call and the status and headers if they came. Each body has its sha256; rows name the seat (`label`) and the game file. `<n>` starts at 1 and moves only when an append fails. |
| `<puzzle>/transcripts/engine-<id>-seed<s>-r<n>-<ms>.jsonl` | the game's whole Forge game log, one row per entry in the engine's order (a capped game's log is read again when written) |
| `<puzzle>/game-*.jsonl`, `jvm.log`, `puzzle-results.jsonl`, `batch-manifest.json`, `build.json`, `java.args` | as before: the decision and call rows, the JVM's log, the result rows, the condition, the build |

Each result row names its record (`transcript_version`, `transcript_http_files`, `transcript_engine_file`) and counts
the rows that could not be written (`transcript_errors`, also printed as `[TRANSCRIPT] FAILED`). Each row is one
append of its whole bytes; an append that fails ends that file (a part-written row there is a gap `archive_run.py`
names) and the next row starts the next file. A recording failure never reaches the bridge, so it never costs a
reply. No Authorization, cookie or API-key header is written; a row that would hold the key is refused. The record
changes no byte the model is sent (`TranscriptTest.recordingChangesNoByteSent`), so it is not a condition. It is the
`Transcript` class (`TRANSCRIPTS=1` with `EVAL_OUT`), which `puzzle_solve.py` always turns on; a build without
`Transcript` compiled in is refused unless `--allow-no-record`, and the manifest's `record.transcript_version` is then
null. Not covered: the Claude CLI lane (no HTTP of its own), the body of a response cut off by its deadline, and a
call in flight when the JVM died, which has its sent row and no response row (`archive_run.py` lists it as
UNANSWERED).

Size: not measured yet; no run has the record. `python3 eval/archive_run.py --check <run>` prints it (`http_bytes`)
for any run. Compression, measured on a run from before the record: `python3 eval/archive_run.py
runs/puzzles/opus-cli-smoke --out <scratch>/opus-cli-smoke.tar.gz` packed 6 files, 801,012 bytes, into 35,946.

To keep a finished run, pack it and keep the archive somewhere outside the checkout:

```bash
python3 eval/archive_run.py runs/puzzles/frontier-1 --out /keep/frontier-1.tar.gz   # pack, then re-verify
python3 eval/archive_run.py --verify /keep/frontier-1.tar.gz                       # later, anywhere
```

`archive_run.py` refuses a run still writing, or a directory inside one (`finished` false in a `puzzle-run.json` at
or above it); a gap in the record (`--allow-gaps` packs it and lists them in the manifest): a result row without the
record its manifest asked for, a row that billed calls but names no http file, fewer answered calls in a game than
replies on its `context_call` rows, a missing transcript or `.pzl`, a body whose sha256 differs, a cut row, a row
that could not be written; and any file holding an OpenRouter key. A call sent and never answered is listed in the
manifest, not refused. Beside the archive it writes `<out>.manifest.sha256` (`sha256sum -c` format, one line per
file) and `<out>.sha256`; then it re-reads every member against the manifest inside, and `--verify` also compares the
manifest beside it with the one inside. `runs/` is never
committed. A run that should live with the repository goes on a data-only branch that is never merged, as the
`demo-recordings` branch holds `puzzles/hard-gen2-luna` (a README with what was run and its scores, then the run's
files); a run too large for git keeps only its archive's `.sha256` and manifest there, with where the archive is.

### Watching a run

```bash
python3 eval/puzzles/puzzle_watch.py runs/puzzles/luna-open             # one row per puzzle, then the totals
python3 eval/puzzles/puzzle_watch.py runs/puzzles/luna-open --follow    # one line per event until the run is over
```

What each column, flag and exit code means: `python3 eval/puzzles/puzzle_watch.py --help`.

## Scoring

With c solves in k attempts:
- **pass@1** = c/k;
- **pass^j** = C(c,j)/C(k,j), for j = 2 and k: every one of j attempts solves, a reliability measure;
- **pass@k** (k > 1) = 1 when any of the first k attempts by seed solves (Chen et al. 2021's estimator with n = k, where
  it reduces to any-of-k): what retries buy with the engine's goal check as an oracle verifier. A game cannot be
  replayed, so it is a ceiling, never a score;
- **solved** = c ≥ k/2;
- **margin** = pass@1 − the random rate.

The headline is the mean margin over the split's active puzzles. Doing nothing scores about zero, and a
puzzle a coin flip solves earns almost nothing. Every aggregate is printed with:
- its floors (the same number for the random, pass and first arms);
- a 95% bootstrap CI over puzzles, and beside each solved count (and pass@1 at k=1) a Wilson interval: the
  bootstrap reports 0 of 21 solved as [0, 0], a certainty it does not have (Wilson: 0 to 3.2);
- beside each of those, a family-clustered interval (`ci95_family`; `n_families` and a per-family table in the
  report): the generated hard suites are instances of a few template families (the id before its trailing hash:
  `hard-splice2-ca4d8b8d7a21` is `hard-splice2`; hard-gen-v1 has 116 puzzles in 6 families), so the bootstrap
  resamples whole families. The text prints it, and a warning under 10 families, only where some family has more
  than one puzzle; with one puzzle per family it equals the puzzle interval by construction. The paired line
  carries it too;
- per tier, the solved count beside the count each trivial arm would be expected to solve;
- where the AI baseline exists, a normalized score (random = 0, Forge AI = 1).

Two runs on the same puzzles (two solvers, or two conditions) are compared puzzle by puzzle with `--paired-with
RESULTS`: the mean per-puzzle pass@1 difference, its bootstrap interval over puzzles (ids sorted, seed 7) and its
clustered interval. `--against C D` gives the difference of differences, (B - A) - (D - C). `--paired-metric pass@k
--paired-k N` compares each run's own pass@k instead, so a k=1 run pairs with a k=N run (one attempt against N; whether
the compute matches is for the reader to check on each run's budget line). The line is labelled `CROSS-K` with what each
trivial arm gains from the change in k alone (`floors from k alone`), and pass@1 under two k is still refused. Runs of
other puzzles, suites, splits, k, game caps or call deadlines are refused; a pair under two token caps is labelled
`CROSS-MAX-TOKENS`.

`puzzle_score.py` refuses (exit 2) to:
- pool the open and held-out splits;
- score an unfrozen or edited suite;
- mix suite or puzzle versions;
- mix solvers;
- score a puzzle with fewer than k attempts, or with a seed repeated;
- score an unscoreable row (one where the goal was not enforced);
- score a row with a decision lost to a routing filter or a dead model bridge (`docs/harness/ARCHITECTURE.md`);
- pool attempts from two harness epochs (rows carry `harness_epoch` since epoch 69; an unstamped row beside a
  stamped one is refused too);
- pool or pair attempts under two per-call deadlines (`call_timeout_ms`, the same way; a run with no manifest is not
  checked when paired);
- pool attempts under two token caps (`max_tokens`). A pair under two caps is scored and labelled
  `cross_max_tokens`, so two models each at its own maximum can be compared;
- pool or pair attempts under two game caps (`game_cap_ms`, from each puzzle's `batch-manifest.json`; a directory with
  no manifest, such as a baseline arm's, records no cap and is not checked).

Beside the score (BENCHMARK-V2 phase 2): the clustered 95% interval of the headline and of pass@1 (the standard
error of the per-puzzle means, Miller 2024), the smallest pass@1 difference two independent runs of this size
detect at 80% power, the solved count by `tier_v2` when the records carry it, the budget per attempt (median and
total model calls, tokens, model time and lookups, from rows that record them), and the integrity counts at weight
0 (capped attempts, deck-out solves).

Some attempts count as failures, so a failure cannot vanish from the count:
- a capped game;
- a solve decided by an empty library.

## Limits (stated with every PUZ number)

- **Forge's built-in puzzles are public, and their solutions are published.** A model may have seen a
  solution. The held-out split does not change that; mined puzzles from the reserved seed band
  20000–29999 are the uncontaminated part, once they exist.
- A puzzle that neither random nor Forge's AI solves has no proof of solvability, so it stays a
  candidate. The active suite therefore leaves out the hardest puzzles: those beyond Forge's AI where
  random is lucky less than once in its rollouts.
- The opponent is Forge's AI, as in the puzzle's own mode. A puzzle whose author assumed an opponent
  making particular choices is played against whatever the AI does.
