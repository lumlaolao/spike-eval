package forge.spike;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.google.common.eventbus.Subscribe;

import forge.StaticData;
import forge.card.CardStateName;
import forge.card.MagicColor;
import forge.game.Game;
import forge.game.GameEntity;
import forge.game.GameLogEntry;
import forge.game.GameLogEntryType;
import forge.game.GameObject;
import forge.game.card.Card;
import forge.game.card.CardView;
import forge.game.card.CounterEnumType;
import forge.game.card.CounterType;
import forge.game.combat.Combat;
import forge.game.event.GameEventCardChangeZone;
import forge.game.event.GameEventLandPlayed;
import forge.game.event.GameEventShuffle;
import forge.game.event.GameEventSpellAbilityCast;
import forge.game.keyword.Keyword;
import forge.game.keyword.KeywordInterface;
import forge.game.phase.PhaseHandler;
import forge.game.phase.PhaseType;
import forge.game.player.Player;
import forge.game.player.PlayerView;
import forge.game.spellability.SpellAbility;
import forge.game.spellability.SpellAbilityStackInstance;
import forge.game.spellability.TargetChoices;
import forge.game.zone.Zone;
import forge.game.zone.ZoneType;
import forge.game.zone.ZoneView;
import forge.item.PaperCard;


/**
 * One seat's window onto the game, built from what that seat may legally see.
 *
 * Everything the faithful observation profile shows a model passes through this class: the current
 * state, candidate labels, the stack, combat, the seat-captured narration stream, private reveals, and
 * the INSPECT tool. It is constructed per controller and never shared across seats.
 *
 * VISIBILITY RULE. A card's identity is shown when (a) its zone is visible to the viewer (public zones;
 * the viewer's own hand) and (b) its face is visible (face-up, or face-down with permission via the
 * engine's own mayLook/controller rules, the same predicate the Forge GUI uses). Candidates the engine
 * explicitly presents (a revealed hand for Thoughtseize, a searched library) skip rule (a) but never
 * rule (b): an opponent's morph offered as a target stays "face-down Creature 2/2".
 *
 * HANDLES. Objects are named {@code @N} with a viewer-local counter assigned on first sight. Handles
 * never derive from engine ids or timestamps, which are allocated in deck order and would let a model
 * correlate objects across hidden shuffles. A zone change makes a new rules object and therefore a
 * new handle; the old handle is quoted as {@code (was @k)} only when the object's whole path since the
 * viewer last saw it ran through zones the viewer can see. A card that passes through an opponent's
 * hand or any library is a fresh, unlinked object when it reappears.
 *
 * NARRATION. The engine log is captured into a per-seat stream at observation time. Hidden names are
 * redacted by OBJECT, not by a name dictionary: the engine formats a card reference as {@code Name (id)},
 * so every id that resolves to an object this viewer may not know loses its name and its id together
 * ("a face-down card"), while an id that resolves to a visible object maps to that object's handle. A
 * public card that merely shares a hidden card's name is never erased, and a hidden name is never
 * substituted out of a message that does not name the hidden object. Private reveals delivered to this
 * seat are appended to the same stream, so every seat-visible fact has one E-id and one place to search.
 */
final class SeatObservation {
    /** v24: the legend moved out of every message into the system prompt ({@link #GUIDE}), where it is said
     *  once and cached; the header no longer names this version (it is for the logs, not the model).
     *  v25: the golden checks (stack text redacted of engine ids; the hand's "(castable)" tag agrees with
     *  the menu), merged with v24.
     *  v26: nothing the observation shows is cut (docs/harness/MODEL-LIMITS.md): whole event, stack and card
     *  text, every seen opponent card and every reveal, and uncapped known-in-hidden-zones and zone trails.
     *  v32 (2026-10-16): mana available counts a colour the card decides (Chrome Mox's imprinted colours, a
     *  chosen colour) as the engine reads it; ability text names the card, not CARDNAME (runs/c3 T7, T11).
     *  v36 (2026-10-17): event and history lines drop the note Forge appends to a trigger ("[Card: ...]", "[Zone
     *  Changer: ...]"), recorded when the trigger goes on the stack (keyword sweep: Demonstrate, Arcane Proxy);
     *  combat says which attackers are in a band.
     *  v37 (2026-10-17): the guide lists every hand tag the seat can see ("castable by an alternative cost", "castable
     *  only with ...", "payable, not castable now") and says that a mana ability's ACTIVATE only fills the pool. */
    // v38 (2026-10-18): engine filters in stack and history lines are said in words (runs/loop/g07 T5, Shallow Grave).
    // v39 (2026-10-18): who controls it, a chosen or shared name, and a bare filter ("creatures an opponent controls")
    // are said too; a condition that cannot be said reads "the creatures the card describes" (sweep of runs/).
    // v40 (2026-10-18): the header before the first turn says so ("before the first turn (opening hands)"), not
    // "Turn 0 null (active: ? | priority: ?)"; `inspect` by a token's name answers with the token you can see.
    // v41 (2026-10-18): no mana reads "none (no untapped mana sources)", not "{} up to 0 mana"; a stack line's
    // subjectless second sentence ("... battlefield. gains haste") reads "It gains".
    // v42 (2026-10-19): an effect whose source is an effect carries no engine id ("Kumano Faces Kakkazan (111)'s
    // Effect's Effect", runs/loop/g33 T13).
    // v43 (2026-11-06, #391): a puzzle's solver gets YOUR CARDS SINCE THE START, the text of each own card first seen
    // after setup (drawn, tutored, returned); the setup cards are in its system prompt. Not on a game seat.
    // v44 (2026-11-06, #398): in a puzzle, a side with no combat left before the puzzle's last turn reads "your/their
    // next combat: none before the puzzle's turn limit" in FACTS, not a clock for a combat the game never reaches.
    // v45 (2026-11-07, #368): a keyword granted to a player is on its line ("| has hexproof"), and the engine's
    // "Keyword Effects" object is left out of the command zone, where it was listed with a handle like a card.
    // v46 (2026-11-07, #408): the guide says the player line shows only the keywords the engine names.
    // A game of more than two players, or Commander, reads more (per-opponent FACTS, commander tax and damage): that is
    // MultiSeat.VERSION, stamped on such a game's line; a two-player Constructed state is unchanged by it.
    // v47 (2026-11-17, critique P4): FACTS' combat line says what attackers would deal "if none is blocked" beside the
    // defender's life, never "= LETHAL" (it ignored blockers and read as a verdict).
    // v48 (2026-11-17, critique P8, M3): the mana caveat, NOT VISIBLE's fixed sentences and the plan banner's paragraph
    // are said once, in the guide; the plan line says how many turns ago it was stated.
    // v49 (2026-11-17, critique batch 4): a search of the seat's own library is one line, and its contents a current
    // library line (O1); "(was @k)" only the turn of the move (O5); every engine keyword, granted ones marked, none of
    // the cast-only ones on a permanent (O6, O7); ESTIMATES, not FACTS, for Forge AI's arithmetic, for every opponent
    // (O8, U2); LANDS PLAYED only for lands no longer in play (O10); SPENT THIS TURN on the seat's own turn (O13); a
    // changed P/T shows its base (O15); a turn's digest keeps its order (O22); no library line once nothing seen is left.
    // v50 (2026-12-19, full-play #2): the guide explains the hand tag of a play the automatic payment could not pay.
    // v51 (2026-12-19, full-play #3): the seat's own mana source with more than one product, or a cost or rider beyond
    // tapping, says what each ability makes as `pay_with` names it ("makes: C | W (... 1 damage to you) | U (...)").
    // v52 (2026-12-20, early-read audit 2): an opponent's block may carry "you may play: <card> (in their hand)" for
    // a card of that player's the seat may play now and may see (Sen Triplets), never one it may not see.
    // v53 (2026-12-20, hidden-information audit): a known hand's unseen exit says a card "may be gone" without
    // naming it; "hand cards revealed to you" and "library cards revealed to you" show the cards the engine lets
    // the seat look at; the seat's sideboard is listed when a card it has can fetch from it; a card the seat may
    // not identify is an `unknownRef` label with no type line.
    // v54 (2026-12-20, audit 8): a stack spell's optional costs, alternative cost, zone cast from and exile
    // ("[kicked]", "[cast from graveyard: flashback; exiled as it leaves the stack]") and "[copy]"; a card's
    // "other face" on inspect and in the card texts; "[ring-bearer]"; "[token copy of X]" and a TOKENS YOU HAVE
    // SEEN block; a TURN ORDER line with 3+ players; "drew N this turn" beyond the draw step's card and "extra turns
    // queued N" when not zero; "1 card went from Rival's library to Rival's hand (not revealed)" in the history.
    // v55 (2026-12-20, audit 12 changes 3-4 and the hidden-move review): under v4-faithful a revealed hand is one
    // record line (the reveal hook's), no "engine presented ... for a choice" line per card nor "saw ... hand [...],
    // stripped" line at the strip that follows; a strip with no reveal of its own still writes that line, and a
    // reveal spares only the strip of its own resolution. The archive's "Earlier reveal" line is left out when the
    // same request holds that reveal's own record event (evidence-tools-v9). A card exiled face down from a hidden
    // zone leaves a "(not revealed)" history line, after the engine lines of the spell that caused it. The seat's
    // known library top is dropped by events, not kept by names: an unseen reorder, any shuffle of its library
    // (whoever ran it), a known card that leaves unseen (with the known cards below it); an order is learned as its
    // top only for cards of its own library.
    // v56 (2026-12-20): a card the seat tutored onto its library top after the shuffle (Vampiric Tutor) is its known
    // top; a "library bottom (known to you, bottom last)" line under the top shows what it put on the bottom (a
    // scry, a London mulligan) until a shuffle, and the rules text says so.
    static final String VERSION = "observation-faithful-v56";

    /** The version a game is stamped with: under PROPOSE_ACTIONS the state shows no hand tags and lists the seat's
     *  activated abilities ({@link #abilitiesBlock}), so it is its own observation (2026-11-03). */
    static String version() { return VERSION + (AnswerTool.proposeActions() ? "+propose" : ""); }

    /** The cache order's own version ({@link #renderCacheOrdered}, its guide), stamped after {@link #VERSION}: the
     *  blocks are VERSION's, so a change to either is a new observation.
     *  cache-v1 (2026-11-13): an append-only record first (finished turns, card text when first seen), reveals once.
     *  cache-v2 (2026-11-13): the archive lines after the state, not between the record and the state; the record holds
     *  every event shown at an earlier decision, verbatim, not a digest line per finished turn (an unfinished turn's
     *  digest was 35% of a message and changed at every decision, measure-1794598034).
     *  cache-v3 (2026-12-20, audit 12 change 2): the state's blocks from the most stable to the least (the seat's own
     *  block and the header after the opponents'), and the guide says so: a land played kept 92 characters of the
     *  state in the shared prefix, 914 now (SeatObservationTest.theCacheOrderPutsTheStablePartsFirst).
     *  cache-v4 (2026-12-20, review of cache-v3): the state opens with the line {@link #STATE_MARK}, so a reader of
     *  the logs finds where the record ends: since cache-v3 the header no longer follows it (prefix_stability.py
     *  took COMBAT and STACK for record lines and failed a changed STACK as a rewritten record). */
    static final String CACHE_VERSION = "cache-v4";

    /** The first line of the state under the cache order, right after the record: fixed text, never rewritten. */
    static final String STATE_MARK = "THE GAME NOW:\n";

    /** The version a game under {@code ctx} is stamped with. */
    static String version(ContextProfile ctx) {
        return ctx != null && ctx.cacheOrdered ? VERSION + "+" + CACHE_VERSION + (AnswerTool.proposeActions() ? "+propose" : "")
                : version();
    }

    /** The state guide the system prompt carries: {@link #GUIDE}, or under PROPOSE_ACTIONS the same guide without the
     *  hand's castable tags and the ACTIVATE options, which are part of the legal list that condition hides. */
    static String guide() {
        if (!AnswerTool.proposeActions()) return GUIDE;
        return GUIDE.replace(HAND_TAGS_GUIDE, HAND_NO_TAGS_GUIDE).replace(ACTIVATE_GUIDE, ABILITIES_GUIDE);
    }

    /** {@link #guide()} for a game under {@code ctx}: under the cache order it describes that order. */
    static String guide(ContextProfile ctx) {
        if (ctx == null || !ctx.cacheOrdered) return guide();
        String g = guide();
        for (String[] r : CACHE_GUIDE) {
            if (!g.contains(r[0])) throw new IllegalStateException("the state guide no longer holds: " + r[0]);
            g = g.replace(r[0], r[1]);
        }
        return g;
    }

    /** The heading of the append-only record {@link #renderCacheOrdered} opens with; its lines are each event shown
     *  at an earlier decision and each card's printed text, and nothing in it is ever rewritten. */
    static final String RECORD_HEAD = "THE GAME SO FAR (a record that only grows, oldest first: each event of the Forge game log you "
            + "were shown at an earlier decision, as \"- [E<n>] ...\" with its canonical event id, a turn starting at its \"Turn <n>\" "
            + "line; and the printed rules text from the card database of each card you have seen that is not in your deck, as "
            + "\"opponent's card, <name>: ...\" or \"your card, <name>: ...\", added when you first saw it):\n";

    /** What the cache order changes in {@link #GUIDE}: {old, new}, each old text present exactly as written. */
    static final String[][] CACHE_GUIDE = {
        {"Each message starts with the state of the game, then the decision.\n",
         "Each message starts with THE GAME SO FAR, then the state of the game now, then the decision.\n"
            + "- THE GAME SO FAR only grows. Each event of the game log you were shown at a decision is added to it, with its [E<n>] "
            + "id, at the next one; the printed rules text of a card you see that is not in your deck is added when you first "
            + "see it.\n"
            + "- The state lists what changes least first: your notes, COMBAT, YOUR PLAN, STACK, ESTIMATES, NOT VISIBLE, "
            + "KNOWN IN HIDDEN ZONES and OPP, then the header, YOU, SPENT THIS TURN and SINCE YOUR LAST DECISION last.\n"},
        {" OPPONENT CARDS YOU HAVE SEEN gives the printed rules text of their cards you have seen.\n", "\n"},
        {" REVEALS TO YOU are hidden cards you were shown.\n",
         " A hidden card you were shown is a [private reveal to you] line of these logs.\n"},
        {"GAME HISTORY, SINCE YOUR LAST DECISION and REVEALS TO YOU are lines",
         "The event lines of THE GAME SO FAR and SINCE YOUR LAST DECISION are lines"},
        {"OPPONENT CARDS YOU HAVE SEEN is printed card text from the card database.",
         "The card lines of THE GAME SO FAR are printed card text from the card database."},
    };
    static final String HAND_TAGS_GUIDE = "- Your hand lists each card with its mana cost and, for a spell, whether you can cast it now: \"(castable)\", "
            + "\"(castable by an alternative cost)\", \"(castable only with <optional cost>)\", \"(payable, not castable now)\" "
            + "(the mana is there but not the timing, such as a sorcery on the opponent's turn), what is missing, such as "
            + "\"(need 1 more B)\", or \"(not castable now)\". \"(the automatic payment could not pay this; ...)\" means the play "
            + "is on the menu but likely needs you to make the mana first with your mana abilities. The opponent's hand is only a count.\n";
    static final String HAND_NO_TAGS_GUIDE = "- Your hand lists each card with its mana cost. Whether a card can be cast now is "
            + "not said: you propose a play and the rules engine checks it. The opponent's hand is only a count.\n";
    static final String ACTIVATE_GUIDE = "- ACTIVATE options include your mana abilities: activating one only adds mana to your pool, where it stays until "
            + "the step or phase ends.\n";
    static final String ABILITIES_GUIDE = "- YOUR ACTIVATED ABILITIES lists, for each of your cards that has activated abilities or special "
            + "actions such as suspend and foretell (on the battlefield, in your hand or in your graveyard), each one's cost and "
            + "effect as the card states it, numbered: "
            + "the number is the `ability` of a proposed activate. It says what the card can do, not whether it can do it now. A "
            + "land whose only abilities tap it for mana is not listed; its mana is used when you pay. Activating a mana ability "
            + "only adds mana to your pool, where it stays until the step or phase ends.\n";
    /** How to read the state each message carries, said once in the system prompt (it is fixed text, so it
     *  caches). Part of the prompt bytes and therefore of this VERSION: change it and bump the version.
     *  Every section named here is one {@link #render} prints. */
    static final String GUIDE =
              "Each message starts with the state of the game, then the decision.\n"
            + "- The header gives the turn number, the phase or step, whose turn it is (active) and who has priority. If the "
            + "active player is not you, you are acting on their turn, at instant speed. Before the first turn (the opening "
            + "hands) there is no phase and no active player yet.\n"
            + "- YOU and OPP each start with a line of counts: life, poison (10 loses), any other counters, hand, library, "
            + "graveyard, exile, lands played this turn out of the lands allowed, mana in pool, and spells cast this turn, "
            + "then each keyword the engine names that the player has (\"has hexproof\"); a keyword the engine leaves unnamed is "
            + "not shown here; the card or effect that gives it is, and its printed rules text says what it does.\n"
            + HAND_TAGS_GUIDE
            + "- board lists nonland permanents, each with every keyword the engine says it has now (one marked \"(granted)\" "
            + "comes from another card or an effect, not its own text; a changed power/toughness shows its base); lands lists "
            + "lands, with [tapped] or [untapped] for each. [sick] marks a "
            + "creature that came under its controller's control this turn and cannot attack or use tap abilities yet.\n"
            + "- mana available is the mana your untapped sources can make right now, as the engine counts it (Ancient Tomb "
            + "makes 2; a summoning-sick creature makes none). Per colour it is the mana that can be made in that colour; a "
            + "dual land counts under both of its colours, so the colours add up to more than can be spent; \"none\" when no untapped source can make mana. \"up to N mana\" "
            + "is the total, and a source that makes more than one mana is named with its amount. Mana that can be spent only on "
            + "some spells is listed apart, in the card's own words, and not counted in the total.\n"
            + "- @N is your handle for one object, given when you first see it, and used the same way in the options. When an "
            + "object changes zone it becomes a new object with a new handle; \"(was @k)\", printed the turn it moves, links the two when you saw the whole "
            + "move. \"face-down <type>\" is an object whose identity is hidden from you. Zones list every card unless a "
            + "\"(+N more not shown)\" note says otherwise.\n"
            + "- CAST THIS GAME records what the opponent has cast, and LANDS PLAYED, NOT IN PLAY NOW the lands they played "
            + "that have since left play. OPPONENT CARDS YOU HAVE SEEN gives the printed rules text of their cards you have seen.\n"
            + ACTIVATE_GUIDE
            + "- STACK lists what is waiting to resolve, top first (the top resolves first); COMBAT describes attackers and "
            + "blockers; NOT VISIBLE names what is hidden from you. Continuous effects are applied to the shown P/T, types, "
            + "counters and keywords but are not listed separately. Only the decision at the end of a message is pending for you.\n"
            + "- SINCE YOUR LAST DECISION is the engine's log of what happened since you last chose, oldest first; [E<n>] ids "
            + "can be searched in your archive. REVEALS TO YOU are hidden cards you were shown.\n"
            + "- \"library top (known to you)\" under your hand lists the cards you put or saw on top of your library, top "
            + "first; it is dropped as they are drawn and when the library is shuffled.\n"
            + "- \"library bottom (known to you)\" lists the cards you put on the bottom of your library (a scry, a "
            + "mulligan), bottom last; it is dropped when the library is shuffled.\n"
            + "- KNOWN IN HIDDEN ZONES is what you saw go into an opponent's hidden zone (it is dropped once you see it leave). "
            + "SPENT THIS TURN states what you have already used (land drop, spells, attackers), so nothing has to be inferred "
            + "from a missing option.\n"
            + "- ESTIMATES is Forge AI's arithmetic (the next combat's damage, the mana they can make at instant speed): "
            + "estimates, not guarantees.\n"
            + "- YOUR PLAN, YOUR OPPONENT PROFILE and YOUR CARD INTERACTIONS are notes you wrote yourself earlier, with the turn "
            + "you wrote them and how long ago that was. They are not verified and not commitments: events since then have "
            + "happened, so check a note against the state, and replace it when it no longer fits.\n"
            + "Where each part comes from, so nothing is mistaken for someone's message: the state (YOU, OPP, STACK, COMBAT, "
            + "ESTIMATES, the hand tags, mana available) is read from the Forge engine. GAME HISTORY, SINCE YOUR LAST DECISION and "
            + "REVEALS TO YOU are lines of Forge's game log, in the engine's own words, about what each player did, you included: "
            + "a line naming your player is the engine recording your own action. Lines marked [private reveal to you] or "
            + "[notice to you] are what the engine showed only you. OPPONENT CARDS YOU HAVE SEEN is printed card text from the "
            + "card database. KNOWN IN HIDDEN ZONES, CAST THIS GAME, LANDS PLAYED and SPENT THIS TURN (your own turn only) are the harness's record "
            + "of what you saw and did. Only YOUR PLAN, YOUR OPPONENT PROFILE and YOUR CARD INTERACTIONS are your own words. No "
            + "other model's words appear anywhere: your opponent is known only through the engine.\n";

    /** Log types narrated. The legacy set plus INFORMATION, which carries public reveal notices
     *  (CostReveal) the legacy filter silently dropped. PHASE and MANA remain noise. */
    static final Set<GameLogEntryType> EVENT_TYPES;
    static {
        EnumSet<GameLogEntryType> s = EnumSet.copyOf(GameHistory.EVENT_TYPES);
        s.add(GameLogEntryType.INFORMATION);
        EVENT_TYPES = s;
    }

    private static final Pattern HIDDEN_ID = Pattern.compile("\\s*\\(H\\d+\\)");
    private static final Pattern ENGINE_ID = Pattern.compile("\\s*\\((\\d+)\\)");

