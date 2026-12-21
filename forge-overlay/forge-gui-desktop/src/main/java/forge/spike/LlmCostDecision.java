package forge.spike;

import com.google.common.collect.HashMultiset;
import com.google.common.collect.Multiset;
import forge.game.ability.AbilityUtils;
import forge.game.card.CounterEnumType;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.Collections;
import java.util.List;
import java.util.Set;

import com.google.common.collect.Sets;

import forge.ai.AiCardMemory;
import forge.ai.AiCostDecision;
import forge.game.card.CardCollectionView;
import forge.game.card.Card;
import forge.game.card.CardCollection;
import forge.game.card.CardLists;
import forge.game.card.CardPredicates;
import forge.game.GameEntityCounterTable;
import forge.game.card.CounterType;
import forge.game.cost.CostBehold;
import forge.game.cost.CostBeholdExile;
import forge.game.cost.CostCollectEvidence;
import forge.game.cost.CostDiscard;
import forge.game.cost.CostEnlist;
import forge.game.cost.CostExert;
import forge.game.cost.CostExileFromStack;
import forge.game.cost.CostExiledMoveToGrave;
import forge.game.cost.CostForage;
import forge.game.cost.CostGainControl;
import forge.game.cost.CostGainLife;
import forge.game.cost.CostPromiseGift;
import forge.game.cost.CostPutCardToLib;
import forge.game.cost.CostPutCounter;
import forge.game.cost.CostRemoveAnyCounter;
import forge.game.cost.CostRemoveCounter;
import forge.game.cost.CostReveal;
import forge.game.cost.CostUnattach;
import forge.game.cost.CostUntapType;
import forge.game.player.PlayerCollection;
import forge.game.spellability.SpellAbilityStackInstance;
import forge.game.cost.CostExile;
import forge.game.cost.CostReturn;
import forge.game.cost.CostSacrifice;
import forge.game.cost.CostTapType;
import forge.game.cost.PaymentDecision;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;

/**
 * Cost decision maker for the LLM seat. It routes the CARD-CHOOSING non-mana costs — what a cost
 * sacrifices, exiles, returns to hand or taps, and every other cost type with a choice in it (see each
 * visit) — to the model-owned controller hooks. The types left to {@link AiCostDecision} are on
 * {@link #NO_CHOICE}, each with why it has no choice (review D1: fourteen kinds were Forge's AI's).
 */
final class LlmCostDecision extends AiCostDecision {
    /** Marks a sacrifice the seat is paying as a COST (as opposed to one an effect forces on it), so
     *  the controller can ask the right question. */
    static final String COST_MESSAGE = "Sacrifice as a cost";

    /** The cost types whose {@code visit} stays Forge's {@link AiCostDecision}, each with why no player choice is in
     *  it (SurfaceCostChoicesTest reads this list against every visit the AI class declares). */
    static final Map<String, String> NO_CHOICE = new TreeMap<>();
    static {
        NO_CHOICE.put("CostAddMana", "adds a fixed amount of mana to a player's pool");
        NO_CHOICE.put("CostChooseColor", "the AI class asks the controller's chooseColors, the seat's hook");
        NO_CHOICE.put("CostChooseCreatureType", "the AI class asks the controller's chooseSomeType, the seat's hook");
        NO_CHOICE.put("CostDamage", "a fixed amount of damage to the payer");
        NO_CHOICE.put("CostDraw", "the players who draw are fixed by the card; whether to pay is asked before");
        NO_CHOICE.put("CostFlipCoin", "a number of coin flips");
        NO_CHOICE.put("CostRollDice", "a number of dice rolls");
        NO_CHOICE.put("CostMill", "the top cards of the payer's library, a fixed number");
        NO_CHOICE.put("CostPartMana", "the mana part: paid by the seat's own payManaCost");
        NO_CHOICE.put("CostPayLife", "a fixed amount of life");
        NO_CHOICE.put("CostPayEnergy", "a fixed amount of energy");
        NO_CHOICE.put("CostPayShards", "a fixed amount of shards");
        NO_CHOICE.put("CostPutCounterYou", "a fixed number of counters on the payer");
        NO_CHOICE.put("CostRevealChosen", "reveals what was chosen earlier, nothing new to choose");
        NO_CHOICE.put("CostTap", "taps the source itself");
        NO_CHOICE.put("CostUntap", "untaps the source itself");
        NO_CHOICE.put("CostBlight", "Forge's AI class pays it through visit(CostPutCounter), which the seat overrides");
    }

    /** What this cost's earlier tap parts already took, so a later one cannot take them again. */
    private final CardCollection tapped = new CardCollection();

    LlmCostDecision(Player ai0, SpellAbility sa, boolean effect) {
        super(ai0, sa, effect);
        // A new payment of this ability: what an earlier one held for its tap part (a payment that never
        // reached its mana) must not hold anything now. Forge reuses an ability's SpellAbility object.
        PlayerControllerLLM seat = seat();
        if (seat != null) seat.clearTapPartHolds(sa);
    }

    /** The play this cost pays for is not committed yet (the seat's playChosenSpellAbility: CostPayment
     *  decides every part before paying any), so each cost ask may be answered "cancel". */
    private boolean cancellable;
    private boolean cancelled;

    LlmCostDecision offerCancel() { cancellable = true; return this; }

    /** A lost answer here cancels the play: a play the seat chose, not yet committed, and no mana ability's part. */
    private boolean mayCancel() { return cancellable && manaFor == null && !isEffect(); }

    /** The seat lost a cost answer of this play and cancelled it (its LOST row is written). */
    private boolean lostCancel() {
        PlayerControllerLLM seat = seat();
        return seat != null && seat.costUnanswered;
    }

    /** A lost cost answer of a cancellable play: {@code what} is logged as the lost row, the part is not paid. */
    private PaymentDecision notPaid(String what) {
        PlayerControllerLLM seat = seat();
        if (seat != null) seat.costUnanswered(what);
        return null;
    }

    /** The seat answered a cost ask with "cancel": the payment returns null and nothing is paid. */
    boolean cancelled() { return cancelled; }

    /** What the mana this ability makes is for, when it is activated during another payment. */
    private String manaFor;

    /** This mana ability is being activated to pay for {@code paid}: its tap parts say so, and keep
     *  {@code reserved} out, because the rest of that payment still needs them. A pick with no choice
     *  goes to the engine, which does not see {@code reserved}; it skips the plan's {T} sources only
     *  because the plan's test payment just filled PAYS_TAP_COST, which the parent copies when built. */
    LlmCostDecision forPayment(SpellAbility paid, Iterable<Card> reserved) {
        manaFor = paid.getHostCard() == null ? null : paid.getHostCard().getName();
        tapped.addAll(reserved);
        return this;
    }

