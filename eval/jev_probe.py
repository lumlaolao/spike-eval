#!/usr/bin/env python3
"""The offline probe set for the jev: seat (docs/harness/ARCHITECTURE.md section 9): how often a decision model, asked
the way a named DecisionsBridge variant asks, makes the move a solving line made, per decision kind.

  build  play solving lines with the probe recorder on (JevProbe.java, JEV_PROBE_OUT) and keep the asks of the lines
         that solved: each asked decision's Decisions request under every variant, and the answer each question needs
         to give for the line's move. Sources: written solutions (`--pzl`, a .pzl with a [solution] section, played by
         ScriptBridge as `puzzle_baselines.py line` plays it) and recorded attempts (`--replay`, an attempt directory or
         game log of puzzle_solve.py, replayed by ReplayBridge under its recorded condition). Free: no model is asked.
  run    replay the dataset's requests of one variant to a Decisions endpoint and report move-match per decision type
         and kind, beside two trivial floors (always the first key, always the last key: a play menu lists PASS last).
         A dry run by default: it prints the calls and the estimated cost and sends nothing. `--send` sends; a real
         endpoint needs OPENROUTER_ALLOW_EGRESS=1 (the owner's consent) and a key, and `--budget-usd` stops it.
         A loopback endpoint (eval/fake_decisions_server.py) needs neither and is never sent the key.

  python3 eval/jev_probe.py build --out runs/jev-probe/set.jsonl --pzl eval/puzzles/hard/h_1.pzl --build DIR
  python3 eval/jev_probe.py run runs/jev-probe/set.jsonl --variant v3                       # dry run: calls and cost
  python3 eval/jev_probe.py run runs/jev-probe/set.jsonl --variant v3 --send --budget-usd 0.60

Labels: a decision matches when every question's answer is the expected one (a choice's chosen key; a noul's yes at
0.5 or above for an expected yes). A multi-pick's order and a variant's combining rule are not scored beyond that.
A solving line is one solution, not the only one: a mismatch can be another winning move (alternatives are unknown).
"""
import argparse
import glob
import hashlib
import json
import os
import random
import sys
import time
import urllib.error
import urllib.request
from collections import Counter, defaultdict
from pathlib import Path

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))  # eval/
import evalpath  # noqa: E402,F401  (every eval script folder on sys.path)
import cost_report  # noqa: E402

VERSION = "jev-probe-v1"
DEFAULT_MODEL = "jev:typesafe/jev-1.14"
# Measured: the first Jev run's states, a median 10,805 bytes for 3,458 input tokens (about 3.1 bytes a token);
# 3.0 keeps the estimate on the dear side.
BYTES_PER_TOKEN = 3.0
REPO = Path(__file__).resolve().parent.parent


# ------------------------------------------------------------------ build

def read_jsonl(path):
    p = Path(path)
    if not p.is_file():
        return []
    out = []
    for line in p.read_text(encoding="utf-8").splitlines():
        if line.strip():
            try:
                out.append(json.loads(line))
            except ValueError:
                pass
    return out


def sha1(s):
    return hashlib.sha1(s.encode("utf-8")).hexdigest()


def decision_types(game_dir):
    """prompt sha1 -> the decision row's type, from the game logs of a run directory (the probe row's join key)."""
    out = {}
    for f in glob.glob(str(Path(game_dir) / "**" / "game-*.jsonl"), recursive=True):
        for r in read_jsonl(f):
            if r.get("t") == "decision" and r.get("prompt"):
                out.setdefault(sha1(r["prompt"]), r.get("type"))
    return out


def label_rows(probe_rows, types, source):
    """The probe rows of one solved line as dataset rows: the decision type joined in, the source named."""
    out = []
    for r in probe_rows:
        r = dict(r)
        r["type"] = types.get(r.get("prompt_sha1")) or "unknown"
        r["source"] = source
        out.append(r)
    return out


def written_sources(pzls, seeds):
    import puzzle_baselines as pb
    for pzl in pzls:
        yield {"kind": "written", "pzl": str(Path(pzl).resolve()), "seeds": seeds,
               "env": pb.line_env(pzl, "ai"), "verdict": lambda row: pb.line_verdict(row) == "played"}


