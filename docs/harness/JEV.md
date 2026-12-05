# Jev: how to run each lane, what it costs, and the paid measurement plan

TypeSafe's Jev 1.14 is a decision model served only on OpenRouter's Decisions API. A `jev:` seat
(`DecisionsBridge.java`) turns each decision into typed questions and Jev's typed answer into the harness's own
`answer` call. How it asks is in `ARCHITECTURE.md` section 9 ("The Decisions bridge"); what it cannot be asked is in
`MODEL-LIMITS.md`. This page is the operator's guide. Everything here was built and tested with no model call, against
the loopback Decisions server (`eval/fake_decisions_server.py`). A paid run needs the owner's egress consent
(`OPENROUTER_ALLOW_EGRESS=1`) and a budget.

## The lanes

| Lane | How to select it | Stamp (`decisions_bridge_version`) | Score? |
|---|---|---|---|
| Jev, as first run | `JEV_VARIANT=v3` | `decisions-bridge-v3` | yes, its own condition |
| Jev asked properly (the default) | nothing (`JEV_VARIANT=v4`) | `decisions-bridge-v4` | yes |
| Pass versus play, fan-out | `JEV_VARIANT=v4-gate` | `decisions-bridge-v4-gate` | yes, its own condition |
| Pass versus play, two steps | `JEV_VARIANT=v4-gate2` | `decisions-bridge-v4-gate2` | yes, its own condition |
| PASS described in words | `JEV_VARIANT=v4-passwords` | `decisions-bridge-v4-passwords` | yes, its own condition |
| Jev + previews | `LOOKAHEAD=1` (`--lookahead`), any v4 variant | `...+previews` | yes, its own condition |
| Jev + search | `JEV_SEARCH=1` with `LOOKAHEAD=1`, `--exploratory` | `...+previews+search=d1w3g0.85` | **never** (exploratory; the scorers refuse it) |

Each v4 switch moved from its default is stamped too: `JEV_LIST_MAX` (`+list=N`), `JEV_THRESHOLDS` (`+thr=...`), and
`JEV_SHUFFLE` (`+shuffle=S`, the criteria in a seeded order, to measure position bias). Conditions never pool:
`puzzle_score.py` refuses to pool two bridge versions, and `aggregate.py` and `rating.py` keep them apart.

## Running it

Free, on loopback (no consent, no key):

```bash
python3 eval/fake_decisions_server.py --policy random --seed 7 --log /tmp/jev-requests.jsonl   # prints LISTENING <port>
OPENROUTER_BASE_URL=http://127.0.0.1:<port>/v1 python3 eval/puzzles/puzzle_solve.py \
  --suite eval/suites/puzzles-forge-builtin-v1.json --split open --ids forge-PP20 --k 1 \
  --model jev:fake/harness-model --budget-usd 0.01 --out /tmp/jev-puzzle -j 1
```

The acceptance `jev` stage plays one puzzle and one seed-42 game this way. It also checks that the probe recorder
rebuilds every request the seat sent.

