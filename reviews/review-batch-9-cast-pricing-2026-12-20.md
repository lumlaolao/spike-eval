# Review: fix/known-library-cards d1e725e0 and 810c8569 (read-only, 2026-12-20)

VERDICT: HIGH (fixes with a worker; see LEFT-OFF.md for their commit)

- HIGH (plausible, to confirm by test): pricing every spell "as cast" now applies a raise that a target switches
  off (Mavinda, Student's Advocate: {8} more unless it targets a creature you control). The menu prices with no
  target, so the cheap legal cast is dropped. Fix: treat a cost static that reads the target like the
  target-defined X (castable at every target, untested at some, dropped at none).
- MEDIUM: the real payment's tap-type prepay passes no Cost, so for an effect cost (an unless-cost on an opponent's
  ability) it tests the opponent's ability cost with the seat as payer.
- MEDIUM: a failed multi-target untested play is never suppressed; the same failing set can be picked again and
  again in one mana state.
- LOW: `untestedFailed` is never cleared (bounded); a long doc line; no test for two permissions with different
  costs.

Checked clean: `asCast` sets only `castSA`, restores it in `finally`, nests safely, and costs one field write; the
engine itself already sets castSA on every canPlay without restoring; each menu copy is priced under its own
may-play source and the real cast carries the same SA; per-target suppression recomputes legal targets at menu
time and is keyed by object id and mana state; `untapOwnTap` restores only what the payment tapped.
Random pin: moves only if a cost static reading the cast spell is in the seed-42 decks; acceptance will show.
