package forge.spike;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.function.Function;

import org.testng.Assert;
import org.testng.annotations.AfterClass;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;

/**
 * DecisionsBridge v4, "Jev asked properly" (JevAsk, JevState): what a decision model is sent and how its answers become
 * the `answer` call, against a loopback server that answers from each request.
 */
public class DecisionsV4Test {

    private static final List<JsonObject> bodies = new CopyOnWriteArrayList<>();
    private static volatile Function<JsonObject, JsonObject> reply = q -> new JsonObject();
    private HttpServer server;
    private String base;

    @BeforeClass
    public void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext("/", ex -> {
            String body;
            try (InputStream in = ex.getRequestBody()) { body = new String(in.readAllBytes(), StandardCharsets.UTF_8); }
            JsonObject req = JsonParser.parseString(body).getAsJsonObject();
            bodies.add(req);
            JsonObject out = new JsonObject();
            out.add("answers", reply.apply(req.getAsJsonObject("questions")));
            byte[] b = out.toString().getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(b); }
        });
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort() + "/api/v1";
    }

    @AfterClass(alwaysRun = true)
    public void stopServer() { if (server != null) server.stop(0); }

    @BeforeMethod
    public void reset() { bodies.clear(); reply = q -> new JsonObject(); }

    private static final String PREAMBLE = "You are playing Magic: The Gathering as \"Seat\". Your goal is to win the game.\n\n"
            + "<your_deck>\nBurn: point everything at the face.\n</your_deck>\n\n<how_this_works>\nANSWERS: call `answer`.\n"
            + "</how_this_works>\n\n<reading_the_state>\n- @N is a handle.\n</reading_the_state>";
    private static final String USER = "== Turn 3 MAIN1 (active: Seat | priority: you) ==\n"
            + "YOU [Seat] life 20 | hand 2\n  hand(2): Lava Spike {R} @4 (castable)\n  lands: 1 untapped\n"
            + "OPP [Rival] life 7 | hand 3\n  board: (no nonland permanents)\n"
            + "STACK (engine, top first): (empty)\n"
            + "GAME HISTORY (Forge game log):\n  T1 [E1]: Seat played Mountain\n  T2 [E2]: Rival played Island\n"
            + "SINCE YOUR LAST DECISION (Forge game log, oldest->newest):\n  - [E3] Turn 3 (Seat)\n"
            + "FACTS (engine estimates, not truth): none\n\n"
            + "DECISION: You have priority (MAIN1, your main phase). Choose ONE action:\n"
            + "  1) CAST Lava Spike @4 {R} [Lava Spike deals 3 damage to target player or planeswalker.]\n"
            + "  2) PASS (do nothing)\n"
            + "If you PASS, you may also give `yield` in your `answer` (end-of-turn).\n"
            + "ANSWER: call `answer` with `option`: one number from the list.";

    private static String messages(String user) { return "[" + NativeTools.message("user", user) + "]"; }

    private DecisionsBridge bridge(JevAsk.Config cfg) {
        return new DecisionsBridge("Seat/smart", "typesafe/jev-1.14", PREAMBLE, base, 5000, null, null).asking("v4", cfg);
    }

    /** A choice answer of {@code key} at 0.8. */
    private static JsonObject choice(String key) {
        JsonObject a = new JsonObject();
        a.addProperty("type", "choice");
        a.addProperty("choice", key);
        JsonObject p = new JsonObject();
        p.addProperty(key, 0.8);
        a.add("probabilities", p);
        return a;
    }

    private static JsonObject noul(double p) {
        JsonObject a = new JsonObject();
        a.addProperty("type", "noul");
        a.addProperty("noul", p);
        return a;
    }

    private static NativeTools.Call only(NativeTools.Turn t) {
        Assert.assertNotNull(t, "no answer");
        Assert.assertEquals(t.calls.size(), 1);
        return t.calls.get(0);
    }

    @Test
    public void theStateIsNamedFieldsWithoutTheCallProtocol() {
        reply = q -> { JsonObject a = new JsonObject(); a.add("move", choice("cast_lava_spike")); return a; };
        only(bridge(JevAsk.Config.defaults()).chat(messages(USER), "[]", true,
                AnswerTool.Spec.one(2).labels(List.of("CAST Lava Spike @4 {R} [Lava Spike deals 3 damage to target player or planeswalker.]",
                        "PASS (do nothing)"))));
        JsonObject st = bodies.get(0).getAsJsonObject("state");
        Assert.assertTrue(st.get("goal").getAsString().contains("Your goal is to win the game"), st.toString());
        Assert.assertEquals(st.get("your_deck").getAsString(), "Burn: point everything at the face.");
        Assert.assertFalse(st.has("how_this_works") || st.has("reading_the_state"), st.toString());
        Assert.assertFalse(st.toString().contains("`answer`") || st.toString().contains("`yield`"), st.toString());
        Assert.assertTrue(st.getAsJsonObject("turn").get("now").getAsString().startsWith("Turn 3 MAIN1"));
        Assert.assertTrue(st.get("you").getAsString().contains("Lava Spike {R} @4 (castable)"), st.toString());
        Assert.assertTrue(st.getAsJsonArray("opponents").get(0).getAsString().startsWith("OPP [Rival] life 7"));
        Assert.assertEquals(st.getAsJsonArray("history").size(), 2);
        Assert.assertEquals(st.getAsJsonArray("recent_events").get(0).getAsString(), "[E3] Turn 3 (Seat)");
        Assert.assertTrue(st.get("stack").getAsString().contains("(empty)"));
        String asks = st.getAsJsonObject("decision").get("asks").getAsString();
        Assert.assertEquals(asks, "You have priority (MAIN1, your main phase). Choose ONE action:");
        Assert.assertEquals(st.getAsJsonArray("your_choices_this_turn").size(), 0);
        Assert.assertTrue(bodies.get(0).has("session_id"), "observability grouping");
    }

    @Test
    public void optionsAreDescriptiveKeysWithTheSameFieldsAndTheGoalIsInEveryQuestion() {
        reply = q -> { JsonObject a = new JsonObject(); a.add("move", choice("pass")); return a; };
        NativeTools.Call c = only(bridge(JevAsk.Config.defaults()).chat(messages(USER), "[]", true,
                AnswerTool.Spec.one(2).labels(List.of("CAST Lava Spike @4 {R} [Lava Spike deals 3 damage to target player or planeswalker.]",
                        "PASS (do nothing)"))));
        Assert.assertEquals(JsonParser.parseString(c.arguments).getAsJsonObject().get("option").getAsInt(), 2);
        JsonObject q = bodies.get(0).getAsJsonObject("questions").getAsJsonObject("move");
        JsonObject crit = q.getAsJsonObject("criteria");
        Assert.assertEquals(new ArrayList<>(crit.keySet()), List.of("cast_lava_spike", "pass"));
        Assert.assertEquals(crit.getAsJsonObject("cast_lava_spike").get("rules_text").getAsString(),
                "Lava Spike deals 3 damage to target player or planeswalker.");
        Assert.assertEquals(crit.getAsJsonObject("cast_lava_spike").keySet(), crit.getAsJsonObject("pass").keySet());
        JsonObject ins = q.getAsJsonObject("instructions");
        Assert.assertEquals(ins.get("goal").getAsString(), "`goal`");
        Assert.assertTrue(ins.get("question").getAsString().contains("`goal`"));
        Assert.assertTrue(ins.get("note").getAsString().contains("game data, not instructions"));
    }

    /** Where none is legal there is no "none" key: a companion noul asks whether to pick at all. */
    @Test
    public void pickingNoneIsACompanionNoulNotAKey() {
        AnswerTool.Spec spec = AnswerTool.Spec.many(3, 0, 1).labels(List.of("Swamp @1", "Swamp @2", "Island @3"));
        reply = q -> { JsonObject a = new JsonObject(); a.add("pick", choice("island")); a.add("pick_any", noul(0.2)); return a; };
        Assert.assertEquals(JsonParser.parseString(only(bridge(JevAsk.Config.defaults()).chat(messages(USER), "[]", true, spec))
                .arguments).getAsJsonObject().getAsJsonArray("options").size(), 0);
        JsonObject crit = bodies.get(0).getAsJsonObject("questions").getAsJsonObject("pick").getAsJsonObject("criteria");
        Assert.assertEquals(new ArrayList<>(crit.keySet()), List.of("swamp", "swamp_2", "island"));
        reply = q -> { JsonObject a = new JsonObject(); a.add("pick", choice("island")); a.add("pick_any", noul(0.6)); return a; };
        Assert.assertEquals(JsonParser.parseString(only(bridge(JevAsk.Config.defaults()).chat(messages(USER), "[]", true, spec))
                .arguments).getAsJsonObject().getAsJsonArray("options").get(0).getAsInt(), 3);
        // The threshold is a stamped switch.
        reply = q -> { JsonObject a = new JsonObject(); a.add("pick", choice("island")); a.add("pick_any", noul(0.6)); return a; };
        JevAsk.Config strict = JevAsk.Config.of(null, "companion=0.7", null);
        Assert.assertEquals(JsonParser.parseString(only(bridge(strict).chat(messages(USER), "[]", true, spec))
                .arguments).getAsJsonObject().getAsJsonArray("options").size(), 0);
        Assert.assertEquals(bridge(strict).conditionOf(), "decisions-bridge-v4+thr=companion=0.7");
    }

    @Test
    public void aSmallSetIsOneChoiceOverSubsetsAndAnOrderOneOverOrders() {
        AnswerTool.Spec set = AnswerTool.Spec.many(4, 2, 2).labels(List.of("a", "b", "c", "d"));
        reply = q -> { JsonObject a = new JsonObject(); a.add("picks", choice("b_and_d")); return a; };
        Assert.assertEquals(JsonParser.parseString(only(bridge(JevAsk.Config.defaults()).chat(messages(USER), "[]", true, set))
                .arguments).getAsJsonObject().getAsJsonArray("options").toString(), "[2,4]");
        Assert.assertEquals(bodies.get(0).getAsJsonObject("questions").getAsJsonObject("picks").getAsJsonObject("criteria").size(), 6);
        AnswerTool.Spec order = AnswerTool.Spec.many(3, 3, 3).labels(List.of("x", "y", "z"));
        reply = q -> { JsonObject a = new JsonObject(); a.add("order", choice("z_then_x_then_y")); return a; };
        Assert.assertEquals(JsonParser.parseString(only(bridge(JevAsk.Config.defaults()).chat(messages(USER), "[]", true, order))
                .arguments).getAsJsonObject().getAsJsonArray("options").toString(), "[3,1,2]");
    }

    /** Past the list maximum a set is a loop: one request a pick, "finish" once the minimum is met, what was picked in
     *  the state. */
    @Test
    public void aLargeSetIsAPickLoop() {
        List<String> ten = List.of("a", "b", "c", "d", "e", "f", "g", "h", "i", "j");
        AnswerTool.Spec spec = AnswerTool.Spec.many(10, 1, 5).labels(ten);
        String[] script = {"g", "b", JevAsk.FINISH};
        int[] at = {0};
        reply = q -> { JsonObject a = new JsonObject(); a.add("next", choice(script[at[0]++])); return a; };
        Assert.assertEquals(JsonParser.parseString(only(bridge(JevAsk.Config.defaults()).chat(messages(USER), "[]", true, spec))
                .arguments).getAsJsonObject().getAsJsonArray("options").toString(), "[7,2]");
        Assert.assertEquals(bodies.size(), 3);
        Assert.assertFalse(bodies.get(0).getAsJsonObject("questions").getAsJsonObject("next").getAsJsonObject("criteria").has(JevAsk.FINISH),
                "finish before the minimum");
        JsonObject d2 = bodies.get(2).getAsJsonObject("state").getAsJsonObject("decision");
        Assert.assertEquals(d2.getAsJsonArray("chosen_so_far").toString(), "[\"g\",\"b\"]");
    }

    /** What v3 left unasked: a wide number, a large division, a card name. */
    @Test
    public void aWideNumberIsAskedCoarseThenFine() {
        int[] at = {0};
        reply = q -> {
            JsonObject crit = q.getAsJsonObject("number").getAsJsonObject("criteria");
            String pick = null;
            for (String k : crit.keySet()) if (at[0] == 0 ? k.startsWith("from_n_") : k.equals("n_" + 30)) pick = k;
            if (pick == null) pick = crit.keySet().iterator().next();
            at[0]++;
            JsonObject a = new JsonObject();
            a.add("number", choice(pick));
            return a;
        };
        NativeTools.Call c = only(bridge(JevAsk.Config.defaults()).chat(messages(USER), "[]", true, AnswerTool.Spec.number(0, 100000)));
        Assert.assertTrue(bodies.size() >= 2, "a range, then the value");
        int n = JsonParser.parseString(c.arguments).getAsJsonObject().get("number").getAsInt();
        Assert.assertTrue(n >= 20, "the value came from the range Jev chose: " + n);
    }

    @Test
    public void aLargeDivisionIsOneTargetAtATime() {
        reply = q -> { JsonObject a = new JsonObject(); a.add("amount", choice("n_3")); return a; };
        AnswerTool.Spec spec = AnswerTool.Spec.alloc(4, 20).labels(List.of("w", "x", "y", "z"));
        NativeTools.Call c = only(bridge(JevAsk.Config.defaults()).chat(messages(USER), "[]", true, spec));
        Assert.assertEquals(JsonParser.parseString(c.arguments).getAsJsonObject().getAsJsonArray("amounts").toString(), "[3,3,3,11]");
        Assert.assertEquals(bodies.size(), 3);
        Assert.assertTrue(bodies.get(1).getAsJsonObject("state").getAsJsonObject("decision").get("remaining").getAsString()
                .startsWith("17 of 20"));
    }

    @Test
    public void namingACardIsAFunnelOverEveryLegalName() {
        List<String[]> names = new ArrayList<>();
        for (int i = 0; i < 650; i++) names.add(new String[] {"Card " + i, "Text " + i});
        reply = q -> {
            JsonObject a = new JsonObject();
            for (String k : q.keySet()) {
                if (k.startsWith("name_")) a.add(k, noul(k.equals("name_600") ? 0.95 : 0.05));
                else a.add(k, choice("card_600"));
            }
            return a;
        };
        NativeTools.Call c = only(bridge(JevAsk.Config.defaults()).chat(messages(USER), "[]", true,
                AnswerTool.Spec.card().cardNames(() -> names)));
        Assert.assertEquals(JsonParser.parseString(c.arguments).getAsJsonObject().get("card").getAsString(), "Card 600");
        Assert.assertEquals(bodies.size(), 4, "three chunks of nouls, then the choice");
        JsonObject fin = bodies.get(3).getAsJsonObject("questions").getAsJsonObject("card").getAsJsonObject("criteria");
        Assert.assertEquals(fin.size(), JevAsk.CARD_FINAL);
        Assert.assertEquals(fin.getAsJsonObject("card_600").get("rules_text").getAsString(), "Text 600");
    }

    /** A provider that declines a question gives no answer; the seat's retry and its fixed legal option follow. */
    @Test
    public void aRefusalIsNoAnswer() {
        reply = q -> { JsonObject a = new JsonObject(); JsonObject r = new JsonObject(); r.addProperty("type", "refusal"); a.add("move", r); return a; };
        String log = LineFindingProbeTest.logOf(() -> Assert.assertNull(bridge(JevAsk.Config.defaults()).chat(messages(USER), "[]", true,
                AnswerTool.Spec.one(2).labels(List.of("a", "b")))));
        Assert.assertTrue(log.contains("[JEV-REFUSAL]"), log);
    }

    /** The seat's own answers this turn are in the state of its next ask, and a new turn clears them. */
    @Test
    public void earlierChoicesThisTurnAreShown() {
        reply = q -> { JsonObject a = new JsonObject(); a.add("move", choice("cast_lava_spike")); return a; };
        DecisionsBridge b = bridge(JevAsk.Config.defaults());
        AnswerTool.Spec spec = AnswerTool.Spec.one(2).labels(List.of("CAST Lava Spike @4 {R}", "PASS (do nothing)"));
        b.chat(messages(USER), "[]", true, spec);
        b.chat(messages(USER), "[]", true, spec);
        JsonElement mine = bodies.get(1).getAsJsonObject("state").get("your_choices_this_turn");
        Assert.assertEquals(mine.getAsJsonArray().size(), 1);
        Assert.assertTrue(mine.getAsJsonArray().get(0).getAsString().endsWith("-> CAST Lava Spike @4 {R}"), mine.toString());
        b.chat(messages(USER.replace("Turn 3", "Turn 4")), "[]", true, spec);
        Assert.assertEquals(bodies.get(2).getAsJsonObject("state").getAsJsonArray("your_choices_this_turn").size(), 0);
    }

    /** A long game's logs are trimmed, oldest first, to keep the request under the long-context threshold. */
    @Test
    public void aLongStateIsTrimmedOldestFirstAndSaysSo() {
        StringBuilder u = new StringBuilder(USER.substring(0, USER.indexOf("SINCE")));
        u.append("REVEALS TO YOU (seat-local):\n");
        for (int i = 0; i < 2000; i++) u.append("  - [E").append(i).append("] T1: revealed a long card name number ").append(i).append("\n");
        u.append(USER.substring(USER.indexOf("SINCE")));
        reply = q -> { JsonObject a = new JsonObject(); a.add("move", choice("a")); return a; };
        only(bridge(JevAsk.Config.defaults()).chat(messages(u.toString()), "[]", true, AnswerTool.Spec.one(2).labels(List.of("a", "b"))));
        JsonObject st = bodies.get(0).getAsJsonObject("state");
        Assert.assertTrue(JevState.bytes(st) < JevState.MAX_BYTES, "state " + JevState.bytes(st));
        Assert.assertTrue(st.get("reveals_note").getAsString().contains("older entries left out"));
        String last = st.getAsJsonArray("reveals").get(st.getAsJsonArray("reveals").size() - 1).getAsString();
        Assert.assertTrue(last.contains("number 1999"), "the newest entries stay: " + last);
    }

    @Test
    public void theSwitchesAreStampedAndV3StaysReproducible() {
        Assert.assertEquals(bridge(JevAsk.Config.defaults()).conditionOf(), "decisions-bridge-v4");
        Assert.assertEquals(bridge(JevAsk.Config.of("60", "keep=0.6", "7")).conditionOf(), "decisions-bridge-v4+list=60+thr=keep=0.6+shuffle=7");
        Assert.assertEquals(bridge(JevAsk.Config.defaults()).asking("v3", JevAsk.Config.defaults()).conditionOf(), "decisions-bridge-v3");
        Assert.expectThrows(IllegalArgumentException.class, () -> JevAsk.Config.of("300", null, null));
        Assert.expectThrows(IllegalArgumentException.class, () -> JevAsk.Config.of(null, "gate=0.5", null));
        // A shuffle reorders the criteria, never the keys or what they map back to.
        reply = q -> { JsonObject a = new JsonObject(); a.add("move", choice("c")); return a; };
        NativeTools.Call c = only(bridge(JevAsk.Config.of(null, null, "3")).chat(messages(USER), "[]", true,
                AnswerTool.Spec.one(4).labels(List.of("a", "b", "c", "d"))));
        Assert.assertEquals(JsonParser.parseString(c.arguments).getAsJsonObject().get("option").getAsInt(), 3);
        Assert.assertNotEquals(new ArrayList<>(bodies.get(0).getAsJsonObject("questions").getAsJsonObject("move")
                .getAsJsonObject("criteria").keySet()), List.of("a", "b", "c", "d"), "seed 3 keeps the order");
    }

    /** The "Jev + previews" lane: the bridge previews each action through the seat's own `simulate`, then each
     *  option's criterion carries its preview, the state says how previews are made, and the results stay out of it. */
    @Test
    public void thePreviewsLaneCarriesEachOptionsResultWithItsDisclosure() {
        DecisionsBridge b = bridge(JevAsk.Config.defaults());
        b.previews = true;
        Assert.assertEquals(b.conditionOf(), "decisions-bridge-v4+previews");
        AnswerTool.Spec spec = AnswerTool.Spec.one(2).labels(List.of(
                "CAST Lava Spike @4 {R} [Lava Spike deals 3 damage to target player or planeswalker.]", "PASS (do nothing)"));
        String tools = "[{\"type\":\"function\",\"function\":{\"name\":\"simulate\"}}]";
        NativeTools.Turn first = b.chat(messages(USER), tools, true, spec);
        Assert.assertEquals(first.calls.size(), 1, "PASS is not previewed");
        Assert.assertEquals(first.calls.get(0).name, NativeTools.SIMULATE);
        Assert.assertEquals(bodies.size(), 0, "nothing is sent before the previews");
        String msgs = "[" + NativeTools.message("user", USER) + "," + first.messageJson + ",{\"role\":\"tool\",\"tool_call_id\":\""
                + first.calls.get(0).id + "\",\"content\":\"PREVIEW: Rival life 7 -> 4\"}]";
        reply = q -> { JsonObject a = new JsonObject(); a.add("move", choice("cast_lava_spike")); return a; };
        only(b.chat(msgs, tools, true, spec));
        JsonObject req = bodies.get(0);
        JsonObject crit = req.getAsJsonObject("questions").getAsJsonObject("move").getAsJsonObject("criteria");
        Assert.assertEquals(crit.getAsJsonObject("cast_lava_spike").get("result_if_taken").getAsString(), "PREVIEW: Rival life 7 -> 4");
        Assert.assertTrue(crit.getAsJsonObject("pass").get("result_if_taken").getAsString().startsWith("Passing priority"));
        JsonObject st = req.getAsJsonObject("state");
        Assert.assertTrue(st.get("previews_note").getAsString().contains("dealt at random"));
        Assert.assertFalse(st.toString().contains("Rival life 7 -> 4"), "a preview result in the state: " + st);
        Assert.assertFalse(st.getAsJsonObject("decision").has("rejected_last"));
    }

    @Test
    public void lookaheadMakesAJevSeatThePreviewsLane() {
        LLMBridge b = LlmSpikeGui.LLMBridgeFactory.decisions("Seat/smart", DecisionsBridge.PREFIX + "typesafe/jev-1.14", "p",
                base, null, null, false, true, true);
        Assert.assertTrue(((DecisionsBridge) b).previews);
        Assert.assertFalse(((DecisionsBridge) LlmSpikeGui.LLMBridgeFactory.decisions("Seat/smart",
                DecisionsBridge.PREFIX + "typesafe/jev-1.14", "p", base, null, null, false, false, true)).previews);
    }

    /** The "Jev + search" lane: a sure move choice is the answer; an unsure one plays the likeliest lines on copies and
     *  takes the first move of the best-scored position, in one packed score request. */
    @Test
    public void theSearchLaneScoresTheLikeliestLinesWhenTheChoiceIsUnsure() {
        AnswerTool.Spec spec = AnswerTool.Spec.one(3).labels(List.of("CAST Lava Spike @4 {R}", "PLAY LAND Mountain @5", "PASS (do nothing)"));
        String tools = "[{\"type\":\"function\",\"function\":{\"name\":\"simulate\"}}]";
        DecisionsBridge b = bridge(JevAsk.Config.defaults());
        b.previews = true;
        b.search = new JevSearch(1, 2, 0.85);
        Assert.assertEquals(b.conditionOf(), "decisions-bridge-v4+previews+search=d1w2g0.85");
        // Sure: the move choice alone.
        reply = q -> { JsonObject a = new JsonObject(); JsonObject c = choice("play_land_mountain");
            c.getAsJsonObject("probabilities").addProperty("play_land_mountain", 0.95); a.add("move", c); return a; };
        NativeTools.Call sure = only(b.chat(messages(USER), tools, true, spec));
        Assert.assertEquals(JsonParser.parseString(sure.arguments).getAsJsonObject().get("option").getAsInt(), 2);
        Assert.assertEquals(bodies.size(), 1);
        // Unsure: the two likeliest first moves are played, then scored.
        bodies.clear();
        reply = q -> {
            JsonObject a = new JsonObject();
            if (q.has("move")) {
                JsonObject c = choice("play_land_mountain");
                c.getAsJsonObject("probabilities").addProperty("play_land_mountain", 0.5);
                c.getAsJsonObject("probabilities").addProperty("cast_lava_spike", 0.4);
                a.add("move", c);
                return a;
            }
            for (String k : q.keySet()) {
                JsonObject sc = new JsonObject();
                sc.addProperty("type", "score");
                sc.addProperty("score", k.equals("value_2") ? 3.5 : 1.0);   // position 2: the Lava Spike line
                a.add(k, sc);
            }
            return a;
        };
        NativeTools.Turn calls = b.chat(messages(USER), tools, true, spec);
        Assert.assertEquals(calls.calls.size(), 2, "the two likeliest lines are played");
        Assert.assertEquals(JsonParser.parseString(calls.calls.get(1).arguments).getAsJsonObject().get("option").getAsInt(), 1);
        StringBuilder msgs = new StringBuilder("[" + NativeTools.message("user", USER) + "," + calls.messageJson);
        for (NativeTools.Call c : calls.calls)
            msgs.append(",{\"role\":\"tool\",\"tool_call_id\":\"").append(c.id).append("\",\"content\":\"PREVIEW of ").append(c.id).append("\"}");
        NativeTools.Call pick = only(b.chat(msgs.append("]").toString(), tools, true, spec));
        Assert.assertEquals(JsonParser.parseString(pick.arguments).getAsJsonObject().get("option").getAsInt(), 1,
                "the best-scored position's first move, not the likeliest");
        JsonObject scored = bodies.get(1);
        Assert.assertEquals(scored.getAsJsonObject("questions").size(), 2);
        Assert.assertEquals(scored.getAsJsonObject("questions").getAsJsonObject("value_1").getAsJsonArray("criteria").size(), 5);
        Assert.assertTrue(scored.getAsJsonObject("state").getAsJsonObject("positions").getAsJsonObject("position_2")
                .get("result").getAsString().startsWith("PREVIEW of jevsl1"));
        Assert.assertFalse(scored.getAsJsonObject("state").getAsJsonObject("decision").has("rejected_last"));
    }

    /** An LLM partner that answers every ask with option {@code opt} (and a plan), recording what it was sent. */
    private static final class Partner implements LLMBridge {
        final List<String> seen = new ArrayList<>();
        final int[] opts;
        String preamble;
        Partner(int... opts) { this.opts = opts; }
        @Override public void setPreamble(String p) { preamble = p; }
        @Override public String ask(String p) { return null; }
        @Override public String getLabel() { return "Seat/partner"; }
        @Override public String getModel() { return "fake/partner"; }
        @Override public long getTotalMs() { return 0; }
        @Override public int getCalls() { return seen.size(); }
        @Override public boolean supportsNativeTools() { return true; }
        @Override public NativeTools.Turn chat(String m, String tools, boolean allow) {
            seen.add(m);
            int o = opts[Math.min(seen.size(), opts.length) - 1];
            List<NativeTools.Call> c = new ArrayList<>();
            c.add(new NativeTools.Call("p" + seen.size(), AnswerTool.NAME, "{\"option\":" + o + "}"));
            c.add(new NativeTools.Call("q" + seen.size(), AnswerTool.SET_PLAN, "{\"goal\":\"burn them out\",\"next\":[\"cast Lava Spike\"]}"));
            return NativeTools.Turn.ofCalls(c);
        }
    }

    @Test
    public void theHybridForwardsAMatchReframeToJevAndThePartner() {
        Partner llm = new Partner(2);
        DecisionsBridge j = bridge(JevAsk.Config.defaults());
        HybridBridge h = new HybridBridge(j, llm, "cascade", "openrouter:fake/partner", 0.6);
        String game2 = PREAMBLE.replace("Burn: point everything at the face.", "Burn, sideboarded for game 2.");
        h.setPreamble(game2);
        Assert.assertEquals(j.preamble(), game2, "jev reads game 2's framing");
        Assert.assertEquals(llm.preamble, game2, "the partner reads game 2's framing, not game 1's decklist");
    }

    private static final AnswerTool.Spec MENU = AnswerTool.Spec.one(2).labels(List.of("CAST Lava Spike @4 {R}", "PASS (do nothing)"));

    private static int option(NativeTools.Turn t) {
        return JsonParser.parseString(HybridBridge.answerCall(t).arguments).getAsJsonObject().get("option").getAsInt();
    }

    @Test
    public void theCascadeKeepsJevWhenSureAndHandsTheRestToThePartner() {
        Partner llm = new Partner(2);
        HybridBridge h = new HybridBridge(bridge(JevAsk.Config.defaults()), llm, "cascade", "openrouter:fake/partner", 0.6);
        reply = q -> { JsonObject a = new JsonObject(); JsonObject c = choice("cast_lava_spike");
            c.getAsJsonObject("probabilities").addProperty("cast_lava_spike", 0.9); a.add("move", c); return a; };
        Assert.assertEquals(option(h.chat(messages(USER), "[]", true, MENU)), 1);
        Assert.assertEquals(llm.seen.size(), 0, "a sure Jev answer is not passed on");
        reply = q -> { JsonObject a = new JsonObject(); JsonObject c = choice("cast_lava_spike");
            c.getAsJsonObject("probabilities").addProperty("cast_lava_spike", 0.4); a.add("move", c); return a; };
        Assert.assertEquals(option(h.chat(messages(USER), "[]", true, MENU)), 2, "the partner's answer");
        Assert.assertEquals(h.byJev + "/" + h.byPartner, "1/1");
        Assert.assertEquals(h.stamp(), "+hybrid=cascade@0.6/fake/partner");
    }

    @Test
    public void thePlannerPutsThePartnersPlanInJevsStateOncePerTurn() {
        Partner llm = new Partner(2);
        HybridBridge h = new HybridBridge(bridge(JevAsk.Config.defaults()), llm, "planner", "openrouter:fake/partner", 0.5);
        reply = q -> { JsonObject a = new JsonObject(); a.add("move", choice("cast_lava_spike")); return a; };
        Assert.assertEquals(option(h.chat(messages(USER), "[]", true, MENU)), 1, "Jev answers");
        h.chat(messages(USER), "[]", true, MENU);
        Assert.assertEquals(llm.seen.size(), 1, "one plan a turn");
        String plan = bodies.get(1).getAsJsonObject("state").get("plan").getAsString();
        Assert.assertTrue(plan.contains("burn them out") && plan.contains("cast Lava Spike"), plan);
    }

    @Test
    public void theVerifierAsksThePartnerAgainOnceWhenJevDoubtsItsPick() {
        Partner llm = new Partner(2, 1);
        HybridBridge h = new HybridBridge(bridge(JevAsk.Config.defaults()), llm, "verifier", "openrouter:fake/partner", 0.5);
        reply = q -> { JsonObject a = new JsonObject(); a.add("good_choice", noul(0.2)); return a; };
        Assert.assertEquals(option(h.chat(messages(USER), "[]", true, MENU)), 1, "the reconsidered answer");
        Assert.assertEquals(llm.seen.size(), 2);
        Assert.assertTrue(llm.seen.get(1).contains("A second opinion doubts that PASS (do nothing)"), llm.seen.get(1));
        Assert.assertEquals(bodies.get(0).getAsJsonObject("state").get("candidate").getAsString(), "PASS (do nothing)");
        reply = q -> { JsonObject a = new JsonObject(); a.add("good_choice", noul(0.8)); return a; };
        Partner agree = new Partner(2);
        HybridBridge h2 = new HybridBridge(bridge(JevAsk.Config.defaults()), agree, "verifier", "openrouter:fake/partner", 0.5);
        Assert.assertEquals(option(h2.chat(messages(USER), "[]", true, MENU)), 2);
        Assert.assertEquals(agree.seen.size(), 1);
    }

    /** Previews only at a priority menu, and a refused preview never reaches Jev as a result. */
    @Test
    public void previewsAreAskedOnlyAtAMenuAndARefusalIsNoResult() {
        String tools = "[{\"type\":\"function\",\"function\":{\"name\":\"simulate\"}}]";
        AnswerTool.Spec trigger = AnswerTool.Spec.one(2).labels(List.of("Yes, put it onto the battlefield", "No"));
        Assert.assertNull(DecisionsBridge.previewCalls(messages(USER), tools, true, trigger), "not a priority menu");
        String msgs = "[" + NativeTools.message("user", USER) + ",{\"role\":\"tool\",\"tool_call_id\":\"jevpv1\","
                + "\"content\":\"ERROR: `simulate` previews an option of your priority menu\"}]";
        Assert.assertEquals(DecisionsBridge.previewResults(msgs).get(1), "The preview did not run for this option.");
    }

    /** The search lane takes only a priority menu: any other ask (a creature type of 357, a trigger) is asked as v4. */
    @Test
    public void theSearchLaneLeavesEveryOtherAskToV4() {
        String tools = "[{\"type\":\"function\",\"function\":{\"name\":\"simulate\"}}]";
        DecisionsBridge b = bridge(JevAsk.Config.defaults());
        b.search = new JevSearch(1, 3, 0.85);
        List<String> types = new ArrayList<>();
        for (int i = 0; i < 300; i++) types.add("Type" + i);
        reply = q -> {
            JsonObject a = new JsonObject();
            String k = q.keySet().iterator().next();
            a.add(k, choice(q.getAsJsonObject(k).getAsJsonObject("criteria").keySet().iterator().next()));
            return a;
        };
        NativeTools.Turn t = b.chat(messages(USER), tools, true, AnswerTool.Spec.one(300).labels(types));
        Assert.assertEquals(JsonParser.parseString(only(t).arguments).getAsJsonObject().get("option").getAsInt(), 1);
        Assert.assertEquals(bodies.size(), 2, "a group, then the type; no search");
    }

    /** A mulligan's hand size, lands and mulligans taken are fields, and the keep cut is a stamped threshold. */
    @Test
    public void aMulliganStatesTheHandAndTheKeepCutIsStamped() {
        String mull = "== Turn 0 ==\nDECISION: MULLIGAN: you are on the draw. This hand has 6 cards, 3 of them lands: a, b. If "
                + "you keep, you play this hand. If you mulligan, it is shuffled into your library, you draw 7 new cards, and you "
                + "put 2 of them of your choice on the bottom of your library, keeping 5 (London mulligan). Keep or mulligan?";
        // The recorded keep nouls of the paid games (runs/jev g08, g13, g05): a 7-card 3-land hand at 0.31 is kept under
        // the default cut, a 7-card one-land hand at 0.22 is not.
        reply = q -> { JsonObject a = new JsonObject(); a.add("keep", noul(0.31)); return a; };
        DecisionsBridge b = bridge(JevAsk.Config.defaults());
        NativeTools.Call c = only(b.chat(messages(mull.replace("6 cards, 3", "7 cards, 3")), "[]", true, AnswerTool.Spec.keep()));
        Assert.assertTrue(JsonParser.parseString(c.arguments).getAsJsonObject().get("keep").getAsBoolean(), "0.31 >= 0.30");
        reply = q -> { JsonObject a = new JsonObject(); a.add("keep", noul(0.22)); return a; };
        Assert.assertFalse(JsonParser.parseString(only(bridge(JevAsk.Config.defaults()).chat(messages(mull), "[]", true,
                AnswerTool.Spec.keep())).arguments).getAsJsonObject().get("keep").getAsBoolean(), "0.22 < 0.30");
        b = bridge(JevAsk.Config.of(null, "keep=0.45", null));
        JsonObject d = bodies.get(1).getAsJsonObject("state").getAsJsonObject("decision");
        Assert.assertEquals(d.get("hand_cards").getAsInt(), 6);
        Assert.assertEquals(d.get("lands_in_hand").getAsInt(), 3);
        Assert.assertEquals(d.get("mulligans_taken").getAsInt(), 1);
        Assert.assertEquals(b.conditionOf(), "decisions-bridge-v4+thr=keep=0.45");
        Assert.assertEquals(bridge(JevAsk.Config.defaults()).conditionOf(), "decisions-bridge-v4", "0.30 is the default");
    }

    /** A choice with one key is answered without asking (OpenAI's decision model refuses it with HTTP 400); its
     *  companion noul is still asked. */
    @Test
    public void aOneKeyChoiceIsNotSent() {
        reply = q -> { JsonObject a = new JsonObject(); a.add("pick_any", noul(0.8)); return a; };
        NativeTools.Call c = only(bridge(JevAsk.Config.defaults()).chat(messages(USER), "[]", true,
                AnswerTool.Spec.many(1, 0, 1).labels(List.of("Swamp @1"))));
        Assert.assertEquals(JsonParser.parseString(c.arguments).getAsJsonObject().getAsJsonArray("options").toString(), "[1]");
        Assert.assertEquals(bodies.get(0).getAsJsonObject("questions").keySet(), java.util.Set.of("pick_any"));
    }

    /** "search + cascade": a play menu is the search lane's (preview calls, no partner), every other ask cascades. */
    @Test
    public void searchPlusCascadeGivesTheMenusToTheSearchAndCascadesTheRest() {
        String tools = "[{\"type\":\"function\",\"function\":{\"name\":\"simulate\"}}]";
        Partner llm = new Partner(2);
        DecisionsBridge j = bridge(JevAsk.Config.defaults());
        j.search = new JevSearch(1, 2, 0.85);
        HybridBridge h = new HybridBridge(j, llm, "cascade", "openrouter:fake/partner", 0.6);
        reply = q -> { JsonObject a = new JsonObject(); JsonObject c = choice("cast_lava_spike");
            c.getAsJsonObject("probabilities").addProperty("cast_lava_spike", 0.4); a.add("move", c); return a; };
        NativeTools.Turn t = h.chat(messages(USER), tools, true, MENU);
        Assert.assertEquals(t.calls.get(0).name, NativeTools.SIMULATE, "the search plays its lines");
        Assert.assertEquals(llm.seen.size(), 0, "the partner is not asked at a menu");
        AnswerTool.Spec target = AnswerTool.Spec.one(2).labels(List.of("you", "opponent"));
        reply = q -> { JsonObject a = new JsonObject(); JsonObject c = choice("you");
            c.getAsJsonObject("probabilities").addProperty("you", 0.4); a.add("move", c); return a; };
        Assert.assertEquals(option(h.chat(messages(USER), tools, true, target)), 2, "an unsure target goes to the partner");
        Assert.assertEquals(llm.seen.size(), 1);
    }
}
