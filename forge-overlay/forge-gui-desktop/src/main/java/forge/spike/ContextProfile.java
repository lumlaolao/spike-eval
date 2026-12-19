package forge.spike;

import java.nio.charset.StandardCharsets;

import java.util.Map;

import static forge.spike.LlmSpikeGui.*;

/**
 * The model's WINDOW ONTO THE GAME, as a named, versioned, hashable object.
 *
 * WHY THIS EXISTS. Everything the model knows arrives through
 * {@link PlayerControllerLLM#buildSnapshot}, and until now its shape was a
 * scatter of hardcoded literals: 10 recent events, 16 intel facts, 30 yard
 * names, 25 cast-history names. Those numbers ARE the measurement — change
 * one and every score before and after is measuring a different agent — yet
 * the game-summary line stamped 30+ provenance fields and NOT ONE of them
 * recorded any of it. {@code overlay_sha} moves when the Java moves, but it
 * is far too coarse to say WHICH knob changed, and it reads "unknown" on any
 * bare {@code run-llm-headless.sh} launch.
 *
 * That is the 88%-lesson failure mode with the detector removed: two runs
 * that cannot be pooled, and no field that says so. So context shape is now
 * a first-class, named profile, stamped as {@code context_profile} +
 * {@code context_sha} on every game summary. Two runs on different profiles
 * are DIFFERENT MEASUREMENTS and the provenance now says which.
 *
 * The JVM's unset default is {@code v1-compat}, the pre-profile harness; the
 * legacy profiles are frozen as of 2026-12-17 (docs/STANDARDS.md section 4):
 * runnable, their bytes not maintained. A model seat must name its profile.
 *
 * Selected by {@code CONTEXT_PROFILE=<name>}; individual knobs can be
 * overridden by env for experiments, and any override is folded into the sha
 * so a tweaked profile can never masquerade as the named one.
 */
final class ContextProfile {
    /** Sentinel for {@link #recentEvents}: narrate EVERY logged event since this seat's previous
     *  decision, however many that is, instead of a fixed-size tail. See the field doc. */
    static final int EVENTS_SINCE_LAST_DECISION = -1;

    final String name;
    /** How many engine log entries to narrate as RECENT EVENTS.
     *
     *  v1-compat pins 10, which is the single worst information defect in the harness: a Legacy
     *  game here runs to 108 turns (the seed-42 canary), and more than ten loggable events
     *  routinely occur between two of ONE seat's priority windows — a single combat step can
     *  spend that budget. The model is then asked to act on a board whose recent past it
     *  literally cannot see, while the system message tells it "the state snapshot is
     *  authoritative: trust it over your memory of earlier turns." Both halves of that sentence
     *  are load-bearing and the second one is only safe if the first is complete.
     *
     *  {@link #EVENTS_SINCE_LAST_DECISION} closes it by narrating exactly the events this seat
     *  has not yet been shown, which is the quantity the prose always claimed to deliver. */
    final int recentEvents;
    /** Hard ceiling on the since-last-decision window, so a pathological gap (a long opponent
     *  combo turn) cannot blow the context budget. Only consulted when recentEvents is the
     *  sentinel. */
    final int recentEventsMax;
    /** INTEL deque capacity — durable learned facts (revealed hands, named cards). */
    final int intelCap;
    /** Max graveyard names rendered per player. */
    final int yardCap;
    /** Max exile names rendered per player. */
    final int exileCap;
    /** Max distinct names in OPP CAST THIS GAME / OPP LANDS PLAYED. */
    final int castHistoryCap;
    /** At what resolution the past is rendered. See {@link GameHistory.Mode}. */
    final GameHistory.Mode historyMode;
    /** TIERED only: how many of the most recent turns get a FULL per-turn digest before the
     *  harder high-signal-only tier takes over. */
    final int digestTurns;
    /** TIERED only: max distinct entries per digest line, before "...(N more)". */
    final int digestPerTurn;
    /** TIERED only: how many consecutive old turns may share one hard-tier line. Forty turns of
     *  one line each is not a summary, it is the log again. */
    final int compactTurnsPerLine;
    /** Which observation renderer feeds the prompt. {@code false} = the legacy buildSnapshot
     *  path (engine {@code @id}s, capped zones, global log tail). {@code true} = the viewer-aware
     *  {@link SeatObservation} path: seat-local handles, visibility-gated identities, seat-captured
     *  narration with private reveals, full permitted zones. This is a different measurement,
     *  so it is part of the profile identity below. */
    final boolean faithfulObservation;
    /** The faithful state ordered for the provider's prompt cache ({@link SeatObservation#renderCacheOrdered}):
     *  what never changes once written (each event shown at an earlier decision, the text of each card first seen)
     *  comes first as one append-only record, the rest of the state after it, the archive lines last. */
    final boolean cacheOrdered;

