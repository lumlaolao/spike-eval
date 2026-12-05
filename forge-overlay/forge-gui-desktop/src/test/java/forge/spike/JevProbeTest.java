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

    /** Under every variant, the row's requests, answered as its labels say, read back through the bridge's own reader
     *  to the line's arguments; v3's single request is also read back by hand. */
    private static void roundTrips(AnswerTool.Spec spec, String args) {
        JsonObject a = JsonParser.parseString(args).getAsJsonObject();
        for (String v : DecisionsBridge.VARIANTS) {
            JsonObject row = JevProbe.row("Solver", v, "PREAMBLE", MESSAGES, spec, a);
            Assert.assertFalse(row.has("refusal"), row.toString());
            Assert.assertEquals(row.get("bridge_version").getAsString(), DecisionsBridge.versionOf(v));
            Assert.assertEquals(row.get("kind").getAsString(), spec.kind.name());
            Assert.assertEquals(row.get("decision").getAsString(), "DECISION: Choose ONE action:");
            Assert.assertTrue(row.get("reads_back").getAsBoolean(), v + " " + args + " does not read back: " + row);
            for (JsonElement r : row.getAsJsonArray("requests")) {
                JsonObject req = r.getAsJsonObject();
                Assert.assertTrue(req.get("expected").isJsonObject(), "no label for " + args + ": " + row);
                Assert.assertTrue(req.getAsJsonObject("questions").keySet().containsAll(req.getAsJsonObject("expected").keySet()));
            }
        }
        JsonObject req = JevProbe.row("Solver", "v3", "PREAMBLE", MESSAGES, spec, a).getAsJsonArray("requests").get(0).getAsJsonObject();
        DecisionsBridge.Composed c = DecisionsBridge.compose(spec);
        Assert.assertEquals(c.read.apply(answersFor(req.getAsJsonObject("questions"), req.getAsJsonObject("expected"))), a);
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

    /** What v4 asks and v3 did not, followed request by request down the line's path. */
    @Test
    public void v4sLoopsAndFunnelsReadBackToTheLinesMove() {
        List<String> ten = List.of("a", "b", "c", "d", "e", "f", "g", "h", "i", "j");
        JsonObject a = JsonParser.parseString("{\"options\":[7,2,9]}").getAsJsonObject();
        JsonObject row = JevProbe.row("S", "v4", "P", MESSAGES, AnswerTool.Spec.many(10, 0, 6).labels(ten), a);
        Assert.assertTrue(row.get("reads_back").getAsBoolean(), row.toString());
        Assert.assertEquals(row.getAsJsonArray("requests").size(), 4, "three picks and a finish");
        JsonObject n = JsonParser.parseString("{\"number\":1234}").getAsJsonObject();
        JsonObject num = JevProbe.row("S", "v4", "P", MESSAGES, AnswerTool.Spec.number(0, Integer.MAX_VALUE), n);
        Assert.assertTrue(num.get("reads_back").getAsBoolean(), num.toString());
        JsonObject al = JsonParser.parseString("{\"amounts\":[5,0,7,8]}").getAsJsonObject();
        JsonObject alloc = JevProbe.row("S", "v4", "P", MESSAGES, AnswerTool.Spec.alloc(4, 20).labels(List.of("w", "x", "y", "z")), al);
        Assert.assertTrue(alloc.get("reads_back").getAsBoolean(), alloc.toString());
        Assert.assertEquals(alloc.getAsJsonArray("requests").size(), 3, "one request a target but the last");
        java.util.List<String[]> names = new java.util.ArrayList<>();
        for (int i = 0; i < 700; i++) names.add(new String[] {"Card " + i, "text " + i});
        JsonObject named = JevProbe.row("S", "v4", "P", MESSAGES, AnswerTool.Spec.card().cardNames(() -> names),
                JsonParser.parseString("{\"card\":\"Card 512\"}").getAsJsonObject());
        Assert.assertTrue(named.get("reads_back").getAsBoolean(), "the funnel lost the line's card");
        Assert.assertEquals(named.getAsJsonArray("requests").size(), 4, "three chunks of nouls and the final choice");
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

    /** A one-option decision past the API's 255 keys (a creature type: 357 in a real game, HTTP 422 when sent whole) is
     *  a choice over groups, then within the group; every request stays under the cap. */
    @Test
    public void aMenuPastTheApisKeyCapIsAskedByGroups() {
        java.util.List<String> types = new java.util.ArrayList<>();
        for (int i = 0; i < 357; i++) types.add("Type" + i);
        JsonObject row = JevProbe.row("S", "v4", "P", MESSAGES, AnswerTool.Spec.one(357).labels(types),
                JsonParser.parseString("{\"option\":300}").getAsJsonObject());
        Assert.assertTrue(row.get("reads_back").getAsBoolean(), row.toString());
        Assert.assertEquals(row.getAsJsonArray("requests").size(), 2);
        for (JsonElement r : row.getAsJsonArray("requests"))
            for (java.util.Map.Entry<String, JsonElement> q : r.getAsJsonObject().getAsJsonObject("questions").entrySet())
                Assert.assertTrue(q.getValue().getAsJsonObject().getAsJsonObject("criteria").size() <= JevAsk.API_MAX_KEYS);
    }
}
