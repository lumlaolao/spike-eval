package forge.spike;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static forge.spike.LlmSpikeGui.*;

/** Stateless HTTP bridge to any model reachable through OpenRouter (or any
 *  OpenAI-compatible chat-completions endpoint). Each ask sends the preamble
 *  as a system message and the full snapshot as a user message — no conversation
 *  history is maintained because the controller's prompt already contains the
 *  entire game state. */
final class OpenRouterBridge implements ChatSessionBridge.MessagesBridge {
    private static final String API_KEY = System.getenv("OPENROUTER_API_KEY");
    /** The real endpoint, when OPENROUTER_BASE_URL is unset (DecisionsBridge derives its own from it). */
    static final String DEFAULT_BASE_URL = "https://openrouter.ai/api/v1";
    private static final String BASE_URL = System.getenv().getOrDefault("OPENROUTER_BASE_URL", DEFAULT_BASE_URL);
    // Explicit operator override: when set, pins EVERY model's timeout to this one value
    // (matches prior behavior exactly). Unset -> each bridge uses its own per-tier/per-model
    // default from ModelCfg instead of one flat number — Infra-1/Infra-2.
    static final Long TIMEOUT_MS_ENV = parseLongOrNull(System.getenv("OPENROUTER_TIMEOUT_MS"));
    private static final String HTTP_REFERER = System.getenv("OPENROUTER_HTTP_REFERER");
    /** OpenRouter provider sort ("latency", "throughput", "price"); empty = OpenRouter's default routing. */
    static final String PROVIDER_SORT = providerSort(System.getenv("OPENROUTER_PROVIDER_SORT"));
    static String providerSort(String env) {
        if (env == null || env.isBlank()) return "latency";
        return "default".equalsIgnoreCase(env.trim()) ? "" : env.trim().toLowerCase(java.util.Locale.ROOT);
    }
    private static final String HTTP_TITLE = System.getenv("OPENROUTER_HTTP_TITLE");
    /** OPENROUTER_MAX_PRICE as read at class-init; not final so a test can construct a bridge under a value. */
    static String maxPriceEnv = System.getenv("OPENROUTER_MAX_PRICE");
    /** OPENROUTER_QUANTIZATIONS as read at class-init; not final so a test can construct a bridge under a value. */
    static String quantizationsEnv = System.getenv("OPENROUTER_QUANTIZATIONS");
    /** OpenRouter's precision names (provider routing docs, 2026-10-26). */
    static final java.util.Set<String> QUANTIZATIONS = java.util.Set.of("int4", "int8", "fp4", "mxfp4", "nvfp4",
            "fp6", "fp8", "mxfp8", "fp16", "bf16", "fp32", "unknown");
    /**
     * The {@code "quantizations":[...]} field for {@code model}, or null. OPENROUTER_QUANTIZATIONS holds
     * {"<model>":["fp8","bf16",...]} (eval/puzzle_solve.py --quantizations): OpenRouter then serves the model only
     * from an endpoint at one of those precisions, so an open-weight model plays at its maker's released precision,
     * never on a host that compresses it further (owner, 2026-10-26). Unset, or a model it does not name: no filter.
     * Unreadable, empty, or a precision OpenRouter does not name: refused, never dropped.
     */
    static String quantizationsField(String env, String model) {
        if (env == null || env.isBlank()) return null;
        try {
            String field = null;   // every entry is checked, as maxPriceField does
            for (Map.Entry<String, com.google.gson.JsonElement> e
                    : com.google.gson.JsonParser.parseString(env).getAsJsonObject().entrySet()) {
                List<String> q = new ArrayList<>();
                for (com.google.gson.JsonElement v : e.getValue().getAsJsonArray()) {
                    String name = v.getAsJsonPrimitive().isString() ? v.getAsString() : "";
                    if (!QUANTIZATIONS.contains(name)) throw new IllegalArgumentException("unknown precision " + v);
                    q.add("\"" + name + "\"");
                }
                if (q.isEmpty()) throw new IllegalArgumentException("empty");
                if (e.getKey().equals(model)) field = "\"quantizations\":[" + String.join(",", q) + "]";
            }
            return field;
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("OPENROUTER_QUANTIZATIONS is not {\"<model>\":[\"fp8\",...]} with "
                    + "precisions from " + new java.util.TreeSet<>(QUANTIZATIONS) + ": " + env, e);
        }
    }

    /**
     * The {@code "max_price":{...}} field for {@code model}, or null. OPENROUTER_MAX_PRICE holds
     * {"<model>":{"prompt":P,"completion":C}} in USD per million tokens (eval/puzzle_solve.py --max-price-at-list
     * writes it from the list prices); OpenRouter then routes only to an endpoint at or under it, so latency
     * routing never lands on a priority tier (GPT-6.1 Sol's is 6x list, eval/pricing/prices.json `max`; owner,
     * 2026-10-25). Unset, or a model it does not name: no ceiling. Unreadable: refused, so a run never goes out
     * believing it is capped.
     */
    static String maxPriceField(String env, String model) {
        if (env == null || env.isBlank()) return null;
        try {
            String field = null;   // every entry is checked, not only this model's: one bad entry is a bad variable
            for (Map.Entry<String, com.google.gson.JsonElement> e
                    : com.google.gson.JsonParser.parseString(env).getAsJsonObject().entrySet()) {
                com.google.gson.JsonObject o = e.getValue().getAsJsonObject();
                java.math.BigDecimal prompt = o.get("prompt").getAsBigDecimal(), completion = o.get("completion").getAsBigDecimal();
                if (prompt.signum() <= 0 || completion.signum() <= 0) throw new IllegalArgumentException("not positive");
                if (e.getKey().equals(model))
                    // Strings: OpenRouter's schema types max_price's fields so (openapi.json, ProviderPreferences).
                    field = "\"max_price\":{\"prompt\":\"" + prompt.toPlainString() + "\",\"completion\":\""
                            + completion.toPlainString() + "\"}";
            }
            return field;
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("OPENROUTER_MAX_PRICE is not {\"<model>\":{\"prompt\":P,\"completion\":C}} "
                    + "with P and C above 0 (USD per million tokens): " + env, e);
        }
    }
    private static Long parseLongOrNull(String v) {
        try { return v == null ? null : Long.parseLong(v.trim()); } catch (Exception e) { Swallow.note("LlmSpikeGui.parseLongOrNull#r1", e); return null; }
    }

