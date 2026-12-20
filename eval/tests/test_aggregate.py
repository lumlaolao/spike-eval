#!/usr/bin/env python3
"""Self-test for aggregate.py: synthetic JSONL fixtures + math checks.

Run: python3 eval/tests/test_aggregate.py
"""

import contextlib
import io
import json
import random
import subprocess
import sys
import tempfile
from pathlib import Path

import os
sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))  # eval/
import evalpath  # noqa: E402,F401  (every eval script folder on sys.path)
import aggregate  # noqa: E402

FAILURES = []


def check(name, cond, detail=""):
    status = "ok" if cond else "FAIL"
    print("[%s] %s%s" % (status, name, (" — " + detail) if detail and not cond else ""))
    if not cond:
        FAILURES.append(name)


def approx(a, b, tol=1e-3):
    return abs(a - b) <= tol


# ------------------------------------------------------------- fixtures

def game_line(seed, swap, winner, ctrl_a="llm", ctrl_b="random",
              smart_a="haiku", smart_b=None):
    # Matches the exact wire schema LlmSpikeHeadless.java emits (no more, no less).
    return {"t": "game", "seed": seed, "swap": swap,
            "deck_a": "mono-red", "deck_b": "mono-red",
            "controller_a": ctrl_a, "controller_b": ctrl_b,
            "smart_a": smart_a, "smart_b": smart_b,
            "fast_a": "haiku", "fast_b": "haiku",
            "winner": winner, "turns": 9, "win_condition": "life",
            "duration_ms": 60000}


def decision_line(tier, latency, dtype="play", fallback=None):
    return {"t": "decision", "seat": "A", "turn": 3, "phase": "MAIN1",
            "type": dtype, "n_options": 4, "choice": 2, "tier": tier,
            "latency_ms": latency, "fallback": fallback}


# Game logs in the bridges' words (issue #369). Every attempt of an ask failed in transport (402): one decision lost.
LOG_402 = """[Seat] [ROUTER] play(main): 2 castable -> asking x...
[OPENROUTER Seat/smart] HTTP 402: {"error":{"message":"This request requires more credits"}}
[Seat] [BRIDGE Seat/smart] no reply (attempt 2/3) -> restarting session, retrying in 500ms
[OPENROUTER Seat/smart] HTTP 402: {"error":{"message":"This request requires more credits"}}
[Seat] [BRIDGE Seat/smart] no reply (attempt 3/3) -> restarting session, retrying in 2000ms
[OPENROUTER Seat/smart] HTTP 402: {"error":{"message":"This request requires more credits"}}
[Seat] [ROUTER] play: PASS
"""
# The model answered with nothing every time: its own decision lost, scored.
LOG_NON_ANSWER = """[OPENROUTER Seat/smart] non-answer -> treating as bridge-down
[Seat] [BRIDGE Seat/smart] no reply (attempt 2/3) -> restarting session, retrying in 500ms
[OPENROUTER Seat/smart] non-answer -> treating as bridge-down
[Seat] [BRIDGE Seat/smart] no reply (attempt 3/3) -> restarting session, retrying in 2000ms
[OPENROUTER Seat/smart] wall-clock timeout after 300000 ms (deadline 300000 ms)
"""
# Transport failures the retries recovered: nothing lost.
LOG_RECOVERED = """[OPENROUTER Seat/smart] HTTP 502: upstream request failed
[Seat] [BRIDGE Seat/smart] no reply (attempt 2/3) -> restarting session, retrying in 500ms
[OPENROUTER Seat/smart] stalled connection (no-headers for 90000 ms) -> retrying instead of waiting
[Seat] [BRIDGE Seat/smart] no reply (attempt 3/3) -> restarting session, retrying in 2000ms
[OPENROUTER Seat/smart] replied in 4000 ms
"""
# A routing filter's refusal, and a refusal of function calling, at the last attempt: the provider answered.
LOG_REFUSALS = """[Seat] [BRIDGE Seat/smart] no reply (attempt 3/3) -> restarting session, retrying in 2000ms
[OPENROUTER Seat/smart] HTTP 404: no endpoints
[OPENROUTER Seat/smart] [ROUTING-FILTER] HTTP 404 under fp8: no endpoint the filter allows took the request
[Seat] [BRIDGE Seat/fast] no reply (attempt 3/3) -> restarting session, retrying in 2000ms
[OPENROUTER Seat/fast] HTTP 404: No endpoints found that support tool use.
[OPENROUTER Seat/fast] [NATIVE-TOOLS->TEXT] the provider refused function calling for m
[Seat] [BRIDGE Seat/smart] no reply (attempt 3/3) -> restarting session, retrying in 2000ms
[OPENROUTER Seat/smart] error: java.net.ConnectException: Connection refused
[Seat] [BRIDGE Seat/fast] no reply (attempt 3/3) -> restarting session, retrying in 2000ms
[JEV Seat/fast] [JEV-NO-ANSWER] no response within 4000 ms (no-headers)
[Seat] [BRIDGE Seat/smart] no reply (attempt 3/3) -> restarting session, retrying in 2000ms
[OPENROUTER Seat/smart] error: java.net.http.HttpTimeoutException: request timed out
[Seat] [BRIDGE Seat/smart] no reply (attempt 3/3) -> restarting session, retrying in 2000ms
[OPENROUTER Seat/smart] error: java.lang.IllegalStateException: Not a JSON Object
[Seat] [BRIDGE Seat/smart] no reply (attempt 3/3) -> restarting session, retrying in 2000ms
[OPENROUTER Seat/smart] error: java.io.UncheckedIOException: closed
[Seat] [BRIDGE Seat/smart] no reply (attempt 3/3) -> restarting session, retrying in 2000ms
[OPENROUTER Seat/smart] error: java.net.http.HttpConnectTimeoutException: HTTP connect timed out
"""
# The last attempt printed nothing (a bridge that refused function calling returns at once); a later error the
# retries recovered must not be read as its outcome (round-3 review of #374).
LOG_SILENT_LAST = """[Seat] [BRIDGE Seat/fast] no reply (attempt 3/3) -> restarting session, retrying in 2000ms
[Seat] [ROUTER] play: PASS
[Seat] [ROUTER] play(main): 1 castable -> asking x...
[OPENROUTER Seat/fast] HTTP 502: upstream request failed
[Seat] [BRIDGE Seat/fast] no reply (attempt 2/3) -> restarting session, retrying in 500ms
[OPENROUTER Seat/fast] replied in 900 ms
[Seat] [BRIDGE Seat/smart] no reply (attempt 3/3) -> restarting session, retrying in 2000ms
[Seat] [BRIDGE Seat/smart] no reply (attempt 2/3) -> restarting session, retrying in 500ms
[OPENROUTER Seat/smart] HTTP 502: upstream request failed
"""


def write_jsonl(d, name, lines):
    with open(Path(d) / name, "w") as f:
        for ln in lines:
            f.write((ln if isinstance(ln, str) else json.dumps(ln)) + "\n")


def build_fixture(d):
    """Paired mirror: focal arm = identity A = llm[haiku/haiku] vs random.

    IDENTITY-KEYED contract: winner "A" means identity A won regardless of
    swap, and controller_a/smart_a always carry identity A's raw config —
    so the swapped game lines below have the SAME per-identity fields as
    the unswapped ones, only swap:true differs.

    Seeds 1-4: focal sweeps both variants. Seed 5: split. Seed 6: focal
    loses both. Seed 7: one game is a draw (pair excluded from paired
    analysis; decisive half still feeds unpaired arm stats). Plus one
    invalid game, one crashed file with no game line, and one file with
    malformed junk."""
    millis = 1000
    for seed in (1, 2, 3, 4):
        write_jsonl(d, "game-%d-%d.jsonl" % (seed, millis), [game_line(seed, False, "A")])
        write_jsonl(d, "game-%d-%d.jsonl" % (seed, millis + 1), [game_line(seed, True, "A")])
    # seed 5: focal wins unswapped, loses swapped (identity B wins)
    write_jsonl(d, "game-5-1000.jsonl", [game_line(5, False, "A")])
    write_jsonl(d, "game-5-1001.jsonl", [game_line(5, True, "B")])
    # seed 6: focal loses both
    write_jsonl(d, "game-6-1000.jsonl", [game_line(6, False, "B")])
    write_jsonl(d, "game-6-1001.jsonl", [game_line(6, True, "B")])
    # seed 7: draw in one variant -> pair excluded, decisive half kept unpaired
    write_jsonl(d, "game-7-1000.jsonl", [game_line(7, False, "draw")])
    write_jsonl(d, "game-7-1001.jsonl", [game_line(7, True, "A")])
    # seed 8: invalid (cap hit), unpaired
    write_jsonl(d, "game-8-1000.jsonl", [game_line(8, False, "invalid")])
    # seed 9: crashed — decisions but no game line
    write_jsonl(d, "game-9-1000.jsonl",
                [decision_line("smart", 8000), decision_line("smart", 12000)])
    # seed 10: malformed junk lines around a valid decisive game + decisions
    write_jsonl(d, "game-10-1000.jsonl", [
        "{not json at all",
        json.dumps(["a", "list", "not", "a", "dict"]),
        decision_line("smart", 5000, dtype="mulligan"),
        decision_line("fast", 900, dtype="blockers"),
        decision_line("auto", 1, dtype="target", fallback="cli-timeout"),
        json.dumps({"t": "decision"}),  # missing every optional field
        game_line(10, False, "A"),
    ])


# ----------------------------------------------------------------- tests

def test_wilson():
    lo, hi = aggregate.wilson_ci(8, 10)
    # Known Wilson interval for 8/10 at z=1.96: (0.4902, 0.9433)
    check("wilson 8/10 lower", approx(lo, 0.4902), "got %.4f" % lo)
    check("wilson 8/10 upper", approx(hi, 0.9433), "got %.4f" % hi)
    check("wilson 0/0 is (0,1)", aggregate.wilson_ci(0, 0) == (0.0, 1.0))
    lo0, hi0 = aggregate.wilson_ci(0, 20)
    check("wilson 0/20 lower is 0", lo0 == 0.0, "got %.4f" % lo0)
    check("wilson 0/20 upper sane", 0.0 < hi0 < 0.25, "got %.4f" % hi0)
    lo1, hi1 = aggregate.wilson_ci(20, 20)
    check("wilson 20/20 upper is 1", hi1 == 1.0)
    check("wilson symmetric", approx(lo1, 1.0 - hi0) and approx(hi1, 1.0 - lo0))


def test_p90():
    check("p90 of 1..10 is 9", aggregate.p90(list(range(1, 11))) == 9)
    check("p90 single", aggregate.p90([7]) == 7)
    check("p90 empty", aggregate.p90([]) is None)


def test_bootstrap_determinism():
    outcomes = [(1, 1)] * 6 + [(1, 0), (0, 0), (0, 1), (1, 1)]
    r1 = aggregate.paired_bootstrap(outcomes, 2000, random.Random(42))
    r2 = aggregate.paired_bootstrap(outcomes, 2000, random.Random(42))
    check("bootstrap deterministic with fixed seed", r1 == r2, "%s vs %s" % (r1, r2))
    delta, lo, hi = r1
    p = sum(a + b for a, b in outcomes) / (2.0 * len(outcomes))
    check("bootstrap point = 2p-1", approx(delta, 2 * p - 1))
    check("bootstrap CI ordered around point", lo <= delta <= hi,
          "delta=%.3f ci=[%.3f,%.3f]" % (delta, lo, hi))
    d3 = aggregate.paired_bootstrap(outcomes, 2000, random.Random(7))
    check("different rng seed still same point estimate", approx(d3[0], delta))
    # degenerate: all wins -> delta 1, zero-width CI
    dw = aggregate.paired_bootstrap([(1, 1)] * 5, 500, random.Random(1))
    check("all-wins bootstrap collapses to +1", dw == (1.0, 1.0, 1.0), str(dw))
    check("empty outcomes safe", aggregate.paired_bootstrap([], 10) == (0.0, -1.0, 1.0))


