package forge.spike;

import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static forge.spike.LlmSpikeGui.*;

/**
 * Infra defaults (max output tokens, timeout, OpenRouter "reasoning" hint, temperature) keyed by a
 * case-insensitive SUBSTRING match against the model id (e.g. "deepseek" matches
 * "deepseek/deepseek-v4-pro"). ONE uniform row serves every key: the budget must not depend on
 * which model is playing, or an eval compares models under different infra and the row with the
 * smaller cap is the one whose answer is truncated and then retried with reasoning DISABLED --
 * measured, that is a different question, not a slower one. The per-model values this table used
 * to carry (4000/8000/16000 smart, 512/1024 fast) came from HARNESS-ANALYSIS.md D1/F2, where one
 * flat 2048-tok/90s/1-retry config starved verbose reasoners (deepseek, gpt, kimi) while being
 * needlessly generous for terse ones; a generous uniform cap answers the starvation without making
 * the harness part of the measurement.
 *
 * History worth keeping: every finish_reason=length -> bridge-down conversion in the 2026-07-21
 * gpt-5/deepseek sweep (8 and 10 events, matching sweep-verdicts.json exactly) was on the FAST
 * tier, and the [TRUNCATED->RETRY] path never fired once, because isNonAnswer(content) ran BEFORE
 * the truncation-retry check and an empty content with a length finish is indistinguishable from a
 * plain non-answer. That ordering was an architecture bug and is fixed in OpenRouterBridge.ask():
 * the finish_reason=="length" retry now runs first. It retries once at twice the budget (at most 64000
 * tokens) with the same reasoning effort, on either tier (critique V2, harness-epoch-106: it used to
 * retry a reasoning row with reasoning off).
 *
 * Env OPENROUTER_MODEL_CFG (JSON) can add rows or override individual fields on existing ones
 * without a rebuild, e.g. {@code {"mistral":{"maxTokens":6000},"deepseek":{"timeoutMs":150000}}}.
 * A malformed value logs once and the built-in table below is used untouched — additive override,
 * never a hard replacement.
 */
final class ModelCfg {

    final int maxTokens;
    final long timeoutMs;
    final String reasoningEffort; // nullable — smart tier only
    final Double temperature;     // nullable — omitted from the request body when null
    final int fastMaxTokens;
    final long fastTimeoutMs;
    /** Reasoning effort for the FAST tier, nullable. A reasoning model applies its own default when
     *  this is absent, which for a mechanical answer ("which target?", "keep or mulligan?") is pure
     *  latency: the hidden reasoning can consume the whole max_tokens budget before any answer token,
     *  provoking a truncation-retry at double the budget. Measured 2026-10-13 on
     *  deepseek-v4.1-flash: a fast-tier decision burned 4000 tokens of reasoning, retried at 8000,
     *  and took 182s for one number.
     *
     *  "none" is the sentinel that DISABLES reasoning (reasoning:{enabled:false}), except for a
     *  MANDATORY_REASONING_FLOOR model, which refuses that and is sent its lowest effort; measured 1.3s /
     *  65 completion tokens vs ~7s / ~850 with any effort value, because ~95% of the completion was
     *  hidden reasoning for a ~50-token answer. Effort values ("low"/"minimal") do NOT reliably cut
     *  it. Reasoning is kept ON for the smart tier, where planning and timing actually need it. */
    final String fastReasoningEffort;

    ModelCfg(int maxTokens, long timeoutMs, String reasoningEffort, Double temperature,
             int fastMaxTokens, long fastTimeoutMs) {
        this(maxTokens, timeoutMs, reasoningEffort, temperature, fastMaxTokens, fastTimeoutMs, null);
    }

    ModelCfg(int maxTokens, long timeoutMs, String reasoningEffort, Double temperature,
             int fastMaxTokens, long fastTimeoutMs, String fastReasoningEffort) {
        this.maxTokens = maxTokens;
        this.timeoutMs = timeoutMs;
        this.reasoningEffort = reasoningEffort;
        this.temperature = temperature;
        this.fastMaxTokens = fastMaxTokens;
        this.fastTimeoutMs = fastTimeoutMs;
        this.fastReasoningEffort = fastReasoningEffort;
    }

