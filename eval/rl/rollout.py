#!/usr/bin/env python3
"""Run episodes of MtgEnv with a policy and write trajectories as JSONL (format: eval/rl/README.md).

    python3 eval/rl/rollout.py --puzzle eval/puzzles/hard/gen/drain_08bba3eb8d53.pzl --group-size 4 \\
        --policy random --out runs/rl/rollouts.jsonl

One JSON object per line, two kinds:
  {"type": "step", "episode_id", "group", "step", "kind", "messages", "legal", "action", "args", "accepted"}
  {"type": "episode", "episode_id", "run_id", "group", "puzzle"|"seed"|"deck", "reward", "valid", "n_steps",
   "stamps", "info", "guard", "puzzle_sha256"|"deck_sha256"}  (+ "eval_only" when the start is eval data)
An episode's step lines come first, then its episode line, so a reader can stream. `load_episodes`,
`grpo_groups` and `sft_examples` read the file back. Reward, validity and the training rules: eval/rl/README.md.

A policy is any callable obs -> action (an int is {option}, a list is {options}, a dict is the answer's arguments);
`random`, `first` and `demo` (a puzzle's recorded solution, demos.py) are built in; `module:function` loads one,
called from --jobs threads at once (`endpoint_policy:policy` asks a model server on this machine). This script does not take the
shared JVM lock: wrap the command in it when other agents share the machine.
"""
import argparse
import importlib
import json
import random
import statistics
import sys
import threading
import uuid
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))  # eval/, for evalpath, which adds eval/rl
import evalpath  # noqa: E402,F401
import demos  # noqa: E402
import eval_only  # noqa: E402
import mtg_env  # noqa: E402


# ------------------------------------------------------------------ policies

def first_policy(obs):
    """The first legal option everywhere (the lowest numbers, at least one pick when a pick is allowed)."""
    lg = obs.get("legal") or {}
    field = lg.get("field", "option")
    opts = [o["n"] for o in lg.get("options", [])]
    if field == "option":
        return {"option": min(opts)} if opts else {"option": 1}
    if field == "options":
        rows = sorted(n for n in opts if n not in (lg.get("alone") or []))   # a cancel row is not one of the N
        want = max(lg.get("min", 0), 1)
        if lg.get("repeat") and rows:   # exactly N picks over fewer rows: the rows are cycled
            return {"options": [rows[i % len(rows)] for i in range(min(want, lg.get("max", want)))]}
        return {"options": rows[:min(want, lg.get("max", len(rows)), len(rows))]}
    return _fallback(lg, rng=None)


def make_random_policy(seed=0):
    """A random legal answer (uniform over an `option` list; for `options`, a random count of random rows, or a row
    that goes alone with chance 1 in rows + 1); its stream is keyed on `seed`, so an episode replays."""
    rng = random.Random(seed)

    def policy(obs):
        lg = obs.get("legal") or {}
        field = lg.get("field", "option")
        opts = [o["n"] for o in lg.get("options", [])]
        if field == "option":
            return {"option": rng.choice(opts) if opts else 1}
        if field == "options":
            alone = [n for n in opts if n in (lg.get("alone") or [])]
            rows = [n for n in opts if n not in alone]
            # A row picked alone (the cancel row) is one more answer beside the picks among the others.
            if alone and rng.random() < 1.0 / (len(rows) + 1):
                return {"options": [rng.choice(alone)]}
            if lg.get("repeat") and rows:
                lo, hi = lg.get("min", 0), lg.get("max", len(rows))
                return {"options": sorted(rng.choices(rows, k=rng.randint(min(lo, hi), hi)))}
            lo, hi = lg.get("min", 0), min(lg.get("max", len(rows)), len(rows))
            return {"options": sorted(rng.sample(rows, rng.randint(min(lo, hi), hi)))}
        return _fallback(lg, rng)
    return policy