    /** Which permanent a sacrifice cost takes. The candidate filter is copied VERBATIM from
     *  {@code ComputerUtil.chooseSacrificeType} so legality is identical to the engine's own AI path
     *  (sacrifice-eligible, not the pumped target, not a Casualty-granting permanent); a short or empty
     *  pick falls back to the engine's decision. */
    @Override
    public PaymentDecision visit(CostSacrifice cost) {
        // Forced / no-choice shapes stay with the engine (pay-from-source, original host).
        if (cost.payCostFromSource() || "OriginalHost".equals(cost.getType())) return super.visit(cost);
        // "Sacrifice all X": no choice, but Forge's AI class declines it (null), so the play could never be paid.
        // Paid as Forge's human path pays it: every valid permanent (review M1).
        if ("All".equals(cost.getAmount())) {
            try {
                CardCollection all = new CardCollection(CardLists.filter(CardLists.getValidCards(player.getCardsIn(ZoneType.Battlefield),
                        cost.getType().split(";"), player, source, ability), CardPredicates.canBeSacrificedBy(ability, isEffect())));
                return PaymentDecision.card(all);
            } catch (Exception e) { return failed("sacrifice-all-cost", e); }
        }
        CardCollection candidates = null;
        int need = 0;
        try {
            String type = cost.getType();
            boolean differentNames = false;
            if (type.contains("+WithDifferentNames")) {
                differentNames = true;
                type = type.replace("+WithDifferentNames", "");
            }
            final int amount = cost.getAbilityAmount(ability);

            CardCollection typeList = new CardCollection(CardLists.getValidCards(player.getCardsIn(ZoneType.Battlefield),
                    type.split(";"), source.getController(), source, ability));
            if (differentNames) {
                final Set<Card> unique = Sets.newHashSet();
                for (final Card c : typeList) if (!c.hasNoName()) unique.add(c);
                typeList.clear();
                typeList.addAll(unique);
            }
            typeList = new CardCollection(CardLists.filter(typeList, CardPredicates.canBeSacrificedBy(ability, isEffect())));
            if (typeList.size() < amount) return null; // engine handles the impossible case
            // Inside a payment (Thermopod paying for a spell, rules pilot RP_198), the sources the rest of the payment
            // still needs stay out when enough remain, as for a tap part.
            if (manaFor != null) {
                CardCollection spare = new CardCollection(typeList);
                spare.removeAll(tapped);
                if (spare.size() >= amount) typeList = spare;
            }
            candidates = typeList;
            need = amount;

            offer();
            CardCollectionView pick = player.getController().choosePermanentsToSacrifice(ability, amount, amount,
                    typeList, COST_MESSAGE);
            if (tookCancel()) return null;
            if (pick != null && !pick.isEmpty()) return PaymentDecision.card(pick);
            // The seat lost the ask on a play not yet committed: it logged "sacrifice(...)->cancel play" and
            // picked nothing, so the play is not paid (no permanent picked by the harness).
            if (amount > 0 && cancellable && manaFor == null && !isEffect()) return null;
            if (amount <= 0) return super.visit(cost); // nothing to choose (X=0): the engine's bookkeeping
            return firstLegal(candidates, need, "sacrifice", "empty pick");
        } catch (Exception e) {
            if (candidates != null) return firstLegal(candidates, need, "sacrifice", e.getClass().getSimpleName());
            return failed("sacrifice-cost", e);
        }
    }

    /** Which card an exile cost takes (Unmask and Force of Will exile a card from hand, others from a
     *  graveyard). Forge's AI exiles the lowest-power legal card, so with Griselbrand and Thoughtseize
     *  in hand it decides what the seat keeps, with no row and no log line (runs/loop/g08 follow-up).
     *  Candidates are {@code ComputerUtil.chooseExileFrom}'s; the shapes with no choice in them (from the source,
     *  all, the library's top) stay the engine's. A total-mana-value bound, the top of a graveyard and "from one
     *  zone" are the seat's or paid as Forge's human path pays them (review M1). */
    @Override
    public PaymentDecision visit(CostExile cost) {
        String type = cost.getType();
        // "Exile <the card that granted this>" (The Dominion Bracelet): no choice, that card, as Forge's human path
        // pays it. Forge's AI class has no such case and refused it, so an offered play failed to pay.
        if ("OriginalHost".equals(type)) {
            Card host = ability.getOriginalHost();
            return host != null && host.getZone() != null && cost.getFrom().contains(host.getZone().getZoneType())
                    && CardPredicates.canExiledBy(ability, isEffect()).test(host) ? PaymentDecision.card(host) : null;
        }
        if (cost.payCostFromSource() || "All".equals(type)
                || (cost.getFrom().size() == 1 && cost.getFrom().get(0) == ZoneType.Library)) {
            return super.visit(cost);
        }
        if (type.contains("+withTotalCMCGE") || type.contains("+withTotalCMCEQ")) return exileByTotal(cost);
        if (type.contains("FromTopGrave")) return exileFromTopGrave(cost);
        if (cost.zoneRestriction == 0) return exileFromOneZone(cost);
        CardCollection candidates = null;
        int need = 0;
        try {
            final int amount = cost.getAbilityAmount(ability);
            CardCollection typeList = new CardCollection(cost.zoneRestriction != 1
                    ? player.getGame().getCardsIn(cost.getFrom()) : player.getCardsIn(cost.getFrom()));
            typeList = CardLists.getValidCards(typeList, type.split(";"), source.getController(), source, ability);
            typeList = CardLists.filter(typeList, CardPredicates.canExiledBy(ability, isEffect()));
            if (amount <= 0 || typeList.size() < amount) return super.visit(cost); // nothing to choose
            if (typeList.size() == amount) return forced(typeList, "exile");
            candidates = typeList;
            need = amount;

            String from = (cost.zoneRestriction == 1 ? "your " : "any player's ") + zonesInWords(cost.getFrom());
            CardCollectionView pick = ask(typeList, amount, "exile", "COST: to pay for " + costFor()
                    + " you must EXILE " + amount + " of these cards from " + from
                    + ". They leave now, as the cost is paid. Choose which");
            return pick == null ? null : PaymentDecision.card(pick);   // null: the seat cancelled
        } catch (Exception e) {
            if (candidates != null) return firstLegal(candidates, need, "exile", e.getClass().getSimpleName());
            return failed("exile-cost", e);
        }
    }

    // ------------------------------------------------------------------ review D1: the rest of the cost types

    /** Reveal (and behold, which is a reveal from hand or battlefield): which cards. The shapes with no choice in them
     *  (the source, the whole hand) stay the engine's. "Two cards that share a colour" is the seat's too: Forge's AI
     *  could not pay it at all. */
    @Override
    public PaymentDecision visit(CostReveal cost) {
        if (cost.payCostFromSource() || "Hand".equals(cost.getType())) return super.visit(cost);
        boolean behold = cost instanceof CostBehold;
        String kind = cost instanceof CostBeholdExile ? "behold-exile" : behold ? "behold" : "reveal";
        try {
            final int num = cost.getAbilityAmount(ability);
            boolean sameColor = "SameColor".equals(cost.getType());
            CardCollection hand = new CardCollection(player.getCardsIn(cost.getRevealFrom()));
            CardCollection list;
            if (sameColor) {
                list = new CardCollection(CardLists.filter(hand, c -> hand.stream().anyMatch(o -> o != c && o.sharesColorWith(c))));
            } else {
                list = new CardCollection(CardLists.getValidCards(hand, cost.getType().split(";"), player, source, ability));
            }
            if (num <= 0 || list.size() < num) return super.visit(cost);   // nothing to choose, or not payable
            if (list.size() == num && !sameColor) return forced(list, kind);
            String what = behold ? "BEHOLD " + num + " of these (a card you control, or a card in your hand you reveal)"
                    + (cost instanceof CostBeholdExile ? "; the card you behold is then EXILED" : "")
                    : "REVEAL " + num + " of these cards from your " + zonesInWords(cost.getRevealFrom())
                    + (sameColor ? "; they must share a colour" : "");
            Predicate<CardCollectionView> ok = sameColor ? LlmCostDecision::shareAColour : p -> true;
            CardCollectionView pick = askValid(list, num, num, kind, "COST: to pay for " + costFor() + " you must " + what
                    + ". Choose which", ok, "they must share a colour", () -> {
                        for (Card a : list) {
                            CardCollection set = new CardCollection(a);
                            for (Card o : list) if (o != a && set.size() < num && set.stream().allMatch(x -> x.sharesColorWith(o))) set.add(o);
                            if (set.size() == num) return set;
                        }
                        return null;
                    });
            return pick == null ? null : PaymentDecision.card(pick);
        } catch (Exception e) {
            return failed(kind + "-cost", e);
        }
    }

    private static boolean shareAColour(CardCollectionView pick) {
        for (Card a : pick) for (Card b : pick) if (a != b && !a.sharesColorWith(b)) return false;
        return true;
    }

    @Override
    public PaymentDecision visit(CostBehold cost) { return visit((CostReveal) cost); }

