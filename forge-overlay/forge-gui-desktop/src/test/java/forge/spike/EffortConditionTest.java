package forge.spike;

import org.testng.Assert;
import org.testng.annotations.Test;

/** Reasoning effort is a named condition (owner, 2026-12-17): a value the model's endpoint does not accept is refused
 *  when the smart bridge is made, before the game's first call, never at it. */
public class EffortConditionTest {

    @Test
    public void anEffortTheGameModelDoesNotListIsRefused() {
        String why = LlmSpikeGui.OpenRouterBridge.effortRefusal("openai/gpt-6-luna", "medium");
        Assert.assertNotNull(why, "the game model lists max/high/low");
        Assert.assertTrue(why.contains("[high, low, max, none]"), why);
        for (String ok : new String[] {"low", "high", "max", "none"})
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