def replay_sources(attempts):
    import step_regret as sr
    for att in attempts:
        for log in sr.game_logs(att):
            m = sr.manifest(log)
            pzl = Path(log).parent / m.get("record", {}).get("pzl_file", "")
            if not pzl.is_file():
                raise SystemExit("no board for %s (its batch-manifest.json names none)" % log)
            env = dict(m.get("condition", {}).get("env", {}))
            env.update({"CONTROLLER_A": "llm", "SMART_MODEL_A": "replay:%s" % Path(log).resolve(),
                        "FAST_MODEL_A": "replay:%s" % Path(log).resolve()})
            yield {"kind": "replay", "pzl": str(pzl.resolve()), "seeds": str(sr.seed_of(log)), "env": env,
                   "log": str(log), "verdict": lambda row: row.get("status") == "solved" and not row.get("drift")}


def build_set(a):
    import puzzle_baselines as pb
    build = pb.Build(a.build, a.forge, allow_stale=a.allow_stale_build)
    work = Path(a.work or (Path(a.out).parent / "work"))
    sources = list(written_sources(a.pzl or [], a.seeds)) + list(replay_sources(a.replay or []))
    if not sources:
        raise SystemExit("nothing to build from: pass --pzl and/or --replay")
    kept, dropped = 0, []
    Path(a.out).parent.mkdir(parents=True, exist_ok=True)
    out = open(a.out, "a", encoding="utf-8")
    for i, src in enumerate(sources):
        d = work / ("%03d-%s" % (i, Path(src["pzl"]).stem))
        d.mkdir(parents=True, exist_ok=True)
        probe = d / "probe.jsonl"
        probe.unlink(missing_ok=True)
        env = dict(src["env"], JEV_PROBE_OUT=str(probe.resolve()))
        if a.variants:
            env["JEV_PROBE_VARIANTS"] = a.variants
        rows = pb.run_arm(build, src["pzl"], "written", src["seeds"], d, env)
        good = [r for r in rows if src["verdict"](r)]
        name = os.path.relpath(src["pzl"], REPO)
        if not good:
            dropped.append("%s: %s" % (name, "; ".join(str(r.get("status")) for r in rows) or "no result row"))
            continue
        labelled = label_rows(read_jsonl(probe), decision_types(d), {"kind": src["kind"], "pzl": name,
                                                                      "log": src.get("log"), "build": build.overlay_sha})
        for r in labelled:
            out.write(json.dumps(r, sort_keys=True) + "\n")
        kept += 1
        print("%-40s solved; %d probe rows" % (name, len(labelled)), flush=True)
    out.close()
    print("[jev-probe] %d of %d lines solved and kept in %s" % (kept, len(sources), a.out))
    for d in dropped:
        print("[jev-probe] dropped (not a solving line): %s" % d)
    return 0 if kept else 1


# ------------------------------------------------------------------ run

def load_set(path, variant):
    rows = [r for r in read_jsonl(path) if r.get("t") == "jev_probe"]
    if not rows:
        raise SystemExit("%s holds no probe rows" % path)
    mine = [r for r in rows if r.get("variant") == variant]
    if not mine:
        raise SystemExit("%s holds no rows of variant %s (it has %s)" % (path, variant,
                                                                          sorted({r.get("variant") for r in rows})))
    if len({r.get("bridge_version") for r in mine}) > 1:
        raise SystemExit("variant %s rows carry several bridge versions: build the set again" % variant)
    return mine


def request_bytes(req):
    return len(json.dumps({"state": req["state"], "questions": req["questions"]}, ensure_ascii=False).encode("utf-8"))


def estimate(rows, model):
    """(calls, estimated input tokens, estimated USD) for every asked request of the rows."""
    reqs = [q for r in rows for q in r.get("requests") or []]
    tokens = sum(int(request_bytes(q) / BYTES_PER_TOKEN) + 1 for q in reqs)
    price = cost_report.price_of(cost_report.load_prices(), model)
    if price is None:
        raise SystemExit("no price for %s in eval/pricing/prices.json" % model)
    return len(reqs), tokens, tokens * price["prompt"]


def shuffled(questions, seed):
    """The questions with each choice's criteria in a seeded order (keys and texts unchanged), to measure position
    bias as JEV_SHUFFLE does in the live seat; the questions as they are for no seed."""
    if seed is None:
        return questions
    out = {}
    for k, q in questions.items():
        crit = q.get("criteria")
        if q.get("type") == "choice" and isinstance(crit, dict):
            keys = list(crit)
            random.Random("%s:%s:%s" % (seed, k, ",".join(keys))).shuffle(keys)
            q = dict(q, criteria={c: crit[c] for c in keys})
        out[k] = q
    return out


def is_loopback(url):
    from urllib.parse import urlparse
    try:
        return (urlparse(url).hostname or "") in ("localhost", "127.0.0.1", "::1")
    except ValueError:
        return False


