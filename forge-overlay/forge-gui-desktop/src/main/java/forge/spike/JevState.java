package forge.spike;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/**
 * The state a decision model reads under DecisionsBridge v4: the seat's preamble and the ask's messages, as the harness
 * renders them for every seat, cut into named fields that the questions point at by path (TypeSafe's state guide:
 * "use an object ... so each part of the state has a descriptive name"). Nothing the seat is shown about the game is
 * dropped: every observation line lands in a field, an unrecognised one in `other`. Left out is only what a decision
 * model cannot act on: the parts of the preamble about the `answer` and `set_plan` calls, lookups, plans and notes,
 * and the decision's own answer instructions (which field to fill, `yield`, `profile`, `lines`). The options are not
 * repeated here; they are the questions' criteria.
 *
 * <p>Fields: `goal` (the preamble's opening and any puzzle brief), `your_deck`, `turn` (the header), `you`,
 * `opponents` (one entry per OPP block), the named observation sections (`stack`, `combat`, `facts`, `history`,
 * `recent_events`, `reveals`, ...), `your_choices_this_turn` (the seat's own earlier answers this turn, kept by the
 * bridge) and `decision` (`asks`, and `rejected_last` on a correction round).
 *
 * <p>Size: OpenRouter runs a request of more than about 32,000 bytes in TypeSafe's slower, less accurate long-context
 * mode, so the state with its largest question is kept under {@link #MAX_BYTES}: the oldest `reveals`, then the oldest
 * `history`, then the oldest `recent_events` entries are dropped first, and the state says how many were.
 */
final class JevState {
    /** The request budget: state plus its largest question, in UTF-8 bytes (docs/harness/MODEL-LIMITS.md). */
    static final int MAX_BYTES = 31000;

    private static final Pattern TAG = Pattern.compile("(?s)<([a-z_]+)>\\n?(.*?)\\n?</\\1>");
    private static final Pattern HEADER = Pattern.compile("^== (.*) ==$");
    /** A section opens on a line in capitals ("STACK (engine, top first): ...", "YOU [Seat] ..."). */
    private static final Pattern SECTION = Pattern.compile("^([A-Z][A-Z ]+[A-Z])(?=[ :(\\[]|$)(.*)$");
    private static final Pattern OPTION = Pattern.compile("^\\s+\\d+\\) ");
    /** Preamble sections a decision model cannot act on (the call protocol, the state legend, terms). */
    private static final List<String> DROPPED_TAGS = List.of("how_this_works", "reading_the_state", "reference");
    /** Lines of a decision that tell a chat model how to call `answer`. */
    private static final Pattern ANSWER_LINE = Pattern.compile(
            "^(ANSWER:|If you PASS, you may also give|First set your plan|Also give `|Options:$|Choose between \\d+ and \\d+ of these \\(by number\\):$)");

    private JevState() { }

    /** The named state of one ask. {@code choices}: the seat's earlier answers this turn (may be empty). */
    static JsonObject of(String preamble, String messagesJson, List<String> choices) {
        JsonObject s = new JsonObject();
        String pre = preamble == null ? "" : preamble;
        Matcher m = TAG.matcher(pre);
        int firstTag = pre.length();
        StringBuilder goal = new StringBuilder();
        Map<String, String> tags = new LinkedHashMap<>();
        while (m.find()) {
            firstTag = Math.min(firstTag, m.start());
            tags.put(m.group(1), m.group(2).trim());
        }
        goal.append(pre.substring(0, firstTag).trim());
        if (tags.containsKey("puzzle")) goal.append("\n").append(tags.remove("puzzle"));
        s.addProperty("goal", goal.toString().trim());
        for (Map.Entry<String, String> t : tags.entrySet())
            if (!DROPPED_TAGS.contains(t.getKey())) s.addProperty(t.getKey(), t.getValue());

        List<String> texts = new ArrayList<>();
        try {
            for (JsonElement e : JsonParser.parseString(messagesJson).getAsJsonArray()) {
                JsonElement c = e.isJsonObject() ? e.getAsJsonObject().get("content") : null;
                // The bridge's own preview results go into the criteria (DecisionsBridge.withPreviews), not the state.
                JsonElement id = e.isJsonObject() ? e.getAsJsonObject().get("tool_call_id") : null;
                if (id != null && id.isJsonPrimitive() && (id.getAsString().startsWith(DecisionsBridge.PREVIEW_ID)
                        || id.getAsString().startsWith(JevSearch.LINE_ID))) continue;
                if (c != null && c.isJsonPrimitive()) texts.add(c.getAsString());
            }
        } catch (RuntimeException e) {
            texts.add(messagesJson);
        }
        JsonObject decision = new JsonObject();
        if (!texts.isEmpty()) observation(texts.get(0), s, decision);
        // A correction round: the harness's reason the last answer was refused.
        if (texts.size() > 1) decision.addProperty("rejected_last", String.join("\n", texts.subList(1, texts.size())));
        JsonArray mine = new JsonArray();
        for (String c : choices) mine.add(c);
        s.add("your_choices_this_turn", mine);
        s.add("decision", decision);
        return s;
    }

