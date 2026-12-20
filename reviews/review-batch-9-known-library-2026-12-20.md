# Review: fix/known-library-cards 81efdde7 (read-only, 2026-12-20)

VERDICT: MEDIUM (fixed in d771d8f5)

- MEDIUM: the harness epoch stayed at 117 though the seat is shown a new line and a new guide sentence. Fixed:
  harness-epoch-118.
- LOW: a pick recorded for a move that never came stayed live through later reads; a later unseen move of that
  card to the top could have been shown as known. Fixed: the pick set is cleared at every read of the known top.
- LOW: no test for a scry bottom in the new line, a pick moved to a non-top position, a card put under a known
  bottom. A worker is adding them (and one for the pick fix, seen red).

Checked clean: the order shown is the engine's (London mulligan: `moveToLibrary(c, -1)` per card in the returned
order; scry: `moveToBottomOfLibrary` in list order); the read-time id check against the real last k cards means a
wrong order can only hide the line; staleness paths (a card put underneath, a mill or draw from the bottom) clear
it; the hook is guarded by `r.getOwner() == getPlayer()`; nothing of the opponent's is written; legacy profiles
never build the observer; the re-pinned shas are the current faithful profile's, which moves with every version.

Not checked: whether the v5-cache ordering prints the new line; the lookahead's copied-library code; runtime.
