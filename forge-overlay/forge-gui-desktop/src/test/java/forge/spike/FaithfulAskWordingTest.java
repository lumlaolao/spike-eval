package forge.spike;

import static forge.spike.LineFindingProbeTest.bareGame;
import static forge.spike.LineFindingProbeTest.card;

import java.util.ArrayList;
import java.util.List;
import forge.ai.LobbyPlayerAi;
import org.testng.Assert;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import forge.game.Game;
import forge.game.card.Card;
import forge.game.cost.Cost;
import forge.game.phase.PhaseType;
import forge.game.player.Player;
import forge.game.zone.ZoneType;
import forge.game.player.PlayerController.BinaryChoiceType;

/** The faithful profile's wording of asks the critique batches reworded: a fact, never a label or an instruction to
 *  answer in text. The legacy profiles are frozen (docs/STANDARDS.md section 4) and not pinned here. */
public class FaithfulAskWordingTest {

    @BeforeClass
    public void init() { new LineFindingProbeTest().initializeModel(); }

    @AfterMethod(alwaysRun = true)
    public void reset() { PlayerControllerLLM.TEST_PROFILE_OVERRIDE = null; }

    private static PlayerControllerLLM seat(Game g, LineFindingProbeTest.Recorder model) {
        PlayerControllerLLM.TEST_PROFILE_OVERRIDE = ContextProfile.V4_FAITHFUL;
        return LineFindingProbeTest.seat(g, model, model);
    }

    /** The last prompt's decision: from "DECISION:" through the line that asks for the answer. */
    private static String decision(LineFindingProbeTest.Recorder model) {
        String p = model.prompts.get(model.prompts.size() - 1);
        String d = p.substring(p.lastIndexOf("DECISION:"));
        int end = d.indexOf('\n', d.indexOf("end with EXACTLY"));
        return end < 0 ? d : d.substring(0, end);
    }

    @Test
    public void theMultiplayerAttackersQuestionStatesTheLossWithNoLabel() {
        Game g = bareGame(PhaseType.COMBAT_DECLARE_ATTACKERS, 3);
        Player me = g.getPlayers().get(0);
        card("Grizzly Bears", me, ZoneType.Battlefield);
        card("Llanowar Elves", me, ZoneType.Battlefield);
        LineFindingProbeTest.Recorder model = new LineFindingProbeTest.Recorder("PICKS: NONE");
        seat(g, model).declareAttackers(me, new forge.game.combat.Combat(me));
        String d = decision(model);
        Assert.assertFalse(d.contains("LETHAL"), d);
        Assert.assertTrue(d.contains(" next. An opponent at 0 life or 10 poison loses."), d);
    }

