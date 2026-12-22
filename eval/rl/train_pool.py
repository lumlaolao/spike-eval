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

A board is refused, when drawn, sealed and written, if a suite board of any split has its cards but one (zones and
basic lands do not count) or its solution but two steps (whatever their order). The families in eval_only.TEST_FAMILIES are never drawn: a model trained on
this pool meets them for the first time in the benchmark.
"""
import argparse
import json
import sys
from collections import Counter
from concurrent.futures import ProcessPoolExecutor
from itertools import repeat
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))  # eval/, for evalpath, which adds eval/rl
import evalpath  # noqa: E402,F401
import demos  # noqa: E402
import eval_only  # noqa: E402
import puzzle_format  # noqa: E402
import puzzle_gen  # noqa: E402

TRIES = 10 ** 7   # draws a family may take to fill its count
MIN_CARDS = 2     # nonbasic cards a training board differs by from every suite board, at the least
MIN_STEPS = 3     # and steps of its solution: a card the solution never plays makes no new puzzle
BASICS = ("Plains", "Island", "Swamp", "Mountain", "Forest")
ZONES = ("hand", "battlefield", "graveyard", "exile", "command")


def cards_of(text):
    """The cards each player has, whatever their zone and without basic lands: {(player, card name): count}. A board
    with one card moved, or one land more, is the same puzzle here."""
    state = dict(l.split("=", 1) for l in text.splitlines() if "=" in l and l.split("=", 1)[0][:2] in ("p0", "p1"))
    names = ((p, c.split("|")[0].strip()) for p in ("p0", "p1") for z in ZONES for c in state.get(p + z, "").split(";"))
    return Counter(k for k in names if k[1] and k[1] not in BASICS)


def distance(a, b):
    """How many entries must be exchanged to turn one Counter (cards_of, solution_of) into the other."""
    return max(sum((a - b).values()), sum((b - a).values()))


def solution_of(text):
    """The steps of a board's written solution, without their order: {step: count}."""
    part = text.partition("[solution]")[2].partition("\n[")[0]
    return Counter(l.strip() for l in part.splitlines() if l.strip() and not l.startswith("#"))


def suite_boards():
    """(cards_of each, solution_of each) of the puzzles this repository's suite files hold, whatever their split (Forge's
    own puzzles are not generated boards)."""
    cards, solutions = [], []
    for f in sorted(eval_only.SUITES.glob("*.json")):
        for rec in json.loads(f.read_text(encoding="utf-8")).get("puzzles") or []:
            if not str(rec.get("pzl", "")).startswith("forge:"):
                text = puzzle_format.pzl_path(rec, evalpath.REPO).read_text(encoding="utf-8")
                cards.append(cards_of(text))
                solutions.append(solution_of(text))
    return cards, [s for s in solutions if s]


def problem(text, held):
    """Why a board may not be training data, or None: a test family, or a near-copy of a suite board or of its solution."""
    family = text.partition("Rule:generated-")[2].split(None, 1)[:1]
    if not family or family[0] in eval_only.TEST_FAMILIES:
        return "its family (%s) is a test family or unnamed" % (family or ["none"])[0]
    cards, solutions = held
    mine = cards_of(text)
    if any(distance(mine, c) < MIN_CARDS for c in cards):
        return "fewer than %d cards differ from a suite board" % MIN_CARDS
    steps = solution_of(text)
    if any(distance(steps, s) < MIN_STEPS for s in solutions):
        return "fewer than %d steps of its solution differ from a suite board's" % MIN_STEPS
    return None


def by_family(work, *columns):
    """{stem: text} of work(family, ...) for each family, one process a family: the generator is pure Python."""
    out = {}
    with ProcessPoolExecutor(min(4, max(1, len(columns[0])))) as ex:
        for boards in ex.map(work, *columns):
            out.update(boards)
    return out


def draw(spec, seed, held):
    """{file stem: board text}: `spec` = {family: count}, one generator stream per family, no board with a problem."""
    test = sorted(set(spec) & set(eval_only.TEST_FAMILIES))
    if test:
        raise ValueError("test families are never training data: %s" % ", ".join(test))
    families = sorted(spec)
    return by_family(draw_family, families, [spec[f] for f in families], repeat(seed), repeat(held))


def draw_family(family, count, seed, held):
    out, taken = {}, set()
    for b in puzzle_gen.iter_boards(family, TRIES, seed, TRIES):
        if len(out) >= count:
            break
        stem = "%s_%s" % (family, b["key"])
        text = b["text"](stem)
        same = frozenset(cards_of(text).items())
        if same not in taken and not problem(text, held):
            taken.add(same)
            out[stem] = text
    if len(out) < count:
        raise ValueError("%s gave %d boards of %d in %d draws" % (family, len(out), count, TRIES))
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
    puzzles, held = [], suite_boards()   # checked again here: a suite may have grown, or a file changed, since the draw
    for p in sorted(folder.glob("*.pzl")):
        demo = have.get(eval_only.puzzle_sha(p))
        if demo:
            why = problem(p.read_text(encoding="utf-8"), held)
            if why:
                raise ValueError("%s may not train: %s" % (p.name, why))
            puzzles.append({"id": p.stem, "family": p.stem.split("_")[0], "pzl_sha256": demo["puzzle_sha256"],
                            "decisions": len(demo["steps"]), "split": "train"})
    if not puzzles:
        raise ValueError("no board in %s has a demo in %s" % (folder, demo_file))
    return {"pool": name, "generator": "eval/puzzles/puzzle_gen.py", "seed": drawn["seed"], "spec": drawn["spec"],
            "puzzles": puzzles}


def redraw(manifest):
    """The boards of a manifest, drawn again; raises when the generator no longer gives the same bytes or one may not train."""
    want = {p["id"]: p["pzl_sha256"] for p in manifest["puzzles"]}
    need = {}
    for stem in want:
        need.setdefault(stem.split("_")[0], set()).add(stem)
    families = sorted(need)
    boards = by_family(redraw_family, families, [need[f] for f in families], repeat(manifest["seed"]))
    off = [s for s, t in boards.items() if eval_only.hashlib.sha256(t.encode("utf-8")).hexdigest() != want[s]]
    if off:
        raise ValueError("%d boards are drawn with other bytes than the manifest's (%s)" % (len(off), sorted(off)[:3]))
    held = suite_boards()     # a suite may have grown since the pool was sealed
    for s, t in sorted(boards.items()):
        why = problem(t, held)
        if why:
            raise ValueError("%s may not train any more: %s" % (s, why))
    return boards


def redraw_family(family, stems, seed):
    boards = {}
    for b in puzzle_gen.iter_boards(family, TRIES, seed, TRIES):
        stem = "%s_%s" % (family, b["key"])
        if stem in stems:
            boards[stem] = b["text"](stem)
            if len(boards) == len(stems):
                return boards
    left = sorted(stems - set(boards))
    raise ValueError("%d %s boards are not drawn any more (%s)" % (len(left), family, left[:3]))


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
