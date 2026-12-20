package forge.spike;

import java.util.List;

import forge.GuiDesktop;
import forge.game.Game;
import forge.game.card.Card;
import forge.game.phase.PhaseType;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;
import forge.gui.GuiBase;
import forge.localinstance.properties.ForgePreferences.FPref;
import forge.model.FModel;
import org.testng.Assert;
import org.testng.annotations.AfterClass;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import static forge.spike.LineFindingProbeTest.bareGame;
import static forge.spike.LineFindingProbeTest.card;

/** A play's `pay_with` (design full-play #1): the seat names the mana sources that pay for a play, and which mana
 *  ability of a source; the harness activates them before the engine's payment, on a real board. */
public class PayWithTest {
    private static boolean initialized;

    @BeforeClass
    public void quickRetries() { QuickRetries.on(); }

    @AfterClass(alwaysRun = true)
    public void realRetries() { QuickRetries.off(); }

    @BeforeClass
    public void initializeModel() {
        if (initialized) return;
        GuiBase.setInterface(new GuiDesktop());
        FModel.initialize(null, preferences -> {
            preferences.setPref(FPref.LOAD_CARD_SCRIPTS_LAZILY, false);
            preferences.setPref(FPref.UI_LANGUAGE, "en-US");
            return null;
        });
        initialized = true;
    }

    @BeforeMethod
    public void faithful() { PlayerControllerLLM.TEST_PROFILE_OVERRIDE = ContextProfile.V4_FAITHFUL; }

    @AfterMethod(alwaysRun = true)
    public void legacy() { PlayerControllerLLM.TEST_PROFILE_OVERRIDE = null; }

    private Game game;
    private Player me;
    private LineFindingProbeTest.Recorder model;
    private PlayerControllerLLM ctrl;

    private void board(String... battlefield) {
        game = bareGame(PhaseType.MAIN1);
        me = game.getPlayers().get(0);
        for (String n : battlefield) card(n, me, ZoneType.Battlefield);
        model = new LineFindingProbeTest.Recorder("CHOICE: 1");
        ctrl = LineFindingProbeTest.seat(game, model, model);
        Assert.assertNotNull(ctrl.observer(), "the seat reads the faithful board: handles name its permanents");
    }

    private Card on(String name, int nth) {
        int i = 0;
        for (Card c : me.getCardsIn(ZoneType.Battlefield)) if (c.getName().equals(name) && i++ == nth) return c;
        throw new AssertionError("no " + name + " #" + nth);
    }

