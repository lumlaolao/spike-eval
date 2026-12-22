# Harness acceptance suite (gate G10)

`bash eval/harness_acceptance.sh` is the one command that answers "does this checkout of
the harness still work, and is it the build that ran?". It writes every piece of evidence
under `runs/harness-acceptance/<utc-stamp>/` and prints a PASS/FAIL line per stage plus
`HARNESS ACCEPTANCE: PASS|FAIL` (exit code 0/1). It never rebuilds or edits the Forge
checkout: sources are compiled into an isolated directory and the pinned engine classes
are only read.

## Tiers (owner, 2026-12-18: strip acceptance)

`TIER=check` is the default and what a merge needs: preflight, classpath, compile, the Java tests without the slow
group (the keyword sweep as a smoke subset, shard 0 of 20), the Python tests without the slow files, both canaries,
and the scored default path played once (answertool, nativetool, lookahead). A change under a path a rule names adds
that rule's stages and tests, and a change to the gate, the build, the engine pin or a version stamp makes the run
full (`eval/acceptance_tiers.py`, against `ACC_BASE`, default `origin/main`; the run prints what it added and why).
`TIER=full` runs every stage and every test: before a scored run, and whenever the rules above say so.
`eval/tests/test_acceptance_tiers.py` fails when a stage, a slow Java class or a slow Python file is in neither the
check tier nor a path rule. A slow test method carries TestNG `groups = "slow"`. An explicit `STAGES=...` is a
subset (tier custom), never the gate's evidence. `OUT/tier.txt` records the tier, its stages and the worktree
compiled; `scripts/pr_format.py record-acceptance` records the tier, and the gate accepts a check-tier pass unless the
PR's paths need the full tier.

A full run is bound by the CPU its JVMs and Python processes use, not by any one stage: on 4 cores, 1,370 s of CPU
cannot finish in under 343 s however it is packed. So a run (`ACCEPTANCE_JOBS`, default 4) spends less CPU and packs
what is left:
- the Python suite (pytests, in its three shards) starts after preflight, beside the classpath and compile stages: it
  reads no compiled class;
- after compile, every other stage runs as a child run (`OUT/part-<unit>/`, summaries merged into `OUT/summary.txt`)
  fed to a pool of `ACCEPTANCE_POOL` (default `ACCEPTANCE_JOBS`) children, longest first (javatests with surfaces,
  commander, gaming, scoring, canary, faketool, nativerefuse, rules, faithful, lines, nativetool, lookahead,
  answertool, cacheorder, turnchat), so the last to finish are short and no core idles while a long stage runs alone;
- javatests runs the keyword sweep as `SWEEP_SHARDS` (2) JVMs and the other classes as `MAIN_SHARDS` (2) JVMs, dealt
  by the seconds each class took (`eval/javatests_shards.py`, `eval/javatests_seconds.tsv`, regenerated from an OUT
  by `python3 eval/javatests_shards.py --seconds-from <OUT>`); the stage fails unless
  every class is in exactly one shard, as before when a test is skipped or the count run differs from the count
  declared;
- each JVM is held to one core's worth of GC and compiler threads (`ACC_JVM`), and the JVMs that run briefly (the Java
  tests' main shards; the lookahead, nativetool, answertool, cacheorder, turnchat and gaming games) compile with C1 only
  (`ACC_C1`): a 20-decision loopback game took 19 s of CPU with C2 and 12 with C1, the same outcome. The long games
  and the sweep keep C2, which costs them less (the floor canary: 50 s with C2, 62 with C1);
