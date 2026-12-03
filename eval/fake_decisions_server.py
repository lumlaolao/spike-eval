#!/usr/bin/env python3
"""Loopback stub of OpenRouter's Decisions API (`POST .../alpha/decisions`) for free tests of a `jev:` seat. Stdlib only.

A decision model answers typed questions about a `state`; this stub answers them in the API's own shapes
(docs/harness/ARCHITECTURE.md section 9, "The Decisions bridge"; the shapes are those of OpenRouter's decisions-api
reference):

  choice  {"type": "choice", "choice": <key>, "probabilities": {key: p, ...}, "confidence": c}
  noul    {"type": "noul", "noul": p}
  score   {"type": "score", "score": <expected level>, "legend": {"0": criterion, ...},
           "probabilities": {"0": p, ...}, "confidence": c}

Policies (--policy):
  first   every choice takes its first key, every noul says --noul (default 0.6), every score its top level.
  last    every choice takes its last key (a play menu lists PASS last), every noul says 1 - --noul, every score its
          lowest level.
  random  seeded probabilities for every question: a choice's key is its likeliest, a noul is a draw in [0, 1], a
          score's probabilities are a draw and its score their expectation. Keyed on --seed, the question's key, its
          criteria and the state, so the same request always gets the same answers (a game replays) and two different
          asks do not share their draws.

Every request is appended to --log as one JSON line: call number, path, whether an Authorization header was present
(never its value; a loopback request carrying one is refused with 401), the model, the whole `state` and `questions`
as sent, the state's size in bytes, and the answers. So a test can assert exactly what a seat was asked.

The usage is billed like the provider's: input_tokens = state and questions bytes / 4, output_tokens 0, and cost at
--usd-per-mtok (default 0: the stub bills nothing). `--http-error STATUS` answers every request with that status.
Prints `LISTENING <port>` on stdout once bound. `answer_request` is the same answering as a function, for callers that
need no socket (eval/jev_probe.py's tests).
"""
import argparse
import hashlib
import json
import random
import sys
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

SERVED_MODEL = "fake/decisions-model"
PROVIDER = "loopback"
POLICIES = ("first", "last", "random")
# The API's cap on one choice's keys: a longer one is HTTP 422 "Dictionary should have at most 255 items" (measured,
# 2026-12-03).
MAX_CHOICE_KEYS = 255


class TooLong(ValueError):
    """A request the API answers 422 (a choice with more keys than it takes)."""


def _rng(seed, key, question, state):
    h = hashlib.sha256(json.dumps([str(seed), key, question, state], sort_keys=True).encode("utf-8")).hexdigest()
    return random.Random(int(h[:16], 16))


def _spread(keys, top, rng=None):
    """Probabilities over keys: `top` gets the largest share, the rest split what is left (or a seeded draw)."""
    if rng is not None:
        w = [rng.random() + 1e-6 for _ in keys]
        s = sum(w)
        return {k: round(x / s, 4) for k, x in zip(keys, w)}
    if len(keys) == 1:
        return {keys[0]: 1.0}
    rest = round(0.3 / (len(keys) - 1), 4)
    return {k: (0.7 if k == top else rest) for k in keys}


def answer_question(key, q, policy="first", seed=0, noul=0.6, state=None):
    """One question's answer in the API's shape; raises ValueError on a question the API would refuse."""
    if not isinstance(q, dict):
        raise ValueError("question %s is not an object" % key)
    t = q.get("type")
    crit = q.get("criteria")
    rng = _rng(seed, key, q, state) if policy == "random" else None
    if t == "choice":
        if not isinstance(crit, dict) or not crit:
            raise ValueError("choice %s has no criteria object" % key)
        if len(crit) > MAX_CHOICE_KEYS:
            raise TooLong("choice %s: dictionary should have at most %d items, not %d" % (key, MAX_CHOICE_KEYS, len(crit)))
        keys = list(crit)
        top = keys[0] if policy == "first" else keys[-1]
        probs = _spread(keys, top, rng)
        if rng is not None:
            top = max(keys, key=lambda k: (probs[k], -keys.index(k)))
        return {"type": "choice", "choice": top, "probabilities": probs, "confidence": round(probs[top], 4)}
    if t == "noul":
        if crit is not None and (not isinstance(crit, dict) or set(crit) != {"true", "false"}):
            raise ValueError("noul %s criteria must be exactly true and false" % key)
        p = round(rng.random(), 4) if rng is not None else (noul if policy == "first" else round(1 - noul, 4))
        return {"type": "noul", "noul": p}
    if t == "score":
        if not isinstance(crit, list) or not crit:
            raise ValueError("score %s criteria must be a non-empty ordered array" % key)
        levels = [str(i) for i in range(len(crit))]
        top = levels[-1] if policy == "first" else levels[0]
        probs = _spread(levels, top, rng)
        if rng is not None:
            top = max(levels, key=lambda k: (probs[k], -int(k)))
        score = round(sum(int(k) * p for k, p in probs.items()), 4)
        return {"type": "score", "score": score, "legend": {str(i): c for i, c in enumerate(crit)},
                "probabilities": probs, "confidence": round(probs[top], 4)}
    raise ValueError("question %s has type %r (choice, noul or score)" % (key, t))