    @Override
    public PaymentDecision visit(CostBeholdExile cost) { return visit((CostReveal) cost); }

    /** Collect evidence N: exile graveyard cards with total mana value N or more. Which cards was
     *  {@code ComputerUtil.chooseCollectEvidence}'s. A lost decision takes the highest mana values first. */
    @Override
    public PaymentDecision visit(CostCollectEvidence cost) {
        try {
            final int total = cost.getAbilityAmount(ability);
            CardCollection list = new CardCollection(CardLists.filter(player.getCardsIn(ZoneType.Graveyard),
                    CardPredicates.canExiledBy(ability, isEffect())));
            if (total <= 0 || CardLists.getTotalCMC(list) < total) return super.visit(cost);
            boolean allNeeded = list.stream().allMatch(c -> CardLists.getTotalCMC(list) - c.getCMC() < total);
            if (allNeeded) return forced(list, "collect-evidence");
            CardCollectionView pick = askValid(list, 1, list.size(), "collect-evidence", "COST: to pay for " + costFor()
                    + " you must COLLECT EVIDENCE " + total + ": exile cards from your graveyard with total mana value "
                    + total + " or more. Choose which", p -> CardLists.getTotalCMC(new CardCollection(p)) >= total,
                    "their total mana value must be " + total + " or more", () -> {
                        CardCollection byMv = new CardCollection(list);
                        byMv.sort((a, b) -> Integer.compare(b.getCMC(), a.getCMC()));
                        CardCollection out = new CardCollection();
                        for (Card c : byMv) { if (CardLists.getTotalCMC(out) >= total) break; out.add(c); }
                        return out;
                    });
            return pick == null ? null : PaymentDecision.card(pick);
        } catch (Exception e) {
            return failed("collect-evidence-cost", e);
        }
    }

    /** Gift: which opponent is promised the gift. Forge's AI promised it to a random one. */
    @Override
    public PaymentDecision visit(CostPromiseGift cost) {
        try {
            if (!cost.canPay(ability, player, isEffect())) return null;
            PlayerCollection opps = cost.getPotentialPlayers(player, ability);
            if (opps.size() <= 1) return super.visit(cost);   // one opponent: no choice
            Player p = askPlayer(opps, "gift", "COST: to pay for " + costFor() + " you PROMISE A GIFT to an opponent. Choose which");
            return p == null ? null : PaymentDecision.players(Arrays.asList(p));
        } catch (Exception e) {
            return failed("gift-cost", e);
        }
    }

    /** "An opponent gains N life": which opponent, unless every opponent does. */
    @Override
    public PaymentDecision visit(CostGainLife cost) {
        try {
            List<Player> able = new ArrayList<>();
            for (Player o : cost.getPotentialTargets(player, ability)) if (o.canGainLife()) able.add(o);
            if (cost.getCntPlayers() == Integer.MAX_VALUE || able.size() <= 1) return super.visit(cost);
            Player p = askPlayer(new PlayerCollection(able), "gain-life", "COST: to pay for " + costFor()
                    + " an opponent GAINS LIFE. Choose which");
            return p == null ? null : PaymentDecision.players(Arrays.asList(p));
        } catch (Exception e) {
            return failed("gain-life-cost", e);
        }
    }

    /** Exile spells from the stack (Counterbalance-style costs): which ones. Forge's AI exiled every matching spell. */
    @Override
    public PaymentDecision visit(CostExileFromStack cost) {
        if ("All".equals(cost.getType())) return super.visit(cost);   // every matching spell: no choice
        try {
            List<SpellAbility> sas = new ArrayList<>();
            CardCollection cards = new CardCollection();
            for (SpellAbilityStackInstance si : source.getGame().getStack()) {
                SpellAbility sp = si.getSpellAbility().getRootAbility();
                Card c = si.getSourceCard();
                if (c.isValid(cost.getType().split(";"), source.getController(), source, sp) && sp.isSpell() && !cards.contains(c)) {
                    sas.add(sp); cards.add(c);
                }
            }
            final int amount = cost.getAbilityAmount(ability);
            if (amount <= 0 || cards.size() < amount) return super.visit(cost);
            if (cards.size() == amount) { forced(cards, "exile-from-stack"); return PaymentDecision.spellabilities(sas); }
            CardCollectionView pick = ask(cards, amount, "exile-from-stack", "COST: to pay for " + costFor()
                    + " you must EXILE " + amount + " of these spells from the stack. Choose which");
            if (pick == null) return null;
            List<SpellAbility> out = new ArrayList<>();
            for (Card c : pick) out.add(sas.get(cards.indexOf(c)));
            return PaymentDecision.spellabilities(out);
        } catch (Exception e) {
            return failed("exile-from-stack-cost", e);
        }
    }

    /** Put exiled cards into their owners' graveyards: which ones. */
    @Override
    public PaymentDecision visit(CostExiledMoveToGrave cost) {
        try {
            final int amount = cost.getAbilityAmount(ability);
            CardCollection list = new CardCollection(CardLists.getValidCards(player.getGame().getCardsIn(ZoneType.Exile),
                    cost.getType().split(";"), player, source, ability));
            return pickCards(list, amount, "exiled-to-graveyard", "put " + amount
                    + " of these exiled cards into their owner's graveyard");
        } catch (Exception e) {
            return failed("exiled-to-graveyard-cost", e);
        }
    }

    /** Exert other creatures: which ones (exerting the source itself is no choice). */
    @Override
    public PaymentDecision visit(CostExert cost) {
        if (cost.payCostFromSource()) return super.visit(cost);
        try {
            final int amount = cost.getAbilityAmount(ability);
            CardCollection list = new CardCollection(CardLists.getValidCards(player.getCardsIn(ZoneType.Battlefield),
                    cost.getType().split(";"), player, source, ability));
            return pickCards(list, amount, "exert", "EXERT " + amount
                    + " of these creatures (an exerted creature does not untap during your next untap step)");
        } catch (Exception e) {
            return failed("exert-cost", e);
        }
    }

    /** Enlist: which creature sits out to add its power. */
    @Override
    public PaymentDecision visit(CostEnlist cost) {
        try {
            CardCollection list = new CardCollection(CostEnlist.getCardsForEnlisting(player));
            return pickCards(list, 1, "enlist", "ENLIST one of these creatures (it taps, and adds its power"
                    + " to the attacking creature until end of turn)");
        } catch (Exception e) {
            return failed("enlist-cost", e);
        }
    }

    /** Forage: sacrifice a Food, or exile three cards from your graveyard; which, and which cards. A lost decision
     *  takes the first Food, else the first three graveyard cards. */
    @Override
    public PaymentDecision visit(CostForage cost) {
        try {
            CardCollection food = new CardCollection(CardLists.filter(player.getCardsIn(ZoneType.Battlefield),
                    CardPredicates.isType("Food"), CardPredicates.canBeSacrificedBy(ability, isEffect())));
            CardCollection gy = new CardCollection(CardLists.filter(player.getCardsIn(ZoneType.Graveyard),
                    CardPredicates.canExiledBy(ability, isEffect())));
            boolean byGy = gy.size() >= 3;
            if (food.isEmpty() && !byGy) return super.visit(cost);
            if (food.isEmpty() && gy.size() == 3) return forced(gy, "forage");
            if (food.size() == 1 && !byGy) return forced(food, "forage");
            CardCollection all = new CardCollection(food);
            if (byGy) all.addAll(gy);
            CardCollectionView pick = askValid(all, 1, Math.min(3, all.size()), "forage", "COST: to pay for " + costFor()
                    + " you must FORAGE: choose ONE Food you control to sacrifice, or THREE cards from your graveyard to exile",
                    p -> (p.size() == 1 && food.contains(p.get(0))) || (p.size() == 3 && p.stream().allMatch(gy::contains)),
                    "one Food, or three graveyard cards", () -> food.isEmpty() ? new CardCollection(gy.subList(0, 3))
                            : new CardCollection(food.get(0)));
            return pick == null ? null : PaymentDecision.card(pick);
        } catch (Exception e) {
            return failed("forage-cost", e);
        }
    }