def test_fixture_summary():
    with tempfile.TemporaryDirectory() as d:
        build_fixture(d)
        s = aggregate.build_summary(Path(d), resamples=2000, bootstrap_seed=99)

        g = s["games"]
        # 17 files: 14 games for seed pairs 1-7, then seed8 invalid,
        # seed9 crashed (no game line), seed10 decisive-with-junk.
        check("total games", g["total"] == 17, str(g))
        check("decisive count", g["decisive"] == 14, str(g))
        check("draw count", g["draw"] == 1, str(g))
        check("invalid count (incl crash)", g["invalid"] == 2, str(g))
        check("no_game_line count", g["no_game_line"] == 1, str(g))
        # seat-1 wins = A-wins among swap=false + B-wins among swap=true:
        # seeds1-4 unswapped (4) + seed5 both variants (2) + seed6 swapped
        # (1) + seed10 (1) = 8 of 14 decisive.
        check("seat 1 wins", g["seat1_wins"] == 8, str(g))

        arms = s["arms"]
        check("two arms found", set(arms) == {"llm[haiku/haiku]", "random"}, str(set(arms)))
        # Focal decisive record: sweeps 8/8 + seed5 (1/2) + seed6 (0/2)
        # + seed7 swapped win (1/1) + seed10 win (1/1) = 11 of 14.
        check("focal wins", arms["llm[haiku/haiku]"]["wins"] == 11, str(arms["llm[haiku/haiku]"]))
        check("focal games", arms["llm[haiku/haiku]"]["games"] == 14, str(arms["llm[haiku/haiku]"]))
        check("random wins complement", arms["random"]["wins"] == 3
              and arms["random"]["games"] == 14, str(arms["random"]))
        lo, hi = arms["llm[haiku/haiku]"]["wilson95"]
        wl, wh = aggregate.wilson_ci(11, 14)
        check("arm CI matches wilson", approx(lo, wl) and approx(hi, wh))

        p = s["paired"]
        check("focal arm label", p["focal_arm"] == "llm[haiku/haiku]", str(p.get("focal_arm")))
        check("opponent arm label", p["opponent_arm"] == "random", str(p.get("opponent_arm")))
        check("pairs complete", p["n_pairs_complete"] == 7, str(p))
        check("pairs used", p["n_pairs_used"] == 6, str(p))
        check("pair excluded for draw", p["n_pairs_excluded_nondecisive"] == 1, str(p))
        ps = p["per_seed"]
        check("per-seed tallies", ps == {"focal_swept": 4, "split": 1,
                                         "focal_lost_both": 1}, str(ps))
        check("paired focal rate 9/12", approx(p["focal_win_rate"], 9 / 12.0))
        check("paired delta 2p-1", approx(p["delta"], 2 * 9 / 12.0 - 1))
        check("paired CI contains delta",
              p["delta_ci95"][0] <= p["delta"] <= p["delta_ci95"][1], str(p["delta_ci95"]))

        # Determinism of the whole summary path with the same bootstrap seed.
        s2 = aggregate.build_summary(Path(d), resamples=2000, bootstrap_seed=99)
        check("summary bootstrap CI reproducible",
              s2["paired"]["delta_ci95"] == p["delta_ci95"])

        dd = s["decisions"]
        # seed9: 2 smart; seed10: 2 smart (one bare), 1 fast, 1 auto... the
        # bare {"t":"decision"} has no tier -> "unknown".
        check("decision total", dd["total"] == 6, str(dd["total"]))
        check("smart calls", dd["by_tier"]["smart"]["calls"] == 3, str(dd["by_tier"]))
        check("smart mean latency",
              approx(dd["by_tier"]["smart"]["mean_latency_ms"], (8000 + 12000 + 5000) / 3.0, 0.1))
        check("auto fallback rate 100%",
              dd["by_tier"]["auto"]["fallback_rate"] == 1.0, str(dd["by_tier"].get("auto")))
        check("unknown tier tolerated", dd["by_tier"]["unknown"]["calls"] == 1)
        check("type volume", dd["by_type"].get("mulligan") == 1
              and dd["by_type"].get("play") == 2, str(dd["by_type"]))

        warns = "\n".join(s["warnings"])
        check("malformed lines warned", "malformed" in warns, warns)
        check("crash flagged as invalid", "no game line" in warns, warns)


def test_identity_keyed_no_seat_flip():
    """Core identity-keyed contract check: identity A wins EVERY game while
    the seats alternate (swap toggles). If aggregate.py wrongly flipped arm
    attribution on swap, half of A's wins would be credited to B and the
    paired delta would collapse to 0. Correct behavior: paired delta = +1.0
    strongly favoring A, while the seat-1 (first player) win rate sits at
    exactly 50% because A won from each seat equally often."""
    with tempfile.TemporaryDirectory() as d:
        for seed in range(1, 7):
            write_jsonl(d, "game-%d-1000.jsonl" % seed, [game_line(seed, False, "A")])
            write_jsonl(d, "game-%d-1001.jsonl" % seed, [game_line(seed, True, "A")])
        s = aggregate.build_summary(Path(d), resamples=500, bootstrap_seed=3)

        g = s["games"]
        check("identity fixture all decisive", g["decisive"] == 12, str(g))
        check("seat-1 win rate is 50% when dominant arm alternates seats",
              g["seat1_wins"] == 6, str(g))

        arms = s["arms"]
        check("identity A credited with every win (no swap flip)",
              arms["llm[haiku/haiku]"]["wins"] == 12 and arms["llm[haiku/haiku]"]["games"] == 12,
              str(arms))
        check("identity B credited with none",
              arms["random"]["wins"] == 0, str(arms))

        p = s["paired"]
        check("all pairs used", p["n_pairs_used"] == 6, str(p))
        check("focal swept every pair",
              p["per_seed"] == {"focal_swept": 6, "split": 0, "focal_lost_both": 0},
              str(p["per_seed"]))
        check("paired delta is +1.0 (strongly favors A)",
              approx(p["delta"], 1.0), str(p["delta"]))


def test_interleaved_and_duplicates():
    """Two games interleaved into one file (same-millisecond parallel launch)
    must both count; a rerun of the same seed/swap combo must dedupe to the
    latest file."""
    with tempfile.TemporaryDirectory() as d:
        # seed 1: both swap variants landed in ONE file. Identity-keyed:
        # winner "A" = identity A in both, config fields unchanged by swap.
        write_jsonl(d, "game-1-1000.jsonl", [
            game_line(1, False, "A"),
            game_line(1, True, "A"),
        ])
        # seed 2 swap=false ran twice: older says B won, newer says A won
        write_jsonl(d, "game-2-1000.jsonl", [game_line(2, False, "B")])
        write_jsonl(d, "game-2-2000.jsonl", [game_line(2, False, "A")])
        s = aggregate.build_summary(Path(d), resamples=200, bootstrap_seed=1)
        g = s["games"]
        check("interleaved file yields 2 games + 1 deduped", g["total"] == 3, str(g))
        # focal: seed1 both wins + seed2 newer win = 3/3
        arms = s["arms"]
        check("dedupe kept the newer rerun",
              arms["llm[haiku/haiku]"]["wins"] == 3 and arms["llm[haiku/haiku]"]["games"] == 3,
              str(arms))
        check("dedupe warned", any("duplicate game" in w for w in s["warnings"]),
              str(s["warnings"]))
        check("interleaved pair still paired", s["paired"]["n_pairs_used"] == 1,
              str(s["paired"]))


def test_decision_round_trip():
    """A decision line carrying options/prompt/raw_reply with quotes, tabs,
    newlines and non-ASCII (JSON \\uXXXX escapes) must survive serialize ->
    parse_dir -> parse unchanged, field for field."""
    opts = ["YES", "NO", 'label with "quotes"', "tab\tand\nnewline",
            "café ♠ ☃ ♠"]
    prompt = ('SNAPSHOT:\n{"hand":["Lightning Bolt"],"life":20}\n'
              'Confirm "attack with all"?\n\tunicode: ☃ é ♠ 日本語')
    raw = 'final answer: "NO"\n\tbecause ♠ is blocked\ndone é'
    dec = {"t": "decision", "seat": "Identity-A", "turn": 7, "phase": "COMBAT",
           "type": "confirm", "n_options": 5, "choice": 1, "tier": "smart",
           "latency_ms": 1234, "fallback": None,
           "options": opts, "prompt": prompt, "raw_reply": raw}
    with tempfile.TemporaryDirectory() as d:
        # json.dumps (ensure_ascii=True) emits \uXXXX for the non-ASCII chars;
        # parse_dir -> json.loads must decode them back exactly.
        write_jsonl(d, "game-1-1000.jsonl", [dec, game_line(1, False, "A")])
        _, decisions, _ = aggregate.parse_dir(Path(d))
        got = [x for x in decisions if x.get("seat") == "Identity-A"]
        check("round-trip: exactly one decision parsed", len(got) == 1, str(len(got)))
        r = got[0] if got else {}
        check("round-trip: options (quotes/tab/newline/unicode)",
              r.get("options") == opts, repr(r.get("options")))
        check("round-trip: prompt full text preserved",
              r.get("prompt") == prompt, repr(r.get("prompt")))
        check("round-trip: raw_reply full text preserved",
              r.get("raw_reply") == raw, repr(r.get("raw_reply")))
        for k in ("t", "seat", "turn", "phase", "type", "n_options", "choice",
                  "tier", "latency_ms", "fallback"):
            check("round-trip: field %s" % k, r.get(k) == dec[k],
                  "%r vs %r" % (r.get(k), dec[k]))


def test_fallback_gate():
    """Gate fires above the ceiling and passes below, counting only decisions
    of llm-controlled identities; vacuous when no llm arm exists."""
    with tempfile.TemporaryDirectory() as d:
        g = game_line(1, False, "A")  # controller_a=llm, controller_b=random
        g["deck_a"], g["deck_b"] = "Identity-A", "Identity-B"
        lines = [g]
        # 5 clean smart + 5 auto fallbacks on the llm identity -> rate 0.5
        for _ in range(5):
            lines.append({"t": "decision", "seat": "Identity-A", "tier": "smart",
                          "type": "play", "latency_ms": 100, "fallback": None})
        for _ in range(5):
            lines.append({"t": "decision", "seat": "Identity-A", "tier": "auto",
                          "type": "play", "latency_ms": 1, "fallback": "cli-timeout"})
        # A fallback on the NON-llm identity must be ignored by the gate.
        lines.append({"t": "decision", "seat": "Identity-B", "tier": "auto",
                      "type": "play", "latency_ms": 1, "fallback": "x"})
        write_jsonl(d, "game-1-1000.jsonl", lines)

        fg_hi = aggregate.build_summary(Path(d), 200, 1,
                                        max_fallback_rate=0.10)["fallback_gate"]
        check("gate fires above ceiling", fg_hi["failed"] is True, str(fg_hi))
        check("gate rate is 5/10", approx(fg_hi["fallback_rate"], 0.5), str(fg_hi))
        check("gate denom excludes non-llm identity",
              fg_hi["n_llm_decisions"] == 10, str(fg_hi))
        check("gate llm identity listed",
              fg_hi["llm_identities"] == ["Identity-A"], str(fg_hi))

        fg_lo = aggregate.build_summary(Path(d), 200, 1,
                                        max_fallback_rate=0.90)["fallback_gate"]
        check("gate passes below ceiling", fg_lo["failed"] is False, str(fg_lo))

    # Vacuous: no llm arm -> gate never fails even with fallbacks present.
    with tempfile.TemporaryDirectory() as d:
        g = game_line(2, False, "A")
        g["controller_a"], g["controller_b"] = "floor", "random"
        g["deck_a"], g["deck_b"] = "Identity-A", "Identity-B"
        write_jsonl(d, "game-2-1000.jsonl", [g,
            {"t": "decision", "seat": "Identity-A", "tier": "auto",
             "type": "play", "latency_ms": 1, "fallback": "x"}])
        fg = aggregate.build_summary(Path(d), 200, 1)["fallback_gate"]
        check("no llm arm -> gate vacuous", fg["vacuous"] is True, str(fg))
        check("vacuous gate never fails", fg["failed"] is False, str(fg))


def test_an_llm_arm_with_games_and_no_matched_decisions_fails_the_gate():
    """Audit 16 item 4: an LLM arm with games and zero matched decisions (a seat-name mismatch, a missing decisions
    file) passed the gate (failed=False, vacuous=False): no evidence is a failure, with its own reason."""
    with tempfile.TemporaryDirectory() as d:
        g = game_line(1, False, "A")  # controller_a=llm
        g["deck_a"], g["deck_b"] = "Identity-A", "Identity-B"
        write_jsonl(d, "game-1-1000.jsonl", [g, {"t": "decision", "seat": "Someone-Else", "tier": "smart",
                                                 "type": "play", "latency_ms": 1, "fallback": None}])
        fg = aggregate.build_summary(Path(d), 200, 1, max_fallback_rate=0.10)["fallback_gate"]
        check("no matched decisions -> not vacuous", fg["vacuous"] is False, str(fg))
        check("no matched decisions -> gate fails", fg["failed"] is True, str(fg))
        check("the failure says why", fg.get("failure_reason") == "no decisions matched this arm: Identity-A",
              str(fg))
        check("the arms without decisions are named", fg.get("arms_without_decisions") == ["Identity-A"], str(fg))


def test_one_llm_game_with_no_matched_decision_fails_the_gate_among_others():
    """Review of fix/leftovers, item 7: the check was per deck name over the whole directory, so one game of N with
    no decisions file passed. Each LLM game needs a matched decision of its own; a game that ended before any turn
    (turns 0) is excused; a capped game is named separately."""
    ok = {"t": "decision", "seat": "Identity-A", "tier": "smart", "type": "play", "latency_ms": 1, "fallback": None}
    def game(seed, **kw):
        g = game_line(seed, False, "A")
        g["deck_a"], g["deck_b"] = "Identity-A", "Identity-B"
        g.update(kw)
        return g
    with tempfile.TemporaryDirectory() as d:
        write_jsonl(d, "game-1-1000.jsonl", [game(1), ok])
        write_jsonl(d, "game-2-1000.jsonl", [game(2)])
        write_jsonl(d, "game-3-1000.jsonl", [game(3, capped=True)])
        write_jsonl(d, "game-4-1000.jsonl", [game(4, turns=0)])
        fg = aggregate.build_summary(Path(d), 200, 1, max_fallback_rate=0.10)["fallback_gate"]
        check("one game of four with no decision fails", fg["failed"] is True, str(fg))
        check("the game is named", fg.get("games_without_decisions") == ["game-2-1000.jsonl (Identity-A)"], str(fg))
        check("a capped one is named separately",
              fg.get("capped_games_without_decisions") == ["game-3-1000.jsonl (Identity-A)"], str(fg))
        check("the reason says which", "game-2-1000.jsonl" in (fg.get("failure_reason") or ""), str(fg))
    with tempfile.TemporaryDirectory() as d:
        write_jsonl(d, "game-1-1000.jsonl", [game(1), ok])
        write_jsonl(d, "game-4-1000.jsonl", [game(4, turns=0)])
        fg = aggregate.build_summary(Path(d), 200, 1, max_fallback_rate=0.10)["fallback_gate"]
        check("a game that ended before any turn is excused", fg["failed"] is False, str(fg))


