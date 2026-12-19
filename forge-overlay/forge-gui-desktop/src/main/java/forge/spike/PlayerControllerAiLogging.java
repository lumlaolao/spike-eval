package forge.spike;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import forge.LobbyPlayer;
import forge.card.ICardFace;
import forge.ai.PlayerControllerAi;
import forge.game.Game;
import forge.game.GameEntity;
import forge.game.card.Card;
import forge.game.card.CardCollection;
import forge.game.card.CardCollectionView;
import forge.game.card.CardLists;
import forge.game.card.CardPredicates;
import forge.game.combat.Combat;
import forge.game.phase.PhaseHandler;
import forge.game.phase.PhaseType;
import forge.game.player.DelayedReveal;
import forge.game.player.Player;
import forge.game.spellability.AbilitySub;
import forge.game.spellability.SpellAbility;
import forge.game.spellability.TargetRestrictions;
import forge.game.zone.ZoneType;
import forge.util.ITriggerEvent;
import forge.util.collect.FCollectionView;

import static forge.spike.LlmSpikeGui.*;

/**
 * The ai-log seat (controller {@code ai-log}): a sibling of {@link PlayerControllerLLM} that lets Forge's
 * built-in heuristic AI actually make each decision (via {@code super.*}) while logging that
 * decision in the SAME jsonl schema the LLM seat emits, tagged {@code tier="ai-teacher"}, so the
 * AI baseline's decisions (the puzzle runner's ai arm) read like a model's. It was built as a
 * distillation teacher (D0); the training track that read it was removed on 2026-12-17. Per method: (a) build the byte-format-identical option menu the
 * LLM seat would build (reusing {@code enumeratePlayOptions}/{@code buildPlayLabels}/{@code saLabel}/
 * {@code entityLabel}/{@code candidateLabel}); (b) call super for the AI's real choice; (c) map the
 * returned object / combat mutation back to a menu index (or COUNT, matching the LLM seat's own
 * per-type encoding); (d) write the row through {@link LlmSpikeGui#emitDecisionRow} with the FULL
 * templated prompt the LLM seat would have sent — reconstructed via the shared prompt-template
 * builders ({@code playPromptPrefix}/{@code buildDecideOnePrompt}/{@code buildDecideManyPrompt}),
 * so {@code prompt} = snapshot + the decision question + the numbered option menu, byte-identical to
 * the LLM seat's non-plan prompt for the same state, so a row reads with its menu. For the void combat methods (declareAttackers /
 * declareBlockers) the prompt (incl. its snapshot) is captured BEFORE {@code super} so it reflects
 * pre-decision state, not the AI's own just-made choice. The ai seat carries no model, no intel, and
 * no turn plan, so it always uses the non-plan template and an empty-intel snapshot; against a
 * plan/intel-carrying LLM run those specific rows will not hash-pair (a documented coverage limit,
 * not a correctness bug). Game behavior is bit-identical to a plain {@code PlayerControllerAi} seat —
 * every override returns super's result unchanged and only reads the resulting state.
 *
 * <p>Invariant discipline: an ai-teacher row is emitted only for a GENUINE enumerable choice
 * ({@code n_options > 1}); forced single-option spots are skipped (no learning signal). Index-style
 * rows (ability-to-play, entity, zone-change, targets, number, card-name, mulligan) carry a choice in
 * {@code [0, n_options)}; COUNT-style rows (attackers, blockers, discard, sacrifice, modes) carry a
 * subset size in {@code [0, n_options]} — exactly the encoding the LLM seat logs. The play row is the
 * one special case: a PASS is logged as {@code choice = -1} (n_options still {@code = labels.size()}),
 * identical to the LLM seat's own play-PASS encoding ({@code chooseSpellAbilityToPlay}'s
 * {@code (choice>=1 && choice<passIdx) ? choice-1 : -1}), so that the two seats' PASS rows reconcile
 * when the two are read side by side.
 * A choice that cannot be mapped into the menu (AI picked outside our capped enumeration, an
 * MDFC/duplicate-key collision with no free slot) is logged as a NON-enumerable diagnostic
 * ({@code n_options = -1}, choice {@code -1}) rather than a wrong index — never a degenerate
 * enumerable {@code choice = -1} on an index-style row.
 *
 * <p>Deferred (documented, low-value or fiddly): assignCombatDamage's map→menu reconciliation, the
 * bundled target/X sub-choices baked into a returned play SpellAbility (announceRequirements /
 * chooseTargetsFor beyond the single-target case), scry/surveil ordering, and the free-form
 * (predicate) chooseCardName variant.
 */
