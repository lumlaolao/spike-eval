package forge.spike;

import org.testng.Assert;
import org.testng.annotations.Test;

/** The swallowed-exception census (research_notes/plan/CENSUS.md): counts per site, the game line's fields. */
public class SwallowTest {

    @Test
    public void notesAreCountedPerSiteAndWrittenOnTheGameLine() {
        Swallow.reset();
        Swallow.note("SeatObservation.describe#1", new IllegalStateException("no zone"));
        Swallow.note("SeatObservation.describe#1", new NullPointerException());
        Swallow.note("LlmSpikeGui.parse#1 (expected)", new NumberFormatException("x"));
        Assert.assertEquals(Swallow.total(), 3);
        Assert.assertEquals(Swallow.unexpected(), 2, "the expected site is counted apart");
        Assert.assertEquals(Swallow.bySite().get("SeatObservation.describe#1"), Integer.valueOf(2), "classes summed per site");
        Assert.assertEquals(Swallow.gameLineFields(),
                ",\"swallowed\":3,\"swallowed_sites\":{\"LlmSpikeGui.parse#1 (expected)\":1,\"SeatObservation.describe#1\":2}");
        Swallow.reset();
        Assert.assertEquals(Swallow.gameLineFields(), ",\"swallowed\":0,\"swallowed_sites\":{}");
    }
}