def _fallback(lg, rng):
    field = lg.get("field")
    if field == "keep":
        return {"keep": True if rng is None else rng.random() < 0.7}
    if field == "number":
        lo, hi = lg.get("min", 0), lg.get("max")
        return {"number": lo if (rng is None or hi is None) else rng.randint(lo, hi)}
    if field == "amounts":
        k, total = lg.get("count", 1), lg.get("total", 0)
        return {"amounts": [total] + [0] * (k - 1)}
    if field == "blocks":
        return {"blocks": []}
    if field == "card":
        return {"card": "Lightning Bolt"}
    return {"option": 1}


def load_policy(spec, seed=0):
    if spec == "random":
        return make_random_policy(seed)
    if spec == "first":
        return first_policy
    mod, _, fn = spec.partition(":")
    if not fn:
        raise SystemExit("--policy is random, first or module:function")
    return getattr(importlib.import_module(mod), fn)


# ------------------------------------------------------------------ rollout

class StampMismatch(RuntimeError):
    """An episode ran on another build or interface than the ones already in the file."""


def build_stamps(stamps):
    """The stamps that say which build and interface an episode ran on: all but the puzzle's own hash, which
    differs from puzzle to puzzle (with it, a file refused its second puzzle)."""
    return {k: v for k, v in (stamps or {}).items() if k != "pzl_sha256"}


def run_episode(env, policy, group, episode_id, out, reset_kwargs, max_steps=400, run_id=None, pin=None):
    """Play one episode and write its step lines and then its episode line to `out`, all at once when it ends (a
    crash leaves no half episode). A step line says whether the engine took the answer (`accepted`: False when
    the next observation is a correction). The env is closed, and its JVM with it, if the policy raises.
    `pin` ({} to start) holds the build stamps of the episodes already in the file: an episode with other stamps
    raises StampMismatch before anything is written."""
    lines, tools = [], None
    try:
        obs = env.reset(**reset_kwargs)
        tools = obs.get("tools")   # one list for the whole episode: kept on its record
        steps, reward, done, info = 0, 0.0, False, {}
        while not done:
            action = policy(obs)
            args = mtg_env.as_arguments(action, obs.get("legal"))
            line = {"type": "step", "episode_id": episode_id, "group": group, "step": obs["step"],
                    "kind": obs["kind"], "messages": obs["messages"], "legal": obs["legal"],
                    "action": action if not isinstance(action, tuple) else list(action), "args": args}
            if obs.get("tools") != tools:
                line["tools"] = obs.get("tools")
            steps += 1
            if steps >= max_steps:   # a runaway episode is cut and never trained on
                lines.append(dict(line, accepted=True))
                info = {"valid": False, "error": "max_steps"}
                env.close()
                break
            obs, reward, done, info = env.step(action)
            lines.append(dict(line, accepted=info.get("accepted", True)))
    except BaseException:
        env.close()
        raise
    stamps = info.get("stamps") or {}
    built = build_stamps(stamps)
    if pin is not None and built:
        if pin.setdefault("stamps", built) != built:
            raise StampMismatch("episode %s ran on %s, the file's episodes on %s" % (episode_id, built, pin["stamps"]))
    rec = {"type": "episode", "episode_id": episode_id, "run_id": run_id, "group": group, "reward": reward,
           "valid": bool(info.get("valid", False)), "n_steps": steps, "stamps": stamps, "info": info,
           "tools": tools}
    rec["guard"] = eval_only.GUARD_VERSION
    if env.eval_only:   # from the env, not info: a cut episode has no result info (close() leaves it)
        rec["eval_only"] = list(env.eval_only)
    rec.update({k: reset_kwargs[k] for k in ("puzzle", "seed", "deck") if reset_kwargs.get(k) is not None})
    if "puzzle" in rec:
        rec["puzzle_sha256"] = eval_only.puzzle_sha(rec["puzzle"])
    if "deck" in rec:
        rec["deck_sha256"] = eval_only.deck_sha(rec["deck"])
    rec["puzzle_id"] = Path(reset_kwargs["puzzle"]).stem if "puzzle" in reset_kwargs else None
    if reset_kwargs.get("prefix"):   # the decisions a demo played before the policy's first
        rec["prefix_steps"] = len(reset_kwargs["prefix"])
    out.write("".join(json.dumps(l, sort_keys=True) + "\n" for l in lines + [rec]))
    out.flush()
    return rec


