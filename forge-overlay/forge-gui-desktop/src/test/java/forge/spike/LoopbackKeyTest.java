package forge.spike;

import org.testng.Assert;
import org.testng.annotations.Test;

/**
 * The OpenRouter bridge must never send OPENROUTER_API_KEY to a loopback endpoint (verifier BLOCKER,
 * 2026-09-07): the eval drivers auto-load secrets.env, so an operator running the acceptance suite's
 * loopback fake model would otherwise ship the real key over cleartext HTTP. The decision is a pure
 * function precisely so this can be asserted with a fake key without touching the environment.
 */
public class LoopbackKeyTest {
    @Test
    public void keyIsNeverSentToLoopback() {
        Assert.assertNull(LlmSpikeGui.OpenRouterBridge.authorizationHeader("sk-fake", "http://127.0.0.1:5555/v1"));
        Assert.assertNull(LlmSpikeGui.OpenRouterBridge.authorizationHeader("sk-fake", "http://localhost:5555/v1"));
        Assert.assertNull(LlmSpikeGui.OpenRouterBridge.authorizationHeader("sk-fake", "http://[::1]:5555/v1"));
    }

    @Test
    public void keyIsSentToARealEndpointAndOnlyWhenPresent() {
        Assert.assertEquals(LlmSpikeGui.OpenRouterBridge.authorizationHeader("sk-fake", "https://openrouter.ai/api/v1"), "Bearer sk-fake");
        Assert.assertNull(LlmSpikeGui.OpenRouterBridge.authorizationHeader(null, "https://openrouter.ai/api/v1"));
        Assert.assertNull(LlmSpikeGui.OpenRouterBridge.authorizationHeader("", "https://openrouter.ai/api/v1"));
        // An unset base URL means the real API: the key must go there, never be dropped.
        Assert.assertEquals(LlmSpikeGui.OpenRouterBridge.authorizationHeader("sk-fake", null), "Bearer sk-fake");
    }

    /** Critique V20: the key went to whatever host the base URL named. It goes to openrouter.ai (and its subdomains)
     *  or to the one host OPENROUTER_KEY_HOST names, nowhere else. */
    @Test
    public void keyGoesOnlyToOpenRouterOrTheNamedHost() {
        Assert.assertEquals(LlmSpikeGui.OpenRouterBridge.authorizationHeader("sk-fake", "https://openrouter.ai/api/v1", null), "Bearer sk-fake");
        Assert.assertEquals(LlmSpikeGui.OpenRouterBridge.authorizationHeader("sk-fake", "https://eu.openrouter.ai/api/v1", null), "Bearer sk-fake");
        Assert.assertNull(LlmSpikeGui.OpenRouterBridge.authorizationHeader("sk-fake", "https://api.example.com/v1", null));
        Assert.assertNull(LlmSpikeGui.OpenRouterBridge.authorizationHeader("sk-fake", "https://openrouter.ai.example.com/v1", null));
        Assert.assertNull(LlmSpikeGui.OpenRouterBridge.authorizationHeader("sk-fake", "https://api.example.com/v1", " "));
        Assert.assertEquals(LlmSpikeGui.OpenRouterBridge.authorizationHeader("sk-fake", "https://api.example.com/v1", "API.example.com"),
                "Bearer sk-fake");
        Assert.assertNull(LlmSpikeGui.OpenRouterBridge.authorizationHeader("sk-fake", "https://other.example.com/v1", "api.example.com"));
    }
}