class PlayerControllerAiLogging extends PlayerControllerAi {
    private final String seat;
    private static final java.util.Collection<String> NO_INTEL = java.util.Collections.emptyList();

    PlayerControllerAiLogging(Game game, Player p, LobbyPlayer lp, String seat) {
        super(game, p, lp);
        this.seat = seat;
    }

    /** See {@link LlmSpikeGui#puzzleSolverSeat}. Needed here too: the Forge-AI FLOOR arm of the
     *  PZL axis runs as "ai-log", not plain "ai" — a stock LobbyPlayerAi builds an unmodifiable
     *  PlayerControllerAi that can never report itself as the solver. */
    @Override
    public boolean isGuiPlayer() { return isPuzzleSolver(getLobbyPlayer()); }

    /** The game-state prompt the LLM seat would have sent for this decision (empty intel / no turn
     *  plan, which the AI seat never accumulates). */
    private String snap() {
        try { return PlayerControllerLLM.buildSnapshot(getPlayer(), seat, NO_INTEL, "", -1); }
        catch (Exception e) { return "== (state unavailable) =="; }
    }
    private void emit(String type, int nOptions, int choice, List<String> options, String prompt) {
        emit(type, nOptions, choice, null, options, prompt);
    }
    private void emit(String type, int nOptions, int choice, String fallback, List<String> options, String prompt) {
        try {
            // Same log-choke dedupe as evalDec: ai-teacher rows' options must match their prompt
            // (built via buildDecideOne/ManyPrompt, which disambiguates). Idempotent.
            if (options != null) options = PlayerControllerLLM.disambiguate(options);
            emitDecisionRow(getPlayer(), seat, type, nOptions, choice, "ai-teacher", 0, fallback, options,
                    prompt, null, 0, 0, null, null, -1, -1);
        } catch (Exception ignore) { Swallow.note("LlmSpikeGui.emitDecisionRow#1", ignore); }
    }

    // ---------------- return-value decisions (map returned object -> index) ----------------

    @Override
    public boolean mulliganKeepHand(Player firstPlayer, int cardsToReturn) {
        // Reconstruct the LLM seat's bespoke mulligan prompt from the (unchanged-by-super) hand.
        String prompt = null;
        try {
            CardCollectionView hand = getPlayer().getCardsIn(ZoneType.Hand);
            int lands = CardLists.filter(hand, CardPredicates.LANDS).size();
            int size = hand.size();
            StringBuilder n = new StringBuilder();
            for (Card c : hand) { if (n.length() > 0) n.append(", "); n.append(c.getName()); }
            prompt = PlayerControllerLLM.buildMulliganPrompt(size, lands, n.toString(),
                    getPlayer() == firstPlayer);
        } catch (Exception ignore) { Swallow.note("LlmSpikeGui.mulliganKeepHand#1", ignore); }
        boolean keep = super.mulliganKeepHand(firstPlayer, cardsToReturn);
        emit("mulligan", 2, keep ? 0 : 1, java.util.Arrays.asList("KEEP", "MULLIGAN"), prompt);
        return keep;
    }

    @Override
    public SpellAbility getAbilityToPlay(Card hostCard, List<SpellAbility> abilities, ITriggerEvent triggerEvent) {
        List<String> labels = null; String prompt = null;
        try {
            if (abilities != null && abilities.size() > 1) {
                labels = new ArrayList<>();
                for (SpellAbility sa : abilities) labels.add(PlayerControllerLLM.saLabel(sa));
                String host = hostCard != null ? hostCard.getName() : "?";
                String q = "Choose HOW to play " + host + " -- pick the specific cast mode / cost variant.";
                prompt = PlayerControllerLLM.buildDecideOnePrompt(snap(), q, labels, null);
            }
        } catch (Exception ignore) { Swallow.note("LlmSpikeGui.getAbilityToPlay#1", ignore); }
        SpellAbility r = super.getAbilityToPlay(hostCard, abilities, triggerEvent);
        try {
            if (labels != null) {
                int idx = indexByIdentity(abilities, r);
                if (idx < 0) idx = indexByKey(abilities, r);
                if (idx >= 0) emit("ability-to-play", abilities.size(), idx, labels, prompt);
                else emit("ability-to-play", -1, -1, "ai-choice-not-in-menu", labels, prompt);
            }
        } catch (Exception ignore) { Swallow.note("LlmSpikeGui.getAbilityToPlay#2", ignore); }
        return r;
    }

