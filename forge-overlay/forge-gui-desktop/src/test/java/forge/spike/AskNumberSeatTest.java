package forge.spike;

import com.sun.net.httpserver.HttpServer;
import forge.game.Game;
import forge.game.phase.PhaseType;
import forge.game.zone.ZoneType;
import org.testng.Assert;
import org.testng.annotations.AfterClass;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * The seat numbers its model requests on a loopback endpoint (header X-Harness-Ask), as a real seat sends them: a
 * retry of one request keeps its number and the next decision gets a new one. eval/rl's server tells by it a retry
 * from a new ask with byte-identical messages (two Glacial Rays spliced onto one spell ask one target question
 * twice; the second was answered with the first's action). The endpoint here always fails, so each decision is the
 * request and its retries. Loopback only: no key, no egress.
 */
@Test(singleThreaded = true)
public class AskNumberSeatTest {
    private HttpServer server;
    private String base;
    private final List<String> numbers = new CopyOnWriteArrayList<>();

    @BeforeClass
    public void start() throws Exception {
        new LineFindingProbeTest().initializeModel();
        QuickRetries.on();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", ex -> {
            ex.getRequestBody().readAllBytes();
            numbers.add(String.valueOf(ex.getRequestHeaders().getFirst("X-Harness-Ask")));
            // 400, not a 5xx: a 5xx waits the provider backoff (5 s, then 20 s) before each retry.
            byte[] b = "{\"error\":{\"message\":\"down\",\"code\":400}}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(400, b.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(b); }
        });
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterClass(alwaysRun = true)
    public void stop() {
        QuickRetries.off();
        if (server != null) server.stop(0);
    }

    @Test
    public void aRetryKeepsItsNumberAndTheNextDecisionGetsANewOne() {
        Game g = LineFindingProbeTest.bareGame(PhaseType.MAIN1);
        LineFindingProbeTest.card("Mountain", g.getPlayers().get(0), ZoneType.Hand);
        LLMBridge model = new OpenRouterBridge("Seat/smart", "deepseek/deepseek-v4-flash", null, base, 5000);
        PlayerControllerLLM seat = new PlayerControllerLLM(g, g.getPlayers().get(0),
                new forge.ai.LobbyPlayerAi("Seat", null), "Seat", "", model, model, "llm");
        LineFindingProbeTest.logOf(() -> seat.chooseSpellAbilityToPlay());
        List<String> first = List.copyOf(numbers);
        LineFindingProbeTest.logOf(() -> seat.chooseSpellAbilityToPlay());
        List<String> second = numbers.subList(first.size(), numbers.size());
        Assert.assertTrue(first.size() > 1, "the failing request was not retried: " + numbers);
        Assert.assertFalse(first.contains("null"), "a request carried no number: " + numbers);
        Assert.assertEquals(new LinkedHashSet<>(first).size(), 1, "a retry got a number of its own: " + numbers);
        Assert.assertFalse(second.isEmpty(), "the second decision sent nothing: " + numbers);
        Set<String> both = new LinkedHashSet<>(numbers);
        Assert.assertEquals(both.size(), 2, "the second decision did not get one new number: " + numbers);
    }
}
