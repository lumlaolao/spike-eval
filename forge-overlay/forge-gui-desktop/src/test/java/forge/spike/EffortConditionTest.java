package forge.spike;

import org.testng.Assert;
import org.testng.annotations.Test;

/** Reasoning effort is a named condition (owner, 2026-12-17): a value the model's endpoint does not accept is refused
 *  when the smart bridge is made, before the game's first call, never at it. */
public class EffortConditionTest {

    @Test
    public void anEffortTheGameModelDoesNotListIsRefused() {
        // OpenRouter's listing of 2026-12-19: max, xhigh, high, medium, low, none. "minimal" is in the vocabulary
        // (EFFORTS) and not in the game model's list.
        String why = LlmSpikeGui.OpenRouterBridge.effortRefusal("openai/gpt-6-luna", "minimal");
        Assert.assertNotNull(why, "the game model does not list minimal");
        Assert.assertTrue(why.contains("[high, low, max, medium, none, xhigh]"), why);
        for (String ok : new String[] {"low", "medium", "high", "xhigh", "max", "none"})
            Assert.assertNull(LlmSpikeGui.OpenRouterBridge.effortRefusal("openai/gpt-6-luna", ok), ok);
    }

    @Test
    public void aValueOutsideOpenRoutersVocabularyIsRefusedForAnyModel() {
        Assert.assertNotNull(LlmSpikeGui.OpenRouterBridge.effortRefusal("deepseek/deepseek-v4-flash", "extreme"));
        Assert.assertNull(LlmSpikeGui.OpenRouterBridge.effortRefusal("deepseek/deepseek-v4-flash", "medium"));
    }

    @Test
    public void unsetSendsNoneAndIsNeverRefused() {
        Assert.assertNull(LlmSpikeGui.OpenRouterBridge.effortRefusal("openai/gpt-6-luna", null));
    }

    /** The constructor path: a child JVM with SMART_REASONING_EFFORT=minimal builds the game model's smart bridge (a
     *  loopback endpoint: no key, no egress, nothing is sent) and the bridge refuses before any call. */
    @Test
    public void theSmartBridgeRefusesAnUnlistedEffortFromTheEnvironmentWhenMade() throws Exception {
        ProcessBuilder pb = new ProcessBuilder(System.getProperty("java.home") + "/bin/java", "-cp",
                System.getProperty("java.class.path"), Probe.class.getName()).redirectErrorStream(true);
        pb.environment().put("SMART_REASONING_EFFORT", "minimal");
        pb.environment().remove("OPENROUTER_ALLOW_EGRESS");
        Process proc = pb.start();
        String out = new String(proc.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        Assert.assertTrue(proc.waitFor(60, java.util.concurrent.TimeUnit.SECONDS));
        Assert.assertTrue(out.contains("REFUSED SMART_REASONING_EFFORT=minimal is not an effort openai/gpt-6-luna accepts"),
                out);
    }

    /** Builds the smart bridge under the child's environment and prints what happened. */
    public static final class Probe {
        public static void main(String[] args) {
            try {
                new LlmSpikeGui.OpenRouterBridge("Seat/smart", "openai/gpt-6-luna", null, "http://127.0.0.1:9", 5000);
                System.out.println("MADE");
            } catch (IllegalArgumentException e) {
                System.out.println("REFUSED " + e.getMessage());
            }
        }
    }
}
