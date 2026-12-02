package forge.spike;

import java.util.List;

import org.testng.Assert;
import org.testng.annotations.Test;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/** Pass versus play (PassGate): how each variant asks a priority menu and combines the gate with the move. */
public class PassGateTest {

    private static final String MESSAGES = "[" + NativeTools.message("user",
            "== Turn 3 MAIN1 ==\nDECISION: You have priority. Choose ONE action:\n  1) CAST Lava Spike @4 {R} [3 damage]\n"
            + "  2) PLAY LAND Mountain @5\n  3) PASS (do nothing)") + "]";
    private static final AnswerTool.Spec MENU = AnswerTool.Spec.one(3).labels(List.of("CAST Lava Spike @4 {R} [3 damage]",
            "PLAY LAND Mountain @5", "PASS (do nothing)"));

    private static JsonObject args(int option) {
        return JsonParser.parseString("{\"option\":" + option + "}").getAsJsonObject();
    }

    private static JsonObject answers(double act, double window, double pass, String move, String all) {
        JsonObject a = new JsonObject();
        for (String[] kv : new String[][] {{"gate_act", "" + act}, {"gate_window", "" + window}, {"gate_pass", "" + pass}}) {
            JsonObject n = new JsonObject();
            n.addProperty("type", "noul");
            n.addProperty("noul", Double.parseDouble(kv[1]));
            a.add(kv[0], n);
        }
        for (String[] kv : new String[][] {{"move", move}, {"move_all", all}}) {
            if (kv[1] == null) continue;
            JsonObject c = new JsonObject();
            c.addProperty("type", "choice");
            c.addProperty("choice", kv[1]);
            a.add(kv[0], c);
        }
        return a;
    }

    @Test
    public void everyVariantFollowsALineThatPassesAndOneThatPlays() {
        for (String v : List.of("v4-gate", "v4-gate2", "v4-passwords"))
            for (int o : new int[] {1, 3}) {
                JsonObject row = JevProbe.row("S", v, "P", MESSAGES, MENU, args(o));
                Assert.assertTrue(row.get("reads_back").getAsBoolean(), v + " option " + o + ": " + row);
                int want = v.equals("v4-gate2") && o == 1 ? 2 : 1;
                Assert.assertEquals(row.getAsJsonArray("requests").size(), want, v + " option " + o);
            }
    }

    @Test
    public void theFanOutTakesTheMoveThePassOrTheFullChoiceByTheGate() {
        DecisionsBridge.Composed c = JevAsk.compose(MENU, JevAsk.Config.defaults(), "v4-gate");
        Assert.assertEquals(c.questions.keySet(), java.util.Set.of("gate_act", "gate_window", "gate_pass", "move", "move_all"));
        Assert.assertFalse(c.questions.getAsJsonObject("move").getAsJsonObject("criteria").has("pass"), "move leaves PASS out");
        Assert.assertTrue(c.questions.getAsJsonObject("move_all").getAsJsonObject("criteria").has("pass"));
        Assert.assertEquals(c.read.apply(answers(0.9, 0.8, 0.2, "play_land_mountain", "pass")), args(2));
        Assert.assertEquals(c.read.apply(answers(0.1, 0.2, 0.9, "play_land_mountain", "cast_lava_spike")), args(3));
        // Between the thresholds the full choice, PASS among the options, decides.
        Assert.assertEquals(c.read.apply(answers(0.5, 0.5, 0.5, "play_land_mountain", "cast_lava_spike")), args(1));
        Assert.assertEquals(c.read.apply(answers(0.5, 0.5, 0.5, "play_land_mountain", "pass")), args(3));
        JevAsk.Config low = JevAsk.Config.of(null, "gate_hi=0.5", null);
        Assert.assertEquals(JevAsk.compose(MENU, low, "v4-gate").read.apply(answers(0.5, 0.5, 0.5, "play_land_mountain", "pass")), args(2));
        Assert.assertEquals(low.suffix(), "+thr=gate_hi=0.5");
    }

