package forge.spike;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.google.common.collect.Lists;

import org.apache.commons.lang3.tuple.ImmutablePair;

import forge.GuiDesktop;
import forge.LobbyPlayer;
import forge.StaticData;
import forge.ai.LobbyPlayerAi;
import forge.ai.PlayerControllerAi;
import forge.deck.Deck;
import forge.deck.DeckgenUtil;
import forge.game.Game;
import forge.game.GameEndReason;
import forge.game.GameRules;
import forge.game.GameStage;
import forge.game.GameType;
import forge.game.Match;
import forge.game.card.Card;
import forge.game.card.CardCollection;
import forge.game.card.CardCollectionView;
import forge.game.combat.Combat;
import forge.game.phase.PhaseType;
import forge.game.player.Player;
import forge.game.player.PlayerActionConfirmMode;
import forge.game.player.RegisteredPlayer;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;
import forge.gui.GuiBase;
import forge.item.IPaperCard;
import forge.localinstance.properties.ForgePreferences.FPref;
import forge.model.FModel;
import forge.util.ITriggerEvent;

import org.testng.Assert;
import org.testng.SkipException;
import org.testng.annotations.AfterClass;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

/**
 * CODE SPIKE (throwaway): prove that a custom PlayerController can be injected into a
 * full Forge game via the LobbyPlayer -> Player.setFirstController seam, WITHOUT forking
 * the engine, and that the engine calls it back synchronously at real decision points.
 *
 * NO LLM here on purpose. We only prove the seam. Each overridden callback bumps a
 * counter and delegates to the built-in AI so the game still plays legally.
 */
public class LlmSpikeTest {
    private static boolean initialized = false;

    @BeforeClass
    public void quickRetries() { QuickRetries.on(); }

    @AfterClass(alwaysRun = true)
    public void realRetries() { QuickRetries.off(); }

    @BeforeClass
    public void initializeModel() {
        if (initialized) return;
        GuiBase.setInterface(new GuiDesktop());
        FModel.initialize(null, preferences -> {
            preferences.setPref(FPref.LOAD_CARD_SCRIPTS_LAZILY, false);
            preferences.setPref(FPref.UI_LANGUAGE, "en-US");
            return null;
        });
        initialized = true;
    }

    /** Counters proving our controller was actually driven by the engine. */
    static final AtomicInteger cbMulligan   = new AtomicInteger();
    static final AtomicInteger cbAbility     = new AtomicInteger();
    static final AtomicInteger cbAttackers   = new AtomicInteger();
    static final AtomicInteger cbBlockers    = new AtomicInteger();
    static int maxLegalOptionsSeen = 0;

    /** Our agent's controller: extend the AI, override a few callbacks, delegate to super. */
    static class PlayerControllerLLM extends PlayerControllerAi {
        PlayerControllerLLM(Game game, Player p, LobbyPlayer lp) { super(game, p, lp); }

        @Override
        public boolean mulliganKeepHand(Player firstPlayer, int cardsToReturn) {
            cbMulligan.incrementAndGet();
            System.out.println("[LLM-SEAM] mulliganKeepHand called (hand decision at game start)");
            return super.mulliganKeepHand(firstPlayer, cardsToReturn);
        }

        @Override
        public SpellAbility getAbilityToPlay(Card hostCard, List<SpellAbility> abilities, ITriggerEvent triggerEvent) {
            int n = cbAbility.incrementAndGet();
            int legal = abilities == null ? 0 : abilities.size();
            if (legal > maxLegalOptionsSeen) maxLegalOptionsSeen = legal;
            if (n <= 5) {
                System.out.println("[LLM-SEAM] getAbilityToPlay #" + n
                        + " -> engine handed me " + legal + " pre-validated legal option(s)");
            }
            return super.getAbilityToPlay(hostCard, abilities, triggerEvent);
        }

        @Override
        public void declareAttackers(Player attacker, Combat combat) {
            cbAttackers.incrementAndGet();
            System.out.println("[LLM-SEAM] declareAttackers called (combat decision)");
            super.declareAttackers(attacker, combat);
        }

        @Override
        public void declareBlockers(Player defender, Combat combat) {
            cbBlockers.incrementAndGet();
            System.out.println("[LLM-SEAM] declareBlockers called (combat decision)");
            super.declareBlockers(defender, combat);
        }
    }

    /** LobbyPlayer whose in-game Player uses OUR controller instead of PlayerControllerAi. */
    static class LobbyPlayerLLM extends LobbyPlayerAi {
        LobbyPlayerLLM(String name) { super(name, null); }

        @Override
        public Player createIngamePlayer(Game game, int id) {
            Player p = new Player(getName(), game, id);
            p.setFirstController(new PlayerControllerLLM(game, p, this));
            return p;
        }
    }

    @Test(timeOut = 180000)
    public void injectsCustomControllerIntoFullGame() throws Exception {
        // Two random constructed decks (one call each), same generator the AI uses.
        Deck deckLLM = DeckgenUtil.getRandomColorDeck(true);
        Deck deckAI  = DeckgenUtil.getRandomColorDeck(true);

        List<RegisteredPlayer> players = Lists.newArrayList();
        players.add(new RegisteredPlayer(deckLLM).setPlayer(new LobbyPlayerLLM("LLM-Agent")));   // seat 0: our controller
        players.add(new RegisteredPlayer(deckAI).setPlayer(new LobbyPlayerAi("Forge-AI", null))); // seat 1: built-in AI

        GameRules rules = new GameRules(GameType.Constructed);
        Match match = new Match(rules, players, "LlmSpike");
        final Game game = match.createGame();

        // Run the full game on a worker thread with a hard cap so a durdle can't hang the test.
        Thread worker = new Thread(() -> {
            try {
                match.startGame(game);
            } catch (Throwable t) {
                System.out.println("[LLM-SEAM] game thread threw: " + t);
            }
        }, "forge-game");
        worker.start();
        worker.join(150000);
        if (worker.isAlive()) {
            System.out.println("[LLM-SEAM] game exceeded cap; ending as draw");
            game.setGameOver(GameEndReason.Draw);
            worker.join(10000);
        }

        System.out.println("========== SPIKE RESULT ==========");
        System.out.println("mulliganKeepHand calls : " + cbMulligan.get());
        System.out.println("getAbilityToPlay calls : " + cbAbility.get());
        System.out.println("declareAttackers calls : " + cbAttackers.get());
        System.out.println("declareBlockers calls  : " + cbBlockers.get());
        System.out.println("max legal options in one getAbilityToPlay : " + maxLegalOptionsSeen);
        System.out.println("game over? " + game.isGameOver()
                + "  outcome: " + (game.getOutcome() == null ? "n/a" : game.getOutcome().toString()));
        System.out.println("==================================");

        // The proof: our injected controller was actually driven by the engine.
        int total = cbMulligan.get() + cbAbility.get() + cbAttackers.get() + cbBlockers.get();
        Assert.assertTrue(total > 0,
                "Custom PlayerController was never called -> injection seam does NOT work");
    }

    // ================================================================================
    // Parser hardening (HARNESS-ANALYSIS.md Infra-4): parseTagNumber/lastSegment must survive
    // markdown wrapping, missing/alternate separators, an "Answer:" synonym, trailing prose, and
    // PLAN co-mingling, while still preserving last-occurrence-wins semantics. These call the real
    // package-private static helpers on forge.spike.LlmSpikeGui.PlayerControllerLLM directly — no
    // bridge/instance needed, since the parsers are pure string functions.
    // ================================================================================

    @Test
    public void parseTagNumber_aLaterTagFollowedByWordsIsNotAnAnswer() {
        // runs/compare one-tier seed 82 T11: "CHOICE: 4", then degenerate text with "Final Answer: ..." and a 3.
        String reply = "Pass and hold Swords.\nCHOICE: 4\n\nNeed one short: \"Final Answer: \"NCAA: 3 \"Saab: \"Rio:";
        Assert.assertEquals(LlmSpikeGui.PlayerControllerLLM.parseTagNumber(reply, "CHOICE:"), 4);
        Assert.assertEquals(LlmSpikeGui.PlayerControllerLLM.parseTagNumber("Final answer: 2", "CHOICE:"), 2);
        Assert.assertEquals(LlmSpikeGui.PlayerControllerLLM.parseTagNumber("CHOICE: I keep thinking about option 3 and", "CHOICE:"), -1);
    }

    @Test
    public void parseTagNumber_markdownBold() {
        Assert.assertEquals(LlmSpikeGui.PlayerControllerLLM.parseTagNumber("**CHOICE: 3**", "CHOICE:"), 3);
    }

    @Test
    public void parseTagNumber_codeFence() {
        Assert.assertEquals(LlmSpikeGui.PlayerControllerLLM.parseTagNumber("```\nCHOICE: 4\n```", "CHOICE:"), 4);
    }

    @Test
    public void parseTagNumber_inlineCodeSpan() {
        Assert.assertEquals(LlmSpikeGui.PlayerControllerLLM.parseTagNumber("My pick: `CHOICE: 5`", "CHOICE:"), 5);
    }

    // ---- disambiguate(): repeated menu labels get " #N" ordinals; unique menus pass through ----

    @Test
    public void disambiguate_noDuplicates_returnsSameListUnchanged() {
        List<String> in = Lists.newArrayList("CAST Bolt", "PLAY LAND Mountain", "PASS (do nothing)");
        // The contract is "UNCHANGED unless a label repeats" — same list identity, no copy, so
        // the no-dup fast path can never perturb byte-identical teacher/student menus.
        Assert.assertSame(LlmSpikeGui.PlayerControllerLLM.disambiguate(in), in);
    }

    @Test
    public void disambiguate_repeatsGetOrdinals_uniqueEntriesUntouched() {
        List<String> out = LlmSpikeGui.PlayerControllerLLM.disambiguate(Lists.newArrayList(
                "CAST Wasteland [{T}, Sacrifice CARDNAME: ...]",
                "CAST Wasteland [{T}, Sacrifice CARDNAME: ...]",
                "PASS (do nothing)"));
        Assert.assertEquals(out, Lists.newArrayList(
                "CAST Wasteland [{T}, Sacrifice CARDNAME: ...] #1",
                "CAST Wasteland [{T}, Sacrifice CARDNAME: ...] #2",
                "PASS (do nothing)"));
    }

    @Test
    public void disambiguate_multipleGroupsAndTriples_occurrenceOrder() {
        List<String> out = LlmSpikeGui.PlayerControllerLLM.disambiguate(
                Lists.newArrayList("A", "B", "A", "C", "A", "B"));
        Assert.assertEquals(out, Lists.newArrayList("A #1", "B #1", "A #2", "C", "A #3", "B #2"));
    }

    @Test
    public void disambiguate_idempotent() {
        // Applied at both prompt builders AND log choke points (evalDec/emit), so double
        // application on an already-suffixed list must be a no-op.
        List<String> once = LlmSpikeGui.PlayerControllerLLM.disambiguate(Lists.newArrayList(
                "Griselbrand (7/7)", "Griselbrand (7/7)", "Unmask", "Unmask"));
        Assert.assertEquals(LlmSpikeGui.PlayerControllerLLM.disambiguate(once), once);
    }

    @Test
    public void parseTagNumber_dashSeparator() {
        Assert.assertEquals(LlmSpikeGui.PlayerControllerLLM.parseTagNumber("CHOICE - 5", "CHOICE:"), 5);
    }

    @Test
    public void parseTagNumber_noSeparator() {
        Assert.assertEquals(LlmSpikeGui.PlayerControllerLLM.parseTagNumber("CHOICE 6", "CHOICE:"), 6);
    }

    @Test
    public void parseTagNumber_answerSynonym() {
        String reply = "I think the aggressive line is best here.\nAnswer: 7";
        Assert.assertEquals(LlmSpikeGui.PlayerControllerLLM.parseTagNumber(reply, "CHOICE:"), 7);
    }

    @Test
    public void parseTagNumber_answerSynonymRequiresColon() {
        // "answer" as an ordinary English word (no colon) must NOT be mistaken for the ANSWER: tag —
        // only the literal CHOICE: line should be matched here.
        String reply = "CHOICE: 8\nI am confident in this answer overall.";
        Assert.assertEquals(LlmSpikeGui.PlayerControllerLLM.parseTagNumber(reply, "CHOICE:"), 8);
    }

    @Test
    public void parseTagNumber_trailingProseAfterNumber() {
        Assert.assertEquals(LlmSpikeGui.PlayerControllerLLM.parseTagNumber("CHOICE: 8 (this is my final answer)", "CHOICE:"), 8);
    }

    @Test
    public void parseTagNumber_planComingledWithChoice() {
        // A numeral inside a co-mingled PLAN line ("play 2 lands") must not be picked up instead of
        // the real CHOICE tag that follows it.
        String reply = "PLAN: play 2 lands then attack with everything.\nCHOICE: 9";
        Assert.assertEquals(LlmSpikeGui.PlayerControllerLLM.parseTagNumber(reply, "CHOICE:"), 9);
    }

    @Test
    public void parseTagNumber_degenerateRepetitionLastWins() {
        StringBuilder reply = new StringBuilder();
        for (int i = 0; i < 157; i++) reply.append("CHOICE: 1\n");
        reply.append("CHOICE: 2");
        Assert.assertEquals(LlmSpikeGui.PlayerControllerLLM.parseTagNumber(reply.toString(), "CHOICE:"), 2,
                "last occurrence must win even after 157 identical repeats (QF-1 degenerate-generation case)");
    }

    @Test
    public void parseTagNumber_lastOccurrenceWinsAcrossSynonyms() {
        // CHOICE: appears first, the model's actual final line uses the ANSWER: synonym instead —
        // the LATER line (by position in the reply), not the primary tag, must win.
        String reply = "CHOICE: 2\nOn reflection, Answer: 5";
        Assert.assertEquals(LlmSpikeGui.PlayerControllerLLM.parseTagNumber(reply, "CHOICE:"), 5);
    }

    @Test
    public void parseTagNumber_unparseableStillReturnsMinusOne() {
        Assert.assertEquals(LlmSpikeGui.PlayerControllerLLM.parseTagNumber("I don't know what to do here.", "CHOICE:"), -1);
    }

    @Test
    public void picksSegment_markdownAndFlexibleSeparatorVariants() {
        // Mirrors decideMany's own extraction (Pattern "\\d+" over the PICKS: segment) against inputs
        // hardened per Infra-4: markdown-wrapped, dash separator, and no separator at all.
        Assert.assertEquals(extractPicks("**PICKS: 1, 3, 4**"), List.of(1, 3, 4));
        Assert.assertEquals(extractPicks("PICKS - 2,5"), List.of(2, 5));
        Assert.assertEquals(extractPicks("Reasoning first.\nPICKS 1 2 3"), List.of(1, 2, 3));
    }

    @Test
    public void blocksSegment_markdownWrapped() {
        String reply = "**BLOCKS: Wall of Omens->Goblin Guide**";
        String line = LlmSpikeGui.PlayerControllerLLM.lastSegment(reply, "BLOCKS:");
        Assert.assertNotNull(line);
        Assert.assertTrue(line.trim().startsWith("Wall of Omens->Goblin Guide"),
                "markdown wrapping must not defeat the BLOCKS: tag match, got: " + line);
    }

    // Observability (HARNESS-ANALYSIS.md C5/D3/C6/C7; proposal Infra 6): cap() is the helper backing
    // jsonl's new additive first_failed_reply field — it must truncate long diagnostic snippets to
    // a bounded size without throwing on null/short input, since it runs on the "first" of possibly
    // several dead replies whose length is otherwise unbounded.

    @Test
    public void cap_truncatesLongStringToExactLength() {
        String s = "x".repeat(600);
        String capped = LlmSpikeGui.PlayerControllerLLM.cap(s, 500);
        Assert.assertEquals(capped.length(), 500);
        Assert.assertEquals(capped, "x".repeat(500));
    }

    @Test
    public void cap_leavesShortOrNullStringUnchanged() {
        Assert.assertEquals(LlmSpikeGui.PlayerControllerLLM.cap("short reply", 500), "short reply");
        Assert.assertNull(LlmSpikeGui.PlayerControllerLLM.cap(null, 500));
        // exactly-at-the-limit must NOT be truncated (off-by-one guard)
        String exact = "y".repeat(500);
        Assert.assertEquals(LlmSpikeGui.PlayerControllerLLM.cap(exact, 500), exact);
    }

    /** Test-local replica of decideMany's PICKS number extraction, exercised against the same
     *  hardened lastSegment() the production path uses. */
    private static List<Integer> extractPicks(String reply) {
        String seg = LlmSpikeGui.PlayerControllerLLM.lastSegment(reply, "PICKS:");
        Assert.assertNotNull(seg, "PICKS: tag not found in: " + reply);
        List<Integer> out = Lists.newArrayList();
        Matcher m = Pattern.compile("\\d+").matcher(seg);
        while (m.find()) out.add(Integer.parseInt(m.group()));
        return out;
    }

    // ================================================================================
    // Fix round A (bridge internals, HARNESS-ANALYSIS.md F2 + the truncation-retry ordering bug
    // documented in ModelCfg's class javadoc): isNonAnswer/looksLikeDecisionTag/
    // collapseDegenerateRepetition are the pure predicates OpenRouterBridge.ask() now consults, in
    // order, to decide truncation-retry vs. bridge-down vs. degenerate-reply collapse. They're plain
    // static string functions, so exercised directly here rather than through a live HTTP bridge.
    // ================================================================================

    @Test
    public void extractJsonString_compactAndSpacedJsonBothParse() {
        // OpenRouter emits compact JSON ("content":"..."), OpenAI-compatible local servers
        // (mlx_lm.server / Python json.dumps) emit spaced JSON ("content": "..."). The old
        // exact-substring match missed the spaced form entirely -> content=null -> every local-server
        // reply mislabeled a non-answer (2026-07-22 stage-1 student eval: 30 games, 0 model calls).
        String compact = "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"CHOICE: 2\"},\"finish_reason\":\"stop\"}]}";
        String spaced = "{\"choices\": [{\"message\": {\"role\": \"assistant\", \"content\": \"CHOICE: 2\"}, \"finish_reason\": \"stop\"}]}";
        Assert.assertEquals(LlmSpikeGui.extractJsonString(compact, "\"content\":\""), "CHOICE: 2");
        Assert.assertEquals(LlmSpikeGui.extractJsonString(spaced, "\"content\":\""), "CHOICE: 2");
        Assert.assertEquals(LlmSpikeGui.extractJsonString(spaced, "\"finish_reason\":\""), "stop");
        // A non-string value (reasoning-only reply with "content": null) must return null -> the
        // honest bridge-down path, not the string "null".
        String nullContent = "{\"choices\": [{\"message\": {\"role\": \"assistant\", \"content\": null}}]}";
        Assert.assertNull(LlmSpikeGui.extractJsonString(nullContent, "\"content\":\""));
        Assert.assertNull(LlmSpikeGui.extractJsonString(compact, "\"absent_key\":\""));
    }

    // ================================================================================
    // Resolved model identity (2026-07-26). The configured spec is not an identity: an alias like
    // "openrouter:default_model" is resolved server-side, so runs/stage1-student-eval and
    // runs/stage2-student-eval carry identical provenance despite having been played by different
    // adapters. extractServedModel reads what the endpoint says answered, for the game line.
    // ================================================================================

    @Test
    public void extractServedModel_readsTopLevelModelField() {
        String compact = "{\"id\":\"chatcmpl-1\",\"object\":\"chat.completion\",\"created\":1,"
                + "\"model\":\"student-stage2\",\"choices\":[{\"message\":{\"content\":\"CHOICE: 2\"}}]}";
        String spaced = "{\"id\": \"chatcmpl-1\", \"model\": \"mlx-community/adapter-v2\", "
                + "\"choices\": [{\"message\": {\"content\": \"CHOICE: 2\"}}]}";
        Assert.assertEquals(LlmSpikeGui.extractServedModel(compact), "student-stage2");
        Assert.assertEquals(LlmSpikeGui.extractServedModel(spaced), "mlx-community/adapter-v2");
    }

    /** Luna calls stalled for minutes with ordinary-sized answers; which provider served each call was not
     *  recorded, and OpenRouter's default routing weighs price. Requests now ask for the lowest-latency
     *  endpoint unless OPENROUTER_PROVIDER_SORT says otherwise, and each row names the provider. */
    @Test
    public void openRouterRoutesByLatencyAndRecordsTheProvider() {
        Assert.assertEquals(LlmSpikeGui.OpenRouterBridge.providerSort(null), "latency");
        Assert.assertEquals(LlmSpikeGui.OpenRouterBridge.providerSort(" Throughput "), "throughput");
        Assert.assertEquals(LlmSpikeGui.OpenRouterBridge.providerSort("default"), "", "default sends no preference");
        String body = "{\"id\":\"gen-1\",\"provider\":\"Azure\",\"model\":\"openai/gpt-6-luna\","
                + "\"choices\":[{\"message\":{\"content\":\"\\\"provider\\\":\\\"Fake\\\"\"}}]}";
        Assert.assertEquals(LlmSpikeGui.extractServedProvider(body), "Azure");
        Assert.assertNull(LlmSpikeGui.extractServedProvider("{\"choices\":[]}"));
    }

