package forge.spike;

import java.nio.charset.StandardCharsets;

import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.swing.SwingUtilities;

import com.google.common.collect.Lists;

import forge.GuiDesktop;
import forge.LobbyPlayer;
import forge.Singletons;
import forge.card.ICardFace;
import forge.ai.AiProfileUtil;
import forge.ai.LobbyPlayerAi;
import forge.ai.PlayerControllerAi;
import forge.deck.Deck;
import forge.deck.DeckSection;
import forge.deck.DeckgenUtil;
import forge.game.Game;
import forge.game.GameEntity;
import forge.game.GameLogEntry;
import forge.game.GameRules;
import forge.game.GameType;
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
import forge.game.player.RegisteredPlayer;
import forge.game.spellability.AbilitySub;
import forge.game.spellability.SpellAbility;
import forge.game.spellability.TargetRestrictions;
import forge.game.zone.ZoneType;
import forge.gamemodes.match.HostedMatch;
import forge.player.LobbyPlayerHuman;
import forge.gui.GuiBase;
import forge.util.ITriggerEvent;
import forge.util.MyRandom;
import forge.util.collect.FCollectionView;

/**
 * SPIKE (throwaway): launch the real Forge desktop window and WATCH two custom
 * LLM PlayerControllers play a game AGAINST EACH OTHER in the GUI (watched, or with one person seated).
 *
 * v2 of the Opus-vs-Opus variant. Goals of this pass:
 *   1. FULL CONTEXT — every decision prompt carries a compact snapshot of the whole
 *      game state (both boards, hands, graveyards, life, lands, stack) plus a per-seat
 *      deck game-plan framing sent once into a persistent per-seat conversation (chat style).
 *   2. ROUTE (NEARLY) ALL DECISIONS TO THE LLM — beyond mulligan/play/attack/block, a single
 *      generic decision router is adapted onto the high-value choice callbacks: discard
 *      (the Faithless-Looting / reanimator-fuel fix), single & multi entity selection,
 *      cards-for-effect, confirmAction, chooseNumber. Spell TARGETING is routed too:
 *      chosen spells get engine-validated, LLM-picked targets set BEFORE the AI cast path
 *      (ensureTargetsSet — that path runs no targeting for ordinary spells and would fizzle),
 *      and a chooseTargetsFor override covers the remaining engine-initiated targeting paths.
 *   3. MODEL TIERING — a fast model (haiku) handles high-frequency low-stakes spots; the
 *      smart model (opus) handles load-bearing sequencing/combat/targets. A per-game call
 *      budget and try/catch->AI on every override guarantee it never hangs or crashes.
 *
 * Run with working dir = forge-gui-desktop/ so assets resolve to ../forge-gui/res.
 */
public final class LlmSpikeGui {
    private LlmSpikeGui() {}

