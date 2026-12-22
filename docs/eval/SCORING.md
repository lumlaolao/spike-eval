# Scoring: panels, ratings, sanity arms and the benchmark version

## The benchmark (the deliverable; moved here from CLAUDE.md, 2026-12-18)

Three headline scores, each with its confidence interval and the trivial baseline it beats (a score without its floor
is not a score; `.claude/rules/eval.md`, "the 88% lesson"):
1. **STR-AI**: win rate against Forge's AI on the frozen panels (`eval/suites/panels-v1.json`, `eval/panel_score.py`).
2. **STR-HELDOUT**: the mirror panel on seeds blocked from every training corpus (`eval/seed_policy.py`),
   `eval/suites/panels-heldout-v1.json`. Built: the panel, its gated launch and its score ("The held-out panel",
   below). **No held-out panel has been played**, so there is no score.
3. **PUZ**: the puzzle suite (`docs/eval/PUZZLES.md`, `eval/puzzles/puzzle_score.py`).


This page says how a block of games becomes a score. The design and its reasons are in
[research/2026-10-15-scoring-design.md](../../eval/research/2026-10-15-scoring-design.md) (sections 1, 2, 4,
5); the synthesis is [BENCHMARK-RESEARCH.md](BENCHMARK-RESEARCH.md). Everything here is Python
standard library, and every piece has a `test_<name>.py`.

| Piece | File | Answers |
|---|---|---|
| Panels | `suites/panels-v1.json`, `suites/panels-heldout-v1.json` | which matchups, which seeds, which anchors |
| Launch | `run_batch.py --panel`, `--sanity-arms` | playing a panel and its free arms under one budget |
| STR-AI score | `panel_score.py` | per-cell win rates, the equal-weight pool, the cross margin, STR_norm |
| Sanity arms | `sanity_arms.py`, `aggregate.py --sanity-arms` | can a seat that does not play score? |
| Rating | `rating.py` | Bradley-Terry ratings with the Forge AI pinned at 1500 |
| Version | `benchmark_version.py` | which reports may be pooled |

## The panels (`suites/panels-v1.json`)

The deck pool is the 16 archetype lists the panels file names in `deck_pool` (which lists, and why:
its `deck_pool_note`), each pinned by `sha12` (sha256[:12] of the file, the same hash `run_batch.py`
stamps as `deck_sha`).

- **Mirror panel** (the headline): 16 cells, the pilot on deck *d* against the Forge AI on deck *d*.
  Deck strength cancels and the Forge-AI mirror is 50% by symmetry.
- **Cross panel**: 16 cells of the cyclic Latin square *d* vs *d+5* (mod 16, pool sorted by name), so
  every deck appears once on each side. Each cell has an **AI-vs-AI control** on the same deck pair.

Seeds come from the `stage3-holdout` eval-only bank (`seed_registry.json`), above the 7000-7799 that the
retired student suite (`stage3-v1.json`, removed 2026-12-17) used: the pilot plays `7800..7849` in both seat orders (100 games per cell), the
control `7800..7999`. They are not a `seed_policy.py` reserved block, so `seed_registry.py check` is
what keeps them out of training corpora; it also reconciles a panels file's seeds. Every pilot
plays the same list, so pilot-vs-pilot differences are seed-paired. A smaller block uses a prefix (in the
published order); `panel_score.py` scores any other subset `NOT A PREFIX`.

The `anchors` block fixes the scale: Forge AI = 1500 Elo, the rating prior N(1500, 400²), the
first-player prior N(0, 1) in logits, WR_AImirror = 0.5, and the random arm's 5-point no-skill band.

## The held-out panel (`suites/panels-heldout-v1.json`, STR-HELDOUT)

The mirror panel again (the same 16 decks, pins, `pilot_condition` and anchors), on seeds `30000..30049` of the
`certification-holdout` block ([EVAL-DESIGN.md](EVAL-DESIGN.md) section 6.5). It is the final exam of a trained
model: each opening spends the seeds, because a model picked or tuned on what it did there is no longer held out.

