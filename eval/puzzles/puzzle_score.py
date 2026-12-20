#!/usr/bin/env python3
"""Score PUZ: one solver's attempts on one split of one frozen puzzle suite (docs/eval/PUZZLES.md).

    python3 eval/puzzles/puzzle_score.py --suite puzzles/suites/<suite>/suite.json --split open RESULTS...

RESULTS are puzzle-results.jsonl files (or directories holding them) written by LlmSpikePuzzle,
k attempts per puzzle (default 4, distinct seeds). Per puzzle, with c solves in k attempts:

  pass@1   = c/k                      (the headline ingredient)
  pass^j   = C(c,j)/C(k,j), j=2 and k (every one of j attempts solves: reliability)
  pass@k   = 1 if c > 0, at k > 1     (any of k solves: retries with the engine as an oracle verifier, a ceiling)
  solved   = c >= k/2
  margin   = pass@1 - random_rate     (random_rate = the puzzle's uniform-random solve rate)

Headline PUZ = mean over puzzles of margin, so a puzzle a coin flip solves earns almost nothing and
doing nothing scores about zero. Every aggregate is printed with its floor (the same number for the
random, PASS and first-option policies) and a 95% bootstrap CI over puzzles. The solved counts (and pass@1 at
k=1, where it is the solved share) also carry a Wilson interval: a bootstrap over puzzles reports 0 of 21 as
[0, 0], a certainty it does not have, where Wilson gives 0 to 3.2.

Paired mode (--paired-with B, and --against C D): two runs on the same puzzles of the same suite, split and k,
compared puzzle by puzzle. It prints the mean per-puzzle pass@1 difference B - A (or the difference of differences
(B - A) - (D - C)), its percentile bootstrap interval over puzzles (ids sorted, --paired-bootstrap resamples,
--paired-seed) and its clustered normal interval. Paired pass@k across two k (--paired-metric pass@k, --paired-k n)
is described in docs/eval/PUZZLES.md. What it cannot say: it resamples puzzles only (the attempt noise is inside each
per-puzzle rate), it does not correct for several comparisons, and result rows written before harness_epoch was
stamped cannot be told apart by epoch.

Twin pairing (--twin-results T, --twin-suite S): a twin puzzle is an original under invented card names
(puzzle_twin.py; its record names the original in `twin_of` and carries its split). T are the results of the same
solver on the twin suite S (default --suite: a suite holding originals and twins; score its originals with
--ids), same k. Per pair the original's pass@1 minus the twin's is the recall
gap (positive: knowing the cards helped); it prints the mean gap with a bootstrap interval over pairs, the pairs
solved only on the original and only on the twin (c >= k/2) with the exact McNemar p-value over those discordant
pairs, and the floors: a solver that does not read names has gap 0 (and as many discordant pairs each way), and each
trivial arm's own measured gap is printed beside it. Refuses a pair of runs under different conditions (solver,
epoch, k, engine, game cap, every BRIDGE_CONDITIONS key).

Refuses (exit 2) to: pool the open and held-out splits, mix suite versions or puzzle versions, mix solvers, game caps,
call deadlines or token caps, score a puzzle with fewer than k attempts, or score an unscoreable row or one that lost
decisions to a routing filter or a dead model bridge, or score (outside an --ids pilot) at a harness epoch with no
line verification of the suite, or one where an active puzzle of the split did not replay its line (E28:
`puzzle_baselines.py verify --record`, kept in verified/<suite>.json beside the suite). Stdlib only.
"""

import argparse
import json
import math
import random
import re
import sys
from collections import defaultdict
from pathlib import Path

import os
sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))  # eval/
import evalpath  # noqa: E402,F401  (every eval script folder on sys.path)
import puzzle_format as pf  # noqa: E402
from aggregate import bridge_down_decisions, context_limit_decisions, log_bridge_down, log_write_failed, lost_decisions, wilson_ci  # noqa: E402,F401


# Puzzle-row fields only some solvers carry, each a condition two attempts must share (key, what it is called).
BRIDGE_CONDITIONS = (("decisions_bridge_version", "decisions bridge versions"),
                     ("claude_cli_bridge_version", "claude-cli bridge versions"),
                     ("claude_cli_effort", "claude-cli efforts"),
                     ("claude_cli_thinking_tokens", "claude-cli thinking budgets"),
                     # The routing filters a puzzle run sent (puzzle_solve.py --max-price-at-list / --quantizations):
                     # what the model ran at (pr-review of #327).
                     ("openrouter_max_price", "routing filters (price ceilings)"),
                     ("openrouter_quantizations", "routing filters (precision lists)"),
                     # A development lane (owner, 2026-10-24: claude-cli:) is labelled so and never pooled with a score.
                     ("dev_lane", "development lanes"),
                     # From each puzzle's manifest record (load_rows): puzzle_solve.py --call-timeout-minutes, every
                     # tier's per-call deadline, and --max-tokens, the thinking budget (None: each model's own).
                     ("call_timeout_ms", "call deadlines"),
                     ("max_tokens", "token caps"),
                     # PROPOSE_ACTIONS (harness-epoch-74): the seat proposed its plays instead of picking from the menu.
                     ("propose_actions", "play interfaces (true: proposed plays, no menu)"),
                     # PROPOSE_AUDIT, the checker audit: a diagnostic that registers handles early, so a condition.
                     ("propose_audit", "checker audits (true: PROPOSE_AUDIT on)"),
                     # PROPOSE_TERSE (harness-epoch-80): a refused proposal was told only "ILLEGAL", not the rule.
                     ("propose_terse", "refusal texts (true: terse, no rule named)"),
                     # PROPOSE_NOTEBOOK (harness-epoch-81): a proposal decision listed the game's earlier refusals.
                     ("propose_notebook", "refusal notebooks (true: earlier refusals listed)"))

# A condition read from a puzzle's manifest when the directory has none (a baseline arm): not known, not "unset".
NO_MANIFEST = "n/a"


# The game cap every puzzle run played at before puzzle_solve.py --game-cap-minutes; a manifest without a record says so.
LEGACY_GAME_CAP_MS = 1800000


class Refused(Exception):
    """A request the scorer will not answer, because the answer would not mean what it says."""


# ------------------------------------------------------------------ per-puzzle math

def pass_hat(c, n, j):
    """C(c,j)/C(n,j): chance that j attempts drawn without replacement from n all succeed."""
    if j > n or j < 0:
        raise ValueError("pass^%d needs at least %d attempts, have %d" % (j, j, n))
    return math.comb(c, j) / math.comb(n, j)


def any_of(rate, k):
    """The chance a policy that solves an attempt with probability `rate` solves at least once in k attempts."""
    return 1 - (1 - rate) ** k


def p_solved_by_policy(rate, k):
    """Chance a policy with per-attempt solve rate `rate` gets c >= k/2 in k attempts (the
    'puzzles solved' floor for that policy)."""
    need = math.ceil(k / 2)
    return sum(math.comb(k, c) * rate ** c * (1 - rate) ** (k - c) for c in range(need, k + 1))


def bridge_down(row):
    """Decisions the attempt lost to a dead model bridge (issue #378): the row's own count, or on a row from before
    the field the transport failures in its puzzle's jvm.log (with_log_counts), which holds every attempt of it."""
    return bridge_down_decisions(row)


# lost_decisions(row), imported from aggregate: routing refusals, dead-bridge decisions, decisions lost to the model's
# context limit, a cut log. attempt_success refuses a row with any; a resume plays it again.


