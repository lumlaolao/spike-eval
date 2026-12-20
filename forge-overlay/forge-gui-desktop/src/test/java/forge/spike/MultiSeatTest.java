package forge.spike;

import java.io.File;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.testng.Assert;
import org.testng.SkipException;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import forge.deck.Deck;
import forge.game.Game;
import forge.game.GameRules;
import forge.game.GameType;
import forge.game.phase.PhaseType;
import forge.game.player.GameLossReason;
import forge.game.player.Player;
import forge.game.player.RegisteredPlayer;
import forge.localinstance.properties.ForgeConstants;

/** Games of more than two seats and Commander games (MultiSeat): the seat count, seats C and D, the Commander
 *  registration, and each seat's place on the game line. A two-seat Constructed game takes none of it. */
public class MultiSeatTest {

    @BeforeClass
    public void model() { new LineFindingProbeTest().initializeModel(); }

    private static String deck(String name) {
        String dir = System.getProperty("harness.decks.dir");
        if (dir == null) throw new SkipException("pass -Dharness.decks.dir=<repo>/eval/decks (the acceptance suite does)");
        return new File(dir, name + ".txt").getPath();
    }

    private static String precon(String file) {
        return new File(ForgeConstants.RES_DIR, "quest/commanderprecons/" + file).getPath();
    }

    private static List<RegisteredPlayer> build(Map<String, String> env) {
        new LineFindingProbeTest().initializeModel();
        LlmSpikeGui.envOverride = env;
        try {
            return LlmSpikeGui.buildPlayers();
        } finally {
            LlmSpikeGui.envOverride = null;
        }
    }

    private static Map<String, String> fourSeats() {
        Map<String, String> env = new HashMap<>();
        env.put("PLAYERS", "4");
        String[] decks = {"burn", "elves", "goblins", "infect"};
        for (int i = 0; i < 4; i++) {
            String id = MultiSeat.IDS[i];
            env.put("DECK_" + id, deck(decks[i]));
            env.put("DECK_" + id + "_NAME", decks[i]);
            env.put("CONTROLLER_" + id, "ai");
        }
        return env;
    }

    @Test
    public void twoSeatsIsTheDefaultAndTheCountIsChecked() {
        Map<String, String> env = new HashMap<>();
        Assert.assertEquals(MultiSeat.players(env), 2);
        Assert.assertFalse(MultiSeat.placed(env), "a two-seat Constructed game writes no places");
        env.put("GAME_FORMAT", "legacy");
        Assert.assertFalse(MultiSeat.placed(env));
        for (String bad : new String[] {"1", "5", "four"}) {
            env.put("PLAYERS", bad);
            try { MultiSeat.players(env); Assert.fail("PLAYERS=" + bad + " was accepted"); }
            catch (IllegalStateException e) { Assert.assertTrue(e.getMessage().contains("2 to 4"), e.getMessage()); }
        }
        env.put("PLAYERS", "2");
        env.put("GAME_FORMAT", "commander");
        Assert.assertTrue(MultiSeat.placed(env), "a two-seat Commander game writes its places");
        Assert.assertEquals(MultiSeat.rules(true).getGameType(), GameType.Commander);
        Assert.assertTrue(MultiSeat.rules(true).hasAppliedVariant(GameType.Commander));
        Assert.assertEquals(MultiSeat.rules(false).getGameType(), GameType.Constructed);
    }

