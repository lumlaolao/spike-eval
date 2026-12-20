package forge.spike;

import org.testng.Assert;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import forge.card.CardStateName;
import forge.game.Game;
import forge.game.GameActionUtil;
import forge.game.card.Card;
import forge.game.phase.PhaseType;
import forge.game.player.Player;
import forge.game.spellability.OptionalCost;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;

import static forge.spike.LineFindingProbeTest.bareGame;
import static forge.spike.LineFindingProbeTest.card;

/**
 * Facts a player at the table knows that the seat's state left out (audit 8, 2026-12-20): how a spell on the
 * stack was cast, a card's other face, the adjusted cost of a play, the ring-bearer, a token's text, the turn
 * order, queued extra turns and draws, and an opponent's hidden moves. Each test was red for the audit's reason.
 */
public class SeatReadsTest {

    @BeforeClass
    public void init() { new LineFindingProbeTest().initializeModel(); }

    static String render(Game g) {
        return SeatObservationTest.render(SeatObservationTest.observerFor(g, 0), "");
    }

    static String line(String r, String label) {
        int at = r.indexOf(label);
        Assert.assertTrue(at >= 0, "no " + label + " in:\n" + r);
        int end = r.indexOf('\n', at);
        return r.substring(at, end < 0 ? r.length() : end);
    }

    static String stackLine(Game g) { return line(render(g), SeatObservation.STACK_LINE); }

    /** Puts {@code sa} of {@code c} on the stack as {@code who}'s spell, the way the engine casts it. */
    static void cast(Game g, Card c, SpellAbility sa, Player who) {
        sa.setActivatingPlayer(who);
        sa.setHostCard(g.getAction().moveToStack(c, sa));
        g.getStack().add(sa);
    }

    /** Into the Roil reads "if this spell was kicked, draw a card" kicked or not; the stack now says which. */
    @Test
    public void aKickedSpellOnTheStackSaysSo() {
        String[] lines = new String[2];
        for (int kicked = 0; kicked < 2; kicked++) {
            Game g = bareGame(PhaseType.MAIN1);
            Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
            Card bear = card("Grizzly Bears", me, ZoneType.Battlefield);
            Card roil = card("Into the Roil", rival, ZoneType.Hand);
            SpellAbility sa = roil.getFirstSpellAbility();
            if (kicked == 1) sa.addOptionalCost(OptionalCost.Kicker1);
            sa.getTargets().add(bear);
            cast(g, roil, sa, rival);
            lines[kicked] = stackLine(g);
        }
        Assert.assertFalse(lines[0].contains("kicked]"), lines[0]);
        Assert.assertTrue(lines[1].contains("#1 spell Into the Roil @2 (Rival) [kicked]: "), lines[1]);
    }

    /** A flashback spell is cast from the graveyard and exiled as it leaves the stack. */
    @Test
    public void aFlashbackSpellOnTheStackSaysWhereFromAndWhereTo() {
        Game g = bareGame(PhaseType.MAIN1);
        Player rival = g.getPlayers().get(1);
        g.getPhaseHandler().devModeSet(PhaseType.MAIN1, rival);
        Card looting = card("Faithless Looting", rival, ZoneType.Graveyard);
        SpellAbility fb = null;
        for (SpellAbility a : GameActionUtil.getAlternativeCosts(looting.getFirstSpellAbility(), rival, false))
            if (a.isFlashback()) fb = a;
        Assert.assertNotNull(fb, "no flashback ability");
        cast(g, looting, fb, rival);
        String l = stackLine(g);
        Assert.assertTrue(l.contains("[cast from graveyard: flashback; exiled as it leaves the stack]"), l);
    }

