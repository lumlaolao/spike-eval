package forge.spike;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.function.Function;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;

/**
 * A seat played by a decision model on OpenRouter's Decisions API (`jev:<model>` specs, first `typesafe/jev-1.14`).
 * A decision model writes no text and calls no tool: it answers typed questions (a `choice` among keyed options, a
 * `noul` yes/no probability) about a `state`. Owner decision 2026-10-24: its typed answer is turned into the
 * harness's own `answer` call, so AnswerTool validates it, the row records it and the fallback applies, exactly as
 * for a model that calls (docs/harness/ARCHITECTURE.md, "The Decisions bridge").
 *
 * <p>Each ask is one request: the state is the seat's system preamble and the ask's messages as the harness renders
 * them; the questions come from the decision's typed legal values ({@link AnswerTool.Spec}), never from the prompt
 * text. A decision with no closed option list (a card name, a wide number range, a large division) is not sent: the
 * bridge gives no answer, says so in the log, and the seat's bridge retry runs, then it takes its fixed legal option
 * (never Forge's AI). Every such bound is listed in docs/harness/MODEL-LIMITS.md.
 *
 * <p>What it cannot do: look anything up (the seat runs without MEMORY_TOOLS and LOOKAHEAD, refused at construction),
 * state a plan, yield, or write a reason. Egress, key and loopback rules are OpenRouterBridge's.
 */
final class DecisionsBridge implements LLMBridge {
    static final String PREFIX = "jev:";
    /** v1 (2026-10-24): one request per ask; choice / noul composition per decision kind. Stamped on the game line of a
     *  game with a jev: seat and on a jev: solver's puzzle row (eval/versions.py); pinned in DecisionsBridgeTest and in
     *  eval/harness_acceptance.sh.
     *  v2 (2026-11-07, #415): a repeatable-mode question states the site's limit (a pawprint charm's {P} budget,
     *  {@code Spec.limit}).
     *  v3 (2026-11-07, #417): a repeatable-mode answer under a weighted cap (that budget, {@code Spec.budget}) keeps the
     *  surer counts while they fit, so it is not composed over the budget and refused.
     *  v4 (2026-11-29, "Jev asked properly", JevAsk and JevState): the state as named fields without the call
     *  protocol, descriptive option keys with structured criteria, the goal restated in every question, companion
     *  nouls instead of a none key, subsets or orders as one choice, pick loops, wide numbers, large divisions,
     *  repeatable modes and card names asked, the seat's own choices this turn in the state, refusal answers logged.
     *  The default; JEV_VARIANT=v3 asks as v3 did, stamped decisions-bridge-v3. */
    static final String VERSION = "decisions-bridge-v4";
    /** The named ways to ask, each reproducible under its own version (a probe row names the one it was built with,
     *  eval/jev_probe.py). */
    static final List<String> VARIANTS = List.of("v3", "v4", "v4-gate", "v4-gate2", "v4-passwords", "v4-passcut");
    static final String DEFAULT_VARIANT = "v4";

    /** The variant a jev: seat asks with: JEV_VARIANT, else the default. */
    static String variantFromEnv() {
        String v = System.getenv("JEV_VARIANT");
        v = v == null || v.trim().isEmpty() ? DEFAULT_VARIANT : v.trim();
        versionOf(v);
        return v;
    }

    /** The condition a jev: seat plays under, as stamped on the game line and the puzzle row: the variant's version and,
     *  from v4, each switch moved from its default (JevAsk.Config.suffix). */
    static String condition() {
        String v = variantFromEnv();
        return versionOf(v) + ("v3".equals(v) ? "" : JevAsk.Config.fromEnv().suffix())
                + ("1".equals(System.getenv("LOOKAHEAD")) ? PREVIEWS : "")
                + ("1".equals(System.getenv(JevSearch.ENV)) ? JevSearch.fromEnv().stamp() : "")
                + hybridCondition(System.getenv(HybridBridge.ENV), System.getenv(HybridBridge.PARTNER_ENV), System.getenv(HybridBridge.T_ENV));
    }

    static String hybridCondition(String mode, String partner, String t) {
        if (mode == null || mode.trim().isEmpty()) return "";
        double th = t == null || t.trim().isEmpty() ? HybridBridge.defaultT(mode.trim()) : Double.parseDouble(t.trim());
        return HybridBridge.stamp(mode.trim(), th, partner);
    }

    /** The "Jev + previews" lane (J4): a jev: seat with LOOKAHEAD=1. Before Jev is asked a menu that offers `simulate`,
     *  the bridge previews each option through the seat's own tool, and each option's criterion carries the preview
     *  (`result_if_taken`) with the disclosure of how it was made. Its own condition, stamped "+previews". */
    static final String PREVIEWS = "+previews";
    /** The disclosure every previewed request carries (state field `previews_note`). */
    static final String PREVIEWS_NOTE = "Each option's result_if_taken is the Forge engine's preview of taking that option "
            + "on a copy of the game: the engine chose any targets, costs and other choices the option needed, and the "
            + "cards hidden from the player (the opponent's hand, both libraries) were dealt at random, so it is one "
            + "possible outcome, not a certainty. A preview that did not run says so; it does not mean the option is illegal.";
    /** Call ids of the bridge's own preview calls, so their results are read as previews and left out of the state. */
    static final String PREVIEW_ID = "jevpv";

    /** The bridge version a variant's requests are stamped with. */
    static String versionOf(String variant) {
        if (!VARIANTS.contains(variant)) throw new IllegalArgumentException("no Decisions variant " + variant + " (" + VARIANTS + ")");
        return "decisions-bridge-" + variant;
    }
    /** The most values a number, a division or a mode's count is listed as. A wider one is not asked (no answer,
     *  logged). docs/harness/MODEL-LIMITS.md. */
    static final int MAX_LISTED = 40;
    /** The call deadline: OPENROUTER_TIMEOUT_MS when an operator pins one, else two minutes. */
    private static final long TIMEOUT_MS = LlmSpikeGui.OpenRouterBridge.TIMEOUT_MS_ENV != null
            ? LlmSpikeGui.OpenRouterBridge.TIMEOUT_MS_ENV : 120000L;