def test_a_pods_model_seats_c_and_d_are_judged_by_the_fallback_gate():
    """The gate read controller_a/controller_b only, so a model seat C or D of a pod (PLAYERS=3/4, its seat in the
    line's `players` list) was never judged: its fallbacks and a game with none of its decisions passed. A seat C or
    D that is not a model seat stays out."""
    ok = {"t": "decision", "seat": "Identity-A", "tier": "smart", "type": "play", "latency_ms": 1, "fallback": None}
    def pod(seed, ctl_c="llm"):
        g = game_line(seed, False, "A")
        g["deck_a"], g["deck_b"] = "Identity-A", "Identity-B"
        g["n_players"] = 4
        g["players"] = [{"seat": "A", "name": "Identity-A", "controller": "llm"},
                        {"seat": "B", "name": "Identity-B", "controller": g.get("controller_b")},
                        {"seat": "C", "name": "Coven", "controller": ctl_c},
                        {"seat": "D", "name": "Dregs", "controller": "ai"}]
        return g
    lost = dict(ok, seat="Coven", tier="auto")
    with tempfile.TemporaryDirectory() as d:
        write_jsonl(d, "game-1-1000.jsonl", [pod(1), ok, lost, lost, lost])
        fg = aggregate.build_summary(Path(d), 200, 1, max_fallback_rate=0.10)["fallback_gate"]
        check("seat C is a judged identity", "Coven" in fg["llm_identities"], str(fg))
        check("seat D (ai) is not", "Dregs" not in fg["llm_identities"], str(fg))
        check("seat C's fallbacks count", (fg["n_fallback"], fg["n_llm_decisions"]) == (3, 4), str(fg))
        check("and fail the gate", fg["failed"] is True, str(fg))
    with tempfile.TemporaryDirectory() as d:
        write_jsonl(d, "game-1-1000.jsonl", [pod(1), ok, dict(ok, seat="Coven")])
        write_jsonl(d, "game-2-1000.jsonl", [pod(2), ok])
        fg = aggregate.build_summary(Path(d), 200, 1, max_fallback_rate=0.10)["fallback_gate"]
        check("a pod game with no seat C decision fails",
              fg.get("games_without_decisions") == ["game-2-1000.jsonl (Coven)"], str(fg))
    with tempfile.TemporaryDirectory() as d:
        write_jsonl(d, "game-1-1000.jsonl", [pod(1, ctl_c="ai"), ok])
        fg = aggregate.build_summary(Path(d), 200, 1, max_fallback_rate=0.10)["fallback_gate"]
        check("a pod whose seats C and D are not model seats passes", fg["failed"] is False, str(fg))


def test_a_repeat_does_not_trip_the_fallback_gate():
    """Review C1: the rows a `repeat: 20` carried out (tier auto, `repeat` set) are the seat's own choice, not
    fallbacks: they are counted apart and the gate passes; a real auto fallback beside them still trips it."""
    def lines(extra_fallbacks):
        g = game_line(1, False, "A")
        g["deck_a"], g["deck_b"] = "Identity-A", "Identity-B"
        out = [g, {"t": "decision", "seat": "Identity-A", "tier": "smart", "type": "play", "latency_ms": 100,
                   "fallback": None, "repeat": "1/20"}]
        for i in range(2, 21):
            out.append({"t": "decision", "seat": "Identity-A", "tier": "auto", "type": "play", "latency_ms": 1,
                        "fallback": "play(repeat %d/20)" % i, "repeat": "%d/20" % i})
        for _ in range(9):
            out.append({"t": "decision", "seat": "Identity-A", "tier": "smart", "type": "play",
                        "latency_ms": 100, "fallback": None})
        for _ in range(extra_fallbacks):
            out.append({"t": "decision", "seat": "Identity-A", "tier": "auto", "type": "play",
                        "latency_ms": 1, "fallback": "cli-timeout"})
        return out
    with tempfile.TemporaryDirectory() as d:
        write_jsonl(d, "game-1-1000.jsonl", lines(0))
        fg = aggregate.build_summary(Path(d), 200, 1, max_fallback_rate=0.10)["fallback_gate"]
        check("a repeat is not a fallback", fg["failed"] is False and fg["n_fallback"] == 0, str(fg))
        check("its rows are counted apart", fg.get("n_repeat_rows") == 19, str(fg))
        check("they are not harness-decided", fg["n_harness_decided"] == 0, str(fg))
    with tempfile.TemporaryDirectory() as d:
        # Final review: a row inside a repeat whose hook fell back anyway keeps its own fallback; the `repeat` field
        # beside it does not hide it (aggregate.repeated reads the repeat's own "(repeat i/N)" fallback only).
        rows = lines(0)
        for _ in range(4):
            rows.append({"t": "decision", "seat": "Identity-A", "tier": "auto", "type": "target", "latency_ms": 1,
                         "fallback": "target(unparsed)->first", "repeat": "3/20"})
        write_jsonl(d, "game-1-1000.jsonl", rows)
        fg = aggregate.build_summary(Path(d), 200, 1, max_fallback_rate=0.10)["fallback_gate"]
        check("a fallback beside a repeat marker trips the gate", fg["failed"] is True and fg["n_fallback"] == 4,
              str(fg))
        check("only the genuine repeat rows are counted apart", fg.get("n_repeat_rows") == 19, str(fg))
    with tempfile.TemporaryDirectory() as d:
        write_jsonl(d, "game-1-1000.jsonl", lines(2))
        fg = aggregate.build_summary(Path(d), 200, 1, max_fallback_rate=0.10)["fallback_gate"]
        check("a real fallback still trips the gate", fg["failed"] is True and fg["n_fallback"] == 2, str(fg))


def test_mixed_provenance():
    """Two games with differing engine_sha must trip the mixed-provenance flag
    and name engine_sha as a differing field."""
    with tempfile.TemporaryDirectory() as d:
        g1 = game_line(1, False, "A")
        g1["engine_sha"], g1["discipline"] = "aaaaaaaaaaaa", "cited"
        g2 = game_line(1, True, "A")
        g2["engine_sha"], g2["discipline"] = "bbbbbbbbbbbb", "cited"
        write_jsonl(d, "game-1-1000.jsonl", [g1])
        write_jsonl(d, "game-1-1001.jsonl", [g2])
        s = aggregate.build_summary(Path(d), 200, 1)
        check("mixed-provenance flagged", s["provenance_mixed"] is True,
              str(s["provenance"]))
        check("engine_sha named as differing",
              "engine_sha" in s["provenance"]["mixed_fields"],
              str(s["provenance"]["mixed_fields"]))
        check("shared discipline not flagged mixed",
              "discipline" not in s["provenance"]["mixed_fields"],
              str(s["provenance"]["mixed_fields"]))


def test_provenance_legacy_unknown():
    """Legacy game lines with no provenance fields resolve to the documented
    defaults ('unknown'/'unspecified'), no crash, not mixed."""
    with tempfile.TemporaryDirectory() as d:
        write_jsonl(d, "game-1-1000.jsonl", [game_line(1, False, "A")])
        write_jsonl(d, "game-1-1001.jsonl", [game_line(1, True, "A")])
        p = aggregate.build_summary(Path(d), 200, 1)["provenance"]
        check("legacy provenance not mixed", p["mixed"] is False, str(p))
        check("legacy engine_sha -> unknown",
              p["fields"]["engine_sha"] == ["unknown"], str(p["fields"]["engine_sha"]))
        check("legacy deck_sha -> unknown",
              p["fields"]["deck_sha"] == ["unknown"], str(p["fields"]["deck_sha"]))
        check("legacy discipline -> unspecified",
              p["fields"]["discipline"] == ["unspecified"],
              str(p["fields"]["discipline"]))


def identity_line(seed, swap, winner, served="student-stage2-a1b2c3", **kw):
    """A game line carrying the resolved-identity fields (2026-07-26 schema)."""
    g = game_line(seed, swap, winner, smart_a="openrouter:default_model")
    g.update({"discipline": "cited",
              "served_smart_a": served, "served_fast_a": served,
              "served_smart_b": "unknown", "served_fast_b": "unknown",
              "openrouter_base_url": "http://127.0.0.1:8080/v1",
              "checkpoint_sha": "a1b2c3d4e5f6", "model_cfg_sha": "builtin",
              "temperature_a": "0.7", "temperature_b": "n/a",
              "seed_bank": "eval-holdout"})
    g.update(kw)
    return g


def test_model_identity_attributable():
    """A cited run whose endpoint names what answered passes the gate — and the
    served name, not the alias spec, is what identifies the checkpoint."""
    with tempfile.TemporaryDirectory() as d:
        write_jsonl(d, "game-1-1000.jsonl", [identity_line(1, False, "A")])
        write_jsonl(d, "game-1-1001.jsonl", [identity_line(1, True, "A")])
        m = aggregate.build_summary(Path(d), 200, 1)["model_identity"]
        check("attributable run is attributable", m["attributable"] is True, str(m))
        check("attributable run does not fail the gate", m["failed"] is False, str(m))
        check("served name recorded",
              m["served"]["served_smart_a"] == ["student-stage2-a1b2c3"],
              str(m["served"]))
        check("configured alias still reported",
              m["configured"]["smart_a"] == ["openrouter:default_model"],
              str(m["configured"]))
        check("checkpoint sha recorded",
              m["checkpoint_sha"] == ["a1b2c3d4e5f6"], str(m["checkpoint_sha"]))


def test_model_identity_gate_fails_cited_unattributable():
    """The stage1-vs-stage2 failure: the fields are present, the endpoint named
    nothing, and the run claims to be citable. That must fail."""
    with tempfile.TemporaryDirectory() as d:
        write_jsonl(d, "game-1-1000.jsonl",
                    [identity_line(1, False, "A", served="unknown")])
        write_jsonl(d, "game-1-1001.jsonl",
                    [identity_line(1, True, "A", served="unknown")])
        m = aggregate.build_summary(Path(d), 200, 1)["model_identity"]
        check("cited+unresolved fails the gate", m["failed"] is True, str(m))
        check("unresolved fields named",
              set(m["unresolved_fields"]) == {"served_smart_a", "served_fast_a"},
              str(m["unresolved_fields"]))


def test_model_identity_exploratory_warns_only():
    """Same missing identity, exploratory discipline: reported, not gated. The
    gate is about what may be CITED, not about blocking iteration."""
    with tempfile.TemporaryDirectory() as d:
        for i, swap in enumerate((False, True)):
            write_jsonl(d, "game-1-100%d.jsonl" % i,
                        [identity_line(1, swap, "A", served="unknown",
                                       discipline="exploratory")])
        m = aggregate.build_summary(Path(d), 200, 1)["model_identity"]
        check("exploratory unresolved does not fail", m["failed"] is False, str(m))
        check("exploratory unresolved still reported",
              bool(m["unresolved_fields"]), str(m))


def test_model_identity_legacy_not_gated():
    """A dir written before the fields existed is unattributable but excused:
    adding the gate must not retroactively condemn every older run."""
    with tempfile.TemporaryDirectory() as d:
        write_jsonl(d, "game-1-1000.jsonl",
                    [dict(game_line(1, False, "A"), discipline="cited")])
        write_jsonl(d, "game-1-1001.jsonl",
                    [dict(game_line(1, True, "A"), discipline="cited")])
        m = aggregate.build_summary(Path(d), 200, 1)["model_identity"]
        check("legacy dir flagged legacy", m["legacy"] is True, str(m))
        check("legacy dir not attributable", m["attributable"] is False, str(m))
        check("legacy dir does not fail the gate", m["failed"] is False, str(m))


def test_model_identity_vacuous_without_llm_arm():
    """floor-vs-random has no model to name; demanding one would fail every
    baseline arm."""
    with tempfile.TemporaryDirectory() as d:
        for i, swap in enumerate((False, True)):
            write_jsonl(d, "game-1-100%d.jsonl" % i,
                        [dict(game_line(1, swap, "A", ctrl_a="floor", ctrl_b="random"),
                              discipline="cited", served_smart_a="unknown")])
        m = aggregate.build_summary(Path(d), 200, 1)["model_identity"]
        check("no-llm-arm identity gate is vacuous", m["vacuous"] is True, str(m))
        check("vacuous identity gate does not fail", m["failed"] is False, str(m))


def pod_identity_line(seed, swap, served_c="student-stage2-a1b2c3", ctl_ab="llm"):
    """A cited pod line (PLAYERS=4): seats A and B in the flat fields, C (a model seat) and D (Forge's AI) only in
    `players`, each entry with the fields MultiSeat.gameLineFields writes."""
    g = identity_line(seed, swap, "A")
    if ctl_ab != "llm":
        g.update({"controller_a": ctl_ab, "controller_b": ctl_ab, "served_smart_a": "unknown",
                  "served_fast_a": "unknown"})
    g["n_players"] = 4
    g["players"] = [
        {"seat": "A", "name": "Identity-A", "controller": g["controller_a"]},
        {"seat": "B", "name": "Identity-B", "controller": g["controller_b"]},
        {"seat": "C", "name": "Coven", "controller": "llm", "smart": "spec-c", "fast": "spec-c",
         "served_smart": served_c, "served_fast": served_c},
        {"seat": "D", "name": "Dregs", "controller": "ai", "smart": "none", "fast": "none",
         "served_smart": "unknown", "served_fast": "unknown"}]
    return g


def test_a_pods_model_seat_c_is_judged_by_the_model_identity_gate():
    """The identity gate and served_identity_status read seats A and B only, so a cited pod whose model seat C was
    served nothing it could name passed, and a pod whose only model seat is C read as vacuous. Seat D (Forge's AI)
    has no model to name and stays out."""
    with tempfile.TemporaryDirectory() as d:
        write_jsonl(d, "game-1-1000.jsonl", [pod_identity_line(1, False, served_c="unknown")])
        m = aggregate.build_summary(Path(d), 200, 1)["model_identity"]
        check("a cited pod whose seat C names nothing fails", m["failed"] is True, str(m))
        check("seat C's fields are named", set(m["unresolved_fields"]) == {"served_smart_c", "served_fast_c"},
              str(m["unresolved_fields"]))
    with tempfile.TemporaryDirectory() as d:
        write_jsonl(d, "game-1-1000.jsonl", [pod_identity_line(1, False, ctl_ab="ai")])
        m = aggregate.build_summary(Path(d), 200, 1)["model_identity"]
        check("a pod whose only model seat is C is not vacuous", m["llm_identities"] == ["c"], str(m))
        check("and is attributable", (m["attributable"], m["failed"]) == (True, False), str(m))
        check("seat C's spec and served model are reported",
              (m["configured"].get("smart_c"), m["served"].get("served_smart_c"))
              == (["spec-c"], ["student-stage2-a1b2c3"]), str(m))
    st = aggregate.served_identity_status(aggregate.game_condition(pod_identity_line(1, False, served_c="unknown")))
    check("served_identity_status classifies seat C", st.get("served_smart_c", {}).get("status") == "unresolved",
          str(st))
    check("and leaves seat D (ai) out", "served_smart_d" not in st, str(st))
    two = aggregate.served_identity_status(aggregate.game_condition(identity_line(1, False, "A")))
    check("a two-seat line keeps its four fields", sorted(two) == sorted(aggregate.SERVED_FIELDS), str(two))


