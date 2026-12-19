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
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Defect D2 at the seat: a decision whose model endpoint refuses for its context length, in the wording on record
 * (docs/harness/PUZZLE-COMPARISON.md:94), is sent once more with the room the refusal states, never when the prompt
 * alone does not fit, and is lost under its own cause: the row says (context-limit), the context-limit count is 1 and
 * the dead-bridge count stays 0. Loopback only: no key, no egress.
 */
@Test(singleThreaded = true)
public class ContextLimitSeatTest {
    private static final Pattern MAX_TOKENS = Pattern.compile("\"max_tokens\":(\\d+)");
    private HttpServer server;
    private String base;
    private final List<Integer> sent = new CopyOnWriteArrayList<>();

    /** The recorded wording, with a 40000-token window and a prompt of {@code prompt} tokens. Always a refusal. */
    private static String recorded(int prompt, int maxTokens) {
        return "{\"error\":{\"message\":\"This endpoint's maximum context length is 40000 tokens. However, you requested "
                + maxTokens + " output tokens and your prompt contains at least " + prompt + " input tokens.\",\"code\":400}}";
    }

    @BeforeClass
    public void start() throws Exception {
        new LineFindingProbeTest().initializeModel();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        for (int prompt : new int[] {18000, 45000}) {
            server.createContext("/p" + prompt + "/chat/completions", ex -> {
                Matcher m = MAX_TOKENS.matcher(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                int mt = m.find() ? Integer.parseInt(m.group(1)) : -1;
                sent.add(mt);
                byte[] b = recorded(prompt, mt).getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(400, b.length);
                try (OutputStream os = ex.getResponseBody()) { os.write(b); }
            });
        }
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterClass(alwaysRun = true)
    public void stop() { if (server != null) server.stop(0); }

    private void decisionLostToTheWindow(int prompt, List<Integer> expectSent) {
        sent.clear();
        Game g = LineFindingProbeTest.bareGame(PhaseType.MAIN1);
        LineFindingProbeTest.card("Mountain", g.getPlayers().get(0), ZoneType.Hand);
        LLMBridge model = new LlmSpikeGui.OpenRouterBridge("Seat/smart", "deepseek/deepseek-v4-flash", null,
                base + "/p" + prompt, 5000);
        LlmSpikeGui.PlayerControllerLLM seat = new LlmSpikeGui.PlayerControllerLLM(g, g.getPlayers().get(0),
                new forge.ai.LobbyPlayerAi("Seat", null), "Seat", "", model, model, "llm");
        int ctx0 = LlmSpikeGui.contextLimits.getOrDefault("Seat", 0), down0 = LlmSpikeGui.bridgeDownDecisions("Seat");
        String log = LineFindingProbeTest.logOf(() -> Assert.assertNull(seat.chooseSpellAbilityToPlay(), "a lost play passes"));
        Assert.assertEquals(sent, expectSent, log);
        Assert.assertTrue(log.contains("play(context-limit)->PASS"), log);
        Assert.assertEquals(LlmSpikeGui.contextLimits.getOrDefault("Seat", 0) - ctx0, 1, "one decision lost to the window");
        Assert.assertEquals(LlmSpikeGui.bridgeDownDecisions("Seat") - down0, 0, "the window is not a dead bridge");
    }

    @Test
    public void roomStatedIsSentOnceMoreWithTheRoomLessTheMargin() {
        decisionLostToTheWindow(18000, List.of(32000, 40000 - 18000 - LlmSpikeGui.OpenRouterBridge.CONTEXT_SAFETY_MARGIN));
    }

    @Test
    public void aPromptPastTheWindowIsNotSentAgain() {
        decisionLostToTheWindow(45000, List.of(32000));
    }

    /** A streak of decisions lost to the window trips the circuit breaker, and its line names the window, not the bridge. */
    @Test
    public void theCircuitBreakerNamesTheContextLimitWhenItIsTheStreak() {
        Game g = LineFindingProbeTest.bareGame(PhaseType.MAIN1);
        LineFindingProbeTest.card("Mountain", g.getPlayers().get(0), ZoneType.Hand);
        LLMBridge model = new LlmSpikeGui.OpenRouterBridge("Seat/smart", "deepseek/deepseek-v4-flash", null, base + "/p45000", 5000);
        LlmSpikeGui.PlayerControllerLLM seat = new LlmSpikeGui.PlayerControllerLLM(g, g.getPlayers().get(0),
                new forge.ai.LobbyPlayerAi("Seat", null), "Seat", "", model, model, "llm");
        String log = LineFindingProbeTest.logOf(() -> {
            for (int i = 0; i < LlmSpikeGui.PlayerControllerLLM.BREAKER_STREAK; i++) seat.chooseSpellAbilityToPlay();
        });
        Assert.assertTrue(log.contains("[CIRCUIT-BREAKER] 5 consecutive context-limit refusals"), log);
    }
}