    private final String label, model, endpoint, apiKey;
    private volatile String preamble;
    @Override public void setPreamble(String preamble) { this.preamble = preamble; }
    /** The framing the next ask sends (tests read it to see a match's reframe arrive). */
    String preamble() { return preamble; }
    private String variant = variantFromEnv();
    private JevAsk.Config config = JevAsk.Config.fromEnv();
    private final JevState.Memory memory = new JevState.Memory();
    /** Observability only (OpenRouter groups requests by it; it is never sent to the provider). */
    private final String sessionId = "spike-" + Long.toString(System.currentTimeMillis(), 36);
    private final long timeoutMs;
    private final HttpClient client;
    private long totalMs = 0;
    private int calls = 0;
    private volatile int lastPromptTokens = -1, lastCompletionTokens = -1;
    private volatile double lastCostUsd = -1;
    private volatile long billedPromptTokens = 0, billedCompletionTokens = 0;
    private volatile double costUsd = 0;
    private volatile String lastProvider;

    DecisionsBridge(String label, String model, String preamble, String baseUrl, String apiKey, String consent) {
        this(label, model, preamble, baseUrl, TIMEOUT_MS, apiKey, consent);
    }

    /** Every input passed in, so the egress refusal is reachable whatever the shell carries. */
    DecisionsBridge(String label, String model, String preamble, String baseUrl, long timeoutMs, String apiKey, String consent) {
        LlmSpikeGui.LLMBridgeFactory.requireOpenRouterAccess(baseUrl, consent, apiKey, label);
        this.label = label;
        this.model = model;
        this.preamble = preamble;
        this.endpoint = endpoint(baseUrl);
        this.apiKey = apiKey;
        this.timeoutMs = timeoutMs;
        this.client = HttpClient.newBuilder().connectTimeout(Duration.ofMillis(timeoutMs)).build();
    }

    /** A test seam: ask under {@code v} and {@code cfg} instead of the environment's. */
    DecisionsBridge asking(String v, JevAsk.Config cfg) {
        versionOf(v);
        this.variant = v;
        this.config = cfg;
        return this;
    }

    /** This bridge's condition (the game line's stamp is {@link #condition()}, read from the same environment). */
    String conditionOf() {
        return versionOf(variant) + ("v3".equals(variant) ? "" : config.suffix()) + (previews ? PREVIEWS : "")
                + (search == null ? "" : search.stamp()) + (hybridStamp == null ? "" : hybridStamp);
    }

    /** Set when the seat is a hybrid's Jev (HybridBridge.stamp). */
    String hybridStamp = null;

    String variant() { return variant; }

    /** Set by the factory for a seat with LOOKAHEAD=1 (or by a test). */
    boolean previews = false;

    static boolean isSpec(String spec) { return spec != null && spec.startsWith(PREFIX); }

    /** The Decisions endpoint beside the chat one: `<base without /v1>/alpha/decisions` (OpenRouter serves chat at
     *  /api/v1 and decisions at /api/alpha/decisions). Unset is the real openrouter.ai, as for OpenRouterBridge. */
    static String endpoint(String baseUrl) {
        String b = baseUrl == null || baseUrl.trim().isEmpty() ? LlmSpikeGui.OpenRouterBridge.DEFAULT_BASE_URL : baseUrl.trim();
        while (b.endsWith("/")) b = b.substring(0, b.length() - 1);
        if (b.endsWith("/v1")) b = b.substring(0, b.length() - 3);
        return b + "/alpha/decisions";
    }

    /** The seat offers `answer` only to a bridge that answers by call; this one's answer is always that call. */
    @Override public boolean supportsNativeTools() { return true; }

    /** A text ask has no typed options to put to the model. */
    @Override public String ask(String prompt) {
        transportFailure = false;
        noAnswer("a text ask (no `answer` offered)");
        return null;
    }

    @Override public NativeTools.Turn chat(String messagesJson, String toolsJson, boolean allowCalls) {
        transportFailure = false;
        noAnswer("an ask without the decision's typed options");
        return null;
    }

    /** The last send failed in transport (LLMBridge.lastFailureWasTransport). */
    private volatile boolean transportFailure = false;
    @Override public boolean lastFailureWasTransport() { return transportFailure; }

    @Override public NativeTools.Turn chat(String messagesJson, String toolsJson, boolean allowCalls, AnswerTool.Spec spec) {
        transportFailure = false;
        if (spec == null) return chat(messagesJson, toolsJson, allowCalls);
        lastConfidence = 1.0;
        if (search != null) {
            JevSearch.Outcome o = search.chat(this, messagesJson, toolsJson, allowCalls, spec);
            if (o != null) return o.turn;
        }
        if (previews) {
            NativeTools.Turn pv = previewCalls(messagesJson, toolsJson, allowCalls, spec);
            if (pv != null) return pv;
        }
        Request r = firstRequest(messagesJson, spec);
        if (previews) withPreviews(r, spec, previewResults(messagesJson));
        if (r.composed.refusal != null) { noAnswer(spec.kind + " (" + r.composed.refusal + ")"); return null; }
        long t0 = System.currentTimeMillis();
        int before = requestsSent;
        JsonObject args = JevAsk.run(r.composed, r.state.getAsJsonObject(), (state, questions) -> askOnce(state, questions, spec),
                JevAsk.maxCalls(spec), null);
        totalMs += System.currentTimeMillis() - t0;
        return answer(messagesJson, spec, args, requestsSent - before);
    }

    /** The decision's first request under this bridge's variant and switches, with the seat's choices this turn. */
    Request firstRequest(String messagesJson, AnswerTool.Spec spec) {
        Request r = request(variant, preamble, messagesJson, spec, config, memory.forAsk(messagesJson));
        if (plan != null && r.state.isJsonObject() && !"v3".equals(variant)) r.state.getAsJsonObject().addProperty("plan", plan);
        return r;
    }

