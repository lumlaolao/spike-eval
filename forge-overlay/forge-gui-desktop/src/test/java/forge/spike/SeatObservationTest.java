package forge.spike;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.google.common.collect.Lists;

import org.testng.Assert;
import org.testng.annotations.AfterClass;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import forge.GuiDesktop;
import forge.StaticData;
import forge.ai.LobbyPlayerAi;
import forge.deck.Deck;
import forge.game.Game;
import forge.game.GameLogEntryType;
import forge.game.GameRules;
import forge.game.GameStage;
import forge.game.GameType;
import forge.game.Match;
import forge.game.card.Card;
import forge.game.card.CardCollection;
import forge.game.event.GameEventCardChangeZone;
import forge.game.phase.PhaseType;
import forge.game.player.Player;
import forge.game.player.RegisteredPlayer;
import forge.game.zone.Zone;
import forge.game.zone.ZoneType;
import forge.gui.GuiBase;
import forge.item.IPaperCard;
import forge.localinstance.properties.ForgePreferences.FPref;
import forge.model.FModel;


/**
 * Engine-backed tests for the viewer-aware observation layer (harness gates G1/G2/G3, first stage).
 *
 * Every test builds a REAL Game/Player/Card through the same construction Forge's own AI unit tests
 * use, then drives the LIVE {@link SeatObservation} (and, for reveals and menu labels, the live
 * {@link PlayerControllerLLM} under the v4-faithful profile). Nothing here re-implements the renderer.
 *
 * The central claim is the paired-world test: two games whose only difference is what the viewer
 * cannot see (the opponent's hand and library) must produce byte-identical observations, histories and
 * tool results. A leak of ANY hidden identity into ANY of those strings fails it.
 */
