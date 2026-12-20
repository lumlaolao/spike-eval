package forge.spike;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import forge.game.Game;
import forge.game.card.Card;
import forge.game.phase.PhaseType;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;

import org.testng.Assert;
import org.testng.ITestResult;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import static forge.spike.GoldenChecksTest.Script;
import static forge.spike.GoldenChecksTest.choice;
import static forge.spike.GoldenChecksTest.picks;
import static forge.spike.LineFindingProbeTest.bareGame;
import static forge.spike.LineFindingProbeTest.card;
import static forge.spike.LineFindingProbeTest.seat;

/**
 * The cost-side keyword surfaces (REVIEW-2026-10-16.md row S3; the 13-hook queue lived in
 * eval/surface_gaps.txt, now pruned to zero): an optional keyword cost of a real cast reaches
 * the seat through the engine's addExtraKeywordCost, the seat's answer is the one used, and
 * every prompt of every test here keeps the ask contract (AskContract). addKeywordCost /
 * chooseNumberForKeywordCost ask the "keyword-cost" type; the sacrifice shape the Casualty
 * payment adds asks "sacrifice" through LlmCostDecision as Goblin Bombardment does.
 * The wide NUMBER ask (LlmSpikeGui chooseWideKeywordCost) is the repair this class repros:
 * a reverted repair re-enumerates and the JVM dies filling the menu (pr-review 2026-10-16).
 */
public class SurfaceCostChoicesTest {

    /** The ask types this wave puts on the seat's surface; the gate below fails until the model
     *  has answered each through the live controller. */
    static final Set<String> HOOKS = new TreeSet<>(Arrays.asList("keyword-cost", "sacrifice"));

    /** Types a model answered in this class (tier smart or fast), across every test. */
    static final Set<String> ANSWERED = Collections.synchronizedSet(new TreeSet<>());

    private final List<String> asked = Collections.synchronizedList(new ArrayList<>());

    @BeforeClass
    public void init() { new LineFindingProbeTest().initializeModel(); }

    @BeforeMethod
    public void faithful() {
        PlayerControllerLLM.TEST_PROFILE_OVERRIDE = ContextProfile.V4_FAITHFUL;
        asked.clear();
        PlayerControllerLLM.TEST_ASK_TAP = asked::add;
        // This class owns its types the way the effects family does (the gate below): taps land
        // in this class's set only. GoldenChecksTest.ANSWERED stays untouched — the single acceptance
        // JVM runs the classes alphabetically, so golden's gate always runs BEFORE these tests and its
        // OWNED list cannot name types answered here (measured 2026-10-16: priorities do not reorder
        // across classes); golden's everyOwnedDecisionTypeIsExercisedHere guards its own class only.
        PlayerControllerLLM.TEST_DECISION_TAP = (type, tier) -> {
            if ("smart".equals(tier) || "fast".equals(tier)) ANSWERED.add(type);
        };
    }

    @AfterMethod(alwaysRun = true)
    public void everyAskKeepsTheContract(ITestResult result) {
        PlayerControllerLLM.TEST_PROFILE_OVERRIDE = null;
        PlayerControllerLLM.TEST_ASK_TAP = null;
        PlayerControllerLLM.TEST_DECISION_TAP = null;
        if (!result.isSuccess()) return;
        AskContract.check(result.getName(), asked);
    }

