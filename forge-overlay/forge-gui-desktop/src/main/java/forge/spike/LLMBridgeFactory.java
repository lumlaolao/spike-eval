package forge.spike;

import java.util.Locale;

import static forge.spike.LlmSpikeGui.*;

/** Factory: parses a model spec like "haiku" (Claude CLI) or
 *  "openrouter:anthropic/claude-3.5-sonnet" (OpenRouter API). */
final class LLMBridgeFactory {
    static LLMBridge create(String label, String spec, String preamble) {
        if (spec == null || spec.isEmpty())
            throw new IllegalArgumentException("model spec required for " + label);
        // A "cli:" lane other than claude-cli: (Claude-CLI:, cli:, claude_cli:) is a typo, not a model.
        if (spec.toLowerCase(Locale.ROOT).contains("cli:") && !ClaudeCliBridge.isSpec(spec))
            throw new IllegalArgumentException("'" + spec + "' names a cli: lane but is not " + ClaudeCliBridge.PREFIX
                    + "<model> (" + label + ")");
        // A written solution line played through the model seat (ScriptBridge): no model, nothing leaves.
        if (spec.startsWith(ScriptBridge.PREFIX)) {
            // "script:relaxed:<file>" is a minimality replay (puzzle_baselines.py); the spec is the row's solver model.
            String rest = spec.substring(ScriptBridge.PREFIX.length());
            boolean relaxed = rest.startsWith(ScriptBridge.RELAXED);
            ScriptBridge b = ScriptBridge.fromFile(label, relaxed ? rest.substring(ScriptBridge.RELAXED.length()) : rest);
            b.relaxed = relaxed;
            return b;
        }
        // A recorded attempt's model turns served again (ReplayBridge): no model, nothing leaves.
        if (spec.startsWith(ReplayBridge.PREFIX)) return ReplayBridge.fromSpec(label, spec.substring(ReplayBridge.PREFIX.length()));
        // The greedy-preview floor: zero-model, the seat's own one-ply previews (GreedyBridge).
        if (spec.startsWith(GreedyBridge.PREFIX)) return new GreedyBridge(label);
        if (spec.startsWith("openrouter:")) {
            // Explicit egress consent: every OpenRouter call ships the full game snapshot
            // (board, hand, deck plan) to a third-party API. Holding an API key is a
            // configuration fact, not consent — require the dedicated opt-in flag too.
            //
            // LOOPBACK IS EXEMPT, as the eval scripts' egress gates exempt it. A request to localhost leaves
            // nothing and receives no key, so gating it protects nobody — and the cost of gating it is worse than nothing: it forces an
            // operator running a FREE local model to set the egress flag out of habit, which is
            // exactly how a consent flag stops meaning consent. The gate must fire on real
            // egress and only on real egress.
            requireEgressConsent(System.getenv("OPENROUTER_BASE_URL"),
                                 System.getenv("OPENROUTER_ALLOW_EGRESS"), label);
            String model = spec.substring("openrouter:".length());
            return new OpenRouterBridge(label, model, preamble);
        }
        // A decision model on OpenRouter's Decisions API (DecisionsBridge): the same egress gate and key rules.
        if (DecisionsBridge.isSpec(spec))
            return decisions(label, spec, preamble, System.getenv("OPENROUTER_BASE_URL"), System.getenv("OPENROUTER_API_KEY"),
                    System.getenv("OPENROUTER_ALLOW_EGRESS"), PlayerControllerLLM.MEMORY_TOOLS,
                    PlayerControllerLLM.lookaheadEnabled(), AnswerTool.enabled() && NativeTools.enabled());
        // A Claude model through the Claude Code CLI, answering by structured output (ClaudeCliBridge).
        if (ClaudeCliBridge.isSpec(spec))
            return claudeCli(label, spec, preamble, "1".equals(env(ClaudeCliBridge.OPT_IN)), PlayerControllerLLM.MEMORY_TOOLS, PlayerControllerLLM.lookaheadEnabled(),
                    AnswerTool.enabled() && NativeTools.enabled(), ChatSessionBridge.TURN);
        // The bare-name text lane (ClaudeBridge) is retired (owner, 2026-10-25): it answered in text, inherited the
        // whole shell, was unstamped and unpriced.
        throw new IllegalArgumentException(retired(spec, label));
    }

