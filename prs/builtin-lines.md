data(puzzles): ten of the built-in suite's stale reference lines replay again

## What

- Ten of the eleven `forge-builtin` reference lines that failed replay are re-recorded: forge-PS_AKH1, AKH9, CFB,
  DOM0, ELD1, GRND, MKM4, STX4, UMA and ZNR2. Only `reference_line` and `verification` of those records changed;
  no puzzle file, tier, status or baseline did, and `suite_sha256` (which covers none of the changed fields) is the
  same.
- The work plan says where things stand after PRs #502 and #503 and records what this found (below).

## Why

`puzzle_baselines.py verify` replays every stored line at each harness epoch. Seventeen of the suite's lines are
random-arm tapes (a seed and its recorded draws); since epoch 101 the same eleven no longer matched the asks the
harness makes, so "30 replayed, 11 failed" was accepted at every landing and proved nothing about those puzzles.

The eleventh, forge-PS_WAR1, is not re-recorded: the random arm solved it 0 times in 4,841 rollouts. No action is
hidden (the cast its old line made is on the menu and is played, 941 times in 4,800 rollouts). The game is lost at
the damage split: the random arm splits combat damage evenly (3/2/2 of a trampler's 7), and the answer is 1/2/4.
The old harness made the lethal-first split for the seat; the seat is asked now, and the random arm never draws it.

## Evidence

- acceptance @ cca3fad8: OUT=evidence/builtin-lines 12/12 stages PASS (check tier), 1245 Java, 1063 Python
- `verify --suite eval/suites/puzzles-forge-builtin-v1.json --record` at harness-epoch-111: 30 lines replayed, 1
  active puzzle failed (11 before)
- `puzzle_format.py check`: OK, 34 puzzles, 26 active; `test_puzzle_format.py` and `test_puzzle_suite.py` pass
- every pin unchanged: seed 42 floor A/108/1828, random A/55/365
- each new line has the same count of solver actions per tier as the stored one, found in 240 rollouts or fewer

## Provenance

No version moves: data and a doc. The new lines were recorded on the build of main at 04f056a6 (harness epoch 111).

## Review

- none: the change touches only a suite manifest's proof fields, its replay record and a doc; the replay is the check

## Not done

- The ten new lines are random-arm tapes like the old ones and drift again when the harness changes the order of
  its asks. A line that survives needs the search replay to accept a puzzle with no `[acceptance]` section, or a
  written line kept beside a Forge puzzle.
- forge-PS_WAR1 still fails replay.
- The suite's hashed random rates predate the current harness (re-measured at epoch 111: forge-PS_STX4 9 of 40,
  above the cut-off; AKH1 and GRND 0 of 40). Not changed here: they are part of the suite hash. The work plan's
  item 7 has the fix (draw the damage split in the random arm, re-measure, freeze the suites as v2).

---
🤖 Generated with [Claude Code](https://claude.com/claude-code)

https://claude.ai/code/session_01J4VWxRtivDTJUgT4tiWgHz