    @Test
    public void extractServedModel_completionTextCannotMasqueradeAsTheModelId() {
        // The failure this guard exists for: a reply that happens to contain the literal
        // "model":" would otherwise be read as the served model and mislabel the entire run,
        // silently, in the field that decides which checkpoint owns the win rate. Only the body
        // BEFORE "choices" is searched, so the completion text can never win.
        String noModelField = "{\"id\":\"chatcmpl-1\",\"choices\":[{\"message\":{\"content\":"
                + "\"I would set \\\"model\\\":\\\"gpt-9\\\" here\"}}]}";
        Assert.assertNull(LlmSpikeGui.extractServedModel(noModelField));

        String realFieldWins = "{\"model\":\"real-checkpoint\",\"choices\":[{\"message\":{\"content\":"
                + "\"I would set \\\"model\\\":\\\"gpt-9\\\" here\"}}]}";
        Assert.assertEquals(LlmSpikeGui.extractServedModel(realFieldWins), "real-checkpoint");
    }

    @Test
    public void extractServedModel_absentOrEmptyYieldsNullNotAGuess() {
        // null -> the game line records "unknown". An endpoint that names nothing must leave the
        // run honestly unattributed rather than inheriting the alias we asked for.
        Assert.assertNull(LlmSpikeGui.extractServedModel(null));
        Assert.assertNull(LlmSpikeGui.extractServedModel("{\"choices\":[]}"));
        Assert.assertNull(LlmSpikeGui.extractServedModel("{\"model\":\"\",\"choices\":[]}"));
        Assert.assertNull(LlmSpikeGui.extractServedModel("not json at all"));
    }

    @Test
    public void resolvedTemperature_distinguishesUnsetFromZero() {
        // "default" (field omitted from the request body) and an explicit 0.0 are different
        // configurations; collapsing them would make two different runs look identical.
        Assert.assertEquals(LlmSpikeGui.resolvedTemperature("haiku"), "n/a");
        Assert.assertEquals(LlmSpikeGui.resolvedTemperature(null), "n/a");
        String t = LlmSpikeGui.resolvedTemperature("openrouter:some/unknown-model");
        Assert.assertTrue(t.equals("default") || t.matches("-?\\d+(\\.\\d+)?"),
                "expected 'default' or a number, got: " + t);
    }

    /**
     * REPLACES modelCfgSha_isBuiltinWhenNoOverrideIsSet (2026-09-01), which pinned the literal
     * "builtin" for every run without an OPENROUTER_MODEL_CFG override -- i.e. for essentially every
     * artifact on disk. That made the field useless as provenance: the built-in per-model timeouts
     * and token caps were never hashed, so changing one moved no sha and left every prior run
     * indistinguishable from every later one. The old test was not wrong about the code; it faithfully
     * pinned a contract that shouldn't have existed. modelCfgSha() now hashes the EFFECTIVE table.
     * See ContextProfileTest for the full-coverage assertions.
     */
    @Test
    public void modelCfgSha_hashesTheEffectiveTableNotJustTheOverride() {
        String sha = LlmSpikeGui.modelCfgSha();
        Assert.assertNotEquals(sha, "builtin",
                "the built-in table must be hashed, not skipped with a constant");
        Assert.assertTrue(sha.matches("[0-9a-f]{12}"), "expected 12 hex chars, got: " + sha);
    }

    @Test
    public void isNonAnswer_emptyOrNullIsNonAnswer() {
        // The exact content shape a fully-length-truncated reply has BEFORE any output token ever
        // came out (see OpenRouterBridge.ask(): this must stay true so the final bridge-down
        // classification still fires once truncation-retry has had its shot).
        Assert.assertTrue(LlmSpikeGui.isNonAnswer(null));
        Assert.assertTrue(LlmSpikeGui.isNonAnswer(""));
    }

    @Test
    public void isNonAnswer_knownInfraMessagesAreNonAnswers() {
        Assert.assertTrue(LlmSpikeGui.isNonAnswer("You've hit your session limit, try again later."));
        Assert.assertTrue(LlmSpikeGui.isNonAnswer("429 rate limit exceeded"));
        Assert.assertTrue(LlmSpikeGui.isNonAnswer("Unable to locate a Java Runtime"));
    }

    @Test
    public void isNonAnswer_realDecisionTextIsNotANonAnswer() {
        Assert.assertFalse(LlmSpikeGui.isNonAnswer("I will pass priority.\nCHOICE: 2"));
    }

    @Test
    public void looksLikeDecisionTag_completeChoiceTagIsRecognized() {
        Assert.assertTrue(LlmSpikeGui.looksLikeDecisionTag("Reasoning here.\nCHOICE: 3"));
        Assert.assertTrue(LlmSpikeGui.looksLikeDecisionTag("PICKS: 1, 4"));
        Assert.assertTrue(LlmSpikeGui.looksLikeDecisionTag("BLOCKS: Wall of Omens->Goblin Guide 2"));
    }

    @Test
    public void looksLikeDecisionTag_truncatedTagWithNoDigitIsNotRecognized() {
        // PARSE RE-ASK INVESTIGATION (runs/improve/iter-2, game-112 decision idx 124, model
        // gemini-3.5-flash): the model's first attempt was cut to exactly this text -- the tag
        // keyword made it out but got truncated before the number. The old bare-substring check
        // (`u.contains("CHOICE")`) treated this as "already answered" and skipped the doubled-budget
        // truncation retry that exists for precisely this case.
        String truncated = "We must pass priority to the blockers step so we can block the opponent's "
                + "attacking Voice of Victory with our Voice of Victory, preserving our last point of "
                + "life.\n\nCHOICE: ";
        Assert.assertFalse(LlmSpikeGui.looksLikeDecisionTag(truncated),
                "a CHOICE: tag with no digit after it is a truncated non-answer, not a complete decision");
    }

    @Test
    public void looksLikeDecisionTag_plainProseWithNoTagAtAllIsNotRecognized() {
        // The other 7/8 iter-2 re-asks: the model answered entirely in prose and never emitted any
        // tag keyword at all (a genuine model non-answer on the terse-format contract, not a parser
        // gap -- the controller's stern one-line re-ask prompt is the correct, already-working fix).
        // (game-112 decision idx 105, model gemini-3.5-flash's first attempt, verbatim.)
        String prose = "To survive the combat damage step at 3 life while facing attacks from Voice of "
                + "Victory (1 power) and its mobilised Warrior tokens (1 power each), we must use Goblin";
        Assert.assertFalse(LlmSpikeGui.looksLikeDecisionTag(prose));
    }

    @Test
    public void looksLikeDecisionTag_keepAndMulliganNeedNoDigit() {
        Assert.assertTrue(LlmSpikeGui.looksLikeDecisionTag("I'll KEEP this hand."));
        Assert.assertTrue(LlmSpikeGui.looksLikeDecisionTag("MULLIGAN, too risky."));
    }

    /** A play reply cut off mid-thought that mentions keeping mana open is not a mulligan answer: it
     *  used to count as one, so its truncation retry never ran. */
    @Test
    public void looksLikeDecisionTag_aLowerCaseKeepInProseIsNotAnAnswer() {
        Assert.assertFalse(LlmSpikeGui.looksLikeDecisionTag("I should keep mana open for Force and pass, but the"));
        Assert.assertTrue(LlmSpikeGui.looksLikeDecisionTag("Six lands is fine.\nKEEP"));
    }

    @Test
    public void aDiscardedReplyKeepsItsEndWhereTheAnswerLineIs() {
        String reply = "x".repeat(2000) + "\nCHOICE: 7";
        String kept = LlmSpikeGui.PlayerControllerLLM.headAndTail(reply, 250);
        Assert.assertTrue(kept.endsWith("CHOICE: 7") && kept.length() < 600, kept.length() + "");
    }

    @Test
    public void collapseDegenerateRepetition_collapsesQF1StyleRepeatedChoiceLines() {
        // Reproduces tournament QF-1 decision_line 87: a fast-tier gemini reply that degenerated into
        // 157 consecutive repetitions of "CHOICE: 1" (2390 chars, HARNESS-ANALYSIS.md F2).
        StringBuilder reply = new StringBuilder();
        for (int i = 0; i < 157; i++) reply.append("CHOICE: 1\n");
        String collapsed = LlmSpikeGui.collapseDegenerateRepetition(reply.toString());
        long lineCount = collapsed.chars().filter(c -> c == '\n').count() + 1;
        Assert.assertTrue(collapsed.length() < reply.length(),
                "157x repeated line must be collapsed down, got: " + collapsed.length() + " chars");
        Assert.assertTrue(lineCount <= 2, "collapse must leave at most one occurrence (+trailing blank line), got "
                + lineCount + " lines: " + collapsed);
        Assert.assertEquals(LlmSpikeGui.PlayerControllerLLM.parseTagNumber(collapsed, "CHOICE:"), 1,
                "the single surviving occurrence must still parse correctly");
    }

    @Test
    public void collapseDegenerateRepetition_tenOrFewerRepeatsIsUntouched() {
        // Boundary: "more than 10" consecutive repeats is the trigger -- exactly 10 must be a no-op,
        // per the task's own threshold ("repeated more than 10 times consecutively").
        StringBuilder reply = new StringBuilder();
        for (int i = 0; i < 10; i++) reply.append("CHOICE: 1\n");
        String in = reply.toString();
        Assert.assertEquals(LlmSpikeGui.collapseDegenerateRepetition(in), in,
                "exactly 10 repeats must NOT be collapsed (only strictly more than 10 triggers it)");
    }

    @Test
    public void collapseDegenerateRepetition_longLinesAreNeverCollapsedEvenIfRepeated() {
        // The <=20-char guard: a long repeated line (e.g. identical multi-sentence reasoning restated
        // several times, which is a real pattern but NOT the QF-1 degenerate-generation defect) must
        // be left alone -- only short, tag-shaped lines are in scope for this cheap guard.
        String longLine = "This is a long line of reasoning that exceeds twenty characters easily.";
        StringBuilder reply = new StringBuilder();
        for (int i = 0; i < 20; i++) reply.append(longLine).append('\n');
        String in = reply.toString();
        Assert.assertEquals(LlmSpikeGui.collapseDegenerateRepetition(in), in,
                "lines longer than 20 chars must never be collapsed, regardless of repeat count");
    }

    @Test
    public void collapseDegenerateRepetition_normalReplyIsUnchanged() {
        String normal = "I will hold up removal for their next threat.\nCHOICE: 2";
        Assert.assertEquals(LlmSpikeGui.collapseDegenerateRepetition(normal), normal);
        Assert.assertNull(LlmSpikeGui.collapseDegenerateRepetition(null));
    }

    // ================================================================================
    // Truncation hardening (HARNESS-ANALYSIS.md C4; proposal Prompt 5): truncateWords() backs both
    // oneLine() and saLabel()'s option-text cap — it must cut at a word boundary and append an
    // ellipsis instead of severing mid-word/mid-number, and must be a no-op when the input already fits.
    // ================================================================================

    @Test
    public void truncateWords_cutsAtWordBoundaryWithEllipsis() {
        String s = "Target creature gets +4/+4 until end of turn if it's your main phase, otherwise +2/+2.";
        String out = LlmSpikeGui.truncateWords(s, 30);
        Assert.assertTrue(out.endsWith("..."), "must append an ellipsis, got: " + out);
        Assert.assertTrue(out.length() <= 33, "must respect the cap (+ellipsis), got: " + out);
        // must not sever mid-word: strip the ellipsis and confirm what remains is whole words
        String body = out.substring(0, out.length() - 3);
        Assert.assertFalse(body.endsWith(" "), "should trim trailing space before the ellipsis: " + out);
        Assert.assertTrue(s.startsWith(body), "truncated body must be a clean word-boundary prefix of the original: " + out);
    }

    @Test
    public void truncateWords_leavesShortStringUnchanged() {
        Assert.assertEquals(LlmSpikeGui.truncateWords("short text", 90), "short text");
        Assert.assertNull(LlmSpikeGui.truncateWords(null, 90));
        // exactly-at-the-limit must NOT be truncated (off-by-one guard)
        String exact = "y".repeat(90);
        Assert.assertEquals(LlmSpikeGui.truncateWords(exact, 90), exact);
    }

    // ================================================================================
    // Prompt/game-state additions (HARNESS-ANALYSIS.md A1; proposals Prompt 1-2, Tools 3):
    // candidateLabel()/landSummary() must make duplicate-named permanents distinguishable by tap
    // state — the QF-3 misfire class ("the untapped Volcanic Island" among 3 identically-named,
    // unlabeled options) must become structurally impossible. These build a REAL Game/Player/Card
    // via the same construction Forge's own AI unit tests use (forge.ai.AITest), so the assertions
    // exercise the production isTapped()/isInPlay()/getType() calls, not a stub.
    // ================================================================================

    private Game buildBareGame() {
        List<RegisteredPlayer> players = Lists.newArrayList();
        Deck d1 = new Deck();
        players.add(new RegisteredPlayer(d1).setPlayer(new LobbyPlayerAi("p1", null)));
        players.add(new RegisteredPlayer(d1).setPlayer(new LobbyPlayerAi("p2", null)));
        GameRules rules = new GameRules(GameType.Constructed);
        Match match = new Match(rules, players, "LlmSpikeTest-candidateLabel");
        Game game = new Game(players, rules, match);
        Player p = game.getPlayers().get(0);
        game.setAge(GameStage.Play);
        game.getPhaseHandler().devModeSet(PhaseType.MAIN1, p);
        return game;
    }

    /** Puts a fresh Card of `name` onto `p`'s battlefield (untapped) and returns it — mirrors
     *  forge.ai.AITest#addCard, reimplemented locally so this test file stays self-contained. */
    private Card addBattlefieldCard(String name, Player p) {
        IPaperCard paperCard = FModel.getMagicDb().getCommonCards().getCard(name);
        if (paperCard == null) {
            StaticData.instance().attemptToLoadCard(name);
            paperCard = FModel.getMagicDb().getCommonCards().getCard(name);
        }
        Card c = Card.fromPaperCard(paperCard, p);
        c.setGameTimestamp(p.getGame().getNextTimestamp());
        p.getZone(ZoneType.Battlefield).add(c);
        return c;
    }

    /** Puts a fresh Card of `name` into `p`'s hand and returns it — the reveal-from-hand analogue of
     *  {@link #addBattlefieldCard}, used by the chooseCardsToRevealFromHand routing tests. */
    private Card addHandCard(String name, Player p) {
        IPaperCard paperCard = FModel.getMagicDb().getCommonCards().getCard(name);
        if (paperCard == null) {
            StaticData.instance().attemptToLoadCard(name);
            paperCard = FModel.getMagicDb().getCommonCards().getCard(name);
        }
        Card c = Card.fromPaperCard(paperCard, p);
        c.setGameTimestamp(p.getGame().getNextTimestamp());
        p.getZone(ZoneType.Hand).add(c);
        return c;
    }

    @Test
    public void candidateLabel_disambiguatesDuplicateNamedPermanentsByTapState() {
        Game game = buildBareGame();
        Player p = game.getPlayers().get(0);
        Card untapped = addBattlefieldCard("Volcanic Island", p);
        Card tapped = addBattlefieldCard("Volcanic Island", p);
        tapped.tap(false, null, null);

        String untappedLabel = LlmSpikeGui.PlayerControllerLLM.candidateLabel(untapped);
        String tappedLabel = LlmSpikeGui.PlayerControllerLLM.candidateLabel(tapped);
        Assert.assertTrue(untappedLabel.contains("Volcanic Island"), untappedLabel);
        Assert.assertTrue(untappedLabel.contains("[untapped]"), untappedLabel);
        Assert.assertTrue(tappedLabel.contains("[tapped]"), tappedLabel);
        Assert.assertNotEquals(untappedLabel, tappedLabel,
                "two identically-named permanents in different tap states must never render as the same "
                + "menu option string (the QF-3 Rishadan Port misfire class)");
    }

    @Test
    public void landSummary_groupsPerCopyByNameAndTapState() {
        Game game = buildBareGame();
        Player p = game.getPlayers().get(0);
        addBattlefieldCard("Volcanic Island", p);
        Card tappedIsland = addBattlefieldCard("Volcanic Island", p);
        tappedIsland.tap(false, null, null);
        addBattlefieldCard("Wasteland", p);

        String summary = LlmSpikeGui.PlayerControllerLLM.landSummary(p);
        Assert.assertTrue(summary.startsWith("2 untapped / 3 total"), summary);
        // The "@N" suffix is the persistent object id added 2026-08-02 (commit 17267cb9) so the
        // model can tell two same-named permanents apart and track them across turns. This
        // assertion still read "[untapped]" for a month afterwards: `make jtest` joined its class
        // names with '+', which surefire matches against nothing, so the whole Java suite silently
        // never ran. Match on the id PREFIX rather than a literal id — the ids are engine-assigned
        // and pinning them here would couple this test to allocation order for no benefit.
        Assert.assertTrue(summary.contains("Volcanic Island x1 [untapped @"), summary);
        Assert.assertTrue(summary.contains("Volcanic Island x1 [tapped @"), summary);
        Assert.assertTrue(summary.contains("Wasteland x1 [untapped @"), summary);
    }

    // ================================================================================
    // Group 4 (Mechanics routing) pure-helper coverage.
    // ================================================================================

    // trampleSplit() backs assignCombatDamage's single-blocker/trample menu (HARNESS-ANALYSIS.md C1):
    // routing this decision through the LLM pipeline instead of Forge's built-in AI still needs
    // correct lethal-vs-overflow math for the two menu options it offers.
    @Test
    public void trampleSplit_overkillYieldsTrampleOverflow() {
        // 6 power trampler vs. a 2-toughness blocker: 2 lethal, 4 tramples over.
        int[] split = LlmSpikeGui.PlayerControllerLLM.trampleSplit(6, 2);
        Assert.assertEquals(split[0], 2, "lethal amount");
        Assert.assertEquals(split[1], 4, "trample overflow");
    }

    @Test
    public void trampleSplit_cannotKillYieldsNoOverflow() {
        // killDamage > damageDealt (e.g. indestructible blocker, or just not enough damage) -> every
        // point must go to the blocker; nothing legally tramples over.
        int[] split = LlmSpikeGui.PlayerControllerLLM.trampleSplit(3, 99);
        Assert.assertEquals(split[0], 3, "all damage stays on the blocker");
        Assert.assertEquals(split[1], 0, "no legal trample overflow when the blocker can't be killed");
    }

    @Test
    public void trampleSplit_exactLethalYieldsNoOverflow() {
        int[] split = LlmSpikeGui.PlayerControllerLLM.trampleSplit(4, 4);
        Assert.assertEquals(split[0], 4);
        Assert.assertEquals(split[1], 0, "exactly lethal, nothing left to trample over");
    }

    // ================================================================================
    // Multi-blocker combat damage (HARNESS-ANALYSIS.md/iter-1 C1 follow-up): assignCombatDamage's
    // "[AI-EXOTIC-DAMAGE]" escape hatch for 2+ blockers has been deleted — it handed even routine
    // double-blocks (e.g. 1 damage among 2 blockers, the exact iter-1 tier=ai violation) to Forge's
    // built-in combat AI. It's now a deterministic lethal-first split in "floor" mode (no model budget,
    // so it never leaves Java) — these tests exercise that path end-to-end against a REAL Game/Player/
    // Card via the same construction as the candidateLabel/landSummary tests above, proving (a) the
    // engine's own blocker order is honored when no model is consulted, (b) lethal amounts are computed
    // per blocker (not dumped arbitrarily), and (c) undistributed damage tramples through to the
    // defender when the attacker has trample, or piles onto the last blocker when it doesn't — either
    // way every point of damage is accounted for, never dropped, never Forge's AI judgment call.
    // ================================================================================

    @Test
    public void assignCombatDamage_multiBlockerNoTrample_floorModeAssignsLethalFirstThenExcessToLast() throws Exception {
        Game game = buildBareGame();
        Player attackerOwner = game.getPlayers().get(1);
        Player defenderPlayer = game.getPlayers().get(0);
        Card attacker = addBattlefieldCard("Craw Wurm", attackerOwner); // 6/4, vanilla, no trample
        Card blocker1 = addBattlefieldCard("Llanowar Elves", defenderPlayer); // 1/1
        Card blocker2 = addBattlefieldCard("Elvish Mystic", defenderPlayer);  // 1/1
        CardCollection blockers = new CardCollection();
        blockers.add(blocker1);
        blockers.add(blocker2);

        LobbyPlayer lp = new LobbyPlayerAi("seat-x", null);
        LlmSpikeGui.PlayerControllerLLM ctrl = new LlmSpikeGui.PlayerControllerLLM(
                game, defenderPlayer, lp, "seat-x", "", "not-used", "not-used", "floor");

        Map<Card, Integer> result = ctrl.assignCombatDamage(
                attacker, blockers, new CardCollection(), 3, defenderPlayer, false);

        Assert.assertEquals((int) result.get(blocker1), 1,
                "first blocker (engine order, no model consulted) gets exactly its lethal amount (1 toughness)");
        Assert.assertEquals((int) result.get(blocker2), 2,
                "second blocker absorbs its own lethal amount plus the leftover that has nowhere else to go (no trample)");
        int total = 0;
        for (int v : result.values()) total += v;
        Assert.assertEquals(total, 3, "all combat damage must be accounted for across blockers, none silently lost");
    }