def with_log_counts(rows, puzzle_dir):
    """Tag each row from before bridge_down_decisions with its puzzle directory's jvm.log count (aggregate's reader
    for a game line from before its fields): the log is the puzzle's, not the attempt's, so a dead bridge in any
    attempt refuses them all. set_aside_partial renames the log with the rows, so they stay paired."""
    old = [r for r in rows if "bridge_down_decisions" not in r]
    log = Path(puzzle_dir) / "jvm.log"
    if old and log.is_file():
        n = log_bridge_down(log.read_text(encoding="utf-8", errors="replace"))
        for r in old:
            r["_bridge_down_log"] = n
    return rows


def attempt_success(row):
    """(success, note). A capped game counts as a failure (it cannot vanish); a solve decided by an
    empty-library deck-out is not evidence and counts as a failure; an unscoreable row and a replay are refused."""
    status = row.get("status")
    # A replay (ReplayBridge, a `replay:` solver) plays a recorded attempt's answers again: it measures the harness's
    # fidelity, never the model, so its row is no attempt even when it reproduced a solve (pr-review of #365).
    if row.get("replay_version"):
        raise Refused("row for %s (seed %s) is a replay (%s): a replay is not an attempt"
                      % (row.get("id"), row.get("seed"), row.get("replay_source") or "replay:"))
    if row.get("kind") == "probe":
        raise Refused("row for %s is a misreading probe (PZL_PROBE): a probe is no attempt" % row.get("id"))
    if status == "unscoreable":
        raise Refused("unscoreable row for %s (seed %s): the goal was not enforced, so this is a harness "
                      "defect, not a result" % (row.get("id"), row.get("seed")))
    if row.get("routing_refusals"):
        raise Refused("row for %s (seed %s): %s decisions lost under the routing filter (no endpoint it allows answered "
                      "after every retry), so they were not the model's; replay it with --resume"
                      % (row.get("id"), row.get("seed"), row["routing_refusals"]))
    if log_write_failed(row):
        raise Refused("row for %s (seed %s): a row of its log failed to write (disk full?), so the log may be cut; "
                      "replay it with --resume" % (row.get("id"), row.get("seed")))
    if bridge_down(row):
        raise Refused("row for %s (seed %s): %s decisions lost to a dead model bridge (a transport failure on every "
                      "retry: a 402, an outage)%s, so they were not the model's; replay it with --resume"
                      % (row.get("id"), row.get("seed"), bridge_down(row), "" if "bridge_down_decisions" in row
                         else " in its puzzle's jvm.log (a row from before the count)"))
    if context_limit_decisions(row):
        raise Refused("row for %s (seed %s): %s decisions lost to the model's context limit (a context-length refusal "
                      "even at the room the window leaves), so they were not the model's; replay it with --resume"
                      % (row.get("id"), row.get("seed"), context_limit_decisions(row)))
    if status == "invalid":
        return False, "capped"
    if status not in ("solved", "failed"):
        raise Refused("row for %s has unknown status %r" % (row.get("id"), status))
    if status == "solved" and row.get("tainted_by_deckout"):
        return False, "tainted"
    return status == "solved", None


# ------------------------------------------------------------------ loading

# The "Jev + search" lane's stamp on a jev: seat's bridge version (DecisionsBridge, JevSearch): exploratory only.
SEARCH_LANE = "+search="


def load_rows(paths):
    rows = []
    for p in paths:
        p = Path(p)
        files = sorted(p.rglob("puzzle-results.jsonl")) if p.is_dir() else [p]
        for f in files:
            if pf.write_failures(f.parent):
                raise Refused("%s: the JVM could not write a row of this puzzle (%s): its attempts are not all here; "
                              "play it again (issue #430)" % (f.parent, pf.write_failures(f.parent)[0]))
            record = record_of(f.parent)
            cap = None if record is None else record.get("game_cap_ms") or LEGACY_GAME_CAP_MS
            call, tokens = ((NO_MANIFEST, NO_MANIFEST) if record is None
                            else (record.get("call_timeout_ms"), record.get("max_tokens")))
            found = []
            for n, line in enumerate(f.read_text(encoding="utf-8").splitlines(), 1):
                line = line.strip()
                if not line:
                    continue
                try:
                    d = json.loads(line)
                except ValueError:
                    raise Refused("%s:%d is not JSON" % (f, n))
                if d.get("schema") == "pzl-result-v1":
                    if any(m in str(d.get("decisions_bridge_version") or "") for m in (SEARCH_LANE, "+hybrid=")):
                        raise Refused("%s:%d: a jev: seat on an exploratory lane (%s: search or a hybrid) is exploratory only, never "
                                      "a score (owner, 2026-11-29)" % (f, n, d.get("decisions_bridge_version")))
                    d.setdefault("game_cap_ms", cap)
                    d.setdefault("call_timeout_ms", call)
                    d.setdefault("max_tokens", tokens)
                    found.append(d)
            rows.extend(with_log_counts(found, f.parent))
    return rows


def record_of(puzzle_dir):
    """The record puzzle_solve wrote beside a puzzle directory's rows ({} for a manifest from before it); None with
    no manifest (a baseline arm, which sets its own conditions). An unreadable manifest is refused."""
    f = puzzle_dir / "batch-manifest.json"
    try:
        return json.loads(f.read_text(encoding="utf-8")).get("record") or {}
    except OSError:
        return None
    except ValueError:
        raise Refused("%s is not JSON: the conditions it was played under are unknown" % f)


