# Audit 9 (read-only, 2026-12-20): combat answers, the passed-spot key, sideboard, simulate, commander, multiplayer

Read at fix/seat-reads 9f9ebbcc. PCL = PlayerControllerLLM.java, PL = PlayerLookahead.java. Nothing was run: each
item needs a failing test first.

## Suspects
WRONG
1. Butcher Orgg (divide combat damage as you choose): PCL:8512/8522 offer the player as an option only with
   trample; with one creature and no trample PCL:8516 returns null and PCL:8480 puts all damage on that creature.
   Unblocked Orgg, divide accepted, opponent has one 1/1: all 6 to the 1/1. Blocked Orgg has the same gap.
2. Trample over planeswalkers (Thrasta): Combat.java:847-853 puts the planeswalker in the blocker list;
   `lethalDamage` (PCL:9863) is toughness-based so a planeswalker's is 0, labelled "(lethal damage: 0)", and the
   check at PCL:8525 accepts all damage to the player. Lethal for a planeswalker is its loyalty, a battle its defense.
3. Simulate's result reads as fact when Forge's AI chose inside the line (PL:836-850; only cost sacrifices are
   flagged at PL:848): a Diabolic Edict preview says "opp: lost Llanowar Elves" with no note the pick was a guess.
SUSPECT
4. Attack tax (Propaganda) is asked per attacker after the declaration (PCL:8322-8328) but the attackers ask never
   states the cost (no getAttackCost in spike/).
5. The repeat-window key (`sig` PCL:4138, `boardDigest` PCL:9515) leaves out face-down/up status, damage marked,
   attachments and mana colours: an opponent's unmorph of a 2/2 into a 2/2 may leave the seat's next window
   auto-passed as "last-sig".
6. A known top of an opponent's library (fateseal, Gonti) is blanked in the simulate copy (PL:518, PL:599); cards
   the seat scried to the bottom are reshuffled. Loses knowledge, leaks nothing.
7. Commander zone-change replacement (PCL:6777) passes the engine's question as is: "hand or library" does not say
   which, and Card.toString may carry the engine id.
8. Fact or Fiction's "choose an opponent to separate" is asked under the title "Chooser:" (TwoPilesEffect:59 to
   PCL:4572) without saying what the chosen player does.
9. Dividing counters without targets (CountersPutEffect:478: chooseNumber 1..remaining per card; PCL:6912 drops
   the params): the total and the cards still to come are not stated.

## Read and found right
Attack target per attacker (players, planeswalkers, battles, different opponents); an illegal attack refused with
the engine's reason, asked once more, then the engine's legal set; banding; blocks (several per attacker, limits,
menace, lure refused with reason); free damage division with deathtouch and trample; Thorn Elemental; sideboard
swaps all-or-nothing; simulate hides hidden information; votes; divided targets.

## Not checked
Whether a lost player shows as "HAS LOST" (Game.java:1017 removes it from getPlayers()); assignMultiBlockerDamage
past PCL:8589; attackSetRejection wording; divideShield; `specifyManaCombo` is not overridden (who picks "mana in
any combination of colours"?); block-tax payment.
