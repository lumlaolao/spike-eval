package forge.spike;

import java.io.StringWriter;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.google.gson.JsonArray;
import com.google.gson.JsonParser;
import forge.ai.LobbyPlayerAi;
import forge.game.Game;
import forge.game.card.Card;
import forge.game.phase.PhaseType;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;
import org.testng.Assert;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import static forge.spike.LineFindingProbeTest.bareGame;
import static forge.spike.LineFindingProbeTest.card;

/** The loop shortcut (design full-play #3, CR 732.2a): `repeat: N` on the play answer carries the same play out N times
 *  with one ask, and anything that differs ends the repeat and asks the seat again, saying why. */
public class RepeatTest {
    @BeforeClass
    public void init() { new LineFindingProbeTest().initializeModel(); }

    @BeforeMethod
    public void faithful() { LlmSpikeGui.PlayerControllerLLM.TEST_PROFILE_OVERRIDE = LlmSpikeGui.ContextProfile.V4_FAITHFUL; }

    @AfterMethod(alwaysRun = true)
    public void legacy() { LlmSpikeGui.PlayerControllerLLM.TEST_PROFILE_OVERRIDE = null; }

    @BeforeMethod
    public void firstAsk() { first = true; rows.getBuffer().setLength(0); }

    /** A model on function calls whose answer is a function of the question it reads. */
    static final class Script implements LLMBridge {
        final List<String> prompts = new ArrayList<>();
        final Function<String, String> answer;
        Script(Function<String, String> answer) { this.answer = answer; }
        @Override public boolean supportsNativeTools() { return true; }
        @Override public String ask(String prompt) { throw new AssertionError("a text ask"); }
        @Override public NativeTools.Turn chat(String messagesJson, String toolsJson, boolean allowCalls) {
            JsonArray msgs = JsonParser.parseString(messagesJson).getAsJsonArray();
            String prompt = msgs.get(0).getAsJsonObject().get("content").getAsString();
            if (msgs.size() == 1) prompts.add(prompt);
            List<NativeTools.Call> calls = new ArrayList<>();
            calls.add(new NativeTools.Call("c" + prompts.size() + "-" + msgs.size(), AnswerTool.NAME, answer.apply(prompt)));
            return NativeTools.Turn.ofCalls(calls);
        }
        @Override public String getLabel() { return "script"; }
        @Override public String getModel() { return "fake"; }
        @Override public long getTotalMs() { return 0; }
        @Override public int getCalls() { return prompts.size(); }
    }

    /** The menu number of the line that contains {@code what}. */
    static int option(String prompt, String what) {
        Matcher m = Pattern.compile("(?m)^\\s*(\\d+)\\) [^\\n]*" + Pattern.quote(what)).matcher(prompt);
        if (!m.find()) throw new AssertionError("no '" + what + "' on: " + prompt);
        return Integer.parseInt(m.group(1));
    }
    static boolean isPlay(String prompt) { return prompt.contains("PASS") && prompt.contains("DECISION: You have priority"); }

    private Game game;
    private Player me;
    private LlmSpikeGui.PlayerControllerLLM ctrl;
    private final StringWriter rows = new StringWriter();

    private void seat(Script model) {
        ctrl = new LlmSpikeGui.PlayerControllerLLM(game, me, new LobbyPlayerAi("Seat", null), "Seat", "", model, model, "llm");
        me.dangerouslySetController(ctrl);
    }

    /** One priority window of the seat: the play it returns is carried out; null is a pass. */
    private SpellAbility window() {
        List<SpellAbility> r = ctrl.chooseSpellAbilityToPlay();
        if (r == null) return null;
        ctrl.playChosenSpellAbility(r.get(0));
        return r.get(0);
    }
    /** The window after the play (its ability on the stack: the repeat waits), then the stack resolves. */
    private void resolve() {
        Assert.assertNull(ctrl.chooseSpellAbilityToPlay(), "the repeat passes while its own ability is on the stack");
        while (!game.getStack().isEmpty()) game.getStack().resolveStack();
    }
    private static int repeats() { return LlmSpikeGui.PlayerControllerLLM.repeats.getOrDefault("Seat", 0); }
    private static int stops() { return LlmSpikeGui.PlayerControllerLLM.repeatStops.getOrDefault("Seat", 0); }
    private List<String> rowsWith(String s) {
        List<String> out = new ArrayList<>();
        for (String l : rows.toString().split("\n")) if (l.contains(s)) out.add(l);
        return out;
    }

