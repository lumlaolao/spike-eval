package forge.spike;

import org.testng.Assert;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import forge.game.Game;
import forge.game.GameActionUtil;
import forge.game.card.Card;
import forge.game.phase.PhaseType;
import forge.game.player.Player;
import forge.game.spellability.OptionalCost;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;

import static forge.spike.LineFindingProbeTest.bareGame;
import static forge.spike.LineFindingProbeTest.card;

/**
 * Facts a player at the table knows that the seat's state left out (audit 8, 2026-12-20): how a spell on the
 * stack was cast, a card's other face, the adjusted cost of a play, the ring-bearer, a token's text, the turn
 * order, queued extra turns and draws, and an opponent's hidden moves. Each test was red for the audit's reason.
 */
public class SeatReadsTest {

    @BeforeClass
    public void init() { new LineFindingProbeTest().initializeModel(); }

    static String render(Game g) {
        return SeatObservationTest.render(SeatObservationTest.observerFor(g, 0), "");
    }

    static String line(String r, String label) {
        int at = r.indexOf(label);
        Assert.assertTrue(at >= 0, "no " + label + " in:\n" + r);
        int end = r.indexOf('\n', at);
        return r.substring(at, end < 0 ? r.length() : end);
    }

    static String stackLine(Game g) { return line(render(g), SeatObservation.STACK_LINE); }

    /** Puts {@code sa} of {@code c} on the stack as {@code who}'s spell, the way the engine casts it. */
    static void cast(Game g, Card c, SpellAbility sa, Player who) {
        sa.setActivatingPlayer(who);
        sa.setHostCard(g.getAction().moveToStack(c, sa));
        g.getStack().add(sa);
    }

    /** Into the Roil reads "if this spell was kicked, draw a card" kicked or not; the stack now says which. */
    @Test
    public void aKickedSpellOnTheStackSaysSo() {
        String[] lines = new String[2];
        for (int kicked = 0; kicked < 2; kicked++) {
            Game g = bareGame(PhaseType.MAIN1);
            Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
            Card bear = card("Grizzly Bears", me, ZoneType.Battlefield);
            Card roil = card("Into the Roil", rival, ZoneType.Hand);
            SpellAbility sa = roil.getFirstSpellAbility();
            if (kicked == 1) sa.addOptionalCost(OptionalCost.Kicker1);
            sa.getTargets().add(bear);
            cast(g, roil, sa, rival);
            lines[kicked] = stackLine(g);
        }
        Assert.assertFalse(lines[0].contains("kicked]"), lines[0]);
        Assert.assertTrue(lines[1].contains("#1 spell Into the Roil @2 (Rival) [kicked]: "), lines[1]);
    }

    /** A flashback spell is cast from the graveyard and exiled as it leaves the stack. */
    @Test
    public void aFlashbackSpellOnTheStackSaysWhereFromAndWhereTo() {
        Game g = bareGame(PhaseType.MAIN1);
        Player rival = g.getPlayers().get(1);
        g.getPhaseHandler().devModeSet(PhaseType.MAIN1, rival);
        Card looting = card("Faithless Looting", rival, ZoneType.Graveyard);
        SpellAbility fb = null;
        for (SpellAbility a : GameActionUtil.getAlternativeCosts(looting.getFirstSpellAbility(), rival, false))
            if (a.isFlashback()) fb = a;
        Assert.assertNotNull(fb, "no flashback ability");
        cast(g, looting, fb, rival);
        String l = stackLine(g);
        Assert.assertTrue(l.contains("[cast from graveyard: flashback; exiled as it leaves the stack]"), l);
    }
}
