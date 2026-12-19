package forge.spike;

import static forge.spike.LineFindingProbeTest.bareGame;
import static forge.spike.LineFindingProbeTest.card;

import java.util.Arrays;
import java.util.List;

import org.testng.Assert;
import org.testng.annotations.AfterClass;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import forge.ai.LobbyPlayerAi;
import forge.game.Game;
import forge.game.card.Card;
import forge.game.phase.PhaseType;
import forge.game.player.Player;
import forge.game.zone.ZoneType;

/** The menus the seat picks from (critique batch 5). */
public class MenuTruthTest {

    @BeforeClass
    public void quickRetries() { QuickRetries.on(); }

    @AfterClass(alwaysRun = true)
    public void realRetries() { QuickRetries.off(); }

    @BeforeClass
    public void init() { new LineFindingProbeTest().initializeModel(); }

    @BeforeMethod
    public void faithful() { LlmSpikeGui.PlayerControllerLLM.TEST_PROFILE_OVERRIDE = LlmSpikeGui.ContextProfile.V4_FAITHFUL; }

    @AfterMethod(alwaysRun = true)
    public void legacy() { LlmSpikeGui.PlayerControllerLLM.TEST_PROFILE_OVERRIDE = null; }

    private static LlmSpikeGui.PlayerControllerLLM seat(Game g, LineFindingProbeTest.Recorder model) {
        Player me = g.getPlayers().get(0);
        LlmSpikeGui.PlayerControllerLLM ctrl = new LlmSpikeGui.PlayerControllerLLM(g, me,
                new LobbyPlayerAi("Seat", null), "Seat", "", model, model, "llm");
        me.dangerouslySetController(ctrl);
        return ctrl;
    }

    private static String decision(String prompt) { return prompt.substring(prompt.lastIndexOf("DECISION:")); }