    /** A hybrid verifier's question (HybridBridge): Jev's probability that {@code label}, the partner's pick, is a good
     *  play now; null when it could not be asked. One noul about the same state Jev would read for the decision. */
    Double judge(String messagesJson, AnswerTool.Spec spec, String label) {
        Request r = firstRequest(messagesJson, spec);
        if (!r.state.isJsonObject() || "v3".equals(variant)) return null;
        JsonObject state = r.state.getAsJsonObject();
        state.addProperty("candidate", label);
        JsonObject q = JevAsk.noul(JevAsk.instructions("Is `candidate` a good choice for the player in `you` to make now, "
                + "to best reach `goal`? The decision is `decision.asks`.", "candidate", "decision", "you", "opponents", "stack"),
                "A good choice now.", "A poor choice now: another option is clearly better.");
        JsonObject qs = new JsonObject();
        qs.add("good_choice", q);
        JsonObject a = askOnce(JevAsk.stateFor(state, new Composed()), qs, spec);
        if (a == null) return null;
        try { return noulOf(a, "good_choice"); } catch (RuntimeException e) { Swallow.note("DecisionsBridge.judge#r1", e); return null; }
    }

    /** A hybrid's planner note (HybridBridge, planner mode): put in the state as `plan`; null for none. */
    volatile String plan = null;

    /** How sure Jev was of the last decision: the smallest, over its requests, of a choice's probability of the key it
     *  took and a noul's distance from even (max(p, 1 - p)); 1 when nothing was asked. A cascade reads it. */
    volatile double lastConfidence = 1.0;

    static double confidenceOf(JsonObject answers) {
        double c = 1.0;
        for (java.util.Map.Entry<String, JsonElement> e : answers.entrySet()) {
            if (!e.getValue().isJsonObject()) continue;
            JsonObject a = e.getValue().getAsJsonObject();
            String t = a.has("type") ? a.get("type").getAsString() : "";
            if ("choice".equals(t) && a.has("choice")) {
                JsonElement pr = a.get("probabilities");
                String k = a.get("choice").getAsString();
                if (pr != null && pr.isJsonObject() && pr.getAsJsonObject().has(k)) c = Math.min(c, pr.getAsJsonObject().get(k).getAsDouble());
                else if (a.has("confidence")) c = Math.min(c, a.get("confidence").getAsDouble());
            } else if ("noul".equals(t) && a.has("noul") && a.get("noul").isJsonPrimitive()) {
                double p = a.get("noul").getAsDouble();
                c = Math.min(c, Math.max(p, 1 - p));
            }
        }
        return c;
    }

    private int requestsSent = 0;
    int requestsSentCount() { return requestsSent; }

    /** One request: its answers, or null (transport, malformed, a refusal), logged. */
    JsonObject askOnce(JsonObject state, JsonObject questions, AnswerTool.Spec spec) {
        // A choice with one key has its answer already, and a provider may refuse it (OpenAI's decision model: HTTP 400
        // "needs at least 2 choices", 15 times on the hard puzzles, 2026-12-06): it is answered here, not sent. v3 sends
        // as it always did.
        JsonObject settled = new JsonObject();
        if (!"v3".equals(variant)) {
            questions = withoutSettled(questions, settled);
            if (questions.size() == 0) return settled;
        }
        JsonObject asked = askSent(state, questions, spec);
        if (asked == null) return null;
        for (java.util.Map.Entry<String, JsonElement> e : settled.entrySet()) asked.add(e.getKey(), e.getValue());
        return asked;
    }

    /** The questions a provider is sent: every one but a choice with one key, whose answer is put in {@code settled}.
     *  The probe records the same (JevProbe). */
    static JsonObject withoutSettled(JsonObject questions, JsonObject settled) {
        JsonObject rest = new JsonObject();
        for (java.util.Map.Entry<String, JsonElement> q : questions.entrySet()) {
            JsonObject o = q.getValue().getAsJsonObject();
            JsonElement crit = o.get("criteria");
            if ("choice".equals(o.get("type").getAsString()) && crit != null && crit.isJsonObject() && crit.getAsJsonObject().size() == 1) {
                String k = crit.getAsJsonObject().keySet().iterator().next();
                JsonObject a = new JsonObject();
                a.addProperty("type", "choice");
                a.addProperty("choice", k);
                JsonObject p = new JsonObject();
                p.addProperty(k, 1.0);
                a.add("probabilities", p);
                settled.add(q.getKey(), a);
            } else {
                rest.add(q.getKey(), q.getValue());
            }
        }
        return rest;
    }

    private JsonObject askSent(JsonObject state, JsonObject questions, AnswerTool.Spec spec) {
        requestsSent++;
        JsonObject body = new JsonObject();
        body.addProperty("model", model);
        body.add("state", state);
        body.add("questions", questions);
        if (!"v3".equals(variant)) body.addProperty("session_id", sessionId);
        JsonObject resp = send(body.toString());
        if (resp == null) return null;
        JsonElement ans = resp.get("answers");
        if (ans == null || !ans.isJsonObject()) {
            System.out.println("[JEV " + label + "] [JEV-NO-ANSWER] malformed answers for " + spec.kind + ": "
                    + LlmSpikeGui.oneLine(String.valueOf(ans)));
            return null;
        }
        for (java.util.Map.Entry<String, JsonElement> e : ans.getAsJsonObject().entrySet()) {
            JsonElement t = e.getValue().isJsonObject() ? e.getValue().getAsJsonObject().get("type") : null;
            if (t != null && "refusal".equals(t.getAsString())) {
                System.out.println("[JEV " + label + "] [JEV-REFUSAL] the provider declined question " + e.getKey()
                        + " of " + spec.kind + " -> " + LLMBridge.NO_ANSWER);
                return null;
            }
        }
        lastStateBytes = state.toString().getBytes(StandardCharsets.UTF_8).length;
        // A malformed value is the reader's to refuse (no answer), not this bookkeeping's to throw on.
        try { lastConfidence = Math.min(lastConfidence, confidenceOf(ans.getAsJsonObject())); }
        catch (RuntimeException e) { lastConfidence = 0; }
        return ans.getAsJsonObject();
    }