```bash
python3 eval/run_batch.py --panel mirror --panel-file eval/suites/panels-heldout-v1.json --open-heldout \
    --sanity-arms --budget-usd X --memory-tools --lookahead --controller-a llm --smart-a <spec> --fast-a <spec> \
    --out runs/heldout-<pilot>
python3 eval/panel_score.py runs/heldout-<pilot> --panel mirror --panel-file eval/suites/panels-heldout-v1.json
```

- **The gate.** Without `--open-heldout` the launch is refused, a sanity-arm pilot's (`--controller-a random`) too. No
  other panels file may play a reserved seed, flag or not: the file must be byte-identical to the tracked one. A plain
  block (`--seeds 30000 ...`) is not gated: it runs with the reserved-seed warning, as before, and is not logged.
- **The log.** A launch adds one line (date, pilot, git head, seeds, out directory) to
  `eval/suites/heldout-openings.jsonl` when its first game starts, one line for all its cells and arms; commit it. A
  launch that starts no game logs nothing. The launch prints the earlier openings of this pilot and of others.
- **The report** is the panel's, plus the pool over the cells whose deck `eval/holdouts.json` declares held-out (now
  Painter and Sneak and Show; read when scoring) and the pool over the other 14, each with its interval, and this
  pilot's logged openings. The verdict line says when there are several, or none. Resuming a stopped run in the same
  directory is an opening too; the number of run directories tells it from a second try. The held-out pool is two
  cells, so its interval is wide. The pilot is the model spec: two checkpoints served under one spec count as one.
- **Training side.** `eval/rl/eval_only.py` refuses every seed of the block (`eval/tests/test_eval_only.py`), and the
  report's benchmark version differs from panels-v1's, so the two never pool.

## Launching (`run_batch.py`)

```bash
# cost first: what a block like this costs (CLAUDE.md, cost rule)
python3 eval/cost_report.py --plan 96 runs/compare/two-tier
# the mirror panel, a 3-seed block per cell (96 games), with its free sanity arms
python3 eval/run_batch.py --panel mirror --seeds 7800..7802 --sanity-arms --budget-usd 15 \
    --controller-a llm --smart-a openrouter:openai/gpt-6-luna \
    --fast-a openrouter:openai/gpt-6-luna --out runs/panel-mirror-luna
```

- The seat plays the faithful profile (`v4-faithful`) unless `--context-profile` names another; that
  is `run_batch.py`'s default (`DEFAULT_CONTEXT_PROFILE`). `v1-compat` is the historical baseline and
  runs only as a named arm.

- `--panel mirror|cross` plays every cell under `--out` (`--panel-cells a,b` for a subset, which is
  not scored as valid). Identity A is the pilot you give; identity B is the panel's opponent, so
  `--deck*`, `--controller-b` and `--smart-b/--fast-b` are refused. `--seeds` defaults to the
  panel's published list and must be a subset of it (a prefix, to score VALID). `--panel --exploratory` is the
  panel's smoke test (acceptance's scoring stage plays one cell so): allowed, its games are stamped
  `discipline=exploratory`, and `panel_score.py` scores any block holding them `EXPLORATORY`, never `VALID`.