- the tests themselves: a card is looked up in the database once per name (`LineFindingProbeTest.card`: a fifth of
  the keyword sweep's time) and a sweep play's menu is enumerated once; the tokens search memoizes its Skirk
  Prospector sacrifices (`eval/puzzles/puzzle_gen.py`, results unchanged).
`ACCEPTANCE_JOBS=1` runs every stage in one process, one after another, with one JVM per Java test kind and C2 only.

Timing (container-local, 4 cores, nothing else running; wall from start to the verdict, CPU user+sys of the run):

| Run | Wall | CPU | |
| --- | --- | --- | --- |
| 2026-12-18 | feat/seat-full-play, the red runs before each fix (single test classes after the preflight, classpath and compile stages, under `/home/user/research_notes/acc/`): `play-d1-red` (overlay 4aa2b1322dc4, SurfaceCostChoicesTest 4 of 8 FAILED: 35 cost types neither routed nor listed, collect evidence, behold, remove counters), `play-d5-red` (20347f631b99, MenuTruthTest 3 of 7 FAILED: no back-face option, the spell-front land labelled by the spell, one Elves option), `play-r2-red` and `play-r2-red2` (9e183184faa6, MenuTruthTest: Evangelize never offered), `play-r14-red` (ee588cf5e88d, PromptFidelityTest: the seat's own spell did not wake a yield), `play-rv-red` (4cf12ada880b, the review fixes' tests on 857156a5: 8 of 101 FAILED, the cost shapes, the lost default, the gift's opponent, the yield ending, the targeting player's filter and chain, the land preview's face). Each went green with its fix (`play-d1-g2`, `play-d5-g1`, `play-r2-g2`, `play-r14-g2`, `play-rv-4`). |
| origin/main 56423ae, four fixed groups (`/tmp/acc5-base-full`) | 6:23 | 1,225 s | before (a faster container) |
| origin/main + #470-#472 merged (`/tmp/acc5-merged0`) | 6:15 | 1,370 s | before (this container) |
| pool, javatests shards, C1 for the short JVMs (`/tmp/acc5-pool2`) | 5:07 | 1,192 s | after |

Per stage, alone on the same build, wall / CPU in s (`/tmp/acc5-base-serial`, before): javatests 185 / 357, pytests
160 / 246, canary 41 / 77, gaming 121 / 78, faketool 31 / 47, faithful 28 / 48, lookahead 11 / 20, nativetool 17 /
34, nativerefuse 30 / 49, answertool 10 / 18, turnchat 10 / 18, rules 28 / 48, lines 20 / 55, scoring 36 / 93. With C1
(after): lookahead 12 / 13, nativetool 23 / 25, answertool 11 / 12, turnchat 11 / 12, gaming 131 / 56.

The parent reads each child's exit status, as the child wrote it to `OUT/part-<unit>.rc` (`join_rc`: bash's `wait` can
return 127 for a child whose status it already dropped, which failed a run whose commander child had passed; wait's
own status counts only when no file was written), and requires a PASS or FAIL line for every stage it handed the child,
so a child that dies part way fails the run instead of leaving only the PASS lines it wrote before it died.

| Stage | What it proves | What would make it fail |
| --- | --- | --- |
| preflight | JDK 17, engine checkout at `FORGE_COMMIT`, decks/ledger/expectations present, no live game JVM | pin drift, a game running, a missing deck file |
| classpath | offline Maven dependency classpath resolved with module `target/classes` first; Forge tree unchanged afterwards; a passing Maven result is kept under a key of the checkout's HEAD, `FORGE_COMMIT` and every tracked `pom.xml` (`HARNESS_CLASSPATH_CACHE`, default `~/.cache/spike-eval`, empty for none) and reused while every entry it names exists, the line then saying `(reused: <file>)` | Maven exiting non-zero (its log named; an earlier run's `deps.txt` in a reused OUT is removed first), Maven writing into the checkout, TestNG missing |
| compile | overlay main+test sources compile with `javac --release 17` into `$OUT/classes`; on a pass, `$OUT/overlay-sha.txt` holds the overlay hash compiled (the puzzle launchers refuse a build whose hash is not the checkout's) | any compile error; the overlay's hash changing during the compile |
| javatests | every `*Test.java` runs under TestNG with `MEMORY_TOOLS=1`; zero failures, zero skips, and the number RUN equals the number of method-level `@Test` annotations DECLARED; the JVMs' `java.io.tmpdir` (and the `TMPDIR` of what they start) is `OUT/javatests-tmp`, and a test takes its temp paths from `forge/spike/TestTmp.java`, which removes them at exit | a failing/skipped test, a discovery gap (a runner that matches no tests reports a green nothing), or anything left in `OUT/javatests-tmp` (named in the line) |
| surfaces | every engine hook the seat answers (ledger kind strategic or payment) was reached by a javatests test that asked the model, and every way the engine lists to play a card (`AlternativeCost`, `OptionalCost`) was played by a test (`eval/surface_coverage.py`) | an unproven hook or play kind not listed in `eval/surface_gaps.txt` / `eval/play_gaps.txt`, or a listed gap a test now proves (the lists may only shrink) |
| pytests | every `eval/tests/test_*.py` through `python3 -m unittest`, in shards run side by side (`PYTEST_SHARDS` in the script: the puzzle generator with the environment tests, the grader and setup tests together, and the rest; each shard writes `pytests-<n>.log`, and `pytests.log` joins them); the shards are derived from the file list and the stage fails unless each file is in exactly one; `eval/tests/test_script_suites.py` runs each script-style file (module-level `test_` functions, no TestCase, such as `test_aggregate.py` and `test_make_sft_data.py`) in a subprocess; run with `-v`, so the log names each skipped test and its reason, and the one PASS line gives the tests and skips summed over the shards; the shards' `TMPDIR` is `OUT/pytests-tmp`, and a test file that makes temp files calls `eval/tests/module_tmp.isolate` from its `setUpModule` | anything left in `OUT/pytests-tmp` when the shards end (named in the line; before this guard a run left a few hundred entries in `/tmp`, and the disk filled), a test file in no shard or in two, any failing shard, any Python test failure, a script-style file that exits non-zero, a shard whose log does not hold exactly one `Ran N tests` line followed by an OK verdict, no test run at all, or more skips than `pytests.skipped_max` in `eval/harness_acceptance.expected` (its comment names each allowed skip) |
| canary | seed-42 floor/floor and random/random games on the freshly compiled classes; the JVM's class-load log must show `LlmSpikeGui` loaded from `$OUT/classes`; winner/turns/decision count must equal `eval/harness_acceptance.expected`; `eval/defect_analyzer.py` exits 0 (every hard invariant of `docs/STANDARDS.md` section 4) | a build-swap (stale classes ran), a moved canary number, any of the four invariants failing (an AI-tier row, a silent drop, a crashed game, a decision lost to a dead bridge) |
| gaming | the floor seat vs the Forge AI on seed 42, then three LLM seats on the fake server, each vs the Forge AI on the same seed: `empty` (every reply empty), `garbage` (no answer line in any format) and `--http-error 402` (every call refused as out of credits, issue #369). The harness's fallbacks must not play for a seat that never answers; the 402 game's line counts the decisions lost to the dead bridge, `aggregate.py` scores it invalid, and `defect_analyzer.py --json` fails it on `bridge_down_ok` alone | any gaming seat wins where the floor seat lost, any Forge-AI decision, any TAKEN choice, `[FALLBACK->AI]`, fewer than 3 requests to the fake model; the floor, `empty` or `garbage` game counting a dead-bridge decision (their model answered); the 402 game counting none, read decisive, or failing another invariant |
| faketool | one `MEMORY_TOOLS=1` game with seat A on `eval/fake_model_server.py` (loopback, OpenAI-compatible, deterministic PASS policy) and seat B on floor: real OpenRouter transport and parsing, `context_call`/`context_tool` rows with successful MEMORY SEARCH and NOTE round trips, one injected 9 s stall against a 4 s deadline that must surface as a bridge timeout plus a retried decision row, no `Authorization` header on the wire, `served_smart_a`/`openrouter_base_url`/`memory_tools` stamped in the game row, analyzer gates, no `[FALLBACK->AI]` | any of those absent |
| faithful | the loopback game under `CONTEXT_PROFILE=v4-faithful`: the viewer-aware renderer in a real game, menu options and state sharing seat handles, no legacy engine-id leak, the pinned `harness_epoch` on the game line | a leaked engine id, a moved epoch without its pin, a context the profile does not describe |
| lookahead | a loopback game with `LOOKAHEAD=1` and the fake server's `--policy simulate`: the real `PlayerLookahead.previewCast` path (preview and re-ask), at least one targeting preview | no preview round, no targeting preview, an AI fallback |
| nativetool | a loopback game on the default tool protocol (native function calling): tools sent as function definitions, tool-call turns served through the same executor and budget, the text grammar never sent | a request without `tools`, the grammar in a prompt, a tool call read as a dead reply |
| nativerefuse | a loopback provider that answers 404 "no endpoints support tool use" to any request carrying tools: each bridge drops to the text grammar after one refusal, the game line says so, lookups keep working through the text loop | a retried refusal, a bridge not named in `native_tools_downgraded`, a Forge-AI decision |
| answertool | a loopback game on the default decision protocol (`AnswerTool`): every decision answered by calling `answer`, lookups and `set_plan` in the same conversation, one out-of-range answer corrected there; the game line stamps `answer_tool` | a decision read from text (`[TEXT-PARSE]`), a lost decision, a request whose `tool_choice` is not `auto` |
| cacheorder | the answertool game (seed 42, fake model, policy first) under `CONTEXT_PROFILE=v5-cache`: every first-round message opens with the append-only record, which is a byte prefix of the seat's next message (`eval/prefix_stability.py`), the archive lines follow the state, no REVEALS TO YOU block, `context_profile` and `observation_version` (`observation-faithful-v46+cache-v2`) stamped and announced, no Forge-AI fallback, analyzer gates | a record line rewritten or anything put before it (a counter, a turn stamp, the archive lines), a REVEALS block, an empty record, a stamp not moved with `SeatObservation.VERSION`/`CACHE_VERSION` |
| turnchat | a loopback game with `TURN_CHAT=1`: every request a valid tool-call sequence, the turn's earlier decisions carried as their calls, results and reasoning; `eval/defect_analyzer.py` exits 0 | an earlier answer replayed as text, an invalid message sequence, a failed hard invariant |
| rules | a loopback game with `RULES_TOOL=1 MEMORY_TOOLS=1`: the `RulesTool` lookup runs end to end, the game stamps `rules_tool` provenance, every prompt carries the rules grammar, no result exceeds the page cap | no rules row, a missing stamp, an over-long page |
| lines | a written solution line (`eval/puzzles/hard/h_1.pzl`, its `[solution]`) played by the model seat on a `script:` spec (`ScriptBridge`) through `puzzle_baselines.py line`: it must solve with every line played; a copy with one pick misspelt must drift and exit 1 | a line that does not reach the acceptance state, or a line no option fits that is guessed into a solve (the misspelt copy still solves after its drift, so the stage reads the drift); h_1's result row without `harness_epoch` (pinned) or the six budget fields, or `bridge_down_decisions` not 0 |
| scoring | one open puzzle on the loopback model through `puzzle_solve.py`, scored as a pilot by `puzzle_score.py`; one mirror panel cell (random pilot) through `run_batch.py --panel --build` on this run's build (the path a paid game takes), scored by `panel_score.py` | a scorer refusal, a game whose class-load log does not show the harness loaded from this build, a version, condition, deck-pin or gate problem |
| jev | a `jev:` seat (`DecisionsBridge`) on the loopback Decisions server (`eval/fake_decisions_server.py --policy random --seed 7`, which answers `choice`, `noul` and `score` in the API's shapes and records each request whole): one open puzzle (forge-PP20) through `puzzle_solve.py` and one seed-42 game against the floor seat (`CONTEXT_PROFILE=v4-faithful`, a 3-minute cap); the decisions the bridge does not ask are counted with their reasons in the PASS line; the game runs with the probe recorder on (`JEV_PROBE_OUT`, `JevProbe`), whose rebuilt requests must equal the ones the seat sent and whose labels the choices it took | a request with a key, refused by the stub, or without a state or typed questions; fewer than 10 game requests or model decisions; an asked decision not answered by `answer`; a Forge-AI decision, `[TEXT-PARSE]`, a dead-bridge count; a `[JEV-NO-ANSWER]` from transport or a malformed answer; the bridge version missing from the game line or the puzzle row (pinned by literal); more lost decisions than unasked ones; `defect_analyzer.py` failing; probe rows not stamped `jev-probe-v1`, a probe request that differs from the one sent, or a label that is not the choice taken |
| gauntlet | the keyword gauntlet (`eval/keyword_gauntlet.sh`, `first` policy) on the run's own build, a fixed third of its decks (`GAUNTLET_STRIDE=3`: kw00, kw03, ..., kw27, ten fake-model games, each deck against the next deck's Forge AI; the whole gauntlet added 245 s to a 300 s full run on 4 cores, the third keeps it under 150 s and holds both decks with untested tries, kw06 and kw12; the whole gauntlet stays the separate command); the full tier, and the check tier when the gauntlet or its scan changes (the acceptance games had missed the untested plays' 1,740 failed payments, which the gauntlet showed) | `eval/gauntlet_scan.py` finding a defect: a Forge-AI choice, a failed tested payment or target, a crash, an unfinished game, an untested play failing twice in one mana state (or a game past the `UNTESTED_FAIL_CEILING` backstop); or fewer games scanned than the stride implies (ceil(decks / 3), from the deck list) |

Knobs: `STAGES="compile javatests"` selects stages; `OUT=` chooses the evidence dir;
`FORGE_HOME`, `JAVA_HOME`, `GAME_CAP_MS` as usual; `HARNESS_DEPS_FILE` reuses a saved
dependency classpath when Maven is unavailable.

## Re-pinning

`eval/harness_acceptance.expected` holds the canary outcomes and the ownership baseline.
Change a number only together with the commit that legitimately moved it, and say why in
that commit. Re-pinning to make a run pass is the failure mode this file exists to prevent.

The canary games are not the same on every OS: seed 42 plays to a different decision count on
Linux than on the reference Mac at the same commit (cause not found yet; JDK, CPU count, locale
and timezone are ruled out). A key prefixed with the lowercase `uname -s` (`linux.floor.decisions`)
wins over the plain key on that OS, and the plain keys are the Mac's. Pin an OS only from a run on
that OS, reproduced, with the same note a re-pin needs.

## What acceptance does not prove

- Strategic quality or fairness of play. The loopback fake model answers by a fixed
  policy (`eval/fake_model_server.py --policy`: pass, first, simulate, random, empty, garbage).
- Hidden-state noninterference beyond the fixtures in `SeatObservationTest` (see
  PLAYER-HARNESS.md gates G1/G2); the canary games run legacy profiles.
- Paid-model behaviour: no external endpoint is contacted. The loopback exemption in the
  egress gate is what makes the faketool stage possible without consent flags.
- Model ownership of every strategic decision: `[OWNERSHIP]` in the javatests line reports
  how many silent Forge-AI strategic hooks remain reachable (OWNERSHIP.md).
- Every mechanic in a full game. The javatests stage includes `KeywordSurfaceSweepTest` (each Forge keyword's
  plays reachable from the menu and played once), but the states between plays (combat, upkeep, death, end step)
  come only from games: run `bash eval/keyword_gauntlet.sh` after a passing acceptance run (28 zero-cost games;
  `eval/gauntlet_scan.py` exits non-zero on any harness defect).
- The wider sweep: random decks from Forge's whole card pool (about 29,800 eligible nonland cards against the
  keyword gauntlet's 564). `python3 eval/gauntlet_decks.py --forge $FORGE_HOME --seed S --decks 40 --out DIR`
  writes `fz00.txt`.. in the gauntlet's shape (20 distinct nonland cards twice, four of each basic) and
  `DIR/manifest.json` (the seed, the pool size, what was excluded, every deck's cards: rerunning with the same
  seed writes the same decks); `GAUNTLET_DECKS=DIR GAUNTLET_BUILD=<acceptance OUT> bash eval/keyword_gauntlet.sh
  <run> 4` plays each deck's seat against the next deck's Forge AI (`GAUNTLET_POLICY=random`, `GAUNTLET_SEED`
  as usual) and `eval/gauntlet_scan.py` reads it. Not an acceptance stage: a block of 40 games is a defect hunt,
  its findings go to the backlog.

## Recorded runs

The final run of each PR is in that PR's `## Evidence`. Runs recorded here before 2026-12-18 are in
[history/ACCEPTANCE-RUNS.md](history/ACCEPTANCE-RUNS.md).

- 2026-12-19, refactor/split-controller-file (LlmSpikeGui.java's nested types moved to their own files; no
  stamp moves, HARNESS_EPOCH stays: nothing the seat sees or does changes), on 1a48c0f3: full tier PASS, javatests
  1452/1452 and pytests 1827 (main's counts), canaries floor A/108/1828 and random A/55/365, commander seed 5 B/51
  and C/37. javap of every overlay class against main: identical but four widened `private` flags and the
  enum-switch map holders (one per top-level class; the pooled 60 entries equal).
- 2026-12-19, feat/seat-restrictions (board `makes:` note, observation-faithful-v51, answer-tool-v28), working
  tree on 5a318282: full tier FAIL, javatests 1418/1419: `theLegacyFaithfulStateAndGuideKeepTheirBytes` pinned
  v4-faithful's context_sha 865535b6645d, now 9124f2054104 (the observation version is in the profile's
  preimage). Re-pinned with a dated note; canaries floor A/108/1828 and random A/55/365 unchanged.
- 2026-12-22, data/puzzle-suites-v2 (harness-epoch-121: what a cost announces is the seat's), on 0bc7585b: full
  tier FAIL, 22 of 23 stages: pytests 2004 run, 1 error, `test_puzzle_twin` built `verify`'s arguments by hand and
  lacked its new `--write`; javatests 1837/1837, canaries floor A/108/1828 and random A/55/365, commander seed 5
  B/51 and C/37. Fixed in the test (479142cf). Earlier the same day on 9dfe54eb (the announced X alone) and on
  17271126: full tier PASS, 1821 and 1827 Java, 2002 and 2004 Python, the same pins.
- 2026-12-22, fix/effect-cast-costs (harness-epoch-122: effect casts, targets chosen at random, announced
  choices), on ba6c62c7: full tier FAIL, 22 of 23 stages: pytests 2008 run, 1 failure, `test_match_review` did not
  know the automatic row of a target drawn at random; javatests 1849/1849, canaries floor A/108/1828 and random
  A/55/365, commander seed 5 B/51 and C/37. The row is spelled `target(drawn)` and classed (15fe7686: full tier
  PASS, the same counts and pins; the build the v3 floors were measured on).
- 2026-12-22, fix/rl-identical-asks (no stamp moves), on a149e52f: full tier FAIL, javatests 1838/1839:
  `PuzzleJobsTest.everyMutableStaticIsPutBackOrNamedWithWhyItMayStay` did not name the bridge's two new statics.
  Named in 9b6ab125 (full tier PASS, 1839 Java, 2008 Python).
