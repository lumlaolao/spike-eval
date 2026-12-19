feat(harness): landings two to four: effort and context limit, the seat's full play, best-of-three

## What

Three landings stacked on #499, merged here in order as three merge commits (main requires a pull request, and the
session that prepared them cannot open one per landing). Each merge commit's message is that landing's full record
(What, Why, Evidence, Provenance, Review, Not done):

- **e0b837f0, `integrate/dec19`:** reasoning effort is a named condition; a context-length refusal is its own cause,
  resent once with the room left, and a game that still loses a decision that way is not scored; the review tools
  count unreadable log rows; the 88 catches that returned a default in silence are counted. Harness epoch 108.
- **76250b13, `integrate/dec20`:** the seat may concede, is offered a cast the test payment rejects, names the mana
  sources that pay (`pay_with`) and shortcuts a loop (`repeat`); seats C and D of a pod can be model seats; puzzle
  intervals know the template families; a launcher page (`python3 eval/launcher.py`). Harness epoch 109.
- **7567379a, `integrate/dec21`:** a best-of-three match with sideboarding (`run_batch.py --match bo3`, exploratory);
  a concession in a pod; the work plan rewritten; the owner's standing permission to merge as an owner rule.

## Why

The owner's goal of 2026-12-17: the model plays the whole game with no restriction, on a harness that is cheap and
fast to check. Each landing's own reasons are in its merge commit.

## Evidence

- acceptance @ 7567379a: OUT=evidence/main-7567379a 22/22 stages PASS, 1452 Java, 1827 Python
  (TIER=full on the merged tree; summary.txt, head.txt and tier.txt are on the branch notes/session)
- every pin unchanged: seed 42 floor A/108/1828, random A/55/365; commander seed 5 B/51 and C/37
- each landing also passed the full tier on its own branch before the merge (evidence/int19, int20, int21)
- puzzle lines replayed at epochs 108 and 109 on all five suites; the merged tree keeps the epoch-107 records of
  the three hard suites that main already held (the only difference from the tested `integrate/dec21` tree)

## Provenance

`HARNESS_EPOCH` 107 to 109. `AnswerTool.VERSION` answer-tool-v24 to v31. `SeatObservation.VERSION` to
observation-faithful-v51. New conditions: reasoning effort, `launch`, `match`. Every new JSONL field is additive.

## Review

- review @ 7567379a: LOW the last pass on each landing was LOW; every finding of the earlier passes (three HIGH, a
  dozen MEDIUM) was fixed and confirmed closed before its landing was closed; the three merges themselves change
  only eval/suites/verified records

## Not done

- No paid game has used the new answer fields, and no match has been played with a model.
- The launcher's Forge-window route has not been tried on a machine with a display.
- The owner's open decisions: the text-grammar lane, the RL environments, the scoring of a context-limit loss.

🤖 Generated with [Claude Code](https://claude.com/claude-code)

https://claude.ai/code/session_01J4VWxRtivDTJUgT4tiWgHz