    private AnswerTool.PayWith pw(Card c, String mana) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("@(\\d+)").matcher(ctrl.observer().shortRef(c));
        Assert.assertTrue(m.find(), ctrl.observer().shortRef(c));
        return new AnswerTool.PayWith(Integer.parseInt(m.group(1)), mana);
    }

    private SpellAbility spell(String name) {
        SpellAbility sa = card(name, me, ZoneType.Hand).getFirstSpellAbility();
        sa.setActivatingPlayer(me);
        return sa;
    }

    private boolean pay(SpellAbility sa) { return ctrl.payManaCost(sa.getPayCosts().getCostMana(), sa, null, null, false); }

    private static int used() { return LlmSpikeGui.payWithUsed.getOrDefault("Seat", 0); }
    private static int dropped() { return LlmSpikeGui.payWithDropped.getOrDefault("Seat", 0); }

    /** (a) Adarkar Wastes and a Plains pay {W}: the seat names the Plains, so the Wastes stays untapped, no damage. */
    @Test
    public void thePlainsPaysAndThePainlandStaysUntapped() {
        board("Adarkar Wastes", "Plains");
        Card wastes = on("Adarkar Wastes", 0), plains = on("Plains", 0);
        SpellAbility lions = spell("Savannah Lions");
        int u = used(), d = dropped();
        ctrl.sayPayWith(lions, List.of(pw(plains, null)));
        Assert.assertTrue(pay(lions), "{W} was not paid");
        Assert.assertTrue(plains.isTapped(), "the named Plains did not pay");
        Assert.assertFalse(wastes.isTapped(), "the Wastes was tapped though the seat named the Plains");
        Assert.assertEquals(me.getLife(), 20, "damage was taken");
        Assert.assertEquals(used() - u, 1);
        Assert.assertEquals(dropped() - d, 0);
        Assert.assertEquals(model.prompts.size(), 0, "a question was asked though the seat said how to pay: " + model.prompts);
    }

    /** (b) The Wastes' colourless ability, named by the mana it makes, pays a generic cost: no damage. */
    @Test
    public void thePainlandsColourlessAbilityPaysAGenericCost() {
        board("Adarkar Wastes", "Plains");
        Card wastes = on("Adarkar Wastes", 0), plains = on("Plains", 0);
        SpellAbility ring = spell("Sol Ring");
        ctrl.sayPayWith(ring, List.of(pw(wastes, "C")));
        Assert.assertTrue(pay(ring), "{1} was not paid");
        Assert.assertTrue(wastes.isTapped(), "the named Wastes did not pay");
        Assert.assertFalse(plains.isTapped(), "the Plains was tapped too");
        Assert.assertEquals(me.getLife(), 20, "the Wastes' damaging ability was used, not its {C}");
    }

    /** (b2) Each product in the board's `makes:` note of the Wastes, given as `mana`, names one ability of it. */
    @Test
    public void eachProductOfTheBoardsNoteNamesAnAbility() {
        board("Adarkar Wastes", "Plains");
        Card wastes = on("Adarkar Wastes", 0);
        String note = SeatObservation.makesNote(wastes);
        Assert.assertTrue(note.startsWith(" makes: "), note);
        List<String> products = new java.util.ArrayList<>();
        for (String item : note.substring(" makes: ".length()).split(" \\| ")) products.add(item.split(" ", 2)[0]);
        Assert.assertEquals(products, List.of("C", "W", "U"), note);
        for (String m : products) {
            board("Adarkar Wastes", "Plains");
            Card w = on("Adarkar Wastes", 0);
            SpellAbility ring = spell(m.equals("C") ? "Sol Ring" : m.equals("W") ? "Savannah Lions" : "Delver of Secrets");
            int d = dropped();
            ctrl.sayPayWith(ring, List.of(pw(w, m)));
            Assert.assertTrue(pay(ring), m + " did not pay");
            Assert.assertTrue(w.isTapped(), "the Wastes did not pay with " + m);
            Assert.assertEquals(dropped() - d, 0, m + " was dropped");
            Assert.assertEquals(me.getLife(), m.equals("C") ? 20 : 19, m + " used the wrong ability");
        }
    }

    /** (c) Two Llanowar Elves are alike by name; the one the seat names taps, the other stays up. */
    @Test
    public void theNamedOneOfTwoSameNamedCreaturesTaps() {
        board("Llanowar Elves", "Llanowar Elves");
        Card first = on("Llanowar Elves", 0), second = on("Llanowar Elves", 1);
        SpellAbility elf = spell("Llanowar Elves");
        ctrl.sayPayWith(elf, List.of(pw(second, "G")));
        Assert.assertTrue(pay(elf), "{G} was not paid");
        Assert.assertTrue(second.isTapped(), "the named Elves did not tap");
        Assert.assertFalse(first.isTapped(), "the other Elves tapped");
    }

    /** (d) A named source that cannot make the colour needed is dropped, logged and counted; the engine's payment
     *  still casts the spell, and a row says it paid (auto). */
    @Test
    public void aSourceThatCannotPayIsDroppedAndTheEnginePays() {
        board("Forest", "Plains");
        Card forest = on("Forest", 0), plains = on("Plains", 0);
        SpellAbility lions = spell("Savannah Lions");
        int u = used(), d = dropped(), autos = ctrl.autoPicksCount();
        ctrl.sayPayWith(lions, List.of(pw(forest, null)));
        Assert.assertTrue(pay(lions), "the spell was not cast by the automatic payment");
        Assert.assertTrue(plains.isTapped());
        Assert.assertFalse(forest.isTapped(), "the Forest was tapped though its mana pays nothing of {W}");
        Assert.assertEquals(dropped() - d, 1);
        Assert.assertEquals(used() - u, 0);
        Assert.assertEquals(ctrl.autoPicksCount() - autos, 1, "no auto row for the dropped entry");
    }

    /** Sources beyond what the cost needs are not tapped. */
    @Test
    public void noMoreIsTappedThanTheCostNeeds() {
        board("Plains", "Plains");
        Card p0 = on("Plains", 0), p1 = on("Plains", 1);
        SpellAbility lions = spell("Savannah Lions");
        int u = used();
        ctrl.sayPayWith(lions, List.of(pw(p1, null), pw(p0, null)));
        Assert.assertTrue(pay(lions));
        Assert.assertTrue(p1.isTapped());
        Assert.assertFalse(p0.isTapped(), "a second Plains was tapped for a {W}");
        Assert.assertEquals(used() - u, 1);
    }

    /** A cast that fails altogether leaves the named lands untapped and the pool as before. */
    @Test
    public void aFailedCastLeavesTheNamedSourcesAsTheyWere() {
        board("Plains", "Forest");
        Card plains = on("Plains", 0), forest = on("Forest", 0);
        SpellAbility sa = spell("Serra Angel");   // {3}{W}{W}: two lands cannot pay it
        ctrl.sayPayWith(sa, List.of(pw(plains, null)));
        boolean[] paid = new boolean[1];
        String log = LineFindingProbeTest.logOf(() -> paid[0] = pay(sa));
        Assert.assertFalse(paid[0], "five mana from two lands");
        Assert.assertTrue(log.contains("[ROUTER] pay_with: tapped"), "pay_with never tapped the Plains:\n" + log);
        Assert.assertFalse(plains.isTapped(), "the named Plains stayed tapped after the failed cast");
        Assert.assertFalse(forest.isTapped());
        Assert.assertEquals(me.getManaPool().totalMana(), 0, "mana was left in the pool");
    }

    /** Review B3: mana floating before the play is in the pool, as it was, after a failed cast. */
    @Test
    public void aFailedCastLeavesTheFloatingManaAsItWas() {
        board("Plains", "Forest", "Plains");
        Card plains = on("Plains", 0), spent = on("Plains", 1);
        spent.setTapped(true);   // it made the floating {W}
        me.getManaPool().addManaNoEvent(new forge.game.mana.Mana(forge.card.MagicColor.WHITE, spent, null, me));
        SpellAbility sa = spell("Serra Angel");   // {3}{W}{W}: two lands and a floating {W} cannot pay it
        ctrl.sayPayWith(sa, List.of(pw(plains, null)));
        boolean[] paid = new boolean[1];
        String log = LineFindingProbeTest.logOf(() -> paid[0] = pay(sa));
        Assert.assertFalse(paid[0], "five mana from three");
        Assert.assertTrue(log.contains("[ROUTER] pay_with: tapped"), "pay_with never tapped the Plains:\n" + log);
        // The Forest is the engine's own payment, which the caller's rollback undoes in a real cast (this test calls
        // payManaCost directly); what pay_with owes is the named Plains and the floating {W}.
        Assert.assertFalse(plains.isTapped(), "the named Plains stayed tapped:\n" + log);
        Assert.assertEquals(me.getManaPool().getAmountOfColor(forge.card.MagicColor.WHITE), 1, "the floating {W} changed");
    }

    /** Review B2: a source whose own cost cannot be undone (a painland's damage) is not refused, and the field's
     *  description says that cost stands if the play then fails. */
    @Test
    public void theDescriptionSaysASourcesOwnCostStands() {
        String defs = new AnswerTool.Ask(AnswerTool.Spec.one(2), false).definitions().toString();
        Assert.assertTrue(defs.contains("paid even if the play then fails"), defs);
    }

    /** Review B1: the mana is paid, then the Phyrexian life can no longer be paid (Horizon Canopy's own life cost
     *  took the seat from 2 to 1, short of the 2 life; at 2 left it would be payable, CR 119.4): the mana goes back
     *  and the Plains pay_with tapped is untapped again. */
    @Test
    public void aFailedLifePaymentUndoesTheNamedSources() {
        board("Plains", "Horizon Canopy");
        Card plains = on("Plains", 0);
        me.setLife(2, null);
        SpellAbility sa = spell("Porcelain Legionnaire");   // {2}{W/P}: {2} by mana, the {W/P} by 2 life
        ctrl.sayPayWith(sa, List.of(pw(plains, null)));
        boolean[] paid = new boolean[1];
        String log = LineFindingProbeTest.logOf(() -> paid[0] = pay(sa));
        Assert.assertFalse(paid[0], "paid:\n" + log);
        Assert.assertTrue(log.contains("can no longer be paid"), "not the life-check branch:\n" + log);
        Assert.assertTrue(log.contains("[ROUTER] pay_with: tapped"), "pay_with never tapped the Plains:\n" + log);
        Assert.assertFalse(plains.isTapped(), "the named Plains stayed tapped after the failed life payment");
    }

    /** (e) While pricing, `pay_with` is ignored and kept for the real play; a test payment taps nothing. */
    @Test
    public void pricingIgnoresPayWith() throws Exception {
        board("Adarkar Wastes", "Plains");
        Card wastes = on("Adarkar Wastes", 0), plains = on("Plains", 0);
        SpellAbility lions = spell("Savannah Lions");
        ctrl.sayPayWith(lions, List.of(pw(plains, null)));
        Assert.assertTrue(forge.ai.ComputerUtilMana.canPayManaCost(lions, me, 0, false));
        Assert.assertFalse(plains.isTapped() || wastes.isTapped(), "a test payment tapped a source");
        java.lang.reflect.Field f = PlayerControllerLLM.class.getDeclaredField("PRICING_FOR_SNAPSHOT");
        f.setAccessible(true);
        int u = used(), d = dropped();
        f.setBoolean(null, true);
        try {
            pay(lions);
        } finally { f.setBoolean(null, false); }
        Assert.assertEquals(used() - u, 0, "pay_with was carried out while pricing");
        Assert.assertEquals(dropped() - d, 0);
        // The real payment still has it.
        wastes.setTapped(false);
        plains.setTapped(false);
        me.getManaPool().clearPool(false);
        Assert.assertTrue(pay(lions));
        Assert.assertEquals(used() - u, 1, "the real payment lost the seat's pay_with");
        Assert.assertTrue(plains.isTapped() && !wastes.isTapped());
    }
}
