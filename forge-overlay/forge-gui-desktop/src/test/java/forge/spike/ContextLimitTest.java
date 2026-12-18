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
    private final List<Integer> shrinkSent = new CopyOnWriteArrayList<>(), fullSent = new CopyOnWriteArrayList<>();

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
        // The prompt alone is past the window: nothing the bridge may cut makes it fit.
        server.createContext("/full/chat/completions", ex -> {
            int mt = maxTokens(ex);
            fullSent.add(mt);
            respond(ex, 400, refusal(45000, mt));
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
        Assert.assertEquals(shrinkSent, List.of(32000, 22000), "one retry, max_tokens cut to the 22000 the window leaves");
        Assert.assertNotNull(b.getLastContextLimit());
        Assert.assertTrue(b.getLastContextLimit().contains("\"context_limit\":\"max-tokens-reduced\"")
                && b.getLastContextLimit().contains("\"max_tokens_sent\":22000"), b.getLastContextLimit());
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
        Assert.assertEquals(LlmSpikeGui.OpenRouterBridge.roomLeft(refusal(18000, 32000)), 22000);
        Assert.assertEquals(LlmSpikeGui.OpenRouterBridge.roomLeft("{\"error\":{\"message\":\"context_length_exceeded\"}}"), -1);
    }
}