    private ContextProfile(String name, int recentEvents, int recentEventsMax, int intelCap,
                           int yardCap, int exileCap, int castHistoryCap,
                           GameHistory.Mode historyMode, int digestTurns, int digestPerTurn,
                           int compactTurnsPerLine) {
        this(name, recentEvents, recentEventsMax, intelCap, yardCap, exileCap, castHistoryCap,
             historyMode, digestTurns, digestPerTurn, compactTurnsPerLine, false, false);
    }

    private ContextProfile(String name, int recentEvents, int recentEventsMax, int intelCap,
                           int yardCap, int exileCap, int castHistoryCap,
                           GameHistory.Mode historyMode, int digestTurns, int digestPerTurn,
                           int compactTurnsPerLine, boolean faithfulObservation, boolean cacheOrdered) {
        this.name = name;
        this.recentEvents = recentEvents;
        this.recentEventsMax = recentEventsMax;
        this.intelCap = intelCap;
        this.yardCap = yardCap;
        this.exileCap = exileCap;
        this.castHistoryCap = castHistoryCap;
        this.historyMode = historyMode;
        this.digestTurns = digestTurns;
        this.digestPerTurn = digestPerTurn;
        this.compactTurnsPerLine = compactTurnsPerLine;
        this.faithfulObservation = faithfulObservation;
        this.cacheOrdered = cacheOrdered;
    }

    /** The pre-profile harness, literal for literal. Do not change these numbers: they are the
     *  definition of every measurement taken before profiles existed. To try something else,
     *  ADD a profile. */
    static final ContextProfile V1_COMPAT =
            new ContextProfile("v1-compat", 10, 10, 16, 30, 30, 25,
                               GameHistory.Mode.FIXED_TAIL, 0, 0, 0);

    /** Closes the amnesia: the model sees every event since its own previous decision (capped at
     *  60 so one enormous opponent turn cannot dominate the prompt), and remembers twice as many
     *  durable facts. Deliberately changes NOTHING else — a profile that moves five knobs at once
     *  cannot tell you which one moved the number. */
    static final ContextProfile V2_MEMORY =
            new ContextProfile("v2-memory", EVENTS_SINCE_LAST_DECISION, 60, 32, 30, 30, 25,
                               GameHistory.Mode.SINCE_LAST_DECISION, 0, 0, 0);

    /** The resolution ladder: recent events verbatim, the last 3 turns digested to a line each,
     *  everything older collapsed into high-signal-only lines covering up to 5 turns apiece.
     *  Unlike v2-memory this has no horizon at all — turn 1 of a 100-turn game is still
     *  represented, just cheaply — while reducing growth relative to the full log (not a hard size bound). Every digest carries the
     *  canonical E-id range it covers, so the compaction is visible to the model rather than
     *  looking like events that never happened. */
    static final ContextProfile V3_COMPACT =
            new ContextProfile("v3-compact", EVENTS_SINCE_LAST_DECISION, 40, 32, 30, 30, 25,
                               GameHistory.Mode.TIERED, 3, 12, 5);