def run_group(env, policy_spec, group, resets, out, policy_seed=0, max_steps=400, run_id=None, pin=None, demo=None):
    """One group: len(resets) episodes of one puzzle (attempt seeds) or of different games (game seeds). Returns
    the records. `run_id` (a uuid per invocation of this script) is in every episode id, so a crashed run's orphan
    step lines cannot be taken for the steps of a later episode with the same group and index."""
    run_id = run_id or uuid.uuid4().hex[:8]
    recs = []
    for i, kw in enumerate(resets):
        if policy_spec == "demo":
            policy = demos.policy(demo["steps"][len(kw.get("prefix") or ()):])
        else:
            policy = load_policy(policy_spec, seed="%s/%s/%s" % (policy_seed, group, i))
        recs.append(run_episode(env, policy, group, "%s:%s#%d" % (run_id, group, i), out, kw, max_steps, run_id, pin))
    return recs


class _Out:
    """The trajectory file as several threads write it: run_episode writes an episode in one call, so a lock on the
    call keeps episodes whole."""

    def __init__(self, f):
        self.f, self.lock = f, threading.Lock()

    def write(self, text):
        with self.lock:
            self.f.write(text)
            self.f.flush()

    def flush(self):
        pass


def run_groups(make_env, policy_spec, groups, out, jobs=1, **kw):
    """Play `groups` ([(group, resets, demo)]) on `jobs` environments at once, one JVM each; the records in group
    order. The first error stops the groups not yet started, closes every environment, and is raised."""
    local, envs, stop, out = threading.local(), [], threading.Event(), _Out(out)

    def one(g):
        if stop.is_set():
            return []
        if not hasattr(local, "env"):
            local.env = make_env()
            envs.append(local.env)
        try:
            return run_group(local.env, policy_spec, g[0], g[1], out, demo=g[2], **kw)
        except BaseException:
            stop.set()
            raise
    try:
        with ThreadPoolExecutor(max(1, jobs)) as ex:
            return [r for recs in ex.map(one, groups) for r in recs]
    finally:
        for e in envs:
            e.close()


# ------------------------------------------------------------------ readers for training

def read_episodes(path):
    """(episodes, n_pre_guard): `load_episodes`'s records, and how many episode lines had no `guard` field."""
    steps, eps, pre_guard = {}, [], 0
    for line in Path(path).read_text(encoding="utf-8").splitlines():
        if not line.strip():
            continue
        try:
            row = json.loads(line)
        except ValueError:
            continue
        if row.get("type") == "step":
            if row.get("step") == 1:
                steps.clear()   # one episode is written at a time: whatever is pending belongs to a dead one
            steps.setdefault(row["episode_id"], []).append(row)
        elif row.get("type") == "episode":
            own = steps.pop(row["episode_id"], [])
            if not row.get("guard"):
                pre_guard += 1
            elif [s.get("step") for s in own] == list(range(1, len(own) + 1)) and len(own) == row.get("n_steps"):
                eps.append(dict(row, steps=own))
    return eps, pre_guard


def load_episodes(path):
    """[{episode record + "steps": [step lines]}], in file order. Dropped: a trailing episode cut off mid-write, the
    step lines of a run that died before its episode line, an episode whose steps are not numbered 1..n_steps and
    an episode with no `guard` field (written before the guard: counted on stderr)."""
    eps, pre_guard = read_episodes(path)
    if pre_guard:
        print("load_episodes: dropped %d episode(s) in %s written before the guard (no guard field)" % (pre_guard, path),
              file=sys.stderr)
    return eps


def trainable(e):
    """An episode a trainer may use: valid (no lost decision, no dead bridge, a verdict), not marked eval-only, and
    still clean when its recorded seed, puzzle hash and deck are judged again: the mark is not trusted."""
    return (bool(e.get("valid")) and not e.get("eval_only") and not e.get("info", {}).get("lost_decisions")
            and not eval_only.episode_reasons(e))