    /** Rooftop Nuisance through the play loop: the seat answers "Pay" at the Casualty ask, picks the
     *  casualty creature from the sacrifice the payment then asks for, and the card's own wording —
     *  "copy this spell and you may choose new targets for the copy" — resolves the spell twice. */
    @Test
    public void payingCasualtyIsTheSeatsAndTheSpellResolvesTwice() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        for (int i = 0; i < 4; i++) card("Plains", me, ZoneType.Library);   // the draws must draw cards
        for (int i = 0; i < 3; i++) card("Island", me, ZoneType.Battlefield);
        Card bears = card("Grizzly Bears", me, ZoneType.Battlefield);
        card("Savannah Lions", me, ZoneType.Battlefield);          // a second casualty-eligible creature: a real pick
        Card kami = card("Lantern Kami", rival, ZoneType.Battlefield);
        card("Rooftop Nuisance", me, ZoneType.Hand);
        Script model = new Script("CHOICE: 1")
                .on("You have priority", choice("CAST Rooftop Nuisance"))
                .on("Choose the TARGET", choice("Lantern Kami"))
                .on("Do not pay", choice("Pay"))
                .on("must SACRIFICE", picks("Grizzly Bears"));
        PlayerControllerLLM ctrl = seat(g, model, model);
        List<SpellAbility> r = ctrl.chooseSpellAbilityToPlay();
        Assert.assertNotNull(r, "Rooftop Nuisance was offered");
        ctrl.playChosenSpellAbility(r.get(0));
        List<String> pays = casualtyAsks(model);
        Assert.assertEquals(pays.size(), 1, "the Casualty ask came once: " + decisions(model));
        Assert.assertTrue(pays.get(0).contains("[Rooftop Nuisance: Casualty 1"),
                "the ask was Nuisance's Casualty 1, with the card's rules text: " + pays.get(0));
        g.getTriggerHandler().runWaitingTriggers();
        g.getStack().addAllTriggeredAbilitiesToStack();
        while (!g.getStack().isEmpty()) {
            g.getStack().resolveStack();
            g.getStack().addAllTriggeredAbilitiesToStack();
        }
        Assert.assertTrue(model.prompts.stream().anyMatch(q -> q.contains("Choose the TARGET for a copy of Rooftop Nuisance")),
                "the copy's new targets were the seat's: " + decisions(model));
        Assert.assertTrue(bears.isInZone(ZoneType.Graveyard), "the creature the seat named was sacrificed: " + bears.getZone());
        Assert.assertTrue(kami.isTapped(), "both resolutions tapped the target");
        Assert.assertTrue(me.getCardsIn(ZoneType.Graveyard).stream().anyMatch(c -> c.getName().equals("Rooftop Nuisance")),
                "the spell resolved");
        Assert.assertEquals(me.getCardsIn(ZoneType.Hand).size(), 2, "two draws: the original and the casualty copy");
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0);
    }

    /** The decline direction: "0" is no payment, nothing is sacrificed, and the spell resolves once,
     *  alone — no copy, no second target ask. */
    @Test
    public void decliningCasualtyResolvesTheSpellOnceWithoutSacrificing() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        for (int i = 0; i < 4; i++) card("Plains", me, ZoneType.Library);   // the draw must draw a card
        for (int i = 0; i < 3; i++) card("Island", me, ZoneType.Battlefield);
        Card bears = card("Grizzly Bears", me, ZoneType.Battlefield);
        card("Savannah Lions", me, ZoneType.Battlefield);
        Card kami = card("Lantern Kami", rival, ZoneType.Battlefield);
        card("Rooftop Nuisance", me, ZoneType.Hand);
        Script model = new Script("CHOICE: 1")
                .on("You have priority", choice("CAST Rooftop Nuisance"))
                .on("Choose the TARGET", choice("Lantern Kami"))
                .on("Do not pay", choice("Do not pay"));
        PlayerControllerLLM ctrl = seat(g, model, model);
        List<SpellAbility> r = ctrl.chooseSpellAbilityToPlay();
        Assert.assertNotNull(r);
        ctrl.playChosenSpellAbility(r.get(0));
        Assert.assertEquals(casualtyAsks(model).size(), 1, "the Casualty ask came once: " + decisions(model));
        g.getTriggerHandler().runWaitingTriggers();
        g.getStack().addAllTriggeredAbilitiesToStack();
        while (!g.getStack().isEmpty()) {
            g.getStack().resolveStack();
            g.getStack().addAllTriggeredAbilitiesToStack();
        }
        Assert.assertTrue(model.prompts.stream().noneMatch(q -> q.contains("must SACRIFICE")),
                "declining, there was no cost to pay and no cost ask: " + decisions(model));
        Assert.assertTrue(model.prompts.stream().noneMatch(q -> q.contains("Choose the TARGET for a copy of")),
                "no copy was made: " + decisions(model));
        Assert.assertTrue(bears.isInZone(ZoneType.Battlefield) && bears.isInPlay(), "nothing was sacrificed");
        Assert.assertTrue(kami.isTapped(), "the spell still resolved once");
        Assert.assertEquals(me.getCardsIn(ZoneType.Hand).size(), 1, "one draw, not two");
        Assert.assertEquals(me.getCardsIn(ZoneType.Graveyard).stream().filter(c -> c.getName().equals("Rooftop Nuisance")).count(),
                1L, "the spell went where a resolved spell goes");
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0);
    }

    /** Spell Contortion (Multikicker {1}{U}, res/cardsfolder/s/spell_contortion.txt): the seat says "1" at
     *  the keyword-cost ask, the {1}{U} is added, so five Islands pay {2}{U} plus one kick and the spell
     *  that says "Draw a card for each time Spell Contortion was kicked" draws its card. */
    @Test
    public void oneMultikickerIsPaidAndDrawsItsCard() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        for (int i = 0; i < 4; i++) card("Plains", me, ZoneType.Library);   // the kick's draw must draw a card
        for (int i = 0; i < 8; i++) card("Island", me, ZoneType.Battlefield);
        LineFindingProbeTest.rivalCasts(g, "Ponder", null);
        card("Spell Contortion", me, ZoneType.Hand);
        Script model = new Script("CHOICE: 1")
                .on("You have priority", choice("CAST Spell Contortion"))
                .on("Choose the TARGET", choice("Ponder"))
                .on("Multikicker", p -> {
                    // The engine's range is any number (Integer.MAX_VALUE); eight Islands pay {2}{U} and two {1}{U} kicks.
                    Assert.assertTrue(p.contains("3) 2") && !p.contains("4) 3"), "only the payable kicks are offered: " + p);
                    return choice("1").apply(p);
                });
        PlayerControllerLLM ctrl = seat(g, model, model);
        List<SpellAbility> r = ctrl.chooseSpellAbilityToPlay();
        Assert.assertNotNull(r, "Spell Contortion was offered");
        ctrl.playChosenSpellAbility(r.get(0));
        while (!g.getStack().isEmpty()) g.getStack().resolveStack();

        long tappedIslands = me.getCardsIn(ZoneType.Battlefield).stream()
                .filter(c -> c.getName().equals("Island") && c.isTapped()).count();
        Assert.assertEquals(tappedIslands, 5L, "{2}{U} is 3 and the {1}{U} kick is 2: five Islands: " + decisions(model));
        Assert.assertEquals(me.getCardsIn(ZoneType.Hand).size(), 1, "the kick draws its card: " + decisions(model));
        Assert.assertTrue(rival.getCardsIn(ZoneType.Graveyard).stream().anyMatch(c -> c.getName().equals("Ponder")),
                "the spell was countered");
        Assert.assertTrue(g.getStack().isEmpty());
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0);
    }

    // ------------------------------------------------------------------ costs naming the granting card

    /** The ability an Equipment grants the creature it is attached to (its original host is the Equipment). */
    private static SpellAbility granted(Card holder, Card equipment) {
        SpellAbility sa = holder.getSpellAbilities().stream().filter(s -> s.getOriginalHost() == equipment)
                .findFirst().orElse(null);
        Assert.assertNotNull(sa, equipment.getName() + " grants " + holder.getName() + " an ability");
        sa.setActivatingPlayer(holder.getController());
        return sa;
    }

    private static Card equipped(Player me, String equipment, String holder) {
        Card h = card(holder, me, ZoneType.Battlefield);
        Card e = card(equipment, me, ZoneType.Battlefield);
        e.attachToEntity(h, null);
        me.getGame().getAction().checkStaticAbilities();
        return e;
    }

    /** The seat's payment of {@code sa}'s first cost part of {@code kind}. */
    private static forge.game.cost.PaymentDecision payPart(Player me, SpellAbility sa, Class<?> kind) {
        for (forge.game.cost.CostPart p : sa.getPayCosts().getCostParts())
            if (kind.isInstance(p)) return p.accept(new LlmCostDecision(me, sa, false));
        throw new AssertionError("no " + kind.getSimpleName() + " in " + sa.getPayCosts());
    }

    /** Fishing Pole's granted "{1}, {T}, Tap Fishing Pole: put a bait counter on Fishing Pole" ({@code tapXType<1/
     *  OriginalHost/...>}). The tap part has no choice: it is the Pole. Forge's AI class has no OriginalHost case and
     *  refused it, so the menu offered a play that could not be paid (390 FAILED-to-pay rows in one sweep game). */
    @Test
    public void fishingPoleTapsTheCreatureAndThePole() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        card("Island", me, ZoneType.Battlefield);
        Card pole = equipped(me, "Fishing Pole", "Grizzly Bears");
        Card bears = pole.getAttachedTo() instanceof Card ? (Card) pole.getAttachedTo() : null;
        Script model = new Script("CHOICE: 1").on("You have priority", choice("ACTIVATE Grizzly Bears"));
        PlayerControllerLLM ctrl = seat(g, model, model);
        List<SpellAbility> r = ctrl.chooseSpellAbilityToPlay();
        Assert.assertNotNull(r, "the granted ability was offered: " + decisions(model));
        Assert.assertSame(r.get(0).getOriginalHost(), pole, "the Pole's ability was chosen: " + decisions(model));
        ctrl.playChosenSpellAbility(r.get(0));
        while (!g.getStack().isEmpty()) g.getStack().resolveStack();
        Assert.assertTrue(bears.isTapped(), "{T} tapped the creature: " + decisions(model));
        Assert.assertTrue(pole.isTapped(), "the tap part tapped the Pole: " + decisions(model));
        Assert.assertEquals(pole.getCounters(forge.game.card.CounterEnumType.BAIT), 1, "the Pole has its bait counter");
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0);
        Assert.assertTrue(asked.stream().noneMatch(p -> p.contains("you must TAP")), "no tap ask: nothing to choose");
    }

    /** Warlord's Elite ({2}{W}, and tap two untapped artifacts, creatures and/or lands) on sweep fz21's board: Plains
     *  and Mountain untapped, G floating, every other permanent tapped. The mana takes both lands, so nothing is left
     *  for the tap part; the menu tested the two parts apart, offered the cast, and the payment failed. With a Swamp
     *  and a creature more it pays: the menu and the payment must agree either way. */
    @Test
    public void warlordsEliteIsOfferedOnlyWhenTheManaLeavesTwoToTap() {
        Assert.assertFalse(eliteOfferedAndPaid(false), "with nothing left to tap the cast is not offered");
        Assert.assertTrue(eliteOfferedAndPaid(true), "with a Swamp and Grizzly Bears more it is offered and pays");
    }

    /** Whether the menu offered Warlord's Elite; asserts that an offered cast paid. */
    private boolean eliteOfferedAndPaid(boolean more) {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        for (String land : new String[] {"Island", "Forest", "Forest"})
            card(land, me, ZoneType.Battlefield).setTapped(true);
        card("Puppet Strings", me, ZoneType.Battlefield).setTapped(true);
        card("Plains", me, ZoneType.Battlefield);
        Card mountain = card("Mountain", me, ZoneType.Battlefield);
        if (more) {
            card("Swamp", me, ZoneType.Battlefield);
            card("Grizzly Bears", me, ZoneType.Battlefield).setSickness(false);
        }
        me.getManaPool().addManaNoEvent(new forge.game.mana.Mana(forge.card.MagicColor.GREEN, mountain, null, me));
        Card elite = card("Warlord's Elite", me, ZoneType.Hand);
        Script model = new Script("CHOICE: 1").on("You have priority", choice("CAST Warlord's Elite"));
        PlayerControllerLLM ctrl = seat(g, model, model);
        // The seat builds the untested list (faithful observation, no random policy), so "not offered" below
        // means neither castable nor untested.
        Assert.assertNotNull(ctrl.observer(), "the test seat has no faithful observation");
        Assert.assertTrue(ctrl.choosesOwnColours(), "the test seat has a random policy");
        if (!more) Assert.assertFalse(onMenu(me, "Warlord's Elite"), "castable or untested with nothing to tap");
        List<SpellAbility> r = ctrl.chooseSpellAbilityToPlay();
        boolean offered = model.prompts.stream().anyMatch(q -> q.contains("CAST Warlord's Elite"));
        if (!offered) return false;
        Assert.assertNotNull(r, "the offered cast was chosen");
        Assert.assertSame(r.get(0).getHostCard(), elite, "the Elite was chosen");
        boolean played = ctrl.playChosenSpellAbility(r.get(0));
        Assert.assertTrue(played && elite.isInZone(ZoneType.Stack),
                "the offered cast paid (more=" + more + "): played=" + played + ", Elite in " + elite.getZone());
        long untapped = me.getCardsIn(ZoneType.Battlefield).stream().filter(c -> !c.isTapped()).count();
        Assert.assertEquals(untapped, 0L, "the mana and the two taps took every untapped permanent");
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0);
        return true;
    }

    /** Castable or on the untested list (what the faithful menu offers). */
    private static boolean onMenu(Player me, String name) {
        PlayerControllerLLM.PlayOptions po = PlayerControllerLLM.enumeratePlayOptions(me, true, true);
        List<SpellAbility> all = new ArrayList<>(po.spells);
        all.addAll(po.mightPay);
        return all.stream().anyMatch(sa -> sa.getHostCard().getName().equals(name));
    }

    /** Review of f95eed56 (HIGH): the seat pays an unless-cost on an opponent's trigger. Charismatic Conqueror
     *  (the rival's): "they may tap that permanent" (tapXType of Card.TriggeredCard, the seat's Grizzly Bears). The
     *  tap part was tested against the activating player (the rival, who controls no such card), so the seat was
     *  forced to decline a payment it can make. */
    @Test
    public void anOpponentsConquerorAsksTheSeatToTapTheCreature() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card bears = card("Grizzly Bears", me, ZoneType.Battlefield);
        Card conqueror = card("Charismatic Conqueror", rival, ZoneType.Battlefield);
        SpellAbility sa = forge.game.ability.AbilityFactory.getAbility(conqueror, "TrigToken");
        sa.setActivatingPlayer(rival);
        sa.setTriggeringObject(forge.game.ability.AbilityKey.Card, bears);
        Script model = new Script("CHOICE: 1").on("to prevent this", choice("Pay"));
        PlayerControllerLLM ctrl = seat(g, model, model);
        boolean paid = ctrl.payCostToPreventEffect(
                new forge.game.cost.Cost(sa.getParam("UnlessCost"), true), sa, false, null);
        Assert.assertTrue(model.prompts.stream().anyMatch(q -> q.contains("to prevent this")),
                "the seat was not asked: " + model.prompts);
        Assert.assertTrue(paid, "the seat answered pay");
        Assert.assertTrue(bears.isTapped(), "paying tapped the Bears");
        Assert.assertFalse(conqueror.isTapped(), "the rival's Conqueror was tapped");
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0);
    }

    /** Review of 0ac9b3f2, item 2: the seat's Heritage Druid (a tap-type mana source; Springleaf Drum's any-color
     *  mana is not one the search tries) sends seatCanPay down the tap-type search, which tested the activating
     *  player's (the rival's) cost, not the unless-cost the seat pays. A Conqueror cost with {1} added, the
     *  entering Elvish Warrior the card to tap: with three Elves the Druid's mana taps the Warrior too, so it is
     *  not payable; with a fourth Elf it is. The plain unless-cost is asked and paid. */
    @Test
    public void anUnlessCostsTapPartIsTestedInTheDrumsSearch() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card bears = card("Elvish Warrior", me, ZoneType.Battlefield);
        card("Heritage Druid", me, ZoneType.Battlefield);
        card("Elvish Visionary", me, ZoneType.Battlefield);
        Card conqueror = card("Charismatic Conqueror", rival, ZoneType.Battlefield);
        SpellAbility sa = forge.game.ability.AbilityFactory.getAbility(conqueror, "TrigToken");
        sa.setActivatingPlayer(rival);
        sa.setTriggeringObject(forge.game.ability.AbilityKey.Card, bears);
        forge.game.cost.Cost withMana = new forge.game.cost.Cost("1 " + sa.getParam("UnlessCost"), true);
        Assert.assertFalse(PlayerControllerLLM.seatCanPay(withMana, sa, me, 0, true),
                "payable though the Druid's mana taps the Warrior the cost taps");
        card("Elvish Warrior", me, ZoneType.Battlefield);
        Assert.assertTrue(PlayerControllerLLM.seatCanPay(withMana, sa, me, 0, true), "not payable with a fourth Elf");
        Script model = new Script("CHOICE: 1").on("to prevent this", choice("Pay"));
        PlayerControllerLLM ctrl = seat(g, model, model);
        boolean paid = ctrl.payCostToPreventEffect(
                new forge.game.cost.Cost(sa.getParam("UnlessCost"), true), sa, false, null);
        Assert.assertTrue(model.prompts.stream().anyMatch(q -> q.contains("to prevent this")),
                "the seat was not asked: " + model.prompts);
        Assert.assertTrue(paid && bears.isTapped(), "not paid: the Warrior untapped");
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0);
    }

    /** Review of 810c8569, item 2: the same Conqueror cost with {1} added, paid for real by the seat with four
     *  Elves. The payment's tap-type search (prepayTapTypeManaAbilities) tested the rival's ability's own cost,
     *  not the unless-cost, so the Druid's mana could take the entering Warrior the unless-cost taps. Paid, the
     *  Warrior is tapped by the unless-cost and the Druid's three are the others. */
    @Test
    public void anUnlessCostWithManaIsPaidWithItsOwnTapPartKept() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card bears = card("Elvish Warrior", me, ZoneType.Battlefield);
        card("Heritage Druid", me, ZoneType.Battlefield);
        card("Elvish Visionary", me, ZoneType.Battlefield);
        card("Elvish Warrior", me, ZoneType.Battlefield);
        Card conqueror = card("Charismatic Conqueror", rival, ZoneType.Battlefield);
        SpellAbility sa = forge.game.ability.AbilityFactory.getAbility(conqueror, "TrigToken");
        sa.setActivatingPlayer(rival);
        sa.setTriggeringObject(forge.game.ability.AbilityKey.Card, bears);
        forge.game.cost.Cost withMana = new forge.game.cost.Cost("1 " + sa.getParam("UnlessCost"), true);
        Script model = new Script("CHOICE: 1").on("to prevent this", choice("Pay"));
        PlayerControllerLLM ctrl = seat(g, model, model);
        String[] log = {null};
        boolean[] paid = {false};
        log[0] = LineFindingProbeTest.logOf(() -> paid[0] = ctrl.payCostToPreventEffect(withMana, sa, false, null));
        Assert.assertTrue(paid[0] && bears.isTapped(), "not paid (" + paid[0] + "), the Warrior tapped "
                + bears.isTapped() + "; tapped: " + me.getCardsIn(ZoneType.Battlefield).stream()
                .filter(Card::isTapped).map(Card::getName).toList() + "\n" + log[0]);
        Assert.assertTrue(me.getCardsIn(ZoneType.Battlefield).stream().allMatch(Card::isTapped), "an Elf is untapped: tapped " + me.getCardsIn(ZoneType.Battlefield).stream()
                .filter(Card::isTapped).map(Card::getName).toList() + ", pool " + me.getManaPool().totalMana()
                + "\n" + log[0]);
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0);
    }

    /** The same defect the other way: the rival's Reservoir Kraken ("any opponent may tap an untapped creature
     *  they control") counted itself as the creature to tap, so a seat with no untapped creature was asked to pay
     *  a cost it cannot. With one untapped creature it is asked and paying taps it. */
    @Test
    public void anOpponentsKrakenAsksOnlyASeatWithACreatureToTap() {
        for (boolean untapped : new boolean[] {false, true}) {
            Game g = bareGame(PhaseType.COMBAT_BEGIN);
            Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
            Card bears = card("Grizzly Bears", me, ZoneType.Battlefield);
            bears.setTapped(!untapped);
            Card kraken = card("Reservoir Kraken", rival, ZoneType.Battlefield);
            SpellAbility sa = forge.game.ability.AbilityFactory.getAbility(kraken, "TrigTap");
            sa.setActivatingPlayer(rival);
            Script model = new Script("CHOICE: 1").on("Optional payment", choice("Pay"));
            PlayerControllerLLM ctrl = seat(g, model, model);
            boolean paid = ctrl.payCostToPreventEffect(
                    new forge.game.cost.Cost(sa.getParam("UnlessCost"), true), sa, false, null);
            boolean asked = model.prompts.stream().anyMatch(q -> q.contains("Optional payment"));
            Assert.assertEquals(asked, untapped, "asked with an untapped creature only: " + model.prompts);
            Assert.assertEquals(paid, untapped, "paid with an untapped creature only");
            Assert.assertTrue(bears.isTapped(), "the Bears end tapped");
            Assert.assertFalse(kraken.isTapped(), "the rival's Kraken was tapped for the seat's cost");
            Assert.assertEquals(ctrl.aiDelegationsCount(), 0);
        }
    }

    /** Review of f95eed56: "{1}, tap an untapped creature you control" (Aura of Dominion) with a Forest and a
     *  non-sick Llanowar Elves. A greedy plan that taps the Elves for the {1} leaves nothing to tap; the plan with
     *  the Forest pays. The ability stays offered, castable or untested, never dropped. */
    @Test
    public void aTapPartThatCompetesWithTheManaPlanStaysOffered() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        card("Forest", me, ZoneType.Battlefield);
        card("Llanowar Elves", me, ZoneType.Battlefield).setSickness(false);
        Card ogre = card("Gray Ogre", rival, ZoneType.Battlefield);
        ogre.setTapped(true);
        Card aura = card("Aura of Dominion", me, ZoneType.Battlefield);
        aura.attachToEntity(ogre, null);
        seat(g, new Script("CHOICE: 1"), new Script("CHOICE: 1"));
        SpellAbility untap = aura.getSpellAbilities().stream().filter(s -> s.isActivatedAbility()).findFirst().get();
        untap.setActivatingPlayer(me);
        Assert.assertEquals(PlayerControllerLLM.leastManaTappedByTapPart(untap.getPayCosts(), untap, me, null), 1,
                "the one tap candidate is the Elves, one mana");
        Assert.assertTrue(PlayerControllerLLM.withinManaBound(untap, me), "two mana less the Elves' one covers {1}");
        Assert.assertTrue(onMenu(me, "Aura of Dominion"), "dropped: neither castable nor untested");
    }

    /** Review of f95eed56: with Sol Ring among Warlord's Elite's tap candidates, the bound drops the two
     *  candidates that make the least (two Grizzly Bears, none), not the Ring; Plains and the Ring pay {2}{W}
     *  and the Bears are tapped, so the cast is offered. */
    @Test
    public void theBoundDropsTheLeastManaCandidatesNotTheSolRing() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        card("Plains", me, ZoneType.Battlefield);
        card("Sol Ring", me, ZoneType.Battlefield);
        card("Grizzly Bears", me, ZoneType.Battlefield);
        card("Grizzly Bears", me, ZoneType.Battlefield);
        Card elite = card("Warlord's Elite", me, ZoneType.Hand);
        seat(g, new Script("CHOICE: 1"), new Script("CHOICE: 1"));
        SpellAbility cast = elite.getFirstSpellAbility();
        cast.setActivatingPlayer(me);
        Assert.assertEquals(PlayerControllerLLM.leastManaTappedByTapPart(cast.getPayCosts(), cast, me, null), 0,
                "the bound took the Ring's mana, not the Bears'");
        Assert.assertTrue(PlayerControllerLLM.withinManaBound(cast, me), "three mana, none lost, covers {2}{W}");
        Assert.assertTrue(onMenu(me, "Warlord's Elite"), "dropped: neither castable nor untested");
    }

    /** Review of f95eed56: a summoning-sick Llanowar Elves can be tapped for Warlord's Elite's tap part, and its
     *  mana was never available, so tapping it loses none. */
    @Test
    public void aSummoningSickManaCreatureLosesNoManaWhenTapped() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        for (String land : new String[] {"Plains", "Mountain", "Swamp"}) card(land, me, ZoneType.Battlefield);
        card("Llanowar Elves", me, ZoneType.Battlefield).setSickness(true);
        card("Grizzly Bears", me, ZoneType.Battlefield);
        Card elite = card("Warlord's Elite", me, ZoneType.Hand);
        seat(g, new Script("CHOICE: 1"), new Script("CHOICE: 1"));
        SpellAbility cast = elite.getFirstSpellAbility();
        cast.setActivatingPlayer(me);
        Assert.assertEquals(PlayerControllerLLM.leastManaTappedByTapPart(cast.getPayCosts(), cast, me, null), 0,
                "the sick Elves were counted as mana lost");
        Assert.assertTrue(PlayerControllerLLM.withinManaBound(cast, me), "three lands cover {2}{W}");
        Assert.assertTrue(onMenu(me, "Warlord's Elite"), "dropped: neither castable nor untested");
    }

    /** Station with only a 0-power creature (sweep fz10, g-fz12): tapping Kiln Walker is legal and adds no
     *  counters. The seat's candidates had Forge AI's power-above-0 filter, so the list was empty, the payment
     *  fell to Forge's AI, which indexed an empty list, and a second call outside the catch killed the game. */
    @Test
    public void stationWithOnlyAZeroPowerCreatureIsPaid() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card ship = card("Warmaker Gunship", me, ZoneType.Battlefield);
        Card walker = card("Kiln Walker", me, ZoneType.Battlefield);
        Script model = new Script("CHOICE: 1").on("You have priority", choice("ACTIVATE Warmaker Gunship"));
        PlayerControllerLLM ctrl = seat(g, model, model);
        List<SpellAbility> r = ctrl.chooseSpellAbilityToPlay();
        Assert.assertNotNull(r, "Station was offered: " + decisions(model));
        ctrl.playChosenSpellAbility(r.get(0));
        while (!g.getStack().isEmpty()) g.getStack().resolveStack();
        Assert.assertTrue(walker.isTapped(), "the 0-power creature paid Station: " + decisions(model));
        Assert.assertEquals(ship.getCounters(forge.game.card.CounterEnumType.CHARGE), 0, "0 power: 0 counters");
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0);
        Assert.assertTrue(asked.stream().noneMatch(p -> p.contains("you must TAP")), "no tap ask: nothing to choose");
    }

    /** Forge's AI tap pick throwing (g-fz12: it indexed an empty list) is not paid, nothing escapes, and the swallow
     *  is recorded where gauntlet_scan and acceptance count it: an auto count alone hid it from the scanners. */
    @Test
    public void aThrowingTapPickIsNotPaidAndIsRecordedAsASwallow() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card ship = card("Warmaker Gunship", me, ZoneType.Battlefield);
        Script model = new Script("CHOICE: 1");
        PlayerControllerLLM ctrl = seat(g, model, model);
        SpellAbility sa = ship.getSpellAbilities().get(0);
        sa.setActivatingPlayer(me);
        int ai = ctrl.aiDelegationsCount(), auto = ctrl.autoPicksCount();
        Integer before = Swallow.bySite().getOrDefault("LlmCostDecision.engineTap#r1", 0);
        forge.game.cost.PaymentDecision d = new LlmCostDecision(me, sa, false).orNotPaid("engineTap", () -> {
            throw new IndexOutOfBoundsException("Index 0 out of bounds for length 0");
        });
        Assert.assertNull(d, "not paid");
        Assert.assertEquals((int) Swallow.bySite().getOrDefault("LlmCostDecision.engineTap#r1", 0), before + 1,
                "the swallow is recorded: " + Swallow.bySite());
        Assert.assertEquals(ctrl.aiDelegationsCount(), ai, "Forge's AI chose nothing");
        Assert.assertEquals(ctrl.autoPicksCount(), auto + 1, "the fixed fallback is counted");
    }

    /** A 0-power and a 3-power creature: both are legal Station taps, so the seat is asked and sees both. */
    @Test
    public void stationOffersTheZeroPowerCreatureToo() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card ship = card("Warmaker Gunship", me, ZoneType.Battlefield);
        Card walker = card("Kiln Walker", me, ZoneType.Battlefield);
        card("Hill Giant", me, ZoneType.Battlefield);
        Script model = new Script("CHOICE: 1")
                .on("You have priority", choice("ACTIVATE Warmaker Gunship"))
                .on("you must TAP", picks("Kiln Walker"));
        PlayerControllerLLM ctrl = seat(g, model, model);
        List<SpellAbility> r = ctrl.chooseSpellAbilityToPlay();
        Assert.assertNotNull(r, "Station was offered: " + decisions(model));
        ctrl.playChosenSpellAbility(r.get(0));
        while (!g.getStack().isEmpty()) g.getStack().resolveStack();
        List<String> taps = new ArrayList<>();
        for (String p : asked) if (p.contains("you must TAP")) taps.add(p);
        Assert.assertEquals(taps.size(), 1, "the seat was asked which creature: " + decisions(model));
        Assert.assertTrue(taps.get(0).contains("Kiln Walker") && taps.get(0).contains("Hill Giant"), taps.get(0));
        Assert.assertTrue(walker.isTapped(), "the seat's pick paid Station: " + decisions(model));
        Assert.assertEquals(ship.getCounters(forge.game.card.CounterEnumType.CHARGE), 0, "0 power: 0 counters");
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0);
    }

    /** With the Pole already tapped the ability cannot be paid, so it is not on the menu; the seat's tap part
     *  refuses it too, as Forge's human path does. */
    @Test
    public void aTappedFishingPoleIsNotOffered() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        card("Island", me, ZoneType.Battlefield);
        Card pole = equipped(me, "Fishing Pole", "Grizzly Bears");
        pole.setTapped(true);
        seat(g, new Script("CHOICE: 1"), new Script("CHOICE: 1"));
        Assert.assertTrue(PlayerControllerLLM.enumeratePlayOptions(me, true).spells.stream()
                .noneMatch(sa -> sa.getOriginalHost() == pole), "the bait ability offered with the Pole tapped");
        SpellAbility sa = granted((Card) pole.getAttachedTo(), pole);
        Assert.assertNull(payPart(me, sa, forge.game.cost.CostTapType.class), "a tapped Pole cannot pay the tap part");
    }

    /** Blazing Torch ({@code Sac<1/OriginalHost/...>}): the sacrifice is the Torch. */
    @Test
    public void blazingTorchSacrificesTheTorch() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card torch = equipped(me, "Blazing Torch", "Grizzly Bears");
        card("Hill Giant", me, ZoneType.Battlefield);
        seat(g, new Script("CHOICE: 1"), new Script("CHOICE: 1"));
        forge.game.cost.PaymentDecision d = payPart(me, granted((Card) torch.getAttachedTo(), torch),
                forge.game.cost.CostSacrifice.class);
        Assert.assertNotNull(d, "the Torch's sacrifice is payable");
        Assert.assertEquals(new ArrayList<>(d.cards), Collections.singletonList(torch));
    }

    /** The Dominion Bracelet ({@code Exile<1/OriginalHost/...>}): the exile is the Bracelet. */
    @Test
    public void dominionBraceletExilesTheBracelet() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card bracelet = equipped(me, "The Dominion Bracelet", "Grizzly Bears");
        card("Sol Ring", me, ZoneType.Battlefield);
        seat(g, new Script("CHOICE: 1"), new Script("CHOICE: 1"));
        forge.game.cost.PaymentDecision d = payPart(me, granted((Card) bracelet.getAttachedTo(), bracelet),
                forge.game.cost.CostExile.class);
        Assert.assertNotNull(d, "the Bracelet's exile is payable");
        Assert.assertEquals(new ArrayList<>(d.cards), Collections.singletonList(bracelet));
    }

    /** Hankyu ({@code SubCounter<All/AIM/OriginalHost/...>}): every aim counter comes off Hankyu. */
    @Test
    public void hankyuRemovesItsAimCounters() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card hankyu = equipped(me, "Hankyu", "Grizzly Bears");
        hankyu.setCounters(forge.game.card.CounterEnumType.AIM, 2);
        seat(g, new Script("CHOICE: 1"), new Script("CHOICE: 1"));
        SpellAbility dmg = ((Card) hankyu.getAttachedTo()).getSpellAbilities().stream()
                .filter(s -> s.getOriginalHost() == hankyu && s.getPayCosts().hasSpecificCostType(
                        forge.game.cost.CostRemoveCounter.class)).findFirst().orElse(null);
        Assert.assertNotNull(dmg, "Hankyu grants its damage ability");
        dmg.setActivatingPlayer(me);
        forge.game.cost.PaymentDecision d = payPart(me, dmg, forge.game.cost.CostRemoveCounter.class);
        Assert.assertNotNull(d, "removing Hankyu's aim counters is payable");
        // "All" is Hankyu's count, not the creature's (Forge's AI class read the creature's: it removed none).
        Assert.assertEquals(d.counterTable.get(null, hankyu, forge.game.card.CounterEnumType.AIM), 2,
                "both aim counters come off Hankyu");
        Assert.assertEquals(d.counterTable.totalValues(), 2, "and nothing else");
    }

    /** With no aim counter on Hankyu the engine still offers the ability ("all" of none is payable, and it deals 0):
     *  the seat pays it with nothing removed. A refusal here was the offered-and-never-paid loop again. */
    @Test
    public void hankyuWithNoAimCountersIsPaidWithNothingRemoved() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card hankyu = equipped(me, "Hankyu", "Grizzly Bears");
        seat(g, new Script("CHOICE: 1"), new Script("CHOICE: 1"));
        SpellAbility dmg = ((Card) hankyu.getAttachedTo()).getSpellAbilities().stream()
                .filter(s -> s.getOriginalHost() == hankyu && s.getPayCosts().hasSpecificCostType(
                        forge.game.cost.CostRemoveCounter.class)).findFirst().orElse(null);
        Assert.assertNotNull(dmg, "Hankyu grants its damage ability");
        dmg.setActivatingPlayer(me);
        forge.game.cost.CostRemoveCounter part =
                dmg.getPayCosts().getCostPartByType(forge.game.cost.CostRemoveCounter.class);
        Assert.assertTrue(part.canPay(dmg, me, false), "the engine says the cost is payable with no counter");
        forge.game.cost.PaymentDecision d = payPart(me, dmg, forge.game.cost.CostRemoveCounter.class);
        Assert.assertNotNull(d, "so the seat pays it");
        Assert.assertEquals(d.counterTable.totalValues(), 0, "with nothing removed");
    }

    // ------------------------------------------------------------------ every cost type (review D1)

    /** Every cost part Forge's AI pays through a {@code visit} of {@link forge.ai.AiCostDecision} is either overridden
     *  by the seat's {@link LlmCostDecision} or named on its no-choice list with the reason. A new cost type in an
     *  engine re-pin fails here until someone decides which it is. Before review D1 fourteen kinds with a choice in
     *  them were Forge's AI's, with no row and {@code ai=0}. */
    @Test
    public void everyCostTypeWithAChoiceIsTheSeatsOrNamedAsNoChoice() throws Exception {
        List<String> neither = new ArrayList<>();
        for (java.lang.reflect.Method m : forge.ai.AiCostDecision.class.getDeclaredMethods()) {
            if (!m.getName().equals("visit") || m.getParameterCount() != 1 || m.isSynthetic()) continue;
            Class<?> part = m.getParameterTypes()[0];
            boolean overridden;
            try { overridden = LlmCostDecision.class.getDeclaredMethod("visit", part) != null; }
            catch (NoSuchMethodException e) { overridden = false; }
            String reason = LlmCostDecision.NO_CHOICE.get(part.getSimpleName());
            if (overridden && reason != null) neither.add(part.getSimpleName() + " (both overridden and on the no-choice list)");
            else if (!overridden && (reason == null || reason.isEmpty())) neither.add(part.getSimpleName());
        }
        Assert.assertTrue(neither.isEmpty(), "cost types Forge's AI still pays for the seat: " + neither);
    }

    /** One game object the cost questions below are asked for: Izoni's "you may collect evidence 4" ability. */
    private static SpellAbility izoniAbility(Player me) {
        Card izoni = card("Izoni, Center of the Web", me, ZoneType.Battlefield);
        SpellAbility sa = forge.game.ability.AbilityFactory.getAbility(izoni.getSVar("TrigToken"), izoni);
        sa.setActivatingPlayer(me);
        return sa;
    }

    private static forge.game.cost.PaymentDecision pay(Player me, SpellAbility sa, String cost) {
        forge.game.cost.CostPart part = new forge.game.cost.Cost(cost, true).getCostParts().get(0);
        return part.accept(new LlmCostDecision(me, sa, true));
    }

    /** Collect evidence 4 (Izoni): which graveyard cards are exiled is the seat's. Forge's AI chose with
     *  ComputerUtil.chooseCollectEvidence, with no ask and no row (review D1). */
    @Test
    public void collectEvidenceIsTheSeatsPick() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        SpellAbility sa = izoniAbility(me);
        card("Grizzly Bears", me, ZoneType.Graveyard);
        card("Hill Giant", me, ZoneType.Graveyard);
        Card angel = card("Serra Angel", me, ZoneType.Graveyard);
        Script model = new Script("CHOICE: 1").on("COLLECT EVIDENCE", picks("Serra Angel"));
        PlayerControllerLLM ctrl = seat(g, model, model);
        forge.game.cost.PaymentDecision d = pay(me, sa, "CollectEvidence<4>");
        Assert.assertNotNull(d, "collect evidence 4 is payable: " + decisions(model));
        Assert.assertEquals(new ArrayList<>(d.cards), Collections.singletonList(angel), "the seat's pick: " + decisions(model));
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0);
    }

    /** Behold a creature and reveal a creature: which card is the seat's (Forge's AI beheld its best creature and
     *  revealed its worst). */
    @Test
    public void beholdAndRevealAreTheSeatsPick() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        SpellAbility sa = izoniAbility(me);
        Card bears = card("Grizzly Bears", me, ZoneType.Hand);
        Card angel = card("Serra Angel", me, ZoneType.Hand);
        Script model = new Script("CHOICE: 1").on("BEHOLD", picks("Grizzly Bears")).on("REVEAL", picks("Serra Angel"));
        PlayerControllerLLM ctrl = seat(g, model, model);
        Assert.assertEquals(new ArrayList<>(pay(me, sa, "Behold<1/Creature>").cards), Collections.singletonList(bears),
                "behold: " + decisions(model));
        Assert.assertEquals(new ArrayList<>(pay(me, sa, "Reveal<1/Creature>").cards), Collections.singletonList(angel),
                "reveal: " + decisions(model));
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0);
    }

    /** Remove two counters from among creatures you control: which creature loses them is the seat's, one counter at
     *  a time (Forge's AI chose by its own counter preference). */
    @Test
    public void removingCountersFromAmongCreaturesIsTheSeats() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        SpellAbility sa = izoniAbility(me);
        Card bears = card("Grizzly Bears", me, ZoneType.Battlefield);
        Card angel = card("Serra Angel", me, ZoneType.Battlefield);
        bears.setCounters(forge.game.card.CounterEnumType.P1P1, 2);
        angel.setCounters(forge.game.card.CounterEnumType.P1P1, 2);
        Script model = new Script("CHOICE: 1").on("REMOVE", picks("Serra Angel"));
        PlayerControllerLLM ctrl = seat(g, model, model);
        forge.game.cost.PaymentDecision d = pay(me, sa, "RemoveAnyCounter<2/Any/Creature.YouCtrl/among creatures you control>");
        Assert.assertNotNull(d, "payable: " + decisions(model));
        Assert.assertEquals(d.counterTable.get(null, angel, forge.game.card.CounterEnumType.P1P1), 2,
                "both counters from the creature the seat named: " + decisions(model));
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0);
    }

    /** One cost shape inside an overridden visit: the cost text, the board it is paid on, and the cards it must take.
     *  Review M1: these shapes went to Forge's AI (a total mana value, different names) or were refused by it (the
     *  rest), so a play with one could never be paid. */
    static final String[][] SHAPES = {
            // cost, the seat's hand, its graveyard (bottom first), the rival's graveyard, its battlefield, the model's
            // picks, the cards paid
            {"Discard<2/Card+WithDifferentNames>", "Grizzly Bears,Grizzly Bears,Serra Angel", "", "", "", "Grizzly Bears,Serra Angel", "Grizzly Bears,Serra Angel"},
            {"Discard<2/Card.nonLand+WithSameName/nonland cards with the same name>", "Grizzly Bears,Grizzly Bears,Serra Angel", "", "", "", "", "Grizzly Bears,Grizzly Bears"},
            {"ExileFromGrave<1+/Card+withTotalCMCGE5>", "", "Grizzly Bears,Hill Giant,Serra Angel", "", "", "Grizzly Bears,Hill Giant", "Grizzly Bears,Hill Giant"},
            {"ExileFromGrave<1/Creature+FromTopGrave>", "", "Grizzly Bears,Serra Angel", "", "", "", "Serra Angel"},
            {"ExileSameGrave<2/Creature>", "", "Grizzly Bears", "Serra Angel,Hill Giant", "", "", "Hill Giant,Serra Angel"},
            {"Sac<All/Creature.nonLegendary>", "", "", "", "Grizzly Bears,Serra Angel", "", "Grizzly Bears,Serra Angel"},
    };

    @Test
    public void everyCostShapeInsideAnOverriddenVisitIsPaidTheSeatsWay() {
        List<String> wrong = new ArrayList<>();
        for (String[] shape : SHAPES) {
            Game g = bareGame(PhaseType.MAIN1);
            Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
            SpellAbility sa = izoniAbility(me);
            for (String n : names(shape[1])) card(n, me, ZoneType.Hand);
            for (String n : names(shape[2])) card(n, me, ZoneType.Graveyard);
            for (String n : names(shape[3])) card(n, rival, ZoneType.Graveyard);
            for (String n : names(shape[4])) card(n, me, ZoneType.Battlefield);
            Script model = new Script("CHOICE: 1").on("COST", shape[5].isEmpty() ? p -> "PICKS: 1" : picks(names(shape[5]).toArray(new String[0])));
            PlayerControllerLLM ctrl = seat(g, model, model);
            forge.game.cost.PaymentDecision d = pay(me, sa, shape[0]);
            List<String> paid = new ArrayList<>();
            if (d != null) for (Card c : d.cards) paid.add(c.getName());
            Collections.sort(paid);
            if (d == null || !paid.equals(names(shape[6])) || ctrl.aiDelegationsCount() != 0)
                wrong.add(shape[0] + " paid " + (d == null ? "nothing" : paid) + ": " + decisions(model));
        }
        Assert.assertTrue(wrong.isEmpty(), String.join("\n", wrong));
    }

    private static List<String> names(String csv) {
        List<String> out = new ArrayList<>();
        for (String n : csv.split(",")) if (!n.isEmpty()) out.add(n);
        return out;
    }

    /** Review M5: a pick that breaks the cost's rule is asked once more with the rule, and the second, valid pick is
     *  the one paid. */
    @Test
    public void aPickThatBreaksTheRuleIsAskedAgainWithIt() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        SpellAbility sa = izoniAbility(me);
        card("Grizzly Bears", me, ZoneType.Graveyard);
        card("Hill Giant", me, ZoneType.Graveyard);
        Card angel = card("Serra Angel", me, ZoneType.Graveyard);
        Script model = new Script("CHOICE: 1").on("COLLECT EVIDENCE",
                p -> p.contains("do not") ? picks("Serra Angel").apply(p) : picks("Grizzly Bears").apply(p));
        PlayerControllerLLM ctrl = seat(g, model, model);
        forge.game.cost.PaymentDecision d = pay(me, sa, "CollectEvidence<4>");
        Assert.assertEquals(new ArrayList<>(d.cards), Collections.singletonList(angel), decisions(model));
        Assert.assertEquals(model.prompts.stream().filter(p -> p.contains("COLLECT EVIDENCE")).count(), 2L, "asked twice");
        Assert.assertTrue(model.prompts.get(1).contains("total mana value must be 4 or more"), "the rule is given");
    }

    /** Review M5: twice a pick that breaks the rule. An effect's cost takes a fixed legal set, recorded; a cast or
     *  activation not committed yet is not paid (as crew), so the seat chooses again from the menu. */
    @Test
    public void aLostPickIsAFixedSetForAnEffectAndNotPaidForAPlay() {
        for (boolean effect : new boolean[] {true, false}) {
            Game g = bareGame(PhaseType.MAIN1);
            Player me = g.getPlayers().get(0);
            SpellAbility sa = izoniAbility(me);
            for (String n : new String[] {"Grizzly Bears", "Hill Giant", "Serra Angel", "Llanowar Elves"}) card(n, me, ZoneType.Graveyard);
            Script model = new Script("CHOICE: 1").on("FORAGE", picks("Grizzly Bears", "Hill Giant"));
            PlayerControllerLLM ctrl = seat(g, model, model);
            LlmCostDecision dec = new LlmCostDecision(me, sa, effect);
            if (!effect) dec.offerCancel();
            forge.game.cost.PaymentDecision d = new forge.game.cost.Cost("Forage", true).getCostParts().get(0).accept(dec);
            if (effect) Assert.assertEquals(d.cards.size(), 3, "three graveyard cards, a fixed legal set: " + decisions(model));
            else Assert.assertNull(d, "a play not committed is not paid: " + decisions(model));
            Assert.assertFalse(dec.cancelled());
            Assert.assertEquals(ctrl.aiDelegationsCount(), 0);
        }
    }

    /** Review M5, L8: CANCEL is offered at the new cost asks while the play is not committed, the gift's opponent
     *  included, and answering it pays nothing. */
    @Test
    public void cancelIsOfferedAtTheNewCostAsks() {
        Game g = bareGame(PhaseType.MAIN1, 3);
        Player me = g.getPlayers().get(0), third = g.getPlayers().get(2);
        SpellAbility sa = izoniAbility(me);
        card("Grizzly Bears", me, ZoneType.Graveyard);
        card("Serra Angel", me, ZoneType.Graveyard);
        Script model = new Script("CHOICE: 1")
                .on("COLLECT EVIDENCE", p -> "PICKS: " + GoldenChecksTest.opt(p, "CANCEL"))
                .on("PROMISE A GIFT", p -> p.contains("CANCEL") ? "PICKS: " + GoldenChecksTest.opt(p, "opponent (Third)") : "PICKS: 99");
        seat(g, model, model);
        LlmCostDecision dec = new LlmCostDecision(me, sa, false).offerCancel();
        Assert.assertNull(new forge.game.cost.Cost("CollectEvidence<4>", true).getCostParts().get(0).accept(dec));
        Assert.assertTrue(dec.cancelled(), "collect evidence was cancelled: " + decisions(model));
        LlmCostDecision gift = new LlmCostDecision(me, sa, false).offerCancel();
        forge.game.cost.PaymentDecision d = new forge.game.cost.Cost("PromiseGift", true).getCostParts().get(0).accept(gift);
        Assert.assertNotNull(d, "the gift was paid: " + decisions(model));
        Assert.assertEquals(d.players, Collections.singletonList(third), "the opponent the seat named");
    }

    /** Review L7: putting two cards from one graveyard on the library offers only the graveyards that hold two. */
    @Test
    public void putFromTheSameGraveyardOffersOnlyOwnersWithEnough() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        SpellAbility sa = izoniAbility(me);
        card("Grizzly Bears", me, ZoneType.Graveyard);
        card("Serra Angel", rival, ZoneType.Graveyard);
        card("Hill Giant", rival, ZoneType.Graveyard);
        card("Llanowar Elves", rival, ZoneType.Graveyard);
        Script model = new Script("CHOICE: 1").on("PUT", picks("Serra Angel", "Hill Giant"));
        seat(g, model, model);
        forge.game.cost.PaymentDecision d = pay(me, sa, "PutCardToLibFromSameGrave<2/-1/Card>");
        Assert.assertNotNull(d, decisions(model));
        Assert.assertEquals(d.cards.size(), 2);
        Assert.assertFalse(decisions(model).contains("Grizzly Bears"), "the seat's one card is not offered: " + decisions(model));
    }

    // ------------------------------------------------------------------ the gate

    /** Runs last: a model has answered every surface hook this class owns through the live controller. */
    @Test(priority = 1000)
    public void theSurfaceHooksAreAskedAndAnsweredByTheModel() {
        SurfaceHooks.assertEveryHookAnswered(HOOKS, ANSWERED);
    }

    private static List<String> casualtyAsks(Script model) {
        List<String> out = new ArrayList<>();
        for (String q : model.prompts) if (q.contains("Do not pay") && q.contains("Casualty")) out.add(q);
        return out;
    }

    private static String decisions(Script model) {
        return PromptFidelityTest.decisions(model);
    }
}
