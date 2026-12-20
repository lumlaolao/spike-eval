package forge.spike;

import org.testng.Assert;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.AfterClass;
import org.testng.annotations.Test;

import forge.GuiDesktop;
import forge.game.Game;
import forge.game.player.Player;
import forge.gui.GuiBase;
import forge.localinstance.properties.ForgePreferences.FPref;
import forge.model.FModel;

/**
 * Tests for the G8 lookahead primitive ({@link PlayerLookahead}) and the copy mechanism it rests on.
 * The safety properties are pinned here: a preview must not consume the live RNG stream, must not
 * mutate live state, and must be deterministic for a fixed seed.
 */
public class LookaheadProbeTest {
    @BeforeClass
    public void initializeModel() {
        if (GuiBase.getInterface() == null) {
            GuiBase.setInterface(new GuiDesktop());
            FModel.initialize(null, preferences -> {
                preferences.setPref(FPref.LOAD_CARD_SCRIPTS_LAZILY, false);
                preferences.setPref(FPref.UI_LANGUAGE, "en-US");
                return null;
            });
        }
        // The engine patch's predicates are installed by the seat's static initializer; a copy test that runs before any
        // seat is built (alphabetical order) would see Forge's defaults, which no game does.
        try { Class.forName("forge.spike.PlayerControllerLLM"); } catch (ClassNotFoundException e) { throw new AssertionError(e); }
    }

    @AfterClass
    public void clear() { }

    // ---- helpers ------------------------------------------------------------------------------

    private static String libNames(Player p) {
        StringBuilder b = new StringBuilder();
        for (forge.game.card.Card c : p.getCardsIn(forge.game.zone.ZoneType.Library)) {
            if (b.length() > 0) b.append(',');
            b.append(c.getName());
        }
        return b.toString();
    }

    private static Game gameWithLibrary() {
        Game g = SeatObservationTest.bareGame();
        Player me = g.getPlayers().get(0);
        for (String n : new String[] {"Island", "Forest", "Mountain", "Swamp", "Plains", "Island", "Forest"})
            SeatObservationTest.card(n, me, forge.game.zone.ZoneType.Library);
        return g;
    }

    private static forge.game.spellability.SpellAbility spellOn(forge.game.card.Card c) {
        for (forge.game.spellability.SpellAbility s : c.getSpellAbilities()) if (s.isSpell()) return s;
        return null;
    }

    // ---- copy mechanism -----------------------------------------------------------------------

    /** The copy's stack is resolved for the seat's opponent (GameSimulator.resolveStack gives that player a simulating
     *  AI controller). It was player index 1 in every two-player game: for seat B, the seat itself (Commander study,
     *  C2 decision 1). */
    @Test
    public void theCopysStackIsResolvedForTheSeatsOpponentFromEitherSeat() {
        Game g = SeatObservationTest.bareGame();
        for (int i = 0; i < 2; i++) {
            Player seat = g.getPlayers().get(i), opp = g.getPlayers().get(1 - i);
            forge.ai.simulation.GameSimulator sim = new forge.ai.simulation.GameSimulator(
                    new forge.ai.simulation.SimulationController(new forge.ai.simulation.GameStateEvaluator.Score(0)), g, seat, null);
            Player resolver = PlayerLookahead.stackResolver(sim, seat);
            Assert.assertEquals(resolver, sim.getGameCopier().find(opp), "seat " + (i == 0 ? "A" : "B") + "'s opponent");
            Assert.assertNotEquals(resolver, sim.getGameCopier().find(seat), "never the seat itself");
        }
        // A preview as seat B: its Lightning Bolt at seat A resolves on the copy and seat A loses the life.
        Player b = g.getPlayers().get(1), a = g.getPlayers().get(0);
        forge.game.card.Card bolt = SeatObservationTest.card("Lightning Bolt", b, forge.game.zone.ZoneType.Hand);
        SeatObservationTest.card("Mountain", b, forge.game.zone.ZoneType.Battlefield);
        g.getPhaseHandler().devModeSet(forge.game.phase.PhaseType.MAIN1, b);
        forge.game.spellability.SpellAbility s = spellOn(bolt);
        s.setActivatingPlayer(b);
        String report = PlayerLookahead.previewCast(g, b, s, 5L, a.getName());
        Assert.assertTrue(report.contains("life " + a.getLife() + " -> " + (a.getLife() - 3)), "seat B's preview: " + report);
    }

    /** Audit 9, item 3: a Diabolic Edict preview read "lost Llanowar Elves" as fact, though the opponent's pick was
     *  the copy's engine AI's. The result says choices inside the line were the engine's guess. */
    @Test
    public void aPreviewSaysTheEnginesAiMadeTheChoicesInsideTheLine() {
        Game g = SeatObservationTest.bareGame();
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        forge.game.card.Card edict = SeatObservationTest.card("Diabolic Edict", me, forge.game.zone.ZoneType.Hand);
        SeatObservationTest.card("Swamp", me, forge.game.zone.ZoneType.Battlefield);
        SeatObservationTest.card("Swamp", me, forge.game.zone.ZoneType.Battlefield);
        SeatObservationTest.card("Llanowar Elves", rival, forge.game.zone.ZoneType.Battlefield);
        SeatObservationTest.card("Grizzly Bears", rival, forge.game.zone.ZoneType.Battlefield);
        g.getPhaseHandler().devModeSet(forge.game.phase.PhaseType.MAIN1, me);
        forge.game.spellability.SpellAbility s = spellOn(edict);
        s.setActivatingPlayer(me);
        String report = PlayerLookahead.previewCast(g, me, s, 5L, rival.getName());
        Assert.assertTrue(report.contains("left the battlefield"), "the Edict resolved on the copy: " + report);
        Assert.assertTrue(report.contains("engine's AI") && report.contains("a guess"), "the pick is flagged a guess: " + report);
    }

    /** Review of audit 9, item 3: the note was added to every non-land preview, so a vanilla creature's said choices
     *  were the engine AI's though nothing was chosen: it is said only when a copy's controller was asked. */
    @Test
    public void aVanillaCreaturePreviewHasNoEngineChoiceNote() {
        Game g = SeatObservationTest.bareGame();
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        forge.game.card.Card bears = SeatObservationTest.card("Grizzly Bears", me, forge.game.zone.ZoneType.Hand);
        SeatObservationTest.card("Forest", me, forge.game.zone.ZoneType.Battlefield);
        SeatObservationTest.card("Forest", me, forge.game.zone.ZoneType.Battlefield);
        SeatObservationTest.card("Llanowar Elves", rival, forge.game.zone.ZoneType.Battlefield);
        g.getPhaseHandler().devModeSet(forge.game.phase.PhaseType.MAIN1, me);
        forge.game.spellability.SpellAbility s = spellOn(bears);
        s.setActivatingPlayer(me);
        String report = PlayerLookahead.previewCast(g, me, s, 5L, rival.getName());
        Assert.assertTrue(report.startsWith("if you cast Grizzly Bears"), "the preview played: " + report);
        Assert.assertFalse(report.contains("engine's AI"), "nothing was chosen, so no note: " + report);
    }

    /** runs/loop/g16 T8 (2026-10-18): two `simulate` calls failed with "Couldn't map Enroot (151)". Carnivorous
     *  Cultivator enters prepared: an effect remembers a copy of the card in its prepared-spell state that is in no
     *  zone the copier copies, so GameCopier.find threw, in the preview's copy and (g23) in the simulator's own. */
    @Test
    public void aPreparedCardsRememberedSpellDoesNotBreakThePreview() {
        Game g = SeatObservationTest.bareGame();
        forge.game.player.Player me = g.getPlayers().get(0);
        // Entering from hand runs the card's "enters prepared" replacement, as casting it did in g16.
        forge.game.card.Card inHand = SeatObservationTest.card("Carnivorous Cultivator", me, forge.game.zone.ZoneType.Hand);
        forge.game.card.Card cult = g.getAction().moveTo(forge.game.zone.ZoneType.Battlefield, inHand, null, null);
        Assert.assertTrue(cult.isPrepared(), "the fixture prepared the card");
        // g16's state: the effect remembers the prepared spell (Enroot), whose zone is set, but no copied zone holds
        // it. Entering prepared here leaves Enroot in exile, so the fixture takes it out of the exile list the way the
        // game had it; the route the game took to that state is not reproduced yet.
        forge.game.card.Card enroot = null;
        for (forge.game.card.Card c : g.getCardsIn(forge.game.zone.ZoneType.Command))
            for (Object o : c.getRemembered()) if (o instanceof forge.game.card.Card) enroot = (forge.game.card.Card) o;
        Assert.assertNotNull(enroot, "the prepared effect remembers its spell");
        enroot.getZone().remove(enroot);
        Assert.assertNotNull(enroot.getZone(), "its zone is still set");
        // GameCopier is patched (ENGINE-PATCHES.md): the copy is made, every copy, the simulator's internal ones too
        // (runs/loop/g23 failed inside GameStateEvaluator.simulateUpcomingCombatThisTurn).
        Game copy = new forge.ai.simulation.GameCopier(g).makeCopy();
        Assert.assertNotNull(copy);
        Assert.assertTrue(cult.isPrepared(), "the live card is untouched");
    }

    /** The preview's copy must not carry the hidden identity of an opponent's face-down card (a morph on the
     *  battlefield, a foretold card in exile): a preview or the attack outlook played on it would depend on whether
     *  the face-down 2/2 is an Exalted Angel (audit 4, item 4). The seat's own morph keeps its identity. */
    @Test
    public void theCopyCarriesNoHiddenIdentityOfAnOpponentsFaceDownCard() {
        Game g = SeatObservationTest.bareGame();
        forge.game.player.Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        forge.game.card.Card angel = SeatObservationTest.card("Exalted Angel", rival, forge.game.zone.ZoneType.Battlefield);
        angel.turnFaceDown(true);
        forge.game.card.Card saw = SeatObservationTest.card("Saw It Coming", rival, forge.game.zone.ZoneType.Exile);
        saw.setForetold(true);
        saw.turnFaceDown(true);
        saw.addMayLookFaceDownExile(rival);
        forge.game.card.Card mine = SeatObservationTest.card("Exalted Angel", me, forge.game.zone.ZoneType.Battlefield);
        mine.turnFaceDown(true);
        Game copy = new forge.ai.simulation.GameCopier(g).makeCopy();
        forge.game.player.Player copySeat = copy.getPlayers().get(0);
        PlayerLookahead.determinize(copy, copySeat);
        int faceDown = 0;
        for (forge.game.card.Card c : copy.getCardsInGame()) {
            if (!c.isFaceDown()) continue;
            faceDown++;
            String real = c.getState(forge.card.CardStateName.Original).getName();
            if (c.getOwner() == copySeat) Assert.assertEquals(real, "Exalted Angel", "the seat's own morph is its own to know");
            else Assert.assertFalse(real.equals("Exalted Angel") || real.equals("Saw It Coming"),
                    "the copy carries the hidden identity of a face-down " + c.getZone().getZoneType() + " card: " + real);
        }
        Assert.assertEquals(faceDown, 3, "every face-down card stays face down in the copy");
    }

    /** A rival's morph and foretold card, copied as production does (with the live copier): the copy holds the
     *  stand-in, and a nested copy of the copy (the simulator's own) rebuilds the stand-in, not the real card. */
    private static Game rivalFaceDownWorld() {
        Game g = SeatObservationTest.bareGame();
        forge.game.player.Player rival = g.getPlayers().get(1);
        SeatObservationTest.card("Exalted Angel", rival, forge.game.zone.ZoneType.Battlefield).turnFaceDown(true);
        forge.game.card.Card saw = SeatObservationTest.card("Saw It Coming", rival, forge.game.zone.ZoneType.Exile);
        saw.setForetold(true);
        saw.turnFaceDown(true);
        saw.addMayLookFaceDownExile(rival);
        return g;
    }

    @Test
    public void aNestedCopyOfTheLiveCopierCopyRebuildsTheStandIn() {
        Game g = rivalFaceDownWorld();
        SeatObservationTest.card("Thragtusk", g.getPlayers().get(1), forge.game.zone.ZoneType.Library);
        SeatObservationTest.card("Thragtusk", g.getPlayers().get(1), forge.game.zone.ZoneType.Library);
        forge.ai.simulation.GameCopier copier = new forge.ai.simulation.GameCopier(g);
        Game copy = copier.makeCopy();
        Assert.assertTrue(PlayerLookahead.determinize(copy, copy.getPlayers().get(0), 0, java.util.Collections.emptyMap(), copier));
        for (Game x : new Game[] {copy, new forge.ai.simulation.GameCopier(copy).makeCopy()}) {
            int standIns = 0;
            for (forge.game.card.Card c : x.getPlayers().get(1).getCardsIn(forge.game.zone.ZoneType.Library)) {
                Assert.assertEquals(c.getName(), PlayerLookahead.HIDDEN_CARD_NAME, "a library card in " + (x == copy ? "the copy" : "the nested copy"));
                Assert.assertEquals(c.getPaperCard().getName(), PlayerLookahead.HIDDEN_CARD_NAME);
                Assert.assertTrue(c.getSpellAbilities().isEmpty() && c.getTriggers().isEmpty(), "the stand-in has abilities");
            }
            Assert.assertEquals(x.getPlayers().get(1).getCardsIn(forge.game.zone.ZoneType.Library).size(), 2);
            for (forge.game.card.Card c : x.getCardsInGame()) {
                if (c.getOwner() != x.getPlayers().get(1) || !c.isFaceDown()) continue;
                String real = c.getState(forge.card.CardStateName.Original).getName();
                Assert.assertEquals(real, "Unknown face-down card", "a face-down " + c.getZone().getZoneType() + " card");
                Assert.assertEquals(c.getPaperCard().getName(), "Unknown face-down card");
                standIns++;
            }
            Assert.assertEquals(standIns, 2, "both face-down cards are stand-ins in " + (x == copy ? "the copy" : "the nested copy"));
        }
    }

    /** When the paper-card swap fails, the copy may still rebuild the real card: the preview is refused. */
    @Test
    public void aFailedPaperCardSwapRefusesThePreview() {
        Game g = rivalFaceDownWorld();
        Player me = g.getPlayers().get(0);
        forge.game.spellability.SpellAbility drop =
                landAbility(SeatObservationTest.card("Mountain", me, forge.game.zone.ZoneType.Hand), me);
        Assert.assertNotNull(drop, "fixture: no land-play ability on Mountain");
        forge.ai.simulation.GameCopier copier = new forge.ai.simulation.GameCopier(g);
        Game copy = copier.makeCopy();
        String field = PlayerLookahead.paperCardField;
        PlayerLookahead.paperCardField = "noSuchField";
        try {
            Assert.assertFalse(PlayerLookahead.determinize(copy, copy.getPlayers().get(0), 0, java.util.Collections.emptyMap(), copier),
                    "the paper-card swap failed and the copy was still offered for a preview");
            String report = PlayerLookahead.previewLine(g, me, java.util.Arrays.asList(drop), 5L, null);
            Assert.assertEquals(report, "(preview unavailable)", "the preview ran on a copy whose swap failed");
        } finally { PlayerLookahead.paperCardField = field; }
    }