    /** The observation and the DECISION, cut at their headers. */
    private static void observation(String text, JsonObject s, JsonObject decision) {
        JsonArray opponents = new JsonArray();
        JsonObject turn = null;
        String key = "other";
        StringBuilder cur = new StringBuilder();
        Map<String, StringBuilder> sections = new LinkedHashMap<>();
        List<StringBuilder> opp = new ArrayList<>();
        for (String line : text.split("\n", -1)) {
            Matcher h = HEADER.matcher(line);
            if (h.matches() && turn == null) {
                turn = new JsonObject();
                turn.addProperty("now", h.group(1));
                continue;
            }
            // Inside the decision every line is the decision's (its "ANSWER:" line is not a section).
            Matcher sm = line.startsWith(" ") || "decision".equals(key) ? null : SECTION.matcher(line);
            if (sm != null && sm.matches()) {
                String head = sm.group(1).trim();
                if (head.equals("OPP")) {
                    cur = new StringBuilder();
                    opp.add(cur);
                    key = null;
                } else {
                    key = fieldName(head);
                    cur = sections.computeIfAbsent(key, k -> new StringBuilder());
                    if (key.equals("decision")) {
                        String rest = sm.group(2).replaceFirst("^:\\s*", "");
                        if (!rest.isEmpty()) cur.append(rest).append("\n");
                        continue;
                    }
                }
                cur.append(line.trim()).append("\n");
                continue;
            }
            if (line.trim().isEmpty() && !"decision".equals(key)) continue;
            cur.append(line).append("\n");
        }
        if (turn != null) s.add("turn", turn);
        for (Map.Entry<String, StringBuilder> e : sections.entrySet()) {
            String k = e.getKey(), v = e.getValue().toString().trim();
            if (k.equals("decision")) {
                decision.addProperty("asks", decisionText(v));
                mulligan(v, decision);
            } else if (k.equals("history") || k.equals("recent_events") || k.equals("reveals")) {
                s.add(k, lines(v));
            } else {
                s.addProperty(k, v);
            }
        }
        for (StringBuilder o : opp) opponents.add(o.toString().trim());
        if (opponents.size() > 0) s.add("opponents", opponents);
    }

    private static final Pattern HAND = Pattern.compile("This hand has (\\d+) cards?, (\\d+) of them lands");
    private static final Pattern NEXT_BOTTOM = Pattern.compile("you put (\\d+) of them of your choice on the bottom");
    private static final Pattern NEXT_HAND = Pattern.compile("A mulligan gives you a new hand of (\\d+) cards?");

    /** A mulligan decision's facts as fields (the owner's Jev runs, 2026-12-03: a seat mulliganed to an empty hand):
     *  the hand's size and lands, and the mulligans already taken (read from the London ask's cards to bottom, or an older ask's next hand). */
    static void mulligan(String text, JsonObject decision) {
        Matcher h = HAND.matcher(text);
        if (!h.find()) return;
        decision.addProperty("hand_cards", Integer.parseInt(h.group(1)));
        decision.addProperty("lands_in_hand", Integer.parseInt(h.group(2)));
        // The London ask says how many the next mulligan bottoms (one more than those taken, two-player); an older
        // rule's ask, the hand it would give.
        Matcher b = NEXT_BOTTOM.matcher(text);
        Matcher n = NEXT_HAND.matcher(text);
        if (b.find()) decision.addProperty("mulligans_taken", Math.max(0, Integer.parseInt(b.group(1)) - 1));
        else if (n.find()) decision.addProperty("mulligans_taken", Math.max(0, 6 - Integer.parseInt(n.group(1))));
    }

    /** A section's field name: "SINCE YOUR LAST DECISION" -> recent_events, the rest by its words. */
    static String fieldName(String head) {
        switch (head) {
            case "YOU": return "you";
            case "DECISION": return "decision";
            case "GAME HISTORY": return "history";
            case "SINCE YOUR LAST DECISION": return "recent_events";
            case "REVEALS TO YOU": return "reveals";
            case "NOT VISIBLE": return "hidden_from_you";
            case "STACK": return "stack";
            case "COMBAT": return "combat";
            case "FACTS": return "facts";
            default: return head.toLowerCase(Locale.ROOT).replaceAll("[^a-z]+", "_").replaceAll("^_|_$", "");
        }
    }

    /** The decision's question without its options (they are the criteria) and without the answer instructions. */
    static String decisionText(String text) {
        StringBuilder b = new StringBuilder();
        for (String line : text.split("\n")) {
            if (OPTION.matcher(line).find() || ANSWER_LINE.matcher(line.trim()).find()) continue;
            if (line.trim().isEmpty()) continue;
            b.append(b.length() == 0 ? "" : "\n").append(line.trim());
        }
        return b.toString();
    }