    /** The Forge-window route (startGuiMatch) builds the rules headless builds: GAME_FORMAT=commander is the engine's
     *  Commander game there too, and the variants it hands HostedMatch.startMatch (which adds them to the rules)
     *  keep Commander; Constructed is what it was (Constructed rules, the Constructed variant passed). */
    @Test
    public void guiRouteRulesMatchHeadless() {
        Map<String, String> env = new HashMap<>();
        env.put("GAME_FORMAT", "commander");
        for (boolean human : new boolean[] {false, true}) {
            LlmSpikeGui.GuiMatchSetup setup = LlmSpikeGui.guiMatchSetup(env, 1, human);   // what startGuiMatch passes
            GameRules gui = setup.rules;
            Assert.assertEquals(setup.variants, EnumSet.of(GameType.Commander));
            gui.setAppliedVariants(setup.variants);   // what HostedMatch.startMatch does with them
            GameRules headless = MultiSeat.rules(true);
            Assert.assertEquals(gui.getGameType(), headless.getGameType(), "the GUI route's Commander game type");
            Assert.assertEquals(gui.getGameType(), GameType.Commander);
            Assert.assertTrue(gui.hasAppliedVariant(GameType.Commander), "Commander applied on the GUI route");
            Assert.assertTrue(gui.hasCommander(), "the command zone and commander damage follow hasCommander");
            Assert.assertFalse(gui.hasAppliedVariant(GameType.Constructed), "no Constructed variant over Commander");
            Assert.assertEquals(gui.getGamesPerMatch(), 1);
            Assert.assertEquals(gui.warnAboutAICards(), !human);
        }
        LlmSpikeGui.GuiMatchSetup plain = LlmSpikeGui.guiMatchSetup(new HashMap<>(), 3, false);
        GameRules constructed = plain.rules;
        Assert.assertEquals(constructed.getGameType(), GameType.Constructed);
        Assert.assertEquals(plain.variants, EnumSet.of(GameType.Constructed));
        constructed.setAppliedVariants(plain.variants);
        Assert.assertFalse(constructed.hasCommander());
        Assert.assertEquals(constructed.getGamesPerMatch(), 3);
    }

    /** startGuiMatch cannot run without a display, so its source is read: it must take the rules and the variant set
     *  from guiMatchSetup alone (the function guiRouteRulesMatchHeadless tests) and build neither itself, so a revert
     *  of the call site's logic fails here. The overlay source is found beside -Dharness.tooluse.json (the repo). */
    @Test
    public void startGuiMatchTakesItsRulesAndVariantsFromGuiMatchSetupOnly() throws java.io.IOException {
        String tools = System.getProperty("harness.tooluse.json");
        if (tools == null) throw new SkipException("-Dharness.tooluse.json not set");
        java.nio.file.Path repo = java.nio.file.Paths.get(tools).toAbsolutePath().getParent().getParent().getParent();
        String src = new String(java.nio.file.Files.readAllBytes(repo.resolve(
                "forge-overlay/forge-gui-desktop/src/main/java/forge/spike/LlmSpikeGui.java")), "UTF-8");
        int start = src.indexOf("private static void startGuiMatch()");
        Assert.assertTrue(start >= 0, "startGuiMatch is in LlmSpikeGui.java");
        String body = src.substring(start, src.indexOf("\n    }\n", start));
        Assert.assertTrue(body.contains("guiMatchSetup("), "startGuiMatch calls guiMatchSetup");
        Assert.assertTrue(body.contains("setup.rules, setup.variants"), "and hands HostedMatch exactly its two values");
        for (String built : new String[] {"new GameRules(", "EnumSet.of(GameType", "guiRules(", "guiVariants(",
                "MultiSeat.rules(", "setGamesPerMatch(", "setAppliedVariants("}) {
            Assert.assertFalse(body.contains(built), "startGuiMatch builds no rules or variants itself: " + built);
        }
    }

    @Test
    public void fourSeatsAreBuiltInSeatOrderEachWithItsOwnDeckAndController() {
        Map<String, String> env = fourSeats();
        env.put("CONTROLLER_C", "random");
        List<RegisteredPlayer> players = build(env);
        Assert.assertEquals(players.size(), 4);
        String[] names = {"burn", "elves", "goblins", "infect"};
        for (int i = 0; i < 4; i++) Assert.assertEquals(players.get(i).getPlayer().getName(), names[i]);
        Assert.assertEquals(players.get(2).getPlayer().getClass(), LobbyPlayerLLM.class, "seat C random");
        Assert.assertEquals(players.get(3).getPlayer().getClass(), forge.ai.LobbyPlayerAi.class, "seat D ai");
    }