    /** One viewer-visible rules object. */
    private static final class Tracked {
        final int engineId;
        final int handle;
        final long timestamp;
        final int predecessor;      // handle this object publicly continues, or -1
        boolean pendingNew;         // a zone change happened since the last sighting
        boolean linkAllowed = true; // no hidden zone on the path since the last sighting
        String lastKnownName;       // identity as last seen, null if never known to the viewer
        ZoneType lastZone;
        /** Where this object has been, for as long as we could watch it: "T3: battlefield -> graveyard".
         *  Inherited from the predecessor when a zone change is publicly linked, so an object keeps ONE
         *  history even though Forge makes a new Card (and we a new handle) on every move. */
        final List<String> trail = new ArrayList<>();
        /** The turn the object got its handle: the "(was @k)" link is printed that turn only (critique O5: twenty of them
         *  in a turn-25 state, "Plateau x2 [untapped @8(was @2) @86(was @82)]"; the history keeps the move). */
        int createdTurn;
        Tracked(int engineId, int handle, long timestamp, int predecessor) {
            this.engineId = engineId; this.handle = handle; this.timestamp = timestamp; this.predecessor = predecessor;
        }
        boolean showWas(int nowTurn) { return predecessor > 0 && createdTurn == nowTurn; }
    }

    private final Game game;
    private final Player viewer;
    private final Map<Integer, Tracked> byEngineId = new HashMap<>();
    private final Map<Integer, Tracked> byHandle = new HashMap<>();
    private int nextHandle = 1;

    private final List<GameHistory.Ev> stream = new ArrayList<>();
    private final List<String> reveals = new ArrayList<>();
    private int consumedLogEntries = 0;
    private int currentTurn = 0;
    private final Set<String> presentedNoted = new HashSet<>();
    private final List<String> omissions = new ArrayList<>();
    /** The seat's OWN one-line read of the opponent (deck/plan, cards to respect). Authored by the
     *  model, refreshed rarely, re-injected every decision, and always labelled unverified — it is a
     *  hypothesis the model can revise, never an engine fact. Empty until the model writes one. */
    private String profile = "";

    /** The colour tally and its total ("up to 3 mana"; amounts are mana, not sources, since v30), or "none (...)" when
     *  no source is untapped. What it means (a source is counted under every colour it can make) is said once, in the
     *  guide, not on this line (observation v48, critique P8). */
    static String manaLine(Player p) {
        String m = PlayerControllerLLM.manaAvailable(p);
        // No source at all read "{} up to 0 mana (0 untapped sources; each counts its mana under every colour ...)"
        // (runs/loop/g05-g09, 149 rows, mostly the opening turns).
        if (m.startsWith("{}") && m.contains("up to 0 mana")) return "none (no untapped mana sources)";
        return m;
    }

    void setProfile(String p) { this.profile = p == null ? "" : p; }
    /** When the seat's plan was stated ("T5 MAIN1"), for the plan line. */
    private String planWhen = "";
    void setPlanWhen(String w) { this.planWhen = w == null ? "" : w; }

    /** The model's OWN statement of how its cards combine, asked once from its own decklist and shown
     *  back at every decision. It is the model's note, labelled as such, never an engine fact. */
    private String deckLines = "";

    /** Rules text of every OPPONENT card this seat has identified, keyed by name in first-seen order.
     *  The seat is given its own deck's card text; an opponent's card used to be a name, a P/T and a
     *  keyword list ("Orcish Bowmasters 1/1 [flash]"), with the text available only through INSPECT —
     *  which a seat that does not know what it is missing never calls. A card is entered the first
     *  time the viewer can identify it (a public zone, the stack, or a card it KNOWS is in a hidden
     *  zone) and stays: the text of a card you have seen does not stop being known when it leaves.
     *  It is the printed card, read from the card database — never an interaction, never advice. */
    private final java.util.LinkedHashMap<String, String> oppCardText = new java.util.LinkedHashMap<>();
    /** The seat's own deck text (already in its framing); a card printed there is not repeated. */
    private String ownDeckText = "";

    /** Every opponent card name this seat identified, basic lands and its own deck's names too, in first-seen order:
     *  the match memory's "opponent cards you saw" (MatchMemory; only what {@link #noteOpponentCards}
     *  can identify, never a hidden zone's unknown card). */
    private final java.util.LinkedHashSet<String> oppSeenNames = new java.util.LinkedHashSet<>();

    private void seen(String name) { if (name != null && !name.isEmpty()) oppSeenNames.add(name); }

    /** {@link #oppSeenNames}, brought up to date with what the seat can identify now. */
    List<String> seenOpponentNames() {
        noteOpponentCards();
        return new ArrayList<>(oppSeenNames);
    }

    void setOwnDeckText(String t) { this.ownDeckText = t == null ? "" : t; }

    /** A puzzle's solver: its system prompt lists only the cards it held at setup (LlmSpikePuzzle.solverPlan), so an
     *  own card it sees later (drawn, tutored, returned) has its text recorded here as it is first identified, the way
     *  an opponent card is. Off for a game seat, whose deck text lists every card it can hold. */
    private boolean trackOwnCards = false;
    private final java.util.LinkedHashMap<String, String> ownNewCardText = new java.util.LinkedHashMap<>();

    void setTrackOwnCards(boolean on) { this.trackOwnCards = on; }

    private String ownNewCardText() {
        if (!trackOwnCards) return "";
        noteOwnCards();
        return textBlock("YOUR CARDS SINCE THE START (printed rules text from the card database of your cards first seen after"
                + " the puzzle began; ", ownNewCardText);
    }

    private void noteOwnCards() {
        if (!trackOwnCards) return;
        try {
            for (ZoneType z : OWN_SEEN_ZONES)
                for (Card c : viewer.getCardsIn(z)) noteText(ownNewCardText, oppCardText, c);
        } catch (Exception ignore) { Swallow.note("SeatObservation.noteOwnCards#1", ignore); }
    }

    /** Record {@code c}'s printed text in {@code into} the first time the viewer can identify it, unless {@code other}
     *  (the other side's block) or the seat's own deck text already has that name: one name is printed once. */
    private void noteText(java.util.Map<String, String> into, java.util.Map<String, String> other, Card c) {
        if (c.isToken() || !identityKnown(c)) return;
        noteText(into, other, safeName(c));
    }

    private void noteText(java.util.Map<String, String> into, java.util.Map<String, String> other, String name) {
        if (name == null || name.isEmpty() || into.containsKey(name) || other.containsKey(name)) return;
        String line = cardTextLine(name);   // null when the deck text has it, or a basic land
        if (line != null) into.put(name, line);
    }

    /** "{head}N cards):" and one "  Name: text" line per card, or "" when there is none. */
    private static String textBlock(String head, java.util.Map<String, String> cards) { return textBlock(head, cards, "card"); }

    private static String textBlock(String head, java.util.Map<String, String> cards, String unit) {
        if (cards.isEmpty()) return "";
        int n = cards.size();
        StringBuilder b = new StringBuilder(head).append(n).append(' ').append(unit).append(n == 1 ? "" : "s").append("):\n");
        for (java.util.Map.Entry<String, String> e : cards.entrySet())
            b.append("  ").append(e.getKey()).append(": ").append(e.getValue()).append('\n');
        return b.toString();
    }

    private static final ZoneType[] PUBLIC_ZONES = { ZoneType.Battlefield, ZoneType.Stack, ZoneType.Graveyard, ZoneType.Exile, ZoneType.Command };
    /** The zones of the viewer's own cards it can see (its hand, and the public zones it controls, so by control); never
     *  its library. LlmSpikePuzzle.SEEN_ZONES lists the same at setup, without the stack: a setup card cast later is
     *  already in the system prompt, and one first seen on the stack (cast from the library top) is recorded here. */
    private static final ZoneType[] OWN_SEEN_ZONES = { ZoneType.Hand, ZoneType.Battlefield, ZoneType.Stack, ZoneType.Graveyard, ZoneType.Exile, ZoneType.Command };

    /** Record the text of every opponent card the viewer can identify right now. */
    private void noteOpponentCards() {
        try {
            for (Player opp : game.getPlayers()) {
                for (ZoneType z : PUBLIC_ZONES)
                    for (Card c : opp.getCardsIn(z)) {
                        if (opp != viewer) noteText(oppCardText, ownNewCardText, c);
                        // The opponent cards seen (a match's memory) go by owner: a stolen card is its owner's.
                        if (c.getOwner() != viewer && !c.isToken() && identityKnown(c)) seen(safeName(c));
                    }
            }
            for (KnownLoc k : knownHidden.values())
                if (k.owner != viewer) { noteText(oppCardText, ownNewCardText, k.name); seen(k.name); }
        } catch (Exception ignore) { Swallow.note("SeatObservation.noteOpponentCards#1", ignore); }
    }

    /** A card's other face as one line, "Name {cost} | type P/T — text", or null when it has none to show: a
     *  transforming, modal or meld card's back, a flip card's flipped half, an adventure or omen, read from the
     *  card database (CardRules.getOracleText keeps only the main part of these: audit 8, suspect 2). A split
     *  card's halves are already combined in its oracle text. {@code backUp}: the back is the face up now, so
     *  the other face is the front. */
    static String otherFace(forge.card.CardRules r, boolean backUp) {
        if (r == null || r.getSplitType() == null || r.getSplitType() == forge.card.CardSplitType.Split) return null;
        forge.card.ICardFace f = backUp ? r.getMainPart() : r.getOtherPart();
        if (f == null || f.getName() == null) return null;
        StringBuilder b = new StringBuilder(f.getName());
        try { if (f.getManaCost() != null && !f.getManaCost().isNoCost() && !f.getManaCost().isZero()) b.append(' ').append(f.getManaCost()); } catch (Exception ignore) { Swallow.note("SeatObservation.otherFace#1", ignore); }
        if (f.getType() != null) {
            b.append(" | ").append(f.getType());
            if (f.getType().isCreature() && f.getPower() != null) b.append(' ').append(f.getPower()).append('/').append(f.getToughness());
        }
        String t = f.getOracleText();
        if (t != null && !t.trim().isEmpty()) b.append(" — ").append(t.replace("\\n", " ").replaceAll("\\s+", " ").trim());
        return b.toString();
    }

    /** "{cost} | type P/T — oracle text" from the card database, or null when the card has no rules
     *  text worth printing (a basic land) or is already printed in the seat's own deck text. */
    private String cardTextLine(String name) {
        try {
            if (ownDeckText.contains("  " + name + " ") || ownDeckText.contains("  " + name + "\n")) return null;
            PaperCard pc = StaticData.instance().getCommonCards().getCard(name);
            if (pc == null) return null;
            forge.card.CardRules r = pc.getRules();
            String text = r.getOracleText();
            if (text == null || text.trim().isEmpty()) return null;
            StringBuilder b = new StringBuilder();
            try { if (r.getManaCost() != null && !r.getType().isLand()) b.append(r.getManaCost().getShortString()).append(" | "); } catch (Exception ignore) { Swallow.note("SeatObservation.cardTextLine#1", ignore); }
            b.append(r.getType());
            try { if (r.getType().isCreature()) b.append(' ').append(r.getPower()).append('/').append(r.getToughness()); } catch (Exception ignore) { Swallow.note("SeatObservation.cardTextLine#2", ignore); }
            if (r.getType().isBasicLand()) return null;
            text = text.replace("\\n", " ").replaceAll("\\s+", " ").trim();
            String other = otherFace(r, false);
            return b.append(" — ").append(text).append(other == null ? "" : " // other face: " + other).toString();
        } catch (Exception e) { Swallow.note("SeatObservation.cardTextLine#r1", e); return null; }
    }

    /** Rules text of every token the seat has seen on a battlefield, either side's, keyed by name in first-seen
     *  order: a token has no card database entry, so noteText skipped it and a Treasure, a Food or an Incubator was
     *  a name only (audit 8, suspect 6). A script token's own text (type, P/T, oracle text, as created); a token
     *  copy of a card, the card's printed text. A vanilla creature token (no text) is its board line. */
    private final java.util.LinkedHashMap<String, String> tokenText = new java.util.LinkedHashMap<>();
    private int tokensRecorded = 0;

    private void noteTokens() {
        try {
            for (Player p : game.getPlayers())
                for (Card c : p.getCardsIn(ZoneType.Battlefield)) {
                    if (!c.isToken() || !identityKnown(c)) continue;
                    String name = safeName(c);
                    if (name == null || name.isEmpty() || tokenText.containsKey(name) || oppCardText.containsKey(name)
                            || ownNewCardText.containsKey(name)) continue;
                    String line = tokenLine(c);
                    if (line != null) tokenText.put(name, line);
                }
        } catch (Exception ignore) { Swallow.note("SeatObservation.noteTokens#1", ignore); }
    }

    private String tokenLine(Card c) {
        String copied = tokenCopyOf(c);
        if (copied != null) return cardTextLine(copied);   // a token copy of a printed card
        String o = c.getOracleText();
        if (o == null || o.trim().isEmpty()) return null;
        StringBuilder b = new StringBuilder(typeLine(c));
        if (c.isCreature()) b.append(' ').append(c.getBasePower()).append('/').append(c.getBaseToughness());
        return b.append(" — ").append(engineText(o.replace("\\n", " ").replaceAll("\\s+", " ").trim())).toString();
    }

    /** The printed card a token copies (made by a CopyPermanent effect: a clone token, embalm, myriad, populate),
     *  or null: such a token carries the original's paper card (CopyPermanentEffect.getProtoType). Only when the
     *  token shows that card's face (its name is the card's): a copy of a face-down morph copies the nameless 2/2
     *  (rule 707.2) yet carries the hidden card's paper card, and a copy that sets another name is not that card. */
    static String tokenCopyOf(Card c) {
        try {
            if (!c.isToken()) return null;
            SpellAbility by = c.getTokenSpawningAbility();
            forge.item.IPaperCard pc = c.getPaperCard();
            if (by == null || by.getApi() != forge.game.ability.ApiType.CopyPermanent || pc == null || pc.isToken()) return null;
            return c.isFaceDown() || !pc.getName().equals(c.getName()) ? null : pc.getName();
        } catch (Exception e) { Swallow.note("SeatObservation.tokenCopyOf", e); return null; }
    }

    private String tokenCardText() {
        noteTokens();
        return textBlock("TOKENS YOU HAVE SEEN (rules text of each token as created; ", tokenText, "token");
    }

    private String opponentCardText() {
        noteOpponentCards();
        return textBlock("OPPONENT CARDS YOU HAVE SEEN (printed rules text from the card database; ", oppCardText);
    }

    void setDeckLines(String t) { this.deckLines = t == null ? "" : t; }

    /** A card the seat KNOWS is sitting in an opponent's hidden zone. Recorded ONLY from what the
     *  viewer could see: (a) a card visible on the battlefield/graveyard/exile that then MOVED into a
     *  hidden zone ("return target creature to its owner's hand", "put it on top of their library"),
     *  and (b) a card the engine presented from a hidden zone (a revealed hand / searched library).
     *  Invalidated the instant the card is seen leaving that zone (a cast, a discard). This is what
     *  lets the seat reason "I unsummoned their Atraxa, so a Thoughtseize now takes it" instead of
     *  re-deriving the chain from raw history — the concrete failure the review called out. It is a
     *  KNOWLEDGE claim, never engine truth: stale knowledge is still knowledge, and the wording says so. */
    private static final class KnownLoc {
        final String name;
        final Player owner;
        final ZoneType zone;
        int count;
        int turn;
        /** The zone's unseen-exit count ({@link #unseenExits}) when the seat learned this card; a later unseen exit
         *  makes it "may be gone". */
        int since;
        KnownLoc(String name, Player owner, ZoneType zone) { this.name = name; this.owner = owner; this.zone = zone; }
    }
    /** Keyed "ownerName|zone|name" (an object gets a new engine id across a zone change, so identity
     *  across zones is by name — the same thing the seat itself can track). Not capped: it is bounded
     *  by the opponents' cards, and the old 12-entry cap dropped the oldest fact without saying so. */
    private final Map<String, KnownLoc> knownHidden = new LinkedHashMap<>();

    SeatObservation(Game game, Player viewer) {
        this(game, viewer, true);
    }

    SeatObservation(Game game, Player viewer, boolean subscribe) {
        this.game = game;
        this.viewer = viewer;
        if (subscribe) {
            try { game.subscribeToEvents(this); } catch (Exception e) { omissions.add("zone-change events unavailable: " + e); }
        }
    }

    Player viewer() { return viewer; }

    /** Events this observer handled (a test reads it: a temporary observer handles none once control ends). */
    private int eventsHandled;
    int eventsHandled() { return eventsHandled; }
    /** Set on the observer of a controller made for a player the seat controls (Mindslaver): the seat sees that
     *  player's hand but never its sideboard (CR 723.5), nor any other line only the player itself may read. */
    private boolean controlledView;
    /** True while that control lasts (null: the seat's own observer, live for the whole game). */
    private java.util.function.BooleanSupplier inControl;
    private boolean detached;
    /** Marks this observer as a controlled-turn view, which stops following the game when control ends. */
    void controlledView(java.util.function.BooleanSupplier inControl) { this.controlledView = true; this.inControl = inControl; }
    boolean isControlledView() { return controlledView; }
    /** Whether this observer still follows the game: counts the event when it does. A controlled-turn observer
     *  leaves the event bus the first event after its control ended (the engine has no hook for the end). */
    private boolean live() {
        if (detached) return false;
        if (inControl != null && !inControl.getAsBoolean()) {
            detached = true;
            try {
                java.lang.reflect.Field f = Game.class.getDeclaredField("events");
                f.setAccessible(true);
                ((com.google.common.eventbus.EventBus) f.get(game)).unregister(this);
            } catch (Exception e) { Swallow.note("SeatObservation.live#unregister", e); }
            return false;
        }
        eventsHandled++;
        return true;
    }

    /** handle -> engine card id, a copy, for the demo's audience feed (DemoFeed) only. Reading it changes nothing
     *  the seat is shown: it is never rendered into a prompt. */
    Map<Integer, Integer> handleMap() {
        Map<Integer, Integer> m = new java.util.TreeMap<>();
        for (Map.Entry<Integer, Tracked> e : byHandle.entrySet()) m.put(e.getKey(), e.getValue().engineId);
        return m;
    }

    // ---- visibility ---------------------------------------------------------------------------

    /** Zones whose contents the viewer may see at all. */
    boolean zoneVisible(ZoneType zt, Player zoneOwner) {
        if (zt == null) return true;
        switch (zt) {
            case Sideboard:
                return zoneOwner == viewer && !controlledView;   // CR 723.5: never the controlled player's
            case Hand:
            case ExtraHand:
                return zoneOwner == viewer;
            case Library:
            case PlanarDeck:
            case AttractionDeck:
            case ContraptionDeck:
            case SchemeDeck:
                return false;
            default:
                return true;
        }
    }

    private static ZoneType zoneTypeOf(Card c) {
        try { Zone z = c.getZone(); return z == null ? null : z.getZoneType(); } catch (Exception e) { Swallow.note("SeatObservation.zoneTypeOf#r1", e); return null; }
    }

    private static Player zoneOwnerOf(Card c) {
        try { Zone z = c.getZone(); return z == null ? null : z.getPlayer(); } catch (Exception e) { Swallow.note("SeatObservation.zoneOwnerOf#r1", e); return null; }
    }

    /** True when the viewer may know which card this is regardless of zone: face-up, or face-down
     *  with the engine's own look permission (own morphs, foretold cards, "look at" grants). */
    boolean faceKnown(Card c) {
        try {
            if (!c.isFaceDown()) return true;
            CardView cv = c.getView();
            return cv != null && cv.canFaceDownBeShownTo(viewer.getView());
        } catch (Exception e) { Swallow.note("SeatObservation.faceKnown#r1", e); return false; }
    }

    /** Zone visible and face known: the full test for state rendering. */
    boolean identityKnown(Card c) {
        return mayLook(c) && faceKnown(c);
    }

    /** The zone is one the seat sees, or the engine lets it look at this card where it is (CardView.canBeShownTo, the
     *  menu's predicate: Telepathy's revealed hands, Courser of Kruphix's revealed top card), per card (audit 4,
     *  item 3). A may-play permission alone grants no look. */
    boolean mayLook(Card c) {
        if (zoneVisible(zoneTypeOf(c), zoneOwnerOf(c))) return true;
        try { CardView cv = c.getView(); return cv != null && cv.canBeShownTo(viewer.getView()); }
        catch (Exception e) { Swallow.note("SeatObservation.mayLook#r1", e); return false; }
    }

    /** The cards of {@code p}'s {@code zone} (a hidden zone) the engine lets the seat look at, as
     *  "1) Name @h, 3) Name @h" (position from the top), or "" when none. */
    private String lookableIn(Player p, ZoneType zone) {
        StringBuilder b = new StringBuilder();
        try {
            int i = 0;
            for (Card c : p.getCardsIn(zone)) {
                i++;
                if (zoneVisible(zone, p) || !mayLook(c)) continue;
                b.append(b.length() == 0 ? "" : ", ").append(zone == ZoneType.Library ? i + ") " : "").append(describe(c, false));
            }
        } catch (Exception e) { Swallow.note("SeatObservation.lookableIn#r1", e); }
        return b.toString();
    }

    // ---- registry -----------------------------------------------------------------------------

    @Subscribe
    public void onZoneChange(GameEventCardChangeZone ev) {
        try {
            if (!live()) return;
            if (ev == null || ev.card() == null) return;
            noteToOwnHand(ev);
            noteOwnLibrary(ev);
            noteHiddenMove(ev);
            settleHiddenExits(ev.card().getId());   // this card's earlier moves first: events apply in order
            Tracked t = byEngineId.get(ev.card().getId());
            if (t == null) {
                // Never sighted: nothing to sever. But a move out of a hidden zone still counts as an unseen exit when
                // the seat cannot identify the card where it lands, exactly as for a known card, or the note's
                // presence would say a known card left.
                if (ev.from() != null && !zoneViewVisible(ev.from()))
                    hiddenExits.add(new HiddenExit(ev.card().getId(), null, ev.from(), ev.to(), ""));
                return;
            }
            t.pendingNew = true;
            if (!zoneViewVisible(ev.from()) || !zoneViewVisible(ev.to())) t.linkAllowed = false;
            // Where it went, for as long as we could watch it. This is the object-level half of
            // continuity: the model can ask what happened to a thing it saw earlier.
            String from = ev.from() == null ? "?" : zoneWord(ev.from().zoneType());
            String to = ev.to() == null ? "?" : zoneWord(ev.to().zoneType());
            String line = "T" + safeTurn() + ": " + from + " -> " + to + (t.linkAllowed ? "" : " (via a hidden zone)");
            // Out of a zone the seat cannot see, the seat learns WHICH card moved only if it can identify the card
            // where it lands; the engine turns a foretold card face down after the event, so this is settled at the
            // next read (settleHiddenExits), not here.
            if (ev.from() != null && !zoneViewVisible(ev.from())) { hiddenExits.add(new HiddenExit(ev.card().getId(), t, ev.from(), ev.to(), line)); return; }
            updateKnownHidden(t, ev.from(), ev.to());
            t.trail.add(line);
        } catch (Exception ignore) { Swallow.note("SeatObservation.onZoneChange#1", ignore); }
    }