    private static JsonArray lines(String v) {
        JsonArray a = new JsonArray();
        boolean first = true;
        for (String l : v.split("\n")) {
            if (first) { first = false; continue; }   // the section's own heading line
            String t = l.trim().replaceFirst("^- ", "");
            if (!t.isEmpty()) a.add(t);
        }
        return a;
    }

    static int bytes(JsonElement e) { return e.toString().getBytes(StandardCharsets.UTF_8).length; }

    /** Keep {@code state} plus {@code largestQuestion} bytes under the budget by dropping the oldest entries of the
     *  long logs; returns the number of entries dropped (0 when it fit). */
    static int fit(JsonObject state, int largestQuestion, int budget) {
        int dropped = 0;
        for (String k : new String[] {"reveals", "history", "recent_events"}) {
            JsonElement e = state.get(k);
            if (e == null || !e.isJsonArray()) continue;
            JsonArray a = e.getAsJsonArray();
            int here = 0;
            while (a.size() > 0 && bytes(state) + largestQuestion > budget) {
                a.remove(0);
                here++;
            }
            if (here > 0) {
                dropped += here;
                state.addProperty(k + "_note", here + " older entries left out to keep the request under " + budget + " bytes");
            }
            if (bytes(state) + largestQuestion <= budget) break;
        }
        return dropped;
    }

    /** The seat's own answers this turn (`your_choices_this_turn`), so a play and the cost or target asked after it are
     *  not judged blind to each other. Kept per bridge (and per probe seat); cleared when the turn number changes. */
    static final class Memory {
        private static final Pattern TURN = Pattern.compile("== (Turn \\d+)");
        private String turn = "";
        private final List<String> choices = new ArrayList<>();

        /** The choices to show for the ask in {@code messagesJson} (a new turn clears them first). */
        synchronized List<String> forAsk(String messagesJson) {
            Matcher m = TURN.matcher(messagesJson == null ? "" : messagesJson);
            String t = m.find() ? m.group(1) : "";
            if (!t.equals(turn)) { turn = t; choices.clear(); }
            return new ArrayList<>(choices);
        }

        /** Records the answer the seat gave: the decision's question, then what was chosen, in the options' words. */
        synchronized void note(String messagesJson, AnswerTool.Spec spec, JsonObject args) {
            forAsk(messagesJson);
            String asks = "";
            try {
                for (JsonElement e : JsonParser.parseString(messagesJson).getAsJsonArray()) {
                    JsonElement c = e.isJsonObject() ? e.getAsJsonObject().get("content") : null;
                    if (c == null || !c.isJsonPrimitive()) continue;
                    int i = c.getAsString().indexOf("\nDECISION");
                    if (i >= 0) {
                        String d = decisionText(c.getAsString().substring(i + 1).replaceFirst("^DECISION:\\s*", ""));
                        asks = d.split("\n")[0];
                    }
                    break;
                }
            } catch (RuntimeException ignore) {
                // no decision text: the choice is recorded alone
            }
            if (asks.length() > 160) asks = asks.substring(0, 160) + "...";
            choices.add((asks.isEmpty() ? "" : asks + " -> ") + describe(spec, args));
        }
    }

    /** An answer in the options' own words. */
    static String describe(AnswerTool.Spec s, JsonObject a) {
        try {
            switch (s.kind) {
                case ONE: return s.labels.get(a.get("option").getAsInt() - 1);
                case MANY: case MANY_REPEAT: {
                    List<String> out = new ArrayList<>();
                    for (JsonElement e : a.getAsJsonArray("options")) out.add(s.labels.get(e.getAsInt() - 1));
                    return out.isEmpty() ? "none" : String.join("; ", out);
                }
                case KEEP: return a.get("keep").getAsBoolean() ? "kept the hand" : "mulligan";
                case NUMBER: return "the number " + a.get("number").getAsInt();
                case CARD: return "named " + a.get("card").getAsString();
                case ALLOC: {
                    List<String> out = new ArrayList<>();
                    JsonArray am = a.getAsJsonArray("amounts");
                    for (int i = 0; i < am.size(); i++) out.add(am.get(i).getAsInt() + " to " + s.labels.get(i));
                    return String.join(", ", out);
                }
                case BLOCKS: {
                    List<String> out = new ArrayList<>();
                    for (JsonElement e : a.getAsJsonArray("blocks")) {
                        JsonObject p = e.getAsJsonObject();
                        out.add(s.labels.get(p.get("blocker").getAsInt() - 1) + " blocks " + s.labels2.get(p.get("attacker").getAsInt() - 1));
                    }
                    return out.isEmpty() ? "no blocks" : String.join("; ", out);
                }
                default: return a.toString();
            }
        } catch (RuntimeException e) {
            return a.toString();
        }
    }
}
