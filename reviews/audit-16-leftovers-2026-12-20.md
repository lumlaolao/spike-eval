# Audit 16 (read-only, 2026-12-20): the earlier audits' "not checked" lists

Read at fix/launcher-commander 42d9386b.

## Wrong
1. The demo shows PUZ margins the scorer itself withholds: eval/demo/demo_eval.py:72 calls `ps.score` and :61
   copies the headline and floors into /eval.html with no stale-floor check and no line verification; all 36
   floors of the rules-sample suite carry no epoch. docs/harness/EXPLAINER.md:139 cites 0.81, 0.73, 0.79 as
   "recomputed live".
2. Cross-k paired mode prints per-puzzle floor rates from stale floors (puzzle_score.py:680, :777); the paired
   run's own floors are never checked.
3. Twin results skip line verification (puzzle_score.py:972 calls score() directly; only scored() verifies).
4. The fallback gate passes with no evidence: an LLM arm with zero matched decisions gives failed=False,
   vacuous=False (aggregate.py:1304-1305).
5. `place_crashes` drops a crashed file with seed None silently (aggregate.py:902-903), against its docstring.
6. Game 1 of a best-of-three is not announced (MatchMemory.java:132): the model is not told it is game 1 of a
   match or that sideboarding follows.

## Suspect
- Blessings of Nature (TargetMin 0): PCL:4850 forces at least one target for divided spells, so the zero-target
  cast seems hidden.
- "Mana in any combination" costs one request per mana (PCL:7253-7265); worst realistic N about 15 (Klauth).
- Long-context price tiers: prices.json keeps none; only Haiku's `max` covers its tier; Luna's tier above 272K
  tokens is in neither (largest prompt on record 69K: latent).

## Read and found right
The companion's {3} action is on the menu through the command zone; opening-hand options are labelled by handle
and text; pod places under a cap (null with reason capped; no scorer reads place); a second cleanup and extra
combats have no per-turn guard; the split ask for counters; paired mode refuses different suite hashes, twins a
different epoch.
