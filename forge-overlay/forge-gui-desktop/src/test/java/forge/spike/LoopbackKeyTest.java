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
        Assert.assertNull(OpenRouterBridge.authorizationHeader("sk-fake", "http://127.0.0.1:5555/v1"));
        Assert.assertNull(OpenRouterBridge.authorizationHeader("sk-fake", "http://localhost:5555/v1"));
        Assert.assertNull(OpenRouterBridge.authorizationHeader("sk-fake", "http://[::1]:5555/v1"));
    }

    /** An ask's number goes to a loopback endpoint only, and each new ask gets the next one: a local training
     *  environment tells by it a retry from a new ask with the same messages; a provider is sent nothing new. */
    @Test
    public void theAsksNumberGoesToLoopbackOnly() {
        Assert.assertEquals(OpenRouterBridge.askHeader(7L, "http://127.0.0.1:5555/v1"), "7");
        Assert.assertEquals(OpenRouterBridge.askHeader(7L, "http://localhost:5555/v1"), "7");
        Assert.assertNull(OpenRouterBridge.askHeader(7L, "https://openrouter.ai/api/v1"));
        Assert.assertNull(OpenRouterBridge.askHeader(7L, null), "an unset base URL is the real API");
        Assert.assertNull(OpenRouterBridge.askHeader(null, "http://127.0.0.1:5555/v1"), "no ask in progress");
        long first = OpenRouterBridge.newAsk();
        Assert.assertEquals(OpenRouterBridge.ASK_ID.get(), Long.valueOf(first));
        Assert.assertEquals(OpenRouterBridge.newAsk(), first + 1);
    }

    @Test
    public void keyIsSentToARealEndpointAndOnlyWhenPresent() {
        Assert.assertEquals(OpenRouterBridge.authorizationHeader("sk-fake", "https://openrouter.ai/api/v1"), "Bearer sk-fake");
        Assert.assertNull(OpenRouterBridge.authorizationHeader(null, "https://openrouter.ai/api/v1"));
        Assert.assertNull(OpenRouterBridge.authorizationHeader("", "https://openrouter.ai/api/v1"));
        // An unset base URL means the real API: the key must go there, never be dropped.
        Assert.assertEquals(OpenRouterBridge.authorizationHeader("sk-fake", null), "Bearer sk-fake");
    }

    /** Critique V20: the key went to whatever host the base URL named. It goes to openrouter.ai (and its subdomains)
     *  or to the one host OPENROUTER_KEY_HOST names, nowhere else. */
    @Test
    public void keyGoesOnlyToOpenRouterOrTheNamedHost() {
        Assert.assertEquals(OpenRouterBridge.authorizationHeader("sk-fake", "https://openrouter.ai/api/v1", null), "Bearer sk-fake");
        Assert.assertEquals(OpenRouterBridge.authorizationHeader("sk-fake", "https://eu.openrouter.ai/api/v1", null), "Bearer sk-fake");
        Assert.assertNull(OpenRouterBridge.authorizationHeader("sk-fake", "https://api.example.com/v1", null));
        Assert.assertNull(OpenRouterBridge.authorizationHeader("sk-fake", "https://openrouter.ai.example.com/v1", null));
        Assert.assertNull(OpenRouterBridge.authorizationHeader("sk-fake", "https://api.example.com/v1", " "));
        Assert.assertEquals(OpenRouterBridge.authorizationHeader("sk-fake", "https://api.example.com/v1", "API.example.com"),
                "Bearer sk-fake");
        Assert.assertNull(OpenRouterBridge.authorizationHeader("sk-fake", "https://other.example.com/v1", "api.example.com"));
    }
}