    @Test
    public void aSeatWithoutADeckOrWithAnotherSeatsNameIsRefused() {
        Map<String, String> env = fourSeats();
        env.remove("DECK_D");
        try { build(env); Assert.fail("seat D had no deck"); }
        catch (IllegalStateException e) { Assert.assertTrue(e.getMessage().contains("DECK_D"), e.getMessage()); }
        env = fourSeats();
        env.put("DECK_C_NAME", "burn");
        try { build(env); Assert.fail("seat C took seat A's name"); }
        catch (IllegalStateException e) { Assert.assertTrue(e.getMessage().contains("DECK_C_NAME"), e.getMessage()); }
        env = fourSeats();
        env.put("SWAP_SEATS", "1");
        try { build(env); Assert.fail("a four-seat swap"); }
        catch (IllegalStateException e) { Assert.assertTrue(e.getMessage().contains("SWAP_SEATS"), e.getMessage()); }
    }

    @Test
    public void aCommanderSeatReadsAPreconAndIsRegisteredWithItsCommander() throws Exception {
        Map<String, String> env = new HashMap<>();
        env.put("GAME_FORMAT", "commander");
        env.put("DECK_A", precon("Abzan Armor [TDC] [2025].dck"));
        env.put("DECK_B", precon("Breed Lethality [C16] [2016].dck"));
        env.put("DECK_A_NAME", "Abzan Armor");
        env.put("DECK_B_NAME", "Breed Lethality");
        env.put("CONTROLLER_A", "ai");
        env.put("CONTROLLER_B", "ai");
        env.put("EVAL_OUT", TestTmp.dir("multiseat").toString());   // a deck that fails to load is refused, not replaced
        List<RegisteredPlayer> players = build(env);
        Assert.assertEquals(players.size(), 2);
        for (RegisteredPlayer rp : players) {
            Assert.assertFalse(rp.getCommanders().isEmpty(), "registered with its commander");
            Assert.assertEquals(rp.getStartingLife(), 40);
        }
        Deck noCommander = LlmSpikeGui.loadDeck("burn", deck("burn"));
        try { MultiSeat.registered(noCommander, true); Assert.fail("a deck with no commander was seated"); }
        catch (IllegalStateException e) { Assert.assertTrue(e.getMessage().contains("no commander"), e.getMessage()); }
    }

