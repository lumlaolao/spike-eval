package forge.spike;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;

/**
 * The "Jev + search" lane (J5; JEV-OPTIONS option 2, done as decision-models-in-games' LookaheadPlayer does it).
 * Exploratory only, never a score, off unless JEV_SEARCH=1 (and LOOKAHEAD=1, whose `simulate` it plays lines with):
 * the harness picks the move from Jev's evaluations, an exception to "no heuristics decide for the model" the owner
 * approved for this lane only (2026-11-29). Stamped {@code +search=d<depth>w<width>g<gate>} on the bridge version;
 * eval/panel_score.py and eval/puzzles/puzzle_score.py refuse a row that carries it.
 *
 * <p>At a menu that offers `simulate`: first the v4 move choice. When its top probability is at the gate or above,
 * that is the answer (one request). Otherwise the lines worth looking at are played on copies of the game by the
 * seat's own `simulate` (the {@code width} likeliest first moves, and under {@code depth} 2 each followed by the
 * {@code width} likeliest second moves, all within the seat's tool budget), and one packed request asks one score
 * per resulting position (levels that describe situations, no numbers; "one question per record, identical
 * structure"). A first move is worth its best line; the best first move is the answer, the choice's probability
 * breaking ties. PASS is a candidate when it is among the likeliest, scored on the current position.
 */
final class JevSearch {
    static final String ENV = "JEV_SEARCH";
    static final String LINE_ID = "jevsl";
    static final List<String> LEVELS = List.of(
            "The player in `you` will very likely fail to reach `goal` from this position.",
            "The player in `you` is behind: reaching `goal` from this position is unlikely.",
            "Roughly even: the player in `you` may or may not reach `goal` from this position.",
            "The player in `you` is ahead: reaching `goal` from this position is likely.",
            "The player in `you` will very likely reach `goal` from this position.");

    final int depth, width;
    final double gate;

    JevSearch(int depth, int width, double gate) {
        if (depth < 1 || depth > 2) throw new IllegalArgumentException("JEV_SEARCH_DEPTH " + depth + " is not 1 or 2");
        if (width < 1 || width > 8) throw new IllegalArgumentException("JEV_SEARCH_WIDTH " + width + " is not 1..8");
        if (!(gate > 0 && gate <= 1)) throw new IllegalArgumentException("JEV_SEARCH_GATE " + gate + " is not in (0, 1]");
        this.depth = depth; this.width = width; this.gate = gate;
    }

    static JevSearch fromEnv() {
        return new JevSearch(intEnv("JEV_SEARCH_DEPTH", 1), intEnv("JEV_SEARCH_WIDTH", 3), dblEnv("JEV_SEARCH_GATE", 0.85));
    }

    private static int intEnv(String k, int d) { String v = System.getenv(k); return v == null || v.trim().isEmpty() ? d : Integer.parseInt(v.trim()); }
    private static double dblEnv(String k, double d) { String v = System.getenv(k); return v == null || v.trim().isEmpty() ? d : Double.parseDouble(v.trim()); }

    String stamp() { return "+search=d" + depth + "w" + width + "g" + gate; }

    /** What the lane did with one round of an ask: a turn (preview calls or the answer; null = no answer). */
    static final class Outcome {
        final NativeTools.Turn turn;
        Outcome(NativeTools.Turn turn) { this.turn = turn; }
    }

    /** The ask in progress: its prompt, the move choice's probabilities, the lines sent to be played. */
    private String askKey;
    private Map<String, Double> priors;
    private List<List<Integer>> lines;

    /** Whether the lane takes this ask: a priority menu (one with PASS) of at most 255 options that offers `simulate`. */
    static boolean takes(String toolsJson, AnswerTool.Spec spec) {
        return spec != null && spec.kind == AnswerTool.Kind.ONE && spec.labels.size() == spec.n && toolsJson != null
                && toolsJson.contains("\"" + NativeTools.SIMULATE + "\"") && JevAsk.passOption(spec.labels) > 0
                && spec.n <= JevAsk.API_MAX_KEYS;
    }

