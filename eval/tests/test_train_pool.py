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
        got = train_pool.draw({"storm": 2}, 1, {train_pool.cards_of(text)})
        self.assertEqual(len(got), 2)
        self.assertNotIn(train_pool.cards_of(text), {train_pool.cards_of(t) for t in got.values()})

    def test_every_generated_suite_board_is_known_by_its_cards(self):
        held = train_pool.suite_boards()
        text = (ROOT / "eval/puzzles/hard/gen/drain_08bba3eb8d53.pzl").read_text()
        self.assertIn(train_pool.cards_of(text), held)
        self.assertGreater(len(held), 400)

    def test_a_test_family_is_never_drawn(self):
        self.assertEqual(self.run_main("draw", "--name", "t", "--spec", "tokens=1", "--boards", self.root / "b"), 2)
        self.assertFalse((self.root / "b").exists())


class CommittedPoolsTest(unittest.TestCase):
    """The pools this repository ships: nothing in one is a benchmark puzzle or of a test family, and the generator
    still draws them (the first boards of each family: the whole pool is checked by `train_pool.py write`)."""

    def test_the_committed_pools(self):
        held = train_pool.suite_boards()
        in_suites = eval_only.puzzle_splits()
        for f in sorted(eval_only.POOLS.glob("*.json")):
            m = json.loads(f.read_text())
            self.assertEqual(m["pool"], f.stem)
            self.assertFalse(set(m["spec"]) & set(eval_only.TEST_FAMILIES))
            first = {}
            for p in m["puzzles"]:
                self.assertNotIn(p["pzl_sha256"], in_suites)
                if p["family"] in ("red", "storm", "drain"):   # the fast families
                    first.setdefault(p["family"], p)
            for text in train_pool.redraw(dict(m, puzzles=list(first.values()))).values():
                self.assertNotIn(train_pool.cards_of(text), held)


if __name__ == "__main__":
    unittest.main()