    /** Engine id -> how a card came into the VIEWER's own hand and when ("drawn T5", "to your hand from the
     *  battlefield T5"): a player knows which cards it drew (audit 6, item 1). Only the viewer's own hand. */
    private final Map<Integer, String> toOwnHand = new HashMap<>();
    private final Map<Integer, Integer> toOwnHandTurn = new HashMap<>();
    private void noteToOwnHand(GameEventCardChangeZone ev) {
        try {
            if (ev.to() == null || ev.to().zoneType() != ZoneType.Hand || playerFromView(ev.to().player()) != viewer) return;
            ZoneType from = ev.from() == null ? null : ev.from().zoneType();
            boolean own = ev.from() != null && playerFromView(ev.from().player()) == viewer;
            int turn = safeTurn();
            if (turn < 1) return;   // the opening hand: every card in it was drawn
            String how = from == ZoneType.Library && own ? "drawn T" + turn
                    : "to your hand" + (from == null ? "" : " from " + (own || from == ZoneType.Battlefield || from == ZoneType.Stack
                        || from == ZoneType.Exile ? "the " : playerFromView(ev.from().player()).getName() + "'s ")
                        + zoneWord(from)) + " T" + turn;
            toOwnHand.put(ev.card().getId(), how);
            toOwnHandTurn.put(ev.card().getId(), turn);
        } catch (Exception e) { Swallow.note("SeatObservation.noteToOwnHand#1", e); }
    }
    /** " (drawn T5)" on a hand card that came this turn or the turn before, else "". */
    private String handArrival(Card c) {
        String how = toOwnHand.get(c.getId());
        Integer t = toOwnHandTurn.get(c.getId());
        return how == null || t == null || t < safeTurn() - 1 ? "" : " (" + how + ")";
    }

    /** Another player's card moved between its own hidden zones, or exiled face down from one: the table sees that a
     *  card moved, not which, and Forge's log says nothing (audit 8, suspect 5: an opponent's Demonic Tutor left no
     *  trace). A draw is a library-to-hand move too: it is told apart when the event arrives (the engine's draw is
     *  on the call stack), as the engine marks the card drawn only after the event and the cleanup step clears the
     *  mark, so the next render, often a turn later, cannot tell. Settled at the next {@link #capture}: a card the
     *  seat can identify in hand was revealed, and that reveal is told. */
    private static final class HiddenMove {
        final int engineId, turn, logMark; final Player who; final ZoneType from, to;
        /** {@code logMark}: how many engine log entries there were at the move, so its line follows them. */
        HiddenMove(int engineId, int turn, Player who, ZoneType from, ZoneType to, int logMark) {
            this.engineId = engineId; this.turn = turn; this.who = who; this.from = from; this.to = to;
            this.logMark = logMark;
        }
    }
    private final List<HiddenMove> hiddenMoves = new ArrayList<>();
    /** Engine ids of the cards the engine showed the seat since the last settle ({@link #notePresented}): a typed
     *  tutor reveals the card it puts into the hand after the move, so that move was not unrevealed. */
    private final Set<Integer> shownSinceSettle = new HashSet<>();

    private void noteHiddenMove(GameEventCardChangeZone ev) {
        try {
            if (ev.from() == null || ev.to() == null) return;
            Player who = playerFromView(ev.from().player());
            if (who == null || playerFromView(ev.to().player()) != who) return;
            ZoneType f = ev.from().zoneType(), t = ev.to().zoneType();
            boolean between = (f == ZoneType.Library && t == ZoneType.Hand) || (f == ZoneType.Hand && t == ZoneType.Library);
            // Into exile: the engine turns the card face down only after this event (hideaway, Praetor's Grasp), so
            // whether it went face down is decided when the move is settled. The seat's own library counts here (an
            // opponent's Praetor's Grasp on it); its own moves between hand and library do not (it knows them).
            boolean toExile = (f == ZoneType.Library || f == ZoneType.Hand) && t == ZoneType.Exile;
            if (!between && !toExile || between && who == viewer) return;
            if (zoneViewVisible(ev.from()) || (between && zoneViewVisible(ev.to()))) return;
            if (f == ZoneType.Library && t == ZoneType.Hand && drawing()) return;
            int turn = safeTurn();
            if (turn < 1) return;   // the opening hand and mulligans
            int mark = 0;
            try { mark = game.getGameLog().size(); } catch (Exception e) { Swallow.note("SeatObservation.noteHiddenMove#mark", e); }
            hiddenMoves.add(new HiddenMove(ev.card().getId(), turn, who, f, t, mark));
        } catch (Exception e) { Swallow.note("SeatObservation.noteHiddenMove", e); }
    }

    /** The engine is drawing a card now: Player.doDraw is on the call stack (the game's event bus delivers on the
     *  posting thread), whatever replaced or caused the draw. */
    private static boolean drawing() {
        return StackWalker.getInstance().walk(fs -> fs.anyMatch(
                f -> "doDraw".equals(f.getMethodName()) && "forge.game.player.Player".equals(f.getClassName())));
    }

    private void settleHiddenMoves() {
        if (hiddenMoves.isEmpty()) { shownSinceSettle.clear(); return; }
        List<HiddenMove> todo = new ArrayList<>(hiddenMoves);
        hiddenMoves.clear();
        Set<Integer> shown = new HashSet<>(shownSinceSettle);
        shownSinceSettle.clear();
        HiddenMove run = null;
        int n = 0;
        for (HiddenMove m : todo) {
            Card c = null;
            try { c = game.findById(m.engineId); } catch (Exception e) { Swallow.note("SeatObservation.settleHiddenMoves#1", e); }
            // Any destination: the seat's own Praetor's Grasp exiles Rival's card face down and lets the seat look
            // at it (the look is granted after the move, so this is decided here, not at the event).
            if (shown.contains(m.engineId) || c != null && identityKnown(c)) continue;
            // A face-up exile is in the engine's own log; a card no longer in exile went on, and is told there.
            if (m.to == ZoneType.Exile && (c == null || !c.isFaceDown() || !c.isInZone(ZoneType.Exile))) continue;
            if (run != null && run.who == m.who && run.from == m.from && run.to == m.to && run.turn == m.turn
                    && run.logMark == m.logMark) { n++; continue; }
            if (run != null) hiddenMoveLine(run, n);
            run = m;
            n = 1;
        }
        if (run != null) hiddenMoveLine(run, n);
    }

    /** Worded by what moved, not who moved it: the zone's owner is not always the actor (the seat's own Gonti
     *  takes from Rival's library). */
    private void hiddenMoveLine(HiddenMove m, int n) {
        String cards = n + (n == 1 ? " card" : " cards"), whose = m.who.getName() + "'s ";
        String msg = m.to == ZoneType.Exile
                ? cards + " went from " + whose + zoneWord(m.from) + " to exile face down (not revealed)"
                : cards + " went from " + whose + zoneWord(m.from) + " to " + whose + zoneWord(m.to) + " (not revealed)";
        heldLines.add(new HeldLine(m.logMark, m.turn, msg));
    }

    /** A settled unrevealed-move line waiting for its place in the stream: after the engine log entries that were
     *  there when the move happened (the spell that caused it), before the ones logged after. */
    private record HeldLine(int logMark, int turn, String msg) {}
    private final List<HeldLine> heldLines = new ArrayList<>();

    /** Adds the held lines whose move came before engine log entry {@code logIndex} (all of them for MAX_VALUE). */
    private void flushHeldLines(int logIndex) {
        while (!heldLines.isEmpty() && heldLines.get(0).logMark() <= logIndex) {
            HeldLine l = heldLines.remove(0);
            stream.add(new GameHistory.Ev(stream.size() + 1, l.turn(), GameLogEntryType.INFORMATION, l.msg()));
        }
    }

    /** A move out of a zone the seat cannot see, waiting for {@link #settleHiddenExits}. */
    private static final class HiddenExit {
        final int engineId; final Tracked t; final ZoneView from, to; final String line;
        HiddenExit(int engineId, Tracked t, ZoneView from, ZoneView to, String line) {
            this.engineId = engineId; this.t = t; this.from = from; this.to = to; this.line = line;
        }
    }
    private final List<HiddenExit> hiddenExits = new ArrayList<>();
    /** "Rival's hand" -> how many cards have left it unseen (a foretell, a morph cast, a Brainstorm put-back), sighted
     *  or not: a known card of that zone learned before the latest of them may be the one that left. */
    private final Map<String, Integer> unseenExits = new HashMap<>();
    /** Engine id -> the {@link #knownHidden} key of what the seat learned from that card (a presentation or a public
     *  move into a hidden zone), so the same card shown again is not a second copy. */
    private final Map<Integer, String> knownById = new HashMap<>();
    private int unseenCount(Player owner, ZoneType zone) {
        return unseenExits.getOrDefault(owner.getName() + "'s " + zoneWord(zone), 0);
    }

    /** Settles the pending moves out of hidden zones. A card the seat can identify where it went (cast face up,
     *  discarded) left publicly: the known list drops its name and its trail gets the move. Otherwise the seat saw
     *  only that A card left: no trail line on any handle, and the known cards of that zone become "may have left"
     *  rather than one of them silently vanishing (audit 4, item 1). */
    private void settleHiddenExits() { settleHiddenExits(null); }

    /** As {@link #settleHiddenExits()}, only the moves of engine id {@code onlyId} when it is not null. */
    private void settleHiddenExits(Integer onlyId) {
        if (hiddenExits.isEmpty()) return;
        List<HiddenExit> todo = new ArrayList<>();
        for (java.util.Iterator<HiddenExit> it = hiddenExits.iterator(); it.hasNext(); ) {
            HiddenExit x = it.next();
            if (onlyId == null || x.engineId == onlyId) { todo.add(x); it.remove(); }
        }
        for (HiddenExit x : todo) {
            try {
                Card c = null;
                try { c = game.findById(x.engineId); } catch (Exception e) { Swallow.note("SeatObservation.settleHiddenExits#1", e); }
                boolean seen = x.to != null && zoneViewVisible(x.to) && c != null && faceKnown(c);
                if (seen) {
                    if (x.t != null) { updateKnownHidden(x.t, x.from, x.to); x.t.trail.add(x.line); }
                    continue;
                }
                Player owner = playerFromView(x.from.player());
                if (owner == null || owner == viewer) continue;
                unseenExits.merge(owner.getName() + "'s " + zoneWord(x.from.zoneType()), 1, Integer::sum);
            } catch (Exception e) { Swallow.note("SeatObservation.settleHiddenExits#2", e); }
        }
    }

    /** Maintain {@link #knownHidden} from PUBLIC moves only. A move we can see OUT of a hidden zone
     *  invalidates the fact; a move we can see INTO a hidden zone (from a zone we could see, with an
     *  identity we knew) records one. Both directions are needed: casting a known card must stop us
     *  claiming we know it is in hand. */
    private void updateKnownHidden(Tracked t, ZoneView from, ZoneView to) {
        if (t.lastKnownName == null || t.lastKnownName.isEmpty()) return; // never knew this card
        boolean fromVisible = zoneViewVisible(from), toVisible = zoneViewVisible(to);
        if (from != null && !fromVisible) {
            Player owner = playerFromView(from.player());
            if (owner != viewer) { removeKnown(t.lastKnownName, owner, from.zoneType()); knownById.remove(t.engineId); }
        }
        if (to != null && !toVisible && fromVisible) {
            Player owner = playerFromView(to.player());
            if (owner != null && owner != viewer) {
                addKnown(t.lastKnownName, owner, to.zoneType());
                knownById.put(t.engineId, knownKey(t.lastKnownName, owner, to.zoneType()));
            }
        }
    }

    private static String knownKey(String name, Player owner, ZoneType zone) {
        return owner.getName() + "|" + zone + "|" + name;
    }

    /** Records that the seat now knows {@code name} is in {@code owner}'s {@code zone}. The queued unseen exits are
     *  settled first (their own events completed), so a card learned after one of them is not dated before it. */
    private void addKnown(String name, Player owner, ZoneType zone) {
        settleHiddenExits();
        learnKnown(name, owner, zone);
    }

    /** As {@link #addKnown} with the queue left as it is (called while it is being settled). */
    private void learnKnown(String name, Player owner, ZoneType zone) {
        if (name == null || name.isEmpty() || owner == null || zone == null) return;
        KnownLoc k = knownHidden.get(knownKey(name, owner, zone));
        if (k == null) {
            k = new KnownLoc(name, owner, zone);
            k.since = unseenCount(owner, zone);
            knownHidden.put(knownKey(name, owner, zone), k);
        }   // another copy joining a "may be gone" entry keeps it "may be gone": knowledge may only be lost
        k.count++;
        k.turn = safeTurn();
    }

    private void removeKnown(String name, Player owner, ZoneType zone) {
        if (name == null || owner == null || zone == null) return;
        String key = knownKey(name, owner, zone);
        KnownLoc k = knownHidden.get(key);
        if (k == null) return;
        if (--k.count <= 0) knownHidden.remove(key);
    }

    private static String zoneWord(ZoneType zt) {
        if (zt == null) return "?";
        return zt == ZoneType.Hand ? "hand" : zt == ZoneType.Library ? "library" : zt.name().toLowerCase(Locale.ROOT);
    }

    /** The cards on top of the seat's own library that the seat placed or saw there (scry, surveil, Ponder,
     *  Brainstorm), top first, as a player keeps track of them (MTGA shows the same). Invalidated by EVENTS
     *  ({@link #noteOwnLibrary}), never kept by matching names: a card leaving drops off (a draw, a mill), a move
     *  within the library or a card entering it keeps only the known cards above both places it touched (the seat's
     *  own ordering excepted), and a shuffle forgets it all ({@link #onShuffle}). A read also forgets it when the
     *  top cards are not these objects by card id, so it never claims more than the seat knows. */
    private final List<Card> ownTop = new ArrayList<>();
    /** Ids of the cards the seat itself just ordered onto its library (scry, surveil, Ponder, Brainstorm): their next
     *  move into or within its library is the one it chose. */
    private final Set<Integer> topMoves = new HashSet<>();

    /** The seat now knows these cards are on top of its library, top first, above the {@code keepBelow} known
     *  cards it already had there (0 when the new cards replace the old top, as a Ponder does). */
    void learnOwnTop(List<Card> topFirst, boolean keepOld, int replaced) {
        settleTopLeaves();
        snapOwnLibrary();
        List<Card> below = new ArrayList<>();
        if (keepOld) below.addAll(ownTop.subList(Math.min(replaced, ownTop.size()), ownTop.size()));
        ownTop.clear();
        ownTop.addAll(topFirst);
        ownTop.addAll(below);
        for (Card c : topFirst) topMoves.add(c.getId());
    }

    /** Ids of the cards the seat itself picked into its own library (a tutor's search): a move of one of them onto
     *  the top makes it the known top card. Kept through the shuffle a tutor runs before the move. */
    private final Set<Integer> pickedMoves = new HashSet<>();

    /** The seat picked this card of its own library to put back into it (Vampiric Tutor: shuffle, then on top). */
    void notePickedToLibrary(Card c) {
        pickedMoves.add(c.getId());
        snapOwnLibrary();
    }

    /** A shuffle: the seat knows nothing of its library's order, top or bottom. */
    void forgetOwnTop() {
        ownTop.clear(); ownBottom.clear(); scryMoves.clear(); topMoves.clear(); topLeaves.clear(); snapOwnLibrary();
    }

    /** A known top card that left the library, and the ids of the known cards that were below it then. */
    private record TopLeave(int id, List<Integer> below) {}
    private final List<TopLeave> topLeaves = new ArrayList<>();

    /** Audit item 4: a known card that left the run by a move whose identity is hidden from the seat (a rival's
     *  face-down exile, a rival's hand) takes the known cards below it with it: the seat knows a card left but not
     *  which, and the names still shown would say which. A visible leave (a draw, a face-up exile, a mill) keeps
     *  the rest. Settled at a read, not at the event: the engine turns an exiled card face down after the move. */
    private void settleTopLeaves() {
        for (TopLeave l : topLeaves) {
            Card c = null;
            try { c = game.findById(l.id()); } catch (Exception e) { Swallow.note("SeatObservation.settleTopLeaves", e); }
            if (c == null || !identityKnown(c)) ownTop.removeIf(x -> l.below().contains(x.getId()));
        }
        topLeaves.clear();
    }

    /** Every shuffle of the viewer's library, by the engine's own event (Player.shuffle fires it after setCards, which
     *  fires no zone event). The controller's cheatShuffle is no hook for it: while another player controls the seat
     *  (Mindslaver) Player.shuffle asks THAT player's controller, and the seat's record outlived the shuffle; with
     *  the same card left on top by chance, the read-time id check passed. The viewer is the only player whose
     *  library order this observer records. */
    @Subscribe
    public void onShuffle(GameEventShuffle ev) {
        try {
            if (!live() || ev == null || ev.player() == null) return;
            if (playerFromView(ev.player()) == viewer) forgetOwnTop();
        } catch (Exception e) { forgetOwnTop(); Swallow.note("SeatObservation.onShuffle", e); }
    }

    /** The cards at the bottom of the seat's own library that the seat put there itself (a scry), top to bottom: the
     *  preview's copy keeps them there (a simulated draw cannot draw a card the seat knows is at the bottom). Kept for
     *  the copy only, not shown. Invalidated by EVENTS, never rescued by names ({@link #noteOwnLibrary}): kept through
     *  draws, mills and exiles from the top and cards put on top; dropped by a shuffle, any move within the library
     *  but the recording scry's own, a card entering other than on top, or one leaving other than from the top. A
     *  read drops it as well when the bottom cards are not these objects (by card id). */
    private final List<Card> ownBottom = new ArrayList<>();
    /** Ids of the cards of the seat's own scry, whose next move within its library is the one the seat chose. */
    private final Set<Integer> scryMoves = new HashSet<>();
    /** Ids of the seat's library, top first, as of the last event that touched it (where a card left from). */
    private final List<Integer> ownLibrarySnap = new ArrayList<>();

    /** The seat just scried: {@code toBottom} go on the bottom of its library in the order the engine moves them (each
     *  one below the last), under the bottom cards it already knew; {@code toTop} go back on top. */
    void learnOwnBottom(List<Card> toBottom, List<Card> toTop) {
        snapOwnLibrary();
        ownBottom.addAll(toBottom);
        for (Card c : toBottom) { scryMoves.add(c.getId()); topMoves.add(c.getId()); }
        for (Card c : toTop) scryMoves.add(c.getId());
    }

    private void snapOwnLibrary() {
        ownLibrarySnap.clear();
        try { for (Card c : viewer.getCardsIn(ZoneType.Library)) ownLibrarySnap.add(c.getId()); }
        catch (Exception e) { Swallow.note("SeatObservation.snapOwnLibrary", e); }
    }

    /** A card moved into, out of or within the seat's own library: what the seat knows of the order survives only
     *  moves that cannot have changed it unseen. The event carries no position, so the card's place before (the
     *  snapshot) and after (the library now: the event bus delivers synchronously) is read. */
    private void noteOwnLibrary(GameEventCardChangeZone ev) {
        try {
            boolean fromLib = ev.from() != null && ev.from().zoneType() == ZoneType.Library
                    && playerFromView(ev.from().player()) == viewer;
            boolean toLib = ev.to() != null && ev.to().zoneType() == ZoneType.Library
                    && playerFromView(ev.to().player()) == viewer;
            if (!fromLib && !toLib) return;
            if (ownBottom.isEmpty() && scryMoves.isEmpty() && ownTop.isEmpty() && topMoves.isEmpty()
                    && pickedMoves.isEmpty()) {
                ownLibrarySnap.clear();
                return;
            }
            int id = ev.card().getId();
            int oldIdx = fromLib ? ownLibrarySnap.indexOf(id) : -1, newIdx = -1, i = 0;
            if (toLib) for (Card c : viewer.getCardsIn(ZoneType.Library)) { if (c.getId() == id) newIdx = i; i++; }
            boolean byScry = scryMoves.remove(id), bySeat = topMoves.remove(id);
            if (pickedMoves.remove(id) && toLib && newIdx == 0) {   // the seat's own pick, now on top
                if (fromLib && oldIdx < 0) ownTop.clear();   // from an unknown place: the rest may have moved
                ownTop.removeIf(c -> c.getId() == id);
                ownTop.add(0, viewer.getCardsIn(ZoneType.Library).get(0));
                int bottomFrom = ownLibrarySnap.size() - ownBottom.size();   // the known bottom run in the snapshot
                if (fromLib && oldIdx < 0) ownBottom.clear();
                else if (fromLib && oldIdx >= bottomFrom) ownBottom.removeIf(c -> c.getId() == id);
                snapOwnLibrary();
                return;
            }
            if (fromLib && !toLib) {   // a known card left: the rest keep order if the seat sees which (next read)
                for (int k = 0; k < ownTop.size(); k++) {
                    if (ownTop.get(k).getId() != id) continue;
                    List<Integer> below = new ArrayList<>();
                    for (Card c : ownTop.subList(k + 1, ownTop.size())) below.add(c.getId());
                    topLeaves.add(new TopLeave(id, below));
                    ownTop.remove(k);
                    break;
                }
            }
            else if (!bySeat) {   // known: only the cards above every place this move touched
                int keep = toLib && newIdx >= 0 ? newIdx : 0;
                if (fromLib) keep = oldIdx < 0 ? 0 : Math.min(keep, oldIdx);
                if (keep < ownTop.size()) ownTop.subList(keep, ownTop.size()).clear();
            }
            if (fromLib && !toLib) {   // left: from the top (a draw, mill, exile) only
                if (oldIdx == 0) ownBottom.removeIf(c -> c.getId() == id);
                else ownBottom.clear();
            } else if (!byScry && (fromLib || newIdx != 0)) ownBottom.clear();   // a reorder, or under the top
            snapOwnLibrary();
        } catch (Exception e) { ownTop.clear(); ownBottom.clear(); Swallow.note("SeatObservation.noteOwnLibrary", e); }
    }