    private static final Map<String, ModelCfg> TABLE = buildTable();

    /**
     * The effective table, rendered canonically: every row, every field, key-sorted.
     *
     * This is what {@code model_cfg_sha} hashes. It used to hash the OPENROUTER_MODEL_CFG env
     * string alone and return the constant "builtin" when that was unset -- which is to say the
     * built-in values, the ones almost every run actually uses, were never in provenance at all.
     * Changing a timeout or a token cap moved no sha and invalidated no artifact, so two runs
     * with materially different infra were indistinguishable on disk. That is the same failure
     * ContextProfileTest exists to prevent: something shaped like identity that identifies
     * nothing. It matters concretely here -- an OpenRouter timeout is outcome-determining (an
     * unbounded one emptied the whole PZL LLM arm), and until now no artifact recorded it.
     *
     * <p>The {@code : , |} delimiters are unescaped. Every built-in value is a number or a short
     * keyword, but {@code reasoningEffort} can be set to arbitrary text through
     * {@code OPENROUTER_MODEL_CFG}, so an operator CAN feed a delimiter in and make two distinct
     * tables render alike. Provenance only, self-inflicted, and not a trust boundary -- but
     * escape the fields here before this string is ever used for anything but a hash.
     */
    static String canonical() {
        StringBuilder sb = new StringBuilder("modelcfg.v1|");
        for (String key : new java.util.TreeSet<>(TABLE.keySet())) {
            ModelCfg c = TABLE.get(key);
            sb.append(key).append(':')
              .append(c.maxTokens).append(',').append(c.timeoutMs).append(',')
              .append(c.reasoningEffort).append(',').append(c.temperature).append(',')
              .append(c.fastMaxTokens).append(',').append(c.fastTimeoutMs).append(',')
              .append(c.fastReasoningEffort).append('|');
        }
        // The floor changes the reasoning sent wherever "none" is, so it is part of the condition.
        sb.append("floor");
        for (Map.Entry<String, String> e : new java.util.TreeMap<>(OpenRouterBridge.MANDATORY_REASONING_FLOOR).entrySet())
            sb.append(':').append(e.getKey()).append('=').append(e.getValue());
        return sb.append('|').toString();
    }