    /** The viewer-aware path (2026-09-06): every prompt is rendered by {@link SeatObservation}
     *  from what this seat may legally see. Zones are rendered in full (the caps are effectively
     *  off, and any cap that does fire is printed as an explicit omission), history is the
     *  seat-captured stream on the v3 ladder, and object handles are seat-local. The legacy
     *  profiles above are untouched; this is a separate measurement with its own sha.
     *
     *  2026-10-15 (docs/harness/MODEL-LIMITS.md): the history is whole. Every event since the
     *  seat's last decision is verbatim (40 bound in 11 asks of runs/compare and runs/frontier),
     *  and every earlier turn is a full digest line, repeats counted, nothing dropped: the 12-entry
     *  digest cut fired 1,431 times and turns older than three kept only high-signal events. */
    static final ContextProfile V4_FAITHFUL =
            new ContextProfile("v4-faithful", EVENTS_SINCE_LAST_DECISION, 10000, 64, 10000, 10000, 10000,
                               GameHistory.Mode.TIERED, 10000, 10000, 5, true, false);

    /** v4-faithful's knobs and blocks in the order the provider's prompt cache rewards (2026-11-13, owner
     *  approved; audit G R1-R2): the per-decision message opens with an append-only record (each event shown at
     *  an earlier decision, verbatim; each card's printed text when first seen), so a decision's message starts with
     *  the previous one's, and every reveal is printed once, in the history (each REVEALS TO YOU line was also there: 71,809
     *  of 71,809 in 1,355 prompts of runs/loop g20-g33 and pair-4201). v4-faithful keeps its bytes. */
    static final ContextProfile V5_CACHE =
            new ContextProfile("v5-cache", EVENTS_SINCE_LAST_DECISION, 10000, 64, 10000, 10000, 10000,
                               GameHistory.Mode.TIERED, 10000, 10000, 5, true, true);

    private static final Map<String, ContextProfile> REGISTRY;
    static {
        Map<String, ContextProfile> m = new java.util.LinkedHashMap<>();
        m.put(V1_COMPAT.name, V1_COMPAT);
        m.put(V2_MEMORY.name, V2_MEMORY);
        m.put(V3_COMPACT.name, V3_COMPACT);
        m.put(V4_FAITHFUL.name, V4_FAITHFUL);
        m.put(V5_CACHE.name, V5_CACHE);
        REGISTRY = java.util.Collections.unmodifiableMap(m);
    }

    /** Registered profile names, in declaration order (for the unknown-name error message). */
    static java.util.Set<String> names() { return REGISTRY.keySet(); }

    /** Package-private test seam (same idiom as PlayerControllerLLM's injected-bridge ctor):
     *  build an arbitrary profile so the renderer's cap/gap arithmetic can be driven at its
     *  boundaries without adding throwaway entries to the REGISTRY, which is the operator-facing
     *  list of real, quotable profiles. */
    static ContextProfile forTest(String name, GameHistory.Mode mode, int recentEvents,
                                  int recentEventsMax, int digestTurns, int digestPerTurn,
                                  int compactTurnsPerLine) {
        return new ContextProfile(name, recentEvents, recentEventsMax, 16, 30, 30, 25,
                                  mode, digestTurns, digestPerTurn, compactTurnsPerLine);
    }

    /** Resolve CONTEXT_PROFILE, then apply any per-knob env overrides.
     *
     *  An UNKNOWN name is a hard failure, not a silent fallback to the default: a typo'd
     *  CONTEXT_PROFILE that quietly ran v1-compat would produce a run whose provenance says
     *  v1-compat and whose operator believes it is something else — the precise class of
     *  undetectable mismatch this whole type exists to prevent. */
    static ContextProfile fromEnv() {
        return resolve(System.getenv("CONTEXT_PROFILE")).withEnvOverrides();
    }

