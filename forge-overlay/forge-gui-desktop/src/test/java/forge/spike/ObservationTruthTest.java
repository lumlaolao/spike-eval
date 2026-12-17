package forge.spike;

import static forge.spike.LineFindingProbeTest.bareGame;
import static forge.spike.LineFindingProbeTest.card;

import org.testng.Assert;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import forge.ai.LobbyPlayerAi;
import forge.game.Game;
import forge.game.card.Card;
import forge.game.card.CardCollection;
import forge.game.phase.PhaseType;
import forge.game.player.Player;
import forge.game.zone.ZoneType;

/** The faithful state is smaller and says what each part is (critique batch 4). */
public class ObservationTruthTest {

    @BeforeClass
    public void init() { new LineFindingProbeTest().initializeModel(); }

    @BeforeMethod
    public void faithful() { LlmSpikeGui.PlayerControllerLLM.TEST_PROFILE_OVERRIDE = LlmSpikeGui.ContextProfile.V4_FAITHFUL; }

    @AfterMethod(alwaysRun = true)
    public void legacy() { LlmSpikeGui.PlayerControllerLLM.TEST_PROFILE_OVERRIDE = null; }

    private static LlmSpikeGui.PlayerControllerLLM seat(Game g) {
        Player me = g.getPlayers().get(0);
        LineFindingProbeTest.Recorder model = new LineFindingProbeTest.Recorder("CHOICE: 1");
        LlmSpikeGui.PlayerControllerLLM ctrl = new LlmSpikeGui.PlayerControllerLLM(g, me,
                new LobbyPlayerAi("Seat", null), "Seat", "", model, model, "llm");
        me.dangerouslySetController(ctrl);
        return ctrl;
    }

