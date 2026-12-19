# Splitting LlmSpikeGui.java without changing behaviour (plan, 2026-12-19)

Measured on wt-int3 HEAD. `forge-overlay/forge-gui-desktop/src/main/java/forge/spike/LlmSpikeGui.java` is 14,946 lines:
81 imports, a top-level package-private `interface LLMBridge` (lines 93-170) that is not nested at all, then
`public final class LlmSpikeGui` (193-14946). Of that class, 1,743 lines are its own fields and static methods (91
members, HARNESS_EPOCH at line 526) and the rest are nested types. Every nested type is `static` or an interface,
so none uses an outer instance. Text blocks: none. Non-blank nested lines without a 4-space indent: none.

## (a) Nested types

Outer-private used = outer `private` members of LlmSpikeGui the type uses. There are only 4 (CAPPED_GAMES,
buildPlayers, DECK_ENTRY, startGuiMatch) and no nested type uses any of them. "Widen" = `private` members of the
type that other code in the file uses (nestmates can read them today; a separate file cannot).

| type (lines) | size | kind | verdict | widen | `LlmSpikeGui.X` refs |
|---|---|---|---|---|---|
| PlayerControllerLLM 1073-12046 | 10,974 | static | move as is, 4 widened | saLabel, entityLabel, srcOf (used by PlayerControllerAiLogging), lookaheadEnabled (used by LLMBridgeFactory and main) | 947, in ~40 test files and LlmCostDecision, LlmSpikePuzzle, SeatObservation; `Class.forName("forge.spike.LlmSpikeGui$PlayerControllerLLM")` in LookaheadProbeTest:33 |
| OpenRouterBridge 13350-14061 (holds private OrResult) | 712 | static | move as is | none (routingRefusals, baseUrl are already package-private) | 150 |
| PlayerControllerAiLogging 12109-12535 + LobbyPlayerAiLogging 12538-12546 | 436 | static | move as is, as two files or one | none (it uses the 3 PCLLM statics above) | 7 |
| ContextProfile 832-1071 | 240 | static final | move as is | none (private constructors are only called inside it) | 48 |
| ModelCfg 12813-13029 | 217 | static final | move as is | none | 24 |
| LLMBridgeFactory 14065-14277 | 213 | static final | move as is | none (uses PCLLM.lookaheadEnabled) | 35 |
| WindowRecorder 14831-14945 | 115 | static final | move as is | none | 0 |
| top-level LLMBridge 93-170 | 78 | top-level interface | move to LLMBridge.java | none | 0 (never nested) |
| EvalLog 542-617 (+RowWriter) | 76 | static final | optional, small | none (writeFailed() is package-private) | 100 |
| LobbyPlayerLLM 12049-12067 | 19 | static | move with PCLLM (it calls its constructor) | none | few |
| ForkHook 622-625, ForkForcer 637-639 | 7 | interfaces | leave | - | - |

The widen list comes from a grep of `X.member` for each type's private members across the file, filtered by hand.
javac is the final word: a missed one fails compile, never silently.

## PlayerControllerLLM

10,974 lines, 74% of the file. Its static nested types are tiny (ManaSource 7, PlayOptions 15, TapTypeStep 5). About
3,650 of its lines are static members (25 `static final String` prompt constants, static helpers, 3 `static {}`
blocks), but they sit between instance methods that call them unqualified. Pulling them into a holder class would
need either qualified calls (a text change) or a static import, and a static import is shadowed by every inherited
PlayerControllerAi method of the same name. So: move the whole class as one unit (move 1) and do not split it.
A static-helper extraction from the new PlayerControllerLLM.java is a possible later, separate step, verified the
same way.

## (b) Ordered moves (each is one PR-sized step: compile, bytecode diff, full acceptance)

Run steps 2 to 7 first (small, few references) to prove the tooling. Then run step 1.
1. **PlayerControllerLLM + LobbyPlayerLLM -> PlayerControllerLLM.java, LobbyPlayerLLM.java**: -10,993 lines (plus their
   leading comment lines). Widen the 4 statics (drop `private` only). sed `LlmSpikeGui\.PlayerControllerLLM\b` ->
   `PlayerControllerLLM` in src/main and src/test (no such text appears inside a string literal; checked). Fix the
   Class.forName string in LookaheadProbeTest. A missed fix there is loud: ClassNotFoundException fails the test.
2. **OpenRouterBridge -> OpenRouterBridge.java**: -712. sed its 150 refs.
3. **PlayerControllerAiLogging + LobbyPlayerAiLogging**: -436 (needs step 1 first, or widen the 3 statics in place).
4. **ContextProfile**: -240. 5. **ModelCfg**: -217. 6. **LLMBridgeFactory**: -213.
7. **WindowRecorder**: -115. 8. **LLMBridge** (top-level, cut as is, no de-indent): -78. 9. optional **EvalLog**: -76.

## (c) Tooling (one script, e.g. `scripts/move_nested.py NAME START END`, run once per move)