    @Test
    public void assignCombatDamage_multiBlockerWithTrample_floorModeSpillsExcessToDefender() throws Exception {
        Game game = buildBareGame();
        Player attackerOwner = game.getPlayers().get(1);
        Player defenderPlayer = game.getPlayers().get(0);
        Card attacker = addBattlefieldCard("Iron Tusk Elephant", attackerOwner); // 3/3, vanilla Trample
        Card blocker1 = addBattlefieldCard("Llanowar Elves", defenderPlayer); // 1/1
        Card blocker2 = addBattlefieldCard("Elvish Mystic", defenderPlayer);  // 1/1
        CardCollection blockers = new CardCollection();
        blockers.add(blocker1);
        blockers.add(blocker2);

        LobbyPlayer lp = new LobbyPlayerAi("seat-x", null);
        LlmSpikeGui.PlayerControllerLLM ctrl = new LlmSpikeGui.PlayerControllerLLM(
                game, defenderPlayer, lp, "seat-x", "", "not-used", "not-used", "floor");

        Map<Card, Integer> result = ctrl.assignCombatDamage(
                attacker, blockers, new CardCollection(), 3, defenderPlayer, false);

        Assert.assertEquals((int) result.get(blocker1), 1, "first blocker gets exactly its lethal amount");
        Assert.assertEquals((int) result.get(blocker2), 1, "second blocker gets exactly its lethal amount");
        Assert.assertEquals((int) result.get(null), 1,
                "the undistributed point tramples through to the defender (attacker has Trample) instead of "
                + "vanishing or being handed to Forge's AI");
        int total = 0;
        for (int v : result.values()) total += v;
        Assert.assertEquals(total, 3, "all combat damage must be accounted for, none silently lost");
    }

    // ================================================================================
    // Fix-cycle regression coverage (2026-07-21 harness-fixes pass):
    //   - DEFECT 1: confirmAction's bridge-down path used to hand off to Forge's AI (the hard-invariant
    //     violation: 6 tier=ai rows in the gpt-5 model-sweep, every one confirm(bridge-down)). It must
    //     now take the same deterministic NO the unparsed branch already used.
    //   - DEFECT 2: declareAttackers/arrangeTopN (scry/surveil) used to fall through to the model even
    //     at n_options==1, mislabeling a forced pick as tier=smart. Both must now short-circuit to
    //     tier=auto without ever consulting the model, same convention as choose-entity/zone-change/
    //     targets.
    // DeadBridge lets these exercise the real bridge-down code path deterministically (ask() always
    // returns null, exactly what a real dead OpenRouterBridge or ClaudeCliBridge returns after its own
    // internal retries are exhausted) without spawning a process or making a network call.
    // ================================================================================

    /** Fake LLMBridge for tests: ask() always returns null (bridge-down), never touching a real
     *  CLI/API backend. LLMBridge is package-visible (not public) precisely so an in-package test
     *  double like this one can implement it directly. */
    static final class DeadBridge implements LLMBridge {
        private final String label;
        DeadBridge(String label) { this.label = label; }
        @Override public String ask(String prompt) { return null; }
        @Override public String getLabel() { return label; }
        @Override public String getModel() { return "dead-bridge"; }
        @Override public long getTotalMs() { return 0; }
        @Override public int getCalls() { return 0; }
    }

