# Audit round four (read-only, at 406575fe): hidden information in what the seat is shown; combat

Nothing was run: each item needs a failing test first. SO = forge-overlay/.../spike/SeatObservation.java,
PL = PlayerLookahead.java, PCL = PlayerControllerLLM.java.

## Suspects
1. LEAK: a known card that leaves a hidden zone face down is revealed by its absence and by its old handle.
   `updateKnownHidden`/`removeKnown` (SO:553-559) deletes the name from the "known in hand" list on a move out of a
   hidden zone; `onZoneChange` (SO:545) adds trail lines for every move; `inspect` on the old handle prints "Last
   seen: <name>" plus the trail (SO:1885-1889). TEST: Duress shows the opponent's hand (Saw It Coming, Exalted
   Angel); the opponent foretells one or casts one as a morph: the known list must not tell which, and
   `INSPECT @old` must not say "hand -> exile". Same for an opponent's Brainstorm put-back.
2. LEAK: the seat's own-library line (shown after it searched its library) drops cards by engine id from the real
   library (SO:621-631), so a card removed unseen (the opponent's Gonti exiling one of the top four face down)
   disappears by name. TEST: the seat fetches, then the opponent's Gonti: the line keeps the name or marks one unknown.
3. MISSING: "play with hands revealed" and "top card revealed" are never shown: `zoneVisible` (SO:489-501) is false
   for every opponent hand and library and never asks the engine's look permission. TEST: the seat controls
   Telepathy: the opponent's hand is listed; the opponent's Courser of Kruphix: its top card is listed.
4. SUSPECT-HIGH: the lookahead copy shuffles libraries and opponents' hands but leaves face-down permanents and
   face-down exile as their real cards (PL:354-380 `determinize`; PL:87 attack outlook). TEST: the same board with
   a face-down Exalted Angel vs a face-down vanilla morph and 4 open mana: the outlook must be identical.
5. SUSPECT: the attack re-ask says only "breaks an attack restriction or requirement" and does not name the creature
   though `attackSetRejection` (PCL:10766) can; after two refusals `makeAttackLegal` installs the engine's legal set
   (PCL:2796-2813, 2930-2948), logged through `auto()`. TEST: Juggernaut not declared, twice.
6. SUSPECT: trample with one blocker offers only "max trample" or "all to the blocker" (PCL:8174-8200); the splits
   between are legal and hidden. TEST: a trampling 6/6 blocked by a 2/2: any 2..6 to the blocker.
7. SUSPECT: an unknown face-up card in a hidden zone is labelled "face-down " + its real type line (SO:887-888,
   975-976 `shortRef`).

## Read and found right
Log redaction for face-down sources and "Name (id)" references; `describe`/`inspect`/`shortRef` go through
`faceKnown`/`identityKnown`; the library-top line holds only what the seat scried or looked at; "can make up to N
mana" counts battlefield sources only; the preview's public delta; attack targets per attacker, attack taxes
(declinable), block legality with reasons, exert, enlist, banding, damage order, multi-blocker damage with
deathtouch; beginning of combat gets a window when the menu has a play.

## Not checked
The legacy `buildSnapshot` path (PCL:2176-2213: raw "OPP CAST THIS GAME" lines); `presented=true` waiving the zone
rule (SO:876); ninjutsu's window; first-strike step timing; the multiplayer path; the search tool; opponent
mulligan and scry log lines.
