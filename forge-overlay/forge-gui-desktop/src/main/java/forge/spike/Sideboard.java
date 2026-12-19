package forge.spike;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import forge.deck.CardPool;
import forge.item.PaperCard;

/**
 * The sideboard ask of a best-of-three match (MATCH=bo3; design full-play #5): before games 2 and 3 a model seat
 * with a sideboard may swap cards between its main deck and its sideboard, answered with the answer tool's `swaps`
 * field. Pure: parsing, the legality check, the question and the new main deck, so each is tested without a game.
 *
 * The rule is kept simple: the total count out equals the total count in, so the deck's size never changes.
 */
final class Sideboard {
    private Sideboard() {}

    /** The answer's swaps: card name to count, each way, in the order given (a name given twice, in any case, is summed
     *  under its first spelling). */
    static final class Swaps {
        final Map<String, Integer> out = new LinkedHashMap<>(), in = new LinkedHashMap<>();
        static Swaps none() { return new Swaps(); }
        int countOut() { return out.values().stream().mapToInt(Integer::intValue).sum(); }
        int countIn() { return in.values().stream().mapToInt(Integer::intValue).sum(); }
        boolean isEmpty() { return out.isEmpty() && in.isEmpty(); }
        /** "OUT 2 Mountain; IN 2 Island", or "NONE": the row's raw_reply line. */
        String render() {
            if (isEmpty()) return "NONE";
            return "OUT " + listed(out) + "; IN " + listed(in);
        }
        private static String listed(Map<String, Integer> m) {
            if (m.isEmpty()) return "nothing";
            List<String> b = new ArrayList<>();
            for (Map.Entry<String, Integer> e : m.entrySet()) b.add(e.getValue() + " " + e.getKey());
            return String.join(", ", b);
        }
    }

    /** The `swaps` field's description, for the shared and the per-decision schema. */
    static final String RULE = "For a sideboard decision only (asked before games 2 and 3 of a match): the cards to take "
            + "OUT of your main deck and to put IN from your sideboard, each as {\"name\": the card's exact name as listed, "
            + "\"count\": how many}. The total count out must equal the total count in, so your deck keeps its size. Omit "
            + "it, or leave both lists empty, to keep your deck as it is.";

    /** Reads `swaps` (null or absent: no swaps). An error for the model, or null with {@code into} filled. */
    static String parse(JsonElement v, Swaps into) {
        if (v == null || v.isJsonNull()) return null;
        if (!v.isJsonObject()) return "`swaps` is an object with `out` and `in`, each a list of {\"name\", \"count\"}.";
        JsonObject o = v.getAsJsonObject();
        for (String k : o.keySet())
            if (!"out".equals(k) && !"in".equals(k)) return "`swaps` has no field `" + k + "`; it has `out` and `in`.";
        String e = side(o.get("out"), "out", into.out);
        return e != null ? e : side(o.get("in"), "in", into.in);
    }

    private static String side(JsonElement v, String which, Map<String, Integer> into) {
        if (v == null || v.isJsonNull()) return null;
        if (!v.isJsonArray()) return "`swaps." + which + "` is a list of {\"name\": ..., \"count\": ...}.";
        for (JsonElement e : v.getAsJsonArray()) {
            if (!e.isJsonObject()) return "each entry of `swaps." + which + "` is {\"name\": ..., \"count\": ...}.";
            JsonObject o = e.getAsJsonObject();
            JsonElement n = o.get("name"), c = o.get("count");
            String name = n != null && n.isJsonPrimitive() ? n.getAsString().replaceAll("\\s+", " ").trim() : "";
            if (name.isEmpty()) return "each entry of `swaps." + which + "` needs a card `name`.";
            int count;
            try {
                java.math.BigDecimal d = c == null || !c.isJsonPrimitive() ? null : new java.math.BigDecimal(c.getAsString().trim());
                count = d == null ? 0 : d.intValueExact();
            } catch (RuntimeException ex) { count = 0; }
            if (count < 1) return "the `count` of \"" + name + "\" in `swaps." + which + "` must be a whole number of at least 1.";
            // One name in any case is one card: summed under the spelling first given, so check() sees the total.
            String key = name;
            for (String k : into.keySet()) if (k.equalsIgnoreCase(name)) { key = k; break; }
            into.merge(key, count, Integer::sum);
        }
        return null;
    }

