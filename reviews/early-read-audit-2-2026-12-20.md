# Audit round two (read-only, at 54d0ad35 on fix/early-reads): non-mana payments, other ways to cast, skips

Nothing was run: each item needs a failing test first. PCL = forge-overlay/.../spike/PlayerControllerLLM.java.

## Suspects
1. **Convoke test pick** (SUSPECT-HIGH): the menu's test taps the first `max` untapped creatures in battlefield
   order (PCL:7866-7867), not a matching over all; wrong-coloured ones pay nothing, the test fails and the spell is
   hidden (convoke is kept off the untested list, spendsBeforePayment PCL:~10946). Engine: CostAdjustment.java:359.
   TEST: Stoke the Flames ({2}{R}{R}, convoke), 0 lands, 4 untapped white creatures that entered first, then 2 red:
   must be offered and castable (2 white pay {2}, 2 red pay {R}{R}). Fix idea: run assignConvoke over all options.
2. **Cards in an opponent's hand or graveyard the seat may play are never listed** (SUSPECT-HIGH): PCL:9548-9549
   enumerates ComputerUtilAbility.getAvailableCards (own hand, own graveyard, own command, library tops, all exile,
   battlefield: ComputerUtilAbility.java:69-81; lands :46-56). TEST: Sen Triplets' upkeep trigger on the opponent
   who holds Lightning Bolt, seat has R: "cast Lightning Bolt" must be offered (and a land from that hand in the
   seat's main phase). Second: Whispersteel Dagger and a creature card in the opponent's graveyard.
3. **Waterbend pays a coloured symbol with a creature** (allows an illegal cast): PCL:7920; engine
   ComputerUtilMana.java:1917-1918 (coloured shards only for convoke). TEST: Water Whip ({U}{U} + Waterbend<5>),
   1 Island, 6 untapped blue creatures: must NOT be castable.
4. **The untested-play suppression key ignores non-mana changes** (PCL:286-293 manaStateSig: turn, pool, untapped
   mana sources): a failed untested play stays held that turn after a target becomes tapped, a creature arrives, the
   graveyard grows. TEST: Ajani's Response fails untested; the opposing creature becomes tapped, the seat's mana
   unchanged: must be offered again.
5. **Phyrexian mana cannot be paid with life equal to the life total** (legal, CR 119.4): lifePayable needs
   life > 2n (PCL:5612-5615; engine test ComputerUtilMana.java:740-741, AI hints :749-756). The cast lands on the
   untested list and its payment then offers no life split (PCL:5624-5641). TEST: Mental Misstep at 2 life, no blue
   source, a mana-value-1 spell on the stack: offered and payable.
6. Design, for the work plan: skips beyond "PASS-only or identical spot passed": the loop guard passes a window
   after 30 failed or cancelled plays (PCL:3785, WINDOW_LOOP_GUARD); a turn cap of 500 play decisions (PCL:3885);
   budget exhausted then PASS; "repeat-wait" (PCL:3807).
7. Design: PCL extends PlayerControllerAi and `isAI()` stays true, so the engine drops RemAIDeck cards from random
   pools for the seat (PlayEffect.java:145, CopyPermanentEffect.java:175), uses the declareBlockers path for
   Camouflage, and `orderCosts` takes the AI default. Not overridden but routed to the seat: specifyManaCombo,
   chooseEntitiesForEffect, chooseCardsForZoneChange.

## Read and found right
Delve (asked in the real cast; the test exiles the most); convoke/improvise/assist asked in the real cast;
Phyrexian by life is the seat's choice; hybrid, {C}, snow, restricted mana; every other way to cast is a
SpellAbility the engine enumerates (suspend, foretell, plot, turn face up, ninjutsu, channel, cycling, graveyard
abilities, flashback-style casts, adventure, MDFC faces) wherever the zone list reaches (gap: item 2); mana choices
(pay_with, colour asks).

## Not checked
Assist in multiplayer; affinity and undaunted with the untested bound; overload, bestow, prototype pricing; madness
and miracle triggers; companion; cascade and discover free-cast asks; legend rule, damage assignment, trigger order.
