package forge.spike;

import java.util.ArrayList;
import java.util.List;

import forge.GuiDesktop;
import forge.game.Game;
import forge.game.GameEndReason;
import forge.game.GameRules;
import forge.game.Match;
import forge.game.player.RegisteredPlayer;
import forge.gui.GuiBase;
import forge.localinstance.properties.ForgePreferences.FPref;
import forge.model.FModel;

/**
 * HEADLESS runner: the same LLM-vs-LLM match as {@link LlmSpikeGui}, but no Forge window —
 * pure console. Uses the exact same PlayerControllerLLM / LLMBridge / deck plumbing
 * (via {@link LlmSpikeGui#buildPlayers()}), so a headless game exercises identical decision
 * paths to the GUI spectator match.
 *
 * Eval features: GAME_SEED (reproducible shuffles), SWAP_SEATS=1 (paired seat flip),
 * SMART_MODEL_A/B + FAST_MODEL_A/B, CONTROLLER_A/B = llm|random|floor|ai (baseline arms),
 * EVAL_OUT=<dir> (per-decision + game-summary JSONL), GAME_CAP_MS (default 3h; a capped
 * game is recorded as INVALID, not a draw — timeouts must not count as results), MATCH=bo3 (a best-of-three match
 * with sideboarding: one game line per game, then a match line; MATCH_CAP_MS caps the match, default three game caps).
 *
 * Run: bash run-llm-headless.sh  (from the forge repo root; installed by install.sh)
 */
public final class LlmSpikeHeadless {
    private LlmSpikeHeadless() {}

    public static void main(String[] args) {
        // A failure outside the game thread (a missing deck, a bad model spec) used to end
        // only the main thread: Forge's model init leaves non-daemon pools behind, so the JVM sat
        // idle until the batch backstop killed it -- 5 minutes for a typo'd DECK_A. Exit instead.
        try { run(); }
        catch (Throwable t) {
            System.out.println("[HEADLESS] fatal: " + t);
            t.printStackTrace(System.out);
            System.exit(2);
        }
    }

    private static void run() throws Exception {
        long capMs = LlmSpikeGui.envLong("GAME_CAP_MS", 3 * 60 * 60 * 1000L, 1);

        // PZL axis: PUZZLE=<id|path> runs one Forge puzzle instead of a match. Read BEFORE model
        // init so a typo'd id fails in a second rather than after a 30s card-script load, but
        // dispatched after, since LlmSpikePuzzle needs the card database.
        String puzzle = System.getenv("PUZZLE");
        boolean puzzleMode = puzzle != null && !puzzle.trim().isEmpty();
        // MATCH=bo3: a best-of-three match with sideboarding (design full-play #5); unset is one game, as before.
        boolean bo3 = matchMode(System.getenv("MATCH"), puzzleMode, MultiSeat.players(System.getenv()));
        // One wall-clock cap for the whole match: MATCH_CAP_MS, or three game caps.
        if (bo3) capMs = LlmSpikeGui.envLong("MATCH_CAP_MS", capMs * 3, 1);

        System.out.println("[HEADLESS] initializing Forge model (no GUI)...");
        GuiBase.setInterface(new GuiDesktop());
        FModel.initialize(null, preferences -> {
            preferences.setPref(FPref.LOAD_CARD_SCRIPTS_LAZILY, false);
            preferences.setPref(FPref.UI_LANGUAGE, "en-US");
            return null;
        });

        if (puzzleMode) {
            LlmSpikePuzzle.run(puzzle.trim());
            return; // unreachable: LlmSpikePuzzle.run always exits the JVM itself
        }

        long seed = LlmSpikeGui.applySeed(); // AFTER model init so nothing reseeds behind us
        LlmSpikeGui.EvalLog.init(seed);
        List<RegisteredPlayer> players = LlmSpikeGui.buildPlayers();

        // Constructed as before, or Commander (GAME_FORMAT=commander); more seats with PLAYERS (MultiSeat).
        GameRules rules = MultiSeat.rules(MultiSeat.commander(System.getenv()));
        if (bo3) matchRules(rules);
        Match match = new Match(rules, players, "LlmHeadless");
        playGames(match, seed, capMs, bo3, "1".equals(System.getenv("SWAP_SEATS")));
        System.exit(LlmSpikeGui.gameError == null ? 0 : 3); // bridges hold non-daemon subprocess pipes; exit explicitly
    }

    /** MATCH: unset or blank is one game; "bo3" a best-of-three match; anything else, or bo3 with the puzzle runner or
     *  more than two players, ends the JVM with a plain message (exit 2). */
    static boolean matchMode(String match, boolean puzzleMode, int players) {
        if (match == null || match.trim().isEmpty()) return false;
        String why = !"bo3".equals(match.trim()) ? "MATCH=" + match + " is not known; the only value is bo3 (or unset for one game)"
                : puzzleMode ? "MATCH=bo3 is a match of games; the puzzle runner (PUZZLE) plays one puzzle"
                : players > 2 ? "MATCH=bo3 is a two-player match; PLAYERS=" + players + " is not supported" : null;
        if (why == null) return true;
        System.err.println("[ENV] " + why + "; refusing to run");
        System.exit(2);
        return false;
    }

    /** A best-of-three's rules: first to two game wins (GameRules.setGamesPerMatch), and Forge's AI never sideboards
     *  (both flags are off by default; set here so no preference can turn them on). */
    static void matchRules(GameRules rules) {
        rules.setGamesPerMatch(3);
        rules.setAISideboardingEnabled(false);
        rules.setSideboardForAI(false);
    }

