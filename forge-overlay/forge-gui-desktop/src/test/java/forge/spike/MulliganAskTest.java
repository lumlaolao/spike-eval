package forge.spike;

import static forge.spike.LineFindingProbeTest.bareGame;
import static forge.spike.LineFindingProbeTest.card;

import java.util.ArrayList;
import java.util.List;

import org.testng.Assert;
import org.testng.annotations.AfterClass;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import forge.ai.LobbyPlayerAi;
import forge.game.Game;
import forge.game.mulligan.LondonMulligan;
import forge.game.phase.PhaseType;
import forge.game.player.Player;
import forge.game.zone.ZoneType;

/**
 * The faithful mulligan ask states the engine's rule (critique P1, P2; the owner's Jev runs, 2026-12-03: a seat
 * mulliganed to an empty hand while the ask said "you cannot go below 5"). The engine runs the London mulligan: a
 * mulligan shuffles the hand away, deals 7, and puts one more card on the bottom each time; there is no floor.
 */
public class MulliganAskTest {

    @BeforeClass
    public void quickRetries() { QuickRetries.on(); }

    @AfterClass(alwaysRun = true)
    public void realRetries() { QuickRetries.off(); }

    @BeforeClass
    public void init() { new LineFindingProbeTest().initializeModel(); }

    private final List<String> asked = new ArrayList<>();

    @BeforeMethod
    public void faithful() {
        PlayerControllerLLM.TEST_PROFILE_OVERRIDE = ContextProfile.V4_FAITHFUL;
        asked.clear();
        PlayerControllerLLM.TEST_ASK_TAP = asked::add;
    }

    @AfterMethod(alwaysRun = true)
    public void legacy() {
        PlayerControllerLLM.TEST_PROFILE_OVERRIDE = null;
        PlayerControllerLLM.TEST_ASK_TAP = null;
        AskContract.check("MulliganAskTest", asked);
    }

    private static String decision(String prompt) { return prompt.substring(prompt.lastIndexOf("DECISION:")); }

    @Test
    public void theMulliganStatesTheLondonRuleAndNoFloor() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        card("Ajani, Nacatl Pariah", me, ZoneType.Hand);
        for (int i = 0; i < 6; i++) card("Plains", me, ZoneType.Hand);
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("MULLIGAN");
        PlayerControllerLLM ctrl = new PlayerControllerLLM(g, me,
                new LobbyPlayerAi("Seat", null), "Seat", "", model, model, "llm");
        me.dangerouslySetController(ctrl);
        Assert.assertFalse(ctrl.mulliganKeepHand(me, 0), "the answer is taken");
        String first = decision(model.prompts.get(0));
        Assert.assertFalse(first.contains("below 5"), first);
        Assert.assertTrue(first.contains("you draw 7 new cards, and you put 1 of them of your choice on the bottom"), first);
        ctrl.mulliganKeepHand(me, 1);
        Assert.assertTrue(decision(model.prompts.get(model.prompts.size() - 1)).contains("you put 2 of them"),
                "one more card each mulligan");
    }

    /** The engine's own London mulligan (LondonMulligan.mulliganDraw): after one mulligan it deals 7 and asks for
     *  the bottom card AT ONCE, before the keep ask comes again; so the second keep ask holds 6 cards, and "If you
     *  keep, you play this hand" is true there (134819de had it 7 cards with one still to bottom, which was false). */
    @Test
    public void theRealLondonFlowBottomsBeforeTheSecondKeepAskWhichShowsTheHandPlayed() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        for (int i = 0; i < 4; i++) card("Plains", me, ZoneType.Hand);
        for (int i = 0; i < 3; i++) card("Ajani, Nacatl Pariah", me, ZoneType.Hand);
        for (int i = 0; i < 20; i++) card(i % 2 == 0 ? "Plains" : "Savannah Lions", me, ZoneType.Library);
        int[] keepAsks = {0};
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("KEEP")
                .on("BOTTOM of your library", p -> "PICKS: 1")
                .on("MULLIGAN:", p -> keepAsks[0]++ == 0 ? "MULLIGAN" : "KEEP");
        PlayerControllerLLM ctrl = new PlayerControllerLLM(g, me,
                new LobbyPlayerAi("Seat", null), "Seat", "", model, model, "llm");
        me.dangerouslySetController(ctrl);
        // MulliganService.runPlayerMulligans for one seat, on the engine's LondonMulligan.
        LondonMulligan m = new LondonMulligan(me, false);
        while (!m.hasKept()) {
            if (!m.canMulligan() || ctrl.mulliganKeepHand(me, m.tuckCardsDuringMulligan())) { m.keep(); break; }
            m.mulligan();
        }
        List<String> decisions = new ArrayList<>();
        for (String p : model.prompts) decisions.add(decision(p));
        Assert.assertEquals(decisions.size(), 3, "keep, bottom, keep: " + decisions);
        Assert.assertTrue(decisions.get(0).contains("This hand has 7 cards"), decisions.get(0));
        String bottom = decisions.get(1);
        Assert.assertTrue(bottom.contains("EXACTLY 1 card(s)"), bottom);
        Assert.assertEquals(bottom.split("(?m)^\\s*\\d+\\) ").length - 1, 7, "one card of 7: " + bottom);
        Assert.assertFalse(bottom.toLowerCase().contains("keep"), "the bottom ask does not say the hand is kept: "
                + bottom);
        String second = decisions.get(2);
        Assert.assertTrue(second.contains("This hand has 6 cards"), second);
        Assert.assertTrue(second.contains("If you keep, you play this hand."), second);
        Assert.assertEquals(me.getCardsIn(ZoneType.Hand).size(), 6, "the engine bottomed one before the second ask");
    }
}
