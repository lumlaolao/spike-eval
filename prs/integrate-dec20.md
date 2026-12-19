feat(seat): the seat concedes, chooses its payment, shortcuts a loop and sits in any pod seat

## What

The third landing, stacked on the second (`integrate/dec19`). Its aim is the owner's goal that the model plays the
whole game: four of the six restrictions the review of 2026-12-17 left on the seat are lifted, with a design note for
each (`notes/session:design/full-play.md`).

- **Concede.** The play answer has `concede: true`. It ends the game as a loss for the seat; the row and the game
  line record it (`conceded_a/_b`).
- **No cast is dropped in silence.** A play the engine allows but the harness's greedy test payment rejects is logged
  and counted (`menu_unpayable_a/_b`), and when a colour-aware upper bound on the seat's mana allows it, it is offered
  on the model's menu with a plain note and a matching hand tag. A failed try leaves the game as it was. Spells that
  spend a resource before mana is paid (delve, convoke, improvise, waterbend, assist) are left off that list on
  purpose: the engine's rollback would not restore the exiled or tapped cards.
- **The seat chooses its payment.** `pay_with` on the play answer names the mana sources that pay, in order, and
  which mana ability of each; the board says what each ability of a multi-ability source makes (`makes: C | W (1
  damage) | U`). What the seat does not say is paid as before; a named source that cannot be used is logged and
  counted, never paid in silence.
- **A loop shortcut.** `repeat: N` carries the same play out N times with one ask (Magic's rule 732.2a). A question
  asked before with the same options is answered the same way; the repeat ends, and the seat is asked, as soon as an
  opponent responds, a question or its options differ, the play's cost changes or the play fails.
- **Any pod seat can be a model.** Seats C and D pass every check seats A and B pass (both tiers named, prices, the
  budget, the egress consent, the answer tool and native lookups), and the pod line names each seat's models.
- **Puzzle intervals know the template families.** Beside every puzzle-level interval the score prints one that
  resamples families (the three generated hard suites have 6, 7 and 4), with a warning under ten families.
- **A launcher.** `python3 eval/launcher.py` serves a local page to pick format, seats, decks and any OpenRouter
  model, shows the exact command, and starts the game in Forge. Nothing is greyed out: what cannot work is explained.
  A game started there is never a score.
- **Review items of the isolated-build change:** card-script drift is checked in build mode, the launch path is a
  batch condition, the build's checkout must be the one named, the per-decision cost split marks unpriced models.
- The four low notes of the last context-limit review.

## Why

- The owner's goal (2026-12-17): the model plays the game with no restriction. Before this, the model could not
  concede, could not choose which land paid, lost a legal cast whenever the greedy test payment missed it, paid one
  ask per iteration of a loop up to a cap of 500, and could not sit in seat C or D.
- A puzzle score's interval treated 116 puzzles from 6 templates as 116 independent draws.
- The owner asked for a launcher to pick format, decks and model.

## Evidence

- acceptance @ b3dc80cd: OUT=evidence/int20 22/22 stages PASS, 1433 Java, 1802 Python
  (TIER=full, 299 s; summary.txt, head.txt and tier.txt of the run are on the branch notes/session under evidence/int20)
- canaries unmoved through every step: seed 42 floor A/108/1828, random A/55/365 (the zero-model arms never see
  the new fields or menu entries)
- puzzle lines replayed at epoch 109 (`puzzle_baselines.py verify --record`, the build of 0629ff7d, whose code the
  head shares): rules-sample 36, hard-gen 116, hard-gen2 236, hard-gen3 68, all 0 failed; forge-builtin 30 replayed,
  11 failed, the same 11 as at every epoch since 101
- every new test was seen red before its fix; each feature passed full acceptance on its own branch first
  (`notes/session:evidence/seat-*`)
- the launcher page was loaded in a browser at laptop and phone widths with no script error; its server refuses a
  foreign Host, a foreign Origin and a missing token (probed with curl by the reviewer)

## Provenance

`HARNESS_EPOCH` 108 to 109 (once for this landing). `AnswerTool.VERSION` answer-tool-v24 to v30 (the fields
`concede`, `pay_with`, `repeat`). `SeatObservation.VERSION` observation-faithful-v49 to v51 (the new hand tag, the
`makes:` note). Additive fields: `conceded_*`, `menu_unpayable_*`, `pay_with_used_*`, `pay_with_dropped_*`,
`repeats_*`, `repeat_stops_*` on the game line; `repeat` and `conceded` on decision rows; model fields in a pod's
`players[]`; `launch` and `models_cd` in the batch condition (absent reads as before).

## Review

- review @ b3dc80cd: LOW two notes on the last fixes, listed under Not done; nothing blocking
- that pass read the four fix commits before the head. Each part was reviewed as it finished and fixed before the
  next: the pod work (HIGH: a model only in seat C or D would have been launched without the answer tool), the family
  intervals (MEDIUM: a count interval could exceed the suite), the launcher (LOW), concede and the untested plays
  (MEDIUM: a failed try of a delve spell was not undone), `pay_with` and `repeat` (MEDIUM: repeated rows counted as
  fallbacks; a reused answer could ignore a changed question), and the merged fixes (MEDIUM: a real fallback could
  hide behind the repeat marker). All confirmed closed

## Not done

- Best-of-three with sideboards (design section 5: a new ask, a match loop and a new score family).
- A concession in a pod of three or four is untested (does the conceded player's controller get further asks?).
- The delve, convoke, improvise, waterbend and assist exception above.
- When the mana bound cannot be computed (a repeatable mana ability, a mana ability in hand), every legal card in
  hand is offered as untested; only the window's loop guard limits the tries.
- A mana ability whose product the harness cannot name is shown as its text and cannot be picked with `pay_with`.
- The launcher's Forge-window route has not been tried on a real machine; this container has no display.
- No paid game has used the new fields.
- From the last review (LOW): a row that is not marked still clears the pending repeat marker, so the next row of a
  reused answer can be labelled as asked; defect_analyzer and match_review have no test of their own for a fallback
  next to a repeat marker.

🤖 Generated with [Claude Code](https://claude.com/claude-code)

https://claude.ai/code/session_01J4VWxRtivDTJUgT4tiWgHz
