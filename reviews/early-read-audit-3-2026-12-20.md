# Audit round three (read-only, at 83601e7b on fix/early-reads): free casts, inherited AI logic, loop guards

Nothing was run: each item needs a failing test first. PCL = forge-overlay/.../spike/PlayerControllerLLM.java.

## Suspects
1. **Forge's AI mana-source rules still filter the seat's payments** (SUSPECT-HIGH): seatCanPay PCL:9777-9780 ->
   ComputerUtilMana.canPayManaCost; ComputerUtilMana.java:369-372 (an animated manland is not tapped to animate
   another), :375-382 (a creature the pump spell targets is not tapped for mana), :727-735 (a self-sacrificing
   source the spell targets; Black Lotus via SpecialCardAi.BlackLotus.consider), :390-397. TEST: Giant Growth, the
   only untapped source is Llanowar Elves, target the Elves: must be cast and paid; predicted: payment fails after
   the target is chosen. Second: Black Lotus as the only source for a three-mana spell.
2. **A free or effect cast is offered when the spell has no legal target** (seen in a free game: Furious
   Resistance): PCL:3350-3357 asks "Cast it?" before ensureTargetsSet (PCL:3369); playStack (:3373) fails.
   Engine: AbilityUtils.java:2980 (no target filter), PlayEffect.java:460. TEST: Bloodbraid Elf cascades into
   Furious Resistance in main phase 1 with no blockers: no ask (or a logged forced decline) and the card ends on
   the library bottom with the rest.
3. **An optional additional cost that cannot be paid is offered** (free sweep fz7, 90 failed payments in one game):
   Crimestopper Sprite "collect evidence 6" offered with a graveyard that cannot pay it; the play fails and stays
   on the menu. Log: scratch wt-fz/f-fz7 (grep "Crimestopper"). Find where optional-cost copies are added (about
   PCL:9563-9575) and whether each copy's extra cost is tested.
4. The 30-failure window loop guard counts per turn, phase and stack top, not per priority window (PCL:3783-3787;
   increments PCL:223/4274/5286): in the seat's own main phase with an empty stack, cancels and failed plays add up
   across resolved spells; at 30 the seat passes the rest of the phase, untold (logged as a `t:"window"` row,
   reason loop-guard).
5. The 500-decision turn cap (PCL:3884-3893) fires silently and holds for the rest of the turn, the seat's response
   windows included; logged as `[AUTO-LEGAL] play(turn-cap)->PASS` with no window row. A two-decision loop
   (Devoted Druid + Vizier of Remedies) reaches it at about 250 iterations.
6. `isAI()` is true for the seat (owner decision needed; see audit 2 item 7): PlayEffect.java:145 and
   CopyPermanentEffect.java:175 drop RemAIDeck cards from random pools; CamouflageEffect.java:64;
   ChangeZoneEffect.java:1574 (fetches asked one card at a time); GameAction.java:2493 (spire colours asked at game
   start); PhaseHandler.java:1117 (999 plays per priority loop). An Arcane spell cast by an effect cannot be
   spliced (playStack has no splice step). `orderCosts` (CostPayment.java:142) is taken as given, not asked.

## Read and found right
The may-cast ask, the way to cast (split half, adventure, MDFC face), kicker and modes on a free cast, a mandatory
cast with a tax; madness, miracle and cycling triggers reach the seat; ControllerOwnershipTest's hook list is
mechanical (reflection, 133 hooks) and complete for controller hooks (it cannot see AI logic reached through
ComputerUtil* and isAI).

## Not checked
PCL:5935 (a copied spell with TargetingPlayer goes to super.orderAndPlaySimultaneousSa: does Forge's AI pick its
targets?); what SpecialCardAi.BlackLotus.consider returns in a test payment; the cascade card's final zone after a
failed cast; a sorcery cast by an effect on the opponent's turn; Mindslaver; the madness cost label.