    @Override
    public List<SpellAbility> chooseSpellAbilityToPlay() {
        // Enumerate + snapshot + build the play prompt BEFORE super, so the prompt reflects the true
        // pre-decision state (super only decides; the cast happens later in the engine).
        PlayerControllerLLM.PlayOptions po = null; List<String> labels = null; String prompt = null; boolean genuine = false;
        try {
            Player me = getPlayer();
            PhaseHandler phh = me.getGame().getPhaseHandler();
            boolean ownMain = phh.isPlayerTurn(me) && (phh.is(PhaseType.MAIN1) || phh.is(PhaseType.MAIN2));
            po = PlayerControllerLLM.enumeratePlayOptions(me, ownMain);
            // Only a genuine choice: at least one castable spell or land besides PASS. A window whose
            // only option is PASS carries no learning signal and would flood the log.
            if (!(po.spells.isEmpty() && po.landCards.isEmpty())) {
                genuine = true;
                labels = PlayerControllerLLM.buildPlayLabels(po.spells, po.landPlays);
                String menuStr = PlayerControllerLLM.numberedPlayMenu(labels);
                prompt = PlayerControllerLLM.playPromptPrefix(snap(), phh.getPhase(), ownMain, menuStr)
                        + PlayerControllerLLM.PLAY_PROMPT_TAIL;
            }
        } catch (Exception ignore) { Swallow.note("LlmSpikeGui.chooseSpellAbilityToPlay#3", ignore); }
        List<SpellAbility> r = super.chooseSpellAbilityToPlay(); // the AI's real decision, returned unchanged
        try {
            if (genuine && labels != null) {
                int choice;
                if (r == null || r.isEmpty()) {
                    choice = -1; // AI passed priority — mirrors the LLM seat's play-PASS encoding (choice=-1)
                } else {
                    choice = indexOfPlay(r.get(0), po);
                    if (choice < 0) { emit("play", -1, -1, "ai-choice-not-in-menu", labels, prompt); return r; }
                }
                // n_options = labels.size() (incl. the trailing PASS slot) == the LLM seat's passIdx.
                emit("play", labels.size(), choice, labels, prompt);
            }
        } catch (Exception ignore) { Swallow.note("LlmSpikeGui.chooseSpellAbilityToPlay#4", ignore); }
        return r;
    }

    @Override
    public <T extends GameEntity> T chooseSingleEntityForEffect(FCollectionView<T> optionList, DelayedReveal delayedReveal,
            SpellAbility sa, String title, boolean isOptional, Player relatedPlayer, Map<String, Object> params) {
        List<T> opts = new ArrayList<>();
        try { if (optionList != null) for (T t : optionList) if (!PlayerControllerLLM.isListDivider(t)) opts.add(t); } catch (Exception ignore) { Swallow.note("LlmSpikeGui.chooseSingleEntityForEffect#2", ignore); }
        List<String> labels = null; String prompt = null;
        try {
            // delayedReveal != null is delegated (not routed) by the LLM seat -> no "entity" row there.
            if (opts.size() > 1 && delayedReveal == null) {
                labels = new ArrayList<>();
                for (T t : opts) labels.add(PlayerControllerLLM.entityLabel(t));
                String q = (title == null || title.isEmpty() ? "Choose one" : title) + PlayerControllerLLM.srcOf(sa);
                prompt = PlayerControllerLLM.buildDecideOnePrompt(snap(), q, labels, isOptional ? "Decline / none" : null);
            }
        } catch (Exception ignore) { Swallow.note("LlmSpikeGui.chooseSingleEntityForEffect#3", ignore); }
        T r = super.chooseSingleEntityForEffect(optionList, delayedReveal, sa, title, isOptional, relatedPlayer, params);
        try {
            if (labels != null) {
                int idx = -1;
                for (int i = 0; i < opts.size(); i++) if (opts.get(i) == r) { idx = i; break; }
                if (idx >= 0) emit("entity", opts.size(), idx, labels, prompt);
                // r == null (isOptional decline) or unmatched -> no enumerable row (never choice=-1)
            }
        } catch (Exception ignore) { Swallow.note("LlmSpikeGui.chooseSingleEntityForEffect#4", ignore); }
        return r;
    }