    private static Map<String, ModelCfg> buildTable() {
        Map<String, ModelCfg> t = new java.util.LinkedHashMap<>();
        // ONE uniform config for every row: the answer budget must not depend on which model is
        // playing, or an eval compares models under different infra, and the row with the smaller
        // cap is the one whose answer is truncated and then retried with reasoning DISABLED --
        // measured, that is a different question, not a slower one. It cannot be fixed by capping
        // reasoning separately: OpenRouter's `reasoning.max_tokens` is Anthropic-style and the
        // authorised model does not accept it (its model entry has no supports_max_tokens, and
        // supported_efforts is max/high/low, so the "medium" this table used to send was not a
        // value the model has). max_tokens IS the thinking budget, not just the answer budget:
        // OpenRouter derives reasoning from it through the effort fraction and no effort hint is
        // sent, so the cap decides how long the model may think. Measured on ONE deck (Elves, the
        // same seed pair) at 16000 vs 6000 via OPENROUTER_MODEL_CFG, no rebuild: max completion
        // 14989 vs 4600, p90 4876 vs 3978, median 1382 vs 1203. The cap clips the TAIL -- exactly
        // the hard decisions -- which is why raising it bought thinking rather than headroom. 16000
        // still clipped: 9 of ~1,770 deepseek calls in runs/compare hit it, every one a hard main
        // phase (8 castable + 2 lands), and the truncation retry then answered it with reasoning
        // OFF -- the hardest decisions decided without thinking. 32000 (2026-10-15), with the
        // timeout doubled to 300s so the longer think can finish (16000 tokens took 80-130s); separating the two budgets properly needs an explicit,
        // supported reasoning.effort (SMART_REASONING_EFFORT, below). A model that still overruns is
        // retried once with the same reasoning and twice the room ([TRUNCATED->RETRY], harness-epoch-106),
        // which the game log and match_review report per game, so the tail is visible rather than silent.
        //
        // The fast tier (two-tier runs only; ONE_TIER uses this smart row everywhere) keeps reasoning
        // off -- that is what the two-tier arm IS; a model that refuses that gets its lowest effort
        // (MANDATORY_REASONING_FLOOR) -- but its answer is no longer cut: 1024 tokens
        // truncated 2 of 170 fast calls in runs/compare/two-tier. 8192 tokens and 120s
        // (docs/harness/MODEL-LIMITS.md).
        // SMART_REASONING_EFFORT: an explicit reasoning effort for the smart tier, sent and stamped (reasoning_effort_a/_b,
        // critique V1: none was sent, so the provider's default of the day decided, unstamped). Unset: no field.
        String effort = System.getenv("SMART_REASONING_EFFORT");
        ModelCfg uniform = new ModelCfg(32000, 300000, effort == null || effort.isBlank() ? null : effort.trim(), null, 8192, 120000, "none");
        // THE TIMEOUT IS LOAD-BEARING: LlmSpikeHeadless sizes its post-cap shutdown grace from
        // maxDecisionMs() (three attempts of the slowest timeout), and run_batch.py's backstop budgets
        // for that with a hardcoded GRACE_S = 1000 (it cannot call the Java side). 300s gives a
        // grace of about 912s, inside that budget. Raising any timeout further REQUIRES raising GRACE_S too, or
        // capped games get killed before an in-flight ask lands — the orphaned-row silent drop
        // that defect_analyzer.py exists to catch. graceFitsRunBatchBudget() in LlmSpikeTest
        // asserts this mechanically so it cannot be forgotten.
        for (String key : new String[]{"opus", "sonnet", "haiku", "deepseek", "gpt", "kimi", "default"})
            t.put(key, uniform);
        // A model that cannot be told to stop reasoning (grok-4.7, Sonnet 5.5, the Gemini models, ...)
        // takes this row too: send() replaces its "none" with MANDATORY_REASONING_FLOOR's lowest effort,
        // on the fast tier and the truncation retry alike. Keep it per model id, never per family: a
        // grok-wide row would send "low" to grok-build-0.1 (no efforts) and to grok-4.3 (can turn it off).
        // A config that does not read stops the run, as an unknown CONTEXT_PROFILE does (critique V7: it fell back to
        // the defaults with one log line).
        try { applyEnvOverride(t); }
        catch (Exception e) { throw new IllegalStateException("OPENROUTER_MODEL_CFG does not parse: " + e, e); }
        return t;
    }

    /** Minimal hand-rolled parse (matches this file's existing extractJsonString style — no JSON
     *  library dependency) for a flat {@code {"key": {"field":value, ...}, ...}} shape. */
    private static void applyEnvOverride(Map<String, ModelCfg> t) {
        String json = System.getenv("OPENROUTER_MODEL_CFG");
        if (json == null || json.isEmpty()) return;
        Matcher rows = Pattern.compile("\"([^\"]+)\"\\s*:\\s*\\{([^}]*)\\}").matcher(json);
        while (rows.find()) {
            String key = rows.group(1).toLowerCase(Locale.ROOT);
            String fields = rows.group(2);
            ModelCfg base = t.containsKey(key) ? t.get(key) : t.get("default");
            ModelCfg merged = new ModelCfg(
                    intField(fields, "maxTokens", base.maxTokens),
                    longField(fields, "timeoutMs", base.timeoutMs),
                    strField(fields, "reasoningEffort", base.reasoningEffort),
                    doubleField(fields, "temperature", base.temperature),
                    intField(fields, "fastMaxTokens", base.fastMaxTokens),
                    longField(fields, "fastTimeoutMs", base.fastTimeoutMs),
                    strField(fields, "fastReasoningEffort", base.fastReasoningEffort));
            t.put(key, merged);
            System.out.println("[MODEL-CFG] override applied for \"" + key + "\" from OPENROUTER_MODEL_CFG");
        }
    }
    private static int intField(String body, String name, int def) {
        Matcher m = Pattern.compile("\"" + name + "\"\\s*:\\s*(\\d+)").matcher(body);
        return m.find() ? Integer.parseInt(m.group(1)) : def;
    }
    private static long longField(String body, String name, long def) {
        Matcher m = Pattern.compile("\"" + name + "\"\\s*:\\s*(\\d+)").matcher(body);
        return m.find() ? Long.parseLong(m.group(1)) : def;
    }
    private static String strField(String body, String name, String def) {
        Matcher m = Pattern.compile("\"" + name + "\"\\s*:\\s*\"([^\"]*)\"").matcher(body);
        return m.find() ? m.group(1) : def;
    }
    private static Double doubleField(String body, String name, Double def) {
        Matcher m = Pattern.compile("\"" + name + "\"\\s*:\\s*([0-9.]+)").matcher(body);
        return m.find() ? Double.valueOf(m.group(1)) : def;
    }

