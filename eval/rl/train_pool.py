#!/usr/bin/env python3
"""The training puzzles: fresh boards from the puzzle generator that no suite holds (eval/rl/README.md, "The
training pool").

    python3 eval/rl/train_pool.py draw  --name train-v1 --seed 1 --spec red=300,drain=200 --boards runs/rl/pools/train-v1
    python3 eval/rl/demos.py --puzzles runs/rl/pools/train-v1 --out runs/rl/demos-train-v1.jsonl --jobs 3
    python3 eval/rl/train_pool.py seal  --name train-v1 --boards runs/rl/pools/train-v1 --demos runs/rl/demos-train-v1.jsonl
    python3 eval/rl/train_pool.py write --name train-v1 --boards runs/rl/pools/train-v1      # a fresh clone

`draw` writes candidate boards. `seal` keeps those whose line solved in the engine and writes the pool's manifest,
eval/rl/pools/<name>.json: the guard (eval_only.py) lets a board train only when a manifest or a suite lists its
bytes. `write` draws the same boards again from the manifest and checks every hash. Zero model calls.

A board is refused when a suite already holds the same cards, whatever its split, and the families in
eval_only.TEST_FAMILIES are never drawn: a model trained on this pool meets them for the first time in the benchmark.
"""
import argparse
import json
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))  # eval/, for evalpath, which adds eval/rl
import evalpath  # noqa: E402,F401
import demos  # noqa: E402
import eval_only  # noqa: E402
import puzzle_format  # noqa: E402
import puzzle_gen  # noqa: E402

TRIES = 10 ** 7   # draws a family may take to fill its count


def cards_of(text):
    """What makes two boards the same puzzle: the solver's cards by zone, and both players' other cards."""
    state = dict(l.split("=", 1) for l in text.splitlines() if "=" in l and l.split("=", 1)[0][:2] in ("p0", "p1"))
    zones = ("hand", "battlefield", "graveyard")
    return tuple(tuple(sorted(state.get(p + z, "").split(";"))) for p in ("p0", "p1") for z in zones)


def suite_boards():
    """cards_of every puzzle a suite file of this repository holds (Forge's own puzzles are not generated boards)."""
    out = set()
    for f in sorted(eval_only.SUITES.glob("*.json")):
        for rec in json.loads(f.read_text(encoding="utf-8")).get("puzzles") or []:
            if not str(rec.get("pzl", "")).startswith("forge:"):
                out.add(cards_of(puzzle_format.pzl_path(rec, evalpath.REPO).read_text(encoding="utf-8")))
    return out


def draw(spec, seed, taken):
    """{file stem: board text}: `spec` = {family: count}, one generator stream per family, none in `taken`."""
    held = sorted(set(spec) & set(eval_only.TEST_FAMILIES))
    if held:
        raise ValueError("test families are never training data: %s" % ", ".join(held))
    out, taken = {}, set(taken)
    for family, count in sorted(spec.items()):
        n = 0
        for b in puzzle_gen.iter_boards(family, TRIES, seed, TRIES):
            if n >= count:
                break
            stem = "%s_%s" % (family, b["key"])
            text = b["text"](stem)
            if cards_of(text) in taken:
                continue
            taken.add(cards_of(text))
            out[stem] = text
            n += 1
        if n < count:
            raise ValueError("%s gave %d boards of %d in %d draws" % (family, n, count, TRIES))
    return out


def manifest_path(name):
    return eval_only.POOLS / (name + ".json")


def write_boards(boards, folder):
    folder.mkdir(parents=True, exist_ok=True)
    for stem, text in boards.items():
        (folder / (stem + ".pzl")).write_text(text, encoding="utf-8")


def parse_spec(s):
    spec = {k: int(v) for k, _, v in (part.partition("=") for part in s.split(","))}
    unknown = sorted(set(spec) - set(puzzle_gen.FAMILIES))
    if unknown:
        raise ValueError("no such family: %s" % ", ".join(unknown))
    return spec


