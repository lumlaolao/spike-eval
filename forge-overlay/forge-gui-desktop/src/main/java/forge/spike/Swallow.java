package forge.spike;

import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Every exception the harness catches and does not otherwise report (an empty catch) is noted here, by a stable site
 * tag: a swallowed exception in the observation is part of the state silently missing from what the model reads, in
 * the menu builder a legal action silently missing (STANDARDS section 4, "No silent fallbacks";
 * research_notes/plan/CENSUS.md). The first {@link #LOGGED} per site and exception class are printed to the game log as
 * {@code [SWALLOWED] site Class: message @ frame}; the game line carries the total and the count per site
 * ({@code swallowed}, {@code swallowed_sites}). A site whose tag ends in {@code (expected)} is a real control path (a
 * parse probe, an optional lookup); it is still counted.
 */
final class Swallow {
    static final int LOGGED = 3;
    private static final Map<String, AtomicInteger> COUNTS = new ConcurrentHashMap<>();

    private Swallow() { }

    static void note(String site, Throwable e) {
        String cls = e == null ? "null" : e.getClass().getSimpleName();
        int n = COUNTS.computeIfAbsent(site + " " + cls, k -> new AtomicInteger()).incrementAndGet();
        if (n <= LOGGED) {
            String frame = "";
            if (e != null && e.getStackTrace().length > 0) frame = " @ " + e.getStackTrace()[0];
            String msg = e == null ? "" : String.valueOf(e.getMessage()).replace('\n', ' ');
            if (msg.length() > 200) msg = msg.substring(0, 200);
            System.out.println("[SWALLOWED] " + site + " " + cls + ": " + msg + frame);
        }
    }

    /** Every note since the last {@link #reset}. */
    static int total() {
        int t = 0;
        for (AtomicInteger a : COUNTS.values()) t += a.get();
        return t;
    }

    /** Notes per site (exception classes summed), sorted by site. */
    static Map<String, Integer> bySite() {
        Map<String, Integer> out = new TreeMap<>();
        for (Map.Entry<String, AtomicInteger> e : COUNTS.entrySet()) {
            String k = e.getKey();
            out.merge(k.substring(0, k.lastIndexOf(' ')), e.getValue().get(), Integer::sum);
        }
        return out;
    }

    /** Notes outside the {@code (expected)} sites. */
    static int unexpected() {
        int t = 0;
        for (Map.Entry<String, Integer> e : bySite().entrySet()) if (!e.getKey().endsWith("(expected)")) t += e.getValue();
        return t;
    }

    /** The game line's fields: {@code "swallowed":N,"swallowed_sites":{"site":n,...}} (additive). */
    static String gameLineFields() {
        StringBuilder b = new StringBuilder(",\"swallowed\":").append(total()).append(",\"swallowed_sites\":{");
        boolean first = true;
        for (Map.Entry<String, Integer> e : bySite().entrySet()) {
            if (!first) b.append(',');
            first = false;
            b.append('"').append(e.getKey().replace("\\", "\\\\").replace("\"", "\\\"")).append("\":").append(e.getValue());
        }
        return b.append('}').toString();
    }

    static void reset() { COUNTS.clear(); }
}
