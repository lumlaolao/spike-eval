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
    public void faithful() { PlayerControllerLLM.TEST_PROFILE_OVERRIDE = ContextProfile.V4_FAITHFUL; }

    @AfterMethod(alwaysRun = true)
    public void legacy() { PlayerControllerLLM.TEST_PROFILE_OVERRIDE = null; }

    private static PlayerControllerLLM seat(Game g, LineFindingProbeTest.Recorder model) {
        Player me = g.getPlayers().get(0);
        PlayerControllerLLM ctrl = new PlayerControllerLLM(g, me,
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
        PlayerControllerLLM ctrl = seat(g, model);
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
        java.util.Map<Card, forge.card.mana.ManaCostShard> got = PlayerControllerLLM.assignConvoke(opts, Arrays.asList(0, 1), shards, true);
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
        PlayerControllerLLM ctrl = seat(g, model);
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
        PlayerControllerLLM ctrl = seat(g, model);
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
        PlayerControllerLLM ctrl = seat(g, model);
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
        PlayerControllerLLM ctrl = seat(g, model);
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
        PlayerControllerLLM.PlayOptions po = PlayerControllerLLM.enumeratePlayOptions(me, true, true);
        Assert.assertTrue(po.spells.stream().noneMatch(sa -> sa.getHostCard().getName().equals("Serra Angel")), "on the menu");
        Assert.assertTrue(po.unpayable.stream().anyMatch(sa -> sa.getHostCard().getName().equals("Serra Angel")), "not seen");
        int before = LlmSpikeGui.menuUnpayable("Seat");
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 99");
        PlayerControllerLLM ctrl = seat(g, model);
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
        Assert.assertEquals(PlayerControllerLLM.spendsBeforePayment(down.getFirstSpellAbility()), "assist");
        Card bears = card("Grizzly Bears", g.getPlayers().get(0), ZoneType.Hand);
        Assert.assertNull(PlayerControllerLLM.spendsBeforePayment(bears.getFirstSpellAbility()));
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
        PlayerControllerLLM.TEST_UNPAYABLE = sa -> sa.getHostCard() == cruise;
        try {
            int before = LlmSpikeGui.menuUnpayable("Seat");
            GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 99");
            PlayerControllerLLM ctrl = seat(g, model);
            PlayerControllerLLM.PlayOptions po = PlayerControllerLLM.enumeratePlayOptions(me, true, true);
            Assert.assertTrue(named(po.unpayable, "Treasure Cruise"), "the seam did not apply");
            Assert.assertFalse(named(po.mightPay, "Treasure Cruise"), "offered untested");
            Assert.assertFalse(named(modelMenu(ctrl, me), "Treasure Cruise"));
            Assert.assertNotEquals(PlayerControllerLLM.castTag(me, cruise, PlayerControllerLLM.untappedManaTally(me)),
                    PlayerControllerLLM.UNTESTED_PAY_TAG);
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
            PlayerControllerLLM.TEST_UNPAYABLE = null;
        }
    }

    /** Sweep fz2/fz3/fz4: Animist's Might, Felling Blow and Stolen Uniform were offered with no legal target for
     *  their sub-ability's second target ("target creature ... you don't control"): paid, refused by the stack
     *  ("failed to target"), undone and offered again, up to 1,470 times a game. Every part that must have a target
     *  is checked; with an opposing creature the play is offered and goes on the stack. */
    @Test
    public void aSpellWhoseSecondTargetHasNoLegalChoiceIsNotOffered() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        for (int i = 0; i < 3; i++) card("Forest", me, ZoneType.Battlefield);
        card("Grizzly Bears", me, ZoneType.Battlefield);
        card("Animist's Might", me, ZoneType.Hand);
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 1")
                .on("You have priority", GoldenChecksTest.choice("CAST Animist's Might"));
        PlayerControllerLLM ctrl = seat(g, model);
        Assert.assertFalse(named(modelMenu(ctrl, me), "Animist's Might"), "offered with no creature to damage");
        card("Serra Angel", rival, ZoneType.Battlefield);
        Assert.assertTrue(named(modelMenu(ctrl, me), "Animist's Might"), "hidden with a legal second target");
        List<forge.game.spellability.SpellAbility> r = ctrl.chooseSpellAbilityToPlay();
        Assert.assertNotNull(r, "not cast");
        ctrl.playChosenSpellAbility(r.get(0));
        Assert.assertEquals(g.getStack().size(), 1, "not on the stack");
    }

    /** Puzzle rules-RP_475: Wildfire Howl's "any target" counts 1 only once the gift is promised (TargetMin$ X,
     *  X = Count$PromisedGift.1.0, read from the card's cast spell, which the engine sets as the card moves to the
     *  stack). The pre-cost target check read it with no cast spell set (X = 0, at most 0 targets), so the cast
     *  whose gift was promised and whose target (the opponent, a player) was chosen was dropped as untargeted. With
     *  no creature anywhere it is offered, cast with the gift and deals the opponent 1. */
    @Test
    public void aGiftedSpellWhoseOnlyTargetIsAPlayerIsCast() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        for (int i = 0; i < 3; i++) card("Mountain", me, ZoneType.Battlefield);
        card("Mountain", rival, ZoneType.Library);
        card("Wildfire Howl", me, ZoneType.Hand);
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 1")
                .on("You have priority", GoldenChecksTest.choice("CAST Wildfire Howl"))
                .on("optional additional costs", p -> "PICKS: 1")
                .on("Choose the TARGET", GoldenChecksTest.choiceWith("Rival"));
        PlayerControllerLLM ctrl = seat(g, model);
        Assert.assertTrue(named(modelMenu(ctrl, me), "Wildfire Howl"), "hidden with the opponent to target");
        List<forge.game.spellability.SpellAbility> r = ctrl.chooseSpellAbilityToPlay();
        Assert.assertNotNull(r, "not cast: the gifted cast with a player target was dropped");
        ctrl.playChosenSpellAbility(r.get(0));
        Assert.assertEquals(g.getStack().size(), 1, "not on the stack");
        GoldenChecksTest.resolveAll(g);
        Assert.assertEquals(rival.getLife(), 20 - 1, "the gift's 1 damage to the opponent");
    }

    /** Sweep fz2 g-fz00: Plow Through's fight mode ("target creature you control fights target creature an opponent
     *  controls") was chosen with no opposing creature; its second target had none and the stack refused the paid
     *  spell. A mode one of whose required targets has no legal choice cannot be chosen (CR 700.2a): with no mode
     *  possible the spell is not offered, and with a Vehicle to destroy only that mode is offered. */
    @Test
    public void aModeWhoseSecondTargetHasNoLegalChoiceIsNotOffered() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        card("Forest", me, ZoneType.Battlefield);
        card("Grizzly Bears", me, ZoneType.Battlefield);
        card("Plow Through", me, ZoneType.Hand);
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 1")
                .on("You have priority", GoldenChecksTest.choice("CAST Plow Through"));
        PlayerControllerLLM ctrl = seat(g, model);
        Assert.assertFalse(named(modelMenu(ctrl, me), "Plow Through"), "offered with no mode possible");
        Card copter = card("Smuggler's Copter", rival, ZoneType.Battlefield);
        Assert.assertTrue(named(modelMenu(ctrl, me), "Plow Through"), "hidden with a Vehicle to destroy");
        List<forge.game.spellability.SpellAbility> r = ctrl.chooseSpellAbilityToPlay();
        Assert.assertNotNull(r, "not cast");
        ctrl.playChosenSpellAbility(r.get(0));
        Assert.assertEquals(g.getStack().size(), 1, "not on the stack");
        Assert.assertTrue(g.getStack().peekAbility().getSubAbility().getTargets().contains(copter),
                "" + g.getStack().peekAbility().getSubAbility());
    }

    /** Review of d70ba909: the menu's target check ran before X is announced, so a target that depends on X was read
     *  at X = 0 and the cast was hidden. Entrancing Melody ("gain control of target creature with mana value X") with
     *  one opposing creature of mana value 3 was never offered; it is, and cast at X=3 it takes the creature. */
    @Test
    public void aTargetThatDependsOnXDoesNotHideTheCastBeforeXIsChosen() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        for (int i = 0; i < 5; i++) card("Island", me, ZoneType.Battlefield);
        card("Entrancing Melody", me, ZoneType.Hand);
        Card giant = card("Gray Ogre", rival, ZoneType.Battlefield);
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 1")
                .on("You have priority", GoldenChecksTest.choice("CAST Entrancing Melody"))
                .on("Choose X", p -> p.contains("Every integer") ? "NUMBER: 3" : "CHOICE: " + GoldenChecksTest.opt(p, "3"))
                .on("Choose the TARGET", GoldenChecksTest.choiceWith("Gray Ogre"));
        PlayerControllerLLM ctrl = seat(g, model);
        Assert.assertTrue(named(modelMenu(ctrl, me), "Entrancing Melody"), "hidden with a creature of mana value 3");
        GoldenChecksTest.playAndResolve(ctrl, g, "Entrancing Melody, X=3");
        Assert.assertEquals(giant.getController(), me, "control not gained");
    }

    /** Re-review of f48aa9c2: X announced for a play that is then dropped before the engine has it (X=0 leaves
     *  Entrancing Melody no target) must not stay set, or the next menu reads the stale X, finds no target and hides
     *  the cast although X=3 has one. Nothing is paid by the drop; the re-ask offers Melody; X=3 takes the Ogre. */
    @Test
    public void aDroppedCastForgetsItsXSoTheNextMenuStillOffersIt() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        for (int i = 0; i < 5; i++) card("Island", me, ZoneType.Battlefield);
        Card melody = card("Entrancing Melody", me, ZoneType.Hand);
        Card giant = card("Gray Ogre", rival, ZoneType.Battlefield);
        int[] asks = {0, 0};
        List<String> seen = new java.util.ArrayList<>();
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 1")
                .on("You have priority", p -> {
                    if (asks[0]++ == 1) {
                        long untapped = me.getCardsIn(ZoneType.Battlefield).stream().filter(c -> !c.isTapped()).count();
                        seen.add("untapped=" + untapped + " inHand=" + melody.isInZone(ZoneType.Hand));
                        String d = p.substring(Math.max(0, p.lastIndexOf("DECISION:")));
                        seen.add("offered=" + d.contains("CAST Entrancing Melody"));
                        if (!d.contains("CAST Entrancing Melody")) return "CHOICE: 1";
                    }
                    return "CHOICE: " + GoldenChecksTest.opt(p, "CAST Entrancing Melody");
                })
                .on("Choose X", p -> {
                    String x = asks[1]++ == 0 ? "0" : "3";
                    return p.contains("Every integer") ? "NUMBER: " + x : "CHOICE: " + GoldenChecksTest.opt(p, x);
                })
                .on("Choose the TARGET", GoldenChecksTest.choiceWith("Gray Ogre"));
        PlayerControllerLLM ctrl = seat(g, model);
        Assert.assertTrue(named(modelMenu(ctrl, me), "Entrancing Melody"), "hidden with a creature of mana value 3");
        List<forge.game.spellability.SpellAbility> r = ctrl.chooseSpellAbilityToPlay();
        Assert.assertEquals(seen, List.of("untapped=5 inHand=true", "offered=true"), "after the dropped X=0 cast");
        Assert.assertEquals(asks[1], 2, "X asked " + asks[1] + " times: the X=0 play was not dropped and re-asked");
        Assert.assertNotNull(r, "Melody at X=3 not cast");
        GoldenChecksTest.playMade(ctrl, r.get(0), "Entrancing Melody, X=3");
        GoldenChecksTest.resolveAll(g);
        Assert.assertEquals(giant.getController(), me, "control not gained");
    }

    /** Early-read audit item 2: the gift version of a cast was judged with no gift promised (the engine reads
     *  Count$PromisedGift from the card's cast spell, set only on the way to the stack). Into the Flood Maw with the
     *  opponent controlling only an artifact: plain, it needs a creature (X = PromisedGift.0.1); gifted, a nonland
     *  permanent. The gifted cast is offered and, the gift promised and the artifact chosen, returns it to hand. */
    @Test
    public void aCastLegalOnlyWithTheGiftIsOfferedAndMade() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        card("Island", me, ZoneType.Battlefield);
        card("Island", rival, ZoneType.Library);
        card("Into the Flood Maw", me, ZoneType.Hand);
        Card ring = card("Sol Ring", rival, ZoneType.Battlefield);
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 1")
                .on("You have priority", GoldenChecksTest.choice("CAST Into the Flood Maw"))
                .on("optional additional costs", p -> "PICKS: 1")
                .on("Choose the TARGET", GoldenChecksTest.choiceWith("Sol Ring"));
        PlayerControllerLLM ctrl = seat(g, model);
        Assert.assertTrue(named(modelMenu(ctrl, me), "Into the Flood Maw"), "hidden: legal with the gift promised");
        GoldenChecksTest.playAndResolve(ctrl, g, "Into the Flood Maw with the gift");
        Assert.assertTrue(ring.isInZone(ZoneType.Hand), "the artifact was not returned: " + ring.getZone());
    }

    /** The same spell when its plain cast is legal too (a creature and an artifact): the gift stays the seat's
     *  choice, asked after the pick, and promised it lets the seat return the artifact. */
    @Test
    public void theGiftIsStillAskedWhenThePlainCastIsLegal() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        card("Island", me, ZoneType.Battlefield);
        card("Island", rival, ZoneType.Library);
        card("Into the Flood Maw", me, ZoneType.Hand);
        card("Grizzly Bears", rival, ZoneType.Battlefield);
        Card ring = card("Sol Ring", rival, ZoneType.Battlefield);
        int[] gift = {0};
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 1")
                .on("You have priority", GoldenChecksTest.choice("CAST Into the Flood Maw"))
                .on("optional additional costs", p -> { gift[0]++; return "PICKS: 1"; })
                .on("Choose the TARGET", GoldenChecksTest.choiceWith("Sol Ring"));
        PlayerControllerLLM ctrl = seat(g, model);
        GoldenChecksTest.playAndResolve(ctrl, g, "Into the Flood Maw");
        Assert.assertEquals(gift[0], 1, "the gift was not asked");
        Assert.assertTrue(ring.isInZone(ZoneType.Hand), "the artifact was not returned: " + ring.getZone());
    }

    /** Review of item 2 (pin): the engine's StaticAbilityCantBeCast sets the card's cast spell and never resets
     *  it, so a prompt's hand tags or a menu a tool call builds, run on the card being cast (still in hand) during
     *  a target ask, could leave a later part's Count$PromisedGift read from another copy. They do not: canPlay()
     *  leaves that check to checkRestrictions, which the menu (playable) asks on an LKI copy. Each target ask here
     *  runs both. Into the Flood Maw with two creatures and an artifact: plain, the creature part alone is asked;
     *  gifted, the nonland-permanent part alone, and the cast spell is not moved. */
    @Test
    public void eachGiftPartIsCountedAsCastAfterAPromptIsBuilt() {
        for (boolean gifted : new boolean[] {false, true}) {
            Game g = bareGame(PhaseType.MAIN1);
            Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
            card("Island", me, ZoneType.Battlefield);
            card("Island", rival, ZoneType.Library);
            Card maw = card("Into the Flood Maw", me, ZoneType.Hand);
            Card bears = card("Grizzly Bears", rival, ZoneType.Battlefield);
            card("Gray Ogre", rival, ZoneType.Battlefield);
            Card ring = card("Sol Ring", rival, ZoneType.Battlefield);
            List<String> asks = new java.util.ArrayList<>(), moved = new java.util.ArrayList<>();
            GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 1")
                    .on("You have priority", GoldenChecksTest.choice("CAST Into the Flood Maw"))
                    .on("optional additional costs", p -> gifted ? "PICKS: 1" : "PICKS: none")
                    .on("Choose the TARGET", p -> {
                        asks.add(decision(p));
                        Object before = maw.getCastSA();
                        PlayerControllerLLM.castTag(me, maw, PlayerControllerLLM.untappedManaTally(me));
                        PlayerControllerLLM.enumeratePlayOptions(me, true, true);
                        if (maw.getCastSA() != before) moved.add(String.valueOf(maw.getCastSA()));
                        return GoldenChecksTest.choiceWith(gifted ? "Sol Ring" : "Grizzly Bears").apply(p);
                    });
            PlayerControllerLLM ctrl = seat(g, model);
            GoldenChecksTest.playAndResolve(ctrl, g, "Into the Flood Maw" + (gifted ? " with the gift" : ""));
            String what = (gifted ? "gifted" : "plain") + ": ";
            Assert.assertEquals(asks.size(), 1, what + "target asks: " + asks);
            Assert.assertEquals(moved, List.of(), what + "the tags or a menu moved the cast spell");
            Assert.assertEquals(ring.isInZone(ZoneType.Hand), gifted, what + "Sol Ring in " + ring.getZone());
            Assert.assertEquals(bears.isInZone(ZoneType.Hand), !gifted, what + "Bears in " + bears.getZone());
        }
    }

    /** Early-read audit item 4: the target ask read its count with no cast spell set. Wear Down with the gift
     *  promised destroys two artifacts (X = PromisedGift.2.1): two targets are asked and both are destroyed. */
    @Test
    public void aGiftedCastAsksForTheTargetsTheGiftAdds() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        for (int i = 0; i < 2; i++) card("Forest", me, ZoneType.Battlefield);
        card("Forest", rival, ZoneType.Library);
        card("Wear Down", me, ZoneType.Hand);
        Card ring = card("Sol Ring", rival, ZoneType.Battlefield);
        Card stone = card("Mind Stone", rival, ZoneType.Battlefield);
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 1")
                .on("You have priority", GoldenChecksTest.choice("CAST Wear Down"))
                .on("optional additional costs", p -> "PICKS: 1")
                .on("Choose TARGETS", p -> "PICKS: 1, 2");
        PlayerControllerLLM ctrl = seat(g, model);
        GoldenChecksTest.playAndResolve(ctrl, g, "Wear Down with the gift");
        Assert.assertTrue(ring.isInZone(ZoneType.Graveyard) && stone.isInZone(ZoneType.Graveyard),
                "not both destroyed: " + ring.getZone() + ", " + stone.getZone());
    }

    /** The same read on a single target: gifted Wildfire Howl's "any target" is required (min 1 once the gift is
     *  promised), so its target ask has no "No target" row. */
    @Test
    public void aTargetTheGiftMakesRequiredHasNoNoTargetRow() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        for (int i = 0; i < 3; i++) card("Mountain", me, ZoneType.Battlefield);
        card("Mountain", rival, ZoneType.Library);
        card("Wildfire Howl", me, ZoneType.Hand);
        List<String> asks = new java.util.ArrayList<>();
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 1")
                .on("You have priority", GoldenChecksTest.choice("CAST Wildfire Howl"))
                .on("optional additional costs", p -> "PICKS: 1")
                .on("Choose the TARGET", p -> { asks.add(decision(p)); return GoldenChecksTest.choiceWith("Rival").apply(p); });
        PlayerControllerLLM ctrl = seat(g, model);
        GoldenChecksTest.playAndResolve(ctrl, g, "Wildfire Howl with the gift");
        Assert.assertEquals(asks.size(), 1, "target asks: " + asks);
        Assert.assertFalse(asks.get(0).contains("No target"), "a No target row on a required target: " + asks.get(0));
        Assert.assertEquals(rival.getLife(), 20 - 1, "the gift's 1 damage to the opponent");
    }

    /** Early-read audit item 5: an X left on the spell after a successful cast must not hide a recast. Entrancing
     *  Melody cast at X=2 takes a mana-value-2 creature; returned to hand with only a mana-value-3 creature to take,
     *  it is offered again and, cast at X=3, takes that one. */
    @Test
    public void aSpellCastAtXIsOfferedAgainAtAnotherX() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        for (int i = 0; i < 5; i++) card("Island", me, ZoneType.Battlefield);
        Card melody = card("Entrancing Melody", me, ZoneType.Hand);
        Card bears = card("Grizzly Bears", rival, ZoneType.Battlefield);
        String[] x = {"2"}, want = {"Grizzly Bears"};
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 1")
                .on("You have priority", GoldenChecksTest.choice("CAST Entrancing Melody"))
                .on("Choose X", p -> p.contains("Every integer") ? "NUMBER: " + x[0] : "CHOICE: " + GoldenChecksTest.opt(p, x[0]))
                .on("Choose the TARGET", p -> GoldenChecksTest.choiceWith(want[0]).apply(p));
        PlayerControllerLLM ctrl = seat(g, model);
        GoldenChecksTest.playAndResolve(ctrl, g, "Entrancing Melody, X=2");
        Assert.assertEquals(bears.getController(), me, "control of the Bears not gained");
        g.getAction().moveToGraveyard(bears, null);
        Card back = g.getAction().moveToHand(g.getCardState(melody), null);
        for (Card c : me.getCardsIn(ZoneType.Battlefield)) c.setTapped(false);
        Card ogre = card("Gray Ogre", rival, ZoneType.Battlefield);
        x[0] = "3"; want[0] = "Gray Ogre";
        Assert.assertTrue(back.isInZone(ZoneType.Hand), "Melody not back in hand");
        Assert.assertTrue(named(modelMenu(ctrl, me), "Entrancing Melody"), "the recast is hidden");
        GoldenChecksTest.playAndResolve(ctrl, g, "Entrancing Melody, X=3");
        Assert.assertEquals(ogre.getController(), me, "control of the Ogre not gained");
    }

    /** Review of f48aa9c2: an X play is priced at the least X that has a target, on the tested menu (offerCheck)
     *  and on the untested list's bound (withinManaBound) alike. Entrancing Melody with four Islands and only a
     *  mana-value-3 creature to take costs {3}{U}{U}: neither offered nor on the untested list; with five, offered. */
    @Test
    public void anXPlayIsPricedAtTheLeastXThatHasATarget() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        for (int i = 0; i < 4; i++) card("Island", me, ZoneType.Battlefield);
        card("Entrancing Melody", me, ZoneType.Hand);
        card("Gray Ogre", rival, ZoneType.Battlefield);
        PlayerControllerLLM ctrl = seat(g, new GoldenChecksTest.Script("CHOICE: 1"));
        Assert.assertFalse(named(PlayerControllerLLM.enumeratePlayOptions(me, true, true).spells, "Entrancing Melody"),
                "a tested offer with four Islands (priced at X=0)");
        Assert.assertFalse(named(modelMenu(ctrl, me), "Entrancing Melody"), "on the untested list with four Islands");
        card("Island", me, ZoneType.Battlefield);
        Assert.assertTrue(named(PlayerControllerLLM.enumeratePlayOptions(me, true, true).spells, "Entrancing Melody"),
                "not a tested offer with five Islands");
    }

    /** The same for a mode: Confront the Past's "return target planeswalker card with mana value X or less from your
     *  graveyard" with six lands and a five-mana planeswalker card there (no opposing planeswalker for the other
     *  mode) was hidden; with no planeswalker anywhere it is not offered at any X. */
    @Test
    public void aModeWhoseTargetDependsOnXIsCountedAtSomeX() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        for (int i = 0; i < 6; i++) card("Swamp", me, ZoneType.Battlefield);
        card("Confront the Past", me, ZoneType.Hand);
        PlayerControllerLLM ctrl = seat(g, new GoldenChecksTest.Script("CHOICE: 1"));
        Assert.assertFalse(named(modelMenu(ctrl, me), "Confront the Past"), "offered with no planeswalker anywhere");
        card("Gideon Jura", me, ZoneType.Graveyard);
        Assert.assertTrue(named(modelMenu(ctrl, me), "Confront the Past"), "hidden with a planeswalker card to return");
    }

    /** Early-read audit item 1: pricing Elder Deep-Fiend's emerge on the menu has the engine pick the creature to
     *  sacrifice and mark it used to pay; a mark left behind refuses the creature's own abilities on later menus.
     *  Prodigal Sorcerer's ping stays on two successive menus and the Sorcerer is not left marked. */
    @Test
    public void pricingAnEmergeLeavesTheCreatureItWouldSacrificeUsable() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        for (int i = 0; i < 7; i++) card("Island", me, ZoneType.Battlefield);
        Card sorcerer = card("Prodigal Sorcerer", me, ZoneType.Battlefield);
        sorcerer.setSickness(false);
        card("Elder Deep-Fiend", me, ZoneType.Hand);
        PlayerControllerLLM ctrl = seat(g, new GoldenChecksTest.Script("CHOICE: 1"));
        for (int window = 1; window <= 2; window++) {
            List<forge.game.spellability.SpellAbility> m = modelMenu(ctrl, me);
            Assert.assertTrue(named(m, "Elder Deep-Fiend"), "the emerge was not priced on menu " + window);
            Assert.assertTrue(named(m, "Prodigal Sorcerer"), "the Sorcerer's ping is missing on menu " + window);
            Assert.assertFalse(sorcerer.isUsedToPay(), "the Sorcerer is left marked used to pay after menu " + window);
        }
        GoldenChecksTest.Script pass = new GoldenChecksTest.Script("CHOICE: 1")
                .on("You have priority", GoldenChecksTest.choiceWith("PASS"));
        Assert.assertNull(seat(g, pass).chooseSpellAbilityToPlay(), "did not pass");
        Assert.assertFalse(sorcerer.isUsedToPay(), "the Sorcerer is left marked used to pay after the priority ask");
    }

    /** The same with too little mana for the emerge (three Islands, {4} after the Sorcerer): the mana bound prices
     *  the cast without the engine's test payment, which is what clears the mark. */
    @Test
    public void pricingAnUnpayableEmergeLeavesTheCreatureUsable() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        for (int i = 0; i < 3; i++) card("Island", me, ZoneType.Battlefield);
        Card sorcerer = card("Prodigal Sorcerer", me, ZoneType.Battlefield);
        sorcerer.setSickness(false);
        card("Elder Deep-Fiend", me, ZoneType.Hand);
        PlayerControllerLLM ctrl = seat(g, new GoldenChecksTest.Script("CHOICE: 1"));
        for (int window = 1; window <= 2; window++) {
            List<forge.game.spellability.SpellAbility> m = modelMenu(ctrl, me);
            Assert.assertFalse(named(m, "Elder Deep-Fiend"), "the emerge was offered with {3} for {4}");
            Assert.assertTrue(named(m, "Prodigal Sorcerer"), "the Sorcerer's ping is missing on menu " + window);
            Assert.assertFalse(sorcerer.isUsedToPay(), "the Sorcerer is left marked used to pay after menu " + window);
        }
    }

    /** The same for an offering: Patron of the Nezumi priced with a Rat on the battlefield leaves the Rat unmarked. */
    @Test
    public void pricingAnOfferingLeavesTheCreatureItWouldSacrificeUnmarked() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        for (int i = 0; i < 5; i++) card("Swamp", me, ZoneType.Battlefield);
        Card rat = card("Nezumi Cutthroat", me, ZoneType.Battlefield);
        card("Patron of the Nezumi", me, ZoneType.Hand);
        PlayerControllerLLM ctrl = seat(g, new GoldenChecksTest.Script("CHOICE: 1"));
        for (int window = 1; window <= 2; window++) {
            Assert.assertTrue(named(modelMenu(ctrl, me), "Patron of the Nezumi"), "the offering was not priced");
            Assert.assertFalse(rat.isUsedToPay(), "the Rat is left marked used to pay after menu " + window);
        }
    }

    /** Review of item 1: a mark another payment in flight set (here by hand) is left as it was when pricing an
     *  emerge picks the marked creature; restoring only the record's own creature cleared it. */
    @Test
    public void pricingAnEmergeKeepsAMarkSetBeforeIt() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        for (int i = 0; i < 7; i++) card("Island", me, ZoneType.Battlefield);
        Card sorcerer = card("Prodigal Sorcerer", me, ZoneType.Battlefield);
        sorcerer.setUsedToPay(true);
        card("Elder Deep-Fiend", me, ZoneType.Hand);
        PlayerControllerLLM ctrl = seat(g, new GoldenChecksTest.Script("CHOICE: 1"));
        modelMenu(ctrl, me);
        Assert.assertTrue(sorcerer.isUsedToPay(), "a mark set before pricing was cleared by it");
        sorcerer.setUsedToPay(false);
    }

    /** Review of item 3: a reducer on another card that reads the target but does not apply to this spell (the
     *  opponent's Fervent Champion: equip abilities that target it) must not aim the price at it. Champion listed
     *  before the tapped Angel: Ajani's Response is still within the bound and offered. */
    @Test
    public void aReducerThatDoesNotApplyDoesNotAimThePrice() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        card("Plains", me, ZoneType.Battlefield);
        card("Plains", me, ZoneType.Battlefield);
        card("Fervent Champion", rival, ZoneType.Battlefield);
        card("Serra Angel", rival, ZoneType.Battlefield).setTapped(true);
        card("Ajani's Response", me, ZoneType.Hand);
        PlayerControllerLLM ctrl = seat(g, new GoldenChecksTest.Script("CHOICE: 1"));
        PlayerControllerLLM.PlayOptions po = PlayerControllerLLM.enumeratePlayOptions(me, true, true);
        Assert.assertTrue(named(po.mightPay, "Ajani's Response"), "not within the mana bound at the tapped target");
        Assert.assertTrue(named(modelMenu(ctrl, me), "Ajani's Response"), "hidden: {1}{W} with a tapped target");
    }

    /** Early-read audit item 3: Ajani's Response ({4}{W}) costs {3} less if it targets a tapped creature. With two
     *  Plains and a tapped opposing creature it is offered, and cast at that creature it is paid and destroys it.
     *  Its only legal target pays, so it is castable, not untested (review of 810c8569, item 1: a cost static that
     *  reads the target is priced at every legal target). */
    @Test
    public void aCostReductionFromTheTargetIsCountedOnTheMenu() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        card("Plains", me, ZoneType.Battlefield);
        card("Plains", me, ZoneType.Battlefield);
        Card angel = card("Serra Angel", rival, ZoneType.Battlefield);
        angel.setTapped(true);
        card("Ajani's Response", me, ZoneType.Hand);
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 1")
                .on("You have priority", GoldenChecksTest.choiceWith("Ajani's Response"))
                .on("Choose the TARGET", GoldenChecksTest.choiceWith("Serra Angel"));
        PlayerControllerLLM ctrl = seat(g, model);
        PlayerControllerLLM.PlayOptions po = PlayerControllerLLM.enumeratePlayOptions(me, true, true);
        Assert.assertTrue(named(po.spells, "Ajani's Response"), "not castable at its only target, the tapped Angel");
        Assert.assertTrue(named(modelMenu(ctrl, me), "Ajani's Response"), "hidden: {1}{W} with a tapped target");
        GoldenChecksTest.playAndResolve(ctrl, g, "Ajani's Response at the tapped Angel");
        Assert.assertTrue(angel.isInZone(ZoneType.Graveyard), "not destroyed: " + angel.getZone());
        Assert.assertTrue(me.getCardsIn(ZoneType.Battlefield).stream().allMatch(Card::isTapped), "not paid with both");
    }

    /** The same board with an untapped creature too: aimed at it the spell costs {4}{W}, which two Plains cannot
     *  pay, so the play is dropped with the card in hand and nothing spent. */
    @Test
    public void aTargetWithoutTheReductionDropsThePlayCleanly() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        card("Plains", me, ZoneType.Battlefield);
        card("Plains", me, ZoneType.Battlefield);
        card("Serra Angel", rival, ZoneType.Battlefield).setTapped(true);
        Card bears = card("Grizzly Bears", rival, ZoneType.Battlefield);
        Card response = card("Ajani's Response", me, ZoneType.Hand);
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 1")
                .on("You have priority", GoldenChecksTest.choiceWith("Ajani's Response"))
                .on("Choose the TARGET", GoldenChecksTest.choiceWith("Grizzly Bears"));
        PlayerControllerLLM ctrl = seat(g, model);
        List<forge.game.spellability.SpellAbility> r = ctrl.chooseSpellAbilityToPlay();
        if (r != null) ctrl.playChosenSpellAbility(r.get(0));
        Assert.assertTrue(response.isInZone(ZoneType.Hand), "not dropped: " + response.getZone());
        Assert.assertTrue(bears.isInZone(ZoneType.Battlefield), "the Bears died: " + bears.getZone());
        Assert.assertTrue(me.getCardsIn(ZoneType.Battlefield).stream().noneMatch(Card::isTapped), "a Plains was spent");
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0);
    }

    /** The same spell with only an untapped opposing creature and two Plains cannot be paid: not a tested offer. */
    @Test
    public void aCostReductionNoTargetGivesIsNotATestedOffer() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        card("Plains", me, ZoneType.Battlefield);
        card("Plains", me, ZoneType.Battlefield);
        card("Serra Angel", rival, ZoneType.Battlefield);
        card("Ajani's Response", me, ZoneType.Hand);
        Assert.assertFalse(named(PlayerControllerLLM.enumeratePlayOptions(me, true, true).spells, "Ajani's Response"),
                "a tested offer with no tapped creature to target");
    }

    /** Strive: Ajani's Presence ({W}, {2}{W} more for each target beyond the first) with a Plains and Llanowar
     *  Elves is offered; the target ask caps at the one target the mana pays for ("pick 0 to 1"), and an answer
     *  naming two is refused, so the play is dropped with the card in hand and the Plains untapped. */
    @Test
    public void aStriveTargetAskCapsAtTheTargetsTheManaPaysFor() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card plains = card("Plains", me, ZoneType.Battlefield);
        card("Grizzly Bears", me, ZoneType.Battlefield);
        card("Llanowar Elves", me, ZoneType.Battlefield).setSickness(false);
        Card presence = card("Ajani's Presence", me, ZoneType.Hand);
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 1")
                .on("You have priority", GoldenChecksTest.choiceWith("Ajani's Presence"))
                .on("Choose TARGETS", p -> "PICKS: 1, 2");
        PlayerControllerLLM ctrl = seat(g, model);
        Assert.assertTrue(named(modelMenu(ctrl, me), "Ajani's Presence"), "hidden with mana for one target");
        List<forge.game.spellability.SpellAbility> r = ctrl.chooseSpellAbilityToPlay();
        if (r != null) ctrl.playChosenSpellAbility(r.get(0));
        String ask = model.prompts.stream().filter(p -> p.contains("Choose TARGETS")).findFirst().orElse("none");
        Assert.assertTrue(decision(ask).contains("pick 0 to 1"), decision(ask));
        Assert.assertTrue(presence.isInZone(ZoneType.Hand), "not dropped: " + presence.getZone());
        Assert.assertFalse(plains.isTapped(), "dropped with the Plains spent");
    }

    private static boolean named(java.util.Collection<forge.game.spellability.SpellAbility> l, String name) {
        return l.stream().anyMatch(sa -> sa.getHostCard().getName().equals(name));
    }

    private static List<forge.game.spellability.SpellAbility> modelMenu(PlayerControllerLLM ctrl, Player me) {
        return ctrl.menuSpells(PlayerControllerLLM.enumeratePlayOptions(me, true, true));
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
        PlayerControllerLLM.PlayOptions po = PlayerControllerLLM.enumeratePlayOptions(me, true, true);
        Assert.assertFalse(named(po.spells, "Merfolk Looter"), "the greedy test paid it: not a false negative");
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 1")
                .on("You have priority", GoldenChecksTest.choiceWith("Merfolk Looter"));
        PlayerControllerLLM ctrl = seat(g, model);
        Assert.assertTrue(named(modelMenu(ctrl, me), "Merfolk Looter"), "not offered");
        Assert.assertEquals(PlayerControllerLLM.castTag(me, looter, PlayerControllerLLM.untappedManaTally(me)),
                PlayerControllerLLM.UNTESTED_PAY_TAG);
        List<forge.game.spellability.SpellAbility> r = ctrl.chooseSpellAbilityToPlay();
        Assert.assertNotNull(r, "passed");
        ctrl.playChosenSpellAbility(r.get(0));
        String m = menu(model);
        Assert.assertTrue(m.contains("Merfolk Looter") && m.contains(PlayerControllerLLM.UNTESTED_PAY_NOTE), m);
        Assert.assertTrue(m.indexOf(PlayerControllerLLM.UNTESTED_PAY_NOTE) < m.indexOf("PASS"), m);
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
        PlayerControllerLLM.TEST_UNPAYABLE = sa -> sa.getHostCard() == bears;
        try {
            GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 1")
                    .on("You have priority", GoldenChecksTest.choiceWith("Grizzly Bears"));
            PlayerControllerLLM ctrl = seat(g, model);
            Assert.assertFalse(named(PlayerControllerLLM.enumeratePlayOptions(me, true, true).spells, "Grizzly Bears"));
            List<forge.game.spellability.SpellAbility> r = ctrl.chooseSpellAbilityToPlay();
            String m = menu(model);
            Assert.assertTrue(m.contains("Grizzly Bears") && m.contains(PlayerControllerLLM.UNTESTED_PAY_NOTE), m);
            Assert.assertNotNull(r, "passed");
            ctrl.playChosenSpellAbility(r.get(0));
            Assert.assertTrue(bears.isInZone(ZoneType.Stack), "not cast: " + bears.getZone());
        } finally {
            PlayerControllerLLM.TEST_UNPAYABLE = null;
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
        PlayerControllerLLM ctrl = seat(g, new GoldenChecksTest.Script("CHOICE: 99"));
        Assert.assertFalse(named(modelMenu(ctrl, me), "Serra Angel"));
        Assert.assertNotEquals(PlayerControllerLLM.castTag(me, angel, PlayerControllerLLM.untappedManaTally(me)),
                PlayerControllerLLM.UNTESTED_PAY_TAG);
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
        PlayerControllerLLM.PlayOptions po = PlayerControllerLLM.enumeratePlayOptions(me, true, true);
        Assert.assertTrue(named(po.unpayable, "Merfolk Looter"), "not counted as unpayable by test");
        Assert.assertFalse(named(po.mightPay, "Merfolk Looter"), "no source makes blue");
        PlayerControllerLLM ctrl = seat(g, new GoldenChecksTest.Script("CHOICE: 99"));
        Assert.assertFalse(named(modelMenu(ctrl, me), "Merfolk Looter"));
        Assert.assertNotEquals(PlayerControllerLLM.castTag(me, looter, PlayerControllerLLM.untappedManaTally(me)),
                PlayerControllerLLM.UNTESTED_PAY_TAG);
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
        return PlayerControllerLLM.withinManaBound(sa, me);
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
        PlayerControllerLLM.TEST_UNPAYABLE = sa -> sa.getHostCard() == bears;
        try {
            LineFindingProbeTest.Recorder r = new LineFindingProbeTest.Recorder("CHOICE: 1");
            PlayerControllerLLM rnd = new PlayerControllerLLM(g, me,
                    new LobbyPlayerAi("Seat", null), "Seat", "", r, r, "random");
            Assert.assertFalse(named(modelMenu(rnd, me), "Grizzly Bears"), "on the random arm's menu");
            Assert.assertTrue(named(modelMenu(seat(g, new GoldenChecksTest.Script("CHOICE: 99")), me), "Grizzly Bears"));
        } finally {
            PlayerControllerLLM.TEST_UNPAYABLE = null;
        }
    }

    /** Full-play #2 (offer): a try whose real payment fails leaves the game as it was (Plains, an Exotic Orchard
     *  with no opposing land to copy, and a floating {W} cannot pay {1}{U}; the colour bound cannot classify the
     *  Orchard, so it counts it as any colour): lands untapped, the card in hand, the pool unchanged. The failure is
     *  logged as an untested one, and the play is not offered again in the same mana state (its hand tag goes back
     *  to the plain one); once the seat floats another mana it is offered again. */
    @Test
    public void aFailedTryLeavesTheGameAsItWasAndIsNotOfferedAgainInTheSameManaState() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card p1 = card("Plains", me, ZoneType.Battlefield), p2 = card("Exotic Orchard", me, ZoneType.Battlefield);
        Card looter = card("Merfolk Looter", me, ZoneType.Hand);
        me.getManaPool().addManaNoEvent(new forge.game.mana.Mana(forge.card.MagicColor.WHITE, p1, null, me));
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 99")
                .on("You have priority", GoldenChecksTest.choiceWith("Merfolk Looter"));
        PlayerControllerLLM ctrl = seat(g, model);
        List<forge.game.spellability.SpellAbility> r = ctrl.chooseSpellAbilityToPlay();
        Assert.assertNotNull(r, "passed");
        Assert.assertEquals(r.get(0).getHostCard(), looter);
        String log = LineFindingProbeTest.logOf(() -> ctrl.playChosenSpellAbility(r.get(0)));
        Assert.assertFalse(looter.isInZone(ZoneType.Stack), "paid");
        Assert.assertTrue(log.contains("[ROUTER] play: untested play could not be paid: "), log);
        Assert.assertFalse(log.contains("FAILED to pay"), log);
        Assert.assertTrue(looter.isInZone(ZoneType.Hand), "left hand: " + looter.getZone());
        Assert.assertFalse(p1.isTapped() || p2.isTapped(), "a land stayed tapped");
        Assert.assertEquals(me.getManaPool().totalMana(), 1, "floating mana changed");
        String menuLog = LineFindingProbeTest.logOf(() -> Assert.assertFalse(named(modelMenu(ctrl, me), "Merfolk Looter"),
                "offered again in the same mana state"));
        Assert.assertTrue(menuLog.contains("untested play failed in this mana state; off the menu until the seat's mana changes"), menuLog);
        Assert.assertNotEquals(PlayerControllerLLM.castTag(me, looter, PlayerControllerLLM.untappedManaTally(me)),
                PlayerControllerLLM.UNTESTED_PAY_TAG);
        me.getManaPool().addManaNoEvent(new forge.game.mana.Mana(forge.card.MagicColor.COLORLESS, p1, null, me));
        Assert.assertTrue(named(modelMenu(ctrl, me), "Merfolk Looter"), "not offered after the pool changed");
    }

    /** Review item 1: the way back after a failed untested try is real. On the Mystic Gate board the Looter fails
     *  (the greedy payment) and is suppressed; the seat is told so in {@link PlayerControllerLLM#UNTESTED_FAILED_NOTE}
     *  and is still asked (the window is not passed as float-only), with both mana abilities on the menu. It taps the
     *  Plains for {W} (the Looter returns), feeds the Gate for {U}{U}, and the cast then succeeds. */
    @Test
    public void afterAFailedUntestedTryTheSeatMakesTheManaAndCasts() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        card("Plains", me, ZoneType.Battlefield);
        card("Mystic Gate", me, ZoneType.Battlefield);
        Card looter = card("Merfolk Looter", me, ZoneType.Hand);
        String[] steps = {"Merfolk Looter", "Plains", "{U}{U}", "Merfolk Looter"};   // "{U}{U}": the filter, not {T}: add {C}
        int[] at = {0};
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 99")
                .on("You have priority", p -> GoldenChecksTest.choiceWith(steps[Math.min(at[0]++, steps.length - 1)]).apply(p))
                .on("Choose a color", GoldenChecksTest.choice("blue"))
                // {U}{U} is one ask of two colour picks (37dab093), not two "Choose a color" asks
                .on("Choose the colors of 2 mana", GoldenChecksTest.picks("blue", "blue"));
        PlayerControllerLLM ctrl = seat(g, model);
        LlmSpikeGui.untestedHeldAsks.clear();
        List<forge.game.spellability.SpellAbility> r = ctrl.chooseSpellAbilityToPlay();
        Assert.assertNotNull(r, "passed");
        Assert.assertEquals(heldAsks(), 0, "counted an ask with nothing held back");
        String log = LineFindingProbeTest.logOf(() -> ctrl.playChosenSpellAbility(r.get(0)));
        Assert.assertTrue(looter.isInZone(ZoneType.Hand), "paid by the greedy payment");
        Assert.assertTrue(java.util.regex.Pattern.compile("untested play could not be paid: .* -> nothing was played \\(state [0-9a-f]{8}\\)")
                .matcher(log).find(), log);
        for (int step = 1; step < steps.length; step++) {
            List<forge.game.spellability.SpellAbility> next = ctrl.chooseSpellAbilityToPlay();
            String asked = decision(model.prompts.get(model.prompts.size() - 1));
            Assert.assertNotNull(next, "step " + step + " (" + steps[step] + ") passed without the way back: " + asked);
            if (step == 1) {
                String prompt = model.prompts.get(model.prompts.size() - 1);
                Assert.assertTrue(prompt.contains(PlayerControllerLLM.UNTESTED_FAILED_NOTE), prompt);
                Assert.assertFalse(prompt.contains("It stays on the menu"), prompt);
                Assert.assertFalse(offers(asked, "Merfolk Looter"), "offered again in the same mana state: " + asked);
                Assert.assertTrue(offers(asked, "Plains") && offers(asked, "Mystic Gate"), "a mana ability is missing: " + asked);
                Assert.assertEquals(heldAsks(), 1, "the ask the held play caused is not counted (untested_held_asks)");
            }
            if (step == 2) Assert.assertTrue(offers(asked, "Merfolk Looter"), "not back once {W} floats: " + asked);
            GoldenChecksTest.playMade(ctrl, next.get(0), steps[step]);
        }
        Assert.assertTrue(looter.isInZone(ZoneType.Stack), "not cast: " + looter.getZone());
        Assert.assertEquals(heldAsks(), 1, "a window with the Looter back on the menu was counted");
    }

    /** The asks a held untested play caused, over both seats ({@code untested_held_asks_a/_b}). */
    private static int heldAsks() {
        return LlmSpikeGui.untestedHeldAsks.values().stream().mapToInt(Integer::intValue).sum();
    }

    /** Review item 2: two Forests with Utopia Sprawl on one make three mana, but the engine's estimate counts two (it
     *  never counts a "whenever a land is tapped for mana" trigger). A three-mana spell the test payment misses must
     *  still be offered: the bound gives no bound when such a trigger (or a mana-added trigger, or a mana
     *  replacement) is on the battlefield. */
    @Test
    public void aTapsForManaTriggerLiftsTheBound() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card f = card("Forest", me, ZoneType.Battlefield);
        card("Forest", me, ZoneType.Battlefield);
        Card sprawl = card("Utopia Sprawl", me, ZoneType.Battlefield);
        sprawl.setChosenColors(List.of("green"));
        sprawl.attachToEntity(f, null);
        Card c = card("Centaur Courser", me, ZoneType.Hand);
        PlayerControllerLLM.TEST_UNPAYABLE = sa -> sa.getHostCard() == c;
        try {
            Assert.assertTrue(named(modelMenu(seat(g, new GoldenChecksTest.Script("CHOICE: 99")), me), "Centaur Courser"),
                    "a payable three-mana spell was hidden");
        } finally {
            PlayerControllerLLM.TEST_UNPAYABLE = null;
        }
    }

    /** A "whenever a land is tapped for mana" trigger that adds no mana gives up no bound: C.A.M.P. (a +1/+1
     *  counter) and Manabarbs (damage) made 181 of 195 failed untested tries in the keyword gauntlet, every
     *  card the test payment rejected offered with two lands. */
    @Test
    public void aTapsForManaTriggerThatAddsNoManaKeepsTheBound() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card f = card("Forest", me, ZoneType.Battlefield);
        card("Forest", me, ZoneType.Battlefield);
        Card camp = card("C.A.M.P.", me, ZoneType.Battlefield);
        camp.attachToEntity(f, null);
        card("Manabarbs", me, ZoneType.Battlefield);
        Assert.assertEquals(PlayerControllerLLM.manaUpperBound(me), 2, "a trigger that adds no mana lifted the bound");
        Card c = card("Centaur Courser", me, ZoneType.Hand);
        PlayerControllerLLM.TEST_UNPAYABLE = sa -> sa.getHostCard() == c;
        try {
            Assert.assertFalse(named(modelMenu(seat(g, new GoldenChecksTest.Script("CHOICE: 99")), me), "Centaur Courser"),
                    "a three-mana spell was offered with two Forests");
        } finally {
            PlayerControllerLLM.TEST_UNPAYABLE = null;
        }
        Card sprawl = card("Utopia Sprawl", me, ZoneType.Battlefield);
        sprawl.setChosenColors(List.of("green"));
        sprawl.attachToEntity(f, null);
        Assert.assertEquals(PlayerControllerLLM.manaUpperBound(me), 3, "Utopia Sprawl adds one mana");
    }

    /** Review of 2026-12-19: Sasaya's Essence adds its mana from a RepeatEach's RepeatSubAbility, not from the
     *  trigger's sub-ability chain, so a walk of that chain alone said it adds none and kept a bound that
     *  counts three Forests as three mana where they make nine: a payable cast would be hidden. */
    @Test
    public void aTriggerThatAddsManaThroughAnAdditionalAbilityLiftsTheBound() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card sasaya = card("Sasaya, Orochi Ascendant", me, ZoneType.Battlefield);
        int seen = 0;
        for (forge.game.trigger.Trigger t : sasaya.getState(forge.card.CardStateName.Flipped).getTriggers()) {
            if (t.getMode() != forge.game.trigger.TriggerType.TapsForMana) continue;
            seen++;
            Assert.assertTrue(PlayerControllerLLM.addsMana(t), "Sasaya's Essence adds mana for each land tapped");
        }
        Assert.assertEquals(seen, 1, "the flipped face has the tapped-for-mana trigger");
    }

    /** Keyword gauntlet kw12: a harmonize cast's generic part was left out of the bound, so Glacial Dragonhunt
     *  (harmonize {4}{U}{R}) was offered untested every turn beside an Island and a Mountain with no creature to
     *  tap, and its payment failed. The reduction is at most the largest power among creatures that can tap. */
    @Test
    public void aHarmonizeCastNeedsACreatureToPayTheDifference() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        card("Island", me, ZoneType.Battlefield);
        card("Mountain", me, ZoneType.Battlefield);
        Card c = card("Glacial Dragonhunt", me, ZoneType.Graveyard);
        PlayerControllerLLM.TEST_UNPAYABLE = sa -> sa.getHostCard() == c;
        try {
            Assert.assertFalse(named(modelMenu(seat(g, new GoldenChecksTest.Script("CHOICE: 99")), me), "Glacial Dragonhunt"),
                    "harmonize {4}{U}{R} was offered with two lands and no creature");
            card("Serra Angel", me, ZoneType.Battlefield);
            Assert.assertTrue(named(modelMenu(seat(g, new GoldenChecksTest.Script("CHOICE: 99")), me), "Glacial Dragonhunt"),
                    "a power-4 creature pays the generic part");
        } finally {
            PlayerControllerLLM.TEST_UNPAYABLE = null;
        }
    }

    /** Review item 3: a may-play permission skipped the colour bound whatever it allowed, so Grave Servitude
     *  ({1}{B}, its flash a MayPlay static) was offered untested with no black source. Only a permission that lets
     *  mana of any type or colour be spent skips it. In the upkeep only the flash permission can cast it. */
    @Test
    public void aMayPlayThatSpendsNoOtherColourKeepsTheColourBound() {
        Assert.assertFalse(menuWithSeam(new String[] {"Plains", "Plains", "Plains", "Grizzly Bears"}, "Grave Servitude", PhaseType.UPKEEP), "no black source");
        Assert.assertTrue(menuWithSeam(new String[] {"Swamp", "Plains", "Grizzly Bears"}, "Grave Servitude", PhaseType.UPKEEP), "a black source");
    }

    /** Free gauntlets g2 kw05/kw06: any ManaConvert static anywhere in the game lifted the colour bound, so with the
     *  opponent's Abstruse Appropriation effect Rot-Curse Rakshasa ({1}{B}) was offered beside two Islands and a
     *  Mountain. A conversion lifts it only where the engine would apply it to this cast: its host in a zone where
     *  statics work, its player, card and spell matching. */
    @Test
    public void aManaConversionLiftsTheColourBoundOnlyForTheCastItAppliesTo() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), opp = g.getPlayers().get(1);
        card("Island", me, ZoneType.Battlefield);
        card("Island", me, ZoneType.Battlefield);
        card("Mountain", me, ZoneType.Battlefield);
        card("Celestial Dawn", opp, ZoneType.Battlefield);
        card("Mycosynth Lattice", opp, ZoneType.Library);
        Card c = card("Walking Corpse", me, ZoneType.Hand);
        PlayerControllerLLM.TEST_UNPAYABLE = sa -> sa.getHostCard() == c;
        try {
            Assert.assertFalse(named(modelMenu(seat(g, new GoldenChecksTest.Script("CHOICE: 99")), me), "Walking Corpse"),
                    "{1}{B} was offered with no black source: the opponent's conversions do not apply to it");
            card("Mycosynth Lattice", me, ZoneType.Battlefield);
            Assert.assertTrue(named(modelMenu(seat(g, new GoldenChecksTest.Script("CHOICE: 99")), me), "Walking Corpse"),
                    "Mycosynth Lattice lets any mana pay the black");
        } finally {
            PlayerControllerLLM.TEST_UNPAYABLE = null;
        }
    }

    /** Review item 4: the suppression key names the zone the card is cast from, so a failed copy in hand does not
     *  hold back a same-named copy castable from exile under another permission. */
    @Test
    public void theSuppressionKeyNamesTheZone() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        card("Island", me, ZoneType.Battlefield);
        Card inHand = card("Merfolk Looter", me, ZoneType.Hand), inExile = card("Merfolk Looter", me, ZoneType.Exile);
        PlayerControllerLLM ctrl = seat(g, new GoldenChecksTest.Script("CHOICE: 99"));
        Assert.assertNotEquals(ctrl.untestedKey(inExile.getFirstSpellAbility()), ctrl.untestedKey(inHand.getFirstSpellAbility()));
        Card second = card("Merfolk Looter", me, ZoneType.Hand);
        Assert.assertEquals(ctrl.untestedKey(second.getFirstSpellAbility()), ctrl.untestedKey(inHand.getFirstSpellAbility()),
                "copies in one zone fail alike");
    }

    /** Review item 4, the other half: the may-play permission's source NAME is in the key, so a copy that failed
     *  under one permission (or none) does not hold back the same card in the same zone under another. */
    @Test
    public void theSuppressionKeyNamesTheMayPlaySource() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        card("Island", me, ZoneType.Battlefield);
        Card looter = card("Merfolk Looter", me, ZoneType.Exile);
        Card anthem = card("Glorious Anthem", me, ZoneType.Battlefield), bad = card("Bad Moon", me, ZoneType.Battlefield);
        PlayerControllerLLM ctrl = seat(g, new GoldenChecksTest.Script("CHOICE: 99"));
        forge.game.spellability.SpellAbility plain = looter.getFirstSpellAbility();
        forge.game.spellability.SpellAbility byAnthem = plain.copy(), byMoon = plain.copy();
        byAnthem.setMayPlay(new forge.game.card.CardPlayOption(new forge.game.player.PlayerCollection(me),
                anthem.getStaticAbilities().iterator().next(), false, null, false, false));
        byMoon.setMayPlay(new forge.game.card.CardPlayOption(new forge.game.player.PlayerCollection(me),
                bad.getStaticAbilities().iterator().next(), false, null, false, false));
        Assert.assertNotEquals(ctrl.untestedKey(byAnthem), ctrl.untestedKey(plain), "a permission from a named source");
        Assert.assertNotEquals(ctrl.untestedKey(byAnthem), ctrl.untestedKey(byMoon), "two sources' names");
    }

    /** Whether a numbered option of the decision text names {@code needle}. */
    private static boolean offers(String decision, String needle) {
        return java.util.regex.Pattern.compile("(?m)^\\s*\\d+\\) [^\\n]*" + java.util.regex.Pattern.quote(needle)).matcher(decision).find();
    }

    /** A play the menu offered as payable whose payment then fails keeps the defect's line (the menu promised it). */
    @Test
    public void aTestedPlayThatFailsToPayKeepsTheFailedLine() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        card("Plains", me, ZoneType.Battlefield);
        Card angel = card("Serra Angel", me, ZoneType.Hand);
        PlayerControllerLLM ctrl = seat(g, new GoldenChecksTest.Script("CHOICE: 99"));
        forge.game.spellability.SpellAbility sa = angel.getFirstSpellAbility();
        sa.setActivatingPlayer(me);
        String log = LineFindingProbeTest.logOf(() -> ctrl.playChosenSpellAbility(sa));
        Assert.assertTrue(log.contains("[ROUTER] play: FAILED to pay for "), log);
        Assert.assertFalse(log.contains("untested play could not be paid"), log);
    }

    /** The bound assigns a source per symbol: {R}{R} needs two red sources, not one red source and two mana. */
    @Test
    public void twoRedSymbolsNeedTwoRedSources() {
        Assert.assertFalse(bound(new String[] {"Mountain", "Forest"}, "Goblin Wardriver"), "one red source");
        Assert.assertTrue(bound(new String[] {"Mountain", "Mountain"}, "Goblin Wardriver"), "two red sources");
        Assert.assertFalse(menuWithSeam(new String[] {"Mountain", "Forest"}, "Goblin Wardriver"), "offered with one red source");
        Assert.assertTrue(menuWithSeam(new String[] {"Mountain", "Mountain"}, "Goblin Wardriver"), "not offered with two");
    }

    /** Hybrid symbols take a unit of either half each; a two-mana source (Sol Ring) gives two colourless units. */
    @Test
    public void hybridSymbolsAndATwoManaSourceAreAssignedPerUnit() {
        Assert.assertFalse(bound(new String[] {"Mountain", "Forest", "Island"}, "Boggart Ram-Gang"), "two R/G units");
        Assert.assertTrue(bound(new String[] {"Mountain", "Forest", "Forest"}, "Boggart Ram-Gang"), "three R/G units");
        Assert.assertTrue(bound(new String[] {"Sol Ring", "Mountain"}, "Gray Ogre"), "Sol Ring's two and a red");
        Assert.assertFalse(bound(new String[] {"Sol Ring"}, "Gray Ogre"), "no red");
        Assert.assertFalse(bound(new String[] {"Sol Ring", "Mountain"}, "Goblin Wardriver"), "Sol Ring makes no red");
    }

    /** Whether the model seat's menu offers {@code inHand} when the test payment is made to miss it. */
    private static boolean menuWithSeam(String[] lands, String inHand) { return menuWithSeam(lands, inHand, PhaseType.MAIN1); }

    private static boolean menuWithSeam(String[] lands, String inHand, PhaseType phase) {
        Game g = bareGame(phase);
        Player me = g.getPlayers().get(0);
        for (String l : lands) card(l, me, ZoneType.Battlefield);
        Card c = card(inHand, me, ZoneType.Hand);
        g.getAction().checkStaticAbilities();   // a keyword's MayPlay static (MayFlashSac) applies only after it
        PlayerControllerLLM.TEST_UNPAYABLE = sa -> sa.getHostCard() == c;
        try {
            return named(modelMenu(seat(g, new GoldenChecksTest.Script("CHOICE: 99")), me), inHand);
        } finally {
            PlayerControllerLLM.TEST_UNPAYABLE = null;
        }
    }

    /** Soundness (and exactness) of the assignment: over random small instances (up to four sources with random
     *  colour sets and one to three units, up to four symbols: coloured, hybrid, {C}, {2/X}, generic), the Hall test
     *  agrees with a brute-force search for an assignment. */
    @Test
    public void theAssignmentAgreesWithBruteForce() {
        java.util.Random rnd = new java.util.Random(20261219);
        int possible = 0;
        for (int n = 0; n < 600; n++) {
            List<int[]> units = new java.util.ArrayList<>();
            int ns = rnd.nextInt(5);
            for (int i = 0; i < ns; i++) units.add(new int[] {1 + rnd.nextInt(63), 1 + rnd.nextInt(3)});
            List<Integer> needs = new java.util.ArrayList<>(), or2 = new java.util.ArrayList<>();
            int nk = 1 + rnd.nextInt(4);
            for (int i = 0; i < nk; i++) {
                int kind = rnd.nextInt(5);
                int c1 = 1 << rnd.nextInt(5), c2 = 1 << rnd.nextInt(5);
                if (kind == 0) needs.add(c1);
                else if (kind == 1) needs.add(c1 | c2);
                else if (kind == 2) needs.add(rnd.nextBoolean() ? PlayerControllerLLM.C_BIT : c1 | PlayerControllerLLM.C_BIT);
                else if (kind == 3) or2.add(c1);
                else needs.add(PlayerControllerLLM.ANY_UNIT);
            }
            int[] left = new int[units.size()];
            for (int i = 0; i < left.length; i++) left[i] = units.get(i)[1];
            boolean brute = brute(units, left, needs, or2, 0);
            boolean hall = PlayerControllerLLM.assignable(units, needs, or2);
            Assert.assertEquals(hall, brute, "units " + units.stream().map(Arrays::toString).toList() + " needs " + needs + " or2 " + or2);
            if (brute) possible++;
        }
        Assert.assertTrue(possible > 100 && possible < 500, "a lopsided sample: " + possible);
    }

    private static boolean brute(List<int[]> units, int[] left, List<Integer> needs, List<Integer> or2, int i) {
        if (i == needs.size() + 2 * or2.size()) return true;
        if (i < needs.size()) return take(units, left, needs.get(i), () -> brute(units, left, needs, or2, i + 1));
        int k = (i - needs.size()) / 2;
        if ((i - needs.size()) % 2 == 1) return brute(units, left, needs, or2, i + 1);   // second half: handled below
        int any = PlayerControllerLLM.ANY_UNIT;
        return take(units, left, or2.get(k), () -> brute(units, left, needs, or2, i + 2))
                || take(units, left, any, () -> take(units, left, any, () -> brute(units, left, needs, or2, i + 2)));
    }

    private static boolean take(List<int[]> units, int[] left, int need, java.util.function.BooleanSupplier rest) {
        for (int u = 0; u < left.length; u++) {
            if (left[u] == 0 || (units.get(u)[0] & need) == 0) continue;
            left[u]--;
            boolean ok = rest.getAsBoolean();
            left[u]++;
            if (ok) return true;
        }
        return false;
    }

    /** Early-read audit 2, item 1: the menu's test of a convoke spell tapped the first creatures in battlefield
     *  order. Stoke the Flames ({2}{R}{R}) with no land, four white creatures that entered first and two red ones:
     *  two white pay {2}, the red pay {R}{R}. It is offered, and the seat's picks cast it at the Hill Giant. */
    @Test
    public void aConvokeSpellIsOfferedWhenTheFirstCreaturesAreTheWrongColour() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        for (String w : new String[] {"Savannah Lions", "Elite Vanguard", "White Knight", "Serra Angel"})
            card(w, me, ZoneType.Battlefield);
        Card goblin = card("Raging Goblin", me, ZoneType.Battlefield), piker = card("Goblin Piker", me, ZoneType.Battlefield);
        Card giant = card("Hill Giant", rival, ZoneType.Battlefield);
        card("Stoke the Flames", me, ZoneType.Hand);
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 1")
                .on("You have priority", GoldenChecksTest.choiceWith("Stoke the Flames"))
                .on("CONVOKE", GoldenChecksTest.picks("Savannah Lions", "Elite Vanguard", "Raging Goblin", "Goblin Piker"))
                .on("Choose the TARGET", GoldenChecksTest.choiceWith("Hill Giant"));
        PlayerControllerLLM ctrl = seat(g, model);
        Assert.assertTrue(named(modelMenu(ctrl, me), "Stoke the Flames"), "hidden: two white and two red pay it");
        GoldenChecksTest.playAndResolve(ctrl, g, "Stoke the Flames convoked");
        Assert.assertTrue(giant.isInZone(ZoneType.Graveyard), "not dealt 4: " + giant.getZone());
        Assert.assertTrue(goblin.isTapped() && piker.isTapped(), "the red creatures did not pay");
        Assert.assertEquals(me.getCardsIn(ZoneType.Battlefield).stream().filter(Card::isTapped).count(), 4L);
    }

    /** Item 3: a creature tapped for waterbend pays {1}, never a coloured symbol (the engine colours convoke only).
     *  Water Whip ({U}{U}, waterbend {5}) with an Island, a Plains and six blue creatures cannot be cast: eight
     *  sources for seven mana, but only one makes {U}. */
    @Test
    public void waterbendPaysNoColouredSymbol() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        card("Island", me, ZoneType.Battlefield);
        card("Plains", me, ZoneType.Battlefield);
        for (int i = 0; i < 6; i++) card("Merfolk Looter", me, ZoneType.Battlefield);
        card("Water Whip", me, ZoneType.Hand);
        PlayerControllerLLM ctrl = seat(g, new GoldenChecksTest.Script("CHOICE: 1"));
        Assert.assertFalse(named(modelMenu(ctrl, me), "Water Whip"), "offered: a creature paid {U}");
    }

    /** The positive control: a second Island pays {U}{U}, the Plains and the six creatures pay waterbend {5}. */
    @Test
    public void waterbendPaysTheGenericPart() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        card("Island", me, ZoneType.Battlefield);
        card("Island", me, ZoneType.Battlefield);
        card("Plains", me, ZoneType.Battlefield);
        for (int i = 0; i < 6; i++) card("Merfolk Looter", me, ZoneType.Battlefield);
        card("Water Whip", me, ZoneType.Hand);
        PlayerControllerLLM ctrl = seat(g, new GoldenChecksTest.Script("CHOICE: 1"));
        Assert.assertTrue(named(modelMenu(ctrl, me), "Water Whip"), "hidden: lands pay {U}{U}, creatures {5}");
    }

    /** Item 4: the untested-play suppression held a failed play after a change that is not the seat's mana. The
     *  Looter fails on Plains + Exotic Orchard + floating {W}; the rival's Island then lets the Orchard make {U}. */
    @Test
    public void aFailedUntestedPlayReturnsWhenTheBoardChanges() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card p1 = card("Plains", me, ZoneType.Battlefield);
        card("Exotic Orchard", me, ZoneType.Battlefield);
        card("Merfolk Looter", me, ZoneType.Hand);
        me.getManaPool().addManaNoEvent(new forge.game.mana.Mana(forge.card.MagicColor.WHITE, p1, null, me));
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 99")
                .on("You have priority", GoldenChecksTest.choiceWith("Merfolk Looter"));
        PlayerControllerLLM ctrl = seat(g, model);
        List<forge.game.spellability.SpellAbility> r = ctrl.chooseSpellAbilityToPlay();
        Assert.assertNotNull(r, "passed");
        ctrl.playChosenSpellAbility(r.get(0));
        Assert.assertFalse(named(modelMenu(ctrl, me), "Merfolk Looter"), "offered again in the same state");
        card("Island", rival, ZoneType.Battlefield);
        Assert.assertTrue(named(modelMenu(ctrl, me), "Merfolk Looter"), "held after the rival's Island arrived");
    }

    /** Item 4 as the audit put it: Ajani's Response aimed at the untapped Bears fails (no reduction), then the
     *  Bears become tapped, the seat's two Plains unchanged: aimed at either tapped creature it costs {1}{W}. */
    @Test
    public void aFailedTargetReducedPlayReturnsWhenATargetBecomesTapped() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        card("Plains", me, ZoneType.Battlefield);
        card("Plains", me, ZoneType.Battlefield);
        card("Serra Angel", rival, ZoneType.Battlefield).setTapped(true);
        Card bears = card("Grizzly Bears", rival, ZoneType.Battlefield);
        Card response = card("Ajani's Response", me, ZoneType.Hand);
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 1")
                .on("You have priority", GoldenChecksTest.choiceWith("Ajani's Response"))
                .on("Choose the TARGET", GoldenChecksTest.choiceWith("Grizzly Bears"));
        PlayerControllerLLM ctrl = seat(g, model);
        List<forge.game.spellability.SpellAbility> r = ctrl.chooseSpellAbilityToPlay();
        Assert.assertNotNull(r, "passed");
        ctrl.playChosenSpellAbility(r.get(0));
        Assert.assertTrue(response.isInZone(ZoneType.Hand), "not dropped: " + response.getZone());
        bears.setTapped(true);
        Assert.assertTrue(named(modelMenu(ctrl, me), "Ajani's Response"), "held after the Bears became tapped");
    }

    /** Item 5: Phyrexian mana may be paid with life equal to the life total (CR 119.4, 119.5). Gitaxian Probe at
     *  2 life with no blue source is offered and cast for 2 life; the seat is at 0 (its choice). */
    @Test
    public void phyrexianManaIsPayableWithAllTheLifeLeft() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        me.setLife(2, null);
        card("Island", g.getPlayers().get(1), ZoneType.Library);
        card("Island", me, ZoneType.Library);
        Card probe = card("Gitaxian Probe", me, ZoneType.Hand);
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 1")
                .on("You have priority", GoldenChecksTest.choiceWith("Gitaxian Probe"));
        PlayerControllerLLM ctrl = seat(g, model);
        Assert.assertTrue(named(modelMenu(ctrl, me), "Gitaxian Probe"), "hidden: 2 life pays {U/P}");
        GoldenChecksTest.playAndResolve(ctrl, g, "Gitaxian Probe for 2 life");
        Assert.assertFalse(probe.isInZone(ZoneType.Hand), "not cast: " + probe.getZone());
        Assert.assertEquals(me.getLife(), 0);
    }

    /** Item 2: a card the seat may play from an opponent's hand was never listed (the enumeration read the seat's
     *  own zones). Sen Triplets' trigger resolved at the rival, who holds Lightning Bolt; the seat has a Mountain. */
    @Test
    public void aCardTheSeatMayPlayFromAnOpponentsHandIsOfferedAndCast() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        card("Mountain", me, ZoneType.Battlefield);
        Card triplets = card("Sen Triplets", me, ZoneType.Battlefield);
        Card bolt = card("Lightning Bolt", rival, ZoneType.Hand);
        Card bears = card("Grizzly Bears", rival, ZoneType.Battlefield);
        forge.game.spellability.SpellAbility trig = triplets.getTriggers().iterator().next().ensureAbility();
        trig.setActivatingPlayer(me);
        trig.getTargets().add(rival);
        forge.game.ability.AbilityUtils.resolve(trig);
        g.getAction().checkStaticAbilities();
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 1")
                .on("You have priority", GoldenChecksTest.choiceWith("Lightning Bolt"))
                .on("Choose the TARGET", GoldenChecksTest.choiceWith("Grizzly Bears"));
        PlayerControllerLLM ctrl = seat(g, model);
        Assert.assertTrue(named(modelMenu(ctrl, me), "Lightning Bolt"), "hidden: the seat may cast it from the rival's hand");
        GoldenChecksTest.playAndResolve(ctrl, g, "Lightning Bolt from the rival's hand");
        String state = model.prompts.stream().filter(p -> p.contains("You have priority")).findFirst().orElse("");
        Assert.assertTrue(java.util.regex.Pattern.compile("you may play: Lightning Bolt[^\n]*\\(in their hand\\)").matcher(state).find(),
                "the state does not say the seat may play it: " + state);
        Assert.assertTrue(bears.isInZone(ZoneType.Graveyard), "not cast: " + bears.getZone() + ", bolt " + bolt.getZone());
    }

    /** Review of e85d4a28: Fires of Invention puts a may-play option on every nonland card of mana value at most
     *  the seat's land count in every zone, with no right to look or reach the zone. The rival's hand (Lightning
     *  Bolt) and library (Grizzly Bears, top and below) stay hidden: not named in the state, not on the menu. The
     *  seat's own hand is the old path: Elvish Mystic is still offered. */
    @Test
    public void aMayPlayWithoutZonePermissionNeitherOffersNorNamesAHiddenCard() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        for (int i = 0; i < 3; i++) card("Mountain", me, ZoneType.Battlefield);
        card("Fires of Invention", me, ZoneType.Battlefield);
        card("Grenzo, Crooked Jailer", me, ZoneType.Battlefield);   // may play, no zone permission, no look
        Card forest = card("Forest", rival, ZoneType.Exile);
        forest.turnFaceDown(true);                                    // the engine's land list reads all exile
        card("Elvish Mystic", me, ZoneType.Hand);
        card("Island", me, ZoneType.Library);
        card("Lightning Bolt", rival, ZoneType.Hand);
        card("Grizzly Bears", rival, ZoneType.Library);
        card("Grizzly Bears", rival, ZoneType.Library);
        g.getAction().checkStaticAbilities();
        for (Card c : PlayerControllerLLM.mayPlayElsewhere(me))
            Assert.assertFalse(c.getName().equals("Lightning Bolt") || c.getName().equals("Grizzly Bears"),
                    "listed elsewhere: " + c + " in " + c.getZone());
        PlayerControllerLLM.PlayOptions po = PlayerControllerLLM.enumeratePlayOptions(me, true, true);
        List<forge.game.spellability.SpellAbility> all = new java.util.ArrayList<>(po.spells);
        all.addAll(po.mightPay);
        Assert.assertFalse(named(all, "Lightning Bolt") || named(all, "Grizzly Bears"), "on the menu: " + all);
        Assert.assertFalse(po.landCards.contains(forest), "a face-down land the seat may not see: " + po.landPlays);
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 1")
                .on("You have priority", GoldenChecksTest.choiceWith("PASS"));
        PlayerControllerLLM ctrl = seat(g, model);
        Assert.assertTrue(named(modelMenu(ctrl, me), "Elvish Mystic"), "the seat's own hand lost its Fires cast");
        Assert.assertNull(ctrl.chooseSpellAbilityToPlay(), "did not pass");
        String state = String.join("\n", model.prompts);
        Assert.assertFalse(state.isEmpty(), "no prompt was read");
        Assert.assertFalse(state.contains("Lightning Bolt") || state.contains("Grizzly Bears"),
                "a hidden card is named: " + state);
    }

    /** The positive side of the rule above: a face-down exiled card the seat may look at and play stays on the
     *  menu. Augury Raven foretold by the seat (exiled face down, its owner may look), cast on a later turn. */
    @Test
    public void aForetoldCardOfTheSeatsOwnStaysOnTheMenu() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        GoldenChecksTest.lands(me, "Island", "Island");
        card("Augury Raven", me, ZoneType.Hand);
        GoldenChecksTest.Script fore = new GoldenChecksTest.Script("CHOICE: 1")
                .on("You have priority", GoldenChecksTest.choiceWith("Augury Raven"));
        GoldenChecksTest.playAndResolve(seat(g, fore), g, "foretelling Augury Raven");
        Card raven = me.getCardsIn(ZoneType.Exile).stream().filter(Card::isForetold).findFirst().orElse(null);
        Assert.assertNotNull(raven, "not foretold: " + me.getCardsIn(ZoneType.Exile));
        for (Card l : me.getCardsIn(ZoneType.Battlefield)) l.setTapped(false);
        raven.setTurnInZone(g.getPhaseHandler().getTurn() - 1);
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 1")
                .on("You have priority", GoldenChecksTest.choiceWith("PASS"));
        PlayerControllerLLM ctrl = seat(g, model);
        Assert.assertTrue(modelMenu(ctrl, me).stream().anyMatch(sa -> sa.getHostCard() == raven),
                "the foretold Raven is not on the menu: " + modelMenu(ctrl, me));
        Assert.assertNull(ctrl.chooseSpellAbilityToPlay(), "did not pass");
        String menu = decision(model.prompts.get(model.prompts.size() - 1));
        Assert.assertTrue(menu.contains("Augury Raven") && menu.contains("(Foretold)"), "not offered: " + menu);
    }

    /** Gonti, Lord of Luxury exiles the rival's top card face down with a look grant and a cast permission: that
     *  card is offered to the seat. */
    @Test
    public void aCardGontiExiledFaceDownIsOfferedToTheSeat() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        GoldenChecksTest.lands(me, "Swamp", "Swamp", "Swamp", "Swamp", "Swamp", "Swamp");
        card("Gonti, Lord of Luxury", me, ZoneType.Hand);
        card("Grizzly Bears", rival, ZoneType.Library);
        GoldenChecksTest.Script cast = new GoldenChecksTest.Script("CHOICE: 1")
                .on("You have priority", GoldenChecksTest.choiceWith("Gonti"));
        GoldenChecksTest.playAndResolve(seat(g, cast), g, "Gonti");
        Card bears = rival.getCardsIn(ZoneType.Exile).stream().findFirst().orElse(null);   // a new object
        Assert.assertTrue(bears != null && bears.isFaceDown(), "not exiled face down: " + bears);
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 1")
                .on("You have priority", GoldenChecksTest.choiceWith("PASS"));
        PlayerControllerLLM ctrl = seat(g, model);
        Assert.assertTrue(modelMenu(ctrl, me).stream().anyMatch(sa -> sa.getHostCard() == bears),
                "the Gonti card is not on the menu: " + modelMenu(ctrl, me));
    }

    /** Early-read audit 3, item 3 (free sweep fz7: 90 failed Crimestopper Sprite casts): an optional additional
     *  cost the seat cannot pay is not offered. Crimestopper Sprite ({2}{U}, "you may collect evidence 6") with a
     *  graveyard of total mana value 2: the plain cast is offered and made, collect evidence never asked. */
    @Test
    public void anUnpayableCollectEvidenceIsNotOffered() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        for (int i = 0; i < 3; i++) card("Island", me, ZoneType.Battlefield);
        Card bears = card("Grizzly Bears", me, ZoneType.Graveyard);
        card("Crimestopper Sprite", me, ZoneType.Hand);
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 1")
                .on("You have priority", GoldenChecksTest.choiceWith("Crimestopper Sprite"))
                .on("optional additional costs", p -> "PICKS: 1");
        PlayerControllerLLM ctrl = seat(g, model);
        Assert.assertTrue(named(modelMenu(ctrl, me), "Crimestopper Sprite"), "the plain cast is hidden");
        GoldenChecksTest.playAndResolve(ctrl, g, "Crimestopper Sprite");
        Assert.assertTrue(model.prompts.stream().noneMatch(p -> p.contains("optional additional costs")),
                "collect evidence offered with a graveyard of mana value 2");
        Assert.assertTrue(GoldenChecksTest.has(me, ZoneType.Battlefield, "Crimestopper Sprite"), "not cast");
        Assert.assertTrue(bears.isInZone(ZoneType.Graveyard), "the graveyard was touched: " + bears.getZone());
    }

    /** The same with a graveyard of total mana value 8: collect evidence is offered and, chosen, the seat is asked
     *  which cards to exile (Serra Angel and Llanowar Elves make 6); the cast is made with those two exiled. */
    @Test
    public void aPayableCollectEvidenceIsOfferedAndTheSeatChoosesTheCards() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        for (int i = 0; i < 3; i++) card("Island", me, ZoneType.Battlefield);
        Card angel = card("Serra Angel", me, ZoneType.Graveyard);
        Card bears = card("Grizzly Bears", me, ZoneType.Graveyard);
        Card elves = card("Llanowar Elves", me, ZoneType.Graveyard);
        card("Crimestopper Sprite", me, ZoneType.Hand);
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 1")
                .on("You have priority", GoldenChecksTest.choiceWith("Crimestopper Sprite"))
                .on("optional additional costs", p -> "PICKS: 1")
                .on("COLLECT EVIDENCE", GoldenChecksTest.picks("Serra Angel", "Llanowar Elves"));
        PlayerControllerLLM ctrl = seat(g, model);
        GoldenChecksTest.playAndResolve(ctrl, g, "Crimestopper Sprite with evidence");
        Assert.assertTrue(model.prompts.stream().anyMatch(p -> p.contains("COLLECT EVIDENCE")), "the cards were not asked");
        Assert.assertTrue(GoldenChecksTest.has(me, ZoneType.Battlefield, "Crimestopper Sprite"), "not cast");
        Assert.assertTrue(angel.isInZone(ZoneType.Exile) && elves.isInZone(ZoneType.Exile), "not the seat's cards exiled");
        Assert.assertTrue(bears.isInZone(ZoneType.Graveyard), "the Bears were exiled too");
    }

    /** Early-read audit 3, item 1: Forge AI's payment does not tap a creature that the pump spell being paid for
     *  targets (ComputerUtilMana.chooseManaAbility, gated on isAI()). The rules allow it: Giant Growth on Llanowar
     *  Elves, the Elves the only mana source, is cast and paid by tapping the Elves. */
    @Test
    public void aPumpSpellIsPaidWithTheCreatureItTargets() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card elves = card("Llanowar Elves", me, ZoneType.Battlefield);
        elves.setSickness(false);
        Card growth = card("Giant Growth", me, ZoneType.Hand);
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 1")
                .on("You have priority", GoldenChecksTest.choiceWith("Giant Growth"))
                .on("Choose the TARGET", GoldenChecksTest.choiceWith("Llanowar Elves"));
        PlayerControllerLLM ctrl = seat(g, model);
        Assert.assertTrue(named(modelMenu(ctrl, me), "Giant Growth"), "hidden with the Elves untapped");
        GoldenChecksTest.playAndResolve(ctrl, g, "Giant Growth on the Elves");
        Assert.assertTrue(GoldenChecksTest.has(me, ZoneType.Graveyard, "Giant Growth"), "not resolved: "
                + growth.getZone() + ", stack " + g.getStack().size());
        Assert.assertTrue(elves.isTapped(), "not paid with the Elves");
        Assert.assertEquals(elves.getNetPower(), 4, "not pumped");
    }

    /** Item 1, second board: Black Lotus as the only source for Gray Ogre ({2}{R}) is offered and paid by
     *  sacrificing the Lotus. */
    @Test
    public void blackLotusAlonePaysAThreeManaSpell() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card lotus = card("Black Lotus", me, ZoneType.Battlefield);
        card("Gray Ogre", me, ZoneType.Hand);
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 1")
                .on("You have priority", GoldenChecksTest.choiceWith("Gray Ogre"));
        PlayerControllerLLM ctrl = seat(g, model);
        Assert.assertTrue(named(modelMenu(ctrl, me), "Gray Ogre"), "hidden with Black Lotus");
        GoldenChecksTest.playAndResolve(ctrl, g, "Gray Ogre off Black Lotus");
        Assert.assertTrue(GoldenChecksTest.has(me, ZoneType.Battlefield, "Gray Ogre"), "not cast: " + model.prompts.size());
        Assert.assertTrue(lotus.isInZone(ZoneType.Graveyard), "the Lotus was not sacrificed");
    }

    private static Game cascadeBoard(boolean withTarget) {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        for (String land : new String[] {"Mountain", "Mountain", "Forest", "Forest"}) card(land, me, ZoneType.Battlefield);
        card("Disfigure", me, ZoneType.Library);
        card("Island", rival, ZoneType.Library);
        card("Bloodbraid Elf", me, ZoneType.Hand);
        if (withTarget) card("Grizzly Bears", rival, ZoneType.Battlefield);
        return g;
    }

    /** Early-read audit 3, item 2: a free cast with no legal target was asked ("Cast it?") and then refused by the
     *  stack. Bloodbraid Elf cascades into Disfigure with no creature anywhere: the seat is not asked about
     *  Disfigure (the decline is forced and logged) and Disfigure goes to the library bottom, uncast. */
    @Test
    public void aFreeCastWithNoLegalTargetIsNotAsked() {
        Game g = cascadeBoard(false);
        Player me = g.getPlayers().get(0);
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 1")
                .on("You have priority", GoldenChecksTest.choiceWith("Bloodbraid Elf"));
        PlayerControllerLLM ctrl = seat(g, model);
        GoldenChecksTest.playAndResolve(ctrl, g, "Bloodbraid Elf");
        Assert.assertTrue(model.prompts.stream().noneMatch(p -> decision(p).contains("Disfigure")),
                "asked to cast Disfigure with no creature to target");
        Assert.assertTrue(GoldenChecksTest.has(me, ZoneType.Library, "Disfigure"), "Disfigure is not in the library");
        Assert.assertTrue(GoldenChecksTest.has(me, ZoneType.Battlefield, "Bloodbraid Elf"), "the Elf was lost");
    }

    /** The same with a creature to target: the seat is asked, casts Disfigure free and kills Grizzly Bears. */
    @Test
    public void aFreeCastWithALegalTargetIsAskedAndMade() {
        Game g = cascadeBoard(true);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 1")
                .on("You have priority", GoldenChecksTest.choiceWith("Bloodbraid Elf"))
                .on("Choose the TARGET", GoldenChecksTest.choiceWith("Grizzly Bears"));
        PlayerControllerLLM ctrl = seat(g, model);
        GoldenChecksTest.playAndResolve(ctrl, g, "Bloodbraid Elf");
        Assert.assertTrue(model.prompts.stream().anyMatch(p -> decision(p).contains("Disfigure")), "not asked");
        Assert.assertTrue(GoldenChecksTest.has(me, ZoneType.Graveyard, "Disfigure"), "Disfigure was not cast");
        Assert.assertTrue(GoldenChecksTest.has(rival, ZoneType.Graveyard, "Grizzly Bears"), "the Bears live");
    }

    /** Early-read audit 3, item 4 (test only, the fix waits for a design decision): the loop guard's window is
     *  keyed by turn, phase and stack top, so in the seat's main phase with an empty stack a cancel made before a
     *  spell resolved still counts in the next priority window. One cancelled Shock target, then Shock cast and
     *  resolved; the next window (the seat passes) should start with no cancels counted. Red at 519cc14a
     *  (found 1); green since a play made resets the count. */
    @Test
    public void theLoopGuardCountStartsAgainAfterASpellResolves() throws Exception {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        card("Mountain", me, ZoneType.Battlefield);
        card("Island", g.getPlayers().get(1), ZoneType.Library);
        card("Shock", me, ZoneType.Hand);
        int[] targetAsks = {0}, menus = {0};
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 1")
                .on("You have priority", p -> ++menus[0] <= 2 ? GoldenChecksTest.choiceWith("Shock").apply(p)
                        : GoldenChecksTest.choiceWith("PASS").apply(p))
                .on("Choose the TARGET", p -> ++targetAsks[0] == 1 ? "CHOICE: " + GoldenChecksTest.opt(p, "CANCEL")
                        : GoldenChecksTest.choiceWith("opponent").apply(p));
        PlayerControllerLLM ctrl = seat(g, model);
        GoldenChecksTest.playAndResolve(ctrl, g, "Shock after one cancel");
        Assert.assertEquals(targetAsks[0], 2, "the cancel did not happen");
        ctrl.chooseSpellAbilityToPlay();
        java.lang.reflect.Field f = PlayerControllerLLM.class.getDeclaredField("cancels");
        f.setAccessible(true);
        Assert.assertEquals(f.getInt(ctrl), 0, "a cancel from before the resolved Shock counts in the next window");
    }

    /** The loop guard still ends a window with no progress: the seat picks Shock and cancels its target every time;
     *  the 31st ask is not made, the window is passed and logged as a `t:"window"` row with reason loop-guard. */
    @Test
    public void thirtyCancelsWithNoPlayMadeStillEndTheWindow() throws Exception {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        card("Mountain", me, ZoneType.Battlefield);
        card("Shock", me, ZoneType.Hand);
        int[] targetAsks = {0};
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 1")
                .on("You have priority", GoldenChecksTest.choiceWith("Shock"))
                .on("Choose the TARGET", p -> { targetAsks[0]++; return "CHOICE: " + GoldenChecksTest.opt(p, "CANCEL"); });
        PlayerControllerLLM ctrl = seat(g, model);
        java.io.StringWriter rows = new java.io.StringWriter();
        EvalLog.closeForTest();
        List<forge.game.spellability.SpellAbility> r = null;
        int menus = 0;
        try {
            EvalLog.initToWriter(rows, "loop-guard.jsonl");
            for (; menus < 60; menus++) {
                r = ctrl.chooseSpellAbilityToPlay();
                if (r == null) break;
                ctrl.playChosenSpellAbility(r.get(0));
            }
        } finally {
            EvalLog.closeForTest();
        }
        Assert.assertNull(r, "the window never ended");
        Assert.assertEquals(targetAsks[0], PlayerControllerLLM.WINDOW_LOOP_GUARD, "cancels before the guard");
        Assert.assertEquals(ctrl.windowSkips.get("loop-guard"), Integer.valueOf(1), "the guard's skip was not counted");
        Assert.assertTrue(rows.toString().contains("\"t\":\"window\"") && rows.toString().contains("\"reason\":\"loop-guard\""),
                "no window row for the loop guard: " + rows);
    }

    /** The turn cap (MAX_PLAY_DECISIONS_PER_TURN_FAITHFUL) passes the window and writes a `t:"window"` row with
     *  reason turn-cap, as the loop guard does, so the window ledger shows it (before: only [AUTO-LEGAL]). */
    @Test
    public void theTurnCapPassesWithAWindowRow() throws Exception {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        card("Mountain", me, ZoneType.Battlefield);
        card("Shock", me, ZoneType.Hand);
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 1")
                .on("You have priority", GoldenChecksTest.choiceWith("Shock"));
        PlayerControllerLLM ctrl = seat(g, model);
        for (String[] fv : new String[][] {{"lastPlayTurn", String.valueOf(g.getPhaseHandler().getTurn())},
                {"playDecisionsThisTurn", String.valueOf(PlayerControllerLLM.MAX_PLAY_DECISIONS_PER_TURN_FAITHFUL)}}) {
            java.lang.reflect.Field f = PlayerControllerLLM.class.getDeclaredField(fv[0]);
            f.setAccessible(true);
            f.setInt(ctrl, Integer.parseInt(fv[1]));
        }
        java.io.StringWriter rows = new java.io.StringWriter();
        EvalLog.closeForTest();
        List<forge.game.spellability.SpellAbility> r;
        try {
            EvalLog.initToWriter(rows, "turn-cap.jsonl");
            r = ctrl.chooseSpellAbilityToPlay();
        } finally {
            EvalLog.closeForTest();
        }
        Assert.assertNull(r, "the cap did not pass");
        Assert.assertEquals(ctrl.windowSkips.get("turn-cap"), Integer.valueOf(1), "the cap's skip was not counted");
        Assert.assertTrue(rows.toString().contains("\"reason\":\"turn-cap\""), "no window row for the turn cap: " + rows);
    }

    /** Mana that may be spent only on some things (Omen Hawker: "{T}: Add {C}{U}. Spend this mana only to activate
     *  abilities", RestrictValid$ Activated) is not counted in the untested bound of a spell it cannot pay for: with
     *  an Island and the Hawker, Merfolk Looter ({1}{U}) is beyond it and not offered when the test payment says no
     *  (a free sweep offered such a spell untested and it failed five times); Mistwalker's {1}{U} ability is within. */
    @Test
    public void restrictedManaCountsOnlyForWhatItMayPay() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        card("Island", me, ZoneType.Battlefield);
        card("Omen Hawker", me, ZoneType.Battlefield);
        Card walker = card("Mistwalker", me, ZoneType.Battlefield);
        Card looter = card("Merfolk Looter", me, ZoneType.Hand);
        forge.game.spellability.SpellAbility cast = looter.getFirstSpellAbility();
        cast.setActivatingPlayer(me);
        forge.game.spellability.SpellAbility pump = walker.getSpellAbilities().stream()
                .filter(sa -> sa.isActivatedAbility() && !sa.isManaAbility()).findFirst().get();
        pump.setActivatingPlayer(me);
        Assert.assertTrue(PlayerControllerLLM.withinManaBound(pump, me), "the ability is not within the bound");
        Assert.assertFalse(PlayerControllerLLM.withinManaBound(cast, me), "the Hawker's mana counted for a spell");
        PlayerControllerLLM.TEST_UNPAYABLE = sa -> sa.getHostCard() == looter;
        try {
            GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 1")
                    .on("You have priority", GoldenChecksTest.choiceWith("PASS"));
            PlayerControllerLLM ctrl = seat(g, model);
            ctrl.chooseSpellAbilityToPlay();
            String m = menu(model);
            Assert.assertFalse(m.contains("Merfolk Looter"), "the Looter is on the untested list: " + m);
        } finally {
            PlayerControllerLLM.TEST_UNPAYABLE = null;
        }
    }

    /** Mana whose spend restriction reads the cast (Altar of the Lost: "Spend this mana only to cast spells with
     *  flashback from a graveyard", Spell.wasCastFromGraveyard+withFlashback) is counted in the bound of the play it
     *  will pay for: at menu time the card has no cast-from zone, so the engine's check says no though it says yes
     *  at payment. Deep Analysis's flashback ({1}{U}) with only the Altar's two mana is within the bound and on the
     *  untested list when the test payment says no, and offered when it is not hooked. */
    @Test
    public void manaRestrictedToACastFromAZoneCountsForThatCast() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card altar = card("Altar of the Lost", me, ZoneType.Battlefield);
        altar.setTapped(false);
        card("Island", g.getPlayers().get(1), ZoneType.Library);
        Card deep = card("Deep Analysis", me, ZoneType.Graveyard);
        forge.game.spellability.SpellAbility fb = deep.getAllPossibleAbilities(me, false).stream()
                .filter(forge.game.spellability.SpellAbility::isFlashback).findFirst().get();
        fb.setActivatingPlayer(me);
        GoldenChecksTest.Script plain = new GoldenChecksTest.Script("CHOICE: 1")
                .on("You have priority", GoldenChecksTest.choiceWith("PASS"));
        seat(g, plain).chooseSpellAbilityToPlay();
        Assert.assertTrue(menu(plain).contains("Deep Analysis"), "the flashback is not offered: " + menu(plain));
        Assert.assertTrue(PlayerControllerLLM.withinManaBound(fb, me), "the Altar's mana did not count for the flashback");
        PlayerControllerLLM.TEST_UNPAYABLE = sa -> sa.getHostCard() == deep;
        try {
            GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 1")
                    .on("You have priority", GoldenChecksTest.choiceWith("PASS"));
            seat(g, model).chooseSpellAbilityToPlay();
            Assert.assertTrue(menu(model).contains("Deep Analysis"), "the flashback is not on the untested list: "
                    + menu(model));
        } finally {
            PlayerControllerLLM.TEST_UNPAYABLE = null;
        }
    }

    /** A mana ability is not a play that resets the loop guard: the seat picks Shock and cancels its target, then
     *  floats one mana (a Llanowar Elves), again and again; the window still ends at the guard (before, every mana ability started the
     *  count again and a converter that does not tap was bounded only by the turn cap). */
    @Test
    public void cancelsBetweenManaAbilitiesStillEndTheWindow() throws Exception {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        for (int i = 0; i < 40; i++) card("Mountain", me, ZoneType.Battlefield);
        for (int i = 0; i < 40; i++) card("Llanowar Elves", me, ZoneType.Battlefield).setSickness(false);
        card("Shock", me, ZoneType.Hand);
        int[] targetAsks = {0}, menuAsks = {0}, manaPlays = {0};
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 1")
                .on("You have priority", p -> GoldenChecksTest.choiceWith(++menuAsks[0] % 2 == 1 ? "Shock" : "ACTIVATE")
                        .apply(p))
                .on("Choose the TARGET", p -> { targetAsks[0]++; return "CHOICE: " + GoldenChecksTest.opt(p, "CANCEL"); });
        PlayerControllerLLM ctrl = seat(g, model);
        List<forge.game.spellability.SpellAbility> r = null;
        for (int menus = 0; menus < 60; menus++) {
            r = ctrl.chooseSpellAbilityToPlay();
            if (r == null) break;
            if (r.get(0).isManaAbility()) manaPlays[0]++;
            ctrl.playChosenSpellAbility(r.get(0));
        }
        Assert.assertNull(r, "the window never ended");
        Assert.assertTrue(manaPlays[0] > 1, "no mana ability was played between the cancels");
        Assert.assertEquals(targetAsks[0], PlayerControllerLLM.WINDOW_LOOP_GUARD, "cancels before the guard");
    }

    /** A paid play effect (Toshiro Umezawa's "you may cast target instant card from your graveyard": no
     *  WithoutManaCost) may cast the card by an alternative cost, as PlayEffect lists its spells: Cyclonic Rift with
     *  no nonland permanent to target can still be cast overloaded, which targets nothing, so the seat is asked
     *  (the forced decline read only the card's basic spells, which leave the overload out). */
    @Test
    public void aPaidPlayEffectWithAnUntargetedAlternativeCostIsAsked() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card toshiro = card("Toshiro Umezawa", me, ZoneType.Battlefield);
        Card rift = card("Cyclonic Rift", me, ZoneType.Graveyard);
        forge.game.spellability.SpellAbility play = forge.game.ability.AbilityFactory.getAbility(toshiro.getSVar("TrigPlay"), toshiro);
        play.setActivatingPlayer(me);
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 2");
        PlayerControllerLLM ctrl = seat(g, model);
        ctrl.confirmAction(play, null, "Do you want to play Cyclonic Rift?", rift, null);
        Assert.assertTrue(model.prompts.stream().anyMatch(p -> decision(p).contains("Cyclonic Rift")),
                "the overload cast was declined for the seat");
    }

    /** {@code rival} casts {@code name} at the seat {@code me} (its one target), as the engine puts it on the stack. */
    private static Card castAt(Game g, String name, Player rival, Player me) {
        Card c = card(name, rival, ZoneType.Hand);
        forge.game.spellability.SpellAbility sa = c.getFirstSpellAbility();
        sa.setActivatingPlayer(rival);
        sa.getTargets().add(me);
        SeatReadsTest.cast(g, c, sa, rival);
        return c;
    }

    /** Sweep fz23: Reflecting Mirror's "{X}, {T}" has X = twice the mana value of the target spell
     *  (Targeted$CardManaCost/Twice). The test payment ran before a target was chosen, with X = 0, so it was called
     *  castable beside two lands and Misguided Rage ({2}{R}: X = 6) and then FAILED to pay. Priced at each legal
     *  target: with two lands it is not offered at all (no target's X fits the mana); with six it is castable and
     *  pays, the Mirror and the six lands tapped. */
    @Test
    public void aCostXDefinedByTheTargetIsPricedAtTheLegalTargets() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card mirror = card("Reflecting Mirror", me, ZoneType.Battlefield);
        List<Card> lands = new java.util.ArrayList<>();
        for (int i = 0; i < 2; i++) lands.add(card("Mountain", me, ZoneType.Battlefield));
        castAt(g, "Misguided Rage", rival, me);
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 1")
                .on("You have priority", GoldenChecksTest.choiceWith("Reflecting Mirror"));
        PlayerControllerLLM ctrl = seat(g, model);
        PlayerControllerLLM.PlayOptions po = PlayerControllerLLM.enumeratePlayOptions(me, true, true);
        Assert.assertFalse(named(po.spells, "Reflecting Mirror"), "castable at X = 6 with two lands");
        Assert.assertFalse(named(modelMenu(ctrl, me), "Reflecting Mirror"), "offered at X = 6 with two lands");
        for (int i = 0; i < 4; i++) lands.add(card("Mountain", me, ZoneType.Battlefield));
        Assert.assertTrue(named(PlayerControllerLLM.enumeratePlayOptions(me, true, true).spells, "Reflecting Mirror"),
                "not castable with six lands");
        List<forge.game.spellability.SpellAbility> r = ctrl.chooseSpellAbilityToPlay();
        Assert.assertNotNull(r, "passed");
        String log = LineFindingProbeTest.logOf(() -> ctrl.playChosenSpellAbility(r.get(0)));
        Assert.assertFalse(log.contains("FAILED to pay"), log);
        Assert.assertTrue(mirror.isTapped(), "the Mirror is untapped");
        Assert.assertTrue(lands.stream().allMatch(Card::isTapped), "a land is untapped");
        Assert.assertEquals(g.getStack().size(), 2, "the ability is not on the stack");
    }

    /** The same Mirror with two lands and two spells at the seat: Lava Spike ({R}: X = 2, payable) and Misguided
     *  Rage (X = 6, not). The menu cannot know which the seat will target, so the play is offered untested, not
     *  castable; aimed at the Rage (the first target offered, the stack's top) its payment fails as an untested
     *  play (no FAILED line), the board unchanged. */
    @Test
    public void aCostXDefinedByTheTargetPayableAtSomeTargetsIsOfferedUntested() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card mirror = card("Reflecting Mirror", me, ZoneType.Battlefield);
        Card m1 = card("Mountain", me, ZoneType.Battlefield), m2 = card("Mountain", me, ZoneType.Battlefield);
        castAt(g, "Lava Spike", rival, me);
        Card rage = castAt(g, "Misguided Rage", rival, me);
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 1")
                .on("You have priority", GoldenChecksTest.choiceWith("Reflecting Mirror"));
        PlayerControllerLLM ctrl = seat(g, model);
        PlayerControllerLLM.PlayOptions po = PlayerControllerLLM.enumeratePlayOptions(me, true, true);
        Assert.assertFalse(named(po.spells, "Reflecting Mirror"), "castable without knowing the target");
        Assert.assertTrue(named(po.mightPay, "Reflecting Mirror"), "not on the untested list");
        List<forge.game.spellability.SpellAbility> r = ctrl.chooseSpellAbilityToPlay();
        Assert.assertNotNull(r, "passed");
        Assert.assertEquals(r.get(0).getHostCard(), mirror);
        String log = LineFindingProbeTest.logOf(() -> ctrl.playChosenSpellAbility(r.get(0)));
        Assert.assertFalse(log.contains("FAILED to pay"), log);
        Assert.assertTrue(log.contains("[ROUTER] play: untested play could not be paid: "), log);
        Assert.assertFalse(mirror.isTapped() || m1.isTapped() || m2.isTapped(), "a permanent stayed tapped: mirror " + mirror.isTapped()
                + ", lands " + m1.isTapped() + " " + m2.isTapped());
        Assert.assertEquals(g.getStack().size(), 2, "the stack changed");
        Assert.assertTrue(rage.isInZone(ZoneType.Stack));
    }

    /** Review of 0ac9b3f2, item 1: the same board. Aimed at the Rage (the first target offered) the Mirror's
     *  payment fails; the failure holds back that target only, so the Mirror stays on the menu while Lava Spike
     *  has not failed, and aimed at Lava Spike it pays (X = 2): the Mirror and both lands tapped. */
    @Test
    public void aFailedTargetHoldsBackOnlyThatTargetOfACostXTheTargetDefines() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card mirror = card("Reflecting Mirror", me, ZoneType.Battlefield);
        Card m1 = card("Mountain", me, ZoneType.Battlefield), m2 = card("Mountain", me, ZoneType.Battlefield);
        castAt(g, "Lava Spike", rival, me);
        castAt(g, "Misguided Rage", rival, me);
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 1")
                .on("You have priority", GoldenChecksTest.choiceWith("Reflecting Mirror"));
        PlayerControllerLLM ctrl = seat(g, model);
        List<forge.game.spellability.SpellAbility> r = ctrl.chooseSpellAbilityToPlay();
        Assert.assertNotNull(r, "passed");
        String log = LineFindingProbeTest.logOf(() -> ctrl.playChosenSpellAbility(r.get(0)));
        Assert.assertTrue(log.contains("untested play could not be paid: ") && log.contains("aimed at Misguided Rage"), log);
        Assert.assertFalse(mirror.isTapped() || m1.isTapped() || m2.isTapped(), "a permanent stayed tapped");
        Assert.assertTrue(named(modelMenu(ctrl, me), "Reflecting Mirror"),
                "the Mirror left the menu though aimed at Lava Spike it pays");
        model.on("arget", GoldenChecksTest.choiceWith("Lava Spike"));
        List<forge.game.spellability.SpellAbility> r2 = ctrl.chooseSpellAbilityToPlay();
        Assert.assertNotNull(r2, "passed");
        Assert.assertEquals(r2.get(0).getHostCard(), mirror);
        String log2 = LineFindingProbeTest.logOf(() -> ctrl.playChosenSpellAbility(r2.get(0)));
        Assert.assertFalse(log2.contains("could not be paid") || log2.contains("FAILED to pay"), log2);
        Assert.assertTrue(mirror.isTapped() && m1.isTapped() && m2.isTapped(), "the Mirror's payment is not made");
        Assert.assertEquals(g.getStack().size(), 3, "the ability is not on the stack");
    }

    /** Review of 0ac9b3f2, item 3a: Builder's Bane ({X}{X}{R}, "destroy X target artifacts", up to as many as
     *  there are) with three Mountains and two artifacts: at each single target X = 1 pays, but aimed at both
     *  X = 2 costs five. Tested at one target it was called castable; a part of more than one target is not
     *  tested, so the play is not castable. */
    @Test
    public void aCostXDefinedByUpToManyTargetsIsNotCalledCastable() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        for (int i = 0; i < 3; i++) card("Mountain", me, ZoneType.Battlefield);
        card("Ornithopter", rival, ZoneType.Battlefield);
        card("Ornithopter", rival, ZoneType.Battlefield);
        card("Builder's Bane", me, ZoneType.Hand);
        PlayerControllerLLM.PlayOptions po = PlayerControllerLLM.enumeratePlayOptions(me, true, true);
        Assert.assertFalse(named(po.spells, "Builder's Bane"), "castable though aimed at both it costs five");
    }

    /** Sweep fz16: Builder's Bane ({X}{X}{R}, "destroy X target artifacts", up to as many targets as there are
     *  artifacts) beside two Forests with no artifact in play: X is 0 and the price {R}, which green mana cannot
     *  pay. It was called castable (no legal target read as "pays at every target") and FAILED to pay four times.
     *  Not castable, not untested, not on the model seat's or the random arm's menu. Beside a Mountain and a
     *  Forest it is castable at X = 0 and the cast pays {R} with the Mountain. */
    @Test
    public void aCostXByTargetWithNoLegalTargetIsPricedUntargeted() {
        for (boolean red : new boolean[] {false, true}) {
            Game g = bareGame(PhaseType.MAIN1);
            Player me = g.getPlayers().get(0);
            Card mountain = card(red ? "Mountain" : "Forest", me, ZoneType.Battlefield);
            Card forest = card("Forest", me, ZoneType.Battlefield);
            card("Builder's Bane", me, ZoneType.Hand);
            PlayerControllerLLM.PlayOptions po = PlayerControllerLLM.enumeratePlayOptions(me, true, true);
            Assert.assertEquals(named(po.spells, "Builder's Bane"), red, "castable with " + (red ? "a Mountain" : "two Forests"));
            if (!red) Assert.assertFalse(named(po.mightPay, "Builder's Bane"), "untested though {R} is out of reach");
            PlayerControllerLLM arm = randomArm(g);
            me.dangerouslySetController(arm);
            Assert.assertEquals(named(armMenu(arm, me), "Builder's Bane"), red, "on the random arm's menu");
            GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 1");
            PlayerControllerLLM ctrl = seat(g, model);
            Assert.assertEquals(named(modelMenu(ctrl, me), "Builder's Bane"), red, "on the model seat's menu");
            if (!red) continue;
            forge.game.spellability.SpellAbility bane = null;
            for (forge.game.spellability.SpellAbility sa : po.spells)
                if (sa.getHostCard().getName().equals("Builder's Bane")) bane = sa;
            final forge.game.spellability.SpellAbility cast = bane;
            String log = LineFindingProbeTest.logOf(() -> ctrl.playChosenSpellAbility(cast));
            Assert.assertFalse(log.contains("FAILED to pay"), log);
            Assert.assertTrue(mountain.isTapped() && !forest.isTapped(), "not paid {R} with the Mountain");
        }
    }

    /** Sweep fz36: the rival's Elite Spellbinder exiled the seat's Bellowing Fiend; "a spell cast this way costs
     *  {2} more" is a RaiseCost on Card.IsRemembered+CastSa Spell.MayPlaySource, which reads the card's cast spell.
     *  Before the cast none is set, so the menu showed "cost: {4}{B}", tagged it castable and the cast FAILED to pay
     *  {6}{B}. The real trigger exiles Centaur Courser ({2}{G}): beside three lands it is not castable and the label
     *  shows {4}{G}; beside five it is castable, shown {4}{G}, and pays with the five lands. */
    @Test
    public void aMayPlayWhoseSourceRaisesTheCostIsPricedAndShownRaised() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        List<Card> lands = new java.util.ArrayList<>();
        for (int i = 0; i < 3; i++) lands.add(card("Forest", me, ZoneType.Battlefield));
        card("Centaur Courser", me, ZoneType.Hand);
        Card binder = card("Elite Spellbinder", rival, ZoneType.Battlefield);
        forge.game.spellability.SpellAbility trig = binder.getTriggers().iterator().next().ensureAbility();
        trig.setActivatingPlayer(rival);
        trig.getTargets().add(me);
        forge.game.ability.AbilityUtils.resolve(trig);
        g.getAction().checkStaticAbilities();
        Assert.assertEquals(me.getCardsIn(ZoneType.Exile).size(), 1, "the Courser is not exiled");
        Card courser = me.getCardsIn(ZoneType.Exile).get(0);   // the zone change made a new card
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 1")
                .on("You have priority", GoldenChecksTest.choiceWith("Centaur Courser"));
        PlayerControllerLLM ctrl = seat(g, model);
        forge.game.spellability.SpellAbility exiled = null;
        for (forge.game.spellability.SpellAbility sa
                : forge.ai.ComputerUtilAbility.getSpellAbilities(PlayerControllerLLM.availableCards(me), me))
            if (sa.getHostCard() == courser) exiled = sa;
        Assert.assertNotNull(exiled, "the exiled Courser has no spell for the seat");
        String label = ctrl.labelOf(exiled);
        boolean castable = named(PlayerControllerLLM.enumeratePlayOptions(me, true, true).spells, "Centaur Courser")
                || named(modelMenu(ctrl, me), "Centaur Courser");
        Assert.assertTrue(label.contains("cost: {4}{G}") && !castable,
                "castable with three lands: " + castable + "; shown: " + label);
        for (int i = 0; i < 2; i++) lands.add(card("Forest", me, ZoneType.Battlefield));
        Assert.assertTrue(named(PlayerControllerLLM.enumeratePlayOptions(me, true, true).spells, "Centaur Courser"),
                "not castable with five lands");
        List<forge.game.spellability.SpellAbility> r = ctrl.chooseSpellAbilityToPlay();
        Assert.assertNotNull(r, "passed");
        Assert.assertTrue(ctrl.labelOf(r.get(0)).contains("cost: {4}{G}"), ctrl.labelOf(r.get(0)));
        String log = LineFindingProbeTest.logOf(() -> ctrl.playChosenSpellAbility(r.get(0)));
        Assert.assertFalse(log.contains("FAILED to pay"), log);
        Assert.assertTrue(lands.stream().allMatch(Card::isTapped), "a land is untapped");
        Assert.assertFalse(me.getCardsIn(ZoneType.Exile).stream().anyMatch(c -> c.getName().equals("Centaur Courser")),
                "not cast: the Courser is still in exile");
    }

    /** The neighbours of the Spellbinder's raise: a may-play source's reduction (Urianger Augurelt's "cost {2}
     *  less", ValidSpell$ Spell.MayPlaySource) and one "without paying its mana cost" (Idol of Endurance). Each
     *  exiled Centaur Courser ({2}{G}) is priced and shown as the engine charges it. */
    @Test
    public void aMayPlaySourcesReductionAndFreeCastArePricedAsCharged() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        card("Forest", me, ZoneType.Battlefield);
        Card urianger = card("Urianger Augurelt", me, ZoneType.Battlefield);
        Card courser = card("Centaur Courser", me, ZoneType.Exile);
        courser.setExiledWith(urianger);
        courser.setExiledBy(me);
        resolveAbility(urianger, me, "Effect");
        String label = exiledLabel(g, me, courser);
        Assert.assertTrue(label.contains("cost: {G}"), "the reduction is not shown: " + label);
        Assert.assertTrue(named(PlayerControllerLLM.enumeratePlayOptions(me, true, true).spells, "Centaur Courser"),
                "not castable at {G} with a Forest");

        Game h = bareGame(PhaseType.MAIN1);
        Player you = h.getPlayers().get(0);
        Card idol = card("Idol of Endurance", you, ZoneType.Battlefield);
        Card free = card("Centaur Courser", you, ZoneType.Exile);
        idol.addRemembered(free);
        resolveAbility(idol, you, "Effect");
        String freeLabel = exiledLabel(h, you, free);
        Assert.assertFalse(freeLabel.contains("{2}{G}"), "a free cast shows the mana cost: " + freeLabel);
        Assert.assertTrue(named(PlayerControllerLLM.enumeratePlayOptions(you, true, true).spells, "Centaur Courser"),
                "a free cast is not castable with no land: " + freeLabel);
    }

    /** Review of 810c8569, item 1: Mavinda's "{0}: you may cast target instant or sorcery card from your
     *  graveyard; if that spell doesn't target a creature you control, it costs {8} more" is a RaiseCost with
     *  ValidTarget and UnlessValidTarget, which the engine applies when no target is chosen. Priced with none,
     *  Giant Growth ({G}) cost {8}{G} beside three Forests and was dropped, though aimed at the seat's Grizzly
     *  Bears it costs {G}. It is offered (castable while every legal target is the seat's), still offered with
     *  a rival's creature as the only other target, and aimed at the Bears it pays with one Forest. */
    @Test
    public void aRaiseATargetSwitchesOffDoesNotHideTheCheapCast() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        List<Card> lands = new java.util.ArrayList<>();
        for (int i = 0; i < 3; i++) lands.add(card("Forest", me, ZoneType.Battlefield));
        card("Grizzly Bears", me, ZoneType.Battlefield);
        Card growth = card("Giant Growth", me, ZoneType.Graveyard);
        Card mavinda = card("Mavinda, Students' Advocate", me, ZoneType.Battlefield);
        for (forge.game.spellability.SpellAbility sa : mavinda.getSpellAbilities())
            if (sa.getApi() == forge.game.ability.ApiType.Effect) {
                sa.setActivatingPlayer(me);
                sa.getTargets().add(growth);
                forge.game.ability.AbilityUtils.resolve(sa);
            }
        g.getAction().checkStaticAbilities();
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 1")
                .on("You have priority", GoldenChecksTest.choiceWith("Giant Growth"))
                .on("arget", GoldenChecksTest.choiceWith("Grizzly Bears"));
        PlayerControllerLLM ctrl = seat(g, model);
        PlayerControllerLLM.PlayOptions po = PlayerControllerLLM.enumeratePlayOptions(me, true, true);
        Assert.assertTrue(named(po.spells, "Giant Growth"), "not castable aimed at the seat's own Bears: in the"
                + " untested list " + named(po.mightPay, "Giant Growth") + ", on the menu "
                + named(modelMenu(ctrl, me), "Giant Growth"));
        card("Hill Giant", rival, ZoneType.Battlefield);
        Assert.assertTrue(named(modelMenu(ctrl, me), "Giant Growth"), "dropped with a rival's creature beside");
        List<forge.game.spellability.SpellAbility> r = ctrl.chooseSpellAbilityToPlay();
        Assert.assertNotNull(r, "passed");
        Assert.assertEquals(r.get(0).getHostCard().getName(), "Giant Growth");
        String log = LineFindingProbeTest.logOf(() -> ctrl.playChosenSpellAbility(r.get(0)));
        Assert.assertFalse(log.contains("could not be paid") || log.contains("FAILED to pay"), log);
        Assert.assertEquals(lands.stream().filter(Card::isTapped).count(), 1L, "not paid with one Forest");
        Assert.assertEquals(g.getStack().size(), 1, "Giant Growth is not on the stack");
    }

    /** Review of a905b5dd, item 3: a play of more than one target whose cost its targets define (Builder's Bane
     *  aimed at both Ornithopters, X = 2: five mana beside three Mountains) is remembered per target set and is
     *  never held back: aimed at one Ornithopter it pays, and a legal action is never hidden. After the same set
     *  failed twice in this mana state the play is still offered. */
    @Test
    public void aManyTargetPlayStaysOfferedAfterTheSameSetFailedTwice() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        for (int i = 0; i < 3; i++) card("Mountain", me, ZoneType.Battlefield);
        Card o1 = card("Ornithopter", rival, ZoneType.Battlefield), o2 = card("Ornithopter", rival, ZoneType.Battlefield);
        Card bane = card("Builder's Bane", me, ZoneType.Hand);
        PlayerControllerLLM ctrl = seat(g, new LineFindingProbeTest.Recorder("CHOICE: 1"));
        forge.game.spellability.SpellAbility sa = bane.getFirstSpellAbility();
        sa.setActivatingPlayer(me);
        forge.game.spellability.SpellAbility part = PlayerControllerLLM.onlyTargetingPart(sa);
        Assert.assertFalse(ctrl.untestedSuppressed(sa), "held back before any failure");
        for (int i = 0; i < 2; i++) {
            part.getTargets().add(o1);
            part.getTargets().add(o2);
            ctrl.untestedFailure(ctrl.untestedKey(sa), sa);
            part.resetTargets();
            Assert.assertFalse(ctrl.untestedSuppressed(sa), "held back after failure " + (i + 1));
        }
    }

    /** Review of a905b5dd, item 2: the note after a failed untested payment is chosen from what the failure held
     *  back. The Mirror (X = twice the target's mana value) beside two Mountains, Lava Spike and Misguided Rage on
     *  the stack: aimed at the Rage it stays on the menu (the Spike has not failed) and the note names the Rage;
     *  aimed then at the Spike every legal target has failed, so the note is the plain "off the menu" one. Builder's
     *  Bane aimed at two Ornithopters stays on the menu and its note names the set. */
    @Test
    public void theNoteAfterAFailedUntestedPaymentSaysWhatWasHeldBack() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card mirror = card("Reflecting Mirror", me, ZoneType.Battlefield);
        for (int i = 0; i < 2; i++) card("Mountain", me, ZoneType.Battlefield);
        Card spike = castAt(g, "Lava Spike", rival, me);
        Card rage = castAt(g, "Misguided Rage", rival, me);
        PlayerControllerLLM ctrl = seat(g, new LineFindingProbeTest.Recorder("CHOICE: 1"));
        forge.game.spellability.SpellAbility sa = null;
        for (forge.game.spellability.SpellAbility a : mirror.getSpellAbilities()) if (a.usesTargeting()) sa = a;
        Assert.assertNotNull(sa, "no targeted Mirror ability");
        sa.setActivatingPlayer(me);
        forge.game.spellability.SpellAbility part = PlayerControllerLLM.onlyTargetingPart(sa);
        part.getTargets().add(rage.getFirstSpellAbility());
        PlayerControllerLLM.UntestedFailed f = ctrl.untestedFailure(ctrl.untestedKey(sa), sa);
        String note = PlayerControllerLLM.untestedFailedNote(f, PlayerControllerLLM.xTargetNames(sa));
        part.resetTargets();
        Assert.assertEquals(f.held(), PlayerControllerLLM.UntestedHeld.ONE_TARGET);
        Assert.assertTrue(note.contains("Aimed at Misguided Rage") && note.contains("stays on the menu"), note);
        Assert.assertFalse(ctrl.untestedSuppressed(sa), "held back while Lava Spike has not failed");
        part.getTargets().add(spike.getFirstSpellAbility());
        f = ctrl.untestedFailure(ctrl.untestedKey(sa), sa);
        note = PlayerControllerLLM.untestedFailedNote(f, PlayerControllerLLM.xTargetNames(sa));
        part.resetTargets();
        Assert.assertEquals(f.held(), PlayerControllerLLM.UntestedHeld.WHOLE_PLAY);
        Assert.assertEquals(note, PlayerControllerLLM.UNTESTED_FAILED_NOTE);
        Assert.assertTrue(ctrl.untestedSuppressed(sa), "offered after every legal target failed");

        Game h = bareGame(PhaseType.MAIN1);
        Player you = h.getPlayers().get(0), foe = h.getPlayers().get(1);
        for (int i = 0; i < 3; i++) card("Mountain", you, ZoneType.Battlefield);
        Card o1 = card("Ornithopter", foe, ZoneType.Battlefield), o2 = card("Ornithopter", foe, ZoneType.Battlefield);
        PlayerControllerLLM seat = seat(h, new LineFindingProbeTest.Recorder("CHOICE: 1"));
        forge.game.spellability.SpellAbility bane = card("Builder's Bane", you, ZoneType.Hand).getFirstSpellAbility();
        bane.setActivatingPlayer(you);
        forge.game.spellability.SpellAbility bp = PlayerControllerLLM.onlyTargetingPart(bane);
        bp.getTargets().add(o1);
        bp.getTargets().add(o2);
        f = seat.untestedFailure(seat.untestedKey(bane), bane);
        note = PlayerControllerLLM.untestedFailedNote(f, PlayerControllerLLM.xTargetNames(bane));
        bp.resetTargets();
        Assert.assertEquals(f.held(), PlayerControllerLLM.UntestedHeld.NOTHING);
        Assert.assertTrue(note.contains("Aimed at Ornithopter") && note.contains("stays on the menu")
                && !note.contains("off the menu"), note);
    }

    /** Review of a905b5dd, item 3 (LOW): Mavinda's raise is priced at every legal target, and a creature the
     *  spell cannot target is none: with the seat's creatures shrouded (a Blastoderm, and Mavinda wearing
     *  Lightning Greaves) and a rival's Hill Giant, Giant Growth costs {8}{G} at every target it can take, so
     *  beside three Forests it is not offered. */
    @Test
    public void aRaisedCostIsNotPricedAtAnUntargetableCreature() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        for (int i = 0; i < 3; i++) card("Forest", me, ZoneType.Battlefield);
        card("Blastoderm", me, ZoneType.Battlefield);
        card("Hill Giant", rival, ZoneType.Battlefield);
        Card growth = card("Giant Growth", me, ZoneType.Graveyard);
        Card mavinda = card("Mavinda, Students' Advocate", me, ZoneType.Battlefield);
        for (forge.game.spellability.SpellAbility sa : mavinda.getSpellAbilities())
            if (sa.getApi() == forge.game.ability.ApiType.Effect) {
                sa.setActivatingPlayer(me);
                sa.getTargets().add(growth);
                forge.game.ability.AbilityUtils.resolve(sa);
            }
        card("Lightning Greaves", me, ZoneType.Battlefield).attachToEntity(mavinda, null);
        g.getAction().checkStaticAbilities();
        Assert.assertTrue(mavinda.hasKeyword(forge.game.keyword.Keyword.SHROUD), "Mavinda has no shroud");
        PlayerControllerLLM ctrl = seat(g, new LineFindingProbeTest.Recorder("CHOICE: 1"));
        PlayerControllerLLM.PlayOptions po = PlayerControllerLLM.enumeratePlayOptions(me, true, true);
        Assert.assertFalse(named(po.spells, "Giant Growth"), "castable on the strength of the shrouded Blastoderm");
        StringBuilder why = new StringBuilder();
        for (forge.game.spellability.SpellAbility sa : po.mightPay)
            if (sa.getHostCard() == growth) why.append(" within the bound ").append(PlayerControllerLLM.withinManaBound(sa, me))
                    .append(", priced ").append(PlayerControllerLLM.targetCostStatics(sa).size()).append(" statics");
        Assert.assertFalse(named(modelMenu(ctrl, me), "Giant Growth"), "offered on the strength of the Blastoderm:" + why);
    }

    /** Replay forge-PS_ZNR2: Agadeem's Awakening ({X}{B}{B}{B}, "any number of target creature cards in your
     *  graveyard with different mana value X or less") beside three Zagoth Triomes, the rival's Terror of the Peaks
     *  in play ("spells that target it cost 3 life more"), was dropped as "unpayable by test": the Terror's static,
     *  which no graveyard target can meet, made the price target-defined, and a part of more than one target is
     *  never castable at every legal target. It is a tested offer, cast at X = 0 it pays {B}{B}{B}, and at X = 2
     *  with five lands it returns the chosen creature. */
    @Test
    public void anAnnouncedXSpellWithAnyNumberOfTargetsIsOfferedBesideATargetCostStatic() {
        for (int x : new int[] {0, 2}) {
            Game g = bareGame(PhaseType.MAIN1);
            Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
            for (int i = 0; i < 3; i++) card("Zagoth Triome", me, ZoneType.Battlefield);
            for (int i = 0; i < x; i++) card("Swamp", me, ZoneType.Battlefield);
            card("Terror of the Peaks", rival, ZoneType.Battlefield);
            Card awakening = card("Agadeem's Awakening", me, ZoneType.Hand);
            card("Grizzly Bears", me, ZoneType.Graveyard);
            card("Gray Ogre", me, ZoneType.Graveyard);
            GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 1")
                    .on("You have priority", GoldenChecksTest.choice("CAST Agadeem's Awakening"))
                    .on("Choose X", p -> p.contains("Every integer") ? "NUMBER: " + x : "CHOICE: " + GoldenChecksTest.opt(p, "" + x))
                    .on("Choose TARGETS", p -> "PICKS: " + GoldenChecksTest.opt(p, "Grizzly Bears"));
            PlayerControllerLLM ctrl = seat(g, model);
            Assert.assertTrue(named(PlayerControllerLLM.enumeratePlayOptions(me, true, true).spells, "Agadeem's Awakening"),
                    "unpayable by test with " + (3 + x) + " lands");
            // The target list reads "X or less" (cmcLEX): at the most X no candidate is the Terror, so its static
            // is dropped and the cast is priced untargeted: {B}{B}{B}.
            Assert.assertTrue(PlayerControllerLLM.targetCostStatics(awakeningSpell(awakening)).isEmpty(),
                    "the Terror's static kept for a cmcLEX list that never reaches it");
            Assert.assertTrue(named(armMenu(ctrl, me), "Agadeem's Awakening"), "not on the random arm's menu");
            GoldenChecksTest.playAndResolve(ctrl, g, "Agadeem's Awakening, X=" + x);
            Assert.assertFalse(awakening.isInZone(ZoneType.Hand), "not cast at X = " + x);
            Assert.assertTrue(me.getCardsIn(ZoneType.Battlefield).stream().filter(Card::isLand).allMatch(Card::isTapped),
                    "{" + x + "}{B}{B}{B} not paid");
            Assert.assertEquals(me.getLife(), 20, "life paid for a target that is not the Terror");
            if (x == 2) Assert.assertTrue(GoldenChecksTest.has(me, ZoneType.Battlefield, "Grizzly Bears"),
                    "the Bears not returned");
        }
    }

    /** The same cause without an X: Morbid Plunder ("up to two target creature cards from your graveyard", {1}{B}{B})
     *  beside three Swamps, the rival's Icefall Regent in play ("spells that target it cost {2} more"): a static no
     *  graveyard card can meet is no price the target defines, so the play is a tested offer, not dropped. */
    @Test
    public void aMultiTargetSpellIsOfferedBesideAStaticNoTargetOfItsCanMeet() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        for (int i = 0; i < 3; i++) card("Swamp", me, ZoneType.Battlefield);
        card("Icefall Regent", rival, ZoneType.Battlefield);
        card("Morbid Plunder", me, ZoneType.Hand);
        card("Grizzly Bears", me, ZoneType.Graveyard);
        card("Gray Ogre", me, ZoneType.Graveyard);
        seat(g, new GoldenChecksTest.Script("CHOICE: 1"));
        Assert.assertTrue(named(PlayerControllerLLM.enumeratePlayOptions(me, true, true).spells, "Morbid Plunder"),
                "unpayable by test beside the Regent");
    }

    /** The menu a zero-model arm with the legacy menu reads (the random arm: faithfulMenu is false for it). */
    private static List<forge.game.spellability.SpellAbility> armMenu(PlayerControllerLLM ctrl, Player me) {
        return ctrl.menuSpells(PlayerControllerLLM.enumeratePlayOptions(me, true, false));
    }

    private static PlayerControllerLLM randomArm(Game g) {
        LineFindingProbeTest.Recorder r = new LineFindingProbeTest.Recorder("CHOICE: 1");
        return new PlayerControllerLLM(g, g.getPlayers().get(0), new LobbyPlayerAi("Seat", null), "Seat", "", r, r,
                "random");
    }

    /** Review of e2c0c46e, items 1 and 2: Frost Breath ("tap up to two target creatures", {2}{U}) beside the
     *  rival's Icefall Regent ("spells that target it cost {2} more"). With three Islands it pays aimed at nothing
     *  and not aimed at the Regent: untested for the model seat, and on the random arm's menu (main offered it;
     *  an arm has no untested list). With five Islands it pays at the dearest set (the Regent's raise applied once
     *  however many targets): castable, and aimed at the Regent it pays all five. */
    @Test
    public void aMultiTargetSpellBesideTheRegentIsPricedAtItsDearestSet() {
        for (int lands : new int[] {3, 5}) {
            Game g = bareGame(PhaseType.MAIN1);
            Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
            for (int i = 0; i < lands; i++) card("Island", me, ZoneType.Battlefield);
            Card regent = card("Icefall Regent", rival, ZoneType.Battlefield);
            Card breath = card("Frost Breath", me, ZoneType.Hand);
            Assert.assertTrue(named(armMenu(randomArm(g), me), "Frost Breath"),
                    "not on the random arm's menu with " + lands + " Islands");
            GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 1")
                    .on("You have priority", GoldenChecksTest.choice("CAST Frost Breath"))
                    .on("Choose TARGETS", p -> "PICKS: " + GoldenChecksTest.opt(p, "Icefall Regent"));
            PlayerControllerLLM ctrl = seat(g, model);
            PlayerControllerLLM.PlayOptions po = PlayerControllerLLM.enumeratePlayOptions(me, true, true);
            if (lands == 3) {
                Assert.assertFalse(named(po.spells, "Frost Breath"), "castable though aimed at the Regent it costs 5");
                Assert.assertTrue(named(po.mightPay, "Frost Breath"), "not untested with three Islands");
                continue;
            }
            Assert.assertTrue(named(po.spells, "Frost Breath"), "not castable with five Islands");
            GoldenChecksTest.playAndResolve(ctrl, g, "Frost Breath at the Regent");
            Assert.assertFalse(breath.isInZone(ZoneType.Hand), "not cast");
            Assert.assertTrue(me.getCardsIn(ZoneType.Battlefield).stream().allMatch(Card::isTapped), "{2} more not paid");
            Assert.assertTrue(regent.isTapped(), "the Regent is not tapped");
        }
    }

    /** Review of e2c0c46e, item 1: Reflecting Mirror beside two Mountains with Lava Spike (X = 2) and Misguided Rage
     *  (X = 6) on the stack pays at one target: on the random arm's menu, as on main. With the Rage alone it pays at
     *  no target: not on it. */
    @Test
    public void theRandomArmIsOfferedACostXByTargetPayableAtSomeTarget() {
        for (boolean spike : new boolean[] {true, false}) {
            Game g = bareGame(PhaseType.MAIN1);
            Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
            card("Reflecting Mirror", me, ZoneType.Battlefield);
            for (int i = 0; i < 2; i++) card("Mountain", me, ZoneType.Battlefield);
            if (spike) castAt(g, "Lava Spike", rival, me);
            castAt(g, "Misguided Rage", rival, me);
            PlayerControllerLLM arm = randomArm(g);
            me.dangerouslySetController(arm);
            Assert.assertEquals(named(armMenu(arm, me), "Reflecting Mirror"), spike,
                    "the Mirror on the random arm's menu" + (spike ? " (Lava Spike affordable)" : " (none affordable)"));
        }
    }

    /** Review of e2c0c46e, item 3: Repeal ("target nonland permanent with mana value X", X announced in the cast)
     *  beside the rival's Icefall Regent: no target is a candidate at X unset or at the most X, but at X = 5 the
     *  Regent is, and the raise applies. The static is kept: the play's price depends on its target. */
    @Test
    public void aTargetListReadingAnUnannouncedExactXKeepsTheStatic() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        for (int i = 0; i < 3; i++) card("Island", me, ZoneType.Battlefield);
        card("Icefall Regent", rival, ZoneType.Battlefield);
        Card repeal = card("Repeal", me, ZoneType.Hand);
        seat(g, new GoldenChecksTest.Script("CHOICE: 1"));
        Assert.assertFalse(PlayerControllerLLM.targetCostStatics(awakeningSpell(repeal)).isEmpty(),
                "the Regent's static dropped for Repeal (cmcEQX)");
    }

    private static forge.game.spellability.SpellAbility awakeningSpell(Card c) {
        for (forge.game.spellability.SpellAbility sa
                : forge.ai.ComputerUtilAbility.getSpellAbilities(PlayerControllerLLM.availableCards(c.getController()),
                        c.getController()))
            if (sa.getHostCard() == c && sa.isSpell() && sa.getPayCosts().hasXInAnyCostPart()) {
                sa.setActivatingPlayer(c.getController());
                return sa;
            }
        Assert.fail("no X spell for " + c.getName());
        return null;
    }

    private static void resolveAbility(Card c, Player by, String api) {
        for (forge.game.spellability.SpellAbility sa : c.getSpellAbilities())
            if (sa.getApi() != null && sa.getApi().name().equals(api)) {
                sa.setActivatingPlayer(by);
                forge.game.ability.AbilityUtils.resolve(sa);
            }
        c.getGame().getAction().checkStaticAbilities();
    }

    private static String exiledLabel(Game g, Player me, Card c) {
        PlayerControllerLLM ctrl = seat(g, new LineFindingProbeTest.Recorder("CHOICE: 1"));
        for (forge.game.spellability.SpellAbility sa
                : forge.ai.ComputerUtilAbility.getSpellAbilities(PlayerControllerLLM.availableCards(me), me))
            if (sa.getHostCard() == c && sa.isSpell()) return ctrl.labelOf(sa);
        Assert.fail("no spell for the exiled " + c.getName());
        return null;
    }

    // ---- The mana bound's "unlimited" cases (sweep fz9..fz17: 210 of 215 failed untested tries were unlimited) ----

    private static boolean within(Player me, Card c) {
        forge.game.spellability.SpellAbility sa = c.getFirstSpellAbility();
        sa.setActivatingPlayer(me);
        return PlayerControllerLLM.withinManaBound(sa, me);
    }

    private static void floating(Player me, Card src, byte... colours) {
        for (byte b : colours) me.getManaPool().addMana(new forge.game.mana.Mana(b, src, null, me));
    }

    /** B3 (sweep fz10 g-fz13, Eternal Thirst {1}{B}; here Walking Corpse, the same cost and no target): W, U and
     *  G floating and both Signets tapped. A tapped Signet makes no mana: the pool (no black) is all there is. */
    @Test
    public void aTappedSignetBesidePoolManaKeepsTheBound() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card a = card("Azorius Signet", me, ZoneType.Battlefield);
        card("Simic Signet", me, ZoneType.Battlefield).setTapped(true);
        a.setTapped(true);
        floating(me, a, forge.card.MagicColor.WHITE, forge.card.MagicColor.BLUE, forge.card.MagicColor.GREEN);
        Card thirst = card("Walking Corpse", me, ZoneType.Hand);
        Assert.assertEquals(PlayerControllerLLM.manaUpperBound(me), 3, "the bound counts the pool only");
        Assert.assertFalse(within(me, thirst), "a tapped Signet lifted the bound: {1}{B} offered with W, U, G");
        a.setTapped(false);
        // Untapped, the Azorius Signet nets one more mana (bound 4) but makes no {B}: still nothing pays {B}.
        Assert.assertEquals(PlayerControllerLLM.manaUpperBound(me), 4, "pool 3 plus the Signet's net 1");
        Assert.assertFalse(within(me, thirst), "no source of {B}: {1}{B} not payable");
    }

    /** Sweep fz14 g-fz07 T13: Guild Globe ({2}, {T}, sacrifice: two mana of different colours) untapped, {G}
     *  floating, every land tapped. The Globe nets nothing and cannot be fed {2}: {1}{R} is not payable. */
    @Test
    public void aCostedSourceBesidePoolManaCountsItsNetOutput() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card globe = card("Guild Globe", me, ZoneType.Battlefield);
        floating(me, globe, forge.card.MagicColor.GREEN);
        Card strike = card("Lightning Strike", me, ZoneType.Hand);
        Assert.assertEquals(PlayerControllerLLM.manaUpperBound(me), 1, "the pool 1 plus the Globe's net 0");
        Assert.assertFalse(within(me, strike), "a fed-able Globe lifted the bound: {1}{R} offered with one {G}");
    }

    /** B3 as played (sweep fz10 g-fz13 T24 MAIN2, Eternal Thirst {1}{B} failed): both ORZHOV Signets tapped, W, U
     *  and G floating. The total (3) holds; the colour check counted the tapped Signets' {B}. Escape: one untapped
     *  Signet fed {W} from the pool makes {W}{B}, so the spell is offered and the engine pays it. */
    @Test
    public void aTappedSignetLendsNoColour() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card a = card("Orzhov Signet", me, ZoneType.Battlefield);
        card("Orzhov Signet", me, ZoneType.Battlefield).setTapped(true);
        a.setTapped(true);
        floating(me, a, forge.card.MagicColor.WHITE, forge.card.MagicColor.BLUE, forge.card.MagicColor.GREEN);
        Card thirst = card("Walking Corpse", me, ZoneType.Hand);
        Assert.assertEquals(PlayerControllerLLM.manaUpperBound(me), 3, "the bound counts the pool only");
        Assert.assertFalse(within(me, thirst), "a tapped Orzhov Signet lent {B}: {1}{B} offered with W, U, G");
        a.setTapped(false);
        Assert.assertTrue(within(me, thirst), "an untapped Orzhov Signet fed by the pool makes {B}");
        forge.game.spellability.SpellAbility sa = thirst.getFirstSpellAbility();
        sa.setActivatingPlayer(me);
        Assert.assertTrue(forge.ai.ComputerUtilMana.canPayManaCost(sa, me, 0, false), "the engine pays it");
    }

    /** B1 (sweep fz10 g-fz04): Urn of Godfire's "{2}: add one mana of any colour" turns two mana into one, so it
     *  adds nothing to the total: Chronostutter {5}{U} with no untapped land is not offered. */
    @Test
    public void aManaConverterDoesNotLiftTheTotal() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        card("Urn of Godfire", me, ZoneType.Battlefield);
        card("Island", me, ZoneType.Battlefield).setTapped(true);
        card("Island", me, ZoneType.Battlefield).setTapped(true);
        Card stutter = card("Chronostutter", me, ZoneType.Hand);
        Assert.assertFalse(within(me, stutter), "a converter lifted the bound: {5}{U} offered with no mana");
    }

    /** B1's escape hatches: the Urn can turn Mountains into blue, any number of times, so Counterspell {U}{U} with
     *  four Mountains is payable and offered (the colour check is widened by the converter); seven Mountains pay
     *  Chronostutter through it; Vivi Ornitier's "{0}: add X mana" nets mana and keeps no bound. */
    @Test
    public void aManaConverterStillPaysColoursItCanMake() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        card("Urn of Godfire", me, ZoneType.Battlefield);
        for (int i = 0; i < 4; i++) card("Mountain", me, ZoneType.Battlefield);
        Assert.assertTrue(within(me, card("Counterspell", me, ZoneType.Hand)), "UU through the Urn was dropped");
        for (int i = 0; i < 3; i++) card("Mountain", me, ZoneType.Battlefield);
        Assert.assertTrue(within(me, card("Chronostutter", me, ZoneType.Hand)), "{5}{U} through the Urn was dropped");
        Game g2 = bareGame(PhaseType.MAIN1);
        Player me2 = g2.getPlayers().get(0);
        Card vivi = card("Vivi Ornitier", me2, ZoneType.Battlefield);
        vivi.setSickness(false);
        Assert.assertTrue(within(me2, card("Chronostutter", me2, ZoneType.Hand)), "a net-positive ability bound");
    }

    /** The converter guard: a static that reduces ability costs could make a converter's cost less than its output,
     *  so beside one the Urn is not a converter and the bound stays unlimited: Power Artifact on the Urn ({2} less,
     *  Type$ Ability) and Zirda, the Dawnwaker (no Type, abilities you activate). Chronostutter stays offered. */
    @Test
    public void aCostReducerKeepsAConverterUnbounded() {
        for (String reducer : new String[] {"Power Artifact", "Zirda, the Dawnwaker"}) {
            Game g = bareGame(PhaseType.MAIN1);
            Player me = g.getPlayers().get(0);
            Card urn = card("Urn of Godfire", me, ZoneType.Battlefield);
            Card r = card(reducer, me, ZoneType.Battlefield);
            if (reducer.equals("Power Artifact")) r.attachToEntity(urn, null);
            g.getAction().checkStaticAbilities();
            Assert.assertEquals(PlayerControllerLLM.manaUpperBound(me), Integer.MAX_VALUE, "bounded beside " + reducer);
            Assert.assertTrue(within(me, card("Chronostutter", me, ZoneType.Hand)), "dropped beside " + reducer);
        }
    }

    /** Review of ee814323, item 1: an untapper is not a mana ability. Forest with Utopia Sprawl (green) and an
     *  untapped Arbor Elf ("{T}: untap target Forest"): the bound says 2, and while a spell is paid for only mana
     *  abilities can be activated, so Giant Spider {3}{G} is not castable. Each step of the legal line is on the
     *  menu: tap the Forest by hand (2 float), untap it with the Elf, and the Spider is then on the menu and pays
     *  with the pool and the Forest tapped again. */
    @Test
    public void anUntapperLineIsOfferedOneStepAtATime() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card forest = card("Forest", me, ZoneType.Battlefield);
        Card sprawl = card("Utopia Sprawl", me, ZoneType.Battlefield);
        sprawl.setChosenColors(List.of("green"));
        sprawl.attachToEntity(forest, null);
        card("Arbor Elf", me, ZoneType.Battlefield);
        Card spider = card("Giant Spider", me, ZoneType.Hand);
        g.getTriggerHandler().resetActiveTriggers();   // card() adds by a raw zone add: register the Sprawl's trigger
        Assert.assertEquals(PlayerControllerLLM.manaUpperBound(me), 2, "the bound");
        Assert.assertFalse(named(PlayerControllerLLM.enumeratePlayOptions(me, true, true).spells, "Giant Spider"),
                "castable with mana abilities alone");
        String[][] steps = {{"Forest", "Arbor Elf"}, {"Arbor Elf", null}, {"Giant Spider", null}};
        int[] at = {0};
        List<String> menus = new java.util.ArrayList<>();
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 1").on("You have priority", p -> {
            String d = decision(p);
            menus.add(d);
            String[] s = steps[at[0]++];
            for (String l : d.split("\n")) {
                java.util.regex.Matcher m = java.util.regex.Pattern.compile("^\\s*(\\d+)\\) ").matcher(l);
                if (m.find() && l.contains(s[0]) && (s[1] == null || !l.contains(s[1]))) return "CHOICE: " + m.group(1);
            }
            Assert.fail("no option with " + s[0] + ": " + d);
            return null;
        });
        PlayerControllerLLM ctrl = seat(g, model);
        GoldenChecksTest.playAndResolve(ctrl, g, "the Forest tapped by hand");
        Assert.assertTrue(forest.isTapped(), "the Forest not tapped: " + menus.get(0));
        Assert.assertEquals(me.getManaPool().totalMana(), 2, "Forest and Sprawl float");
        Assert.assertFalse(menus.get(0).contains("Giant Spider") && !menus.get(0).contains(PlayerControllerLLM.UNTESTED_PAY_NOTE),
                "the Spider tagged castable at the start: " + menus.get(0));
        GoldenChecksTest.playAndResolve(ctrl, g, "the Elf's untap");
        Assert.assertFalse(forest.isTapped(), "the Elf did not untap the Forest: " + menus.get(1));
        Assert.assertTrue(named(modelMenu(ctrl, me), "Giant Spider"), "payable now, not offered: " + menus);
        GoldenChecksTest.playAndResolve(ctrl, g, "Giant Spider");
        Assert.assertTrue(GoldenChecksTest.has(me, ZoneType.Battlefield, "Giant Spider"), "not cast: " + spider.getZone());
        Assert.assertTrue(forest.isTapped(), "the Forest not tapped again");
        Assert.assertEquals(me.getManaPool().totalMana(), 0, "mana left over");
    }

    /** Review of c74e38d4: "X or less" (cmcLEX) is exact at the most X the announcement allows, so the static is
     *  kept only when a target there is one it names. Agadeem's Awakening beside the rival's Terror of the Peaks,
     *  the seat at 2 life: the Terror is never its target, so its 3-life raise does not apply and the cast is
     *  castable for a model seat (with the static kept it was untested: {B}{B}{B} and 3 life, at 2 life). */
    @Test
    public void aTargetListReadingXOrLessIsCheckedAtTheMostX() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        for (int i = 0; i < 3; i++) card("Zagoth Triome", me, ZoneType.Battlefield);
        card("Terror of the Peaks", rival, ZoneType.Battlefield);
        Card awakening = card("Agadeem's Awakening", me, ZoneType.Hand);
        card("Grizzly Bears", me, ZoneType.Graveyard);
        me.setLife(2, null);
        seat(g, new GoldenChecksTest.Script("CHOICE: 1"));
        Assert.assertTrue(PlayerControllerLLM.targetCostStatics(awakeningSpell(awakening)).isEmpty(),
                "the Terror's static kept for a cmcLEX list that never reaches it");
        Assert.assertTrue(named(PlayerControllerLLM.enumeratePlayOptions(me, true, true).spells, "Agadeem's Awakening"),
                "not castable for a model seat at 2 life");
    }

    /** B2 (sweep fz14 g-fz14, Witch's Vanity {1}{B}; here Walking Corpse, the same cost) with no mana. The opponent's Wolfwillow Haven gives mana to
     *  the enchanted land's controller only, and the seat's own Haven on a tapped Forest cannot fire: neither lifts
     *  the seat's bound. */
    @Test
    public void anAuraManaTriggerThatCannotFireForTheSeatKeepsTheBound() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), opp = g.getPlayers().get(1);
        Card theirs = card("Forest", opp, ZoneType.Battlefield);
        card("Wolfwillow Haven", opp, ZoneType.Battlefield).attachToEntity(theirs, null);
        card("Swamp", me, ZoneType.Battlefield).setTapped(true);
        Card vanity = card("Walking Corpse", me, ZoneType.Hand);
        Assert.assertFalse(within(me, vanity), "the opponent's Wolfwillow Haven lifted the seat's bound");
        Assert.assertEquals(PlayerControllerLLM.manaUpperBound(me), 0, "no mana: the bound is none");
        Card mine = card("Forest", me, ZoneType.Battlefield);
        mine.setTapped(true);
        card("Wolfwillow Haven", me, ZoneType.Battlefield).attachToEntity(mine, null);
        Assert.assertFalse(within(me, vanity), "a Haven on a tapped Forest lifted the bound");
    }

    /** B2's escape hatches: the seat's own Haven on an untapped Forest adds one (Forest and Swamp make three: Centaur
     *  Courser offered, and not without the Haven); Mana Flare gives every player mana and keeps no bound. */
    @Test
    public void anAuraManaTriggerThatCanFireCountsItsMana() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card f = card("Forest", me, ZoneType.Battlefield);
        card("Swamp", me, ZoneType.Battlefield);
        Card courser = card("Centaur Courser", me, ZoneType.Hand);
        Assert.assertFalse(within(me, courser), "three mana from two lands");
        card("Wolfwillow Haven", me, ZoneType.Battlefield).attachToEntity(f, null);
        Assert.assertTrue(within(me, courser), "Forest, Haven and Swamp make {2}{G}: the cast was dropped");
        Game g2 = bareGame(PhaseType.MAIN1);
        Player me2 = g2.getPlayers().get(0);
        card("Mana Flare", g2.getPlayers().get(1), ZoneType.Battlefield);
        Assert.assertTrue(within(me2, card("Centaur Courser", me2, ZoneType.Hand)), "Mana Flare must keep no bound");
    }

    /** Colour (sweep fz10 g-fz29, Infernal Captor {3}{R}; here Hill Giant, the same cost): Coldsteel Heart set to
     *  black makes black only, as the engine reads its "Chosen" (AbilityManaPart.getChosenColor), so with three
     *  Swamps there is no red: not offered. Set to red, it pays the {R}: offered. */
    @Test
    public void aChosenColourSourceMakesItsChosenColourOnly() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card heart = card("Coldsteel Heart", me, ZoneType.Battlefield);
        heart.setChosenColors(List.of("black"));
        for (int i = 0; i < 3; i++) card("Swamp", me, ZoneType.Battlefield);
        Card giant = card("Hill Giant", me, ZoneType.Hand);
        Assert.assertFalse(within(me, giant), "a Heart set to black counted for {R}");
        heart.setChosenColors(List.of("red"));
        Assert.assertTrue(within(me, giant), "a Heart set to red did not pay {R}");
    }

    /** The ability of {@code c} whose API is {@code api}, with {@code me} as its activator. */
    private static forge.game.spellability.SpellAbility abilityOf(Card c, Player me, String api) {
        for (forge.game.spellability.SpellAbility sa : c.getSpellAbilities())
            if (sa.getApi() != null && sa.getApi().name().equals(api)) { sa.setActivatingPlayer(me); return sa; }
        throw new AssertionError(c.getName() + " has no " + api + " ability");
    }

    /** Review of aa13ea93, item 1: {C} floating, an untapped Orzhov Signet, two Plains and Billiard Room ("Combo B
     *  R"). Its "{4}, {T}: Investigate" is payable ({C} into the Signet, the two Plains): the bound added the Room
     *  as one mana but took three off for its own tap (the word Combo counted), leaving 2 < 4. */
    @Test
    public void aComboLandTapsOffWhatItAddedNotThree() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card signet = card("Orzhov Signet", me, ZoneType.Battlefield);
        Card plains = card("Plains", me, ZoneType.Battlefield);
        card("Plains", me, ZoneType.Battlefield);
        Card room = card("Billiard Room", me, ZoneType.Battlefield);
        room.setTapped(false);
        floating(me, signet, forge.card.MagicColor.COLORLESS);
        Assert.assertEquals(PlayerControllerLLM.manaUpperBound(me), 5, "pool 1, Signet net 1, Plains 2, Room 1");
        Assert.assertEquals(PlayerControllerLLM.bestManaOf(room, me), 1, "a Combo land makes one mana");
        Assert.assertEquals(PlayerControllerLLM.bestManaOf(plains, me), 1, "a plain land makes one mana");
        Assert.assertTrue(PlayerControllerLLM.withinManaBound(abilityOf(room, me, "Investigate"), me),
                "{4}, {T}: Investigate dropped: the Room's own tap took off more than it added");
    }

    /** Review of aa13ea93, item 1: Warlord's Elite ({2}{W}, tap two untapped artifacts, creatures and/or lands)
     *  with {W}{W}{W} floating and two Combo duals the only tap candidates: tapping them costs two mana, not six.
     *  With an untapped Signet (the net-output bound: pool 3, Signet 1, duals 1 each), the cast stays offered. */
    @Test
    public void tappingComboLandsForACostTakesOffOneEach() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        card("Billiard Room", me, ZoneType.Battlefield).setTapped(false);
        card("Bloodfell Caves", me, ZoneType.Battlefield).setTapped(false);
        Card elite = card("Warlord's Elite", me, ZoneType.Hand);
        Card src = card("Plains", me, ZoneType.Graveyard);
        floating(me, src, forge.card.MagicColor.WHITE, forge.card.MagicColor.WHITE, forge.card.MagicColor.WHITE);
        forge.game.spellability.SpellAbility sa = elite.getFirstSpellAbility();
        sa.setActivatingPlayer(me);
        Assert.assertEquals(PlayerControllerLLM.leastManaTappedByTapPart(sa.getPayCosts(), sa, me, null), 2,
                "two Combo duals tapped for the cost");
        Assert.assertTrue(within(me, elite), "Warlord's Elite dropped with {W}{W}{W} and two duals to tap");
        card("Orzhov Signet", me, ZoneType.Battlefield);
        Assert.assertEquals(PlayerControllerLLM.manaUpperBound(me), 6, "pool 3, Signet net 1, two duals 1 each");
        Assert.assertEquals(PlayerControllerLLM.leastManaTappedByTapPart(sa.getPayCosts(), sa, me, null), 2,
                "the two least: a dual and the Signet, one each");
        Assert.assertTrue(within(me, elite), "Warlord's Elite dropped: the Combo duals' taps over-subtracted");
    }

    /** Review of aa13ea93, item 2: a static that makes abilities cheaper (Training Grounds) beside an untapped
     *  Signet and pool mana: the net output is unread (the Signet could cost less), so there is no bound. */
    @Test
    public void anAbilityCostReducerLiftsTheNetSourceBound() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card signet = card("Orzhov Signet", me, ZoneType.Battlefield);
        card("Training Grounds", me, ZoneType.Battlefield);
        floating(me, signet, forge.card.MagicColor.WHITE);
        Assert.assertEquals(PlayerControllerLLM.manaUpperBound(me), Integer.MAX_VALUE,
                "a ReduceCost for abilities kept the net-output bound");
    }
}