def test_a_served_model_other_than_the_one_asked_is_noted_not_failed():
    """Nothing compared the model a seat was served with the one it asked for. A served id that neither equals the
    asked id (lane prefix removed) nor starts with it (a dated snapshot) is now listed per seat and tier with its
    game count, and printed; never a gate failure. Lanes whose spec is no provider id are exempt."""
    def line(seed, smart_a, served_smart_a, fast_a=None, served_fast_a=None, **kw):
        g = identity_line(seed, False, "A", **kw)
        g.update({"smart_a": smart_a, "served_smart_a": served_smart_a,
                  "fast_a": fast_a or smart_a, "served_fast_a": served_fast_a or served_smart_a})
        return g
    ident = lambda games: aggregate.summarize_model_identity(games, aggregate.summarize_provenance(games))
    same = [line(1, "openrouter:vendor/model", "vendor/model"),
            line(2, "openrouter:vendor/model", "vendor/model-2026-01-01"),
            line(3, "openrouter:vendor/model:free", "vendor/model"),
            line(4, "jev:fake/decisions-model", "fake/decisions-model"),
            line(5, "claude-cli:opus", "claude-opus-5-5"),
            line(6, "replay:/runs/x", "something-else"),
            line(7, "script:relaxed:/runs/y", "something-else"),
            line(8, "openrouter:vendor/model", "unknown")]
    m = ident(same)
    check("no note when served is the asked model, a snapshot of it, or an exempt lane",
          "served_differs_from_asked" not in m, str(m.get("served_differs_from_asked")))
    differ = [line(1, "openrouter:vendor/alias", "other/name", fast_a="openrouter:vendor/fast",
                   served_fast_a="vendor/fast"),
              line(2, "openrouter:vendor/alias", "other/name", fast_a="openrouter:vendor/fast",
                   served_fast_a="vendor/fast")]
    pod = dict(pod_identity_line(3, False), smart_a="openrouter:vendor/alias", served_smart_a="other/name",
               fast_a="openrouter:vendor/fast", served_fast_a="vendor/fast")
    m = ident(differ + [pod])
    check("a differing served model is listed per seat and tier with its games",
          m.get("served_differs_from_asked") == [
              {"seat": "a", "tier": "smart", "asked": "openrouter:vendor/alias", "served": "other/name", "games": 3},
              {"seat": "c", "tier": "fast", "asked": "spec-c", "served": "student-stage2-a1b2c3", "games": 1},
              {"seat": "c", "tier": "smart", "asked": "spec-c", "served": "student-stage2-a1b2c3", "games": 1}],
          str(m.get("served_differs_from_asked")))
    check("and the gate does not fail on it", m["failed"] is False, str(m))
    with tempfile.TemporaryDirectory() as d:
        for i, g in enumerate(differ):
            write_jsonl(d, "game-%d-%d.jsonl" % (g["seed"], 1000 + i), [g])
        s = aggregate.build_summary(Path(d), 200, 1)
        buf = io.StringIO()
        with contextlib.redirect_stdout(buf):
            aggregate.print_model_identity(s)
        out = buf.getvalue()
        check("the report prints one note line per pair",
              out.count("note: served") == 1 and "note: served model differs from the one asked: identity A smart "
              "asked openrouter:vendor/alias, served other/name (2 game(s))" in out, out)


def test_a_seat_served_more_than_one_model_in_a_game_is_noted_not_failed():
    """served_* keeps a seat's last served model, so a provider switching models partway through a game left no trace.
    The game line now names every id a seat and tier saw when there were more than one (served_seen_smart_a, a pod
    entry's served_seen_smart); the identity summary lists each case with its games and prints a note, never a gate
    failure (a provider may alternate between an alias and its dated snapshot name)."""
    ident = lambda games: aggregate.summarize_model_identity(games, aggregate.summarize_provenance(games))
    plain = [identity_line(1, False, "A"), pod_identity_line(2, False)]
    check("no key when no game saw two served ids", "served_changed_within_game" not in ident(plain),
          str(ident(plain).get("served_changed_within_game")))
    two = [dict(identity_line(s, False, "A"), served_seen_smart_a=["m/one", "m/one-2026"]) for s in (1, 2)]
    pod = pod_identity_line(3, False)
    pod["players"][2] = dict(pod["players"][2], served_seen_fast=["c/x", "c/y", "c/z"])
    m = ident(two + [pod])
    check("each seat, tier and id list is listed with its games",
          m.get("served_changed_within_game") == [
              {"seat": "a", "tier": "smart", "ids": ["m/one", "m/one-2026"], "games": 2},
              {"seat": "c", "tier": "fast", "ids": ["c/x", "c/y", "c/z"], "games": 1}],
          str(m.get("served_changed_within_game")))
    check("and the gate does not fail on it", m["failed"] is False, str(m))
    with tempfile.TemporaryDirectory() as d:
        for i, g in enumerate(two):
            write_jsonl(d, "game-%d-%d.jsonl" % (g["seed"], 1000 + i), [g])
        s = aggregate.build_summary(Path(d), 200, 1)
        buf = io.StringIO()
        with contextlib.redirect_stdout(buf):
            aggregate.print_model_identity(s)
        out = buf.getvalue()
        check("the report prints one note line per case",
              out.count("note: served model changed") == 1 and "note: served model changed within a game: identity A "
              "smart was served m/one, m/one-2026 (2 game(s))" in out, out)


def test_a_pods_seats_c_and_d_have_their_identity_in_the_tool_accounting():
    """_seat_identity mapped seat names from deck_a/deck_b only, so a pod's seat C or D read as identity None and
    controller "unknown": a Forge AI seat D was costed as a possible model seat."""
    ident = aggregate._seat_identity([pod_identity_line(1, False)])
    check("seat C is identity c, a model seat", ident.get("Coven") == ("c", "llm"), str(ident))
    check("seat D is identity d, Forge's AI", ident.get("Dregs") == ("d", "ai"), str(ident))
    two = aggregate._seat_identity([identity_line(1, False, "A")])
    check("a two-seat line maps its two seats only", two == {"mono-red": ("mixed", "mixed")}, str(two))


def test_mixed_checkpoint_is_mixed_provenance():
    """Two checkpoints in one directory is a batch that cannot be read as one
    result — the existing MIXED-PROVENANCE machinery now catches it."""
    with tempfile.TemporaryDirectory() as d:
        write_jsonl(d, "game-1-1000.jsonl", [identity_line(1, False, "A")])
        write_jsonl(d, "game-1-1001.jsonl",
                    [identity_line(1, True, "A", served="student-stage1-999999",
                                   checkpoint_sha="ffffffffffff")])
        p = aggregate.build_summary(Path(d), 200, 1)["provenance"]
        check("mixed checkpoints flagged", p["mixed"] is True, str(p["mixed_fields"]))
        check("checkpoint_sha named as the differing field",
              "checkpoint_sha" in p["mixed_fields"], str(p["mixed_fields"]))


def test_harness_decided_gate():
    """Forced picks are not the harness deciding; a TAKEN or LOST row is, and the gate fires on it."""
    with tempfile.TemporaryDirectory() as d:
        g = game_line(3, False, "A")
        g["deck_a"], g["deck_b"] = "Identity-A", "Identity-B"
        lines = [g]
        for _ in range(96):
            lines.append({"t": "decision", "seat": "Identity-A", "tier": "smart", "type": "play", "fallback": None})
        lines.append({"t": "decision", "seat": "Identity-A", "tier": "auto", "type": "targets",
                      "fallback": "targets(forced)"})                      # one legal target: forced
        lines.append({"t": "decision", "seat": "Identity-A", "tier": "smart", "type": "play",
                      "fallback": "play(unparsed)->PASS"})                  # asked, answer not used: LOST
        lines.append({"t": "decision", "seat": "Identity-A", "tier": "auto", "type": "attackers",
                      "fallback": "attackers(forced)"})                    # one candidate in a subset: TAKEN
        lines.append({"t": "decision", "seat": "Identity-A", "tier": "auto", "type": "play",
                      "fallback": "play(turn-cap)->PASS"})                  # a harness rule: TAKEN
        write_jsonl(d, "game-3-1000.jsonl", lines)
        fg = aggregate.build_summary(Path(d), 200, 1)["fallback_gate"]
        check("harness-decided counts TAKEN and LOST, not forced", fg["n_harness_decided"] == 3, str(fg))
        check("3 of 100 is over the 2% ceiling", fg["harness_failed"] is True, str(fg))
        check("the fallback gate itself passes", fg["failed"] is False, str(fg))


def test_harness_decided_share_is_of_the_decisions_that_chose():
    """E7: 2 LOST rows among 400 passed windows and 50 choices were 0.4% of all decisions, under the 2% ceiling; they
    are 4% of the decisions that chose something. A LOST row in a turn the seat cast fails the gate on its own."""
    def run(rows):
        with tempfile.TemporaryDirectory() as d:
            g = game_line(3, False, "A")
            g["deck_a"], g["deck_b"] = "Identity-A", "Identity-B"
            write_jsonl(d, "game-3-1000.jsonl", [g] + rows)
            return aggregate.build_summary(Path(d), 200, 1)["fallback_gate"]
    passes = [{"t": "decision", "seat": "Identity-A", "tier": "smart", "type": "play", "turn": 1, "choice": -1,
               "options": ["CAST X @1"], "fallback": None}] * 400
    picks = [{"t": "decision", "seat": "Identity-A", "tier": "smart", "type": "target", "turn": 1, "choice": 0,
              "options": ["a"], "fallback": None}] * 50
    lost = [{"t": "decision", "seat": "Identity-A", "tier": "smart", "type": "play", "turn": 2, "choice": -1,
             "options": ["CAST X @1"], "fallback": "play(unparsed)->PASS"}] * 2
    fg = run(passes + picks + lost)
    check("passes are not in the denominator", fg["n_choosing_decisions"] == 52, str(fg))
    check("2 of 52 is over the ceiling", fg["harness_failed"] is True, str(fg))
    cast = {"t": "decision", "seat": "Identity-A", "tier": "smart", "type": "play", "turn": 2, "choice": 0,
            "options": ["CAST X @1"], "fallback": None}
    fg = run(passes + picks * 4 + lost[:1] + [cast])
    check("1 of 202 is under the ceiling", fg["harness_decided_rate"] < 0.02, str(fg))
    check("but it was in a turn the seat cast", fg["harness_decided_in_acting_turns"] == ["game-3-1000.jsonl Identity-A turn 2"], str(fg))
    check("which fails the gate", fg["harness_failed"] is True, str(fg))


def test_strict_score_counts_every_started_game():
    """A game that never finished is not dropped from the strict score (a stall cannot erase a loss)."""
    games = [{"winner": "A", "controller_a": "llm", "controller_b": "ai"},
             {"winner": "draw", "controller_a": "llm", "controller_b": "ai"},
             {"winner": "invalid", "controller_a": "llm", "controller_b": "ai"},
             {"winner": "B", "controller_a": "llm", "controller_b": "ai"}]
    arms = aggregate.summarize_arms(games)
    a = arms[aggregate.arm_label(games[0], "a")]
    check("decisive-only win rate is 1/2", approx(a["win_rate"], 0.5), str(a))
    check("strict score is (1 + 0.5) / 4", approx(a["strict_score"], 0.375), str(a))


def test_every_rate_says_which_games_and_pairs_it_left_out_and_why():
    """Audit 11 item 7: an unscorable game leaves both denominators and a pair with a capped game leaves the paired
    rate, with no word beside the rate. Which games count is unchanged; the lines now say what was left out."""
    def g(seed, swap, winner, **kw):
        return dict(game_line(seed, swap, winner, ctrl_b="ai"), **kw)
    games = [g(1, False, "A"), g(1, True, "B"),
             g(2, False, "A"), g(2, True, "invalid", capped=True),
             g(3, False, "draw"),
             g(4, False, "invalid"), g(4, True, "A", bridge_down_decisions_a=1)]
    arms = aggregate.summarize_arms(games)
    a = arms[aggregate.arm_label(games[0], "a")]
    check("the counted games are unchanged", (a["wins"], a["games"], a["started"]) == (2, 3, 6), str(a))
    check("the arm names what it left out", a.get("left_out") == {"unscorable": 1, "draw": 1, "capped": 1,
                                                                  "no_winner": 1, "crashed": 0}, str(a))
    p = aggregate.summarize_paired(games, 200, 1)
    check("one pair is used", p["n_pairs_used"] == 1, str(p))
    check("the paired rate names its left-out pairs",
          p.get("excluded_nondecisive_reasons") == {"capped": 1, "unscorable": 1, "draw": 0, "no_winner": 1}
          and p.get("n_seeds_one_order") == 1, str(p))
    buf = io.StringIO()
    with contextlib.redirect_stdout(buf):
        aggregate.print_arms_and_paired(arms, p)
    out = buf.getvalue()
    check("the arm line says what it left out",
          "left out of this rate: 1 unscorable, 1 draw, 1 capped, 1 no winner, 0 crashed" in out, out)
    check("the paired rate line says which pairs it left out",
          "left out: 2 pair(s) not decisive in both orders (their games: 1 capped, 1 unscorable, 0 draw, 1 no "
          "winner), "
          "0 config-mismatch, 1 seed(s) in one order only" in out, out)


