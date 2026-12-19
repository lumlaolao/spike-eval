package forge.spike;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/**
 * Jev with an LLM partner on one seat (the owner, 2026-12-01: "try utilizing jev and another model"). Three
 * exploratory arms, each its own stamped condition (`+hybrid=<mode>@<t>/<partner>` on the jev: seat's bridge version),
 * never a score: run_batch.py refuses them outside --exploratory and in a panel, and the scorers refuse their rows.
 * The partner is an `openrouter:` chat model (the owner's game model, GPT-6 Luna), asked through the seat's own
 * `answer` call with the same messages; every answer, whichever model gave it, goes through the seat's validation.
 * <ul>
 * <li>{@code cascade}: Jev answers when it is sure (DecisionsBridge.lastConfidence at {@code t} or above); otherwise
 *     the same ask goes to the partner. With JEV_SEARCH=1 ("search + cascade", 2026-12-08) a play menu is the search
 *     lane's (JevSearch) and only the other asks cascade.</li>
 * <li>{@code planner}: once per turn the partner is asked the turn's first decision; the plan it sets (`set_plan`),
 *     or else the play it chose, is put in Jev's state as `plan`; Jev answers every decision.</li>
 * <li>{@code verifier}: the partner answers; at a one-option decision Jev is asked whether that choice is good now,
 *     and below {@code t} the partner is asked again once, told a second opinion doubts it (it may keep it).</li>
 * </ul>
 * Who answered each decision is logged ([HYBRID] lines).
 */
final class HybridBridge implements LLMBridge {
    static final String ENV = "JEV_HYBRID", PARTNER_ENV = "JEV_PARTNER", T_ENV = "JEV_HYBRID_T";
    static final List<String> MODES = List.of("cascade", "planner", "verifier");

    final DecisionsBridge jev;
    final LLMBridge partner;
    final String mode, partnerSpec;
    final double t;
    int byJev = 0, byPartner = 0, reasked = 0;
    private String planTurn = "";
    private double lastCost = -1;
    private int lastPrompt = -1, lastCompletion = -1;

    HybridBridge(DecisionsBridge jev, LLMBridge partner, String mode, String partnerSpec, double t) {
        if (!MODES.contains(mode)) throw new IllegalArgumentException(ENV + "=" + mode + " is not one of " + MODES);
        if (!(t > 0 && t < 1)) throw new IllegalArgumentException(T_ENV + " " + t + " is not in (0, 1)");
        this.jev = jev; this.partner = partner; this.mode = mode; this.partnerSpec = partnerSpec; this.t = t;
    }

    static double defaultT(String mode) { return "cascade".equals(mode) ? 0.6 : 0.5; }

    /** The stamp this arm adds to the jev: seat's bridge version. */
    static String stamp(String mode, double t, String partnerSpec) {
        return "+hybrid=" + mode + "@" + t + "/" + (partnerSpec == null ? "none" : partnerSpec.replaceFirst("^[a-z-]+:", ""));
    }

    String stamp() { return stamp(mode, t, partnerSpec); }

    @Override public boolean supportsNativeTools() { return true; }
    /** A match's reframe (games 2 and 3) reaches both: jev's state and the partner's framing name the sideboarded deck. */
    @Override public void setPreamble(String preamble) { jev.setPreamble(preamble); partner.setPreamble(preamble); }
    @Override public String ask(String prompt) { return partner.ask(prompt); }
    @Override public String getLabel() { return jev.getLabel(); }
    @Override public String getModel() { return jev.getModel() + "+" + partner.getModel(); }
    @Override public long getTotalMs() { return jev.getTotalMs() + partner.getTotalMs(); }
    @Override public int getCalls() { return jev.getCalls() + partner.getCalls(); }
    @Override public double getLastCostUsd() { return lastCost; }
    @Override public int getLastPromptTokens() { return lastPrompt; }
    @Override public int getLastCompletionTokens() { return lastCompletion; }
    @Override public long getBilledPromptTokens() { return Math.max(0, jev.getBilledPromptTokens()) + Math.max(0, partner.getBilledPromptTokens()); }
    @Override public long getBilledCompletionTokens() { return Math.max(0, jev.getBilledCompletionTokens()) + Math.max(0, partner.getBilledCompletionTokens()); }
    @Override public boolean lastFailureWasTransport() { return partner.lastFailureWasTransport() || jev.lastFailureWasTransport(); }
    @Override public String getLastProvider() { return partner.getLastProvider(); }
    @Override public String getLastContextLimit() { return partner.getLastContextLimit(); }
    @Override public boolean lastFailureWasContextLimit() { return partner.lastFailureWasContextLimit(); }

