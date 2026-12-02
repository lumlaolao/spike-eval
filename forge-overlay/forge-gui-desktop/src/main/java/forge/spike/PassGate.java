package forge.spike;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

/**
 * Pass versus play at a priority menu (the owner's idea, 2026-11-29; J3): Jev is first asked whether any action is
 * worth taking now, and chooses among the actions only when it says so. Three stamped variants of DecisionsBridge v4,
 * each changing only a menu that has a PASS option:
 * <ul>
 * <li>{@code v4-gate}: one request (the vendor's speculative fan-out): a choice among the actions without PASS
 *     ({@code move}), the full choice with PASS ({@code move_all}), and three gate nouls, one inverted. Their mean
 *     at {@code gate_hi} or above takes {@code move}; at {@code gate_lo} or below, PASS; between, {@code move_all}.</li>
 * <li>{@code v4-gate2}: the owner's two steps: the gate nouls alone, then, unless they say pass, a second request with
 *     {@code move} (gate at gate_hi or above) or {@code move_all} (between).</li>
 * <li>{@code v4-passwords}: one choice, as v4, with PASS described in words (what passing does) like any option.</li>
 * </ul>
 * No option is hidden: PASS is always reachable (the gate, or move_all), and every outcome is Jev's answer. The
 * thresholds are JevAsk.Config switches, stamped when moved.
 */
final class PassGate {
    private PassGate() { }

    static final String PASS_TEXT = "Take no action in this window: keep the cards and mana for later, and the game moves on.";

    static DecisionsBridge.Composed compose(AnswerTool.Spec s, JevAsk.Config cfg, String variant, int pass) {
        List<String> keys = JevAsk.slugs(s.labels);
        List<Integer> acts = new ArrayList<>();
        for (int i = 1; i <= s.n; i++) if (i != pass) acts.add(i);
        Map<String, JsonElement> all = JevAsk.optionCriteria(keys, s.labels, JevAsk.range(1, s.n));
        JsonObject p = new JsonObject();
        p.addProperty("option", "PASS: do nothing now");
        p.addProperty("rules_text", PASS_TEXT);
        all.put(keys.get(pass - 1), p);
        Set<String> allKeys = all.keySet();
        String passKey = keys.get(pass - 1);
        if ("v4-passwords".equals(variant) || "v4-passcut".equals(variant)) {
            DecisionsBridge.Composed c = new DecisionsBridge.Composed();
            c.questions.add("move", JevAsk.choice(cfg, "move", moveInstructions(), all));
            // v4-passcut: PASS when Jev gives it at least the `pass` cut, else Jev's likeliest action: a calibration of
            // Jev's own probabilities over the same options (fitted on half the probe lines, checked on the other half).
            if ("v4-passcut".equals(variant)) c.read = a -> {
                java.util.Map<String, Double> pr = JevAsk.probabilities(a, "move", allKeys);
                if (pr.getOrDefault(passKey, 0.0) >= cfg.t("pass")) return option(keys, passKey);
                String best = null;
                for (java.util.Map.Entry<String, Double> e : pr.entrySet())
                    if (!e.getKey().equals(passKey) && (best == null || e.getValue() > pr.get(best))) best = e.getKey();
                return option(keys, best == null ? JevAsk.chosen(a, "move", allKeys) : best);
            };
            else c.read = a -> option(keys, JevAsk.chosen(a, "move", allKeys));
            c.expect = x -> DecisionsBridge.keyed("move", keys.get(x.get("option").getAsInt() - 1));
            return c;
        }
        Map<String, JsonElement> act = JevAsk.optionCriteria(keys, s.labels, acts);
        Set<String> actKeys = new HashSet<>(act.keySet());
        if ("v4-gate".equals(variant)) {
            DecisionsBridge.Composed c = new DecisionsBridge.Composed();
            gates(c);
            c.questions.add("move", JevAsk.choice(cfg, "move", JevAsk.instructions("If the player in `you` acts now rather "
                    + "than passing priority, which action best reaches `goal`? The decision is `decision.asks`.", JevAsk.READ), act));
            c.questions.add("move_all", JevAsk.choice(cfg, "move_all", moveInstructions(), all));
            c.read = a -> {
                double g = gate(a);
                if (g >= cfg.t("gate_hi")) return option(keys, JevAsk.chosen(a, "move", actKeys));
                if (g <= cfg.t("gate_lo")) return option(keys, passKey);
                return option(keys, JevAsk.chosen(a, "move_all", allKeys));
            };
            c.expect = x -> {
                int o = x.get("option").getAsInt();
                JsonObject e = gateLabels(o != pass);
                if (o != pass) e.addProperty("move", keys.get(o - 1));
                e.addProperty("move_all", keys.get(o - 1));
                return e;
            };
            return c;
        }
        if (!"v4-gate2".equals(variant)) throw new IllegalArgumentException("no pass variant " + variant);
        DecisionsBridge.Composed c = new DecisionsBridge.Composed();
        gates(c);
        c.follow = a -> {
            double g = gate(a);
            if (g <= cfg.t("gate_lo")) return null;
            boolean play = g >= cfg.t("gate_hi");
            DecisionsBridge.Composed m = new DecisionsBridge.Composed();
            String q = play ? "move" : "move_all";
            Map<String, JsonElement> crit = play ? act : all;
            Set<String> offered = new HashSet<>(crit.keySet());
            m.questions.add(q, JevAsk.choice(cfg, q, play ? JevAsk.instructions("The player in `you` acts now. Which action "
                    + "best reaches `goal`? The decision is `decision.asks`.", JevAsk.READ) : moveInstructions(), crit));
            m.read = b -> option(keys, JevAsk.chosen(b, q, offered));
            m.expect = x -> {
                int o = x.get("option").getAsInt();
                return play && o == pass ? null : DecisionsBridge.keyed(q, keys.get(o - 1));
            };
            return m;
        };
        c.read = a -> option(keys, passKey);
        c.expect = x -> gateLabels(x.get("option").getAsInt() != pass);
        return c;
    }