    /** Eval-mode JSONL logger (opt-in via EVAL_OUT=<dir>). One file per game; every decision and the
     *  final game summary land here so batch runs produce a dataset, not scrollback. */
    /** One number for "the interface the model plays through" (docs/STANDARDS.md section 8): bumped
     *  whenever what the seat is asked, when it is asked, or what its answer does changes, beside the
     *  per-layer versions. Games across an epoch are not compared. Epoch 2 = the 2026-10-15 bottleneck
     *  work (window rows, intent carry and cancel, X/modes/targets, trigger targets, attack targets,
     *  votes and effect casts, mana sources, model yields, ONE_TIER, neutral asks). Epoch 3: a cost ask
     *  (sacrifice, exile, discard, return, tap) can cancel a play that is not committed yet. Epoch 4:
     *  how a Phyrexian symbol is paid (life or mana) is asked. Epoch 5: engine notices (a named card, a
     *  chosen colour) are shown; an unparsed play or block is said, not read as PASS / NONE; block pairs
     *  keep names with commas; the per-turn play cap is 80 under the faithful profile; a PLAN line at any
     *  decision replaces the plan (a goal and steps); the seat can report a broken question. Epoch 6:
     *  the mana line says its colours over-count; call markup past the budget is recorded as exhausted.
     *  Epoch 7: on a backend with function calling every decision is answered by calling `answer`
     *  (AnswerTool, ANSWER_TOOL=0 opts out) and the plan, cast list, opponent read and card-lines note are
     *  tool arguments, not lines.
     *  Epoch 8: under the faithful profile the system prompt is rewritten from the prompt audit (the deck,
     *  how the interface works, how to read the state, Legacy terms; no coaching, no reasoning cap, no
     *  worked examples), the state legend is said once there instead of in every message (observation
     *  v24), and the decision text is the last thing in each message. The harness shortcuts are off by
     *  default: no mulligan heuristic, no skip heuristics, one tier (no question sent to a no-reasoning
     *  call); each comes back only with MULLIGAN_HEURISTIC=1, SKIP_HEURISTICS=1, ONE_TIER=0.
     *  Epoch 9: the golden checks (GoldenChecksTest, docs/harness/GOLDEN-CHECKS.md): no faithful ask cuts its
     *  question or shows an engine id or CARDNAME; the mulligan and a wide number carry the observation and
     *  a DECISION; retries re-send the whole ask; a divided spell's split is asked from the target hook; a
     *  "(castable)" hand tag means the menu can cast it; discard/delve asks no longer coach.
     *  Epoch 10: a multi-zone exile cost names its zones in words ("graveyard or hand", #109); a tap-cost
     *  menu leaves out what a RAISED mana cost's payment taps (#110); under PLAN_EXECUTE a plan-executed
     *  step's follow-up asks carry that step (#108); PLAN_EXECUTE and TIER_FAST_TYPES are stamped on the
     *  game line (#117). The harness no longer limits the model (docs/harness/MODEL-LIMITS.md): uncut
     *  history, reveals and card text, 16 tool calls an ask, any number of previews, budgets as loop guards
     *  only.
     *  Epoch 11: the answer tool nudges once for a missing call and takes `keep_untapped` on a play; the
     *  faithful mulligan and card-naming asks state facts in plain sentences.
     *  Epoch 12: `steps` is offered (and the play ask mentions it) only under PLAN_EXECUTE, the only
     *  setting that carries the steps out; a tap part with exactly as many candidates as it needs takes
     *  them, and what a tap part names is held while that ability's mana is paid (#111).
     *  Epoch 13: no text alternative on a tool ask (answer-tool-v7): a reply that calls nothing is reminded,
     *  then lost; its prose is never read as the answer.
     *  Epoch 14: no engine fallback where the seat can decide: blocker/attacker damage order is asked; a
     *  mana keep set that cannot pay is asked again, then the payable prefix kept (never the engine's plan);
     *  card naming, modes and targets on error take fixed legal choices; a short cost pick takes the first
     *  legal cards; empty choices return empty without asking Forge's AI.
     *  Epoch 15: a model's filled-in defaults do nothing (answer-tool-v8): `yield` "none" first, an empty
     *  `keep_untapped` is not said, and handles that name no source ask the mana question.
     *  Epoch 16: convoke/improvise, single-target retargeting, redirection and mana from the pool are the seat's.
     *  Epoch 17: every retargeting and effects played without the stack. Epoch 18: delve is the seat's; a
     *  crashed game has no winner. Epoch 19: a yield never passes the seat's own main phase (answer-tool-v9).
     *  Epoch 20: the seat sees the known top of its own library (observation-faithful-v27).
     *  Epoch 21: the first engine patch: the colour an any-colour source makes for generic is the seat's.
     *  Epoch 22: stack text redacted of engine ids, card text without literal \\n (observation-faithful-v28).
     *  Epoch 23: no engine id inside a name (an effect named after its source; observation-faithful-v29).
     *  Epoch 24: a target question's trigger text is redacted; an optional target declined is the seat's decision.
     *  Epoch 25: mana available is the engine's mana per source, not a count of sources (observation-faithful-v30).
     *  Epoch 26: each block names its source (engine, Forge game log, the seat's notes); the opponent's casts and
     *  land drops come from engine events, not log wording (observation-faithful-v31).
     *  Epoch 27: questions name cards without engine ids (one name function); mode and target questions say the
     *  announced X.
     *  Epoch 28: a mulligan at five cards or fewer is the seat's (the floor only with MULLIGAN_HEURISTIC=1).
     *  Epoch 29: the plan is a note, not a commitment: every decision is re-made on the state then (answer-tool-v10).
     *  Epoch 30 (2026-10-16 independent review): no reasoning cap and one answer line on a tool ask (answer-tool-v11);
     *  a dead bridge takes the fixed legal option, never one read from the plan's prose; a lookahead preview
     *  re-deals the opponent's hand first, so it reveals no hidden card (lookahead-preview-v6).
     *  Epoch 31 (2026-10-16, C3 ANT Storm games): a colour the card decides (Chrome Mox) counts in mana available, ability
     *  text names the card (no CARDNAME), and a preview keeps imprinted cards (observation-faithful-v32,
     *  lookahead-preview-v7).
     *  Epoch 32 (2026-10-16, combo lines): a payment asked mid-way (an any-colour source) keeps the AI memory it uses, so
     *  the second Lotus Petal pays (Ad Nauseam); a mana ability with a cost beyond tapping (Lion's Eye Diamond, Spirit
     *  Guides) is on the menu; storm copies' new targets are the seat's and the copies are called copies; exile and an
     *  unordered graveyard are not ordered; a preview plays an alternative cost and holds the stack (lookahead-preview-v8).
     *  Epoch 44 (2026-10-17, game loop g02): the attack outlook says what its number is, "(2 damage)", not "(2)"
     *  (lookahead-preview-v9).
     *  Epoch 33 (2026-10-16): the stack says "not yet resolved", not "pending", carries no Forge debug note, and a copy
     *  effect says how many copies it makes; identical storm copies are not ordered (observation-faithful-v33).
     *  Epoch 34 (2026-10-16, surface checks): a counterspell targets the spell on the stack, not its card (it countered
     *  nothing), and Stifle's abilities are offered; values a cast announces (a Shoal's X, X in a life cost) are the
     *  seat's; a cast at another cost than the card's basic spell is labelled with that cost.
     *  Epoch 35 (2026-10-16, ways to play a card): optional costs (kicker, buyback, entwine, bargain) are asked after the
     *  pick, from the menu and from effects; a spell playable only with one (retrace, jump-start, offering) is offered
     *  with it; emerge is offered and its sacrifice is the seat's; a spell or trigger with several targets is asked for
     *  the set; a creature spell's option shows its rules text; no face-down 2/2 off the battlefield
     *  (observation-faithful-v34).
     *  Epoch 36 (2026-10-16, issues #224/#225): a declared damage assignment order is followed, not asked again; an
     *  "up to" cost reduction is asked only in the real payment.
     *  Epoch 37 (2026-10-16, state facets): the initiative, city's blessing, day/night, phased-out permanents, what a
     *  permanent remembers (named card, chosen type, imprint, token) and counters off the battlefield are shown
     *  (observation-faithful-v35).
     *  Epoch 38 (2026-10-16): optional costs picked together are checked together (two kickers payable alone, not both).
     *  Epoch 39 (2026-10-17, every way to play): pricing an optional cost no longer leaves a Defiler's reduction on the
     *  spell; harmonize is priced with its tap and its power asked from the payable ones; an alternative-cost option
     *  shows the card's text and the cost it pays.
     *  Epoch 40 (2026-10-17, keyword sweep and gauntlet): a cost with exactly as many candidates as it takes is paid
     *  with them, not left to Forge's AI (which declined to exile Altar of the Wretched for a craft); a play that
     *  failed to pay is not offered again in its window; a loyalty ability that adds mana is on the menu; floating
     *  mana is not asked while pricing (StackOverflowError); the log drops Forge's trigger notes
     *  (observation-faithful-v36); a prevent-effect cost names its card; attackers can form bands; exert, enlist,
     *  splice, coin flips, shield counters, dice, stickers, contraptions, attractions, starting hands and assist are the
     *  seat's (Forge's AI decided them), and a spliced spell is retargeted by the seat, not vetoed by Forge's AI; an
     *  ability's costs beyond mana are checked at its least X, and a non-mana X is capped by what can pay it; spree
     *  modes are offered only when payable; convoking creatures are not counted as mana when a land is kept, and a
     *  convoke that leaves the rest unpayable is asked again.
     *  Epoch 41 (2026-10-17, owner: "if it's a legal action we don't disallow it"): what can be paid is the engine's
     *  legality test, not Forge AI's taste (legallyPayable); a cost may be paid with the ability's own target; casualty
     *  candidates are not filtered; who crews, and which creatures sharing a type tap, are the seat's; mana abilities
     *  are on the menu (floating mana); a creature that can block more attackers may.
     *  Epoch 45 (2026-10-17): the guide lists every hand tag and what a mana ability's ACTIVATE does
     *  (observation-faithful-v37, seat-tools-v11); a kept mana source the engine cannot pay around is released and
     *  the cost paid again; a cancelled modal spell keeps no modes; delve's least count is the engine's test payment;
     *  a preview restores every target it set, and a target choice of a play can be previewed (lookahead-preview-v10).
     *  Epoch 46 (2026-10-17): the resolve line of a state-dependent pump (+X where X is the target's power, e.g.
     *  Berserk) is captured before the effect applies (HARNESS PATCH of forge/game/zone/MagicStack.java), so the
     *  seat's GAME HISTORY no longer contradicts the stack preview it was shown (g06 seed 4106 T7, "+5/+0" vs "+10/+0").
     *  Epoch 47 (2026-10-18): the engine's filter syntax is said in words: a cost label read "Exile a Card.Blue+Other
     *  card" (Force of Will) and a card-name ask "(must match: Card.nonLand)" (g05, Cabal Therapy).
     *  Epoch 48 (2026-10-18): the same in the state's stack and history lines (g07, Shallow Grave's "returns a
     *  Creature.TopGraveyardCreature+YouCtrl card"; observation-faithful-v38).
     *  Epoch 49 (2026-10-18): filters say who controls ("creatures an opponent controls"), a chosen or shared name, and
     *  a bare filter as a plural; an unsayable condition reads "the creatures the card describes" (v39). A pick that is
     *  one of several for the same effect ("(3 / 5)", Doomsday) says the cards already picked (g08).
     *  Epoch 50 (2026-10-18): the header before the first turn says "before the first turn (opening hands)", not
     *  "Turn 0 null (active: ? | priority: ?)" (observation-faithful-v40; a sweep of runs/ found it on every mulligan);
     *  no mana reads "none", and a subjectless stack sentence reads "It gains" (v41); "cast CAST", "Choose a Creature to
     *  name" and "top of Seat library" read as English.
     *  Epoch 51 (2026-10-18): a creature type is said in its own plural on an option ("Elves", not Forge's "Elfs"),
     *  and a preview plays a mana ability and shows the mana it adds.
     *  Epoch 52 (2026-10-18, rules puzzle pilot): a spell whose targets are all "up to" is offered with none to target
     *  (Finale of Promise); a source whose tap damage is lethal pays (City of Brass at 1 life, an engine patch); a
     *  block set the engine objects to (menace, "must block") goes back to the seat with the engine's reason.
     *  Epoch 53 (2026-10-18, rules puzzle batch 2): an activated ability's alternative cost is offered (Forge Anew:
     *  equip for {0}); an "up to one" target with a single candidate is asked, with "No target" offered.
     *  Epoch 54 (2026-10-18): the seat clears Forge's static AiCache where Forge's AI does, so answers cached against
     *  this game (isPreventCombatDamageThisTurn) are not read stale; a preview survives a card remembered outside
     *  every copied zone (lookahead-preview-v13, runs/loop/g16).
     *  Epoch 55 (2026-10-18, rules puzzle batch 4): a choice list's section headers ("--PERMANENTS:--", Forge's
     *  divider cards in "choose a source") are not offered as options.
     *  Epoch 56 (2026-10-18): combat damage divided as the attacker chooses (the 2024 rules, Forge's default here) is
     *  asked as amounts per blocker and, with trample, the player, checked against the lethal-first trample rule; it was
     *  an order with damage cascading lethal-first, which hid every other legal split.
     *  Epoch 57 (2026-10-18): "lethal damage" for assignment is the rule's (toughness minus damage, 1 with deathtouch),
     *  not Forge AI's estimate of what kills, which forced legal trample splits past indestructible, protected or
     *  shielded blockers (rules pilot RP_156-RP_160).
     *  Epoch 58 (2026-10-18): a preview no longer fails on a prepared card (Enroot) in any copy, the simulator's internal
     *  ones included: an engine patch to GameCopier (runs/loop/g23), lookahead-preview-v14.
     *  Epoch 59 (2026-10-19, rules puzzle batch 6): a card may pay for its own ability (Mishra's Factory tapping itself
     *  for its animate; Forge AI's mana chooser skipped it), an engine patch; the arms take a legal block set under a
     *  block requirement instead of keeping an illegal one after 64 draws.
     *  Epoch 60 (2026-10-19, runs/loop/g27): a card pays for its own ability only when the two do not both tap it;
     *  epoch 59 offered Rishadan Port's tap ability with Port as the only source, and the activation failed.
     *  Epoch 61 (2026-10-19, runs/loop/g28): a preview aims a counterspell at the spell on the copy's stack, and reports
     *  exile counts (lookahead-preview-v15).
     *  Epoch 62 (2026-10-19, rules pilot batches 7-8): a mana ability's sacrifice cost inside a payment is the seat's
     *  (Thermopod, RP_198); a forced free cast that still costs mana asks whether to pay (Sphere, RP_197); an optional
     *  cast the engine just confirmed is not asked again (suspend, RP_209); setup choices draw nothing (RP_207).
     *  Epoch 63 (2026-10-19, rules pilot batch 10): a play a static forbids (Pithing Needle, Null Rod, Gaddock Teeg) is
     *  not on the menu; the engine's canPlay() leaves those statics to checkRestrictions, which the menu never asked
     *  (Endbringer's ping under a Needle naming it was offered and played, RP_207).
     *  Epoch 64 (2026-10-19, rules pilot batch 12): each target of a divided spell gets at least 1 (CR 601.2d); the split
     *  [2 0] was taken, so Fire at two targets dealt all 2 to one.
     *  Epoch 65 (2026-10-19, pr-review of PR #268): a source whose tap damage is lethal pays last for a harness seat,
     *  not first; at 1 life with City of Brass and Llanowar Elves the payment plan tapped City for {1}.
     *  Epoch 66 (2026-10-20, authored rules puzzles): an attack the engine refuses (Silent Arbiter) is asked once more
     *  with the reason, then made legal; the engine re-asked forever. The puzzle prover targets a copy that may take
     *  new targets (Twincast), as the model seat does; Forge's AI picked it.
     *  Epoch 67 (2026-10-20, benchmark sample v1): a rules puzzle's <puzzle> block, and the Puzzle Goal card
     *  `inspect` reads, are its author's description and turn limit only; Forge's header said "Goal: Survive" on 148
     *  of 526 whose acceptance is `life p1 <= 0`, and its Name and Difficulty lines named the rule being tested.
     *  Epoch 68 (2026-10-20, hard draft h_0): Forge's AI-only payment hints (AIPhyrexianPayment: Gitaxian Probe's
     *  "Never") no longer decide what the seat may cast; a Phyrexian cost payable only with life is paid by the
     *  harness. Probe with no blue source was "(not castable now)" and off the menu.
     *  Epoch 69 (2026-10-20, BENCHMARK-V2 phase 2): a Forge puzzle's brief starts at its goal line: no name, no
     *  difficulty label (the neutral brief). The rules puzzles lost theirs in epoch 67.
     *  Epoch 70 (2026-10-20, LineFindingProbeTest): a play that fails to pay, is cancelled at its cost or is refused
     *  by the stack for want of a target is rolled back by the engine's own rollback: a cast from hand returns to the
     *  hand, the mana paid is refunded and the stack is unfrozen. The engine routine's recovery left the card in the
     *  Stack zone with nothing on the stack.
     *  Epoch 71 (2026-10-24, issue #311, harness-env grader combat.block.must-block): when the seat's blocks are lost or
     *  still illegal after the re-ask with the engine's reason, and a block requirement forbids no blocks (Prized
     *  Unicorn, a lure), the smallest legal block set is taken; "no blocks" stood illegal. It also changes how the
     *  model's own block answers are judged: a set above a global block cap (Silent Arbiter) is refused, and an
     *  at-cap set the engine's requirement check wrongly refuses is accepted when each blocker obeys a requirement
     *  and the block restrictions hold (blocksError).
     *  Epoch 72 (2026-10-24, issue #312, the grader's costs.x): a declined search answered NO at "Cancel Search?" is
     *  asked again once, saying a second decline ends the search; a second decline does (the engine re-asked forever).
     *  Epoch 73 (2026-10-26, frontier5 GLM 5.3 on hard-elf2, answer-tool-v12): a reply's answer is its first `answer`
     *  call that validates. A reply that sent its analysis in one `answer` call and its option in a second was refused
     *  twice and its decision lost to PASS, skipping main phase 1. A play decision on a tool ask reads no text.
     *  Epoch 74 (2026-11-03, answer-tool-v13): the PROPOSE_ACTIONS measurement arm. Off (the default) every prompt and
     *  schema is unchanged; on, the play menu is hidden and the seat proposes its play (docs/harness/ARCHITECTURE.md,
     *  "The propose condition").
     *  Epoch 75 (2026-11-03, answer-tool-v14): under PROPOSE_ACTIONS a play's one target is proposed with it, and suspend,
     *  foretell and the other special actions are in YOUR ACTIVATED ABILITIES (the gauntlet audit found them unproposable).
     *  Epoch 76 (2026-11-04, answer-tool-v15, pr-review #342): under PROPOSE_ACTIONS a cast naming an optional cost
     *  (Kicker) or "normal" is the normal cast, not a cost error; a cost name matches only itself ("flash" is not
     *  Flashback); a cast with no cost is the normal cast only, never the menu's one other way (Evoke); a proposed
     *  target is consumed by its own play's target step only. Unchanged off the arm.
     *  Epoch 77 (2026-11-04): a play whose sub-ability must target is offered only when that target exists (Govern the
     *  Guildless's forecast was offered with no creature in play and failed every upkeep: gauntlet kw28); a sub-ability
     *  after a part that targets (Searing Blaze, Goblin Welder) is left to the cast, as before.
     *  Epoch 78 (2026-11-05, answer-tool-v16): under PROPOSE_ACTIONS the attack and the blocks are proposed by handle
     *  and checked by the engine (CombatUtil, blocksError), refused with the rule they break, four tries, then no attack
     *  or the fixed block fallback; the candidate lists are not shown. Off the arm one fix (pr-review of #349): the menu's
     *  tool check judges each block with the set's other blocks in place, so a block beside a "must be blocked if able"
     *  attacker's blocker is no longer refused (it was judged on a combat with no blocks yet).
     *  Epoch 79 (2026-11-05, pr-review of #349): a text-grammar BLOCKS: line is judged as a set before any block is added
     *  (the global cap, then each pair with the others in place, then blocksError), as a tool answer is; added one by one,
     *  a legal block written before the block that obeys a "must be blocked if able" requirement was dropped. A pair the
     *  blocker can never make (CombatUtil.canBlock without combat) is not used and leaves the name for the next pair.
     *  Epoch 80 (2026-11-05, answer-tool-v17): the PROPOSE_TERSE arm, under PROPOSE_ACTIONS only: a rules refusal of a
     *  play or a combat declaration says only that it is illegal, with no rule, to measure the message's share of
     *  repair. Unchanged off it.
     *  Epoch 81 (2026-11-05, answer-tool-v18): the PROPOSE_NOTEBOOK arm, under PROPOSE_ACTIONS only (REFUSED EARLIER;
     *  docs/harness/ARCHITECTURE.md, "The notebook arm"). Unchanged off it.
     *  Epoch 82 (2026-11-05, PR #359's engine labeller): the PROPOSE_ACTIONS checker's land copies and refusal order
     *  (docs/harness/ARCHITECTURE.md, "The propose condition"). Unchanged off it.
     *  Epoch 83 (2026-11-06, #367): the payment check also tries the "tap N untapped X you control" mana abilities the
     *  engine's greedy test skipped (seatCanPay, tapTypeStep), so a spell Heritage Druid's mana pays (Craterhoof with
     *  Priest of Titania, the Druid and a Forest) is on the menu and tagged castable, and the seat's payment makes it.
     *  Epoch 84 (2026-11-06, #380): "X target creatures" with X announced as 0 takes no target; one was set, and the
     *  stack refused the paid play (Rot-Curse Rakshasa's renew).
     *  Epoch 85 (2026-11-06, #392): a splice set the cast cannot pay together is asked again with its cost, then cast
     *  with no splice; a spliced cast that fails leaves the plain cast offered; a failed payment is told to the seat.
     *  Epoch 86 (2026-11-06, #391): a puzzle's solver is shown its own cards' cost, type line and rules text: the setup
     *  cards in <your_deck> (LlmSpikePuzzle.solverPlan), each later one as it is first seen (YOUR CARDS SINCE THE START,
     *  observation-faithful-v43). PUZ results before and after never pool.
     *  Epoch 87 (2026-11-06, #395): the target ask's preview of a modal spell plays the mode the seat chose
     *  (lookahead-preview-v16); every target of a chosen mode was "preview unavailable" ("failed to target").
     *  Epoch 88 (2026-11-06, #398): a puzzle's FACTS say a side has no combat left before the puzzle's last turn
     *  (observation-faithful-v44); recorded attempts passed citing a lethal "next combat" the game never reached.
     *  PUZ results before and after never pool.
     *  Epoch 89 (2026-11-06, #399): the answer tool's yield says the seat's own main phase asks again only once the stack
     *  is empty, and end-of-turn lasts through this turn's end step (answer-tool-v19). The text arm's YIELD_HINT is a
     *  legacy profile's bytes and keeps its words.
     *  Epoch 90 (2026-11-06, #366): a spell cast as another face counts its targets as that face (targetCandidates), as
     *  the engine casts it: a Disturb cast whose back face is an Aura (Lantern Bearer's Lanterns' Lift) was never on
     *  the menu, its "enchant creature" counted against the creature front face in the graveyard.
     *  Epoch 91 (2026-11-07, #368): a keyword granted to a player is said on its line ("| has hexproof"), and the
     *  engine's "Keyword Effects" object is left out of the command zone (observation-faithful-v45).
     *  Epoch 92 (2026-11-07, #408): the state guide says the player line shows the keywords the engine names; an
     *  unnamed one is not shown, the card or effect that gives it is (observation-faithful-v46).
     *  Epoch 93 (2026-11-07, #269): the puzzle prover (search arm) draws how many repeatable modes to choose, then a
     *  multiset, so "choose up to N" is tried with fewer modes (PuzzleArms.repeatModes); the random arm is unchanged.
     *  Epoch 94 (2026-11-07, #415): a pawprint charm's modes stay within its {P} budget: each mode's label shows its
     *  {P}, the question the budget, an answer over it is refused and asked again, and the arms draw within it.
     *  Epoch 95 (2026-11-07, #269): a source whose tap damage would be lethal pays after every other source, the
     *  sacrifice-cost ones included (ComputerUtilMana patch); it shared their list, unordered among non-creatures.
     *  Epoch 96 (2026-11-08, g33 T2): a harness seat may spend Black Lotus on any spell, an engine patch
     *  (ENGINE-PATCHES.md); a preview's copy pays as a harness seat (lookahead-preview-v17).
     *  Epoch 97 (2026-11-08, #432): a harness seat pays by the rules in five more places, the same engine patch
     *  (HARNESS_SEAT_PAYS_BY_RULES, once ..._MAY_TAKE_LETHAL_TAP_DAMAGE; ENGINE-PATCHES.md, audit table); each is a
     *  play that was refused and is now on the menu or in the preview (lookahead-preview-v18).
     *  Epoch 98 (2026-11-14, audit B1/B3/B7/B8/B10): multi-word Glossary terms, search snippets around the match,
     *  over-long notes and plans refused by name, and the true reason for a call written as text
     *  (seat-tools-v12, evidence-tools-v5, rules-tool-v2, answer-tool-v20).
     *  Epoch 99 (2026-11-14, audit B3/B5/B9): a search lists reveals and notes before archived states
     *  (evidence-tools-v6); a tool ask cut off by max_tokens is always retried; a refused key or no credits is not
     *  retried, and a 429 is asked again after its Retry-After within the call's deadline.
     *  Epoch 100 (2026-11-14, audit B4): once the game is over or capped no new model request starts (a further
     *  round, a nudge, a correction, a retry, a rate-limit resend or a truncation retry); the decision takes its fixed
     *  legal option and its row names the stop (`game-capped`, `game-over`) in place of `bridge-down`.
     *  Epoch 101 (2026-11-16, multiplayer): with more than one opponent the attackers are every creature that can
     *  attack any defender and the question names each opponent's life and poison, and the seat names who starts
     *  instead of play or draw. A two-player game asks the same bytes (GoldenChecksTest
     *  twoPlayerStartAndAttackAsksAreUnchanged); there, a creature that may attack only a planeswalker is now offered.
     *  Epoch 102 (2026-11-16, critique batch 1): one rule for an unanswered decision. A model seat out of calls or at
     *  the turn's guard passes (no land drop) and attacks with nothing; a target ask of a play not yet made that gets
     *  no answer cancels the play (it aimed at candidate 1); a Phyrexian payment with no answer takes its first option
     *  (it was the engine's); a decision whose state did not render is not asked; a tripped breaker stops retrying.
     *  Epoch 103 (2026-11-17, Commander plan C2): in a game of more than two players the seat reads every opponent by
     *  name (FACTS per opponent, the plan signature, labels and the proposal arm's player references), the attackers
     *  question gives the outlook against each, the mulligan ask states the multiplayer rules, and the system prompt
     *  says how many opponents; a Commander game's prompt states its rules and each player line its commander tax and
     *  damage (multi-opponent-v1). A two-player Constructed game asks and shows the same bytes.
     *  Epoch 104 (2026-12-05, critique P1, P2; a paid jev: game kept an empty hand): the faithful two-player mulligan ask
     *  states the London mulligan (draw 7, put one more on the bottom each time) and no longer says "you cannot go below
     *  5", a floor the engine does not have.
     *  Epoch 105 (2026-12-12, follow-up of #284): a modal spell whose mode choice fails (no legal mode) is rolled back
     *  like any play that does not happen; it stayed in the Stack zone.
     *  Epoch 106 (2026-12-12, the critique landing: batches 2-8 at one epoch; their branches had claimed 104..110).
     *  The multiplayer mulligan ask states the London mulligan and no floor, as the two-player ask at 104
     *  (multi-opponent-v2; its branch had claimed 105, which main gave to the modal rollback).
     *  Batch 2, what the asks say is true and plain (the mulligan's London wording is main's, epoch 104): no coaching
     *  sentence in the faithful profile (bottom, cleanup, strip, optional costs, reveal, sacrifice); no "LETHAL" label;
     *  PASS says what it does and the system prompt gives the step order; an answer never given takes the do-nothing
     *  option, as the preamble now says; the yield says an attack does not wake it; order, trigger, multi-target,
     *  keyword-cost, card-name, cost and convoke asks say what they are; a deck's strategy sidecar no longer loads by
     *  default (PLAN_SIDECAR=1); a rules puzzle's brief says how it is judged; a faithful hand list is joined with "; ".
     *  Batch 3, less said more than once: the plan is asked for only while the seat has none, the profile only while
     *  empty; the ANSWER line, the yield hint, the mana caveat, NOT VISIBLE's fixed text and the plan paragraph are no
     *  longer in every message; lookup counts come with each lookup's result; no glossary in the faithful profile; a
     *  zone-change, a long type list and the mana pool are asked in the harness's words; a model seat with no
     *  CONTEXT_PROFILE is refused.
     *  Batch 4, the state is smaller and says what it is (observation-faithful-v49): a library search is one line, not
     *  the library in the history and in REVEALS TO YOU at every later decision.
     *  Batch 5, the menus: an attacker is named by its handle and state; target lists put the opponents' objects first;
     *  a multi-target play can be cancelled; a play that failed once stays on the menu, labelled (twice in a window, it
     *  leaves); the seat is told why a forbidden or target-less play vanished; a pile split's single card is asked; X is
     *  searched past 99; convoke symbols are matched to the most picks.
     *  Batch 6, the tools: `answer` reads slips of form as meant; `steps` only under PLAN_EXECUTE; read pages of 4000
     *  characters; a report is free; `simulate` says what its copy leaves out; rules search finds every word, and its
     *  results name the function.
     *  Batch 7: a preview keeps what the seat knows (its library's known top, cards it saw in an opponent's hand)
     *  instead of shuffling it away (lookahead-preview-v19).
     *  Batch 8: a truncated answer is retried with the same reasoning and more room, never with reasoning off;
     *  SMART_REASONING_EFFORT sends and stamps an explicit effort.
     *  The landing's review fixes are in the same epoch: only a reveal of the whole library is a search, it shows only
     *  what was seen, and no library line once none of that is left; a permanent's keywords in the engine's words; the
     *  attackers ask's decision type cannot leak to the next ask; an unless-cost another player paid is asked; the
     *  multiplayer bytes are stamped multi-opponent-v3.
     *  107 (2026-12-17, the seat as a full player, review full-play.md): every cost part with a choice is the seat's
     *  (D1: reveal, behold, collect evidence, gift, forage, counters and the rest were Forge's AI's); both land faces
     *  of a modal card are offered under their own names (D5), and same-named mana sources a player can tell apart
     *  are each offered (R6); a play whose target another player chooses is the seat's routine, that player choosing
     *  (R2); a yield wakes for anything on the stack, an attack on the seat and an opponent's new or turned-up
     *  permanent (R14, answer-tool-v24). The review of that head: cost shapes inside overridden visits are the
     *  seat's (M1), a failed route is not paid instead of Forge AI's (M2), a lost cost pick on an uncommitted play is
     *  not paid and CANCEL is offered at the opponent and counter-kind asks (M5, L8), the other targets of a mixed
     *  chain are kept (M4), a land preview plays its face (M3, lookahead-preview-v20), a play or a yield-less PASS
     *  ends a yield (L4). Item 7: a failed play stays on the menu and CANCEL stays offered; a loop guard of 30 failed
     *  or cancelled plays ends the window.
     *  108 (2026-12-19, defect D2): a call refused for the model's context length is sent once more with
     *  max_tokens cut to the room the window leaves (the prompt is unchanged), and is never resent unchanged; a
     *  decision it still loses is "context-limit" on its row, not "bridge-down".
     *  109 (2026-12-19): the seat may concede (an answer field on the play menu). Also (2026-12-19, full-play #2):
     *  a play the test payment cannot pay but the seat's mana bound allows is on the model seat's menu with
     *  UNTESTED_PAY_NOTE, and its hand tag says so (UNTESTED_PAY_TAG) instead of "(not castable now)"; the
     *  bound is colour-aware (a colour no source can make keeps the play off), and both say to float mana first.
     *  Also (2026-12-19, full-play #1): a play's `pay_with` names the mana sources that pay for it (answer-tool-v26).
     *  Also (2026-12-19, full-play #3): a play's `repeat: N` repeats it without an ask (answer-tool-v27).
     *  Also (2026-12-19, full-play #3): the board says what each own mana source's abilities make (answer-tool-v28).
     *  Also (2026-12-19, full-play #5): best-of-three is opt-in (MATCH=bo3): a sideboard ask before games 2 and 3 and
     *  a short match memory (answer-tool-v31); a single game is unchanged.
     */
    static final String HARNESS_EPOCH = "harness-epoch-109";

