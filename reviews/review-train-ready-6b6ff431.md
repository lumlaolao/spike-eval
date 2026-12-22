# Review of feat/train-ready at 6b6ff431: HIGH

Read-only worker, 2026-12-21. Findings and what became of them (all fixes in 73f7508e, read by the author's session):

- HIGH: a pool board was held-out `hard-ping-e8c0c30d8064` with one card swapped and one idle card added, so the
  2-card rule passed it. Fixed: at least 3 solution steps must differ too.
- HIGH: open suite boards near held-out ones could train (106 of 240). Fixed: no generated suite board trains.
- MEDIUM: the pool manifest was not committed. Fixed: sealed; a test asserts it exists.
- MEDIUM: `write` did not recheck the pool. Fixed.
- MEDIUM: `run_arm` accepted partial rows after a failed JVM. Fixed: raises.
- LOW: JEV_PROBE_OUT inside a session, stale doc lines. Fixed.
- OPEN then: stored lines had no epoch-120 record (forge-PS_MKM4 drifts; PS_GRND, PS_WAR1 since epoch 119).

Clean: PuzzleArms.split, session locking and timeouts, loopback and key handling, grpo_groups keys, silent attempts.
