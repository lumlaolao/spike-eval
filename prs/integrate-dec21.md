feat(match): a best-of-three match with sideboarding, and a concession in a pod

## What

The fourth landing, stacked on the third (`integrate/dec20`). It lifts the last restriction the review of 2026-12-17
left on the seat that could be built without the owner: a match.

- **Best-of-three, opt-in.** `MATCH=bo3` (`run_batch.py --match bo3`, exploratory) plays up to three games between
  two players under one wall-clock cap. Before games 2 and 3 a model seat with a sideboard is asked a new decision,
  `sideboard`: it sees the match so far, its main deck, its sideboard with each card's rules text, and answers with
  `swaps` (cards out, cards in, equal counts). An invalid answer is retried, then the deck is kept; Forge's AI never
  sideboards for anyone. The loser of the previous game chooses play or draw, as the engine already asked.
- **What carries between games** is a short match memory: each earlier game's result and the opponent's cards that
  seat saw. Everything else is rebuilt per game, and the seat's decklist and card text are rebuilt from the deck it
  registered for that game.
- **The record.** One file per match: each game's line with `match_id`, `game_no`, `match`, then one `t:"match"`
  line with the winner (null when a game was capped or invalid, or nobody reached two wins). The log marks where
  each game starts.
- **The scorers.** `match` is a condition, so match games never pool with single games and an old experiment keeps
  its id. The summary prints a match block (matches played, the match win rate with its Wilson interval, what was
  not scored and why, how often each seat sideboarded). The per-game table of a match experiment is a description
  with no interval: games 2 and 3 follow sideboarding and are not independent. Every reader (the review sheet, the
  tool, plan and defect audits, the cost report) handles a three-game file per game. `rating.py` and `panel_score.py`
  refuse match games: no match score is frozen.
- **A single game is unchanged:** its requests carry the same answer-tool schema as before (`swaps` is declared only
  in a match), and its game line has no new field.
- **A concession in a pod** of three or four: the game goes on, the conceded seat is never asked again, and its
  entry in the pod line says "Conceded".
- Two low notes on the repeat marker from the last review.

## Why

- The owner's goal (2026-12-17) is the whole game. Sideboarding after game 1 and choosing play or draw as the loser
  are core play the benchmark could not measure; 42 of the 72 decks in `eval/decks` already carry a sideboard.
- A concession in a pod was untested: the play hook would have asked a seat that had already lost.

## Evidence

- acceptance @ 6663d582: OUT=evidence/int21-check 10/10 stages PASS, tier check
  (the head adds one docs commit, a line in CLAUDE.md; the full tier ran on the commit before it:)
- full tier at afa6295a: evidence/int21, 22/22 stages PASS, 1452 Java, 1827 Python
  (TIER=full; summary.txt, head.txt and tier.txt of the run are on the branch notes/session under evidence/int21)
- every pin unchanged: seed 42 floor A/108/1828, random A/55/365; commander seed 5 B/51 and C/37
- a scripted three-game match runs through the headless loop in the tests (`MatchTest`): the sideboard ask is put
  before game 2, a valid swap changes the deck, the match ends at two wins, and the lines are as described
- every new test was seen red before its fix, or by mutation where the test was written after the code (stated in
  the commit bodies)

## Provenance

Harness epoch stays 109: a single game is asked and shown exactly what it was. `AnswerTool.VERSION` answer-tool-v30
to v31 (the `swaps` field, declared only in a match). New condition: `match` (absent reads as a single game). New
additive fields on a match's lines: `match_id`, `game_no`, `match`, `match_cap_ms`; decision rows gain `game_no`.

## Review

- review @ 6663d582: LOW by the author's session for the last two commits (a two-line forward of the rebuilt framing
  through the hybrid bridge, and one test); the reviewer's pass at 3ec8d332 was LOW with three notes, two of them
  fixed by those commits and one listed under Not done
- that pass read the fix commits. The first version was read in two passes, both MEDIUM and both fixed: on the Java
  side the seat was still shown its game-1 decklist after a swap and never saw the rules text of sideboard cards
  (fixing it showed the match memory had not reached the model's prompt at all); on the Python side a rerun of a
  match could mix games from two runs, and a capped match was half-counted in the per-game table

## Not done

- No match has been played with a model: it needs a paid run and the owner's approval. No frozen panel has
  sideboards, so there is no headline match score yet; `--match bo3` requires `--exploratory`.
- A text-only backend (no function calling) cannot answer `swaps` and keeps its deck.
- Pods are single games: a match of three or four seats is refused.
- From the last review (LOW): with nothing measured yet, up to `--jobs` matches can start before the per-match
  budget estimate applies.
- The owner's open decisions are unchanged (the text-grammar lane, the RL environments, the scoring of a
  context-limit loss).

🤖 Generated with [Claude Code](https://claude.com/claude-code)

https://claude.ai/code/session_01J4VWxRtivDTJUgT4tiWgHz
