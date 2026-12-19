# spike-eval: LLM agents playing Magic: The Gathering on the Forge engine

A model plays full Magic games in the real Forge engine; `PlayerControllerLLM` routes every decision to the model and
the engine validates every option. The goal is a **benchmark** (STR-AI, STR-HELDOUT, PUZ: `docs/eval/SCORING.md`).
Read on demand, by section: `docs/harness/ARCHITECTURE.md` (`grep -n '^## '`), `docs/STANDARDS.md` sections 1-2 before
a PR, `docs/harness/WORK-PLAN.md` when choosing work. Path rules load from `.claude/rules/`.

## The one rule that matters
**`forge-overlay/` is the source of truth.** Never edit the Forge checkout (`$FORGE_HOME`, `/root/forge` in the cloud):
edit the overlay and run acceptance, which compiles your worktree itself (no `install.sh`, no `mvn`, no lock; those
are for the GUI, `play-vs-llm.sh` and one checkstyle build per landing). Engine changes are diffs in
`engine-patches/` marked `HARNESS PATCH` (`docs/harness/ENGINE-PATCHES.md`); the checkout is pinned (`FORGE_COMMIT`).

## Owner rules (non-negotiable)
- **Game model: GPT-6 Luna** (`openrouter:openai/gpt-6-luna`) for every seat and tier unless the owner names another.
  Never Opus. The `claude-cli:` lane is local development only, with `CLAUDE_CLI_SEAT=1`, never in a score.
- **Egress:** an `openrouter:` spec sends the game state out; the factory refuses without `OPENROUTER_ALLOW_EGRESS=1`,
  which is the user's to set, never yours. Loopback (fake-model) runs need none.
- **Every decision is a tool call** (`answer`; `set_plan` for the plan); zero text parsing (`[TEXT-PARSE]` fails
  acceptance). Lookups are native function calls (`NativeTools.java`, mirrored in `eval/tooluse/tools.json`).
- **Never fall back to Forge's AI** for a choice the seat owns (`[TALLY] ... ai=0`); a legal action is never hidden
  (except the exploratory `PROPOSE_ACTIONS` arm); no heuristic decides for the model.
- **Paid runs:** say the cost first (about $0.09 and 18 minutes a Luna game: mean $0.094 (median $0.067, range $0.02
  to $0.38), measured on 32 games; the `game-loop` skill has the detail) and always pass `run_batch.py --budget-usd`.
- **Merging:** once a PR's acceptance run and review are recorded, merge it; do not ask (standing permission, owner,
  2026-12-19). `main` takes only a pull request's commits: with no GitHub API, a helper session opens the PR and you
  push the merge commit (`docs/STANDARDS.md` section 1).

## Commands
Set `FORGE_HOME=/root/forge` in the cloud (the session's own value may be the unexpanded `$HOME/forge`).
```bash
FORGE_HOME=/root/forge bash eval/harness_acceptance.sh             # TIER=check (default): build, fast tests, canaries
TIER=full FORGE_HOME=/root/forge bash eval/harness_acceptance.sh   # every stage and test (scored runs, gate changes)
python3 eval/tests/test_<name>.py                                  # one Python test file
FORGE_HOME=/root/forge bash eval/keyword_gauntlet.sh               # free fake-model games over 564 cards
```
Zero-model canaries: seed 42 floor mirror wins A in 108 turns, random mirror A in 55 (Linux pins). Before trusting a
green gate, say what would have made it fail.

## Where things are
- `forge-overlay/.../spike/`: `PlayerControllerLLM.java` (every hook), `SeatObservation.java`, `AnswerTool.java`,
  `NativeTools.java`, `PlayerLookahead.java`, `OpenRouterBridge.java`; `LlmSpikeGui.java` (the game line, `main`);
  `LlmSpikeHeadless.java` plays a game headless.
- `eval/`: `run_batch.py`, the scorers (`aggregate.py`, `panel_score.py`, `puzzles/puzzle_score.py`), the review sheet
  (`match_review.py`, `tool_audit.py`, `plan_audit.py`, `defect_analyzer.py`, `cost_report.py`).
- `docs/harness/SETTINGS.md` (env vars), `docs/harness/ACCEPTANCE.md` (stages, tiers), `docs/harness/VERSIONS.md`.
- Root: `setup.sh`, `play-vs-llm.sh`; game launchers `run-llm-headless.sh` / `run-llm-spike.sh` in `forge-overlay/`.

## Skills and the gate
`pr-format` before every commit, PR and merge; `review` on every PR that touches code; `game-loop` whenever a game is
played; `harness-audit` whenever game logs are reviewed; `defect-hunt` / `defect-fix` for the defect backlog. A change
to how the harness works updates ARCHITECTURE.md and the version stamp that covers it (`python3 eval/versions.py
--write`). Commit lines stay at 100 characters; model specs never go in commits or PRs. Land through a PR and
`scripts/pr_merge.sh` (`docs/STANDARDS.md` section 1). Once per clone: `bash scripts/install_hooks.sh`.
