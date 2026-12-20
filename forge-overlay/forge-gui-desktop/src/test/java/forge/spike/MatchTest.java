package forge.spike;

import java.io.StringWriter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import forge.ai.LobbyPlayerAi;
import forge.deck.Deck;
import forge.deck.DeckSection;
import forge.game.Game;
import forge.game.GameRules;
import forge.game.GameType;
import forge.game.Match;
import forge.game.card.Card;
import forge.game.player.Player;
import forge.game.player.RegisteredPlayer;
import forge.util.MyRandom;

import org.testng.Assert;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

/** A best-of-three match (MATCH=bo3; design full-play #5), played through the headless runner's own loop
 *  (LlmSpikeHeadless.playGames) with two scripted model seats that concede on cue, so each game is a turn or two. */
public class MatchTest {
    static final String A = "Grixis Reanimator", B = "Mardu Energy";   // writeGameSummary's default identity names

    @BeforeClass
    public void init() { new LineFindingProbeTest().initializeModel(); }

    String planA, planB;

    @BeforeMethod
    public void faithful() {
        PlayerControllerLLM.TEST_PROFILE_OVERRIDE = ContextProfile.V4_FAITHFUL;
        planA = LlmSpikeGui.lastPlanA;
        planB = LlmSpikeGui.lastPlanB;
    }

    @AfterMethod(alwaysRun = true)
    public void legacy() {
        PlayerControllerLLM.TEST_PROFILE_OVERRIDE = null;
        MatchMemory.clear();
        EvalLog.closeForTest();
        LlmSpikeGui.lastPlanA = planA;
        LlmSpikeGui.lastPlanB = planB;
    }