    /** The handle the state gives the first object named {@code name}. */
    static int handleOf(String r, String name) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile(java.util.regex.Pattern.quote(name) + "[^@\\n]*@(\\d+)").matcher(r);
        Assert.assertTrue(m.find(), "no handle for " + name + " in:\n" + r);
        return Integer.parseInt(m.group(1));
    }

    /** The opponent's Delver of Secrets: a player at the table can read its back, a 3/2 flier. */
    @Test
    public void inspectReadsADoubleFacedCardsOtherFace() {
        Game g = bareGame(PhaseType.MAIN1);
        card("Delver of Secrets", g.getPlayers().get(1), ZoneType.Battlefield);
        SeatObservation o = SeatObservationTest.observerFor(g, 0);
        String r = SeatObservationTest.render(o, "");
        String seen = o.inspect("@" + handleOf(r, "Delver of Secrets"));
        Assert.assertTrue(seen.contains("\nother face: Insectile Aberration | Creature - Human Insect 3/2 — Flying"), seen);
        Assert.assertFalse(seen.matches("(?s).*\\(\\d+\\).*"), seen);
        Assert.assertTrue(o.inspect("Delver of Secrets").contains("other face: Insectile Aberration"),
                o.inspect("Delver of Secrets"));
    }

    /** A modal double-faced card in the seat's deck (so in its hand) shows both faces, either can be played;
     *  an adventurer shows its adventure. */
    @Test
    public void theDeckTextShowsBothFacesOfACard() {
        forge.deck.Deck d = new forge.deck.Deck();
        d.getMain().add(forge.model.FModel.getMagicDb().getCommonCards().getCard("Valakut Awakening"), 1);
        d.getMain().add(forge.model.FModel.getMagicDb().getCommonCards().getCard("Bonecrusher Giant"), 1);
        String t = LlmSpikeGui.cardText(d, true, true);
        Assert.assertTrue(t.contains("// other face: Valakut Stoneforge | Land"), t);
        Assert.assertTrue(t.contains("// other face: Stomp {1}{R} | Instant - Adventure — "), t);
    }

    /** The opponent's seen-cards block (cardTextLine) carries the other face too. */
    @Test
    public void theOpponentCardBlockShowsTheOtherFace() {
        Game g = bareGame(PhaseType.MAIN1);
        card("Delver of Secrets", g.getPlayers().get(1), ZoneType.Battlefield);
        String r = render(g);
        Assert.assertTrue(r.contains("// other face: Insectile Aberration | Creature - Human Insect 3/2 — Flying"), r);
    }

    static String castLabel(Card c, Player who) {
        SpellAbility sa = c.getFirstSpellAbility();
        sa.setActivatingPlayer(who);
        return PlayerControllerLLM.faithfulSaLabel(sa, c.getName() + " @N");
    }

    /** Thalia, Guardian of Thraben makes Brainstorm cost {1}{U}: the menu showed {U}. Without Thalia the label is
     *  the one it always was. */
    @Test
    public void theMenuCostIncludesACostIncrease() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card bs = card("Brainstorm", me, ZoneType.Hand);
        String before = castLabel(bs, me);
        Assert.assertTrue(before.startsWith("Brainstorm @N {U} ["), before);
        card("Thalia, Guardian of Thraben", rival, ZoneType.Battlefield);
        String taxed = castLabel(bs, me);
        Assert.assertEquals(taxed, before.replace("Brainstorm @N {U} [", "Brainstorm @N {1}{U} ["));
    }

    /** A commander cast once before costs {2} more from the command zone. */
    @Test
    public void theMenuCostIncludesCommanderTax() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card cmd = card("Grizzly Bears", me, ZoneType.Command);
        me.addCommander(cmd);
        String first = castLabel(cmd, me);
        Assert.assertTrue(first.contains(" — cost: {1}{G} ["), first);
        me.incCommanderCast(cmd);
        String second = castLabel(cmd, me);
        Assert.assertEquals(second, first.replace(" — cost: {1}{G} [", " — cost: {3}{G} ["));
    }

    /** The Ring's chosen creature is public: the board marks it. */
    @Test
    public void theRingBearerIsMarked() {
        Game g = bareGame(PhaseType.MAIN1);
        Card bear = card("Grizzly Bears", g.getPlayers().get(1), ZoneType.Battlefield);
        card("Grizzly Bears", g.getPlayers().get(1), ZoneType.Battlefield);
        bear.setRingBearer(true);
        String r = render(g);
        Assert.assertEquals(r.split("\\[ring-bearer\\]", -1).length, 2, r);
    }

    static Card token(String script, Player p) {
        Card host = card("Grizzly Bears", p, ZoneType.Exile);
        SpellAbility sa = forge.game.ability.AbilityFactory.getAbility(
                "AB$ Token | Cost$ 0 | TokenScript$ " + script + " | SpellDescription$ make a token.", host);
        Card t = forge.game.card.token.TokenInfo.getProtoType(script, sa, p);
        t.setGamePieceType(forge.card.GamePieceType.TOKEN);
        t.setGameTimestamp(p.getGame().getNextTimestamp());
        p.getZone(ZoneType.Battlefield).add(t);
        return t;
    }

    /** The opponent's Treasure: its rules text reaches the seat as a card's does (noteText skipped tokens). */
    @Test
    public void aTokensRulesTextIsShown() {
        Game g = bareGame(PhaseType.MAIN1);
        token("c_a_treasure_sac", g.getPlayers().get(1));
        token("c_a_food_sac", g.getPlayers().get(0));
        String r = render(g);
        Assert.assertTrue(r.contains("Artifact - Treasure — {T}, Sacrifice this token: Add one mana of any color."), r);
        Assert.assertTrue(r.contains("Artifact - Food — {2}, {T}, Sacrifice this token: You gain 3 life."), r);
    }

    /** A token copy of a card says what it copies; a copy of a spell on the stack says it is a copy. */
    @Test
    public void copiesAreMarked() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card bear = card("Grizzly Bears", rival, ZoneType.Battlefield);
        SpellAbility cp = forge.game.ability.AbilityFactory.getAbility("AB$ CopyPermanent | Cost$ 0 | Defined$ Self", bear);
        Card copy = forge.game.ability.effects.CopyPermanentEffect.getProtoType(cp, bear, rival);
        copy.setGameTimestamp(g.getNextTimestamp());
        rival.getZone(ZoneType.Battlefield).add(copy);
        Card bolt = card("Lightning Bolt", me, ZoneType.Hand);
        SpellAbility sa = bolt.getFirstSpellAbility();
        sa.getTargets().add(rival);
        cast(g, bolt, sa, me);
        SpellAbility twin = forge.game.card.CardFactory.copySpellAbilityAndPossiblyHost(sa, sa, me);
        g.getStack().add(twin);
        String r = render(g);
        Assert.assertEquals(r.split("\\[token copy of Grizzly Bears\\]", -1).length, 2, r);
        String st = line(r, SeatObservation.STACK_LINE);
        Assert.assertTrue(st.contains("#2 spell Lightning Bolt") && st.matches(".*#2 spell Lightning Bolt @\\d+ \\(you\\) \\[copy\\].*"), st);
        Assert.assertFalse(st.matches(".*#1 spell Lightning Bolt @\\d+ \\(you\\) \\[copy\\].*"), st);
    }

    /** With four players the turn order is shown once, from the active player; reversed, it reads reversed. Two
     *  players: no line. */
    @Test
    public void multiplayerShowsTheTurnOrder() {
        Game g = bareGame(PhaseType.MAIN1, 4);
        String r = render(g);
        Assert.assertEquals(line(r, "TURN ORDER"), "TURN ORDER (active player first): you, Rival, Third, Fourth");
        g.reverseTurnOrder();
        g.getPhaseHandler().devModeSet(PhaseType.MAIN1, g.getPlayers().get(2));
        Assert.assertEquals(line(render(g), "TURN ORDER"), "TURN ORDER (active player first): Third, Rival, you, Fourth");
        Assert.assertFalse(render(bareGame(PhaseType.MAIN1)).contains("TURN ORDER"));
    }

    /** A queued extra turn and the cards a player drew this turn beyond the draw step's are on the player's line. */
    @Test
    public void extraTurnsAndDrawsAreShownWhenNotZero() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        card("Island", me, ZoneType.Library);
        me.drawCards(1);   // the active player's draw step: not news
        String quiet = render(g);
        Assert.assertFalse(quiet.contains("extra turn") || quiet.contains("drew"), quiet);
        card("Island", rival, ZoneType.Library);
        card("Island", rival, ZoneType.Library);
        rival.drawCards(2);
        g.getPhaseHandler().addExtraTurn(rival);
        String r = render(g);
        String opp = line(r, "OPP [Rival]");
        Assert.assertTrue(opp.contains(" | drew 2 this turn"), opp);
        Assert.assertTrue(opp.contains(" | extra turns queued 1"), opp);
        Assert.assertFalse(line(r, "YOU").contains("drew"), r);
    }

    static String history(SeatObservation o) {
        o.capture();
        return GameHistory.renderEvents(o.events(), ContextProfile.V4_FAITHFUL, -1).text;
    }

    /** The opponent's Demonic Tutor moves a card from its library to its hand: the table sees that a card went,
     *  not which. The seat's history must say so, without a name. */
    @Test
    public void anOpponentsTutorLeavesAHistoryLine() {
        Game g = bareGame(PhaseType.MAIN1);
        Player rival = g.getPlayers().get(1);
        g.getPhaseHandler().devModeSet(PhaseType.MAIN1, rival);
        card("Griselbrand", rival, ZoneType.Library);
        card("Emrakul, the Aeons Torn", rival, ZoneType.Library);
        SeatObservation o = SeatObservationTest.observerFor(g, 0);
        render(g);
        Card tutor = card("Demonic Tutor", rival, ZoneType.Hand);
        cast(g, tutor, tutor.getFirstSpellAbility(), rival);
        g.getStack().resolveStack();
        Assert.assertEquals(rival.getCardsIn(ZoneType.Hand).size(), 1, "fixture: the tutor found a card");
        String h = history(o);
        Assert.assertTrue(h.contains("1 card went from Rival's library to Rival's hand (not revealed)"), h);
        Assert.assertFalse(h.contains("Griselbrand") || h.contains("Emrakul"), h);
        rival.drawCards(1);   // a draw is a library-to-hand move too, and is not one of these
        String after = history(o);
        Assert.assertEquals(after.split("from Rival's library to Rival's hand", -1).length, 2, after);
    }

    /** A token copy of the opponent's face-down morph (an Exalted Angel) copies only the face-down 2/2 (rule
     *  707.2); the engine builds the token from the hidden card's paper card. The hidden name appears nowhere. */
    @Test
    public void aTokenCopyOfAFaceDownPermanentDoesNotNameIt() {
        Game g = bareGame(PhaseType.MAIN1);
        Player rival = g.getPlayers().get(1);
        Card angel = card("Exalted Angel", rival, ZoneType.Battlefield);
        angel.turnFaceDown(true);
        SpellAbility cp = forge.game.ability.AbilityFactory.getAbility("AB$ CopyPermanent | Cost$ 0 | Defined$ Self", angel);
        Card copy = forge.game.ability.effects.CopyPermanentEffect.getProtoType(cp, angel, rival);
        copy.setGameTimestamp(g.getNextTimestamp());
        rival.getZone(ZoneType.Battlefield).add(copy);
        Assert.assertEquals(copy.getPaperCard().getName(), "Exalted Angel", "fixture: the engine's token carries it");
        SeatObservation o = SeatObservationTest.observerFor(g, 0);
        String r = SeatObservationTest.render(o, "");
        Assert.assertFalse(r.contains("Exalted Angel"), r);
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("@(\\d+)").matcher(r);
        while (m.find()) {
            String seen = o.inspect("@" + m.group(1));
            Assert.assertFalse(seen.contains("Exalted Angel"), seen);
        }
    }

    /** Rival draws for its turn and casts a Demonic Tutor; the turn ends (cleanup clears the drawn marks) before
     *  the seat renders anything. The tutor leaves its line; the draw leaves none. */
    @Test
    public void anOpponentsDrawIsNotAnUnrevealedMoveAfterTheTurnEnds() {
        Game g = bareGame(PhaseType.MAIN1);
        Player rival = g.getPlayers().get(1);
        for (int i = 0; i < 3; i++) card("Island", rival, ZoneType.Library);
        SeatObservation o = SeatObservationTest.observerFor(g, 0);
        SeatObservationTest.render(o, "");
        g.getPhaseHandler().devModeSet(PhaseType.DRAW, rival);
        rival.drawCards(1);
        g.getPhaseHandler().devModeSet(PhaseType.MAIN1, rival);
        Card tutor = card("Demonic Tutor", rival, ZoneType.Hand);
        cast(g, tutor, tutor.getFirstSpellAbility(), rival);
        g.getStack().resolveStack();
        Assert.assertEquals(rival.getCardsIn(ZoneType.Hand).size(), 2, "fixture: a draw and a tutored card");
        rival.onCleanupPhase();
        String h = history(o);
        Assert.assertEquals(h.split("\\(not revealed\\)", -1).length, 2, h);
        Assert.assertFalse(h.contains("2 cards"), h);
    }

    /** Rival's Sylvan Scrying reveals the land it finds: the reveal is told, and no "(not revealed)" line. The
     *  seat has its own controller here, so the engine's reveal reaches the observer. */
    @Test
    public void aRevealedTutoredCardHasNoUnrevealedLine() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        g.getPhaseHandler().devModeSet(PhaseType.MAIN1, rival);
        card("Forest", rival, ZoneType.Library);
        card("Lightning Bolt", rival, ZoneType.Library);
        PlayerControllerLLM.TEST_PROFILE_OVERRIDE = ContextProfile.V4_FAITHFUL;
        PlayerControllerLLM ctrl;
        try {
            LineFindingProbeTest.Recorder model = new LineFindingProbeTest.Recorder("PICKS: NONE");
            ctrl = new PlayerControllerLLM(g, me, new forge.ai.LobbyPlayerAi("Seat", null), "Seat", "", model, model, "random");
        } finally { PlayerControllerLLM.TEST_PROFILE_OVERRIDE = null; }
        me.dangerouslySetController(ctrl);
        SeatObservation o = ctrl.observer();
        SeatObservationTest.render(o, "");
        Card scry = card("Sylvan Scrying", rival, ZoneType.Hand);
        cast(g, scry, scry.getFirstSpellAbility(), rival);
        g.getStack().resolveStack();
        Assert.assertEquals(rival.getCardsIn(ZoneType.Hand).size(), 1, "fixture: the land was found");
        String h = history(o);
        Assert.assertTrue(h.contains("Forest"), h);
        Assert.assertFalse(h.contains("(not revealed)"), h);
    }

    /** The seat's own Praetor's Grasp exiles a card face down from Rival's library, and the seat may look at it:
     *  no line names Rival as the actor, and none says the card was not revealed. */
    @Test
    public void theSeatsOwnFaceDownExileOfARivalsCardLeavesNoUnrevealedLine() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        card("Griselbrand", rival, ZoneType.Library);
        card("Island", rival, ZoneType.Library);
        SeatObservation o = SeatObservationTest.observerFor(g, 0);
        SeatObservationTest.render(o, "");
        Card grasp = card("Praetor's Grasp", me, ZoneType.Hand);
        SpellAbility sa = grasp.getFirstSpellAbility();
        sa.getTargets().add(rival);
        cast(g, grasp, sa, me);
        g.getStack().resolveStack();
        Assert.assertEquals(rival.getCardsIn(ZoneType.Exile).size(), 1, "fixture: a card was exiled");
        Card gone = rival.getCardsIn(ZoneType.Exile).get(0);
        Assert.assertTrue(gone.isFaceDown(), "fixture: exiled face down");
        String h = history(o), name = gone.getState(CardStateName.Original).getName();
        Assert.assertFalse(h.contains("(not revealed)") || h.contains("Rival exiled"), h);
        String r = SeatObservationTest.render(o, "");
        Assert.assertTrue(r.contains(name), "the seat may look at " + name + ":\n" + r);
    }

    /** Rival's hideaway land exiles one of its top four cards face down, and only Rival may look at it: the seat's
     *  history says a card went, and names none of the four. */
    @Test
    public void anOpponentsHideawayLeavesAFaceDownExileLine() {
        Game g = bareGame(PhaseType.MAIN1);
        Player rival = g.getPlayers().get(1);
        g.getPhaseHandler().devModeSet(PhaseType.MAIN1, rival);
        String[] lib = {"Griselbrand", "Emrakul, the Aeons Torn", "Lightning Bolt", "Counterspell", "Island"};
        for (String n : lib) card(n, rival, ZoneType.Library);
        SeatObservation o = SeatObservationTest.observerFor(g, 0);
        SeatObservationTest.render(o, "");
        Card land = card("Windbrisk Heights", rival, ZoneType.Hand);
        g.getAction().moveToPlay(land, rival, null, null);
        g.getTriggerHandler().runWaitingTriggers();
        g.getStack().addAllTriggeredAbilitiesToStack();
        g.getStack().resolveStack();
        Assert.assertEquals(rival.getCardsIn(ZoneType.Exile).size(), 1, "fixture: hideaway exiled a card");
        Assert.assertTrue(rival.getCardsIn(ZoneType.Exile).get(0).isFaceDown(), "fixture: face down");
        String h = history(o);
        Assert.assertTrue(h.contains("1 card went from Rival's library to exile face down (not revealed)"), h);
        for (String n : lib) Assert.assertFalse(h.contains(n), n + " named in:\n" + h);
        String r = SeatObservationTest.render(o, "");   // a face-down card's getName() is "": check every name
        for (String n : lib) Assert.assertFalse(r.contains(n), n + " in:\n" + r);
    }

    /** Rival's Praetor's Grasp exiles a card of the SEAT's library face down; only Rival may look at it. The seat
     *  learns that a card of its library went, not which. */
    @Test
    public void aRivalsFaceDownExileOfTheSeatsCardLeavesALine() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        g.getPhaseHandler().devModeSet(PhaseType.MAIN1, rival);
        card("Griselbrand", me, ZoneType.Library);
        card("Island", me, ZoneType.Library);
        SeatObservation o = SeatObservationTest.observerFor(g, 0);
        SeatObservationTest.render(o, "");
        Card grasp = card("Praetor's Grasp", rival, ZoneType.Hand);
        SpellAbility sa = grasp.getFirstSpellAbility();
        sa.getTargets().add(me);
        cast(g, grasp, sa, rival);
        g.getStack().resolveStack();
        Assert.assertEquals(me.getCardsIn(ZoneType.Exile).size(), 1, "fixture: a card was exiled");
        String gone = me.getCardsIn(ZoneType.Exile).get(0).getState(CardStateName.Original).getName();
        Assert.assertFalse(gone.isEmpty(), "fixture: the exiled card's own name");
        String h = history(o);
        Assert.assertTrue(h.contains("1 card went from Seat's library to exile face down (not revealed)"), h);
        Assert.assertFalse(h.contains(gone), h);
        String r = SeatObservationTest.render(o, "");
        Assert.assertFalse(r.contains(gone), gone + " in:\n" + r);
    }

    /** The seat's Extract exiles a card of Rival's library face up: the engine's log tells it; no second line. */
    @Test
    public void aFaceUpExileFromALibraryHasNoUnrevealedLine() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        card("Griselbrand", rival, ZoneType.Library);
        card("Island", rival, ZoneType.Library);
        SeatObservation o = SeatObservationTest.observerFor(g, 0);
        SeatObservationTest.render(o, "");
        Card ex = card("Extract", me, ZoneType.Hand);
        SpellAbility sa = ex.getFirstSpellAbility();
        sa.getTargets().add(rival);
        cast(g, ex, sa, me);
        g.getStack().resolveStack();
        Assert.assertEquals(rival.getCardsIn(ZoneType.Exile).size(), 1, "fixture: a card was exiled");
        Assert.assertFalse(rival.getCardsIn(ZoneType.Exile).get(0).isFaceDown(), "fixture: face up");
        Assert.assertFalse(history(o).contains("(not revealed)"), history(o));
    }

    /** Rival's Brainstorm puts two cards from its hand back on its library: a line with the count, no names. */
    @Test
    public void anOpponentsBrainstormPutBackLeavesACountLine() {
        Game g = bareGame(PhaseType.MAIN1);
        Player rival = g.getPlayers().get(1);
        g.getPhaseHandler().devModeSet(PhaseType.MAIN1, rival);
        String[] names = {"Griselbrand", "Emrakul, the Aeons Torn", "Lightning Bolt", "Counterspell", "Island"};
        for (int i = 0; i < 3; i++) card(names[i], rival, ZoneType.Library);
        for (int i = 3; i < 5; i++) card(names[i], rival, ZoneType.Hand);
        SeatObservation o = SeatObservationTest.observerFor(g, 0);
        SeatObservationTest.render(o, "");
        Card bs = card("Brainstorm", rival, ZoneType.Hand);
        cast(g, bs, bs.getFirstSpellAbility(), rival);
        g.getStack().resolveStack();
        Assert.assertEquals(rival.getCardsIn(ZoneType.Library).size(), 2, "fixture: two went back");
        String h = history(o);
        Assert.assertTrue(h.contains("2 cards went from Rival's hand to Rival's library (not revealed)"), h);
        for (String n : names) Assert.assertFalse(h.contains(n), n + " named in:\n" + h);
    }

    /** A copy of a kicked spell is kicked too (rule 707.10): the copy's line says so. */
    @Test
    public void aCopyOfAKickedSpellIsMarkedKicked() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card bear = card("Grizzly Bears", me, ZoneType.Battlefield);
        Card roil = card("Into the Roil", rival, ZoneType.Hand);
        SpellAbility sa = roil.getFirstSpellAbility();
        sa.addOptionalCost(OptionalCost.Kicker1);
        sa.getTargets().add(bear);
        cast(g, roil, sa, rival);
        g.getStack().add(forge.game.card.CardFactory.copySpellAbilityAndPossiblyHost(sa, sa, rival));
        String st = stackLine(g);
        Assert.assertTrue(st.matches(".*#2 spell Into the Roil @\\d+ \\(Rival\\) \\[copy\\] \\[kicked\\]: .*"), st);
    }

    /** The legacy profiles are frozen byte for byte: their deck text has no other face; the faithful one has. */
    @Test
    public void onlyTheFaithfulDeckTextShowsTheOtherFace() {
        forge.deck.Deck d = new forge.deck.Deck();
        d.getMain().add(forge.model.FModel.getMagicDb().getCommonCards().getCard("Delver of Secrets"), 1);
        String old = "YOUR CARDS (what each card in your deck does):\n  Delver of Secrets {U} — At the beginning of your upkeep, look at the top card of your library. You may reveal that card. If an instant or sorcery card is revealed this way, transform Delver of Secrets.\n";
        try {
            PlayerControllerLLM.TEST_PROFILE_OVERRIDE = ContextProfile.V3_COMPACT;
            String legacy = LlmSpikeGui.withDecklist("plan", d);
            Assert.assertTrue(legacy.endsWith(old), legacy);
            Assert.assertEquals(LlmSpikeGui.cardText(d), old.substring(old.indexOf('\n') + 1));
            PlayerControllerLLM.TEST_PROFILE_OVERRIDE = ContextProfile.V4_FAITHFUL;
            String faithful = LlmSpikeGui.withDecklist("plan", d);
            Assert.assertTrue(faithful.contains(" // other face: Insectile Aberration"), faithful);
        } finally { PlayerControllerLLM.TEST_PROFILE_OVERRIDE = null; }
    }

    /** The draw step's one card is not news: the active player's line says "drew" from 2, another player's from 1,
     *  so a plain state stays as it was. */
    @Test
    public void onlyADrawBeyondTheNormalOneIsShown() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        for (int i = 0; i < 3; i++) { card("Island", me, ZoneType.Library); card("Island", rival, ZoneType.Library); }
        me.drawCards(1);
        String r = render(g);
        Assert.assertFalse(r.contains("drew"), r);
        me.drawCards(1);
        rival.drawCards(1);
        r = render(g);
        Assert.assertTrue(line(r, "YOU").contains(" | drew 2 this turn"), r);
        Assert.assertTrue(line(r, "OPP [Rival]").contains(" | drew 1 this turn"), r);
    }

    /** Water Whip's waterbend {5} is paid partly by tapping: the menu shows the cost before any helper, not a cost
     *  as if every creature were tapped. With three Bears the label is the label without them. */
    @Test
    public void theMenuCostIgnoresWaterbendHelpers() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        LineFindingProbeTest.Recorder model = new LineFindingProbeTest.Recorder("PICKS: NONE");
        me.dangerouslySetController(new PlayerControllerLLM(g, me, new forge.ai.LobbyPlayerAi("Seat", null), "Seat", "",
                model, model, "random"));
        Card whip = card("Water Whip", me, ZoneType.Hand);
        String bare = castLabel(whip, me);
        Assert.assertTrue(bare.startsWith("Water Whip @N {5}{U}{U} ["), bare);
        for (int i = 0; i < 3; i++) card("Grizzly Bears", me, ZoneType.Battlefield);
        Assert.assertEquals(castLabel(whip, me), bare);
    }

    /** The seat's own morph: inspect shows its real face once, with no "other face" repeating it. The TOKENS
     *  block counts tokens. */
    @Test
    public void anOwnMorphHasNoOtherFaceAndTheTokenBlockCountsTokens() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        card("Exalted Angel", me, ZoneType.Battlefield).turnFaceDown(true);
        token("c_a_treasure_sac", g.getPlayers().get(1));
        SeatObservation o = SeatObservationTest.observerFor(g, 0);
        String r = SeatObservationTest.render(o, "");
        String seen = o.inspect("@" + handleOf(r, "Exalted Angel"));
        Assert.assertTrue(seen.contains("Exalted Angel") && !seen.contains("other face"), seen);
        Assert.assertTrue(r.contains("1 token):"), r);
    }

    /** Foretells the first card in {@code who}'s hand: the special action, resolved at once as the engine does. */
    private static Card foretell(Game g, Player who, String name) {
        Card c = card(name, who, ZoneType.Hand);
        SpellAbility sa = c.getAllSpellAbilities().stream().filter(SpellAbility::isForetelling).findFirst().orElseThrow();
        sa.setActivatingPlayer(who);
        sa.resolve();
        Assert.assertTrue(c.isForetold() || who.getCardsIn(ZoneType.Exile).size() == 1, "fixture: foretold");
        Card gone = who.getCardsIn(ZoneType.Exile).get(0);
        Assert.assertTrue(gone.isFaceDown(), "fixture: foretold face down");
        return gone;
    }

    /** Rival foretells a card: the seat's history says a card went from Rival's hand to exile face down, unnamed. */
    @Test
    public void aRivalsForetellLeavesAFaceDownExileLine() {
        Game g = bareGame(PhaseType.MAIN1);
        Player rival = g.getPlayers().get(1);
        g.getPhaseHandler().devModeSet(PhaseType.MAIN1, rival);
        SeatObservation o = SeatObservationTest.observerFor(g, 0);
        SeatObservationTest.render(o, "");
        foretell(g, rival, "Saw It Coming");
        String h = history(o);
        Assert.assertTrue(h.contains("1 card went from Rival's hand to exile face down (not revealed)"), h);
        Assert.assertFalse(h.contains("Saw It Coming"), h);
    }

    /** The seat's own foretell and its own hideaway: it knows the card, so no "(not revealed)" line. */
    @Test
    public void theSeatsOwnForetellAndHideawayLeaveNoUnrevealedLine() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        for (String n : new String[] {"Griselbrand", "Lightning Bolt", "Counterspell", "Island", "Forest"})
            card(n, me, ZoneType.Library);
        SeatObservation o = SeatObservationTest.observerFor(g, 0);
        SeatObservationTest.render(o, "");
        foretell(g, me, "Saw It Coming");
        Assert.assertFalse(history(o).contains("(not revealed)"), history(o));
        Card land = card("Windbrisk Heights", me, ZoneType.Hand);
        g.getAction().moveToPlay(land, me, null, null);
        g.getTriggerHandler().runWaitingTriggers();
        g.getStack().addAllTriggeredAbilitiesToStack();
        g.getStack().resolveStack();
        Assert.assertEquals(me.getCardsIn(ZoneType.Exile).size(), 2, "fixture: hideaway exiled a card");
        Assert.assertFalse(history(o).contains("(not revealed)"), history(o));
    }

    /** Three of Rival's library cards exiled face down by one effect: one line with the count. */
    @Test
    public void aBulkFaceDownExileGivesOneLineWithTheCount() {
        Game g = bareGame(PhaseType.MAIN1);
        Player rival = g.getPlayers().get(1);
        for (String n : new String[] {"Griselbrand", "Lightning Bolt", "Counterspell", "Island"})
            card(n, rival, ZoneType.Library);
        SeatObservation o = SeatObservationTest.observerFor(g, 0);
        SeatObservationTest.render(o, "");
        forge.game.card.CardCollection three = new forge.game.card.CardCollection(rival.getCardsIn(ZoneType.Library).subList(0, 3));
        for (Card c : g.getAction().exile(three, null, null)) { c.turnFaceDown(true); c.addMayLookFaceDownExile(rival); }
        String h = history(o);
        Assert.assertTrue(h.contains("3 cards went from Rival's library to exile face down (not revealed)"), h);
        Assert.assertEquals(h.split("\\(not revealed\\)", -1).length - 1, 1, h);
    }

    /** The face-down exile line comes after the line of the spell that caused it, not before (the held move was
     *  settled before the capture pulled the engine's log). */
    @Test
    public void theFaceDownExileLineFollowsTheSpellThatCausedIt() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        g.getPhaseHandler().devModeSet(PhaseType.MAIN1, rival);
        card("Griselbrand", me, ZoneType.Library);
        card("Island", me, ZoneType.Library);
        SeatObservation o = SeatObservationTest.observerFor(g, 0);
        SeatObservationTest.render(o, "");
        Card grasp = card("Praetor's Grasp", rival, ZoneType.Hand);
        SpellAbility sa = grasp.getFirstSpellAbility();
        sa.getTargets().add(me);
        cast(g, grasp, sa, rival);
        g.getStack().resolveStack();
        String h = history(o);
        int spell = h.indexOf("Praetor's Grasp"), line = h.indexOf("(not revealed)");
        Assert.assertTrue(spell >= 0 && line >= 0, h);
        Assert.assertTrue(spell < line, "the unrevealed line precedes the spell that caused it:\n" + h);
    }
}