    /** O1: a search of the seat's own library printed every card of it into the history and REVEALS TO YOU, re-sent
     *  with every later decision (two thirds of a turn-25 prompt). It is one line, and the library a current line. */
    @Test
    public void aLibrarySearchIsOneLineAndTheLibraryOneCurrentLine() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        CardCollection lib = new CardCollection();
        for (int i = 0; i < 6; i++) lib.add(card("Plains", me, ZoneType.Library));
        for (int i = 0; i < 4; i++) lib.add(card("Lightning Bolt", me, ZoneType.Library));
        LlmSpikeGui.PlayerControllerLLM ctrl = seat(g);
        String before = ctrl.snapshot();
        Assert.assertFalse(before.contains("  library ("), "no library line before a search: " + before);
        ctrl.reveal(lib, ZoneType.Library, me, "Looking at cards", false);
        String after = ctrl.snapshot();
        Assert.assertTrue(after.contains("you looked through your library (10 cards"), after);
        Assert.assertTrue(after.contains("Lightning Bolt x4, Plains x6"), after);
        Assert.assertFalse(after.contains("revealed from your Library"), after);
        Assert.assertTrue(after.length() - before.length() < 600, "a search adds a line, not the library: " + (after.length() - before.length()));
    }

    /** pr-review of the landing: any reveal of 8 or more cards of the seat's own library (cascade, Charbelcher,
     *  DigUntil) was taken for a search, and the library line then listed the whole library, cards never revealed
     *  included, at every later decision. A partial reveal names its cards and nothing else; a search shows only what
     *  the seat saw, not a card that entered the library after it. */
    @Test
    public void aPartialRevealOfTheLibraryDoesNotShowTheRest() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        CardCollection top = new CardCollection();
        for (int i = 0; i < 8; i++) top.add(card("Plains", me, ZoneType.Library));
        for (int i = 0; i < 4; i++) card("Lightning Bolt", me, ZoneType.Library);
        LlmSpikeGui.PlayerControllerLLM ctrl = seat(g);
        ctrl.reveal(top, ZoneType.Library, me, "Revealed", false);
        String after = ctrl.snapshot();
        Assert.assertFalse(after.contains("  library ("), "a partial reveal is not a search: " + after);
        Assert.assertFalse(after.contains("Lightning Bolt"), "the cards not revealed stay hidden: " + after);
        Assert.assertTrue(after.contains("Plains"), "the revealed cards are named: " + after);

        // A search of the whole library, then a card the seat never saw enters it: not on the library line.
        CardCollection all = new CardCollection(me.getCardsIn(ZoneType.Library));
        ctrl.reveal(all, ZoneType.Library, me, "Looking at cards", false);
        card("Griselbrand", me, ZoneType.Library);
        String searched = ctrl.snapshot();
        Assert.assertTrue(searched.contains("  library (12 of 13 cards"), searched);
        Assert.assertTrue(searched.contains("Lightning Bolt x4, Plains x8"), searched);
        Assert.assertFalse(searched.contains("Griselbrand"), "a card added after the search was never seen: " + searched);
    }

    /** pr-review of the landing: once every card the seat saw in a search has left its library, the library line was
     *  a header with nothing under it ("library (0 of 1 cards, ...): "). Nothing known, no line. */
    @Test
    public void aSearchWhoseCardsHaveAllLeftTheLibraryShowsNoLibraryLine() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        CardCollection lib = new CardCollection();
        for (int i = 0; i < 8; i++) lib.add(card("Plains", me, ZoneType.Library));
        LlmSpikeGui.PlayerControllerLLM ctrl = seat(g);
        ctrl.reveal(lib, ZoneType.Library, me, "Looking at cards", false);
        Assert.assertTrue(ctrl.snapshot().contains("  library (8 cards"), ctrl.snapshot());
        for (Card c : lib) g.getAction().moveToHand(c, null);
        card("Griselbrand", me, ZoneType.Library);
        String after = ctrl.snapshot();
        Assert.assertFalse(after.contains("  library ("), "nothing in the library is known: " + after);
    }

    /** O6, O7: keywords were a fixed list (no landwalk, toxic, changeling, nothing granted) and showed flash on a
     *  permanent; O15: a pumped creature read as its pumped size alone. */
    @Test
    public void aPermanentShowsItsEngineKeywordsAndItsBasePowerWhenChanged() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card bow = card("Orcish Bowmasters", me, ZoneType.Battlefield);
        Card bears = card("Grizzly Bears", me, ZoneType.Battlefield);
        bears.addCounterInternal(forge.game.card.CounterEnumType.P1P1, 1, me, false, null, null);
        LlmSpikeGui.PlayerControllerLLM ctrl = seat(g);
        String s = ctrl.snapshot();
        String bowLine = s.substring(s.indexOf("Orcish Bowmasters"));
        bowLine = bowLine.substring(0, bowLine.indexOf('\n'));
        Assert.assertFalse(bowLine.contains("flash"), "flash is a casting keyword: " + bowLine);
        Assert.assertTrue(s.contains("Grizzly Bears 3/3 (base 2/2)"), s);
        Assert.assertNotNull(bow);
    }

    /** pr-review of the landing: keywords were the script's text ("enchant creature.youctrl creature you control",
     *  "equip 3 creature.youctrl+legendary legendary creature", "equip 2" without its braces). They are the engine's
     *  words. */
    @Test
    public void aKeywordIsShownInTheEnginesWords() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        card("Brilliant Wings", me, ZoneType.Battlefield);
        card("Blackblade Reforged", me, ZoneType.Battlefield);
        card("Bonesplitter", me, ZoneType.Battlefield);
        card("Niv-Mizzet, Supreme", me, ZoneType.Battlefield);
        String s = seat(g).snapshot();
        Assert.assertTrue(s.contains("[enchant creature you control]"), s);
        Assert.assertTrue(s.contains("[equip {3} (legendary creature), equip {7}]"), s);
        Assert.assertTrue(s.contains("[equip {1}]"), s);
        Assert.assertTrue(s.contains("hexproof from monocolored"), s);
        Assert.assertFalse(s.contains("youctrl") || s.contains("card.monocolor"), s);
    }

    /** O13: SPENT THIS TURN printed on the opponent's turn, where "attackers declared none" read as a choice made. */
    @Test
    public void spentThisTurnIsOnTheSeatsOwnTurnOnly() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        LlmSpikeGui.PlayerControllerLLM ctrl = seat(g);
        String mine = ctrl.snapshot();
        Assert.assertTrue(mine.contains("SPENT THIS TURN") && mine.contains("no attack declared yet"), mine);
        g.getPhaseHandler().devModeSet(PhaseType.MAIN1, rival, 2);
        Assert.assertFalse(ctrl.snapshot().contains("SPENT THIS TURN"));
        Assert.assertNotNull(me);
    }

    /** O8: the block of Forge AI's estimators was headed "FACTS". */
    @Test
    public void forgeAisArithmeticIsCalledAnEstimate() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        card("Grizzly Bears", me, ZoneType.Battlefield);
        String s = seat(g).snapshot();
        Assert.assertTrue(s.contains("ESTIMATES (Forge AI's arithmetic, not certain):"), s);
        Assert.assertFalse(s.contains("FACTS ("), s);
    }
}