    /** The `answer` call for {@code args} (null: no answer), with the [JEV] line and the seat's memory. */
    NativeTools.Turn answer(String messagesJson, AnswerTool.Spec spec, JsonObject args, int requests) {
        if (args == null) return null;
        calls++;
        memory.note(messagesJson, spec, args);
        System.out.println("[JEV " + label + "] " + conditionOf() + " " + spec.kind + " -> answer " + args + " (requests="
                + requests + ", state_bytes=" + lastStateBytes + ", input_tokens=" + lastPromptTokens + ", cost so far $"
                + String.format(java.util.Locale.ROOT, "%.6f", costUsd) + ")");
        List<NativeTools.Call> one = new ArrayList<>();
        one.add(new NativeTools.Call("jev" + calls, AnswerTool.NAME, args.toString()));
        return NativeTools.Turn.ofCalls(one);
    }

    /** The "Jev + search" lane (J5; JevSearch), or null. Set by the factory under JEV_SEARCH=1, or by a test. */
    JevSearch search = null;

    private int lastStateBytes = 0;

    /** The preview calls for a menu that offers `simulate`, once per ask (none yet answered), PASS last; null when
     *  there is nothing to preview. At most ContextMemory.TOOLS_PER_ASK: the seat's tool budget refuses more. */
    static NativeTools.Turn previewCalls(String messagesJson, String toolsJson, boolean allowCalls, AnswerTool.Spec spec) {
        if (!allowCalls || spec.kind != AnswerTool.Kind.ONE || toolsJson == null || !toolsJson.contains("\"" + NativeTools.SIMULATE + "\"")
                || messagesJson.contains("\"" + PREVIEW_ID) || spec.labels.size() != spec.n) return null;
        int pass = JevAsk.passOption(spec.labels);
        // Only a priority menu (one with PASS): `simulate` refuses any other ask, and every such call was a refusal in
        // the first paid previews games (53 of 386 in g08).
        if (pass == 0) return null;
        List<NativeTools.Call> calls = new ArrayList<>();
        for (int i = 1; i <= spec.n && calls.size() < ContextMemory.TOOLS_PER_ASK; i++)
            if (i != pass) calls.add(new NativeTools.Call(PREVIEW_ID + i, NativeTools.SIMULATE, "{\"option\":" + i + "}"));
        return calls.isEmpty() ? null : NativeTools.Turn.ofCalls(calls);
    }

    /** Option number -> the text of its preview, from the tool results of the bridge's own preview calls. */
    static java.util.Map<Integer, String> previewResults(String messagesJson) {
        java.util.Map<Integer, String> out = new java.util.TreeMap<>();
        try {
            for (JsonElement m : JsonParser.parseString(messagesJson).getAsJsonArray()) {
                JsonObject o = m.getAsJsonObject();
                if (!o.has("tool_call_id")) continue;
                String id = o.get("tool_call_id").getAsString();
                if (id.startsWith(PREVIEW_ID) && o.get("content").isJsonPrimitive()) {
                    String text = o.get("content").getAsString();
                    // A refused or failed preview is not a result: the option reads "did not run", never the error.
                    out.put(Integer.parseInt(id.substring(PREVIEW_ID.length())), text.startsWith("ERROR")
                            ? "The preview did not run for this option." : text);
                }
            }
        } catch (RuntimeException ignore) {
            // no previews: the options go out without them
        }
        return out;
    }

    /** Adds each option's preview to every criterion keyed by that option, and the disclosure to the state. */
    static void withPreviews(Request r, AnswerTool.Spec spec, java.util.Map<Integer, String> previews) {
        if (r.composed.refusal != null || spec.kind != AnswerTool.Kind.ONE || !r.state.isJsonObject()) return;
        List<String> keys = JevAsk.slugs(spec.labels);
        int pass = JevAsk.passOption(spec.labels);
        for (java.util.Map.Entry<String, JsonElement> q : r.composed.questions.entrySet()) {
            JsonElement crit = q.getValue().getAsJsonObject().get("criteria");
            if (crit == null || !crit.isJsonObject()) continue;
            for (int i = 1; i <= keys.size(); i++) {
                JsonElement c = crit.getAsJsonObject().get(keys.get(i - 1));
                if (c == null || !c.isJsonObject()) continue;
                String text = i == pass ? "Passing priority: nothing of yours resolves now; the game moves on."
                        : previews.getOrDefault(i, "The preview did not run for this option (the tool budget of the ask was spent).");
                c.getAsJsonObject().addProperty("result_if_taken", text);
            }
        }
        r.state.getAsJsonObject().addProperty("previews_note", PREVIEWS_NOTE);
    }

    private void noAnswer(String why) {
        System.out.println("[JEV " + label + "] [JEV-NO-ANSWER] " + why + ": not put to a decision model -> "
                + LLMBridge.NO_ANSWER);
    }

    /** One ask as a Decisions request: its state and its questions (or why it cannot be asked). The probe
     *  (JevProbe) builds the same request without sending it. */
    static final class Request {
        final JsonElement state;
        final Composed composed;
        Request(JsonElement state, Composed composed) { this.state = state; this.composed = composed; }
        JsonObject body(String model) {
            JsonObject body = new JsonObject();
            body.addProperty("model", model);
            body.add("state", state);
            body.add("questions", composed.questions);
            return body;
        }
    }

    /** The request of a named variant (DecisionsBridge.VARIANTS) under v4's default switches and no earlier choices. */
    static Request request(String variant, String preamble, String messagesJson, AnswerTool.Spec spec) {
        return request(variant, preamble, messagesJson, spec, JevAsk.Config.defaults(), List.of());
    }

    /** The first request of a named variant; v4 asks with {@code cfg} and shows {@code choices} (the seat's own answers
     *  this turn). */
    static Request request(String variant, String preamble, String messagesJson, AnswerTool.Spec spec, JevAsk.Config cfg,
                           List<String> choices) {
        versionOf(variant);
        if ("v3".equals(variant)) return request(preamble, messagesJson, spec);
        return new Request(JevState.of(preamble, messagesJson, choices), JevAsk.compose(spec, cfg, variant));
    }

