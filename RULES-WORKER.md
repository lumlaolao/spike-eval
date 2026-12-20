# Rules for a worker on the harness (read once; your brief names the task)

Project: an LLM plays Magic on the Forge rules engine. Java harness: forge-overlay/forge-gui-desktop/src/{main,test}/
java/forge/spike/ (the controller `PlayerControllerLLM` is a nested class of LlmSpikeGui.java, 14,000 lines). Python
launchers and scorers: eval/. The pinned engine source is /root/forge (read-only: never edit, never build it).

## Cost of a call
Every tool call re-reads your whole context. Batch reads into one command (`grep -n` first, then several
`sed -n a,bp`), keep outputs short (`cut -c1-200`, `head`), never print a whole file, never read a range twice.
Never wait more than 240 s in one call: start a long run with `nohup ... > log 2>&1 &` and check twice, 200 s apart.
Stay inside the call budget your brief gives; when it is nearly spent, commit what is finished and report the rest.

## Commands
- E: `env -u OPENROUTER_ALLOW_EGRESS -u OPENROUTER_API_KEY FORGE_HOME=/root/forge`
- Compile only (about 60 s): `$E STAGES="classpath compile" OUT=<scratch>/c1 bash eval/harness_acceptance.sh`
  (errors: `grep -n "error:" -A2 <scratch>/c1/javac.log | head -30`).
- One Java test class after a compile: `cd /root/forge/forge-gui-desktop && java -cp
  "<scratch>/c1/classes:$(cat <scratch>/c1/classpath.txt)" org.testng.TestNG -d <scratch>/testng -testclass
  forge.spike.<Class> 2>&1 | tail -15` (`-d` keeps TestNG's files out of the checkout; `git -C /root/forge status
  --short` must stay empty).
- One Python test file: `python3 eval/tests/test_<name>.py`.
- Acceptance: `$E OUT=<scratch>/acc bash eval/harness_acceptance.sh` (the check tier, about 90 s, or more when the
  path rules add stages; LlmSpikeGui.java changes make it the full tier, about 300 s). It ends
  `HARNESS ACCEPTANCE: PASS|FAIL`; stage lines are in OUT/summary.txt. `TIER=full` forces everything.
- Never: install.sh, mvn, a paid game, `OPENROUTER_ALLOW_EGRESS`, git push (unless your brief asks for a plain push of your own branch), a PR, a file outside your worktree and
  your scratch directory.

## Owner rules (non-negotiable)
- Every choice a player makes is the model's. Forge's AI never answers for the seat. A legal action is never hidden.
  No heuristic decides for the model. A failure takes a fixed legal option and is logged.
- The zero-model canaries are pinned: seed 42 floor A/108/1828 and random A/55/365. The floor arm never builds the
  play menu; the random arm picks uniformly among numbered options. A change must not move a pin unless your brief
  says it may; if one moves unexpectedly, stop and report (do not re-pin).
- No model ask while pricing: a hook reached from a snapshot build or an affordability test returns a fixed answer
  (`PRICING_FOR_SNAPSHOT`).
- JSONL fields are additive only. What the model is shown or asked is versioned: if your change alters it, bump the
  stamp your brief names (and run `python3 eval/versions.py --write`), and update the section of
  docs/harness/ARCHITECTURE.md that describes it (`grep -n` for the method or section; a few sentences).
- Write the test first, see it FAIL for the right reason (a compile error is not a red run), then fix.

## Commits (a hook checks the format)
`git add` files by name. Subject `type(scope): what is now true`, type one of feat fix perf eval test docs refactor
chore build, at most 100 characters. Blank line. Body lines at most 100 characters: why, what was measured, what was
seen red. Then exactly these two lines:
Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>
Claude-Session: https://claude.ai/code/session_01J4VWxRtivDTJUgT4tiWgHz
Never a model spec such as `openrouter:...` in a commit message.

## Report (at most 25 lines)
Commit shas; what changed; each test with "red then green"; what you ran and its result (name the acceptance OUT);
what is left and why; your tool-call count.
- NEVER rewrite pushed history: no `git push --force` or `--force-with-lease`, no amend or rebase of a commit that
  is already on origin, even on a branch only you use and even to tidy a commit message or split a commit. If a
  pushed commit is untidy, leave it and say so in your report (a worker did this on 2026-12-20; the owner's rule
  forbids it).
