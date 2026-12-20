# Audit: menu and pre-payment checks that read something before the cast-time choice it depends on

Read-only audit at 8833c462 (branch test/gauntlet-fuzz), 2026-12-20. Nothing was run: each item needs a failing
test first. Lines are forge-overlay/.../spike/PlayerControllerLLM.java (PCL) at that commit.

## Suspect, would hide or refuse a legal play (write these tests first)
1. **Pricing emerge / offering marks a creature "used to pay" and never clears it**: its activated abilities then
   drop off later menus. PCL:10727 offerCheck(alt) -> legallyPayable:9837 -> seatCanPay:9676 -> engine adjust
   (test=true); under pricing choosePermanentsToSacrifice:8477-8479 returns the highest-mana-value creature; the mark
   is cleared only in neededMana:5881-5883. Engine: CostAdjustment.java:411-421, SpellAbilityRestriction.java:548,
   Card.java:7046. TEST: Elder Deep-Fiend in hand, Prodigal Sorcerer untapped, 7 lands: the Sorcerer's ping must be
   on every menu; predicted missing after the first menu that prices the emerge (Sorcerer.isUsedToPay()).
2. **The gift version of a cast is judged as if no gift were promised** (the cast-spell fix is only in
   unmetTargetPart). PCL:9555-9561 adds the with-gift copy only when the plain cast is not offerable; targetedX:10778
   -> requiredTargetsAvailable:10817 reads TargetMin$ X without the cast spell. Engine: AbilityUtils.java:2055.
   TEST: Into the Flood Maw, one Island, the opponent controls only an artifact: "cast with gift" must be offered.
   Also Long River's Pull with UU against a noncreature spell on the stack.
3. **A cost reduction that depends on the chosen target is never applied on the menu** (no targets yet), so the cast
   is neither tested-payable nor inside the untested bound. PCL:10727, withinManaBound:10901. Engine:
   CostAdjustment.java:590-610. TEST: Ajani's Response ({4}{W}, {3} less if it targets a tapped creature), two
   Plains, a tapped opposing creature: must be offered and cost {1}{W}. Also Banish from Edoras.
4. **A gifted cast that needs more targets asks for too few** (known from the review of 8833c462).
   ensureTargetsSet:4701 reads min/max without the cast spell; unmetTargetPart:10849 then finds min 2. TEST: Wear
   Down, gift promised, two opposing artifacts: two targets asked and the cast made. Also the "No target" row
   offered on a gifted Wildfire Howl.
5. **A spell's X may stay on the card's spell object after a successful cast** and hide a recast (targetedX:10780
   returns null when X is set). Engine: SpellAbility.java:1018-1022 clears X only for activated abilities; unknown
   whether a zone change makes new spell objects. TEST: cast Entrancing Melody at X=2, return it to hand, the
   opponent has only a mana-value-3 creature, 5+ lands: must be offered.
6. Gap noted, no card checked: only one optional cost at a time is tried when the plain cast fails (PCL:9549-9561).

## Read and found right
Kicker/bargain that changes targets (each kicked copy is offered); a dropped cast keeps no kicked/gift flag
(optional costs go on a copy); "another target"/TargetUnique/TargetsWith* (generous menu, dropped before paying);
the order optional costs -> X -> modes -> targets -> pre-payment check matches the engine's dependencies except
that targets are chosen with the card still in hand and no cast spell set (items 2 and 4); the mode filter on
triggers.

## Not checked
The tested offer for convoke, improvise, delve, assist; Phyrexian, snow and restricted mana; Strive pricing;
overload, bestow, awaken, evoke, dash; split, fuse, MDFC, adventure, omen, prototype; converge and sunburst; morph
and disguise; noTargetAtX; whether withinManaBound restores X.

## Also queued for the same batch
- the orphaned javadoc above `dropModes` (review of 0e450eca);
- the random arm can pick a cancel row together with other rows;
- forge-PS_GRND's line re-recorded (about three hours of free search; scratch suite and rows were in the scratchpad).
