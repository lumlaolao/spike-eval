package forge.spike;

import forge.game.Game;
import forge.game.card.Card;
import forge.game.phase.PhaseType;
import forge.game.player.Player;
import forge.game.zone.ZoneType;

import org.testng.Assert;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import static forge.spike.LineFindingProbeTest.Recorder;
import static forge.spike.LineFindingProbeTest.bareGame;
import static forge.spike.LineFindingProbeTest.card;
import static forge.spike.LineFindingProbeTest.seat;

/**
 * What a decision is asked WITH, under the faithful profile: each test is a case where the prompt
 * left out what the decision turned on (runs/loop g01-g07), checked against the live controller.
 */
public class PromptFidelityTest {
    @BeforeClass
    public void init() { new LineFindingProbeTest().initializeModel(); }

    /** Every prompt any scenario in this class asks, checked against the ask contract after it. */
    private final java.util.List<String> asked = java.util.Collections.synchronizedList(new java.util.ArrayList<>());

    @BeforeMethod
    public void faithful() {
        PlayerControllerLLM.TEST_PROFILE_OVERRIDE = ContextProfile.V4_FAITHFUL;
        asked.clear();
        PlayerControllerLLM.TEST_ASK_TAP = asked::add;
    }

    @AfterMethod(alwaysRun = true)
    public void legacy() {
        PlayerControllerLLM.TEST_PROFILE_OVERRIDE = null;
        PlayerControllerLLM.TEST_ASK_TAP = null;
    }

    /** docs/STANDARDS.md section 8, per decision type: every ask any scenario here makes (play, X,
     *  modes, targets, costs, numbers, votes, attack targets, triggers, mana, blocks...) keeps the ask
     *  contract (AskContract). A scenario that adds an ask adds it here. */
    @AfterMethod(alwaysRun = true)
    public void everyAskKeepsTheContract(org.testng.ITestResult result) {
        if (result.isSuccess()) AskContract.check(result.getName(), asked);
    }

    static String decisions(Recorder r) {
        StringBuilder b = new StringBuilder();
        for (String p : r.prompts) {
            int i = p.lastIndexOf("DECISION:");
            b.append(i < 0 ? "(no DECISION)" : p.substring(i, Math.min(p.length(), i + 300))).append("\n---\n");
        }
        return b.toString();
    }

    static String promptWith(Recorder r, String needle) {
        for (String p : r.prompts) if (p.contains(needle)) return p;
        Assert.fail("no prompt contains " + needle + ": " + r.prompts);
        return null;
    }