    /** A model on function calls: concedes at its play ask in the games listed, answers option 1 (and keep) anywhere
     *  else, and answers the sideboard ask with the swaps given for that game ("{}" when none). Records each ask's
     *  question with the game it came in. */
    static final class Scripted implements LLMBridge {
        final String name;
        final Set<Integer> concedeIn;
        final Map<Integer, String> swaps;
        final List<String> asks = new ArrayList<>();
        /** Games in which each ask first waits half a second (and the seat never concedes): a game the cap ends. */
        Set<Integer> slowIn = Set.of();
        /** Each framing the seat was given after it was built (setPreamble), with the game it came in. */
        final List<String> preambles = new ArrayList<>();
        Scripted(String name, Set<Integer> concedeIn, Map<Integer, String> swaps) {
            this.name = name; this.concedeIn = concedeIn; this.swaps = swaps;
        }
        @Override public boolean supportsNativeTools() { return true; }
        @Override public String ask(String prompt) { return "CHOICE: 1"; }
        @Override public NativeTools.Turn chat(String messagesJson, String toolsJson, boolean allowCalls) {
            String q = lastUser(messagesJson);
            int g = MatchMemory.gameNo;
            if (slowIn.contains(g)) {
                try { Thread.sleep(500); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
            asks.add(g + "|" + q);
            String args;
            if (q.contains("DECISION: Sideboard")) args = "{\"swaps\":" + swaps.getOrDefault(g, "{\"out\":[],\"in\":[]}") + "}";
            else args = concedeIn.contains(g) ? "{\"option\":1,\"keep\":true,\"concede\":true}" : "{\"option\":1,\"keep\":true}";
            List<NativeTools.Call> calls = new ArrayList<>();
            calls.add(new NativeTools.Call("c" + asks.size(), AnswerTool.NAME, args));
            return NativeTools.Turn.ofCalls(calls);
        }
        static String lastUser(String messagesJson) {
            String last = "";
            for (JsonElement e : JsonParser.parseString(messagesJson).getAsJsonArray()) {
                JsonObject m = e.getAsJsonObject();
                if ("user".equals(m.get("role").getAsString()) && m.get("content").isJsonPrimitive()) last = m.get("content").getAsString();
            }
            return last;
        }
        List<String> asksIn(int game, String containing) {
            List<String> out = new ArrayList<>();
            for (String a : asks) if (a.startsWith(game + "|") && a.contains(containing)) out.add(a);
            return out;
        }
        @Override public void setPreamble(String p) { preambles.add(MatchMemory.gameNo + "|" + p); }
        List<String> preamblesIn(int game) {
            List<String> out = new ArrayList<>();
            for (String p : preambles) if (p.startsWith(game + "|")) out.add(p);
            return out;
        }
        @Override public String getLabel() { return name; }
        @Override public String getModel() { return "fake"; }
        @Override public long getTotalMs() { return 0; }
        @Override public int getCalls() { return asks.size(); }
    }

    static final class Seat extends LobbyPlayerAi {
        final Scripted bridge;
        Seat(String name, Scripted bridge) { super(name, null); this.bridge = bridge; }
        @Override public Player createIngamePlayer(Game game, int id) {
            Player p = new Player(getName(), game, id);
            PlayerControllerLLM c = new PlayerControllerLLM(game, p, this, getName(), "", bridge, bridge, "llm");
            // As buildPlayers sets it: the plan without its deck blocks, rebuilt from each game's deck (reframe).
            c.matchBase = "STRATEGY " + getName();
            c.side = A.equals(getName()) ? "A" : "B";
            p.setFirstController(c);
            return p;
        }
    }

    static Match match(Scripted a, Scripted b, boolean bo3) {
        Deck da = new Deck("A");
        da.getMain().add("Mountain", 36);
        da.getMain().add("Plains", 4);
        da.getOrCreate(DeckSection.Sideboard).add("Island", 4);
        Deck db = new Deck("B");
        db.getMain().add("Swamp", 40);
        List<RegisteredPlayer> players = new ArrayList<>();
        players.add(new RegisteredPlayer(da).setPlayer(new Seat(A, a)));
        players.add(new RegisteredPlayer(db).setPlayer(new Seat(B, b)));
        GameRules rules = new GameRules(GameType.Constructed);
        if (bo3) LlmSpikeHeadless.matchRules(rules);
        return new Match(rules, players, "MatchTest");
    }

    /** Copies of {@code card} the seat plays with (every zone but its sideboard). */
    static int named(Game g, String seat, String card) {
        int n = 0;
        for (Player p : g.getRegisteredPlayers())
            if (p.getName().equals(seat))
                for (Card c : p.getAllCards())
                    if (c.getName().equals(card) && !c.isInZone(forge.game.zone.ZoneType.Sideboard)) n++;
        return n;
    }

    /** What {@code run} prints to System.out, still printed (a tee): the game log's lines. */
    static String printed(java.util.concurrent.Callable<?> run) throws Exception {
        java.io.PrintStream was = System.out;
        java.io.ByteArrayOutputStream got = new java.io.ByteArrayOutputStream();
        java.io.OutputStream tee = new java.io.OutputStream() {
            @Override public synchronized void write(int c) { was.write(c); got.write(c); }
            @Override public synchronized void write(byte[] b, int off, int len) { was.write(b, off, len); got.write(b, off, len); }
        };
        System.setOut(new java.io.PrintStream(tee, true, "UTF-8"));
        try { run.call(); } finally { System.setOut(was); }
        return got.toString("UTF-8");
    }

    static List<JsonObject> lines(StringWriter w, String t) {
        List<JsonObject> out = new ArrayList<>();
        for (String l : w.toString().split("\n")) {
            if (l.isEmpty()) continue;
            JsonObject o = JsonParser.parseString(l).getAsJsonObject();
            if (t.equals(o.get("t").getAsString())) out.add(o);
        }
        return out;
    }

    @Test
    public void aBestOfThreeAsksTheSideboardSwapsTheDeckAndEndsAtTwoWins() throws Exception {
        // B concedes games 1 and 3, A game 2: A wins 2-1. A swaps 4 Plains for 4 Islands before game 2, none before 3.
        Scripted a = new Scripted("a", Set.of(2), Map.of(2, "{\"out\":[{\"name\":\"Plains\",\"count\":4}],"
                + "\"in\":[{\"name\":\"Island\",\"count\":4}]}"));
        Scripted b = new Scripted("b", Set.of(1, 3), Map.of());
        StringWriter rows = new StringWriter();
        EvalLog.closeForTest();
        EvalLog.initToWriter(rows, "match.jsonl");
        MyRandom.setRandom(new java.util.Random(7));
        LlmSpikeHeadless.Played[] got = new LlmSpikeHeadless.Played[1];
        String log = printed(() -> got[0] = LlmSpikeHeadless.playGames(match(a, b, true), 7L, 600_000L, 60_000L, true, false));
        LlmSpikeHeadless.Played r = got[0];

        Assert.assertEquals(r.winners, List.of("A", "B", "A"), rows.toString());
        // The log marks where each game of the match starts (defect_analyzer reconciles its asks game by game).
        int at = -1;
        for (int n = 1; n <= 3; n++) {
            int next = log.indexOf("[MATCH] game " + n + " of 3 starts (match 7-0)\n");
            Assert.assertTrue(next > at, "game " + n + "'s marker, in order");
            at = next;
        }
        Assert.assertFalse(r.capped);
        // The sideboard ask: only before games 2 and 3, only the seat with a sideboard, with the match so far and counts.
        Assert.assertEquals(a.asksIn(1, "DECISION: Sideboard").size(), 0);
        List<String> sb2 = a.asksIn(2, "DECISION: Sideboard");
        Assert.assertEquals(sb2.size(), 1, a.asks.toString());
        String q = sb2.get(0);
        Assert.assertTrue(q.contains("MATCH SO FAR"), q);
        Assert.assertTrue(q.contains("Game 1: you won on turn "), q);
        Assert.assertTrue(q.contains("(your opponent: conceded)"), q);
        Assert.assertTrue(q.contains("YOUR MAIN DECK (40 cards):\n  36 Mountain\n  4 Plains\n"), q);
        Assert.assertTrue(q.contains("YOUR SIDEBOARD (4 cards):\n  4 Island\n"), q);
        // The sideboard's cards with their rules text, as YOUR CARDS renders a deck's.
        Deck sideOnly = new Deck("s");
        sideOnly.getMain().add("Island", 4);
        String sideText = LlmSpikeGui.cardText(sideOnly);
        Assert.assertFalse(sideText.isEmpty());
        Assert.assertTrue(q.contains("YOUR SIDEBOARD CARDS (what each card in your sideboard does):\n" + sideText), q);
        List<String> sb3 = a.asksIn(3, "DECISION: Sideboard");
        Assert.assertEquals(sb3.size(), 1);
        Assert.assertTrue(sb3.get(0).contains("Game 2: your opponent won on turn ") && sb3.get(0).contains("(you: conceded)"), sb3.get(0));
        // Game 2 sideboarded in: the swapped-out deck went to the sideboard, and game 3 keeps game 2's deck.
        Assert.assertTrue(sb3.get(0).contains("  4 Island\n") && sb3.get(0).contains("YOUR SIDEBOARD (4 cards):\n  4 Plains\n"), sb3.get(0));
        Assert.assertEquals(b.asksIn(2, "DECISION: Sideboard").size() + b.asksIn(3, "DECISION: Sideboard").size(), 0,
                "no sideboard: never asked");
        Assert.assertEquals(named(r.games.get(0), A, "Plains"), 4);
        Assert.assertEquals(named(r.games.get(0), A, "Island"), 0);
        Assert.assertEquals(named(r.games.get(1), A, "Plains"), 0);
        Assert.assertEquals(named(r.games.get(1), A, "Island"), 4);
        Assert.assertEquals(named(r.games.get(2), A, "Island"), 4);
        // Play or draw: the loser of the previous game is asked (B before game 2, A before game 3).
        Assert.assertEquals(b.asksIn(2, "You lost the previous game, so you choose.").size(), 1, b.asks.toString());
        Assert.assertEquals(a.asksIn(3, "You lost the previous game, so you choose.").size(), 1, a.asks.toString());
        // Games 2 and 3 open with the match so far in the seat's framing; game 1 does not. Game 2's framing describes
        // the deck A sideboarded for it: the swapped-in Islands with their text, no Plains.
        Assert.assertTrue(a.preamblesIn(1).isEmpty() && b.preamblesIn(1).isEmpty(), "game 1 keeps its framing");
        Assert.assertEquals(a.preamblesIn(2).size(), 1, a.preambles.toString());
        String a2 = a.preamblesIn(2).get(0);
        Assert.assertTrue(a2.contains("<your_deck>\nMATCH SO FAR") && a2.contains("STRATEGY " + A), a2);
        Assert.assertTrue(a2.contains("YOUR DECKLIST (you know your own deck's contents; only the draw order is hidden): "
                + "4x Island, 36x Mountain"), a2);
        Assert.assertTrue(a2.contains("YOUR CARDS (what each card in your deck does):\n" + sideText), a2);
        Assert.assertFalse(a2.contains("Plains"), a2);
        Assert.assertEquals(b.preamblesIn(2).size(), 1, b.preambles.toString());
        Assert.assertTrue(b.preamblesIn(2).get(0).contains("MATCH SO FAR") && b.preamblesIn(2).get(0).contains("40x Swamp"));
        Assert.assertEquals(MatchMemory.withMemory("P", A), "P", "outside games 2 and 3 the plan is as given");

        List<JsonObject> games = lines(rows, "game");
        Assert.assertEquals(games.size(), 3);
        for (int i = 0; i < 3; i++) {
            Assert.assertEquals(games.get(i).get("game_no").getAsInt(), i + 1);
            Assert.assertEquals(games.get(i).get("match_id").getAsString(), "7-0");
            Assert.assertEquals(games.get(i).get("match").getAsString(), "bo3");
            Assert.assertEquals(games.get(i).get("winner").getAsString(), List.of("A", "B", "A").get(i));
            // The match's cap, and the plain game cap each game also stops at (L3).
            Assert.assertEquals(games.get(i).get("match_cap_ms").getAsLong(), 600_000L);
            Assert.assertEquals(games.get(i).get("game_cap_ms").getAsLong(), 60_000L);
        }
        // The plan stamp of games 2 and 3 is the plan rebuilt from that game's deck.
        Assert.assertTrue(games.get(1).get("plan_a").getAsString().contains("4x Island, 36x Mountain"), games.get(1).toString());
        Assert.assertTrue(games.get(2).get("plan_a").getAsString().contains("4x Island, 36x Mountain"));
        List<JsonObject> m = lines(rows, "match");
        Assert.assertEquals(m.size(), 1);
        JsonObject ml = m.get(0);
        Assert.assertEquals(ml.get("winner").getAsString(), "A");
        Assert.assertEquals(ml.get("wins_a").getAsInt(), 2);
        Assert.assertEquals(ml.get("wins_b").getAsInt(), 1);
        Assert.assertEquals(ml.get("games").getAsInt(), 3);
        Assert.assertEquals(ml.get("seed").getAsLong(), 7L);
        Assert.assertFalse(ml.get("swap").getAsBoolean());
        Assert.assertFalse(ml.get("capped").getAsBoolean());
        Assert.assertEquals(ml.get("match_id").getAsString(), "7-0");
        Assert.assertEquals(ml.get("match_cap_ms").getAsLong(), 600_000L);
        Assert.assertEquals(ml.get("game_winners"), JsonParser.parseString("[\"A\",\"B\",\"A\"]"));
        Assert.assertEquals(ml.get("sideboarded_a"), JsonParser.parseString("[0,4,0]"));
        Assert.assertEquals(ml.get("sideboarded_b"), JsonParser.parseString("[0,0,0]"));
        // The condition fields come from the game line's own builder; its per-game outcome keys do not.
        Assert.assertEquals(ml.get("harness_epoch"), games.get(2).get("harness_epoch"));
        Assert.assertEquals(ml.get("answer_tool_version"), games.get(2).get("answer_tool_version"));
        for (String k : new String[] {"turns", "win_condition", "duration_ms", "game_no", "swallowed"})
            Assert.assertFalse(ml.has(k), k + " is per game: " + ml);
        // Decision rows carry their game; the sideboard row is one of them.
        int sideboardRows = 0;
        for (JsonObject d : lines(rows, "decision")) {
            Assert.assertTrue(d.has("game_no"), d.toString());
            if ("sideboard".equals(d.get("type").getAsString())) {
                sideboardRows++;
                Assert.assertTrue(d.get("game_no").getAsInt() >= 2);
            }
        }
        Assert.assertEquals(sideboardRows, 2);
        Assert.assertEquals(MatchMemory.gameNo, 0, "the match state is cleared after the match");
    }

    /** Audit 16 item 6: game 1 of a match was framed like a single game, so the model was not told it played a
     *  best-of-three with sideboarding to follow. Under the faithful profile game 1 opens with one sentence where
     *  later games' memory goes; a single game (gameNo 0) and the legacy profiles keep their bytes. */
    @Test
    public void gameOneOfAMatchIsAnnouncedUnderTheFaithfulProfile() {
        MatchMemory.gameNo = 0;
        Assert.assertEquals(MatchMemory.withMemory("P", A), "P", "a single game: byte-identical");
        MatchMemory.gameNo = 1;
        Assert.assertEquals(MatchMemory.withMemory("P", A), MatchMemory.GAME_ONE + "\n\nP", "as MATCH SO FAR: a blank line");
        Assert.assertTrue(MatchMemory.GAME_ONE.startsWith("MATCH: this is game 1 of a best-of-three")
                && MatchMemory.GAME_ONE.contains("you may sideboard"), MatchMemory.GAME_ONE);
        // Forge's AI never sideboards (LlmSpikeHeadless.matchRules): the sentence speaks only of the seat itself.
        Assert.assertFalse(MatchMemory.GAME_ONE.contains("each player"), MatchMemory.GAME_ONE);
        for (ContextProfile legacy : List.of(ContextProfile.V1_COMPAT, ContextProfile.V2_MEMORY, ContextProfile.V3_COMPACT)) {
            PlayerControllerLLM.TEST_PROFILE_OVERRIDE = legacy;
            Assert.assertEquals(MatchMemory.withMemory("P", A), "P", legacy + " is frozen");
        }
    }

    @Test
    public void aSingleGameWritesNoMatchField() throws Exception {
        Scripted a = new Scripted("a", Set.of(), Map.of());
        Scripted b = new Scripted("b", Set.of(0), Map.of());   // gameNo is 0 outside a match: B concedes
        StringWriter rows = new StringWriter();
        EvalLog.closeForTest();
        EvalLog.initToWriter(rows, "single.jsonl");
        MyRandom.setRandom(new java.util.Random(7));
        LlmSpikeHeadless.Played[] got = new LlmSpikeHeadless.Played[1];
        String log = printed(() -> got[0] = LlmSpikeHeadless.playGames(match(a, b, false), 7L, 600_000L, false, false));
        LlmSpikeHeadless.Played r = got[0];
        Assert.assertFalse(log.contains("[MATCH]"), "a single game prints no match marker");
        Assert.assertEquals(r.winners, List.of("A"));
        List<JsonObject> games = lines(rows, "game");
        Assert.assertEquals(games.size(), 1);
        for (String k : new String[] {"match_id", "game_no", "match"}) Assert.assertFalse(games.get(0).has(k), k);
        Assert.assertTrue(lines(rows, "match").isEmpty());
        Assert.assertFalse(lines(rows, "decision").isEmpty());
        for (JsonObject d : lines(rows, "decision")) Assert.assertFalse(d.has("game_no"), d.toString());
        for (String q : a.asks) Assert.assertFalse(q.contains("DECISION: Sideboard") || q.contains("MATCH SO FAR"), q);
    }

    /** The match cap running out in game 2 (L3, T): every game played still writes its line with the match fields, the
     *  capped game is invalid, and the match line has no winner. */
    @Test
    public void aMatchWhoseCapRunsOutInGameTwoWritesEveryLineAndNoWinner() throws Exception {
        Scripted a = new Scripted("a", Set.of(), Map.of());
        Scripted b = new Scripted("b", Set.of(1), Map.of());
        a.slowIn = Set.of(2);
        b.slowIn = Set.of(2);
        StringWriter rows = new StringWriter();
        EvalLog.closeForTest();
        EvalLog.initToWriter(rows, "capped.jsonl");
        MyRandom.setRandom(new java.util.Random(7));
        LlmSpikeHeadless.Played r = LlmSpikeHeadless.playGames(match(a, b, true), 7L, 8_000L, 60_000L, true, false);
        Assert.assertTrue(r.capped);
        Assert.assertEquals(r.winners.size(), 2, r.winners.toString());
        Assert.assertEquals(r.winners.get(0), "A");
        List<JsonObject> games = lines(rows, "game");
        Assert.assertEquals(games.size(), 2);
        for (int i = 0; i < 2; i++) {
            Assert.assertEquals(games.get(i).get("game_no").getAsInt(), i + 1);
            Assert.assertEquals(games.get(i).get("match_id").getAsString(), "7-0");
            Assert.assertEquals(games.get(i).get("match").getAsString(), "bo3");
            Assert.assertEquals(games.get(i).get("match_cap_ms").getAsLong(), 8_000L);
        }
        Assert.assertTrue(games.get(1).get("capped").getAsBoolean(), games.get(1).toString());
        List<JsonObject> m = lines(rows, "match");
        Assert.assertEquals(m.size(), 1);
        Assert.assertTrue(m.get(0).get("winner").isJsonNull(), m.get(0).toString());
        Assert.assertTrue(m.get(0).get("capped").getAsBoolean());
        Assert.assertEquals(m.get(0).get("games").getAsInt(), 2);
    }

    /** A `swaps` answer invalid twice loses the decision (T): the deck is kept, one fallback row says so, as every
     *  lost decision's does, and the match line counts no swap. */
    @Test
    public void aLostSwapsAnswerKeepsTheDeck() throws Exception {
        Scripted a = new Scripted("a", Set.of(), Map.of(2, "{\"out\":[{\"name\":\"Plains\",\"count\":4}],\"in\":[]}"));
        Scripted b = new Scripted("b", Set.of(1, 2), Map.of());
        StringWriter rows = new StringWriter();
        EvalLog.closeForTest();
        EvalLog.initToWriter(rows, "lost.jsonl");
        MyRandom.setRandom(new java.util.Random(7));
        LlmSpikeHeadless.Played r = LlmSpikeHeadless.playGames(match(a, b, true), 7L, 600_000L, 60_000L, true, false);
        Assert.assertEquals(r.winners, List.of("A", "A"));
        Assert.assertEquals(a.asksIn(2, "DECISION: Sideboard").size(), 2, "the ask and its one correction round");
        Assert.assertEquals(named(r.games.get(1), A, "Plains"), 4);
        List<JsonObject> sb = new ArrayList<>();
        for (JsonObject d : lines(rows, "decision")) if ("sideboard".equals(d.get("type").getAsString())) sb.add(d);
        Assert.assertEquals(sb.size(), 1, sb.toString());
        Assert.assertEquals(sb.get(0).get("tier").getAsString(), "auto", sb.get(0).toString());
        Assert.assertTrue(sb.get(0).toString().contains("sideboard(default)->no change"), sb.get(0).toString());
        Assert.assertEquals(lines(rows, "match").get(0).get("sideboarded_a"), JsonParser.parseString("[0,0]"));
    }

    /** Play or draw in games 2 and 3 (L2): the loser of the previous game chooses, and after a draw the engine asks the
     *  first player who did not win, who is told the game was a draw, not that they lost. */
    @Test
    public void thePlayOrDrawAskSaysWhyTheSeatChooses() {
        Assert.assertEquals(PlayerControllerLLM.startingPlayerQuestion(true, false),
                "You won the roll. Play first, or draw first?");
        Assert.assertEquals(PlayerControllerLLM.startingPlayerQuestion(false, false),
                "You lost the previous game, so you choose. Play first, or draw first?");
        Assert.assertEquals(PlayerControllerLLM.startingPlayerQuestion(false, true),
                "The previous game was a draw; you choose. Play first, or draw first?");
    }

    /** Two seats with one name would share one match memory (L5): a match refuses them. */
    @Test
    public void aMatchRefusesTwoSeatsWithOneName() {
        Assert.assertNull(LlmSpikeHeadless.matchRefusal("bo3", false, 2, "X", "Y"));
        String why = LlmSpikeHeadless.matchRefusal("bo3", false, 2, "X", "X");
        Assert.assertNotNull(why);
        Assert.assertTrue(why.contains("DECK_A_NAME") && why.contains("DECK_B_NAME"), why);
        Assert.assertTrue(LlmSpikeHeadless.matchRefusal("bo5", false, 2, "X", "Y").contains("not known"));
    }

    /** The match line's winner is null when a game was capped or no player reached two wins. */
    @Test
    public void aCappedOrUndecidedMatchHasNoWinner() {
        JsonObject capped = JsonParser.parseString(MatchMemory.matchLine(null, 1L, true, List.of("A", "invalid"),
                true, List.of(0, 0), List.of(0, 0))).getAsJsonObject();
        Assert.assertTrue(capped.get("winner").isJsonNull());
        Assert.assertTrue(capped.get("capped").getAsBoolean());
        JsonObject drawn = JsonParser.parseString(MatchMemory.matchLine(null, 1L, false, List.of("A", "B", "draw"),
                false, List.of(0, 0, 0), List.of(0, 0, 0))).getAsJsonObject();
        Assert.assertTrue(drawn.get("winner").isJsonNull());
        Assert.assertEquals(drawn.get("wins_a").getAsInt(), 1);
        JsonArray gw = drawn.getAsJsonArray("game_winners");
        Assert.assertEquals(gw.size(), 3);
    }
}