    @Test
    public void theTwoStepGateAsksTheMoveOnlyWhenItSaysPlay() {
        DecisionsBridge.Composed c = JevAsk.compose(MENU, JevAsk.Config.defaults(), "v4-gate2");
        Assert.assertEquals(c.questions.keySet(), java.util.Set.of("gate_act", "gate_window", "gate_pass"));
        Assert.assertNull(c.follow.apply(answers(0.1, 0.1, 0.9, null, null)));
        Assert.assertEquals(c.read.apply(answers(0.1, 0.1, 0.9, null, null)), args(3));
        DecisionsBridge.Composed play = c.follow.apply(answers(0.9, 0.9, 0.1, null, null));
        Assert.assertEquals(play.questions.keySet(), java.util.Set.of("move"));
        Assert.assertFalse(play.questions.getAsJsonObject("move").getAsJsonObject("criteria").has("pass"));
        Assert.assertTrue(c.follow.apply(answers(0.5, 0.5, 0.5, null, null)).questions.has("move_all"));
    }

    @Test
    public void passInWordsIsOneChoiceWithPassDescribedLikeAnyOption() {
        DecisionsBridge.Composed c = JevAsk.compose(MENU, JevAsk.Config.defaults(), "v4-passwords");
        JsonObject pass = c.questions.getAsJsonObject("move").getAsJsonObject("criteria").getAsJsonObject("pass");
        Assert.assertEquals(pass.get("rules_text").getAsString(), PassGate.PASS_TEXT);
        Assert.assertEquals(c.questions.size(), 1);
        // A menu without PASS is asked as v4 under every pass variant.
        AnswerTool.Spec target = AnswerTool.Spec.one(2).labels(List.of("you", "opponent"));
        Assert.assertTrue(JevAsk.compose(target, JevAsk.Config.defaults(), "v4-gate").questions.has("move"));
        Assert.assertEquals(JevAsk.compose(target, JevAsk.Config.defaults(), "v4-gate").questions.size(), 1);
        Assert.assertEquals(DecisionsBridge.versionOf("v4-gate"), "decisions-bridge-v4-gate");
    }

    private static JsonObject move(String chosen, double cast, double land, double pass) {
        JsonObject c = new JsonObject();
        c.addProperty("type", "choice");
        c.addProperty("choice", chosen);
        JsonObject p = new JsonObject();
        p.addProperty("cast_lava_spike", cast);
        p.addProperty("play_land_mountain", land);
        p.addProperty("pass", pass);
        c.add("probabilities", p);
        JsonObject a = new JsonObject();
        a.add("move", c);
        return a;
    }

    /** v4-passcut: PASS at the `pass` cut or above, else Jev's likeliest action, whatever its top key. */
    @Test
    public void thePassCutCalibratesJevsOwnProbabilityOfPass() {
        DecisionsBridge.Composed c = JevAsk.compose(MENU, JevAsk.Config.defaults(), "v4-passcut");
        Assert.assertEquals(c.read.apply(move("cast_lava_spike", 0.6, 0.25, 0.15)), args(3), "0.15 >= 0.12: PASS");
        Assert.assertEquals(c.read.apply(move("pass", 0.2, 0.7, 0.1)), args(2), "0.10 < 0.12: the likeliest action");
        Assert.assertEquals(JevAsk.compose(MENU, JevAsk.Config.of(null, "pass=0.2", null), "v4-passcut")
                .read.apply(move("cast_lava_spike", 0.6, 0.25, 0.15)), args(1));
        Assert.assertTrue(JevProbe.row("S", "v4-passcut", "P", MESSAGES, MENU, args(3)).get("reads_back").getAsBoolean());
        Assert.assertEquals(DecisionsBridge.versionOf("v4-passcut"), "decisions-bridge-v4-passcut");
    }
}
