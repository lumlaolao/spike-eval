package forge.spike;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import org.testng.Assert;
import org.testng.SkipException;
import org.testng.annotations.AfterClass;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;

/**
 * Native function calling for the seat's tools (NATIVE_TOOLS=1), and the two text-grammar repairs
 * made with it. The fixtures marked "recorded" are replies from runs/lines/ctl that the v1 grammar
 * refused.
 */
@Test(singleThreaded = true)
public class NativeToolsTest {

    private HttpServer server;
    private String base;
    private final List<JsonObject> requests = new ArrayList<>();
    private final List<String> responses = new ArrayList<>();

    @BeforeClass
    public void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext("/v1/chat/completions", ex -> {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            byte[] out;
            synchronized (requests) {
                requests.add(JsonParser.parseString(body).getAsJsonObject());
                out = responses.remove(0).getBytes(StandardCharsets.UTF_8);
            }
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, out.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(out); }
        });
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
    }

    @AfterClass(alwaysRun = true)
    public void stopServer() { if (server != null) server.stop(0); }

    private static String toolCallResponse(String id, String name, String argumentsJson) {
        JsonObject fn = new JsonObject();
        fn.addProperty("name", name);
        fn.addProperty("arguments", argumentsJson);
        JsonObject tc = new JsonObject();
        tc.addProperty("id", id);
        tc.addProperty("type", "function");
        tc.add("function", fn);
        JsonArray tcs = new JsonArray();
        tcs.add(tc);
        JsonObject msg = new JsonObject();
        msg.addProperty("role", "assistant");
        msg.add("content", com.google.gson.JsonNull.INSTANCE);
        msg.addProperty("reasoning", "kept so the provider sees its own thinking again");
        msg.add("tool_calls", tcs);
        return response(msg, "tool_calls");
    }

    private static String textResponse(String content) {
        JsonObject msg = new JsonObject();
        msg.addProperty("role", "assistant");
        msg.addProperty("content", content);
        return response(msg, "stop");
    }

    private static String response(JsonObject msg, String finish) {
        JsonObject choice = new JsonObject();
        choice.add("message", msg);
        choice.addProperty("finish_reason", finish);
        JsonArray choices = new JsonArray();
        choices.add(choice);
        JsonObject usage = new JsonObject();
        usage.addProperty("prompt_tokens", 11);
        usage.addProperty("completion_tokens", 7);
        JsonObject root = new JsonObject();
        root.addProperty("model", "fake/model");
        root.add("choices", choices);
        root.add("usage", usage);
        return root.toString();
    }

    private static NativeTools.Turn turn(String content, NativeTools.Call... calls) {
        JsonObject msg = new JsonObject();
        msg.addProperty("role", "assistant");
        if (content == null) msg.add("content", com.google.gson.JsonNull.INSTANCE); else msg.addProperty("content", content);
        JsonArray tcs = new JsonArray();
        for (NativeTools.Call c : calls) {
            JsonObject fn = new JsonObject();
            fn.addProperty("name", c.name);
            fn.addProperty("arguments", c.arguments);
            JsonObject tc = new JsonObject();
            tc.addProperty("id", c.id);
            tc.add("function", fn);
            tcs.add(tc);
        }
        if (calls.length > 0) msg.add("tool_calls", tcs);
        return new NativeTools.Turn(content, msg.toString(), List.of(calls));
    }

    /** name -> the whole function definition, as JSON text. */
    private static Map<String, String> functionsByName(JsonArray defs) {
        Map<String, String> out = new java.util.LinkedHashMap<>();
        for (JsonElement e : defs) {
            JsonObject f = e.getAsJsonObject().getAsJsonObject("function");
            out.put(f.get("name").getAsString(), f.toString());
        }
        return out;
    }

    private static NativeTools.Call call(String id, String name, String args) { return new NativeTools.Call(id, name, args); }

    /** {@code n} well-formed inspect calls on @from, @from+1, ...; prefixed by {@code first} when non-null. */
    private static NativeTools.Call[] inspects(NativeTools.Call first, int from, int n) {
        List<NativeTools.Call> out = new ArrayList<>();
        if (first != null) out.add(first);
        for (int i = 0; i < n; i++) out.add(call("i" + (from + i), "inspect", "{\"target\":\"@" + (from + i) + "\"}"));
        return out.toArray(new NativeTools.Call[0]);
    }

    private static List<String> handles(int from, int n) {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < n; i++) out.add("@" + (from + i));
        return out;
    }

    // ---- definitions --------------------------------------------------------------------------

    @Test
    public void definitionsMatchTheToolUseSuite() throws IOException {
        String path = System.getProperty("harness.tooluse.json");
        if (path == null) throw new SkipException("-Dharness.tooluse.json not set");
        JsonObject suite = JsonParser.parseString(new String(Files.readAllBytes(Paths.get(path)), StandardCharsets.UTF_8)).getAsJsonObject();
        Assert.assertEquals(suite.get("version").getAsString(), NativeTools.VERSION);
        Map<String, String> java = functionsByName(NativeTools.definitions(true, true, true));
        int n = 0;
        for (JsonElement e : suite.getAsJsonArray("tools")) {
            JsonObject f = e.getAsJsonObject().getAsJsonObject("function");
            String name = f.get("name").getAsString();
            Assert.assertEquals(JsonParser.parseString(java.get(name)), f, name + " differs between NativeTools and tools.json");
            n++;
        }
        Assert.assertEquals(n, java.size(), "a tool exists on one side only");
    }

    @Test
    public void aToolIsOfferedOnlyWhenSomethingIsWiredBehindIt() {
        Assert.assertEquals(new ArrayList<>(functionsByName(NativeTools.definitions(false, false, false)).keySet()),
                List.of("memory_search", "memory_read", "memory_note", NativeTools.REPORT));
        Assert.assertTrue(functionsByName(NativeTools.definitions(true, true, true)).keySet()
                .containsAll(List.of("inspect", "rules_lookup", "simulate")));
    }

    @Test
    public void aCallBecomesTheCanonicalCommandLine() {
        Assert.assertEquals(NativeTools.command("inspect", "{\"target\":\"@41\"}"), "INSPECT @41");
        Assert.assertEquals(NativeTools.command("memory_read", "{\"evidence_id\":3}"), "MEMORY READ 3 0");
        Assert.assertEquals(NativeTools.command("memory_search", "{\"query\":\"Rival's\\nhand\"}"), "MEMORY SEARCH 0 Rival's hand");
        Assert.assertEquals(NativeTools.command("memory_note", "{\"evidence_id\":2,\"note\":\"holds a sweeper\"}"),
                "MEMORY NOTE 2 holds a sweeper");
        Assert.assertEquals(NativeTools.command("rules_lookup", "{\"action\":\"search\",\"query\":\"declare blockers\"}"),
                "RULES SEARCH 0 declare blockers");
        Assert.assertEquals(NativeTools.command("rules_lookup", "{\"action\":\"read\",\"query\":\"509.1a\"}"), "RULES READ 509.1a 0");
        Assert.assertEquals(NativeTools.command("rules_lookup", "{\"action\":\"section\",\"query\":\"509\",\"offset\":1500}"),
                "RULES SECTION 509 1500");
        Assert.assertEquals(NativeTools.command("rules_lookup", "{\"action\":\"toc\"}"), "RULES TOC 0");
        Assert.assertTrue(NativeTools.command("rules_lookup", "{\"query\":\"702.34\"}").startsWith("ERROR: rules_lookup needs `action`"));
        Assert.assertTrue(NativeTools.command("rules_lookup", "{\"action\":\"read\",\"query\":\"two words\"}").startsWith("ERROR:"));
        Assert.assertTrue(NativeTools.command("rules_lookup", "{\"action\":\"term\"}").startsWith("ERROR:"));
        // A Glossary term may be several words (318 of 741): the whole query is the term.
        Assert.assertEquals(NativeTools.command("rules_lookup", "{\"action\":\"term\",\"query\":\"first strike\"}"),
                "RULES TERM first strike 0");
        // Malformed calls are refused before the executor sees them.
        Assert.assertTrue(NativeTools.command("inspect", "{}").startsWith("ERROR:"));
        Assert.assertTrue(NativeTools.command("inspect", "{not json").startsWith("ERROR:"));
        Assert.assertTrue(NativeTools.command("memory_read", "{\"evidence_id\":\"three\"}").startsWith("ERROR:"));
        Assert.assertTrue(NativeTools.command("memory_read", "{\"evidence_id\":1.5}").startsWith("ERROR:"));
        Assert.assertTrue(NativeTools.command("open_library", "{}").startsWith("ERROR: unknown tool"));
        Assert.assertTrue(NativeTools.command(null, "{}").startsWith("ERROR:"));
    }

    // ---- the ask loop -------------------------------------------------------------------------

    @Test
    public void aNativeAskServesTheCallAndReturnsTheAnswer() {
        ContextMemory memory = new ContextMemory();
        memory.setInspector(arg -> "@41 (current): Glasswright Sentinel 2/2\noracle: First strike, deathtouch.");
        List<String> seenMessages = new ArrayList<>();
        List<String> audit = new ArrayList<>();
        List<Boolean> allowed = new ArrayList<>();
        String reply = memory.askNative("DECISION: attack?", (user, messages, tools, allow, round) -> {
            seenMessages.add(messages);
            allowed.add(allow);
            Assert.assertTrue(tools.contains("\"inspect\"") && !tools.contains("\"simulate\"") && !tools.contains("rules_lookup"));
            return round == 0 ? turn(null, call("c1", "inspect", "{\"target\":\"@41\"}")) : turn("CHOICE: 2");
        }, null, (request, result) -> audit.add(request + " => " + result));
        Assert.assertEquals(reply, "CHOICE: 2");
        Assert.assertEquals(allowed, List.of(true, true));
        JsonArray first = JsonParser.parseString(seenMessages.get(0)).getAsJsonArray();
        Assert.assertEquals(first.size(), 1);
        String user = first.get(0).getAsJsonObject().get("content").getAsString();
        Assert.assertTrue(user.startsWith("<archive>\nThis decision is saved as archive entry M1. The archive holds 1 entries"), user);
        Assert.assertTrue(user.contains("Each decision allows " + ContextMemory.TOOLS_PER_ASK + " lookups."), user);
        Assert.assertTrue(user.endsWith("</archive>\n\nDECISION: attack?\n"), "the decision is the last thing in the message: " + user);
        Assert.assertFalse(user.contains("MEMORY TOOLS"), "the text grammar is not sent when tools are native");
        // Round 2 sees: the user turn, the assistant's own call echoed back, and the tool result.
        JsonArray second = JsonParser.parseString(seenMessages.get(1)).getAsJsonArray();
        Assert.assertEquals(second.size(), 3);
        Assert.assertEquals(second.get(1).getAsJsonObject().getAsJsonArray("tool_calls").size(), 1);
        JsonObject result = second.get(2).getAsJsonObject();
        Assert.assertEquals(result.get("role").getAsString(), "tool");
        Assert.assertEquals(result.get("tool_call_id").getAsString(), "c1");
        Assert.assertTrue(result.get("content").getAsString().contains("First strike, deathtouch"));
        Assert.assertEquals(audit.size(), 1);
        Assert.assertTrue(audit.get(0).startsWith("TOOL CALL inspect {\"target\":\"@41\"} => @41 (current)"), audit.get(0));
    }

    @Test
    public void theBudgetIsToolsPerAskExecutedCallsAndAMalformedCallDoesNotSpendIt() {
        ContextMemory memory = new ContextMemory();
        List<String> inspected = new ArrayList<>();
        memory.setInspector(arg -> { inspected.add(arg); return "text of " + arg; });
        List<Boolean> allowed = new ArrayList<>();
        List<String> results = new ArrayList<>();
        String reply = memory.askNative("DECISION", (user, messages, tools, allow, round) -> {
            allowed.add(allow);
            switch (round) {
                // A refused call (free), then the whole budget in one turn, then one over it.
                case 0: return turn(null, inspects(call("a", "inspect", "{oops"), 1, ContextMemory.TOOLS_PER_ASK + 1));
                default: return turn("CHOICE: 1");
            }
        }, null, (request, result) -> results.add(result));
        Assert.assertEquals(reply, "CHOICE: 1");
        Assert.assertEquals(inspected, handles(1, ContextMemory.TOOLS_PER_ASK));
        Assert.assertEquals(allowed, List.of(true, false), "after the budget's executed calls the next turn may not call");
        // A null or non-positive id is refused before the executor, not turned into `MEMORY READ -1 0`.
        Assert.assertTrue(NativeTools.command("memory_read", "{\"evidence_id\":null}").startsWith("ERROR:"));
        Assert.assertTrue(NativeTools.command("memory_read", "{\"evidence_id\":0}").startsWith("ERROR:"));
        Assert.assertTrue(results.get(0).startsWith("ERROR: tool arguments"));
        Assert.assertTrue(results.get(ContextMemory.TOOLS_PER_ASK + 1).startsWith("ERROR: no lookups left"));
    }

    /** A note longer than the schema's 2000 characters (advisory on a non-strict tool) reached the text executor:
     *  it spent a lookup and was answered with the text grammar's error ("use exactly one MEMORY/INSPECT/RULES command
     *  line"), a grammar the native seat never saw. It is refused by name and length before the budget, as is any
     *  argument too long for the executor. */
    @Test
    public void anOverLongNoteIsRefusedByNameAndSpendsNoLookup() {
        ContextMemory memory = new ContextMemory();
        memory.observe("Opponent cast Brainstorm");
        String longNote = "n".repeat(2500);
        List<String> results = new ArrayList<>();
        memory.askNative("DECISION", (user, messages, tools, allow, round) -> round == 0
                ? turn(null, call("n", "memory_note", "{\"evidence_id\":1,\"note\":\"" + longNote + "\"}"),
                             call("s", "memory_search", "{\"query\":\"" + "q".repeat(2200) + "\"}"))
                : turn("CHOICE: 1"), null, (request, result) -> results.add(result));
        Assert.assertEquals(results.get(0), "ERROR: `note` is at most 2000 characters; yours is 2500. Nothing was saved "
                + "and no lookup was spent: shorten it and call memory_note again.");
        Assert.assertTrue(results.get(1).startsWith("ERROR: memory_search's arguments are too long"), results.get(1));
        Assert.assertFalse(results.get(1).contains("MEMORY/INSPECT/RULES"), results.get(1));
        Assert.assertEquals(memory.lookupsUsed(), 0);
        // A note of exactly the limit is saved.
        Assert.assertTrue(NativeTools.command("memory_note", "{\"evidence_id\":1,\"note\":\"" + "n".repeat(2000) + "\"}")
                .startsWith("MEMORY NOTE 1 nnn"));
    }

    /** The seat can say a question is broken; it is recorded and logged, the decision is still
     *  answered, and it spends none of the game's archive budget. */
    @Test
    public void aReportIsRecordedAndTheDecisionIsStillAnswered() {
        ContextMemory memory = new ContextMemory();
        List<String> logged = new ArrayList<>();
        memory.setReporter(logged::add);
        String problem = "option 2 names a Mountain I do not control";
        String reply = memory.askNative("DECISION: pay?", (user, messages, tools, allow, round) -> {
            Assert.assertTrue(tools.contains("\"" + NativeTools.REPORT + "\""));
            if (round == 0) return turn(null, call("r1", NativeTools.REPORT, "{\"problem\":\"" + problem + "\"}"),
                                              call("r2", NativeTools.REPORT, "{\"problem\":\"again\"}"));
            return turn("CHOICE: 1");
        }, null, (a, b) -> { });
        Assert.assertEquals(reply, "CHOICE: 1");
        Assert.assertEquals(memory.reports(), List.of(problem), "one report per decision");
        Assert.assertEquals(logged, List.of(problem));
        Assert.assertTrue(NativeTools.command(NativeTools.REPORT, "{}").startsWith("ERROR:"));
        // The next ask is unaffected.
        String next = memory.askNative("DECISION: next", (user, messages, tools, allow, round) -> {
            Assert.assertTrue(user.contains("Each decision allows " + ContextMemory.TOOLS_PER_ASK + " lookups."), user);
            return turn("CHOICE: 2");
        }, null, (a, b) -> { });
        Assert.assertEquals(next, "CHOICE: 2");
    }

    @Test
    public void aSeatThatOnlyEverCallsToolsGetsNoAnswerAndTheLoopEnds() {
        ContextMemory memory = new ContextMemory();
        memory.setInspector(arg -> "x");
        int[] rounds = {0};
        String reply = memory.askNative("DECISION", (user, messages, tools, allow, round) -> {
            rounds[0]++;
            return turn(null, call("c" + round, "inspect", "{\"target\":\"@1\"}"));
        }, null, (a, b) -> { });
        Assert.assertNull(reply);
        // The text loop's bound plus the one round in which it is told its tools are spent.
        Assert.assertEquals(rounds[0], ContextMemory.TOOLS_PER_ASK + 2);
    }

    @Test
    public void simulateIsOfferedOnlyWithAHandlerAndRunsForEveryCall() {
        ContextMemory memory = new ContextMemory();
        List<String> previews = new ArrayList<>();
        List<String> results = new ArrayList<>();
        String reply = memory.askNative("DECISION", (user, messages, tools, allow, round) -> {
            Assert.assertTrue(tools.contains("\"simulate\""));
            return round == 0
                    ? turn(null, call("s1", "simulate", "{\"option\":1}"), call("s2", "simulate", "{\"option\":2}"))
                    : turn("CHOICE: 1");
        }, args -> { previews.add(args); return "LOOKAHEAD (option 1): resolves"; }, (request, result) -> results.add(result));
        Assert.assertEquals(reply, "CHOICE: 1");
        // Two previews in one ask both run (the one-preview rule refused a corrected retry in runs/loop).
        Assert.assertEquals(previews, List.of("{\"option\":1}", "{\"option\":2}"));
        Assert.assertEquals(results, List.of("LOOKAHEAD (option 1): resolves", "LOOKAHEAD (option 1): resolves"));
        // Without a handler the tool does not exist, and a call to it is an error, not a preview.
        String r2 = new ContextMemory().askNative("DECISION", (user, messages, tools, allow, round) -> {
            Assert.assertFalse(tools.contains("\"simulate\""));
            return round == 0 ? turn(null, call("s", "simulate", "{\"option\":1}")) : turn("CHOICE: 1");
        }, null, (request, result) -> results.add(result));
        Assert.assertEquals(r2, "CHOICE: 1");
        Assert.assertEquals(results.get(2), "ERROR: unknown tool `simulate`.");
    }

    /** A preview is one of the decision's two calls but is not an archive lookup: it leaves the
     *  per-game allowance alone, as the text path's `SIMULATE:` always did. */
    @Test
    public void aPreviewDoesNotSpendThePerGameAllowance() {
        ContextMemory memory = new ContextMemory();
        memory.setInspector(arg -> "text");
        memory.askNative("DECISION", (user, messages, tools, allow, round) -> round == 0
                ? turn(null, call("s", "simulate", "{\"option\":1}"), call("i", "inspect", "{\"target\":\"@1\"}"))
                : turn("CHOICE: 1"), args -> "LOOKAHEAD (option 1): resolves", (a, b) -> { });
        Assert.assertTrue(memory.brief().contains("MEMORY tools remaining this game: " + (ContextMemory.TOOLS_PER_GAME - 1) + "."),
                memory.brief());
    }

    /** The invariant on both protocols: a tool request never reaches an answer parser. A native
     *  seat that writes the text grammar instead of calling gets no answer, not a mis-parse. */
    @Test
    public void aTextGrammarLineInANativeReplyIsNotAnAnswer() {
        List<String> results = new ArrayList<>();
        String reply = new ContextMemory().askNative("Name a card.", (user, messages, tools, allow, round) ->
                turn("I should look first.\nINSPECT Delver of Secrets"), null, (request, result) -> results.add(result));
        Assert.assertNull(reply);
        // Told once that the tools are spent, it wrote the same thing again: refused, then past its
        // budget, then no answer.
        Assert.assertEquals(results, List.of("ERROR: a tool request must be a function call; no tool executed.",
                "ERROR: tool budget exhausted; a call written as text was not run."));
    }

    /** runs/compare: after its two calls deepseek wrote its own call markup as text. That is a request
     *  past the budget, recorded as exhausted (not a REFUSED form), and the decision is still answered. */
    @Test
    public void callMarkupAfterTheBudgetIsExhaustedNotRefused() {
        ContextMemory memory = new ContextMemory();
        memory.setInspector(arg -> "text");
        List<String> results = new ArrayList<>();
        String reply = memory.askNative("DECISION", (user, messages, tools, allow, round) -> {
            switch (round) {
                case 0: return turn(null, inspects(null, 1, ContextMemory.TOOLS_PER_ASK));
                case 1: return turn("<\uff5cDSML\uff5c calls>\n<\uff5cDSML\uff5c invoke name=\"memory_read\">");
                default: return turn("CHOICE: 2");
            }
        }, null, (request, result) -> results.add(result));
        Assert.assertEquals(reply, "CHOICE: 2");
        Assert.assertEquals(results.get(ContextMemory.TOOLS_PER_ASK), "ERROR: tool budget exhausted; a call written as text was not run.");
    }

    /** The last round may not call: a tool run then could never be read and would only be spent.
     *  Round 0 here is a refused call, so `used` alone would still allow one on the last round. */
    @Test
    public void theLastRoundMayNotCall() {
        ContextMemory memory = new ContextMemory();
        List<String> inspected = new ArrayList<>();
        memory.setInspector(arg -> { inspected.add(arg); return "text"; });
        List<Boolean> allowed = new ArrayList<>();
        String reply = memory.askNative("DECISION", (user, messages, tools, allow, round) -> {
            allowed.add(allow);
            if (round == 0) return turn(null, call("a", "inspect", "{oops"));
            if (round < ContextMemory.TOOLS_PER_ASK) return turn(null, call("b" + round, "inspect", "{\"target\":\"@" + round + "\"}"));
            return turn("CHOICE: 1");
        }, null, (a, b) -> { });
        Assert.assertEquals(reply, "CHOICE: 1");
        List<Boolean> expected = new ArrayList<>(java.util.Collections.nCopies(ContextMemory.TOOLS_PER_ASK, true));
        expected.add(false);
        Assert.assertEquals(allowed, expected);
        Assert.assertEquals(inspected, handles(1, ContextMemory.TOOLS_PER_ASK - 1));
    }

    /** tool_choice "none" is a request, and a provider may ignore it. A call on a forbidden round is
     *  answered with an error and never runs (it would spend the budget on a result the last round can
     *  never read); the seat is told once that its answer is due, and that answer is taken. Before,
     *  the call ran and the ask returned nothing, so the decision fell to the deterministic fallback. */
    @Test
    public void aCallMadeOnAForbiddenRoundDoesNotRunAndTheAnswerIsStillTaken() {
        ContextMemory memory = new ContextMemory();
        List<String> inspected = new ArrayList<>();
        memory.setInspector(arg -> { inspected.add(arg); return "text"; });
        List<Boolean> allowed = new ArrayList<>();
        List<String> results = new ArrayList<>();
        List<String> last = new ArrayList<>();
        String reply = memory.askNative("DECISION", (user, messages, tools, allow, round) -> {
            allowed.add(allow);
            last.add(messages);
            int tpa = ContextMemory.TOOLS_PER_ASK;
            if (round == 0) return turn(null, call("a", "inspect", "{oops"));
            if (round < tpa) return turn(null, call("b" + round, "inspect", "{\"target\":\"@" + round + "\"}"));
            if (round == tpa) return turn(null, call("c", "inspect", "{\"target\":\"@99\"}"));   // ignored "none"
            return turn("CHOICE: 1");
        }, null, (request, result) -> results.add(result));
        int tpa = ContextMemory.TOOLS_PER_ASK;
        Assert.assertEquals(reply, "CHOICE: 1");
        List<Boolean> expected = new ArrayList<>(java.util.Collections.nCopies(tpa, true));
        expected.add(false);
        expected.add(false);
        Assert.assertEquals(allowed, expected);
        Assert.assertEquals(inspected, handles(1, tpa - 1), "the forbidden call did not run");
        Assert.assertTrue(results.get(tpa).startsWith("ERROR: no lookups left"), results.get(tpa));
        Assert.assertTrue(memory.brief().contains("MEMORY tools remaining this game: " + (ContextMemory.TOOLS_PER_GAME - (tpa - 1)) + "."),
                memory.brief());
        // Every call id is answered before the reminder, as chat-completions requires.
        JsonArray sent = JsonParser.parseString(last.get(tpa + 1)).getAsJsonArray();
        JsonObject tail = sent.get(sent.size() - 1).getAsJsonObject();
        Assert.assertEquals(tail.get("role").getAsString(), "user");
        Assert.assertTrue(tail.get("content").getAsString().startsWith("No tool calls are available"));
        Assert.assertEquals(sent.get(sent.size() - 2).getAsJsonObject().get("tool_call_id").getAsString(), "c");
    }

    /** Told once that its tools are spent (here for call markup written as text), a seat that then
     *  makes a real call has been told already: the ask ends instead of being told a second time. */
    @Test
    public void aForbiddenCallAfterTheReminderEndsTheAsk() {
        ContextMemory memory = new ContextMemory();
        memory.setInspector(arg -> "text");
        int[] rounds = {0};
        String reply = memory.askNative("DECISION", (user, messages, tools, allow, round) -> {
            rounds[0]++;
            if (round == 0) return turn("<tool_call>inspect @1</tool_call>");
            if (round == 1) return turn(null, call("b", "inspect", "{\"target\":\"@1\"}"));
            return turn("CHOICE: 1");
        }, null, (a, b) -> { });
        Assert.assertNull(reply);
        Assert.assertEquals(rounds[0], 2);
    }

    /** Recorded (runs/tooluse/deepseek-v3, native/smart/search-old-hand): with calls forbidden the
     *  model wrote its call markup into the text. That is a tool request, not an answer. */
    @Test
    public void callMarkupInTheTextOfANativeReplyIsNotAnAnswer() {
        List<String> results = new ArrayList<>();
        String reply = new ContextMemory().askNative("Name a card.", (user, messages, tools, allow, round) ->
                turn("<｜DSML｜function_calls>\n<｜DSML｜invoke name=\"memory_read\">\n</｜DSML｜invoke>"),
                null, (request, result) -> results.add(result));
        Assert.assertNull(reply);
        Assert.assertEquals(results.size(), 2);
        Assert.assertFalse(NativeTools.looksLikeCallMarkup("I invoke Lightning Bolt. CHOICE: 2"));
    }

    /**
     * Recorded (runs/lines/blocks/native, seed 51, turn 7): after two served calls the model wrote
     * call markup as text, the ask returned nothing, and the seat PASSED its own main phase. Now it
     * is told once, in words, that the tools are spent, and its answer is taken.
     */
    @Test
    public void aSeatThatWritesCallMarkupAfterItsToolsAreSpentIsAskedOnceMoreAndAnswers() {
        ContextMemory memory = new ContextMemory();
        memory.setInspector(arg -> "text");
        List<Boolean> allowed = new ArrayList<>();
        List<String> last = new ArrayList<>();
        String reply = memory.askNative("DECISION", (user, messages, tools, allow, round) -> {
            allowed.add(allow);
            last.add(messages);
            if (round == 0) return turn(null, inspects(null, 1, ContextMemory.TOOLS_PER_ASK));
            if (round == 1) return turn("\n\n<｜DSML｜ calls>\n<｜DSML｜ invoke name=\"memory_read\">");
            return turn("CHOICE: 3");
        }, null, (a, b) -> { });
        Assert.assertEquals(reply, "CHOICE: 3");
        Assert.assertEquals(allowed, List.of(true, false, false));
        Assert.assertTrue(last.get(2).contains("No tool calls are available for this decision any more"), last.get(2));
    }

    /** A search must not return the decision that is asking: the query usually quotes it. */
    @Test
    public void aSearchSkipsTheDecisionBeingAsked() {
        ContextMemory memory = new ContextMemory();
        memory.reveal("T2: saw Rival hand [Pale Lantern, Marsh], stripped nothing");
        List<String> results = new ArrayList<>();
        memory.askNative("You saw Rival's hand at T2. Name a card.", (user, messages, tools, allow, round) ->
                round == 0 ? turn(null, call("s", "memory_search", "{\"query\":\"Rival's hand\"}")) : turn("CHOICE: 1"),
                null, (request, result) -> results.add(result));
        Assert.assertTrue(results.get(0).startsWith("Matches=1 next=END (no literal match; entries holding every word)\nM1 (historical reveal)"),
                results.get(0));
        Assert.assertTrue(results.get(0).contains("Pale Lantern"));
    }

    /** rules_lookup through the REAL RulesTool: the first version of this mapping produced
     *  `RULES 702.34`, which the tool rejects, and its test asserted that string against itself. */
    @Test
    public void rulesLookupReachesTheRealRulesTool() {
        String path = System.getProperty("harness.rules.file");
        if (path == null) throw new SkipException("-Dharness.rules.file not set");
        RulesTool rules = RulesTool.load(path);
        Assert.assertTrue(rules.available(), rules.loadError());
        ContextMemory memory = new ContextMemory();
        memory.setRulesLookup(RulesTool.instructions(rules.effectiveDate()), rules::lookup);
        List<String> results = new ArrayList<>();
        String[] calls = {
            "{\"action\":\"search\",\"query\":\"declare blockers\"}", "{\"action\":\"read\",\"query\":\"509.1a\"}",
            "{\"action\":\"section\",\"query\":\"509\"}", "{\"action\":\"term\",\"query\":\"Flashback\"}", "{\"action\":\"toc\"}",
            "{\"action\":\"term\",\"query\":\"first strike\"}", "{\"action\":\"term\",\"query\":\"state-based actions\",\"offset\":0}" };
        for (String args : calls) {
            memory.askNative("DECISION", (user, messages, tools, allow, round) -> {
                Assert.assertTrue(tools.contains("\"rules_lookup\""));
                return round == 0 ? turn(null, call("r", "rules_lookup", args)) : turn("CHOICE: 1");
            }, null, (request, result) -> results.add(result));
        }
        Assert.assertEquals(results.size(), calls.length);
        for (int i = 0; i < calls.length; i++)
            Assert.assertFalse(results.get(i).startsWith("ERROR"), calls[i] + " -> " + results.get(i));
        Assert.assertTrue(results.get(1).contains("509.1a"), results.get(1));
        Assert.assertTrue(results.get(5).contains("First Strike:"), results.get(5));
        Assert.assertTrue(results.get(6).contains("State-Based Actions:"), results.get(6));
    }

    @Test
    public void nativeSeatsAreRecordedPerTier() {
        String or = "openrouter:x/y";
        Assert.assertEquals(NativeTools.seats(true, "llm", or, or, "ai", "opus", "haiku"), "A/smart,A/fast");
        Assert.assertEquals(NativeTools.seats(true, "llm", "haiku", or, "llm", or, "haiku"), "A/fast,B/smart");
        Assert.assertEquals(NativeTools.seats(true, "floor", or, or, "random", or, or), "");
        Assert.assertEquals(NativeTools.seats(false, "llm", or, or, "llm", or, or), "");
    }

    /** A pod's model seat C or D is named in the seats lists as A and B are: the controller turns both tools on per
     *  bridge (the global flags and the backend), never per seat, so the stamp must name every seat that has them. */
    @Test
    public void aPodsModelSeatCIsNamedInTheSeatsLists() {
        String or = "openrouter:x/y";
        java.util.Map<String, String> env = new java.util.HashMap<>();
        env.put("PLAYERS", "3");
        env.put("CONTROLLER_A", "random");
        env.put("CONTROLLER_B", "ai");
        env.put("CONTROLLER_C", "llm");
        env.put("SMART_MODEL_C", or);
        env.put("FAST_MODEL_C", or);
        Assert.assertEquals(NativeTools.seats(true, env), "C/smart,C/fast");
        Assert.assertEquals(AnswerTool.seats(env), "C/smart,C/fast");
        Assert.assertEquals(NativeTools.seats(false, env), "");
        // An unset CONTROLLER_C is Forge's AI (as MultiSeat seats it): no tools however its models read.
        env.remove("CONTROLLER_C");
        Assert.assertEquals(AnswerTool.seats(env), "");
        // Two seats read exactly as the per-seat form: the defaults are llm on A and B, SMART_MODEL/FAST_MODEL.
        java.util.Map<String, String> two = new java.util.HashMap<>();
        two.put("SMART_MODEL", or);
        two.put("FAST_MODEL", "haiku");
        two.put("CONTROLLER_B", "ai");
        Assert.assertEquals(NativeTools.seats(true, two), NativeTools.seats(true, "llm", or, "haiku", "ai", or, "haiku"));
        Assert.assertEquals(AnswerTool.seats(two), AnswerTool.seats("llm", or, "haiku", "ai", or, "haiku"));
        Assert.assertEquals(AnswerTool.seats(two), "A/smart");
    }

    // ---- a provider that has no function calling ----------------------------------------------

    @Test
    public void aRefusalOfToolsIsRecognisedAndOtherErrorsAreNot() {
        Assert.assertTrue(LlmSpikeGui.OpenRouterBridge.refusesTools(404, "{\"error\":{\"message\":\"No endpoints found that support tool use.\"}}"));
        Assert.assertTrue(LlmSpikeGui.OpenRouterBridge.refusesTools(400, "tool_choice is not supported by this model"));
        Assert.assertTrue(LlmSpikeGui.OpenRouterBridge.refusesTools(400, "This model does not support function calling."));
        // A 400 that only mentions tools is not a refusal of them.
        Assert.assertFalse(LlmSpikeGui.OpenRouterBridge.refusesTools(400,
                "maximum context length is 64000 tokens (61000 of text input, 4000 of tool input)"));
        Assert.assertFalse(LlmSpikeGui.OpenRouterBridge.refusesTools(400, "messages[3]: tool message has no tool_call_id"));
        Assert.assertFalse(LlmSpikeGui.OpenRouterBridge.refusesTools(429, "rate limited; tools"));
        Assert.assertFalse(LlmSpikeGui.OpenRouterBridge.refusesTools(500, "tool backend down"));
        Assert.assertFalse(LlmSpikeGui.OpenRouterBridge.refusesTools(400, "max_tokens too large"));
        Assert.assertFalse(LlmSpikeGui.OpenRouterBridge.refusesTools(401, "invalid key for tool use"));
    }

    // ---- the bridge, over real HTTP on loopback -----------------------------------------------

    @Test
    public void theBridgeSendsToolsAndParsesAToolCallTurn() {
        synchronized (requests) {
            requests.clear();
            responses.clear();
            responses.add(toolCallResponse("call_9", "inspect", "{\"target\":\"@41\"}"));
            responses.add(textResponse("CHOICE: 2"));
        }
        LlmSpikeGui.OpenRouterBridge bridge = new LlmSpikeGui.OpenRouterBridge("Seat/smart", "fake/model", "PREAMBLE", base, 5000);
        Assert.assertTrue(bridge.supportsNativeTools());
        String tools = NativeTools.definitions(true, false, false).toString();
        JsonArray messages = new JsonArray();
        messages.add(NativeTools.message("user", "DECISION"));

        NativeTools.Turn first = bridge.chat(messages.toString(), tools, true);
        Assert.assertNotNull(first, "a turn that is only tool calls is not a dead bridge");
        Assert.assertEquals(first.calls.size(), 1);
        Assert.assertEquals(first.calls.get(0).name, "inspect");
        Assert.assertEquals(first.calls.get(0).id, "call_9");
        Assert.assertEquals(first.text(), "TOOL CALL inspect {\"target\":\"@41\"}");
        Assert.assertEquals(bridge.getLastFinishReason(), "tool_calls");

        messages.add(JsonParser.parseString(first.messageJson));
        messages.add(NativeTools.toolResult("call_9", "oracle: First strike"));
        NativeTools.Turn second = bridge.chat(messages.toString(), tools, false);
        Assert.assertEquals(second.content, "CHOICE: 2");
        Assert.assertTrue(second.calls.isEmpty());

        JsonObject r1 = requests.get(0), r2 = requests.get(1);
        Assert.assertEquals(r1.getAsJsonArray("tools").size(), 5);
        Assert.assertEquals(r1.get("tool_choice").getAsString(), "auto");
        Assert.assertEquals(r1.getAsJsonArray("messages").get(0).getAsJsonObject().get("role").getAsString(), "system");
        Assert.assertEquals(r1.getAsJsonArray("messages").size(), 2);
        Assert.assertEquals(r2.get("tool_choice").getAsString(), "none");
        JsonArray m2 = r2.getAsJsonArray("messages");
        Assert.assertEquals(m2.size(), 4);
        // The assistant turn goes back exactly as served, provider-private fields included.
        Assert.assertEquals(m2.get(2).getAsJsonObject().get("reasoning").getAsString(),
                "kept so the provider sees its own thinking again");
        Assert.assertEquals(m2.get(3).getAsJsonObject().get("tool_call_id").getAsString(), "call_9");

        // An answer ask to an OpenAI model forces a call; the same ask to another model stays "auto".
        synchronized (requests) { requests.clear(); responses.add(textResponse("x")); responses.add(textResponse("x")); }
        String answerTools = new AnswerTool.Ask(AnswerTool.Spec.one(2), false).definitions().toString();
        new LlmSpikeGui.OpenRouterBridge("Seat/smart", "openai/gpt-6-luna", "P", base, 5000).chat(messages.toString(), answerTools, true);
        bridge.chat(messages.toString(), answerTools, true);
        if (System.getenv("ANSWER_TOOL_CHOICE") == null) {
            Assert.assertEquals(requests.get(0).get("tool_choice").getAsString(), "required");
            Assert.assertEquals(requests.get(1).get("tool_choice").getAsString(), "auto");
        }
    }

    /** Anthropic models cache only a prefix marked cacheable; nothing was marked, so every call paid
     *  the full input rate for the same preamble, tools and history. Other providers cache on their
     *  own and are sent nothing new. What the provider read from or wrote to its cache is kept. */
    @Test
    public void anAnthropicModelMarksItsPromptCacheableAndTheCacheCountsAreKept() {
        JsonObject cachedUsage = JsonParser.parseString(textResponse("CHOICE: 1")).getAsJsonObject();
        JsonObject details = new JsonObject();
        details.addProperty("cached_tokens", 9000);
        details.addProperty("cache_write_tokens", 120);
        cachedUsage.getAsJsonObject("usage").add("prompt_tokens_details", details);
        synchronized (requests) {
            requests.clear();
            responses.clear();
            responses.add(cachedUsage.toString());
            responses.add(textResponse("CHOICE: 1"));
        }
        LlmSpikeGui.OpenRouterBridge claude = new LlmSpikeGui.OpenRouterBridge("Seat/smart", "anthropic/claude-haiku-5.5", "PREAMBLE", base, 5000);
        Assert.assertEquals(claude.ask("DECISION"), "CHOICE: 1");
        Assert.assertEquals(requests.get(0).getAsJsonObject("cache_control").get("type").getAsString(), "ephemeral");
        Assert.assertEquals(claude.getLastCachedTokens(), 9000);
        Assert.assertEquals(claude.getLastCacheWriteTokens(), 120);

        LlmSpikeGui.OpenRouterBridge other = new LlmSpikeGui.OpenRouterBridge("Seat/smart", "deepseek/deepseek-v4.1-flash", "PREAMBLE", base, 5000);
        Assert.assertEquals(other.ask("DECISION"), "CHOICE: 1");
        Assert.assertFalse(requests.get(1).has("cache_control"));
        Assert.assertEquals(other.getLastCachedTokens(), -1, "unreported is -1, not 0");
        Assert.assertEquals(LlmSpikeGui.cacheFields(-1, -1), "");
        Assert.assertEquals(LlmSpikeGui.cacheFields(9000, 0), ",\"cached_tokens\":9000,\"cache_write_tokens\":0");
    }

    @Test
    public void aPlainAskSendsNoToolsAndTheSameBodyShapeAsBefore() {
        synchronized (requests) {
            requests.clear();
            responses.clear();
            responses.add(textResponse("CHOICE: 1"));
        }
        LlmSpikeGui.OpenRouterBridge bridge = new LlmSpikeGui.OpenRouterBridge("Seat/smart", "fake/model", "PREAMBLE", base, 5000);
        Assert.assertEquals(bridge.ask("DECISION \"quoted\"\nline two"), "CHOICE: 1");
        JsonObject r = requests.get(0);
        Assert.assertFalse(r.has("tools"));
        Assert.assertFalse(r.has("tool_choice"));
        JsonArray m = r.getAsJsonArray("messages");
        Assert.assertEquals(m.size(), 2);
        Assert.assertEquals(m.get(1).getAsJsonObject().get("content").getAsString(), "DECISION \"quoted\"\nline two");
        Assert.assertEquals(new ArrayList<>(r.keySet()).subList(0, 3), List.of("model", "messages", "max_tokens"));
    }

    @Test
    public void aBridgeWhoseProviderRefusesToolsStopsOfferingThem() throws IOException {
        HttpServer refusing = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int[] hits = {0};
        refusing.createContext("/v1/chat/completions", ex -> {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            hits[0]++;
            boolean tools = JsonParser.parseString(body).getAsJsonObject().has("tools");
            byte[] out = (tools ? "{\"error\":{\"message\":\"No endpoints found that support tool use.\"}}"
                                : textResponse("CHOICE: 1")).getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(tools ? 404 : 200, out.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(out); }
        });
        refusing.start();
        try {
            String url = "http://127.0.0.1:" + refusing.getAddress().getPort() + "/v1";
            LlmSpikeGui.OpenRouterBridge bridge = new LlmSpikeGui.OpenRouterBridge("Refused/smart", "fake/no-tools", "PREAMBLE", url, 5000);
            Assert.assertTrue(bridge.supportsNativeTools());
            Assert.assertNull(bridge.chat("[{\"role\":\"user\",\"content\":\"DECISION\"}]", NativeTools.definitions(true, false, false).toString(), true));
            Assert.assertFalse(bridge.supportsNativeTools(), "one refusal is enough: the same request cannot succeed");
            Assert.assertTrue(NativeTools.DOWNGRADED.contains("Refused/smart"));
            Assert.assertNull(bridge.chat("[{\"role\":\"user\",\"content\":\"DECISION\"}]", NativeTools.definitions(true, false, false).toString(), true));
            Assert.assertEquals(hits[0], 1, "a refused bridge does not send the same request again");
            Assert.assertEquals(bridge.ask("DECISION"), "CHOICE: 1", "the plain-text path still works on this bridge");
        } finally {
            refusing.stop(0);
            NativeTools.DOWNGRADED.remove("Refused/smart");
        }
    }

    // ---- the two text-grammar repairs ---------------------------------------------------------

    /** Recorded (runs/lines/ctl/lookahead): a sentence, a blank line, a valid command. v1 answered
     *  "ERROR: use exactly one MEMORY/INSPECT/RULES command line" and charged the seat a tool. */
    @Test
    public void aCommandLineThatFollowsASentenceIsExecuted() {
        ContextMemory memory = new ContextMemory();
        List<String> seen = new ArrayList<>();
        memory.setInspector(arg -> { seen.add(arg); return "@87 (current): Ajani, Nacatl Avenger"; });
        List<String> prompts = new ArrayList<>();
        String reply = memory.ask("Decision", prompt -> {
            prompts.add(prompt);
            return prompts.size() == 1 ? "Let me confirm Ajani's 0-ability damage before committing.\n\nINSPECT @87" : "CHOICE: 1";
        });
        Assert.assertEquals(reply, "CHOICE: 1");
        Assert.assertEquals(seen, List.of("@87"));
        Assert.assertTrue(prompts.get(1).contains("MEMORY REQUEST: INSPECT @87\nMEMORY RESULT (historical data):\n@87 (current)"),
                prompts.get(1));
        Assert.assertEquals(ContextMemory.toolLine("  `INSPECT @3`  "), "INSPECT @3");
        Assert.assertEquals(ContextMemory.toolLine("`INSPECT @3` to see what it does"), "INSPECT @3");
        Assert.assertEquals(ContextMemory.toolLine("```INSPECT @3"), "INSPECT @3");
        Assert.assertEquals(ContextMemory.toolLine("I will INSPECT @3 next.\nCHOICE: 2"), null);
        Assert.assertEquals(ContextMemory.toolLine("MEMORY SEARCH 0 a\nINSPECT @3"), "MEMORY SEARCH 0 a");
    }

    /** The reveal reads "saw Rival hand [...]"; the model asks for "Rival's hand". */
    @Test
    public void aSearchWithNoLiteralMatchFallsBackToEveryWord() {
        ContextMemory memory = new ContextMemory();
        memory.reveal("T2: saw Rival hand [Pale Lantern, Ostrin's Bargain, Marsh, Marsh], stripped nothing");
        memory.observe("[E9] T3 Land: Rival played Marsh");
        String literal = memory.execute("MEMORY SEARCH 0 saw Rival hand");
        Assert.assertTrue(literal.startsWith("Matches=1 next=END\nM1 (historical reveal)"), literal);
        String words = memory.execute("MEMORY SEARCH 0 Rival's hand");
        Assert.assertTrue(words.startsWith("Matches=1 next=END (no literal match; entries holding every word)\nM1 "), words);
        // No entry holds every word: the entries holding some of them, most first (runs/loop/g08: "Doomsday pile
        // selected" found nothing although the archive held the Doomsday picks).
        String some = memory.execute("MEMORY SEARCH 0 Rival's library");
        Assert.assertTrue(some.startsWith("Matches=2 next=END (no entry holds every word; entries holding some of them, most first)"), some);
        memory.observe("[E12] T8 Doomsday: Seat picked Street Wraith, Street Wraith");
        String pile = memory.execute("MEMORY SEARCH 0 Doomsday pile selected");
        Assert.assertTrue(pile.contains("Doomsday: Seat picked Street Wraith"), pile);
        Assert.assertEquals(memory.execute("MEMORY SEARCH 0 the of graveyard"), "Matches=0 next=END\n");
    }

    @Test
    public void aResponseWithNoMessageIsNotATurn() {
        Assert.assertNull(NativeTools.parseTurn("{\"error\":{\"message\":\"overloaded\"}}"));
        Assert.assertNull(NativeTools.parseTurn("not json"));
        NativeTools.Turn t = NativeTools.parseTurn(textResponse("hello"));
        Assert.assertEquals(t.content, "hello");
        Assert.assertEquals(t.text(), "hello");
    }
}
