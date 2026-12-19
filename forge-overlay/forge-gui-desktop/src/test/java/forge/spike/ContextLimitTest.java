package forge.spike;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.testng.Assert;
import org.testng.annotations.AfterClass;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Defect D2 (full-play review): a context-length refusal (HTTP 400 naming the window) is not an outage. It is its own
 * cause, the identical request is never sent again, and when the request only asked for more completion room than the
 * window leaves, it is sent once more with max_tokens cut to the room left. Loopback only: no key, no egress.
 */
@Test(singleThreaded = true)
public class ContextLimitTest {

    /** OpenRouter's relay of an OpenAI-style refusal: a 40000-token window, `input` tokens of prompt. */
    private static String refusal(int input, int output) {
        return "{\"error\":{\"message\":\"This endpoint's maximum context length is 40000 tokens. However, you requested about "
                + (input + output) + " tokens (" + input + " of text input, " + output + " in the output). Please reduce the "
                + "length of either one.\",\"code\":400}}";
    }

    private static final Pattern MAX_TOKENS = Pattern.compile("\"max_tokens\":(\\d+)");
    private HttpServer server;
    private String base;
    private final List<Integer> shrinkSent = new CopyOnWriteArrayList<>(), fullSent = new CopyOnWriteArrayList<>(),
            cutSent = new CopyOnWriteArrayList<>(), cutUsableSent = new CopyOnWriteArrayList<>();

    @BeforeClass
    public void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        // The prompt fits; the 32000 completion tokens asked for do not. A request inside the window is answered.
        server.createContext("/shrink/chat/completions", ex -> {
            int mt = maxTokens(ex);
            shrinkSent.add(mt);
            if (18000 + mt > 40000) respond(ex, 400, refusal(18000, mt));
            else respond(ex, 200, "{\"choices\":[{\"message\":{\"content\":\"CHOICE: 1\"},\"finish_reason\":\"stop\"}]}");
        });
        // As /shrink, but the reduced request's reply is cut by its max_tokens before any answer came out.
        server.createContext("/cut/chat/completions", ex -> {
            int mt = maxTokens(ex);
            cutSent.add(mt);
            if (18000 + mt > 40000) respond(ex, 400, refusal(18000, mt));
            else respond(ex, 200, "{\"choices\":[{\"message\":{\"content\":\"\"},\"finish_reason\":\"length\"}]}");
        });
        // As /cut, but the reduced reply cut by its max_tokens still carries a usable answer.
        server.createContext("/cutusable/chat/completions", ex -> {
            int mt = maxTokens(ex);
            cutUsableSent.add(mt);
            if (18000 + mt > 40000) respond(ex, 400, refusal(18000, mt));
            else respond(ex, 200, "{\"choices\":[{\"message\":{\"content\":\"CHOICE: 1\"},\"finish_reason\":\"length\"}]}");
        });
        // The prompt alone is past the window: nothing the bridge may cut makes it fit.
        server.createContext("/full/chat/completions", ex -> {
            int mt = maxTokens(ex);
            fullSent.add(mt);
            respond(ex, 400, refusal(45000, mt));
        });
        // A provider with no function calling whose refusal also names the context length.
        server.createContext("/tools/chat/completions", ex -> {
            maxTokens(ex);
            respond(ex, 400, "{\"error\":{\"message\":\"No endpoints found that support tool use within this model's "
                    + "context length\",\"code\":400}}");
        });
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterClass(alwaysRun = true)
    public void stop() { if (server != null) server.stop(0); }

    private static int maxTokens(HttpExchange ex) {
        try {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Matcher m = MAX_TOKENS.matcher(body);
            return m.find() ? Integer.parseInt(m.group(1)) : -1;
        } catch (Exception e) { return -1; }
    }

    private static void respond(HttpExchange ex, int status, String body) {
        try {
            byte[] b = body.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(status, b.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(b); }
        } catch (Exception ignore) { }
    }

    private LlmSpikeGui.OpenRouterBridge bridge(String path) {
        return new LlmSpikeGui.OpenRouterBridge("ctx/smart", "deepseek/deepseek-v4-flash", null, base + "/" + path, 5000);
    }

    @Test
    public void aRequestAskingForMoreRoomThanTheWindowLeavesIsSentAgainWithTheRoomLeft() {
        shrinkSent.clear();
        LlmSpikeGui.OpenRouterBridge b = bridge("shrink");
        Assert.assertEquals(b.ask("what is the play?"), "CHOICE: 1");
        Assert.assertEquals(shrinkSent, List.of(32000, 21488),
                "one retry, max_tokens cut to the 22000 the window leaves less the 512-token margin");
        Assert.assertNotNull(b.getLastContextLimit());
        Assert.assertTrue(b.getLastContextLimit().contains("\"context_limit\":\"max-tokens-reduced\"")
                && b.getLastContextLimit().contains("\"max_tokens_sent\":21488"), b.getLastContextLimit());
    }