    private void logged(Runnable r) {
        LlmSpikeGui.EvalLog.closeForTest();
        try {
            LlmSpikeGui.EvalLog.initToWriter(rows, "repeat.jsonl");
            r.run();
        } finally { LlmSpikeGui.EvalLog.closeForTest(); }
    }

    /** Mist Dragon's free "gains flying", repeat 5: one ask, five activations, rows 1/5..5/5, then asked again. */
    @Test
    public void aRepeatOfFiveAsksOnceAndPlaysFiveTimes() {
        game = bareGame(PhaseType.MAIN1);
        me = game.getPlayers().get(0);
        card("Mist Dragon", me, ZoneType.Battlefield);
        Script model = new Script(p -> isPlay(p) && model0(p) ? "{\"option\":" + option(p, "gains flying") + ",\"repeat\":5}"
                : "{\"option\":" + option(p, "PASS") + "}");
        seat(model);
        int before = repeats(), stopsBefore = stops();
        logged(() -> {
            for (int i = 0; i < 5; i++) {
                SpellAbility sa = window();
                Assert.assertNotNull(sa, "iteration " + (i + 1) + " was not played");
                Assert.assertTrue(sa.getDescription().contains("gains flying"), sa.getDescription());
                resolve();
            }
            Assert.assertEquals(model.prompts.size(), 1, "the seat was asked more than once for five iterations");
            Assert.assertNull(window(), "after the five, the seat is asked and passes");
        });
        Assert.assertEquals(model.prompts.size(), 2, "the seat was not asked again after the repeat");
        Assert.assertTrue(model.prompts.get(1).contains("NOTE: Your repeat of Mist Dragon"), model.prompts.get(1));
        Assert.assertTrue(model.prompts.get(1).contains("after 5 of 5 times: all of them were done"), model.prompts.get(1));
        Assert.assertEquals(repeats() - before, 4, "repeats counts the iterations carried out without an ask");
        Assert.assertEquals(stops() - stopsBefore, 0, "a repeat that did all N is not a stop");
        for (int i = 1; i <= 5; i++) Assert.assertEquals(rowsWith("\"repeat\":\"" + i + "/5\"").size(), 1, "row " + i + "/5: " + rowsWith("\"repeat\":\"" + i + "/5\""));
        for (String r : rowsWith("\"repeat\":\"")) {
            if (r.contains("\"repeat\":\"1/5\"")) Assert.assertFalse(r.contains("\"tier\":\"auto\""), "the asked play is the seat's: " + r);
            else Assert.assertTrue(r.contains("\"tier\":\"auto\""), r);
        }
    }
    /** The first play ask of a script (the later ones pass). */
    private boolean first = true;
    private boolean model0(String p) { boolean f = first; first = false; return f; }

    /** An opponent's spell on the stack between two iterations ends the repeat; the next ask says so. */
    @Test
    public void anOpponentsSpellEndsTheRepeat() {
        game = bareGame(PhaseType.MAIN1);
        me = game.getPlayers().get(0);
        Player rival = game.getPlayers().get(1);
        card("Mist Dragon", me, ZoneType.Battlefield);
        Script model = new Script(p -> isPlay(p) && model0(p) ? "{\"option\":" + option(p, "gains flying") + ",\"repeat\":4}"
                : "{\"option\":" + option(p, "PASS") + "}");
        seat(model);
        int stopsBefore = stops();
        logged(() -> {
            Assert.assertNotNull(window());
            resolve();
            Assert.assertNotNull(window(), "iteration 2");
            resolve();
            Card ponder = card("Ponder", rival, ZoneType.Hand);
            SpellAbility theirs = ponder.getFirstSpellAbility();
            theirs.setActivatingPlayer(rival);
            theirs.setHostCard(game.getAction().moveToStack(ponder, theirs));
            game.getStack().add(theirs);
            Assert.assertNull(window(), "the seat was asked and passed");
        });
        Assert.assertEquals(model.prompts.size(), 2);
        Assert.assertTrue(model.prompts.get(1).contains("ended after 2 of 4 times: an opponent's spell or ability went on the stack"),
                model.prompts.get(1));
        Assert.assertEquals(stops() - stopsBefore, 1);
    }

