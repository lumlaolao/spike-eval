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
        LlmSpikeGui.PlayerControllerLLM.TEST_PROFILE_OVERRIDE = LlmSpikeGui.ContextProfile.V4_FAITHFUL;
        asked.clear();
        LlmSpikeGui.PlayerControllerLLM.TEST_ASK_TAP = asked::add;
    }

    @AfterMethod(alwaysRun = true)
    public void legacy() {
        LlmSpikeGui.PlayerControllerLLM.TEST_PROFILE_OVERRIDE = null;
        LlmSpikeGui.PlayerControllerLLM.TEST_ASK_TAP = null;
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
        LlmSpikeGui.PlayerControllerLLM ctrl = new LlmSpikeGui.PlayerControllerLLM(g, me,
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

    /** The legacy profiles keep their bytes (frozen measurement definitions). */
    @Test
    public void theLegacyAskIsUnchanged() {
        Assert.assertEquals(LlmSpikeGui.PlayerControllerLLM.buildMulliganPrompt(7, 3, "a, b", true),
                LlmSpikeGui.PlayerControllerLLM.buildMulliganPrompt(7, 3, "a, b", true, false));
    }
}
