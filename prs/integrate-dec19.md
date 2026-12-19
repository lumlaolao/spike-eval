feat(eval): reasoning effort is a condition, a context-limit loss is its own cause, and follow-ups

## What

The second landing, stacked on #499. Four parts, each developed and tested on its own branch:

- **Reasoning effort is a named condition** (owner, 2026-12-17). `run_batch.py --reasoning-effort X` is the only way
  to set it: recorded in the manifest, refused on a resume under another value, refused for a value the model does
  not list, stamped on the game line (`reasoning_effort_a/_b`) and never pooled. The game model's list is the one
  OpenRouter's model listing gives (read 2026-12-19): max, xhigh, high, medium, low, none, with medium the default.
  The old table refused medium and xhigh.
- **A context-length refusal is its own cause.** A 400 (or 413) that names the model's window is not an outage. When
  the refusal's own numbers leave room, the call is sent once more with `max_tokens` cut to that room, less a
  512-token margin; it is never resent unchanged, and a reduced reply that is cut before its answer is not retried
  above the room. A decision still lost is `(context-limit)` on its row. Every scorer treats a game or puzzle
  attempt with such a decision as it treats a bridge-down one: not scored, replayable, under its own reason.
  The hedged second request of the original branch is left out: nothing measured says calls stall often enough.
- **The review tools count unreadable log rows; the gate checks skipped tests** (`fix/unreadable-rows`): one shared
  row reader, a `NOTHING SCANNED` seed check when there is no corpus, "none" as the default model name of a puzzle or
  multiplayer seat, `java_slow` and `py_slow` in `tier.txt`, and score-path files added to the scoring rule.
- **The 88 catches that returned a default in silence are counted** (`fix/census-2`), twelve tagged expected.
- Also: a fresh machine fetches the Maven dependency plugin once instead of failing every acceptance run, and
  `WORK-PLAN.md` is rewritten for 2026-12-19 (64 lines; the November plan is archived under `history/`).

## Why

- The owner asked for reasoning effort as a benchmark condition; a paid block cannot compare efforts until the
  harness pins and records them.
- A model refusal for context length was retried as an outage and the decision lost as bridge-down
  (`docs/harness/PUZZLE-COMPARISON.md`, the Kimi row), and the room parser did not read that recorded wording.
- A log cut mid-write read as a clean, shorter game in four review tools.
- Several catches that build the play menu answered "not playable" on any exception, with no trace.

## Evidence

- acceptance @ 3353d417: OUT=evidence/int19 22/22 stages PASS, 1391 Java, 1766 Python
  (TIER=full; summary.txt, head.txt and tier.txt of the run are on the branch notes/session under evidence/int19)
- canaries unmoved: seed 42 floor A/108/1828, random A/55/365
- puzzle lines replayed at epoch 108 (`puzzle_baselines.py verify --record`): rules-sample 36, hard-gen 116,
  hard-gen2 236, hard-gen3 68, all 0 failed; forge-builtin 30 replayed, 11 failed, the same 11 as at every epoch
  since 101. They ran on the build of eafdded3; the bridge fix after it changes only the handling of a refusal
- keyword gauntlet on the census branch: 29 games, every game line `"swallowed":0`
- every new test was seen red before its fix (the reports are in the commit bodies)

## Provenance

`HARNESS_EPOCH` 107 to 108 (once for this landing). The game line gains `context_limit_decisions_a/_b`; the puzzle
row and the multiplayer seat row gain `context_limit_decisions`; the context_call row gains `context_limit` and
`max_tokens_sent`; `tier.txt` gains `java_slow` and `py_slow` (all additive).

## Review

- review @ 3353d417: LOW four notes on the last fixes, listed under Not done; nothing blocking
- that pass read the three fix commits. The pass before it read the whole effort and context-limit diff at
  eafdded3: HIGH (the puzzle scorer scored an attempt that lost decisions to the context limit) and MEDIUM (a reduced
  resend cut before its answer was retried above the room and lost uncounted); both fixed and confirmed closed.
  The row-reader and gate part was reviewed at 8ba1c157 (LOW); the census part is a mechanical insertion, checked by
  script: all 88 hunks are one inserted `Swallow.note` call

## Not done

- The scoring rule for a game lost to a model's context limit is the owner's to set; until then it is not scored.
- The effort block itself (low, medium, high; about $1.70) is not played: it needs the owner's approval.
- The 81 instrumented catches that never fired in free play can only be reached by paid games or more cards.
- A check-tier acceptance run made before this merges must be run again before it can be recorded.
- The new puzzle-row and multiplayer seat-row counts have no Java test of their own.
- From the last review (LOW): a reduced resend that the deadline stops before it is sent is labelled as refused; the
  test of the cut reduced reply does not assert its label or cover a cut reply that is still usable; `named()` sits
  between `roomLeft` and its javadoc; one comment in `puzzle_score.py` omits the context limit.

🤖 Generated with [Claude Code](https://claude.com/claude-code)

https://claude.ai/code/session_01J4VWxRtivDTJUgT4tiWgHz