    static Request request(String preamble, String messagesJson, AnswerTool.Spec spec) {
        // The docs send `state` as an object or an array (hub.md, tutorial.md); the game is one text field of it.
        JsonObject state = new JsonObject();
        state.addProperty("game", stateText(preamble, messagesJson));
        return new Request(state, compose(spec));
    }

    /** The game text: the system preamble, then each message's text in order (the decision, and on a correction round
     *  the harness's reason the last answer was refused). */
    static String stateText(String preamble, String messagesJson) {
        StringBuilder b = new StringBuilder(preamble == null ? "" : preamble);
        try {
            for (JsonElement m : JsonParser.parseString(messagesJson).getAsJsonArray()) {
                JsonElement c = m.isJsonObject() ? m.getAsJsonObject().get("content") : null;
                if (c == null || !c.isJsonPrimitive()) continue;
                if (b.length() > 0) b.append("\n\n");
                b.append(c.getAsString());
            }
        } catch (RuntimeException e) {
            b.append("\n\n").append(messagesJson);
        }
        return b.toString();
    }

    // ------------------------------------------------------------------ composing the questions

    /** The questions for one decision and how their answers become `answer` arguments; or why it cannot be asked. */
    static final class Composed {
        final JsonObject questions = new JsonObject();
        Function<JsonObject, JsonObject> read;
        /** The inverse of {@link #read}: from an `answer` call's arguments, the answer each question would need to give
         *  for the decision to come out that way (a choice's key as a string, a noul's yes as a boolean); null when the
         *  arguments cannot be composed from these questions. The probe's label (JevProbe). */
        Function<JsonObject, JsonObject> expect;
        /** A decision asked in several requests (v4: a pick loop, a funnel, coarse-to-fine): the next request from this
         *  one's answers, or null when {@link #read} gives the arguments now. Null for a single request. */
        Function<JsonObject, Composed> follow;
        /** Fields this request adds to the state's `decision` (what is already chosen, what remains). */
        final JsonObject decisionFields = new JsonObject();
        String refusal;
        static Composed refused(String why) { Composed c = new Composed(); c.refusal = why; return c; }
    }

    private static final String GAME = "The state is a Magic: The Gathering game as the player sees it; it ends with ";
    private static final String SITUATION = GAME + "one decision and its numbered legal options.";