public class SeatObservationTest {
    private static final Pattern HANDLE = Pattern.compile("@(\\d+)");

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
    }

    @AfterClass
    public void clearProfileOverride() { PlayerControllerLLM.TEST_PROFILE_OVERRIDE = null; }

    /** The solver's plan and own-card tracking read DECKLIST (aSolverWithNoSetupCardsStillReadsACardItDraws and
     *  the solver tests beside it): an exported DECKLIST=0 must not fail them (round 4 of PR #394), so each test runs
     *  against an empty environment and puts the old one back. */
    private Map<String, String> savedEnv;
    @BeforeMethod
    public void emptyEnvironment() {
        savedEnv = LlmSpikeGui.envOverride; LlmSpikeGui.envOverride = Map.of();
        LlmSpikeGui.puzzleLastTurn = -1;  // a puzzle board applied by an earlier class sets it (pr-review of #398)
    }
    @AfterMethod
    public void restoreEnvironment() { LlmSpikeGui.envOverride = savedEnv; }

    // ---- fixtures -----------------------------------------------------------------------------

    static Game bareGame() {
        List<RegisteredPlayer> players = Lists.newArrayList();
        players.add(new RegisteredPlayer(new Deck()).setPlayer(new LobbyPlayerAi("Viewer", null)));
        players.add(new RegisteredPlayer(new Deck()).setPlayer(new LobbyPlayerAi("Rival", null)));
        GameRules rules = new GameRules(GameType.Constructed);
        Match match = new Match(rules, players, "SeatObservationTest");
        Game game = new Game(players, rules, match);
        game.setAge(GameStage.Play);
        game.getPhaseHandler().devModeSet(PhaseType.MAIN1, game.getPlayers().get(0));
        return game;
    }

    static Card card(String name, Player p, ZoneType zone) {
        IPaperCard pc = FModel.getMagicDb().getCommonCards().getCard(name);
        if (pc == null) {
            StaticData.instance().attemptToLoadCard(name);
            pc = FModel.getMagicDb().getCommonCards().getCard(name);
        }
        Assert.assertNotNull(pc, "card database has no " + name);
        Card c = Card.fromPaperCard(pc, p);
        c.setGameTimestamp(p.getGame().getNextTimestamp());
        p.getZone(zone).add(c);
        return c;
    }

    /** Identical PUBLIC state in every world; the opponent's hidden zones differ per world. */
    static Game world(String[] rivalHand, String[] rivalLibrary) {
        Game g = bareGame();
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        card("Volcanic Island", me, ZoneType.Battlefield);
        card("Volcanic Island", me, ZoneType.Battlefield);
        card("Delver of Secrets", me, ZoneType.Battlefield);
        card("Brainstorm", me, ZoneType.Hand);
        card("Force of Will", me, ZoneType.Hand);
        card("Ponder", me, ZoneType.Graveyard);
        card("Swamp", rival, ZoneType.Battlefield);
        card("Griselbrand", rival, ZoneType.Graveyard);
        for (String n : rivalHand) card(n, rival, ZoneType.Hand);
        for (String n : rivalLibrary) card(n, rival, ZoneType.Library);
        card("Snapcaster Mage", me, ZoneType.Library);
        card("Snapcaster Mage", me, ZoneType.Library);
        return g;
    }

    static SeatObservation observerFor(Game g, int seat) {
        return new SeatObservation(g, g.getPlayers().get(seat));
    }

    static String render(SeatObservation o, String history) {
        return o.render("seat", ContextProfile.V4_FAITHFUL, history, null, 0);
    }

    static void assertNoneOf(String text, String where, String... forbidden) {
        for (String f : forbidden) Assert.assertFalse(text.contains(f), where + " leaks '" + f + "':\n" + text);
    }

    /** Before the first turn (the mulligan) there is no phase and no active player: the header read
     *  "== Turn 0 null (active: ? | priority: ?) ==" on every opening-hand ask (runs/loop/g07-g09). */
    @Test
    public void theHeaderBeforeTheFirstTurnSaysSo() {
        List<RegisteredPlayer> players = Lists.newArrayList();
        players.add(new RegisteredPlayer(new Deck()).setPlayer(new LobbyPlayerAi("Viewer", null)));
        players.add(new RegisteredPlayer(new Deck()).setPlayer(new LobbyPlayerAi("Rival", null)));
        GameRules rules = new GameRules(GameType.Constructed);
        Game g = new Game(players, rules, new Match(rules, players, "SeatObservationTest"));
        g.setAge(GameStage.Mulligan);
        String out = render(observerFor(g, 0), "");
        String header = out.substring(out.indexOf("== Turn"), out.indexOf("==\n", out.indexOf("== Turn") + 3) + 2);
        Assert.assertFalse(header.contains("null") || header.contains("?"), header);
        Assert.assertTrue(header.contains("before the first turn (opening hands)"), header);
    }

    /** The opponent's Shallow Grave on the stack read "returns a Creature.TopGraveyardCreature+YouCtrl card from their
     *  graveyard" (runs/loop/g07 T5): engine filters in the state are said in words. */
    @Test
    public void aStackLineSaysItsFilterInWords() {
        Game g = bareGame();
        card("Griselbrand", g.getPlayers().get(1), ZoneType.Graveyard);
        LineFindingProbeTest.rivalCasts(g, "Shallow Grave", null);
        String out = render(observerFor(g, 0), "");
        Assert.assertTrue(out.contains("Shallow Grave"), out);
        Assert.assertFalse(out.contains(". gains "), "a subjectless sentence: " + out);
        // A player with no untapped mana source (the opponent here) reads "none", not "{} up to 0 mana".
        Assert.assertFalse(out.contains("{} up to 0 mana"), out);
        Assert.assertTrue(out.contains("mana available: none (no untapped mana sources)"), out);
        Assert.assertFalse(java.util.regex.Pattern.compile(PlayerControllerLLM.ENGINE_FILTER_REGEX).matcher(out).find(),
                "the engine's filter is shown: " + out);
    }

    // ---- known hidden locations: the Unsummon -> Thoughtseize chain ---------------------------

    /** The seat can SEE a public card move into an opponent's hand and act on that knowledge — and the
     *  knowledge is dropped the moment the card is seen leaving. This is exactly the chain the review
     *  said the model could not follow ("unsummon a creature, then Thoughtseize it away"). */
    @Test
    public void seenMovesIntoHiddenZonesAreKnownThenInvalidated() {
        Game g = world(new String[] {"Thoughtseize"}, new String[] {"Entomb"});
        Player rival = g.getPlayers().get(1);
        SeatObservation o = observerFor(g, 0);
        Card creature = card("Griselbrand", rival, ZoneType.Battlefield);
        Zone battlefield = creature.getZone();
        Zone hand = card("Entomb", rival, ZoneType.Hand).getZone();
        Zone yard = card("Dark Ritual", rival, ZoneType.Graveyard).getZone();

        o.describe(creature, false); // the viewer has seen it, so its identity is knowable
        Assert.assertFalse(render(o, "").contains("\nKNOWN IN HIDDEN ZONES"), "claimed knowledge too early");

        // "Return target creature to its owner's hand": a PUBLIC move INTO a hidden zone.
        o.onZoneChange(new GameEventCardChangeZone(creature, battlefield, hand));
        String r = render(o, "");
        Assert.assertTrue(r.contains("\nKNOWN IN HIDDEN ZONES"), r);
        Assert.assertTrue(r.contains("Rival's hand: Griselbrand"), r);

        // "...then Thoughtseize": the discard is hand -> graveyard, which we CAN see. The claim must
        // vanish, or the seat would keep "knowing" a card that is no longer in the hand.
        o.onZoneChange(new GameEventCardChangeZone(creature, hand, yard));
        Assert.assertFalse(render(o, "").contains("\nKNOWN IN HIDDEN ZONES"),
                "stale knowledge survived a public move out of the hidden zone");
    }

    /** A card the engine presents out of a hidden zone (a revealed hand / searched library) is
     *  knowledge even though the viewer never saw it on the battlefield. */
    @Test
    public void presentedCardsFromHiddenZonesAreRecordedAsKnown() {
        Game g = world(new String[] {"Thoughtseize"}, new String[] {"Entomb"});
        Player rival = g.getPlayers().get(1);
        SeatObservation o = observerFor(g, 0);
        Card hidden = card("Entomb", rival, ZoneType.Hand);
        o.describe(hidden, true); // presented = the engine handed the viewer this card for a choice
        Assert.assertTrue(render(o, "").contains("Rival's hand: Entomb"), render(o, ""));
    }

    // ---- explicit state: the "spent this turn" ledger -----------------------------------------

    /** Legality is stated as an explicit fact rather than left to be inferred from a missing menu
     *  entry (a model cannot attend to gaps). Playing a land must flip the line to USED. */
    @Test
    public void spentThisTurnIsExplicitAndFlipsWhenALandIsPlayed() {
        Game g = world(new String[] {"Thoughtseize"}, new String[] {"Entomb"});
        Player me = g.getPlayers().get(0);
        SeatObservation o = observerFor(g, 0);
        String before = render(o, "");
        Assert.assertTrue(before.contains("SPENT THIS TURN:"), before);
        Assert.assertTrue(before.contains("land drop AVAILABLE"), before);
        Assert.assertTrue(before.contains("no attack declared yet"), before);
        me.setLandsPlayedThisTurn(me.getMaxLandPlays());
        String after = render(o, "");
        Assert.assertTrue(after.contains("land drop USED"), after);
        Assert.assertFalse(after.contains("land drop AVAILABLE"), after);
    }

    // ---- the plan survives the turn boundary ------------------------------------------------

    /** The plan is deliberately NOT dropped when the turn passes: "hold up UU and counter their
     *  payoff" only means anything on THEIR turn, which the old same-turn gate erased. It carries the
     *  turn it was stated and flags itself as possibly stale once the turn has moved on. */
    @Test
    public void thePlanSurvivesTheTurnBoundaryAndIsMarkedStale() {
        Game g = world(new String[] {"Thoughtseize"}, new String[] {"Entomb"});
        SeatObservation o = observerFor(g, 0);
        int now = g.getPhaseHandler().getTurn();
        Assert.assertFalse(o.render("seat", ContextProfile.V4_FAITHFUL, "", null, -1).contains("\nYOUR PLAN"));
        String sameTurn = o.render("seat", ContextProfile.V4_FAITHFUL, "", "hold up UU, counter their payoff", now);
        Assert.assertTrue(sameTurn.contains("\nYOUR PLAN (stated at T" + now), sameTurn);
        Assert.assertTrue(sameTurn.contains(", this turn)"), sameTurn);
        // What a plan is and when to replace it is the guide's, said once (critique M3, P8; AskNoiseTest).
        String previous = o.render("seat", ContextProfile.V4_FAITHFUL, "", "hold up UU, counter their payoff", now - 1);
        Assert.assertTrue(previous.contains(", 1 turn ago)"), previous);
        Assert.assertTrue(previous.contains("hold up UU"), previous);
    }

    // ---- engine facts ------------------------------------------------------------------------

    /** The engine's own deterministic arithmetic is stated as facts — both sides' next-combat clocks
     *  and the opponent's instant-speed mana — labelled as estimates, never as truth. */
    @Test
    public void engineFactsStateBothClocksAndTheirInstantSpeedMana() {
        Game g = world(new String[] {"Thoughtseize"}, new String[] {"Entomb"});
        Player me = g.getPlayers().get(0);
        card("Grizzly Bears", me, ZoneType.Battlefield);
        SeatObservation o = observerFor(g, 0);
        String r = render(o, "");
        Assert.assertTrue(r.contains("ESTIMATES (Forge AI's arithmetic, not certain):"), r);
        Assert.assertTrue(r.contains("your next combat:"), r);
        Assert.assertTrue(r.contains("if none is blocked; their life"), r);
        Assert.assertTrue(r.contains("instant speed"), r);
    }

    /** A puzzle's last turn ends the game, so once the solver's last combat before it has ended there is no next
     *  combat to be lethal in (#398), from the end-of-combat step on. Before that, and outside puzzles, the clock is
     *  unchanged. */
    @Test
    public void aPuzzleSolverIsNotPromisedACombatAfterItsTurnLimit() {
        Game g = world(new String[] {"Thoughtseize"}, new String[] {"Entomb"});
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        card("Grizzly Bears", me, ZoneType.Battlefield);
        card("Grizzly Bears", rival, ZoneType.Battlefield);
        rival.setLife(2, null);
        me.setLife(2, null);
        SeatObservation o = observerFor(g, 0);
        g.getPhaseHandler().devModeSet(PhaseType.MAIN2, me, 1);
        String game = render(o, "");
        Assert.assertTrue(game.contains("your next combat: 2 attacker(s) dealing 3 if none is blocked; their life 2"), game);
        try {
            LlmSpikeGui.puzzleLastTurn = 1;
            g.getPhaseHandler().devModeSet(PhaseType.COMBAT_END, me, 1);
            Assert.assertTrue(render(o, "").contains("your next combat: none before the puzzle's turn limit"));
            g.getPhaseHandler().devModeSet(PhaseType.MAIN2, me, 1);
            String after = render(o, "");
            Assert.assertTrue(after.contains("your next combat: none before the puzzle's turn limit"), after);
            Assert.assertTrue(after.contains("their next combat: none before the puzzle's turn limit"), after);
            Assert.assertFalse(after.contains("= LETHAL"), after);
            g.getPhaseHandler().devModeSet(PhaseType.MAIN1, me, 1);
            String before = render(o, "");
            Assert.assertTrue(before.contains("your next combat: 2 attacker(s) dealing 3 if none is blocked; their life 2"), before);
            Assert.assertTrue(before.contains("their next combat: none before the puzzle's turn limit"), before);
            LlmSpikeGui.puzzleLastTurn = 2;
            g.getPhaseHandler().devModeSet(PhaseType.MAIN2, me, 1);
            String next = render(o, "");
            Assert.assertTrue(next.contains("your next combat: none before the puzzle's turn limit"), next);
            Assert.assertTrue(next.contains("their next combat: 1 attacker(s) dealing 2 if none is blocked; YOUR life 2"), next);
        } finally {
            LlmSpikeGui.puzzleLastTurn = -1;
        }
        g.getPhaseHandler().devModeSet(PhaseType.MAIN2, me, 1);
        Assert.assertEquals(render(o, ""), game);
    }

    /** A card the opponent has played 2+ times is named as RECURRING — a threat the model would
     *  otherwise have to re-derive from a long log. Played once: not recurring. */
    @Test
    public void repeatedOpponentPlayIsSurfacedAsRecurring() {
        Game g = world(new String[] {"Thoughtseize"}, new String[] {"Entomb"});
        Player rival = g.getPlayers().get(1);
        SeatObservation o = observerFor(g, 0);
        cast(g, rival, "Chain Lightning");
        cast(g, rival, "Chain Lightning");
        cast(g, rival, "Lava Spike");
        o.capture();
        String r = render(o, "");
        Assert.assertTrue(r.contains("RECURRING (cast 2+ times): Chain Lightning x2"), r);
        Assert.assertFalse(r.contains("Lava Spike x"), r);
    }

    /** The opponent's casts and land drops come from the engine's events, not from the log's wording: a log
     *  line that says "cast" is not a cast, a copy is not cast (CR 707.10), and a face-down spell stays hidden. */
    @Test
    public void castsAndLandDropsComeFromEngineEventsNotLogWording() {
        Game g = world(new String[0], new String[0]);
        Player rival = g.getPlayers().get(1);
        SeatObservation o = observerFor(g, 0);
        g.getGameLog().add(GameLogEntryType.STACK_ADD, "Rival cast Lightning Bolt.");
        cast(g, rival, "Brainstorm");
        Card copy = cast(g, rival, "Brainstorm", true);
        Card morph = onStack(g, rival, "Exalted Angel");
        forge.game.spellability.SpellAbility msa = morph.getFirstSpellAbility();
        msa.setActivatingPlayer(rival);
        morph.turnFaceDown(true);
        g.fireEvent(new forge.game.event.GameEventSpellAbilityCast(msa,
                new forge.game.spellability.SpellAbilityStackInstance(msa), 0));
        Card land = card("Mountain", rival, ZoneType.Battlefield);
        g.fireEvent(new forge.game.event.GameEventLandPlayed(rival.getView(), land.getView()));
        o.capture();
        String r = render(o, "");
        Assert.assertTrue(copy.isCopiedSpell());
        Assert.assertTrue(r.contains("CAST THIS GAME: Brainstorm, a face-down spell"), r);
        Assert.assertFalse(r.contains("Lightning Bolt") || r.contains("Exalted Angel"), r);
        // A land still in play is on the board; LANDS PLAYED lists only those no longer in play (critique O10).
        Assert.assertFalse(r.contains("LANDS PLAYED"), r);
        g.getAction().moveToGraveyard(land, null);
        o.capture();
        r = render(o, "");
        Assert.assertTrue(r.contains("LANDS PLAYED, NOT IN PLAY NOW: Mountain"), r);
    }

    /** The seat's own multi-ability mana sources say what each ability makes, and what else it costs (full-play #3):
     *  `pay_with` names a source's ability by that mana, so the board says it without an INSPECT per land. A basic land
     *  says nothing; the opponent's copies say nothing. */
    @Test
    public void ownManaSourcesSayWhatEachAbilityMakes() {
        Game g = bareGame();
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        for (Player p : new Player[]{me, rival}) {
            card("Plains", p, ZoneType.Battlefield);
            card("Adarkar Wastes", p, ZoneType.Battlefield);
            card("Birds of Paradise", p, ZoneType.Battlefield);
        }
        String r = render(observerFor(g, 0), "");
        String[] lines = r.split("\n");
        List<String> lands = new ArrayList<>(), boards = new ArrayList<>();
        for (String l : lines) {
            if (l.startsWith("  lands: ")) lands.add(l);
            if (l.startsWith("  board: ")) boards.add(l);
        }
        Assert.assertEquals(lands.size(), 2, r);
        Assert.assertEquals(boards.size(), 2, r);
        String mine = lands.get(0);
        Assert.assertTrue(mine.contains("Adarkar Wastes x1 [untapped @")
                && mine.contains("] makes: C | W (Adarkar Wastes deals 1 damage to you) | U (Adarkar Wastes deals 1 damage to you)"), mine);
        Assert.assertEquals(mine.split("makes:", -1).length - 1, 1, "only the Wastes carries a note: " + mine);
        Assert.assertTrue(boards.get(0).contains("makes: W | U | B | R | G"), boards.get(0));
        Assert.assertFalse(lands.get(1).contains("makes:"), lands.get(1));
        Assert.assertFalse(boards.get(1).contains("makes:"), boards.get(1));
    }

    /** A card of {@code who}'s in the game's stack zone (the stack is not a player's zone). */
    static Card onStack(Game g, Player who, String name) {
        Card c = card(name, who, ZoneType.Hand);
        who.getZone(ZoneType.Hand).remove(c);
        g.getStackZone().add(c);
        return c;
    }

    /** Puts {@code name} on the stack as {@code who}'s spell and fires the engine's cast event. */
    static Card cast(Game g, Player who, String name) { return cast(g, who, name, false); }
    static Card cast(Game g, Player who, String name, boolean copy) {
        Card c = onStack(g, who, name);
        if (copy) c.setGamePieceType(forge.card.GamePieceType.COPIED_SPELL);
        forge.game.spellability.SpellAbility sa = c.getFirstSpellAbility();
        sa.setActivatingPlayer(who);
        g.fireEvent(new forge.game.event.GameEventSpellAbilityCast(sa, new forge.game.spellability.SpellAbilityStackInstance(sa), 0));
        return c;
    }

    /** INSPECT answers "what happened to this?" — the object's zone history, which is the object-level
     *  half of continuity: Forge makes a new Card on every move, so without this the model can only see
     *  that a NEW thing appeared. */
    @Test
    public void inspectShowsAnObjectsZoneTransitionHistory() {
        Game g = world(new String[] {"Thoughtseize"}, new String[] {"Entomb"});
        Player rival = g.getPlayers().get(1);
        SeatObservation o = observerFor(g, 0);
        Card creature = card("Griselbrand", rival, ZoneType.Battlefield);
        Zone battlefield = creature.getZone();
        Zone yard = card("Dark Ritual", rival, ZoneType.Graveyard).getZone();
        o.describe(creature, false);
        int h = o.handleOf(creature);
        Assert.assertTrue(h > 0, "the creature should have a handle");
        Assert.assertTrue(o.inspect("@" + h).contains("history:"), o.inspect("@" + h));
        Assert.assertTrue(o.inspect("@" + h).contains("first seen in battlefield"), o.inspect("@" + h));
        o.onZoneChange(new GameEventCardChangeZone(creature, battlefield, yard));
        String hist = o.inspect("@" + h);
        Assert.assertTrue(hist.contains("battlefield -> graveyard"), hist);
    }

    /** The model's own deck-interaction note: absent until it writes one, then shown and labelled as
     *  its own unverified note. */
    @Test
    public void deckInteractionsAreShownOnlyAfterTheModelWritesThem() {
        Game g = world(new String[] {"Thoughtseize"}, new String[] {"Entomb"});
        SeatObservation o = observerFor(g, 0);
        Assert.assertFalse(render(o, "").contains("YOUR CARD INTERACTIONS"));
        o.setDeckLines("Cabal Therapy flashback sacrifices a creature | sacrificing a Cat token flips Ajani");
        String r = render(o, "");
        Assert.assertTrue(r.contains("YOUR CARD INTERACTIONS (you wrote this from your own decklist; unverified)"), r);
        Assert.assertTrue(r.contains("flips Ajani"), r);
    }

    /** A reveal from an earlier turn says how old it is, as a fact; one from this turn is unmarked.
     *  The harness does not call it stale: it cannot know whether the opponent's hand changed. */
    @Test
    public void oldRevealsAreStampedWithTheirAge() {
        Game g = world(new String[] {"Thoughtseize"}, new String[] {"Entomb"});
        SeatObservation o = observerFor(g, 0);
        int now = g.getPhaseHandler().getTurn();
        o.recordReveal("saw their hand [Force of Will]");
        String fresh = render(o, "");
        Assert.assertTrue(fresh.contains("saw their hand [Force of Will]"), fresh);
        Assert.assertFalse(fresh.contains("ago)"), "a reveal from this turn must not carry an age:\n" + fresh);
        g.getPhaseHandler().devModeSet(forge.game.phase.PhaseType.MAIN1, g.getPlayers().get(0), now + 3);
        String later = render(o, "");
        Assert.assertTrue(later.contains("T" + now + ": (3 turns ago)"), later);
        Assert.assertFalse(later.contains("stale"), "the harness must not judge staleness:\n" + later);
    }

    /** The seat reads the OPPONENT's cards too. An opponent's card it can identify is printed with its
     *  rules text from the card database; a card in a hidden zone is not; a basic land (no text) is
     *  not; and the seat's own cards are not repeated here. */
    @Test
    public void opponentCardsTheSeatHasSeenAreShownWithTheirRulesText() {
        Game g = world(new String[] {"Thoughtseize"}, new String[] {"Entomb"});
        Player rival = g.getPlayers().get(1);
        card("Orcish Bowmasters", rival, ZoneType.Battlefield);
        card("Karakas", rival, ZoneType.Battlefield);
        String r = render(observerFor(g, 0), "");
        int at = r.indexOf("OPPONENT CARDS YOU HAVE SEEN");
        Assert.assertTrue(at >= 0, r);
        String block = r.substring(at, r.indexOf("STACK", at));
        Assert.assertTrue(block.contains("  Orcish Bowmasters: ") && block.contains("deals 1 damage to any target"), block);
        Assert.assertTrue(block.contains("  Karakas: ") && block.contains("Return target legendary creature"), block);
        Assert.assertTrue(block.contains("  Griselbrand: "), "a card in their graveyard is public:\n" + block);
        assertNoneOf(block, "opponent card text", "Thoughtseize", "Entomb", "Swamp:", "Delver of Secrets", "Force of Will");
    }

    /** The opponent cards a seat saw (a match's memory, MatchMemory.recordGame) go by owner (L4): the seat's own card
     *  the opponent controls is not one, the opponent's card the seat controls is; a face-down permanent is not
     *  identified, so it is not named. */
    @Test
    public void seenOpponentNamesGoByOwnerAndLeaveOutAFaceDownPermanent() {
        Game g = bareGame();
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        SeatObservation o = observerFor(g, 0);
        Card stolen = card("Orcish Bowmasters", me, ZoneType.Exile);    // owned by the seat, on the rival's side
        me.getZone(ZoneType.Exile).remove(stolen);
        rival.getZone(ZoneType.Battlefield).add(stolen);
        Card taken = card("Karakas", rival, ZoneType.Exile);             // owned by the rival, on the seat's side
        rival.getZone(ZoneType.Exile).remove(taken);
        me.getZone(ZoneType.Battlefield).add(taken);
        card("Griselbrand", rival, ZoneType.Battlefield).turnFaceDown(true);
        card("Delver of Secrets", rival, ZoneType.Graveyard);
        Assert.assertEquals(stolen.getOwner(), me);
        Assert.assertEquals(o.seenOpponentNames(), List.of("Karakas", "Delver of Secrets"));
    }

    /** A puzzle's solver is told its setup cards in its system prompt (#391); an own card it sees later (here, drawn
     *  from its library) gets its text in the state as it is first identified, once, and a card the setup listed is
     *  not repeated. A game seat (no tracking) gets no such block: its deck text lists every card it can hold. */
    @Test
    public void aPuzzleSolversCardDrawnLaterIsShownWithItsText() {
        Game g = world(new String[] {"Thoughtseize"}, new String[] {"Entomb"});
        Player me = g.getPlayers().get(0);
        SeatObservation o = observerFor(g, 0);
        o.setOwnDeckText(LlmSpikePuzzle.solverPlan(java.util.Map.of("state", List.of(
                "p0battlefield=Volcanic Island;Volcanic Island;Delver of Secrets", "p0hand=Brainstorm;Force of Will",
                "p0graveyard=Ponder"))));
        o.setTrackOwnCards(true);
        String before = render(o, "");
        Assert.assertFalse(before.contains("YOUR CARDS SINCE THE START"), "the setup cards were repeated:\n" + before);
        Card snap = me.getCardsIn(ZoneType.Library).get(0);
        g.getAction().moveToHand(snap, null);
        String after = render(o, "");
        int at = after.indexOf("YOUR CARDS SINCE THE START");
        Assert.assertTrue(at >= 0, after);
        String block = after.substring(at, after.indexOf("OPPONENT CARDS YOU HAVE SEEN", at));
        Assert.assertTrue(block.contains("  Snapcaster Mage: ") && block.contains("Flash"), block);
        assertNoneOf(block, "own new cards", "Brainstorm", "Delver of Secrets", "Ponder", "Griselbrand");
        // A name the other block already prints is not printed twice: the opponent's Griselbrand (in their graveyard,
        // seen at the first render) is the solver's own card too once it holds one.
        card("Griselbrand", me, ZoneType.Hand);
        String both = render(o, "");
        Assert.assertEquals(both.split("  Griselbrand: ", -1).length - 1, 1, "Griselbrand printed twice:\n" + both);
        SeatObservation game = observerFor(g, 0);
        Assert.assertFalse(render(game, "").contains("YOUR CARDS SINCE THE START"), "a game seat got the puzzle block");
    }

    /** A solver whose setup gives it no card to list (RP_460: a Clue token on the battlefield, Lightning Bolt in the
     *  library) has no YOUR CARDS block, and still reads a card it draws: tracking is the solver's under DECKLIST, not
     *  a stand-in for "has a setup block" (#391 review round 3; at 446e5bb the drawn Bolt had no text). */
    @Test
    public void aSolverWithNoSetupCardsStillReadsACardItDraws() {
        Game g = bareGame();
        Player me = g.getPlayers().get(0);
        Card bolt = card("Lightning Bolt", me, ZoneType.Library);
        String plan = LlmSpikePuzzle.solverPlan(java.util.Map.of("state",
                List.of("p0battlefield=t:c_a_clue_draw", "p0library=Lightning Bolt")));
        Assert.assertEquals(plan, "", "fixture: the setup lists no card");
        SeatObservation o = observerFor(g, 0);
        o.setOwnDeckText(plan);
        o.setTrackOwnCards(LlmSpikeGui.tracksOwnCards(true));
        Assert.assertFalse(render(o, "").contains("Lightning Bolt"), "the library card was shown");
        g.getAction().moveToHand(bolt, null);
        String after = render(o, "");
        Assert.assertTrue(after.contains("YOUR CARDS SINCE THE START") && after.contains("  Lightning Bolt: "), after);
    }

    /** The puzzle form of the seat's own text (LlmSpikePuzzle.solverPlan, with a type line) also keeps a card it lists
     *  out of OPPONENT CARDS YOU HAVE SEEN: the opponent's Griselbrand is the solver's own card too. */
    @Test
    public void aSolversOwnCardIsNotRepeatedAsTheOpponents() {
        Game g = world(new String[] {"Thoughtseize"}, new String[] {"Entomb"});
        Player rival = g.getPlayers().get(1);
        card("Orcish Bowmasters", rival, ZoneType.Battlefield);
        SeatObservation o = observerFor(g, 0);
        o.setOwnDeckText(LlmSpikePuzzle.solverPlan(java.util.Map.of("state", List.of("p0hand=Griselbrand"))));
        String r = render(o, "");
        int at = r.indexOf("OPPONENT CARDS YOU HAVE SEEN");
        String block = r.substring(at, r.indexOf("STACK", at));
        Assert.assertTrue(block.contains("  Orcish Bowmasters: "), block);
        Assert.assertFalse(block.contains("  Griselbrand: "), "a card in the solver's YOUR CARDS was repeated:\n" + block);
    }

    /** Text once seen stays known after the card leaves; a card already printed in the seat's own
     *  deck text is not printed twice; and the block never depends on the opponent's hidden cards. */
    @Test
    public void opponentCardTextPersistsIsNotDuplicatedAndIgnoresHiddenZones() {
        Game g = world(new String[] {"Thoughtseize"}, new String[] {"Entomb"});
        Player rival = g.getPlayers().get(1);
        Card bow = card("Orcish Bowmasters", rival, ZoneType.Battlefield);
        SeatObservation o = observerFor(g, 0);
        o.setOwnDeckText("YOUR DECK:\n  Griselbrand {4}{B}{B}{B}{B} — Flying, lifelink\n");
        String first = render(o, "");
        Assert.assertTrue(first.contains("  Orcish Bowmasters: "), first);
        Assert.assertFalse(first.contains("  Griselbrand: "), "a card in the seat's own deck text was repeated:\n" + first);
        g.getAction().moveToLibrary(bow, null);
        String later = render(o, "");
        Assert.assertTrue(later.contains("  Orcish Bowmasters: "), "the text of a card already seen was forgotten:\n" + later);

        Game a = world(new String[] {"Thoughtseize"}, new String[] {"Entomb"});
        Game b = world(new String[] {"Orcish Bowmasters"}, new String[] {"Karakas"});
        Assert.assertEquals(render(observerFor(a, 0), ""), render(observerFor(b, 0), ""),
                "the observation depends on the opponent's hidden hand/library");
    }

    /** The model's own opponent read is re-injected every decision and always labelled unverified:
     *  it is a hypothesis it can revise, never an engine fact. */
    @Test
    public void opponentProfileIsShownOnlyWhenTheModelWroteOneAndIsLabelledUnverified() {
        Game g = world(new String[] {"Thoughtseize"}, new String[] {"Entomb"});
        SeatObservation o = observerFor(g, 0);
        Assert.assertFalse(render(o, "").contains("\nYOUR OPPONENT PROFILE"));
        o.setProfile("Grixis Reanimator: Entomb+Reanimate; respect Force of Will");
        String r = render(o, "");
        Assert.assertTrue(r.contains("\nYOUR OPPONENT PROFILE (you wrote this; unverified"), r);
        Assert.assertTrue(r.contains("respect Force of Will"), r);
    }

    // ---- paired worlds ------------------------------------------------------------------------

    @Test
    public void hiddenStateDoesNotChangeTheObservationHistoryOrToolResults() {
        Game a = world(new String[] {"Daze", "Reanimate"}, new String[] {"Entomb", "Thoughtseize", "Animate Dead"});
        Game b = world(new String[] {"Lightning Bolt", "Chain Lightning"}, new String[] {"Mountain", "Mountain", "Fireblast"});
        SeatObservation oa = observerFor(a, 0), ob = observerFor(b, 0);

        // A public engine event mentioning the viewer's own Delver by engine id, plus one that names a
        // hidden card in the rival's hand by id: the id must map to a handle or vanish identically.
        for (Game g : new Game[] {a, b}) {
            Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
            Card delver = me.getCardsIn(ZoneType.Battlefield).get(2);
            Card hidden = rival.getCardsIn(ZoneType.Hand).get(0);
            g.getGameLog().add(GameLogEntryType.STACK_ADD, "Viewer casts Brainstorm (" + delver.getId() + ")");
            g.getGameLog().add(GameLogEntryType.STACK_ADD, "Rival activates something (" + hidden.getId() + ")");
        }
        oa.capture(); ob.capture();
        String ha = eventsText(oa), hb = eventsText(ob);
        Assert.assertEquals(ha, hb, "seat-captured narration differs between hidden worlds");
        Assert.assertFalse(ha.contains("("), "engine ids survived redaction: " + ha);

        String ra = render(oa, ha), rb = render(ob, hb);
        Assert.assertEquals(ra, rb, "observation differs between worlds that differ only in hidden state");
        assertNoneOf(ra, "observation", "Daze", "Reanimate", "Entomb", "Thoughtseize", "Animate Dead",
                "Lightning Bolt", "Chain Lightning", "Fireblast", "Mountain");
        Assert.assertTrue(ra.contains("hand: 2 cards (hidden)"), ra);
        Assert.assertTrue(ra.contains("library 3 (hidden, order unknown)"), ra);
        // v24: how to read the state is said once, in the system prompt, not in every message.
        Assert.assertFalse(ra.contains("LEGEND:"), "the legend is back in the message");
        String system = PlayerControllerLLM.seatFraming("Seat", "GAME PLAN: x", true, true, true);
        Assert.assertTrue(system.contains(SeatObservation.GUIDE), "the system prompt lost the guide to the state");
        Assert.assertFalse(system.contains("PRINCIPLES") || system.contains("WORKED EXAMPLES") || system.contains("at most two"),
                "the faithful system prompt states facts, not coaching (PROMPT-AUDIT.md C1, C2, C5)");
        // The format is the one the decks are built for; the reference is the same terms in every format, and
        // names no eval-pool archetype (2026-10-16 review).
        Assert.assertTrue(system.contains("Legacy format") && system.contains("<reference>"), "the default is Legacy");
        String modernSystem = PlayerControllerLLM.seatFraming("modern", "Seat", "GAME PLAN: x", true, true, true);
        Assert.assertTrue(modernSystem.contains("Magic: The Gathering, Modern format"), modernSystem.substring(0, 120));
        Assert.assertEquals(modernSystem.substring(modernSystem.indexOf("<reference>")), system.substring(system.indexOf("<reference>")),
                "a Legacy and a Modern seat get one reference");
        Assert.assertFalse(system.contains("Archetypes in this pool") || system.contains("Sneak & Show"), "the eval pool is named");
        Assert.assertEquals(PlayerControllerLLM.gameFormat(" Pauper "), "pauper");
        Assert.assertEquals(PlayerControllerLLM.gameFormat(null), "legacy");

        // Every handle the viewer has seen inspects identically in both worlds; no handle reaches a
        // hidden object because hidden objects are never sighted.
        for (int h = 1; h <= 12; h++) {
            String ia = oa.inspect("@" + h), ib = ob.inspect("@" + h);
            Assert.assertEquals(ia, ib, "INSPECT @" + h + " differs between worlds");
            assertNoneOf(ia, "INSPECT @" + h, "Daze", "Reanimate", "Lightning Bolt", "Entomb", "Fireblast");
        }
        // Card-database lookup by name is public text, and says so; it is not evidence of presence.
        String ref = oa.inspect("Daze");
        Assert.assertTrue(ref.startsWith("CARD REFERENCE (public database text; not evidence"), ref);
        Assert.assertEquals(ref, ob.inspect("Daze"));
    }

    /** A puzzle solver is told the author's goal in place of "win the game"; outside puzzle mode the framing
     *  is unchanged. Both get the same terms reference. */
    @Test
    public void aPuzzleSolverIsToldTheGoalAsTheAuthorWroteIt() {
        String game = PlayerControllerLLM.seatFraming("Seat", "", true, true, true);
        try {
            LlmSpikeGui.puzzleBrief = "Goal: Play the Specified Permanent\nTurns Limit: 1\nYou know the top card is Channel.";
            String pz = PlayerControllerLLM.seatFraming("Solver", "", true, true, true);
            Assert.assertTrue(pz.contains("<puzzle>\nGoal: Play the Specified Permanent") && pz.contains("top card is Channel"), pz);
            Assert.assertFalse(pz.contains("Your goal is to win the game"), pz);
            Assert.assertTrue(pz.contains("<reference>"), pz);
        } finally {
            LlmSpikeGui.puzzleBrief = null;
        }
        Assert.assertTrue(game.contains("Your goal is to win the game") && game.contains("<reference>"));
        Assert.assertEquals(PlayerControllerLLM.seatFraming("Seat", "", true, true, true), game);
    }

    static String eventsText(SeatObservation o) {
        StringBuilder b = new StringBuilder();
        for (GameHistory.Ev e : o.events()) b.append('[').append(e.id).append("] T").append(e.turn).append(' ').append(e.type).append(": ").append(e.msg).append('\n');
        return b.toString();
    }

    // ---- narration redaction (object-anchored, not a name dictionary) -------------------------

    /**
     * REVIEW DEFECT 1, negative case. The old capture() built a game-wide dictionary of every
     * face-down card's real name and string-replaced it out of EVERY message. A public card that
     * merely shared a hidden card's name was erased from true history, and (worse) renaming the
     * hidden card changed PUBLIC text. The fix redacts by the object an event actually names.
     */
    @Test
    public void publicEvidenceSurvivesAHiddenCardWithTheSameName() {
        Game g = world(new String[0], new String[0]);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card publicWillbender = card("Willbender", me, ZoneType.Battlefield); // face-up, public
        Card morph = card("Willbender", rival, ZoneType.Battlefield);         // same name, hidden face
        Assert.assertTrue(morph.turnFaceDown(true), "could not turn the test creature face down");
        SeatObservation o = observerFor(g, 0);
        Assert.assertFalse(o.faceKnown(morph), "fixture: the rival's face-down card must be hidden from us");

        // A public event naming the PUBLIC card must survive intact; only the hidden one is redacted.
        g.getGameLog().add(GameLogEntryType.STACK_ADD, "Viewer resolves Willbender (" + publicWillbender.getId() + ")");
        g.getGameLog().add(GameLogEntryType.STACK_ADD, "Rival casts Willbender (" + morph.getId() + ") face down");
        o.capture();
        String h = eventsText(o);
        Assert.assertTrue(h.contains("Viewer resolves Willbender @"), "public evidence was erased:\n" + h);
        Assert.assertFalse(h.contains("Rival casts Willbender"), "hidden identity leaked:\n" + h);
        Assert.assertTrue(h.contains("Rival casts a face-down card"), h);
    }

    /** A hidden card in a private zone, named by the event, must lose its name with its engine id. */
    @Test
    public void hiddenHandCardNameIsRedactedByItsEngineId() {
        Game g = world(new String[] {"Thoughtseize"}, new String[0]);
        Player rival = g.getPlayers().get(1);
        Card hidden = rival.getCardsIn(ZoneType.Hand).get(0);
        SeatObservation o = observerFor(g, 0);
        g.getGameLog().add(GameLogEntryType.STACK_ADD, "Rival casts Thoughtseize (" + hidden.getId() + ")");
        o.capture();
        String h = eventsText(o);
        Assert.assertFalse(h.contains("Thoughtseize"), "hidden hand card leaked by name:\n" + h);
        Assert.assertTrue(h.contains("Rival casts a hidden card"), h);
    }

    // ---- own visibility -----------------------------------------------------------------------

    @Test
    public void ownHandIsListedWithHandlesAndOpponentHandIsOnlyACount() {
        Game g = world(new String[] {"Daze"}, new String[] {"Entomb"});
        String r = render(observerFor(g, 0), "");
        Assert.assertTrue(r.contains("hand(2): "), r);
        Assert.assertTrue(r.contains("Brainstorm"), r);
        Assert.assertTrue(r.contains("Force of Will"), r);
        Assert.assertTrue(r.contains("OPP [Rival]"), r);
        Assert.assertTrue(r.contains("hand: 1 cards (hidden)"), r);
        Assert.assertTrue(r.contains("Griselbrand"), "opponent's graveyard is public: " + r);
        assertNoneOf(r, "observation", "Daze", "Entomb");
        // The rival's own observer sees its own hand, and not ours.
        String rr = render(observerFor(g, 1), "");
        Assert.assertTrue(rr.contains("Daze"), rr);
        assertNoneOf(rr, "rival observation", "Brainstorm", "Force of Will", "Entomb", "Snapcaster");
    }

    // ---- object identity ----------------------------------------------------------------------

    @Test
    public void duplicateCopiesGetDistinctStableHandles() {
        Game g = world(new String[0], new String[0]);
        SeatObservation o = observerFor(g, 0);
        Player me = g.getPlayers().get(0);
        Card v1 = me.getCardsIn(ZoneType.Battlefield).get(0), v2 = me.getCardsIn(ZoneType.Battlefield).get(1);
        String d1 = o.describe(v1, false), d2 = o.describe(v2, false);
        Assert.assertTrue(d1.startsWith("Volcanic Island"), d1);
        Assert.assertNotEquals(handle(d1), handle(d2), "two copies share a handle: " + d1 + " / " + d2);
        Assert.assertEquals(handle(o.describe(v1, false)), handle(d1), "handle is not stable across sightings");
        Assert.assertEquals(o.handleOf(v1), handle(d1));
        Assert.assertEquals(o.handleOf(v2), handle(d2));
        // The state line and a menu label name the same object with the same handle.
        String r = render(o, "");
        Assert.assertTrue(r.contains("@" + handle(d1)) && r.contains("@" + handle(d2)), r);
    }

    /** The object's OWN handle: the trailing "@N", ignoring a "(was @k)" predecessor suffix and any
     *  handles quoted earlier in the text (attachments, targets). */
    static int handle(String described) {
        String d = described.replaceAll("\\s*\\(was @\\d+\\)\\s*$", "").trim();
        Matcher m = HANDLE.matcher(d);
        int last = -1;
        while (m.find()) last = Integer.parseInt(m.group(1));
        Assert.assertTrue(last > 0, "no handle in: " + described);
        return last;
    }

    @Test
    public void zoneChangeMakesANewObjectLinkedOnlyAcrossVisibleZones() {
        Game g = world(new String[0], new String[0]);
        SeatObservation o = observerFor(g, 0);
        Player me = g.getPlayers().get(0);
        Card delver = me.getCardsIn(ZoneType.Battlefield).get(2);
        int h0 = handle(o.describe(delver, false));

        // Battlefield -> graveyard: both zones are visible, so the new object cites its predecessor.
        Card inYard = g.getAction().moveToGraveyard(delver, null);
        Assert.assertEquals(o.handleOf(inYard), -1, "a zone change must retire the old handle before re-sighting");
        String d1 = o.describe(inYard, false);
        int h1 = handle(d1);
        Assert.assertNotEquals(h1, h0, "zone change did not make a new handle: " + d1);
        Assert.assertTrue(d1.contains("(was @" + h0 + ")"), "public path not linked: " + d1);
        String hist = o.inspect("@" + h0);
        Assert.assertTrue(hist.contains("HISTORICAL"), hist);
        Assert.assertTrue(o.inspect("@" + h1).contains("(current)"), o.inspect("@" + h1));

        // Graveyard -> library (hidden) -> battlefield: the path ran through a hidden zone, so the
        // reappearing object is fresh and unlinked. Nothing may tie it to @h1.
        Card inLib = g.getAction().moveToLibrary(inYard, null);
        Card back = g.getAction().moveToPlay(inLib, null, null);
        String d2 = o.describe(back, false);
        int h2 = handle(d2);
        Assert.assertNotEquals(h2, h1);
        Assert.assertFalse(d2.contains("(was @"), "linked across a hidden shuffle path: " + d2);
    }

    @Test
    public void controlChangeKeepsTheObjectAndMovesItToTheNewControllersBoard() {
        Game g = world(new String[0], new String[0]);
        SeatObservation o = observerFor(g, 0);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card delver = me.getCardsIn(ZoneType.Battlefield).get(2);
        int h = handle(o.describe(delver, false));
        delver.setController(rival, g.getNextTimestamp());
        g.getAction().controllerChangeZoneCorrection(delver); // what the engine's state check does after a control change
        Assert.assertEquals(o.handleOf(delver), h, "control change is not a zone change; the handle must survive");
        String r = render(o, "");
        int youAt = r.indexOf("YOU ["), oppAt = r.indexOf("OPP [");
        int delverAt = r.indexOf("Delver of Secrets");
        Assert.assertTrue(delverAt > oppAt && oppAt > youAt, "Delver should now be listed under the opponent:\n" + r);
        Assert.assertTrue(o.inspect("@" + h).contains("controller: Rival"), o.inspect("@" + h));
    }

    // ---- face-down ----------------------------------------------------------------------------

    @Test
    public void opponentsFaceDownPermanentHidesItsIdentityButNotFromItsController() {
        Game g = world(new String[0], new String[0]);
        Player rival = g.getPlayers().get(1);
        Card morph = card("Willbender", rival, ZoneType.Battlefield);
        Assert.assertTrue(morph.turnFaceDown(true), "could not turn the test creature face down");
        SeatObservation mine = observerFor(g, 0), theirs = observerFor(g, 1);

        String d = mine.describe(morph, true); // even when the engine PRESENTS it as a candidate
        Assert.assertTrue(d.startsWith("face-down "), d);
        assertNoneOf(d, "face-down label", "Willbender");
        String r = render(mine, "");
        assertNoneOf(r, "observation", "Willbender");
        Assert.assertTrue(r.contains("face-down"), r);
        int h = handle(d);
        assertNoneOf(mine.inspect("@" + h), "INSPECT", "Willbender");
        Assert.assertTrue(mine.inspect("@" + h).contains("identity hidden from you"), mine.inspect("@" + h));

        String own = theirs.describe(morph, false);
        Assert.assertTrue(own.contains("Willbender"), "controller may look at its own morph: " + own);
        Assert.assertTrue(own.contains("[face-down, you may look]"), own);

        // Narration naming the hidden face is redacted for the opponent, not for the controller.
        String line = "Rival casts Willbender (" + morph.getId() + ") face down";
        g.getGameLog().add(GameLogEntryType.STACK_ADD, line);
        mine.capture(); theirs.capture();
        String mineText = eventsText(mine), theirsText = eventsText(theirs);
        assertNoneOf(mineText, "opponent narration", "Willbender");
        Assert.assertTrue(theirsText.contains("Willbender"), theirsText);
    }

    /** G2: a face-down card in EXILE (zone-visible, face hidden) must not reveal its identity, to
     *  anyone — the engine's mayFaceDownBeShownTo permission covers only Battlefield/Stack/Sideboard
     *  for the controller. */
    @Test
    public void faceDownCardInExileHidesItsIdentity() {
        Game g = world(new String[0], new String[0]);
        Player rival = g.getPlayers().get(1);
        Card hidden = card("Willbender", rival, ZoneType.Exile);
        Assert.assertTrue(hidden.turnFaceDown(true), "could not turn the exiled card face down");
        SeatObservation o = observerFor(g, 0);
        Assert.assertFalse(o.identityKnown(hidden), "fixture: a face-down exile card must be hidden");
        String r = render(o, "");
        Assert.assertTrue(r.contains("exile(1)"), r);
        assertNoneOf(r, "exile", "Willbender");
        Assert.assertTrue(r.contains("face-down"), r);
    }

    /** G2: a TOKEN is a distinct permanent with its own handle, rendered with its real P/T. */
    @Test
    public void tokensGetTheirOwnIdentityAndRender() {
        Game g = world(new String[0], new String[0]);
        Player me = g.getPlayers().get(0);
        Card host = me.getCardsIn(ZoneType.Battlefield).get(0);
        forge.game.spellability.SpellAbility tokenSa = forge.game.ability.AbilityFactory.getAbility(
                "AB$ Token | Cost$ 0 | TokenScript$ r_1_1_goblin | SpellDescription$ make a token.", host);
        Card proto = forge.game.card.token.TokenInfo.getProtoType("r_1_1_goblin", tokenSa, me);
        Assert.assertNotNull(proto, "fixture: no token prototype for r_1_1_goblin");
        proto.setGamePieceType(forge.card.GamePieceType.TOKEN);
        me.getZone(ZoneType.Battlefield).add(proto);

        SeatObservation o = observerFor(g, 0);
        String d = o.shortRef(proto);
        Assert.assertTrue(d.contains("Goblin"), d);
        Assert.assertTrue(d.contains("1/1"), d);
        Assert.assertTrue(d.contains("@"), d);
        Assert.assertNotEquals(o.handleOf(proto), o.handleOf(host), "a token must not share the host's handle");
        String r = render(o, "");
        Assert.assertTrue(r.contains("Goblin"), r);
        // A token has no database entry: inspecting it by name answers with the object (it was "no card named").
        for (String asked : new String[] {"Goblin", "Goblin Token", "goblin token"}) {
            String seen = o.inspect(asked);
            Assert.assertTrue(seen.contains("@" + o.handleOf(proto) + " (current)"), asked + " -> " + seen);
        }
        Assert.assertTrue(o.inspect("Nonexistent Thing").startsWith("ERROR"), "a name nothing has is still an error");
    }

    // ---- reveals through the live controller --------------------------------------------------

    static final class SilentBridge implements LLMBridge {
        public String ask(String prompt) { return null; }
        public String getLabel() { return "silent"; }
        public String getModel() { return "silent"; }
        public long getTotalMs() { return 0; }
        public int getCalls() { return 0; }
    }

    static PlayerControllerLLM faithfulController(Game g, int seat) {
        Player p = g.getPlayers().get(seat);
        PlayerControllerLLM.TEST_PROFILE_OVERRIDE = ContextProfile.V4_FAITHFUL;
        try {
            return new PlayerControllerLLM(g, p, p.getLobbyPlayer(), p.getName(), "", new SilentBridge(), new SilentBridge(), "llm");
        } finally {
            PlayerControllerLLM.TEST_PROFILE_OVERRIDE = null;
        }
    }

    @Test
    public void revealsDeliveredToASeatAreRecordedForThatSeatOnly() {
        Game g = world(new String[] {"Daze", "Reanimate"}, new String[] {"Entomb"});
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        PlayerControllerLLM mine = faithfulController(g, 0), theirs = faithfulController(g, 1);
        Assert.assertNotNull(mine.observer(), "v4-faithful must construct an observer");
        Assert.assertNotNull(theirs.observer());

        // Thoughtseize-style: the engine shows US the rival's hand through our controller's reveal hook.
        mine.reveal(new CardCollection(rival.getCardsIn(ZoneType.Hand)), ZoneType.Hand, rival, "Thoughtseize", true);
        String r = render(mine.observer(), "");
        Assert.assertTrue(r.contains("REVEALS TO YOU (Forge game log"), r);
        Assert.assertTrue(r.contains("Daze") && r.contains("Reanimate"), r);
        Assert.assertTrue(r.contains("Rival's Hand"), r);
        Assert.assertTrue(r.contains("hand: 2 cards (hidden)"), "current state stays a count; the reveal is history: " + r);
        String ev = eventsText(mine.observer());
        Assert.assertTrue(ev.contains("[private reveal to you] Thoughtseize from Rival's Hand: Daze"), ev);
        // The rival's seat saw nothing of the sort, and never sees our hand.
        String rr = render(theirs.observer(), "");
        assertNoneOf(rr, "rival observation", "REVEALS TO YOU", "Brainstorm", "Force of Will", "Entomb");
        Assert.assertFalse(eventsText(theirs.observer()).contains("private reveal"), eventsText(theirs.observer()));

        // Presented candidates (a searched or revealed set handed to a menu) are recorded as reveals too.
        Card hiddenLib = rival.getCardsIn(ZoneType.Library).get(0);
        String label = mine.cardLabel(hiddenLib);
        Assert.assertTrue(label.startsWith("Entomb"), label);
        Assert.assertTrue(eventsText(mine.observer()).contains("engine presented Entomb from Rival's Library"), eventsText(mine.observer()));
        // ...but a candidate never presented stays hidden in ordinary state rendering.
        assertNoneOf(render(theirs.observer(), ""), "rival", "Snapcaster");
        Assert.assertEquals(me.getName(), "Viewer");
    }

    @Test
    public void menuLabelsAndStateShareHandlesAndTheLegacyProfileIsUntouched() {
        Game g = world(new String[0], new String[0]);
        Player me = g.getPlayers().get(0);
        PlayerControllerLLM faithful = faithfulController(g, 0);
        Card v1 = me.getCardsIn(ZoneType.Battlefield).get(0);
        String state = render(faithful.observer(), "");
        String label = faithful.cardLabel(v1);
        Assert.assertTrue(state.contains("@" + handle(label)), "menu label handle absent from state:\n" + state);
        Assert.assertEquals(label, faithful.observer().describe(v1, true));

        // Legacy profile: no observer, labels are the static candidateLabel byte-for-byte.
        PlayerControllerLLM legacy = new PlayerControllerLLM(g, me, me.getLobbyPlayer(), me.getName(), "",
                new SilentBridge(), new SilentBridge(), "llm");
        Assert.assertNull(legacy.observer(), "legacy profile must not construct an observer");
        Assert.assertEquals(legacy.cardLabel(v1), PlayerControllerLLM.candidateLabel(v1));
    }

    // ---- INSPECT via the memory tool surface --------------------------------------------------

    @Test
    public void inspectThroughContextMemoryIsBudgetedAndHistoricalAfterZoneChange() {
        Game g = world(new String[0], new String[0]);
        SeatObservation o = observerFor(g, 0);
        Player me = g.getPlayers().get(0);
        Card delver = me.getCardsIn(ZoneType.Battlefield).get(2);
        int h = handle(o.describe(delver, false));
        ContextMemory mem = new ContextMemory();
        mem.setInspector(o::inspect);
        String cur = mem.execute("INSPECT @" + h);
        Assert.assertTrue(cur.contains("(current)") && cur.contains("Delver of Secrets"), cur);
        Assert.assertTrue(cur.contains("oracle:"), cur);
        g.getAction().moveToGraveyard(delver, null);
        String old = mem.execute("INSPECT @" + h);
        Assert.assertTrue(old.contains("HISTORICAL"), old);
        Assert.assertTrue(mem.execute("INSPECT @999").startsWith("ERROR: unknown handle"), mem.execute("INSPECT @999"));
        Assert.assertTrue(mem.execute("INSPECT Not A Real Card Name").startsWith("ERROR: no card named"));
        List<String> prompts = new ArrayList<>();
        String reply = mem.ask("DECISION", p -> { prompts.add(p); return prompts.size() == 1 ? "INSPECT @" + h : "CHOICE: 1"; });
        Assert.assertEquals(reply, "CHOICE: 1");
        Assert.assertTrue(prompts.get(1).contains("MEMORY RESULT (historical data):\n@" + h + " is HISTORICAL"), prompts.get(1));
    }

    /** runs/loop/g08 (seed 61, T3 and T5): the seat cast Cabal Therapy targeting ITSELF to bin
     *  Griselbrand, then a separate name ask -- which never said who the target was and told it to name
     *  "the card most likely there" -- named Ajani and then Amped Raptor, cards in the opponent's hand.
     *  The name decision must state whose hand the named card leaves. */
    @Test
    public void aNameAskStatesWhoTheSpellTargets() {
        Game g = bareGame();
        Player me = g.getPlayers().get(0), opp = g.getPlayers().get(1);
        Card therapy = card("Cabal Therapy", me, ZoneType.Hand);
        forge.game.spellability.SpellAbility sa = null;
        for (forge.game.spellability.SpellAbility s : therapy.getSpellAbilities()) if (s.isSpell()) { sa = s; break; }
        Assert.assertNotNull(sa);
        sa.setActivatingPlayer(me);
        Assert.assertEquals(PlayerControllerLLM.targetNote(sa, me), "", "no target chosen yet: nothing to state");

        sa.getSubAbility().getTargets().add(me);
        String self = PlayerControllerLLM.targetNote(sa, me);
        Assert.assertTrue(self.contains("YOU (Viewer)"), self);

        sa.getSubAbility().resetTargets();
        sa.getSubAbility().getTargets().add(opp);
        String them = PlayerControllerLLM.targetNote(sa, me);
        Assert.assertTrue(them.contains("Rival"), them);
        Assert.assertFalse(them.contains("YOU"), them);
    }

    /** runs/loop/g08 (seed 61, T1 and T3): Unmask sat in hand beside four other black cards and was
     *  never on the play menu ("Unmask isn't offered as an option, so I can't set up Reanimate yet").
     *  A spell castable by its alternative cost (exile a black card) must be offered. */
    @Test
    public void aSpellCastableOnlyByItsAlternativeCostIsOffered() {
        Game g = bareGame();
        Player me = g.getPlayers().get(0);
        card("Unmask", me, ZoneType.Hand);
        card("Griselbrand", me, ZoneType.Hand);
        PlayerControllerLLM.PlayOptions po = PlayerControllerLLM.enumeratePlayOptions(me, true);
        List<String> labels = PlayerControllerLLM.buildPlayLabels(po.spells, po.landPlays);
        Assert.assertTrue(labels.stream().anyMatch(l -> l.contains("Unmask")), labels.toString());
    }

    /** Issue #106: the menu stopped adding spells after the twelfth, and said nothing. Thirteen
     *  zero-cost spells in hand must give thirteen CAST lines; on the capped menu the thirteenth
     *  (Welding Jar, last in hand order) is missing. */
    @Test
    public void everyCastableSpellIsOfferedPastTwelve() {
        Game g = bareGame();
        Player me = g.getPlayers().get(0);
        String[] hand = {"Ornithopter", "Memnite", "Phyrexian Walker", "Shield Sphere", "Mox Pearl",
                "Mox Sapphire", "Mox Jet", "Mox Ruby", "Mox Emerald", "Lotus Petal", "Mishra's Bauble",
                "Urza's Bauble", "Welding Jar"};
        for (String n : hand) card(n, me, ZoneType.Hand);
        PlayerControllerLLM.PlayOptions po = PlayerControllerLLM.enumeratePlayOptions(me, true);
        List<String> labels = PlayerControllerLLM.buildPlayLabels(po.spells, po.landPlays);
        for (String n : hand)
            Assert.assertTrue(labels.stream().anyMatch(l -> l.startsWith("CAST " + n + " ")), n + " missing from " + labels);
    }

    /** docs/harness/MODEL-LIMITS.md: nothing the observation shows is cut. An event's text was cut at
     *  90 characters (19-31% of asks in runs/compare lost the end of an event, block assignments among
     *  them), an opponent card's text at 320 (Ragavan lost its Dash clause), reveals to the latest 6
     *  (48% of asks), and an object's zone trail to 8 moves. */
    @Test
    public void nothingTheObservationShowsIsCut() {
        Game g = world(new String[] {"Thoughtseize"}, new String[] {"Entomb"});
        Player rival = g.getPlayers().get(1);
        SeatObservation o = observerFor(g, 0);
        String longEvent = "Rival assigned Murktide Regent to block Thalia, Guardian of Thraben. Rival assigned "
                + "Dragon's Rage Channeler to block Mother of Runes. Rival didn't block Stoneforge Mystic.";
        g.getGameLog().add(GameLogEntryType.COMBAT, longEvent);
        o.capture();
        GameHistory.Ev last = o.events().get(o.events().size() - 1);
        Assert.assertEquals(last.msg, longEvent);

        card("Ragavan, Nimble Pilferer", rival, ZoneType.Battlefield);
        for (int i = 0; i < 10; i++) o.recordReveal("reveal number " + i);
        String r = render(o, "");
        Assert.assertTrue(r.contains("beginning of the next end step"), "Ragavan's text was cut:\n" + r);
        for (int i = 0; i < 10; i++) Assert.assertTrue(r.contains("reveal number " + i), r);

        Card creature = card("Griselbrand", rival, ZoneType.Battlefield);
        Zone battlefield = creature.getZone();
        Zone yard = card("Dark Ritual", rival, ZoneType.Graveyard).getZone();
        o.describe(creature, false);
        int h = o.handleOf(creature);
        for (int i = 0; i < 12; i++) o.onZoneChange(new GameEventCardChangeZone(creature, battlefield, yard));
        String hist = o.inspect("@" + h);
        Assert.assertEquals(hist.split("battlefield -> graveyard", -1).length - 1, 12, hist);
    }

    /** Mana available is the mana the engine says each source makes, not a count of sources: the three Tron lands
     *  make seven, Ancient Tomb two (g7: Kozilek's Command looked forced at X=0 while the line said 2 sources). */
    @Test
    public void manaAvailableIsTheEnginesManaNotACountOfSources() {
        Game g = LineFindingProbeTest.bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        LineFindingProbeTest.card("Urza's Tower", me, ZoneType.Battlefield);
        LineFindingProbeTest.card("Urza's Mine", me, ZoneType.Battlefield);
        LineFindingProbeTest.card("Urza's Power Plant", me, ZoneType.Battlefield);
        String tron = PlayerControllerLLM.manaAvailable(me);
        Assert.assertTrue(tron.startsWith("{C:7} up to 7 mana (3 untapped sources;"), tron);
        Assert.assertTrue(tron.contains("Urza's Tower makes 3") && tron.contains("Urza's Mine makes 2"), tron);
        LineFindingProbeTest.card("Ancient Tomb", me, ZoneType.Battlefield);
        LineFindingProbeTest.card("Volcanic Island", me, ZoneType.Battlefield);
        String more = PlayerControllerLLM.manaAvailable(me);
        Assert.assertTrue(more.startsWith("{U:1 R:1 C:9} up to 10 mana (5 untapped sources;"), more);
        Assert.assertTrue(more.contains("Ancient Tomb makes 2"), more);
        // The caveat on counting a source under every colour is the guide's, said once (critique P8; AskNoiseTest).
        Assert.assertTrue(SeatObservation.manaLine(me).contains("5 untapped sources"), SeatObservation.manaLine(me));
    }

    /** runs/c3/ant-storm-default T11: Chrome Mox with Brainstorm imprinted makes blue, the menu offered Ponder {U} as
     *  castable, and the line said {B:1}: a reflected or chosen colour was read as no colour. */
    @Test
    public void aReflectedColourIsCounted() {
        Game g = LineFindingProbeTest.bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        LineFindingProbeTest.card("Swamp", me, ZoneType.Battlefield);
        forge.game.card.Card mox = LineFindingProbeTest.card("Chrome Mox", me, ZoneType.Battlefield);
        mox.addImprintedCard(LineFindingProbeTest.card("Brainstorm", me, ZoneType.Exile));
        String line = PlayerControllerLLM.manaAvailable(me);
        Assert.assertTrue(line.startsWith("{U:1 B:1} up to 2 mana (2 untapped sources"), line);
    }

    /** A spell on the stack is said to be waiting to resolve, not "pending": with its own Duress on the stack,
     *  Luna read "1 pending" as a Duress choice it was owed and reported the menu as wrong (C3 ANT, T3). */
    @Test
    public void aSpellOnTheStackIsSaidToBeUnresolved() {
        Game g = LineFindingProbeTest.bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        g.getPhaseHandler().devModeSet(PhaseType.MAIN1, rival);
        forge.game.card.Card duress = card("Duress", rival, ZoneType.Hand);
        forge.game.spellability.SpellAbility sa = duress.getFirstSpellAbility();
        sa.setActivatingPlayer(rival);
        sa.getTargets().add(me);
        sa.setHostCard(g.getAction().moveToStack(duress, sa));
        g.getStack().add(sa);
        String r = render(observerFor(g, 0), "");
        int at = r.indexOf("STACK (engine, top first): ");
        Assert.assertTrue(at >= 0, r);
        String line = r.substring(at, r.indexOf('\n', at));
        Assert.assertTrue(line.startsWith("STACK (engine, top first): 1 not yet resolved (it resolves when both players"
                + " pass in a row): #1 spell Duress"), line);
        Assert.assertFalse(line.contains("pending"), line);
    }

    /** Every kind of public game state the engine keeps is in the seat's state: counters, damage, attachments,
     *  loyalty, tapped, face-down, phased out, poison, energy, monarch, initiative, city's blessing, day/night. */
    @Test
    public void everyPublicStateFacetIsShown() {
        Game g = LineFindingProbeTest.bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        forge.game.card.Card bears = LineFindingProbeTest.card("Grizzly Bears", me, ZoneType.Battlefield);
        bears.addCounterInternal(forge.game.card.CounterEnumType.P1P1, 2, me, false, null, null);
        bears.setDamage(1);
        forge.game.card.Card aura = LineFindingProbeTest.card("Rancor", me, ZoneType.Battlefield);
        aura.attachToEntity(bears, null, true);
        forge.game.card.Card sword = LineFindingProbeTest.card("Bonesplitter", me, ZoneType.Battlefield);
        sword.attachToEntity(bears, null, true);
        forge.game.card.Card walker = LineFindingProbeTest.card("Jace, the Mind Sculptor", rival, ZoneType.Battlefield);
        walker.addCounterInternal(forge.game.card.CounterEnumType.LOYALTY, 3, rival, false, null, null);
        forge.game.card.Card phased = LineFindingProbeTest.card("Llanowar Elves", rival, ZoneType.Battlefield);
        phased.setPhasedOut(rival);
        forge.game.card.Card morph = LineFindingProbeTest.card("Willbender", rival, ZoneType.Battlefield);
        morph.turnFaceDown(true);
        forge.game.card.Card tapped = LineFindingProbeTest.card("Craw Wurm", rival, ZoneType.Battlefield);
        tapped.setTapped(true);
        forge.game.GameEntityCounterTable table = new forge.game.GameEntityCounterTable();
        me.addPoisonCounters(3, rival, table);
        table.replaceCounterEffect(g, null);
        g.getAction().checkStaticAbilities();
        me.addCounterInternal(forge.game.card.CounterEnumType.ENERGY, 4, me, false, null, null);
        g.setMonarch(me);
        g.setHasInitiative(rival);
        g.setDayTime(Boolean.FALSE);   // Forge: false is day, true is night
        rival.setBlessing(true, null);
        String r = SeatObservationTest.render(SeatObservationTest.observerFor(g, 0), "");
        String head = r.substring(0, r.indexOf('\n'));
        String you = r.substring(r.indexOf("YOU ["), r.indexOf('\n', r.indexOf("YOU [")));
        String opp = r.substring(r.indexOf("OPP ["), r.indexOf("OPPONENT CARDS") < 0 ? r.indexOf("STACK") : r.indexOf("OPPONENT CARDS"));
        Assert.assertTrue(head.contains("it is day"), head);
        Assert.assertTrue(you.contains("poison 3/10") && you.contains("energy 4") && you.contains("monarch"), you);
        Assert.assertTrue(opp.contains("has the initiative") && opp.contains("has the city's blessing"), opp);
        Assert.assertTrue(opp.contains("Llanowar Elves") && opp.contains("[phased out]"), "a phased-out permanent is shown: " + opp);
        Assert.assertTrue(r.contains("[+1/+1 x2]") && r.contains("[damage 1]") && r.contains("[loyalty 3]") && r.contains("[tapped]")
                && r.contains("attached to Grizzly Bears") && r.contains("face-down Creature 2/2"), r);
    }

    /** What a permanent remembers is shown: Pithing Needle's named card, Cavern's type, Chrome Mox's imprint, a token. */
    @Test
    public void whatAPermanentRemembersIsShown() {
        Game g = LineFindingProbeTest.bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        forge.game.card.Card needle = LineFindingProbeTest.card("Pithing Needle", rival, ZoneType.Battlefield);
        needle.addNamedCard("Jace, the Mind Sculptor");
        forge.game.card.Card cavern = LineFindingProbeTest.card("Cavern of Souls", me, ZoneType.Battlefield);
        cavern.setChosenType("Human");
        forge.game.card.Card mox = LineFindingProbeTest.card("Chrome Mox", me, ZoneType.Battlefield);
        mox.addImprintedCard(LineFindingProbeTest.card("Brainstorm", me, ZoneType.Exile));
        forge.game.card.Card sick = LineFindingProbeTest.card("Grizzly Bears", me, ZoneType.Battlefield);
        sick.setSickness(true);
        forge.game.card.Card tok = LineFindingProbeTest.card("Grizzly Bears", rival, ZoneType.Battlefield);
        tok.setGamePieceType(forge.card.GamePieceType.TOKEN);
        g.getAction().checkStaticAbilities();
        String r = SeatObservationTest.render(SeatObservationTest.observerFor(g, 0), "");
        Assert.assertTrue(r.contains("Pithing Needle [untapped] [named: Jace, the Mind Sculptor]"), r);
        Assert.assertTrue(r.contains("[chosen type: Human]"), r);
        Assert.assertTrue(r.contains("Chrome Mox [untapped] [imprinted: Brainstorm @"), r);
        Assert.assertTrue(r.contains("Grizzly Bears 2/2 [untapped] [token]"), r);
    }

    /** A card waiting outside the battlefield shows how: a suspended card its time counters. */
    @Test
    public void aSuspendedCardShowsItsTimeCounters() {
        Game g = LineFindingProbeTest.bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        forge.game.card.Card av = LineFindingProbeTest.card("Ancestral Vision", me, ZoneType.Exile);
        av.addCounterInternal(forge.game.card.CounterEnumType.TIME, 3, me, false, null, null);
        String r = SeatObservationTest.render(SeatObservationTest.observerFor(g, 0), "");
        int at = r.indexOf("Ancestral Vision");
        String line = r.substring(at, r.indexOf('\n', at));
        Assert.assertTrue(line.contains("[suspended]") && line.toLowerCase().matches(".*\\[time[^\\]]*3\\].*"), line);
    }

    /** Mana only for some spells is kept apart, in the card's words: two Great Halls make {C:2} for anything;
     *  their any colour is for instants and sorceries only (std-g10 showed it as five colours for anything). */
    @Test
    public void restrictedManaIsKeptApart() {
        Game g = LineFindingProbeTest.bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        LineFindingProbeTest.card("Great Hall of the Biblioplex", me, ZoneType.Battlefield);
        LineFindingProbeTest.card("Great Hall of the Biblioplex", me, ZoneType.Battlefield);
        String line = PlayerControllerLLM.manaAvailable(me);
        Assert.assertTrue(line.startsWith("{C:2} up to 2 mana (2 untapped sources; also mana only for some spells, not counted"
                + " above: Great Hall of the Biblioplex x2: "), line);
        Assert.assertTrue(line.contains("instant or sorcery"), line);
    }

    /** A filter adds no mana, but its colours count: Sunken Ruins makes {C}, or turns one mana into U/B mana. */
    @Test
    public void aFilterCountsItsColoursButNotExtraMana() {
        Game g = LineFindingProbeTest.bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        LineFindingProbeTest.card("Sunken Ruins", me, ZoneType.Battlefield);
        Assert.assertEquals(PlayerControllerLLM.manaAvailable(me), "{U:1 B:1 C:1} up to 1 mana (1 untapped sources)");
    }

    /** A source the engine cannot activate now makes no mana: a tapped land, a summoning-sick creature. */
    @Test
    public void aSourceThatCannotBeActivatedMakesNoMana() {
        Game g = LineFindingProbeTest.bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        LineFindingProbeTest.card("Forest", me, ZoneType.Battlefield);
        LineFindingProbeTest.card("Mountain", me, ZoneType.Battlefield).setTapped(true);
        LineFindingProbeTest.card("Llanowar Elves", me, ZoneType.Battlefield).setSickness(true);
        Assert.assertEquals(PlayerControllerLLM.manaAvailable(me), "{G:1} up to 1 mana (1 untapped sources)");
        int[] t = PlayerControllerLLM.untappedManaTally(me);
        Assert.assertEquals(t[6], 1);
        Assert.assertEquals(t[7], 1);
    }

    /** The hand tag names a total shortfall the colours do not explain: two Forests for Craw Wurm ({4}{G}{G}). */
    @Test
    public void theHandTagNamesATotalShortfall() {
        Game g = LineFindingProbeTest.bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        LineFindingProbeTest.card("Forest", me, ZoneType.Battlefield);
        LineFindingProbeTest.card("Forest", me, ZoneType.Battlefield);
        Card wurm = LineFindingProbeTest.card("Craw Wurm", me, ZoneType.Hand);
        Assert.assertEquals(PlayerControllerLLM.affordability(me, wurm, PlayerControllerLLM.untappedManaTally(me)),
                "(need 4 more mana)");
    }

    /** The "may shuffle" after a Ponder order states the order it would undo, known from the ability (MayShuffle),
     *  not from the engine message's wording: a message that never says "shuffle" still gets the note. */
    @Test
    public void theShuffleAfterAnOrderIsKnownFromTheAbility() {
        PlayerControllerLLM.TEST_PROFILE_OVERRIDE = ContextProfile.V4_FAITHFUL;
        try {
            Game g = LineFindingProbeTest.bareGame(PhaseType.MAIN1);
            Player me = g.getPlayers().get(0);
            Card ponder = LineFindingProbeTest.card("Ponder", me, ZoneType.Hand);
            CardCollection top = new CardCollection();
            for (String n : new String[]{"Island", "Forest", "Mountain"}) top.add(LineFindingProbeTest.card(n, me, ZoneType.Library));
            LineFindingProbeTest.Recorder r = new LineFindingProbeTest.Recorder("PICKS: 1, 2, 3");
            PlayerControllerLLM ctrl = new PlayerControllerLLM(g, me, new LobbyPlayerAi("Seat", null), "Seat", "", r, r, "llm");
            me.dangerouslySetController(ctrl);
            forge.game.spellability.SpellAbility sa = ponder.getFirstSpellAbility();
            sa.setActivatingPlayer(me);
            ctrl.orderMoveToZoneList(top, ZoneType.Library, sa);
            ctrl.confirmAction(sa, null, "Bibliothek mischen?", null, null, null);
            String last = r.prompts.get(r.prompts.size() - 1);
            Assert.assertTrue(last.contains("You just put these on top of that library, top first"), last);
        } finally {
            PlayerControllerLLM.TEST_PROFILE_OVERRIDE = null;
        }
    }

    /** A keyword granted to a player (Leyline of Sanctity's hexproof) is the player's, said on its line, not a card in
     *  its command zone (#368): the engine keeps it on a "Keyword Effects" object there, which the state listed with a
     *  handle as if the seat could inspect, cast or target it. */
    @Test
    public void aPlayersGrantedKeywordIsOnItsLineNotACommandCard() {
        Game g = world(new String[] {"Thoughtseize"}, new String[] {"Entomb"});
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        card("Leyline of Sanctity", rival, ZoneType.Battlefield);
        g.getAction().checkStaticAbilities();
        Assert.assertTrue(rival.getCardsIn(ZoneType.Command).stream().anyMatch(c -> "Keyword Effects".equals(c.getName())),
                "the engine holds the hexproof on its Keyword Effects object");
        String r = render(observerFor(g, 0), "");
        Assert.assertFalse(r.contains("Keyword Effects"), r);
        String opp = r.lines().filter(l -> l.startsWith("OPP [")).findFirst().orElse("");
        Assert.assertTrue(opp.contains("| has hexproof"), opp);
        Assert.assertFalse(r.lines().filter(l -> l.startsWith("YOU [")).findFirst().orElse("").contains("| has "),
                "the seat has no keyword yet");
        card("Leyline of Sanctity", me, ZoneType.Battlefield);   // the seat's own line says its keywords too
        g.getAction().checkStaticAbilities();
        // A keyword is said by its title, not its script string ("Protection:Player.Opponent:each of your opponents"), and
        // one with no title (Winter Orb's "UntapAdjust:Land:1") is not shown, never as a bare "| has ".
        card("Absolute Virtue", me, ZoneType.Battlefield);
        card("Winter Orb", rival, ZoneType.Battlefield);
        g.getAction().checkStaticAbilities();
        Assert.assertTrue(me.getKeywords().getValues().stream().anyMatch(k -> k.getOriginal().startsWith("UntapAdjust")),
                "Winter Orb gives the seat its untitled keyword");
        String all = render(observerFor(g, 0), "");
        String you = all.lines().filter(l -> l.startsWith("YOU [")).findFirst().orElse("");
        Assert.assertTrue(you.contains("| has hexproof"), you);
        Assert.assertTrue(you.contains("| has protection from each of your opponents"), you);
        Assert.assertFalse(you.toLowerCase(java.util.Locale.ROOT).contains("untapadjust"), you);
        Assert.assertFalse(you.matches(".*\\| has ( \\||$).*"), you);
        // The guide's other half (#408): the card that gives the unnamed keyword has its printed text in the prompt.
        int seen = all.indexOf("OPPONENT CARDS YOU HAVE SEEN");
        Assert.assertTrue(seen >= 0 && all.indexOf("  Winter Orb: ", seen) > seen, all);
    }

    /** The guide says the player line shows only the keywords the engine names (#408). */
    @Test
    public void theGuideSaysWhichKeywordsAPlayerLineShows() {
        Assert.assertFalse(SeatObservation.GUIDE.contains("any keyword the player has"), SeatObservation.GUIDE);
        Assert.assertTrue(SeatObservation.GUIDE.contains("a keyword the engine leaves unnamed is not shown here"),
                SeatObservation.GUIDE);
    }

    // ---- the cache order (v5-cache) and the legacy bytes it must not move ------------------------------------

    static String sha12(String s) {
        try {
            byte[] d = java.security.MessageDigest.getInstance("SHA-256").digest(s.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder b = new StringBuilder();
            for (int i = 0; i < 6; i++) b.append(String.format("%02x", d[i]));
            return b.toString();
        } catch (Exception e) { throw new IllegalStateException(e); }
    }

    /** One state with every block the cache order moves or drops: an opponent's card, a reveal, a history, a plan. */
    static SeatObservation pinnedState() {
        Game g = world(new String[] {"Thoughtseize"}, new String[] {"Entomb"});
        card("Orcish Bowmasters", g.getPlayers().get(1), ZoneType.Battlefield);
        SeatObservation o = observerFor(g, 0);
        o.recordReveal("saw their hand [Force of Will]");
        return o;
    }

    static final String PINNED_HISTORY = "GAME HISTORY (Forge game log, compacted; E<n> are canonical event ids):\n  T1 [E1-E1]: x\n";

    /** v4-faithful's state and guide keep their bytes (the values were read from origin/main at 26f8942, before the
     *  cache order was added): recorded runs stay comparable with new ones under that profile. */
    @Test
    public void theLegacyFaithfulStateAndGuideKeepTheirBytes() {
        String r = pinnedState().render("seat", ContextProfile.V4_FAITHFUL, PINNED_HISTORY, "hold up mana", 1);
        // 2026-11-17 (critique P4, observation-faithful-v47): FACTS' combat line changed for every faithful profile.
        // 2026-12-12 (critique batches 3-4, observation-faithful-v49, harness-epoch-106): the plan line says only its age,
        // FACTS is headed ESTIMATES, the mana caveat and NOT VISIBLE's fixed text moved to the guide, on purpose.
        // 2026-12-19 (full-play #3, observation-faithful-v51): the seat's Volcanic Islands say "makes: U | R", on purpose.
        Assert.assertEquals(sha12(r), "7e35f3ba9550", r);
        // 2026-12-19 (observation-faithful-v50, full-play #2): the guide explains the untested-payment hand tag.
        // 2026-12-20 (observation-faithful-v56): the guide explains the known library bottom line, on purpose.
        Assert.assertEquals(sha12(SeatObservation.guide()), "fda1236cc9b2", SeatObservation.guide());
        Assert.assertEquals(SeatObservation.guide(ContextProfile.V4_FAITHFUL), SeatObservation.guide());
        Assert.assertEquals(SeatObservation.version(ContextProfile.V4_FAITHFUL), SeatObservation.VERSION);
        // 2026-11-17: moved with observation-faithful-v47 (critique P4), on purpose; 2026-12-12 with v49 (batches 3-4);
        // 2026-12-19 with v50 (the guide line on the untested-payment hand tag); 2026-12-19 with v51 (the version string
        // is in the profile's preimage; the board's makes: note; the guide is unchanged); 2026-12-20 with v52 (the
        // version string only: the "you may play:" line is absent from this state); 2026-12-20 with v53 (the version string: the
        // hidden-information lines are absent from this state); 2026-12-20 with v54 (the version string: audit 8's
        // lines are absent from this state); 2026-12-20 with v55 (the version string: audit 12's reveal-once and
        // hidden-move lines are absent from this state); 2026-12-20 with v56 (the version string and the guide's
        // known-bottom sentence; the known-bottom line is absent from this state).
        Assert.assertEquals(ContextProfile.V4_FAITHFUL.sha(), "5cbb8f095a07", "v4-faithful's context_sha moved");
    }

    /** The cache order opens the state with a record that only grows: a decision's state starts with the previous
     *  decision's record, a turn's line enters it once the turn has ended and the seat was shown all of it, and an
     *  opponent's card text enters it when first seen. The rest of the state follows it. */
    @Test
    public void theCacheOrderOpensWithARecordThatOnlyGrows() {
        Game g = world(new String[] {"Thoughtseize"}, new String[] {"Entomb"});
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        g.getPhaseHandler().devModeSet(PhaseType.MAIN1, me, 1);
        SeatObservation o = observerFor(g, 0);
        o.recordReveal("saw their hand [Force of Will]");
        GameHistory.Rendered first = o.renderCacheOrdered("seat", ContextProfile.V5_CACHE, -1, null, 0);
        String record1 = o.stableText();
        Assert.assertTrue(first.text.startsWith(SeatObservation.RECORD_HEAD), first.text);
        Assert.assertTrue(record1.contains("\n  opponent's card, Griselbrand: "), record1);
        Assert.assertFalse(record1.contains("[E1]"), "the reveal is shown at this decision, recorded at the next:\n" + record1);
        Assert.assertTrue(first.text.startsWith(record1 + SeatObservation.STATE_MARK + "COMBAT: ") && first.text.contains("\n== Turn 1 "), first.text);
        Assert.assertEquals(o.renderedState(), first.text, "the archive lines go after the whole state");

        g.getPhaseHandler().devModeSet(PhaseType.MAIN1, rival, 2);
        o.recordNotice("Rival chose red");
        card("Orcish Bowmasters", rival, ZoneType.Battlefield);
        GameHistory.Rendered second = o.renderCacheOrdered("seat", ContextProfile.V5_CACHE, first.watermark, null, 0);
        String record2 = o.stableText();
        Assert.assertTrue(second.text.startsWith(record1), "the first record is not a prefix of the next state:\n" + second.text);
        Assert.assertTrue(second.text.startsWith(record2 + SeatObservation.STATE_MARK + "COMBAT: ") && second.text.contains("\n== Turn 2 "), second.text);
        String added = record2.substring(record1.length());
        Assert.assertEquals(added, "  - [E1] [private reveal to you] saw their hand [Force of Will]\n"
                + "  opponent's card, Orcish Bowmasters: " + added.substring(added.indexOf("Bowmasters: ") + 12), added);
        Assert.assertTrue(second.text.contains("SINCE YOUR LAST DECISION (Forge game log, oldest->newest):\n  - [E2] [notice to you] Rival chose red\n"),
                second.text);
        Assert.assertEquals(second.watermark, 2);
    }

    /** Each reveal is printed once, in the history (every REVEALS TO YOU line was also a history line), and the
     *  cache-ordered state holds every fact the v4-faithful one does: the reveal, the opponent's card texts and
     *  every line of the state after them. */
    @Test
    public void theCacheOrderPrintsEachRevealOnceAndDropsNothingElse() {
        String legacy = pinnedState().render("seat", ContextProfile.V4_FAITHFUL,
                GameHistory.renderEvents(pinnedState().events(), ContextProfile.V4_FAITHFUL, -1).text, "hold up mana", 1);
        String cached = pinnedState().renderCacheOrdered("seat", ContextProfile.V5_CACHE, -1, "hold up mana", 1).text;
        Assert.assertTrue(legacy.contains("\nREVEALS TO YOU ("), legacy);
        Assert.assertFalse(cached.contains("REVEALS TO YOU"), cached);
        Assert.assertEquals(cached.split("saw their hand \\[Force of Will\\]", -1).length - 1, 1, cached);
        Assert.assertFalse(cached.contains("OPPONENT CARDS YOU HAVE SEEN"), cached);
        for (String line : legacy.split("\n")) {
            if (line.startsWith("REVEALS TO YOU") || line.startsWith("  - [E1] T") || line.startsWith("OPPONENT CARDS YOU HAVE SEEN"))
                continue;
            // An opponent's card line "  Name: text" is "  opponent's card, Name: text" in the record.
            String fact = line.startsWith("  ") ? line.substring(2) : line;
            Assert.assertTrue(cached.contains(fact), "the cache order lost: " + line + "\n" + cached);
        }
    }

    /** Audit 12, change 2: the cache order prints the state's parts from the most stable to the least, so a land
     *  played (the seat's player line, hand, lands and mana change) keeps more of the state in the shared prefix of
     *  two consecutive requests, and the reorder loses no line: the state's lines are the same multiset. */
    @Test
    public void theCacheOrderPutsTheStablePartsFirst() {
        Game g = world(new String[] {"Thoughtseize"}, new String[] {"Entomb"});
        Player me = g.getPlayers().get(0);
        g.getPhaseHandler().devModeSet(PhaseType.MAIN1, me, 3);
        Card island = card("Island", me, ZoneType.Hand);
        SeatObservation o = observerFor(g, 0);
        o.recordReveal("saw their hand [Force of Will]");
        GameHistory.Rendered first = o.renderCacheOrdered("seat", ContextProfile.V5_CACHE, -1, "hold up mana", 2);
        GameHistory.Rendered same = o.renderCacheOrdered("seat", ContextProfile.V5_CACHE, first.watermark, "hold up mana", 2);
        // The state opens with a fixed mark, so a reader of the logs finds where the record ends (prefix_stability.py):
        // COMBAT, the plan and STACK come before the header since cache-v3.
        String mark = "THE GAME NOW:\n";
        Assert.assertTrue(same.text.startsWith(o.stableText() + mark), same.text);
        String before = same.text.substring(o.stableText().length() + mark.length());
        g.getAction().moveToPlay(island, null, null);
        me.setLandsPlayedThisTurn(1);
        GameHistory.Rendered after = o.renderCacheOrdered("seat", ContextProfile.V5_CACHE, same.watermark, "hold up mana", 2);
        Assert.assertTrue(after.text.startsWith(o.stableText() + mark), after.text);
        String now = after.text.substring(o.stableText().length() + mark.length());
        int common = 0;
        while (common < Math.min(before.length(), now.length()) && before.charAt(common) == now.charAt(common)) common++;
        // Before the reorder (cache-v2: the header, then the seat's own block, first) it was 92 of 1,473 characters.
        Assert.assertEquals(common, 914, "common prefix of " + before.length() + ":\n" + now);
        java.util.List<String> lines = new java.util.ArrayList<>(java.util.Arrays.asList(now.split("\n", -1)));
        java.util.Collections.sort(lines);
        // The sorted lines' digest, read from the cache-v2 order before the reorder: the same lines, another order.
        Assert.assertEquals(sha12(String.join("\n", lines)), "98c28d98eebe", now);
    }

    /** Audit 12, change 3: the archive's "Earlier reveal" line is dropped only when the same request already holds the
     *  reveal in its record (THE GAME SO FAR under v5-cache, GAME HISTORY under v4-faithful); a request whose record
     *  no longer holds it (elided in a long game) keeps the line, and so does a legacy profile's request. */
    @Test
    public void anEarlierRevealLineIsDroppedOnlyWhenTheRecordOfTheSameRequestHoldsIt() {
        String fact = "saw their hand [Force of Will]", line = "Earlier reveal [M1]: T1: " + fact;
        SeatObservation o = pinnedState();
        GameHistory.Rendered first = o.renderCacheOrdered("seat", ContextProfile.V5_CACHE, -1, null, 0);
        String v5 = o.renderCacheOrdered("seat", ContextProfile.V5_CACHE, first.watermark, null, 0).text;
        String v4 = pinnedState().render("seat", ContextProfile.V4_FAITHFUL,
                GameHistory.renderEvents(pinnedState().events(), ContextProfile.V4_FAITHFUL, -1).text, null, 0);
        for (String state : new String[] {v5, v4}) {
            ContextMemory m = new ContextMemory();
            java.util.regex.Matcher id = java.util.regex.Pattern.compile("\\[E(\\d+)\\] \\[private reveal to you\\] "
                    + java.util.regex.Pattern.quote(fact)).matcher(state);
            Assert.assertTrue(id.find(), state);
            m.reveal("T1: " + fact, Integer.parseInt(id.group(1)));   // the record's event, as the controller passes it
            m.revealsInState(true);
            if (state == v5) m.setArchiveAfter(o::renderedState);
            String request = m.beginNative(state + "\nDECISION: pass?\n");
            // The request without its archive lines: the record and the state (v5: the archive follows the state).
            String record = request.substring(0, request.indexOf("<archive>"))
                    + request.substring(request.indexOf("</archive>"));
            Assert.assertTrue(record.contains("[private reveal to you] " + fact), "the record lost the reveal:\n" + record);
            Assert.assertFalse(request.contains("Earlier reveal"), "the reveal is in this request's record:\n" + request);
        }
        ContextMemory elided = new ContextMemory();
        elided.reveal("T1: " + fact);
        elided.revealsInState(true);
        Assert.assertTrue(elided.beginNative("THE GAME SO FAR (...):\n  - [E9] x\nDECISION: pass?\n").contains(line),
                "a record that no longer holds the reveal keeps the archive line");
        ContextMemory legacy = new ContextMemory();
        legacy.reveal("T1: " + fact);
        Assert.assertTrue(legacy.beginNative(v4 + "\nDECISION: pass?\n").contains(line), "a legacy request keeps its bytes");
    }

    @Test
    public void theCacheOrdersGuideDescribesItsOrderAndItsVersionIsItsOwn() {
        String guide = SeatObservation.guide(ContextProfile.V5_CACHE);
        Assert.assertTrue(guide.startsWith("Each message starts with THE GAME SO FAR, then the state of the game now, "), guide);
        Assert.assertFalse(guide.contains("REVEALS TO YOU"), guide);
        Assert.assertFalse(guide.contains("OPPONENT CARDS YOU HAVE SEEN"), guide);
        Assert.assertTrue(guide.contains("Each event of the game log you were shown at a decision is added to it"), guide);
        Assert.assertTrue(guide.contains("then the header, YOU, SPENT THIS TURN and SINCE YOUR LAST DECISION last"), guide);
        Assert.assertFalse(guide.contains("GAME HISTORY,"), guide);
        Assert.assertEquals(SeatObservation.version(ContextProfile.V5_CACHE),
                SeatObservation.VERSION + "+" + SeatObservation.CACHE_VERSION);
    }

    // ---- hidden information that leaves a hidden zone unseen (audit 4, items 1-3) ---------------

    /** Duress-style knowledge of the rival's hand: Saw It Coming, Exalted Angel, Plains, all presented. */
    private static Game knownHandWorld() {
        return world(new String[] {"Saw It Coming", "Exalted Angel", "Plains"}, new String[] {"Entomb"});
    }

    private static int handleIn(String described) {
        Matcher m = HANDLE.matcher(described);
        Assert.assertTrue(m.find(), described);
        return Integer.parseInt(m.group(1));
    }

    /** Moves a rival's hand card as the engine's foretell does: exiled (the zone-change event fires while it is still
     *  face up), then turned face down with only its owner allowed to look. */
    private static void foretell(SeatObservation o, Card c) {
        Player owner = c.getOwner();
        Zone hand = owner.getZone(ZoneType.Hand), exile = owner.getZone(ZoneType.Exile);
        hand.remove(c);
        exile.add(c);
        o.onZoneChange(new GameEventCardChangeZone(c, hand, exile));
        c.setForetold(true);
        c.turnFaceDown(true);
        c.addMayLookFaceDownExile(owner);
    }

    /** A known card that leaves the rival's hand face down (foretold, a morph cast, a Brainstorm put-back) must not
     *  say WHICH known card left: the known list, the old handle's history and every other line read the same
     *  whichever known card it was. */
    @Test
    public void aKnownCardLeavingAHandFaceDownDoesNotSayWhichCardLeft() {
        String[] movers = {"Saw It Coming", "Exalted Angel"};
        String[] renders = new String[2], inspects = new String[2];
        for (int i = 0; i < 2; i++) {
            Game g = knownHandWorld();
            Player rival = g.getPlayers().get(1);
            SeatObservation o = observerFor(g, 0);
            int sawHandle = -1;
            Card mover = null;
            for (Card c : new ArrayList<>(rival.getCardsIn(ZoneType.Hand))) {
                String d = o.describe(c, true);   // Duress: the engine shows the seat the hand
                if (c.getName().equals("Saw It Coming")) sawHandle = handleIn(d);
                if (c.getName().equals(movers[i])) mover = c;
            }
            Assert.assertTrue(render(o, "").contains("Saw It Coming"), render(o, ""));
            foretell(o, mover);
            renders[i] = render(o, "");
            inspects[i] = o.inspect("@" + sawHandle);
        }
        Assert.assertEquals(inspects[0], inspects[1], "the old handle says which known card left the hand");
        Assert.assertFalse(inspects[0].contains("exile"), inspects[0]);
        Assert.assertEquals(renders[0], renders[1], "the state says which known card left the hand face down");
        Assert.assertTrue(renders[0].contains("Saw It Coming") && renders[0].contains("Exalted Angel"), renders[0]);
        Assert.assertTrue(renders[0].contains("left unseen"), renders[0]);
    }

    /** Moves {@code c} from its zone to {@code to} of its owner (or the stack) and fires the engine's event. */
    private static void move(SeatObservation o, Card c, ZoneType to) {
        Player owner = c.getOwner();
        Zone from = c.getZone(), dest = to == ZoneType.Stack ? owner.getGame().getStackZone() : owner.getZone(to);
        from.remove(c);
        dest.add(c);
        o.onZoneChange(new GameEventCardChangeZone(c, from, dest));
    }

    /** The whole hand was seen (Thoughtseize), then the rival drew a card the seat never saw. One card leaving face
     *  down reads the same whether it was that unknown card or a known one: the presence of the note must not say
     *  that a known card left (review of 3943690e, HIGH). */
    @Test
    public void anUnseenExitReadsTheSameWhetherOrNotTheCardWasKnown() {
        String[] renders = new String[2], previews = new String[2], inspects = new String[2];
        for (int i = 0; i < 2; i++) {
            Game g = knownHandWorld();
            Player rival = g.getPlayers().get(1);
            SeatObservation o = observerFor(g, 0);
            Card saw = null;
            int sawHandle = -1;
            for (Card c : new ArrayList<>(rival.getCardsIn(ZoneType.Hand))) {
                String d = o.describe(c, true);
                if (c.getName().equals("Saw It Coming")) { saw = c; sawHandle = handleIn(d); }
            }
            Card drawn = card("Lightning Bolt", rival, ZoneType.Library);
            move(o, drawn, ZoneType.Hand);   // an unseen draw: nothing about the known cards changes
            String plain = render(o, "");
            Assert.assertTrue(plain.contains("Saw It Coming") && !plain.contains("left unseen"), plain);
            Assert.assertEquals(o.knownInHands().get(rival.getName()).size(), 3, String.valueOf(o.knownInHands()));
            foretell(o, i == 0 ? drawn : saw);
            renders[i] = render(o, "");
            previews[i] = String.valueOf(o.knownInHands());
            inspects[i] = o.inspect("@" + sawHandle);
        }
        Assert.assertEquals(inspects[0], inspects[1], "the known card's handle says whether it left face down");
        Assert.assertEquals(renders[0], renders[1], "the state says whether the card that left face down was known");
        Assert.assertEquals(previews[0], previews[1], "the preview says whether a known card left");
        Assert.assertTrue(renders[0].contains("left unseen") && renders[0].contains("Saw It Coming"), renders[0]);
        Assert.assertEquals(previews[0], "{}");
    }

    /** The KNOWN IN HIDDEN ZONES line of {@code who}'s {@code zone}, or "" when none. */
    private static String knownLine(String r, String who, String zone) {
        for (String line : r.split("\n")) if (line.trim().startsWith(who + "'s " + zone + ":")) return line;
        return "";
    }

    /** A second whole-hand reveal (a second Duress) shows the seat the hand again: what it knows of that hand is
     *  exactly the cards shown, all plain; a card gone since the first reveal is dropped, and a card revealed, cast,
     *  bounced and revealed again is one card, not "x2" (re-review of the hidden-info branch, LOW 1). */
    @Test
    public void aSecondWholeHandRevealResetsWhatIsKnownOfThatHand() {
        Game g = knownHandWorld();
        Player rival = g.getPlayers().get(1);
        SeatObservation o = observerFor(g, 0);
        Card saw = null, plains = null;
        List<Card> hand = new ArrayList<>(rival.getCardsIn(ZoneType.Hand));
        o.noteRevealed(hand, ZoneType.Hand, rival);
        for (Card c : hand) {
            o.describe(c, true);
            if (c.getName().equals("Saw It Coming")) saw = c;
            if (c.getName().equals("Plains")) plains = c;
        }
        foretell(o, plains);   // a card leaves unseen: all three may be gone
        String before = knownLine(render(o, ""), rival.getName(), "hand");
        Assert.assertTrue(before.contains("left unseen") && before.contains("Exalted Angel"), before);
        move(o, saw, ZoneType.Stack);
        move(o, saw, ZoneType.Hand);
        saw.setGameTimestamp(g.getNextTimestamp());   // a new object in hand, as the engine makes one
        hand = new ArrayList<>(rival.getCardsIn(ZoneType.Hand));
        Assert.assertEquals(hand.size(), 2, String.valueOf(hand));
        o.noteRevealed(hand, ZoneType.Hand, rival);   // the whole hand again
        for (Card c : hand) o.describe(c, true);
        String after = knownLine(render(o, ""), rival.getName(), "hand");
        Assert.assertTrue(after.contains("Saw It Coming") && after.contains("Exalted Angel"), after);
        Assert.assertFalse(after.contains("left unseen"), "a card just seen in hand still reads may be gone: " + after);
        Assert.assertFalse(after.contains("Plains"), "a card missing from the new whole reveal is still known: " + after);
        Assert.assertFalse(after.contains(" x2"), "one card counted twice: " + after);
        // A partial reveal of a card already known by the same engine id adds no copy.
        Card angel = null;
        for (Card c : hand) if (c.getName().equals("Exalted Angel")) angel = c;
        o.noteRevealed(java.util.Collections.singletonList(angel), ZoneType.Hand, rival);
        o.describe(angel, true);
        String partial = knownLine(render(o, ""), rival.getName(), "hand");
        Assert.assertFalse(partial.contains(" x2"), "a partial re-reveal duplicated a known card: " + partial);
        Assert.assertEquals(o.knownInHands().get(rival.getName()).size(), 2, String.valueOf(o.knownInHands()));
    }

    /** A partial reveal after an unseen exit re-learns that card at the current count: it is plain, the others are
     *  still under the note. */
    @Test
    public void aPartialRevealRelearnsOnlyThatCard() {
        Game g = knownHandWorld();
        Player rival = g.getPlayers().get(1);
        SeatObservation o = observerFor(g, 0);
        Card angel = null, plains = null;
        for (Card c : new ArrayList<>(rival.getCardsIn(ZoneType.Hand))) {
            o.describe(c, true);
            if (c.getName().equals("Exalted Angel")) angel = c;
            if (c.getName().equals("Plains")) plains = c;
        }
        foretell(o, plains);
        render(o, "");
        o.noteRevealed(java.util.Collections.singletonList(angel), ZoneType.Hand, rival);
        o.describe(angel, true);
        String line = knownLine(render(o, ""), rival.getName(), "hand");
        int but = line.indexOf("; but");
        Assert.assertTrue(but > 0 && line.indexOf("Exalted Angel") < but, "the card just shown is not plain: " + line);
        Assert.assertTrue(line.indexOf("Saw It Coming") > but, line);
        Assert.assertFalse(line.contains(" x2"), line);
    }

    /** An unseen exit still queued (no read since) when a known permanent is bounced to that hand: the bounced card
     *  was learned after the exit, so it is plain (re-review of the hidden-info branch, LOW 2). */
    @Test
    public void aCardBouncedAfterAQueuedUnseenExitIsPlain() {
        Game g = knownHandWorld();
        Player rival = g.getPlayers().get(1);
        SeatObservation o = observerFor(g, 0);
        Card swamp = null;
        for (Card c : rival.getCardsIn(ZoneType.Battlefield)) if (c.getName().equals("Swamp")) swamp = c;
        render(o, "");   // the seat has seen the rival's Swamp
        Card drawn = card("Lightning Bolt", rival, ZoneType.Library);
        move(o, drawn, ZoneType.Hand);
        foretell(o, drawn);   // an unknown card leaves unseen; no read in between
        move(o, swamp, ZoneType.Hand);
        String line = knownLine(render(o, ""), rival.getName(), "hand");
        Assert.assertTrue(line.contains("Swamp"), line);
        Assert.assertFalse(line.contains("left unseen"), "a card learned after the exit reads may be gone: " + line);
    }

    /** The seat was shown the rival's top library card; the rival draws a card: the seat does NOT infer that the
     *  drawn card is the one it saw, since the rival may have reordered its top in private in between (Sensei's
     *  Divining Top, a scry) and the inference would reveal that private choice (review of cadec599, LOW). */
    @Test
    public void aRivalDrawingTheTopCardTheSeatOnceSawIsNotInferredInHand() {
        Game g = world(new String[] {"Plains"}, new String[] {"Entomb"});
        Player rival = g.getPlayers().get(1);
        SeatObservation o = observerFor(g, 0);
        Card top = rival.getCardsIn(ZoneType.Library).get(0);
        Assert.assertEquals(top.getName(), "Entomb");
        o.describe(top, true);   // "look at the top card of target player's library"
        Assert.assertTrue(knownLine(render(o, ""), rival.getName(), "library").contains("Entomb"), render(o, ""));
        move(o, top, ZoneType.Hand);
        top.setDrawnThisTurn(true);
        String r = render(o, "");
        Assert.assertFalse(knownLine(r, rival.getName(), "hand").contains("Entomb"), "the drawn card is inferred in hand: " + r);
        Assert.assertTrue(knownLine(r, rival.getName(), "library").contains("Entomb"), "the library card is dropped: " + r);
    }

    /** A known card cast face up and bounced back before the seat reads again: events apply in order, so the card is
     *  known in hand and its history reads cast, then returned (review of 3943690e, LOW 2). */
    @Test
    public void aKnownCardCastAndBouncedBeforeARereadIsKnownInHand() {
        Game g = knownHandWorld();
        Player rival = g.getPlayers().get(1);
        SeatObservation o = observerFor(g, 0);
        Card saw = null;
        int h = -1;
        for (Card c : new ArrayList<>(rival.getCardsIn(ZoneType.Hand))) {
            String d = o.describe(c, true);
            if (c.getName().equals("Saw It Coming")) { saw = c; h = handleIn(d); }
        }
        move(o, saw, ZoneType.Stack);
        move(o, saw, ZoneType.Hand);
        String trail = o.inspect("@" + h), r = render(o, "");
        int cast = trail.indexOf("hand -> stack"), back = trail.indexOf("stack -> hand");
        Assert.assertTrue(cast >= 0 && back > cast, "out of order: " + trail);
        Assert.assertTrue(o.knownInHands().get(rival.getName()).contains("Saw It Coming"), String.valueOf(o.knownInHands()));
        Assert.assertFalse(r.contains("left unseen"), r);
    }

    /** A known card that leaves publicly and comes back publicly after an unseen exit is known again, listed plainly;
     *  the cards known only from before the unseen exit stay under the note (review of 3943690e, LOW 3). */
    @Test
    public void aKnownCardReturningInPublicAfterAnUnseenExitIsListedPlainly() {
        Game g = knownHandWorld();
        Player rival = g.getPlayers().get(1);
        SeatObservation o = observerFor(g, 0);
        Card angel = null, plains = null;
        for (Card c : new ArrayList<>(rival.getCardsIn(ZoneType.Hand))) {
            o.describe(c, true);
            if (c.getName().equals("Exalted Angel")) angel = c;
            if (c.getName().equals("Plains")) plains = c;
        }
        move(o, angel, ZoneType.Battlefield);
        render(o, "");
        foretell(o, plains);
        render(o, "");
        move(o, angel, ZoneType.Hand);
        String r = render(o, "");
        String line = r.substring(r.indexOf(rival.getName() + "'s hand:"));
        line = line.substring(0, line.indexOf('\n'));
        int note = line.indexOf("left unseen");
        Assert.assertTrue(note > 0, line);
        Assert.assertTrue(line.indexOf("Exalted Angel") >= 0 && line.indexOf("Exalted Angel") < note, line);
        Assert.assertTrue(line.indexOf("Saw It Coming") > note, line);
        Assert.assertEquals(o.knownInHands().get(rival.getName()), List.of("Exalted Angel"));
    }

    /** The same for a morph cast (face down before it moves) and a put-back onto the library (hidden to hidden). A
     *  public move out (a discard) still drops the name, as {@link #seenMovesIntoHiddenZonesAreKnownThenInvalidated}
     *  pins. */
    @Test
    public void aMorphCastOrAPutBackFromAKnownHandDoesNotSayWhichCardLeft() {
        for (ZoneType to : new ZoneType[] {ZoneType.Stack, ZoneType.Library}) {
            String[] r = new String[2];
            String[] movers = {"Saw It Coming", "Exalted Angel"};
            for (int i = 0; i < 2; i++) {
                Game g = knownHandWorld();
                Player rival = g.getPlayers().get(1);
                SeatObservation o = observerFor(g, 0);
                Card mover = null;
                for (Card c : new ArrayList<>(rival.getCardsIn(ZoneType.Hand))) {
                    o.describe(c, true);
                    if (c.getName().equals(movers[i])) mover = c;
                }
                Zone hand = rival.getZone(ZoneType.Hand), dest = to == ZoneType.Stack ? g.getStackZone() : rival.getZone(to);
                if (to == ZoneType.Stack) mover.turnFaceDown(true);
                hand.remove(mover);
                dest.add(mover);
                o.onZoneChange(new GameEventCardChangeZone(mover, hand, dest));
                r[i] = render(o, "");
            }
            Assert.assertEquals(r[0], r[1], "a face-down move to " + to + " says which known card left");
            Assert.assertTrue(r[0].contains("Saw It Coming") && r[0].contains("Exalted Angel"), r[0]);
        }
    }

    /** The seat searched its library, so it knows the contents; the rival's Gonti exiles one of them face down. The
     *  library line must not drop that card's name (the seat never saw which card went). A card drawn is dropped. */
    @Test
    public void aCardLeavingTheSeatsKnownLibraryUnseenKeepsItsName() {
        String[] movers = {"Island", "Counterspell"};
        String[] r = new String[2];
        for (int i = 0; i < 2; i++) {
            Game g = world(new String[] {"Entomb"}, new String[] {"Swamp"});
            Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
            card("Island", me, ZoneType.Library);
            card("Counterspell", me, ZoneType.Library);
            SeatObservation o = observerFor(g, 0);
            o.noteOwnLibrarySearch(me.getCardsIn(ZoneType.Library));
            Card mover = null;
            for (Card c : me.getCardsIn(ZoneType.Library)) if (c.getName().equals(movers[i])) mover = c;
            Zone lib = me.getZone(ZoneType.Library), exile = me.getZone(ZoneType.Exile);
            lib.remove(mover);
            exile.add(mover);
            o.onZoneChange(new GameEventCardChangeZone(mover, lib, exile));
            mover.turnFaceDown(true);
            mover.addMayLookFaceDownExile(rival);
            r[i] = render(o, "");
        }
        Assert.assertEquals(r[0], r[1], "the library line says which card left it unseen");
        Assert.assertTrue(r[0].contains("Island") && r[0].contains("Counterspell"), r[0]);
        Assert.assertTrue(r[0].contains("1 of the cards you saw left it unseen"), r[0]);

        // A card the seat draws leaves publicly: its name goes.
        Game g = world(new String[] {"Entomb"}, new String[] {"Swamp"});
        Player me = g.getPlayers().get(0);
        Card island = card("Island", me, ZoneType.Library);
        SeatObservation o = observerFor(g, 0);
        o.noteOwnLibrarySearch(me.getCardsIn(ZoneType.Library));
        Zone lib = me.getZone(ZoneType.Library), hand = me.getZone(ZoneType.Hand);
        lib.remove(island);
        hand.add(island);
        o.onZoneChange(new GameEventCardChangeZone(island, lib, hand));
        String line = o.ownLibraryText();
        Assert.assertFalse(line.contains("Island") || line.contains("unseen"), line);
        Assert.assertTrue(line.contains("Snapcaster Mage x2"), line);
    }

    /** Telepathy ("your opponents play with their hands revealed") and the rival's Courser of Kruphix ("play with
     *  the top card of your library revealed"): the engine lets the seat look, so the state shows those cards. */
    @Test
    public void cardsTheEngineLetsTheSeatLookAtInHiddenZonesAreShown() {
        Game g = world(new String[] {"Entomb", "Reanimate"}, new String[] {"Fireblast", "Daze"});
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        card("Telepathy", me, ZoneType.Battlefield);
        card("Courser of Kruphix", rival, ZoneType.Battlefield);
        g.getAction().checkStaticAbilities();
        SeatObservation o = observerFor(g, 0);
        String r = render(o, "");
        Assert.assertTrue(r.contains("Entomb") && r.contains("Reanimate"), "Telepathy's revealed hand is not shown:\n" + r);
        String top = rival.getCardsIn(ZoneType.Library).get(0).getName();
        String second = rival.getCardsIn(ZoneType.Library).get(1).getName();
        Assert.assertTrue(r.contains(top), "the rival's revealed library top is not shown:\n" + r);
        Assert.assertFalse(r.contains(second), "a card below the revealed top is shown:\n" + r);
    }
    /** A face-up card in an opponent's hand the seat may not look at (a reference from an effect that names it) was
     *  labelled "face-down Creature - Bear 2/2": its type line and P/T are its identity (audit 4, item 7). */
    @Test
    public void aHiddenFaceUpCardIsLabelledWithoutItsTypeLine() {
        Game g = bareGame();
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card bears = card("Grizzly Bears", rival, ZoneType.Hand);
        SeatObservation o = new SeatObservation(g, me);
        for (String label : new String[] {o.shortRef(bears), o.describe(bears, false)}) {
            Assert.assertFalse(label.contains("Creature") || label.contains("Bear") || label.contains("2/2"),
                    "an unknown card shows its identity: " + label);
            Assert.assertTrue(label.contains("hidden card"), "an unknown card is a hidden card: " + label);
        }
    }

    /** A graveyard longer than the profile's cap listed its OLDEST cards and dropped the newest, the top that
     *  matters (Reanimate, flashback, delve order). The cap keeps the newest and says how many older are left out. */
    @Test
    public void aCappedGraveyardKeepsItsNewestCards() {
        Game g = bareGame();
        Player me = g.getPlayers().get(0);
        for (String n : new String[] {"Pyroclasm", "Lava Spike", "Fireball", "Shock"}) card(n, me, ZoneType.Graveyard);
        String y = observerFor(g, 0).yardList(me.getCardsIn(ZoneType.Graveyard), 2);
        Assert.assertTrue(y.contains("Fireball") && y.contains("Shock"), "the newest cards are dropped: " + y);
        Assert.assertFalse(y.contains("Pyroclasm") || y.contains("Lava Spike"), "the oldest are kept: " + y);
        Assert.assertTrue(y.startsWith("(+2 older not shown"), "the omission is not said first: " + y);
        Assert.assertTrue(y.indexOf("Fireball") < y.indexOf("Shock"), "the top is no longer last: " + y);
    }

    /** Audit 5 item 3: the seat's own sideboard is listed when a card it can see fetches from outside the game
     *  (Burning Wish, learn); not otherwise (tokens in every prompt of a sideboarded deck); an opponent's never. */
    @Test
    public void theSeatsSideboardIsListedWhenACardItSeesCanFetchFromIt() {
        Game g = bareGame();
        Player me = g.getPlayers().get(0), opp = g.getPlayers().get(1);
        for (String n : new String[] {"Pyroclasm", "Lava Spike", "Fireball"}) card(n, me, ZoneType.Sideboard);
        card("Thragtusk", opp, ZoneType.Sideboard);
        String without = render(observerFor(g, 0), "");
        Assert.assertFalse(without.contains("sideboard"), "no fetcher, no sideboard line: " + without);
        card("Burning Wish", me, ZoneType.Hand);
        String with = render(observerFor(g, 0), "");
        Assert.assertTrue(with.contains("  sideboard(3): "), "the seat's sideboard is not listed: " + with);
        for (String n : new String[] {"Pyroclasm", "Lava Spike", "Fireball"}) Assert.assertTrue(with.contains(n), with);
        Assert.assertFalse(with.contains("Thragtusk"), "the opponent's sideboard is shown: " + with);
        card("Burning Wish", opp, ZoneType.Hand);
        Assert.assertFalse(render(observerFor(g, 1), "").contains("Pyroclasm"), "the seat's sideboard shown to its opponent");
    }

    /** Audit 5 item 4 (a pin: green before any change). The history's bare-name log lines ("X triggered/activated
     *  Y", "Y fizzles") come from a stack entry; a trigger that goes on the stack while its source stays in a hidden
     *  zone would name a card nobody was shown. No card script has one: every trigger living in a hand or library
     *  (Summitfest Closing Ceremony's covercast) is Static$ True, which resolves without a stack entry and so without
     *  a log line; Miracle's keyword trigger is static too and reveals the card before its stack trigger. An ability
     *  activated from a hand is public on the stack (cycling, channel, ninjutsu, Tetzimoc's printed reveal). */
    @Test
    public void noCardScriptHasAStackTriggerThatLivesInAHiddenZone() {
        java.util.List<String> bad = new java.util.ArrayList<>();
        int scanned = 0;
        for (forge.item.PaperCard pc : FModel.getMagicDb().getCommonCards().getUniqueCards())
            for (forge.card.ICardFace f : pc.getRules().getAllFaces()) {
                if (f == null) continue;
                for (String t : f.getTriggers()) {
                    java.util.regex.Matcher m = java.util.regex.Pattern.compile("TriggerZones\\$ ([A-Za-z,]+)").matcher(t);
                    if (!m.find()) continue;
                    scanned++;
                    boolean hidden = false;
                    for (String z : m.group(1).split(",")) hidden |= z.equals("Hand") || z.equals("Library") || z.equals("Sideboard");
                    if (hidden && !t.contains("Static$ True")) bad.add(f.getName());
                }
            }
        Assert.assertTrue(scanned > 100, "the scan read no triggers: " + scanned);
        Assert.assertTrue(bad.isEmpty(), "a stack trigger from a hidden zone would be logged by name: " + bad);
    }

    /** Audit 5 item 5: a reveal list holding a card the game no longer finds falls back to the view's own name; a
     *  face-down card's view must not carry its real name to a player who may not look at it. */
    @Test
    public void aFaceDownCardsViewNameIsNotItsRealName() {
        Game g = bareGame();
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card morph = card("Grizzly Bears", rival, ZoneType.Battlefield);
        Assert.assertTrue(morph.turnFaceDown(true));
        forge.game.card.CardView cv = morph.getView();
        String inPlay = PlayerControllerLLM.revealedName(cv, me.getView());
        g.getAction().exile(morph, null, null);
        rival.getZone(ZoneType.Exile).remove(morph);   // gone from the game: findByView finds nothing
        String gone = PlayerControllerLLM.revealedName(cv, me.getView());
        System.out.println("[REVEAL-NAME] raw=" + cv.getName() + " inPlay=" + inPlay + " gone=" + gone);
        Assert.assertFalse(inPlay.contains("Grizzly"), inPlay);
        Assert.assertFalse(gone.contains("Grizzly"), gone);
        Assert.assertEquals(gone, "a face-down card", "a face-down card read as an empty item");
        Assert.assertEquals(PlayerControllerLLM.revealedName(card("Island", me, ZoneType.Hand).getView(), me.getView()), "Island");
    }

    /** Audit 6, item 1: the seat was never told what it drew; the hand was re-listed and the new card just had the
     *  next handle. A player always knows which cards it drew, and which came back to its hand. An opponent's
     *  observation gets no such mark (its draws stay a count). */
    @Test
    public void theSeatIsToldWhatItDrewAndWhatCameToItsHand() {
        Game g = bareGame();
        Player me = g.getPlayers().get(0);
        g.getPhaseHandler().devModeSet(PhaseType.MAIN1, me);
        card("Island", me, ZoneType.Hand);
        card("Counterspell", me, ZoneType.Library);
        card("Brainstorm", me, ZoneType.Library);
        Card bear = card("Grizzly Bears", me, ZoneType.Battlefield);
        SeatObservation o = observerFor(g, 0), theirs = observerFor(g, 1);
        render(o, ""); render(theirs, "");
        me.drawCards(2);
        g.getAction().moveToHand(bear, null);
        String r = render(o, "");
        String hand = r.substring(r.indexOf("hand("), r.indexOf('\n', r.indexOf("hand(")));
        Assert.assertTrue(hand.matches(".*Counterspell[^,]*drawn.*") && hand.matches(".*Brainstorm[^,]*drawn.*"),
                "the seat is not told which cards it drew: " + hand);
        Assert.assertFalse(hand.matches(".*Island[^,]*drawn.*"), "a card it already held is marked drawn: " + hand);
        Assert.assertTrue(hand.matches(".*Grizzly Bears[^,]*from the battlefield.*"),
                "the card returned to its hand is not marked: " + hand);
        String t = render(theirs, "");
        Assert.assertFalse(t.contains("drawn") || t.contains("from the battlefield"), "an opponent saw the mark:\n" + t);
    }

    /** Audit 6, item 2: a permanent holding cards "until it leaves the battlefield" (Banishing Light, Oblivion Ring,
     *  Fiend Hunter) did not say what it holds, and the exiled card did not say what holds it. Face-up exile is
     *  public; a face-down exiled card stays anonymous. */
    @Test
    public void aPermanentNamesTheCardsExiledWithIt() {
        Game g = bareGame();
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        g.getPhaseHandler().devModeSet(PhaseType.MAIN1, me);
        Card light = card("Banishing Light", rival, ZoneType.Battlefield);
        Card bears = card("Grizzly Bears", me, ZoneType.Exile);
        Card hidden = card("Lightning Bolt", me, ZoneType.Exile);
        hidden.turnFaceDown(true);
        for (Card c : new Card[] {bears, hidden}) { light.addExiledCard(c); c.setExiledWith(light); }
        String r = render(observerFor(g, 1), "");
        String lightLine = r.substring(r.lastIndexOf('\n', r.indexOf("Banishing Light")), r.indexOf('\n', r.indexOf("Banishing Light")));
        Assert.assertTrue(lightLine.contains("Grizzly Bears"), "the Light does not name what it exiled: " + lightLine);
        Assert.assertFalse(lightLine.contains("Lightning Bolt"), "a face-down exiled card was named: " + lightLine);
        Assert.assertTrue(lightLine.contains("a face-down card"), "the face-down one is not counted: " + lightLine);
        String mine = render(observerFor(g, 0), "");
        String ex = mine.substring(mine.indexOf("exile("), mine.indexOf('\n', mine.indexOf("exile(")));
        Assert.assertTrue(ex.matches(".*Grizzly Bears[^,]*Banishing Light.*"), "the exiled card does not say what holds it: " + ex);
    }

    // ---- audit 6, items 4-13: public state the seat was not shown ---------------------------------------------

    static String lineWith(String r, String needle) {
        for (String l : r.split("\n")) if (l.contains(needle)) return l;
        return "";
    }

    /** Audit 6, item 4: a delayed trigger (Pact of Negation's upkeep payment) was rendered nowhere. It is public when
     *  the card that made it can be identified; one made by a card the seat cannot identify stays unshown. */
    @Test
    public void aDelayedTriggerIsShownAsPending() {
        Game g = bareGame();
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card pact = card("Pact of Negation", me, ZoneType.Graveyard);
        forge.game.spellability.SpellAbility sub = pact.getFirstSpellAbility().getSubAbility();
        sub.setActivatingPlayer(me);
        forge.game.ability.AbilityUtils.resolve(sub);
        Card hidden = card("Pact of Negation", rival, ZoneType.Hand);
        forge.game.spellability.SpellAbility hsub = hidden.getFirstSpellAbility().getSubAbility();
        hsub.setActivatingPlayer(rival);
        forge.game.ability.AbilityUtils.resolve(hsub);
        String r = render(observerFor(g, 0), "");
        String line = lineWith(r, "PENDING");
        Assert.assertTrue(line.contains("Pact of Negation @") && line.contains("yours")
                && line.contains("At the beginning of your next upkeep, pay {3}{U}{U}"), "no pending line:\n" + r);
        Assert.assertEquals(line.split("Pact of Negation").length, 2, "the hidden Pact's trigger was shown: " + line);
        String t = render(observerFor(g, 1), "");
        Assert.assertTrue(lineWith(t, "PENDING").contains("Pact of Negation @") && lineWith(t, "PENDING").contains("Viewer's"),
                "the opponent does not see the public trigger:\n" + t);
        Assert.assertTrue(lineWith(t, "PENDING").split("Pact of Negation").length == 3, "their own Pact: " + lineWith(t, "PENDING"));
        Assert.assertFalse(render(observerFor(bareGame(), 0), "").contains("PENDING"), "an empty state gained a line");

        // The engine writes a card in such text as "Name (id)" (Blitz: "Sacrifice Caldaia Strongarm (54) at the
        // beginning of the next end step."): the seat reads the card's handle, never the engine id.
        Card strong = card("Caldaia Strongarm", me, ZoneType.Battlefield);
        g.getTriggerHandler().registerDelayedTrigger(forge.game.trigger.TriggerHandler.parseTrigger(
                "Mode$ Phase | Phase$ End of Turn | TriggerDescription$ Sacrifice " + strong
                        + " at the beginning of the next end step.", strong, false));
        String withId = lineWith(render(observerFor(g, 0), ""), "PENDING");
        Assert.assertFalse(withId.matches("(?s).*\\(\\d+\\).*"), "an engine id in the pending line: " + withId);
        Assert.assertTrue(withId.matches("(?s).*Sacrifice Caldaia Strongarm @\\d+ at the beginning.*"), "no handle: " + withId);
    }

    /** Audit 6, item 5: an emblem and a command-zone effect (Silence) had no text anywhere in the state or inspect. */
    @Test
    public void anEmblemAndAnEffectSayWhatTheyDo() {
        Game g = bareGame();
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card elspeth = card("Elspeth, Knight-Errant", rival, ZoneType.Battlefield);
        forge.game.spellability.SpellAbility ult = null;
        for (forge.game.spellability.SpellAbility sa : elspeth.getSpellAbilities())
            if (sa.getApi() == forge.game.ability.ApiType.Effect) ult = sa;
        Assert.assertNotNull(ult, "no emblem ability");
        ult.setActivatingPlayer(rival);
        forge.game.ability.AbilityUtils.resolve(ult);
        Card silence = card("Silence", me, ZoneType.Graveyard);
        forge.game.spellability.SpellAbility sil = silence.getFirstSpellAbility();
        sil.setActivatingPlayer(me);
        forge.game.ability.AbilityUtils.resolve(sil);
        SeatObservation o = observerFor(g, 0);
        String r = render(o, "");
        String theirs = r.substring(r.indexOf("OPP ["));
        Assert.assertTrue(lineWith(theirs, "command:").contains("Artifacts, creatures, enchantments, and lands you control are indestructible"),
                "the emblem has no text:\n" + r);
        Assert.assertTrue(lineWith(r, "command:").contains("Your opponents can't cast spells"), "Silence's effect has no text:\n" + r);
        String cmd = lineWith(theirs, "command:");
        String insp = o.inspect("@" + handle(cmd));
        Assert.assertTrue(insp.contains("are indestructible"), "inspect prints no text for the emblem:\n" + insp);

        // Circle of Protection: Red's effect: the engine prefixes a replacement's text with its host, "Circle of
        // Protection: Red (1)'s Effect (11) - The next time ...": the seat reads the effect's plain name.
        Card cop = card("Circle of Protection: Red", me, ZoneType.Battlefield);
        Card goblin = card("Raging Goblin", rival, ZoneType.Battlefield);
        cop.setChosenCards(java.util.List.of(goblin));
        forge.game.spellability.SpellAbility eff = null;
        for (forge.game.spellability.SpellAbility sa : cop.getSpellAbilities())
            if (sa.getApi() == forge.game.ability.ApiType.ChooseSource) eff = sa.getSubAbility();
        Assert.assertNotNull(eff, "no effect ability");
        eff.setActivatingPlayer(me);
        forge.game.ability.AbilityUtils.resolve(eff);
        SeatObservation o2 = observerFor(g, 0);
        String mine = render(o2, "");
        mine = mine.substring(0, mine.indexOf("OPP ["));
        String copLine = lineWith(mine, "command:");
        Assert.assertTrue(copLine.contains("The next time the chosen red source deals damage to you"), "no CoP text: " + copLine);
        Assert.assertFalse(copLine.matches("(?s).*\\(\\d+\\).*"), "an engine id in the command line: " + copLine);
        String cinsp = o2.inspect("@" + handle(copLine.substring(copLine.indexOf("Circle of Protection"))));
        Assert.assertFalse(cinsp.matches("(?s).*\\(\\d+\\).*"), "an engine id in inspect: " + cinsp);
    }

    /** Audit 6, item 9: mana that may be spent only on some things showed as plain mana in the pool. */
    @Test
    public void restrictedManaInThePoolSaysWhatItIsFor() {
        Game g = bareGame();
        Player me = g.getPlayers().get(0);
        Card hawker = card("Omen Hawker", me, ZoneType.Battlefield);
        Card island = card("Island", me, ZoneType.Battlefield);
        forge.game.spellability.AbilityManaPart part = hawker.getManaAbilities().get(0).getManaPart();
        forge.game.spellability.AbilityManaPart plain = island.getManaAbilities().get(0).getManaPart();
        me.getManaPool().addMana(new forge.game.mana.Mana(forge.card.MagicColor.COLORLESS, hawker, part, me),
                new forge.game.mana.Mana(forge.card.MagicColor.BLUE, hawker, part, me),
                new forge.game.mana.Mana(forge.card.MagicColor.BLUE, island, plain, me));
        String line = lineWith(render(observerFor(g, 0), ""), "YOU [");
        Assert.assertTrue(line.contains("mana pool {U:2 C:1}"), line);
        Assert.assertTrue(line.contains("Omen Hawker") && line.contains("Spend this mana only to activate abilities")
                && line.contains("{U}{C}"), "the restriction is dropped: " + line);
    }

    /** Audit 6, item 6: an ability another card grants (Cryptolith Rite's mana ability) was shown nowhere. */
    @Test
    public void aGrantedAbilityIsShown() {
        Game g = bareGame();
        Player me = g.getPlayers().get(0);
        card("Cryptolith Rite", me, ZoneType.Battlefield);
        Card bears = card("Grizzly Bears", me, ZoneType.Battlefield);
        g.getAction().checkStaticAbilities();
        SeatObservation o = observerFor(g, 0);
        String board = lineWith(render(o, ""), "  board:");
        String b = board.substring(board.indexOf("Grizzly Bears"));
        Assert.assertTrue(b.substring(0, b.indexOf('@')).contains("[granted: {T}: Add one mana of any color.]"),
                "the board line does not show the granted ability: " + board);
        String insp = o.inspect("@" + handle(o.describe(bears, false)));
        Assert.assertTrue(insp.contains("granted: {T}: Add one mana of any color."), insp);
        Assert.assertFalse(board.substring(0, board.indexOf("Grizzly")).contains("granted"), "the Rite itself: " + board);
    }

    /** Audit 6, item 7: a permanent controlled by a player who does not own it did not say so on the board line. */
    @Test
    public void aStolenPermanentNamesItsOwner() {
        Game g = bareGame();
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card bears = Card.fromPaperCard(FModel.getMagicDb().getCommonCards().getCard("Grizzly Bears"), rival);
        bears.setGameTimestamp(g.getNextTimestamp());
        bears.setController(me, g.getNextTimestamp());
        me.getZone(ZoneType.Battlefield).add(bears);
        card("Llanowar Elves", me, ZoneType.Battlefield);
        String r = render(observerFor(g, 0), "");
        String board = lineWith(r, "  board:");
        Assert.assertTrue(board.contains("[owned by Rival]"), "no owner on the board line: " + board);
        Assert.assertEquals(board.split("owned by").length, 2, board);
        Assert.assertTrue(lineWith(render(observerFor(g, 1), ""), "  board:").contains("[owned by you]")
                || render(observerFor(g, 1), "").contains("[owned by you]"), render(observerFor(g, 1), ""));
    }

    /** Audit 6, item 8: monstrous, renowned and goaded were not on the board line. */
    @Test
    public void theBoardLineShowsMonstrousRenownedAndGoaded() {
        Game g = bareGame();
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card bears = card("Grizzly Bears", rival, ZoneType.Battlefield);
        bears.setMonstrous(true);
        bears.setRenowned(true);
        bears.addGoad(g.getNextTimestamp(), me);
        String r = render(observerFor(g, 0), "");
        String board = lineWith(r.substring(r.indexOf("OPP [")), "  board:");
        Assert.assertTrue(board.contains("[monstrous]") && board.contains("[renowned]") && board.contains("[goaded by you]"),
                "status marks missing: " + board);
        Assert.assertTrue(render(observerFor(g, 1), "").contains("[goaded by Viewer]"), render(observerFor(g, 1), ""));
    }

    /** Audit 6, item 10: a maximum hand size other than seven (Reliquary Tower) was not shown. */
    @Test
    public void aMaximumHandSizeOtherThanSevenIsShown() {
        Game g = bareGame();
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        String before = render(observerFor(g, 0), "");
        Assert.assertFalse(before.contains("hand size"), before);
        me.setUnlimitedHandSize(true);
        rival.setMaxHandSize(5);
        String r = render(observerFor(g, 0), "");
        Assert.assertTrue(lineWith(r, "YOU [").contains("| no maximum hand size"), lineWith(r, "YOU ["));
        Assert.assertTrue(lineWith(r, "OPP [").contains("| maximum hand size 5"), lineWith(r, "OPP ["));
    }

    /** Audit 6, item 13: the graveyard's order was unlabelled; the engine keeps it oldest first (its top is last). */
    @Test
    public void theGraveyardSaysWhichEndIsTheTop() {
        Game g = bareGame();
        Player me = g.getPlayers().get(0);
        card("Ponder", me, ZoneType.Graveyard);
        String one = render(observerFor(g, 0), "");
        Assert.assertTrue(one.contains("  graveyard(1): Ponder"), one);
        Card bs = card("Brainstorm", me, ZoneType.Graveyard);
        g.getAction().moveToGraveyard(card("Opt", me, ZoneType.Hand), null);
        String line = lineWith(render(observerFor(g, 0), ""), "  graveyard(3");
        Assert.assertTrue(line.startsWith("  graveyard(3, oldest first; the top is last): Ponder"), line);
        Assert.assertTrue(line.indexOf("Brainstorm") < line.indexOf("Opt"), line);
    }
}