    /** How many cards at the bottom of its library the seat knows in order, for a preview. */
    int knownBottomCount() {
        scryMoves.clear();   // a read comes after the scry's own moves
        List<Card> lib = new ArrayList<>(viewer.getCardsIn(ZoneType.Library));
        int k = ownBottom.size(), n = lib.size();
        boolean same = k <= n;
        for (int i = 0; same && i < k; i++) same = ownBottom.get(i).getId() == lib.get(n - k + i).getId();
        if (!same) ownBottom.clear();
        return ownBottom.size();
    }

    /** The line under the library top for the cards the seat put at the bottom of its library (a scry, a London
     *  mulligan), bottom last, or "" when it knows none ({@link #knownBottomCount} drops what is no longer there). */
    String ownBottomText() {
        if (knownBottomCount() == 0) return "";
        StringBuilder b = new StringBuilder("  library bottom (known to you, bottom last): ");
        for (int i = 0; i < ownBottom.size(); i++) b.append(i == 0 ? "" : ", ").append(ownBottom.get(i).getName());
        return b.append('\n').toString();
    }

    /** The ids of the cards the seat saw when it last looked through its whole library (a search): from then on those
     *  of them still in the library are shown once, as a current line, instead of a dump of the library in the history
     *  at every search (critique O1). Cards that entered the library since are not shown: the seat never saw them. */
    private final Map<Integer, String> ownLibrarySeen = new HashMap<>();

    /** A search of the seat's own library: what it saw, by card id (and the name it saw), at the time it looked. */
    void noteOwnLibrarySearch(Iterable<Card> seen) {
        ownLibrarySeen.clear();
        for (Card c : seen) ownLibrarySeen.put(c.getId(), safeName(c));
    }

    /** The library line ({@link #ownLibrarySeen}); "" before a search and once none of what was seen is left. */
    String ownLibraryText() {
        if (ownLibrarySeen.isEmpty()) return "";
        Map<String, Integer> counts = new java.util.TreeMap<>();
        forge.game.card.CardCollectionView lib = viewer.getCardsIn(ZoneType.Library);
        Set<Integer> inLib = new HashSet<>();
        for (Card c : lib) inLib.add(c.getId());
        int known = 0, unseen = 0;
        // A seen card that left where the seat can identify it (drawn, milled face up, cast) is dropped for good; one
        // that left unseen (the rival's Gonti exiling it face down) keeps its name: the seat never saw which card
        // went, only that one did (audit 4, item 2).
        for (java.util.Iterator<Map.Entry<Integer, String>> it = ownLibrarySeen.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<Integer, String> e = it.next();
            if (!inLib.contains(e.getKey())) {
                Card c = null;
                try { c = game.findById(e.getKey()); } catch (Exception x) { Swallow.note("SeatObservation.ownLibraryText#1", x); }
                if (c != null && identityKnown(c)) { it.remove(); continue; }
                unseen++;
            } else known++;
            counts.merge(e.getValue(), 1, Integer::sum);
        }
        if (known == 0) return "";   // every card it saw has left the library: nothing to show under a header
        StringBuilder b = new StringBuilder("  library (").append(known).append(known == lib.size() ? "" : " of " + lib.size())
                .append(" cards, unordered, as you saw it when you searched it, minus what has left it since");
        if (unseen > 0) b.append("; ").append(unseen).append(" of the cards you saw left it unseen, so ")
                .append(unseen == 1 ? "one" : String.valueOf(unseen)).append(" of these names may no longer be there");
        b.append("): ");
        int i = 0;
        for (Map.Entry<String, Integer> e : counts.entrySet())
            b.append(i++ == 0 ? "" : ", ").append(e.getKey()).append(e.getValue() > 1 ? " x" + e.getValue() : "");
        return b.append('\n').toString();
    }

    /** How many cards from the top of its library the seat knows in order (the library top line), for a preview. */
    int knownTopCount() {
        ownTopText();   // drops what is no longer on top
        return ownTop.size();
    }

    /** The cards the seat knows are in each opponent's hand, by player name (KNOWN IN HIDDEN ZONES), for a preview. */
    Map<String, List<String>> knownInHands() {
        settleHiddenExits();
        pruneEmptyHands();
        Map<String, List<String>> out = new HashMap<>();
        for (KnownLoc k : knownHidden.values())
            if (k.owner != viewer && k.zone == ZoneType.Hand && !mayBeGone(k))
                for (int i = 0; i < Math.max(1, k.count); i++) out.computeIfAbsent(k.owner.getName(), n -> new ArrayList<>()).add(k.name);
        return out;
    }

    /** The line under the seat's hand, or "" when it knows nothing about its library's order. */
    String ownTopText() {
        settleTopLeaves();
        // A pick is good only until the next read: its move comes in the same resolution, and one that never
        // moved must not make a later unseen move of that card look like the seat's own.
        pickedMoves.clear();
        if (ownTop.isEmpty()) return "";
        topMoves.clear();   // a read comes after the seat's own moves
        List<Card> lib = new ArrayList<>(viewer.getCardsIn(ZoneType.Library));
        Set<Integer> inLib = new HashSet<>();
        for (Card c : lib) inLib.add(c.getId());
        ownTop.removeIf(c -> !inLib.contains(c.getId()));   // a known card that left: the others keep their order
        boolean same = ownTop.size() <= lib.size();
        for (int i = 0; same && i < ownTop.size(); i++) same = ownTop.get(i).getId() == lib.get(i).getId();
        if (!same) ownTop.clear();   // by identity, never by name: an unseen change forgets it all
        if (ownTop.isEmpty()) return "";
        StringBuilder b = new StringBuilder("  library top (known to you, top first): ");
        for (int i = 0; i < ownTop.size(); i++) b.append(i == 0 ? "" : ", ").append(i + 1).append(") ").append(ownTop.get(i).getName());
        return b.append('\n').toString();
    }

    /** The KNOWN IN HIDDEN ZONES block. Empty when nothing is known, so a seat that has learned
     *  nothing sees no extra line (and the section cannot be mistaken for engine truth). */
    /** A hand with no cards holds none of the cards the seat knew in it. */
    private void pruneEmptyHands() {
        knownHidden.values().removeIf(k -> k.zone == ZoneType.Hand && k.owner.getCardsIn(ZoneType.Hand).isEmpty());
    }

    /** True when a card left this known card's zone unseen after the seat learned it was there. */
    private boolean mayBeGone(KnownLoc k) {
        return unseenExits.getOrDefault(k.owner.getName() + "'s " + zoneWord(k.zone), 0) > k.since;
    }

    private static void appendKnown(StringBuilder b, List<KnownLoc> ks) {
        boolean first = true;
        for (KnownLoc k : ks) {
            if (!first) b.append(", ");
            first = false;
            b.append(k.name);
            if (k.count > 1) b.append(" x").append(k.count);
            b.append(" (T").append(k.turn).append(')');
        }
    }

    private String knownHiddenText() {
        settleHiddenExits();
        pruneEmptyHands();
        if (knownHidden.isEmpty()) return "";
        LinkedHashMap<String, List<KnownLoc>> groups = new LinkedHashMap<>();
        for (KnownLoc k : knownHidden.values()) {
            groups.computeIfAbsent(k.owner.getName() + "'s " + zoneWord(k.zone), x -> new ArrayList<>()).add(k);
        }
        StringBuilder b = new StringBuilder("KNOWN IN HIDDEN ZONES (harness record: you SAW these move there, or they were "
                + "revealed to you — this is your knowledge, not engine truth; you may be able to act on it, "
                + "and it is dropped once you see the card leave):\n");
        for (Map.Entry<String, List<KnownLoc>> e : groups.entrySet()) {
            b.append("  ").append(e.getKey()).append(": ");
            List<KnownLoc> plain = new ArrayList<>(), stale = new ArrayList<>();
            int oldest = Integer.MAX_VALUE;
            for (KnownLoc k : e.getValue()) {
                if (mayBeGone(k)) { stale.add(k); oldest = Math.min(oldest, k.since); } else plain.add(k);
            }
            appendKnown(b, plain);
            if (!stale.isEmpty()) {
                KnownLoc k0 = stale.get(0);
                int gone = unseenExits.getOrDefault(e.getKey(), 0) - oldest;
                b.append(plain.isEmpty() ? "" : "; but ").append(gone).append(gone == 1 ? " card" : " cards")
                 .append(" left unseen (face down or to a hidden zone) since you learned of these, so any of them may be")
                 .append(" gone: ");
                appendKnown(b, stale);
                b.append("; it now holds ").append(k0.owner.getCardsIn(k0.zone).size()).append(" cards");
            }
            b.append('\n');
        }
        return b.toString();
    }

    /** What this seat has already spent or used THIS TURN, stated as explicit facts. A model cannot
     *  infer legality from absence (AbsenceBench): it must be TOLD the land drop is gone, rather than
     *  left to notice the missing menu entry — the "played a second land" class of error. Rendered
     *  last, beside the decision, because that is where the attention is. */
    /** The entries of a "Name, Name x2" list whose name is not on {@code p}'s battlefield now. */
    private static String notInPlay(String list, Player p) {
        if (list.isEmpty()) return list;
        Set<String> inPlay = new HashSet<>();
        for (Card c : p.getCardsIn(ZoneType.Battlefield)) inPlay.add(c.getName());
        List<String> out = new ArrayList<>();
        for (String e : list.split(", ")) if (!inPlay.contains(e.replaceAll(" x\\d+$", ""))) out.add(e);
        return String.join(", ", out);
    }

    private String spentThisTurn() {
        // Only on the seat's own turn: on the opponent's turn and at upkeep "attackers declared none" read as a choice
        // already made (critique O13).
        try { if (game.getPhaseHandler().getPlayerTurn() != viewer) return ""; } catch (Exception ignore) { Swallow.note("SeatObservation.spentThisTurn#1", ignore); }
        StringBuilder b = new StringBuilder("SPENT THIS TURN: ");
        boolean any = false;
        try {
            int played = viewer.getLandsPlayedThisTurn();
            boolean infinite = viewer.getMaxLandPlaysInfinite();
            int max = infinite ? Integer.MAX_VALUE : viewer.getMaxLandPlays();
            b.append("land drop ").append(infinite || played < max
                    ? "AVAILABLE (" + played + "/" + (infinite ? "inf" : max) + ")"
                    : "USED (" + played + "/" + max + ")");
            any = true;
        } catch (Exception ignore) { Swallow.note("SeatObservation.spentThisTurn#2", ignore); }
        try {
            if (any) b.append(" | ");
            b.append("spells cast ").append(viewer.getSpellsCastThisTurn());
            any = true;
        } catch (Exception ignore) { Swallow.note("SeatObservation.spentThisTurn#3", ignore); }
        try {
            if (any) b.append(" | ");
            java.util.List<Card> atk = viewer.getCreaturesAttackedThisTurn();
            boolean pastAttack = game.getPhaseHandler().getPhase() != null
                    && game.getPhaseHandler().getPhase().isAfter(PhaseType.COMBAT_DECLARE_ATTACKERS);
            b.append(atk == null || atk.isEmpty() ? (pastAttack ? "no attack this turn" : "no attack declared yet")
                    : "attackers declared " + atk.size());
            any = true;
        } catch (Exception ignore) { Swallow.note("SeatObservation.spentThisTurn#4", ignore); }
        return any ? b.append('\n').toString() : "";
    }

    /** Deterministic ENGINE ARITHMETIC the model would otherwise get wrong, stated as FACTS and
     *  labelled as the engine's estimates. It uses only honest primitives — each side's own creatures
     *  and untapped mana, all public — and deliberately never consults {@code GameStateEvaluator},
     *  which is perfect-information and non-adversarial (the opponent never casts a new spell in its
     *  search), nor mutates the live game. canAttackNextTurn is used so the race is meaningful at
     *  every priority window, not only inside the declare-attackers step. */
    private String facts() {
        if (MultiSeat.many(game)) return factsEach();
        Player opp = null;
        for (Player o : viewer.getOpponents()) { opp = o; break; }
        if (opp == null) return "";
        StringBuilder b = new StringBuilder();
        clock(viewer, opp, "your next combat", b);
        clock(opp, viewer, "their next combat", b);
        try {
            int mana = forge.ai.ComputerUtilMana.getAvailableManaEstimate(opp);
            if (b.length() > 0) b.append(" | ");
            b.append("they can make up to ").append(mana).append(" mana at instant speed right now");
        } catch (Exception ignore) { Swallow.note("SeatObservation.facts#1", ignore); }
        return estimates(b);
    }

    /** Named for what it is: Forge AI's estimators (sumDamageIfUnblocked, getAvailableManaEstimate), not facts of the
     *  rules engine (critique O8: it was headed "FACTS (engine estimates, not truth)"). */
    private static String estimates(StringBuilder b) {
        return b.length() == 0 ? "" : "ESTIMATES (Forge AI's arithmetic, not certain): " + b + '\n';
    }

    /** {@link #facts} with several opponents: the clocks between you and each one, and each one's instant-speed mana,
     *  each opponent named. */
    private String factsEach() {
        StringBuilder b = new StringBuilder();
        for (Player opp : viewer.getOpponents()) {
            clock(viewer, opp, "your next combat against " + opp.getName(), b);
            clock(opp, viewer, opp.getName() + "'s next combat against you", b);
            try {
                int mana = forge.ai.ComputerUtilMana.getAvailableManaEstimate(opp);
                if (b.length() > 0) b.append(" | ");
                b.append(opp.getName()).append(" can make up to ").append(mana).append(" mana at instant speed right now");
            } catch (Exception ignore) { Swallow.note("SeatObservation.factsEach#1", ignore); }
        }
        return estimates(b);
    }

    /** Unblocked damage a side could deal in its NEXT combat, and the life left after it. */
    private void clock(Player from, Player to, String label, StringBuilder b) {
        try {
            if (!combatBeforeLimit(from)) {
                if (b.length() > 0) b.append(" | ");
                b.append(label).append(": none before the puzzle's turn limit");
                return;
            }
            List<Card> legal = new ArrayList<>();
            for (Card c : from.getCreaturesInPlay())
                if (forge.game.combat.CombatUtil.canAttackNextTurn(c, to)) legal.add(c);
            if (legal.isEmpty()) return;
            int dmg = forge.ai.ComputerUtilCombat.sumDamageIfUnblocked(legal, to);
            if (b.length() > 0) b.append(" | ");
            // What it would deal if nothing blocks, beside the life it would meet: never "= LETHAL", which ignored
            // blockers (critique P4).
            b.append(label).append(": ").append(legal.size()).append(" attacker(s) dealing ").append(dmg)
             .append(" if none is blocked; ").append(to == viewer ? "YOUR" : MultiSeat.many(game) ? to.getName() + "'s" : "their")
             .append(" life ").append(to.getLife());
        } catch (Exception ignore) { Swallow.note("SeatObservation.clock#1", ignore); }
    }

    /** Whether `from` still has a combat before a puzzle's last turn ends the game (#398: on the limit turn after
     *  combat, a lethal "next combat" was a combat the game never reaches). From the end-of-combat step on, this
     *  turn's combat is over. True outside puzzles. Turns alternate between the two players; an extra turn is not
     *  counted. */
    private boolean combatBeforeLimit(Player from) {
        int last = LlmSpikeGui.puzzleLastTurn;
        if (last < 0) return true;
        PhaseHandler ph = game.getPhaseHandler();
        int turn = ph.getTurn();
        boolean active = ph.getPlayerTurn() == from;
        if (active && turn <= last && (ph.getPhase() == null || ph.getPhase().isBefore(PhaseType.COMBAT_END)))
            return true;
        return turn + (active ? 2 : 1) <= last;
    }

    private Player playerFromView(PlayerView v) {
        if (v == null) return null;
        if (v == viewer.getView()) return viewer;
        for (Player p : game.getPlayers()) if (p.getView() == v) return p;
        return null;
    }

    private boolean zoneViewVisible(ZoneView zv) {
        if (zv == null) return true;
        return zoneVisible(zv.zoneType(), playerFromView(zv.player()));
    }

    /** Handle of a card the viewer has already observed, or -1. Never assigns. */
    int handleOf(Card c) {
        Tracked t = byEngineId.get(c.getId());
        return t == null || t.pendingNew || t.timestamp != c.getGameTimestamp() ? -1 : t.handle;
    }

    private Tracked sight(Card c, boolean known) {
        int id = c.getId();
        long ts = c.getGameTimestamp();
        Tracked t = byEngineId.get(id);
        if (t == null) {
            t = register(id, ts, -1);
        } else if (t.pendingNew || t.timestamp != ts) {
            t = register(id, ts, t.linkAllowed ? t.handle : -1);
        }
        if (known) t.lastKnownName = c.getName();
        t.lastZone = zoneTypeOf(c);
        if (t.trail.isEmpty()) t.trail.add("T" + safeTurn() + ": first seen in " + zoneWord(t.lastZone));
        return t;
    }

    private Tracked register(int id, long ts, int predecessor) {
        Tracked t = new Tracked(id, nextHandle++, ts, predecessor);
        t.createdTurn = safeTurn();
        // A publicly linked move continues the SAME object, so it continues the same history.
        if (predecessor >= 0) {
            Tracked prev = byHandle.get(predecessor);
            if (prev != null) t.trail.addAll(prev.trail);
        }
        byEngineId.put(id, t);
        byHandle.put(t.handle, t);
        return t;
    }

    // ---- object rendering ---------------------------------------------------------------------

    /** Full label for a menu candidate or a state line. {@code presented} means the engine handed the
     *  viewer this card explicitly (a revealed hand, a searched library): the zone rule is waived, the
     *  face-down rule is not. Presenting a card from a hidden zone is itself a reveal and is recorded. */
    String describe(Card c, boolean presented) {
        boolean zoneOk = mayLook(c);
        boolean known = presented ? faceKnown(c) : identityKnown(c);
        if (presented && !zoneOk && known) notePresented(c);
        Tracked t = sight(c, known);
        StringBuilder s = new StringBuilder();
        ZoneType zt = zoneTypeOf(c);
        boolean inPlay = zt == ZoneType.Battlefield;
        boolean onStack = zt == ZoneType.Stack;
        if (known) {
            String n = safeName(c);
            s.append(n.isEmpty() ? "(unnamed " + typeLine(c) + ")" : n);
            if (c.isFaceDown()) s.append(" [face-down, you may look]");
        } else {
            s.append(unknownRef(c));
        }
        if (known && !c.isLand() && !inPlay) {
            String mc = PlayerControllerLLM.costStr(c);
            if (mc != null) s.append(' ').append(mc);
        }
        if (c.isCreature() && (inPlay || onStack || known)) {
            s.append(' ').append(c.getNetPower()).append('/').append(c.getNetToughness());
            // A changed P/T says so: a pumped 2/2 read as a 5/5 (critique O15).
            try {
                if (inPlay && (c.getNetPower() != c.getBasePower() || c.getNetToughness() != c.getBaseToughness()))
                    s.append(" (base ").append(c.getBasePower()).append('/').append(c.getBaseToughness()).append(')');
            } catch (Exception ignore) { Swallow.note("SeatObservation.describe#1", ignore); }
        }
        if (inPlay) {
            if (c.isPlaneswalker()) { try { s.append(" [loyalty ").append(c.getCurrentLoyalty()).append(']'); } catch (Exception ignore) { Swallow.note("SeatObservation.describe#2", ignore); } }
            s.append(c.isTapped() ? " [tapped]" : " [untapped]");
            if (c.isSick()) s.append(" [sick]");
            try { if (c.isPhasedOut()) s.append(" [phased out]"); } catch (Exception ignore) { Swallow.note("SeatObservation.describe#3", ignore); }
            // Who owns a permanent another player controls (audit 6, item 7): it goes back to its owner.
            try {
                if (c.getOwner() != null && c.getOwner() != c.getController())
                    s.append(" [owned by ").append(c.getOwner() == viewer ? "you" : c.getOwner().getName()).append(']');
            } catch (Exception ignore) { Swallow.note("SeatObservation.describe#12", ignore); }
            String cts = counters(c);
            if (!cts.isEmpty()) s.append(" [").append(cts).append(']');
            try { int dmg = c.getDamage(); if (dmg > 0) s.append(" [damage ").append(dmg).append(']'); } catch (Exception ignore) { Swallow.note("SeatObservation.describe#4", ignore); }
            if (known) {
                String kw = keywords(c);
                if (!kw.isEmpty()) s.append(" [").append(kw).append(']');
                s.append(statusMarks(c));
                List<String> granted = engineTexts(grantedTexts(c));
                if (!granted.isEmpty()) {
                    String g = String.join("; ", granted);
                    s.append(g.length() <= 80 ? " [granted: " + g + "]" : " [+granted abilities: inspect it]");
                }
                s.append(chosen(c));
            }
            try {
                GameEntity to = c.getEntityAttachedTo();
                if (to instanceof Card) s.append(" [attached to ").append(shortRef((Card) to)).append(']');
                else if (to instanceof Player) s.append(" [attached to ").append(((Player) to).getName()).append(']');
            } catch (Exception ignore) { Swallow.note("SeatObservation.describe#5", ignore); }
            try {
                if (c.hasCardAttachments()) {
                    StringBuilder a = new StringBuilder();
                    for (Card att : c.getAttachedCards()) { if (a.length() > 0) a.append(", "); a.append(shortRef(att)); }
                    if (a.length() > 0) s.append(" [has attached: ").append(a).append(']');
                }
            } catch (Exception ignore) { Swallow.note("SeatObservation.describe#6", ignore); }
        } else if (c.isCreature() && !known && onStack) {
            // nothing more: a face-down spell shows only what a face-down spell shows
        } else if (known && (zt == ZoneType.Exile || zt == ZoneType.Graveyard || zt == ZoneType.Command)) {
            // Counters and the way a card waits outside the battlefield, all public: a suspended Ancestral Vision's time
            // counters were not shown, so neither player could see when it resolves (surface check).
            String cts = counters(c);
            if (!cts.isEmpty()) s.append(" [").append(cts).append(']');
            try { if (zt == ZoneType.Exile && c.hasSuspend() && c.getCounters(CounterEnumType.TIME) > 0) s.append(" [suspended]"); } catch (Exception ignore) { Swallow.note("SeatObservation.describe#7", ignore); }
            try { if (c.isOnAdventure()) s.append(" [on an adventure: may be cast as the creature]"); } catch (Exception ignore) { Swallow.note("SeatObservation.describe#8", ignore); }
            try { if (c.isForetold()) s.append(" [foretold]"); } catch (Exception ignore) { Swallow.note("SeatObservation.describe#9", ignore); }
            try { if (c.isPlotted()) s.append(" [plotted]"); } catch (Exception ignore) { Swallow.note("SeatObservation.describe#10", ignore); }
            if (zt == ZoneType.Command) { String e = engineText(effectText(c)); if (!e.isEmpty()) s.append(" [does: ").append(e).append(']'); }
            try {
                Card w = zt == ZoneType.Exile ? c.getExiledWith() : null;
                if (w != null && w.isInZone(ZoneType.Battlefield) && w.getExiledCards().contains(c))
                    s.append(" [exiled with ").append(shortRef(w)).append("]");
            } catch (Exception ignore) { Swallow.note("SeatObservation.describe#11", ignore); }
        }
        s.append(" @").append(t.handle);
        if (t.showWas(safeTurn())) s.append(" (was @").append(t.predecessor).append(')');
        return s.toString();
    }

