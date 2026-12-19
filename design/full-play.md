# Full play: six restrictions still on the seat (design notes, 2026-12-19)

Read-only investigation of branch integrate/dec19 (worktree /home/user/wt-eff). `G` = forge-overlay/forge-gui-desktop/
src/main/java/forge/spike/LlmSpikeGui.java; `MS` = .../spike/MultiSeat.java; `HL` = .../spike/LlmSpikeHeadless.java;
engine = /root/forge (pinned). "Faithful" = the model seat with an observer (`observer != null`), the default model profile.

### 1. Mana payment (which sources pay)
- **Today:** the seat chooses part of the payment. `payManaCost` (G:5952) calls `holdManaSources` (G:6114, 6131): when
  the untapped tap-for-mana sources outnumber what the engine's plan needs and do not all share one name, the seat is
  asked "MANA: ... which should stay untapped" (`mana-sources`, choose-many, G:6187-6199). It can also say this with
  the play itself (`keep_untapped`, AnswerTool:575, G:4748-4751). The picks are held in `HELD_MANA_SOURCES_FOR_NEXT_SPELL`.
  Everything else is Forge AI's payment (`super.payManaCost` -> `ComputerUtilMana`): which of the remaining sources tap,
  which ability of a source is used, and the order. G:8299-8302 records this as the "remaining invisible surface". The seat
  does choose: the colour of an any-colour source (engine patch, `HARNESS_SEAT_CHOOSES_ANY_COLOR`, G:1049), Phyrexian
  life (G:6041-6085), tap-type mana abilities (#105, G:5941), convoke, delve and floating-pool mana (`chooseManaFromPool`,
  G:8130). The faithful menu offers costly mana abilities (LED, Petal) and floatable ones (G:9776-9777, 9842, 10065).
  `HARNESS_SEAT_PAYS_BY_RULES` (G:1054; engine-patches/forge-ai/.../ComputerUtilMana.java.patch) removes the AI's
  preferences: lethal tap damage is paid last, Black Lotus is allowed on cheap spells, the AIPhyrexian hint is ignored.
  When the payment cannot pay around the keep, the keep is dropped silently except for an `auto(...)` log line (G:5992).
- **Why it restricts the model:** the keep question works only by exclusion and only by card name. Some cases it misses:
  (a) Adarkar Wastes plus Plains paying {W}: the seat cannot ask for the painless land, or for the painland's {C}
  ability, so the AI's choice of ability decides the damage taken. (b) Two Llanowar Elves are "alike" (`kinds.size()<2`),
  so no question is asked even when one is summoning-sick-free and meant to attack. (c) The seat says "keep none", and a
  dual land's leftover colour (for a second spell this turn) is the AI's pick. (d) Filter lands and mana abilities that
  cost mana are paid in an order the AI chooses.
- **Smallest sound change:** add a "pay with" option to the same `mana-sources` ask, used only when more than one payment
  plan exists. `holdManaSources` would list each source with each of its mana abilities as an option (`@12 Adarkar
  Wastes: {T}: add {C}` and `{T}: add {W} (1 damage)`). The seat would pick the abilities that pay, as `keep_untapped`
  is picked today, in a new answer field `pay_with` (list of handle#ability). The harness activates those abilities
  first, as `prepayTapTypeManaAbilities` already does (mana that is floating is spent first). The engine then pays what
  is left. Drop the `kinds.size()<2` skip for creatures, which differ by state. Must stay automatic: every
  `PRICING_FOR_SNAPSHOT`/test payment (`seatCanPay`, the snapshot, the lookahead copy seat). An ask there re-enters
  `renderSnapshot` (G:10910-10913). The case where only one plan exists, where an ask is pure latency, also stays automatic.
- **Risks:** `holdManaSources` returns none for `floor` (G:6134), so the floor canary does not move. The random arm
  takes this path (`rnd != null`, G:6197), so the random 55-turn pin moves if the option list changes: keep the random
  arm on the old list, or re-pin. Cost: today's question is asked once per non-trivial payment. With `pay_with` given
  together with the play, there is no extra ask. Gotcha: the engine refunds and repays without the hold (G:5988-5996).
  A `pay_with` that fails needs the same fallback and a logged `auto`.
- **Test:** SurfaceCostChoicesTest (and its Tool twin): a board with Adarkar Wastes and Plains, paying {W} with the seat
  choosing Plains. Today the engine is free to tap the Wastes. Also MenuTruthTest for the option labels.
- **Size:** M (about 250 lines over G, AnswerTool, tools.json). It changes what the model sees (answer-tool version,
  harness epoch).

### 2. A cast dropped from the menu when the harness's test payment says "cannot pay"
- **Today:** `enumeratePlayOptions` (G:9734) keeps a candidate only if `offerable` (G:10906). For a normal cast,
  `offerable` uses `seatCanPay` (G:9873: `ComputerUtilMana.canPayManaCost`, the AI's greedy test payment, plus a
  tap-type search, `tapTypeStep`, G:9888). For an alternative cost it uses `legallyPayable` (G:10034: the same plus
  `CostPayment.canPayAdditionalCosts`). Both run under `PRICING_FOR_SNAPSHOT`, so the choosers return defaults (delve: take
  the most, G chooseCardsToDelve). Workarounds already in place: alternative and optional costs are enumerated
  (G:9736-9759); X is priced at XMin (G:10920-10925); harmonize (G:10944); spree modes (G:10935); the AIPhyrexian hint
  is hidden (`seatCheck`, G:9864). The hand tag (`castTag`, G:11015-11035) runs the same check, so the model sees "(not
  castable now)" or "(need 1 more B)" (G:3166-3242). I found no `[ROUTER]` or EvalLog line that records a candidate
  dropped for payment.
