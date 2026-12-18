fix(eval): the review tools count unreadable log rows, and the gate checks skipped tests

## What

Follow-ups to the landing of 2026-12-18 (PR #499), found by its reviews and by a scan of the scorers.

- The review tools report a game-log row they cannot read. `eval/jsonl_rows.py` is the one reader;
  `match_review.py` adds a LOG finding and `tool_audit.py`, `plan_audit.py` and `cost_report.py` print
  `unreadable rows: N`. A clean log's output is unchanged.
- `seed_registry.py check` prints `corpus scan: NOTHING SCANNED` when there is no training corpus, instead of PASS.
- A puzzle or multiplayer seat with no model set carries "none", as the two-player path does, not a retired Claude
  name.
- The merge gate refuses a check-tier run that left out a slow test the PR's paths need (`tier.txt` records
  `java_slow` and `py_slow`), and the scoring rule now names the game line's writer, `archive_run.py`,
  `benchmark_version.py` and the decks.

## Why

- A log cut mid-write (a killed game) read as a clean, shorter game in four tools; only `defect_analyzer.py` counted
  the skipped row.
- With the training track removed no corpus is committed, so the contamination check was green on every run and
  could not fail.
- Review of #499 at 30651fb2, two MEDIUM: the gate compared stages only, and four score-path files had no rule.

## Evidence

- acceptance @ 8ba1c157: OUT=/home/user/research_notes/acc/rows-full1 22/22 stages PASS, 1377 Java, 1754 Python
  (the gate changed, so the path rules made the run full)
- each new test was seen red before its fix: the four tools' cut-log tests, the seed check's, and the gate's
  ("need test ProposeActionsTest" not found on the old gate)

## Provenance

none (no stamp moved; `tier.txt` gains `java_slow` and `py_slow`; the tools' `--json` output gains `unreadable`)

## Review

- review @ 8ba1c157: LOW a check-tier run made before this change has no java_slow line and is refused until it
  is run again; the demo viewer can show one unreadable row while a game is still writing

## Not done

- cost_report's TOTAL line does not sum `unreadable` across runs; each run's own line shows it.
- PassGate.java and GreedyBridge.java have no path rule of their own.
- A check-tier acceptance run made before this merges must be run again before it can be recorded.

🤖 Generated with [Claude Code](https://claude.com/claude-code)

https://claude.ai/code/session_01J4VWxRtivDTJUgT4tiWgHz