    /** Places: the winner 1, then by the reverse order of losses, each loss with its turn and reason. */
    @Test
    public void theGameLineGivesEachSeatItsPlace() {
        Game g = LineFindingProbeTest.bareGame(PhaseType.MAIN1, 4);
        Map<String, String> env = new HashMap<>();
        env.put("PLAYERS", "4");
        env.put("DECK_A_NAME", "Seat");
        env.put("DECK_B_NAME", "Rival");
        env.put("DECK_C_NAME", "Third");
        env.put("DECK_D_NAME", "Fourth");
        env.put("DECK_C", "/decks/third.dck");
        env.put("DECK_D", "/decks/fourth.dck");
        MultiSeat.Places places = new MultiSeat.Places(g);
        MultiSeat.places = places;
        try {
            List<Player> ps = g.getPlayers();
            Player rival = ps.get(1), third = ps.get(2), fourth = ps.get(3);
            fourth.loseConditionMet(GameLossReason.Milled, null);
            g.onPlayerLost(fourth);
            places.note();
            rival.loseConditionMet(GameLossReason.LifeReachedZero, null);
            g.onPlayerLost(rival);
            places.note();   // a later check: in a game the event that made the next loser comes between
            third.loseConditionMet(GameLossReason.Poisoned, null);
            g.onPlayerLost(third);
            String f = MultiSeat.gameLineFields(g, env, "Seat", false, null);
            Assert.assertTrue(f.startsWith(",\"n_players\":4,\"multi_opponent_version\":\"" + MultiSeat.VERSION + "\",\"players\":[{\"seat\":\"A\",\"name\":\"Seat\""), f);
            Assert.assertTrue(f.contains("\"seat\":\"A\",\"name\":\"Seat\",\"controller\":\"llm\",\"deck\":\"\",\"place\":1,"
                    + "\"eliminated_turn\":null,\"reason\":\"won\""), f);
            Assert.assertTrue(f.contains("\"seat\":\"D\",\"name\":\"Fourth\",\"controller\":\"ai\",\"deck\":\"fourth.dck\","
                    + "\"place\":4,\"eliminated_turn\":" + g.getPhaseHandler().getTurn() + ",\"reason\":\"Milled\""), f);
            Assert.assertTrue(f.contains("\"seat\":\"B\",\"name\":\"Rival\",\"controller\":\"llm\",\"deck\":\"\",\"place\":3,"), f);
            Assert.assertTrue(f.contains("\"reason\":\"LifeReachedZero\""), f);
            Assert.assertTrue(f.contains("\"seat\":\"C\",\"name\":\"Third\",\"controller\":\"ai\",\"deck\":\"third.dck\",\"place\":2,"), f);
            Assert.assertEquals(MultiSeat.winner(env, "Third"), "C");
            Assert.assertEquals(MultiSeat.winner(env, "Nobody"), "invalid");
            Assert.assertEquals(MultiSeat.winner(env, null), "draw");
            String draw = MultiSeat.gameLineFields(LineFindingProbeTest.bareGame(PhaseType.MAIN1, 4), env, null, true, null);
            Assert.assertTrue(draw.contains("\"place\":null,\"eliminated_turn\":null,\"reason\":\"capped\""), draw);
        } finally {
            MultiSeat.places = null;
        }
    }

    /** Audit 10 item 5: two seats at 1 life lose 1 life each to one effect ("each opponent loses 1 life") and lose in
     *  the same state-based check: they share a place (2 of 3), where the line gave them 3 and 2 by list order. */
    @Test
    public void seatsThatLoseInOneCheckShareAPlace() {
        Game g = LineFindingProbeTest.bareGame(PhaseType.MAIN1, 3);
        Map<String, String> env = new HashMap<>();
        env.put("PLAYERS", "3");
        env.put("DECK_A_NAME", "Seat");
        env.put("DECK_B_NAME", "Rival");
        env.put("DECK_C_NAME", "Third");
        MultiSeat.Places places = new MultiSeat.Places(g);
        MultiSeat.places = places;
        try {
            List<Player> ps = g.getPlayers();
            Player rival = ps.get(1), third = ps.get(2);
            rival.setLife(1, null);
            third.setLife(1, null);
            rival.loseLife(1, false, false, null);
            third.loseLife(1, false, false, null);
            g.getAction().checkGameOverCondition();
            Assert.assertEquals(g.getLostPlayers().size(), 2, "both lost in the one check");
            String f = MultiSeat.gameLineFields(g, env, "Seat", false, null);
            Assert.assertTrue(f.contains("\"name\":\"Rival\",\"controller\":\"llm\",\"deck\":\"\",\"place\":2,"), f);
            Assert.assertTrue(f.contains("\"name\":\"Third\",\"controller\":\"ai\",\"deck\":\"\",\"place\":2,"), f);
        } finally {
            MultiSeat.places = null;
        }
    }