- **Why it restricts the model:** the greedy test can fail where a payment sequence exists. Examples: a filter land or
  Signet that must be fed before it filters; an Ashnod's Altar plus creature line, where the AI's choice of what to
  sacrifice is part of the test; a cost reducer that asks the controller (CostAdjustment's loop gets the default under
  pricing); `adjustManaCostToAvoidNegEffects` reshaping generic into a colour (patched only for a fresh start with an
  empty pool, patch lines 74-80). The comment at G:6220 says the planner can be more hopeful than the payment, so the
  greedy check is known to err in both directions. In such a case the spell is missing from the menu and the hand says
  not castable, so the model cannot even try.
- **Smallest sound change:** first, measure. When `playable(sa)` is true but the payment check fails, log the dropped
  candidate (`[ROUTER] menu: unpayable by test: <label>`) and count `menu_unpayable` on the game line. Then, on the
  faithful menu only, offer such a candidate labelled "(the test payment says you cannot pay; try it to find out)". A
  failed try already stays labelled on the menu and counts against `WINDOW_LOOP_GUARD` (G:1180, 4485). The engine's
  real payment (with the seat's choices from #1) is the arbiter, and it refunds when it fails. Must stay automatic:
  the pricing itself, so the menu build never asks.
- **Risks:** floor never builds the menu. The random arm uniformly picks from options, so extra candidates move its pin:
  keep them off the random arm's menu. Cost: some failed tries, each one ask, bounded by the window guard. Gotcha: a
  failed cast must unwind cleanly (`HumanPlay` refunds; the harness pays through the AI path, so check that the refund
  of floating mana and untapping behaves the same).
- **Test:** MenuTruthTest (or ProposeActionsTest, which has tap-type boards): a filter-land board where the cast is legal
  and today is absent from `enumeratePlayOptions`. Also SeatObservationTest for the hand tag.
- **Size:** S for the log and the counter. M to offer the candidates. Offering them changes what the model sees (epoch).

### 3. No shortcut for a loop; turn caps
- **Today:** each iteration is its own play decision plus its sub-asks (targets, triggers, payment). Caps:
  `MAX_PLAY_DECISIONS_PER_TURN_FAITHFUL = 500` (G:1065, counted at G:4556-4602 across both players' windows); 25 on the
  legacy profiles (G:1061). `WINDOW_LOOP_GUARD = 30` counts only failed and cancelled plays per window (G:1180,
  4485-4487). Per-game budgets are `SMART_BUDGET`/`FAST_BUDGET` = 10000 (G:1068-1069). Over the cap the seat passes,
  logged `auto("play(turn-cap)->PASS")` (G:4557-4565). The wall-clock `GAME_CAP_MS` (HL:94) marks the game INVALID. The
  "identical spot" dedupe signature includes `boardDigest` (G:4585), so it does not cut a loop that changes the board.
- **Why it restricts the model:** a deterministic infinite loop (Kiki-Jiki and Pestermite; Splinter Twin; Heliod and
  Walking Ballista) needs at least 1 ask per iteration, more with triggers. Dealing 1,000 damage is about 2,000 asks:
  it hits the 500 cap and the wall clock, and at roughly $0.001-0.003 an ask it costs dollars. A human states "repeat N
  times" (CR 732.2a). Storm and Elves turns of 15 to 60 asks fit today.
- **Smallest sound change:** a `repeat` field (integer N, or "until it can't") on the play answer. The harness stores
  the play's stable key (`failedPlayKey`/`visibleKey`) and, at the seat's next priority windows this turn, picks the
  same play again without asking, while all of these hold: the option is on the menu, the stack is back to what it was
  when the loop started (the opponent did not respond), and N is not used up. A sub-ask whose question and options are
  byte-identical to the previous iteration's reuses its answer. Any new question ends the repeat and is asked. Log
  `[ROUTER] repeat i/N` and count `repeats` on the game line. A repeat does not count against the turn cap. The
  opponent still gets priority each iteration (the engine does it). Must stay automatic: nothing new.
- **Risks:** no canary reaches it (zero-model arms never set the field). Cost goes down. Gotchas: a non-deterministic
  loop (a shuffle, a reveal) must end on the first changed sub-ask. Also guard against N that never terminates: cap at
  the 500 cap times 10, with a logged stop.
- **Test:** PassGateTest or AnswerToolTest for the field. A LlmSpikeTest board with a two-card loop: today N iterations
  ask N times, and the test would assert one ask.
- **Size:** M. Changes what the model sees (answer tool, system prompt: epoch).

### 4. No concession
- **Today:** neither G, AnswerTool nor NativeTools mentions concede (grep: no hits). The engine has `Player.concede()`
  (engine forge-game/.../player/Player.java:1998, outcome `GameLossReason.Conceded`). The human controller calls it and
  then `game.getAction().checkGameOverCondition()` (forge-gui/.../PlayerControllerHuman.java:3760-3764). The pod line
  already prints `lossState` as the reason (MS:247), so "Conceded" would show there.
- **Why it restricts the model:** facing lethal with no outs, a human concedes. More importantly for Bo3 (#5), conceding
  game 1 early saves time and hides information. The model must instead play out every remaining turn, at full cost.
- **Smallest sound change:** an answer field `concede: true` on the play-menu ask only (not a numbered option, so the
  random arm's uniform draw never selects it). Handling: log `[ROUTER] concede`, `getPlayer().concede()`,
  `checkGameOverCondition()`, return PASS. Game line: `win_reason` or `loss_reason` = "conceded", and aggregate.py counts
  it as a loss. State it once in the system prompt. Must stay automatic: zero-model arms never concede.
- **Risks:** no canary moves. Cost goes down (games end sooner). Risk to the benchmark: a model that concedes winnable
  games scores lower, which is a faithful measure. Report the concession rate. Engine gotcha: in a pod the player leaves
  and the game goes on, with their permanents exiled (CR 800.4a; check `onPlayerLost`). Conceding from inside a
  controller callback must not leave the engine waiting on the input it is answering.
- **Test:** AnswerToolTest (field parse), NoAnswerRuleTest (absent field means no concession), plus a LlmSpikeTest game
  where the seat concedes and the line reads conceded.
- **Size:** S (about 80 lines). Changes what the model sees (epoch).

### 5. No best-of-three with sideboards
- **Today:** one game. HL:71-78 does `new Match(rules, players)`, `createGame()`, `startGame(game)` once.
  `MultiSeat.rules` sets no `setGamesPerMatch` (engine GameRules.java:12: default `gamesToWinMatch = 2`, but nothing
  loops). Decks load a sideboard (G:13587, 13609-13618) that is never used. The engine's hook is
  `PlayerController.sideboard(Deck, GameType, String)` (engine PlayerController.java:108), called from
  `Match.prepareAllZones` when `!isFirstGame && gameType.isSideboardingAllowed()` (Match.java:233, 278). The seat does not
  override it, so it inherits `PlayerControllerAi.sideboard` (forge-ai PlayerControllerAi.java:97). That returns null
  unless AI sideboarding is enabled, and would otherwise be Forge's AI deciding for the seat. `chooseStartingPlayer(
  isFirstGame)` is already asked (G:7040).
- **Why it restricts the model:** sideboarding Pyroblasts in against a blue deck after game 1, and choosing play or draw
  as the loser, are core skills that the benchmark never measures.
- **Smallest sound change:** (a) HL: `rules.setGamesPerMatch(3)` under `MATCH=bo3`, and loop `createGame`/`startGame`
  while `!match.isMatchOver()`, under one wall-clock cap. (b) Override `sideboard` in PlayerControllerLLM as a new ask
  `sideboard`: show the main deck, the sideboard, the previous game's result and the opponent cards seen. Answer with a
  new answer field `swaps: {out:[names], in:[names]}`, validated as equal counts, cards present, and main deck of 60 or
  more. An invalid answer gets one retry, and then no change (the fixed legal option: keep the deck). (c) Carry a short
  match memory across games: controllers are rebuilt per game, so GameHistory and the plan reset. (d) Game line: one
  line per game plus `match_id` and `game_no`, and a match line with `match_winner`. aggregate.py and panel_score get a
  separate match-win-rate score with its own baseline (Forge AI against itself in Bo3). STR-AI stays per game, so as
  not to mix units. (e) seed policy: one `GAME_SEED` seeds the whole match, since games 2 and 3 draw from the same RNG
  stream. Reserve and check seeds per match (`seed_policy.check_seeds` unchanged in form). Panels need decks with
  15-card sideboards. Must stay automatic: the opponent AI's sideboarding should be off (or on, but frozen) for
  reproducibility.
- **Risks:** canaries are single-game: keep bo3 opt-in, so no pin moves. Cost: 2 to 3 games, about $0.19-0.28 and 36-54
  minutes a match, plus one sideboard ask per game after game 1. Gotchas: static per-game state in G (`lastPlanA/B`,
  G:693/709; EvalLog init per seed) must be reset or appended per game. `GAME_CAP_MS` and the run_batch backstop must
  scale.
- **Test:** a new MatchTest (or DeckGrammarTest for the swap validator, LlmSpikeTest for the loop). Today a two-game
  match never calls the seat's `sideboard`. In Python: test_aggregate.py and test_seed_policy.py for match lines.
- **Size:** L. Changes what the model sees (new ask: epoch). A new score family.

### 6. Pod seats C and D cannot be a model
- **Today:** the Java side already allows it. `MultiSeat.extraSeats` (MS:93-130) reads `CONTROLLER_C/D`, refuses only
  `human` (MS:108), and builds `LlmSpikeGui.seatFor(ctl, ..., smart, fast, ...)` with `missingModel` and CLI opt-in checks.
  The refusal is in eval/run_batch.py:623-626 (`multiplayer_refusal`): "seats C and D are zero-model seats here ... since
  the batch's model checks (pinned tiers, prices, budget, egress) cover seats A and B". run_batch also says so at :1931.
  Provenance is A/B-only: the game line's `controller_a/b`, `smart_a/b`, `fast_a/b`, `served_smart_a/b`,
  `temperature_a/b`, `bridge_down_decisions_a/b`, `plan_a/b` (G:13883-13940). aggregate.py defaults list only
  `_a/_b` (aggregate.py:88-167). cost_report `identities_of`/`call_price` resolve only a and b (cost_report.py:248, 349).
  The pod `players[]` entries carry controller, deck, place, reason, bridge_down and context_limit, but not models or
  served models (MS:250-262).
- **Why it restricts the model:** a four-model Commander pod, or a model in seat C against three AIs to test seat-order
  effects, cannot be launched. Only A and B can be models.
- **Smallest sound change:** (a) MS: add `smart`, `fast`, `served_smart`, `served_fast`, `temperature` and
  `reasoning_effort` to each `players[]` entry, read by seat name as G already keys `servedModels` and budgets. (b)
  run_batch: accept `--controller-c/-d llm` with `--smart-c/-d`, `--fast-c/-d`. Run the pinned-tier, price, budget and
  egress checks over every model seat: loop over `IDS[:n]` in place of the hard-coded a/b. (c) cost_report: price pod
  rows by `players[].smart/fast` when `n_players > 2`. Must stay: pod games stay exploratory (placement scoring is not
  built).
- **Risks:** no canary (pods are opt-in). Cost scales with model seats: 4 Luna seats is about 4x a game, with longer
  games. Gotcha: name collisions are already refused (MS:103). Egress consent must cover every `openrouter:` seat.
- **Test:** eval/tests/test_run_batch_multiplayer.py: `--controller-c llm` is refused today. Add MultiSeatTest asserting
  that `players[]` carries `smart` for seat C.
- **Size:** S to M (about 150 lines, mostly Python). No change to what the model sees (no epoch; the line's schema gains
  fields).

## Order
1. #6 pod seats C/D: high value for multiplayer, S-M, no epoch, no canary risk. The launcher check is the only block.
2. #4 concession: a real player action, S, no canary risk, lowers cost. Needed before Bo3.
3. #2 log dropped casts: S. It measures how often the greedy test hides a legal spell. Offer the casts only if counts show it matters.
4. #1 explicit payment (`pay_with`, per-ability choice): the largest remaining hidden choice. M, moves the random canary.
5. #3 loop shortcut (`repeat`): only matters for combo decks. M, no canary risk, saves cost when it applies.
6. #5 best-of-three with sideboards: high value but L. It needs a new score family, match lines and seed rules. Build after #4.
