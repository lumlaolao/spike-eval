fix(seat): hidden cards stay hidden, and the seat is shown and asked what a player would be

## What

Three read-only audits (hidden information and combat; tools, log and multiplayer; completeness) named suspects,
each with a card and a board. Every one got a test first; the real ones are fixed here.

Hidden information:
- **A known card leaving a hand unseen** no longer says which card it was, and an unseen exit reads the same
  whether or not the card was known. A second reveal of a hand resets what is known of it.
- **The preview's copy of the game holds blanks** for an opponent's unseen hand and library cards and for its
  face-down cards: no name, type or abilities, so no preview shows their effects. A preview that read a blank says
  so; one that cannot swap a card safely is refused. No preview names a card that came out of a hidden zone.
- **A rival's draw no longer reveals which card it drew** from a top the seat had seen.
- A card the seat may not identify is "a hidden card" with no type line; a revealed face-down card the game no
  longer finds reads "a face-down card".

What the seat is shown:
- cards the engine lets it look at in a hidden zone; its own library list after a search; its sideboard when a
  card it has can fetch from it; what it drew ("(drawn T3)"); the cards a permanent holds in exile; pending
  delayed triggers; what an emblem or command-zone effect does; what restricted mana may pay for; granted
  abilities, owner and status marks on the board line; a hand-size limit other than seven; the graveyard's order
  and the newest end of a long graveyard.
- Engine text in these lines names cards by handle, never by engine id.

What the seat is asked:
- **It plays a turn it controls** (Mindslaver, Emrakul the Promised End): the engine's default gave that turn to
  Forge's AI. The asks open with whose turn it is playing; no concede is offered for the controlled player; its
  sideboard is not shown; rows carry the seat's name and an additive `controlled` field, and its counters add
  into the seat's own.
- **It chooses the targets of a copied ability**, keeping a target that is no longer legal where the rules allow.
- A trampler over one blocker is asked amounts under the legacy combat rules too; the attack re-ask names the
  creature that must attack.

A controlled turn draws from the seat's own arm: the controller built for it had made a second arm, which drew
from the engine's RNG in mid-game and re-read a script arm's tape from its start.

Harness epoch 114; observation v53; seat-tools v14; lookahead-preview v21.

## Why

The owner's rules: the model reads what a player at the table knows and nothing hidden, and every decision the
seat owns is asked of it. The audits are on the notes branch (`reviews/audit-4-*`, `audit-5-*`, `audit-6-*`).

## Evidence

- acceptance @ d739a7b4: OUT=evidence/hidden-info-completeness 23/23 stages PASS, 1575 Java, 1842 Python
- every pin unchanged: seed 42 floor A/108/1828, random A/55/365; commander seed 5 B/51 and C/37
- the keyword gauntlet, three arms of 29 games: 0 defect lines and 0 untested tries failed in each
- the sweep, 8 blocks of 40 decks (seeds fz1 to fz8), random then first-option policy, 640 games: defect lines
  0, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 90, 0, 0, the same as main (main at c194620b; the 1 is the game capped while
  the first-option policy answers yes to "repeat?"; the 90 are one game where that policy twice sends an invalid
  pick for collect evidence). Untested tries that failed are the same per block as on main
- puzzle lines replayed at epoch 114 on all five suites: rules-sample 36, hard-gen 116, hard-gen2 236, hard-gen3
  68 with 0 failed; forge-builtin 30 replayed, 2 failed (forge-PS_WAR1 and forge-PS_GRND, as at epoch 113)
- the first full acceptance of this line failed two full-tier contract tests (1567 of 1574): the new pending and
  effect lines printed engine ids; fixed in fb39d825 (`engineText`), test extended first
- the first replay of this line found forge-MTGP_08's stored line no longer replaying: its solver controls the
  opponent, which Forge's AI used to play. Fixed in 3de0f201 (one arm per seat, test seen red); that line is
  re-recorded (seed 4), suite hash unchanged

## Provenance

`HARNESS_EPOCH` 113 to 114; observation-faithful v52 to v53 (new state lines, each only when its fact is present);
seat-tools v13 to v14 and lookahead-preview v20 to v21 (the simulate tool says hidden cards are blanks). Additive:
a `controlled` field on rows of a controlled turn. forge-MTGP_08's reference line and verification changed.

## Review

- hidden information: reviewed in three rounds while it was written; the findings (a residual known-hand leak,
  the preview showing a hidden card's life gain, a preview result reading a blank without a note) are fixed, the
  last round found none
- completeness: review @ 8a7c106a's parent: HIGH, the seat could concede for the player it controlled; MEDIUM,
  the controlled player's sideboard was shown; LOW, rows under an unknown seat name; all fixed in 8a7c106a and
  6d1aa4a6. Review after: MEDIUM (a nested control detached the observer) and two LOW, fixed in 1d11ce27
- fb39d825 and 3de0f201 (found by this line's own acceptance and replay) were read by the author's session only

## Not done

- Owner decisions, not changed: the seat's controller reports itself to the engine as an AI; the turn cap of 500
  play decisions.
- forge-PS_GRND's line is not re-recorded; forge-PS_WAR1 still fails (the random arm's even damage split).
- A card exiled face down straight from a library leaves no history line (found by a later audit; open).
- The random baselines stored with the suites predate the controlled-turn change for forge-MTGP_08 (4 of 40 now).

---
🤖 Generated with [Claude Code](https://claude.com/claude-code)

https://claude.ai/code/session_01J4VWxRtivDTJUgT4tiWgHz