    /** What a permanent was made to remember, all public: a token; the card it names (Pithing Needle); the type, colour,
     *  player or number chosen as it entered (Cavern of Souls); the cards it imprinted (Chrome Mox's colour). None of
     *  it was shown: a Needle on Jace read "Pithing Needle [untapped]" (surface check). */
    private String chosen(Card c) {
        StringBuilder b = new StringBuilder();
        try {
            String copied = tokenCopyOf(c);
            if (copied != null) b.append(" [token copy of ").append(copied).append(']');
            else if (c.isToken()) b.append(" [token]");
        } catch (Exception ignore) { Swallow.note("SeatObservation.chosen#1", ignore); }
        try { List<String> n = c.getNamedCards(); if (n != null && !n.isEmpty()) b.append(" [named: ").append(String.join(", ", n)).append(']'); } catch (Exception ignore) { Swallow.note("SeatObservation.chosen#2", ignore); }
        try { String t = c.getChosenType(); if (t != null && !t.isEmpty()) b.append(" [chosen type: ").append(t).append(']'); } catch (Exception ignore) { Swallow.note("SeatObservation.chosen#3", ignore); }
        try {
            List<String> cols = new ArrayList<>();
            for (String col : c.getChosenColors()) cols.add(col);
            if (!cols.isEmpty()) b.append(" [chosen colour: ").append(String.join(", ", cols)).append(']');
        } catch (Exception ignore) { Swallow.note("SeatObservation.chosen#4", ignore); }
        try { Player p = c.getChosenPlayer(); if (p != null) b.append(" [chosen player: ").append(p == viewer ? "you" : p.getName()).append(']'); } catch (Exception ignore) { Swallow.note("SeatObservation.chosen#5", ignore); }
        try { Integer n = c.getChosenNumber(); if (n != null) b.append(" [chosen number: ").append(n).append(']'); } catch (Exception ignore) { Swallow.note("SeatObservation.chosen#6", ignore); }
        try {
            List<String> imp = new ArrayList<>();
            for (Card i : c.getImprintedCards()) imp.add(identityKnown(i) ? shortRef(i) : "a face-down card");
            if (!imp.isEmpty()) b.append(" [imprinted: ").append(String.join(", ", imp)).append(']');
        } catch (Exception ignore) { Swallow.note("SeatObservation.chosen#7", ignore); }
        // What it holds in exile "until it leaves the battlefield" (Banishing Light, Oblivion Ring, Fiend Hunter): the
        // engine's exiled-with link, public for a face-up card (audit 6, item 2). Imprinted cards are listed above.
        try {
            List<String> held = new ArrayList<>();
            int faceDown = 0;
            for (Card e : c.getExiledCards()) {
                if (!e.isInZone(ZoneType.Exile) || c.getImprintedCards().contains(e)) continue;
                if (identityKnown(e)) held.add(shortRef(e)); else faceDown++;
            }
            if (faceDown > 0) held.add(faceDown == 1 ? "a face-down card" : faceDown + " face-down cards");
            if (!held.isEmpty()) b.append(" [exiled with it: ").append(String.join(", ", held)).append(']');
        } catch (Exception ignore) { Swallow.note("SeatObservation.chosen#8", ignore); }
        return b.toString();
    }

    /** A card whose identity the seat may not know: a face-down card by its public face-down type line, a face-up
     *  card in a hidden zone as only a hidden card there (its type line named it; audit 4, item 7). */
    private String unknownRef(Card c) {
        if (c.isFaceDown()) return "face-down " + typeLine(c);
        ZoneType zt = zoneTypeOf(c);
        Player owner = zoneOwnerOf(c);
        return "a hidden card" + (zt == null ? "" : " in " + (owner == viewer ? "your " : owner == null ? "" : "an opponent's ")
                + zt.name().toLowerCase(Locale.ROOT));
    }

    /** Compact reference for cross-references (attachments, targets, combat): identity + P/T + handle. */
    String shortRef(Card c) {
        boolean known = identityKnown(c);
        Tracked t = sight(c, known);
        StringBuilder s = new StringBuilder();
        if (known) {
            String n = safeName(c);
            s.append(n.isEmpty() ? "(unnamed " + typeLine(c) + ")" : n);
        } else {
            s.append(unknownRef(c));
        }
        // A face-down card off the battlefield (foretold, plotted, a hidden exile) is a 2/2 only in Forge's face-down
        // state: "Saw It Coming 2/2" named a counterspell as a creature (surface check).
        boolean faceDownAway = c.isFaceDown() && !c.isInZone(ZoneType.Battlefield);
        if (c.isCreature() && !faceDownAway && (known || c.isFaceDown())) s.append(' ').append(c.getNetPower()).append('/').append(c.getNetToughness());
        s.append(" @").append(t.handle);
        return s.toString();
    }

    /** The engine revealed {@code cards} of {@code owner}'s {@code zone} to the seat (a Duress, "reveal your hand").
     *  When they are the WHOLE of an opponent's hidden hand, what the seat knows of that hand is reset to exactly these
     *  cards, each learned now (all plain): a card gone since an earlier reveal is dropped and none is counted twice.
     *  A partial reveal is learned card by card as it is described ({@link #learnPresented}). */
    void noteRevealed(Iterable<Card> cards, ZoneType zone, Player owner) {
        try {
            if (cards == null || owner == null || owner == viewer || zone != ZoneType.Hand || zoneVisible(zone, owner)) return;
            Map<Integer, Card> shown = new LinkedHashMap<>();
            for (Card c : cards) {
                if (c == null || zoneTypeOf(c) != zone || zoneOwnerOf(c) != owner || !faceKnown(c)) return;
                shown.put(c.getId(), c);
            }
            if (shown.isEmpty() || shown.size() < owner.getCardsIn(zone).size()) return;   // partial
            settleHiddenExits();
            String prefix = owner.getName() + "|" + zone + "|";
            knownHidden.keySet().removeIf(k -> k.startsWith(prefix));
            knownById.values().removeIf(k -> k.startsWith(prefix));
            for (Card c : shown.values()) {
                String n = safeName(c);
                addKnown(n, owner, zone);
                knownById.put(c.getId(), knownKey(n, owner, zone));
            }
        } catch (Exception e) { Swallow.note("SeatObservation.noteRevealed#1", e); }
    }

    /** The seat was shown {@code c} in {@code owner}'s hidden {@code zone}. The same card (engine id) already known
     *  there is learned again now (plain) rather than added as a second copy; when the name is known as several
     *  copies, which copy was seen is not known, so the entry keeps its date. */
    private void learnPresented(Card c, Player owner, ZoneType zone) {
        String name = safeName(c), kk = knownKey(name, owner, zone);
        KnownLoc k = knownHidden.get(kk);
        if (k != null && kk.equals(knownById.get(c.getId()))) {
            settleHiddenExits();
            if (k.count == 1) k.since = unseenCount(owner, zone);
            k.turn = safeTurn();
        } else {
            addKnown(name, owner, zone);
            knownById.put(c.getId(), kk);
        }
    }

    /** Set while a reveal hook describes the cards it shows: its own line names them all (audit 12, change 4). */
    private boolean revealing;

    /** {@link #describe} of a card a reveal hook shows: what is learned is learned, but no "engine presented" line is
     *  written beside the reveal's own line, which names the card. */
    String describeRevealed(Card c) {
        revealing = true;
        try { return describe(c, true); } finally { revealing = false; }
    }

    private void notePresented(Card c) {
        String key = c.getId() + "|" + c.getGameTimestamp() + "|" + zoneTypeOf(c);
        Player owner = zoneOwnerOf(c);
        ZoneType zone = zoneTypeOf(c);
        // A card presented out of an opponent's HIDDEN zone is a revealed hand/library: the seat now
        // knows that card is there (this is the Thoughtseize/duress half of the knowledge), each time it is shown.
        if (owner != null && owner != viewer && !zoneVisible(zone, owner)) learnPresented(c, owner, zone);
        shownSinceSettle.add(c.getId());
        if (!presentedNoted.add(key)) return;
        // A card of the seat's own library offered for a search is not news: one "engine presented" line per card was
        // printed into the history on every search (critique O1). The search's own line says it happened.
        if (owner == viewer && zone == ZoneType.Library) return;
        if (revealing) return;
        recordReveal("engine presented " + safeName(c) + " from " + (owner == null ? "?" : owner.getName())
                + "'s " + zone + " for a choice");
    }

    /** The identity a permitted viewer knows: for a face-down card that is its real (original) face,
     *  which the face-down state itself does not carry. Callers gate on faceKnown() first. */
    private static String safeName(Card c) {
        try {
            String n = c.getName();
            if ((n == null || n.isEmpty()) && c.isFaceDown()) {
                try { n = c.getState(CardStateName.Original).getName(); } catch (Exception ignore) { Swallow.note("SeatObservation.safeName#1", ignore); }
            }
            return n == null ? "" : withoutEngineId(c, n);
        } catch (Exception e) { Swallow.note("SeatObservation.safeName#r1", e); return "?"; }
    }

    /** {@code n}, the name of {@code c}, without an engine id. Forge names an effect `hostCard + "'s Effect"`, and a
     *  card prints as "Name (id)" ("The Wondrous Wasp (53)'s Effect", runs/luna-std/g6). The name is rebuilt from
     *  the source card itself; the id filter is only the fallback for a name whose source is gone (no card name
     *  holds "(digits)": test_deck_legality). Reveals nothing: it only removes. */
    static String withoutEngineId(Card c, String n) {
        return withoutEngineId(c, n, 4);
    }

    /** An effect's source can be an effect (runs/loop/g33: "Kumano Faces Kakkazan (111)'s Effect's Effect"), whose own
     *  name holds the id: the source's name is cleaned the same way, a few levels deep. */
    private static String withoutEngineId(Card c, String n, int depth) {
        try {
            Card src = c.getEffectSource();
            if (depth > 0 && src != null && src != c && n.startsWith(src.toString()))
                return withoutEngineId(src, src.getName(), depth - 1)
                        + ENGINE_ID.matcher(n.substring(src.toString().length())).replaceAll("");
        } catch (Exception ignore) { Swallow.note("SeatObservation.withoutEngineId#1", ignore); }
        return ENGINE_ID.matcher(n).replaceAll("");
    }

    private static String typeLine(Card c) {
        try {
            String t = String.valueOf(c.getType());
            return t.isEmpty() ? "card" : t;
        } catch (Exception e) { return "card"; }
    }

    private static String counters(Card c) {
        StringBuilder cb = new StringBuilder();
        try {
            com.google.common.collect.Multiset<CounterType> cts = c.getCounters();
            if (cts != null) {
                for (com.google.common.collect.Multiset.Entry<CounterType> e : cts.entrySet()) {
                    if (e.getElement().is(CounterEnumType.LOYALTY) || e.getCount() <= 0) continue;
                    if (cb.length() > 0) cb.append(", ");
                    cb.append(e.getElement().getName()).append(" x").append(e.getCount());
                }
            }
        } catch (Exception ignore) { Swallow.note("SeatObservation.counters#1", ignore); }
        return cb.toString();
    }

    /** Keywords that do their work while a card is cast or in another zone, not as a permanent: not shown on the
     *  battlefield (critique O7: "Orcish Bowmasters 1/1 [untapped] [flash]"). */
    private static final Set<Keyword> CAST_ONLY = EnumSet.of(Keyword.FLASH, Keyword.STORM, Keyword.DELVE, Keyword.CASCADE,
            Keyword.CONVOKE, Keyword.IMPROVISE, Keyword.AFFINITY, Keyword.KICKER, Keyword.MULTIKICKER, Keyword.BUYBACK,
            Keyword.FLASHBACK, Keyword.SPLICE, Keyword.ENTWINE, Keyword.ESCALATE, Keyword.EMERGE, Keyword.SURGE,
            Keyword.SPECTACLE, Keyword.MADNESS, Keyword.EVOKE, Keyword.DREDGE, Keyword.RETRACE, Keyword.JUMP_START);

    /** Every keyword the engine says the permanent has now, printed and granted alike (critique O6: a fixed list of 31
     *  left out landwalk, toxic, changeling and any keyword another permanent or an effect grants); one it has from
     *  something other than its own text is marked "(granted)". */
    private static String keywords(Card c) {
        StringBuilder b = new StringBuilder();
        try {
            Set<String> seen = new HashSet<>();
            for (KeywordInterface ki : c.getKeywords()) {
                Keyword k = ki.getKeyword();
                // UNDEFINED is a script's own line ("ETBReplacement:Other:DBNameCard" on Pithing Needle), not a keyword.
                if (k == null || k == Keyword.UNDEFINED || CAST_ONLY.contains(k)) continue;
                String text = keywordWords(ki);
                if (text == null || text.isEmpty()) continue;
                String shown = text + (ki.isIntrinsic() ? "" : " (granted)");
                if (!seen.add(shown)) continue;
                if (b.length() > 0) b.append(", ");
                b.append(shown);
            }
        } catch (Exception ignore) { Swallow.note("SeatObservation.keywords#1", ignore); }
        return b.toString();
    }

    /** A keyword in the engine's own words (its title: "Enchant creature you control", "Equip {3}", "Hexproof from
     *  monocolored"), lower-cased outside cost symbols; an Equip limited to some creatures says which. The script text
     *  ("Enchant:Creature.YouCtrl:creature you control") was printed raw (pr-review of the landing). */
    private static String keywordWords(KeywordInterface ki) {
        String t;
        try { t = ki.getTitle(); } catch (RuntimeException e) { t = null; }
        if (t == null || t.isBlank()) {   // no title: the original's last part, which a script writes as the description
            String o = ki.getOriginal();
            if (o == null || o.isBlank()) return "";
            t = o.substring(o.lastIndexOf(':') + 1);
        }
        if (ki instanceof forge.game.keyword.Equip) {
            String type = ((forge.game.keyword.Equip) ki).getValidDescription();
            if (type != null && !type.equalsIgnoreCase("creature")) t = t + " (" + type + ")";
        }
        // Lower case as before ("first strike"), except a cost's symbols ("{T}", "{W/U}").
        StringBuilder b = new StringBuilder();
        int depth = 0;
        for (char ch : t.replaceAll("\\s+", " ").trim().toCharArray()) {
            if (ch == '{') depth++;
            else if (ch == '}') depth = Math.max(0, depth - 1);
            b.append(depth > 0 ? ch : Character.toLowerCase(ch));
        }
        return b.toString();
    }

    // ---- narration capture --------------------------------------------------------------------

    /** Pull every engine log entry this seat has not yet consumed into the seat stream. Called at each
     *  observation, before the history is rendered and before the archive is extended. */
    void capture() {
        settleHiddenMoves();
        List<GameLogEntry> all;
        try { all = game.getGameLog().getAllEntries(); } catch (Exception e) { Swallow.note("SeatObservation.capture#r1", e); return; }
        if (consumedLogEntries > all.size()) {   // log was reset (new game on same object)
            consumedLogEntries = 0;
            flushHeldLines(Integer.MAX_VALUE);
        }
        Map<Integer, Card> byId = null;
        for (int i = consumedLogEntries; i < all.size(); i++) {
            flushHeldLines(i);   // a held move's line after the log entries that were there when it moved
            GameLogEntry e = all.get(i);
            if (e.type() == GameLogEntryType.TURN) {
                int parsed = GameHistory.parseTurn(LlmSpikeGui.oneLine(e.message()));
                currentTurn = parsed > 0 ? parsed : currentTurn + 1;
            }
            if (!EVENT_TYPES.contains(e.type())) continue;
            if (byId == null) byId = cardsById();
            // flat, not oneLine: the 90-character cut lost block assignments and search results.
            String raw = e.message();
            if (raw != null) for (String note : triggerNotes) raw = raw.replace(note, "");
            String msg = redact(LlmSpikeGui.flat(raw), e.sourceCard(), byId);
            stream.add(new GameHistory.Ev(stream.size() + 1, currentTurn, e.type(), msg));
        }
        consumedLogEntries = all.size();
        flushHeldLines(Integer.MAX_VALUE);
    }

    private Map<Integer, Card> cardsById() {
        Map<Integer, Card> m = new HashMap<>();
        try { for (Card c : game.getCardsInGame()) m.put(c.getId(), c); } catch (Exception ignore) { Swallow.note("SeatObservation.cardsById#1", ignore); }
        return m;
    }

    /** Remove what this seat may not know from an engine-formatted message: a face-down source card's
     *  true name, the engine's global hidden-card counter, and raw engine ids (mapped to this seat's
     *  handle when the object is visible, dropped otherwise). Package-private for tests. */
    String redact(String msg, CardView source, Map<Integer, Card> byId) {
        if (msg == null) return "";
        String out = msg;
        try {
            if (source != null && source.isFaceDown() && !source.canFaceDownBeShownTo(viewer.getView())) {
                String hidden = null;
                try { if (source.getAlternateState() != null) hidden = source.getAlternateState().getName(); } catch (Exception ignore) { Swallow.note("SeatObservation.redact#1", ignore); }
                if (hidden == null || hidden.isEmpty()) {
                    Card real = byId == null ? null : byId.get(source.getId());
                    if (real != null) { try { hidden = real.getState(CardStateName.Original).getName(); } catch (Exception ignore) { Swallow.note("SeatObservation.redact#2", ignore); } }
                }
                if (hidden != null && !hidden.isEmpty()) out = out.replace(hidden, "a face-down card");
            }
        } catch (Exception ignore) { Swallow.note("SeatObservation.redact#3", ignore); }
        out = HIDDEN_ID.matcher(out).replaceAll("");
        // Object-anchored redaction. The engine formats a card reference as "Name (id)", so an id is
        // the reliable pointer to the object an event names. An id that resolves to a visible object
        // maps to that object's handle; an id that resolves to an object this viewer may not know
        // loses the name AND the id ("a hidden/face-down card"); an unresolved id is dropped. Because this
        // is anchored to the referenced object, a public card that shares a hidden card's name is
        // never erased -- the old game-wide name dictionary did erase it (and leaked: changing a
        // hidden identity changed PUBLIC history text).
        Matcher m = ENGINE_ID.matcher(out);
        StringBuilder sb = new StringBuilder();
        int last = 0;
        while (m.find()) {
            sb.append(out, last, m.start());
            last = m.end();
            int id;
            try { id = Integer.parseInt(m.group(1)); } catch (Exception e) { Swallow.note("SeatObservation.redact#r1", e); continue; }
            Card c = byId == null ? null : byId.get(id);
            if (c == null) continue; // unknown reference: drop it
            if (identityKnown(c)) {
                sb.append(" @").append(sight(c, true).handle);
            } else {
                String nm = originalName(c);
                if (nm != null && !nm.isEmpty() && endsWith(sb, nm)) {
                    sb.setLength(sb.length() - nm.length());
                    sb.append(c.isFaceDown() ? "a face-down card" : "a hidden card");
                }
            }
        }
        sb.append(out, last, out.length());
        // Engine filters in words: Shallow Grave's stack line read "returns a Creature.TopGraveyardCreature+YouCtrl
        // card from their graveyard" (runs/loop/g07 T5).
        // The engine joins a spell's parts with the second part's subject left out: Shallow Grave read "... to the
        // battlefield. gains haste until end of turn" (runs/loop/g07). A sentence never starts with a lower-case verb.
        return PlayerControllerLLM.plainFilters(sb.toString())
                .replaceAll("\\. (gains|gets|has|loses|deals|becomes) ", ". It $1 ");
    }

    /** {@link #redact} for text the seat is asked with (a stack description in a question). */
    String redactIds(String msg) { return redact(msg, null, cardsById()); }

    private static final Pattern EFFECT_HOST_ID = Pattern.compile("\\s*\\(\\d+\\)(?='s Effect)");
    private static final Pattern EFFECT_OWN_ID = Pattern.compile("('s Effect)\\s*\\(\\d+\\)");

    /** An effect card named in engine text, "Circle of Protection: Red (1)'s Effect (11)", as its plain name
     *  "Circle of Protection: Red's Effect" (a replacement's text starts with its host so). */
    static String effectRefsOut(String s) {
        return s == null ? "" : EFFECT_OWN_ID.matcher(EFFECT_HOST_ID.matcher(s).replaceAll("")).replaceAll("$1");
    }