    /** The prefixes the factory routes; any other spec was the retired bare-name lane. Mirrors
     *  eval/cost_report.py KNOWN_PREFIXES (eval/test_cost_report.py checks the two lists agree). */
    static final String[] ROUTED_PREFIXES = {"openrouter:", DecisionsBridge.PREFIX, ClaudeCliBridge.PREFIX,
            ScriptBridge.PREFIX, GreedyBridge.PREFIX, ReplayBridge.PREFIX};

    /** True for a spec no lane takes: a bare Claude name such as `opus`, once the CLI text lane. */
    static boolean isBare(String spec) {
        if (spec == null || spec.isEmpty()) return false;
        for (String p : ROUTED_PREFIXES) if (spec.startsWith(p)) return false;
        return true;
    }

    static String retired(String spec, String label) {
        return "'" + spec + "': the bare Claude CLI text lane is retired (owner, 2026-10-25); use " + ClaudeCliBridge.PREFIX
                + "<model> with " + ClaudeCliBridge.OPT_IN + "=1 (" + label + ")";
    }

    /** The bridge of a seat that never asks a model (floor, random, the puzzle arms): it starts nothing, answers
     *  nothing, and says so if it is ever asked ([PLACEHOLDER-ASKED], a defect eval/gauntlet_scan.py fails on). */
    static LLMBridge placeholder(String label, String spec) {
        return new LLMBridge() {
            @Override public String ask(String prompt) {
                System.out.println("[PLACEHOLDER-ASKED] " + label + " (" + spec + ") asked; a seat that asks no model "
                        + "reached it -> no answer");
                return null;
            }
            @Override public String getLabel() { return label; }
            @Override public String getModel() { return spec; }
            @Override public long getTotalMs() { return 0; }
            @Override public int getCalls() { return 0; }
        };
    }

    /** A `claude-cli:` seat: a development lane on the operator's own Claude subscription (owner, 2026-10-24), so it is
     *  refused first unless the operator chose it ({@code optedIn}: ClaudeCliBridge.OPT_IN=1). Phase 1 offers it no
     *  lookups and no preview, and asks each decision in a fresh process (TURN_CHAT wraps only an
     *  OpenRouterBridge), so a seat run with any of them on is refused rather than recorded as a condition it never
     *  had. Package-private so a test can pass the flags. */
    static LLMBridge claudeCli(String label, String spec, String preamble, boolean optedIn, boolean memoryTools,
                               boolean lookahead, boolean answerTool, boolean chat) {
        if (!optedIn) throw new IllegalStateException("a " + ClaudeCliBridge.PREFIX + " seat runs the Claude Code CLI on the "
                + "operator's own Claude subscription: it is for local development only and never part of a benchmark "
                + "score (owner, 2026-10-24). Set " + ClaudeCliBridge.OPT_IN + "=1 to choose it (" + label + ")");
        refuseAnswerOnly(ClaudeCliBridge.PREFIX, memoryTools, lookahead, answerTool, label);
        if (chat) throw new IllegalStateException("a " + ClaudeCliBridge.PREFIX + " seat asks each decision in a fresh "
                + "process: run it with TURN_CHAT=0 (no --turn-chat) (" + label + ")");
        return new ClaudeCliBridge(label, spec.substring(ClaudeCliBridge.PREFIX.length()), preamble);
    }