    /** The seat's own foretold card keeps its identity in the copy (the engine lets its owner look at it). */
    @Test
    public void theSeatsOwnForetoldCardKeepsItsIdentityInTheCopy() {
        Game g = SeatObservationTest.bareGame();
        forge.game.player.Player me = g.getPlayers().get(0);
        forge.game.card.Card saw = SeatObservationTest.card("Saw It Coming", me, forge.game.zone.ZoneType.Exile);
        saw.setForetold(true);
        saw.turnFaceDown(true);
        saw.addMayLookFaceDownExile(me);
        forge.ai.simulation.GameCopier copier = new forge.ai.simulation.GameCopier(g);
        Game copy = copier.makeCopy();
        PlayerLookahead.determinize(copy, copy.getPlayers().get(0), 0, java.util.Collections.emptyMap(), copier);
        forge.game.card.Card c = copier.find(saw);
        Assert.assertTrue(c.isFaceDown() && c.isForetold(), "the seat's foretold card stays foretold and face down");
        Assert.assertEquals(c.getState(forge.card.CardStateName.Original).getName(), "Saw It Coming",
                "the seat's own foretold card is its own to know");
    }

    /** An opponent's foretold card is an unknown card in the copy: no name, no foretell cost to cast it by. */
    @Test
    public void anOpponentsForetoldCardIsNeutralInTheCopy() {
        Game g = SeatObservationTest.bareGame();
        forge.game.player.Player rival = g.getPlayers().get(1);
        forge.game.card.Card saw = SeatObservationTest.card("Saw It Coming", rival, forge.game.zone.ZoneType.Exile);
        saw.setForetold(true);
        saw.turnFaceDown(true);
        saw.addMayLookFaceDownExile(rival);
        forge.ai.simulation.GameCopier copier = new forge.ai.simulation.GameCopier(g);
        Game copy = copier.makeCopy();
        PlayerLookahead.determinize(copy, copy.getPlayers().get(0), 0, java.util.Collections.emptyMap(), copier);
        forge.game.card.Card c = copier.find(saw);
        Assert.assertTrue(c.isFaceDown() && c.isInZone(forge.game.zone.ZoneType.Exile), "still face down in exile");
        Assert.assertNotEquals(c.getState(forge.card.CardStateName.Original).getName(), "Saw It Coming",
                "the copy names the opponent's foretold card");
        Assert.assertNotEquals(c.getPaperCard().getName(), "Saw It Coming", "a nested copy would rebuild the real card");
        for (forge.game.spellability.SpellAbility sa : c.getAllSpellAbilities())
            Assert.assertFalse(sa.isAlternativeCost(forge.game.spellability.AlternativeCost.Foretold),
                    "the opponent's foretold card keeps its foretell cost in the copy: " + sa);
    }

    /** The public facts of an opponent's morph survive: a face-down 2/2 creature, tapped, its counters, its
     *  controller; it cannot be turned face up; and the simulator's own nested copy rebuilds the stand-in. */
    @Test
    public void anOpponentsMorphKeepsItsPublicFactsAndStaysNeutralInANestedCopy() {
        Game g = SeatObservationTest.bareGame();
        forge.game.player.Player rival = g.getPlayers().get(1);
        forge.game.card.Card angel = SeatObservationTest.card("Exalted Angel", rival, forge.game.zone.ZoneType.Battlefield);
        angel.turnFaceDown(true);
        angel.setTapped(true);
        angel.addCounterInternal(forge.game.card.CounterEnumType.P1P1, 1, rival, false, null, null);
        forge.ai.simulation.GameCopier copier = new forge.ai.simulation.GameCopier(g);
        Game copy = copier.makeCopy();
        PlayerLookahead.determinize(copy, copy.getPlayers().get(0), 0, java.util.Collections.emptyMap(), copier);
        forge.game.card.Card c = copier.find(angel);
        Assert.assertTrue(c.isFaceDown() && c.isCreature() && c.isInZone(forge.game.zone.ZoneType.Battlefield));
        Assert.assertTrue(c.isTapped(), "the morph's tapped state was lost");
        Assert.assertEquals(c.getCounters(forge.game.card.CounterEnumType.P1P1), 1, "the morph's counter was lost");
        Assert.assertEquals(c.getNetPower(), 3, "a face-down 2/2 with a +1/+1 counter");
        Assert.assertEquals(c.getController(), copy.getPlayers().get(1), "the morph changed controller");
        for (forge.game.spellability.SpellAbility sa : c.getAllSpellAbilities())
            Assert.assertFalse(sa.isTurnFaceUp(), "the copy's opponent can still turn the morph face up: " + sa);
        Assert.assertNotEquals(c.getState(forge.card.CardStateName.Original).getName(), "Exalted Angel");
        Game nested = new forge.ai.simulation.GameCopier(copy).makeCopy();
        int faceDown = 0;
        for (forge.game.card.Card n : nested.getCardsIn(forge.game.zone.ZoneType.Battlefield)) {
            if (!n.isFaceDown()) continue;
            faceDown++;
            Assert.assertNotEquals(n.getState(forge.card.CardStateName.Original).getName(), "Exalted Angel",
                    "the simulator's nested copy rebuilt the real card");
            Assert.assertTrue(n.isTapped() && n.isCreature(), "the nested copy lost the stand-in's public state");
        }
        Assert.assertEquals(faceDown, 1, "the nested copy keeps the face-down creature");
    }

    @Test
    public void gameCopierBehaviorProbe() {
        Game g = SeatObservationTest.bareGame();
        Game copy = new forge.ai.simulation.GameCopier(g).makeCopy();
        Assert.assertNotNull(copy);
        Assert.assertNotSame(copy, g, "GameCopier returned the live game itself");
        Assert.assertNotSame(copy.getPlayers().get(0), g.getPlayers().get(0),
                "copy aliases a live player -- simulation would mutate the real game");
    }

    /** The safety property: a preview must not consume the live RNG stream or mutate live state. */
    @Test
    public void copyForPreviewDoesNotTouchLiveRngOrState() {
        Game g = gameWithLibrary();
        Player me = g.getPlayers().get(0);
        int lifeBefore = me.getLife();
        String libBefore = libNames(me);

        forge.util.MyRandom.setRandom(new java.util.Random(42));
        PlayerLookahead.copyForPreview(g, 1234L);
        int afterPreview = forge.util.MyRandom.getRandom().nextInt();

        forge.util.MyRandom.setRandom(new java.util.Random(42));
        int noPreview = forge.util.MyRandom.getRandom().nextInt();

        Assert.assertEquals(afterPreview, noPreview, "preview consumed the LIVE RNG stream");
        Assert.assertEquals(me.getLife(), lifeBefore, "preview mutated live life total");
        Assert.assertEquals(libNames(me), libBefore, "preview shuffled the LIVE library");
    }

    @Test
    public void copyForPreviewIsDistinctAndDeterministic() {
        Game g = gameWithLibrary();
        Game c1 = PlayerLookahead.copyForPreview(g, 7L);
        Game c2 = PlayerLookahead.copyForPreview(g, 7L);
        Assert.assertNotNull(c1);
        Assert.assertNotSame(c1, g);
        Assert.assertNotSame(c1.getPlayers().get(0), g.getPlayers().get(0), "copy aliases a live player");
        Assert.assertEquals(libNames(c1.getPlayers().get(0)), libNames(c2.getPlayers().get(0)),
                "determinization is not deterministic for a fixed seed");
        Assert.assertEquals(PlayerLookahead.publicDelta(g.getPlayers().get(0), g.getPlayers().get(0)), "no change");
    }

    // ---- the preview --------------------------------------------------------------------------

    /** A non-targeting spell resolves on the copy and its public delta is reported, live untouched. */
    @Test
    public void previewCastResolvesANonTargetingSpellWithoutTouchingTheLiveGame() {
        Game g = SeatObservationTest.bareGame();
        Player me = g.getPlayers().get(0), opp = g.getPlayers().get(1);
        for (int i = 0; i < 2; i++) SeatObservationTest.card("Mountain", me, forge.game.zone.ZoneType.Battlefield);
        forge.game.card.Card pyro = SeatObservationTest.card("Pyroclasm", me, forge.game.zone.ZoneType.Hand);
        forge.game.card.Card theirs = SeatObservationTest.card("Elite Vanguard", opp, forge.game.zone.ZoneType.Battlefield);
        forge.game.spellability.SpellAbility sa = spellOn(pyro);
        Assert.assertNotNull(sa, "fixture: no spell ability on Pyroclasm");
        Assert.assertFalse(sa.usesTargeting(), "fixture: Pyroclasm should not target");

        String report = PlayerLookahead.previewCast(g, me, sa, 5L);
        System.out.println("[LOOKAHEAD] " + report);
        Assert.assertTrue(report.contains("Pyroclasm"), report);
        Assert.assertTrue(report.contains("board 1 -> 0"), "the doomed creature was not reported: " + report);
        // The LIVE game is untouched: the opponent's creature is still there and still alive.
        Assert.assertEquals(opp.getCardsIn(forge.game.zone.ZoneType.Battlefield).size(), 1);
        Assert.assertTrue(theirs.isInZone(forge.game.zone.ZoneType.Battlefield));
    }

    /** runs/compare: after Palace Jailer's monarchy changed hands, every preview failed with
     *  "Couldn't map The Monarch" (the engine leaves the old monarch's effect card a stale zone). */
    @Test
    public void aPreviewWorksAfterTheMonarchyChangedHands() {
        Game g = SeatObservationTest.bareGame();
        Player me = g.getPlayers().get(0), opp = g.getPlayers().get(1);
        for (int i = 0; i < 2; i++) SeatObservationTest.card("Mountain", me, forge.game.zone.ZoneType.Battlefield);
        forge.game.card.Card pyro = SeatObservationTest.card("Pyroclasm", me, forge.game.zone.ZoneType.Hand);
        SeatObservationTest.card("Elite Vanguard", opp, forge.game.zone.ZoneType.Battlefield);
        me.createMonarchEffect("CN2");
        me.removeMonarchEffect();
        opp.createMonarchEffect("CN2");
        String report = PlayerLookahead.previewCast(g, me, spellOn(pyro), 5L);
        Assert.assertFalse(report.contains("preview failed"), report);
        Assert.assertTrue(report.contains("board 1 -> 0"), report);
        PlayerLookahead.StaleEffectCards again = PlayerLookahead.StaleEffectCards.park(g);
        Assert.assertEquals(again.size(), 1, "the live stale pointer was put back after the preview");
        again.restore();
    }

    /**
     * The defect behind every failed preview of the Mardu games (runs/lines/ctl/native-lookahead: 16
     * of 16 spell previews; 104 of 104 on loopback): a characteristic-defining card in a SIDEBOARD
     * has a static effect the engine's copier cannot map, because it does not copy that zone.
     */
    @Test
    public void aSideboardCardWithACharacteristicDefiningAbilityDoesNotBreakThePreview() throws Exception {
        Game g = SeatObservationTest.bareGame();
        Player me = g.getPlayers().get(0), opp = g.getPlayers().get(1);
        for (int i = 0; i < 2; i++) SeatObservationTest.card("Mountain", me, forge.game.zone.ZoneType.Battlefield);
        forge.game.card.Card pyro = SeatObservationTest.card("Pyroclasm", me, forge.game.zone.ZoneType.Hand);
        SeatObservationTest.card("Elite Vanguard", opp, forge.game.zone.ZoneType.Battlefield);
        SeatObservationTest.card("Barrowgoyf", opp, forge.game.zone.ZoneType.Sideboard);
        SeatObservationTest.card("Barrowgoyf", me, forge.game.zone.ZoneType.Sideboard);
        g.getAction().checkStaticAbilities();

        // The fixture reproduces the engine defect. If this stops throwing, the engine was fixed and
        // PlayerLookahead.UncopiedEffects can be deleted.
        try {
            new forge.ai.simulation.GameCopier(g).makeCopy();
            Assert.fail("the engine copier now handles a sideboard CDA card: remove the workaround");
        } catch (RuntimeException e) {
            Assert.assertTrue(String.valueOf(e.getMessage()).contains("Couldn't map Barrowgoyf"), String.valueOf(e));
        }

        java.util.Map<Object, Object> table = PlayerLookahead.UncopiedEffects.tableOf(g);
        java.util.List<Object> keysBefore = new java.util.ArrayList<>(table.keySet());
        java.util.List<Object> valuesBefore = new java.util.ArrayList<>(table.values());
        Assert.assertTrue(keysBefore.size() >= 2, "fixture: no static effects for the sideboard cards");

        String report = PlayerLookahead.previewCast(g, me, spellOn(pyro), 5L);
        Assert.assertFalse(report.contains("preview failed"), report);
        Assert.assertTrue(report.contains("board 1 -> 0"), report);
        Assert.assertNotNull(PlayerLookahead.copyForPreview(g, 5L));

        // The live table is exactly what it was: same objects, same order.
        java.util.List<Object> keysAfter = new java.util.ArrayList<>(table.keySet()), valuesAfter = new java.util.ArrayList<>(table.values());
        Assert.assertEquals(keysAfter.size(), keysBefore.size());
        for (int i = 0; i < keysBefore.size(); i++) {
            Assert.assertSame(keysAfter.get(i), keysBefore.get(i), "effect order changed at " + i);
            Assert.assertSame(valuesAfter.get(i), valuesBefore.get(i));
        }
        PlayerLookahead.UncopiedEffects parked = PlayerLookahead.UncopiedEffects.park(g);
        Assert.assertEquals(parked.parked, 2, "both sideboard effects are parked");
        Assert.assertEquals(table.size(), keysBefore.size() - 2);
        parked.restore();
        Assert.assertEquals(new java.util.ArrayList<>(table.keySet()), keysBefore);
    }

    private static forge.game.spellability.SpellAbility abilityOn(forge.game.card.Card c, Player activator) {
        for (forge.game.spellability.SpellAbility s : c.getSpellAbilities()) {
            if (s.isActivatedAbility() && !s.isManaAbility()) { s.setActivatingPlayer(activator); return s; }
        }
        return null;
    }

    private static forge.game.spellability.SpellAbility landAbility(forge.game.card.Card c, Player activator) {
        for (forge.game.spellability.SpellAbility s : c.getAllPossibleAbilities(activator, false)) {
            if (s.isLandAbility()) { s.setActivatingPlayer(activator); return s; }
        }
        return null;
    }