def group_attempts(manifest, rows, split, k, solver=None, ids=None):
    """{puzzle_id: [rows]} for the active puzzles of `split` (only `ids` when given: a pilot), after every
    refusal check."""
    if split not in pf.SPLITS:
        raise Refused("--split must be one of %s; open and held-out puzzles are never pooled" % (pf.SPLITS,))
    suite_sha = manifest.get("suite_sha256")
    if not manifest.get("frozen") or not suite_sha:
        raise Refused("suite %s is not frozen; only a frozen suite has a version to score against"
                      % manifest.get("suite"))
    if suite_sha != pf.suite_hash(manifest):
        raise Refused("suite %s was edited after freezing (suite_sha256 mismatch)" % manifest.get("suite"))

    by_sha, by_id = {}, {}
    for r in manifest["puzzles"]:
        by_sha[r["pzl_sha256"]] = r
        by_id[r["id"]] = r

    stamped = {r.get("suite_sha256") for r in rows if r.get("suite_sha256")}
    if len(stamped) > 1:
        raise Refused("results come from %d different suite versions %s; score each separately"
                      % (len(stamped), sorted(stamped)))
    if stamped and stamped != {suite_sha}:
        raise Refused("results were run against suite version %s, not %s" % (stamped.pop(), suite_sha))

    epochs = {r.get("harness_epoch") for r in rows}
    if len(epochs) > 1:
        raise Refused("results come from harness epochs %s (None: a row from before the stamp); what the seat saw "
                      "differs, so score each separately (every row read counts, before --solver and --ids)"
                      % sorted(epochs, key=str))
    if solver:
        rows = [r for r in rows if solver_of(r) == solver]
    solvers = {solver_of(r) for r in rows}
    if len(solvers) > 1:
        raise Refused("results mix solvers %s; pass --solver to pick one" % sorted(solvers))
    # Each BRIDGE_CONDITIONS key is a condition every attempt must share (where each comes from: the tuple).
    for key, what in BRIDGE_CONDITIONS:
        seen = {r.get(key) for r in rows}
        if len(seen) > 1:
            raise Refused("results come from %s %s; what the solver was asked or how it ran differs, so score each "
                          "separately" % (what, sorted(seen, key=str)))

    # The game cap is a condition (owner raised it 30 to 90 minutes, 2026-10-26): even a game that ended under the
    # lower one is not pooled, since a resume that redrew only the cut-off games favours fast games.
    caps = {r.get("game_cap_ms") for r in rows} - {None}
    if len(caps) > 1:
        raise Refused("results come from game caps %s ms; replay the lower one (puzzle_solve.py --resume "
                      "--game-cap-minutes) or score each separately" % sorted(caps))

    out = defaultdict(list)
    for r in rows:
        rec = by_sha.get(r.get("pzl_sha256"))
        if rec is None:
            if r.get("id") in by_id:
                raise Refused("a result for %s was run on a different version of that puzzle "
                              "(pzl_sha256 %s)" % (r.get("id"), str(r.get("pzl_sha256"))[:12]))
            raise Refused("a result for %r matches no puzzle of suite %s" % (r.get("id"), manifest.get("suite")))
        if rec["split"] != split:
            raise Refused("results include %s puzzle %s; score the %s split from its own results "
                          "(open and held-out are never pooled)" % (rec["split"], rec["id"], rec["split"]))
        if rec["status"] != "active":
            continue
        out[rec["id"]].append(r)

    wanted = [r["id"] for r in manifest["puzzles"] if r["split"] == split and r["status"] == "active"
              and (ids is None or r["id"] in ids)]
    if ids is not None:
        unknown = sorted(set(ids) - set(wanted))
        if unknown:
            raise Refused("--ids names no active %s puzzle: %s" % (split, ", ".join(unknown)))
        out = {pid: att for pid, att in out.items() if pid in ids}
    if not wanted:
        raise Refused("suite %s has no active %s puzzles" % (manifest.get("suite"), split))
    missing = [pid for pid in wanted if len(out.get(pid, [])) < k]
    if missing:
        raise Refused("%d puzzle(s) have fewer than k=%d attempts: %s"
                      % (len(missing), k, ", ".join("%s(%d)" % (m, len(out.get(m, []))) for m in missing[:8])))
    for pid in wanted:
        att = sorted(out[pid], key=lambda r: (r.get("seed", 0), r.get("rollout", 0)))
        seeds = [r.get("seed") for r in att[:k]]
        if len(set(seeds)) < len(seeds):
            raise Refused("%s: attempts repeat a seed %s; k attempts must be k distinct seeds" % (pid, seeds))
        out[pid] = att[:k]
    return {pid: out[pid] for pid in wanted}


def require_verified_lines(suite_path, manifest, epoch, split, ids=None):
    """The suite's line verification at the results' harness epoch (E28), or Refused: a menu or payment change can
    hide one step of a puzzle's line, and the puzzle is then a certain failure scored as the model's. Every active
    puzzle of the split (of `ids` when given: the twins of a twin run) must have replayed its line on that epoch
    (`puzzle_baselines.py verify --record`)."""
    if epoch is None:
        raise Refused("the results carry no harness epoch, so no line verification can match them")
    rec = pf.line_verification(suite_path, manifest, epoch)
    if rec is None:
        raise Refused("no line verification of suite %s at %s; run puzzle_baselines.py verify --suite %s --record on "
                      "that build first" % (manifest.get("suite"), epoch, suite_path))
    split_ids = {r["id"] for r in manifest["puzzles"] if r["split"] == split and r["status"] == "active"
                 and (ids is None or r["id"] in ids)}
    broken = sorted((set(rec.get("failed", [])) | set(rec.get("unverified", []))) & split_ids)
    if broken:
        raise Refused("%d active %s puzzle(s) do not replay their line at %s, so a failure there is not the model's: %s"
                      % (len(broken), split, epoch, ", ".join(broken[:12])))
    return {"harness_epoch": epoch, "date": rec.get("date"), "overlay_sha": rec.get("overlay_sha")}


def solver_of(row):
    arm = row.get("solver_arm") or "?"
    return arm + ("/" + row["solver_model"] if row.get("solver_model") else "")


# ------------------------------------------------------------------ scoring

def per_puzzle(manifest, attempts, k):
    recs = {r["id"]: r for r in manifest["puzzles"]}
    rows = []
    for pid, att in attempts.items():
        rec = recs[pid]
        results = [attempt_success(r) for r in att]
        c = sum(1 for ok, _ in results if ok)
        base = rec.get("baselines", {})
        rate = {arm: base[arm]["rate"] for arm in base}
        row = {
            "id": pid, "tier": rec.get("tier"), "tier_v2": rec.get("tier_v2"), "category": rec.get("category"),
            "k": k, "solves": c, "pass@1": c / k,
            "pass^2": pass_hat(c, k, 2) if k >= 2 else None,
            "pass^k": pass_hat(c, k, k),
            # Any of the run's first k attempts (by seed) solves: what retries buy with the engine's goal check as an
            # oracle. A game cannot be replayed, so a ceiling, not play.
            "pass@k": 1.0 if c else 0.0,
            "solved": 2 * c >= k,
            "random_rate": rate["random"], "pass_rate": rate["pass"], "first_rate": rate["first"],
            "ai_rate": rate.get("ai"),
            "margin": c / k - rate["random"],
            "notes": sorted({note for _, note in results if note}),
        }
        rows.append(row)
    return rows


def _mean(xs):
    return sum(xs) / len(xs) if xs else None


FLOOR_ARMS = ("random", "pass", "first", "ai")


def epochs_of(rows):
    """The attempts' one harness epoch, or None (unstamped, or a mix group_attempts refuses)."""
    e = {r.get("harness_epoch") for r in rows}
    return e.pop() if len(e) == 1 else None


def stale_floors(manifest, attempts, epoch):
    """[{id, epochs: {arm: epoch or None}}] for every scored puzzle whose stored floors (the suite's `baselines`) were
    not measured at the attempts' harness epoch: no `harness_epoch` on the record (every floor stored before audit 11,
    2026-12-20) or another one. A margin over such a floor mixes two harnesses (forge-PS_STX4: random stored near 0,
    9 of 40 at epoch 111)."""
    recs = {r["id"]: r for r in manifest["puzzles"]}
    out = []
    for pid in sorted(attempts):
        base = recs[pid].get("baselines") or {}
        eps = {arm: (base[arm] or {}).get("harness_epoch") for arm in FLOOR_ARMS if arm in base}
        if epoch is None or any(e != epoch for e in eps.values()):
            out.append({"id": pid, "epochs": eps})
    return out


def withhold_floors(rep):
    """Strip every number a stale floor enters (the margin, the floors, normalized) from a report: what is left is
    the raw solve rate. The report says why (rep['floors_withheld'])."""
    a = rep["aggregate"]
    a["headline"] = {"name": a["headline"]["name"], "value": None, "withheld": "stale floors"}
    for key in ("pass@1", "pass^2", "pass^k", "pass@k"):
        if key in a:
            a[key]["floors"] = None
    a.pop("normalized", None)
    for b in [a["solved"]["all"]] + list(a["solved"]["by_tier"].values()) + list(
            a["solved"].get("by_tier_v2", {}).values()):
        b["floors"] = None
    for r in rep["puzzles"]:
        r["margin"] = None
    rep["floors_withheld"] = True
    return rep


