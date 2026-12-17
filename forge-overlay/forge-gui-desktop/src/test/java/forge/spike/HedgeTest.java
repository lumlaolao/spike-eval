package forge.spike;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.testng.Assert;
import org.testng.annotations.AfterClass;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The hedged request (HttpDeadline.HEDGE_MS): a call that has sent no reply byte (keep-alive whitespace does not count)
 * for the hedge delay gets one identical second request, and the first answer of the two is taken. Every server here
 * is loopback; nothing can reach openrouter.ai, and the bridge sends no key to a loopback endpoint.
 */
@Test(singleThreaded = true)
public class HedgeTest {

    private static final String ANSWER = "{\"choices\":[{\"message\":{\"content\":\"CHOICE: 1\"},\"finish_reason\":\"stop\"}],"
            + "\"usage\":{\"prompt_tokens\":%d,\"completion_tokens\":%d}}";
    private static final long HEDGE = 300, BUDGET = 8000;

    private HttpServer server;
    private String base;
    private final AtomicInteger stallCalls = new AtomicInteger(), normalCalls = new AtomicInteger(),
            bothCalls = new AtomicInteger();
    private volatile CountDownLatch secondArrived;

    @BeforeClass
    public void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        // The provider's stall: headers, then keep-alive spaces and never an answer. The second request answers at once.
        server.createContext("/stall/chat/completions", ex -> {
            drain(ex);
            if (stallCalls.incrementAndGet() == 1) keepAlive(ex, 10_000, null);
            else respond(ex, String.format(ANSWER, 40, 4));
        });
        server.createContext("/normal/chat/completions", ex -> {
            drain(ex);
            normalCalls.incrementAndGet();
            respond(ex, String.format(ANSWER, 30, 3));
        });
        // Both are billed: the first stalls until the hedge arrives, then starts its reply and finishes it 400 ms later;
        // the hedge answers 100 ms after it arrives, so it is taken first while the first is already being billed.
        server.createContext("/both/chat/completions", ex -> {
            drain(ex);
            if (bothCalls.incrementAndGet() == 1) keepAlive(ex, 10_000, String.format(ANSWER, 100, 10));
            else { secondArrived.countDown(); sleep(100); respond(ex, String.format(ANSWER, 50, 5)); }
        });
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterClass(alwaysRun = true)
    public void stop() { if (server != null) server.stop(0); }

    @AfterMethod(alwaysRun = true)
    public void restore() { HttpDeadline.HEDGE_MS = HttpDeadline.hedgeFromEnv(); }

    /** Keep-alive spaces until {@code ms} elapse or, with a reply, until the hedge arrives; then the reply in two parts. */
    private void keepAlive(HttpExchange ex, long ms, String reply) {
        try {
            ex.sendResponseHeaders(200, 0);
            try (OutputStream os = ex.getResponseBody()) {
                long until = System.currentTimeMillis() + ms;
                while (System.currentTimeMillis() < until) {
                    if (reply != null && secondArrived.await(50, TimeUnit.MILLISECONDS)) break;
                    os.write(' ');
                    os.flush();
                    if (reply == null) sleep(50);
                }
                if (reply != null) {
                    byte[] b = reply.getBytes(StandardCharsets.UTF_8);
                    os.write(b, 0, 10); os.flush();
                    sleep(400);
                    os.write(b, 10, b.length - 10); os.flush();
                }
            }
        } catch (Exception ignore) { /* the client hung up: the point of a cancelled request */ }
    }