    private final String label;
    private final String model;
    private volatile String preamble;
    private final HttpClient client;
    private final ModelCfg cfg;
    private final String baseUrl;
    private final String maxPrice;   // maxPriceField for this bridge's model, or null
    private final String quantizations;   // quantizationsField for this bridge's model, or null
    private int routingRefusals;     // requests refused under maxPrice or quantizations ([ROUTING-FILTER])
    @Override public Integer getRoutingRefusals() { return maxPrice == null && quantizations == null ? null : routingRefusals; }

    /** For a puzzle row (budget()): the HTTP refusals both tiers had under their routing filter, or null when
     *  neither has one (the row then has no such key, as before the filters existed). */
    static Integer routingRefusals(LLMBridge smart, LLMBridge fast) {
        Integer n = null;
        for (LLMBridge b : smart == fast ? new LLMBridge[] {smart} : new LLMBridge[] {smart, fast}) {
            Integer c = b == null ? null : b.getRoutingRefusals();
            if (c != null) n = (n == null ? 0 : n) + c;
        }
        return n;
    }
    private final boolean fastTier; // label is always "<seat>/smart" or "<seat>/fast" — see PlayerControllerLLM ctor
    private final long timeoutMs;
    private long totalMs = 0;
    private int calls = 0;
    private volatile String lastFinishReason;
    private volatile int lastPromptTokens = -1;
    private volatile int lastCompletionTokens = -1;
    private volatile long billedPromptTokens = 0, billedCompletionTokens = 0;
    private volatile int lastCachedTokens = -1, lastCacheWriteTokens = -1;
    private volatile String lastProvider = null;
    // Test-only instrumentation (see lastSendCount()). A bridge belongs to one seat/tier and
    // ask() is never called concurrently on it, so the non-atomic ++ is safe; volatile is only
    // so a test thread reads what the calling thread wrote.
    private volatile int lastSendCount = 0;

    /** The number of the seat's ask this thread is sending (PlayerControllerLLM.askModel sets it once an ask; its
     *  retries keep it), or null outside an ask. */
    static final ThreadLocal<Long> ASK_ID = new ThreadLocal<>();
    private static final java.util.concurrent.atomic.AtomicLong ASK_SEQ = new java.util.concurrent.atomic.AtomicLong();
    /** Starts a new ask on this thread and returns its number. */
    static long newAsk() {
        long id = ASK_SEQ.incrementAndGet();
        ASK_ID.set(id);
        return id;
    }

    /** The X-Harness-Ask header: the ask's number, for a loopback endpoint only (a provider is sent nothing new).
     *  A local environment tells by it a retry of one ask from a new ask with byte-identical messages: a solution
     *  that splices two Glacial Rays onto one spell asks the same target question twice with nothing changed
     *  between, and eval/rl's server answered the second with the first's action (runs of 2026-12-22). */
    static String askHeader(Long askId, String endpoint) {
        return askId == null || !LLMBridgeFactory.isLoopbackEndpoint(endpoint) ? null : Long.toString(askId);
    }

    /** "Bearer <key>" for a real endpoint with a key; null for loopback (never send a key on-box)
     *  or when there is no key. Verifier BLOCKER 2026-09-07: this used to send the key everywhere. */
    static String authorizationHeader(String apiKey, String endpoint) {
        return authorizationHeader(apiKey, endpoint, System.getenv("OPENROUTER_KEY_HOST"));
    }

    /** {@code allowed}: the one other host the key may go to (OPENROUTER_KEY_HOST), or null. */
    static String authorizationHeader(String apiKey, String endpoint, String allowed) {
        if (apiKey == null || apiKey.isEmpty()) return null;
        if (LLMBridgeFactory.isLoopbackEndpoint(endpoint)) return null;
        // The key goes to openrouter.ai, or to the one host OPENROUTER_KEY_HOST names; a base URL pointing anywhere
        // else gets no key (critique V20: it was sent to whatever host the base URL named). An unset base URL is the
        // real API, so the key goes there (LoopbackKeyTest).
        if (endpoint == null || endpoint.isBlank()) return "Bearer " + apiKey;
        String host;
        try { host = java.net.URI.create(endpoint).getHost(); } catch (RuntimeException e) { Swallow.note("LlmSpikeGui.authorizationHeader#r1", e); return null; }
        boolean ok = host != null && (host.equals("openrouter.ai") || host.endsWith(".openrouter.ai")
                || (allowed != null && !allowed.isBlank() && host.equalsIgnoreCase(allowed.trim())));
        return ok ? "Bearer " + apiKey : null;
    }

    @Override public void setPreamble(String preamble) { this.preamble = preamble; }
    OpenRouterBridge(String label, String model, String preamble) {
        this(label, model, preamble, BASE_URL, ModelCfg.forModel(model));
    }

    private OpenRouterBridge(String label, String model, String preamble, String baseUrl, ModelCfg cfg) {
        this(label, model, preamble, baseUrl, timeoutFor(label, cfg));
    }