def test_a_pods_games_are_left_out_of_the_two_player_win_rates():
    """A pod (three or four players) was scored as seat A against seat B: a game seat C or D won fell into
    `no_winner`, so A's win rate was its wins over the games A or B won, printed without a word. Placement is not
    scored; a pod's games are now in no A-versus-B rate, and the result and the report say how many and why."""
    def pod(seed, swap, winner):
        g = dict(pod_identity_line(seed, swap), winner=winner)
        return g
    pods = [pod(1, False, "A"), pod(1, True, "C"), pod(2, False, "B"), pod(2, True, "D")]
    check("a pod's games make no arm", aggregate.summarize_arms(pods) == {}, str(aggregate.summarize_arms(pods)))
    p = aggregate.summarize_paired(pods, 200, 1)
    check("nor a pair", (p["n_pairs_complete"], p.get("pod_games_left_out")) == (0, 4), str(p))
    two = [game_line(5, False, "A"), game_line(5, True, "B")]
    check("a two-seat game beside them is scored alone",
          [(a["wins"], a["games"]) for a in aggregate.summarize_arms(two + pods).values()]
          == [(a["wins"], a["games"]) for a in aggregate.summarize_arms(two).values()])
    g = aggregate.summarize_games(pods)
    check("the games block reads no pod winner", (g.get("decisive", 0), g.get("invalid", 0), g.get("pod"))
          == (0, 0, 4), str(g))
    check("a two-seat run's results carry no pod key",
          "pod_games_left_out" not in aggregate.summarize_paired(two, 200, 1)
          and "pod" not in aggregate.summarize_games(two))
    # Review of 546b757d: a pod's dead bridge must stay in the games block, and a seat C or D count (kept only in its
    # `players` entry) must reach the one reader the analyzer and the launcher share.
    dead = dict(pods[0], bridge_down_decisions_a=3)
    g = aggregate.summarize_games([dead])
    check("a pod's dead bridge is still counted", (g.get("pod"), g.get("bridge_down")) == (1, 1), str(g))
    seat_c = dict(pods[0], players=[dict(e, bridge_down_decisions=2, context_limit_decisions=1) if e["seat"] == "C"
                                    else e for e in pods[0]["players"]])
    check("seat C's lost decisions are the game's",
          (aggregate.bridge_down_decisions(seat_c), aggregate.context_limit_decisions(seat_c)) == (2, 1),
          str((aggregate.bridge_down_decisions(seat_c), aggregate.context_limit_decisions(seat_c))))
    seat_a = dict(pods[0], bridge_down_decisions_a=1, bridge_down_decisions_b=0,
                  players=[dict(e, bridge_down_decisions=1) if e["seat"] == "A" else e for e in pods[0]["players"]])
    check("a seat A count is not read twice", aggregate.bridge_down_decisions(seat_a) == 1,
          str(aggregate.bridge_down_decisions(seat_a)))
    check("a pod is a pod whatever type n_players has",
          aggregate.is_pod({"n_players": "4", "players": pods[0]["players"]})
          and not aggregate.is_pod({"n_players": "4"}) and not aggregate.is_pod({"n_players": 2}))
    sd = aggregate.served_differs
    check("a shorter asked id does not hide another model", sd("openrouter:vendor/name-6", "vendor/name-6-other"))
    check("a dated snapshot and a change of case are the model asked",
          not sd("openrouter:vendor/name-6", "vendor/name-6-2026-11-01")
          and not sd("openrouter:vendor/name-6", "vendor/name-6-20261101")
          and not sd("openrouter:Vendor/Name-6", "vendor/name-6") and not sd("openrouter:", "vendor/name-6"))
    with tempfile.TemporaryDirectory() as d:
        for i, x in enumerate(pods):
            write_jsonl(d, "game-%d-%d.jsonl" % (x["seed"], 1000 + i), [x])
        s = aggregate.build_summary(Path(d), 200, 1)
        check("the summary says how many pod games it left out", s.get("pod_games_left_out") == 4, str(s.keys()))
        buf = io.StringIO()
        with contextlib.redirect_stdout(buf):
            aggregate.print_human(s)
        out = buf.getvalue()
        check("the report says so in one line", out.count("pod game(s)") == 2
              and "4 pod game(s) of 3 or 4 players left out of every A-versus-B rate" in out, out)
        check("and prints no A-versus-B win rate", "Wilson95" not in out and "focal win rate" not in out, out)


def test_a_concession_is_a_loss_for_the_conceder_and_counted():
    """The seat may concede (design full-play #4): the winner field already scores it; the arm counts concessions."""
    games = [{"winner": "B", "controller_a": "llm", "controller_b": "ai", "conceded_a": True, "conceded_b": False},
             {"winner": "A", "controller_a": "llm", "controller_b": "ai"}]
    arms = aggregate.summarize_arms(games)
    a, b = arms[aggregate.arm_label(games[0], "a")], arms[aggregate.arm_label(games[0], "b")]
    check("the conceded game is A's loss", (a["wins"], a["games"]) == (1, 2), str(a))
    check("and B's win", (b["wins"], b["games"]) == (1, 2), str(b))
    check("A conceded once, B never", (a["conceded"], b["conceded"]) == (1, 0), "%s %s" % (a, b))


def test_a_file_with_no_game_line_scores_zero_in_the_strict_score():
    """A crash, kill or backstop timeout writes no game line and names no controller. Where the directory holds one
    condition and the seed holds no game line, the file is a started game that scores 0 in the strict score of both
    arms (docs/eval/SCORING.md, "Started games"): 4 decisive games (3 won) and 3 such files read 3/7."""
    with tempfile.TemporaryDirectory() as d:
        for i, w in enumerate("AAAB"):
            write_jsonl(d, "game-%d-1000.jsonl" % i, [decision_line("smart", 900), game_line(i, False, w, ctrl_b="ai")])
        for i in range(4, 7):
            write_jsonl(d, "game-%d-1000.jsonl" % i, [decision_line("smart", 900)])
        s = aggregate.build_summary(Path(d), resamples=50, bootstrap_seed=1)
        a = s["arms"][aggregate.arm_label(game_line(0, False, "A"), "a")]
        check("no game line: decisive win rate is 3/4", approx(a["win_rate"], 0.75), str(a))
        check("no game line: strict score is 3/7", approx(a["strict_score"], 3 / 7), str(a))
        check("no game line: started 7, crashed 3", (a["started"], a["crashed"]) == (7, 3), str(a))
        e = next(iter(s["experiments"]["by_id"].values()))["arms"][aggregate.arm_label(game_line(0, False, "A"), "a")]
        check("no game line: the lone experiment agrees", approx(e["strict_score"], 3 / 7), str(e))
        b = s["arms"]["ai"]
        check("no game line: identity B's arm is charged too", (b["started"], b["crashed"]) == (7, 3), str(b))


def test_a_crash_beside_its_replay_is_not_a_second_game():
    """Seeds 0-3 AAAB; seed 4 crashed (its log names the file), was left in place and replayed and won: 5 started
    games, strict 4/5. A file whose order no log names is not charged when its seed holds a game line either."""
    with tempfile.TemporaryDirectory() as d:
        for i, w in enumerate("AAAB"):
            write_jsonl(d, "game-%d-1000.jsonl" % i, [decision_line("smart", 900), game_line(i, False, w, ctrl_b="ai")])
        write_jsonl(d, "game-4-1000.jsonl", [decision_line("smart", 900)])
        Path(d, "game-4-0.log").write_text("[EVAL] jsonl game-4-1000.jsonl\n")
        write_jsonl(d, "game-4-2000.jsonl", [decision_line("smart", 900), game_line(4, False, "A", ctrl_b="ai")])
        write_jsonl(d, "game-3-999.jsonl", [decision_line("smart", 900)])      # no log names it; seed 3 has a line
        a = aggregate.build_summary(Path(d), resamples=50, bootstrap_seed=1)["arms"][
            aggregate.arm_label(game_line(0, False, "A"), "a")]
        check("crash + replay: strict 4/5", approx(a["strict_score"], 4 / 5), str(a))
        check("crash + replay: nothing charged", a["crashed"] == 0, str(a))


def test_a_crash_of_a_mixed_directory_is_charged_to_no_experiment():
    """--experiment selects one condition of a mixed directory; the crash's condition is still unknown."""
    with tempfile.TemporaryDirectory() as d:
        write_jsonl(d, "game-1-1000.jsonl", [decision_line("smart", 900), game_line(1, False, "A", ctrl_b="ai")])
        write_jsonl(d, "game-2-1000.jsonl", [decision_line("smart", 900),
                                             game_line(2, True, "A", ctrl_b="ai", smart_a="other")])
        # On seed 1, played in one of two orders: placed among all the lines it would be unplaced; it is nobody's.
        write_jsonl(d, "game-1-500.jsonl", [decision_line("smart", 900)])
        s = aggregate.build_summary(Path(d), resamples=50, bootstrap_seed=1)
        ids = s["experiments"]["order"]
        check("mixed: a crash of unknown condition is not placed either", s["games"]["unplaced_no_game_line"] == 0,
              str(s["games"]))
        check("mixed: two conditions", len(ids) == 2, str(ids))
        check("mixed: the crash is counted as uncharged", s["games"]["uncharged_no_game_line"] == 1, str(s["games"]))
        check("mixed: and named in a warning", any("charged to no experiment" in w for w in s["warnings"]),
              str(s["warnings"]))
        for eid in ids:
            sel = aggregate.build_summary(Path(d), resamples=50, bootstrap_seed=1, experiment=eid)
            charged = sum(a["crashed"] for a in sel["arms"].values())
            check("mixed: --experiment %s charges no crash" % eid[:6], charged == 0, str(sel["arms"]))
        own = [a["crashed"] for e in s["experiments"]["by_id"].values() for a in e["arms"].values()]
        check("mixed: no experiment's own arms charge it", own and all(c == 0 for c in own), str(own))


def _arm_a(d):
    s = aggregate.build_summary(Path(d), resamples=50, bootstrap_seed=1)
    return s, s["arms"][aggregate.arm_label(game_line(0, False, "A"), "a")]


def test_a_crash_no_log_places_on_a_seed_with_a_line_is_counted_and_warned():
    """A paired directory with no logs: seed 3's swapped game crashed. The file could be the other order's crash or
    an earlier attempt of the played one; it is not charged, but counted, and the strict score is an upper bound."""
    with tempfile.TemporaryDirectory() as d:
        for i in range(4):
            write_jsonl(d, "game-%d-100.jsonl" % i, [decision_line("smart", 900), game_line(i, False, "A", ctrl_b="ai")])
            if i < 3:
                write_jsonl(d, "game-%d-200.jsonl" % i, [decision_line("smart", 900), game_line(i, True, "A", ctrl_b="ai")])
        write_jsonl(d, "game-3-300.jsonl", [decision_line("smart", 900)])
        s, a = _arm_a(d)
        check("unplaced: started 7, not charged", (a["started"], a["crashed"]) == (7, 0), str(a))
        check("unplaced: counted", s["games"]["unplaced_no_game_line"] == 1, str(s["games"]))
        check("unplaced: warned as an upper bound", any("upper bound" in w for w in s["warnings"]), str(s["warnings"]))


def test_the_crash_rule_s_guards():
    """Each guard of aggregate.place_crashes, one case each."""
    with tempfile.TemporaryDirectory() as d:
        # A crash its log names for the unplayed order of a seed that has a line: a started game.
        write_jsonl(d, "game-4-100.jsonl", [decision_line("smart", 900), game_line(4, False, "A", ctrl_b="ai")])
        write_jsonl(d, "game-4-200.jsonl", [decision_line("smart", 900)])
        Path(d, "game-4-1.log").write_text("[EVAL] jsonl game-4-200.jsonl\n")
        # A file with no seed in its name: never charged.
        write_jsonl(d, "game-x-1.jsonl", [decision_line("smart", 900)])
        # Three files on a seed with no line, one of them named by its log (swapped): at most two (two seat orders),
        # the named one among them.
        for name in ("game-9-1.jsonl", "game-9-2.jsonl", "game-9-3.jsonl"):
            write_jsonl(d, name, [decision_line("smart", 900)])
        Path(d, "game-9-1.log").write_text("[EVAL] jsonl game-9-3.jsonl\n")
        s, a = _arm_a(d)
        check("guards: started 1 played + 1 named + 2 on seed 9", (a["started"], a["crashed"]) == (4, 3), str(a))
        exp = aggregate.parse_dir_full(Path(d))
        charged = aggregate.charged_crashes(exp["experiments"][0]["games"], exp["crashed"], Path(d))
        check("guards: the no-seed file is never charged", all(c.get("seed") is not None for c in charged), str(charged))
        check("guards: the named seed-9 crash is one of the two",
              any(c["seed"] == 9 and c["swap"] is True for c in charged), str(charged))


def test_an_unpaired_directory_charges_one_crash_per_seed():
    """No swapped game line, no named crash: one seat order per seed, so a slot that crashed twice is one game."""
    with tempfile.TemporaryDirectory() as d:
        write_jsonl(d, "game-1-100.jsonl", [decision_line("smart", 900), game_line(1, False, "A", ctrl_b="ai")])
        write_jsonl(d, "game-2-100.jsonl", [decision_line("smart", 900)])
        write_jsonl(d, "game-2-200.jsonl", [decision_line("smart", 900)])
        s, a = _arm_a(d)
        check("unpaired: started 1 + 1", (a["started"], a["crashed"]) == (2, 1), str(a))
        check("unpaired: the file past the cap may be the other order's crash: unplaced",
              s["games"]["unplaced_no_game_line"] == 1, str(s["games"]))


