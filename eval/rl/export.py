#!/usr/bin/env python3
"""Trajectories as training files (eval/rl/README.md, "From rollouts to a training file").

    python3 eval/rl/export.py sft runs/rl/demo-rollouts.jsonl --out runs/rl/sft.jsonl [--val 0.05]
    python3 eval/rl/export.py rl  runs/rl/rollouts.jsonl      --out runs/rl/rl.jsonl

`sft`: one line a decision of a solved episode, {"messages", "tools"}, the chat format trainers read. A call's
arguments are an object, as TRL and the Hugging Face chat templates want them; --string-arguments writes the JSON
string the OpenAI protocol and hosted fine-tuning services use. `rl`: the same for every trainable episode, plus {"group", "reward", "advantage"}.
Every episode is judged again by the guard before it is written (rollout.trainable). `--val F` moves whole puzzles,
a fraction F of them, to <out>.val.jsonl, so a validation decision never comes from a training puzzle.
"""
import argparse
import hashlib
import json
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))  # eval/, for evalpath, which adds eval/rl
import evalpath  # noqa: E402,F401
import rollout  # noqa: E402


def examples(what, episodes):
    """[(puzzle or game group, example)] of the trainable episodes."""
    if what == "sft":
        start = {e["episode_id"]: e.get("puzzle_id") or e["group"] for e in episodes}
        return [(start[x["episode_id"]], {"messages": x["messages"], "tools": x["tools"]})
                for x in rollout.sft_examples(episodes)]
    by_id = {e["episode_id"]: e for e in episodes}
    out = []
    for group, eps in rollout.grpo_groups(episodes).items():
        for g in eps:
            e = by_id[g["episode_id"]]
            # sft_examples writes the chat example of a rewarded episode; here every episode's decisions are wanted
            for x in rollout.sft_examples([dict(e, reward=1.0)]):
                out.append((e.get("puzzle_id") or group, {
                    "messages": x["messages"], "tools": x["tools"], "group": group, "episode_id": e["episode_id"],
                    "step": x["step"], "reward": g["reward"], "advantage": g["advantage"]}))
    return out


def object_arguments(example):
    """The example with each tool call's arguments as an object, and no null `content` beside a call."""
    def message(m):
        m = {k: v for k, v in m.items() if not (k == "content" and v is None)}
        if m.get("tool_calls"):
            m["tool_calls"] = [dict(c, function=dict(c["function"], arguments=json.loads(c["function"]["arguments"])))
                               for c in m["tool_calls"]]
        return m
    return dict(example, messages=[message(m) for m in example["messages"]])


def in_val(name, fraction):
    """Whether a puzzle is a validation puzzle: by its name's hash, so it stays one across files and runs."""
    return int(hashlib.sha256(str(name).encode("utf-8")).hexdigest()[:8], 16) / 2 ** 32 < fraction


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("what", choices=("sft", "rl"))
    ap.add_argument("rollouts", nargs="+")
    ap.add_argument("--out", required=True)
    ap.add_argument("--val", type=float, default=0.0, help="fraction of the puzzles kept for validation")
    ap.add_argument("--string-arguments", action="store_true", help="tool-call arguments as JSON strings (OpenAI)")
    a = ap.parse_args(argv)
    episodes = [e for p in a.rollouts for e in rollout.load_episodes(p)]
    ex = examples(a.what, episodes)
    if not a.string_arguments:
        ex = [(n, object_arguments(x)) for n, x in ex]
    out = Path(a.out)
    out.parent.mkdir(parents=True, exist_ok=True)
    parts = {out: [x for n, x in ex if not in_val(n, a.val)]}
    if a.val:
        parts[out.with_suffix(".val.jsonl")] = [x for n, x in ex if in_val(n, a.val)]
    for path, rows in parts.items():
        path.write_text("".join(json.dumps(x) + "\n" for x in rows), encoding="utf-8")
        print("%d examples -> %s" % (len(rows), path))
    left_out = sum(not rollout.trainable(e) for e in episodes)
    print("%d episodes read, %d not trainable (invalid, or eval-only data)" % (len(episodes), left_out))
    return 0 if ex else 1


if __name__ == "__main__":
    sys.exit(main())