def endpoint(base):
    """DecisionsBridge.endpoint: the base with its /v1 replaced by /alpha/decisions."""
    b = (base or "https://openrouter.ai/api/v1").strip().rstrip("/")
    if b.endswith("/v1"):
        b = b[:-3]
    return b + "/alpha/decisions"


def egress_refusal(url, environ):
    """Why a send to url is refused, or None: a real endpoint needs the owner's consent and a key."""
    if is_loopback(url):
        return None
    if environ.get("OPENROUTER_ALLOW_EGRESS") != "1":
        return ("OPENROUTER_ALLOW_EGRESS=1 is not set: --send to %s sends each recorded position to openrouter.ai, "
                "and that needs the owner's opt-in" % url)
    if not environ.get("OPENROUTER_API_KEY"):
        return "no OPENROUTER_API_KEY for %s" % url
    return None


def post(url, body, key, timeout):
    headers = {"Content-Type": "application/json"}
    if key and not is_loopback(url):
        headers["Authorization"] = "Bearer " + key
    req = urllib.request.Request(url, data=json.dumps(body).encode("utf-8"), headers=headers, method="POST")
    with urllib.request.urlopen(req, timeout=timeout) as r:
        return json.loads(r.read().decode("utf-8"))


def question_matches(answer, want):
    """(matched, probability given to the expected answer) for one question; (False, 0) for a refusal or a miss."""
    if not isinstance(answer, dict):
        return False, 0.0
    t = answer.get("type")
    if t == "choice":
        probs = answer.get("probabilities") or {}
        return answer.get("choice") == want, float(probs.get(want, 1.0 if answer.get("choice") == want else 0.0))
    if t == "noul":
        p = answer.get("noul")
        if not isinstance(p, (int, float)):
            return False, 0.0
        return (p >= 0.5) == bool(want), float(p if want else 1 - p)
    return False, 0.0


def floor_answer(q, which):
    """A trivial answer to question q: its first or its last key (a noul: yes for first, no for last)."""
    if q.get("type") == "choice":
        keys = list(q.get("criteria") or {})
        return {"type": "choice", "choice": keys[0] if which == "first" else keys[-1]}
    if q.get("type") == "noul":
        return {"type": "noul", "noul": 1.0 if which == "first" else 0.0}
    return None


def decision_matches(req, answers):
    exp = req.get("expected") or {}
    if not exp:
        return False, 0.0
    ok, ps = True, []
    for k, want in exp.items():
        m, p = question_matches(answers.get(k), want)
        ok, ps = ok and m, ps + [p]
    return ok, min(ps)


def score(rows, answer_of):
    """answer_of(row index, request index) -> that request's answers. Per decision type and kind: asked, labelled, matched, the floors, and decisions not asked (with reasons)."""
    groups = defaultdict(Counter)
    psum = defaultdict(float)
    unasked = defaultdict(Counter)
    for ri, r in enumerate(rows):
        for g in ("type:%s" % r.get("type"), "kind:%s" % r.get("kind"), "all"):
            c = groups[g]
            c["decisions"] += 1
            if r.get("refusal"):
                c["unasked"] += 1
                unasked[g][r["refusal"]] += 1
                continue
            reqs = r.get("requests") or []
            if not reqs or any(not q.get("expected") for q in reqs):
                c["unlabelled"] += 1
                continue
            c["labelled"] += 1
            res = [decision_matches(q, answer_of(ri, i)) for i, q in enumerate(reqs)]
            if all(m for m, _ in res):
                c["matched"] += 1
            psum[g] += min(p for _, p in res)
            for which in ("first", "last"):
                if all(decision_matches(q, {k: floor_answer(qq, which) for k, qq in q["questions"].items()})[0]
                       for q in reqs):
                    c["floor_" + which] += 1
    report = {}
    for g, c in sorted(groups.items()):
        n = c["labelled"]
        report[g] = {"decisions": c["decisions"], "asked_labelled": n, "unasked": c["unasked"],
                     "unlabelled": c["unlabelled"], "matched": c["matched"],
                     "match_rate": round(c["matched"] / n, 4) if n else None,
                     "mean_p_expected": round(psum[g] / n, 4) if n else None,
                     "floor_first_key": round(c["floor_first"] / n, 4) if n else None,
                     "floor_last_key": round(c["floor_last"] / n, 4) if n else None,
                     "unasked_reasons": dict(unasked[g])}
    return report


