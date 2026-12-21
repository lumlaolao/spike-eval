#!/usr/bin/env python3
"""Demonstrations: a puzzle's proven solution as the `answer` calls that play it (format and use: eval/rl/README.md,
"Demonstrations and the curriculum").

    python3 eval/rl/demos.py --puzzles runs/rl/pools/train-v1 --out runs/rl/demos-train-v1.jsonl --jobs 3

Every generated or written puzzle carries its line in [solution]. This plays that line through the engine once
(the script arm, the same seat code and questions a model gets), keeps the answers it gave, and refuses a line that
did not solve. One JSON object per line:

  {"type": "demo", "puzzle", "puzzle_id", "puzzle_sha256", "seed", "stamps",
   "steps": [{"args": {"option": 5}, "field": "option", "picked": ["ACTIVATE ..."]}, ...]}

`rollout.py --demos FILE --policy demo` replays them as training examples; `--from-end K` starts a policy K decisions
before the end of each. Zero model calls. A demo holds for the interface it was recorded on: a step whose question
wants another field, or whose picked options read otherwise, is refused when played (mtg_env.prefix_mismatch).
"""
import argparse
import json
import re
import shutil
import sys
import tempfile
import threading
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))  # eval/, for evalpath, which adds eval/rl
import evalpath  # noqa: E402,F401
import eval_only  # noqa: E402
import mtg_env  # noqa: E402
import puzzle_baselines  # noqa: E402

CALL = re.compile(r"^TOOL CALL answer (\{.*\})$", re.S)


class DemoError(RuntimeError):
    """The written line did not solve the puzzle, or its answers could not be read back."""


def steps_of(rows):
    """The answers a script-arm game gave, in order, from its log rows (one `context_call` a request)."""
    steps = []
    for r in rows:
        if r.get("t") != "context_call":
            continue
        m = CALL.match(str(r.get("raw_reply", "")).strip())
        if not m:
            raise DemoError("a request was not answered by one answer call: %r" % str(r.get("raw_reply"))[:80])
        args = json.loads(m.group(1))
        legal = mtg_env.parse_ask([{"role": "user", "content": str(r.get("prompt", ""))}])
        steps.append({"args": args, "field": legal.get("field"), "picked": mtg_env.picked_text(args, legal)})
    return steps


def read_demo(puzzle, out_dir, seed=1):
    """The demo record of a finished script-arm run in out_dir."""
    rows = mtg_env._jsonl(Path(out_dir) / "puzzle-results.jsonl")
    if not rows:
        raise DemoError("no result row")
    row = rows[-1]
    if row.get("status") != "solved" or not row.get("script_played") or row.get("tainted_by_deckout"):
        raise DemoError("the line did not solve as written (%s, drift %r)" % (row.get("status"), row.get("script_drift")))
    logs = sorted(Path(out_dir).glob("game-*.jsonl"))
    steps = steps_of([r for f in logs for r in mtg_env._jsonl(f)])
    if not steps or len(steps) != row.get("model_calls"):
        raise DemoError("%d answers read back, the engine counted %s" % (len(steps), row.get("model_calls")))
    return {"type": "demo", "puzzle": str(puzzle), "puzzle_id": Path(puzzle).stem,
            "puzzle_sha256": eval_only.puzzle_sha(puzzle), "seed": seed, "stamps": mtg_env._stamps(row), "steps": steps}


def record(puzzle, build, seed=1):
    """Play one puzzle's written line and return its demo."""
    out = tempfile.mkdtemp(prefix="mtg-demo-")
    try:
        env = dict(puzzle_baselines.line_env(puzzle, "ai"), PUZZLE=str(Path(puzzle).resolve()), PZL_SEEDS=str(seed))
        build.run(env, out, timeout_s=600, quick=True)
        return read_demo(puzzle, out, seed)
    finally:
        shutil.rmtree(out, ignore_errors=True)


def load(path):
    """{puzzle sha256: demo} of a demo file."""
    return {d["puzzle_sha256"]: d for d in mtg_env._jsonl(path) if d.get("type") == "demo"}


def policy(steps):
    """A policy that plays these demo steps in order and refuses a question they were not recorded on."""
    left = list(steps)

    def play(obs):
        if not left:
            raise DemoError("a decision after the demo's last step")
        want = left.pop(0)
        why = mtg_env.prefix_mismatch(want, obs)
        if why:
            raise DemoError(why)
        return want["args"]
    return play


class Curriculum:
    """Where each puzzle starts, in decisions before the end of its demo: `start` at first, `step` further back once a
    group solves at least `up` of its attempts, `step` closer again when it solves none. A puzzle at its first
    decision (from_end >= the demo's length) is the whole puzzle."""

    def __init__(self, start=2, step=2, up=0.5):
        self.start, self.step, self.up, self.at = start, step, up, {}

    def from_end(self, puzzle_id):
        return self.at.get(puzzle_id, self.start)

    def update(self, puzzle_id, rewards, length):
        """Move one puzzle's start after a group's rewards (valid episodes only); returns the new from_end."""
        now = self.from_end(puzzle_id)
        if rewards:
            rate = sum(rewards) / len(rewards)
            if rate >= self.up:
                now = min(now + self.step, length)
            elif rate == 0:
                now = max(now - self.step, 1)
        self.at[puzzle_id] = now
        return now


def puzzle_files(paths):
    """The .pzl files named by a list of files and directories, in name order within a directory."""
    out = []
    for p in map(Path, paths):
        out += sorted(p.glob("*.pzl")) if p.is_dir() else [p]
    return out


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--puzzles", nargs="+", required=True, help=".pzl files or directories of them")
    ap.add_argument("--out", required=True, help="demo JSONL; a puzzle already in it is not played again")
    ap.add_argument("--jobs", type=int, default=1, help="JVMs at once (about 1 GB each)")
    ap.add_argument("--build", help="a compiled build (default: the newest acceptance build of this checkout)")
    ap.add_argument("--forge", help="Forge checkout (default $FORGE_HOME)")
    ap.add_argument("--allow-stale-build", action="store_true")
    a = ap.parse_args(argv)
    build = puzzle_baselines.Build(a.build, a.forge, None, a.allow_stale_build)
    out = Path(a.out)
    out.parent.mkdir(parents=True, exist_ok=True)
    have = load(out) if out.exists() else {}
    todo = [p for p in puzzle_files(a.puzzles) if eval_only.puzzle_sha(p) not in have]
    lock, bad = threading.Lock(), []

    def one(p):
        try:
            demo = record(p, build)
        except DemoError as e:
            with lock:
                bad.append("%s: %s" % (p.name, e))
            return
        with lock, open(out, "a", encoding="utf-8") as f:
            f.write(json.dumps(demo, sort_keys=True) + "\n")

    with ThreadPoolExecutor(max(1, a.jobs)) as ex:
        list(ex.map(one, todo))
    for b in bad:
        print("NO DEMO " + b)
    print("%d demos recorded, %d already there, %d puzzles gave none -> %s" % (
        len(todo) - len(bad), len(have), len(bad), out))
    return 1 if bad else 0


if __name__ == "__main__":
    sys.exit(main())
