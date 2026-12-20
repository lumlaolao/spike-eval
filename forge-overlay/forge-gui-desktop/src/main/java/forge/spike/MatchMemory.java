package forge.spike;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import forge.LobbyPlayer;
import forge.game.Game;
import forge.game.player.Player;

import static forge.spike.LlmSpikeGui.*;

/** A best-of-three match (MATCH=bo3; design full-play #5, LlmSpikeHeadless.playMatch): which game of the match
 *  is being played, and the short match memory a seat is shown at the start of games 2 and 3 and in its sideboard
 *  ask. Only this carries across games on purpose: each earlier game's result (who won, on which turn, how the
 *  loser lost) and the opponent cards each seat saw (SeatObservation.seenOpponentNames: only what was revealed to
 *  that seat). No plan and no hidden state carry. {@link #gameNo} 0 is a single game: no match field anywhere. */
final class MatchMemory {
    static volatile int gameNo = 0;
    static volatile String matchId = null;
    /** Per finished game: {winner's identity name or null, turn, loser's identity name or null, how it lost}. */
    static final List<String[]> results = java.util.Collections.synchronizedList(new ArrayList<>());
    /** Per seat identity: the opponent card names it saw in earlier games, in first-seen order. */
    static final Map<String, java.util.LinkedHashSet<String>> seen = new ConcurrentHashMap<>();
    /** Per seat identity: the cards swapped in before each game (0 for game 1 and for no change). */
    static final Map<String, List<Integer>> swaps = new ConcurrentHashMap<>();

    /** The match's wall-clock cap (MATCH_CAP_MS), stamped as match_cap_ms on its game lines and its match line. */
    static volatile long capMs = 0;