    /** Review of the context-limit branch: a reduced resend cut by its own max_tokens was retried at twice the room
     *  (certain to be refused), then kept empty with no cause set, and the decision was lost as a bridge-down. */
    @Test
    public void aReducedResendCutBeforeItsAnswerIsAContextLimitLossNotRetriedAboveTheRoom() {
        cutSent.clear();
        LlmSpikeGui.OpenRouterBridge b = bridge("cut");
        Assert.assertNull(b.ask("what is the play?"));
        Assert.assertEquals(cutSent, List.of(32000, 21488), "no truncation retry above the room the window leaves");
        Assert.assertTrue(b.lastFailureWasContextLimit(), "the empty reduced reply is a context-limit loss");
        Assert.assertFalse(b.lastFailureWasTransport(), "a context-limit loss is not a dead bridge");
        String limit = String.valueOf(b.getLastContextLimit());
        Assert.assertTrue(limit.contains("\"context_limit\":\"no-answer-after-max-tokens-reduced\""), limit);
    }

    @Test
    public void aReducedReplyCutByItsMaxTokensWithAUsableAnswerIsKept() {
        cutUsableSent.clear();
        LlmSpikeGui.OpenRouterBridge b = bridge("cutusable");
        Assert.assertEquals(b.ask("what is the play?"), "CHOICE: 1");
        Assert.assertEquals(cutUsableSent, List.of(32000, 21488), "exactly two requests: no truncation retry");
        Assert.assertFalse(b.lastFailureWasContextLimit(), "a usable answer is not a context-limit loss");
    }

    /** Review: a reduced send the call's deadline stopped before it went out was recorded as a second refusal.
     *  Read from the decision itself: a loopback reply that lands exactly at the deadline is a timing race. */
    @Test
    public void aReducedSendTheDeadlineStoppedIsNotASecondRefusal() {
        Assert.assertEquals(LlmSpikeGui.OpenRouterBridge.contextLimitLoss(true, false, 21488),
                "deadline-before-max-tokens-reduced");
        Assert.assertEquals(LlmSpikeGui.OpenRouterBridge.contextLimitLoss(true, true, 21488),
                "refused-after-max-tokens-reduced");
        Assert.assertEquals(LlmSpikeGui.OpenRouterBridge.contextLimitLoss(false, false, 0), "prompt-exceeds-window");
        Assert.assertEquals(LlmSpikeGui.OpenRouterBridge.contextLimitLoss(false, false, -1), "window-not-stated");
        Assert.assertEquals(LlmSpikeGui.OpenRouterBridge.contextLimitLoss(false, false, 21488), "refused-within-room");
    }

    @Test
    public void aPromptPastTheWindowIsItsOwnCauseNotAnOutageAndIsNeverSentAgain() {
        fullSent.clear();
        LlmSpikeGui.OpenRouterBridge b = bridge("full");
        Assert.assertNull(b.ask("what is the play?"));
        Assert.assertEquals(fullSent.size(), 1, "the identical request is not sent again: " + fullSent);
        Assert.assertFalse(b.lastFailureWasTransport(), "a context-length refusal is not a dead bridge");
        Assert.assertTrue(b.lastFailureWasContextLimit());
        Assert.assertTrue(b.getLastContextLimit().contains("\"context_limit\":\"prompt-exceeds-window\""), b.getLastContextLimit());
    }

    @Test
    public void theRefusalIsReadFromTheProvidersWords() {
        Assert.assertTrue(LlmSpikeGui.OpenRouterBridge.contextLimitRefusal(400, refusal(1, 2)));
        Assert.assertTrue(LlmSpikeGui.OpenRouterBridge.contextLimitRefusal(400,
                "{\"error\":{\"message\":\"Provider returned error\",\"metadata\":{\"raw\":\"context_length_exceeded\"}}}"));
        Assert.assertFalse(LlmSpikeGui.OpenRouterBridge.contextLimitRefusal(400, "{\"error\":{\"message\":\"bad tool\"}}"));
        Assert.assertFalse(LlmSpikeGui.OpenRouterBridge.contextLimitRefusal(500, refusal(1, 2)), "a 5xx is the transport");
        Assert.assertEquals(LlmSpikeGui.OpenRouterBridge.roomLeft("{\"error\":{\"message\":\"context_length_exceeded\"}}"), -1);
    }