    /** Shivan Dragon's {R} with two Mountains: the third iteration cannot be paid, so the repeat ends after two. */
    @Test
    public void aCostThatRunsOutEndsTheRepeatAfterTwo() {
        game = bareGame(PhaseType.MAIN1);
        me = game.getPlayers().get(0);
        card("Shivan Dragon", me, ZoneType.Battlefield);
        card("Mountain", me, ZoneType.Battlefield);
        card("Mountain", me, ZoneType.Battlefield);
        card("Mountain", me, ZoneType.Hand);
        Script model = new Script(p -> isPlay(p) && model0(p) ? "{\"option\":" + option(p, "+1/+0") + ",\"repeat\":5}"
                : isPlay(p) ? "{\"option\":" + option(p, "PASS") + "}" : "{\"option\":1}");
        seat(model);
        int before = repeats();
        logged(() -> {
            Assert.assertNotNull(window());
            resolve();
            Assert.assertNotNull(window(), "iteration 2");
            resolve();
            Assert.assertNull(window(), "the seat was asked and passed");
        });
        List<String> plays = new ArrayList<>();
        for (String p : model.prompts) if (isPlay(p)) plays.add(p);
        Assert.assertEquals(plays.size(), 2, "play asks: " + model.prompts);
        Assert.assertTrue(plays.get(1).contains("ended after 2 of 5 times"), plays.get(1));
        Assert.assertEquals(repeats() - before, 1);
    }

    /** Warrior en-Kor's target: the same two creatures are answered as last time; a third creature ends the repeat before
     *  the target question, which the seat is then asked. */
    @Test
    public void aSubAskIsReusedOnlyWhileItsOptionsAreTheSame() {
        game = bareGame(PhaseType.MAIN1);
        me = game.getPlayers().get(0);
        card("Warrior en-Kor", me, ZoneType.Battlefield);
        card("Grizzly Bears", me, ZoneType.Battlefield);
        Script model = new Script(p -> isPlay(p) && model0(p) ? "{\"option\":" + option(p, "next 1 damage") + ",\"repeat\":3}"
                : isPlay(p) ? "{\"option\":" + option(p, "PASS") + "}" : "{\"option\":" + option(p, "Grizzly Bears") + "}");
        seat(model);
        logged(() -> {
            Assert.assertNotNull(window());
            resolve();
            Assert.assertEquals(model.prompts.size(), 2, "iteration 1: the play and its target");
            Assert.assertNotNull(window(), "iteration 2");
            resolve();
            Assert.assertEquals(model.prompts.size(), 2, "iteration 2 reused the target answer: " + model.prompts);
            card("Savannah Lions", me, ZoneType.Battlefield);
            Assert.assertNotNull(window(), "iteration 3 is still played");
            Assert.assertEquals(model.prompts.size(), 3, "the changed target question was asked");
            Assert.assertTrue(model.prompts.get(2).contains("Savannah Lions"), model.prompts.get(2));
            // The repeat has ended: the window with iteration 3's ability on the stack is asked, with the stop line.
            Assert.assertNull(ctrl.chooseSpellAbilityToPlay());
            while (!game.getStack().isEmpty()) game.getStack().resolveStack();
        });
        Assert.assertEquals(model.prompts.size(), 4);
        Assert.assertTrue(model.prompts.get(3).contains("ended after 3 of 3 times: a question inside it differed"), model.prompts.get(3));
        Assert.assertEquals(rowsWith("\"repeat\":\"2/3\"").size(), 2, "the play and its reused target: " + rows);
    }
}