    /** Case-insensitive substring match against the model id; falls back to the "default" row. */
    static ModelCfg forModel(String modelId) {
        if (modelId != null) {
            String m = modelId.toLowerCase(Locale.ROOT);
            for (Map.Entry<String, ModelCfg> e : TABLE.entrySet()) {
                if (!"default".equals(e.getKey()) && m.contains(e.getKey())) return e.getValue();
            }
        }
        return TABLE.get("default");
    }

    /** Largest per-request timeout configured for any known model, either tier (e.g. 150s for
     *  kimi's smart tier). Used by LlmSpikeHeadless to size its post-wall-clock-cap shutdown
     *  grace window: a "-> asking" line is logged BEFORE the blocking HTTP call, so if the cap
     *  fires while that call is still in flight and the grace window is shorter than the call's
     *  own timeout, System.exit() kills the JVM before the reply lands and PlayerControllerLLM
     *  .evalDec() ever runs for it — a real ask the log claims happened with no jsonl row to
     *  match, i.e. exactly the defect_analyzer.py silent-drop reconciliation gap. Does NOT
     *  account for the flat OPENROUTER_TIMEOUT_MS / CLAUDE_DEADLINE_MS operator overrides
     *  (out of scope here); a run using one of those above this value can still race the cap. */
    static long maxConfiguredTimeoutMs() {
        long max = 0;
        for (ModelCfg c : TABLE.values()) max = Math.max(max, Math.max(c.timeoutMs, c.fastTimeoutMs));
        return max;
    }

    /**
     * The longest ONE DECISION can legitimately take -- which is not one timeout.
     *
     * A null reply sends PlayerControllerLLM.ask() into its retry loop: up to
     * BRIDGE_RETRY_BACKOFF_MS.length additional attempts, each getting a FULL fresh timeout,
     * plus the backoffs between them. So the real worst case is 3 x the slowest configured
     * timeout, not 1 -- 542.5s today, against a post-cap grace built from
     * maxConfiguredTimeoutMs() + 10s = 190s. A game capped while a decision was on its second
     * or third attempt therefore got System.exit()'d with the ask in flight and no jsonl row
     * written: precisely the silent drop that grace exists to prevent, arriving through the one
     * path its arithmetic did not consider.
     *
     * Pre-existing, but reached more often after 9899f58f made OpenRouter timeouts real -- a
     * timeout is now the common way to get the null that starts the retry loop, where before
     * the call simply ran long and returned.
     */
    static long maxDecisionMs() {
        long backoff = 0;
        // The longer of the two waits a retry can take, jitter included.
        for (int i = 0; i < PlayerControllerLLM.BRIDGE_RETRY_BACKOFF_MS.length; i++)
            backoff += Math.max(PlayerControllerLLM.BRIDGE_RETRY_BACKOFF_MS[i], PlayerControllerLLM.PROVIDER_RETRY_BACKOFF_MS[i] * 3 / 2);
        long attempts = PlayerControllerLLM.BRIDGE_RETRY_BACKOFF_MS.length + 1;
        return maxConfiguredTimeoutMs() * attempts + backoff;
    }
}