    /** Games a runner stopped at its wall-clock cap (LlmSpikeHeadless, LlmSpikePuzzle: one JVM may play many), held
     *  weakly. Marked before the runner sets the game over, so a seat can name the cap on its rows. */
    private static final java.util.Set<Game> CAPPED_GAMES =
            java.util.Collections.synchronizedSet(java.util.Collections.newSetFromMap(new java.util.WeakHashMap<>()));
    static void markCapped(Game g) { if (g != null) CAPPED_GAMES.add(g); }
    static boolean isCapped(Game g) { return g != null && CAPPED_GAMES.contains(g); }
    /** The asking seat's stop check while one of its asks runs (askModel sets it on the game thread): a bridge reads it
     *  before a request of its own making, a rate-limit resend or a truncation retry (audit B4). */
    static final ThreadLocal<java.util.function.BooleanSupplier> ASK_STOP = new ThreadLocal<>();
    static boolean askStopped() {
        java.util.function.BooleanSupplier s = ASK_STOP.get();
        return s != null && s.getAsBoolean();
    }

    /** Called after each decision row is written (by {@link #emitDecisionRow}), with a 0-based index in emission order;
     *  null in every run that does not set it. A replayed puzzle line sets it to follow the recorded rows
     *  (LlmSpikePuzzle, ReplayBridge). */
    interface ForkHook {
        void onDecision(int index, Player pl, String seat, String type, int nOptions,
                int choice, List<String> options);
    }
    static volatile ForkHook FORK_HOOK = null;
    static final java.util.concurrent.atomic.AtomicInteger FORK_DECISION_SEQ =
            new java.util.concurrent.atomic.AtomicInteger(-1);

    // ==================== DECISION FORCER (a test seam: inert unless installed) ====================
    // FORK_FORCER is null unless the keyword sweep (KeywordSurfaceSweepTest.chooseFromMenu) installs one, and
    // forkForce() returns null immediately then. The seed-42 floor/floor canary is the regression gate proving inertness.

    /** Consulted by the LLM seat's chooseSpellAbilityToPlay ("play"): return {@code >= 0} to force that 0-based index
     *  into {@code options} (the trailing PASS slot is a valid index), {@code -1} to force PASS, or {@code null} to
     *  decide normally. */
    interface ForkForcer {
        Integer forceChoice(int index, Player pl, String seat, String type, int nOptions, List<String> options);
    }
    static volatile ForkForcer FORK_FORCER = null;

    /** Consult FORK_FORCER with the decision index {@code emitDecisionRow} is ABOUT to assign
     *  ({@code FORK_DECISION_SEQ.get() + 1}); sound only on one deciding thread (do not install a forcer where two
     *  seats can decide concurrently). Null forcer (every normal run) returns null with zero side effects. */
    static Integer forkForce(Player pl, String seat, String type, int nOptions, List<String> options) {
        ForkForcer f = FORK_FORCER;
        if (f == null) return null;
        return f.forceChoice(FORK_DECISION_SEQ.get() + 1, pl, seat, type, nOptions, options);
    }

    // ==================== end FORK ROLLOUT FORCER block ====================

    /** The seed applySeed() actually used: a replay seat finds the recording for it (ReplayBridge). Set at the single
     *  seeding point both runners share (GUI + headless), and by the puzzle runner. */
    static long SEED_USED = 0L;

    /** A number from the environment: {@code dflt} when unset or blank, else the value, which must read as a whole number
     *  of at least {@code min}; anything else ends the JVM with exit 2 (critique A36: "GAME_CAP_MS=30m" ran a 3-hour cap,
     *  a mistyped GAME_SEED played a random seed, and GAME_CAP_MS=0 waited for ever). */
    static long envLong(String name, long dflt, long min) {
        String v = System.getenv(name);
        if (v == null || v.trim().isEmpty()) return dflt;
        try {
            long n = Long.parseLong(v.trim());
            if (n >= min) return n;
        } catch (NumberFormatException ignore) { Swallow.note("LlmSpikeGui.envLong#1 (expected)", ignore); /* refused below */ }
        System.err.println("[ENV] " + name + "=" + v + " is not a whole number >= " + min + "; refusing to run");
        System.exit(2);
        return dflt;
    }

    /** {@link #envLong} for a count: a whole number of at least 0. */
    static int envInt(String name, int dflt) { return (int) envLong(name, dflt, 0); }

    /** GAME_SEED env: seed Forge's global RNG (shuffles, coin flip) for reproducible games.
     *  Returns the seed used (random if unset) so it can be recorded. */
    static long applySeed() {
        long seed = envLong("GAME_SEED", new java.util.Random().nextLong(), Long.MIN_VALUE);
        MyRandom.setRandom(new java.util.Random(seed));
        SEED_USED = seed;
        System.out.println("[SEED] " + seed);
        return seed;
    }

    // Default strategy framings, shared with the headless runner (env PLAN_A/PLAN_B override both).
    static final String DEFAULT_PLAN_A =
            "Grixis Reanimator combo: mulligan aggressively toward a hand that can DISCARD a huge creature "
            + "(Griselbrand, Atraxa Grand Unifier, Archon of Cruelty) via Faithless Looting / Cabal Therapy / Unmask, "
            + "then REANIMATE it turn 1-2 with Reanimate / Animate Dead / Shallow Grave (use Dark Ritual + Lotus Petal for speed). "
            + "Griselbrand's draw-7 refuels and protects. Strip disruption with Thoughtseize/Cabal Therapy. Win fast before they set up.";
    static final String DEFAULT_PLAN_B =
            "Mardu Energy aggro-disruption: deploy efficient threats (Ajani, Ocelot Pride, Guide of Souls, Amped Raptor, "
            + "Voice of Victory), attack every turn and race their life total. Disrupt the combo with Thoughtseize, Cabal Therapy, "
            + "Orcish Bowmasters, and Swords to Plowshares; Wasteland/Karakas hit their mana. Against Reanimator, prioritize stripping "
            + "or removing their fatty and pressuring life so they can't durdle.";

    // The plans actually injected this run (env override > per-deck <deck>.plan sidecar > default above),
    // stashed by buildPlayers so the game-summary provenance records what the model really saw — not a
    // re-derivation that would miss the sidecar. See loadPlanSidecar / writeGameSummary.
    static volatile String lastPlanA = DEFAULT_PLAN_A;
    /** Set when the game thread died on an exception: the game did not finish, so it has no winner. */
    static volatile String gameError = null;

    /** The winner a game line records: none for a capped game or one whose thread crashed (runs/luna-v8/g2
     *  recorded a StackOverflowError as a draw). */
    static String finalWinner(String winner, boolean capped, String error) {
        return capped || error != null ? "invalid" : winner;
    }

    /** A two-player game line's winner from its outcome: "draw" only when the outcome says draw, A or B by name, and
     *  "invalid" for anything else (no winner and no draw, or a name neither seat has; critique A38). */
    /** The game line's `conceded_a` / `conceded_b`: whether that deck identity's player conceded (design full-play #4). */
    static String concededFields(Game game, String nameA, String nameB) {
        boolean a = false, bb = false;
        try {
            if (game != null)
                for (Player pl : game.getRegisteredPlayers()) {
                    if (!pl.conceded()) continue;
                    String n = pl.getLobbyPlayer() == null ? pl.getName() : pl.getLobbyPlayer().getName();
                    if (nameA.equals(n)) a = true;
                    else if (nameB.equals(n)) bb = true;
                }
        } catch (Exception e) { Swallow.note("LlmSpikeGui.concededFields", e); }
        return ",\"conceded_a\":" + a + ",\"conceded_b\":" + bb;
    }
    static String outcomeWinner(boolean draw, String winnerName, String nameA, String nameB) {
        if (winnerName != null) return nameA.equals(winnerName) ? "A" : nameB.equals(winnerName) ? "B" : "invalid";
        return draw ? "draw" : "invalid";
    }
    static volatile String lastPlanB = DEFAULT_PLAN_B;

    // What ACTUALLY answered, keyed by bridge label ("<deck-identity>/smart" | "<deck-identity>/fast").
    // Stashed by OpenRouterBridge on every successful reply, read by writeGameSummary.
    //
    // The CONFIGURED spec is not an identity. `SMART_MODEL=openrouter:default_model` against a local
    // mlx server names no checkpoint at all: runs/stage1-student-eval and runs/stage2-student-eval
    // were played by different adapters and are byte-identical in provenance, so nothing in either
    // artifact says which model earned which number. Only the serving endpoint knows, and it tells us
    // in the response's own `model` field — so that is what we record, alongside the spec we asked for.
    static final Map<String, String> servedModels = new ConcurrentHashMap<>();

    // Issue #369: per deck identity (the seat's name, as above), the decisions whose model ask failed in transport after
    // every retry (LLMBridge.lastFailureWasTransport: a 402 when the credits ran out, a 401, an outage), and the trips of
    // the circuit breaker. Each took a fixed legal fallback, so the game is not the model's: aggregate.py counts it
    // invalid, panel_score.py and rating.py refuse it, defect_analyzer.py fails on it.
    static final Map<String, Integer> bridgeDown = new ConcurrentHashMap<>();
    static final Map<String, Integer> breakerTrips = new ConcurrentHashMap<>();
    static int bridgeDownDecisions(String seat) { return bridgeDown.getOrDefault(seat, 0); }
    static int circuitBreakerTrips(String seat) { return breakerTrips.getOrDefault(seat, 0); }
    /** Per deck identity, the decisions lost to a context-length refusal (defect D2): the model's limit, not an outage,
     *  so it is not counted as a dead bridge; the game line says how many (`context_limit_decisions_a/_b`), and the
     *  scorers leave the game out and replay it as they do a dead-bridge one, under the reason `context-limit`. */
    static final Map<String, Integer> contextLimits = new ConcurrentHashMap<>();
    /** Per seat: plays the engine allowed that the harness's test payment could not pay, once per candidate per
     *  priority window (the game line's {@code menu_unpayable_a/_b}; full-play #2). */
    static final Map<String, Integer> menuUnpayable = new ConcurrentHashMap<>();
    static int menuUnpayable(String seat) { return menuUnpayable.getOrDefault(seat, 0); }
    /** Per seat: `pay_with` entries carried out (a named mana ability activated before the engine's payment) and
     *  dropped (logged `[ROUTER] pay_with:`), the game line's {@code pay_with_used_a/_b} and
     *  {@code pay_with_dropped_a/_b} (design full-play #1). */
    static final Map<String, Integer> payWithUsed = new ConcurrentHashMap<>(), payWithDropped = new ConcurrentHashMap<>();

    /** PZL axis: which seat is the puzzle SOLVER, or null outside puzzle mode.
     *
     *  Forge decides who receives the "Puzzle Goal" enforcement card by asking each controller
     *  {@code isGuiPlayer()} (Puzzle.java:119) — the only call site of that method in the entire
     *  engine, verified by grep at the pinned commit. Our controllers extend PlayerControllerAi,
     *  whose base returns false, so a headless puzzle would find no solver, leave `human` null and
     *  NPE inside addGoalEnforcement before the first turn. Rather than fork Puzzle.java (which
     *  would make the adjudicator a COPY of the engine's and free to drift from it — the one thing
     *  the PZL axis must not allow), we point that single predicate at the seat LlmSpikePuzzle
     *  designates, and Forge's own goal enforcement runs verbatim.
     *
     *  Null outside puzzle mode, so every non-puzzle run is byte-identical to before. */
    static volatile LobbyPlayer puzzleSolverSeat = null;

