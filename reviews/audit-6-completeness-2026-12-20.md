# Audit round six (read-only, at 6dde32fc on fix/hidden-info): what a player knows that the seat is not shown

Nothing was run: each item needs a failing test first. SO = SeatObservation.java, PCL = PlayerControllerLLM.java.

## Suspects, most likely to cost a correct decision first
1. MISSING: the seat is never told what it drew (no "drew X" line; the hand is re-listed and the new card gets the
   next handle; the "(was @N)" note is suppressed for a card from a hidden zone). SO:1611, 286, 1008. TEST: Island
   in hand, the seat draws Counterspell: "you drew Counterspell @57". Same for a card bounced or tutored to hand.
2. MISSING: no link from a permanent to the cards exiled with it (Oblivion Ring, Banisher Priest, Fiend Hunter,
   Skyclave Apparition): imprint is rendered (SO:1112), "until this leaves" exile is not. SO:1099, 1054.
3. SUSPECT-HIGH: a COPY of a triggered or activated ability that may take new targets goes to Forge's AI, which
   picks the targets for the seat (PCL:5991-6005 sends only copied SPELLS to the seat; the rest falls to
   PlayerControllerAi:1313-1330 chooseNewTargetsForCopy; also a copied spell with TargetingPlayer, PCL:5997).
   TEST: Strionic Resonator (MayChooseTarget) copying the seat's Orcish Bowmasters trigger; Lithoform Engine:
   the seat must be asked and `[TALLY]` show ai=0.
4. MISSING: delayed triggers are rendered nowhere (no getDelayedTriggers in the package). SO:1592-1680. TEST: Pact
   of Negation cast on T4: at the T5 upkeep "at your next upkeep pay {3}{U}{U} or lose". Sneak Attack, Kiki-Jiki.
5. MISSING: emblems and command-zone Effect cards have no text (createEffect sets no oracle text; SO:422, 2141).
   TEST: the opponent's Elspeth emblem; a Silence effect: their text in the state or through inspect.
6. MISSING: abilities granted by another card that are not keywords (Cryptolith Rite) are not shown. SO:1268, 2141.
7. MISSING: controller vs owner on the board line (inspect has it, SO:2136). SO:1861, 1054.
8. MISSING: monstrous, renowned, goaded, suspected, saddled, Class level, crewed this turn, transformed. SO:1054-1080.
9. MISSING: mana pool restrictions (Eldrazi Temple's {C}{C} shown as plain). SO:1793.
10. MISSING: maximum hand size. SO:1706.
11. SUSPECT: kicker, chosen modes and X on the stack depend on the engine's stack description (SO:1985-2006).
12. MISSING: Mindslaver from the seat's side: LobbyPlayerLLM does not override createMindSlaveController, so Forge's
    AI plays the turn the seat controls. The reverse (an opponent controls the seat's turn) is right.
13. WRONG, minor: the graveyard's order is not labelled (SO:1619, 1955).

## Read and found right
The header (turn, phase/step, active player, priority, day/night); the player line (life, poison, counters, hand,
library, lands played, mana pool, spells cast, monarch, initiative, city's blessing); permanents (tapped, sick,
phased, counters, damage, net and base P/T, granted keywords, attachments, token, named card, chosen
type/colour/player/number, imprinted); exile and graveyard counters, suspended, foretold, plotted, adventure; the
stack top first with controller, source, kind, text, copies and targets; combat; nothing cut silently (the event
cap is 10000 with a note); commander tax, partners, commander damage, every opponent's full block; inspect (16 per
ask, 1000 per game); madness and miracle costs in the cast label.

## Not checked
Whether the stack description shows X and kicker; whether a mill or unrevealed search shows as a count; the
multiplayer turn order; oracle text on tokens; where the drawn card sits in the hand order.