def grpo_groups(episodes, normalize=True):
    """{group: [{"episode_id", "reward", "advantage", "steps"}]} for trainable episodes. The advantage is the
    group-relative one, (r - mean) / (std + 1e-6) (or r - mean when normalize is False). A group whose rewards
    are all equal, including one with a single valid episode left after the others were dropped, has advantage 0
    everywhere, i.e. no gradient (the usual all-fail group of a hard puzzle). A group is one run's: two runs may have
    played another policy (the demos, an older checkpoint), which is no baseline for this one. `steps` holds only the decisions the
    engine took: a refused answer is not a step to reinforce or to penalize."""
    groups = {}
    for e in episodes:
        if trainable(e):
            key = "%s:%s" % (e["run_id"], e["group"]) if e.get("run_id") else e["group"]
            groups.setdefault(key, []).append(e)
    out = {}
    for g, eps in groups.items():
        rs = [e["reward"] for e in eps]
        mean = statistics.fmean(rs)
        std = statistics.pstdev(rs)
        out[g] = [{"episode_id": e["episode_id"], "reward": e["reward"],
                   "advantage": (e["reward"] - mean) / (std + 1e-6) if normalize else e["reward"] - mean,
                   "steps": [s for s in e["steps"] if s.get("accepted") is not False]} for e in eps]
    return out


def sft_examples(episodes):
    """Rejection sampling: one chat example per accepted decision of every trainable, solved episode: the messages
    and the tools the policy saw (a chat template writes both into the prompt, so they are the benchmark's own), and
    the `answer` call it made as the assistant turn. A step the engine refused is not an
    example (its answer was wrong, whatever the episode's reward)."""
    ex = []
    for e in episodes:
        if not (trainable(e) and e.get("reward", 0) > 0):
            continue
        for s in e["steps"]:
            if s.get("accepted") is False:
                continue
            call = {"id": "call_answer_%d" % s["step"], "type": "function",
                    "function": {"name": "answer", "arguments": json.dumps(s["args"])}}
            ex.append({"episode_id": e["episode_id"], "step": s["step"],
                       "messages": s["messages"] + [{"role": "assistant", "content": None, "tool_calls": [call]}],
                       "tools": s.get("tools") or e.get("tools") or []})
    return ex


# ------------------------------------------------------------------ command line