    static Composed compose(AnswerTool.Spec s) {
        Composed c = new Composed();
        switch (s.kind) {
            case ONE: {
                if (s.labels.size() != s.n) return Composed.refused("its options have no labels");
                c.questions.add("decision", choiceQuestion(SITUATION + " Which option should the player take?", s.labels, false));
                c.read = a -> args("option", new JsonPrimitive(choiceOf(a, "decision", 1, s.n)));
                c.expect = x -> keyed("decision", Integer.toString(x.get("option").getAsInt()));
                return c;
            }
            case MANY: {
                if (s.labels.size() != s.n) return Composed.refused("its options have no labels");
                int max = Math.min(s.max, s.n);
                if (max <= 1) {
                    // At most one pick: one choice among them (and "none" where none is legal), not n independent nouls.
                    c.questions.add("decision", choiceQuestion(SITUATION + " The player picks " + (s.min == 0 ? "at most" : "exactly")
                            + " one of them. Which?", s.labels, s.min == 0));
                    c.read = a -> {
                        int k = choiceOf(a, "decision", s.min == 0 ? 0 : 1, s.n);
                        return args("options", ints(k > 0 ? Collections.singletonList(k) : Collections.emptyList()));
                    };
                    c.expect = x -> {
                        JsonArray o = x.getAsJsonArray("options");
                        return o.size() > 1 ? null : keyed("decision", o.size() == 0 ? "0" : o.get(0).getAsString());
                    };
                    return c;
                }
                for (int i = 1; i <= s.n; i++) {
                    JsonObject crit = new JsonObject();
                    crit.addProperty("true", "Pick option " + i + ": " + s.labels.get(i - 1));
                    crit.addProperty("false", "Do not pick option " + i + ".");
                    c.questions.add("option" + i, question("noul", SITUATION + " The player picks between " + s.min + " and "
                            + max + " of them" + (s.cancel > 0 ? " (option " + s.cancel + " cancels and is picked alone)" : "")
                            + "; where the picks are listed in order, the likeliest comes first. Should option " + i
                            + " be one of the picks?", crit));
                }
                c.read = a -> {
                    double[] p = new double[s.n];
                    for (int i = 1; i <= s.n; i++) p[i - 1] = noulOf(a, "option" + i);
                    return args("options", ints(topPicks(p, s.min, max, s.cancel)));
                };
                c.expect = x -> {
                    List<Integer> picked = intsOf(x.getAsJsonArray("options"));
                    JsonObject e = new JsonObject();
                    for (int i = 1; i <= s.n; i++) e.addProperty("option" + i, picked.contains(i));
                    return e;
                };
                return c;
            }
            case MANY_REPEAT: {
                // A mode may be picked more than once: one choice per mode of how many times.
                if (s.labels.size() != s.n) return Composed.refused("its options have no labels");
                if (s.max + 1L > MAX_LISTED) return Composed.refused("up to " + s.max + " picks of a mode is more than "
                        + MAX_LISTED + " counts");
                for (int i = 1; i <= s.n; i++) {
                    JsonObject crit = new JsonObject();
                    for (int k = 0; k <= s.max; k++)
                        crit.addProperty(Integer.toString(k), k == 0 ? "Do not pick it." : "Pick it " + k + (k == 1 ? " time." : " times."));
                    c.questions.add("count" + i, question("choice", SITUATION + " The player picks between " + s.min + " and "
                            + s.max + " in all, and the same option may be picked more than once"
                            + (s.limit == null ? "" : "; " + s.limit) + ". How many times should "
                            + "option " + i + " (" + s.labels.get(i - 1) + ") be picked?", crit));
                }
                c.read = a -> {
                    int[] counts = new int[s.n];
                    double[] sure = new double[s.n];
                    for (int i = 1; i <= s.n; i++) {
                        counts[i - 1] = choiceOf(a, "count" + i, 0, s.max);
                        sure[i - 1] = probabilityOf(a, "count" + i, counts[i - 1]);
                    }
                    return args("options", ints(repeatPicks(counts, sure, s.min, s.max, s.weights, s.budget)));
                };
                c.expect = x -> {
                    int[] counts = new int[s.n];
                    for (int i : intsOf(x.getAsJsonArray("options"))) counts[i - 1]++;
                    JsonObject e = new JsonObject();
                    for (int i = 1; i <= s.n; i++) e.addProperty("count" + i, Integer.toString(counts[i - 1]));
                    return e;
                };
                return c;
            }
            case KEEP: {
                JsonObject crit = new JsonObject();
                crit.addProperty("true", "Keep this hand.");
                crit.addProperty("false", "Mulligan: shuffle it away and draw a new hand.");
                c.questions.add("keep", question("noul", GAME + "the player's opening hand. Should the player keep this hand?", crit));
                c.read = a -> args("keep", new JsonPrimitive(noulOf(a, "keep") >= 0.5));
                c.expect = x -> {
                    JsonObject e = new JsonObject();
                    e.addProperty("keep", x.get("keep").getAsBoolean());
                    return e;
                };
                return c;
            }
            case NUMBER: {
                // Long arithmetic: chooseWideKeywordCost asks for 0..Integer.MAX_VALUE, whose int size overflows.
                if ((long) s.max - (long) s.min + 1L > MAX_LISTED)
                    return Composed.refused("a number from " + s.min + " through " + s.max + " has more than " + MAX_LISTED + " values");
                JsonObject crit = new JsonObject();
                for (int v = s.min; v <= s.max; v++) crit.addProperty(Integer.toString(v), "The number " + v + ".");
                c.questions.add("decision", question("choice", GAME + "a decision that asks for a number from " + s.min
                        + " through " + s.max + ". Which number?", crit));
                c.read = a -> args("number", new JsonPrimitive(choiceOf(a, "decision", s.min, s.max)));
                c.expect = x -> keyed("decision", Integer.toString(x.get("number").getAsInt()));
                return c;
            }
            case BLOCKS: {
                for (int b = 1; b <= s.n; b++) {
                    String blocker = s.labels.get(b - 1);
                    if (s.blockLimit(b) > 1) {
                        // A blocker that may block several attackers: a yes/no for each, so it can block more than one.
                        for (int at = 1; at <= s.m; at++) {
                            JsonObject crit = new JsonObject();
                            crit.addProperty("true", blocker + " blocks " + s.labels2.get(at - 1) + ".");
                            crit.addProperty("false", blocker + " does not block " + s.labels2.get(at - 1) + ".");
                            c.questions.add("block" + b + "_" + at, question("noul", GAME + "the player's declare-blockers "
                                    + "decision. The player's " + blocker + " can block up to " + s.blockLimit(b) + " attackers. "
                                    + "Should it block " + s.labels2.get(at - 1) + "? Every blocker is decided at once.", crit));
                        }
                        continue;
                    }
                    JsonObject crit = new JsonObject();
                    crit.addProperty("0", "Do not block with " + blocker + ".");
                    for (int at = 1; at <= s.m; at++) crit.addProperty(Integer.toString(at), "Block " + s.labels2.get(at - 1) + ".");
                    c.questions.add("blocker" + b, question("choice", GAME + "the player's declare-blockers decision. Which "
                            + "attacker, if any, should the player's blocker " + blocker + " block? Every blocker "
                            + "is decided at once.", crit));
                }
                c.read = a -> {
                    JsonArray blocks = new JsonArray();
                    for (int b = 1; b <= s.n; b++) {
                        List<Integer> ats = new ArrayList<>();
                        if (s.blockLimit(b) > 1) {
                            double[] p = new double[s.m];
                            for (int at = 1; at <= s.m; at++) p[at - 1] = noulOf(a, "block" + b + "_" + at);
                            ats = topPicks(p, 0, Math.min(s.blockLimit(b), s.m), -1);
                            Collections.sort(ats);
                        } else {
                            int at = choiceOf(a, "blocker" + b, 0, s.m);
                            if (at > 0) ats.add(at);
                        }
                        for (int at : ats) {
                            JsonObject pair = new JsonObject();
                            pair.addProperty("blocker", b);
                            pair.addProperty("attacker", at);
                            blocks.add(pair);
                        }
                    }
                    return args("blocks", blocks);
                };
                c.expect = x -> {
                    JsonObject e = new JsonObject();
                    for (int b = 1; b <= s.n; b++) {
                        List<Integer> ats = new ArrayList<>();
                        for (JsonElement pe : x.getAsJsonArray("blocks")) {
                            JsonObject pair = pe.getAsJsonObject();
                            if (pair.get("blocker").getAsInt() == b) ats.add(pair.get("attacker").getAsInt());
                        }
                        if (s.blockLimit(b) > 1) {
                            for (int at = 1; at <= s.m; at++) e.addProperty("block" + b + "_" + at, ats.contains(at));
                        } else {
                            if (ats.size() > 1) return null;
                            e.addProperty("blocker" + b, ats.isEmpty() ? "0" : Integer.toString(ats.get(0)));
                        }
                    }
                    return e;
                };
                return c;
            }
            case ALLOC: {
                if (s.labels.size() != s.n) return Composed.refused("its targets have no labels");
                List<int[]> splits = new ArrayList<>();
                if (!splits(s.n, new int[s.n], 0, s.max, splits))
                    return Composed.refused(s.max + " divided among " + s.n + " targets has more than " + MAX_LISTED + " splits");
                List<String> labels = new ArrayList<>();
                for (int[] sp : splits) {
                    StringBuilder b = new StringBuilder();
                    for (int i = 0; i < s.n; i++) b.append(i == 0 ? "" : ", ").append(sp[i]).append(" to ").append(s.labels.get(i));
                    labels.add(b.toString());
                }
                c.questions.add("decision", choiceQuestion(SITUATION + " The decision divides " + s.max + " among "
                        + s.n + " targets. Which division?", labels, false));
                c.read = a -> {
                    JsonArray am = new JsonArray();
                    for (int x : splits.get(choiceOf(a, "decision", 1, splits.size()) - 1)) am.add(x);
                    return args("amounts", am);
                };
                c.expect = x -> {
                    List<Integer> want = intsOf(x.getAsJsonArray("amounts"));
                    for (int i = 0; i < splits.size(); i++) {
                        List<Integer> sp = new ArrayList<>();
                        for (int v : splits.get(i)) sp.add(v);
                        if (sp.equals(want)) return keyed("decision", Integer.toString(i + 1));
                    }
                    return null;
                };
                return c;
            }
            case CARD:
                return Composed.refused("naming a card has no closed list of options");
            default:
                return Composed.refused("no mapping");
        }
    }

