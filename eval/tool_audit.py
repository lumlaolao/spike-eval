#!/usr/bin/env python3
"""Tool audit: what happened to every tool request the seat made in recorded games.

Reads `context_tool` / `context_call` rows (MEMORY_TOOLS=1 games) and sorts each request into:

  served      the tool ran and returned something
  REFUSED     the harness rejected the request's FORM (text grammar: the reply was not exactly one
              command line; native: the arguments were not valid). The model asked; the harness
              did not listen. This is a harness defect by construction.
  FAILED      the tool itself broke (a lookahead preview that threw). A harness defect: the model
              asked correctly and got nothing. Sixteen of sixteen spell previews in one arm went this
              way unnoticed while they were counted as served.
  empty       the tool ran and found nothing (`Matches=0`), the target did not exist, the option
              was one the tool does not cover (a preview of a non-spell option), or the decision
              is not one the tool previews (neither a priority menu nor an aim)
  bad-args    the tool ran and the arguments were wrong (an id out of range, a non-integer)
  exhausted   the request came after the per-ask budget was spent, so the decision got no answer

and reports how often the seat asked at all. It says nothing about whether asking was wise.
Stdlib only.

  python3 eval/tool_audit.py runs/lines/ctl/control runs/lines/ctl/lookahead
  python3 eval/tool_audit.py --json runs/some-arm
"""
import argparse
import glob
import json
import os
import sys
from collections import Counter

from jsonl_rows import read_rows

# Refusals of a request's FORM, by the message the harness answers with (ContextMemory.execute,
# ContextMemory.askNative, NativeTools.command).
FORM_ERRORS = ("ERROR: use exactly one", "ERROR: tool arguments", "ERROR: unknown tool", "ERROR: tool call has no name",
               "ERROR: malformed MEMORY command", "ERROR: unknown MEMORY command", "ERROR: a tool request must be a function call", "ERROR: `")


# text-call: a lookup written as text on a tool ask (the text protocol's form), not run (audit 14 item 9).
OUTCOMES = ("served", "REFUSED", "FAILED", "empty", "bad-args", "exhausted", "text-call")
# The decision answered by a call and the seat's plan note (AnswerTool): audited, but not lookups.
ANSWER_TOOLS = ("answer", "set_plan")


def _known_tools():
    with open(os.path.join(os.path.dirname(os.path.abspath(__file__)), "tooluse", "tools.json")) as f:
        return frozenset(t["function"]["name"] for t in json.load(f)["tools"]) | frozenset(ANSWER_TOOLS)


KNOWN_TOOLS = _known_tools()


def classify(request, result):
    result = result or ""
    # Outcomes are read from how the result STARTS: a served READ may quote any of these phrases.
    first = result.split("\n", 1)[0]
    # A native call naming no tool the seat has (eval/tooluse/tools.json, the answer tools): refused whatever the
    # harness answered.
    if (request or "").strip().startswith("TOOL CALL ") and tool_name(request) not in KNOWN_TOOLS:
        return "REFUSED"
    if result.startswith("ERROR: tool budget exhausted; a call written as text was not run"):
        return "text-call"
    # Both wordings: "no lookups left" since evidence-tools-v8 (critique T10), "tool budget exhausted" before.
    if result.startswith(("ERROR: tool budget exhausted", "ERROR: no lookups left")):
        return "exhausted"
    # A preview guard on a decision that is neither a priority menu nor an aim is the tool's documented
    # `empty` (the model gets a corrective hint; no lookup is spent), not a refused form.
    if result.startswith("ERROR: `simulate` previews an option of your priority menu"):
        return "empty"
    # A well-formed call naming an option that is not there. Checked before the form refusals because
    # a bad-args message can open with a backticked argument name ("`option` must be ..."), which the
    # "ERROR: `" form prefix below would otherwise claim as a refusal (runs/loop/g03 line 211).
    if "must be the number of" in first or "must be a CAST or ACTIVATE option" in first \
            or "must be a menu number of" in first:
        return "bad-args"
    if result.startswith(FORM_ERRORS) or (result.startswith("ERROR:") and " needs " in result.split("\n", 1)[0]):
        return "REFUSED"
    # The lookahead could not pay for or play the option on its copy (PlayerLookahead): the preview broke.
    if "(preview failed" in first or result.startswith("ERROR: preview") \
            or "(preview unavailable: the engine could not pay for or play" in first:
        return "FAILED"
    if "supports spell options only" in first or "a preview covers CAST and ACTIVATE" in first \
            or "(no preview)" in first or "(preview unavailable" in first:
        return "empty"
    if result.startswith("Matches=0") or (result.startswith("ERROR:") and (
            "found no visible object" in result or "is not available" in result or "no card named" in result)):
        return "empty"
    if result.startswith("ERROR"):
        return "bad-args"
    return "served"