    /** Gain control of permanents as a cost (give them to the payer): which ones. */
    @Override
    public PaymentDecision visit(CostGainControl cost) {
        if (cost.payCostFromSource()) return super.visit(cost);
        try {
            final int amount = cost.getAbilityAmount(ability);
            CardCollection list = new CardCollection(CardLists.filter(CardLists.getValidCards(
                    player.getGame().getCardsIn(ZoneType.Battlefield), cost.getType().split(";"), player, source, ability),
                    c -> c.canBeControlledBy(player)));
            return pickCards(list, amount, "gain-control", "GAIN CONTROL of " + amount + " of these permanents");
        } catch (Exception e) {
            return failed("gain-control-cost", e);
        }
    }

    /** Put cards from a zone on the library: which ones (from the same graveyard: all from one owner). */
    @Override
    public PaymentDecision visit(CostPutCardToLib cost) {
        if (cost.payCostFromSource()) return super.visit(cost);
        try {
            final int amount = cost.getAbilityAmount(ability);
            CardCollection valid = new CardCollection(CardLists.getValidCards(cost.isSameZone()
                    ? player.getGame().getCardsIn(cost.getFrom()) : player.getCardsIn(cost.getFrom()),
                    cost.getType().split(";"), player, source, ability));
            // From one player's graveyard: only owners with enough cards are offered (the engine's own filter).
            final CardCollection list = cost.isSameZone() ? ownersWithEnough(valid, amount) : valid;
            if (amount <= 0 || list.size() < amount) return super.visit(cost);
            if (list.size() == amount && !cost.isSameZone()) return forced(list, "put-to-library");
            String q = "COST: to pay for " + costFor() + " you must PUT " + amount + " of these cards from "
                    + cost.getFrom().name().toLowerCase() + " into the library" + (cost.isSameZone() ? " (all from one player's "
                    + cost.getFrom().name().toLowerCase() + ")" : "") + ". Choose which";
            CardCollectionView pick = askValid(list, amount, amount, "put-to-library", q,
                    p -> !cost.isSameZone() || oneOwner(p), "all from one player's " + cost.getFrom().name().toLowerCase(),
                    () -> firstOfOneOwner(list, amount));
            return pick == null ? null : PaymentDecision.card(pick);
        } catch (Exception e) {
            return failed("put-to-library-cost", e);
        }
    }

    /** Put a counter on a permanent (Blight too): which one. */
    @Override
    public PaymentDecision visit(CostPutCounter cost) {
        if (cost.payCostFromSource()) return super.visit(cost);
        try {
            CardCollection list = new CardCollection(CardLists.filter(CardLists.getValidCards(
                    player.getGame().getCardsIn(ZoneType.Battlefield), cost.getType().split(";"), player, source, ability),
                    CardPredicates.canReceiveCounters(cost.getCounter())));
            return pickCards(list, 1, "put-counter", "PUT " + cost.getAbilityAmount(ability) + " "
                    + cost.getCounter().getName() + " counter(s) on one of these permanents");
        } catch (Exception e) {
            return failed("put-counter-cost", e);
        }
    }

    /** Untap permanents as a cost: which ones. */
    @Override
    public PaymentDecision visit(CostUntapType cost) {
        try {
            final int amount = cost.getAbilityAmount(ability);
            CardCollection list = new CardCollection(CardLists.filter(CardLists.getValidCards(
                    player.getGame().getCardsIn(ZoneType.Battlefield), cost.getType().split(";"), player, source, ability),
                    c -> c.isTapped() && c.canUntap(null, false)
                            && (c.getCounters(CounterEnumType.STUN) == 0
                                || c.canRemoveCounters(CounterEnumType.STUN))));
            if (!cost.canUntapSource) list.remove(source);
            return pickCards(list, amount, "untap", "UNTAP " + amount + " of these tapped permanents");
        } catch (Exception e) {
            return failed("untap-cost", e);
        }
    }

    /** Unattach an Equipment or Aura: which one. Forge's AI took the first. */
    @Override
    public PaymentDecision visit(CostUnattach cost) {
        try {
            CardCollection list = new CardCollection(cost.findCardToUnattach(source, player, ability));
            return pickCards(list, 1, "unattach", "UNATTACH one of these");
        } catch (Exception e) {
            return failed("unattach-cost", e);
        }
    }

    /** Remove N counters from among permanents (Quilled Greatwurm's six from among creatures you control): which
     *  permanent, and which kind of counter where it has several, one counter at a time. When every counter there is
     *  must go there is no choice. */
    @Override
    public PaymentDecision visit(CostRemoveAnyCounter cost) {
        try {
            CardCollection list = cost.payCostFromSource() ? new CardCollection(source)
                    : new CardCollection(CardLists.getValidCards(player.getCardsIn(ZoneType.Battlefield),
                    cost.getType().split(";"), player, source, ability));
            return removeCounters(list, cost.getAbilityAmount(ability), cost.counter);
        } catch (Exception e) {
            return failed("remove-counters-cost", e);
        }
    }

    /** "Remove all counters of a kind from the card that granted this" (Hankyu): no choice. Forge's AI class counts
     *  "All" on the ability's host (the equipped creature), so it removed none; Forge's human path counts them on
     *  the granting card. With none there the engine still calls the cost payable ("all" of none) and offers the
     *  ability, so the seat pays it with nothing removed: a refusal was an offered play that never paid. */
    private PaymentDecision allFromOriginalHost(CostRemoveCounter cost) {
        Card host = ability.getOriginalHost();
        if (host == null) return null;
        GameEntityCounterTable table = new GameEntityCounterTable();
        int n = host.getCounters(cost.counter);
        if (n > 0) table.put(null, host, cost.counter, n);
        return PaymentDecision.counters(table);
    }

    /** Remove N counters of a kind from one permanent that is not the source: which permanent. */
    @Override
    public PaymentDecision visit(CostRemoveCounter cost) {
        if ("OriginalHost".equals(cost.getType()) && "All".equals(cost.getAmount()) && cost.counter != null)
            return allFromOriginalHost(cost);
        if (cost.payCostFromSource() || "OriginalHost".equals(cost.getType()) || "All".equals(cost.getAmount())
                || cost.counter == null) return super.visit(cost);
        try {
            final int c = cost.getAbilityAmount(ability);
            CardCollection list = new CardCollection(CardLists.filter(CardLists.getValidCards(player.getCardsIn(cost.zone),
                    cost.getType().split(";"), player, source, ability), x -> x.getCounters(cost.counter) >= c));
            if (c <= 0 || list.size() <= 1) return super.visit(cost);
            CardCollectionView pick = ask(list, 1, "remove-counters", "COST: to pay for " + costFor() + " you must REMOVE "
                    + c + " " + cost.counter.getName() + " counter(s) from one of these. Choose which");
            if (pick == null) return null;
            GameEntityCounterTable t = new GameEntityCounterTable();
            t.put(null, pick.get(0), cost.counter, c);
            return PaymentDecision.counters(t);
        } catch (Exception e) {
            return failed("remove-counters-cost", e);
        }
    }

    /** A route of the seat's that threw: the part is not paid (the play is not made), logged and counted as a lost
     *  decision. Never Forge's AI (review M2: the catch handed the choice to {@code super.visit}). */
    private PaymentDecision failed(String kind, Exception e) {
        PlayerControllerLLM seat = seat();
        if (seat != null) seat.costDecisionDefault(kind + "(err:" + e.getClass().getSimpleName() + ")->not paid");
        return null;
    }

