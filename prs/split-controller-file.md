refactor(overlay): the controller file is split into thirteen files with identical bytecode

## What

`LlmSpikeGui.java` was 15,249 lines. Its nested types now live in their own files in the same package, and nothing
else changed: `PlayerControllerLLM.java` (11,130 lines: every decision hook, the prompts, the menu builder),
`OpenRouterBridge.java` (733), `PlayerControllerAiLogging.java` (497), `ContextProfile.java` (275), `ModelCfg.java`
(252), `LLMBridgeFactory.java` (221), `MatchMemory.java` (191), `WindowRecorder.java` (135), `LLMBridge.java` (88),
`EvalLog.java` (81), `LobbyPlayerLLM.java` (34), `LobbyPlayerAiLogging.java` (16). `LlmSpikeGui.java` keeps 1,710
lines: the launch, the game line and the shared helpers.

The only edits to code are the ones a move needs: four static helpers of the controller lose `private`, the class
headers lose `static`, qualified references lose their `LlmSpikeGui.` prefix, and one `Class.forName` string and one
test's shadowed names are corrected. The acceptance tiers, the path rules, the tests that read a table from the
source text, and the documents name the new files. The request builder (`OpenRouterBridge.java`) keeps the full
tier it had inside the big file. Also: the merging rule in CLAUDE.md and STANDARDS section 1 now says how a merge
is done from a session with no GitHub API access.

## Why

Reading code was 30% of all agent cost on 17-18 Dec, and every agent that touched a bridge, the model config or
the game line paged through one 15,000-line file to find it. The file map in ARCHITECTURE.md could not point at
a file smaller than the whole harness.

## Evidence

- acceptance @ 9a6b41a4: OUT=evidence/split 22/22 stages PASS, 1452 Java, 1827 Python
  (TIER=full; the same test counts as main; summary.txt, head.txt and tier.txt are on the branch notes/session)
- every pin unchanged: seed 42 floor A/108/1828, random A/55/365; commander seed 5 B/51 and C/37
- bytecode: `javap -c -p -constants` of every class before and after, with nested-class names normalised: 300
  pairs compared, 299 identical. The one that differs is `PlayerControllerLLM`, in the four `private` flags only.
  javac's hidden enum-switch helper classes are regrouped per file with the same 60 table entries
  (evidence/split/bytecode-compare.txt)
- every moved body equals main's slice de-indented by four spaces, apart from the header line and those four lines

## Provenance

none (no stamp moved; nothing the seat is shown or asked changes; the overlay hash changes as for any overlay edit)

## Review

- review @ 9a6b41a4: CLEAN by the author's session; the Java is covered by the bytecode comparison above, and the
  remaining diff is path lists, tier rules, tests re-pointed at the new files, and documents

## Not done

- `PlayerControllerLLM.java` is still 11,130 lines. Splitting it by concern (menu, payment, targeting, repeat) is a
  design step; its static helpers sit between the instance methods that call them unqualified.
- Dated notes that cite `LlmSpikeGui.java:NNNN` (eval/research, docs/eval) are left as written.

🤖 Generated with [Claude Code](https://claude.com/claude-code)

https://claude.ai/code/session_01J4VWxRtivDTJUgT4tiWgHz