    /**
     * Test seam. BASE_URL is a {@code static final} read of OPENROUTER_BASE_URL at class-init,
     * so a test can never retarget the production constructor at a local server -- which left
     * the part of this class most worth testing (ONE deadline shared by the original send and
     * the truncation retry) covered by eye only. Package-private on purpose: production code
     * takes the 3-arg constructor above and its env-derived endpoint.
     */
    OpenRouterBridge(String label, String model, String preamble, String baseUrl, long timeoutMs) {
        // A LOCAL endpoint needs no key and must never be sent one (an invariant the reviews check:
        // "loopback endpoints never receive an API key", .claude/skills/pr-review). Demanding a key here
        // made the free local lane unusable for GAMES while it worked for puzzles, which is backwards: games
        // are the only instrument that can measure a memory/context change, and they are the ones that most
        // need to be free to repeat. Any non-loopback endpoint still requires the key.
        // Enforced here, not only at the factory, so no construction path can egress without
        // consent -- including the package-private test constructor above.
        LLMBridgeFactory.requireOpenRouterAccess(baseUrl, System.getenv("OPENROUTER_ALLOW_EGRESS"), API_KEY, label);
        this.label = label;
        this.model = model;
        this.preamble = preamble;
        this.baseUrl = baseUrl;
        this.fastTier = label != null && label.endsWith("/fast");
        this.cfg = ModelCfg.forModel(model);
        String effortRefused = fastTier ? null : effortRefusal(model, cfg.reasoningEffort);
        if (effortRefused != null) throw new IllegalArgumentException(effortRefused);
        this.maxPrice = maxPriceField(maxPriceEnv, model);
        this.quantizations = quantizationsField(quantizationsEnv, model);
        this.timeoutMs = timeoutMs;
        this.client = HttpClient.newBuilder()
                // A connection that has not opened in 10 s will not (critique V9: the connect timeout was the 300 s
                // call deadline).
                .connectTimeout(Duration.ofMillis(Math.min(timeoutMs, 10_000L)))
                .build();
    }

    /** Per-tier deadline, or the flat OPENROUTER_TIMEOUT_MS override when an operator pins one. */
    private static long timeoutFor(String label, ModelCfg cfg) {
        boolean fast = label != null && label.endsWith("/fast");
        long base = fast ? cfg.fastTimeoutMs : cfg.timeoutMs;
        return TIMEOUT_MS_ENV != null ? TIMEOUT_MS_ENV : base;
    }

    /** HTTP round-trips the last ask() spent. A truncation retry makes it 2. Tests read this. */
    int lastSendCount() { return lastSendCount; }

    @Override public String ask(String prompt) {
        return askMessages("{\"role\":\"user\",\"content\":\"" + jsonEscape(prompt) + "\"}");
    }

    /** A plain-text ask over a whole message list (comma-separated objects after the system
     *  preamble): the turn's conversation ({@link ChatSessionBridge}). */
    @Override public String askMessages(String messages) {
        OrResult r = complete(messages, null, false);
        return r == null ? null : r.content;
    }

    /** False once the provider has refused a request BECAUSE it carried tools (see send()). */
    @Override public boolean supportsNativeTools() { return !nativeRefused; }
    private volatile boolean nativeRefused = false;
    /** The last complete() failed in transport (LLMBridge.lastFailureWasTransport); set by send() and the IO catch. */
    private volatile boolean transportFailure = false;
    @Override public boolean lastFailureWasTransport() { return transportFailure; }
    /** The last send's non-200 status (0 when it had none), and the wait its Retry-After named (-1 when none). */
    private volatile int lastStatus = 0;
    private volatile long lastRetryAfterMs = -1;
    @Override public boolean lastFailureIsFinal() { return transportFailure && (lastStatus == 401 || lastStatus == 402); }
    @Override public int lastFailureStatus() { return lastStatus; }

    /** Retry-After in seconds, as milliseconds; -1 for none or an HTTP date (not read). */
    static long retryAfterMs(String header) {
        if (header == null) return -1;
        try {
            long s = Long.parseLong(header.trim());
            return s < 0 ? -1 : s * 1000;
        } catch (NumberFormatException e) {
            Swallow.note("LlmSpikeGui.retryAfterMs#r1 (expected)", e);
            return -1;
        }
    }

    /** A 4xx whose body talks about tools / functions is the provider saying this model or route
     *  has no function calling -- not a transient failure. Package-private for NativeToolsTest. */
    static boolean refusesTools(int status, String body) {
        if (status < 400 || status >= 500 || status == 401 || status == 403 || status == 408 || status == 429) return false;
        // Only the wordings that mean "no function calling here". A 400 that merely mentions tools
        // (a context-length breakdown, a malformed tool message) must not end native calling.
        String b = body == null ? "" : body.toLowerCase(java.util.Locale.ROOT);
        return (b.contains("support") && (b.contains("tool") || b.contains("function calling")))
                && (b.contains("no endpoints") || b.contains("not support") || b.contains("unsupported")
                    || b.contains("n't support"));
    }

    @Override public NativeTools.Turn chat(String messagesJson, String toolsJson, boolean allowCalls) {
        if (nativeRefused) { transportFailure = false; return null; } // refused once: do not send it again
        String m = messagesJson.trim();
        // The caller hands a JSON array; send() splices its elements after the system preamble.
        OrResult r = complete(m.substring(1, m.length() - 1), toolsJson, allowCalls);
        return r == null ? null : r.turn;
    }

