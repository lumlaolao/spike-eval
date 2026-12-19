package forge.spike;

import java.util.Set;
import java.util.TreeSet;

import org.testng.Assert;

/** The check every Surface*Test runs last: a model answered each surface hook the class owns through the live
 *  controller (one body, five classes). */
final class SurfaceHooks {
    private SurfaceHooks() { }

    static void assertEveryHookAnswered(Set<String> hooks, Set<String> answered) {
        Set<String> missing = new TreeSet<>(hooks);
        missing.removeAll(answered);
        Assert.assertTrue(missing.isEmpty(), "surface hooks no test here drives through the live controller: " + missing);
    }
}