    /** The games of one run: each game's line winner ("A", "B", "draw", "invalid"), the games, and whether the cap
     *  stopped one. */
    static final class Played {
        final List<String> winners = new ArrayList<>();
        final List<Game> games = new ArrayList<>();
        boolean capped;
    }

    /** Plays one game, or (bo3) games until the match is over, under one wall-clock cap of {@code capMs}. Each game
     *  writes its game line; a match then writes its match line (LlmSpikeGui.MatchMemory.matchLine). A capped or
     *  crashed game ends the match (INVALID, as a capped game is). Draws count for no one: after three games with no
     *  player at two wins the match ends with no winner. */
    static Played playGames(Match match, long seed, long capMs, boolean bo3, boolean swap) throws InterruptedException {
        Played r = new Played();
        long matchStart = System.currentTimeMillis();
        if (bo3) LlmSpikeGui.MatchMemory.start(seed + "-" + (swap ? 1 : 0));
        try {
            while (true) {
                if (bo3) {
                    if (!r.games.isEmpty()) LlmSpikeGui.MatchMemory.resetForNextGame();
                    LlmSpikeGui.MatchMemory.gameNo = r.games.size() + 1;
                }
                final Game game = match.createGame();
                if (!bo3 && MultiSeat.placed(System.getenv())) MultiSeat.places = new MultiSeat.Places(game);

                long t0 = System.currentTimeMillis();
                long left = Math.max(1, capMs - (t0 - matchStart));
                System.out.println("[HEADLESS] game " + (bo3 ? (r.games.size() + 1) + " of the match " : "")
                        + "starting (cap=" + ((bo3 ? left : capMs) / 60000) + "min)");
                Thread worker = new Thread(() -> {
                    try { match.startGame(game); }
                    catch (Throwable t) {
                        // The game did not finish: no winner, a stack to find it by, and a non-zero exit so the batch
                        // driver plays it again (runs/luna-v8/g2 logged one line and scored the crash as a draw).
                        LlmSpikeGui.gameError = String.valueOf(t);
                        System.out.println("[HEADLESS] game thread threw: " + t);
                        StackTraceElement[] st = t.getStackTrace();
                        for (int i = 0; i < Math.min(st.length, 80); i++) System.out.println("    at " + st[i]);
                        if (st.length > 80) System.out.println("    ... " + (st.length - 80) + " more frames");
                    }
                }, "forge-game");
                worker.setDaemon(true);
                worker.start();
                worker.join(left);
                boolean capped = worker.isAlive();
                if (capped) {
                    System.out.println("[HEADLESS] wall-clock cap reached; game is INVALID for eval purposes");
                    // Marked first, so the seat's last decision names the cap (and starts no further request: audit B4).
                    LlmSpikeGui.markCapped(game);
                    game.setGameOver(GameEndReason.Draw);
            // Grace must outlast the slowest configured model's own per-request HTTP timeout
            // (LlmSpikeGui.ModelCfg.maxConfiguredTimeoutMs(), e.g. 150s for kimi's smart tier), not
            // a flat guess: the router logs "[ROUTER] ... -> asking ..." BEFORE the blocking call, so
            // if the cap fires mid-call and this join returns too soon, System.exit() below kills the
            // JVM before the reply lands and the decision's jsonl row (written after the reply, in
            // PlayerControllerLLM.evalDec()) never gets written — a defect_analyzer.py silent-drop
            // gap (log claims an ask that has no matching jsonl row). A flat 15s grace was far
            // shorter than gpt-5's real reply latencies (routinely 20-70s+) and dropped exactly one
            // decision's row in runs/improve/model-sweep-r2/gpt-5/game-216-0.log (line 265: the
            // final "play" ask, immediately followed by this cap message with no intervening
            // "replied in ...ms" line).
            // maxDecisionMs(), not maxConfiguredTimeoutMs(): a null reply sends the router into
            // its retry loop, where each further attempt gets a FULL fresh timeout. Budgeting
            // for one timeout meant a game capped on attempt 2 or 3 was killed with the ask
            // still in flight -- the silent drop this grace exists to prevent.
                    worker.join(LlmSpikeGui.ModelCfg.maxDecisionMs() + 10_000L);
                }
                long durMs = System.currentTimeMillis() - t0;

                // Shared with the GUI runner: identity-keyed GAME OVER block + machine-readable game-summary
                // JSONL line the eval/tournament drivers parse. See LlmSpikeGui.writeGameSummary.
                r.winners.add(LlmSpikeGui.writeGameSummary(game, seed, durMs, capMs, capped));
                r.games.add(game);
                r.capped |= capped;
                if (!bo3 || capped || LlmSpikeGui.gameError != null) break;
                LlmSpikeGui.MatchMemory.recordGame(game);
                if (match.isMatchOver() || r.games.size() >= match.getRules().getGamesPerMatch()) break;
            }
            if (bo3) {
                String a = System.getenv().getOrDefault("DECK_A_NAME", "Grixis Reanimator");
                String b = System.getenv().getOrDefault("DECK_B_NAME", "Mardu Energy");
                int n = r.games.size();
                LlmSpikeGui.EvalLog.write(LlmSpikeGui.MatchMemory.matchLine(LlmSpikeGui.EvalLog.lastGameLine, seed, swap,
                        r.winners, r.capped, LlmSpikeGui.MatchMemory.swapsOf(a, n), LlmSpikeGui.MatchMemory.swapsOf(b, n)));
                System.out.println("[HEADLESS] match over: " + r.winners);
            }
        } finally {
            if (bo3) LlmSpikeGui.MatchMemory.clear();
        }
        return r;
    }
}
