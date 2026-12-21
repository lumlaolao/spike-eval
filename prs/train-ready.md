feat(rl): a model can be trained on this benchmark and tested on what it never saw

## What

- **The training environment is ready for a trainer** (`eval/rl/README.md` is the guide, start to finish). One JVM
  plays many attempts at many puzzles; an attempt can start from any point of a recorded solution, so a curriculum
  can begin near the end and move back.
- **Demonstrations and export**: `demos.py` records a solved line as the decisions a seat would have been asked,
  `export.py` writes them as chat rows with the tools exactly as the benchmark sends them.
- **A training pool apart from every test board**: `train_pool.py` draws boards, refuses one closer than 2 cards to
  any benchmark board (whatever zone the cards are in), and rechecks all of them when the pool is sealed. Pool
  `train-v1`: POOL_LINE.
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

- acceptance @ HEAD_SHA: OUT=evidence/train-ready TIER=full 23/23 stages PASS, JAVA_N Java, PY_N Python
- PINS_LINE
- random policy, 6 boards of 10 attempts each, epoch 118: solved 29/60 from 2 decisions before the end, 27/60
  from 4, 5/60 from 8, 0/60 from the beginning
- the same puzzle through the training loop and through `puzzle_solve.py`, with a loopback stub: all 8 request
  message lists byte-identical, no Authorization header
- 180 exported decisions load in `datasets` and render as a prefix under two public chat templates, 5,000 to
  6,200 tokens each
- sessions against the stored hashes: rules-sample 36/36, hard-gen3 68/68, hard-gen 116/116; 60 mixed jobs played
  twice, 118 of 120 result files equal to a fresh JVM's (the two others are one line that hits the clock in both)
- REPLAY_LINE

## Provenance

harness-epoch-120 (was 119): the random arm's divided splits. Sessions change no result, so no stamp moves for
them. JSONL: additive only.

## Review

REVIEW_LINES

## Not done

- No model has been trained here, and no paid game was played: this is the environment, not a result.
- The free arms of every suite are to be measured again at epoch 120 before a PUZ score is quoted.
- Plain `--seeds 30000` blocks are warned about, not refused.
- `gen_gate.py` and `run_one.py` still start one process a board.

---
🤖 Generated with [Claude Code](https://claude.com/claude-code)

https://claude.ai/code/session_01J4VWxRtivDTJUgT4tiWgHz