    /**
     * A previewed line may START with a land drop. The seat asked for exactly this and was refused:
     * runs/loop/g02 turn 6, `simulate {"option":4,"then":[3]}` on a menu whose 4 was "PLAY LAND
     * Wasteland" and 3 was Stoneforge Mystic's ability, answered "`option` must be the number of a
     * CAST or ACTIVATE option (1..3)"; 13 of the 92 preview requests in runs/lines/ctl2/native-lookahead
     * named a PLAY LAND option and all 13 were refused. The land resolves on the copy, so a later step
     * the land pays for is castable there.
     */
    @Test
    public void aLineThatStartsWithALandDropIsPreviewed() {
        Game g = SeatObservationTest.bareGame();
        Player me = g.getPlayers().get(0), opp = g.getPlayers().get(1);
        forge.game.card.Card mountain = SeatObservationTest.card("Mountain", me, forge.game.zone.ZoneType.Hand);
        forge.game.card.Card bolt = SeatObservationTest.card("Lightning Bolt", me, forge.game.zone.ZoneType.Hand);
        forge.game.spellability.SpellAbility drop = landAbility(mountain, me);
        Assert.assertNotNull(drop, "fixture: no land-play ability on Mountain");
        forge.game.spellability.SpellAbility s = spellOn(bolt);
        Assert.assertNotNull(s);
        s.setActivatingPlayer(me);   // as a real menu option carries it
        int life = opp.getLife();

        String report = PlayerLookahead.previewLine(g, me, java.util.Arrays.asList(drop, s), 5L, null);
        System.out.println("[LOOKAHEAD] " + report);
        Assert.assertTrue(report.startsWith("if you play Mountain"), report);
        Assert.assertTrue(report.contains("entered the battlefield: Mountain"), report);
        Assert.assertTrue(report.contains("then cast Lightning Bolt"), report);
        Assert.assertTrue(report.contains("life " + life + " -> " + (life - 3)), report);
        // Live game untouched: the land is still in hand, nobody lost life, the ability has no target left.
        Assert.assertTrue(mountain.isInZone(forge.game.zone.ZoneType.Hand));
        Assert.assertEquals(opp.getLife(), life);
        Assert.assertTrue(s.getTargets() == null || s.getTargets().isEmpty());
    }

    /** Review M3: previewing a Pathway's back face played the front on the copy and named it so. */
    @Test
    public void aPathwaysBackFaceIsPreviewedAsTheBackFace() {
        Game g = SeatObservationTest.bareGame();
        Player me = g.getPlayers().get(0);
        forge.game.card.Card path = SeatObservationTest.card("Brightclimb Pathway", me, forge.game.zone.ZoneType.Hand);
        forge.game.spellability.SpellAbility back = null;
        for (forge.game.spellability.SpellAbility s : path.getAllPossibleAbilities(me, true))
            if (s.isLandAbility() && "Grimclimb Pathway".equals(s.getCardState().getName())) back = s;
        Assert.assertNotNull(back, "fixture: no back-face land ability");
        back.setActivatingPlayer(me);
        String report = PlayerLookahead.previewLine(g, me, java.util.Arrays.asList(back), 5L, null);
        Assert.assertTrue(report.startsWith("if you play Grimclimb Pathway"), report);
        Assert.assertTrue(report.contains("entered the battlefield: Grimclimb Pathway"), report);
    }

    /**
     * v2: an activated ability is previewed. In runs/lines/ctl/native-lookahead 19 of the seat's 38
     * preview requests were for one (Goblin Bombardment, a planeswalker) and every one was refused.
     * The report names what left the battlefield, because "board 3 -> 2" hides the whole point.
     */
    @Test
    public void anActivatedAbilityWithASacrificeCostIsPreviewed() {
        Game g = SeatObservationTest.bareGame();
        Player me = g.getPlayers().get(0), opp = g.getPlayers().get(1);
        forge.game.card.Card bombardment = SeatObservationTest.card("Goblin Bombardment", me, forge.game.zone.ZoneType.Battlefield);
        forge.game.card.Card fodder = SeatObservationTest.card("Elite Vanguard", me, forge.game.zone.ZoneType.Battlefield);
        forge.game.spellability.SpellAbility sa = abilityOn(bombardment, me);
        Assert.assertNotNull(sa, "fixture: no activated ability on Goblin Bombardment");
        int lifeBefore = opp.getLife();

        String report = PlayerLookahead.previewCast(g, me, sa, 5L, opp.getName());
        System.out.println("[LOOKAHEAD] " + report);
        Assert.assertTrue(report.startsWith("if you activate Goblin Bombardment"), report);
        Assert.assertTrue(report.contains("left the battlefield: Elite Vanguard"), report);
        Assert.assertTrue(report.contains("life " + lifeBefore + " -> " + (lifeBefore - 1)), report);
        Assert.assertTrue(report.contains("in the real play YOU choose"), "the engine-paid sacrifice must be flagged: " + report);
        // Live game untouched: the creature is still there, nobody lost life, the option has no targets left on it.
        Assert.assertTrue(fodder.isInZone(forge.game.zone.ZoneType.Battlefield));
        Assert.assertEquals(opp.getLife(), lifeBefore);
        Assert.assertTrue(sa.getTargets() == null || sa.getTargets().isEmpty());
    }

    @Test
    public void aTapAbilityAndAManaAbilityArePreviewed() {
        Game g = SeatObservationTest.bareGame();
        Player me = g.getPlayers().get(0), opp = g.getPlayers().get(1);
        forge.game.card.Card pinger = SeatObservationTest.card("Prodigal Pyromancer", me, forge.game.zone.ZoneType.Battlefield);
        pinger.setSickness(false);
        forge.game.card.Card theirs = SeatObservationTest.card("Elite Vanguard", opp, forge.game.zone.ZoneType.Battlefield);
        String report = PlayerLookahead.previewCast(g, me, abilityOn(pinger, me), 5L, "Elite Vanguard");
        System.out.println("[LOOKAHEAD] " + report);
        Assert.assertTrue(report.startsWith("if you activate Prodigal Pyromancer [assuming target: Elite Vanguard]"), report);
        Assert.assertTrue(report.contains("left the battlefield: Elite Vanguard"), report);
        Assert.assertFalse(report.contains("YOU choose"), "no sacrifice in this cost: " + report);
        Assert.assertTrue(theirs.isInZone(forge.game.zone.ZoneType.Battlefield));
        Assert.assertFalse(pinger.isTapped(), "the live permanent must not be tapped by a preview");

        // A mana ability is an ACTIVATE option of the menu and is previewed too: the seat asked for "cast Heritage
        // Druid, cast Heritage Druid, then tap Gaea's Cradle" and was refused the whole line (runs/loop/g10 turn 6,
        // `simulate {"option":2,"then":[4,6]}`). Its effect is the mana it adds, which the report shows.
        forge.game.card.Card forest = SeatObservationTest.card("Forest", me, forge.game.zone.ZoneType.Battlefield);
        forge.game.spellability.SpellAbility mana = null;
        for (forge.game.spellability.SpellAbility s : forest.getAllPossibleAbilities(me, false)) if (s.isManaAbility()) mana = s;
        Assert.assertNotNull(mana, "fixture: no mana ability on a Forest");
        String tapped = PlayerLookahead.previewLine(g, me, java.util.Arrays.asList(mana), 5L, null);
        Assert.assertTrue(tapped.startsWith("if you activate Forest: you mana pool empty -> {G:1}"), tapped);
        Assert.assertFalse(forest.isTapped(), "the live Forest must not be tapped by a preview");
        Assert.assertTrue(me.getManaPool().isEmpty(), "the live pool must not be filled by a preview");
    }

    /** A line: two plays on one copy. With mana for both, both happen; with mana for one, the preview
     *  says the second could not be paid for, which is the sequencing answer the seat is asking for. */
    @Test
    public void aLineOfTwoPlaysIsPreviewedOnOneCopyAndStopsWhereTheManaRunsOut() {
        for (int lands = 1; lands <= 2; lands++) {
            Game g = SeatObservationTest.bareGame();
            Player me = g.getPlayers().get(0), opp = g.getPlayers().get(1);
            for (int i = 0; i < lands; i++) SeatObservationTest.card("Mountain", me, forge.game.zone.ZoneType.Battlefield);
            forge.game.card.Card b1 = SeatObservationTest.card("Lightning Bolt", me, forge.game.zone.ZoneType.Hand);
            forge.game.card.Card b2 = SeatObservationTest.card("Lightning Bolt", me, forge.game.zone.ZoneType.Hand);
            int life = opp.getLife();
            forge.game.spellability.SpellAbility s1 = spellOn(b1), s2 = spellOn(b2);
            s1.setActivatingPlayer(me);   // as a real menu option carries it
            s2.setActivatingPlayer(me);
            String report = PlayerLookahead.previewLine(g, me, java.util.Arrays.asList(s1, s2), 5L, opp.getName());
            System.out.println("[LOOKAHEAD] lands=" + lands + ": " + report);
            if (lands == 2) {
                Assert.assertTrue(report.startsWith("if you cast Lightning Bolt [assuming target: " + opp.getName() + "], then cast Lightning Bolt"), report);
                Assert.assertTrue(report.contains("life " + life + " -> " + (life - 6)), report);
                Assert.assertFalse(report.contains("could NOT"), report);
            } else {
                Assert.assertTrue(report.contains("life " + life + " -> " + (life - 3)), report);
                Assert.assertTrue(report.contains("could NOT pay for or play Lightning Bolt"), report);
                Assert.assertTrue(report.contains("hand 2 -> 1"), "the unpaid second spell must not be reported as gone from hand: " + report);
            }
            Assert.assertEquals(opp.getLife(), life, "the live game is untouched");
            Assert.assertEquals(me.getCardsIn(forge.game.zone.ZoneType.Hand).size(), 2);
            for (forge.game.card.Card c : me.getCardsIn(forge.game.zone.ZoneType.Battlefield)) Assert.assertFalse(c.isTapped());
        }
        Game g = SeatObservationTest.bareGame();
        Player me = g.getPlayers().get(0);
        forge.game.spellability.SpellAbility s = spellOn(SeatObservationTest.card("Lightning Bolt", me, forge.game.zone.ZoneType.Hand));
        // No length cap any more (it was 3): a long line is refused only for naming an option twice.
        Assert.assertTrue(PlayerLookahead.previewLine(g, me, java.util.Arrays.asList(s, s, s, s), 5L, null).startsWith("(a line names each option once"));
        // Seen on loopback: the same option twice was reported as two casts with one card's worth of change.
        Assert.assertTrue(PlayerLookahead.previewLine(g, me, java.util.Arrays.asList(s, s), 5L, null).startsWith("(a line names each option once"));
    }

    /** g33 turn 2 (2026-10-28, eval/testdata/demo/g33-simulate.jsonl): with Tundra, Black Lotus and Mox Ruby untapped,
     *  "Bilbo, then Time Walk" (1U each) came back "could NOT pay for or play Time Walk", and the other order the same,
     *  though the board makes 5 mana, 4 of it blue. The copy's seat pays as Forge's AI, whose BlackLotus logic spends
     *  Lotus only on a spell of mana value 4 or more. The copy's seat is the harness seat, so it pays by the rules
     *  only: both orders are paid. */
    @Test
    public void blackLotusPaysForACheapSpellOnTheCopy() {
        for (boolean bilboFirst : new boolean[] {true, false}) {
            Game g = SeatObservationTest.bareGame();
            Player me = g.getPlayers().get(0);
            SeatObservationTest.card("Tundra", me, forge.game.zone.ZoneType.Battlefield);
            forge.game.card.Card lotus = SeatObservationTest.card("Black Lotus", me, forge.game.zone.ZoneType.Battlefield);
            SeatObservationTest.card("Mox Ruby", me, forge.game.zone.ZoneType.Battlefield);
            forge.game.spellability.SpellAbility bilbo = spellOn(SeatObservationTest.card("Bilbo, Thief in the Night", me, forge.game.zone.ZoneType.Hand));
            forge.game.spellability.SpellAbility walk = spellOn(SeatObservationTest.card("Time Walk", me, forge.game.zone.ZoneType.Hand));
            bilbo.setActivatingPlayer(me);   // as a real menu option carries it
            walk.setActivatingPlayer(me);
            String report = PlayerLookahead.previewLine(g, me,
                    bilboFirst ? java.util.Arrays.asList(bilbo, walk) : java.util.Arrays.asList(walk, bilbo), 5L, null);
            Assert.assertFalse(report.contains("could NOT"), "the board pays for both: " + report);
            Assert.assertTrue(report.contains("then cast " + (bilboFirst ? "Time Walk" : "Bilbo, Thief in the Night")), report);
            Assert.assertTrue(lotus.isInZone(forge.game.zone.ZoneType.Battlefield) && !lotus.isTapped(),
                    "the live Lotus is untouched by a preview");
        }
    }

    /** The copy's seat is a harness seat for every use of the engine patch's predicate, not only Black Lotus: here the
     *  lethal-tap-damage source (RP_017). At 1 life City of Brass is the only source for Lightning Bolt; Forge's AI
     *  skips it, so the copy read "preview unavailable" where the live seat pays. */
    @Test
    public void aSourceWhoseTapDamageIsLethalPaysOnTheCopy() {
        Game g = SeatObservationTest.bareGame();
        Player me = g.getPlayers().get(0);
        me.setLife(1, null);
        SeatObservationTest.card("City of Brass", me, forge.game.zone.ZoneType.Battlefield);
        forge.game.spellability.SpellAbility bolt = spellOn(SeatObservationTest.card("Lightning Bolt", me, forge.game.zone.ZoneType.Hand));
        bolt.setActivatingPlayer(me);
        String report = PlayerLookahead.previewCast(g, me, bolt, 5L);
        Assert.assertTrue(report.startsWith("if you cast Lightning Bolt") && !report.contains("could NOT"),
                "City of Brass pays for the Bolt: " + report);
    }

    private static forge.game.spellability.SpellAbility activatedOn(forge.game.card.Card c, String text) {
        for (forge.game.spellability.SpellAbility s : c.getSpellAbilities())
            if (s.isActivatedAbility() && !s.isManaAbility() && s.getDescription().contains(text)) return s;
        return null;
    }

    /** #432: the copy's seat takes every use of the predicate, as the live seat does. A pump instant on the only
     *  creature, which is also the only mana source (Forge's AI never taps the target for mana), is paid on the copy. */
    @Test
    public void aPumpSpellMayTapItsTargetForManaOnTheCopy() {
        Game g = SeatObservationTest.bareGame();
        Player me = g.getPlayers().get(0);
        forge.game.card.Card elves = SeatObservationTest.card("Llanowar Elves", me, forge.game.zone.ZoneType.Battlefield);
        elves.setSickness(false);
        forge.game.spellability.SpellAbility growth = spellOn(SeatObservationTest.card("Giant Growth", me, forge.game.zone.ZoneType.Hand));
        growth.setActivatingPlayer(me);
        String report = PlayerLookahead.previewCast(g, me, growth, 5L);
        Assert.assertTrue(report.startsWith("if you cast Giant Growth") && !report.contains("could NOT"),
                "the Elves pay for the pump aimed at them: " + report);
        Assert.assertFalse(elves.isTapped(), "the live Elves is untouched by a preview");
    }

