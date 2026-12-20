package forge.spike;

import static forge.spike.LineFindingProbeTest.bareGame;
import static forge.spike.LineFindingProbeTest.card;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.testng.Assert;
import org.testng.ITestResult;
import org.testng.annotations.AfterClass;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import forge.game.Game;
import forge.game.GameEntity;
import forge.game.card.Card;
import forge.game.phase.PhaseType;
import forge.game.player.Player;
import forge.game.zone.ZoneType;

/** Audit 10 (the start and the end of a game, concession, between games, rare turn asks): each test is built from
 *  the audit's situation, written red first. */
public class GameStartEndTest {

    private final List<String> asked = new ArrayList<>();

    @BeforeClass
    public void quickRetries() { QuickRetries.on(); }

    @AfterClass(alwaysRun = true)
    public void realRetries() { QuickRetries.off(); }

    @BeforeClass
    public void init() { new LineFindingProbeTest().initializeModel(); }

    @BeforeMethod
    public void faithful() {
        PlayerControllerLLM.TEST_PROFILE_OVERRIDE = ContextProfile.V4_FAITHFUL;
        asked.clear();
        PlayerControllerLLM.TEST_ASK_TAP = asked::add;
    }

    @AfterMethod(alwaysRun = true)
    public void everyAskKeepsTheContract(ITestResult result) {
        PlayerControllerLLM.TEST_PROFILE_OVERRIDE = null;
        PlayerControllerLLM.TEST_ASK_TAP = null;
        if (!result.isSuccess()) return;
        AskContract.check(result.getName(), asked);
    }

    private static String decision(GoldenChecksTest.Script model, String needle) {
        for (int i = model.prompts.size() - 1; i >= 0; i--) {
            String q = model.prompts.get(i);
            q = q.substring(Math.max(0, q.lastIndexOf("DECISION:")));
            if (q.contains(needle)) return q;
        }
        return "";
    }

