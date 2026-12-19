# Where the usage went, and the rules that fixed it (measured 17-19 Dec 2026 from the session transcripts)

Unit: input-token equivalents (input 1, cache write 1.25, cache read 0.1, output 5).

## 17-18 Dec: 83M for 13 agents (the orchestrator itself: 4.9M)
| Activity | Share |
|---|---|
| Reading code | 30% |
| Acceptance, build, gauntlet: launch, wait, poll | 21% |
| Docs | 15% |
| Commits, PR text, version stamps | 15% |
| Running single tests | 10% |
| Editing code | 7% |

Causes: (1) contexts of 250k to 775k re-read on every call (`autoCompactWindow` is 1,000,000 in
~/.claude/settings.json); (2) waits over 5 minutes expire a subagent's cache and re-buy the context (20% of
everything); (3) install.sh + mvn + a lock before every acceptance, none of it needed; (4) every general-purpose
agent starts at 77k tokens of tool and skill definitions (an agent with two tools starts at 17k).

## Evening of 18 Dec under the rules below: 1.48M for five agents
Review 0.68M, re-review 0.15M, a fix with five tests 0.25M, a review 0.19M, census part 2 (88 catches, two full
acceptance runs, a gauntlet) 0.21M. The first census had cost 12.1M.

## Rules for every worker
1. One task per worker, about 100 tool calls, then hand back. Never a second task in the same context.
2. Use the `lean-worker` agent type when it is loaded (/home/user/.claude/agents/lean-worker.md, read at session
   start); else general-purpose with the same brief.
3. Acceptance alone: `env -u OPENROUTER_ALLOW_EGRESS -u OPENROUTER_API_KEY FORGE_HOME=/root/forge bash
   eval/harness_acceptance.sh`. No install.sh, no mvn, no lock. Check tier about 90 s; `TIER=full` about 300 s, once,
   on the final head (the path rules make it full by themselves when the change needs it).
4. Never wait more than 240 s in one call. Start long runs in the background and check twice.
5. Batch reads into one command; short outputs; never print a whole file; run the one test you changed.
6. The brief names the files, the commands, the commit format and the report format. One commit per finished step.
7. Reviews: one per landing, told which diffs to read, with a call budget and a line limit.
8. Notes live on the branch `notes/session` (worktree /home/user/notes): commit and push every change. A container
   reset loses everything that is not pushed.

## 19 Dec: five more agents, about 0.76M tokens in total (raw subagent tokens, not weighted)
Context-limit fixes 194k (79 calls), its review 141k (29), the review's fixes 120k (29), the re-review 106k (9).
A general-purpose agent with a tight brief stays under 200k; the lean type would start 60k lower per call.
