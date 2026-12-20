# Audit round five (read-only, at cadec599 on fix/hidden-info): lookup tools, the game log, multiplayer

Nothing was run: each item needs a failing test first. PL = PlayerLookahead.java, SO = SeatObservation.java,
PCL = PlayerControllerLLM.java (forge-overlay/.../spike/).

## Suspects
1. LEAK: the simulate preview names an opponent card that came from its real hidden pool. `determinize` (PL:435-449)
   refills the opponent's unknown hand from its real hand plus library and the copy's library is the rest of that
   pool; `publicDelta`/`namesOnlyIn` (PL:500-510, called at PL:690-692) prints "entered the battlefield: <name>" for
   every player; the seed is the turn number (PCL:4207), so later turns draw a fresh sample. TEST: the seat previews
   Chaos Warp (or Show and Tell) at the opponent's permanent, the opponent's library holding a single Thragtusk: the
   preview must not name Thragtusk ("an unknown card").
2. SUSPECT: the preview names random cards from the seat's own library as if they were the outcome (PL:451-459
   shuffles below the known top). TEST: Collected Company with an unknown library: "cards from your library
   (unknown)", not two names.
3. MISSING: the seat's own sideboard is never listed during a game (SO:497 makes the zone visible to its owner, but
   no render path lists it). TEST: Burning Wish in hand, a three-card sideboard: a "sideboard:" line.
4. SUSPECT: log redaction works only on "Name (id)" references; a bare-name message (GameLogFormatter.java:83
   fizzle, :96 cast/triggered/activated) passes unless its source is face down (SO:1385-1433). Safe only if the host
   is public when logged. TEST: a trigger whose host stays in a hidden zone without a reveal.
5. Residual: PCL:1324 falls back to `cv.getName()` when `findByView` returns null, with no redaction (a reveal list
   holding a card that already left the game).
6. Owner note (frozen legacy profile, not to fix): the legacy snapshot hides the seat's OWN foretold cards (PCL:2559).

## Read and found right
Inspect by name returns only database text and is labelled as no evidence of presence; handles resolve only through
what the seat was shown; no tool takes an engine id or searches a zone; `memory_search` reads the seat's own archive;
the engine log carries counts for scry, surveil, mulligan and foretell and has no visitor for a draw or a search;
the preview states that the opponent does not respond on the copy; every `presented=true` caller is a card the
engine really shows the seat; the legacy snapshot names nothing hidden; multiplayer observation is per seat and no
non-final static holds what a seat knows.

## Not checked
Whether the seat is told by name what it drew; Forge's AI on the copy; commander tax rendering; whether a look at
the opponent's library (fateseal, Gonti) survives `determinize`.
