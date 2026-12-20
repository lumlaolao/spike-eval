# Audit 12 (read-only, 2026-12-20): where the tokens and requests of a decision go

Measured on the free fake-model game of the fix/completeness final acceptance (seed 42, seat A Grixis Reanimator:
part-cacheorder = v5-cache, part-answertool/part-turnchat = v4-faithful). Tokens are chars/4. System prompt and
tool bodies are not logged (tool sizes from eval/tooluse/*.json).

## Measurements
- User message: median 18,516 ch (~4.6k tok), p90 27,832 (~7.0k). Largest parts: the record (13.6k median: events
  12.6k, private reveals 6.4k, card texts 3.4k of the final 24.3k), the state (~4.2k), the tools (10.2k ch, cached;
  the answer tool is 5,371).
- Cache: v5-cache shares 72.3% of the message with the previous request (re-sent median 4,739 ch). v4-faithful, the
  run_batch.py default, shares 0.3%: line 2 of every message, "This decision is saved as archive entry M<n>"
  (ContextMemory.java:277, 290), changes each time.
- Requests: 97 decisions, 82 reached the model, 15 settled as the only legal answer, 0 single-outcome asks reached
  the model. play 31, attackers 15, target 8, discard 5, cards-for-effect 4, others fewer. Every target ask (8/8)
  followed a play ask. 366 windows skipped as nothing usable; 31 asked, all with 2+ options. yield never used by
  the fake model; no play ask mentions it outside the schema.
- Output: max_tokens 32000 on every request; one effort for every ask type under ONE_TIER.
- Turn chat (off by default): 1.73M total ch against 1.45M.
- Harness time between requests: median 72 ms, p90 465 ms.

## Changes that lose nothing (the auditor's judgment)
1. Make v5-cache the paid default (run_batch.py:95): about 3.3k tokens a request move from uncached to cached,
   roughly 330k a game. A NEW CONDITION: v4 results are not comparable. Owner decision (the paid cache-order block).
2. Reorder the v5 state from most to least stable (SeatObservation.renderCacheOrdered): mean 852 ch a request into
   the cache (median 159).
3. Drop the archive's "Earlier reveal" lines already in the record (ContextMemory.java:296-300): mean 294 ch.
4. Log one reveal once (it is written up to three times): about 1.3k ch a request.
5. An optional `targets` field on the play answer (PCL:4344, target ask 5063-5081): 8 of 82 requests avoided.
6. AnswerTool.instructions() (~1.9k ch) restates the schema's field list: say it once.
7. Keep `tools` byte-identical across ask types (PCL:847 `if (s.repeat)` would break the cache if per-ask).
8. One line about `yield` on non-main play asks (5 of 31 here were upkeep or draw).

## Trade-offs for the owner (not recommended here)
Lower reasoning effort for attackers, targets and 2-option asks; opponent card texts only on inspect; cutting the
record beyond N turns; the PROPOSE_ACTIONS menu; a default yield.

## Not measured
System prompt size; harness time per step; Luna's ask mix, yield use and reasoning tokens; the provider's real
cached and billed tokens.
