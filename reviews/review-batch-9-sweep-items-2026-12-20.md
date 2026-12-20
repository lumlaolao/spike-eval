# Review: fix/known-library-cards 7efcd06e, 5e1343ac, c7f55d36 (read-only, 2026-12-20)

VERDICT: MEDIUM (fixes with a worker; see LEFT-OFF.md for their commit)

- MEDIUM: ARCHITECTURE.md said legacy keeps its wording, but the repeat sentence on the ANSWER line had no profile
  gate. Decision: honour the freeze, gate the sentence to the faithful path (as the REQUIRED line is), with a
  legacy test seen red first.
- MEDIUM: the doc cited CombatAsksTest for legacy bytes; no test seated a legacy profile under a must-block
  attacker. A legacy case is being added (red by removing the guard).
- LOW: the refusal after an illegal declaration names cards by engine id on the faithful path and says "together"
  for an empty list; to go through the same handle substitution.
- LOW: the new catch paths in the tap cost are logged only as an auto count; to be recorded as a swallow (a defect
  line) with a unit test.
- LOW: a Javadoc line; PROPOSE_ACTIONS lacks the REQUIRED line (exploratory arm; one doc sentence).

Checked clean: validating the empty declaration mutates nothing and runs once per ask; the id substitution is
anchored (31 vs 311); only attackers and the defender's creatures are named; menu and payment share the Station
candidates; `[FALLBACK->AI]` can still be emitted elsewhere; version literals agree.

Not checked (asked of the fix worker): the 30-failure guard for a play that keeps ending "not paid";
declareBlockers on a lookahead copy.
