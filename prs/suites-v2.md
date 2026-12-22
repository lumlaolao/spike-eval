data(puzzles): suites v2 with floors a score can use, and the seat owns every announced count

## What

- **Every puzzle suite has a version 2 whose floors a score can be quoted over.** All free arms of all five suites
  were played again at harness epoch 121 on one build, every stored line replayed there, and each suite frozen as
  `eval/suites/puzzles-<suite>-v2.json` beside its v1. Same boards, same splits, so the training guard holds out
  exactly what it held out. The README, the training guide (`eval/rl/README.md`), the acceptance scoring stage and
  the examples point at v2; v1 stays for the runs recorded against it.
- **What a cost announces is the seat's**, found while measuring (a random seat's X ran a game out of memory):
  - an announced X that mana pays (Kozilek's Command) was asked from 0 through 2147483647; it stops at what the
    mana pays;
  - "you may pay {2}{R} any number of times" (the Adversary cycle, Tranquil Frillback) asked yes or no and Forge's
    AI payment code then paid the most the mana allowed, five times {G} for "up to three times"; the seat says how
    many;
  - "you may pay {X}" in a trigger's cost (Wildborn Preserver, Halo Forager, twelve more) was paid at X=0 with no
    question; the seat is asked X;
  - a count that is not X was asked as the script's variable ("Choose PseudoKicker") with no limit, and was lost
    when the card moved to the stack, so Taste of Paradise gained life for payments it never made; it is asked by
    what it counts, up to what can be paid, and goes with the card;
  - a count that lowers the cost puts the cast on the menu and is asked among the values that pay: March of
    Otherworldly Light with one Plains and two white cards to exile was never offered;
  - a play that is not made forgets its counts; a spell cast by an effect carries its count and the seat picks the
    cards that pay for it; an optional trigger's text no longer shows "CARDNAME" and "ABILITY".
- **`puzzle_baselines.py verify --write`** retires an active puzzle whose line replayed to the end and failed (it
  stays in the suite, dropped, so its board is still held out); a replay the cap stopped decides nothing.
  **`puzzle_format.py freeze --version N`** stamps the next version.

## Why

The owner is starting to train a model and test it on this benchmark. `puzzle_score.py` withheld every margin:
the stored floors carried no harness epoch (WORK-PLAN item 7), and forge-builtin could not be scored at all because
two active puzzles' lines no longer replayed. The seat defects were found by the measurement itself
(forge-PS_ACR1, random seed 37: JVM exit 3, twice) and by probing every card script that announces a number
(`Announce$`, 32 card scripts; `ImmediateTrigger | Cost$ X`, 14 cards).

## Evidence

- acceptance @ b6ed45d84: OUT=/tmp/claude-0/s/443346542116/scratchpad/acr/acc7 23/23 stages PASS, 1837 Java, 2006 Python
- Floors, random solves next to the cut-off (20%): forge-builtin 23 active of 34 (v1 26), 12 of them solved by
  random at least once in 40, none above 8 of 40; rules-sample 29 active of 36, no status changed (50 rollouts);
  hard-gen 116, hard-gen2 236, hard-gen3 68, every free arm (random 0 of 40, pass, first, floor, Forge AI and
  greedy 0 of 4) 0 on every board. The same counts came out at epoch 120 and on two earlier epoch-121 builds for
  the suites those runs finished.
- Lines: `verified/puzzles-<suite>-v2.json`, 0 failed and 0 with no line in each of the five at epoch 121.
- A scored run end to end, free: a loopback model that takes the first option on hard-gen3 v2 held out, k=1:
  `puzzle_score.py` exit 0, "headline mean(pass@1 - random_rate) 0.000 ... floors: random 0.000, PASS 0.000,
  first 0.000", 0 of 24 solved (notes branch, `evidence/suites-v2/e2e-score.txt`). v1's floors carry no epoch,
  which is what the scorer withholds a margin over.
- Each seat fix has a test in `GoldenChecksTest` that fails without it: the X ask read "Every integer from 0
  through 2147483647"; "the seat was not asked how many times to pay"; "the seat was not asked X"; Taste of
  Paradise 4 Forests untapped with 29 life; Explosive Singularity "was not made"; the menu's ability read 2 after
  an activation; "the seat was not asked which cards to exile".
- Zero-model canaries unchanged: floor A/108/1828, random A/55/365; commander seed 5 B/51 and C/37.

## Provenance

HARNESS_EPOCH 120 -> 121 (what the seat is asked changed for cards that announce a number). Suite files: five new
frozen v2 manifests and their line records; the benchmark version hash moves with them. No paid game was played.
Floors were measured on overlay 25c44608673a (commit 0bc7585b); the commits after it change tests, docs and suite
files only.

## Review

- review @ b6ed45d84: CLEAN four passes by one fresh reviewer on the seat code (HIGH, MEDIUM, MEDIUM, then CLEAN at 0bc7585b, every finding fixed); the three commits after it (a test's arguments, the suite files and docs, the acceptance log) were not re-read

## Not done

- forge-PS_AFR3 has no reference line: 1,540 random playouts and a 3,000-rollout search found none. It is dropped,
  not proven unsolvable.
- A spell cast by an effect that announces no count still pays its non-mana costs through the engine routine,
  where Forge's AI picks (recorded in `controller-ownership.tsv`). Goblin Polka Band's targets "chosen at random"
  are asked of the seat.
- The floors are good for epoch 121 only: the next change that moves the harness epoch needs v3 (PUZZLES.md,
  "Suite versions", has the four commands; about 100 minutes of free machine time).
- `offerCheck` and `payableCounts` hold two copies of one scan (reviewer's optional simplification).

🤖 Generated with [Claude Code](https://claude.com/claude-code)

https://claude.ai/code/session_01J4VWxRtivDTJUgT4tiWgHz