    /** PZL axis: the solver's brief ({@link LlmSpikePuzzle#seatBrief}: a Forge puzzle's goal description, a rules
     *  puzzle's turn limit and description), stated in the solver's system prompt in place of "win the game". Null
     *  outside puzzle mode. */
    static volatile String puzzleBrief = null;

    /** PZL axis: the last turn the puzzle's game can be played in ({@link LlmSpikePuzzle#lastTurn}), so the seat's
     *  FACTS never promise a combat after it (#398). -1 outside puzzle mode. */
    static volatile int puzzleLastTurn = -1;

    /** True only for the seat {@link #puzzleSolverSeat} names. Identity comparison, not name
     *  equality: two seats may share a display name. */
    static boolean isPuzzleSolver(LobbyPlayer lp) {
        LobbyPlayer solver = puzzleSolverSeat;
        return solver != null && lp == solver;
    }

    /** Whether a seat's state records the text of its own cards first seen after setup (SeatObservation, YOUR CARDS
     *  SINCE THE START): only a puzzle's solver, whose deck text lists just its setup cards, and not under DECKLIST=0,
     *  the opt-out from own-card text. An empty setup block is no reason to stop (a solver with only a token at setup
     *  still draws cards it must read); a [state] that could not be read is logged and tracks, so its visible cards
     *  are shown once, as new. A game seat's deck text lists every card it can hold; a puzzle opponent's seat is not
     *  the solver. */
    static boolean tracksOwnCards(boolean puzzleSolver) {
        return puzzleSolver && !"0".equals(env("DECKLIST"));
    }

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
    static class PlayerControllerAiLogging extends PlayerControllerAi {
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

    /** LobbyPlayer whose in-game Player uses the AI-logging controller (CONTROLLER_A/B = "ai-log"). */
    static class LobbyPlayerAiLogging extends LobbyPlayerAi {
        LobbyPlayerAiLogging(String name) { super(name, null); }
        @Override
        public Player createIngamePlayer(Game game, int id) {
            Player p = new Player(getName(), game, id);
            p.setFirstController(new PlayerControllerAiLogging(game, p, this, getName()));
            return p;
        }
    }

    /** CONTROLLER_A/B value for a seat a person plays in the GUI, on Forge's own human controller (play-vs-llm.sh).
     *  Only {@link #buildPlayers(boolean)} with a window builds one; {@link #seatFor}, which the puzzle runner calls,
     *  refuses it. */
    static final String HUMAN = "human";
    static final String NO_WINDOW = "a human seat needs the GUI to ask its player: run play-vs-llm.sh (or "
            + "run-llm-spike.sh), not a headless, fork or puzzle run";

    /** Map a CONTROLLER_A/B value to its LobbyPlayer ("human" refused: see {@link #HUMAN}): "ai" = plain Forge AI
     *  (untouched), "ai-log" = the Forge AI that logs every decision as an ai-teacher row, anything else = the LLM
     *  seat / one of its baseline arms (llm|random|floor), which carries the plan + model specs + arm mode.
     *  No AI profile: the compiled AiProps defaults, as every seat was built before the switch. */
    static LobbyPlayer seatFor(String ctl, String name, String plan, String smartModel, String fastModel) {
        return seatFor(ctl, name, plan, smartModel, fastModel, "");
    }

    /** As the five-argument {@code seatFor}, with the Forge AI profile of an "ai" / "ai-log" seat (AI_PROFILE_A /
     *  AI_PROFILE_B). Empty (the default) leaves the seat exactly as it was built before the switch existed:
     *  {@code new LobbyPlayerAi(name, null)}, whose empty profile name makes {@code AiProfileUtil.getAIProp} return the
     *  compiled default of every AiProps key, which is none of Forge's four shipped profiles (issue #381; every
     *  recorded STR-AI score met that opponent). A name is applied the way {@code GamePlayerUtil.createAiPlayer}
     *  applies it ({@code setAiProfile}), after it is checked against the profiles Forge loaded
     *  ({@link #aiProfileRefusal}); a profile on a seat that is no Forge AI is refused. */
    static LobbyPlayer seatFor(String ctl, String name, String plan, String smartModel, String fastModel,
                               String aiProfile) {
        if (HUMAN.equals(ctl)) throw new IllegalStateException(NO_WINDOW);
        boolean forgeAi = isForgeAi(ctl);
        String profile = aiProfile(aiProfile);
        if (!profile.isEmpty()) {
            if (!forgeAi) throw new IllegalStateException("AI_PROFILE names '" + profile + "' for the seat " + name
                    + ", which is controller '" + ctl + "', not a Forge AI (ai, ai-log): drop the profile");
            String refusal = aiProfileRefusal(profile, shippedAiProfiles());
            if (refusal != null) throw new IllegalStateException(refusal);
        }
        if (forgeAi) {
            LobbyPlayerAi seat = "ai".equals(ctl) ? new LobbyPlayerAi(name, null) : new LobbyPlayerAiLogging(name);
            if (!profile.isEmpty()) seat.setAiProfile(profile);
            return seat;
        }
        return new LobbyPlayerLLM(name, plan, smartModel, fastModel, ctl);
    }

    /** The profiles Forge loaded ({@code FModel.initialize} runs {@code AiProfileUtil.loadAllProfiles}); empty when
     *  none were loaded, which {@link #aiProfileRefusal} then reports. */
    static List<String> shippedAiProfiles() {
        try {
            return AiProfileUtil.getAvailableProfiles();
        } catch (RuntimeException e) {
            return new ArrayList<>();
        }
    }

    /** Why {@code profile} cannot seat a Forge AI, or null when it can (or is empty: the compiled defaults). An unknown
     *  name would not fail inside Forge: {@code getAIProp} falls back silently to the compiled defaults, so a typo
     *  would play the default arm under another name. Forge's "Random" entries are refused too: they change the
     *  profile between games, which no condition can name. */
    static String aiProfileRefusal(String profile, List<String> shipped) {
        if (profile == null || profile.trim().isEmpty()) return null;
        if (shipped.contains(profile)) return null;
        return "AI profile '" + profile + "' is not one Forge loaded (" + (shipped.isEmpty() ? "none were loaded"
                : String.join(", ", new java.util.TreeSet<>(shipped))) + "); leave AI_PROFILE_A/B empty for the "
                + "compiled-default opponent";
    }

    /** An AI_PROFILE_A / AI_PROFILE_B value as every site reads it: trimmed, "" when unset. */
    static String aiProfile(String raw) {
        return raw == null ? "" : raw.trim();
    }

    /** The game line's two profile keys, from the same {@link #env} read the seats use (issue #381): a condition, ""
     *  for the compiled AiProps defaults. */
    static String aiProfileStamp() {
        return ",\"ai_profile_a\":\"" + jsonEscape(aiProfile(env("AI_PROFILE_A"))) + "\""
                + ",\"ai_profile_b\":\"" + jsonEscape(aiProfile(env("AI_PROFILE_B"))) + "\"";
    }

    /** Why a model seat ({@code ctl} llm) of identity {@code ident} cannot be built: a tier with no model named
     *  (SMART_MODEL_X / FAST_MODEL_X, else SMART_MODEL / FAST_MODEL). It used to default to the Claude CLI's opus and
     *  haiku, a lane the operator never chose. Null when every tier is named, or the seat asks no model. */
    static String missingModel(String ctl, String ident, Map<String, String> env) {
        if (!"llm".equals(ctl)) return null;
        List<String> missing = new ArrayList<>();
        for (String tier : new String[] {"SMART", "FAST"}) {
            String v = env.get(tier + "_MODEL_" + ident);
            if (v == null) v = env.get(tier + "_MODEL");
            if (v == null || v.trim().isEmpty()) missing.add(tier + "_MODEL_" + ident);
        }
        return missing.isEmpty() ? null : "the model seat " + ident + " names no model (" + String.join(", ", missing)
                + " unset, nor SMART_MODEL / FAST_MODEL): name one; there is no default model";
    }

    /** A game or puzzle where identity {@code ctl}'s model seat runs on the Claude CLI (`claude-cli:`): the development
     *  lane, stamped `dev_lane` and never part of a benchmark score (owner, 2026-10-24). */
    static boolean devLane(String ctl, String smart, String fast) {
        return "llm".equals(ctl) && (ClaudeCliBridge.isSpec(smart) || ClaudeCliBridge.isSpec(fast));
    }

    /** Test hook: the environment {@link #env} and {@link #buildPlayers()} read instead of the process's, for the seat
     *  gates' call sites. */
    static volatile Map<String, String> envOverride;

    /** An environment variable, from {@link #envOverride} when a test set one. */
    static String env(String key) {
        Map<String, String> o = envOverride;
        return o != null ? o.get(key) : System.getenv(key);
    }

    /** Shared seat construction for GUI + headless runners. Env:
     *  DECK_A/B, DECK_A_NAME/B_NAME, PLAN_A/B ("" = plan-free arm),
     *  SMART_MODEL_A/B + FAST_MODEL_A/B (fall back to SMART_MODEL/FAST_MODEL),
     *  CONTROLLER_A/B = llm|random|floor|ai|ai-log|human (GUI only), SWAP_SEATS=1 (paired-design seat flip). */
    static List<RegisteredPlayer> buildPlayers() {
        return buildPlayers(false);
    }

    /** {@code allowHuman}: only the GUI match has a window to ask a person, so only it may seat CONTROLLER_A/B=human. */
    static List<RegisteredPlayer> buildPlayers(boolean allowHuman) {
        Map<String, String> o = envOverride;
        return buildPlayers(o != null ? o : System.getenv(), allowHuman);
    }

    /** The GUI match's rules: canonical Constructed built explicitly (mana burn off, no ante) rather than
     *  HostedMatch.getDefaultRules(), which reads the local desktop prefs, so a GUI match is reproducible and plays
     *  as headless does (LlmSpikeHeadless: {@code new GameRules(GameType.Constructed)}). With a person seated, Forge's
     *  "AI can't play these cards well" list is not shown: no Forge AI plays the model's seat. */
    static GameRules guiRules(int gamesPerMatch, boolean human) {
        GameRules rules = new GameRules(GameType.Constructed);
        rules.setGamesPerMatch(gamesPerMatch);
        if (human) rules.setWarnAboutAICards(false);
        return rules;
    }

    /** The seat a person plays (CONTROLLER_A/B=human), or null in a match of harness seats only. */
    static RegisteredPlayer humanSeat(List<RegisteredPlayer> players) {
        for (RegisteredPlayer rp : players) if (rp.getPlayer() instanceof LobbyPlayerHuman) return rp;
        return null;
    }

    private static List<RegisteredPlayer> buildPlayers(Map<String, String> env, boolean allowHuman) {
        String home = System.getProperty("user.home");
        String pathA = env.getOrDefault("DECK_A", home + "/Downloads/Deck - Grixis Reanimator.txt");
        String pathB = env.getOrDefault("DECK_B", home + "/Downloads/Deck - Mardu Energy.txt");
        String nameA = env.getOrDefault("DECK_A_NAME", "Grixis Reanimator");
        String nameB = env.getOrDefault("DECK_B_NAME", "Mardu Energy");
        // No default model (critique V15: the retired bare names "opus"/"haiku"); a seat with none is "none" on the line.
        String smart = env.getOrDefault("SMART_MODEL", "none");
        String fast  = env.getOrDefault("FAST_MODEL", "none");
        String smartA = env.getOrDefault("SMART_MODEL_A", smart);
        String smartB = env.getOrDefault("SMART_MODEL_B", smart);
        String fastA  = env.getOrDefault("FAST_MODEL_A", fast);
        String fastB  = env.getOrDefault("FAST_MODEL_B", fast);
        // Per-deck strategy resolution: an explicit PLAN_A/B env wins if SET (PLAN_A="" is the
        // deliberate plan-free cited arm); otherwise each deck's own <deck>.plan sidecar drives its
        // seat, so strategy generalizes per deck-identity instead of being hardcoded per seat.
        String planA = env.get("PLAN_A");
        // A deck's strategy sidecar is advice ("point every burn spell at the face"): it loads only when asked for
        // (PLAN_SIDECAR=1), never by default, so the game loop and a person's games play the seat the panel scores
        // (critique E37, P44). An explicit deck with no sidecar gets no plan text, never the default decks' plans.
        boolean sidecar = "1".equals(env.get("PLAN_SIDECAR"));
        if (planA == null) planA = sidecar ? loadPlanSidecar(pathA, env.get("DECK_A") == null ? DEFAULT_PLAN_A : "") : "";
        String planB = env.get("PLAN_B");
        if (planB == null) planB = sidecar ? loadPlanSidecar(pathB, env.get("DECK_B") == null ? DEFAULT_PLAN_B : "") : "";
        lastPlanA = planA; lastPlanB = planB;
        String ctlA = env.getOrDefault("CONTROLLER_A", "llm");
        String ctlB = env.getOrDefault("CONTROLLER_B", "llm");
        // PLAYERS=3/4 seats C and D after A and B; GAME_FORMAT=commander registers every seat as a Commander seat.
        int seats = MultiSeat.players(env);
        boolean commander = MultiSeat.commander(env);
        if (seats > 2 && "1".equals(env.get("SWAP_SEATS")))
            throw new IllegalStateException("SWAP_SEATS swaps two seats: a game of " + seats + " seats is rotated instead");
        if (HUMAN.equals(ctlA) || HUMAN.equals(ctlB)) {
            if (!allowHuman) throw new IllegalStateException(NO_WINDOW);
            if (HUMAN.equals(ctlA) && HUMAN.equals(ctlB))
                throw new IllegalStateException("only one human seat per match: the GUI asks one person");
        }
        String profileA = aiProfile(env.get("AI_PROFILE_A")), profileB = aiProfile(env.get("AI_PROFILE_B"));
        for (String[] s : new String[][] {{ctlA, "A", profileA}, {ctlB, "B", profileB}}) {
            if (HUMAN.equals(s[0]) && !s[2].isEmpty()) throw new IllegalStateException("AI_PROFILE_" + s[1]
                    + " names '" + s[2] + "' for the human seat: a person plays no Forge AI, drop the profile");
            String missing = missingModel(s[0], s[1], env);
            if (missing != null) throw new IllegalStateException(missing);
        }
        // Before any deck is loaded: a retired bare name, or a claude-cli: seat the operator did not choose.
        boolean optedIn = "1".equals(env.get(ClaudeCliBridge.OPT_IN));
        for (String[] s : new String[][] {{ctlA, smartA, "A"}, {ctlA, fastA, "A"}, {ctlB, smartB, "B"}, {ctlB, fastB, "B"}})
            LLMBridgeFactory.requireCliOptIn(s[1], s[0], optedIn, "seat " + s[2]);

        Deck deckA, deckB;
        String baseA = null, baseB = null;   // the plans without their deck blocks (null under DECKLIST=0)
        try { deckA = loadDeck(nameA, pathA); deckB = loadDeck(nameB, pathB); }
        catch (Exception e) {
            // EVAL MODE (EVAL_OUT set): a silent random-deck substitution would poison an entire batch with
            // games that aren't the matchup we claim to be measuring. Fail the run loudly instead.
            String evalOut = env.get("EVAL_OUT");
            if (evalOut != null && !evalOut.isEmpty())
                throw new RuntimeException("[DECK] eval-mode deck load failed (EVAL_OUT set); refusing random-deck fallback: " + e, e);
            System.out.println("[DECK] failed to load decklists (" + e + ") -> random color decks");
            deckA = DeckgenUtil.getRandomColorDeck(true); deckB = DeckgenUtil.getRandomColorDeck(true);
        }

        // Give each seat its own decklist so it knows what its cards do (a real player does). Run
        // condition tied to DECK_A/B (whose DECK_SHA is stamped); DECKLIST=0 restores the pre-decklist
        // prompt bytes for strict comparability with older runs.
        if (!"0".equals(env.getOrDefault("DECKLIST", "1"))) {
            baseA = planA; baseB = planB;
            planA = withDecklist(planA, deckA);
            planB = withDecklist(planB, deckB);
            lastPlanA = planA; lastPlanB = planB;
        }

        LobbyPlayer seatA = HUMAN.equals(ctlA) ? new LobbyPlayerHuman(nameA) : seatFor(ctlA, nameA, planA, smartA, fastA, profileA);
        LobbyPlayer seatB = HUMAN.equals(ctlB) ? new LobbyPlayerHuman(nameB) : seatFor(ctlB, nameB, planB, smartB, fastB, profileB);
        // A match rebuilds a seat's deck blocks from each game's sideboarded deck (PlayerControllerLLM.reframe).
        if (seatA instanceof LobbyPlayerLLM) ((LobbyPlayerLLM) seatA).matchSeat(baseA, "A");
        if (seatB instanceof LobbyPlayerLLM) ((LobbyPlayerLLM) seatB).matchSeat(baseB, "B");
        RegisteredPlayer a = MultiSeat.registered(deckA, commander).setPlayer(seatA);
        RegisteredPlayer b = MultiSeat.registered(deckB, commander).setPlayer(seatB);
        boolean swap = "1".equals(env.get("SWAP_SEATS"));
        List<RegisteredPlayer> players = swap ? Lists.newArrayList(b, a) : Lists.newArrayList(a, b);
        System.out.println("[SEATS] A=" + nameA + "(" + ctlA + "," + seatModel(ctlA, smartA) + ") B=" + nameB + "(" + ctlB
                + "," + seatModel(ctlB, smartB) + ")" + (swap ? " [SWAPPED]" : ""));
        if (seats > 2) players.addAll(MultiSeat.extraSeats(env, commander, Lists.newArrayList(nameA, nameB)));
        return players;
    }

