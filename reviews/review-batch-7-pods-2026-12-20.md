# Review of c1feb973..546b757d (pod seats in the scorer checks; fresh read-only subagent, 2026-12-20)

VERDICT: MEDIUM. All findings fixed in a08b3310.

- MEDIUM aggregate.py summarize_games dropped a pod before its bridge_down / context_limit / log_write_failed
  counts: a pod run's dead bridge left the report. Fixed (counts first), test added.
- LOW two definitions of a pod (rating._n_players, aggregate.is_pod) that disagreed; is_pod raised on a non-int
  n_players. Fixed: rating uses is_pod; is_pod ignores a non-int.
- LOW served_differs used startswith: a shorter asked id hid another model; case differences were noted. Fixed:
  only "-<digit>" may follow the asked id; case-folded.
- LOW SCORING.md did not say the scorers refuse pods. Fixed.
- Found by the author while fixing: aggregate.bridge_down_decisions and context_limit_decisions (the reader
  defect_analyzer.py and run_batch.py share) read seats A and B only; seats C and D keep their counts in the
  `players` entries. Fixed with a test (and seat A is not read twice).

Checked clean: no pod consumer changes (the Commander canary reads the line itself; the gauntlet scan, the batch
runner's summary, match_review and defect_analyzer call none of the changed summaries); nothing asserts decisive +
draw + invalid == total; a two-seat run's output is byte-identical except the new served-differs note when it
applies; a pod cannot be a best-of-three through run_batch (--match needs --players 2).

Not checked: a hand-set PLAYERS=4 with the match variables on the Java side is not proven refused.
Declined: `_pod_key` beside the inline count in summarize_paired (the count comes from the loop that skips them).