    /** Exile cards with total mana value N or more (or exactly N): The Capitoline Triad. Forge's AI took the lowest
     *  mana values first, with no ask. */
    private PaymentDecision exileByTotal(CostExile cost) {
        try {
            String type = cost.getType();
            boolean ge = type.contains("+withTotalCMCGE");
            String key = ge ? "withTotalCMCGE" : "withTotalCMCEQ";
            String totalM = type.split(key)[1];
            type = type.replace("+" + key + totalM, "");
            final int total = AbilityUtils.calculateAmount(source, totalM, ability);
            String amt = cost.getAmount().split("\\+")[0];
            final int min = amt.matches("\\d+") ? Integer.parseInt(amt) : 1;
            CardCollection list = new CardCollection(CardLists.filter(CardLists.getValidCards(cost.zoneRestriction != 1
                    ? player.getGame().getCardsIn(cost.getFrom()) : player.getCardsIn(cost.getFrom()), type.split(";"),
                    player, source, ability), CardPredicates.canExiledBy(ability, isEffect())));
            Predicate<CardCollectionView> ok = p -> p.size() >= min
                    && (ge ? CardLists.getTotalCMC(new CardCollection(p)) >= total : CardLists.getTotalCMC(new CardCollection(p)) == total);
            if (list.size() < min || (ge && CardLists.getTotalCMC(list) < total)) return null;
            CardCollectionView pick = askValid(list, min, list.size(), "exile", "COST: to pay for " + costFor()
                    + " you must EXILE cards from " + zonesInWords(cost.getFrom()) + " with total mana value "
                    + (ge ? total + " or more" : "exactly " + total) + ". Choose which", ok,
                    "their total mana value must be " + (ge ? total + " or more" : "exactly " + total), () -> {
                        CardCollection byMv = new CardCollection(list);
                        byMv.sort((a, b) -> Integer.compare(b.getCMC(), a.getCMC()));
                        CardCollection out = new CardCollection();
                        for (Card c : byMv) { if (ok.test(out)) break; out.add(c); }
                        return out;
                    });
            return pick == null ? null : PaymentDecision.card(pick);
        } catch (Exception e) { return failed("exile-cost", e); }
    }

    /** Exile the top N cards of a type from a graveyard: no choice; Forge's AI class declined it (null), so the play
     *  could never be paid. Paid as Forge's human path pays it. */
    private PaymentDecision exileFromTopGrave(CostExile cost) {
        try {
            final int c = cost.getAbilityAmount(ability);
            CardCollection list = new CardCollection(CardLists.filter(CardLists.getValidCards(player.getCardsIn(cost.getFrom()),
                    cost.getType().replace("+FromTopGrave", "").replace("FromTopGrave", "").split(";"), player, source, ability),
                    CardPredicates.canExiledBy(ability, isEffect())));
            if (list.size() < c) return null;
            Collections.reverse(list);
            return PaymentDecision.card(new CardCollection(list.subList(0, c)));
        } catch (Exception e) { return failed("exile-cost", e); }
    }

    /** Exile N cards from one player's graveyard (ExileSameGrave): which, all from one owner. Forge's AI class
     *  declined it (null), so the play could never be paid. */
    private PaymentDecision exileFromOneZone(CostExile cost) {
        try {
            final int c = cost.getAbilityAmount(ability);
            CardCollection list = new CardCollection(CardLists.filter(CardLists.getValidCards(player.getGame().getCardsIn(cost.getFrom()),
                    cost.getType().split(";"), player, source, ability), CardPredicates.canExiledBy(ability, isEffect())));
            list = ownersWithEnough(list, c);
            if (c <= 0) return PaymentDecision.number(0);
            if (list.size() < c) return null;
            CardCollection l = list;
            CardCollectionView pick = askValid(list, c, c, "exile", "COST: to pay for " + costFor() + " you must EXILE " + c
                    + " of these cards, all from one player's " + zonesInWords(cost.getFrom()) + ". Choose which",
                    LlmCostDecision::oneOwner, "all from one player's " + zonesInWords(cost.getFrom()), () -> firstOfOneOwner(l, c));
            return pick == null ? null : PaymentDecision.card(pick);
        } catch (Exception e) { return failed("exile-cost", e); }
    }

    /** Discard N cards with the same name (Sphinx of the Chimes: Forge's AI class declined it) or with different names
     *  (Ormos: Forge's AI picked). Which cards is the seat's. */
    private PaymentDecision discardByNames(CostDiscard cost) {
        try {
            boolean same = cost.getType().contains("WithSameName");
            String type = cost.getType().replace("+WithSameName", "").replace("+WithDifferentNames", "");
            final int c = cost.getAbilityAmount(ability);
            CardCollection hand = new CardCollection(CardLists.getValidCards(player.getCardsIn(ZoneType.Hand),
                    type.split(";"), player, source, ability));
            if (same) {
                CardCollection h = hand;
                hand = new CardCollection(CardLists.filter(h, x -> h.stream().anyMatch(o -> o != x && o.getName().equals(x.getName()))));
            }
            if (c <= 0) return PaymentDecision.number(0);
            Predicate<CardCollectionView> ok = same
                    ? p -> p.stream().allMatch(x -> x.getName().equals(p.get(0).getName()))
                    : p -> p.stream().map(Card::getName).distinct().count() == p.size();
            CardCollection h = hand;
            Supplier<CardCollection> legal = () -> {
                CardCollection out = new CardCollection();
                for (Card a : h) {
                    out.clear();
                    for (Card o : h) if (out.size() < c && (same ? o.getName().equals(a.getName()) : out.stream().noneMatch(x -> x.getName().equals(o.getName())))) out.add(o);
                    if (out.size() == c) return out;
                }
                return null;
            };
            if (legal.get() == null) return null;
            CardCollectionView pick = askValid(hand, c, c, "discard", "COST: to pay for " + costFor() + " you must DISCARD " + c
                    + " of these cards, " + (same ? "all with the same name" : "each with a different name") + ". Choose which",
                    ok, same ? "they must have the same name" : "their names must all differ", legal);
            return pick == null ? null : PaymentDecision.card(pick);
        } catch (Exception e) { return failed("discard-cost", e); }
    }

    private static boolean oneOwner(CardCollectionView p) {
        return p.stream().allMatch(c -> c.getOwner() == p.get(0).getOwner());
    }

    /** The cards of {@code list} whose owner has at least {@code c} of them (the engine's own filter, CostPutCardToLib
     *  and HumanCostDecision's exile from the same zone). */
    private CardCollection ownersWithEnough(CardCollection list, int c) {
        CardCollection out = new CardCollection();
        for (Player o : player.getGame().getPlayers()) {
            CardCollection own = new CardCollection(CardLists.filter(list, x -> x.getOwner() == o));
            if (own.size() >= c) out.addAll(own);
        }
        return out;
    }

    private static CardCollection firstOfOneOwner(CardCollection list, int c) {
        for (Card a : list) {
            CardCollection own = new CardCollection(CardLists.filter(list, x -> x.getOwner() == a.getOwner()));
            if (own.size() >= c) return new CardCollection(own.subList(0, c));
        }
        return null;
    }

