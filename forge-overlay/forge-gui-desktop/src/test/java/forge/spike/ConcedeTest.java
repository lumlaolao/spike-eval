package forge.spike;

import java.io.StringWriter;
import java.util.ArrayList;
import java.util.List;

import forge.ai.LobbyPlayerAi;
import forge.game.Game;
import forge.game.phase.PhaseType;
import forge.game.player.GameLossReason;
import forge.game.player.Player;
import forge.game.zone.ZoneType;

import org.testng.Assert;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import static forge.spike.LineFindingProbeTest.bareGame;
import static forge.spike.LineFindingProbeTest.card;

/** The seat may concede (design full-play #4): `concede: true` on the play ask ends the game as its loss. */
public class ConcedeTest {
    @BeforeClass
    public void init() { new LineFindingProbeTest().initializeModel(); }

    @BeforeMethod
    public void faithful() { LlmSpikeGui.PlayerControllerLLM.TEST_PROFILE_OVERRIDE = LlmSpikeGui.ContextProfile.V4_FAITHFUL; }

    @AfterMethod(alwaysRun = true)
    public void legacy() { LlmSpikeGui.PlayerControllerLLM.TEST_PROFILE_OVERRIDE = null; }

    /** A model on function calls that concedes at its first play ask (and answers option 1 anywhere else). */
    static final class Conceder implements LLMBridge {
        final List<String> tools = new ArrayList<>();
        @Override public boolean supportsNativeTools() { return true; }
        @Override public String ask(String prompt) { return "CHOICE: 1"; }
        @Override public NativeTools.Turn chat(String messagesJson, String toolsJson, boolean allowCalls) {
            tools.add(toolsJson);
            List<NativeTools.Call> calls = new ArrayList<>();
            calls.add(new NativeTools.Call("c" + tools.size(), AnswerTool.NAME, "{\"option\":1,\"concede\":true}"));
            return NativeTools.Turn.ofCalls(calls);
        }
        @Override public String getLabel() { return "conceder"; }
        @Override public String getModel() { return "fake"; }
        @Override public long getTotalMs() { return 0; }
        @Override public int getCalls() { return tools.size(); }
    }

    @Test
    public void aSeatThatConcedesLosesTheGameAndTheRecordSaysSo() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        card("Mountain", me, ZoneType.Battlefield);
        card("Lightning Bolt", me, ZoneType.Hand);
        card("Mountain", me, ZoneType.Hand);
        Conceder b = new Conceder();
        LlmSpikeGui.PlayerControllerLLM ctrl = new LlmSpikeGui.PlayerControllerLLM(g, me,
                new LobbyPlayerAi("Seat", null), "Seat", "", b, b, "llm");
        me.dangerouslySetController(ctrl);
        StringWriter rows = new StringWriter();
        LlmSpikeGui.EvalLog.closeForTest();
        List<forge.game.spellability.SpellAbility> chosen;
        try {
            LlmSpikeGui.EvalLog.initToWriter(rows, "concede.jsonl");
            List<List<forge.game.spellability.SpellAbility>> out = new ArrayList<>();
            String log = LineFindingProbeTest.logOf(() -> out.add(ctrl.chooseSpellAbilityToPlay()));
            chosen = out.get(0);
            // Review A3: the option sent with the concession is dropped, and the log says which.
            Assert.assertTrue(log.matches("(?s).*\\[ROUTER\\] concede: [^\\n]*drops option 1 \\([^\\n]+\\).*"), log);
            Assert.assertEquals(LlmSpikeGui.concededFields(g, "Seat", "Rival"), ",\"conceded_a\":true,\"conceded_b\":false");
        } finally {
            LlmSpikeGui.EvalLog.closeForTest();
        }
        Assert.assertFalse(b.tools.isEmpty(), "the seat was asked");
        Assert.assertTrue(b.tools.get(0).contains("\"concede\""), "the play ask offers the field");
        Assert.assertNull(chosen, "a concession is a pass (null), never an empty list");
        Assert.assertTrue(me.conceded());
        Assert.assertEquals(me.getOutcome().lossState, GameLossReason.Conceded);
        Assert.assertTrue(g.isGameOver(), "the engine's game-over check ran");
        Assert.assertEquals(g.getOutcome().getWinningLobbyPlayer().getName(), rival.getName(), "the other player wins");
        String row = null;
        for (String l : rows.toString().split("\n")) if (l.contains("\"type\":\"play\"")) row = l;
        Assert.assertNotNull(row, rows.toString());
        Assert.assertTrue(row.contains("\"conceded\":true"), row);
        Assert.assertTrue(row.contains("\"choice\":-1"), "the row is a pass: " + row);
    }

    @Test
    public void noConcessionWritesFalseForBoth() {
        Game g = bareGame(PhaseType.MAIN1);
        Assert.assertEquals(LlmSpikeGui.concededFields(g, "Seat", "Rival"), ",\"conceded_a\":false,\"conceded_b\":false");
    }
}