def test_a_crash_beside_a_seed_played_in_every_order_is_skipped_silently():
    """An earlier attempt on a seed whose every seat order has a line: the strict score is exact, nothing is unplaced
    or warned. (a) unpaired, seeds 0-2, an old crash on seed 1 whose log names the replay; (b) paired, seed 1 played in
    both orders beside an old crash."""
    with tempfile.TemporaryDirectory() as d:
        for i in range(3):
            write_jsonl(d, "game-%d-100.jsonl" % i, [decision_line("smart", 900), game_line(i, False, "A", ctrl_b="ai")])
        write_jsonl(d, "game-1-50.jsonl", [decision_line("smart", 900)])
        Path(d, "game-1-0.log").write_text("[EVAL] jsonl game-1-100.jsonl\n")
        s, a = _arm_a(d)
        check("every order (unpaired): started 3", (a["started"], a["crashed"]) == (3, 0), str(a))
        check("every order (unpaired): unplaced 0", s["games"]["unplaced_no_game_line"] == 0, str(s["games"]))
        check("every order (unpaired): no warning", not any("upper bound" in w for w in s["warnings"]), str(s["warnings"]))
    with tempfile.TemporaryDirectory() as d:
        _paired_lines(d, range(3))
        write_jsonl(d, "game-1-50.jsonl", [decision_line("smart", 900)])
        s, a = _arm_a(d)
        check("every order (paired): started 6", (a["started"], a["crashed"]) == (6, 0), str(a))
        check("every order (paired): unplaced 0", s["games"]["unplaced_no_game_line"] == 0, str(s["games"]))
        check("every order (paired): no warning", not any("upper bound" in w for w in s["warnings"]), str(s["warnings"]))


def _paired_lines(d, seeds):
    for i in seeds:
        for swap, n in ((False, 100), (True, 200)):
            write_jsonl(d, "game-%d-%d.jsonl" % (i, n), [decision_line("smart", 900), game_line(i, swap, "A", ctrl_b="ai")])


def _line(d, seed):
    write_jsonl(d, "game-%d-100.jsonl" % seed, [decision_line("smart", 900), game_line(seed, False, "A", ctrl_b="ai")])


def _no_line(d, name):
    write_jsonl(d, name, [decision_line("smart", 900)])


def _log(d, seed, swap, names):
    Path(d, "game-%d-%d.log" % (seed, 1 if swap else 0)).write_text("[EVAL] jsonl %s\n" % names)


# One case per row of the placement table (docs/eval/SCORING.md, "Started games"): the directory, then the expected
# (started, crashed, unplaced) of arm A. A warning is given exactly when something is unplaced.
PLACEMENT_ROWS = [
    ("named, its slot has a line: skipped", lambda d: (_line(d, 0), _no_line(d, "game-0-50.jsonl"),
                                                      _log(d, 0, False, "game-0-50.jsonl")), (1, 0, 0)),
    ("named, its slot has no line: charged", lambda d: (_line(d, 0), _no_line(d, "game-1-50.jsonl"),
                                                       _log(d, 1, True, "game-1-50.jsonl")), (2, 1, 0)),
    ("unnamed, every order played, paired: skipped", lambda d: (_paired_lines(d, [0]), _no_line(d, "game-0-50.jsonl")),
     (2, 0, 0)),
    ("unnamed, unpaired, a log names the line: skipped", lambda d: (_line(d, 0), _log(d, 0, False, "game-0-100.jsonl"),
                                                                    _no_line(d, "game-0-50.jsonl")), (1, 0, 0)),
    ("unnamed, unpaired, no log names the line: unplaced", lambda d: (_line(d, 0), _no_line(d, "game-0-50.jsonl")),
     (1, 0, 1)),
    ("unnamed, a seed missing an order: unplaced", lambda d: (_paired_lines(d, [0]), _line(d, 1),
                                                              _no_line(d, "game-1-50.jsonl")), (3, 0, 1)),
    ("unnamed, the missing order charged to a named file: skipped",
     lambda d: (_line(d, 1), _no_line(d, "game-1-60.jsonl"), _log(d, 1, True, "game-1-60.jsonl"),
                _no_line(d, "game-1-50.jsonl")), (2, 1, 0)),
    ("unnamed, no line on the seed: charged per order", lambda d: (_paired_lines(d, [0]), _no_line(d, "game-7-1.jsonl"),
                                                                   _no_line(d, "game-7-2.jsonl")), (4, 2, 0)),
    ("unnamed, past both charged orders: skipped",
     lambda d: (_paired_lines(d, [0]), [_no_line(d, "game-7-%d.jsonl" % k) for k in (1, 2, 3)]), (4, 2, 0)),
    ("unnamed, past the one order of an unpaired experiment: unplaced",
     lambda d: (_line(d, 0), _log(d, 0, False, "game-0-100.jsonl"), _no_line(d, "game-7-1.jsonl"),
                _no_line(d, "game-7-2.jsonl")), (2, 1, 1)),
    # Audit 16: not a slot, so never charged, and not proven an earlier attempt, so unplaced (was dropped).
    ("no seed in the name: not a slot, unplaced", lambda d: (_line(d, 0), _no_line(d, "game-x-1.jsonl")), (1, 0, 1)),
]


def test_a_crash_with_no_seed_is_returned_unplaced():
    """Audit 16 item 5: a file with no game line and no seed is not a slot of any seed, so it is never charged; the
    docstring says every file not charged and not proven an earlier attempt is unplaced, but it was dropped."""
    with tempfile.TemporaryDirectory() as d:
        write_jsonl(d, "game-4-100.jsonl", [decision_line("smart", 900), game_line(4, False, "A", ctrl_b="ai")])
        write_jsonl(d, "game-x-1.jsonl", [decision_line("smart", 900)])
        exp = aggregate.parse_dir_full(Path(d))
        crashed = [c for c in exp["crashed"] if c.get("seed") is None]
        check("no-seed fixture: one crashed file with no seed", len(crashed) == 1, str(exp["crashed"]))
        charged, unplaced = aggregate.place_crashes(exp["experiments"][0]["games"], exp["crashed"], Path(d))
        check("no-seed crash: never charged", charged == [], str(charged))
        check("no-seed crash: returned unplaced", [c.get("_file") for c in unplaced] == ["game-x-1.jsonl"],
              str(unplaced))


def test_the_placement_table_one_case_per_row():
    for row, build, want in PLACEMENT_ROWS:
        with tempfile.TemporaryDirectory() as d:
            build(d)
            s, a = _arm_a(d)
            got = (a["started"], a["crashed"], s["games"]["unplaced_no_game_line"])
            check("table: " + row, got == want, "%s != %s %s" % (got, want, s["games"]))
            warned = any("may be an upper bound" in w for w in s["warnings"])
            check("table: " + row + " (warned only when unplaced)", warned == (want[2] > 0), str(s["warnings"]))


def test_a_swapped_line_makes_two_seat_orders_per_unplayed_seed():
    """Paired lines on seeds 0-2 and no logs: two files with no line on seed 7 are both started games."""
    with tempfile.TemporaryDirectory() as d:
        _paired_lines(d, range(3))
        write_jsonl(d, "game-7-1.jsonl", [decision_line("smart", 900)])
        write_jsonl(d, "game-7-2.jsonl", [decision_line("smart", 900)])
        write_jsonl(d, "game-7-3.jsonl", [decision_line("smart", 900)])
        s, a = _arm_a(d)
        check("swapped line: started 6 + 2", (a["started"], a["crashed"]) == (8, 2), str(a))
        check("swapped line: a third file past both charged orders is not unplaced",
              s["games"]["unplaced_no_game_line"] == 0, str(s["games"]))


def test_a_crash_counts_once_per_identity_when_both_share_a_label():
    """A mirror of one model: a played game adds 2 to the shared arm's started, and so does a charged crash."""
    with tempfile.TemporaryDirectory() as d:
        write_jsonl(d, "game-1-1000.jsonl", [decision_line("smart", 900),
                                             game_line(1, False, "A", ctrl_b="llm", smart_b="haiku")])
        write_jsonl(d, "game-2-1000.jsonl", [decision_line("smart", 900)])
        arms = aggregate.build_summary(Path(d), resamples=50, bootstrap_seed=1)["arms"]
        check("shared label: one arm", len(arms) == 1, str(arms))
        a = next(iter(arms.values()))
        check("shared label: started 2 + 2", (a["started"], a["crashed"]) == (4, 2), str(a))


def test_a_game_that_lost_decisions_to_a_dead_bridge_is_invalid():
    """Issue #369: a provider answering 402 to every call left the seat passing; the game was scored
    decisive. The game line's bridge_down_decisions_a/_b make it invalid; a line from before the field
    is judged by the transport failures in its paired log, never by its (bridge-down) rows; a game with
    no lost decision is unchanged."""
    with tempfile.TemporaryDirectory() as d:
        dead = dict(game_line(1, False, "B", ctrl_b="ai"), bridge_down_decisions_a=21, bridge_down_decisions_b=0,
                    circuit_breaker_trips_a=1, circuit_breaker_trips_b=0)
        healthy = dict(game_line(1, True, "A", ctrl_b="ai"), bridge_down_decisions_a=0, bridge_down_decisions_b=0,
                       circuit_breaker_trips_a=0, circuit_breaker_trips_b=0)
        legacy_dead = game_line(2, False, "B", ctrl_b="ai")
        legacy_ok = game_line(2, True, "B", ctrl_b="ai")
        write_jsonl(d, "game-1-1000.jsonl", [decision_line("smart", 900), dead])
        write_jsonl(d, "game-1-1001.jsonl", [decision_line("smart", 900), healthy])
        write_jsonl(d, "game-2-1000.jsonl", [decision_line("auto", 0, fallback="play(bridge-down)->PASS"),
                                             legacy_dead])
        Path(d, "game-2-0.log").write_text(LOG_402)
        # A model that answered with nothing: (bridge-down) rows, but no transport failure in its log.
        write_jsonl(d, "game-2-1001.jsonl", [decision_line("auto", 0, fallback="play(bridge-down)->PASS"), legacy_ok])
        Path(d, "game-2-1.log").write_text(LOG_NON_ANSWER)
        s = aggregate.build_summary(Path(d), 200, 1)
        g = s["games"]
        check("a bridge-down game is not decisive", g["decisive"] == 2, str(g))
        check("both bridge-down games are invalid", g["invalid"] == 2, str(g))
        check("and counted as lost to the bridge", g.get("bridge_down") == 2, str(g))
        arm = s["arms"][aggregate.arm_label(healthy, "a")]
        check("the win rate is over the games the model played", (arm["wins"], arm["games"]) == (1, 2), str(arm))
        check("the warning names the game", any("dead model bridge" in w for w in s["warnings"]), str(s["warnings"]))
        check("the recorded winner is kept on the line", dead["winner"] == "B")
        check("a healthy line counts nothing", aggregate.bridge_down_decisions(healthy) == 0)
        check("a line carrying the field is judged by it", aggregate.bridge_down_decisions(dead, d) == 21)
        check("the strict score leaves the dead games out of started", arm["started"] == 2, str(arm))


def test_a_game_that_lost_decisions_to_the_context_limit_is_invalid_under_its_own_name():
    """A decision lost to the model's context window is not the model's: the game is left out exactly as a dead-bridge
    one is, counted as context_limit, not bridge_down. A line with 0 or without the fields is scored as before."""
    with tempfile.TemporaryDirectory() as d:
        lost = dict(game_line(1, False, "B", ctrl_b="ai"), bridge_down_decisions_a=0, bridge_down_decisions_b=0,
                    context_limit_decisions_a=1, context_limit_decisions_b=0)
        zero = dict(game_line(1, True, "A", ctrl_b="ai"), context_limit_decisions_a=0, context_limit_decisions_b=0)
        absent = game_line(2, False, "A", ctrl_b="ai")
        for name, line in (("game-1-1000.jsonl", lost), ("game-1-1001.jsonl", zero), ("game-2-1000.jsonl", absent)):
            write_jsonl(d, name, [decision_line("smart", 900), line])
        g = aggregate.build_summary(Path(d), 200, 1)["games"]
        check("a context-limit game is not decisive", g["decisive"] == 2, str(g))
        check("it is counted under its own name", g.get("context_limit") == 1 and not g.get("bridge_down"), str(g))
        check("and is unscorable", aggregate.unscorable(lost) and not aggregate.unscorable(zero)
              and not aggregate.unscorable(absent))
        check("its own count", aggregate.context_limit_decisions(lost) == 1 and aggregate.context_limit_decisions(absent) == 0)


def test_a_game_whose_log_failed_to_write_is_invalid():
    """Issue #427: a row that failed to write (a full disk) may have cut the log, so the game line says
    eval_log_write_failed and the game is in no score, as a dead-bridge game is."""
    with tempfile.TemporaryDirectory() as d:
        cut = dict(game_line(1, False, "B", ctrl_b="ai"), eval_log_write_failed=True)
        clean = dict(game_line(1, True, "A", ctrl_b="ai"), eval_log_write_failed=False)
        write_jsonl(d, "game-1-1000.jsonl", [decision_line("smart", 900), cut])
        write_jsonl(d, "game-1-1001.jsonl", [decision_line("smart", 900), clean])
        s = aggregate.build_summary(Path(d), 200, 1)
        g = s["games"]
        check("a game with a failed log write is not decisive", g["decisive"] == 1, str(g))
        check("it is invalid and counted as such", (g["invalid"], g.get("log_write_failed")) == (1, 1), str(g))
        arm = s["arms"][aggregate.arm_label(clean, "a")]
        check("the win rate is over the games with a whole log", (arm["wins"], arm["games"], arm["started"]) == (1, 1, 1),
              str(arm))
        check("the warning names the game", any("failed to write" in w for w in s["warnings"]), str(s["warnings"]))
        check("the reader says so", aggregate.log_write_failed(cut) and not aggregate.log_write_failed(clean))
        check("a line from before the key is not refused", not aggregate.log_write_failed(game_line(2, False, "A")))
        check("the scored winner is invalid", aggregate.scored_winner(cut) == "invalid")