    private static JsonObject moveInstructions() {
        return JevAsk.instructions("Which option should the player in `you` take now to best reach `goal`? The decision is "
                + "`decision.asks`; passing priority is one of the options.", JevAsk.READ);
    }

    private static JsonObject option(List<String> keys, String key) {
        return DecisionsBridge.args("option", new JsonPrimitive(keys.indexOf(key) + 1));
    }

    /** The three gate nouls: two that say yes to acting, one that says yes to passing (read inverted). */
    private static void gates(DecisionsBridge.Composed c) {
        c.questions.add("gate_act", JevAsk.noul(JevAsk.instructions("Does taking one of the actions in `decision` now, "
                + "rather than passing priority, improve the position of the player in `you` toward `goal`?", JevAsk.READ),
                "An available action gains something now.", "Every action is better kept for later, or does nothing useful now."));
        c.questions.add("gate_window", JevAsk.noul(JevAsk.instructions("Is there an action available now that the player "
                + "in `you` should take before this window passes, to reach `goal`?", JevAsk.READ),
                "Yes: an action should be taken in this window.", "No: nothing needs to be done in this window."));
        c.questions.add("gate_pass", JevAsk.noul(JevAsk.instructions("Would a strong player in the seat of `you` simply pass "
                + "priority here?", JevAsk.READ), "Pass: nothing is worth doing now.", "Act: something is worth doing now."));
    }

    /** The mean of the gate nouls, the pass noul inverted: how sure Jev is that acting beats passing. */
    static double gate(JsonObject a) {
        return (DecisionsBridge.noulOf(a, "gate_act") + DecisionsBridge.noulOf(a, "gate_window")
                + (1 - DecisionsBridge.noulOf(a, "gate_pass"))) / 3;
    }

    private static JsonObject gateLabels(boolean act) {
        Map<String, Boolean> m = new LinkedHashMap<>();
        m.put("gate_act", act);
        m.put("gate_window", act);
        m.put("gate_pass", !act);
        JsonObject e = new JsonObject();
        for (Map.Entry<String, Boolean> x : m.entrySet()) e.addProperty(x.getKey(), x.getValue());
        return e;
    }
}