    /** The engine's own description text in a state line (a pending trigger, an effect's "does", a granted
     *  ability): the engine names a card in it as "Name (id)", which the seat never reads; a card it may identify
     *  becomes its handle, one it may not is redacted, an effect card is its plain name ({@link #redact}). */
    String engineText(String s) {
        return s == null || s.isEmpty() ? "" : redactIds(effectRefsOut(s)).trim();
    }

    List<String> engineTexts(List<String> l) {
        List<String> out = new ArrayList<>();
        for (String x : l) { String t = engineText(x); if (!t.isEmpty()) out.add(t); }
        return out;
    }

    private static boolean endsWith(StringBuilder sb, String s) {
        int n = s.length();
        if (n == 0 || sb.length() < n) return false;
        for (int i = 0; i < n; i++) if (sb.charAt(sb.length() - n + i) != s.charAt(i)) return false;
        return true;
    }

    /** The real (original-face) name of a card, independent of its current face-down state. */
    private static String originalName(Card c) {
        try {
            String n = c.getState(CardStateName.Original).getName();
            if (n != null && !n.isEmpty()) return n;
        } catch (Exception ignore) { Swallow.note("SeatObservation.originalName#1", ignore); }
        try { return c.getName(); } catch (Exception e) { Swallow.note("SeatObservation.originalName#r1", e); return null; }
    }

    /** Append a private reveal (or any seat-local evidence) to the stream with turn attribution. */
    int recordReveal(String text) {
        int turn = safeTurn();
        String msg = "[private reveal to you] " + LlmSpikeGui.flat(text);
        stream.add(new GameHistory.Ev(stream.size() + 1, turn, GameLogEntryType.INFORMATION, msg));
        reveals.add("[E" + stream.size() + "] T" + turn + ": " + LlmSpikeGui.flat(text));
        return stream.size();
    }

    /** Append an engine notice the seat's player is shown (the card an opponent named, a colour or
     *  number chosen): {@code PlayerController.notifyOfValue}. A human player sees these; the seat did
     *  not, so a named card or chosen colour reached the model only if the game log happened to say it. */
    int recordNotice(String text) {
        int turn = safeTurn();
        // Redacted: the engine's own text carries ids ("Lotus Petal (111) picked {U}", runs/luna-v9/g4).
        stream.add(new GameHistory.Ev(stream.size() + 1, turn, GameLogEntryType.INFORMATION, "[notice to you] " + redactIds(LlmSpikeGui.flat(text))));
        return stream.size();
    }

    private int safeTurn() {
        try { return game.getPhaseHandler().getTurn(); } catch (Exception e) { return currentTurn; }
    }

    /** The seat stream, oldest first, ids 1-based and stable. */
    List<GameHistory.Ev> events() { return stream; }

    List<String> reveals() { return reveals; }

    /** One spell cast or land played, from the engine's own event. */
    private record Play(Player who, boolean land, String name) {}
    private final List<Play> plays = new ArrayList<>();

    /** A spell cast, from the engine's event rather than from the wording of the log line it also writes
     *  ("Rival cast X targeting Y" was split on " cast " and " targeting"). A copy is not cast (CR 707.10);
     *  a face-down spell is named only as one, unless its face may be shown to the seat. */
    /** The notes Forge appended to triggers put on the stack, as " [" + note + "]" (see {@link #engineNotesOut}),
     *  recorded when the trigger goes on the stack: the log line that names it is written from the same event and
     *  carries the note, and by the time the line is captured the trigger may have resolved. */
    private final Set<String> triggerNotes = new java.util.HashSet<>();

    @Subscribe
    public void onCast(GameEventSpellAbilityCast ev) {
        try {
            if (!live()) return;
            if (ev != null && ev.si() != null && ev.sa() != null && !ev.sa().isSpell()) {
                for (SpellAbilityStackInstance si : game.getStack()) {
                    if (si.getId() != ev.si().getId()) continue;
                    forge.game.spellability.SpellAbility sa = si.getSpellAbility();
                    String note = sa == null || sa.getTrigger() == null ? "" : sa.getTrigger().getImportantStackObjects(sa);
                    if (!note.isEmpty()) triggerNotes.add(" [" + note + "]");
                }
            }
        } catch (Exception ignore) { Swallow.note("SeatObservation.onCast#1", ignore); }
        try {
            if (ev == null || ev.sa() == null || ev.si() == null || !ev.sa().isSpell()) return;
            Player who = playerFromView(ev.si().getActivatingPlayer());
            CardView host = ev.sa().getHostCard();
            if (who == null || host == null) return;
            Card c = game.findById(host.getId());
            if (c != null && c.isCopiedSpell()) return;
            boolean hidden = c != null ? !faceKnown(c) : host.isFaceDown();
            plays.add(new Play(who, false, hidden ? "a face-down spell" : host.getName()));
        } catch (Exception ignore) { Swallow.note("SeatObservation.onCast#2", ignore); }
    }

    /** A land played, from the engine's event. */
    @Subscribe
    public void onLandPlayed(GameEventLandPlayed ev) {
        try {
            if (!live()) return;
            if (ev == null || ev.land() == null) return;
            Player who = playerFromView(ev.player());
            if (who == null) return;
            Card c = game.findById(ev.land().getId());
            boolean hidden = c != null ? !faceKnown(c) : ev.land().isFaceDown();
            plays.add(new Play(who, true, hidden ? "a face-down land" : ev.land().getName()));
        } catch (Exception ignore) { Swallow.note("SeatObservation.onLandPlayed#1", ignore); }
    }

    /** "<Name> -> count" for one player's casts or land drops this game. */
    private LinkedHashMap<String, Integer> castCounts(Player p, boolean land) {
        LinkedHashMap<String, Integer> counts = new LinkedHashMap<>();
        for (Play pl : plays) if (pl.who() == p && pl.land() == land) counts.merge(pl.name(), 1, Integer::sum);
        return counts;
    }

    /** Names this opponent has played TWO OR MORE times — their RECURRING plays, which a human notices
     *  ("they keep casting Entomb") and which the model otherwise has to re-derive from a long log.
     *  This is the deterministic half of opponent modelling: facts, not an inference. */
    private String streamCastRepeats(Player p, boolean land, int cap) {
        List<Map.Entry<String, Integer>> es = new ArrayList<>();
        for (Map.Entry<String, Integer> e : castCounts(p, land).entrySet())
            if (e.getValue() >= 2) es.add(e);
        if (es.isEmpty()) return "";
        es.sort((a, b) -> b.getValue() - a.getValue());
        StringBuilder b = new StringBuilder();
        int shown = 0;
        for (Map.Entry<String, Integer> en : es) {
            if (shown++ == cap) { b.append(", ...(").append(es.size() - cap).append(" more)"); break; }
            if (b.length() > 0) b.append(", ");
            b.append(en.getKey()).append(" x").append(en.getValue());
        }
        return b.toString();
    }

    private String streamCastHistory(Player p, boolean land, int cap) {
        LinkedHashMap<String, Integer> counts = castCounts(p, land);
        if (counts.isEmpty()) return "";
        List<Map.Entry<String, Integer>> es = new ArrayList<>(counts.entrySet());
        es.sort((a, b) -> b.getValue() - a.getValue());
        StringBuilder b = new StringBuilder();
        int shown = 0;
        for (Map.Entry<String, Integer> en : es) {
            if (shown++ == cap) { b.append(", ...(").append(es.size() - cap).append(" more)"); break; }
            if (b.length() > 0) b.append(", ");
            b.append(en.getKey());
            if (en.getValue() > 1) b.append(" x").append(en.getValue());
        }
        return b.toString();
    }

    // ---- state rendering ----------------------------------------------------------------------

    String render(String seatLabel, ContextProfile ctx, String history, String turnPlan, int planTurn) {
        return renderState(seatLabel, ctx, history, turnPlan, planTurn, false);
    }

    /** The append-only record {@link #renderCacheOrdered} opens every state with: it is only ever appended to. */
    private final StringBuilder stableRecord = new StringBuilder();
    /** How many events of the stream (from the first) {@link #stableRecord} holds. */
    private int recordedEvents = 0;
    private int oppCardsRecorded = 0;
    private int ownCardsRecorded = 0;

    /** The record as it stands: the opening of every state rendered from now on. */
    String stableText() { return stableRecord.toString(); }

    /** The last state {@link #renderCacheOrdered} returned: ContextMemory puts the archive lines after it, just before
     *  the decision, so they do not cut the record and the state's unchanged lines out of the cached prefix. */
    private String renderedState = "";
    String renderedState() { return renderedState; }

    /**
     * The state under the cache order (a profile with {@code cacheOrdered}): {@link #stableRecord} first, then the state as
     * {@link #render} prints it without the blocks the record holds (the card texts, the events shown before) and without
     * REVEALS TO YOU, whose every line is a [private reveal to you] line of the history. A decision's message then
     * starts with the previous decision's record, which the provider's prompt cache reads instead of writing again.
     * Returns the text and the watermark the caller adopts (GameHistory.Rendered's rule).
     */
    GameHistory.Rendered renderCacheOrdered(String seatLabel, ContextProfile ctx, int watermark, String turnPlan, int planTurn) {
        GameHistory.Split h = GameHistory.renderSplit(stream, ctx, watermark, recordedEvents);
        for (String line : h.recorded) appendRecord("  " + line + "\n");
        recordedEvents = h.recordedEvents;
        noteOwnCards();          // in render's order: one name is printed once, on the side that first had it
        noteOpponentCards();
        oppCardsRecorded = appendCards(oppCardText, oppCardsRecorded, "opponent's card");
        ownCardsRecorded = appendCards(ownNewCardText, ownCardsRecorded, "your card");
        noteTokens();
        tokensRecorded = appendCards(tokenText, tokensRecorded, "token");
        renderedState = stableRecord + renderState(seatLabel, ctx, h.rest, turnPlan, planTurn, true);
        return new GameHistory.Rendered(renderedState, h.watermark);
    }

    private void appendRecord(String line) {
        if (stableRecord.length() == 0) stableRecord.append(RECORD_HEAD);
        stableRecord.append(line);
    }

    /** Appends the entries of {@code cards} after the first {@code recorded}; returns the new count. */
    private int appendCards(java.util.Map<String, String> cards, int recorded, String whose) {
        int i = 0;
        for (java.util.Map.Entry<String, String> e : cards.entrySet()) {
            if (i++ < recorded) continue;
            appendRecord("  " + whose + ", " + e.getKey() + ": " + e.getValue() + "\n");
        }
        return cards.size();
    }

    private String renderState(String seatLabel, ContextProfile ctx, String history, String turnPlan, int planTurn,
                               boolean cacheOrdered) {
        settleHiddenExits();
        try {
            StringBuilder s = new StringBuilder();
            PhaseHandler ph = game.getPhaseHandler();
            Player active = ph.getPlayerTurn();
            Player prio = ph.getPriorityPlayer();
            // Before the first turn (the opening hands and mulligans) there is no phase and no active player: the
            // header read "== Turn 0 null (active: ? | priority: ?) ==" (runs/loop/g07-g09, every mulligan ask).
            s.append("== Turn ").append(ph.getTurn()).append(' ')
             .append(ph.getPhase() == null ? "before the first turn (opening hands)" : ph.getPhase().toString())
             .append(" (active: ").append(active == null ? "none yet" : active.getName())
             .append(" | priority: ").append(prio == null ? "none" : (prio == viewer ? "you" : prio.getName()));
            // Day/night once it has begun (daybound, nightbound): it was nowhere in the state (surface check).
            try { if (game.isDay()) s.append(" | it is day"); else if (game.isNight()) s.append(" | it is night"); } catch (Exception ignore) { Swallow.note("SeatObservation.renderState#1", ignore); }
            s.append(") ==\n");
            // The cache order (audit 12, change 2) prints the same blocks from the most stable to the least: the
            // header and the seat's own block (its player line and hand change most often) after the opponents.
            StringBuilder header = s;
            if (cacheOrdered) s = new StringBuilder();

            s.append("YOU [").append(seatLabel).append("] ").append(playerLine(viewer)).append('\n');
            s.append("  hand(").append(viewer.getCardsIn(ZoneType.Hand).size()).append("): ").append(handList()).append('\n');
            s.append(ownTopText());
            s.append(ownBottomText());
            String ownLook = lookableIn(viewer, ZoneType.Library);
            if (!ownLook.isEmpty()) s.append("  library cards revealed to you (position from the top): ").append(ownLook).append('\n');
            s.append(ownLibraryText());
            s.append("  board: ").append(perms(viewer)).append('\n');
            s.append("  lands: ").append(lands(viewer)).append('\n');
            s.append("  mana available: ").append(manaLine(viewer)).append('\n');
            if (AnswerTool.proposeActions()) s.append(abilitiesBlock());
            s.append("  graveyard(").append(yardCount(viewer)).append("): ")
             .append(yardList(viewer.getCardsIn(ZoneType.Graveyard), ctx.yardCap)).append('\n');
            s.append("  exile(").append(viewer.getCardsIn(ZoneType.Exile).size()).append("): ")
             .append(zoneList(viewer.getCardsIn(ZoneType.Exile), ctx.exileCap)).append('\n');
            String myCmd = zoneList(commandCards(viewer), ctx.exileCap);
            if (!"(none)".equals(myCmd)) s.append("  command: ").append(myCmd).append('\n');
            if (sideboardRelevant()) s.append("  sideboard(").append(viewer.getCardsIn(ZoneType.Sideboard).size()).append("): ")
             .append(zoneList(viewer.getCardsIn(ZoneType.Sideboard), 15)).append('\n');

            StringBuilder you = s;
            if (cacheOrdered) s = new StringBuilder();
            s.append(turnOrderLine());
            s.append(lostPlayersLine());
            for (Player opp : game.getPlayers()) {
                if (opp == viewer) continue;
                boolean isOpp = viewer.isOpponentOf(opp);
                s.append(isOpp ? "OPP [" : "OTHER [").append(opp.getName()).append("] ").append(playerLine(opp)).append('\n');
                s.append("  hand: ").append(opp.getCardsIn(ZoneType.Hand).size()).append(" cards (hidden)\n");
                String handLook = lookableIn(opp, ZoneType.Hand), libLook = lookableIn(opp, ZoneType.Library);
                if (!handLook.isEmpty()) s.append("  hand cards revealed to you: ").append(handLook).append('\n');
                if (!libLook.isEmpty()) s.append("  library cards revealed to you (position from the top): ").append(libLook).append('\n');
                s.append(mayPlayFrom(opp));
                s.append("  board: ").append(perms(opp)).append('\n');
                s.append("  lands: ").append(lands(opp)).append('\n');
                s.append("  mana available: ").append(manaLine(opp)).append('\n');
                s.append("  graveyard(").append(yardCount(opp)).append("): ")
                 .append(yardList(opp.getCardsIn(ZoneType.Graveyard), ctx.yardCap)).append('\n');
                s.append("  exile(").append(opp.getCardsIn(ZoneType.Exile).size()).append("): ")
                 .append(zoneList(opp.getCardsIn(ZoneType.Exile), ctx.exileCap)).append('\n');
                String cmd = zoneList(commandCards(opp), ctx.exileCap);
                if (!"(none)".equals(cmd)) s.append("  command: ").append(cmd).append('\n');
                String casts = streamCastHistory(opp, false, ctx.castHistoryCap);
                if (!casts.isEmpty()) s.append("  CAST THIS GAME: ").append(casts).append('\n');
                String repeats = streamCastRepeats(opp, false, ctx.castHistoryCap);
                if (!repeats.isEmpty()) s.append("  RECURRING (cast 2+ times): ").append(repeats).append('\n');
                // Only the played lands no longer in play: the others are on the lands line (critique O10).
                String landsPlayed = notInPlay(streamCastHistory(opp, true, ctx.castHistoryCap), opp);
                if (!landsPlayed.isEmpty()) s.append("  LANDS PLAYED, NOT IN PLAY NOW: ").append(landsPlayed).append('\n');
            }
            if (cacheOrdered) return cacheOrderedState(header, you, s, history, turnPlan, planTurn);
            s.append(ownNewCardText());
            s.append(opponentCardText());
            s.append(tokenCardText());

            s.append(STACK_LINE).append(stack()).append('\n');
            s.append(pending());
            s.append("COMBAT: ").append(combat()).append('\n');
            s.append("NOT VISIBLE: ").append(notVisible()).append('\n');
            s.append(history);
            if (!reveals.isEmpty()) {
                s.append("REVEALS TO YOU (Forge game log and the engine's notices to you, seat-local; ").append(reveals.size())
                        .append(" total, oldest first):\n");
                for (String r : reveals) s.append("  - ").append(staleLabel(r)).append('\n');
            }
            s.append(knownHiddenText());
            s.append(spentThisTurn());
            s.append(facts());
            s.append(PlayerControllerLLM.revisablePlanText(turnPlan, planWhen, planTurn, ph.getTurn()));
            if (!profile.isEmpty())
                s.append("YOUR OPPONENT PROFILE (you wrote this; unverified — revise it as you learn): ").append(profile).append('\n');
            if (!deckLines.isEmpty())
                s.append("YOUR CARD INTERACTIONS (you wrote this from your own decklist; unverified): ").append(deckLines).append('\n');
            return s.toString();
        } catch (Exception e) {
            return PlayerControllerLLM.STATE_UNAVAILABLE + ": " + e + ") ==";
        }
    }

    /** The state's blocks under the cache order, from the most stable to the least as measured on consecutive
     *  requests (audit 12: exile 0.94 of requests unchanged, COMBAT 0.80, the plan 0.75, STACK 0.72, ESTIMATES 0.70,
     *  NOT VISIBLE 0.67, the opponent's line 0.65 and zones 0.62-0.64, the seat's hand 0.33 and line 0.25): the
     *  line {@link #STATE_MARK},
     *  notes the seat wrote, COMBAT, the plan, STACK, ESTIMATES, NOT VISIBLE and KNOWN IN HIDDEN ZONES, the opponents'
     *  blocks, the header, the seat's own block, SPENT THIS TURN, then the events since the last decision. Each
     *  player's block keeps its lines together, its line of counts first. No line differs from {@link #render}'s but
     *  REVEALS TO YOU and the card texts, which the record holds. */
    private String cacheOrderedState(StringBuilder header, StringBuilder you, StringBuilder others,
                                     String history, String turnPlan, int planTurn) {
        // Each block is built in render's order (a handle is given where an object is first printed), then placed.
        String stack = STACK_LINE + stack() + "\n" + pending();
        String combat = "COMBAT: " + combat() + "\n";
        String hidden = "NOT VISIBLE: " + notVisible() + "\n";
        String known = knownHiddenText(), spent = spentThisTurn(), estimates = facts();
        String plan = PlayerControllerLLM.revisablePlanText(turnPlan, planWhen, planTurn, game.getPhaseHandler().getTurn());
        StringBuilder s = new StringBuilder(STATE_MARK);
        if (!profile.isEmpty())
            s.append("YOUR OPPONENT PROFILE (you wrote this; unverified — revise it as you learn): ").append(profile).append('\n');
        if (!deckLines.isEmpty())
            s.append("YOUR CARD INTERACTIONS (you wrote this from your own decklist; unverified): ").append(deckLines).append('\n');
        s.append(combat).append(plan).append(stack).append(estimates).append(hidden).append(known);
        s.append(others).append(header).append(you).append(spent).append(history);
        return s.toString();
    }

    /** A Commander game's facts on a player's line: each of their commanders and what its next cast from the command
     *  zone costs more (commander tax, {2} a cast), and the combat damage each commander has dealt them (21 from one
     *  loses). Empty outside Commander, so no other line changes. */
    static String commanderFacts(Player p) {
        StringBuilder b = new StringBuilder();
        try {
            for (Card c : p.getCommanders()) {
                int casts = p.getCommanderCast(c);
                b.append(" | commander ").append(c.getName()).append(" cast ").append(casts).append(casts == 1 ? " time" : " times")
                 .append(" (next cast from the command zone costs {").append(2 * casts).append("} more)");
            }
            StringBuilder dmg = new StringBuilder();
            for (java.util.Map.Entry<Card, Integer> e : p.getCommanderDamage()) {
                if (e.getValue() == null || e.getValue() <= 0) continue;
                dmg.append(dmg.length() == 0 ? "" : ", ").append(e.getKey().getName()).append(" (")
                   .append(e.getKey().getOwner() == null ? "?" : e.getKey().getOwner().getName()).append("'s) ")
                   .append(e.getValue()).append("/21");
            }
            if (dmg.length() > 0) b.append(" | commander damage taken: ").append(dmg);
        } catch (Exception ignore) { Swallow.note("SeatObservation.commanderFacts#1", ignore); }
        return b.toString();
    }

    /** Delayed triggers waiting to fire (Pact of Negation's upkeep payment, Sneak Attack's sacrifice, "exile it at
     *  the beginning of the next end step"), each with its source, whose it is and its text, which says when it fires
     *  (audit 6, item 4). One whose source the seat cannot identify is left out. The engine keeps them in private
     *  lists of its TriggerHandler with no accessor, read here without changing them. */
    @SuppressWarnings("unchecked")
    private String pending() {
        List<forge.game.trigger.Trigger> all = new ArrayList<>();
        try {
            forge.game.trigger.TriggerHandler th = game.getTriggerHandler();
            java.lang.reflect.Field f = forge.game.trigger.TriggerHandler.class.getDeclaredField("delayedTriggers");
            f.setAccessible(true);
            all.addAll((List<forge.game.trigger.Trigger>) f.get(th));
            java.lang.reflect.Field pf = forge.game.trigger.TriggerHandler.class.getDeclaredField("playerDefinedDelayedTriggers");
            pf.setAccessible(true);
            all.addAll(((com.google.common.collect.Multimap<Player, forge.game.trigger.Trigger>) pf.get(th)).values());
        } catch (ReflectiveOperationException | RuntimeException e) { Swallow.note("SeatObservation.pending#1", e); return ""; }
        StringBuilder b = new StringBuilder();
        for (forge.game.trigger.Trigger t : all) {
            try {
                Card host = t.getHostCard();
                if (host == null) continue;
                Card now = game.getCardState(host, null);
                if (now != null) host = now;
                if (!identityKnown(host)) continue;
                String text = engineText(LlmSpikeGui.flat(t.toString()).trim());
                if (text.isEmpty()) text = "(a delayed " + t.getMode() + " trigger)";
                forge.game.spellability.SpellAbility spawn = t.getSpawningAbility();
                Player who = spawn != null && spawn.getActivatingPlayer() != null ? spawn.getActivatingPlayer() : host.getController();
                b.append(b.length() == 0 ? "" : "; ").append(shortRef(host)).append(" (")
                 .append(who == viewer ? "yours" : who.getName() + "'s").append("): ").append(text);
            } catch (RuntimeException e) { Swallow.note("SeatObservation.pending#2", e); }
        }
        return b.length() == 0 ? "" : "PENDING (delayed triggers waiting to fire): " + b + "\n";
    }