    /** O18: Swords to Plowshares listed the seat's own creatures first. The opponents' come first. */
    @Test
    public void aTargetListPutsTheOpponentsObjectsFirst() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        card("Plains", me, ZoneType.Battlefield);
        card("Grizzly Bears", me, ZoneType.Battlefield);
        card("Serra Angel", rival, ZoneType.Battlefield);
        card("Swords to Plowshares", me, ZoneType.Hand);
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 1")
                .on("You have priority", GoldenChecksTest.choice("CAST Swords to Plowshares"));
        seat(g, model).chooseSpellAbilityToPlay();
        String ask = model.prompts.stream().filter(p -> p.contains("Choose the TARGET")).findFirst().orElse("");
        String d = decision(ask);
        Assert.assertTrue(d.indexOf("Serra Angel") >= 0 && d.indexOf("Serra Angel") < d.indexOf("Grizzly Bears"), d);
    }

    /** O3: attackers were "Name (P/T)", unlike every other option; they are named by handle and state. */
    @Test
    public void anAttackerIsNamedByItsHandle() {
        Game g = bareGame(PhaseType.COMBAT_DECLARE_ATTACKERS);
        Player me = g.getPlayers().get(0);
        card("Grizzly Bears", me, ZoneType.Battlefield).setSickness(false);
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("PICKS: none");
        seat(g, model).declareAttackers(me, new forge.game.combat.Combat(me));
        String d = decision(model.prompts.get(0));
        Assert.assertTrue(d.matches("(?s).*1\\) Grizzly Bears 2/2[^\\n]*@\\d+.*"), d);
    }

    /** C16: a multi-target play could not be cancelled; a single-target one could. */
    @Test
    public void aMultiTargetPlayCanBeCancelled() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        card("Mountain", me, ZoneType.Battlefield);
        card("Serra Angel", rival, ZoneType.Battlefield);
        card("Forked Bolt", me, ZoneType.Hand);
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 99")
                .on("You have priority", p -> p.contains("cancelled") ? "CHOICE: 99" : GoldenChecksTest.choice("CAST Forked Bolt").apply(p))
                .on("Choose TARGETS", p -> "PICKS: " + GoldenChecksTest.opt(p, "CANCEL"));
        LlmSpikeGui.PlayerControllerLLM ctrl = seat(g, model);
        ctrl.chooseSpellAbilityToPlay();
        Assert.assertTrue(model.prompts.stream().anyMatch(p -> p.contains("Choose TARGETS") && p.contains("CANCEL")), "offered");
        Assert.assertEquals(g.getStack().size(), 0, "nothing was cast");
        Assert.assertEquals(rival.getLife(), 20);
    }

    /** C22: first fit gave a green-white creature {G} and left a mono-green pick paying nothing. */
    @Test
    public void convokeSymbolsAreMatchedToTheMostPicks() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card selesnya = card("Qasali Pridemage", me, ZoneType.Battlefield);   // green-white
        Card elf = card("Llanowar Elves", me, ZoneType.Battlefield);          // green
        List<Card> opts = Arrays.asList(selesnya, elf);
        List<forge.card.mana.ManaCostShard> shards = Arrays.asList(forge.card.mana.ManaCostShard.GREEN, forge.card.mana.ManaCostShard.WHITE);
        java.util.Map<Card, forge.card.mana.ManaCostShard> got = LlmSpikeGui.PlayerControllerLLM.assignConvoke(opts, Arrays.asList(0, 1), shards, true);
        Assert.assertEquals(got.size(), 2, "both pay: " + got);
        Assert.assertEquals(got.get(elf), forge.card.mana.ManaCostShard.GREEN);
        Assert.assertEquals(got.get(selesnya), forge.card.mana.ManaCostShard.WHITE);
    }

    private static String menu(GoldenChecksTest.Script model) {
        return model.prompts.stream().filter(p -> p.contains("You have priority")).map(MenuTruthTest::decision).findFirst().orElse("");
    }

    /** Review D5: a modal double-faced card with two land faces offered only its first, so a Pathway's back face could
     *  never be played. Both faces are offered, each under its own name, and the back face is the one played. */
    @Test
    public void bothLandFacesOfAPathwayAreOfferedAndTheBackIsPlayable() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        card("Brightclimb Pathway", me, ZoneType.Hand);
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 99")
                .on("You have priority", GoldenChecksTest.choice("PLAY LAND Grimclimb Pathway"));
        LlmSpikeGui.PlayerControllerLLM ctrl = seat(g, model);
        List<forge.game.spellability.SpellAbility> r = ctrl.chooseSpellAbilityToPlay();
        String m = menu(model);
        Assert.assertTrue(m.contains("PLAY LAND Brightclimb Pathway"), "the front face: " + m);
        Assert.assertTrue(m.contains("PLAY LAND Grimclimb Pathway"), "the back face, by its own name: " + m);
        Assert.assertNotNull(r, "a land was chosen: " + m);
        ctrl.playChosenSpellAbility(r.get(0));
        Card played = me.getCardsIn(ZoneType.Battlefield).get(0);
        Assert.assertEquals(played.getName(), "Grimclimb Pathway", "the face the seat named was played");
    }

    /** Review D5: a spell-front, land-back card's land play was labelled with the spell's name. */
    @Test
    public void aSpellFrontCardsLandFaceIsLabelledWithTheLandsName() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        card("Valakut Awakening", me, ZoneType.Hand);
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 99");
        seat(g, model).chooseSpellAbilityToPlay();
        String m = menu(model);
        Assert.assertTrue(m.contains("PLAY LAND Valakut Stoneforge"), "the land face's name: " + m);
        Assert.assertFalse(m.contains("PLAY LAND Valakut Awakening"), "not the spell's: " + m);
    }

    /** Review R6: a floatable mana ability was offered once per card name, so of two Llanowar Elves, one with a +1/+1
     *  counter, only one could be tapped from the menu. Copies a player can tell apart are each offered; identical
     *  copies stay one option. */
    @Test
    public void manaSourcesThatDifferAreEachOfferedAndIdenticalOnesAreOne() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        card("Llanowar Elves", me, ZoneType.Battlefield);
        card("Llanowar Elves", me, ZoneType.Battlefield).setCounters(forge.game.card.CounterEnumType.P1P1, 1);
        card("Forest", me, ZoneType.Battlefield);
        card("Forest", me, ZoneType.Battlefield);
        card("Elvish Mystic", me, ZoneType.Hand);   // something to cast, so the menu is not PASS only
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 99");
        seat(g, model).chooseSpellAbilityToPlay();
        String m = menu(model);
        long elves = m.lines().filter(l -> l.contains("Llanowar Elves")).count();
        long forests = m.lines().filter(l -> l.contains("Forest")).count();
        Assert.assertEquals(elves, 2L, "the Elves with a counter and the one without: " + m);
        Assert.assertEquals(forests, 1L, "two identical Forests are one option: " + m);
    }

    /** Review R2: a play whose target another player chooses ("gain control of target creature of an opponent's choice
     *  they control") took Forge AI's play path, and the seat itself picked the opponent's creature at the menu. Now
     *  the seat's own routine plays it, the seat names which opponent chooses, and that opponent's controller chooses. */
    @Test
    public void anOpponentsChoiceOfTargetIsTheOpponentsAndWhichOpponentIsTheSeats() {
        Game g = bareGame(PhaseType.MAIN1, 3);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1), third = g.getPlayers().get(2);
        for (int i = 0; i < 5; i++) card("Plains", me, ZoneType.Battlefield);
        card("Grizzly Bears", rival, ZoneType.Battlefield);
        Card angel = card("Serra Angel", third, ZoneType.Battlefield);
        card("Evangelize", me, ZoneType.Hand);
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 1")
                .on("You have priority", GoldenChecksTest.choice("CAST Evangelize"))
                .on("Choose the TARGET", GoldenChecksTest.choice("Grizzly Bears"))
                .on("opponent chooses", GoldenChecksTest.choice("opponent (Third)"));
        LlmSpikeGui.PlayerControllerLLM ctrl = seat(g, model);
        List<forge.game.spellability.SpellAbility> r = ctrl.chooseSpellAbilityToPlay();
        Assert.assertNotNull(r, "Evangelize was chosen: " + PromptFidelityTest.decisions(model));
        ctrl.playChosenSpellAbility(r.get(0));
        Assert.assertTrue(model.prompts.stream().noneMatch(p -> decision(p).contains("Choose the TARGET")),
                "the seat did not choose the opponent's creature");
        Assert.assertTrue(model.prompts.stream().anyMatch(p -> decision(p).contains("opponent chooses")),
                "the seat named which opponent chooses");
        while (!g.getStack().isEmpty()) g.getStack().resolveStack();
        Assert.assertEquals(angel.getController(), me, "the creature the chosen opponent chose changed control");
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0);
    }

    /** Review M4 (b): Volcanic Offering mixes the caster's targets with an opponent's. Forge's AI opponent, asked for
     *  its part, walked the chain and re-picked the seat's own targets; they are kept. */
    @Test
    public void theSeatsOwnTargetsSurviveTheOpponentsChoiceOnVolcanicOffering() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        for (int i = 0; i < 5; i++) card("Mountain", me, ZoneType.Battlefield);
        card("Volcanic Island", rival, ZoneType.Battlefield);
        card("Tropical Island", rival, ZoneType.Battlefield);
        Card bears = card("Grizzly Bears", rival, ZoneType.Battlefield);
        card("Serra Angel", rival, ZoneType.Battlefield);
        card("Volcanic Offering", me, ZoneType.Hand);
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 1")
                .on("You have priority", GoldenChecksTest.choice("CAST Volcanic Offering"))
                .on("nonbasic land", GoldenChecksTest.choice("Volcanic Island"))
                .on("creature", GoldenChecksTest.choice("Grizzly Bears"));
        LlmSpikeGui.PlayerControllerLLM ctrl = seat(g, model);
        List<forge.game.spellability.SpellAbility> r = ctrl.chooseSpellAbilityToPlay();
        Assert.assertNotNull(r, PromptFidelityTest.decisions(model));
        ctrl.playChosenSpellAbility(r.get(0));
        Assert.assertEquals(g.getStack().size(), 1, "cast: " + PromptFidelityTest.decisions(model));
        forge.game.spellability.SpellAbility cast = g.getStack().peekAbility();
        for (forge.game.spellability.SpellAbility part = cast; part != null; part = part.getSubAbility()) {
            if (!part.usesTargeting() || part.hasParam("TargetingPlayer")) continue;
            String want = "DealDamage".equals(String.valueOf(part.getApi())) ? "Grizzly Bears" : "Volcanic Island";
            Assert.assertEquals(part.getTargets().getFirstTargetedCard() == null ? null : part.getTargets().getFirstTargetedCard().getName(),
                    want, "the seat's own target of " + part.getApi() + " was kept");
        }
        Assert.assertTrue(bears.isInPlay());
    }

    /** Review M4 (a): the seat, as the opponent who chooses a target of another player's Volcanic Offering, is asked
     *  for that part alone; the caster's later parts are not targeted by it. */
    @Test
    public void theSeatChoosingForAnotherPlayersSpellTargetsOnlyItsPart() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        card("Volcanic Island", me, ZoneType.Battlefield);
        card("Tropical Island", me, ZoneType.Battlefield);
        card("Grizzly Bears", me, ZoneType.Battlefield);
        Card offering = card("Volcanic Offering", rival, ZoneType.Hand);
        forge.game.spellability.SpellAbility sa = offering.getFirstSpellAbility();
        sa.setActivatingPlayer(rival);
        forge.game.spellability.SpellAbility mine = null, later = null;
        for (forge.game.spellability.SpellAbility p = sa; p != null; p = p.getSubAbility()) {
            if (p.hasParam("TargetingPlayer") && mine == null) mine = p;
            else if (mine != null && p.usesTargeting() && !p.hasParam("TargetingPlayer") && later == null) later = p;
        }
        Assert.assertNotNull(mine); Assert.assertNotNull(later);
        mine.setTargetingPlayer(me);
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 1")
                .on("TARGET", GoldenChecksTest.choice("Tropical Island"));
        LlmSpikeGui.PlayerControllerLLM ctrl = seat(g, model);
        ctrl.chooseTargetsFor(mine);
        Assert.assertEquals(mine.getTargets().getFirstTargetedCard().getName(), "Tropical Island", PromptFidelityTest.decisions(model));
        Assert.assertTrue(later.getTargets() == null || later.getTargets().isEmpty(), "the caster's own part was not targeted");
    }

    /** Review L1: a play whose target another player chooses is not offered when no such player has a legal target. */
    @Test
    public void anOpponentsChoiceWithNothingToChooseIsNotOffered() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        for (int i = 0; i < 5; i++) card("Plains", me, ZoneType.Battlefield);
        card("Evangelize", me, ZoneType.Hand);
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 99");
        seat(g, model).chooseSpellAbilityToPlay();
        Assert.assertFalse(model.prompts.stream().anyMatch(p -> decision(p).contains("CAST Evangelize")), "offered with no creature");
    }

    /** Full-play #2 (measure): a spell the engine would let the seat cast now but the harness's test payment cannot
     *  pay is not on the menu; that drop is logged once per window and counted for the seat's game line. */
    /** Full-play #2 (review A2): a play the seat simply cannot afford (one Plains, a five-mana Angel) is not
     *  logged or counted as unpayable by the test: only the plays the test rejected inside the mana bound are. */
    @Test
    public void aSpellBeyondTheManaBoundIsNotCountedAsUnpayableByTest() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        card("Plains", me, ZoneType.Battlefield);
        card("Serra Angel", me, ZoneType.Hand);
        LlmSpikeGui.PlayerControllerLLM.PlayOptions po = LlmSpikeGui.PlayerControllerLLM.enumeratePlayOptions(me, true, true);
        Assert.assertTrue(po.spells.stream().noneMatch(sa -> sa.getHostCard().getName().equals("Serra Angel")), "on the menu");
        Assert.assertTrue(po.unpayable.stream().anyMatch(sa -> sa.getHostCard().getName().equals("Serra Angel")), "not seen");
        int before = LlmSpikeGui.menuUnpayable("Seat");
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 99");
        LlmSpikeGui.PlayerControllerLLM ctrl = seat(g, model);
        String log = LineFindingProbeTest.logOf(() -> { ctrl.chooseSpellAbilityToPlay(); ctrl.chooseSpellAbilityToPlay(); });
        Assert.assertFalse(log.contains("unpayable by test"), log);
        Assert.assertEquals(LlmSpikeGui.menuUnpayable("Seat") - before, 0);
    }

    /** Final review: the engine's adjust asks an assist spell's helper to pay generic mana whatever its test flag
     *  (CostAdjustment.adjustCostByAssist), and a failed try does not give it back: assist spends before payment. */
    @Test
    public void anAssistSpellSpendsBeforeThePayment() {
        Game g = bareGame(PhaseType.MAIN1);
        Card down = card("Bring Down", g.getPlayers().get(0), ZoneType.Hand);
        Assert.assertEquals(LlmSpikeGui.PlayerControllerLLM.spendsBeforePayment(down.getFirstSpellAbility()), "assist");
        Card bears = card("Grizzly Bears", g.getPlayers().get(0), ZoneType.Hand);
        Assert.assertNull(LlmSpikeGui.PlayerControllerLLM.spendsBeforePayment(bears.getFirstSpellAbility()));
    }

    /** Review A1: the real payment exiles delved cards before it taps a mana source, and a failed try does not
     *  return them. A delve spell the test payment misses (the seam) is therefore not offered untested: it is
     *  logged once per window, with its own reason, and counted; the graveyard is untouched. */
    @Test
    public void aDelveSpellTheTestPaymentMissesIsNotOfferedAndTheGraveyardStays() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        card("Island", me, ZoneType.Battlefield);
        for (int i = 0; i < 7; i++) card("Grizzly Bears", me, ZoneType.Graveyard);
        Card cruise = card("Treasure Cruise", me, ZoneType.Hand);
        LlmSpikeGui.PlayerControllerLLM.TEST_UNPAYABLE = sa -> sa.getHostCard() == cruise;
        try {
            int before = LlmSpikeGui.menuUnpayable("Seat");
            GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 99");
            LlmSpikeGui.PlayerControllerLLM ctrl = seat(g, model);
            LlmSpikeGui.PlayerControllerLLM.PlayOptions po = LlmSpikeGui.PlayerControllerLLM.enumeratePlayOptions(me, true, true);
            Assert.assertTrue(named(po.unpayable, "Treasure Cruise"), "the seam did not apply");
            Assert.assertFalse(named(po.mightPay, "Treasure Cruise"), "offered untested");
            Assert.assertFalse(named(modelMenu(ctrl, me), "Treasure Cruise"));
            Assert.assertNotEquals(LlmSpikeGui.PlayerControllerLLM.castTag(me, cruise, LlmSpikeGui.PlayerControllerLLM.untappedManaTally(me)),
                    LlmSpikeGui.PlayerControllerLLM.UNTESTED_PAY_TAG);
            String log = LineFindingProbeTest.logOf(() -> {
                List<forge.game.spellability.SpellAbility> r = ctrl.chooseSpellAbilityToPlay();
                if (r != null) ctrl.playChosenSpellAbility(r.get(0));
                ctrl.chooseSpellAbilityToPlay();
            });
            Assert.assertTrue(log.matches("(?s).*\\[ROUTER\\] menu: unpayable by test[^\\n]*delve[^\\n]*Treasure Cruise.*"), log);
            Assert.assertEquals(log.split("unpayable by test", -1).length - 1, 1, "logged once per window:\n" + log);
            Assert.assertEquals(LlmSpikeGui.menuUnpayable("Seat") - before, 1);
            Assert.assertEquals(me.getCardsIn(ZoneType.Graveyard).size(), 7, "delved");
            Assert.assertTrue(cruise.isInZone(ZoneType.Hand), "" + cruise.getZone());
        } finally {
            LlmSpikeGui.PlayerControllerLLM.TEST_UNPAYABLE = null;
        }
    }

    private static boolean named(java.util.Collection<forge.game.spellability.SpellAbility> l, String name) {
        return l.stream().anyMatch(sa -> sa.getHostCard().getName().equals(name));
    }

    private static List<forge.game.spellability.SpellAbility> modelMenu(LlmSpikeGui.PlayerControllerLLM ctrl, Player me) {
        return ctrl.menuSpells(LlmSpikeGui.PlayerControllerLLM.enumeratePlayOptions(me, true, true));
    }

    /** Full-play #2 (offer): the test payment says no, the mana is there. Plains feeds Mystic Gate's filter ({W/U},
     *  {T}: add {U}{U}), which pays Merfolk Looter's {1}{U}; the greedy test does not see that line. The play is on
     *  the model's menu with the note and the hand tag agrees. The harness's automatic payment is the same greedy
     *  routine, so the try fails and leaves the board as it was (the seat's way through is to float the mana first:
     *  both mana abilities are on the faithful menu). */
    @Test
    public void aFilterLandPlayTheTestPaymentMissesIsOfferedWithTheNote() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        card("Plains", me, ZoneType.Battlefield);
        card("Mystic Gate", me, ZoneType.Battlefield);
        Card looter = card("Merfolk Looter", me, ZoneType.Hand);
        LlmSpikeGui.PlayerControllerLLM.PlayOptions po = LlmSpikeGui.PlayerControllerLLM.enumeratePlayOptions(me, true, true);
        Assert.assertFalse(named(po.spells, "Merfolk Looter"), "the greedy test paid it: not a false negative");
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 1")
                .on("You have priority", GoldenChecksTest.choiceWith("Merfolk Looter"));
        LlmSpikeGui.PlayerControllerLLM ctrl = seat(g, model);
        Assert.assertTrue(named(modelMenu(ctrl, me), "Merfolk Looter"), "not offered");
        Assert.assertEquals(LlmSpikeGui.PlayerControllerLLM.castTag(me, looter, LlmSpikeGui.PlayerControllerLLM.untappedManaTally(me)),
                LlmSpikeGui.PlayerControllerLLM.UNTESTED_PAY_TAG);
        List<forge.game.spellability.SpellAbility> r = ctrl.chooseSpellAbilityToPlay();
        Assert.assertNotNull(r, "passed");
        ctrl.playChosenSpellAbility(r.get(0));
        String m = menu(model);
        Assert.assertTrue(m.contains("Merfolk Looter") && m.contains(LlmSpikeGui.PlayerControllerLLM.UNTESTED_PAY_NOTE), m);
        Assert.assertTrue(m.indexOf(LlmSpikeGui.PlayerControllerLLM.UNTESTED_PAY_NOTE) < m.indexOf("PASS"), m);
        Assert.assertTrue(looter.isInZone(ZoneType.Hand), "the greedy payment paid it: " + looter.getZone());
        Assert.assertTrue(me.getCardsIn(ZoneType.Battlefield).stream().noneMatch(Card::isTapped), "a land stayed tapped");
    }

    /** Full-play #2 (offer), through the test seam: the test payment is made to say no for Grizzly Bears beside two
     *  Forests. The play is offered with the note and choosing it casts the Bears, because the real payment pays. */
    @Test
    public void aPlayTheTestPaymentMissesIsCastWhenTheRealPaymentPays() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        card("Forest", me, ZoneType.Battlefield);
        card("Forest", me, ZoneType.Battlefield);
        Card bears = card("Grizzly Bears", me, ZoneType.Hand);
        LlmSpikeGui.PlayerControllerLLM.TEST_UNPAYABLE = sa -> sa.getHostCard() == bears;
        try {
            GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 1")
                    .on("You have priority", GoldenChecksTest.choiceWith("Grizzly Bears"));
            LlmSpikeGui.PlayerControllerLLM ctrl = seat(g, model);
            Assert.assertFalse(named(LlmSpikeGui.PlayerControllerLLM.enumeratePlayOptions(me, true, true).spells, "Grizzly Bears"));
            List<forge.game.spellability.SpellAbility> r = ctrl.chooseSpellAbilityToPlay();
            String m = menu(model);
            Assert.assertTrue(m.contains("Grizzly Bears") && m.contains(LlmSpikeGui.PlayerControllerLLM.UNTESTED_PAY_NOTE), m);
            Assert.assertNotNull(r, "passed");
            ctrl.playChosenSpellAbility(r.get(0));
            Assert.assertTrue(bears.isInZone(ZoneType.Stack), "not cast: " + bears.getZone());
        } finally {
            LlmSpikeGui.PlayerControllerLLM.TEST_UNPAYABLE = null;
        }
    }

    /** Full-play #2 (offer): too little mana for the cost by the sound bound (one Plains, a five-mana Angel): the cast
     *  is impossible, so it is not offered and the hand tag stays the plain affordability one. */
    @Test
    public void aPlayBeyondTheManaBoundIsNotOffered() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        card("Plains", me, ZoneType.Battlefield);
        Card angel = card("Serra Angel", me, ZoneType.Hand);
        LlmSpikeGui.PlayerControllerLLM ctrl = seat(g, new GoldenChecksTest.Script("CHOICE: 99"));
        Assert.assertFalse(named(modelMenu(ctrl, me), "Serra Angel"));
        Assert.assertNotEquals(LlmSpikeGui.PlayerControllerLLM.castTag(me, angel, LlmSpikeGui.PlayerControllerLLM.untappedManaTally(me)),
                LlmSpikeGui.PlayerControllerLLM.UNTESTED_PAY_TAG);
    }

    /** Full-play #2 (offer), colour: two Mountains make two mana but no blue, so Merfolk Looter ({1}{U}) cannot be
     *  cast: it stays counted as unpayable by the test, is not in mightPay, not on the menu, and not tagged. */
    @Test
    public void aCardNoSourceCanMakeTheColourOfIsNotOffered() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        card("Mountain", me, ZoneType.Battlefield);
        card("Mountain", me, ZoneType.Battlefield);
        Card looter = card("Merfolk Looter", me, ZoneType.Hand);
        LlmSpikeGui.PlayerControllerLLM.PlayOptions po = LlmSpikeGui.PlayerControllerLLM.enumeratePlayOptions(me, true, true);
        Assert.assertTrue(named(po.unpayable, "Merfolk Looter"), "not counted as unpayable by test");
        Assert.assertFalse(named(po.mightPay, "Merfolk Looter"), "no source makes blue");
        LlmSpikeGui.PlayerControllerLLM ctrl = seat(g, new GoldenChecksTest.Script("CHOICE: 99"));
        Assert.assertFalse(named(modelMenu(ctrl, me), "Merfolk Looter"));
        Assert.assertNotEquals(LlmSpikeGui.PlayerControllerLLM.castTag(me, looter, LlmSpikeGui.PlayerControllerLLM.untappedManaTally(me)),
                LlmSpikeGui.PlayerControllerLLM.UNTESTED_PAY_TAG);
    }

    /** Full-play #2 (offer), colour: a source of any colour (City of Brass) puts the blue card within the bound; a
     *  hybrid symbol ({R/W}, Boros Recruit) is within it when either half has a source, and not when neither has. */
    @Test
    public void anyColourSourcesAndHybridHalvesAreWithinTheColourBound() {
        Assert.assertTrue(bound(new String[] {"Mountain", "City of Brass"}, "Merfolk Looter"), "any colour");
        Assert.assertFalse(bound(new String[] {"Mountain", "Mountain"}, "Merfolk Looter"), "no blue");
        Assert.assertTrue(bound(new String[] {"Mountain"}, "Boros Recruit"), "R half");
        Assert.assertFalse(bound(new String[] {"Island"}, "Boros Recruit"), "neither half");
    }

    private static boolean bound(String[] lands, String inHand) {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        for (String l : lands) card(l, me, ZoneType.Battlefield);
        Card c = card(inHand, me, ZoneType.Hand);
        forge.game.spellability.SpellAbility sa = c.getFirstSpellAbility();
        sa.setActivatingPlayer(me);
        return LlmSpikeGui.PlayerControllerLLM.withinManaBound(sa, me);
    }

    /** Full-play #2 (offer): the random arm picks uniformly among its options, so an untested play is never on its
     *  menu (the canary pins); the model seat's is. */
    @Test
    public void theRandomArmNeverSeesAnUntestedPlay() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        card("Forest", me, ZoneType.Battlefield);
        card("Forest", me, ZoneType.Battlefield);
        Card bears = card("Grizzly Bears", me, ZoneType.Hand);
        LlmSpikeGui.PlayerControllerLLM.TEST_UNPAYABLE = sa -> sa.getHostCard() == bears;
        try {
            LineFindingProbeTest.Recorder r = new LineFindingProbeTest.Recorder("CHOICE: 1");
            LlmSpikeGui.PlayerControllerLLM rnd = new LlmSpikeGui.PlayerControllerLLM(g, me,
                    new LobbyPlayerAi("Seat", null), "Seat", "", r, r, "random");
            Assert.assertFalse(named(modelMenu(rnd, me), "Grizzly Bears"), "on the random arm's menu");
            Assert.assertTrue(named(modelMenu(seat(g, new GoldenChecksTest.Script("CHOICE: 99")), me), "Grizzly Bears"));
        } finally {
            LlmSpikeGui.PlayerControllerLLM.TEST_UNPAYABLE = null;
        }
    }

    /** Full-play #2 (offer): a try whose real payment fails leaves the game as it was (Plains, an Exotic Orchard
     *  with no opposing land to copy, and a floating {W} cannot pay {1}{U}; the colour bound cannot classify the
     *  Orchard, so it counts it as any colour): lands untapped, the card in hand, the pool unchanged, and the play stays offered, labelled. */
    @Test
    public void aFailedTryLeavesTheGameAsItWas() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card p1 = card("Plains", me, ZoneType.Battlefield), p2 = card("Exotic Orchard", me, ZoneType.Battlefield);
        Card looter = card("Merfolk Looter", me, ZoneType.Hand);
        me.getManaPool().addManaNoEvent(new forge.game.mana.Mana(forge.card.MagicColor.WHITE, p1, null, me));
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 99")
                .on("You have priority", p -> p.contains("failed a moment ago") ? "CHOICE: 99"
                        : GoldenChecksTest.choiceWith("Merfolk Looter").apply(p));
        LlmSpikeGui.PlayerControllerLLM ctrl = seat(g, model);
        List<forge.game.spellability.SpellAbility> r = ctrl.chooseSpellAbilityToPlay();
        Assert.assertNotNull(r, "passed");
        Assert.assertEquals(r.get(0).getHostCard(), looter);
        Assert.assertFalse(ctrl.playChosenSpellAbility(r.get(0)) && looter.isInZone(ZoneType.Stack), "paid");
        ctrl.chooseSpellAbilityToPlay();
        Assert.assertTrue(looter.isInZone(ZoneType.Hand), "left hand: " + looter.getZone());
        Assert.assertFalse(p1.isTapped() || p2.isTapped(), "a land stayed tapped");
        Assert.assertEquals(me.getManaPool().totalMana(), 1, "floating mana changed");
        Assert.assertTrue(model.prompts.stream().anyMatch(p -> decision(p).contains("failed a moment ago")), "not re-offered");
    }
}
