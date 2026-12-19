package forge.spike;

/** Backend-agnostic LLM bridge. The controller sends a full snapshot on every ask,
 *  so implementations may be stateless (API) or persistent (CLI) — correctness does
 *  not depend on the bridge remembering prior turns. */
interface LLMBridge {
    /** Send a prompt, return the model's text reply, or null on failure/non-answer. */
    String ask(String prompt);
    String getLabel();
    String getModel();
    long getTotalMs();
    int getCalls();
    // No close(): there is no game-end teardown site — both launchers rely on JVM exit
    // to reap CLI subprocesses (see the System.exit comment in LlmSpikeHeadless.main).
    /** One-shot reset for stateful bridges (CLI); stateless backends (API) can no-op. */
    default void restart() { }
    /** Replaces the system preamble (the seat's framing) before the bridge's first game decision: games 2 and 3 of a
     *  match, whose framing names the deck sideboarded for that game and the match so far (PlayerControllerLLM.reframe).
     *  A bridge that sends no preamble ignores it. Implemented: OpenRouterBridge, DecisionsBridge, ClaudeCliBridge;
     *  forwarded by the wrappers ChatSessionBridge and HybridBridge; ignored (no preamble sent): Replay, Script, Greedy. */
    default void setPreamble(String preamble) { }
    /** The tail of a bridge's no-answer log line: what askModel does with a null (its retry, then the caller's fixed
     *  legal option). One place, so the bridges' lines cannot drift from the retry. */
    String NO_ANSWER = "no answer; the seat re-asks while it has attempts left, then takes its fixed legal option";
    /** True when this backend can take native function definitions (see {@link NativeTools}). */
    default boolean supportsNativeTools() { return false; }
    /** One assistant turn over a whole message list (a JSON array, system preamble excluded), with
     *  `toolsJson` offered. `allowCalls=false` still declares the tools (the list already holds tool
     *  calls) but forbids another call. Null on failure/non-answer, like {@link #ask}. */
    default NativeTools.Turn chat(String messagesJson, String toolsJson, boolean allowCalls) { return null; }
    /** {@link #chat} for an ask that offers `answer`, with that decision's typed legal values. A backend that answers
     *  from them instead of from a conversation ({@link DecisionsBridge}) overrides this; every other bridge ignores
     *  {@code spec}, so what it is sent is unchanged. */
    default NativeTools.Turn chat(String messagesJson, String toolsJson, boolean allowCalls, AnswerTool.Spec spec) {
        return chat(messagesJson, toolsJson, allowCalls);
    }
    /** The provider's own cost of the most recent call in USD (the Decisions API reports `usage.cost`), or -1 when it
     *  reports none. Written on the context_call row as `cost_usd`. */
    default double getLastCostUsd() { return -1; }
    /** HTTP refusals so far under a routing filter (OPENROUTER_MAX_PRICE, OPENROUTER_QUANTIZATIONS), or null when this
     *  bridge has neither. */
    default Integer getRoutingRefusals() { return null; }
    /** Whether the most recent ask that returned no reply failed in TRANSPORT: an HTTP status other than a tool or
     *  routing refusal (402 credits, 401, 429, 5xx), an IO error, or a connection that sent no reply. False when the
     *  provider answered and the answer was empty or unreadable, the deadline ran out while the model reasoned, or a
     *  routing filter refused it: those are the model's decisions lost, and stay scored (issue #369). */
    default boolean lastFailureWasTransport() { return false; }
    /** True when the last failure cannot pass by asking again: a refused key (401) or no credits (402). */
    default boolean lastFailureIsFinal() { return false; }
    /** The HTTP status of the last failure, or 0. */
    default int lastFailureStatus() { return 0; }
    /** The OpenAI-compatible `finish_reason` ("stop", "length", ...) of the most recently completed
     *  ask(), or null when the backend doesn't report one (Claude CLI) or nothing has completed yet.
     *  A plain last-value field is sufficient — the controller's ask() path is single-threaded per
     *  seat — and gives the eval-record layer a way to distinguish a clean stop from a token-budget
     *  truncation without re-deriving it from raw_reply. */
    default String getLastFinishReason() { return null; }
    /** Prompt (input) token count reported by the backend's response `usage` object for the most
     *  recently completed ask(), or -1 when the backend reports no usage or nothing has
     *  completed yet. Persisted per-decision in the eval JSONL so Stage-0 calibration can sum true
     *  input/output token cost without re-deriving it. Same last-value single-threaded-per-seat
     *  contract as getLastFinishReason(). */
    default int getLastPromptTokens() { return -1; }
    /** Completion (output) token count from the response `usage` object for the most recent ask(),
     *  or -1 when unreported. See {@link #getLastPromptTokens()}. */
    default int getLastCompletionTokens() { return -1; }
    /** Prompt tokens of the most recent ask() that the provider read from its prompt cache
     *  (`usage.prompt_tokens_details.cached_tokens`), counted inside getLastPromptTokens(); -1 when
     *  unreported. Lets cost_report.py price them at the cache-read rate. */
    default int getLastCachedTokens() { return -1; }
    /** Prompt tokens the provider wrote to its cache on the most recent ask()
     *  (`usage.prompt_tokens_details.cache_write_tokens`, Anthropic models), -1 when unreported. */
    default int getLastCacheWriteTokens() { return -1; }
    /** The provider that served the most recent ask (OpenRouter's response `provider`), or null. */
    default String getLastProvider() { return null; }
    /** True when the last failed ask was refused for the model's context length (HTTP 400 naming the window): its own
     *  cause, not an outage, and the identical request is never sent again (defect D2). */
    default boolean lastFailureWasContextLimit() { return false; }
    /** The most recent ask's context-length refusal and what the bridge did about it, as additive row fields
     *  (`,"context_limit":"max-tokens-reduced",...`), or null when there was none. */
    default String getLastContextLimit() { return null; }
    /** Prompt tokens billed since the bridge was made, every send that came back counted (a truncation retry's first
     *  send included), or -1 when the bridge does not count them. Read as a difference around an ask, it is what the
     *  ask spent, which a failed ask's stale getLastPromptTokens() is not. */
    default long getBilledPromptTokens() { return -1; }
    /** Completion tokens billed, as {@link #getBilledPromptTokens()}. */
    default long getBilledCompletionTokens() { return -1; }
}