    /** What an emblem or a command-zone effect does (Elspeth's emblem, Silence's effect): such a card has no oracle
     *  text, so its static abilities', triggers' and replacement effects' own descriptions, as the engine's card detail
     *  shows them (audit 6, item 5). Empty for a card with oracle text (a commander, a companion). */
    static String effectText(Card c) {
        try {
            String o = c.getOracleText();
            if (o != null && !o.isBlank()) return "";
            if (!(c.isEmblem() || c.getGamePieceType() == forge.card.GamePieceType.EFFECT)) return "";
            java.util.LinkedHashSet<String> out = new java.util.LinkedHashSet<>();
            for (forge.game.staticability.StaticAbility st : c.getStaticAbilities()) out.add(LlmSpikeGui.flat(st.toString()).trim());
            for (forge.game.trigger.Trigger t : c.getTriggers()) out.add(LlmSpikeGui.flat(t.toString()).trim());
            for (forge.game.replacement.ReplacementEffect r : c.getReplacementEffects()) out.add(LlmSpikeGui.flat(r.toString()).trim());
            out.remove("");
            return String.join(" ", out);
        } catch (RuntimeException e) { Swallow.note("SeatObservation.effectText#1", e); return ""; }
    }

    /** The abilities another card grants this permanent that are not keywords (Cryptolith Rite's "{T}: Add one mana
     *  of any color."): the engine marks them not intrinsic (audit 6, item 6). Keywords are on the keyword list. */
    static List<String> grantedTexts(Card c) {
        java.util.LinkedHashSet<String> out = new java.util.LinkedHashSet<>();
        try {
            for (forge.game.spellability.SpellAbility sa : c.getSpellAbilities())
                if (!sa.isIntrinsic() && sa.getKeyword() == null) out.add(LlmSpikeGui.flat(sa.getDescription()).trim());
            for (forge.game.trigger.Trigger t : c.getTriggers())
                if (!t.isIntrinsic() && t.getKeyword() == null) out.add(LlmSpikeGui.flat(t.toString()).trim());
            for (forge.game.staticability.StaticAbility st : c.getStaticAbilities())
                if (!st.isIntrinsic() && st.getKeyword() == null) out.add(LlmSpikeGui.flat(st.toString()).trim());
        } catch (RuntimeException e) { Swallow.note("SeatObservation.grantedTexts#1", e); }
        out.remove("");
        return new ArrayList<>(out);
    }

    /** Public statuses with a plain getter (audit 6, item 8): monstrous, renowned, goaded (by whom), suspected,
     *  saddled, a Class's level, transformed or flipped (the name is the face now up). */
    private String statusMarks(Card c) {
        StringBuilder b = new StringBuilder();
        try {
            if (c.isMonstrous()) b.append(" [monstrous]");
            if (c.isRenowned()) b.append(" [renowned]");
            if (c.isGoaded()) {
                List<String> by = new ArrayList<>();
                for (Player p : c.getGoaded()) by.add(p == viewer ? "you" : p.getName());
                b.append(" [goaded by ").append(String.join(", ", by)).append(']');
            }
            if (c.isSuspected()) b.append(" [suspected]");
            if (c.isSaddled()) b.append(" [saddled]");
            if (c.isClassCard()) b.append(" [class level ").append(c.getClassLevel()).append(']');
            if (c.isTransformed()) b.append(" [transformed]");
            if (c.isFlipped()) b.append(" [flipped]");
            if (c.isRingBearer()) b.append(" [ring-bearer]");
        } catch (RuntimeException e) { Swallow.note("SeatObservation.statusMarks#1", e); }
        return b.toString();
    }

    /** The players who have left the game (Game.onPlayerLost takes them out of getPlayers(), so they were simply
     *  unmentioned; audit 9, not checked (b)). "" while every player is in. */
    private String lostPlayersLine() {
        try {
            List<String> out = new ArrayList<>();
            for (Player p : game.getLostPlayers()) out.add(p == viewer ? "you" : p.getName());
            if (out.isEmpty()) return "";
            return "OUT OF THE GAME: " + String.join(", ", out) + " (" + (out.size() == 1 ? "has" : "have")
                    + " lost; their cards left the game)\n";
        } catch (Exception e) { Swallow.note("SeatObservation.lostPlayersLine", e); return ""; }
    }

    /** With three or more players in the game, the order turns pass in, from the active player (the engine's own
     *  Game.getPlayersInTurnOrder, so a reversed direction reads reversed); "" with two (audit 8, suspect 7). */
    private String turnOrderLine() {
        try {
            Player active = game.getPhaseHandler().getPlayerTurn();
            if (active == null) return "";
            List<Player> order = game.getPlayersInTurnOrder(active);
            if (order.size() < 3) return "";
            List<String> names = new ArrayList<>();
            for (Player p : order) names.add(p == viewer ? "you" : p.getName());
            return "TURN ORDER (active player first): " + String.join(", ", names) + "\n";
        } catch (Exception e) { Swallow.note("SeatObservation.turnOrderLine", e); return ""; }
    }

    /** The graveyard's count, and once it holds two or more cards which end is its top: the engine keeps it oldest
     *  first, so the top is the last card listed (audit 6, item 13). */
    private static String yardCount(Player p) {
        int n = p.getCardsIn(ZoneType.Graveyard).size();
        return n >= 2 ? n + ", oldest first; the top is last" : String.valueOf(n);
    }

    private String playerLine(Player p) {
        StringBuilder b = new StringBuilder("life ").append(p.getLife());
        int poison = 0;
        try { poison = p.getCounters(CounterEnumType.POISON); } catch (Exception ignore) { Swallow.note("SeatObservation.playerLine#1", ignore); }
        b.append(" | poison ").append(poison).append("/10");
        try {
            com.google.common.collect.Multiset<CounterType> cts = p.getCounters();
            if (cts != null) {
                for (com.google.common.collect.Multiset.Entry<CounterType> e : cts.entrySet()) {
                    if (e.getElement().is(CounterEnumType.POISON) || e.getCount() <= 0) continue;
                    b.append(" | ").append(e.getElement().getName().toLowerCase(Locale.ROOT)).append(' ').append(e.getCount());
                }
            }
        } catch (Exception ignore) { Swallow.note("SeatObservation.playerLine#2", ignore); }
        b.append(" | hand ").append(p.getCardsIn(ZoneType.Hand).size());
        // A maximum hand size other than seven (Reliquary Tower, a reduced one), only then (audit 6, item 10).
        try {
            if (p.isUnlimitedHandSize()) b.append(" | no maximum hand size");
            else if (p.getMaxHandSize() != 7) b.append(" | maximum hand size ").append(p.getMaxHandSize());
        } catch (Exception ignore) { Swallow.note("SeatObservation.playerLine#10", ignore); }
        b.append(" | library ").append(p.getCardsIn(ZoneType.Library).size()).append(" (hidden, order unknown)");
        b.append(" | graveyard ").append(p.getCardsIn(ZoneType.Graveyard).size());
        b.append(" | exile ").append(p.getCardsIn(ZoneType.Exile).size());
        try {
            b.append(" | lands played this turn ").append(p.getLandsPlayedThisTurn()).append('/')
             .append(p.getMaxLandPlaysInfinite() ? "unlimited" : String.valueOf(p.getMaxLandPlays()));
        } catch (Exception ignore) { Swallow.note("SeatObservation.playerLine#3", ignore); }
        b.append(" | mana pool ").append(manaPool(p));
        try { b.append(" | spells cast this turn ").append(p.getSpellsCastThisTurn()); } catch (Exception ignore) { Swallow.note("SeatObservation.playerLine#4", ignore); }
        // Audit 8, suspect 8: public, and absent; shown only when not zero (every line is paid for at every ask).
        // Only when it says more than the draw step: the active player from 2, another player from 1. "drew 1" on
        // nearly every ask cost every ask and changed a plain state.
        try {
            int d = p.getNumDrawnThisTurn();
            if (d >= (game.getPhaseHandler().isPlayerTurn(p) ? 2 : 1)) b.append(" | drew ").append(d).append(" this turn");
        } catch (Exception ignore) { Swallow.note("SeatObservation.playerLine#8", ignore); }
        try { int x = p.getExtraTurnCount(); if (x > 0) b.append(" | extra turns queued ").append(x); } catch (Exception ignore) { Swallow.note("SeatObservation.playerLine#9", ignore); }
        try { if (p.isMonarch()) b.append(" | monarch"); } catch (Exception ignore) { Swallow.note("SeatObservation.playerLine#5", ignore); }
        b.append(commanderFacts(p));
        // The initiative and the city's blessing were not shown, though the monarch was (surface check).
        try { if (p.hasInitiative()) b.append(" | has the initiative"); } catch (Exception ignore) { Swallow.note("SeatObservation.playerLine#6", ignore); }
        try { if (p.hasBlessing()) b.append(" | has the city's blessing"); } catch (Exception ignore) { Swallow.note("SeatObservation.playerLine#7", ignore); }
        try { if (p.hasLost()) b.append(" | HAS LOST"); } catch (Exception ignore) { Swallow.note("SeatObservation.playerLine#8", ignore); }
        // A keyword granted to the player (Leyline of Sanctity's hexproof), by its title (#368). Its original is a script
        // string ("Protection:Player.Opponent:..."); one the engine gives no title (Winter Orb's "UntapAdjust:Land:1") is
        // left out; the card or effect that gives it is shown.
        try {
            for (forge.game.keyword.KeywordInterface k : p.getKeywords()) {
                String title = k.getTitle();
                if (title != null && !title.isBlank()) b.append(" | has ").append(title.toLowerCase(Locale.ROOT));
            }
        } catch (Exception ignore) { Swallow.note("SeatObservation.playerLine#9", ignore); }
        return b.toString();
    }

    /** Whether the seat's own sideboard is listed (audit 5 item 3): it is non-empty and a card the seat owns or
     *  controls, in its hand or a public zone, can take a card from the sideboard or from outside the game (Burning
     *  Wish's Origin$ Sideboard, learn). Not always: that would add the list to every prompt of a sideboarded deck.
     *  A companion is in the command zone, already listed. An opponent's sideboard is never shown. */
    boolean sideboardRelevant() {
        try {
            if (controlledView || viewer.getCardsIn(ZoneType.Sideboard).isEmpty()) return false;
            for (Player p : game.getPlayers())
                for (ZoneType zt : OWN_SEEN_ZONES)
                    for (Card c : p.getCardsIn(zt)) {
                        if (zt == ZoneType.Hand && p != viewer || c.isFaceDown()) continue;
                        if ((c.getOwner() == viewer || c.getController() == viewer) && fetchesFromOutside(c)) return true;
                    }
        } catch (RuntimeException e) { Swallow.note("SeatObservation.sideboardRelevant#1", e); }
        return false;
    }

    /** A card whose spells, abilities or triggers (with their sub-abilities) name the sideboard or learn. */
    static boolean fetchesFromOutside(Card c) {
        List<forge.game.spellability.SpellAbility> todo = new ArrayList<>(c.getSpellAbilities());
        for (forge.game.trigger.Trigger t : c.getTriggers())
            if (t.getOverridingAbility() != null) todo.add(t.getOverridingAbility());
        for (int i = 0; i < todo.size() && i < 200; i++) {
            forge.game.spellability.SpellAbility sa = todo.get(i);
            if (sa.getApi() == forge.game.ability.ApiType.Learn) return true;
            for (String v : sa.getMapParams().values()) if (v != null && v.contains("Sideboard")) return true;
            if (sa.getSubAbility() != null) todo.add(sa.getSubAbility());
        }
        return false;
    }

    /** The command zone as the seat reads it: without the engine's "Keyword Effects" object, which only holds the
     *  keywords granted to the player (said on the player's line) and is not a card the seat could inspect, cast or
     *  target (#368). */
    static List<Card> commandCards(Player p) {
        List<Card> out = new ArrayList<>();
        for (Card c : p.getCardsIn(ZoneType.Command))
            // The engine's own rule objects: a player's granted keywords, and Commander's rules ("Commander Effect",
            // listed with a handle beside each commander in a four-seat game, C2), which the system prompt states.
            if (!(c.getGamePieceType() == forge.card.GamePieceType.EFFECT
                    && ("Keyword Effects".equals(c.getName()) || "Commander Effect".equals(c.getName()))))
                out.add(c);
        return out;
    }

    static String manaPool(Player p) {
        try {
            forge.game.mana.ManaPool pool = p.getManaPool();
            if (pool == null || pool.isEmpty()) return "empty";
            String[] label = {"W", "U", "B", "R", "G", "C"};
            byte[] colors = MagicColor.WUBRGC;
            StringBuilder b = new StringBuilder("{");
            for (int i = 0; i < colors.length; i++) {
                int n = pool.getAmountOfColor(colors[i]);
                if (n <= 0) continue;
                if (b.length() > 1) b.append(' ');
                b.append(label[i]).append(':').append(n);
            }
            return b.append('}').append(restrictedMana(pool, colors, label)).toString();
        } catch (Exception e) { Swallow.note("SeatObservation.manaPool#r1", e); return "?"; }
    }

    /** The pool's mana that may be spent only on some things (Eldrazi Temple, Omen Hawker), grouped by source and
     *  restriction: " (restricted: {U}{C} from Omen Hawker: Spend this mana only to activate abilities.)" (audit 6,
     *  item 9). Empty when no floating mana is restricted. */
    private static String restrictedMana(forge.game.mana.ManaPool pool, byte[] colors, String[] label) {
        Map<String, int[]> groups = new LinkedHashMap<>();
        for (forge.game.mana.Mana m : pool) {
            if (!m.isRestricted()) continue;
            String why = ENGINE_ID.matcher(effectRefsOut(restrictionText(m.getManaAbility()))).replaceAll("");
            Card src = m.getSourceCard();
            String key = (src == null ? "an effect" : withoutEngineId(src, src.getName())) + ": " + why;
            int[] n = groups.computeIfAbsent(key, k -> new int[colors.length]);
            for (int i = 0; i < colors.length; i++) if (m.getColor() == colors[i]) { n[i]++; break; }
        }
        if (groups.isEmpty()) return "";
        StringBuilder b = new StringBuilder(" (restricted: ");
        boolean first = true;
        for (Map.Entry<String, int[]> e : groups.entrySet()) {
            if (!first) b.append("; ");
            first = false;
            for (int i = 0; i < colors.length; i++) for (int k = 0; k < e.getValue()[i]; k++) b.append('{').append(label[i]).append('}');
            b.append(" from ").append(e.getKey());
        }
        return b.append(')').toString();
    }