    /** runs/loop/g07: eight creatures, six the seat's, none marked, and it untapped the opponent's. */
    @Test
    public void targetOptionsSayWhoseObjectEachIs() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        card("Mountain", me, ZoneType.Battlefield);
        card("Lightning Bolt", me, ZoneType.Hand);
        card("Grizzly Bears", me, ZoneType.Battlefield);
        card("Savannah Lions", rival, ZoneType.Battlefield);
        Recorder smart = new Recorder("CHOICE: 1"), fast = new Recorder("CHOICE: 1");
        seat(g, smart, fast).chooseSpellAbilityToPlay();
        Recorder asked = smart.asked("DECISION: Choose the TARGET") ? smart : fast;
        String p = promptWith(asked, "DECISION: Choose the TARGET");
        Assert.assertTrue(p.matches("(?s).*Grizzly Bears[^\\n]*\\[Battlefield, yours\\].*"), p);
        Assert.assertTrue(p.matches("(?s).*Savannah Lions[^\\n]*\\[Battlefield, opponent's\\].*"), p);
        Assert.assertTrue(p.contains("you (Seat)") && p.contains("opponent (Rival)"), p);
    }

    /** The fast tier was told "NO reasoning" by its system prompt and "Reason briefly" by every decision. */
    @Test
    public void theFastTierIsNotToldNotToReason() {
        Assert.assertFalse(PlayerControllerLLM.framing("Seat", "", true, false).contains("NO reasoning"));
    }

    /** Sneak Attack's INSPECT text was cut at 90 characters, before "sacrifice the creature". */
    /** The repeat-pass key counted zone sizes only (2026-10-16 review): an untap, a counter or a pump
     *  between two windows with the same menu passed the second window for the seat. */
    @Test
    public void theRepeatPassKeySeesTappedStateCountersAndPower() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card bear = card("Grizzly Bears", me, ZoneType.Battlefield);
        String before = PlayerControllerLLM.boardDigest(g);
        bear.setTapped(true);
        String tapped = PlayerControllerLLM.boardDigest(g);
        Assert.assertNotEquals(tapped, before, "tapping a permanent is a new spot");
        bear.addCounterInternal(forge.game.card.CounterEnumType.P1P1, 1, me, false, null, null);
        Assert.assertNotEquals(PlayerControllerLLM.boardDigest(g), tapped, "a counter is a new spot");
    }

    @Test
    public void inspectReturnsTheWholeRulesText() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        card("Sneak Attack", me, ZoneType.Hand);
        PlayerControllerLLM ctrl = seat(g, new Recorder("CHOICE: 1"), new Recorder("CHOICE: 1"));
        String r = ctrl.observer().inspect("Sneak Attack");
        Assert.assertTrue(r.contains("Sacrifice the creature at the beginning of the next end step"), r);
    }

    /** runs/compare two-tier seed 82: INSPECT "Cavern of Souls @11" (an option copied as read) was
     *  told no such card exists; the handle names the object. */
    @Test
    public void inspectOfANameWithItsHandleFindsTheObject() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card cavern = card("Cavern of Souls", me, ZoneType.Battlefield);
        PlayerControllerLLM ctrl = seat(g, new Recorder("CHOICE: 1"), new Recorder("CHOICE: 1"));
        String ref = ctrl.observer().shortRef(cavern);
        String r = ctrl.observer().inspect(ref);
        Assert.assertTrue(r.contains("(current)") && r.contains("Cavern of Souls"), ref + " -> " + r);
    }

    /** "Choose a number [Galvanic Discharge]" did not say what the number does. */
    @Test
    public void aNumberIsAskedWithTheSourcesRulesText() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card gd = card("Galvanic Discharge", me, ZoneType.Hand);
        Recorder smart = new Recorder("CHOICE: 2"), fast = new Recorder("CHOICE: 2");
        PlayerControllerLLM ctrl = seat(g, smart, fast);
        int v = ctrl.chooseNumber(gd.getFirstSpellAbility(), "amount of energy to pay", 0, 3);
        Assert.assertEquals(v, 1);
        String p = promptWith(fast, "amount of energy to pay");
        Assert.assertTrue(p.contains("[Galvanic Discharge: Choose target creature or planeswalker."), p);
    }

    /** runs/loop/g07: the reason for a play did not reach the ask for its target. */
    @Test
    public void theTargetAskCarriesTheReasonForThePlay() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        card("Mountain", me, ZoneType.Battlefield);
        card("Lightning Bolt", me, ZoneType.Hand);
        card("Savannah Lions", rival, ZoneType.Battlefield);
        Recorder smart = new Recorder("Bolt the Lions before they attack.\nCHOICE: 1"), fast = new Recorder("CHOICE: 1");
        seat(g, smart, fast).chooseSpellAbilityToPlay();
        Recorder asked = smart.asked("DECISION: Choose the TARGET") ? smart : fast;
        String p = promptWith(asked, "DECISION: Choose the TARGET");
        Assert.assertTrue(p.contains("THE PLAY YOU CHOSE MOST RECENTLY (T"), p);
        Assert.assertTrue(p.contains("Bolt the Lions before they attack."), p);
        Assert.assertTrue(p.indexOf("THE PLAY YOU CHOSE") < p.indexOf("DECISION: Choose the TARGET"), "shown before the decision");
        Assert.assertFalse(promptWith(asked, "DECISION: You have priority").contains("THE PLAY YOU CHOSE"),
                "the play menu is where a new play is chosen, so it does not carry the old one");
    }

    /** runs/loop/g06 and g07: at the target step the model no longer wanted the play and had no way
     *  back ("there's no 'don't activate' option"). Cancelling re-asks the menu, which says so. */
    @Test
    public void cancellingAtTheTargetStepAsksTheMenuAgain() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        card("Mountain", me, ZoneType.Battlefield);
        card("Lightning Bolt", me, ZoneType.Hand);
        card("Savannah Lions", rival, ZoneType.Battlefield);
        Recorder model = new Recorder("CHOICE: 1") {
            @Override public String ask(String prompt) {
                prompts.add(prompt);
                if (prompt.contains("DECISION: Choose the TARGET")) {
                    java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?m)^\\s*(\\d+)\\) CANCEL:").matcher(prompt);
                    Assert.assertTrue(m.find(), "the target ask offers cancel: " + prompt);
                    return "I no longer want this.\nCHOICE: " + m.group(1);
                }
                return prompt.contains("NOTE: you chose") ? choiceOf(prompt, "PASS") : choiceOf(prompt, "CAST Lightning Bolt"); // then PASS
            }
        };
        PlayerControllerLLM ctrl = seat(g, model, model);
        Assert.assertNull(ctrl.chooseSpellAbilityToPlay(), "after cancelling, the model passed");
        Assert.assertTrue(model.asked("NOTE: you chose CAST Lightning Bolt"), decisions(model));
        Assert.assertTrue(me.getCardsIn(ZoneType.Hand).size() == 1, "nothing was cast");
    }

    /** A model answering a cost ask with cancel: nothing is paid, the play is not made, and the menu
     *  is asked again with a note saying so. */
    private static void cancelsAtTheCost(Game g, String costAsk, String play) {
        Recorder model = new Recorder("CHOICE: 1") {
            @Override public String ask(String prompt) {
                prompts.add(prompt);
                if (prompt.contains(costAsk)) {
                    java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?m)^\\s*(\\d+)\\) CANCEL this play").matcher(prompt);
                    Assert.assertTrue(m.find(), "the cost ask offers cancel: " + prompt);
                    return "Not worth it after all.\nPICKS: " + m.group(1);
                }
                if (prompt.contains("DECISION: You have priority"))
                    return prompt.contains("NOTE: you chose") ? "CHOICE: " + passIndex(prompt) : "CHOICE: " + optionIndex(prompt, play);
                return "CHOICE: 1";
            }
        };
        PlayerControllerLLM ctrl = seat(g, model, model);
        java.util.List<forge.game.spellability.SpellAbility> r = ctrl.chooseSpellAbilityToPlay();
        Assert.assertNotNull(r, decisions(model));
        ctrl.playChosenSpellAbility(r.get(0));
        Assert.assertEquals(ctrl.playsNotMade(), 0, "a cancel is the seat's own choice, not a play that failed");
        Assert.assertTrue(model.asked(costAsk), decisions(model));
        Assert.assertTrue(g.getStack().isEmpty(), "nothing was put on the stack");
        Assert.assertNull(ctrl.chooseSpellAbilityToPlay(), "after cancelling, the model passed");
        Assert.assertTrue(model.asked("NOTE: you chose " + play), decisions(model));
        Assert.assertTrue(promptWith(model, "NOTE: you chose " + play).contains("when asked to pay its cost"), decisions(model));
    }

    private static int optionIndex(String prompt, String label) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?m)^\\s*(\\d+)\\) " + java.util.regex.Pattern.quote(label)).matcher(prompt);
        Assert.assertTrue(m.find(), "the menu offers " + label + ": " + prompt);
        return Integer.parseInt(m.group(1));
    }

    private static int passIndex(String prompt) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?m)^\\s*(\\d+)\\) PASS").matcher(prompt);
        Assert.assertTrue(m.find(), "the menu offers PASS: " + prompt);
        return Integer.parseInt(m.group(1));
    }

    /** CostPayment decides every cost part before paying any, so the sacrifice a cost takes is asked
     *  while the play can still be cancelled, as its target is. */
    @Test
    public void cancellingAtTheSacrificeCostAsksTheMenuAgain() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card bombardment = card("Goblin Bombardment", me, ZoneType.Battlefield);
        Card lions = card("Savannah Lions", me, ZoneType.Battlefield);
        Card bears = card("Grizzly Bears", me, ZoneType.Battlefield);
        card("Savannah Lions", rival, ZoneType.Battlefield);
        cancelsAtTheCost(g, "you must SACRIFICE", "ACTIVATE Goblin Bombardment");
        Assert.assertTrue(lions.isInPlay() && bears.isInPlay() && bombardment.isInPlay(), "nothing was sacrificed");
    }

    /** The same for a discard cost, asked through LlmCostDecision's card-choosing route. */
    @Test
    public void cancellingAtTheDiscardCostAsksTheMenuAgain() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        card("Forest", me, ZoneType.Battlefield);
        card("Survival of the Fittest", me, ZoneType.Battlefield);
        card("Llanowar Elves", me, ZoneType.Hand);
        card("Grizzly Bears", me, ZoneType.Hand);
        card("Elvish Mystic", me, ZoneType.Library);
        cancelsAtTheCost(g, "you must DISCARD", "ACTIVATE Survival of the Fittest");
        Assert.assertEquals(me.getCardsIn(ZoneType.Hand).size(), 2, "nothing was discarded");
        Assert.assertTrue(me.getCardsIn(ZoneType.Battlefield).anyMatch(c -> c.getName().equals("Forest") && !c.isTapped()),
                "the Forest was not tapped");
    }

    /** Forge's payment paid a Phyrexian symbol with mana whenever it could; how it is paid is the
     *  seat's, and only splits it can pay are offered. */
    private static Player castsProbePaying(String answer) {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        card("Island", me, ZoneType.Battlefield);
        card("Gitaxian Probe", me, ZoneType.Hand);
        Recorder model = new Recorder("CHOICE: 1") {
            @Override public String ask(String prompt) {
                prompts.add(prompt);
                if (prompt.contains("Each Phyrexian symbol")) {
                    Assert.assertTrue(prompt.contains("with mana (no life)") && prompt.contains("with 2 life"), prompt);
                    return "CHOICE: " + optionIndex(prompt, answer);
                }
                return "CHOICE: 1";
            }
        };
        PlayerControllerLLM ctrl = seat(g, model, model);
        java.util.List<forge.game.spellability.SpellAbility> r = ctrl.chooseSpellAbilityToPlay();
        Assert.assertNotNull(r, decisions(model));
        GoldenChecksTest.playMade(ctrl, r.get(0), "Gitaxian Probe");
        Assert.assertTrue(model.asked("Each Phyrexian symbol"), decisions(model));
        Assert.assertFalse(g.getStack().isEmpty(), "Gitaxian Probe was cast");
        return me;
    }

    @Test
    public void phyrexianManaPaidWithLifeIsTheSeatsChoice() {
        Player me = castsProbePaying("pay 1 Phyrexian symbol with 2 life");
        Assert.assertEquals(me.getLife(), 18);
        Assert.assertTrue(me.getCardsIn(ZoneType.Battlefield).anyMatch(c -> c.getName().equals("Island") && !c.isTapped()), "the Island stayed untapped");
    }

    @Test
    public void phyrexianManaPaidWithManaIsTheSeatsChoice() {
        Player me = castsProbePaying("pay every Phyrexian symbol with mana");
        Assert.assertEquals(me.getLife(), 20);
        Assert.assertTrue(me.getCardsIn(ZoneType.Battlefield).anyMatch(c -> c.getName().equals("Island") && c.isTapped()), "the Island paid");
    }

    @Test
    public void withPhyrexianDropsTheSymbolsPaidWithLife() {
        forge.card.mana.ManaCost c = new forge.card.mana.ManaCost("1 B/P B/P");
        Assert.assertEquals(PlayerControllerLLM.withPhyrexian(c, 1, false).getShortString(), new forge.card.mana.ManaCost("1 B/P").getShortString());
        Assert.assertEquals(PlayerControllerLLM.withPhyrexian(c, 0, true).getShortString(), new forge.card.mana.ManaCost("1 B B").getShortString());
        Assert.assertTrue(PlayerControllerLLM.withPhyrexian(new forge.card.mana.ManaCost("U/P"), 1, false).isZero());
    }

    /** NO_COACHING is an assistance condition: the system prompt loses the harness's advice
     *  (PRINCIPLES) and the static reference, and keeps the protocol and the answer format. */
    @Test
    public void withoutCoachingTheSystemPromptHasNoPrinciplesOrReference() {
        String coached = PlayerControllerLLM.framing("Seat", null, false, true, true);
        String bare = PlayerControllerLLM.framing("Seat", null, false, true, false);
        // Faithful (harness-epoch-8): no advice in either; NO_COACHING also drops the terms reference, and the faithful
        // profiles never send it (harness-epoch-106, critique batch 3: a Legacy glossary in every format). Both keep how
        // the interface works and how to read the state, which are information, not coaching.
        Assert.assertEquals(coached.contains("<reference>"),
                !PlayerControllerLLM.profile().faithfulObservation, coached);
        Assert.assertFalse(bare.contains("<reference>"), bare);
        for (String p : new String[] {coached, bare}) {
            Assert.assertFalse(p.contains("PRINCIPLES") || p.contains("WORKED EXAMPLES"), p);
            Assert.assertTrue(p.contains("<how_this_works>") && p.contains(SeatObservation.GUIDE), p);
        }
    }

    /** BLOCKS pairs were split on every comma, so a legendary name ("Ragavan, Nimble Pilferer")
     *  broke its pair and the block was dropped without a trace. */
    @Test
    public void aBlockNamingACardWithACommaIsUsed() {
        Game g = bareGame(PhaseType.COMBAT_DECLARE_BLOCKERS);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card thalia = card("Thalia, Guardian of Thraben", me, ZoneType.Battlefield);
        Card bears = card("Grizzly Bears", me, ZoneType.Battlefield);
        Card ragavan = card("Ragavan, Nimble Pilferer", rival, ZoneType.Battlefield);
        Card lions = card("Savannah Lions", rival, ZoneType.Battlefield);
        Recorder model = new Recorder("BLOCKS: Thalia, Guardian of Thraben->Ragavan, Nimble Pilferer, Grizzly Bears->Savannah Lions");
        PlayerControllerLLM ctrl = seat(g, model, model);
        forge.game.combat.Combat combat = new forge.game.combat.Combat(rival);
        combat.addAttacker(ragavan, me);
        combat.addAttacker(lions, me);
        ctrl.declareBlockers(me, combat);
        Assert.assertTrue(combat.getBlockers(ragavan).contains(thalia), "Thalia blocks Ragavan: " + combat.getBlockers(ragavan));
        Assert.assertTrue(combat.getBlockers(lions).contains(bears), "Bears block Lions: " + combat.getBlockers(lions));
    }

    /** A reply with no BLOCKS line was read as "no blocks"; it is asked once more, whole. */
    @Test
    public void aBlockReplyWithNoBlocksLineIsAskedAgain() {
        Game g = bareGame(PhaseType.COMBAT_DECLARE_BLOCKERS);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card bears = card("Grizzly Bears", me, ZoneType.Battlefield);
        Card lions = card("Savannah Lions", rival, ZoneType.Battlefield);
        Recorder model = new Recorder("x") {
            @Override public String ask(String prompt) {
                prompts.add(prompt);
                return prompts.size() == 1 ? "I will block the Lions with the Bears." : "BLOCKS: Grizzly Bears->Savannah Lions";
            }
        };
        PlayerControllerLLM ctrl = seat(g, model, model);
        forge.game.combat.Combat combat = new forge.game.combat.Combat(rival);
        combat.addAttacker(lions, me);
        ctrl.declareBlockers(me, combat);
        Assert.assertEquals(model.prompts.size(), 2);
        Assert.assertTrue(combat.getBlockers(lions).contains(bears));
    }

    /** The engine tells a player what was chosen (a named card, a colour). A human is shown it; the
     *  seat was not, so a Meddling Mage's name reached the model only if the game log said it. */
    @Test
    public void aNoticeOfAChosenValueReachesTheSeatsPrompt() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        card("Mountain", me, ZoneType.Battlefield);
        card("Lightning Bolt", me, ZoneType.Hand);
        Recorder model = new Recorder("CHOICE: 2");
        PlayerControllerLLM ctrl = seat(g, model, model);
        ctrl.notifyOfValue(null, null, "Brainstorm");
        ctrl.chooseSpellAbilityToPlay();
        String p = promptWith(model, "DECISION: You have priority");
        Assert.assertTrue(p.contains("[notice to you]") && p.contains("Brainstorm"), p);
    }

    /** Green Sun's Zenith resolved at X=1..3 in recorded games with no question: the AI cast path
     *  never announces X. The seat now asks it, up to what it can pay, before targets. */
    @Test
    public void xIsTheSeatsChoiceUpToWhatItCanPay() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        for (int i = 0; i < 3; i++) card("Forest", me, ZoneType.Battlefield);
        card("Green Sun's Zenith", me, ZoneType.Hand);
        card("Llanowar Elves", me, ZoneType.Library);
        Recorder model = new Recorder("CHOICE: 1") {
            @Override public String ask(String prompt) {
                prompts.add(prompt);
                return prompt.contains("DECISION: Choose X for") ? "CHOICE: 3" : "CHOICE: 1";
            }
        };
        java.util.List<forge.game.spellability.SpellAbility> r = seat(g, model, model).chooseSpellAbilityToPlay();
        Assert.assertNotNull(r);
        String p = promptWith(model, "DECISION: Choose X for CAST Green Sun's Zenith");
        Assert.assertTrue(p.contains("(you can pay for X up to 2)") && p.contains("3) 2"), p);
        Assert.assertEquals(r.get(0).getXManaCostPaid(), Integer.valueOf(2));
    }

    /** A modal spell's modes are chosen before its targets, so every chosen targeted mode gets one.
     *  Modes used to be chosen at cast, after targeting: "Couldn't add to stack, failed to target". */
    @Test
    public void everyChosenModeOfAModalSpellIsTargeted() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        card("Badlands", me, ZoneType.Battlefield);
        card("Badlands", me, ZoneType.Battlefield);
        card("Mountain", me, ZoneType.Battlefield);
        card("Kolaghan's Command", me, ZoneType.Hand);
        card("Savannah Lions", rival, ZoneType.Battlefield);
        card("Grizzly Bears", rival, ZoneType.Hand);
        Recorder model = new Recorder("CHOICE: 1") {
            @Override public String ask(String prompt) {
                prompts.add(prompt);
                return prompt.contains("PICKS:") && !prompt.contains("DECISION: You have priority") ? "PICKS: 2,4" : "CHOICE: 1";
            }
        };
        java.util.List<forge.game.spellability.SpellAbility> r = seat(g, model, model).chooseSpellAbilityToPlay();
        Assert.assertNotNull(r, decisions(model));
        int targeted = 0;
        for (forge.game.spellability.SpellAbility part = r.get(0); part != null; part = part.getSubAbility()) {
            if (!part.usesTargeting()) continue;
            Assert.assertFalse(part.getTargets().isEmpty(), "mode without a target: " + part + "\n" + decisions(model));
            targeted++;
        }
        Assert.assertEquals(targeted, 2, decisions(model));
    }

    /** Flametongue Kavu enters: its "4 damage to target creature" trigger is targeted by the seat.
     *  The inherited orderAndPlaySimultaneousSa had Forge AI's doTrigger choose every trigger target. */
    @Test
    public void aTriggersTargetIsTheSeatsChoice() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card lions = card("Savannah Lions", rival, ZoneType.Battlefield);
        card("Grizzly Bears", rival, ZoneType.Battlefield);
        Card ftk = card("Flametongue Kavu", me, ZoneType.Hand);
        Recorder model = new Recorder("CHOICE: 1") {
            @Override public String ask(String prompt) {
                prompts.add(prompt);
                java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?m)^\\s*(\\d+)\\) Savannah Lions").matcher(prompt);
                return prompt.contains("DECISION: Choose the TARGET") && m.find() ? "CHOICE: " + m.group(1) : "CHOICE: 1";
            }
        };
        seat(g, model, model);
        g.getAction().moveToPlay(ftk, null, null);
        g.getTriggerHandler().runWaitingTriggers();
        g.getStack().addAllTriggeredAbilitiesToStack();
        Assert.assertTrue(model.asked("DECISION: Choose the TARGET for"), decisions(model));
        Assert.assertFalse(promptWith(model, "DECISION: Choose the TARGET for").matches("(?s).*\\(\\d+\\)\\].*"),
                "an engine card id leaked into the trigger's label (runs/loop/g08: [Zone Changer: ... (37)])");
        forge.game.spellability.SpellAbility top = g.getStack().peekAbility();
        Assert.assertNotNull(top, "the trigger is on the stack");
        Assert.assertTrue(top.getTargets().contains(lions), "the seat's target was used: " + top.getTargets());
    }

    /** Strionic Resonator copies the seat's Flametongue Kavu trigger; the copy "may choose new targets". The copy
     *  of an ABILITY fell to the inherited path, whose chooseNewTargetsForCopy let Forge's AI (doTrigger) pick the
     *  copy's target for the seat (audit 6, item 3). The seat must be asked, and its choice used. */
    @Test
    public void aCopiedAbilitysNewTargetIsTheSeatsChoice() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card lions = card("Savannah Lions", rival, ZoneType.Battlefield);
        Card bears = card("Grizzly Bears", rival, ZoneType.Battlefield);
        Card ftk = card("Flametongue Kavu", me, ZoneType.Hand);
        Card resonator = card("Strionic Resonator", me, ZoneType.Battlefield);
        final int[] asks = {0};
        Recorder model = new Recorder("CHOICE: 1") {
            @Override public String ask(String prompt) {
                prompts.add(prompt);
                if (!prompt.contains("DECISION: Choose the TARGET")) return "CHOICE: 1";
                String want = asks[0]++ == 0 ? "Savannah Lions" : "Grizzly Bears";
                java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?m)^\\s*(\\d+)\\) " + want).matcher(prompt);
                return m.find() ? "CHOICE: " + m.group(1) : "CHOICE: 1";
            }
        };
        PlayerControllerLLM ctrl = seat(g, model, model);
        g.getAction().moveToPlay(ftk, null, null);
        g.getTriggerHandler().runWaitingTriggers();
        g.getStack().addAllTriggeredAbilitiesToStack();
        forge.game.spellability.SpellAbility trig = g.getStack().peekAbility();
        Assert.assertTrue(trig.getTargets().contains(lions), "the trigger targets the Lions: " + trig.getTargets());
        forge.game.spellability.SpellAbility copy = forge.game.card.CardFactory.copySpellAbilityAndPossiblyHost(
                resonator.getSpellAbilities().get(0), trig, me);
        copy.setMayChooseNewTargets(true);
        int before = model.prompts.size();
        ctrl.orderAndPlaySimultaneousSa(new java.util.ArrayList<>(java.util.Collections.singletonList(copy)));
        Assert.assertTrue(model.prompts.size() > before && asks[0] >= 2,
                "the seat was not asked the copy's targets (Forge's AI chose them)\n" + decisions(model));
        forge.game.spellability.SpellAbility top = g.getStack().peekAbility();
        Assert.assertTrue(top.isCopied(), "the copy is on the stack: " + top);
        Assert.assertTrue(top.getTargets().contains(bears), "the seat's new target was used: " + top.getTargets());
    }

    /** Mindslaver from the seat's side: when the seat takes control of the opponent's turn, the engine asks the
     *  seat's lobby player for the controller (createMindSlaveController). LobbyPlayerLLM inherited LobbyPlayerAi's,
     *  so Forge's AI played the turn the seat controlled (audit 6, item 12). The seat's model must be asked, with the
     *  controlled player's view (its hand), and its rows tagged as that player's. */
    @Test
    public void theSeatPlaysATurnItControls() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        card("Island", me, ZoneType.Hand);
        card("Mountain", rival, ZoneType.Hand);
        card("Lightning Bolt", rival, ZoneType.Hand);
        Recorder model = new Recorder("CHOICE: 1");
        PlayerControllerLLM ctrl = new PlayerControllerLLM(g, me, new LobbyPlayerLLM("Seat", "", null, null),
                "Seat", "", model, model, "llm");
        me.dangerouslySetController(ctrl);
        g.getPhaseHandler().devModeSet(PhaseType.MAIN1, rival);
        rival.addController(g.getNextTimestamp(), me);
        Assert.assertTrue(rival.isControlled(), "the engine did not record the control");
        Assert.assertTrue(rival.getController() instanceof PlayerControllerLLM,
                "the controlled player's decisions go to Forge's AI: " + rival.getController().getClass().getSimpleName());
        int before = model.prompts.size();
        rival.getController().chooseSpellAbilityToPlay();
        Assert.assertTrue(model.prompts.size() > before, "the seat's model was not asked the controlled turn's play");
        String p = model.prompts.get(model.prompts.size() - 1);
        Assert.assertTrue(p.contains("Lightning Bolt"), "the controlled player's hand is not in the ask:\n" + p);
        Assert.assertTrue(p.contains("controlling Rival"), "the ask does not say whose turn the seat plays:\n" + p);
    }

    /** Re-review of 8a7c106a (MEDIUM): the engine stacks a player's controllers (Player.controlledBy, the newest
     *  wins). A second control during the controlled turn (Opposition Agent) detached the first observer for good,
     *  so it read a stale state once the inner control ended. It follows while it is in any controller entry. */
    @Test
    public void aControlledTurnsObserverStaysCurrentUnderANestedControl() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        for (int i = 0; i < 4; i++) card("Island", rival, ZoneType.Library);
        Recorder model = new Recorder("CHOICE: 1");
        PlayerControllerLLM ctrl = new PlayerControllerLLM(g, me, new LobbyPlayerLLM("Seat", "", null, null),
                "Seat", "", model, model, "llm");
        me.dangerouslySetController(ctrl);
        g.getPhaseHandler().devModeSet(PhaseType.MAIN1, rival);
        long t1 = g.getNextTimestamp();
        rival.addController(t1, me);
        SeatObservation first = ((PlayerControllerLLM) rival.getController()).observer();
        Assert.assertNotNull(first, "no observer on the controlled turn");
        long t2 = g.getNextTimestamp();
        rival.addController(t2, me);                  // a nested control: the newest entry is in charge
        int n = first.eventsHandled();
        rival.drawCard();
        Assert.assertTrue(first.eventsHandled() > n,
                "the first observer stopped following the game under a nested control");
        rival.removeController(t2);                   // the inner control ends: the first is in charge again
        n = first.eventsHandled();
        rival.drawCard();
        Assert.assertTrue(first.eventsHandled() > n,
                "the first observer reads a stale state after the nested control ended");
        rival.removeController(t1);
        rival.drawCard();
        n = first.eventsHandled();
        rival.drawCard();
        Assert.assertEquals(first.eventsHandled(), n, "the observer still follows the game after its control");
    }

    /** Re-review of 8a7c106a (LOW): a window row and a tool row of a controlled turn carried the controlling seat
     *  with no `controlled` field, so they read as the seat acting on the opponent's turn. */
    @Test
    public void everyRowOfAControlledTurnSaysWhomItControlled() {
        Game g = bareGame(PhaseType.MAIN1);
        Recorder model = new Recorder("CHOICE: 1");
        java.io.StringWriter rows = new java.io.StringWriter();
        EvalLog.closeForTest();
        try {
            EvalLog.initToWriter(rows, "controlled.jsonl");
            PlayerControllerLLM[] c = controlRivalsTurn(g, model);
            c[1].chooseSpellAbilityToPlay();          // nothing usable: a window row
            c[1].contextAudit().accept("hand", "controlled-tool");
            c[0].chooseSpellAbilityToPlay();          // the seat's own window on Rival's turn
            c[0].contextAudit().accept("hand", "own-tool");
        } finally {
            EvalLog.closeForTest();
        }
        int windows = 0;
        for (String l : rows.toString().split("\n")) {
            boolean mine = l.contains("own-tool") || l.contains("\"t\":\"window\"") && l.contains("\"active\":false");
            boolean theirs = l.contains("controlled-tool") || l.contains("\"t\":\"window\"") && l.contains("\"active\":true");
            if (l.contains("\"t\":\"window\"")) windows++;
            if (theirs) Assert.assertTrue(l.contains("\"controlled\":\"Rival\""), "no controlled field: " + l);
            if (mine) Assert.assertFalse(l.contains("\"controlled\""), "an ordinary row says controlled: " + l);
        }
        Assert.assertEquals(windows, 2, "expected two window rows:\n" + rows);
        Assert.assertTrue(rows.toString().contains("controlled-tool") && rows.toString().contains("own-tool"), rows.toString());
    }

    /** A controlled turn: the seat's controller and the temporary one the engine made for Rival (Mindslaver). */
    private static PlayerControllerLLM[] controlRivalsTurn(Game g, LLMBridge model) {
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        PlayerControllerLLM ctrl = new PlayerControllerLLM(g, me, new LobbyPlayerLLM("Seat", "", null, null),
                "Seat", "", model, model, "llm");
        me.dangerouslySetController(ctrl);
        g.getPhaseHandler().devModeSet(PhaseType.MAIN1, rival);
        rival.addController(g.getNextTimestamp(), me);
        return new PlayerControllerLLM[] {ctrl, (PlayerControllerLLM) rival.getController()};
    }

    /** forge-MTGP_08's stored line no longer replayed (2026-12-20): the puzzle's solver controls the opponent, and
     *  the controller made for that turn built a second arm. It drew a long from the engine's RNG mid-game (every
     *  later shuffle and coin moved) and, on the script arm, read the tape from its first draw again. One seat
     *  has one draw stream: the controlled turn's choices come from the seat's own arm, in order. */
    @Test
    public void aControlledTurnDrawsFromTheSeatsOwnArm() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Recorder model = new Recorder("CHOICE: 1");
        PlayerControllerLLM ctrl = new PlayerControllerLLM(g, me, new LobbyPlayerLLM("Seat", "", null, null),
                "Seat", "", model, model, "random");
        me.dangerouslySetController(ctrl);
        g.getPhaseHandler().devModeSet(PhaseType.MAIN1, rival);
        java.util.Random before = forge.util.MyRandom.getRandom();
        try {
            forge.util.MyRandom.setRandom(new java.util.Random(7));
            rival.addController(g.getNextTimestamp(), me);
            PlayerControllerLLM controlled = (PlayerControllerLLM) rival.getController();
            Assert.assertNotNull(ctrl.armRandom(), "the random arm has no draw source");
            Assert.assertSame(controlled.armRandom(), ctrl.armRandom(),
                    "the controlled turn draws from an arm of its own, not the seat's");
            Assert.assertEquals(forge.util.MyRandom.getRandom().nextLong(), new java.util.Random(7).nextLong(),
                    "taking control drew from the engine's RNG");
        } finally {
            forge.util.MyRandom.setRandom(before);
        }
    }

    /** A model on function calls: concedes at its first ask, answers option 1 after; records what it was sent. */
    static final class ToolConceder implements LLMBridge {
        final java.util.List<String> sent = new java.util.ArrayList<>();
        @Override public boolean supportsNativeTools() { return true; }
        @Override public String ask(String prompt) { return "CHOICE: 1"; }
        @Override public NativeTools.Turn chat(String messagesJson, String toolsJson, boolean allowCalls) {
            sent.add(messagesJson);
            String args = sent.size() == 1 ? "{\"option\":1,\"concede\":true}" : "{\"option\":1}";
            java.util.List<NativeTools.Call> calls = new java.util.ArrayList<>();
            calls.add(new NativeTools.Call("c" + sent.size(), AnswerTool.NAME, args));
            return NativeTools.Turn.ofCalls(calls);
        }
        @Override public String getLabel() { return "conceder"; }
        @Override public String getModel() { return "fake"; }
        @Override public long getTotalMs() { return 0; }
        @Override public int getCalls() { return sent.size(); }
    }

    /** Review of f7de5c5e (LOW): a copy's new targets were asked from scratch, so the seat could change how many an
     *  Arc Lightning copy has and re-split its damage. CR 707.10c: only WHICH objects change; the count and the
     *  division are the original's. The seat picks three; the copy keeps two, with the original's 2 and 1. */
    @Test
    public void aCopyKeepsItsNumberOfTargetsAndItsDivision() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card lions = card("Savannah Lions", rival, ZoneType.Battlefield);
        Card bears = card("Grizzly Bears", rival, ZoneType.Battlefield);
        Card arc = card("Arc Lightning", me, ZoneType.Hand);
        Recorder model = new Recorder("CHOICE: 1") {
            @Override public String ask(String prompt) {
                prompts.add(prompt);
                return prompt.contains("Choose TARGETS") ? "PICKS: 1,2,3" : "CHOICE: 1";
            }
        };
        PlayerControllerLLM ctrl = seat(g, model, model);
        forge.game.spellability.SpellAbility sa = arc.getFirstSpellAbility();
        sa.setActivatingPlayer(me);
        sa.clearTargets();
        sa.getTargets().add(lions);
        sa.getTargets().add(bears);
        sa.addDividedAllocation(lions, 2);
        sa.addDividedAllocation(bears, 1);
        forge.game.spellability.SpellAbility copy = forge.game.card.CardFactory.copySpellAbilityAndPossiblyHost(sa, sa, me);
        copy.setMayChooseNewTargets(true);
        ctrl.orderAndPlaySimultaneousSa(new java.util.ArrayList<>(java.util.Collections.singletonList(copy)));
        forge.game.spellability.SpellAbility top = g.getStack().peekAbility();
        Assert.assertTrue(top.isCopied(), "the copy is on the stack: " + top);
        Assert.assertEquals(top.getTargets().size(), 2, "the copy's number of targets changed: " + top.getTargets()
                + "\n" + decisions(model));
        java.util.List<Integer> split = new java.util.ArrayList<>(top.getTargets().getDividedValues());
        java.util.Collections.sort(split);
        Assert.assertEquals(split, java.util.Arrays.asList(1, 2), "the copy's division changed: " + top.getTargets());
        if (top.getTargets().contains(lions)) Assert.assertEquals(top.getDividedValue(lions), Integer.valueOf(2));
    }

    /** Re-review of 8a7c106a (LOW): a copy's targets were re-collected as new targets, so an original target
     *  that had become illegal could not be kept. CR 707.10c: an unchanged target stays (that part does nothing);
     *  only a new one must be legal. Gladecover Scout (hexproof) is the original's target. */
    @Test
    public void aCopyMayKeepATargetThatIsNoLongerLegal() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card scout = card("Gladecover Scout", rival, ZoneType.Battlefield);
        card("Grizzly Bears", rival, ZoneType.Battlefield);
        Card bolt = card("Lightning Bolt", me, ZoneType.Hand);
        Recorder model = new Recorder("CHOICE: 1") {
            @Override public String ask(String prompt) {
                prompts.add(prompt);
                java.util.regex.Matcher m = java.util.regex.Pattern
                        .compile("(?m)^\\D*?(\\d+)\\)[^\\n]*keep: no longer a legal target").matcher(prompt);
                return m.find() ? "CHOICE: " + m.group(1) : "CHOICE: 1";
            }
        };
        PlayerControllerLLM ctrl = seat(g, model, model);
        forge.game.spellability.SpellAbility sa = bolt.getFirstSpellAbility();
        sa.setActivatingPlayer(me);
        sa.clearTargets();
        sa.getTargets().add(scout);
        forge.game.spellability.SpellAbility copy = forge.game.card.CardFactory.copySpellAbilityAndPossiblyHost(sa, sa, me);
        copy.setMayChooseNewTargets(true);
        ctrl.orderAndPlaySimultaneousSa(new java.util.ArrayList<>(java.util.Collections.singletonList(copy)));
        String ask = null;
        for (String p : model.prompts) if (p.contains("TARGET")) ask = p;
        Assert.assertNotNull(ask, "the copy's target was not asked:\n" + decisions(model));
        Assert.assertTrue(ask.contains("(keep: no longer a legal target)"), "the original target is not offered:\n" + ask);
        forge.game.spellability.SpellAbility top = g.getStack().peekAbility();
        Assert.assertEquals(new java.util.ArrayList<>(top.getTargets()), java.util.Collections.singletonList(scout),
                "the seat could not keep the original target");
    }

    /** Audit 7, item 10: the "keep: no longer a legal target" mark was one set for all of a copy's parts, so an
     *  original target illegal for one part (Grizzly Bears as Decimate's artifact) was marked in the list of a part
     *  it is legal for (the creature) too. Each part marks only its own originals that it cannot newly target. */
    @Test
    public void aCopysKeepMarkIsPerPart() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card bears = card("Grizzly Bears", rival, ZoneType.Battlefield);
        card("Ornithopter", rival, ZoneType.Battlefield);
        Card ench = card("Glorious Anthem", rival, ZoneType.Battlefield);
        Card land = card("Forest", rival, ZoneType.Battlefield);
        Card decimate = card("Decimate", me, ZoneType.Hand);
        Recorder model = new Recorder("CHOICE: 1");
        PlayerControllerLLM ctrl = seat(g, model, model);
        forge.game.spellability.SpellAbility sa = decimate.getFirstSpellAbility();
        sa.setActivatingPlayer(me);
        Card[] orig = {bears, bears, ench, land};   // the artifact part's original is now illegal for it
        int i = 0;
        for (forge.game.spellability.SpellAbility s = sa; s != null; s = s.getSubAbility())
            if (s.usesTargeting()) { s.clearTargets(); s.getTargets().add(orig[i++]); }
        forge.game.spellability.SpellAbility copy = forge.game.card.CardFactory.copySpellAbilityAndPossiblyHost(sa, sa, me);
        copy.setMayChooseNewTargets(true);
        ctrl.orderAndPlaySimultaneousSa(new java.util.ArrayList<>(java.util.Collections.singletonList(copy)));
        java.util.regex.Pattern marked = java.util.regex.Pattern.compile("(?m)^[^\\n]*Grizzly Bears[^\\n]*keep: no longer");
        int asks = 0, marks = 0;
        for (String p : model.prompts) {
            if (!p.contains("TARGET") || !p.contains("Grizzly Bears")) continue;
            asks++;
            if (marked.matcher(p).find()) marks++;
        }
        Assert.assertTrue(asks >= 2, "the artifact and creature parts were asked:\n" + decisions(model));
        Assert.assertEquals(marks, 1, "Grizzly Bears is marked keep-only in a part it is legal for:\n" + decisions(model));
    }

    /** The same for a divided copy: with one original target now illegal and no other candidate, the copy kept a
     *  single target with 1 of Ignite Disorder's 3 (Invisible Stalker has hexproof). Kept, it sums to 3. */
    @Test
    public void aDividedCopyKeepsItsWholeTotal() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card scout = card("Invisible Stalker", rival, ZoneType.Battlefield);
        Card bears = card("Savannah Lions", rival, ZoneType.Battlefield);
        Card arc = card("Ignite Disorder", me, ZoneType.Hand);
        Recorder model = new Recorder("PICKS: 1,2");
        PlayerControllerLLM ctrl = seat(g, model, model);
        forge.game.spellability.SpellAbility sa = arc.getFirstSpellAbility();
        sa.setActivatingPlayer(me);
        sa.clearTargets();
        sa.getTargets().add(scout);
        sa.getTargets().add(bears);
        sa.addDividedAllocation(scout, 2);
        sa.addDividedAllocation(bears, 1);
        forge.game.spellability.SpellAbility copy = forge.game.card.CardFactory.copySpellAbilityAndPossiblyHost(sa, sa, me);
        copy.setMayChooseNewTargets(true);
        ctrl.orderAndPlaySimultaneousSa(new java.util.ArrayList<>(java.util.Collections.singletonList(copy)));
        forge.game.spellability.SpellAbility top = g.getStack().peekAbility();
        int sum = 0;
        for (Integer v : top.getTargets().getDividedValues()) sum += v;
        Assert.assertEquals(sum, 3, "the copy's division does not sum to the original's 3: " + top.getTargets()
                + "\n" + decisions(model));
    }

    /** Review of b4a2e6b5 (HIGH): a player controlling another can't make it concede. The controlled ask said
     *  nothing of it, and a concede answer ran Rival's concession: the seat won by a move the rules forbid. */
    @Test
    public void aControlledTurnOffersNoConcede() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        card("Mountain", rival, ZoneType.Hand);
        ToolConceder model = new ToolConceder();
        PlayerControllerLLM[] c = controlRivalsTurn(g, model);
        c[1].chooseSpellAbilityToPlay();
        Assert.assertFalse(rival.conceded(), "the seat conceded for the player it controls");
        Assert.assertFalse(me.conceded(), "the seat conceded its own game from a controlled ask");
        Assert.assertFalse(g.isGameOver(), "the game ended on a controlled turn's concession");
        Assert.assertTrue(model.sent.size() >= 2, "the seat was not asked again after its concession was refused");
        Assert.assertTrue(model.sent.get(0).contains("you cannot concede for Rival"),
                "the controlled ask does not say conceding is not offered:\n" + model.sent.get(0));
        Assert.assertTrue(model.sent.get(1).contains("cannot concede for Rival"),
                "the refusal note did not reach the model:\n" + model.sent.get(1));
    }

    /** Review of b4a2e6b5 (MEDIUM): CR 723.5, the controller may not look at the controlled player's sideboard. */
    @Test
    public void aControlledTurnDoesNotShowTheControlledPlayersSideboard() {
        Game g = bareGame(PhaseType.MAIN1);
        Player rival = g.getPlayers().get(1);
        card("Burning Wish", rival, ZoneType.Hand);
        card("Mountain", rival, ZoneType.Hand);
        card("Pyroclasm", rival, ZoneType.Sideboard);
        Recorder model = new Recorder("CHOICE: 1");
        PlayerControllerLLM[] c = controlRivalsTurn(g, model);
        c[1].chooseSpellAbilityToPlay();
        String p = model.prompts.get(model.prompts.size() - 1);
        Assert.assertTrue(p.contains("Burning Wish"), "the controlled hand is not shown:\n" + p);
        Assert.assertFalse(p.contains("Pyroclasm"), "the controlled player's sideboard is shown:\n" + p);
    }

    /** Review of b4a2e6b5 (LOW): the temporary controller's observer stayed on the event bus after control ended. */
    @Test
    public void theTemporaryObserverStopsWhenControlEnds() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card a = card("Mountain", rival, ZoneType.Hand), b = card("Island", rival, ZoneType.Hand);
        PlayerControllerLLM[] c = controlRivalsTurn(g, new Recorder("CHOICE: 1"));
        SeatObservation temp = c[1].observer();
        g.getAction().moveToGraveyard(a, null);
        int during = temp.eventsHandled();
        Assert.assertTrue(during > 0, "the temporary observer handled no event while in control");
        rival.removeController(me);
        g.getAction().moveToGraveyard(b, null);
        Assert.assertEquals(temp.eventsHandled(), during, "the temporary observer still handles events after control");
    }

    /** Review of b4a2e6b5 (LOW): the seat saw Rival's hand while it controlled the turn; afterwards its own state
     *  forgot it. */
    @Test
    public void whatTheSeatSawWhileControllingStaysKnown() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        card("Lightning Bolt", rival, ZoneType.Hand);
        card("Island", rival, ZoneType.Hand);
        PlayerControllerLLM[] c = controlRivalsTurn(g, new Recorder("CHOICE: 1"));
        String before = c[0].observer().render("seat", ContextProfile.V4_FAITHFUL, "", null, 0);
        Assert.assertFalse(before.contains("KNOWN IN HIDDEN ZONES (harness"), "Rival's hand was known before: " + before);
        c[1].chooseSpellAbilityToPlay();
        rival.removeController(me);
        String after = c[0].observer().render("seat", ContextProfile.V4_FAITHFUL, "", null, 0);
        String known = after.contains("KNOWN IN HIDDEN ZONES (harness")
                ? after.substring(after.indexOf("KNOWN IN HIDDEN ZONES (harness")) : "";
        Assert.assertTrue(known.contains("Lightning Bolt") && known.contains("Island"),
                "the hand the seat saw while controlling is not known afterwards:\n" + after);
    }

    /** Review of b4a2e6b5 (LOW): a controlled turn's row carried the seat "Seat controlled: Rival", which no reader
     *  knows, and its counters never reached the seat's own. */
    @Test
    public void aControlledDecisionCountsUnderTheSeat() {
        Game g = bareGame(PhaseType.MAIN1);
        card("Mountain", g.getPlayers().get(1), ZoneType.Hand);
        Recorder model = new Recorder("CHOICE: 1");
        java.io.StringWriter rows = new java.io.StringWriter();
        EvalLog.closeForTest();
        PlayerControllerLLM[] c;
        try {
            EvalLog.initToWriter(rows, "controlled.jsonl");
            c = controlRivalsTurn(g, model);
            Assert.assertEquals(c[0].budget().get("model_calls"), 0);
            c[1].chooseSpellAbilityToPlay();
        } finally {
            EvalLog.closeForTest();
        }
        String row = null;
        for (String l : rows.toString().split("\n")) if (l.contains("\"type\":\"play\"")) row = l;
        Assert.assertNotNull(row, rows.toString());
        Assert.assertTrue(row.contains("\"seat\":\"Seat\""), "the row's seat is not the controlling seat: " + row);
        Assert.assertTrue(row.contains("\"controlled\":\"Rival\""), "the row does not say whom it controlled: " + row);
        Assert.assertTrue(((Number) c[0].budget().get("model_calls")).intValue() >= 1,
                "the seat's own counters miss the controlled decision: " + c[0].budget());
    }

    /** Every attacker went at the first defending player; a planeswalker could never be attacked. */
    @Test
    public void anAttackerCanAttackAPlaneswalker() {
        Game g = bareGame(PhaseType.COMBAT_DECLARE_ATTACKERS);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        card("Grizzly Bears", me, ZoneType.Battlefield);
        Card jace = card("Jace, the Mind Sculptor", rival, ZoneType.Battlefield);
        Recorder model = new Recorder("PICKS: 1") {
            @Override public String ask(String prompt) {
                prompts.add(prompt);
                if (!prompt.contains("DECISION: Where does")) return "PICKS: 1";
                java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?m)^\\s*(\\d+)\\) Jace").matcher(prompt);
                return m.find() ? "CHOICE: " + m.group(1) : "CHOICE: 1";
            }
        };
        PlayerControllerLLM ctrl = seat(g, model, model);
        forge.game.combat.Combat combat = new forge.game.combat.Combat(me);
        ctrl.declareAttackers(me, combat);
        Assert.assertEquals(combat.getAttackers().size(), 1, decisions(model));
        Assert.assertEquals(combat.getDefenderByAttacker(combat.getAttackers().get(0)), jace, decisions(model));
    }

    /** "CHOICE: n" for the option whose label starts with {@code label} (menus also list mana to float). */
    static String choiceOf(String prompt, String label) {
        String d = prompt.substring(Math.max(0, prompt.lastIndexOf("DECISION:")));
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?m)^\\s*(\\d+)\\) " + java.util.regex.Pattern.quote(label)).matcher(d);
        return m.find() ? "CHOICE: " + m.group(1) : "CHOICE: 1";
    }

    /** Survival of the Fittest's "discard a creature card" was chosen by Forge AI's getCardsToDiscard. */
    @Test
    public void aDiscardCostIsTheSeatsChoice() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        card("Forest", me, ZoneType.Battlefield);
        card("Survival of the Fittest", me, ZoneType.Battlefield);
        Card bears = card("Grizzly Bears", me, ZoneType.Hand);
        card("Savannah Lions", me, ZoneType.Hand);
        card("Llanowar Elves", me, ZoneType.Library);
        Recorder model = new Recorder("CHOICE: 1") {
            @Override public String ask(String prompt) {
                prompts.add(prompt);
                if (prompt.contains("you must DISCARD")) {
                    java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?m)^\\s*(\\d+)\\) Grizzly Bears").matcher(prompt);
                    return m.find() ? "PICKS: " + m.group(1) : "PICKS: 1";
                }
                return choiceOf(prompt, "ACTIVATE Survival of the Fittest");
            }
        };
        PlayerControllerLLM ctrl = seat(g, model, model);
        java.util.List<forge.game.spellability.SpellAbility> r = ctrl.chooseSpellAbilityToPlay();
        Assert.assertNotNull(r, decisions(model));
        ctrl.playChosenSpellAbility(r.get(0));
        Assert.assertTrue(model.asked("you must DISCARD 1"), decisions(model));
        Assert.assertTrue(me.getCardsIn(ZoneType.Graveyard).contains(bears), "the seat's pick was discarded");
    }

    /** Council's Judgment's vote was ComputerUtil.vote's. */
    @Test
    public void aVoteIsTheSeatsChoice() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card cj = card("Council's Judgment", me, ZoneType.Hand);
        Card a = card("Savannah Lions", rival, ZoneType.Battlefield);
        Card b = card("Grizzly Bears", rival, ZoneType.Battlefield);
        Recorder model = new Recorder("CHOICE: 2");
        PlayerControllerLLM ctrl = seat(g, model, model);
        java.util.List<Object> opts = new java.util.ArrayList<>(java.util.Arrays.asList(a, b));
        Object v = ctrl.vote(cj.getFirstSpellAbility(), "Vote for a nonland permanent", opts,
                com.google.common.collect.ArrayListMultimap.create(), me, false);
        Assert.assertEquals(v, b);
        Assert.assertTrue(model.asked("DECISION: VOTE [Council's Judgment"), decisions(model));
    }

    /** Forge's payment chose the lands. Keeping Volcanic Island up (blue for Daze) taps the Mountain. */
    @Test
    public void theSeatChoosesWhichManaSourcesStayUntapped() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card volc = card("Volcanic Island", me, ZoneType.Battlefield);
        Card mountain = card("Mountain", me, ZoneType.Battlefield);
        card("Lightning Bolt", me, ZoneType.Hand);
        Recorder model = new Recorder("CHOICE: 1") {
            @Override public String ask(String prompt) {
                prompts.add(prompt);
                if (prompt.contains("DECISION: MANA:")) {
                    java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?m)^\\s*(\\d+)\\) Volcanic Island").matcher(prompt);
                    return m.find() ? "PICKS: " + m.group(1) : "PICKS: NONE";
                }
                if (prompt.contains("DECISION: Choose the TARGET")) {
                    java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?m)^\\s*(\\d+)\\) opponent").matcher(prompt);
                    return m.find() ? "CHOICE: " + m.group(1) : "CHOICE: 1";
                }
                return "CHOICE: 1";
            }
        };
        PlayerControllerLLM ctrl = seat(g, model, model);
        java.util.List<forge.game.spellability.SpellAbility> r = ctrl.chooseSpellAbilityToPlay();
        Assert.assertNotNull(r, decisions(model));
        ctrl.playChosenSpellAbility(r.get(0));
        Assert.assertTrue(model.asked("DECISION: MANA: you are paying"), decisions(model));
        Assert.assertFalse(volc.isTapped(), "the source the seat kept is untapped");
        Assert.assertTrue(mountain.isTapped(), "the other source paid");
    }

    /** runs/luna-std/g6, T15: the command zone listed "The Wondrous Wasp (53)'s Effect": Forge names an effect
     *  object after its source with the source's engine id inside the name. */
    @Test
    public void anEffectsNameCarriesNoEngineId() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card wasp = card("Lightning Bolt", me, ZoneType.Battlefield);
        wasp.setName("The Wondrous Wasp");
        Card effect = card("Lightning Bolt", me, ZoneType.Command);
        effect.setName(wasp + "'s Effect");                  // how Forge names it: "The Wondrous Wasp (N)'s Effect"
        effect.setEffectSource(wasp);
        Assert.assertTrue(effect.getName().matches("The Wondrous Wasp \\(\\d+\\)'s Effect"), effect.getName());
        PlayerControllerLLM ctrl = seat(g, new Recorder("CHOICE: 1"), new Recorder("CHOICE: 1"));
        String ref = ctrl.observer().shortRef(effect);
        Assert.assertFalse(ref.contains("(53)"), "an engine id in a name: " + ref);
        Assert.assertTrue(ref.contains("The Wondrous Wasp's Effect"), ref);
    }

    /** runs/loop/g33 T13: the opponent's command zone read "Kumano Faces Kakkazan (111)'s Effect's Effect": an effect
     *  whose source is itself an effect was rebuilt from the source effect's name, which still held the id. */
    @Test
    public void anEffectOfAnEffectCarriesNoEngineId() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card saga = card("Kumano Faces Kakkazan", me, ZoneType.Battlefield);
        // An effect card with an id of 0 or less prints as its bare name (CardView.toString), so its effect's name
        // matched it as a prefix and kept the id it carries.
        Card first = new Card(-7, g);
        first.setOwner(me);
        first.setName(saga + "'s Effect");
        first.setEffectSource(saga);
        me.getZone(ZoneType.Command).add(first);
        Card second = card("Lightning Bolt", me, ZoneType.Command);
        second.setName(first.getName() + "'s Effect");
        second.setEffectSource(first);
        Assert.assertTrue(second.getName().matches("Kumano Faces Kakkazan \\(\\d+\\)'s Effect's Effect"), second.getName());
        PlayerControllerLLM ctrl = seat(g, new Recorder("CHOICE: 1"), new Recorder("CHOICE: 1"));
        String ref = ctrl.observer().shortRef(second);
        Assert.assertFalse(ref.matches(".*\\(\\d+\\).*"), "an engine id in a name: " + ref);
        Assert.assertTrue(ref.contains("Kumano Faces Kakkazan's Effect's Effect"), ref);
    }

    /** runs/luna-modern/g11, T2: a question's title read "[Devourer of Destiny (48)'s Effect]": the questions named
     *  cards with the engine's raw name, not the observation's. Every card name in a question now goes through one
     *  function, which drops the id and reveals nothing (a face-down card keeps its empty name). */
    @Test
    public void aQuestionNamesAnEffectWithoutItsEngineId() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        Card devourer = card("Devourer of Destiny", me, ZoneType.Battlefield);
        Card effect = card("Lightning Bolt", me, ZoneType.Command);
        effect.setName(devourer + "'s Effect");
        effect.setEffectSource(devourer);
        Assert.assertEquals(PlayerControllerLLM.safeName(effect), "Devourer of Destiny's Effect");
        Card morph = card("Exalted Angel", rival, ZoneType.Battlefield);
        morph.turnFaceDown(true);
        Assert.assertFalse(PlayerControllerLLM.safeName(morph).contains("Exalted"),
                "a face-down card's name was revealed");
    }

    /** runs/luna-modern/g11, T6: the seat announced X = 1 for Kozilek's Command, then chose its modes "as X is 0":
     *  the mode and target questions did not say what X was. They do once it is announced. */
    @Test
    public void theModeAndTargetQuestionsSayTheAnnouncedX() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        forge.game.spellability.SpellAbility cmd = card("Kozilek's Command", me, ZoneType.Hand).getFirstSpellAbility();
        Assert.assertEquals(PlayerControllerLLM.xNote(cmd), "", "nothing before X is announced");
        cmd.setXManaCostPaid(1);
        Assert.assertEquals(PlayerControllerLLM.xNote(cmd), " (you announced X = 1)");
        forge.game.spellability.SpellAbility bolt = card("Lightning Bolt", me, ZoneType.Hand).getFirstSpellAbility();
        Assert.assertEquals(PlayerControllerLLM.xNote(bolt), "", "no X in the cost");
    }

    /** runs/luna-v9/g5, T7: the stack read "Aether Vial (4) - You may put a creature card ...", the engine id 4
     *  unredacted, and the seat answered "Vial is at four counters" with three on it. Card text also showed a
     *  literal "\n" ("...on Aether Vial.\n{T}: ..."). */
    @Test
    public void theStackShowsNoEngineIdAndCardTextNoEscapes() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        Card vial = card("Aether Vial", me, ZoneType.Battlefield);
        vial.addCounterInternal(forge.game.card.CounterEnumType.CHARGE, 3, me, false, null, null);
        forge.game.spellability.SpellAbility tap = null;
        for (forge.game.spellability.SpellAbility sa : vial.getSpellAbilities()) if (!sa.isTrigger() && sa.getPayCosts() != null && sa.getPayCosts().hasTapCost()) tap = sa;
        Assert.assertNotNull(tap, "Aether Vial's {T} ability");
        tap.setActivatingPlayer(me);
        g.getStack().add(tap);
        String raw = g.getStack().peek().getStackDescription();
        Assert.assertTrue(raw.contains("(" + vial.getId() + ")"), "the engine's own text carries the id: " + raw);
        Recorder model = new Recorder("CHOICE: 1");
        PlayerControllerLLM ctrl = seat(g, model, model);
        String stack = ctrl.observer().stack();
        Assert.assertFalse(stack.matches("(?s).*Aether Vial \\(\\d+\\).*"), "an engine id in the stack: " + stack);
        Assert.assertTrue(stack.contains("Aether Vial @"), "the id became the seat's handle: " + stack);
        Assert.assertFalse(LlmSpikeGui.flat("on Aether Vial.\\n{T}: You may").contains("\\n"));
    }

    /** runs/luna-v8/g2: the seat kept Chain Lightning on top with a surveil, and the next prompt said nothing about
     *  its library; only a history of 53 "engine presented ... for a choice" lines. A player knows what it put on
     *  top: the state shows it, drops a drawn card, follows a Ponder's new order and forgets it all on a shuffle. */
    @Test
    public void theSeatKnowsWhatItPutOnTopOfItsLibrary() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        card("Chain Lightning", me, ZoneType.Library);   // index 0 is the top
        card("Island", me, ZoneType.Library);
        card("Lightning Bolt", me, ZoneType.Library);
        card("Mountain", me, ZoneType.Library);
        Card ponder = card("Ponder", me, ZoneType.Hand);
        Recorder model = new Recorder("PICKS: 1");
        PlayerControllerLLM ctrl = seat(g, model, model);
        SeatObservation obs = ctrl.observer();
        Assert.assertEquals(obs.ownTopText(), "", "nothing is known before the seat looks");

        forge.game.card.CardCollection top1 = new forge.game.card.CardCollection(me.getCardsIn(ZoneType.Library).get(0));
        ctrl.arrangeForSurveil(top1);
        Assert.assertEquals(obs.ownTopText(), "  library top (known to you, top first): 1) Chain Lightning\n");

        // Ponder: the seat orders the top three, top first: Bolt, Island, Chain Lightning.
        Recorder order = new Recorder("PICKS: 3,2,1");
        PlayerControllerLLM ctrl2 = seat(g, order, order);
        forge.game.card.CardCollection three = new forge.game.card.CardCollection(me.getCardsIn(ZoneType.Library).subList(0, 3));
        forge.game.card.CardCollectionView placed = ctrl2.orderMoveToZoneList(three, ZoneType.Library, ponder.getFirstSpellAbility());
        for (Card c : three) me.getZone(ZoneType.Library).remove(c);
        for (Card c : placed) me.getZone(ZoneType.Library).add(c, 0);   // what the engine does with the reply
        Assert.assertEquals(ctrl2.observer().ownTopText(),
                "  library top (known to you, top first): 1) Lightning Bolt, 2) Island, 3) Chain Lightning\n");

        me.drawCard();
        Assert.assertEquals(ctrl2.observer().ownTopText(),
                "  library top (known to you, top first): 1) Island, 2) Chain Lightning\n", "the drawn Bolt is gone");
        me.shuffle(null);
        Assert.assertEquals(ctrl2.observer().ownTopText(), "", "a shuffle forgets the order");
    }

    /** A tutor that shuffles and puts the found card on top (Vampiric Tutor): the seat chose the card, so it knows
     *  its top card, as a player at the table does. The shuffle forgot the old order and nothing learned the new top. */
    @Test
    public void aTutoredCardPutOnTopIsTheKnownTop() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        for (String n : new String[] {"Island", "Mountain", "Lightning Bolt", "Forest", "Chain Lightning"})
            card(n, me, ZoneType.Library);
        Card tutor = card("Vampiric Tutor", me, ZoneType.Hand);
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 1")
                .on("DECISION:", GoldenChecksTest.choiceWith("Lightning Bolt"));
        PlayerControllerLLM ctrl = seat(g, model, model);
        SeatObservation obs = ctrl.observer();
        forge.game.spellability.SpellAbility sa = tutor.getFirstSpellAbility();
        sa.setActivatingPlayer(me);
        forge.game.ability.AbilityUtils.resolve(sa);
        Assert.assertEquals(me.getCardsIn(ZoneType.Library).get(0).getName(), "Lightning Bolt", "fixture: the seat's pick");
        Assert.assertEquals(obs.ownTopText(), "  library top (known to you, top first): 1) Lightning Bolt\n",
                "the seat put the tutored card on top after the shuffle");
        me.shuffle(null);
        Assert.assertEquals(obs.ownTopText(), "", "a later shuffle forgets it");
    }

    /** The London mulligan puts the cards the seat picked on the bottom of its library, each below the last: the seat
     *  knows them and their order until a shuffle. Only a known top was shown, so the state forgot them. */
    @Test
    public void londonMulliganBottomsAreTheKnownBottom() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        String[] names = {"Island", "Mountain", "Forest", "Plains", "Swamp", "Lightning Bolt", "Chain Lightning",
            "Grizzly Bears", "Ponder", "Counterspell", "Giant Growth", "Llanowar Elves", "Shock", "Opt", "Duress",
            "Dark Ritual", "Brainstorm"};
        for (int i = 0; i < names.length; i++) card(names[i], me, i < 7 ? ZoneType.Hand : ZoneType.Library);
        Recorder model = new Recorder("PICKS: 1,2");
        PlayerControllerLLM ctrl = seat(g, model, model);
        SeatObservation obs = ctrl.observer();
        forge.game.mulligan.LondonMulligan m = new forge.game.mulligan.LondonMulligan(me, false);
        m.mulligan();
        Assert.assertEquals(obs.ownBottomText(), "  library bottom (known to you, bottom last): "
                + me.getCardsIn(ZoneType.Library).get(me.getCardsIn(ZoneType.Library).size() - 1).getName() + "\n",
                "one card bottomed by the first mulligan");
        m.mulligan();   // the hand is shuffled back: the old bottom is forgotten, two new cards go under
        java.util.List<Card> lib = new java.util.ArrayList<>(me.getCardsIn(ZoneType.Library));
        Assert.assertEquals(me.getCardsIn(ZoneType.Hand).size(), 5, "fixture: seven drawn, two bottomed");
        String expect = "  library bottom (known to you, bottom last): " + lib.get(lib.size() - 2).getName() + ", "
                + lib.get(lib.size() - 1).getName() + "\n";
        Assert.assertEquals(obs.ownBottomText(), expect, "the two bottomed cards, in the engine's order");
        Assert.assertEquals(obs.ownTopText(), "", "nothing is known of the top");
        me.drawCard();
        Assert.assertEquals(obs.ownBottomText(), expect, "a draw from the top keeps the known bottom");
        me.shuffle(null);
        Assert.assertEquals(obs.ownBottomText(), "", "a shuffle forgets it");
    }

    /** The seat's scry of three keeps the second card and sends the first and third to the bottom through the
     *  engine's own scry (GameAction.scry moves them in turn, each below the last): the bottom line names them in
     *  that order, bottom last, and the kept card is the known top. */
    @Test
    public void aScryToTheBottomIsTheKnownBottomInTheEnginesOrder() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        for (String n : new String[] {"Island", "Mountain", "Lightning Bolt", "Forest", "Chain Lightning"})
            card(n, me, ZoneType.Library);
        java.util.List<Card> before = new java.util.ArrayList<>(me.getCardsIn(ZoneType.Library));
        Recorder model = new Recorder("PICKS: 2");
        PlayerControllerLLM ctrl = seat(g, model, model);
        SeatObservation obs = ctrl.observer();
        g.getAction().scry(java.util.Arrays.asList(me), 3, null);
        java.util.List<Card> lib = new java.util.ArrayList<>(me.getCardsIn(ZoneType.Library));
        int n = lib.size();
        Assert.assertEquals(java.util.Arrays.asList(lib.get(0), lib.get(n - 2), lib.get(n - 1)),
                java.util.Arrays.asList(before.get(1), before.get(0), before.get(2)),
                "fixture: the second kept on top, the first then the third under the rest");
        Assert.assertEquals(obs.ownBottomText(), "  library bottom (known to you, bottom last): "
                + before.get(0).getName() + ", " + before.get(2).getName() + "\n");
        Assert.assertEquals(obs.ownTopText(),
                "  library top (known to you, top first): 1) " + before.get(1).getName() + "\n");
    }

    /** Long-Term Plans: the seat picks the card, the engine shuffles and puts it THIRD from the top. The pick is the
     *  seat's, but its move does not land on top: neither the picked card nor the card above it is the known top. */
    @Test
    public void aPickPutThirdFromTheTopIsNotTheKnownTop() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        for (String n : new String[] {"Island", "Mountain", "Lightning Bolt", "Forest", "Chain Lightning"})
            card(n, me, ZoneType.Library);
        Card plans = card("Long-Term Plans", me, ZoneType.Hand);
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("CHOICE: 1")
                .on("DECISION:", GoldenChecksTest.choiceWith("Lightning Bolt"));
        PlayerControllerLLM ctrl = seat(g, model, model);
        SeatObservation obs = ctrl.observer();
        forge.game.spellability.SpellAbility sa = plans.getFirstSpellAbility();
        sa.setActivatingPlayer(me);
        forge.game.ability.AbilityUtils.resolve(sa);
        Assert.assertEquals(me.getCardsIn(ZoneType.Library).get(2).getName(), "Lightning Bolt",
                "fixture: the seat's pick, third from the top");
        Assert.assertEquals(obs.ownTopText(), "", "the seat knows only that its pick is third, not what is on top");
        Assert.assertEquals(obs.ownBottomText(), "", "the shuffle forgot any bottom");
    }

    /** A known bottom (the seat's scry) with a card put under it by another effect (Condemn on the seat's own
     *  attacking creature: battlefield to the bottom of its owner's library, by the engine's move and its event):
     *  the bottom line never names a card that is not the last one. */
    @Test
    public void aCardPutUnderTheKnownBottomDropsIt() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        for (String n : new String[] {"Island", "Mountain", "Lightning Bolt", "Forest", "Chain Lightning"})
            card(n, me, ZoneType.Library);
        Card bears = card("Grizzly Bears", me, ZoneType.Battlefield);
        Recorder model = new Recorder("PICKS: 2");
        PlayerControllerLLM ctrl = seat(g, model, model);
        SeatObservation obs = ctrl.observer();
        g.getAction().scry(java.util.Arrays.asList(me), 3, null);
        Assert.assertFalse(obs.ownBottomText().isEmpty(), "fixture: the scry left a known bottom");
        g.getAction().moveToLibrary(bears, -1, null);   // what Condemn's LibraryPosition$ -1 does
        java.util.List<Card> lib = new java.util.ArrayList<>(me.getCardsIn(ZoneType.Library));
        Assert.assertEquals(lib.get(lib.size() - 1).getName(), "Grizzly Bears", "fixture: Bears is the bottom card");
        Assert.assertEquals(obs.ownBottomText(), "", "the seat's bottom cards are no longer the last ones");
    }

    /** A pick that never moved (a search whose card went nowhere near the top), then a read, then a rival's unseen
     *  move of that same card onto the top: the seat did not put it there, so it is not shown as known. A pick
     *  lasts only until the next read (the stale pick made the rival's move look like the seat's own). */
    @Test
    public void aStalePickDoesNotMakeAnUnseenMoveToTheTopKnown() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        for (String n : new String[] {"Island", "Mountain", "Lightning Bolt", "Forest"})
            card(n, me, ZoneType.Library);
        Recorder model = new Recorder("PICKS: 1");
        PlayerControllerLLM ctrl = seat(g, model, model);
        SeatObservation obs = ctrl.observer();
        Card bolt = null;
        for (Card c : me.getCardsIn(ZoneType.Library)) if (c.getName().equals("Lightning Bolt")) bolt = c;
        Assert.assertNotSame(me.getCardsIn(ZoneType.Library).get(0), bolt, "fixture: Bolt is not on top");
        obs.notePickedToLibrary(bolt);   // the seat's pick; the card is never moved by that effect
        Assert.assertEquals(obs.ownTopText(), "", "the read after the pick: nothing is known");
        g.getAction().moveToLibrary(bolt, 0, null);   // a rival's effect puts it on top, unseen
        Assert.assertEquals(me.getCardsIn(ZoneType.Library).get(0), bolt, "fixture: Bolt is now on top");
        Assert.assertEquals(obs.ownTopText(), "", "the seat did not put Bolt on top and was not shown the move");
    }

    /** Audit item 1: Player.shuffle asks getController(), which while Rival controls the seat (Mindslaver) is Rival's
     *  controller, so the seat's own cheatShuffle never ran. With chance leaving the same card on top the read-time id
     *  check passed and the state named the top card of a shuffled library. The engine's shuffle event forgets it. */
    @Test
    public void aShuffleWhileRivalControlsTheSeatForgetsItsKnownTop() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        card("Chain Lightning", me, ZoneType.Library);
        card("Island", me, ZoneType.Library);
        Recorder model = new Recorder("PICKS: 1");
        PlayerControllerLLM ctrl = seat(g, model, model);
        SeatObservation obs = ctrl.observer();
        ctrl.arrangeForSurveil(new forge.game.card.CardCollection(me.getCardsIn(ZoneType.Library).get(0)));
        Assert.assertEquals(obs.ownTopText(), "  library top (known to you, top first): 1) Chain Lightning\n", "fixture");
        me.addController(g.getNextTimestamp(), rival);
        Assert.assertNotSame(me.getController(), ctrl, "fixture: Rival's controller is in charge of the seat");
        long seed = 0;   // a seed whose two-card shuffle keeps the order (Collections.shuffle draws nextInt(2))
        while (new java.util.Random(seed).nextInt(2) != 1) seed++;
        java.util.Random before = forge.util.MyRandom.getRandom();
        try {
            forge.util.MyRandom.setRandom(new java.util.Random(seed));
            me.shuffle(null);
        } finally {
            forge.util.MyRandom.setRandom(before);
        }
        Assert.assertEquals(me.getCardsIn(ZoneType.Library).get(0).getName(), "Chain Lightning", "fixture: same top");
        Assert.assertEquals(obs.ownTopText(), "", "a shuffle forgets the order, whoever's controller ran it");
    }

    /** Audit item 3: the seat's Portent aimed at Rival orders Rival's cards; what the seat knew of its OWN top stays. */
    @Test
    public void orderingARivalsLibraryKeepsTheSeatsOwnKnownTop() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        card("Chain Lightning", me, ZoneType.Library);
        card("Island", me, ZoneType.Library);
        card("Forest", rival, ZoneType.Library);
        card("Plains", rival, ZoneType.Library);
        Card portent = card("Portent", me, ZoneType.Hand);
        GoldenChecksTest.Script model = new GoldenChecksTest.Script("PICKS: 1").on("preferred order", p -> "PICKS: 2,1");
        PlayerControllerLLM ctrl = seat(g, model, model);
        SeatObservation obs = ctrl.observer();
        ctrl.arrangeForSurveil(new forge.game.card.CardCollection(me.getCardsIn(ZoneType.Library).get(0)));
        Assert.assertEquals(obs.ownTopText(), "  library top (known to you, top first): 1) Chain Lightning\n", "fixture");
        forge.game.card.CardCollection two = new forge.game.card.CardCollection(rival.getCardsIn(ZoneType.Library));
        forge.game.card.CardCollectionView placed = ctrl.orderMoveToZoneList(two, ZoneType.Library,
                portent.getFirstSpellAbility());
        Assert.assertEquals(placed.size(), 2, "fixture: the seat ordered Rival's two cards");
        for (Card c : two) rival.getZone(ZoneType.Library).remove(c);
        for (Card c : placed) rival.getZone(ZoneType.Library).add(c, 0);
        Assert.assertEquals(obs.ownTopText(), "  library top (known to you, top first): 1) Chain Lightning\n",
                "Rival's cards are not the seat's library top");
    }

    /** The seat says when it does not want to be asked: a PASS with
     *  YIELD: end-of-turn passes later empty-stack windows that turn, and an opponent's spell still asks. */
    @Test
    public void aYieldTheModelAskedForPassesQuietWindowsButNotTheOpponentsSpells() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        card("Mountain", me, ZoneType.Battlefield);
        card("Lightning Bolt", me, ZoneType.Hand);
        Recorder model = new Recorder("") {
            @Override public String ask(String prompt) {
                prompts.add(prompt);
                return "Nothing to do.\n" + choiceOf(prompt, "PASS") + "\nYIELD: end-of-turn";
            }
        };
        PlayerControllerLLM ctrl = seat(g, model, model);
        Assert.assertNull(ctrl.chooseSpellAbilityToPlay());
        Assert.assertEquals(model.prompts.size(), 1);
        Assert.assertTrue(model.prompts.get(0).contains("YIELD: end-of-turn"), "the yield is offered");
        g.getPhaseHandler().devModeSet(PhaseType.END_OF_TURN, me);
        Assert.assertNull(ctrl.chooseSpellAbilityToPlay());
        Assert.assertEquals(model.prompts.size(), 1, "a quiet window inside the yield was asked");
        Assert.assertEquals(ctrl.windowSkips.get("yield:end-of-turn"), Integer.valueOf(1));
        LineFindingProbeTest.rivalCasts(g, "Ponder", null);
        g.getPhaseHandler().devModeSet(PhaseType.MAIN1, me);
        ctrl.chooseSpellAbilityToPlay();
        Assert.assertEquals(model.prompts.size(), 2, "the opponent's spell did not break the yield");
    }

    /** runs/luna-v8/g3, turns 9 and 11: the seat passed at its own upkeep with YIELD: end-of-turn ("keep both
     *  Volcanics open"), and the yield passed its own main phases too: no land drop, no spell, a discard to hand
     *  size. A yield never passes the seat's own main phase; its other quiet windows stay passed. */
    @Test
    public void aYieldAtTheSeatsOwnUpkeepStillAsksInItsMainPhase() {
        Game g = bareGame(PhaseType.UPKEEP);
        Player me = g.getPlayers().get(0);
        card("Mountain", me, ZoneType.Battlefield);
        card("Lightning Bolt", me, ZoneType.Hand);
        card("Mountain", me, ZoneType.Hand);
        Recorder model = new Recorder("Keep mana open.\nCHOICE: 99\nYIELD: end-of-turn");
        PlayerControllerLLM ctrl = seat(g, model, model);
        Assert.assertNull(ctrl.chooseSpellAbilityToPlay());
        Assert.assertEquals(model.prompts.size(), 1);
        g.getPhaseHandler().devModeSet(PhaseType.MAIN1, me);
        ctrl.chooseSpellAbilityToPlay();
        Assert.assertEquals(model.prompts.size(), 2, "the seat's own main phase was passed by its yield");
        g.getPhaseHandler().devModeSet(PhaseType.END_OF_TURN, me);
        ctrl.chooseSpellAbilityToPlay();
        Assert.assertEquals(model.prompts.size(), 2, "its end step is still inside the yield");
    }

    /** Review R14: a yield woke only for an opponent's object on TOP of the stack. A spell or ability of the seat's
     *  own on the stack, an attack declared against the seat, and an opponent's land played (no stack) passed by
     *  unasked. Each wakes it now; a quiet window stays passed. */
    @Test
    public void aYieldWakesForAnyStackObjectAnAttackOnTheSeatAndAnOpponentsNewPermanent() {
        Game g = bareGame(PhaseType.MAIN2);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        card("Mountain", me, ZoneType.Battlefield);
        card("Lightning Bolt", me, ZoneType.Hand);
        Recorder model = new Recorder("Keep mana open.\nCHOICE: 99\nYIELD: my-next-turn");
        PlayerControllerLLM ctrl = seat(g, model, model);
        Assert.assertNull(ctrl.chooseSpellAbilityToPlay());
        Assert.assertEquals(model.prompts.size(), 1);
        g.getPhaseHandler().devModeSet(PhaseType.END_OF_TURN, me);
        ctrl.chooseSpellAbilityToPlay();
        Assert.assertEquals(model.prompts.size(), 1, "a quiet window stays passed");
        // The seat's own ability on the stack (a trigger of its own, say): the seat may respond to it.
        Card ponder = card("Ponder", me, ZoneType.Hand);
        forge.game.spellability.SpellAbility own = ponder.getFirstSpellAbility();
        own.setActivatingPlayer(me);
        own.setHostCard(g.getAction().moveToStack(ponder, own));
        g.getStack().add(own);
        ctrl.chooseSpellAbilityToPlay();
        Assert.assertEquals(model.prompts.size(), 2, "the seat's own spell on the stack woke the yield");
        while (!g.getStack().isEmpty()) g.getStack().resolveStack();
        // The opponent's turn: a land played (no stack) wakes it.
        g.getPhaseHandler().devModeSet(PhaseType.MAIN1, rival);
        ctrl.chooseSpellAbilityToPlay();
        int before = model.prompts.size();
        card("Mountain", rival, ZoneType.Battlefield);
        ctrl.chooseSpellAbilityToPlay();
        Assert.assertEquals(model.prompts.size(), before + 1, "the opponent's land woke the yield");
        ctrl.chooseSpellAbilityToPlay();
        Assert.assertEquals(model.prompts.size(), before + 1, "the same board does not wake it again");
        // An attack declared against the seat wakes it.
        Card bear = card("Grizzly Bears", rival, ZoneType.Battlefield);
        ctrl.chooseSpellAbilityToPlay();   // the bear's arrival woke it; now the attack
        int atAttack = model.prompts.size();
        g.getPhaseHandler().devModeSet(PhaseType.COMBAT_DECLARE_ATTACKERS, rival);
        forge.game.combat.Combat combat = new forge.game.combat.Combat(rival);
        combat.addAttacker(bear, me);
        g.getPhaseHandler().setCombat(combat);
        ctrl.chooseSpellAbilityToPlay();
        Assert.assertEquals(model.prompts.size(), atAttack + 1, "the attack on the seat woke the yield");
    }

    /** Review L4: the field says "none" is asked at every window. A PASS with no yield ends a standing one. */
    @Test
    public void aPassWithNoYieldEndsAStandingYield() {
        Game g = bareGame(PhaseType.MAIN2);
        Player me = g.getPlayers().get(0);
        card("Mountain", me, ZoneType.Battlefield);
        card("Lightning Bolt", me, ZoneType.Hand);
        Recorder model = new Recorder("") {
            @Override public String ask(String prompt) {
                prompts.add(prompt);
                return prompts.size() == 1 ? "CHOICE: 99\nYIELD: my-next-turn" : "CHOICE: 99";
            }
        };
        PlayerControllerLLM ctrl = seat(g, model, model);
        ctrl.chooseSpellAbilityToPlay();
        Card ponder = card("Ponder", me, ZoneType.Hand);   // the seat's own spell on the stack wakes the yield
        forge.game.spellability.SpellAbility own = ponder.getFirstSpellAbility();
        own.setActivatingPlayer(me);
        own.setHostCard(g.getAction().moveToStack(ponder, own));
        g.getStack().add(own);
        g.getPhaseHandler().devModeSet(PhaseType.END_OF_TURN, me);
        ctrl.chooseSpellAbilityToPlay();
        Assert.assertEquals(model.prompts.size(), 2);
        while (!g.getStack().isEmpty()) g.getStack().resolveStack();   // Ponder's own asks
        int before = model.prompts.size();
        ctrl.chooseSpellAbilityToPlay();
        Assert.assertEquals(model.prompts.size(), before + 1, "the PASS with no yield ended it: a quiet window asks");
    }

    /** The plan and profile asks named Grixis Reanimator's line in every deck's prompt, and the
     *  mulligan ask gave combo advice to Burn. Under the faithful profile no ask names a deck's line. */
    @Test
    public void noAskCoachesOneDecksLine() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0);
        card("Mountain", me, ZoneType.Battlefield);
        card("Lightning Bolt", me, ZoneType.Hand);
        Recorder model = new Recorder("CHOICE: 2");
        seat(g, model, model).chooseSpellAbilityToPlay();
        String p = promptWith(model, "DECISION: You have priority");
        for (String banned : new String[] {"Griselbrand", "Reanimate", "Petal", "Grixis", "Entomb", "Force of Will"})
            Assert.assertFalse(p.contains(banned), "the play ask names " + banned);
        Assert.assertFalse(PlayerControllerLLM.buildMulliganPrompt(7, 1, "x", true, true).contains("combo deck"));
        Assert.assertFalse(PlayerControllerLLM.buildMulliganPrompt(7, 1, "x", true, true).contains("workable hand"),
                "the faithful mulligan states the facts, not advice (PROMPT-AUDIT.md C3)");
        String neutral = PlayerControllerLLM.buildMulliganPrompt(7, 1, "Island, Brainstorm, Ponder", false, true);
        Assert.assertTrue(neutral.contains("on the draw") && neutral.contains("new hand of 6 cards") && neutral.endsWith("KEEP or MULLIGAN."),
                "plain sentences, the facts, and the answer words (PROMPT-AUDIT.md D1): " + neutral);
    }

    /** docs/STANDARDS.md section 8, the golden check over several decision types at once: every ask
     *  carries the current observation and a DECISION, and no option it offers is cut short. */
    @Test
    public void everyAskCarriesTheStateAndNoCutOption() {
        Game g = bareGame(PhaseType.MAIN1);
        Player me = g.getPlayers().get(0), rival = g.getPlayers().get(1);
        for (int i = 0; i < 3; i++) card("Forest", me, ZoneType.Battlefield);
        card("Mountain", me, ZoneType.Battlefield);
        card("Green Sun's Zenith", me, ZoneType.Hand);
        card("Lightning Bolt", me, ZoneType.Hand);
        card("Llanowar Elves", me, ZoneType.Library);
        card("Savannah Lions", rival, ZoneType.Battlefield);
        Recorder model = new Recorder("CHOICE: 1");
        PlayerControllerLLM ctrl = seat(g, model, model);
        ctrl.chooseSpellAbilityToPlay();                                   // play, X, then a pick
        ctrl.chooseNumber(null, "Choose a number", 0, 3);                  // number
        Assert.assertTrue(model.prompts.size() >= 3, decisions(model));
        java.util.regex.Pattern cut = java.util.regex.Pattern.compile("(?m)^\\s+\\d+\\) [^\\n]*\\.\\.\\.\\]?$");
        for (String p : model.prompts) {
            Assert.assertTrue(p.contains("== Turn ") && p.contains("| priority: "), "no observation: " + p);
            Assert.assertTrue(p.contains("DECISION:"), "no decision: " + p);
            Assert.assertFalse(cut.matcher(p).find(), "an option is cut short: " + p);
        }
    }

    /** #166: the attack outlook said "Every attacker can be blocked" for a flying attacker when the only
     *  creature that could block was a ground creature. It now names who could block each attacker. */
    @Test
    public void theAttackOutlookNamesTheBlockersTheDefenderActuallyHas() {
        PlayerControllerLLM.TEST_LOOKAHEAD_OVERRIDE = true;
        try {
            Game g = bareGame(PhaseType.COMBAT_DECLARE_ATTACKERS);
            Player me = g.getPlayers().get(0), opp = g.getPlayers().get(1);
            Card angel = card("Serra Angel", me, ZoneType.Battlefield);
            Card bear = card("Grizzly Bears", me, ZoneType.Battlefield);
            card("Grizzly Bears", opp, ZoneType.Battlefield);
            forge.game.card.CardCollection legal = new forge.game.card.CardCollection();
            legal.add(angel);
            legal.add(bear);
            String outlook = PlayerControllerLLM.attackersCeiling(legal, opp, new forge.game.combat.Combat(me));
            Assert.assertTrue(outlook.contains("No creature of theirs that can block now could block: Serra Angel (4 damage)"), outlook);
            Assert.assertTrue(outlook.contains("Could be blocked: Grizzly Bears by Grizzly Bears"), outlook);
            Assert.assertFalse(outlook.contains("Every attacker can be blocked"), outlook);
        } finally {
            PlayerControllerLLM.TEST_LOOKAHEAD_OVERRIDE = null;
        }
    }
}