def test_an_old_line_is_judged_by_the_transport_failures_in_its_log():
    """A lost decision is an ask whose LAST attempt failed in transport: an HTTP error that is not a routing or
    function-calling refusal, an IO error, a connection that sent nothing. Recovered failures and the model's own
    non-answers and timeouts count nothing."""
    check("402 on every attempt is one lost decision", aggregate.log_bridge_down(LOG_402) == 1)
    check("twice that is two", aggregate.log_bridge_down(LOG_402 + LOG_402) == 2)
    check("non-answers and a timeout are the model's", aggregate.log_bridge_down(LOG_NON_ANSWER) == 0)
    check("recovered failures lose nothing", aggregate.log_bridge_down(LOG_RECOVERED) == 0)
    check("refusals, a request deadline and unreadable replies are answers; an IO error, a silent connection and a "
          "connect timeout are not", aggregate.log_bridge_down(LOG_REFUSALS) == 3,
          str(aggregate.log_bridge_down(LOG_REFUSALS)))
    check("a last attempt with no outcome line before the seat's next line counts nothing",
          aggregate.log_bridge_down(LOG_SILENT_LAST) == 0, str(aggregate.log_bridge_down(LOG_SILENT_LAST)))
    with tempfile.TemporaryDirectory() as d:
        write_jsonl(d, "game-5-1000.jsonl", [decision_line("auto", 0, fallback="play(bridge-down)->PASS"),
                                             game_line(5, False, "A")])
        check("an old line with no log counts nothing", aggregate.bridge_down_decisions(game_line(5, False, "A"), d) == 0)
        Path(d, "game-5-0.log").write_text(LOG_402)
        check("its paired log is read", aggregate.bridge_down_decisions(game_line(5, False, "A"), d) == 1)
        check("the other seat order's log is not", aggregate.bridge_down_decisions(game_line(5, True, "A"), d) == 0)
        # A log that names its game file wins over the seat-order name (a launcher that named the logs otherwise).
        Path(d, "game-5-1.log").write_text("[EVAL] jsonl game-5-2000.jsonl\n" + LOG_402)
        named = dict(game_line(5, False, "A"), _file="game-5-2000.jsonl")
        check("the log naming the game file is the pair", aggregate.paired_log(named, d) == Path(d, "game-5-1.log"))
    with tempfile.TemporaryDirectory() as d:
        # Two game files of one seed and seat order, one log naming the second: it is the second's, never the first's.
        Path(d, "game-7-0.log").write_text("[EVAL] jsonl game-7-2000.jsonl\n" + LOG_402)
        first = dict(game_line(7, False, "A"), _file="game-7-1000.jsonl")
        second = dict(game_line(7, False, "A"), _file="game-7-2000.jsonl")
        check("a log that names another game file is not this game's", aggregate.paired_log(first, d) is None)
        check("so the first game counts nothing", aggregate.bridge_down_decisions(first, d) == 0)
        check("the second counts its 402s", aggregate.bridge_down_decisions(second, d) == 1)
    seat_with_slash = LOG_SILENT_LAST.replace("Seat", "R/G")
    check("a seat name with a slash bounds its own asks", aggregate.log_bridge_down(seat_with_slash) == 0,
          str(aggregate.log_bridge_down(seat_with_slash)))


def test_a_dead_bridge_on_either_identity_or_either_swap_twin_is_left_out():
    """Identity B's count counts too; a seed whose swap twin lost decisions to the bridge is not a usable pair."""
    with tempfile.TemporaryDirectory() as d:
        b_dead = dict(game_line(1, False, "A", ctrl_b="ai"), bridge_down_decisions_a=0, bridge_down_decisions_b=2)
        twin = dict(game_line(1, True, "A", ctrl_b="ai"), bridge_down_decisions_a=0, bridge_down_decisions_b=0)
        ok1 = dict(game_line(2, False, "A", ctrl_b="ai"), bridge_down_decisions_a=0, bridge_down_decisions_b=0)
        ok2 = dict(ok1, swap=True, winner="B")
        write_jsonl(d, "game-1-1000.jsonl", [b_dead])
        write_jsonl(d, "game-1-1001.jsonl", [twin])
        write_jsonl(d, "game-2-1000.jsonl", [ok1])
        write_jsonl(d, "game-2-1001.jsonl", [ok2])
        s = aggregate.build_summary(Path(d), 200, 1)
        check("identity B's count makes the game invalid", s["games"].get("bridge_down") == 1, str(s["games"]))
        p = s["paired"]
        check("the dead twin's seed is excluded as non-decisive",
              p.get("n_pairs_excluded_nondecisive") == 1 and p.get("n_pairs_used") == 1, str(p))


def test_the_gates_are_over_the_scored_games():
    """A dead-bridge game's fallbacks are the bridge's, not the harness's choices: the fallback and
    harness-decided gates read the games a score is taken over."""
    with tempfile.TemporaryDirectory() as d:
        dead = dict(game_line(1, False, "B", ctrl_b="ai"), bridge_down_decisions_a=30, bridge_down_decisions_b=0)
        ok = dict(game_line(1, True, "A", ctrl_b="ai"), bridge_down_decisions_a=0, bridge_down_decisions_b=0)
        seat = dict(seat="mono-red")       # the llm identity's deck name, so the gate attributes the rows
        write_jsonl(d, "game-1-1000.jsonl", [dict(decision_line("auto", 0, fallback="play(bridge-down)->PASS"),
                                                  **seat)] * 30 + [dead])
        write_jsonl(d, "game-1-1001.jsonl", [dict(decision_line("smart", 900), **seat)] * 30 + [ok])
        fg = aggregate.build_summary(Path(d), 200, 1)["fallback_gate"]
        check("the dead game's fallbacks do not fail the gate", fg["failed"] is False, str(fg))
        check("the gate read the scored game's rows", fg.get("n_llm_decisions") == 30, str(fg))


def test_the_gates_leave_out_a_cut_log_games_fallbacks():
    """Issue #427: a game whose log failed to write is in no score, so its fallbacks are in no gate either."""
    with tempfile.TemporaryDirectory() as d:
        cut = dict(game_line(1, False, "B", ctrl_b="ai"), eval_log_write_failed=True)
        ok = dict(game_line(1, True, "A", ctrl_b="ai"), eval_log_write_failed=False)
        seat = dict(seat="mono-red")
        write_jsonl(d, "game-1-1000.jsonl", [dict(decision_line("auto", 0, fallback="play(bridge-down)->PASS"),
                                                  **seat)] * 30 + [cut])
        write_jsonl(d, "game-1-1001.jsonl", [dict(decision_line("smart", 900), **seat)] * 30 + [ok])
        fg = aggregate.build_summary(Path(d), 200, 1)["fallback_gate"]
        check("the cut game's fallbacks do not fail the gate", fg["failed"] is False, str(fg))
        check("the gate read the whole-log game's rows", fg.get("n_llm_decisions") == 30, str(fg))
    check("one predicate: a routing refusal, a dead bridge or a cut log is not fully played",
          [bool(aggregate.lost_decisions(r)) for r in ({"routing_refusals": 2}, {"bridge_down_decisions": 1},
                                                        {"eval_log_write_failed": True}, {"eval_log_write_failed": False}, {})]
          == [True, True, True, False, False])


# -------------------------------------------- pins found by mutation testing
# (eval/research/2026-11-08-scorer-mutation.md): each fails on the mutant named in its comment.

def _cli(args):
    return subprocess.run([sys.executable, str(evalpath.EVAL / "aggregate.py")] + args, capture_output=True, text=True)


def _fallback_block(d, n_fallback, n_clean=5):
    g = game_line(1, False, "A")
    g["deck_a"], g["deck_b"] = "Identity-A", "Identity-B"
    lines = [g]
    lines += [{"t": "decision", "seat": "Identity-A", "tier": "smart", "type": "play", "fallback": None}
              for _ in range(n_clean)]
    lines += [{"t": "decision", "seat": "Identity-A", "tier": "auto", "type": "play", "fallback": "cli-timeout"}
              for _ in range(n_fallback)]
    write_jsonl(d, "game-1-1000.jsonl", lines)


def test_a_fallback_rate_exactly_at_the_ceiling_passes():
    # `rate > max_rate` -> `>=` failed a block sitting on the ceiling
    with tempfile.TemporaryDirectory() as d:
        _fallback_block(d, 5)
        fg = aggregate.build_summary(Path(d), 50, 1, max_fallback_rate=0.5)["fallback_gate"]
        check("5 of 10 against a 0.5 ceiling passes", fg["failed"] is False and approx(fg["fallback_rate"], 0.5), str(fg))
        fg = aggregate.build_summary(Path(d), 50, 1, max_fallback_rate=0.49)["fallback_gate"]
        check("5 of 10 against a 0.49 ceiling fails", fg["failed"] is True, str(fg))


def test_the_command_exits_2_on_the_fallback_gate_and_0_below_it():
    # the `if fg["failed"]` guards and their exit codes had no test
    with tempfile.TemporaryDirectory() as d:
        _fallback_block(d, 5)
        bad = _cli([d, "--resamples", "20", "--max-fallback-rate", "0.1"])
        check("fallback gate exits 2 and says so", bad.returncode == 2 and "FAILED FALLBACK GATE" in bad.stderr,
              "%s %s" % (bad.returncode, bad.stderr[-200:]))
        ok = _cli([d, "--resamples", "20", "--max-fallback-rate", "0.9"])
        check("under the ceiling exits 0", ok.returncode == 0 and "FAILED" not in ok.stderr, str(ok.returncode))


def test_the_command_exits_4_on_the_harness_decided_gate():
    with tempfile.TemporaryDirectory() as d:
        g = game_line(3, False, "A")
        g["deck_a"], g["deck_b"] = "Identity-A", "Identity-B"
        lines = [g] + [{"t": "decision", "seat": "Identity-A", "tier": "smart", "type": "play", "fallback": None}
                       for _ in range(96)]
        lines += [{"t": "decision", "seat": "Identity-A", "tier": "auto", "type": "play",
                   "fallback": "play(turn-cap)->PASS"} for _ in range(4)]    # 4 of 100 over the 2% ceiling
        write_jsonl(d, "game-3-1000.jsonl", lines)
        r = _cli([d, "--resamples", "20", "--max-fallback-rate", "0.9"])
        check("harness-decided gate exits 4", r.returncode == 4 and "FAILED HARNESS-DECIDED GATE" in r.stderr,
              "%s %s" % (r.returncode, r.stderr[-200:]))


def test_the_command_exits_6_when_a_sanity_arm_is_missing():
    # `if sanity is not None and sanity["missing"]` and the sanity guard: a block with no arms is not a clean one
    with tempfile.TemporaryDirectory() as d:
        _fallback_block(d, 0)
        r = _cli([d, "--resamples", "20", "--sanity-arms"])
        check("a missing sanity arm exits 6", r.returncode == 6, "%s %s" % (r.returncode, r.stderr[-200:]))
        check("without --sanity-arms the same block exits 0", _cli([d, "--resamples", "20"]).returncode == 0)


def test_a_fallback_on_a_smart_or_fast_tier_counts_toward_the_gate():
    # `elif tier in ("smart", "fast") and fallback is not None: numer += 1` -> `+= 0`: only the auto tier was pinned
    for tier in ("smart", "fast"):
        with tempfile.TemporaryDirectory() as d:
            g = game_line(1, False, "A")
            g["deck_a"], g["deck_b"] = "Identity-A", "Identity-B"
            lines = [g] + [{"t": "decision", "seat": "Identity-A", "tier": tier, "type": "play", "fallback": fb}
                           for fb in [None] * 6 + ["parse-error"] * 4]
            write_jsonl(d, "game-1-1000.jsonl", lines)
            fg = aggregate.build_summary(Path(d), 50, 1, max_fallback_rate=0.1)["fallback_gate"]
            check("%s-tier fallbacks are counted: 4 of 10" % tier, approx(fg["fallback_rate"], 0.4) and fg["failed"], str(fg))


def test_a_rerun_is_the_same_outcome_only_when_winner_and_turns_both_match():
    # `and` -> `or` called a different game length the same outcome (the report hides a conflict from it)
    cond = {f: "x" for f in aggregate.CONDITION_FIELDS}

    def dup(first, second):
        a = dict(game_line(2, False, first[0]), turns=first[1], _file="old")
        b = dict(game_line(2, False, second[0]), turns=second[1], _file="new")
        return aggregate._make_experiment([a, b], cond)["duplicates"][0]

    check("same winner, same turns is the same outcome", dup(("A", 9), ("A", 9))["same_outcome"] is True)
    check("same winner, other turns is not", dup(("A", 9), ("A", 12))["same_outcome"] is False)
    check("other winner, same turns is not, and conflicts", dup(("A", 9), ("B", 9))["same_outcome"] is False
          and dup(("A", 9), ("B", 9))["conflicting"] is True)


def test_one_experiment_is_labelled_single_condition():
    # `len(experiments) <= 1` -> `<= 0` labelled it with an empty string
    e = {"id": "e1", "condition": {f: "x" for f in aggregate.CONDITION_FIELDS}}
    check("a lone experiment reads (single condition)",
          aggregate.experiment_labels([e]) == {"e1": "(single condition)"})
    e2 = {"id": "e2", "condition": dict(e["condition"], **{aggregate.CONDITION_FIELDS[0]: "y"})}
    labels = aggregate.experiment_labels([e, e2])
    check("two experiments are named by the field that differs",
          aggregate.CONDITION_FIELDS[0] + "=y" in labels["e2"] and labels["e1"] != labels["e2"], str(labels))



def test_a_pod_whose_seat_c_plays_another_model_is_another_experiment():
    def pod(model):
        return {"t": "game", "n_players": 3, "players": [
            {"seat": "A", "controller": "ai"}, {"seat": "B", "controller": "ai"},
            {"seat": "C", "controller": "llm", "smart": model, "fast": model}]}
    one, two = aggregate.game_condition(pod("m1")), aggregate.game_condition(pod("m2"))
    check("a pod's model seat C is in its condition", one != two and one["models_cd"]["c"][0] == "m1")
    zero = {"t": "game", "n_players": 3, "players": [{"seat": "C", "controller": "ai", "smart": "none"}]}
    check("a pod with no model seat C or D keeps its condition", "models_cd" not in aggregate.game_condition(zero))
    labels = aggregate.experiment_labels([{"id": "e1", "condition": one}, {"id": "e2", "condition": two}])
    check("the two pods are labelled by seat C's models", "models_cd=" in labels["e1"], str(labels))