    static synchronized void start(String id, long cap) {
        clear();
        matchId = id;
        capMs = cap;
        gameNo = 1;
    }
    static synchronized void clear() {
        gameNo = 0; matchId = null; capMs = 0; results.clear(); seen.clear(); swaps.clear();
    }
    /** The game line's additive match fields; "" for a single game. */
    static String gameLineFields() {
        if (gameNo <= 0) return "";
        return ",\"match_id\":\"" + jsonEscape(String.valueOf(matchId)) + "\",\"game_no\":" + gameNo + ",\"match\":\"bo3\""
                + ",\"match_cap_ms\":" + capMs;
    }
    /** The cards a seat swapped in before the current game (the sideboard ask). */
    static void noteSwaps(String seat, int n) {
        if (gameNo <= 0) return;
        List<Integer> l = swaps.computeIfAbsent(seat, k -> java.util.Collections.synchronizedList(new ArrayList<>()));
        while (l.size() < gameNo - 1) l.add(0);
        if (l.size() == gameNo - 1) l.add(n); else l.set(gameNo - 1, n);
    }
    /** Per game played so far, the cards {@code seat} swapped in ([0, n, m]). */
    static List<Integer> swapsOf(String seat, int games) {
        List<Integer> out = new ArrayList<>();
        List<Integer> l = swaps.getOrDefault(seat, java.util.Collections.emptyList());
        for (int i = 0; i < games; i++) out.add(i < l.size() ? l.get(i) : 0);
        return out;
    }
    /** After a game: its result, and the opponent cards each model seat's observation saw. */
    static void recordGame(Game g) {
        String winner = null; int turn = -1;
        List<String> lost = new ArrayList<>();   // name, reason, for every player who lost (a draw has several)
        try {
            if (g.getOutcome() != null) {
                turn = g.getOutcome().getLastTurnNumber();
                LobbyPlayer w = g.getOutcome().getWinningLobbyPlayer();
                winner = w == null ? null : w.getName();
            }
            for (Player pl : g.getRegisteredPlayers()) {
                String name = pl.getLobbyPlayer() == null ? pl.getName() : pl.getLobbyPlayer().getName();
                if (pl.getOutcome() != null && pl.getOutcome().lossState != null) {
                    lost.add(name);
                    lost.add(lossWords(pl.getOutcome().lossState));
                }
                if (pl.getController() instanceof PlayerControllerLLM) {
                    SeatObservation o = ((PlayerControllerLLM) pl.getController()).observer();
                    if (o != null) seen.computeIfAbsent(name, k -> new java.util.LinkedHashSet<>()).addAll(o.seenOpponentNames());
                }
            }
        } catch (RuntimeException e) { Swallow.note("LlmSpikeGui.MatchMemory.recordGame#1", e); }
        List<String> row = new ArrayList<>(java.util.Arrays.asList(winner, String.valueOf(turn)));
        row.addAll(lost);
        results.add(row.toArray(new String[0]));
    }
    static String lossWords(forge.game.player.GameLossReason r) {
        switch (r) {
            case Conceded: return "conceded";
            case LifeReachedZero: return "life reached 0";
            case Milled: return "had to draw from an empty library";
            case Poisoned: return "ten poison counters";
            case CommanderDamage: return "commander damage";
            case SpellEffect: case OpponentWon: return "a card's effect";
            default: return r.name();
        }
    }
    /** The match so far as {@code seat} is shown it; "" before any game has finished. */
    static String text(String seat) {
        List<String[]> rs;
        synchronized (results) { rs = new ArrayList<>(results); }
        if (rs.isEmpty()) return "";
        StringBuilder b = new StringBuilder("MATCH SO FAR (best of three: the first player to win two games wins the match):\n");
        int mine = 0, theirs = 0;
        boolean faithful = PlayerControllerLLM.profile().faithfulObservation;
        for (int i = 0; i < rs.size(); i++) {
            String[] r = rs.get(i);
            b.append("  Game ").append(i + 1).append(": ");
            if (r[0] == null) b.append("a draw");
            else if (r[0].equals(seat)) { b.append("you won"); mine++; }
            else { b.append("your opponent won"); theirs++; }
            b.append(" on turn ").append(r[1]);
            // Each loser with its reason: a draw has several (audit 10 item 6: it named the last one only). The
            // legacy profiles keep their bytes: the last loser alone.
            List<String> who = new ArrayList<>();
            for (int k = 2; k + 1 < r.length; k += 2)
                who.add((r[k].equals(seat) ? "you" : "your opponent") + ": " + r[k + 1]);
            if (!who.isEmpty() && !faithful) who = who.subList(who.size() - 1, who.size());
            if (!who.isEmpty()) b.append(" (").append(String.join("; ", who)).append(')');
            b.append(".\n");
        }
        b.append("  Games won: you ").append(mine).append(", your opponent ").append(theirs).append(".\n");
        java.util.Set<String> s = seen.get(seat);
        if (s != null && !s.isEmpty()) {
            List<String> names = new ArrayList<>(s);
            b.append("OPPONENT CARDS YOU SAW IN EARLIER GAMES (").append(names.size()).append("): ").append(String.join(", ", names)).append('\n');
        }
        return b.toString();
    }
    /** Game 1's opening sentence (faithful profiles only): the model learns it plays a best-of-three, with
     *  sideboarding between games, before the first game is decided (audit 16 item 6). */
    static final String GAME_ONE = "MATCH: this is game 1 of a best-of-three (the first player to win two games wins "
            + "the match); after each game, you may sideboard before the next.";
    /** A seat's deck framing for the current game: the match so far first, from game 2 on; game 1 of a match opens
     *  with {@link #GAME_ONE} under a faithful profile (a single game and the legacy profiles keep their bytes). */
    static String withMemory(String deckPlan, String seat) {
        String t = gameNo >= 2 ? text(seat)
                : gameNo == 1 && PlayerControllerLLM.profile().faithfulObservation ? GAME_ONE + "\n" : "";
        return t.isEmpty() ? deckPlan : t + "\n" + (deckPlan == null ? "" : deckPlan);
    }