    /** Every way to divide {@code left} among the slots from {@code i}; false once there would be more than MAX_LISTED. */
    private static boolean splits(int n, int[] cur, int i, int left, List<int[]> out) {
        return splits(n, cur, i, left, out, MAX_LISTED);
    }

    /** As above, with the most splits listed ({@code limit}: v4's list maximum). */
    static boolean splits(int n, int[] cur, int i, int left, List<int[]> out, int limit) {
        if (i == n - 1) {
            if (out.size() >= limit) return false;
            cur[i] = left;
            out.add(cur.clone());
            return true;
        }
        for (int v = left; v >= 0; v--) {
            cur[i] = v;
            if (!splits(n, cur, i + 1, left - v, out, limit)) return false;
        }
        return true;
    }

    static JsonObject question(String type, String instructions, JsonObject criteria) {
        JsonObject q = new JsonObject();
        q.addProperty("type", type);
        q.addProperty("instructions", instructions);
        q.add("criteria", criteria);
        return q;
    }

    /** A choice question over 1-based options ("0" for none when {@code none}). */
    private static JsonObject choiceQuestion(String instructions, List<String> labels, boolean none) {
        JsonObject crit = new JsonObject();
        if (none) crit.addProperty("0", "None of them.");
        for (int i = 0; i < labels.size(); i++) crit.addProperty(Integer.toString(i + 1), labels.get(i));
        return question("choice", instructions, crit);
    }

    /** The option key a choice answer took, as a number in [lo, hi]; throws (no answer) when it is not one of them. */
    private static int choiceOf(JsonObject answers, String key, int lo, int hi) {
        JsonObject a = answers.getAsJsonObject(key);
        if (a == null || !"choice".equals(a.get("type").getAsString())) throw new IllegalArgumentException("no choice " + key);
        int k = Integer.parseInt(a.get("choice").getAsString().trim());
        if (k < lo || k > hi) throw new IllegalArgumentException("choice " + k + " is not in the criteria");
        return k;
    }

    /** The probability a choice answer gave its chosen key; its `confidence` when it lists none, else 1. */
    private static double probabilityOf(JsonObject answers, String key, int chosen) {
        JsonObject a = answers.getAsJsonObject(key);
        JsonElement probs = a.get("probabilities");
        if (probs != null && probs.isJsonObject() && probs.getAsJsonObject().has(Integer.toString(chosen)))
            return probs.getAsJsonObject().get(Integer.toString(chosen)).getAsDouble();
        JsonElement conf = a.get("confidence");
        return conf != null && conf.isJsonPrimitive() ? conf.getAsDouble() : 1.0;
    }

    /** A noul answer's probability of yes; throws (no answer) when it is missing or not a probability. */
    static double noulOf(JsonObject answers, String key) {
        JsonObject a = answers.getAsJsonObject(key);
        if (a == null || !"noul".equals(a.get("type").getAsString())) throw new IllegalArgumentException("no noul " + key);
        JsonPrimitive v = a.getAsJsonPrimitive("noul");
        if (v == null || !v.isNumber()) throw new IllegalArgumentException("noul " + v + " is not a number");
        double p = v.getAsDouble();
        if (!(p >= 0 && p <= 1)) throw new IllegalArgumentException("noul " + p + " is not a probability");
        return p;
    }

    static List<Integer> intsOf(JsonArray a) {
        List<Integer> out = new ArrayList<>();
        for (JsonElement e : a) out.add(e.getAsInt());
        return out;
    }

    /** One question's expected choice key. */
    static JsonObject keyed(String question, String key) {
        JsonObject e = new JsonObject();
        e.addProperty(question, key);
        return e;
    }

    static JsonArray ints(List<Integer> xs) {
        JsonArray a = new JsonArray();
        for (int x : xs) a.add(x);
        return a;
    }

    static JsonObject args(String field, JsonElement v) {
        JsonObject o = new JsonObject();
        o.add(field, v);
        return o;
    }

    /**
     * The 1-based picks from each option's probability of yes ({@code p[0]} is option 1): every option at 0.5 or above,
     * likeliest first, but never fewer than {@code min} or more than {@code max}. The cancel option (1-based, or -1) is
     * picked alone when it is at 0.5 or above and the likeliest of all; otherwise it is never picked.
     */
    static List<Integer> topPicks(double[] p, int min, int max, int cancel) {
        return topPicks(p, min, max, cancel, 0.5);
    }

    /** As above, with yes at {@code threshold} and above (v4's per-question thresholds). */
    static List<Integer> topPicks(double[] p, int min, int max, int cancel, double threshold) {
        List<Integer> cands = new ArrayList<>();
        for (int i = 1; i <= p.length; i++) if (i != cancel) cands.add(i);
        cands.sort(Comparator.comparingDouble((Integer i) -> -p[i - 1]).thenComparingInt(i -> i));
        if (cancel >= 1 && cancel <= p.length && p[cancel - 1] >= threshold
                && (cands.isEmpty() || p[cancel - 1] >= p[cands.get(0) - 1])) return List.of(cancel);
        int yes = 0;
        for (int i : cands) if (p[i - 1] >= threshold) yes++;
        int k = Math.max(min, Math.min(yes, max));
        return new ArrayList<>(cands.subList(0, Math.min(k, cands.size())));
    }

