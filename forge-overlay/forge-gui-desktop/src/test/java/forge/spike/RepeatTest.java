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
    public void faithful() { PlayerControllerLLM.TEST_PROFILE_OVERRIDE = ContextProfile.V4_FAITHFUL; }

    @AfterMethod(alwaysRun = true)
    public void legacy() { PlayerControllerLLM.TEST_PROFILE_OVERRIDE = null; }

    @BeforeMethod
    public void firstAsk() { first = true; rows.getBuffer().setLength(0); }

    /** A model on function calls whose answer is a function of the question it reads. */
    static final class Script implements LLMBridge {
        final List<String> prompts = new ArrayList<>();
        final List<String> chats = new ArrayList<>();   // every turn's messages (a refusal is a later turn's)
        final Function<String, String> answer;
        Script(Function<String, String> answer) { this.answer = answer; }
        @Override public boolean supportsNativeTools() { return true; }
        @Override public String ask(String prompt) { throw new AssertionError("a text ask"); }
        @Override public NativeTools.Turn chat(String messagesJson, String toolsJson, boolean allowCalls) {
            chats.add(messagesJson);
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

    /** Seats {@code model} (a function-calling model) as the first player of {@code g}, both tiers. */
    static PlayerControllerLLM seatOn(Game g, Script model) {
        Player p = g.getPlayers().get(0);
        PlayerControllerLLM c = new PlayerControllerLLM(g, p, new LobbyPlayerAi("Seat", null), "Seat", "", model, model, "llm");
        p.dangerouslySetController(c);
        return c;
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
    private PlayerControllerLLM ctrl;
    private final StringWriter rows = new StringWriter();

    private void seat(Script model) {
        ctrl = new PlayerControllerLLM(game, me, new LobbyPlayerAi("Seat", null), "Seat", "", model, model, "llm");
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
    private static int repeats() { return PlayerControllerLLM.repeats.getOrDefault("Seat", 0); }
    private static int stops() { return PlayerControllerLLM.repeatStops.getOrDefault("Seat", 0); }
    private List<String> rowsWith(String s) {
        List<String> out = new ArrayList<>();
        for (String l : rows.toString().split("\n")) if (l.contains(s)) out.add(l);
        return out;
    }

    private void logged(Runnable r) {
        EvalLog.closeForTest();
        try {
            EvalLog.initToWriter(rows, "repeat.jsonl");
            r.run();
        } finally { EvalLog.closeForTest(); }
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

    /** CR 732.2a: Warrior en-Kor's target. The target question and its options stay the same while the seat's life
     *  and the event log change each iteration (iteration 1's en-Kor Redirection effect is new): the question itself
     *  is compared, not the state around it, so the seat is asked once for the play and once for the target, and
     *  all three iterations are carried out (rows 2/3 and 3/3: the play and its reused target). */
    @Test
    public void aSubAskIsReusedWhileItsQuestionIsTheSame() {
        game = bareGame(PhaseType.MAIN1);
        me = game.getPlayers().get(0);
        card("Warrior en-Kor", me, ZoneType.Battlefield);
        card("Grizzly Bears", me, ZoneType.Battlefield);
        Script model = new Script(p -> isPlay(p) && model0(p) ? "{\"option\":" + option(p, "next 1 damage") + ",\"repeat\":3}"
                : isPlay(p) ? "{\"option\":" + option(p, "PASS") + "}" : "{\"option\":" + option(p, "Grizzly Bears") + "}");
        seat(model);
        logged(() -> {
            for (int i = 1; i <= 3; i++) {
                me.setLife(20 - 4 * i, null);
                Assert.assertNotNull(window(), "iteration " + i + " was not played");
                resolve();
                Assert.assertEquals(model.prompts.size(), 2, "iteration " + i + " asked again: " + model.prompts);
            }
            Assert.assertNull(window(), "after the three, the seat is asked and passes");
        });
        Assert.assertEquals(model.prompts.size(), 3);
        Assert.assertTrue(model.prompts.get(2).contains("after 3 of 3 times: all of them were done"), model.prompts.get(2));
        Assert.assertEquals(rowsWith("\"repeat\":\"2/3\"").size(), 2, "the play and its reused target: " + rows);
        Assert.assertEquals(rowsWith("\"repeat\":\"3/3\"").size(), 2, "the play and its reused target: " + rows);
    }

    /** Final review: the repeat marker goes on the row the reuse answered, never on a row that fell back for another
     *  reason (its tier and fallback stay its own, so the scorers count it). A decode failure after a reused answer is
     *  not reachable through a script (the reused answer passed the spec's check), so the row writer is driven directly. */
    @Test
    public void aFallbackAfterAReusedAnswerKeepsItsOwnTierAndNoMarker() throws Exception {
        game = bareGame(PhaseType.MAIN1);
        me = game.getPlayers().get(0);
        seat(new Script(p -> "{\"option\":1}"));
        java.lang.reflect.Field at = PlayerControllerLLM.class.getDeclaredField("repeatRow");
        at.setAccessible(true);
        java.lang.reflect.Method row = PlayerControllerLLM.class.getDeclaredMethod("evalDec",
                String.class, int.class, int.class, String.class, long.class, String.class, List.class);
        row.setAccessible(true);
        logged(() -> {
            try {
                at.set(ctrl, "2/3");
                row.invoke(ctrl, "target", 2, 0, "ai", 0L, "target(unparsed)->first", null);
                at.set(ctrl, "2/3");
                row.invoke(ctrl, "target", 2, 0, "smart", 0L, null, null);
            } catch (ReflectiveOperationException e) { throw new AssertionError(e); }
        });
        List<String> fell = rowsWith("target(unparsed)->first");
        Assert.assertEquals(fell.size(), 1, rows.toString());
        Assert.assertTrue(fell.get(0).contains("\"tier\":\"ai\""), "its own tier: " + fell.get(0));
        Assert.assertFalse(fell.get(0).contains("\"repeat\":"), "no repeat marker: " + fell.get(0));
        List<String> reused = rowsWith("\"repeat\":\"2/3\"");
        Assert.assertEquals(reused.size(), 1, rows.toString());
        Assert.assertTrue(reused.get(0).contains("\"tier\":\"auto\"") && reused.get(0).contains("target(repeat 2/3)"), reused.get(0));
        Assert.assertNull(at.get(ctrl), "the marker is spent by the row it was meant for");
    }

    /** Review of 0629ff7d: an automatic row of another decision written between a reused answer and its own row does
     *  not spend the marker; once a real ask starts, a marker left pending is not inherited by its row. */
    @Test
    public void anUnmarkedRowBetweenDoesNotSpendTheMarkerAndALaterAskDoesNotInheritIt() throws Exception {
        game = bareGame(PhaseType.MAIN1);
        me = game.getPlayers().get(0);
        Script model = new Script(p -> "{\"option\":1}");
        seat(model);
        java.lang.reflect.Field at = PlayerControllerLLM.class.getDeclaredField("repeatRow");
        at.setAccessible(true);
        java.lang.reflect.Method row = PlayerControllerLLM.class.getDeclaredMethod("evalDec",
                String.class, int.class, int.class, String.class, long.class, String.class, List.class);
        row.setAccessible(true);
        java.lang.reflect.Method ask = PlayerControllerLLM.class.getDeclaredMethod("ask", LLMBridge.class, String.class);
        ask.setAccessible(true);
        logged(() -> {
            try {
                at.set(ctrl, "2/3");
                row.invoke(ctrl, "split", -1, -1, "auto", 0L, "split(unanswered)->even", null);
                row.invoke(ctrl, "target", 2, 0, "smart", 0L, null, null);
                at.set(ctrl, "3/3");
                row.invoke(ctrl, "split", -1, -1, "auto", 0L, "split(unanswered)->even", null);
                Assert.assertEquals(at.get(ctrl), "3/3", "an automatic row of another decision leaves the marker pending");
                ask.invoke(ctrl, new LineFindingProbeTest.Recorder("CHOICE: 1"), "DECISION: which blockers?");
                row.invoke(ctrl, "blockers", 2, 0, "smart", 0L, null, null);
            } catch (ReflectiveOperationException e) { throw new AssertionError(e); }
        });
        List<String> between = rowsWith("split(unanswered)->even");
        Assert.assertEquals(between.size(), 2, rows.toString());
        for (String r : between) Assert.assertFalse(r.contains("\"repeat\":"), "no marker on the row between: " + r);
        List<String> reused = rowsWith("\"repeat\":\"2/3\"");
        Assert.assertEquals(reused.size(), 1, rows.toString());
        Assert.assertTrue(reused.get(0).contains("\"type\":\"target\"") && reused.get(0).contains("target(repeat 2/3)"), reused.get(0));
        Assert.assertTrue(rowsWith("\"repeat\":\"3/3\"").isEmpty(), "the later ask's row is not marked: " + rows);
        Assert.assertNull(at.get(ctrl));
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

    /** Review C2 under CR 732.2a: what is compared is the question itself. The same question over a different board,
     *  life and event log is the same question; a number inside the question ("pay 2 life?", "pay 3 life?") or another
     *  option list makes a different one; a question with two identical option labels is never the same. */
    @Test
    public void theQuestionNotTheStateAroundItIsCompared() {
        AnswerTool.Ask a = new AnswerTool.Ask(AnswerTool.Spec.one(2), false);
        a.spec.labels.add("Pay");
        a.spec.labels.add("Don't pay");
        String q2 = "\nDECISION: Kjeldoran Outpost asks: pay 2 life?\n1) Pay\n2) Don't pay";
        String q3 = "\nDECISION: Kjeldoran Outpost asks: pay 3 life?\n1) Pay\n2) Don't pay";
        String h = PlayerControllerLLM.askHash(a, "LIFE: you 20\nSINCE YOUR LAST DECISION:\n- x" + q2);
        Assert.assertEquals(PlayerControllerLLM.askHash(a, "LIFE: you 3\nSINCE YOUR LAST DECISION:\n- y" + q2), h,
                "the state around the question was compared");
        Assert.assertNotEquals(PlayerControllerLLM.askHash(a, "LIFE: you 20\nSINCE YOUR LAST DECISION:\n- x" + q3), h,
                "a number inside the question was not compared");
        AnswerTool.Ask b = new AnswerTool.Ask(AnswerTool.Spec.one(3), false);
        b.spec.labels.add("Pay");
        b.spec.labels.add("Don't pay");
        b.spec.labels.add("Pay twice");
        Assert.assertNotEquals(PlayerControllerLLM.askHash(b, "LIFE: you 20" + q2 + "\n3) Pay twice"), h);
        AnswerTool.Ask c = new AnswerTool.Ask(AnswerTool.Spec.one(2), false);
        c.spec.labels.add("Grizzly Bears");
        c.spec.labels.add("Grizzly Bears");
        String qc = "\nDECISION: Choose a target\n1) Grizzly Bears\n2) Grizzly Bears";
        Assert.assertNotEquals(PlayerControllerLLM.askHash(c, qc), PlayerControllerLLM.askHash(c, qc),
                "a question with two identical options was reused");
    }

    /** Review C2: two same-named creatures: unless the options differ by handle, the target question is not reused. */
    @Test
    public void aSubAskWithTwoIdenticalOptionsIsNeverReused() {
        game = bareGame(PhaseType.MAIN1);
        me = game.getPlayers().get(0);
        card("Warrior en-Kor", me, ZoneType.Battlefield);
        card("Grizzly Bears", me, ZoneType.Battlefield);
        card("Grizzly Bears", me, ZoneType.Battlefield);
        Script model = new Script(p -> isPlay(p) && model0(p) ? "{\"option\":" + option(p, "next 1 damage") + ",\"repeat\":3}"
                : isPlay(p) ? "{\"option\":" + option(p, "PASS") + "}" : "{\"option\":" + option(p, "Grizzly Bears") + "}");
        seat(model);
        logged(() -> {
            Assert.assertNotNull(window());
            resolve();
            String target = model.prompts.get(1);
            java.util.List<String> bears = new ArrayList<>();
            for (String l : target.split("\n")) if (l.matches("\\s*\\d+\\) .*Grizzly Bears.*")) bears.add(l.replaceFirst("^\\s*\\d+\\) ", ""));
            Assert.assertEquals(bears.size(), 2, target);
            if (!bears.get(0).equals(bears.get(1))) return;   // the labels carry handles: reuse is sound
            Assert.assertNotNull(window(), "iteration 2 is still played");
            Assert.assertEquals(model.prompts.size(), 3, "an ask with two identical options was reused");
        });
    }

    /** Review C3: `repeat: 3` on a spell with three copies in hand: one ask, three casts (each copy is a new card). */
    @Test
    public void aRepeatOfASpellCastsEachCopyFromHand() {
        game = bareGame(PhaseType.MAIN1);
        me = game.getPlayers().get(0);
        for (int i = 0; i < 3; i++) { card("Swamp", me, ZoneType.Battlefield); card("Dark Ritual", me, ZoneType.Hand); }
        Script model = new Script(p -> isPlay(p) && model0(p) ? "{\"option\":" + option(p, "Dark Ritual") + ",\"repeat\":3}"
                : "{\"option\":" + option(p, "PASS") + "}");
        seat(model);
        logged(() -> {
            for (int i = 0; i < 3; i++) {
                Assert.assertNotNull(window(), "cast " + (i + 1) + "; asks: " + model.prompts.size());
                resolve();
            }
        });
        Assert.assertEquals(model.prompts.size(), 1, "asked more than once: " + model.prompts);
        Assert.assertEquals(me.getCardsIn(ZoneType.Graveyard).size(), 3, "three Rituals were not cast");
    }

    private String ref(Card c) {
        Matcher m = Pattern.compile("@(\\d+)").matcher(ctrl.observer().shortRef(c));
        Assert.assertTrue(m.find());
        return "@" + m.group(1);
    }

    /** Review C4: pay_with names two Mountains, iteration 1 used one. The unused one tapped before iteration 2 does
     *  not end the repeat (the used one was untapped again). */
    @Test
    public void onlyTheSourcesIterationOneUsedMustBeUntapped() {
        game = bareGame(PhaseType.MAIN1);
        me = game.getPlayers().get(0);
        card("Shivan Dragon", me, ZoneType.Battlefield);
        Card a = card("Mountain", me, ZoneType.Battlefield), b = card("Mountain", me, ZoneType.Battlefield);
        card("Mountain", me, ZoneType.Battlefield);
        Script model = new Script(p -> isPlay(p) && model0(p) ? "{\"option\":" + option(p, "+1/+0") + ",\"repeat\":3,"
                + "\"pay_with\":[{\"source\":\"" + ref(a) + "\"},{\"source\":\"" + ref(b) + "\"}]}"
                : "{\"option\":" + option(p, "PASS") + "}");
        seat(model);
        logged(() -> {
            Assert.assertNotNull(window());
            resolve();
            Assert.assertTrue(a.isTapped() && !b.isTapped(), "iteration 1 should use the first Mountain only");
            a.setTapped(false);
            b.setTapped(true);
            Assert.assertNotNull(window(), "iteration 2 ended on a source iteration 1 never used");
            Assert.assertEquals(model.prompts.size(), 1, "asked: " + model.prompts);
        });
    }

    /** Review C5: a tax appears between iterations (Suppression Field: {2} more): the cost changed, the repeat ends. */
    @Test
    public void aCostThatRisesEndsTheRepeat() {
        game = bareGame(PhaseType.MAIN1);
        me = game.getPlayers().get(0);
        card("Shivan Dragon", me, ZoneType.Battlefield);
        for (int i = 0; i < 5; i++) card("Mountain", me, ZoneType.Battlefield);
        Script model = new Script(p -> isPlay(p) && model0(p) ? "{\"option\":" + option(p, "+1/+0") + ",\"repeat\":3}"
                : "{\"option\":" + option(p, "PASS") + "}");
        seat(model);
        logged(() -> {
            Assert.assertNotNull(window());
            resolve();
            card("Suppression Field", game.getPlayers().get(1), ZoneType.Battlefield);
            Assert.assertNull(window(), "iteration 2 was played at the higher cost");
            Assert.assertEquals(model.prompts.size(), 2, "the seat was not asked");
            Assert.assertTrue(model.prompts.get(1).contains("ended after 1 of 3 times"), model.prompts.get(1));
        });
    }
}
