package forge.spike;

import static forge.spike.LineFindingProbeTest.bareGame;
import static forge.spike.LineFindingProbeTest.card;

import org.testng.Assert;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import forge.game.Game;
import forge.game.card.Card;
import forge.game.cost.Cost;
import forge.game.phase.PhaseType;
import forge.game.player.Player;
import forge.game.zone.ZoneType;
import forge.game.player.PlayerController.BinaryChoiceType;

/** The faithful profile's wording of asks the critique batches reworded: a fact, never a label or an instruction to
 *  answer in text. The legacy profiles are frozen (docs/STANDARDS.md section 4) and not pinned here. */
public class FaithfulAskWordingTest {

    @BeforeClass
    public void init() { new LineFindingProbeTest().initializeModel(); }

    @AfterMethod(alwaysRun = true)
    public void reset() { LlmSpikeGui.PlayerControllerLLM.TEST_PROFILE_OVERRIDE = null; }

    private static LlmSpikeGui.PlayerControllerLLM seat(Game g, LineFindingProbeTest.Recorder model) {
        LlmSpikeGui.PlayerControllerLLM.TEST_PROFILE_OVERRIDE = LlmSpikeGui.ContextProfile.V4_FAITHFUL;
        return LineFindingProbeTest.seat(g, model, model);
    }

    /** The last prompt's decision: from "DECISION:" through the line that asks for the answer. */
    private static String decision(LineFindingProbeTest.Recorder model) {
        String p = model.prompts.get(model.prompts.size() - 1);
        String d = p.substring(p.lastIndexOf("DECISION:"));
        int end = d.indexOf('\n', d.indexOf("end with EXACTLY"));
        return end < 0 ? d : d.substring(0, end);
    }

    @Test
    public void theAttackersQuestionStatesTheWinWithNoLabel() {
        Assert.assertEquals(LlmSpikeGui.PlayerControllerLLM.buildAttackersQuestion("Bob", 18, 0, false, "", true),
                "COMBAT: declare attackers against Bob (life 18). Choose which creatures attack; you may attack "
                        + "with none. To win by damage: 18 (or 10 poison).");
    }

    @Test
    public void theMultiplayerAttackersQuestionStatesTheLossWithNoLabel() {
        Game g = bareGame(PhaseType.COMBAT_DECLARE_ATTACKERS, 3);
        Player me = g.getPlayers().get(0);
        card("Grizzly Bears", me, ZoneType.Battlefield);
        card("Llanowar Elves", me, ZoneType.Battlefield);
        LineFindingProbeTest.Recorder model = new LineFindingProbeTest.Recorder("PICKS: NONE");
        seat(g, model).declareAttackers(me, new forge.game.combat.Combat(me));
        String d = decision(model);
        Assert.assertFalse(d.contains("LETHAL"), d);
        Assert.assertTrue(d.contains(" next. An opponent at 0 life or 10 poison loses."), d);
    }

    @Test
    public void thePreventEffectAskDoesNotSayHowToAnswerInText() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        card("Mountain", me, ZoneType.Battlefield);
        Card bolt = card("Lightning Bolt", rival, ZoneType.Hand);
        forge.game.spellability.SpellAbility sa = bolt.getFirstSpellAbility();
        sa.setActivatingPlayer(rival);
        LineFindingProbeTest.Recorder model = new LineFindingProbeTest.Recorder("CHOICE: 2");
        seat(g, model).payCostToPreventEffect(new Cost("1", false), sa, false, null);
        String d = decision(model);
        Assert.assertFalse(d.contains("Say 1 to pay or 2 to decline"), d);
    }

    @Test
    public void aBinaryAskWithNoQuestionNamesItsChoices() {
        Game g = bareGame(PhaseType.MAIN1);
        LineFindingProbeTest.Recorder model = new LineFindingProbeTest.Recorder("CHOICE: 1");
        seat(g, model).chooseBinary(null, null, BinaryChoiceType.HeadsOrTails, (Boolean) null);
        Assert.assertTrue(decision(model).startsWith("DECISION: Choose: Heads or Tails"), decision(model));
    }
}