def stale_floors_text(rep, suite_path="SUITE"):
    st = rep["stale_floors"]
    seen = sorted({str(e) for x in st for e in x["epochs"].values()}, key=str)
    ids = ",".join(x["id"] for x in st)
    return ("STALE FLOORS: %d puzzle(s) have floors not measured at the attempts' epoch %s (floor epochs: %s): %s. "
            "Re-measure them: python3 eval/puzzles/puzzle_baselines.py run --suite %s --ids %s --baselines-only "
            "--write <new suite>" % (len(st), rep.get("harness_epoch") or "unstamped",
                                     ", ".join("none recorded" if e == "None" else e for e in seen), ids,
                                     suite_path, ids))


def bootstrap_ci(rows, stat, n_boot=2000, seed=0):
    """Percentile 95% CI of stat(rows) over puzzles resampled with replacement."""
    if not rows:
        return None
    rng = random.Random(seed)
    n = len(rows)
    vals = sorted(stat([rows[rng.randrange(n)] for _ in range(n)]) for _ in range(n_boot))
    lo = vals[int(0.025 * (n_boot - 1))]
    hi = vals[int(math.ceil(0.975 * (n_boot - 1)))]
    return [lo, hi]


_HASH_TAIL = re.compile(r"-[0-9a-f]{8,}$")


def family_of(puzzle_id):
    """The template family of a puzzle: its id with a trailing -<8 or more hex chars> removed
    (hard-splice2-ca4d8b8d7a21 is hard-splice2). An id without such a tail is its own family."""
    return _HASH_TAIL.sub("", puzzle_id)


def family_ci(rows, stat, n_boot=2000, seed=0):
    """bootstrap_ci with FAMILIES resampled instead of puzzles: each draw takes a family whole. A generated suite's
    puzzles are instances of a few templates, not independent draws, so the puzzle interval is too narrow there.
    Families keep the rows' first-appearance order and draw from the same seeded stream, so when every puzzle is its
    own family the result equals bootstrap_ci's exactly."""
    if not rows:
        return None
    groups = defaultdict(list)
    for r in rows:
        groups[family_of(r["id"])].append(r)
    fams = list(groups.values())
    rng = random.Random(seed)
    n = len(fams)
    vals = sorted(stat([r for _ in range(n) for r in fams[rng.randrange(n)]]) for _ in range(n_boot))
    lo = vals[int(0.025 * (n_boot - 1))]
    hi = vals[int(math.ceil(0.975 * (n_boot - 1)))]
    return [lo, hi]


def families(rows):
    """Per family, in first-appearance order: its puzzles, how many are solved, and its mean pass@1."""
    groups = defaultdict(list)
    for r in rows:
        groups[family_of(r["id"])].append(r)
    return [{"family": f, "puzzles": len(rs), "solved": sum(1 for r in rs if r["solved"]),
             "pass@1": _mean([r["pass@1"] for r in rs])} for f, rs in groups.items()]


def aggregate(rows, k, n_boot=2000, seed=0):
    def stat_of(key):
        return lambda rs: _mean([r[key] for r in rs])

    def floor_margin(arm):
        return _mean([r[arm + "_rate"] - r["random_rate"] for r in rows])

    fam = families(rows)
    out = {"n_puzzles": len(rows), "k": k, "n_families": len(fam), "families": fam}
    out["headline"] = {
        "name": "mean(pass@1 - random_rate)",
        "value": stat_of("margin")(rows),
        "ci95": bootstrap_ci(rows, stat_of("margin"), n_boot, seed),
        "ci95_family": family_ci(rows, stat_of("margin"), n_boot, seed),
        "ci95_clustered": clustered_ci([r["margin"] for r in rows]),
        "floors": {"random": 0.0, "pass": floor_margin("pass"), "first": floor_margin("first")},
    }
    out["pass@1"] = {
        "value": stat_of("pass@1")(rows), "ci95": bootstrap_ci(rows, stat_of("pass@1"), n_boot, seed),
        "ci95_family": family_ci(rows, stat_of("pass@1"), n_boot, seed),
        "ci95_clustered": clustered_ci([r["pass@1"] for r in rows]),
        # The smallest pass@1 difference between two independent solvers this many puzzles detects at 80% power and
        # alpha 0.05 (Miller 2024: 2.8 standard errors of the difference); a paired comparison does better.
        "mde80": mde80([r["pass@1"] for r in rows]),
        # At k=1 each puzzle is one Bernoulli trial: the count interval applies (at k>1 attempts cluster by puzzle).
        "ci95_wilson": list(wilson_ci(sum(r["solves"] for r in rows), len(rows))) if k == 1 and rows else None,
        "floors": {arm: _mean([r[arm + "_rate"] for r in rows]) for arm in ("random", "pass", "first")},
    }
    for key in ("pass^2", "pass^k"):
        if all(r[key] is not None for r in rows):
            j = 2 if key == "pass^2" else k
            out[key] = {
                "value": stat_of(key)(rows), "ci95": bootstrap_ci(rows, stat_of(key), n_boot, seed),
                "ci95_family": family_ci(rows, stat_of(key), n_boot, seed),
                # Under independent attempts pass^j would be pass@1^j; the shortfall is a finding.
                "if_independent": _mean([r["pass@1"] ** j for r in rows]),
                "floors": {arm: _mean([r[arm + "_rate"] ** j for r in rows]) for arm in ("random", "pass", "first")},
            }
    if k > 1:
        out["pass@k"] = {
            "value": stat_of("pass@k")(rows), "ci95": bootstrap_ci(rows, stat_of("pass@k"), n_boot, seed),
            "ci95_family": family_ci(rows, stat_of("pass@k"), n_boot, seed),
            # One 0/1 per puzzle, so the count interval applies at any k.
            "ci95_wilson": list(wilson_ci(sum(int(r["pass@k"]) for r in rows), len(rows))) if rows else None,
            # A trivial arm gets k tries too.
            "floors": {arm: _mean([any_of(r[arm + "_rate"], k) for r in rows]) for arm in ("random", "pass", "first")},
        }
    ai = [r["ai_rate"] for r in rows if r["ai_rate"] is not None]
    if len(ai) == len(rows):
        mr, ma, mp = out["pass@1"]["floors"]["random"], _mean(ai), out["pass@1"]["value"]
        out["normalized"] = {
            "name": "(pass@1 - random) / (forge_ai - random), not capped at 1",
            "forge_ai_rate": ma,
            "value": (mp - mr) / (ma - mr) if ma - mr > 1e-12 else None,
        }
    out["solved"] = solved_counts(rows, k, n_boot, seed)
    return out


def solved_counts(rows, k, n_boot=2000, seed=0):
    def by(key):
        out = {}
        for tier in sorted({r.get(key) for r in rows}, key=lambda t: (t is None, t)):
            out[str(tier)] = _solved_block([r for r in rows if r.get(key) == tier], k, n_boot, seed)
        return out
    out = {"all": _solved_block(rows, k, n_boot, seed), "by_tier": by("tier")}
    if any(r.get("tier_v2") is not None for r in rows):
        out["by_tier_v2"] = by("tier_v2")
    return out


def _solved_block(sub, k, n_boot, seed):
    count = lambda rs: sum(1 for r in rs if r["solved"])  # noqa: E731
    return {
        "solved": count(sub), "of": len(sub),
        "ci95": bootstrap_ci(sub, count, n_boot, seed),
        # Families differ in size, so a family resample need not hold len(sub) puzzles: its solved SHARE times
        # len(sub) keeps the count within [0, len(sub)] (a raw count read [0, 138] of 71 in review).
        "ci95_family": family_ci(sub, lambda rs: len(sub) * count(rs) / len(rs), n_boot, seed),
        "ci95_wilson": [len(sub) * x for x in wilson_ci(count(sub), len(sub))],
        # Expected count a trivial policy would 'solve' (c >= k/2) given its per-attempt rate.
        "floors": {arm: sum(p_solved_by_policy(r[arm + "_rate"], k) for r in sub)
                   for arm in ("random", "pass", "first")},
    }


