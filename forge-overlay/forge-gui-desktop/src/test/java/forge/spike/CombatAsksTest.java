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
}
