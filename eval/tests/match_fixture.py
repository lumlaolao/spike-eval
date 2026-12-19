"""A best-of-three match file as LlmSpikeHeadless writes it under MATCH=bo3 (docs/harness/ARCHITECTURE.md, "Best of
three with sideboarding"), for the readers' tests: one JSONL per match, each game's rows then its game line (with
match_id, game_no and match; decision rows carry game_no), and after the last game one {"t":"match"} line.

Each test brings its own game-line and row builders (the shapes its reader already pins); this only lays them out as a
match does. Stdlib only."""
import json
import os


def match_rows(games, seed=7100, swap=False, line=True, **match_kw):
    """The rows of one match file. `games` is [(rows, game_line)] in game order: each row of a game gets its game_no
    when it is a decision, each game line the three match fields. line=False leaves the match line out (an interrupted
    match). The match line counts wins from the game lines (identity-keyed: "A" is deck identity A); a capped or
    invalid game, or nobody at two wins, makes its winner null as MatchMemory.matchLine does."""
    mid = "%d-%d" % (seed, 1 if swap else 0)
    out, winners = [], []
    for n, (rows, game) in enumerate(games, 1):
        for r in rows:
            out.append(dict(r, game_no=n) if r.get("t") == "decision" else dict(r))
        g = dict(game, seed=seed, swap=swap, match_id=mid, game_no=n, match="bo3")
        winners.append(g.get("winner"))
        out.append(g)
    if line:
        wa, wb = winners.count("A"), winners.count("B")
        capped = any(g.get("capped") for _, g in games)
        invalid = capped or "invalid" in winners
        m = {"t": "match", "match": "bo3", "match_id": mid, "seed": seed, "swap": swap, "games": len(games),
             "winner": None if invalid else "A" if wa >= 2 else "B" if wb >= 2 else None, "wins_a": wa, "wins_b": wb,
             "game_winners": winners, "capped": capped, "sideboarded_a": [0] * len(games),
             "sideboarded_b": [0] * len(games)}
        m.update(match_kw)
        out.append(m)
    return out


def write_match(directory, games, seed=7100, swap=False, line=True, name=None, **match_kw):
    """Write match_rows(...) as game-<seed>-<millis>.jsonl in `directory`; returns its path."""
    path = os.path.join(str(directory), name or "game-%d-%d.jsonl" % (seed, 1797000000000 + (1 if swap else 0)))
    with open(path, "w", encoding="utf-8") as f:
        for r in match_rows(games, seed, swap, line, **match_kw):
            f.write(json.dumps(r) + "\n")
    return path
