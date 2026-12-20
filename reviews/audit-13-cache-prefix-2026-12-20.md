# Audit 13 (read-only, 2026-12-20): is the request prefix stable, and what did paid games get from the cache

Read at perf/request-cost f46c2b76. Real rows: only the ten paid Luna calls kept in eval/testdata/demo/g33-*.jsonl
(harness epoch 64, v4-faithful); the result branches hold no Luna game rows with cached tokens.

## What the code sends
- The tools array is the same on every request of a game by default: `Ask.definitions()` (AnswerTool.java
  1509-1519) sends constants built once; the per-decision schema (definition(Spec), 764, 847-863) is only the
  opt-in arm ANSWER_SCHEMA=per-decision. Lookups come first, set once per seat; budgets are said in tool results.
- The system message is set once per game (PlayerControllerLLM 7192); no turn, counter or plan in it.
- `provider` is {"sort":"latency","require_parameters":true} (OpenRouterBridge 432-437): no provider pin, no
  prompt_cache_key; cache_control only for anthropic/ models.
- First changing byte: v4-faithful, about 45 characters into the user message ("This decision is saved as archive
  entry M<id>", ContextMemory 282); v5-cache, where new events are appended to the record. Later rounds of one ask
  share everything up to the previous round under both.

## What paid games got (g33 excerpt, ten calls, all on one provider)
cached / prompt 60,839 / 77,388 = 79%. Round 0 of each decision: cached is exactly 5,342 tokens every time (the
tools and system), prompts 6,355 to 12,917. Rounds 1-2: 88 to 95%. So tools and system are cached and stable; the
break is right after them, at the archive line.

## What breaks the cache, in order of cost
1. v4's round-0 user message (887 to 7,449 tokens a decision, re-billed each time).
2. Provider switching: possible (nothing pins one), not seen.
3. Cache expiry between slow decisions: not measurable (rows have no wall-clock time).
4. The tools array: not a cause by default.

## Sizes and prices
Tools about 4.5-5K tokens; tools plus system 5,342 at epoch 64. Luna: $0.10/M uncached input, $0.01/M cached.
Estimate for a game of about 150 asks: caching about 70% of v4's round-0 message (1.5-2K tokens an ask) saves about
$0.02-0.03 a game; the per-decision schema arm would cost about $0.07 a game more.

## Not measured
Asks per game and whole-game cached shares for Luna; gaps between requests; provider switches; any v5 paid data.