def run_set(a, environ=None):
    environ = os.environ if environ is None else environ
    rows = load_set(a.dataset, a.variant)
    if a.limit:
        rows = rows[:a.limit]
    calls, tokens, usd = estimate(rows, a.model)
    url = endpoint(a.endpoint or environ.get("OPENROUTER_BASE_URL"))
    print("[jev-probe] %s: %d decisions of variant %s (%s), %d requests, about %d input tokens, about $%.4f at %s's "
          "list price (%s)" % (a.dataset, len(rows), a.variant, rows[0].get("bridge_version"), calls, tokens, usd,
                               a.model, url), flush=True)
    if not a.send:
        print("[jev-probe] dry run: nothing sent (pass --send)")
        return 0
    why = egress_refusal(url, environ)
    if why:
        raise SystemExit(why)
    if a.budget_usd is None:
        raise SystemExit("--send needs --budget-usd")
    if not is_loopback(url) and usd > a.budget_usd:
        raise SystemExit("the estimate $%.4f is over --budget-usd %.4f: raise it or pass --limit" % (usd, a.budget_usd))
    key = environ.get("OPENROUTER_API_KEY")
    model = cost_report.model_id(a.model)
    spent, sent, failed = 0.0, 0, 0
    got = {}
    log = open(a.answers, "w", encoding="utf-8") if a.answers else None
    for ri, r in enumerate(rows):
        for qi, q in enumerate(r.get("requests") or []):
            if spent >= a.budget_usd and not is_loopback(url):
                print("[jev-probe] budget $%.4f spent: stopped after %d requests" % (a.budget_usd, sent))
                break
            body = {"model": model, "state": q["state"], "questions": shuffled(q["questions"], a.shuffle)}
            try:
                resp = post(url, body, key, a.timeout)
            except (urllib.error.URLError, OSError, ValueError) as e:
                failed += 1
                resp = {"error": str(e)}
            sent += 1
            spent += float(((resp.get("usage") or {}).get("cost")) or 0)
            got[(ri, qi)] = resp.get("answers") or {}
            if log:
                log.write(json.dumps({"row": ri, "request": qi, "response": resp}, sort_keys=True) + "\n")
    if log:
        log.close()
    unsent = sum(len(r.get("requests") or []) for r in rows) - sent
    report = {"version": VERSION, "dataset": a.dataset, "variant": a.variant, "shuffle": a.shuffle,
              "bridge_version": rows[0].get("bridge_version"), "model": a.model, "endpoint": url,
              "requests_sent": sent, "requests_failed": failed, "requests_unsent": unsent,
              "spent_usd": round(spent, 6), "estimate_usd": round(usd, 6),
              "groups": score(rows, lambda ri, qi: got.get((ri, qi), {}))}
    print_report(report)
    if a.json:
        Path(a.json).write_text(json.dumps(report, indent=1, sort_keys=True) + "\n")
    return 0 if not failed else 1


FAMILIES = ("keep", "pick_any", "cancel", "block", "gate")


def family(qkey):
    """The JEV_THRESHOLDS key a noul question is cut by: keep, companion (pick_any), cancel, block, or the gate's mean."""
    if qkey.startswith("gate_"):
        return "gate"
    if qkey.startswith("block_"):
        return "block"
    return qkey if qkey in FAMILIES else None


def threshold_table(rows, answers):
    """Per noul family, how often each cut (0.05 .. 0.95) reads the line's answer: {family: {"n", "best", "at_best",
    "at_0.5", "curve"}}. The gate is cut on the mean of its three nouls, gate_pass read inverted, against "act"."""
    pts = defaultdict(list)   # family -> [(p, want)]
    for ri, r in enumerate(rows):
        for qi, q in enumerate(r.get("requests") or []):
            exp, got = q.get("expected") or {}, answers.get((ri, qi)) or {}
            gate = [k for k in exp if k.startswith("gate_")]
            if gate and all(isinstance((got.get(k) or {}).get("noul"), (int, float)) for k in gate):
                p = sum(1 - got[k]["noul"] if k == "gate_pass" else got[k]["noul"] for k in gate) / len(gate)
                pts["gate"].append((p, bool(exp.get("gate_act"))))
            for k, want in exp.items():
                f = family(k)
                if f in (None, "gate") or not isinstance(want, bool):
                    continue
                p = (got.get(k) or {}).get("noul")
                if isinstance(p, (int, float)):
                    pts["companion" if f == "pick_any" else f].append((p, want))
    out = {}
    for f, xs in sorted(pts.items()):
        curve = {}
        for i in range(1, 20):
            t = round(i * 0.05, 2)
            curve[t] = round(sum((p >= t) == w for p, w in xs) / len(xs), 4)
        best = max(curve, key=lambda t: (curve[t], -abs(t - 0.5)))
        out[f] = {"n": len(xs), "best": best, "at_best": curve[best], "at_0.5": curve[0.5], "curve": curve}
    return out