    /** Removes {@code n} counters (of {@code kind}, or any kind when null) from among {@code list}, asking per counter
     *  where there is a choice. Null when there are not enough, or the seat cancelled. */
    private PaymentDecision removeCounters(CardCollection list, int n, CounterType kind) {
        Map<Card, Multiset<CounterType>> left = new LinkedHashMap<>();
        int total = 0;
        for (Card c : list) {
            Multiset<CounterType> m = HashMultiset.create();
            for (Multiset.Entry<CounterType> e : c.getCounters().entrySet())
                if ((kind == null || kind.equals(e.getElement())) && c.canRemoveCounters(e.getElement())) m.add(e.getElement(), e.getCount());
            if (!m.isEmpty()) { left.put(c, m); total += m.size(); }
        }
        if (n <= 0 || total < n) return null;
        GameEntityCounterTable t = new GameEntityCounterTable();
        if (total == n) {
            for (Map.Entry<Card, Multiset<CounterType>> e : left.entrySet())
                for (Multiset.Entry<CounterType> k : e.getValue().entrySet()) t.put(null, e.getKey(), k.getElement(), k.getCount());
            PlayerControllerLLM seat = seat();
            if (seat != null) seat.costDecisionDefault("remove-counters-cost(forced-only-legal)->" + n);
            return PaymentDecision.counters(t);
        }
        for (int i = 0; i < n; i++) {
            CardCollection holders = new CardCollection();
            for (Map.Entry<Card, Multiset<CounterType>> e : left.entrySet())
                if (!e.getValue().isEmpty()) holders.add(e.getKey());
            Card from = holders.get(0);
            if (holders.size() > 1) {
                CardCollectionView pick = ask(holders, 1, "remove-counters", "COST: to pay for " + costFor() + " you must REMOVE "
                        + n + " counters; counter " + (i + 1) + " of " + n + ": from which of these. Choose which");
                if (pick == null) return null;
                from = pick.get(0);
            }
            List<CounterType> kinds = new ArrayList<>(left.get(from).elementSet());
            kinds.sort(Comparator.comparing(CounterType::getName));
            CounterType k = kinds.get(0);
            if (kinds.size() > 1) {
                List<String> names = new ArrayList<>();
                for (CounterType kt : kinds) names.add(kt.getName() + " counter");
                Integer chosen = askOption("remove-counters", "COST: to pay for " + costFor()
                        + ", which kind of counter to REMOVE from " + from.getName(), names);
                if (cancelled) return null;
                // A lost kind cancels a play not yet made; an effect's payment takes the first kind, recorded.
                if (chosen == null && mayCancel()) return notPaid("remove-counters-cost(lost)->cancel play");
                if (chosen == null && seat() != null) seat().costDecisionDefault("remove-counters-cost(lost)->first kind");
                if (chosen != null) k = kinds.get(chosen);
            }
            left.get(from).remove(k);
            t.put(null, from, k, 1);
        }
        return PaymentDecision.counters(t);
    }

    /** Exactly {@code amount} of {@code list}: none to pay is a zero, too few is unpayable, exactly enough is forced. */
    private PaymentDecision pickCards(CardCollection list, int amount, String kind, String what) {
        if (amount <= 0) return PaymentDecision.number(0);
        if (list.size() < amount) return null;   // not payable: the engine checked canPay before asking
        if (list.size() == amount) return forced(list, kind);
        CardCollectionView pick = ask(list, amount, kind, "COST: to pay for " + costFor() + " you must " + what + ". Choose which");
        return pick == null ? null : PaymentDecision.card(pick);
    }

    /** Asks for between {@code min} and {@code max} of {@code list}; a pick that breaks {@code ok} is asked once more with
     *  the rule, and a second miss takes {@code fallback}'s set, recorded as a lost decision's default. Null when the
     *  seat cancelled or no legal set exists. */
    private CardCollectionView askValid(CardCollection list, int min, int max, String kind, String question,
            Predicate<CardCollectionView> ok, String rule,
            Supplier<CardCollection> fallback) {
        PlayerControllerLLM seat = seat();
        for (int attempt = 0; attempt < 2; attempt++) {
            offer();
            CardCollectionView pick = player.getController().chooseCardsForEffect(list, ability,
                    attempt == 0 ? question : question + " (" + rule + "; the cards you chose do not)", min, max, false, null);
            if (tookCancel() || lostCancel()) return null;
            if (pick != null && pick.size() >= min && ok.test(pick)) return pick;
            if (seat == null || seat.zeroModelArm()) break;
        }
        // A play not committed yet (a cast or activation the seat chose, not an effect) is not paid, as crew does: the
        // seat chooses again from the menu. An effect's cost, or a mana ability's inside a payment, takes a fixed
        // legal set (review M5).
        if (mayCancel()) { notPaid(kind + "-cost(lost)->not paid"); return null; }
        CardCollection d = fallback.get();
        if (d == null || !ok.test(d)) { if (seat != null) seat.costDecisionDefault(kind + "-cost(lost)->not paid"); return null; }
        if (seat != null) seat.costDecisionDefault(kind + "-cost(lost)->default " + d.size());
        return d;
    }

    /** One of {@code players}, asked as a cost (CANCEL offered while the play is not committed); a lost decision is
     *  not paid on a play not yet committed, else takes the first, recorded. */
    private Player askPlayer(PlayerCollection players, String kind, String question) {
        List<String> labels = new ArrayList<>();
        for (Player p : players) labels.add((p.isOpponentOf(player) ? "opponent (" : "player (") + p.getName() + ")");
        Integer i = askOption(kind, question, labels);
        if (cancelled) return null;
        if (i != null) return players.get(i);
        PlayerControllerLLM seat = seat();
        if (mayCancel()) { notPaid(kind + "-cost(lost)->not paid"); return null; }
        if (seat != null) seat.costDecisionDefault(kind + "-cost(lost)->first");
        return players.get(0);
    }

    /** One of {@code labels} through the seat's cost ask, CANCEL offered when this payment may still be cancelled; null
     *  for a lost decision or a cancel ({@link #cancelled} says which). The engine's own entity hooks carry no cancel. */
    private Integer askOption(String kind, String question, List<String> labels) {
        PlayerControllerLLM seat = seat();
        if (seat == null) return 0;
        offer();
        Integer i = seat.askCostOption(kind, question, labels, ability);
        tookCancel();
        return cancelled ? null : i;
    }