    /**
     * The picks of a repeatable choice from each option's count ({@code counts[0]} is option 1) and the probability the
     * model gave that count, in option order. Above {@code max}, the surest counts are kept first; below {@code min},
     * the surest option picked at least once (else option 1) is picked again until the minimum. Under a weighted cap
     * ({@code weights}, {@code budget}: a pawprint charm's {P}, #417; null and -1 for none) the surer counts are kept
     * while they fit, so the composed answer is within the budget instead of refused, and the padding adds that option
     * while it fits, else the cheapest option that does.
     */
    static List<Integer> repeatPicks(int[] counts, double[] sure, int min, int max, int[] weights, int budget) {
        boolean capped = weights != null && budget >= 0;
        int left = budget;
        List<Integer> order = new ArrayList<>();
        for (int i = 1; i <= counts.length; i++) order.add(i);
        order.sort(Comparator.comparingDouble((Integer i) -> -sure[i - 1]).thenComparingInt(i -> i));
        int[] kept = new int[counts.length];
        int total = 0;
        for (int i : order) {
            int take = Math.min(counts[i - 1], max - total);
            if (capped && weights[i - 1] > 0) take = Math.min(take, left / weights[i - 1]);
            kept[i - 1] = take;
            total += take;
            if (capped) left -= take * weights[i - 1];
        }
        int pad = 1;
        for (int i : order) if (counts[i - 1] > 0) { pad = i; break; }
        if (capped && weights[pad - 1] > left)
            for (int i = 1; i <= weights.length; i++) if (weights[i - 1] < weights[pad - 1]) pad = i;
        while (total < min && (!capped || weights[pad - 1] <= left)) {
            kept[pad - 1]++;
            total++;
            if (capped) left -= weights[pad - 1];
        }
        List<Integer> out = new ArrayList<>();
        for (int i = 1; i <= kept.length; i++) for (int k = 0; k < kept[i - 1]; k++) out.add(i);
        return out;
    }

    // ------------------------------------------------------------------ the request

    /** One POST; the parsed body, or null (non-200, timeout, unparseable), logged. Usage is billed when present. */
    private JsonObject send(String body) {
        // A call that fails has no usage of its own: its row must not repeat the last call's bill.
        lastPromptTokens = -1;
        lastCompletionTokens = -1;
        lastCostUsd = -1;
        try {
            HttpRequest.Builder rb = HttpRequest.newBuilder().uri(URI.create(endpoint))
                    .header("Content-Type", "application/json");
            // Never a key to loopback (OpenRouterBridge's rule, LoopbackKeyTest).
            String auth = LlmSpikeGui.OpenRouterBridge.authorizationHeader(apiKey, endpoint);
            if (auth != null) rb.header("Authorization", auth);
            HttpRequest req = rb.POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                    .timeout(HttpDeadline.requestTimeout(timeoutMs)).build();
            HttpResponse<String> resp = Transcript.send("decisions", label, client, req, body, timeoutMs);
            if (resp == null) {
                String why = HttpDeadline.LAST_STOP.get();
                transportFailure = HttpDeadline.gaveNoReply(why);
                System.out.println("[JEV " + label + "] [JEV-NO-ANSWER] no response within " + timeoutMs + " ms (" + why + ")");
                return null;
            }
            if (resp.statusCode() != 200) {
                transportFailure = true;
                String err = resp.body() == null ? "" : resp.body().replaceAll("\\s+", " ");
                System.out.println("[JEV " + label + "] [JEV-NO-ANSWER] HTTP " + resp.statusCode() + ": "
                        + (err.length() > 400 ? err.substring(0, 400) + "..." : err));
                return null;
            }
            JsonObject o = JsonParser.parseString(resp.body()).getAsJsonObject();
            bill(o);
            return o;
        } catch (Exception e) {
            transportFailure = HttpDeadline.transportError(e);
            System.out.println("[JEV " + label + "] [JEV-NO-ANSWER] error: " + e);
            return null;
        }
    }

    /** usage.input_tokens / output_tokens are the seat's prompt / completion tokens (eval/cost_report.py prices them);
     *  usage.cost, the provider's own figure, is the call's `cost_usd` and summed beside them. A response is billed
     *  whether or not its answers are usable. */
    private void bill(JsonObject o) {
        if (o.has("provider") && o.get("provider").isJsonPrimitive()) lastProvider = o.get("provider").getAsString();
        if (o.has("model") && o.get("model").isJsonPrimitive()) LlmSpikeGui.servedModels.put(label, o.get("model").getAsString());
        JsonElement u = o.get("usage");
        if (u == null || !u.isJsonObject()) return;
        JsonObject us = u.getAsJsonObject();
        lastPromptTokens = us.has("input_tokens") ? us.get("input_tokens").getAsInt() : -1;
        lastCompletionTokens = us.has("output_tokens") ? us.get("output_tokens").getAsInt() : -1;
        billedPromptTokens += Math.max(0, lastPromptTokens);
        billedCompletionTokens += Math.max(0, lastCompletionTokens);
        if (us.has("cost") && us.get("cost").isJsonPrimitive()) {
            lastCostUsd = us.get("cost").getAsDouble();
            costUsd += lastCostUsd;
        }
    }

    /** The provider's own reported cost of every request that came back, in USD. */
    double getCostUsd() { return costUsd; }

    @Override public double getLastCostUsd() { return lastCostUsd; }
    @Override public String getLabel() { return label; }
    @Override public String getModel() { return model; }
    @Override public long getTotalMs() { return totalMs; }
    @Override public int getCalls() { return calls; }
    @Override public int getLastPromptTokens() { return lastPromptTokens; }
    @Override public int getLastCompletionTokens() { return lastCompletionTokens; }
    @Override public long getBilledPromptTokens() { return billedPromptTokens; }
    @Override public long getBilledCompletionTokens() { return billedCompletionTokens; }
    @Override public String getLastProvider() { return lastProvider; }
}