    /** #432: Disenchant on a Lotus Petal paid by sacrificing that Petal (a "not a good idea" skip of Forge's AI) is
     *  paid on the copy. */
    @Test
    public void aSpellMayBePaidBySacrificingItsOwnTargetOnTheCopy() {
        Game g = SeatObservationTest.bareGame();
        Player me = g.getPlayers().get(0);
        SeatObservationTest.card("Plains", me, forge.game.zone.ZoneType.Battlefield);
        forge.game.card.Card petal = SeatObservationTest.card("Lotus Petal", me, forge.game.zone.ZoneType.Battlefield);
        forge.game.spellability.SpellAbility disenchant = spellOn(SeatObservationTest.card("Disenchant", me, forge.game.zone.ZoneType.Hand));
        disenchant.setActivatingPlayer(me);
        String report = PlayerLookahead.previewCast(g, me, disenchant, 5L);
        Assert.assertTrue(report.startsWith("if you cast Disenchant") && !report.contains("could NOT"),
                "the Plains and the Petal pay for Disenchant aimed at the Petal: " + report);
        Assert.assertTrue(petal.isInZone(forge.game.zone.ZoneType.Battlefield), "the live Petal is untouched by a preview");
    }

    /** #432: Basalt Monolith's "{3}: Untap" (AIManaPref NotSameCard) is paid with the Monolith on the copy. */
    @Test
    public void aMonolithMayPayToUntapItselfOnTheCopy() {
        Game g = SeatObservationTest.bareGame();
        Player me = g.getPlayers().get(0);
        forge.game.card.Card monolith = SeatObservationTest.card("Basalt Monolith", me, forge.game.zone.ZoneType.Battlefield);
        forge.game.spellability.SpellAbility untap = activatedOn(monolith, "Untap this artifact");
        Assert.assertNotNull(untap, "the Monolith has its untap ability");
        untap.setActivatingPlayer(me);
        String report = PlayerLookahead.previewCast(g, me, untap, 5L);
        Assert.assertFalse(report.contains("could NOT") || report.contains("unavailable"), "the Monolith pays to untap itself: " + report);
    }

    /** #432: a cost Forge's AI reshapes to avoid an effect (Court Hussar wants {W}), and a Phyrexian hint (Gut Shot's
     *  AIPhyrexianPayment), are payable on the copy as on the live seat. */
    @Test
    public void aCostIsNotReshapedToAvoidAnEffectOnTheCopy() {
        Game g = SeatObservationTest.bareGame();
        Player me = g.getPlayers().get(0);
        for (int i = 0; i < 3; i++) SeatObservationTest.card("Island", me, forge.game.zone.ZoneType.Battlefield);
        forge.game.spellability.SpellAbility hussar = spellOn(SeatObservationTest.card("Court Hussar", me, forge.game.zone.ZoneType.Hand));
        hussar.setActivatingPlayer(me);
        String report = PlayerLookahead.previewCast(g, me, hussar, 5L);
        Assert.assertTrue(report.startsWith("if you cast Court Hussar") && !report.contains("could NOT"), "three Islands pay: " + report);
    }

    /** The steering side of the reshape on the copy: with a Plains and three Islands the {W} that keeps Court Hussar is
     *  payable, so the copy's payment taps the Plains, as the live seat's does, and the drawback
     *  (sacrifice unless {W} was spent) does not strike. */
    @Test
    public void aDrawbackColourSteersThePaymentOnTheCopy() {
        Game g = SeatObservationTest.bareGame();
        Player me = g.getPlayers().get(0);
        SeatObservationTest.card("Plains", me, forge.game.zone.ZoneType.Battlefield);
        for (int i = 0; i < 3; i++) SeatObservationTest.card("Island", me, forge.game.zone.ZoneType.Battlefield);
        forge.game.spellability.SpellAbility hussar = spellOn(SeatObservationTest.card("Court Hussar", me, forge.game.zone.ZoneType.Hand));
        hussar.setActivatingPlayer(me);
        String report = PlayerLookahead.previewCast(g, me, hussar, 5L);
        Assert.assertTrue(report.contains("entered the battlefield: Court Hussar") && !report.contains("left the battlefield"),
                "the Plains pays the {W}, so Court Hussar is not sacrificed: " + report);
    }

    @Test
    public void aPhyrexianHintDoesNotStopThePhyrexianLifePaymentOnTheCopy() {
        Game g = SeatObservationTest.bareGame();
        Player me = g.getPlayers().get(0);
        forge.game.spellability.SpellAbility shot = spellOn(SeatObservationTest.card("Gut Shot", me, forge.game.zone.ZoneType.Hand));
        shot.setActivatingPlayer(me);
        String report = PlayerLookahead.previewCast(g, me, shot, 5L);
        Assert.assertTrue(report.startsWith("if you cast Gut Shot") && !report.contains("could NOT") && !report.contains("unavailable"),
                "2 life pays the {R/P}: " + report);
    }

    /** #334's sibling, own card (RP_175) on the copy: Mishra's Factory, the only source, pays for its own animate. The
     *  copy had no test for this use of the predicate. */
    @Test
    public void aCardMayPayForItsOwnAbilityOnTheCopy() {
        Game g = SeatObservationTest.bareGame();
        Player me = g.getPlayers().get(0);
        forge.game.card.Card factory = SeatObservationTest.card("Mishra's Factory", me, forge.game.zone.ZoneType.Battlefield);
        forge.game.spellability.SpellAbility animate = activatedOn(factory, "Assembly-Worker");
        Assert.assertNotNull(animate, "the Factory has its animate ability");
        animate.setActivatingPlayer(me);
        String report = PlayerLookahead.previewCast(g, me, animate, 5L);
        Assert.assertFalse(report.contains("could NOT") || report.contains("unavailable"), "the Factory pays for its own animate: " + report);
    }

    /**
     * Every player the engine creates during a preview is a player of a copy. Watching one game
     * (runs/loop/g01) showed the seat's model being asked to declare attackers and confirm triggers
     * inside the combat the engine simulates to score a copy: real model calls, real decision rows,
     * for a game that never happened. A lobby that records what it is asked stands in for the seat.
     */
    @Test
    public void everyPlayerCreatedDuringAPreviewIsCreatedInsideThePreview() {
        java.util.List<Boolean> seen = new java.util.ArrayList<>();
        forge.ai.LobbyPlayerAi watching = new forge.ai.LobbyPlayerAi("Seat", null) {
            @Override public Player createIngamePlayer(Game game, int id) {
                seen.add(PlayerLookahead.inPreview());
                return super.createIngamePlayer(game, id);
            }
        };
        java.util.List<forge.game.player.RegisteredPlayer> players = new java.util.ArrayList<>();
        forge.deck.Deck d = new forge.deck.Deck();
        players.add(new forge.game.player.RegisteredPlayer(d).setPlayer(watching));
        players.add(new forge.game.player.RegisteredPlayer(d).setPlayer(new forge.ai.LobbyPlayerAi("Rival", null)));
        forge.game.GameRules rules = new forge.game.GameRules(forge.game.GameType.Constructed);
        Game g = new Game(players, rules, new forge.game.Match(rules, players, "preview-players"));
        g.setAge(forge.game.GameStage.Play);
        g.getPhaseHandler().devModeSet(forge.game.phase.PhaseType.MAIN1, g.getPlayers().get(0));
        Player me = g.getPlayers().get(0);
        seen.clear();                                   // the live game's own player was created outside
        Assert.assertFalse(PlayerLookahead.inPreview());
        for (int i = 0; i < 2; i++) SeatObservationTest.card("Mountain", me, forge.game.zone.ZoneType.Battlefield);
        forge.game.card.Card attacker = SeatObservationTest.card("Elite Vanguard", me, forge.game.zone.ZoneType.Battlefield);
        attacker.setSickness(false);                    // a creature that can attack: the scoring simulates combat
        forge.game.spellability.SpellAbility bolt = spellOn(SeatObservationTest.card("Lightning Bolt", me, forge.game.zone.ZoneType.Hand));
        bolt.setActivatingPlayer(me);

        String report = PlayerLookahead.previewCast(g, me, bolt, 5L);
        Assert.assertTrue(report.startsWith("if you cast Lightning Bolt"), report);
        Assert.assertTrue(seen.size() >= 2, "expected the copy and the combat copy to create the seat, saw " + seen.size());
        Assert.assertFalse(seen.contains(Boolean.FALSE), "a copy's player was created outside the preview guard: " + seen);
        Assert.assertFalse(PlayerLookahead.inPreview(), "the guard must be released after the preview");
        PlayerLookahead.copyForPreview(g, 5L);
        Assert.assertFalse(seen.contains(Boolean.FALSE));
        Assert.assertFalse(PlayerLookahead.inPreview());
    }

    /** A targeting spell is previewed against a first-legal target, and the live option is restored. */
    @Test
    public void previewCastResolvesATargetingSpellAndRestoresTheLiveOption() {
        Game g = SeatObservationTest.bareGame();
        Player me = g.getPlayers().get(0), opp = g.getPlayers().get(1);
        for (int i = 0; i < 3; i++) SeatObservationTest.card("Mountain", me, forge.game.zone.ZoneType.Battlefield);
        forge.game.card.Card bolt = SeatObservationTest.card("Lightning Bolt", me, forge.game.zone.ZoneType.Hand);
        forge.game.spellability.SpellAbility sa = spellOn(bolt);
        Assert.assertNotNull(sa);
        sa.setActivatingPlayer(me); // no target, as in a real decision before the model commits
        boolean targetsEmptyBefore = sa.getTargets() == null || sa.getTargets().isEmpty();
        Assert.assertTrue(targetsEmptyBefore, "fixture: the option should start untargeted");

        String report = PlayerLookahead.previewCast(g, me, sa, 5L);
        System.out.println("[LOOKAHEAD] " + report);
        Assert.assertTrue(report.contains("Lightning Bolt"), report);
        Assert.assertTrue(report.contains("assuming target:"), "target assumption not disclosed: " + report);
        Assert.assertTrue(report.contains("Rival life 20 -> 17"), "the 3 damage at the opponent was not previewed: " + report);
        Assert.assertFalse(report.contains("you life 20 -> 17"), "the preview aimed the bolt at us: " + report);
        // LIVE state untouched: opponent still at 20, and the option's own targets restored (empty) so
        // the real cast's ensureTargetsSet is free to choose normally.
        Assert.assertEquals(opp.getLife(), 20, "preview mutated the LIVE opponent's life");
        Assert.assertTrue(sa.getTargets() == null || sa.getTargets().isEmpty(),
                "preview left a target on the LIVE option");
    }

    /** A preview aims every targeting ability of the chain, and restored only the first one's targets: Arc Trail's
     *  "1 damage to any other target" kept the preview's pick, and the real cast's ensureTargetsSet skips an ability
     *  that is already targeted, so the seat was never asked for it (found reading PlayerLookahead, 2026-10-17). */
    @Test
    public void aPreviewLeavesNoTargetOnAnyAbilityOfTheChain() {
        Game g = SeatObservationTest.bareGame();
        Player me = g.getPlayers().get(0);
        for (int i = 0; i < 2; i++) SeatObservationTest.card("Mountain", me, forge.game.zone.ZoneType.Battlefield);
        SeatObservationTest.card("Grizzly Bears", g.getPlayers().get(1), forge.game.zone.ZoneType.Battlefield);
        forge.game.spellability.SpellAbility sa = spellOn(SeatObservationTest.card("Arc Trail", me, forge.game.zone.ZoneType.Hand));
        sa.setActivatingPlayer(me);
        String report = PlayerLookahead.previewCast(g, me, sa, 5L);
        Assert.assertTrue(report.contains("Arc Trail"), report);
        for (forge.game.spellability.SpellAbility s = sa; s != null; s = s.getSubAbility())
            Assert.assertTrue(s.getTargets() == null || s.getTargets().isEmpty(),
                    "the preview left a target on " + s + ": " + s.getTargets());
    }