def score(manifest, rows, split, k=4, solver=None, n_boot=2000, seed=0, ids=None):
    attempts = group_attempts(manifest, rows, split, k, solver, ids)
    puzzles = per_puzzle(manifest, attempts, k)
    solvers = sorted({solver_of(r) for att in attempts.values() for r in att})
    flat = [r for att in attempts.values() for r in att]
    epochs = {r.get("harness_epoch") for r in flat}
    # Each BRIDGE_CONDITIONS key: the solver's value, None for a solver without it (group_attempts refuses a mix).
    conditions = {}
    for key, _ in BRIDGE_CONDITIONS:
        seen = {r.get(key) for r in flat}
        conditions[key] = seen.pop() if len(seen) == 1 else None
    return dict(conditions, **{
        # The interface scored; None for rows from before the stamp (group_attempts refuses a mix).
        "harness_epoch": epochs.pop() if len(epochs) == 1 else None,
        # The rows' one game cap (group_attempts refuses a mix); None when no row has one.
        "game_cap_ms": next((r["game_cap_ms"] for r in flat if r.get("game_cap_ms")), None),
        "suite": manifest.get("suite"), "suite_version": manifest.get("version"),
        "suite_sha256": manifest.get("suite_sha256"),
        "engine_sha": manifest.get("engine_sha"),
        "split": split, "solver": solvers[0] if solvers else None,
        # A subset (--ids) is a pilot: it proves the chain, and is never the split's PUZ score.
        "pilot": bool(manifest.get("pilot")) or ids is not None,
        "stale_floors": stale_floors(manifest, attempts, epochs_of(flat)),
        "aggregate": aggregate(puzzles, k, n_boot, seed),
        "budget": budget(flat),
        "integrity": integrity(flat),
        "puzzles": sorted(puzzles, key=lambda r: r["id"]),
    })


def _mean_se(values):
    """The mean over puzzles and its standard error (attempts clustered within each puzzle, Miller 2024: the standard
    error of the per-puzzle means). None for fewer than two puzzles."""
    n = len(values)
    if n < 2:
        return None
    m = sum(values) / n
    return m, (sum((v - m) ** 2 for v in values) / (n - 1)) ** 0.5 / n ** 0.5


def clustered_ci(values):
    """The normal-approximation 95% interval of a mean over puzzles, attempts clustered within each puzzle."""
    ms = _mean_se(values)
    return None if ms is None else [ms[0] - 1.96 * ms[1], ms[0] + 1.96 * ms[1]]


def mde80(values):
    """2.8 standard errors of a difference between two independent runs of this size: the smallest difference in mean
    it detects at 80% power, alpha 0.05. None for fewer than two puzzles, or when every puzzle has the same rate: no
    spread is no estimate of it, not a detectable difference of 0 (pr-review of #282)."""
    ms = _mean_se(values)
    return None if ms is None or ms[1] == 0 else 2.8 * 2 ** 0.5 * ms[1]


BUDGET_FIELDS = ("model_calls", "prompt_tokens", "completion_tokens", "model_ms", "lookups")


def budget(rows):
    """What the attempts spent (BENCHMARK-V2 section 3), from the rows that carry it: per field the total and the
    median per attempt. `recorded` counts those rows; rows from before the stamp carry none."""
    have = [r for r in rows if all(isinstance(r.get(f), (int, float)) for f in BUDGET_FIELDS)]
    out = {"attempts": len(rows), "recorded": len(have)}
    if have:
        mid = len(have) // 2
        for f in BUDGET_FIELDS:
            vals = sorted(r[f] for r in have)
            out[f] = {"total": sum(vals), "median": vals[mid] if len(vals) % 2 else (vals[mid - 1] + vals[mid]) / 2}
    return out


def integrity(rows):
    """Attempts that are not clean evidence, counted beside the score at weight 0: capped (the wall clock ended the
    game) and solves decided by an empty library."""
    return {"attempts": len(rows), "capped": sum(1 for r in rows if r.get("status") == "invalid"),
            "tainted": sum(1 for r in rows if r.get("tainted_by_deckout"))}


PAIR_METRICS = ("pass@1", "pass@k")


def paired(rep_a, rep_b, base=None, n_boot=10000, seed=7, metric="pass@1", withhold_k_floors=False):
    """B minus A, puzzle by puzzle: the mean per-puzzle pass@1 difference, its bootstrap interval over puzzles (ids
    sorted, so the resample does not depend on the order results were read) and its clustered interval. With
    base=(C, D), the difference of differences (B - A) - (D - C). Refuses runs of other puzzles, suites or k.
    metric="pass@k": each run's own pass@k (any of its k attempts), so a k=1 run pairs with a k=n run: one attempt
    against n; whether the compute matches is for the reader to check on each run's budget line. The pair is
    labelled cross-k, with what each trivial arm gains from the change in k alone (`k_floors`); pass@1 under two k is
    still refused. withhold_k_floors: a paired run's floors are stale (audit 16), so `k_floors` is withheld."""
    if metric not in PAIR_METRICS:
        raise Refused("paired metric %r: one of %s" % (metric, ", ".join(PAIR_METRICS)))
    reps = [rep_a, rep_b] + list(base or ())
    first = reps[0]
    for r in reps[1:]:
        for key in ("suite_sha256", "split"):
            if r.get(key) != first.get(key):
                raise Refused("paired runs differ in %s (%s vs %s)" % (key, first.get(key), r.get(key)))
        if metric == "pass@1" and r["aggregate"]["k"] != first["aggregate"]["k"]:
            raise Refused("paired runs differ in k")
    # A cap and a deadline are conditions, compared across every run that recorded one; a run with none (a baseline
    # arm, no manifest) is not known to differ.
    for key, unknown in (("game_cap_ms", None), ("call_timeout_ms", NO_MANIFEST)):
        known = sorted({r.get(key) for r in reps} - {unknown}, key=str)
        if len(known) > 1:
            raise Refused("paired runs differ in %s (%s)" % (key, " vs ".join(map(str, known))))
    rates = [{p["id"]: p[metric] for p in r["puzzles"]} for r in reps]
    if any(set(x) != set(rates[0]) for x in rates):
        raise Refused("paired runs cover different puzzles")
    ids = sorted(rates[0])
    diffs = [rates[1][p] - rates[0][p] for p in ids]
    if base:
        diffs = [d - (rates[3][p] - rates[2][p]) for d, p in zip(diffs, ids)]
    epochs = [r.get("harness_epoch") for r in reps]
    tokens = [r.get("max_tokens") for r in reps]
    ks = [r["aggregate"]["k"] for r in reps]
    cross_k = len(set(ks)) > 1
    # More attempts raise pass@k for a solver with no skill (pr-review of #361): a trivial arm's own gain, puzzle by
    # puzzle, is what the paired difference must beat.
    by_id = {p["id"]: p for p in rep_a["puzzles"]}
    k_floors = ({arm: _mean([any_of(by_id[p][arm + "_rate"], ks[1]) - any_of(by_id[p][arm + "_rate"], ks[0])
                             for p in ids]) for arm in ("random", "pass", "first")}
                if cross_k and not base and not withhold_k_floors else None)
    return {"metric": metric, "k": ks, "cross_k": cross_k, "k_floors": k_floors, "n_puzzles": len(ids),
            "k_floors_withheld": bool(cross_k and not base and withhold_k_floors),
            "mean": _mean(diffs), "ci95": bootstrap_ci(diffs, _mean, n_boot, seed),
            "ci95_clustered": clustered_ci(diffs), "solvers": [r.get("solver") for r in reps],
            # Template families resampled whole (family_ci): the generated suites' puzzles are not independent.
            "ci95_family": family_ci([{"id": p, "d": d} for p, d in zip(ids, diffs)],
                                     lambda rs: _mean([r["d"] for r in rs]), n_boot, seed),
            "n_families": len({family_of(p) for p in ids}),
            "difference_of_differences": bool(base),
            # A difference across interfaces is a measurement of the change, and is labelled as one.
            "epochs": epochs, "cross_epoch": len(set(epochs)) > 1,
            # Each model at its own maximum (frontier5) is a fair pair: labelled, not refused.
            "max_tokens": tokens, "cross_max_tokens": len(set(tokens) - {NO_MANIFEST}) > 1}


