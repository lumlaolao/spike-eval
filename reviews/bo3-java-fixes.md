# Fix list for feat/bo3, Java half (review of b747ea94, 2026-12-19)

Line numbers are from b747ea94; re-find with grep. Each fix: test first, seen red (a compile error is not red).

M1 MEDIUM. After a swap the seat's framing is stale. `YOUR DECKLIST` and `YOUR CARDS` (the rules text of the seat's
   own cards) are built once from the game-1 main deck in buildPlayers and frozen into LobbyPlayerLLM.plan
   (LlmSpikeGui.java ~12985, ~1957); game 2 reuses that text with the match memory prepended, and
   observer.setOwnDeckText is set from it. So after swapping 4 Plains for 4 Islands the model is still told it has 4
   Plains, the swapped-in cards have no rules text anywhere (decklist()/cardText() read getMain() only), and the
   game line's plan_a/plan_b are the pre-swap text. Also the sideboard ask lists sideboard cards by name only, so the
   model chooses cards whose text it was never shown.
   Fix: (a) rebuild the decklist and the card text for each game from the deck the player actually registered for
   that game (after `sideboard()` returns), so game 2's framing and plan stamp describe game 2's deck; (b) the
   sideboard ask shows the rules text of each sideboard card (the same rendering `YOUR CARDS` uses), once per name.
   Tests: after a swap, game 2's framing lists the swapped-in card with its text and not the swapped-out one; the
   sideboard ask contains the rules text of a sideboard card.
M2 MEDIUM (design). `swaps` was added to the answer tool's SHARED schema, so every single-game request changes
   (schema bytes) although best-of-three is opt-in. Declare `swaps` only when the match mode is on (the shared schema
   and the per-decision schema of the sideboard ask), so a single game's requests are byte-identical to what they
   were at answer-tool-v30. Keep the version at v31 (the tool changed) but add a test that the schema sent in a
   single game has no `swaps` property and equals the v30 schema apart from nothing, and that under MATCH=bo3 it has
   it. eval/tooluse/answer_tools.json mirrors the schema: follow what its test needs (it may need both forms, or the
   single-game form plus a note; read AnswerToolTest's mirror test).
L1. Sideboard.java ~27 vs ~105: `Swaps.out/in` are case-sensitive maps while main/side are case-insensitive. An
   answer naming "Mountain" and "mountain" passes check() then apply() throws; the decision then has two rows (the
   swap row written first, then an auto "no change" row). Key Swaps case-insensitively (merging counts) and apply
   before writing the row.
L2. LlmSpikeGui.java ~7719: after a DRAWN game the engine asks the first "not winner" to choose play or draw, and the
   seat is told "You lost the previous game, so you choose", which is false. Word it from the last outcome: lost, or
   "The previous game was a draw; you choose."
L3. LlmSpikeHeadless.java ~56/130: `game_cap_ms` on each game line of a match is the whole match's cap. Add an
   additive `match_cap_ms` to the match's game lines and the match line, and keep `game_cap_ms` as the per-game
   figure it documents (what is left of the match cap when the game starts, or the plain game cap: pick one, say it
   in ARCHITECTURE.md).
L4. SeatObservation.java ~376: `seenOpponentNames` takes every card the opponent CONTROLS on the battlefield, so the
   seat's own stolen card is listed as an opponent card seen. Use the card's owner.
L5. MatchMemory keys its maps by lobby name (the deck name). With DECK_A_NAME equal to DECK_B_NAME both seats'
   memories merge. Key by seat (A/B) instead, or refuse equal names under MATCH=bo3 if the two-player runner does not
   already refuse them (MultiSeat refuses duplicates for pods: check what the two-player path does).
T. Tests the review found missing: a match whose cap runs out in game N still writes every game line with its match
   fields and a match line with winner null (drive playGames with a tiny cap); the match memory text appears in game
   2's framing and not in game 1's; `seenOpponentNames` leaves out a face-down permanent; a lost `swaps` answer
   (invalid twice) ends as "no change", logged, counted as other lost decisions are (check `LOST`/fallback marking).

Finish: full acceptance PASS with every pin unchanged (seed 42 floor A/108/1828, random A/55/365; commander seed 5
B/51 and C/37). Harness epoch stays 109: after M2 a single game's requests are what they were.