    @Override
    public Card chooseSingleCardForZoneChange(ZoneType destination, List<ZoneType> origin, SpellAbility sa,
            CardCollection fetchList, DelayedReveal delayedReveal, String selectPrompt, boolean isOptional, Player decider) {
        List<Card> opts = fetchList == null ? new ArrayList<>() : new ArrayList<>(fetchList);
        List<String> labels = null; String prompt = null;
        try {
            if (opts.size() > 1 && decider == getPlayer() && delayedReveal == null) {
                labels = new ArrayList<>();
                for (Card c : opts) labels.add(PlayerControllerLLM.entityLabel(c));
                String q = (selectPrompt == null || selectPrompt.isEmpty() ? "Choose a card" : selectPrompt)
                        + " -> " + destination + PlayerControllerLLM.srcOf(sa)
                        + " (pick the card that best advances your game plan — e.g. reanimate your biggest threat).";
                prompt = PlayerControllerLLM.buildDecideOnePrompt(snap(), q, labels, isOptional ? "Decline / none" : null);
            }
        } catch (Exception ignore) { Swallow.note("LlmSpikeGui.chooseSingleCardForZoneChange#1", ignore); }
        Card r = super.chooseSingleCardForZoneChange(destination, origin, sa, fetchList, delayedReveal, selectPrompt, isOptional, decider);
        try {
            if (labels != null) {
                int idx = -1;
                for (int i = 0; i < opts.size(); i++) if (opts.get(i) == r) { idx = i; break; }
                if (idx >= 0) emit("zone-change", opts.size(), idx, labels, prompt);
            }
        } catch (Exception ignore) { Swallow.note("LlmSpikeGui.chooseSingleCardForZoneChange#2", ignore); }
        return r;
    }

    @Override
    public int chooseNumber(SpellAbility sa, String title, int min, int max) {
        List<String> opts = null; String prompt = null;
        try {
            if (max > min && (max - min) <= 12) {
                opts = new ArrayList<>();
                for (int i = min; i <= max; i++) opts.add(String.valueOf(i));
                String q = (title == null ? "Choose a number" : title) + " (" + min + ".." + max + ")"
                        + PlayerControllerLLM.srcOf(sa);
                prompt = PlayerControllerLLM.buildDecideOnePrompt(snap(), q, opts, null);
            }
        } catch (Exception ignore) { Swallow.note("LlmSpikeGui.chooseNumber#1", ignore); }
        int v = super.chooseNumber(sa, title, min, max);
        try {
            if (opts != null && v >= min && v <= max) emit("number", opts.size(), v - min, opts, prompt);
        } catch (Exception ignore) { Swallow.note("LlmSpikeGui.chooseNumber#2", ignore); }
        return v;
    }

    @Override
    public String chooseCardName(SpellAbility sa, List<ICardFace> faces, String message) {
        // Mirror the LLM seat's threshold: a numbered menu only for faces.size() <= 20 (above that the
        // LLM seat switches to a free-form path — out of scope here).
        List<String> labels = null; String prompt = null;
        try {
            if (faces != null && faces.size() > 1 && faces.size() <= 20) {
                labels = new ArrayList<>();
                for (ICardFace f : faces) labels.add(f.getName());
                String q = "NAME A CARD" + PlayerControllerLLM.srcOf(sa) + ": " + oneLine(message);
                prompt = PlayerControllerLLM.buildDecideOnePrompt(snap(), q, labels, null);
            }
        } catch (Exception ignore) { Swallow.note("LlmSpikeGui.chooseCardName#2", ignore); }
        String r = super.chooseCardName(sa, faces, message);
        try {
            if (labels != null && r != null) {
                int idx = -1;
                for (int i = 0; i < faces.size(); i++) if (r.equalsIgnoreCase(faces.get(i).getName())) { idx = i; break; }
                if (idx >= 0) emit("card-name", faces.size(), idx, labels, prompt);
            }
        } catch (Exception ignore) { Swallow.note("LlmSpikeGui.chooseCardName#3", ignore); }
        return r;
    }