    /** The rules sentence of a mana ability's restriction ("Spend this mana only to ..."), else the engine's term. */
    private static String restrictionText(forge.game.spellability.AbilityManaPart part) {
        try {
            String d = part.getSourceSA() == null ? "" : LlmSpikeGui.flat(part.getSourceSA().getDescription());
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?i)spend this mana only[^.]*\\.?").matcher(d);
            if (m.find()) return m.group();
            String r = part.getManaRestrictions() + " " + part.getExtraManaRestriction();
            return "spend only on " + r.trim();
        } catch (RuntimeException e) { Swallow.note("SeatObservation.restrictionText#1", e); return "spend only as its source says"; }
    }

    /** The cards of {@code opp}'s the viewer may play now (Sen Triplets: that player's hand), which the menu offers
     *  (PlayerControllerLLM.mayPlayElsewhere): a line only in that rare state, so the seat knows what they are
     *  (early-read audit 2, item 2). */
    private String mayPlayFrom(Player opp) {
        StringBuilder b = new StringBuilder();
        try {
            for (Card c : PlayerControllerLLM.mayPlayElsewhere(viewer)) {
                if (c.getZone() == null || c.getZone().getPlayer() != opp) continue;
                b.append(b.length() == 0 ? "" : ", ").append(describe(c, true))   // the engine lets it be played: shown
                 .append(" (in their ").append(c.getZone().getZoneType().name().toLowerCase()).append(')');
            }
        } catch (Exception e) { Swallow.note("SeatObservation.mayPlayFrom#r1", e); }
        return b.length() == 0 ? "" : "  you may play: " + b + "\n";
    }

    private String handList() {
        int[] tally = PlayerControllerLLM.untappedManaTally(viewer);
        StringBuilder b = new StringBuilder();
        for (Card c : viewer.getCardsIn(ZoneType.Hand)) {
            if (b.length() > 0) b.append(", ");
            b.append(describe(c, false)).append(handArrival(c));
            // PROPOSE_ACTIONS: no tag. castTag runs the play menu's own legality check, so it would show the hand half
            // of the list that condition hides.
            if (!c.isLand() && !AnswerTool.proposeActions()) {
                try {
                    String afford = PlayerControllerLLM.castTag(viewer, c, tally);
                    if (afford != null) b.append(' ').append(afford);
                } catch (Exception ignore) { Swallow.note("SeatObservation.handList#1", ignore); }
            }
        }
        return b.length() == 0 ? "(empty)" : b.toString();
    }

    /** YOUR ACTIVATED ABILITIES (PROPOSE_ACTIONS): what each of the seat's cards can activate, numbered as a proposal
     *  names them ({@link PlayerControllerLLM#proposalAbilities}). State, not legality: every ability is
     *  listed whether or not it can be activated now. Empty when no card has one. */
    String abilitiesBlock() {
        StringBuilder b = new StringBuilder();
        for (ZoneType z : new ZoneType[] {ZoneType.Battlefield, ZoneType.Hand, ZoneType.Graveyard}) {
            for (Card c : viewer.getCardsIn(z)) {
                List<forge.game.spellability.SpellAbility> abs = PlayerControllerLLM.proposalAbilities(c);
                if (abs.isEmpty() || PlayerControllerLLM.onlyTapsForMana(c, abs)) continue;
                b.append("    ").append(shortRef(c)).append(z == ZoneType.Battlefield ? "" : " (in your " + z.name().toLowerCase() + ")").append(':');
                for (int i = 0; i < abs.size(); i++)
                    b.append(i == 0 ? " " : "; ").append(i + 1).append(") ").append(PlayerControllerLLM.abilityText(abs.get(i)));
                b.append('\n');
            }
        }
        return b.length() == 0 ? "" : "  YOUR ACTIVATED ABILITIES (from the cards' rules text, numbered for a proposed activate):\n" + b;
    }

    private String perms(Player p) {
        StringBuilder b = new StringBuilder();
        // Phased-out permanents too, tagged "[phased out]": the engine's default battlefield list leaves them out, and
        // a phased-out creature vanished from the state though everyone knows it returns (surface check). A phased-out
        // land is listed here, not among the lands that make mana.
        for (Card c : p.getCardsIn(ZoneType.Battlefield, false)) {
            if (c.isLand() && !c.isPhasedOut()) continue;
            if (b.length() > 0) b.append(", ");
            b.append(describe(c, false));
            if (p == viewer && identityKnown(c) && !c.isPhasedOut()) b.append(makesNote(c));
        }
        return b.length() == 0 ? "(no nonland permanents)" : b.toString();
    }

    /** What each mana ability of the seat's own source makes, as a play's `pay_with` names it (" makes: C | W (Adarkar
     *  Wastes deals 1 damage to you) | U (...)"), with what else the ability costs or does beside tapping; "" for a
     *  source with one fixed product and nothing else to weigh (a basic land, Llanowar Elves, Sol Ring), so a
     *  mono-coloured board does not grow (full-play #3). A product the harness cannot name (the chosen colour, a
     *  conditional mana) is the ability's own text in parentheses. */
    static String makesNote(Card c) {
        List<String> items = new ArrayList<>();
        boolean weigh = false;
        try {
            for (forge.game.spellability.SpellAbility ma : c.getManaAbilities()) {
                forge.game.spellability.AbilityManaPart part = ma.getManaPart();
                if (part == null) continue;
                String d = LlmSpikeGui.flat(ma.getDescription()).replace("CARDNAME", c.getName()).replace("NICKNAME", c.getName());
                int colon = d.indexOf(": ");
                String cost = colon < 0 ? "{T}" : d.substring(0, colon);
                String effect = colon < 0 ? d : d.substring(colon + 2);
                // What the ability does beside its mana: the sentences after "Add ...." (a painland's damage).
                String rider = effect.matches("(?s)Add [^.]*\\..*") ? effect.replaceFirst("(?s)Add [^.]*\\.\\s*", "") : "";
                rider = rider.replaceAll("\\.$", "");
                List<String> extra = new ArrayList<>();
                if (!cost.equals("{T}")) extra.add("costs " + cost);
                if (!rider.isEmpty()) extra.add(rider);
                String tail = extra.isEmpty() ? "" : " (" + String.join("; ", extra) + ")";
                weigh |= !extra.isEmpty();
                if (part.isAnyMana() || part.isComboMana()) {
                    for (String m : new String[]{"W", "U", "B", "R", "G", "C"}) if (part.canProduce(m, ma)) items.add(m + tail);
                } else if (part.isSpecialMana() || part.getOrigProduced() == null) {
                    items.add("(" + d + ")");
                } else {
                    items.add(part.getOrigProduced().replaceAll("[{}\\s]", "").toUpperCase(java.util.Locale.ROOT) + tail);
                }
            }
        } catch (RuntimeException e) { Swallow.note("SeatObservation.makesNote", e); return ""; }
        return items.size() > 1 || (weigh && !items.isEmpty()) ? " makes: " + String.join(" | ", items) : "";
    }

    /** Per-copy land listing grouped by name and tap state, each copy carrying its handle. */
    private String lands(Player p) {
        int untapped = 0, total = 0;
        LinkedHashMap<String, int[]> byName = new LinkedHashMap<>();
        LinkedHashMap<String, StringBuilder[]> handles = new LinkedHashMap<>();
        Map<String, String> notes = new HashMap<>();
        for (Card c : p.getCardsIn(ZoneType.Battlefield)) {
            if (!c.isLand()) continue;
            total++;
            boolean tapped = c.isTapped();
            if (!tapped) untapped++;
            String key = identityKnown(c) ? safeName(c) : "face-down land";
            byName.computeIfAbsent(key, k -> new int[2])[tapped ? 1 : 0]++;
            // The seat's own source says once per name what each of its mana abilities makes (makesNote).
            if (p == viewer && identityKnown(c)) notes.putIfAbsent(key, makesNote(c));
            StringBuilder[] hs = handles.computeIfAbsent(key, k -> new StringBuilder[] { new StringBuilder(), new StringBuilder() });
            StringBuilder tgt = hs[tapped ? 1 : 0];
            if (tgt.length() > 0) tgt.append(' ');
            Tracked t = sight(c, identityKnown(c));
            tgt.append('@').append(t.handle);
            if (t.showWas(safeTurn())) tgt.append("(was @").append(t.predecessor).append(')');
            // What sets this copy apart, beside its handle: an animated or awakened land's P/T and counters, damage, what
            // it remembers (Cavern of Souls' type). The grouped summary dropped all of it (surface check).
            if (identityKnown(c)) {
                StringBuilder x = new StringBuilder();
                if (c.isCreature()) x.append(' ').append(c.getNetPower()).append('/').append(c.getNetToughness());
                String cts = counters(c);
                if (!cts.isEmpty()) x.append(" [").append(cts).append(']');
                try { int dmg = c.getDamage(); if (dmg > 0) x.append(" [damage ").append(dmg).append(']'); } catch (Exception ignore) { Swallow.note("SeatObservation.lands#1", ignore); }
                x.append(chosen(c));
                if (x.length() > 0) tgt.append(" (").append(x.toString().trim()).append(')');
            }
        }
        StringBuilder kinds = new StringBuilder();
        for (Map.Entry<String, int[]> e : byName.entrySet()) {
            int u = e.getValue()[0], t = e.getValue()[1];
            StringBuilder[] hs = handles.get(e.getKey());
            String note = notes.getOrDefault(e.getKey(), "");
            if (u > 0) { if (kinds.length() > 0) kinds.append(", "); kinds.append(e.getKey()).append(" x").append(u).append(" [untapped ").append(hs[0]).append(']').append(note); note = ""; }
            if (t > 0) { if (kinds.length() > 0) kinds.append(", "); kinds.append(e.getKey()).append(" x").append(t).append(" [tapped ").append(hs[1]).append(']').append(note); }
        }
        return untapped + " untapped / " + total + " total" + (kinds.length() == 0 ? "" : " (" + kinds + ")");
    }

    /** A graveyard's list under the profile's cap: the engine keeps it oldest first and its top (the last card) is
     *  the one that matters, so a cap drops the OLDEST and says so first. (zoneList dropped the newest.) */
    String yardList(Iterable<Card> cards, int cap) {
        List<Card> all = new ArrayList<>();
        for (Card c : cards) all.add(c);
        if (all.size() <= cap) return zoneList(all, cap);
        int older = all.size() - cap;
        return "(+" + older + " older not shown; profile cap " + cap + ") " + zoneList(all.subList(older, all.size()), cap);
    }

    private String zoneList(Iterable<Card> cards, int cap) {
        StringBuilder b = new StringBuilder();
        int n = 0, shown = 0;
        for (Card c : cards) {
            n++;
            if (shown >= cap) continue;
            if (b.length() > 0) b.append(", ");
            b.append(describe(c, false));
            shown++;
        }
        if (n > shown) b.append(" (+").append(n - shown).append(" more not shown; profile cap ").append(cap).append(')');
        return b.length() == 0 ? "(none)" : b.toString();
    }

    /** The stack line's label; the greedy floor (GreedyBridge) reads it to know the stack is empty. */
    static final String STACK_LINE = "STACK (engine, top first): ";

    String stack() {
        try {
            int n = game.getStack().size();
            if (n == 0) return "(empty)";
            // Not "pending": with its own Duress here, Luna read "1 pending" as a choice it was owed (C3 ANT, T3).
            StringBuilder b = new StringBuilder(n + " not yet resolved (" + (n == 1 ? "it resolves" : "the top one resolves")
                    + " when both players pass in a row): ");
            int idx = n;
            boolean first = true;
            for (SpellAbilityStackInstance si : game.getStack()) {
                if (!first) b.append(" | ");
                first = false;
                b.append('#').append(idx--).append(' ');
                b.append(si.isSpell() ? "spell " : si.isTrigger() ? "trigger of " : "ability of ");
                Card src = si.getSourceCard();
                boolean known = src != null && faceKnown(src);
                b.append(src == null ? "?" : shortRef(src));
                Player who = si.getActivatingPlayer();
                b.append(" (").append(who == null ? "?" : (who == viewer ? "you" : who.getName())).append(')');
                // A copy has the optional costs of the spell it copies (rule 707.10: a copy of a kicked spell is
                // kicked) but was not cast, so no cast-from mark.
                if (si.isSpell() && si.getSpellAbility() != null && si.getSpellAbility().isCopied())
                    b.append(" [copy]").append(castMarks(si.getSpellAbility(), src, true));
                else if (si.isSpell()) b.append(castMarks(si.getSpellAbility(), src, false));
                if (known) {
                    // Redacted like every engine message: "Aether Vial (4) - ..." carried the engine id 4, and
                    // the seat read it as four charge counters (runs/luna-v9/g5, T7).
                    String d = redactIds(LlmSpikeGui.flat(engineNotesOut(si.getStackDescription(), si.getSpellAbility())));
                    if (d != null && !d.isEmpty()) b.append(": ").append(d);
                    String copies = copiesMade(si);
                    if (!copies.isEmpty()) b.append(" -> ").append(copies);
                }
                String t = targets(si);
                if (!t.isEmpty()) b.append(" -> targets: ").append(t);
            }
            return b.toString();
        } catch (Exception e) { Swallow.note("SeatObservation.stack#r1", e); return "?"; }
    }

    /** How a spell on the stack was cast, public to every player and absent from its stack text (Into the Roil
     *  reads "if this spell was kicked" kicked or not): the optional costs paid (the engine's own record,
     *  {@code getOptionalCosts}, as StackItemView.getOptionalCostString reads it), the alternative cost, and a
     *  zone other than the hand it was cast from, with the exile the keyword's replacement applies (flashback,
     *  harmonize, beam me up and jump-start exile it as it leaves the stack; a may-play with ReplaceGraveyard
     *  exiles it instead of a graveyard). Empty for a spell cast from the hand for its mana cost. {@code copy}: only
     *  the optional costs, which a copy shares (rule 707.10). */
    static String castMarks(SpellAbility sa, Card src, boolean copy) {
        if (sa == null) return "";
        StringBuilder m = new StringBuilder();
        try {
            SpellAbility root = sa.getRootAbility();
            Set<forge.game.spellability.OptionalCost> paid = EnumSet.noneOf(forge.game.spellability.OptionalCost.class);
            for (forge.game.spellability.OptionalCost oc : root.getOptionalCosts()) paid.add(oc);
            int multi = root.hasOptionalKeywordAmount(Keyword.MULTIKICKER) ? root.getOptionalKeywordAmount(Keyword.MULTIKICKER) : 0;
            boolean k1 = paid.contains(forge.game.spellability.OptionalCost.Kicker1), k2 = paid.contains(forge.game.spellability.OptionalCost.Kicker2);
            if (multi > 0) m.append(" [multikicked ").append(multi).append(']');
            if (k1 && k2) m.append(" [kicked: both kickers]");
            else if (k2) m.append(" [kicked: second kicker]");
            else if (k1) m.append(" [kicked]");
            for (forge.game.spellability.OptionalCost oc : paid) {
                switch (oc) {
                    case Buyback: m.append(" [buyback]"); break;
                    case Entwine: m.append(" [entwined]"); break;
                    case Bargain: m.append(" [bargained]"); break;
                    case PromiseGift: m.append(" [gift promised]"); break;
                    case Offering: m.append(" [offering]"); break;
                    case Teamwork: m.append(" [teamwork]"); break;
                    case Flash: m.append(" [paid extra for flash]"); break;
                    case Generic: m.append(" [optional additional cost paid]"); break;
                    default: break;   // kickers above; retrace and jump-start with the zone; pip reductions
                }
            }
            if (copy) return m.toString();
            forge.game.spellability.AlternativeCost alt = root.getAlternativeCost();
            String how = paid.contains(forge.game.spellability.OptionalCost.Jumpstart) ? "jump-start"
                    : paid.contains(forge.game.spellability.OptionalCost.Retrace) ? "retrace"
                    : alt == null ? null : alt.name().replaceAll("([a-z])([A-Z])", "$1 $2").toLowerCase(Locale.ROOT);
            Zone from = src == null ? null : src.getCastFrom();
            ZoneType zt = from == null ? null : from.getZoneType();
            if (zt != null && zt != ZoneType.Hand && zt != ZoneType.Stack) {
                m.append(" [cast from ").append(zt == ZoneType.Command ? "the command zone" : zt.name().toLowerCase(Locale.ROOT));
                if (how != null) m.append(": ").append(how);
                if (root.isFlashback() || root.isHarmonize() || root.isBeamMeUp() || root.isJumpstart())
                    m.append("; exiled as it leaves the stack");
                else if (root.getMayPlay() != null && root.getMayPlay().hasParam("ReplaceGraveyard"))
                    m.append("; exiled instead if it would go to a graveyard");
                m.append(']');
            } else if (how != null) {
                m.append(" [cast for its ").append(how).append(" cost]");
            }
        } catch (Exception e) { Swallow.note("SeatObservation.castMarks", e); }
        return m.toString();
    }

    /** A trigger's text without the note Forge appends for its own debugging, " [" + the trigger's important stack
     *  objects + "]" (WrappedAbility.getStackDescription): "[Card: Tendrils of Agony (7), Activator: Seat, SpellAbility:
     *  ...]", "[Zone Changer: Chrome Mox (18)]". The card and its text are already in the line. */
    static String engineNotesOut(String d, forge.game.spellability.SpellAbility sa) {
        try {
            String note = d == null || sa == null || sa.getTrigger() == null ? "" : sa.getTrigger().getImportantStackObjects(sa);
            return note.isEmpty() ? d : d.replace(" [" + note + "]", "");
        } catch (Exception e) { return d; }
    }

    /** "makes N copies" for a copy effect on the stack (storm, Twincast), N as the engine counts it now. */
    private static String copiesMade(SpellAbilityStackInstance si) {
        try {
            forge.game.spellability.SpellAbility sa = si.getSpellAbility();
            for (forge.game.spellability.SpellAbility part = sa; part != null; part = part.getSubAbility()) {
                if (part.getApi() != forge.game.ability.ApiType.CopySpellAbility) continue;
                int n = forge.game.ability.AbilityUtils.calculateAmount(part.getHostCard(), part.getParamOrDefault("Amount", "1"), part);
                return "makes " + n + (n == 1 ? " copy" : " copies");
            }
        } catch (Exception ignore) { Swallow.note("SeatObservation.copiesMade#1", ignore); }
        return "";
    }

    private String targets(SpellAbilityStackInstance root) {
        StringBuilder t = new StringBuilder();
        for (SpellAbilityStackInstance si = root; si != null; si = si.getSubInstance()) {
            TargetChoices tc;
            try { tc = si.getTargetChoices(); } catch (Exception e) { Swallow.note("SeatObservation.targets#r1", e); continue; }
            if (tc == null) continue;
            for (GameObject o : tc) {
                if (t.length() > 0) t.append(", ");
                if (o instanceof Card) t.append(shortRef((Card) o));
                else if (o instanceof Player) t.append(((Player) o).getName());
                else if (o instanceof SpellAbility) {
                    Card h = ((SpellAbility) o).getHostCard();
                    t.append("spell/ability of ").append(h == null ? "?" : shortRef(h));
                } else t.append(String.valueOf(o));
            }
        }
        return t.toString();
    }

    String combat() {
        try {
            Combat cb = game.getCombat();
            if (cb == null) return "none";
            StringBuilder b = new StringBuilder();
            Player atk = cb.getAttackingPlayer();
            b.append(atk == null ? "?" : (atk == viewer ? "you" : atk.getName())).append(" attacking");
            List<Card> attackers = cb.getAttackers();
            if (attackers.isEmpty()) return b.append("; no attackers declared").toString();
            for (Card a : attackers) {
                b.append("; ").append(shortRef(a)).append(" -> ");
                GameEntity d = cb.getDefenderByAttacker(a);
                if (d instanceof Player) b.append(((Player) d) == viewer ? "you" : d.getName());
                else if (d instanceof Card) b.append(shortRef((Card) d));
                else b.append('?');
                // A band is blocked as one (CR 702.22): who attacks with whom.
                forge.game.combat.AttackingBand band = cb.getBandOfAttacker(a);
                if (band != null && band.getAttackers().size() > 1) {
                    b.append(" (in a band with ");
                    boolean f = true;
                    for (Card o : band.getAttackers()) if (o != a) { if (!f) b.append(", "); f = false; b.append(shortRef(o)); }
                    b.append(')');
                }
                List<Card> blockers = cb.getBlockers(a);
                if (blockers != null && !blockers.isEmpty()) {
                    b.append(" blocked by ");
                    boolean f = true;
                    for (Card bl : blockers) { if (!f) b.append(", "); f = false; b.append(shortRef(bl)); }
                } else {
                    b.append(cb.isBlocked(a) ? " (blocked)" : " (unblocked)");
                }
            }
            return b.toString();
        } catch (Exception e) { Swallow.note("SeatObservation.combat#r1", e); return "?"; }
    }

    private String notVisible() {
        StringBuilder b = new StringBuilder();
        for (Player p : game.getPlayers()) {
            if (p == viewer) continue;
            b.append(p.getName()).append("'s hand (").append(p.getCardsIn(ZoneType.Hand).size()).append(" cards) and library (")
             .append(p.getCardsIn(ZoneType.Library).size()).append("); ");
        }
        b.append("your library (").append(viewer.getCardsIn(ZoneType.Library).size()).append(", order unknown); ");
        // The fixed sentences ("continuous effects are applied ...", "only the decision below is pending") are the guide's,
        // said once (critique P8).
        b.append("face-down identities you may not look at.");
        for (String o : omissions) b.append(' ').append(o).append('.');
        return b.toString();
    }

    // ---- INSPECT tool -------------------------------------------------------------------------

    /** {@code @N}: current public characteristics of an observed object, or its historical record when
     *  it is no longer current. Any other text: public card-database reference for that exact name. */
    /** The current, visible object a handle names, or null (unknown, historical or hidden). */
    Card currentCard(int h) {
        Tracked t = byHandle.get(h);
        if (t == null) return null;
        Card c = null;
        try { for (Card x : game.getCardsInGame()) if (x.getId() == t.engineId) { c = x; break; } } catch (Exception ignore) { Swallow.note("SeatObservation.currentCard#1", ignore); }
        boolean current = c != null && byEngineId.get(t.engineId) == t && !t.pendingNew && c.getGameTimestamp() == t.timestamp;
        return current && mayLook(c) ? c : null;
    }

    String inspect(String arg) {
        settleHiddenExits();
        if (arg == null) return "ERROR: INSPECT needs @<handle> or an exact card name.";
        String a = arg.trim();
        if (a.isEmpty()) return "ERROR: INSPECT needs @<handle> or an exact card name.";
        // The model copies an option as it reads, "Cavern of Souls @11": the handle names the object
        // (runs/compare two-tier seed 82 asked that and was told no such card exists).
        java.util.regex.Matcher hm = java.util.regex.Pattern.compile("@(\\d+)").matcher(a);
        if (!a.startsWith("@") && hm.find()) a = "@" + hm.group(1);
        if (a.startsWith("@")) {
            int h;
            try { h = Integer.parseInt(a.substring(1).trim().split("\\s+")[0]); } catch (Exception e) { return "ERROR: malformed handle."; }
            Tracked t = byHandle.get(h);
            if (t == null) return "ERROR: unknown handle @" + h + " (handles exist only for objects you have observed).";
            Card c = null;
            try { for (Card x : game.getCardsInGame()) if (x.getId() == t.engineId) { c = x; break; } } catch (Exception ignore) { Swallow.note("SeatObservation.inspect#1", ignore); }
            boolean current = c != null && byEngineId.get(t.engineId) == t && !t.pendingNew && c.getGameTimestamp() == t.timestamp;
            if (!current || !mayLook(c)) {
                return "@" + h + " is HISTORICAL (no longer the current object, or now in a zone you cannot see). Last seen: "
                        + (t.lastKnownName == null ? "identity unknown" : t.lastKnownName)
                        + (t.lastZone == null ? "" : " in " + t.lastZone) + ". Use current handles for current objects."
                        + trailNote(t);
            }
            StringBuilder b = new StringBuilder("@").append(h).append(" (current): ").append(describe(c, false));
            b.append("\nzone: ").append(zoneTypeOf(c)).append(" | controller: ").append(c.getController() == viewer ? "you" : c.getController().getName())
             .append(" | owner: ").append(c.getOwner() == viewer ? "you" : c.getOwner().getName());
            if (identityKnown(c)) {
                b.append("\ntypes: ").append(typeLine(c));
                try { String mc = PlayerControllerLLM.costStr(c); if (mc != null) b.append(" | cost ").append(mc); } catch (Exception ignore) { Swallow.note("SeatObservation.inspect#2", ignore); }
                try { String o = c.getOracleText(); if (o != null && !o.isEmpty()) b.append("\noracle: ").append(LlmSpikeGui.flat(o)); } catch (Exception ignore) { Swallow.note("SeatObservation.inspect#3", ignore); }
                try {
                    // A face-down card the seat may look at (its own morph) is already shown by its real face.
                    String other = c.isToken() || c.isFaceDown() ? null : otherFace(c.getRules(), c.getCurrentStateName() != CardStateName.Original);
                    if (other != null) b.append("\nother face: ").append(other);
                } catch (Exception ignore) { Swallow.note("SeatObservation.inspect#6", ignore); }
                String eff = engineText(effectText(c));
                if (!eff.isEmpty()) b.append("\nwhat it does: ").append(eff);
                List<String> granted = engineTexts(grantedTexts(c));
                if (!granted.isEmpty()) b.append("\ngranted: ").append(String.join("; ", granted));
            } else {
                b.append("\ntypes: ").append(typeLine(c)).append(" | identity hidden from you (face-down)");
            }
            b.append(trailNote(t));
            return b.toString();
        }
        try {
            PaperCard pc = StaticData.instance().getCommonCards().getCard(a);
            if (pc == null) {
                // A token has no database entry: `inspect "Cat Warrior Token"` found nothing (GAME-LOOP-LOG, OPEN since
                // 2026-10-14). A current object the seat can see by that name answers instead, as its handle would.
                String want = a.replaceFirst("(?i)\\s+token$", "");
                for (Map.Entry<Integer, Tracked> e : byHandle.entrySet()) {
                    String nm = e.getValue().lastKnownName;
                    if (nm == null || !nm.replaceFirst("(?i)\\s+token$", "").equalsIgnoreCase(want)) continue;
                    String seen = inspect("@" + e.getKey());
                    if (seen.contains("(current)")) return seen;
                }
                return "ERROR: no card named '" + a + "' in the card database, and nothing you can see is called that.";
            }
            forge.card.CardRules r = pc.getRules();
            StringBuilder b = new StringBuilder("CARD REFERENCE (public database text; not evidence that this card is in the game): ")
                    .append(r.getName());
            try { if (r.getManaCost() != null) b.append(" ").append(r.getManaCost().getShortString()); } catch (Exception ignore) { Swallow.note("SeatObservation.inspect#4", ignore); }
            b.append("\ntypes: ").append(r.getType());
            try { if (r.getType().isCreature()) b.append(" | ").append(r.getPower()).append('/').append(r.getToughness()); } catch (Exception ignore) { Swallow.note("SeatObservation.inspect#5", ignore); }
            b.append("\noracle: ").append(LlmSpikeGui.flat(r.getOracleText()));
            String other = otherFace(r, false);
            if (other != null) b.append("\nother face: ").append(other);
            return b.toString();
        } catch (Exception e) {
            return "ERROR: card lookup failed.";
        }
    }

    /** Stamp how old a reveal is: "T3: (8 turns ago) saw their hand ...". The turn stamp was already
     *  there; the AGE is what makes an old read look old. It is a fact and nothing more — whether an
     *  old read is still true depends on what the opponent did since, which the seat can see and the
     *  harness cannot judge (a hand read is still right eight turns later against an opponent who
     *  has cast nothing). A reveal from the current turn is left unstamped. */
    private static final java.util.regex.Pattern REVEAL_TURN = java.util.regex.Pattern.compile("^(?:\\[E\\d+\\] )?T(\\d+):");

    private String staleLabel(String reveal) {
        try {
            // A recorded reveal reads "[E<n>] T<turn>: <text>" (see recordReveal).
            java.util.regex.Matcher m = REVEAL_TURN.matcher(reveal);
            if (!m.find()) return reveal;
            int age = safeTurn() - Integer.parseInt(m.group(1));
            if (age <= 0) return reveal;
            return reveal.substring(0, m.end()) + " (" + age + " turn" + (age == 1 ? "" : "s") + " ago)" + reveal.substring(m.end());
        } catch (Exception e) { return reveal; }
    }

    /** This object's zone history, for the INSPECT answer. Empty when we never saw it move. */
    private static String trailNote(Tracked t) {
        if (t == null || t.trail.isEmpty()) return "";
        return "\nhistory: " + String.join(" | ", t.trail);
    }

    static String inspectInstructions() {
        return "INSPECT TOOL: you may also reply with exactly ONE line `INSPECT @<handle>` for the current public "
                + "characteristics and rules text of an object you can see, or `INSPECT <exact card name>` for public "
                + "card-database text. Inspecting an object you have seen also shows its zone history (`history: ...`). "
                + "INSPECT shares the MEMORY tool budget and never reveals hidden identities.\n";
    }
}