    /** Handles a round of a menu ask that offers `simulate`; null for every other ask (the bridge asks it as usual). */
    Outcome chat(DecisionsBridge b, String messagesJson, String toolsJson, boolean allowCalls, AnswerTool.Spec spec) {
        // A priority menu only (`simulate` refuses any other ask), and one asked in a single request: a menu split
        // into groups (over 255 options) is asked as v4 asks it. Paid game g10 threw on a 357-option creature type.
        if (!takes(toolsJson, spec)) return null;
        String key = JevProbe.sha1(JevProbe.firstUser(messagesJson));
        List<String> keys = JevAsk.slugs(spec.labels);
        int pass = JevAsk.passOption(spec.labels);

        Map<Integer, String> results = results(messagesJson);
        if (!key.equals(askKey) || results.isEmpty()) {
            // Round 1: the move choice.
            askKey = key;
            DecisionsBridge.Request r = b.firstRequest(messagesJson, spec);
            if (r.composed.refusal != null) return null;
            int before = b.requestsSentCount();
            JsonObject answers = b.askOnce(JevAsk.stateFor(r.state.getAsJsonObject(), r.composed), r.composed.questions, spec);
            if (answers == null) return new Outcome(null);
            String q = r.composed.questions.keySet().iterator().next();
            java.util.Set<String> offered = r.composed.questions.getAsJsonObject(q).getAsJsonObject("criteria").keySet();
            priors = JevAsk.probabilities(answers, q, offered);
            String top = JevAsk.chosen(answers, q, offered);
            if (priors.getOrDefault(top, 0.0) >= gate || !allowCalls)
                return new Outcome(b.answer(messagesJson, spec, r.composed.read.apply(answers), b.requestsSentCount() - before));
            lines = lines(keys, pass);
            List<NativeTools.Call> calls = new ArrayList<>();
            for (int i = 0; i < lines.size(); i++) {
                List<Integer> l = lines.get(i);
                if (l.get(0) == pass) continue;   // PASS is scored on the current position
                JsonObject a = new JsonObject();
                a.addProperty("option", l.get(0));
                if (l.size() > 1) { JsonArray t = new JsonArray(); for (int x : l.subList(1, l.size())) t.add(x); a.add("then", t); }
                calls.add(new NativeTools.Call(LINE_ID + i, NativeTools.SIMULATE, a.toString()));
            }
            if (calls.isEmpty()) return new Outcome(b.answer(messagesJson, spec, r.composed.read.apply(answers), 1));
            return new Outcome(NativeTools.Turn.ofCalls(calls));
        }
        // Round 2: score every line's position in one request.
        DecisionsBridge.Request r = b.firstRequest(messagesJson, spec);
        JsonObject state = r.state.getAsJsonObject().deepCopy();
        JsonObject positions = new JsonObject();
        JsonObject questions = new JsonObject();
        for (int i = 0; i < lines.size(); i++) {
            List<Integer> l = lines.get(i);
            JsonObject pos = new JsonObject();
            JsonArray played = new JsonArray();
            for (int x : l) played.add(spec.labels.get(x - 1));
            pos.add("line", played);
            pos.addProperty("result", l.get(0) == pass ? "The player passes priority: the position is the current one."
                    : results.getOrDefault(i, "The preview did not run for this line."));
            positions.add("position_" + (i + 1), pos);
            JsonObject ins = JevAsk.instructions("After the player in `you` plays the line in `positions.position_" + (i + 1)
                    + "`, with the result it states, how likely is the player to reach `goal`?", "positions", "you", "opponents");
            JsonObject sq = new JsonObject();
            sq.addProperty("type", "score");
            sq.add("instructions", ins);
            JsonArray lv = new JsonArray();
            for (String x : LEVELS) lv.add(x);
            sq.add("criteria", lv);
            questions.add("value_" + (i + 1), sq);
        }
        state.add("positions", positions);
        state.addProperty("positions_note", DecisionsBridge.PREVIEWS_NOTE.replace("Each option's result_if_taken", "Each position's result"));
        int before = b.requestsSentCount();
        JsonObject answers = b.askOnce(JevAsk.stateFor(state, new DecisionsBridge.Composed()), questions, spec);
        askKey = null;
        if (answers == null) return new Outcome(null);
        Map<Integer, Double> best = new LinkedHashMap<>();
        try {
            for (int i = 0; i < lines.size(); i++) {
                double v = score(answers, "value_" + (i + 1));
                best.merge(lines.get(i).get(0), v, Math::max);
            }
        } catch (RuntimeException e) {
            System.out.println("[JEV] [JEV-NO-ANSWER] unreadable scores: " + e.getMessage());
            return new Outcome(null);
        }
        List<Integer> firsts = new ArrayList<>(best.keySet());
        firsts.sort(Comparator.comparingDouble((Integer o) -> -best.get(o))
                .thenComparingDouble(o -> -priors.getOrDefault(keys.get(o - 1), 0.0)).thenComparingInt(o -> o));
        int pick = firsts.get(0);
        System.out.println("[JEV-SEARCH] " + stamp() + " scored " + lines.size() + " lines: " + best + " -> option " + pick);
        return new Outcome(b.answer(messagesJson, spec, DecisionsBridge.args("option", new JsonPrimitive(pick)),
                b.requestsSentCount() - before + 1));
    }