def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--puzzle", action="append", default=[], help="a .pzl file or a directory of them (repeatable)")
    ap.add_argument("--limit", type=int, help="play only the first N puzzles")
    ap.add_argument("--demos", help="demo file (demos.py): needed by --policy demo and --from-end")
    ap.add_argument("--from-end", type=int, help="start each puzzle this many decisions before the end of its demo "
                                                 "(a demo no longer than this starts at its first decision)")
    ap.add_argument("--jobs", type=int, default=1, help="JVMs at once (about 1 GB each)")
    ap.add_argument("--game-seed", action="append", type=int, default=[], help="a game seed (repeatable)")
    ap.add_argument("--deck", help="deck file for --game-seed")
    ap.add_argument("--group-size", type=int, default=1, help="episodes per puzzle (seeds 1..G) / per game seed")
    ap.add_argument("--policy", default="random", help="random | first | demo | module:function")
    ap.add_argument("--policy-seed", default="0")
    ap.add_argument("--max-steps", type=int, default=400)
    ap.add_argument("--out", required=True, help="trajectory JSONL (refused when it has content, unless --append)")
    ap.add_argument("--append", action="store_true", help="add to a non-empty --out")
    ap.add_argument("--allow-eval-only", action="store_true",
                    help="play heldout puzzles / reserved seeds anyway, for a floor measurement: the episodes are "
                         "marked eval_only and the readers never train on them")
    ap.add_argument("--keep-out", action="store_true", help="keep the JVM scratch directories")
    ap.add_argument("--build", help="a compiled build (default: the newest acceptance build of this checkout)")
    ap.add_argument("--forge", help="Forge checkout (default $FORGE_HOME)")
    ap.add_argument("--allow-stale-build", action="store_true")
    a = ap.parse_args(argv)
    a.puzzle = [str(p) for p in demos.puzzle_files(a.puzzle)][:a.limit]
    if not a.puzzle and not a.game_seed:
        ap.error("give --puzzle or --game-seed")
    attempts = range(1, a.group_size + 1)
    if (a.policy == "demo" or a.from_end is not None) and not a.demos:
        ap.error("--policy demo and --from-end need --demos")
    if a.from_end is not None and a.from_end < 1:
        ap.error("--from-end is at least 1: the policy needs a decision to make")
    by_sha = demos.load(a.demos) if a.demos else {}
    resets = []
    for p in a.puzzle:
        demo, name, start = by_sha.get(eval_only.puzzle_sha(p)), Path(p).stem, {}
        if a.demos and demo is None:
            ap.error("%s has no demo in %s" % (p, a.demos))
        if a.from_end is not None:
            start = {"prefix": demo["steps"][:max(0, len(demo["steps"]) - a.from_end)]}
            name += "@-%d" % a.from_end   # another start is another problem: its rewards are another group's
        resets.append((name, [dict(start, puzzle=p, seed=s) for s in attempts], demo))
    resets += [("game-%d" % s, [{"seed": s + i, "deck": a.deck} for i in range(a.group_size)], None)
               for s in a.game_seed]
    dup = eval_only.duplicate_groups(a.puzzle, a.game_seed, a.group_size)
    if dup:
        ap.error("a group would be played twice: %s" % "; ".join(dup))
    why = sorted({w for _, rs, _ in resets for kw in rs for w in eval_only.reasons(
        puzzle=kw.get("puzzle"), seeds=[kw["seed"]], deck=kw.get("deck"), game=kw.get("puzzle") is None)})
    if why and not a.allow_eval_only:
        ap.error("eval-only data, never training data (eval/rl/README.md, \"Eval-only data\"): %s; "
                 "--allow-eval-only plays it marked eval_only" % "; ".join(why))
    out_path = Path(a.out)
    pin, glue = {}, False
    if out_path.exists() and out_path.stat().st_size:
        if not a.append:
            ap.error("%s is not empty: a rollout does not append unless --append" % a.out)
        old, pre_guard = read_episodes(out_path)
        if pre_guard and not old:
            ap.error("%s holds only episodes written before the guard (%d): the readers drop them, so appending "
                     "pins no stamps; start a new file" % (a.out, pre_guard))
        known = {json.dumps(b, sort_keys=True): b for b in (build_stamps(e.get("stamps")) for e in old) if b}
        if len(known) > 1:
            ap.error("%s already mixes builds or interfaces (%d stamp sets): it cannot take more" % (a.out, len(known)))
        if known:
            pin["stamps"] = next(iter(known.values()))
        with open(out_path, "rb") as f:   # a run that died mid-line left no newline: the next line must not glue on
            f.seek(-1, 2)
            glue = f.read(1) != b"\n"
    out_path.parent.mkdir(parents=True, exist_ok=True)
    run_id = uuid.uuid4().hex[:8]
    launcher = mtg_env.JvmLauncher(a.build, a.forge, allow_stale=a.allow_stale_build)

    def make_env():
        return mtg_env.MtgEnv(launcher=launcher, keep_out=a.keep_out, allow_eval_only=a.allow_eval_only,
                              attempts=a.group_size if a.puzzle else 1)
    try:
        with open(out_path, "a", encoding="utf-8") as out:
            if glue:
                out.write("\n")
                out.flush()
            recs = run_groups(make_env, a.policy, resets, out, a.jobs, policy_seed=a.policy_seed,
                              max_steps=a.max_steps, run_id=run_id, pin=pin)
    except StampMismatch as e:
        print("refusing to mix builds in one file: %s" % e, file=sys.stderr)
        return 2
    for r in recs:
        print("%s reward=%s valid=%s steps=%d status=%s" % (r["episode_id"], r["reward"], r["valid"], r["n_steps"],
                                                           r["info"].get("status", r["info"].get("winner"))))
    ok = [r for r in recs if r["valid"]]
    print("%d episodes, %d valid, %d solved or won (%s)" % (
        len(recs), len(ok), sum(r["reward"] > 0 for r in ok), a.policy))
    return 0


if __name__ == "__main__":
    sys.exit(main())