    /** One ask: a completion plus the truncation retry, under ONE deadline. `messages` is the
     *  comma-separated message objects after the system preamble. `toolsJson == null` is the
     *  plain-text call every pre-native run made, byte for byte. */
    private OrResult complete(String messages, String toolsJson, boolean allowCalls) {
        long t0 = System.currentTimeMillis();
        // ONE deadline for the whole call, retry included. run_batch.py's post-cap grace
        // budgets for ModelCfg.maxConfiguredTimeoutMs() as "the longest a single decision can
        // take", and model_cfg_sha now records the value each run used; letting the truncation
        // retry below start a fresh budget would quietly make the real figure 2x both. The
        // Claude lane already works this way (one deadline, destroyForcibly on expiry) -- the
        // two lanes now mean the same thing by the same word.
        final long deadline = t0 + timeoutMs;
        lastSendCount = 0;
        transportFailure = false;
        lastContextLimit = null;
        contextLimitFailure = false;
        try {
            int maxTokens = fastTier ? cfg.fastMaxTokens : cfg.maxTokens;
            // reasoning_effort/temperature are smart-tier-only hints — the fast tier's contract is
            // "terse, no extended reasoning" (see framing()), so never ask a model to reason harder there
            // (a model that cannot stop reasoning is held at its lowest effort, MANDATORY_REASONING_FLOOR).
            String reasoningEffort = fastTier ? cfg.fastReasoningEffort : cfg.reasoningEffort;
            Double temperature = cfg.temperature;

            OrResult r = send(messages, toolsJson, allowCalls, maxTokens, reasoningEffort, temperature, deadline);
            // A rate limit that names when to ask again is asked again then, when that fits in this call's own
            // deadline (audit B9: the seat's retries landed inside the same window and lost the decision).
            for (int waits = 0; r == null && lastStatus == 429 && lastRetryAfterMs >= 0 && waits < 3 && !askStopped()
                    && System.currentTimeMillis() + lastRetryAfterMs < deadline; waits++) {
                System.out.println("[OPENROUTER " + label + "] HTTP 429: waiting the " + lastRetryAfterMs
                        + " ms its Retry-After names, within the call's deadline, then sending again");
                Thread.sleep(lastRetryAfterMs);
                r = send(messages, toolsJson, allowCalls, maxTokens, reasoningEffort, temperature, deadline);
            }
            if (r == null && contextRefusalBody != null) {
                // Step (a): the request asked for more completion room than the window leaves. Sent once more
                // with max_tokens cut to the room left; the prompt, the reasoning and everything the seat reads
                // are unchanged. A prompt past the window itself is not sent again.
                int room = roomLeft(contextRefusalBody);
                boolean reducedSent = false;
                if (room > 0 && room < maxTokens && !askStopped()) {
                    System.out.println("[OPENROUTER " + label + "] [CONTEXT-LIMIT->RETRY] max_tokens " + maxTokens
                            + " -> " + room + ", the room the window leaves");
                    lastContextLimit = ",\"context_limit\":\"max-tokens-reduced\",\"max_tokens_sent\":" + room;
                    maxTokens = room;
                    int sentBefore = lastSendCount;
                    r = send(messages, toolsJson, allowCalls, maxTokens, reasoningEffort, temperature, deadline);
                    reducedSent = lastSendCount > sentBefore;
                }
                if (r == null && contextRefusalBody != null) {
                    // Still a context-limit loss when the deadline ran out before the reduced send: the cause
                    // is the first refusal, and the identical request is never sent again.
                    contextLimitFailure = true;
                    lastContextLimit = ",\"context_limit\":\""
                            + contextLimitLoss(lastContextLimit != null, reducedSent, room) + "\"";
                    return null;
                }
            }
            if (r == null) return null; // transport/HTTP-status failure, already logged by send()
            bill(r);
            r = r.withContent(collapseDegenerateRepetition(r.content)); // F2 residual (usage carried through)

            // TRUNCATION RECOVERY (Infra-3): MUST run BEFORE isNonAnswer() below -- ordering bug
            // (HARNESS-ANALYSIS.md F2; see the class javadoc above for the full 2026-07-21
            // investigation). A fully-empty `content` whose token budget was entirely consumed by
            // hidden reasoning is indistinguishable from a genuine non-answer, so when isNonAnswer()
            // ran first it always won the race and this retry was dead code for exactly the case it
            // exists to handle (0 [TRUNCATED->RETRY] firings across 18 finish_reason=length events
            // in the gpt-5/deepseek sweep). Retry ONCE at double the budget for ANY length-truncated
            // reply that hasn't already produced a recognizable decision tag -- empty or partial --
            // BEFORE ever asking "is this a non-answer". Only once finish_reason isn't "length" (or
            // the tag already made it out) do we fall through to the non-answer/bridge-down check.
            // On a tool ask text is never the answer, so a decision tag in the prose does not mean the answer
            // made it out (audit B5: "my choice is 2 lands" skipped the retry and cost the decision a nudge).
            // Not after a reduced send (lastContextLimit set above): twice the room is past what the window leaves,
            // so that retry is certain to be refused; the reply is kept, or lost to the context limit below.
            boolean reduced = lastContextLimit != null;
            if (!reduced && "length".equals(r.finishReason) && !r.hasCalls() && !askStopped()
                    && (toolsJson != null || !looksLikeDecisionTag(r.content))) {
                // The retry keeps the model's thinking as it was and doubles the room for the answer (critique V2: a
                // reasoner was retried with reasoning OFF, so the hardest decisions were decided without thinking,
                // unstamped). A change of thinking mid-game is a condition the score cannot see; more room is not.
                int retryTokens = Math.min(maxTokens * 2, 64000);
                String retryEffort = reasoningEffort;
                System.out.println("[OPENROUTER " + label + "] [TRUNCATED->RETRY] finish_reason=length @ max_tokens="
                        + maxTokens + " -> retrying at " + retryTokens + ", the same reasoning");
                OrResult retry;
                try {
                    retry = send(messages, toolsJson, allowCalls, retryTokens, retryEffort, temperature, deadline);
                } catch (Exception e) {
                    // The retry's own failure, even a reset connection, leaves the first answer as the one kept.
                    System.out.println("[OPENROUTER " + label + "] [TRUNCATED->RETRY] the retry failed: " + e);
                    retry = null;
                }
                if (retry != null) bill(retry);
                // Only adopt the retry if it's not itself a non-answer: a truncated-but-substantive
                // original reply is a better final result than a garbled/empty retry, and either way
                // the isNonAnswer() check right below still gets the final say.
                if (retry != null && (retry.hasCalls() || !isNonAnswer(retry.content)))
                    r = retry.withContent(collapseDegenerateRepetition(retry.content));
                else transportFailure = false; // the answer kept is the first, which the provider sent
            }
            // A turn that is only tool calls has no text and is not a non-answer.
            if (!r.hasCalls() && isNonAnswer(r.content)) {
                if (reduced) {
                    // The room the window leaves did not hold an answer: a context-limit loss, never resent.
                    contextLimitFailure = true;
                    lastContextLimit = ",\"context_limit\":\"no-answer-after-max-tokens-reduced\",\"max_tokens_sent\":"
                            + maxTokens;
                }
                System.out.println("[OPENROUTER " + label + "] non-answer -> treating as "
                        + (reduced ? "a context-limit loss" : "bridge-down"));
                lastFinishReason = r.finishReason;
                lastPromptTokens = r.promptTokens; lastCompletionTokens = r.completionTokens;
                lastCachedTokens = r.cachedTokens; lastCacheWriteTokens = r.cacheWriteTokens;
                return null;
            }
            lastFinishReason = r.finishReason;
            lastPromptTokens = r.promptTokens; lastCompletionTokens = r.completionTokens;
                lastCachedTokens = r.cachedTokens; lastCacheWriteTokens = r.cacheWriteTokens;
            long dur = System.currentTimeMillis() - t0;
            totalMs += dur; calls++;
            System.out.println("[OPENROUTER " + label + "] replied in " + dur + " ms"
                    + (r.hasCalls() ? " with " + r.turn.calls.size() + " tool call(s)" : ""));
            return r;
        } catch (Exception e) {
            System.out.println("[OPENROUTER " + label + "] error: " + e);
            transportFailure = HttpDeadline.transportError(e);
            return null;
        }
    }