    /** A target choice of a play can be previewed: runs/loop/g03 T8 asked `simulate` twice while aiming Wasteland, and
     *  was refused. The model previews Lightning Bolt at the Bears from the target question, then aims it there. */
    @Test
    public void aTargetChoiceOfAPlayCanBePreviewed() {
        Game g = LineFindingProbeTest.bareGame(forge.game.phase.PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        SeatObservationTest.card("Mountain", me, forge.game.zone.ZoneType.Battlefield);
        forge.game.card.Card bears = SeatObservationTest.card("Grizzly Bears", g.getPlayers().get(1), forge.game.zone.ZoneType.Battlefield);
        SeatObservationTest.card("Lightning Bolt", me, forge.game.zone.ZoneType.Hand);
        java.util.List<String> results = new java.util.ArrayList<>();
        LineFindingProbeTest.Recorder model = new LineFindingProbeTest.Recorder("CHOICE: 1") {
            int seq;
            @Override public boolean supportsNativeTools() { return true; }
            @Override public NativeTools.Turn chat(String messagesJson, String toolsJson, boolean allowCalls) {
                com.google.gson.JsonArray msgs = com.google.gson.JsonParser.parseString(messagesJson).getAsJsonArray();
                String prompt = msgs.get(0).getAsJsonObject().get("content").getAsString();
                com.google.gson.JsonObject last = msgs.get(msgs.size() - 1).getAsJsonObject();
                if ("tool".equals(last.get("role").getAsString())) results.add(last.get("content").getAsString());
                boolean target = prompt.contains("Choose the TARGET");
                String option = numberOf(prompt, target ? "Grizzly Bears" : "CAST Lightning Bolt");
                return target && msgs.size() == 1 ? call(NativeTools.SIMULATE, "{\"option\":" + option + "}")
                        : call(AnswerTool.NAME, "{\"option\":" + option + "}");
            }
            private NativeTools.Turn call(String name, String args) {
                NativeTools.Call c = new NativeTools.Call("c" + (++seq), name, args);
                com.google.gson.JsonObject f = new com.google.gson.JsonObject();
                f.addProperty("name", name);
                f.addProperty("arguments", args);
                com.google.gson.JsonObject tc = new com.google.gson.JsonObject();
                tc.addProperty("id", c.id);
                tc.addProperty("type", "function");
                tc.add("function", f);
                com.google.gson.JsonArray tcs = new com.google.gson.JsonArray();
                tcs.add(tc);
                com.google.gson.JsonObject msg = new com.google.gson.JsonObject();
                msg.addProperty("role", "assistant");
                msg.add("tool_calls", tcs);
                return new NativeTools.Turn(null, msg.toString(), new java.util.ArrayList<>(java.util.List.of(c)));
            }
            private String numberOf(String prompt, String label) {
                java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?m)^\\s*(\\d+)\\) " + java.util.regex.Pattern.quote(label)).matcher(prompt);
                String n = "1";
                while (m.find()) n = m.group(1);
                return n;
            }
        };
        PlayerControllerLLM.TEST_LOOKAHEAD_OVERRIDE = Boolean.TRUE;
        try {
            PlayerControllerLLM ctrl = LineFindingProbeTest.seat(g, model, model);
            java.util.List<forge.game.spellability.SpellAbility> chosen = ctrl.chooseSpellAbilityToPlay();
            Assert.assertNotNull(chosen, "the seat passed instead of casting");
            Assert.assertEquals(results.size(), 1, "one preview, from the target question: " + results);
            Assert.assertTrue(results.get(0).startsWith("LOOKAHEAD (target "), results.get(0));
            Assert.assertTrue(results.get(0).contains("assuming target: Grizzly Bears") && results.get(0).contains("Grizzly Bears"),
                    "the preview aims the bolt at the Bears: " + results.get(0));
            Assert.assertTrue(bears.isInZone(forge.game.zone.ZoneType.Battlefield), "the preview touched the live Bears");
            Assert.assertEquals(chosen.get(0).getTargets().getFirstTargetedCard(), bears, "the bolt is aimed where the seat said");
        } finally {
            PlayerControllerLLM.TEST_LOOKAHEAD_OVERRIDE = null;
        }
    }

    /** The copy kept the opponent's real hand (2026-10-16 review H2): a Show and Tell preview could name the
     *  creature the opponent would put in. Two games whose opponent holds the same cards split differently
     *  between hand and library, which the seat cannot tell apart, must preview the same. */
    @Test
    public void hiddenCardsDoNotChangeThePreview() {
        String[] reports = new String[2];
        for (int k = 0; k < 2; k++) {
            Game g = SeatObservationTest.bareGame();
            Player me = g.getPlayers().get(0), opp = g.getPlayers().get(1);
            for (int i = 0; i < 3; i++) SeatObservationTest.card("Island", me, forge.game.zone.ZoneType.Battlefield);
            forge.game.card.Card st = SeatObservationTest.card("Show and Tell", me, forge.game.zone.ZoneType.Hand);
            SeatObservationTest.card(k == 0 ? "Craw Wurm" : "Plains", opp, forge.game.zone.ZoneType.Hand);
            SeatObservationTest.card(k == 0 ? "Plains" : "Craw Wurm", opp, forge.game.zone.ZoneType.Library);
            for (int i = 0; i < 4; i++) SeatObservationTest.card("Plains", opp, forge.game.zone.ZoneType.Library);
            forge.game.spellability.SpellAbility sa = spellOn(st);
            Assert.assertNotNull(sa, "fixture: no spell ability on Show and Tell");
            sa.setActivatingPlayer(me);
            reports[k] = PlayerLookahead.previewCast(g, me, sa, 5L);
            System.out.println("[LOOKAHEAD] " + reports[k]);
            Assert.assertTrue(reports[k].contains("Show and Tell"), reports[k]);
            // The live hand is untouched by the re-deal.
            Assert.assertEquals(opp.getCardsIn(forge.game.zone.ZoneType.Hand).get(0).getName(), k == 0 ? "Craw Wurm" : "Plains");
        }
        Assert.assertEquals(reports[1], reports[0], "the preview depends on the opponent's hidden hand");
    }

    /** kw-tools/g-kw04 T32 (row 718): the menu offered Braided Net's craft (exile another artifact: Altar of the
     *  Wretched, mana value 3) and the real play paid it, but the preview said the engine "could not pay for or play"
     *  it. Forge's AI pays the copy's costs and will not exile a permanent of mana value 3 or more for a craft
     *  (ComputerUtil.chooseExileFromList): the preview says that the copy's AI declined that cost, not that it is
     *  unpayable. */
    @Test
    public void aCostTheCopysAiDeclinesIsNotCalledUnpayable() {
        Game g = craftWorld();
        Player me = g.getPlayers().get(0);
        PlayerControllerLLM.PlayOptions po = testedMenu(g, me);
        String report = PlayerLookahead.previewCast(g, me, craftOn(po.spells), 5L);
        System.out.println("[LOOKAHEAD] " + report);
        Assert.assertFalse(report.contains("could not pay"), report);
        Assert.assertTrue(report.contains("declined") && report.contains("Exile") && report.contains("can pay it"), report);
    }

    /** Review of 56954efe: "the engine can pay it" is known only where the real menu's test payment paid this play.
     *  With no menu test behind the preview (no seat menu built), the old wording stays: the copy's AI declining a
     *  cost part says nothing about whether the play can be paid. */
    @Test
    public void aDeclinedCostIsCalledPayableOnlyWhenTheMenuTestedIt() {
        Game g = craftWorld();
        Player me = g.getPlayers().get(0);
        java.util.List<forge.game.spellability.SpellAbility> spells =
                PlayerControllerLLM.enumeratePlayOptions(me, false, true).spells;
        String report = PlayerLookahead.previewCast(g, me, craftOn(spells), 5L);
        System.out.println("[LOOKAHEAD] " + report);
        Assert.assertFalse(report.contains("can pay it"), report);
        Assert.assertTrue(report.contains("could not pay for or play"), report);
    }

    /** At a later step of a line the copy has changed (mana spent, a permanent gone): the stop may really be the
     *  mana, and the menu's test was of the live state. The step keeps "could NOT pay for or play" (a Bolt first,
     *  then the craft the menu tested). */
    @Test
    public void aDeclinedCostAtALaterStepKeepsTheOldWording() {
        Game g = craftWorld();
        Player me = g.getPlayers().get(0);
        SeatObservationTest.card("Mountain", me, forge.game.zone.ZoneType.Battlefield);
        SeatObservationTest.card("Lightning Bolt", me, forge.game.zone.ZoneType.Hand);
        PlayerControllerLLM.PlayOptions po = testedMenu(g, me);
        forge.game.spellability.SpellAbility bolt = null;
        for (forge.game.spellability.SpellAbility a : po.spells) if (a.getHostCard().getName().equals("Lightning Bolt")) bolt = a;
        Assert.assertNotNull(bolt, "fixture: the Bolt is on the menu");
        String report = PlayerLookahead.previewLine(g, me, java.util.Arrays.asList(bolt, craftOn(po.spells)), 5L, null);
        System.out.println("[LOOKAHEAD] " + report);
        Assert.assertFalse(report.contains("can pay it"), report);
        Assert.assertTrue(report.contains("could NOT pay for or play"), report);
    }

    /** Braided Net (craft: exile another artifact) beside Altar of the Wretched (mana value 3) and two lands. */
    private static Game craftWorld() {
        Game g = SeatObservationTest.bareGame();
        Player me = g.getPlayers().get(0);
        SeatObservationTest.card("Braided Net", me, forge.game.zone.ZoneType.Battlefield);
        SeatObservationTest.card("Altar of the Wretched", me, forge.game.zone.ZoneType.Battlefield);
        SeatObservationTest.card("Island", me, forge.game.zone.ZoneType.Battlefield);
        SeatObservationTest.card("Plains", me, forge.game.zone.ZoneType.Battlefield);
        return g;
    }

    /** The seat's play menu built as the real window builds it (the test payment marks what it paid). */
    private static PlayerControllerLLM.PlayOptions testedMenu(Game g, Player me) {
        LineFindingProbeTest.Recorder model = new LineFindingProbeTest.Recorder("CHOICE: 1");
        PlayerControllerLLM ctrl = LineFindingProbeTest.seat(g, model, model);
        PlayerControllerLLM.PlayOptions po = PlayerControllerLLM.enumeratePlayOptions(me, false, true);
        ctrl.menuSpells(po);
        return po;
    }

    private static forge.game.spellability.SpellAbility craftOn(java.util.List<forge.game.spellability.SpellAbility> spells) {
        for (forge.game.spellability.SpellAbility a : spells) if (a.isCraft()) return a;
        throw new AssertionError("fixture: the menu's test payment did not pay the craft: " + spells);
    }

    /** runs/c3/ant-storm-default T11: Chrome Mox imprinting Brainstorm pays {U} in the real game, and the preview
     *  of Ponder said the copy could not pay: the engine's copy drops imprinted cards. */
    @Test
    public void aPreviewKeepsAnImprintedMoxsColour() {
        Game g = SeatObservationTest.bareGame();
        Player me = g.getPlayers().get(0);
        forge.game.card.Card mox = SeatObservationTest.card("Chrome Mox", me, forge.game.zone.ZoneType.Battlefield);
        mox.addImprintedCard(SeatObservationTest.card("Brainstorm", me, forge.game.zone.ZoneType.Exile));
        forge.game.card.Card ponder = SeatObservationTest.card("Ponder", me, forge.game.zone.ZoneType.Hand);
        for (int i = 0; i < 4; i++) SeatObservationTest.card("Island", me, forge.game.zone.ZoneType.Library);
        forge.game.spellability.SpellAbility sa = spellOn(ponder);
        sa.setActivatingPlayer(me);
        String report = PlayerLookahead.previewCast(g, me, sa, 5L);
        System.out.println("[LOOKAHEAD] " + report);
        Assert.assertFalse(report.startsWith("(preview unavailable"), report);
        Assert.assertTrue(report.contains("Ponder"), report);
    }

    /** runs/c3/doomsday-game T8, T19: a preview of Force of Will cast for its alternative cost (exile a blue card, pay 1
     *  life) came back unavailable: the copy matched the ability by its text, found the hard cast, and could not pay
     *  {3}{U}{U}. The preview plays the same alternative cost. */
    @Test
    public void aForceOfWillPitchIsPreviewed() {
        Game g = LineFindingProbeTest.bareGame(forge.game.phase.PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        LineFindingProbeTest.card("Force of Will", me, forge.game.zone.ZoneType.Hand);
        LineFindingProbeTest.card("Brainstorm", me, forge.game.zone.ZoneType.Hand);
        LineFindingProbeTest.rivalCasts(g, "Show and Tell", null);
        g.getAction().checkStaticAbilities();
        forge.game.spellability.SpellAbility pitch = null;
        for (forge.game.spellability.SpellAbility o : PlayerControllerLLM.enumeratePlayOptions(me, false, true).spells)
            if (o.getHostCard() != null && o.getHostCard().getName().equals("Force of Will") && o.getDescription().contains("rather than pay")) pitch = o;
        Assert.assertNotNull(pitch, "fixture: Force of Will has its pitch cost");
        pitch.setActivatingPlayer(me);
        String report = PlayerLookahead.previewCast(g, me, pitch, 5L);
        System.out.println("[LOOKAHEAD] " + report);
        Assert.assertFalse(report.startsWith("(preview unavailable"), report);
        Assert.assertTrue(report.contains("Force of Will"), report);
        // The copy holds the stack: the response is previewed against the spell it answers (the engine's copy has no
        // stack by default, so a counterspell's preview showed the opponent unchanged).
        Assert.assertTrue(report.contains("Rival graveyard 0 -> 1"), "Show and Tell was countered on the copy: " + report);
    }

    /** runs/loop/g28 T6 (jsonl:308): on the opponent's turn, Force of Negation's pitch (exile another blue card) against
     *  Seam Rip came back "preview unavailable", though the engine offered it; the seat cast Mental Misstep instead. */
    @Test
    public void aForceOfNegationPitchOnTheOpponentsTurnIsPreviewed() {
        Game g = LineFindingProbeTest.bareGame(forge.game.phase.PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        LineFindingProbeTest.card("Force of Negation", me, forge.game.zone.ZoneType.Hand);
        LineFindingProbeTest.card("Force of Will", me, forge.game.zone.ZoneType.Hand);
        LineFindingProbeTest.card("Mental Misstep", me, forge.game.zone.ZoneType.Hand);
        LineFindingProbeTest.card("Tropical Island", me, forge.game.zone.ZoneType.Battlefield);
        LineFindingProbeTest.rivalCasts(g, "Seam Rip", null);
        g.getAction().checkStaticAbilities();
        forge.game.spellability.SpellAbility pitch = null;
        for (forge.game.spellability.SpellAbility o : PlayerControllerLLM.enumeratePlayOptions(me, false, true).spells)
            if (o.getHostCard() != null && o.getHostCard().getName().equals("Force of Negation") && o.getDescription().contains("rather than pay")) pitch = o;
        Assert.assertNotNull(pitch, "fixture: Force of Negation has its pitch cost on the opponent's turn");
        pitch.setActivatingPlayer(me);
        String report = PlayerLookahead.previewCast(g, me, pitch, 5L, "Seam Rip");
        System.out.println("[LOOKAHEAD] " + report);
        Assert.assertFalse(report.startsWith("(preview unavailable"), report);
        Assert.assertTrue(report.contains("Force of Negation"), report);
        Assert.assertTrue(report.contains("Rival exile 0 -> 1") && !report.contains("entered the battlefield: Seam Rip"),
                "Seam Rip was countered and exiled on the copy: " + report);
    }

    /** The target ask's preview of modal option {@code sa} with {@code modes} chosen (indexes into its mode list), aimed
     *  at {@code at} through mode {@code aim}'s ability, as targetPreview calls it. The seat's mode choice chains the
     *  modes and sets no chosen list. */
    private static String previewChosenModes(Game g, Player me, forge.game.spellability.SpellAbility sa, int[] modes,
                                             int aim, forge.game.GameEntity at) {
        sa.setActivatingPlayer(me);
        java.util.List<forge.game.spellability.AbilitySub> choices = sa.getAdditionalAbilityList("Choices");
        java.util.List<forge.game.spellability.AbilitySub> chosen = new java.util.ArrayList<>();
        for (int m : modes) chosen.add(choices.get(m));
        forge.game.ability.effects.CharmEffect.chainAbilities(sa, chosen);
        forge.game.spellability.SpellAbility aimed = null;
        for (forge.game.spellability.SpellAbility s = sa.getSubAbility(); s != null; s = s.getSubAbility())
            if (java.util.Objects.equals(s.getParam("SpellDescription"), choices.get(aim).getParam("SpellDescription"))) {
                aimed = s;
                break;
            }
        Assert.assertNotNull(aimed, "fixture: the aimed mode is chained");
        String report = PlayerLookahead.previewLine(g, me, java.util.Collections.singletonList(sa), 5L, null, aimed, at);
        System.out.println("[LOOKAHEAD] " + report);
        Assert.assertNull(sa.getChosenList(), "the preview leaves the live spell's modes as the seat chose them");
        for (forge.game.spellability.SpellAbility s = sa.getSubAbility(); s != null; s = s.getSubAbility())
            Assert.assertTrue(s.getTargets().isEmpty(), "the preview leaves the live modes untargeted");
        return report;
    }

    private static String previewChosenMode(Game g, Player me, forge.game.card.Card card, int mode,
                                            forge.game.GameEntity at) {
        return previewChosenModes(g, me, spellOn(card), new int[] {mode}, mode, at);
    }

    /** Issue #395 (keyword gauntlet, random policy, seed e86r, kw08): each target of Barbed Lightning's
     *  player-or-planeswalker mode, which the seat chose, previewed "unavailable" ("Couldn't add to stack, failed to
     *  target"): the copy let Forge's AI choose the mode again and gave its creature mode the seat's player. */
    @Test
    public void aChosenModesTargetIsPreviewedInThatMode() {
        Game g = LineFindingProbeTest.bareGame(forge.game.phase.PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), opp = g.getPlayers().get(1);
        for (int i = 0; i < 3; i++) LineFindingProbeTest.card("Mountain", me, forge.game.zone.ZoneType.Battlefield);
        LineFindingProbeTest.card("Grizzly Bears", opp, forge.game.zone.ZoneType.Battlefield);
        forge.game.card.Card bolt = LineFindingProbeTest.card("Barbed Lightning", me, forge.game.zone.ZoneType.Hand);
        String report = previewChosenMode(g, me, bolt, 1, opp);
        Assert.assertFalse(report.startsWith("(preview unavailable"), report);
        Assert.assertTrue(report.contains("Barbed Lightning") && report.contains("Rival life 20 -> 17"), report);
    }

    /** Issue #395 (kw08): Betrayal of Flesh, its destroy mode the only legal one, aimed at the seat's own creature:
     *  the copy's AI chose the mode with a target of its own, and the seat's was added to it. */
    @Test
    public void aForcedModeAimedAtTheSeatsOwnCreatureIsPreviewed() {
        Game g = LineFindingProbeTest.bareGame(forge.game.phase.PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), opp = g.getPlayers().get(1);
        for (int i = 0; i < 6; i++) LineFindingProbeTest.card("Swamp", me, forge.game.zone.ZoneType.Battlefield);
        forge.game.card.Card mine = LineFindingProbeTest.card("Grizzly Bears", me, forge.game.zone.ZoneType.Battlefield);
        LineFindingProbeTest.card("Craw Wurm", opp, forge.game.zone.ZoneType.Battlefield);
        forge.game.card.Card betrayal = LineFindingProbeTest.card("Betrayal of Flesh", me, forge.game.zone.ZoneType.Hand);
        String report = previewChosenMode(g, me, betrayal, 0, mine);
        Assert.assertFalse(report.startsWith("(preview unavailable"), report);
        Assert.assertTrue(report.contains("left the battlefield: Grizzly Bears") && !report.contains("Craw Wurm"), report);
    }

    /** pr-review of #397: a mode with an ability of its own (Bushwhack's fight: target creature you control, then
     *  target creature you don't control) chains that ability after it, and the mode was not recognised: the copy's AI
     *  chose the modes again, as in issue #395. */
    @Test
    public void aChosenModeWithItsOwnSubAbilityIsPreviewed() {
        Game g = LineFindingProbeTest.bareGame(forge.game.phase.PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), opp = g.getPlayers().get(1);
        LineFindingProbeTest.card("Forest", me, forge.game.zone.ZoneType.Battlefield);
        forge.game.card.Card bears = LineFindingProbeTest.card("Grizzly Bears", me, forge.game.zone.ZoneType.Battlefield);
        LineFindingProbeTest.card("Elite Vanguard", opp, forge.game.zone.ZoneType.Battlefield);
        forge.game.card.Card whack = LineFindingProbeTest.card("Bushwhack", me, forge.game.zone.ZoneType.Hand);
        String report = previewChosenMode(g, me, whack, 1, bears);
        Assert.assertFalse(report.startsWith("(preview unavailable"), report);
        Assert.assertTrue(report.contains("left the battlefield: Elite Vanguard"), report);
    }

    /** pr-review of #397: two modes chosen (Brigid's Command), the seat aiming the second, the fight, whose own ability
     *  follows it in the chain. */
    @Test
    public void theSecondOfTwoChosenModesIsPreviewedAtItsTarget() {
        Game g = LineFindingProbeTest.bareGame(forge.game.phase.PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), opp = g.getPlayers().get(1);
        for (String n : new String[] {"Forest", "Forest", "Plains"}) LineFindingProbeTest.card(n, me, forge.game.zone.ZoneType.Battlefield);
        forge.game.card.Card wurm = LineFindingProbeTest.card("Craw Wurm", me, forge.game.zone.ZoneType.Battlefield);
        LineFindingProbeTest.card("Grizzly Bears", opp, forge.game.zone.ZoneType.Battlefield);
        forge.game.card.Card command = LineFindingProbeTest.card("Brigid's Command", me, forge.game.zone.ZoneType.Hand);
        String report = previewChosenModes(g, me, spellOn(command), new int[] {1, 3}, 3, wurm);
        Assert.assertFalse(report.startsWith("(preview unavailable"), report);
        Assert.assertTrue(report.contains("left the battlefield: Grizzly Bears"), report);
    }

    /** pr-review of #397: a modal spell cast for an alternative cost (Wreck and Rebuild's flashback) is the copy's own
     *  version of that cost, which the engine does not give the live modes or their targets. */
    @Test
    public void aChosenModeOfAFlashbackCastIsPreviewed() {
        Game g = LineFindingProbeTest.bareGame(forge.game.phase.PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), opp = g.getPlayers().get(1);
        for (String n : new String[] {"Mountain", "Mountain", "Mountain", "Forest", "Forest"})
            LineFindingProbeTest.card(n, me, forge.game.zone.ZoneType.Battlefield);
        // The seat aims at its own artifact; Forge's AI, choosing again, aimed at the rival's.
        forge.game.card.Card thopter = LineFindingProbeTest.card("Ornithopter", me, forge.game.zone.ZoneType.Battlefield);
        LineFindingProbeTest.card("Juggernaut", opp, forge.game.zone.ZoneType.Battlefield);
        LineFindingProbeTest.card("Wreck and Rebuild", me, forge.game.zone.ZoneType.Graveyard);
        g.getAction().checkStaticAbilities();
        forge.game.spellability.SpellAbility flashback = null;
        for (forge.game.spellability.SpellAbility o : PlayerControllerLLM.enumeratePlayOptions(me, false, true).spells)
            if (o.getHostCard() != null && o.getHostCard().getName().equals("Wreck and Rebuild")) flashback = o;
        Assert.assertNotNull(flashback, "fixture: Wreck and Rebuild's flashback is offered");
        Assert.assertFalse(flashback.getHostCard().getSpellAbilities().contains(flashback), "fixture: an alternative cost");
        String report = previewChosenModes(g, me, flashback, new int[] {0}, 0, thopter);
        Assert.assertFalse(report.startsWith("(preview unavailable"), report);
        Assert.assertTrue(report.contains("left the battlefield: Ornithopter") && report.contains("Rival no change"), report);
    }

    /** pr-review of #397, round 2: a mode's own ability can carry mode text of its own (Erebos's Intervention: "You gain
     *  X life." after the -X/-X), which matched none of the modes, so the copy's AI chose the modes again. */
    @Test
    public void aModesOwnAbilityWithModeTextIsPartOfThatMode() {
        Game g = LineFindingProbeTest.bareGame(forge.game.phase.PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), opp = g.getPlayers().get(1);
        for (int i = 0; i < 3; i++) LineFindingProbeTest.card("Swamp", me, forge.game.zone.ZoneType.Battlefield);
        forge.game.card.Card bears = LineFindingProbeTest.card("Grizzly Bears", opp, forge.game.zone.ZoneType.Battlefield);
        forge.game.spellability.SpellAbility sa = spellOn(LineFindingProbeTest.card("Erebos's Intervention", me, forge.game.zone.ZoneType.Hand));
        sa.setXManaCostPaid(2);
        String report = previewChosenModes(g, me, sa, new int[] {0}, 0, bears);
        Assert.assertFalse(report.startsWith("(preview unavailable"), report);
        Assert.assertTrue(report.contains("life 20 -> 22") && report.contains("left the battlefield: Grizzly Bears"), report);
    }

    /** pr-review of #397, round 2: a mode's own targeted ability that carries mode text (A-Ready to Rumble's "deals 5
     *  damage to target creature") on a cast the simulator plays as the copy's own version. No card has both, so the
     *  shape is forced: Quandrix Command, which takes that path when a mode counters a spell, with mode text put on its
     *  shuffle mode's own targeted ability. */
    @Test
    public void aModesOwnTargetedAbilityKeepsItsTargetOnTheCopysVersion() {
        Game g = LineFindingProbeTest.bareGame(forge.game.phase.PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), opp = g.getPlayers().get(1);
        for (String n : new String[] {"Forest", "Island", "Island"}) LineFindingProbeTest.card(n, me, forge.game.zone.ZoneType.Battlefield);
        LineFindingProbeTest.card("Grizzly Bears", opp, forge.game.zone.ZoneType.Graveyard);
        LineFindingProbeTest.rivalCasts(g, "Ornithopter", null);
        g.getAction().checkStaticAbilities();
        forge.game.spellability.SpellAbility sa = spellOn(LineFindingProbeTest.card("Quandrix Command", me, forge.game.zone.ZoneType.Hand));
        sa.setActivatingPlayer(me);
        forge.game.ability.effects.CharmEffect.chainAbilities(sa, new java.util.ArrayList<>(java.util.Arrays.asList(
                sa.getAdditionalAbilityList("Choices").get(1), sa.getAdditionalAbilityList("Choices").get(3))));
        forge.game.spellability.SpellAbility shuffle = sa;
        while (shuffle.getSubAbility() != null) shuffle = shuffle.getSubAbility();
        shuffle.putParam("SpellDescription", "Shuffle up to three target cards.");
        forge.game.spellability.SpellAbility aimed = sa.getSubAbility().getSubAbility();
        String report = PlayerLookahead.previewLine(g, me, java.util.Collections.singletonList(sa), 5L, "Ornithopter", aimed, opp);
        System.out.println("[LOOKAHEAD] " + report);
        Assert.assertNull(sa.getChosenList(), "the preview leaves the live spell's modes as the seat chose them");
        Assert.assertTrue(shuffle.getTargets().isEmpty(), "the preview leaves the live ability untargeted");
        Assert.assertFalse(report.startsWith("(preview unavailable"), report);
        Assert.assertTrue(report.contains("Rival library 0 -> 1"), "Grizzly Bears was shuffled into the library: " + report);
    }

    /** The model can aim the preview: a hint naming a legal target is honoured. */
    @Test
    public void previewCastHonoursATargetHint() {
        Game g = SeatObservationTest.bareGame();
        Player me = g.getPlayers().get(0), opp = g.getPlayers().get(1);
        for (int i = 0; i < 3; i++) SeatObservationTest.card("Mountain", me, forge.game.zone.ZoneType.Battlefield);
        forge.game.card.Card bolt = SeatObservationTest.card("Lightning Bolt", me, forge.game.zone.ZoneType.Hand);
        SeatObservationTest.card("Goblin Guide", opp, forge.game.zone.ZoneType.Battlefield);
        SeatObservationTest.card("Elite Vanguard", opp, forge.game.zone.ZoneType.Battlefield);
        forge.game.spellability.SpellAbility sa = spellOn(bolt);
        Assert.assertNotNull(sa);
        sa.setActivatingPlayer(me);

        String report = PlayerLookahead.previewCast(g, me, sa, 5L, "Elite Vanguard");
        System.out.println("[LOOKAHEAD] " + report);
        Assert.assertTrue(report.contains("assuming target: Elite Vanguard"), report);
        Assert.assertTrue(report.contains("board 2 -> 1"), "the named creature should die: " + report);
    }

    /** The hint the seat actually sends is the label the board printed for the target -- name, P/T,
     *  tags, handle -- not the bare name. `pickTarget` asked only whether the candidate's NAME
     *  contained the hint, and the label is longer than the name, so it never matched and the pick
     *  fell silently back to the default. runs/loop/g05 T5 (jsonl:57): the seat asked to preview
     *  Nomads en-Kor targeting "Cephalid Illusionist 1/1 [untapped] [sick] @75", and the report came
     *  back "[assuming target: Nomads en-Kor]: you no change" -- a no-op preview of the ability the
     *  whole game turned on; it then spent its one allowed retry on the same request and was refused. */
    @Test
    public void previewCastHonoursATargetHintThatQuotesThePrintedLabel() {
        Game g = SeatObservationTest.bareGame();
        Player me = g.getPlayers().get(0), opp = g.getPlayers().get(1);
        for (int i = 0; i < 3; i++) SeatObservationTest.card("Mountain", me, forge.game.zone.ZoneType.Battlefield);
        forge.game.card.Card bolt = SeatObservationTest.card("Lightning Bolt", me, forge.game.zone.ZoneType.Hand);
        SeatObservationTest.card("Goblin Guide", opp, forge.game.zone.ZoneType.Battlefield);
        forge.game.card.Card vanguard = SeatObservationTest.card("Elite Vanguard", opp, forge.game.zone.ZoneType.Battlefield);
        forge.game.spellability.SpellAbility sa = spellOn(bolt);
        Assert.assertNotNull(sa);
        sa.setActivatingPlayer(me);

        String label = vanguard.getName() + " " + vanguard.getNetPower() + "/" + vanguard.getNetToughness()
                + " [untapped] @" + vanguard.getId();      // the board's own rendering, minus "(was @k)"
        String report = PlayerLookahead.previewCast(g, me, sa, 5L, label);
        System.out.println("[LOOKAHEAD] " + report);
        Assert.assertTrue(report.contains("assuming target: Elite Vanguard"), report);
        Assert.assertTrue(report.contains("board 2 -> 1"), "the named creature should die: " + report);
    }

    /** A PASS preview resolves nothing, so no copy is made and the answer says so. The one thing it
     *  cannot answer is what the opponent will do if the seat does nothing, so it says that too,
     *  rather than implying the preview played their turn. runs/loop/g03 and runs/loop/g05 both had
     *  the seat ask for PASS and get an error instead. */
    @Test
    public void previewPassSaysNothingResolvesAndDoesNotPlayTheOpponentsTurn() {
        String report = PlayerLookahead.previewPass();
        System.out.println("[LOOKAHEAD] " + report);
        Assert.assertTrue(report.startsWith("if you pass, nothing resolves"), report);
        Assert.assertTrue(report.contains("unchanged"), report);
        Assert.assertTrue(report.contains("opponent's turn"),
                "a PASS preview must not imply it plays out their turn: " + report);
    }

    // ---- audit 5: a preview names no card that came out of a hidden zone ----------------------

    /** Audit 5 item 1: Chaos Warp at the opponent's permanent reveals the top of the copy's library, which is a
     *  sample of the opponent's real hidden pool; the entered permanent must not be named. */
    @Test
    public void aPreviewDoesNotNameAnOpponentsLibraryCardThatEnteredTheBattlefield() {
        Game g = SeatObservationTest.bareGame();
        Player me = g.getPlayers().get(0), opp = g.getPlayers().get(1);
        for (int i = 0; i < 3; i++) SeatObservationTest.card("Mountain", me, forge.game.zone.ZoneType.Battlefield);
        forge.game.card.Card warp = SeatObservationTest.card("Chaos Warp", me, forge.game.zone.ZoneType.Hand);
        SeatObservationTest.card("Grizzly Bears", opp, forge.game.zone.ZoneType.Battlefield);
        for (int i = 0; i < 12; i++) SeatObservationTest.card("Thragtusk", opp, forge.game.zone.ZoneType.Library);
        forge.game.spellability.SpellAbility s = spellOn(warp);
        s.setActivatingPlayer(me);
        String report = PlayerLookahead.previewLine(g, me, java.util.Arrays.asList(s), 5L, "Grizzly Bears");
        System.out.println("[LOOKAHEAD] chaos warp: " + report);
        Assert.assertTrue(report.contains("left the battlefield: Grizzly Bears"), report);
        Assert.assertFalse(report.contains("Thragtusk"), "a hidden library card is named: " + report);
        // The revealed top is a blank now (not a permanent card), so nothing enters; the preview says a hidden card
        // was involved instead of reporting the real card's arrival.
        Assert.assertTrue(report.endsWith(PlayerLookahead.HIDDEN_NOTE), report);
    }

    /** The Chaos Warp board with a chosen card on the opponent's whole library; the preview's text. */
    private static String chaosWarpOnto(String libraryCard) {
        Game g = SeatObservationTest.bareGame();
        Player me = g.getPlayers().get(0), opp = g.getPlayers().get(1);
        for (int i = 0; i < 3; i++) SeatObservationTest.card("Mountain", me, forge.game.zone.ZoneType.Battlefield);
        forge.game.card.Card warp = SeatObservationTest.card("Chaos Warp", me, forge.game.zone.ZoneType.Hand);
        SeatObservationTest.card("Grizzly Bears", opp, forge.game.zone.ZoneType.Battlefield);
        for (int i = 0; i < 12; i++) SeatObservationTest.card(libraryCard, opp, forge.game.zone.ZoneType.Library);
        forge.game.spellability.SpellAbility s = spellOn(warp);
        s.setActivatingPlayer(me);
        return PlayerLookahead.previewLine(g, me, java.util.Arrays.asList(s), 5L, "Grizzly Bears");
    }

    /** Audit 5 follow-up: the unnamed card was still the real card in the copy, so its effects showed (Thragtusk's
     *  enters trigger read "Rival life 20 -> 25"). The opponent's unseen cards are blanks in the copy: the preview is
     *  the same whatever the unseen card is, and says that a hidden card was involved. */
    @Test
    public void aPreviewShowsNoEffectOfAnOpponentsHiddenLibraryCard() {
        String tusk = chaosWarpOnto("Thragtusk");
        System.out.println("[LOOKAHEAD] chaos warp onto thragtusk: " + tusk);
        Assert.assertFalse(tusk.contains("life 20 -> 25") || tusk.contains("Thragtusk"),
                "the preview shows the hidden card's effect: " + tusk);
        Assert.assertEquals(chaosWarpOnto("Grizzly Bears"), tusk, "the preview depends on which unseen card is on top");
        Assert.assertEquals(chaosWarpOnto("Mountain"), tusk, "the preview depends on which unseen card is on top");
        Assert.assertTrue(tusk.endsWith(PlayerLookahead.HIDDEN_NOTE), tusk);
    }

    /** Review of 454cb302, MEDIUM: Cerebral Eruption reveals the opponent's top card and deals damage equal to its
     *  mana value; the blank stays where it is, so no hidden zone changes, yet the result read the blank's mana value
     *  (0) and type (not a land). A preview that read a blank must say so. */
    @Test
    public void aPreviewThatRevealsAnOpponentsHiddenCardSaysSo() {
        Game g = SeatObservationTest.bareGame();
        Player me = g.getPlayers().get(0), opp = g.getPlayers().get(1);
        for (int i = 0; i < 4; i++) SeatObservationTest.card("Mountain", me, forge.game.zone.ZoneType.Battlefield);
        forge.game.card.Card eruption = SeatObservationTest.card("Cerebral Eruption", me, forge.game.zone.ZoneType.Hand);
        for (int i = 0; i < 12; i++) SeatObservationTest.card("Thragtusk", opp, forge.game.zone.ZoneType.Library);
        forge.game.spellability.SpellAbility s = spellOn(eruption);
        s.setActivatingPlayer(me);
        String report = PlayerLookahead.previewLine(g, me, java.util.Arrays.asList(s), 5L, null);
        System.out.println("[LOOKAHEAD] cerebral eruption: " + report);
        Assert.assertFalse(report.contains("Thragtusk"), report);
        Assert.assertTrue(report.endsWith(PlayerLookahead.HIDDEN_NOTE), "no note on a result read from a blank: " + report);
    }

    /** The opponent's Counterbalance reveals its top card when the seat casts a spell: the outcome (countered or
     *  not) read the blank's mana value, so the preview says a hidden card was involved. */
    @Test
    public void anOpponentsCounterbalanceRevealInAPreviewSaysSo() {
        Game g = SeatObservationTest.bareGame();
        Player me = g.getPlayers().get(0), opp = g.getPlayers().get(1);
        for (int i = 0; i < 2; i++) SeatObservationTest.card("Forest", me, forge.game.zone.ZoneType.Battlefield);
        forge.game.card.Card bears = SeatObservationTest.card("Grizzly Bears", me, forge.game.zone.ZoneType.Hand);
        SeatObservationTest.card("Counterbalance", opp, forge.game.zone.ZoneType.Battlefield);
        for (int i = 0; i < 12; i++) SeatObservationTest.card("Thragtusk", opp, forge.game.zone.ZoneType.Library);
        forge.game.spellability.SpellAbility s = spellOn(bears);
        s.setActivatingPlayer(me);
        String report = PlayerLookahead.previewLine(g, me, java.util.Arrays.asList(s), 5L, null);
        System.out.println("[LOOKAHEAD] counterbalance: " + report);
        Assert.assertTrue(report.endsWith(PlayerLookahead.HIDDEN_NOTE), "no note on a result read from a blank: " + report);
    }

    /** What the seat knows of an opponent's hand keeps its identity in the copy; the rest of the hand and the library
     *  are blanks; the seat's own library keeps its real cards (a player knows its own deck). Also the cost. */
    @Test
    public void onlyTheOpponentsUnseenCardsAreBlankInTheCopy() {
        Game g = SeatObservationTest.bareGame();
        Player me = g.getPlayers().get(0), opp = g.getPlayers().get(1);
        SeatObservationTest.card("Force of Will", opp, forge.game.zone.ZoneType.Hand);
        SeatObservationTest.card("Thragtusk", opp, forge.game.zone.ZoneType.Hand);
        for (int i = 0; i < 60; i++) {
            SeatObservationTest.card(i % 2 == 0 ? "Thragtusk" : "Island", opp, forge.game.zone.ZoneType.Library);
            SeatObservationTest.card(i % 2 == 0 ? "Grizzly Bears" : "Forest", me, forge.game.zone.ZoneType.Library);
        }
        forge.ai.simulation.GameCopier copier = new forge.ai.simulation.GameCopier(g);
        Game copy = copier.makeCopy();
        java.util.Map<String, java.util.List<String>> known = java.util.Map.of(opp.getName(), java.util.Arrays.asList("Force of Will"));
        long best = Long.MAX_VALUE, base = Long.MAX_VALUE;
        for (int i = 0; i < 10; i++) {   // the first runs pay class loading and JIT warm-up; the fastest is the cost
            forge.ai.simulation.GameCopier k = new forge.ai.simulation.GameCopier(g);
            Game x = k.makeCopy();
            long t0 = System.nanoTime();
            Assert.assertTrue(PlayerLookahead.determinize(x, x.getPlayers().get(0), 0, known, k));
            best = Math.min(best, System.nanoTime() - t0);
            Game y = new forge.ai.simulation.GameCopier(g).makeCopy();
            t0 = System.nanoTime();
            PlayerLookahead.determinize(y, y.getPlayers().get(0), 0, known);   // the reshuffle alone, no blanks
            base = Math.min(base, System.nanoTime() - t0);
        }
        System.out.printf("[LOOKAHEAD] determinize, 60+60 library cards and a 2-card hand: %.2f ms (reshuffle alone %.2f ms)%n",
                best / 1e6, base / 1e6);
        Assert.assertTrue(PlayerLookahead.determinize(copy, copy.getPlayers().get(0), 0, known, copier));
        Player cOpp = copy.getPlayers().get(1), cMe = copy.getPlayers().get(0);
        java.util.List<String> hand = new java.util.ArrayList<>();
        for (forge.game.card.Card c : cOpp.getCardsIn(forge.game.zone.ZoneType.Hand)) hand.add(c.getName());
        java.util.Collections.sort(hand);
        Assert.assertEquals(hand, java.util.Arrays.asList("Force of Will", PlayerLookahead.HIDDEN_CARD_NAME), "the copy's rival hand");
        for (forge.game.card.Card c : cOpp.getCardsIn(forge.game.zone.ZoneType.Library))
            Assert.assertEquals(c.getName(), PlayerLookahead.HIDDEN_CARD_NAME, "a rival library card is not blank in the copy");
        for (forge.game.card.Card c : cMe.getCardsIn(forge.game.zone.ZoneType.Library))
            Assert.assertTrue(c.getName().equals("Grizzly Bears") || c.getName().equals("Forest"), "the seat's own card: " + c.getName());
    }

    /** Audit 5 item 2: Collected Company puts two cards of the seat's own unknown library onto the battlefield; the
     *  copy's library below the known top is a shuffle, so naming them is fiction. A draw spell names nothing (pin). */
    @Test
    public void aPreviewDoesNotNameCardsFromTheSeatsUnknownLibrary() {
        Game g = SeatObservationTest.bareGame();
        Player me = g.getPlayers().get(0);
        for (int i = 0; i < 4; i++) SeatObservationTest.card("Forest", me, forge.game.zone.ZoneType.Battlefield);
        forge.game.card.Card coco = SeatObservationTest.card("Collected Company", me, forge.game.zone.ZoneType.Hand);
        forge.game.card.Card div = SeatObservationTest.card("Divination", me, forge.game.zone.ZoneType.Hand);
        String[] lib = {"Grizzly Bears", "Llanowar Elves", "Elvish Mystic", "Tarmogoyf", "Wild Nacatl", "Kird Ape"};
        for (String n : lib) SeatObservationTest.card(n, me, forge.game.zone.ZoneType.Library);
        forge.game.spellability.SpellAbility s = spellOn(coco), d = spellOn(div);
        s.setActivatingPlayer(me);
        d.setActivatingPlayer(me);
        String report = PlayerLookahead.previewLine(g, me, java.util.Arrays.asList(s), 5L, null);
        System.out.println("[LOOKAHEAD] collected company: " + report);
        Assert.assertTrue(report.contains("board 4 -> 6"), report);
        for (String n : lib) Assert.assertFalse(report.contains(n), "an unknown library card is named: " + report);
        Assert.assertTrue(report.contains("entered the battlefield: 2 unknown cards"), report);
        SeatObservationTest.card("Island", me, forge.game.zone.ZoneType.Battlefield);
        String drawn = PlayerLookahead.previewLine(g, me, java.util.Arrays.asList(d), 5L, null);
        System.out.println("[LOOKAHEAD] divination: " + drawn);
        Assert.assertTrue(drawn.contains("hand 2 -> 3"), drawn);
        // A card the seat knows on top of its library (after its own scry) may be named; the rest may not.
        java.util.List<forge.game.card.Card> cards = new java.util.ArrayList<>(me.getCardsIn(forge.game.zone.ZoneType.Library));
        java.util.Set<Integer> hidden = PlayerLookahead.hiddenFromSeat(g, me, 1, java.util.Collections.emptyMap());
        Assert.assertFalse(hidden.contains(cards.get(0).getId()), "the known top card is hidden");
        Assert.assertTrue(hidden.contains(cards.get(1).getId()), "the card below the known top is not hidden");
    }

    /** A bare two-player game whose seat 0 has an LLM controller answering every pick with {@code answer}. */
    static Player llmSeat(Game g, String answer) {
        Player me = g.getPlayers().get(0);
        PlayerControllerLLM.TEST_PROFILE_OVERRIDE = ContextProfile.V4_FAITHFUL;
        try {
            LineFindingProbeTest.Recorder model = new LineFindingProbeTest.Recorder(answer);
            me.dangerouslySetController(new PlayerControllerLLM(g, me, new forge.ai.LobbyPlayerAi("Seat", null), "Seat", "",
                    model, model, "llm"));
        } finally { PlayerControllerLLM.TEST_PROFILE_OVERRIDE = null; }
        return me;
    }

    /** The seat scries its top card to the bottom: no copy the preview makes may draw it while another card is left
     *  above it (it was reshuffled into the unknown part). After a shuffle the seat knows nothing of the order, and
     *  the copy shuffles everything again. An opponent's library the seat never saw stays blanks. */
    @Test
    public void aCardScriedToTheBottomStaysAtTheBottomOfTheCopy() {
        Game g = SeatObservationTest.bareGame();
        g.getPhaseHandler().devModeSet(forge.game.phase.PhaseType.MAIN1, g.getPlayers().get(0));
        Player me = llmSeat(g, "PICKS: NONE"), rival = g.getPlayers().get(1);
        for (String n : new String[] {"Island", "Mountain", "Forest", "Plains"})
            SeatObservationTest.card(n, me, forge.game.zone.ZoneType.Library);
        for (int i = 0; i < 3; i++) SeatObservationTest.card("Thragtusk", rival, forge.game.zone.ZoneType.Library);
        String scried = me.getCardsIn(forge.game.zone.ZoneType.Library).get(0).getName();
        g.getAction().scry(java.util.Arrays.asList(me), 1, null);
        java.util.List<forge.game.card.Card> lib = new java.util.ArrayList<>(me.getCardsIn(forge.game.zone.ZoneType.Library));
        Assert.assertEquals(lib.get(lib.size() - 1).getName(), scried, "fixture: the scry sent it to the bottom");
        for (int shuffled = 0; shuffled < 2; shuffled++) {
            int drawnIt = 0;
            for (int i = 0; i < 50; i++) {
                forge.ai.simulation.GameCopier copier = new forge.ai.simulation.GameCopier(g);
                Game copy = copier.makeCopy();
                Player cs = copy.getPlayers().get(0);
                Assert.assertTrue(PlayerLookahead.determinize(copy, cs, PlayerLookahead.knowledgeOf(me), copier));
                for (forge.game.card.Card c : copy.getPlayers().get(1).getCardsIn(forge.game.zone.ZoneType.Library))
                    Assert.assertEquals(c.getName(), PlayerLookahead.HIDDEN_CARD_NAME, "a card the seat never saw");
                for (int d = 0; d < 3; d++)   // while another card is left above it
                    for (forge.game.card.Card c : cs.drawCards(1)) if (c.getName().equals(scried)) drawnIt++;
            }
            if (shuffled == 0) Assert.assertEquals(drawnIt, 0, "a copy drew the card the seat put on the bottom");
            else Assert.assertTrue(drawnIt > 0, "after a shuffle the copy must not keep it at the bottom");
            me.shuffle(null);
        }
    }

    /** The seat's Orcish Spy looks at the top three cards of Rival's library: the copy still has only blanks in
     *  Rival's library and hand. A looked-at opponent top is not kept: Rival can reorder it unseen (Ponder, a scry),
     *  and a record checked by names would then pin the real card Rival chose in secret (review of cffde42c). */
    @Test
    public void aRivalsLibraryIsAllBlanksInTheCopyEvenAfterTheSeatLookedAtItsTop() {
        Game g = SeatObservationTest.bareGame();
        g.getPhaseHandler().devModeSet(forge.game.phase.PhaseType.MAIN1, g.getPlayers().get(0));
        Player me = llmSeat(g, "PICKS: NONE"), rival = g.getPlayers().get(1);
        for (String n : new String[] {"Lightning Bolt", "Counterspell", "Thragtusk", "Griselbrand", "Island", "Forest"})
            SeatObservationTest.card(n, rival, forge.game.zone.ZoneType.Library);
        SeatObservationTest.card("Brainstorm", rival, forge.game.zone.ZoneType.Hand);
        forge.game.card.Card spy = SeatObservationTest.card("Orcish Spy", me, forge.game.zone.ZoneType.Battlefield);
        forge.game.spellability.SpellAbility sa = spy.getSpellAbilities().stream()
                .filter(forge.game.spellability.SpellAbility::isActivatedAbility).findFirst().orElseThrow();
        sa.setActivatingPlayer(me);
        sa.getTargets().add(rival);
        g.getStack().add(sa);
        g.getStack().resolveStack();
        for (int i = 0; i < 20; i++) {
            forge.ai.simulation.GameCopier copier = new forge.ai.simulation.GameCopier(g);
            Game copy = copier.makeCopy();
            Player cs = copy.getPlayers().get(0), cr = copy.getPlayers().get(1);
            Assert.assertTrue(PlayerLookahead.determinize(copy, cs, PlayerLookahead.knowledgeOf(me), copier));
            java.util.List<forge.game.card.Card> lib = new java.util.ArrayList<>(cr.getCardsIn(forge.game.zone.ZoneType.Library));
            Assert.assertEquals(lib.size(), 6);
            for (int k = 0; k < lib.size(); k++)
                Assert.assertEquals(lib.get(k).getName(), PlayerLookahead.HIDDEN_CARD_NAME, "copy " + i + " position " + k);
            for (forge.game.card.Card c : cr.getCardsIn(forge.game.zone.ZoneType.Hand))
                Assert.assertEquals(c.getName(), PlayerLookahead.HIDDEN_CARD_NAME, "Rival's unseen hand");
        }
    }

    /** A library for the seat, top first, then the seat's scry 1 sends the top card to the bottom. */
    private static Player scriedToTheBottom(Game g, String... topFirst) {
        g.getPhaseHandler().devModeSet(forge.game.phase.PhaseType.MAIN1, g.getPlayers().get(0));
        Player me = llmSeat(g, "PICKS: NONE");
        for (String n : topFirst) SeatObservationTest.card(n, me, forge.game.zone.ZoneType.Library);
        forge.game.card.Card scried = me.getCardsIn(forge.game.zone.ZoneType.Library).get(0);
        g.getAction().scry(java.util.Arrays.asList(me), 1, null);
        java.util.List<forge.game.card.Card> lib = new java.util.ArrayList<>(me.getCardsIn(forge.game.zone.ZoneType.Library));
        Assert.assertSame(lib.get(lib.size() - 1), scried, "fixture: the scry sent it to the bottom");
        Assert.assertEquals(PlayerLookahead.knowledgeOf(me).bottom, 1, "fixture: the seat knows its bottom card");
        return me;
    }

    /** The names at the bottom of the seat's library in 50 fresh copies of the game. */
    private static java.util.Set<String> copiedBottoms(Game g, Player me) {
        java.util.Set<String> out = new java.util.HashSet<>();
        for (int i = 0; i < 50; i++) {
            forge.ai.simulation.GameCopier copier = new forge.ai.simulation.GameCopier(g);
            Game copy = copier.makeCopy();
            Player cs = copy.getPlayers().get(0);
            Assert.assertTrue(PlayerLookahead.determinize(copy, cs, PlayerLookahead.knowledgeOf(me), copier));
            java.util.List<forge.game.card.Card> lib = new java.util.ArrayList<>(cs.getCardsIn(forge.game.zone.ZoneType.Library));
            out.add(lib.get(lib.size() - 1).getName());
        }
        return out;
    }

    /** Review BLOCKER on e21dc780: the seat scried an Island to the bottom, then a hideaway-like effect put the rest of
     *  the cards it looked at (another Island and a Forest) under it in an order the seat did not choose. The record,
     *  checked by names, held when the other Island landed at the bottom, and the copy pinned that real card. Now any
     *  card entering the library other than on top drops it: the copies' bottoms vary. */
    @Test
    public void cardsPutUnderTheScriedCardDropTheBottomRecord() {
        Game g = SeatObservationTest.bareGame();
        Player me = scriedToTheBottom(g, "Island", "Mountain", "Forest", "Island", "Plains", "Swamp");
        java.util.List<forge.game.card.Card> lib = new java.util.ArrayList<>(me.getCardsIn(forge.game.zone.ZoneType.Library));
        forge.game.card.Card forest = lib.get(1), island = lib.get(2);   // Mountain, Forest, Island, Plains, Swamp, Island
        g.getAction().exile(lib.get(0), null, null);   // the hideaway card
        g.getAction().moveToLibrary(forest, -1, null);   // the rest, "in a random order": the unlucky one
        g.getAction().moveToLibrary(island, -1, null);
        Assert.assertEquals(PlayerLookahead.knowledgeOf(me).bottom, 0, "cards went under the scried one: unknown order");
        Assert.assertTrue(copiedBottoms(g, me).size() > 1, "the copy pinned the real bottom card");
    }

    /** Draws from the top keep what the seat knows of its bottom: the scried card is never drawn while another is left
     *  above it. */
    @Test
    public void drawsFromTheTopKeepTheBottomRecord() {
        Game g = SeatObservationTest.bareGame();
        Player me = scriedToTheBottom(g, "Island", "Mountain", "Forest", "Plains", "Swamp", "Wastes", "Desert");
        forge.game.card.Card scried = me.getCardsIn(forge.game.zone.ZoneType.Library).get(6);
        me.drawCards(3);
        Assert.assertEquals(PlayerLookahead.knowledgeOf(me).bottom, 1, "three draws from the top");
        Assert.assertEquals(copiedBottoms(g, me), java.util.Collections.singleton(scried.getName()));
    }

    /** A Ponder-like reorder of the top (library to library) after the scry drops the bottom record: it is kept only
     *  through draws, mills and exiles from the top and cards put on top (lose knowledge rather than risk a leak). */
    @Test
    public void aReorderAfterTheScryDropsTheBottomRecord() {
        Game g = SeatObservationTest.bareGame();
        Player me = scriedToTheBottom(g, "Island", "Mountain", "Forest", "Plains");
        forge.game.card.Card second = me.getCardsIn(forge.game.zone.ZoneType.Library).get(1);
        g.getAction().moveToLibrary(second, 0, null);
        Assert.assertEquals(PlayerLookahead.knowledgeOf(me).bottom, 0);
    }

    /** The seat's known library top (its scry kept two cards, in its order) is checked by events, not by names: an
     *  opponent's unseen reorder of those two (a fateseal) left the old name check dropping the first and keeping the
     *  card the opponent chose to put on top, which the seat cannot know. */
    @Test
    public void anUnseenReorderOfTheSeatsKnownTopForgetsIt() {
        Game g = SeatObservationTest.bareGame();
        g.getPhaseHandler().devModeSet(forge.game.phase.PhaseType.MAIN1, g.getPlayers().get(0));
        Player me = llmSeat(g, "PICKS: 1,2");
        for (String n : new String[] {"Lightning Bolt", "Counterspell", "Island", "Forest"})
            SeatObservationTest.card(n, me, forge.game.zone.ZoneType.Library);
        g.getAction().scry(java.util.Arrays.asList(me), 2, null);
        SeatObservation obs = ((PlayerControllerLLM) me.getController()).observer();
        Assert.assertEquals(obs.ownTopText(), "  library top (known to you, top first): 1) Lightning Bolt, 2) Counterspell\n",
                "fixture: the scry kept both");
        Assert.assertEquals(PlayerLookahead.knowledgeOf(me).bottom, 0, "fixture: nothing went to the bottom");
        g.getAction().moveToLibrary(me.getCardsIn(forge.game.zone.ZoneType.Library).get(1), 0, null);   // Rival's choice
        Assert.assertEquals(obs.ownTopText(), "", "the seat does not know the order a rival chose");
        Assert.assertEquals(PlayerLookahead.knowledgeOf(me).top, 0);
    }

    /** The seat's own draws keep the rest of its known top; a card put on top of it (unseen order) forgets it. */
    @Test
    public void drawsKeepTheSeatsKnownTop() {
        Game g = SeatObservationTest.bareGame();
        g.getPhaseHandler().devModeSet(forge.game.phase.PhaseType.MAIN1, g.getPlayers().get(0));
        Player me = llmSeat(g, "PICKS: 1,2,3");
        for (String n : new String[] {"Lightning Bolt", "Counterspell", "Island", "Forest"})
            SeatObservationTest.card(n, me, forge.game.zone.ZoneType.Library);
        g.getAction().scry(java.util.Arrays.asList(me), 3, null);
        SeatObservation obs = ((PlayerControllerLLM) me.getController()).observer();
        me.drawCards(1);
        Assert.assertEquals(obs.ownTopText(), "  library top (known to you, top first): 1) Counterspell, 2) Island\n");
        forge.game.card.Card bolt = me.getCardsIn(forge.game.zone.ZoneType.Hand).get(0);
        g.getAction().moveToLibrary(me.getCardsIn(forge.game.zone.ZoneType.Library).get(2), 1, null);
        Assert.assertEquals(obs.ownTopText(), "  library top (known to you, top first): 1) Counterspell\n",
                "a card put second from the top: what is above it stays known");
        Assert.assertNotNull(bolt);
    }

    /** A rival's effect moves the seat's known top two and leaves them in the SAME order (the second put on top,
     *  then the new second): the ids on top match the record, so only the event rule drops it. The seat saw two
     *  moves it did not choose; it cannot know the order was kept. */
    @Test
    public void aRivalsReorderThatKeepsTheOrderStillForgetsTheKnownTop() {
        Game g = SeatObservationTest.bareGame();
        g.getPhaseHandler().devModeSet(forge.game.phase.PhaseType.MAIN1, g.getPlayers().get(0));
        Player me = llmSeat(g, "PICKS: 1,2");
        for (String n : new String[] {"Lightning Bolt", "Counterspell", "Island", "Forest"})
            SeatObservationTest.card(n, me, forge.game.zone.ZoneType.Library);
        g.getAction().scry(java.util.Arrays.asList(me), 2, null);
        SeatObservation obs = ((PlayerControllerLLM) me.getController()).observer();
        Assert.assertEquals(obs.ownTopText(), "  library top (known to you, top first): 1) Lightning Bolt, 2) Counterspell\n",
                "fixture: the scry kept both");
        java.util.List<forge.game.card.Card> before = new java.util.ArrayList<>(me.getCardsIn(forge.game.zone.ZoneType.Library));
        g.getAction().moveToLibrary(me.getCardsIn(forge.game.zone.ZoneType.Library).get(1), 0, null);
        g.getAction().moveToLibrary(me.getCardsIn(forge.game.zone.ZoneType.Library).get(1), 0, null);
        Assert.assertEquals(me.getCardsIn(forge.game.zone.ZoneType.Library).subList(0, 2), before.subList(0, 2),
                "fixture: the same two cards, in the same order");
        Assert.assertEquals(obs.ownTopText(), "", "the seat cannot know a rival kept its order");
        Assert.assertEquals(PlayerLookahead.knowledgeOf(me).top, 0);
    }

    /** The seat's known bottom card is exiled face down from the bottom and put back there: the bottom ids match the
     *  record again, so only the event rule (a card left other than from the top) drops it. */
    @Test
    public void aCardExiledFromTheBottomDropsTheBottomRecord() {
        Game g = SeatObservationTest.bareGame();
        Player me = scriedToTheBottom(g, "Island", "Mountain", "Forest", "Plains");
        java.util.List<forge.game.card.Card> lib = new java.util.ArrayList<>(me.getCardsIn(forge.game.zone.ZoneType.Library));
        forge.game.card.Card bottom = lib.get(lib.size() - 1);
        forge.game.card.Card exiled = g.getAction().exile(bottom, null, null);
        exiled.turnFaceDown(true);
        g.getAction().moveToLibrary(exiled, -1, null);
        lib = new java.util.ArrayList<>(me.getCardsIn(forge.game.zone.ZoneType.Library));
        Assert.assertEquals(lib.get(lib.size() - 1).getId(), bottom.getId(), "fixture: the same card is at the bottom");
        Assert.assertEquals(PlayerLookahead.knowledgeOf(me).bottom, 0, "the seat cannot know the same card came back");
    }

    /** Audit item 4: a rival exiles the middle card of the seat's known top three face down (a card the seat cannot
     *  identify): the remaining names would say which card left, so the run from that place down is forgotten. */
    @Test
    public void aKnownTopCardExiledFaceDownForgetsTheRunBelowIt() {
        Game g = SeatObservationTest.bareGame();
        g.getPhaseHandler().devModeSet(forge.game.phase.PhaseType.MAIN1, g.getPlayers().get(0));
        Player me = llmSeat(g, "PICKS: 1,2,3");
        for (String n : new String[] {"Lightning Bolt", "Counterspell", "Island", "Forest"})
            SeatObservationTest.card(n, me, forge.game.zone.ZoneType.Library);
        g.getAction().scry(java.util.Arrays.asList(me), 3, null);
        SeatObservation obs = ((PlayerControllerLLM) me.getController()).observer();
        Assert.assertEquals(obs.ownTopText(),
                "  library top (known to you, top first): 1) Lightning Bolt, 2) Counterspell, 3) Island\n", "fixture");
        forge.game.card.Card exiled = g.getAction().exile(me.getCardsIn(forge.game.zone.ZoneType.Library).get(1), null, null);
        exiled.turnFaceDown(true);   // the engine turns it face down after the move, as Gonti's exile does
        Assert.assertEquals(obs.ownTopText(), "  library top (known to you, top first): 1) Lightning Bolt\n",
                "a card the seat cannot identify left the run: it does not know which, so the rest is gone");
    }

    /** The same exile face up: the seat sees which card left, and the rest of the run keeps its order. */
    @Test
    public void aKnownTopCardExiledFaceUpKeepsTheRestOfTheRun() {
        Game g = SeatObservationTest.bareGame();
        g.getPhaseHandler().devModeSet(forge.game.phase.PhaseType.MAIN1, g.getPlayers().get(0));
        Player me = llmSeat(g, "PICKS: 1,2,3");
        for (String n : new String[] {"Lightning Bolt", "Counterspell", "Island", "Forest"})
            SeatObservationTest.card(n, me, forge.game.zone.ZoneType.Library);
        g.getAction().scry(java.util.Arrays.asList(me), 3, null);
        SeatObservation obs = ((PlayerControllerLLM) me.getController()).observer();
        obs.ownTopText();
        g.getAction().exile(me.getCardsIn(forge.game.zone.ZoneType.Library).get(1), null, null);
        Assert.assertEquals(obs.ownTopText(), "  library top (known to you, top first): 1) Lightning Bolt, 2) Island\n");
    }
}