def read_answers(path):
    got = {}
    for r in read_jsonl(path):
        got[(r.get("row"), r.get("request"))] = (r.get("response") or {}).get("answers") or {}
    return got


def thresholds_cmd(a):
    rows = load_set(a.dataset, a.variant)
    table = threshold_table(rows, read_answers(a.answers))
    for f, t in table.items():
        print("%-10s n=%-5d best cut %.2f reads %.3f of the line's answers (0.5 reads %.3f)" % (
            f, t["n"], t["best"], t["at_best"], t["at_0.5"]))
    if a.json:
        Path(a.json).write_text(json.dumps(table, indent=1, sort_keys=True) + "\n")
    return 0


def print_report(rep):
    print("[jev-probe] %s via %s: %d requests sent (%d failed, %d unsent), $%.6f spent" % (
        rep["bridge_version"], rep["endpoint"], rep["requests_sent"], rep["requests_failed"], rep["requests_unsent"],
        rep["spent_usd"]))
    print("%-28s %6s %6s %7s %7s %7s %7s %7s" % ("group", "dec", "asked", "unasked", "match", "p_exp", "first", "last"))
    for g, s in rep["groups"].items():
        f = lambda x: "-" if x is None else "%.3f" % x  # noqa: E731
        print("%-28s %6d %6d %7d %7s %7s %7s %7s" % (g, s["decisions"], s["asked_labelled"], s["unasked"],
                                                     f(s["match_rate"]), f(s["mean_p_expected"]),
                                                     f(s["floor_first_key"]), f(s["floor_last_key"])))


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = ap.add_subparsers(dest="cmd", required=True)
    b = sub.add_parser("build", help="play solving lines with the probe recorder and keep the solved ones")
    b.add_argument("--out", required=True, help="the dataset (JSONL, appended)")
    b.add_argument("--pzl", nargs="*", help="puzzles with a [solution] section (globs expanded by the shell)")
    b.add_argument("--replay", nargs="*", help="puzzle_solve.py attempt directories or game logs that solved")
    b.add_argument("--seeds", default="1", help="--pzl: the engine seeds each line is played on (1..3)")
    b.add_argument("--variants", help="comma-separated (default: every DecisionsBridge variant)")
    b.add_argument("--work", help="where the games run (default: next to --out)")
    b.add_argument("--build", help="an isolated build (eval/harness_acceptance.sh's OUT)")
    b.add_argument("--forge", help="the Forge checkout (default FORGE_HOME)")
    b.add_argument("--allow-stale-build", action="store_true")
    r = sub.add_parser("run", help="ask a Decisions endpoint the dataset's requests (dry run unless --send)")
    r.add_argument("dataset")
    r.add_argument("--variant", required=True)
    r.add_argument("--model", default=DEFAULT_MODEL, help="the jev: spec whose price is estimated and asked")
    r.add_argument("--endpoint", help="the OpenRouter base URL (default OPENROUTER_BASE_URL, else openrouter.ai)")
    r.add_argument("--send", action="store_true", help="send the requests (else a dry run)")
    r.add_argument("--budget-usd", type=float, help="stop once the provider's reported cost reaches this")
    r.add_argument("--limit", type=int, help="the first N decisions only")
    r.add_argument("--timeout", type=float, default=60.0)
    r.add_argument("--answers", help="write every response here (JSONL)")
    r.add_argument("--shuffle", type=int, help="send each choice's criteria in an order seeded by this (position bias)")
    r.add_argument("--json", help="write the report here")
    t = sub.add_parser("thresholds", help="the noul cuts that best read the lines, from a run's --answers (no call)")
    t.add_argument("dataset")
    t.add_argument("--variant", required=True)
    t.add_argument("--answers", required=True, help="the --answers file of a run of this dataset and variant")
    t.add_argument("--json")
    a = ap.parse_args(argv)
    if a.cmd == "thresholds":
        return thresholds_cmd(a)
    if a.cmd == "build":
        return build_set(a)
    if not str(a.model).startswith("jev:"):
        raise SystemExit("--model must be a jev: spec")
    return run_set(a)


if __name__ == "__main__":
    sys.exit(main())
