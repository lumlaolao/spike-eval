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
        catch (Throwable t) { System.exit(fatal(t)); }
    }

    /** What a run that threw prints, and its exit code. */
    static int fatal(Throwable t) {
        System.out.println("[HEADLESS] fatal: " + t);
        t.printStackTrace(System.out);
        return 2;
    }

    private static void run() throws Exception {
        boolean jobs = PuzzleJobs.on(System.getenv("PUZZLE_JOBS"));
        if (jobs) PuzzleJobs.takeOutput();
        long capMs = LlmSpikeGui.envLong("GAME_CAP_MS", 3 * 60 * 60 * 1000L, 1);

        // PZL axis: PUZZLE=<id|path> runs one Forge puzzle instead of a match. Read BEFORE model
        // init so a typo'd id fails in a second rather than after a 30s card-script load, but
        // dispatched after, since LlmSpikePuzzle needs the card database.
        String puzzle = System.getenv("PUZZLE");
        boolean puzzleMode = puzzle != null && !puzzle.trim().isEmpty();
        // MATCH=bo3: a best-of-three match with sideboarding (design full-play #5); unset is one game, as before.
        boolean bo3 = matchMode(System.getenv("MATCH"), puzzleMode, MultiSeat.players(System.getenv()),
                System.getenv().getOrDefault("DECK_A_NAME", "Grixis Reanimator"),
                System.getenv().getOrDefault("DECK_B_NAME", "Mardu Energy"));
        // A match: one wall-clock cap for all its games, MATCH_CAP_MS or three game caps; each game also stops at the
        // game cap (playGames).
        long gameCapMs = capMs;
        if (bo3) capMs = LlmSpikeGui.envLong("MATCH_CAP_MS", capMs * 3, 1);

        System.out.println("[HEADLESS] initializing Forge model (no GUI)...");
        GuiBase.setInterface(new GuiDesktop());
        FModel.initialize(null, preferences -> {
            preferences.setPref(FPref.LOAD_CARD_SCRIPTS_LAZILY, false);
            preferences.setPref(FPref.UI_LANGUAGE, "en-US");
            return null;
        });

        if (jobs) {
            PuzzleJobs.serve(System.in);
            System.exit(0);
        }
        if (puzzleMode) {
            LlmSpikePuzzle.run(puzzle.trim());
            return; // unreachable: LlmSpikePuzzle.run always exits the JVM itself
        }

        long seed = LlmSpikeGui.applySeed(); // AFTER model init so nothing reseeds behind us
        EvalLog.init(seed);
        List<RegisteredPlayer> players = LlmSpikeGui.buildPlayers();

        // Constructed as before, or Commander (GAME_FORMAT=commander); more seats with PLAYERS (MultiSeat).
        GameRules rules = MultiSeat.rules(MultiSeat.commander(System.getenv()));
        if (bo3) matchRules(rules);
        Match match = new Match(rules, players, "LlmHeadless");
        playGames(match, seed, capMs, gameCapMs, bo3, "1".equals(System.getenv("SWAP_SEATS")));
        System.exit(LlmSpikeGui.gameError == null ? 0 : 3); // bridges hold non-daemon subprocess pipes; exit explicitly
    }

    /** MATCH: unset or blank is one game; "bo3" a best-of-three match; anything else, or bo3 with the puzzle runner,
     *  more than two players or two seats with one name, ends the JVM with a plain message (exit 2). */
    /** Why a set MATCH cannot run, or null. Two seats with one name are refused: the match memory and the game line
     *  tell the seats apart by name (MatchMemory, writeGameSummary), so their memories would merge. */
    static String matchRefusal(String match, boolean puzzleMode, int players, String nameA, String nameB) {
        return !"bo3".equals(match.trim()) ? "MATCH=" + match + " is not known; the only value is bo3 (or unset for one game)"
                : puzzleMode ? "MATCH=bo3 is a match of games; the puzzle runner (PUZZLE) plays one puzzle"
                : players > 2 ? "MATCH=bo3 is a two-player match; PLAYERS=" + players + " is not supported"
                : nameA != null && nameA.equals(nameB) ? "MATCH=bo3 tells the seats apart by name; DECK_A_NAME and DECK_B_NAME "
                        + "are both '" + nameA + "': give them different names" : null;
    }

    static boolean matchMode(String match, boolean puzzleMode, int players, String nameA, String nameB) {
        if (match == null || match.trim().isEmpty()) return false;
        String why = matchRefusal(match, puzzleMode, players, nameA, nameB);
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

    /** Plays one game, or (bo3) games until the match is over, under one wall-clock cap of {@code capMs} (a match's
     *  game also stops at {@code gameCapMs}, the game line's game_cap_ms; the match line's match_cap_ms is capMs). Each game
     *  writes its game line; a match then writes its match line (MatchMemory.matchLine). A capped or
     *  crashed game ends the match (INVALID, as a capped game is). Draws count for no one: after three games with no
     *  player at two wins the match ends with no winner. */
    static Played playGames(Match match, long seed, long capMs, boolean bo3, boolean swap) throws InterruptedException {
        return playGames(match, seed, capMs, capMs, bo3, swap);
    }

    static Played playGames(Match match, long seed, long capMs, long gameCapMs, boolean bo3, boolean swap) throws InterruptedException {
        Played r = new Played();
        long matchStart = System.currentTimeMillis();
        if (bo3) MatchMemory.start(seed + "-" + (swap ? 1 : 0), capMs);
        try {
            while (true) {
                if (bo3) {
                    if (!r.games.isEmpty()) MatchMemory.resetForNextGame();
                    MatchMemory.gameNo = r.games.size() + 1;
                    // Where each game of the match starts in its one log, before the game's first ask (its sideboard
                    // ask included): defect_analyzer reconciles the log's asks with each game's rows by it.
                    System.out.println("[MATCH] game " + MatchMemory.gameNo + " of "
                            + match.getRules().getGamesPerMatch() + " starts (match " + MatchMemory.matchId + ")");
                }
                final Game game = match.createGame();
                if (!bo3 && MultiSeat.placed(System.getenv())) MultiSeat.places = new MultiSeat.Places(game);

                long t0 = System.currentTimeMillis();
                // A match's game stops at the game cap or at what is left of the match cap, whichever comes first.
                long left = Math.max(1, Math.min(bo3 ? gameCapMs : capMs, capMs - (t0 - matchStart)));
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
            // (ModelCfg.maxConfiguredTimeoutMs(), e.g. 150s for kimi's smart tier), not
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
                    worker.join(ModelCfg.maxDecisionMs() + 10_000L);
                }
                long durMs = System.currentTimeMillis() - t0;

                // Shared with the GUI runner: identity-keyed GAME OVER block + machine-readable game-summary
                // JSONL line the eval/tournament drivers parse. See LlmSpikeGui.writeGameSummary.
                r.winners.add(LlmSpikeGui.writeGameSummary(game, seed, durMs, bo3 ? gameCapMs : capMs, capped));
                r.games.add(game);
                r.capped |= capped;
                if (!bo3 || capped || LlmSpikeGui.gameError != null) break;
                MatchMemory.recordGame(game);
                if (match.isMatchOver() || r.games.size() >= match.getRules().getGamesPerMatch()) break;
            }
            if (bo3) {
                String a = System.getenv().getOrDefault("DECK_A_NAME", "Grixis Reanimator");
                String b = System.getenv().getOrDefault("DECK_B_NAME", "Mardu Energy");
                int n = r.games.size();
                EvalLog.write(MatchMemory.matchLine(EvalLog.lastGameLine, seed, swap,
                        r.winners, r.capped, MatchMemory.swapsOf(a, n), MatchMemory.swapsOf(b, n)));
                System.out.println("[HEADLESS] match over: " + r.winners);
            }
        } finally {
            if (bo3) MatchMemory.clear();
        }
        return r;
    }
}
