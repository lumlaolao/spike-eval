package forge.spike;

import java.util.List;
import java.util.Map;

import org.testng.Assert;
import org.testng.annotations.Test;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/**
 * The offline probe set's labels (eval/jev_probe.py): for every kind of decision, the answers a probe row says each
 * question must give are the ones that, read back by the bridge, make exactly the line's move. A label that read back
 * to another move would score Jev against the wrong answer.
 */
public class JevProbeTest {

    private static final String MESSAGES = "[" + NativeTools.message("user",
            "== Turn 3 MAIN1 ==\nDECISION: Choose ONE action:\n  1) CAST Lava Spike\n  2) PASS") + "]";

    /** The answers a decision model would give to match {@code expected}: the expected key with probability 0.9, a
     *  noul at 0.9 for yes and 0.1 for no. */
    private static JsonObject answersFor(JsonObject questions, JsonObject expected) {
        JsonObject a = new JsonObject();
        for (Map.Entry<String, JsonElement> e : expected.entrySet()) {
            String type = questions.getAsJsonObject(e.getKey()).get("type").getAsString();
            JsonObject ans = new JsonObject();
            ans.addProperty("type", type);
            if ("choice".equals(type)) {
                ans.addProperty("choice", e.getValue().getAsString());
                JsonObject probs = new JsonObject();
                probs.addProperty(e.getValue().getAsString(), 0.9);
                ans.add("probabilities", probs);
            } else {
                ans.addProperty("noul", e.getValue().getAsBoolean() ? 0.9 : 0.1);
            }
            a.add(e.getKey(), ans);
        }
        return a;
    }

    /** The row's single request reads back, through the bridge's own reader, to the line's arguments. */
    private static void roundTrips(AnswerTool.Spec spec, String args) {
        JsonObject a = JsonParser.parseString(args).getAsJsonObject();
        JsonObject row = JevProbe.row("Solver", "v3", "PREAMBLE", MESSAGES, spec, a);
        Assert.assertFalse(row.has("refusal"), row.toString());
        Assert.assertEquals(row.get("bridge_version").getAsString(), DecisionsBridge.VERSION);
        Assert.assertEquals(row.get("kind").getAsString(), spec.kind.name());
        Assert.assertEquals(row.get("decision").getAsString(), "DECISION: Choose ONE action:");
        JsonObject req = row.getAsJsonArray("requests").get(0).getAsJsonObject();
        Assert.assertTrue(req.get("expected").isJsonObject(), "no label for " + args + ": " + row);
        JsonObject expected = req.getAsJsonObject("expected");
        Assert.assertEquals(expected.keySet(), req.getAsJsonObject("questions").keySet(), "a question without a label");
        DecisionsBridge.Composed c = DecisionsBridge.compose(spec);
        Assert.assertEquals(c.read.apply(answersFor(req.getAsJsonObject("questions"), expected)), a, row.toString());
        Assert.assertTrue(req.getAsJsonObject("state").get("game").getAsString().startsWith("PREAMBLE"));
    }

    @Test
    public void everyKindsLabelReadsBackToTheLinesMove() {
        roundTrips(AnswerTool.Spec.one(3).labels(List.of("a", "b", "c")), "{\"option\":2}");
        roundTrips(AnswerTool.Spec.many(3, 0, 1).labels(List.of("a", "b", "c")), "{\"options\":[]}");
        roundTrips(AnswerTool.Spec.many(3, 1, 1).labels(List.of("a", "b", "c")), "{\"options\":[3]}");
        roundTrips(AnswerTool.Spec.many(4, 2, 2).labels(List.of("a", "b", "c", "d")), "{\"options\":[2,4]}");
        roundTrips(AnswerTool.Spec.repeat(2, 1, 3).labels(List.of("a", "b")), "{\"options\":[1,2,2]}");
        roundTrips(AnswerTool.Spec.keep(), "{\"keep\":false}");
        roundTrips(AnswerTool.Spec.number(0, 5), "{\"number\":4}");
        roundTrips(AnswerTool.Spec.blocks(List.of("Bear", "Wall"), List.of("Goblin", "Ogre")),
                "{\"blocks\":[{\"blocker\":2,\"attacker\":1}]}");
        roundTrips(AnswerTool.Spec.blocks(List.of("Bear"), List.of("Goblin", "Ogre"), List.of(2)),
                "{\"blocks\":[{\"blocker\":1,\"attacker\":1},{\"blocker\":1,\"attacker\":2}]}");
        roundTrips(AnswerTool.Spec.alloc(2, 3).labels(List.of("Bear", "Ogre")), "{\"amounts\":[1,2]}");
    }

    /** A decision the bridge does not ask is still a row, with the reason, so the report counts it. */
    @Test
    public void anUnaskedDecisionIsARowWithItsReason() {
        JsonObject row = JevProbe.row("Solver", "v3", "P", MESSAGES, AnswerTool.Spec.card(),
                JsonParser.parseString("{\"card\":\"Island\"}").getAsJsonObject());
        Assert.assertTrue(row.get("refusal").getAsString().contains("naming a card"), row.toString());
        Assert.assertFalse(row.has("requests"));
    }

    @Test
    public void theVariantsAreNamedAndAnUnknownOneIsRefused() {
        Assert.assertEquals(JevProbe.variants(null), DecisionsBridge.VARIANTS);
        Assert.assertEquals(JevProbe.variants(" v3 ,"), List.of("v3"));
        Assert.expectThrows(IllegalArgumentException.class, () -> JevProbe.variants("v9"));
        Assert.assertFalse(JevProbe.ON, "the probe is off unless JEV_PROBE_OUT is set");
    }
}