    // ---------------- target-setting (read sa.getTargets() after super) ----------------

    @Override
    public boolean chooseTargetsFor(SpellAbility sa) {
        List<forge.game.GameObject> cands = null; List<String> labels = null; String prompt = null;
        try {
            if (sa != null && sa.usesTargeting() && sa.getMaxTargets() == 1) {
                boolean subTargets = false;
                for (SpellAbility sub = sa.getSubAbility(); sub != null; sub = sub.getSubAbility())
                    if (sub.usesTargeting()) { subTargets = true; break; }
                if (!subTargets) {
                    TargetRestrictions tr = sa.getTargetRestrictions();
                    if (tr != null) cands = PlayerControllerLLM.targetCandidates(sa, tr);
                }
            }
            if (cands != null && cands.size() > 1) {
                labels = new ArrayList<>();
                for (forge.game.GameObject ge : cands) labels.add(PlayerControllerLLM.targetEntityLabel(ge));
                String q = "Choose the TARGET for " + PlayerControllerLLM.saLabel(sa)
                        + " (the spell/ability resolves against whatever you pick).";
                prompt = PlayerControllerLLM.buildDecideOnePrompt(snap(), q, labels,
                        sa.getMinTargets() == 0 ? "No target (decline)" : null);
            }
        } catch (Exception ignore) { Swallow.note("LlmSpikeGui.chooseTargetsFor#2", ignore); }
        boolean r = super.chooseTargetsFor(sa);
        try {
            if (labels != null) {
                GameEntity chosen = null;
                if (sa.getTargets() != null) {
                    for (Object o : sa.getTargets()) { if (o instanceof GameEntity) { chosen = (GameEntity) o; break; } }
                }
                if (chosen != null) {
                    int idx = -1;
                    for (int i = 0; i < cands.size(); i++) if (cands.get(i) == chosen) { idx = i; break; }
                    // Identity failure on a duplicate-name candidate -> SKIP rather than guess the first
                    // same-named index (matches indexOfPlay's discipline; per LOW review finding). In
                    // practice sa.getTargets() returns the live candidate object, so identity holds.
                    if (idx >= 0) emit("targets", cands.size(), idx, labels, prompt);
                }
            }
        } catch (Exception ignore) { Swallow.note("LlmSpikeGui.chooseTargetsFor#3", ignore); }
        return r;
    }

    // ---------------- COUNT-style subset decisions (choice = #selected, matches LLM seat) ----------

    @Override
    public void declareAttackers(Player attacker, Combat combat) {
        // Capture the menu + prompt BEFORE super so the snapshot reflects pre-combat state, not the
        // attackers the AI is about to declare (the void-method state-leak the review flagged).
        List<String> labels = null; int nLegal = 0; String prompt = null;
        try {
            if (!combat.getDefendingPlayers().isEmpty()) {
                CardCollection legal = PlayerControllerLLM.legalAttackers(attacker, combat);
                nLegal = legal.size();
                if (nLegal > 1) {
                    labels = new ArrayList<>();
                    for (Card c : legal) labels.add(c.getName() + " (" + c.getNetPower() + "/" + c.getNetToughness() + ")");
                    // Shared question template (single source; byte-identical to the LLM seat's).
                    String q = PlayerControllerLLM.attackersQuestion(combat, legal, true);
                    prompt = PlayerControllerLLM.buildDecideManyPrompt(snap(), q, labels, 0, nLegal);
                }
            }
        } catch (Exception ignore) { Swallow.note("LlmSpikeGui.declareAttackers#1", ignore); }
        super.declareAttackers(attacker, combat);
        try {
            if (labels != null) {
                CardCollection atks = combat.getAttackers();
                int declared = atks == null ? 0 : atks.size();
                if (declared > nLegal) declared = nLegal;
                emit("attackers", nLegal, declared, labels, prompt);
            }
        } catch (Exception ignore) { Swallow.note("LlmSpikeGui.declareAttackers#2", ignore); }
    }