    @Override public NativeTools.Turn chat(String messagesJson, String toolsJson, boolean allowCalls) {
        return partner.chat(messagesJson, toolsJson, allowCalls);
    }

    @Override public NativeTools.Turn chat(String messagesJson, String toolsJson, boolean allowCalls, AnswerTool.Spec spec) {
        lastCost = 0; lastPrompt = 0; lastCompletion = 0;
        if (spec == null) return viaPartner(messagesJson, toolsJson, allowCalls, null);
        switch (mode) {
            case "cascade": {
                // With the search lane on (JEV_SEARCH=1), a play menu is the search's: its preview rounds and its pick.
                if (jev.search != null && JevSearch.takes(toolsJson, spec)) {
                    byJev++;
                    return viaJev(messagesJson, toolsJson, allowCalls, spec);
                }
                NativeTools.Turn j = viaJev(messagesJson, toolsJson, allowCalls, spec);
                if (j != null && jev.lastConfidence >= t) {
                    byJev++;
                    log("cascade: jev answered (p=" + fmt(jev.lastConfidence) + ")");
                    return j;
                }
                log("cascade: partner answers (jev " + (j == null ? "gave no answer" : "p=" + fmt(jev.lastConfidence)) + ")");
                byPartner++;
                return viaPartner(messagesJson, toolsJson, allowCalls, spec);
            }
            case "planner": {
                String turn = turnOf(messagesJson);
                if (!turn.equals(planTurn)) {
                    planTurn = turn;
                    NativeTools.Turn p = viaPartner(messagesJson, toolsJson, allowCalls, spec);
                    jev.plan = planOf(p, spec);
                    log("planner: " + (jev.plan == null ? "no plan from the partner" : "plan " + LlmSpikeGui.oneLine(jev.plan)));
                }
                byJev++;
                return viaJev(messagesJson, toolsJson, allowCalls, spec);
            }
            default: {
                NativeTools.Turn p = viaPartner(messagesJson, toolsJson, allowCalls, spec);
                byPartner++;
                Integer opt = optionOf(p);
                if (opt == null || spec.kind != AnswerTool.Kind.ONE || spec.labels.size() < opt || reaskedAlready(messagesJson)) return p;
                String label = spec.labels.get(opt - 1);
                Double good = jev.judge(messagesJson, spec, label);
                note(jev);
                if (good == null || good >= t) {
                    log("verifier: jev agrees with " + label + (good == null ? " (not asked)" : " (p=" + fmt(good) + ")"));
                    return p;
                }
                reasked++;
                log("verifier: jev doubts " + label + " (p=" + fmt(good) + "): the partner is asked again once");
                NativeTools.Call call = answerCall(p);
                String again = append(messagesJson, p.messageJson, call.id, "Not taken yet. A second opinion doubts that "
                        + label + " is a good choice now. Reconsider the decision, then call `answer` again (the same "
                        + "option is allowed).");
                NativeTools.Turn q = viaPartner(again, toolsJson, allowCalls, spec);
                return q != null && optionOf(q) != null ? q : p;
            }
        }
    }

    private NativeTools.Turn viaJev(String m, String tools, boolean allow, AnswerTool.Spec spec) {
        NativeTools.Turn r = jev.chat(m, tools, allow, spec);
        note(jev);
        return r;
    }

