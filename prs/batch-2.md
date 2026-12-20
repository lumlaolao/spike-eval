fix(seat): lost answers cancel instead of choosing, and the asks, the state and the scores say more

## What

Seven read-only audits (answer routing; what the seat reads of the stack, tokens and players; combat answers;
the start and end of a game; scoring) named suspects, each with a card or an input. Every one got a test first;
the real ones are fixed here, the others stay as pins.

Answer routing:
- **A lost answer no longer chooses for the model where the play can still be cancelled.** A lost damage split or
  a lost answer to any cost (sacrifice, discard, exile, tap, crew, return, remove counters, reveal, collect
  evidence, forage, emerge) cancels the play: one LOST row, no "FAILED to pay", the play offered again unmarked.
  Before, the split was even, the first cards were paid and the largest creature was sacrificed. An effect's
  forced choice keeps its fixed fallback. A lost binary choice and a lost mandatory target are pinned as they are.
- `yield` on a play answer: the play is made and the result says the yield was not recorded. A stale
  `keep_untapped` handle is refused on a play. A reply that only sets the plan is reminded to answer (it used to
  burn its rounds), and told when the plan was refused.
- A copy's "keep this target" mark is per targeted part.

What the seat reads:
- on the stack: optional costs paid (kicked, multikicked N, buyback, overload) and "cast from graveyard:
  flashback; exiled as it leaves the stack"; a copy is marked, with its marks
- a double-faced card's other face (inspect, seen cards, the faithful deck text)
- the play-menu cost after increases, reductions and commander tax (Thalia: Brainstorm reads {1}{U})
- "[ring-bearer]"; token rules text and "[token copy of X]" (never for a face-down original); the turn order
  with three or more players; players out of the game; cards drawn beyond the normal draw; extra turns queued
- a history line when a card moves from a library to a hand unrevealed (a count, never a name)

Combat and other asks:
- Butcher Orgg's free division offers the defending player; a planeswalker's lethal damage under trample over
  planeswalkers is its loyalty, a battle's its defense
- attack and block tax are stated on the declare asks, naming the creatures that pay when only some do
- the repeat-window key covers face-down status, names, damage, attachments, pool colours, keywords, player
  counters, the monarch, stack items, the seat's hand and the graveyards: after a face-down creature turned face
  up the seat's next window was skipped as "identical"
- simulate says when the copy's engine AI made a choice inside the line, and only then
- the damage-prevention split shows each target's incoming damage; the commander zone ask, Fact or Fiction's
  chooser and counters division say what is decided; colour-combination asks say "mana i of N"; the legend-rule
  ask has no empty bracket; same-text triggers from different permanents whose state differs are asked for order
- the concede text is true in pods and matches; tied eliminations in a pod share a place; a drawn game's memory
  names every loser

Scoring (Python):
- the pooled and margin intervals of the panel score cluster on seeds (a seed's two seatings counted as
  independent: [44.5, 55.5] where the seed-level interval is [42.5, 58.1] on the test input)
- the puzzle score withholds the margin when a floor's harness epoch is missing or differs
  (`--allow-stale-floors` prints it under a STALE FLOORS line); the raw solve rate still prints
- panel seeds must be a prefix of the published list; conflicting duplicates make a panel NOT VALID; EXPLORATORY
  and UNSTAMPED statuses; the strict score and the capped and crashed counts print beside the decisive score
- aggregate says which games it left out; cost rows of a priced model with no usage are flagged as a lower bound

Harness epoch 115; observation v54; answer tool v33; lookahead-preview v22.

## Why

The owner's rules: no heuristic decides for the model, a legal action is never hidden, the model reads what a
player at the table knows, and a score is not published wrong. The audits are on the notes branch
(`reviews/audit-7-*` to `audit-11-*`), with the review of each part.

## Evidence

- acceptance @ d09df6d6: OUT=evidence/batch-2 23/23 stages PASS, 1662 Java, 1865 Python
- every pin unchanged: seed 42 floor A/108/1828, random A/55/365; commander seed 5 B/51 and C/37
- the keyword gauntlet, three arms of 29 games: 0 defect lines and 0 untested tries failed in each
- the sweep, 8 blocks of 40 decks (seeds fz1 to fz8), random then first-option policy, 640 games: defect lines
  0, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0 (main at de625206: 0, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 90, 0, 0; the
  90 failed payments of one game are gone: a lost cost answer now cancels the play; the 1 is the game capped
  while the first-option policy answers yes to "repeat?"). Untested tries that failed are the same per block
- puzzle lines replayed at epoch 115 on all five suites: rules-sample 36, hard-gen 116, hard-gen2 236, hard-gen3
  68 with 0 failed; forge-builtin 30 replayed, 2 failed (forge-PS_WAR1 and forge-PS_GRND, as at epoch 114)
- the first full acceptance of this line failed 3 of 1661 Java tests and found a real defect: a plan-only reply
  with no text threw an exception in the new reminder's audit row and the play was passed (fixed in b885267b,
  test first); the other two were the ownership ledger row for `specifyManaCombo` and the keyword sweep's
  scripted model answering a split ask
- every fix has a test seen red first; new test classes: LostSpellingTest, SeatReadsTest, CombatAsksTest,
  GameStartEndTest; 24 scorer test files pass

## Provenance

`HARNESS_EPOCH` 114 to 115; observation-faithful v53 to v54; answer-tool v32 to v33 (the yield note, the plan
reminders, the concede sentence); lookahead-preview v21 to v22. Additive: `harness_epoch` on a stored puzzle
baseline when it is measured again. Panel reports gain statuses NOT A PREFIX, EXPLORATORY, UNSTAMPED. The
random arm draws at the trigger-order ask when two different permanents' same-text triggers differ in state: no
stored puzzle line and no canary met one.

## Review

- answer routing: review @ d2e7d09a, BLOCKER (stamps) and two HIGH (a lost cost that cancelled went through
  "FAILED to pay"; the emerge concern did not hold and is pinned); review @ afe9aa9f, HIGH (crew skipped the
  cancel and a flag could leak into a later payment); all fixed
- seat reads: review @ 6ed360fb, BLOCKER (a token copy of a face-down card named it) and HIGH (a normal draw read
  as a tutor); fixed in 87e2c4ac and 2eada882 with seven MEDIUM
- combat asks: review @ ebf1df88, three MEDIUM, fixed
- game start and end: review found the audit's mulligan finding wrong (this engine bottoms right after the
  redraw); that change is reverted and pinned with the engine's real mulligan; a MEDIUM on trigger order fixed
- scoring: review @ ebdc367c's head, HIGH (the missing-usage flag missed the harness's -1), fixed with four LOW;
  every number added to the docs was traced to a stored run
- the last fix commits of each part and b885267b, 1a947458 were read by the author's session only

## Not done

- Owner decisions, not changed: which panel score is the headline when games hit the cap (both now print); strict
  mode counting a capped or crashed game against the model; the default context profile.
- Stored puzzle floors carry no epoch, so every suite's margin is withheld until the floors are measured again.
- A card exiled face down straight from a library leaves no history line; a known opponent library top is not
  kept in the simulate copy.
- The paired and twin puzzle modes do not check floor epochs; `demo_eval.py` still shows margins over old floors.
- forge-PS_GRND's line is not re-recorded; forge-PS_WAR1 still fails.

---
🤖 Generated with [Claude Code](https://claude.com/claude-code)

https://claude.ai/code/session_01J4VWxRtivDTJUgT4tiWgHz
