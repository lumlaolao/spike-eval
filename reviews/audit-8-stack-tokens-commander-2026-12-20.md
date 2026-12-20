# Audit 8 (read-only, 2026-12-20): what the seat reads of the stack, tokens, commander, multiplayer, player state

Read at fix/answer-routing eb2d229a. SO = SeatObservation.java, PCL = PlayerControllerLLM.java. Nothing was run:
each item needs a failing test first.

## Suspects
WRONG
1. Kicked status and optional costs are missing from the stack: SO:2253 prints only `si.getStackDescription()`,
   which includes a conditional sub-ability whether or not its condition was met (Into the Roil reads "If this
   spell was kicked, draw a card" kicked or not). Forge computes "Kicked / Entwined / Buyback / Retraced /
   Jumpstart" in StackItemView.getOptionalCostString. Also missing: multikicker count, cast from graveyard or exile
   and exiled after (flashback, escape).
2. A DFC's other face cannot be read: inspect prints only the face that is up (SO:2401; SO:428 uses
   CardRules.getOracleText, mainPart only). Delver of Secrets: the seat cannot learn the back is a 3/2 flier.
3. The play-menu cost leaves out cost increases: `paidCostString` uses the base cost (PCL:1258, 1270). Thalia:
   Brainstorm reads "{U}". Commander tax is missing from the menu for the same reason (the player line has it).
4. No ring-bearer mark: `statusMarks` (SO:1888-1905) never reads Card.isRingBearer().
SUSPECT
5. Hidden moves leave no history line: library to hand unrevealed (Demonic Tutor), library to exile face down
   (hideaway), hand to library. Forge logs mill, discard and battlefield moves only.
6. Tokens get no rules text on the board line (`noteText` skips tokens, SO:378): Treasure, Food, Incubator, a token
   copy of a card. Copies are not marked as copies (SO:1176), nor a copied spell on the stack (SO:2244).
7. No turn order in multiplayer: players in `game.getPlayers()` order (SO:1740); a reversed order is not shown.
8. Missing player facts: cards drawn this turn, queued extra turns, Speed.

## Read and found right
Stack: chosen X, divided damage, targets by handle, controller, face-down spell text withheld, chosen modes. Own
face-down permanent named to the seat only. Transformed and flipped marks. Commander tax and damage on the player
line, command zone. Multiplayer: who attacks whom, priority, monarch, initiative, city's blessing, day/night,
every opponent's life and hand size. Poison, energy, experience, rad, lands played and left, spells cast this turn.
Hand in zone order, handles stable, own draws tagged.

## Not checked
The commander return-to-command-zone choice; "each opponent" choices; whether getPlayers() drops eliminated
players; divided allocation for counters; whether CardDb finds a back-face name; where a drawn card lands in the
hand zone; the Ring's level text.