    /** One HTTP round-trip. Returns null (transport/HTTP failure already logged) or a result
     *  carrying both the completion text and its finish_reason. */
    private OrResult send(String messages, String toolsJson, boolean allowCalls, int maxTokens,
                          String reasoningEffort, Double temperature, long deadline) throws Exception {
        long remaining = deadline - System.currentTimeMillis();
        if (remaining <= 0) {
            System.out.println("[OPENROUTER " + label + "] budget exhausted before send ("
                    + timeoutMs + " ms deadline already spent)");
            return null;
        }
        lastSendCount++;
        lastStatus = 0;
        lastRetryAfterMs = -1;
        contextRefusalBody = null;
        StringBuilder body = new StringBuilder();
        body.append("{\"model\":\"").append(jsonEscape(model)).append("\",");
        body.append("\"messages\":[");
        if (preamble != null && !preamble.isEmpty()) {
            body.append("{\"role\":\"system\",\"content\":\"").append(jsonEscape(preamble)).append("\"},");
        }
        body.append(messages);
        body.append("],\"max_tokens\":").append(maxTokens);
        // Route by latency, not price (OpenRouter's default weighs price): the same model on every
        // endpoint, but Luna calls stalled for 5 minutes with ordinary-sized answers (runs/luna-v8/g3,
        // runs/luna-v9). OPENROUTER_PROVIDER_SORT=default sends no preference.
        // A tool request also routes only to endpoints that honour every parameter sent: without it
        // OpenRouter may pick one that ignores tool_choice "none" (the seat-tools-v5 defect, a call made
        // on a round that offered none). An endpoint that refuses is the existing 404 downgrade path.
        // ONE "provider" object: a body with the key twice is read last-wins by some parsers, which
        // drops the latency sort on every tool request (provider audit, 2026-10-24).
        List<String> provider = new ArrayList<>();
        if (!PROVIDER_SORT.isEmpty()) provider.add("\"sort\":\"" + jsonEscape(PROVIDER_SORT) + "\"");
        if (toolsJson != null) provider.add("\"require_parameters\":true");
        if (maxPrice != null) provider.add(maxPrice);
        if (quantizations != null) provider.add(quantizations);
        if (!provider.isEmpty()) body.append(",\"provider\":{").append(String.join(",", provider)).append("}");
        // Every ask resends the same preamble, tools and chat history, and nothing marked it
        // cacheable, so Anthropic models billed all of it at the full input rate (a Haiku 5.5 game
        // averaged 10K prompt tokens a call). Top-level cache_control is automatic caching: the
        // breakpoint follows the end of the conversation. DeepSeek and OpenAI cache on their own.
        if (cachesPrompt(model)) body.append(",\"cache_control\":{\"type\":\"ephemeral\"}");
        if ("none".equals(reasoningEffort))
            reasoningEffort = reasoningFloor(model);   // "" sends no reasoning field
        if ("none".equals(reasoningEffort))
            // Measured 2026-10-13: a mechanical answer costs ~848 completion tokens of which ~800 are
            // hidden reasoning, and "low"/"minimal" do not reduce that -- only disabling does (65
            // tokens, 1.3s). "none" is OUR sentinel for that, kept distinct from effort values.
            body.append(",\"reasoning\":{\"enabled\":false}");
        else if (reasoningEffort != null && !reasoningEffort.isEmpty())
            body.append(",\"reasoning\":{\"effort\":\"").append(jsonEscape(reasoningEffort)).append("\"}");
        if (temperature != null)
            body.append(",\"temperature\":").append(temperature);
        if (toolsJson != null)
            body.append(",\"tools\":").append(toolsJson)
                // An answer ask (it offers `answer`) is forced where that keeps the model's reasoning
                // (AnswerTool.toolChoiceFor): then a call is the only way to reply.
                .append(",\"tool_choice\":\"").append(!allowCalls ? "none"
                        : toolsJson.contains("\"name\":\"" + AnswerTool.NAME + "\"") ? AnswerTool.toolChoiceFor(model) : "auto").append("\"");
        body.append("}");

        HttpRequest.Builder rb = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/chat/completions"))
                .header("Content-Type", "application/json");
        // Send the key only to a real endpoint. A loopback run legitimately has none (see the
        // constructor) and MUST NOT receive one even when the operator's shell happens to carry
        // OPENROUTER_API_KEY (secrets.env is auto-loaded by the eval drivers): a local stub is
        // cleartext HTTP, and the acceptance suite's fake server refuses any Authorization header.
        // The decision is a pure function so LoopbackKeyTest can exercise it with a fake key.
        String auth = authorizationHeader(API_KEY, baseUrl);
        if (auth != null) rb.header("Authorization", auth);
        String askId = askHeader(ASK_ID.get(), baseUrl);
        if (askId != null) rb.header("X-Harness-Ask", askId);
        if (HTTP_REFERER != null && !HTTP_REFERER.isEmpty()) rb.header("HTTP-Referer", HTTP_REFERER);
        if (HTTP_TITLE != null && !HTTP_TITLE.isEmpty()) rb.header("X-Title", HTTP_TITLE);

        String sentBody = body.toString();
        HttpRequest req = rb.POST(HttpRequest.BodyPublishers.ofString(sentBody, StandardCharsets.UTF_8))
                .timeout(HttpDeadline.requestTimeout(remaining))
                .build();
        // HttpRequest.timeout() above bounds only the wait for the response HEADERS; the body
        // read is unbounded, and OpenRouter dribbles keepalives for the whole generation. See
        // HttpDeadline for the measurement and the consequence.
        // Every round-trip, used or not (a truncated first completion, a refusal), exactly as it crossed.
        HttpResponse<String> resp = Transcript.send("openrouter", label, client, req, sentBody, remaining);
        if (resp == null) {
            String why = HttpDeadline.LAST_STOP.get();
            // A connection that sent no headers, or went silent, gave no reply; the wall-clock deadline is the
            // model's time spent (a reasoner that never answered).
            transportFailure = HttpDeadline.gaveNoReply(why);
            if (transportFailure)
                System.out.println("[OPENROUTER " + label + "] stalled connection (" + why + " for " + HttpDeadline.IDLE_MS
                        + " ms) -> retrying instead of waiting out the " + timeoutMs + " ms deadline");
            else
                System.out.println("[OPENROUTER " + label + "] wall-clock timeout after " + remaining
                        + " ms (deadline " + timeoutMs + " ms)");
            return null;
        }
        if (resp.statusCode() != 200) {
            System.out.println("[OPENROUTER " + label + "] HTTP " + resp.statusCode() + ": " + oneLine(resp.body()));
            int st = resp.statusCode();
            lastStatus = st;
            if (st == 429) lastRetryAfterMs = retryAfterMs(resp.headers().firstValue("Retry-After").orElse(null));
            String lower = resp.body() == null ? "" : resp.body().toLowerCase(java.util.Locale.ROOT);
            // The filter's own fields, not the word "provider": OpenRouter relays every upstream's 400 as
            // "Provider returned error", and that request error is the model's (pr-review of #327).
            boolean filterShape = st == 400 && !lower.contains("provider returned error")
                    && (lower.contains("max_price") || lower.contains("quantization")
                        || lower.contains("provider preferences") || lower.contains("routing requirements"));
            if ((maxPrice != null || quantizations != null) && (st == 404 || st >= 500 || filterShape)) {
                // Under a routing filter a 404 can mean no endpoint the filter allows, not no function calling,
                // and a 5xx the allowed endpoints down with the others it would fail over to ruled out (a filter
                // can leave one: five frontier models had one endpoint at list, 2026-10-25). OpenRouter's reply to
                // such an exclusion is not recorded, so both count: native tools stay, the log names the filter,
                // and the row counts it, so puzzle_score.py refuses to score decisions the model never made (an
                // over-count costs a replay). A 400 naming the filter's fields is its own shape refused; any other
                // 400 (a relayed upstream one included) is about the request, a 429 a rate limit: scored as without.
                routingRefusals++;
                System.out.println("[OPENROUTER " + label + "] [ROUTING-FILTER] HTTP " + st + " under "
                        + (maxPrice == null ? "" : maxPrice + " ") + (quantizations == null ? "" : quantizations)
                        + ": no endpoint the filter allows took the request; native tools kept");
                return null;
            }
            // A refusal of function calling is an answer (native tools end, native_tools_downgraded says so);
            // any other status is the transport failing: 402 credits, 401, 429, 5xx.
            boolean toolRefusal = toolsJson != null && refusesTools(resp.statusCode(), resp.body());
            // A refusal for the model's context length is its own cause (defect D2): asking the same again hits the
            // same wall, so it is not the transport failing; complete() decides whether a smaller request can fit.
            // After the tools check: a 400 that names tools downgrades even when it also names the context length.
            if (!toolRefusal && contextLimitRefusal(st, resp.body())) {
                contextRefusalBody = resp.body();
                System.out.println("[OPENROUTER " + label + "] [CONTEXT-LIMIT] HTTP " + st
                        + ": the request does not fit the model's context window");
                return null;
            }
            transportFailure = !toolRefusal;
            if (toolRefusal) {
                // Retrying the same request cannot work. Stop offering tools on this bridge so the
                // seat keeps its lookups through the text grammar, and say so on the game line.
                nativeRefused = true;
                NativeTools.DOWNGRADED.add(label);
                System.out.println("[OPENROUTER " + label + "] [NATIVE-TOOLS->TEXT] the provider refused function "
                        + "calling for " + model + "; this seat/tier uses the text tool grammar from here on");
            }
            return null;
        }
        String served = extractServedModel(resp.body());
        if (served != null) LlmSpikeGui.noteServed(label, served);
        lastProvider = extractServedProvider(resp.body());

        String content = extractJsonString(resp.body(), "\"content\":\"");
        String finishReason = extractJsonString(resp.body(), "\"finish_reason\":\"");
        // OpenAI-compatible usage object: {"usage":{"prompt_tokens":N,"completion_tokens":M,...}}.
        // -1 when the field is absent. Additive persistence for Stage-0 token-cost calibration.
        int promptTokens = extractJsonInt(resp.body(), "\"prompt_tokens\":");
        int completionTokens = extractJsonInt(resp.body(), "\"completion_tokens\":");
        int cachedTokens = extractJsonInt(resp.body(), "\"cached_tokens\":");
        int cacheWriteTokens = extractJsonInt(resp.body(), "\"cache_write_tokens\":");
        if (toolsJson != null) {
            // A native turn is structured (tool calls, a null content): parse it, do not scan it.
            NativeTools.Turn turn = NativeTools.parseTurn(resp.body());
            if (turn == null) {
                System.out.println("[OPENROUTER " + label + "] unparseable native turn: " + oneLine(resp.body()));
                return null;
            }
            return new OrResult(turn.content, finishReason, promptTokens, completionTokens, turn)
                    .withCache(cachedTokens, cacheWriteTokens);
        }
        return new OrResult(content, finishReason, promptTokens, completionTokens, null)
                .withCache(cachedTokens, cacheWriteTokens);
    }