    private static void noEngineId(String q) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("[A-Za-z'] \\(\\d+\\)").matcher(q);
        Assert.assertFalse(m.find(), "no engine id in the ask:\n" + q);
    }

    /** Item 2: Harm's Way's shield (the next 2 damage) is divided between two creatures about to be dealt 3 and 2.
     *  The ask said "divide 2 shield counters", and never showed the damage each was about to be dealt. */
    @Test
    public void theShieldAskSaysItDividesDamagePreventionAndShowsTheIncomingDamage() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card bears = card("Grizzly Bears", me, ZoneType.Battlefield);
        Card lions = card("Savannah Lions", me, ZoneType.Battlefield);
        Card harm = card("Harm's Way", me, ZoneType.Graveyard);
        Map<GameEntity, Integer> affected = new LinkedHashMap<>();
        affected.put(bears, 3);
        affected.put(lions, 2);
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("ALLOC: 1, 1");
        Map<GameEntity, Integer> out = LineFindingProbeTest.seat(g, model, model).divideShield(harm, affected, 2);
        String q = decision(model, "DECISION:");
        Assert.assertFalse(q.contains("shield counters"), "not counters:\n" + q);
        Assert.assertTrue(q.contains("damage"), "damage is what is divided:\n" + q);
        Assert.assertTrue(q.contains("about to be dealt 3 damage") && q.contains("about to be dealt 2 damage"),
                "each target's incoming damage:\n" + q);
        Assert.assertTrue(q.contains("5 damage in all"), "the total:\n" + q);
        noEngineId(q);
        Assert.assertEquals(out.get(bears), Integer.valueOf(1));
        Assert.assertEquals(out.get(lions), Integer.valueOf(1));
    }

    /** A deck that meets Lurrus's restriction (lands only) with Lurrus in the sideboard, the companion asked as the
     *  engine asks it (Player.assignCompanion, from Match before turn 1). */
    private static String companionAsk(String reply) {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        for (int i = 0; i < 4; i++) card("Plains", me, ZoneType.Library);
        Card lurrus = card("Lurrus of the Dream-Den", me, ZoneType.Sideboard);
        GoldenChecksTest.Script model = new GoldenChecksTest.Script(reply);
        PlayerControllerLLM ctrl = LineFindingProbeTest.seat(g, model, model);
        me.assignCompanion(g, ctrl);
        Assert.assertFalse(model.prompts.isEmpty(), "the companion is the seat's to reveal");
        return lurrus.getZone() == null ? "none" : lurrus.getZone().getZoneType().name();
    }

    /** The shield's source is named as the observation names it: an opponent's face-down permanent is not named
     *  (the ask read effectSource.getName() raw; review of a3d4864d). */
    @Test
    public void theShieldAskDoesNotNameAFaceDownSource() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card bears = card("Grizzly Bears", me, ZoneType.Battlefield);
        Card lions = card("Savannah Lions", me, ZoneType.Battlefield);
        Card hidden = card("Akroma, Angel of Fury", rival, ZoneType.Battlefield);
        hidden.turnFaceDown(true);
        Map<GameEntity, Integer> affected = new LinkedHashMap<>();
        affected.put(bears, 3);
        affected.put(lions, 2);
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("ALLOC: 1, 1");
        LineFindingProbeTest.seat(g, model, model).divideShield(hidden, affected, 2);
        String q = decision(model, "DECISION:");
        Assert.assertTrue(q.contains("DAMAGE SHIELD ("), q);
        Assert.assertFalse(q.contains("Akroma"), "a face-down source is not named:\n" + q);
        Assert.assertFalse(q.contains("DAMAGE SHIELD ()"), "nor left blank: it is referred to as the board shows it:\n" + q);
    }

    /** Item 4 (pin, not a defect): the audit suspected that declining the companion, or a lost answer (which
     *  declines), crashes the game before turn 1, as Player.assignCompanion passes the null to moveTo. The engine
     *  patch engine-patches/.../Player.java.patch (2026-10-16) already returns on a null choice: a decline and a
     *  lost answer leave the companion in the sideboard, and a reveal puts it in the command zone. */
    @Test
    public void declineAndALostAnswerLeaveTheCompanionOutAndTheGameRuns() {
        Assert.assertEquals(companionAsk("I am not sure."), "Sideboard", "a lost answer declines (logged), no crash");
        Assert.assertEquals(companionAsk("CHOICE: 2"), "Sideboard", "an explicit decline");
        Assert.assertEquals(companionAsk("CHOICE: 1"), "Command", "a reveal");
    }

    /** Item 6: a drawn game of a match (both players at 0 life in one check) named one loser in the match memory, the
     *  last one the loop saw, so the seat read that only one player lost. Every loser is named, with its reason. */
    @Test
    public void aDrawnGameNamesEveryLoserInTheMatchMemory() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        me.loseConditionMet(forge.game.player.GameLossReason.LifeReachedZero, null);
        rival.loseConditionMet(forge.game.player.GameLossReason.Milled, null);
        MatchMemory.clear();
        try {
            MatchMemory.recordGame(g);
            String name = me.getLobbyPlayer() == null ? me.getName() : me.getLobbyPlayer().getName();
            String t = MatchMemory.text(name);
            Assert.assertTrue(t.contains("a draw"), t);
            Assert.assertTrue(t.contains("you: life reached 0") && t.contains("your opponent: had to draw from an empty library"),
                    "both losers named:\n" + t);
        } finally {
            MatchMemory.clear();
        }
    }

    /** The legacy profiles keep their bytes: a drawn game names the last loser the loop saw, alone (item 6's fix is
     *  the faithful profile's only). Pinned whole, so a change to the legacy match memory is seen. */
    @Test
    public void aDrawnGameUnderALegacyProfileKeepsTheLastLoserOnly() {
        PlayerControllerLLM.TEST_PROFILE_OVERRIDE = ContextProfile.V3_COMPACT;
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        me.loseConditionMet(forge.game.player.GameLossReason.LifeReachedZero, null);
        rival.loseConditionMet(forge.game.player.GameLossReason.Milled, null);
        MatchMemory.clear();
        try {
            MatchMemory.recordGame(g);
            String name = me.getLobbyPlayer() == null ? me.getName() : me.getLobbyPlayer().getName();
            Assert.assertEquals(MatchMemory.text(name),
                    "MATCH SO FAR (best of three: the first player to win two games wins the match):\n"
                    + "  Game 1: a draw on turn -1 (your opponent: had to draw from an empty library).\n"
                    + "  Games won: you 0, your opponent 0.\n");
        } finally {
            MatchMemory.clear();
        }
    }

    /** Item 8: two opening-hand abilities are used in the order the player gives (rule 103.6: the engine resolves the
     *  returned list in its order). The seat's answer "2, 1" must come back as Void then Sanctity, and the ask says the
     *  order given is the order used. */
    @Test
    public void openingHandAbilitiesAreUsedInTheSeatsOrder() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        List<forge.game.spellability.SpellAbility> usable = new ArrayList<>();
        for (String name : new String[] {"Leyline of Sanctity", "Leyline of the Void"}) {
            Card c = card(name, me, ZoneType.Hand);
            for (forge.game.keyword.KeywordInterface k : c.getKeywords()) {
                String kw = k.getOriginal();
                if (!kw.startsWith("MayEffectFromOpeningHand")) continue;
                forge.game.spellability.SpellAbility sa = forge.game.ability.AbilityFactory.getAbility(
                        c.getSVar(kw.split(":")[1]), c);
                sa.setActivatingPlayer(me);
                usable.add(sa);
            }
        }
        Assert.assertEquals(usable.size(), 2);
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("PICKS: 2, 1");
        List<forge.game.spellability.SpellAbility> out = LineFindingProbeTest.seat(g, model, model)
                .chooseSaToActivateFromOpeningHand(usable);
        String q = decision(model, "OPENING HAND");
        Assert.assertTrue(q.contains("in the order"), "the ask says the order is used:\n" + q);
        Assert.assertEquals(out.size(), 2);
        Assert.assertEquals(out.get(0).getHostCard().getName(), "Leyline of the Void", "the seat's order is kept");
        Assert.assertEquals(out.get(1).getHostCard().getName(), "Leyline of Sanctity");
    }

    /** Item 9: the legend rule, asked as the engine asks it (GameAction.handleLegendRule: an EmptySa whose host is a
     *  blank card): the ask carried an empty source " []". It names the legend and says the others go to the
     *  graveyard, with no empty bracket. */
    @Test
    public void theLegendRuleAskHasNoEmptySource() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card a = card("Thalia, Guardian of Thraben", me, ZoneType.Battlefield);
        Card b = card("Thalia, Guardian of Thraben", me, ZoneType.Battlefield);
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 2");
        String title = "You have multiple legendary permanents named \"Thalia, Guardian of Thraben\" in play.\n\n"
                + "Choose the one to stay on battlefield (the rest will be moved to graveyard)";
        Card kept = LineFindingProbeTest.seat(g, model, model).chooseSingleEntityForEffect(
                new forge.game.card.CardCollection(java.util.Arrays.asList(a, b)),
                new forge.game.spellability.SpellAbility.EmptySa(forge.game.ability.ApiType.InternalLegendaryRule,
                        new Card(-1, g), me), title, null);
        String q = decision(model, "DECISION:");
        Assert.assertFalse(q.contains(" []"), "no empty source:\n" + q);
        Assert.assertTrue(q.contains("Thalia, Guardian of Thraben") && q.contains("graveyard"), q);
        noEngineId(q);
        Assert.assertSame(kept, b);
    }

    /** Two Hangarback Walkers' triggers, as the engine wraps them, with c1 and c2 +1/+1 counters and the same power
     *  and toughness: the same text from different permanents whose counters differ. */
    private static List<forge.game.spellability.SpellAbility> twoWalkerTriggers(Game g, Player me, int c1, int c2) {
        List<forge.game.spellability.SpellAbility> out = new ArrayList<>();
        int most = Math.max(c1, c2);
        for (int n : new int[] {c1, c2}) {
            Card w = card("Hangarback Walker", me, ZoneType.Battlefield);
            w.addCounterInternal(forge.game.card.CounterEnumType.P1P1, n, me, false, null, null);
            // The same power and toughness (a pump makes up the difference): only the counters differ.
            if (n < most) w.addPTBoost(most - n, most - n, g.getNextTimestamp(), 0);
            forge.game.trigger.Trigger t = w.getTriggers().get(0);
            forge.game.spellability.SpellAbility sa = t.ensureAbility().copy(w, me, false);
            sa.setActivatingPlayer(me);
            out.add(new forge.game.trigger.WrappedAbility(t, sa, me));
        }
        return out;
    }

    /** Item 10: identical trigger labels skipped the order ask, as storm copies do; two 3/3 Walkers with 1 and 3
     *  counters make 1 and 3 Thopters, so the order is the seat's, and the labels tell the sources apart. */
    @Test
    public void triggersFromDifferentSourcesInADifferentStateAreOrdered() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("PICKS: 2, 1");
        List<forge.game.spellability.SpellAbility> sas = twoWalkerTriggers(g, me, 1, 3);
        List<forge.game.spellability.SpellAbility> play = LineFindingProbeTest.seat(g, model, model).orderSimultaneousSa(sas);
        String q = decision(model, "go on the stack at the same time");
        Assert.assertFalse(q.isEmpty(), "the order is asked");
        String opts = q.substring(q.indexOf("1)"));
        String l1 = opts.substring(0, opts.indexOf('\n')), l2 = opts.substring(opts.indexOf("2)"));
        l2 = l2.substring(0, l2.indexOf('\n'));
        Assert.assertNotEquals(l1.substring(3), l2.substring(3), "the labels tell the two apart:\n" + q);
        noEngineId(q);
        Assert.assertSame(play.get(1), sas.get(1), "the second resolves first: it goes on the stack last");
    }

    /** One Blood Artist triggering for two dying creatures of one name with different counters: the engine's
     *  triggering card is the creature that died, not the trigger's source. Its one host makes the two triggers
     *  interchangeable, so the order is not asked (the review of 2117e27d: compared the dying creatures). */
    @Test
    public void oneHostTriggeringForTwoDifferentCreaturesIsNotOrdered() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("PICKS: 2, 1");
        Card artist = card("Blood Artist", me, ZoneType.Battlefield);
        forge.game.trigger.Trigger t = artist.getTriggers().get(0);
        List<forge.game.spellability.SpellAbility> sas = new ArrayList<>();
        for (int n : new int[] {0, 2}) {
            Card dead = card("Savannah Lions", me, ZoneType.Graveyard);
            if (n > 0) dead.addCounterInternal(forge.game.card.CounterEnumType.P1P1, n, me, false, null, null);
            forge.game.spellability.SpellAbility sa = t.ensureAbility().copy(artist, me, false);
            sa.setActivatingPlayer(me);
            sa.setTriggeringObject(forge.game.ability.AbilityKey.Card, dead);
            forge.game.trigger.WrappedAbility w = new forge.game.trigger.WrappedAbility(t, sa, me);
            w.setTriggeringObject(forge.game.ability.AbilityKey.Card, dead);
            sas.add(w);
        }
        LineFindingProbeTest.seat(g, model, model).orderSimultaneousSa(sas);
        Assert.assertTrue(decision(model, "go on the stack at the same time").isEmpty(),
                "no order ask: " + model.prompts);
    }

    /** The skip stays where the triggers are truly interchangeable: one source's trigger twice. */
    @Test
    public void theSameSourcesTriggerTwiceIsNotOrdered() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("PICKS: 2, 1");
        List<forge.game.spellability.SpellAbility> one = twoWalkerTriggers(g, me, 2, 2);
        List<forge.game.spellability.SpellAbility> sas = new ArrayList<>();
        sas.add(one.get(0));
        sas.add(new forge.game.trigger.WrappedAbility(((forge.game.trigger.WrappedAbility) one.get(0)).getTrigger(),
                ((forge.game.trigger.WrappedAbility) one.get(0)).getWrappedAbility().copy(), me));
        LineFindingProbeTest.seat(g, model, model).orderSimultaneousSa(sas);
        Assert.assertTrue(decision(model, "go on the stack at the same time").isEmpty(), "no order ask");
    }
}