    @Override
    public void declareBlockers(Player defender, Combat combat) {
        // Capture the menu + bespoke blocker prompt BEFORE super (same void-method state-leak fix).
        List<String> labels = null; int nPool = 0; String prompt = null;
        try {
            CardCollection attackers = combat.getAttackers();
            if (attackers != null && !attackers.isEmpty()) {
                List<Card> blockers = PlayerControllerLLM.ableBlockers(defender, combat);
                nPool = blockers.size();
                if (nPool > 0) {
                    labels = new ArrayList<>();
                    StringBuilder blk = new StringBuilder();
                    for (Card b : blockers) {
                        String bl = b.getName() + " (" + b.getNetPower() + "/" + b.getNetToughness() + ")";
                        labels.add(bl);
                        if (blk.length() > 0) blk.append(", ");
                        blk.append(bl);
                    }
                    StringBuilder atk = new StringBuilder();
                    for (Card a : attackers) {
                        if (atk.length() > 0) atk.append(", ");
                        atk.append(a.getName()).append(" (").append(a.getNetPower()).append('/').append(a.getNetToughness()).append(')');
                    }
                    // Shared template (single source; byte-identical to the LLM seat's).
                    prompt = PlayerControllerLLM.buildBlockersPrompt(snap(), atk.toString(), blk.toString(),
                            PlayerControllerLLM.blockersCeiling(combat, defender));
                }
            }
        } catch (Exception ignore) { Swallow.note("LlmSpikeGui.declareBlockers#1", ignore); }
        super.declareBlockers(defender, combat);
        try {
            if (labels != null && nPool > 0) {
                CardCollection all = combat.getAllBlockers();
                int assigned = all == null ? 0 : all.size();
                if (assigned > nPool) assigned = nPool;
                emit("blockers", nPool, assigned, labels, prompt);
            }
        } catch (Exception ignore) { Swallow.note("LlmSpikeGui.declareBlockers#2", ignore); }
    }

    @Override
    public CardCollection chooseCardsToDiscardFrom(Player p, SpellAbility sa, CardCollection validCards,
            int min, int max, CardCollectionView visibleToChooser) {
        List<Card> opts = validCards == null ? new ArrayList<>() : new ArrayList<>(validCards);
        List<String> labels = null; String prompt = null;
        try {
            if (opts.size() > min) { // genuine choice (whole-hand-forced has no learning signal)
                labels = new ArrayList<>();
                for (Card c : opts) labels.add(PlayerControllerLLM.candidateLabel(c));
                boolean stripping = p != getPlayer();
                String q = stripping
                        ? "You are choosing which card(s) " + p.getName() + " must DISCARD from their revealed hand"
                          + PlayerControllerLLM.srcOf(sa) + ". Strip whatever most threatens your game plan (their removal/disruption/payoff)."
                        : "You must DISCARD from your hand" + PlayerControllerLLM.srcOf(sa) + ". Pick which card(s) to discard "
                          + "(remember your game plan — e.g. discarding a huge creature you can later reanimate is often correct).";
                prompt = PlayerControllerLLM.buildDecideManyPrompt(snap(), q, labels, min, max);
            }
        } catch (Exception ignore) { Swallow.note("LlmSpikeGui.chooseCardsToDiscardFrom#1", ignore); }
        CardCollection r = super.chooseCardsToDiscardFrom(p, sa, validCards, min, max, visibleToChooser);
        try {
            if (labels != null) emit("discard", opts.size(), r == null ? 0 : r.size(), labels, prompt);
        } catch (Exception ignore) { Swallow.note("LlmSpikeGui.chooseCardsToDiscardFrom#2", ignore); }
        return r;
    }