- `--budget-usd` is **required** with `--panel` and `--sanity-arms`, and for any block naming a paid
  `openrouter:` or `jev:` model; with `--panel` it caps the spend of every directory under the root,
  not one cell. A block no seat of which can spend (a sanity arm against the Forge AI, a cross
  panel's AI-vs-AI control) does not check it and still runs after the pilot used the budget up; a
  sanity arm facing a paid identity B keeps the budget.
- The cross panel plays its control per cell on a prefix of the control seeds four times as long as
  the pilot's block (`--no-control` skips it). A cross cell is the one asymmetric matchup cited mode
  accepts: both decklists must still hash to the panel's pins. Its game lines carry
  `deck_sha = <sha a>+<sha b>`.
- `--sanity-arms` plays, after each scored block, the same seeds and decks with identity A as `floor`,
  `random`, and the LLM seat on the loopback fake model (`fake_model_server.py`) with
  `--policy empty` and `--policy garbage`. The fake model is priced at $0 in `pricing/prices.json`;
  the loopback endpoint needs no API key and no egress consent. Each arm records `fake_policy` in its
  manifest; the port is not recorded.

Directory layout of a panel run:

```
ROOT/<cell id>/                   the pilot's games (one experiment, one manifest)
ROOT/<cell id>__control/          cross panel: the AI-vs-AI control
ROOT/<cell id>__sanity-<arm>/     floor | random | empty | garbage
ROOT/<cell id>__sanity-<arm>.server/fake_requests.jsonl   what the fake model was asked
```

A plain block with `--sanity-arms` gets the same siblings: `<out>__sanity-<arm>`.

## STR-AI score (`panel_score.py`)

```bash
python3 eval/panel_score.py runs/panel-mirror-deepseek --panel mirror [--score strict] [--json]
```

| Number | Definition |
|---|---|
| cell score | wins / decisive games (`--score decisive`, the default and the `aggregate.py` convention), a 95% CI from a bootstrap over the cell's seeds (both seat orders of a seed together: they share the shuffle; critique E11) and the Wilson interval beside it; the strict score (wins + draws/2 over every started game, unfinished = 0) beside it; the seat-1 win share |
| pooled | mean of the cell scores, each cell weighted equally whatever its game count |
| pooled CI | **seed-clustered** (the headline interval, printed first): the hull of a cluster bootstrap resampling seeds (both seat orders together) within each cell and the stratified normal interval Var = Σ p̃(1−p̃)/n / M² with **n the cell's seed count**, p̃ = (p·n + ½)/(n + 1) so a 0/n cell does not claim zero variance. A seed's two seat orders share the shuffle, so they are one cluster, not two games (audit 11, 2026-12-20: with n the game count, 16 cells of 10 seeds each won or lost in both orders read [44.5, 55.5] against the seed bootstrap's [42.5, 58.1]). Both parts are in `--json` (`ci95_bootstrap`, `ci95_stratified_seeds`) |
| headline lines | the pooled score, its seed-clustered CI, the decisive and the strict pooled scores side by side, and on the next line, per arm (pilot, control, random arm), the capped, crashed and other invalid games of those started and the published count (`pooled.invalid_games` in `--json`): the decisive score leaves those games out (audit 11, 2026-12-20; which mode is the headline is the owner's decision, below) |
| spread | worst cell, best cell, number of cells whose seed-bootstrap and Wilson CIs both lie wholly below 50% (the bootstrap alone reads 0/n as certain) |
| margin (cross) | per cell WR(pilot on d vs AI on d') − WR(AI on d vs AI on d'), pooled the same way (seed-clustered: the hull of the seed bootstrap of model − control and the stratified interval with each arm's seed count as n); its variance adds the control's |
| STR_norm | (WR − WR_random) / (WR_AImirror − WR_random), **uncapped**. WR_random is the pooled random arm over the same cells; WR_AImirror is 0.5 (mirror) or the pooled control (cross). Not computed without a random arm in every cell |

A report is `valid` only when every cell (and control) exists and holds one experiment, identity B
is the Forge AI, every game line carries the cell's pinned `deck_sha`, only published seeds were
played, one pilot with one set of settings played every cell, `aggregate.py`'s fallback and
harness-decided gates pass in every cell, no sanity arm beats the floor, and every game belongs to
one benchmark version (a sanity arm too may play only published seeds), and only when it is complete and has its
random baseline, and no game (seed, seat order) has two files with different results (`aggregate.py` keeps the
latest file's; the report names every file of such a game, and lists an identical rerun as a note). The verdict is one `status` (additive in `--json`): `NOT VALID` for any of the faults above;
`INCOMPLETE` when a cell or control is missing (a cell the budget stopped before its first game, a manifest and no
game file, counts as missing), a played seed has one seat order only (`pairs`; a seat order is filled by a game line
or by a crash its log names, see "Started games"), the played cells or the controls do not hold the same seeds (the
equal-weight pool or the margin is then not seed-paired), or a played cell has no score (no decisive game); `NO
RANDOM BASELINE` when the random sanity arm is not on the pilot's own seeds in both orders in every cell, so STR_norm
has no baseline (a score without its floor is not a score; the `floor` arm is a sanity check, not this baseline);
`UNSTAMPED` (after `NOT VALID`) when a game line carries no `discipline` stamp (run_batch.py always stamps it, so
another launcher played it; `unstamped_blocks` in `--json`); `EXPLORATORY` (after `UNSTAMPED`, before `INCOMPLETE`)
when any block's games are stamped `discipline=exploratory`
(`exploratory_blocks` in `--json`); `NOT A PREFIX` (after `INCOMPLETE`, before `NO RANDOM BASELINE`) when the cells (or the controls) hold a common subset of the published seeds that is not a prefix of
the published list in its order (the verdict line names the skipped seeds; `seeds_not_prefix` in `--json`); else
`VALID`. Every played cell holding the same prefix of the published seeds in both orders is `VALID`, and the
verdict line says how many of the published seeds that is (`games_played`, `games_expected`, `seeds_per_cell` in
`--json`). Exit 0 valid, 1 any other status (still printed), 2 refused.

**Started games.** The strict score's denominator is the started games: one per (seed, seat order) launched, in
`aggregate.py` and `panel_score.py` alike (`aggregate.place_crashes`). A game line is one. A file with no game line (a
crash, a kill, a backstop timeout) is placed by the table below. Its seat order is known when a `run_batch.py` log of
its seed (`game-<seed>-<0|1>.log`) names it. The experiment is paired (two seat orders) when a game line or a named file
is swapped; otherwise it has one order, which is not proven: a paired run whose swapped games all crashed looks the
same. A file is skipped silently only where the directory proves it an earlier attempt; every other file not charged
is counted (`games.unplaced_no_game_line`) with a warning that the strict score may be an upper bound.

| The file | Its seed | Outcome |
| --- | --- | --- |
| named by a log | its own order has a line | skipped: the replay's earlier attempt |
| named by a log | its own order has no line | charged for that order |
| named by no log | a line, or a named file, in every order, paired | skipped |
| named by no log | a line, unpaired, and a log of the seed names that line | skipped |
| named by no log | a line, unpaired, and no log names it | unplaced |
| named by no log | a line, and an order with neither a line nor a named file | unplaced |
| named by no log | no line | charged, once for each order not already charged to a named file |
| named by no log | no line, every order already charged, paired | skipped |
| named by no log | no line, the one order already charged, unpaired | unplaced |
| no seed in its name | | not a slot of any seed: never charged; unplaced (nothing proves it an earlier attempt) |

A file is charged only where its condition is known: in a directory that holds one experiment. In a directory of
several conditions `aggregate.py` charges it to none, counts it (`games.uncharged_no_game_line`) and says so in a
warning; `--experiment` does not change that. A panel cell whose every file has no game line has no known condition and
counts as missing. A cell holding a game whose pilot lost a decision to a dead model bridge is refused, and a resume
plays its seed again (`docs/harness/ARCHITECTURE.md`, "A game the model's bridge did not play is not scored").

A game of three or four players (a pod: `run_batch.py --players 3|4`) has no result between A and B: seat C or D may
have won, and placement scoring is not built. `panel_score.py` and `rating.py` refuse a directory holding one
(`rating.pod_problems`, on `aggregate.is_pod`); `aggregate.py` leaves pods out of every A-versus-B rate and prints how
many, and still judges them in the identity gate, the fallback gate and the dead-bridge and context-limit counts,
which read seats C and D from the line's `players` entries.

**The pilot condition** (review E2, E9): the panels file's `pilot_condition` pins how an llm pilot plays:
the faithful profile, one tier, answers by the `answer` call, the native lookup tools and the lookahead
preview, no rules tool, no turn or one-chat window, no compound plans. `run_batch.py --panel` refuses flags
that give another condition, and `panel_score.py` refuses to score a pilot game that departs from it, even
with `--allow-mixed-conditions`. Another pilot condition is a new panels version. The answer-tool fields
belong to the llm seat, not the environment: a floor or random sanity arm beside a model pilot records
`answer_tool=false` and pools with it (before 2026-10-17 that refused every real panel with sanity arms).

## Sanity arms (`sanity_arms.py`)

```bash
python3 eval/sanity_arms.py runs/some-block          # or: python3 eval/aggregate.py runs/some-block --sanity-arms
```

| Arm | Rule |
|---|---|
| floor | wins nothing: a floor win means the opponent lost on its own or the harness played for the seat |
| empty, garbage | never win a (seed, seat order) the floor lost, and never more games in total |
| random | win rate at most the floor's + 5 points (random plays real menus, so a chance win is not a defect; more means the cell is too easy or the AI side is broken) |

`sanity_arms.py` exits 1 on a violation and 2 when an arm is missing; `aggregate.py --sanity-arms`
exits 5 and 6 for the same, after its own gates (2, 3, 4).

## Rating (`rating.py`)

```bash
python3 eval/rating.py ROOT/burn ROOT/burn__sanity-floor ROOT/burn__sanity-random [more dirs] [--json]
```

- Model: logit P(A beats B) = r_A − r_B + h·s + m(d_A, d_B) over decisive games, s = +1 when identity
  A sat in seat 1 (`swap` false). σ(h) is the first player's win chance between equals.
- Players: `llm:<smart>` (or `llm:<smart>/<fast>` when they differ), `ai`, `ai-log`, `random`, `floor`.
  A sanity arm on the fake model is `llm:openrouter:fake/harness-model[empty]` or `[garbage]`: the
  policy comes from the arm's manifest, and a loopback endpoint's port is not a setting.
- Matchups: m(d, d′), how much deck d favours its pilot against deck d′, one term per pair of
  different decks (antisymmetric, 0 in a mirror), with the weak prior N(0, 1) in logits. A game's decks
  are its run directory's `batch-manifest.json` `deck_a`/`deck_b`; a game without a manifest has no
  term. The AI-vs-AI controls of a cross panel pin each term down, so a pilot that only ever plays the
  favoured side is rated on its play, not its deck. Each term is reported with its CI.
- Scale: `ai` pinned at 1500 (400/ln 10 Elo per logit). Every other rating has the weak prior
  N(1500, 400²); h has N(0, 1). Floor and random, which win almost nothing, therefore stay finite.
  The prior is printed with every report.
- CIs: a cluster bootstrap (default 1,000 replicates) resampling seeds of one deck pair, both seat
  orders together, within each pair of players. Each player gets a rating CI and a **rank CI**.
- Sanity: floor ≤ random < ai and floor < ai in the point fit and in every replicate, or the report
  is invalid (exit 1). Floor and random tie exactly when both win nothing against the same
  opponents, so that pair is "floor not above random".
- Goodness of fit: observed vs predicted wins per pair of players, a z residual (flagged above 2), a
  chi-square over pairs. Intransitivity: directed 3-cycles among pairs whose head-to-head Wilson CI
  excludes 50%.
- Conditions: `aggregate.py`'s experiment key, split into the environment (engine, overlay,
  heuristics switches, context profile and sha, harness epoch), each llm player's own settings
  (tools, tiers, budgets, served model, ...) and the matchup (deck sha, plans). The environment must
  be one; each player's settings must be one across its games; decks may differ. Anything else is
  refused (exit 2) unless `--allow-mixed-conditions`, which the report then prints. `test_rating.py`
  fails when `aggregate.py` gains a condition field this split does not place.

## Benchmark version (`benchmark_version.py`)

`bv1-<12 hex>` hashes: `FORGE_COMMIT` (every game's `engine_sha` must equal it), the games'
`overlay_sha` (every overlay source, harness classes and engine patches; game lines from before
2026-10-16 carry a hash of `LlmSpikeGui.java` and `LlmSpikeHeadless.java` only), the deck pool (each
file checked against its pin), `seed_registry.json`, the panels file, every frozen
`suites/puzzles-*.json`, `tooluse/tools.json`, the panels file's `anchors`, and `context_profile`,
`context_sha` and `harness_epoch` as the game lines recorded them.
Games that disagree on any of these are refused. `panel_score.py` and `rating.py` stamp the id and
its components into their reports;
`python3 eval/benchmark_version.py --check-pool r1.json r2.json` exits 1 unless the reports share one
version.

## Not determined yet

- **Decisive vs strict as the headline.** Both are printed; the decisive score stays the default
  until the owner decides how a wall-clock cap is charged (BENCHMARK-RESEARCH.md, proposal 1).
- **Crash re-runs.** A crashed game counts 0 in the strict score and is absent from the decisive one.
  `run_batch.py` plays it once more on the same seed (`--retries`, default 1), setting the failed
  attempt aside under `crashed/`. Dropping the seed for every pilot when it crashes again is still
  manual.
- No panel has been played yet: the seeds above are unspent, and the first block should be the
  six-games-per-arm size the cost rule asks for.