    /** Card name to count, sorted by name. */
    static Map<String, Integer> counted(CardPool pool) {
        Map<String, Integer> m = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        if (pool != null) for (Map.Entry<PaperCard, Integer> e : pool) m.merge(e.getKey().getName(), e.getValue(), Integer::sum);
        return m;
    }

    /** Whether the swaps are legal for this main deck and sideboard (names to counts): an error, or null. Empty swaps
     *  (no change) are legal. */
    static String check(Swaps s, Map<String, Integer> main, Map<String, Integer> side) {
        if (s == null || s.isEmpty()) return null;
        String e = present(s.out, main, "main deck");
        if (e != null) return e;
        e = present(s.in, side, "sideboard");
        if (e != null) return e;
        if (s.countOut() != s.countIn())
            return "you take out " + s.countOut() + " and put in " + s.countIn() + "; the two totals must be equal, so your "
                    + "deck keeps its size.";
        return null;
    }

    private static String present(Map<String, Integer> asked, Map<String, Integer> zone, String zoneName) {
        for (Map.Entry<String, Integer> e : asked.entrySet()) {
            Integer have = zone.get(e.getKey());
            if (have == null) return "\"" + e.getKey() + "\" is not in your " + zoneName + ".";
            if (e.getValue() > have)
                return "your " + zoneName + " has " + have + " " + e.getKey() + ", not " + e.getValue() + ".";
        }
        return null;
    }

    /** The new main deck after legal swaps: {@code count} copies of each name out of the main deck, and in from the
     *  sideboard (which printing is any held). The engine puts the rest in the sideboard (Match.prepareAllZones). */
    static List<PaperCard> apply(CardPool main, CardPool side, Swaps s) {
        List<PaperCard> next = new ArrayList<>(main.toFlatList());
        for (Map.Entry<String, Integer> e : s.out.entrySet())
            for (int i = 0; i < e.getValue(); i++) next.remove(find(next, e.getKey()));
        List<PaperCard> pool = new ArrayList<>(side.toFlatList());
        for (Map.Entry<String, Integer> e : s.in.entrySet())
            for (int i = 0; i < e.getValue(); i++) {
                PaperCard c = find(pool, e.getKey());
                pool.remove(c);
                next.add(c);
            }
        return next;
    }

    private static PaperCard find(List<PaperCard> cards, String name) {
        for (PaperCard c : cards) if (c.getName().equalsIgnoreCase(name)) return c;
        throw new IllegalStateException("no " + name + " (checked before)");
    }

    /** The question: the match so far, then the main deck and the sideboard as counted names, then the rules text of
     *  each sideboard card once ({@code sideText}: LlmSpikeGui.cardText, as YOUR CARDS renders the deck's). */
    static String question(String matchSoFar, Map<String, Integer> main, Map<String, Integer> side, String sideText) {
        StringBuilder b = new StringBuilder();
        if (matchSoFar != null && !matchSoFar.isEmpty()) b.append(matchSoFar).append('\n');
        b.append(block("YOUR MAIN DECK", main)).append(block("YOUR SIDEBOARD", side));
        if (sideText != null && !sideText.isEmpty())
            b.append("YOUR SIDEBOARD CARDS (what each card in your sideboard does):\n").append(sideText);
        b.append("DECISION: Sideboard for the next game. You may swap cards between your main deck and your sideboard: "
                + "name the cards to take out and the cards to put in, by name and count; the total out must equal the "
                + "total in, so your deck keeps its size. No swaps keeps your deck as it is.\n");
        return b.toString();
    }

    private static String block(String head, Map<String, Integer> m) {
        int n = m.values().stream().mapToInt(Integer::intValue).sum();
        StringBuilder b = new StringBuilder(head).append(" (").append(n).append(n == 1 ? " card" : " cards").append("):\n");
        for (Map.Entry<String, Integer> e : m.entrySet()) b.append("  ").append(e.getValue()).append(' ').append(e.getKey()).append('\n');
        return b.toString();
    }
}