- Cut lines START..END, plus the contiguous comment/javadoc lines right above START, out of LlmSpikeGui.java. New file
  = `package forge.spike;` + the full 81-line import block of LlmSpikeGui.java copied as is + `import static
  forge.spike.LlmSpikeGui.*;` + the slice with the first 4 spaces removed from each line. Add the `final` keyword nowhere
  and drop `static` from the class header only: a top-level class cannot be static. That header line is the one
  intended text edit.
  The static on-demand import lets the body keep its unqualified uses of outer fields, methods and sibling nested
  types. Java's scoping gives the same binding as before: inherited and own members still shadow outer ones. The only
  case where an import can win silently over a member type is a same-named single-type import or package class. I
  checked: no nested type name collides with an import or a forge.spike file. Unused imports are harmless. Optional:
  prune them later.
- Text check: `sed -n 'A,Bp' old.java | sed 's/^    //' > /tmp/slice; diff /tmp/slice <(tail -n +K New.java)`.
  K is the first body line. The only expected diff is the class header line (`static` removed).
- Bytecode check: this is the real proof. Compile old and new into two dirs with `javac --release 17` (the
  acceptance compile stage's classpath, `$OUT/classes`). For every class in forge/spike, run
  `javap -c -p -constants` and normalise with `sed -E 's/LlmSpikeGui\$//g; s/#[0-9]+(,#[0-9]+)?//g'`. Diff the old and
  new class sets after mapping `LlmSpikeGui$X.class` to `X.class`. Expected: identical, except LlmSpikeGui's own
  NestMembers/InnerClasses (not printed by -c) and the
  widened members' `private` flag. Line-number tables differ (not printed without -l). A byte-identical instruction
  stream means unchanged behaviour, canary pins and prompt text.
- Then: `STAGES="preflight classpath compile javatests" FORGE_HOME=/root/forge bash eval/harness_acceptance.sh`, then
  the full run: the seed-42 floor canary (A in 108) and the random canary (A in 55) must not move.

## (d) Files outside the moved Java that change with each move

- Test sources: the sed of `LlmSpikeGui.X` -> `X` (refs above), and LookaheadProbeTest's forName string (step 1).
- `eval/acceptance_tiers.py:85-90`: the full-tier rule names `SPIKE + "LlmSpikeGui.java"`. Add each new file
  (PlayerControllerLLM.java at least) to that rule, or it falls to a narrower tier.
- `.claude/rules/seat-prompts.md:8`: the paths list names LlmSpikeGui.java. Add PlayerControllerLLM.java.
- `eval/tests/test_experiments.py:451` SCANNED: line 519 fails for any spike file with `System.getenv` that is
  neither scanned nor in NOT_GAME_LINE. New files that read env: PlayerControllerLLM (9 reads), OpenRouterBridge (11),
  LLMBridgeFactory (7), ModelCfg (2), WindowRecorder (2), ContextProfile (1), EvalLog (1). Add them to SCANNED (the scan
  concatenates the files, so the result is unchanged).
- Python tests that read LlmSpikeGui.java text and must read the new file instead:
  test_rules_probe.py:767 (`+ pr.cost`, line 11039, PCLLM); test_match_review.py:368 (ENGINE_FILTER_REGEX, 7856,
  PCLLM); test_puzzle_solve.py:750 (QUANTIZATIONS, 13372, OpenRouterBridge) and :842 (`t.put(key, uniform)`, 12928,
  ModelCfg); test_mtg_env.py:442 (menu fragments: grep which ones it reads from LlmSpikeGui.java, since several are
  in AnswerTool). test_experiments.py:45/516 read the game-line writer and stamp (top-level, these stay).
- Unchanged: eval/versions.py (HARNESS_EPOCH stays at LlmSpikeGui.java:526, and no other stamp lives in a moved
  type); harness_acceptance.sh (checks `LlmSpikeGui.class` exists and loads, which stays true); run_batch.py
  (class-load check on forge.spike); engine-patches (comments only).
- Version stamps: no HARNESS_EPOCH bump, because nothing the seat sees or does changes (say so in ACCEPTANCE.md). The
  benchmark overlay sha (eval/benchmark_version.py) moves as it does for any overlay edit.
- Docs: CLAUDE.md "Where things are" (`LlmSpikeGui.java`: `PlayerControllerLLM` (every hook) becomes
  `PlayerControllerLLM.java`), ARCHITECTURE.md's file map, .claude/skills/defect-hunt and defect-fix
  (they name the file), docs/harness/controller-inventory.tsv column 2
  (`forge.spike.LlmSpikeGui$PlayerControllerLLM`: a doc; ControllerOwnershipTest uses controller-ownership.tsv and
  the short name "LLM", so it is unaffected). The `LlmSpikeGui.java:NNNN` cites in eval/research/*.md and
  docs/eval/CONCURRENCY.md are dated notes and can stay. eval/harness_env/tasks-v0.json lists the path as task data:
  leave it, since it is a frozen task set.

## (e) Total

Moves 1-8 take 12,985 lines out of the file (with EvalLog and the comment headers, about 13,100). LlmSpikeGui.java
keeps about 1,960: package line, imports, ForkHook/ForkForcer, EvalLog if not moved, and the 1,743 lines of
top-level fields and static helpers (HARNESS_EPOCH, envOverride, seatFor, jsonEscape, buildPlayers, main, the
game-line writer). Afterwards the largest file is PlayerControllerLLM.java (~11,000). A worker who needs one hook
still reads it in pieces, but no longer pages through the bridge, factory, config and recorder code to get there.