def seal(name, folder, demo_file):
    """The manifest of a drawn folder: the boards whose recorded demo solved."""
    drawn = json.loads((folder / "draw.json").read_text(encoding="utf-8"))
    have = demos.load(demo_file)
    puzzles = []
    for p in sorted(folder.glob("*.pzl")):
        demo = have.get(eval_only.puzzle_sha(p))
        if demo:
            puzzles.append({"id": p.stem, "family": p.stem.split("_")[0], "pzl_sha256": demo["puzzle_sha256"],
                            "decisions": len(demo["steps"]), "split": "train"})
    if not puzzles:
        raise ValueError("no board in %s has a demo in %s" % (folder, demo_file))
    return {"pool": name, "generator": "eval/puzzles/puzzle_gen.py", "seed": drawn["seed"], "spec": drawn["spec"],
            "puzzles": puzzles}


def redraw(manifest):
    """The boards of a manifest, drawn again; raises when the generator no longer gives the same bytes."""
    want = {p["id"]: p["pzl_sha256"] for p in manifest["puzzles"]}
    boards, need = {}, {}
    for stem in want:
        need.setdefault(stem.split("_")[0], set()).add(stem)
    for family, stems in sorted(need.items()):
        left = set(stems)
        for b in puzzle_gen.iter_boards(family, TRIES, manifest["seed"], TRIES):
            stem = "%s_%s" % (family, b["key"])
            if stem in left:
                boards[stem] = b["text"](stem)
                left.discard(stem)
                if not left:
                    break
        if left:
            raise ValueError("%d %s boards are not drawn any more (%s)" % (len(left), family, sorted(left)[:3]))
    off = [s for s, t in boards.items() if eval_only.hashlib.sha256(t.encode("utf-8")).hexdigest() != want[s]]
    if off:
        raise ValueError("%d boards are drawn with other bytes than the manifest's (%s)" % (len(off), sorted(off)[:3]))
    return boards


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("what", choices=("draw", "seal", "write"))
    ap.add_argument("--name", required=True)
    ap.add_argument("--boards", required=True, type=Path)
    ap.add_argument("--seed", type=int, default=1)
    ap.add_argument("--spec", help="draw: family=count,family=count")
    ap.add_argument("--demos", help="seal: the demo file of the drawn boards")
    a = ap.parse_args(argv)
    try:
        if a.what == "draw":
            if not a.spec:
                ap.error("draw needs --spec")
            if a.boards.exists() and any(a.boards.iterdir()):
                ap.error("%s is not empty" % a.boards)
            spec = parse_spec(a.spec)
            boards = draw(spec, a.seed, suite_boards())
            write_boards(boards, a.boards)
            (a.boards / "draw.json").write_text(json.dumps({"seed": a.seed, "spec": spec}) + "\n")
            print("%d candidate boards in %s" % (len(boards), a.boards))
        elif a.what == "seal":
            if not a.demos:
                ap.error("seal needs --demos")
            m = seal(a.name, a.boards, a.demos)
            manifest_path(a.name).parent.mkdir(parents=True, exist_ok=True)
            head, puzzles = dict(m, puzzles=[]), m["puzzles"]   # one puzzle a line: a small diff when one changes
            text = json.dumps(head, indent=1)[:-len("[]\n}")] + "[\n" + ",\n".join(
                "  " + json.dumps(p) for p in puzzles) + "\n ]\n}\n"
            manifest_path(a.name).write_text(text, encoding="utf-8")
            print("%d boards sealed in %s" % (len(puzzles), manifest_path(a.name)))
        else:
            boards = redraw(json.loads(manifest_path(a.name).read_text(encoding="utf-8")))
            write_boards(boards, a.boards)
            print("%d boards written to %s, every hash as sealed" % (len(boards), a.boards))
    except (ValueError, OSError) as e:
        print("train_pool: %s" % e, file=sys.stderr)
        return 2
    return 0


if __name__ == "__main__":
    sys.exit(main())