def answer_request(body, policy="first", seed=0, noul=0.6, usd_per_mtok=0.0):
    """The response body for one Decisions request (a dict), as the API returns it; raises ValueError when the API
    would answer 400."""
    if not isinstance(body, dict) or not body.get("model"):
        raise ValueError("no model")
    if "state" not in body:
        raise ValueError("no state")
    qs = body.get("questions")
    if not isinstance(qs, dict) or not qs:
        raise ValueError("no questions")
    state = body["state"]
    answers = {k: answer_question(k, q, policy, seed, noul, state) for k, q in qs.items()}
    tokens = max(1, len(json.dumps({"state": state, "questions": qs}).encode("utf-8")) // 4)
    return {"id": "gen-dec-loopback", "model": SERVED_MODEL, "provider": PROVIDER, "answers": answers,
            "usage": {"input_tokens": tokens, "output_tokens": 0, "cost": round(tokens * usd_per_mtok / 1e6, 12)}}


class Handler(BaseHTTPRequestHandler):
    args = None
    lock = threading.Lock()
    calls = 0
    log = None

    def log_message(self, fmt, *a):  # quiet
        pass

    def do_POST(self):
        cls = type(self)
        with cls.lock:
            cls.calls += 1
            call = cls.calls
        raw = self.rfile.read(int(self.headers.get("Content-Length") or 0))
        entry = {"call": call, "path": self.path, "has_authorization": self.headers.get("Authorization") is not None}
        status, out = 200, None
        if entry["has_authorization"]:
            status, out = 401, {"error": {"message": "loopback stub refuses Authorization headers"}}
        elif not self.path.rstrip("/").endswith("/alpha/decisions"):
            status, out = 404, {"error": {"message": "not the Decisions endpoint: %s" % self.path}}
        elif cls.args.http_error:
            status, out = cls.args.http_error, {"error": {"message": "loopback stub error", "code": cls.args.http_error}}
        else:
            try:
                body = json.loads(raw.decode("utf-8"))
                entry.update(model=body.get("model"), state=body.get("state"), questions=body.get("questions"),
                             state_bytes=len(json.dumps(body.get("state"), ensure_ascii=False).encode("utf-8")))
                out = answer_request(body, cls.args.policy, cls.args.seed, cls.args.noul, cls.args.usd_per_mtok)
                entry["answers"] = out["answers"]
            except TooLong as e:
                status, out = 422, {"error": {"message": "HTTP 422: %s" % e}}
            except (ValueError, UnicodeDecodeError) as e:
                status, out = 400, {"error": {"message": str(e)}}
        entry["status"] = status
        if status != 200:
            entry["error"] = out["error"]["message"]
        if cls.log:
            with cls.lock:
                cls.log.write(json.dumps(entry, sort_keys=True) + "\n")
                cls.log.flush()
        data = json.dumps(out).encode("utf-8")
        try:
            self.send_response(status)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(data)))
            self.send_header("Connection", "close")
            self.end_headers()
            self.wfile.write(data)
        except (BrokenPipeError, ConnectionResetError):
            pass


def serve(args):
    """Bind and return the server (port in server_address); the caller runs serve_forever."""
    Handler.args = args
    Handler.calls = 0
    Handler.log = open(args.log, "a") if args.log else None
    srv = ThreadingHTTPServer(("127.0.0.1", args.port), Handler)
    srv.daemon_threads = True
    if Handler.log:
        log, close = Handler.log, srv.server_close
        srv.server_close = lambda: (close(), log.close())
    return srv


def parser():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--port", type=int, default=0, help="0 = pick a free port (printed as LISTENING <port>)")
    ap.add_argument("--policy", choices=POLICIES, default="first")
    ap.add_argument("--seed", default="0", help="--policy random: the seed its draws are keyed on")
    ap.add_argument("--noul", type=float, default=0.6, help="first/last: the probability of yes a noul gets")
    ap.add_argument("--usd-per-mtok", type=float, default=0.0, help="the bill's price per million input tokens")
    ap.add_argument("--http-error", type=int, default=0, metavar="STATUS", help="answer every request with STATUS")
    ap.add_argument("--log", help="JSONL request log")
    return ap


def main():
    srv = serve(parser().parse_args())
    print("LISTENING %d" % srv.server_address[1], flush=True)
    try:
        srv.serve_forever()
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    sys.exit(main())
