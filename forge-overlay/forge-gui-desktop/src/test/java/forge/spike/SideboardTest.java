package forge.spike;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.testng.Assert;
import org.testng.annotations.Test;

/** The sideboard ask's `swaps` (Sideboard, AnswerTool Kind.SWAPS): parsing and the legality check, without a game. */
public class SideboardTest {
    static Map<String, Integer> zone(Object... kv) {
        Map<String, Integer> m = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], (Integer) kv[i + 1]);
        return m;
    }

    static final Map<String, Integer> MAIN = zone("Mountain", 36, "Plains", 4);
    static final Map<String, Integer> SIDE = zone("Island", 4, "Pyroblast", 2);

    /** The validated answer, or the error the model is told. */
    static String answer(String args) {
        AnswerTool.Spec s = AnswerTool.Spec.swaps();
        s.check(a -> Sideboard.check(a.swaps, MAIN, SIDE));
        AnswerTool.Result r = AnswerTool.validate(s, args);
        return r.answer != null ? "OK " + r.answer.swaps.render() : "ERR " + r.error;
    }

    @Test
    public void aValidSwapIsTaken() {
        Assert.assertEquals(answer("{\"swaps\":{\"out\":[{\"name\":\"Plains\",\"count\":2}],"
                + "\"in\":[{\"name\":\"Pyroblast\",\"count\":2}]}}"), "OK OUT 2 Plains; IN 2 Pyroblast");
        // A name is read whatever its case; one name given twice is summed.
        Assert.assertEquals(answer("{\"swaps\":{\"out\":[{\"name\":\"plains\",\"count\":1},{\"name\":\"plains\",\"count\":1}],"
                + "\"in\":[{\"name\":\"Island\",\"count\":2}]}}"), "OK OUT 2 plains; IN 2 Island");
    }

    /** One name in two cases is one card (L1): its counts are summed before the check, so an answer that passes the
     *  check can always be applied (it threw after the row was written). */
    @Test
    public void aNameInTwoCasesIsOneCard() {
        Assert.assertEquals(answer("{\"swaps\":{\"out\":[{\"name\":\"Plains\",\"count\":3},{\"name\":\"plains\",\"count\":2}],"
                + "\"in\":[{\"name\":\"Island\",\"count\":4},{\"name\":\"PYROBLAST\",\"count\":1}]}}"),
                "ERR your main deck has 4 Plains, not 5.");
        Assert.assertEquals(answer("{\"swaps\":{\"out\":[{\"name\":\"Plains\",\"count\":1},{\"name\":\"PLAINS\",\"count\":1}],"
                + "\"in\":[{\"name\":\"island\",\"count\":1},{\"name\":\"Island\",\"count\":1}]}}"),
                "OK OUT 2 Plains; IN 2 island");
    }

    @Test
    public void unequalCountsAreRefused() {
        String r = answer("{\"swaps\":{\"out\":[{\"name\":\"Plains\",\"count\":3}],\"in\":[{\"name\":\"Island\",\"count\":2}]}}");
        Assert.assertTrue(r.startsWith("ERR you take out 3 and put in 2"), r);
    }

    @Test
    public void aNameNotInTheZoneIsRefused() {
        String r = answer("{\"swaps\":{\"out\":[{\"name\":\"Plains\",\"count\":1}],\"in\":[{\"name\":\"Counterspell\",\"count\":1}]}}");
        Assert.assertEquals(r, "ERR \"Counterspell\" is not in your sideboard.");
        r = answer("{\"swaps\":{\"out\":[{\"name\":\"Island\",\"count\":1}],\"in\":[{\"name\":\"Island\",\"count\":1}]}}");
        Assert.assertEquals(r, "ERR \"Island\" is not in your main deck.");
    }

    @Test
    public void aCountAboveWhatIsThereIsRefused() {
        String r = answer("{\"swaps\":{\"out\":[{\"name\":\"Plains\",\"count\":3}],\"in\":[{\"name\":\"Pyroblast\",\"count\":3}]}}");
        Assert.assertEquals(r, "ERR your sideboard has 2 Pyroblast, not 3.");
        r = answer("{\"swaps\":{\"out\":[{\"name\":\"Plains\",\"count\":0}],\"in\":[]}}");
        Assert.assertTrue(r.startsWith("ERR the `count` of \"Plains\""), r);
    }

    @Test
    public void emptyOrAbsentKeepsTheDeck() {
        Assert.assertEquals(answer("{}"), "OK NONE");
        Assert.assertEquals(answer("{\"swaps\":{\"out\":[],\"in\":[]}}"), "OK NONE");
        Assert.assertEquals(answer("{\"swaps\":null}"), "OK NONE");
        Assert.assertTrue(answer("{\"swaps\":[1]}").startsWith("ERR `swaps` is an object"));
    }

    /** `swaps` is declared only in a match: a single game's schema is answer-tool-v30's, byte for byte (the mirror,
     *  eval/tooluse/answer_tools.json, is that single-game form: AnswerToolTest.theFixedFunctionsMatchTheToolUseSuite). */
    @Test
    public void swapsIsDeclaredOnlyInAMatch() {
        Assert.assertEquals(LlmSpikeGui.MatchMemory.gameNo, 0);
        String single = new AnswerTool.Ask(AnswerTool.Spec.one(2), false).definitions().toString();
        Assert.assertFalse(single.contains("\"swaps\""), single);
        Assert.assertFalse(AnswerTool.definition(AnswerTool.Spec.one(2)).toString().contains("\"swaps\""));
        try {
            LlmSpikeGui.MatchMemory.start("1-0", 0L);
            Assert.assertTrue(AnswerTool.fixedDefinition().toString().contains("\"swaps\""), "every ask of a match offers it");
            Assert.assertTrue(AnswerTool.definition(AnswerTool.Spec.swaps()).toString().contains("\"swaps\""));
            Assert.assertFalse(AnswerTool.definition(AnswerTool.Spec.one(2)).toString().contains("\"swaps\""),
                    "a per-decision schema other than the sideboard ask's has no swaps");
        } finally {
            LlmSpikeGui.MatchMemory.clear();
        }
        Assert.assertEquals(new AnswerTool.Ask(AnswerTool.Spec.one(2), false).definitions().toString(), single);
    }

    @Test
    public void theQuestionListsTheMatchAndBothZonesCounted() {
        String q = Sideboard.question("MATCH SO FAR (x):\n  Game 1: you won on turn 3.\n", MAIN, SIDE, "  Pyroblast {R} — Text.\n");
        Assert.assertTrue(q.contains("YOUR SIDEBOARD CARDS (what each card in your sideboard does):\n  Pyroblast {R} — Text.\n"), q);
        Assert.assertFalse(Sideboard.question("", MAIN, SIDE, "").contains("YOUR SIDEBOARD CARDS"));
        Assert.assertTrue(q.startsWith("MATCH SO FAR"), q);
        Assert.assertTrue(q.contains("YOUR MAIN DECK (40 cards):\n  36 Mountain\n  4 Plains\n"), q);
        Assert.assertTrue(q.contains("YOUR SIDEBOARD (6 cards):\n  4 Island\n  2 Pyroblast\n"), q);
        Assert.assertTrue(q.contains("the total out must equal the total in"), q);
        Assert.assertEquals(List.of(AnswerTool.instruction(AnswerTool.Spec.swaps(), false).startsWith("ANSWER: call `answer` with `swaps`")),
                List.of(true));
    }
}
