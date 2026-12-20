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

    private static PlayerControllerLLM seatWithHand(Game g, GoldenChecksTest.Script model) {
        Player me = g.getPlayers().get(0);
        card("Ajani, Nacatl Pariah", me, ZoneType.Hand);
        for (int i = 0; i < 6; i++) card("Plains", me, ZoneType.Hand);
        PlayerControllerLLM ctrl = new PlayerControllerLLM(g, me,
                new LobbyPlayerAi("Seat", null), "Seat", "", model, model, "llm");
        me.dangerouslySetController(ctrl);
        return ctrl;
    }

    /** Audit 10 item 1: after a mulligan the engine deals 7 and a keep puts cardsToReturn of them on the bottom; the
     *  ask said "If you keep, you play this hand", so the model judged a 7-card hand that was really a 6. */
    @Test
    public void afterAMulliganTheKeepAskSaysHowManyGoToTheBottom() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("KEEP");
        PlayerControllerLLM ctrl = seatWithHand(g, model);
        ctrl.mulliganKeepHand(me, 0);
        String first = decision(model.prompts.get(model.prompts.size() - 1));
        Assert.assertTrue(first.contains("If you keep, you play this hand."), first);
        ctrl.mulliganKeepHand(me, 2);
        String second = decision(model.prompts.get(model.prompts.size() - 1));
        Assert.assertTrue(second.contains("If you keep, you will put 2 of these 7 cards on the bottom of your library "
                + "and play the other 5."), second);
        Assert.assertFalse(second.contains("you play this hand"), second);
    }

    /** The same truth in a game of more than two players (MultiSeat's ask; the engine's cardsToReturn already
     *  counts the free first mulligan). */
    @Test
    public void afterAMulliganThePodKeepAskSaysHowManyGoToTheBottom() {
        Game g = bareGame(PhaseType.MAIN1, 3);
        Player me = g.getPlayers().get(0);
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("KEEP");
        PlayerControllerLLM ctrl = seatWithHand(g, model);
        ctrl.mulliganKeepHand(me, 1);
        String ask = decision(model.prompts.get(model.prompts.size() - 1));
        Assert.assertTrue(ask.contains("every player draws on their first turn"), ask);
        Assert.assertTrue(ask.contains("If you keep, you will put 1 of these 7 cards on the bottom of your library "
                + "and play the other 6."), ask);
    }

    /** The legacy profiles are frozen: their ask after a mulligan keeps its bytes. */
    @Test
    public void theLegacyAskAfterAMulliganIsUnchanged() {
        PlayerControllerLLM.TEST_PROFILE_OVERRIDE = ContextProfile.V3_COMPACT;
        PlayerControllerLLM.TEST_ASK_TAP = null; // the legacy ask has no DECISION line (the ask contract is faithful)
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("KEEP");
        PlayerControllerLLM ctrl = seatWithHand(g, model);
        ctrl.mulliganKeepHand(me, 1);
        String ask = model.prompts.get(model.prompts.size() - 1);
        Assert.assertTrue(ask.contains(PlayerControllerLLM.buildMulliganPrompt(7, 6,
                "Ajani, Nacatl Pariah, Plains, Plains, Plains, Plains, Plains, Plains", true, false)), ask);
    }
}
