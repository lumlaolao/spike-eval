package forge.spike;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import forge.game.Game;
import forge.game.card.Card;
import forge.game.card.CardCollection;
import forge.game.phase.PhaseType;
import forge.game.player.Player;
import forge.game.player.PlayerActionConfirmMode;
import forge.game.zone.ZoneType;
import forge.util.Localizer;

import org.testng.Assert;
import org.testng.ITestResult;
import org.testng.annotations.AfterClass;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import static forge.spike.LineFindingProbeTest.bareGame;
import static forge.spike.LineFindingProbeTest.card;
import static forge.spike.LineFindingProbeTest.seat;

/** Audit 9 (combat answers, the passed-spot key, simulate, multiplayer): each test is built from the audit's card and
 *  board, written red first. */
public class CombatAsksTest {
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

    /** The seat says yes to Butcher Orgg's "divide as you choose", as the engine asks it (Combat.assignAttackersDamage). */
    private static void acceptDivide(PlayerControllerLLM ctrl, Card orgg) {
        Assert.assertTrue(ctrl.confirmStaticApplication(orgg, PlayerActionConfirmMode.AlternativeDamageAssignment,
                Localizer.getInstance().getMessage("lblAssignCombatDamageAsChoose", orgg.getTranslatedName()), null),
                "the seat accepted the division");
    }

    /** Audit 9, item 1: an unblocked Butcher Orgg whose division was accepted, the opponent holding one 1/1. The
     *  defending player was no option without trample (one creature: "one legal split"), so all 6 went to the 1/1. */
    @Test
    public void anUnblockedOrggDividesAmongTheCreatureAndThePlayer() {
        Game g = bareGame(PhaseType.COMBAT_DAMAGE);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card orgg = card("Butcher Orgg", me, ZoneType.Battlefield);
        Card elves = card("Llanowar Elves", rival, ZoneType.Battlefield);
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 1")
                .on("COMBAT DAMAGE ASSIGNMENT", p -> "ALLOC: 1, 5");
        PlayerControllerLLM ctrl = seat(g, model, model);
        acceptDivide(ctrl, orgg);
        Map<Card, Integer> r = ctrl.assignCombatDamage(orgg, new CardCollection(elves), null, 6, rival, true);
        Assert.assertTrue(model.asked("COMBAT DAMAGE ASSIGNMENT"), "the division was asked");
        Assert.assertEquals(r.get(elves), Integer.valueOf(1), "one on the Elves: " + r);
        Assert.assertEquals(r.get(null), Integer.valueOf(5), "five to the defending player: " + r);
    }

    /** Blocked by Grizzly Bears, the division accepted: the player is an option with no trample and no lethal-first
     *  rule (the Bears may take nothing). */
    @Test
    public void aBlockedOrggMaySkipItsBlocker() {
        Game g = bareGame(PhaseType.COMBAT_DAMAGE);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card orgg = card("Butcher Orgg", me, ZoneType.Battlefield);
        Card bears = card("Grizzly Bears", rival, ZoneType.Battlefield);
        Card elves = card("Llanowar Elves", rival, ZoneType.Battlefield);
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 1")
                .on("COMBAT DAMAGE ASSIGNMENT", p -> "ALLOC: 0, 1, 5");
        PlayerControllerLLM ctrl = seat(g, model, model);
        acceptDivide(ctrl, orgg);
        Map<Card, Integer> r = ctrl.assignCombatDamage(orgg, new CardCollection(Arrays.asList(bears, elves)), null, 6, rival, true);
        Assert.assertEquals(model.prompts.stream().filter(q -> q.contains("COMBAT DAMAGE ASSIGNMENT")).count(), 1L,
                "the split was used as given, not sent back: " + r);
        Assert.assertEquals(r.getOrDefault(bears, 0), Integer.valueOf(0), "nothing on the Bears: " + r);
        Assert.assertEquals(r.get(elves), Integer.valueOf(1), "one on the Elves: " + r);
        Assert.assertEquals(r.get(null), Integer.valueOf(5), "five to the defending player: " + r);
    }

    // ------------------------------------------------------------------ the random arm's splits

    /** A zero-model seat whose arm is seeded with {@code seed} (the long it draws from MyRandom at construction). */
    private static PlayerControllerLLM arm(Game g, String mode, long seed) {
        java.util.Random engine = forge.util.MyRandom.getRandom();
        forge.util.MyRandom.setRandom(new java.util.Random(seed));
        try {
            Player me = g.getPlayers().get(0);
            GoldenChecksTest.Script none = new GoldenChecksTest.Script("CHOICE: 1");
            PlayerControllerLLM c = new PlayerControllerLLM(g, me, new forge.ai.LobbyPlayerAi("Seat", null), "Seat", "",
                    none, none, mode);
            me.dangerouslySetController(c);
            return c;
        } finally { forge.util.MyRandom.setRandom(engine); }
    }

    /** One split of {@code damage} from a creature over {@code blockers} by an arm: the amounts in blocker order, then
     *  the defending player's. */
    private static List<Integer> armSplit(Game g, String mode, long seed, Card attacker, List<Card> blockers, int damage) {
        Map<Card, Integer> r = arm(g, mode, seed).assignCombatDamage(attacker, new CardCollection(blockers), null, damage,
                g.getPlayers().get(1), true);
        List<Integer> out = new ArrayList<>();
        for (Card b : blockers) out.add(r.getOrDefault(b, 0));
        out.add(r.getOrDefault(null, 0));
        return out;
    }