    /** The zones a cost takes cards from, in words: "graveyard", "graveyard or hand", "graveyard,
     *  hand or library" (issue #109: the Java list "[graveyard, hand]" was printed). */
    static String zonesInWords(List<ZoneType> zones) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < zones.size(); i++) {
            if (i > 0) b.append(i == zones.size() - 1 ? " or " : ", ");
            b.append(zones.get(i).name().toLowerCase());
        }
        return b.toString();
    }

    /** Which cards a discard cost discards (Survival of the Fittest: "Discard a creature card").
     *  Forge's AI picks with getCardsToDiscard. Shapes with no choice in them (the last drawn card, the
     *  source itself, the whole hand, at random) stay the engine's; same or different names are the seat's. */
    @Override
    public PaymentDecision visit(CostDiscard cost) {
        String type = cost.getType();
        if (cost.payCostFromSource() || "LastDrawn".equals(type) || "Hand".equals(type) || "Random".equals(type)) {
            return super.visit(cost);
        }
        if (type.contains("WithSameName") || type.contains("+WithDifferentNames")) return discardByNames(cost);
        CardCollection candidates = null;
        int need = 0;
        try {
            final int amount = cost.getAbilityAmount(ability);
            CardCollection typeList = CardLists.getValidCards(player.getCardsIn(ZoneType.Hand),
                    type.split(";"), source.getController(), source, ability);
            if (amount <= 0 || typeList.size() < amount) return super.visit(cost); // nothing to choose
            if (typeList.size() == amount) return forced(typeList, "discard");
            candidates = typeList;
            need = amount;
            CardCollectionView pick = ask(typeList, amount, "discard", "COST: to pay for " + costFor()
                    + " you must DISCARD " + amount + " of these cards from your hand. Choose which");
            return pick == null ? null : PaymentDecision.card(pick);   // null: the seat cancelled
        } catch (Exception e) {
            if (candidates != null) return firstLegal(candidates, need, "discard", e.getClass().getSimpleName());
            return failed("discard-cost", e);
        }
    }

    /** Which permanent a return-to-hand cost bounces (Daze returns an Island, Gush two). Forge's AI
     *  takes the lowest-power one, so between a tapped and an untapped Island it decides whether the
     *  seat still has mana this turn (runs/loop/g09, Daze). Candidates are
     *  {@code ComputerUtil.chooseReturnType}'s. */
    @Override
    public PaymentDecision visit(CostReturn cost) {
        if (cost.payCostFromSource()) return super.visit(cost);
        CardCollection candidates = null;
        int need = 0;
        try {
            final int amount = cost.getAbilityAmount(ability);
            CardCollection typeList = CardLists.getValidCards(player.getCardsIn(ZoneType.Battlefield),
                    cost.getType().split(";"), source.getController(), source, ability);
            if (amount <= 0 || typeList.size() < amount) return super.visit(cost); // nothing to choose
            if (typeList.size() == amount) return forced(typeList, "return");
            candidates = typeList;
            need = amount;

            CardCollectionView pick = ask(typeList, amount, "return", "COST: to pay for " + costFor()
                    + " you must RETURN " + amount
                    + " of these permanents to your hand. They leave the battlefield now, as the cost is paid. Choose which");
            return pick == null ? null : PaymentDecision.card(pick);   // null: the seat cancelled
        } catch (Exception e) {
            if (candidates != null) return firstLegal(candidates, need, "return", e.getClass().getSimpleName());
            return failed("return-cost", e);
        }
    }

    /** Which permanents a tap-type cost taps (Glare of Subdual and Opposition tap a creature to tap
     *  something). Forge's AI taps the lowest-power ones, so it decides which creatures stay up to
     *  attack or block. Candidates are {@code ComputerUtil.chooseTapType}'s, less its Station power
     *  filter (a heuristic: tapping a 0-power creature is legal); crewing (total power) and
     *  creature-type sharing stay the engine's, as does a pick with no choice. A MANA ability's tap
     *  cost (Heritage Druid) reaches this class only through the seat's
     *  {@code PlayerControllerLLM.payManaCost}, which activates it before the engine's payment does.
     */
    @Override
    public PaymentDecision visit(CostTapType cost) {
        String shape = cost.getType();
        // "Tap <the card that granted this>" (Fishing Pole's equipped creature): no choice, that card when it can tap,
        // as Forge's human path pays it. Forge's AI class has no such case and refused it, so the offered play failed
        // to pay (390 times in one sweep game). Reserved for a later tap part; a granting card that this payment's
        // mana plan taps is refused, since the mana is paid first and the tap part would then tap nothing.
        if ("OriginalHost".equals(shape)) {
            Card host = ability.getOriginalHost();
            return host == null || !host.canTap() || tapped.contains(host) || manaSources().contains(host)
                    ? null : reserve(new CardCollection(host));
        }
        if (shape.contains("+withTotalPowerGE") || shape.contains(".sharesCreatureTypeWith")) {
            PaymentDecision d = tapByPowerOrType(cost, shape);
            if (d != null || cancelled || lostCancel()) return d;   // a lost answer: not the engine's tap
        }
        CardCollection candidates = null;
        int need = 0;
        try {
            final int amount = cost.getAbilityAmount(ability);
            CardCollection typeList = tapCandidates(cost);
            candidates = typeList;
            need = amount;
            if (typeList == null || amount <= 0 || typeList.size() < amount) return engineTap(cost);
            // Exactly enough: no choice, but the pick is still this list. The engine's own pick excludes a
            // reserve read when it was built, not the one just refreshed, so it could name the mana
            // creature this payment taps (Llanowar Elves feeding a Signet): one tap for two jobs.
            if (typeList.size() == amount) return reserve(typeList);

            CardCollectionView pick = ask(typeList, amount, "tap", "COST: to pay for " + costFor()
                    + (manaFor == null ? "" : " (making mana for " + manaFor + ")") + " you must TAP " + amount
                    + " of these untapped permanents. A tapped creature cannot attack or block until it untaps. Choose which");
            if (pick != null) return reserve(pick);
            if (cancelled || lostCancel()) return null;
        } catch (Exception e) {
            if (candidates != null && candidates.size() >= need && need > 0)
                return reserve(new CardCollection(candidates.subList(0, need)));
            // Not paid, with the fixed-fallback log: Forge's AI chose nothing here, so no ai= count. Before, the
            // engine's pick ran again outside the catch and threw out of the payment (g-fz12).
            return notPaid("visitTapType", e);
        }
        return engineTap(cost);
    }

    /** The tap part's pick. It is also held for this ability's own mana payment (issue #111): the
     *  candidates leave out what a TEST payment taps, but the real payment can differ (it prepays a
     *  filter such as a Signet from a mana creature the test never used), and tapping a card the tap
     *  part named makes the tap a no-op. Held, the payment finds another source or fails. */
    private PaymentDecision reserve(CardCollectionView pick) {
        tapped.addAll(pick);
        PlayerControllerLLM seat = seat();
        if (seat != null && manaFor == null) seat.holdForTapPart(ability, pick);
        return PaymentDecision.card(pick);
    }

    /** The permanents this tap part may take, or null for a shape with its own pick: crewing (total
     *  power), creature-type sharing and the granting card (OriginalHost, no choice). */
    private CardCollection tapCandidates(CostTapType cost) {
        String type = cost.getType();
        if (type.contains("+withTotalPowerGE") || type.contains("sharesCreatureTypeWith")
                || "OriginalHost".equals(type)) return null;
        CardCollection all = new CardCollection(player.getCardsIn(ZoneType.Battlefield));
        all.removeAll(tapped);
        all.removeAll(manaSources());
        CardCollection typeList = CardLists.getValidCards(all, type.split(";"), source.getController(), source, ability);
        typeList = CardLists.filter(typeList, CardPredicates.CAN_TAP);
        if (!cost.canTapSource) typeList.remove(source);
        // No power filter for Station: Forge's AI skips 0-power creatures (ComputerUtil.chooseTapType), but the
        // engine (CostTapType.canPay, the human path) accepts them, adding 0 counters. Filtered, the choice was
        // hidden, and with only a 0-power creature the list was empty and Forge's AI threw (sweep fz10, g-fz12).
        return typeList;
    }

    /** Whether paying {@code cost} leaves a choice of which permanents to tap. */
    boolean hasTapChoice(CostTapType cost) {
        CardCollection typeList = tapCandidates(cost);
        return typeList != null && typeList.size() > cost.getAbilityAmount(ability);
    }

    /** The permanents this ability's own mana payment will tap. The mana part is paid before the tap
     *  part, and tapping a tapped card is a silent no-op, so offering one would let the cost go unpaid.
     *  AiCostDecision reads PAYS_TAP_COST as it stands, but the seat test-pays many other abilities
     *  while building its menu, so that set belongs to whichever was last; a test payment of THIS
     *  ability refreshes it first. It test-pays even when the printed cost has no mana part: a raise
     *  (Suppression Field: {2} more) gives it one, and the test payment computes the cost with raises
     *  (issue #110); with no mana to pay, the refreshed set is empty. */
    private Set<Card> manaSources() {
        PlayerControllerLLM.seatCanPay(ability, player, 0, isEffect());
        Set<Card> reserved = AiCardMemory.getMemorySet(player, AiCardMemory.MemorySet.PAYS_TAP_COST);
        return reserved == null ? Collections.emptySet() : reserved;
    }

    /** Crew and other "tap creatures with total power N or more", and "tap two creatures that share a creature type"
     *  (Weight of Conscience): which creatures, the seat's. Left to the engine, Forge's AI chose, and for crew it would
     *  not tap a creature it valued above the vehicle. A pick short of the power, or a pair sharing no type, takes a
     *  fixed legal set, recorded: the largest powers first, or the first pair that shares a type. Null when the cost
     *  cannot be paid this way (the engine's answer then stands). */
    private PaymentDecision tapByPowerOrType(CostTapType cost, String shape) {
        boolean power = shape.contains("+withTotalPowerGE");
        String type = shape;
        int need = 0;
        if (power) {
            String n = shape.split("withTotalPowerGE")[1];
            need = Integer.parseInt(n);
            type = shape.replace("+withTotalPowerGE" + n, "");
        } else type = shape.replace(".sharesCreatureTypeWith", "");
        CardCollection all = new CardCollection(player.getCardsIn(ZoneType.Battlefield));
        all.removeAll(tapped);
        CardCollection list = CardLists.getValidCards(all, type.split(";"), source.getController(), source, ability);
        if (!cost.canTapSource) list.remove(source);
        list = CardLists.filter(list, ability.isCrew() ? CardPredicates.CAN_CREW : CardPredicates.CAN_TAP);
        if (power) {
            if (CardLists.getTotalPower(list, ability) < need) return null;
            offer();
            CardCollectionView pick = player.getController().chooseCardsForEffect(list, ability, "COST: to pay for "
                    + costFor() + " you must TAP untapped creatures with total power " + need + " or more."
                    + " A tapped creature cannot attack or block until it untaps. Choose which", 1, list.size(), false, null);
            // A lost answer cancelled the play (its one LOST row is written): not asked again (second review of
            // 2026-12-20, item 1: it was re-asked, and an answered re-ask paid a play with a LOST row standing).
            if (tookCancel() || lostCancel()) return null;
            if (pick != null && CardLists.getTotalPower(new CardCollection(pick), ability) >= need) return reserve(pick);
            // Short of the power: asked once more with the reason, then the cost is not paid (the play is not made). The
            // harness tapped "the largest powers first" for the seat, with no reason given (critique A22).
            PlayerControllerLLM seat = seat();
            if (seat == null || seat.zeroModelArm()) {   // a preview's copy and the floor/random arms keep their fixed fill
                CardCollection byPower = new CardCollection(list);
                byPower.sort((a, b) -> Integer.compare(b.getNetPower(), a.getNetPower()));
                CardCollection out = new CardCollection();
                for (Card c : byPower) { if (CardLists.getTotalPower(out, ability) >= need) break; out.add(c); }
                if (seat != null) seat.costDecisionDefault("tap-cost(power short)->largest " + out.size());
                return reserve(out);
            }
            if (pick != null) {
                offer();
                pick = player.getController().chooseCardsForEffect(list, ability, "COST: to pay for " + costFor()
                        + " you must TAP untapped creatures with total power " + need + " or more; the ones you chose have "
                        + CardLists.getTotalPower(new CardCollection(pick), ability) + ". Choose again", 1, list.size(), false, null);
                if (tookCancel() || lostCancel()) return null;
                if (pick != null && CardLists.getTotalPower(new CardCollection(pick), ability) >= need) return reserve(pick);
            }
            seat.costDecisionDefault("tap-cost(power short)->not paid");
            return null;
        }
        int amount = cost.getAbilityAmount(ability);
        final CardCollection able = list;
        CardCollection sharing = CardLists.filter(able, c -> CardLists.count(able, CardPredicates.sharesCreatureTypeWith(c)) > 1);
        if (sharing.size() < amount) return null;
        CardCollectionView pick = ask(sharing, amount, "tap", "COST: to pay for " + costFor() + " you must TAP "
                + amount + " untapped creatures that share a creature type. Choose which");
        if (pick == null) return null;
        boolean ok = true;
        for (Card c : pick) for (Card o : pick) if (c != o && !CardPredicates.sharesCreatureTypeWith(o).test(c)) ok = false;
        if (ok) return reserve(pick);
        for (Card a : sharing) {
            CardCollection pair = new CardCollection(CardLists.filter(sharing, CardPredicates.sharesCreatureTypeWith(a)));
            if (pair.size() >= amount) {
                PlayerControllerLLM seat = seat();
                if (seat != null) seat.costDecisionDefault("tap-cost(no shared type)->first sharing set");
                return reserve(new CardCollection(pair.subList(0, amount)));
            }
        }
        return null;
    }

    /** The engine's own pick, kept in {@code tapped}: the parent's exclusion set is private, so without
     *  this a later tap part could name a card an earlier one already took. */
    private PaymentDecision engineTap(CostTapType cost) {
        // Forge's AI indexing an empty list (g-fz12): the payment fails, the game goes on
        PaymentDecision d = orNotPaid("engineTap", () -> super.visit(cost));
        if (d != null && d.cards != null) tapped.addAll(d.cards);
        return d;
    }

    /** {@code pick}'s decision, or null (not paid) when it throws: the throw is recorded as a swallow, which the
     *  scanners count as a defect line, and as the fixed fallback's auto count (Forge's AI chose nothing: no ai=). */
    PaymentDecision orNotPaid(String site, java.util.function.Supplier<PaymentDecision> pick) {
        try {
            return pick.get();
        } catch (RuntimeException e) {
            return notPaid(site, e);
        }
    }

    private PaymentDecision notPaid(String site, Exception e) {
        Swallow.note("LlmCostDecision." + site + "#r1", e);
        PlayerControllerLLM seat = seat();
        if (seat != null) seat.costDecisionDefault("tap-cost(" + e.getClass().getSimpleName() + ")->not paid");
        return null;
    }

    /** Asks the seat for exactly {@code amount} of {@code typeList}. A short pick takes the first legal
     *  cards, recorded as a fixed fallback; null only when the seat cancelled. */
    private CardCollectionView ask(CardCollection typeList, int amount, String kind, String question) {
        offer();
        CardCollectionView pick = player.getController().chooseCardsForEffect(typeList, ability, question,
                amount, amount, false, null);
        if (tookCancel() || lostCancel()) return null;
        if (pick != null && pick.size() == amount) return pick;
        // A short pick of a play not yet made cancels it, as a lost one does (review of 2026-12-20, item 3).
        if (mayCancel()) { notPaid(kind + "-cost(short)->cancel play"); return null; }
        return firstLegal(typeList, amount, kind, kind + " pick of " + (pick == null ? 0 : pick.size())).cards;
    }

    /** Exactly as many candidates as the cost takes: they are the payment. Left to Forge's AI, the pick could be
     *  refused (it declines to exile a permanent it values: Braided Net's craft with Altar of the Wretched the
     *  only other artifact failed to pay, and was chosen again 999 times in the keyword gauntlet). */
    private PaymentDecision forced(CardCollection candidates, String kind) {
        PlayerControllerLLM seat = seat();
        if (seat != null) seat.costDecisionDefault(kind + "-cost(forced-only-legal)->" + candidates.size());
        return PaymentDecision.card(candidates);
    }

    /** The first {@code amount} legal candidates, recorded as a fixed fallback: never Forge's AI. */
    private PaymentDecision firstLegal(CardCollection candidates, int amount, String kind, String why) {
        CardCollection pick = new CardCollection(candidates.subList(0, Math.min(amount, candidates.size())));
        PlayerControllerLLM seat = seat();
        if (seat != null) seat.costDecisionDefault(kind + "-cost(" + why + ")->first " + pick.size());
        return PaymentDecision.card(pick);
    }

    /** Offers "cancel" on the ask about to be made, when this payment may still be cancelled. A mana
     *  ability's tap part ({@link #forPayment}) is paid while the parent payment is under way, so it
     *  never offers it. */
    private void offer() {
        PlayerControllerLLM seat = seat();
        if (seat != null) { seat.offerCostCancel = cancellable && manaFor == null && !isEffect(); seat.costCancelled = false; }
    }

    /** Whether the ask just made was answered "cancel"; it stays recorded on this decision. */
    private boolean tookCancel() {
        PlayerControllerLLM seat = seat();
        if (seat != null) seat.offerCostCancel = false;
        if (seat != null && seat.costCancelled) cancelled = true;
        return cancelled;
    }

    /** What the cost is paid for: the ability as the seat's other asks name it (its handle and text), not the card's
     *  name, which does not tell two abilities or two copies apart (critique P39). */
    private String costFor() {
        PlayerControllerLLM seat = seat();
        try { if (seat != null && ability != null) return seat.labelOf(ability); } catch (RuntimeException ignore) { Swallow.note("LlmCostDecision.costFor#1", ignore); }
        return source.getName();
    }

    private PlayerControllerLLM seat() {
        return player.getController() instanceof PlayerControllerLLM
                ? (PlayerControllerLLM) player.getController() : null;
    }
}