    /** A model seat ({@code mode} llm) may not name a retired bare Claude name, and one on the Claude CLI
     *  (`claude-cli:`) is local development on the operator's own subscription (owner, 2026-10-24), used only when
     *  chosen ({@code optedIn}: ClaudeCliBridge.OPT_IN=1). A seat that asks no model (floor, random, the puzzle arms)
     *  keeps whatever placeholder it names. */
    static void requireCliOptIn(String spec, String mode, boolean optedIn, String label) {
        if (!"llm".equals(mode)) return;
        if (isBare(spec)) throw new IllegalArgumentException(retired(spec, label));
        if (optedIn || !ClaudeCliBridge.isSpec(spec)) return;
        throw new IllegalStateException("a " + ClaudeCliBridge.PREFIX + " seat ('" + spec + "') runs the Claude Code CLI on "
                + "the operator's own Claude subscription: it is for local development only and never part of a benchmark "
                + "score (owner, 2026-10-24). Set " + ClaudeCliBridge.OPT_IN + "=1 to choose it (" + label + ")");
    }

    /** A seat whose backend can give only the `answer` (and `set_plan`) call: a lookup offered to it would record a
     *  condition it never had, and without the answer tool (ANSWER_TOOL=0 or NATIVE_TOOLS=0) every decision would be
     *  a text ask it cannot take, so every decision would be lost. */
    static void refuseAnswerOnly(String prefix, boolean memoryTools, boolean lookahead, boolean answerTool, String label) {
        if (memoryTools) throw new IllegalStateException("a " + prefix + " seat cannot call lookups: run it with "
                + "MEMORY_TOOLS=0 (no --memory-tools) (" + label + ")");
        if (lookahead) throw new IllegalStateException("a " + prefix + " seat cannot call simulate: run it with "
                + "LOOKAHEAD=0 (no --lookahead) (" + label + ")");
        if (!answerTool) throw new IllegalStateException("a " + prefix + " seat answers only through the `answer` call: run "
                + "it with ANSWER_TOOL and NATIVE_TOOLS on (no --text-answers, no --text-tools) (" + label + ")");
    }

    /** A `jev:` seat. It cannot call a lookup, so a seat run with them on is refused here rather than recorded
     *  as a condition it never had. Package-private so a test can pass the endpoint and the flags. */
    static LLMBridge decisions(String label, String spec, String preamble, String baseUrl, String apiKey, String consent,
                               boolean memoryTools, boolean lookahead, boolean answerTool) {
        // Consent first: a refusal for the seat's flags must never hide a missing consent (pr-review of #305).
        DecisionsBridge b = new DecisionsBridge(label, spec.substring(DecisionsBridge.PREFIX.length()), preamble, baseUrl,
                apiKey, consent);
        // LOOKAHEAD=1 is the "Jev + previews" lane (DecisionsBridge.PREVIEWS): the bridge calls `simulate` itself.
        refuseAnswerOnly(DecisionsBridge.PREFIX, memoryTools, false, answerTool, label);
        if (lookahead && "v3".equals(b.variant()))
            throw new IllegalStateException("a " + DecisionsBridge.PREFIX + " seat under JEV_VARIANT=v3 has no previews lane: "
                    + "run it with LOOKAHEAD=0 (no --lookahead) (" + label + ")");
        b.previews = lookahead;
        // JEV_SEARCH=1, the "Jev + search" lane (JevSearch): exploratory only, and it plays its lines with `simulate`.
        if ("1".equals(System.getenv(JevSearch.ENV))) {
            if (!lookahead || "v3".equals(b.variant()))
                throw new IllegalStateException(JevSearch.ENV + "=1 plays lines with `simulate`: run the " + DecisionsBridge.PREFIX
                        + " seat with LOOKAHEAD=1 and a v4 variant (" + label + ")");
            b.search = JevSearch.fromEnv();
        }
        // JEV_HYBRID=<mode> with JEV_PARTNER=<openrouter: spec>: Jev and an LLM on one seat (HybridBridge), exploratory.
        String hybrid = System.getenv(HybridBridge.ENV);
        if (hybrid != null && !hybrid.trim().isEmpty()) return hybrid(b, label, preamble, hybrid.trim(),
                System.getenv(HybridBridge.PARTNER_ENV), System.getenv(HybridBridge.T_ENV), lookahead);
        return b;
    }