    private static void respond(HttpExchange ex, String body) {
        try {
            byte[] b = body.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(b); }
        } catch (Exception ignore) { }
    }

    private static void drain(HttpExchange ex) {
        try (InputStream in = ex.getRequestBody()) { while (in.read(new byte[4096]) > 0) { } } catch (Exception ignore) { }
    }

    private static void sleep(long ms) { try { Thread.sleep(ms); } catch (InterruptedException ignore) { } }

    private LlmSpikeGui.OpenRouterBridge bridge(String path) {
        return new LlmSpikeGui.OpenRouterBridge("hedge-" + path + "/smart", "deepseek/deepseek-v4-flash", null,
                base + "/" + path, BUDGET);
    }

    @Test
    public void aStalledFirstRequestIsBeatenByTheHedge() {
        stallCalls.set(0);
        HttpDeadline.HEDGE_MS = HEDGE;
        LlmSpikeGui.OpenRouterBridge b = bridge("stall");
        int hedged0 = LlmSpikeGui.OpenRouterBridge.hedgedCalls.getOrDefault("hedge-stall", 0);
        int wins0 = LlmSpikeGui.OpenRouterBridge.hedgeWins.getOrDefault("hedge-stall", 0);
        long t0 = System.currentTimeMillis();
        Assert.assertEquals(b.ask("what is the play?"), "CHOICE: 1");
        long ms = System.currentTimeMillis() - t0;
        Assert.assertTrue(ms < 3000, "the hedge answered, not the stall: " + ms + " ms");
        Assert.assertEquals(stallCalls.get(), 2, "one hedge, no more");
        String h = b.getLastHedge();
        Assert.assertNotNull(h, "the hedge is on the row");
        Assert.assertTrue(h.contains("\"hedge_winner\":\"hedge\"") && h.contains("\"hedge_both_billed\":false"), h);
        Assert.assertEquals(LlmSpikeGui.OpenRouterBridge.hedgedCalls.get("hedge-stall") - hedged0, 1, "counted once");
        Assert.assertEquals(LlmSpikeGui.OpenRouterBridge.hedgeWins.get("hedge-stall") - wins0, 1);
        Assert.assertEquals(b.getBilledPromptTokens(), 40L, "the stalled request sent nothing to bill");
    }

    @Test
    public void aNormalRequestIsNeverHedged() {
        normalCalls.set(0);
        HttpDeadline.HEDGE_MS = HEDGE;
        LlmSpikeGui.OpenRouterBridge b = bridge("normal");
        for (int i = 0; i < 3; i++) Assert.assertEquals(b.ask("what is the play?"), "CHOICE: 1");
        Assert.assertEquals(normalCalls.get(), 3, "one request a call");
        Assert.assertNull(b.getLastHedge());
        Assert.assertNull(LlmSpikeGui.OpenRouterBridge.hedgedCalls.get("hedge-normal"));
    }

    /** One decision gets one answer: the call returns once, counted once, however many requests raced. */
    @Test
    public void aHedgeNeverProducesTwoAnswers() {
        stallCalls.set(0);
        HttpDeadline.HEDGE_MS = HEDGE;
        LlmSpikeGui.OpenRouterBridge b = bridge("stall");
        int before = b.getCalls();
        Assert.assertEquals(b.ask("what is the play?"), "CHOICE: 1");
        Assert.assertEquals(b.getCalls() - before, 1, "one reply for one ask");
        sleep(500);
        Assert.assertEquals(stallCalls.get(), 2, "the stalled request was cancelled, not answered again");
    }

    @Test
    public void bothRequestsAreBilledWhenBothCameBack() {
        bothCalls.set(0);
        secondArrived = new CountDownLatch(1);
        HttpDeadline.HEDGE_MS = HEDGE;
        LlmSpikeGui.OpenRouterBridge b = bridge("both");
        Assert.assertEquals(b.ask("what is the play?"), "CHOICE: 1");
        Assert.assertTrue(b.getLastHedge().contains("\"hedge_both_billed\":true"), b.getLastHedge());
        Assert.assertEquals(b.getBilledPromptTokens(), 150L, "50 for the hedge's reply and 100 for the first's");
        Assert.assertEquals(b.getBilledCompletionTokens(), 15L);
    }

    @Test
    public void zeroTurnsTheHedgeOff() {
        stallCalls.set(0);
        HttpDeadline.HEDGE_MS = 0;
        LlmSpikeGui.OpenRouterBridge b = new LlmSpikeGui.OpenRouterBridge("hedge-off/smart", "deepseek/deepseek-v4-flash",
                null, base + "/stall", 1500);
        Assert.assertNull(b.ask("what is the play?"), "the stall runs to the deadline");
        Assert.assertEquals(stallCalls.get(), 1);
        Assert.assertNull(b.getLastHedge());
    }
}
