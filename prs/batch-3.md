perf(seat): requests repeat more of the last one, and the sheet shows what it used to miss

## What

Audits 12 to 14 measured where a decision's tokens go, checked the request prefix against stored paid calls, and
ran the review sheet on rows built the way the harness writes them. Every change has a test seen red first.

Request cost (nothing the model could read is removed: each cut is of text present elsewhere in the same request):
- **The cache-ordered state runs from most to least stable** and opens with a fixed line, "THE GAME NOW:". After a
  land is played the part of the state identical to the previous request grows from 92 to 914 of 1,473
  characters; the set of lines is unchanged (cache-v4, the v5-cache arm only).
- **A reveal is written once in the record** (it was written up to three times), and an archive line that repeats
  a reveal the record of the same request still holds is dropped.
- The faithful answer instructions no longer restate the schema's field list. A play ask outside the seat's main
  phases says in one line what `yield` does.
- The default context profile is unchanged (owner decision).

What the seat reads and is asked:
- **The first attackers ask states the attack requirements, restrictions, goad and limits that apply**, and says
  "attacking with none is not legal here" when the engine would refuse an empty attack. It used to say "you may
  attack with none" to a creature that attacks each combat if able; the model learned the rule from the refusal.
- **Simulate names the cost the copy's engine AI declined** instead of "could not pay" for a play the menu had
  tested as payable (Braided Net's craft: Forge's AI will not exile a three-mana artifact).
- **The seat's known top of its own library is forgotten on events, not kept by matching names.** After an
  opponent's unseen reorder (fateseal) the line named the card the opponent left on top; a shuffle made while
  another player controls the seat's turn did not clear it. The cards the seat scried to the bottom stay at the
  bottom of the simulate copy (39 of 150 simulated draws drew one before), under the same event rules.
- A card exiled face down from a library or a hand leaves a history line with a count and no name, placed after
  the spell that caused it; none when the seat may look at the card.

The review sheet and pooling (Python):
- match_review shows as LOST a decision ended by two refusals or by an exception, as TAKEN a model seat's window
  passed unasked (state not rendered, budget spent) and a dropped `pay_with` source, and prints UNCLASSIFIED for a
  reason it does not know. The Java-to-Python spelling pin is two-way and reads reason values from the Java
  source, runtime-assembled ones included.
- gauntlet_scan reads every seat's tally; five more log lines are flagged. tool_audit has FAILED, text-call and
  REFUSED classes. Game fields nobody read are printed when non-zero.
- Games of one matchup whose deck contents or deck-list setting differ are not pooled.

Harness epoch 116; observation v55; answer tool v34; evidence-tools v9; lookahead-preview v23; cache-v4.

## Why

The owner's goals: cheaper and faster paid games with nothing hidden and no heuristic deciding; and a sheet that
shows every harness failure. Audits and reviews are on the notes branch (`reviews/audit-12-*` to `audit-14-*`).

## Evidence

- acceptance @ HEAD_SHA: OUT=evidence/batch-3 23/23 stages PASS, JAVA_N Java, PY_N Python
- every pin unchanged: seed 42 floor A/108/1828, random A/55/365; commander seed 5 B/51 and C/37
- the keyword gauntlet, three arms of 29 games: KW_LINE
- the sweep, 8 blocks of 40 decks (seeds fz1 to fz8), random then first-option policy, 640 games: defect lines
  SWEEP_LINE
- puzzle lines replayed at epoch 116: REPLAY_LINE
- the new sheet run over 761 existing free-game folders: UNCLASSIFIED 0; the canary games' TAKEN counts as before;
  the two real findings it surfaced are the attack ask and the simulate note fixed here
- stored paid calls (ten Luna calls, epoch 64): tools and system were cached every time (5,342 tokens), 79% of
  prompt tokens overall; only the default profile's user message misses

## Provenance

`HARNESS_EPOCH` 115 to 116; observation-faithful v54 to v55 (the v4-faithful `context_sha` is re-pinned);
answer-tool v33 to v34; evidence-tools v8 to v9; lookahead-preview v22 to v23; cache-v2 to cache-v4 (v3 is the
order without the mark, never landed alone). No JSONL field is renamed or removed.

## Review

- request cost: review @ 184709ff, HIGH (eval/prefix_stability.py took the record's end from a header the new
  order moved) and two MEDIUM (stale reveal ids; the yield line overstated yield); fixed in 5dece6c2..f46c2b76
- the sheet: review ran it over 761 folders and found false alarms (floor-arm passes as TAKEN, random-arm picks
  as UNCLASSIFIED); fixed in 001912ae..46e4b08c
- library order: review found two BLOCKERs (records kept by name matching let the copy pin a real hidden card);
  the opponent-top knowledge is reverted and the rest is event-based; a second review found one more (the
  controlled-turn shuffle), fixed in 40cce964
- the stamps commit 0a3460a2 was read by the author's session only

## Not done

- Owner decisions, not changed: the cache-ordered profile as the default (about $0.02-0.03 a game by the stored
  calls' sizes); an optional `targets` field on the play answer (about one request in ten in the measured game).
- A looked-at top of an opponent's library is not kept in the simulate copy (knowledge lost, nothing leaked);
  London mulligan bottoms and a tutored top card are not recorded as known.
- The paid effect of every cost change is unmeasured: no paid game was played.

---
🤖 Generated with [Claude Code](https://claude.com/claude-code)

https://claude.ai/code/session_01J4VWxRtivDTJUgT4tiWgHz