    /** The body of a context-length refusal from the last send, else null. */
    private volatile String contextRefusalBody = null;
    private volatile boolean contextLimitFailure = false;
    private volatile String lastContextLimit = null;
    @Override public boolean lastFailureWasContextLimit() { return contextLimitFailure; }
    @Override public String getLastContextLimit() { return lastContextLimit; }

    /** The wordings of a context-length refusal, lower case: OpenAI's and OpenRouter's relay of it (the
     *  `context_length_exceeded` code), Anthropic's ("prompt is too long"), and the others providers relay. */
    private static final String[] CONTEXT_REFUSAL_WORDS = {"context_length_exceeded", "maximum context length",
            "context length", "context window", "prompt is too long", "exceed context limit",
            "exceeds the maximum number of tokens", "exceeded model token limit"};

    /** An HTTP 400 or 413 that names the model's context length or window in one of CONTEXT_REFUSAL_WORDS (a 413 or
     *  422 that names none is not one). Checked after refusesTools, so a 400 naming tools still downgrades.
     *  Package-private for ContextLimitTest. */
    static boolean contextLimitRefusal(int status, String body) {
        if ((status != 400 && status != 413) || body == null) return false;
        String b = body.toLowerCase(java.util.Locale.ROOT);
        for (String w : CONTEXT_REFUSAL_WORDS) if (b.contains(w)) return true;
        return false;
    }

