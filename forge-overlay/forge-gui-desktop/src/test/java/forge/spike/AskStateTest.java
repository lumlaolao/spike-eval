package forge.spike;

import static forge.spike.LineFindingProbeTest.bareGame;
import static forge.spike.LineFindingProbeTest.card;

import org.testng.Assert;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import forge.ai.LobbyPlayerAi;
import forge.game.Game;
import forge.game.card.Card;
import forge.game.cost.Cost;
import forge.game.phase.PhaseType;
import forge.game.player.Player;
import forge.game.zone.ZoneType;

/** Two pr-review findings on the critique landing: an ask's state that outlived its ask, and an ask skipped. */
public class AskStateTest {

    @BeforeClass
    public void init() { new LineFindingProbeTest().initializeModel(); }

    @BeforeMethod
    public void faithful() { LlmSpikeGui.PlayerControllerLLM.TEST_PROFILE_OVERRIDE = LlmSpikeGui.ContextProfile.V4_FAITHFUL; }

    @AfterMethod(alwaysRun = true)
    public void legacy() { LlmSpikeGui.PlayerControllerLLM.TEST_PROFILE_OVERRIDE = null; }

    /** The attackers site sets the decision type for the next Spec; a decideMany that returns before offering
     *  `answer` (the random arm) left it set for whatever Spec came next. */
    @Test
    public void theAttackersTypeDoesNotOutliveItsAsk() throws Exception {
        Game g = bareGame(PhaseType.COMBAT_DECLARE_ATTACKERS);
        Player me = g.getPlayers().get(0);
        card("Grizzly Bears", me, ZoneType.Battlefield);
        card("Llanowar Elves", me, ZoneType.Battlefield);
        LineFindingProbeTest.Recorder model = new LineFindingProbeTest.Recorder("PICKS: NONE");
        LlmSpikeGui.PlayerControllerLLM ctrl = new LlmSpikeGui.PlayerControllerLLM(g, me,
                new LobbyPlayerAi("Seat", null), "Seat", "", model, model, "random");
        me.dangerouslySetController(ctrl);
        ctrl.declareAttackers(me, new forge.game.combat.Combat(me));
        java.lang.reflect.Field f = LlmSpikeGui.PlayerControllerLLM.class.getDeclaredField("askingWhat");
        f.setAccessible(true);
        Assert.assertNull(f.get(ctrl), "the attackers type leaked past its ask");
    }

    /** CLAUDE.md: no heuristic decides for the model; the only skips are a PASS-only menu and a spot already passed.
     *  An unless-cost another player had paid was declined without asking (critique U8's fix). It is asked, and the
     *  faithful ask says it was paid. */
    @Test
    public void anUnlessCostAnotherPlayerPaidIsStillAsked() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        card("Mountain", me, ZoneType.Battlefield);
        Card bolt = card("Lightning Bolt", rival, ZoneType.Hand);
        forge.game.spellability.SpellAbility sa = bolt.getFirstSpellAbility();
        sa.setActivatingPlayer(rival);
        LineFindingProbeTest.Recorder model = new LineFindingProbeTest.Recorder("CHOICE: 2");
        LlmSpikeGui.PlayerControllerLLM ctrl = LineFindingProbeTest.seat(g, model, model);
        int asked = model.prompts.size();
        Assert.assertFalse(ctrl.payCostToPreventEffect(new Cost("1", false), sa, true, null), "declined, as answered");
        Assert.assertEquals(model.prompts.size(), asked + 1, "the seat was asked");
        String p = model.prompts.get(model.prompts.size() - 1);
        Assert.assertTrue(p.contains("Another player has already paid it."), p);
    }
}