    @Override
    public CardCollectionView choosePermanentsToSacrifice(SpellAbility sa, int min, int max,
            CardCollectionView validTargets, String message) {
        List<Card> opts = validTargets == null ? new ArrayList<>() : new ArrayList<>(validTargets);
        List<String> labels = null; String prompt = null;
        try {
            if (opts.size() > min) {
                labels = new ArrayList<>();
                for (Card c : opts) labels.add(PlayerControllerLLM.candidateLabel(c));
                String q = "You must SACRIFICE " + (min == max ? String.valueOf(min) : min + "-" + max)
                        + " permanent(s)" + PlayerControllerLLM.srcOf(sa)
                        + (message == null || message.isEmpty() ? "" : ": " + oneLine(message))
                        + ". Choose what to give up — keep your best remaining threats/blockers/mana sources.";
                prompt = PlayerControllerLLM.buildDecideManyPrompt(snap(), q, labels, min, max);
            }
        } catch (Exception ignore) { Swallow.note("LlmSpikeGui.choosePermanentsToSacrifice#2", ignore); }
        CardCollectionView r = super.choosePermanentsToSacrifice(sa, min, max, validTargets, message);
        try {
            if (labels != null) emit("sacrifice", opts.size(), r == null ? 0 : r.size(), labels, prompt);
        } catch (Exception ignore) { Swallow.note("LlmSpikeGui.choosePermanentsToSacrifice#3", ignore); }
        return r;
    }

    @Override
    public List<AbilitySub> chooseModeForAbility(SpellAbility sa, List<AbilitySub> possible, int min, int num, boolean allowRepeat) {
        List<String> labels = null; String prompt = null;
        try {
            if (possible != null && possible.size() > 1 && !allowRepeat) {
                labels = new ArrayList<>();
                for (AbilitySub ab : possible) labels.add(oneLine(ab.getDescription()));
                String q = "MODAL SPELL — choose mode(s) for " + PlayerControllerLLM.saLabel(sa) + ".";
                prompt = PlayerControllerLLM.buildDecideManyPrompt(snap(), q, labels,
                        Math.max(0, min), Math.min(num, possible.size()));
            }
        } catch (Exception ignore) { Swallow.note("LlmSpikeGui.chooseModeForAbility#1", ignore); }
        List<AbilitySub> r = super.chooseModeForAbility(sa, possible, min, num, allowRepeat);
        try {
            if (labels != null) emit("modes", possible.size(), r == null ? 0 : r.size(), labels, prompt);
        } catch (Exception ignore) { Swallow.note("LlmSpikeGui.chooseModeForAbility#2", ignore); }
        return r;
    }

    // ---------------- index-mapping helpers ----------------

    /** Map Forge AI's returned play SpellAbility back to a menu index over {@code po}: a land play
     *  matches its host land card by name (into the land block after the spells); a spell matches by
     *  object identity first, then by {@code hostName|api|description} key. Returns -1 when the AI's
     *  choice is not in the (capped) enumeration — the caller then logs a non-enumerable diagnostic,
     *  never a wrong index. */
    static int indexOfPlay(SpellAbility chosen, PlayerControllerLLM.PlayOptions po) {
        if (chosen == null) return -1;
        try {
            if (chosen.isLandAbility()) {
                String name = chosen.getHostCard() != null ? chosen.getHostCard().getName() : null;
                if (name != null)
                    for (int i = 0; i < po.landCards.size(); i++)
                        if (name.equals(po.landCards.get(i).getName())) return po.spells.size() + i;
                return -1;
            }
        } catch (Exception ignore) { Swallow.note("LlmSpikeGui.indexOfPlay#1", ignore); }
        int id = indexByIdentity(po.spells, chosen);
        if (id >= 0) return id;
        return indexByKey(po.spells, chosen);
    }
    static int indexByIdentity(List<SpellAbility> list, SpellAbility t) {
        if (t == null || list == null) return -1;
        for (int i = 0; i < list.size(); i++) if (list.get(i) == t) return i;
        return -1;
    }
    static int indexByKey(List<SpellAbility> list, SpellAbility t) {
        if (t == null || list == null) return -1;
        String key = PlayerControllerLLM.playKey(t);
        for (int i = 0; i < list.size(); i++) if (PlayerControllerLLM.playKey(list.get(i)).equals(key)) return i;
        return -1;
    }
}