def mcnemar_exact(b, c):
    """Two-sided exact McNemar p-value from the discordant counts: twice the lower binomial tail of min(b, c) in
    b + c fair draws, capped at 1. None with no discordant pair: the test says nothing then."""
    n = b + c
    if n == 0:
        return None
    return min(1.0, 2 * sum(math.comb(n, i) for i in range(min(b, c) + 1)) / 2 ** n)


def twin_pairing(rep_o, rep_t, twin_of, n_boot=10000, seed=7):
    """The recall gap over (original, twin) pairs. `rep_o` and `rep_t` are score reports of the same solver under the
    same conditions (the original puzzles, the twin puzzles; one report when a suite holds both), `twin_of` is
    {twin id: original id}. Gap = original minus twin per pair (pass@1; positive means the original's names helped).
    A pair is solved when the puzzle is (c >= k/2); the discordant pairs are those solved on one side only. Pairs are
    ordered by original id, so the resample does not depend on the order results were read. Refuses runs under
    different conditions and no pair at all; unpaired puzzles on either side are listed, not scored."""
    conditions = ("solver", "harness_epoch", "game_cap_ms", "engine_sha", "split")
    for key in conditions + tuple(k for k, _ in BRIDGE_CONDITIONS):
        if rep_o.get(key) != rep_t.get(key):
            raise Refused("the original and twin runs differ in %s (%s vs %s): a recall gap between two conditions is "
                          "not a recall gap" % (key, rep_o.get(key), rep_t.get(key)))
    if rep_o["aggregate"]["k"] != rep_t["aggregate"]["k"]:
        raise Refused("the original and twin runs differ in k")
    o = {p["id"]: p for p in rep_o["puzzles"]}
    t = {p["id"]: p for p in rep_t["puzzles"]}
    pairs = sorted((oid, tid) for tid, oid in twin_of.items() if oid in o and tid in t)
    if not pairs:
        raise Refused("no original has its twin scored: nothing to pair")
    gaps, disc, rows = [], [], []
    for oid, tid in pairs:
        po, pt = o[oid], t[tid]
        gaps.append(po["pass@1"] - pt["pass@1"])
        disc.append(int(po["solved"]) - int(pt["solved"]))
        rows.append({"original": oid, "twin": tid, "original_solves": po["solves"], "twin_solves": pt["solves"],
                     "k": po["k"]})
    only_o, only_t = disc.count(1), disc.count(-1)
    arms = {arm: _mean([o[oid][arm + "_rate"] - t[tid][arm + "_rate"] for oid, tid in pairs])
            for arm in ("random", "pass", "first")}
    return {
        "n_pairs": len(pairs), "k": rep_o["aggregate"]["k"], "solver": rep_o.get("solver"), "split": rep_o.get("split"),
        "gap": {"name": "mean(pass@1 original - pass@1 twin)", "value": _mean(gaps),
                "ci95": bootstrap_ci(gaps, _mean, n_boot, seed), "ci95_clustered": clustered_ci(gaps)},
        "solved": {"original": sum(1 for a, _ in pairs if o[a]["solved"]),
                   "twin": sum(1 for _, b in pairs if t[b]["solved"]),
                   "only_original": only_o, "only_twin": only_t,
                   "both": sum(1 for a, b in pairs if o[a]["solved"] and t[b]["solved"]),
                   "neither": sum(1 for a, b in pairs if not o[a]["solved"] and not t[b]["solved"]),
                   "difference": _mean(disc), "ci95": bootstrap_ci(disc, _mean, n_boot, seed),
                   "mcnemar_p": mcnemar_exact(only_o, only_t)},
        # A solver that reads names and not cards has gap 0 and splits its discordant pairs evenly; each trivial arm
        # was measured on both boards and cannot recall a name.
        "floors": dict(no_recall=0.0, **arms),
        "unpaired_originals": sorted(set(o) - {a for a, _ in pairs}),
        "unpaired_twins": sorted(set(t) - {b for _, b in pairs}),
        "pairs": rows,
        "engine_sha": rep_o.get("engine_sha"), "harness_epoch": rep_o.get("harness_epoch"),
    }


def render_twins(c):
    g, s = c["gap"], c["solved"]
    lines = ["TWINS  solver=%s  split=%s  pairs=%d  k=%d" % (c["solver"], c["split"], c["n_pairs"], c["k"]),
             "  recall gap %-34s %s  95%% CI %s (clustered %s)   floors: %s"
             % (g["name"], signed(g["value"]), _ci(g["ci95"]), _ci(g["ci95_clustered"]),
                "withheld (stale floors)" if c["floors"] is None else "no recall 0.000, random %s, PASS %s, first %s"
                % (signed(c["floors"]["random"]), signed(c["floors"]["pass"]), signed(c["floors"]["first"]))),
             "  solved: original %d/%d, twin %d/%d; only the original %d, only the twin %d (both %d, neither %d); "
             "difference %s  95%% CI %s; McNemar exact p %s over %d discordant pairs%s"
             % (s["original"], c["n_pairs"], s["twin"], c["n_pairs"], s["only_original"], s["only_twin"], s["both"],
                s["neither"], signed(s["difference"]), _ci(s["ci95"]),
                "-" if s["mcnemar_p"] is None else "%.3f" % s["mcnemar_p"], s["only_original"] + s["only_twin"],
                "" if s["only_original"] + s["only_twin"] else " (none: the test says nothing)")]
    if c["unpaired_originals"] or c["unpaired_twins"]:
        lines.append("  unpaired, not scored: originals %s, twins %s" % (c["unpaired_originals"], c["unpaired_twins"]))
    return "\n".join(lines)


def render_paired(c, n_boot, seed):
    """The paired line, with what makes it a comparison across conditions."""
    metric, ks = c.get("metric", "pass@1"), c.get("k") or []
    floors = ("; floors from k alone: random %s, PASS %s, first %s"
              % tuple(signed(c["k_floors"][a]) for a in ("random", "pass", "first"))) if c.get("k_floors") else (
        "; floors from k alone: withheld (stale floors)" if c.get("k_floors_withheld") else "")
    if metric == "pass@k" and len(ks) == 2:
        name = "B pass@%d - A pass@%d" % (ks[1], ks[0])
    else:
        name = "(B - A) - (D - C)" if c["difference_of_differences"] else "B - A"
    nf = c.get("n_families")
    fam = ("  family-clustered %s (%d families)" % (_ci(c.get("ci95_family")), nf)
           if nf is not None and nf < c["n_puzzles"] else "")
    return ("  paired %-30s %s  95%% CI %s  clustered %s  (%d puzzles, ids sorted, %d resamples, seed %d)%s%s%s%s"
            % (name, signed(c["mean"]), _ci(c["ci95"]),
               _ci(c["ci95_clustered"]), c["n_puzzles"], n_boot, seed, fam,
               "  CROSS-K %s (any of each run's own k: an oracle verifier)%s" % (" vs ".join(map(str, ks)), floors)
               if c.get("cross_k") else "",
               "  CROSS-EPOCH %s" % " vs ".join(e or "unstamped" for e in c["epochs"]) if c["cross_epoch"] else "",
               "  CROSS-MAX-TOKENS %s" % " vs ".join("default" if t is None else str(t) for t in c["max_tokens"])
               if c["cross_max_tokens"] else ""))