def test_a_pod_whose_seat_c_plays_at_another_effort_is_another_experiment():
    # MultiSeat writes each seat's reasoning_effort and temperature; seats A and B carry them as condition fields.
    def pod(**seat_c):
        return {"t": "game", "n_players": 3, "players": [
            {"seat": "A", "controller": "ai"}, {"seat": "B", "controller": "ai"},
            dict({"seat": "C", "controller": "llm", "smart": "m1", "fast": "m1"}, **seat_c)]}
    ids = [aggregate.experiment_id(aggregate.game_condition(pod(reasoning_effort=e, temperature="n/a")))
           for e in ("low", "high")]
    check("two efforts on seat C are two experiments", ids[0] != ids[1], str(ids))
    hot = aggregate.experiment_id(aggregate.game_condition(pod(reasoning_effort="low", temperature="0.7")))
    check("two temperatures on seat C are two experiments", hot != ids[0])
    # Pinned: the id a pod line written before the per-seat fields had (commit 3252378d).
    old = aggregate.experiment_id(aggregate.game_condition(pod()))
    check("a pod line without the fields keeps its id", old == "a7af97febdee", old)


# ------------------------------------------------------------- best-of-three matches (MATCH=bo3)

def match_file(d, seed, winners, swap=False, line=True, game_kw=None, millis=1000, **match_kw):
    """One match's game file as LlmSpikeHeadless writes it: a decision row and a game line per game (each with
    match_id, game_no, match), then the match line after the last game (unless line=False: an interrupted match)."""
    mid = "%d-%d" % (seed, 1 if swap else 0)
    rows = []
    for i, w in enumerate(winners):
        rows.append(dict(decision_line("smart", 900), game_no=i + 1))
        g = dict(game_line(seed, swap, w), match="bo3", match_id=mid, game_no=i + 1)
        g.update((game_kw or {}).get(i + 1, {}))
        rows.append(g)
    if line:
        decisive = [w for w in winners if w in ("A", "B")]
        m = {"t": "match", "match": "bo3", "match_id": mid, "seed": seed, "swap": swap, "games": len(winners),
             "wins_a": decisive.count("A"), "wins_b": decisive.count("B"), "game_winners": list(winners),
             "capped": False, "sideboarded_a": [0] * len(winners), "sideboarded_b": [0] * len(winners)}
        m["winner"] = "A" if m["wins_a"] >= 2 else "B" if m["wins_b"] >= 2 else None
        m.update(match_kw)
        rows.append(m)
    write_jsonl(d, "game-%d-%d.jsonl" % (seed, millis + (1 if swap else 0)), rows)


def test_a_single_game_keeps_its_experiment_id_and_never_pools_with_a_match():
    single = game_line(1, False, "A")
    # Pinned before the match field existed: a single game's condition (and so its id) is what it always was.
    check("a single game's experiment id is unchanged by the match field",
          aggregate.experiment_id(aggregate.game_condition(single)) == "b808077af45f",
          str(aggregate.experiment_id(aggregate.game_condition(single))))
    m = dict(single, match="bo3", match_id="1-0", game_no=1)
    check("a match game is another experiment", aggregate.game_condition(m) != aggregate.game_condition(single))
    check("match_id and game_no are identity, not condition",
          aggregate.game_condition(m) == aggregate.game_condition(dict(m, match_id="9-1", game_no=3)))


def test_the_match_block():
    with tempfile.TemporaryDirectory() as d:
        match_file(d, 7001, ["A", "A"])                                            # 2-0
        match_file(d, 7002, ["B", "A", "B"], sideboarded_a=[0, 2, 0])              # 2-1
        match_file(d, 7003, ["draw", "A", "B"], sideboarded_b=[0, 0, 1])           # nobody at two wins
        match_file(d, 7004, ["A"], line=False)                                     # interrupted
        match_file(d, 7005, ["A", "A"], game_kw={2: {"bridge_down_decisions_a": 1}})   # a game lost to a dead bridge
        s = aggregate.build_summary(Path(d), resamples=200, bootstrap_seed=1)
        m = s["matches"]
        check("one experiment holds every match game", s["experiments"]["n"] == 1, s["experiments"]["n"])
        check("per-game results count only the games of a scored match", s["games"]["total"] == 5, str(s["games"]))
        check("the unscored matches' games are counted apart", m["unscored_match_games"] == 5, str(m))
        check("matches played", m["played"] == 4, str(m))
        check("matches scored", m["scored"] == 2, str(m))
        check("match wins per seat", (m["wins_a"], m["wins_b"]) == (1, 1), str(m))
        check("match win rate and its interval", approx(m["win_rate_a"], 0.5)
              and m["wilson95_a"] == list(aggregate.wilson_ci(1, 2)), str(m))
        check("not scored, by reason", m["not_scored"] == {"no-winner": 1, "bridge-down": 1}, str(m))
        check("the interrupted match is incomplete, not scored", (m["incomplete"], m["incomplete_game_lines"]) == (1, 1), str(m))
        check("average games per match", approx(m["mean_games"], 2.5), str(m))
        check("sideboarding per seat", (m["sideboarded_a"], m["sideboarded_b"]) == (1, 1), str(m))
        out = subprocess.run([sys.executable, str(evalpath.EVAL / "aggregate.py"), d], capture_output=True, text=True)
        check("a match's games are not duplicates of each other", s["paired"].get("duplicate_combos", 0) == 0
              and not s["experiments"]["by_id"][s["experiments"]["order"][0]]["duplicates"], str(s["paired"]))
        check("the summary prints the match block", "=== matches (best of three) ===" in out.stdout, out.stdout[-800:])
        check("the summary names the incomplete match", "interrupted" in out.stdout, out.stdout[-800:])


def test_a_rerun_match_replaces_the_whole_old_match():
    # An old file with games B, A, B and a rerun with games A, A: the rerun's two games only, never the old game 3.
    with tempfile.TemporaryDirectory() as d:
        match_file(d, 7101, ["B", "A", "B"], millis=1000)
        match_file(d, 7101, ["A", "A"], millis=2000)
        s = aggregate.build_summary(Path(d), resamples=50, bootstrap_seed=1)
        x = s["experiments"]["by_id"][s["experiments"]["order"][0]]
        check("a rerun match keeps two games", x["n_games"] == 2, str(x["n_games"]))
        check("both kept games are the rerun's", s["games"]["total"] == 2 and s["arms"] and all(
            a["wins"] in (0, 2) for a in s["arms"].values()), str(s["arms"]))
        check("the old match's three games are dropped as duplicates",
              sorted(dd["dropped"] for dd in x["duplicates"]) == ["game-7101-1000.jsonl"] * 3, str(x["duplicates"]))
        out = subprocess.run([sys.executable, str(evalpath.EVAL / "aggregate.py"), d], capture_output=True, text=True)
        check("the old game 3 is named as dropped with no game in the rerun", "no game 3 in the rerun" in out.stdout,
              out.stdout[-1500:])


def test_a_match_that_is_not_scored_adds_nothing_to_the_per_game_table():
    with tempfile.TemporaryDirectory() as d:
        match_file(d, 7201, ["A", "A"])                                       # scored 2-0
        match_file(d, 7202, ["A", "B"], capped=True)                          # capped 1-1: not scored
        s = aggregate.build_summary(Path(d), resamples=50, bootstrap_seed=1)
        check("a capped 1-1 match adds no game", s["games"]["total"] == 2, str(s["games"]))
        check("its games are counted in one line", s["matches"]["unscored_match_games"] == 2, str(s["matches"]))
        check("no interval on a match experiment's games",
              all("wilson95" not in a for a in s["arms"].values()) and s["arms"], str(s["arms"]))
        check("no paired bootstrap on a match experiment", s["paired"].get("n_pairs_used", 0) == 0
              and "delta_ci95" not in s["paired"], str(s["paired"]))
        out = subprocess.run([sys.executable, str(evalpath.EVAL / "aggregate.py"), d], capture_output=True, text=True)
        body = out.stdout.split("=== matches (best of three) ===")[0]
        check("the match-games table is headed as a description", "a description, not a per-game score" in out.stdout,
              out.stdout[-1500:])
        table = out.stdout.split("--- match games")[1].split("===")[0] if "--- match games" in out.stdout else ""
        check("the match-games table prints no interval", table and "Wilson" not in table
              and "bootstrap" not in table, table)
        check("games of unscored matches: 2", "games of unscored matches: 2" in out.stdout, out.stdout[-1500:])
        check("no per-arm Wilson line anywhere but the match block", "Wilson95" not in body, body[-1500:])


def test_a_match_whose_game_lines_differ_from_its_match_line_is_not_scored():
    with tempfile.TemporaryDirectory() as d:
        match_file(d, 7301, ["A", "A"], games=3)                    # the match line says 3 games; 2 game lines
        match_file(d, 7302, ["B", "B"])
        s = aggregate.build_summary(Path(d), resamples=50, bootstrap_seed=1)
        m = s["matches"]
        check("a game-count mismatch is not scored, under its own reason",
              m["not_scored"] == {"game-count-mismatch": 1} and m["scored"] == 1, str(m))
        check("its games leave the per-game table", s["games"]["total"] == 2, str(s["games"]))


def test_a_directory_of_single_games_has_no_match_block():
    with tempfile.TemporaryDirectory() as d:
        write_jsonl(d, "game-1-1000.jsonl", [game_line(1, False, "A")])
        s = aggregate.build_summary(Path(d), resamples=50, bootstrap_seed=1)
        check("no match block for single games", s.get("matches") is None, str(s.get("matches")))


def main():
    test_wilson()
    test_p90()
    test_bootstrap_determinism()
    test_fixture_summary()
    test_identity_keyed_no_seat_flip()
    test_interleaved_and_duplicates()
    test_decision_round_trip()
    test_fallback_gate()
    test_a_crash_with_no_seed_is_returned_unplaced()
    test_an_llm_arm_with_games_and_no_matched_decisions_fails_the_gate()
    test_one_llm_game_with_no_matched_decision_fails_the_gate_among_others()
    test_harness_decided_gate()
    test_harness_decided_share_is_of_the_decisions_that_chose()
    test_strict_score_counts_every_started_game()
    test_a_concession_is_a_loss_for_the_conceder_and_counted()
    test_a_file_with_no_game_line_scores_zero_in_the_strict_score()
    test_a_crash_beside_its_replay_is_not_a_second_game()
    test_a_crash_of_a_mixed_directory_is_charged_to_no_experiment()
    test_a_crash_counts_once_per_identity_when_both_share_a_label()
    test_a_crash_no_log_places_on_a_seed_with_a_line_is_counted_and_warned()
    test_the_crash_rule_s_guards()
    test_an_unpaired_directory_charges_one_crash_per_seed()
    test_a_crash_beside_a_seed_played_in_every_order_is_skipped_silently()
    test_a_swapped_line_makes_two_seat_orders_per_unplayed_seed()
    test_the_placement_table_one_case_per_row()
    test_a_game_that_lost_decisions_to_a_dead_bridge_is_invalid()
    test_a_game_that_lost_decisions_to_the_context_limit_is_invalid_under_its_own_name()
    test_a_game_whose_log_failed_to_write_is_invalid()
    test_a_dead_bridge_on_either_identity_or_either_swap_twin_is_left_out()
    test_an_old_line_is_judged_by_the_transport_failures_in_its_log()
    test_the_gates_are_over_the_scored_games()
    test_the_gates_leave_out_a_cut_log_games_fallbacks()
    test_mixed_provenance()
    test_provenance_legacy_unknown()
    test_model_identity_attributable()
    test_model_identity_gate_fails_cited_unattributable()
    test_model_identity_exploratory_warns_only()
    test_model_identity_legacy_not_gated()
    test_model_identity_vacuous_without_llm_arm()
    test_a_pods_model_seat_c_is_judged_by_the_model_identity_gate()
    test_a_pods_seats_c_and_d_have_their_identity_in_the_tool_accounting()
    test_mixed_checkpoint_is_mixed_provenance()
    test_a_fallback_rate_exactly_at_the_ceiling_passes()
    test_a_pods_model_seats_c_and_d_are_judged_by_the_fallback_gate()
    test_a_repeat_does_not_trip_the_fallback_gate()
    test_the_command_exits_2_on_the_fallback_gate_and_0_below_it()
    test_the_command_exits_4_on_the_harness_decided_gate()
    test_the_command_exits_6_when_a_sanity_arm_is_missing()
    test_a_fallback_on_a_smart_or_fast_tier_counts_toward_the_gate()
    test_a_rerun_is_the_same_outcome_only_when_winner_and_turns_both_match()
    test_one_experiment_is_labelled_single_condition()
    test_a_pod_whose_seat_c_plays_another_model_is_another_experiment()
    test_a_pod_whose_seat_c_plays_at_another_effort_is_another_experiment()
    test_a_single_game_keeps_its_experiment_id_and_never_pools_with_a_match()
    test_the_match_block()
    test_a_rerun_match_replaces_the_whole_old_match()
    test_a_match_that_is_not_scored_adds_nothing_to_the_per_game_table()
    test_a_match_whose_game_lines_differ_from_its_match_line_is_not_scored()
    test_a_directory_of_single_games_has_no_match_block()
    test_every_rate_says_which_games_and_pairs_it_left_out_and_why()
    test_a_pods_games_are_left_out_of_the_two_player_win_rates()
    test_a_served_model_other_than_the_one_asked_is_noted_not_failed()
    test_a_seat_served_more_than_one_model_in_a_game_is_noted_not_failed()
    print()
    if FAILURES:
        print("FAILED: %d check(s): %s" % (len(FAILURES), ", ".join(FAILURES)))
        return 1
    print("All checks passed.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
