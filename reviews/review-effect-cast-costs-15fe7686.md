VERDICT: MEDIUM
HEAD: 15fe7686

Third pass over the whole branch: 622c1f65..15fe7686 on the points asked, the rest as reviewed at d89f9b6f and 622c1f65. No Java was run. test_puzzle_baselines, test_puzzle_suite and test_match_review: OK.

[MEDIUM] eval/puzzles/puzzle_baselines.py:990-998  a candidate left by a runner error is made active on its old floors
  scenario: `run` fails on one puzzle; work() (line 896) returns the input record as candidate + runner_error, still holding the baselines of the version it was read from. `verify --write` replays its stored line, and it verifies. retire_unverified then calls decide_status, which knows nothing of runner_error: the record is written active, the flag gone, with the previous epoch's floors. The docstring one line above says a runner-error candidate "stays one". Before ae47ebee it did, and the suite test's "no candidate" check named it.
  what still catches it: test_the_floors_carry_one_epoch..., if the floors came from another epoch; nothing does for a failed re-run at the same epoch.
  fix: `if rec.get("status") != "candidate" or "runner_error" in (rec.get("flags") or []): return rec`. Add the test row: runner_error, complete floors, verified line -> candidate.
  confidence: CONFIRMED (retire_unverified called on an active v2 record altered this way; output active, no flags, `runner_error` text still in the record).

[LOW] docs/eval/PUZZLES.md:134-140  does not say what happens to a candidate whose line replays again
  scenario: it says a candidate that "carries the flag already" is dropped; since ae47ebee one whose line verifies becomes active or dropped by its floors.
  fix: add that clause.
  confidence: CONFIRMED.

Still open from the second pass, LOW: no test reaches the rollback in playStackSeat; the CreatureType and Opponent branches of announceType and their clearing are untested. The rollback's loss of waiting triggers is now stated in the comment (accepted).

Asked and found sound:
- (a) A candidate with complete floors and a line now verified gets the status, flags and tier `run` would give: same tier_for inputs, same decide_status. One missing a required baseline (random, pass, first) is returned unchanged; one missing only the `ai` rate becomes active with tier null, as `run` would also write it (pre-existing rule: `ai` is not in REQUIRED_BASELINES). The v2 records of PS_AFR3, PS_GRND and PS_WAR1, given a verified line, come out active (tiers 2, 3 and 2; GRND keeps capped_rollouts), read with their v2 floors.
- (b) `puzzles-hard-gen-v*.json` does not match `puzzles-hard-gen2-v2.json`: the character after "gen" must be "-". The slice drops "-v" and ".json" and leaves the number. With v2 left beside v3, `later` has two entries and the length assertion fails. Suites at different versions fail the last assertion. A name such as -v3-draft.json raises ValueError, which is also a failure.
- (c) The merge is clean: for PlayerControllerLLM.java and ARCHITECTURE.md the lines it added and removed on this branch are exactly the other side's own change since the merge base; it has no hand-resolved hunk and no conflict marker is left.
- (d) NOT_LOST is right for "drawn". LOST means asked and not used; TAKEN means the harness acted where the seat had a choice. Here the card leaves no player a choice. The `(drawn)` label matches neither LOST nor HEURISTIC nor UNASKED_CHOICE.

SIMPLIFY: none.
STANDARDS: none found.
NOT CHECKED: the author's full-tier result (23/23) is not reproduced; the content of PR #516 is not reviewed here. Open from the first pass: Nether Void's unless-pay ask, lookahead games on this path, a free redraw by cancelling at a cost ask, random-arm tape shifts.
