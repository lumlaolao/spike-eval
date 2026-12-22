package forge.spike;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import forge.card.ColorSet;
import forge.card.ICardFace;
import forge.card.MagicColor;
import forge.game.Game;
import forge.game.GameEntity;
import forge.game.GameLogEntry;
import forge.game.GameLogEntryType;
import forge.game.card.Card;
import forge.game.card.CardCollection;
import forge.game.card.CardCollectionView;
import forge.game.combat.Combat;
import forge.game.combat.CombatUtil;
import forge.game.phase.PhaseType;
import forge.game.player.Player;
import forge.game.player.PlayerActionConfirmMode;
import forge.game.player.PlayerController.BinaryChoiceType;
import forge.game.spellability.AbilitySub;
import forge.game.spellability.OptionalCostValue;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;
import forge.model.FModel;
import forge.util.collect.FCollection;

import org.testng.Assert;
import org.testng.ITestResult;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.AfterClass;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import static forge.spike.LineFindingProbeTest.Recorder;
import static forge.spike.LineFindingProbeTest.bareGame;
import static forge.spike.LineFindingProbeTest.card;
import static forge.spike.LineFindingProbeTest.seat;

/**
 * Golden checks beyond one scenario (docs/STANDARDS.md section 8): every decision type the seat owns
 * is driven through the LIVE controller by at least one test here, the model's answer is asserted to
 * be the one used, and the ask contract (AskContract) runs on every prompt asked. The last test fails
 * when a type the seat can ask has no test, or a test asks a type this list does not know.
 */
public class GoldenChecksTest {
    /** Every decision type the seat asks the model (docs/harness/GOLDEN-CHECKS.md). */
    static final Set<String> OWNED = new TreeSet<>(Arrays.asList(
            "play", "target", "targets", "mana-sources", "phyrexian", "modes", "number", "number-value",
            "ability-to-play", "play-from-effect", "mulligan", "mulligan-bottom", "starting-player",
            "attackers", "attack-target", "blockers", "damage-assign", "damage-order", "vote", "entity", "zone-change",
            "discard", "cleanup-discard", "delve", "sacrifice", "cards-for-effect", "prevent-effect",
            "optional-costs", "trigger-order", "reveal", "scry", "surveil", "order", "confirm",
            "confirm-trigger", "confirm-payment", "confirm-replacement", "binary", "color",
            "color-colorless", "some-type", "protection", "card-name",
            // 2026-10-15: choices Forge's AI made outright until then (work plan priority 0, A).
            "pile", "opening-hand", "colors", "counter-type", "destroy", "keyword", "spell-for-effect", "clash",
            "confirm-static", "card-face", "keyword-cost", "cost-reduction", "discard-unless", "convoke", "new-targets",
            "harmonize", "attack-bands", "exert", "enlist", "splice", "flip", "shield", "roll-ignore", "roll-reroll",
            "roll-modify", "roll-swap", "sticker", "crank", "sprocket", "sector", "starting-hand", "assist", "assist-pay",
            // 2026-10-17: asked since floating mana is on the menu; no golden check named it until delve met a pool.
            "mana-from-pool",
            // 2026-10-20 (epoch 66): an attack the engine refused, recorded as answered and overruled.
            "attackers-refused"));

    /** Types a model answered in this class (tier smart or fast), across every test. */
    static final Set<String> ANSWERED = Collections.synchronizedSet(new TreeSet<>());

    private final List<String> asked = Collections.synchronizedList(new ArrayList<>());
    /** The source every ask of the current test must name with its rules text, when it has one. */
    private String sourceName, sourceText;

    @BeforeClass
    public void quickRetries() { QuickRetries.on(); }

    @AfterClass(alwaysRun = true)
    public void realRetries() { QuickRetries.off(); }

    @BeforeClass
    public void init() { new LineFindingProbeTest().initializeModel(); }

    @BeforeMethod
    public void faithful() {
        PlayerControllerLLM.TEST_PROFILE_OVERRIDE = ContextProfile.V4_FAITHFUL;
        asked.clear();
        sourceName = null; sourceText = null;
        PlayerControllerLLM.TEST_ASK_TAP = asked::add;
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
        if (sourceName != null) AskContract.namesSource(result.getName(), asked, sourceName, sourceText);
    }

    // ------------------------------------------------------------------ helpers

    /** A scripted model: the first rule whose needle the prompt contains answers; else {@code dflt}. */
    static class Script extends Recorder {
        private final Map<String, Function<String, String>> rules = new LinkedHashMap<>();
        private final String dflt;
        Script(String dflt) { super(dflt); this.dflt = dflt; }
        Script on(String needle, Function<String, String> reply) { rules.put(needle, reply); return this; }
        @Override public String ask(String prompt) {
            prompts.add(prompt);
            String decision = prompt.substring(Math.max(0, prompt.lastIndexOf("DECISION:")));
            for (Map.Entry<String, Function<String, String>> r : rules.entrySet())
                if (decision.contains(r.getKey())) return r.getValue().apply(prompt);
            return dflt;
        }
    }

    /** The menu number of the option whose label starts with {@code label}. */
    static int opt(String prompt, String label) {
        String decision = prompt.substring(Math.max(0, prompt.lastIndexOf("DECISION:")));
        Matcher m = Pattern.compile("(?m)^\\s*(\\d+)\\) " + Pattern.quote(label)).matcher(decision);
        Assert.assertTrue(m.find(), "no option " + label + ": " + decision);
        return Integer.parseInt(m.group(1));
    }

    /** Hands {@code sa} to the seat's play path and asserts it was made: read from playsNotMade(), never from the
     *  path's return (docs/STANDARDS.md section 5). */
    static void playMade(PlayerControllerLLM ctrl, SpellAbility sa, String what) {
        int notMade = ctrl.playsNotMade();
        ctrl.playChosenSpellAbility(sa);
        Assert.assertEquals(ctrl.playsNotMade(), notMade, what + " was not made");
    }

    static Function<String, String> choice(String label) { return p -> "CHOICE: " + opt(p, label); }

    static Function<String, String> picks(String... labels) {
        return p -> {
            StringBuilder b = new StringBuilder("PICKS: ");
            for (int i = 0; i < labels.length; i++) b.append(i == 0 ? "" : ",").append(opt(p, labels[i]));
            return b.toString();
        };
    }

    private void source(Card c) { sourceName = c.getName(); sourceText = c.getOracleText(); }

    private static SpellAbility spell(Card c, Player me) {
        SpellAbility sa = c.getFirstSpellAbility();
        sa.setActivatingPlayer(me);
        return sa;
    }

    // ------------------------------------------------------------------ the play loop

    /** The engine patch (docs/harness/ENGINE-PATCHES.md): Forge's AI payment fixed the colour Lotus Petal makes for
     *  a generic shard (the first of WUBRG) before the colour question, so the seat was offered one colour. Now
     *  it is offered all five, and the mana it names is the mana spent. */
    @Test
    public void theColourAnAnyColourSourceMakesForGenericIsTheSeats() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        card("Birds of Paradise", me, ZoneType.Battlefield);   // any colour, as Lotus Petal
        card("Sol Ring", me, ZoneType.Hand);
        Script model = new Script("CHOICE: 1")
                .on("You have priority", choice("CAST Sol Ring"))
                .on("Choose a color", choice("black"));
        PlayerControllerLLM ctrl = seat(g, model, model);
        List<SpellAbility> r = ctrl.chooseSpellAbilityToPlay();
        Assert.assertNotNull(r, "the seat cast Sol Ring");
        ctrl.playChosenSpellAbility(r.get(0));
        String ask = PromptFidelityTest.promptWith(model, "Choose a color");
        Assert.assertTrue(ask.contains("you are paying {1} for Sol Ring"), "the ask says what the colour pays for:\n" + ask);
        for (String c : new String[] {"white", "blue", "black", "red", "green"})
            Assert.assertTrue(ask.contains(") " + c), "the colour ask offers " + c + ":\n" + ask);
        boolean black = false;
        for (forge.game.mana.Mana m : r.get(0).getPayingMana()) black |= (m.getColor() & forge.card.MagicColor.BLACK) != 0;
        Assert.assertTrue(black, "the mana spent is the colour the seat named: " + r.get(0).getPayingMana());
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0);
    }

    /** frontier5, GLM 5.3 on hard-elf2 (2026-10-26): a play decision lost to its fixed PASS then looked for a
     *  `YIELD:` in the reply's text, which a tool ask never reads (`[TEXT-PARSE] refused`, textParses=2 on the
     *  game). A lost play passes and reads nothing. */
    @Test
    public void aLostPlayDecisionPassesAndReadsNoText() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        card("Forest", me, ZoneType.Battlefield);
        card("Llanowar Elves", me, ZoneType.Hand);
        Script model = new Script("CHOICE: 99");   // never a legal option: the decision is lost
        PlayerControllerLLM ctrl = seat(g, model, model);
        String log = LineFindingProbeTest.logOf(() -> Assert.assertNull(ctrl.chooseSpellAbilityToPlay(), "a lost play passes"));
        Assert.assertTrue(log.contains("play: no usable CHOICE in the reply -> PASS (unparsed)"), log);
        Assert.assertFalse(log.contains("[TEXT-PARSE]"), log);
        Assert.assertEquals(ctrl.textParsesOnToolAsks, 0);
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0);
    }

    /** Rules pilot RP_017 (2026-10-18): at 1 life with City of Brass, Angel's Grace was never offered. Forge AI's
     *  mana sorter skips a source whose tap damage would be lethal; tapping it is legal (owner: a legal action is
     *  never hidden), and here the Grace resolves before City's trigger. */
    @Test
    public void aSourceWhoseTapDamageIsLethalStillPaysForTheSeat() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        me.setLife(1, null);
        card("City of Brass", me, ZoneType.Battlefield);
        card("Angel's Grace", me, ZoneType.Hand);
        Script model = new Script("CHOICE: 1");
        PlayerControllerLLM ctrl = seat(g, model, model);
        ctrl.chooseSpellAbilityToPlay();
        String ask = PromptFidelityTest.promptWith(model, "You have priority");
        Assert.assertTrue(ask.contains("CAST Angel's Grace"), "Angel's Grace is on the menu:\n" + ask);
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0);
    }

    /** g33 turn 2 (2026-10-28): Forge's AI spends Black Lotus only on a spell of mana value 4 or more (its BlackLotus
     *  logic), a taste and not a rule. With Black Lotus the only source, Time Walk (1U) is on the seat's menu and is
     *  paid with it. */
    @Test
    public void blackLotusPaysForACheapSpellForTheSeat() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        card("Black Lotus", me, ZoneType.Battlefield);
        card("Time Walk", me, ZoneType.Hand);
        Script model = new Script("CHOICE: 1")
                .on("You have priority", choice("CAST Time Walk"))
                .on("Choose a color", choice("blue"));
        PlayerControllerLLM ctrl = seat(g, model, model);
        List<SpellAbility> r = ctrl.chooseSpellAbilityToPlay();
        String ask = PromptFidelityTest.promptWith(model, "You have priority");
        Assert.assertTrue(ask.contains("CAST Time Walk"), "Time Walk is on the menu:\n" + ask);
        Assert.assertNotNull(r, "the seat cast Time Walk");
        ctrl.playChosenSpellAbility(r.get(0));
        Assert.assertEquals(g.getStack().size(), 1, "Time Walk is on the stack");
        Assert.assertTrue(me.getCardsIn(ZoneType.Graveyard).stream().anyMatch(c -> c.getName().equals("Black Lotus")),
                "Black Lotus paid for it: " + me.getCardsIn(ZoneType.Graveyard));
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0);
    }

    /** #432 (sibling of #334): Forge's AI never taps the creature a pump instant targets for mana ("do not activate
     *  pump instants/sorceries targeting creatures by tapping targeted creatures for mana", Servant of the Conduit),
     *  a taste behind `getController().isAI()`, which is true for the seat. Tapping the target is legal: Giant Growth
     *  on the only creature, which is also the only mana source, is cast and paid with it. */
    @Test
    public void aPumpSpellMayTapItsTargetForManaForTheSeat() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card elves = card("Llanowar Elves", me, ZoneType.Battlefield);
        elves.setSickness(false);
        card("Giant Growth", me, ZoneType.Hand);
        Script model = new Script("CHOICE: 1")
                .on("You have priority", choice("CAST Giant Growth"));
        PlayerControllerLLM ctrl = seat(g, model, model);
        List<SpellAbility> r = ctrl.chooseSpellAbilityToPlay();
        String ask = PromptFidelityTest.promptWith(model, "You have priority");
        Assert.assertTrue(ask.contains("CAST Giant Growth"), "Giant Growth is on the menu:\n" + ask);
        Assert.assertNotNull(r, "the seat cast Giant Growth");
        ctrl.playChosenSpellAbility(r.get(0));
        Assert.assertEquals(g.getStack().size(), 1, "Giant Growth is on the stack");
        Assert.assertTrue(elves.isTapped(), "the targeted Elves paid for it");
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0);
    }

    /** #432: Basalt Monolith's "{3}: Untap" carries `AIManaPref$ NotSameCard`, so Forge's mana chooser never pays it
     *  with a card of the same name. With the Monolith the only source, tapping it for {C}{C}{C} to untap itself is
     *  legal and is on the seat's menu. */
    @Test
    public void aMonolithMayPayToUntapItselfForTheSeat() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        card("Basalt Monolith", me, ZoneType.Battlefield);
        card("Forest", me, ZoneType.Hand);   // a land drop on the menu, so the seat is asked
        Script model = new Script("CHOICE: 1");
        seat(g, model, model).chooseSpellAbilityToPlay();
        String ask = PromptFidelityTest.promptWith(model, "You have priority");
        Assert.assertTrue(ask.contains("Untap this artifact"), "the untap ability is on the menu:\n" + ask);
    }

    /** #432: Forge's AI does not tap a manland to animate another once one was animated this turn (its memory,
     *  ANIMATED_THIS_TURN, which only its own animate logic writes). For the seat the memory is not a rule: with the
     *  first Factory marked, the second, tapped, is still animated with the first's mana, and so is the first itself. */
    @Test
    public void aManlandAnimatedThisTurnMayStillPayForAnAnimateForTheSeat() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card first = card("Mishra's Factory", me, ZoneType.Battlefield);
        Card second = card("Mishra's Factory", me, ZoneType.Battlefield);
        second.setTapped(true);
        card("Forest", me, ZoneType.Hand);   // a land drop on the menu, so the seat is asked
        Script model = new Script("CHOICE: 1");
        PlayerControllerLLM ctrl = seat(g, model, model);
        forge.ai.AiCardMemory.rememberCard(me, first, forge.ai.AiCardMemory.MemorySet.ANIMATED_THIS_TURN);
        ctrl.chooseSpellAbilityToPlay();
        String ask = PromptFidelityTest.promptWith(model, "You have priority");
        int animates = ask.split("Assembly-Worker", -1).length - 1;
        Assert.assertTrue(animates >= 2, "both Factories can be animated (" + animates + " animate lines):\n" + ask);
    }

    /** #432: 19 cards carry `ManaNeededToAvoidNegativeEffect` (Court Hussar: "sacrifice it unless {W} was spent"), and
     *  Forge's AI turns one generic of the cost into that colour, so without a white source the cast is "unpayable".
     *  Casting Court Hussar with three Islands is legal; the seat just loses it again (and the look at three). */
    @Test
    public void aCostIsNotReshapedToAvoidAnEffectForTheSeat() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        for (int i = 0; i < 3; i++) card("Island", me, ZoneType.Battlefield);
        card("Court Hussar", me, ZoneType.Hand);
        Script model = new Script("CHOICE: 1")
                .on("You have priority", choice("CAST Court Hussar"));
        PlayerControllerLLM ctrl = seat(g, model, model);
        List<SpellAbility> r = ctrl.chooseSpellAbilityToPlay();
        String ask = PromptFidelityTest.promptWith(model, "You have priority");
        Assert.assertTrue(ask.contains("CAST Court Hussar"), "Court Hussar is on the menu:\n" + ask);
        Assert.assertNotNull(r, "the seat cast Court Hussar");
        ctrl.playChosenSpellAbility(r.get(0));
        Assert.assertEquals(g.getStack().size(), 1, "Court Hussar is on the stack");
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0);
    }

    /** #432: Gut Shot's {R/P} carries `AIPhyrexianPayment$ OnFatalDamage.1`, a hint for Forge's AI that the menu check
     *  already hides; the cast itself must not meet it either: with no red source, 2 life pays. A guard, not a lift test:
     *  the seat's own `phyrexianByLife` pays the life first, so it is green without the lift (the copy test is red). */
    @Test
    public void aPhyrexianHintDoesNotStopTheSeatPayingLifeForTheCast() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        card("Gut Shot", me, ZoneType.Hand);
        Script model = new Script("CHOICE: 1")
                .on("You have priority", choice("CAST Gut Shot"));
        PlayerControllerLLM ctrl = seat(g, model, model);
        List<SpellAbility> r = ctrl.chooseSpellAbilityToPlay();
        String ask = PromptFidelityTest.promptWith(model, "You have priority");
        Assert.assertTrue(ask.contains("CAST Gut Shot"), "Gut Shot is on the menu:\n" + ask);
        Assert.assertNotNull(r, "the seat cast Gut Shot");
        ctrl.playChosenSpellAbility(r.get(0));
        Assert.assertEquals(g.getStack().size(), 1, "Gut Shot is on the stack");
        Assert.assertEquals(me.getLife(), 18, "2 life paid the {R/P}");
    }

    /** #432: the reshape toward a drawback-avoiding colour is steering, kept while payable: Court Hussar ({2}{U}) with
     *  a Plains and three Islands is paid with the Plains (Forge's AI turns one generic into {W}); a seat that skips the
     *  reshape taps any three of the four, and the sort leaves the Plains out. */
    @Test
    public void aCostIsReshapedToAvoidAnEffectWhenItCanBePaidForTheSeat() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card plains = card("Plains", me, ZoneType.Battlefield);
        for (int i = 0; i < 3; i++) card("Island", me, ZoneType.Battlefield);
        card("Court Hussar", me, ZoneType.Hand);
        Script model = new Script("CHOICE: 1")
                .on("You have priority", choice("CAST Court Hussar"));
        PlayerControllerLLM ctrl = seat(g, model, model);
        List<SpellAbility> r = ctrl.chooseSpellAbilityToPlay();
        Assert.assertNotNull(r, "the seat cast Court Hussar");
        ctrl.playChosenSpellAbility(r.get(0));
        Assert.assertEquals(g.getStack().size(), 1, "Court Hussar is on the stack");
        Assert.assertTrue(plains.isTapped(), "the Plains paid, for the {W} that keeps Court Hussar");
    }

    /** pr-review of cfde3e5: the seat's test payment of the reshaped cost reached the pool chooser with {R}{G} floating
     *  and asked the model (a model ask while pricing), and the real payment asked again. One choice, one ask. */
    @Test
    public void theReshapeTestNeverAsksThePoolChoiceTwiceForTheSeat() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card mountain = card("Mountain", me, ZoneType.Battlefield), forest = card("Forest", me, ZoneType.Battlefield);
        me.getManaPool().addManaNoEvent(new forge.game.mana.Mana(forge.card.MagicColor.RED, mountain, null, me));
        me.getManaPool().addManaNoEvent(new forge.game.mana.Mana(forge.card.MagicColor.GREEN, forest, null, me));
        mountain.setTapped(true);
        forest.setTapped(true);
        card("Plains", me, ZoneType.Battlefield);
        for (int i = 0; i < 3; i++) card("Island", me, ZoneType.Battlefield);
        card("Court Hussar", me, ZoneType.Hand);
        Script model = new Script("CHOICE: 1")
                .on("You have priority", choice("CAST Court Hussar"));
        PlayerControllerLLM ctrl = seat(g, model, model);
        List<SpellAbility> r = ctrl.chooseSpellAbilityToPlay();
        Assert.assertNotNull(r, "the seat cast Court Hussar");
        ctrl.playChosenSpellAbility(r.get(0));
        Assert.assertEquals(g.getStack().size(), 1, "Court Hussar is on the stack");
        long asks = model.prompts.stream().filter(q -> q.contains("MANA POOL")).count();
        Assert.assertTrue(asks <= 1, "the pool choice was asked " + asks + " times for one payment");
    }

    /** #432: the payment loop drops a "sacrifice this" mana source from the plan when the spell targets it ("not a
     *  good idea to sac a card that you're targeting"), a taste. Disenchant on a Lotus Petal, paid with the Petal and
     *  a Plains, is legal (the spell fizzles). */
    @Test
    public void aSpellMayBePaidBySacrificingItsOwnTargetForTheSeat() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        card("Plains", me, ZoneType.Battlefield);
        Card petal = card("Lotus Petal", me, ZoneType.Battlefield);
        card("Disenchant", me, ZoneType.Hand);
        Script model = new Script("CHOICE: 1")
                .on("You have priority", choice("CAST Disenchant"));
        PlayerControllerLLM ctrl = seat(g, model, model);
        List<SpellAbility> r = ctrl.chooseSpellAbilityToPlay();
        String ask = PromptFidelityTest.promptWith(model, "You have priority");
        Assert.assertTrue(ask.contains("CAST Disenchant"), "Disenchant is on the menu:\n" + ask);
        Assert.assertNotNull(r, "the seat cast Disenchant");
        ctrl.playChosenSpellAbility(r.get(0));
        Assert.assertEquals(g.getStack().size(), 1, "Disenchant is on the stack");
        Assert.assertTrue(petal.isInZone(ZoneType.Graveyard), "the Petal was sacrificed for it");
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0);
    }

    /** pr-review of PR #268 (2026-10-19): the patch above lifted Forge's exclusion outright, so at 1 life with City of
     *  Brass and Llanowar Elves the engine's payment plan tapped City (any-colour lands sort before creatures) and
     *  the seat died paying {1}. A lethal source pays last for a harness seat: still there, never first. */
    @Test
    public void aSourceWhoseTapDamageIsLethalPaysLast() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        me.setLife(1, null);
        Card city = card("City of Brass", me, ZoneType.Battlefield);
        Card elves = card("Llanowar Elves", me, ZoneType.Battlefield);
        elves.setSickness(false);
        seat(g, new Script("CHOICE: 1"), new Script("CHOICE: 1"));
        forge.game.card.CardCollection order = forge.ai.ComputerUtilMana.getAvailableManaSources(me, true);
        Assert.assertTrue(order.contains(city), "City of Brass still pays: " + order);
        Assert.assertTrue(order.indexOf(elves) >= 0 && order.indexOf(elves) < order.indexOf(city),
                "the lethal source pays after the safe one: " + order);
    }

    /** #269: a lethal source shared Forge's "use last" list with sources whose cost sacrifices another permanent, which
     *  is sorted by creature value, so between two non-creatures the order was arbitrary: City of Brass at 1 life could
     *  pay before Ashnod's Altar. A lethal source pays after every other source, unpreferred ones included. */
    @Test
    public void aLethalSourcePaysAfterAnUnpreferredOne() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        me.setLife(1, null);
        Card city = card("City of Brass", me, ZoneType.Battlefield);   // first, so insertion order cannot hide it
        Card altar = card("Ashnod's Altar", me, ZoneType.Battlefield);
        card("Grizzly Bears", me, ZoneType.Battlefield);
        seat(g, new Script("CHOICE: 1"), new Script("CHOICE: 1"));
        forge.game.card.CardCollection order = forge.ai.ComputerUtilMana.getAvailableManaSources(me, true);
        Assert.assertTrue(order.contains(city) && order.contains(altar), "both pay: " + order);
        Assert.assertTrue(order.indexOf(altar) < order.indexOf(city), "the lethal source pays last: " + order);
    }

    /** Rules pilot RP_006 (2026-10-18): Finale of Promise ("up to one target instant card and/or up to one target
     *  sorcery card") was never offered with nothing in the graveyard: the menu demanded at least one target. A spell
     *  whose targets are all "up to" is cast with none. */
    @Test
    public void aSpellWithOnlyUpToTargetsIsOfferedWithNoTarget() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        card("Mountain", me, ZoneType.Battlefield);
        card("Mountain", me, ZoneType.Battlefield);
        card("Finale of Promise", me, ZoneType.Hand);
        Script model = new Script("CHOICE: 1");
        PlayerControllerLLM ctrl = seat(g, model, model);
        ctrl.chooseSpellAbilityToPlay();
        String ask = PromptFidelityTest.promptWith(model, "You have priority");
        Assert.assertTrue(ask.contains("CAST Finale of Promise"), "Finale of Promise is on the menu:\n" + ask);
    }

    /** runs/c3/ant-storm-default T7 (2026-10-16): {B:3} floating and two Lotus Petals, Ad Nauseam (3BB) offered as
     *  castable and chosen; the seat named a colour for one Petal, then "Didn't find what to pay for {1}" and nothing
     *  was cast. Two any-colour sources paying generic shards must both pay. */
    @Test
    public void twoAnyColourSourcesBothPayTheGenericPart() {
        for (boolean floating : new boolean[] {true, false}) {
            Game g = bareGame(PhaseType.MAIN1);
            Player me = g.getPlayers().get(0);
            Card petal1 = card("Lotus Petal", me, ZoneType.Battlefield);
            Card petal2 = card("Lotus Petal", me, ZoneType.Battlefield);
            if (floating) {
                Card src = card("Swamp", me, ZoneType.Battlefield);
                for (int i = 0; i < 3; i++) me.getManaPool().addManaNoEvent(new forge.game.mana.Mana(forge.card.MagicColor.BLACK, src, null, me));
                src.setTapped(true);
            } else {
                for (int i = 0; i < 3; i++) card("Swamp", me, ZoneType.Battlefield);
            }
            Card adn = card("Ad Nauseam", me, ZoneType.Hand);
            Script model = new Script("CHOICE: 1")
                    .on("You have priority", choice("CAST Ad Nauseam"))
                    .on("Choose a color", choice("black"))
                    .on("MANA:", p -> "PICKS: NONE");
            PlayerControllerLLM ctrl = seat(g, model, model);
            List<SpellAbility> r = ctrl.chooseSpellAbilityToPlay();
            Assert.assertNotNull(r, "Ad Nauseam is offered and chosen (floating=" + floating + ")");
            ctrl.playChosenSpellAbility(r.get(0));
            Assert.assertTrue(petal1.isInZone(ZoneType.Graveyard) || !petal1.isInZone(ZoneType.Battlefield), "Petal 1 paid (floating=" + floating + ")");
            Assert.assertTrue(petal2.isInZone(ZoneType.Graveyard) || !petal2.isInZone(ZoneType.Battlefield), "Petal 2 paid (floating=" + floating + ")");
            Assert.assertTrue(adn.isInZone(ZoneType.Stack), "Ad Nauseam is on the stack (floating=" + floating + "), petals: "
                    + petal1.getZone() + " " + petal2.getZone());
        }
    }

    /** runs/c3/ant-storm-default T7, as it was played: Dark Ritual, Lotus Petal, then Ad Nauseam for {B:3} and both Petals.
     *  Asked mid-payment which colour the first Petal makes (the engine patch), the seat's prompt test-paid Tendrils
     *  for its "(castable)" tag; that test payment cleared and refilled the AI memory the real payment was using
     *  (PAYS_TAP_COST), the second Petal read as already used, and Ad Nauseam's last {1} went unpaid. Tendrils in hand
     *  is what makes the prompt test-pay something. */
    @Test
    public void ritualThenPetalThenAdNauseamIsPaid() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        card("Swamp", me, ZoneType.Battlefield);
        card("Lotus Petal", me, ZoneType.Battlefield);
        card("Dark Ritual", me, ZoneType.Hand);
        card("Lotus Petal", me, ZoneType.Hand);
        card("Tendrils of Agony", me, ZoneType.Hand);
        Card adn = card("Ad Nauseam", me, ZoneType.Hand);
        String[] next = {"CAST Dark Ritual"};
        Script model = new Script("CHOICE: 1")
                .on("You have priority", p -> choice(next[0]).apply(p))
                .on("Choose a color", choice("black"))
                .on("MANA:", picks("Lotus Petal"));
        PlayerControllerLLM ctrl = seat(g, model, model);
        for (String play : new String[] {"CAST Dark Ritual", "CAST Lotus Petal", "CAST Ad Nauseam"}) {
            next[0] = play;
            List<SpellAbility> r = ctrl.chooseSpellAbilityToPlay();
            Assert.assertNotNull(r, play + " offered");
            ctrl.playChosenSpellAbility(r.get(0));
            if (!play.endsWith("Ad Nauseam")) { while (!g.getStack().isEmpty()) g.getStack().resolveStack(); }
        }
        Assert.assertTrue(adn.isInZone(ZoneType.Stack), "Ad Nauseam is on the stack");
        Assert.assertEquals(me.getCardsIn(ZoneType.Graveyard).stream().filter(c -> c.getName().equals("Lotus Petal")).count(), 2L,
                "both Petals paid for Ad Nauseam (3 floating + 2 Petals = 5)");
        Assert.assertTrue(model.prompts.stream().anyMatch(q -> q.contains("Choose a color") && q.contains("Ad Nauseam")),
                "the colour was asked in the middle of the payment");
    }

    /** A Disturb cast of an Aura back face plays out (#366): the seat casts Lantern Bearer from its graveyard by Disturb,
     *  picks Grizzly Bears as the creature Lanterns' Lift enchants, and the Aura resolves attached to it. */
    @Test
    public void aDisturbAuraIsCastOntoTheChosenCreature() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        for (int i = 0; i < 3; i++) card("Island", me, ZoneType.Battlefield);
        Card bears = card("Grizzly Bears", me, ZoneType.Battlefield);
        card("Lantern Bearer", me, ZoneType.Graveyard);
        Script model = new Script("CHOICE: 1")
                .on("You have priority", choiceWith("Disturb"))
                .on("MANA:", p -> "PICKS: NONE")
                .on("DECISION:", choiceWith("Grizzly Bears"));
        PlayerControllerLLM ctrl = seat(g, model, model);
        List<SpellAbility> r = ctrl.chooseSpellAbilityToPlay();
        Assert.assertNotNull(r, "the Disturb cast is offered");
        ctrl.playChosenSpellAbility(r.get(0));
        while (!g.getStack().isEmpty()) g.getStack().resolveStack();
        Card lift = me.getCardsIn(ZoneType.Battlefield).stream().filter(c -> c.getName().equals("Lanterns' Lift"))
                .findFirst().orElse(null);
        Assert.assertNotNull(lift, "Lanterns' Lift is on the battlefield: " + me.getCardsIn(ZoneType.Battlefield));
        Assert.assertEquals(lift.getAttachedTo(), bears, "it enchants the creature the seat chose");
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0, "Forge's AI decided nothing");
    }

    /** Doomsday's own decisions (owner, 2026-10-16: combo lines must play out). The five cards and their order are the
     *  combo; in the C3 games Doomsday never resolved for the seat, so this was never seen. The seat picks the five from
     *  library and graveyard, then stacks them; the library is exactly that pile, and Forge's AI decides nothing. */
    @Test
    public void doomsdaysPileAndItsOrderAreTheSeats() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        for (int i = 0; i < 3; i++) card("Swamp", me, ZoneType.Battlefield);
        Card dd = card("Doomsday", me, ZoneType.Hand);
        String[] lib = {"Island", "Brainstorm", "Ponder", "Thassa's Oracle", "Gitaxian Probe", "Lion's Eye Diamond",
                "Swamp", "Force of Will", "Daze", "Dark Ritual", "Cabal Ritual", "Preordain"};
        for (String n : lib) card(n, me, ZoneType.Library);
        card("Street Wraith", me, ZoneType.Graveyard);
        String[] pile = {"Thassa's Oracle", "Ponder", "Lion's Eye Diamond", "Street Wraith", "Gitaxian Probe"};
        Script model = new Script("CHOICE: 1")
                .on("You have priority", choice("CAST Doomsday"))
                .on("MANA:", p -> "PICKS: NONE")
                .on("in your preferred order", picks(pile))
                .on("DECISION:", p -> {
                    // A pick from library/graveyard: the next card of the pile still offered.
                    String d = p.substring(Math.max(0, p.lastIndexOf("DECISION:")));
                    for (String n : pile) {
                        Matcher m = Pattern.compile("(?m)^\\s*(\\d+)\\) " + Pattern.quote(n)).matcher(d);
                        if (m.find()) return "CHOICE: " + m.group(1);
                    }
                    return "CHOICE: 1";
                });
        PlayerControllerLLM ctrl = seat(g, model, model);
        List<SpellAbility> r = ctrl.chooseSpellAbilityToPlay();
        Assert.assertNotNull(r, "Doomsday offered");
        ctrl.playChosenSpellAbility(r.get(0));
        while (!g.getStack().isEmpty()) g.getStack().resolveStack();
        Assert.assertTrue(me.getCardsIn(ZoneType.Graveyard).stream().anyMatch(c -> c.getName().equals("Doomsday")), "Doomsday resolved");
        List<String> library = new java.util.ArrayList<>();
        for (Card c : me.getCardsIn(ZoneType.Library)) library.add(c.getName());
        Assert.assertEquals(library.size(), 5, "the library is the pile: " + library);
        Assert.assertEqualsNoOrder(library.toArray(), pile, "the five the seat picked: " + library);
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0, "Forge's AI decided nothing");
        // Each later pick says what is already in the pile (runs/loop/g08 T8 searched its archive for its own picks).
        // Each prompt's own question (a later state can quote an earlier pick's question in its history).
        List<String> asked = new java.util.ArrayList<>();
        for (String q : model.prompts) asked.add(q.substring(Math.max(0, q.lastIndexOf("DECISION:"))));
        String last = asked.stream().filter(q -> q.contains("(pick 5 of 5)")).reduce((a, b) -> b).orElse("");
        String said = last.substring(Math.max(0, last.indexOf("Already picked for this effect:")));
        Assert.assertTrue(said.startsWith("Already picked for this effect:"), "the fifth pick names the first four: " + asked);
        for (String n : java.util.Arrays.copyOf(pile, 4)) Assert.assertTrue(said.contains(n), n + " is named: " + said);
        Assert.assertFalse(asked.stream().filter(q -> q.contains("(pick 1 of 5)")).anyMatch(q -> q.contains("Already picked")),
                "the first pick has nothing picked yet");
    }

    /** Ad Nauseam's repeat is the seat's (owner, 2026-10-16: combo lines must play out): each "repeat?" is asked, and
     *  the seat stops when it says so. */
    @Test
    public void adNauseamRepeatsAsOftenAsTheSeatSays() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        for (int i = 0; i < 5; i++) card("Swamp", me, ZoneType.Battlefield);
        card("Ad Nauseam", me, ZoneType.Hand);
        for (String n : new String[] {"Dark Ritual", "Lotus Petal", "Brainstorm", "Ponder", "Duress", "Island"}) card(n, me, ZoneType.Library);
        int[] repeats = {0};
        Script model = new Script("CHOICE: 1")
                .on("You have priority", choice("CAST Ad Nauseam"))
                .on("MANA:", p -> "PICKS: NONE")
                .on("Ad Nauseam", p -> ++repeats[0] <= 2 ? "CHOICE: 1" : "CHOICE: 2");
        PlayerControllerLLM ctrl = seat(g, model, model);
        int hand0 = me.getCardsIn(ZoneType.Hand).size();
        List<SpellAbility> r = ctrl.chooseSpellAbilityToPlay();
        Assert.assertNotNull(r);
        ctrl.playChosenSpellAbility(r.get(0));
        while (!g.getStack().isEmpty()) g.getStack().resolveStack();
        List<String> asks = new java.util.ArrayList<>();
        for (String q : model.prompts) if (q.contains("repeat this process again")) asks.add(q);
        String second = asks.size() > 1 ? asks.get(1) : "";
        System.out.println("[ADN-2ND] " + second.replaceAll("(?s).*?(YOU \\[Seat\\][^\n]*\n[^\n]*\n).*", "$1"));        Assert.assertTrue(repeats[0] >= 1, "the repeat was asked of the seat");
        Assert.assertEquals(me.getCardsIn(ZoneType.Hand).size(), hand0 - 1 + 3, "one reveal plus the two repeats the seat chose");
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0);
    }

    /** Tendrils with storm: the copies are made and resolve, and choosing new targets for them is the seat's. */
    @Test
    public void tendrilsStormCopiesResolveAndTheirTargetsAreTheSeats() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        for (int i = 0; i < 4; i++) card("Swamp", me, ZoneType.Battlefield);
        card("Lotus Petal", me, ZoneType.Hand);
        card("Lotus Petal", me, ZoneType.Hand);
        card("Tendrils of Agony", me, ZoneType.Hand);
        card("Dark Ritual", me, ZoneType.Hand);
        String[] next = {"CAST Lotus Petal"};
        Script model = new Script("CHOICE: 1")
                .on("You have priority", p -> choice(next[0]).apply(p))
                .on("Choose the TARGET", choice("opponent"))
                .on("MANA:", p -> "PICKS: NONE")
                .on("go on the stack at the same time", p -> "PICKS: 1,2");
        PlayerControllerLLM ctrl = seat(g, model, model);
        String[] stackLine = {""};
        for (String play : new String[] {"CAST Lotus Petal", "CAST Lotus Petal", "CAST Tendrils of Agony"}) {
            next[0] = play;
            List<SpellAbility> r = ctrl.chooseSpellAbilityToPlay();
            Assert.assertNotNull(r, play + " offered");
            ctrl.playChosenSpellAbility(r.get(0));
            g.getTriggerHandler().runWaitingTriggers();
            g.getStack().addAllTriggeredAbilitiesToStack();
            if (play.contains("Tendrils")) {
                stackLine[0] = stackLineFor(g, me);
                // The seat holds priority over its storm trigger (a Dark Ritual in hand): that ask's state is linted too.
                next[0] = "PASS";
                Assert.assertNull(ctrl.chooseSpellAbilityToPlay(), "the seat passed over its storm trigger");
                Assert.assertTrue(model.prompts.get(model.prompts.size() - 1).contains("makes 2 copies"), "the ask shows the trigger");
            }
            while (!g.getStack().isEmpty()) {
                g.getStack().resolveStack();
                g.getStack().addAllTriggeredAbilitiesToStack();
            }
        }
        // The storm trigger says what it does, from the engine's own count (AskContract keeps Forge's notes out of the ask).
        Assert.assertTrue(stackLine[0].contains("trigger of Tendrils of Agony") && stackLine[0].contains("makes 2 copies"), stackLine[0]);
        // The two copies are the same until each gets its target, so there is no order to choose.
        Assert.assertTrue(model.prompts.stream().noneMatch(q -> q.contains("go on the stack at the same time")),
                "the seat was asked to order identical copies: " + model.prompts.stream().filter(q -> q.contains("go on the stack at the same time")).map(q -> q.substring(q.lastIndexOf("DECISION:"))).findFirst().orElse(""));
        long copyTargetAsks = model.prompts.stream().filter(q -> q.substring(q.lastIndexOf("DECISION:")).startsWith("DECISION: Choose the TARGET")).count();
        Assert.assertEquals(copyTargetAsks, 3L, "the original's target and each copy's were the seat's");
        Assert.assertEquals(model.prompts.stream().filter(q -> q.contains("Choose the TARGET for a copy of Tendrils")).count(), 2L,
                "each copy's question says it is a copy");
        Assert.assertEquals(rival.getLife(), 20 - 6, "Tendrils and its two storm copies each drained 2");
        Assert.assertEquals(me.getLife(), 20 + 6);
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0);
    }

    /** The STACK line the seat's faithful state shows now. */
    static String stackLineFor(Game g, Player viewer) {
        String r = new SeatObservation(g, viewer).render("seat", ContextProfile.V4_FAITHFUL, "", null, 0);
        int at = r.indexOf("STACK (engine, top first): ");
        return r.substring(at, r.indexOf('\n', at));
    }

    /** A counterspell counters: its target is the spell on the stack, not the spell's card. Luna's Force of Will
     *  "countered" a Dark Ritual that then resolved (C3 Doomsday, whole-game arm, T8): getAllCandidates gives the
     *  card, and Forge's counter effect reads only targeted spell abilities. */
    @Test
    public void aCounterspellCountersTheSpell() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        card("Island", me, ZoneType.Battlefield);
        card("Island", me, ZoneType.Battlefield);
        card("Counterspell", me, ZoneType.Hand);
        LineFindingProbeTest.rivalCasts(g, "Ponder", null);
        Script model = new Script("CHOICE: 1").on("You have priority", choice("CAST Counterspell"));
        PlayerControllerLLM ctrl = seat(g, model, model);
        List<SpellAbility> r = ctrl.chooseSpellAbilityToPlay();
        Assert.assertNotNull(r, "Counterspell was offered");
        playMade(ctrl, r.get(0), "Counterspell");
        Assert.assertTrue(g.getStack().peekAbility().getTargets().getFirstTargetedSpell() != null, "it targets the spell itself");
        g.getStack().resolveStack();
        Assert.assertTrue(g.getStack().isEmpty(), "Ponder did not stay on the stack");
        Assert.assertTrue(rival.getCardsIn(ZoneType.Graveyard).stream().anyMatch(c -> c.getName().equals("Ponder")), "Ponder was countered");
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0);
    }

    /** Stifle's target is an ability on the stack, named as one: it was never offered (no card is a legal target). */
    @Test
    public void stifleCountersAnAbilityItNames() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        card("Island", me, ZoneType.Battlefield);
        card("Stifle", me, ZoneType.Hand);
        g.getPhaseHandler().devModeSet(PhaseType.MAIN1, rival);
        Card delta = card("Polluted Delta", rival, ZoneType.Battlefield);
        SpellAbility fetch = delta.getSpellAbilities().stream().filter(SpellAbility::isActivatedAbility).findFirst().get();
        fetch.setActivatingPlayer(rival);
        forge.ai.ComputerUtil.playStack(fetch, rival, g);
        Assert.assertEquals(g.getStack().size(), 1, "fixture: the fetch ability is on the stack");
        Script model = new Script("CHOICE: 1").on("You have priority", choice("CAST Stifle"));
        PlayerControllerLLM ctrl = seat(g, model, model);
        List<SpellAbility> r = ctrl.chooseSpellAbilityToPlay();
        Assert.assertNotNull(r, "Stifle was offered");
        playMade(ctrl, r.get(0), "Stifle");
        SpellAbility aimed = g.getStack().peekAbility().getTargets().getFirstTargetedSpell();
        Assert.assertTrue(aimed != null && aimed.isActivatedAbility() && aimed.getHostCard().getName().equals("Polluted Delta"),
                "Stifle targets the fetch ability: " + aimed);
        Assert.assertTrue(model.prompts.stream().noneMatch(q -> q.contains("Choose the TARGET")) || model.prompts.stream()
                .anyMatch(q -> q.contains("ability of Polluted Delta")), "the target is named as an ability");
        int lands = rival.getCardsIn(ZoneType.Battlefield).size();
        g.getStack().resolveStack();
        Assert.assertTrue(g.getStack().isEmpty(), "the fetch ability was countered, not left on the stack");
        Assert.assertEquals(rival.getCardsIn(ZoneType.Battlefield).size(), lands, "no land was fetched");
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0);
    }

    /** "X target creatures" at X=0 takes no target: Rot-Curse Rakshasa's renew with X=0 was given one target, so the
     *  stack refused the paid activation ("paid but has no legal target"). The keyword sweep's play gate, which read
     *  playChosenSpellAbility's return, never saw it (issue #380). */
    @Test
    public void anXTargetAbilityAtXZeroTakesNoTarget() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        for (int i = 0; i < 2; i++) card("Swamp", me, ZoneType.Battlefield);
        card("Grizzly Bears", me, ZoneType.Battlefield);
        Card rakshasa = card("Rot-Curse Rakshasa", me, ZoneType.Graveyard);
        Script model = new Script("CHOICE: 1")
                .on("You have priority", choice("ACTIVATE Rot-Curse Rakshasa"))
                .on("Every integer", p -> "NUMBER: 0");
        PlayerControllerLLM ctrl = seat(g, model, model);
        List<SpellAbility> r = ctrl.chooseSpellAbilityToPlay();
        Assert.assertNotNull(r, "the renew was offered");
        playMade(ctrl, r.get(0), "the renew at X=0");
        Assert.assertTrue(g.getCardState(rakshasa).isInZone(ZoneType.Exile), "the renew's exile cost was not paid");
        Assert.assertEquals(g.getStack().size(), 1);
        Assert.assertTrue(g.getStack().peekAbility().getTargets().isEmpty(), "a target was set at X=0");
    }

    /** A fixed count of targets is kept at X=0: Banefire ("X damage to any target") cast for {R} still takes its one
     *  target. Pins the X=0 guard's shape: it reads the target count, not X alone. */
    @Test
    public void aFixedTargetXSpellAtXZeroKeepsItsTarget() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        card("Mountain", me, ZoneType.Battlefield);
        card("Banefire", me, ZoneType.Hand);
        card("Grizzly Bears", rival, ZoneType.Battlefield);
        Script model = new Script("CHOICE: 1")
                .on("You have priority", choice("CAST Banefire"))
                .on("Every integer", p -> "NUMBER: 0");
        PlayerControllerLLM ctrl = seat(g, model, model);
        List<SpellAbility> r = ctrl.chooseSpellAbilityToPlay();
        Assert.assertNotNull(r, "Banefire was offered");
        playMade(ctrl, r.get(0), "Banefire at X=0");
        Assert.assertEquals(g.getStack().size(), 1);
        Assert.assertEquals(g.getStack().peekAbility().getTargets().size(), 1, "Banefire's target at X=0");
    }

    /** A number the cast announces (Announce$ X): Disrupting Shoal's pitch cost exiles a blue card with mana value X and
     *  counters a spell with mana value X. The seat says X when it casts it (announceRequirements, surface S3),
     *  among the mana values of the blue cards it could exile (1 and 2 here; one alone forces X). */
    @Test
    public void aShoalsXIsAnnouncedByTheSeat() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        card("Disrupting Shoal", me, ZoneType.Hand);
        card("Brainstorm", me, ZoneType.Hand);
        card("Counterspell", me, ZoneType.Hand);
        LineFindingProbeTest.rivalCasts(g, "Ponder", null);
        g.getAction().checkStaticAbilities();
        Script model = new Script("CHOICE: 1")
                .on("You have priority", choice("CAST Disrupting Shoal"))
                .on("Choose X", choice("1"))
                .on("Choose the TARGET", choice("Ponder"));
        PlayerControllerLLM ctrl = seat(g, model, model);
        List<SpellAbility> r = ctrl.chooseSpellAbilityToPlay();
        Assert.assertNotNull(r, "the pitch was offered");
        playMade(ctrl, r.get(0), "the Shoal");
        Assert.assertTrue(model.prompts.stream().anyMatch(q -> q.substring(q.lastIndexOf("DECISION:")).startsWith("DECISION: Choose X for CAST Disrupting Shoal")),
                "the seat was asked X");
        Assert.assertTrue(me.getCardsIn(ZoneType.Exile).stream().anyMatch(c -> c.getName().equals("Brainstorm")), "Brainstorm was pitched");
        Assert.assertEquals(g.getStack().peekAbility().getXManaCostPaid(), Integer.valueOf(1), "X is on the spell");
        g.getStack().resolveStack();
        Assert.assertTrue(rival.getCardsIn(ZoneType.Graveyard).stream().anyMatch(c -> c.getName().equals("Ponder")), "Ponder was countered");
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0);
    }

    /** X in a cost other than mana (Toxic Deluge: pay X life) is the seat's: the play loop announced only mana X, so it
     *  was cast at X=0 and killed nothing. */
    @Test
    public void toxicDelugesLifeIsTheSeats() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        for (int i = 0; i < 3; i++) card("Swamp", me, ZoneType.Battlefield);
        card("Toxic Deluge", me, ZoneType.Hand);
        card("Grizzly Bears", rival, ZoneType.Battlefield);
        Script model = new Script("CHOICE: 1").on("You have priority", choice("CAST Toxic Deluge"))
                .on("Choose X for CAST Toxic Deluge", p -> p.contains("Every integer") ? "NUMBER: 2" : "CHOICE: " + opt(p, "2"));
        PlayerControllerLLM ctrl = seat(g, model, model);
        List<SpellAbility> r = ctrl.chooseSpellAbilityToPlay();
        Assert.assertNotNull(r, "Toxic Deluge was offered");
        playMade(ctrl, r.get(0), "Toxic Deluge");
        Assert.assertEquals(me.getLife(), 18, "X = 2 life was paid");
        g.getStack().resolveStack();
        g.getAction().checkStateEffects(true);
        Assert.assertTrue(rival.getCardsIn(ZoneType.Battlefield).isEmpty(), "the Bears got -2/-2");
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0);
    }

    // ------------------------------------------------------------------ ways to play a card (phase 1c, S3)
    // Each way the engine lets a card be played (Forge's AlternativeCost and OptionalCost), chosen from the seat's real
    // menu, paid through its real payment and resolved; the board is checked. The `surfaces` stage counts them.

    /** The option of the seat's menu whose text contains {@code needle}. */
    static Function<String, String> choiceWith(String needle) {
        return p -> {
            String d = p.substring(p.lastIndexOf("DECISION:"));
            Matcher m = Pattern.compile("(?m)^\\s*(\\d+)\\) [^\\n]*" + Pattern.quote(needle)).matcher(d);
            Assert.assertTrue(m.find(), "no option with " + needle + ": " + d);
            return "CHOICE: " + m.group(1);
        };
    }

    /** Plays what the seat picks from its menu, then resolves the stack and its triggers and checks state. */
    static void playAndResolve(PlayerControllerLLM ctrl, Game g, String what) {
        List<SpellAbility> r = ctrl.chooseSpellAbilityToPlay();
        Assert.assertNotNull(r, what + " was offered");
        playMade(ctrl, r.get(0), what);
        resolveAll(g);
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0);
    }

    static void resolveAll(Game g) {
        for (int i = 0; i < 50; i++) {
            g.getTriggerHandler().runWaitingTriggers();
            g.getStack().addAllTriggeredAbilitiesToStack();
            if (g.getStack().isEmpty()) break;
            g.getStack().resolveStack();
        }
        g.getAction().checkStateEffects(true);
    }

    static boolean has(Player p, ZoneType z, String name) {
        return p.getCardsIn(z).stream().anyMatch(c -> c.getName().equals(name));
    }

    static void lands(Player me, String... names) { for (String n : names) card(n, me, ZoneType.Battlefield); }

    @Test
    public void evokeFuryPitchesARedCardAndIsSacrificed() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        card("Fury", me, ZoneType.Hand);
        card("Lightning Bolt", me, ZoneType.Hand);
        card("Grizzly Bears", rival, ZoneType.Battlefield);
        Script model = new Script("CHOICE: 1").on("You have priority", choiceWith("(Evoke)"))
                .on("go on the stack at the same time", p -> "PICKS: 1,2")
                .on("Choose TARGETS", picks("Grizzly Bears"));
        playAndResolve(seat(g, model, model), g, "Fury's evoke");
        Assert.assertTrue(has(me, ZoneType.Exile, "Lightning Bolt"), "Bolt was pitched");
        Assert.assertTrue(has(me, ZoneType.Graveyard, "Fury"), "Fury was sacrificed");
        Assert.assertFalse(has(rival, ZoneType.Battlefield, "Grizzly Bears"), "Fury's damage killed the Bears");
    }

    @Test
    public void overloadBouncesEach() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        lands(me, "Island", "Island", "Island", "Island", "Island", "Island", "Island");
        card("Cyclonic Rift", me, ZoneType.Hand);
        card("Grizzly Bears", rival, ZoneType.Battlefield);
        card("Llanowar Elves", rival, ZoneType.Battlefield);
        Script model = new Script("CHOICE: 1").on("You have priority", choiceWith("(Overload)"));
        playAndResolve(seat(g, model, model), g, "Cyclonic Rift's overload");
        Assert.assertTrue(has(rival, ZoneType.Hand, "Grizzly Bears") && has(rival, ZoneType.Hand, "Llanowar Elves"), "both bounced");
    }

    @Test
    public void dashGivesHaste() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        lands(me, "Mountain", "Mountain", "Mountain");
        card("Goblin Heelcutter", me, ZoneType.Hand);
        Script model = new Script("CHOICE: 1").on("You have priority", choiceWith("(Dash)"));
        playAndResolve(seat(g, model, model), g, "Heelcutter's dash");
        Card h = me.getCardsIn(ZoneType.Battlefield).stream().filter(c -> c.getName().equals("Goblin Heelcutter")).findFirst().orElse(null);
        Assert.assertNotNull(h, "Heelcutter is on the battlefield");
        Assert.assertTrue(h.hasKeyword(forge.game.keyword.Keyword.HASTE), "dashed: it has haste");
    }

    @Test
    public void bestowMakesAnAura() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        lands(me, "Forest", "Forest", "Forest", "Forest", "Forest");
        Card bears = card("Grizzly Bears", me, ZoneType.Battlefield);
        card("Boon Satyr", me, ZoneType.Hand);
        Script model = new Script("CHOICE: 1").on("You have priority", choiceWith("(Bestow)"));
        playAndResolve(seat(g, model, model), g, "Boon Satyr's bestow");
        Assert.assertEquals(bears.getNetPower(), 2 + 4, "the Satyr is attached to the Bears");
        Assert.assertTrue(bears.isEnchanted());
    }

    @Test
    public void blitzPaysLifeAndGivesHaste() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        lands(me, "Swamp", "Swamp", "Swamp", "Swamp");
        card("Tenacious Underdog", me, ZoneType.Hand);
        Script model = new Script("CHOICE: 1").on("You have priority", choiceWith("(Blitz)"));
        playAndResolve(seat(g, model, model), g, "Underdog's blitz");
        Assert.assertEquals(me.getLife(), 18, "2 life paid");
        Card u = me.getCardsIn(ZoneType.Battlefield).stream().filter(c -> c.getName().equals("Tenacious Underdog")).findFirst().orElse(null);
        Assert.assertTrue(u != null && u.hasKeyword(forge.game.keyword.Keyword.HASTE), "blitzed: on the battlefield with haste");
    }

    @Test
    public void emergeSacrificesTheCreatureTheSeatNames() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        lands(me, "Island", "Island", "Island", "Island", "Island", "Island");
        card("Grizzly Bears", me, ZoneType.Battlefield);
        card("Llanowar Elves", me, ZoneType.Battlefield);
        card("Elder Deep-Fiend", me, ZoneType.Hand);
        Script model = new Script("CHOICE: 1").on("You have priority", choiceWith("(Emerge)"))
                .on("you SACRIFICE one of these", picks("Llanowar Elves"));
        playAndResolve(seat(g, model, model), g, "Elder Deep-Fiend's emerge");
        Assert.assertTrue(has(me, ZoneType.Battlefield, "Elder Deep-Fiend"), "it was cast");
        Assert.assertTrue(has(me, ZoneType.Graveyard, "Llanowar Elves") && has(me, ZoneType.Battlefield, "Grizzly Bears"),
                "the creature the seat named was sacrificed");
    }

    /** Audit 7, item 3: a lost emerge sacrifice (the ask invalid twice) sacrificed the creature with the largest
     *  reduction, a permanent picked by the harness. The cast is not made: nothing is sacrificed or paid. */
    @Test
    public void aLostEmergeSacrificeCancelsTheCast() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        lands(me, "Island", "Island", "Island", "Island", "Island", "Island");
        card("Grizzly Bears", me, ZoneType.Battlefield);
        card("Llanowar Elves", me, ZoneType.Battlefield);
        Card fiend = card("Elder Deep-Fiend", me, ZoneType.Hand);
        Script model = new Script("CHOICE: 1").on("You have priority", choiceWith("(Emerge)"))
                .on("you SACRIFICE one of these", p -> "PICKS: 9");
        PlayerControllerLLM ctrl = seat(g, model, model);
        List<SpellAbility> r = ctrl.chooseSpellAbilityToPlay();
        Assert.assertNotNull(r, "the emerge was offered");
        int notMade = ctrl.playsNotMade();
        String log = LineFindingProbeTest.logOf(() -> ctrl.playChosenSpellAbility(r.get(0)));
        Assert.assertTrue(model.prompts.stream().anyMatch(q -> q.contains("you SACRIFICE one of these")), log);
        Assert.assertFalse(log.contains("the largest reduction"), log);
        Assert.assertTrue(log.contains("sacrifice(unparsed, emerge)->cancel cast"), log);
        Assert.assertTrue(has(me, ZoneType.Battlefield, "Grizzly Bears") && has(me, ZoneType.Battlefield, "Llanowar Elves"),
                "nothing was sacrificed");
        Assert.assertTrue(fiend.isInZone(ZoneType.Hand), "the card stays in hand");
        Assert.assertTrue(me.getCardsIn(ZoneType.Battlefield).stream().noneMatch(Card::isTapped), "nothing was paid");
        Assert.assertEquals(ctrl.playsNotMade(), notMade + 1, "the play is counted as not made");
    }

    /** Review of 2026-12-20, item 1: with mana for the UNREDUCED cost (seven Islands for {5}{U}{U}) a lost pick
     *  must still cancel the cast. An empty emerge pick does not cast with no sacrifice (ComputerUtilMana.payManaCost
     *  refuses an emerge with nothing sacrificed first), so the cancel is the seat's own, checked end to end: nothing
     *  tapped, the card still in hand, the stack empty. */
    @Test
    public void aLostEmergeSacrificeCancelsTheCastEvenWhenTheFullCostIsPayable() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        lands(me, "Island", "Island", "Island", "Island", "Island", "Island", "Island");
        card("Grizzly Bears", me, ZoneType.Battlefield);
        card("Llanowar Elves", me, ZoneType.Battlefield);
        Card fiend = card("Elder Deep-Fiend", me, ZoneType.Hand);
        Script model = new Script("CHOICE: 1").on("You have priority", choiceWith("(Emerge)"))
                .on("you SACRIFICE one of these", p -> "PICKS: 9");
        PlayerControllerLLM ctrl = seat(g, model, model);
        List<SpellAbility> r = ctrl.chooseSpellAbilityToPlay();
        Assert.assertNotNull(r, "the emerge was offered");
        String log = LineFindingProbeTest.logOf(() -> ctrl.playChosenSpellAbility(r.get(0)));
        Assert.assertTrue(log.contains("sacrifice(unparsed, emerge)->cancel cast"), log);
        Assert.assertTrue(fiend.isInZone(ZoneType.Hand), "the card stays in hand: " + log);
        Assert.assertTrue(g.getStack().isEmpty(), "the stack is empty: " + log);
        Assert.assertTrue(me.getCardsIn(ZoneType.Battlefield).stream().noneMatch(Card::isTapped), "nothing tapped: " + log);
        Assert.assertTrue(has(me, ZoneType.Battlefield, "Grizzly Bears"), "nothing was sacrificed");
    }

    @Test
    public void awakenAnimatesALand() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        lands(me, "Island", "Island", "Island", "Island", "Island", "Island");
        for (int i = 0; i < 3; i++) card("Island", me, ZoneType.Library);
        card("Coastal Discovery", me, ZoneType.Hand);
        Script model = new Script("CHOICE: 1").on("You have priority", choiceWith("(Awaken)"));
        playAndResolve(seat(g, model, model), g, "Coastal Discovery's awaken");
        Assert.assertTrue(me.getCardsIn(ZoneType.Battlefield).stream().anyMatch(c -> c.isLand() && c.isCreature()
                && c.getCounters(forge.game.card.CounterEnumType.P1P1) == 4), "a land got four +1/+1 counters");
        Assert.assertEquals(me.getCardsIn(ZoneType.Hand).size(), 2, "two cards drawn");
    }

    @Test
    public void escapeExilesFiveOthersFromTheGraveyard() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        lands(me, "Tropical Island", "Tropical Island", "Tropical Island", "Tropical Island");
        card("Uro, Titan of Nature's Wrath", me, ZoneType.Graveyard);
        for (int i = 0; i < 5; i++) card("Ponder", me, ZoneType.Graveyard);
        for (int i = 0; i < 3; i++) card("Island", me, ZoneType.Library);
        Script model = new Script("CHOICE: 1").on("You have priority", choiceWith("(Escape)"));
        playAndResolve(seat(g, model, model), g, "Uro's escape");
        Assert.assertTrue(has(me, ZoneType.Battlefield, "Uro, Titan of Nature's Wrath"), "Uro escaped");
        Assert.assertEquals(me.getCardsIn(ZoneType.Exile).size(), 5, "five other cards exiled");
    }

    /** Harmonize {5}{R}{R} with five Mountains: only tapping a creature makes it payable, so the menu offers it, and
     *  the seat chooses among the powers that leave it payable (the 2-power Bears leave {5}, the 3-power Giant {4}). */
    @Test
    public void harmonizeTapsACreatureToReduceItsCost() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        lands(me, "Mountain", "Mountain", "Mountain", "Mountain", "Mountain");
        Card giant = card("Hill Giant", me, ZoneType.Battlefield);
        card("Grizzly Bears", me, ZoneType.Battlefield);
        card("Channeled Dragonfire", me, ZoneType.Graveyard);
        String[] asked = new String[1];
        Script model = new Script("CHOICE: 1").on("You have priority", choiceWith("Harmonize"))
                .on("HARMONIZE", p -> { asked[0] = p; return choiceWith("power 3").apply(p); })
                .on("Choose the TARGET", choiceWith("Rival"));
        playAndResolve(seat(g, model, model), g, "Channeled Dragonfire's harmonize");
        Assert.assertNotNull(asked[0], "the power to tap was the seat's");
        Assert.assertTrue(asked[0].contains("{X} less if you tap a creature"), "the menu says how harmonize is paid: " + asked[0]);
        Assert.assertTrue(asked[0].contains("power 2") && asked[0].contains("power 3") && !asked[0].contains("0: tap no creature"),
                "only the payable powers are offered: " + asked[0]);
        Assert.assertEquals(rival.getLife(), 18, "it dealt 2");
        Assert.assertTrue(has(me, ZoneType.Exile, "Channeled Dragonfire"), "a harmonized spell is exiled");
        Assert.assertTrue(giant.isTapped(), "the Giant was tapped for harmonize");
        Assert.assertEquals(me.getCardsIn(ZoneType.Battlefield).stream().filter(c -> c.isLand() && !c.isTapped()).count(), 1L,
                "it cost {4}: one Mountain left");
    }

    /** Combat damage dealt this turn, recorded where combat records it (CardDamageHistory.registerDamage): the
     *  state prowl and freerunning read. */
    static void dealtCombatDamage(Card source, Player to, int n) {
        source.getDamageHistory().registerDamage(n, true, source, to, new java.util.HashMap<>());
    }

    /** Prowl {1}{B} after a Rogue dealt combat damage: the only way to cast Morsel Theft with two Swamps. */
    @Test
    public void prowlCastsAfterARogueDealtCombatDamage() {
        Game g = bareGame(PhaseType.MAIN2);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        lands(me, "Swamp", "Swamp");
        dealtCombatDamage(card("Auntie's Snitch", me, ZoneType.Battlefield), rival, 3);
        card("Morsel Theft", me, ZoneType.Hand);
        card("Island", me, ZoneType.Library);
        int life = rival.getLife();
        String[] menu = new String[1];
        Script model = new Script("CHOICE: 1").on("You have priority", p -> { menu[0] = p; return choiceWith("(Prowl)").apply(p); })
                .on("Choose the TARGET", choiceWith("Rival"));
        playAndResolve(seat(g, model, model), g, "Morsel Theft by prowl");
        Assert.assertTrue(menu[0].contains("loses 3 life"), "the prowl option says what the spell does: " + menu[0]);
        Assert.assertEquals(rival.getLife(), life - 3, "the rival lost 3");
        Assert.assertTrue(has(me, ZoneType.Hand, "Island"), "prowled: it drew a card");
    }

    /** Freerunning {1}{B} after an Assassin dealt combat damage: Merciless Harlequin for two Swamps. */
    @Test
    public void freerunningCastsAfterAnAssassinDealtCombatDamage() {
        Game g = bareGame(PhaseType.MAIN2);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        lands(me, "Swamp", "Swamp");
        dealtCombatDamage(card("Royal Assassin", me, ZoneType.Battlefield), rival, 1);
        card("Merciless Harlequin", me, ZoneType.Hand);
        card("Island", me, ZoneType.Library);
        String[] menu = new String[1];
        Script model = new Script("CHOICE: 1").on("You have priority", p -> { menu[0] = p; return choiceWith("(Freerunning)").apply(p); });
        playAndResolve(seat(g, model, model), g, "Merciless Harlequin by freerunning");
        Assert.assertTrue(menu[0].contains("you draw a card and you lose 1 life"), "the option says what the creature does: " + menu[0]);
        Assert.assertTrue(has(me, ZoneType.Battlefield, "Merciless Harlequin"), "cast by freerunning");
    }

    /** Web-slinging {1}{G}{W}: returning a tapped creature is the only way to cast Spider-Man India with three lands. */
    @Test
    public void webSlingingReturnsATappedCreature() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        lands(me, "Forest", "Plains", "Forest");
        card("Grizzly Bears", me, ZoneType.Battlefield).setTapped(true);
        card("Spider-Man India", me, ZoneType.Hand);
        Script model = new Script("CHOICE: 1").on("You have priority", choiceWith("Spider-Man India"));
        playAndResolve(seat(g, model, model), g, "Spider-Man India by web-slinging");
        Assert.assertTrue(has(me, ZoneType.Battlefield, "Spider-Man India"), "cast by web-slinging");
        Assert.assertTrue(has(me, ZoneType.Hand, "Grizzly Bears"), "the tapped creature returned");
    }

    /** Mayhem {1}{R}: a card discarded this turn is cast from the graveyard. */
    @Test
    public void mayhemCastsACardDiscardedThisTurn() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        lands(me, "Mountain", "Mountain");
        me.discard(card("Electro's Bolt", me, ZoneType.Hand), null, true, forge.game.ability.AbilityKey.newMap());
        card("Hill Giant", rival, ZoneType.Battlefield);
        Script model = new Script("CHOICE: 1").on("You have priority", choiceWith("Electro's Bolt"))
                .on("Choose the TARGET", choiceWith("Hill Giant"));
        playAndResolve(seat(g, model, model), g, "Electro's Bolt by mayhem");
        Assert.assertTrue(has(rival, ZoneType.Graveyard, "Hill Giant"), "4 damage killed the Giant");
    }

    /** More Than Meets the Eye {1}{W}: Ratchet is cast converted, its vehicle face. */
    @Test
    public void moreThanMeetsTheEyeCastsConverted() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        lands(me, "Plains", "Plains");
        card("Ratchet, Field Medic", me, ZoneType.Hand);
        Script model = new Script("CHOICE: 1").on("You have priority", choiceWith("Ratchet"));
        playAndResolve(seat(g, model, model), g, "Ratchet converted");
        Assert.assertTrue(has(me, ZoneType.Battlefield, "Ratchet, Rescue Racer"), "it entered converted: " + me.getCardsIn(ZoneType.Battlefield));
    }

    /** Beam me up {2}{U}: cast from the graveyard, returning a creature, then exiled. */
    @Test
    public void beamMeUpCastsFromTheGraveyardReturningACreature() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        lands(me, "Island", "Island", "Island");
        card("Grizzly Bears", me, ZoneType.Battlefield);
        card("Open Communications", me, ZoneType.Graveyard);
        card("Forest", me, ZoneType.Library);
        Script model = new Script("CHOICE: 1").on("You have priority", choiceWith("Open Communications"));
        playAndResolve(seat(g, model, model), g, "Open Communications beamed up");
        Assert.assertTrue(has(me, ZoneType.Hand, "Grizzly Bears"), "the creature returned");
        Assert.assertTrue(has(me, ZoneType.Hand, "Forest"), "it drew");
        Assert.assertTrue(has(me, ZoneType.Exile, "Open Communications"), "then exiled");
    }

    /** Teamwork 1: tapping creatures with total power 1 is the seat's optional cost; paid, the target gets a counter. */
    @Test
    public void teamworkTapsCreaturesAsAnOptionalCost() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        lands(me, "Forest", "Forest");
        Card bears = card("Grizzly Bears", me, ZoneType.Battlefield);
        Card lions = card("Savannah Lions", me, ZoneType.Battlefield);
        card("Beast Mode", me, ZoneType.Hand);
        Script model = new Script("CHOICE: 1").on("You have priority", choiceWith("Beast Mode"))
                .on("optional additional costs", p -> "PICKS: 1").on("Choose the TARGET", choiceWith("Grizzly Bears"))
                // Which creatures tap is the seat's: answered (it was left to the default reply, a lost answer whose
                // engine tap paid it; a lost answer now cancels the play, second review of 2026-12-20, item 1).
                .on("you must TAP untapped creatures", picks("Grizzly Bears"));
        playAndResolve(seat(g, model, model), g, "Beast Mode with teamwork");
        Assert.assertTrue(bears.isTapped() || lions.isTapped(), "a creature was tapped for teamwork");
        Assert.assertEquals(bears.getCounters(forge.game.card.CounterEnumType.P1P1), 1, "teamwork paid: a +1/+1 counter");
    }

    /** Sneak {1}{B}: during combat, returning an unblocked attacker casts Oroku Saki for two Swamps. */
    @Test
    public void sneakReturnsAnUnblockedAttacker() {
        Game g = bareGame(PhaseType.COMBAT_DECLARE_BLOCKERS);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        lands(me, "Swamp", "Swamp");
        Card bears = card("Grizzly Bears", me, ZoneType.Battlefield);
        Combat combat = new Combat(me);
        combat.addAttacker(bears, rival);
        combat.setBlocked(bears, false);
        g.getPhaseHandler().setCombat(combat);
        card("Oroku Saki, Shredder Rising", me, ZoneType.Hand);
        Script model = new Script("CHOICE: 1").on("You have priority", choiceWith("Oroku Saki"));
        playAndResolve(seat(g, model, model), g, "Oroku Saki by sneak");
        Assert.assertTrue(has(me, ZoneType.Battlefield, "Oroku Saki, Shredder Rising"), "cast by sneak");
        Assert.assertTrue(has(me, ZoneType.Hand, "Grizzly Bears"), "the unblocked attacker returned");
    }

    /** Craft exiles "another artifact you control or an artifact card from your graveyard": with the only other
     *  artifact in the graveyard, or the only one on the battlefield, the craft is paid (the keyword gauntlet's
     *  Braided Net was offered and failed to pay 999 times). */
    @Test
    public void craftExilesAnArtifactFromEitherZone() {
        // Altar of the Wretched is the gauntlet's: Forge's AI declines to exile it, and with one candidate the exile
        // was left to the AI, so the payment failed.
        for (String other : new String[] {"Ornithopter", "Altar of the Wretched"})
        for (ZoneType where : new ZoneType[] {ZoneType.Graveyard, ZoneType.Battlefield}) {
            Game g = bareGame(PhaseType.MAIN1);
            Player me = g.getPlayers().get(0);
            lands(me, "Island", "Mountain");
            card("Braided Net", me, ZoneType.Battlefield);
            card(other, me, where);
            Script model = new Script("CHOICE: 1").on("You have priority", choiceWith("Craft"));
            playAndResolve(seat(g, model, model), g, "Braided Net's craft with " + other + " in the " + where);
            Assert.assertTrue(has(me, ZoneType.Exile, other), where + ": " + other + " was exiled");
            Assert.assertTrue(has(me, ZoneType.Battlefield, "Braided Quipu"), where + ": it returned transformed");
        }
        // With its lands tapped the craft cannot be paid, so it is not offered (the gauntlet's Braided Net was).
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        lands(me, "Island", "Island");
        for (Card l : me.getCardsIn(ZoneType.Battlefield)) l.setTapped(true);
        Card net = card("Braided Net", me, ZoneType.Battlefield);
        card("Altar of the Wretched", me, ZoneType.Battlefield);
        seat(g, new Script("CHOICE: 1"), new Script("CHOICE: 1"));
        Assert.assertTrue(PlayerControllerLLM.enumeratePlayOptions(me, true).spells.stream()
                .noneMatch(sa -> sa.getHostCard() == net && String.valueOf(sa).contains("Craft")), "craft offered with no mana");
        // With mana but no other artifact to exile the craft cannot be paid, so it is not offered.
        g = bareGame(PhaseType.MAIN1);
        me = g.getPlayers().get(0);
        lands(me, "Island", "Island");
        Card lone = card("Braided Net", me, ZoneType.Battlefield);
        seat(g, new Script("CHOICE: 1"), new Script("CHOICE: 1"));
        Assert.assertTrue(PlayerControllerLLM.enumeratePlayOptions(me, true).spells.stream()
                .noneMatch(sa -> sa.getHostCard() == lone && String.valueOf(sa).contains("Craft")), "craft offered with nothing to exile");
        // The gauntlet's board: the last lands spent on Altar of the Wretched, its enter trigger on the stack.
        g = bareGame(PhaseType.MAIN1);
        me = g.getPlayers().get(0);
        lands(me, "Swamp", "Swamp", "Swamp");
        Card net2 = card("Braided Net", me, ZoneType.Battlefield);
        card("Altar of the Wretched", me, ZoneType.Hand);
        card("Island", me, ZoneType.Library);
        PlayerControllerLLM ctrl = seat(g, new Script("CHOICE: 1").on("You have priority", choiceWith("Altar")),
                new Script("CHOICE: 1"));
        playMade(ctrl, ctrl.chooseSpellAbilityToPlay().get(0), "the Altar");
        g.getStack().resolveStack();
        g.getTriggerHandler().runWaitingTriggers();
        g.getStack().addAllTriggeredAbilitiesToStack();
        Assert.assertFalse(g.getStack().isEmpty(), "Altar's trigger is on the stack");
        Assert.assertTrue(PlayerControllerLLM.enumeratePlayOptions(me, false).spells.stream()
                .noneMatch(sa -> sa.getHostCard() == net2 && String.valueOf(sa).contains("Craft")),
                "craft offered with a trigger on the stack and no mana: " + PlayerControllerLLM.enumeratePlayOptions(me, false).spells);
    }

    /** Floating mana of two kinds (Lukka's +1: {R}{G}, creature spells only) and a creature in hand: pricing the hand
     *  for the snapshot reached the pool choice, whose ask built a snapshot that priced the hand again
     *  (StackOverflowError in the keyword gauntlet). Pricing takes the first; only a real payment asks. */
    @Test
    public void floatingManaIsNotAskedWhilePricing() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card lukka = card("Lukka, Bound to Ruin", me, ZoneType.Battlefield);
        lukka.addCounterInternal(forge.game.card.CounterEnumType.LOYALTY, 5, me, false, null, null);
        card("Alesha's Vanguard", me, ZoneType.Hand);
        card("Agonasaur Rex", me, ZoneType.Hand);
        card("Grizzly Bears", me, ZoneType.Hand);
        boolean[] once = {false};
        Script model = new Script("CHOICE: 1").on("You have priority", p -> {
            if (once[0]) return "CHOICE: " + opt(p, "PASS");
            once[0] = true;
            return choiceWith("+1: Add").apply(p);
        });
        PlayerControllerLLM ctrl = seat(g, model, model);
        playMade(ctrl, ctrl.chooseSpellAbilityToPlay().get(0), "Lukka's +1");
        resolveAll(g);
        Assert.assertEquals(me.getManaPool().totalMana(), 2, "{R}{G} floats");
        ctrl.chooseSpellAbilityToPlay();
        Assert.assertTrue(model.prompts.stream().noneMatch(q -> q.contains("MANA POOL")), "the pool was asked while pricing");
    }

    /** A source kept untapped must leave a payment the engine really makes: with {G} floating, Jegantha ({W}{U}{B}{R}{G},
     *  none for generic), a Mountain and a Swamp, keeping the Island looked payable to the planner (Jegantha's {R}) but
     *  the payment spent the Mountain on {R} and came up {1} short (keyword gauntlet with lookups on, kw03). */
    @Test
    public void aKeptSourceLeavesAPaymentTheEngineMakes() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        lands(me, "Forest", "Island", "Mountain", "Swamp");
        card("Jegantha, the Wellspring", me, ZoneType.Battlefield);   // also something to champion
        card("Changeling Berserker", me, ZoneType.Hand);
        boolean[] floated = {false};
        Script model = new Script("CHOICE: 1").on("You have priority", p -> {
            if (!floated[0]) { floated[0] = true; return choiceWith("ACTIVATE Forest").apply(p); }
            return choiceWith("CAST Changeling Berserker").apply(p);
        }).on("MANA: you are paying", picks("Island"));
        PlayerControllerLLM ctrl = seat(g, model, model);
        playMade(ctrl, ctrl.chooseSpellAbilityToPlay().get(0), "the Forest's mana");
        Assert.assertEquals(me.getManaPool().totalMana(), 1, "{G} floats");
        playAndResolve(ctrl, g, "Changeling Berserker with the floating {G}");
        Assert.assertTrue(me.getCardsIn(ZoneType.Battlefield).anyMatch(c -> c.getName().equals("Changeling Berserker")),
                "the Berserker was paid for: " + String.join(" | ", model.prompts.stream().map(q -> q.substring(Math.max(0, q.length() - 200))).toList()));
    }

    /** A modal spell cancelled at its target keeps no modes: Explosive Derailment's two spree modes stayed chained with no
     *  targets, and the next preview of it failed to target (keyword gauntlet with lookups on, kw23). */
    @Test
    public void aCancelledModalSpellKeepsNoModes() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        lands(me, "Mountain", "Mountain", "Mountain", "Mountain", "Mountain");
        card("Hill Giant", rival, ZoneType.Battlefield);
        card("Ornithopter", rival, ZoneType.Battlefield);
        Card derail = card("Explosive Derailment", me, ZoneType.Hand);
        boolean[] cast = {false};
        Script model = new Script("CHOICE: 1").on("You have priority", p -> {
            if (cast[0]) return choiceWith("PASS").apply(p);
            cast[0] = true;
            return choiceWith("Explosive Derailment").apply(p);
        }).on("MODAL SPELL", p -> "PICKS: 1,2").on("TARGET", choiceWith("CANCEL"));
        PlayerControllerLLM ctrl = seat(g, model, model);
        ctrl.chooseSpellAbilityToPlay();
        Assert.assertTrue(model.prompts.stream().anyMatch(p -> p.contains("MODAL SPELL")), "modes were asked");
        Assert.assertEquals(ctrl.playsNotMade(), 0, "a cancel at the target is the seat's own choice");
        Assert.assertNull(derail.getFirstSpellAbility().getSubAbility(), "the cancelled spell kept its modes");
    }

    /** Pricing inside pricing keeps the guard on. The hand's tags priced each card and switched PRICING_FOR_SNAPSHOT
     *  off when done, though an outer pricing was still running; the next pool choice then asked the seat, whose prompt
     *  priced the hand again: a StackOverflowError (keyword gauntlet with lookups on, kw04 and kw05). */
    @Test
    public void pricingInsidePricingKeepsTheGuardOn() throws Exception {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        lands(me, "Forest");
        Card bears = card("Grizzly Bears", me, ZoneType.Hand);
        seat(g, new Script("CHOICE: 1"), new Script("CHOICE: 1"));
        java.lang.reflect.Field f = PlayerControllerLLM.class.getDeclaredField("PRICING_FOR_SNAPSHOT");
        f.setAccessible(true);
        f.setBoolean(null, true);   // an outer pricing is running
        try {
            PlayerControllerLLM.castTag(me, bears, PlayerControllerLLM.untappedManaTally(me));
            Assert.assertTrue(f.getBoolean(null), "the hand tag switched the pricing guard off under an outer pricing");
        } finally { f.setBoolean(null, false); }
    }

    /** "{1}, remove X +1/+1 counters (X at least 1)": with no counter Arcee's ability is not offered; with two, X is
     *  offered up to 2 (it was offered with none and announced at X=1, and the payment failed: keyword gauntlet). */
    @Test
    public void anXCostOfCountersIsBoundByTheCounters() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        lands(me, "Mountain", "Mountain");
        Card arcee = card("Arcee, Sharpshooter", me, ZoneType.Battlefield);
        card("Hill Giant", g.getPlayers().get(1), ZoneType.Battlefield);
        seat(g, new Script("CHOICE: 1"), new Script("CHOICE: 1"));
        Assert.assertTrue(PlayerControllerLLM.enumeratePlayOptions(me, true).spells.stream()
                .noneMatch(sa -> sa.getHostCard() == arcee && !sa.isSpell()), "offered with no counter to remove");
        arcee.addCounterInternal(forge.game.card.CounterEnumType.P1P1, 2, me, false, null, null);
        String[] xAsk = new String[1];
        Script model = new Script("CHOICE: 1").on("You have priority", choiceWith("ACTIVATE Arcee"))
                .on("Choose X", p -> { xAsk[0] = p; return "CHOICE: " + opt(p, "2"); }).on("Choose the TARGET", choiceWith("Hill Giant"));
        playAndResolve(seat(g, model, model), g, "Arcee's ability, X=2");
        Assert.assertNotNull(xAsk[0], "X was asked");
        Assert.assertFalse(xAsk[0].contains("\n  4) "), "X offered beyond the two counters: " + xAsk[0]);
        Assert.assertEquals(arcee.getCounters(forge.game.card.CounterEnumType.P1P1), 0, "both counters removed");
    }

    /** An X paid by a non-mana cost is asked among the X values that cost can pay now (sweep fz37): Sickening
     *  Shoal's "exile a black card with mana value X" was announced at X=946488277 and at X=0 and failed to pay,
     *  again and again. With black cards of mana value 1 and 3 in hand the ask offers exactly 1 and 3; with only
     *  the 3 the alternative cost is still offered (X=3). */
    @Test
    public void anXPaidByANonManaCostIsAskedAmongThePayableValues() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        card("Sickening Shoal", me, ZoneType.Hand);
        Card specter = card("Hypnotic Specter", me, ZoneType.Hand);
        card("Dark Ritual", me, ZoneType.Hand);
        Card giant = card("Hill Giant", g.getPlayers().get(1), ZoneType.Battlefield);
        String[] xAsk = new String[1];
        Script model = new Script("CHOICE: 1").on("You have priority", choiceWith("Sickening Shoal"))
                .on("Choose X", p -> { xAsk[0] = p; return "CHOICE: " + opt(p, "3"); })
                .on("Choose the TARGET", choiceWith("Hill Giant"))
                .on("Hypnotic Specter", choiceWith("Hypnotic Specter"));
        playAndResolve(seat(g, model, model), g, "Sickening Shoal by its pitch cost, X=3");
        Assert.assertNotNull(xAsk[0], "X was asked");
        String d = xAsk[0].substring(xAsk[0].lastIndexOf("DECISION:"));
        Assert.assertTrue(d.contains("1, 3"), "the ask does not name the payable values: " + d);
        Assert.assertEquals(d.split("(?m)^\\s*\\d+\\) ").length - 1, 2, "not exactly two X values: " + d);
        Assert.assertTrue(specter.isInZone(ZoneType.Exile), "the mana value 3 card was not exiled");
        Assert.assertTrue(giant.isInZone(ZoneType.Graveyard), "Hill Giant did not get -3/-3");

        Game g2 = bareGame(PhaseType.MAIN1);
        Player me2 = g2.getPlayers().get(0);
        Card shoal2 = card("Sickening Shoal", me2, ZoneType.Hand);
        card("Hypnotic Specter", me2, ZoneType.Hand);
        card("Hill Giant", g2.getPlayers().get(1), ZoneType.Battlefield);
        seat(g2, new Script("CHOICE: 1"), new Script("CHOICE: 1"));
        Assert.assertTrue(PlayerControllerLLM.enumeratePlayOptions(me2, true).spells.stream()
                .anyMatch(sa -> sa.getHostCard() == shoal2), "the pitch cost payable at X=3 was hidden");

        Game g3 = bareGame(PhaseType.MAIN1);
        Player me3 = g3.getPlayers().get(0);
        Card shoal3 = card("Sickening Shoal", me3, ZoneType.Hand);
        card("Lightning Bolt", me3, ZoneType.Hand);
        card("Hill Giant", g3.getPlayers().get(1), ZoneType.Battlefield);
        seat(g3, new Script("CHOICE: 1"), new Script("CHOICE: 1"));
        Assert.assertTrue(PlayerControllerLLM.enumeratePlayOptions(me3, true).spells.stream()
                .noneMatch(sa -> sa.getHostCard() == shoal3), "offered with no black card to exile");
        Assert.assertTrue(PlayerControllerLLM.enumeratePlayOptions(me3, true, true).mightPay.stream()
                .noneMatch(sa -> sa.getHostCard() == shoal3), "offered untested with no black card to exile");
    }

    /** An {@code Announce$ X} that mana pays is asked up to what the mana pays, as every other mana X is: Kozilek's
     *  Command ({X}{C}{C}) was asked with no limit, so a random seat announced X=1864453463 and the payment ran the
     *  game out of memory (PS_ACR1, seed 37). Five Wastes pay X up to 3. */
    @Test
    public void anAnnouncedXThatManaPaysStopsAtWhatTheManaPays() {
        for (String name : new String[] {"Kozilek's Command", "Profane Command"}) {
            Game g = bareGame(PhaseType.MAIN1);
            Player me = g.getPlayers().get(0);
            card(name, me, ZoneType.Hand);
            for (int i = 0; i < 5; i++) card(name.startsWith("K") ? "Wastes" : "Swamp", me, ZoneType.Battlefield);
            card("Hill Giant", g.getPlayers().get(1), ZoneType.Battlefield);
            String[] xAsk = new String[1];
            Script model = new Script("CHOICE: 1").on("You have priority", choiceWith(name))
                    .on("Choose X", q -> { xAsk[0] = q; return "CHOICE: " + opt(q, "3"); });
            playAndResolve(seat(g, model, model), g, name + ", X=3");
            Assert.assertNotNull(xAsk[0], "X was asked for " + name);
            String d = xAsk[0].substring(xAsk[0].lastIndexOf("DECISION:"));
            Assert.assertTrue(d.contains("up to 3)"), "the ask does not say the most that can be paid: " + d);
            Assert.assertEquals(d.split("(?m)^\\s*\\d+\\) ").length - 1, 4, "not exactly X = 0 to 3: " + d);
        }
    }

    /** The untapped lands {@code me} controls. */
    static int untappedLands(Player me) {
        int n = 0;
        for (Card c : me.getCardsIn(ZoneType.Battlefield)) if (c.isLand() && !c.isTapped()) n++;
        return n;
    }

    /** The numbered options of the last DECISION of {@code prompt}. */
    static List<String> optionsOf(String prompt) {
        List<String> out = new ArrayList<>();
        Matcher m = Pattern.compile("(?m)^\\s*\\d+\\) (.*)$").matcher(prompt.substring(prompt.lastIndexOf("DECISION:")));
        while (m.find()) out.add(m.group(1).trim());
        return out;
    }

    /** "You may pay {2}{R} any number of times" (the Adversary cycle, Tranquil Frillback) is paid as many times as
     *  the seat says. The seat answered only yes or no, and Forge's AI payment code then paid the most the mana
     *  allowed: every land for Bloodthirsty Adversary, and five times {G} for Tranquil Frillback's "up to three
     *  times" (probe, 2026-12-22). */
    @Test
    public void aRepeatableTriggerCostIsPaidAsManyTimesAsTheSeatSays() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card adversary = card("Bloodthirsty Adversary", me, ZoneType.Hand);
        for (int i = 0; i < 8; i++) card("Mountain", me, ZoneType.Battlefield);
        String[] ask = new String[1];
        Script model = new Script("CHOICE: 1").on("You have priority", choiceWith("Bloodthirsty Adversary"))
                .on("OPTIONAL TRIGGER", choice("YES"))
                .on("how many times", q -> { ask[0] = q; return "CHOICE: " + opt(q, "1"); });
        playAndResolve(seat(g, model, model), g, "Bloodthirsty Adversary, its cost paid once");
        Assert.assertNotNull(ask[0], "the seat was not asked how many times to pay");
        Assert.assertEquals(optionsOf(ask[0]), Arrays.asList("0", "1", "2"), "six Mountains pay {2}{R} up to twice");
        Assert.assertTrue(ask[0].substring(ask[0].lastIndexOf("DECISION:")).contains("{2}{R}"), "the ask names the cost: " + ask[0]);
        Assert.assertEquals(adversary.getGame().getCardState(adversary).getCounters(forge.game.card.CounterEnumType.P1P1), 1, "one counter");
        Assert.assertEquals(untappedLands(me), 3, "two Mountains cast it and three paid once");

        Game g2 = bareGame(PhaseType.MAIN1);
        Player me2 = g2.getPlayers().get(0);
        card("Tranquil Frillback", me2, ZoneType.Hand);
        for (int i = 0; i < 8; i++) card("Forest", me2, ZoneType.Battlefield);
        String[] ask2 = new String[1];
        Script model2 = new Script("CHOICE: 1").on("You have priority", choiceWith("Tranquil Frillback"))
                .on("OPTIONAL TRIGGER", choice("YES"))
                .on("how many times", q -> { ask2[0] = q; return "CHOICE: " + opt(q, "2"); })
                .on("MODAL ABILITY", q -> "PICKS: " + opt(q, "You gain 4 life"));
        playAndResolve(seat(g2, model2, model2), g2, "Tranquil Frillback, its cost paid twice");
        Assert.assertNotNull(ask2[0], "the seat was not asked how many times to pay");
        Assert.assertEquals(optionsOf(ask2[0]), Arrays.asList("0", "1", "2", "3"), "up to three times, as the card says");
        Assert.assertEquals(untappedLands(me2), 3, "three Forests cast it and two paid twice");
        Assert.assertEquals(me2.getLife(), 24, "one mode chosen: gain 4 life");
        String trigger = model2.prompts.stream().filter(q -> q.contains("OPTIONAL TRIGGER")).findFirst().orElse("");
        Assert.assertTrue(trigger.contains("OPTIONAL TRIGGER: \"When Tranquil Frillback enters") && trigger.contains("You gain 4 life"),
                "the trigger's own text names the card and its modes: " + trigger.substring(Math.max(0, trigger.lastIndexOf("DECISION:"))));
    }

    /** "You may pay {X}" in a trigger's cost is the seat's X. It was never asked: X stayed 0, so Wildborn Preserver
     *  got no counters and Halo Forager found no target, whatever mana was open (probe, 2026-12-22). */
    @Test
    public void anXInATriggersCostIsTheSeats() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card preserver = card("Wildborn Preserver", me, ZoneType.Battlefield);
        card("Grizzly Bears", me, ZoneType.Hand);
        for (int i = 0; i < 8; i++) card("Forest", me, ZoneType.Battlefield);
        String[] ask = new String[1];
        Script model = new Script("CHOICE: 1").on("You have priority", choiceWith("Grizzly Bears"))
                .on("OPTIONAL TRIGGER", choice("YES"))
                .on("Choose X", q -> { ask[0] = q; return "CHOICE: " + opt(q, "3"); });
        playAndResolve(seat(g, model, model), g, "Grizzly Bears, then Wildborn Preserver's X");
        Assert.assertNotNull(ask[0], "the seat was not asked X");
        Assert.assertEquals(optionsOf(ask[0]), Arrays.asList("0", "1", "2", "3", "4", "5", "6"), "six Forests are left for X");
        Assert.assertEquals(preserver.getCounters(forge.game.card.CounterEnumType.P1P1), 3, "X = 3 counters");
        Assert.assertEquals(untappedLands(me), 3);
    }

    /** A count a cast announces that is not X (how many times an additional cost is paid, how many cards a March
     *  exiles) is asked by what it counts and up to what can be paid. The ask named the script's variable ("Choose
     *  PseudoKicker", "Choose Exiled") and said every integer through 2147483647 was legal (probe, 2026-12-22). */
    @Test
    public void aCountACastAnnouncesIsNamedAndStopsAtWhatCanBePaid() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        card("Taste of Paradise", me, ZoneType.Hand);
        for (int i = 0; i < 8; i++) card("Forest", me, ZoneType.Battlefield);
        String[] ask = new String[1];
        Script model = new Script("CHOICE: 1").on("You have priority", choiceWith("Taste of Paradise"))
                .on("how many times", q -> { ask[0] = q; return "CHOICE: " + opt(q, "2"); });
        playAndResolve(seat(g, model, model), g, "Taste of Paradise, its additional cost paid twice");
        Assert.assertNotNull(ask[0], "the seat was not asked how many times to pay");
        String d = ask[0].substring(ask[0].lastIndexOf("DECISION:"));
        Assert.assertFalse(d.contains("PseudoKicker") || d.contains("2147483647"), "the script's variable or no limit: " + d);
        Assert.assertTrue(d.contains("{1}{G}"), "the ask names the cost: " + d);
        Assert.assertEquals(optionsOf(ask[0]), Arrays.asList("0", "1", "2"), "four Forests are left: {1}{G} twice");
        Assert.assertEquals(me.getLife(), 29, "3 life and 3 more for each of two payments");
        Assert.assertEquals(untappedLands(me), 0);

        Game g2 = bareGame(PhaseType.MAIN1);
        Player me2 = g2.getPlayers().get(0);
        card("March of Otherworldly Light", me2, ZoneType.Hand);
        card("Savannah Lions", me2, ZoneType.Hand);
        card("Savannah Lions", me2, ZoneType.Hand);
        card("Lightning Bolt", me2, ZoneType.Hand);
        card("Plains", me2, ZoneType.Battlefield);
        Card giant = card("Hill Giant", g2.getPlayers().get(1), ZoneType.Battlefield);
        String[] ask2 = new String[1];
        Script model2 = new Script("CHOICE: 1").on("You have priority", choiceWith("March of Otherworldly Light"))
                .on("white cards to exile", q -> { ask2[0] = q; return "CHOICE: " + opt(q, "2"); })
                .on("Choose X", q -> "CHOICE: " + opt(q, "4"))
                .on("Choose the TARGET", choiceWith("Hill Giant"));
        playAndResolve(seat(g2, model2, model2), g2, "March of Otherworldly Light, two cards exiled, X=4");
        Assert.assertNotNull(ask2[0], "the seat was not asked how many white cards to exile");
        Assert.assertEquals(optionsOf(ask2[0]), Arrays.asList("0", "1", "2"), "two white cards in hand besides the March");
        Assert.assertTrue(giant.getGame().getCardState(giant).isInZone(ZoneType.Exile), "Hill Giant (mana value 4) was not exiled");
    }

    /** A count that lowers the cost is asked among the values that pay, which may start above none: Explosive
     *  Singularity ({8}{R}{R}, {1} less for each creature tapped) with five Mountains and eight creatures pays from
     *  five creatures up. The menu offered it and the ask then forced none, so the cast always failed (review of
     *  17271126). */
    @Test
    public void aCountThatLowersTheCostIsAskedAmongTheValuesThatPay() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        card("Explosive Singularity", me, ZoneType.Hand);
        for (int i = 0; i < 5; i++) card("Mountain", me, ZoneType.Battlefield);
        for (int i = 0; i < 8; i++) card("Grizzly Bears", me, ZoneType.Battlefield);
        String[] ask = new String[1];
        Script model = new Script("CHOICE: 1").on("You have priority", choiceWith("Explosive Singularity"))
                .on("creatures to tap", q -> { ask[0] = q; return "CHOICE: " + opt(q, "6"); })
                .on("Choose the TARGET", choiceWith("opponent (Rival)"))
                .on("COST:", q -> "PICKS: 1,2,3,4,5,6");
        playAndResolve(seat(g, model, model), g, "Explosive Singularity, six creatures tapped");
        Assert.assertNotNull(ask[0], "the seat was not asked how many creatures to tap");
        Assert.assertEquals(optionsOf(ask[0]), Arrays.asList("5", "6", "7", "8"), "five lands pay it from five creatures tapped");
        Assert.assertEquals(rival.getLife(), 10, "10 damage");
        Assert.assertEquals(untappedLands(me), 1, "{8}{R}{R} less six is four Mountains");
        Assert.assertEquals(me.getCreaturesInPlay().stream().filter(Card::isTapped).count(), 6L);
    }

    /** A play that is cancelled forgets the count announced for it, and an activated ability forgets its own once
     *  its copy is on the stack. Left behind, Taste of Paradise announced at two extra payments read {1}{G} twice
     *  more on the next menu and was hidden with four Forests (review of 17271126). */
    @Test
    public void aCountAnnouncedForAPlayNotMadeIsForgotten() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card taste = card("Taste of Paradise", me, ZoneType.Hand);
        for (int i = 0; i < 4; i++) card("Forest", me, ZoneType.Battlefield);
        seat(g, new Script("CHOICE: 1"), new Script("CHOICE: 1"));
        SpellAbility sa = taste.getFirstSpellAbility();
        sa.setActivatingPlayer(me);
        Assert.assertTrue(PlayerControllerLLM.offerable(sa, me, false), "castable with four Forests");
        PlayerControllerLLM.setCount(sa, "PseudoKicker", 2);
        Assert.assertFalse(PlayerControllerLLM.offerable(sa, me, false), "two payments more are priced while announced");
        PlayerControllerLLM.forgetX(sa);
        Assert.assertTrue(PlayerControllerLLM.offerable(sa, me, false), "the count outlived the play it was announced for");
        Assert.assertEquals(forge.game.ability.AbilityUtils.calculateAmount(taste, "PseudoKicker", sa), 0);
    }

    /** An activated ability forgets the count announced for it once the stack holds its copy: Goblin Polka Band's
     *  "pay {R} for each target" stayed at the last number of targets and priced the next menu (review of 0caaf698). */
    @Test
    public void anActivatedAbilityForgetsItsCountOnceItsCopyIsOnTheStack() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card band = card("Goblin Polka Band", me, ZoneType.Battlefield);
        band.setSickness(false);
        for (int i = 0; i < 6; i++) card("Mountain", me, ZoneType.Battlefield);
        card("Hill Giant", rival, ZoneType.Battlefield);
        card("Hill Giant", rival, ZoneType.Battlefield);
        String[] ask = new String[1];
        Script model = new Script("CHOICE: 1").on("You have priority", choiceWith("Goblin Polka Band"))
                .on("creatures to target", q -> { ask[0] = q; return "CHOICE: " + opt(q, "2"); });
        PlayerControllerLLM ctrl = seat(g, model, model);
        List<SpellAbility> r = ctrl.chooseSpellAbilityToPlay();
        Assert.assertNotNull(r, "Goblin Polka Band's ability was offered");
        SpellAbility menu = r.get(0);
        playMade(ctrl, menu, "Goblin Polka Band, two targets");
        Assert.assertNotNull(ask[0], "the seat was not asked how many creatures to target");
        Assert.assertEquals(forge.game.ability.AbilityUtils.calculateAmount(band, "TgtNum", menu), 0,
                "the menu's ability kept the count of its last activation");
        Assert.assertEquals(forge.game.ability.AbilityUtils.calculateAmount(band, "TgtNum", g.getStack().peekAbility()), 2,
                "the copy on the stack keeps the count it was activated with");
        // Its targets are "chosen at random": two of the three creatures are drawn, the seat is not asked which.
        Assert.assertEquals(g.getStack().peekAbility().getTargets().size(), 2, "two targets drawn");
        for (String q : model.prompts)
            Assert.assertFalse(q.substring(q.lastIndexOf("DECISION:")).contains("TARGETS"), "the seat was asked to pick random targets");
        resolveAll(g);
        Assert.assertTrue(rival.getCreaturesInPlay().stream().filter(Card::isTapped).count() >= 1L, "a drawn target was not tapped");
    }

    /** A spell cast by an effect pays for the count it announces: the engine routine moves the card to the stack
     *  itself, and the count stayed behind on the old card, so Taste of Paradise gained 3 life for each extra payment
     *  and paid for none (review of 0caaf698). */
    @Test
    public void aSpellCastByAnEffectPaysForTheCountItAnnounces() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card taste = card("Taste of Paradise", me, ZoneType.Hand);
        for (int i = 0; i < 8; i++) card("Forest", me, ZoneType.Battlefield);
        Script model = new Script("CHOICE: 1").on("how many times", q -> "CHOICE: " + opt(q, "2"));
        PlayerControllerLLM ctrl = seat(g, model, model);
        Assert.assertTrue(ctrl.playSaFromPlayEffect(spell(taste, me)), "cast by the effect");
        resolveAll(g);
        Assert.assertEquals(me.getLife(), 29, "3 life and 3 more for each of two payments");
        Assert.assertEquals(untappedLands(me), 0, "{3}{G} and {1}{G} twice: all eight Forests");
    }

    /** Which cards pay for the count of a spell cast by an effect is the seat's: March of Otherworldly Light cast
     *  that way with two cards to exile asks which two of three white cards (Forge's AI picked them; review of
     *  0e505ae0). */
    @Test
    public void theCardsThatPayForACountOfASpellCastByAnEffectAreTheSeats() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card march = card("March of Otherworldly Light", me, ZoneType.Hand);
        Card lions = card("Savannah Lions", me, ZoneType.Hand), knight = card("White Knight", me, ZoneType.Hand),
                hawk = card("Suntail Hawk", me, ZoneType.Hand);
        card("Plains", me, ZoneType.Battlefield);
        Card giant = card("Hill Giant", g.getPlayers().get(1), ZoneType.Battlefield);
        String[] ask = new String[1];
        Script model = new Script("CHOICE: 1").on("white cards to exile", q -> "CHOICE: " + opt(q, "2"))
                .on("Choose X", q -> "CHOICE: " + opt(q, "4"))
                .on("Choose the TARGET", choiceWith("Hill Giant"))
                .on("COST:", q -> { ask[0] = q; return picks("Savannah Lions", "Suntail Hawk").apply(q); });
        PlayerControllerLLM ctrl = seat(g, model, model);
        Assert.assertTrue(ctrl.playSaFromPlayEffect(spell(march, me)), "cast by the effect");
        resolveAll(g);
        Assert.assertNotNull(ask[0], "the seat was not asked which cards to exile");
        Assert.assertTrue(g.getCardState(lions).isInZone(ZoneType.Exile) && g.getCardState(hawk).isInZone(ZoneType.Exile),
                "the two cards the seat named were not exiled");
        Assert.assertTrue(g.getCardState(knight).isInZone(ZoneType.Hand), "White Knight was exiled though not named");
        Assert.assertTrue(g.getCardState(giant).isInZone(ZoneType.Exile), "Hill Giant (mana value 4) was not exiled");
    }

    /** What a spell cast by an effect costs besides mana is the seat's to pick, whether or not it announces a
     *  count: Village Rites cast that way sacrificed the creature Forge's AI chose (the engine routine pays with its
     *  AiCostDecision; left open by the review of 0bc7585b). */
    @Test
    public void theCostsOfASpellCastByAnEffectAreTheSeats() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card rites = card("Village Rites", me, ZoneType.Hand);
        Card bears = card("Grizzly Bears", me, ZoneType.Battlefield), giant = card("Hill Giant", me, ZoneType.Battlefield);
        card("Swamp", me, ZoneType.Battlefield);
        for (int i = 0; i < 3; i++) card("Island", me, ZoneType.Library);
        String[] ask = new String[1];
        Script model = new Script("CHOICE: 1").on("SACRIFICE", q -> { ask[0] = q; return picks("Hill Giant").apply(q); });
        PlayerControllerLLM ctrl = seat(g, model, model);
        Assert.assertTrue(ctrl.playSaFromPlayEffect(spell(rites, me)), "cast by the effect");
        resolveAll(g);
        Assert.assertNotNull(ask[0], "the seat was not asked which creature to sacrifice");
        Assert.assertTrue(g.getCardState(giant).isInZone(ZoneType.Graveyard), "the creature the seat named was not sacrificed");
        Assert.assertTrue(g.getCardState(bears).isInZone(ZoneType.Battlefield), "Grizzly Bears was sacrificed though not named");
        Assert.assertEquals(me.getCardsIn(ZoneType.Hand).size(), 2, "two cards drawn");
    }

    /** A spell the seat chose to cast by an effect is cast when the rules allow it. The engine routine first asked
     *  Forge AI's own test (ComputerUtilCost.canPayCost), which keeps mana back for a tax it expects: under Nether
     *  Void ("counter it unless that player pays {3}") a Lightning Bolt with one Mountain was refused, though casting
     *  it and not paying the {3} is legal. */
    @Test
    public void aSpellCastByAnEffectIsNotRefusedByForgeAisTaste() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        card("Nether Void", rival, ZoneType.Battlefield);
        g.getAction().checkStaticAbilities();
        Card bolt = card("Lightning Bolt", me, ZoneType.Hand);
        Card mountain = card("Mountain", me, ZoneType.Battlefield);
        Script model = new Script("CHOICE: 1").on("An effect lets you play this now", choice("Cast it"))
                .on("Choose the TARGET", choiceWith("opponent (Rival)"));
        PlayerControllerLLM ctrl = seat(g, model, model);
        Assert.assertTrue(ctrl.playSaFromPlayEffect(spell(bolt, me)), "the cast the seat chose was refused");
        Assert.assertTrue(mountain.isTapped(), "the Mountain paid for it");
        Assert.assertTrue(g.getCardState(bolt).isInZone(ZoneType.Stack), "Lightning Bolt is on the stack");
    }

    /** What a cast announces besides X and counts is asked too (the engine's announceType: a number, a creature
     *  type, an opponent; six cards). The seat's cast path skipped the step: Liquid Fire ("choose a number between 0
     *  and 5": X damage to the creature, 5 minus X to its controller) was cast with no number, always 0 and 5. */
    @Test
    public void aNumberACastAnnouncesIsTheSeats() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        card("Liquid Fire", me, ZoneType.Hand);
        for (int i = 0; i < 6; i++) card("Mountain", me, ZoneType.Battlefield);
        Card giant = card("Hill Giant", rival, ZoneType.Battlefield);
        String[] ask = new String[1];
        Script model = new Script("CHOICE: 1").on("You have priority", choiceWith("Liquid Fire"))
                .on("Choose a number", q -> { ask[0] = q; return "CHOICE: " + opt(q, "3"); })
                .on("Choose the TARGET", choiceWith("Hill Giant"));
        playAndResolve(seat(g, model, model), g, "Liquid Fire, the number 3");
        Assert.assertNotNull(ask[0], "the seat was not asked the number");
        Assert.assertEquals(optionsOf(ask[0]), Arrays.asList("0", "1", "2", "3", "4", "5"));
        Assert.assertTrue(g.getCardState(giant).isInZone(ZoneType.Graveyard), "3 damage to Hill Giant");
        Assert.assertEquals(rival.getLife(), 18, "5 minus 3 to its controller");

        // A target that depends on the type the cast announces does not hide the cast: Selective Snare ("return X
        // target creatures of the creature type of your choice") has no legal target before a type is chosen.
        Game g2 = bareGame(PhaseType.MAIN1);
        Player me2 = g2.getPlayers().get(0);
        Card snare = card("Selective Snare", me2, ZoneType.Hand);
        for (int i = 0; i < 3; i++) card("Island", me2, ZoneType.Battlefield);
        card("Raging Goblin", g2.getPlayers().get(1), ZoneType.Battlefield);
        card("Raging Goblin", g2.getPlayers().get(1), ZoneType.Battlefield);
        seat(g2, new Script("CHOICE: 1"), new Script("CHOICE: 1"));
        Assert.assertTrue(PlayerControllerLLM.enumeratePlayOptions(me2, true).spells.stream()
                .anyMatch(sa -> sa.getHostCard() == snare), "Selective Snare was hidden: its targets wait for the type");
    }

    /** The number goes with the card when an effect casts the spell (the engine routine moves the card itself), and
     *  a cast that is not made forgets it: left on the card in hand, a cancelled Liquid Fire kept "chosen number: 3"
     *  (review of d89f9b6f). */
    @Test
    public void aNumberACastAnnouncesGoesWithTheCardAndIsForgottenWithThePlay() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card fire = card("Liquid Fire", me, ZoneType.Hand);
        for (int i = 0; i < 6; i++) card("Mountain", me, ZoneType.Battlefield);
        Card giant = card("Hill Giant", rival, ZoneType.Battlefield);
        Script model = new Script("CHOICE: 1").on("An effect lets you play this now", choice("Cast it"))
                .on("Choose a number", q -> "CHOICE: " + opt(q, "4"))
                .on("Choose the TARGET", choiceWith("Hill Giant"));
        Assert.assertTrue(seat(g, model, model).playSaFromPlayEffect(spell(fire, me)), "cast by the effect");
        resolveAll(g);
        Assert.assertTrue(g.getCardState(giant).isInZone(ZoneType.Graveyard), "4 damage to Hill Giant");
        Assert.assertEquals(rival.getLife(), 19, "5 minus 4 to its controller");

        Game g2 = bareGame(PhaseType.MAIN1);
        Card fire2 = card("Liquid Fire", g2.getPlayers().get(0), ZoneType.Hand);
        SpellAbility sa = spell(fire2, g2.getPlayers().get(0));
        fire2.setChosenNumber(3);
        PlayerControllerLLM.forgetX(sa);
        Assert.assertFalse(fire2.hasChosenNumber(), "the number outlived the play it was announced for");
    }

    /** A target "chosen at random" is drawn, not picked: Scab-Clan Giant fights "target creature an opponent
     *  controls chosen at random", and the seat was asked which one (the engine's human path draws it:
     *  TargetSelection; ten cards say TargetsAtRandom). */
    @Test
    public void aTargetChosenAtRandomIsNotTheSeatsPick() {
        Set<Integer> fought = new TreeSet<>();
        for (int run = 0; run < 12; run++) {
            Game g = bareGame(PhaseType.MAIN1);
            Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
            card("Scab-Clan Giant", me, ZoneType.Hand);
            for (int i = 0; i < 6; i++) card("Taiga", me, ZoneType.Battlefield);
            List<Card> bears = new ArrayList<>();
            for (int i = 0; i < 3; i++) bears.add(card("Grizzly Bears", rival, ZoneType.Battlefield));
            Script model = new Script("CHOICE: 1").on("You have priority", choiceWith("Scab-Clan Giant"));
            playAndResolve(seat(g, model, model), g, "Scab-Clan Giant, its fight at random");
            for (String q : model.prompts)
                Assert.assertFalse(q.substring(q.lastIndexOf("DECISION:")).contains("TARGET"),
                        "the seat was asked to pick a random target: " + q.substring(q.lastIndexOf("DECISION:")));
            Assert.assertEquals(rival.getCreaturesInPlay().size(), 2, "the Giant fought exactly one of the three");
            for (int i = 0; i < 3; i++) if (!g.getCardState(bears.get(i)).isInZone(ZoneType.Battlefield)) fought.add(i);
        }
        // Drawn, not the first legal one every time: twelve draws among three all landing on one is 3 * (1/3)^12.
        Assert.assertTrue(fought.size() > 1, "twelve fights all took the same creature: " + fought);
    }


    /** A mana X with a non-mana part that pays only at some X: Osgir's "{X}, {T}, exile an artifact card with
     *  mana value X from your graveyard" is offered with only a 2-drop artifact there (it was tested at X=0 and
     *  hidden), and with mana values 0 and 2 there the ask offers exactly 0 and 2. */
    @Test
    public void aManaXWithANonManaPartIsAskedAmongThePayableValues() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        lands(me, "Mountain", "Mountain", "Mountain", "Mountain", "Mountain");
        Card osgir = card("Osgir, the Reconstructor", me, ZoneType.Battlefield);
        osgir.setSickness(false);
        card("Millstone", me, ZoneType.Graveyard);
        seat(g, new Script("CHOICE: 1"), new Script("CHOICE: 1"));
        Assert.assertTrue(PlayerControllerLLM.enumeratePlayOptions(me, true).spells.stream()
                .anyMatch(sa -> sa.getHostCard() == osgir && !sa.isSpell()), "hidden though X=2 pays it");
        card("Ornithopter", me, ZoneType.Graveyard);
        String[] xAsk = new String[1];
        Script model = new Script("CHOICE: 1").on("You have priority", choiceWith("ACTIVATE Osgir"))
                .on("Choose X", p -> { xAsk[0] = p; return "CHOICE: " + opt(p, "2"); })
                .on("Millstone", choiceWith("Millstone")).on("Mountain", choiceWith("Mountain"));
        playAndResolve(seat(g, model, model), g, "Osgir's ability, X=2");
        Assert.assertNotNull(xAsk[0], "X was asked");
        String d = xAsk[0].substring(xAsk[0].lastIndexOf("DECISION:"));
        Assert.assertTrue(d.contains("0, 2"), "the ask does not name the payable values: " + d);
        Assert.assertEquals(me.getCardsIn(ZoneType.Battlefield).stream().filter(c -> c.getName().equals("Millstone")).count(),
                2L, "two Millstone tokens were not created");
    }

    /** The untested list tests a mana X with a non-mana part at every X too, as the tested menu does: Osgir with
     *  only a 2-drop artifact in the graveyard, which the test payment is made to miss, is offered untested (it was
     *  tested at X=0 only and dropped), and with no artifact there it is not. */
    @Test
    public void aManaXWithANonManaPartIsOfferedUntestedWhenSomeXPaysTheRest() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        lands(me, "Mountain", "Mountain", "Mountain", "Mountain", "Mountain");
        Card osgir = card("Osgir, the Reconstructor", me, ZoneType.Battlefield);
        osgir.setSickness(false);
        seat(g, new Script("CHOICE: 1"), new Script("CHOICE: 1"));
        PlayerControllerLLM.TEST_UNPAYABLE = sa -> sa.getHostCard() == osgir;
        try {
            java.util.function.Predicate<SpellAbility> ability = sa -> sa.getHostCard() == osgir && !sa.isSpell();
            Assert.assertTrue(PlayerControllerLLM.enumeratePlayOptions(me, true, true).mightPay.stream()
                    .noneMatch(ability), "offered untested with no artifact to exile");
            card("Millstone", me, ZoneType.Graveyard);
            PlayerControllerLLM.PlayOptions po = PlayerControllerLLM.enumeratePlayOptions(me, true, true);
            Assert.assertTrue(po.spells.stream().noneMatch(ability), "the test payment was not made to miss it");
            Assert.assertTrue(po.mightPay.stream().anyMatch(ability), "dropped from the untested list though X=2 pays");
        } finally {
            PlayerControllerLLM.TEST_UNPAYABLE = null;
        }
    }

    /** An X that counts targets is at most the legal targets now (sweep fz11): Release the Gremlins was cast at
     *  X=1 with no artifact to target, its mana paid, and the stack refused it. With one artifact and mana for
     *  X=2 the ask stops at 1 and says why; with none X is 0 and the spell resolves. */
    @Test
    public void anXThatCountsTargetsIsCappedByTheLegalTargets() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        lands(me, "Mountain", "Mountain", "Mountain", "Mountain", "Mountain");
        card("Release the Gremlins", me, ZoneType.Hand);
        Card thopter = card("Ornithopter", g.getPlayers().get(1), ZoneType.Battlefield);
        String[] xAsk = new String[1];
        Script model = new Script("CHOICE: 1").on("You have priority", choiceWith("Release the Gremlins"))
                .on("Choose X", p -> { xAsk[0] = p; return "CHOICE: " + opt(p, "1"); })
                .on("Ornithopter", choiceWith("Ornithopter")).on("Mountain", choiceWith("Mountain"));
        playAndResolve(seat(g, model, model), g, "Release the Gremlins, X=1");
        Assert.assertNotNull(xAsk[0], "X was asked");
        String d = xAsk[0].substring(xAsk[0].lastIndexOf("DECISION:"));
        Assert.assertFalse(d.matches("(?s).*\\n\\s*\\d+\\) 2\\b.*"), "X offered beyond the one target: " + d);
        Assert.assertTrue(d.contains("legal target"), "the ask does not say the target bound: " + d);
        Assert.assertTrue(thopter.isInZone(ZoneType.Graveyard), "Ornithopter was not destroyed");

        Game g2 = bareGame(PhaseType.MAIN1);
        Player me2 = g2.getPlayers().get(0);
        lands(me2, "Mountain", "Mountain", "Mountain");
        card("Release the Gremlins", me2, ZoneType.Hand);
        Script model2 = new Script("CHOICE: 1").on("You have priority", choiceWith("Release the Gremlins"))
                .on("Choose X", p -> "CHOICE: " + opt(p, "1")).on("Mountain", choiceWith("Mountain"));
        playAndResolve(seat(g2, model2, model2), g2, "Release the Gremlins, X=0");
        Assert.assertTrue(me2.getCardsIn(ZoneType.Graveyard).anyMatch(c -> c.getName().equals("Release the Gremlins")),
                "the X=0 cast did not resolve");
    }

    /** Spree: each mode adds its cost. Two Forests pay no mode of Dance of the Tumbleweeds ({1}{G} + {1} or + {3}), so it
     *  is not offered; with three only the {1} mode is (it was chosen with two lands and the cast failed: keyword gauntlet). */
    @Test
    public void spreeModesAreOfferedOnlyWhenPayable() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        lands(me, "Forest", "Forest");
        Card dance = card("Dance of the Tumbleweeds", me, ZoneType.Hand);
        card("Forest", me, ZoneType.Library);
        seat(g, new Script("CHOICE: 1"), new Script("CHOICE: 1"));
        Assert.assertTrue(PlayerControllerLLM.enumeratePlayOptions(me, true).spells.stream()
                .noneMatch(sa -> sa.getHostCard() == dance), "offered with no payable mode");
        card("Forest", me, ZoneType.Battlefield);
        String[] modes = new String[1];
        Script model = new Script("CHOICE: 1").on("You have priority", choiceWith("Dance of the Tumbleweeds"))
                .on("MODAL SPELL", p -> { modes[0] = p; return "PICKS: 1"; }).on("Forest", choiceWith("Forest"));
        playAndResolve(seat(g, model, model), g, "Dance of the Tumbleweeds, the {1} mode");
        Assert.assertTrue(modes[0] == null || !modes[0].contains("Create an X/X"), "the unpayable {3} mode was offered: " + modes[0]);
        Assert.assertEquals(me.getCardsIn(ZoneType.Battlefield).stream().filter(Card::isLand).count(), 4L, "it fetched a land");
    }

    /** A pawprint charm's modes may total at most its {P} budget (#415): Forge's engine does not check it, only its own
     *  controllers do, which the seat replaces. Season of Loss with its {P}{P}{P} mode chosen five times (15 of 5) is
     *  refused and asked again; the seat's second, legal answer is the one cast. The question shows each mode's cost. */
    @Test
    public void aPawprintCharmsModesStayWithinItsBudget() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        lands(me, "Swamp", "Swamp", "Swamp", "Swamp", "Swamp");
        card("Grizzly Bears", me, ZoneType.Graveyard);
        card("Hill Giant", me, ZoneType.Graveyard);
        card("Season of Loss", me, ZoneType.Hand);
        List<String> asked = new ArrayList<>();
        Script model = new Script("CHOICE: 1").on("You have priority", choiceWith("Season of Loss"))
                .on("MODAL SPELL", p -> { asked.add(p); return asked.size() == 1 ? "PICKS: 3,3,3,3,3" : "PICKS: 3"; });
        playAndResolve(seat(g, model, model), g, "Season of Loss");
        Assert.assertEquals(rival.getLife(), 18, "one {P}{P}{P} mode (2 creature cards), not five");
        Assert.assertTrue(asked.size() >= 2, "the over-budget answer was asked again");
        // The card's own description has "{P}{P}{P} — " too: the option line of the decision is what this pins.
        String decision = asked.get(0).substring(asked.get(0).lastIndexOf("MODAL SPELL"));
        Assert.assertTrue(java.util.regex.Pattern.compile("(?m)^\\s*3\\) \\{P\\}\\{P\\}\\{P\\} — Each opponent")
                .matcher(decision).find(), "the option shows its {P}: " + decision);
        Assert.assertTrue(decision.contains("may total at most 5"), "the question states the budget: " + decision);
    }

    /** #417: the repeatable-mode spec carries a pawprint charm's budget three ways: a tool answer over it is refused
     *  where it is made (and the refusal is noted for the log), the Decisions bridge is told it, and it can trim to it.
     *  Any other repeatable ask's spec is unchanged. */
    @Test
    public void theModesSpecCarriesAPawprintBudget() {
        List<String> labels = List.of("{P} — sacrifice", "{P}{P} — draw", "{P}{P}{P} — lose life");
        boolean[] refused = {false};
        AnswerTool.Spec spec = PlayerControllerLLM.modesSpec(labels, 0, 5, new int[] {1, 2, 3}, 5,
                () -> refused[0] = true);
        Assert.assertEquals(spec.limit, "the picked options' {P} total at most 5");
        Assert.assertEquals(spec.weights, new int[] {1, 2, 3});
        Assert.assertEquals(spec.budget, 5);
        Assert.assertNotNull(AnswerTool.validate(spec, "{\"options\":[3,3]}").error, "6 {P} of 5");
        Assert.assertTrue(refused[0], "the refusal is noted for the log reason");
        Assert.assertNull(AnswerTool.validate(spec, "{\"options\":[3,2]}").error, "5 {P} of 5");
        AnswerTool.Spec plain = PlayerControllerLLM.modesSpec(labels, 3, 3, null, -1, () -> { });
        Assert.assertNull(plain.limit);
        Assert.assertNull(plain.weights);
        Assert.assertNull(plain.check);
    }

    /** #417: the two other defaults of a pawprint charm's modes are within its budget, and are the do-nothing option:
     *  the one taken when the seat's call budget is spent, and the one taken when the hook fails. */
    @Test
    public void aPawprintCharmsOtherDefaultsTakeNoMode() throws Exception {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        SpellAbility sa = card("Season of Loss", me, ZoneType.Hand).getFirstSpellAbility();
        List<AbilitySub> possible = forge.game.ability.effects.CharmEffect.makePossibleOptions(sa);
        Assert.assertEquals(possible.size(), 3);
        Assert.assertEquals(PlayerControllerLLM.budgetSafeDefault(sa, possible, 0, 5, true),
                Collections.emptyList(), "the hook-failure default, with readable {P} values");
        Script model = new Script("PICKS: 3,3,3,3,3");
        PlayerControllerLLM ctrl = seat(g, model, model);
        java.lang.reflect.Field calls = PlayerControllerLLM.class.getDeclaredField("smartCalls");
        calls.setAccessible(true);
        calls.setInt(ctrl, PlayerControllerLLM.SMART_BUDGET);   // the seat's call budget is spent
        Assert.assertEquals(ctrl.chooseModeForAbility(sa, possible, 0, 5, true), Collections.emptyList(),
                "the no-budget default");
        Assert.assertTrue(model.prompts.isEmpty(), "no model call once the budget is spent");
    }

    /** A repeatable charm with no {P} budget (Fiery Confluence, "choose three, the same mode more than once") is the
     *  model's: its answer is taken as given, with one ask and no refusal (the review of PR #418 caught a removed guard
     *  that refused every such answer as over a budget of -1). */
    @Test
    public void aRepeatableCharmWithNoBudgetIsTheModels() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        SpellAbility sa = card("Fiery Confluence", me, ZoneType.Hand).getFirstSpellAbility();
        sa.setActivatingPlayer(me);   // its modes have targets, which need a caster to count
        List<AbilitySub> possible = forge.game.ability.effects.CharmEffect.makePossibleOptions(sa);
        Script model = new Script("PICKS: 1,1,2");
        PlayerControllerLLM ctrl = seat(g, model, model);
        List<AbilitySub>[] got = new List[1];
        String log = LineFindingProbeTest.logOf(() -> got[0] = ctrl.chooseModeForAbility(sa, possible, 3, 3, true));
        Assert.assertEquals(got[0], List.of(possible.get(0), possible.get(0), possible.get(1)), log);
        Assert.assertFalse(log.contains("[AUTO-LEGAL] modes"), log);
        Assert.assertEquals(model.prompts.stream().filter(p -> p.contains("MODAL SPELL")).count(), 1L, "asked once");
        Assert.assertFalse(model.prompts.get(model.prompts.size() - 1).contains("Refused"), "no refusal shown");
    }

    /** Sweep fz10, g-fz02: Brokers Confluence ("choose three, you may choose the same mode more than once") with two
     *  of its three modes possible. [1,1,2] is those modes in that order, and the answer line says a number may
     *  repeat: it said only "exactly 3", the first-option fake model sent [1,2] twice and the decision was lost. */
    @Test
    public void brokersConfluenceTakesARepeatedModeAndTheAnswerLineSaysSo() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        card("Grizzly Bears", g.getPlayers().get(1), ZoneType.Battlefield);   // the phase-out mode's target
        SpellAbility sa = card("Brokers Confluence", me, ZoneType.Hand).getFirstSpellAbility();
        sa.setActivatingPlayer(me);
        List<AbilitySub> possible = forge.game.ability.effects.CharmEffect.makePossibleOptions(sa);
        Assert.assertEquals(possible.size(), 2, "proliferate and phase out; no ability to counter");
        RepeatTest.Script model = new RepeatTest.Script(x -> "{\"options\":[1,1,2]}");   // a tool-lane model
        PlayerControllerLLM ctrl = RepeatTest.seatOn(g, model);
        List<AbilitySub>[] got = new List[1];
        String log = LineFindingProbeTest.logOf(() -> got[0] = ctrl.chooseModeForAbility(sa, possible, 3, 3, true));
        Assert.assertEquals(got[0], List.of(possible.get(0), possible.get(0), possible.get(1)), log);
        Assert.assertEquals(model.prompts.size(), 1, "asked once, no refusal: " + log);
        String q = model.prompts.stream().filter(p -> p.contains("MODAL SPELL")).findFirst().orElse("");
        Assert.assertTrue(q.contains("ANSWER: call `answer` with `options`: the numbers you pick, exactly 3; the same number"
                + " may repeat.\n"), "the answer line says a number may repeat:\n" + q);
        Assert.assertFalse(log.contains("[AUTO-LEGAL] modes"), log);
    }

    /** The same Brokers Confluence ask seated under a legacy profile keeps its answer line byte for byte: the repeat
     *  sentence is the faithful framing's (legacy profiles are frozen; review of c7f55d36). */
    @Test
    public void aLegacyProfileKeepsTheOldRepeatAnswerLine() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        card("Grizzly Bears", g.getPlayers().get(1), ZoneType.Battlefield);
        SpellAbility sa = card("Brokers Confluence", me, ZoneType.Hand).getFirstSpellAbility();
        sa.setActivatingPlayer(me);
        List<AbilitySub> possible = forge.game.ability.effects.CharmEffect.makePossibleOptions(sa);
        RepeatTest.Script model = new RepeatTest.Script(x -> "{\"options\":[1,1,2]}");
        PlayerControllerLLM.TEST_PROFILE_OVERRIDE = ContextProfile.V3_COMPACT;
        PlayerControllerLLM ctrl;
        try { ctrl = RepeatTest.seatOn(g, model); } finally { PlayerControllerLLM.TEST_PROFILE_OVERRIDE = ContextProfile.V4_FAITHFUL; }
        Assert.assertNull(ctrl.observer(), "a legacy seat");
        String log = LineFindingProbeTest.logOf(() -> ctrl.chooseModeForAbility(sa, possible, 3, 3, true));
        String q = model.prompts.stream().filter(p -> p.contains("MODAL SPELL")).findFirst().orElse("");
        Assert.assertTrue(q.contains("ANSWER: call `answer` with `options`: the numbers you pick, exactly 3.\n"),
                "the legacy answer line, unchanged:\n" + q + "\n" + log);
        Assert.assertFalse(q.contains("may repeat."), "no repeat sentence on the legacy answer line:\n" + q);
        asked.clear();   // AskContract is the faithful framing's (an observation); a legacy ask has none
    }

    /** Two over-budget answers are logged as over the budget, not as an unparsed reply (#417). */
    @Test
    public void twoOverBudgetAnswersAreLoggedAsOverBudget() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        SpellAbility sa = card("Season of Loss", me, ZoneType.Hand).getFirstSpellAbility();
        List<AbilitySub> possible = forge.game.ability.effects.CharmEffect.makePossibleOptions(sa);
        Script model = new Script("PICKS: 3,3,3,3,3");
        PlayerControllerLLM ctrl = seat(g, model, model);
        String log = LineFindingProbeTest.logOf(() -> Assert.assertEquals(
                ctrl.chooseModeForAbility(sa, possible, 0, 5, true), Collections.emptyList()));
        Assert.assertTrue(log.contains("[AUTO-LEGAL] modes(repeat,over-budget)->0"), log);
    }

    /** Two over-budget answers: the modes the seat is given are the do-nothing option, none (docs/STANDARDS.md section 8),
     *  never the most modes that fit. */
    @Test
    public void twoOverBudgetAnswersTakeNoMode() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        lands(me, "Swamp", "Swamp", "Swamp", "Swamp", "Swamp");
        card("Grizzly Bears", me, ZoneType.Graveyard);
        Card bears = card("Grizzly Bears", me, ZoneType.Battlefield);
        card("Season of Loss", me, ZoneType.Hand);
        Script model = new Script("CHOICE: 1").on("You have priority", choiceWith("Season of Loss"))
                .on("MODAL SPELL", p -> "PICKS: 3,3,3,3,3");
        playAndResolve(seat(g, model, model), g, "Season of Loss");
        Assert.assertEquals(rival.getLife(), 20, "no life lost: no mode was chosen");
        Assert.assertTrue(me.getCardsIn(ZoneType.Battlefield).contains(bears), "no creature was sacrificed");
        Assert.assertTrue(me.getCardsIn(ZoneType.Graveyard).anyMatch(c -> c.getName().equals("Season of Loss")),
                "the spell was cast and resolved");
    }

    /** Escalate adds its cost for each mode beyond the first: the seat may choose as many modes as it can pay for, and no
     *  more (the random gauntlet's Borrowed Grace chose both modes with mana for one, and the cast failed to pay). */
    @Test
    public void escalateModesAreOfferedAsFarAsTheyCanBePaid() {
        for (int plains : new int[] {3, 5}) {
            Game g = bareGame(PhaseType.MAIN1);
            Player me = g.getPlayers().get(0);
            for (int i = 0; i < plains; i++) lands(me, "Plains");
            Card bears = card("Grizzly Bears", me, ZoneType.Battlefield);
            String[] modes = new String[1];
            Script model = new Script("CHOICE: 1").on("You have priority", choiceWith("Borrowed Grace"))
                    .on("MODAL SPELL", p -> { modes[0] = p; return "PICKS: 1,2"; });
            card("Borrowed Grace", me, ZoneType.Hand);
            playAndResolve(seat(g, model, model), g, "Borrowed Grace with " + plains + " Plains");
            Assert.assertTrue(me.getCardsIn(ZoneType.Graveyard).anyMatch(c -> c.getName().equals("Borrowed Grace")),
                    plains + " Plains: the cast was paid");
            Assert.assertTrue(modes[0] != null && modes[0].contains("escalate"), "the question names escalate: " + modes[0]);
            Assert.assertEquals(bears.getNetToughness(), plains == 5 ? 4 : 2, plains + " Plains: both modes only when payable");
        }
    }

    /** Cancelling a tap cost cancels the play: Station's "tap another creature" answered CANCEL in the random gauntlet,
     *  and a creature was tapped anyway, recorded as an unparsed answer. Only with the game log on: writing the
     *  decision row cleared the cancel before it was returned. So the log is on here, as in a game. */
    @Test
    public void aCancelledTapCostTapsNothing() throws Exception {
        boolean mine = !EvalLog.on();   // GoldenChecksToolTest keeps the log on for every check
        if (mine) EvalLog.initToDir(TestTmp.dir("cancel-log").toString(), 7);
        try { cancelledTapCost(); } finally { if (mine) EvalLog.closeForTest(); }
    }

    private void cancelledTapCost() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        card("Atmospheric Greenhouse", me, ZoneType.Battlefield);
        card("Grizzly Bears", me, ZoneType.Battlefield);
        card("Hill Giant", me, ZoneType.Battlefield);
        Script model = new Script("CHOICE: 1").on("You have priority", choiceWith("Station"))
                .on("you must TAP", picks("CANCEL"));
        PlayerControllerLLM ctrl = seat(g, model, model);
        List<SpellAbility> r = ctrl.chooseSpellAbilityToPlay();
        Assert.assertNotNull(r, "Station offered");
        ctrl.playChosenSpellAbility(r.get(0));   // true: the seat is asked again, with the play unpaid
        resolveAll(g);
        Assert.assertEquals(me.getCreaturesInPlay().stream().filter(Card::isTapped).count(), 0L,
                "nothing tapped: " + String.join(" | ", model.prompts.stream().map(p -> p.substring(Math.max(0, p.length() - 300))).toList()));
        Assert.assertEquals(ctrl.playsNotMade(), 0, "a cancel is the seat's own choice, not a play that failed");
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0);
    }

    /** A cast cancelled at its cost goes back to the hand (harness-epoch-70): Village Rites (sacrifice a creature) from
     *  hand, CANCEL at the sacrifice. The copied engine routine's recovery left the card in the Stack zone. The next
     *  play in the window reaches the stack: the rollback's freeze, kept for the cancelled play, held Duress back. */
    @Test
    public void aCastCancelledAtItsCostIsBackInHand() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        lands(me, "Swamp", "Swamp");
        card("Grizzly Bears", me, ZoneType.Battlefield);
        card("Hill Giant", me, ZoneType.Battlefield);
        card("Swamp", me, ZoneType.Hand);
        Card rites = card("Village Rites", me, ZoneType.Hand);
        card("Duress", me, ZoneType.Hand);
        int[] menus = {0};
        Script model = new Script("CHOICE: 1")
                .on("You have priority", p -> choiceWith(++menus[0] == 1 ? "Village Rites" : "Duress").apply(p))
                .on("Choose the TARGET", choiceWith("Rival"))
                .on(PlayerControllerLLM.COST_CANCEL_LABEL, picks(PlayerControllerLLM.COST_CANCEL_LABEL));
        PlayerControllerLLM ctrl = seat(g, model, model);
        List<SpellAbility> r = ctrl.chooseSpellAbilityToPlay();
        Assert.assertNotNull(r, "Village Rites offered");
        ctrl.playChosenSpellAbility(r.get(0));
        Assert.assertTrue(model.asked(PlayerControllerLLM.COST_CANCEL_LABEL), "the cost ask offered CANCEL");
        Assert.assertEquals(g.getCardState(rites).getZone().getZoneType(), ZoneType.Hand, "the cancelled cast's card");
        Assert.assertEquals(me.getCardsIn(ZoneType.Hand).indexOf(g.getCardState(rites)), 1, "at its old place in hand");
        Assert.assertTrue(g.getStackZone().isEmpty(), "a card left in the Stack zone");
        Assert.assertEquals(me.getCreaturesInPlay().size(), 2, "nothing sacrificed");
        Assert.assertEquals(me.getManaPool().totalMana(), 0);
        r = ctrl.chooseSpellAbilityToPlay();
        Assert.assertNotNull(r, "Duress offered");
        ctrl.playChosenSpellAbility(r.get(0));
        Assert.assertEquals(g.getStack().size(), 1, "Duress is on the stack");
        Assert.assertFalse(g.getStack().isFrozen());
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0);
    }

    /** A play the stack refused for want of a target is not offered without end in the window (pr-review of #284): rolled
     *  back, Murder is in hand with its Swamps untapped, the window unchanged. Refused, it stays, labelled (item 7: it left
     *  after two); a loop guard far above any recorded game ends the window. */
    @Test
    public void aPlayTheStackRefusedIsNotOfferedAgainInTheWindow() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        lands(me, "Swamp", "Swamp", "Swamp");
        card("Grizzly Bears", rival, ZoneType.Battlefield);
        card("Swamp", me, ZoneType.Hand);
        Card murder = card("Murder", me, ZoneType.Hand);
        Script model = new Script("CHOICE: 1").on("You have priority", choice("PASS"));
        PlayerControllerLLM ctrl = seat(g, model, model);
        Assert.assertNull(ctrl.chooseSpellAbilityToPlay(), "the seat passed");
        Assert.assertTrue(lastDecision(model).contains("Murder"), "Murder on the first menu");
        SpellAbility cast = murder.getFirstSpellAbility();   // no target set: the stack refuses it, as from a stale menu
        cast.setActivatingPlayer(me);
        ctrl.playChosenSpellAbility(cast);
        Assert.assertEquals(g.getCardState(murder).getZone().getZoneType(), ZoneType.Hand, "rolled back");
        int asked = model.prompts.size();
        ctrl.chooseSpellAbilityToPlay();
        Assert.assertEquals(model.prompts.size(), asked + 1, "the changed menu is asked");
        // Critique batch 5: a play refused once stays, labelled; refused twice in the window, it leaves.
        Assert.assertTrue(lastDecision(model).contains("this play failed a moment ago"), lastDecision(model));
        ctrl.playChosenSpellAbility(cast);
        Assert.assertEquals(g.getCardState(murder).getZone().getZoneType(), ZoneType.Hand, "rolled back again");
        ctrl.chooseSpellAbilityToPlay();
        // Item 7 (owner: a legal action is never hidden): refused twice it stays on the menu, labelled.
        Assert.assertTrue(lastDecision(model).contains(") CAST Murder"), "refused twice, still offered: " + lastDecision(model));
        // The loop guard, far above any recorded game: past it the window ends with a logged reason, unasked.
        for (int i = 2; i < PlayerControllerLLM.WINDOW_LOOP_GUARD; i++) ctrl.playChosenSpellAbility(cast);
        int before = model.prompts.size();
        Assert.assertNull(ctrl.chooseSpellAbilityToPlay(), "the window passes at the guard");
        Assert.assertEquals(model.prompts.size(), before, "not asked again past the guard");
    }

    private static String lastDecision(Recorder model) {
        String p = model.prompts.get(model.prompts.size() - 1);
        return p.substring(Math.max(0, p.lastIndexOf("DECISION:")));
    }

    /** A rollback refunds only this play's mana (pr-review of harness-epoch-70): Siege-Gang Commander's "{1}{R},
     *  Sacrifice a Goblin" activated and resolved, then activated again and cancelled at its sacrifice. The ability's
     *  own object kept the first activation's mana (the stack took a copy), and the rollback put {1}{R} in the pool. */
    @Test
    public void aCancelledActivationRefundsNoEarlierMana() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        lands(me, "Mountain", "Mountain", "Mountain", "Mountain");
        card("Siege-Gang Commander", me, ZoneType.Battlefield);
        card("Goblin Piker", me, ZoneType.Battlefield);
        card("Goblin Piker", me, ZoneType.Battlefield);
        int[] costAsks = {0};
        Script model = new Script("CHOICE: 1").on("You have priority", choiceWith("ACTIVATE Siege-Gang Commander"))
                .on("Choose the TARGET", choiceWith("Rival"))
                .on(PlayerControllerLLM.COST_CANCEL_LABEL, p -> ++costAsks[0] == 1
                        ? picks("Goblin Piker").apply(p) : picks(PlayerControllerLLM.COST_CANCEL_LABEL).apply(p));
        PlayerControllerLLM ctrl = seat(g, model, model);
        playAndResolve(ctrl, g, "Siege-Gang Commander's first activation");
        Assert.assertEquals(rival.getLife(), 18, "the first activation resolved");
        List<SpellAbility> r = ctrl.chooseSpellAbilityToPlay();
        Assert.assertNotNull(r, "the second activation offered");
        ctrl.playChosenSpellAbility(r.get(0));
        Assert.assertEquals(costAsks[0], 2, "the second activation was cancelled at its sacrifice");
        Assert.assertEquals(me.getManaPool().totalMana(), 0, "mana from the first activation refunded again");
        Assert.assertEquals(me.getCardsIn(ZoneType.Battlefield).stream().filter(c -> c.isLand() && c.isTapped()).count(), 2L,
                "the first activation's lands stay tapped");
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0);
    }

    /** Strive adds its cost for each target beyond the first: Ajani's Presence ({W}, strive {2}{W}) with two Plains may
     *  take one target, with four two. */
    @Test
    public void striveTargetsAreOfferedAsFarAsTheyCanBePaid() {
        for (int plains : new int[] {2, 4}) {
            Game g = bareGame(PhaseType.MAIN1);
            Player me = g.getPlayers().get(0);
            for (int i = 0; i < plains; i++) lands(me, "Plains");
            card("Grizzly Bears", me, ZoneType.Battlefield);
            card("Grizzly Bears", me, ZoneType.Battlefield);
            card("Ajani's Presence", me, ZoneType.Hand);
            String[] ask = new String[1];
            Script model = new Script("CHOICE: 1").on("You have priority", choiceWith("Ajani's Presence"))
                    .on("TARGETS", p -> { ask[0] = p; return p.contains("pick 0 to 2") ? "PICKS: 1,2" : "PICKS: 1"; });
            playAndResolve(seat(g, model, model), g, "Ajani's Presence with " + plains + " Plains");
            Assert.assertTrue(me.getCardsIn(ZoneType.Graveyard).anyMatch(c -> c.getName().equals("Ajani's Presence")), plains + " Plains: cast");
            Assert.assertTrue(ask[0] != null && ask[0].contains("strive"), "the question names strive: " + ask[0]);
            Assert.assertTrue(ask[0].contains(plains == 4 ? "pick 0 to 2" : "pick 0 to 1"), plains + " Plains: the bound: " + ask[0]);
            Assert.assertEquals(me.getCreaturesInPlay().stream().filter(c -> c.getNetPower() == 3).count(), plains == 4 ? 2L : 1L,
                    plains + " Plains: two targets only when payable");
        }
    }

    /** Conspire is paid by tapping two untapped creatures that share a colour with the spell: with none to tap it is
     *  not offered, and the cast goes ahead (the random gauntlet's Burn Trail was answered "pay it" with no creature to
     *  tap, and the whole cast failed); with two, the seat is asked. */
    @Test
    public void aKeywordCostIsOfferedOnlyWhenItCanBePaid() {
        for (boolean goblins : new boolean[] {false, true}) {
            Game g = bareGame(PhaseType.MAIN1);
            Player me = g.getPlayers().get(0);
            lands(me, "Mountain", "Mountain", "Mountain", "Mountain");
            if (goblins) { card("Raging Goblin", me, ZoneType.Battlefield); card("Raging Goblin", me, ZoneType.Battlefield); }
            card("Burn Trail", me, ZoneType.Hand);
            Script model = new Script("CHOICE: 1").on("You have priority", choiceWith("Burn Trail")).on("Conspire", choice("Pay"));
            playAndResolve(seat(g, model, model), g, "Burn Trail, goblins=" + goblins);
            Assert.assertTrue(me.getCardsIn(ZoneType.Graveyard).anyMatch(c -> c.getName().equals("Burn Trail")), "goblins=" + goblins + ": cast");
            boolean asked = model.prompts.stream().anyMatch(p -> p.contains("Conspire"));
            Assert.assertEquals(asked, goblins, "conspire asked only when two creatures can pay it");
            Assert.assertEquals(me.getCreaturesInPlay().stream().filter(Card::isTapped).count(), goblins ? 2L : 0L, "the goblins paid it");
        }
        // Squad may be paid any number of times (the engine's range is Integer.MAX_VALUE): only the times the mana covers
        // are offered. A random answer of 1,212,328,817 squads hung the payment and ran the game out of heap.
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        lands(me, "Forest", "Forest", "Forest", "Forest", "Forest");
        card("Galadhrim Brigade", me, ZoneType.Hand);
        String[] squad = new String[1];
        Script model = new Script("CHOICE: 1").on("You have priority", choiceWith("Galadhrim Brigade"))
                .on("Squad", p -> { squad[0] = p; return "CHOICE: 1"; });
        playAndResolve(seat(g, model, model), g, "Galadhrim Brigade with squad");
        Assert.assertNotNull(squad[0], "squad asked");
        // Once or not at all is asked as pay or not (critique P31).
        Assert.assertTrue(squad[0].contains("1) Pay {1}{G}") && squad[0].contains("2) Do not pay") && !squad[0].contains("3) "),
                "five Forests pay the {2}{G} and one {1}{G} squad: pay it once or not: " + squad[0]);
        Assert.assertEquals(me.getCreaturesInPlay().stream().filter(c -> c.getName().equals("Galadhrim Brigade")).count(), 2L, "one squad copy");
    }

    /** Convoke with a mana creature: Llanowar Elves taps for convoke, so it is not a mana source left for the rest, and
     *  keeping a land untapped is not offered when nothing is spare (the keyword gauntlet's Angel of Salvation kept a
     *  land, counted the convoking Elves as mana, and failed to pay). */
    @Test
    public void aConvokingCreatureIsNotAlsoAManaSource() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        lands(me, "Plains", "Plains", "Plains", "Plains", "Plains", "Forest");
        card("Llanowar Elves", me, ZoneType.Battlefield);
        card("Grizzly Bears", me, ZoneType.Battlefield);
        card("Angel of Salvation", me, ZoneType.Hand);
        Script model = new Script("CHOICE: 1").on("You have priority", choiceWith("Angel of Salvation"))
                .on("CONVOKE", picks("Llanowar Elves", "Grizzly Bears"))
                .on("Which should stay untapped", picks("Plains"))
                .on("prevent", p -> "PICKS: NONE");
        playAndResolve(seat(g, model, model), g, "Angel of Salvation, convoked");
        Assert.assertTrue(has(me, ZoneType.Battlefield, "Angel of Salvation"), "cast with six lands and two convoking creatures");
        // The gauntlet's board: eight lands, only two of them Plains for its {W}{W}, and two creatures that are not white.
        // Keeping a Plains untapped leaves {W}{W} unpayable, whatever convokes.
        g = bareGame(PhaseType.MAIN1);
        me = g.getPlayers().get(0);
        lands(me, "Plains", "Plains", "Island", "Island", "Swamp", "Swamp", "Mountain", "Forest");
        card("Grizzly Bears", me, ZoneType.Battlefield);
        card("Hill Giant", me, ZoneType.Battlefield);
        card("Angel of Salvation", me, ZoneType.Hand);
        model = new Script("CHOICE: 1").on("You have priority", choiceWith("Angel of Salvation"))
                .on("CONVOKE", picks("Grizzly Bears", "Hill Giant"))
                .on("Which should stay untapped", picks("Plains"))
                .on("prevent", p -> "PICKS: NONE");
        playAndResolve(seat(g, model, model), g, "Angel of Salvation, a Plains asked to stay up");
        Assert.assertTrue(has(me, ZoneType.Battlefield, "Angel of Salvation"), "cast: the Plains could not stay up");
        // Six lands for {6}{W}{W}: both creatures must convoke. Convoking none is asked again with the reason, then
        // both convoke (the gauntlet's seat convoked fewer than its kept land assumed, and the payment failed).
        g = bareGame(PhaseType.MAIN1);
        me = g.getPlayers().get(0);
        lands(me, "Plains", "Plains", "Island", "Swamp", "Mountain", "Forest");
        card("Grizzly Bears", me, ZoneType.Battlefield);
        card("Hill Giant", me, ZoneType.Battlefield);
        card("Angel of Salvation", me, ZoneType.Hand);
        model = new Script("CHOICE: 1").on("You have priority", choiceWith("Angel of Salvation"))
                .on("CONVOKE", p -> "PICKS: NONE").on("prevent", p -> "PICKS: NONE");
        playAndResolve(seat(g, model, model), g, "Angel of Salvation, convoke declined");
        Assert.assertTrue(has(me, ZoneType.Battlefield, "Angel of Salvation"), "cast: the creatures convoked when nothing else could pay");
        Assert.assertTrue(model.prompts.stream().anyMatch(q -> q.contains("the rest cannot be paid")), "asked again with the reason");
    }

    /** A legal option is the model's to take (owner, 2026-10-17): Goblin Bombardment aimed at the seat's only creature
     *  may sacrifice that creature (the ability then has no target). The candidates left out the targets (a Forge AI
     *  filter), so the payment failed (harness acceptance random canary). */
    @Test
    public void aCostMayPayWithTheAbilitysOwnTarget() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        card("Goblin Bombardment", me, ZoneType.Battlefield);
        card("Grizzly Bears", me, ZoneType.Battlefield);
        Script model = new Script("CHOICE: 1").on("You have priority", choiceWith("ACTIVATE Goblin Bombardment"))
                .on("Choose the TARGET", choiceWith("Grizzly Bears"));
        playAndResolve(seat(g, model, model), g, "Goblin Bombardment at its own sacrifice");
        Assert.assertTrue(has(me, ZoneType.Graveyard, "Grizzly Bears"), "the targeted creature paid the cost");
        Assert.assertEquals(rival.getLife(), 20, "no damage: its target is gone");
    }

    /** Crew: which creatures, the seat's. Hill Giant crews Smuggler's Copter when the seat says so (Forge's AI chose,
     *  and would not tap a creature it valued above the vehicle). */
    @Test
    public void whoCrewsIsTheSeats() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card copter = card("Smuggler's Copter", me, ZoneType.Battlefield);
        Card giant = card("Hill Giant", me, ZoneType.Battlefield);
        Card bears = card("Grizzly Bears", me, ZoneType.Battlefield);
        Script model = new Script("CHOICE: 1").on("You have priority", choiceWith("Crew"))
                .on("total power 1 or more", picks("Hill Giant"));
        playAndResolve(seat(g, model, model), g, "Smuggler's Copter crewed");
        Assert.assertTrue(giant.isTapped(), "the Giant crewed");
        Assert.assertFalse(bears.isTapped(), "the Bears did not");
        Assert.assertTrue(copter.isCreature(), "the Copter is a creature");
    }

    /** Second review of 2026-12-20, item 1: a lost crew answer cancels the play as every other lost cost answer does.
     *  The total-power path never checked it: the lost row was written, an empty pick came back, and the crew was
     *  asked again (two LOST rows when both were lost). Now: one LOST row, no second ask, nothing tapped. */
    @Test
    public void aLostCrewAnswerCancelsThePlayWithOneRow() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card copter = card("Smuggler's Copter", me, ZoneType.Battlefield);
        Card giant = card("Hill Giant", me, ZoneType.Battlefield);
        Card bears = card("Grizzly Bears", me, ZoneType.Battlefield);
        int[] asks = {0};
        Script model = new Script("CHOICE: 1").on("You have priority", choiceWith("Crew"))
                .on("total power 1 or more", p -> { asks[0]++; return "PICKS: 9"; });
        PlayerControllerLLM ctrl = seat(g, model, model);
        List<SpellAbility> r = ctrl.chooseSpellAbilityToPlay();
        Assert.assertNotNull(r, "the crew was offered");
        int notMade = ctrl.playsNotMade();
        String log = LineFindingProbeTest.logOf(() -> ctrl.playChosenSpellAbility(r.get(0)));
        Assert.assertEquals(asks[0], 2, "the lost crew answer was asked again (one ask, its reminder): " + log);
        Assert.assertEquals(log.split("->cancel play", -1).length - 1, 1, log);
        Assert.assertFalse(log.contains("power short"), log);
        Assert.assertFalse(giant.isTapped() || bears.isTapped(), "nothing was tapped: " + log);
        Assert.assertEquals(g.getStack().size(), 0, "nothing was activated: " + log);
        Assert.assertFalse(copter.isCreature(), "the Copter was not crewed");
        Assert.assertEquals(ctrl.playsNotMade(), notMade + 1, "the play is counted as not made: " + log);
    }

    /** Second review of 2026-12-20, item 1: the lost-cost flag ends with the play routine. A lost first crew answer
     *  with an answered second ask paid the crew and left the flag set, so a later "unless you discard a card"
     *  payment the seat answered properly was refused as lost. Shown through behaviour: after the play (cancelled
     *  now), the effect's discard is paid; and after a play that succeeded too. */
    @Test
    public void aLaterEffectCostIsPaidAfterALostCrewAnswer() {
        for (boolean loseFirst : new boolean[] {true, false}) {
            Game g = bareGame(PhaseType.MAIN1);
            Player me = g.getPlayers().get(0);
            card("Smuggler's Copter", me, ZoneType.Battlefield);
            card("Hill Giant", me, ZoneType.Battlefield);
            card("Grizzly Bears", me, ZoneType.Battlefield);
            card("Llanowar Elves", me, ZoneType.Hand);
            Card growth = card("Giant Growth", me, ZoneType.Hand);
            int[] asks = {0};
            Script model = new Script("CHOICE: 1").on("You have priority", choiceWith("Crew"))
                    .on("total power 1 or more", p -> asks[0]++ < 2 && loseFirst ? "PICKS: 9" : picks("Hill Giant").apply(p))
                    .on("to prevent this", choice("Pay")).on("DISCARD", picks("Giant Growth"));
            PlayerControllerLLM ctrl = seat(g, model, model);
            List<SpellAbility> r = ctrl.chooseSpellAbilityToPlay();
            Assert.assertNotNull(r, "the crew was offered");
            String log = LineFindingProbeTest.logOf(() -> ctrl.playChosenSpellAbility(r.get(0)));
            resolveAll(g);
            Card bolt = card("Lightning Bolt", me, ZoneType.Hand);
            LineFindingProbeTest.rivalCasts(g, "Force Spike", bolt);
            SpellAbility spike = g.getStack().peekAbility();
            boolean paid = ctrl.payCostToPreventEffect(new forge.game.cost.Cost("Discard<1/Card>", false), spike, false, null);
            Assert.assertTrue(paid, "loseFirst=" + loseFirst + ": the answered discard was not paid: " + log);
            Assert.assertTrue(growth.isInZone(ZoneType.Graveyard), "loseFirst=" + loseFirst + ": Giant Growth discarded");
        }
    }

    /** A companion in the command zone (set up as the engine does at game start) can be put into hand for {3} at sorcery
     *  speed: the special action is on the menu and works. */
    @Test
    public void aCompanionIsPutIntoHandFromTheMenu() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        lands(me, "Island", "Island", "Swamp");
        Card gyruda = card("Gyruda, Doom of Depths", me, ZoneType.Command);
        me.getZone(ZoneType.Command).add(Player.createCompanionEffect(gyruda));
        g.getAction().checkStaticAbilities();
        Script model = new Script("CHOICE: 1").on("You have priority", choiceWith("Companion"));
        playAndResolve(seat(g, model, model), g, "Gyruda put into hand");
        Assert.assertTrue(has(me, ZoneType.Hand, "Gyruda, Doom of Depths"), "the companion is in hand");
    }

    /** Floating mana is legal: with a spell to cast, the menu also offers each kind of land's mana ability once, and the
     *  seat may tap one for mana (it then floats). A window with only a land's mana to float is passed without asking;
     *  floating that changes the game (a creature tapped, a trigger on the tap) is a legal play and is asked. */
    @Test
    public void floatingManaIsOnTheMenu() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        lands(me, "Mountain", "Mountain", "Island");
        card("Lightning Bolt", me, ZoneType.Hand);
        String[] menu = new String[1];
        Script model = new Script("CHOICE: 1").on("You have priority", p -> { menu[0] = p; return choiceWith("ACTIVATE Mountain").apply(p); });
        PlayerControllerLLM ctrl = seat(g, model, model);
        List<SpellAbility> r = ctrl.chooseSpellAbilityToPlay();
        Assert.assertNotNull(r);
        playMade(ctrl, r.get(0), "the Mountain's mana");
        Assert.assertEquals(me.getManaPool().totalMana(), 1, "{R} floats");
        Assert.assertEquals(menu[0].split("ACTIVATE Mountain", -1).length - 1, 1, "one option per kind of land: " + menu[0]);
        Assert.assertTrue(menu[0].contains("ACTIVATE Island"), "the Island too");
        // Only mana to float: no ask.
        g = bareGame(PhaseType.MAIN1);
        me = g.getPlayers().get(0);
        lands(me, "Mountain");
        Script quiet = new Script("CHOICE: 1");
        Assert.assertNull(seat(g, quiet, quiet).chooseSpellAbilityToPlay(), "passed");
        Assert.assertTrue(quiet.prompts.isEmpty(), "not asked");
        // Llanowar Elves tapped can no longer block; Manabarbs deals damage on the tap: both are the seat's to weigh.
        for (String[] board : new String[][] {{"Llanowar Elves", null}, {"Mountain", "Manabarbs"}}) {
            g = bareGame(PhaseType.MAIN1);
            me = g.getPlayers().get(0);
            lands(me, board[0]);
            if (board[1] != null) card(board[1], g.getPlayers().get(1), ZoneType.Battlefield);
            Script asked = new Script("CHOICE: 1");
            seat(g, asked, asked).chooseSpellAbilityToPlay();
            Assert.assertFalse(asked.prompts.isEmpty(), "asked: " + String.join(", ", board[0], String.valueOf(board[1])));
        }
    }

    @Test
    public void disturbCastsTheBackFace() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        lands(me, "Plains", "Plains");
        card("Grizzly Bears", me, ZoneType.Battlefield);
        card("Lunarch Veteran", me, ZoneType.Graveyard);
        Script model = new Script("CHOICE: 1").on("You have priority", choiceWith("(Disturb)"));
        playAndResolve(seat(g, model, model), g, "Lunarch Veteran's disturb");
        Assert.assertTrue(me.getCardsIn(ZoneType.Battlefield).stream().anyMatch(c -> c.getName().equals("Luminous Phantom")),
                "its back face is on the battlefield: " + me.getCardsIn(ZoneType.Battlefield));
    }

    @Test
    public void kickerIsTheSeatsOptionalCost() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        lands(me, "Mountain", "Mountain", "Mountain", "Mountain", "Mountain");
        card("Burst Lightning", me, ZoneType.Hand);
        Script model = new Script("CHOICE: 1").on("You have priority", choiceWith("Burst Lightning"))
                .on("optional additional costs", p -> "PICKS: 1").on("Choose the TARGET", choiceWith("Rival"));
        playAndResolve(seat(g, model, model), g, "Burst Lightning, kicked");
        Assert.assertEquals(rival.getLife(), 20 - 4, "kicked: 4 damage");
    }

    @Test
    public void buybackReturnsTheSpell() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        lands(me, "Island", "Island", "Island", "Island", "Island", "Island");
        card("Capsize", me, ZoneType.Hand);
        card("Grizzly Bears", rival, ZoneType.Battlefield);
        Script model = new Script("CHOICE: 1").on("You have priority", choiceWith("Capsize"))
                .on("optional additional costs", p -> "PICKS: 1").on("Choose the TARGET", choiceWith("Grizzly Bears"));
        playAndResolve(seat(g, model, model), g, "Capsize with buyback");
        Assert.assertTrue(has(rival, ZoneType.Hand, "Grizzly Bears"), "the Bears were bounced");
        Assert.assertTrue(has(me, ZoneType.Hand, "Capsize"), "bought back");
    }

    /** Entwine is offered only when the whole cast stays payable: with 7 lands for 8 mana it is not asked at all. */
    @Test
    public void entwineIsNotOfferedWhenTheWholeCastIsUnaffordable() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        lands(me, "Forest", "Forest", "Forest", "Forest", "Forest", "Forest", "Forest");
        card("Rude Awakening", me, ZoneType.Hand);
        Script model = new Script("CHOICE: 1").on("You have priority", choiceWith("Rude Awakening"))
                .on("optional additional costs", p -> "PICKS: 1");
        playAndResolve(seat(g, model, model), g, "Rude Awakening, unentwined");
        Assert.assertTrue(model.prompts.stream().noneMatch(q -> q.contains("optional additional costs")), "entwine was offered");
        Assert.assertTrue(has(me, ZoneType.Graveyard, "Rude Awakening"), "it was cast");
    }

    @Test
    public void entwineChoosesBothModes() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        lands(me, "Forest", "Forest", "Forest", "Forest", "Forest", "Forest", "Forest", "Forest");
        card("Rude Awakening", me, ZoneType.Hand);
        Script model = new Script("CHOICE: 1").on("You have priority", choiceWith("Rude Awakening"))
                .on("optional additional costs", p -> "PICKS: 1");
        playAndResolve(seat(g, model, model), g, "Rude Awakening, entwined");
        long untapped = me.getCardsIn(ZoneType.Battlefield).stream().filter(c -> c.isLand() && !c.isTapped()).count();
        long animated = me.getCardsIn(ZoneType.Battlefield).stream().filter(c -> c.isLand() && c.isCreature()).count();
        Assert.assertEquals(untapped, 8, "untap mode");
        Assert.assertEquals(animated, 8, "animate mode");
    }

    @Test
    public void retraceCastsFromTheGraveyardByDiscardingALand() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        lands(me, "Swamp");
        card("Raven's Crime", me, ZoneType.Graveyard);
        card("Swamp", me, ZoneType.Hand);
        card("Ponder", rival, ZoneType.Hand);
        Script model = new Script("CHOICE: 1").on("You have priority", choiceWith("Raven's Crime")).on("Choose the TARGET", choiceWith("Rival"));
        playAndResolve(seat(g, model, model), g, "Raven's Crime by retrace");
        Assert.assertTrue(has(me, ZoneType.Graveyard, "Swamp"), "a land was discarded to retrace");
        Assert.assertTrue(has(rival, ZoneType.Graveyard, "Ponder"), "the rival discarded");
    }

    @Test
    public void jumpStartCastsFromTheGraveyardByDiscarding() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        lands(me, "Island", "Island", "Island", "Island");
        card("Chemister's Insight", me, ZoneType.Graveyard);
        card("Ponder", me, ZoneType.Hand);
        for (int i = 0; i < 3; i++) card("Island", me, ZoneType.Library);
        Script model = new Script("CHOICE: 1").on("You have priority", choiceWith("Chemister's Insight"));
        playAndResolve(seat(g, model, model), g, "Chemister's Insight by jump-start");
        Assert.assertTrue(has(me, ZoneType.Exile, "Chemister's Insight"), "jump-started: exiled after");
        Assert.assertEquals(me.getCardsIn(ZoneType.Hand).size(), 2, "discarded one, drew two");
    }

    @Test
    public void spectacleAfterTheRivalLostLife() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        lands(me, "Mountain");
        card("Skewer the Critics", me, ZoneType.Hand);
        rival.loseLife(1, false, false, null);
        Script model = new Script("CHOICE: 1").on("You have priority", choiceWith("(Spectacle)")).on("Choose the TARGET", choiceWith("Rival"));
        playAndResolve(seat(g, model, model), g, "Skewer's spectacle");
        Assert.assertEquals(rival.getLife(), 19 - 3);
    }

    @Test
    public void madnessCastsTheDiscardedCard() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        lands(me, "Mountain");
        card("Wild Mongrel", me, ZoneType.Battlefield);
        card("Fiery Temper", me, ZoneType.Hand);
        Script model = new Script("CHOICE: 1").on("You have priority", choiceWith("Wild Mongrel"))
                .on("Choose the TARGET", choiceWith("Rival"));
        playAndResolve(seat(g, model, model), g, "Wild Mongrel's discard");
        Assert.assertEquals(rival.getLife(), 17, "Fiery Temper was cast for its madness cost: " + model.prompts.stream()
                .map(q -> q.substring(q.lastIndexOf("DECISION:"), Math.min(q.length(), q.lastIndexOf("DECISION:") + 200))).collect(java.util.stream.Collectors.toList()));
        Assert.assertTrue(has(me, ZoneType.Graveyard, "Fiery Temper"));
    }

    @Test
    public void mutateMergesOntoTheSeatsCreature() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        lands(me, "Forest", "Forest", "Forest");
        card("Grizzly Bears", me, ZoneType.Battlefield);
        card("Gemrazer", me, ZoneType.Hand);
        Script model = new Script("CHOICE: 1").on("You have priority", choiceWith("(Mutate)"))
                .on("Choose the TARGET", choiceWith("Grizzly Bears"));
        playAndResolve(seat(g, model, model), g, "Gemrazer's mutate");
        Assert.assertEquals(me.getCreaturesInPlay().size(), 1, "one merged creature");
        Assert.assertEquals(me.getCreaturesInPlay().get(0).getMergedCards().size(), 2, "Gemrazer merged with the Bears");
    }

    @Test
    public void surgeAfterAnotherSpell() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        lands(me, "Mountain", "Mountain", "Mountain");
        card("Lightning Bolt", me, ZoneType.Hand);
        card("Boulder Salvo", me, ZoneType.Hand);
        card("Grizzly Bears", rival, ZoneType.Battlefield);
        card("Craw Wurm", rival, ZoneType.Battlefield);
        String[] next = {"Lightning Bolt"};
        Script model = new Script("CHOICE: 1").on("You have priority", p -> choiceWith(next[0]).apply(p))
                .on("Choose the TARGET for Lightning Bolt", choiceWith("Grizzly Bears"))
                .on("Choose the TARGET for Boulder Salvo", choiceWith("Craw Wurm"));
        PlayerControllerLLM ctrl = seat(g, model, model);
        playAndResolve(ctrl, g, "Lightning Bolt");
        next[0] = "(Surge)";
        playAndResolve(ctrl, g, "Boulder Salvo's surge");
        Assert.assertFalse(has(rival, ZoneType.Battlefield, "Craw Wurm"), "the surged Salvo dealt 4 to the Wurm");
    }

    @Test
    public void multikickerCountIsTheSeats() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        lands(me, "Plains", "Plains", "Plains", "Plains", "Plains", "Plains", "Plains");
        card("Apex Hawks", me, ZoneType.Hand);
        Script model = new Script("CHOICE: 1").on("You have priority", choiceWith("Apex Hawks"))
                .on("Multikicker", p -> {   // seven Plains pay {2}{W} and two {1}{W} kicks: 0, 1 or 2 offered
                    Assert.assertTrue(p.contains("3) 2") && !p.contains("4) 3"), "only the payable kicks: " + p);
                    return "CHOICE: " + opt(p, "2");
                })
                .on("Every integer", p -> "NUMBER: 2");
        playAndResolve(seat(g, model, model), g, "Apex Hawks, kicked twice");
        Card h = me.getCardsIn(ZoneType.Battlefield).stream().filter(c -> c.getName().equals("Apex Hawks")).findFirst().orElse(null);
        Assert.assertNotNull(h, "Apex Hawks was cast");
        Assert.assertEquals(h.getCounters(forge.game.card.CounterEnumType.P1P1), 2, "kicked twice: two counters");
    }

    @Test
    public void bargainSacrificesAnArtifact() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        lands(me, "Mountain");
        card("Ornithopter", me, ZoneType.Battlefield);
        card("Torch the Tower", me, ZoneType.Hand);
        card("Hill Giant", rival, ZoneType.Battlefield);
        Script model = new Script("CHOICE: 1").on("You have priority", choiceWith("Torch the Tower"))
                .on("optional additional costs", p -> "PICKS: 1").on("Choose the TARGET", choiceWith("Hill Giant"));
        playAndResolve(seat(g, model, model), g, "Torch the Tower, bargained");
        Assert.assertTrue(has(me, ZoneType.Graveyard, "Ornithopter"), "bargained: the Ornithopter was sacrificed");
        Assert.assertFalse(has(rival, ZoneType.Battlefield, "Hill Giant"), "bargained: 3 damage killed the 3/3");
    }

    @Test
    public void offeringSacrificesAnArtifact() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        lands(me, "Mountain", "Mountain", "Mountain", "Mountain", "Mountain", "Mountain");
        card("Wurmcoil Engine", me, ZoneType.Battlefield);
        card("Blast-Furnace Hellkite", me, ZoneType.Hand);
        Script model = new Script("CHOICE: 1").on("You have priority", choiceWith("(Offering)"));
        playAndResolve(seat(g, model, model), g, "Hellkite by offering");
        Assert.assertTrue(has(me, ZoneType.Battlefield, "Blast-Furnace Hellkite"), "cast by offering");
        Assert.assertTrue(has(me, ZoneType.Graveyard, "Wurmcoil Engine"), "the artifact was sacrificed");
    }

    /** Foretell from hand (the special action), then on a later turn the foretold cast from exile. The later turn is
     *  stood in for by marking the exile as one turn earlier (the engine's rule is enteredThisTurn). */
    @Test
    public void foretellThenCastTheForetoldCard() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        lands(me, "Island", "Island", "Island", "Island");
        card("Saw It Coming", me, ZoneType.Hand);
        Script model = new Script("CHOICE: 1").on("You have priority", choiceWith("Saw It Coming"));
        PlayerControllerLLM ctrl = seat(g, model, model);
        playAndResolve(ctrl, g, "foretelling Saw It Coming");
        Card foretold = me.getCardsIn(ZoneType.Exile).stream().filter(Card::isForetold).findFirst().orElse(null);
        Assert.assertNotNull(foretold, "foretold: exiled face down");
        for (Card l : me.getCardsIn(ZoneType.Battlefield)) l.setTapped(false);
        foretold.setTurnInZone(g.getPhaseHandler().getTurn() - 1);
        LineFindingProbeTest.rivalCasts(g, "Ponder", null);
        Script cast = new Script("CHOICE: 1").on("You have priority", choiceWith("(Foretold)"));
        PlayerControllerLLM ctrl2 = seat(g, cast, cast);
        playAndResolve(ctrl2, g, "the foretold Saw It Coming");
        Assert.assertTrue(cast.prompts.stream().noneMatch(q -> q.contains("Saw It Coming 2/2")), "a face-down counterspell named as a 2/2");
        Assert.assertTrue(has(rival, ZoneType.Graveyard, "Ponder"), "Ponder was countered");
        Assert.assertTrue(has(me, ZoneType.Graveyard, "Saw It Coming"));
    }

    /** Plot from hand (the special action), then on a later turn the plotted cast, free, at sorcery speed. */
    @Test
    public void plotThenCastThePlottedCardFree() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        lands(me, "Forest", "Forest");
        card("Aloe Alchemist", me, ZoneType.Hand);
        Script model = new Script("CHOICE: 1").on("You have priority", choiceWith("ACTIVATE Aloe Alchemist"));
        PlayerControllerLLM ctrl = seat(g, model, model);
        playAndResolve(ctrl, g, "plotting Aloe Alchemist");
        Card plotted = me.getCardsIn(ZoneType.Exile).stream().filter(c -> c.getName().equals("Aloe Alchemist")).findFirst().orElse(null);
        Assert.assertNotNull(plotted, "plotted: exiled");
        for (Card l : me.getCardsIn(ZoneType.Battlefield)) l.setTapped(true);   // free: no mana needed
        plotted.setTurnInZone(g.getPhaseHandler().getTurn() - 1);
        Script cast = new Script("CHOICE: 1").on("You have priority", choiceWith("Aloe Alchemist"));
        playAndResolve(seat(g, cast, cast), g, "the plotted Aloe Alchemist");
        Assert.assertTrue(has(me, ZoneType.Battlefield, "Aloe Alchemist"), "cast from exile without paying");
    }

    /** An "up to" cost reduction (Mana Matrix) is the seat's choice when it pays, and is not asked while the menu and
     *  the hand are priced: an ask inside a snapshot build re-enters the snapshot (issue #225). */
    @Test
    public void anUpToCostReductionIsAskedWhenPayingNotWhilePricing() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        lands(me, "Island", "Island");
        card("Mana Matrix", me, ZoneType.Battlefield);
        card("Fact or Fiction", me, ZoneType.Hand);
        for (int i = 0; i < 5; i++) card("Island", me, ZoneType.Library);
        Script model = new Script("CHOICE: 1").on("You have priority", choiceWith("Fact or Fiction"))
                .on("reduce the cost by", choice("2"));
        PlayerControllerLLM ctrl = seat(g, model, model);
        List<SpellAbility> r = ctrl.chooseSpellAbilityToPlay();
        Assert.assertNotNull(r, "Fact or Fiction was offered at the reduced cost");
        Assert.assertTrue(model.prompts.stream().noneMatch(q -> q.contains("reduce the cost by")), "a reduction was asked while pricing");
        playMade(ctrl, r.get(0), "the cast");
        Assert.assertTrue(model.prompts.stream().anyMatch(q -> q.contains("reduce the cost by")), "the reduction was the seat's when paying");
        Assert.assertTrue(me.getCardsIn(ZoneType.Battlefield).stream().filter(Card::isLand).allMatch(Card::isTapped), "paid with the two Islands");
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0);
    }

    /** A damage assignment order already declared (overrideOrder false: the legacy order) is followed, not asked again:
     *  an answer in another order would assign damage against the order the engine holds (issue #224). */
    @Test
    public void aDeclaredDamageOrderIsFollowedNotAskedAgain() {
        Game g = bareGame(PhaseType.COMBAT_DAMAGE);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card attacker = card("Craw Wurm", me, ZoneType.Battlefield);
        Card first = card("Grizzly Bears", rival, ZoneType.Battlefield), second = card("Llanowar Elves", rival, ZoneType.Battlefield);
        Script model = new Script("CHOICE: 1").on("COMBAT DAMAGE ASSIGNMENT", p -> "PICKS: 2,1");
        PlayerControllerLLM ctrl = seat(g, model, model);
        Map<Card, Integer> r = ctrl.assignCombatDamage(attacker, new CardCollection(java.util.Arrays.asList(first, second)), null, 6, rival, false);
        Assert.assertTrue(model.prompts.stream().noneMatch(q -> q.contains("COMBAT DAMAGE ASSIGNMENT")), "the declared order was asked again");
        Assert.assertTrue(r.get(first) >= 2, "lethal to the first in the declared order: " + r);
        Assert.assertEquals(r.values().stream().mapToInt(Integer::intValue).sum(), 6);
        // With damage divided as the attacker chooses (overrideOrder true), the amounts are the seat's.
        Script free2 = new Script("CHOICE: 1").on("COMBAT DAMAGE ASSIGNMENT", p -> "ALLOC: 0, 1");
        Map<Card, Integer> free = seat(g, free2, free2).assignCombatDamage(attacker, new CardCollection(java.util.Arrays.asList(first, second)), null, 1, rival, true);
        Assert.assertTrue(free2.prompts.stream().anyMatch(q -> q.contains("COMBAT DAMAGE ASSIGNMENT")), "a free split is asked");
        Assert.assertEquals(free.get(second), Integer.valueOf(1), "the seat put its 1 damage on the Elves: " + free);
    }

    @Test
    public void bothKickerCostsAreTheSeats() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        lands(me, "Tropical Island", "Tropical Island", "Bayou", "Bayou", "Bayou", "Bayou", "Bayou", "Bayou");
        card("Ana Battlemage", me, ZoneType.Hand);
        card("Grizzly Bears", rival, ZoneType.Battlefield);
        for (int i = 0; i < 3; i++) card("Ponder", rival, ZoneType.Hand);
        Script model = new Script("CHOICE: 1").on("You have priority", choiceWith("Ana Battlemage"))
                .on("optional additional costs", p -> "PICKS: 1,2")
                .on("Choose the TARGET", p -> p.contains("Tap target untapped creature") ? choiceWith("Grizzly Bears").apply(p) : choiceWith("Rival").apply(p));
        playAndResolve(seat(g, model, model), g, "Ana Battlemage, kicked twice");
        Assert.assertTrue(has(me, ZoneType.Battlefield, "Ana Battlemage"));
        Assert.assertEquals(rival.getCardsIn(ZoneType.Hand).size(), 0, "the blue kicker: three discarded");
        Assert.assertEquals(rival.getLife(), 18, "the black kicker: the tapped Bears dealt 2 to its controller");
    }

    /** Two kickers each payable alone but not together: the set is refused with the reason and asked again. */
    @Test
    public void optionalCostsTheSeatCannotPayTogetherAreAskedAgain() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        lands(me, "Tropical Island", "Tropical Island", "Bayou", "Bayou", "Bayou", "Bayou");
        card("Ana Battlemage", me, ZoneType.Hand);
        for (int i = 0; i < 3; i++) card("Ponder", rival, ZoneType.Hand);
        int[] asks = {0};
        Script model = new Script("CHOICE: 1").on("You have priority", choiceWith("Ana Battlemage"))
                .on("optional additional costs", p -> ++asks[0] == 1 ? "PICKS: 1,2" : "PICKS: 1").on("Choose the TARGET", choiceWith("Rival"));
        playAndResolve(seat(g, model, model), g, "Ana Battlemage, one kicker");
        Assert.assertEquals(asks[0], 2, "the unpayable pair was asked again");
        Assert.assertTrue(model.prompts.stream().anyMatch(q -> q.contains("did not come back payable")));
        Assert.assertTrue(has(me, ZoneType.Battlefield, "Ana Battlemage"), "cast with the one kicker it could pay");
        Assert.assertEquals(rival.getCardsIn(ZoneType.Hand).size(), 0, "the blue kicker it chose");
    }

    /** A second unpayable pick takes the deterministic decline-all fallback, and the base cast still
     *  goes through: no kicker was paid (the rival's hand and life untouched). */
    @Test
    public void aTwiceUnpayableKickerSetDeclinesAll() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        lands(me, "Tropical Island", "Tropical Island", "Bayou", "Bayou", "Bayou", "Bayou");
        card("Ana Battlemage", me, ZoneType.Hand);
        for (int i = 0; i < 3; i++) card("Ponder", rival, ZoneType.Hand);
        Script model = new Script("CHOICE: 1").on("You have priority", choiceWith("Ana Battlemage"))
                .on("optional additional costs", p -> "PICKS: 1,2");
        String log = LineFindingProbeTest.logOf(() -> playAndResolve(seat(g, model, model), g, "Ana Battlemage"));
        Assert.assertEquals(model.prompts.stream().filter(q -> q.contains("optional additional costs")).count(), 2L,
                "the unpayable pair was asked twice");
        Assert.assertTrue(log.contains("[AUTO-LEGAL] optional-costs(together unpayable)->decline-all"), log);
        Assert.assertTrue(has(me, ZoneType.Battlefield, "Ana Battlemage"), "the base cast is itself payable");
        Assert.assertEquals(rival.getCardsIn(ZoneType.Hand).size(), 3, "no kicker ran on the decline");
        Assert.assertEquals(rival.getLife(), 20, "no kicker ran on the decline");
    }

    /** Pay extra for flash (Rout): on the opponent's turn the sorcery is offered with that cost, and only with it. */
    @Test
    public void payingForFlashCastsASorceryOnTheOpponentsTurn() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        lands(me, "Plains", "Plains", "Plains", "Plains", "Plains", "Plains", "Plains");
        card("Rout", me, ZoneType.Hand);
        card("Grizzly Bears", rival, ZoneType.Battlefield);
        LineFindingProbeTest.rivalCasts(g, "Ponder", null);   // the rival's turn, with something to respond to
        Script model = new Script("CHOICE: 1").on("You have priority", choiceWith("Rout"));
        playAndResolve(seat(g, model, model), g, "Rout with flash");
        Assert.assertFalse(has(rival, ZoneType.Battlefield, "Grizzly Bears"), "Rout resolved on the opponent's turn");
        Assert.assertTrue(model.prompts.stream().anyMatch(q -> q.matches("(?s).*\\d\\) CAST Rout[^\\n]*\\(Flash\\).*")), "the option names the flash cost");
    }

    @Test
    public void promisingAGiftIsTheSeats() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        lands(me, "Island", "Island", "Island", "Island", "Island");
        card("Archival Whorl", me, ZoneType.Hand);
        for (int i = 0; i < 10; i++) { card("Island", me, ZoneType.Library); card("Island", rival, ZoneType.Library); }
        Script model = new Script("CHOICE: 1").on("You have priority", choiceWith("Archival Whorl"))
                .on("optional additional costs", p -> "PICKS: 1");
        playAndResolve(seat(g, model, model), g, "Archival Whorl, gift promised");
        Assert.assertTrue(model.prompts.stream().anyMatch(q -> q.contains("optional additional costs") && q.contains("Gift")), "the gift was offered");
        // The promise reached the engine: the opponent got the gift. (The card's "if the gift wasn't promised" draw is
        // Forge's script: ConditionPresent$ Card.PromisedGift counts the battlefield, where the spell never is, so that
        // branch runs whatever is promised, for every player. Not the seat's; card scripts are not patched.)
        Assert.assertTrue(has(rival, ZoneType.Battlefield, "Rhystic Study"), "the opponent got the gift: " + rival.getCardsIn(ZoneType.Battlefield));
    }

    /** A Defiler's "pay 2 life, it costs one coloured mana less" for each colour: with no lands, the life payment is the
     *  only way to cast the one-pip permanent, so the menu offers the cast with it and nothing else. Pricing that
     *  variant once left the reduction on the plain spell (a copy shares the list), which was then offered and cast
     *  for nothing. */
    @Test
    public void aDefilersLifePaymentReducesTheColour() {
        String[][] pairs = {{"Defiler of Faith", "Savannah Lions"}, {"Defiler of Dreams", "Delver of Secrets"},
                {"Defiler of Flesh", "Carrion Feeder"}, {"Defiler of Instinct", "Goblin Guide"}, {"Defiler of Vigor", "Llanowar Elves"}};
        for (String[] pr : pairs) {
            Game g = bareGame(PhaseType.MAIN1);
            Player me = g.getPlayers().get(0);
            card(pr[0], me, ZoneType.Battlefield);
            card(pr[1], me, ZoneType.Hand);
            for (int pass = 0; pass < 2; pass++) {
                long offers = PlayerControllerLLM.enumeratePlayOptions(me, true).spells.stream()
                        .filter(sa -> sa.getHostCard().getName().equals(pr[1])).count();
                Assert.assertEquals(offers, 1L, pr[1] + ": only the cast with the life payment is offered (pass " + pass + ")");
            }
            String[] menu = new String[1];
            Script model = new Script("CHOICE: 1").on("You have priority", p -> { menu[0] = p; return choiceWith(pr[1]).apply(p); });
            playAndResolve(seat(g, model, model), g, pr[1] + " with " + pr[0]);
            Assert.assertTrue(has(me, ZoneType.Battlefield, pr[1]), pr[1] + " was cast for 2 life");
            // Defiler of Instinct's own trigger deals 1 damage to any target; the seat may pick itself.
            Assert.assertTrue(me.getLife() == 18 || pr[0].equals("Defiler of Instinct") && me.getLife() == 17, pr[0] + ": life " + me.getLife());
            Assert.assertTrue(menu[0].contains("cost: Pay 2 life ["), pr[0] + ": the option names the cost paid, no mana: " + menu[0]);
        }
    }

    /** Declining a Defiler's life payment pays the mana: pricing the payment for the offer used to leave its {W}
     *  reduction on the spell, so the declined cast was free. */
    @Test
    public void aDeclinedLifePaymentPaysTheMana() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        lands(me, "Plains");
        card("Defiler of Faith", me, ZoneType.Battlefield);
        card("Savannah Lions", me, ZoneType.Hand);
        boolean[] asked = {false};
        Script model = new Script("CHOICE: 1").on("You have priority", choiceWith("Savannah Lions"))
                .on("optional additional costs", p -> { asked[0] = true; return "PICKS: NONE"; });
        playAndResolve(seat(g, model, model), g, "Savannah Lions, life payment declined");
        Assert.assertTrue(asked[0], "the life payment was the seat's to decline");
        Assert.assertTrue(has(me, ZoneType.Battlefield, "Savannah Lions"), "cast for {W}");
        Assert.assertEquals(me.getLife(), 20, "no life paid");
        Assert.assertTrue(me.getCardsIn(ZoneType.Battlefield).stream().anyMatch(c -> c.getName().equals("Plains") && c.isTapped()),
                "the Plains paid the {W} the declined payment would have taken off");
    }

    /** An optional additional cost a static gives (Analyze the Pollen's collect evidence 8) is the seat's. */
    @Test
    public void collectingEvidenceIsTheSeats() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        lands(me, "Forest");
        card("Griselbrand", me, ZoneType.Graveyard);
        card("Craw Wurm", me, ZoneType.Library);
        card("Forest", me, ZoneType.Library);
        card("Analyze the Pollen", me, ZoneType.Hand);
        Script model = new Script("CHOICE: 1").on("You have priority", choiceWith("Analyze the Pollen"))
                .on("optional additional costs", p -> "PICKS: 1").on("Craw Wurm", choiceWith("Craw Wurm"));
        playAndResolve(seat(g, model, model), g, "Analyze the Pollen, evidence collected");
        Assert.assertTrue(has(me, ZoneType.Exile, "Griselbrand"), "evidence collected: Griselbrand exiled");
        Assert.assertTrue(has(me, ZoneType.Hand, "Craw Wurm"), "with evidence it finds a creature");
    }

    @Test
    public void impendingEntersAsANonCreature() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        lands(me, "Island", "Island", "Island", "Island");
        card("Lurker in the Deep", me, ZoneType.Hand);
        Script model = new Script("CHOICE: 1").on("You have priority", choiceWith("(Impending)"));
        playAndResolve(seat(g, model, model), g, "Lurker in the Deep, impending");
        Card l = me.getCardsIn(ZoneType.Battlefield).stream().filter(c -> c.getName().equals("Lurker in the Deep")).findFirst().orElse(null);
        Assert.assertNotNull(l, "it was cast");
        Assert.assertFalse(l.isCreature(), "impending: not a creature yet");
        Assert.assertEquals(l.getCounters(forge.game.card.CounterEnumType.TIME), 3, "three time counters");
    }

    @Test
    public void warpCastsForTheWarpCost() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        lands(me, "Plains", "Plains");
        card("All-Fates Stalker", me, ZoneType.Hand);
        Script model = new Script("CHOICE: 1").on("You have priority", choiceWith("(Warp)"));
        playAndResolve(seat(g, model, model), g, "All-Fates Stalker, warped");
        Assert.assertTrue(has(me, ZoneType.Battlefield, "All-Fates Stalker"), "warped onto the battlefield");
    }

    /** ANT's line: cast Infernal Tutor, then crack Lion's Eye Diamond in response so the hand is empty when the Tutor
     *  resolves (hellbent). The menu never offered a mana ability, so LED was usable only as payment (owner,
     *  2026-10-16: combo lines must play out). A mana ability with a cost beyond tapping (sacrifice, discard, exile
     *  from hand) is a decision: it is offered, its colour is the seat's, and its mana floats. */
    @Test
    public void lionsEyeDiamondCanBeCrackedInResponseToInfernalTutor() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        card("Swamp", me, ZoneType.Battlefield);
        card("Swamp", me, ZoneType.Battlefield);
        card("Lion's Eye Diamond", me, ZoneType.Battlefield);
        card("Infernal Tutor", me, ZoneType.Hand);
        card("Brainstorm", me, ZoneType.Hand);
        for (String n : new String[] {"Tendrils of Agony", "Island", "Ad Nauseam"}) card(n, me, ZoneType.Library);
        String[] next = {"CAST Infernal Tutor"};
        Script model = new Script("CHOICE: 1")
                .on("You have priority", p -> choice(next[0]).apply(p))
                .on("Choose a color", choice("black"))
                .on("MANA:", p -> "PICKS: NONE")
                .on("Tendrils of Agony", p -> {      // the Tutor's search: the payoff
                    Matcher m = Pattern.compile("(?m)^\\s*(\\d+)\\) Tendrils of Agony").matcher(p.substring(p.lastIndexOf("DECISION:")));
                    return m.find() ? "CHOICE: " + m.group(1) : "CHOICE: 1";
                });
        PlayerControllerLLM ctrl = seat(g, model, model);
        List<SpellAbility> r = ctrl.chooseSpellAbilityToPlay();
        Assert.assertNotNull(r, "Infernal Tutor offered");
        ctrl.playChosenSpellAbility(r.get(0));
        Assert.assertFalse(g.getStack().isEmpty(), "the Tutor is on the stack");
        next[0] = "ACTIVATE Lion's Eye Diamond";
        List<SpellAbility> led = ctrl.chooseSpellAbilityToPlay();
        Assert.assertNotNull(led, "Lion's Eye Diamond is offered with the Tutor on the stack");
        ctrl.playChosenSpellAbility(led.get(0));
        Assert.assertTrue(me.getCardsIn(ZoneType.Hand).isEmpty(), "LED discarded the hand: hellbent");
        Assert.assertEquals(me.getManaPool().totalMana(), 3, "three mana floats");
        while (!g.getStack().isEmpty()) g.getStack().resolveStack();
        Assert.assertTrue(me.getCardsIn(ZoneType.Hand).stream().anyMatch(c -> c.getName().equals("Tendrils of Agony")),
                "hellbent, the Tutor fetched the payoff");
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0);
    }

    /** play -> target -> mana-sources: the menu pick, the target pick and the kept source are all used. */
    @Test
    public void aCastIsAskedAsPlayThenTargetThenWhichSourceStaysUp() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card volc = card("Volcanic Island", me, ZoneType.Battlefield);
        Card mountain = card("Mountain", me, ZoneType.Battlefield);
        card("Lightning Bolt", me, ZoneType.Hand);
        Card lions = card("Savannah Lions", rival, ZoneType.Battlefield);
        Script model = new Script("CHOICE: 1")
                .on("You have priority", choice("CAST Lightning Bolt"))
                .on("Choose the TARGET", choice("Savannah Lions"))
                .on("MANA:", picks("Volcanic Island"));
        PlayerControllerLLM ctrl = seat(g, model, model);
        List<SpellAbility> r = ctrl.chooseSpellAbilityToPlay();
        Assert.assertNotNull(r);
        Assert.assertTrue(r.get(0).getTargets().contains(lions), "the target the model named");
        ctrl.playChosenSpellAbility(r.get(0));
        Assert.assertFalse(volc.isTapped(), "the source the model kept is untapped");
        Assert.assertTrue(mountain.isTapped());
    }

    /** A keep set the rest cannot pay is explained and asked once more; the engine's own plan never
     *  replaces the seat's choice (it did, 729 times in recorded games, as "->engine plan"). */
    @Test
    public void aKeepSetThatCannotPayIsAskedAgainNotHandedToTheEngine() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card volc = card("Volcanic Island", me, ZoneType.Battlefield);
        Card mountain = card("Mountain", me, ZoneType.Battlefield);
        card("Island", me, ZoneType.Battlefield);
        card("Lightning Bolt", me, ZoneType.Hand);
        card("Savannah Lions", rival, ZoneType.Battlefield);
        int[] manaAsks = {0};
        Script model = new Script("CHOICE: 1")
                .on("You have priority", choice("CAST Lightning Bolt"))
                .on("Choose the TARGET", choice("Savannah Lions"))
                .on("MANA:", p -> ++manaAsks[0] == 1 ? picks("Volcanic Island", "Mountain").apply(p) : picks("Mountain").apply(p));
        PlayerControllerLLM ctrl = seat(g, model, model);
        List<SpellAbility> r = ctrl.chooseSpellAbilityToPlay();
        ctrl.playChosenSpellAbility(r.get(0));
        Assert.assertEquals(manaAsks[0], 2, "the unpayable keep set was not asked again");
        Assert.assertTrue(model.asked("unable to pay"), "the second ask did not say why");
        Assert.assertFalse(mountain.isTapped(), "the source kept on the second answer is untapped");
        Assert.assertTrue(volc.isTapped(), "the red came from the Volcanic Island");
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0);
    }

    /** On the opponent's turn the hand called a creature "(castable)" because its mana was there,
     *  while the play menu (instant speed) could not cast it. */
    @Test
    public void theHandCallsCastableOnlyWhatTheMenuCanCast() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        card("Forest", me, ZoneType.Battlefield);
        card("Mountain", me, ZoneType.Battlefield);
        card("Grizzly Bears", me, ZoneType.Hand);
        card("Lightning Bolt", me, ZoneType.Hand);
        LineFindingProbeTest.rivalCasts(g, "Ponder", null);
        Script model = new Script("CHOICE: 1").on("You have priority", choice("PASS"));
        Assert.assertNull(seat(g, model, model).chooseSpellAbilityToPlay(), "the model passed");
        String p = PromptFidelityTest.promptWith(model, "DECISION: You have priority");
        Assert.assertTrue(p.matches("(?s).*Grizzly Bears[^,\\n]*\\(payable, not castable now\\).*"), p);
        Assert.assertTrue(p.matches("(?s).*Lightning Bolt[^,\\n]*\\(castable\\).*"), p);
    }

    /** Free spells are kept up with no mana: Force of Will (exile a blue card, 1 life), Surgical Extraction
     *  (its Phyrexian mana paid with life) and Endurance (flash; evoke by exiling a green card). With no land at
     *  all and the opponent's spell on the stack, the seat is asked, and each is on the menu: no skip may pass
     *  a window in which the seat can cast them. */
    @Test
    public void freeSpellsAreOfferedWithNoManaUp() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        card("Force of Will", me, ZoneType.Hand);
        card("Brainstorm", me, ZoneType.Hand);
        card("Surgical Extraction", me, ZoneType.Hand);
        card("Endurance", me, ZoneType.Hand);
        card("Llanowar Elves", me, ZoneType.Hand);
        card("Griselbrand", rival, ZoneType.Graveyard);
        LineFindingProbeTest.rivalCasts(g, "Ponder", null);
        Script model = new Script("CHOICE: 1").on("You have priority", choice("PASS"));
        Assert.assertNull(seat(g, model, model).chooseSpellAbilityToPlay(), "the model passed");
        String p = PromptFidelityTest.promptWith(model, "DECISION: You have priority");
        Assert.assertNotNull(p, "the seat was not asked: a window with free spells was skipped");
        String menu = p.substring(p.lastIndexOf("DECISION:"));
        for (String free : new String[] {"Force of Will", "Surgical Extraction", "Endurance"})
            Assert.assertTrue(menu.contains("CAST " + free), free + " is not on the menu with no mana up: " + menu);
    }

    /** Phyrexian mana: the split the model picks is the one paid. */
    @Test
    public void howAPhyrexianSymbolIsPaidIsTheModels() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        card("Island", me, ZoneType.Battlefield);
        card("Gitaxian Probe", me, ZoneType.Hand);
        Script model = new Script("CHOICE: 1")
                .on("You have priority", choice("CAST Gitaxian Probe"))
                .on("Each Phyrexian symbol", choice("pay 1 Phyrexian symbol with 2 life"));
        PlayerControllerLLM ctrl = seat(g, model, model);
        List<SpellAbility> r = ctrl.chooseSpellAbilityToPlay();
        Assert.assertNotNull(r);
        ctrl.playChosenSpellAbility(r.get(0));
        Assert.assertEquals(me.getLife(), 18);
    }

    /** With no blue source, Gitaxian Probe is paid with 2 life, though its script tells Forge's AI never to pay it so
     *  (AIPhyrexianPayment$ Never): the menu asked the AI's payment check, and with one way to pay the payment was
     *  the AI's too, so the Probe was never offered and could not be cast (hard draft h_0, 2026-10-20). */
    @Test
    public void aPhyrexianSpellPayableOnlyWithLifeIsCastWithLife() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        card("Mountain", me, ZoneType.Battlefield);
        card("Gitaxian Probe", me, ZoneType.Hand);
        Script model = new Script("CHOICE: 1").on("You have priority", choice("CAST Gitaxian Probe"));
        PlayerControllerLLM ctrl = seat(g, model, model);
        List<SpellAbility> r = ctrl.chooseSpellAbilityToPlay();
        Assert.assertNotNull(r, "the Probe was not on the menu: " + PromptFidelityTest.promptWith(model, "DECISION:"));
        Assert.assertEquals(r.get(0).getHostCard().getName(), "Gitaxian Probe");
        int autos = ctrl.autoPicksCount();
        playMade(ctrl, r.get(0), "the Probe");
        Assert.assertEquals(me.getLife(), 18);
        // Paying with life was the only way: the harness paid it, so it says so with a tier=auto row (standards, #277).
        Assert.assertEquals(ctrl.autoPicksCount(), autos + 1, "the forced life payment left no auto row");
    }

    /** The game line stamps the rules lookup as wired, not as asked for: RULES_TOOL=1 without MEMORY_TOOLS=1 never
     *  offers it, and the stamp said rules_tool=true for those games (pr-review of PR #272). */
    @Test
    public void theRulesToolIsStampedOnlyWhenTheSeatIsOfferedIt() {
        Assert.assertTrue(PlayerControllerLLM.rulesToolWired(true, true));
        Assert.assertFalse(PlayerControllerLLM.rulesToolWired(false, true));
        Assert.assertFalse(PlayerControllerLLM.rulesToolWired(true, false));
    }

    /** What one attempt spent, for its puzzle result row (BENCHMARK-V2 section 3: the budget recorded per attempt):
     *  the model calls, their prompt and completion tokens and milliseconds, and the lookups. */
    @Test
    public void aSeatCountsWhatItsDecisionsSpent() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        card("Mountain", me, ZoneType.Battlefield);
        card("Lightning Bolt", me, ZoneType.Hand);
        Script model = new Script("CHOICE: 1") {
            // A call that takes time, so model_ms has something to count (pr-review of #282: >= 0 could not fail).
            @Override public String ask(String prompt) {
                try { Thread.sleep(5); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                return super.ask(prompt);
            }
            @Override public int getLastPromptTokens() { return 100; }
            @Override public int getLastCompletionTokens() { return 7; }
        };
        model.on("You have priority", choice("PASS"));
        PlayerControllerLLM ctrl = seat(g, model, model);
        Assert.assertEquals(ctrl.budget().get("model_calls"), 0);
        ctrl.chooseSpellAbilityToPlay();
        java.util.Map<String, Object> b = ctrl.budget();
        Assert.assertEquals(b.get("model_calls"), 1, String.valueOf(b));
        Assert.assertEquals(b.get("prompt_tokens"), 100L);
        Assert.assertEquals(b.get("completion_tokens"), 7L);
        Assert.assertTrue((Long) b.get("model_ms") >= 5, String.valueOf(b));
        Assert.assertEquals(b.get("lookups"), 0);
    }

    /** pr-review of #327: under a price ceiling a 502 the seat's own retry recovers lost nothing, so the row's
     *  routing_refusals (what makes puzzle_score.py refuse it) stays 0 and only the diagnostic HTTP count moves;
     *  a decision every retry lost under the ceiling is counted. Replaying recovered attempts would score a capped run
     *  on the attempts that drew no transient error. */
    @Test
    public void onlyADecisionLostUnderTheCeilingMarksTheRow() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        card("Mountain", me, ZoneType.Battlefield);
        card("Lightning Bolt", me, ZoneType.Hand);
        java.util.concurrent.atomic.AtomicInteger refusals = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger failNext = new java.util.concurrent.atomic.AtomicInteger(1);
        java.util.concurrent.atomic.AtomicBoolean timedOut = new java.util.concurrent.atomic.AtomicBoolean();
        Script model = new Script("CHOICE: 1") {
            @Override public String ask(String prompt) {
                if (timedOut.get()) return null;   // no answer and no refusal: a timeout
                if (failNext.get() > 0) { failNext.decrementAndGet(); refusals.incrementAndGet(); return null; }
                return super.ask(prompt);
            }
            @Override public Integer getRoutingRefusals() { return refusals.get(); }
        };
        model.on("You have priority", choice("PASS"));
        PlayerControllerLLM ctrl = seat(g, model, model);
        ctrl.chooseSpellAbilityToPlay();
        String wasQ = OpenRouterBridge.quantizationsEnv;
        OpenRouterBridge.quantizationsEnv = "{\"fake\":[\"fp8\"]}";
        java.util.Map<String, Object> b;
        try { b = ctrl.budget(); } finally { OpenRouterBridge.quantizationsEnv = wasQ; }
        // pr-review of #327: the row names the filter it ran under, so puzzle_score never pools two filters.
        Assert.assertEquals(b.get("openrouter_quantizations"), "{\"fake\":[\"fp8\"]}", String.valueOf(b));
        Assert.assertFalse(b.containsKey("openrouter_max_price"), "no ceiling was set: " + b);
        Assert.assertEquals(b.get("routing_http_refusals"), 1, String.valueOf(b));
        Assert.assertEquals(b.get("routing_refusals"), 0, "the retry answered: " + b);

        // pr-review of #327: a decision lost with no refusal behind it (a timeout) is the model's, as without a filter.
        timedOut.set(true);
        card("Shock", me, ZoneType.Hand);
        ctrl.chooseSpellAbilityToPlay();
        Assert.assertEquals(ctrl.budget().get("routing_refusals"), 0, "a timeout is not the filter's: " + ctrl.budget());
        timedOut.set(false);

        failNext.set(100);   // every retry of the next decision is refused
        card("Lava Spike", me, ZoneType.Hand);
        ctrl.chooseSpellAbilityToPlay();
        Assert.assertTrue((Integer) ctrl.budget().get("routing_refusals") >= 1, String.valueOf(ctrl.budget()));
    }

    /** Issue #378: a puzzle attempt whose bridge was dead (a 402 when the credits ran out) was a plain failed row, and
     *  PUZ pooled it. The row counts the decisions lost to a transport failure (bridge_down_decisions, the game line's
     *  rule, issue #369), which puzzle_score.py refuses; a model that answered nothing is the model's and counts 0. */
    @Test
    public void aPuzzleRowCountsTheDecisionsADeadBridgeLost() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        card("Mountain", me, ZoneType.Battlefield);
        card("Lightning Bolt", me, ZoneType.Hand);
        java.util.concurrent.atomic.AtomicBoolean transport = new java.util.concurrent.atomic.AtomicBoolean();
        Script model = new Script("CHOICE: 1") {
            @Override public String ask(String prompt) { return null; }   // no reply on every retry
            @Override public boolean lastFailureWasTransport() { return transport.get(); }
        };
        PlayerControllerLLM ctrl = seat(g, model, model);
        Assert.assertEquals(ctrl.budget().get("bridge_down_decisions"), 0, "the row always carries the count");
        EvalLog.closeForTest();
        EvalLog.initToWriter(new java.io.StringWriter(), "budget.jsonl");   // a clean flag, whatever ran before
        try {
            Assert.assertEquals(ctrl.budget().get("eval_log_write_failed"), false, "the row always says whether its log was whole (#427)");
        } finally {
            EvalLog.closeForTest();
        }
        ctrl.chooseSpellAbilityToPlay();
        Assert.assertEquals(ctrl.budget().get("bridge_down_decisions"), 0,
                "a model that answered nothing lost its own decision: " + ctrl.budget());
        transport.set(true);
        card("Shock", me, ZoneType.Hand);
        ctrl.chooseSpellAbilityToPlay();
        Assert.assertTrue((Integer) ctrl.budget().get("bridge_down_decisions") >= 1, String.valueOf(ctrl.budget()));
    }

    /** A bridge that reports no billing and fails its next ask still shows the last call's usage; the budget must not
     *  count it twice (pr-review of #282: a dead bridge reported a full call's tokens it never spent). */
    @Test
    public void aFailedAskAddsNoTokensToTheBudget() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        card("Mountain", me, ZoneType.Battlefield);
        card("Lightning Bolt", me, ZoneType.Hand);
        java.util.concurrent.atomic.AtomicBoolean down = new java.util.concurrent.atomic.AtomicBoolean();
        Script model = new Script("CHOICE: 1") {
            @Override public String ask(String prompt) { return down.get() ? null : super.ask(prompt); }
            @Override public int getLastPromptTokens() { return 100; }
            @Override public int getLastCompletionTokens() { return 7; }
        };
        model.on("You have priority", choice("PASS"));
        PlayerControllerLLM ctrl = seat(g, model, model);
        ctrl.chooseSpellAbilityToPlay();
        down.set(true);
        card("Shock", me, ZoneType.Hand);   // a new spot, so the seat is asked again rather than passing it
        ctrl.chooseSpellAbilityToPlay();
        java.util.Map<String, Object> b = ctrl.budget();
        Assert.assertTrue((Integer) b.get("model_calls") >= 2, "the second spot was asked: " + b);
        Assert.assertEquals(b.get("prompt_tokens"), 100L, String.valueOf(b));
        Assert.assertEquals(b.get("completion_tokens"), 7L);
    }

    /** A bridge that keeps a bill is read by its bill: 80 billed for an answered ask whose last call reported 30 (a
     *  truncation retry's first send), and a failed ask's billed sends too (pr-review of #282: no test reached this
     *  branch, which every OpenRouter seat takes). */
    @Test
    public void aBilledBridgeIsReadByItsBill() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        card("Mountain", me, ZoneType.Battlefield);
        card("Lightning Bolt", me, ZoneType.Hand);
        java.util.concurrent.atomic.AtomicBoolean down = new java.util.concurrent.atomic.AtomicBoolean();
        long[] bill = {0, 0};
        int[] failed = {0};
        Script model = new Script("CHOICE: 1") {
            @Override public String ask(String prompt) {
                if (down.get()) { failed[0]++; bill[0] += 50; bill[1] += 2; return null; }   // a billed non-answer
                bill[0] += 80; bill[1] += 9;
                return super.ask(prompt);
            }
            @Override public int getLastPromptTokens() { return 30; }
            @Override public int getLastCompletionTokens() { return 4; }
            @Override public long getBilledPromptTokens() { return bill[0]; }
            @Override public long getBilledCompletionTokens() { return bill[1]; }
        };
        model.on("You have priority", choice("PASS"));
        PlayerControllerLLM ctrl = seat(g, model, model);
        ctrl.chooseSpellAbilityToPlay();
        down.set(true);
        card("Shock", me, ZoneType.Hand);   // a new spot, so the seat is asked again
        ctrl.chooseSpellAbilityToPlay();
        java.util.Map<String, Object> b = ctrl.budget();
        Assert.assertTrue((Integer) b.get("model_calls") >= 2, "the second spot was asked: " + b);
        // A send the provider billed counts even when its reply was a non-answer (pr-review of #282 at 54b895b).
        Assert.assertTrue(failed[0] >= 1, "the second spot's asks failed");
        Assert.assertEquals(b.get("prompt_tokens"), 80L + 50L * failed[0], String.valueOf(b));
        Assert.assertEquals(b.get("completion_tokens"), 9L + 2L * failed[0]);
    }

    /** X, then the modes of a modal spell, each from the model. */
    @Test
    public void xAndModesAreTheModels() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        for (int i = 0; i < 3; i++) card("Forest", me, ZoneType.Battlefield);
        card("Green Sun's Zenith", me, ZoneType.Hand);
        card("Llanowar Elves", me, ZoneType.Library);
        Script model = new Script("CHOICE: 1")
                .on("You have priority", choice("CAST Green Sun's Zenith"))
                .on("Choose X for", choice("1"));
        List<SpellAbility> r = seat(g, model, model).chooseSpellAbilityToPlay();
        Assert.assertNotNull(r);
        Assert.assertEquals(r.get(0).getXManaCostPaid(), Integer.valueOf(1));

        Game g2 = bareGame(PhaseType.MAIN1);
        Player me2 = g2.getPlayers().get(0), rival2 = g2.getPlayers().get(1);
        card("Badlands", me2, ZoneType.Battlefield);
        card("Badlands", me2, ZoneType.Battlefield);
        card("Mountain", me2, ZoneType.Battlefield);
        card("Kolaghan's Command", me2, ZoneType.Hand);
        card("Savannah Lions", rival2, ZoneType.Battlefield);
        card("Grizzly Bears", rival2, ZoneType.Hand);
        Script m2 = new Script("CHOICE: 1")
                .on("You have priority", choice("CAST Kolaghan's Command"))
                .on("MODAL SPELL", picks("Target player discards a card.", "Kolaghan's Command deals 2 damage to any target."));
        List<SpellAbility> r2 = seat(g2, m2, m2).chooseSpellAbilityToPlay();
        Assert.assertNotNull(r2, PromptFidelityTest.decisions(m2));
        StringBuilder modes = new StringBuilder();
        for (SpellAbility part = r2.get(0); part != null; part = part.getSubAbility()) modes.append(part.getDescription()).append('|');
        Assert.assertTrue(modes.toString().contains("discards") && modes.toString().contains("2 damage"), modes.toString());
        Assert.assertNotNull(rival); Assert.assertNotNull(rival2);
    }

    /** "Cancel Search?" is the engine's question after a declined optional search, and a NO searches again
     *  (ChangeZoneEffect: i--; continue). The harness-env grader's costs.x (docs/harness/evidence/
     *  2026-10-22-env-grade-abi.tsv) declined and answered NO every time: 61 asks, no outcome. The seat hears the
     *  NO once; the pick asked again says a second decline ends the search, and a second decline does. */
    @Test(timeOut = 120000)
    public void aSearchDeclinedAgainAfterKeepSearchingEnds() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        for (int i = 0; i < 3; i++) card("Forest", me, ZoneType.Battlefield);
        Card gsz = card("Green Sun's Zenith", me, ZoneType.Hand);
        card("Llanowar Elves", me, ZoneType.Library);
        card("Forest", me, ZoneType.Library);
        int[] cancels = {0};
        Script model = new Script("CHOICE: 1")
                .on("You have priority", choice("CAST Green Sun's Zenith"))
                .on("Choose X for", choice("1"))
                // Six NOs at most, then YES: the loop the grader saw would otherwise hang the test.
                .on("Cancel Search?", p -> "CHOICE: " + opt(p, ++cancels[0] > 6 ? "YES" : "NO"))
                .on("Choose a card", choice("Decline / none"));
        PlayerControllerLLM ctrl = seat(g, model, model);
        List<SpellAbility> r = ctrl.chooseSpellAbilityToPlay();
        Assert.assertNotNull(r, "the seat cast Green Sun's Zenith");
        playMade(ctrl, r.get(0), "Green Sun's Zenith");
        while (!g.getStack().isEmpty()) g.getStack().resolveStack();
        List<String> picks = new ArrayList<>();
        for (String p : model.prompts) {
            String d = p.substring(Math.max(0, p.lastIndexOf("DECISION:")));
            if (d.contains("Choose a card")) picks.add(d);
        }
        Assert.assertEquals(cancels[0], 1, "\"Cancel Search?\" was asked once, not until the model said yes");
        Assert.assertEquals(picks.size(), 2, "the pick was asked again once after the NO");
        Assert.assertTrue(picks.get(1).contains("declining again ends the search"), picks.get(1));
        Assert.assertTrue(me.getCardsIn(ZoneType.Library).stream().anyMatch(c -> c.getName().equals("Llanowar Elves")),
                "nothing was fetched");
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0, "Forge's AI decided nothing");
        source(gsz);
    }

    /** The decline that is heard once is a declined pick, not any NO the effect asks with the same confirm mode: an
     *  Optional search asks "Search your library?" as ChangeZoneGeneral too (ChangeZoneEffect.java:982). A NO there,
     *  then a later activation that does search: its pick says nothing about a decline, and declining it asks
     *  "Cancel Search?" (pr-review of PR #315). */
    @Test(timeOut = 120000)
    public void aNoToAnOptionalSearchIsNotAKeptSearch() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card gm = card("Grand Master of Flowers", me, ZoneType.Battlefield);
        Card monk = card("Monk of the Open Hand", me, ZoneType.Library);
        SpellAbility plus = null;
        for (SpellAbility a : gm.getSpellAbilities()) if (a.getApi() == forge.game.ability.ApiType.ChangeZone) plus = a;
        Assert.assertNotNull(plus, "Grand Master of Flowers' +1");
        plus.setActivatingPlayer(me);
        int[] cancels = {0};
        Script model = new Script("CHOICE: 1")
                .on("Choose a card", choice("Decline / none"))
                .on("Cancel Search?", p -> { cancels[0]++; return "CHOICE: " + opt(p, "NO"); })
                .on("Search your library?", p -> "CHOICE: " + opt(p, "NO"));
        PlayerControllerLLM ctrl = seat(g, model, model);
        Assert.assertFalse(ctrl.confirmAction(plus, PlayerActionConfirmMode.ChangeZoneGeneral, "Search your library?", null, null, null));
        // A later activation searches: the pick is its first, and a decline asks "Cancel Search?".
        Assert.assertNull(ctrl.chooseSingleCardForZoneChange(ZoneType.Hand, Arrays.asList(ZoneType.Library), plus,
                new CardCollection(Arrays.asList(monk)), null, "Select a card", true, me));
        String pick = model.prompts.get(model.prompts.size() - 1);
        pick = pick.substring(Math.max(0, pick.lastIndexOf("DECISION:")));
        Assert.assertTrue(pick.contains("Choose a card"), pick);
        Assert.assertFalse(pick.contains("declined this pick"), pick);
        Assert.assertFalse(ctrl.confirmAction(plus, PlayerActionConfirmMode.ChangeZoneGeneral,
                "Cancel Search? Up to 1 more card(s) can be selected.", null, null, null));
        Assert.assertEquals(cancels[0], 1, "the first decline's \"Cancel Search?\" was the model's");
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0, "Forge's AI decided nothing");
    }

    /** A pick asked again after "keep searching" may take the card: it is fetched, and the next search of the same
     *  ability starts clean (no "declined" line, its decline asks "Cancel Search?"). */
    @Test(timeOut = 120000)
    public void aSearchKeptGoingCanStillFetchAndLeavesNothingBehind() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        for (int i = 0; i < 3; i++) card("Forest", me, ZoneType.Battlefield);
        Card gsz = card("Green Sun's Zenith", me, ZoneType.Hand);
        card("Llanowar Elves", me, ZoneType.Library);
        card("Forest", me, ZoneType.Library);
        int[] cancels = {0}, picks = {0};
        Script model = new Script("CHOICE: 1")
                .on("You have priority", choice("CAST Green Sun's Zenith"))
                .on("Choose X for", choice("1"))
                .on("Cancel Search?", p -> { cancels[0]++; return "CHOICE: " + opt(p, "NO"); })
                .on("Choose a card", p -> "CHOICE: " + opt(p, ++picks[0] == 2 ? "Llanowar Elves" : "Decline / none"));
        PlayerControllerLLM ctrl = seat(g, model, model);
        List<SpellAbility> r = ctrl.chooseSpellAbilityToPlay();
        Assert.assertNotNull(r, "the seat cast Green Sun's Zenith");
        playMade(ctrl, r.get(0), "Green Sun's Zenith");
        while (!g.getStack().isEmpty()) g.getStack().resolveStack();
        Assert.assertEquals(picks[0], 2, "declined, kept searching, then picked");
        Assert.assertEquals(cancels[0], 1);
        Assert.assertTrue(me.getCardsIn(ZoneType.Battlefield).stream().anyMatch(c -> c.getName().equals("Llanowar Elves")),
                "the card picked on the second ask was fetched");
        // The next search of the same ability: a first pick, and its decline is the model's to cancel.
        Card more = card("Llanowar Elves", me, ZoneType.Library);
        Assert.assertNull(ctrl.chooseSingleCardForZoneChange(ZoneType.Battlefield, Arrays.asList(ZoneType.Library), r.get(0),
                new CardCollection(Arrays.asList(more)), null, "Select a card", true, me));
        String pick = model.prompts.get(model.prompts.size() - 1);
        Assert.assertFalse(pick.substring(Math.max(0, pick.lastIndexOf("DECISION:"))).contains("declined this pick"), pick);
        Assert.assertFalse(ctrl.confirmAction(r.get(0), PlayerActionConfirmMode.ChangeZoneGeneral,
                "Cancel Search? Up to 1 more card(s) can be selected.", null, null, null));
        Assert.assertEquals(cancels[0], 2, "that \"Cancel Search?\" was asked");
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0, "Forge's AI decided nothing");
        source(gsz);
    }

    /** Which cast mode of a card with two (a split card's halves). */
    @Test
    public void whichWayToPlayACardIsTheModels() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card fi = card("Fire // Ice", me, ZoneType.Hand);
        List<SpellAbility> modes = new ArrayList<>();
        for (SpellAbility sa : fi.getAllSpellAbilities()) if (sa.isSpell()) { sa.setActivatingPlayer(me); modes.add(sa); }
        Assert.assertTrue(modes.size() >= 2, modes.toString());
        Script model = new Script("CHOICE: 1").on("Choose how to play", p -> "CHOICE: 2");
        Assert.assertSame(seat(g, model, model).getAbilityToPlay(fi, modes, null), modes.get(1));
    }

    /** "You may cast it" from an effect: the model's no is used. */
    @Test
    public void castingFromAnEffectIsTheModels() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        card("Mountain", me, ZoneType.Battlefield);
        Card bolt = card("Lightning Bolt", me, ZoneType.Hand);
        Script model = new Script("CHOICE: 1").on("An effect lets you play this now", choice("Do not cast it"));
        Assert.assertFalse(seat(g, model, model).playSaFromPlayEffect(spell(bolt, me)));
        // The label opens with its verb: the question read "An effect lets you cast CAST Lightning Bolt" (runs/loop/g02).
        Assert.assertFalse(model.prompts.stream().anyMatch(q -> q.contains("cast CAST")), "the verb is doubled");
        Assert.assertTrue(bolt.isInZone(ZoneType.Hand));
        source(bolt);
    }

    // ------------------------------------------------------------------ the game's start

    /** A companion is the seat's to reveal or not: a declined companion is no companion, not a crash (engine patch in
     *  Player.assignCompanion; four Vintage top-8 decks crashed at game start, 2026-10-16). */
    @Test
    public void aCompanionTheSeatDeclinesIsNoCompanionNotACrash() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card lurrus = card("Lurrus of the Dream-Den", me, ZoneType.Sideboard);
        for (int i = 0; i < 10; i++) card("Grizzly Bears", me, ZoneType.Library);
        Script model = new Script("CHOICE: 1") {
            @Override public String ask(String prompt) {
                prompts.add(prompt);
                return "CHOICE: " + opt(prompt, "Decline / none");
            }
        };
        PlayerControllerLLM ctrl = seat(g, model, model);
        me.assignCompanion(g, ctrl);
        Assert.assertEquals(model.prompts.size(), 1, "the seat was asked");
        Assert.assertTrue(me.getCardsIn(ZoneType.Command).isEmpty(), "no companion");
        Assert.assertTrue(me.getCardsIn(ZoneType.Sideboard).contains(lurrus), "Lurrus stays in the sideboard");
    }

    /** Disciple of Perdition's exile mode makes that player lose 1 life (engine patch to its script: DBExile chained no
     *  SubAbility, so DBLoseLife2 never ran and the player lost nothing; found by the card-script audit, 2026-11-16).
     *  The mode is read from the patched script acceptance writes ({@code harness.engine.patched}) when there is one,
     *  else from the checkout's, which install.sh patches. */
    @Test
    public void disciplesExileModeMakesThatPlayerLoseOneLife() throws Exception {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card disciple = card("Disciple of Perdition", me, ZoneType.Battlefield);
        card("Grizzly Bears", rival, ZoneType.Graveyard);
        String rel = "d/disciple_of_perdition.txt", dir = System.getProperty("harness.engine.patched");
        java.io.File f = dir == null ? null : new java.io.File(dir, "forge-gui/res/cardsfolder/" + rel);
        if (f == null || !f.isFile()) f = new java.io.File(forge.localinstance.properties.ForgeConstants.CARD_DATA_DIR, rel);
        String exile = null;
        for (String line : java.nio.file.Files.readAllLines(f.toPath()))
            if (line.startsWith("SVar:DBExile:")) exile = line.substring("SVar:DBExile:".length());
        Assert.assertNotNull(exile, "no DBExile in " + f);
        SpellAbility sa = forge.game.ability.AbilityFactory.getAbility(exile, disciple);
        sa.setActivatingPlayer(me);
        sa.getTargets().add(rival);
        forge.game.ability.AbilityUtils.resolve(sa);
        Assert.assertTrue(rival.getCardsIn(ZoneType.Graveyard).isEmpty(), "the graveyard is exiled");
        Assert.assertEquals(rival.getLife(), 19, "that player loses 1 life (" + f + ")");
    }

    /** A five-card hand is the seat's to keep or mulligan: the harness kept it on its own (runs/luna-std/g13). */
    @Test
    public void aFiveCardHandIsStillTheSeatsMulligan() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        for (String n : new String[] {"Mountain", "Lightning Bolt", "Ponder", "Brainstorm", "Counterspell"})
            card(n, me, ZoneType.Hand);
        Script model = new Script("MULLIGAN");
        PlayerControllerLLM ctrl = seat(g, model, model);
        Assert.assertFalse(ctrl.mulliganKeepHand(me, 2), "the model's MULLIGAN at five cards");
        Assert.assertEquals(model.prompts.size(), 1, "the five-card hand was asked");
    }

    /** A seven with no land is asked (with the observation), the retry carries the whole ask, and
     *  the model's mulligan is used; then which card goes to the bottom. */
    @Test
    public void theMulliganAndTheBottomAreTheModels() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        for (String n : new String[] {"Lightning Bolt", "Ponder", "Brainstorm", "Grizzly Bears", "Savannah Lions", "Llanowar Elves", "Counterspell"})
            card(n, me, ZoneType.Hand);
        Script model = new Script("CHOICE: 1") {
            @Override public String ask(String prompt) {
                prompts.add(prompt);
                if (prompt.contains("MULLIGAN")) return prompts.size() == 1 ? "Hmm, no lands at all." : "MULLIGAN";
                return "PICKS: " + opt(prompt, "Counterspell");
            }
        };
        PlayerControllerLLM ctrl = seat(g, model, model);
        Assert.assertFalse(ctrl.mulliganKeepHand(me, 0), "the model's MULLIGAN");
        Assert.assertEquals(model.prompts.size(), 2, "one retry");
        CardCollection hand = new CardCollection(me.getCardsIn(ZoneType.Hand));
        Card bottomed = ctrl.tuckCardsViaMulligan(hand, 1).getFirst();
        Assert.assertEquals(bottomed.getName(), "Counterspell");
    }

    @Test
    public void playOrDrawIsTheModels() {
        Game g = bareGame(PhaseType.MAIN1);
        Script model = new Script("CHOICE: 1").on("Play first, or draw first", choice("Draw first"));
        Assert.assertEquals(seat(g, model, model).chooseStartingPlayer(true), g.getPlayers().get(1));
    }

    /** With more than one opponent, play or draw cannot say who starts: "draw first" handed the first turn to the
     *  first opponent. The seat names the player, as Forge's own human controller asks in a multiplayer game. */
    @Test
    public void whoStartsAMultiplayerGameIsTheModels() {
        Game g = bareGame(PhaseType.MAIN1, 4);
        Script model = new Script("CHOICE: 1").on("Who takes the first turn", choice("opponent (Fourth)"));
        Assert.assertEquals(seat(g, model, model).chooseStartingPlayer(true), g.getPlayers().get(3));
    }

    /** The two-player asks keep their bytes: the play-or-draw question and the attackers question. */
    @Test
    public void twoPlayerStartAndAttackAsksAreUnchanged() {
        Game g = bareGame(PhaseType.COMBAT_DECLARE_ATTACKERS);
        Player me = g.getPlayers().get(0);
        card("Grizzly Bears", me, ZoneType.Battlefield);
        card("Llanowar Elves", me, ZoneType.Battlefield);
        Script model = new Script("CHOICE: 1").on("declare attackers", picks("Grizzly Bears"));
        PlayerControllerLLM ctrl = seat(g, model, model);
        ctrl.chooseStartingPlayer(true);
        ctrl.declareAttackers(me, new Combat(me));
        Assert.assertEquals(model.prompts.size(), 2);
        Assert.assertEquals(decisionOf(model.prompts.get(0)), START_ASK);
        Assert.assertEquals(decisionOf(model.prompts.get(1)), ATTACK_ASK);
    }

    private static final String START_ASK = "DECISION: You won the roll. Play first, or draw first?\nOptions:\n"
            + "  1) Play first\n  2) Draw first";
    private static final String ATTACK_ASK = "DECISION: COMBAT: declare attackers against Rival (life 20). Choose which "
            + "creatures attack; you may attack with none. To win by damage: 20 (or 10 poison).\nChoose between 0 and 2 of these (by number):\n  1) Grizzly Bears 2/2 [untapped] @1\n  2) Llanowar Elves 1/1 [untapped] @2";
    // The attackers are named by handle and state since harness-epoch-106 (critique batch 5).

    /** The DECISION question and its options, without the answer instruction (text or tool form) after them. */
    private static String decisionOf(String prompt) {
        return prompt.substring(Math.max(0, prompt.lastIndexOf("DECISION:"))).split("\n(End with EXACTLY|ANSWER):")[0];
    }

    // ------------------------------------------------------------------ combat

    @Test
    public void attackersAndWhereTheyAttackAreTheModels() {
        Game g = bareGame(PhaseType.COMBAT_DECLARE_ATTACKERS);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        card("Grizzly Bears", me, ZoneType.Battlefield);
        Card jace = card("Jace, the Mind Sculptor", rival, ZoneType.Battlefield);
        Script model = new Script("CHOICE: 1")
                .on("declare attackers", picks("Grizzly Bears"))
                .on("Where does", choice("Jace"));
        Combat combat = new Combat(me);
        seat(g, model, model).declareAttackers(me, combat);
        Assert.assertEquals(combat.getAttackers().size(), 1);
        Assert.assertEquals(combat.getDefenderByAttacker(combat.getAttackers().get(0)), jace);
    }

    /** Blazing Archon keeps creatures off Rival, the first opponent: the attackers were the creatures that could
     *  attack the first defending player, so none was offered, and Third could not be attacked. */
    @Test
    public void aCreatureBarredFromTheFirstOpponentAttacksAnother() {
        Game g = bareGame(PhaseType.COMBAT_DECLARE_ATTACKERS, 3);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1), third = g.getPlayers().get(2);
        card("Grizzly Bears", me, ZoneType.Battlefield);
        card("Blazing Archon", rival, ZoneType.Battlefield);   // creatures can't attack Rival
        Script model = new Script("CHOICE: 1").on("declare attackers", picks("Grizzly Bears"));
        Combat combat = new Combat(me);
        seat(g, model, model).declareAttackers(me, combat);
        Assert.assertEquals(combat.getAttackers().size(), 1);
        Assert.assertEquals(combat.getDefenderByAttacker(combat.getAttackers().get(0)), third);
    }

    /** Every opponent is named in the attackers question with their life and poison, and where each attacker goes
     *  is the seat's: the question named the first opponent only. */
    @Test
    public void theAttackersAskNamesEveryOpponent() {
        Game g = bareGame(PhaseType.COMBAT_DECLARE_ATTACKERS, 3);
        Player me = g.getPlayers().get(0), third = g.getPlayers().get(2);
        third.setLife(7, null);
        card("Grizzly Bears", me, ZoneType.Battlefield);
        Script model = new Script("CHOICE: 1")
                .on("declare attackers", picks("Grizzly Bears"))
                .on("Where does", choice("opponent (Third)"));
        Combat combat = new Combat(me);
        seat(g, model, model).declareAttackers(me, combat);
        Assert.assertEquals(combat.getDefenderByAttacker(combat.getAttackers().get(0)), third);
        String ask = decisionOf(model.prompts.get(0));
        Assert.assertTrue(ask.contains("Rival (life 20, 0/10 poison)") && ask.contains("Third (life 7, 0/10 poison)"), ask);
    }

    /** Banding: Benalish Hero and Grizzly Bears attack as one band when the seat says so (the seat used to declare
     *  every attacker alone, so banding was never used); two non-banding creatures are no band. */
    @Test
    public void aBandingAttackerFormsABand() {
        Game g = bareGame(PhaseType.COMBAT_DECLARE_ATTACKERS);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card hero = card("Benalish Hero", me, ZoneType.Battlefield);
        Card bears = card("Grizzly Bears", me, ZoneType.Battlefield);
        Card lions = card("Savannah Lions", me, ZoneType.Battlefield);
        String[] asked = new String[1];
        Script model = new Script("CHOICE: 1")
                .on("declare attackers", picks("Benalish Hero", "Grizzly Bears", "Savannah Lions"))
                .on("BANDS:", p -> { asked[0] = p; return picks("Grizzly Bears").apply(p); });
        Combat combat = new Combat(me);
        seat(g, model, model).declareAttackers(me, combat);
        Assert.assertNotNull(asked[0], "the band was the seat's to form");
        Assert.assertSame(combat.getBandOfAttacker(bears), combat.getBandOfAttacker(hero), "Bears joined the Hero's band");
        Assert.assertNotSame(combat.getBandOfAttacker(lions), combat.getBandOfAttacker(hero), "Lions attack alone");
        g.getPhaseHandler().setCombat(combat);
        String seen = new SeatObservation(g, rival).combat();
        Assert.assertTrue(seen.contains("Grizzly Bears") && seen.contains("in a band with"), "the defender sees the band: " + seen);
        // Joining both non-banding creatures is no band: asked again, then each attacks alone.
        g = bareGame(PhaseType.COMBAT_DECLARE_ATTACKERS);
        me = g.getPlayers().get(0);
        hero = card("Benalish Hero", me, ZoneType.Battlefield);
        bears = card("Grizzly Bears", me, ZoneType.Battlefield);
        card("Savannah Lions", me, ZoneType.Battlefield);
        model = new Script("CHOICE: 1").on("declare attackers", picks("Benalish Hero", "Grizzly Bears", "Savannah Lions"))
                .on("BANDS:", picks("Grizzly Bears", "Savannah Lions"));
        combat = new Combat(me);
        seat(g, model, model).declareAttackers(me, combat);
        Assert.assertNotSame(combat.getBandOfAttacker(bears), combat.getBandOfAttacker(hero), "an invalid band is not formed");
        Assert.assertEquals(model.prompts.stream().filter(q -> q.contains("BANDS:")).count(), 2L, "asked once more with the reason");
    }

    /** An attack the engine refuses (Silent Arbiter: one attacker at most) was carried out as picked, and the engine
     *  asked again, forever for a seat that kept the same answer: authored puzzles x_0, x_15 and x_18 (2026-10-20) spent
     *  hours in that loop. The seat is told why and asked once more; a second refused set takes the engine's legal set. */
    @Test
    public void anAttackTheEngineRefusesIsAskedAgainThenMadeLegal() {
        Game g = bareGame(PhaseType.COMBAT_DECLARE_ATTACKERS);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        card("Grizzly Bears", me, ZoneType.Battlefield);
        Card giant = card("Hill Giant", me, ZoneType.Battlefield);
        card("Silent Arbiter", rival, ZoneType.Battlefield);
        Script model = new Script("CHOICE: 1").on("declare attackers", p -> p.contains("not a legal attack")
                ? picks("Hill Giant").apply(p) : picks("Grizzly Bears", "Hill Giant").apply(p));
        Combat combat = new Combat(me);
        PlayerControllerLLM first = seat(g, model, model);
        Player seatPlayer = me;
        String log = LineFindingProbeTest.logOf(() -> first.declareAttackers(seatPlayer, combat));
        Assert.assertEquals(combat.getAttackers(), java.util.Collections.singletonList(giant), "the second answer is used");
        Assert.assertTrue(log.contains("refused by the engine: Grizzly Bears, Hill Giant"), "the refused answer is on the record: " + log);
        Assert.assertTrue(CombatUtil.validateAttackers(combat));
        String again = model.prompts.stream().filter(q -> q.contains("not a legal attack")).findFirst().orElse("");
        Assert.assertTrue(again.contains("at most 1"), "the seat is told the limit: " + again);
        // The same refused set twice: a legal declaration, not a third ask.
        g = bareGame(PhaseType.COMBAT_DECLARE_ATTACKERS);
        me = g.getPlayers().get(0);
        card("Grizzly Bears", me, ZoneType.Battlefield);
        card("Hill Giant", me, ZoneType.Battlefield);
        card("Silent Arbiter", g.getPlayers().get(1), ZoneType.Battlefield);
        model = new Script("CHOICE: 1").on("declare attackers", picks("Grizzly Bears", "Hill Giant"));
        Combat combat2 = new Combat(me);
        seat(g, model, model).declareAttackers(me, combat2);
        Assert.assertTrue(CombatUtil.validateAttackers(combat2), "a refused set twice ends legal: " + combat2.getAttackers());
        Assert.assertEquals(model.prompts.stream().filter(q -> q.contains("declare attackers")).count(), 2L, "asked twice");
    }

    /** The re-ask after a refused attack names the requirement it broke (audit 4, item 5): it said only "breaks an
     *  attack restriction or requirement" when the engine's AttackConstraints can say Juggernaut must attack. */
    @Test
    public void theAttackReAskNamesTheCreatureThatMustAttack() {
        Game g = bareGame(PhaseType.COMBAT_DECLARE_ATTACKERS);
        Player me = g.getPlayers().get(0);
        Card juggernaut = card("Juggernaut", me, ZoneType.Battlefield);
        Card bears = card("Grizzly Bears", me, ZoneType.Battlefield);
        Script model = new Script("CHOICE: 1").on("declare attackers", p -> p.contains("not a legal attack")
                ? picks("Juggernaut", "Grizzly Bears").apply(p) : picks("Grizzly Bears").apply(p));
        Combat combat = new Combat(me);
        g.getPhaseHandler().setCombat(combat);   // the engine's requirement count reads the game's combat
        seat(g, model, model).declareAttackers(me, combat);
        String again = model.prompts.stream().filter(q -> q.contains("not a legal attack")).findFirst().orElse("");
        Assert.assertTrue(again.contains("Juggernaut") && again.contains("attacks this combat if able"),
                "the re-ask names the creature that must attack: " + again.substring(Math.max(0, again.indexOf("not a legal"))));
        Assert.assertTrue(combat.isAttacking(juggernaut) && combat.isAttacking(bears), "the second answer is used");
    }

    /** Under the puzzle prover the refused first set was still noted as a solver choice, so the same final attack
     *  reached with and without a refused try read as two solutions (x_0, x_15, x_18 re-gated on epoch 66). A refused
     *  set never happened: its note is withdrawn. */
    @Test
    public void aRefusedAttackLeavesNoSolverChoiceBehind() {
        Game g = bareGame(PhaseType.COMBAT_DECLARE_ATTACKERS);
        Player me = g.getPlayers().get(0);
        Card bears = card("Grizzly Bears", me, ZoneType.Battlefield);
        card("Hill Giant", me, ZoneType.Battlefield);
        card("Silent Arbiter", g.getPlayers().get(1), ZoneType.Battlefield);
        // include draws, one per candidate: both (refused), then the Bears alone
        PuzzleArms.searchLine = new PuzzleArms.Line(java.util.Arrays.asList(new PuzzleArms.Step("Solver", 2, 1),
                new PuzzleArms.Step("Solver", 2, 1), new PuzzleArms.Step("Solver", 2, 1), new PuzzleArms.Step("Solver", 2, 0)), 5L);
        try {
            Script model = new Script("CHOICE: 1");
            PlayerControllerLLM ctrl = new PlayerControllerLLM(g, me,
                    new forge.ai.LobbyPlayerAi("Solver", null), "Solver", "", model, model, "search");
            me.dangerouslySetController(ctrl);
            Combat combat = new Combat(me);
            ctrl.declareAttackers(me, combat);
            Assert.assertEquals(combat.getAttackers(), java.util.Collections.singletonList(bears));
            Assert.assertFalse(PuzzleArms.searchLine.choices.toString().contains("Hill Giant"),
                    "the refused set is not a choice: " + PuzzleArms.searchLine.choices);
        } finally {
            PuzzleArms.searchLine = null;
        }
    }

    /** Exert and enlist (Forge's AI chose both until 2026-10-17): which attackers, the seat's. */
    @Test
    public void exertAndEnlistAreTheSeats() {
        Game g = bareGame(PhaseType.COMBAT_DECLARE_ATTACKERS);
        Player me = g.getPlayers().get(0);
        Card glory = card("Glorybringer", me, ZoneType.Battlefield);
        Card bears = card("Grizzly Bears", me, ZoneType.Battlefield);
        Script model = new Script("CHOICE: 1").on("EXERT:", picks("Glorybringer")).on("ENLIST:", picks("Grizzly Bears"));
        PlayerControllerLLM ctrl = seat(g, model, model);
        Assert.assertEquals(ctrl.exertAttackers(List.of(glory, bears)), List.of(glory), "exerted");
        Assert.assertEquals(ctrl.enlistAttackers(List.of(glory, bears)), List.of(bears), "enlisted");
    }

    /** Splice onto Arcane, through the cast: Glacial Ray spliced onto Glacial Ray deals 2 + 2, both targets the seat's
     *  (the copied play routine asked Forge's AI whether to go on after splicing). */
    @Test
    public void spliceOntoArcaneIsTheSeats() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        lands(me, "Mountain", "Mountain", "Mountain", "Mountain");
        Card cast = card("Glacial Ray", me, ZoneType.Hand);
        card("Glacial Ray", me, ZoneType.Hand);
        Script model = new Script("CHOICE: 1").on("You have priority", choiceWith("Glacial Ray"))
                .on("SPLICE", p -> "PICKS: 1").on("Choose the TARGET", choiceWith("Rival"));
        playAndResolve(seat(g, model, model), g, "Glacial Ray with a splice");
        Assert.assertTrue(model.prompts.stream().anyMatch(q -> q.contains("SPLICE")), "the splice was the seat's");
        Assert.assertEquals(rival.getLife(), 16, "2 + 2 damage");
        Assert.assertEquals(me.getCardsIn(ZoneType.Hand).size(), 1, "the spliced card stays in hand");
        // With two Mountains the splice cannot be paid: not offered.
        g = bareGame(PhaseType.MAIN1);
        me = g.getPlayers().get(0);
        lands(me, "Mountain", "Mountain");
        card("Glacial Ray", me, ZoneType.Hand);
        card("Glacial Ray", me, ZoneType.Hand);
        model = new Script("CHOICE: 1").on("You have priority", choiceWith("Glacial Ray"))
                .on("SPLICE", p -> "PICKS: 1").on("Choose the TARGET", choiceWith("Rival"));
        playAndResolve(seat(g, model, model), g, "Glacial Ray, splice unaffordable");
        Assert.assertTrue(model.prompts.stream().noneMatch(q -> q.contains("SPLICE")), "an unpayable splice was offered");
    }

    /** A splice SET is checked as a whole (#392): Glacial Ray and Desperate Ritual are each payable onto Lava Spike from
     *  three Mountains, but not both ({2}{R}{R}{R}). The set was accepted, the cast failed and was undone, and Lava Spike
     *  left the menu. Now the seat is asked again with the cost, and its payable set is cast. */
    @Test
    public void aSpliceSetThePoolCannotPayTogetherIsAskedAgain() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        lands(me, "Mountain", "Mountain", "Mountain");
        card("Lava Spike", me, ZoneType.Hand);
        card("Glacial Ray", me, ZoneType.Hand);
        card("Desperate Ritual", me, ZoneType.Hand);
        Script model = new Script("CHOICE: 1").on("You have priority", choiceWith("CAST Lava Spike"))
                .on("SPLICE", p -> p.contains("more than you can pay") ? picks("Glacial Ray").apply(p) : "PICKS: 1,2")
                .on("Choose the TARGET", choiceWith("Rival"));
        playAndResolve(seat(g, model, model), g, "Lava Spike with a payable splice");
        Assert.assertTrue(model.prompts.stream().anyMatch(q -> q.contains("costs more than you can pay, so it would not be cast")),
                "the unpayable set was not asked again with its cost");
        Assert.assertEquals(rival.getLife(), 15, "3 + 2 damage");
        Assert.assertTrue(has(me, ZoneType.Graveyard, "Lava Spike"), "Lava Spike was cast");
    }

    /** A coin flip's call, and the result kept; a damage shield divided. */
    @Test
    public void aFlipCallAndAShieldSplitAreTheSeats() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card clash = card("Mana Clash", me, ZoneType.Hand);
        Card bears = card("Grizzly Bears", me, ZoneType.Battlefield);
        Card lions = card("Savannah Lions", me, ZoneType.Battlefield);
        Script model = new Script("CHOICE: 1").on("call it", choice("Tails")).on("result you keep", choice("Lose the flip"))
                .on("SHIELD", p -> "ALLOC: 0, 2");
        PlayerControllerLLM ctrl = seat(g, model, model);
        Assert.assertFalse(ctrl.chooseFlipResult(clash.getFirstSpellAbility(), me, true), "called tails");
        Assert.assertFalse(ctrl.chooseFlipResult(clash.getFirstSpellAbility(), me, false), "kept the lost flip");
        Map<GameEntity, Integer> affected = new LinkedHashMap<>();
        affected.put(bears, 0);
        affected.put(lions, 0);
        Map<GameEntity, Integer> split = ctrl.divideShield(clash, affected, 2);
        Assert.assertEquals(split.get(lions), Integer.valueOf(2), "both shields on the Lions: " + split);
        Assert.assertNull(split.get(bears), "none on the Bears");
    }

    /** Dice: the roll ignored, the dice rerolled, the roll modified, the swap; a reroll cost the seat cannot pay is
     *  not paid, and the reroll is not asked again in that roll (the engine would ask forever). */
    @Test
    public void diceChoicesAreTheSeats() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card monitor = card("Grizzly Bears", me, ZoneType.Battlefield);
        Script model = new Script("CHOICE: 1").on("roll to ignore", choice("3")).on("dice to reroll", picks("3"))
                .on("raise or lower", choice("15")).on("exchange with power", choice("15"))
                .on("exchange the roll", choice("Toughness"));
        PlayerControllerLLM ctrl = seat(g, model, model);
        Assert.assertEquals(ctrl.chooseRollToIgnore(List.of(3, 15)), Integer.valueOf(3));
        Assert.assertEquals(ctrl.chooseDiceToReroll(List.of(3, 15)), List.of(3));
        Assert.assertEquals(ctrl.chooseRollToModify(List.of(3, 15)), Integer.valueOf(15));
        forge.game.ability.effects.RollDiceEffect.DieRollResult r3 = new forge.game.ability.effects.RollDiceEffect.DieRollResult(3, 3);
        forge.game.ability.effects.RollDiceEffect.DieRollResult r15 = new forge.game.ability.effects.RollDiceEffect.DieRollResult(15, 15);
        Assert.assertSame(ctrl.chooseRollToSwap(List.of(r3, r15)), r15);
        Assert.assertEquals(ctrl.chooseRollSwapValue(List.of("Power", "Toughness"), 15, 2, 2), "Toughness");
        // No mana: the {1} reroll cost is not paid, and the next reroll ask of this roll answers none.
        Assert.assertFalse(ctrl.payCostDuringRoll(new forge.game.cost.Cost("1", false), new forge.game.spellability.SpellAbility.EmptySa(monitor, me)));
        Assert.assertTrue(ctrl.chooseDiceToReroll(List.of(3, 15)).isEmpty(), "not asked again after an unpaid reroll");
        // With a Mountain the cost is paid.
        card("Mountain", me, ZoneType.Battlefield);
        Assert.assertTrue(ctrl.payCostDuringRoll(new forge.game.cost.Cost("1", false), new forge.game.spellability.SpellAbility.EmptySa(monitor, me)));
    }

    /** The Un-set and variant hooks Forge's AI decided (stickers, contraptions, attractions, starting hands, assist):
     *  each is the seat's. */
    @Test
    public void unSetAndVariantChoicesAreTheSeats() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card bears = card("Grizzly Bears", me, ZoneType.Battlefield);
        Card lions = card("Savannah Lions", me, ZoneType.Battlefield);
        forge.game.card.sticker.Sticker word = forge.game.card.sticker.Sticker.parse(bears, "1", Map.of("Kind", "Name", "Word", "Happy"));
        forge.game.card.sticker.Sticker pt = forge.game.card.sticker.Sticker.parse(bears, "2", Map.of("Kind", "PT", "Power", "4", "Toughness", "1"));
        Script model = new Script("CHOICE: 1")
                .on("choose the sticker", choice("4/1")).on("go in the name", choice("Grizzly Happy Bears"))
                .on("keeps its stickers", choiceWith("Savannah Lions")).on("CRANK:", picks("Savannah Lions"))
                .on("SPROCKET:", choice("3")).on("SECTOR:", choice("Blue")).on("PLANAR DIE", choice("Chaos")).on("opening hand you keep", choice("Island"))
                .on("ask a player", choice("Rival")).on("How much generic mana", choice("1"));
        PlayerControllerLLM ctrl = seat(g, model, model);
        Assert.assertSame(ctrl.chooseSticker(List.of(word, pt), bears, null, true), pt, "the P/T sticker");
        Assert.assertEquals(ctrl.chooseStickerNamePosition(word, bears), 1, "between the two words");
        Assert.assertSame(ctrl.chooseCardToKeepStickers(new CardCollection(List.of(bears, lions))), lions);
        Assert.assertEquals(ctrl.chooseContraptionsToCrank(List.of(bears, lions)), List.of(lions), "cranked");
        Assert.assertEquals(ctrl.chooseSprocket(bears, List.of(1, 2, 3)), 3);
        Assert.assertEquals(ctrl.chooseSector(bears, null, List.of("Red", "Blue", "Green")), "Blue");
        Assert.assertEquals(ctrl.choosePDRollToIgnore(List.of(forge.game.PlanarDice.Blank, forge.game.PlanarDice.Chaos)),
                forge.game.PlanarDice.Chaos, "the planar roll ignored");
        forge.game.zone.PlayerZone a = new forge.game.zone.PlayerZone(ZoneType.Hand, me), b = new forge.game.zone.PlayerZone(ZoneType.Hand, me);
        a.add(card("Swamp", me, ZoneType.Library));
        b.add(card("Island", me, ZoneType.Library));
        Assert.assertSame(ctrl.chooseStartingHand(List.of(a, b)), b, "the hand with the Island");
        Assert.assertNull(ctrl.choosePlayerToAssistPayment(new FCollection<>(List.of(rival)), bears.getFirstSpellAbility(), "", 3),
                "pricing asks nobody (an ask there builds a snapshot that prices again)");
        Assert.assertSame(ctrl.inRealPaymentForTest(() -> ctrl.choosePlayerToAssistPayment(new FCollection<>(List.of(rival)),
                bears.getFirstSpellAbility(), "", 3)), rival, "the real payment asks");
        // Helping pay an assist spell: one Mountain, so 0 or 1; the seat pays 1 and the cost drops by it.
        card("Mountain", me, ZoneType.Battlefield);
        forge.game.mana.ManaCostBeingPaid cost = new forge.game.mana.ManaCostBeingPaid(forge.card.mana.ManaCost.get(3));
        SpellAbility theirs = card("Grizzly Bears", rival, ZoneType.Hand).getFirstSpellAbility();
        theirs.setActivatingPlayer(rival);
        Assert.assertTrue(ctrl.helpPayForAssistSpell(cost, theirs, 3, 3));
        Assert.assertEquals(cost.getGenericManaAmount(), 2, "the seat paid {1} of the assist");
    }

    @Test
    public void blocksAreTheModels() {
        Game g = bareGame(PhaseType.COMBAT_DECLARE_BLOCKERS);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card bears = card("Grizzly Bears", me, ZoneType.Battlefield);
        Card lions = card("Savannah Lions", rival, ZoneType.Battlefield);
        Script model = new Script("BLOCKS: Grizzly Bears->Savannah Lions");
        Combat combat = new Combat(rival);
        combat.addAttacker(lions, me);
        seat(g, model, model).declareBlockers(me, combat);
        Assert.assertTrue(combat.getBlockers(lions).contains(bears));
    }

    /** Rules pilot RP_045 (2026-10-18): General Leo Cristophe's "return up to one target creature card" with one
     *  creature card in the graveyard took it without asking ("(only legal)"); no target is legal too. An "up to one"
     *  target with a single candidate is asked, with "No target" offered. */
    @Test
    public void anUpToOneTargetWithOneCandidateIsAskedWithNoTargetOffered() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card bears = card("Grizzly Bears", me, ZoneType.Graveyard);
        Card leo = card("General Leo Cristophe", me, ZoneType.Battlefield);
        SpellAbility trig = leo.getTriggers().iterator().next().ensureAbility();
        trig.setActivatingPlayer(me);
        List<String> asks = new ArrayList<>();
        Script model = new Script("CHOICE: 1").on("TARGET", p -> { asks.add(p); return "CHOICE: 2"; });
        Assert.assertTrue(seat(g, model, model).chooseTargetsFor(trig));
        Assert.assertEquals(asks.size(), 1, "the seat was asked");
        Assert.assertTrue(asks.get(0).contains("No target"), "no target is offered:\n" + asks.get(0));
        Assert.assertFalse(trig.getTargets().contains(bears), "the seat's 'no target' stands");
    }

    /** Rules pilot RP_026 (2026-10-18): Forge Anew ("you may pay {0} rather than pay the equip cost of the first equip
     *  ability you activate during each of your turns") with no mana: equip was legal and never on the menu, which
     *  expanded alternative costs for spells only. */
    @Test
    public void anAlternativeCostForAnActivatedAbilityIsOffered() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        card("Forge Anew", me, ZoneType.Battlefield);
        card("Bonesplitter", me, ZoneType.Battlefield);
        card("Grizzly Bears", me, ZoneType.Battlefield);
        g.getAction().checkStaticAbilities();
        Script model = new Script("CHOICE: 1");
        PlayerControllerLLM ctrl = seat(g, model, model);
        ctrl.chooseSpellAbilityToPlay();
        String ask = PromptFidelityTest.promptWith(model, "You have priority");
        Assert.assertTrue(ask.contains("Bonesplitter") && ask.contains("Equip"), "equip for {0} is on the menu:\n" + ask);
    }

    /** prove-v3 PS_WAR0a (2026-10-18): Forge's static AiCache is cleared only by Forge's AI, when it chooses a play
     *  (AiController.chooseSpellAbilityToPlay). A model seat never cleared it: answers cached against this game
     *  (isPreventCombatDamageThisTurn, keyed by the game) stayed for the whole game, and every finished game stayed
     *  reachable (the puzzle prover ran out of heap after ~550 rollouts). The seat clears it where Forge's AI does. */
    @Test
    public void theSeatClearsForgesAiCacheWhereForgesAiDoes() {
        Game g = bareGame(PhaseType.MAIN1);
        Object probe = new Object();
        Assert.assertEquals((int) forge.ai.AiCache.getCached("harness-probe", () -> 1, null, probe), 1);
        Assert.assertEquals((int) forge.ai.AiCache.getCached("harness-probe", () -> 2, null, probe), 1, "cached");
        Script model = new Script("CHOICE: 1");
        seat(g, model, model).chooseSpellAbilityToPlay();
        Assert.assertEquals((int) forge.ai.AiCache.getCached("harness-probe", () -> 3, null, probe), 3, "cleared by the seat");
        forge.ai.AiCache.clear();
    }

    /** Rules pilot RP_108 (2026-10-18): Deflecting Palm's "choose a source" offered Forge's section headers
     *  ("--PERMANENTS:--", "--SPELLS ON THE STACK:--", ChooseSourceEffect's divider cards) as options; the engine asks
     *  again when one is picked, so a model that picked one spent a call and was asked the same thing. Not options. */
    @Test
    public void choiceListDividersAreNotOptions() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card div = new Card(-1, g);
        div.setName("--PERMANENTS:--");
        Card bears = card("Grizzly Bears", rival, ZoneType.Battlefield);
        Card lions = card("Savannah Lions", rival, ZoneType.Battlefield);
        forge.util.collect.FCollection<Card> list = new forge.util.collect.FCollection<>(Arrays.asList(div, bears, lions));
        List<String> asks = new ArrayList<>();
        Script model = new Script("CHOICE: 1").on("source", p -> { asks.add(p); return "CHOICE: 1"; });
        Card pick = seat(g, model, model).chooseSingleEntityForEffect(list, null, null, "Choose a source", false, null, null);
        Assert.assertEquals(pick, bears, "the first real source");
        Assert.assertEquals(asks.size(), 1);
        Assert.assertFalse(asks.get(0).contains("--PERMANENTS"), "no divider on the menu:\n" + asks.get(0));
    }

    /** Rules pilot RP_175 (2026-10-19): Mishra's Factory's "{1}: becomes a 2/2" was never offered when the Factory's own
     *  mana was the only source; Forge AI's mana chooser skips an ability's own card ("this rarely seems like a good
     *  idea"). Tapping it to pay is legal (owner: a legal action is never hidden). */
    @Test
    public void aCardMayPayForItsOwnAbility() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        card("Mishra's Factory", me, ZoneType.Battlefield);
        Script model = new Script("CHOICE: 1");
        seat(g, model, model).chooseSpellAbilityToPlay();
        String ask = PromptFidelityTest.promptWith(model, "You have priority");
        Assert.assertTrue(ask.contains("ACTIVATE Mishra's Factory") && ask.contains("Assembly-Worker"),
                "the animate ability is on the menu:\n" + ask);
    }

    /** Rules pilot RP_197 (2026-10-19): Omen Machine casts Terminus "without paying its mana cost if able" while the
     *  opponent's Sphere of Resistance adds {1}. No player is made to activate a mana ability (CR 605.3a), so the seat
     *  may leave the {1} unpaid and the spell is not cast; Forge paid it with a Mountain unasked. */
    @Test
    public void aForcedFreeCastWithATaxAsksWhetherToPayIt() {
        Game g = bareGame(PhaseType.UPKEEP);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card mountain = card("Mountain", me, ZoneType.Battlefield);
        card("Sphere of Resistance", rival, ZoneType.Battlefield);
        Card terminus = card("Terminus", me, ZoneType.Exile);
        g.getAction().checkStaticAbilities();
        Script model = new Script("CHOICE: 2");
        PlayerControllerLLM ctrl = seat(g, model, model);
        SpellAbility free = terminus.getFirstSpellAbility().copyWithNoManaCost(me);
        free.getPayCosts().setMandatory(true);
        Assert.assertFalse(ctrl.playSaFromPlayEffect(free), "the seat declined the {1}: nothing is cast");
        Assert.assertFalse(mountain.isTapped(), "the Mountain stays untapped");
        Assert.assertTrue(terminus.isInZone(ZoneType.Exile), "Terminus stays in exile");
        Assert.assertEquals(model.prompts.size(), 1, "one ask: pay the tax or not");
        Assert.assertTrue(model.prompts.get(0).contains("{1}"), model.prompts.get(0));
    }

    /** Rules pilot RP_209 (2026-10-19): suspend's cast asked "Do you want to play Living End?" and, after YES, the
     *  play-from-effect ask offered "Do not cast it" again: one decision asked twice. An optional cast the engine has
     *  just confirmed for the card is not asked again. */
    @Test
    public void anOptionalCastAlreadyConfirmedIsNotAskedAgain() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card heist = card("Arcane Heist", me, ZoneType.Hand);
        Card spike = card("Divination", me, ZoneType.Exile);   // no target, no mode: nothing else to ask
        Script model = new Script("CHOICE: 1");
        PlayerControllerLLM ctrl = seat(g, model, model);
        SpellAbility play = heist.getFirstSpellAbility();
        play.setActivatingPlayer(me);
        Assert.assertTrue(ctrl.confirmAction(play, null, "Do you want to play Divination?", null, spike, null));
        SpellAbility free = spike.getFirstSpellAbility().copyWithNoManaCost(me);
        ctrl.playSaFromPlayEffect(free);
        Assert.assertEquals(model.prompts.size(), 1, "asked twice:\n" + String.join("\n----\n", model.prompts));
        Assert.assertEquals(ctrl.playsNotMade(), 0, "Divination was cast");
    }

    /** A cast the seat chose through an effect that then does not happen is counted, so a written line that chose it is
     *  void (pr-review of #276): Concentrate, mana value 4, cast free "if able" under the opponent's Gaddock Teeg. */
    @Test
    public void anEffectCastAStaticForbidsIsCountedAsNotMade() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        card("Gaddock Teeg", rival, ZoneType.Battlefield);
        Card concentrate = card("Concentrate", me, ZoneType.Exile);
        g.getAction().checkStaticAbilities();
        Script model = new Script("CHOICE: 1");
        PlayerControllerLLM ctrl = seat(g, model, model);
        SpellAbility free = concentrate.getFirstSpellAbility().copyWithNoManaCost(me);
        free.getPayCosts().setMandatory(true);
        Assert.assertFalse(ctrl.playSaFromPlayEffect(free), "Gaddock Teeg forbids it");
        Assert.assertTrue(concentrate.isInZone(ZoneType.Exile), "Concentrate stays in exile");
        Assert.assertEquals(ctrl.playsNotMade(), 1);
    }

    /** An effect cast tests its cost with Forge AI's check, which obeys Gitaxian Probe's AI-only "never pay life" hint;
     *  the seat's cast runs with it hidden, so with no blue source Probe is cast for 2 life (pr-review of #277). */
    @Test
    public void anEffectCastOfAPhyrexianSpellIsPaidWithLife() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        card("Mountain", me, ZoneType.Battlefield);
        Card probe = card("Gitaxian Probe", me, ZoneType.Exile);
        Script model = new Script("CHOICE: 1").on("An effect lets you", choice("Cast it"));
        PlayerControllerLLM ctrl = seat(g, model, model);
        SpellAbility play = probe.getFirstSpellAbility();
        play.setActivatingPlayer(me);
        Assert.assertTrue(ctrl.playSaFromPlayEffect(play), "the Probe was refused by the AI's cost check");
        Assert.assertEquals(me.getLife(), 18);
        Assert.assertEquals(ctrl.playsNotMade(), 0);
    }

    /** A land play goes through the inherited play routine, which returns true whatever happened, so the count reads the
     *  game: a land played counts nothing, a second land drop the engine refuses counts one (pr-review of #276). */
    @Test
    public void aLandPlayIsCountedOnlyWhenTheEngineRefusesIt() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card forest = card("Forest", me, ZoneType.Hand);
        Card island = card("Island", me, ZoneType.Hand);
        boolean[] first = {true};
        Script model = new Script("CHOICE: 1").on("You have priority", p -> {
            String land = first[0] ? "PLAY LAND Forest" : "PLAY LAND Island";
            first[0] = false;
            return choiceWith(land).apply(p);
        });
        PlayerControllerLLM ctrl = seat(g, model, model);
        List<SpellAbility> playForest = ctrl.chooseSpellAbilityToPlay(), playIsland = ctrl.chooseSpellAbilityToPlay();
        Assert.assertEquals(playForest.get(0).getHostCard(), forest, "fixture: the Forest first");
        Assert.assertEquals(playIsland.get(0).getHostCard(), island, "fixture: then the Island");
        ctrl.playChosenSpellAbility(playForest.get(0));
        Assert.assertTrue(forest.isInZone(ZoneType.Battlefield));
        Assert.assertEquals(ctrl.playsNotMade(), 0, "the Forest was played");
        ctrl.playChosenSpellAbility(playIsland.get(0));
        Assert.assertTrue(island.isInZone(ZoneType.Hand), "one land a turn");
        Assert.assertEquals(ctrl.playsNotMade(), 1, "the refused Island is counted");
    }

    /** runs/loop/g27 T18 (2026-10-19): after epoch 59 let a card pay for its own ability, Rishadan Port's "{1}, {T}: Tap
     *  target land" was offered with Port as the only source; Port cannot tap for mana and tap as the cost, so the cast
     *  failed ("Didn't find what to pay"). A card pays for its own ability only when the two do not both tap it. */
    @Test
    public void aCardThatMustTapForItsAbilityCannotAlsoTapForItsMana() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        card("Rishadan Port", me, ZoneType.Battlefield);
        card("Island", rival, ZoneType.Battlefield);
        card("Forest", me, ZoneType.Hand);   // a land drop on the menu, so the seat is asked; it pays for nothing
        Script model = new Script("CHOICE: 1");
        seat(g, model, model).chooseSpellAbilityToPlay();
        String ask = PromptFidelityTest.promptWith(model, "You have priority");
        Assert.assertFalse(ask.contains("Tap target land"), "Port's tap ability cannot be paid:\n" + ask);
    }

    /** Rules pilot RP_185 (2026-10-19): with a block requirement, the random and search arms redrew up to 64 times and
     *  then kept an illegal block set (most draws break "all creatures able to block it do so"). A failed draw now takes
     *  a legal block set from the engine's own check. Ten creatures must all block Prized Unicorn. */
    @Test
    public void anArmUnderABlockRequirementDeclaresALegalBlock() {
        Game g = bareGame(PhaseType.COMBAT_DECLARE_BLOCKERS);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        List<Card> mine = new ArrayList<>();
        for (int i = 0; i < 10; i++) mine.add(card("Grizzly Bears", me, ZoneType.Battlefield));
        Card unicorn = card("Prized Unicorn", rival, ZoneType.Battlefield);
        Script model = new Script("CHOICE: 1");
        PlayerControllerLLM ctrl = new PlayerControllerLLM(g, me,
                new forge.ai.LobbyPlayerAi("Seat", null), "Seat", "", model, model, "random");
        me.dangerouslySetController(ctrl);
        Combat combat = new Combat(rival);
        combat.addAttacker(unicorn, me);
        g.getAction().checkStaticAbilities();
        ctrl.declareBlockers(me, combat);
        Assert.assertNull(forge.game.combat.CombatUtil.validateBlocks(combat, me), "the block set is legal");
        Assert.assertEquals(combat.getBlockers(unicorn).size(), 10, "every Bear blocks the Unicorn");
    }

    /** Rules pilot RP_007 (2026-10-18): the engine checks a block's requirements and restrictions only for its own
     *  GUI (InputBlock calls CombatUtil.validateBlocks), so a menace attacker blocked by one creature stood. An
     *  illegal block set goes back to the seat with the engine's reason. */
    @Test
    public void aMenaceAttackerBlockedByOneCreatureIsSentBack() {
        Game g = bareGame(PhaseType.COMBAT_DECLARE_BLOCKERS);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        card("Grizzly Bears", me, ZoneType.Battlefield);
        Card brute = card("Boggart Brute", rival, ZoneType.Battlefield);
        List<String> asks = new ArrayList<>();
        Script model = new Script("CHOICE: 1").on("declare blockers", p -> {
            asks.add(p);
            return asks.size() == 1 ? "BLOCKS: Grizzly Bears->Boggart Brute" : "BLOCKS: NONE"; });
        Combat combat = new Combat(rival);
        combat.addAttacker(brute, me);
        g.getAction().checkStaticAbilities();
        seat(g, model, model).declareBlockers(me, combat);
        Assert.assertTrue(combat.getBlockers(brute).isEmpty(), "one blocker on a menace creature does not stand");
        Assert.assertEquals(asks.size(), 2, "the seat was asked again");
        Assert.assertTrue(asks.get(1).contains("cannot be blocked with 1"), "with the engine's reason:\n" + asks.get(1));
    }

    /** Prized Unicorn: "All creatures able to block Prized Unicorn do so." A seat that blocks nothing is sent back. */
    @Test
    public void aBlockRequirementTheSeatIgnoredIsSentBack() {
        Game g = bareGame(PhaseType.COMBAT_DECLARE_BLOCKERS);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card bears = card("Grizzly Bears", me, ZoneType.Battlefield);
        Card unicorn = card("Prized Unicorn", rival, ZoneType.Battlefield);
        List<String> asks = new ArrayList<>();
        Script model = new Script("CHOICE: 1").on("declare blockers", p -> {
            asks.add(p);
            return asks.size() == 1 ? "BLOCKS: NONE" : "BLOCKS: Grizzly Bears->Prized Unicorn"; });
        Combat combat = new Combat(rival);
        combat.addAttacker(unicorn, me);
        g.getAction().checkStaticAbilities();
        seat(g, model, model).declareBlockers(me, combat);
        Assert.assertTrue(combat.getBlockers(unicorn).contains(bears), "the required block stands");
        Assert.assertTrue(asks.size() == 2 && asks.get(1).contains("must block"), "sent back with the reason: " + asks);
    }

    /** Issue #311 (harness-env grader, combat.block.must-block): a seat told the requirement that still declares no
     *  blocks kept "no blocks", which the requirement forbids, and the engine checks blocks only for its own GUI. After
     *  the re-ask the declaration stands only if it is legal; otherwise a fixed legal set is taken, never Forge's AI. */
    @Test
    public void aSeatThatKeepsIgnoringABlockRequirementStillDeclaresALegalBlock() {
        Game g = bareGame(PhaseType.COMBAT_DECLARE_BLOCKERS);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card bears = card("Grizzly Bears", me, ZoneType.Battlefield);
        Card giant = card("Hill Giant", me, ZoneType.Battlefield);
        Card unicorn = card("Prized Unicorn", rival, ZoneType.Battlefield);
        List<String> asks = new ArrayList<>();
        Script model = new Script("CHOICE: 1").on("declare blockers", p -> { asks.add(p); return "BLOCKS: NONE"; });
        Combat combat = new Combat(rival);
        combat.addAttacker(unicorn, me);
        g.getAction().checkStaticAbilities();
        PlayerControllerLLM ctrl = seat(g, model, model);
        String log = LineFindingProbeTest.logOf(() -> ctrl.declareBlockers(me, combat));
        Assert.assertTrue(asks.size() >= 2 && asks.get(asks.size() - 1).contains("must"), "told the requirement first: " + asks);
        Assert.assertNull(forge.game.combat.CombatUtil.validateBlocks(combat, me), "the declared blocks are legal");
        Assert.assertTrue(combat.getBlockers(unicorn).containsAll(Arrays.asList(bears, giant)), "both block the Unicorn");
        // The set the harness took is its decision, so it has an auto row (text: illegal twice; tool: the answer lost).
        Assert.assertTrue(log.matches("(?s).*\\[AUTO-LEGAL\\] blockers\\((illegal-twice|unparsed)\\)->legal 2.*"), log);
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0, "Forge's AI is never asked");
    }

    /** pr-review of #311: past MAX_BLOCK_SETS combinations legalBlockSets gives up, and the fallback kept "no blocks"
     *  again. Thirteen Bears under Prized Unicorn are 2^13 = 8192 sets (a Bear that must block the Unicorn cannot block
     *  the Lions, CombatUtil.canBlock); the fallback still finds the legal one, every Bear on the Unicorn. */
    @Test
    public void aBlockRequirementPastTheSetLimitStillGetsALegalFallback() {
        Game g = bareGame(PhaseType.COMBAT_DECLARE_BLOCKERS);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        for (int i = 0; i < 13; i++) card("Grizzly Bears", me, ZoneType.Battlefield);
        Card lions = card("Savannah Lions", rival, ZoneType.Battlefield);
        Card unicorn = card("Prized Unicorn", rival, ZoneType.Battlefield);
        Script model = new Script("CHOICE: 1").on("declare blockers", p -> "BLOCKS: NONE");
        Combat combat = new Combat(rival);
        combat.addAttacker(lions, me);
        combat.addAttacker(unicorn, me);
        g.getAction().checkStaticAbilities();
        PlayerControllerLLM ctrl = seat(g, model, model);
        ctrl.declareBlockers(me, combat);
        Assert.assertNull(forge.game.combat.CombatUtil.validateBlocks(combat, me), "the declared blocks are legal");
        Assert.assertEquals(combat.getBlockers(unicorn).size(), 13, "every Bear blocks the Unicorn");
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0, "Forge's AI is never asked");
    }

    /** Round-2 review of #314: Silent Arbiter's "No more than one creature can block each combat" is enforced only by
     *  CombatUtil.canBlock against the combat so far (CombatUtil.java:434); validateBlocks never counts blockers. A model
     *  that blocks the Unicorn with both creatures does not get both: the answer tool's check refuses the set, the text
     *  path drops the pair past the cap; one creature blocks, and that one-creature block is accepted although the
     *  engine's requirement check (which ignores the cap) refuses it. The fallback under a cap is reached by the two
     *  tests after this one. */
    @Test
    public void aBlockOverTheGlobalCapIsNotDeclared() {
        Game g = bareGame(PhaseType.COMBAT_DECLARE_BLOCKERS);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        card("Grizzly Bears", me, ZoneType.Battlefield);
        card("Hill Giant", me, ZoneType.Battlefield);
        card("Silent Arbiter", rival, ZoneType.Battlefield);
        Card unicorn = card("Prized Unicorn", rival, ZoneType.Battlefield);
        List<String> asks = new ArrayList<>();
        Script model = new Script("CHOICE: 1").on("declare blockers", p -> { asks.add(p);
            return asks.size() == 1 ? "BLOCKS: Grizzly Bears->Prized Unicorn, Hill Giant->Prized Unicorn" : "BLOCKS: NONE"; });
        Combat combat = new Combat(rival);
        combat.addAttacker(unicorn, me);
        g.getAction().checkStaticAbilities();
        PlayerControllerLLM ctrl = seat(g, model, model);
        ctrl.declareBlockers(me, combat);
        Assert.assertEquals(combat.getBlockers(unicorn).size(), 1, "one creature blocks under Silent Arbiter");
        // Not CombatUtil.validateBlocks: its requirement test ignores the cap, so here it refuses every block set.
        Assert.assertNull(PlayerControllerLLM.blocksError(combat, me, new ArrayList<>()), "the block is legal");
        // The answer tool's check is blocksError, so the two-creature set is sent back with the cap; the text path
        // drops the pair past the cap (CombatUtil.canBlock against the combat so far).
        List<Card[]> both = new ArrayList<>();
        for (Card c : me.getCreaturesInPlay()) both.add(new Card[] {c, unicorn});
        Assert.assertEquals(PlayerControllerLLM.blocksError(combat, me, both),
                "no more than 1 creature can block each combat.");
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0, "Forge's AI is never asked");
    }

    /** Round-3 review of #314 (CR 509.1c): under Silent Arbiter, Hill Giant must block Grizzly Bears (a creature-side
     *  requirement) and Llanowar Elves has none. Elves on Savannah Lions obeys no requirement where Giant on the Bears
     *  obeys one, so it is refused, though validateBlocks' first objection is only about the Giant not blocking. The
     *  seat answers it, then no blocks; the fallback takes Giant on the Bears. Silent Arbiter also says "No more than
     *  one creature can attack each combat"; the fixture puts two attackers in combat with combat.addAttacker, which
     *  never checks attack restrictions, on purpose: only the block cap is under test, and a block-only cap (Mirri,
     *  Weatherlight Duelist) exists only as the effect her attack trigger creates. */
    @Test
    public void atTheCapABlockThatObeysFewerRequirementsIsRefused() {
        Game g = bareGame(PhaseType.COMBAT_DECLARE_BLOCKERS);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card giant = card("Hill Giant", me, ZoneType.Battlefield);
        Card elves = card("Llanowar Elves", me, ZoneType.Battlefield);
        card("Silent Arbiter", rival, ZoneType.Battlefield);
        Card bears = card("Grizzly Bears", rival, ZoneType.Battlefield);
        Card lions = card("Savannah Lions", rival, ZoneType.Battlefield);
        giant.addMustBlockCard(g.getNextTimestamp(), bears);
        List<String> asks = new ArrayList<>();
        Script model = new Script("CHOICE: 1").on("declare blockers", p -> { asks.add(p);
            return asks.size() == 1 ? "BLOCKS: Llanowar Elves->Savannah Lions" : "BLOCKS: NONE"; });
        Combat combat = new Combat(rival);
        combat.addAttacker(bears, me);
        combat.addAttacker(lions, me);
        g.getAction().checkStaticAbilities();
        List<Card[]> swap = new ArrayList<>();
        swap.add(new Card[] {elves, lions});
        Assert.assertNotNull(PlayerControllerLLM.blocksError(combat, me, swap), "Elves on the Lions is refused");
        PlayerControllerLLM ctrl = seat(g, model, model);
        String log = LineFindingProbeTest.logOf(() -> ctrl.declareBlockers(me, combat));
        Assert.assertEquals(combat.getBlockers(bears), Arrays.asList(giant), "the Giant blocks the Bears");
        Assert.assertTrue(combat.getBlockers(lions).isEmpty(), "nothing blocks the Lions");
        Assert.assertTrue(log.contains("->legal 1"), "the fallback took it: " + log);
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0, "Forge's AI is never asked");
    }

    /** Round-3 review of #314: under Silent Arbiter with Prized Unicorn attacking, Mogg Flunkies ("can't attack or block
     *  alone") blocking alone is illegal, but validateBlocks' first objection is the Bears' requirement (its requirement
     *  loop runs before its restriction loop), which hid the Flunkies'. The fallback takes the Bears. */
    @Test
    public void atTheCapAHiddenBlockRestrictionIsStillSeen() {
        Game g = bareGame(PhaseType.COMBAT_DECLARE_BLOCKERS);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card flunkies = card("Mogg Flunkies", me, ZoneType.Battlefield);
        Card bears = card("Grizzly Bears", me, ZoneType.Battlefield);
        card("Silent Arbiter", rival, ZoneType.Battlefield);
        Card unicorn = card("Prized Unicorn", rival, ZoneType.Battlefield);
        List<String> asks = new ArrayList<>();
        Script model = new Script("CHOICE: 1").on("declare blockers", p -> { asks.add(p);
            return asks.size() == 1 ? "BLOCKS: Mogg Flunkies->Prized Unicorn" : "BLOCKS: NONE"; });
        Combat combat = new Combat(rival);
        combat.addAttacker(unicorn, me);
        g.getAction().checkStaticAbilities();
        List<Card[]> alone = new ArrayList<>();
        alone.add(new Card[] {flunkies, unicorn});
        String err = PlayerControllerLLM.blocksError(combat, me, alone);
        Assert.assertTrue(err != null && err.contains("can't block alone"), "the Flunkies alone is refused: " + err);
        PlayerControllerLLM ctrl = seat(g, model, model);
        String log = LineFindingProbeTest.logOf(() -> ctrl.declareBlockers(me, combat));
        Assert.assertEquals(combat.getBlockers(unicorn), Arrays.asList(bears), "the Bears block the Unicorn");
        Assert.assertTrue(log.contains("->legal 1"), "the fallback took it: " + log);
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0, "Forge's AI is never asked");
    }

    /** Round-2 review of #314: the increasing-size search. Thirteen Bears under Prized Unicorn are 8192 sets, past
     *  MAX_BLOCK_SETS, and Silent Arbiter makes both whole-board sets (every Bear on the Unicorn) illegal; the search
     *  finds the one-Bear block. */
    @Test
    public void pastTheSetLimitTheSearchFindsTheSmallLegalBlock() {
        Game g = bareGame(PhaseType.COMBAT_DECLARE_BLOCKERS);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        for (int i = 0; i < 13; i++) card("Grizzly Bears", me, ZoneType.Battlefield);
        card("Silent Arbiter", rival, ZoneType.Battlefield);
        Card unicorn = card("Prized Unicorn", rival, ZoneType.Battlefield);
        Combat combat = new Combat(rival);
        combat.addAttacker(unicorn, me);
        g.getAction().checkStaticAbilities();
        List<Card[]> set = PlayerControllerLLM.legalBlockSet(combat, me);
        Assert.assertNotNull(set, "a legal set is found");
        Assert.assertEquals(set.size(), 1, "the one-Bear block");
        Assert.assertNull(PlayerControllerLLM.blocksError(combat, me, set), "and it is legal");
    }

    /** restrictionError is a copy of the restriction half of CombatUtil.validateBlocks (follow-up to #314). With no
     *  block requirement in play validateBlocks' requirement half finds nothing, so the two must agree on every set:
     *  legal or not, and word for word where both object. Each branch of the copy is reached on both sides of its
     *  bound (the two "alone" keywords, "at least two other creatures", "greater power", menace), and Mogg Flunkies
     *  alone on the menace Brute breaks both rules at once, so the order of the two loops is pinned too. A drift in a
     *  branch these sets reach (an engine bump, an edit to the copy) fails here, not in a game at the block cap. */
    @Test
    public void theBlockRestrictionCopyAgreesWithTheEngine() {
        Game g = bareGame(PhaseType.COMBAT_DECLARE_BLOCKERS);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card flunkies = card("Mogg Flunkies", me, ZoneType.Battlefield);
        Card bears = card("Grizzly Bears", me, ZoneType.Battlefield);
        Card giant = card("Hill Giant", me, ZoneType.Battlefield);
        Card hulk = card("Craven Hulk", me, ZoneType.Battlefield);              // can't block alone
        Card conscripts = card("Orcish Conscripts", me, ZoneType.Battlefield);  // unless two others block
        Card okk = card("Okk", me, ZoneType.Battlefield);                       // unless greater power blocks
        Card wurm = card("Craw Wurm", me, ZoneType.Battlefield);
        Card lions = card("Savannah Lions", rival, ZoneType.Battlefield);
        Card brute = card("Boggart Brute", rival, ZoneType.Battlefield);
        Combat combat = new Combat(rival);
        combat.addAttacker(lions, me);
        combat.addAttacker(brute, me);
        g.getAction().checkStaticAbilities();
        Card[][][] sets = {
            {},
            {{flunkies, lions}},
            {{flunkies, lions}, {bears, lions}},
            {{flunkies, lions}, {bears, brute}},
            {{bears, brute}},
            {{bears, brute}, {giant, brute}},
            {{flunkies, brute}, {bears, brute}},
            {{bears, lions}, {giant, brute}},
            {{hulk, lions}},
            {{hulk, lions}, {bears, lions}},
            {{conscripts, lions}, {bears, lions}},
            {{conscripts, lions}, {bears, lions}, {giant, lions}},
            {{okk, lions}, {bears, lions}},
            {{okk, lions}, {wurm, lions}},
            {{flunkies, brute}},
        };
        int objected = 0;
        for (Card[][] set : sets) {
            for (Card[] pr : set) combat.addBlocker(pr[1], pr[0]);
            try {
                CardCollection blocking = new CardCollection(combat.getAllBlockers());
                String copy = PlayerControllerLLM.restrictionError(combat, blocking);
                String engine = CombatUtil.validateBlocks(combat, me);
                Assert.assertEquals(copy, engine, "set " + Arrays.deepToString(set));
                if (engine != null) objected++;
            } finally {
                for (Card[] pr : set) combat.removeBlockAssignment(pr[1], pr[0]);
            }
        }
        Assert.assertEquals(objected, 8, "Flunkies, Hulk, Conscripts and Okk refused once each, menace by one"
                + " three times, Flunkies alone on the Brute once");
    }

    /** pr-review of #311: the no-model branch (the floor seat, or a spent budget) declared no blocks under a block
     *  requirement too. It takes the same fixed legal set, as an auto row. */
    @Test
    public void aSeatWithNoModelBlocksLegallyUnderABlockRequirement() {
        Game g = bareGame(PhaseType.COMBAT_DECLARE_BLOCKERS);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card bears = card("Grizzly Bears", me, ZoneType.Battlefield);
        Card unicorn = card("Prized Unicorn", rival, ZoneType.Battlefield);
        Script model = new Script("CHOICE: 1");
        PlayerControllerLLM ctrl = new PlayerControllerLLM(g, me,
                new forge.ai.LobbyPlayerAi("Seat", null), "Seat", "", model, model, "floor");
        me.dangerouslySetController(ctrl);
        Combat combat = new Combat(rival);
        combat.addAttacker(unicorn, me);
        g.getAction().checkStaticAbilities();
        String log = LineFindingProbeTest.logOf(() -> ctrl.declareBlockers(me, combat));
        Assert.assertNull(forge.game.combat.CombatUtil.validateBlocks(combat, me), "the declared blocks are legal");
        Assert.assertTrue(combat.getBlockers(unicorn).contains(bears), "the Bears block the Unicorn");
        Assert.assertTrue(log.contains("[AUTO-LEGAL] blockers(no-model)->legal 1"), log);
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0, "Forge's AI is never asked");
    }

    /** A creature that can block any number of creatures may block both attackers (each blocker blocked once,
     *  whatever the card said): the label says so, and both blocks stand. */
    @Test
    public void aBlockerThatCanBlockMoreBlocksMore() {
        Game g = bareGame(PhaseType.COMBAT_DECLARE_BLOCKERS);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card guard = card("Palace Guard", me, ZoneType.Battlefield);
        Card bears = card("Grizzly Bears", rival, ZoneType.Battlefield);
        Card lions = card("Savannah Lions", rival, ZoneType.Battlefield);
        String[] asked = new String[1];
        Script model = new Script("CHOICE: 1").on("declare blockers", p -> { asked[0] = p;
            return "BLOCKS: Palace Guard->Grizzly Bears, Palace Guard->Savannah Lions"; });
        Combat combat = new Combat(rival);
        combat.addAttacker(bears, me);
        combat.addAttacker(lions, me);
        g.getAction().checkStaticAbilities();
        seat(g, model, model).declareBlockers(me, combat);
        Assert.assertTrue(asked[0] != null && asked[0].contains("can block any number of attackers"), "the label says so: " + asked[0]);
        Assert.assertTrue(combat.getBlockers(bears).contains(guard), "the Guard blocks the Bears");
        Assert.assertTrue(combat.getBlockers(lions).contains(guard), "and the Lions");
    }

    /** A trampler's split over one blocker, and the order of damage over two. */
    @Test
    public void combatDamageIsAssignedTheModelsWay() {
        Game g = bareGame(PhaseType.COMBAT_DAMAGE);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card wurm = card("Colossal Dreadmaw", me, ZoneType.Battlefield);
        Card bears = card("Grizzly Bears", rival, ZoneType.Battlefield);
        Card lions = card("Savannah Lions", rival, ZoneType.Battlefield);
        Script model = new Script("CHOICE: 1")
                .on("is blocked by 2 creatures", picks("Savannah Lions", "Grizzly Bears"))
                .on("COMBAT DAMAGE ASSIGNMENT", p -> "ALLOC: 6, 0");
        PlayerControllerLLM ctrl = seat(g, model, model);
        Map<Card, Integer> one = ctrl.assignCombatDamage(wurm, new CardCollection(bears), new CardCollection(), 6, rival, false);
        Assert.assertEquals(one.get(bears), Integer.valueOf(6), "all to the blocker: " + one);
        Map<Card, Integer> two = ctrl.assignCombatDamage(wurm, new CardCollection(Arrays.asList(bears, lions)), new CardCollection(), 6, rival, false);
        Assert.assertEquals(two.get(lions), Integer.valueOf(1), "lethal to the Lions first: " + two);
    }

    /** Since the 2024 rules (Forge's default here: GameRules.orderCombatants false), an attacker divides its combat damage
     *  among its blockers as its controller chooses. The seat was asked only an order, with damage cascading lethal-first,
     *  so a split like "all 6 on the second blocker" was never on offer (a legal action hidden; found writing rules
     *  puzzles, batch 5). The amounts are the seat's now. */
    @Test
    public void freelyDividedCombatDamageGoesWhereTheSeatSays() {
        Game g = bareGame(PhaseType.COMBAT_DAMAGE);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card wurm = card("Craw Wurm", me, ZoneType.Battlefield);
        Card bears = card("Grizzly Bears", rival, ZoneType.Battlefield), elves = card("Llanowar Elves", rival, ZoneType.Battlefield);
        Script model = new Script("CHOICE: 1").on("COMBAT DAMAGE ASSIGNMENT", p -> "ALLOC: 0, 6");
        Map<Card, Integer> r = seat(g, model, model).assignCombatDamage(wurm, new CardCollection(Arrays.asList(bears, elves)), null, 6, rival, true);
        Assert.assertEquals(r.get(elves), Integer.valueOf(6), "all six on the Elves: " + r);
        Assert.assertEquals(r.getOrDefault(bears, 0), Integer.valueOf(0));
    }

    /** A trampler over one blocker may give it more than lethal and trample the rest: any split with lethal on the
     *  blocker is legal, not only "max trample" or "all to the blocker". A split that tramples over before the blocker
     *  has lethal goes back to the seat with the reason. */
    @Test
    public void aTramplersSplitIsTheSeatsWithinTheRule() {
        Game g = bareGame(PhaseType.COMBAT_DAMAGE);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card dreadmaw = card("Colossal Dreadmaw", me, ZoneType.Battlefield);
        Card bears = card("Grizzly Bears", rival, ZoneType.Battlefield);
        List<String> asks = new ArrayList<>();
        Script model = new Script("CHOICE: 1").on("COMBAT DAMAGE ASSIGNMENT", p -> { asks.add(p);
            return asks.size() == 1 ? "ALLOC: 1, 5" : "ALLOC: 3, 3"; });
        Map<Card, Integer> r = seat(g, model, model).assignCombatDamage(dreadmaw, new CardCollection(bears), null, 6, rival, true);
        Assert.assertEquals(asks.size(), 2, "the split that skipped lethal was sent back");
        Assert.assertTrue(asks.get(1).contains("lethal"), "with the reason:\n" + asks.get(1));
        Assert.assertEquals(r.get(bears), Integer.valueOf(3), "three on the Bears: " + r);
        Assert.assertEquals(r.get(null), Integer.valueOf(3), "three trample over: " + r);
    }

    /** Under the legacy rules (GameRules.orderCombatants true: the engine passes overrideOrder false) a trampler over
     *  ONE blocker may still split as it likes once the blocker has lethal (audit 4, item 6): it was offered only "max
     *  trample" or "all to the blocker". */
    @Test
    public void aTramplersSplitOverOneBlockerIsTheSeatsUnderTheLegacyRulesToo() {
        Game g = bareGame(PhaseType.COMBAT_DAMAGE);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card dreadmaw = card("Colossal Dreadmaw", me, ZoneType.Battlefield);
        Card bears = card("Grizzly Bears", rival, ZoneType.Battlefield);
        Script model = new Script("CHOICE: 1").on("COMBAT DAMAGE ASSIGNMENT", p -> "ALLOC: 3, 3");
        Map<Card, Integer> r = seat(g, model, model).assignCombatDamage(dreadmaw, new CardCollection(bears), null, 6, rival, false);
        Assert.assertEquals(r.get(bears), Integer.valueOf(3), "three on the Bears: " + r);
        Assert.assertEquals(r.get(null), Integer.valueOf(3), "three trample over: " + r);
    }

    /** Rules puzzle batch 5 (RP_156-RP_160): "lethal damage" for assignment is the rule's (CR 702.19b: toughness minus
     *  damage marked, 1 with deathtouch), not Forge AI's estimate of what kills (ComputerUtilCombat.getEnoughDamageToKill
     *  counts indestructible, protection, shields and doublers). An indestructible blocker takes lethal at 1. */
    @Test
    public void lethalDamageForAssignmentIsTheRulesNotWhatKills() {
        Game g = bareGame(PhaseType.COMBAT_DAMAGE);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card dreadmaw = card("Colossal Dreadmaw", me, ZoneType.Battlefield);
        Card myr = card("Darksteel Myr", rival, ZoneType.Battlefield);
        Script model = new Script("CHOICE: 1").on("COMBAT DAMAGE ASSIGNMENT", p -> "ALLOC: 1, 5");
        Map<Card, Integer> r = seat(g, model, model).assignCombatDamage(dreadmaw, new CardCollection(myr), null, 6, rival, true);
        Assert.assertTrue(model.asked("COMBAT DAMAGE ASSIGNMENT"), "the split was asked, not forced");
        Assert.assertEquals(r.get(myr), Integer.valueOf(1), "lethal to an indestructible 0/1 is 1: " + r);
        Assert.assertEquals(r.get(null), Integer.valueOf(5), "the rest tramples over: " + r);
    }

    /** The order an attacker assigns its damage among its blockers is the seat's (it was Forge's
     *  AiBlockController's, only logged). With no answer the order stays as given: never Forge's AI. */
    @Test
    public void damageOrderIsTheModels() {
        Game g = bareGame(PhaseType.COMBAT_DECLARE_BLOCKERS);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card wurm = card("Colossal Dreadmaw", me, ZoneType.Battlefield);
        Card bears = card("Grizzly Bears", rival, ZoneType.Battlefield);
        Card lions = card("Savannah Lions", rival, ZoneType.Battlefield);
        Script model = new Script("CHOICE: 1").on("COMBAT DAMAGE ORDER", picks("Grizzly Bears", "Savannah Lions"));
        PlayerControllerLLM ctrl = seat(g, model, model);
        CardCollection order = ctrl.orderBlockers(wurm, new CardCollection(Arrays.asList(lions, bears)));
        Assert.assertTrue(model.asked("COMBAT DAMAGE ORDER"), "the damage order was not asked");
        Assert.assertEquals(order.get(0), bears, "the model's order: " + order);
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0);
    }

    /** What no answer used to hand to Forge's AI now takes a fixed legal choice: card naming with nothing
     *  to name, a cost pick that came back short. */
    @Test
    public void noAnswerIsNeverForgesAi() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card src = card("Pithing Needle", me, ZoneType.Battlefield);
        Script model = new Script("PICKS: NONE");
        PlayerControllerLLM ctrl = seat(g, model, model);
        Assert.assertEquals(ctrl.chooseCardName(spell(src, me), new ArrayList<>(), "Choose a card name."), "");
        Assert.assertTrue(ctrl.chooseModeForAbility(spell(src, me), new ArrayList<>(), 1, 1, false).isEmpty());
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0, "a no-answer path reached Forge's AI");
    }

    // ------------------------------------------------------------------ choices an effect hands the seat

    @Test
    public void aVoteIsTheModels() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card cj = card("Council's Judgment", me, ZoneType.Hand);
        Card a = card("Savannah Lions", rival, ZoneType.Battlefield);
        Card b = card("Grizzly Bears", rival, ZoneType.Battlefield);
        Script model = new Script("CHOICE: 1").on("VOTE", choice("Grizzly Bears"));
        Object v = seat(g, model, model).vote(spell(cj, me), "Vote for a nonland permanent", new ArrayList<>(Arrays.asList(a, b)),
                com.google.common.collect.ArrayListMultimap.create(), me, false);
        Assert.assertEquals(v, b);
        source(cj);
    }

    @Test
    public void anEntityPickIsTheModels() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card src = card("Oblivion Ring", me, ZoneType.Battlefield);
        Card a = card("Savannah Lions", rival, ZoneType.Battlefield);
        Card b = card("Grizzly Bears", rival, ZoneType.Battlefield);
        FCollection<GameEntity> opts = new FCollection<>();
        opts.add(a); opts.add(b);
        Script model = new Script("CHOICE: 1").on("Choose a creature", choice("Grizzly Bears"));
        PlayerControllerLLM ctrl = seat(g, model, model);
        GameEntity got = ctrl.chooseSingleEntityForEffect(opts, null, spell(src, me), "Choose a creature", false, null, null);
        Assert.assertEquals(got, b);
        // The engine names the seat by its label (Thassa's Oracle: "put on top of Seat library", runs/loop/g08).
        ctrl.chooseSingleEntityForEffect(opts, null, spell(src, me), "Choose card(s) to put on top of " + me.getName() + " library", false, null, null);
        String last = model.prompts.get(model.prompts.size() - 1);
        Assert.assertTrue(last.contains("put on top of your library"), last.substring(last.lastIndexOf("DECISION")));
        source(src);
    }

    @Test
    public void aTutorsPickIsTheModels() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card tutor = card("Demonic Tutor", me, ZoneType.Hand);
        Card a = card("Lightning Bolt", me, ZoneType.Library);
        Card b = card("Counterspell", me, ZoneType.Library);
        Script model = new Script("CHOICE: 1").on("Choose a card", choice("Counterspell"));
        Card got = seat(g, model, model).chooseSingleCardForZoneChange(ZoneType.Hand, Arrays.asList(ZoneType.Library), spell(tutor, me),
                new CardCollection(Arrays.asList(a, b)), null, "Select a card", false, me);
        Assert.assertEquals(got, b);
        source(tutor);
    }

    /** "Divided as you choose among one or two targets": which targets, then how the damage splits. */
    @Test
    public void dividedTargetsAndTheirSplitAreTheModels() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card fb = card("Forked Bolt", me, ZoneType.Hand);
        Card lions = card("Savannah Lions", rival, ZoneType.Battlefield);
        Card bears = card("Grizzly Bears", rival, ZoneType.Battlefield);
        Script model = new Script("CHOICE: 1")
                .on("Choose TARGETS", picks("Savannah Lions", "Grizzly Bears"))
                .on("Split 2", p -> "ALLOC: 1, 1");
        SpellAbility sa = spell(fb, me);
        Assert.assertTrue(seat(g, model, model).chooseTargetsFor(sa));
        Assert.assertTrue(sa.getTargets().contains(lions) && sa.getTargets().contains(bears), sa.getTargets().toString());
        Assert.assertEquals(sa.getDividedValue(lions), Integer.valueOf(1));
        Assert.assertTrue(model.asked("Split 2"), PromptFidelityTest.decisions(model));
    }

    /** Each target of a divided spell gets at least one (CR 601.2d): the split [2 0] was accepted, so "Fire at the
     *  opponent and Iona" dealt all 2 to the opponent (rules pilot batch 12, rp10/V_iona-search). */
    @Test
    public void aDividedSplitGivesEachTargetAtLeastOne() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card fb = card("Forked Bolt", me, ZoneType.Hand);
        Card lions = card("Savannah Lions", rival, ZoneType.Battlefield);
        Card bears = card("Grizzly Bears", rival, ZoneType.Battlefield);
        Script model = new Script("CHOICE: 1")
                .on("Choose TARGETS", picks("Savannah Lions", "Grizzly Bears"))
                .on("Split 2", p -> "ALLOC: 2, 0");
        SpellAbility sa = spell(fb, me);
        Assert.assertTrue(seat(g, model, model).chooseTargetsFor(sa));
        Assert.assertEquals(sa.getDividedValue(lions), Integer.valueOf(1), "a target was given 0");
        Assert.assertEquals(sa.getDividedValue(bears), Integer.valueOf(1), "a target was given 0");
        Assert.assertTrue(model.asked("at least 1 each"), "the split question does not state the rule");
    }

    /** More targets than the divided total can never each get one: Rolling Thunder for X=2 among three picks fell back
     *  to [1 1 0]. A divided spell takes at most as many targets as its total (review of epoch 64). */
    @Test
    public void aDividedSpellTakesNoMoreTargetsThanItsTotal() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card rt = card("Rolling Thunder", me, ZoneType.Hand);
        card("Savannah Lions", rival, ZoneType.Battlefield);
        card("Grizzly Bears", rival, ZoneType.Battlefield);
        card("Hill Giant", rival, ZoneType.Battlefield);
        Script model = new Script("CHOICE: 1")
                .on("Choose TARGETS", picks("Savannah Lions", "Grizzly Bears", "Hill Giant"))
                .on("Split 2", p -> "ALLOC: 1, 1");
        SpellAbility sa = spell(rt, me);
        sa.setXManaCostPaid(2);
        Assert.assertTrue(seat(g, model, model).chooseTargetsFor(sa));
        Assert.assertTrue(sa.getTargets().size() <= 2, "three targets for 2 damage: " + sa.getTargets());
        for (forge.game.GameObject t : sa.getTargets())
            Assert.assertTrue(sa.getDividedValue(t) != null && sa.getDividedValue(t) >= 1, "a target got 0: " + t);
    }

    /** Audit 16: Blessings of Nature ("distribute four +1/+1 counters among any number of target creatures",
     *  TargetMin 0) may be cast with no target: the engine's isMinTargetsChosen accepts zero targets when the minimum
     *  is 0, and the human TargetSelection lets the caster finish there. The ask forced at least one for every divided
     *  spell, so that legal cast was hidden. */
    @Test
    public void aDividedSpellWithNoMinimumMayBeCastWithNoTarget() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card bn = card("Blessings of Nature", me, ZoneType.Hand);
        card("Savannah Lions", me, ZoneType.Battlefield);
        card("Grizzly Bears", rival, ZoneType.Battlefield);
        Script model = new Script("CHOICE: 1").on("Choose TARGETS", p -> "PICKS: none");
        SpellAbility sa = spell(bn, me);
        Assert.assertEquals(sa.getMinTargets(), 0, "the card's own minimum");
        Assert.assertTrue(seat(g, model, model).chooseTargetsFor(sa));
        Assert.assertTrue(model.asked("(pick 0 to "), PromptFidelityTest.decisions(model));
        Assert.assertTrue(sa.getTargets().isEmpty(), "no target was the answer: " + sa.getTargets());
        Assert.assertTrue(sa.isTargetNumberValid(), "the engine accepts the zero-target cast");
    }

    /** Review of fix/leftovers, item 1: with a minimum of 0 and ONE candidate the only target was taken as forced,
     *  so no target (a legal choice: Blessings of Nature, Fury's trigger with one creature) was never offered. */
    @Test
    public void aMinimumOfZeroWithOneCandidateIsAskedAndMayBeNone() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card bn = card("Blessings of Nature", me, ZoneType.Hand);
        card("Savannah Lions", me, ZoneType.Battlefield);
        Script model = new Script("CHOICE: 1").on("Choose TARGETS", p -> "PICKS: none");
        SpellAbility sa = spell(bn, me);
        Assert.assertTrue(seat(g, model, model).chooseTargetsFor(sa));
        Assert.assertTrue(model.asked("(pick 0 to 1"), PromptFidelityTest.decisions(model));
        Assert.assertTrue(sa.getTargets().isEmpty(), "no target was the answer: " + sa.getTargets());
        Assert.assertTrue(sa.isTargetNumberValid(), "the engine accepts the zero-target cast");
    }

    /** The zero-target divided cast resolves doing nothing: no split is asked (chooseManyTargets asks it only for a
     *  non-empty pick), MagicStack.hasFizzled skips a spell with isZeroTargets(), and CountersPutEffect puts counters
     *  on no target. The spell goes to the graveyard and no creature gets a counter. */
    @Test
    public void aZeroTargetDividedCastResolvesDoingNothing() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        card("Blessings of Nature", me, ZoneType.Hand);
        Card lions = card("Savannah Lions", me, ZoneType.Battlefield);
        lands(me, "Forest", "Forest", "Forest", "Forest", "Forest");
        Script model = new Script("CHOICE: 1").on("You have priority", choiceWith("Blessings of Nature"))
                .on("Choose TARGETS", p -> "PICKS: none");
        playAndResolve(seat(g, model, model), g, "Blessings of Nature with no target");
        Assert.assertFalse(model.asked("Split 4"), PromptFidelityTest.decisions(model));
        Assert.assertTrue(has(me, ZoneType.Graveyard, "Blessings of Nature"), "the spell resolved");
        Assert.assertEquals(lions.getCounters(forge.game.card.CounterEnumType.P1P1), 0);
    }

    /** Pin: a minimum of 1 (Wind Sail, "one or two target creatures") with one candidate is still forced. */
    @Test
    public void aMinimumOfOneWithOneCandidateIsStillForced() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card ws = card("Wind Sail", me, ZoneType.Hand);
        Card lions = card("Savannah Lions", me, ZoneType.Battlefield);
        Script model = new Script("CHOICE: 1").on("Choose TARGETS", p -> "PICKS: none");
        SpellAbility sa = spell(ws, me);
        Assert.assertEquals(sa.getMinTargets(), 1);
        Assert.assertTrue(seat(g, model, model).chooseTargetsFor(sa));
        Assert.assertFalse(model.asked("Choose TARGETS"), PromptFidelityTest.decisions(model));
        Assert.assertEquals(sa.getTargets().size(), 1);
        Assert.assertTrue(sa.getTargets().contains(lions));
    }

    /** Pin: the zero-model arms keep the many-target bounds they had before the model seat's "pick 0 to N" (pins
     *  and stored puzzle tapes draw at this ask): a divided spell takes at least one target, and a single candidate
     *  is forced. The random arm draws Blessings of Nature's target count from 1 to 2 with two creatures. */
    @Test
    public void theZeroModelArmsKeepTheirManyTargetBounds() {
        Assert.assertEquals(PlayerControllerLLM.manyTargetsLow(false, true, 0), 1);
        Assert.assertEquals(PlayerControllerLLM.manyTargetsLow(false, false, 0), 0);
        Assert.assertTrue(PlayerControllerLLM.manyTargetsForced(false, 0, 1));
        Assert.assertEquals(PlayerControllerLLM.manyTargetsLow(true, true, 0), 0);
        Assert.assertFalse(PlayerControllerLLM.manyTargetsForced(true, 0, 1));
        Assert.assertTrue(PlayerControllerLLM.manyTargetsForced(true, 1, 1));
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card bn = card("Blessings of Nature", me, ZoneType.Hand);
        card("Savannah Lions", me, ZoneType.Battlefield);
        card("Grizzly Bears", me, ZoneType.Battlefield);
        LineFindingProbeTest.Recorder r = new LineFindingProbeTest.Recorder("CHOICE: 1");
        PlayerControllerLLM rnd = new PlayerControllerLLM(g, me,
                new forge.ai.LobbyPlayerAi("Seat", null), "Seat", "", r, r, "random");
        me.dangerouslySetController(rnd);
        for (int i = 0; i < 16; i++) {
            SpellAbility sa = spell(bn, me);
            Assert.assertTrue(rnd.chooseTargetsFor(sa));
            int n = sa.getTargets().size();
            Assert.assertTrue(n >= 1 && n <= 2, "the random arm drew " + n + " targets");
        }
    }

    /** Audit 16: "add N mana in any combination of colours" was one request per mana (Klauth: about 15). It is one
     *  ask whose answer is N colour picks, the same colour allowed again (the repeatable-pick form). */
    @Test
    public void manaInAnyCombinationIsOneAskForTheWholeCombination() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card src = card("Grizzly Bears", me, ZoneType.Hand);
        Script model = new Script("CHOICE: 1").on("any combination",
                p -> "PICKS: " + opt(p, "white") + ", " + opt(p, "white") + ", " + opt(p, "green"));
        Map<Byte, Integer> got = seat(g, model, model).specifyManaCombo(spell(src, me),
                ColorSet.fromMask(MagicColor.WHITE | MagicColor.GREEN), 3, false);
        int asks = 0;
        for (String q : model.prompts) if (q.contains("any combination")) asks++;
        Assert.assertEquals(asks, 1, PromptFidelityTest.decisions(model));
        Assert.assertEquals(got.get(MagicColor.WHITE), Integer.valueOf(2), got.toString());
        Assert.assertEquals(got.get(MagicColor.GREEN), Integer.valueOf(1), got.toString());
    }

    /** The whole combination in one answer: a count other than N is refused with the reason, and asked again. */
    @Test
    public void aManaCombinationOfTheWrongCountIsRefusedWithTheReason() {
        boolean was = LineFindingProbeTest.TOOL_MODE;
        LineFindingProbeTest.TOOL_MODE = true;
        try {
            Game g = bareGame(PhaseType.MAIN1);
            Player me = g.getPlayers().get(0);
            Card src = card("Grizzly Bears", me, ZoneType.Hand);
            Script model = new Script("CHOICE: 1").on("any combination",
                    p -> p.contains("you picked 2") ? "PICKS: " + String.join(", ", java.util.Collections.nCopies(3,
                            String.valueOf(opt(p, "green")))) : "PICKS: 1, 2");
            Map<Byte, Integer> got = seat(g, model, model).specifyManaCombo(spell(src, me),
                    ColorSet.fromMask(MagicColor.WHITE | MagicColor.GREEN), 3, false);
            Assert.assertTrue(model.asked("you picked 2"), "the refusal names the count: " + model.prompts);
            Assert.assertEquals(got, Map.of(MagicColor.GREEN, 3), got.toString());
        } finally {
            LineFindingProbeTest.TOOL_MODE = was;
        }
    }

    /** Thoughtseize-style: which card the opponent discards is the model's. */
    @Test
    public void whatTheOpponentDiscardsIsTheModels() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card ts = card("Thoughtseize", me, ZoneType.Hand);
        Card a = card("Lightning Bolt", rival, ZoneType.Hand);
        Card b = card("Counterspell", rival, ZoneType.Hand);
        Script model = new Script("PICKS: 1").on("must DISCARD", picks("Counterspell"));
        CardCollection hand = new CardCollection(Arrays.asList(a, b));
        CardCollection got = seat(g, model, model).chooseCardsToDiscardFrom(rival, spell(ts, me), hand, 1, 1, hand);
        Assert.assertEquals(got.getFirst(), b);
        source(ts);
    }

    /** Audit 12, change 4: a hand shown by Thoughtseize is written once in the seat's record: the reveal line (whose
     *  cards, which, from which zone, as a private reveal to the seat), not also an "engine presented ... for a choice"
     *  line per card and a "saw ... hand [...]" line at the discard (the discard itself is the engine's DISCARD line).
     *  The same hand shown again later is a new event. */
    @Test
    public void aRevealedHandIsWrittenOnceAndShownAgainIsANewEvent() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card ts = card("Thoughtseize", me, ZoneType.Hand);
        Card a = card("Lightning Bolt", rival, ZoneType.Hand);
        Card b = card("Counterspell", rival, ZoneType.Hand);
        Script model = new Script("PICKS: 1").on("must DISCARD", picks("Counterspell"));
        PlayerControllerLLM.TEST_PROFILE_OVERRIDE = ContextProfile.V4_FAITHFUL;
        PlayerControllerLLM seat;
        try { seat = seat(g, model, model); } finally { PlayerControllerLLM.TEST_PROFILE_OVERRIDE = null; }
        CardCollection hand = new CardCollection(Arrays.asList(a, b));
        seat.reveal(hand, ZoneType.Hand, rival, "Reveal ", true);   // DiscardEffect's RevealYouChoose
        Assert.assertEquals(seat.chooseCardsToDiscardFrom(rival, spell(ts, me), hand, 1, 1, hand).getFirst(), b);
        String ev = SeatObservationTest.eventsText(seat.observer());
        java.util.List<String> lines = new ArrayList<>();
        for (String l : ev.split("\n")) if (l.contains("Lightning Bolt")) lines.add(l);
        // Before (2026-12-20): "engine presented Lightning Bolt from Rival's Hand for a choice", the same for
        // Counterspell, "Reveal from Rival's Hand: Lightning Bolt ..., Counterspell ...", and "saw Rival hand
        // [Lightning Bolt, Counterspell], stripped Counterspell": three lines naming Lightning Bolt.
        Assert.assertEquals(lines.size(), 1, ev);
        Assert.assertTrue(lines.get(0).contains("from Rival's Hand: Lightning Bolt") && lines.get(0).contains("Counterspell"), ev);
        Assert.assertFalse(ev.contains("for a choice") || ev.contains("saw Rival hand"), ev);
        seat.reveal(hand, ZoneType.Hand, rival, "Reveal ", true);   // a second Thoughtseize, later
        String again = SeatObservationTest.eventsText(seat.observer());
        Assert.assertEquals(again.split("from Rival's Hand: Lightning Bolt", -1).length - 1, 2, again);
        source(ts);
    }

    /** Review of audit 12 change 4: the cards a reveal showed are used once, by the discard of the same resolution. A
     *  later discard with no reveal of its own (Mind Spike: DiscardEffect mode YouChoose calls no reveal hook) that
     *  presents some of the same cards writes what it shows, not nothing. */
    @Test
    public void aLaterDiscardWithNoRevealOfItsOwnStillWritesTheHandItShows() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card ts = card("Thoughtseize", me, ZoneType.Hand);
        Card spike = card("Mind Spike", me, ZoneType.Hand);
        Card a = card("Lightning Bolt", rival, ZoneType.Hand);
        Card b = card("Counterspell", rival, ZoneType.Hand);
        Card c = card("Ponder", rival, ZoneType.Hand);
        Script model = new Script("PICKS: 1").on("Mind Spike", picks("Lightning Bolt")).on("must DISCARD", picks("Ponder"));
        PlayerControllerLLM.TEST_PROFILE_OVERRIDE = ContextProfile.V4_FAITHFUL;
        PlayerControllerLLM seat;
        try { seat = seat(g, model, model); } finally { PlayerControllerLLM.TEST_PROFILE_OVERRIDE = null; }
        CardCollection hand = new CardCollection(Arrays.asList(a, b, c));
        seat.reveal(hand, ZoneType.Hand, rival, "Reveal ", true);   // Thoughtseize: RevealYouChoose
        seat.chooseCardsToDiscardFrom(rival, spell(ts, me), hand, 1, 1, hand);
        CardCollection rest = new CardCollection(Arrays.asList(a, b));   // Mind Spike: YouChoose, no reveal hook
        Assert.assertEquals(seat.chooseCardsToDiscardFrom(rival, spell(spike, me), rest, 1, 1, rest).getFirst(), a);
        String ev = SeatObservationTest.eventsText(seat.observer());
        Assert.assertTrue(ev.contains("saw Rival hand [Lightning Bolt, Counterspell], stripped Lightning Bolt"), ev);
    }

    /** A strip with no reveal before it (a hook that showed nothing) still writes the hand it showed. */
    @Test
    public void aStripWithNoPrecedingRevealWritesTheHandItShows() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card spike = card("Mind Spike", me, ZoneType.Hand);
        Card a = card("Lightning Bolt", rival, ZoneType.Hand);
        Card b = card("Counterspell", rival, ZoneType.Hand);
        Script model = new Script("PICKS: 1").on("must DISCARD", picks("Counterspell"));
        PlayerControllerLLM.TEST_PROFILE_OVERRIDE = ContextProfile.V4_FAITHFUL;
        PlayerControllerLLM seat;
        try { seat = seat(g, model, model); } finally { PlayerControllerLLM.TEST_PROFILE_OVERRIDE = null; }
        CardCollection hand = new CardCollection(Arrays.asList(a, b));
        Assert.assertEquals(seat.chooseCardsToDiscardFrom(rival, spell(spike, me), hand, 1, 1, hand).getFirst(), b);
        String ev = SeatObservationTest.eventsText(seat.observer());
        Assert.assertTrue(ev.contains("saw Rival hand [Lightning Bolt, Counterspell], stripped Counterspell"), ev);
        source(spike);
    }

    /** The seat's own discard (it coached "a huge creature you can later reanimate" to every deck). */
    @Test
    public void whatTheSeatDiscardsIsTheModels() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card looting = card("Faithless Looting", me, ZoneType.Hand);
        Card a = card("Lightning Bolt", me, ZoneType.Hand);
        Card b = card("Counterspell", me, ZoneType.Hand);
        Card c = card("Ponder", me, ZoneType.Hand);
        Script model = new Script("PICKS: 1").on("must DISCARD", picks("Ponder", "Lightning Bolt"));
        CardCollection hand = new CardCollection(Arrays.asList(a, b, c));
        List<Card> got = new ArrayList<>(seat(g, model, model).chooseCardsToDiscardFrom(me, spell(looting, me), hand, 2, 2, hand));
        Assert.assertEquals(got, Arrays.asList(c, a));
        source(looting);
    }

    @Test
    public void theCleanupDiscardIsTheModels() {
        Game g = bareGame(PhaseType.CLEANUP);
        Player me = g.getPlayers().get(0);
        card("Lightning Bolt", me, ZoneType.Hand);
        Card cs = card("Counterspell", me, ZoneType.Hand);
        card("Ponder", me, ZoneType.Hand);
        Script model = new Script("PICKS: 1").on("Cleanup step", picks("Counterspell"));
        Assert.assertEquals(seat(g, model, model).chooseCardsToDiscardToMaximumHandSize(1).getFirst(), cs);
    }

    @Test
    public void whatDelveExilesIsTheModels() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        card("Lightning Bolt", me, ZoneType.Graveyard);
        Card cs = card("Counterspell", me, ZoneType.Graveyard);
        Script model = new Script("PICKS: 1").on("DELVE", picks("Counterspell"));
        CardCollection grave = new CardCollection(me.getCardsIn(ZoneType.Graveyard));
        PlayerControllerLLM ctrl = seat(g, model, model);
        Assert.assertEquals(ctrl.inRealPaymentForTest(() -> ctrl.chooseCardsToDelve(1, grave)).getFirst(), cs);
    }

    /** runs/luna-v8/g2 crashed on turn 6 with a StackOverflowError: six cards in the graveyard, more than Murktide
     *  Regent's generic 5, so an affordability test asked the seat, and the ask's own snapshot tested Murktide's
     *  affordability again, which asked again. A test now asks nothing, and the real ask cannot re-enter. */
    @Test
    public void delveWithMurktideInHandDoesNotRecurse() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        card("Murktide Regent", me, ZoneType.Hand);
        for (int i = 0; i < 2; i++) card("Island", me, ZoneType.Battlefield);
        for (String n : new String[] {"Flooded Strand", "Lightning Bolt", "Ponder", "Brainstorm", "Lightning Bolt", "Ponder"})
            card(n, me, ZoneType.Graveyard);
        Script model = new Script("PICKS: 1,2,3,4,5");
        PlayerControllerLLM ctrl = seat(g, model, model);
        CardCollection grave = new CardCollection(me.getCardsIn(ZoneType.Graveyard));
        Assert.assertEquals(ctrl.chooseCardsToDelve(5, grave).size(), 5);
        Assert.assertTrue(model.prompts.isEmpty(), "an affordability test asks nothing");
        Assert.assertEquals(ctrl.inRealPaymentForTest(() -> ctrl.chooseCardsToDelve(5, grave)).size(), 5);
        Assert.assertEquals(model.prompts.size(), 1, "the real payment asks once");
    }

    @Test
    public void aGameWhoseThreadCrashedHasNoWinner() {
        Assert.assertEquals(LlmSpikeGui.finalWinner("A", false, null), "A");
        Assert.assertEquals(LlmSpikeGui.finalWinner("draw", false, "java.lang.StackOverflowError"), "invalid");
        Assert.assertEquals(LlmSpikeGui.finalWinner("B", true, null), "invalid");
    }

    /** A game the wall-clock cap stopped says so on its game line (#250): its winner is "invalid" and its win_condition
     *  is whatever the engine held (a raw Draw, or nothing), so readers that count capped games had nothing to read
     *  (latency_report.py's `capped`). A finished game says false. */
    @Test
    public void aCappedGameLineSaysItWasCapped() throws Exception {
        for (boolean capped : new boolean[] {true, false}) {
            Game g = bareGame(PhaseType.MAIN1);
            java.nio.file.Path dir = TestTmp.dir("capped-line");
            EvalLog.closeForTest();
            EvalLog.initToDir(dir.toString(), 7);
            java.io.File file = EvalLog.currentFile();
            try {
                LlmSpikeGui.writeGameSummary(g, 7, 1000, 60000, capped);
            } finally {
                EvalLog.closeForTest();
            }
            String line = java.nio.file.Files.readAllLines(file.toPath()).stream()
                    .filter(l -> l.startsWith("{\"t\":\"game\"")).findFirst().orElse("");
            Assert.assertTrue(line.contains("\"capped\":" + capped), line);
            Assert.assertTrue(line.contains("\"eval_log_write_failed\":false"), "the line says its log was whole (#427): " + line);
            if (capped) Assert.assertTrue(line.contains("\"winner\":\"invalid\""), line);
        }
    }

    /** runs/luna-v8/g2: every delve exiled the whole graveyard unasked ("delve(all)"), and a larger graveyard
     *  forced exactly the generic amount. Delve exiles any number up to it, so fewer is the seat's choice. */
    @Test
    public void delveMayExileFewerAndAnAffordabilityTestAsksNothing() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        for (int i = 0; i < 3; i++) card("Island", me, ZoneType.Battlefield);
        Card bolt = card("Lightning Bolt", me, ZoneType.Graveyard);
        card("Ponder", me, ZoneType.Graveyard);
        card("Flooded Strand", me, ZoneType.Graveyard);
        Script model = new Script("PICKS: NONE").on("DELVE", picks("Lightning Bolt"));
        PlayerControllerLLM ctrl = seat(g, model, model);
        CardCollection grave = new CardCollection(me.getCardsIn(ZoneType.Graveyard));
        Assert.assertEquals(ctrl.chooseCardsToDelve(3, grave).size(), 3, "a test counts every card that could pay");
        Assert.assertTrue(model.prompts.isEmpty(), "and asks nothing");
        forge.game.card.CardCollectionView out = ctrl.inRealPaymentForTest(() -> ctrl.chooseCardsToDelve(3, grave));
        Assert.assertEquals(out.size(), 1, "three Islands pay the rest: the seat exiled only " + out);
        Assert.assertTrue(out.contains(bolt));
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0);
    }

    /** Delve's least is what the mana cannot pay, by the engine's test payment: Become Immense ({5}{G}) with two Forests
     *  must exile four, and was offered none, by an estimate of the mana available (random gauntlet, kw05). */
    @Test
    public void delveMustExileWhatTheManaCannotPay() {
        // runs/gauntlet e44-random-s4 kw05: {U}{G} floating, Plains and two Mountains untapped, two cards in the
        // graveyard. Become Immense ({5}{G}) has five mana, so delve must exile one; the estimate said none.
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card island = card("Island", me, ZoneType.Battlefield), forest = card("Forest", me, ZoneType.Battlefield);
        me.getManaPool().addManaNoEvent(new forge.game.mana.Mana(forge.card.MagicColor.BLUE, island, null, me));
        me.getManaPool().addManaNoEvent(new forge.game.mana.Mana(forge.card.MagicColor.GREEN, forest, null, me));
        island.setTapped(true);
        forest.setTapped(true);
        lands(me, "Plains", "Mountain", "Mountain");
        Card bears = card("Grizzly Bears", me, ZoneType.Battlefield);
        card("Aetherflame Wall", me, ZoneType.Graveyard);
        card("Death-Greeter's Champion", me, ZoneType.Graveyard);
        card("Become Immense", me, ZoneType.Hand);
        String[] delve = new String[1];
        Script model = new Script("CHOICE: 1").on("You have priority", choiceWith("Become Immense"))
                .on("DELVE", p -> { delve[0] = p; return "PICKS: 1"; });
        playAndResolve(seat(g, model, model), g, "Become Immense with two floating mana and three lands");
        Assert.assertNotNull(delve[0], "delve asked");
        Assert.assertTrue(delve[0].contains("at least 1"), "the least delve is stated: " + delve[0].substring(Math.max(0, delve[0].indexOf("DELVE"))));
        Assert.assertEquals(bears.getNetPower(), 8, "the cast was paid and resolved");
    }

    /** An edict (not a cost): which permanent is sacrificed. */
    @Test
    public void anEdictsSacrificeIsTheModels() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card edict = card("Diabolic Edict", rival, ZoneType.Hand);
        Card bears = card("Grizzly Bears", me, ZoneType.Battlefield);
        Card lions = card("Savannah Lions", me, ZoneType.Battlefield);
        Script model = new Script("PICKS: 1").on("SACRIFICE", picks("Savannah Lions"));
        SpellAbility sa = edict.getFirstSpellAbility();
        sa.setActivatingPlayer(rival);
        Assert.assertEquals(seat(g, model, model).choosePermanentsToSacrifice(sa, 1, 1, new CardCollection(Arrays.asList(bears, lions)), "Sacrifice a creature").getFirst(), lions);
        source(edict);
    }

    /** A lost sacrifice-as-a-cost answer on a play the seat chose (nothing committed yet) cancels the play, as a lost
     *  split or emerge sacrifice does: it used to sacrifice the first legal creature and activate. (A legacy seat with
     *  no observation offers no cost cancel and keeps the first-N: LineFindingProbeTest pins it.) */
    @Test
    public void aLostSacrificeCostCancelsThePlay() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        card("Goblin Bombardment", me, ZoneType.Battlefield);
        Card angel = card("Serra Angel", me, ZoneType.Battlefield);
        Card bears = card("Grizzly Bears", me, ZoneType.Battlefield);
        Script model = new Script("CHOICE: 1").on("You have priority", choiceWith("Goblin Bombardment"))
                .on("SACRIFICE", p -> "PICKS: 9");
        PlayerControllerLLM ctrl = seat(g, model, model);
        List<SpellAbility> r = ctrl.chooseSpellAbilityToPlay();
        Assert.assertNotNull(r, "the activation was offered");
        int notMade = ctrl.playsNotMade();
        String log = LineFindingProbeTest.logOf(() -> ctrl.playChosenSpellAbility(r.get(0)));
        Assert.assertTrue(model.prompts.stream().anyMatch(q -> q.contains("SACRIFICE")), log);
        Assert.assertTrue(angel.isInZone(ZoneType.Battlefield) && bears.isInZone(ZoneType.Battlefield),
                "nothing was sacrificed: " + log);
        Assert.assertTrue(log.contains("sacrifice(unparsed)->cancel play"), log);
        Assert.assertEquals(g.getStack().size(), 0, "nothing was activated");
        Assert.assertEquals(ctrl.playsNotMade(), notMade + 1, "the play is counted as not made");
    }

    /** Review of 2026-12-20, item 2: a lost cost answer that cancels the play is no failed payment. It ended in the
     *  "FAILED to pay" branch: the review sheet counted it twice, the gauntlet scan flagged it, and the play was
     *  marked failed with the seat told the engine refused its payment. Now it ends as a lost target does: the LOST
     *  row once, the window passes, and the play is offered unmarked at the next ask. */
    @Test
    public void aLostCostAnswerPassesTheWindowAndIsNoFailedPayment() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        card("Goblin Bombardment", me, ZoneType.Battlefield);
        card("Serra Angel", me, ZoneType.Battlefield);
        card("Grizzly Bears", me, ZoneType.Battlefield);
        Script model = new Script("CHOICE: 1").on("You have priority", choiceWith("Goblin Bombardment"))
                .on("SACRIFICE", p -> "PICKS: 9");
        PlayerControllerLLM ctrl = seat(g, model, model);
        List<SpellAbility> r = ctrl.chooseSpellAbilityToPlay();
        Assert.assertNotNull(r, "the activation was offered");
        String log = LineFindingProbeTest.logOf(() -> ctrl.playChosenSpellAbility(r.get(0)));
        Assert.assertEquals(log.split("sacrifice\\(unparsed\\)->cancel play", -1).length - 1, 1, log);
        Assert.assertFalse(log.contains("FAILED to pay"), log);
        int asked = model.prompts.size();
        Assert.assertNull(ctrl.chooseSpellAbilityToPlay(), "the window passes");
        Assert.assertEquals(model.prompts.size(), asked, "no ask in the passed window");
        List<SpellAbility> again = ctrl.chooseSpellAbilityToPlay();
        Assert.assertNotNull(again, "offered at the next ask");
        String menu = model.prompts.get(model.prompts.size() - 1);
        Assert.assertTrue(menu.contains("Goblin Bombardment"), menu);
        Assert.assertFalse(menu.contains("failed a moment ago"), menu);
        Assert.assertFalse(menu.contains("refused its payment"), menu);
    }

    /** Review of 2026-12-20, item 3: a lost cost pick of a play not yet made cancels the play (as a lost sacrifice
     *  cost does) instead of paying the first legal cards; plays it as {@code menu}, answers {@code ask} invalidly,
     *  and returns the log after checking the play was not made and the stack is empty. */
    private static String lostCostPickCancels(Game g, String menu, String ask) {
        Script model = new Script("CHOICE: 1").on("You have priority", choiceWith(menu)).on(ask, p -> "PICKS: 9")
                .on("which kind of counter", p -> "PICKS: 9");
        PlayerControllerLLM ctrl = seat(g, model, model);
        List<SpellAbility> r = ctrl.chooseSpellAbilityToPlay();
        Assert.assertNotNull(r, menu + " was offered");
        int notMade = ctrl.playsNotMade();
        String log = LineFindingProbeTest.logOf(() -> ctrl.playChosenSpellAbility(r.get(0)));
        Assert.assertTrue(log.contains("->cancel play"), log);
        Assert.assertFalse(log.contains("->first") || log.contains("->default"), log);
        Assert.assertFalse(log.contains("FAILED to pay"), log);
        Assert.assertEquals(g.getStack().size(), 0, "nothing was played: " + log);
        Assert.assertEquals(ctrl.playsNotMade(), notMade + 1, "the play is counted as not made: " + log);
        return log;
    }

    @Test
    public void aLostDiscardCostCancelsThePlay() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        card("Wild Mongrel", me, ZoneType.Battlefield);
        card("Ponder", me, ZoneType.Hand);
        card("Opt", me, ZoneType.Hand);
        String log = lostCostPickCancels(g, "Wild Mongrel", "you must DISCARD");
        Assert.assertEquals(me.getCardsIn(ZoneType.Hand).size(), 2, "nothing discarded: " + log);
    }

    @Test
    public void aLostExileFromGraveyardCostCancelsThePlay() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        lands(me, "Tropical Island", "Tropical Island", "Tropical Island", "Tropical Island");
        Card uro = card("Uro, Titan of Nature's Wrath", me, ZoneType.Graveyard);
        for (int i = 0; i < 6; i++) card("Ponder", me, ZoneType.Graveyard);
        String log = lostCostPickCancels(g, "(Escape)", "EXILE");
        Assert.assertEquals(me.getCardsIn(ZoneType.Exile).size(), 0, "nothing exiled: " + log);
        Assert.assertTrue(uro.isInZone(ZoneType.Graveyard), "Uro stays in the graveyard: " + log);
        Assert.assertTrue(me.getCardsIn(ZoneType.Battlefield).stream().noneMatch(Card::isTapped), "nothing tapped: " + log);
    }

    @Test
    public void aLostTapCreaturesCostCancelsThePlay() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        card("Mothdust Changeling", me, ZoneType.Battlefield);
        card("Grizzly Bears", me, ZoneType.Battlefield);
        String log = lostCostPickCancels(g, "Mothdust Changeling", "you must TAP");
        Assert.assertTrue(me.getCardsIn(ZoneType.Battlefield).stream().noneMatch(Card::isTapped), "nothing tapped: " + log);
    }

    @Test
    public void aLostRemoveCounterKindCancelsThePlay() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        lands(me, "Plains", "Plains");
        for (int i = 0; i < 3; i++) card("Plains", me, ZoneType.Library);
        Card lam = card("Moonlit Lamenter", me, ZoneType.Battlefield);
        lam.addCounterInternal(forge.game.card.CounterEnumType.P1P1, 1, me, false, null, null);
        lam.addCounterInternal(forge.game.card.CounterEnumType.SHIELD, 1, me, false, null, null);
        String log = lostCostPickCancels(g, "Moonlit Lamenter", "which kind of counter");
        Assert.assertEquals(lam.getCounters(forge.game.card.CounterEnumType.P1P1), 1, "no counter removed: " + log);
        Assert.assertEquals(lam.getCounters(forge.game.card.CounterEnumType.SHIELD), 1, "no counter removed: " + log);
        Assert.assertEquals(me.getCardsIn(ZoneType.Hand).size(), 0, "nothing drawn: " + log);
    }

    /** Item 3's pin: an effect's choice of cards (nothing to cancel) keeps its fixed first-N on a lost answer. */
    @Test
    public void aLostEffectCardChoiceTakesTheFirstN() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card a = card("Ponder", me, ZoneType.Hand);
        card("Opt", me, ZoneType.Hand);
        Script model = new Script("PICKS: 9");
        PlayerControllerLLM ctrl = seat(g, model, model);
        CardCollectionView[] out = new CardCollectionView[1];
        String log = LineFindingProbeTest.logOf(() -> out[0] = ctrl.chooseCardsForEffect(
                new CardCollection(me.getCardsIn(ZoneType.Hand)), null, "Choose a card to discard", 1, 1, false, null));
        Assert.assertEquals(out[0].size(), 1, log);
        Assert.assertEquals(out[0].get(0), a, "the first card: " + log);
        Assert.assertTrue(log.contains("cards-for-effect(unparsed)"), log);
        Assert.assertFalse(log.contains("cancel play"), log);
    }

    /** Audit 7, item 5, pinned (not changed): a lost mandatory target where nothing can be cancelled (a trigger, an
     *  effect) takes the first candidate of a fixed card-blind order: opponents' objects, then the rest, then the
     *  seat's own. So a harmful one (Doom Blade) lands on the opponent's creature and a beneficial one (Giant Growth)
     *  on the opponent's too: the misplaced pump is the cheaper error (a removal on the seat's own permanent is
     *  not undone) and reading the card to choose would be a heuristic deciding for the model. */
    @Test
    public void aLostMandatoryTargetTakesTheOpponentsObjectFirst() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card mine = card("Grizzly Bears", me, ZoneType.Battlefield);
        Card theirs = card("Savannah Lions", rival, ZoneType.Battlefield);
        Script model = new Script("PICKS: 9");
        PlayerControllerLLM ctrl = seat(g, model, model);
        for (String name : new String[] {"Giant Growth", "Doom Blade"}) {
            SpellAbility sa = spell(card(name, me, ZoneType.Hand), me);
            String log = LineFindingProbeTest.logOf(() -> Assert.assertTrue(ctrl.chooseTargetsFor(sa), name));
            Assert.assertTrue(model.prompts.stream().anyMatch(q -> q.contains("TARGET for") && q.contains(name)), log);
            Assert.assertEquals(sa.getTargets().getFirstTargetedCard(), theirs, name + ": " + log);
            Assert.assertNotEquals(sa.getTargets().getFirstTargetedCard(), mine, name);
        }
    }

    /** A lost edict answer (not a cost: nothing can be cancelled) keeps its fixed fallback, the first legal
     *  permanent, logged as lost; only a cancellable cost's lost sacrifice cancels the play. */
    @Test
    public void aLostEdictSacrificeTakesTheFirstLegalPermanent() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card edict = card("Diabolic Edict", rival, ZoneType.Hand);
        Card bears = card("Grizzly Bears", me, ZoneType.Battlefield);
        Card lions = card("Savannah Lions", me, ZoneType.Battlefield);
        Script model = new Script("PICKS: 1").on("SACRIFICE", p -> "PICKS: 9");
        SpellAbility sa = edict.getFirstSpellAbility();
        sa.setActivatingPlayer(rival);
        PlayerControllerLLM ctrl = seat(g, model, model);
        forge.game.card.CardCollectionView[] got = new forge.game.card.CardCollectionView[1];
        String log = LineFindingProbeTest.logOf(() -> got[0] = ctrl.choosePermanentsToSacrifice(sa, 1, 1,
                new CardCollection(Arrays.asList(bears, lions)), "Sacrifice a creature"));
        Assert.assertEquals(got[0].size(), 1, log);
        Assert.assertEquals(got[0].getFirst(), bears, log);
        Assert.assertTrue(log.contains("sacrifice(unparsed)"), log);
        Assert.assertFalse(log.contains("cancel"), log);
    }

    @Test
    public void cardsChosenForAnEffectAreTheModels() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card src = card("Intuition", me, ZoneType.Hand);
        Card a = card("Lightning Bolt", me, ZoneType.Library);
        Card b = card("Counterspell", me, ZoneType.Library);
        Card c = card("Ponder", me, ZoneType.Library);
        Script model = new Script("PICKS: 1").on("Choose two cards", picks("Ponder", "Counterspell"));
        List<Card> got = new ArrayList<>(seat(g, model, model).chooseCardsForEffect(new CardCollection(Arrays.asList(a, b, c)), spell(src, me),
                "Choose two cards", 2, 2, false, null));
        Assert.assertEquals(got, Arrays.asList(c, b));
        source(src);
    }

    /** "Counter target spell unless its controller pays {1}": the model pays, and it is paid. The
     *  question used to quote the stack description with engine card ids ("Lightning Bolt (12)"). */
    @Test
    public void payingForAnUnlessCostIsTheModels() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card mountain = card("Mountain", me, ZoneType.Battlefield);
        Card bolt = card("Lightning Bolt", me, ZoneType.Hand);
        LineFindingProbeTest.rivalCasts(g, "Force Spike", bolt);
        SpellAbility spike = g.getStack().peekAbility();
        Script model = new Script("CHOICE: 1").on("to prevent this", choice("Pay"));
        Assert.assertTrue(seat(g, model, model).payCostToPreventEffect(new forge.game.cost.Cost("1", false), spike, false, null));
        Assert.assertTrue(mountain.isTapped(), "the Mountain paid");
        sourceName = "Force Spike"; sourceText = spike.getHostCard().getOracleText();
    }

    /** With nothing to pay with, "Pay {2}" is not an option the seat can take: the decline is forced and
     *  nothing is asked (runs/luna-v8/g1 asked it about Spell Pierce with no mana up). One row, not two. */
    @Test
    public void anUnlessCostTheSeatCannotPayIsNotAsked() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card bolt = card("Lightning Bolt", me, ZoneType.Hand);
        LineFindingProbeTest.rivalCasts(g, "Spell Pierce", bolt);
        SpellAbility pierce = g.getStack().peekAbility();
        Script model = new Script("CHOICE: 1");
        Assert.assertFalse(seat(g, model, model).payCostToPreventEffect(new forge.game.cost.Cost("2", false), pierce, false, null));
        Assert.assertTrue(model.prompts.isEmpty(), "an unpayable cost was asked: " + model.prompts);
    }

    @Test
    public void aKickerIsTheModels() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        for (int i = 0; i < 5; i++) card("Mountain", me, ZoneType.Battlefield);
        Card burst = card("Burst Lightning", me, ZoneType.Hand);
        SpellAbility sa = spell(burst, me);
        List<OptionalCostValue> costs = forge.game.GameActionUtil.getOptionalCostValues(sa);
        Assert.assertFalse(costs.isEmpty());
        Script model = new Script("PICKS: NONE").on("optional additional costs", p -> "PICKS: 1");
        Assert.assertEquals(seat(g, model, model).chooseOptionalCosts(sa, costs), Collections.singletonList(costs.get(0)));
        source(burst);
    }

    /** Palace Jailer's two enter triggers: the model's order is the stack's, and the exile trigger's
     *  target is the model's. The order's options used to show "[Zone Changer: Palace Jailer (8)]". */
    @Test
    public void theOrderOfSimultaneousTriggersIsTheModels() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card lions = card("Savannah Lions", rival, ZoneType.Battlefield);
        Card jailer = card("Palace Jailer", me, ZoneType.Hand);
        Script model = new Script("CHOICE: 1") {
            @Override public String ask(String prompt) {
                prompts.add(prompt);
                if (prompt.contains("go on the stack at the same time")) {
                    Matcher ex = Pattern.compile("(?m)^\\s*(\\d+)\\) [^\\n]*exile target").matcher(prompt);
                    Matcher mo = Pattern.compile("(?m)^\\s*(\\d+)\\) [^\\n]*become the monarch").matcher(prompt);
                    Assert.assertTrue(ex.find() && mo.find(), prompt);
                    return "PICKS: " + ex.group(1) + "," + mo.group(1);
                }
                if (prompt.contains("Choose the TARGET")) return "CHOICE: " + opt(prompt, "Savannah Lions");
                return "CHOICE: 1";
            }
        };
        seat(g, model, model);
        g.getAction().moveToPlay(jailer, null, null);
        g.getTriggerHandler().runWaitingTriggers();
        g.getStack().addAllTriggeredAbilitiesToStack();
        Assert.assertTrue(model.asked("go on the stack at the same time"), PromptFidelityTest.decisions(model));
        SpellAbility top = g.getStack().peekAbility();
        Assert.assertTrue(top.getTargets().contains(lions), "the exile trigger resolves first, at the model's target: " + top);
    }

    @Test
    public void whatIsRevealedFromHandIsTheModels() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        card("Lightning Bolt", me, ZoneType.Hand);
        Card cs = card("Counterspell", me, ZoneType.Hand);
        Script model = new Script("PICKS: NONE").on("REVEAL", picks("Counterspell"));
        CardCollection hand = new CardCollection(me.getCardsIn(ZoneType.Hand));
        Assert.assertEquals(new ArrayList<>(seat(g, model, model).chooseCardsToRevealFromHand(0, 1, hand)), Collections.singletonList(cs));
    }

    @Test
    public void scryAndSurveilAreTheModels() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card a = card("Lightning Bolt", me, ZoneType.Library);
        Card b = card("Counterspell", me, ZoneType.Library);
        Script model = new Script("PICKS: NONE").on("(scry)", picks("Counterspell")).on("(surveil)", picks("Lightning Bolt"));
        PlayerControllerLLM ctrl = seat(g, model, model);
        org.apache.commons.lang3.tuple.ImmutablePair<CardCollection, CardCollection> scry = ctrl.arrangeForScry(new CardCollection(Arrays.asList(a, b)));
        Assert.assertEquals(new ArrayList<>(scry.getLeft()), Collections.singletonList(b));
        Assert.assertEquals(new ArrayList<>(scry.getRight()), Collections.singletonList(a));
        org.apache.commons.lang3.tuple.ImmutablePair<CardCollection, CardCollection> surveil = ctrl.arrangeForSurveil(new CardCollection(Arrays.asList(a, b)));
        Assert.assertEquals(new ArrayList<>(surveil.getLeft()), Collections.singletonList(a));
    }

    /** Brainstorm's put-back order, asked top-down. */
    @Test
    public void aPutBackOrderIsTheModels() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card bs = card("Brainstorm", me, ZoneType.Hand);
        Card a = card("Lightning Bolt", me, ZoneType.Hand);
        Card b = card("Counterspell", me, ZoneType.Hand);
        Script model = new Script("PICKS: 1").on("in your preferred order", picks("Counterspell", "Lightning Bolt"));
        seat(g, model, model).orderMoveToZoneList(new CardCollection(Arrays.asList(a, b)), ZoneType.Library, spell(bs, me));
        Assert.assertTrue(model.asked("in your preferred order"));
        source(bs);
    }

    // ------------------------------------------------------------------ yes / no

    @Test
    public void anOptionalTriggerIsTheModels() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card src = card("Recruiter of the Guard", me, ZoneType.Battlefield);
        SpellAbility sa = src.getTriggers().iterator().next().ensureAbility();
        sa.setActivatingPlayer(me);
        forge.game.trigger.WrappedAbility optional = new forge.game.trigger.WrappedAbility(src.getTriggers().iterator().next(), sa, me) {
            @Override public boolean isMandatory() { return false; }
        };
        Script model = new Script("CHOICE: 1").on("OPTIONAL TRIGGER", choice("NO"));
        Assert.assertFalse(seat(g, model, model).confirmTrigger(optional));
        Assert.assertTrue(model.asked("OPTIONAL TRIGGER"));
    }

    @Test
    public void anOptionalPaymentIsTheModels() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card src = card("Snuff Out", me, ZoneType.Hand);
        Script model = new Script("CHOICE: 1").on("Pay 4 life", choice("YES"));
        Assert.assertTrue(seat(g, model, model).confirmPayment(null, "Pay 4 life?", spell(src, me)));
        source(src);
    }

    @Test
    public void anOptionalReplacementIsTheModels() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card src = card("Mox Diamond", me, ZoneType.Hand);
        Script model = new Script("CHOICE: 1").on("discard a land card", choice("NO"));
        Assert.assertFalse(seat(g, model, model).confirmReplacementEffect(null, spell(src, me), null,
                "Do you want to discard a land card instead of putting Mox Diamond onto the battlefield?"));
        Assert.assertTrue(model.asked("discard a land card"));
    }

    @Test
    public void aYesNoIsTheModels() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card src = card("Ponder", me, ZoneType.Hand);
        Script model = new Script("CHOICE: 1").on("Yes/No decision", choice("YES"));
        Assert.assertTrue(seat(g, model, model).confirmAction(spell(src, me), PlayerActionConfirmMode.Random,
                "Do you want to shuffle your library?", null, null, null));
        source(src);
    }

    // ------------------------------------------------------------------ numbers, colours, names

    /** A small range is a menu; a wide one is a stated range answered NUMBER: (it had no DECISION line). */
    @Test
    public void numbersAreTheModels() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card src = card("Galvanic Discharge", me, ZoneType.Hand);
        Script model = new Script("CHOICE: 1").on("amount of energy", choice("2")).on("Every integer", p -> "NUMBER: 17");
        PlayerControllerLLM ctrl = seat(g, model, model);
        Assert.assertEquals(ctrl.chooseNumber(spell(src, me), "amount of energy to pay", 0, 3), 2);
        Assert.assertEquals(ctrl.chooseNumber(spell(src, me), "Choose a number", 0, 40), 17);
        source(src);
    }

    @Test
    public void aBinaryChoiceIsTheModels() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card src = card("Twiddle", me, ZoneType.Hand);
        Script model = new Script("CHOICE: 1").on("Tap or untap", choice("Untap"));
        Assert.assertFalse(seat(g, model, model).chooseBinary(spell(src, me), "Tap or untap the permanent?", BinaryChoiceType.TapOrUntap, (Boolean) null));
        source(src);
    }

    @Test
    public void coloursAreTheModels() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card src = card("Painter's Servant", me, ZoneType.Battlefield);
        ColorSet three = ColorSet.fromEnums(MagicColor.Color.WHITE, MagicColor.Color.BLUE, MagicColor.Color.RED);
        Script model = new Script("CHOICE: 1").on("Choose a color", choice("red"));
        PlayerControllerLLM ctrl = seat(g, model, model);
        Assert.assertEquals(ctrl.chooseColor("Choose a color", spell(src, me), three), MagicColor.RED);
        // The colourless-allowed ask named no source (the engine hands it a card, not an ability).
        Assert.assertEquals(ctrl.chooseColorAllowColorless("Choose a color", src, three), MagicColor.RED);
        source(src);
    }

    @Test
    public void aTypeIsTheModels() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card src = card("Cavern of Souls", me, ZoneType.Battlefield);
        // It asks for a creature type: the question read "Choose a Creature to name" (runs/loop/g04, g05).
        Script model = new Script("CHOICE: 1").on("Choose a creature type", choice("Elf"));
        Assert.assertEquals(seat(g, model, model).chooseSomeType("Creature", spell(src, me), Arrays.asList("Goblin", "Elf", "Human"), false), "Elf");
        source(src);
    }

    @Test
    public void aProtectionIsTheModels() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card src = card("Mother of Runes", me, ZoneType.Battlefield);
        Script model = new Script("CHOICE: 1").on("protect from", choice("red"));
        Assert.assertEquals(seat(g, model, model).chooseProtectionType(spell(src, me), Arrays.asList("white", "blue", "red")), "red");
        source(src);
    }

    /** A named card from a short list, and a free name; the free name's retry carries the whole ask. */
    @Test
    public void aNamedCardIsTheModels() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card src = card("Pithing Needle", me, ZoneType.Battlefield);
        List<ICardFace> faces = new ArrayList<>();
        for (String n : new String[] {"Griselbrand", "Thoughtseize"})
            faces.add(FModel.getMagicDb().getCommonCards().getCard(n).getRules().getMainPart());
        Script model = new Script("CHOICE: 1") {
            int free;
            @Override public String ask(String prompt) {
                prompts.add(prompt);
                // The free-form ask (either protocol) says in words what the name must be.
                if (prompt.contains("Name a nonland card.")) return free++ == 0 ? "Something with an activated ability." : "CARD: Grim Lavamancer";
                return "CHOICE: " + opt(prompt, "Thoughtseize");
            }
        };
        PlayerControllerLLM ctrl = seat(g, model, model);
        Assert.assertEquals(ctrl.chooseCardName(spell(src, me), faces, "Choose a card name."), "Thoughtseize");
        Assert.assertEquals(ctrl.chooseCardName(spell(src, me), f -> true, "Card.nonLand", "Choose a nonland card name."), "Grim Lavamancer");
        Assert.assertEquals(model.prompts.size(), 3, "the list ask, the free ask and its retry");
        for (String q : model.prompts) Assert.assertFalse(q.contains("Card.nonLand"), "the engine's filter is shown: " + q);
        source(src);
    }

    /** A token is not a card name (rule 201.3): a seat that names one is not taken at its word, even though `inspect`
     *  answers by a token's name. */
    @Test
    public void aTokenNameIsNotACardName() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card src = card("Pithing Needle", me, ZoneType.Battlefield);
        Script model = new Script("CARD: Goblin Token");
        PlayerControllerLLM ctrl = seat(g, model, model);
        String named = ctrl.chooseCardName(spell(src, me), f -> true, "Card", "Choose a card name.");
        Assert.assertNotEquals(named, "Goblin Token");
        Assert.assertNotEquals(named, "Goblin");
        source(src);
    }

    /** A creature type is said in its own plural: Forge wrote Heritage Druid's cost "Tap three untapped Elfs you
     *  control" on the ACTIVATE option (runs/loop/g10 turn 6). */
    @Test
    public void aTypeIsSaidInItsOwnPlural() {
        Assert.assertEquals(PlayerControllerLLM.typePlurals("Tap three untapped Elfs you control: Add {G}{G}{G}."),
                "Tap three untapped Elves you control: Add {G}{G}{G}.");
        Assert.assertEquals(PlayerControllerLLM.typePlurals("Sacrifice two Goblins and three Wolfs."),
                "Sacrifice two Goblins and three Wolves.");
        Assert.assertEquals(PlayerControllerLLM.typePlurals("Elves and Clues stay as they are."),
                "Elves and Clues stay as they are.");
    }

    /** The engine's name filter in words; a filter with anything but types and subtypes is left out, never shown raw
     *  (runs/loop/g05: "(must match: Card.nonLand)" beside Cabal Therapy's own "Choose a nonland card name"). */
    @Test
    public void aNameFilterIsSaidInWords() {
        java.util.function.Function<String, String> name = PlayerControllerLLM::nameConstraint;
        java.util.function.Function<String, String> cost = PlayerControllerLLM::plainFilters;
        Assert.assertEquals(name.apply("Card.nonLand"), "a nonland card");
        Assert.assertEquals(name.apply("Creature"), "a creature card");
        Assert.assertEquals(name.apply("Card.Land+nonBasic"), "a nonbasic land card");
        Assert.assertEquals(name.apply("Card.Artifact"), "an artifact card");
        Assert.assertEquals(name.apply("Planeswalker.Nissa"), "a Nissa planeswalker card");
        Assert.assertEquals(name.apply("Card.Elf"), "an Elf card");
        Assert.assertEquals(name.apply("Card.nonLand+nonCreature"), "a nonland noncreature card");
        // A condition that is not a type, a subtype or a colour leaves the name ask to the card's own text.
        Assert.assertNull(name.apply("Creature.cmcEQX"));
        Assert.assertNull(name.apply("Card.Self"));
        Assert.assertNull(name.apply("Card.OppOwn+!token+nonCopiedSpell"));
        Assert.assertNull(name.apply(null));
        // Costs: Force of Will's pitch read "Exile a Card.Blue+Other card from your hand".
        Assert.assertEquals(cost.apply("Pay 1 life, Exile a Card.Blue+Other card from your hand"),
                "Pay 1 life, Exile another blue card from your hand");
        Assert.assertEquals(cost.apply("Exile two Card.Blue+Other cards from your hand"), "Exile two other blue cards from your hand");
        Assert.assertEquals(cost.apply("Sacrifice a Creature.Black"), "Sacrifice a black creature");
        Assert.assertEquals(cost.apply("Sacrifice three Creature.Black"), "Sacrifice three black creatures");
        Assert.assertEquals(cost.apply("Return three Land.Basic to their owner's hand"), "Return three basic lands to their owner's hand");
        Assert.assertEquals(cost.apply("Tap four untapped Creature.withFlying you control"), "Tap four untapped creatures you control");
        Assert.assertEquals(cost.apply("Sacrifice a creature"), "Sacrifice a creature");
        // A stack line (runs/loop/g07 T5, Shallow Grave).
        Assert.assertEquals(cost.apply("ForgeAI returns a Creature.TopGraveyardCreature+YouCtrl card from their graveyard"),
                "ForgeAI returns a creature card from their graveyard");
        // Recorded stack lines across runs/ (2026-10-18 sweep): who controls it, a chosen name, a bare filter.
        Assert.assertEquals(cost.apply("ForgeAI chooses a Card.nonCreature+nonLand card from it."), "ForgeAI chooses a noncreature nonland card from it.");
        Assert.assertEquals(cost.apply("Deals 1 damage to Creature.OppCtrl."), "Deals 1 damage to creatures an opponent controls.");
        Assert.assertEquals(cost.apply("Deals 3 damage to Creature.nonElemental."), "Deals 3 damage to non-Elemental creatures.");
        Assert.assertEquals(cost.apply("They discard all of type: Card.NamedCard card."), "They discard all of type: cards with the chosen name.");
        Assert.assertEquals(cost.apply("Seat searches their library for a Remembered.sameName card, reveals it"),
                "Seat searches their library for a card with the same name, reveals it");
        Assert.assertEquals(cost.apply("deals 0 damage to Creature.ControlledBy TargetedOrController. (X=0)"),
                "deals 0 damage to creatures that player or that planeswalker's controller controls. (X=0)");
        Assert.assertEquals(cost.apply("Seat puts a Creature.YouCtrl card from their hand onto the battlefield"),
                "Seat puts a creature card from their hand onto the battlefield");
        Assert.assertEquals(cost.apply("Deals 2 damage to Creature.withFlying."), "Deals 2 damage to the creatures the card describes.");
        Assert.assertFalse(AskContract.ENGINE_FILTER.matcher(cost.apply("Exile a Card.cmcEQX card")).find());
    }

    // ------------------------------------------------------------------ choices Forge's AI made outright until 2026-10-15

    /** Fact or Fiction's piles, an opening-hand Leyline, colours, a counter kind, a keyword, clash, an optional
     *  static, a card face: each is the seat's, through the live controller. None reaches Forge's AI. */
    @Test
    public void choicesForgesAiUsedToMakeAreTheModels() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card bolt = card("Lightning Bolt", me, ZoneType.Library);
        Card bears = card("Grizzly Bears", me, ZoneType.Library);
        Card src = card("Pithing Needle", me, ZoneType.Battlefield);
        card("Grizzly Bears", me, ZoneType.Battlefield);   // one creature: the sacrifice below can be paid once, not twice
        lands(me, "Plains");                               // and the Needle's own {1}
        Script model = new Script("CHOICE: 1")
                .on("Choose a pile", choice("Pile 2"))
                .on("OPENING HAND", p -> "PICKS: NONE")
                .on("Choose colors", picks("blue", "red"))
                .on("kind of counter", choice("Loyalty"))
                .on("Choose a keyword", choice("Trample"))
                .on("CLASH", choice("Bottom"))
                .on("optional effect", choice("No"))
                .on("Choose a card face", choice("Thoughtseize"))
                .on("How many times", choice("1"))
                .on("reduce the cost", choice("1"));
        PlayerControllerLLM ctrl = seat(g, model, model);
        SpellAbility sa = spell(src, me);
        Assert.assertFalse(ctrl.chooseCardsPile(sa, new CardCollection(bolt), new CardCollection(bears), "True"), "pile 2");
        Assert.assertTrue(ctrl.chooseSaToActivateFromOpeningHand(new ArrayList<>(Arrays.asList(spell(bolt, me)))).isEmpty());
        ColorSet cs = ctrl.chooseColors("Choose two colors", sa, 2, 2, ColorSet.fromMask(MagicColor.ALL_COLORS));
        Assert.assertTrue(cs.hasBlue() && cs.hasRed() && cs.countColors() == 2, String.valueOf(cs));
        Assert.assertEquals(ctrl.chooseCounterType(Arrays.asList(forge.game.card.CounterEnumType.P1P1,
                forge.game.card.CounterEnumType.LOYALTY), sa, "Choose a kind of counter", null).getName(),
                forge.game.card.CounterEnumType.LOYALTY.getName());
        Assert.assertEquals(ctrl.chooseKeywordForPump(Arrays.asList("Flying", "Trample"), sa, "Choose a keyword", bears), "Trample");
        Assert.assertFalse(ctrl.willPutCardOnTop(bolt), "bottom");
        Assert.assertFalse(ctrl.confirmStaticApplication(src, PlayerActionConfirmMode.Random, "Apply this optional effect?", null));
        List<ICardFace> faces = new ArrayList<>();
        for (String n : new String[] {"Griselbrand", "Thoughtseize"})
            faces.add(FModel.getMagicDb().getCommonCards().getCard(n).getRules().getMainPart());
        Assert.assertEquals(ctrl.chooseSingleCardFace(sa, faces, "Choose a card face").getName(), "Thoughtseize");
        Assert.assertEquals(ctrl.chooseNumberForKeywordCost(sa, new forge.game.cost.Cost("Sac<1/Creature>", false), null, null, 2), 1);
        // A cost reduction is the seat's when it pays; pricing takes the whole reduction without asking (#225).
        Assert.assertEquals((int) ctrl.inRealPaymentForTest(() -> ctrl.chooseNumberForCostReduction(sa, 0, 2)), 1);
        Assert.assertEquals(ctrl.chooseNumberForCostReduction(sa, 0, 2), 2, "pricing asks nothing");
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0);
    }

    /** Edict-style destroy, a spell chosen for an effect, and "discard two unless you discard an artifact". */
    @Test
    public void destroyAndSpellAndDiscardUnlessAreTheModels() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card bears = card("Grizzly Bears", me, ZoneType.Battlefield);
        Card lions = card("Savannah Lions", me, ZoneType.Battlefield);
        Card bolt = card("Lightning Bolt", me, ZoneType.Hand);
        Card petal = card("Lotus Petal", me, ZoneType.Hand);
        card("Mountain", me, ZoneType.Hand);
        Card src = card("Pithing Needle", rival, ZoneType.Battlefield);
        Script model = new Script("CHOICE: 1")
                .on("DESTROY", picks("Savannah Lions"))
                .on("Choose a spell", choice("Lightning Bolt"))
                .on("DISCARD", picks("Lotus Petal"));
        PlayerControllerLLM ctrl = seat(g, model, model);
        SpellAbility sa = spell(src, rival);
        Assert.assertEquals(ctrl.choosePermanentsToDestroy(sa, 1, 1, new CardCollection(Arrays.asList(bears, lions)), "Choose a creature to DESTROY").getFirst(), lions);
        SpellAbility boltSa = spell(bolt, me), petalSa = spell(petal, me);
        Assert.assertEquals(ctrl.chooseSingleSpellForEffect(Arrays.asList(petalSa, boltSa), sa, "Choose a spell", null), boltSa);
        Assert.assertEquals(ctrl.chooseCardsToDiscardUnlessType(2, me.getCardsIn(ZoneType.Hand), new String[] {"Artifact"}, sa).size(), 1,
                "one artifact instead of two cards");
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0);
    }

    /** Convoke: which creatures help pay is the seat's (Forge's AI paid nothing so), and each pays a symbol
     *  it can; changing a spell's target (Misdirection-style) is the seat's (Forge's AI never retargeted). */
    @Test
    public void convokeAndANewTargetAreTheModels() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card stoke = card("Stoke the Flames", me, ZoneType.Hand);       // {2}{R}{R}, convoke
        Card goblin = card("Goblin Guide", me, ZoneType.Battlefield);    // red
        Card bears = card("Grizzly Bears", me, ZoneType.Battlefield);    // green
        card("Savannah Lions", me, ZoneType.Battlefield);
        lands(me, "Mountain", "Forest");   // the {1}{R} the two convokers leave (since harness-epoch-40 it must stay payable)
        Card bolt = card("Lightning Bolt", me, ZoneType.Hand);
        Card goyf = card("Tarmogoyf", rival, ZoneType.Battlefield);
        Script model = new Script("CHOICE: 1")
                .on("CONVOKE", picks("Goblin Guide", "Grizzly Bears"))
                .on("CHANGE TARGET", choice("Tarmogoyf"));
        PlayerControllerLLM ctrl = seat(g, model, model);
        SpellAbility sa = spell(stoke, me);
        Map<Card, forge.card.mana.ManaCostShard> paid = ctrl.inRealPaymentForTest(() -> ctrl.chooseCardsForConvokeOrImprovise(sa,
                stoke.getManaCost(), me.getCreaturesInPlay(), false, true, null));
        Assert.assertEquals(paid.size(), 2, String.valueOf(paid));
        Assert.assertEquals(paid.get(goblin), forge.card.mana.ManaCostShard.RED, "the red creature pays a red symbol");
        Assert.assertEquals(paid.get(bears), forge.card.mana.ManaCostShard.GENERIC, "the green one pays generic");
        SpellAbility boltSa = spell(bolt, me);
        boltSa.getTargets().add(rival);
        forge.game.spellability.TargetChoices t = ctrl.chooseNewTargetsFor(boltSa, null, true);
        Assert.assertNotNull(t, "the seat chose a new target");
        Assert.assertTrue(t.contains(goyf), String.valueOf(t));
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0);
    }

    @Test
    public void aSpellWithSeveralTargetsGetsTheModelsNewSet() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card flicker = card("Ghostly Flicker", me, ZoneType.Hand);      // exactly two targets
        Card goblin = card("Goblin Guide", me, ZoneType.Battlefield);
        Card bears = card("Grizzly Bears", me, ZoneType.Battlefield);
        Card lions = card("Savannah Lions", me, ZoneType.Battlefield);
        Script model = new Script("CHOICE: 1").on("CHANGE TARGETS", picks("Grizzly Bears", "Savannah Lions"));
        PlayerControllerLLM ctrl = seat(g, model, model);
        SpellAbility sa = spell(flicker, me);
        sa.getTargets().add(goblin);
        sa.getTargets().add(bears);
        forge.game.spellability.TargetChoices t = ctrl.chooseNewTargetsFor(sa, null, true);
        Assert.assertNotNull(t, "the seat chose a new set");
        Assert.assertTrue(t.contains(bears) && t.contains(lions) && !t.contains(goblin), String.valueOf(t));

        // One target where the spell needs two: the old targets stay.
        Script one = new Script("CHOICE: 1").on("CHANGE TARGETS", picks("Savannah Lions"));
        PlayerControllerLLM ctrl1 = seat(g, one, one);
        SpellAbility sa1 = spell(flicker, me);
        sa1.getTargets().add(goblin);
        sa1.getTargets().add(bears);
        Assert.assertNull(ctrl1.chooseNewTargetsFor(sa1, null, true), "a set the spell cannot have keeps the old one");
        Assert.assertTrue(sa1.getTargets().contains(goblin) && sa1.getTargets().contains(bears), String.valueOf(sa1.getTargets()));
        Assert.assertEquals(ctrl.aiDelegationsCount() + ctrl1.aiDelegationsCount(), 0);
    }

    @Test
    public void anEffectPlayedWithoutTheStackHasTheModelsTargets() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card bolt = card("Lightning Bolt", me, ZoneType.Hand);
        card("Goblin Guide", rival, ZoneType.Battlefield);
        Card goyf = card("Tarmogoyf", rival, ZoneType.Battlefield);
        card("Mountain", me, ZoneType.Battlefield);                     // Bolt's {R}
        Script model = new Script("CHOICE: 1").on("Lightning Bolt", choice("Tarmogoyf"));
        PlayerControllerLLM ctrl = seat(g, model, model);
        SpellAbility sa = spell(bolt, me);
        ctrl.playSpellAbilityNoStack(sa, true);
        Card now = g.getCardState(goyf);
        Assert.assertTrue(now.getDamage() == 3 || now.isInZone(ZoneType.Graveyard),
                "the model's target took the damage: " + now + " in " + now.getZone() + ", damage " + now.getDamage());
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0);
    }

    @Test
    public void aDividedSpellKeepsItsPortionsOnItsNewTargets() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card arc = card("Arc Lightning", me, ZoneType.Hand);            // 3 divided among up to three
        Card goblin = card("Goblin Guide", rival, ZoneType.Battlefield);
        Card bears = card("Grizzly Bears", rival, ZoneType.Battlefield);
        Card lions = card("Savannah Lions", rival, ZoneType.Battlefield);
        Card goyf = card("Tarmogoyf", rival, ZoneType.Battlefield);
        Script model = new Script("CHOICE: 1")
                .on("CHANGE TARGETS", picks("Savannah Lions", "Tarmogoyf"))
                .on("DIVIDE: which portion goes to Savannah Lions", choice("1"));
        PlayerControllerLLM ctrl = seat(g, model, model);
        SpellAbility sa = spell(arc, me);
        sa.getTargets().add(goblin);
        sa.addDividedAllocation(goblin, 2);
        sa.getTargets().add(bears);
        sa.addDividedAllocation(bears, 1);
        forge.game.spellability.TargetChoices t = ctrl.chooseNewTargetsFor(sa, null, true);
        Assert.assertNotNull(t, "the seat chose a new set");
        Assert.assertEquals(t.getDividedValue(lions), Integer.valueOf(1), "the seat gave the Lions the 1");
        Assert.assertEquals(t.getDividedValue(goyf), Integer.valueOf(2), "and Tarmogoyf the 2 left");
        Assert.assertEquals(t.getTotalDividedValue(), 3);

        // One target holding the whole division (Forked Bolt, up to two): the new target takes all of it.
        Script one = new Script("CHOICE: 1").on("CHANGE TARGETS", picks("Tarmogoyf"));
        PlayerControllerLLM ctrl1 = seat(g, one, one);
        Card fork = card("Forked Bolt", me, ZoneType.Hand);
        SpellAbility sa1 = spell(fork, me);
        sa1.getTargets().add(goblin);
        sa1.addDividedAllocation(goblin, 2);
        forge.game.spellability.TargetChoices t1 = ctrl1.chooseNewTargetsFor(sa1, null, true);
        Assert.assertNotNull(t1);
        Assert.assertEquals(t1.getDividedValue(goyf), Integer.valueOf(2), String.valueOf(t1));
        Assert.assertEquals(ctrl.aiDelegationsCount() + ctrl1.aiDelegationsCount(), 0);
    }

    /** Berserk on a 3/3: X is the target's power, so the stack says "+3/+0". The resolve line (the seat's GAME
     *  HISTORY) was built after the pump applied, re-read the pumped power and said "+6/+0"; the applied amount was +3
     *  either way (g06 seed 4106 T7: "+5/+0" on the stack, "+10/+0" in history). HARNESS PATCH of MagicStack.java. */
    @Test
    public void aPumpResolveLineSaysWhatTheStackPreviewSays() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card giant = card("Hill Giant", me, ZoneType.Battlefield);
        Assert.assertEquals(giant.getNetPower(), 3, "fixture: a 3-power target");
        LineFindingProbeTest.rivalCasts(g, "Berserk", giant);
        Assert.assertTrue(g.getStack().peekAbility().getStackDescription().contains("+3/+0"),
                "fixture: the stack preview says +3: " + g.getStack().peekAbility().getStackDescription());
        g.getStack().resolveStack();
        Assert.assertEquals(giant.getNetPower(), 6, "the +3 applied");
        String resolveLine = null;
        for (GameLogEntry e : g.getGameLog().getAllEntries()) {
            if (e.type() == GameLogEntryType.STACK_RESOLVE && e.message().contains("Hill Giant")) {
                resolveLine = e.message();
            }
        }
        Assert.assertNotNull(resolveLine, "the resolve reached the game log");
        Assert.assertTrue(resolveLine.contains("+3/+0"), "the resolve line says what was applied: " + resolveLine);
        Assert.assertFalse(resolveLine.contains("+6/+0"), "the resolve line does not re-read the pumped power: " + resolveLine);
        Assert.assertTrue(resolveLine.contains("trample"), resolveLine);
    }

    // ------------------------------------------------------------------ the gate

    /** Runs last: every type the seat asks has a test above that a model answered, and nothing above
     *  asked a type this class does not list. */
    @Test(priority = 1000)
    public void everyOwnedDecisionTypeIsExercisedHere() {
        Set<String> missing = new TreeSet<>(OWNED);
        missing.removeAll(ANSWERED);
        Assert.assertTrue(missing.isEmpty(), "owned decision types no test here drives through the live controller: " + missing);
        Set<String> unknown = new TreeSet<>(ANSWERED);
        unknown.removeAll(OWNED);
        Assert.assertTrue(unknown.isEmpty(), "decision types asked here that OWNED (and GOLDEN-CHECKS.md) do not list: " + unknown);
    }
}