    @Test
    public void thePreventEffectAskDoesNotSayHowToAnswerInText() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        card("Mountain", me, ZoneType.Battlefield);
        Card bolt = card("Lightning Bolt", rival, ZoneType.Hand);
        forge.game.spellability.SpellAbility sa = bolt.getFirstSpellAbility();
        sa.setActivatingPlayer(rival);
        LineFindingProbeTest.Recorder model = new LineFindingProbeTest.Recorder("CHOICE: 2");
        seat(g, model).payCostToPreventEffect(new Cost("1", false), sa, false, null);
        String d = decision(model);
        Assert.assertFalse(d.contains("Say 1 to pay or 2 to decline"), d);
    }

    @Test
    public void aBinaryAskWithNoQuestionNamesItsChoices() {
        Game g = bareGame(PhaseType.MAIN1);
        LineFindingProbeTest.Recorder model = new LineFindingProbeTest.Recorder("CHOICE: 1");
        seat(g, model).chooseBinary(null, null, BinaryChoiceType.HeadsOrTails, (Boolean) null);
        Assert.assertTrue(decision(model).startsWith("DECISION: Choose: Heads or Tails"), decision(model));
    }
    /** A model on function calls that answers PASS at a play ask (the option the menu numbers PASS) and option 1
     *  elsewhere, keeping each ask's messages. */
    static final class Passer implements LLMBridge {
        final List<String> asks = new ArrayList<>();
        @Override public boolean supportsNativeTools() { return true; }
        @Override public String ask(String prompt) { return "CHOICE: 1"; }
        @Override public NativeTools.Turn chat(String messagesJson, String toolsJson, boolean allowCalls) {
            asks.add(messagesJson);
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("(\\d+)[.):] ?PASS").matcher(messagesJson);
            String option = m.find() ? m.group(1) : "1";
            List<NativeTools.Call> calls = new ArrayList<>();
            calls.add(new NativeTools.Call("c" + asks.size(), AnswerTool.NAME, "{\"option\":" + option + "}"));
            return NativeTools.Turn.ofCalls(calls);
        }
        @Override public String getLabel() { return "passer"; }
        @Override public String getModel() { return "fake"; }
        @Override public long getTotalMs() { return 0; }
        @Override public int getCalls() { return asks.size(); }
    }

    private static Passer playAsk(PhaseType phase) {
        Game g = bareGame(phase);
        Player me = g.getPlayers().get(0);
        card("Mountain", me, ZoneType.Battlefield);
        card("Lightning Bolt", me, ZoneType.Hand);
        Passer b = new Passer();
        PlayerControllerLLM.TEST_PROFILE_OVERRIDE = ContextProfile.V4_FAITHFUL;
        PlayerControllerLLM ctrl = new PlayerControllerLLM(g, me, new LobbyPlayerAi("Seat", null), "Seat", "", b, b, "llm");
        me.dangerouslySetController(ctrl);
        ctrl.chooseSpellAbilityToPlay();
        return b;
    }

    /** Audit 12, change 8: a play ask outside the seat's own main phases says, in one line of its tail, that `yield`
     *  exists; its main-phase play ask and other asks do not. */
    @Test
    public void aPlayAskOutsideTheOwnMainPhaseSaysYieldExists() {
        Passer upkeep = playAsk(PhaseType.UPKEEP);
        Assert.assertFalse(upkeep.asks.isEmpty());
        String first = upkeep.asks.get(0);
        Assert.assertTrue(first.contains(PlayerControllerLLM.YIELD_LINE.replace("`", "\\u0060").trim())
                || first.contains(PlayerControllerLLM.YIELD_LINE.trim()), first);
        // True to YIELD_RULE (review of change 8): a yield skips quiet windows only; the seat is still asked when
        // something happens (the stack, attackers, a new permanent), so the line does not say asks stop.
        Assert.assertTrue(PlayerControllerLLM.YIELD_LINE.length() <= 110, PlayerControllerLLM.YIELD_LINE);
        Assert.assertFalse(PlayerControllerLLM.YIELD_LINE.contains("stop being asked"), PlayerControllerLLM.YIELD_LINE);
        Assert.assertTrue(PlayerControllerLLM.YIELD_LINE.contains("quiet windows")
                && PlayerControllerLLM.YIELD_LINE.contains("events still ask you"), PlayerControllerLLM.YIELD_LINE);
        Passer main = playAsk(PhaseType.MAIN1);
        Assert.assertFalse(main.asks.isEmpty());
        Assert.assertFalse(main.asks.get(0).contains("add `yield`") || main.asks.get(0).contains("add \\u0060yield"), main.asks.get(0));
        Game g = bareGame(PhaseType.UPKEEP);
        Passer binary = new Passer();
        PlayerControllerLLM.TEST_PROFILE_OVERRIDE = ContextProfile.V4_FAITHFUL;
        Player me = g.getPlayers().get(0);
        new PlayerControllerLLM(g, me, new LobbyPlayerAi("Seat", null), "Seat", "", binary, binary, "llm")
                .chooseBinary(null, null, BinaryChoiceType.HeadsOrTails, (Boolean) null);
        Assert.assertFalse(binary.asks.isEmpty());
        Assert.assertFalse(binary.asks.get(0).contains("yield"), binary.asks.get(0));
    }
}
