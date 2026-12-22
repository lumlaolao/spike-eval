feat(rl): a model can be trained on this benchmark and tested on what it never saw

## What

- **The training environment is ready for a trainer** (`eval/rl/README.md` is the guide, start to finish). One JVM
  plays many attempts at many puzzles; an attempt can start from any point of a recorded solution, so a curriculum
  can begin near the end and move back.
- **Demonstrations and export**: `demos.py` records a solved line as the decisions a seat would have been asked,
  `export.py` writes them as chat rows with the tools exactly as the benchmark sends them.
- **A training pool apart from every test board**: `train_pool.py` draws boards and refuses one closer than 2 cards
  or 3 solution steps to any benchmark board (cards in any zone, order ignored); it checks at the draw, at the seal
  and every time the boards are written. Pool `train-v1`: 988 boards of 8 families, 32,197 decisions, median 32 a
  board. Four hard families (and drain) are in the test suites only.
- **No generated benchmark board trains, the open ones included** (training guard 4): 106 of the 240 open boards
  were near copies of held-out ones. The rules puzzles and Forge's own open puzzles may.
- **A model served on this machine is benchmarked for free**: a loopback endpoint under the vendor name local/
  needs no key and no egress consent, costs $0, and is refused anywhere but loopback.
- **STR-HELDOUT exists**: a panel on seeds no training run may use, opened only by `--open-heldout`, with every
  opening logged.
- **One JVM plays many zero-model puzzle runs** (`puzzle_sessions.py`, `PuzzleJobs.java`): the card database is
  loaded once. A run takes about 3 s instead of 20 s on a loaded machine. `--fresh-jvm` turns it off.
- **The random arm draws how it splits a divided total** uniformly, where it always took the first legal split.

## Why

The owner is starting to train a model against this benchmark. That needs a learning signal (random play solves
0 of 60 from the beginning of a puzzle), cheap attempts, and proof that no test position is in the training data.

## Evidence

- acceptance @ 0aa10901: OUT=evidence/train-ready TIER=full 23/23 stages PASS, 1819 Java, 2002 Python
- every pin unchanged: seed 42 floor A/108/1828, random A/55/365; commander seed 5 B/51 and C/37
- random policy, 6 boards of 10 attempts each, epoch 118: solved 29/60 from 2 decisions before the end, 27/60
  from 4, 5/60 from 8, 0/60 from the beginning
- the same puzzle through the training loop and through `puzzle_solve.py`, with a loopback stub: all 8 request
  message lists byte-identical, no Authorization header
- 180 exported decisions load in `datasets` and render as a prefix under two public chat templates, 5,000 to
  6,200 tokens each
- sessions against the stored hashes: rules-sample 36/36, hard-gen3 68/68, hard-gen 116/116; 60 mixed jobs played
  twice, 118 of 120 result files equal to a fresh JVM's (the two others are one line that hits the clock in both)
- stored lines at epoch 120: rules-sample 36, hard-gen 116, hard-gen2 236 and hard-gen3 68 all replay; of
  forge-builtin's 30, PS_MKM4 and PS_ELD1 were re-recorded (they reach the new split draw), and PS_GRND and PS_WAR1
  fail as they did before this branch

## Provenance

harness-epoch-120 (was 119): the random arm's divided splits. Sessions change no result, so no stamp moves for
them. JSONL: additive only.

## Review

- review @ 6b6ff431: HIGH (one pool board was a held-out puzzle with one card swapped and an idle card added; open
  boards near held-out ones could train; the pool was not sealed; `write` did not recheck). Fixed in 73f7508e: the
  3-step rule, guard 4, the sealed pool, the recheck. The author's session read that fix, no second reviewer.
- the review checked and found clean: the split draw is uniform and legal (12 cases of 200,000 draws), session
  locking and timeouts, the loopback key handling, silent attempts

## Not done

- No model has been trained here, and no paid game was played: this is the environment, not a result.
- The free arms of every suite are to be measured again at epoch 120 before a PUZ score is quoted.
- Plain `--seeds 30000` blocks are warned about, not refused.
- `gen_gate.py` and `run_one.py` still start one process a board.

---
🤖 Generated with [Claude Code](https://claude.com/claude-code)

https://claude.ai/code/session_01J4VWxRtivDTJUgT4tiWgHz