    /** Tokens kept free below the room a refusal states: its counts are the provider's tokenizer, and the resend
     *  carries the same prompt, so a resend cut to the exact room can be refused again by a rounding. */
    static final int CONTEXT_SAFETY_MARGIN = 512;
    /** Below this, no answer fits (a tool call alone is about a hundred tokens): the prompt alone does not fit. */
    static final int CONTEXT_MIN_ROOM = 256;
    private static final java.util.regex.Pattern WINDOW =
            java.util.regex.Pattern.compile("(?i)context length is (\\d+)");
    /** The prompt's size in each wording on record, one pattern each; a second group is the output asked for,
     *  subtracted from the first. (1) docs/harness/PUZZLE-COMPARISON.md:94: "your prompt contains at least N";
     *  (2) OpenAI's own: "you requested T tokens (N in the messages, M in the completion)", with
     *  ", F in the functions" after N on a request with tools, added to N; (3) OpenRouter's
     *  relay: "you requested about T tokens (N of text input, M in the output)". */
    private static final java.util.regex.Pattern[] PROMPT_SIZE = {
            java.util.regex.Pattern.compile("(?i)prompt contains at least (\\d+)"),
            java.util.regex.Pattern.compile("(?i)\\((\\d+) in the messages(?:, (?<fn>\\d+) in the functions)?"),
            java.util.regex.Pattern.compile("(?i)requested about (\\d+) tokens.*?(?<out>\\d+) in the output")};

    /** The row value of a context refusal the seat lost: why no answer came after the first refusal. A reduced
     *  send cut off by the call's deadline never went out, so it is not a second refusal. */
    static String contextLimitLoss(boolean reducedTried, boolean reducedSent, int room) {
        if (reducedTried) return reducedSent ? "refused-after-max-tokens-reduced" : "deadline-before-max-tokens-reduced";
        return room == 0 ? "prompt-exceeds-window" : room < 0 ? "window-not-stated" : "refused-within-room";
    }

    /** The named group's number, 0 when the pattern has no such group or it did not match. */
    private static long named(java.util.regex.Matcher m, String name) {
        if (!m.pattern().pattern().contains("(?<" + name + ">")) return 0;
        String g = m.group(name);
        return g == null ? 0 : Long.parseLong(g);
    }

    /** The completion tokens the window leaves beside the prompt, read from the refusal's own numbers, less
     *  CONTEXT_SAFETY_MARGIN; 0 when that is under CONTEXT_MIN_ROOM (the prompt alone does not fit), -1 when the
     *  refusal does not state the window and the prompt in a wording of PROMPT_SIZE. */
    static int roomLeft(String body) {
        if (body == null) return -1;
        java.util.regex.Matcher w = WINDOW.matcher(body);
        if (!w.find()) return -1;
        try {
            long window = Long.parseLong(w.group(1));
            for (java.util.regex.Pattern p : PROMPT_SIZE) {
                java.util.regex.Matcher m = p.matcher(body);
                if (!m.find()) continue;
                long prompt = Long.parseLong(m.group(1)) + named(m, "fn") - named(m, "out");
                long room = window - prompt - CONTEXT_SAFETY_MARGIN;
                return room < CONTEXT_MIN_ROOM ? 0 : (int) Math.min(Integer.MAX_VALUE, room);
            }
            return -1;
        } catch (NumberFormatException e) { return -1; }
    }