def signed(x):
    """A difference to three places with its sign; one that rounds to zero prints +0.000, never -0.000."""
    x = round(x, 3)
    return "%+.3f" % (0.0 if x == 0 else x)


def _fmt(x):
    return "-" if x is None else ("%.3f" % x if isinstance(x, float) else str(x))


def _ci(c):
    return "[%s, %s]" % (_fmt(c[0]), _fmt(c[1])) if c else "[-]"


def render(rep):
    a = rep["aggregate"]
    dev = rep.get("dev_lane")
    lines = ["DEVELOPMENT LANE (%s): local development on the owner's subscription, not a benchmark score" % dev] if dev else []
    cap = rep.get("game_cap_ms")
    lines += [("DEV" if dev else "PUZ") + "  suite=%s v%s (%s)  split=%s  solver=%s  epoch=%s  puzzles=%d  k=%d%s%s"
             % (rep["suite"], rep["suite_version"], rep["suite_sha256"][:12], rep["split"], rep["solver"],
                rep.get("harness_epoch") or "unstamped", a["n_puzzles"], a["k"],
                "  cap=%gmin" % (cap / 60000) if cap else "", "  PILOT" if rep["pilot"] else "")
              + "".join("  %s=%s" % (k, rep[k]) for k in ("call_timeout_ms", "max_tokens")
                        if rep.get(k) not in (None, NO_MANIFEST))]
    h = a["headline"]
    withheld = rep.get("floors_withheld")
    if rep.get("stale_floors") and not withheld:
        lines.append("  !!! STALE FLOORS ALLOWED BY FLAG (--allow-stale-floors): every margin and floor below mixes two "
                     "harnesses: " + stale_floors_text(rep, rep.get("suite_path") or "SUITE"))
    if withheld:
        lines.append("  headline margin withheld (REFUSED): " + stale_floors_text(rep, rep.get("suite_path") or "SUITE")
                     + "; or pass --allow-stale-floors. The raw solve rate follows, with no floor.")
    else:
        lines.append("  " + ("solve rate" if dev else "headline") + " %-28s %s  95%% CI %s (clustered %s)   floors: random 0.000, PASS %s, first %s"
                     % (h["name"], _fmt(h["value"]), _ci(h["ci95"]), _ci(h.get("ci95_clustered")), _fmt(h["floors"]["pass"]),
                        _fmt(h["floors"]["first"])))
    for key in ("pass@1", "pass^2", "pass^k", "pass@k"):
        if key in a:
            b = a[key]
            extra = ("  (if independent %s)" % _fmt(b["if_independent"])) if "if_independent" in b else ""
            if b.get("ci95_wilson"):
                extra += "  (Wilson %s)" % _ci(b["ci95_wilson"])
            fl = ("floors: withheld (stale)" if b["floors"] is None else "floors: random %s, PASS %s, first %s"
                  % (_fmt(b["floors"]["random"]), _fmt(b["floors"]["pass"]), _fmt(b["floors"]["first"])))
            lines.append("  %-37s %s  95%% CI %s   %s%s"
                         % ("pass@k (any of k solves)" if key == "pass@k" else key, _fmt(b["value"]), _ci(b["ci95"]),
                            fl, extra))
    if a["pass@1"].get("ci95_clustered"):
        lines.append("  pass@1 clustered 95%% CI %s; smallest difference two runs of this size detect: %s"
                     % (_ci(a["pass@1"]["ci95_clustered"]),
                        "not estimable (no spread)" if a["pass@1"]["mde80"] is None else _fmt(a["pass@1"]["mde80"])))
    nf = a.get("n_families")
    if nf is not None and nf < a["n_puzzles"]:
        lines.append("  family-clustered 95%% CI (%d families of %d puzzles, families resampled whole): headline %s, %s"
                     % (nf, a["n_puzzles"], _ci(h.get("ci95_family")), ", ".join(
                         "%s %s" % (key, _ci(a[key].get("ci95_family")))
                         for key in ("pass@1", "pass^2", "pass^k", "pass@k") if key in a))
                     + ", solved %s" % _ci(a["solved"]["all"].get("ci95_family")))
        if nf < 10:
            lines.append("  warning: fewer than 10 families; an interval from so few clusters is itself rough")
        lines.append("    %-28s %7s %7s %7s" % ("family", "puzzles", "solved", "pass@1"))
        lines += ["    %-28s %7d %7d %7s" % (f["family"], f["puzzles"], f["solved"], _fmt(f["pass@1"]))
                  for f in a.get("families", [])]
    if "normalized" in a:
        lines.append("  normalized (random=0, Forge AI=1)      %s   (Forge AI rate %s)"
                     % (_fmt(a["normalized"]["value"]), _fmt(a["normalized"]["forge_ai_rate"])))
    s = a["solved"]
    for name, b in [("all", s["all"])] + [("tier " + t, b) for t, b in s["by_tier"].items()] + [
            ("tier v2 " + t, b) for t, b in s.get("by_tier_v2", {}).items()]:
        fl = ("expected floors: withheld (stale)" if b["floors"] is None else
              "expected floors: random %.2f, PASS %.2f, first %.2f"
              % (b["floors"]["random"], b["floors"]["pass"], b["floors"]["first"]))
        lines.append("  solved %-30s %d/%d  95%% CI %s Wilson %s   %s"
                     % (name, b["solved"], b["of"], _ci(b["ci95"]), _ci(b["ci95_wilson"]), fl))
    b = rep.get("budget") or {}
    if b.get("recorded"):
        lines.append("  budget per attempt (median; total): " + ", ".join(
            "%s %s; %s" % (f, _fmt(b[f]["median"]), _fmt(b[f]["total"])) for f in BUDGET_FIELDS)
            + "  (%d of %d attempts recorded)" % (b["recorded"], b["attempts"]))
    elif b:
        lines.append("  budget: not recorded (rows from before harness-epoch-69)")
    i = rep.get("integrity")
    if i:
        lines.append("  integrity (weight 0): %d of %d attempts capped, %d decided by a deck-out"
                     % (i["capped"], i["attempts"], i["tainted"]))
    return "\n".join(lines)


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--suite", required=True, help="frozen suite manifest (suite.json)")
    ap.add_argument("--split", required=True, choices=pf.SPLITS)
    ap.add_argument("--k", type=int, default=4, help="attempts per puzzle (default 4)")
    ap.add_argument("--solver", default=None, help="score only rows of this solver (arm or arm/model)")
    ap.add_argument("--bootstrap", type=int, default=2000)
    ap.add_argument("--seed", type=int, default=0, help="bootstrap RNG seed")
    ap.add_argument("--json", default=None, help="write the full report here")
    ap.add_argument("--ids", default=None,
                    help="score only these puzzle ids (comma-separated): a PILOT that proves the chain, not a score")
    ap.add_argument("--paired-with", nargs="+", default=None, metavar="RESULTS",
                    help="also score these results (same suite, split, k) and print B minus A, puzzle by puzzle")
    ap.add_argument("--against", nargs=2, default=None, metavar=("C", "D"),
                    help="with --paired-with: the difference of differences (B - A) - (D - C); C and D are dirs")
    ap.add_argument("--paired-k", type=int, default=None, metavar="N",
                    help="with --paired-with: the paired runs' attempts per puzzle (default --k); another k pairs only "
                         "on --paired-metric pass@k")
    ap.add_argument("--paired-metric", choices=PAIR_METRICS, default="pass@1",
                    help="with --paired-with: compare per-puzzle pass@1 (default) or each run's own pass@k (any of k)")
    ap.add_argument("--twin-results", nargs="+", default=None, metavar="RESULTS",
                    help="the same solver's results on the twin suite: print the recall gap, original minus twin, "
                         "pair by pair (twin pairing, above)")
    ap.add_argument("--twin-suite", default=None, help="with --twin-results: the suite holding the twin records "
                    "(default --suite)")
    ap.add_argument("--paired-bootstrap", type=int, default=10000, help="resamples for the paired interval")
    ap.add_argument("--paired-seed", type=int, default=7, help="RNG seed for the paired interval")
    ap.add_argument("--allow-stale-floors", action="store_true",
                    help="print the margin over floors not measured at the attempts' harness epoch, under a loud "
                         "STALE FLOORS line (default: withhold it and exit 1)")
    ap.add_argument("results", nargs="+")
    a = ap.parse_args(argv)
    if a.k < 1:
        ap.error("--k must be >= 1")
    if a.against and not a.paired_with:
        ap.error("--against needs --paired-with")
    if a.twin_suite and not a.twin_results:
        ap.error("--twin-suite needs --twin-results")
    if a.paired_bootstrap < 1:
        ap.error("--paired-bootstrap must be >= 1")
    if a.paired_k is not None and not a.paired_with:
        ap.error("--paired-k needs --paired-with")
    if a.paired_k is not None and a.paired_k < 1:
        ap.error("--paired-k must be >= 1")
    if a.paired_k not in (None, a.k) and a.against:
        ap.error("--against with --paired-k: a difference of differences pairs four runs of one k")
    try:
        manifest = pf.load_suite(a.suite)
        problems = pf.validate_suite(manifest)
        if problems:
            raise Refused("suite does not validate: " + "; ".join(problems[:5]))
        ids = set(a.ids.split(",")) if a.ids else None
        def scored(paths, k=a.k):  # every run of one command scored alike, the paired ones too
            r = score(manifest, load_rows(paths), a.split, k, a.solver, a.bootstrap, a.seed, ids)
            if ids is None:   # a pilot (--ids) proves the chain, not a score
                r["line_verification"] = require_verified_lines(a.suite, manifest, r["harness_epoch"], a.split)
            return r
        rep = scored(a.results)
    except Refused as e:
        print("REFUSED: %s" % e, file=sys.stderr)
        return 2
    rep["suite_path"] = a.suite
    # Floors from another harness epoch (audit 11): the margin is withheld unless the flag lets it through. A pilot
    # (--ids) proves the chain, not a score: it withholds the margin too but exits 0.
    stale_refused = bool(rep["stale_floors"]) and not a.allow_stale_floors
    if stale_refused:
        withhold_floors(rep)
    print(render(rep))
    if a.paired_with:
        try:
            base = (scored([a.against[0]]), scored([a.against[1]])) if a.against else None
            rep_b = scored(a.paired_with, a.paired_k or a.k)
        except Refused as e:
            print("REFUSED: %s" % e, file=sys.stderr)
            return 2
        # The stale-floor rule on every run of the pair (audit 16): a paired run's floors measured at another epoch
        # than its own attempts withhold what they enter (the cross-k floor rates) unless the flag lets them through.
        # They enter something only in a cross-k pairing with no base (`paired` prints k_floors only then): at one k
        # nothing is withheld, so nothing is refused (review of fix/leftovers, item 2).
        floors_enter = rep["aggregate"]["k"] != rep_b["aggregate"]["k"] and not base
        stale_paired = [(name, r) for name, r in [("paired run", rep_b)] + (
            [("against C", base[0]), ("against D", base[1])] if base else []) if r["stale_floors"] and floors_enter]
        for name, r in stale_paired:
            if a.allow_stale_floors:
                print("  !!! STALE FLOORS ALLOWED BY FLAG (--allow-stale-floors), %s: %s"
                      % (name, stale_floors_text(r, a.suite)))
            else:
                print("  %s floors withheld (REFUSED): %s; or pass --allow-stale-floors."
                      % (name, stale_floors_text(r, a.suite)))
        stale_refused = stale_refused or bool(stale_paired and not a.allow_stale_floors)
        try:
            rep["paired"] = paired(rep, rep_b, base, n_boot=a.paired_bootstrap, seed=a.paired_seed,
                                   metric=a.paired_metric, withhold_k_floors=stale_refused)
        except Refused as e:
            print("REFUSED: %s" % e, file=sys.stderr)
            return 2
        print(render_paired(rep["paired"], a.paired_bootstrap, a.paired_seed))
    if a.twin_results:
        try:
            tman = pf.load_suite(a.twin_suite) if a.twin_suite else manifest
            problems = pf.validate_suite(tman)
            if problems:
                raise Refused("twin suite does not validate: " + "; ".join(problems[:5]))
            twin_of = pf.twin_originals(tman)
            tids = {r["id"] for r in tman["puzzles"] if r["id"] in twin_of and r["split"] == a.split
                    and r["status"] == "active"}
            if not tids:
                raise Refused("suite %s has no active %s twin puzzles" % (tman.get("suite"), a.split))
            rep_t = score(tman, load_rows(a.twin_results), a.split, a.k, a.solver, a.bootstrap, a.seed, tids)
            if ids is None:  # as scored(): a twin whose line does not replay is a certain failure, not recall
                rep_t["line_verification"] = require_verified_lines(a.twin_suite or a.suite, tman,
                                                                    rep_t["harness_epoch"], a.split, tids)
            rep["twins"] = twin_pairing(rep, rep_t, twin_of, n_boot=a.paired_bootstrap, seed=a.paired_seed)
        except Refused as e:
            print("REFUSED: %s" % e, file=sys.stderr)
            return 2
        # The twin floors are differences of both runs' floor rates: the stale-floor rule applies to them too
        # (review of fix/leftovers, item 3); the recall gap itself is raw and always prints.
        for name, r in [("original", rep), ("twin", rep_t)]:
            if not r["stale_floors"]:
                continue
            if a.allow_stale_floors:
                print("  !!! STALE FLOORS ALLOWED BY FLAG (--allow-stale-floors), %s: %s"
                      % (name, stale_floors_text(r, a.twin_suite or a.suite if name == "twin" else a.suite)))
            else:
                print("  %s floors withheld (REFUSED): %s; or pass --allow-stale-floors."
                      % (name, stale_floors_text(r, a.twin_suite or a.suite if name == "twin" else a.suite)))
                rep["twins"]["floors"] = None
                rep["twins"]["floors_withheld"] = "stale floors"
                stale_refused = True
        print(render_twins(rep["twins"]))
    if a.json:
        Path(a.json).write_text(json.dumps(rep, indent=2, sort_keys=True) + "\n", encoding="utf-8")
    return 1 if stale_refused and not rep["pilot"] else 0


if __name__ == "__main__":
    sys.exit(main())