    private NativeTools.Turn viaPartner(String m, String tools, boolean allow, AnswerTool.Spec spec) {
        NativeTools.Turn r = partner.chat(m, tools, allow, spec);
        note(partner);
        return r;
    }

    private void note(LLMBridge b) {
        if (b.getLastCostUsd() > 0) lastCost += b.getLastCostUsd();
        lastPrompt += Math.max(0, b.getLastPromptTokens());
        lastCompletion += Math.max(0, b.getLastCompletionTokens());
    }

    private void log(String what) {
        System.out.println("[HYBRID " + getLabel() + "] " + what + " (jev " + byJev + ", partner " + byPartner
                + ", re-asked " + reasked + ")");
    }

    private static String fmt(double p) { return String.format(java.util.Locale.ROOT, "%.2f", p); }

    private static final Pattern TURN = Pattern.compile("== (Turn \\d+)");

    static String turnOf(String messagesJson) {
        Matcher m = TURN.matcher(messagesJson == null ? "" : messagesJson);
        return m.find() ? m.group(1) : "";
    }

    static NativeTools.Call answerCall(NativeTools.Turn t) {
        if (t == null || t.calls == null) return null;
        for (NativeTools.Call c : t.calls) if (AnswerTool.NAME.equals(c.name)) return c;
        return null;
    }

    static Integer optionOf(NativeTools.Turn t) {
        NativeTools.Call c = answerCall(t);
        if (c == null) return null;
        try {
            JsonObject a = JsonParser.parseString(c.arguments).getAsJsonObject();
            return a.has("option") ? a.get("option").getAsInt() : null;
        } catch (RuntimeException e) {
            Swallow.note("HybridBridge.optionOf#r1", e);
            return null;
        }
    }

    /** The partner's plan: its set_plan call's goal and next steps, else the choice it made, in the options' words. */
    static String planOf(NativeTools.Turn t, AnswerTool.Spec spec) {
        if (t == null || t.calls == null) return null;
        for (NativeTools.Call c : t.calls)
            if (AnswerTool.SET_PLAN.equals(c.name)) {
                try {
                    JsonObject a = JsonParser.parseString(c.arguments).getAsJsonObject();
                    String goal = a.has("goal") ? a.get("goal").getAsString() : "";
                    String next = a.has("next") ? a.get("next").toString() : "";
                    return ("goal: " + goal + (next.isEmpty() ? "" : "; next: " + next)).trim();
                } catch (RuntimeException e) {
                    Swallow.note("HybridBridge.planOf#r1", e);
                    return null;
                }
            }
        NativeTools.Call c = answerCall(t);
        if (c == null) return null;
        try {
            return "the planner would now choose: " + JevState.describe(spec, JsonParser.parseString(c.arguments).getAsJsonObject());
        } catch (RuntimeException e) {
            Swallow.note("HybridBridge.planOf#r2", e);
            return null;
        }
    }

    /** The conversation with the partner's turn and a result for each of its calls (the doubted answer's says why). */
    static String append(String messagesJson, String assistantJson, String answerId, String why) {
        JsonArray m = JsonParser.parseString(messagesJson).getAsJsonArray();
        JsonElement a = JsonParser.parseString(assistantJson);
        m.add(a);
        JsonElement tcs = a.isJsonObject() ? a.getAsJsonObject().get("tool_calls") : null;
        List<String> ids = new ArrayList<>();
        if (tcs != null && tcs.isJsonArray()) for (JsonElement tc : tcs.getAsJsonArray()) ids.add(tc.getAsJsonObject().get("id").getAsString());
        for (String id : ids) {
            JsonObject r = new JsonObject();
            r.addProperty("role", "tool");
            r.addProperty("tool_call_id", id);
            r.addProperty("content", id.equals(answerId) ? why : "Recorded.");
            m.add(r);
        }
        return m.toString();
    }

    private static boolean reaskedAlready(String messagesJson) {
        return messagesJson.contains("A second opinion doubts that");
    }
}