    /** Per-game state a JVM that plays several games must start fresh: the counters, records and breakers the game
     *  line reports. The controllers (plan, yield, history, budgets, the bridge breaker's streak, the repeat state)
     *  are built again by the engine for each game (LobbyPlayerLLM.createIngamePlayer). The log stays open: one
     *  file per match. */
    static void resetForNextGame() {
        Swallow.reset();
        servedModels.clear();
        LlmSpikeGui.servedSeen.clear();
        bridgeDown.clear();
        breakerTrips.clear();
        contextLimits.clear();
        menuUnpayable.clear();
        untestedTried.clear();
        untestedPaid.clear();
        untestedHeldAsks.clear();
        payWithUsed.clear();
        payWithDropped.clear();
        PlayerControllerLLM.repeats.clear();
        PlayerControllerLLM.repeatStops.clear();
        NativeTools.DOWNGRADED.clear();
        FORK_DECISION_SEQ.set(-1);
        gameError = null;
        EvalLog.lastGameLine = null;
    }

    /** Per-game outcome keys of the game line, left out of the match line (which states its own). */
    static final java.util.Set<String> PER_GAME_KEYS = java.util.Set.of("t", "seed", "swap", "winner", "turns",
            "win_condition", "conceded_a", "conceded_b", "duration_ms", "capped", "game_error",
            "bridge_down_decisions_a", "bridge_down_decisions_b", "circuit_breaker_trips_a", "circuit_breaker_trips_b",
            "context_limit_decisions_a", "context_limit_decisions_b", "menu_unpayable_a", "menu_unpayable_b",
            "untested_tried_a", "untested_tried_b", "untested_paid_a", "untested_paid_b",
            "untested_held_asks_a", "untested_held_asks_b",
            "pay_with_used_a", "pay_with_used_b", "pay_with_dropped_a", "pay_with_dropped_b", "repeats_a", "repeats_b",
            "repeat_stops_a", "repeat_stops_b", "swallowed", "swallowed_sites", "match_id", "game_no", "match");

    /** The match line: the match's result, then the condition fields of the last game line (the same builder,
     *  writeGameSummary, so the two cannot drift) without its per-game outcome keys. */
    static String matchLine(String lastGameLine, long seed, boolean swap, List<String> gameWinners, boolean capped,
                            List<Integer> swapsA, List<Integer> swapsB) {
        int wa = 0, wb = 0;
        for (String w : gameWinners) { if ("A".equals(w)) wa++; else if ("B".equals(w)) wb++; }
        boolean invalid = capped || gameWinners.contains("invalid");
        String winner = invalid ? null : wa >= 2 ? "A" : wb >= 2 ? "B" : null;
        com.google.gson.JsonObject o = new com.google.gson.JsonObject();
        o.addProperty("t", "match");
        o.addProperty("match", "bo3");
        o.addProperty("match_id", matchId);
        o.addProperty("seed", seed);
        o.addProperty("swap", swap);
        o.addProperty("games", gameWinners.size());
        if (winner == null) o.add("winner", com.google.gson.JsonNull.INSTANCE); else o.addProperty("winner", winner);
        o.addProperty("wins_a", wa);
        o.addProperty("wins_b", wb);
        com.google.gson.JsonArray gw = new com.google.gson.JsonArray();
        for (String w : gameWinners) gw.add(w);
        o.add("game_winners", gw);
        o.addProperty("capped", capped);
        com.google.gson.JsonArray sa = new com.google.gson.JsonArray(), sb = new com.google.gson.JsonArray();
        for (int n : swapsA) sa.add(n);
        for (int n : swapsB) sb.add(n);
        o.add("sideboarded_a", sa);
        o.add("sideboarded_b", sb);
        if (lastGameLine != null) {
            try {
                com.google.gson.JsonObject g = com.google.gson.JsonParser.parseString(lastGameLine).getAsJsonObject();
                for (Map.Entry<String, com.google.gson.JsonElement> e : g.entrySet())
                    if (!PER_GAME_KEYS.contains(e.getKey()) && !o.has(e.getKey())) o.add(e.getKey(), e.getValue());
            } catch (RuntimeException e) { Swallow.note("LlmSpikeGui.MatchMemory.matchLine#1", e); }
        }
        return o.toString();
    }
}