    /** The controllers that seat Forge's own AI. */
    static boolean isForgeAi(String ctl) {
        return "ai".equals(ctl) || "ai-log".equals(ctl);
    }

    /** The model the [SEATS] line names for a seat: none ("-") for a person or Forge's AI, which use no model (the
     *  line once printed the default model beside a human seat). The harness's own zero-model arms (floor, random
     *  and the rest) keep the name: they are built as model seats and are told apart by the controller beside it. */
    static String seatModel(String ctl, String smartModel) {
        return HUMAN.equals(ctl) || isForgeAi(ctl) ? "-" : smartModel;
    }

    /** Cut at the last whitespace boundary at-or-before `max` chars and append "..." — never a raw
     *  mid-word/mid-number cut (C4: a hard substring(0,N) silently dropped load-bearing clauses, e.g.
     *  severing a pump spell's own "+4/+4 if it's your main phase" text mid-digit). A no-op when `s`
     *  already fits. */
    static String truncateWords(String s, int max) {
        if (s == null || s.length() <= max) return s;
        int cut = s.lastIndexOf(' ', max);
        if (cut <= 0) cut = max; // no whitespace to break on -> fall back to a hard cut rather than emit nothing
        return s.substring(0, cut).stripTrailing() + "...";
    }

    /** Collapse whitespace and truncate (word-boundary + ellipsis) for compact logging. */
    static String oneLine(String s) {
        if (s == null) return "";
        s = s.replaceAll("\\s+", " ").trim();
        return truncateWords(s, 90);
    }

    /** {@link #oneLine} without the 90-character cut. The faithful profile uses it wherever the cut
     *  removed what a decision turns on: Sneak Attack's INSPECT text lost "sacrifice the creature at
     *  the beginning of the next end step", and a ten-card reveal kept three names (runs/loop/g04). */
    static String flat(String s) {
        // Oracle text keeps its line breaks as a literal backslash-n; shown raw, the seat read "\n{T}: ...". A break
        // after a line with no closing punctuation (a keyword line) becomes ". ": "First strike When ... enters" ran
        // two abilities together (critique P14).
        return s == null ? "" : s.replaceAll("([^.!?:;,)\\]\\s])\\s*\\\\n", "$1. ").replace("\\n", " ").replaceAll("\\s+", " ").trim();
    }

    /** The additive prompt-cache fields of a jsonl row; empty when the provider reported neither. */
    static String cacheFields(int cachedTokens, int cacheWriteTokens) {
        return (cachedTokens >= 0 ? ",\"cached_tokens\":" + cachedTokens : "")
                + (cacheWriteTokens >= 0 ? ",\"cache_write_tokens\":" + cacheWriteTokens : "");
    }
    /** Single JSONL decision-row writer, shared by the LLM seat's {@code evalDec} and the ai-teacher
     *  seat's {@code emit} so both emit byte-format-identical rows (same keys, same order). The LLM seat
     *  passes its captured per-decision model provenance (prompt/raw_reply/retry_ms/attempts/…); the
     *  ai-teacher seat, which never consults a model, passes prompt = the snapshot the LLM seat would
     *  have sent, raw_reply = null, and the model-only fields as null/-1/0. */
    /** The ai-teacher seat's form: no picks and no model provenance. */
    static void emitDecisionRow(Player pl, String seat, String type, int nOptions, int choice, String tier,
            long ms, String fallback, List<String> options, String prompt, String rawReply,
            long retryMs, int attempts, String finishReason, String firstFailedReply,
            int promptTokens, int completionTokens) {
        emitDecisionRow(pl, seat, type, nOptions, choice, tier, ms, fallback, options, prompt, rawReply,
                retryMs, attempts, finishReason, firstFailedReply, promptTokens, completionTokens, null, null, 0, -1, -1);
    }
    /** The proposal fields of the next decision row (PROPOSE_ACTIONS), set by the play decision on its own thread. */
    static final ThreadLocal<String> PROPOSAL_ROW = new ThreadLocal<>();
    /** The `declared` field of the next attackers or blockers row: what the combat holds for this seat once it decided. */
    static final ThreadLocal<String> DECLARED_ROW = new ThreadLocal<>();
    /** The `lost_reason` field of the next row whose tool answer was lost (AnswerTool.Ask#lostReason). */
    static final ThreadLocal<String> LOST_ROW = new ThreadLocal<>();
    /** The `conceded` field of the play row whose answer conceded the game (design full-play #4). */
    static final ThreadLocal<String> CONCEDED_ROW = new ThreadLocal<>();
    /** The `repeat` field ("i/N") of a decision row a repeat answered without an ask (design full-play #3). */
    static final ThreadLocal<String> REPEAT_ROW = new ThreadLocal<>();

    /** `,"declared":[...]`: the attackers {@code me} declared ("name#id"), or the blocks its creatures make
     *  ("blocker#id->attacker#id"), read from the game's combat. Engine ids are for the record only, never a prompt. */
    static String declaredField(Player me, boolean blocks) {
        List<String> out = new ArrayList<>();
        try {
            Combat combat = me.getGame().getCombat();
            if (combat != null) {
                for (Card a : combat.getAttackers()) {
                    if (!blocks) { if (a.getController() == me) out.add(a.getName() + "#" + a.getId()); continue; }
                    for (Card b : combat.getBlockers(a))
                        if (b.getController() == me) out.add(b.getName() + "#" + b.getId() + "->" + a.getName() + "#" + a.getId());
                }
            }
        } catch (RuntimeException e) {
            return ",\"declared_error\":\"" + jsonEscape(e.getClass().getSimpleName()) + "\"";
        }
        StringBuilder sb = new StringBuilder(",\"declared\":[");
        for (int i = 0; i < out.size(); i++) sb.append(i > 0 ? "," : "").append('"').append(jsonEscape(out.get(i))).append('"');
        return sb.append(']').toString();
    }

    /** `picks`: additive, present only on multi-pick rows (0-based indices into `options`).
     *  `cachedTokens` / `cacheWriteTokens`: additive, written only when the provider reported them.
     *  `answerVia`: additive, present only when the ask offered the answer tool (AnswerTool): "tool",
     *  "text", "reask" or "lost"; `answer_invalid` counts the invalid calls corrected on the way. */
    static void emitDecisionRow(Player pl, String seat, String type, int nOptions, int choice, String tier,
            long ms, String fallback, List<String> options, String prompt, String rawReply,
            long retryMs, int attempts, String finishReason, String firstFailedReply,
            int promptTokens, int completionTokens, List<Integer> picks,
            String answerVia, int answerInvalid, int cachedTokens, int cacheWriteTokens) {
        try {
            if (!EvalLog.on()) return;
            PhaseHandler ph = pl.getGame().getPhaseHandler();
            StringBuilder sb = new StringBuilder(256);
            sb.append("{\"t\":\"decision\",\"seat\":\"").append(jsonEscape(seat))
                    .append("\",\"turn\":").append(ph.getTurn()).append(",\"phase\":\"").append(jsonEscape(String.valueOf(ph.getPhase())))
                    .append("\",\"type\":\"").append(jsonEscape(String.valueOf(type))).append("\",\"n_options\":").append(nOptions)
                    .append(",\"choice\":").append(choice)
                    .append(",\"tier\":\"").append(jsonEscape(String.valueOf(tier))).append("\",\"latency_ms\":").append(ms)
                    .append(",\"fallback\":")
                    .append(fallback == null ? "null" : "\"" + jsonEscape(fallback) + "\"")
                    .append(",\"options\":[");
            if (options != null) {
                for (int i = 0; i < options.size(); i++) {
                    if (i > 0) sb.append(',');
                    sb.append('"').append(jsonEscape(options.get(i))).append('"');
                }
            }
            sb.append("],\"prompt\":")
                    .append(prompt == null ? "null" : "\"" + jsonEscape(prompt) + "\"")
                    .append(",\"raw_reply\":")
                    .append(rawReply == null ? "null" : "\"" + jsonEscape(rawReply) + "\"")
                    .append(",\"retry_ms\":").append(retryMs)
                    .append(",\"attempts\":").append(attempts)
                    .append(",\"finish_reason\":")
                    .append(finishReason == null ? "null" : "\"" + jsonEscape(finishReason) + "\"")
                    .append(",\"first_failed_reply\":")
                    .append(firstFailedReply == null ? "null" : "\"" + jsonEscape(firstFailedReply) + "\"")
                    .append(",\"prompt_tokens\":").append(promptTokens < 0 ? "null" : promptTokens)
                    .append(",\"completion_tokens\":").append(completionTokens < 0 ? "null" : completionTokens)
                    // Kept for readers of older rows (JSONL is additive-only); the shadow labeller that filled it is gone.
                    .append(",\"shadow_choice\":null");
            if (picks != null) sb.append(",\"picks\":").append(picks.toString().replace(" ", ""));
            if (answerVia != null) sb.append(",\"answer_via\":\"").append(jsonEscape(answerVia)).append("\",\"answer_invalid\":").append(answerInvalid);
            // PROPOSE_ACTIONS: the play's proposals, set by the play decision just before its row (additive fields).
            String proposals = PROPOSAL_ROW.get();
            if (proposals != null) sb.append(proposals);
            String declared = DECLARED_ROW.get();
            if (declared != null) sb.append(declared);
            String lost = LOST_ROW.get();
            if (lost != null) sb.append(lost);
            String conceded = CONCEDED_ROW.get();
            if (conceded != null) sb.append(conceded);
            String repeat = REPEAT_ROW.get();
            if (repeat != null) sb.append(repeat);
            sb.append(cacheFields(cachedTokens, cacheWriteTokens));
            // A game of a best-of-three match: which game (additive; absent for a single game).
            if (MatchMemory.gameNo > 0) sb.append(",\"game_no\":").append(MatchMemory.gameNo);
            sb.append('}');
            // The write, the index increment, and the hook dispatch must be one atomic unit
            // with respect to concurrently-deciding seats: fork addressing depends on
            // index == emission order == file line order. EvalLog.write is static synchronized,
            // so synchronizing on EvalLog.class here extends that same monitor (re-entrant)
            // around the increment -- two threads can no longer interleave between a write and
            // its incrementAndGet, which would silently address the wrong decision row.
            // Unconditional increment: FORK_DECISION_SEQ must track every decision row (this is
            // the ONLY place it's incremented) even with no hook installed -- check mode reads
            // it afterward to report the real decision count. Inert overhead on non-fork runs.
            synchronized (EvalLog.class) {
                EvalLog.write(sb.toString());
                int idx = FORK_DECISION_SEQ.incrementAndGet();
                ForkHook hook = FORK_HOOK; // read once: volatile, and null in every non-fork run
                if (hook != null) {
                    try { hook.onDecision(idx, pl, seat, type, nOptions, choice, options); } catch (Throwable ignore) { Swallow.note("LlmSpikeGui.emitDecisionRow#2", ignore); }
                }
            }
        } catch (Exception e) {
            EvalLog.rowLost("decision row " + type, e);
        } finally {
            // This row's fields, written or lost, never reach the next row on this thread (critique A39).
            PROPOSAL_ROW.remove(); DECLARED_ROW.remove(); LOST_ROW.remove(); CONCEDED_ROW.remove(); REPEAT_ROW.remove();
        }
    }