    /** WORK-PLAN item 7: the random arm split combat damage evenly (3/2/2 of 7, on every seed), so it could never solve
     *  a puzzle whose answer is an uneven split (forge-PS_WAR1: 1/2/4). It draws a legal split; the same seed draws the
     *  same one, and the script arm replays it from the tape. The pass and first arms still split evenly. */
    @Test
    public void theRandomArmDrawsItsCombatDamageSplit() {
        Game g = bareGame(PhaseType.COMBAT_DAMAGE);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card wurm = card("Craw Wurm", me, ZoneType.Battlefield);
        List<Card> blockers = Arrays.asList(card("Grizzly Bears", rival, ZoneType.Battlefield),
                card("Llanowar Elves", rival, ZoneType.Battlefield), card("Hill Giant", rival, ZoneType.Battlefield));
        java.util.Set<List<Integer>> seen = new java.util.HashSet<>();
        for (long seed = 0; seed < 300; seed++) {
            List<Integer> s = armSplit(g, "random", seed, wurm, blockers, 7);
            String tape = PuzzleArms.lastBuilt.tapeString();
            Assert.assertEquals(s.stream().mapToInt(Integer::intValue).sum(), 7, "all 7 dealt: " + s);
            Assert.assertEquals(s.get(3), Integer.valueOf(0), "no trample, none to the player: " + s);
            Assert.assertEquals(armSplit(g, "random", seed, wurm, blockers, 7), s, "the same seed, the same split");
            PuzzleArms.scriptTape = tape;
            try {
                Assert.assertEquals(armSplit(g, "script", seed, wurm, blockers, 7), s, "the tape replays it: " + tape);
                PuzzleArms.Script sc = (PuzzleArms.Script) PuzzleArms.lastBuilt;
                Assert.assertNull(sc.drift);
                Assert.assertFalse(sc.exhausted);
                Assert.assertEquals(sc.unconsumed(), 0, "the split is on the tape: " + tape);
            } finally { PuzzleArms.scriptTape = ""; }
            seen.add(s);
        }
        Assert.assertTrue(seen.contains(Arrays.asList(1, 2, 4, 0)), "1/2/4 is never drawn in 300 seeds: " + seen);
        Assert.assertEquals(seen.size(), 36, "every split of 7 among 3 is drawn");
        for (String mode : new String[] {"pass", "first"}) {
            Assert.assertEquals(armSplit(g, mode, 1, wurm, blockers, 7), Arrays.asList(3, 2, 2, 0), mode);
            Assert.assertEquals(PuzzleArms.lastBuilt.draws(), 0, mode + " draws nothing");
        }
    }

    /** A trampler's split is drawn within the rule: the player is dealt damage only once every blocker has lethal. The
     *  even split broke it more often than not, and the arm then took the fixed lethal-first split. */
    @Test
    public void theRandomArmsTrampleSplitKeepsLethalFirst() {
        Game g = bareGame(PhaseType.COMBAT_DAMAGE);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card dreadmaw = card("Colossal Dreadmaw", me, ZoneType.Battlefield);
        List<Card> blockers = Arrays.asList(card("Grizzly Bears", rival, ZoneType.Battlefield),
                card("Llanowar Elves", rival, ZoneType.Battlefield));   // lethal: 2 and 1
        java.util.Set<List<Integer>> seen = new java.util.HashSet<>();
        for (long seed = 0; seed < 300; seed++) {
            List<Integer> s = armSplit(g, "random", seed, dreadmaw, blockers, 6);
            Assert.assertEquals(s.stream().mapToInt(Integer::intValue).sum(), 6, "all 6 dealt: " + s);
            Assert.assertTrue(s.get(2) == 0 || s.get(0) >= 2 && s.get(1) >= 1, "trampled over a blocker without lethal: " + s);
            seen.add(s);
        }
        // 7 splits with nothing trampling over, and 6 of the 3 past lethal (1 to 3 of them on the player)
        Assert.assertEquals(seen.size(), 13, "every legal split is drawn, and no other: " + seen);
        // One blocker, no trample: one legal split, no draw.
        Card wurm = card("Craw Wurm", me, ZoneType.Battlefield);
        Assert.assertEquals(armSplit(g, "random", 5, wurm, blockers.subList(0, 1), 6), Arrays.asList(6, 0));
        Assert.assertEquals(PuzzleArms.lastBuilt.draws(), 0, "a forced split draws nothing");
    }

    /** A divided spell on the random arm: at least 1 to each target (CR 601.2d), and not always the even split. */
    @Test
    public void theRandomArmDrawsADividedSpellsSplit() {
        java.util.Set<List<Integer>> pairs = new java.util.HashSet<>();
        for (long seed = 0; seed < 120; seed++) {
            Game g = bareGame(PhaseType.MAIN1);
            Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
            Card fork = card("Forked Lightning", me, ZoneType.Hand);   // 4 damage among one, two or three creatures
            for (String n : new String[] {"Savannah Lions", "Grizzly Bears", "Hill Giant"}) card(n, rival, ZoneType.Battlefield);
            forge.game.spellability.SpellAbility sa = fork.getFirstSpellAbility();
            sa.setActivatingPlayer(me);
            if (!arm(g, "random", seed).chooseTargetsFor(sa)) continue;   // the arm drew CANCEL
            List<Integer> s = new ArrayList<>();
            for (forge.game.GameObject t : sa.getTargets()) s.add(sa.getDividedValue(t));
            Assert.assertEquals(s.stream().mapToInt(Integer::intValue).sum(), 4, "all 4 divided: " + s);
            Assert.assertTrue(s.stream().allMatch(v -> v >= 1), "a target was given 0: " + s);
            if (s.size() == 2) pairs.add(s);
        }
        Assert.assertEquals(pairs, new java.util.HashSet<>(Arrays.asList(Arrays.asList(1, 3), Arrays.asList(2, 2),
                Arrays.asList(3, 1))), "every split of 4 between two targets is drawn");
    }

    private static Card walker(String name, Player p, int loyalty) {
        Card c = card(name, p, ZoneType.Battlefield);
        c.addCounterInternal(forge.game.card.CounterEnumType.LOYALTY, loyalty, p, false, null, null);
        return c;
    }

