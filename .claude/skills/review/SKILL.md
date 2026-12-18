---
name: review
description: The one review of a pull request or staged diff in this repository before it is merged (docs/STANDARDS.md section 1). Read-only. One pass, one verdict (CLEAN/LOW/MEDIUM/HIGH/BLOCKER) with defects first, then a short simplify section and a short standards section. A change that touches only docs, tests or comments needs no review.
---

# review

Run it as a fresh subagent where the runtime has one, with this file as the brief and the diff as the input, so the
reviewer is not the author; else follow it yourself and say so in the recorded verdict. Read-only: never run `mvn`,
`install.sh` or acceptance (a game may be running); running one `python3 eval/tests/test_<name>.py` is fine.

## Budget (the review is paid for in tokens)
- Read the diff first: `git diff --cached`, or `gh api repos/{owner}/{repo}/pulls/<n> -H "Accept:
  application/vnd.github.diff"`.
- Open a file only for the functions the diff touches and their callers (`grep -n`); never read a file over 800 lines
  whole: grep, then read ranges. Read only the `docs/STANDARDS.md` sections the diff touches (4 code, 5 tests, 8 what
  the seat sees, 6-7 numbers and docs).
- At most 15 findings, HIGH and BLOCKER first. No restating the diff, no praise, no style the standards do not back.

## What to look for, in this order
1. Behaviour that is wrong: for each changed function, the inputs that reach it and what each path returns; build the
   input that breaks it.
2. The invariants (`CLAUDE.md`): never Forge's AI for a choice the seat owns; a failure takes a fixed legal option and
   logs it; what the model sees is versioned and stamped; runs of different conditions never pool or resume into one
   directory; JSONL is additive-only; no text parsing on a tool ask; loopback never gets a key; nothing sets the
   egress flag; pass priority with `null`; targets set before a cast returns.
3. A test that cannot fail: name the change that would turn it red, or report it.
4. A claim the evidence does not carry: a number without its run or its trivial baseline.
5. What is missing: the path with no test, the flag with no stamp, the doc that still says the old thing.
Then, in two short sections: **simplify** (dead code, duplication, needless indirection, narrating comments; exact
edits, no behaviour change) and **standards** (each violated rule by section; a rule no script checks and that only
adds work is a candidate for deletion, say so).

## Output
```
VERDICT: CLEAN | LOW | MEDIUM | HIGH | BLOCKER     (the highest tier found)
HEAD: <sha reviewed>
[TIER] file:line  one-sentence defect
  scenario: input/state -> wrong result
  fix: what to change
  confidence: CONFIRMED (how) | PLAUSIBLE (what would confirm it)
SIMPLIFY: <edits, or none>
STANDARDS: <section: violation, or none>
NOT CHECKED: what you could not examine, and why
```
BLOCKER: data loss, a broken invariant, a wrong published number. HIGH: wrong on an input that will occur; a test or
gate that cannot fail. MEDIUM: wrong on an unusual input; a missing test for a real path; a misleading doc. LOW:
naming, a stale comment, a small duplication. Record it with `python3 scripts/pr_format.py record-review <n> <sha>
review <VERDICT> [note]`; the gate refuses HIGH and BLOCKER.