def tool_name(request):
    r = (request or "").strip()
    if r.startswith("TOOL CALL "):
        return r.split()[2] if len(r.split()) > 2 else "?"
    for line in r.splitlines():
        w = line.strip().strip("`").split()
        if w and w[0] in ("MEMORY", "INSPECT", "RULES"):
            return {"INSPECT": "inspect", "RULES": "rules_lookup"}.get(w[0], "memory_" + (w[1].lower() if len(w) > 1 else "?"))
    return "?"


def audit(paths):
    out = {"games": 0, "model_calls": 0, "requests": 0, "by_outcome": Counter(), "by_tool": Counter(),
           "native_syntax_in_text": 0, "protocols": Counter(), "examples": {}, "answers": Counter(), "unreadable": 0}
    for path in paths:
        rows, unreadable = read_rows(path)
        out["unreadable"] += unreadable
        for n, r in rows:
            t = r.get("t")
            if t == "game":
                out["games"] += 1          # each game of a best-of-three match too: the counts are over its games
            elif t == "match":
                out["matches"] = out.get("matches", 0) + 1      # absent for single games: their output is unchanged
            elif t == "context_call":
                out["model_calls"] += 1
                out["protocols"][r.get("protocol") or "text"] += 1
            elif t == "context_tool":
                req, res = r.get("request") or "", r.get("result") or ""
                if tool_name(req) in ANSWER_TOOLS:
                    # The decision itself (AnswerTool), not a lookup: an invalid answer is a model
                    # mistake corrected in the same conversation, counted on the decision row.
                    out["answers"][(tool_name(req), "accepted" if not res.startswith("ERROR") else "invalid")] += 1
                    continue
                kind = classify(req, res)
                out["requests"] += 1
                out["by_outcome"][kind] += 1
                out["by_tool"][(tool_name(req), kind)] += 1
                # The model writing its own function-call markup into a TEXT reply.
                if not req.startswith("TOOL CALL ") and ("invoke name=" in req or "<tool_call" in req or '"tool_calls"' in req):
                    out["native_syntax_in_text"] += 1
                out["examples"].setdefault(kind, "%s:%d  %s  ->  %s" % (
                    os.path.basename(path), n, " ".join(req.split())[:110], " ".join(res.split())[:90]))
    return out


def pct(a, b):
    return "n/a" if not b else "%.0f%%" % (100.0 * a / b)


def report(name, a):
    print("%s: %d games%s, %d model calls (%s), %d tool requests (%.1f per 100 model calls)" % (
        name, a["games"], " (in %d best-of-three match%s)" % (a["matches"], "" if a["matches"] == 1 else "es")
        if a.get("matches") else "", a["model_calls"], ", ".join("%s %d" % kv for kv in sorted(a["protocols"].items())) or "none",
        a["requests"], 100.0 * a["requests"] / max(1, a["model_calls"])))
    for kind in OUTCOMES:
        n = a["by_outcome"].get(kind, 0)
        print("  %-10s %3d  (%s of requests)%s" % (kind, n, pct(n, a["requests"]),
                                                   "   e.g. " + a["examples"][kind] if kind in a["examples"] and kind != "served" else ""))
    if a["answers"]:
        print("  answer-tool calls (not lookups): " + ", ".join(
            "%s %s %d" % (t, k, n) for (t, k), n in sorted(a["answers"].items())))
    if a["native_syntax_in_text"]:
        print("  %d text request(s) carried the model's own function-call markup" % a["native_syntax_in_text"])
    tools = sorted(set(t for t, _ in a["by_tool"]))
    if tools:
        print("  by tool: " + "; ".join("%s %s" % (t, ", ".join(
            "%s %d" % (k, a["by_tool"][(t, k)]) for k in OUTCOMES if a["by_tool"].get((t, k))))
            for t in tools))
    if a["unreadable"]:
        print("  unreadable rows: %d (a log cut or corrupt)" % a["unreadable"])


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("paths", nargs="+", help="run directories or JSONL files")
    ap.add_argument("--json", action="store_true")
    ap.add_argument("--fail-on-refused", action="store_true",
                    help="exit 1 if any request was refused for its form or any tool failed (both are harness defects)")
    a = ap.parse_args(argv)
    per, allfiles = {}, []
    for p in a.paths:
        files = sorted(glob.glob(os.path.join(p, "*.jsonl"))) if os.path.isdir(p) else [p]
        if not files:
            ap.error("no JSONL in %s" % p)
        per[p] = audit(files)
        allfiles += files
    total = audit(allfiles)
    if a.json:
        def plain(x):
            return dict(x, by_outcome=dict(x["by_outcome"]), protocols=dict(x["protocols"]),
                        answers={"%s/%s" % k: v for k, v in x["answers"].items()},
                        by_tool={"%s/%s" % k: v for k, v in x["by_tool"].items()})
        print(json.dumps({"total": plain(total), "runs": {k: plain(v) for k, v in per.items()}}, indent=1))
    else:
        for p, res in per.items():
            report(p.rstrip("/"), res)
        if len(per) > 1:
            report("TOTAL", total)
    return 1 if a.fail_on_refused and (total["by_outcome"].get("REFUSED") or total["by_outcome"].get("FAILED")) else 0


if __name__ == "__main__":
    sys.exit(main())