    /** JSON string escape (minimal, no Unicode escapes above U+001F). */
    static String jsonEscape(String s) {
        StringBuilder b = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"':  b.append("\\\""); break;
                case '\\': b.append("\\\\"); break;
                case '\n': b.append("\\n"); break;
                case '\r': b.append("\\r"); break;
                case '\t': b.append("\\t"); break;
                default: if (c < 0x20) b.append(String.format("\\u%04x", (int) c)); else b.append(c);
            }
        }
        return b.toString();
    }

    /** Extract the string value after `key` in a JSON-like line, honoring simple backslash escapes.
     *  Not a full parser — sufficient for the single-string fields we care about. When the key ends
     *  with the value's opening quote (e.g. {@code "content":"}), whitespace between the colon and
     *  the quote is tolerated: OpenRouter emits compact JSON but OpenAI-compatible local servers
     *  (mlx_lm.server / Python json.dumps) emit {@code "content": "..."} with a space, which the old
     *  exact-substring match silently missed — every local-server reply then read as content=null →
     *  non-answer → bridge-down (found 2026-07-22: the stage-1 student eval played 30 games with the
     *  model never consulted once). A non-string value after the key (e.g. {@code "content": null})
     *  returns null, which is the honest bridge-down path. */
    static String extractJsonString(String line, String key) {
        boolean quoted = key.endsWith(":\"");
        String bare = quoted ? key.substring(0, key.length() - 1) : key;
        int k = line.indexOf(bare);
        if (k < 0) return null;
        int i = k + bare.length();
        if (quoted) {
            while (i < line.length() && Character.isWhitespace(line.charAt(i))) i++;
            if (i >= line.length() || line.charAt(i) != '"') return null;
            i++;
        }
        StringBuilder b = new StringBuilder();
        while (i < line.length()) {
            char c = line.charAt(i++);
            if (c == '\\' && i < line.length()) {
                char n = line.charAt(i++);
                switch (n) {
                    case 'n': b.append('\n'); break;
                    case 'r': b.append('\r'); break;
                    case 't': b.append('\t'); break;
                    case '"': b.append('"'); break;
                    case '\\': b.append('\\'); break;
                    case '/': b.append('/'); break;
                    case 'u': if (i + 4 <= line.length()) { b.append((char) Integer.parseInt(line.substring(i, i + 4), 16)); i += 4; } break;
                    default: b.append(n);
                }
            } else if (c == '"') break;
            else b.append(c);
        }
        return b.toString();
    }

    /** Minimal integer extractor for a JSON number field (e.g. {@code "prompt_tokens":123}) — the
     *  numeric analogue of {@link #extractJsonString}, matching this file's dependency-free parse
     *  style. Returns -1 when the key is absent or the value isn't an integer. Used for the response
     *  usage token counts. */
    static int extractJsonInt(String line, String key) {
        if (line == null) return -1;
        int k = line.indexOf(key);
        if (k < 0) return -1;
        int i = k + key.length();
        while (i < line.length() && Character.isWhitespace(line.charAt(i))) i++;
        int start = i;
        if (i < line.length() && line.charAt(i) == '-') i++;
        while (i < line.length() && Character.isDigit(line.charAt(i))) i++;
        if (i == start || (i == start + 1 && line.charAt(start) == '-')) return -1;
        try { return Integer.parseInt(line.substring(start, i)); } catch (Exception e) { Swallow.note("LlmSpikeGui.extractJsonInt#r1", e); return -1; }
    }

    /** True if the backend returned a null/empty string or a known non-answer (rate-limit message,
     *  auth error, etc.). These must NOT be parsed as model decisions; returning null routes them
     *  through the honest bridge-down fallback path instead of logging a fake smart/fast decision.
     *  Keep the pattern list minimal and literal to avoid false positives. Package-private (not
     *  private) so LlmSpikeTest can exercise it directly -- see OpenRouterBridge.ask() for why this
     *  must run AFTER the finish_reason=="length" truncation-retry check, not before. */
    static boolean isNonAnswer(String r) {
        if (r == null || r.isEmpty()) return true;
        String u = r.toUpperCase(Locale.ROOT);
        if (u.contains("YOU'VE HIT YOUR SESSION LIMIT")) return true;
        if (u.contains("RATE LIMIT") || u.contains("RATE-LIMIT")) return true;
        if (u.contains("UNABLE TO LOCATE A JAVA RUNTIME")) return true; // env/launch failure, not a Magic decision
        return false;
    }

    /** Heuristic: does this reply already contain one of the decision-tag keywords the controller's
     *  parsers look for (CHOICE/PICKS/BLOCKS/KEEP/MULLIGAN/ANSWER)? Used only to decide whether a
     *  finish_reason=="length" truncation is worth an expensive retry — if the tag already made it
     *  out before the model ran out of budget, the truncation was harmless and not worth re-asking.
     *  The four numeric tags (CHOICE/PICKS/BLOCKS/ANSWER) require an actual digit somewhere after the
     *  keyword, not just the bare word: PARSE RE-ASK INVESTIGATION (runs/improve/iter-2, game-112
     *  decision idx 124) found a real fast-tier reply truncated to "...CHOICE: " with NO digit yet
     *  written. The old bare-substring check still matched "CHOICE" and reported "already answered",
     *  which skipped the doubled-budget truncation retry for exactly the reply that most needed it and
     *  pushed the cost onto a full controller-level re-ask instead. KEEP/MULLIGAN carry no numeric
     *  value (the word itself is the whole answer) so they keep the plain substring check. */
    static boolean looksLikeDecisionTag(String content) {
        if (content == null) return false;
        // The mulligan answer is the upper-case word. Any "keep" in prose ("keep mana open") made a
        // reply cut off mid-thought look answered, so its truncation retry never ran.
        if (Pattern.compile("\\b(KEEP|MULLIGAN)\\b").matcher(content).find()) return true;
        String u = content.toUpperCase(Locale.ROOT);
        for (String tag : new String[]{"CHOICE", "PICKS:", "BLOCKS:", "ANSWER:"}) {
            int i = u.indexOf(tag);
            if (i >= 0 && Pattern.compile("\\d").matcher(u.substring(i)).find()) return true;
        }
        return false;
    }

    /** Cheap degenerate-generation guard (F2 residual; evidence: tournament QF-1 decision_line 87, a
     *  fast-tier gemini reply that degenerated into 157 consecutive repetitions of "CHOICE: 1", 2390
     *  chars). The reply still parsed correctly (parseTagNumber takes the LAST occurrence) so this is
     *  purely a cost/latency guard, not a correctness fix. Collapses any run of MORE THAN 10
     *  consecutive identical lines that are each <=20 chars down to a single occurrence, so a stuck
     *  model can't burn its whole token budget (and bloat the jsonl raw_reply field) repeating one
     *  line. Logs [DEGENERATE-REPLY] once per call (a summary, not once per removed line) so a run
     *  full of degenerate replies doesn't itself spam the console.
     *  No stop-sequence was added to the OpenRouter request body to complement this: the
     *  repeated text is whatever tag the model just emitted (CHOICE/PICKS/BLOCKS/...), which differs
     *  per call site, so there is no single literal stop string that reliably catches "the model is
     *  about to repeat itself" without also risking clipping a legitimate first occurrence of that
     *  same tag (exactly the "\nCHOICE:" trap called out for this task) -- this collapse is the safer,
     *  request-shape-independent fix. */
    static String collapseDegenerateRepetition(String reply) {
        if (reply == null || reply.indexOf('\n') < 0) return reply;
        String[] lines = reply.split("\n", -1);
        StringBuilder out = new StringBuilder(reply.length());
        int collapsedRuns = 0, collapsedLines = 0;
        int i = 0;
        while (i < lines.length) {
            String line = lines[i];
            int runEnd = i + 1;
            if (line.length() <= 20) {
                while (runEnd < lines.length && lines[runEnd].equals(line)) runEnd++;
            }
            int runLen = runEnd - i;
            if (out.length() > 0) out.append('\n');
            out.append(line);
            if (runLen > 10) { // "repeated more than 10 times" -- run length (occurrence count) > 10
                collapsedRuns++;
                collapsedLines += runLen - 1;
            }
            i = runEnd;
        }
        if (collapsedRuns == 0) return reply;
        System.out.println("[DEGENERATE-REPLY] collapsed " + collapsedLines + " repeated line(s) across "
                + collapsedRuns + " run(s), " + reply.length() + " -> " + out.length() + " chars");
        return out.toString();
    }

    /** Parse a plain "N Cardname" decklist by {@link #deckEntries}; a card the engine does not know is refused. */
    static Deck loadDeck(String name, String path) throws Exception {
        // A Forge .dck (a Commander precon: [metadata], [Commander], [Main]) is read by Forge's own reader.
        if (path.toLowerCase(java.util.Locale.ROOT).endsWith(".dck")) {
            Deck dck = forge.deck.io.DeckSerializer.fromFile(new java.io.File(path));
            if (dck == null) throw new java.io.IOException("not a Forge deck file: " + path);
            System.out.println("[DECK] loaded '" + name + "': " + dck.getMain().countAll() + " main, "
                    + (dck.has(DeckSection.Commander) ? dck.get(DeckSection.Commander).countAll() : 0) + " commander  (" + path + ")");
            return dck;
        }
        Deck deck = new Deck(name);
        int mainCt = 0, sideCt = 0;
        List<String[]> entries;
        try { entries = deckEntries(Files.readAllLines(Paths.get(path), StandardCharsets.UTF_8)); }
        catch (IllegalArgumentException e) { throw new java.io.IOException(path + ": " + e.getMessage()); }
        for (String[] en : entries) {
            DeckSection section = "side".equals(en[0]) ? DeckSection.Sideboard : DeckSection.Main;
            int qty = Integer.parseInt(en[1]);
            var pool = deck.getOrCreate(section);
            int before = pool.countAll();
            pool.add(en[2], qty);
            // CardPool.add puts an "unsupported card" placeholder in for a name no card database holds (critique A41);
            // earlier lines were checked, so a placeholder in the pool is this line's.
            boolean unknown = pool.countAll() - before != qty;
            for (java.util.Map.Entry<forge.item.PaperCard, Integer> e : pool)
                unknown |= e.getKey().getRules() != null && e.getKey().getRules().isUnsupported();
            if (unknown)
                throw new java.io.IOException(path + ": the engine has no card named \"" + en[2] + "\"");
            if (section == DeckSection.Main) mainCt += qty; else sideCt += qty;
        }
        System.out.println("[DECK] loaded '" + name + "': " + mainCt + " main, " + sideCt + " sideboard  (" + path + ")");
        return deck;
    }

    private static final Pattern DECK_ENTRY = Pattern.compile("^(\\d+)\\s+(.*\\S)$");

    /** The deck-file grammar, one {"main"|"side", count, name} per card line as written; deck_legality.parse_deck reads
     *  the same and eval/tests/deck_grammar_cases.json pins both (critique A41: a comment or a blank line anywhere sent
     *  the rest of the list to the sideboard, and "4x Bolt" was dropped). "N Name" lines; a line starting "#" is a
     *  comment; a "Sideboard" line, or the first blank line after a card, starts the sideboard; any other line throws. */
    static List<String[]> deckEntries(List<String> lines) {
        List<String[]> out = new ArrayList<>();
        boolean inSide = false, marked = false, anyMain = false;
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i).trim();
            if (line.startsWith("#")) continue;
            if (line.replaceAll(":+$", "").equalsIgnoreCase("sideboard")) {
                if (marked) throw new IllegalArgumentException("line " + (i + 1) + ": a second Sideboard line");
                inSide = marked = true;
                continue;
            }
            if (line.isEmpty()) { inSide = inSide || anyMain; continue; }
            Matcher m = DECK_ENTRY.matcher(line);
            if (!m.find()) throw new IllegalArgumentException("line " + (i + 1) + ": \"" + line + "\" is not \"<count> <card name>\"");
            out.add(new String[] {inSide ? "side" : "main", m.group(1), m.group(2)});
            anyMain |= !inSide;
        }
        return out;
    }

    /** Per-deck strategy sidecar: for deck file foo.txt, read foo.plan (or foo.txt.plan) if present.
     *  Lets each deck-identity carry its own game plan WITHOUT putting prose in the decklist, whose grammar
     *  refuses any line that is not a card, a comment or a section marker (deckEntries). Env PLAN_A/B still overrides, and
     *  PLAN_A="" still yields the plan-free cited arm — this only governs the unset case. */
    static String loadPlanSidecar(String deckPath, String fallback) {
        if (deckPath == null) return fallback;
        for (String cand : new String[]{ deckPath.replaceFirst("\\.txt$", "") + ".plan", deckPath + ".plan" }) {
            try {
                var pp = Paths.get(cand);
                if (Files.exists(pp)) {
                    String s = new String(Files.readAllBytes(pp), StandardCharsets.UTF_8).trim();
                    if (!s.isEmpty()) { System.out.println("[PLAN] sidecar -> " + cand); return s; }
                }
            } catch (Exception e) { System.out.println("[PLAN] sidecar read failed (" + cand + "): " + e); }
        }
        if (fallback.isEmpty()) System.out.println("[PLAN] no sidecar for " + deckPath + ": no plan text (the decklist still follows)");
        return fallback;
    }

    /** Per-card rules text for a seat's deck, "  Name {cost} — oracle text", one per distinct card,
     *  from Forge's OWN card database (no external file, no network). Lets the model read what its
     *  cards do instead of recalling them. Empty on any failure. */
    static String cardText(Deck d) { return cardText(d, false); }

    /** {@link #cardText(Deck)}, with each card's type line after its cost when {@code typeLine} ("  Lava Spike {R} |
     *  Sorcery - Arcane — ..."): a puzzle's solver reads Arcane, Equipment or Aura nowhere else (#391). That form also
     *  drops a land's "no cost" and the card script's literal line breaks ("\n"), which the deck form still prints. */
    static String cardText(Deck d, boolean typeLine) {
        if (d == null) return "";
        try {
            java.util.TreeMap<String, String> lines = new java.util.TreeMap<>();
            // A Commander deck's commander first, marked (it is in no main deck: critique U10); none in other decks.
            java.util.List<String> commanders = new java.util.ArrayList<>();
            java.util.List<java.util.Map.Entry<forge.item.PaperCard, Integer>> cards = new java.util.ArrayList<>();
            if (d.has(DeckSection.Commander)) for (java.util.Map.Entry<forge.item.PaperCard, Integer> e : d.get(DeckSection.Commander)) {
                cards.add(e);
                commanders.add(e.getKey().getName());
            }
            for (java.util.Map.Entry<forge.item.PaperCard, Integer> e : d.getMain()) cards.add(e);
            for (java.util.Map.Entry<forge.item.PaperCard, Integer> e : cards) {
                forge.item.PaperCard pc = e.getKey();
                String n = pc.getName();
                if (n == null || n.isEmpty() || lines.containsKey(n)) continue;
                StringBuilder b = new StringBuilder("  ").append(n).append(commanders.contains(n) ? " (your commander)" : "");
                try {
                    forge.card.CardRules r = pc.getRules();
                    if (r != null) {
                        String mc = r.getManaCost() == null ? "" : r.getManaCost().toString();
                        if (!mc.isEmpty() && !(typeLine && r.getManaCost().isNoCost())) b.append(' ').append(mc);
                        if (typeLine && r.getType() != null) b.append(" | ").append(r.getType());
                        String t = r.getOracleText();
                        if (t != null && !t.isEmpty()) {
                            // Whole: a 400-character cut ended 7 cards of the deck pool mid-sentence
                            // (Animate Dead, Tamiyo, Ajani, Minsc & Boo, ...).
                            if (typeLine) t = t.replace("\\n", " ");   // the card script's line breaks, as cardTextLine
                            t = t.replaceAll("\\s+", " ").trim();
                            b.append(" — ").append(t);
                        }
                    }
                } catch (Exception ignore) { Swallow.note("LlmSpikeGui.cardText#1", ignore); }
                lines.put(n, b.toString());
            }
            if (lines.isEmpty()) return "";
            StringBuilder b = new StringBuilder();
            for (String c : commanders) if (lines.containsKey(c)) b.append(lines.remove(c)).append('\n');
            for (String l : lines.values()) b.append(l).append('\n');
            return b.toString();
        } catch (Exception e) { Swallow.note("LlmSpikeGui.cardText#r1", e); return ""; }
    }
    /** A seat's plan with its deck blocks: YOUR DECKLIST (decklist) and YOUR CARDS (cardText), each when not empty. */
    static String withDecklist(String plan, Deck d) {
        String list = decklist(d);
        if (!list.isEmpty()) plan = (plan == null || plan.isEmpty() ? "" : plan + "\n")
                + "YOUR DECKLIST (you know your own deck's contents; only the draw order is hidden): " + list;
        // Card rules text, from Forge's own card DB, so the model reads what its cards do rather
        // than recalling them. Same DECKLIST gate (this IS the decklist's expansion).
        String text = cardText(d);
        if (!text.isEmpty()) plan += "\nYOUR CARDS (what each card in your deck does):\n" + text;
        return plan;
    }

    static String decklist(Deck d) {
        if (d == null) return "";
        try {
            java.util.TreeMap<String, Integer> counts = new java.util.TreeMap<>();
            for (java.util.Map.Entry<forge.item.PaperCard, Integer> e : d.getMain()) {
                counts.merge(e.getKey().getName(), e.getValue(), Integer::sum);
            }
            StringBuilder b = new StringBuilder();
            // A Commander deck names its commander first (it is in no main deck: critique U10); no other deck changes.
            if (d.has(DeckSection.Commander)) {
                StringBuilder c = new StringBuilder();
                for (java.util.Map.Entry<forge.item.PaperCard, Integer> e : d.get(DeckSection.Commander))
                    c.append(c.length() == 0 ? "" : ", ").append(e.getKey().getName());
                if (c.length() > 0) b.append("commander: ").append(c).append("; main deck: ");
            }
            int head = b.length();
            for (java.util.Map.Entry<String, Integer> e : counts.entrySet()) {
                if (b.length() > head) b.append(", ");
                b.append(e.getValue()).append("x ").append(e.getKey());
            }
            return b.toString();
        } catch (Exception e) { Swallow.note("LlmSpikeGui.decklist#r1", e); return ""; }
    }

    /** The endpoint's OWN name for the model that produced a chat-completion response, or null when
     *  it named none. This is the provenance that the configured spec cannot supply: an alias like
     *  "default_model" is resolved server-side, so only the response says which checkpoint answered.
     *
     *  Only the HEAD of the body is searched — everything before "choices" — so a model id quoted
     *  inside the completion text can never win the substring match and mislabel the whole run. A
     *  server that omits the field yields null, and the game line records "unknown": the honest
     *  reading, not a confident wrong answer. Package-private for LlmSpikeTest. */
    /** The provider OpenRouter routed a response to (its top-level `provider`), or null. Head only, as for the model. */
    static String extractServedProvider(String responseBody) {
        if (responseBody == null) return null;
        int choicesAt = responseBody.indexOf("\"choices\"");
        String head = choicesAt >= 0 ? responseBody.substring(0, choicesAt) : responseBody;
        String p = extractJsonString(head, "\"provider\":\"");
        return (p == null || p.isEmpty()) ? null : p;
    }

    static String extractServedModel(String responseBody) {
        if (responseBody == null) return null;
        int choicesAt = responseBody.indexOf("\"choices\"");
        String head = choicesAt >= 0 ? responseBody.substring(0, choicesAt) : responseBody;
        String served = extractJsonString(head, "\"model\":\"");
        return (served == null || served.isEmpty()) ? null : served;
    }

    /** The smart tier's reasoning effort a seat's requests carry: the value, "provider-default" when none is sent, or
     *  "n/a" for a seat with no openrouter: model (critique V1). */
    static String resolvedReasoningEffort(String spec) {
        if (spec == null || !spec.startsWith("openrouter:")) return "n/a";
        try {
            String e = ModelCfg.forModel(spec.substring("openrouter:".length())).reasoningEffort;
            return e == null ? "provider-default" : e;
        } catch (Exception e) { Swallow.note("LlmSpikeGui.resolvedReasoningEffort#r1", e); return "unknown"; }
    }

    /** Resolved sampling temperature for a model SPEC, for the game line. "n/a" for the Claude CLI
     *  backend (no temperature knob there); "default" when the spec's ModelCfg row leaves it unset and
     *  the request body omits the field entirely — which is a real, distinct configuration, not zero. */
    static String resolvedTemperature(String spec) {
        if (spec == null || !spec.startsWith("openrouter:")) return "n/a";
        try {
            Double t = ModelCfg.forModel(spec.substring("openrouter:".length())).temperature;
            return t == null ? "default" : String.valueOf(t);
        } catch (Exception e) { Swallow.note("LlmSpikeGui.resolvedTemperature#r1", e); return "unknown"; }
    }

    /** The engine commit for the game line: ENGINE_SHA as run_batch.py sets it, else the commit of the checkout the
     *  JVM runs in (its working directory, $FORGE_HOME), else "unknown" (critique E10: a direct launch wrote
     *  "unknown" for what it could have read). */
    static String engineSha(Map<String, String> env, java.io.File checkout) {
        String set = env.get("ENGINE_SHA");
        if (set != null && !set.isEmpty()) return set;
        try {
            // A game runs from the checkout's forge-gui-desktop: the commit is the checkout's, above it (census: 18 of 20
            // acceptance games said "unknown").
            java.io.File dir = checkout.getAbsoluteFile();
            while (dir != null && !new java.io.File(dir, ".git").isDirectory()) dir = dir.getParentFile();
            if (dir == null) return "unknown";
            java.io.File git = new java.io.File(dir, ".git");
            String head = new String(Files.readAllBytes(new java.io.File(git, "HEAD").toPath()), StandardCharsets.UTF_8).trim();
            if (!head.startsWith("ref: ")) return head.matches("[0-9a-f]{40}") ? head : "unknown";
            String ref = head.substring(5).trim();
            java.io.File loose = new java.io.File(git, ref);
            if (loose.isFile()) return new String(Files.readAllBytes(loose.toPath()), StandardCharsets.UTF_8).trim();
            for (String line : Files.readAllLines(new java.io.File(git, "packed-refs").toPath(), StandardCharsets.UTF_8))
                if (line.endsWith(" " + ref)) return line.substring(0, line.indexOf(' '));
        } catch (Exception ignore) { Swallow.note("LlmSpikeGui.engineSha#1", ignore); }
        return "unknown";
    }

    /** The deck hash for the game line: DECK_SHA as run_batch.py sets it (a cross panel's pair hash), else sha256[:12]
     *  of DECK_A's file, as run_batch.py's _deck_sha makes it, else "unknown" (critique E10). */
    static String deckSha(Map<String, String> env) {
        String set = env.get("DECK_SHA");
        if (set != null && !set.isEmpty()) return set;
        String path = env.get("DECK_A");
        if (path == null || path.isEmpty()) return "unknown";
        try {
            byte[] d = java.security.MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(Paths.get(path)));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 6; i++) sb.append(String.format("%02x", d[i]));
            return sb.toString();
        } catch (Exception e) { Swallow.note("LlmSpikeGui.deckSha#r1", e); return "unknown"; }
    }

    /** sha256[:12] of the OPENROUTER_MODEL_CFG override JSON, or "builtin" when it is unset.
     *  The per-model max_tokens / timeout / reasoning-effort / temperature table is load-bearing for
     *  what the model was able to produce, and it lives entirely in an env var — without this hash two
     *  runs on materially different sampling configs are indistinguishable in the artifact. */
    static String modelCfgSha() {
        try {
            byte[] d = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(ModelCfg.canonical().getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 6; i++) sb.append(String.format("%02x", d[i]));
            return sb.toString();
        } catch (Exception e) { Swallow.note("LlmSpikeGui.modelCfgSha#r1", e); return "unknown"; }
    }

    /** Machine-readable game-summary JSONL line + human GAME OVER block, shared by the headless and GUI
     *  runners so both emit the IDENTICAL identity-keyed record the eval/tournament drivers parse. All
     *  per-identity fields (deck/controller/model/plan) are keyed to deck-identity A/B, never post-swap. */
    /** Writes the game line and returns its winner ("A", "B", "draw", "invalid"; a pod's seat id). */
    static String writeGameSummary(Game game, long seed, long durMs, long capMs, boolean capped) {
        String nameA = System.getenv().getOrDefault("DECK_A_NAME", "Grixis Reanimator");
        String nameB = System.getenv().getOrDefault("DECK_B_NAME", "Mardu Energy");
        // "invalid" until the outcome says otherwise: a missing or throwing outcome is no draw (critique A38).
        String winner = "invalid"; int turns = -1; String winCond = "?";
        String winnerName = null;
        boolean placed = MultiSeat.placed(System.getenv());
        try {
            if (game != null && game.getOutcome() != null) {
                turns = game.getOutcome().getLastTurnNumber();
                winCond = String.valueOf(game.getOutcome().getWinCondition());
                var w = game.getOutcome().getWinningLobbyPlayer();
                winnerName = w == null ? null : w.getName();
                winner = outcomeWinner(game.getOutcome().isDraw(), winnerName, nameA, nameB);
                // More seats, or Commander: the winning seat's id (C, D as well).
                if (placed && w != null) winner = MultiSeat.winner(System.getenv(), winnerName);
            }
        } catch (Exception e) { System.out.println("[EVAL] game outcome unreadable: " + e); }
        winner = finalWinner(winner, capped, gameError);

        System.out.println("========== GAME OVER ==========");
        System.out.println("outcome: " + winner + " after " + turns + " turns (" + winCond + ") in " + (durMs / 1000) + "s");
        System.out.println("--- full game log ---");
        try {
            if (game != null)
                for (GameLogEntry e : game.getGameLog().getAllEntries())
                    System.out.println("  " + e.type() + ": " + e.message());
        } catch (Exception e) { System.out.println("  (log unavailable: " + e + ")"); }
        System.out.println("===============================");

        String smartDef = System.getenv().getOrDefault("SMART_MODEL", "none");
        String fastDef  = System.getenv().getOrDefault("FAST_MODEL", "none");

        // --- resolved-identity provenance: "which model, on which endpoint, actually played?" ---
        // The served_* fields are keyed by deck-identity NAME (the bridge label's seat is the deck
        // name), so like every other per-identity field they survive SWAP_SEATS unchanged.
        String smartASpec = System.getenv().getOrDefault("SMART_MODEL_A", smartDef);
        String smartBSpec = System.getenv().getOrDefault("SMART_MODEL_B", smartDef);
        String fastASpec  = System.getenv().getOrDefault("FAST_MODEL_A", fastDef);
        String fastBSpec  = System.getenv().getOrDefault("FAST_MODEL_B", fastDef);
        // Every model seat in play, a pod's C and D too: the controller turns both tools on per bridge (the global
        // flags and the backend), never per seat, so the stamps name each seat that has them.
        String nativeSeats = NativeTools.seats(PlayerControllerLLM.MEMORY_TOOLS, System.getenv());
        String answerSeats = AnswerTool.seats(System.getenv());
        boolean anyOpenRouter = smartASpec.startsWith("openrouter:") || smartBSpec.startsWith("openrouter:")
                || fastASpec.startsWith("openrouter:") || fastBSpec.startsWith("openrouter:");
        // A jev: seat (DecisionsBridge) talks to the same base, at its Decisions endpoint; it sends no provider sort.
        boolean jevA = DecisionsBridge.isSpec(smartASpec) || DecisionsBridge.isSpec(fastASpec);
        boolean jevB = DecisionsBridge.isSpec(smartBSpec) || DecisionsBridge.isSpec(fastBSpec);
        boolean anyDecisions = jevA || jevB;
        boolean cliA = ClaudeCliBridge.isSpec(smartASpec) || ClaudeCliBridge.isSpec(fastASpec);
        boolean cliB = ClaudeCliBridge.isSpec(smartBSpec) || ClaudeCliBridge.isSpec(fastBSpec);
        // Gate the accessor so a zero-model floor/random run doesn't class-init the OpenRouter bridge
        // just to report an endpoint it never contacted.
        String baseUrl = anyOpenRouter || anyDecisions ? OpenRouterBridge.baseUrl() : "n/a";

        EvalLog.write("{\"t\":\"game\",\"seed\":" + seed
                + ",\"swap\":" + "1".equals(System.getenv("SWAP_SEATS"))
                + ",\"deck_a\":\"" + jsonEscape(nameA) + "\""
                + ",\"deck_b\":\"" + jsonEscape(nameB) + "\""
                + ",\"controller_a\":\"" + jsonEscape(System.getenv().getOrDefault("CONTROLLER_A", "llm")) + "\""
                + ",\"controller_b\":\"" + jsonEscape(System.getenv().getOrDefault("CONTROLLER_B", "llm")) + "\""
                + ",\"smart_a\":\"" + jsonEscape(System.getenv().getOrDefault("SMART_MODEL_A", smartDef)) + "\""
                + ",\"smart_b\":\"" + jsonEscape(System.getenv().getOrDefault("SMART_MODEL_B", smartDef)) + "\""
                + ",\"fast_a\":\"" + jsonEscape(System.getenv().getOrDefault("FAST_MODEL_A", fastDef)) + "\""
                + ",\"fast_b\":\"" + jsonEscape(System.getenv().getOrDefault("FAST_MODEL_B", fastDef)) + "\""
                + ",\"winner\":\"" + winner + "\",\"turns\":" + turns
                + ",\"win_condition\":\"" + jsonEscape(winCond) + "\""
                // Which deck identity's player conceded (additive; design full-play #4).
                + concededFields(game, nameA, nameB)
                + ",\"duration_ms\":" + durMs
                // The heuristic arms were deleted on 2026-12-17: their fields stay, as JSONL is additive-only.
                + ",\"mulligan_heuristic\":0"
                + ",\"skip_heuristics\":0"
                // Caching changes what a run costs, not what the model sees (the provider's output is the same).
                + ",\"prompt_cache\":" + (OpenRouterBridge.PROMPT_CACHE ? 1 : 0)
                + ",\"plan_a\":\"" + jsonEscape(lastPlanA) + "\""
                + ",\"plan_b\":\"" + jsonEscape(lastPlanB) + "\""
                + ",\"smart_budget\":" + PlayerControllerLLM.smartBudget()
                + ",\"fast_budget\":" + PlayerControllerLLM.fastBudget()
                + ",\"claude_deadline_ms\":" + ClaudeCliBridge.deadlineMs()
                + ",\"openrouter_timeout_ms\":\"" + (OpenRouterBridge.TIMEOUT_MS_ENV == null ? ""
                        : String.valueOf(OpenRouterBridge.TIMEOUT_MS_ENV)) + "\""
                + ",\"game_cap_ms\":" + capMs
                // Whether the wall-clock cap stopped it (#250): its winner is then "invalid" and win_condition is whatever
                // the engine held, which no reader can tell from a finished draw.
                + ",\"capped\":" + capped
                + ",\"game_format\":\"" + jsonEscape(PlayerControllerLLM.GAME_FORMAT) + "\""
                // A game of more seats, or Commander: each seat's place (additive; a two-seat Constructed line has none).
                + (placed ? MultiSeat.gameLineFields(game, System.getenv(), winnerName, capped, gameError) : "")
                + ",\"openrouter_provider_sort\":\"" + (anyOpenRouter ? (OpenRouterBridge.PROVIDER_SORT.isEmpty() ? "default" : OpenRouterBridge.PROVIDER_SORT) : "n/a") + "\""
                // The routing filters are conditions (aggregate.PROVENANCE_FIELDS): at list an open-weight model may
                // find only a 4-bit host. A batch scrubs both and refuses them in --env, so a game names one only when
                // something else set it. The bridge's own reads, so the line and budget() see one value.
                + ",\"openrouter_max_price\":\"" + jsonEscape(OpenRouterBridge.maxPriceEnv == null ? "" : OpenRouterBridge.maxPriceEnv) + "\""
                + ",\"openrouter_quantizations\":\"" + jsonEscape(OpenRouterBridge.quantizationsEnv == null ? "" : OpenRouterBridge.quantizationsEnv) + "\""
                + (gameError == null ? "" : ",\"game_error\":\"" + jsonEscape(gameError) + "\"")
                // Decisions lost to a dead model bridge and circuit-breaker trips, per identity, 0 when none (issue #369)
                + ",\"bridge_down_decisions_a\":" + bridgeDownDecisions(nameA)
                + ",\"bridge_down_decisions_b\":" + bridgeDownDecisions(nameB)
                + ",\"circuit_breaker_trips_a\":" + circuitBreakerTrips(nameA)
                + ",\"circuit_breaker_trips_b\":" + circuitBreakerTrips(nameB)
                + ",\"context_limit_decisions_a\":" + contextLimits.getOrDefault(nameA, 0)
                + ",\"context_limit_decisions_b\":" + contextLimits.getOrDefault(nameB, 0)
                + ",\"menu_unpayable_a\":" + menuUnpayable(nameA) + ",\"menu_unpayable_b\":" + menuUnpayable(nameB)
                // A play's `pay_with` entries carried out and dropped (design full-play #1), 0 when none.
                + ",\"pay_with_used_a\":" + payWithUsed.getOrDefault(nameA, 0) + ",\"pay_with_used_b\":" + payWithUsed.getOrDefault(nameB, 0)
                + ",\"pay_with_dropped_a\":" + payWithDropped.getOrDefault(nameA, 0)
                + ",\"pay_with_dropped_b\":" + payWithDropped.getOrDefault(nameB, 0)
                // The loop shortcut (design full-play #3): iterations carried out without an ask, and repeats ended early.
                + ",\"repeats_a\":" + PlayerControllerLLM.repeats.getOrDefault(nameA, 0)
                + ",\"repeats_b\":" + PlayerControllerLLM.repeats.getOrDefault(nameB, 0)
                + ",\"repeat_stops_a\":" + PlayerControllerLLM.repeatStops.getOrDefault(nameA, 0)
                + ",\"repeat_stops_b\":" + PlayerControllerLLM.repeatStops.getOrDefault(nameB, 0)
                // A row of this log failed to write (issue #427): the log may be cut, so every scorer refuses the game.
                + ",\"eval_log_write_failed\":" + EvalLog.writeFailed()
                // Exceptions the harness caught and reported nowhere else (Swallow; research_notes/plan/CENSUS.md).
                + Swallow.gameLineFields()
                // The Forge AI profile of each seat, "" for the compiled AiProps defaults (issue #381): a condition.
                + aiProfileStamp()
                + ",\"engine_sha\":\"" + jsonEscape(engineSha(System.getenv(), new java.io.File("."))) + "\""
                + ",\"overlay_sha\":\"" + jsonEscape(System.getenv().getOrDefault("OVERLAY_SHA", "unknown")) + "\""
                + ",\"deck_sha\":\"" + jsonEscape(deckSha(System.getenv())) + "\""
                + ",\"discipline\":\"" + jsonEscape(System.getenv().getOrDefault("RUN_DISCIPLINE", "unspecified")) + "\""
                // Additive (schema is additive-only): resolved model identity + sampling + seed bank.
                + ",\"served_smart_a\":\"" + jsonEscape(servedModels.getOrDefault(nameA + "/smart", "unknown")) + "\""
                + ",\"served_smart_b\":\"" + jsonEscape(servedModels.getOrDefault(nameB + "/smart", "unknown")) + "\""
                + ",\"served_fast_a\":\"" + jsonEscape(servedModels.getOrDefault(nameA + "/fast", "unknown")) + "\""
                + ",\"served_fast_b\":\"" + jsonEscape(servedModels.getOrDefault(nameB + "/fast", "unknown")) + "\""
                + ",\"openrouter_base_url\":\"" + jsonEscape(baseUrl) + "\""
                + ",\"checkpoint_sha\":\"" + jsonEscape(System.getenv().getOrDefault("CHECKPOINT_SHA", "unknown")) + "\""
                + ",\"model_cfg_sha\":\"" + jsonEscape(modelCfgSha()) + "\""
                + ",\"temperature_a\":\"" + jsonEscape(resolvedTemperature(smartASpec)) + "\""
                + ",\"reasoning_effort_a\":\"" + jsonEscape(resolvedReasoningEffort(smartASpec)) + "\""
                + ",\"reasoning_effort_b\":\"" + jsonEscape(resolvedReasoningEffort(smartBSpec)) + "\""
                + ",\"temperature_b\":\"" + jsonEscape(resolvedTemperature(smartBSpec)) + "\""
                + ",\"memory_tools\":" + PlayerControllerLLM.MEMORY_TOOLS
                + ",\"memory_tools_version\":\"" + ContextMemory.VERSION + "\""
                // Native function calling rides the memory-tool loop, so it is in effect only with it.
                // True when ANY tier of ANY model-driven seat got its tools natively; the seats line
                // says exactly which, and the downgraded line which of those lost it mid-game.
                + ",\"native_tools\":" + !nativeSeats.isEmpty()
                + ",\"native_tools_seats\":\"" + jsonEscape(nativeSeats) + "\""
                + ",\"native_tools_downgraded\":\"" + jsonEscape(String.join(",", new java.util.TreeSet<>(NativeTools.DOWNGRADED))) + "\""
                + ",\"native_tools_version\":\"" + NativeTools.VERSION + "\""
                // How a decision is answered: a call to `answer` (AnswerTool) or a text tag line. True when
                // ANY tier of ANY model-driven seat answered through the tool; never pooled with text games.
                + ",\"answer_tool\":" + !answerSeats.isEmpty()
                + ",\"answer_tool_seats\":\"" + jsonEscape(answerSeats) + "\""
                + ",\"answer_tool_version\":\"" + AnswerTool.protocolVersion() + "\""
                + ",\"one_tier\":" + PlayerControllerLLM.ONE_TIER
                + ",\"no_coaching\":" + PlayerControllerLLM.NO_COACHING
                // The whole-game chat arm was deleted on 2026-12-17: its field stays, as JSONL is additive-only.
                + ",\"one_chat\":false"
                + ",\"one_chat_version\":\"" + ChatSessionBridge.stamp() + "\""
                + ",\"turn_chat\":" + ChatSessionBridge.TURN
                + ",\"turn_chat_version\":\"" + ChatSessionBridge.TURN_VERSION + "\""
                // The questions a jev: seat is asked, by DecisionsBridge: per identity, and only for a jev: one, so
                // its opponent's condition and every other seat's line are unchanged.
                + (jevA ? ",\"decisions_bridge_version_a\":\"" + DecisionsBridge.condition() + "\"" : "")
                + (jevB ? ",\"decisions_bridge_version_b\":\"" + DecisionsBridge.condition() + "\"" : "")
                // A claude-cli: seat's bridge (ClaudeCliBridge) and thinking budget, per identity and only for such a
                // seat, as above; and the game's development-lane label (owner, 2026-10-24: never a benchmark score).
                + (cliA ? ",\"claude_cli_bridge_version_a\":\"" + ClaudeCliBridge.VERSION + "\""
                        + ",\"claude_cli_thinking_tokens_a\":\"" + ClaudeCliBridge.thinkingStamp() + "\"" : "")
                + (cliB ? ",\"claude_cli_bridge_version_b\":\"" + ClaudeCliBridge.VERSION + "\""
                        + ",\"claude_cli_thinking_tokens_b\":\"" + ClaudeCliBridge.thinkingStamp() + "\"" : "")
                + (devLane(System.getenv().getOrDefault("CONTROLLER_A", "llm"), smartASpec, fastASpec)
                        || devLane(System.getenv().getOrDefault("CONTROLLER_B", "llm"), smartBSpec, fastBSpec)
                        ? ",\"dev_lane\":\"" + ClaudeCliBridge.DEV_LANE + "\"" : "")
                + ",\"harness_epoch\":\"" + HARNESS_EPOCH + "\""
                + ",\"lookahead\":" + PlayerControllerLLM.lookaheadEnabled()
                + ",\"lookahead_version\":\"" + PlayerLookahead.VERSION + "\""
                // Opt-in switches that change how the seat plays (issue #117). TIER_FAST_TYPES moves decision
                // types off the reasoning tier; it stamps what is on, so a batch cannot pool an on-game with an
                // off-game. PLAN_EXECUTE (the harness playing the plan's steps) was deleted on 2026-12-17; its
                // field stays false (JSONL is additive-only).
                + ",\"plan_execute\":false"
                + ",\"propose_actions\":" + AnswerTool.proposeActions()
                + ",\"propose_terse\":" + AnswerTool.proposeTerse()
                + ",\"propose_notebook\":" + AnswerTool.proposeNotebook()
                + ",\"propose_audit\":" + PlayerControllerLLM.PROPOSE_AUDIT
                + ",\"shadow_ai\":false"
                + ",\"tier_fast_types\":\"" + jsonEscape(PlayerControllerLLM.tierFastTypesLabel()) + "\""
                // Wired, not asked for: RULES_TOOL=1 without MEMORY_TOOLS=1 offers nothing (pr-review of PR #272).
                + ",\"rules_tool\":" + PlayerControllerLLM.rulesToolWired(PlayerControllerLLM.MEMORY_TOOLS, PlayerControllerLLM.RULES_TOOL)
                + ",\"rules_tool_version\":\"" + RulesTool.VERSION + "\""
                + ",\"rules_effective\":\"" + jsonEscape(PlayerControllerLLM.rulesEffective()) + "\""
                + ",\"seed_bank\":\"" + jsonEscape(System.getenv().getOrDefault("SEED_BANK", "unregistered")) + "\""
                // Context shape: WHAT THE MODEL COULD SEE. Two runs on different profiles are different
                // measurements and must never be pooled; before this field there was no way to tell.
                + ",\"context_profile\":\"" + jsonEscape(PlayerControllerLLM.CTX.name) + "\""
                + ",\"context_sha\":\"" + jsonEscape(PlayerControllerLLM.CTX.sha()) + "\""
                // The faithful state's own version (eval/versions.py lists every stamp; this one was only in the log).
                + ",\"observation_version\":\"" + jsonEscape(SeatObservation.version(PlayerControllerLLM.CTX)) + "\""
                // Reasoning effort is part of the player's identity, like temperature: the same
                // model at low and at max is two different players and must never pool.
                + ",\"claude_effort_smart\":\"" + jsonEscape(ClaudeCliBridge.effortLabel(false)) + "\""
                + ",\"claude_effort_fast\":\"" + jsonEscape(ClaudeCliBridge.effortLabel(true)) + "\""
                // A game of a best-of-three match (MATCH=bo3): its match, and which game (additive; "" for one game).
                + MatchMemory.gameLineFields()
                + "}");
        return winner;
    }

    public static void main(String[] args) {
        // Fail at LAUNCH on a bad CONTEXT_PROFILE. PlayerControllerLLM.CTX is a static initializer,
        // so in a floor/random-only game the class may not load until the summary is written at
        // exit — where the surrounding catch(Exception) cannot catch an ExceptionInInitializerError
        // and an automated driver waiting on the exit line would hang instead of seeing the error.
        ContextProfile.fromEnv();
        GuiBase.setInterface(new GuiDesktop());
        Singletons.initializeOnce(true);
        Singletons.getControl().initialize();
        new Thread(() -> {
            try { Thread.sleep(3500); } catch (InterruptedException ignored) { Swallow.note("LlmSpikeGui.Thread#1 (expected)", ignored); }
            SwingUtilities.invokeLater(LlmSpikeGui::startGuiMatch);
            // Opt-in autonomous window recording (no macOS Screen-Recording permission needed).
            String rec = System.getenv("RECORD");
            if (rec != null && !rec.trim().isEmpty() && !"0".equals(rec.trim())) {
                try { Thread.sleep(5000); } catch (InterruptedException ignored) { Swallow.note("LlmSpikeGui.Thread#2 (expected)", ignored); } // let the match window render
                WindowRecorder recorder = WindowRecorder.startFromEnv();
                if (recorder != null) Runtime.getRuntime().addShutdownHook(new Thread(recorder::stop, "recorder-stop"));
            }
        }, "llm-spike-launcher").start();
    }

    private static void startGuiMatch() {
        System.out.println("[LLM-SEAM] building the GUI match...");
        final long seed = applySeed();
        EvalLog.init(seed);
        List<RegisteredPlayer> players = buildPlayers(true);
        // MATCH_GAMES sets games-per-match (default 3 = watch/demo best-of-3; tournament sets 1 for bo1).
        int gpm = 3;
        try { String g = System.getenv("MATCH_GAMES"); if (g != null && !g.trim().isEmpty()) gpm = Math.max(1, Integer.parseInt(g.trim())); }
        catch (Exception ignore) { Swallow.note("LlmSpikeGui.startGuiMatch#1", ignore); }
        final boolean bo1 = gpm == 1;
        // play-vs-llm.sh: a person's seat gets Forge's match screen to play from.
        RegisteredPlayer human = humanSeat(players);
        GameRules rules = guiRules(gpm, human != null);
        final HostedMatch hosted = GuiBase.getInterface().hostMatch();
        hosted.startMatch(rules, EnumSet.of(GameType.Constructed), players, human,
                human == null ? null : GuiBase.getInterface().getNewGuiGame());
        System.out.println("[LLM-SEAM] match started (games-per-match=" + gpm + "). Watch the Forge window.");

        // Tournament / automation: with AUTO_EXIT=1, watch the match and when it ends emit the identity-keyed
        // game-summary line (same one headless writes), give the recorder a beat to capture the final board,
        // then exit(0) so the driver can parse the winner and launch the next match. SIGINT-safe: the recorder
        // shutdown hook still finalizes the mp4 on exit.
        if ("1".equals(System.getenv("AUTO_EXIT"))) {
            // Backstop cap only (drivers set GAME_CAP_MS explicitly per game); 2h default just bounds a
            // wedged manual run. The headless runner defaults 3h — both are overridable, drivers set both.
            long capEnv = 7200000L;
            try { String c = System.getenv("GAME_CAP_MS"); if (c != null && !c.trim().isEmpty()) capEnv = Long.parseLong(c.trim()); }
            catch (Exception ignore) { Swallow.note("LlmSpikeGui.startGuiMatch#2", ignore); }
            final long capMs = capEnv;
            final long t0 = System.currentTimeMillis();
            Thread mon = new Thread(() -> {
                Game g = null;
                boolean over = false;
                while (System.currentTimeMillis() - t0 < capMs) {
                    try { over = hosted.isMatchOver(); } catch (Exception e) { over = false; }
                    // The single-game-outcome fallback is only a valid "match over" signal in bo1; in a
                    // multi-game match game 1's outcome must NOT trigger exit, so gate it on bo1.
                    if (!over && bo1) { try { g = hosted.getGame(); over = g != null && g.getOutcome() != null; } catch (Exception e) { Swallow.note("LlmSpikeGui.startGuiMatch#3", e); } }
                    if (over) break;
                    try { Thread.sleep(1500); } catch (InterruptedException e) { Swallow.note("LlmSpikeGui.startGuiMatch#r1 (expected)", e); break; }
                }
                boolean capped = !over;
                long dur = System.currentTimeMillis() - t0;
                try { g = hosted.getGame(); } catch (Exception e) { Swallow.note("LlmSpikeGui.startGuiMatch#4", e); }
                try { Thread.sleep(4000); } catch (InterruptedException ignore) { Swallow.note("LlmSpikeGui.startGuiMatch#5 (expected)", ignore); } // let the recorder capture the result screen
                try { writeGameSummary(g, seed, dur, capMs, capped); }
                catch (Exception e) { System.out.println("[AUTO_EXIT] summary failed: " + e); }
                System.out.println("[AUTO_EXIT] match over (capped=" + capped + ") -> exiting for driver");
                // Force-halt backstop: System.exit runs shutdown hooks (incl. the recorder's mp4
                // finalize). A buggy JVM hook — observed: ImageIO StreamCloser throwing during
                // teardown — can hang the exit indefinitely, stranding the JVM and blocking the
                // driver. Give the hooks 12s (the recorder finalizes in ~1-2s) then hard-halt.
                Thread forceHalt = new Thread(() -> {
                    try { Thread.sleep(12000); } catch (InterruptedException ignore) { Swallow.note("LlmSpikeGui.startGuiMatch#6 (expected)", ignore); }
                    System.out.println("[AUTO_EXIT] shutdown stalled >12s -> Runtime.halt(0)");
                    Runtime.getRuntime().halt(0);
                }, "force-halt");
                forceHalt.setDaemon(true);
                forceHalt.start();
                System.exit(0);
            }, "auto-exit-monitor");
            mon.setDaemon(true);
            mon.start();
        }
    }
}