    /** Audit 9, item 2: Thrasta (trample over planeswalkers) attacks Jace Beleren (loyalty 3), blocked by Grizzly
     *  Bears; the engine passes the planeswalker in the blocker list and the player as the defender. Its lethal was
     *  toughness-based ("lethal damage: 0") and a split skipping it went to the player. Lethal is its loyalty, it is
     *  labelled the attacked planeswalker, and a split that skips it is sent back with the reason. */
    @Test
    public void tramplingOverAPlaneswalkerNeedsItsLoyaltyFirst() {
        Game g = bareGame(PhaseType.COMBAT_DAMAGE);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card thrasta = card("Thrasta, Tempest's Roar", me, ZoneType.Battlefield);
        Card bears = card("Grizzly Bears", rival, ZoneType.Battlefield);
        Card jace = walker("Jace Beleren", rival, 3);
        List<String> asks = new ArrayList<>();
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 1").on("COMBAT DAMAGE ASSIGNMENT", p -> {
            asks.add(p); return asks.size() == 1 ? "ALLOC: 2, 0, 5" : "ALLOC: 2, 3, 2"; });
        Map<Card, Integer> r = seat(g, model, model).assignCombatDamage(thrasta, new CardCollection(Arrays.asList(bears, jace)),
                null, 7, rival, true);
        String first = asks.get(0).substring(asks.get(0).lastIndexOf("DECISION:"));
        Assert.assertFalse(first.contains("lethal damage: 0"), "a planeswalker's lethal is its loyalty:\n" + first);
        Assert.assertTrue(first.contains("the attacked planeswalker"), "labelled as the attacked permanent:\n" + first);
        Assert.assertFalse(first.contains("blocked by 2"), "the planeswalker is not a blocker:\n" + first);
        Assert.assertEquals(asks.size(), 2, "the split that skipped the planeswalker was sent back: " + r);
        Assert.assertTrue(asks.get(1).contains("loyalty"), "with the reason:\n" + asks.get(1));
        Assert.assertEquals(r.get(jace), Integer.valueOf(3), "three on Jace: " + r);
        Assert.assertEquals(r.get(null), Integer.valueOf(2), "two to the player: " + r);
        for (String a : asks) {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("[A-Za-z]+ \\(\\d+\\)")
                    .matcher(a.substring(a.lastIndexOf("DECISION:")));
            Assert.assertFalse(m.find(), "no engine id in the ask: " + (m.find(0) ? m.group() : ""));
        }
    }

    /** An ordinary trampler attacking a planeswalker with a blocker in front: the excess goes to the planeswalker
     *  (the engine's defender), labelled the attacked permanent, not the player. Pin. */
    @Test
    public void anOrdinaryTramplersExcessGoesToTheAttackedPlaneswalker() {
        Game g = bareGame(PhaseType.COMBAT_DAMAGE);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card dreadmaw = card("Colossal Dreadmaw", me, ZoneType.Battlefield);
        Card bears = card("Grizzly Bears", rival, ZoneType.Battlefield);
        Card jace = walker("Jace Beleren", rival, 3);
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 1").on("COMBAT DAMAGE ASSIGNMENT", p -> "ALLOC: 2, 4");
        Map<Card, Integer> r = seat(g, model, model).assignCombatDamage(dreadmaw, new CardCollection(bears), null, 6, jace, true);
        String q = model.prompts.get(model.prompts.size() - 1);
        q = q.substring(q.lastIndexOf("DECISION:"));
        Assert.assertTrue(q.contains("Jace Beleren") && q.contains("the attacked permanent"), q);
        Assert.assertEquals(r.get(null), Integer.valueOf(4), "four trample over to the defender, Jace: " + r);
    }

    /** A trampler attacking a battle, blocked: the excess goes to the battle, labelled the attacked permanent. Pin. */
    @Test
    public void aTramplersExcessGoesToTheAttackedBattle() {
        Game g = bareGame(PhaseType.COMBAT_DAMAGE);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card dreadmaw = card("Colossal Dreadmaw", me, ZoneType.Battlefield);
        Card bears = card("Grizzly Bears", rival, ZoneType.Battlefield);
        Card battle = card("Invasion of Zendikar", rival, ZoneType.Battlefield);
        battle.addCounterInternal(forge.game.card.CounterEnumType.DEFENSE, 3, rival, false, null, null);
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 1").on("COMBAT DAMAGE ASSIGNMENT", p -> "ALLOC: 2, 4");
        Map<Card, Integer> r = seat(g, model, model).assignCombatDamage(dreadmaw, new CardCollection(bears), null, 6, battle, true);
        String q = model.prompts.get(model.prompts.size() - 1);
        q = q.substring(q.lastIndexOf("DECISION:"));
        Assert.assertTrue(q.contains("Invasion of Zendikar") && q.contains("the attacked permanent"), q);
        Assert.assertEquals(r.get(null), Integer.valueOf(4), "four trample over to the battle: " + r);
        Assert.assertEquals(PlayerControllerLLM.lethalDamage(dreadmaw, battle), 3, "a battle's lethal is its defense");
    }
    /** Audit 9, item 4: under Propaganda the attackers ask never stated the cost (it was asked per attacker only after
     *  the declaration). The ask now says what attacking the taxing player costs, read from the engine. */
    @Test
    public void theAttackersAskStatesTheAttackTax() {
        Game g = bareGame(PhaseType.COMBAT_DECLARE_ATTACKERS);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        card("Grizzly Bears", me, ZoneType.Battlefield);
        card("Forest", me, ZoneType.Battlefield);
        card("Forest", me, ZoneType.Battlefield);
        card("Propaganda", rival, ZoneType.Battlefield);
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 1").on("declare attackers", p -> "PICKS: none");
        seat(g, model, model).declareAttackers(me, new forge.game.combat.Combat(me));
        String q = model.prompts.stream().filter(x -> x.contains("declare attackers")).findFirst().orElse("");
        q = q.substring(Math.max(0, q.lastIndexOf("DECISION:")));
        Assert.assertTrue(q.contains("Attacking Rival costs {2} per attacker"), "the tax is stated:\n" + q);
    }

    /** r-fz2/g-fz36 T6: Crazed Goblin ("attacks each combat if able") was the one creature on offer, and the ask said
     *  "you may attack with none" and nothing of the requirement; the engine refused "none" twice, and only the
     *  refusal note named it. The ask now states the engine's attack requirements and restrictions up front, and does
     *  not offer "none" when the engine would refuse it. */
    @Test
    public void theAttackersAskStatesAMustAttackRequirementUpFront() {
        Game g = bareGame(PhaseType.COMBAT_DECLARE_ATTACKERS);
        Player me = g.getPlayers().get(0);
        card("Crazed Goblin", me, ZoneType.Battlefield);
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 1").on("declare attackers", p -> "PICKS: 1");
        forge.game.combat.Combat combat = new forge.game.combat.Combat(me);
        g.getPhaseHandler().setCombat(combat);   // as in a game: the requirement's count reads the game's combat
        seat(g, model, model).declareAttackers(me, combat);
        Assert.assertEquals(combat.getAttackers().size(), 1, "the goblin attacks: " + combat.getAttackers());
        String q = model.prompts.stream().filter(x -> x.contains("declare attackers")).findFirst().orElse("");
        q = q.substring(Math.max(0, q.lastIndexOf("DECISION:")));
        Assert.assertTrue(q.contains("Crazed Goblin") && q.contains("attacks this combat if able"),
                "the requirement is stated in the first ask:\n" + q);
        Assert.assertFalse(q.contains("you may attack with none"), "none is not legal here:\n" + q);
    }

    /** Silent Arbiter and two creatures: the global limit is stated in the first ask, and none stays legal. */
    @Test
    public void theAttackersAskStatesAnAttackLimitUpFront() {
        Game g = bareGame(PhaseType.COMBAT_DECLARE_ATTACKERS);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        card("Grizzly Bears", me, ZoneType.Battlefield);
        card("Grizzly Bears", me, ZoneType.Battlefield);
        card("Silent Arbiter", rival, ZoneType.Battlefield);
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 1").on("declare attackers", p -> "PICKS: none");
        seat(g, model, model).declareAttackers(me, new forge.game.combat.Combat(me));
        String q = model.prompts.stream().filter(x -> x.contains("declare attackers")).findFirst().orElse("");
        q = q.substring(Math.max(0, q.lastIndexOf("DECISION:")));
        Assert.assertTrue(q.contains("at most 1 creature can attack this combat"), "the limit is stated:\n" + q);
        Assert.assertTrue(q.contains("you may attack with none"), "none is legal here:\n" + q);
    }

    /** Three players, Public Enemy on Third's creature ("all creatures attack enchanted creature's controller each
     *  combat if able"): the requirement names the defender, Third, not just "attacks this combat if able". */
    @Test
    public void aRequirementToAttackOnePlayerNamesThatPlayer() {
        Game g = bareGame(PhaseType.COMBAT_DECLARE_ATTACKERS, 3);
        Player me = g.getPlayers().get(0), third = g.getPlayers().get(2);
        card("Grizzly Bears", me, ZoneType.Battlefield);
        Card elves = card("Llanowar Elves", third, ZoneType.Battlefield);
        card("Public Enemy", third, ZoneType.Battlefield).attachToEntity(elves, null);
        String q = firstAttackAsk(g, me);
        Assert.assertTrue(q.contains("attacks Third this combat if able"), "the defender is named:\n" + q);
        Assert.assertFalse(q.contains("attacks Rival"), "Rival is no requirement:\n" + q);
    }

    /** Three players, the Bears goaded by Rival: it attacks if able, and a player other than Rival (Third) if able;
     *  the goader is named, not "the one who goaded it". */
    @Test
    public void aGoadedCreatureNamesWhoGoadedItAmongThreeSeats() {
        Game g = bareGame(PhaseType.COMBAT_DECLARE_ATTACKERS, 3);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card bears = card("Grizzly Bears", me, ZoneType.Battlefield);
        bears.addGoad(g.getNextTimestamp(), rival);
        String q = firstAttackAsk(g, me);
        Assert.assertTrue(q.contains("goaded by Rival") && q.contains("attacks Third (not Rival) if able"),
                "the goader and the defender it must prefer are named:\n" + q);
    }

    /** Two players, goaded by the only opponent: it must attack that opponent (no other player to prefer). */
    @Test
    public void aGoadedCreatureWithOnlyItsGoaderToAttackAttacksTheGoader() {
        Game g = bareGame(PhaseType.COMBAT_DECLARE_ATTACKERS);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card bears = card("Grizzly Bears", me, ZoneType.Battlefield);
        bears.addGoad(g.getNextTimestamp(), rival);
        String q = firstAttackAsk(g, me);
        Assert.assertTrue(q.contains("goaded by Rival") && q.contains("attacks Rival this combat if able"), q);
        Assert.assertFalse(q.contains("a player other than"), "there is no other player:\n" + q);
    }

    /** Three players, the Bears goaded by both opponents: no other player to attack, so it attacks one of its
     *  goaders, and a creature attacks one player: "Rival or Third", never "Rival and Third". */
    @Test
    public void aCreatureGoadedByBothOpponentsAttacksOneOfThem() {
        Game g = bareGame(PhaseType.COMBAT_DECLARE_ATTACKERS, 3);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1), third = g.getPlayers().get(2);
        Card bears = card("Grizzly Bears", me, ZoneType.Battlefield);
        bears.addGoad(g.getNextTimestamp(), rival);
        bears.addGoad(g.getNextTimestamp(), third);
        String q = firstAttackAsk(g, me);
        Assert.assertTrue(q.contains("goaded by Rival and Third: it attacks Rival or Third this combat if able"), q);
    }

    private static String firstAttackAsk(Game g, Player me) {
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 1").on("declare attackers", p -> "PICKS: 1");
        forge.game.combat.Combat combat = new forge.game.combat.Combat(me);
        g.getPhaseHandler().setCombat(combat);
        seat(g, model, model).declareAttackers(me, combat);
        String q = model.prompts.stream().filter(x -> x.contains("declare attackers")).findFirst().orElse("");
        return q.substring(Math.max(0, q.lastIndexOf("DECISION:")));
    }

    /** Three players, Ghostly Prison under Third only: the tax is stated for Third and not for Rival. */
    @Test
    public void theAttackTaxIsStatedPerDefender() {
        Game g = bareGame(PhaseType.COMBAT_DECLARE_ATTACKERS, 3);
        Player me = g.getPlayers().get(0), third = g.getPlayers().get(2);
        card("Grizzly Bears", me, ZoneType.Battlefield);
        card("Forest", me, ZoneType.Battlefield);
        card("Forest", me, ZoneType.Battlefield);
        card("Ghostly Prison", third, ZoneType.Battlefield);
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 1").on("declare attackers", p -> "PICKS: none");
        seat(g, model, model).declareAttackers(me, new forge.game.combat.Combat(me));
        String q = model.prompts.stream().filter(x -> x.contains("declare attackers")).findFirst().orElse("");
        q = q.substring(Math.max(0, q.lastIndexOf("DECISION:")));
        Assert.assertTrue(q.contains("Attacking Third costs {2} per attacker"), "Third's tax is stated:\n" + q);
        Assert.assertFalse(q.contains("Attacking Rival costs"), "Rival has none:\n" + q);
    }
    /** Brainwash on one of three attackers: only that one pays, so the tax is not "per attacker"; the creature that
     *  pays is named by its handle (review of audit 9: the line read "costs {3} per attacker"). */
    @Test
    public void anAttackTaxOnSomeAttackersNamesThem() {
        Game g = bareGame(PhaseType.COMBAT_DECLARE_ATTACKERS);
        Player me = g.getPlayers().get(0);
        Card bears = card("Grizzly Bears", me, ZoneType.Battlefield);
        card("Savannah Lions", me, ZoneType.Battlefield);
        card("Grizzly Bears", me, ZoneType.Battlefield);
        for (int i = 0; i < 3; i++) card("Forest", me, ZoneType.Battlefield);
        Card brainwash = card("Brainwash", g.getPlayers().get(1), ZoneType.Battlefield);
        brainwash.attachToEntity(bears, null);
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 1").on("declare attackers", p -> "PICKS: none");
        PlayerControllerLLM seat = seat(g, model, model);
        seat.declareAttackers(me, new forge.game.combat.Combat(me));
        String q = model.prompts.stream().filter(x -> x.contains("declare attackers")).findFirst().orElse("");
        q = q.substring(Math.max(0, q.lastIndexOf("DECISION:")));
        Assert.assertFalse(q.contains("per attacker"), "one of three pays, not every attacker:\n" + q);
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("Attacking Rival costs \\{3\\} for Grizzly Bears @(\\d+)\\.")
                .matcher(q);
        Assert.assertTrue(m.find(), "the creature that pays is named by its handle:\n" + q);
        Assert.assertTrue(java.util.regex.Pattern.compile("attached: Brainwash @\\d+\\] @" + m.group(1) + "\\b").matcher(q).find(),
                "the handle is the enchanted Bears' in the menu:\n" + q);
    }

    /** The engine has a block tax too (Qal Sisma Behemoth: "can't block unless you pay {2}"): the blockers ask states
     *  it, as the attackers ask states an attack tax. */
    @Test
    public void theBlockersAskStatesTheBlockTax() {
        Game g = bareGame(PhaseType.COMBAT_DECLARE_BLOCKERS);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        g.getPhaseHandler().devModeSet(PhaseType.COMBAT_DECLARE_BLOCKERS, rival);
        card("Qal Sisma Behemoth", me, ZoneType.Battlefield);
        card("Forest", me, ZoneType.Battlefield);
        card("Forest", me, ZoneType.Battlefield);
        Card lions = card("Savannah Lions", rival, ZoneType.Battlefield);
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("BLOCKS: NONE");
        forge.game.combat.Combat combat = new forge.game.combat.Combat(rival);
        combat.addAttacker(lions, me);
        seat(g, model, model).declareBlockers(me, combat);
        String q = model.prompts.stream().filter(x -> x.contains("declare blockers")).findFirst().orElse("");
        q = q.substring(Math.max(0, q.lastIndexOf("DECISION:")));
        Assert.assertTrue(q.contains("Blocking with Qal Sisma Behemoth costs {2}"), "the block tax is stated:\n" + q);
    }

    /** Sweep fz10, g-fz07: an attacker that must be blocked (Predatory Impetus there; Prized Unicorn here, "all
     *  creatures able to block it do so") and an ask that offered "an empty list for no blocks"; the engine refused
     *  none twice and the decision was lost. The first ask now carries the engine's verdict on the empty set. */
    @Test
    public void theBlockersAskSaysWhenNoBlocksIsIllegal() {
        String q = firstBlockAsk("Prized Unicorn");
        Assert.assertTrue(q.contains("\nREQUIRED: no blocks is not legal here: "), "the requirement is stated:\n" + q);
        Assert.assertTrue(java.util.regex.Pattern.compile("\nYOUR BLOCKERS: [^\n]*\nREQUIRED: no blocks is not legal here: Grizzly Bears 2/2 @\\d+ [^\n]*\nANSWER: ")
                .matcher(q).find(), "the engine's reason names the blocker by its handle:\n" + q);
        Assert.assertFalse(q.contains("an empty list for no blocks"), "no offer of none:\n" + q);
        noEngineId(q);
    }

    /** The same must-be-blocked ask under a legacy profile keeps its bytes: no REQUIRED line, and the answer line
     *  still offers an empty list (legacy profiles are frozen; the REQUIRED line is the faithful framing's). */
    @Test
    public void aLegacyBlockersAskKeepsItsBytesUnderARequirement() {
        PlayerControllerLLM.TEST_PROFILE_OVERRIDE = ContextProfile.V3_COMPACT;
        String q = firstBlockAsk("Prized Unicorn", "{\"blocks\":[[1,1]]}");
        Assert.assertTrue(q.contains("declare blockers"), "the blockers ask was seen:\n" + q);
        Assert.assertFalse(q.contains("REQUIRED"), "no REQUIRED line on a legacy ask:\n" + q);
        Assert.assertTrue(q.contains("ANSWER: call `answer` with `blocks`: pairs of a blocker number and an attacker number"
                + " (an empty list for no blocks).\n"), "the legacy answer line keeps its offer of none:\n" + q);
        asked.clear();   // AskContract is the faithful framing's (a DECISION: line); a legacy ask has none
    }

    /** A faithful seat that still answers no blocks under a requirement is refused in the ask's own names: the
     *  engine's "Grizzly Bears (31) must block ..." named an id the faithful profile never shows, and "these blocks
     *  are not legal together" was said of an empty list. */
    @Test
    public void anEmptyDeclarationIsRefusedInTheAsksNames() {
        firstBlockAsk("Prized Unicorn", "{\"blocks\":[]}");
        Assert.assertTrue(lastModel.chats.size() > 1, "the empty list was refused");
        com.google.gson.JsonArray msgs = com.google.gson.JsonParser.parseString(lastModel.chats.get(1)).getAsJsonArray();
        String refusal = msgs.get(msgs.size() - 1).getAsJsonObject().get("content").getAsString();   // the tool result
        Assert.assertTrue(refusal.contains("no blocks is not legal here: Grizzly Bears 2/2 @"),
                "the refusal names the blocker by its handle:\n" + refusal);
        Assert.assertFalse(refusal.contains("not legal together"), "an empty list is not blocks together:\n" + refusal);
        Assert.assertFalse(java.util.regex.Pattern.compile("Grizzly Bears \\(\\d+\\)").matcher(refusal).find(),
                "no engine id in the refusal:\n" + refusal);
    }

    /** The same ask without a requirement keeps its answer line, with the offer of none, and no REQUIRED line. */
    @Test
    public void aFreeBlockersAskStillOffersNone() {
        String q = firstBlockAsk("Savannah Lions");
        Assert.assertEquals(q, "DECISION: COMBAT — declare blockers. Incoming: Savannah Lions 2/1 @1. Your blockers: Grizzly Bears"
                + " 2/2 @2. Assign blocks (each blocker blocks one attacker). Weigh your life total vs losing blockers.\n"
                + "ATTACKERS: 1 = Savannah Lions 2/1 @1\nYOUR BLOCKERS: 1 = Grizzly Bears 2/2 @2\n"
                + "ANSWER: call `answer` with `blocks`: pairs of a blocker number and an attacker number (an empty list for no"
                + " blocks).\n", "the ask is byte for byte the one before");
        Assert.assertFalse(q.contains("REQUIRED"), q);
    }

    private RepeatTest.Script lastModel;

    private String firstBlockAsk(String attacker) { return firstBlockAsk(attacker, "{\"blocks\":[[1,1]]}"); }

    private String firstBlockAsk(String attacker, String answer) {
        Game g = bareGame(PhaseType.COMBAT_DECLARE_BLOCKERS);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        g.getPhaseHandler().devModeSet(PhaseType.COMBAT_DECLARE_BLOCKERS, rival);
        card("Grizzly Bears", me, ZoneType.Battlefield);
        Card a = card(attacker, rival, ZoneType.Battlefield);
        RepeatTest.Script model = new RepeatTest.Script(x -> answer);   // a tool-lane model
        lastModel = model;
        forge.game.combat.Combat combat = new forge.game.combat.Combat(rival);
        combat.addAttacker(a, me);
        RepeatTest.seatOn(g, model).declareBlockers(me, combat);
        String q = model.prompts.stream().filter(x -> x.contains("declare blockers")).findFirst().orElse("");
        return q.substring(Math.max(0, q.lastIndexOf("DECISION:")));
    }
    /** Audit 9, item 5: a window is passed unasked only when the IDENTICAL spot was passed. The passed-spot key read
     *  each permanent's id, tapped state, counters and P/T, so an opponent's unmorph of a face-down 2/2 into
     *  Whipcorder (a 2/2) with an empty stack, a marked damage point, an aura moved between two equal creatures and a
     *  floating mana of another colour all collided with the spot passed before, and the seat's window was skipped. */
    @Test
    public void aDifferentSpotIsAskedNotPassedAsTheSame() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        g.getPhaseHandler().devModeSet(PhaseType.MAIN1, rival);
        Card mountain = card("Mountain", me, ZoneType.Battlefield);
        card("Lightning Bolt", me, ZoneType.Hand);
        Card morph = card("Whipcorder", rival, ZoneType.Battlefield);
        morph.turnFaceDown(true);
        Card bears = card("Grizzly Bears", rival, ZoneType.Battlefield);
        Card bears2 = card("Grizzly Bears", rival, ZoneType.Battlefield);
        Card pacifism = card("Pacifism", rival, ZoneType.Battlefield);
        pacifism.attachToEntity(bears, null);
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 1")
                .on("You have priority", GoldenChecksTest.choice("PASS"));
        PlayerControllerLLM ctrl = seat(g, model, model);
        Assert.assertNull(ctrl.chooseSpellAbilityToPlay(), "the seat passed");
        int asked = model.prompts.size();
        Assert.assertTrue(asked > 0, "the first window was asked");
        ctrl.chooseSpellAbilityToPlay();
        Assert.assertEquals(model.prompts.size(), asked, "the identical spot is passed unasked (pin)");
        forge.game.mana.Mana green = new forge.game.mana.Mana(forge.card.MagicColor.GREEN, mountain, null, rival);
        String[] what = {"the unmorph", "a marked damage point", "the aura moved", "a mana of another colour"};
        Runnable[] change = {
            () -> morph.turnFaceUp(false, null),
            () -> bears2.setDamage(1),
            () -> pacifism.attachToEntity(bears2, null),
            () -> rival.getManaPool().addMana(new forge.game.mana.Mana(forge.card.MagicColor.RED, mountain, null, rival)),
        };
        for (int i = 0; i < change.length; i++) {
            if (i == 3) rival.getManaPool().addMana(green);
            ctrl.chooseSpellAbilityToPlay();
            asked = model.prompts.size();
            change[i].run();
            if (i == 3) rival.getManaPool().removeMana(green);
            ctrl.chooseSpellAbilityToPlay();
            Assert.assertEquals(model.prompts.size(), asked + 1, "after " + what[i] + " the window is asked");
        }
    }
    /** Review of audit 9, item 5: the key still missed a keyword gained until end of turn (Jump resolved on a Grizzly
     *  Bears, nothing left on the stack), a player's energy, the monarch, the seat's hand contents at the same size
     *  and a graveyard's contents at the same size: each is a new spot, asked; the unchanged spot is still passed. */
    @Test
    public void aGainedKeywordAndOtherHiddenChangesAreANewSpot() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        g.getPhaseHandler().devModeSet(PhaseType.MAIN1, rival);
        card("Mountain", me, ZoneType.Battlefield);
        card("Lightning Bolt", me, ZoneType.Hand);
        Card shock = card("Shock", me, ZoneType.Library);
        Card bolt2 = card("Lightning Bolt", me, ZoneType.Library);
        Card bears = card("Grizzly Bears", rival, ZoneType.Battlefield);
        Card jump = card("Jump", rival, ZoneType.Hand);
        Card giant = card("Hill Giant", rival, ZoneType.Graveyard);
        Card ogre = card("Gray Ogre", rival, ZoneType.Library);
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 1")
                .on("You have priority", GoldenChecksTest.choice("PASS"));
        PlayerControllerLLM ctrl = seat(g, model, model);
        Assert.assertNull(ctrl.chooseSpellAbilityToPlay(), "the seat passed");
        int asked = model.prompts.size();
        ctrl.chooseSpellAbilityToPlay();
        Assert.assertEquals(model.prompts.size(), asked, "the identical spot is passed unasked (pin)");
        String[] what = {"flying gained until end of turn", "an energy counter", "the monarch",
            "the seat's hand at the same size", "a graveyard at the same size"};
        Runnable[] change = {
            () -> {
                forge.game.spellability.SpellAbility sa = jump.getFirstSpellAbility();
                sa.setActivatingPlayer(rival);
                sa.getTargets().add(bears);
                forge.game.ability.AbilityUtils.resolve(sa);
                Assert.assertTrue(bears.hasKeyword(forge.game.keyword.Keyword.FLYING), "Jump resolved");
                Assert.assertTrue(g.getStack().isEmpty(), "nothing left on the stack");
            },
            () -> rival.addCounterInternal(forge.game.card.CounterEnumType.ENERGY, 1, rival, false, null, null),
            () -> g.setMonarch(rival),
            () -> {
                Card inHand = me.getCardsIn(ZoneType.Hand).get(0);
                g.getAction().moveTo(ZoneType.Library, inHand, null, null);
                g.getAction().moveTo(ZoneType.Hand, inHand == shock ? bolt2 : shock, null, null);
            },
            () -> {
                g.getAction().moveTo(ZoneType.Library, giant, null, null);
                g.getAction().moveTo(ZoneType.Graveyard, ogre, null, null);
            },
        };
        for (int i = 0; i < change.length; i++) {
            ctrl.chooseSpellAbilityToPlay();
            asked = model.prompts.size();
            change[i].run();
            ctrl.chooseSpellAbilityToPlay();
            Assert.assertEquals(model.prompts.size(), asked + 1, "after " + what[i] + " the window is asked");
        }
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
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("[A-Za-z] \\(\\d+\\)").matcher(q);
        Assert.assertFalse(m.find(), "no engine id in the ask:\n" + q);
    }

    /** Audit 9, item 6: the commander's zone-change replacement passed the engine's question as is: "hand or library"
     *  with no word of which, and the card's toString carried the engine id. */
    @Test
    public void theCommanderReplacementSaysWhereItWouldGo() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card cmdr = card("Grizzly Bears", me, ZoneType.Battlefield);
        Card host = card("Island", me, ZoneType.Battlefield);
        String desc = "If a commander would be put into its owner's hand or library from anywhere, its owner may put it"
                + " into the command zone instead.";
        forge.game.replacement.ReplacementEffect re = forge.game.replacement.ReplacementHandler.parseReplacement(
                "Event$ Moved | ValidCard$ Card.IsCommander | Secondary$ True | Optional$ True | OptionalDecider$ You"
                + " | CommanderMoveReplacement$ True | Destination$ Hand,Library | Description$ " + desc, host, true);
        re.setOverridingAbility(forge.game.ability.AbilityFactory.getAbility(
                "DB$ ChangeZone | Origin$ Battlefield | Destination$ Command | Defined$ ReplacedCard", host));
        forge.game.spellability.SpellAbility esa = re.ensureAbility();
        Map<forge.game.ability.AbilityKey, Object> rp = forge.game.ability.AbilityKey.mapFromAffected(cmdr);
        rp.put(forge.game.ability.AbilityKey.Destination, ZoneType.Library);
        esa.setReplacingObject(forge.game.ability.AbilityKey.OriginalParams, rp);
        String question = Localizer.getInstance().getMessage("lblApplyCardReplacementEffectToCardConfirm",
                host.getName(), cmdr.toString(), desc);
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 1");
        seat(g, model, model).confirmReplacementEffect(re, esa, cmdr, question);
        String q = model.prompts.isEmpty() ? "" : model.prompts.get(model.prompts.size() - 1);
        q = q.substring(Math.max(0, q.lastIndexOf("DECISION:")));
        Assert.assertTrue(q.contains("library") && !q.contains("hand or library"), "which destination:\n" + q);
        Assert.assertTrue(q.contains("command zone instead"), "what is decided:\n" + q);
        noEngineId(q);
    }

    /** Fact or Fiction: the opponent who separates the piles is asked under the engine's title "Chooser:" with no
     *  word of what the chosen player does. */
    @Test
    public void factOrFictionsSeparatorAskSaysWhatTheChosenPlayerDoes() {
        Game g = bareGame(PhaseType.MAIN1, 3);
        Player me = g.getPlayers().get(0);
        Card fof = card("Fact or Fiction", me, ZoneType.Hand);
        forge.game.spellability.SpellAbility piles = fof.getFirstSpellAbility().getSubAbility();
        piles.setActivatingPlayer(me);
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 1");
        seat(g, model, model).chooseSingleEntityForEffect(new forge.util.collect.FCollection<>(me.getOpponents()), null, piles,
                Localizer.getInstance().getMessage("lblChooser") + ":", false, null, null);
        String q = model.prompts.isEmpty() ? "" : model.prompts.get(model.prompts.size() - 1);
        q = q.substring(Math.max(0, q.lastIndexOf("DECISION:")));
        String title = q.contains("[") ? q.substring(0, q.indexOf('[')) : q;   // the card's own text follows in brackets
        Assert.assertTrue(title.contains("separates"), "what the chosen opponent does:\n" + q);
    }

    /** Blessing of Frost (divide +1/+1 counters among creatures chosen, no targets): each "how many on this one" ask
     *  stated neither the total left nor how many cards follow. */
    @Test
    public void aCountersDivisionAskStatesWhatRemains() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card bears = card("Grizzly Bears", me, ZoneType.Battlefield);
        Card elves = card("Llanowar Elves", me, ZoneType.Battlefield);
        Card lions = card("Savannah Lions", me, ZoneType.Battlefield);
        Card blessing = card("Blessing of Frost", me, ZoneType.Hand);
        forge.game.spellability.SpellAbility sa = blessing.getFirstSpellAbility();
        sa.setActivatingPlayer(me);
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 1").on("distribute counters", p -> "PICKS: 1,2,3");
        PlayerControllerLLM ctrl = seat(g, model, model);
        Map<String, Object> params = new java.util.HashMap<>();
        params.put("CounterType", forge.game.card.CounterEnumType.P1P1);
        ctrl.chooseCardsForEffect(new CardCollection(Arrays.asList(bears, elves, lions)), sa,
                "Choose any number of creatures you control to distribute counters to", 0, 3, false, params);
        params.put("Target", bears);
        ctrl.chooseNumber(sa, Localizer.getInstance().getMessage("lblHowManyCountersThis", bears.getTranslatedName()), 1, 4, params);
        String q = decision(model, "COUNTERS: put how many");
        Assert.assertTrue(q.contains("4 remaining +1/+1 counters"), "the total left:\n" + q);
        Assert.assertTrue(q.contains("2 more cards to follow"), "the cards to come:\n" + q);
        noEngineId(q);
    }
    /** Audit 9, "not checked" (a): "add two mana in any combination of colours" (Market Festival, ManaEffect's
     *  specifyManaCombo). Not overridden, the inherited AI method asked chooseColor per mana, which the seat answers,
     *  so the model chose; but each ask read only "Choose a color", with no word that it was one of two. Each ask now
     *  says which mana of how many and what was chosen so far. Audit 16: the whole combination is now ONE ask (N
     *  picks, a colour again allowed); "different colors" keeps one ask per mana. */
    @Test
    public void aManaCombinationIsTheSeatsPickByPick() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card festival = card("Market Festival", me, ZoneType.Battlefield);
        forge.game.spellability.SpellAbility sa = festival.getFirstSpellAbility();
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 2").on("in any combination", p -> "PICKS: 2, 2");
        Map<Byte, Integer> r = seat(g, model, model).specifyManaCombo(sa, forge.card.ColorSet.fromNames("W", "U", "B", "R", "G"), 2, false);
        Assert.assertEquals(r.values().stream().mapToInt(Integer::intValue).sum(), 2, "two mana: " + r);
        Assert.assertEquals(r.size(), 1, "both the colour the model named: " + r);
        Assert.assertEquals(model.prompts.size(), 1, "one ask for the whole combination");
        String ask = decision(model, "Choose the colors of 2 mana in any combination");
        Assert.assertFalse(ask.isEmpty());
        // The ask reuses the modes' answer spec: the ask itself names the field and says each pick is a colour.
        Assert.assertTrue(ask.contains("Answer with the `options` field") && ask.contains("each pick is a color"), ask);
        GoldenChecksTest.Script diff = new GoldenChecksTest.Script("CHOICE: 2");
        r = seat(g, diff, diff).specifyManaCombo(sa, forge.card.ColorSet.fromNames("W", "U", "B", "R", "G"), 2, true);
        Assert.assertEquals(r.size(), 2, "two different colours: " + r);
        String q1 = decision(diff, "mana 1 of 2"), q2 = decision(diff, "mana 2 of 2");
        Assert.assertFalse(q1.isEmpty() || q2.isEmpty(), "each ask says which mana of how many: " + diff.prompts.size());
    }
    /** Review of 2026-12-20 item 2: "up to two target creatures" (Blades of Velis Vel, minimum 0) whose answer is
     *  lost takes no target, and the row said "->first". It now says "->none". */
    @Test
    public void aLostUpToTargetSetWithMinimumZeroIsLabelledNone() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card blades = card("Blades of Velis Vel", me, ZoneType.Hand);
        card("Grizzly Bears", me, ZoneType.Battlefield);
        card("Serra Angel", rival, ZoneType.Battlefield);
        forge.game.spellability.SpellAbility sa = blades.getFirstSpellAbility();
        sa.setActivatingPlayer(me);
        // Any reply reads as a legal pick here (an unreadable one is none): no reply is the lost answer.
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("no idea").on("Choose TARGETS", p -> null);
        PlayerControllerLLM ctrl = seat(g, model, model);
        java.io.StringWriter rows = new java.io.StringWriter();   // the row goes to the game line only
        EvalLog.closeForTest();
        try {
            EvalLog.initToWriter(rows, "lost-up-to.jsonl");
            ctrl.chooseTargetsFor(sa);
        } finally {
            EvalLog.closeForTest();
        }
        Assert.assertTrue(model.prompts.stream().anyMatch(p -> p.contains("Choose TARGETS")), "the targets were asked");
        String row = rows.toString().replace("\\u003e", ">");   // the JSON writer escapes '>'
        Assert.assertTrue(row.contains("targets(multi,bridge-down)->none"), row);
        Assert.assertEquals(sa.getTargets().size(), 0, "no target taken");
    }

    /** A TRIGGERED "up to two target creatures" (Intrusive Packbeast's enters trigger, TargetMin$ 0, TargetMax$ 2)
     *  answered with no target: the seat is offered 0 to 2, the trigger goes on the stack with no target and
     *  resolves doing nothing, as for a person who picks none; no lost-answer row, no exception, no Forge-AI
     *  fallback. */
    @Test
    public void aTriggeredUpToTwoTargetsAnsweredWithNoneResolvesWithNone() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card beast = card("Intrusive Packbeast", me, ZoneType.Battlefield);
        Card bears = card("Grizzly Bears", rival, ZoneType.Battlefield);
        Card angel = card("Serra Angel", rival, ZoneType.Battlefield);
        forge.game.trigger.Trigger t = beast.getTriggers().get(0);
        forge.game.spellability.SpellAbility sa = t.ensureAbility().copy(beast, me, false);
        sa.setActivatingPlayer(me);
        forge.game.trigger.WrappedAbility w = new forge.game.trigger.WrappedAbility(t, sa, me);
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 1").on("Choose TARGETS", q -> "PICKS: none");
        PlayerControllerLLM ctrl = seat(g, model, model);
        java.io.StringWriter rows = new java.io.StringWriter();
        EvalLog.closeForTest();
        String log;
        try {
            EvalLog.initToWriter(rows, "trigger-up-to-none.jsonl");
            log = LineFindingProbeTest.logOf(() -> {
                ctrl.orderAndPlaySimultaneousSa(new ArrayList<>(List.of(w)));
                Assert.assertEquals(g.getStack().size(), 1, "the trigger went on the stack");
                g.getStack().resolveStack();
            });
        } finally {
            EvalLog.closeForTest();
        }
        String ask = decision(model, "Choose TARGETS");
        Assert.assertTrue(ask.contains("pick 0 to 2"), "zero targets were offered:\n" + ask);
        Assert.assertEquals(sa.getTargets().size(), 0, "no target taken");
        Assert.assertTrue(g.getStack().isEmpty(), "the trigger resolved and left the stack");
        Assert.assertFalse(bears.isTapped() || angel.isTapped(), "nothing was tapped");
        String row = rows.toString().replace("\\u003e", ">");
        Assert.assertFalse(row.contains("targets(multi,") || row.contains("no-model"), "no lost answer:\n" + row);
        Assert.assertFalse(log.contains("[FALLBACK->AI]"), "no Forge-AI fallback:\n" + log);
        Assert.assertFalse(log.contains("has no legal target"), "not dropped as untargetable:\n" + log);
    }

    /** Review of 2026-12-20 item 3: a lost mana-combination answer's row read "mana-combo(default)" with no cause;
     *  it names the cause as the other lost rows do. */
    @Test
    public void aLostManaCombinationNamesItsCause() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card festival = card("Market Festival", me, ZoneType.Battlefield);
        forge.game.spellability.SpellAbility sa = festival.getFirstSpellAbility();
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("no idea");
        PlayerControllerLLM ctrl = seat(g, model, model);
        String log = LineFindingProbeTest.logOf(() -> ctrl.specifyManaCombo(sa,
                forge.card.ColorSet.fromNames("W", "U"), 3, false));
        Assert.assertFalse(model.prompts.isEmpty(), "the combination was asked");
        Assert.assertTrue(log.contains("mana-combo(unparsed)->first of 2 legal x3"), log);
    }

    /** Audit 9, not checked (b): a player who has lost a four-player game (Game.onPlayerLost takes it out of
     *  getPlayers()): its permanents leave, it is no attack target or spell target, and the seat's state says it is
     *  out rather than leaving it unmentioned. */
    @Test
    public void aPlayerWhoLostIsOutEverywhere() {
        Game g = bareGame(PhaseType.MAIN1, 4);
        Player me = g.getPlayers().get(0), third = g.getPlayers().get(2);
        card("Grizzly Bears", me, ZoneType.Battlefield);
        card("Mountain", me, ZoneType.Battlefield);
        Card bolt = card("Lightning Bolt", me, ZoneType.Hand);
        Card thirdsBears = card("Grizzly Bears", third, ZoneType.Battlefield);
        third.setLife(0, null);
        g.onPlayerLost(third);
        Assert.assertFalse(thirdsBears.isInZone(ZoneType.Battlefield), "its permanents left the game");
        forge.game.combat.Combat combat = new forge.game.combat.Combat(me);
        Assert.assertFalse(combat.getDefendingPlayers().contains(third), "no attack target");
        forge.game.spellability.SpellAbility sa = bolt.getFirstSpellAbility();
        sa.setActivatingPlayer(me);
        // The candidates the seat's target ask offers (the engine's list); canTarget alone does not read who is in.
        Assert.assertFalse(sa.getTargetRestrictions().getAllCandidates(sa, true).contains(third), "no spell target");
        String state = new SeatObservation(g, me).render("Seat", ContextProfile.V4_FAITHFUL, "", null, 0);
        Assert.assertTrue(state.contains("Third") && state.contains("has lost"), "the state says Third is out:\n" + state);
    }
}