    /** PROMPT_CACHE=0 turns it off, to reproduce a run made before caching. */
    static final boolean PROMPT_CACHE = !"0".equals(System.getenv("PROMPT_CACHE"));
    /** Anthropic models cache only a prefix marked with cache_control; others cache on their own. */
    static boolean cachesPrompt(String model) {
        return PROMPT_CACHE && model != null && model.startsWith("anthropic/");
    }

    /** Models whose reasoning cannot be turned off (reasoning.mandatory=true, OpenRouter /api/v1/models, read
     *  2026-10-24), mapped to the lowest effort each lists; "" for one that lists none (send no field). A
     *  reasoning:{enabled:false} is refused by these, so the truncation retry and the fast tier ask for this. */
    static final Map<String, String> MANDATORY_REASONING_FLOOR = Map.ofEntries(
            Map.entry("x-ai/grok-4.7", "low"), Map.entry("x-ai/grok-4.6", "low"),
            Map.entry("x-ai/grok-build-0.1", ""),
            Map.entry("anthropic/claude-sonnet-5.5", "low"), Map.entry("anthropic/claude-opus-5.5", "low"),
            Map.entry("openai/gpt-6.1-sol-pro", "low"), Map.entry("openai/gpt-6.1-sol", "low"),
            Map.entry("google/gemini-4-argon", "low"), Map.entry("google/gemini-3.8-flash", "low"),
            Map.entry("meta/muse-wonder", "minimal"), Map.entry("meta/muse-spark-1.3", "minimal"),
            Map.entry("z-ai/glm-5.3-prime", "low"), Map.entry("z-ai/glm-5.3", "low"));

    /** The reasoning efforts OpenRouter's request schema names, and "none" (our sentinel: reasoning off). */
    static final java.util.Set<String> EFFORTS = java.util.Set.of("none", "minimal", "low", "medium", "high", "xhigh", "max");
    /** Models whose endpoints list only some efforts. The game model's entry in OpenRouter's /api/v1/models, read
     *  on 2026-12-19: `reasoning.supported_efforts` max, xhigh, high, medium, low, none (no "minimal"), default
     *  effort medium, reasoning on by default and not mandatory. ModelCfg's table comment of 2026-10-15 ("max/high/
     *  low") describes an older listing; this table refused the valid "medium" and "xhigh" until then. Mirrored by
     *  eval/run_batch.py MODEL_EFFORTS, which refuses the same values before a batch starts (test_run_batch). */
    static final Map<String, java.util.Set<String>> MODEL_EFFORTS = Map.of(
            "openai/gpt-6-luna", java.util.Set.of("none", "low", "medium", "high", "xhigh", "max"));

    /** Why {@code effort} cannot be sent to {@code model}, or null when it can (null effort: none is sent). Checked
     *  when the smart bridge is made, so a value the endpoint would refuse stops the run before its first call. */
    static String effortRefusal(String model, String effort) {
        if (effort == null) return null;
        java.util.Set<String> ok = model == null ? null : MODEL_EFFORTS.get(model.toLowerCase(java.util.Locale.ROOT));
        if (!EFFORTS.contains(effort) || (ok != null && !ok.contains(effort)))
            return "SMART_REASONING_EFFORT=" + effort + " is not an effort " + model + " accepts (it takes "
                    + new java.util.TreeSet<>(ok != null ? ok : EFFORTS) + "; unset sends none, the provider's default)";
        return null;
    }

    /** What "none" becomes for {@code model}: "none" itself, or a mandatory reasoner's floor. */
    static String reasoningFloor(String model) {
        return model == null ? "none"
                : MANDATORY_REASONING_FLOOR.getOrDefault(model.toLowerCase(java.util.Locale.ROOT), "none");
    }

    private static final class OrResult {
        final String content, finishReason;
        final int promptTokens, completionTokens;
        final NativeTools.Turn turn; // null on the plain-text path
        int cachedTokens = -1, cacheWriteTokens = -1;
        OrResult(String content, String finishReason, int promptTokens, int completionTokens, NativeTools.Turn turn) {
            this.content = content; this.finishReason = finishReason;
            this.promptTokens = promptTokens; this.completionTokens = completionTokens;
            this.turn = turn;
        }
        boolean hasCalls() { return turn != null && !turn.calls.isEmpty(); }
        OrResult withCache(int cached, int written) { cachedTokens = cached; cacheWriteTokens = written; return this; }
        OrResult withContent(String c) {
            return new OrResult(c, finishReason, promptTokens, completionTokens,
                    turn == null ? null : new NativeTools.Turn(c, turn.messageJson, turn.calls))
                    .withCache(cachedTokens, cacheWriteTokens);
        }
    }

    /** The endpoint every openrouter: spec in this JVM talked to. Provenance only — a run against
     *  a local mlx server and a run against openrouter.ai are different experiments even when the
     *  model spec string is identical. */
    static String baseUrl() { return BASE_URL; }

    @Override public String getLabel() { return label; }
    @Override public String getModel() { return model; }
    @Override public long getTotalMs() { return totalMs; }
    @Override public int getCalls() { return calls; }
    @Override public String getLastFinishReason() { return lastFinishReason; }
    @Override public int getLastPromptTokens() { return lastPromptTokens; }
    @Override public int getLastCompletionTokens() { return lastCompletionTokens; }
    @Override public long getBilledPromptTokens() { return billedPromptTokens; }
    @Override public long getBilledCompletionTokens() { return billedCompletionTokens; }
    /** One send that came back, billed whether or not its reply is used (pr-review of #282). */
    private void bill(OrResult r) {
        billedPromptTokens += Math.max(0, r.promptTokens);
        billedCompletionTokens += Math.max(0, r.completionTokens);
    }
    @Override public int getLastCachedTokens() { return lastCachedTokens; }
    @Override public String getLastProvider() { return lastProvider; }
    @Override public int getLastCacheWriteTokens() { return lastCacheWriteTokens; }
}