    /** The recorded wording (docs/harness/PUZZLE-COMPARISON.md:94, a puzzle run's HTTP 400). */
    static final String RECORDED = "{\"error\":{\"message\":\"This endpoint's maximum context length is 262144 tokens. However, you "
            + "requested 231648 output tokens and your prompt contains at least 30497 input tokens.\",\"code\":400}}";
    /** OpenAI's direct wording. */
    static final String OPENAI = "{\"error\":{\"message\":\"This model's maximum context length is 128000 tokens. However, you "
            + "requested 130000 tokens (100000 in the messages, 30000 in the completion). Please reduce the length of the "
            + "messages or completion.\",\"type\":\"invalid_request_error\",\"code\":\"context_length_exceeded\"}}";

    /** OpenAI's direct wording on a request with tools: the functions are counted apart from the messages. */
    static final String OPENAI_TOOLS = "{\"error\":{\"message\":\"This model's maximum context length is 128000 tokens. "
            + "However, you requested 131000 tokens (100000 in the messages, 1000 in the functions, 30000 in the completion)."
            + "\",\"code\":\"context_length_exceeded\"}}";

    @Test
    public void theRoomLeftIsReadFromEachWordingOnRecordLessTheMargin() {
        int margin = LlmSpikeGui.OpenRouterBridge.CONTEXT_SAFETY_MARGIN;
        Assert.assertEquals(margin, 512);
        Assert.assertEquals(LlmSpikeGui.OpenRouterBridge.CONTEXT_MIN_ROOM, 256);
        Assert.assertEquals(LlmSpikeGui.OpenRouterBridge.roomLeft(RECORDED), 262144 - 30497 - margin, "prompt contains at least");
        Assert.assertEquals(LlmSpikeGui.OpenRouterBridge.roomLeft(OPENAI), 128000 - 100000 - margin, "N in the messages");
        Assert.assertEquals(LlmSpikeGui.OpenRouterBridge.roomLeft(OPENAI_TOOLS), 128000 - 100000 - 1000 - margin,
                "the functions' tokens are part of the prompt too");
        Assert.assertEquals(LlmSpikeGui.OpenRouterBridge.roomLeft(refusal(18000, 32000)), 40000 - 18000 - margin, "requested about");
        // Under the minimum room after the margin: the prompt alone does not fit.
        Assert.assertEquals(LlmSpikeGui.OpenRouterBridge.roomLeft(refusal(40000 - margin - 255, 32000)), 0);
        Assert.assertEquals(LlmSpikeGui.OpenRouterBridge.roomLeft(refusal(40000 - margin - 256, 32000)), 256);
        Assert.assertEquals(LlmSpikeGui.OpenRouterBridge.roomLeft(refusal(45000, 32000)), 0);
        Assert.assertEquals(LlmSpikeGui.OpenRouterBridge.roomLeft("maximum context length is 1000 tokens"), -1, "no prompt size");
    }

    @Test
    public void otherProvidersWordingsAndA413AreContextRefusals() {
        for (String w : new String[] {"Prompt is too long: 210000 tokens > 200000 maximum", "Input would exceed context limit",
                "The input exceeds the maximum number of tokens", "Exceeded model token limit: 131072", RECORDED, OPENAI}) {
            Assert.assertTrue(LlmSpikeGui.OpenRouterBridge.contextLimitRefusal(400, "{\"error\":{\"message\":\"" + w + "\"}}"), w);
            Assert.assertTrue(LlmSpikeGui.OpenRouterBridge.contextLimitRefusal(413, "{\"error\":{\"message\":\"" + w + "\"}}"), w);
        }
        Assert.assertFalse(LlmSpikeGui.OpenRouterBridge.contextLimitRefusal(413, "{\"error\":{\"message\":\"Payload Too Large\"}}"));
        Assert.assertFalse(LlmSpikeGui.OpenRouterBridge.contextLimitRefusal(422, RECORDED), "not every 422 is the window");
    }

    @Test
    public void aRefusalNamingToolsStillDowngradesEvenWhenItMentionsTheContextLength() {
        LlmSpikeGui.OpenRouterBridge b = new LlmSpikeGui.OpenRouterBridge("ctxtools/smart", "deepseek/deepseek-v4-flash", null,
                base + "/tools", 5000);
        Assert.assertNull(b.chat("[{\"role\":\"user\",\"content\":\"hi\"}]", "[]", true));
        Assert.assertFalse(b.lastFailureWasContextLimit(), "a 400 naming tools is a downgrade, not the window");
        Assert.assertTrue(NativeTools.DOWNGRADED.contains("ctxtools/smart"));
    }
}
