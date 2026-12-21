#!/usr/bin/env python3
"""Tests for eval/rl/train_pool.py: what a training pool may hold, its manifest, and the committed pools.

    python3 eval/tests/test_train_pool.py
"""
import json
import shutil
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "eval"))
import evalpath  # noqa: E402,F401
import eval_only  # noqa: E402
import puzzle_gen  # noqa: E402
import train_pool  # noqa: E402


class PoolTest(unittest.TestCase):
    def setUp(self):
        self.root = Path(tempfile.mkdtemp(prefix="test-pool-"))
        self.addCleanup(shutil.rmtree, self.root, True)
        patch = mock.patch.object(eval_only, "POOLS", self.root / "pools")
        patch.start()
        self.addCleanup(patch.stop)

    def run_main(self, *argv):
        return train_pool.main([str(a) for a in argv])

    def demos_of(self, folder, skip=()):
        f = self.root / "demos.jsonl"
        f.write_text("".join(json.dumps({"type": "demo", "puzzle_sha256": eval_only.puzzle_sha(p), "steps": [1, 2]})
                             + "\n" for p in sorted(folder.glob("*.pzl")) if p.stem not in skip))
        return f

    def test_a_sealed_pool_trains_and_an_unsealed_board_does_not(self):
        boards = self.root / "b"
        self.assertEqual(self.run_main("draw", "--name", "t", "--spec", "storm=3", "--boards", boards), 0)
        files = sorted(boards.glob("*.pzl"))
        self.assertEqual(len(files), 3)
        self.assertIn("not listed in any suite or training pool", eval_only.reasons(puzzle=files[0], seeds=[1])[0])
        demos = self.demos_of(boards, skip=(files[2].stem,))      # its line did not solve: it stays out
        self.assertEqual(self.run_main("seal", "--name", "t", "--boards", boards, "--demos", demos), 0)
        self.assertEqual([eval_only.reasons(puzzle=f, seeds=[1]) == [] for f in files], [True, True, False])
        again = self.root / "again"
        self.assertEqual(self.run_main("write", "--name", "t", "--boards", again), 0)
        self.assertEqual({p.name: p.read_bytes() for p in again.glob("*.pzl")}, {p.name: p.read_bytes() for p in files[:2]})

    def test_a_manifest_the_generator_no_longer_draws_is_refused(self):
        boards = self.root / "b"
        self.run_main("draw", "--name", "t", "--spec", "storm=1", "--boards", boards)
        self.run_main("seal", "--name", "t", "--boards", boards, "--demos", self.demos_of(boards))
        path = train_pool.manifest_path("t")
        path.write_text(path.read_text().replace('"pzl_sha256": "', '"pzl_sha256": "0', 1))
        self.assertEqual(self.run_main("write", "--name", "t", "--boards", self.root / "c"), 2)
        self.assertFalse((self.root / "c").exists())

    def test_a_board_a_suite_holds_is_never_drawn(self):
        b = next(puzzle_gen.iter_boards("storm", 1, 1))
        text = b["text"]("storm_x")
        got = train_pool.draw({"storm": 2}, 1, ([train_pool.cards_of(text)], []))
        self.assertEqual(len(got), 2)
        for t in got.values():
            self.assertGreaterEqual(train_pool.distance(train_pool.cards_of(text), train_pool.cards_of(t)), 2)

    def test_a_near_copy_of_a_suite_board_is_refused(self):
        """Review of 2026-12-21: a drawn board was a held-out one with Gravecrawler in the graveyard, not the hand."""
        held = train_pool.suite_boards()
        text = (ROOT / "eval/puzzles/hard/gen/drain_08bba3eb8d53.pzl").read_text()
        hand = next(l for l in text.splitlines() if l.startswith("p0hand="))
        card = next(c for c in hand[7:].split(";") if c not in train_pool.BASICS)
        moved = text.replace(hand, hand.replace(card, "Swamp", 1)).replace("p0battlefield=", "p0battlefield=%s;" % card)
        other = text.replace(card, "Grizzly Bears")
        for t in (text, moved, other):
            self.assertIn("cards differ", train_pool.problem(t, held))
        cards, solutions = held
        self.assertIn("steps of its solution", train_pool.problem(text, ([], solutions)))
        self.assertIsNone(train_pool.problem(text, ([], [])))
        self.assertIn("test family", train_pool.problem(text.replace("generated-drain", "generated-tokens"), ([], [])))

    def test_a_card_the_solution_never_plays_makes_no_new_puzzle(self):
        """Review of 2026-12-21: a drawn board was a held-out one with Shock for Chain Lightning and an idle Goblin Guide:
        two cards differ, one step does."""
        text = (ROOT / "eval/puzzles/hard/gen/ping_e8c0c30d8064.pzl").read_text()
        self.assertIn("cast Chain Lightning", text)
        near = text.replace("Chain Lightning", "Shock").replace("p0hand=", "p0hand=Goblin Guide;", 1)
        self.assertGreaterEqual(train_pool.distance(train_pool.cards_of(text), train_pool.cards_of(near)), 2)
        self.assertIn("steps of its solution", train_pool.problem(near, train_pool.suite_boards()))

    def test_seal_checks_every_board_again(self):
        boards = self.root / "b"
        self.run_main("draw", "--name", "t", "--spec", "storm=1", "--boards", boards)
        shutil.copy(ROOT / "eval/puzzles/hard/gen/drain_08bba3eb8d53.pzl", boards)
        self.assertEqual(self.run_main("seal", "--name", "t", "--boards", boards, "--demos", self.demos_of(boards)), 2)
        self.assertFalse(train_pool.manifest_path("t").exists())

    def test_every_generated_suite_board_is_known_by_its_cards(self):
        cards, solutions = train_pool.suite_boards()
        text = (ROOT / "eval/puzzles/hard/gen/drain_08bba3eb8d53.pzl").read_text()
        self.assertIn(train_pool.cards_of(text), cards)
        self.assertGreater(len(cards), 400)
        self.assertGreater(len(solutions), 100)

    def test_a_test_family_is_never_drawn(self):
        self.assertEqual(self.run_main("draw", "--name", "t", "--spec", "tokens=1", "--boards", self.root / "b"), 2)
        self.assertFalse((self.root / "b").exists())


class CommittedPoolsTest(unittest.TestCase):
    """The pools this repository ships: nothing in one is a benchmark puzzle, a near-copy of one or of a test family,
    and the generator still draws them (the first board of three families here; `train_pool.py write` checks all)."""

    def test_the_committed_pools(self):
        held = train_pool.suite_boards()
        in_suites = eval_only.puzzle_splits()
        pools = sorted(eval_only.POOLS.glob("*.json"))
        self.assertIn("train-v1", [f.stem for f in pools])      # the pool the guide writes
        for f in pools:
            m = json.loads(f.read_text())
            self.assertEqual(m["pool"], f.stem)
            self.assertFalse(set(m["spec"]) & set(eval_only.TEST_FAMILIES))
            first = {}
            for p in m["puzzles"]:
                self.assertNotIn(p["pzl_sha256"], in_suites)
                if p["family"] in ("red", "storm", "drain"):   # the fast families
                    first.setdefault(p["family"], p)
            for text in train_pool.redraw(dict(m, puzzles=list(first.values()))).values():
                self.assertIsNone(train_pool.problem(text, held))


if __name__ == "__main__":
    unittest.main()