    /** Name -> profile, with the rejection rule. Separate from {@link #fromEnv()} purely so the
     *  fatal-on-unknown behavior — this type's core safety claim — is reachable from a test,
     *  which cannot mutate the process environment. */
    static ContextProfile resolve(String want) {
        if (want == null || want.trim().isEmpty()) return V1_COMPAT;
        ContextProfile base = REGISTRY.get(want.trim());
        if (base == null) {
            throw new IllegalArgumentException("unknown CONTEXT_PROFILE '" + want.trim()
                    + "' — known profiles: " + String.join(", ", names()));
        }
        return base;
    }

    /** Per-knob env overrides for experiments. A profile carrying any override reports its name
     *  with a "+ovr" suffix AND a different sha, so an overridden run can never be pooled with
     *  the clean profile by either identifier. */
    private ContextProfile withEnvOverrides() {
        int re  = envInt("CTX_RECENT_EVENTS", recentEvents);
        int rem = envInt("CTX_RECENT_EVENTS_MAX", recentEventsMax);
        int ic  = envInt("CTX_INTEL_CAP", intelCap);
        int yc  = envInt("CTX_YARD_CAP", yardCap);
        int ec  = envInt("CTX_EXILE_CAP", exileCap);
        int cc  = envInt("CTX_CAST_HISTORY_CAP", castHistoryCap);
        int dt  = envInt("CTX_DIGEST_TURNS", digestTurns);
        int dp  = envInt("CTX_DIGEST_PER_TURN", digestPerTurn);
        int ct  = envInt("CTX_COMPACT_TURNS_PER_LINE", compactTurnsPerLine);
        if (re == recentEvents && rem == recentEventsMax && ic == intelCap
                && yc == yardCap && ec == exileCap && cc == castHistoryCap
                && dt == digestTurns && dp == digestPerTurn && ct == compactTurnsPerLine) {
            return this;
        }
        return new ContextProfile(name + "+ovr", re, rem, ic, yc, ec, cc,
                                  historyMode, dt, dp, ct, faithfulObservation, cacheOrdered);
    }

    /** Canonical serialization — the sha's preimage. Every knob appears, in a fixed order, so
     *  adding a knob later necessarily changes the sha of every profile (which is correct: a
     *  harness with a new context dimension is not the old harness). */
    String canonical() {
        // context.v2 adds the history-mode dimension. The schema version is part of the
        // preimage on purpose: a harness with a new context dimension is not the old harness,
        // so every profile's sha moves. v1-compat's RENDERING is unchanged across that bump —
        // only its identity string is — and CLAUDE.md records the old sha so artifacts written
        // under context.v1 stay matchable.
        //
        // context.v3 adds the observation dimension. Unlike the v2 bump it is applied ONLY to
        // profiles that use the faithful renderer: every legacy profile keeps its context.v2
        // preimage byte-for-byte, so the context_sha stamped on every artifact on disk still
        // matches, while no faithful profile can ever collide with a legacy one.
        String body = "name=" + name
                + "|history_mode=" + historyMode
                + "|recent_events=" + recentEvents
                + "|recent_events_max=" + recentEventsMax
                + "|intel_cap=" + intelCap
                + "|yard_cap=" + yardCap
                + "|exile_cap=" + exileCap
                + "|cast_history_cap=" + castHistoryCap
                + "|digest_turns=" + digestTurns
                + "|digest_per_turn=" + digestPerTurn
                + "|compact_turns_per_line=" + compactTurnsPerLine;
        return faithfulObservation
                ? "context.v3|" + body + "|observation=" + SeatObservation.version(this)
                : "context.v2|" + body;
    }

    /** 12-hex sha256 over {@link #canonical()} — same width/idiom as modelCfgSha(). */
    String sha() {
        try {
            byte[] d = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(canonical().getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 6; i++) sb.append(String.format("%02x", d[i]));
            return sb.toString();
        } catch (Exception e) { Swallow.note("LlmSpikeGui.sha#r1", e); return "unknown"; }
    }

    @Override public String toString() { return name + "/" + sha(); }
}