Paid (the owner's consent, after the cost line printed first):

```bash
OPENROUTER_ALLOW_EGRESS=1 JEV_VARIANT=v4 python3 eval/puzzles/puzzle_solve.py --suite <suite> --k 3 \
  --model jev:typesafe/jev-1.14 --budget-usd 0.10 --out runs/puzzles/jev-v4
OPENROUTER_ALLOW_EGRESS=1 python3 eval/run_batch.py --seeds 6 --exploratory --budget-usd 0.30 --deck eval/decks/<d>.txt \
  --controller-a llm --controller-b ai --smart-a jev:typesafe/jev-1.14 --fast-a jev:typesafe/jev-1.14 --out runs/jev/v4
```

A `jev:` seat refuses `--memory-tools`, `--text-answers` and `--text-tools`. `--lookahead` gives the previews lane.

## The offline probe set (the measuring stick)

`eval/jev_probe.py build` plays solving lines with the recorder on (`JEV_PROBE_OUT`, `JevProbe.java`). For every ask,
under every variant, it writes the requests a `jev:` seat would send and the answer each question needs for the
line's move. A decision asked in several requests (a pick loop, the card funnel, the two-step gate) is followed down
the line's own path. Only lines that solved are kept. `run` is a dry run unless `--send`: it prints the call count and
the cost at the list price. Then, with `--send` and `--budget-usd` (and consent for a real endpoint), it reports
move-match per decision type and kind. Two floors go beside it, always the first key and always the last key (a play
menu lists PASS last), so a variant is judged against doing nothing (`.claude/rules/eval.md`, "the 88% lesson").

Sources available now, free: about 470 written `[solution]` lines (`eval/puzzles/hard/gen*`, `contrast`, `niche`,
`h_0`, `h_1`), played by `ScriptBridge`. The 67 solved frontier5 games of 2026-10-26 can be replayed by `ReplayBridge`
(`--replay <attempt dir>`). Their game logs are not on this machine: the results branch keeps only the result rows,
and the transcripts are in a release archive this session could not see.

Labels are imperfect. A solving line is one solution, so a mismatch can be another winning move. The dataset does not
know the alternatives.

## What it costs

Measured on Jev's first run (`JEV-OPTIONS.md`, 5 hard puzzles, 109 asks): a median of 3,458 input tokens a call, at
$0.042 per million input tokens (output free), so about $0.00015 a call; a median latency of 240 ms.

| Unit | v3 / v4 | v4-gate | v4-gate2 | + previews | + search (d1 w3) |
|---|---|---|---|---|---|
| Requests per play menu | 1 | 1 (5 questions) | 1-2 | 1 | 1, or 2 when unsure |
| Requests per other ask | 1 (v4: loops and the card funnel more) | as v4 | as v4 | as v4 | as v4 |
| A hard puzzle (about 43 asks) | about $0.006 | about $0.007 | about $0.009 | about $0.007 | about $0.012 |
| A game against Forge's AI (about 67 asks) | about $0.01 | about $0.012 | about $0.015 | about $0.012 | about $0.02-0.05 |
| A card name (v4 funnel over about 30,000 names) | | | | | about $0.04 (about 101 requests) |

v4 sends about 35% fewer state bytes than v3, because the call protocol is dropped. It sends more question bytes,
because the criteria are structured. The probe's dry run gives the exact estimate for a set: the three-line sample
(h_1, contrast_01a, niche_combat_band_redirect: 72 asks) was estimated at about $0.013 for v3, at 3.0 bytes a token,
on the dear side of the measured 3.1.

## The paid measurement plan (for when the owner adds credit)

Each step is a small block. Read it, then decide on the next.

1. **Probe set, every variant** (about $0.5-1 a variant on about 3,000 asks, at most $5 in all). Build the set from
   every written line, plus the frontier5 replays if the archive is restored. Run each variant (`v3`, `v4`, `v4-gate`,
   `v4-gate2`, `v4-passwords`) with `--budget-usd 1.00`, and once more with `JEV_SHUFFLE=1` for position bias. This
   answers the research's first questions: does named state with descriptive keys beat the v3 blob, and how passive is
   each gate? Keep `--answers`, so thresholds can be read from the recorded probabilities without a second spend.
2. **Thresholds**, read from step 1's answers: the companion, cancel, keep and gate cuts that best match the lines,
   per question type. Set them only through `JEV_THRESHOLDS`, which is stamped.
3. **Puzzles**: the hard-gen2 frontier suite at k=3 for the best variant and for v3 (about $0.02 a puzzle).
4. **Games**: six games against Forge's AI per arm (CLAUDE.md's small block): best v4 variant, then the same with
   `--lookahead` (previews), then the search lane, which is exploratory only. About $0.1-0.3 an arm.

Report every number with its floor and its confidence interval. Search results are never pooled with a score.

## Not built

- `PuzzleSearch` hosting Jev as prior and leaf value (JEV-OPTIONS option 2, puzzles). It needs a bridge that answers
  a replayed prefix through the real seat and captures the ask at the search frontier (`messagesJson` and `Spec`),
  then PUCT on Jev's probabilities in `select`, and a fractional value in `update`. The copy-based search lane covers
  games.
- The probe cannot score the previews or search lanes: a preview needs the engine at the ask.