    /** The lines to play: the width likeliest first moves, and under depth 2 each with the width likeliest second
     *  moves among the other actions, within the seat's tool budget. */
    private List<List<Integer>> lines(List<String> keys, int pass) {
        List<Integer> order = new ArrayList<>();
        for (int i = 1; i <= keys.size(); i++) order.add(i);
        order.sort(Comparator.comparingDouble((Integer o) -> -priors.getOrDefault(keys.get(o - 1), 0.0)).thenComparingInt(o -> o));
        List<Integer> firsts = order.subList(0, Math.min(width, order.size()));
        List<List<Integer>> out = new ArrayList<>();
        for (int f : firsts) out.add(List.of(f));
        if (depth >= 2)
            for (int f : firsts) {
                if (f == pass) continue;
                int added = 0;
                for (int s : order) {
                    if (s == f || s == pass || added >= width) continue;
                    if (out.size() >= ContextMemory.TOOLS_PER_ASK) break;
                    out.add(List.of(f, s));
                    added++;
                }
            }
        return out;
    }

    /** A score answer's expected level. */
    static double score(JsonObject answers, String q) {
        JsonObject a = answers.getAsJsonObject(q);
        if (a == null || !"score".equals(a.get("type").getAsString())) throw new IllegalArgumentException("no score " + q);
        JsonElement s = a.get("score");
        if (s == null || !s.isJsonPrimitive()) throw new IllegalArgumentException("score " + q + " has no value");
        return s.getAsDouble();
    }

    /** Line index -> its preview, from the tool results of the lane's own `simulate` calls. */
    static Map<Integer, String> results(String messagesJson) {
        Map<Integer, String> out = new java.util.TreeMap<>();
        try {
            for (JsonElement m : JsonParser.parseString(messagesJson).getAsJsonArray()) {
                JsonObject o = m.getAsJsonObject();
                if (!o.has("tool_call_id")) continue;
                String id = o.get("tool_call_id").getAsString();
                if (id.startsWith(LINE_ID) && o.get("content").isJsonPrimitive())
                    out.put(Integer.parseInt(id.substring(LINE_ID.length())), o.get("content").getAsString());
            }
        } catch (RuntimeException ignore) {
            // no results yet
        }
        return out;
    }
}