    /** Each seat of the pod's line names its models as the two-player line does: a model seat C its own tiers, served
     *  models and effort; a seat that is not a model seat names none. */
    @Test
    public void theGameLineNamesEachModelSeatsModels() {
        Map<String, String> env = new HashMap<>();
        env.put("PLAYERS", "3");
        env.put("DECK_A_NAME", "Seat");
        env.put("DECK_B_NAME", "Rival");
        env.put("DECK_C_NAME", "Third");
        env.put("CONTROLLER_B", "ai");
        env.put("SMART_MODEL_B", "openrouter:acme/ignored");
        env.put("CONTROLLER_C", "llm");
        env.put("SMART_MODEL_C", "openrouter:acme/smart");
        env.put("FAST_MODEL_C", "openrouter:acme/fast");
        LlmSpikeGui.servedModels.put("Third/smart", "acme/smart-2026");
        try {
            String f = MultiSeat.gameLineFields(null, env, null, false, "x");
            Assert.assertTrue(f.contains("\"seat\":\"C\",\"name\":\"Third\",\"controller\":\"llm\""), f);
            Assert.assertTrue(f.contains(",\"smart\":\"openrouter:acme/smart\",\"fast\":\"openrouter:acme/fast\""
                    + ",\"served_smart\":\"acme/smart-2026\",\"served_fast\":\"unknown\""), f);
            Assert.assertTrue(f.matches(".*\"seat\":\"C\"[^}]*\"reasoning_effort\":\"[^\"]+\"[^}]*\"temperature\":\"[^\"]+\".*"), f);
            Assert.assertTrue(f.matches(".*\"seat\":\"B\"[^}]*\"smart\":\"none\",\"fast\":\"none\"[^}]*"
                    + "\"reasoning_effort\":\"n/a\",\"temperature\":\"n/a\".*"), f);
        } finally {
            LlmSpikeGui.servedModels.remove("Third/smart");
        }
    }

    /** A pod's seats C and D carry per entry what the flat `_a`/`_b` fields carry for A and B: the AI profile, the
     *  Decisions bridge's version on that lane, and the development-lane label on the Claude CLI lane; the line-level
     *  `dev_lane` (the panel and score refusals' key) is stamped for a dev-lane seat C or D too. */
    @Test
    public void aPodEntryCarriesItsSeatsProfileAndLanes() {
        Map<String, String> env = new HashMap<>();
        env.put("PLAYERS", "4");
        env.put("DECK_A_NAME", "Seat");
        env.put("DECK_B_NAME", "Rival");
        env.put("DECK_C_NAME", "Third");
        env.put("DECK_D_NAME", "Fourth");
        env.put("CONTROLLER_A", "ai");
        env.put("CONTROLLER_B", "ai");
        env.put("AI_PROFILE_B", " Reckless ");
        env.put("CONTROLLER_C", "llm");
        env.put("SMART_MODEL_C", "jev:acme/one");
        env.put("FAST_MODEL_C", "jev:acme/one");
        env.put("CONTROLLER_D", "llm");
        env.put("SMART_MODEL_D", "claude-cli:x");
        env.put("FAST_MODEL_D", "claude-cli:x");
        String f = MultiSeat.gameLineFields(null, env, null, false, "x");
        Assert.assertTrue(f.matches(".*\"seat\":\"B\"[^}]*\"ai_profile\":\"Reckless\"[^}]*}.*"), f);
        Assert.assertTrue(f.matches(".*\"seat\":\"C\"[^}]*\"ai_profile\":\"\"[^}]*}.*"), f);
        Assert.assertTrue(f.matches(".*\"seat\":\"C\"[^}]*\"decisions_bridge_version\":\""
                + java.util.regex.Pattern.quote(DecisionsBridge.condition()) + "\"[^}]*}.*"), f);
        Assert.assertTrue(f.matches(".*\"seat\":\"D\"[^}]*\"dev_lane\":\"" + ClaudeCliBridge.DEV_LANE + "\"[^}]*}.*"), f);
        for (String seat : new String[] {"A", "B", "D"})
            Assert.assertFalse(f.matches(".*\"seat\":\"" + seat + "\"[^}]*decisions_bridge_version[^}]*}.*"), seat + ": " + f);
        for (String seat : new String[] {"A", "B", "C"})
            Assert.assertFalse(f.matches(".*\"seat\":\"" + seat + "\"[^}]*dev_lane[^}]*}.*"), seat + ": " + f);
        Assert.assertTrue(MultiSeat.anyDevLane(env), "a dev-lane seat D stamps the line's dev_lane");
        env.put("CONTROLLER_D", "ai");
        Assert.assertFalse(MultiSeat.anyDevLane(env), "an ai seat D on a claude-cli: spec is no model seat");
        env.put("PLAYERS", "2");
        env.put("CONTROLLER_D", "llm");
        Assert.assertFalse(MultiSeat.anyDevLane(env), "a two-seat game reads only A and B");
        env.put("CONTROLLER_A", "llm");
        env.put("SMART_MODEL", "claude-cli:x");
        Assert.assertTrue(MultiSeat.anyDevLane(env), "seat A as the flat line read it: SMART_MODEL, controller llm");
    }

