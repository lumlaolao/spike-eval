package forge.spike;

import static forge.spike.LineFindingProbeTest.bareGame;
import static forge.spike.LineFindingProbeTest.card;

import java.util.Arrays;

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

/** The legacy profiles keep their bytes (docs/STANDARDS.md section 4): the critique batches reworded these asks for the
 *  faithful profile only. Each old string is origin/feat/jev-search-cascade's, under v1-compat; the faithful wording
 *  beside it is the batch's. */
public class LegacyBytesTest {

    @BeforeClass
    public void init() { new LineFindingProbeTest().initializeModel(); }

    @AfterMethod(alwaysRun = true)
    public void reset() { LlmSpikeGui.PlayerControllerLLM.TEST_PROFILE_OVERRIDE = null; }

    private static LlmSpikeGui.PlayerControllerLLM seat(Game g, LineFindingProbeTest.Recorder model, boolean faithful) {
        LlmSpikeGui.PlayerControllerLLM.TEST_PROFILE_OVERRIDE = faithful
                ? LlmSpikeGui.ContextProfile.V4_FAITHFUL : LlmSpikeGui.ContextProfile.V1_COMPAT;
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
    public void theAttackersQuestionKeepsItsLegacyBytes() {
        Assert.assertEquals(LlmSpikeGui.PlayerControllerLLM.buildAttackersQuestion("Bob", 18, 0, false, "", false),
                "COMBAT: declare attackers against Bob (life 18). Choose which creatures attack; you may attack "
                        + "with none. LETHAL: they are at 18 life and 0/10 poison, so 18 damage or 10 poison wins.");
        Assert.assertEquals(LlmSpikeGui.PlayerControllerLLM.buildAttackersQuestion("Bob", 20, 3, true, "", false),
                "COMBAT: declare attackers against Bob (life 20). Choose which creatures attack; you may attack "
                        + "with none. LETHAL: they are at 20 life and 3/10 poison, so 20 damage or 7 poison wins"
                        + " (infect attackers deal poison, not life loss).");
        Assert.assertEquals(LlmSpikeGui.PlayerControllerLLM.buildAttackersQuestion("Bob", 18, 0, false, "", true),
                "COMBAT: declare attackers against Bob (life 18). Choose which creatures attack; you may attack "
                        + "with none. To win by damage: 18 (or 10 poison).");
    }

    @Test
    public void theMultiplayerAttackersQuestionKeepsItsLegacyBytes() {
        Game g = bareGame(PhaseType.COMBAT_DECLARE_ATTACKERS, 3);
        Player me = g.getPlayers().get(0);
        card("Grizzly Bears", me, ZoneType.Battlefield);
        card("Llanowar Elves", me, ZoneType.Battlefield);
        for (boolean faithful : new boolean[] {false, true}) {
            LineFindingProbeTest.Recorder model = new LineFindingProbeTest.Recorder("PICKS: NONE");
            seat(g, model, faithful).declareAttackers(me, new forge.game.combat.Combat(me));
            String d = decision(model);
            String legacy = " next. LETHAL: an opponent at 0 life or 10 poison loses.";
            Assert.assertEquals(d.contains(legacy), !faithful, d);
            Assert.assertEquals(d.contains(" next. An opponent at 0 life or 10 poison loses."), faithful, d);
        }
    }

    @Test
    public void theRerollAskKeepsItsLegacyBytes() {
        Game g = bareGame(PhaseType.MAIN1);
        LineFindingProbeTest.Recorder model = new LineFindingProbeTest.Recorder("PICKS: NONE");
        seat(g, model, false).chooseDiceToReroll(Arrays.asList(3, 5));
        Assert.assertEquals(decision(model), "DECISION: DICE: choose the dice to reroll (you pay the reroll cost); "
                + "PICKS: NONE keeps them.\nChoose between 0 and 2 of these (by number):\n  1) 3\n  2) 5\n"
                + "Reason briefly, then end with EXACTLY: PICKS: <comma-separated numbers> (or PICKS: NONE to choose zero)");
    }

    @Test
    public void thePreventEffectAskKeepsItsLegacyBytes() {
        for (boolean faithful : new boolean[] {false, true}) {
            Game g = bareGame(PhaseType.MAIN1);
            Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
            card("Mountain", me, ZoneType.Battlefield);
            Card bolt = card("Lightning Bolt", rival, ZoneType.Hand);
            forge.game.spellability.SpellAbility sa = bolt.getFirstSpellAbility();
            sa.setActivatingPlayer(rival);
            LineFindingProbeTest.Recorder model = new LineFindingProbeTest.Recorder("CHOICE: 2");
            seat(g, model, faithful).payCostToPreventEffect(new Cost("1", false), sa, false, null);
            String d = decision(model);
            Assert.assertEquals(d.contains(" from affecting you? Say 1 to pay or 2 to decline.\nOptions:"), !faithful, d);
        }
    }

    @Test
    public void aBinaryAskWithNoQuestionKeepsItsLegacyBytes() {
        Game g = bareGame(PhaseType.MAIN1);
        LineFindingProbeTest.Recorder model = new LineFindingProbeTest.Recorder("CHOICE: 1");
        seat(g, model, false).chooseBinary(null, null, BinaryChoiceType.HeadsOrTails, (Boolean) null);
        Assert.assertTrue(decision(model).startsWith("DECISION: null\nOptions:\n  1) Heads\n  2) Tails\n"), decision(model));
        LineFindingProbeTest.Recorder faithful = new LineFindingProbeTest.Recorder("CHOICE: 1");
        seat(g, faithful, true).chooseBinary(null, null, BinaryChoiceType.HeadsOrTails, (Boolean) null);
        Assert.assertTrue(decision(faithful).startsWith("DECISION: Choose: Heads or Tails"), decision(faithful));
    }

    @Test
    public void theManaPoolAskKeepsItsLegacyBytes() throws Exception {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card src = card("Mountain", me, ZoneType.Battlefield);
        java.util.List<forge.game.mana.Mana> pool = Arrays.asList(
                new forge.game.mana.Mana(forge.card.MagicColor.RED, src, null, me),
                new forge.game.mana.Mana(forge.card.MagicColor.RED, src, null, me),
                new forge.game.mana.Mana(forge.card.MagicColor.GREEN, src, null, me));
        LineFindingProbeTest.Recorder model = new LineFindingProbeTest.Recorder("CHOICE: 1");
        LlmSpikeGui.PlayerControllerLLM ctrl = seat(g, model, false);
        java.lang.reflect.Field real = LlmSpikeGui.PlayerControllerLLM.class.getDeclaredField("payingForReal");
        real.setAccessible(true);
        real.setBoolean(ctrl, true);
        ctrl.chooseManaFromPool(pool);
        Assert.assertTrue(decision(model).startsWith("DECISION: MANA POOL: choose which floating mana pays.\nOptions:\n"
                + "  1) R (from Mountain) #1\n  2) R (from Mountain) #2\n  3) G (from Mountain)\n"), decision(model));
    }
}
