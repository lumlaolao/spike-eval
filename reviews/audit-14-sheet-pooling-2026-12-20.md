# Audit 14 (read-only, 2026-12-20): what the review sheet and the pooling check do not catch

Read at fix/scoring-truth 1a947458; inputs were built and the scripts run on them (scratch audit14/).

## Not caught
1. `attackers(refused twice)->none` (tier auto; PlayerControllerLLM.java:2988): match_review "other", not on the
   sheet; defect_analyzer only "fallback count"; gauntlet_scan silent.
2. Hook exceptions `X(err:<Class>)->...` (PCL:9689; LlmCostDecision:576): the sheet's LOST regex accepts only a
   bare `(err)` (match_review.py:64); defect_analyzer catches them; gauntlet_scan does not.
3. `play(render-failed)->PASS` (PCL:9699): match_review "other"; defect_analyzer catches it.
4. `play(no-budget)->PASS` with castable plays (PCL:4129-4137): no window row; "other".
5. `pay_with(1 of 2 named sources dropped)->engine payment for the rest` (PCL:5906): nothing flags it; the game
   fields pay_with_dropped_a/_b are read by no script.
6. LostSpellingTest is one-directional (test_match_review.py:460-465) and its regex misses spellings assembled at
   runtime (`"(" + why + ")->"`), which is how 1-5 got past it.
7. A text parse or an AI fallback on a seat other than the last: gauntlet_scan reads only `tally[-1]`
   (gauntlet_scan.py:116, 142); match_review and defect_analyzer have no TEXT-PARSE or TALLY pattern at all.
8. Log lines no script flags: `[ROUTER] attackers: refused by the engine` (PCL:2977), `paid but has no legal
   target -> the stack refused it` (5591), `[BLOCK-INVALID] the second block set was not legal either` (3739),
   `[BRIDGE x] the state did not render: not asked` (9495), `[ROUTER] pay_with: dropped` (5912), `a play that
   failed twice in this window is not offered again` (4041; also a legal play hidden by a rule).
9. tool_audit: "(preview unavailable: ...)" counts as `empty`; "tool budget exhausted; a call written as text was
   not run" as `exhausted`; "unknown MEMORY command" as bad-args; tool names are not checked.
10. Dead game fields: declared_error, circuit_breaker_trips_a/_b, menu_unpayable_a/_b, untested_*_a/_b, stack_top,
    shadow_choice, tools_version.

## Caught
tier ai; (unparsed) (lost) (short) (bridge-down) (context-limit); cost answers lost to "cancel play" as LOST;
turn-cap; loop-guard; castable windows; a yield in the seat's own main phase; circuit breaker, FAILED to pay,
FALLBACK->AI, Exception; swallowed sites; `controlled`; gauntlet answer_via lost.

## Pooling gaps
Pooled with no refusal: plan_a/plan_b/deck_sha (MATCHUP_FIELDS are excluded, rating.py:89-94; matchup keys on the
deck NAME only, :236): DECKLIST=0 against 1, PLAN_SIDECAR, or an edited deck file under one name pool silently.
prompt_cache and openrouter_provider_sort, on purpose. OPENROUTER_IDLE_MS is not recorded at all.
Refused, as they should be: reasoning_effort, one_tier, n_players and every PROVENANCE field (epoch, observation,
answer tool, native tools, memory tools, lookahead, rules tool, turn chat, context profile, context_sha, format,
multi-opponent), and `match`.