    /** Each pod entry names the plan its seat was framed with, as plan_a / plan_b do for A and B. */
    @Test
    public void aPodEntryCarriesItsSeatsPlan() {
        Map<String, String> env = fourSeats();
        env.put("DECKLIST", "0");
        env.put("PLAN_A", "plan of A");
        env.put("PLAN_C", "go \"wide\"");
        env.put("PLAN_D", "");   // the plan-free arm: an empty plan, not D's sidecar
        build(env);
        String f = MultiSeat.gameLineFields(null, env, null, false, "x");
        Assert.assertTrue(f.matches(".*\"seat\":\"A\"[^}]*\"plan\":\"plan of A\"[^}]*}.*"), f);
        Assert.assertTrue(f.matches(".*\"seat\":\"C\"[^}]*\"plan\":\"go \\\\\"wide\\\\\"\"[^}]*}.*"), f);
        Assert.assertTrue(f.matches(".*\"seat\":\"D\"[^}]*\"plan\":\"\"[^}]*}.*"), f);
    }

    /** The served model is kept as its last value (served_*), and every distinct id a label was served is recorded in
     *  order of first appearance: a label served two ids names both (served_seen_*), one id names none, and the
     *  per-game reset clears the record with servedModels. */
    @Test
    public void aLabelServedTwoModelsInOneGameNamesBoth() {
        MatchMemory.resetForNextGame();
        try {
            LlmSpikeGui.noteServed("Third/smart", "acme/smart");
            LlmSpikeGui.noteServed("Third/smart", "acme/smart-2026");
            LlmSpikeGui.noteServed("Third/smart", "acme/smart");
            LlmSpikeGui.noteServed("Third/fast", "acme/fast");
            LlmSpikeGui.noteServed("Third/fast", "acme/fast");
            Assert.assertEquals(LlmSpikeGui.servedModels.get("Third/smart"), "acme/smart", "served_* keeps the last");
            Assert.assertEquals(LlmSpikeGui.servedSeenField("served_seen_smart_a", "Third/smart"),
                    ",\"served_seen_smart_a\":[\"acme/smart\",\"acme/smart-2026\"]");
            Assert.assertEquals(LlmSpikeGui.servedSeenField("served_seen_fast_a", "Third/fast"), "", "one id: no field");
            Assert.assertEquals(LlmSpikeGui.servedSeenField("served_seen_fast_b", "Nobody/fast"), "", "none: no field");
            Map<String, String> env = new HashMap<>();
            env.put("PLAYERS", "3");
            env.put("DECK_C_NAME", "Third");
            env.put("CONTROLLER_C", "llm");
            env.put("SMART_MODEL_C", "openrouter:acme/smart");
            env.put("FAST_MODEL_C", "openrouter:acme/fast");
            String f = MultiSeat.gameLineFields(null, env, null, false, "x");
            Assert.assertTrue(f.matches(".*\"seat\":\"C\"[^}]*\"served_smart\":\"acme/smart\"[^}]*"
                    + ",\"served_seen_smart\":\\[\"acme/smart\",\"acme/smart-2026\"\\][^}]*}.*"), f);
            Assert.assertFalse(f.contains("served_seen_fast"), f);
            MatchMemory.resetForNextGame();
            Assert.assertEquals(LlmSpikeGui.servedSeenField("served_seen_smart_a", "Third/smart"), "", "the reset clears it");
        } finally {
            MatchMemory.resetForNextGame();
        }
    }
}