    @Test(timeOut = 30000)
    public void confirmAction_bridgeDown_deterministicNoNeverDelegatesToForgeAi() throws Exception {
        Game game = buildBareGame();
        Player p = game.getPlayers().get(0);
        LobbyPlayer lp = new LobbyPlayerAi("seat-x", null);
        LlmSpikeGui.PlayerControllerLLM ctrl = new LlmSpikeGui.PlayerControllerLLM(
                game, p, lp, "seat-x", "",
                new DeadBridge("seat-x/smart"), new DeadBridge("seat-x/fast"), "llm");

        boolean result = ctrl.confirmAction(null, PlayerActionConfirmMode.OptionalChoose,
                "Do you want to shuffle the library?", null, null, null);

        Assert.assertFalse(result,
                "a dead bridge must take the same deterministic NO the unparsed branch already uses, "
                + "never a Forge-AI coinflip");
        // confirm's fallback path logs via evalDec() directly rather than the auto() helper (true both
        // before and after this fix — the confirm(unparsed) branch it now mirrors always worked this
        // way), so aiDelegationsCount is the metric that actually captures the hard-invariant defect.
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0,
                "confirm(bridge-down) must never hand off to Forge's AI (this was the hard-invariant defect: "
                + "6 tier=ai rows in the gpt-5 model-sweep, every one confirm(bridge-down))");
    }

    @Test
    public void declareAttackers_singleLegalAttacker_deadBridgeDoesNotAttack() throws Exception {
        Game game = buildBareGame();
        Player attackerOwner = game.getPlayers().get(1);
        Player defenderPlayer = game.getPlayers().get(0);
        Card onlyAttacker = addBattlefieldCard("Craw Wurm", attackerOwner);
        onlyAttacker.setSickness(false); // make sure it's actually legal to attack with
        game.getPhaseHandler().devModeSet(PhaseType.MAIN1, attackerOwner);
        game.getAction().checkStateEffects(true);

        LobbyPlayer lp = new LobbyPlayerAi("seat-x", null);
        // mode="llm" with a real (nonzero) SMART_BUDGET -- proves the forced-only-legal short-circuit
        // fires BEFORE any budget/model check, not merely because the floor arm has no budget.
        LlmSpikeGui.PlayerControllerLLM ctrl = new LlmSpikeGui.PlayerControllerLLM(
                game, attackerOwner, lp, "seat-x", "",
                new DeadBridge("seat-x/smart"), new DeadBridge("seat-x/fast"), "llm");

        Combat combat = new Combat(attackerOwner);
        ctrl.declareAttackers(attackerOwner, combat);

        // Not attacking is always legal, so one creature is the model's choice; with no answer the
        // harness takes the do-nothing option (it used to attack all-in, which this test then read
        // as "forced").
        Assert.assertEquals(combat.getAttackers().size(), 0, "no answer is no attack");
        Assert.assertEquals(ctrl.autoPicksCount(), 1, "the no-answer pick is recorded as the harness's");
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0, "must never hand off to Forge's AI");
    }

    @Test
    public void arrangeForSurveil_singleCardPeek_forcedOnlyLegalKeepsItOnTop() throws Exception {
        Game game = buildBareGame();
        Player p = game.getPlayers().get(0);
        Card seen = addBattlefieldCard("Craw Wurm", p);
        CardCollection topN = new CardCollection();
        topN.add(seen);

        LobbyPlayer lp = new LobbyPlayerAi("seat-x", null);
        LlmSpikeGui.PlayerControllerLLM ctrl = new LlmSpikeGui.PlayerControllerLLM(
                game, p, lp, "seat-x", "",
                new DeadBridge("seat-x/smart"), new DeadBridge("seat-x/fast"), "llm");

        ImmutablePair<CardCollection, CardCollection> result = ctrl.arrangeForSurveil(topN);

        Assert.assertEquals(result.getLeft().size(), 1, "the single peeked card should stay on top");
        Assert.assertTrue(result.getLeft().contains(seen));
        Assert.assertEquals(result.getRight().size(), 0, "nothing should be sent to the graveyard");
        Assert.assertEquals(ctrl.autoPicksCount(), 1,
                "n_options==1 must be a deterministic auto-pick, never a model call (the surveil forced-pick mislabel)");
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0, "must never hand off to Forge's AI");
    }

    // ================================================================================
    // getAbilityToPlay (harness fix round B): previously a bare `return super.getAbilityToPlay(...)`
    // -- the file's last unlogged Forge-AI delegation (PlayerControllerAi's own implementation is just
    // `abilities.get(0)`, zero jsonl/log trace). Now routed: n_options==1 is a deterministic auto-pick
    // (the common case -- GameActionUtil.getAdditionalCostSpell seeds the list with exactly `[sa]`
    // unless the card has an AlternateAdditionalCost keyword), and a real >1-option choice with a dead
    // bridge falls back deterministically to the first option, never to Forge's AI.
    // ================================================================================

    @Test
    public void getAbilityToPlay_singleOption_forcedOnlyLegalNeverAsksModel() throws Exception {
        Game game = buildBareGame();
        Player p = game.getPlayers().get(0);
        Card host = addBattlefieldCard("Craw Wurm", p);
        SpellAbility sa = host.getFirstSpellAbility();

        LobbyPlayer lp = new LobbyPlayerAi("seat-x", null);
        LlmSpikeGui.PlayerControllerLLM ctrl = new LlmSpikeGui.PlayerControllerLLM(
                game, p, lp, "seat-x", "",
                new DeadBridge("seat-x/smart"), new DeadBridge("seat-x/fast"), "llm");

        SpellAbility result = ctrl.getAbilityToPlay(host, Lists.newArrayList(sa), null);

        Assert.assertSame(result, sa, "the sole legal ability variant should be returned as-is");
        Assert.assertEquals(ctrl.autoPicksCount(), 1,
                "a single legal ability must be a deterministic auto-pick, never a model call");
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0, "must never hand off to Forge's AI");
    }

    @Test
    public void getAbilityToPlay_multiOption_bridgeDownFallsBackToFirstNeverForgeAi() throws Exception {
        Game game = buildBareGame();
        Player p = game.getPlayers().get(0);
        Card host = addBattlefieldCard("Craw Wurm", p);
        SpellAbility sa1 = host.getFirstSpellAbility();
        SpellAbility sa2 = sa1.copy(); // a 2nd cast-mode variant, e.g. an alternate-cost bundle
        List<SpellAbility> abilities = Lists.newArrayList(sa1, sa2);

        LobbyPlayer lp = new LobbyPlayerAi("seat-x", null);
        LlmSpikeGui.PlayerControllerLLM ctrl = new LlmSpikeGui.PlayerControllerLLM(
                game, p, lp, "seat-x", "",
                new DeadBridge("seat-x/smart"), new DeadBridge("seat-x/fast"), "llm");

        SpellAbility result = ctrl.getAbilityToPlay(host, abilities, null);

        Assert.assertSame(result, sa1, "a dead bridge must fall back to the first option deterministically");
        Assert.assertEquals(ctrl.autoPicksCount(), 1,
                "bridge-down must be a deterministic auto-pick, never a model call");
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0,
                "a dead bridge must never fall through to Forge's AI for this decision");
    }

    /** A bridge whose transport fails on every ask (a provider answering 402 once the credits ran out). */
    static class CreditsGoneBridge implements LLMBridge {
        private final String label;
        int asks = 0;
        CreditsGoneBridge(String label) { this.label = label; }
        @Override public String ask(String prompt) { asks++; return null; }
        @Override public boolean lastFailureWasTransport() { return true; }
        @Override public String getLabel() { return label; }
        @Override public String getModel() { return "credits-gone"; }
        @Override public long getTotalMs() { return 0; }
        @Override public int getCalls() { return asks; }
    }

    /** Issue #369: a provider that answered HTTP 402 to every call left a seat that only passed, and the game line
     *  said nothing, so the game was scored. Each decision whose ask failed in transport after every retry is counted
     *  per identity for the game line, and so is each trip of the circuit breaker (five dead decisions in a row). A
     *  model that answered with nothing (DeadBridge: no reply, not a transport failure) and one whose reply cannot be
     *  read lost their own decisions: nothing is counted for them. */
    @Test(timeOut = 90000)
    public void decisionsLostToADeadBridgeAreCountedOnTheGameLine() throws Exception {
        Game game = buildBareGame();
        String dead = "seat-dead-369", silent = "seat-silent-369", alive = "seat-alive-369";
        CreditsGoneBridge gone = new CreditsGoneBridge(dead + "/fast");
        LlmSpikeGui.PlayerControllerLLM ctrl = new LlmSpikeGui.PlayerControllerLLM(
                game, game.getPlayers().get(0), new LobbyPlayerAi(dead, null), dead, "", gone, gone, "llm");
        for (int i = 0; i < 5; i++)
            ctrl.confirmAction(null, PlayerActionConfirmMode.OptionalChoose, "Shuffle your library?", null, null, null);
        Assert.assertEquals(gone.asks, 5 * (LlmSpikeGui.PlayerControllerLLM.BRIDGE_RETRY_BACKOFF_MS.length + 1),
                "each decision was asked with every retry");
        Assert.assertEquals(LlmSpikeGui.bridgeDownDecisions(dead), 5, "one per decision, not one per retry");
        Assert.assertEquals(LlmSpikeGui.circuitBreakerTrips(dead), 1, "the fifth dead decision in a row trips it once");

        new LlmSpikeGui.PlayerControllerLLM(game, game.getPlayers().get(1), new LobbyPlayerAi(silent, null), silent, "",
                new DeadBridge(silent + "/smart"), new DeadBridge(silent + "/fast"), "llm")
                .confirmAction(null, PlayerActionConfirmMode.OptionalChoose, "Shuffle your library?", null, null, null);
        Assert.assertEquals(LlmSpikeGui.bridgeDownDecisions(silent), 0, "no answer from the model is the model's");

        FixedReplyBridge talks = new FixedReplyBridge("I would rather not say.");
        new LlmSpikeGui.PlayerControllerLLM(game, game.getPlayers().get(1), new LobbyPlayerAi(alive, null), alive, "",
                talks, talks, "llm")
                .confirmAction(null, PlayerActionConfirmMode.OptionalChoose, "Shuffle your library?", null, null, null);
        Assert.assertFalse(talks.prompts.isEmpty(), "the live seat was asked");
        Assert.assertEquals(LlmSpikeGui.bridgeDownDecisions(alive), 0);
        Assert.assertEquals(LlmSpikeGui.circuitBreakerTrips(alive), 0);
    }

    /** A model that looks something up on every round and never answers; the first round runs {@code atFirst}. */
    static final class AlwaysSearches implements LLMBridge {
        private final String label;
        private final Runnable atFirst;
        int chats = 0;
        AlwaysSearches(String label, Runnable atFirst) { this.label = label; this.atFirst = atFirst; }
        @Override public boolean supportsNativeTools() { return true; }
        @Override public String ask(String prompt) { return null; }
        @Override public NativeTools.Turn chat(String messagesJson, String toolsJson, boolean allowCalls) {
            if (chats++ == 0) atFirst.run();
            return NativeTools.Turn.ofCalls(List.of(new NativeTools.Call("s" + chats, "memory_search", "{\"query\":\"Bolt\"}")));
        }
        @Override public String getLabel() { return label; }
        @Override public String getModel() { return "always-searches"; }
        @Override public long getTotalMs() { return 0; }
        @Override public int getCalls() { return chats; }
    }

    /** Audit B4: at the cap the runner sets the game over and waits one decision's grace before the JVM exits, but a
     *  tool-answer decision went on asking, round after round (up to 19), and could be killed before its row was
     *  written. Once the game is over, or capped, no new model request starts: the round in flight is the last, the
     *  decision takes its fixed legal option, and its row names why. Never Forge's AI. */
    @Test(timeOut = 90000)
    public void noModelRoundStartsOnceTheGameIsOverOrCapped() throws Exception {
        if (!LlmSpikeGui.PlayerControllerLLM.MEMORY_TOOLS) throw new SkipException("needs MEMORY_TOOLS=1 (acceptance sets it)");
        for (boolean capped : new boolean[] {false, true}) {
            Game game = buildBareGame();
            String seat = capped ? "seat-capped-b4" : "seat-over-b4";
            AlwaysSearches model = new AlwaysSearches(seat + "/smart", () -> {
                if (capped) LlmSpikeGui.markCapped(game);
                game.setGameOver(GameEndReason.Draw);
            });
            LlmSpikeGui.PlayerControllerLLM ctrl = new LlmSpikeGui.PlayerControllerLLM(
                    game, game.getPlayers().get(0), new LobbyPlayerAi(seat, null), seat, "", model, model, "llm");
            java.nio.file.Path dir = TestTmp.dir("cap-b4");
            LlmSpikeGui.EvalLog.closeForTest();
            LlmSpikeGui.EvalLog.initToDir(dir.toString(), 7);
            java.io.File file = LlmSpikeGui.EvalLog.currentFile();
            boolean answer;
            try {
                answer = ctrl.confirmAction(null, PlayerActionConfirmMode.OptionalChoose, "Shuffle your library?",
                        null, null, null);
            } finally {
                LlmSpikeGui.EvalLog.closeForTest();
            }
            Assert.assertEquals(model.chats, 1, "the round in flight was the last: no round 2 (" + seat + ")");
            Assert.assertFalse(answer, "the fixed legal option");
            Assert.assertEquals(ctrl.aiDelegationsCount(), 0, "never Forge's AI");
            String why = capped ? "(game-capped)" : "(game-over)";
            String row = java.nio.file.Files.readAllLines(file.toPath()).stream()
                    .filter(l -> l.contains("\"t\":\"decision\"")).findFirst().orElse("");
            Assert.assertTrue(row.contains("\"fallback\":\"confirm" + why + "->NO\""), row.length() > 400 ? row.substring(0, 400) : row);
            Assert.assertEquals(LlmSpikeGui.bridgeDownDecisions(seat), 0, "not a dead bridge: the game had ended");
        }
    }

    /** Audit B6: a later round's context_call row carried the first user message twice, as `prompt` and as the first of
     *  its `messages`. Round 0 keeps `prompt` (prefix_stability reads it); a later round's prompt is its first message. */
    @Test
    public void aLaterRoundsCallRowWritesItsPromptOnce() {
        String user = "DECISION: choose one\n  1) PASS";
        com.google.gson.JsonArray msgs = new com.google.gson.JsonArray();
        msgs.add(NativeTools.message("user", user));
        msgs.add(NativeTools.message("tool", "a result"));
        Assert.assertEquals(LlmSpikeGui.PlayerControllerLLM.contextCallPrompt(user, 0, msgs.toString()),
                ",\"prompt\":\"DECISION: choose one\\n  1) PASS\"");
        String later = LlmSpikeGui.PlayerControllerLLM.contextCallPrompt(user, 1, msgs.toString());
        Assert.assertEquals(later, ",\"messages\":" + msgs);
        com.google.gson.JsonObject row = com.google.gson.JsonParser.parseString("{\"t\":\"context_call\"" + later + "}")
                .getAsJsonObject();
        Assert.assertFalse(row.has("prompt"));
        Assert.assertEquals(row.getAsJsonArray("messages").get(0).getAsJsonObject().get("content").getAsString(), user);
    }

    /** Audit B9: a bridge whose failure is final (a refused key, no credits) is not asked again for the same decision:
     *  one ask a decision, not three, and one loud line naming why. The decision still takes its fixed legal option and
     *  is counted as lost to the bridge, and the breaker still trips at five. */
    @Test(timeOut = 90000)
    public void aFinalBridgeFailureIsNotRetriedButStillCounted() throws Exception {
        Game game = buildBareGame();
        String seat = "seat-final-b9";
        CreditsGoneBridge gone = new CreditsGoneBridge(seat + "/fast") {
            @Override public boolean lastFailureIsFinal() { return true; }
            @Override public int lastFailureStatus() { return 402; }
        };
        LlmSpikeGui.PlayerControllerLLM ctrl = new LlmSpikeGui.PlayerControllerLLM(
                game, game.getPlayers().get(0), new LobbyPlayerAi(seat, null), seat, "", gone, gone, "llm");
        java.io.ByteArrayOutputStream log = new java.io.ByteArrayOutputStream();
        java.io.PrintStream was = System.out;
        System.setOut(new java.io.PrintStream(log, true, "UTF-8"));
        try {
            for (int i = 0; i < 5; i++)
                Assert.assertFalse(ctrl.confirmAction(null, PlayerActionConfirmMode.OptionalChoose, "Shuffle your library?",
                        null, null, null), "the fixed legal option, never Forge's AI");
        } finally {
            System.setOut(was);
        }
        Assert.assertEquals(gone.asks, 5, "one ask a decision: a final failure is not retried");
        Assert.assertEquals(LlmSpikeGui.bridgeDownDecisions(seat), 5);
        Assert.assertEquals(LlmSpikeGui.circuitBreakerTrips(seat), 1);
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0);
        String out = log.toString("UTF-8");
        Assert.assertTrue(out.contains("[BRIDGE " + seat + "/fast] the provider refused the call for good (HTTP 402: a refused key or no credits): not retried"),
                out.length() > 600 ? out.substring(0, 600) : out);
        Assert.assertFalse(out.contains("retrying in"), "no retry line");
    }

    // ================================================================================
    // The model table is UNIFORM (2026-10-13). It used to give deepseek/gpt a larger fast budget
    // than everyone else and every row its own smart cap (4000/8000/16000), which made the harness
    // part of what was being measured: the row with the smaller cap was the one whose answer got
    // truncated and then retried with reasoning DISABLED, a different question rather than a slower
    // one. The cap now covers reasoning and answer together, at one value, for every model.
    // ================================================================================

    @Test
    public void modelCfg_everyRowGetsOneBudgetSoAnEvalComparesModelsUnderOneInfra() {
        LlmSpikeGui.ModelCfg deepseek = LlmSpikeGui.ModelCfg.forModel("deepseek/deepseek-v4-pro");
        LlmSpikeGui.ModelCfg[] rows = {
            LlmSpikeGui.ModelCfg.forModel("openai/gpt-5"),
            deepseek,
            LlmSpikeGui.ModelCfg.forModel("moonshot/kimi-k2"),
            LlmSpikeGui.ModelCfg.forModel("anthropic/claude-opus-4.8"),
            LlmSpikeGui.ModelCfg.forModel("some/other-model"),
        };
        for (LlmSpikeGui.ModelCfg c : rows) {
            Assert.assertEquals(c.maxTokens, deepseek.maxTokens, "smart cap differs by model");
            Assert.assertEquals(c.timeoutMs, deepseek.timeoutMs, "smart timeout differs by model");
            Assert.assertNull(c.reasoningEffort, "the smart tier must not be steered per model");
            Assert.assertEquals(c.fastMaxTokens, deepseek.fastMaxTokens, "fast cap differs by model");
            Assert.assertEquals(c.fastTimeoutMs, deepseek.fastTimeoutMs, "fast timeout differs by model");
            Assert.assertEquals(c.fastReasoningEffort, "none",
                    "the fast tier must DISABLE reasoning for every row: measured ~848 completion tokens "
                    + "of which ~800 were hidden reasoning for a ~50-token answer, and \"low\"/\"minimal\" "
                    + "do not reliably reduce it -- only disabling does (65 tokens, 1.3s vs ~7s)");
        }
        // The exception is a MODEL CAPABILITY, not harness steering: a model whose reasoning is mandatory
        // (OpenRouter reasoning.mandatory=true) cannot be sent reasoning:{enabled:false}, so send() replaces
        // the disable sentinel with its lowest effort; one that can turn reasoning off keeps the sentinel.
        LlmSpikeGui.ModelCfg grok = LlmSpikeGui.ModelCfg.forModel("x-ai/grok-4.7");
        Assert.assertEquals(grok.fastReasoningEffort, "none", "grok takes the uniform row");
        Assert.assertEquals(grok.maxTokens, deepseek.maxTokens, "grok still shares the budget");
        Assert.assertEquals(LlmSpikeGui.OpenRouterBridge.reasoningFloor("x-ai/grok-4.7"), "low");
        Assert.assertEquals(LlmSpikeGui.OpenRouterBridge.reasoningFloor("X-AI/Grok-4.7"), "low", "case-blind");
        Assert.assertEquals(LlmSpikeGui.OpenRouterBridge.reasoningFloor("x-ai/grok-build-0.1"), "",
                "mandatory and lists no efforts: send no reasoning field");
        Assert.assertEquals(LlmSpikeGui.OpenRouterBridge.reasoningFloor("x-ai/grok-4.3"), "none",
                "grok-4.3 can turn reasoning off");
        Assert.assertTrue(deepseek.maxTokens >= 16000,
                "the smart cap covers reasoning AND the answer now. 8000 (2x the cross-run p99, 3811 of "
                + "5346) still truncated 3 of 33 smart calls on g06, whose completions run median 2042 "
                + "and max 7615, so the cap must clear that tail");
        Assert.assertTrue(deepseek.maxTokens > deepseek.fastMaxTokens);
    }

    /** The tier routing table is OPT-IN. With TIER_FAST_TYPES unset -- the test environment, and every
     *  default run -- EVERY decision type must still go to the smart tier; otherwise a latency tweak
     *  would silently change the eval condition of every existing comparison. */
    /** Regression for a REAL misplay (2026-10-13): plan-then-execute matched "Shallow Grave" in a
     *  plan that read "HOLD Shallow Grave (graveyard has no creatures)" and cast it. Only an explicit
     *  STEPS list is honoured now, and its matching is EXACT, never substring. */
    @Test
    public void planStepMatchingIsExactNotSubstring() {
        java.util.List<String> names = java.util.List.of("Lightning Bolt", "Shallow Grave", "Dark Ritual");
        Assert.assertEquals(LlmSpikeGui.PlayerControllerLLM.planStepIndex(names, "Shallow Grave"), 1);
        Assert.assertEquals(LlmSpikeGui.PlayerControllerLLM.planStepIndex(names, "shallow grave"), 1);
        Assert.assertEquals(LlmSpikeGui.PlayerControllerLLM.planStepIndex(names, "Bolt"), -1,
                "a substring must never match: 'Bolt' firing 'Lightning Bolt' is a real misplay");
        Assert.assertEquals(LlmSpikeGui.PlayerControllerLLM.planStepIndex(names, "Grave"), -1);
        Assert.assertEquals(LlmSpikeGui.PlayerControllerLLM.planStepIndex(names, ""), -1);
        Assert.assertEquals(LlmSpikeGui.PlayerControllerLLM.planStepIndex(names, null), -1);
    }

    @Test
    public void tierRoutingDefaultsToSmartForEveryType() {
        for (String t : new String[] {"play", "attackers", "mulligan", "targets", "target",
                                      "zone-change", "prevent-effect", "ability-to-play"}) {
            Assert.assertTrue(LlmSpikeGui.PlayerControllerLLM.smartTierFor(t),
                    "TIER_FAST_TYPES unset must leave " + t + " on the smart tier");
        }
    }

    // ================================================================================
    // chooseCardsToRevealFromHand (audit follow-up): the last unrouted PlayerController choose-cards
    // hook. Previously fell straight through to PlayerControllerAi's bare valid.subList(0,min(max,size))
    // with zero jsonl/log trace. Now routed like discard/cards-for-effect. These prove the three
    // fallback ladder rungs: (1) the no-model floor arm is a deterministic auto-pick (never Forge AI),
    // (2) a whole-set-forced reveal is a deterministic auto-pick, and (3) a dead bridge takes the
    // minimum legal subset without consulting Forge AI.
    // ================================================================================

    @Test
    public void chooseCardsToRevealFromHand_floorMode_deterministicNoBudgetNeverForgeAi() throws Exception {
        Game game = buildBareGame();
        Player p = game.getPlayers().get(0);
        CardCollection valid = new CardCollection();
        valid.add(addHandCard("Llanowar Elves", p));
        valid.add(addHandCard("Craw Wurm", p));

        LobbyPlayer lp = new LobbyPlayerAi("seat-x", null);
        LlmSpikeGui.PlayerControllerLLM ctrl = new LlmSpikeGui.PlayerControllerLLM(
                game, p, lp, "seat-x", "",
                new DeadBridge("seat-x/smart"), new DeadBridge("seat-x/fast"), "floor");

        CardCollectionView revealed = ctrl.chooseCardsToRevealFromHand(1, 2, valid);

        Assert.assertEquals(revealed.size(), 1,
                "the no-model floor arm reveals the deterministic legal minimum (min=1), clamped to <=max");
        Assert.assertEquals(ctrl.autoPicksCount(), 1,
                "floor mode must be a deterministic auto-pick, never a model call");
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0,
                "the no-model floor arm must NEVER hand off to Forge's AI (keeps the ai_tier hard invariant at 0)");
    }

    @Test
    public void chooseCardsToRevealFromHand_wholeSetForced_deterministicAutoPickNeverModel() throws Exception {
        Game game = buildBareGame();
        Player p = game.getPlayers().get(0);
        CardCollection valid = new CardCollection();
        valid.add(addHandCard("Llanowar Elves", p));
        valid.add(addHandCard("Craw Wurm", p));

        LobbyPlayer lp = new LobbyPlayerAi("seat-x", null);
        // mode="llm" with a live budget — proves the forced short-circuit fires BEFORE any budget/model
        // check, not merely because the floor arm has no budget.
        LlmSpikeGui.PlayerControllerLLM ctrl = new LlmSpikeGui.PlayerControllerLLM(
                game, p, lp, "seat-x", "",
                new DeadBridge("seat-x/smart"), new DeadBridge("seat-x/fast"), "llm");

        // min == valid.size(): the whole valid set must be revealed — no real choice.
        CardCollectionView revealed = ctrl.chooseCardsToRevealFromHand(2, 2, valid);

        Assert.assertEquals(revealed.size(), 2, "a forced reveal of the whole valid set returns every card");
        Assert.assertEquals(ctrl.autoPicksCount(), 1,
                "a whole-set-forced reveal must be a deterministic auto-pick, never a model call");
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0, "must never hand off to Forge's AI");
    }

    @Test
    public void chooseCardsToRevealFromHand_bridgeDown_usesMinimumLegalSubsetNeverAi() throws Exception {
        Game game = buildBareGame();
        Player p = game.getPlayers().get(0);
        CardCollection valid = new CardCollection();
        valid.add(addHandCard("Llanowar Elves", p));
        valid.add(addHandCard("Craw Wurm", p));
        valid.add(addHandCard("Elvish Mystic", p));

        LobbyPlayer lp = new LobbyPlayerAi("seat-x", null);
        LlmSpikeGui.PlayerControllerLLM ctrl = new LlmSpikeGui.PlayerControllerLLM(
                game, p, lp, "seat-x", "",
                new DeadBridge("seat-x/smart"), new DeadBridge("seat-x/fast"), "llm");

        // A range makes over-revealing distinguishable from the minimum legal fallback.
        CardCollectionView revealed = ctrl.chooseCardsToRevealFromHand(1, 3, valid);
        Assert.assertEquals(revealed.size(), 1);
        Assert.assertSame(revealed.get(0), valid.get(0));
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0);
        Assert.assertEquals(ctrl.autoPicksCount(), 1);
    }

    // ================================================================================
    // D0 — PlayerControllerAiLogging (Forge-AI distillation seat). Covers the index-mapping helpers
    // (incl. duplicate-name disambiguation), the play-menu land/spell mapping, and — as a full-game
    // integration test — the combat before/after diff reconciliation + the ai-teacher row invariant
    // (every enumerable ai-teacher row has choice in range, options non-empty, never a degenerate -1).
    // ================================================================================

    @Test
    public void playKey_duplicateNamedSpellsCollide_identityStillDisambiguates() {
        Game game = buildBareGame();
        Player p = game.getPlayers().get(0);
        SpellAbility sa1 = addBattlefieldCard("Craw Wurm", p).getFirstSpellAbility();
        SpellAbility sa2 = addBattlefieldCard("Craw Wurm", p).getFirstSpellAbility();
        Assert.assertNotSame(sa1, sa2, "two distinct copies -> two distinct SpellAbility objects");
        // Same hostName|api|description key: the duplicate-name collision the design flags.
        Assert.assertEquals(LlmSpikeGui.PlayerControllerLLM.playKey(sa1),
                LlmSpikeGui.PlayerControllerLLM.playKey(sa2),
                "two copies of the same card produce the same play key (the ambiguity case)");
        List<SpellAbility> menu = Lists.newArrayList(sa1, sa2);
        // Object identity resolves the ambiguity exactly when the AI returned one of OUR enumerated objects.
        Assert.assertEquals(LlmSpikeGui.PlayerControllerAiLogging.indexByIdentity(menu, sa2), 1,
                "identity match pins the SECOND copy to index 1, never index 0");
        Assert.assertEquals(LlmSpikeGui.PlayerControllerAiLogging.indexByIdentity(menu, sa1), 0);
        // Key match is the best-effort fallback for a foreign object: it takes the FIRST slot with that
        // key (a defined, documented disambiguation) rather than guessing a wrong later index.
        Assert.assertEquals(LlmSpikeGui.PlayerControllerAiLogging.indexByKey(menu, sa2.copy()), 0,
                "a foreign (fresh-enumeration) copy with the shared key maps to the first matching slot");
    }

    @Test
    public void indexByKey_matchesFreshEnumerationCopyOfADistinctSpell() {
        Game game = buildBareGame();
        Player p = game.getPlayers().get(0);
        SpellAbility elves = addBattlefieldCard("Llanowar Elves", p).getFirstSpellAbility();
        SpellAbility wurm  = addBattlefieldCard("Craw Wurm", p).getFirstSpellAbility();
        List<SpellAbility> menu = Lists.newArrayList(elves, wurm);
        // The AI returns a different object instance for the same underlying spell (fresh getSpellAbilities
        // enumeration) -> identity fails, key match still lands the right index.
        Assert.assertEquals(LlmSpikeGui.PlayerControllerAiLogging.indexByIdentity(menu, wurm.copy()), -1);
        Assert.assertEquals(LlmSpikeGui.PlayerControllerAiLogging.indexByKey(menu, wurm.copy()), 1,
                "a fresh copy of Craw Wurm maps to its menu slot by hostName|api|description key");
    }

    @Test
    public void indexOfPlay_mapsLandByHostNameAndSpellByIdentity() {
        Game game = buildBareGame();
        Player p = game.getPlayers().get(0);
        Card wurm = addBattlefieldCard("Craw Wurm", p);
        SpellAbility wurmSa = wurm.getFirstSpellAbility();
        Card island = addHandCard("Island", p);
        SpellAbility islandLand = landAbilityOf(island, p);
        Assert.assertNotNull(islandLand, "Island must expose a play-land ability");

        List<SpellAbility> spells = Lists.newArrayList(wurmSa);
        List<SpellAbility> landPlays = Lists.newArrayList(islandLand);
        List<Card> landCards = Lists.newArrayList(island);
        LlmSpikeGui.PlayerControllerLLM.PlayOptions po =
                new LlmSpikeGui.PlayerControllerLLM.PlayOptions(spells, landPlays, landCards);

        LobbyPlayer lp = new LobbyPlayerAi("seat-x", null);
        LlmSpikeGui.PlayerControllerAiLogging ctrl =
                new LlmSpikeGui.PlayerControllerAiLogging(game, p, lp, "seat-x");

        Assert.assertEquals(ctrl.indexOfPlay(wurmSa, po), 0, "the spell maps to its own slot by identity");
        Assert.assertEquals(ctrl.indexOfPlay(islandLand, po), 1,
                "a land play maps to the land block right after the spells (spells.size()+landIndex)");
        // A DIFFERENT Island card's land ability (same name, foreign object) still maps by host name.
        Card island2 = addHandCard("Island", p);
        SpellAbility island2Land = landAbilityOf(island2, p);
        Assert.assertNotNull(island2Land);
        Assert.assertEquals(ctrl.indexOfPlay(island2Land, po), 1,
                "a foreign land ability with the same host land name still maps to the land slot");
        // A spell the AI picked that is NOT in our (capped) enumeration -> -1, so the caller logs a
        // non-enumerable diagnostic rather than a wrong index.
        SpellAbility foreign = addBattlefieldCard("Elvish Mystic", p).getFirstSpellAbility();
        Assert.assertEquals(ctrl.indexOfPlay(foreign, po), -1,
                "a spell absent from the menu returns -1 (never a wrong index)");
    }

    /** Find a card's play-land ability the same way enumeratePlayOptions does. */
    private SpellAbility landAbilityOf(Card lc, Player p) {
        for (SpellAbility sa : lc.getAllPossibleAbilities(p, false)) if (sa.isLandAbility()) return sa;
        return null;
    }

    // ---- BLOCKER fix: the ai-teacher rebuilds the FULL templated prompt, byte-identical to the LLM
    //      seat's decideOne/decideMany/play prompt (shared builders are the single source of the template).

    @Test
    public void buildDecideOnePrompt_matchesTheDecideOneWireFormatExactly() {
        String snap = "== Turn 3 ==\nYOU life:20\nOPP life:18";
        List<String> opts = Lists.newArrayList("Lightning Bolt", "Brainstorm");
        // No decline option: options numbered 1..n, snapshot + PRIORITY/DECISION/Options + CHOICE tail.
        String got = LlmSpikeGui.PlayerControllerLLM.buildDecideOnePrompt(snap, "Pick a spell", opts, null);
        String expect = snap + "\nPRIORITY: you\nDECISION: Pick a spell\nOptions:\n"
                + "  1) Lightning Bolt\n  2) Brainstorm\n"
                + "Reason briefly, then end with EXACTLY: CHOICE: <number>";
        Assert.assertEquals(got, expect, "decideOne prompt template drifted");
        // With a decline label appended as the final numbered option (raw, not oneLine'd).
        String gotNone = LlmSpikeGui.PlayerControllerLLM.buildDecideOnePrompt(snap, "Pick a spell", opts, "Decline / none");
        Assert.assertTrue(gotNone.contains("  3) Decline / none\n"),
                "the decline option is appended as the last numbered menu entry");
    }

    @Test
    public void buildDecideManyPrompt_matchesTheDecideManyWireFormatExactly() {
        String snap = "== Turn 5 ==";
        List<String> opts = Lists.newArrayList("Goblin (1/1)", "Elf (2/1)");
        String got = LlmSpikeGui.PlayerControllerLLM.buildDecideManyPrompt(snap, "Declare attackers", opts, 0, 2);
        String expect = snap + "\nPRIORITY: you\nDECISION: Declare attackers\nChoose between 0 and 2 of these (by number):\n"
                + "  1) Goblin (1/1)\n  2) Elf (2/1)\n"
                + "Reason briefly, then end with EXACTLY: PICKS: <comma-separated numbers>"
                + " (or PICKS: NONE to choose zero)";
        Assert.assertEquals(got, expect, "decideMany prompt template drifted");
    }

    @Test
    public void playPrompt_prefixPlusTailMatchesTheLlmSeatPlayPrompt() {
        String snap = "== Turn 2 ==";
        List<String> labels = Lists.newArrayList("CAST Lightning Bolt", "PLAY LAND Mountain", "PASS (do nothing)");
        String menuStr = LlmSpikeGui.PlayerControllerLLM.numberedPlayMenu(labels);
        Assert.assertEquals(menuStr, "  1) CAST Lightning Bolt\n  2) PLAY LAND Mountain\n  3) PASS (do nothing)\n",
                "numbered play menu format drifted");
        String got = LlmSpikeGui.PlayerControllerLLM.playPromptPrefix(snap, PhaseType.MAIN1, true, menuStr)
                + LlmSpikeGui.PlayerControllerLLM.PLAY_PROMPT_TAIL;
        String expect = snap + "\nDECISION: You have priority (" + PhaseType.MAIN1
                + ", your main phase). Choose ONE action:\n" + menuStr
                + "Reason briefly, then end with EXACTLY: CHOICE: <number>";
        Assert.assertEquals(got, expect, "play prompt (non-plan) template drifted");
        // Reactive (not own main) window uses the instant-speed wording.
        String react = LlmSpikeGui.PlayerControllerLLM.playPromptPrefix(snap, PhaseType.COMBAT_DECLARE_BLOCKERS, false, menuStr);
        Assert.assertTrue(react.contains(", instant-speed window). Choose ONE action:"),
                "a reactive window reads as an instant-speed window");
    }

    // ---- MEDIUM fix: the ai-teacher's three bespoke (non-decideOne/Many) prompts — mulligan, attackers
    //      question, blockers — go through shared builders so they can never drift from the LLM seat's
    //      wire format. These pins are the byte-for-byte contract both seats emit.

    @Test
    public void buildMulliganPrompt_matchesTheMulliganWireFormatExactly() {
        String got = LlmSpikeGui.PlayerControllerLLM.buildMulliganPrompt(7, 1, "Island, Brainstorm, Ponder", true);
        String expect = "MULLIGAN DECISION. You are ON THE PLAY (you go first)."
                + " This is a 7-card hand with 1 land(s): Island, Brainstorm, Ponder"
                + ". If you MULLIGAN you will look at a NEW hand of only 6"
                + " cards (each mulligan costs you a card), and you can never go below 5. If you KEEP you play this "
                + "7-card hand as-is. Keeping a workable hand almost always beats shrinking it. "
                + "For a combo deck, a hand with your enablers + a payoff is a KEEP even on few lands; only ship a hand "
                + "that genuinely cannot function. Keep or mulligan? End with EXACTLY one word: KEEP or MULLIGAN.";
        Assert.assertEquals(got, expect, "mulligan prompt template drifted");
    }

    @Test
    public void buildAttackersQuestion_matchesTheAttackersQuestionWireFormatExactly() {
        // Legacy profiles keep their bytes: life-based lethal hint, poisonNeeded = 10 - oppPoison.
        String got = LlmSpikeGui.PlayerControllerLLM.buildAttackersQuestion("Bob", 18, 0, false, "", false);
        String expect = "COMBAT: declare attackers against Bob (life 18). Choose which creatures attack; you may attack "
                + "with none. LETHAL: they are at 18 life and 0/10 poison, so 18 damage or 10 poison wins.";
        Assert.assertEquals(got, expect, "the legacy attackers question template drifted");
        String gotInf = LlmSpikeGui.PlayerControllerLLM.buildAttackersQuestion("Bob", 20, 3, true, "", false);
        Assert.assertTrue(gotInf.contains("20 life and 3/10 poison, so 20 damage or 7 poison wins"
                + " (infect attackers deal poison, not life loss)"),
                "infect attackers add the poison parenthetical and correct poisonNeeded");
        // The faithful profile states the win as a fact, never a "LETHAL:" label (critique P4, harness-epoch-106).
        String faithful = LlmSpikeGui.PlayerControllerLLM.buildAttackersQuestion("Bob", 18, 0, false, "", true);
        Assert.assertEquals(faithful, "COMBAT: declare attackers against Bob (life 18). Choose which creatures attack; you "
                + "may attack with none. To win by damage: 18 (or 10 poison).", "the faithful attackers question drifted");
        String faithfulInf = LlmSpikeGui.PlayerControllerLLM.buildAttackersQuestion("Bob", 20, 3, true, "", true);
        Assert.assertTrue(faithfulInf.contains("To win by damage: 20 (or 7 poison; infect attackers deal poison, not life loss)."),
                faithfulInf);
    }

    @Test
    public void buildBlockersPrompt_matchesTheBlockersWireFormatExactly() {
        String snap = "== Turn 6 ==";
        String got = LlmSpikeGui.PlayerControllerLLM.buildBlockersPrompt(snap, "Goblin (2/2)", "Wall (0/4)");
        String expect = snap + "\nCOMBAT — declare blockers. Incoming: Goblin (2/2). Your blockers: Wall (0/4). "
                + "Assign blocks (each blocker blocks one attacker). Weigh your life total vs losing blockers. "
                + "End with EXACTLY: BLOCKS: blocker->attacker, blocker->attacker   (or BLOCKS: NONE)";
        Assert.assertEquals(got, expect, "blockers prompt template drifted");
    }

    /** Wait for a game thread to end; if it outlives {@code waitMs}, abort the game and wait {@code stopMs} more.
     *  A thread that still lives then fails here with a clear message (it cannot be stopped, and may write on into
     *  whatever log the next test opens). The caller's {@code @Test timeOut} must exceed both waits. */
    static void stopGameThread(Thread worker, Runnable abort, long waitMs, long stopMs) throws InterruptedException {
        worker.join(waitMs);
        if (worker.isAlive()) { abort.run(); worker.join(stopMs); }
        Assert.assertFalse(worker.isAlive(), "game thread " + worker.getName() + " did not stop within "
                + (waitMs + stopMs) + " ms of an abort; refusing to read a log it may still be writing");
    }

    /** The log lines, each required to be one complete JSON object. A cut line (the disk filled, or a writer was
     *  cut off) fails by file and line number; it is never skipped, so a short row cannot pass as a whole one. */
    static List<String> wholeJsonRows(List<String> lines, String where) {
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            boolean whole;
            try { whole = com.google.gson.JsonParser.parseString(line).isJsonObject(); }
            catch (RuntimeException e) { whole = false; }
            Assert.assertTrue(whole, where + " line " + (i + 1) + " is not a complete JSON row (cut off at "
                    + line.length() + " chars): " + line);
        }
        return lines;
    }

    @Test(timeOut = 60000)
    public void aGameThreadThatNeverStopsFailsBeforeTheLogIsRead() throws Exception {
        final java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        Thread stuck = new Thread(() -> {
            try { release.await(); } catch (InterruptedException ignore) { }
        }, "stuck-game");
        stuck.start();
        try {
            stopGameThread(stuck, () -> { }, 50, 50);
            Assert.fail("a thread that never stopped must fail the wait");
        } catch (AssertionError expected) {
            Assert.assertTrue(expected.getMessage().contains("did not stop"), expected.getMessage());
        } finally {
            release.countDown();
            stuck.join(5000);
        }
    }

    @Test(timeOut = 60000)
    public void aGameThreadTheAbortStopsPassesAndAFastOneIsNeverAborted() throws Exception {
        final java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.atomic.AtomicInteger aborts = new java.util.concurrent.atomic.AtomicInteger();
        Thread slow = new Thread(() -> {
            try { release.await(); } catch (InterruptedException ignore) { }
        }, "slow-game");
        slow.start();
        stopGameThread(slow, () -> { aborts.incrementAndGet(); release.countDown(); }, 50, 5000);
        Assert.assertEquals(aborts.get(), 1, "a game that outlives the wait is aborted exactly once");
        Assert.assertFalse(slow.isAlive());

        Thread fast = new Thread(() -> { }, "fast-game");
        fast.start();
        stopGameThread(fast, aborts::incrementAndGet, 5000, 50);
        Assert.assertEquals(aborts.get(), 1, "a game that ends inside the wait is never aborted");
    }

    @Test
    public void aCutRowIsRejectedNotSkipped() {
        String whole = "{\"t\":\"decision\",\"prompt\":\"board: A(1/2)@56, B\"}";
        String braces = "{\"t\":\"decision\",\"prompt\":\"} { \\\" }\"}"; // braces and a quote inside a string
        Assert.assertEquals(wholeJsonRows(List.of(whole, braces), "f").size(), 2);
        // a cut line, a cut line that still ends in a brace, an empty line and a non-object: each is rejected
        for (String bad : List.of(whole.substring(0, 40), "{\"a\":{\"b\":1}", "", "[]")) {
            try {
                wholeJsonRows(List.of(whole, bad), "f");
                Assert.fail("not a whole JSON row, must be rejected: " + bad);
            } catch (AssertionError expected) {
                Assert.assertTrue(expected.getMessage().contains("f line 2 is not a complete JSON row"),
                        expected.getMessage());
            }
        }
    }

    @Test(timeOut = 60000)
    public void closingTheLogWhileWritersRunNeverLeavesACutRow() throws Exception {
        java.io.File dir = TestTmp.dir("evallog-close").toFile();
        LlmSpikeGui.EvalLog.closeForTest();
        LlmSpikeGui.EvalLog.initToDir(dir.getAbsolutePath(), 7L);
        java.io.File file = LlmSpikeGui.EvalLog.currentFile();
        final String pad = "x".repeat(40000); // larger than any writer buffer, so a row spans several writes
        final java.util.concurrent.atomic.AtomicBoolean stop = new java.util.concurrent.atomic.AtomicBoolean();
        final java.util.concurrent.CountDownLatch started = new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.atomic.AtomicReference<Throwable> died = new java.util.concurrent.atomic.AtomicReference<>();
        Thread w = new Thread(() -> {
            for (int i = 0; !stop.get() && i < 200; i++) { // capped: an unfair lock must not grow the file unbounded
                LlmSpikeGui.EvalLog.write("{\"t\":\"x\",\"i\":" + i + ",\"prompt\":\"" + pad + "\"}");
                if (i == 0) started.countDown();
            }
        }, "evallog-writer");
        // a writer that throws (an NPE from a close between the check and the write) must fail the test,
        // not end quietly with the rows it managed to write
        w.setUncaughtExceptionHandler((t, e) -> died.set(e));
        w.start();
        try {
            Assert.assertTrue(started.await(10, java.util.concurrent.TimeUnit.SECONDS));
            LlmSpikeGui.EvalLog.closeForTest(); // mid-stream: the writer is still calling write()
            stop.set(true);
            w.join(10000);
            Assert.assertFalse(w.isAlive());
            Assert.assertNull(died.get(), "the writer died across the close: " + died.get());
            List<String> rows = wholeJsonRows(java.nio.file.Files.readAllLines(file.toPath()), file.getName());
            Assert.assertFalse(rows.isEmpty(), "at least the first row was written before the close");
        } finally {
            stop.set(true);
            w.join(10000);
            LlmSpikeGui.EvalLog.closeForTest();
            file.delete();
            dir.delete();
        }
    }

    @Test(timeOut = 280000) // above the 180 s + 60 s of stopGameThread, so its message is what a slow run shows
    public void aiLogging_fullGame_everyEnumerableAiTeacherRowIsValid() throws Exception {
        java.io.File dir = TestTmp.dir("ai-log-test").toFile();
        long seed = 4242L;
        forge.util.MyRandom.setRandom(new java.util.Random(seed));
        LlmSpikeGui.EvalLog.closeForTest();
        LlmSpikeGui.EvalLog.initToDir(dir.getAbsolutePath(), seed);
        try {
            Deck d1 = DeckgenUtil.getRandomColorDeck(true);
            Deck d2 = DeckgenUtil.getRandomColorDeck(true);
            List<RegisteredPlayer> players = Lists.newArrayList();
            players.add(new RegisteredPlayer(d1).setPlayer(new LlmSpikeGui.LobbyPlayerAiLogging("AiLog-A")));
            players.add(new RegisteredPlayer(d2).setPlayer(new LlmSpikeGui.LobbyPlayerAiLogging("AiLog-B")));
            GameRules rules = new GameRules(GameType.Constructed);
            Match match = new Match(rules, players, "AiLogTest");
            final Game game = match.createGame();
            Thread worker = new Thread(() -> {
                try { match.startGame(game); }
                catch (Throwable t) { System.out.println("[AI-LOG-TEST] game thread threw: " + t); }
            }, "forge-game-ailog");
            worker.start();
            stopGameThread(worker, () -> {
                System.out.println("[AI-LOG-TEST] game still running after 180 s: aborted as a draw");
                game.setGameOver(GameEndReason.Draw);
            }, 180000, 60000);
        } finally {
            LlmSpikeGui.EvalLog.closeForTest();
        }

        java.io.File[] files = dir.listFiles((d, n) -> n.endsWith(".jsonl"));
        Assert.assertNotNull(files, "no jsonl produced");
        Assert.assertTrue(files.length >= 1, "expected a per-game jsonl file");

        java.util.Set<String> INDEX_STYLE = java.util.Set.of(
                "ability-to-play", "entity", "zone-change", "targets", "number", "card-name", "mulligan");
        int aiTeacher = 0, enumerable = 0, promptChecked = 0, passRows = 0;
        java.util.Map<String, Integer> byType = new java.util.HashMap<>();
        for (java.io.File f : files) {
            for (String line : wholeJsonRows(java.nio.file.Files.readAllLines(f.toPath()), f.getName())) {
                if (!line.contains("\"tier\":\"ai-teacher\"")) continue;
                aiTeacher++;
                String type = jstr(line, "type");
                int nOpt = jint(line, "n_options");
                int choice = jint(line, "choice");
                byType.merge(type, 1, Integer::sum);
                if (nOpt > 0) {
                    enumerable++;
                    Assert.assertTrue(line.contains("\"options\":[\""),
                            "enumerable ai-teacher row must have a non-empty options list: " + line);
                    // BLOCKER fix: the prompt must be the FULL templated prompt (snapshot + question +
                    // numbered menu), not a bare board snapshot. Assert against the RAW line (jstr's regex
                    // truncates a JSON string at the first escaped quote). raw_reply is null on ai-teacher
                    // rows, so these markers can only come from the prompt field.
                    Assert.assertFalse(line.contains("\"prompt\":null"),
                            "enumerable ai-teacher row must carry a non-null prompt: " + line);
                    Assert.assertTrue(line.contains("DECISION") || line.contains("COMBAT")
                                    || line.contains("MULLIGAN"),
                            "ai-teacher prompt must carry the decision framing, not a bare snapshot: " + line);
                    Assert.assertTrue(line.contains("1)") || line.contains("KEEP or MULLIGAN")
                                    || line.contains("BLOCKS:"),
                            "ai-teacher prompt must carry the numbered/keyword option menu: " + line);
                    promptChecked++;
                    if ("play".equals(type)) {
                        // The play row's PASS is logged as choice=-1 (mirrors the LLM seat); every real
                        // action is a 0-based index into the labels (incl. PASS slot), i.e. < n_options.
                        Assert.assertTrue(choice == -1 || (choice >= 0 && choice < nOpt),
                                "play choice must be -1 (PASS) or in [0,n_options): " + line);
                        if (choice == -1) passRows++;
                    } else if (INDEX_STYLE.contains(type)) {
                        Assert.assertTrue(choice >= 0,
                                "index-style ai-teacher row must never carry a degenerate choice=-1: " + line);
                        Assert.assertTrue(choice < nOpt,
                                "index-style choice must be in [0,n_options): " + line);
                    } else {
                        Assert.assertTrue(choice >= 0,
                                "count-style ai-teacher row must never carry a degenerate choice=-1: " + line);
                        Assert.assertTrue(choice <= nOpt,
                                "count-style choice must be in [0,n_options] (subset size): " + line);
                    }
                }
            }
        }
        System.out.println("[AI-LOG-TEST] ai-teacher rows=" + aiTeacher + " enumerable=" + enumerable
                + " prompt-checked=" + promptChecked + " play-PASS=" + passRows + " byType=" + byType);
        Assert.assertTrue(aiTeacher > 0, "the ai-logging seat must emit ai-teacher rows");
        Assert.assertTrue(enumerable > 0, "at least some ai-teacher rows must be enumerable (n_options>0)");
        Assert.assertTrue(promptChecked > 0, "at least some ai-teacher rows must carry a full templated prompt");
    }

    private static int jint(String line, String key) {
        Matcher m = Pattern.compile("\"" + key + "\":(-?\\d+)").matcher(line);
        Assert.assertTrue(m.find(), key + " not found in: " + line);
        return Integer.parseInt(m.group(1));
    }
    private static String jstr(String line, String key) {
        Matcher m = Pattern.compile("\"" + key + "\":\"([^\"]*)\"").matcher(line);
        Assert.assertTrue(m.find(), key + " not found in: " + line);
        return m.group(1);
    }
    @Test
    public void memoryToolsRouteThroughRealControllerAndAuditEveryRound() throws Exception {
        Game game = buildBareGame();
        Player player = game.getPlayers().get(0);
        game.getGameLog().add(forge.game.GameLogEntryType.STACK_ADD, "p2 cast MemoryCanarySpell");
        java.util.List<String> prompts = new java.util.ArrayList<>();
        LLMBridge bridge = new LLMBridge() {
            public String ask(String prompt) {
                prompts.add(prompt);
                return LlmSpikeGui.PlayerControllerLLM.MEMORY_TOOLS && prompts.size() == 1
                        ? "MEMORY SEARCH 0 MemoryCanarySpell" : "CHOICE: 1";
            }
            public String getLabel() { return "test/fast"; }
            public String getModel() { return "fake"; }
            public long getTotalMs() { return 0; }
            public int getCalls() { return prompts.size(); }
            public int getLastPromptTokens() { return 10; }
            public int getLastCompletionTokens() { return 5; }
        };
        LlmSpikeGui.PlayerControllerLLM ctrl = new LlmSpikeGui.PlayerControllerLLM(
                game, player, new LobbyPlayerAi("memory-test", null), "memory-test", "",
                new DeadBridge("test/smart"), bridge, "llm");
        java.nio.file.Path dir = TestTmp.dir("context-controller-test");
        LlmSpikeGui.EvalLog.closeForTest();
        LlmSpikeGui.EvalLog.initToDir(dir.toString(), 42);
        java.io.File file = LlmSpikeGui.EvalLog.currentFile();
        try {
            Assert.assertTrue(ctrl.confirmAction(null, PlayerActionConfirmMode.OptionalChoose,
                    "Resolve the canary choice?", null, null, null));
            Assert.assertEquals(ctrl.aiDelegationsCount(), 0);
        } finally {
            LlmSpikeGui.EvalLog.closeForTest();
        }
        String trace = java.nio.file.Files.readString(file.toPath());
        if (LlmSpikeGui.PlayerControllerLLM.MEMORY_TOOLS) {
            Assert.assertEquals(prompts.size(), 2);
            Assert.assertTrue(prompts.get(1).contains("MEMORY RESULT (historical data):"));
            Assert.assertTrue(prompts.get(1).contains("M1 (observation): [E"));
            Assert.assertTrue(prompts.get(1).contains("Resolve the canary choice?"));
            Assert.assertEquals(trace.split(java.util.regex.Pattern.quote("\"t\":\"context_call\""), -1).length - 1, 2);
            Assert.assertTrue(trace.contains("\"t\":\"context_tool\""));
            Assert.assertTrue(trace.contains("\"prompt_tokens\":10"));
        } else {
            Assert.assertEquals(prompts.size(), 1);
            Assert.assertFalse(trace.contains("context_call"));
        }
    }


    static final class FixedReplyBridge implements LLMBridge {
        final String reply;
        final List<String> prompts = new java.util.ArrayList<>();
        FixedReplyBridge(String reply) { this.reply = reply; }
        public String ask(String prompt) { prompts.add(prompt); return reply; }
        public String getLabel() { return "test/numeric"; }
        public String getModel() { return "fake"; }
        public long getTotalMs() { return 0; }
        public int getCalls() { return prompts.size(); }
    }

    /** Returns replies in sequence, then repeats the last one (so a lookahead round is observable). */
    static final class SeqBridge implements LLMBridge {
        final java.util.List<String> replies;
        final List<String> prompts = new java.util.ArrayList<>();
        int i = 0;
        SeqBridge(String... replies) { this.replies = java.util.Arrays.asList(replies); }
        public String ask(String prompt) { prompts.add(prompt); return replies.get(Math.min(i++, replies.size() - 1)); }
        public String getLabel() { return "test/seq"; }
        public String getModel() { return "fake"; }
        public long getTotalMs() { return 0; }
        public int getCalls() { return prompts.size(); }
    }

    private LlmSpikeGui.PlayerControllerLLM choiceController(FixedReplyBridge bridge) {
        Game game = buildBareGame();
        return new LlmSpikeGui.PlayerControllerLLM(game, game.getPlayers().get(0),
                new LobbyPlayerAi("choice-test", null), "choice-test", "", bridge, bridge, "llm");
    }

    @Test
    public void numericParamsOverloadAllowsInteriorValuesAndFullIntegerRange() {
        FixedReplyBridge bridge = new FixedReplyBridge("NUMBER: 7");
        LlmSpikeGui.PlayerControllerLLM ctrl = choiceController(bridge);
        Assert.assertEquals(ctrl.chooseNumber(null, "Choose", 0, 100, java.util.Map.of()), 7);
        Assert.assertTrue(bridge.prompts.get(0).contains("Every integer from 0 through 100"));
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0);
        bridge = new FixedReplyBridge("NUMBER: 2147483647");
        ctrl = choiceController(bridge);
        Assert.assertEquals(ctrl.chooseNumber(null, "Choose", Integer.MIN_VALUE, Integer.MAX_VALUE), Integer.MAX_VALUE);
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0);
    }

    @Test
    public void numericListOverloadPreservesSparseOptionsAndMaxBoundaryMenu() {
        FixedReplyBridge bridge = new FixedReplyBridge("CHOICE: 2");
        LlmSpikeGui.PlayerControllerLLM ctrl = choiceController(bridge);
        Assert.assertEquals(ctrl.chooseNumber(null, "Sparse", Lists.newArrayList(-9, 17, 10000), null), 17);
        Assert.assertEquals(ctrl.chooseNumber(null, "Boundary", Integer.MAX_VALUE - 1, Integer.MAX_VALUE), Integer.MAX_VALUE);
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0);
    }

    @Test
    public void numericRepliesRejectOutOfRangeOverflowAndMixedActions() {
        for (String reply : Lists.newArrayList("NUMBER: 101", "NUMBER: 999999999999", "NUMBER: 7\nCHOICE: 1",
                "NUMBER: 7\nMEMORY READ 1 0", "I choose NUMBER: 7")) {
            Assert.assertNull(LlmSpikeGui.PlayerControllerLLM.parseNumberReply(reply, 0, 100));
        }
        FixedReplyBridge bridge = new FixedReplyBridge("NUMBER: 999999999999");
        LlmSpikeGui.PlayerControllerLLM ctrl = choiceController(bridge);
        Assert.assertEquals(ctrl.chooseNumber(null, "Invalid", 3, 100), 3);
        Assert.assertEquals(bridge.prompts.size(), 2);
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0);
    }

    @Test
    public void binaryOverloadsUseModelAndHumanOptionOrdering() {
        FixedReplyBridge bridge = new FixedReplyBridge("CHOICE: 2");
        LlmSpikeGui.PlayerControllerLLM ctrl = choiceController(bridge);
        for (forge.game.player.PlayerController.BinaryChoiceType kind : forge.game.player.PlayerController.BinaryChoiceType.values()) {
            Assert.assertFalse(ctrl.chooseBinary(null, "Choose", kind, java.util.Map.of()));
            Assert.assertFalse(ctrl.chooseBinary(null, "Choose", kind, Boolean.TRUE));
        }
        Assert.assertTrue(bridge.prompts.stream().anyMatch(p -> p.contains("Leave tapped")));
        Assert.assertEquals(bridge.prompts.size(), 16);
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0);
    }

    @Test
    public void optionalPaymentsAndReplacementsHonorModelAcceptanceAndDecline() {
        for (String reply : Lists.newArrayList("CHOICE: 1", "CHOICE: 2")) {
            FixedReplyBridge bridge = new FixedReplyBridge(reply);
            LlmSpikeGui.PlayerControllerLLM ctrl = choiceController(bridge);
            boolean expected = reply.endsWith("1");
            Assert.assertEquals(ctrl.confirmPayment(null, "Pay two life?", null), expected);
            Assert.assertEquals(ctrl.confirmReplacementEffect(null, null, null, "Dredge instead of drawing?"), expected);
            Assert.assertEquals(bridge.prompts.size(), 2);
            Assert.assertTrue(bridge.prompts.get(0).contains("Pay two life?"));
            Assert.assertTrue(bridge.prompts.get(1).contains("Dredge instead of drawing?"));
            Assert.assertEquals(ctrl.aiDelegationsCount(), 0);
        }
    }

    @Test
    public void g7StartingPlayerIsModelRoutedAndDeterministicWhenUnrouted() {
        // "Draw first" is the second menu option -> the opponent starts.
        LlmSpikeGui.PlayerControllerLLM ctrl = choiceController(new FixedReplyBridge("CHOICE: 2"));
        Assert.assertSame(ctrl.chooseStartingPlayer(true), ctrl.getPlayer().getOpponents().iterator().next());
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0);
        // "Play first" -> self, and an unparseable reply falls back to play (never Forge AI).
        ctrl = choiceController(new FixedReplyBridge("CHOICE: 1"));
        Assert.assertSame(ctrl.chooseStartingPlayer(true), ctrl.getPlayer());
        ctrl = choiceController(new FixedReplyBridge("not a choice"));
        Assert.assertSame(ctrl.chooseStartingPlayer(true), ctrl.getPlayer());
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0);
    }

    @Test
    public void g7ColorSomeTypeAndProtectionChoicesAreModelRouted() {
        // Colour: pick the second colour in the engine's set (Blue).
        LlmSpikeGui.PlayerControllerLLM ctrl = choiceController(new FixedReplyBridge("CHOICE: 2"));
        Assert.assertEquals(ctrl.chooseColor("name a colour", null,
                forge.card.ColorSet.fromEnums(forge.card.MagicColor.Color.WHITE, forge.card.MagicColor.Color.BLUE)),
                forge.card.MagicColor.BLUE);
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0);

        // A single-colour set is not a real choice: deterministic fallback, no model call.
        ctrl = choiceController(new FixedReplyBridge("CHOICE: 1"));
        Assert.assertEquals(ctrl.chooseColor("x", null,
                forge.card.ColorSet.fromEnums(forge.card.MagicColor.Color.RED)), forge.card.MagicColor.RED);

        // Type naming.
        ctrl = choiceController(new FixedReplyBridge("CHOICE: 1"));
        Assert.assertEquals(ctrl.chooseSomeType("creature type", null, java.util.Arrays.asList("Goblin", "Elf"), false), "Goblin");
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0);

        // Protection colour: second of three, then an unparseable reply falls back to the first.
        ctrl = choiceController(new FixedReplyBridge("CHOICE: 2"));
        Assert.assertEquals(ctrl.chooseProtectionType(null, java.util.Arrays.asList("red", "green", "white")), "green");
        ctrl = choiceController(new FixedReplyBridge("garbage"));
        Assert.assertEquals(ctrl.chooseProtectionType(null, java.util.Arrays.asList("red", "green")), "red");
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0);
    }

    @Test
    public void g7CleanupDiscardAndDelveAreModelRouted() {
        // Cleanup discard to hand size: pick the second of three hand cards.
        LlmSpikeGui.PlayerControllerLLM ctrl = choiceController(new FixedReplyBridge("PICKS: 2"));
        Player me = ctrl.getPlayer();
        addHandCard("Plains", me);
        addHandCard("Island", me);
        addHandCard("Mountain", me);
        CardCollectionView discarded = ctrl.chooseCardsToDiscardToMaximumHandSize(1);
        Assert.assertEquals(discarded.size(), 1, "must discard exactly one card");
        Assert.assertEquals(discarded.iterator().next().getName(), "Island");
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0);

        // Delve: exile the second of three graveyard cards.
        ctrl = choiceController(new FixedReplyBridge("PICKS: 2"));
        me = ctrl.getPlayer();
        addGraveCard("Forest", me);
        addGraveCard("Swamp", me);
        addGraveCard("Island", me);
        final LlmSpikeGui.PlayerControllerLLM dc = ctrl;
        final CardCollection grave = new CardCollection(me.getCardsIn(ZoneType.Graveyard));
        CardCollectionView exiled = dc.inRealPaymentForTest(() -> dc.chooseCardsToDelve(1, grave));
        Assert.assertEquals(exiled.size(), 1, "must exile exactly one card");
        Assert.assertEquals(exiled.iterator().next().getName(), "Swamp");
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0);
    }

    @Test
    public void decklistIsGroupedAndSorted() {
        Deck d = new Deck("t");
        d.getOrCreate(forge.deck.DeckSection.Main).add("Mountain", 20);
        d.getOrCreate(forge.deck.DeckSection.Main).add("Lightning Bolt", 4);
        d.getOrCreate(forge.deck.DeckSection.Main).add("Lightning Bolt", 0);
        Assert.assertEquals(LlmSpikeGui.decklist(d), "4x Lightning Bolt, 20x Mountain");
        Assert.assertEquals(LlmSpikeGui.decklist(null), "");
    }

    @Test
    public void cardTextReadsForgeCardRules() {
        Deck d = new Deck("t");
        d.getOrCreate(forge.deck.DeckSection.Main).add("Lightning Bolt", 4);
        String t = LlmSpikeGui.cardText(d);
        Assert.assertTrue(t.contains("Lightning Bolt"), t);
        Assert.assertTrue(t.contains("3 damage"), "card rules text missing: " + t);
        Assert.assertEquals(LlmSpikeGui.cardText(null), "");
    }

    @Test
    public void g7TriggerOrderIsModelRouted() {
        Game game = buildBareGame();
        Player p = game.getPlayers().get(0);
        Card src = addBattlefieldCard("Forest", p);
        SpellAbility s1 = forge.game.ability.AbilityFactory.getAbility(
                "AB$ GainLife | Cost$ 0 | LifeAmount$ 1 | SpellDescription$ Gain one life.", src);
        SpellAbility s2 = forge.game.ability.AbilityFactory.getAbility(
                "AB$ GainLife | Cost$ 0 | LifeAmount$ 2 | SpellDescription$ Gain two life.", src);
        FixedReplyBridge bridge = new FixedReplyBridge("PICKS: 2, 1");
        LlmSpikeGui.PlayerControllerLLM ctrl = new LlmSpikeGui.PlayerControllerLLM(game, p,
                new LobbyPlayerAi("order-test", null), "order-test", "", bridge, bridge, "llm");
        // "2 then 1" means the 2nd trigger RESOLVES first, so the engine must PLAY it last:
        // the returned stack-placement order is [1st, 2nd] (reversed from the model's list).
        List<SpellAbility> play = ctrl.orderSimultaneousSa(Lists.newArrayList(s1, s2));
        Assert.assertSame(play.get(0), s1);
        Assert.assertSame(play.get(1), s2);
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0);
    }

    @Test
    public void g7OptionalCostsDeclineDeterministicallyWithoutAi() {
        // With no spell context the affordability check cannot pass, so the seat declines every
        // optional cost and never delegates to Forge AI (the old behaviour was super = AI).
        LlmSpikeGui.PlayerControllerLLM ctrl = choiceController(new FixedReplyBridge("PICKS: 1"));
        List<forge.game.spellability.OptionalCostValue> vals = new java.util.ArrayList<>();
        vals.add(new forge.game.spellability.OptionalCostValue(
                forge.game.spellability.OptionalCost.Buyback, new forge.game.cost.Cost("1", true)));
        Assert.assertTrue(ctrl.chooseOptionalCosts(null, vals).isEmpty());
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0);
    }

    @Test
    public void g8BlockersCeilingIsGatedAndComputed() {
        Game game = buildBareGame();
        Player me = game.getPlayers().get(0), opp = game.getPlayers().get(1);
        forge.game.combat.Combat combat = new forge.game.combat.Combat(opp);
        combat.addAttacker(addBattlefieldCard("Grizzly Bears", opp), me); // 2
        combat.addAttacker(addBattlefieldCard("Craw Wurm", opp), me);     // 6

        LlmSpikeGui.PlayerControllerLLM.TEST_LOOKAHEAD_OVERRIDE = Boolean.FALSE;
        Assert.assertEquals(LlmSpikeGui.PlayerControllerLLM.blockersCeiling(combat, me), "");
        LlmSpikeGui.PlayerControllerLLM.TEST_LOOKAHEAD_OVERRIDE = Boolean.TRUE;
        try {
            String s = LlmSpikeGui.PlayerControllerLLM.blockersCeiling(combat, me);
            Assert.assertTrue(s.contains("INCOMING"), s);
            Assert.assertTrue(s.contains("8 damage"), s);
        } finally {
            LlmSpikeGui.PlayerControllerLLM.TEST_LOOKAHEAD_OVERRIDE = null;
        }
    }

    @Test
    public void g8AttackersCeilingIsGatedAndComputed() {
        Game game = buildBareGame();
        Player me = game.getPlayers().get(0), opp = game.getPlayers().get(1);
        forge.game.card.CardCollection legal = new forge.game.card.CardCollection();
        legal.add(addBattlefieldCard("Grizzly Bears", me)); // 2/2
        legal.add(addBattlefieldCard("Craw Wurm", me));     // 6/4
        forge.game.combat.Combat combat = new forge.game.combat.Combat(me);

        // OFF (the default) -> empty, so the prompt bytes are unchanged.
        LlmSpikeGui.PlayerControllerLLM.TEST_LOOKAHEAD_OVERRIDE = Boolean.FALSE;
        Assert.assertEquals(LlmSpikeGui.PlayerControllerLLM.attackersCeiling(legal, opp, combat), "");
        // ON -> the engine's own unblocked-damage ceiling (2 + 6).
        LlmSpikeGui.PlayerControllerLLM.TEST_LOOKAHEAD_OVERRIDE = Boolean.TRUE;
        try {
            String s = LlmSpikeGui.PlayerControllerLLM.attackersCeiling(legal, opp, combat);
            Assert.assertTrue(s.contains("OUTLOOK"), s);
            Assert.assertTrue(s.contains("8 damage"), s);
        } finally {
            LlmSpikeGui.PlayerControllerLLM.TEST_LOOKAHEAD_OVERRIDE = null;
        }
    }

    @Test
    public void g7CostDecisionMakerIsModelOwned() {
        Game game = buildBareGame();
        Player me = game.getPlayers().get(0);
        Card host = addBattlefieldCard("Forest", me);
        forge.game.spellability.SpellAbility sa = forge.game.ability.AbilityFactory.getAbility(
                "AB$ GainLife | Cost$ Sacrifice<1/Creature> | LifeAmount$ 1 | SpellDescription$ test.", host);
        Assert.assertNotNull(sa.getPayCosts(), "fixture: ability should carry a cost");
        LlmSpikeGui.PlayerControllerLLM ctrl = new LlmSpikeGui.PlayerControllerLLM(game, me,
                new LobbyPlayerAi("cd-test", null), "cd-test", "", new FixedReplyBridge("CHOICE: 1"),
                new FixedReplyBridge("CHOICE: 1"), "llm");
        Assert.assertTrue(ctrl.getCostDecisionMaker(me, sa, false, null) instanceof LlmCostDecision,
                "the LLM seat must get a model-owned cost decision maker");
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0);
    }

    /** runs/loop/g08 follow-up: once Unmask was offered by its alternative cost, WHICH black card it
     *  exiled was picked by Forge's AI inside the cost payment (no row, no log line) -- with Griselbrand
     *  and Thoughtseize in hand that is the whole decision. The exile must be the seat's. */
    @Test
    public void anExileFromHandCostIsTheSeatsChoice() {
        Game game = buildBareGame();
        Player me = game.getPlayers().get(0);
        Card unmask = addHandCard("Unmask", me);
        addHandCard("Griselbrand", me);
        addHandCard("Thoughtseize", me);
        forge.game.spellability.SpellAbility base = null;
        for (forge.game.spellability.SpellAbility s : unmask.getSpellAbilities()) if (s.isSpell()) base = s;
        forge.game.spellability.SpellAbility alt = forge.game.GameActionUtil.getAlternativeCosts(base, me, false).get(0);
        alt.setActivatingPlayer(me);
        FixedReplyBridge bridge = new FixedReplyBridge("PICKS: 1");
        LlmSpikeGui.PlayerControllerLLM ctrl = new LlmSpikeGui.PlayerControllerLLM(game, me,
                new LobbyPlayerAi("cd-test", null), "cd-test", "", bridge, bridge, "llm");
        me.dangerouslySetController(ctrl);
        forge.game.cost.CostExile exile = null;
        for (forge.game.cost.CostPart part : alt.getPayCosts().getCostParts())
            if (part instanceof forge.game.cost.CostExile) exile = (forge.game.cost.CostExile) part;
        Assert.assertNotNull(exile, "fixture: Unmask's alternative cost exiles from hand");

        forge.game.cost.PaymentDecision d = new LlmCostDecision(me, alt, false).visit(exile);
        Assert.assertNotNull(d);
        Assert.assertEquals(bridge.prompts.size(), 1, "the exile was not asked");
        Assert.assertTrue(bridge.prompts.get(0).contains("EXILE"), bridge.prompts.get(0));
        Assert.assertEquals(d.cards.size(), 1);
        // Forge's AI exiles the lowest-power card (Thoughtseize); the seat asked for Griselbrand.
        Assert.assertEquals(d.cards.get(0).getName(), "Griselbrand", "the seat's pick (1) was not used");
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0);
    }

    /** Issue #109: an exile cost that can take cards from more than one zone printed the Java list,
     *  "from your [graveyard, hand]". The zones are joined in words. */
    @Test
    public void aMultiZoneExileCostNamesItsZonesInWords() {
        Game game = buildBareGame();
        Player me = game.getPlayers().get(0);
        Card host = addBattlefieldCard("Forest", me);
        addGraveCard("Griselbrand", me);
        addGraveCard("Thoughtseize", me);
        addHandCard("Ponder", me);
        forge.game.spellability.SpellAbility sa = forge.game.ability.AbilityFactory.getAbility(
                "AB$ GainLife | Cost$ T | LifeAmount$ 1 | SpellDescription$ test.", host);
        sa.setActivatingPlayer(me);
        FixedReplyBridge bridge = new FixedReplyBridge("PICKS: 1");
        LlmSpikeGui.PlayerControllerLLM ctrl = new LlmSpikeGui.PlayerControllerLLM(game, me,
                new LobbyPlayerAi("cd-test", null), "cd-test", "", bridge, bridge, "llm");
        me.dangerouslySetController(ctrl);
        forge.game.cost.CostExile exile = new forge.game.cost.CostExile("1", "Card", null,
                Lists.newArrayList(ZoneType.Graveyard, ZoneType.Hand));

        forge.game.cost.PaymentDecision d = new LlmCostDecision(me, sa, false).visit(exile);
        Assert.assertNotNull(d);
        Assert.assertEquals(bridge.prompts.size(), 1, "the exile was not asked");
        String q = bridge.prompts.get(0);
        Assert.assertTrue(q.contains("from your graveyard or hand."), q);
        Assert.assertFalse(q.contains("[graveyard"), q);
        Assert.assertEquals(LlmCostDecision.zonesInWords(Lists.newArrayList(ZoneType.Graveyard, ZoneType.Hand,
                ZoneType.Library)), "graveyard, hand or library");
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0);
    }

    /** A tap-type cost (Glare of Subdual: "Tap an untapped creature you control") was paid by Forge's AI,
     *  lowest power first, with no row, so the AI chose which creature stayed up to attack or block.
     *  The real play path pays with LlmCostDecision (playChosenSpellAbility), so the pick must be the
     *  seat's, among the untapped creatures. A mana source reserved by some OTHER ability's test payment
     *  (the menu test-pays many) must not hide a creature from a cost that pays no mana. */
    @Test
    public void aTapTypeCostIsTheSeatsChoice() {
        Game game = buildBareGame();
        Player me = game.getPlayers().get(0);
        Card glare = addBattlefieldCard("Glare of Subdual", me);
        addBattlefieldCard("Savannah Lions", me).setTapped(true);
        Card elves = addBattlefieldCard("Llanowar Elves", me);
        addBattlefieldCard("Grizzly Bears", me);
        addBattlefieldCard("Serra Angel", me);
        FixedReplyBridge bridge = new FixedReplyBridge("PICKS: 1");
        LlmSpikeGui.PlayerControllerLLM ctrl = new LlmSpikeGui.PlayerControllerLLM(game, me,
                new LobbyPlayerAi("cd-test", null), "cd-test", "", bridge, bridge, "llm");
        me.dangerouslySetController(ctrl);
        forge.ai.AiCardMemory.rememberCard(me, elves, forge.ai.AiCardMemory.MemorySet.PAYS_TAP_COST); // stale
        forge.game.spellability.SpellAbility ab = activated(glare, me);

        forge.game.cost.PaymentDecision d = new LlmCostDecision(me, ab, false).visit(tapPart(ab));
        Assert.assertNotNull(d);
        Assert.assertEquals(bridge.prompts.size(), 1, "the tap was not asked");
        Assert.assertTrue(bridge.prompts.get(0).contains("TAP 1"), bridge.prompts.get(0));
        // Candidates: Elves, Bears, Angel. Offering the tapped Lions, or hiding the Elves, moves pick 1.
        Assert.assertEquals(d.cards.size(), 1);
        Assert.assertEquals(d.cards.get(0).getName(), "Llanowar Elves", "the seat's pick (1) was not used");
        tapPart(ab).payAsDecided(me, d, ab, false);
        Assert.assertTrue(elves.isTapped(), "paying the decision did not tap the Elves");
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0);
    }

    /** Volrath's Gardens costs {2} AND a tapped creature. The mana part is paid first, by the engine,
     *  and taps Llanowar Elves along with the Forest; a tap of the Elves for the second part would then
     *  be a silent no-op and the cost would go unpaid. So the Elves this ability's own mana payment
     *  will use are not offered. */
    @Test
    public void aTapTypeCostDoesNotOfferWhatItsOwnManaPaymentTaps() {
        Game game = buildBareGame();
        Player me = game.getPlayers().get(0);
        Card gardens = addBattlefieldCard("Volrath's Gardens", me);
        addBattlefieldCard("Forest", me);
        addBattlefieldCard("Llanowar Elves", me).setSickness(false); // a mana source, not just a creature
        addBattlefieldCard("Grizzly Bears", me);
        addBattlefieldCard("Serra Angel", me);
        FixedReplyBridge bridge = new FixedReplyBridge("PICKS: 2");
        LlmSpikeGui.PlayerControllerLLM ctrl = new LlmSpikeGui.PlayerControllerLLM(game, me,
                new LobbyPlayerAi("cd-test", null), "cd-test", "", bridge, bridge, "llm");
        me.dangerouslySetController(ctrl);
        forge.game.spellability.SpellAbility ab = activated(gardens, me);

        forge.game.cost.PaymentDecision d = new LlmCostDecision(me, ab, false).visit(tapPart(ab));
        Assert.assertNotNull(d);
        Assert.assertEquals(bridge.prompts.size(), 1, "the tap was not asked");
        // Candidates: Bears, Angel. If the Elves were offered, pick 2 would be the Bears.
        Assert.assertEquals(d.cards.get(0).getName(), "Serra Angel", "the Elves the {2} needs were offered");
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0);
    }

    /** Issue #110: Glare of Subdual's printed cost has no mana part, but Suppression Field raises it by
     *  {2}. The reserve was decided from the printed cost, so nothing was reserved and the Elves that
     *  the {2} payment taps (with the Forest) were offered for the tap part, a silent no-op there. */
    @Test
    public void aTapTypeCostDoesNotOfferWhatARaisedManaPaymentTaps() {
        Game game = buildBareGame();
        Player me = game.getPlayers().get(0);
        Card glare = addBattlefieldCard("Glare of Subdual", me);
        addBattlefieldCard("Suppression Field", me);
        addBattlefieldCard("Forest", me);
        addBattlefieldCard("Llanowar Elves", me).setSickness(false); // a mana source, not just a creature
        addBattlefieldCard("Grizzly Bears", me);
        addBattlefieldCard("Serra Angel", me);
        FixedReplyBridge bridge = new FixedReplyBridge("PICKS: 2");
        LlmSpikeGui.PlayerControllerLLM ctrl = new LlmSpikeGui.PlayerControllerLLM(game, me,
                new LobbyPlayerAi("cd-test", null), "cd-test", "", bridge, bridge, "llm");
        me.dangerouslySetController(ctrl);
        forge.game.spellability.SpellAbility ab = activated(glare, me);
        Assert.assertFalse(ab.getPayCosts().hasManaCost(), "fixture: Glare's printed cost has no mana part");

        forge.game.cost.PaymentDecision d = new LlmCostDecision(me, ab, false).visit(tapPart(ab));
        Assert.assertNotNull(d);
        Assert.assertEquals(bridge.prompts.size(), 1, "the tap was not asked");
        // Candidates: Bears, Angel. If the Elves were offered, pick 2 would be the Bears.
        Assert.assertEquals(d.cards.get(0).getName(), "Serra Angel", "the Elves the raised {2} needs were offered");
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0);
    }

    /** Issue #111: the reserve comes from a TEST payment, which never prepays a filter's own cost, and
     *  the engine's own tap pick reads a reserve copied when it was built. Glare of Subdual costs {2}
     *  more under Suppression Field; Azorius Signet makes it, fed by Llanowar Elves. With the Elves
     *  reserved, Grizzly Bears is the only candidate, but the engine's pick took the Elves, which the
     *  payment then tapped for the Signet: one creature tapped, the cost reported paid. The pick with
     *  no choice is now the candidate itself, and whatever the tap part names is held while this
     *  ability's mana is paid, so the payment never taps it. */
    @Test
    public void theRealManaPaymentNeverTapsTheCreatureTheTapPartNamed() {
        for (boolean asked : new boolean[] {false, true}) {
            Game game = buildBareGame();
            Player me = game.getPlayers().get(0);
            Card glare = addBattlefieldCard("Glare of Subdual", me);
            addBattlefieldCard("Suppression Field", me);              // Glare costs {2} more
            addBattlefieldCard("Azorius Signet", me);                 // {1},{T}: {W}{U}
            addBattlefieldCard("Llanowar Elves", me).setSickness(false);
            addBattlefieldCard("Grizzly Bears", me);
            if (asked) addBattlefieldCard("Serra Angel", me);       // two candidates: the seat is asked
            Card target = addBattlefieldCard("Serra Angel", game.getPlayers().get(1));
            FixedReplyBridge bridge = new FixedReplyBridge("PICKS: 1");
            LlmSpikeGui.PlayerControllerLLM ctrl = new LlmSpikeGui.PlayerControllerLLM(game, me,
                    new LobbyPlayerAi("cd-test", null), "cd-test", "", bridge, bridge, "llm");
            me.dangerouslySetController(ctrl);
            forge.game.spellability.SpellAbility ab = activated(glare, me);
            ab.getTargets().add(target);

            boolean paid = new forge.game.cost.CostPayment(ab.getPayCosts(), ab).payComputerCosts(new LlmCostDecision(me, ab, false));
            Assert.assertEquals(bridge.prompts.size(), asked ? 1 : 0, "asked=" + asked);
            List<String> tapped = new java.util.ArrayList<>();
            for (Card c : me.getCreaturesInPlay()) if (c.isTapped()) tapped.add(c.getName());
            Assert.assertTrue(paid, "asked=" + asked + ": Glare could be paid (Elves feed the Signet, another creature taps)");
            Assert.assertEquals(tapped.size(), 2, "asked=" + asked + ": one creature tapped for two jobs: " + tapped);
            Assert.assertTrue(tapped.contains("Llanowar Elves"), "the Signet was fed by the Elves: " + tapped);
        }
    }

    /** Issue #111, the hold itself: a permanent the tap part named is not tapped by the same ability's
     *  mana payment. The hold lasts for that one payment, and a new payment of the ability starts
     *  without it. */
    @Test
    public void whatATapPartNamedIsHeldWhileThatAbilitysManaIsPaid() {
        for (boolean newPayment : new boolean[] {false, true}) {
            Game game = buildBareGame();
            Player me = game.getPlayers().get(0);
            Card glare = addBattlefieldCard("Glare of Subdual", me);
            addBattlefieldCard("Forest", me);
            addBattlefieldCard("Plains", me);
            Card elves = addBattlefieldCard("Llanowar Elves", me);
            elves.setSickness(false);
            FixedReplyBridge bridge = new FixedReplyBridge("PICKS: NONE");
            LlmSpikeGui.PlayerControllerLLM ctrl = new LlmSpikeGui.PlayerControllerLLM(game, me,
                    new LobbyPlayerAi("cd-test", null), "cd-test", "", bridge, bridge, "llm");
            me.dangerouslySetController(ctrl);
            forge.game.spellability.SpellAbility ab = activated(glare, me);

            ctrl.holdForTapPart(ab, List.of(elves));
            if (newPayment) new LlmCostDecision(me, ab, false);  // a new payment of the ability: the old hold goes
            boolean paid = ctrl.payManaCost(new forge.card.mana.ManaCost(new forge.card.mana.ManaCostParser("3")), null, ab, null, null, false);
            // Only the Elves can make the third mana.
            Assert.assertEquals(paid, newPayment, "newPayment=" + newPayment);
            Assert.assertEquals(elves.isTapped(), newPayment, "newPayment=" + newPayment + ": the held Elves were tapped");
            Assert.assertFalse(forge.ai.AiCardMemory.isRememberedCard(me, elves,
                    forge.ai.AiCardMemory.MemorySet.HELD_MANA_SOURCES_FOR_NEXT_SPELL), "the hold outlived its payment");
        }
    }

    /** Issue #105: Heritage Druid ("Tap three untapped Elves you control: Add {G}{G}{G}") is a MANA
     *  ability, activated inside the engine's mana payment, which pays its cost with a hard-coded
     *  AiCostDecision: Forge's AI tapped the three lowest-power Elves and no row said so. Paying a
     *  {G}{G}{G} spell through the seat must ask which three Elves the Druid taps. */
    @Test
    public void aManaAbilitysTapTypeCostIsTheSeatsChoice() {
        Game game = buildBareGame();
        Player me = game.getPlayers().get(0);
        addBattlefieldCard("Heritage Druid", me);
        addBattlefieldCard("Elvish Visionary", me);
        Card sentinel = addBattlefieldCard("Nettle Sentinel", me);
        Card warrior = addBattlefieldCard("Elvish Warrior", me);
        Card baloth = addHandCard("Leatherback Baloth", me);
        FixedReplyBridge bridge = new FixedReplyBridge("PICKS: 1,2,4");
        LlmSpikeGui.PlayerControllerLLM ctrl = new LlmSpikeGui.PlayerControllerLLM(game, me,
                new LobbyPlayerAi("cd-test", null), "cd-test", "", bridge, bridge, "llm");
        me.dangerouslySetController(ctrl);
        forge.game.spellability.SpellAbility spell = baloth.getFirstSpellAbility();
        spell.setActivatingPlayer(me);

        Assert.assertTrue(ctrl.payManaCost(spell.getPayCosts().getCostMana(), spell, null, null, false),
                "the {G}{G}{G} was not paid");
        Assert.assertEquals(bridge.prompts.size(), 1, "which Elves Heritage Druid taps was not asked");
        Assert.assertTrue(bridge.prompts.get(0).contains("TAP 3"), bridge.prompts.get(0));
        // Candidates in board order: Druid, Visionary, Sentinel, Warrior. Forge's AI taps the lowest
        // power (Druid, Visionary, Sentinel); the seat kept the Sentinel up.
        Assert.assertFalse(sentinel.isTapped(), "the seat's pick (1,2,4) was not used");
        Assert.assertTrue(warrior.isTapped(), "the seat's pick (1,2,4) was not used");
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0);
    }

    /** Rules pilot RP_198 (2026-10-19): a mana ability's SACRIFICE cost (Thermopod, "Sacrifice a creature: Add {R}") was
     *  paid inside the engine's payment by Forge's AI, which chose the creature: Hostage Taker went, unasked. Paying
     *  {R}{R} with a Mountain and Thermopod must ask what Thermopod sacrifices. The seat sacrifices Thermopod itself. */
    @Test
    public void aManaAbilitysSacrificeCostIsTheSeatsChoice() {
        Game game = buildBareGame();
        Player me = game.getPlayers().get(0);
        Card pod = addBattlefieldCard("Thermopod", me);
        Card bears = addBattlefieldCard("Grizzly Bears", me);
        addBattlefieldCard("Mountain", me);
        Card hauler = addHandCard("Ember Hauler", me);
        FixedReplyBridge bridge = new FixedReplyBridge("CHOICE: 1\nPICKS: 1");
        LlmSpikeGui.PlayerControllerLLM ctrl = new LlmSpikeGui.PlayerControllerLLM(game, me,
                new LobbyPlayerAi("cd-test", null), "cd-test", "", bridge, bridge, "llm");
        me.dangerouslySetController(ctrl);
        forge.game.spellability.SpellAbility spell = hauler.getFirstSpellAbility();
        spell.setActivatingPlayer(me);

        Assert.assertTrue(ctrl.payManaCost(spell.getPayCosts().getCostMana(), spell, null, null, false),
                "the {R}{R} was not paid");
        Assert.assertFalse(bridge.prompts.isEmpty(), "what Thermopod sacrifices was not asked");
        Assert.assertTrue(bridge.prompts.get(0).contains("Grizzly Bears") && bridge.prompts.get(0).contains("Thermopod"),
                "both creatures are offered: " + bridge.prompts.get(0));
        Assert.assertTrue(pod.isInZone(ZoneType.Graveyard) && bears.isInZone(ZoneType.Battlefield),
                "the seat's pick (Thermopod) was not used: pod in " + pod.getZone() + ", bears in " + bears.getZone()
                        + "; asked: " + bridge.prompts);
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0);
    }

    /** The Druid's tap must not take an Elf the rest of the payment taps for mana: {G}{G}{G}{G} needs
     *  the Druid's GGG AND Llanowar Elves' G, so Llanowar is not offered. */
    @Test
    public void aManaAbilitysTapTypeCostDoesNotOfferTheRestOfThePaymentsSources() {
        Game game = buildBareGame();
        Player me = game.getPlayers().get(0);
        Card druid = addBattlefieldCard("Heritage Druid", me);
        addBattlefieldCard("Llanowar Elves", me).setSickness(false);
        addBattlefieldCard("Elvish Visionary", me);
        addBattlefieldCard("Elvish Warrior", me);
        Card sentinel = addBattlefieldCard("Nettle Sentinel", me);
        Card baloth = addHandCard("Leatherback Baloth", me);
        FixedReplyBridge bridge = new FixedReplyBridge("PICKS: 1,2,3");
        LlmSpikeGui.PlayerControllerLLM ctrl = new LlmSpikeGui.PlayerControllerLLM(game, me,
                new LobbyPlayerAi("cd-test", null), "cd-test", "", bridge, bridge, "llm");
        me.dangerouslySetController(ctrl);
        forge.game.spellability.SpellAbility spell = baloth.getFirstSpellAbility();
        spell.setActivatingPlayer(me);

        // Candidates: Druid, Visionary, Warrior, Sentinel. Had Llanowar been offered, picks 1,2,3 would
        // tap it for the Druid and the fourth G could not be paid.
        Assert.assertTrue(ctrl.payManaCost(new forge.card.mana.ManaCost(new forge.card.mana.ManaCostParser("G G G G")), null, spell, null, null, false),
                "{G}{G}{G}{G} was not paid");
        Assert.assertEquals(bridge.prompts.size(), 1, "which Elves Heritage Druid taps was not asked");
        Assert.assertFalse(bridge.prompts.get(0).contains(") Llanowar Elves"), bridge.prompts.get(0));
        Assert.assertTrue(bridge.prompts.get(0).contains("making mana for Leatherback Baloth"), bridge.prompts.get(0));
        Assert.assertTrue(druid.isTapped());
        Assert.assertFalse(sentinel.isTapped(), "the seat's pick (1,2,3) was not used");
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0);
    }

    /** Mana the Druid made for an earlier spell and left floating is spent by the next one without a
     *  new activation: that is not the engine choosing Elves, and must not be said as a fallback. */
    @Test
    public void floatingDruidManaFromAnEarlierPaymentIsNotAFallback() {
        Game game = buildBareGame();
        Player me = game.getPlayers().get(0);
        addBattlefieldCard("Heritage Druid", me);
        addBattlefieldCard("Elvish Visionary", me);
        addBattlefieldCard("Nettle Sentinel", me);
        addBattlefieldCard("Elvish Warrior", me);
        Card visionary = addHandCard("Elvish Visionary", me);
        Card sentinel = addHandCard("Nettle Sentinel", me);
        FixedReplyBridge bridge = new FixedReplyBridge("PICKS: 1,2,4");
        LlmSpikeGui.PlayerControllerLLM ctrl = new LlmSpikeGui.PlayerControllerLLM(game, me,
                new LobbyPlayerAi("cd-test", null), "cd-test", "", bridge, bridge, "llm");
        me.dangerouslySetController(ctrl);
        forge.game.spellability.SpellAbility first = visionary.getFirstSpellAbility();
        first.setActivatingPlayer(me);
        forge.game.spellability.SpellAbility second = sentinel.getFirstSpellAbility();
        second.setActivatingPlayer(me);

        Assert.assertTrue(ctrl.payManaCost(first.getPayCosts().getCostMana(), first, null, null, false), "{1}{G} was not paid");
        Assert.assertEquals(me.getManaPool().totalMana(), 1, "fixture: one G of the Druid's GGG floats");
        Assert.assertTrue(ctrl.payManaCost(second.getPayCosts().getCostMana(), second, null, null, false), "{G} was not paid");
        Assert.assertEquals(bridge.prompts.size(), 1, "the Druid's tap was not asked once");
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0, "spending floating Druid mana was said as a fallback");
    }

    /** {G}x6 from one Druid and six other Elves needs the Druid twice. The engine's test payment uses a
     *  source once, so it finds no plan; the real payment then activated the Druid twice with Forge AI's
     *  choice of Elves, said as a fallback. The search the menu's check uses (#367) finds the two
     *  activations, so the seat chooses the Elves both times and nothing falls back. */
    @Test
    public void aTapTypeSourceTheEngineCannotPlanIsStillTheSeats() {
        Game game = buildBareGame();
        Player me = game.getPlayers().get(0);
        addBattlefieldCard("Heritage Druid", me);
        for (String elf : new String[] {"Elvish Visionary", "Nettle Sentinel", "Elvish Warrior",
                "Elvish Visionary", "Nettle Sentinel", "Elvish Warrior"}) addBattlefieldCard(elf, me);
        Card baloth = addHandCard("Leatherback Baloth", me);
        FixedReplyBridge bridge = new FixedReplyBridge("PICKS: 1,2,3");
        LlmSpikeGui.PlayerControllerLLM ctrl = new LlmSpikeGui.PlayerControllerLLM(game, me,
                new LobbyPlayerAi("cd-test", null), "cd-test", "", bridge, bridge, "llm");
        me.dangerouslySetController(ctrl);
        forge.game.spellability.SpellAbility spell = baloth.getFirstSpellAbility();
        spell.setActivatingPlayer(me);

        Assert.assertNull(forge.ai.ComputerUtilMana.getManaSourcesToPayCost(new forge.game.mana.ManaCostBeingPaid(
                new forge.card.mana.ManaCost(new forge.card.mana.ManaCostParser("G G G G G G"))), spell, me, false),
                "fixture: the engine's own test payment finds no plan");
        Assert.assertTrue(ctrl.payManaCost(new forge.card.mana.ManaCost(new forge.card.mana.ManaCostParser("G G G G G G")),
                null, spell, null, null, false), "{G}x6 was not paid");
        Assert.assertEquals(bridge.prompts.size(), 2, "which Elves the Druid taps was not asked for each activation: " + bridge.prompts);
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0, "the engine chose Elves");
    }

    /** The engine's real payment does not raise toPay again (CostPayment already did), so the plan
     *  must not either: under Thalia, Regrowth costs {2}{G}, exactly the Druid's GGG. A plan raised
     *  twice ({3}{G}) is unpayable, and the engine then tapped the Elves itself. */
    @Test
    public void aManaAbilitysTapTypeCostIsAskedUnderACostRaiser() {
        Game game = buildBareGame();
        Player me = game.getPlayers().get(0);
        addBattlefieldCard("Thalia, Guardian of Thraben", game.getPlayers().get(1));
        addBattlefieldCard("Heritage Druid", me);
        addBattlefieldCard("Elvish Visionary", me);
        Card sentinel = addBattlefieldCard("Nettle Sentinel", me);
        addBattlefieldCard("Elvish Warrior", me);
        Card regrowth = addHandCard("Regrowth", me);
        FixedReplyBridge bridge = new FixedReplyBridge("PICKS: 1,2,4");
        LlmSpikeGui.PlayerControllerLLM ctrl = new LlmSpikeGui.PlayerControllerLLM(game, me,
                new LobbyPlayerAi("cd-test", null), "cd-test", "", bridge, bridge, "llm");
        me.dangerouslySetController(ctrl);
        forge.game.spellability.SpellAbility spell = regrowth.getFirstSpellAbility();
        spell.setActivatingPlayer(me);

        Assert.assertTrue(ctrl.payManaCost(new forge.card.mana.ManaCost(new forge.card.mana.ManaCostParser("2 G")), null, spell, null, null, false),
                "Regrowth's raised {2}{G} was not paid");
        Assert.assertEquals(bridge.prompts.size(), 1, "the Druid's tap was not asked under Thalia");
        Assert.assertFalse(sentinel.isTapped(), "the seat's pick (1,2,4) was not used");
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0);
    }

    /** Birchlore Rangers also chooses a color, which stays the engine's: with a real choice of Elves the
     *  seat is not asked and the fallback is said, once. */
    @Test
    public void aColorChoosingTapTypeManaSourceIsALoggedFallback() {
        Game game = buildBareGame();
        Player me = game.getPlayers().get(0);
        addBattlefieldCard("Birchlore Rangers", me);
        addBattlefieldCard("Elvish Visionary", me);
        addBattlefieldCard("Nettle Sentinel", me);
        Card bears = addHandCard("Grizzly Bears", me);
        FixedReplyBridge bridge = new FixedReplyBridge("PICKS: 1,2");
        LlmSpikeGui.PlayerControllerLLM ctrl = new LlmSpikeGui.PlayerControllerLLM(game, me,
                new LobbyPlayerAi("cd-test", null), "cd-test", "", bridge, bridge, "llm");
        me.dangerouslySetController(ctrl);
        forge.game.spellability.SpellAbility spell = bears.getFirstSpellAbility();
        spell.setActivatingPlayer(me);

        Assert.assertTrue(ctrl.payManaCost(new forge.card.mana.ManaCost(new forge.card.mana.ManaCostParser("G")), null, spell, null, null, false),
                "{G} was not paid");
        Assert.assertEquals(bridge.prompts.size(), 0, "a color-choosing source was asked");
        Assert.assertEquals(ctrl.aiDelegationsCount(), 1, "the engine's choice of Elves was not said exactly once");
    }

    private static forge.game.spellability.SpellAbility activated(Card host, Player me) {
        forge.game.spellability.SpellAbility ab = null;
        for (forge.game.spellability.SpellAbility s : host.getSpellAbilities()) if (!s.isSpell()) ab = s;
        ab.setActivatingPlayer(me);
        return ab;
    }

    private static forge.game.cost.CostTapType tapPart(forge.game.spellability.SpellAbility ab) {
        for (forge.game.cost.CostPart part : ab.getPayCosts().getCostParts())
            if (part instanceof forge.game.cost.CostTapType) return (forge.game.cost.CostTapType) part;
        throw new AssertionError("fixture: " + ab + " has no tap-type cost");
    }

    /** runs/loop/g09 (seed 62, UR Delver on haiku): Daze by its alternative cost, and the seat's plan
     *  said "returning my tapped Volcanic Island" -- but which Island a return cost bounces was Forge
     *  AI's (lowest power first, no row). With a tapped and an untapped Island that is the decision. */
    @Test
    public void aReturnToHandCostIsTheSeatsChoice() {
        Game game = buildBareGame();
        Player me = game.getPlayers().get(0);
        Card daze = addHandCard("Daze", me);
        addBattlefieldCard("Island", me);
        addBattlefieldCard("Volcanic Island", me).setTapped(true);
        forge.game.spellability.SpellAbility base = null;
        for (forge.game.spellability.SpellAbility s : daze.getSpellAbilities()) if (s.isSpell()) base = s;
        forge.game.spellability.SpellAbility alt = forge.game.GameActionUtil.getAlternativeCosts(base, me, false).get(0);
        alt.setActivatingPlayer(me);
        FixedReplyBridge bridge = new FixedReplyBridge("PICKS: 2");
        LlmSpikeGui.PlayerControllerLLM ctrl = new LlmSpikeGui.PlayerControllerLLM(game, me,
                new LobbyPlayerAi("cd-test", null), "cd-test", "", bridge, bridge, "llm");
        me.dangerouslySetController(ctrl);
        forge.game.cost.CostReturn ret = null;
        for (forge.game.cost.CostPart part : alt.getPayCosts().getCostParts())
            if (part instanceof forge.game.cost.CostReturn) ret = (forge.game.cost.CostReturn) part;
        Assert.assertNotNull(ret, "fixture: Daze's alternative cost returns an Island");

        forge.game.cost.PaymentDecision d = new LlmCostDecision(me, alt, false).visit(ret);
        Assert.assertNotNull(d);
        Assert.assertEquals(bridge.prompts.size(), 1, "the return was not asked");
        Assert.assertTrue(bridge.prompts.get(0).contains("RETURN"), bridge.prompts.get(0));
        Assert.assertEquals(d.cards.size(), 1);
        Assert.assertEquals(d.cards.get(0).getName(), "Volcanic Island", "the seat's pick (2) was not used");
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0);
    }

    /** runs/loop/g09 (seed 62): four Ponders in a row, each time the seat said "put Chain Lightning on
     *  top so I draw it now", listed it first, and drew something else. The engine moves the returned
     *  list to the top one card at a time, so the LAST card returned ends on top, and the prompt's
     *  "first = goes in/on top first" read as "first = top". The faithful prompt now asks top-down and
     *  the router reverses the list, as Forge's own human controller does. */
    @Test
    public void aLibraryOrderIsAskedTopDownAndTheFirstPickEndsOnTop() {
        Game game = buildBareGame();
        Player me = game.getPlayers().get(0);
        Card ponder = addHandCard("Ponder", me);
        forge.game.card.CardCollection top = new forge.game.card.CardCollection();
        for (String n : new String[] {"Scalding Tarn", "Chain Lightning", "Force of Will"})
            top.add(SeatObservationTest.card(n, me, ZoneType.Library));
        forge.game.spellability.SpellAbility sa = null;
        for (forge.game.spellability.SpellAbility s : ponder.getSpellAbilities()) if (s.isSpell()) sa = s;
        sa.setActivatingPlayer(me);
        FixedReplyBridge bridge = new FixedReplyBridge("PICKS: 2,3,1");
        LlmSpikeGui.PlayerControllerLLM.TEST_PROFILE_OVERRIDE = LlmSpikeGui.ContextProfile.V4_FAITHFUL;
        try {
            LlmSpikeGui.PlayerControllerLLM ctrl = new LlmSpikeGui.PlayerControllerLLM(game, me,
                    new LobbyPlayerAi("order-test", null), "order-test", "", bridge, bridge, "llm");
            forge.game.card.CardCollectionView out = ctrl.orderMoveToZoneList(top, ZoneType.Library, sa);
            Assert.assertTrue(bridge.prompts.get(0).contains("TOP"), bridge.prompts.get(0));
            // RearrangeTopOfLibraryEffect: for (next : out) moveToLibrary(next, 0) -- the last one ends on top.
            for (Card c : out) game.getAction().moveToLibrary(c, 0, sa);
            Assert.assertEquals(me.getCardsIn(ZoneType.Library).get(0).getName(), "Chain Lightning");
            Assert.assertEquals(me.getCardsIn(ZoneType.Library).get(1).getName(), "Force of Will");
        } finally {
            LlmSpikeGui.PlayerControllerLLM.TEST_PROFILE_OVERRIDE = null;
        }
    }

    /** Review of the top-down order fix: Flow State (and Goblin Ringleader) Dig the rest of their cards
     *  to the BOTTOM, which orderedMoveToTopOfLibrary does not see. Such an order must not be called
     *  "the top card, drawn first", nor reversed. */
    @Test
    public void aDigRestPileToTheBottomIsNotAskedAsTheTop() {
        Game game = buildBareGame();
        Player me = game.getPlayers().get(0);
        Card flow = addHandCard("Flow State", me);
        forge.game.card.CardCollection rest = new forge.game.card.CardCollection();
        for (String n : new String[] {"Island", "Brainstorm"})
            rest.add(SeatObservationTest.card(n, me, ZoneType.Library));
        forge.game.spellability.SpellAbility sa = null;
        for (forge.game.spellability.SpellAbility s : flow.getSpellAbilities()) if (s.isSpell()) sa = s;
        sa.setActivatingPlayer(me);
        FixedReplyBridge bridge = new FixedReplyBridge("PICKS: 2,1");
        LlmSpikeGui.PlayerControllerLLM.TEST_PROFILE_OVERRIDE = LlmSpikeGui.ContextProfile.V4_FAITHFUL;
        try {
            LlmSpikeGui.PlayerControllerLLM ctrl = new LlmSpikeGui.PlayerControllerLLM(game, me,
                    new LobbyPlayerAi("order-test", null), "order-test", "", bridge, bridge, "llm");
            forge.game.card.CardCollectionView out = ctrl.orderMoveToZoneList(rest, ZoneType.Library, sa);
            Assert.assertFalse(bridge.prompts.get(0).contains("TOP"), bridge.prompts.get(0));
            Assert.assertEquals(out.get(0).getName(), "Brainstorm", "a bottom pile must come back in the order named");
        } finally {
            LlmSpikeGui.PlayerControllerLLM.TEST_PROFILE_OVERRIDE = null;
        }
    }

    /** Issue #107: a Dig pile whose rest goes back ON TOP (Cruel Fate: "put the rest on top of their
     *  library in any order", LibraryPosition2$ 0) is placed like Ponder's -- DigEffect moves each card
     *  to position 0 in turn, so the last card returned ends on top. It must be asked top-down and
     *  reversed, as the Ponder path is; before, the seat's first pick ended at the bottom of the pile. */
    @Test
    public void aDigRestPileToTheTopIsAskedTopDownAndTheFirstPickEndsOnTop() {
        Game game = buildBareGame();
        Player me = game.getPlayers().get(0);
        Card fate = addHandCard("Cruel Fate", me);
        forge.game.card.CardCollection rest = new forge.game.card.CardCollection();
        for (String n : new String[] {"Scalding Tarn", "Chain Lightning", "Force of Will"})
            rest.add(SeatObservationTest.card(n, me, ZoneType.Library));
        forge.game.spellability.SpellAbility sa = null;
        for (forge.game.spellability.SpellAbility s : fate.getSpellAbilities()) if (s.isSpell()) sa = s;
        sa.setActivatingPlayer(me);
        FixedReplyBridge bridge = new FixedReplyBridge("PICKS: 2,3,1");
        LlmSpikeGui.PlayerControllerLLM.TEST_PROFILE_OVERRIDE = LlmSpikeGui.ContextProfile.V4_FAITHFUL;
        try {
            LlmSpikeGui.PlayerControllerLLM ctrl = new LlmSpikeGui.PlayerControllerLLM(game, me,
                    new LobbyPlayerAi("order-test", null), "order-test", "", bridge, bridge, "llm");
            forge.game.card.CardCollectionView out = ctrl.orderMoveToZoneList(rest, ZoneType.Library, sa);
            Assert.assertTrue(bridge.prompts.get(0).contains("TOP"), bridge.prompts.get(0));
            // DigEffect's rest pile: for (c : afterOrder) moveTo(Library, c, libraryPosition2 = 0).
            for (Card c : out) game.getAction().moveToLibrary(c, 0, sa);
            Assert.assertEquals(me.getCardsIn(ZoneType.Library).get(0).getName(), "Chain Lightning");
            Assert.assertEquals(me.getCardsIn(ZoneType.Library).get(1).getName(), "Force of Will");
        } finally {
            LlmSpikeGui.PlayerControllerLLM.TEST_PROFILE_OVERRIDE = null;
        }
    }

    /** Issue #107, the other Dig and DigUntil shapes: an order is called top-down only when every pile the
     *  ask could be for lands at position 0. Dig asks for its chosen and its rest pile with one SpellAbility,
     *  so two library piles keep the literal wording: a top pile beside a bottom one (Munda, Ambush Leader),
     *  and two top piles too, since DigEffect puts the rest pile above the chosen one. */
    @Test
    public void aDigOrderIsAskedTopDownOnlyWhenEveryLibraryPileItCouldBeLandsOnTop() {
        Object[][] cases = {
            {"DB$ Dig | DigNum$ 3 | ChangeNum$ 1 | DestinationZone$ Graveyard | LibraryPosition2$ 0", true},
            {"DB$ Dig | DigNum$ 3 | ChangeNum$ 1", false},
            {"DB$ Dig | DigNum$ 4 | ChangeNum$ Any | DestinationZone$ Library | LibraryPosition$ 0 | LibraryPosition2$ 0", false},
            {"DB$ Dig | DigNum$ 4 | ChangeNum$ Any | DestinationZone$ Library | LibraryPosition$ 0", false},
            {"DB$ Dig | DigNum$ 4 | ChangeNum$ 1 | DestinationZone$ Library | LibraryPosition$ 0 | DestinationZone2$ Graveyard", true},
            {"DB$ Dig | DigNum$ 4 | ChangeNum$ 1 | DestinationZone$ Graveyard | LibraryPosition2$ 1", false},
            {"DB$ DigUntil | Valid$ Card.nonLand | RevealedDestination$ Library", true},
            {"DB$ DigUntil | Valid$ Card.nonLand | RevealedDestination$ Library | RevealedLibraryPosition$ -1", false},
            {"DB$ DigUntil | Valid$ Card.nonLand | RevealedDestination$ Library | NoneFoundDestination$ Library | NoneFoundLibraryPosition$ -1", false},
            {"DB$ DigUntil | Valid$ Card.nonLand | RevealedDestination$ Graveyard | NoneFoundDestination$ Library | NoneFoundLibraryPosition$ 0", true},
            {"DB$ DigUntil | Valid$ Card.nonLand | RevealedDestination$ Graveyard | NoneFoundDestination$ Library | NoneFoundLibraryPosition$ -1", false},
        };
        for (Object[] c : cases) {
            Game game = buildBareGame();
            Player me = game.getPlayers().get(0);
            Card host = addHandCard("Cruel Fate", me);
            forge.game.card.CardCollection pile = new forge.game.card.CardCollection();
            for (String n : new String[] {"Island", "Brainstorm"})
                pile.add(SeatObservationTest.card(n, me, ZoneType.Library));
            forge.game.spellability.SpellAbility sa = forge.game.ability.AbilityFactory.getAbility((String) c[0], host);
            sa.setActivatingPlayer(me);
            FixedReplyBridge bridge = new FixedReplyBridge("PICKS: 2,1");
            LlmSpikeGui.PlayerControllerLLM.TEST_PROFILE_OVERRIDE = LlmSpikeGui.ContextProfile.V4_FAITHFUL;
            try {
                LlmSpikeGui.PlayerControllerLLM ctrl = new LlmSpikeGui.PlayerControllerLLM(game, me,
                        new LobbyPlayerAi("order-test", null), "order-test", "", bridge, bridge, "llm");
                forge.game.card.CardCollectionView out = ctrl.orderMoveToZoneList(pile, ZoneType.Library, sa);
                boolean top = (Boolean) c[1];
                Assert.assertEquals(bridge.prompts.get(0).contains("TOP"), top, c[0] + "\n" + bridge.prompts.get(0));
                Assert.assertEquals(out.get(0).getName(), top ? "Island" : "Brainstorm", (String) c[0]);
            } finally {
                LlmSpikeGui.PlayerControllerLLM.TEST_PROFILE_OVERRIDE = null;
            }
        }
    }

    /** The g08 fix is the target note IN the name ask, not just the helper: drive chooseCardName. */
    @Test
    public void theNameAskItselfCarriesTheTargetUnderTheFaithfulProfileOnly() {
        for (boolean faithful : new boolean[] {true, false}) {
            Game game = buildBareGame();
            Player me = game.getPlayers().get(0);
            Card therapy = addHandCard("Cabal Therapy", me);
            forge.game.spellability.SpellAbility sa = null;
            for (forge.game.spellability.SpellAbility s : therapy.getSpellAbilities()) if (s.isSpell()) sa = s;
            sa.setActivatingPlayer(me);
            sa.getSubAbility().getTargets().add(me);
            List<forge.card.ICardFace> faces = new java.util.ArrayList<>();
            for (String n : new String[] {"Griselbrand", "Thoughtseize"})
                faces.add(FModel.getMagicDb().getCommonCards().getCard(n).getRules().getMainPart());
            FixedReplyBridge bridge = new FixedReplyBridge("CHOICE: 1");
            LlmSpikeGui.PlayerControllerLLM.TEST_PROFILE_OVERRIDE = faithful ? LlmSpikeGui.ContextProfile.V4_FAITHFUL : LlmSpikeGui.ContextProfile.V1_COMPAT;
            try {
                LlmSpikeGui.PlayerControllerLLM ctrl = new LlmSpikeGui.PlayerControllerLLM(game, me,
                        new LobbyPlayerAi("name-test", null), "name-test", "", bridge, bridge, "llm");
                Assert.assertEquals(ctrl.chooseCardName(sa, faces, "Choose a nonland card name."), "Griselbrand");
                Assert.assertEquals(bridge.prompts.get(0).contains("This spell targets: YOU"), faithful, bridge.prompts.get(0));
            } finally {
                LlmSpikeGui.PlayerControllerLLM.TEST_PROFILE_OVERRIDE = null;
            }
        }
    }

    /** runs/loop/g10 (seed 63): the smart tier ordered Ponder's three cards with Brainstorm on top, then
     *  the shuffle question went to the fast tier -- a separate conversation that never saw the order
     *  -- which answered YES with no reasoning (jsonl:11) and threw the order away. The shuffle ask
     *  must carry the order the seat just chose. */
    @Test
    public void theShuffleAskAfterAnOrderSaysWhatTheShuffleWouldUndo() {
        Game game = buildBareGame();
        Player me = game.getPlayers().get(0);
        Card ponder = addHandCard("Ponder", me);
        forge.game.card.CardCollection top = new forge.game.card.CardCollection();
        for (String n : new String[] {"Volcanic Island", "Spell Pierce", "Brainstorm"})
            top.add(SeatObservationTest.card(n, me, ZoneType.Library));
        forge.game.spellability.SpellAbility sa = null;
        for (forge.game.spellability.SpellAbility s : ponder.getSpellAbilities()) if (s.isSpell()) sa = s;
        sa.setActivatingPlayer(me);
        SeqBridge bridge = new SeqBridge("PICKS: 3,2,1", "CHOICE: 2");
        LlmSpikeGui.PlayerControllerLLM.TEST_PROFILE_OVERRIDE = LlmSpikeGui.ContextProfile.V4_FAITHFUL;
        try {
            LlmSpikeGui.PlayerControllerLLM ctrl = new LlmSpikeGui.PlayerControllerLLM(game, me,
                    new LobbyPlayerAi("order-test", null), "order-test", "", bridge, bridge, "llm");
            ctrl.orderMoveToZoneList(top, ZoneType.Library, sa);
            ctrl.confirmAction(sa, null, "Do you want to shuffle the library?", null, null, null);
            String ask = bridge.prompts.get(bridge.prompts.size() - 1);
            Assert.assertTrue(ask.contains("Brainstorm, Spell Pierce, Volcanic Island"), ask);
        } finally {
            LlmSpikeGui.PlayerControllerLLM.TEST_PROFILE_OVERRIDE = null;
        }
    }

    @Test
    public void g8SimulateDirectiveIsParsedAndBoundsChecked() {
        Assert.assertEquals(LlmSpikeGui.PlayerControllerLLM.parseSimulateOption("SIMULATE: 2", 3), 2);
        Assert.assertEquals(LlmSpikeGui.PlayerControllerLLM.parseSimulateOption("reasoning\nSIMULATE: 1", 1), 1);
        Assert.assertEquals(LlmSpikeGui.PlayerControllerLLM.parseSimulateOption("SIMULATE: 4", 3), -1); // out of range
        Assert.assertEquals(LlmSpikeGui.PlayerControllerLLM.parseSimulateOption("CHOICE: 1", 3), -1);
        Assert.assertEquals(LlmSpikeGui.PlayerControllerLLM.parseSimulateOption(null, 3), -1);
    }

    @Test
    public void g8SimulateTargetHintIsParsed() {
        Assert.assertEquals(LlmSpikeGui.PlayerControllerLLM.simulateTargetHint("SIMULATE: 2 Goblin Guide"), "Goblin Guide");
        Assert.assertEquals(LlmSpikeGui.PlayerControllerLLM.simulateTargetHint("SIMULATE: 2   their Elf  "), "their Elf");
        Assert.assertNull(LlmSpikeGui.PlayerControllerLLM.simulateTargetHint("SIMULATE: 2"));
        Assert.assertNull(LlmSpikeGui.PlayerControllerLLM.simulateTargetHint("CHOICE: 1"));
        Assert.assertNull(LlmSpikeGui.PlayerControllerLLM.simulateTargetHint(null));
    }

    @Test
    public void g8LookaheadPreviewsASpellThenReasks() {
        Game game = buildBareGame();
        Player me = game.getPlayers().get(0);
        for (int i = 0; i < 3; i++) addBattlefieldCard("Mountain", me);
        addHandCard("Lightning Bolt", me);
        LlmSpikeGui.PlayerControllerLLM.TEST_LOOKAHEAD_OVERRIDE = Boolean.TRUE;
        try {
            SeqBridge bridge = new SeqBridge("SIMULATE: 1", "CHOICE: 1");
            LlmSpikeGui.PlayerControllerLLM ctrl = new LlmSpikeGui.PlayerControllerLLM(game, me,
                    new LobbyPlayerAi("la-test", null), "la-test", "", bridge, bridge, "llm");
            ctrl.chooseSpellAbilityToPlay();
            System.out.println("[G8] lookahead rounds=" + bridge.prompts.size()
                    + " previewSeen=" + bridge.prompts.stream().anyMatch(p -> p.contains("LOOKAHEAD (option 1)")));
            // A SIMULATE request must produce a preview and a re-ask (>=2 rounds), the re-ask must
            // carry the preview, and no Forge-AI delegation may occur.
            Assert.assertTrue(bridge.prompts.size() >= 2, "expected a preview round then an answer");
            Assert.assertTrue(bridge.prompts.get(0).contains("SIMULATE:"), bridge.prompts.get(0));
            Assert.assertTrue(bridge.prompts.stream().anyMatch(p -> p.contains("LOOKAHEAD (option 1)")),
                    "no preview reached the model after a SIMULATE request");
            Assert.assertTrue(bridge.prompts.stream().anyMatch(p -> p.contains("Lightning Bolt")));
            Assert.assertEquals(ctrl.aiDelegationsCount(), 0);
        } finally {
            LlmSpikeGui.PlayerControllerLLM.TEST_LOOKAHEAD_OVERRIDE = null;
        }
    }

    @Test
    public void g7PreventEffectCostIsModelRouted() {
        // Model declines an "unless" cost (Daze/Force Spike style): no payment, no AI delegation.
        LlmSpikeGui.PlayerControllerLLM ctrl = choiceController(new FixedReplyBridge("CHOICE: 2"));
        Assert.assertFalse(ctrl.payCostToPreventEffect(new forge.game.cost.Cost("1", true), null, false, null));
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0);
        // Null cost is never paid.
        ctrl = choiceController(new FixedReplyBridge("CHOICE: 1"));
        Assert.assertFalse(ctrl.payCostToPreventEffect(null, null, false, null));
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0);
    }

    /** Card into `p`'s graveyard (mirrors addHandCard). */
    private Card addGraveCard(String name, Player p) {
        IPaperCard paperCard = FModel.getMagicDb().getCommonCards().getCard(name);
        if (paperCard == null) { StaticData.instance().attemptToLoadCard(name); paperCard = FModel.getMagicDb().getCommonCards().getCard(name); }
        Card c = Card.fromPaperCard(paperCard, p);
        c.setGameTimestamp(p.getGame().getNextTimestamp());
        p.getZone(ZoneType.Graveyard).add(c);
        return c;
    }

    @Test
    public void optionalConfirmationMalformedRepliesDeclineWithoutAi() {
        FixedReplyBridge bridge = new FixedReplyBridge("not a choice");
        LlmSpikeGui.PlayerControllerLLM ctrl = choiceController(bridge);
        Assert.assertFalse(ctrl.confirmPayment(null, "Pay?", null));
        Assert.assertFalse(ctrl.confirmReplacementEffect(null, null, null, "Replace?"));
        Assert.assertEquals(bridge.prompts.size(), 4);
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0);
    }

    @Test
    public void triggerConfirmationDoesNotChangeTargetsAndMandatoryDoesNotAskModel() {
        Game game = buildBareGame();
        Player player = game.getPlayers().get(0);
        Card source = addBattlefieldCard("Forest", player);
        SpellAbility sa = forge.game.ability.AbilityFactory.getAbility(
                "AB$ GainLife | Cost$ 0 | LifeAmount$ 1 | SpellDescription$ Gain one life.", source);
        sa.getTargets().add(player);
        Object targets = sa.getTargets();
        FixedReplyBridge bridge = new FixedReplyBridge("CHOICE: 2");
        LlmSpikeGui.PlayerControllerLLM ctrl = new LlmSpikeGui.PlayerControllerLLM(game, player,
                new LobbyPlayerAi("trigger-test", null), "trigger-test", "", bridge, bridge, "llm");
        forge.game.trigger.WrappedAbility optional = new forge.game.trigger.WrappedAbility(null, sa, player) {
            @Override public boolean isMandatory() { return false; }
        };
        Assert.assertFalse(ctrl.confirmTrigger(optional));
        Assert.assertEquals(bridge.prompts.size(), 1);
        Assert.assertSame(sa.getTargets(), targets);
        Assert.assertTrue(com.google.common.collect.Iterables.contains(sa.getTargets().getTargetPlayers(), player));
        forge.game.trigger.WrappedAbility mandatory = new forge.game.trigger.WrappedAbility(null, sa, player) {
            @Override public boolean isMandatory() { return true; }
        };
        Assert.assertTrue(ctrl.confirmTrigger(mandatory));
        Assert.assertEquals(bridge.prompts.size(), 1);
        Assert.assertEquals(ctrl.aiDelegationsCount(), 0);
    }

    /** The [TALLY] line's averages name a tier that answered (#251): one tier shares a single bridge, so the fast tier's
     *  average was the smart tier's printed again while fast=0. Two bridges still report both. */
    @Test
    public void aSharedBridgeReportsOneAverage() {
        LLMBridge one = timed(4, 400), other = timed(2, 100);
        Assert.assertEquals(LlmSpikeGui.PlayerControllerLLM.latencyAverages(one, one), " avgSmart=100ms");
        Assert.assertEquals(LlmSpikeGui.PlayerControllerLLM.latencyAverages(one, other), " avgSmart=100ms avgFast=50ms");
        Assert.assertEquals(LlmSpikeGui.PlayerControllerLLM.latencyAverages(timed(0, 0), timed(0, 0)), "");
    }

    private static LLMBridge timed(int calls, long ms) {
        return new LLMBridge() {
            @Override public String ask(String prompt) { return null; }
            @Override public String getLabel() { return "t"; }
            @Override public String getModel() { return "t"; }
            @Override public long getTotalMs() { return ms; }
            @Override public int getCalls() { return calls; }
        };
    }

}
