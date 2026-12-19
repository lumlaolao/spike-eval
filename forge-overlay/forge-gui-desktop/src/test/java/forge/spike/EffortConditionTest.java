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
}
