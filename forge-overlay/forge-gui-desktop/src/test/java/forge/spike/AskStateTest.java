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
}