    /** A jev: seat with an LLM partner (HybridBridge). The partner must be an `openrouter:` chat model; the arm has no
     *  previews or search (each is its own lane). Package-private for the tests. */
    static LLMBridge hybrid(DecisionsBridge b, String label, String preamble, String mode, String partnerSpec, String t,
                            boolean lookahead) {
        if (partnerSpec == null || !partnerSpec.startsWith("openrouter:"))
            throw new IllegalStateException(HybridBridge.ENV + "=" + mode + " needs " + HybridBridge.PARTNER_ENV
                    + "=openrouter:<model>, the LLM partner (" + label + ")");
        // "search + cascade" (2026-12-08): the search lane at the play menus, the cascade elsewhere; it needs LOOKAHEAD
        // for the search's `simulate`. Every other hybrid runs without previews or search.
        boolean searchCascade = "cascade".equals(mode) && b.search != null;
        if ((lookahead || b.search != null) && !searchCascade || "v3".equals(b.variant()))
            throw new IllegalStateException(HybridBridge.ENV + " runs a v4 jev: seat without LOOKAHEAD or JEV_SEARCH, "
                    + "except the cascade with JEV_SEARCH=1 (" + label + ")");
        double th = t == null || t.trim().isEmpty() ? HybridBridge.defaultT(mode) : Double.parseDouble(t.trim());
        HybridBridge h = new HybridBridge(b, create(label + "/partner", partnerSpec, preamble), mode, partnerSpec, th);
        b.hybridStamp = h.stamp();
        return h;
    }

    /** The egress consent ({@link #requireEgressConsent}) and, for a real endpoint, a key: what any bridge to
     *  OpenRouter needs before it is built. */
    static void requireOpenRouterAccess(String baseUrl, String consent, String apiKey, String label) {
        requireEgressConsent(baseUrl, consent, label);
        if ((apiKey == null || apiKey.isEmpty()) && !isLoopbackEndpoint(baseUrl))
            throw new IllegalStateException("OPENROUTER_API_KEY env var is required for an OpenRouter backend (" + label + ")");
    }

    /**
     * Refuses unless {@code baseUrl} is loopback or {@code consent} is the literal "1".
     *
     * Both values are passed in rather than read from the environment so BOTH branches are
     * reachable from a test. A consent gate whose refusal path can only be exercised by
     * mutating the process environment is a gate nobody has ever seen fire.
     *
     * OpenRouterBridge's constructor calls this too, so the boundary is enforced by
     * CONSTRUCTION rather than by each caller remembering to ask first -- the factory used to
     * be the only check, which meant the package-private test constructor added alongside
     * HttpDeadline could reach a non-loopback endpoint without consent.
     */
    static void requireEgressConsent(String baseUrl, String consent, String label) {
        if (isLoopbackEndpoint(baseUrl) || "1".equals(consent)) return;
        throw new IllegalStateException(
                "openrouter: backend sends full game state to openrouter.ai; "
                + "set OPENROUTER_ALLOW_EGRESS=1 to consent (" + label + ")");
    }

    /** True when {@code url} names a loopback host. A URL with no parseable host (a bare "host/path", an unset
     *  OPENROUTER_BASE_URL, which means the real openrouter.ai) is NON-local, so the gate fails closed. */
    static boolean isLoopbackEndpoint(String url) {
        if (url == null || url.trim().isEmpty()) return false;   // unset => the real API
        try {
            String host = new java.net.URI(url.trim()).getHost();
            if (host == null) return false;
            host = host.toLowerCase(Locale.ROOT);
            if (host.startsWith("[") && host.endsWith("]")) host = host.substring(1, host.length() - 1);
            return "localhost".equals(host) || "127.0.0.1".equals(host) || "::1".equals(host);
        } catch (Exception e) {
            Swallow.note("LlmSpikeGui.isLoopbackEndpoint#r1 (expected)", e);
            return false;                                        // unparseable => fail closed
        }
    }
}
